package com.museportal;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Khoi chay & bao ve trinh duyet Chromium (Chrome/Edge/Brave) theo port va Profile co dinh:
 * - Muse profiles: 4-layer protection (Gatekeeper pre-launch, LocalProxyRelay Fail-Closed Kill-Switch
 *   & Auto-Failover, Native Default/Preferences + Local State hardening, Persistent CDP with
 *   Target.setAutoAttach across tabs/iframes/Workers, Zero-JS default + optional Seeded Fingerprint Noise).
 * - Google Flow Web profiles (launchSimpleProfile): giu ket noi truc tiep, doc lap hoan toan, khong dung
 *   Kill-Switch/Gatekeeper.
 */
public final class BrowserLauncherService {
    private static final List<String> BROWSER_CANDIDATES = List.of(
            "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
            "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
            "C:\\Program Files\\BraveSoftware\\Brave-Browser\\Application\\brave.exe",
            "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
            "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"
    );

    private static final Map<String, String> COUNTRY_TIMEZONES = Map.ofEntries(
            Map.entry("US", "America/New_York"),
            Map.entry("CA", "America/Toronto"),
            Map.entry("GB", "Europe/London"),
            Map.entry("DE", "Europe/Berlin"),
            Map.entry("FR", "Europe/Paris"),
            Map.entry("NL", "Europe/Amsterdam"),
            Map.entry("SG", "Asia/Singapore"),
            Map.entry("JP", "Asia/Tokyo"),
            Map.entry("KR", "Asia/Seoul"),
            Map.entry("VN", "Asia/Ho_Chi_Minh"),
            Map.entry("KH", "Asia/Phnom_Penh"),
            Map.entry("HK", "Asia/Hong_Kong"),
            Map.entry("AU", "Australia/Sydney")
    );

    private static final String LOCAL_BYPASS_LIST = "localhost;127.0.0.1;::1;<local>";

    private final PortalConfig config;
    private final HttpClient httpClient;
    private volatile ProxyShieldService proxyShield;
    private volatile BiConsumer<String, String> runtimeFailoverHandler;

    private final ConcurrentHashMap<Integer, Process> runningBrowsers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LocalProxyRelay> relaysByProfile = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ProtectedBrowserSession> protectedSessions = new ConcurrentHashMap<>();

    private final ExecutorService cdpEventExecutor;
    private final ScheduledExecutorService cdpWatcher;

    public BrowserLauncherService(PortalConfig config, HttpClient httpClient) {
        this.config = config;
        this.httpClient = httpClient;
        AtomicInteger evSeq = new AtomicInteger(1);
        this.cdpEventExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "muse-cdp-event-" + evSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.cdpWatcher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "muse-cdp-watcher");
            t.setDaemon(true);
            return t;
        });
        this.cdpWatcher.scheduleAtFixedRate(this::pollAllProtectedSessions, 1500, 1500, TimeUnit.MILLISECONDS);
    }

    public void setProxyShieldService(ProxyShieldService shield) {
        this.proxyShield = shield;
    }

    public void setRuntimeFailoverHandler(BiConsumer<String, String> handler) {
        this.runtimeFailoverHandler = handler;
    }

    public void shutdown() {
        cdpWatcher.shutdownNow();
        cdpEventExecutor.shutdownNow();
        for (ProtectedBrowserSession s : protectedSessions.values()) {
            s.closeAllCdpSessions();
        }
        protectedSessions.clear();
        for (LocalProxyRelay r : relaysByProfile.values()) {
            r.close();
        }
        relaysByProfile.clear();
    }

    static int deterministicRelayPort(String profileKey) {
        String key = (profileKey == null || profileKey.isBlank()) ? "default" : profileKey;
        return 31000 + Math.floorMod(key.hashCode(), 10000);
    }

    public Map<String, Object> launch(
            int port, String targetUrl, String explicitProxy, String explicitAccountId, String explicitProxyId)
            throws IOException {
        return launch(port, targetUrl, explicitProxy, explicitAccountId, explicitProxyId, false);
    }

    public Map<String, Object> launch(
            int port, String targetUrl, String explicitProxy, String explicitAccountId, String explicitProxyId,
            boolean force)
            throws IOException {
        int safePort = (port >= 1024 && port <= 65535) ? port : 9222;
        String exe = findBrowserExecutable();
        if (exe == null) {
            throw new IllegalStateException("Không tìm thấy trình duyệt Chrome, Brave hoặc Edge trên máy.");
        }

        LaunchContext ctx = resolveLaunchContext(explicitProxy, explicitAccountId, explicitProxyId);
        ProxyParts proxyParts = parseProxyParts(ctx.proxyUrl());
        String profileKey = !ctx.accountId().isEmpty()
                ? (sanitizeId(ctx.accountId()) + "-port-" + safePort)
                : ("port-" + safePort);
        Path profileDir = Paths.get("data", "browser-profiles", profileKey).toAbsolutePath();
        Files.createDirectories(profileDir);

        ProxyShieldService.Settings shieldSettings = proxyShield != null
                ? proxyShield.getSettings()
                : new ProxyShieldService.Settings();

        // Layer 1: Deep GeoIP + RDAP + CF Edge + Gatekeeper check before launching
        ProxyGeoProfile resolvedGeo = null;
        ProxyGatekeeper.GatekeeperResult gateResult = null;
        if (!ctx.proxyUrl().isBlank()) {
            if (proxyShield != null) {
                ProxyShieldService.ScanRecord rec = proxyShield.scanProxy(ctx.proxyUrl(), false);
                gateResult = proxyShield.evaluateRecord(rec);
                if (!force && !gateResult.passed()) {
                    Map<String, Object> blocked = new LinkedHashMap<>();
                    blocked.put("ok", false);
                    blocked.put("gatekeeperBlocked", true);
                    blocked.put("port", safePort);
                    blocked.put("profile", profileKey);
                    blocked.put("proxy", proxyParts.server());
                    blocked.put("gatekeeper", gateResult.toMap());
                    blocked.put("geo", rec.geo() != null ? rec.geo().toMap() : null);
                    blocked.put("reasons", gateResult.reasons());
                    blocked.put("message", "Proxy bị Gatekeeper chặn (" + gateResult.qualityScore() + "/100): "
                            + String.join("; ", gateResult.reasons()));
                    return blocked;
                }
                resolvedGeo = rec.geo();
            }
            if (resolvedGeo == null) {
                resolvedGeo = synthesizeFallbackGeo(ctx.country());
            }
        }

        Map<String, Object> existingCfg = readProfileConfig(profileDir);
        int prevRelayPort = (existingCfg != null && existingCfg.get("lastRelayPort") instanceof Number n) ? n.intValue() : 0;
        boolean prevHasProxy = existingCfg != null && Boolean.TRUE.equals(existingCfg.get("lastHasProxy"));

        // Layer 2: LocalProxyRelay with Fail-Closed Kill-Switch & Runtime Auto-Failover
        String browserProxyArg = "";
        LocalProxyRelay relay = null;
        if (!ctx.proxyUrl().isBlank()) {
            int preferredPort = deterministicRelayPort(profileKey);
            relay = relaysByProfile.get(profileKey);
            if (relay != null && !relay.isClosed()) {
                relay.updateUpstream(ctx.proxyUrl());
            } else {
                relay = LocalProxyRelay.startOnPort(ctx.proxyUrl(), preferredPort);
                relaysByProfile.put(profileKey, relay);
            }
            relay.applyShieldSettings(shieldSettings);
            relay.setActive(true);
            relay.setAcceptLanguageOverride(
                    shieldSettings.spoofLanguage && resolvedGeo != null ? resolvedGeo.getAcceptLanguage() : "");
            final String fProfileKey = profileKey;
            relay.setUpstreamFailureListener((fails, err) -> handleRelayUpstreamFailure(fProfileKey, fails, err));
            browserProxyArg = relay.getLocalHttpServerUrl();
        } else {
            LocalProxyRelay unused = relaysByProfile.remove(profileKey);
            if (unused != null) {
                unused.close();
            }
        }

        boolean wantProxy = !browserProxyArg.isEmpty();
        int actualRelayPort = relay != null ? relay.getLocalPort() : 0;
        String effectiveCountry = (resolvedGeo != null && !resolvedGeo.getCountryCode().isBlank())
                ? resolvedGeo.getCountryCode() : ctx.country();
        Map<String, Object> profileCfg = loadOrCreateProfileConfig(
                profileDir, profileKey, safePort, effectiveCountry, actualRelayPort, wantProxy, resolvedGeo);
        String fingerprintSeed = LocalJson.getString(profileCfg, "fingerprintSeed", computeSeed(profileKey));

        // Layer 3a: Native Chromium profile hardening (Default/Preferences + Local State)
        ensureProfilePreferences(profileDir, shieldSettings.spoofLanguage ? resolvedGeo : null);

        String urlToOpen = (targetUrl != null && !targetUrl.isBlank()) ? targetUrl.trim() : "https://muse.ai";
        boolean reusedWindow = false;

        String existingBrowserWs = queryBrowserWebSocketUrl(safePort);
        if (!existingBrowserWs.isEmpty()) {
            boolean sameProxyBinding = (prevHasProxy == wantProxy) && (!wantProxy || prevRelayPort == actualRelayPort);
            if (sameProxyBinding) {
                reusedWindow = true;
            } else {
                ProtectedBrowserSession oldSess = protectedSessions.get(profileKey);
                if (oldSess != null) oldSess.closeAllCdpSessions();
                closeExistingBrowserViaCdp(existingBrowserWs, safePort);
            }
        }

        String launchedLocale = "";
        if (!reusedWindow) {
            List<String> chromeArgs = new ArrayList<>();
            chromeArgs.add(exe);
            chromeArgs.add("--remote-debugging-port=" + safePort);
            chromeArgs.add("--remote-allow-origins=*");
            chromeArgs.add("--user-data-dir=" + profileDir);
            chromeArgs.add("--disable-blink-features=AutomationControlled");
            chromeArgs.add("--disable-quic");
            chromeArgs.add("--force-webrtc-ip-handling-policy=disable_non_proxied_udp");
            chromeArgs.add("--enforce-webrtc-ip-permission-check");
            chromeArgs.add("--no-first-run");
            chromeArgs.add("--no-default-browser-check");
            chromeArgs.add("--disable-infobars");
            chromeArgs.add("--start-maximized");
            if (resolvedGeo != null && shieldSettings.spoofLanguage && !resolvedGeo.getLocale().isBlank()) {
                launchedLocale = resolvedGeo.getLocale();
                chromeArgs.add("--lang=" + launchedLocale);
                String plainAcceptLang = formatCdpAcceptLanguage(resolvedGeo);
                if (!plainAcceptLang.isBlank()) {
                    chromeArgs.add("--accept-lang=" + plainAcceptLang);
                }
            }
            if (!browserProxyArg.isEmpty()) {
                chromeArgs.add("--proxy-server=" + browserProxyArg);
                chromeArgs.add("--proxy-bypass-list=" + LOCAL_BYPASS_LIST);
            }
            chromeArgs.add(urlToOpen);

            ProcessBuilder pb = new ProcessBuilder(chromeArgs);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process proc = pb.start();
            runningBrowsers.put(safePort, proc);
        }

        // Layer 3b: Persistent CDP Session + Target.setAutoAttach + Native Emulation Overrides + Cookies
        ProtectedBrowserSession session = protectedSessions.computeIfAbsent(profileKey,
                k -> new ProtectedBrowserSession(k, safePort, profileDir));
        session.cdpPort = safePort;
        session.accountId = ctx.accountId();
        session.relayPort = actualRelayPort;
        session.rawProxyUrl = ctx.proxyUrl();
        session.proxyLabel = proxyParts.server();
        session.fingerprintSeed = fingerprintSeed;
        session.browserExecutable = exe;
        session.browserName = detectBrowserName(exe);
        session.cookies = new LinkedHashMap<>(ctx.cookies());
        session.geo = resolvedGeo;
        session.gatekeeper = gateResult;
        session.activeProtection = wantProxy && resolvedGeo != null;
        if (!reusedWindow) {
            session.launchedLocale = launchedLocale;
            session.closeAllCdpSessions();
        }

        boolean cdpInjected = session.waitAndAttach(urlToOpen, reusedWindow, shieldSettings, config.getPort());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("port", safePort);
        res.put("profile", profileKey);
        res.put("timezone", resolvedGeo != null ? resolvedGeo.getTimezone() : profileCfg.get("timezone"));
        res.put("locale", resolvedGeo != null ? resolvedGeo.getLocale() : "en-US");
        res.put("executable", exe);
        res.put("browserName", session.browserName);
        res.put("proxy", proxyParts.server().isEmpty() ? "Trực tiếp (không proxy)" : proxyParts.server());
        res.put("localRelay", relay != null ? relay.getLocalHttpServerUrl() : "");
        res.put("hasProxyAuth", !proxyParts.user().isEmpty());
        res.put("cookiesLoaded", ctx.cookies().size());
        res.put("cdpInjected", cdpInjected);
        res.put("reusedWindow", reusedWindow);
        res.put("url", urlToOpen);
        res.put("antidetect", true);
        res.put("zeroJsMode", !needsExternalJsInjection(shieldSettings));
        res.put("webrtcMode", shieldSettings.webrtcMode);
        res.put("killSwitch", shieldSettings.killSwitch);
        res.put("forced", force);
        if (resolvedGeo != null) {
            res.put("geo", resolvedGeo.toMap());
        }
        if (gateResult != null) {
            res.put("gatekeeper", gateResult.toMap());
        }
        res.put("checkUrl", buildLocalCheckUrl(config.getPort(), profileKey));
        res.put("message", (reusedWindow ? "Đã cập nhật & mở tab trên Browser (" : "Đã mở Browser (")
                + "Profile: " + profileKey + ", Port " + safePort
                + ", TZ: " + (resolvedGeo != null ? resolvedGeo.getTimezone() : profileCfg.get("timezone"))
                + (proxyParts.server().isEmpty() ? ", không proxy"
                : ", Proxy: " + proxyParts.server()
                + (resolvedGeo != null && !resolvedGeo.getCountryCode().isEmpty()
                ? " [" + resolvedGeo.getCountryCode() + " · " + resolvedGeo.getIp() + "]" : "")
                + " [Relay " + browserProxyArg + "]")
                + (cdpInjected ? ", Persistent CDP Shield OK)" : ")"));
        return res;
    }

    /**
     * Propagates updated ProxyShieldService settings live to all active relays and persistent CDP sessions.
     */
    public void propagateSettingsToActiveSessions(ProxyShieldService.Settings settings) {
        if (settings == null) return;
        for (Map.Entry<String, LocalProxyRelay> e : relaysByProfile.entrySet()) {
            LocalProxyRelay relay = e.getValue();
            if (relay != null && !relay.isClosed()) {
                relay.applyShieldSettings(settings);
                ProtectedBrowserSession s = protectedSessions.get(e.getKey());
                if (s != null && s.geo != null) {
                    relay.setAcceptLanguageOverride(settings.spoofLanguage ? s.geo.getAcceptLanguage() : "");
                }
            }
        }
        for (ProtectedBrowserSession s : protectedSessions.values()) {
            if (s.activeProtection && s.geo != null && s.isCdpAlive()) {
                s.applyOverridesToAllTargets(s.geo, settings, false, config.getPort());
            }
        }
    }

    public List<Map<String, Object>> listProtectedSessions() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ProtectedBrowserSession s : protectedSessions.values()) {
            LocalProxyRelay relay = relaysByProfile.get(s.profileKey);
            list.add(s.toStatusMap(relay, config.getPort()));
        }
        return list;
    }

    public Map<String, Object> getProtectedSessionStatus(String profileKey) {
        ProtectedBrowserSession s = findSession(profileKey);
        if (s == null) return null;
        LocalProxyRelay relay = relaysByProfile.get(s.profileKey);
        return s.toStatusMap(relay, config.getPort());
    }

    public String getRawProxyForSession(String profileKey) {
        ProtectedBrowserSession s = protectedSessions.get(profileKey);
        return s != null ? s.rawProxyUrl : "";
    }

    public Map<String, Object> openLeakCheckTab(String profileKey, int portalPort) {
        ProtectedBrowserSession s = findSession(profileKey);
        if (s == null) {
            return Map.of("ok", false, "error", "Không tìm thấy phiên trình duyệt đang hoạt động.");
        }
        if (!s.isCdpAlive()) {
            return Map.of("ok", false, "error", "Trình duyệt (Port " + s.cdpPort + ") đã đóng hoặc chưa mở CDP.");
        }
        String checkUrl = buildLocalCheckUrl(portalPort > 0 ? portalPort : config.getPort(), s.profileKey);
        boolean opened = openNewTabViaCdp(s.cdpPort, checkUrl);
        if (s.activeProtection && s.geo != null && proxyShield != null) {
            s.applyOverridesToAllTargets(s.geo, proxyShield.getSettings(), false, portalPort > 0 ? portalPort : config.getPort());
        }
        s.bringWindowToFront();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", opened);
        out.put("profile", s.profileKey);
        out.put("port", s.cdpPort);
        out.put("checkUrl", checkUrl);
        out.put("message", opened ? ("Đã mở trang kiểm tra rò rỉ trong trình duyệt Port " + s.cdpPort)
                : "Không mở được tab mới qua CDP.");
        return out;
    }

    public Map<String, Object> refreshSessionGeo(String profileKey) {
        ProtectedBrowserSession s = findSession(profileKey);
        if (s == null || s.rawProxyUrl == null || s.rawProxyUrl.isBlank()) {
            return Map.of("ok", false, "error", "Phiên trình duyệt không có proxy đang hoạt động.");
        }
        if (proxyShield == null) {
            return Map.of("ok", false, "error", "ProxyShieldService chưa khởi tạo.");
        }
        ProxyShieldService.ScanRecord rec = proxyShield.scanProxy(s.rawProxyUrl, true);
        ProxyGatekeeper.GatekeeperResult gate = proxyShield.evaluateRecord(rec);
        s.gatekeeper = gate;
        if (rec.geo() != null) {
            s.geo = rec.geo();
            ProxyShieldService.Settings settings = proxyShield.getSettings();
            ensureProfilePreferences(s.profileDir, settings.spoofLanguage ? rec.geo() : null);
            LocalProxyRelay relay = relaysByProfile.get(s.profileKey);
            if (relay != null && !relay.isClosed()) {
                relay.setAcceptLanguageOverride(settings.spoofLanguage ? rec.geo().getAcceptLanguage() : "");
            }
            if (s.activeProtection && s.isCdpAlive()) {
                s.applyOverridesToAllTargets(rec.geo(), settings, true, config.getPort());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", rec.ok());
        out.put("profile", s.profileKey);
        out.put("geo", rec.geo() != null ? rec.geo().toMap() : null);
        out.put("gatekeeper", gate.toMap());
        out.put("error", rec.error());
        return out;
    }

    public Map<String, Object> applyHotFailover(
            String profileKey, String newProxyUrl, ProxyShieldService.ScanRecord newScan, String triggerReason) {
        ProtectedBrowserSession s = protectedSessions.get(profileKey);
        LocalProxyRelay relay = relaysByProfile.get(profileKey);
        if (s == null || relay == null || relay.isClosed()) {
            return Map.of("ok", false, "error", "Không có relay/phiên đang mở cho " + profileKey);
        }
        ProxyShieldService.Settings settings = proxyShield != null ? proxyShield.getSettings() : new ProxyShieldService.Settings();
        relay.updateUpstream(newProxyUrl);
        relay.applyShieldSettings(settings);
        relay.setActive(true);

        ProxyParts parts = parseProxyParts(newProxyUrl);
        s.rawProxyUrl = newProxyUrl;
        s.proxyLabel = parts.server();
        if (newScan != null && newScan.geo() != null) {
            s.geo = newScan.geo();
            if (proxyShield != null) {
                s.gatekeeper = proxyShield.evaluateRecord(newScan);
            }
            relay.setAcceptLanguageOverride(settings.spoofLanguage ? newScan.geo().getAcceptLanguage() : "");
            ensureProfilePreferences(s.profileDir, settings.spoofLanguage ? newScan.geo() : null);
            if (s.activeProtection && s.isCdpAlive()) {
                s.applyOverridesToAllTargets(newScan.geo(), settings, false, config.getPort());
            }
        }
        s.failoverCount++;
        s.lastFailoverAt = Instant.now().toString();
        s.lastFailoverMessage = "Auto-Failover -> " + parts.server()
                + (s.geo != null && !s.geo.getCountryCode().isEmpty() ? " [" + s.geo.getCountryCode() + "]" : "")
                + (triggerReason != null && !triggerReason.isBlank() ? " (do: " + triggerReason + ")" : "");
        s.lastError = "";
        return Map.of("ok", true, "profile", profileKey, "proxy", parts.server(), "message", s.lastFailoverMessage);
    }

    public Map<String, Object> deactivateProtection(String profileKey, boolean reloadTabs) {
        ProtectedBrowserSession s = findSession(profileKey);
        if (s == null) {
            return Map.of("ok", false, "error", "Không tìm thấy phiên trình duyệt đang bảo vệ.");
        }
        LocalProxyRelay relay = relaysByProfile.get(s.profileKey);
        if (relay != null && !relay.isClosed()) {
            relay.setActive(false);
            relay.setAcceptLanguageOverride("");
        }
        s.clearOverridesAndRestore(reloadTabs);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("profile", s.profileKey);
        out.put("port", s.cdpPort);
        out.put("strictKillSwitch", relay != null && Boolean.TRUE.equals(relay.getMetrics().get("strictKillSwitch")));
        out.put("message", "Đã tắt bảo vệ CDP & gỡ định tuyến proxy cho " + s.profileKey
                + (reloadTabs ? " (đã tải lại các tab)." : "."));
        return out;
    }

    private void handleRelayUpstreamFailure(String profileKey, int fails, String err) {
        ProtectedBrowserSession s = protectedSessions.get(profileKey);
        if (s != null) {
            s.lastError = "Upstream lỗi " + fails + " lần liên tiếp: " + err;
        }
        BiConsumer<String, String> handler = this.runtimeFailoverHandler;
        if (handler != null) {
            try {
                handler.accept(profileKey, err);
            } catch (Exception ignored) {
            }
        }
    }

    private ProtectedBrowserSession findSession(String profileKey) {
        if (profileKey != null && !profileKey.isBlank()) {
            ProtectedBrowserSession exact = protectedSessions.get(profileKey.trim());
            if (exact != null) return exact;
        }
        for (ProtectedBrowserSession s : protectedSessions.values()) {
            if (s.activeProtection && s.isCdpAlive()) return s;
        }
        for (ProtectedBrowserSession s : protectedSessions.values()) {
            if (s.isCdpAlive()) return s;
        }
        return protectedSessions.values().stream().findFirst().orElse(null);
    }

    private void pollAllProtectedSessions() {
        ProxyShieldService.Settings settings = proxyShield != null ? proxyShield.getSettings() : new ProxyShieldService.Settings();
        int portalPort = config.getPort();
        for (ProtectedBrowserSession s : protectedSessions.values()) {
            try {
                s.pollAndSyncNewTargets(settings, portalPort);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Khoi chay hoac tai su dung Chrome Profile doc lap (dung cho Google Flow Web),
     * khong bom cookie Muse, khong ap dung Kill-Switch/Gatekeeper.
     */
    Map<String, Object> launchSimpleProfile(
            String rawProfileKey, int port, String targetUrl, String explicitProxyUrl, String explicitProxyId)
            throws IOException {
        int safePort = (port >= 1024 && port <= 65535) ? port : 9322;
        String exe = findBrowserExecutable();
        if (exe == null) {
            throw new IllegalStateException("Không tìm thấy trình duyệt Chrome, Brave hoặc Edge trên máy.");
        }
        String profileKey = sanitizeId(rawProfileKey != null && !rawProfileKey.isBlank()
                ? rawProfileKey.trim() : ("gflow-port-" + safePort));
        Path profileDir = Paths.get("data", "browser-profiles", profileKey).toAbsolutePath();
        Files.createDirectories(profileDir);

        String resolvedProxy = resolveExplicitProxyOnly(explicitProxyUrl, explicitProxyId);
        ProxyParts proxyParts = parseProxyParts(resolvedProxy);

        Map<String, Object> existingCfg = readProfileConfig(profileDir);
        int prevRelayPort = (existingCfg != null && existingCfg.get("lastRelayPort") instanceof Number n) ? n.intValue() : 0;
        boolean prevHasProxy = existingCfg != null && Boolean.TRUE.equals(existingCfg.get("lastHasProxy"));

        String browserProxyArg = "";
        LocalProxyRelay relay = null;
        if (!resolvedProxy.isBlank()) {
            int preferredPort = deterministicRelayPort(profileKey);
            relay = relaysByProfile.get(profileKey);
            if (relay != null && !relay.isClosed()) {
                relay.updateUpstream(resolvedProxy);
            } else {
                relay = LocalProxyRelay.startOnPort(resolvedProxy, preferredPort);
                relaysByProfile.put(profileKey, relay);
            }
            browserProxyArg = relay.getLocalHttpServerUrl();
        } else {
            LocalProxyRelay unused = relaysByProfile.remove(profileKey);
            if (unused != null) {
                unused.close();
            }
        }

        boolean wantProxy = !browserProxyArg.isEmpty();
        int actualRelayPort = relay != null ? relay.getLocalPort() : 0;
        loadOrCreateProfileConfig(profileDir, profileKey, safePort, "VN", actualRelayPort, wantProxy, null);

        String urlToOpen = (targetUrl != null && !targetUrl.isBlank())
                ? targetUrl.trim() : "https://labs.google/fx/tools/flow";
        boolean reusedWindow = false;

        String existingBrowserWs = queryBrowserWebSocketUrl(safePort);
        if (!existingBrowserWs.isEmpty()) {
            boolean sameProxyBinding = (prevHasProxy == wantProxy) && (!wantProxy || prevRelayPort == actualRelayPort);
            if (sameProxyBinding) {
                reusedWindow = true;
            } else {
                closeExistingBrowserViaCdp(existingBrowserWs, safePort);
            }
        }

        if (!reusedWindow) {
            List<String> chromeArgs = new ArrayList<>();
            chromeArgs.add(exe);
            chromeArgs.add("--remote-debugging-port=" + safePort);
            chromeArgs.add("--remote-allow-origins=*");
            chromeArgs.add("--user-data-dir=" + profileDir);
            chromeArgs.add("--disable-blink-features=AutomationControlled");
            chromeArgs.add("--no-first-run");
            chromeArgs.add("--no-default-browser-check");
            chromeArgs.add("--disable-infobars");
            chromeArgs.add("--start-maximized");
            if (!browserProxyArg.isEmpty()) {
                chromeArgs.add("--proxy-server=" + browserProxyArg);
                chromeArgs.add("--proxy-bypass-list=<-loopback>");
                chromeArgs.add("--host-resolver-rules=MAP * ~NOTFOUND , EXCLUDE 127.0.0.1");
            }
            chromeArgs.add(urlToOpen);

            ProcessBuilder pb = new ProcessBuilder(chromeArgs);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process proc = pb.start();
            runningBrowsers.put(safePort, proc);

            long deadline = System.currentTimeMillis() + 6500;
            while (System.currentTimeMillis() < deadline) {
                if (!queryBrowserWebSocketUrl(safePort).isEmpty()) {
                    break;
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("port", safePort);
        res.put("profile", profileKey);
        res.put("profileDir", profileDir.toString());
        res.put("executable", exe);
        res.put("proxy", proxyParts.server().isEmpty() ? "Trực tiếp (không proxy)" : proxyParts.server());
        res.put("localRelay", relay != null ? relay.getLocalHttpServerUrl() : "");
        res.put("reusedWindow", reusedWindow);
        res.put("url", urlToOpen);
        res.put("cdpReady", !queryBrowserWebSocketUrl(safePort).isEmpty());
        res.put("message", (reusedWindow ? "Đang dùng lại cửa sổ Chrome Google Flow (" : "Đã mở Chrome Google Flow (")
                + "Profile: " + profileKey + ", Port " + safePort
                + (proxyParts.server().isEmpty() ? ", không proxy)" : ", Proxy: " + proxyParts.server() + ")"));
        return res;
    }

    /**
     * Layer 1 native Chromium/Chrome/Edge/Brave profile hardening:
     * 1. Default/Preferences: locks webrtc.ip_handling_policy=disable_non_proxied_udp, intl.accept_languages,
     *    spellcheck.dictionaries, disables DNS prefetching, network prediction, alternate error pages, SafeBrowsing.
     * 2. Local State: disables built-in DoH, async DNS, and telemetry, aligns intl.app_locale while preserving os_crypt.
     */
    public static void ensureProfilePreferences(Path profileDir, ProxyGeoProfile geo) {
        if (profileDir == null) return;
        try {
            Path defaultDir = profileDir.resolve("Default");
            Files.createDirectories(defaultDir);
            Path prefsPath = defaultDir.resolve("Preferences");

            Map<String, Object> root = readJsonObjectQuietly(prefsPath);

            Map<String, Object> webrtc = copySubMap(root, "webrtc");
            webrtc.put("ip_handling_policy", "disable_non_proxied_udp");
            webrtc.put("multiple_routes_enabled", false);
            webrtc.put("nonproxied_udp_enabled", false);
            root.put("webrtc", webrtc);

            Map<String, Object> net = copySubMap(root, "net");
            net.put("network_prediction_options", 2);
            root.put("net", net);

            Map<String, Object> dnsPrefetch = copySubMap(root, "dns_prefetching");
            dnsPrefetch.put("enabled", false);
            root.put("dns_prefetching", dnsPrefetch);

            Map<String, Object> altErr = copySubMap(root, "alternate_error_pages");
            altErr.put("enabled", false);
            root.put("alternate_error_pages", altErr);

            Map<String, Object> safeBrowsing = copySubMap(root, "safebrowsing");
            safeBrowsing.put("enabled", false);
            safeBrowsing.put("enhanced", false);
            safeBrowsing.put("scout_reporting_enabled", false);
            root.put("safebrowsing", safeBrowsing);

            if (geo != null && !geo.getAcceptLanguage().isBlank()) {
                Map<String, Object> intl = copySubMap(root, "intl");
                String langsCsv = String.join(",", geo.getLanguages());
                intl.put("accept_languages", langsCsv.isBlank() ? geo.getLocale() : langsCsv);
                intl.put("selected_languages", langsCsv.isBlank() ? geo.getLocale() : langsCsv);
                root.put("intl", intl);

                Map<String, Object> spellcheck = copySubMap(root, "spellcheck");
                spellcheck.put("dictionaries", List.of(geo.getLocale()));
                spellcheck.put("dictionary", geo.getLocale());
                root.put("spellcheck", spellcheck);

                Map<String, Object> translate = copySubMap(root, "translate");
                translate.put("enabled", false);
                root.put("translate", translate);
            }

            writeJsonObjectAtomic(prefsPath, root);

            Path localStatePath = profileDir.resolve("Local State");
            Map<String, Object> localState = readJsonObjectQuietly(localStatePath);
            Map<String, Object> doh = copySubMap(localState, "dns_over_https");
            doh.put("mode", "off");
            localState.put("dns_over_https", doh);

            Map<String, Object> asyncDns = copySubMap(localState, "async_dns");
            asyncDns.put("enabled", false);
            localState.put("async_dns", asyncDns);

            Map<String, Object> uxm = copySubMap(localState, "user_experience_metrics");
            uxm.put("reporting_enabled", false);
            localState.put("user_experience_metrics", uxm);

            if (geo != null && !geo.getLocale().isBlank()) {
                Map<String, Object> lsIntl = copySubMap(localState, "intl");
                lsIntl.put("app_locale", geo.getLocale());
                localState.put("intl", lsIntl);
            }

            writeJsonObjectAtomic(localStatePath, localState);
        } catch (Exception ignored) {
        }
    }

    public static boolean needsExternalJsInjection(ProxyShieldService.Settings settings) {
        boolean nativeWebrtc = settings == null || "native_engine".equalsIgnoreCase(settings.webrtcMode);
        boolean seededNoise = settings != null && settings.fingerprintNoise;
        return !nativeWebrtc || seededNoise;
    }

    public static String buildCdpBootstrapScript(
            ProxyGeoProfile geo, ProxyShieldService.Settings settings, String fingerprintSeed) {
        String mode = settings != null ? settings.webrtcMode : "native_engine";
        boolean nativeEngine = "native_engine".equalsIgnoreCase(mode);
        boolean hardBlock = "hard_block".equalsIgnoreCase(mode);
        boolean relayFilter = "relay_filter".equalsIgnoreCase(mode);
        boolean seededNoise = settings != null && settings.fingerprintNoise;

        StringBuilder js = new StringBuilder();
        js.append("(() => {\n");
        // Diagnostic marker ONLY on local /proxy-check page (zero global footprint on external sites)
        js.append("  try {\n");
        js.append("    const loc = globalThis.location;\n");
        js.append("    if (loc && (loc.hostname === 'localhost' || loc.hostname === '127.0.0.1') && String(loc.pathname || '').startsWith('/proxy-check')) {\n");
        js.append("      Object.defineProperty(globalThis, '__PROXY_SHIELD_CDP_ACTIVE__', { value: true, configurable: true, enumerable: false });\n");
        js.append("    }\n");
        js.append("  } catch (_) {}\n");

        if (nativeEngine && !seededNoise) {
            // Zero-JS mode: WebRTC, Timezone, Locale, Accept-Language, Client Hints, and GPS stay 100% C++ native.
            js.append("})();\n");
            return js.toString();
        }

        // Non-constructible concise method Function.prototype.toString masking
        js.append("  const nativeMap = new WeakMap();\n");
        js.append("  const origToString = Function.prototype.toString;\n");
        js.append("  const maskNative = (fn, name) => {\n");
        js.append("    try { nativeMap.set(fn, name ? ('function ' + name + '() { [native code] }') : 'function () { [native code] }'); } catch (_) {}\n");
        js.append("    return fn;\n");
        js.append("  };\n");
        js.append("  const patchedToString = ({\n");
        js.append("    toString() {\n");
        js.append("      if (typeof this === 'function' && nativeMap.has(this)) return nativeMap.get(this);\n");
        js.append("      return origToString.call(this);\n");
        js.append("    }\n");
        js.append("  }).toString;\n");
        js.append("  maskNative(patchedToString, 'toString');\n");
        js.append("  try { Object.defineProperty(Function.prototype, 'toString', { value: patchedToString, writable: true, configurable: true }); } catch (_) {}\n");

        if (hardBlock) {
            js.append("  for (const k of ['RTCPeerConnection','webkitRTCPeerConnection','mozRTCPeerConnection','RTCDataChannel','RTCSessionDescription','RTCIceCandidate']) {\n");
            js.append("    try { Object.defineProperty(globalThis, k, { value: undefined, configurable: true, writable: false }); } catch (_) {}\n");
            js.append("  }\n");
            js.append("  if (navigator.mediaDevices && typeof navigator.mediaDevices.enumerateDevices === 'function') {\n");
            js.append("    const emptyEnum = maskNative(({ enumerateDevices() { return Promise.resolve([]); } }).enumerateDevices, 'enumerateDevices');\n");
            js.append("    try { Object.defineProperty(navigator.mediaDevices, 'enumerateDevices', { value: emptyEnum, writable: true, configurable: true }); } catch (_) {}\n");
            js.append("  }\n");
        } else if (relayFilter) {
            js.append("  const BasePC = globalThis.RTCPeerConnection;\n");
            js.append("  if (BasePC) {\n");
            js.append("    const cleanSdp = (s) => typeof s === 'string' ? s.split(/\\r?\\n/).filter(l => !l.startsWith('a=candidate:') || /\\btyp relay\\b/i.test(l)).join('\\r\\n') : s;\n");
            js.append("    const cleanDesc = (d) => (d && d.sdp) ? new RTCSessionDescription({ type: d.type, sdp: cleanSdp(d.sdp) }) : d;\n");
            js.append("    const W = maskNative(function RTCPeerConnection(cfg, c) {\n");
            js.append("      const pc = new BasePC(Object.assign({}, cfg, { iceTransportPolicy: 'relay' }), c);\n");
            js.append("      const origAdd = pc.addEventListener.bind(pc);\n");
            js.append("      pc.addEventListener = maskNative(({ addEventListener(t, fn, o) {\n");
            js.append("        if (t === 'icecandidate' && typeof fn === 'function') {\n");
            js.append("          return origAdd(t, (ev) => { if (ev?.candidate?.candidate && !/\\btyp relay\\b/i.test(ev.candidate.candidate)) return; fn.call(this, ev); }, o);\n");
            js.append("        }\n");
            js.append("        return origAdd(t, fn, o);\n");
            js.append("      } }).addEventListener, 'addEventListener');\n");
            js.append("      let onIce = null;\n");
            js.append("      const iceDesc = Object.getOwnPropertyDescriptor(BasePC.prototype, 'onicecandidate');\n");
            js.append("      if (iceDesc && iceDesc.set) {\n");
            js.append("        const iceAcc = Object.getOwnPropertyDescriptor({\n");
            js.append("          get onicecandidate() { return onIce; },\n");
            js.append("          set onicecandidate(fn) {\n");
            js.append("            onIce = typeof fn === 'function' ? fn : null;\n");
            js.append("            iceDesc.set.call(pc, onIce ? (ev) => { if (ev?.candidate?.candidate && !/\\btyp relay\\b/i.test(ev.candidate.candidate)) return; onIce.call(pc, ev); } : null);\n");
            js.append("          }\n");
            js.append("        }, 'onicecandidate');\n");
            js.append("        maskNative(iceAcc.get, 'get onicecandidate');\n");
            js.append("        maskNative(iceAcc.set, 'set onicecandidate');\n");
            js.append("        Object.defineProperty(pc, 'onicecandidate', { configurable: true, enumerable: true, get: iceAcc.get, set: iceAcc.set });\n");
            js.append("      }\n");
            js.append("      const origOffer = pc.createOffer.bind(pc);\n");
            js.append("      pc.createOffer = maskNative(({ async createOffer(...a) { return cleanDesc(await origOffer(...a)); } }).createOffer, 'createOffer');\n");
            js.append("      const origAnswer = pc.createAnswer.bind(pc);\n");
            js.append("      pc.createAnswer = maskNative(({ async createAnswer(...a) { return cleanDesc(await origAnswer(...a)); } }).createAnswer, 'createAnswer');\n");
            js.append("      for (const prop of ['localDescription', 'currentLocalDescription', 'pendingLocalDescription']) {\n");
            js.append("        const d = Object.getOwnPropertyDescriptor(BasePC.prototype, prop);\n");
            js.append("        if (d && d.get) {\n");
            js.append("          const g = Object.getOwnPropertyDescriptor({ get [prop]() { return cleanDesc(d.get.call(pc)); } }, prop).get;\n");
            js.append("          maskNative(g, 'get ' + prop);\n");
            js.append("          Object.defineProperty(pc, prop, { configurable: true, enumerable: true, get: g });\n");
            js.append("        }\n");
            js.append("      }\n");
            js.append("      return pc;\n");
            js.append("    }, 'RTCPeerConnection');\n");
            js.append("    W.prototype = BasePC.prototype;\n");
            js.append("    try { Object.defineProperty(globalThis, 'RTCPeerConnection', { value: W, writable: true, configurable: true }); } catch (_) {}\n");
            js.append("    if (globalThis.webkitRTCPeerConnection) {\n");
            js.append("      try { Object.defineProperty(globalThis, 'webkitRTCPeerConnection', { value: W, writable: true, configurable: true }); } catch (_) {}\n");
            js.append("    }\n");
            js.append("  }\n");
        }

        if (!nativeEngine && settings != null && settings.spoofLanguage && geo != null && !geo.getLocale().isBlank()) {
            String localeJson = LocalJson.stringify(geo.getLocale());
            String langsJson = LocalJson.stringify(geo.getLanguages());
            js.append("  try {\n");
            js.append("    const expLocale = ").append(localeJson).append(";\n");
            js.append("    const expLangs = Object.freeze(").append(langsJson).append(");\n");
            js.append("    if (navigator.language !== expLocale) {\n");
            js.append("      const langGet = maskNative(Object.getOwnPropertyDescriptor({ get language() { return expLocale; } }, 'language').get, 'get language');\n");
            js.append("      Object.defineProperty(Navigator.prototype, 'language', { get: langGet, configurable: true, enumerable: true });\n");
            js.append("    }\n");
            js.append("    const curLangs = Array.isArray(navigator.languages) ? navigator.languages.join(',') : '';\n");
            js.append("    if (curLangs !== expLangs.join(',')) {\n");
            js.append("      const langsGet = maskNative(Object.getOwnPropertyDescriptor({ get languages() { return expLangs; } }, 'languages').get, 'get languages');\n");
            js.append("      Object.defineProperty(Navigator.prototype, 'languages', { get: langsGet, configurable: true, enumerable: true });\n");
            js.append("    }\n");
            js.append("  } catch (_) {}\n");
        }

        if (seededNoise) {
            ProfilePrivacyScript.appendSeededNoiseBlock(js, fingerprintSeed);
        }

        js.append("})();\n");
        return js.toString();
    }

    public static boolean isLocalCheckUrl(String url) {
        if (url == null) return false;
        return url.matches("^https?://(localhost|127\\.0\\.0\\.1)(:\\d+)?/proxy-check([/?#].*)?$");
    }

    private static boolean isPortalAdminUrl(String url) {
        if (url == null) return false;
        return url.matches("^https?://(localhost|127\\.0\\.0\\.1)(:\\d+)?/(index\\.html)?([?#].*)?$");
    }

    private static String buildLocalCheckUrl(int portalPort, String profileKey) {
        String base = "http://127.0.0.1:" + portalPort + "/proxy-check";
        if (profileKey != null && !profileKey.isBlank()) {
            return base + "?profile=" + URLEncoder.encode(profileKey, StandardCharsets.UTF_8);
        }
        return base;
    }

    private static String formatCdpAcceptLanguage(ProxyGeoProfile geo) {
        if (geo == null) return "";
        if (geo.getLanguages() != null && !geo.getLanguages().isEmpty()) {
            return String.join(",", geo.getLanguages());
        }
        return geo.getLocale() != null ? geo.getLocale() : "";
    }

    private static ProxyGeoProfile synthesizeFallbackGeo(String country) {
        String cc = (country == null || country.isBlank()) ? "US" : country.trim().toUpperCase(Locale.ROOT);
        String tz = COUNTRY_TIMEZONES.getOrDefault(cc, "America/New_York");
        ProxyLocaleMapper.LocaleSpec loc = ProxyLocaleMapper.forCountry(cc);
        int offsetSec = 0;
        try {
            offsetSec = java.time.ZoneId.of(tz).getRules().getOffset(Instant.now()).getTotalSeconds();
        } catch (Exception ignored) {
        }
        return new ProxyGeoProfile(
                "", cc, cc, "", "", "",
                tz, offsetSec, 40.7128, -74.0060, 40.7128, -74.0060, 35.0,
                loc.primaryLocale(), loc.languages(), loc.acceptLanguage(),
                "fallback", Instant.now().toString(), false,
                "", "", "unknown", "medium", List.of("geoip_fallback"),
                "Fallback từ mã quốc gia", "", "", ""
        );
    }

    private static String computeSeed(String profileKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest((profileKey + ":muse-shield").getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", h[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(profileKey.hashCode());
        }
    }

    private static String detectBrowserName(String exe) {
        if (exe == null) return "Chromium";
        String low = exe.toLowerCase(Locale.ROOT);
        if (low.contains("brave")) return "Brave Browser";
        if (low.contains("msedge") || low.contains("edge")) return "Microsoft Edge";
        if (low.contains("chrome")) return "Google Chrome";
        return Paths.get(exe).getFileName().toString();
    }

    private String resolveExplicitProxyOnly(String explicitProxyUrl, String explicitProxyId) {
        if (explicitProxyUrl != null && !explicitProxyUrl.isBlank()) {
            return explicitProxyUrl.trim();
        }
        String pid = explicitProxyId != null ? explicitProxyId.trim() : "";
        if (pid.isEmpty()) return "";
        try {
            HttpRequest rawReq = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/proxies/" + pid + "/raw"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> rawResp = httpClient.send(rawReq, HttpResponse.BodyHandlers.ofString());
            if (rawResp.statusCode() == 200) {
                Map<String, Object> rawObj = LocalJson.parseObject(rawResp.body());
                return LocalJson.getString(rawObj, "proxy_url", "").trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    HttpClient getHttpClient() {
        return httpClient;
    }

    private static Map<String, Object> readProfileConfig(Path profileDir) {
        Path cfgPath = profileDir.resolve("profile.json");
        if (Files.isRegularFile(cfgPath)) {
            try {
                return LocalJson.parseObject(Files.readString(cfgPath, StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private Map<String, Object> loadOrCreateProfileConfig(
            Path profileDir, String profileKey, int port, String country, int relayPort, boolean hasProxy,
            ProxyGeoProfile geo)
            throws IOException {
        Path cfgPath = profileDir.resolve("profile.json");
        Map<String, Object> cfg = readProfileConfig(profileDir);
        int seed = Math.abs(profileKey.hashCode());
        if (cfg == null) {
            cfg = new LinkedHashMap<>();
            cfg.put("profileKey", profileKey);
            cfg.put("seed", (seed % 97) + 1);
            cfg.put("fingerprintSeed", computeSeed(profileKey));
        } else if (LocalJson.getString(cfg, "fingerprintSeed", "").isBlank()) {
            cfg.put("fingerprintSeed", computeSeed(profileKey));
        }
        cfg.put("lastPort", port);
        cfg.put("lastRelayPort", relayPort);
        cfg.put("lastHasProxy", hasProxy);
        String tz = (geo != null && !geo.getTimezone().isBlank())
                ? geo.getTimezone()
                : COUNTRY_TIMEZONES.getOrDefault((country == null ? "" : country.toUpperCase(Locale.ROOT)), "America/New_York");
        cfg.put("timezone", tz);
        writeJsonObjectAtomic(cfgPath, cfg);
        return cfg;
    }

    private static String sanitizeId(String id) {
        return id.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    private String findBrowserExecutable() {
        for (String p : BROWSER_CANDIDATES) {
            if (Files.isRegularFile(Paths.get(p))) {
                return p;
            }
        }
        String localApp = System.getenv("LOCALAPPDATA");
        if (localApp != null) {
            Path localChrome = Paths.get(localApp, "Google", "Chrome", "Application", "chrome.exe");
            if (Files.isRegularFile(localChrome)) {
                return localChrome.toString();
            }
        }
        return null;
    }

    private record LaunchContext(String accountId, String proxyUrl, String country, Map<String, String> cookies) {}
    private record ProxyParts(String server, String user, String pass) {}

    @SuppressWarnings("unchecked")
    private LaunchContext resolveLaunchContext(String explicitProxy, String explicitAccountId, String explicitProxyId) {
        String proxyId = explicitProxyId != null ? explicitProxyId.trim() : "";
        String accountId = explicitAccountId != null ? explicitAccountId.trim() : "";
        String country = "";
        Map<String, String> cookies = new LinkedHashMap<>();

        try {
            HttpRequest accReq = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> accResp = httpClient.send(accReq, HttpResponse.BodyHandlers.ofString());
            if (accResp.statusCode() == 200) {
                Map<String, Object> root = LocalJson.parseObject(accResp.body());
                if (root.get("accounts") instanceof List<?> list) {
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> raw)) continue;
                        Map<String, Object> m = (Map<String, Object>) raw;
                        String id = LocalJson.getString(m, "id", "");
                        if (!accountId.isEmpty() && !accountId.equals(id)) continue;
                        if (accountId.isEmpty() && Boolean.FALSE.equals(m.get("enabled"))) continue;
                        if (accountId.isEmpty()) accountId = id;
                        if (proxyId.isEmpty()) {
                            String pid = LocalJson.getString(m, "proxy_id", "").trim();
                            if (!pid.isEmpty()) {
                                proxyId = pid;
                            }
                        }
                        break;
                    }
                }
            }

            if (proxyId.isEmpty() && (explicitProxy == null || explicitProxy.isBlank())) {
                HttpRequest prxReq = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/admin/proxies"))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> prxResp = httpClient.send(prxReq, HttpResponse.BodyHandlers.ofString());
                if (prxResp.statusCode() == 200) {
                    Map<String, Object> root = LocalJson.parseObject(prxResp.body());
                    if (root.get("proxies") instanceof List<?> list) {
                        int bestLat = Integer.MAX_VALUE;
                        for (Object o : list) {
                            if (!(o instanceof Map<?, ?> raw)) continue;
                            Map<String, Object> p = (Map<String, Object>) raw;
                            if (!MuseApiProxy.isProxyEnabled(p)) continue;
                            if (!"alive".equals(LocalJson.getString(p, "status", ""))) continue;
                            String scheme = LocalJson.getString(p, "scheme", "").toLowerCase(Locale.ROOT);
                            if (!"http".equals(scheme) && !"https".equals(scheme)
                                    && !"socks5".equals(scheme) && !"socks5h".equals(scheme) && !"socks4".equals(scheme)) {
                                continue;
                            }
                            int lat = (p.get("latency_ms") instanceof Number n) ? n.intValue() : Integer.MAX_VALUE;
                            if (lat > 0 && lat < bestLat) {
                                bestLat = lat;
                                proxyId = LocalJson.getString(p, "id", "");
                                country = LocalJson.getString(p, "country", "");
                            }
                        }
                    }
                }
            } else if (!proxyId.isEmpty()) {
                HttpRequest prxReq = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/admin/proxies"))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> prxResp = httpClient.send(prxReq, HttpResponse.BodyHandlers.ofString());
                if (prxResp.statusCode() == 200) {
                    Map<String, Object> root = LocalJson.parseObject(prxResp.body());
                    if (root.get("proxies") instanceof List<?> list) {
                        for (Object o : list) {
                            if (o instanceof Map<?, ?> raw) {
                                Map<String, Object> p = (Map<String, Object>) raw;
                                if (proxyId.equals(LocalJson.getString(p, "id", ""))) {
                                    if (!MuseApiProxy.isProxyEnabled(p)) {
                                        throw new IllegalStateException("Proxy đã chọn đang TẮT, không thể mở trình duyệt.");
                                    }
                                    country = LocalJson.getString(p, "country", "");
                                    break;
                                }
                            }
                        }
                    }
                }
            }

            String rawProxyUrl = (explicitProxy != null && !explicitProxy.isBlank()) ? explicitProxy.trim() : "";
            if (rawProxyUrl.isEmpty() && !proxyId.isEmpty()) {
                HttpRequest rawReq = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/admin/proxies/" + proxyId + "/raw"))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> rawResp = httpClient.send(rawReq, HttpResponse.BodyHandlers.ofString());
                if (rawResp.statusCode() == 200) {
                    Map<String, Object> rawObj = LocalJson.parseObject(rawResp.body());
                    rawProxyUrl = LocalJson.getString(rawObj, "proxy_url", "");
                }
            }
            if (!accountId.isEmpty()) {
                HttpRequest ckReq = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts/" + accountId + "/cookies"))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> ckResp = httpClient.send(ckReq, HttpResponse.BodyHandlers.ofString());
                if (ckResp.statusCode() == 200) {
                    Map<String, Object> ckObj = LocalJson.parseObject(ckResp.body());
                    if (ckObj.get("cookies") instanceof Map<?, ?> cm) {
                        for (Map.Entry<?, ?> e : cm.entrySet()) {
                            cookies.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                        }
                    }
                }
            }
            return new LaunchContext(accountId, rawProxyUrl, country, cookies);
        } catch (Exception ignored) {
        }
        return new LaunchContext(accountId, explicitProxy != null ? explicitProxy.trim() : "", country, cookies);
    }

    private static ProxyParts parseProxyParts(String proxyUrl) {
        if (proxyUrl == null || proxyUrl.isBlank()) return new ProxyParts("", "", "");
        try {
            URI u = URI.create(proxyUrl.trim());
            String scheme = u.getScheme() != null ? u.getScheme() : "http";
            if ("socks5h".equalsIgnoreCase(scheme)) scheme = "socks5";
            String host = u.getHost();
            int port = u.getPort();
            String user = "";
            String pass = "";
            String ui = u.getRawUserInfo();
            if (ui != null && !ui.isEmpty()) {
                int colon = ui.indexOf(':');
                if (colon >= 0) {
                    user = URLDecoder.decode(ui.substring(0, colon), StandardCharsets.UTF_8);
                    pass = URLDecoder.decode(ui.substring(colon + 1), StandardCharsets.UTF_8);
                } else {
                    user = URLDecoder.decode(ui, StandardCharsets.UTF_8);
                }
            }
            if (host != null && port > 0) {
                return new ProxyParts(scheme + "://" + host + ":" + port, user, pass);
            }
        } catch (Exception ignored) {
        }
        return new ProxyParts(stripProxyAuth(proxyUrl), "", "");
    }

    private static String stripProxyAuth(String proxyUrl) {
        int schemeIdx = proxyUrl.indexOf("://");
        if (schemeIdx < 0) return proxyUrl;
        String scheme = proxyUrl.substring(0, schemeIdx + 3);
        String rest = proxyUrl.substring(schemeIdx + 3);
        int at = rest.lastIndexOf('@');
        return at >= 0 ? (scheme + rest.substring(at + 1)) : proxyUrl;
    }

    static List<Map<String, Object>> buildCdpCookiesList(Map<String, String> cookies) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (cookies == null || cookies.isEmpty()) return list;
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            String name = e.getKey();
            String val = e.getValue();
            if (name == null || name.isBlank() || val == null) continue;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", name);
            c.put("value", val);
            c.put("url", "https://muse.ai/");
            c.put("path", "/");
            c.put("secure", Boolean.TRUE);
            if (!name.startsWith("__Host-")) {
                c.put("domain", ".muse.ai");
            }
            list.add(c);
        }
        return list;
    }

    String queryBrowserWebSocketUrl(int cdpPort) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + cdpPort + "/json/version"))
                    .timeout(Duration.ofMillis(700))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                Map<String, Object> root = LocalJson.parseObject(resp.body());
                return LocalJson.getString(root, "webSocketDebuggerUrl", "");
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private void closeExistingBrowserViaCdp(String browserWsUrl, int cdpPort) {
        try (CdpSession cdp = CdpSession.connect(httpClient, browserWsUrl)) {
            cdp.call("Browser.close", Map.of(), 2000);
        } catch (Exception ignored) {
        }
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (queryBrowserWebSocketUrl(cdpPort).isEmpty()) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> listPageTargets(int cdpPort) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + cdpPort + "/json/list"))
                    .timeout(Duration.ofMillis(900))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null) {
                Object parsed = LocalJson.parse(resp.body());
                if (parsed instanceof List<?> rawList) {
                    List<Map<String, Object>> pages = new ArrayList<>();
                    for (Object o : rawList) {
                        if (o instanceof Map<?, ?> m) {
                            Map<String, Object> pm = (Map<String, Object>) m;
                            if ("page".equals(LocalJson.getString(pm, "type", ""))
                                    && !LocalJson.getString(pm, "webSocketDebuggerUrl", "").isEmpty()) {
                                pages.add(pm);
                            }
                        }
                    }
                    return pages;
                }
            }
        } catch (Exception ignored) {
        }
        return List.of();
    }

    private boolean openNewTabViaCdp(int cdpPort, String targetUrl) {
        try {
            HttpRequest putReq = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + cdpPort + "/json/new?" + targetUrl))
                    .timeout(Duration.ofMillis(1800))
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> resp = httpClient.send(putReq, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static Map<String, Object> readJsonObjectQuietly(Path path) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (Files.isRegularFile(path)) {
            try {
                String existing = Files.readString(path, StandardCharsets.UTF_8).trim();
                if (!existing.isEmpty()) {
                    root.putAll(LocalJson.parseObject(existing));
                }
            } catch (Exception ignored) {
            }
        }
        return root;
    }

    private static Map<String, Object> copySubMap(Map<String, Object> parent, String key) {
        Map<String, Object> sub = new LinkedHashMap<>();
        Object raw = parent.get(key);
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null) {
                    sub.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        return sub;
    }

    private static void writeJsonObjectAtomic(Path targetPath, Map<String, Object> root) throws IOException {
        Path tmp = targetPath.resolveSibling(targetPath.getFileName().toString() + ".shield.tmp");
        Files.writeString(tmp, LocalJson.stringify(root), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String extractChromiumVersion(String browserField, String ua) {
        for (String src : new String[]{browserField, ua}) {
            if (src == null || src.isBlank()) continue;
            int idx = src.indexOf("Chrome/");
            if (idx >= 0) {
                String tail = src.substring(idx + 7);
                int end = 0;
                while (end < tail.length()) {
                    char c = tail.charAt(end);
                    if ((c >= '0' && c <= '9') || c == '.') end++;
                    else break;
                }
                if (end > 0) return tail.substring(0, end);
            }
        }
        return "135.0.0.0";
    }

    /**
     * Persistent CDP WebSocket wrapper supporting flattened Target.setAutoAttach sessionIds and events.
     */
    private static final class PersistentCdpWs {
        final String targetId;
        final String wsUrl;
        final WebSocket webSocket;
        final AtomicInteger idGen = new AtomicInteger(1);
        final ConcurrentHashMap<Integer, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
        volatile boolean open = true;
        volatile String injectedScriptId = "";

        PersistentCdpWs(String targetId, String wsUrl, HttpClient http,
                        BiConsumer<String, Map<String, Object>> eventHandler) throws Exception {
            this.targetId = targetId;
            this.wsUrl = wsUrl;
            StringBuilder frameBuf = new StringBuilder();
            WebSocket.Listener listener = new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    frameBuf.append(data);
                    if (last) {
                        String msg = frameBuf.toString();
                        frameBuf.setLength(0);
                        try {
                            Map<String, Object> parsed = LocalJson.parseObject(msg);
                            if (parsed.get("id") instanceof Number n) {
                                CompletableFuture<Map<String, Object>> fut = pending.remove(n.intValue());
                                if (fut != null) fut.complete(parsed);
                            } else if (eventHandler != null && parsed.get("method") instanceof String ev) {
                                eventHandler.accept(ev, parsed);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                    open = false;
                    failAllPending();
                    return null;
                }

                @Override
                public void onError(WebSocket ws, Throwable error) {
                    open = false;
                    failAllPending();
                }
            };
            this.webSocket = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(URI.create(wsUrl), listener)
                    .get(4, TimeUnit.SECONDS);
        }

        Map<String, Object> send(String method, Map<String, Object> params) throws Exception {
            return send(method, params, null);
        }

        Map<String, Object> send(String method, Map<String, Object> params, String sessionId) throws Exception {
            if (!open) throw new IOException("CDP session closed");
            int id = idGen.getAndIncrement();
            Map<String, Object> packet = new LinkedHashMap<>();
            packet.put("id", id);
            packet.put("method", method);
            packet.put("params", params == null ? Map.of() : params);
            if (sessionId != null && !sessionId.isBlank()) {
                packet.put("sessionId", sessionId);
            }
            CompletableFuture<Map<String, Object>> fut = new CompletableFuture<>();
            pending.put(id, fut);
            try {
                synchronized (webSocket) {
                    webSocket.sendText(LocalJson.stringify(packet), true).get(2, TimeUnit.SECONDS);
                }
                return fut.get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                pending.remove(id);
                throw e;
            }
        }

        void closeQuietly() {
            open = false;
            failAllPending();
            try {
                synchronized (webSocket) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(600, TimeUnit.MILLISECONDS);
                }
            } catch (Exception ignored) {
                try { webSocket.abort(); } catch (Exception ignored2) {}
            }
        }

        private void failAllPending() {
            for (CompletableFuture<Map<String, Object>> f : pending.values()) {
                f.completeExceptionally(new IOException("CDP closed"));
            }
            pending.clear();
        }
    }

    /**
     * Per-profile persistent CDP protection controller (handles browser-level auto-attach,
     * tabs, iframes, Web Workers, native Emulation overrides, cookies, and clean restore).
     */
    private final class ProtectedBrowserSession {
        final String profileKey;
        final Path profileDir;
        volatile int cdpPort;
        volatile int relayPort;
        volatile String accountId = "";
        volatile String rawProxyUrl = "";
        volatile String proxyLabel = "";
        volatile String fingerprintSeed = "";
        volatile String browserExecutable = "";
        volatile String browserName = "";
        volatile String defaultUserAgent = "";
        volatile String defaultBrowserVersion = "";
        volatile String launchedLocale = "";
        volatile Map<String, String> cookies = new LinkedHashMap<>();
        volatile ProxyGeoProfile geo;
        volatile ProxyGatekeeper.GatekeeperResult gatekeeper;
        volatile boolean activeProtection = false;
        volatile boolean cdpConnected = false;
        volatile int attachedTabs = 0;
        volatile int failoverCount = 0;
        volatile String lastFailoverAt = "";
        volatile String lastFailoverMessage = "";
        volatile String lastError = "";

        private volatile PersistentCdpWs browserSession;
        private volatile boolean autoAttachEnabled = false;
        private final ConcurrentHashMap<String, PersistentCdpWs> activeTabSessions = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> autoAttachedSessions = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> autoAttachedScriptIds = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> autoAttachedTargetTypes = new ConcurrentHashMap<>();
        private final Set<String> checkMarkerTargetIds = ConcurrentHashMap.newKeySet();

        ProtectedBrowserSession(String profileKey, int cdpPort, Path profileDir) {
            this.profileKey = profileKey;
            this.cdpPort = cdpPort;
            this.profileDir = profileDir;
        }

        boolean isCdpAlive() {
            return !queryBrowserWebSocketUrl(cdpPort).isEmpty();
        }

        synchronized boolean waitAndAttach(
                String targetUrl, boolean reusedWindow, ProxyShieldService.Settings settings, int portalPort) {
            long deadline = System.currentTimeMillis() + 8000;
            List<Map<String, Object>> pages = List.of();
            while (System.currentTimeMillis() < deadline) {
                pages = listPageTargets(cdpPort);
                if (!pages.isEmpty()) break;
                try {
                    Thread.sleep(220);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            if (pages.isEmpty()) return false;

            fetchVersionMetadata();

            if (reusedWindow && targetUrl != null && !targetUrl.isBlank()) {
                openNewTabViaCdp(cdpPort, targetUrl);
            }

            // Inject Muse cookies on first page target
            List<Map<String, Object>> cdpCookies = buildCdpCookiesList(cookies);
            if (!cdpCookies.isEmpty()) {
                try {
                    List<Map<String, Object>> curPages = listPageTargets(cdpPort);
                    if (!curPages.isEmpty()) {
                        String firstWs = LocalJson.getString(curPages.get(0), "webSocketDebuggerUrl", "");
                        if (!firstWs.isEmpty()) {
                            try (CdpSession tmp = CdpSession.connect(httpClient, firstWs)) {
                                tmp.call("Network.enable", Map.of(), 2000);
                                tmp.call("Network.setCookies", Map.of("cookies", cdpCookies), 2500);
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            if (activeProtection && geo != null) {
                boolean reloadOnFirstAttach = !reusedWindow;
                applyOverridesToAllTargets(geo, settings, reloadOnFirstAttach, portalPort);
            } else {
                this.cdpConnected = true;
                this.attachedTabs = listPageTargets(cdpPort).size();
            }
            return true;
        }

        synchronized void applyOverridesToAllTargets(
                ProxyGeoProfile g, ProxyShieldService.Settings settings, boolean reloadTabs, int portalPort) {
            if (g == null || !isCdpAlive()) {
                this.cdpConnected = false;
                return;
            }
            try {
                PersistentCdpWs bSession = getOrOpenBrowserSession();
                if (bSession != null) {
                    if (settings.spoofGeolocation) {
                        for (String localOrigin : List.of("http://localhost:" + portalPort, "http://127.0.0.1:" + portalPort)) {
                            try {
                                Map<String, Object> gp = new LinkedHashMap<>();
                                gp.put("origin", localOrigin);
                                gp.put("permissions", List.of("geolocation"));
                                bSession.send("Browser.grantPermissions", gp);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    ensureBrowserAutoAttach();
                    for (Map.Entry<String, String> entry : new ArrayList<>(autoAttachedSessions.entrySet())) {
                        String sid = entry.getKey();
                        String type = autoAttachedTargetTypes.getOrDefault(sid, "page");
                        if ("page".equals(type) || "iframe".equals(type)) {
                            applyOverridesOnFlattenedSession(bSession, sid, type, "", g, settings, false, true);
                        } else if ("worker".equals(type) || "service_worker".equals(type)) {
                            applyWorkerOverridesOnFlattenedSession(bSession, sid, g, settings);
                        }
                    }
                }

                List<Map<String, Object>> targets = listPageTargets(cdpPort);
                int count = 0;
                for (Map<String, Object> target : targets) {
                    String id = LocalJson.getString(target, "id", "");
                    String url = LocalJson.getString(target, "url", "");
                    String wsUrl = LocalJson.getString(target, "webSocketDebuggerUrl", "");
                    if (wsUrl.isBlank() || isPortalAdminUrl(url)) continue;
                    boolean shouldReload = reloadTabs && (url.startsWith("http://") || url.startsWith("https://"));
                    applyOverridesToTarget(id, url, wsUrl, g, settings, shouldReload);
                    count++;
                }
                this.cdpConnected = true;
                this.attachedTabs = count;
                this.lastError = "";
            } catch (Exception e) {
                this.lastError = "CDP apply warning: " + e.getMessage();
            }
        }

        void pollAndSyncNewTargets(ProxyShieldService.Settings settings, int portalPort) {
            if (!isCdpAlive()) {
                if (!activeTabSessions.isEmpty() || this.browserSession != null) {
                    closeAllCdpSessions();
                }
                this.cdpConnected = false;
                this.attachedTabs = 0;
                return;
            }
            this.cdpConnected = true;
            ProxyGeoProfile g = this.geo;
            if (!activeProtection || g == null || settings == null) {
                this.attachedTabs = listPageTargets(cdpPort).size();
                return;
            }
            try {
                ensureBrowserAutoAttach();
                List<Map<String, Object>> targets = listPageTargets(cdpPort);
                this.attachedTabs = targets.size();
                Set<String> liveIds = ConcurrentHashMap.newKeySet();
                for (Map<String, Object> target : targets) {
                    String id = LocalJson.getString(target, "id", "");
                    String url = LocalJson.getString(target, "url", "");
                    String wsUrl = LocalJson.getString(target, "webSocketDebuggerUrl", "");
                    if (id.isBlank() || wsUrl.isBlank() || isPortalAdminUrl(url)) continue;
                    liveIds.add(id);
                    if (isLocalCheckUrl(url) && !checkMarkerTargetIds.contains(id)) {
                        injectLocalCheckMarker(id, wsUrl, g, settings);
                    }
                    if (autoAttachedSessions.containsValue(id)) continue;
                    PersistentCdpWs existing = activeTabSessions.get(id);
                    if (existing == null || !existing.open) {
                        applyOverridesToTarget(id, url, wsUrl, g, settings, false);
                    }
                }
                checkMarkerTargetIds.retainAll(liveIds);
                for (String storedId : new ArrayList<>(activeTabSessions.keySet())) {
                    if (!liveIds.contains(storedId)) {
                        PersistentCdpWs removed = activeTabSessions.remove(storedId);
                        if (removed != null) removed.closeQuietly();
                    }
                }
            } catch (Exception ignored) {
            }
        }

        synchronized void clearOverridesAndRestore(boolean reloadContentTabs) {
            this.activeProtection = false;
            if (!isCdpAlive()) {
                closeAllCdpSessions();
                this.cdpConnected = false;
                this.attachedTabs = 0;
                return;
            }
            try {
                PersistentCdpWs bSession = getOrOpenBrowserSession();
                if (bSession != null) {
                    try {
                        Map<String, Object> detach = new LinkedHashMap<>();
                        detach.put("autoAttach", false);
                        detach.put("waitForDebuggerOnStart", false);
                        detach.put("flatten", true);
                        bSession.send("Target.setAutoAttach", detach);
                    } catch (Exception ignored) {
                    }
                    this.autoAttachEnabled = false;
                    for (String sid : new ArrayList<>(autoAttachedSessions.keySet())) {
                        try {
                            String scriptId = autoAttachedScriptIds.remove(sid);
                            if (scriptId != null && !scriptId.isBlank()) {
                                bSession.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", scriptId), sid);
                            }
                            bSession.send("Emulation.setTimezoneOverride", Map.of("timezoneId", ""), sid);
                            bSession.send("Emulation.setLocaleOverride", Map.of("locale", ""), sid);
                            bSession.send("Emulation.clearGeolocationOverride", Map.of(), sid);
                            bSession.send("Emulation.setUserAgentOverride", Map.of("userAgent", ""), sid);
                            bSession.send("Network.setExtraHTTPHeaders", Map.of("headers", Map.of()), sid);
                        } catch (Exception ignored) {
                        }
                    }
                    try {
                        bSession.send("Browser.resetPermissions", Map.of());
                    } catch (Exception ignored) {
                    }
                }

                List<Map<String, Object>> targets = listPageTargets(cdpPort);
                for (Map<String, Object> target : targets) {
                    String id = LocalJson.getString(target, "id", "");
                    String url = LocalJson.getString(target, "url", "");
                    if (isPortalAdminUrl(url)) continue;
                    PersistentCdpWs sess = activeTabSessions.remove(id);
                    if (sess != null && sess.open) {
                        try {
                            if (!sess.injectedScriptId.isBlank()) {
                                sess.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", sess.injectedScriptId));
                            }
                            sess.send("Emulation.setTimezoneOverride", Map.of("timezoneId", ""));
                            sess.send("Emulation.setLocaleOverride", Map.of("locale", ""));
                            sess.send("Emulation.clearGeolocationOverride", Map.of());
                            sess.send("Emulation.setUserAgentOverride", Map.of("userAgent", ""));
                            sess.send("Network.setExtraHTTPHeaders", Map.of("headers", Map.of()));
                        } catch (Exception ignored) {
                        } finally {
                            sess.closeQuietly();
                        }
                    }
                }
                closeAllCdpSessions();

                if (reloadContentTabs) {
                    for (Map<String, Object> target : targets) {
                        String url = LocalJson.getString(target, "url", "");
                        String wsUrl = LocalJson.getString(target, "webSocketDebuggerUrl", "");
                        if (wsUrl.isBlank() || isPortalAdminUrl(url)) continue;
                        if (url.startsWith("http://") || url.startsWith("https://")) {
                            try (CdpSession tmp = CdpSession.connect(httpClient, wsUrl)) {
                                tmp.call("Page.reload", Map.of("ignoreCache", Boolean.TRUE), 2000);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
                this.cdpConnected = true;
                this.attachedTabs = targets.size();
                this.lastError = "";
            } catch (Exception e) {
                closeAllCdpSessions();
                this.lastError = "CDP restore warning: " + e.getMessage();
            }
        }

        void bringWindowToFront() {
            for (PersistentCdpWs s : activeTabSessions.values()) {
                if (s.open) {
                    try { s.send("Page.bringToFront", Map.of()); return; } catch (Exception ignored) {}
                }
            }
            PersistentCdpWs b = this.browserSession;
            if (b != null && b.open) {
                for (Map.Entry<String, String> e : autoAttachedTargetTypes.entrySet()) {
                    if ("page".equals(e.getValue())) {
                        try { b.send("Page.bringToFront", Map.of(), e.getKey()); return; } catch (Exception ignored) {}
                    }
                }
            }
        }

        void closeAllCdpSessions() {
            for (PersistentCdpWs s : activeTabSessions.values()) {
                s.closeQuietly();
            }
            activeTabSessions.clear();
            autoAttachedSessions.clear();
            autoAttachedScriptIds.clear();
            autoAttachedTargetTypes.clear();
            checkMarkerTargetIds.clear();
            autoAttachEnabled = false;
            PersistentCdpWs b = this.browserSession;
            this.browserSession = null;
            if (b != null) b.closeQuietly();
        }

        private PersistentCdpWs getOrOpenBrowserSession() {
            PersistentCdpWs cur = this.browserSession;
            if (cur != null && cur.open) return cur;
            try {
                String ws = queryBrowserWebSocketUrl(cdpPort);
                if (ws == null || ws.isBlank()) return null;
                this.autoAttachEnabled = false;
                this.autoAttachedSessions.clear();
                this.autoAttachedScriptIds.clear();
                this.autoAttachedTargetTypes.clear();
                PersistentCdpWs created = new PersistentCdpWs("browser", ws, httpClient, this::onBrowserEvent);
                this.browserSession = created;
                return created;
            } catch (Exception e) {
                return null;
            }
        }

        private void injectLocalCheckMarker(
                String targetId, String wsUrl, ProxyGeoProfile g, ProxyShieldService.Settings settings) {
            String markerJs = buildCdpBootstrapScript(g, settings, fingerprintSeed);
            if (markerJs.isBlank()) return;
            try {
                PersistentCdpWs bSession = this.browserSession;
                String matchedSid = null;
                if (bSession != null && bSession.open) {
                    for (Map.Entry<String, String> e : autoAttachedSessions.entrySet()) {
                        if (targetId.equals(e.getValue())) {
                            matchedSid = e.getKey();
                            break;
                        }
                    }
                }
                if (matchedSid != null && bSession != null && bSession.open) {
                    try { bSession.send("Page.enable", Map.of(), matchedSid); } catch (Exception ignored) {}
                    Map<String, Object> sr = bSession.send("Page.addScriptToEvaluateOnNewDocument", Map.of("source", markerJs), matchedSid);
                    if (sr != null && sr.get("result") instanceof Map<?, ?> resMap && resMap.get("identifier") != null) {
                        autoAttachedScriptIds.put(matchedSid, String.valueOf(resMap.get("identifier")));
                    }
                    bSession.send("Runtime.evaluate", Map.of("expression", markerJs), matchedSid);
                    checkMarkerTargetIds.add(targetId);
                    return;
                }
                if (wsUrl != null && !wsUrl.isBlank()) {
                    try (CdpSession tmp = CdpSession.connect(httpClient, wsUrl)) {
                        tmp.call("Page.enable", Map.of(), 1500);
                        tmp.call("Page.addScriptToEvaluateOnNewDocument", Map.of("source", markerJs), 1500);
                        tmp.call("Runtime.evaluate", Map.of("expression", markerJs), 1500);
                        checkMarkerTargetIds.add(targetId);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private void ensureBrowserAutoAttach() {
            PersistentCdpWs bSession = getOrOpenBrowserSession();
            if (bSession == null || !bSession.open || this.autoAttachEnabled) return;
            try {
                try { bSession.send("Target.setDiscoverTargets", Map.of("discover", true)); } catch (Exception ignored) {}
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("autoAttach", true);
                params.put("waitForDebuggerOnStart", true);
                params.put("flatten", true);
                bSession.send("Target.setAutoAttach", params);
                this.autoAttachEnabled = true;
            } catch (Exception ignored) {
            }
        }

        @SuppressWarnings("unchecked")
        private void onBrowserEvent(String method, Map<String, Object> msg) {
            if ("Target.targetInfoChanged".equals(method)) {
                if (msg.get("params") instanceof Map<?, ?> p && p.get("targetInfo") instanceof Map<?, ?> infoObj) {
                    Map<String, Object> info = (Map<String, Object>) infoObj;
                    String tid = LocalJson.getString(info, "targetId", "");
                    String url = LocalJson.getString(info, "url", "");
                    if (!tid.isBlank() && isLocalCheckUrl(url) && !checkMarkerTargetIds.contains(tid)) {
                        cdpEventExecutor.execute(() -> {
                            ProxyGeoProfile g = this.geo;
                            ProxyShieldService.Settings st = proxyShield != null ? proxyShield.getSettings() : new ProxyShieldService.Settings();
                            if (this.activeProtection && g != null) {
                                injectLocalCheckMarker(tid, "", g, st);
                            }
                        });
                    }
                }
                return;
            }
            if ("Target.detachedFromTarget".equals(method)) {
                if (msg.get("params") instanceof Map<?, ?> p) {
                    String sid = LocalJson.getString((Map<String, Object>) p, "sessionId", "");
                    if (!sid.isBlank()) {
                        autoAttachedSessions.remove(sid);
                        autoAttachedScriptIds.remove(sid);
                        autoAttachedTargetTypes.remove(sid);
                    }
                }
                return;
            }
            if (!"Target.attachedToTarget".equals(method)) return;
            if (!(msg.get("params") instanceof Map<?, ?> rawParams)) return;
            Map<String, Object> params = (Map<String, Object>) rawParams;
            String sessionId = LocalJson.getString(params, "sessionId", "");
            boolean waiting = Boolean.TRUE.equals(params.get("waitingForDebugger"));
            String targetId = "";
            String type = "";
            String url = "";
            if (params.get("targetInfo") instanceof Map<?, ?> infoObj) {
                Map<String, Object> info = (Map<String, Object>) infoObj;
                targetId = LocalJson.getString(info, "targetId", "");
                type = LocalJson.getString(info, "type", "");
                url = LocalJson.getString(info, "url", "");
            }
            if (sessionId.isBlank()) return;

            final String fSid = sessionId;
            final String fTargetId = targetId;
            final String fType = type;
            final String fUrl = url;
            final boolean fWaiting = waiting;
            final PersistentCdpWs bSession = this.browserSession;

            cdpEventExecutor.execute(() -> {
                try {
                    ProxyGeoProfile g = this.geo;
                    ProxyShieldService.Settings settings = proxyShield != null
                            ? proxyShield.getSettings() : new ProxyShieldService.Settings();
                    if (this.activeProtection && g != null && bSession != null && bSession.open) {
                        boolean skip = isPortalAdminUrl(fUrl)
                                || fUrl.startsWith("devtools://")
                                || fUrl.startsWith("chrome-extension://");
                        if (!skip && ("page".equals(fType) || "iframe".equals(fType))) {
                            applyOverridesOnFlattenedSession(bSession, fSid, fType, fUrl, g, settings, false, !fWaiting);
                            autoAttachedSessions.put(fSid, fTargetId);
                            autoAttachedTargetTypes.put(fSid, fType);
                        } else if (!skip && ("worker".equals(fType) || "service_worker".equals(fType))) {
                            applyWorkerOverridesOnFlattenedSession(bSession, fSid, g, settings);
                            autoAttachedSessions.put(fSid, fTargetId);
                            autoAttachedTargetTypes.put(fSid, fType);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (fWaiting && bSession != null && bSession.open) {
                        try {
                            bSession.send("Runtime.runIfWaitingForDebugger", Map.of(), fSid);
                        } catch (Exception ignored) {
                        }
                    }
                }
            });
        }

        private void applyOverridesOnFlattenedSession(
                PersistentCdpWs bSession, String sessionId, String targetType, String targetUrl,
                ProxyGeoProfile g, ProxyShieldService.Settings settings, boolean reload, boolean evaluateNow) {
            try {
                boolean needsExternalJs = needsExternalJsInjection(settings);
                boolean localCheckTab = isLocalCheckUrl(targetUrl);

                String prevScriptId = autoAttachedScriptIds.remove(sessionId);
                if (prevScriptId != null && !prevScriptId.isBlank()) {
                    try {
                        bSession.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", prevScriptId), sessionId);
                    } catch (Exception ignored) {
                    }
                }

                // Emulation-only Zero-JS: NEVER inject JS into external pages when native_engine && !fingerprintNoise
                if (needsExternalJs || localCheckTab) {
                    try { bSession.send("Page.enable", Map.of(), sessionId); } catch (Exception ignored) {}
                    String bootstrap = buildCdpBootstrapScript(g, settings, fingerprintSeed);
                    if (!bootstrap.isBlank()) {
                        try {
                            Map<String, Object> sr = bSession.send("Page.addScriptToEvaluateOnNewDocument",
                                    Map.of("source", bootstrap), sessionId);
                            if (sr != null && sr.get("result") instanceof Map<?, ?> resMap) {
                                Object ident = resMap.get("identifier");
                                if (ident != null) autoAttachedScriptIds.put(sessionId, String.valueOf(ident));
                            }
                        } catch (Exception ignored) {
                        }
                        if (evaluateNow && needsExternalJs) {
                            try { bSession.send("Runtime.evaluate", Map.of("expression", bootstrap), sessionId); } catch (Exception ignored) {}
                        }
                    }
                }

                if (settings.spoofTimezone && !g.getTimezone().isBlank()) {
                    try { bSession.send("Emulation.setTimezoneOverride", Map.of("timezoneId", g.getTimezone()), sessionId); } catch (Exception ignored) {}
                }
                if (settings.spoofLanguage && !g.getLocale().isBlank()) {
                    try { bSession.send("Emulation.setLocaleOverride", Map.of("locale", g.getLocale()), sessionId); } catch (Exception ignored) {}
                    String plainLangs = formatCdpAcceptLanguage(g);
                    boolean needsUaLang = !g.getLocale().equalsIgnoreCase(this.launchedLocale);
                    if (needsUaLang && !defaultUserAgent.isBlank()) {
                        try { bSession.send("Emulation.setUserAgentOverride", buildUserAgentOverrideParams(plainLangs), sessionId); } catch (Exception ignored) {}
                    } else if (needsUaLang) {
                        try {
                            bSession.send("Network.enable", Map.of(), sessionId);
                            bSession.send("Network.setExtraHTTPHeaders", Map.of("headers", Map.of("Accept-Language", g.getAcceptLanguage())), sessionId);
                        } catch (Exception ignored) {}
                    }
                }
                if (settings.spoofGeolocation) {
                    try {
                        bSession.send("Emulation.setGeolocationOverride", Map.of(
                                "latitude", g.getLatitude(),
                                "longitude", g.getLongitude(),
                                "accuracy", g.getAccuracyMeters()
                        ), sessionId);
                    } catch (Exception ignored) {
                    }
                }
                if ("page".equals(targetType)) {
                    try {
                        Map<String, Object> child = new LinkedHashMap<>();
                        child.put("autoAttach", true);
                        child.put("waitForDebuggerOnStart", true);
                        child.put("flatten", true);
                        bSession.send("Target.setAutoAttach", child, sessionId);
                    } catch (Exception ignored) {
                    }
                }
                if (reload) {
                    try { bSession.send("Page.reload", Map.of("ignoreCache", true), sessionId); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {
            }
        }

        private void applyWorkerOverridesOnFlattenedSession(
                PersistentCdpWs bSession, String sessionId, ProxyGeoProfile g, ProxyShieldService.Settings settings) {
            if (settings.spoofTimezone && !g.getTimezone().isBlank()) {
                try { bSession.send("Emulation.setTimezoneOverride", Map.of("timezoneId", g.getTimezone()), sessionId); } catch (Exception ignored) {}
            }
            if (settings.spoofLanguage && !g.getLocale().isBlank()) {
                try { bSession.send("Emulation.setLocaleOverride", Map.of("locale", g.getLocale()), sessionId); } catch (Exception ignored) {}
                if (!g.getLocale().equalsIgnoreCase(this.launchedLocale) && !defaultUserAgent.isBlank()) {
                    try { bSession.send("Emulation.setUserAgentOverride", buildUserAgentOverrideParams(formatCdpAcceptLanguage(g)), sessionId); } catch (Exception ignored) {}
                }
            }
        }

        private void applyOverridesToTarget(
                String targetId, String targetUrl, String wsUrl,
                ProxyGeoProfile g, ProxyShieldService.Settings settings, boolean reload) {
            try {
                PersistentCdpWs sess = activeTabSessions.get(targetId);
                if (sess == null || !sess.open) {
                    sess = new PersistentCdpWs(targetId, wsUrl, httpClient, null);
                    activeTabSessions.put(targetId, sess);
                }

                boolean needsExternalJs = needsExternalJsInjection(settings);
                boolean localCheckTab = isLocalCheckUrl(targetUrl);

                if (!sess.injectedScriptId.isBlank()) {
                    try {
                        sess.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", sess.injectedScriptId));
                    } catch (Exception ignored) {}
                    sess.injectedScriptId = "";
                }

                if (needsExternalJs || localCheckTab) {
                    try { sess.send("Page.enable", Map.of()); } catch (Exception ignored) {}
                    String bootstrap = buildCdpBootstrapScript(g, settings, fingerprintSeed);
                    if (!bootstrap.isBlank()) {
                        Map<String, Object> sr = sess.send("Page.addScriptToEvaluateOnNewDocument", Map.of("source", bootstrap));
                        if (sr != null && sr.get("result") instanceof Map<?, ?> resMap) {
                            Object ident = resMap.get("identifier");
                            if (ident != null) sess.injectedScriptId = String.valueOf(ident);
                        }
                        if (!reload && needsExternalJs) {
                            try { sess.send("Runtime.evaluate", Map.of("expression", bootstrap)); } catch (Exception ignored) {}
                        }
                    }
                }

                if (settings.spoofTimezone && !g.getTimezone().isBlank()) {
                    try { sess.send("Emulation.setTimezoneOverride", Map.of("timezoneId", g.getTimezone())); } catch (Exception ignored) {}
                }
                if (settings.spoofLanguage && !g.getLocale().isBlank()) {
                    try { sess.send("Emulation.setLocaleOverride", Map.of("locale", g.getLocale())); } catch (Exception ignored) {}
                    String plainLangs = formatCdpAcceptLanguage(g);
                    boolean needsUaLang = !g.getLocale().equalsIgnoreCase(this.launchedLocale);
                    if (needsUaLang && !defaultUserAgent.isBlank()) {
                        try { sess.send("Emulation.setUserAgentOverride", buildUserAgentOverrideParams(plainLangs)); } catch (Exception ignored) {}
                    } else if (needsUaLang) {
                        try {
                            sess.send("Network.enable", Map.of());
                            sess.send("Network.setExtraHTTPHeaders", Map.of("headers", Map.of("Accept-Language", g.getAcceptLanguage())));
                        } catch (Exception ignored) {}
                    }
                }
                if (settings.spoofGeolocation) {
                    try {
                        sess.send("Emulation.setGeolocationOverride", Map.of(
                                "latitude", g.getLatitude(),
                                "longitude", g.getLongitude(),
                                "accuracy", g.getAccuracyMeters()
                        ));
                    } catch (Exception ignored) {}
                }
                if (reload) {
                    sess.send("Page.reload", Map.of("ignoreCache", true));
                }
            } catch (Exception e) {
                PersistentCdpWs bad = activeTabSessions.remove(targetId);
                if (bad != null) bad.closeQuietly();
            }
        }

        private void fetchVersionMetadata() {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + cdpPort + "/json/version"))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    Map<String, Object> json = LocalJson.parseObject(resp.body());
                    String ua = LocalJson.getString(json, "User-Agent", "");
                    if (!ua.isBlank()) this.defaultUserAgent = ua;
                    String bf = LocalJson.getString(json, "Browser", "");
                    if (!bf.isBlank()) this.defaultBrowserVersion = bf;
                }
            } catch (Exception ignored) {
            }
        }

        private Map<String, Object> buildUserAgentOverrideParams(String acceptLanguage) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("userAgent", defaultUserAgent);
            if (acceptLanguage != null && !acceptLanguage.isBlank()) {
                params.put("acceptLanguage", acceptLanguage);
            }
            params.put("platform", isWindows() ? "Win32" : "Linux x86_64");
            params.put("userAgentMetadata", buildUserAgentMetadata());
            return params;
        }

        private Map<String, Object> buildUserAgentMetadata() {
            String fullVersion = extractChromiumVersion(defaultBrowserVersion, defaultUserAgent);
            String major = fullVersion.contains(".") ? fullVersion.substring(0, fullVersion.indexOf('.')) : fullVersion;
            String primaryBrand = "Google Chrome";
            String bLow = this.browserName != null ? this.browserName.toLowerCase(Locale.ROOT) : "";
            if (bLow.contains("brave")) primaryBrand = "Brave";
            else if (bLow.contains("edge")) primaryBrand = "Microsoft Edge";

            List<Map<String, Object>> brands = List.of(
                    Map.of("brand", "Chromium", "version", major),
                    Map.of("brand", primaryBrand, "version", major),
                    Map.of("brand", "Not=A?Brand", "version", "24")
            );
            List<Map<String, Object>> fullVersionList = List.of(
                    Map.of("brand", "Chromium", "version", fullVersion),
                    Map.of("brand", primaryBrand, "version", fullVersion),
                    Map.of("brand", "Not=A?Brand", "version", "24.0.0.0")
            );
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("brands", brands);
            meta.put("fullVersionList", fullVersionList);
            meta.put("fullVersion", fullVersion);
            meta.put("platform", isWindows() ? "Windows" : "Linux");
            meta.put("platformVersion", isWindows() ? "15.0.0" : "6.5.0");
            meta.put("architecture", "x86");
            meta.put("model", "");
            meta.put("mobile", false);
            meta.put("bitness", "64");
            meta.put("wow64", false);
            return meta;
        }

        Map<String, Object> toStatusMap(LocalProxyRelay relay, int portalPort) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("profile", profileKey);
            m.put("accountId", accountId);
            m.put("cdpPort", cdpPort);
            m.put("relayPort", relayPort);
            m.put("proxy", proxyLabel);
            m.put("browserName", browserName);
            m.put("activeProtection", activeProtection);
            m.put("cdpConnected", isCdpAlive());
            m.put("attachedTabs", attachedTabs);
            m.put("autoAttachedCount", autoAttachedSessions.size());
            m.put("fingerprintSeed", fingerprintSeed);
            m.put("failoverCount", failoverCount);
            m.put("lastFailoverAt", lastFailoverAt);
            m.put("lastFailoverMessage", lastFailoverMessage);
            m.put("lastError", lastError);
            m.put("checkUrl", buildLocalCheckUrl(portalPort, profileKey));
            m.put("geo", geo != null ? geo.toMap() : null);
            m.put("gatekeeper", gatekeeper != null ? gatekeeper.toMap() : null);
            m.put("relay", relay != null && !relay.isClosed() ? relay.getMetrics() : null);
            return m;
        }
    }

    /**
     * Short-lived CDP WebSocket session used by GoogleFlowCdpService and one-shot commands.
     */
    static final class CdpSession implements AutoCloseable {
        private final WebSocket ws;
        private final AtomicInteger nextId = new AtomicInteger(1);
        private final ConcurrentHashMap<Integer, CompletableFuture<Map<String, Object>>> sharedPending;
        private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> eventWaiters;

        private CdpSession(
                WebSocket ws,
                ConcurrentHashMap<Integer, CompletableFuture<Map<String, Object>>> sharedPending,
                ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> eventWaiters) {
            this.ws = ws;
            this.sharedPending = sharedPending;
            this.eventWaiters = eventWaiters;
        }

        static CdpSession connect(HttpClient http, String wsUrl) throws Exception {
            ConcurrentHashMap<Integer, CompletableFuture<Map<String, Object>>> map = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> events = new ConcurrentHashMap<>();
            StringBuilder frameBuf = new StringBuilder();
            WebSocket.Listener listener = new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    frameBuf.append(data);
                    if (last) {
                        String msg = frameBuf.toString();
                        frameBuf.setLength(0);
                        try {
                            Map<String, Object> parsed = LocalJson.parseObject(msg);
                            if (parsed.get("id") instanceof Number n) {
                                CompletableFuture<Map<String, Object>> fut = map.remove(n.intValue());
                                if (fut != null) fut.complete(parsed);
                            } else if (parsed.get("method") instanceof String evName) {
                                CompletableFuture<Map<String, Object>> evFut = events.remove(evName);
                                if (evFut != null) evFut.complete(parsed);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    webSocket.request(1);
                    return null;
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    map.values().forEach(f -> f.completeExceptionally(error));
                    map.clear();
                    events.values().forEach(f -> f.completeExceptionally(error));
                    events.clear();
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    Exception closedEx = new IOException("CDP closed: " + statusCode + " " + reason);
                    map.values().forEach(f -> f.completeExceptionally(closedEx));
                    map.clear();
                    events.values().forEach(f -> f.completeExceptionally(closedEx));
                    events.clear();
                    return null;
                }
            };
            WebSocket ws = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(URI.create(wsUrl), listener)
                    .get(4, TimeUnit.SECONDS);
            return new CdpSession(ws, map, events);
        }

        CompletableFuture<Map<String, Object>> expectEvent(String methodName) {
            CompletableFuture<Map<String, Object>> fut = new CompletableFuture<>();
            CompletableFuture<Map<String, Object>> prev = eventWaiters.put(methodName, fut);
            if (prev != null && !prev.isDone()) {
                prev.cancel(false);
            }
            return fut;
        }

        void clearEventWaiter(String methodName, CompletableFuture<Map<String, Object>> expected) {
            if (methodName == null) return;
            if (expected != null) {
                eventWaiters.remove(methodName, expected);
            } else {
                eventWaiters.remove(methodName);
            }
        }

        Map<String, Object> call(String method, Map<String, Object> params, long timeoutMs) throws Exception {
            int id = nextId.getAndIncrement();
            CompletableFuture<Map<String, Object>> fut = new CompletableFuture<>();
            sharedPending.put(id, fut);
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("id", id);
            req.put("method", method);
            req.put("params", params != null ? params : Map.of());
            ws.sendText(LocalJson.stringify(req), true).get(timeoutMs, TimeUnit.MILLISECONDS);
            return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(400, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                try {
                    ws.abort();
                } catch (Exception ignored2) {
                }
            }
        }
    }
}
