package com.museportal;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Quan ly luu tru Runtime cuc bo (data/state/*.json), dong bo 2 chieu voi loi Python SQLite
 * va phat su kien SSE /api/runtime/events cho toan bo chuc nang web theo thoi gian thuc.
 */
public final class AccountProxyRuntimeService {
    private final PortalConfig config;
    private final HttpClient httpClient;
    private final Path accountsFile;
    private final Path proxiesFile;

    private final Object dataLock = new Object();
    private final CopyOnWriteArrayList<OutputStream> sseClients = new CopyOnWriteArrayList<>();
    private final ExecutorService syncExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "runtime-sync-worker");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "runtime-sync-scheduler");
        t.setDaemon(true);
        return t;
    });

    private volatile String lastAccountsFingerprint = "";
    private volatile String lastProxiesFingerprint = "";
    private volatile boolean pythonWasHealthy = false;

    public AccountProxyRuntimeService(PortalConfig config, HttpClient httpClient) {
        this.config = config;
        this.httpClient = httpClient;
        Path stateDir = Paths.get("data", "state").toAbsolutePath();
        this.accountsFile = stateDir.resolve("accounts_runtime.json");
        this.proxiesFile = stateDir.resolve("proxies_runtime.json");
        try {
            Files.createDirectories(stateDir);
        } catch (IOException ignored) {
        }
        startBackgroundSync();
    }

    // ==================== GLOBAL RUNTIME SSE ====================

    public void handleSseConnect(HttpExchange exchange) throws IOException {
        Headers h = exchange.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-cache");
        h.set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        sseClients.add(out);
        sendSseEventTo(out, "init", Map.of(
                "ts", System.currentTimeMillis(),
                "accountsCount", loadLocalList(accountsFile, "accounts").size(),
                "proxiesCount", loadLocalList(proxiesFile, "proxies").size()));
    }

    public void broadcast(String eventName, Map<String, Object> payload) {
        Map<String, Object> safePayload = payload != null ? payload : Map.of("ts", System.currentTimeMillis());
        for (OutputStream client : sseClients) {
            if (!sendSseEventTo(client, eventName, safePayload)) {
                sseClients.remove(client);
                try {
                    client.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean sendSseEventTo(OutputStream out, String eventName, Map<String, Object> payload) {
        try {
            String msg = "event: " + eventName + "\ndata: " + LocalJson.stringify(payload) + "\n\n";
            out.write(msg.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ==================== BACKGROUND BIDIRECTIONAL SYNC ====================

    private void startBackgroundSync() {
        scheduler.scheduleAtFixedRate(() -> {
            try {
                // Heartbeat giu ket noi SSE on dinh
                for (OutputStream client : sseClients) {
                    try {
                        client.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                        client.flush();
                    } catch (IOException e) {
                        sseClients.remove(client);
                        try {
                            client.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
                boolean healthy = isPythonHealthyQuick();
                if (healthy) {
                    if (!pythonWasHealthy) {
                        pythonWasHealthy = true;
                        broadcast("system_changed", Map.of("healthy", true));
                    }
                    syncBidirectionalInternal(false);
                } else if (pythonWasHealthy) {
                    pythonWasHealthy = false;
                    broadcast("system_changed", Map.of("healthy", false));
                }
            } catch (Exception ignored) {
            }
        }, 4, 12, TimeUnit.SECONDS);
    }

    public void triggerSyncSoon(boolean broadcastChanges) {
        syncExec.submit(() -> {
            try {
                if (isPythonHealthyQuick()) {
                    syncBidirectionalInternal(broadcastChanges);
                }
            } catch (Exception ignored) {
            }
        });
    }

    public void syncNowBlocking(boolean broadcastChanges) {
        try {
            if (isPythonHealthyQuick()) {
                syncBidirectionalInternal(broadcastChanges);
            }
        } catch (Exception ignored) {
        }
    }

    private boolean isPythonHealthyQuick() {
        if (httpClient == null) return false;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/healthz"))
                    .timeout(Duration.ofMillis(1200))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private synchronized void syncBidirectionalInternal(boolean forceBroadcast) {
        // 1. Khoi phuc Proxy & Tai khoan tu JSON cuc bo neu Python DB thieu hoac co ban ghi pending_sync
        rehydrateLocalToPythonIfNeeded();

        // 2. Dong bo snapshot moi nhat tu Python SQLite ve file JSON tren may
        try {
            Map<String, Object> prxExport = fetchPythonJson("/admin/proxies/export");
            Map<String, Object> prxMasked = fetchPythonJson("/admin/proxies");
            if (prxExport.get("proxies") instanceof List<?> rawList) {
                Map<String, Map<String, Object>> maskedById = indexById(prxMasked.get("proxies"));
                List<Map<String, Object>> mergedProxies = new ArrayList<>();
                for (Object o : rawList) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    Map<String, Object> item = new LinkedHashMap<>((Map<String, Object>) m);
                    String pid = LocalJson.getString(item, "id", "");
                    Map<String, Object> masked = maskedById.get(pid);
                    if (masked != null) {
                        item.put("proxy_masked", LocalJson.getString(masked, "proxy_masked", maskProxyUrl(LocalJson.getString(item, "proxy_url", ""))));
                        item.put("account_count", masked.getOrDefault("account_count", 0));
                    } else {
                        item.put("proxy_masked", maskProxyUrl(LocalJson.getString(item, "proxy_url", "")));
                    }
                    mergedProxies.add(item);
                }
                String fp = buildProxiesFingerprint(mergedProxies);
                boolean changed = !fp.equals(lastProxiesFingerprint) || !Files.isRegularFile(proxiesFile);
                if (changed) {
                    saveLocalList(proxiesFile, "proxies", mergedProxies);
                    lastProxiesFingerprint = fp;
                    if (forceBroadcast || sseClients.size() > 0) {
                        broadcast("proxies_changed", Map.of("count", mergedProxies.size()));
                    }
                }
            }
        } catch (Exception ignored) {
        }

        try {
            Map<String, Object> accExport = fetchPythonJson("/admin/accounts/export");
            Map<String, Object> accList = fetchPythonJson("/admin/accounts");
            if (accList.get("accounts") instanceof List<?> rawList) {
                Map<String, Map<String, Object>> exportById = indexById(accExport.get("accounts"));
                List<Map<String, Object>> mergedAccounts = new ArrayList<>();
                for (Object o : rawList) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    Map<String, Object> item = new LinkedHashMap<>((Map<String, Object>) m);
                    String aid = LocalJson.getString(item, "id", "");
                    Map<String, Object> exp = exportById.get(aid);
                    if (exp != null) {
                        String ch = LocalJson.getString(exp, "cookie_header", "");
                        if (!ch.isEmpty()) item.put("cookie_header", ch);
                        if (exp.get("cookies") != null) item.put("cookies", exp.get("cookies"));
                        String pu = LocalJson.getString(exp, "proxy_url", "");
                        if (!pu.isEmpty()) item.put("proxy_url", pu);
                    }
                    mergedAccounts.add(item);
                }
                // Giu lai bat ky ban ghi pending_sync nao chua len duoc Python
                for (Map<String, Object> local : loadLocalList(accountsFile, "accounts")) {
                    if ("pending_sync".equals(LocalJson.getString(local, "status", ""))) {
                        mergedAccounts.add(0, local);
                    }
                }
                String fp = buildAccountsFingerprint(mergedAccounts);
                boolean changed = !fp.equals(lastAccountsFingerprint) || !Files.isRegularFile(accountsFile);
                if (changed) {
                    saveLocalList(accountsFile, "accounts", mergedAccounts);
                    lastAccountsFingerprint = fp;
                    if (forceBroadcast || sseClients.size() > 0) {
                        broadcast("accounts_changed", Map.of("count", mergedAccounts.size()));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private void rehydrateLocalToPythonIfNeeded() {
        try {
            List<Map<String, Object>> localProxies = loadLocalList(proxiesFile, "proxies");
            Map<String, Object> pyPrx = fetchPythonJson("/admin/proxies/export");
            List<Map<String, Object>> remoteProxies = toMapList(pyPrx.get("proxies"));

            Set<String> remoteProxyUrls = new LinkedHashSet<>();
            Set<String> remoteProxyIds = new LinkedHashSet<>();
            for (Map<String, Object> rp : remoteProxies) {
                String u = LocalJson.getString(rp, "proxy_url", "").trim();
                if (!u.isEmpty()) remoteProxyUrls.add(u);
                String rid = LocalJson.getString(rp, "id", "").trim();
                if (!rid.isEmpty()) remoteProxyIds.add(rid);
            }
            boolean proxyDbEmpty = remoteProxies.isEmpty();
            if (!localProxies.isEmpty()) {
                StringBuilder missingLines = new StringBuilder();
                for (Map<String, Object> lp : localProxies) {
                    String pid = LocalJson.getString(lp, "id", "").trim();
                    String st = LocalJson.getString(lp, "status", "").trim();
                    String u = LocalJson.getString(lp, "proxy_url", "").trim();
                    boolean shouldRestore = proxyDbEmpty || pid.startsWith("prx_local_") || "pending_sync".equals(st);
                    if (shouldRestore && !u.isEmpty() && !remoteProxyIds.contains(pid) && !remoteProxyUrls.contains(u)) {
                        missingLines.append(u).append('\n');
                    }
                }
                if (missingLines.length() > 0) {
                    postPythonJson("/admin/proxies/import", Map.of("proxies_text", missingLines.toString().trim()));
                    remoteProxies = toMapList(fetchPythonJson("/admin/proxies/export").get("proxies"));
                    for (Map<String, Object> lp : localProxies) {
                        if (Boolean.FALSE.equals(lp.get("enabled"))) {
                            String lu = LocalJson.getString(lp, "proxy_url", "").trim();
                            for (Map<String, Object> rp : remoteProxies) {
                                if (lu.equals(LocalJson.getString(rp, "proxy_url", "").trim())) {
                                    String rpid = LocalJson.getString(rp, "id", "").trim();
                                    if (!rpid.isEmpty()) patchPythonJson("/admin/proxies/" + rpid, Map.of("enabled", false));
                                }
                            }
                        }
                    }
                }
            }
            Map<String, String> urlToRemoteProxyId = new LinkedHashMap<>();
            for (Map<String, Object> rp : remoteProxies) {
                String u = LocalJson.getString(rp, "proxy_url", "").trim();
                String pid = LocalJson.getString(rp, "id", "").trim();
                if (!u.isEmpty() && !pid.isEmpty()) urlToRemoteProxyId.put(u, pid);
            }

            List<Map<String, Object>> localAccounts = loadLocalList(accountsFile, "accounts");
            if (localAccounts.isEmpty()) return;

            Map<String, Object> pyAcc = fetchPythonJson("/admin/accounts/export");
            List<Map<String, Object>> remoteAccounts = toMapList(pyAcc.get("accounts"));
            Set<String> remoteAccIds = new LinkedHashSet<>();
            Set<String> remoteAccCookies = new LinkedHashSet<>();
            for (Map<String, Object> ra : remoteAccounts) {
                remoteAccIds.add(LocalJson.getString(ra, "id", ""));
                String ch = LocalJson.getString(ra, "cookie_header", "").trim();
                if (!ch.isEmpty()) remoteAccCookies.add(ch);
            }

            boolean dbWasEmpty = remoteAccounts.isEmpty();
            boolean changed = false;
            List<Map<String, Object>> nextLocal = new ArrayList<>();
            for (Map<String, Object> la : localAccounts) {
                String id = LocalJson.getString(la, "id", "");
                String st = LocalJson.getString(la, "status", "");
                String ch = LocalJson.getString(la, "cookie_header", "").trim();
                boolean isPendingOffline = "pending_sync".equals(st) || id.startsWith("acc_local_");
                boolean isPendingPatch = Boolean.TRUE.equals(la.get("_pending_patch")) && remoteAccIds.contains(id);
                boolean needRestore = isPendingOffline || (dbWasEmpty && !remoteAccIds.contains(id) && !remoteAccCookies.contains(ch));

                if (isPendingPatch) {
                    Map<String, Object> patchPayload = new LinkedHashMap<>();
                    String lbl = LocalJson.getString(la, "label", "").trim();
                    if (!lbl.isEmpty()) patchPayload.put("label", lbl);
                    if (Boolean.TRUE.equals(la.get("_pending_cookie_patch")) && !ch.isEmpty()) {
                        patchPayload.put("cookies_raw", ch);
                    }
                    if (la.get("enabled") instanceof Boolean b) patchPayload.put("enabled", b);
                    if (la.get("supported_models") instanceof List<?> sm) patchPayload.put("supported_models", sm);
                    String pid = LocalJson.getString(la, "proxy_id", "").trim();
                    String pu = LocalJson.getString(la, "proxy_url", "").trim();
                    if (!pu.isEmpty() && urlToRemoteProxyId.containsKey(pu)) {
                        pid = urlToRemoteProxyId.get(pu);
                    }
                    patchPayload.put("proxy_id", pid.isEmpty() ? null : pid);
                    try {
                        Map<String, Object> patched = patchPythonJson("/admin/accounts/" + id, patchPayload);
                        if (patched.get("account") instanceof Map<?, ?> pm) {
                            Map<String, Object> synced = new LinkedHashMap<>((Map<String, Object>) pm);
                            if (!ch.isEmpty()) synced.put("cookie_header", ch);
                            if (!pu.isEmpty()) synced.put("proxy_url", pu);
                            nextLocal.add(synced);
                            changed = true;
                            continue;
                        }
                    } catch (Exception ignored) {
                    }
                }

                if (needRestore && !ch.isEmpty()) {
                    String pid = LocalJson.getString(la, "proxy_id", "").trim();
                    String pu = LocalJson.getString(la, "proxy_url", "").trim();
                    if (!pu.isEmpty() && urlToRemoteProxyId.containsKey(pu)) {
                        pid = urlToRemoteProxyId.get(pu);
                    }
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("label", LocalJson.getString(la, "label", "Tài khoản Muse"));
                    payload.put("cookies_raw", ch);
                    if (!pid.isEmpty()) payload.put("proxy_id", pid);
                    payload.put("enabled", !(la.get("enabled") instanceof Boolean b) || b);
                    if (la.get("supported_models") instanceof List<?> sm) payload.put("supported_models", sm);
                    if (la.get("auto_reset") instanceof Boolean ar) payload.put("auto_reset", ar);

                    try {
                        Map<String, Object> created = postPythonJson("/admin/accounts", payload);
                        if (created.get("account") instanceof Map<?, ?> cm) {
                            Map<String, Object> synced = new LinkedHashMap<>((Map<String, Object>) cm);
                            synced.put("cookie_header", ch);
                            if (!pu.isEmpty()) synced.put("proxy_url", pu);
                            nextLocal.add(synced);
                            changed = true;
                            continue;
                        }
                    } catch (Exception ignored) {
                    }
                }
                nextLocal.add(la);
            }
            if (changed) {
                saveLocalList(accountsFile, "accounts", nextLocal);
                broadcast("accounts_changed", Map.of("rehydrated", true));
            }
        } catch (Exception ignored) {
        }
    }

    // ==================== DIRECT RUNTIME MUTATIONS & OFFLINE FALLBACK ====================

    @SuppressWarnings("unchecked")
    public Map<String, Object> recordAccountCreated(Map<String, Object> createReq, Map<String, Object> pythonRespOrNull) {
        String rawCookies = LocalJson.getString(createReq, "cookies_raw", "").trim();
        String label = LocalJson.getString(createReq, "label", "Tài khoản Muse").trim();
        String proxyId = LocalJson.getString(createReq, "proxy_id", "").trim();
        boolean enabled = !(createReq.get("enabled") instanceof Boolean b) || b;
        List<String> models = new ArrayList<>();
        if (createReq.get("supported_models") instanceof List<?> ml) {
            for (Object o : ml) models.add(String.valueOf(o));
        } else {
            models.addAll(List.of("chat", "image", "speech"));
        }

        Map<String, Object> entry;
        if (pythonRespOrNull != null && pythonRespOrNull.get("account") instanceof Map<?, ?> m) {
            entry = new LinkedHashMap<>((Map<String, Object>) m);
        } else {
            entry = new LinkedHashMap<>();
            entry.put("id", "acc_local_" + UUID.randomUUID().toString().substring(0, 8));
            entry.put("label", label.isEmpty() ? "Tài khoản Muse" : label);
            entry.put("cookies_masked", maskCookieHeader(rawCookies));
            entry.put("cookie_count", countCookiePairs(rawCookies));
            entry.put("proxy_id", proxyId.isEmpty() ? null : proxyId);
            entry.put("proxy_masked", resolveLocalProxyMasked(proxyId));
            entry.put("enabled", enabled);
            entry.put("supported_models", models);
            entry.put("status", "pending_sync");
            entry.put("quota", Map.of());
            entry.put("last_error", "Đã lưu cục bộ — sẽ tự đồng bộ khi Lõi Python chạy");
            entry.put("created_at", System.currentTimeMillis() / 1000.0);
        }
        if (!rawCookies.isEmpty()) entry.put("cookie_header", rawCookies);
        String pu = resolveLocalProxyUrl(LocalJson.getString(entry, "proxy_id", proxyId));
        if (!pu.isEmpty()) entry.put("proxy_url", pu);
        entry.put("updated_at", System.currentTimeMillis() / 1000.0);

        upsertLocalById(accountsFile, "accounts", LocalJson.getString(entry, "id", ""), entry);
        lastAccountsFingerprint = buildAccountsFingerprint(loadLocalList(accountsFile, "accounts"));
        broadcast("accounts_changed", Map.of("action", "create", "accountId", LocalJson.getString(entry, "id", "")));
        return entry;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> recordAccountPatched(
            String accountId, Map<String, Object> patchBody, Map<String, Object> pythonRespOrNull) {
        if (pythonRespOrNull != null && pythonRespOrNull.get("account") instanceof Map<?, ?> m) {
            Map<String, Object> entry = new LinkedHashMap<>((Map<String, Object>) m);
            Map<String, Object> existing = findLocalById(accountsFile, "accounts", accountId);
            if (existing != null) {
                String ch = LocalJson.getString(existing, "cookie_header", "");
                if (!ch.isEmpty()) entry.putIfAbsent("cookie_header", ch);
            }
            if (patchBody != null && patchBody.get("cookies_raw") != null) {
                String nc = LocalJson.getString(patchBody, "cookies_raw", "").trim();
                if (!nc.isEmpty()) entry.put("cookie_header", nc);
            }
            String pu = resolveLocalProxyUrl(LocalJson.getString(entry, "proxy_id", ""));
            if (!pu.isEmpty()) entry.put("proxy_url", pu);
            upsertLocalById(accountsFile, "accounts", accountId, entry);
            lastAccountsFingerprint = buildAccountsFingerprint(loadLocalList(accountsFile, "accounts"));
            broadcast("accounts_changed", Map.of("action", "patch", "accountId", accountId));
            return entry;
        }

        // Offline local update
        Map<String, Object> cur = findLocalById(accountsFile, "accounts", accountId);
        if (cur == null) return null;
        if (patchBody.get("label") instanceof String lbl && !lbl.trim().isEmpty()) {
            cur.put("label", lbl.trim());
        }
        String nc = LocalJson.getString(patchBody, "cookies_raw", "").trim();
        if (!nc.isEmpty()) {
            cur.put("cookie_header", nc);
            cur.put("cookies_masked", maskCookieHeader(nc));
            cur.put("cookie_count", countCookiePairs(nc));
            cur.put("status", "pending_sync");
            cur.put("last_error", "Cookie mới đã lưu cục bộ — sẽ đồng bộ Lõi Python");
            cur.put("_pending_cookie_patch", true);
        }
        if (patchBody.get("enabled") instanceof Boolean b) cur.put("enabled", b);
        if (patchBody.get("supported_models") instanceof List<?> sm) cur.put("supported_models", sm);
        if (patchBody.containsKey("proxy_id")) {
            String pid = LocalJson.getString(patchBody, "proxy_id", "").trim();
            cur.put("proxy_id", pid.isEmpty() ? null : pid);
            cur.put("proxy_url", resolveLocalProxyUrl(pid));
            cur.put("proxy_masked", resolveLocalProxyMasked(pid));
        }
        cur.put("_pending_patch", true);
        cur.put("updated_at", System.currentTimeMillis() / 1000.0);
        upsertLocalById(accountsFile, "accounts", accountId, cur);
        lastAccountsFingerprint = buildAccountsFingerprint(loadLocalList(accountsFile, "accounts"));
        broadcast("accounts_changed", Map.of("action", "patch_local", "accountId", accountId));
        return cur;
    }

    public Map<String, Object> getCachedAccountCookiesResponse(String accountId) {
        Map<String, Object> cur = findLocalById(accountsFile, "accounts", accountId);
        if (cur == null) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", LocalJson.getString(cur, "id", accountId));
        out.put("label", LocalJson.getString(cur, "label", ""));
        out.put("cookie_header", LocalJson.getString(cur, "cookie_header", ""));
        out.put("cookies_masked", LocalJson.getString(cur, "cookies_masked", ""));
        out.put("offlineCache", true);
        return out;
    }

    public void cacheAccountCookieHeader(String accountId, String cookieHeader) {
        if (accountId == null || accountId.isBlank() || cookieHeader == null || cookieHeader.isBlank()) return;
        Map<String, Object> cur = findLocalById(accountsFile, "accounts", accountId);
        if (cur == null) return;
        cur.put("cookie_header", cookieHeader);
        cur.put("cookies_masked", maskCookieHeader(cookieHeader));
        cur.put("cookie_count", countCookiePairs(cookieHeader));
        upsertLocalById(accountsFile, "accounts", accountId, cur);
    }

    public void recordAccountDeleted(String accountId) {
        deleteLocalById(accountsFile, "accounts", accountId);
        lastAccountsFingerprint = buildAccountsFingerprint(loadLocalList(accountsFile, "accounts"));
        broadcast("accounts_changed", Map.of("action", "delete", "accountId", accountId));
    }

    public void recordProxyEnabled(String proxyId, boolean enabled) {
        List<Map<String, Object>> prxs = loadLocalList(proxiesFile, "proxies");
        boolean pTouched = false;
        for (Map<String, Object> p : prxs) {
            if (proxyId.equals(LocalJson.getString(p, "id", ""))) {
                p.put("enabled", enabled);
                pTouched = true;
            }
        }
        if (pTouched) saveLocalList(proxiesFile, "proxies", prxs);

        boolean aTouched = false;
        if (!enabled) {
            List<Map<String, Object>> accs = loadLocalList(accountsFile, "accounts");
            for (Map<String, Object> a : accs) {
                if (proxyId.equals(LocalJson.getString(a, "proxy_id", ""))) {
                    a.put("proxy_id", null);
                    a.put("proxy_url", "");
                    a.put("proxy_masked", "");
                    aTouched = true;
                }
            }
            if (aTouched) saveLocalList(accountsFile, "accounts", accs);
        }
        lastProxiesFingerprint = buildProxiesFingerprint(loadLocalList(proxiesFile, "proxies"));
        broadcast("proxies_changed", Map.of("action", enabled ? "enable" : "disable", "proxyId", proxyId));
        if (aTouched) broadcast("accounts_changed", Map.of("action", "proxy_detached"));
    }

    public void recordProxyDeleted(String proxyId) {
        deleteLocalById(proxiesFile, "proxies", proxyId);
        List<Map<String, Object>> accs = loadLocalList(accountsFile, "accounts");
        boolean touched = false;
        for (Map<String, Object> a : accs) {
            if (proxyId.equals(LocalJson.getString(a, "proxy_id", ""))) {
                a.put("proxy_id", null);
                a.put("proxy_url", "");
                a.put("proxy_masked", "");
                touched = true;
            }
        }
        if (touched) saveLocalList(accountsFile, "accounts", accs);
        lastProxiesFingerprint = buildProxiesFingerprint(loadLocalList(proxiesFile, "proxies"));
        broadcast("proxies_changed", Map.of("action", "delete", "proxyId", proxyId));
        if (touched) broadcast("accounts_changed", Map.of("action", "proxy_detached"));
    }

    public Map<String, Object> getCachedAccountsResponse() {
        List<Map<String, Object>> raw = loadLocalList(accountsFile, "accounts");
        List<Map<String, Object>> sanitized = new ArrayList<>();
        for (Map<String, Object> a : raw) {
            Map<String, Object> copy = new LinkedHashMap<>(a);
            copy.remove("cookie_header");
            copy.remove("cookies");
            copy.remove("proxy_url");
            sanitized.add(copy);
        }
        return Map.of("accounts", sanitized, "offlineCache", true);
    }

    public Map<String, Object> getCachedProxiesResponse() {
        List<Map<String, Object>> raw = loadLocalList(proxiesFile, "proxies");
        List<Map<String, Object>> sanitized = new ArrayList<>();
        for (Map<String, Object> p : raw) {
            Map<String, Object> copy = new LinkedHashMap<>(p);
            copy.putIfAbsent("proxy_masked", maskProxyUrl(LocalJson.getString(copy, "proxy_url", "")));
            copy.remove("proxy_url");
            sanitized.add(copy);
        }
        return Map.of("proxies", sanitized, "offlineCache", true);
    }

    public String getFirstHealthyApiKeyHint() {
        return "";
    }

    // ==================== HTTP & JSON HELPERS ====================

    private Map<String, Object> fetchPythonJson(String path) throws IOException, InterruptedException {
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

    private Map<String, Object> postPythonJson(String path, Map<String, Object> body)
            throws IOException, InterruptedException {
        return sendPythonMethodJson("POST", path, body);
    }

    private Map<String, Object> patchPythonJson(String path, Map<String, Object> body)
            throws IOException, InterruptedException {
        return sendPythonMethodJson("PATCH", path, body);
    }

    private Map<String, Object> sendPythonMethodJson(String method, String path, Map<String, Object> body)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + path))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null && !resp.body().isBlank()) {
            return LocalJson.parseObject(resp.body());
        }
        return Map.of();
    }

    private String resolveLocalProxyUrl(String proxyId) {
        if (proxyId == null || proxyId.isBlank()) return "";
        Map<String, Object> p = findLocalById(proxiesFile, "proxies", proxyId);
        return p != null ? LocalJson.getString(p, "proxy_url", "") : "";
    }

    private String resolveLocalProxyMasked(String proxyId) {
        if (proxyId == null || proxyId.isBlank()) return "";
        Map<String, Object> p = findLocalById(proxiesFile, "proxies", proxyId);
        if (p == null) return "";
        String pm = LocalJson.getString(p, "proxy_masked", "");
        return !pm.isEmpty() ? pm : maskProxyUrl(LocalJson.getString(p, "proxy_url", ""));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadLocalList(Path file, String key) {
        synchronized (dataLock) {
            try {
                if (!Files.isRegularFile(file)) return new ArrayList<>();
                Map<String, Object> root = LocalJson.parseObject(Files.readString(file, StandardCharsets.UTF_8));
                return toMapList(root.get(key));
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }
    }

    private void saveLocalList(Path file, String key, List<Map<String, Object>> list) {
        synchronized (dataLock) {
            try {
                Files.createDirectories(file.getParent());
                Map<String, Object> out = new LinkedHashMap<>();
                out.put(key, list);
                out.put("updatedAt", System.currentTimeMillis());
                Files.writeString(file, LocalJson.stringify(out), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
    }

    private Map<String, Object> findLocalById(Path file, String key, String id) {
        if (id == null || id.isBlank()) return null;
        for (Map<String, Object> item : loadLocalList(file, key)) {
            if (id.equals(LocalJson.getString(item, "id", ""))) return item;
        }
        return null;
    }

    private void upsertLocalById(Path file, String key, String id, Map<String, Object> item) {
        synchronized (dataLock) {
            List<Map<String, Object>> list = loadLocalList(file, key);
            list.removeIf(x -> id.equals(LocalJson.getString(x, "id", "")));
            list.add(0, item);
            saveLocalList(file, key, list);
        }
    }

    private void deleteLocalById(Path file, String key, String id) {
        synchronized (dataLock) {
            List<Map<String, Object>> list = loadLocalList(file, key);
            list.removeIf(x -> id.equals(LocalJson.getString(x, "id", "")));
            saveLocalList(file, key, list);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toMapList(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) out.add(new LinkedHashMap<>((Map<String, Object>) m));
            }
        }
        return out;
    }

    private static Map<String, Map<String, Object>> indexById(Object raw) {
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> item : toMapList(raw)) {
            String id = LocalJson.getString(item, "id", "");
            if (!id.isEmpty()) map.put(id, item);
        }
        return map;
    }

    private static String buildAccountsFingerprint(List<Map<String, Object>> list) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> a : list) {
            sb.append(LocalJson.getString(a, "id", "")).append('|')
                    .append(LocalJson.getString(a, "status", "")).append('|')
                    .append(a.get("enabled")).append('|')
                    .append(LocalJson.getString(a, "proxy_id", "")).append('|')
                    .append(a.get("supported_models")).append('|')
                    .append(a.get("quota")).append('|')
                    .append(a.get("last_keepalive_at")).append('|')
                    .append(LocalJson.getString(a, "last_error", "")).append(';');
        }
        return sb.toString();
    }

    private static String buildProxiesFingerprint(List<Map<String, Object>> list) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> p : list) {
            sb.append(LocalJson.getString(p, "id", "")).append('|')
                    .append(LocalJson.getString(p, "scheme", "")).append('|')
                    .append(LocalJson.getString(p, "status", "")).append('|')
                    .append(p.get("enabled")).append('|')
                    .append(p.get("latency_ms")).append('|')
                    .append(p.get("account_count")).append('|')
                    .append(LocalJson.getString(p, "country", "")).append(';');
        }
        return sb.toString();
    }

    private static String maskCookieHeader(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String[] parts = raw.split(";");
        return parts.length + " cookies";
    }

    private static int countCookiePairs(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        int cnt = 0;
        for (String p : raw.split(";")) {
            if (p.contains("=")) cnt++;
        }
        return cnt;
    }

    private static String maskProxyUrl(String url) {
        if (url == null || url.isBlank()) return "";
        int at = url.lastIndexOf('@');
        int scheme = url.indexOf("://");
        if (at > 0 && scheme >= 0) {
            return url.substring(0, scheme + 3) + "***@" + url.substring(at + 1);
        }
        return url;
    }

    public Map<String, String> getCachedRawProxyUrlMap() {
        Map<String, String> map = new LinkedHashMap<>();
        for (Map<String, Object> item : loadLocalList(proxiesFile, "proxies")) {
            String id = LocalJson.getString(item, "id", "");
            String raw = LocalJson.getString(item, "proxy_url", "").trim();
            if (!id.isEmpty() && !raw.isEmpty()) {
                map.put(id, raw);
            }
        }
        return map;
    }

    public boolean equalsEmptySafe(String a, String b) {
        return Objects.equals(a == null ? "" : a, b == null ? "" : b);
    }
}
