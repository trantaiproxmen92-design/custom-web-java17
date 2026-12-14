package com.museportal;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local HTTP loopback proxy that handles upstream authentication (Basic for HTTP/HTTPS,
 * RFC 1929 for SOCKS5/SOCKS5H) so Chromium browsers never prompt for proxy credentials.
 */
public final class LocalProxyRelay implements Closeable {
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int HEADER_TIMEOUT_MS = 20_000;
    private static final int MAX_HEADER_BYTES = 65_536;
    private static final SSLSocketFactory PERMISSIVE_SSL_FACTORY = createPermissiveSslFactory();

    private final ServerSocket serverSocket;
    private final String scheme;
    private final String upstreamHost;
    private final int upstreamPort;
    private final String username;
    private final String password;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "local-proxy-relay");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed = false;

    private LocalProxyRelay(
            ServerSocket serverSocket,
            String scheme,
            String upstreamHost,
            int upstreamPort,
            String username,
            String password) {
        this.serverSocket = serverSocket;
        this.scheme = scheme;
        this.upstreamHost = upstreamHost;
        this.upstreamPort = upstreamPort;
        this.username = username;
        this.password = password;
    }

    public static LocalProxyRelay start(String rawProxyUrl) throws IOException {
        if (rawProxyUrl == null || rawProxyUrl.isBlank()) {
            throw new IllegalArgumentException("Proxy URL is blank");
        }
        String normalized = rawProxyUrl.trim();
        if (!normalized.contains("://")) {
            normalized = "http://" + normalized;
        }
        URI uri = URI.create(normalized);
        String scheme = (uri.getScheme() != null ? uri.getScheme() : "http").toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Missing proxy host: " + rawProxyUrl);
        }
        int port = uri.getPort();
        if (port <= 0) {
            port = scheme.startsWith("socks") ? 1080 : (scheme.equals("https") ? 443 : 8080);
        }
        String user = "";
        String pass = "";
        String rawUserInfo = uri.getRawUserInfo();
        if (rawUserInfo != null && !rawUserInfo.isEmpty()) {
            int colon = rawUserInfo.indexOf(':');
            if (colon >= 0) {
                user = URLDecoder.decode(rawUserInfo.substring(0, colon), StandardCharsets.UTF_8);
                pass = URLDecoder.decode(rawUserInfo.substring(colon + 1), StandardCharsets.UTF_8);
            } else {
                user = URLDecoder.decode(rawUserInfo, StandardCharsets.UTF_8);
            }
        }

        ServerSocket ss = new ServerSocket(0, 128, InetAddress.getLoopbackAddress());
        LocalProxyRelay relay = new LocalProxyRelay(ss, scheme, host, port, user, pass);
        relay.startAcceptLoop();
        return relay;
    }

    public int getLocalPort() {
        return serverSocket.getLocalPort();
    }

    public String getLocalHttpServerUrl() {
        return "http://127.0.0.1:" + serverSocket.getLocalPort();
    }

    private void startAcceptLoop() {
        Thread acceptThread = new Thread(() -> {
            while (!closed && !serverSocket.isClosed()) {
                try {
                    Socket client = serverSocket.accept();
                    executor.execute(() -> handleClient(client));
                } catch (IOException ignored) {
                    if (closed) break;
                }
            }
        }, "local-proxy-accept-" + serverSocket.getLocalPort());
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleClient(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(HEADER_TIMEOUT_MS);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            HeaderReadResult hdr = readHttpHeader(clientIn);
            if (hdr == null) return;

            String headerStr = new String(hdr.headerBytes(), StandardCharsets.ISO_8859_1);
            int lineEnd = headerStr.indexOf("\r\n");
            if (lineEnd <= 0) return;
            String requestLine = headerStr.substring(0, lineEnd);
            String[] parts = requestLine.split(" ");
            if (parts.length < 3) return;

            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];

            client.setSoTimeout(0);
            if ("socks5".equals(scheme) || "socks5h".equals(scheme)) {
                upstream = handleViaSocks5(clientIn, clientOut, method, target, headerStr, hdr.trailingBytes());
            } else if ("socks4".equals(scheme) || "socks4a".equals(scheme)) {
                upstream = handleViaSocks4(clientIn, clientOut, method, target, headerStr, hdr.trailingBytes());
            } else {
                upstream = handleViaHttpProxy(clientIn, clientOut, method, target, headerStr, hdr.trailingBytes());
            }
        } catch (Exception ignored) {
        } finally {
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    private Socket handleViaHttpProxy(
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes) throws IOException {
        Socket upstream = openUpstreamSocket();
        OutputStream upOut = upstream.getOutputStream();
        InputStream upIn = upstream.getInputStream();

        String authHeader = buildProxyAuthorizationHeader();
        boolean forceClose = !"CONNECT".equals(method);
        String outboundHeader = injectProxyAuthHeader(headerStr, authHeader, forceClose);
        upOut.write(outboundHeader.getBytes(StandardCharsets.ISO_8859_1));
        if (!"CONNECT".equals(method) && trailingBytes.length > 0) {
            upOut.write(trailingBytes);
        }
        upOut.flush();

        if ("CONNECT".equals(method)) {
            HeaderReadResult upResp = readHttpHeader(upIn);
            if (upResp == null) throw new EOFException("Upstream proxy closed during CONNECT");
            clientOut.write(upResp.headerBytes());
            if (upResp.trailingBytes().length > 0) {
                clientOut.write(upResp.trailingBytes());
            }
            clientOut.flush();
            String statusLine = new String(upResp.headerBytes(), StandardCharsets.ISO_8859_1).split("\r\n", 2)[0];
            if (!statusLine.contains(" 200 ")) {
                return upstream;
            }
        }

        pipeBidirectional(clientIn, clientOut, upIn, upOut);
        return upstream;
    }

    private Socket handleViaSocks5(
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes) throws IOException {
        HostPort hp = resolveTargetHostPort(method, target, headerStr);
        Socket upstream = new Socket();
        upstream.connect(new InetSocketAddress(upstreamHost, upstreamPort), CONNECT_TIMEOUT_MS);
        InputStream upIn = upstream.getInputStream();
        OutputStream upOut = upstream.getOutputStream();

        boolean hasAuth = !username.isEmpty() || !password.isEmpty();
        if (hasAuth) {
            upOut.write(new byte[]{0x05, 0x02, 0x00, 0x02});
        } else {
            upOut.write(new byte[]{0x05, 0x01, 0x00});
        }
        upOut.flush();

        byte[] greeting = readExact(upIn, 2);
        if (greeting[0] != 0x05) throw new IOException("Invalid SOCKS5 greeting version: " + greeting[0]);
        int chosen = greeting[1] & 0xFF;
        if (chosen == 0x02) {
            byte[] uBytes = username.getBytes(StandardCharsets.UTF_8);
            byte[] pBytes = password.getBytes(StandardCharsets.UTF_8);
            if (uBytes.length > 255 || pBytes.length > 255) {
                throw new IOException("SOCKS5 credentials exceed 255 bytes");
            }
            ByteArrayOutputStream authBuf = new ByteArrayOutputStream(3 + uBytes.length + pBytes.length);
            authBuf.write(0x01);
            authBuf.write(uBytes.length);
            authBuf.write(uBytes);
            authBuf.write(pBytes.length);
            authBuf.write(pBytes);
            upOut.write(authBuf.toByteArray());
            upOut.flush();

            byte[] authResp = readExact(upIn, 2);
            if (authResp[1] != 0x00) {
                sendHttpError(clientOut, "HTTP/1.1 407 Proxy Authentication Failed\r\n\r\n");
                throw new IOException("SOCKS5 auth failed: " + (authResp[1] & 0xFF));
            }
        } else if (chosen != 0x00) {
            throw new IOException("SOCKS5 unsupported auth method: " + chosen);
        }

        byte[] hostBytes = hp.host().getBytes(StandardCharsets.UTF_8);
        if (hostBytes.length > 255) throw new IOException("Host too long for SOCKS5");
        ByteArrayOutputStream req = new ByteArrayOutputStream(7 + hostBytes.length);
        req.write(0x05);
        req.write(0x01);
        req.write(0x00);
        req.write(0x03);
        req.write(hostBytes.length);
        req.write(hostBytes);
        req.write((hp.port() >> 8) & 0xFF);
        req.write(hp.port() & 0xFF);
        upOut.write(req.toByteArray());
        upOut.flush();

        byte[] rep = readExact(upIn, 4);
        if (rep[0] != 0x05 || rep[1] != 0x00) {
            sendHttpError(clientOut, "HTTP/1.1 502 Bad Gateway\r\n\r\n");
            throw new IOException("SOCKS5 CONNECT failed code=" + (rep[1] & 0xFF));
        }
        consumeSocks5BoundAddress(upIn, rep[3] & 0xFF);

        return finishSocksTunnel(clientIn, clientOut, upIn, upOut, upstream, method, target, headerStr, trailingBytes);
    }

    private Socket handleViaSocks4(
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes) throws IOException {
        HostPort hp = resolveTargetHostPort(method, target, headerStr);
        Socket upstream = new Socket();
        upstream.connect(new InetSocketAddress(upstreamHost, upstreamPort), CONNECT_TIMEOUT_MS);
        InputStream upIn = upstream.getInputStream();
        OutputStream upOut = upstream.getOutputStream();

        byte[] hostBytes = hp.host().getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream req = new ByteArrayOutputStream(12 + hostBytes.length);
        req.write(0x04);
        req.write(0x01);
        req.write((hp.port() >> 8) & 0xFF);
        req.write(hp.port() & 0xFF);
        req.write(new byte[]{0x00, 0x00, 0x00, 0x01});
        if (!username.isEmpty()) req.write(username.getBytes(StandardCharsets.UTF_8));
        req.write(0x00);
        req.write(hostBytes);
        req.write(0x00);
        upOut.write(req.toByteArray());
        upOut.flush();

        byte[] rep = readExact(upIn, 8);
        if (rep[1] != 0x5A) {
            sendHttpError(clientOut, "HTTP/1.1 502 Bad Gateway\r\n\r\n");
            throw new IOException("SOCKS4 CONNECT failed code=" + (rep[1] & 0xFF));
        }

        return finishSocksTunnel(clientIn, clientOut, upIn, upOut, upstream, method, target, headerStr, trailingBytes);
    }

    private Socket finishSocksTunnel(
            InputStream clientIn,
            OutputStream clientOut,
            InputStream upIn,
            OutputStream upOut,
            Socket upstream,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes) throws IOException {
        if ("CONNECT".equals(method)) {
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            clientOut.flush();
        } else {
            String directReq = rewritePlainHttpForDirectTunnel(method, target, headerStr);
            upOut.write(directReq.getBytes(StandardCharsets.ISO_8859_1));
            if (trailingBytes.length > 0) {
                upOut.write(trailingBytes);
            }
            upOut.flush();
        }
        pipeBidirectional(clientIn, clientOut, upIn, upOut);
        return upstream;
    }

    private Socket openUpstreamSocket() throws IOException {
        if ("https".equals(scheme)) {
            Socket plain = new Socket();
            plain.connect(new InetSocketAddress(upstreamHost, upstreamPort), CONNECT_TIMEOUT_MS);
            return PERMISSIVE_SSL_FACTORY.createSocket(plain, upstreamHost, upstreamPort, true);
        }
        Socket sock = new Socket();
        sock.connect(new InetSocketAddress(upstreamHost, upstreamPort), CONNECT_TIMEOUT_MS);
        return sock;
    }

    private String buildProxyAuthorizationHeader() {
        if (username.isEmpty() && password.isEmpty()) return "";
        String creds = username + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
    }

    private static String injectProxyAuthHeader(String headerStr, String authHeader, boolean forceClose) {
        String[] lines = headerStr.split("\r\n");
        StringBuilder sb = new StringBuilder(headerStr.length() + 96);
        sb.append(lines[0]).append("\r\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            String low = line.toLowerCase(Locale.ROOT);
            if (!authHeader.isEmpty() && low.startsWith("proxy-authorization:")) {
                continue;
            }
            if (forceClose && (low.startsWith("proxy-connection:") || low.startsWith("connection:"))) {
                continue;
            }
            sb.append(line).append("\r\n");
        }
        if (!authHeader.isEmpty()) {
            sb.append("Proxy-Authorization: ").append(authHeader).append("\r\n");
        }
        if (forceClose) {
            sb.append("Proxy-Connection: close\r\n");
        }
        sb.append("\r\n");
        return sb.toString();
    }

    private static String rewritePlainHttpForDirectTunnel(String method, String target, String headerStr) {
        String[] lines = headerStr.split("\r\n");
        String path = target;
        if (target.startsWith("http://") || target.startsWith("https://")) {
            try {
                URI u = URI.create(target);
                String p = u.getRawPath();
                if (p == null || p.isEmpty()) p = "/";
                if (u.getRawQuery() != null && !u.getRawQuery().isEmpty()) p += "?" + u.getRawQuery();
                path = p;
            } catch (Exception ignored) {
            }
        }
        String[] rlParts = lines[0].split(" ");
        String httpVer = rlParts.length >= 3 ? rlParts[2] : "HTTP/1.1";
        StringBuilder sb = new StringBuilder(headerStr.length());
        sb.append(method).append(' ').append(path).append(' ').append(httpVer).append("\r\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            String low = line.toLowerCase(Locale.ROOT);
            if (low.startsWith("proxy-authorization:") || low.startsWith("proxy-connection:")) continue;
            sb.append(line).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        return sb.toString();
    }

    private record HostPort(String host, int port) {}

    private static HostPort resolveTargetHostPort(String method, String target, String headerStr) throws IOException {
        if ("CONNECT".equals(method)) {
            int colon = target.lastIndexOf(':');
            if (colon <= 0) throw new IOException("Invalid CONNECT target: " + target);
            String host = target.substring(0, colon);
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            int port = Integer.parseInt(target.substring(colon + 1));
            return new HostPort(host, port);
        }
        if (target.startsWith("http://") || target.startsWith("https://")) {
            URI u = URI.create(target);
            int port = u.getPort();
            if (port <= 0) port = "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
            return new HostPort(u.getHost(), port);
        }
        for (String line : headerStr.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("host:")) {
                String hv = line.substring(5).trim();
                int colon = hv.lastIndexOf(':');
                if (colon > 0 && !hv.endsWith("]")) {
                    return new HostPort(hv.substring(0, colon), Integer.parseInt(hv.substring(colon + 1)));
                }
                return new HostPort(hv, 80);
            }
        }
        throw new IOException("Cannot determine host for target: " + target);
    }

    private static void consumeSocks5BoundAddress(InputStream in, int atyp) throws IOException {
        if (atyp == 0x01) {
            readExact(in, 4 + 2);
        } else if (atyp == 0x03) {
            int len = in.read();
            if (len < 0) throw new EOFException("SOCKS5 EOF reading domain len");
            readExact(in, len + 2);
        } else if (atyp == 0x04) {
            readExact(in, 16 + 2);
        }
    }

    private void pipeBidirectional(InputStream cIn, OutputStream cOut, InputStream uIn, OutputStream uOut) {
        Thread tUp = new Thread(() -> copyLoop(cIn, uOut), "relay-c2u");
        tUp.setDaemon(true);
        tUp.start();
        copyLoop(uIn, cOut);
        try {
            tUp.join(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void copyLoop(InputStream in, OutputStream out) {
        byte[] buf = new byte[16_384];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private record HeaderReadResult(byte[] headerBytes, byte[] trailingBytes) {}

    private static HeaderReadResult readHttpHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        byte[] tmp = new byte[1024];
        int match = 0;
        while (buf.size() < MAX_HEADER_BYTES) {
            int n = in.read(tmp);
            if (n < 0) {
                return buf.size() == 0 ? null : new HeaderReadResult(buf.toByteArray(), new byte[0]);
            }
            int prevSize = buf.size();
            buf.write(tmp, 0, n);
            byte[] all = buf.toByteArray();
            int searchStart = Math.max(0, prevSize - 3);
            for (int i = searchStart; i <= all.length - 4; i++) {
                if (all[i] == '\r' && all[i + 1] == '\n' && all[i + 2] == '\r' && all[i + 3] == '\n') {
                    int hdrLen = i + 4;
                    byte[] hdr = new byte[hdrLen];
                    System.arraycopy(all, 0, hdr, 0, hdrLen);
                    byte[] trailing = new byte[all.length - hdrLen];
                    if (trailing.length > 0) {
                        System.arraycopy(all, hdrLen, trailing, 0, trailing.length);
                    }
                    return new HeaderReadResult(hdr, trailing);
                }
            }
            match++;
            if (match > 256) break;
        }
        throw new IOException("HTTP header too large or malformed");
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException("Unexpected EOF");
            off += n;
        }
        return buf;
    }

    private static void sendHttpError(OutputStream out, String statusLineAndEnd) {
        try {
            out.write(statusLineAndEnd.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static SSLSocketFactory createPermissiveSslFactory() {
        try {
            TrustManager[] trustAll = new TrustManager[]{
                new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new SecureRandom());
            return sc.getSocketFactory();
        } catch (Exception e) {
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try { c.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(serverSocket);
        executor.shutdownNow();
    }
}
