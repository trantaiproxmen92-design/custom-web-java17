package com.museportal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Central Proxy Shield & Gatekeeper service:
 * - Persists global protection settings (Gatekeeper preset, allowed countries, max latency,
 *   WebRTC mode, Kill-Switch, Runtime Auto-Failover, Fingerprint Noise) in data/state/proxy_shield.json.
 * - Maintains a 30-minute TTL cache of deep GeoIP + RDAP + Cloudflare Edge + IP risk scans.
 * - Supports single-proxy synchronous deep scan and bounded parallel batch deep scan.
 */
public final class ProxyShieldService {
    public static final long DEFAULT_CACHE_TTL_MS = 30L * 60L * 1000L;

    public static final class ShieldBlockedException extends RuntimeException {
        public ShieldBlockedException(String message) {
            super(message);
        }
    }

    public static final class Settings {
        public String gatekeeperMode = ProxyGatekeeper.MODE_REGION_CLEAN;
        public String allowedCountries = ProxyGatekeeper.DEFAULT_ALLOWED_COUNTRIES;
        public int maxLatencyMs = ProxyGatekeeper.DEFAULT_MAX_LATENCY_MS;
        public String webrtcMode = "native_engine"; // native_engine | hard_block | relay_filter
        public boolean killSwitch = true;
        public boolean strictKillSwitch = false;
        public boolean autoFailover = true;
        public int failoverThreshold = 3;
        public boolean spoofTimezone = true;
        public boolean spoofLanguage = true;
        public boolean spoofGeolocation = true;
        public boolean fingerprintNoise = false;

        public Settings copy() {
            Settings s = new Settings();
            s.gatekeeperMode = gatekeeperMode;
            s.allowedCountries = allowedCountries;
            s.maxLatencyMs = maxLatencyMs;
            s.webrtcMode = webrtcMode;
            s.killSwitch = killSwitch;
            s.strictKillSwitch = strictKillSwitch;
            s.autoFailover = autoFailover;
            s.failoverThreshold = failoverThreshold;
            s.spoofTimezone = spoofTimezone;
            s.spoofLanguage = spoofLanguage;
            s.spoofGeolocation = spoofGeolocation;
            s.fingerprintNoise = fingerprintNoise;
            return s;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("gatekeeperMode", gatekeeperMode);
            m.put("allowedCountries", allowedCountries);
            m.put("maxLatencyMs", maxLatencyMs);
            m.put("webrtcMode", webrtcMode);
            m.put("killSwitch", killSwitch);
            m.put("strictKillSwitch", strictKillSwitch);
            m.put("autoFailover", autoFailover);
            m.put("failoverThreshold", failoverThreshold);
            m.put("spoofTimezone", spoofTimezone);
            m.put("spoofLanguage", spoofLanguage);
            m.put("spoofGeolocation", spoofGeolocation);
            m.put("fingerprintNoise", fingerprintNoise);
            return m;
        }
    }

    public record ScanRecord(
            String proxyUrl,
            boolean ok,
            String detectedProtocol,
            long latencyMs,
            ProxyGeoProfile geo,
            String error,
            long scannedAtMs
    ) {
        public boolean isFresh(long ttlMs) {
            return (System.currentTimeMillis() - scannedAtMs) <= ttlMs;
        }

        public Map<String, Object> toMap(ProxyGatekeeper.GatekeeperResult gate) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("proxyUrl", maskProxyUrl(proxyUrl));
            m.put("ok", ok);
            m.put("detectedProtocol", detectedProtocol);
            m.put("latencyMs", latencyMs);
            m.put("error", error);
            m.put("scannedAtMs", scannedAtMs);
            m.put("geo", geo != null ? geo.toMap() : null);
            if (gate != null) {
                m.put("gatekeeper", gate.toMap());
            }
            return m;
        }
    }

    @FunctionalInterface
    public interface ResolverFn {
        ProxyGeoIpResolver.ResolveOutcome resolve(String rawProxyUrl) throws IOException;
    }

    private final Path stateFile;
    private final Object stateLock = new Object();
    private final Settings settings = new Settings();
    private final ConcurrentHashMap<String, ScanRecord> scanCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> scanningKeys = new ConcurrentHashMap<>();
    private final ExecutorService scanExecutor;
    private final AtomicBoolean batchRunning = new AtomicBoolean(false);
    private final AtomicInteger batchDone = new AtomicInteger(0);
    private final AtomicInteger batchTotal = new AtomicInteger(0);
    private volatile long cacheTtlMs = DEFAULT_CACHE_TTL_MS;
    private volatile ResolverFn resolver = ProxyGeoIpResolver::resolveThroughProxy;
    private volatile Runnable onChangeCallback;

    public ProxyShieldService() {
        this(Paths.get("data", "state", "proxy_shield.json"));
    }

    public ProxyShieldService(Path stateFile) {
        this.stateFile = stateFile;
        AtomicInteger seq = new AtomicInteger(1);
        this.scanExecutor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "proxy-shield-scan-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        loadFromDisk();
        synchronized (stateLock) {
            if (stateFile != null && !Files.isRegularFile(stateFile)) {
                saveLocked();
            }
        }
    }

    public void setResolverForTest(ResolverFn fn) {
        if (fn != null) this.resolver = fn;
    }

    public void setCacheTtlMs(long ttlMs) {
        this.cacheTtlMs = Math.max(1000L, ttlMs);
    }

    public void setOnChangeCallback(Runnable cb) {
        this.onChangeCallback = cb;
    }

    public Settings getSettings() {
        synchronized (stateLock) {
            return settings.copy();
        }
    }

    public Settings updateSettings(Map<String, Object> patch) {
        if (patch == null) return getSettings();
        Settings snap;
        synchronized (stateLock) {
            if (patch.containsKey("gatekeeperMode")) {
                settings.gatekeeperMode = ProxyGatekeeper.normalizeMode(LocalJson.getString(patch, "gatekeeperMode", ""));
            }
            if (patch.containsKey("allowedCountries")) {
                settings.allowedCountries = ProxyGatekeeper.normalizeAllowedCountries(LocalJson.getString(patch, "allowedCountries", ""));
            }
            if (patch.containsKey("maxLatencyMs")) {
                int v = asInt(patch.get("maxLatencyMs"), settings.maxLatencyMs);
                settings.maxLatencyMs = Math.max(0, Math.min(30_000, v));
            }
            if (patch.containsKey("webrtcMode")) {
                settings.webrtcMode = normalizeWebRtcMode(LocalJson.getString(patch, "webrtcMode", "native_engine"));
            }
            if (patch.containsKey("killSwitch")) {
                settings.killSwitch = !Boolean.FALSE.equals(patch.get("killSwitch"));
            }
            if (patch.containsKey("strictKillSwitch")) {
                settings.strictKillSwitch = Boolean.TRUE.equals(patch.get("strictKillSwitch"));
            }
            if (patch.containsKey("autoFailover")) {
                settings.autoFailover = !Boolean.FALSE.equals(patch.get("autoFailover"));
            }
            if (patch.containsKey("failoverThreshold")) {
                int ft = asInt(patch.get("failoverThreshold"), settings.failoverThreshold);
                settings.failoverThreshold = Math.max(1, Math.min(10, ft));
            }
            if (patch.containsKey("spoofTimezone")) {
                settings.spoofTimezone = !Boolean.FALSE.equals(patch.get("spoofTimezone"));
            }
            if (patch.containsKey("spoofLanguage")) {
                settings.spoofLanguage = !Boolean.FALSE.equals(patch.get("spoofLanguage"));
            }
            if (patch.containsKey("spoofGeolocation")) {
                settings.spoofGeolocation = !Boolean.FALSE.equals(patch.get("spoofGeolocation"));
            }
            if (patch.containsKey("fingerprintNoise")) {
                settings.fingerprintNoise = Boolean.TRUE.equals(patch.get("fingerprintNoise"));
            }
            saveLocked();
            snap = settings.copy();
        }
        notifyChanged();
        return snap;
    }

    public static String normalizeWebRtcMode(String raw) {
        if (raw == null || raw.isBlank()) return "native_engine";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "hard_block", "block" -> "hard_block";
            case "relay_filter", "relay" -> "relay_filter";
            default -> "native_engine";
        };
    }

    public static String normalizeProxyKey(String rawProxyUrl) {
        if (rawProxyUrl == null) return "";
        String t = rawProxyUrl.trim();
        if (t.isEmpty()) return "";
        if (!t.contains("://")) t = "http://" + t;
        return t;
    }

    public static String maskProxyUrl(String rawProxyUrl) {
        if (rawProxyUrl == null || rawProxyUrl.isBlank()) return "";
        try {
            LocalProxyRelay.UpstreamSpec s = LocalProxyRelay.parseUpstream(rawProxyUrl);
            String auth = (s.username() != null && !s.username().isEmpty()) ? "***:***@" : "";
            return s.scheme() + "://" + auth + s.host() + ":" + s.port();
        } catch (Exception ignored) {
            return rawProxyUrl;
        }
    }

    public ScanRecord getCachedScan(String rawProxyUrl) {
        String key = normalizeProxyKey(rawProxyUrl);
        if (key.isEmpty()) return null;
        ScanRecord rec = scanCache.get(key);
        return (rec != null && rec.isFresh(cacheTtlMs)) ? rec : null;
    }

    public ProxyGatekeeper.GatekeeperResult evaluateRecord(ScanRecord rec) {
        Settings s = getSettings();
        if (rec == null) {
            return new ProxyGatekeeper.GatekeeperResult(false, s.gatekeeperMode,
                    List.of("Chưa quét sâu"), List.of("unscanned"), 0);
        }
        if (!rec.ok() || rec.geo() == null) {
            return ProxyGatekeeper.evaluateRaw(false, "", "", "", "unknown", "high",
                    List.of("proxy_dead"), rec.latencyMs(), rec.error(),
                    s.gatekeeperMode, s.allowedCountries, s.maxLatencyMs);
        }
        return ProxyGatekeeper.evaluate(rec.geo(), rec.latencyMs(),
                s.gatekeeperMode, s.allowedCountries, s.maxLatencyMs);
    }

    public String formatCookieShieldSummary(ScanRecord rec, ProxyGatekeeper.GatekeeperResult gate) {
        if (rec != null && rec.ok() && rec.geo() != null) {
            ProxyGeoProfile g = rec.geo();
            String cc = g.getCountryCode() != null && !g.getCountryCode().isBlank() ? g.getCountryCode() : "?";
            String ip = g.getIp() != null ? g.getIp() : "";
            String rdap = g.getRdapCountry() != null && !g.getRdapCountry().isBlank() ? g.getRdapCountry() : cc;
            String edge = g.getEdgeCountry() != null && !g.getEdgeCountry().isBlank() ? g.getEdgeCountry() : cc;
            String loc = g.getLocale() != null && !g.getLocale().isBlank() ? g.getLocale() : "en-US";
            int sc = gate != null ? gate.qualityScore() : 100;
            return "6/6 · " + cc + (ip.isEmpty() ? "" : " " + ip)
                    + " · RDAP:" + rdap + " · CF:" + edge + " · " + loc + " · " + sc + "/100";
        }
        int sc = gate != null ? gate.qualityScore() : 100;
        return "6/6 · Proxy Shield · " + sc + "/100";
    }

    public ScanRecord scanProxy(String rawProxyUrl, boolean forceRefresh) {
        String key = normalizeProxyKey(rawProxyUrl);
        if (key.isEmpty()) {
            return new ScanRecord("", false, "", 0, null, "Proxy URL trống", System.currentTimeMillis());
        }
        if (!forceRefresh) {
            ScanRecord cached = getCachedScan(key);
            if (cached != null) return cached;
        }
        long startMs = System.currentTimeMillis();
        ScanRecord rec;
        try {
            ProxyGeoIpResolver.ResolveOutcome out = resolver.resolve(key);
            rec = new ScanRecord(key, true, out.detectedProtocol(), out.latencyMs(),
                    out.geoProfile(), "", System.currentTimeMillis());
        } catch (Exception e) {
            long lat = Math.max(1L, System.currentTimeMillis() - startMs);
            String msg = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : e.getClass().getSimpleName();
            rec = new ScanRecord(key, false, "", lat, null, msg, System.currentTimeMillis());
        }
        scanCache.put(key, rec);
        synchronized (stateLock) {
            saveLocked();
        }
        notifyChanged();
        return rec;
    }

    public void triggerBackgroundScan(String rawProxyUrl) {
        String key = normalizeProxyKey(rawProxyUrl);
        if (key.isEmpty() || getCachedScan(key) != null) return;
        if (scanningKeys.putIfAbsent(key, Boolean.TRUE) != null) return;
        scanExecutor.submit(() -> {
            try {
                scanProxy(key, false);
            } finally {
                scanningKeys.remove(key);
            }
        });
    }

    public Map<String, Object> startBatchScan(List<String> rawProxyUrls, boolean forceRefresh) {
        List<String> targets = new ArrayList<>();
        if (rawProxyUrls != null) {
            for (String u : rawProxyUrls) {
                String k = normalizeProxyKey(u);
                if (!k.isEmpty() && !targets.contains(k)) targets.add(k);
            }
        }
        if (targets.isEmpty()) {
            return Map.of("ok", true, "started", false, "total", 0, "message", "Không có proxy nào để quét sâu.");
        }
        if (!batchRunning.compareAndSet(false, true)) {
            return Map.of("ok", true, "started", false, "running", true,
                    "done", batchDone.get(), "total", batchTotal.get(),
                    "message", "Đang chạy quét sâu Gatekeeper...");
        }
        batchDone.set(0);
        batchTotal.set(targets.size());
        Thread coordinator = new Thread(() -> {
            try {
                List<java.util.concurrent.Future<?>> futs = new ArrayList<>();
                for (String key : targets) {
                    futs.add(scanExecutor.submit(() -> {
                        try {
                            scanProxy(key, forceRefresh);
                        } finally {
                            batchDone.incrementAndGet();
                            notifyChanged();
                        }
                    }));
                }
                for (java.util.concurrent.Future<?> f : futs) {
                    try { f.get(); } catch (Exception ignored) {}
                }
            } finally {
                batchRunning.set(false);
                notifyChanged();
            }
        }, "proxy-shield-batch");
        coordinator.setDaemon(true);
        coordinator.start();
        return Map.of("ok", true, "started", true, "running", true, "done", 0, "total", targets.size(),
                "message", "Đã bắt đầu quét sâu GeoIP + RDAP + CF Edge cho " + targets.size() + " proxy.");
    }

    /**
     * Fast screening decision for auto-assigning proxies to Muse accounts:
     * - If deep-scan cache exists, enforces full ProxyGatekeeper (RDAP, CF Edge, IP Type, Countries, Latency).
     * - If not cached yet, enforces country/latency rules from basic metadata AND queues background deep scan.
     */
    public ProxyGatekeeper.GatekeeperResult evaluateForAutoAssign(
            String rawProxyUrl, String basicCountry, long basicLatencyMs) {
        Settings s = getSettings();
        if (ProxyGatekeeper.MODE_OFF.equals(s.gatekeeperMode)) {
            ScanRecord cached = getCachedScan(rawProxyUrl);
            if (cached != null) return evaluateRecord(cached);
            return ProxyGatekeeper.evaluateBasicMetadata(true, basicCountry, basicLatencyMs, "",
                    s.gatekeeperMode, s.allowedCountries, s.maxLatencyMs);
        }
        ScanRecord cached = getCachedScan(rawProxyUrl);
        if (cached != null) {
            return evaluateRecord(cached);
        }
        triggerBackgroundScan(rawProxyUrl);
        return ProxyGatekeeper.evaluateBasicMetadata(true, basicCountry, basicLatencyMs, "",
                s.gatekeeperMode, s.allowedCountries, s.maxLatencyMs);
    }

    public Map<String, Object> enrichProxyMap(Map<String, Object> proxyMap, String rawProxyUrl) {
        Map<String, Object> out = new LinkedHashMap<>(proxyMap);
        ScanRecord rec = getCachedScan(rawProxyUrl);
        if (rec != null) {
            ProxyGatekeeper.GatekeeperResult gate = evaluateRecord(rec);
            out.put("shield_scanned", true);
            out.put("shield_passed", gate.passed());
            out.put("shield_score", gate.qualityScore());
            out.put("shield_codes", gate.codes());
            out.put("shield_reasons", gate.reasons());
            out.put("shield_protocol", rec.detectedProtocol());
            out.put("shield_scanned_at", rec.scannedAtMs());
            if (rec.geo() != null) {
                out.put("shield_ip_type", rec.geo().getIpType());
                out.put("shield_risk_level", rec.geo().getRiskLevel());
                out.put("shield_risk_summary", rec.geo().getRiskSummary());
                out.put("shield_rdap_country", rec.geo().getRdapCountry());
                out.put("shield_rdap_org", rec.geo().getRdapOrg());
                out.put("shield_edge_country", rec.geo().getEdgeCountry());
                out.put("shield_timezone", rec.geo().getTimezone());
                out.put("shield_city", rec.geo().getCity());
                out.put("shield_asn", rec.geo().getAsn());
            }
        } else {
            out.put("shield_scanned", false);
        }
        return out;
    }

    public Map<String, Object> getStatusSnapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("settings", getSettings().toMap());
        m.put("cacheCount", scanCache.size());
        m.put("batchRunning", batchRunning.get());
        m.put("batchDone", batchDone.get());
        m.put("batchTotal", batchTotal.get());
        return m;
    }

    public void shutdown() {
        scanExecutor.shutdownNow();
    }

    private void notifyChanged() {
        Runnable cb = this.onChangeCallback;
        if (cb != null) {
            try { cb.run(); } catch (Exception ignored) {}
        }
    }

    @SuppressWarnings("unchecked")
    private void loadFromDisk() {
        synchronized (stateLock) {
            if (stateFile == null || !Files.isRegularFile(stateFile)) return;
            try {
                String raw = Files.readString(stateFile, StandardCharsets.UTF_8);
                if (raw == null || raw.isBlank()) return;
                Map<String, Object> root = LocalJson.parseObject(raw);
                if (root.get("settings") instanceof Map<?, ?> smRaw) {
                    Map<String, Object> sm = (Map<String, Object>) smRaw;
                    settings.gatekeeperMode = ProxyGatekeeper.normalizeMode(LocalJson.getString(sm, "gatekeeperMode", ProxyGatekeeper.MODE_REGION_CLEAN));
                    settings.allowedCountries = ProxyGatekeeper.normalizeAllowedCountries(LocalJson.getString(sm, "allowedCountries", ProxyGatekeeper.DEFAULT_ALLOWED_COUNTRIES));
                    settings.maxLatencyMs = Math.max(0, Math.min(30_000, asInt(sm.get("maxLatencyMs"), ProxyGatekeeper.DEFAULT_MAX_LATENCY_MS)));
                    settings.webrtcMode = normalizeWebRtcMode(LocalJson.getString(sm, "webrtcMode", "native_engine"));
                    settings.killSwitch = !Boolean.FALSE.equals(sm.get("killSwitch"));
                    settings.strictKillSwitch = Boolean.TRUE.equals(sm.get("strictKillSwitch"));
                    settings.autoFailover = !Boolean.FALSE.equals(sm.get("autoFailover"));
                    settings.failoverThreshold = Math.max(1, Math.min(10, asInt(sm.get("failoverThreshold"), 3)));
                    settings.spoofTimezone = !Boolean.FALSE.equals(sm.get("spoofTimezone"));
                    settings.spoofLanguage = !Boolean.FALSE.equals(sm.get("spoofLanguage"));
                    settings.spoofGeolocation = !Boolean.FALSE.equals(sm.get("spoofGeolocation"));
                    settings.fingerprintNoise = Boolean.TRUE.equals(sm.get("fingerprintNoise"));
                }
                if (root.get("scanCache") instanceof List<?> list) {
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> rmRaw)) continue;
                        Map<String, Object> rm = (Map<String, Object>) rmRaw;
                        String key = LocalJson.getString(rm, "key", "");
                        if (key.isEmpty()) continue;
                        long scannedAt = asLong(rm.get("scannedAtMs"), 0L);
                        if ((System.currentTimeMillis() - scannedAt) > cacheTtlMs) continue;
                        ProxyGeoProfile geo = rm.get("geo") instanceof Map<?, ?> gm
                                ? ProxyGeoProfile.fromMap((Map<String, Object>) gm) : null;
                        scanCache.put(key, new ScanRecord(
                                key,
                                Boolean.TRUE.equals(rm.get("ok")),
                                LocalJson.getString(rm, "detectedProtocol", ""),
                                asLong(rm.get("latencyMs"), 0L),
                                geo,
                                LocalJson.getString(rm, "error", ""),
                                scannedAt
                        ));
                    }
                }
            } catch (Exception e) {
                System.err.println("[ProxyShieldService] Loi doc state: " + e.getMessage());
            }
        }
    }

    private void saveLocked() {
        if (stateFile == null) return;
        try {
            if (stateFile.getParent() != null) Files.createDirectories(stateFile.getParent());
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("version", 1);
            root.put("settings", settings.toMap());
            List<Map<String, Object>> cacheOut = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (ScanRecord rec : scanCache.values()) {
                if ((now - rec.scannedAtMs()) > cacheTtlMs) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("key", rec.proxyUrl());
                item.put("ok", rec.ok());
                item.put("detectedProtocol", rec.detectedProtocol());
                item.put("latencyMs", rec.latencyMs());
                item.put("error", rec.error());
                item.put("scannedAtMs", rec.scannedAtMs());
                item.put("geo", rec.geo() != null ? rec.geo().toMap() : null);
                cacheOut.add(item);
            }
            root.put("scanCache", cacheOut);
            Files.writeString(stateFile, LocalJson.stringify(root), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[ProxyShieldService] Loi luu state: " + e.getMessage());
        }
    }

    private static int asInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) { try { return Integer.parseInt(s.trim()); } catch (Exception ignored) {} }
        return def;
    }

    private static long asLong(Object v, long def) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) { try { return Long.parseLong(s.trim()); } catch (Exception ignored) {} }
        return def;
    }
}
