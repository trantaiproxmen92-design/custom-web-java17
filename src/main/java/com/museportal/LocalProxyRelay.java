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
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Local HTTP loopback proxy that:
 * - Handles upstream authentication silently (Basic for HTTP/HTTPS, RFC 1929 for SOCKS5/SOCKS5H, plus AUTO fallback)
 *   so Chromium browsers never prompt for proxy credentials.
 * - Enforces Fail-Closed Kill-Switch when active (never falls back to DIRECT if upstream fails -> 502 Bad Gateway).
 * - Supports Strict Kill-Switch (returns 503 when proxy is deactivated for non-loopback hosts).
 * - Tracks live tunnel/traffic metrics and notifies Runtime Auto-Failover listeners when consecutive upstream failures
 *   reach the configured threshold.
 */
public final class LocalProxyRelay implements Closeable {
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int HEADER_TIMEOUT_MS = 20_000;
    private static final int MAX_HEADER_BYTES = 65_536;
    private static final SSLSocketFactory PERMISSIVE_SSL_FACTORY = createPermissiveSslFactory();

    public record UpstreamSpec(String rawUrl, String scheme, String host, int port, String username, String password) {}

    private final ServerSocket serverSocket;
    private volatile UpstreamSpec upstream;
    private volatile String lastError = "";
    private volatile boolean active = true;
    private volatile boolean killSwitch = true;
    private volatile boolean strictKillSwitch = false;
    private volatile boolean autoFailoverEnabled = true;
    private volatile int failoverFailureThreshold = 3;
    private volatile String acceptLanguageOverride = "";
    private volatile BiConsumer<Integer, String> upstreamFailureListener;

    private final AtomicLong totalTunnels = new AtomicLong(0);
    private final AtomicLong activeConnections = new AtomicLong(0);
    private final AtomicLong blockedByKillSwitch = new AtomicLong(0);
    private final AtomicLong bytesInTotal = new AtomicLong(0);
    private final AtomicLong bytesOutTotal = new AtomicLong(0);
    private final AtomicInteger consecutiveUpstreamFailures = new AtomicInteger(0);

    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "local-proxy-relay");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed = false;

    private LocalProxyRelay(ServerSocket serverSocket, UpstreamSpec upstream) {
        this.serverSocket = serverSocket;
        this.upstream = upstream;
    }

    public static UpstreamSpec parseUpstream(String rawProxyUrl) {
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
        return new UpstreamSpec(rawProxyUrl.trim(), scheme, host, port, user, pass);
    }

    public static LocalProxyRelay start(String rawProxyUrl) throws IOException {
        return startOnPort(rawProxyUrl, 0);
    }

    public static LocalProxyRelay startOnPort(String rawProxyUrl, int preferredPort) throws IOException {
        UpstreamSpec spec = parseUpstream(rawProxyUrl);
        ServerSocket ss = null;
        if (preferredPort >= 1024 && preferredPort <= 65535) {
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), preferredPort), 128);
            } catch (IOException ignored) {
                if (ss != null) {
                    closeQuietly(ss);
                    ss = null;
                }
            }
        }
        if (ss == null) {
            ss = new ServerSocket(0, 128, InetAddress.getLoopbackAddress());
        }
        LocalProxyRelay relay = new LocalProxyRelay(ss, spec);
        relay.startAcceptLoop();
        return relay;
    }

    public void updateUpstream(String rawProxyUrl) {
        this.upstream = parseUpstream(rawProxyUrl);
        this.lastError = "";
        this.consecutiveUpstreamFailures.set(0);
        this.active = true;
    }

    public void setActive(boolean active) {
        this.active = active;
        if (active) {
            this.consecutiveUpstreamFailures.set(0);
        }
    }

    public boolean isActive() {
        return active;
    }

    public void updateShieldPolicy(
            boolean killSwitch,
            boolean strictKillSwitch,
            boolean autoFailoverEnabled,
            int failoverFailureThreshold) {
        this.killSwitch = killSwitch;
        this.strictKillSwitch = strictKillSwitch;
        this.autoFailoverEnabled = autoFailoverEnabled;
        this.failoverFailureThreshold = Math.max(1, Math.min(20, failoverFailureThreshold));
    }

    public void applyShieldSettings(ProxyShieldService.Settings settings) {
        if (settings == null) return;
        updateShieldPolicy(
                settings.killSwitch,
                settings.strictKillSwitch,
                settings.autoFailover,
                settings.failoverThreshold
        );
    }

    public void setAcceptLanguageOverride(String acceptLanguage) {
        this.acceptLanguageOverride = acceptLanguage == null ? "" : acceptLanguage.trim();
    }

    public void setUpstreamFailureListener(BiConsumer<Integer, String> listener) {
        this.upstreamFailureListener = listener;
    }

    public int getConsecutiveUpstreamFailures() {
        return consecutiveUpstreamFailures.get();
    }

    public long getBlockedByKillSwitch() {
        return blockedByKillSwitch.get();
    }

    public Map<String, Object> getMetrics() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bridgeHost", "127.0.0.1");
        m.put("bridgePort", getLocalPort());
        m.put("active", active);
        m.put("killSwitch", killSwitch);
        m.put("strictKillSwitch", strictKillSwitch);
        m.put("autoFailover", autoFailoverEnabled);
        m.put("failoverThreshold", failoverFailureThreshold);
        m.put("activeConnections", activeConnections.get());
        m.put("totalTunnels", totalTunnels.get());
        m.put("blockedByKillSwitch", blockedByKillSwitch.get());
        m.put("bytesIn", bytesInTotal.get());
        m.put("bytesOut", bytesOutTotal.get());
        m.put("consecutiveUpstreamFailures", consecutiveUpstreamFailures.get());
        m.put("lastError", lastError == null ? "" : lastError);
        return m;
    }

    public boolean isClosed() {
        return closed || serverSocket.isClosed();
    }

    public String getRawProxyUrl() {
        UpstreamSpec spec = this.upstream;
        return spec != null ? spec.rawUrl() : "";
    }

    public String getLastError() {
        return lastError;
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
        Socket upstreamSock = null;
        OutputStream clientOut = null;
        boolean respondedToClient = false;
        UpstreamSpec spec = this.upstream;
        boolean proxyActive = this.active && spec != null;
        boolean ks = this.killSwitch;
        boolean strictKs = this.strictKillSwitch;
        activeConnections.incrementAndGet();
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(HEADER_TIMEOUT_MS);
            InputStream clientIn = client.getInputStream();
            clientOut = client.getOutputStream();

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
            totalTunnels.incrementAndGet();
            client.setSoTimeout(0);

            if (!proxyActive) {
                HostPort hp = resolveTargetHostPort(method, target, headerStr);
                if (strictKs && !isLoopbackHost(hp.host())) {
                    blockedByKillSwitch.incrementAndGet();
                    String err = "[Strict Kill-Switch] Proxy đang tắt — chặn kết nối trực tiếp để chống rò IP gốc";
                    this.lastError = err;
                    sendHttpError(clientOut, 503, "Service Unavailable", err);
                    respondedToClient = true;
                    return;
                }
                upstreamSock = handleDirect(hp, clientIn, clientOut, method, target, headerStr, hdr.trailingBytes());
                respondedToClient = true;
                return;
            }

            String acceptLang = this.acceptLanguageOverride;
            String s = spec.scheme();
            if ("socks5".equals(s) || "socks5h".equals(s)) {
                upstreamSock = handleViaSocks5(spec, clientIn, clientOut, method, target, headerStr, hdr.trailingBytes(), acceptLang);
            } else if ("socks4".equals(s) || "socks4a".equals(s)) {
                upstreamSock = handleViaSocks4(spec, clientIn, clientOut, method, target, headerStr, hdr.trailingBytes(), acceptLang);
            } else if ("auto".equals(s)) {
                upstreamSock = handleViaAuto(spec, clientIn, clientOut, method, target, headerStr, hdr.trailingBytes(), acceptLang);
            } else {
                upstreamSock = handleViaHttpProxy(spec, clientIn, clientOut, method, target, headerStr, hdr.trailingBytes(), acceptLang);
            }
            respondedToClient = true;
        } catch (Exception ex) {
            String msg = ex.getMessage();
            String errText = (msg != null && !msg.isBlank()) ? msg : ex.getClass().getSimpleName();
            this.lastError = errText;
            if (proxyActive) {
                if (ks) {
                    blockedByKillSwitch.incrementAndGet();
                }
                onUpstreamConnectFailure(errText);
            }
            if (!respondedToClient && clientOut != null) {
                String prefix = (proxyActive && ks) ? "[Kill-Switch] " : "";
                String hostLabel = spec != null ? (spec.host() + ":" + spec.port()) : "direct";
                sendBadGateway(clientOut, prefix + "Proxy relay failed (" + hostLabel + "): " + errText);
            }
        } finally {
            activeConnections.decrementAndGet();
            closeQuietly(upstreamSock);
            closeQuietly(client);
        }
    }

    private Socket handleDirect(
            HostPort hp,
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes) throws IOException {
        Socket directSock = new Socket();
        directSock.setTcpNoDelay(true);
        directSock.connect(new InetSocketAddress(hp.host(), hp.port()), CONNECT_TIMEOUT_MS);
        directSock.setSoTimeout(0);
        return finishDirectOrSocksTunnel(
                clientIn, clientOut, directSock.getInputStream(), directSock.getOutputStream(),
                directSock, method, target, headerStr, trailingBytes, "");
    }

    private Socket handleViaAuto(
            UpstreamSpec spec,
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes,
            String acceptLang) throws IOException {
        try {
            UpstreamSpec httpSpec = new UpstreamSpec(spec.rawUrl(), "http", spec.host(), spec.port(), spec.username(), spec.password());
            return handleViaHttpProxy(httpSpec, clientIn, clientOut, method, target, headerStr, trailingBytes, acceptLang);
        } catch (IOException httpErr) {
            UpstreamSpec socksSpec = new UpstreamSpec(spec.rawUrl(), "socks5h", spec.host(), spec.port(), spec.username(), spec.password());
            try {
                return handleViaSocks5(socksSpec, clientIn, clientOut, method, target, headerStr, trailingBytes, acceptLang);
            } catch (IOException socksErr) {
                throw new IOException("AUTO fallback failed (HTTP: " + httpErr.getMessage() + " | SOCKS5: " + socksErr.getMessage() + ")", socksErr);
            }
        }
    }

    private Socket handleViaHttpProxy(
            UpstreamSpec spec,
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes,
            String acceptLang) throws IOException {
        Socket upSock = openUpstreamSocket(spec);
        upSock.setTcpNoDelay(true);
        upSock.setSoTimeout(HEADER_TIMEOUT_MS);
        OutputStream upOut = upSock.getOutputStream();
        InputStream upIn = upSock.getInputStream();

        String authHeader = buildProxyAuthorizationHeader(spec);
        boolean forceClose = !"CONNECT".equals(method);
        String langOverride = forceClose ? acceptLang : "";
        String outboundHeader = injectProxyAuthHeader(headerStr, authHeader, forceClose, langOverride);
        byte[] outboundBytes = outboundHeader.getBytes(StandardCharsets.ISO_8859_1);
        upOut.write(outboundBytes);
        bytesOutTotal.addAndGet(outboundBytes.length);
        if (!"CONNECT".equals(method) && trailingBytes.length > 0) {
            upOut.write(trailingBytes);
            bytesOutTotal.addAndGet(trailingBytes.length);
        }
        upOut.flush();

        if ("CONNECT".equals(method)) {
            HeaderReadResult upResp = readHttpHeader(upIn);
            if (upResp == null) {
                closeQuietly(upSock);
                throw new EOFException("Upstream proxy closed during CONNECT");
            }
            String statusLine = new String(upResp.headerBytes(), StandardCharsets.ISO_8859_1).split("\r\n", 2)[0];
            if (!statusLine.contains(" 200 ")) {
                String errMsg = "Upstream CONNECT " + statusLine.trim();
                this.lastError = errMsg;
                if (this.killSwitch) {
                    blockedByKillSwitch.incrementAndGet();
                }
                onUpstreamConnectFailure(errMsg);
                if (statusLine.contains(" 407 ")) {
                    sendBadGateway(clientOut, (this.killSwitch ? "[Kill-Switch] " : "")
                            + "Upstream proxy rejected credentials (407 Proxy Auth Required)");
                } else {
                    clientOut.write(upResp.headerBytes());
                    if (upResp.trailingBytes().length > 0) {
                        clientOut.write(upResp.trailingBytes());
                    }
                    clientOut.flush();
                }
                return upSock;
            }
            consecutiveUpstreamFailures.set(0);
            clientOut.write(upResp.headerBytes());
            bytesInTotal.addAndGet(upResp.headerBytes().length);
            if (upResp.trailingBytes().length > 0) {
                clientOut.write(upResp.trailingBytes());
                bytesInTotal.addAndGet(upResp.trailingBytes().length);
            }
            clientOut.flush();
        } else {
            consecutiveUpstreamFailures.set(0);
        }

        upSock.setSoTimeout(0);
        pipeBidirectional(clientIn, clientOut, upIn, upOut);
        return upSock;
    }

    private Socket handleViaSocks5(
            UpstreamSpec spec,
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes,
            String acceptLang) throws IOException {
        HostPort hp = resolveTargetHostPort(method, target, headerStr);
        Socket upSock = new Socket();
        upSock.setTcpNoDelay(true);
        upSock.connect(new InetSocketAddress(spec.host(), spec.port()), CONNECT_TIMEOUT_MS);
        upSock.setSoTimeout(HEADER_TIMEOUT_MS);
        InputStream upIn = upSock.getInputStream();
        OutputStream upOut = upSock.getOutputStream();

        boolean hasAuth = !spec.username().isEmpty() || !spec.password().isEmpty();
        if (hasAuth) {
            upOut.write(new byte[]{0x05, 0x02, 0x00, 0x02});
        } else {
            upOut.write(new byte[]{0x05, 0x01, 0x00});
        }
        upOut.flush();

        byte[] greeting = readExact(upIn, 2);
        if (greeting[0] != 0x05) {
            closeQuietly(upSock);
            throw new IOException("Invalid SOCKS5 greeting version: " + greeting[0]);
        }
        int chosen = greeting[1] & 0xFF;
        if (chosen == 0x02) {
            byte[] uBytes = spec.username().getBytes(StandardCharsets.UTF_8);
            byte[] pBytes = spec.password().getBytes(StandardCharsets.UTF_8);
            if (uBytes.length > 255 || pBytes.length > 255) {
                closeQuietly(upSock);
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
                closeQuietly(upSock);
                throw new IOException("SOCKS5 authentication failed (" + (authResp[1] & 0xFF) + ")");
            }
        } else if (chosen != 0x00) {
            closeQuietly(upSock);
            throw new IOException("SOCKS5 unsupported auth method: " + chosen);
        }

        byte[] hostBytes = hp.host().getBytes(StandardCharsets.UTF_8);
        if (hostBytes.length > 255) {
            closeQuietly(upSock);
            throw new IOException("Host too long for SOCKS5");
        }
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
            closeQuietly(upSock);
            throw new IOException("SOCKS5 CONNECT failed code=" + (rep[1] & 0xFF));
        }
        consumeSocks5BoundAddress(upIn, rep[3] & 0xFF);
        consecutiveUpstreamFailures.set(0);
        upSock.setSoTimeout(0);

        return finishDirectOrSocksTunnel(
                clientIn, clientOut, upIn, upOut, upSock, method, target, headerStr, trailingBytes, acceptLang);
    }

    private Socket handleViaSocks4(
            UpstreamSpec spec,
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes,
            String acceptLang) throws IOException {
        HostPort hp = resolveTargetHostPort(method, target, headerStr);
        Socket upSock = new Socket();
        upSock.setTcpNoDelay(true);
        upSock.connect(new InetSocketAddress(spec.host(), spec.port()), CONNECT_TIMEOUT_MS);
        upSock.setSoTimeout(HEADER_TIMEOUT_MS);
        InputStream upIn = upSock.getInputStream();
        OutputStream upOut = upSock.getOutputStream();

        byte[] hostBytes = hp.host().getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream req = new ByteArrayOutputStream(12 + hostBytes.length);
        req.write(0x04);
        req.write(0x01);
        req.write((hp.port() >> 8) & 0xFF);
        req.write(hp.port() & 0xFF);
        req.write(new byte[]{0x00, 0x00, 0x00, 0x01});
        if (!spec.username().isEmpty()) req.write(spec.username().getBytes(StandardCharsets.UTF_8));
        req.write(0x00);
        req.write(hostBytes);
        req.write(0x00);
        upOut.write(req.toByteArray());
        upOut.flush();

        byte[] rep = readExact(upIn, 8);
        if (rep[1] != 0x5A) {
            closeQuietly(upSock);
            throw new IOException("SOCKS4 CONNECT failed code=" + (rep[1] & 0xFF));
        }
        consecutiveUpstreamFailures.set(0);
        upSock.setSoTimeout(0);

        return finishDirectOrSocksTunnel(
                clientIn, clientOut, upIn, upOut, upSock, method, target, headerStr, trailingBytes, acceptLang);
    }

    private Socket finishDirectOrSocksTunnel(
            InputStream clientIn,
            OutputStream clientOut,
            InputStream upIn,
            OutputStream upOut,
            Socket upstream,
            String method,
            String target,
            String headerStr,
            byte[] trailingBytes,
            String acceptLang) throws IOException {
        if ("CONNECT".equals(method)) {
            byte[] ok = "HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
            clientOut.write(ok);
            clientOut.flush();
        } else {
            String directReq = rewritePlainHttpForDirectTunnel(method, target, headerStr, acceptLang);
            byte[] reqBytes = directReq.getBytes(StandardCharsets.ISO_8859_1);
            upOut.write(reqBytes);
            bytesOutTotal.addAndGet(reqBytes.length);
            if (trailingBytes.length > 0) {
                upOut.write(trailingBytes);
                bytesOutTotal.addAndGet(trailingBytes.length);
            }
            upOut.flush();
        }
        pipeBidirectional(clientIn, clientOut, upIn, upOut);
        return upstream;
    }

    private void onUpstreamConnectFailure(String errMsg) {
        int fails = consecutiveUpstreamFailures.incrementAndGet();
        BiConsumer<Integer, String> listener = this.upstreamFailureListener;
        if (listener != null && this.autoFailoverEnabled && fails >= this.failoverFailureThreshold) {
            executor.execute(() -> {
                try {
                    listener.accept(fails, errMsg == null ? "Upstream connection failed" : errMsg);
                } catch (Exception ignored) {
                }
            });
        }
    }

    private static Socket openUpstreamSocket(UpstreamSpec spec) throws IOException {
        if ("https".equals(spec.scheme())) {
            Socket plain = new Socket();
            plain.connect(new InetSocketAddress(spec.host(), spec.port()), CONNECT_TIMEOUT_MS);
            return PERMISSIVE_SSL_FACTORY.createSocket(plain, spec.host(), spec.port(), true);
        }
        Socket sock = new Socket();
        sock.connect(new InetSocketAddress(spec.host(), spec.port()), CONNECT_TIMEOUT_MS);
        return sock;
    }

    private static String buildProxyAuthorizationHeader(UpstreamSpec spec) {
        if (spec.username().isEmpty() && spec.password().isEmpty()) return "";
        String creds = spec.username() + ":" + spec.password();
        return "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
    }

    private static String injectProxyAuthHeader(
            String headerStr, String authHeader, boolean forceClose, String acceptLangOverride) {
        String[] lines = headerStr.split("\r\n");
        StringBuilder sb = new StringBuilder(headerStr.length() + 128);
        sb.append(lines[0]).append("\r\n");
        boolean hasLangOverride = acceptLangOverride != null && !acceptLangOverride.isBlank();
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
            if (hasLangOverride && low.startsWith("accept-language:")) {
                continue;
            }
            sb.append(line).append("\r\n");
        }
        if (!authHeader.isEmpty()) {
            sb.append("Proxy-Authorization: ").append(authHeader).append("\r\n");
        }
        if (hasLangOverride) {
            sb.append("Accept-Language: ").append(acceptLangOverride).append("\r\n");
        }
        if (forceClose) {
            sb.append("Proxy-Connection: close\r\n");
            sb.append("Connection: close\r\n");
        }
        sb.append("\r\n");
        return sb.toString();
    }

    private static String rewritePlainHttpForDirectTunnel(
            String method, String target, String headerStr, String acceptLangOverride) {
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
        StringBuilder sb = new StringBuilder(headerStr.length() + 64);
        sb.append(method).append(' ').append(path).append(' ').append(httpVer).append("\r\n");
        boolean hasLangOverride = acceptLangOverride != null && !acceptLangOverride.isBlank();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            String low = line.toLowerCase(Locale.ROOT);
            if (low.startsWith("proxy-authorization:") || low.startsWith("proxy-connection:")) continue;
            if (hasLangOverride && low.startsWith("accept-language:")) continue;
            sb.append(line).append("\r\n");
        }
        if (hasLangOverride) {
            sb.append("Accept-Language: ").append(acceptLangOverride).append("\r\n");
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

    private static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || h.startsWith("127.");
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
        Thread tUp = new Thread(() -> copyLoop(cIn, uOut, bytesOutTotal), "relay-c2u");
        tUp.setDaemon(true);
        tUp.start();
        copyLoop(uIn, cOut, bytesInTotal);
        try {
            tUp.join(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void copyLoop(InputStream in, OutputStream out, AtomicLong counter) {
        byte[] buf = new byte[16_384];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
                if (counter != null) {
                    counter.addAndGet(n);
                }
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

    private static void sendBadGateway(OutputStream out, String message) {
        sendHttpError(out, 502, "Bad Gateway", message == null ? "Proxy Bad Gateway" : message);
    }

    private static void sendHttpError(OutputStream out, int code, String reason, String message) {
        String body = message == null ? reason : message;
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason
                + "\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        try {
            out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
            out.write(b);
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
