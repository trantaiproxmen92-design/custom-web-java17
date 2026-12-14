package com.museportal;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Khoi chay trinh duyet Chromium (Chrome/Edge/Brave) theo port va Profile co dinh
 * cho tung tai khoan Muse, tich hop Proxy (tu dong truyen TK/MK), Cookie va Antidetect sau.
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

    private final PortalConfig config;
    private final HttpClient httpClient;
    private final FreeProxyService freeProxyService;
    private final ConcurrentHashMap<Integer, Process> runningBrowsers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, LocalProxyRelay> activeRelays = new ConcurrentHashMap<>();

    public BrowserLauncherService(PortalConfig config, HttpClient httpClient, FreeProxyService freeProxyService) {
        this.config = config;
        this.httpClient = httpClient;
        this.freeProxyService = freeProxyService;
    }

    public Map<String, Object> launch(
            int port, String targetUrl, String explicitProxy, String explicitAccountId, String explicitProxyId)
            throws IOException {
        int safePort = (port >= 1024 && port <= 65535) ? port : 9222;
        String exe = findBrowserExecutable();
        if (exe == null) {
            throw new IllegalStateException("Không tìm thấy trình duyệt Chrome, Brave hoặc Edge trên máy.");
        }

        Process old = runningBrowsers.remove(safePort);
        if (old != null && old.isAlive()) {
            old.destroy();
        }
        LocalProxyRelay oldRelay = activeRelays.remove(safePort);
        if (oldRelay != null) {
            oldRelay.close();
        }

        LaunchContext ctx = resolveLaunchContext(explicitProxy, explicitAccountId, explicitProxyId);
        ProxyParts proxyParts = parseProxyParts(ctx.proxyUrl());
        String browserProxyArg = proxyParts.server();
        LocalProxyRelay relay = null;
        if (!ctx.proxyUrl().isBlank()) {
            relay = LocalProxyRelay.start(ctx.proxyUrl());
            activeRelays.put(safePort, relay);
            browserProxyArg = relay.getLocalHttpServerUrl();
        }

        String profileKey = !ctx.accountId().isEmpty()
                ? (sanitizeId(ctx.accountId()) + "-port-" + safePort)
                : ("port-" + safePort);
        Path profileDir = Paths.get("data", "browser-profiles", profileKey).toAbsolutePath();
        Path extDir = Paths.get("data", "browser-profiles", "ext-" + profileKey).toAbsolutePath();
        Files.createDirectories(profileDir);

        Map<String, Object> profileCfg = loadOrCreateProfileConfig(profileDir, profileKey, safePort, ctx.country());
        ensureAntidetectExtension(extDir, profileCfg, "", "", ctx.cookies());

        String urlToOpen = (targetUrl != null && !targetUrl.isBlank()) ? targetUrl.trim() : "https://muse.ai";

        List<String> chromeArgs = new ArrayList<>();
        chromeArgs.add("--remote-debugging-port=" + safePort);
        chromeArgs.add("--user-data-dir=" + profileDir);
        chromeArgs.add("--load-extension=" + extDir);
        chromeArgs.add("--disable-blink-features=AutomationControlled");
        chromeArgs.add("--webrtc-ip-handling-policy=disable_non_proxied_udp");
        chromeArgs.add("--force-webrtc-ip-handling-policy");
        chromeArgs.add("--no-first-run");
        chromeArgs.add("--no-default-browser-check");
        chromeArgs.add("--disable-infobars");
        chromeArgs.add("--start-maximized");
        if (!browserProxyArg.isEmpty()) {
            chromeArgs.add("--proxy-server=" + browserProxyArg);
        }
        chromeArgs.add(urlToOpen);

        StringBuilder psArgs = new StringBuilder();
        for (int i = 0; i < chromeArgs.size(); i++) {
            if (i > 0) psArgs.append(',');
            psArgs.append('\'').append(chromeArgs.get(i).replace("'", "''")).append('\'');
        }
        String psCmd = "Start-Process -FilePath '" + exe.replace("'", "''")
                + "' -ArgumentList @(" + psArgs + ") -WindowStyle Normal";

        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-WindowStyle", "Hidden", "-Command", psCmd);
        Process proc = pb.start();
        runningBrowsers.put(safePort, proc);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("port", safePort);
        res.put("profile", profileKey);
        res.put("timezone", profileCfg.get("timezone"));
        res.put("executable", exe);
        res.put("proxy", proxyParts.server().isEmpty() ? "Trực tiếp (không proxy)" : proxyParts.server());
        res.put("localRelay", relay != null ? relay.getLocalHttpServerUrl() : "");
        res.put("hasProxyAuth", !proxyParts.user().isEmpty());
        res.put("cookiesLoaded", ctx.cookies().size());
        res.put("url", urlToOpen);
        res.put("antidetect", true);
        res.put("message", "Đã mở Browser (Profile: " + profileKey + ", Port " + safePort
                + ", TZ: " + profileCfg.get("timezone")
                + (proxyParts.server().isEmpty() ? ", không proxy"
                : ", Proxy: " + proxyParts.server() + " [Auto-Auth qua " + browserProxyArg + "]")
                + ")");
        return res;
    }

    private Map<String, Object> loadOrCreateProfileConfig(
            Path profileDir, String profileKey, int port, String country) throws IOException {
        Path cfgPath = profileDir.resolve("profile.json");
        Map<String, Object> cfg = null;
        if (Files.isRegularFile(cfgPath)) {
            try {
                cfg = LocalJson.parseObject(Files.readString(cfgPath, StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }
        int seed = Math.abs(profileKey.hashCode());
        if (cfg == null) {
            cfg = new LinkedHashMap<>();
            int[] coresPool = {4, 8, 12, 16};
            int[] memPool = {8, 16, 32};
            String[][] screens = {{"1920", "1080"}, {"1600", "900"}, {"1536", "864"}, {"1440", "900"}};
            String[] webglRenderers = {
                    "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)",
                    "ANGLE (Intel, Intel(R) Iris(R) Xe Graphics Direct3D11 vs_5_0 ps_5_0, D3D11)",
                    "ANGLE (AMD, AMD Radeon RX 6600 Direct3D11 vs_5_0 ps_5_0, D3D11)"
            };
            String[] scr = screens[seed % screens.length];
            cfg.put("profileKey", profileKey);
            cfg.put("seed", (seed % 97) + 1);
            cfg.put("cores", coresPool[seed % coresPool.length]);
            cfg.put("memory", memPool[seed % memPool.length]);
            cfg.put("screenW", Integer.parseInt(scr[0]));
            cfg.put("screenH", Integer.parseInt(scr[1]));
            cfg.put("webglVendor", "Google Inc. (NVIDIA)");
            cfg.put("webglRenderer", webglRenderers[seed % webglRenderers.length]);
        }
        cfg.put("lastPort", port);
        String tz = COUNTRY_TIMEZONES.getOrDefault((country == null ? "" : country.toUpperCase()), "Asia/Ho_Chi_Minh");
        cfg.put("timezone", tz);
        Files.writeString(cfgPath, LocalJson.stringify(cfg), StandardCharsets.UTF_8);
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
                            String pid = LocalJson.getString(m, "proxy_id", "");
                            String ps = LocalJson.getString(m, "proxy_status", "");
                            if (!pid.isEmpty() && "alive".equals(ps)) {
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
                            if (!"alive".equals(LocalJson.getString(p, "status", ""))) continue;
                            String scheme = LocalJson.getString(p, "scheme", "").toLowerCase();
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
            if (rawProxyUrl.isEmpty() && freeProxyService != null) {
                rawProxyUrl = freeProxyService.getFastestAliveProxyUrl();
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

    private void ensureAntidetectExtension(
            Path extDir, Map<String, Object> cfg, String proxyUser, String proxyPass, Map<String, String> cookies)
            throws IOException {
        Files.createDirectories(extDir);
        String manifest = """
                {
                  "manifest_version": 3,
                  "name": "MusePortal Antidetect Guard",
                  "version": "1.2.0",
                  "permissions": ["webRequest", "webRequestAuthProvider", "cookies"],
                  "host_permissions": ["<all_urls>"],
                  "background": {
                    "service_worker": "bg.js"
                  },
                  "content_scripts": [
                    {
                      "matches": ["<all_urls>"],
                      "js": ["antidetect.js"],
                      "run_at": "document_start",
                      "world": "MAIN"
                    }
                  ]
                }
                """;
        String bgScript = """
                const PROXY_USER = %s;
                const PROXY_PASS = %s;
                const MUSE_COOKIES = %s;

                if (PROXY_USER) {
                  chrome.webRequest.onAuthRequired.addListener(
                    (details) => {
                      if (details.isProxy) {
                        return { authCredentials: { username: PROXY_USER, password: PROXY_PASS } };
                      }
                    },
                    { urls: ["<all_urls>"] },
                    ["blocking"]
                  );
                }

                async function syncMuseCookies() {
                  for (const [name, value] of Object.entries(MUSE_COOKIES || {})) {
                    try {
                      await chrome.cookies.set({
                        url: "https://muse.ai/",
                        domain: ".muse.ai",
                        path: "/",
                        name,
                        value: String(value),
                        secure: true
                      });
                    } catch {}
                  }
                }
                chrome.runtime.onInstalled.addListener(syncMuseCookies);
                chrome.runtime.onStartup.addListener(syncMuseCookies);
                syncMuseCookies();
                """.formatted(
                LocalJson.stringify(proxyUser == null ? "" : proxyUser),
                LocalJson.stringify(proxyPass == null ? "" : proxyPass),
                LocalJson.stringify(cookies == null ? Map.of() : cookies)
        );
        int seed = (cfg.get("seed") instanceof Number n) ? n.intValue() : 7;
        int cores = (cfg.get("cores") instanceof Number n) ? n.intValue() : 8;
        int mem = (cfg.get("memory") instanceof Number n) ? n.intValue() : 16;
        int scrW = (cfg.get("screenW") instanceof Number n) ? n.intValue() : 1920;
        int scrH = (cfg.get("screenH") instanceof Number n) ? n.intValue() : 1080;
        String tz = LocalJson.getString(cfg, "timezone", "Asia/Ho_Chi_Minh");
        String glVendor = LocalJson.getString(cfg, "webglVendor", "Google Inc. (NVIDIA)");
        String glRenderer = LocalJson.getString(cfg, "webglRenderer", "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060)");

        String script = """
                (() => {
                  try {
                    const SEED = %d;
                    const TZ = %s;
                    Object.defineProperty(navigator, 'webdriver', { get: () => false, configurable: true });
                    Object.defineProperty(navigator, 'hardwareConcurrency', { get: () => %d, configurable: true });
                    Object.defineProperty(navigator, 'deviceMemory', { get: () => %d, configurable: true });
                    Object.defineProperty(navigator, 'languages', { get: () => ['en-US', 'en', 'vi-VN'], configurable: true });

                    Object.defineProperty(screen, 'width', { get: () => %d, configurable: true });
                    Object.defineProperty(screen, 'height', { get: () => %d, configurable: true });
                    Object.defineProperty(screen, 'availWidth', { get: () => %d, configurable: true });
                    Object.defineProperty(screen, 'availHeight', { get: () => %d, configurable: true });

                    const origDTF = Intl.DateTimeFormat;
                    Intl.DateTimeFormat = function(locales, options) {
                      const opts = Object.assign({ timeZone: TZ }, options || {});
                      return new origDTF(locales, opts);
                    };
                    Intl.DateTimeFormat.prototype = origDTF.prototype;

                    const patchGL = (proto) => {
                      if (!proto || !proto.getParameter) return;
                      const orig = proto.getParameter;
                      proto.getParameter = function(p) {
                        if (p === 37445) return %s;
                        if (p === 37446) return %s;
                        return orig.call(this, p);
                      };
                    };
                    patchGL(window.WebGLRenderingContext && WebGLRenderingContext.prototype);
                    patchGL(window.WebGL2RenderingContext && WebGL2RenderingContext.prototype);

                    if (window.AudioBuffer && AudioBuffer.prototype.getChannelData) {
                      const origGetData = AudioBuffer.prototype.getChannelData;
                      AudioBuffer.prototype.getChannelData = function(...args) {
                        const data = origGetData.apply(this, args);
                        if (data && data.length > 0) {
                          data[0] = data[0] + ((SEED %% 5) * 1e-7);
                        }
                        return data;
                      };
                    }

                    const origToDataURL = HTMLCanvasElement.prototype.toDataURL;
                    HTMLCanvasElement.prototype.toDataURL = function(...args) {
                      try {
                        const ctx = this.getContext('2d');
                        if (ctx && this.width > 0 && this.height > 0) {
                          const d = ctx.getImageData(0, 0, 1, 1);
                          d.data[0] = (d.data[0] + (SEED %% 3)) %% 256;
                          ctx.putImageData(d, 0, 0);
                        }
                      } catch {}
                      return origToDataURL.apply(this, args);
                    };
                  } catch {}
                })();
                """.formatted(
                seed,
                LocalJson.stringify(tz),
                cores,
                mem,
                scrW,
                scrH,
                scrW,
                scrH - 40,
                LocalJson.stringify(glVendor),
                LocalJson.stringify(glRenderer)
        );
        Files.writeString(extDir.resolve("manifest.json"), manifest, StandardCharsets.UTF_8);
        Files.writeString(extDir.resolve("bg.js"), bgScript, StandardCharsets.UTF_8);
        Files.writeString(extDir.resolve("antidetect.js"), script, StandardCharsets.UTF_8);
    }
}
