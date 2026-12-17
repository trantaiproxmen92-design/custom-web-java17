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
    private final BrowserLauncherService browserLauncher;
    private final CharacterVaultService characterVault;
    private final ScriptStudioService scriptStudio;
    private final SkillKnowledgeService skillKnowledge;
    private final WorkspaceStateService workspaceState;
    private final BatchStudioService batchStudio;
    private final AccountProxyRuntimeService runtimeService;
    private final ProxyShieldService proxyShield;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> failoverCooldownByProfile = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicInteger accountRrCursor = new java.util.concurrent.atomic.AtomicInteger(0);
    private final Object proxyAssignLock = new Object();
    private final AffiliateStudioService affiliateStudio;
    private final ComicStudioService comicStudio;
    private final CgVideoStudioService cgVideoStudio;
    private final ImageStudioService imageStudio;
    private final GoogleFlowAccountService googleAccounts;
    private final GoogleVeoApiClient googleVeoClient;
    private final GoogleFlowCdpService googleFlowCdp;
    private final GoogleVideoTaskService googleVideoTasks;
    private final AtomicReference<String> cachedApiKey = new AtomicReference<>("");

    public MuseApiProxy(
            PortalConfig config,
            HttpClient httpClient,
            PythonCoreManager pythonCore,
            BrowserLauncherService browserLauncher,
            CharacterVaultService characterVault,
            ScriptStudioService scriptStudio,
            SkillKnowledgeService skillKnowledge,
            WorkspaceStateService workspaceState,
            BatchStudioService batchStudio) {
        this(config, httpClient, pythonCore, browserLauncher, characterVault,
                scriptStudio, skillKnowledge, workspaceState, batchStudio,
                new AccountProxyRuntimeService(config, httpClient));
    }

    public MuseApiProxy(
            PortalConfig config,
            HttpClient httpClient,
            PythonCoreManager pythonCore,
            BrowserLauncherService browserLauncher,
            CharacterVaultService characterVault,
            ScriptStudioService scriptStudio,
            SkillKnowledgeService skillKnowledge,
            WorkspaceStateService workspaceState,
            BatchStudioService batchStudio,
            AccountProxyRuntimeService runtimeService) {
        this(config, httpClient, pythonCore, browserLauncher, characterVault,
                scriptStudio, skillKnowledge, workspaceState, batchStudio, runtimeService,
                new ProxyShieldService());
    }

    public MuseApiProxy(
            PortalConfig config,
            HttpClient httpClient,
            PythonCoreManager pythonCore,
            BrowserLauncherService browserLauncher,
            CharacterVaultService characterVault,
            ScriptStudioService scriptStudio,
            SkillKnowledgeService skillKnowledge,
            WorkspaceStateService workspaceState,
            BatchStudioService batchStudio,
            AccountProxyRuntimeService runtimeService,
            ProxyShieldService proxyShield) {
        this.config = config;
        this.httpClient = httpClient;
        this.pythonCore = pythonCore;
        this.browserLauncher = browserLauncher;
        this.characterVault = characterVault;
        this.scriptStudio = scriptStudio;
        this.skillKnowledge = skillKnowledge;
        this.workspaceState = workspaceState;
        this.batchStudio = batchStudio;
        this.runtimeService = runtimeService;
        this.proxyShield = proxyShield != null ? proxyShield : new ProxyShieldService();
        if (this.browserLauncher != null) {
            this.browserLauncher.setProxyShieldService(this.proxyShield);
            this.browserLauncher.setRuntimeFailoverHandler(this::handleRuntimeBrowserFailover);
        }
        this.proxyShield.setOnChangeCallback(() -> this.runtimeService.broadcast("proxy_shield_changed", Map.of("ts", System.currentTimeMillis())));
        this.affiliateStudio = new AffiliateStudioService(config, httpClient, scriptStudio, this::resolveApiKey);
        this.affiliateStudio.setCapabilityRouter(cap -> {
            Map<String, String> pick = assignProxyForCapability(cap, "", "", java.util.Set.of());
            if ("video".equalsIgnoreCase(cap) && "true".equals(pick.get("shieldBlocked"))) {
                throw new ProxyShieldService.ShieldBlockedException(
                        pick.getOrDefault("shieldError", "[Bảo vệ 6 lớp] Chặn tạo video do không có proxy sạch."));
            }
        });
        this.comicStudio = new ComicStudioService(config, httpClient, characterVault, this::resolveApiKey);
        this.comicStudio.setCapabilityRouter((cap, accId, prxId) -> {
            Map<String, String> pick = assignProxyForCapability(cap, accId, prxId, java.util.Set.of());
            if ("video".equalsIgnoreCase(cap) && "true".equals(pick.get("shieldBlocked"))) {
                throw new ProxyShieldService.ShieldBlockedException(
                        pick.getOrDefault("shieldError", "[Bảo vệ 6 lớp] Chặn tạo video do không có proxy sạch."));
            }
        });
        this.comicStudio.setOnChangeCallback(() -> this.runtimeService.broadcast("comic_changed", Map.of("ts", System.currentTimeMillis())));
        this.cgVideoStudio = new CgVideoStudioService(config, httpClient, scriptStudio, this::resolveApiKey);
        this.imageStudio = new ImageStudioService(config, httpClient);
        this.googleAccounts = new GoogleFlowAccountService();
        this.googleAccounts.setOnChangeCallback(() -> this.runtimeService.broadcast("google_accounts_changed", Map.of("ts", System.currentTimeMillis())));
        this.googleVeoClient = new GoogleVeoApiClient(httpClient);
        this.googleFlowCdp = new GoogleFlowCdpService(browserLauncher, this.googleAccounts);
        this.googleVideoTasks = new GoogleVideoTaskService(this.googleAccounts, this.googleVeoClient, this.googleFlowCdp, httpClient);
        this.comicStudio.setGoogleVideoServices(this.googleAccounts, this.googleVideoTasks);
        this.affiliateStudio.setGoogleVideoServices(this.googleAccounts, this.googleVideoTasks);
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

            // 1b. Proxy Shield, Gatekeeper, Persistent CDP Sessions & Echo
            if (path.startsWith("/api/proxy-shield/")) {
                handleProxyShield(exchange, method, path, query);
                return;
            }

            // 1c. Mo trinh duyet Antidetect + Proxy theo port & tai khoan (co Gatekeeper + Force)
            if ("/api/browser/launch".equals(path) && "POST".equals(method)) {
                byte[] raw = exchange.getRequestBody().readAllBytes();
                int port = 9222;
                String targetUrl = "https://muse.ai";
                String proxy = "";
                String accountId = "";
                String proxyId = "";
                boolean force = false;
                if (raw.length > 0) {
                    Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                    if (body.get("port") instanceof Number n) port = n.intValue();
                    targetUrl = LocalJson.getString(body, "url", "https://muse.ai");
                    proxy = LocalJson.getString(body, "proxy", "");
                    accountId = LocalJson.getString(body, "accountId", "");
                    proxyId = LocalJson.getString(body, "proxyId", "");
                    force = Boolean.TRUE.equals(body.get("force"));
                }
                Map<String, Object> launchRes = browserLauncher.launch(port, targetUrl, proxy, accountId, proxyId, force);
                int status = Boolean.TRUE.equals(launchRes.get("gatekeeperBlocked")) ? 409 : 200;
                if (status == 200) {
                    runtimeService.broadcast("proxy_shield_changed", Map.of("action", "browser_launch", "port", port));
                }
                sendJson(exchange, status, launchRes);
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
            if (path.startsWith("/google-media/") && "GET".equals(method)) {
                handleGoogleMedia(exchange, path.substring("/google-media/".length()));
                return;
            }
            if (path.startsWith("/api/google/")) {
                handleGoogleAccounts(exchange, method, path);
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
            if (path.startsWith("/api/video-studio/")) {
                handleVideoStudio(exchange, method, path);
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
                handleImagesApi(exchange, method, path, qs);
                return;
            }
            if ("/api/video/chat-cleanup-setting".equals(path)) {
                handleVideoChatCleanupSetting(exchange, method);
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
            if (path.startsWith("/api/admin/proxies/") && "PATCH".equals(method)) {
                String proxyId = path.substring("/api/admin/proxies/".length());
                Map<String, Object> body = readJsonBody(exchange);
                boolean enabled = !(body.get("enabled") instanceof Boolean b) || b;
                runtimeService.recordProxyEnabled(proxyId, enabled);
                try {
                    HttpResponse<byte[]> resp = sendAdminJson("/admin/proxies/" + proxyId, "PATCH", Map.of("enabled", enabled));
                    runtimeService.triggerSyncSoon(true);
                    writeByteResponse(exchange, resp);
                } catch (IOException ioEx) {
                    if (!isOfflineException(ioEx)) throw ioEx;
                    sendJson(exchange, 200, Map.of("ok", true, "offlineSaved", true, "enabled", enabled));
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
                    if (path.startsWith("/api/admin/proxies")) {
                        if (path.endsWith("/check") && path.length() > "/api/admin/proxies//check".length()) {
                            String pid = path.substring("/api/admin/proxies/".length(), path.length() - "/check".length());
                            String rawUrl = resolveRawProxyUrlById(pid);
                            if (!rawUrl.isBlank()) proxyShield.triggerBackgroundScan(rawUrl);
                        } else if (path.endsWith("/check-all") || path.endsWith("/import")) {
                            for (String rawUrl : fetchRawProxyUrlMap().values()) {
                                proxyShield.triggerBackgroundScan(rawUrl);
                            }
                        }
                    }
                }
                return;
            }

            sendError(exchange, 404, "Không tìm thấy endpoint: " + path);
        } catch (ProxyShieldService.ShieldBlockedException e) {
            sendShieldBlocked(exchange, e.getMessage());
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
        String videoProvider = GoogleFlowAccountService.normalizeProvider(
                LocalJson.getString(body, "video_provider", LocalJson.getString(body, "provider", "muse")));
        if (GoogleFlowAccountService.PROVIDER_FLOW.equals(videoProvider)
                || GoogleFlowAccountService.PROVIDER_VEO.equals(videoProvider)) {
            boolean hadStartFrame = !LocalJson.getString(body, "startFrame", "").trim().isEmpty()
                    || Boolean.TRUE.equals(body.get("has_start_frame"));
            Map<String, Object> museBodyBackup = new LinkedHashMap<>(body);
            cgVideoStudio.prepareChainedVideoPayload(body);
            if (hadStartFrame) {
                body.put("has_start_frame", true);
            }
            body.put("video_provider", videoProvider);
            boolean allowFallback = Boolean.TRUE.equals(body.get("fallback_to_muse"));
            GoogleVideoTaskService.MuseFallbackBlocking fallback = allowFallback
                    ? (reason -> runMuseVideoFallbackBlocking(museBodyBackup, preferredProxyId))
                    : null;
            Map<String, Object> task = googleVideoTasks.createTask(body, fallback);
            sendJson(exchange, 200, task);
            return;
        }
        forwardVideoGenerationWithFailover(exchange, targetPathAndQuery, body, preferredAccountId, preferredProxyId);
    }

    @SuppressWarnings("unchecked")
    private void handleImagesApi(HttpExchange exchange, String method, String path, String qs)
            throws IOException, InterruptedException {
        if ("/api/images/history".equals(path)) {
            if ("GET".equals(method)) {
                sendJson(exchange, 200, imageStudio.listHistory());
                return;
            }
            if ("POST".equals(method)) {
                byte[] raw = exchange.getRequestBody().readAllBytes();
                Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
                try {
                    sendJson(exchange, 200, imageStudio.appendHistory(body));
                } catch (IllegalArgumentException ex) {
                    sendError(exchange, 400, ex.getMessage());
                }
                return;
            }
            if ("DELETE".equals(method)) {
                sendJson(exchange, 200, imageStudio.clearHistory());
                return;
            }
        }
        if (path.startsWith("/api/images/history/") && "DELETE".equals(method)) {
            String id = path.substring("/api/images/history/".length()).trim();
            try {
                sendJson(exchange, 200, imageStudio.deleteHistoryItem(id));
            } catch (IllegalArgumentException ex) {
                sendError(exchange, 404, ex.getMessage());
            }
            return;
        }
        if ("/api/images/download-zip".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8));
            java.util.List<String> urls = new java.util.ArrayList<>();
            if (body.get("urls") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    String s = o == null ? "" : String.valueOf(o).trim();
                    if (!s.isEmpty()) urls.add(s);
                }
            }
            String title = LocalJson.getString(body, "title", "muse-images").trim();
            try {
                byte[] zipBytes = imageStudio.buildImagesZip(urls, title);
                String safeName = (title.isEmpty() ? "muse-images" : title.replaceAll("[^a-zA-Z0-9_-]", "_")) + ".zip";
                Headers h = exchange.getResponseHeaders();
                addCorsHeaders(h);
                h.set("Content-Type", "application/zip");
                h.set("Content-Disposition", "attachment; filename=\"" + safeName + "\"");
                exchange.sendResponseHeaders(200, zipBytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(zipBytes);
                }
            } catch (IllegalArgumentException ex) {
                sendError(exchange, 400, ex.getMessage());
            } catch (IllegalStateException ex) {
                sendError(exchange, 502, ex.getMessage());
            }
            return;
        }

        String suffix = path.substring("/api/images".length());
        if ("POST".equals(method) && "/generations".equals(suffix)) {
            handleCreateImageWithShield(exchange, "/v1/images/generations" + qs);
            return;
        }
        if ("POST".equals(method)) {
            Map<String, String> pick = assignProxyForCapability("image", "", "", java.util.Set.of(), true);
            if ("true".equals(pick.get("shieldBlocked"))) {
                sendShieldBlocked(exchange, pick.getOrDefault("shieldError",
                        "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn tạo/sửa ảnh bằng Cookie để chống rò IP gốc VN."));
                return;
            }
            if (!pick.getOrDefault("info", "").isEmpty()) {
                exchange.getResponseHeaders().set("X-Auto-Proxy", pick.get("info"));
            }
            if (!pick.getOrDefault("shieldSummary", "").isEmpty()) {
                exchange.getResponseHeaders().set("X-Proxy-Shield", pick.get("shieldSummary"));
            }
        }
        forwardRequest(exchange, method, "/v1/images" + suffix + qs, true, false);
    }

    @SuppressWarnings("unchecked")
    private void handleCreateImageWithShield(HttpExchange exchange, String targetPathAndQuery)
            throws IOException, InterruptedException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String rawStr = new String(raw, StandardCharsets.UTF_8);
        Map<String, Object> body = new LinkedHashMap<>(LocalJson.parseObject(rawStr));
        String preferredAccountId = LocalJson.getString(body, "account_id", "").trim();
        String preferredProxyId = LocalJson.getString(body, "proxy_id", "").trim();
        boolean shieldEnabled = !(body.get("shield_enabled") instanceof Boolean b) || b;

        if (preferredAccountId.isEmpty()) {
            body.remove("account_id");
        } else {
            body.put("account_id", preferredAccountId);
        }
        body.remove("proxy_id");
        body.remove("shield_enabled");

        Map<String, String> pick = assignProxyForCapability(
                "image", preferredAccountId, preferredProxyId, java.util.Set.of(), shieldEnabled);
        if ("true".equals(pick.get("shieldBlocked"))) {
            sendShieldBlocked(exchange, pick.getOrDefault("shieldError",
                    "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn tạo ảnh bằng Cookie để chống rò IP gốc VN."));
            return;
        }
        String assignedInfo = pick.getOrDefault("info", "");
        String shieldSummary = pick.getOrDefault("shieldSummary", "");

        byte[] forwardBytes = LocalJson.stringify(body).getBytes(StandardCharsets.UTF_8);
        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + targetPathAndQuery))
                .timeout(Duration.ofSeconds(330))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(forwardBytes));
        String apiKey = resolveApiKey();
        if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

        HttpResponse<byte[]> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofByteArray());
        Headers respHeaders = exchange.getResponseHeaders();
        addCorsHeaders(respHeaders);
        if (!assignedInfo.isEmpty()) {
            respHeaders.set("X-Auto-Proxy", assignedInfo);
        }
        if (!shieldSummary.isEmpty()) {
            respHeaders.set("X-Proxy-Shield", shieldSummary);
        }
        String ct = resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
        respHeaders.set("Content-Type", ct);
        byte[] outBytes = resp.body() != null ? resp.body() : new byte[0];
        exchange.sendResponseHeaders(resp.statusCode(), outBytes.length == 0 ? -1 : outBytes.length);
        if (outBytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(outBytes);
            }
        }
    }

    private void forwardVideoGenerationWithFailover(
            HttpExchange exchange,
            String targetPathAndQuery,
            Map<String, Object> body,
            String preferredAccountId,
            String preferredProxyId) throws IOException, InterruptedException {
        if (preferredAccountId == null || preferredAccountId.isEmpty()) {
            body.remove("account_id");
        } else {
            body.put("account_id", preferredAccountId);
        }
        body.remove("proxy_id");
        if (!body.containsKey("auto_delete_chat") && googleAccounts != null) {
            body.put("auto_delete_chat", googleAccounts.isAutoDeleteVideoChat());
        }
        cgVideoStudio.prepareChainedVideoPayload(body);
        byte[] forwardBytes = LocalJson.stringify(body).getBytes(StandardCharsets.UTF_8);

        java.util.Set<String> triedProxies = new java.util.HashSet<>();
        Map<String, String> pick = assignProxyForCapability("video", preferredAccountId, preferredProxyId, triedProxies);
        if ("true".equals(pick.get("shieldBlocked"))) {
            sendShieldBlocked(exchange, pick.getOrDefault("shieldError",
                    "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn tạo video bằng Cookie để chống rò IP gốc VN."));
            return;
        }
        String assignedInfo = pick.getOrDefault("info", "");
        String shieldSummary = pick.getOrDefault("shieldSummary", "");

        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + targetPathAndQuery))
                .timeout(Duration.ofSeconds(210))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(forwardBytes));
        String apiKey = resolveApiKey();
        if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

        HttpResponse<byte[]> lastResp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofByteArray());

        Headers respHeaders = exchange.getResponseHeaders();
        addCorsHeaders(respHeaders);
        if (!assignedInfo.isEmpty()) {
            respHeaders.set("X-Auto-Proxy", assignedInfo);
        }
        if (!shieldSummary.isEmpty()) {
            respHeaders.set("X-Proxy-Shield", shieldSummary);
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
        if (GoogleVideoTaskService.isGoogleTaskId(taskId)) {
            Map<String, Object> gTask = googleVideoTasks.getTask(taskId);
            if (gTask == null) {
                sendError(exchange, 404, "Không tìm thấy tác vụ Google Video: " + taskId);
                return;
            }
            sendJson(exchange, 200, gTask);
            return;
        }
        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/" + taskId))
                .timeout(Duration.ofSeconds(30))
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
                    if (!videoJson.containsKey("chat_deleted") && taskMeta.get("chat_deleted") instanceof Boolean b) {
                        videoJson.put("chat_deleted", b);
                    }
                    if (LocalJson.getString(videoJson, "chat_delete_note", "").isEmpty()) {
                        String metaNote = LocalJson.getString(taskMeta, "chat_delete_note", "");
                        if (!metaNote.isEmpty()) videoJson.put("chat_delete_note", metaNote);
                    }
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
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("totalEnabled", Math.max(1, totalEnabled));
        out.put("chat", Math.max(1, chat));
        out.put("image", Math.max(1, image));
        out.put("video", Math.max(1, video));
        out.put("speech", Math.max(1, speech));
        out.put("googleFlowEnabled", googleAccounts.countEnabledAccounts(GoogleFlowAccountService.PROVIDER_FLOW));
        out.put("googleFlowFree", googleAccounts.countFreeAccounts(GoogleFlowAccountService.PROVIDER_FLOW));
        out.put("googleVeoEnabled", googleAccounts.countEnabledAccounts(GoogleFlowAccountService.PROVIDER_VEO));
        out.put("googleVeoFree", googleAccounts.countFreeAccounts(GoogleFlowAccountService.PROVIDER_VEO));
        return out;
    }

    static boolean isSupportedProxyScheme(String scheme) {
        if (scheme == null) return false;
        String s = scheme.trim().toLowerCase();
        return "http".equals(s)
                || "https".equals(s)
                || "socks5".equals(s)
                || "socks5h".equals(s)
                || "socks4".equals(s)
                || "socks4a".equals(s);
    }

    private boolean verifyVideoProxyForShield(
            String pid,
            Map<String, Object> proxyObj,
            Map<String, String> rawProxyUrls,
            java.util.Set<String> excludeProxyIds,
            boolean enforceGatekeeper,
            Map<String, ProxyShieldService.ScanRecord> verifiedRecs,
            Map<String, ProxyGatekeeper.GatekeeperResult> verifiedGates) {
        if (pid == null || pid.isBlank() || proxyObj == null) return false;
        if (excludeProxyIds != null && excludeProxyIds.contains(pid)) return false;
        if (!"alive".equals(LocalJson.getString(proxyObj, "status", ""))) return false;
        String scheme = LocalJson.getString(proxyObj, "scheme", "").toLowerCase();
        if (!isSupportedProxyScheme(scheme)) return false;
        String rawUrl = rawProxyUrls.getOrDefault(pid, "");
        if (!enforceGatekeeper) {
            if (!rawUrl.isEmpty() && !verifiedRecs.containsKey(pid)) {
                ProxyShieldService.ScanRecord cached = proxyShield.getCachedScan(rawUrl);
                if (cached != null) {
                    verifiedRecs.put(pid, cached);
                    verifiedGates.put(pid, proxyShield.evaluateRecord(cached));
                }
            }
            return true;
        }
        if (verifiedGates.containsKey(pid)) {
            ProxyGatekeeper.GatekeeperResult g = verifiedGates.get(pid);
            ProxyShieldService.ScanRecord r = verifiedRecs.get(pid);
            return g != null && g.passed() && (r == null || r.ok());
        }
        if (rawUrl.isEmpty()) {
            ProxyGatekeeper.GatekeeperResult g = proxyShield.evaluateForAutoAssign(
                    "", LocalJson.getString(proxyObj, "country", ""), getInt(proxyObj, "latency_ms", 0));
            verifiedGates.put(pid, g);
            return g.passed();
        }
        ProxyShieldService.ScanRecord rec = proxyShield.scanProxy(rawUrl, false);
        ProxyGatekeeper.GatekeeperResult gate = proxyShield.evaluateRecord(rec);
        verifiedRecs.put(pid, rec);
        verifiedGates.put(pid, gate);
        return rec.ok() && gate.passed();
    }

    private Map<String, String> buildVideoAssignedMap(
            String proxyId,
            String accId,
            String info,
            Map<String, ProxyShieldService.ScanRecord> verifiedRecs,
            Map<String, ProxyGatekeeper.GatekeeperResult> verifiedGates,
            Map<String, String> rawProxyUrls) {
        ProxyShieldService.ScanRecord rec = verifiedRecs.get(proxyId);
        if (rec == null && rawProxyUrls != null) {
            String raw = rawProxyUrls.getOrDefault(proxyId, "");
            if (!raw.isEmpty()) rec = proxyShield.getCachedScan(raw);
        }
        ProxyGatekeeper.GatekeeperResult gate = verifiedGates.get(proxyId);
        if (gate == null && rec != null) {
            gate = proxyShield.evaluateRecord(rec);
        }
        String summary = proxyShield.formatCookieShieldSummary(rec, gate);
        Map<String, String> out = new LinkedHashMap<>();
        out.put("proxyId", proxyId);
        out.put("accountId", accId);
        out.put("info", info);
        out.put("shieldLayers", "6/6");
        out.put("shieldSummary", summary);
        return out;
    }

    private static Map<String, String> buildShieldBlockedMap(String accId, String detail) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("shieldBlocked", "true");
        out.put("shieldError", "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn tạo video bằng Cookie để chống rò IP gốc VN: "
                + detail + ". Hãy thêm/bật proxy sạch (ngoài VN, khớp ARIN RDAP & CF Edge) hoặc tắt Kill-Switch trong Proxy Shield.");
        out.put("accountId", accId != null ? accId : "");
        out.put("info", "BLOCKED · Kill-Switch 6/6");
        out.put("shieldSummary", "BLOCKED · Kill-Switch 6/6");
        return out;
    }

    private Map<String, String> assignProxyForCapability(
            String capability,
            String preferredAccountId,
            String preferredProxyId,
            java.util.Set<String> excludeProxyIds) {
        return assignProxyForCapability(capability, preferredAccountId, preferredProxyId, excludeProxyIds, false);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> assignProxyForCapability(
            String capability,
            String preferredAccountId,
            String preferredProxyId,
            java.util.Set<String> excludeProxyIds,
            boolean enforceImageShield) {
        if ("image".equalsIgnoreCase(capability) && !enforceImageShield) {
            return resolveDirectAccountWithoutProxy(capability, preferredAccountId);
        }
        final boolean isVideo = "video".equalsIgnoreCase(capability)
                || ("image".equalsIgnoreCase(capability) && enforceImageShield);
        synchronized (proxyAssignLock) {
            try {
                Map<String, Object> proxiesRoot = fetchAdminJson("/admin/proxies");
                java.util.List<Map<String, Object>> proxies = new java.util.ArrayList<>();
                if (proxiesRoot.get("proxies") instanceof java.util.List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m) proxies.add((Map<String, Object>) m);
                    }
                }

                Map<String, String> rawProxyUrls = fetchRawProxyUrlMap();
                Map<String, Map<String, Object>> proxyById = new LinkedHashMap<>();
                Map<String, Map<String, Object>> aliveProxyById = new LinkedHashMap<>();
                Map<String, Map<String, Object>> cleanAliveProxyById = new LinkedHashMap<>();
                Map<String, Integer> shieldScoreById = new LinkedHashMap<>();
                Map<String, ProxyShieldService.ScanRecord> verifiedRecs = new LinkedHashMap<>();
                Map<String, ProxyGatekeeper.GatekeeperResult> verifiedGates = new LinkedHashMap<>();
                ProxyShieldService.Settings shieldCfg = proxyShield.getSettings();
                boolean enforceGatekeeper = !ProxyGatekeeper.MODE_OFF.equals(shieldCfg.gatekeeperMode);
                boolean enforceKillSwitch = shieldCfg.killSwitch;
                java.util.List<String> blockReasonsSummary = new java.util.ArrayList<>();

                for (Map<String, Object> p : proxies) {
                    String pid = LocalJson.getString(p, "id", "");
                    String scheme = LocalJson.getString(p, "scheme", "").toLowerCase();
                    if (pid.isEmpty()) continue;
                    proxyById.put(pid, p);
                    if (!isProxyEnabled(p)) continue;
                    if ("alive".equals(LocalJson.getString(p, "status", ""))
                            && isSupportedProxyScheme(scheme)
                            && (excludeProxyIds == null || !excludeProxyIds.contains(pid))) {
                        aliveProxyById.put(pid, p);
                        String rawUrl = rawProxyUrls.getOrDefault(pid, "");
                        ProxyShieldService.ScanRecord cached = rawUrl.isEmpty() ? null : proxyShield.getCachedScan(rawUrl);
                        if (cached != null) {
                            verifiedRecs.put(pid, cached);
                        }
                        ProxyGatekeeper.GatekeeperResult gate = proxyShield.evaluateForAutoAssign(
                                rawUrl,
                                LocalJson.getString(p, "country", ""),
                                getInt(p, "latency_ms", 0));
                        shieldScoreById.put(pid, gate.qualityScore());
                        if (cached != null) {
                            verifiedGates.put(pid, gate);
                        }
                        if (gate.passed()) {
                            cleanAliveProxyById.put(pid, p);
                        } else if (blockReasonsSummary.size() < 3 && !gate.reasons().isEmpty()) {
                            blockReasonsSummary.add(LocalJson.getString(p, "proxy_masked", pid) + ": " + String.join("; ", gate.reasons()));
                        }
                    }
                }
                Map<String, Map<String, Object>> effectiveAliveById = enforceGatekeeper
                        ? cleanAliveProxyById
                        : aliveProxyById;

                Map<String, Object> explicitProxy = null;
                if (!preferredProxyId.isEmpty()) {
                    explicitProxy = proxyById.get(preferredProxyId);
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

                // Sort alive candidates (prefer clean + high score + low account count + low latency)
                java.util.List<Map<String, Object>> sortedAlive = new java.util.ArrayList<>(
                        effectiveAliveById.isEmpty() && !enforceGatekeeper
                                ? aliveProxyById.values()
                                : effectiveAliveById.values());
                sortedAlive.sort((a, b) -> {
                    int ca = getInt(a, "account_count", 0);
                    int cb = getInt(b, "account_count", 0);
                    if (ca != cb) return Integer.compare(ca, cb);
                    int sa = shieldScoreById.getOrDefault(LocalJson.getString(a, "id", ""), 50);
                    int sb = shieldScoreById.getOrDefault(LocalJson.getString(b, "id", ""), 50);
                    if (sa != sb) return Integer.compare(sb, sa);
                    return Integer.compare(getInt(a, "latency_ms", Integer.MAX_VALUE), getInt(b, "latency_ms", Integer.MAX_VALUE));
                });

                // For video with Gatekeeper ON: build deep-verified clean pool (bounded live scan up to 4 unscanned proxies)
                java.util.List<Map<String, Object>> videoCleanPool = new java.util.ArrayList<>();
                if (isVideo) {
                    int liveScans = 0;
                    for (Map<String, Object> cand : sortedAlive) {
                        String pid = LocalJson.getString(cand, "id", "");
                        boolean alreadyCached = verifiedGates.containsKey(pid);
                        if (!alreadyCached && enforceGatekeeper && liveScans >= 4) {
                            String rUrl = rawProxyUrls.getOrDefault(pid, "");
                            if (!rUrl.isEmpty()) proxyShield.triggerBackgroundScan(rUrl);
                            continue;
                        }
                        if (!alreadyCached && enforceGatekeeper) liveScans++;
                        if (verifyVideoProxyForShield(pid, cand, rawProxyUrls, excludeProxyIds, enforceGatekeeper, verifiedRecs, verifiedGates)) {
                            videoCleanPool.add(cand);
                        } else {
                            ProxyGatekeeper.GatekeeperResult g = verifiedGates.get(pid);
                            if (g != null && !g.reasons().isEmpty() && blockReasonsSummary.size() < 4) {
                                blockReasonsSummary.add(LocalJson.getString(cand, "proxy_masked", pid) + ": " + String.join("; ", g.reasons()));
                            }
                        }
                    }
                }

                if (!preferredAccountId.isEmpty() || explicitProxy != null) {
                    String accId = LocalJson.getString(targetAcc, "id", "");
                    String accLabel = LocalJson.getString(targetAcc, "label", accId);
                    String curProxyId = LocalJson.getString(targetAcc, "proxy_id", "").trim();
                    Map<String, Object> pinned = !curProxyId.isEmpty() ? proxyById.get(curProxyId) : null;

                    if (explicitProxy != null && !isProxyEnabled(explicitProxy)) {
                        if (isVideo && (enforceGatekeeper || enforceKillSwitch)) {
                            return buildShieldBlockedMap(accId, "Proxy đã chọn đang TẮT, không thể sử dụng");
                        }
                        explicitProxy = null;
                    }
                    if (isVideo && explicitProxy != null) {
                        String expId = LocalJson.getString(explicitProxy, "id", "");
                        boolean expOk = verifyVideoProxyForShield(expId, explicitProxy, rawProxyUrls, excludeProxyIds,
                                enforceGatekeeper, verifiedRecs, verifiedGates);
                        if (!expOk && (enforceGatekeeper || enforceKillSwitch)) {
                            ProxyGatekeeper.GatekeeperResult g = verifiedGates.get(expId);
                            String reason = (g != null && !g.reasons().isEmpty())
                                    ? String.join("; ", g.reasons())
                                    : "Proxy đã chọn không sống hoặc không đạt Gatekeeper";
                            return buildShieldBlockedMap(accId, reason);
                        }
                    }

                    boolean pinnedValid = pinned != null && isProxyEnabled(pinned) && (!isVideo || verifyVideoProxyForShield(
                            curProxyId, pinned, rawProxyUrls, excludeProxyIds, enforceGatekeeper, verifiedRecs, verifiedGates));
                    Map<String, Object> chosen = explicitProxy != null ? explicitProxy : (pinnedValid ? pinned : null);
                    if (chosen == null) {
                        java.util.List<Map<String, Object>> candidatePool = isVideo
                                ? videoCleanPool
                                : (!enforceGatekeeper ? proxies : new java.util.ArrayList<>(cleanAliveProxyById.values()));
                        chosen = findLowestLatencyAliveProxy(candidatePool, true, excludeProxyIds);
                        if (chosen == null) chosen = findLowestLatencyAliveProxy(candidatePool, false, excludeProxyIds);
                    }
                    if (chosen != null) {
                        String bestProxyId = LocalJson.getString(chosen, "id", "");
                        String bestProxyMasked = LocalJson.getString(chosen, "proxy_masked", bestProxyId);
                        int bestLatency = getInt(chosen, "latency_ms", 0);
                        if (!bestProxyId.equals(curProxyId)) {
                            patchAccountProxy(accId, bestProxyId);
                        }
                        String info = bestProxyMasked + " (" + bestLatency + " ms) · " + accLabel;
                        if (isVideo) {
                            return buildVideoAssignedMap(bestProxyId, accId, info, verifiedRecs, verifiedGates, rawProxyUrls);
                        }
                        return Map.of("proxyId", bestProxyId, "accountId", accId, "info", info);
                    }
                    if (isVideo && enforceKillSwitch) {
                        String detail = aliveProxyById.isEmpty()
                                ? "Không có proxy nào đang sống (alive)"
                                : (blockReasonsSummary.isEmpty()
                                    ? "Không có proxy nào đạt điều kiện Gatekeeper (" + shieldCfg.gatekeeperMode + ")"
                                    : String.join(" | ", blockReasonsSummary));
                        return buildShieldBlockedMap(accId, detail);
                    }
                    return Map.of("accountId", accId, "info", "Trực tiếp · " + accLabel);
                }

                // Auto mode: for video, enforce 6-layer Gatekeeper even on already-pinned proxies (auto hot-swap dirty/dead proxies)
                java.util.List<Map<String, Object>> assignPool = isVideo ? videoCleanPool : sortedAlive;
                int rrP = 0;
                Map<String, Object> targetProxy = null;
                for (Map<String, Object> acc : eligible) {
                    String aid = LocalJson.getString(acc, "id", "");
                    String curP = LocalJson.getString(acc, "proxy_id", "").trim();
                    Map<String, Object> keep = !curP.isEmpty() ? proxyById.get(curP) : null;
                    boolean keepOk = keep != null && isProxyEnabled(keep) && (!isVideo || verifyVideoProxyForShield(
                            curP, keep, rawProxyUrls, excludeProxyIds, enforceGatekeeper, verifiedRecs, verifiedGates));
                    if (keepOk) {
                        if (acc == targetAcc) targetProxy = keep;
                        continue;
                    }
                    if (!assignPool.isEmpty()) {
                        Map<String, Object> assignP = assignPool.get(rrP % assignPool.size());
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
                    String info = pMask + " (" + pLat + " ms) · " + tLabel;
                    if (isVideo) {
                        return buildVideoAssignedMap(pid, tId, info, verifiedRecs, verifiedGates, rawProxyUrls);
                    }
                    return Map.of("proxyId", pid, "accountId", tId, "info", info);
                }
                if (isVideo && enforceKillSwitch) {
                    String detail = aliveProxyById.isEmpty()
                            ? "Không có proxy nào đang sống (alive)"
                            : (blockReasonsSummary.isEmpty()
                                ? "Tất cả " + aliveProxyById.size() + " proxy sống đều bị Gatekeeper chặn (" + shieldCfg.gatekeeperMode + ")"
                                : String.join(" | ", blockReasonsSummary));
                    return buildShieldBlockedMap(tId, detail);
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

    static boolean isProxyEnabled(Map<String, Object> p) {
        if (p == null) return false;
        Object v = p.get("enabled");
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        if (v instanceof String s) return !"false".equalsIgnoreCase(s.trim()) && !"0".equals(s.trim());
        return true;
    }

    static Map<String, Object> findLowestLatencyAliveProxy(
            java.util.List<Map<String, Object>> proxies,
            boolean requireIdle,
            java.util.Set<String> excludeProxyIds) {
        Map<String, Object> best = null;
        int bestLat = Integer.MAX_VALUE;
        for (Map<String, Object> p : proxies) {
            if (!isProxyEnabled(p)) continue;
            String pid = LocalJson.getString(p, "id", "");
            if (excludeProxyIds != null && excludeProxyIds.contains(pid)) continue;
            if (!"alive".equals(LocalJson.getString(p, "status", ""))) continue;
            String scheme = LocalJson.getString(p, "scheme", "").toLowerCase();
            if (!isSupportedProxyScheme(scheme)) continue;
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
                    parsed = LocalJson.parseObject(new String(resp.body(), StandardCharsets.UTF_8));
                }
                sendJson(exchange, resp.statusCode(), enrichProxiesPayload(parsed));
                return;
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
            sendJson(exchange, 200, enrichProxiesPayload(runtimeService.getCachedProxiesResponse()));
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
    private void handleVideoStudio(HttpExchange exchange, String method, String path) throws Exception {
        if ("/api/video-studio/template".equals(path) && "GET".equals(method)) {
            boolean hasFfmpeg = scriptStudio.resolveFfmpegExecutable() != null;
            sendJson(exchange, 200, Map.of(
                    "ok", true,
                    "defaultPromptTemplate", CgVideoStudioService.DEFAULT_CG_PROMPT_TEMPLATE,
                    "ffmpegAvailable", hasFfmpeg
            ));
            return;
        }
        if (!"POST".equals(method)) {
            sendError(exchange, 405, "Chỉ hỗ trợ POST cho endpoint video-studio");
            return;
        }
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = raw.length > 0
                ? new LinkedHashMap<>(LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8)))
                : new LinkedHashMap<>();

        if ("/api/video-studio/analyze".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "").trim();
            String prxId = LocalJson.getString(body, "proxy_id", "").trim();
            assignProxyForCapability("chat", accId, prxId, java.util.Set.of());
            try {
                sendJson(exchange, 200, cgVideoStudio.analyzeToCgJson(body));
            } catch (IllegalArgumentException e) {
                sendError(exchange, 400, e.getMessage());
            }
            return;
        }

        if ("/api/video-studio/validate-json".equals(path)) {
            try {
                String jsonText = LocalJson.getString(body, "jsonText", "");
                Map<String, Object> normalized = cgVideoStudio.parseAndNormalizeConfig(jsonText, Map.of());
                sendJson(exchange, 200, Map.of(
                        "ok", true,
                        "config", normalized,
                        "jsonText", CgVideoStudioService.prettyPrintJson(normalized),
                        "clipPlan", cgVideoStudio.buildClipPlan(normalized)
                ));
            } catch (Exception e) {
                sendError(exchange, 400, "JSON không hợp lệ: " + e.getMessage());
            }
            return;
        }

        if ("/api/video-studio/procedural".equals(path)) {
            try {
                sendJson(exchange, 200, cgVideoStudio.generateProceduralArtifacts(body));
            } catch (Exception e) {
                sendError(exchange, 400, e.getMessage());
            }
            return;
        }

        if ("/api/video-studio/render-act".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "").trim();
            String prxId = LocalJson.getString(body, "proxy_id", "").trim();
            Map<String, Object> cfg = body.get("config") instanceof Map<?, ?> m
                    ? new LinkedHashMap<>((Map<String, Object>) m)
                    : cgVideoStudio.parseAndNormalizeConfig(LocalJson.getString(body, "jsonText", ""), Map.of());
            cfg = cgVideoStudio.normalizeConfigMap(cfg, Map.of());

            java.util.List<Map<String, Object>> sbList = cfg.get("storyboard") instanceof java.util.List<?> l
                    ? (java.util.List<Map<String, Object>>) (java.util.List<?>) l
                    : java.util.List.of();
            int actIndex = 0;
            if (body.get("actIndex") instanceof Number n) actIndex = n.intValue();
            if (actIndex < 0 || actIndex >= sbList.size()) {
                sendError(exchange, 400, "Chỉ số hồi (actIndex) không hợp lệ.");
                return;
            }
            Map<String, Object> act = new LinkedHashMap<>(sbList.get(actIndex));
            String customDesc = LocalJson.getString(body, "descriptionOverride", "").trim();
            if (!customDesc.isEmpty()) act.put("description", customDesc);

            String promptOverride = LocalJson.getString(body, "promptOverride", "").trim();
            String prompt = promptOverride.isEmpty()
                    ? cgVideoStudio.buildMuseVideoPromptForAct(cfg, act, actIndex, sbList.size())
                    : promptOverride;

            int clipDur = 5;
            if (body.get("duration") instanceof Number n) {
                int rawDur = n.intValue();
                clipDur = rawDur >= 9 ? 10 : (rawDur >= 7 ? 8 : 5);
            } else if (act.get("time_range_sec") instanceof java.util.List<?> tr && tr.size() >= 2) {
                double span = Double.parseDouble(String.valueOf(tr.get(1))) - Double.parseDouble(String.valueOf(tr.get(0)));
                clipDur = span >= 9.0 ? 10 : (span >= 7.0 ? 8 : 5);
            }
            Map<String, Object> fmt = cfg.get("format_spec") instanceof Map<?, ?> fm ? (Map<String, Object>) fm : Map.of();
            String aspectRatio = LocalJson.getString(body, "aspectRatio", LocalJson.getString(fmt, "aspect_ratio", "16:9"));
            if (!"9:16".equals(aspectRatio) && !"1:1".equals(aspectRatio)) aspectRatio = "16:9";

            java.util.List<String> refImages = new java.util.ArrayList<>();
            if (body.get("images") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    String s = String.valueOf(o).trim();
                    if (!s.isEmpty()) refImages.add(s);
                }
            }

            Map<String, Object> vidReq = new LinkedHashMap<>();
            vidReq.put("model", "muse-video");
            vidReq.put("prompt", prompt);
            vidReq.put("duration", clipDur);
            vidReq.put("aspect_ratio", aspectRatio);
            if (!refImages.isEmpty()) {
                vidReq.put("images", refImages);
            }
            if (body.containsKey("startFrame")) vidReq.put("startFrame", body.get("startFrame"));
            if (body.containsKey("originalImages")) vidReq.put("originalImages", body.get("originalImages"));
            if (body.containsKey("lockedDna")) vidReq.put("lockedDna", body.get("lockedDna"));
            if (body.containsKey("seed")) vidReq.put("seed", body.get("seed"));
            if (body.containsKey("includeOriginalRefs")) vidReq.put("includeOriginalRefs", body.get("includeOriginalRefs"));
            String vp = GoogleFlowAccountService.normalizeProvider(
                    LocalJson.getString(body, "video_provider", LocalJson.getString(body, "provider", "muse")));
            if (GoogleFlowAccountService.PROVIDER_FLOW.equals(vp)
                    || GoogleFlowAccountService.PROVIDER_VEO.equals(vp)) {
                vidReq.put("video_provider", vp);
                if (body.containsKey("google_model")) vidReq.put("google_model", body.get("google_model"));
                if (body.containsKey("google_mode")) vidReq.put("google_mode", body.get("google_mode"));
                if (body.containsKey("google_account_id")) vidReq.put("google_account_id", body.get("google_account_id"));
                if (body.containsKey("fallback_to_muse")) vidReq.put("fallback_to_muse", body.get("fallback_to_muse"));
                boolean hadStart = !LocalJson.getString(vidReq, "startFrame", "").trim().isEmpty();
                Map<String, Object> museBackup = new LinkedHashMap<>(vidReq);
                cgVideoStudio.prepareChainedVideoPayload(vidReq);
                if (hadStart) vidReq.put("has_start_frame", true);
                boolean allowFb = Boolean.TRUE.equals(vidReq.get("fallback_to_muse"));
                GoogleVideoTaskService.MuseFallbackBlocking fb = allowFb
                        ? (reason -> runMuseVideoFallbackBlocking(museBackup, prxId))
                        : null;
                sendJson(exchange, 200, googleVideoTasks.createTask(vidReq, fb));
                return;
            }
            forwardVideoGenerationWithFailover(exchange, "/v1/videos/generations", vidReq, accId, prxId);
            return;
        }

        if ("/api/video-studio/extract-last-frame".equals(path)) {
            try {
                sendJson(exchange, 200, cgVideoStudio.extractLastFrame(body));
            } catch (IllegalArgumentException e) {
                sendError(exchange, 400, e.getMessage());
            }
            return;
        }

        if ("/api/video-studio/refine-continuity".equals(path)) {
            assignProxyForCapability("chat",
                    LocalJson.getString(body, "account_id", "").trim(),
                    LocalJson.getString(body, "proxy_id", "").trim(),
                    java.util.Set.of());
            try {
                sendJson(exchange, 200, cgVideoStudio.refineContinuityDna(body));
            } catch (IllegalArgumentException e) {
                sendError(exchange, 400, e.getMessage());
            }
            return;
        }

        if ("/api/video-studio/merge-seamless".equals(path)) {
            java.util.List<String> urls = new java.util.ArrayList<>();
            if (body.get("urls") instanceof java.util.List<?> list) {
                for (Object o : list) urls.add(String.valueOf(o));
            }
            String title = LocalJson.getString(body, "title", "cg-seamless");
            double trimSec = 0.08;
            if (body.get("trimJoinSec") instanceof Number n) {
                trimSec = n.doubleValue();
            }
            try {
                sendJson(exchange, 200, cgVideoStudio.mergeSeamlessClips(urls, title, trimSec));
            } catch (IllegalArgumentException e) {
                sendError(exchange, 400, e.getMessage());
            }
            return;
        }

        if ("/api/video-studio/merge".equals(path)) {
            java.util.List<String> urls = new java.util.ArrayList<>();
            if (body.get("urls") instanceof java.util.List<?> list) {
                for (Object o : list) urls.add(String.valueOf(o));
            }
            String title = LocalJson.getString(body, "title", "cg-procedural");
            sendJson(exchange, 200, scriptStudio.mergeScenesFfmpeg(urls, title));
            return;
        }

        sendError(exchange, 404, "Không tìm thấy endpoint video-studio: " + path);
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
        if ("/api/script-video/rewrite-scene".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "");
            String prxId = LocalJson.getString(body, "proxy_id", "");
            assignProxyForCapability("chat", accId, prxId, java.util.Set.of());
            sendJson(exchange, 200, scriptStudio.rewriteScene(body, resolveApiKey()));
            return;
        }
        if ("/api/script-video/regen-char-image".equals(path)) {
            assignProxyForCapability("image", "", "", java.util.Set.of());
            sendJson(exchange, 200, scriptStudio.regenerateCharacterImage(body, resolveApiKey()));
            return;
        }
        if ("/api/script-video/render-scene".equals(path)) {
            String accId = LocalJson.getString(body, "account_id", "").trim();
            String prxId = LocalJson.getString(body, "proxy_id", "").trim();
            String videoProvider = GoogleFlowAccountService.normalizeProvider(
                    LocalJson.getString(body, "video_provider", LocalJson.getString(body, "provider", "muse")));
            boolean isGoogleProv = GoogleFlowAccountService.PROVIDER_FLOW.equals(videoProvider)
                    || GoogleFlowAccountService.PROVIDER_VEO.equals(videoProvider);

            String prompt = scriptStudio.buildSceneVideoPrompt(body);
            String aspectRatio = LocalJson.getString(body, "aspectRatio", LocalJson.getString(body, "aspect_ratio", "9:16"));
            int durationSec = ScriptStudioService.normalizeSceneDuration(
                    getInt(body, "durationSec", getInt(body, "duration", 10)));
            String startFrame = LocalJson.getString(body, "startFrame", "").trim();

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

            java.util.List<String> mergedImages = new java.util.ArrayList<>();
            if (!startFrame.isEmpty()) {
                mergedImages.add(startFrame);
            }
            for (String img : refImages) {
                if (mergedImages.size() >= 4) break;
                if (!mergedImages.contains(img)) mergedImages.add(img);
            }

            Map<String, Object> vidReq = new LinkedHashMap<>();
            vidReq.put("model", "muse-video");
            vidReq.put("prompt", prompt);
            vidReq.put("duration", durationSec);
            vidReq.put("aspect_ratio", aspectRatio);
            if (!mergedImages.isEmpty()) {
                vidReq.put("images", mergedImages);
            }
            boolean autoDeleteChat = body.containsKey("auto_delete_chat")
                    ? !Boolean.FALSE.equals(body.get("auto_delete_chat"))
                    : (googleAccounts == null || googleAccounts.isAutoDeleteVideoChat());
            vidReq.put("auto_delete_chat", autoDeleteChat);

            if (isGoogleProv) {
                vidReq.put("video_provider", videoProvider);
                if (body.containsKey("google_model")) vidReq.put("google_model", body.get("google_model"));
                if (body.containsKey("google_mode")) vidReq.put("google_mode", body.get("google_mode"));
                if (body.containsKey("google_account_id")) vidReq.put("google_account_id", body.get("google_account_id"));
                if (body.containsKey("google_cdp_port")) vidReq.put("google_cdp_port", body.get("google_cdp_port"));
                if (!startFrame.isEmpty()) vidReq.put("has_start_frame", true);
                boolean allowFb = Boolean.TRUE.equals(body.get("fallback_to_muse"));
                Map<String, Object> museBackup = new LinkedHashMap<>(vidReq);
                GoogleVideoTaskService.MuseFallbackBlocking fb = allowFb
                        ? (reason -> runMuseVideoFallbackBlocking(museBackup, prxId))
                        : null;
                sendJson(exchange, 200, googleVideoTasks.createTask(vidReq, fb));
                return;
            }

            Map<String, String> pick = assignProxyForCapability("video", accId, prxId, java.util.Set.of());
            if ("true".equals(pick.get("shieldBlocked"))) {
                sendShieldBlocked(exchange, pick.getOrDefault("shieldError",
                        "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn tạo video bằng Cookie để chống rò IP gốc VN."));
                return;
            }
            String assignedInfo = pick.getOrDefault("info", "");
            String shieldSummary = pick.getOrDefault("shieldSummary", "");
            if (!accId.isEmpty()) {
                vidReq.put("account_id", accId);
            }

            HttpRequest.Builder reqB = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/generations"))
                    .timeout(Duration.ofSeconds(210))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(vidReq)));
            String apiKey = resolveApiKey();
            if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

            HttpResponse<byte[]> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofByteArray());
            addCorsHeaders(exchange.getResponseHeaders());
            if (!assignedInfo.isEmpty()) exchange.getResponseHeaders().set("X-Auto-Proxy", assignedInfo);
            if (!shieldSummary.isEmpty()) exchange.getResponseHeaders().set("X-Proxy-Shield", shieldSummary);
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
            double trimJoin = 0.0;
            if (body.get("trimJoinSec") instanceof Number n) {
                trimJoin = n.doubleValue();
            } else if (Boolean.TRUE.equals(body.get("seamless"))) {
                trimJoin = 0.08;
            }
            boolean burnSub = Boolean.TRUE.equals(body.get("burnSubtitles"));
            String srt = LocalJson.getString(body, "srt", "");
            if (burnSub && srt.isBlank() && body.get("episode") instanceof Map<?, ?> epMap) {
                srt = scriptStudio.generateSrt((Map<String, Object>) epMap);
            }
            sendJson(exchange, 200, scriptStudio.mergeScenesFfmpeg(urls, title, trimJoin, srt, burnSub));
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
            Map<String, String> pick = assignProxyForCapability("video", accId, prxId, java.util.Set.of());
            if ("true".equals(pick.get("shieldBlocked"))) {
                sendShieldBlocked(exchange, pick.getOrDefault("shieldError",
                        "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn tạo video bằng Cookie để chống rò IP gốc VN."));
                return;
            }
            String assignedInfo = pick.getOrDefault("info", "");
            String shieldSummary = pick.getOrDefault("shieldSummary", "");

            String prompt = skillKnowledge.buildVideoPrompt(skills, topic, extraNotes);
            Map<String, Object> vidReq = new LinkedHashMap<>();
            vidReq.put("model", "muse-video");
            vidReq.put("prompt", prompt);
            vidReq.put("duration", duration);
            vidReq.put("aspect_ratio", aspectRatio);

            HttpRequest.Builder reqB = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/generations"))
                    .timeout(Duration.ofSeconds(210))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(vidReq)));
            String apiKey = resolveApiKey();
            if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

            HttpResponse<byte[]> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofByteArray());
            addCorsHeaders(exchange.getResponseHeaders());
            if (!assignedInfo.isEmpty()) exchange.getResponseHeaders().set("X-Auto-Proxy", assignedInfo);
            if (!shieldSummary.isEmpty()) exchange.getResponseHeaders().set("X-Proxy-Shield", shieldSummary);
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
                .timeout(Duration.ofSeconds(210));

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
        if ("/api/comic/parse-story-file".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = raw.length > 0
                    ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                    : Map.of();
            sendJson(exchange, 200, comicStudio.parseStoryUpload(body));
            return;
        }
        if ("/api/comic/script-job".equals(path) && "POST".equals(method)) {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<String, Object> body = raw.length > 0
                    ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                    : Map.of();
            sendJson(exchange, 200, comicStudio.startScriptJob(body));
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
                    case "script-resume" -> {
                        sendJson(exchange, 200, comicStudio.resumeScriptJob(projectId, body));
                        return;
                    }
                    case "bible" -> {
                        sendJson(exchange, 200, comicStudio.updateStoryBible(projectId, body));
                        return;
                    }
                    case "script-redo-chunk" -> {
                        sendJson(exchange, 200, comicStudio.redoScriptChunk(projectId, body));
                        return;
                    }
                    case "script-rewrite-page" -> {
                        sendJson(exchange, 200, comicStudio.rewriteScriptPage(projectId, body));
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
                    case "anim/extract-frame" -> {
                        sendJson(exchange, 200, comicStudio.extractSceneLastFrame(
                                projectId, LocalJson.getString(body, "sceneId", "")));
                        return;
                    }
                    case "anim/refine-dna" -> {
                        assignProxyForCapability("chat",
                                LocalJson.getString(body, "account_id", "").trim(),
                                LocalJson.getString(body, "proxy_id", "").trim(),
                                java.util.Set.of());
                        sendJson(exchange, 200, comicStudio.refineAnimContinuityDna(projectId, body));
                        return;
                    }
                    case "anim/preview-prompt" -> {
                        sendJson(exchange, 200, comicStudio.previewAnimationScenePrompt(projectId, body));
                        return;
                    }
                    case "anim/upload-bgm" -> {
                        sendJson(exchange, 200, comicStudio.uploadAnimationBgm(projectId, body));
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

    @SuppressWarnings("unchecked")
    private void handleGoogleAccounts(HttpExchange exchange, String method, String path) throws Exception {
        if ("/api/google/accounts".equals(path) && "GET".equals(method)) {
            sendJson(exchange, 200, googleAccounts.listStateForUi());
            return;
        }
        if ("/api/google/accounts/flow".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            GoogleFlowAccountService.FlowProfile created = googleAccounts.addFlowProfile(body);
            sendJson(exchange, 200, Map.of("ok", true, "profile", googleAccounts.flowProfileToUiMap(created)));
            return;
        }
        if ("/api/google/accounts/veo".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            GoogleFlowAccountService.GeminiKey created = googleAccounts.addGeminiKey(body);
            sendJson(exchange, 200, Map.of("ok", true, "key", googleAccounts.geminiKeyToUiMap(created)));
            return;
        }
        String prefix = "/api/google/accounts/";
        if (path.startsWith(prefix)) {
            String rest = path.substring(prefix.length());
            String[] parts = rest.split("/");
            if (parts.length >= 2) {
                String kind = parts[0];
                String id = parts[1];
                if (parts.length == 2 && "PATCH".equals(method)) {
                    Map<String, Object> body = readJsonBody(exchange);
                    Map<String, Object> updated = googleAccounts.updateAccount(kind, id, body);
                    sendJson(exchange, 200, Map.of("ok", true, "account", updated));
                    return;
                }
                if (parts.length == 2 && "DELETE".equals(method)) {
                    boolean removed = googleAccounts.deleteAccount(kind, id);
                    sendJson(exchange, removed ? 200 : 404, Map.of("ok", removed));
                    return;
                }
                if (parts.length == 3 && "POST".equals(method)) {
                    String action = parts[2];
                    if ("flow".equalsIgnoreCase(kind) && "launch".equalsIgnoreCase(action)) {
                        GoogleFlowAccountService.FlowProfile p = googleAccounts.getFlowProfile(id);
                        if (p == null) {
                            sendError(exchange, 404, "Không tìm thấy Google Flow profile: " + id);
                            return;
                        }
                        sendJson(exchange, 200, googleFlowCdp.launchProfile(p));
                        return;
                    }
                    if ("flow".equalsIgnoreCase(kind) && "test".equalsIgnoreCase(action)) {
                        GoogleFlowAccountService.FlowProfile p = googleAccounts.getFlowProfile(id);
                        if (p == null) {
                            sendError(exchange, 404, "Không tìm thấy Google Flow profile: " + id);
                            return;
                        }
                        sendJson(exchange, 200, googleFlowCdp.checkProfileSession(p));
                        return;
                    }
                    if ("veo".equalsIgnoreCase(kind) && "test".equalsIgnoreCase(action)) {
                        GoogleFlowAccountService.GeminiKey k = googleAccounts.getGeminiKey(id);
                        if (k == null) {
                            sendError(exchange, 404, "Không tìm thấy Gemini Veo API Key: " + id);
                            return;
                        }
                        Map<String, Object> check = googleVeoClient.testApiKey(k.apiKey);
                        boolean ok = Boolean.TRUE.equals(check.get("ok"));
                        String st = LocalJson.getString(check, "status", ok ? "ready" : "error");
                        String msg = LocalJson.getString(check, "message", "");
                        googleAccounts.updateRuntimeStatus("veo", k.id, st, ok ? "" : msg);
                        sendJson(exchange, 200, check);
                        return;
                    }
                }
            }
        }
        sendError(exchange, 404, "Endpoint Google Flow/Veo không tồn tại: " + path);
    }

    private void handleGoogleMedia(HttpExchange exchange, String filename) throws IOException {
        java.nio.file.Path file = googleVideoTasks.resolveMediaFile(filename);
        if (file == null) {
            sendError(exchange, 404, "Không tìm thấy tệp video Google Media.");
            return;
        }
        long totalLen = java.nio.file.Files.size(file);
        Headers h = exchange.getResponseHeaders();
        addCorsHeaders(h);
        h.set("Content-Type", "video/mp4");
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

    private GoogleVideoTaskService.VideoGenResult runMuseVideoFallbackBlocking(
            Map<String, Object> rawBody, String preferredProxyId) throws Exception {
        long t0 = System.currentTimeMillis();
        Map<String, Object> body = new LinkedHashMap<>(rawBody);
        body.remove("video_provider");
        body.remove("google_model");
        body.remove("google_mode");
        body.remove("google_account_id");
        body.remove("fallback_to_muse");
        body.remove("account_id");
        body.remove("proxy_id");
        body.put("model", "muse-video");
        if (!body.containsKey("auto_delete_chat") && googleAccounts != null) {
            body.put("auto_delete_chat", googleAccounts.isAutoDeleteVideoChat());
        }
        cgVideoStudio.prepareChainedVideoPayload(body);

        Map<String, String> pick = assignProxyForCapability("video", "", preferredProxyId != null ? preferredProxyId : "", java.util.Set.of());
        if ("true".equals(pick.get("shieldBlocked"))) {
            return new GoogleVideoTaskService.VideoGenResult(false, "", "", null, "muse", "muse-video", "fallback",
                    "", "Muse AI (Fallback)", System.currentTimeMillis() - t0,
                    pick.getOrDefault("shieldError", "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn fallback Muse Video do không có proxy sạch."), false);
        }

        String apiKey = resolveApiKey();
        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos"))
                .timeout(Duration.ofSeconds(180))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
        if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

        HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            return new GoogleVideoTaskService.VideoGenResult(false, "", "", null, "muse", "muse-video", "fallback",
                    "", "Muse AI (Fallback)", System.currentTimeMillis() - t0,
                    "Muse AI HTTP " + resp.statusCode() + ": " + resp.body(), false);
        }
        Map<String, Object> created = LocalJson.parseObject(resp.body());
        String museTaskId = LocalJson.getString(created, "id", LocalJson.getString(created, "task_id", ""));
        String url = LocalJson.getString(created, "url", "");
        Boolean fbChatDeleted = null;
        String fbChatDeleteNote = "";
        if (url.isEmpty() && !museTaskId.isEmpty()) {
            for (int poll = 0; poll < 160; poll++) {
                Thread.sleep(2500);
                HttpRequest.Builder gb = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/" + museTaskId))
                        .timeout(Duration.ofSeconds(30))
                        .GET();
                if (!apiKey.isEmpty()) gb.header("Authorization", "Bearer " + apiKey);
                HttpResponse<String> gResp = httpClient.send(gb.build(), HttpResponse.BodyHandlers.ofString());
                if (gResp.statusCode() >= 200 && gResp.statusCode() < 300) {
                    Map<String, Object> st = LocalJson.parseObject(gResp.body());
                    String s = LocalJson.getString(st, "status", "");
                    if (st.get("chat_deleted") instanceof Boolean b) fbChatDeleted = b;
                    String dn = LocalJson.getString(st, "chat_delete_note", "");
                    if (!dn.isEmpty()) fbChatDeleteNote = dn;
                    if ("completed".equals(s) || "succeeded".equals(s)) {
                        url = LocalJson.getString(st, "url", "");
                        break;
                    }
                    if ("failed".equals(s) || "error".equals(s)) {
                        return new GoogleVideoTaskService.VideoGenResult(false, "", "", null, "muse", "muse-video", "fallback",
                                "", "Muse AI (Fallback)", System.currentTimeMillis() - t0,
                                LocalJson.getString(st, "error", "Muse AI fallback thất bại."), false,
                                fbChatDeleted, fbChatDeleteNote);
                    }
                }
            }
        }
        if (url.isEmpty()) {
            return new GoogleVideoTaskService.VideoGenResult(false, "", "", null, "muse", "muse-video", "fallback",
                    "", "Muse AI (Fallback)", System.currentTimeMillis() - t0,
                    "Muse AI fallback không trả về URL video.", false,
                    fbChatDeleted, fbChatDeleteNote);
        }
        return new GoogleVideoTaskService.VideoGenResult(true, url, "", null, "muse", "muse-video", "fallback",
                "", "Muse AI (Fallback)", System.currentTimeMillis() - t0, "", false,
                fbChatDeleted, fbChatDeleteNote);
    }

    private void handleVideoChatCleanupSetting(HttpExchange exchange, String method) throws IOException {
        if ("GET".equals(method)) {
            boolean enabled = googleAccounts != null ? googleAccounts.isAutoDeleteVideoChat() : true;
            sendJson(exchange, 200, Map.of(
                    "ok", true,
                    "enabled", enabled,
                    "auto_delete_video_chat", enabled
            ));
            return;
        }
        if ("POST".equals(method) || "PATCH".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            Object rawVal = body.containsKey("enabled")
                    ? body.get("enabled")
                    : body.get("auto_delete_video_chat");
            boolean enabled = !Boolean.FALSE.equals(rawVal);
            if (googleAccounts != null) {
                googleAccounts.setAutoDeleteVideoChat(enabled);
            }
            boolean museSynced = false;
            try {
                Map<String, Object> patch = Map.of("auto_delete_video_chat", Map.of("enabled", enabled));
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/admin/settings"))
                        .timeout(Duration.ofSeconds(8))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(patch)))
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                museSynced = resp.statusCode() >= 200 && resp.statusCode() < 300;
            } catch (Exception ignored) {
            }
            sendJson(exchange, 200, Map.of(
                    "ok", true,
                    "enabled", enabled,
                    "auto_delete_video_chat", enabled,
                    "muse_synced", museSynced
            ));
            return;
        }
        sendError(exchange, 405, "Method not allowed");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> enrichProxiesPayload(Map<String, Object> root) {
        if (root == null) return Map.of("proxies", java.util.List.of());
        Map<String, Object> out = new LinkedHashMap<>(root);
        if (!(root.get("proxies") instanceof java.util.List<?> list)) {
            return out;
        }
        Map<String, String> rawUrls = fetchRawProxyUrlMap();
        java.util.List<Map<String, Object>> enriched = new java.util.ArrayList<>(list.size());
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Map<String, Object> pm = (Map<String, Object>) m;
            String pid = LocalJson.getString(pm, "id", "");
            String rawUrl = rawUrls.getOrDefault(pid, LocalJson.getString(pm, "proxy_url", ""));
            enriched.add(proxyShield.enrichProxyMap(pm, rawUrl));
        }
        out.put("proxies", enriched);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> fetchRawProxyUrlMap() {
        Map<String, String> map = new LinkedHashMap<>(runtimeService.getCachedRawProxyUrlMap());
        try {
            Map<String, Object> exp = fetchAdminJson("/admin/proxies/export");
            if (exp.get("proxies") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    Map<String, Object> pm = (Map<String, Object>) m;
                    String id = LocalJson.getString(pm, "id", "");
                    String raw = LocalJson.getString(pm, "proxy_url", "").trim();
                    if (!id.isEmpty() && !raw.isEmpty()) {
                        map.put(id, raw);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private String resolveRawProxyUrlById(String proxyId) {
        if (proxyId == null || proxyId.isBlank()) return "";
        String id = proxyId.trim();
        try {
            Map<String, Object> rawObj = fetchAdminJson("/admin/proxies/" + id + "/raw");
            String url = LocalJson.getString(rawObj, "proxy_url", "").trim();
            if (!url.isEmpty()) return url;
        } catch (Exception ignored) {
        }
        return runtimeService.getCachedRawProxyUrlMap().getOrDefault(id, "");
    }

    private static String parseQueryParam(String query, String name) {
        if (query == null || query.isBlank() || name == null) return "";
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && name.equals(part.substring(0, eq))) {
                return java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private void handleProxyShield(HttpExchange exchange, String method, String path, String query) throws Exception {
        if ("/api/proxy-shield/echo".equals(path)) {
            Map<String, String> headers = new LinkedHashMap<>();
            for (Map.Entry<String, java.util.List<String>> e : exchange.getRequestHeaders().entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                    headers.put(e.getKey(), String.join(", ", e.getValue()));
                }
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ok", true);
            resp.put("method", method);
            resp.put("remoteAddress", exchange.getRemoteAddress() != null ? exchange.getRemoteAddress().toString() : "");
            resp.put("headers", headers);
            sendJson(exchange, 200, resp);
            return;
        }

        if ("/api/proxy-shield/status".equals(path) && "GET".equals(method)) {
            Map<String, Object> snap = new LinkedHashMap<>(proxyShield.getStatusSnapshot());
            snap.put("sessions", browserLauncher.listProtectedSessions());
            snap.put("cookieVideoShield", computeCookieVideoShieldStatus());
            sendJson(exchange, 200, snap);
            return;
        }

        if ("/api/proxy-shield/settings".equals(path) && ("PUT".equals(method) || "POST".equals(method))) {
            Map<String, Object> body = readJsonBody(exchange);
            ProxyShieldService.Settings updated = proxyShield.updateSettings(body);
            browserLauncher.propagateSettingsToActiveSessions(updated);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("settings", updated.toMap());
            out.put("sessions", browserLauncher.listProtectedSessions());
            out.put("message", "Đã lưu cấu hình Proxy Shield & đồng bộ tới các trình duyệt đang mở.");
            sendJson(exchange, 200, out);
            return;
        }

        if ("/api/proxy-shield/scan".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String proxyId = LocalJson.getString(body, "proxyId", "").trim();
            String proxyUrl = LocalJson.getString(body, "proxyUrl", "").trim();
            boolean force = !Boolean.FALSE.equals(body.get("force"));
            if (proxyUrl.isEmpty() && !proxyId.isEmpty()) {
                proxyUrl = resolveRawProxyUrlById(proxyId);
            }
            if (proxyUrl.isEmpty()) {
                sendError(exchange, 400, "Thiếu proxyId hoặc proxyUrl để quét sâu.");
                return;
            }
            ProxyShieldService.ScanRecord rec = proxyShield.scanProxy(proxyUrl, force);
            ProxyGatekeeper.GatekeeperResult gate = proxyShield.evaluateRecord(rec);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", rec.ok());
            out.put("proxyId", proxyId);
            out.put("scan", rec.toMap(gate));
            out.put("gatekeeper", gate.toMap());
            out.put("geo", rec.geo() != null ? rec.geo().toMap() : null);
            out.put("error", rec.error());
            runtimeService.broadcast("proxies_changed", Map.of("action", "shield_scan", "proxyId", proxyId));
            sendJson(exchange, 200, out);
            return;
        }

        if ("/api/proxy-shield/scan-all".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            boolean force = Boolean.TRUE.equals(body.get("force"));
            java.util.List<String> urls = new java.util.ArrayList<>(fetchRawProxyUrlMap().values());
            sendJson(exchange, 200, proxyShield.startBatchScan(urls, force));
            return;
        }

        if ("/api/proxy-shield/sessions".equals(path) && "GET".equals(method)) {
            String profile = parseQueryParam(query, "profile");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("settings", proxyShield.getSettings().toMap());
            out.put("sessions", browserLauncher.listProtectedSessions());
            out.put("session", browserLauncher.getProtectedSessionStatus(profile));
            sendJson(exchange, 200, out);
            return;
        }

        if ("/api/proxy-shield/sessions/check-tab".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profile = LocalJson.getString(body, "profile", "").trim();
            sendJson(exchange, 200, browserLauncher.openLeakCheckTab(profile, config.getPort()));
            return;
        }

        if ("/api/proxy-shield/sessions/refresh-geo".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profile = LocalJson.getString(body, "profile", "").trim();
            Map<String, Object> res = browserLauncher.refreshSessionGeo(profile);
            runtimeService.broadcast("proxy_shield_changed", Map.of("action", "refresh_geo", "profile", profile));
            sendJson(exchange, 200, res);
            return;
        }

        if ("/api/proxy-shield/sessions/deactivate".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profile = LocalJson.getString(body, "profile", "").trim();
            boolean reloadTabs = !Boolean.FALSE.equals(body.get("reloadTabs"));
            Map<String, Object> res = browserLauncher.deactivateProtection(profile, reloadTabs);
            runtimeService.broadcast("proxy_shield_changed", Map.of("action", "deactivate", "profile", profile));
            sendJson(exchange, 200, res);
            return;
        }

        sendError(exchange, 404, "Không tìm thấy endpoint proxy-shield: " + path);
    }

    @SuppressWarnings("unchecked")
    private void handleRuntimeBrowserFailover(String profileKey, String errorReason) {
        if (profileKey == null || profileKey.isBlank()) return;
        ProxyShieldService.Settings cfg = proxyShield.getSettings();
        if (!cfg.autoFailover) return;

        long now = System.currentTimeMillis();
        Long lastTs = failoverCooldownByProfile.get(profileKey);
        if (lastTs != null && (now - lastTs) < 8_000L) {
            return;
        }
        failoverCooldownByProfile.put(profileKey, now);

        try {
            String currentRaw = ProxyShieldService.normalizeProxyKey(browserLauncher.getRawProxyForSession(profileKey));
            Map<String, String> rawById = fetchRawProxyUrlMap();
            Map<String, Object> proxiesRoot = fetchAdminJson("/admin/proxies");
            java.util.List<Map<String, Object>> candidates = new java.util.ArrayList<>();
            if (proxiesRoot.get("proxies") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    Map<String, Object> p = (Map<String, Object>) m;
                    if (!isProxyEnabled(p)) continue;
                    if (!"alive".equals(LocalJson.getString(p, "status", ""))) continue;
                    String pid = LocalJson.getString(p, "id", "");
                    String rawUrl = ProxyShieldService.normalizeProxyKey(rawById.getOrDefault(pid, ""));
                    if (rawUrl.isEmpty() || rawUrl.equals(currentRaw)) continue;
                    Map<String, Object> item = new LinkedHashMap<>(p);
                    item.put("_rawUrl", rawUrl);
                    ProxyShieldService.ScanRecord cached = proxyShield.getCachedScan(rawUrl);
                    ProxyGatekeeper.GatekeeperResult gate = cached != null
                            ? proxyShield.evaluateRecord(cached)
                            : ProxyGatekeeper.evaluateBasicMetadata(true,
                            LocalJson.getString(p, "country", ""), getInt(p, "latency_ms", 0), "",
                            cfg.gatekeeperMode, cfg.allowedCountries, cfg.maxLatencyMs);
                    item.put("_passed", gate.passed());
                    item.put("_score", gate.qualityScore());
                    candidates.add(item);
                }
            }
            candidates.sort((a, b) -> {
                boolean pa = Boolean.TRUE.equals(a.get("_passed"));
                boolean pb = Boolean.TRUE.equals(b.get("_passed"));
                if (pa != pb) return pa ? -1 : 1;
                int sa = getInt(a, "_score", 0);
                int sb = getInt(b, "_score", 0);
                if (sa != sb) return Integer.compare(sb, sa);
                return Integer.compare(getInt(a, "latency_ms", Integer.MAX_VALUE), getInt(b, "latency_ms", Integer.MAX_VALUE));
            });

            int checked = 0;
            for (Map<String, Object> cand : candidates) {
                if (checked >= 4) break;
                checked++;
                String candUrl = LocalJson.getString(cand, "_rawUrl", "");
                ProxyShieldService.ScanRecord rec = proxyShield.scanProxy(candUrl, false);
                ProxyGatekeeper.GatekeeperResult gate = proxyShield.evaluateRecord(rec);
                if (rec.ok() && (gate.passed() || ProxyGatekeeper.MODE_OFF.equals(cfg.gatekeeperMode))) {
                    browserLauncher.applyHotFailover(profileKey, candUrl, rec, errorReason);
                    runtimeService.broadcast("proxy_shield_changed", Map.of(
                            "action", "auto_failover",
                            "profile", profileKey,
                            "proxy", ProxyShieldService.maskProxyUrl(candUrl)
                    ));
                    return;
                }
            }
            // No clean backup proxy available -> keep Fail-Closed 502 and notify UI
            runtimeService.broadcast("proxy_shield_changed", Map.of(
                    "action", "failover_exhausted",
                    "profile", profileKey,
                    "error", errorReason != null ? errorReason : "Upstream proxy failed"
            ));
        } catch (Exception ignored) {
        }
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

    private static Map<String, Object> readJsonBody(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (raw.length == 0) return new LinkedHashMap<>();
        return new LinkedHashMap<>(LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8)));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> computeCookieVideoShieldStatus() {
        ProxyShieldService.Settings cfg = proxyShield.getSettings();
        boolean enforceGatekeeper = !ProxyGatekeeper.MODE_OFF.equals(cfg.gatekeeperMode);
        int totalAliveProxies = 0;
        int cleanAliveProxies = 0;
        int deepScannedAlive = 0;
        int videoAccountsTotal = 0;
        int videoAccountsProtected = 0;
        int videoAccountsAutoSwapReady = 0;
        int videoAccountsUnprotected = 0;

        Map<String, String> rawProxyUrls = fetchRawProxyUrlMap();
        Map<String, Boolean> proxyCleanById = new LinkedHashMap<>();
        try {
            Map<String, Object> proxiesRoot = fetchAdminJson("/admin/proxies");
            if (proxiesRoot.isEmpty()) proxiesRoot = runtimeService.getCachedProxiesResponse();
            if (proxiesRoot.get("proxies") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> raw)) continue;
                    Map<String, Object> p = (Map<String, Object>) raw;
                    if (!isProxyEnabled(p)) continue;
                    String pid = LocalJson.getString(p, "id", "");
                    String status = LocalJson.getString(p, "status", "");
                    String scheme = LocalJson.getString(p, "scheme", "").toLowerCase();
                    if (pid.isEmpty() || !"alive".equals(status) || !isSupportedProxyScheme(scheme)) continue;
                    totalAliveProxies++;
                    String rawUrl = rawProxyUrls.getOrDefault(pid, "");
                    if (!rawUrl.isEmpty() && proxyShield.getCachedScan(rawUrl) != null) {
                        deepScannedAlive++;
                    }
                    ProxyGatekeeper.GatekeeperResult gate = proxyShield.evaluateForAutoAssign(
                            rawUrl, LocalJson.getString(p, "country", ""), getInt(p, "latency_ms", 0));
                    boolean clean = !enforceGatekeeper || gate.passed();
                    proxyCleanById.put(pid, clean);
                    if (clean) cleanAliveProxies++;
                }
            }
        } catch (Exception ignored) {
        }

        try {
            Map<String, Object> accountsRoot = fetchAdminJson("/admin/accounts");
            if (accountsRoot.isEmpty()) accountsRoot = runtimeService.getCachedAccountsResponse();
            if (accountsRoot.get("accounts") instanceof java.util.List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> raw)) continue;
                    Map<String, Object> acc = (Map<String, Object>) raw;
                    if (!Boolean.TRUE.equals(acc.get("enabled"))) continue;
                    String st = LocalJson.getString(acc, "status", "");
                    if ("expired".equals(st) || "resetting".equals(st)) continue;
                    if (!supportsCapability(acc, "video")) continue;
                    videoAccountsTotal++;
                    String pid = LocalJson.getString(acc, "proxy_id", "").trim();
                    if (!pid.isEmpty() && Boolean.TRUE.equals(proxyCleanById.get(pid))) {
                        videoAccountsProtected++;
                    } else if (cleanAliveProxies > 0) {
                        videoAccountsAutoSwapReady++;
                    } else {
                        videoAccountsUnprotected++;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        boolean readyForVideo = cleanAliveProxies > 0 || !cfg.killSwitch;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", true);
        out.put("layers", readyForVideo ? "6/6" : "0/6");
        out.put("readyForVideo", readyForVideo);
        out.put("killSwitch", cfg.killSwitch);
        out.put("gatekeeperMode", cfg.gatekeeperMode);
        out.put("allowedCountries", cfg.allowedCountries);
        out.put("remoteDns", true);
        out.put("alignedHeaders", cfg.spoofLanguage);
        out.put("webrtcZeroUdp", true);
        out.put("totalAliveProxies", totalAliveProxies);
        out.put("cleanAliveProxies", cleanAliveProxies);
        out.put("deepScannedAlive", deepScannedAlive);
        out.put("videoAccountsTotal", videoAccountsTotal);
        out.put("videoAccountsProtected", videoAccountsProtected);
        out.put("videoAccountsAutoSwapReady", videoAccountsAutoSwapReady);
        out.put("videoAccountsUnprotected", videoAccountsUnprotected);
        return out;
    }

    public static void sendShieldBlocked(HttpExchange exchange, String message) throws IOException {
        String msg = (message != null && !message.isBlank())
                ? message
                : "[Bảo vệ 6 lớp / Kill-Switch] Đã chặn tạo video bằng Cookie để chống rò IP gốc VN.";
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("ok", false);
        err.put("shieldBlocked", true);
        err.put("error", msg);
        err.put("detail", Map.of("error", Map.of("message", msg, "type", "proxy_shield_blocked")));
        sendJson(exchange, 409, err);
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
        headers.set("Access-Control-Expose-Headers", "X-Auto-Proxy, X-Proxy-Shield");
    }
}
