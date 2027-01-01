package com.fastlauncher.tv;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;

/**
 * An explicitly enabled LAN-only remote for FastLauncher itself.
 *
 * The adapter never runs shell commands and never injects input into another app.
 * Start it only on an explicit user action; close it on explicit stop, expiry or Activity destruction.
 * HTTP is intentionally local, not encrypted: use a trusted private network.
 */
final class MobileRemoteServer implements AutoCloseable {
    interface Listener {
        void onKey(String key);
        void onSearch(String query);
        default void onPaired() {}
        default boolean canControl() { return true; }
    }

    private static final long PIN_DURATION = TimeUnit.MINUTES.toNanos(5);
    private static final long IDLE_DURATION = TimeUnit.HOURS.toNanos(8);
    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long REQUEST_DEADLINE = TimeUnit.SECONDS.toNanos(4);
    private static final int MAX_LINE = 1024, MAX_HEADERS = 4096, MAX_BODY = 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ServerSocket server;
    private final Inet4Address local;
    private final int prefix;
    private final Executor dispatch;
    private final Listener listener;
    private final String origin;
    private final String host;
    private final String pin;
    private final long pinCreated = System.nanoTime();
    private final ArrayDeque<Long> attempts = new ArrayDeque<>();
    private final ArrayDeque<Long> commands = new ArrayDeque<>();
    private volatile boolean closed;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    // At most three active requests, without an unbounded queue. Avoid a browser's
    // speculative idle connection blocking a subsequent real request.
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 3, 5,
            TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread t = new Thread(task, "FastLauncher-LAN-Request");
                t.setDaemon(true);
                return t;
            });
    private final Object stateLock = new Object();
    // Pairing and command state is serialized by stateLock.
    private volatile String token;
    private InetAddress pairedAddress;
    private volatile long lastUse;

    static MobileRemoteServer start(Context context, Listener listener) throws IOException {
        ConnectivityManager manager = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network network = manager == null ? null : manager.getActiveNetwork();
        NetworkCapabilities caps = network == null ? null : manager.getNetworkCapabilities(network);
        if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
            throw new IOException("Connect the TV to a trusted local Wi-Fi or Ethernet network.");
        }
        LinkProperties properties = manager.getLinkProperties(network);
        if (properties != null) {
            for (LinkAddress link : properties.getLinkAddresses()) {
                InetAddress address = link.getAddress();
                if (address instanceof Inet4Address && isPrivate((Inet4Address) address)
                        && link.getPrefixLength() >= 8 && link.getPrefixLength() <= 30) {
                    Handler handler = new Handler(Looper.getMainLooper());
                    return new MobileRemoteServer((Inet4Address) address, link.getPrefixLength(),
                            command -> handler.post(command), listener);
                }
            }
        }
        throw new IOException("No private IPv4 address found on the active LAN.");
    }

    // Package-private for the independent JVM integration harness.
    MobileRemoteServer(Inet4Address address, int prefixLength, Executor dispatch, Listener listener)
            throws IOException {
        if (address == null || !isPrivate(address) || prefixLength < 8 || prefixLength > 30
                || dispatch == null || listener == null) {
            throw new IOException("A private LAN address and listener are required.");
        }
        this.local = address;
        this.prefix = prefixLength;
        this.dispatch = dispatch;
        this.listener = listener;
        pin = String.format(Locale.US, "%06d", RANDOM.nextInt(1_000_000));
        server = new ServerSocket();
        try {
            // Never bind 0.0.0.0, a VPN address, or a public interface.
            server.bind(new InetSocketAddress(address, 0), 8);
        } catch (IOException e) {
            try { server.close(); } catch (IOException ignored) { }
            throw e;
        }
        host = address.getHostAddress() + ":" + server.getLocalPort();
        origin = "http://" + host;
        Thread worker = new Thread(this::serve, "FastLauncher-LAN-Remote");
        worker.setDaemon(true);
        worker.start();
    }

    String getUrl() { return origin; }
    String getPin() { return pin; }
    boolean isRunning() { return !closed; }
    boolean isPaired() { return token != null; }
    boolean isExpired() {
        long now = System.nanoTime();
        return token == null ? now - pinCreated >= PIN_DURATION : now - lastUse >= IDLE_DURATION;
    }

    @Override public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        for (Socket socket : clients) {
            try { socket.close(); } catch (IOException ignored) { }
        }
        workers.shutdownNow();
    }

    private void serve() {
        try {
            while (!closed) {
                Socket socket = server.accept();
                if (closed || !(socket.getInetAddress() instanceof Inet4Address)
                        || !sameSubnet(local, (Inet4Address) socket.getInetAddress(), prefix)) {
                    socket.close();
                    continue;
                }
                clients.add(socket);
                try {
                    workers.execute(() -> serveClient(socket));
                } catch (RejectedExecutionException full) {
                    clients.remove(socket);
                    socket.close();
                }
            }
        } catch (IOException ignored) {
            // The listener has been closed or is no longer available.
        } finally {
            close();
        }
    }

    private void serveClient(Socket socket) {
        try (Socket client = socket) {
            if (closed) return;
            try {
                handle(client);
            } catch (BadRequest malformed) {
                try { respond(client, malformed.status, "text/plain", malformed.getMessage()); }
                catch (IOException ignored) { }
            }
        } catch (IOException ignored) {
            // A mobile browser can navigate away or speculatively open and close a socket.
        } finally {
            clients.remove(socket);
        }
    }

    private void handle(Socket socket) throws IOException, BadRequest {
        long deadline = System.nanoTime() + REQUEST_DEADLINE;
        socket.setTcpNoDelay(true);
        InputStream input = new BufferedInputStream(socket.getInputStream());
        String[] parts = line(socket, input, deadline).split(" ", -1);
        if (parts.length != 3 || (!parts[2].equals("HTTP/1.1") && !parts[2].equals("HTTP/1.0"))) {
            throw new BadRequest(400, "Invalid request");
        }
        String method = parts[0], path = parts[1];
        Map<String, String> headers = new HashMap<>();
        int count = 0, bytes = 0;
        while (true) {
            String h = line(socket, input, deadline);
            if (h.isEmpty()) break;
            bytes += h.length() + 2;
            if (++count > 48 || bytes > MAX_HEADERS) throw new BadRequest(431, "Headers too large");
            int colon = h.indexOf(':');
            if (colon <= 0) throw new BadRequest(400, "Invalid header");
            String name = h.substring(0, colon).toLowerCase(Locale.US);
            if (!name.matches("[a-z0-9-]+")) throw new BadRequest(400, "Invalid header");
            if (headers.put(name, h.substring(colon + 1).trim()) != null) {
                throw new BadRequest(400, "Duplicate header");
            }
        }
        // Reject DNS rebinding and cross-origin browser requests; never send CORS headers.
        if (!host.equals(headers.get("host"))) throw new BadRequest(403, "Invalid host");
        String requestOrigin = headers.get("origin");
        if (requestOrigin != null && !origin.equals(requestOrigin)) {
            throw new BadRequest(403, "Invalid origin");
        }
        String fetchSite = headers.get("sec-fetch-site");
        if ("cross-site".equalsIgnoreCase(fetchSite) || "same-site".equalsIgnoreCase(fetchSite)) {
            throw new BadRequest(403, "Invalid request site");
        }
        if (headers.containsKey("transfer-encoding")) {
            throw new BadRequest(400, "Transfer encoding not supported");
        }
        if (method.equals("GET") && path.equals("/")) {
            if (headers.containsKey("content-length") && !"0".equals(headers.get("content-length"))) {
                throw new BadRequest(400, "Unexpected body");
            }
            respond(socket, 200, "text/html", page(null, false));
            return;
        }
        if (!method.equals("POST")) throw new BadRequest(405, "Method not allowed");
        final boolean nativeForm = path.startsWith("/form/");
        final boolean quickForm = path.startsWith("/quick/");
        final boolean encodedForm = nativeForm || quickForm;
        final String route = nativeForm ? path.substring(5) : quickForm ? path.substring(6) : path;
        if (!route.equals("/pair") && !route.equals("/key") && !route.equals("/search") && !route.equals("/resume")) {
            throw new BadRequest(404, "Not found");
        }
        String contentType = headers.getOrDefault("content-type", "");
        String mediaType = contentType.split(";", 2)[0].trim();
        if (encodedForm ? !mediaType.equalsIgnoreCase("application/x-www-form-urlencoded")
                       : !mediaType.equalsIgnoreCase("text/plain")) {
            throw new BadRequest(415, "Unsupported content type");
        }
        String raw = body(socket, input, deadline, headers.get("content-length"), encodedForm ? 2048 : MAX_BODY);
        Map<String, String> form = encodedForm ? decodeForm(raw) : null;
        if (encodedForm && (form.size() != (route.equals("/pair") ? 1 : 2)
                || !form.containsKey("value") || (!route.equals("/pair") && !form.containsKey("token")))) {
            throw new BadRequest(400, "Invalid form");
        }
        final String value = encodedForm ? form.get("value") : raw;
        final String auth = encodedForm ? "Bearer " + form.get("token") : headers.get("authorization");
        synchronized (stateLock) {
            if (closed) return;
            long now = System.nanoTime();
            if (route.equals("/pair")) {
                if (token != null || now - pinCreated >= PIN_DURATION) {
                    throw new BadRequest(403, "Reinicia el mando en la TV para emparejarlo.");
                }
                if (!allow(attempts, now, MINUTE, 5)) {
                    throw new BadRequest(429, "Demasiados intentos. Espera un minuto.");
                }
                if (!constantEquals(pin, value)) throw new BadRequest(401, "PIN incorrecto");
                pairedAddress = socket.getInetAddress();
                lastUse = now;
                token = newToken();
                dispatch.execute(() -> { if (!closed) listener.onPaired(); });
                respond(socket, 200, nativeForm ? "text/html" : "text/plain", nativeForm ? page(token, false) : token);
                return;
            }
            if (token == null || now - lastUse >= IDLE_DURATION
                    || !pairedAddress.equals(socket.getInetAddress())
                    || !constantEquals("Bearer " + token, auth)) {
                throw new BadRequest(401, "Vuelve a emparejar el mando desde la TV.");
            }
            if (route.equals("/resume")) {
                lastUse = now;
                respond(socket, 200, nativeForm ? "text/html" : "text/plain", nativeForm ? page(token, false) : "OK");
                return;
            }
            if (!allow(commands, now, SECOND, 15)) throw new BadRequest(429, "Demasiadas pulsaciones");
            if (route.equals("/key")) {
                if (!(value.equals("UP") || value.equals("DOWN") || value.equals("LEFT")
                        || value.equals("RIGHT") || value.equals("OK") || value.equals("BACK") || value.equals("HOME"))) {
                    throw new BadRequest(400, "Invalid key");
                }
                try { executeControl(() -> listener.onKey(value)); }
                catch (BadRequest e) {
                    if (!nativeForm) throw e;
                    respond(socket, e.status, "text/html", page(token, true, e.getMessage())); return;
                }
            } else {
                if (value.codePointCount(0, value.length()) > 120
                        || value.codePoints().anyMatch(c -> Character.isISOControl(c)
                        || Character.getType(c) == Character.FORMAT || c == 0x2028 || c == 0x2029)) {
                    throw new BadRequest(400, "Invalid search");
                }
                try { executeControl(() -> listener.onSearch(value)); }
                catch (BadRequest e) {
                    if (!nativeForm) throw e;
                    respond(socket, e.status, "text/html", page(token, true, e.getMessage())); return;
                }
            }
            lastUse = now;
            respond(socket, 200, nativeForm ? "text/html" : "text/plain", nativeForm ? page(token, true) : "OK");
        }
    }

    private void executeControl(Runnable command) throws BadRequest {
        java.util.concurrent.FutureTask<Boolean> task = new java.util.concurrent.FutureTask<>(() -> {
            if (closed || !listener.canControl()) return false;
            command.run();
            return true;
        });
        dispatch.execute(task);
        try {
            if (!task.get(2, TimeUnit.SECONDS)) throw new BadRequest(409, "El launcher no tiene el foco. Usa Google TV para controlar otras ventanas.");
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
            task.cancel(false);
            throw new BadRequest(503, "La TV no ha confirmado la pulsación.");
        } catch (InterruptedException e) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new BadRequest(503, "Mando detenido.");
        }
    }

    private static Map<String, String> decodeForm(String raw) throws BadRequest {
        Map<String, String> values = new HashMap<>();
        try {
            for (String part : raw.split("&", -1)) {
                int sep = part.indexOf('=');
                if (sep <= 0 || values.size() >= 2) throw new IllegalArgumentException();
                String key = URLDecoder.decode(part.substring(0, sep), "UTF-8");
                String value = URLDecoder.decode(part.substring(sep + 1), "UTF-8");
                if (values.put(key, value) != null) throw new IllegalArgumentException();
            }
        } catch (Exception malformed) {
            throw new BadRequest(400, "Invalid form encoding");
        }
        return values;
    }

    private static boolean allow(ArrayDeque<Long> times, long now, long window, int limit) {
        while (!times.isEmpty() && now - times.peekFirst() >= window) times.removeFirst();
        if (times.size() >= limit) return false;
        times.addLast(now);
        return true;
    }

    private static boolean constantEquals(String a, String b) {
        return b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        char[] result = new char[64];
        String hex = "0123456789abcdef";
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = hex.charAt((bytes[i] & 0xff) >>> 4);
            result[i * 2 + 1] = hex.charAt(bytes[i] & 15);
        }
        return new String(result);
    }

    static boolean isPrivate(Inet4Address address) {
        byte[] a = address.getAddress();
        int x = a[0] & 255, y = a[1] & 255;
        return x == 10 || (x == 172 && y >= 16 && y <= 31) || (x == 192 && y == 168);
    }

    static boolean sameSubnet(Inet4Address local, Inet4Address remote, int prefix) {
        if (!isPrivate(remote)) return false;
        byte[] a = local.getAddress(), b = remote.getAddress();
        int bits = prefix;
        for (int i = 0; i < 4 && bits > 0; i++, bits -= 8) {
            int mask = bits >= 8 ? 0xff : (0xff << (8 - bits)) & 0xff;
            if ((a[i] & mask) != (b[i] & mask)) return false;
        }
        return true;
    }

    private static void setTimeout(Socket socket, long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IOException("Request timeout");
        socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
    }

    private static String line(Socket socket, InputStream input, long deadline)
            throws IOException, BadRequest {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Header lines are ASCII and CRLF-terminated, with bounded total time and size.
        while (out.size() <= MAX_LINE) {
            setTimeout(socket, deadline);
            int b = input.read();
            if (b < 0) throw new IOException("Unexpected EOF");
            if (b == '\r') {
                setTimeout(socket, deadline);
                if (input.read() != '\n') throw new BadRequest(400, "Invalid line");
                return new String(out.toByteArray(), StandardCharsets.US_ASCII);
            }
            if (b < 32 || b > 126) throw new BadRequest(400, "Invalid line");
            out.write(b);
        }
        throw new BadRequest(431, "Line too long");
    }

    private static String body(Socket socket, InputStream input, long deadline, String length, int maxBody)
            throws IOException, BadRequest {
        int n;
        try {
            if (length == null || !length.matches("[0-9]{1,6}")) throw new NumberFormatException();
            n = Integer.parseInt(length);
        } catch (NumberFormatException e) {
            throw new BadRequest(400, "Invalid body length");
        }
        if (n > maxBody) throw new BadRequest(413, "Request too large");
        byte[] bytes = new byte[n];
        int offset = 0;
        while (offset < n) {
            setTimeout(socket, deadline);
            int read = input.read(bytes, offset, n - offset);
            if (read < 0) throw new IOException("Unexpected EOF");
            offset += read;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new BadRequest(400, "Invalid UTF-8");
        }
    }

    private static void respond(Socket socket, int code, String type, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 401: reason = "Unauthorized"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 409: reason = "Conflict"; break;
            case 503: reason = "Service Unavailable"; break;
            case 405: reason = "Method Not Allowed"; break;
            case 413: reason = "Payload Too Large"; break;
            case 415: reason = "Unsupported Media Type"; break;
            case 429: reason = "Too Many Requests"; break;
            case 431: reason = "Request Header Fields Too Large"; break;
            default: reason = "Bad Request";
        }
        String header = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
                + "X-Frame-Options: DENY\r\nReferrer-Policy: same-origin\r\n"
                + "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; "
                + "style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; "
                + "frame-ancestors 'none'; form-action 'self'\r\n"
                + "Connection: close\r\nContent-Length: " + bytes.length + "\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static final class BadRequest extends Exception {
        final int status;
        BadRequest(int status, String message) { super(message); this.status = status; }
    }

    // Native form navigation is the baseline; no Fetch, cookies, or JavaScript
    // are required. XHR only progressively enhances the directional/search controls.
    private static String page(String session, boolean nativeMode) {
        return page(session, nativeMode, "Conectado");
    }
    private static String page(String session, boolean nativeMode, String message) {
        // Messages come only from the fixed server error strings, not user input.
        String safe = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return PAGE_HEAD + (session == null ? PAIR_FORM : REMOTE_FORM.replace("TOKEN_PLACEHOLDER", session)
                .replace("NATIVE_MODE_PLACEHOLDER", nativeMode ? "checked" : "")
                .replace("STATUS_PLACEHOLDER", safe)) + PAGE_END;
    }

    private static final String PAGE_HEAD = """
        <!doctype html>
        <html lang="es"><head><meta charset="utf-8"><meta name="viewport"
        content="width=device-width,initial-scale=1,viewport-fit=cover">
        <title>FastLauncher · Mando</title>
        <style>
        *{box-sizing:border-box}body{margin:0;background:#111827;color:#f8fafc;
        font:16px system-ui,sans-serif;min-height:100vh;padding:20px;
        padding:max(20px,env(safe-area-inset-top)) 20px max(20px,env(safe-area-inset-bottom));overscroll-behavior:none}
        main{max-width:440px;margin:auto}h1{font-size:28px;letter-spacing:-.8px;margin:12px 0 6px}
        p{color:#cbd5e1;line-height:1.55}.card{background:#1e293b;border:1px solid #334155;
        border-radius:24px;padding:20px;margin-top:18px}button,input{font:inherit;border:0;border-radius:14px}
        input:not([type=hidden]){width:100%;padding:16px;background:#0f172a;color:white;border:1px solid #475569}
        button{color:white;background:#334155;min-height:58px;padding:12px;touch-action:manipulation;
        cursor:pointer;font-weight:600}button:active{background:#6366f1}button:focus-visible,
        input:focus-visible{outline:3px solid #a5b4fc;outline-offset:3px}
        button:disabled{opacity:.5}.primary{background:#4f46e5;width:100%;margin-top:12px}
        .pad{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-bottom:12px}
        .pad button{aspect-ratio:1;font-size:26px}.pad .centre{background:#4f46e5;font-size:20px}
        .wide{width:100%}.back{grid-column:1/-1}#status{min-height:25px;color:#cbd5e1;font-size:14px}
        small{display:block;color:#94a3b8;line-height:1.4;margin-top:12px}a{color:#a5b4fc}
        label.mode{display:flex;align-items:center;gap:8px;margin-top:16px;color:#cbd5e1}
        label.mode input{width:auto;padding:0}
        </style></head><body>
        <main><h1>FastLauncher</h1><p>Mando del launcher · Red local</p>
        """;
    private static final String PAIR_FORM = """
        <section class="card"><form method="post" action="/form/pair" accept-charset="UTF-8">
        <label for="pin">Código de la TV</label><p>Introduce los seis dígitos que aparecen en la pantalla.</p>
        <input id="pin" name="value" inputmode="numeric" pattern="[0-9]{6}" maxlength="6"
        autocomplete="off" required placeholder="000000"><button class="primary">Conectar</button>
        </form><small>Usa una red Wi-Fi de confianza. La conexión es local, no cifrada.</small></section>
        <script>(function(){try{var token=sessionStorage.getItem('fastlauncher_session');
        if(!token||!/^[a-f0-9]{64}$/.test(token))return;
        sessionStorage.removeItem('fastlauncher_session');
        var f=document.createElement('form');f.method='post';f.action='/form/resume';
        ['token','value'].forEach(function(k){var i=document.createElement('input');i.type='hidden';i.name=k;i.value=k==='token'?token:'';f.appendChild(i);});
        document.body.appendChild(f);f.submit();}catch(e){}})();</script>
        """;
    private static final String REMOTE_FORM = """
        <section class="card" id="remote">
        <form class="pad" method="post" action="/form/key" accept-charset="UTF-8" data-route="/key">
        <input type="hidden" name="token" value="TOKEN_PLACEHOLDER"><span></span>
        <button name="value" value="UP" aria-label="Arriba">↑</button><span></span>
        <button name="value" value="LEFT" aria-label="Izquierda">←</button>
        <button class="centre" name="value" value="OK">OK</button>
        <button name="value" value="RIGHT" aria-label="Derecha">→</button><span></span>
        <button name="value" value="DOWN" aria-label="Abajo">↓</button><span></span>
        <button class="back" name="value" value="HOME">Inicio</button>
        <button class="back" name="value" value="BACK">Atrás</button></form>
        <p>Buscar aplicaciones</p><form method="post" action="/form/search" accept-charset="UTF-8" data-route="/search">
        <input type="hidden" name="token" value="TOKEN_PLACEHOLDER">
        <input name="value" type="search" maxlength="120" placeholder="Ej. YouTube"
        aria-label="Buscar aplicaciones" autocomplete="off"><button class="primary">Buscar en TV</button></form>
        <label class="mode"><input type="checkbox" id="native" NATIVE_MODE_PLACEHOLDER> Modo compatible (sin peticiones rápidas)</label>
        <small>Controla FastLauncher mientras esté abierto. Para introducir texto y navegar dentro de otras apps, utiliza el mando nativo de Google TV o Google Home.</small></section>
        <div id="status" role="status" aria-live="polite">STATUS_PLACEHOLDER</div>
        <script>
        (function(){
          var nativeMode=document.getElementById('native'), status=document.getElementById('status'), busy=false, queue=[];
          try{sessionStorage.setItem('fastlauncher_session',document.querySelector('input[name=token]').value);}catch(e){}
          function send(event,form,value){
            if(nativeMode.checked || !window.XMLHttpRequest)return;
            event.preventDefault();
            if(queue.length>=8){status.textContent='Espera un instante...';return;}
            queue.push({form:form,value:value});pump();
          }
          function pump(){
            if(busy||!queue.length)return;
            if(nativeMode.checked){queue=[];return;}
            var next=queue.shift(),form=next.form,value=next.value;busy=true;
            var req=new XMLHttpRequest();
            function failed(){busy=false;queue=[];nativeMode.checked=true;status.textContent='Conexión rápida no disponible. Pulsa de nuevo para usar el modo compatible.';}
            try{
              req.open('POST','/quick'+form.getAttribute('data-route'),true);req.timeout=5000;
              req.setRequestHeader('Content-Type','application/x-www-form-urlencoded');
              req.onload=function(){busy=false;status.textContent=req.status===200?'Conectado':req.responseText;if(req.status!==200)queue=[];pump();};
              req.onerror=failed;req.ontimeout=failed;req.onabort=failed;req.send('token='+encodeURIComponent(form.elements.token.value)+'&value='+encodeURIComponent(value));
            }catch(e){failed();}
          }
          var buttons=document.querySelectorAll('.pad button');
          for(var i=0;i<buttons.length;i++)buttons[i].addEventListener('click',function(e){send(e,this.form,this.value);});
          var search=document.querySelector('form[data-route="/search"]');
          search.addEventListener('submit',function(e){send(e,search,search.elements.value.value);});
        })();
        </script>
        """;
    private static final String PAGE_END = """
        </main></body></html>
        """;
}
