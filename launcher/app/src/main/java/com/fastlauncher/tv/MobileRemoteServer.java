package com.fastlauncher.tv;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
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

/**
 * An explicitly enabled LAN-only remote for FastLauncher itself.
 *
 * The adapter never runs shell commands and never injects input into another app.
 * Start it only on an explicit user action; close it in Activity.onPause().
 * HTTP is intentionally local, not encrypted: use a trusted private network.
 */
final class MobileRemoteServer implements AutoCloseable {
    interface Listener {
        void onKey(String key);
        void onSearch(String query);
    }

    private static final long PIN_DURATION = TimeUnit.MINUTES.toNanos(5);
    private static final long IDLE_DURATION = TimeUnit.MINUTES.toNanos(15);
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
    private volatile Socket current;
    // Accessed only by the single server thread.
    private String token;
    private InetAddress pairedAddress;
    private long lastUse;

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

    @Override public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        Socket socket = current;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private void serve() {
        try {
            while (!closed) {
                try (Socket socket = server.accept()) {
                    current = socket;
                    if (closed) continue;
                    if (!(socket.getInetAddress() instanceof Inet4Address)
                            || !sameSubnet(local, (Inet4Address) socket.getInetAddress(), prefix)) {
                        continue;
                    }
                    try {
                        handle(socket);
                    } catch (BadRequest malformed) {
                        try { respond(socket, malformed.status, "text/plain", malformed.getMessage()); }
                        catch (IOException ignored) { }
                    } catch (IOException ignored) {
                        // Normal when a browser navigates away or when close() cancels a request.
                    } finally {
                        current = null;
                    }
                }
            }
        } catch (IOException ignored) {
            // The listener has been closed or is no longer available.
        } finally {
            close();
        }
    }

    private void handle(Socket socket) throws IOException, BadRequest {
        long deadline = System.nanoTime() + REQUEST_DEADLINE;
        InputStream input = socket.getInputStream();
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
            if (++count > 32 || bytes > MAX_HEADERS) throw new BadRequest(431, "Headers too large");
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
        if (headers.containsKey("transfer-encoding")) {
            throw new BadRequest(400, "Transfer encoding not supported");
        }
        if (method.equals("GET") && path.equals("/")) {
            if (headers.containsKey("content-length") && !"0".equals(headers.get("content-length"))) {
                throw new BadRequest(400, "Unexpected body");
            }
            respond(socket, 200, "text/html", PAGE);
            return;
        }
        if (!method.equals("POST")) throw new BadRequest(405, "Method not allowed");
        if (!path.equals("/pair") && !path.equals("/key") && !path.equals("/search")) {
            throw new BadRequest(404, "Not found");
        }
        String contentType = headers.getOrDefault("content-type", "");
        if (!contentType.equalsIgnoreCase("text/plain;charset=UTF-8")
                && !contentType.equalsIgnoreCase("text/plain; charset=UTF-8")
                && !contentType.equalsIgnoreCase("text/plain")) {
            throw new BadRequest(415, "Unsupported content type");
        }
        // Authenticated control POSTs must also be exact same origin for a web browser.
        // A non-browser HTTP client can omit Origin but still needs the pairing secret.
        String body = body(socket, input, deadline, headers.get("content-length"));
        long now = System.nanoTime();
        if (path.equals("/pair")) {
            if (token != null || now - pinCreated >= PIN_DURATION) {
                throw new BadRequest(403, "Restart the remote on the TV to pair.");
            }
            if (!allow(attempts, now, MINUTE, 5)) {
                throw new BadRequest(429, "Too many attempts. Wait a minute.");
            }
            if (!constantEquals(pin, body)) throw new BadRequest(401, "Incorrect PIN");
            token = newToken();
            pairedAddress = socket.getInetAddress();
            lastUse = now;
            respond(socket, 200, "text/plain", token);
            return;
        }
        if (token == null || now - lastUse >= IDLE_DURATION
                || !pairedAddress.equals(socket.getInetAddress())
                || !constantEquals("Bearer " + token, headers.get("authorization"))) {
            throw new BadRequest(401, "Pair again: restart the remote on the TV.");
        }
        if (!allow(commands, now, SECOND, 15)) {
            throw new BadRequest(429, "Slow down");
        }
        if (path.equals("/key")) {
            if (!(body.equals("UP") || body.equals("DOWN") || body.equals("LEFT")
                    || body.equals("RIGHT") || body.equals("OK") || body.equals("BACK"))) {
                throw new BadRequest(400, "Invalid key");
            }
            dispatch.execute(() -> { if (!closed) listener.onKey(body); });
        } else {
            // Only printable text into launcher search; no special keys, line breaks or shell use.
            if (body.codePointCount(0, body.length()) > 120
                    || body.codePoints().anyMatch(c -> Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT
                    || c == 0x2028 || c == 0x2029)) {
                throw new BadRequest(400, "Invalid search");
            }
            dispatch.execute(() -> { if (!closed) listener.onSearch(body); });
        }
        lastUse = now;
        respond(socket, 200, "text/plain", "OK");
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

    private static String body(Socket socket, InputStream input, long deadline, String length)
            throws IOException, BadRequest {
        int n;
        try {
            if (length == null || !length.matches("[0-9]{1,6}")) throw new NumberFormatException();
            n = Integer.parseInt(length);
        } catch (NumberFormatException e) {
            throw new BadRequest(400, "Invalid body length");
        }
        if (n > MAX_BODY) throw new BadRequest(413, "Request too large");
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
                + "X-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n"
                + "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; "
                + "style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; "
                + "frame-ancestors 'none'; form-action 'none'\r\n"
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

    private static final String PAGE = """
        <!doctype html>
        <html lang="es"><meta charset="utf-8"><meta name="viewport"
        content="width=device-width,initial-scale=1,viewport-fit=cover">
        <title>FastLauncher · Mando</title>
        <style>
        *{box-sizing:border-box}body{margin:0;background:#111827;color:#f8fafc;
        font:16px system-ui,sans-serif;min-height:100vh;padding:20px;overscroll-behavior:none}
        main{max-width:440px;margin:auto}h1{font-size:28px;letter-spacing:-.8px;margin:12px 0 6px}
        p{color:#cbd5e1;line-height:1.55}.card{background:#1e293b;border:1px solid #334155;
        border-radius:24px;padding:20px;margin-top:18px}button,input{font:inherit;border:0;border-radius:14px}
        input{width:100%;padding:16px;background:#0f172a;color:white;border:1px solid #475569}
        button{color:white;background:#334155;min-height:58px;padding:12px;touch-action:manipulation;
        cursor:pointer;font-weight:600}button:active{background:#6366f1}button:focus-visible,
        input:focus-visible{outline:3px solid #a5b4fc;outline-offset:3px}
        button:disabled{opacity:.5}.primary{background:#4f46e5;width:100%;margin-top:12px}
        .pad{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-bottom:12px}
        .pad button{aspect-ratio:1;font-size:26px}.pad .centre{background:#4f46e5;font-size:20px}
        .wide{width:100%}#status{min-height:48px;color:#cbd5e1;font-size:14px}
        small{display:block;color:#94a3b8;line-height:1.4;margin-top:12px} [hidden]{display:none!important}
        </style>
        <main><h1>FastLauncher</h1><p>Mando del launcher · Red local</p>
        <section id="pairing" class="card">
        <label for="pin">Código de la TV</label><p>Introduce los seis dígitos que aparecen en la pantalla.</p>
        <input id="pin" inputmode="numeric" pattern="[0-9]{6}" maxlength="6" autocomplete="off"
        placeholder="000000"><button id="pair" class="primary">Conectar</button>
        <small>Usa una red Wi-Fi de confianza. La conexión es local, no cifrada.</small></section>
        <section id="remote" hidden class="card"><div class="pad">
        <span></span><button data-key="UP" aria-label="Arriba">↑</button><span></span>
        <button data-key="LEFT" aria-label="Izquierda">←</button><button class="centre" data-key="OK">OK</button>
        <button data-key="RIGHT" aria-label="Derecha">→</button><span></span>
        <button data-key="DOWN" aria-label="Abajo">↓</button><span></span></div>
        <button data-key="BACK" class="wide">Atrás</button>
        <p>Buscar aplicaciones</p><form id="form"><input id="query" type="search" maxlength="120"
        placeholder="Ej. YouTube" aria-label="Buscar aplicaciones" autocomplete="off">
        <button class="primary">Buscar en TV</button></form>
        <small>Controla FastLauncher mientras esté abierto. No escribe dentro de otras apps.</small>
        </section><div id="status" role="status" aria-live="polite"></div></main>
        <script>
        'use strict';let token='',busy=false;const byId=id=>document.getElementById(id);
        const status=text=>byId('status').textContent=text;
        async function post(path,body) {
          const headers={'Content-Type':'text/plain;charset=UTF-8'};
          if(token)headers.Authorization='Bearer '+token;
          const response=await fetch(path,{method:'POST',headers,body,cache:'no-store',
          mode:'same-origin',credentials:'omit'});
          const value=await response.text();
          if(!response.ok)throw new Error(value);
          return value;
        }
        byId('pair').onclick=async()=>{
          if(busy)return;const pin=byId('pin').value.trim();
          if(!/^[0-9]{6}$/.test(pin)){status('Introduce un código de seis dígitos.');return;}
          busy=true;byId('pair').disabled=true;
          try{token=await post('/pair',pin);byId('pairing').hidden=true;byId('pin').value='';
          byId('remote').hidden=false;status('Conectado');}
          catch(e){status('No se pudo conectar: '+e.message);}
          finally{busy=false;byId('pair').disabled=false;}
        };
        async function command(path,value){
          if(!token||busy)return;busy=true;
          try{await post(path,value);status('Conectado');}
          catch(e){status('Sin respuesta: '+e.message);}
          finally{busy=false;}
        }
        document.querySelectorAll('[data-key]').forEach(button=>button.onclick=()=>command('/key',button.dataset.key));
        byId('form').onsubmit=e=>{e.preventDefault();command('/search',byId('query').value);};
        </script></html>
        """;
}
