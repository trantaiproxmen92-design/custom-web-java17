package com.museportal;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cau noi HTTP/SSE giua Giao dien Web Java 17 va loi Python muse2api.
 */
public final class MuseApiProxy {
    private final PortalConfig config;
    private final HttpClient httpClient;
    private final PythonCoreManager pythonCore;
    private final FreeProxyService freeProxyService;
    private final BrowserLauncherService browserLauncher;
    private final CharacterVaultService characterVault;
    private final ScriptStudioService scriptStudio;
    private final AtomicReference<String> cachedApiKey = new AtomicReference<>("");

    public MuseApiProxy(
            PortalConfig config,
            HttpClient httpClient,
            PythonCoreManager pythonCore,
            FreeProxyService freeProxyService,
            BrowserLauncherService browserLauncher,
            CharacterVaultService characterVault,
            ScriptStudioService scriptStudio) {
        this.config = config;
        this.httpClient = httpClient;
        this.pythonCore = pythonCore;
        this.freeProxyService = freeProxyService;
        this.browserLauncher = browserLauncher;
        this.characterVault = characterVault;
        this.scriptStudio = scriptStudio;
    }

    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase();
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getRawQuery();
        String qs = (query != null && !query.isEmpty()) ? ("?" + query) : "";

        if ("OPTIONS".equals(method)) {
            addCorsHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(204, -1);
            return;
        }

        try {
            // 1. He thong Java 17 & quan ly loi Python
            if ("/api/system/status".equals(path) && "GET".equals(method)) {
                sendJson(exchange, 200, buildSystemStatus());
                return;
            }
            if ("/api/system/config".equals(path) && "POST".equals(method)) {
                handleUpdateConfig(exchange);
                return;
            }
            if ("/api/system/python/start".equals(path) && "POST".equals(method)) {
                sendJson(exchange, 200, pythonCore.start());
                return;
            }
            if ("/api/system/python/stop".equals(path) && "POST".equals(method)) {
                sendJson(exchange, 200, pythonCore.stop());
                return;
            }
            if ("/api/system/python/restart".equals(path) && "POST".equals(method)) {
                sendJson(exchange, 200, pythonCore.restart());
                return;
            }
            if ("/api/system/python/logs".equals(path) && "GET".equals(method)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("logs", pythonCore.getLogs());
                sendJson(exchange, 200, body);
                return;
            }

            // 1b. Kho Proxy mien phi (DEFAULT_PUBLIC_SOURCES)
            if (path.equals("/api/free-proxies") || path.startsWith("/api/free-proxies/")) {
                handleFreeProxies(exchange, method, path, query);
                return;
            }

            // 1c. Mo trinh duyet Antidetect + Proxy theo port & tai khoan
            if ("/api/browser/launch".equals(path) && "POST".equals(method)) {
                byte[] raw = exchange.getRequestBody().readAllBytes();
                int port = 9222;
                String targetUrl = "https://muse.ai";
                String proxy = "";
                String accountId = "";
                String proxyId = "";
                if (raw.length > 0) {
                    Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                    if (body.get("port") instanceof Number n) port = n.intValue();
                    targetUrl = LocalJson.getString(body, "url", "https://muse.ai");
                    proxy = LocalJson.getString(body, "proxy", "");
                    accountId = LocalJson.getString(body, "accountId", "");
                    proxyId = LocalJson.getString(body, "proxyId", "");
                }
                sendJson(exchange, 200, browserLauncher.launch(port, targetUrl, proxy, accountId, proxyId));
                return;
            }

            // 1d. Kho Nhan Vat & Tao Video Kich Ban
            if (path.startsWith("/character-images/") && "GET".equals(method)) {
                String fn = path.substring("/character-images/".length());
                byte[] img = characterVault.readImageBytes(fn);
                if (img == null) {
                    sendError(exchange, 404, "Không tìm thấy ảnh nhân vật");
                    return;
                }
                String ct = fn.endsWith(".jpg") || fn.endsWith(".jpeg") ? "image/jpeg"
                        : (fn.endsWith(".webp") ? "image/webp" : "image/png");
                exchange.getResponseHeaders().set("Content-Type", ct);
                exchange.sendResponseHeaders(200, img.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(img);
                }
                return;
            }
            if (path.startsWith("/merged/") && "GET".equals(method)) {
                String fn = path.substring("/merged/".length());
                byte[] vid = scriptStudio.readMergedBytes(fn);
                if (vid == null) {
                    sendError(exchange, 404, "Không tìm thấy video đã ghép");
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "video/mp4");
                exchange.sendResponseHeaders(200, vid.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(vid);
                }
                return;
            }
            if (path.equals("/api/characters") || path.startsWith("/api/characters/")) {
                handleCharacters(exchange, method, path, query);
                return;
            }
            if (path.startsWith("/api/script-video/")) {
                handleScriptVideo(exchange, method, path);
                return;
            }

            // 2. Public media & voice preview proxies
            if (path.startsWith("/v1/media/") || path.startsWith("/media/")) {
                String targetPath = path.startsWith("/v1/") ? path : ("/v1" + path);
                forwardRequest(exchange, method, targetPath + qs, false, false);
                return;
            }
            if (path.startsWith("/v1/voice-previews/") || path.startsWith("/voice-previews/")) {
                String targetPath = path.startsWith("/v1/") ? path : ("/v1" + path);
                forwardRequest(exchange, method, targetPath + qs, false, false);
                return;
            }

            // 3. OpenAI /v1/* proxies (tu dong chen Bearer API Key)
            if ("/api/models".equals(path)) {
                forwardRequest(exchange, method, "/v1/models" + qs, true, false);
                return;
            }
            if ("/api/chat/completions".equals(path)) {
                forwardChatStream(exchange, "/v1/chat/completions" + qs);
                return;
            }
            if (path.startsWith("/api/images/")) {
                String suffix = path.substring("/api/images".length());
                forwardRequest(exchange, method, "/v1/images" + suffix + qs, true, false);
                return;
            }
            if (path.startsWith("/api/videos")) {
                String suffix = path.substring("/api/videos".length());
                if ("POST".equals(method) && (suffix.isEmpty() || "/generations".equals(suffix))) {
                    handleCreateVideoWithFailover(exchange, "/v1/videos" + suffix + qs);
                    return;
                }
                if ("GET".equals(method) && suffix.length() > 1 && suffix.indexOf('/', 1) < 0) {
                    handleGetVideoEnriched(exchange, suffix.substring(1));
                    return;
                }
                forwardRequest(exchange, method, "/v1/videos" + suffix + qs, true, false);
                return;
            }
            if (path.equals("/api/voices") || path.startsWith("/api/voices/")) {
                String suffix = path.substring("/api/voices".length());
                forwardRequest(exchange, method, "/v1/audio/voices" + suffix + qs, true, false);
                return;
            }
            if ("/api/audio/speech".equals(path)) {
                forwardRequest(exchange, method, "/v1/audio/speech" + qs, true, false);
                return;
            }

            // 4. Admin Console API proxies
            if ("/api/admin/accounts".equals(path) && "POST".equals(method)) {
                handleAccountCreateWithAutoProxy(exchange);
                return;
            }
            if (path.startsWith("/api/admin/accounts/") && "PATCH".equals(method)) {
                handleAccountPatchWithAutoProxy(exchange, path);
                return;
            }
            if (path.startsWith("/api/admin/")) {
                String targetPath = path.substring("/api".length()) + qs;
                if ("/api/admin/apikey/rotate".equals(path)) {
                    cachedApiKey.set("");
                }
                forwardRequest(exchange, method, targetPath, false, false);
                return;
            }

            sendError(exchange, 404, "Không tìm thấy endpoint: " + path);
        } catch (java.net.ConnectException e) {
            sendError(exchange, 503, "Không thể kết nối tới lõi Python (muse2api) tại "
                    + config.getPythonBaseUrl() + ". Vui lòng khởi động lõi Python ở trang Tổng quan.");
        } catch (Exception e) {
            sendError(exchange, 502, "Lỗi cầu nối Java-Python: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void handleCreateVideoWithFailover(HttpExchange exchange, String targetPathAndQuery)
            throws IOException, InterruptedException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = raw.length > 0
                ? new LinkedHashMap<>(LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8)))
                : new LinkedHashMap<>();

        String preferredAccountId = LocalJson.getString(body, "account_id", "").trim();
        String preferredProxyId = LocalJson.getString(body, "proxy_id", "").trim();
        body.remove("account_id");
        body.remove("proxy_id");
        byte[] forwardBytes = LocalJson.stringify(body).getBytes(StandardCharsets.UTF_8);

        java.util.Set<String> triedProxies = new java.util.HashSet<>();
        HttpResponse<byte[]> lastResp = null;
        String assignedInfo = "";

        int maxAttempts = preferredProxyId.isEmpty() ? 3 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            Map<String, String> pick = assignProxyForVideo(preferredAccountId, preferredProxyId, triedProxies);
            if (!pick.isEmpty()) {
                assignedInfo = pick.getOrDefault("info", "");
                String pid = pick.getOrDefault("proxyId", "");
                if (!pid.isEmpty()) triedProxies.add(pid);
            }

            HttpRequest.Builder reqB = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + targetPathAndQuery))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(forwardBytes));
            String apiKey = resolveApiKey();
            if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

            lastResp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (lastResp.statusCode() < 500) {
                break;
            }
        }

        Headers respHeaders = exchange.getResponseHeaders();
        addCorsHeaders(respHeaders);
        if (!assignedInfo.isEmpty()) {
            respHeaders.set("X-Auto-Proxy", assignedInfo);
        }
        String ct = lastResp != null
                ? lastResp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8")
                : "application/json; charset=utf-8";
        respHeaders.set("Content-Type", ct);
        byte[] outBytes = lastResp != null ? lastResp.body() : new byte[0];
        int code = lastResp != null ? lastResp.statusCode() : 502;
        exchange.sendResponseHeaders(code, outBytes.length == 0 ? -1 : outBytes.length);
        if (outBytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(outBytes);
            }
        }
    }

    private void handleGetVideoEnriched(HttpExchange exchange, String taskId)
            throws IOException, InterruptedException {
        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/" + taskId))
                .timeout(Duration.ofSeconds(15))
                .GET();
        String apiKey = resolveApiKey();
        if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 200) {
            try {
                Map<String, Object> videoJson = new LinkedHashMap<>(LocalJson.parseObject(resp.body()));
                Map<String, Object> taskMeta = fetchAdminJson("/admin/tasks/" + taskId);
                if (!taskMeta.isEmpty()) {
                    videoJson.put("session_id", LocalJson.getString(taskMeta, "session_id", ""));
                    videoJson.put("account_id", LocalJson.getString(taskMeta, "account_id", ""));
                    videoJson.put("account_label", LocalJson.getString(taskMeta, "account_label", ""));
                }
                sendJson(exchange, 200, videoJson);
                return;
            } catch (Exception ignored) {
            }
        }
        byte[] bytes = resp.body() != null ? resp.body().getBytes(StandardCharsets.UTF_8) : new byte[0];
        addCorsHeaders(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(resp.statusCode(), bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> assignProxyForVideo(
            String preferredAccountId, String preferredProxyId, java.util.Set<String> excludeProxyIds) {
        try {
            Map<String, Object> proxiesRoot = fetchAdminJson("/admin/proxies");
            java.util.List<Map<String, Object>> proxies = new java.util.ArrayList<>();
            if (proxiesRoot.get("proxies") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) proxies.add((Map<String, Object>) m);
                }
            }

            Map<String, Object> chosenProxy = null;
            if (!preferredProxyId.isEmpty()) {
                for (Map<String, Object> p : proxies) {
                    if (preferredProxyId.equals(LocalJson.getString(p, "id", ""))) {
                        chosenProxy = p;
                        break;
                    }
                }
            } else {
                chosenProxy = findLowestLatencyAliveProxy(proxies, true, excludeProxyIds);
                if (chosenProxy == null && excludeProxyIds.isEmpty()) {
                    try {
                        freeProxyService.promoteBestProxies(1, "");
                        proxiesRoot = fetchAdminJson("/admin/proxies");
                        proxies.clear();
                        if (proxiesRoot.get("proxies") instanceof java.util.List<?> list2) {
                            for (Object o : list2) {
                                if (o instanceof Map<?, ?> m) proxies.add((Map<String, Object>) m);
                            }
                        }
                        chosenProxy = findLowestLatencyAliveProxy(proxies, true, excludeProxyIds);
                    } catch (Exception ignored) {
                    }
                }
                if (chosenProxy == null) {
                    chosenProxy = findLowestLatencyAliveProxy(proxies, false, excludeProxyIds);
                }
            }

            Map<String, Object> accountsRoot = fetchAdminJson("/admin/accounts");
            if (!(accountsRoot.get("accounts") instanceof java.util.List<?> accList) || accList.isEmpty()) {
                return Map.of();
            }

            Map<String, Object> targetAcc = null;
            for (Object o : accList) {
                if (!(o instanceof Map<?, ?> rawAcc)) continue;
                Map<String, Object> acc = (Map<String, Object>) rawAcc;
                String id = LocalJson.getString(acc, "id", "");
                if (!preferredAccountId.isEmpty()) {
                    if (preferredAccountId.equals(id)) {
                        targetAcc = acc;
                        break;
                    }
                    continue;
                }
                boolean enabled = Boolean.TRUE.equals(acc.get("enabled"));
                String status = LocalJson.getString(acc, "status", "");
                if (!enabled || "expired".equals(status) || "resetting".equals(status)) continue;
                if (targetAcc == null || "healthy".equals(status)) {
                    targetAcc = acc;
                    if ("healthy".equals(status)) break;
                }
            }
            if (targetAcc == null) {
                return Map.of();
            }

            String accId = LocalJson.getString(targetAcc, "id", "");
            String accLabel = LocalJson.getString(targetAcc, "label", accId);
            String currentProxyId = LocalJson.getString(targetAcc, "proxy_id", "");

            if (chosenProxy != null) {
                String bestProxyId = LocalJson.getString(chosenProxy, "id", "");
                String bestProxyMasked = LocalJson.getString(chosenProxy, "proxy_masked", bestProxyId);
                int bestLatency = getInt(chosenProxy, "latency_ms", 0);
                if (!bestProxyId.equals(currentProxyId)) {
                    String patchBody = LocalJson.stringify(Map.of("proxy_id", bestProxyId));
                    HttpRequest patchReq = HttpRequest.newBuilder()
                            .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts/" + accId))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .method("PATCH", HttpRequest.BodyPublishers.ofString(patchBody))
                            .build();
                    httpClient.send(patchReq, HttpResponse.BodyHandlers.ofString());
                }
                String info = bestProxyMasked + " (" + bestLatency + " ms) · " + accLabel;
                pythonCore.appendLog("[Video AI] Chọn proxy: " + info);
                return Map.of("proxyId", bestProxyId, "accountId", accId, "info", info);
            }
            return Map.of("accountId", accId, "info", "Trực tiếp · " + accLabel);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Map<String, Object> fetchAdminJson(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
            return LocalJson.parseObject(resp.body());
        }
        return Map.of();
    }

    private static Map<String, Object> findLowestLatencyAliveProxy(
            java.util.List<Map<String, Object>> proxies,
            boolean requireIdle,
            java.util.Set<String> excludeProxyIds) {
        Map<String, Object> best = null;
        int bestLat = Integer.MAX_VALUE;
        for (Map<String, Object> p : proxies) {
            String pid = LocalJson.getString(p, "id", "");
            if (excludeProxyIds != null && excludeProxyIds.contains(pid)) continue;
            if (!"alive".equals(LocalJson.getString(p, "status", ""))) continue;
            String scheme = LocalJson.getString(p, "scheme", "").toLowerCase();
            if (!"http".equals(scheme) && !"https".equals(scheme)) continue;
            if (requireIdle && getInt(p, "account_count", 0) > 0) continue;
            int lat = getInt(p, "latency_ms", Integer.MAX_VALUE);
            if (lat <= 0) lat = Integer.MAX_VALUE - 1;
            if (best == null || lat < bestLat) {
                best = p;
                bestLat = lat;
            }
        }
        return best;
    }

    private static int getInt(Map<String, Object> map, String key, int fallback) {
        Object v = map.get(key);
        if (v instanceof Number n) return n.intValue();
        return fallback;
    }

    private void handleAccountCreateWithAutoProxy(HttpExchange exchange) throws IOException, InterruptedException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = new LinkedHashMap<>(LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8)));
        String pid = LocalJson.getString(body, "proxy_id", "").trim();
        if (pid.isEmpty()) {
            String bestId = resolveBestAliveProxyId();
            if (!bestId.isEmpty()) body.put("proxy_id", bestId);
        }
        forwardJsonToAdmin(exchange, "POST", "/admin/accounts", body);
    }

    private void handleAccountPatchWithAutoProxy(HttpExchange exchange, String path)
            throws IOException, InterruptedException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = new LinkedHashMap<>(LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8)));
        if (Boolean.TRUE.equals(body.remove("autoBestProxy"))) {
            String bestId = resolveBestAliveProxyId();
            if (!bestId.isEmpty()) body.put("proxy_id", bestId);
        }
        String targetPath = path.substring("/api".length());
        forwardJsonToAdmin(exchange, "PATCH", targetPath, body);
    }

    @SuppressWarnings("unchecked")
    private String resolveBestAliveProxyId() {
        try {
            Map<String, Object> proxiesRoot = fetchAdminJson("/admin/proxies");
            java.util.List<Map<String, Object>> proxies = new java.util.ArrayList<>();
            if (proxiesRoot.get("proxies") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) proxies.add((Map<String, Object>) m);
                }
            }
            Map<String, Object> best = findLowestLatencyAliveProxy(proxies, false, java.util.Set.of());
            if (best == null) {
                try {
                    freeProxyService.promoteBestProxies(1, "");
                    proxiesRoot = fetchAdminJson("/admin/proxies");
                    proxies.clear();
                    if (proxiesRoot.get("proxies") instanceof java.util.List<?> list2) {
                        for (Object o : list2) {
                            if (o instanceof Map<?, ?> m) proxies.add((Map<String, Object>) m);
                        }
                    }
                    best = findLowestLatencyAliveProxy(proxies, false, java.util.Set.of());
                } catch (Exception ignored) {
                }
            }
            return best != null ? LocalJson.getString(best, "id", "") : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void forwardJsonToAdmin(HttpExchange exchange, String method, String targetPath, Map<String, Object> body)
            throws IOException, InterruptedException {
        byte[] bytes = LocalJson.stringify(body).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + targetPath))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
        addCorsHeaders(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] out = resp.body();
        exchange.sendResponseHeaders(resp.statusCode(), out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        }
    }

    private void handleCharacters(HttpExchange exchange, String method, String path, String query) throws Exception {
        if ("/api/characters".equals(path) && "GET".equals(method)) {
            String group = "";
            String category = "";
            String q = "";
            if (query != null) {
                for (String part : query.split("&")) {
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        String k = part.substring(0, eq);
                        String v = java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                        if ("group".equals(k)) group = v;
                        if ("category".equals(k)) category = v;
                        if ("q".equals(k)) q = v;
                    }
                }
            }
            sendJson(exchange, 200, characterVault.list(group, category, q));
            return;
        }
        if ("/api/characters/generate-image".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
            String dataUrl = generateCharacterImageDataUrl(body);
            sendJson(exchange, 200, Map.of("ok", true, "imageData", dataUrl));
            return;
        }
        if ("/api/characters".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = new LinkedHashMap<>(LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8)));
            String imgData = LocalJson.getString(body, "imageData", "").trim();
            String imgUrl = LocalJson.getString(body, "imageUrl", "").trim();
            if (imgData.isEmpty() && imgUrl.isEmpty() && !Boolean.FALSE.equals(body.get("autoGenerateImage"))) {
                try {
                    String generated = generateCharacterImageDataUrl(body);
                    if (!generated.isEmpty()) body.put("imageData", generated);
                } catch (Exception ignored) {
                }
            }
            sendJson(exchange, 200, characterVault.upsert(body));
            return;
        }
        if (path.startsWith("/api/characters/") && "DELETE".equals(method)) {
            String id = path.substring("/api/characters/".length());
            sendJson(exchange, 200, characterVault.delete(id));
            return;
        }
        sendError(exchange, 404, "Không tìm thấy endpoint nhân vật: " + path);
    }

    private String suggestMovieMessage(String movieTitle, String genre, String apiKey)
            throws IOException, InterruptedException {
        Map<String, Object> chatBody = new LinkedHashMap<>();
        chatBody.put("model", "muse-spark");
        chatBody.put("stream", false);
        chatBody.put("temperature", 0.7);
        chatBody.put("messages", java.util.List.of(
                Map.of("role", "system", "content",
                        "Bạn là biên kịch phim ngắn Việt Nam. Hãy viết 1 thông điệp phim ngắn gọn (2-3 câu) phù hợp với thể loại được yêu cầu, sâu sắc, tự nhiên. Chỉ trả về nội dung thông điệp."),
                Map.of("role", "user", "content", "Viết thông điệp cho phim thể loại [" + genre + "] có tên: \"" + movieTitle + "\"")
        ));

        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofMinutes(1))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(chatBody)));
        if (apiKey != null && !apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Muse AI lỗi (HTTP " + resp.statusCode() + ")");
        }
        Map<String, Object> root = LocalJson.parseObject(resp.body());
        if (root.get("choices") instanceof java.util.List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> c0 && c0.get("message") instanceof Map<?, ?> msg) {
            Object content = msg.get("content");
            if (content != null) return String.valueOf(content).trim();
        }
        throw new IllegalStateException("Không nhận được thông điệp từ Muse AI.");
    }

    private String generateCharacterImageDataUrl(Map<String, Object> body) throws IOException, InterruptedException {
        String name = LocalJson.getString(body, "name", "").trim();
        String category = LocalJson.getString(body, "category", "Nhân vật").trim();
        String desc = LocalJson.getString(body, "description", "").trim();
        String prompt = "Character/asset reference sheet, clean lighting, sharp details (" + category + "): "
                + name + ". " + desc;

        Map<String, Object> imgReq = new LinkedHashMap<>();
        imgReq.put("model", "muse-image");
        imgReq.put("prompt", prompt);
        imgReq.put("aspect_ratio", "1:1");
        imgReq.put("n", 1);
        imgReq.put("response_format", "url");

        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/images/generations"))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(imgReq)));
        String apiKey = resolveApiKey();
        if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

        HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Muse AI tạo ảnh thất bại (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        Map<String, Object> root = LocalJson.parseObject(resp.body());
        if (root.get("data") instanceof java.util.List<?> list && !list.isEmpty()
                && list.get(0) instanceof Map<?, ?> item) {
            Object urlObj = item.get("url");
            if (urlObj != null) {
                String url = String.valueOf(urlObj);
                HttpRequest dl = HttpRequest.newBuilder().uri(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build();
                HttpResponse<byte[]> dlResp = httpClient.send(dl, HttpResponse.BodyHandlers.ofByteArray());
                if (dlResp.statusCode() == 200 && dlResp.body().length > 0) {
                    String ct = dlResp.headers().firstValue("Content-Type").orElse("image/png");
                    if (ct.contains(";")) ct = ct.substring(0, ct.indexOf(';')).trim();
                    return "data:" + ct + ";base64," + java.util.Base64.getEncoder().encodeToString(dlResp.body());
                }
            }
        }
        throw new IllegalStateException("Không nhận được ảnh từ Muse AI.");
    }

    @SuppressWarnings("unchecked")
    private void handleScriptVideo(HttpExchange exchange, String method, String path) throws Exception {
        if ("/api/script-video/saved".equals(path) && "GET".equals(method)) {
            sendJson(exchange, 200, scriptStudio.listSavedScripts());
            return;
        }
        if (path.startsWith("/api/script-video/saved/") && "DELETE".equals(method)) {
            String id = path.substring("/api/script-video/saved/".length());
            sendJson(exchange, 200, scriptStudio.deleteSavedScript(id));
            return;
        }
        if (!"POST".equals(method)) {
            sendError(exchange, 405, "Chỉ hỗ trợ POST");
            return;
        }
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = raw.length > 0
                ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                : Map.of();

        if ("/api/script-video/saved".equals(path)) {
            sendJson(exchange, 200, scriptStudio.saveScript(body));
            return;
        }
        if ("/api/script-video/suggest-message".equals(path)) {
            String movieTitle = LocalJson.getString(body, "movieTitle", "").trim();
            String genre = LocalJson.getString(body, "genre", "Chính kịch (Đời thường)").trim();
            if (movieTitle.isEmpty()) {
                sendError(exchange, 400, "Vui lòng nhập TÊN PHIM trước.");
                return;
            }
            String suggested = suggestMovieMessage(movieTitle, genre, resolveApiKey());
            sendJson(exchange, 200, Map.of("ok", true, "message", suggested));
            return;
        }
        if ("/api/script-video/plan".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "");
            String prxId = LocalJson.getString(body, "proxy_id", "");
            assignProxyForVideo(accId, prxId, java.util.Set.of());
            sendJson(exchange, 200, scriptStudio.generatePlan(body, resolveApiKey()));
            return;
        }
        if ("/api/script-video/render-scene".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "");
            String prxId = LocalJson.getString(body, "proxy_id", "");
            assignProxyForVideo(accId, prxId, java.util.Set.of());

            String prompt = scriptStudio.buildSceneVideoPrompt(body);
            String aspectRatio = LocalJson.getString(body, "aspectRatio", "9:16");
            java.util.List<String> refImages = new java.util.ArrayList<>();
            if (body.get("referenceImages") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    String u = String.valueOf(o).trim();
                    if (u.isEmpty()) continue;
                    if (u.startsWith("/character-images/")) {
                        String dataUrl = characterVault.getImageDataUrlIfLocal(u);
                        if (!dataUrl.isEmpty()) refImages.add(dataUrl);
                    } else if (u.startsWith("/media/") || u.startsWith("/v1/media/")
                            || u.startsWith("http://127.0.0.1") || u.startsWith("http://localhost")) {
                        String full = u.startsWith("http")
                                ? u
                                : (config.getPythonBaseUrl() + (u.startsWith("/v1/") ? u : "/v1" + u));
                        try {
                            HttpRequest imgReq = HttpRequest.newBuilder()
                                    .uri(URI.create(full)).timeout(Duration.ofSeconds(15)).GET().build();
                            HttpResponse<byte[]> imgResp = httpClient.send(imgReq, HttpResponse.BodyHandlers.ofByteArray());
                            if (imgResp.statusCode() == 200 && imgResp.body().length > 0) {
                                String ct = imgResp.headers().firstValue("Content-Type").orElse("image/png");
                                if (ct.contains(";")) ct = ct.substring(0, ct.indexOf(';')).trim();
                                String b64 = java.util.Base64.getEncoder().encodeToString(imgResp.body());
                                refImages.add("data:" + ct + ";base64," + b64);
                            }
                        } catch (Exception ignored) {
                        }
                    } else {
                        refImages.add(u);
                    }
                }
            }

            Map<String, Object> vidReq = new LinkedHashMap<>();
            vidReq.put("model", "muse-video");
            vidReq.put("prompt", prompt);
            vidReq.put("duration", 10);
            vidReq.put("aspect_ratio", aspectRatio);
            if (!refImages.isEmpty()) {
                vidReq.put("images", refImages);
            }

            HttpRequest.Builder reqB = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/generations"))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(vidReq)));
            String apiKey = resolveApiKey();
            if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

            HttpResponse<byte[]> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofByteArray());
            addCorsHeaders(exchange.getResponseHeaders());
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            byte[] outBytes = resp.body();
            exchange.sendResponseHeaders(resp.statusCode(), outBytes.length == 0 ? -1 : outBytes.length);
            if (outBytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(outBytes);
                }
            }
            return;
        }
        if ("/api/script-video/srt".equals(path)) {
            String srt = scriptStudio.generateSrt(body);
            byte[] bytes = srt.getBytes(StandardCharsets.UTF_8);
            addCorsHeaders(exchange.getResponseHeaders());
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"phu-de.srt\"");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
            return;
        }
        if ("/api/script-video/merge".equals(path)) {
            java.util.List<String> urls = new java.util.ArrayList<>();
            if (body.get("urls") instanceof java.util.List<?> list) {
                for (Object o : list) urls.add(String.valueOf(o));
            }
            String title = LocalJson.getString(body, "title", "tap-phim");
            sendJson(exchange, 200, scriptStudio.mergeScenesFfmpeg(urls, title));
            return;
        }
        sendError(exchange, 404, "Không tìm thấy endpoint script-video: " + path);
    }

    private void handleFreeProxies(HttpExchange exchange, String method, String path, String query) throws Exception {
        if ("/api/free-proxies".equals(path) && "GET".equals(method)) {
            String statusFilter = "";
            String countryFilter = "";
            boolean onlyNew = false;
            if (query != null) {
                for (String part : query.split("&")) {
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        String k = part.substring(0, eq);
                        String v = java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                        if ("status".equals(k)) statusFilter = v;
                        if ("country".equals(k)) countryFilter = v;
                        if ("onlyNew".equals(k)) onlyNew = "true".equalsIgnoreCase(v);
                    }
                }
            }
            sendJson(exchange, 200, freeProxyService.snapshot(statusFilter, countryFilter, onlyNew));
            return;
        }
        if ("/api/free-proxies".equals(path) && "DELETE".equals(method)) {
            freeProxyService.clearPool();
            sendJson(exchange, 200, freeProxyService.snapshot("", "", false));
            return;
        }
        if ("/api/free-proxies/clear-dead".equals(path) && "POST".equals(method)) {
            sendJson(exchange, 200, freeProxyService.deleteDeadProxies());
            return;
        }
        if ("/api/free-proxies/fetch".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            boolean includeOptional = true;
            String country = "";
            if (raw.length > 0) {
                Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                if (body.get("includeOptional") instanceof Boolean b) includeOptional = b;
                country = LocalJson.getString(body, "country", "");
            }
            sendJson(exchange, 200, freeProxyService.fetchNewProxies(includeOptional, country));
            return;
        }
        if ("/api/free-proxies/check".equals(path) && "POST".equals(method)) {
            sendJson(exchange, 200, freeProxyService.startCheckAll());
            return;
        }
        if ("/api/free-proxies/one-for-all".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            boolean includeOptional = true;
            String country = "";
            if (raw.length > 0) {
                Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                if (body.get("includeOptional") instanceof Boolean b) includeOptional = b;
                country = LocalJson.getString(body, "country", "");
            }
            sendJson(exchange, 200, freeProxyService.startOneForAll(includeOptional, country));
            return;
        }
        if ("/api/free-proxies/check-one".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            String proxyUrl = "";
            if (raw.length > 0) {
                Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                proxyUrl = LocalJson.getString(body, "proxyUrl", "");
            }
            sendJson(exchange, 200, freeProxyService.checkSingleProxy(proxyUrl));
            return;
        }
        if ("/api/free-proxies/promote".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            int count = 1;
            String specificUrl = "";
            if (raw.length > 0) {
                Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                if (body.get("count") instanceof Number n) count = n.intValue();
                specificUrl = LocalJson.getString(body, "proxyUrl", "");
            }
            sendJson(exchange, 200, freeProxyService.promoteBestProxies(count, specificUrl));
            return;
        }
        sendError(exchange, 404, "Không tìm thấy endpoint free-proxies: " + path);
    }

    private void handleUpdateConfig(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String text = new String(raw, StandardCharsets.UTF_8);
        Map<String, Object> body = LocalJson.parseObject(text);
        if (body.containsKey("pythonBaseUrl")) {
            config.setPythonBaseUrl(LocalJson.getString(body, "pythonBaseUrl", config.getPythonBaseUrl()));
            cachedApiKey.set("");
        }
        if (body.containsKey("museRepoPath")) {
            config.setMuseRepoPath(LocalJson.getString(body, "museRepoPath", config.getMuseRepoPath()));
        }
        if (body.containsKey("autoStartPython") && body.get("autoStartPython") instanceof Boolean b) {
            config.setAutoStartPython(b);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("message", "Đã cập nhật cấu hình kết nối.");
        resp.put("status", pythonCore.statusSnapshot());
        sendJson(exchange, 200, resp);
    }

    private Map<String, Object> buildSystemStatus() {
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long maxMb = rt.maxMemory() / (1024 * 1024);
        long uptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();

        Map<String, Object> javaInfo = new LinkedHashMap<>();
        javaInfo.put("version", System.getProperty("java.version"));
        javaInfo.put("vendor", System.getProperty("java.vendor"));
        javaInfo.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        javaInfo.put("heapUsedMb", usedMb);
        javaInfo.put("heapMaxMb", maxMb);
        javaInfo.put("uptimeSeconds", uptimeMs / 1000);
        javaInfo.put("portalUrl", "http://" + config.getHost() + ":" + config.getPort());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("java", javaInfo);
        result.put("python", pythonCore.statusSnapshot());
        return result;
    }

    private void forwardChatStream(HttpExchange exchange, String targetPathAndQuery)
            throws IOException, InterruptedException {
        byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + targetPathAndQuery))
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream, application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));

        String apiKey = resolveApiKey();
        if (!apiKey.isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }

        HttpResponse<InputStream> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        Headers respHeaders = exchange.getResponseHeaders();
        addCorsHeaders(respHeaders);
        String contentType = resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
        respHeaders.set("Content-Type", contentType);
        respHeaders.set("Cache-Control", "no-cache");
        respHeaders.set("X-Accel-Buffering", "no");

        exchange.sendResponseHeaders(resp.statusCode(), 0);
        try (InputStream in = resp.body(); OutputStream out = exchange.getResponseBody()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        }
    }

    private void forwardRequest(
            HttpExchange exchange,
            String method,
            String targetPathAndQuery,
            boolean attachApiKey,
            boolean forceJson) throws IOException, InterruptedException {

        byte[] bodyBytes = ("POST".equals(method) || "PATCH".equals(method) || "PUT".equals(method))
                ? exchange.getRequestBody().readAllBytes()
                : new byte[0];

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + targetPathAndQuery))
                .timeout(Duration.ofMinutes(3));

        String reqContentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (forceJson) {
            builder.header("Content-Type", "application/json");
        } else if (reqContentType != null && !reqContentType.isBlank()) {
            builder.header("Content-Type", reqContentType);
        }

        if (attachApiKey) {
            String apiKey = resolveApiKey();
            if (!apiKey.isEmpty()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
        }

        switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
            case "PATCH" -> builder.method("PATCH", HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
            default -> builder.method(method, HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
        }

        HttpResponse<byte[]> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        Headers respHeaders = exchange.getResponseHeaders();
        addCorsHeaders(respHeaders);
        String contentType = resp.headers().firstValue("Content-Type").orElse("application/octet-stream");
        respHeaders.set("Content-Type", contentType);
        resp.headers().firstValue("Content-Disposition")
                .ifPresent(cd -> respHeaders.set("Content-Disposition", cd));

        byte[] outBytes = resp.body();
        if (outBytes == null || outBytes.length == 0) {
            exchange.sendResponseHeaders(resp.statusCode(), -1);
        } else {
            exchange.sendResponseHeaders(resp.statusCode(), outBytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(outBytes);
            }
        }
    }

    private String resolveApiKey() {
        String explicit = config.getExplicitApiKey();
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        String cached = cachedApiKey.get();
        if (cached != null && !cached.isBlank()) {
            return cached;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/apikey"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                Map<String, Object> json = LocalJson.parseObject(resp.body());
                String raw = LocalJson.getString(json, "raw_key", "");
                if (!raw.isBlank()) {
                    cachedApiKey.set(raw);
                    return raw;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    public static void sendJson(HttpExchange exchange, int status, Object data) throws IOException {
        byte[] bytes = LocalJson.stringify(data).getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        addCorsHeaders(headers);
        headers.set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    public static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("ok", false);
        err.put("error", message);
        sendJson(exchange, status, err);
    }

    private static void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, PATCH, PUT, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
    }
}
