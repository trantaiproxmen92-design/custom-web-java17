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
import java.util.concurrent.atomic.AtomicInteger;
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
    private final SkillKnowledgeService skillKnowledge;
    private final WorkspaceStateService workspaceState;
    private final BatchStudioService batchStudio;
    private final AccountProxyRuntimeService runtimeService;
    private final AtomicInteger accountRrCursor = new java.util.concurrent.atomic.AtomicInteger(0);
    private final Object proxyAssignLock = new Object();
    private final AffiliateStudioService affiliateStudio;
    private final ComicStudioService comicStudio;
    private final AtomicReference<String> cachedApiKey = new AtomicReference<>("");

    public MuseApiProxy(
            PortalConfig config,
            HttpClient httpClient,
            PythonCoreManager pythonCore,
            FreeProxyService freeProxyService,
            BrowserLauncherService browserLauncher,
            CharacterVaultService characterVault,
            ScriptStudioService scriptStudio,
            SkillKnowledgeService skillKnowledge,
            WorkspaceStateService workspaceState,
            BatchStudioService batchStudio) {
        this(config, httpClient, pythonCore, freeProxyService, browserLauncher, characterVault,
                scriptStudio, skillKnowledge, workspaceState, batchStudio,
                new AccountProxyRuntimeService(config, httpClient));
    }

    public MuseApiProxy(
            PortalConfig config,
            HttpClient httpClient,
            PythonCoreManager pythonCore,
            FreeProxyService freeProxyService,
            BrowserLauncherService browserLauncher,
            CharacterVaultService characterVault,
            ScriptStudioService scriptStudio,
            SkillKnowledgeService skillKnowledge,
            WorkspaceStateService workspaceState,
            BatchStudioService batchStudio,
            AccountProxyRuntimeService runtimeService) {
        this.config = config;
        this.httpClient = httpClient;
        this.pythonCore = pythonCore;
        this.freeProxyService = freeProxyService;
        this.browserLauncher = browserLauncher;
        this.characterVault = characterVault;
        this.scriptStudio = scriptStudio;
        this.skillKnowledge = skillKnowledge;
        this.workspaceState = workspaceState;
        this.batchStudio = batchStudio;
        this.runtimeService = runtimeService;
        this.affiliateStudio = new AffiliateStudioService(config, httpClient, scriptStudio, this::resolveApiKey);
        this.affiliateStudio.setCapabilityRouter(cap -> assignProxyForCapability(cap, "", "", java.util.Set.of()));
        this.comicStudio = new ComicStudioService(config, httpClient, characterVault, this::resolveApiKey);
        this.comicStudio.setCapabilityRouter((cap, accId, prxId) -> assignProxyForCapability(cap, accId, prxId, java.util.Set.of()));
        this.comicStudio.setOnChangeCallback(() -> this.runtimeService.broadcast("comic_changed", Map.of("ts", System.currentTimeMillis())));
        if (this.freeProxyService != null) {
            this.freeProxyService.setOnChangeCallback(() -> this.runtimeService.broadcast("free_proxies_changed", Map.of()));
        }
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
            // 1. He thong Java 17 & quan ly loi Python & SSE Runtime Sync
            if ("/api/runtime/events".equals(path) && "GET".equals(method)) {
                runtimeService.handleSseConnect(exchange);
                return;
            }
            if ("/api/system/status".equals(path) && "GET".equals(method)) {
                sendJson(exchange, 200, buildSystemStatus());
                return;
            }
            if ("/api/system/config".equals(path) && "POST".equals(method)) {
                handleUpdateConfig(exchange);
                runtimeService.broadcast("system_changed", Map.of("action", "config"));
                return;
            }
            if ("/api/system/python/start".equals(path) && "POST".equals(method)) {
                Map<String, Object> r = pythonCore.start();
                runtimeService.broadcast("system_changed", Map.of("action", "start"));
                runtimeService.triggerSyncSoon(true);
                sendJson(exchange, 200, r);
                return;
            }
            if ("/api/system/python/stop".equals(path) && "POST".equals(method)) {
                Map<String, Object> r = pythonCore.stop();
                runtimeService.broadcast("system_changed", Map.of("action", "stop"));
                sendJson(exchange, 200, r);
                return;
            }
            if ("/api/system/python/restart".equals(path) && "POST".equals(method)) {
                Map<String, Object> r = pythonCore.restart();
                runtimeService.broadcast("system_changed", Map.of("action", "restart"));
                runtimeService.triggerSyncSoon(true);
                sendJson(exchange, 200, r);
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
            if (path.startsWith("/batch-uploads/") && "GET".equals(method)) {
                String fn = path.substring("/batch-uploads/".length());
                byte[] bytes = batchStudio.readUploadBytes(fn);
                if (bytes == null) {
                    sendError(exchange, 404, "Không tìm thấy file upload");
                    return;
                }
                Headers h = exchange.getResponseHeaders();
                addCorsHeaders(h);
                String lower = fn.toLowerCase();
                String ct = lower.endsWith(".png") ? "image/png"
                        : (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) ? "image/jpeg"
                        : lower.endsWith(".webp") ? "image/webp"
                        : lower.endsWith(".mp4") ? "video/mp4"
                        : "application/octet-stream";
                h.set("Content-Type", ct);
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
                return;
            }
            if (path.startsWith("/api/batch/")) {
                handleBatch(exchange, method, path);
                return;
            }
            if (path.startsWith("/affiliate-media/") && "GET".equals(method)) {
                affiliateStudio.serveAffiliateMedia(exchange, path.substring("/affiliate-media/".length()));
                return;
            }
            if (path.startsWith("/api/affiliate/")) {
                if ("POST".equals(method) && (path.endsWith("/submit") || path.endsWith("/dispatch"))) {
                    assignProxyForCapability("video", "", "", java.util.Set.of());
                }
                affiliateStudio.handleHttp(exchange, method, path, query);
                return;
            }
            if (path.startsWith("/comic-media/") && "GET".equals(method)) {
                handleComicMedia(exchange, path.substring("/comic-media/".length()));
                return;
            }
            if (path.startsWith("/api/comic/")) {
                handleComic(exchange, method, path, query);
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
            if (path.startsWith("/api/knowledge/")) {
                handleKnowledge(exchange, method, path);
                return;
            }
            if (path.startsWith("/api/wizard/")) {
                handleWizard(exchange, method, path);
                return;
            }
            if ("/api/portal-tasks".equals(path)) {
                if ("GET".equals(method)) {
                    String tab = "";
                    if (query != null) {
                        for (String part : query.split("&")) {
                            int eq = part.indexOf('=');
                            if (eq > 0 && "tab".equals(part.substring(0, eq))) {
                                tab = java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                            }
                        }
                    }
                    sendJson(exchange, 200, workspaceState.listPortalTasks(tab));
                    return;
                }
                if ("POST".equals(method)) {
                    byte[] raw = exchange.getRequestBody().readAllBytes();
                    Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                    Map<String, Object> res = workspaceState.addPortalTask(body);
                    runtimeService.broadcast("portal_tasks_changed", Map.of("action", "add"));
                    sendJson(exchange, 200, res);
                    return;
                }
            }
            if ("/api/portal-tasks/clear".equals(path) && "POST".equals(method)) {
                Map<String, Object> res = workspaceState.clearPortalTasks();
                runtimeService.broadcast("portal_tasks_changed", Map.of("action", "clear"));
                sendJson(exchange, 200, res);
                return;
            }
            if (path.startsWith("/api/portal-tasks/") && "DELETE".equals(method)) {
                String id = path.substring("/api/portal-tasks/".length());
                Map<String, Object> res = workspaceState.deletePortalTask(id);
                runtimeService.broadcast("portal_tasks_changed", Map.of("action", "delete", "id", id));
                sendJson(exchange, 200, res);
                return;
            }
            if ("/api/state/history".equals(path)) {
                if ("GET".equals(method)) {
                    sendJson(exchange, 200, workspaceState.getState());
                    return;
                }
                if ("POST".equals(method)) {
                    byte[] raw = exchange.getRequestBody().readAllBytes();
                    Map<String, Object> body = raw.length > 0
                            ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                            : Map.of();
                    Map<String, Object> res = workspaceState.updateState(body);
                    runtimeService.broadcast("state_changed", Map.of("ts", System.currentTimeMillis()));
                    sendJson(exchange, 200, res);
                    return;
                }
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

            // 3. OpenAI /v1/* proxies (tu dong chen Bearer API Key + phan phoi Proxy & Tai khoan runtime)
            if ("/api/models".equals(path)) {
                forwardRequest(exchange, method, "/v1/models" + qs, true, false);
                return;
            }
            if ("/api/chat/completions".equals(path)) {
                assignProxyForCapability("chat", "", "", java.util.Set.of());
                forwardChatStream(exchange, "/v1/chat/completions" + qs);
                return;
            }
            if (path.startsWith("/api/images/")) {
                String suffix = path.substring("/api/images".length());
                if ("POST".equals(method)) {
                    assignProxyForCapability("image", "", "", java.util.Set.of());
                }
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
                if ("POST".equals(method)) {
                    assignProxyForCapability("speech", "", "", java.util.Set.of());
                }
                forwardRequest(exchange, method, "/v1/audio/speech" + qs, true, false);
                return;
            }

            // 4. Admin Console API proxies (co luu tru Runtime JSON cuc bo + dong bo 2 chieu)
            if ("/api/admin/concurrency".equals(path) && "GET".equals(method)) {
                sendJson(exchange, 200, computeConcurrencyStats());
                return;
            }
            if ("/api/admin/accounts".equals(path) && "GET".equals(method)) {
                handleGetAdminAccounts(exchange, qs);
                return;
            }
            if ("/api/admin/proxies".equals(path) && "GET".equals(method)) {
                handleGetAdminProxies(exchange, qs);
                return;
            }
            if ("/api/admin/accounts".equals(path) && "POST".equals(method)) {
                handleAccountCreateWithAutoProxy(exchange);
                return;
            }
            if (path.startsWith("/api/admin/accounts/") && path.endsWith("/cookies") && "GET".equals(method)) {
                String accId = path.substring("/api/admin/accounts/".length(), path.length() - "/cookies".length());
                handleGetAccountCookies(exchange, accId);
                return;
            }
            if (path.startsWith("/api/admin/accounts/") && "PATCH".equals(method)) {
                handleAccountPatchWithAutoProxy(exchange, path);
                return;
            }
            if (path.startsWith("/api/admin/accounts/") && "DELETE".equals(method)) {
                String accId = path.substring("/api/admin/accounts/".length());
                runtimeService.recordAccountDeleted(accId);
                try {
                    forwardRequest(exchange, method, "/admin/accounts/" + accId + qs, false, false);
                } catch (IOException ioEx) {
                    if (!isOfflineException(ioEx)) throw ioEx;
                    sendJson(exchange, 200, Map.of("ok", true, "offlineSaved", true));
                }
                return;
            }
            if (path.startsWith("/api/admin/proxies/") && "DELETE".equals(method)) {
                String proxyId = path.substring("/api/admin/proxies/".length());
                runtimeService.recordProxyDeleted(proxyId);
                try {
                    forwardRequest(exchange, method, "/admin/proxies/" + proxyId + qs, false, false);
                } catch (IOException ioEx) {
                    if (!isOfflineException(ioEx)) throw ioEx;
                    sendJson(exchange, 200, Map.of("ok", true, "offlineSaved", true));
                }
                return;
            }
            if (path.startsWith("/api/admin/")) {
                String targetPath = path.substring("/api".length()) + qs;
                if ("/api/admin/apikey/rotate".equals(path)) {
                    cachedApiKey.set("");
                }
                forwardRequest(exchange, method, targetPath, false, false);
                if ("POST".equals(method) && (path.startsWith("/api/admin/accounts") || path.startsWith("/api/admin/proxies"))) {
                    runtimeService.syncNowBlocking(true);
                }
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
        if (preferredAccountId.isEmpty()) {
            body.remove("account_id");
        } else {
            body.put("account_id", preferredAccountId);
        }
        body.remove("proxy_id");
        byte[] forwardBytes = LocalJson.stringify(body).getBytes(StandardCharsets.UTF_8);

        java.util.Set<String> triedProxies = new java.util.HashSet<>();
        HttpResponse<byte[]> lastResp = null;
        String assignedInfo = "";

        int maxAttempts = preferredProxyId.isEmpty() ? 3 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            Map<String, String> pick = assignProxyForCapability("video", preferredAccountId, preferredProxyId, triedProxies);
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
    private Map<String, Object> computeConcurrencyStats() {
        int totalEnabled = 0;
        int chat = 0;
        int image = 0;
        int video = 0;
        int speech = 0;
        try {
            Map<String, Object> accountsRoot = fetchAdminJson("/admin/accounts");
            if (accountsRoot.get("accounts") instanceof java.util.List<?> accList) {
                for (Object o : accList) {
                    if (!(o instanceof Map<?, ?> raw)) continue;
                    Map<String, Object> acc = (Map<String, Object>) raw;
                    if (!Boolean.TRUE.equals(acc.get("enabled"))) continue;
                    String status = LocalJson.getString(acc, "status", "");
                    if ("expired".equals(status) || "resetting".equals(status)) continue;
                    totalEnabled++;
                    if (supportsCapability(acc, "chat")) chat++;
                    if (supportsCapability(acc, "image")) image++;
                    if (supportsCapability(acc, "video")) video++;
                    if (supportsCapability(acc, "speech")) speech++;
                }
            }
        } catch (Exception ignored) {
        }
        return Map.of(
                "ok", true,
                "totalEnabled", Math.max(1, totalEnabled),
                "chat", Math.max(1, chat),
                "image", Math.max(1, image),
                "video", Math.max(1, video),
                "speech", Math.max(1, speech)
        );
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> assignProxyForCapability(
            String capability,
            String preferredAccountId,
            String preferredProxyId,
            java.util.Set<String> excludeProxyIds) {
        if ("image".equalsIgnoreCase(capability)) {
            return resolveDirectAccountWithoutProxy(capability, preferredAccountId);
        }
        synchronized (proxyAssignLock) {
            try {
                Map<String, Object> proxiesRoot = fetchAdminJson("/admin/proxies");
                java.util.List<Map<String, Object>> proxies = new java.util.ArrayList<>();
                if (proxiesRoot.get("proxies") instanceof java.util.List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m) proxies.add((Map<String, Object>) m);
                    }
                }

                Map<String, Map<String, Object>> aliveProxyById = new LinkedHashMap<>();
                for (Map<String, Object> p : proxies) {
                    String pid = LocalJson.getString(p, "id", "");
                    String scheme = LocalJson.getString(p, "scheme", "").toLowerCase();
                    if (!pid.isEmpty()
                            && "alive".equals(LocalJson.getString(p, "status", ""))
                            && ("http".equals(scheme) || "https".equals(scheme))
                            && (excludeProxyIds == null || !excludeProxyIds.contains(pid))) {
                        aliveProxyById.put(pid, p);
                    }
                }

                Map<String, Object> explicitProxy = null;
                if (!preferredProxyId.isEmpty()) {
                    for (Map<String, Object> p : proxies) {
                        if (preferredProxyId.equals(LocalJson.getString(p, "id", ""))) {
                            explicitProxy = p;
                            break;
                        }
                    }
                } else if (aliveProxyById.isEmpty() && (excludeProxyIds == null || excludeProxyIds.isEmpty())) {
                    try {
                        freeProxyService.promoteBestProxies(3, "");
                        proxiesRoot = fetchAdminJson("/admin/proxies");
                        proxies.clear();
                        if (proxiesRoot.get("proxies") instanceof java.util.List<?> list2) {
                            for (Object o : list2) {
                                if (o instanceof Map<?, ?> m) {
                                    Map<String, Object> pm = (Map<String, Object>) m;
                                    proxies.add(pm);
                                    String pid = LocalJson.getString(pm, "id", "");
                                    String scheme = LocalJson.getString(pm, "scheme", "").toLowerCase();
                                    if (!pid.isEmpty() && "alive".equals(LocalJson.getString(pm, "status", ""))
                                            && ("http".equals(scheme) || "https".equals(scheme))) {
                                        aliveProxyById.put(pid, pm);
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }

                Map<String, Object> accountsRoot = fetchAdminJson("/admin/accounts");
                if (!(accountsRoot.get("accounts") instanceof java.util.List<?> accList) || accList.isEmpty()) {
                    return Map.of();
                }

                java.util.List<Map<String, Object>> eligible = new java.util.ArrayList<>();
                java.util.List<Map<String, Object>> healthyOnly = new java.util.ArrayList<>();
                for (Object o : accList) {
                    if (!(o instanceof Map<?, ?> rawAcc)) continue;
                    Map<String, Object> acc = (Map<String, Object>) rawAcc;
                    boolean enabled = Boolean.TRUE.equals(acc.get("enabled"));
                    String status = LocalJson.getString(acc, "status", "");
                    if (!enabled || "expired".equals(status) || "resetting".equals(status)) continue;
                    if (!supportsCapability(acc, capability)) continue;
                    eligible.add(acc);
                    if ("healthy".equals(status)) healthyOnly.add(acc);
                }
                if (eligible.isEmpty()) return Map.of();

                java.util.List<Map<String, Object>> poolAccs = healthyOnly.isEmpty() ? eligible : healthyOnly;
                Map<String, Object> targetAcc = null;
                if (!preferredAccountId.isEmpty()) {
                    for (Map<String, Object> acc : eligible) {
                        if (preferredAccountId.equals(LocalJson.getString(acc, "id", ""))) {
                            targetAcc = acc;
                            break;
                        }
                    }
                }
                if (targetAcc == null) {
                    int idx = Math.floorMod(accountRrCursor.getAndIncrement(), poolAccs.size());
                    targetAcc = poolAccs.get(idx);
                }

                if (!preferredAccountId.isEmpty() || explicitProxy != null) {
                    String accId = LocalJson.getString(targetAcc, "id", "");
                    String accLabel = LocalJson.getString(targetAcc, "label", accId);
                    String curProxyId = LocalJson.getString(targetAcc, "proxy_id", "");
                    Map<String, Object> chosen = explicitProxy != null ? explicitProxy : aliveProxyById.get(curProxyId);
                    if (chosen == null) {
                        chosen = findLowestLatencyAliveProxy(proxies, true, excludeProxyIds);
                        if (chosen == null) chosen = findLowestLatencyAliveProxy(proxies, false, excludeProxyIds);
                    }
                    if (chosen != null) {
                        String bestProxyId = LocalJson.getString(chosen, "id", "");
                        String bestProxyMasked = LocalJson.getString(chosen, "proxy_masked", bestProxyId);
                        int bestLatency = getInt(chosen, "latency_ms", 0);
                        if (!bestProxyId.equals(curProxyId)) {
                            patchAccountProxy(accId, bestProxyId);
                        }
                        String info = bestProxyMasked + " (" + bestLatency + " ms) · " + accLabel;
                        return Map.of("proxyId", bestProxyId, "accountId", accId, "info", info);
                    }
                    return Map.of("accountId", accId, "info", "Trực tiếp · " + accLabel);
                }

                // Auto mode: bao dam TAT CA tai khoan du dieu kien deu co proxy song (khong bo sot TK 2..18)
                java.util.List<Map<String, Object>> sortedAlive = new java.util.ArrayList<>(aliveProxyById.values());
                sortedAlive.sort((a, b) -> {
                    int ca = getInt(a, "account_count", 0);
                    int cb = getInt(b, "account_count", 0);
                    if (ca != cb) return Integer.compare(ca, cb);
                    return Integer.compare(getInt(a, "latency_ms", Integer.MAX_VALUE), getInt(b, "latency_ms", Integer.MAX_VALUE));
                });

                int rrP = 0;
                Map<String, Object> targetProxy = null;
                for (Map<String, Object> acc : eligible) {
                    String aid = LocalJson.getString(acc, "id", "");
                    String curP = LocalJson.getString(acc, "proxy_id", "");
                    Map<String, Object> keep = aliveProxyById.get(curP);
                    if (keep != null) {
                        if (acc == targetAcc) targetProxy = keep;
                        continue;
                    }
                    if (!sortedAlive.isEmpty()) {
                        Map<String, Object> assignP = sortedAlive.get(rrP % sortedAlive.size());
                        rrP++;
                        String newPid = LocalJson.getString(assignP, "id", "");
                        if (!newPid.isEmpty() && !newPid.equals(curP)) {
                            patchAccountProxy(aid, newPid);
                            assignP.put("account_count", getInt(assignP, "account_count", 0) + 1);
                        }
                        if (acc == targetAcc) targetProxy = assignP;
                    }
                }

                String tId = LocalJson.getString(targetAcc, "id", "");
                String tLabel = LocalJson.getString(targetAcc, "label", tId);
                if (targetProxy != null) {
                    String pid = LocalJson.getString(targetProxy, "id", "");
                    String pMask = LocalJson.getString(targetProxy, "proxy_masked", pid);
                    int pLat = getInt(targetProxy, "latency_ms", 0);
                    return Map.of("proxyId", pid, "accountId", tId, "info", pMask + " (" + pLat + " ms) · " + tLabel);
                }
                return Map.of("accountId", tId, "info", "Trực tiếp · " + tLabel);
            } catch (Exception e) {
                return Map.of();
            }
        }
    }

    private void patchAccountProxy(String accId, String proxyId) throws IOException, InterruptedException {
        String patchBody = LocalJson.stringify(Map.of("proxy_id", proxyId));
        HttpRequest patchReq = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts/" + accId))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(patchBody))
                .build();
        httpClient.send(patchReq, HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> resolveDirectAccountWithoutProxy(String capability, String preferredAccountId) {
        try {
            Map<String, Object> accountsRoot = fetchAdminJson("/admin/accounts");
            if (!(accountsRoot.get("accounts") instanceof java.util.List<?> accList) || accList.isEmpty()) {
                return Map.of();
            }
            java.util.List<Map<String, Object>> eligible = new java.util.ArrayList<>();
            java.util.List<Map<String, Object>> healthyOnly = new java.util.ArrayList<>();
            for (Object o : accList) {
                if (!(o instanceof Map<?, ?> rawAcc)) continue;
                Map<String, Object> acc = (Map<String, Object>) rawAcc;
                boolean enabled = Boolean.TRUE.equals(acc.get("enabled"));
                String status = LocalJson.getString(acc, "status", "");
                if (!enabled || "expired".equals(status) || "resetting".equals(status)) continue;
                if (!supportsCapability(acc, capability)) continue;
                eligible.add(acc);
                if ("healthy".equals(status)) healthyOnly.add(acc);
            }
            if (eligible.isEmpty()) return Map.of();
            Map<String, Object> targetAcc = null;
            if (!preferredAccountId.isEmpty()) {
                for (Map<String, Object> acc : eligible) {
                    if (preferredAccountId.equals(LocalJson.getString(acc, "id", ""))) {
                        targetAcc = acc;
                        break;
                    }
                }
            }
            if (targetAcc == null) {
                java.util.List<Map<String, Object>> poolAccs = healthyOnly.isEmpty() ? eligible : healthyOnly;
                targetAcc = poolAccs.get(Math.floorMod(accountRrCursor.getAndIncrement(), poolAccs.size()));
            }
            String accId = LocalJson.getString(targetAcc, "id", "");
            String accLabel = LocalJson.getString(targetAcc, "label", accId);
            return Map.of("accountId", accId, "info", "Trực tiếp (không proxy) · " + accLabel);
        } catch (Exception e) {
            return Map.of();
        }
    }

    static boolean supportsCapability(Map<String, Object> acc, String capability) {
        if (acc == null || capability == null || capability.isBlank()) return true;
        Object raw = acc.get("supported_models");
        if (!(raw instanceof java.util.List<?> list) || list.isEmpty()) {
            return true;
        }
        String target = capability.trim().toLowerCase();
        for (Object item : list) {
            if (item != null && target.equals(String.valueOf(item).trim().toLowerCase())) {
                return true;
            }
        }
        return false;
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

    private void handleGetAdminAccounts(HttpExchange exchange, String qs) throws IOException, InterruptedException {
        try {
            Map<String, Object> cached = runtimeService.getCachedAccountsResponse();
            boolean hasLocal = cached.get("accounts") instanceof java.util.List<?> l && !l.isEmpty();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts" + qs))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                String bodyStr = new String(resp.body(), StandardCharsets.UTF_8);
                Map<String, Object> parsed = LocalJson.parseObject(bodyStr);
                boolean remoteEmpty = !(parsed.get("accounts") instanceof java.util.List<?> rl) || rl.isEmpty();
                if (remoteEmpty && hasLocal) {
                    runtimeService.syncNowBlocking(false);
                    resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                } else {
                    runtimeService.triggerSyncSoon(false);
                }
            }
            addCorsHeaders(exchange.getResponseHeaders());
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            byte[] out = resp.body();
            exchange.sendResponseHeaders(resp.statusCode(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
        } catch (IOException ioEx) {
            if (!isOfflineException(ioEx)) throw ioEx;
            sendJson(exchange, 200, runtimeService.getCachedAccountsResponse());
        }
    }

    private void handleGetAdminProxies(HttpExchange exchange, String qs) throws IOException, InterruptedException {
        try {
            Map<String, Object> cached = runtimeService.getCachedProxiesResponse();
            boolean hasLocal = cached.get("proxies") instanceof java.util.List<?> l && !l.isEmpty();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/proxies" + qs))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                String bodyStr = new String(resp.body(), StandardCharsets.UTF_8);
                Map<String, Object> parsed = LocalJson.parseObject(bodyStr);
                boolean remoteEmpty = !(parsed.get("proxies") instanceof java.util.List<?> rl) || rl.isEmpty();
                if (remoteEmpty && hasLocal) {
                    runtimeService.syncNowBlocking(false);
                    resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                }
            }
            addCorsHeaders(exchange.getResponseHeaders());
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            byte[] out = resp.body();
            exchange.sendResponseHeaders(resp.statusCode(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
        } catch (IOException ioEx) {
            if (!isOfflineException(ioEx)) throw ioEx;
            sendJson(exchange, 200, runtimeService.getCachedProxiesResponse());
        }
    }

    private void handleAccountCreateWithAutoProxy(HttpExchange exchange) throws IOException, InterruptedException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = new LinkedHashMap<>(LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8)));
        String pid = LocalJson.getString(body, "proxy_id", "").trim();
        if (pid.isEmpty()) {
            String bestId = resolveBestAliveProxyId();
            if (!bestId.isEmpty()) body.put("proxy_id", bestId);
        }
        try {
            HttpResponse<byte[]> resp = sendAdminJson("/admin/accounts", "POST", body);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                try {
                    Map<String, Object> pyResp = LocalJson.parseObject(new String(resp.body(), StandardCharsets.UTF_8));
                    runtimeService.recordAccountCreated(body, pyResp);
                    runtimeService.triggerSyncSoon(true);
                } catch (Exception ignored) {
                }
            }
            writeByteResponse(exchange, resp);
        } catch (IOException ioEx) {
            if (!isOfflineException(ioEx)) throw ioEx;
            if (LocalJson.getString(body, "cookies_raw", "").trim().isEmpty()) {
                sendError(exchange, 400, "Vui lòng nhập Cookie Header trước khi lưu tài khoản.");
                return;
            }
            Map<String, Object> saved = runtimeService.recordAccountCreated(body, null);
            sendJson(exchange, 201, Map.of("ok", true, "savedLocal", true, "account", saved));
        }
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
        String accId = targetPath.substring("/admin/accounts/".length());
        try {
            HttpResponse<byte[]> resp = sendAdminJson(targetPath, "PATCH", body);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                try {
                    Map<String, Object> pyResp = LocalJson.parseObject(new String(resp.body(), StandardCharsets.UTF_8));
                    runtimeService.recordAccountPatched(accId, body, pyResp);
                } catch (Exception ignored) {
                }
            }
            writeByteResponse(exchange, resp);
        } catch (IOException ioEx) {
            if (!isOfflineException(ioEx)) throw ioEx;
            Map<String, Object> patched = runtimeService.recordAccountPatched(accId, body, null);
            if (patched == null) {
                sendError(exchange, 404, "Không tìm thấy tài khoản trong bộ nhớ máy.");
                return;
            }
            sendJson(exchange, 200, Map.of("ok", true, "offlineSaved", true, "account", patched));
        }
    }

    private void handleGetAccountCookies(HttpExchange exchange, String accId)
            throws IOException, InterruptedException {
        if (accId == null || accId.isBlank() || accId.contains("/")) {
            sendError(exchange, 400, "Mã tài khoản không hợp lệ.");
            return;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts/" + accId + "/cookies"))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                try {
                    Map<String, Object> parsed = LocalJson.parseObject(new String(resp.body(), StandardCharsets.UTF_8));
                    String ch = LocalJson.getString(parsed, "cookie_header", "").trim();
                    if (!ch.isEmpty()) runtimeService.cacheAccountCookieHeader(accId, ch);
                } catch (Exception ignored) {
                }
                writeByteResponse(exchange, resp);
                return;
            }
            Map<String, Object> cached = runtimeService.getCachedAccountCookiesResponse(accId);
            if (cached != null) {
                sendJson(exchange, 200, cached);
                return;
            }
            writeByteResponse(exchange, resp);
        } catch (IOException ioEx) {
            if (!isOfflineException(ioEx)) throw ioEx;
            Map<String, Object> cached = runtimeService.getCachedAccountCookiesResponse(accId);
            if (cached == null) {
                sendError(exchange, 404, "Không tìm thấy Cookie của tài khoản trong bộ nhớ máy.");
                return;
            }
            sendJson(exchange, 200, cached);
        }
    }

    private static boolean isOfflineException(Throwable t) {
        while (t != null) {
            if (t instanceof java.net.ConnectException) return true;
            t = t.getCause();
        }
        return false;
    }

    private HttpResponse<byte[]> sendAdminJson(String targetPath, String method, Map<String, Object> body)
            throws IOException, InterruptedException {
        byte[] bytes = LocalJson.stringify(body).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + targetPath))
                .timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void writeByteResponse(HttpExchange exchange, HttpResponse<byte[]> resp) throws IOException {
        addCorsHeaders(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] out = resp.body() != null ? resp.body() : new byte[0];
        exchange.sendResponseHeaders(resp.statusCode(), out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        }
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
            assignProxyForCapability("image", "", "", java.util.Set.of());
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
                    assignProxyForCapability("image", "", "", java.util.Set.of());
                    String generated = generateCharacterImageDataUrl(body);
                    if (!generated.isEmpty()) body.put("imageData", generated);
                } catch (Exception ignored) {
                }
            }
            Map<String, Object> res = characterVault.upsert(body);
            runtimeService.broadcast("characters_changed", Map.of("action", "upsert"));
            sendJson(exchange, 200, res);
            return;
        }
        if (path.startsWith("/api/characters/") && "DELETE".equals(method)) {
            String id = path.substring("/api/characters/".length());
            Map<String, Object> res = characterVault.delete(id);
            runtimeService.broadcast("characters_changed", Map.of("action", "delete", "id", id));
            sendJson(exchange, 200, res);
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
            Map<String, Object> res = scriptStudio.deleteSavedScript(id);
            runtimeService.broadcast("scripts_changed", Map.of("action", "delete", "id", id));
            sendJson(exchange, 200, res);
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
            Map<String, Object> res = scriptStudio.saveScript(body);
            runtimeService.broadcast("scripts_changed", Map.of("action", "save"));
            sendJson(exchange, 200, res);
            return;
        }
        if ("/api/script-video/suggest-message".equals(path)) {
            String movieTitle = LocalJson.getString(body, "movieTitle", "").trim();
            String genre = LocalJson.getString(body, "genre", "Chính kịch (Đời thường)").trim();
            if (movieTitle.isEmpty()) {
                sendError(exchange, 400, "Vui lòng nhập TÊN PHIM trước.");
                return;
            }
            assignProxyForCapability("chat", "", "", java.util.Set.of());
            String suggested = suggestMovieMessage(movieTitle, genre, resolveApiKey());
            sendJson(exchange, 200, Map.of("ok", true, "message", suggested));
            return;
        }
        if ("/api/script-video/plan".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "");
            String prxId = LocalJson.getString(body, "proxy_id", "");
            assignProxyForCapability("chat", accId, prxId, java.util.Set.of());
            sendJson(exchange, 200, scriptStudio.generatePlan(body, resolveApiKey()));
            return;
        }
        if ("/api/script-video/render-scene".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "");
            String prxId = LocalJson.getString(body, "proxy_id", "");
            assignProxyForCapability("video", accId, prxId, java.util.Set.of());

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

    @SuppressWarnings("unchecked")
    private void handleWizard(HttpExchange exchange, String method, String path) throws Exception {
        if (!"POST".equals(method)) {
            sendError(exchange, 405, "Chỉ hỗ trợ POST");
            return;
        }
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = raw.length > 0
                ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                : Map.of();

        String accId = LocalJson.getString(body, "account_id", "");
        String prxId = LocalJson.getString(body, "proxy_id", "");
        assignProxyForCapability("chat", accId, prxId, java.util.Set.of());
        String apiKey = resolveApiKey();

        if ("/api/wizard/suggest-prompt".equals(path)) {
            String kind = LocalJson.getString(body, "kind", "image").trim();
            String seed = LocalJson.getString(body, "seed", "").trim();
            String aspect = LocalJson.getString(body, "aspectRatio", "16:9").trim();
            boolean isVideo = "video".equalsIgnoreCase(kind);
            String sys = isVideo
                    ? "Bạn là đạo diễn hình ảnh AI. Hãy viết 1 prompt tạo video ngắn (2-3 câu, mô tả rõ bối cảnh, chuyển động máy quay, ánh sáng, cảm xúc, tỉ lệ " + aspect + "). Chỉ trả về nội dung prompt."
                    : "Bạn là họa sĩ ý tưởng AI. Hãy viết 1 prompt tạo ảnh nghệ thuật chi tiết (2-3 câu, mô tả rõ chủ thể, bố cục, ánh sáng, màu sắc, phong cách điện ảnh, tỉ lệ " + aspect + "). Chỉ trả về nội dung prompt.";
            String usr = seed.isEmpty()
                    ? ("Hãy nghĩ ngẫu nhiên 1 ý tưởng " + (isVideo ? "video" : "hình ảnh") + " thật đẹp và ấn tượng.")
                    : ("Hãy phát triển ý tưởng ngắn sau thành prompt chi tiết, sống động: \"" + seed + "\"");
            sendJson(exchange, 200, Map.of("ok", true, "prompt", callWizardChat(sys, usr, apiKey)));
            return;
        }

        if ("/api/wizard/drama/suggest-setup".equals(path)) {
            String title = LocalJson.getString(body, "title", "").trim();
            String sys = "Bạn là biên kịch phim Drama ngắn Việt Nam. Hãy gợi ý bối cảnh, xung đột chính và nhân vật kịch tính (3-4 câu ngắn gọn, lôi cuốn, đời thực). Chỉ trả về nội dung gợi ý.";
            String usr = title.isEmpty()
                    ? "Gợi ý 1 ý tưởng phim Drama ngắn hấp dẫn về gia đình/tình cảm/công sở."
                    : ("Gợi ý bối cảnh và xung đột Drama cho phim có tên: \"" + title + "\"");
            sendJson(exchange, 200, Map.of("ok", true, "suggestion", callWizardChat(sys, usr, apiKey)));
            return;
        }

        if ("/api/wizard/drama/suggest-twists".equals(path)) {
            String title = LocalJson.getString(body, "title", "Drama ngắn").trim();
            String setup = LocalJson.getString(body, "setup", "").trim();
            String sys = """
                    Bạn là biên kịch chuyên viết cú Twist Drama. Hãy trả về DUY NHẤT JSON hợp lệ theo schema:
                    {"options":[{"title":"Tên hướng Twist","summary":"Tóm tắt diễn biến bất ngờ (2-3 câu)","hook":"Câu kết gây sốc/tò mò"}]}
                    Tạo đúng 4 phương án Twist khác nhau (từ nhẹ nhàng bất ngờ đến lật kèo cực gắt).
                    """;
            String usr = "Tên phim: " + title + "\nThiết lập ban đầu: " + setup;
            String reply = callWizardChat(sys, usr, apiKey);
            sendJson(exchange, 200, parseWizardOptions(reply));
            return;
        }

        if ("/api/wizard/animal/random".equals(path)) {
            String sys = """
                    Bạn là đạo diễn sáng tạo phim Hài Thú Nhân Hóa 3D. Hãy nghĩ ra 1 ý tưởng thú nhân hóa ngẫu nhiên thật hài hước, duyên dáng, độc lạ.
                    Trả về DUY NHẤT JSON hợp lệ: {"species":"Loài vật","role":"Nghề nghiệp/Vai trò","trait":"Tính cách hài hước đặc trưng"}
                    """;
            String reply = callWizardChat(sys, "Tạo ngẫu nhiên 1 nhân vật thú nhân hóa hài hước.", apiKey);
            String s = reply.trim();
            int fb = s.indexOf('{');
            int lb = s.lastIndexOf('}');
            if (fb >= 0 && lb > fb) s = s.substring(fb, lb + 1);
            Map<String, Object> parsed = LocalJson.parseObject(s);
            sendJson(exchange, 200, Map.of(
                    "ok", true,
                    "species", LocalJson.getString(parsed, "species", "Cáp-y-ba-ra"),
                    "role", LocalJson.getString(parsed, "role", "Trưởng phòng nhân sự"),
                    "trait", LocalJson.getString(parsed, "trait", "Mặt lạnh nhưng mê trà sữa")
            ));
            return;
        }

        if ("/api/wizard/animal/forge".equals(path)) {
            String species = LocalJson.getString(body, "species", "Mèo mướp").trim();
            String role = LocalJson.getString(body, "role", "Nhân viên văn phòng").trim();
            String trait = LocalJson.getString(body, "trait", "Lười biếng nhưng hay ra vẻ").trim();
            String sys = "Bạn là đạo diễn phim hoạt hình 3D Hài Thú Nhân Hóa. Hãy viết mô tả ngoại hình nhân vật thú nhân hóa chi tiết (tên gọi dễ nhớ, trang phục, biểu cảm, phụ kiện, phong cách Pixar/3D) trong 3-4 câu tiếng Việt.";
            String usr = "Đúc thú nhân hóa: Loài=" + species + ", Nghề nghiệp/Vai trò=" + role + ", Tính cách=" + trait;
            String desc = callWizardChat(sys, usr, apiKey);
            String imgData = "";
            try {
                imgData = generateCharacterImageDataUrl(Map.of(
                        "name", species + " " + role,
                        "category", "Con vật",
                        "description", "3D Pixar anthropomorphic funny animal character portrait, expressive face, wearing outfit: " + desc
                ));
            } catch (Exception ignored) {
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("name", species + " " + role);
            out.put("description", desc);
            out.put("imageData", imgData);
            sendJson(exchange, 200, out);
            return;
        }

        if ("/api/wizard/animal/suggest-comedy".equals(path)) {
            String animalDesc = LocalJson.getString(body, "animalDesc", "").trim();
            String setting = LocalJson.getString(body, "setting", "").trim();
            String sys = """
                    Bạn là biên kịch phim Hài Thú Nhân Hóa (phong cách đời thường, lầy lội, duyên dáng). Hãy trả về DUY NHẤT JSON hợp lệ theo schema:
                    {"suggestedSetting":"Bối cảnh phù hợp nhất với các nhân vật thú","options":[{"title":"Tên tình huống hài","summary":"Tình huống & mảng miếng gây cười (2-3 câu)","hook":"Cú chốt hài hước cuối tập"}]}
                    Tạo đúng 4 hướng hài khác nhau dựa trên đúng các nhân vật đã cho.
                    """;
            String usr = "Danh sách nhân vật thú ở Bước 1:\n" + animalDesc
                    + (setting.isEmpty() ? "\n(Hãy tự đề xuất bối cảnh phù hợp nhất)" : ("\nBối cảnh gợi ý: " + setting));
            String reply = callWizardChat(sys, usr, apiKey);
            String s = reply.trim();
            int fb = s.indexOf('{');
            int lb = s.lastIndexOf('}');
            if (fb >= 0 && lb > fb) s = s.substring(fb, lb + 1);
            Map<String, Object> parsed = LocalJson.parseObject(s);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("suggestedSetting", LocalJson.getString(parsed, "suggestedSetting", setting));
            res.put("options", parsed.getOrDefault("options", java.util.List.of()));
            sendJson(exchange, 200, res);
            return;
        }

        sendError(exchange, 404, "Không tìm thấy endpoint wizard: " + path);
    }

    private String callWizardChat(String systemPrompt, String userPrompt, String apiKey)
            throws IOException, InterruptedException {
        Map<String, Object> chatBody = new LinkedHashMap<>();
        chatBody.put("model", "muse-spark");
        chatBody.put("stream", false);
        chatBody.put("temperature", 0.75);
        chatBody.put("messages", java.util.List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofMinutes(2))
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
        throw new IllegalStateException("Không nhận được phản hồi từ Muse AI.");
    }

    private Map<String, Object> parseWizardOptions(String raw) {
        String s = raw == null ? "" : raw.trim();
        int fb = s.indexOf('{');
        int lb = s.lastIndexOf('}');
        if (fb >= 0 && lb > fb) {
            s = s.substring(fb, lb + 1);
        }
        Map<String, Object> parsed = LocalJson.parseObject(s);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("options", parsed.getOrDefault("options", java.util.List.of()));
        return res;
    }

    @SuppressWarnings("unchecked")
    private void handleKnowledge(HttpExchange exchange, String method, String path) throws Exception {
        if ("/api/knowledge/skills".equals(path) && "GET".equals(method)) {
            sendJson(exchange, 200, skillKnowledge.listSkills());
            return;
        }
        if ("/api/knowledge/skills".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
            String fn = LocalJson.getString(body, "filename", "");
            String content = LocalJson.getString(body, "content", "");
            Map<String, Object> res = skillKnowledge.saveSkill(fn, content);
            runtimeService.broadcast("knowledge_changed", Map.of("action", "save_skill"));
            sendJson(exchange, 200, res);
            return;
        }
        if (path.startsWith("/api/knowledge/skills/")) {
            String fn = java.net.URLDecoder.decode(path.substring("/api/knowledge/skills/".length()), StandardCharsets.UTF_8);
            if ("GET".equals(method)) {
                sendJson(exchange, 200, skillKnowledge.getSkillContent(fn));
                return;
            }
            if ("DELETE".equals(method)) {
                Map<String, Object> res = skillKnowledge.deleteSkill(fn);
                runtimeService.broadcast("knowledge_changed", Map.of("action", "delete_skill"));
                sendJson(exchange, 200, res);
                return;
            }
        }
        if ("/api/knowledge/history".equals(path) && "GET".equals(method)) {
            sendJson(exchange, 200, skillKnowledge.listHistory());
            return;
        }
        if ("/api/knowledge/history".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
            Map<String, Object> res = skillKnowledge.saveHistory(body);
            runtimeService.broadcast("knowledge_changed", Map.of("action", "save_history"));
            sendJson(exchange, 200, res);
            return;
        }
        if (path.startsWith("/api/knowledge/history/") && "DELETE".equals(method)) {
            String id = path.substring("/api/knowledge/history/".length());
            Map<String, Object> res = skillKnowledge.deleteHistory(id);
            runtimeService.broadcast("knowledge_changed", Map.of("action", "delete_history"));
            sendJson(exchange, 200, res);
            return;
        }
        if ("/api/knowledge/generate-video".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
            java.util.List<String> skills = new java.util.ArrayList<>();
            if (body.get("skills") instanceof java.util.List<?> l) {
                for (Object o : l) skills.add(String.valueOf(o));
            }
            String topic = LocalJson.getString(body, "topic", "");
            String extraNotes = LocalJson.getString(body, "extraNotes", "");
            String aspectRatio = LocalJson.getString(body, "aspect_ratio", "9:16");
            int duration = getInt(body, "duration", 60);

            String accId = LocalJson.getString(body, "account_id", "");
            String prxId = LocalJson.getString(body, "proxy_id", "");
            assignProxyForCapability("video", accId, prxId, java.util.Set.of());

            String prompt = skillKnowledge.buildVideoPrompt(skills, topic, extraNotes);
            Map<String, Object> vidReq = new LinkedHashMap<>();
            vidReq.put("model", "muse-video");
            vidReq.put("prompt", prompt);
            vidReq.put("duration", duration);
            vidReq.put("aspect_ratio", aspectRatio);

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
        if ("/api/knowledge/generate".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
            java.util.List<String> skills = new java.util.ArrayList<>();
            if (body.get("skills") instanceof java.util.List<?> l) {
                for (Object o : l) skills.add(String.valueOf(o));
            }
            String topic = LocalJson.getString(body, "topic", "");
            String extraNotes = LocalJson.getString(body, "extraNotes", "");
            boolean stream = !(body.get("stream") instanceof Boolean b) || b;

            String accId = LocalJson.getString(body, "account_id", "");
            String prxId = LocalJson.getString(body, "proxy_id", "");
            assignProxyForCapability("chat", accId, prxId, java.util.Set.of());

            Map<String, Object> chatPayload = skillKnowledge.buildChatPayload(skills, topic, extraNotes, stream);
            byte[] payloadBytes = LocalJson.stringify(chatPayload).getBytes(StandardCharsets.UTF_8);

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                    .timeout(Duration.ofMinutes(5))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream, application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payloadBytes));
            String apiKey = resolveApiKey();
            if (!apiKey.isEmpty()) builder.header("Authorization", "Bearer " + apiKey);

            HttpResponse<InputStream> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            Headers respHeaders = exchange.getResponseHeaders();
            addCorsHeaders(respHeaders);
            String ct = resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
            respHeaders.set("Content-Type", ct);
            respHeaders.set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(resp.statusCode(), 0);
            try (InputStream in = resp.body(); OutputStream out = exchange.getResponseBody()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
            return;
        }
        sendError(exchange, 404, "Không tìm thấy endpoint knowledge: " + path);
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
        if ("/api/free-proxies/load-local".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            String country = "";
            boolean saveToLocal = true;
            java.util.List<Map<String, String>> uploadedFiles = new java.util.ArrayList<>();
            if (raw.length > 0) {
                Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                country = LocalJson.getString(body, "country", "");
                if (body.get("saveToLocal") instanceof Boolean b) saveToLocal = b;
                if (body.get("files") instanceof java.util.List<?> fl) {
                    for (Object fo : fl) {
                        if (fo instanceof Map<?, ?> fm) {
                            String name = fm.get("name") != null ? String.valueOf(fm.get("name")) : "local-proxies.json";
                            String content = fm.get("content") != null ? String.valueOf(fm.get("content")) : "";
                            if (!content.isBlank()) {
                                uploadedFiles.add(Map.of("name", name, "content", content));
                            }
                        }
                    }
                }
            }
            sendJson(exchange, 200, freeProxyService.loadFromLocal(uploadedFiles, country, saveToLocal));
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
            Map<String, Object> res = freeProxyService.promoteBestProxies(count, specificUrl);
            runtimeService.syncNowBlocking(true);
            sendJson(exchange, 200, res);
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

    private void handleBatch(HttpExchange exchange, String method, String path) throws Exception {
        if ("/api/batch/history".equals(path) && "GET".equals(method)) {
            sendJson(exchange, 200, batchStudio.listBatches());
            return;
        }
        if ("/api/batch/sample-csv".equals(path) && "GET".equals(method)) {
            byte[] csv = BatchStudioService.buildSampleCsv();
            Headers h = exchange.getResponseHeaders();
            addCorsHeaders(h);
            h.set("Content-Type", "text/csv; charset=utf-8");
            h.set("Content-Disposition", "attachment; filename=\"affiliate-products-sample.csv\"");
            exchange.sendResponseHeaders(200, csv.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(csv);
            }
            return;
        }
        if (path.startsWith("/api/batch/history/") && "DELETE".equals(method)) {
            String id = path.substring("/api/batch/history/".length());
            Map<String, Object> res = batchStudio.deleteBatch(id);
            runtimeService.broadcast("batch_changed", Map.of("action", "delete", "id", id));
            sendJson(exchange, 200, res);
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

        if ("/api/batch/history".equals(path)) {
            Map<String, Object> res = batchStudio.saveBatch(body);
            runtimeService.broadcast("batch_changed", Map.of("action", "save"));
            sendJson(exchange, 200, res);
            return;
        }
        if ("/api/batch/upload".equals(path)) {
            sendJson(exchange, 200, batchStudio.saveUpload(body));
            return;
        }
        if ("/api/batch/export-zip".equals(path)) {
            byte[] zip = batchStudio.exportAffiliateZip(body);
            Headers h = exchange.getResponseHeaders();
            addCorsHeaders(h);
            h.set("Content-Type", "application/zip");
            h.set("Content-Disposition", "attachment; filename=\"affiliate-bundle.zip\"");
            exchange.sendResponseHeaders(200, zip.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(zip);
            }
            return;
        }
        String accId = LocalJson.getString(body, "account_id", "");
        String prxId = LocalJson.getString(body, "proxy_id", "");
        if ("/api/batch/fetch-product".equals(path)) {
            assignProxyForCapability("chat", accId, prxId, java.util.Set.of());
            sendJson(exchange, 200, batchStudio.fetchProductFromUrl(body, resolveApiKey()));
            return;
        }
        if ("/api/batch/clone-analyze".equals(path)) {
            assignProxyForCapability("chat", accId, prxId, java.util.Set.of());
            sendJson(exchange, 200, batchStudio.analyzeCloneSource(body, resolveApiKey()));
            return;
        }
        if ("/api/batch/plan-item".equals(path)) {
            assignProxyForCapability("chat", accId, prxId, java.util.Set.of());
            sendJson(exchange, 200, batchStudio.planItemScript(body, resolveApiKey()));
            return;
        }
        if ("/api/batch/render-storyboard".equals(path)) {
            assignProxyForCapability("image", accId, prxId, java.util.Set.of());
            sendJson(exchange, 200, batchStudio.renderStoryboardItem(body, resolveApiKey()));
            return;
        }
        if ("/api/batch/merge".equals(path)) {
            sendJson(exchange, 200, batchStudio.mergeVideoClips(body));
            return;
        }
        sendError(exchange, 404, "Endpoint không tồn tại: " + path);
    }

    private void handleComicMedia(HttpExchange exchange, String subPath) throws IOException {
        int slash = subPath.indexOf('/');
        if (slash <= 0 || slash >= subPath.length() - 1) {
            sendError(exchange, 404, "Không tìm thấy tệp truyện tranh");
            return;
        }
        String projectId = subPath.substring(0, slash);
        String relPath = subPath.substring(slash + 1);
        java.nio.file.Path file = comicStudio.resolveMediaFile(projectId, relPath);
        if (file == null) {
            sendError(exchange, 404, "Không tìm thấy tệp media truyện tranh");
            return;
        }
        long totalLen = java.nio.file.Files.size(file);
        String lower = relPath.toLowerCase();
        String ct;
        if (lower.endsWith(".mp4")) {
            ct = "video/mp4";
        } else if (lower.endsWith(".webm")) {
            ct = "video/webm";
        } else if (lower.endsWith(".srt")) {
            ct = "text/plain; charset=utf-8";
        } else if (lower.endsWith(".mp3")) {
            ct = "audio/mpeg";
        } else if (lower.endsWith(".wav")) {
            ct = "audio/wav";
        } else if (lower.endsWith(".pdf")) {
            ct = "application/pdf";
        } else if (lower.endsWith(".zip") || lower.endsWith(".cbz")) {
            ct = "application/zip";
        } else {
            byte[] head = new byte[(int) Math.min(32, totalLen)];
            try (InputStream in = java.nio.file.Files.newInputStream(file)) {
                int n = in.readNBytes(head, 0, head.length);
                byte[] sample = (n == head.length) ? head : java.util.Arrays.copyOf(head, n);
                ct = ComicRenderer.detectImageMime(sample,
                        (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) ? "image/jpeg" : "image/png");
            }
        }

        Headers h = exchange.getResponseHeaders();
        addCorsHeaders(h);
        h.set("Content-Type", ct);
        h.set("Accept-Ranges", "bytes");
        h.set("Cache-Control", "no-cache");

        String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
            String spec = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    long start;
                    long end;
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    if (sPart.isEmpty()) {
                        long suffix = Long.parseLong(ePart);
                        start = Math.max(0, totalLen - suffix);
                        end = totalLen - 1;
                    } else {
                        start = Long.parseLong(sPart);
                        end = ePart.isEmpty() ? (totalLen - 1) : Math.min(totalLen - 1, Long.parseLong(ePart));
                    }
                    if (start < 0 || start >= totalLen || end < start) {
                        h.set("Content-Range", "bytes */" + totalLen);
                        exchange.sendResponseHeaders(416, -1);
                        return;
                    }
                    long chunkLen = (end - start) + 1;
                    h.set("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
                    exchange.sendResponseHeaders(206, chunkLen);
                    try (var ch = java.nio.file.Files.newByteChannel(file, java.nio.file.StandardOpenOption.READ);
                         OutputStream out = exchange.getResponseBody()) {
                        ch.position(start);
                        byte[] buf = new byte[65536];
                        var bb = java.nio.ByteBuffer.wrap(buf);
                        long rem = chunkLen;
                        while (rem > 0) {
                            bb.clear();
                            if (rem < buf.length) bb.limit((int) rem);
                            int read = ch.read(bb);
                            if (read <= 0) break;
                            out.write(buf, 0, read);
                            rem -= read;
                        }
                    }
                    return;
                } catch (NumberFormatException ignored) {
                }
            }
        }

        exchange.sendResponseHeaders(200, totalLen);
        try (InputStream in = java.nio.file.Files.newInputStream(file);
             OutputStream out = exchange.getResponseBody()) {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) {
                out.write(buf, 0, r);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void handleComic(HttpExchange exchange, String method, String path, String query) throws Exception {
        if ("/api/comic/projects".equals(path) && "GET".equals(method)) {
            sendJson(exchange, 200, comicStudio.listProjects());
            return;
        }
        if ("/api/comic/script".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = raw.length > 0
                    ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                    : Map.of();
            sendJson(exchange, 200, comicStudio.generateScript(body));
            return;
        }
        if ("/api/comic/suggest-idea".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = raw.length > 0
                    ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                    : Map.of();
            sendJson(exchange, 200, comicStudio.suggestIdea(body));
            return;
        }
        if (path.startsWith("/api/comic/jobs/")) {
            String rest = path.substring("/api/comic/jobs/".length());
            if (rest.endsWith("/cancel") && "POST".equals(method)) {
                String jobId = rest.substring(0, rest.length() - "/cancel".length());
                sendJson(exchange, 200, comicStudio.cancelJob(jobId));
                return;
            }
            if ("GET".equals(method) && !rest.isEmpty()) {
                sendJson(exchange, 200, comicStudio.getJobStatus(rest));
                return;
            }
        }
        if ("/api/comic/projects".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = raw.length > 0
                    ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                    : Map.of();
            sendJson(exchange, 200, comicStudio.saveProject(LocalJson.getString(body, "id", ""), body));
            return;
        }
        if (path.startsWith("/api/comic/projects/")) {
            String rest = path.substring("/api/comic/projects/".length());
            int slash = rest.indexOf('/');
            String projectId = slash < 0 ? rest : rest.substring(0, slash);
            String action = slash < 0 ? "" : rest.substring(slash + 1);

            if (action.isEmpty()) {
                if ("GET".equals(method)) {
                    sendJson(exchange, 200, comicStudio.getProject(projectId));
                    return;
                }
                if ("POST".equals(method) || "PATCH".equals(method)) {
                    byte[] raw = exchange.getRequestBody().readAllBytes();
                    Map<String, Object> body = raw.length > 0
                            ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                            : Map.of();
                    sendJson(exchange, 200, comicStudio.saveProject(projectId, body));
                    return;
                }
                if ("DELETE".equals(method)) {
                    sendJson(exchange, 200, comicStudio.deleteProject(projectId));
                    return;
                }
            }
            if ("export".equals(action) && "GET".equals(method)) {
                String fmt = "zip";
                int partNum = 0;
                if (query != null) {
                    for (String qPart : query.split("&")) {
                        int eq = qPart.indexOf('=');
                        if (eq <= 0) continue;
                        String k = qPart.substring(0, eq);
                        String v = java.net.URLDecoder.decode(qPart.substring(eq + 1), StandardCharsets.UTF_8);
                        if ("format".equals(k)) fmt = v;
                        if ("part".equals(k)) {
                            try {
                                partNum = Integer.parseInt(v);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                }
                ComicStudioService.ExportResult exp = comicStudio.exportProject(projectId, fmt, partNum);
                Headers h = exchange.getResponseHeaders();
                addCorsHeaders(h);
                h.set("Content-Type", exp.contentType());
                h.set("Content-Disposition", "attachment; filename=\"" + exp.filename() + "\"");
                exchange.sendResponseHeaders(200, exp.bytes().length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(exp.bytes());
                }
                return;
            }
            if ("POST".equals(method)) {
                byte[] raw = exchange.getRequestBody().readAllBytes();
                Map<String, Object> body = raw.length > 0
                        ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                        : Map.of();
                switch (action) {
                    case "sheets", "anchor", "pages", "redo", "auto" -> {
                        String jobAction = "auto".equals(action) ? "auto_all" : action;
                        sendJson(exchange, 200, comicStudio.startJob(projectId, jobAction, body));
                        return;
                    }
                    case "upload" -> {
                        sendJson(exchange, 200, comicStudio.uploadAsset(
                                projectId,
                                LocalJson.getString(body, "key", ""),
                                LocalJson.getString(body, "dataUrl", "")));
                        return;
                    }
                    case "proof" -> {
                        java.util.List<String> pageIds = new java.util.ArrayList<>();
                        if (body.get("pageIds") instanceof java.util.List<?> pl) {
                            for (Object o : pl) pageIds.add(String.valueOf(o));
                        }
                        int partFilter = body.get("part") instanceof Number n ? n.intValue() : 0;
                        sendJson(exchange, 200, comicStudio.proofProject(projectId, pageIds, partFilter));
                        return;
                    }
                    case "suggest-next-part" -> {
                        sendJson(exchange, 200, comicStudio.suggestNextPart(projectId, body));
                        return;
                    }
                    case "parts/blank" -> {
                        sendJson(exchange, 200, comicStudio.createBlankPart(projectId, body));
                        return;
                    }
                    case "sheets/batch" -> {
                        Map<String, Object> res = comicStudio.batchAddSheets(projectId, body);
                        if (res.get("vaultSavedCount") instanceof Number n && n.intValue() > 0) {
                            runtimeService.broadcast("characters_changed", Map.of("action", "batch"));
                        }
                        sendJson(exchange, 200, res);
                        return;
                    }
                    case "sheets/update" -> {
                        sendJson(exchange, 200, comicStudio.updateSheetMeta(projectId, body));
                        return;
                    }
                    case "sheets/delete" -> {
                        sendJson(exchange, 200, comicStudio.deleteSheet(projectId, LocalJson.getString(body, "key", "")));
                        return;
                    }
                    case "sheets/to-vault" -> {
                        Map<String, Object> res = comicStudio.saveSheetToVault(projectId, LocalJson.getString(body, "key", ""));
                        runtimeService.broadcast("characters_changed", Map.of("action", "comic_sheet"));
                        sendJson(exchange, 200, res);
                        return;
                    }
                    case "anchor-page" -> {
                        sendJson(exchange, 200, comicStudio.setAnchorPage(projectId, LocalJson.getString(body, "pageId", "")));
                        return;
                    }
                    case "proof-ocr" -> {
                        sendJson(exchange, 200, comicStudio.proofOcrProject(projectId, body));
                        return;
                    }
                    case "video" -> {
                        sendJson(exchange, 200, comicStudio.buildMotionComicVideo(projectId, body));
                        return;
                    }
                    case "cards" -> {
                        sendJson(exchange, 200, comicStudio.buildCards(projectId));
                        return;
                    }
                    case "anim/plan" -> {
                        sendJson(exchange, 200, comicStudio.planAnimationStoryboard(projectId, body));
                        return;
                    }
                    case "anim/save" -> {
                        sendJson(exchange, 200, comicStudio.saveAnimationStoryboard(projectId, body));
                        return;
                    }
                    case "anim/render" -> {
                        sendJson(exchange, 200, comicStudio.startJob(projectId, "anim_render", body));
                        return;
                    }
                    case "anim/auto" -> {
                        sendJson(exchange, 200, comicStudio.startJob(projectId, "anim_auto", body));
                        return;
                    }
                    case "anim/merge" -> {
                        sendJson(exchange, 200, comicStudio.mergeAnimationEpisode(projectId, body));
                        return;
                    }
                    default -> {
                    }
                }
            }
            if ("DELETE".equals(method) && action.startsWith("parts/")) {
                String pStr = action.substring("parts/".length()).trim();
                int partNum = 0;
                try {
                    partNum = Integer.parseInt(pStr);
                } catch (NumberFormatException ignored) {
                }
                sendJson(exchange, 200, comicStudio.deleteLastPart(projectId, partNum));
                return;
            }
        }
        sendError(exchange, 404, "Endpoint Comic Studio không tồn tại: " + path);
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
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization, Range");
    }
}
