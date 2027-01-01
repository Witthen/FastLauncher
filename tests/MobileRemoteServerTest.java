package com.fastlauncher.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Standalone real-socket test. Run through tests/test-mobile-remote.ps1. */
public class MobileRemoteServerTest {
    private static int assertions;
    private static void check(boolean ok, String label) {
        assertions++;
        if (!ok) throw new AssertionError(label);
    }
    private static Inet4Address ip(String ip) throws Exception {
        return (Inet4Address) InetAddress.getByName(ip);
    }
    private static class Reply {
        final int status;
        final String headers, body;
        Reply(int status, String headers, String body) {
            this.status = status; this.headers = headers; this.body = body;
        }
    }
    public static void main(String[] args) throws Exception {
        check(MobileRemoteServer.isPrivate(ip("10.2.3.4")), "10/8 private");
        check(MobileRemoteServer.isPrivate(ip("172.31.0.1")), "172.16/12 private");
        check(!MobileRemoteServer.isPrivate(ip("172.32.0.1")), "public excluded");
        check(MobileRemoteServer.sameSubnet(ip("192.168.3.22"), ip("192.168.3.80"), 24), "same subnet");
        check(!MobileRemoteServer.sameSubnet(ip("192.168.3.22"), ip("192.168.4.80"), 24), "other subnet excluded");
        check(!MobileRemoteServer.sameSubnet(ip("10.2.3.22"), ip("8.8.8.8"), 8), "public peer excluded");
        Inet4Address address = null;
        for (NetworkInterface nic : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback()) continue;
            for (InetAddress candidate : java.util.Collections.list(nic.getInetAddresses())) {
                if (candidate instanceof Inet4Address && MobileRemoteServer.isPrivate((Inet4Address) candidate)) {
                    address = (Inet4Address) candidate;
                    break;
                }
            }
            if (address != null) break;
        }
        check(address != null, "private local network available");
        List<String> delivered = new ArrayList<>();
        MobileRemoteServer server = new MobileRemoteServer(address, 24, Runnable::run,
                new MobileRemoteServer.Listener() {
                    public void onKey(String key) { delivered.add("key:" + key); }
                    public void onSearch(String query) { delivered.add("search:" + query); }
                });
        URI url = URI.create(server.getUrl());
        String host = url.getAuthority();
        try {
            Reply page = request(url, "GET", "/", null, null, host, null);
            check(page.status == 200 && page.body.contains("Código de la TV"), "mobile UI");
            check(page.headers.contains("Content-Security-Policy") && page.headers.contains("no-store"), "safe headers");
            check(request(url, "GET", "/", null, null, "attacker.example", null).status == 403, "host check");
            check(request(url, "POST", "/pair", "000000", null, host, "http://attacker.example").status == 403, "origin check");
            check(request(url, "POST", "/key", "UP", null, host, url.toString()).status == 401, "unpaired control");
            String badPin = server.getPin().equals("000000") ? "000001" : "000000";
            check(request(url, "POST", "/pair", badPin, null, host, url.toString()).status == 401, "wrong PIN");
            Reply paired = request(url, "POST", "/pair", server.getPin(), null, host, url.toString());
            check(paired.status == 200 && paired.body.matches("[0-9a-f]{64}"), "pair token");
            check(request(url, "POST", "/pair", server.getPin(), null, host, url.toString()).status == 403, "single pairing");
            check(request(url, "POST", "/key", "UP", "bogus", host, url.toString()).status == 401, "bad token");
            check(request(url, "POST", "/key", "SHELL", paired.body, host, url.toString()).status == 400, "no shell");
            check(request(url, "POST", "/key", "UP", paired.body, host, url.toString()).status == 200, "D-pad");
            check(request(url, "POST", "/search", "canción", paired.body, host, url.toString()).status == 200, "UTF-8 search");
            check(request(url, "POST", "/search", "line\nbreak", paired.body, host, url.toString()).status == 400, "control character blocked");
            check(request(url, "POST", "/search", "x".repeat(121), paired.body, host, url.toString()).status == 400, "search limit");
            check(request(url, "POST", "/search", "x".repeat(1025), paired.body, host, url.toString()).status == 413, "body limit");
            for (String key : List.of("RIGHT", "LEFT", "DOWN", "OK", "BACK", "HOME"))
                check(request(url, "POST", "/key", key, paired.body, host, url.toString()).status == 200, "button " + key);
            check(delivered.equals(List.of("key:UP", "search:canción", "key:RIGHT", "key:LEFT", "key:DOWN", "key:OK", "key:BACK", "key:HOME")), "all approved callbacks in order");
            boolean throttled = false;
            for (int i = 0; i < 30; i++) {
                if (request(url, "POST", "/key", "OK", paired.body, host, url.toString()).status == 429) {
                    throttled = true; break;
                }
            }
            check(throttled, "control rate limit");
        } finally {
            server.close();
        }
        check(!server.isRunning(), "stopped");
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(url.getHost(), url.getPort()), 1000);
            throw new AssertionError("closed port still accepts connections");
        } catch (IOException expected) { assertions++; }
        // Verify pairing lockout independent of successfully paired session.
        try (MobileRemoteServer limited = new MobileRemoteServer(address, 24, Runnable::run,
                new MobileRemoteServer.Listener() {
                    public void onKey(String key) { }
                    public void onSearch(String query) { }
                })) {
            URI second = URI.create(limited.getUrl());
            String wrong = limited.getPin().equals("000000") ? "000001" : "000000";
            for (int i = 0; i < 5; i++) {
                check(request(second, "POST", "/pair", wrong, null, second.getAuthority(), second.toString()).status == 401,
                        "wrong PIN attempt " + i);
            }
            check(request(second, "POST", "/pair", wrong, null, second.getAuthority(), second.toString()).status == 429,
                    "pairing throttled");
        }
        // Native navigation must work without JavaScript, and idle speculative
        // connections from WebKit must not monopolize the HTTP listener.
        List<String> formDelivered = new ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean focus = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean pairedCallback = new java.util.concurrent.atomic.AtomicBoolean(false);
        try (MobileRemoteServer nativeServer = new MobileRemoteServer(address, 24, Runnable::run,
                new MobileRemoteServer.Listener() {
                    public void onKey(String key) { formDelivered.add("key:" + key); }
                    public boolean canControl() { return focus.get(); }
                    public void onPaired() { pairedCallback.set(true); }
                    public void onSearch(String query) { formDelivered.add("search:" + query); }
                })) {
            URI n = URI.create(nativeServer.getUrl());
            String nh = n.getAuthority();
            try (Socket idle = new Socket(n.getHost(), n.getPort())) {
                Thread.sleep(100);
                long started = System.nanoTime();
                Reply initial = request(n, "GET", "/", null, null, nh, null);
                check(initial.status == 200 && initial.body.contains("action=\"/form/pair\""), "native pair form");
                check((System.nanoTime() - started) < 2_000_000_000L, "speculative socket does not block");
                check(initial.headers.contains("form-action 'self'"), "native same-origin form CSP");
            }
            check(form(n, "/form/pair", "value=" + nativeServer.getPin(), "http://attacker.example").status == 403,
                    "native cross-origin denied");
            check(form(n, "/form/pair", "value=bad&value=bad", n.toString()).status == 400, "duplicate form value denied");
            Reply nativePair = form(n, "/form/pair", "value=" + nativeServer.getPin(), n.toString());
            var matcher = java.util.regex.Pattern.compile("name=\"token\" value=\"([a-f0-9]{64})\"").matcher(nativePair.body);
            check(nativePair.status == 200 && matcher.find(), "native pair returns HTML and token");
            String nativeToken = matcher.group(1);
            check(pairedCallback.get(), "pairing callback");
            focus.set(false);
            check(request(n, "POST", "/key", "RIGHT", nativeToken, nh, n.toString()).status == 409, "unfocused input rejected");
            focus.set(true);
            check(form(n, "/quick/key", "token=" + nativeToken + "&value=RIGHT", n.toString()).body.equals("OK"), "simple form XHR command");
            check(form(n, "/form/resume", "token=" + nativeToken + "&value=", n.toString()).status == 200, "resume paired session");
            check(form(n, "/form/key", "token=bad&value=UP", n.toString()).status == 401, "native bad token");
            Reply nativeKey = form(n, "/form/key", "token=" + nativeToken + "&value=LEFT", n.toString());
            check(nativeKey.status == 200 && nativeKey.body.contains("id=\"native\" checked"), "native key and sticky compatibility");
            check(form(n, "/form/search", "token=" + nativeToken + "&value=canci%C3%B3n+%26+TV", n.toString()).status == 200,
                    "native UTF-8 search");
            check(form(n, "/form/key", "token=" + nativeToken + "&value=SHELL", n.toString()).status == 400, "native no shell");
            check(formDelivered.equals(List.of("key:RIGHT", "key:LEFT", "search:canción & TV")), "native callbacks exactly once");
        }
        System.out.println("Mobile remote: " + assertions + " assertions passed (real LAN-address sockets)");
    }

    private static Reply request(URI url, String method, String path, String data,
                                 String token, String host, String origin) throws IOException {
        return request(url, method, path, data, token, host, origin, "text/plain;charset=UTF-8");
    }

    private static Reply form(URI url, String path, String data, String origin) throws IOException {
        return request(url, "POST", path, data, null, url.getAuthority(), origin, "application/x-www-form-urlencoded");
    }

    private static Reply request(URI url, String method, String path, String data,
                                 String token, String host, String origin, String contentType) throws IOException {
        byte[] body = data == null ? new byte[0] : data.getBytes(StandardCharsets.UTF_8);
        String h = method + " " + path + " HTTP/1.1\r\nHost: " + host + "\r\n";
        if (origin != null) h += "Origin: " + origin + "\r\n";
        if (token != null) h += "Authorization: Bearer " + token + "\r\n";
        if (method.equals("POST")) h += "Content-Type: " + contentType + "\r\nContent-Length: " + body.length + "\r\n";
        h += "Connection: close\r\n\r\n";
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(url.getHost(), url.getPort()), 3000);
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(h.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(body);
            socket.getOutputStream().flush();
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = socket.getInputStream().read(buf)) != -1) received.write(buf, 0, n);
            String raw = received.toString(StandardCharsets.UTF_8);
            int separator = raw.indexOf("\r\n\r\n");
            if (separator < 0) throw new IOException("Malformed response");
            return new Reply(Integer.parseInt(raw.split(" ")[1]), raw.substring(0, separator), raw.substring(separator + 4));
        }
    }
}
