package com.museportal;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unit & integration verification suite for the 4-layer Proxy Shield integration:
 * 1. GeoIP / RDAP / Cloudflare Edge / IP Risk / Gatekeeper presets
 * 2. ProxyShieldService persistence, 30m cache TTL, auto-assign filtering & proxy enrichment
 * 3. LocalProxyRelay Fail-Closed Kill-Switch (502), Strict Kill-Switch (503), Direct restore, Metrics & Failover trigger
 * 4. BrowserLauncherService native Default/Preferences + Local State hardening & Zero-JS / WebRTC / Seeded Noise scripts
 */
public final class ProxyShieldProtectionTest {

    public static void main(String[] args) throws Exception {
        testLocaleAndRdapParsing();
        testGatekeeperPresetsAndScoring();
        testProxyShieldPersistenceAndCache();
        testLocalProxyRelayKillSwitchAndFailover();
        testNativeProfileHardeningAndBootstrapScripts();
        testDisabledProxyExcludedFromAutoSelection();
        System.out.println("ALL_PROXY_SHIELD_TESTS_PASSED");
    }

    private static void testDisabledProxyExcludedFromAutoSelection() {
        Map<String, Object> fastDisabled = new LinkedHashMap<>();
        fastDisabled.put("id", "prx_off");
        fastDisabled.put("status", "alive");
        fastDisabled.put("scheme", "http");
        fastDisabled.put("latency_ms", 15);
        fastDisabled.put("enabled", false);

        Map<String, Object> slowerEnabled = new LinkedHashMap<>();
        slowerEnabled.put("id", "prx_on");
        slowerEnabled.put("status", "alive");
        slowerEnabled.put("scheme", "http");
        slowerEnabled.put("latency_ms", 140);
        slowerEnabled.put("enabled", true);

        if (MuseApiProxy.isProxyEnabled(fastDisabled) || !MuseApiProxy.isProxyEnabled(slowerEnabled)) {
            throw new AssertionError("isProxyEnabled check failed");
        }
        Map<String, Object> picked = MuseApiProxy.findLowestLatencyAliveProxy(
                List.of(fastDisabled, slowerEnabled), false, java.util.Set.of());
        if (picked == null || !"prx_on".equals(picked.get("id"))) {
            throw new AssertionError("Expected enabled proxy prx_on to be chosen over disabled fast proxy, got: " + picked);
        }
        Map<String, Object> none = MuseApiProxy.findLowestLatencyAliveProxy(
                List.of(fastDisabled), false, java.util.Set.of());
        if (none != null) {
            throw new AssertionError("Disabled proxy must NEVER be selected: " + none);
        }
    }

    private static ProxyGeoProfile makeGeo(
            String ip, String cc, String rdapCc, String edgeCc, String ipType, String riskLevel, List<String> flags) {
        ProxyLocaleMapper.LocaleSpec loc = ProxyLocaleMapper.forCountry(cc);
        return new ProxyGeoProfile(
                ip, cc, cc, "CA", "Los Angeles", "Example ISP",
                "America/Los_Angeles", -28800, 34.0522, -118.2437, 34.05, -118.24, 35.0,
                loc.primaryLocale(), loc.languages(), loc.acceptLanguage(),
                "test", Instant.now().toString(), false,
                "AS7922", "Comcast", ipType, riskLevel, flags,
                "Summary", rdapCc, "Example Org", edgeCc
        );
    }

    private static void testLocaleAndRdapParsing() {
        var us = ProxyLocaleMapper.forCountry("US");
        if (!"en-US".equals(us.primaryLocale()) || !us.acceptLanguage().startsWith("en-US")) {
            throw new AssertionError("Unexpected US locale spec: " + us);
        }

        // RDAP JSON with VN country in vCard adr (classic VN-owned IP announced as US)
        String rdapJson = """
                {
                  "country": "",
                  "entities": [
                    {
                      "roles": ["registrant"],
                      "vcardArray": ["vcard", [
                        ["fn", {}, "text", "FPT Telecom Company"],
                        ["adr", {}, "text", ["", "", "Cau Giay", "Hanoi", "", "", "Vietnam"]]
                      ]]
                    }
                  ]
                }
                """;
        var rdap = ProxyGeoIpResolver.parseRdapRegistrant(LocalJson.parseObject(rdapJson));
        if (!"VN".equals(rdap.countryCode()) || !rdap.registrantSummary().contains("FPT")) {
            throw new AssertionError("Expected RDAP VN extraction, got: " + rdap);
        }

        var risk = ProxyGeoIpResolver.classifyIpRisk(
                "Amazon AWS", "AWS", "AS1234", Boolean.TRUE, Boolean.FALSE, Boolean.FALSE, "US", "VN", "VN");
        if (!"high".equals(risk.riskLevel())
                || !risk.flags().contains("rdap_vn_registrant")
                || !risk.flags().contains("rdap_country_mismatch")
                || !risk.flags().contains("edge_country_mismatch")) {
            throw new AssertionError("Expected high risk flags for VN RDAP/Edge spoofed US IP, got: " + risk);
        }
    }

    private static void testGatekeeperPresetsAndScoring() {
        // 1. Clean US residential
        ProxyGeoProfile cleanRes = makeGeo("73.15.20.1", "US", "US", "US", "residential", "low", List.of());
        var gResRegion = ProxyGatekeeper.evaluate(cleanRes, 320, ProxyGatekeeper.MODE_REGION_CLEAN, "US,CA", 3500);
        var gResStrict = ProxyGatekeeper.evaluate(cleanRes, 320, ProxyGatekeeper.MODE_STRICT_RESIDENTIAL, "US,CA", 3500);
        if (!gResRegion.passed() || !gResStrict.passed() || gResRegion.qualityScore() < 95) {
            throw new AssertionError("Clean US residential must pass both presets: " + gResRegion + " / " + gResStrict);
        }

        // 2. Clean US hosting/datacenter -> passes region_clean, blocked in strict_residential
        ProxyGeoProfile cleanHost = makeGeo("104.20.10.2", "US", "US", "US", "hosting", "medium", List.of("datacenter_hosting"));
        var gHostRegion = ProxyGatekeeper.evaluate(cleanHost, 280, ProxyGatekeeper.MODE_REGION_CLEAN, "US,CA", 3500);
        var gHostStrict = ProxyGatekeeper.evaluate(cleanHost, 280, ProxyGatekeeper.MODE_STRICT_RESIDENTIAL, "US,CA", 3500);
        if (!gHostRegion.passed() || gHostStrict.passed()) {
            throw new AssertionError("Clean US hosting should pass region_clean and fail strict_residential: " + gHostRegion + " / " + gHostStrict);
        }

        // 3. Spoofed US IP with RDAP=VN -> blocked in region_clean
        ProxyGeoProfile spoofedVn = makeGeo("166.0.152.91", "US", "VN", "US", "hosting", "high", List.of("rdap_vn_registrant", "rdap_country_mismatch"));
        var gSpoof = ProxyGatekeeper.evaluate(spoofedVn, 400, ProxyGatekeeper.MODE_REGION_CLEAN, "US,CA", 3500);
        if (gSpoof.passed() || !gSpoof.codes().contains("rdap_vn")) {
            throw new AssertionError("RDAP=VN spoofed IP MUST be blocked in region_clean: " + gSpoof);
        }

        // 4. CF Edge mismatch -> blocked
        ProxyGeoProfile edgeMismatch = makeGeo("23.82.138.110", "US", "US", "SG", "residential", "medium", List.of("edge_country_mismatch"));
        var gEdge = ProxyGatekeeper.evaluate(edgeMismatch, 350, ProxyGatekeeper.MODE_REGION_CLEAN, "US,CA", 3500);
        if (gEdge.passed() || !gEdge.codes().contains("edge_mismatch")) {
            throw new AssertionError("CF Edge mismatch MUST be blocked: " + gEdge);
        }

        // 5. High latency -> blocked
        var gSlow = ProxyGatekeeper.evaluate(cleanRes, 4800, ProxyGatekeeper.MODE_REGION_CLEAN, "US,CA", 3500);
        if (gSlow.passed() || !gSlow.codes().contains("high_latency")) {
            throw new AssertionError("High latency MUST be blocked: " + gSlow);
        }

        // 6. Disallowed country (DE when US,CA) -> blocked
        ProxyGeoProfile deRes = makeGeo("85.10.20.30", "DE", "DE", "DE", "residential", "low", List.of());
        var gDe = ProxyGatekeeper.evaluate(deRes, 250, ProxyGatekeeper.MODE_REGION_CLEAN, "US,CA", 3500);
        if (gDe.passed() || !gDe.codes().contains("country_not_allowed")) {
            throw new AssertionError("Disallowed country DE MUST be blocked for US,CA: " + gDe);
        }

        // 7. Mode OFF -> passes even dirty proxy
        var gOff = ProxyGatekeeper.evaluate(spoofedVn, 4800, ProxyGatekeeper.MODE_OFF, "US,CA", 3500);
        if (!gOff.passed()) {
            throw new AssertionError("Mode OFF must pass all alive proxies: " + gOff);
        }
    }

    private static void testProxyShieldPersistenceAndCache() throws Exception {
        Path tmpDir = Files.createTempDirectory("proxy-shield-state-test");
        Path stateFile = tmpDir.resolve("proxy_shield.json");

        ProxyShieldService svc = new ProxyShieldService(stateFile);
        svc.updateSettings(Map.of(
                "gatekeeperMode", "strict_residential",
                "allowedCountries", "US, CA, GB",
                "maxLatencyMs", 2800,
                "webrtcMode", "relay_filter",
                "killSwitch", true,
                "strictKillSwitch", true,
                "autoFailover", true,
                "failoverThreshold", 4,
                "fingerprintNoise", true
        ));

        AtomicInteger calls = new AtomicInteger(0);
        svc.setResolverForTest(rawUrl -> {
            calls.incrementAndGet();
            ProxyGeoProfile g = rawUrl.contains("dirty")
                    ? makeGeo("1.2.3.4", "US", "VN", "US", "hosting", "high", List.of("rdap_vietnam"))
                    : makeGeo("73.15.20.1", "US", "US", "US", "residential", "low", List.of());
            return new ProxyGeoIpResolver.ResolveOutcome(g, "HTTP", 210L);
        });

        String cleanUrl = "http://clean.example:8080";
        String dirtyUrl = "http://dirty.example:8080";
        svc.scanProxy(cleanUrl, false);
        svc.scanProxy(cleanUrl, false); // should hit 30m cache!
        if (calls.get() != 1) {
            throw new AssertionError("Expected 1 resolver call due to 30m cache, got " + calls.get());
        }
        svc.scanProxy(cleanUrl, true); // force refresh
        if (calls.get() != 2) {
            throw new AssertionError("Expected 2 resolver calls after force refresh, got " + calls.get());
        }
        svc.scanProxy(dirtyUrl, false);

        // Reload from disk into a fresh service instance
        ProxyShieldService reloaded = new ProxyShieldService(stateFile);
        ProxyShieldService.Settings rs = reloaded.getSettings();
        if (!"strict_residential".equals(rs.gatekeeperMode)
                || !"US,CA,GB".equals(rs.allowedCountries)
                || rs.maxLatencyMs != 2800
                || !"relay_filter".equals(rs.webrtcMode)
                || !rs.strictKillSwitch
                || rs.failoverThreshold != 4
                || !rs.fingerprintNoise) {
            throw new AssertionError("Settings did not persist/reload accurately: " + rs.toMap());
        }

        var evalClean = reloaded.evaluateForAutoAssign(cleanUrl, "US", 210);
        var evalDirty = reloaded.evaluateForAutoAssign(dirtyUrl, "US", 210);
        if (!evalClean.passed() || evalDirty.passed()) {
            throw new AssertionError("Expected clean pass & dirty block from reloaded cache: " + evalClean + " / " + evalDirty);
        }

        Map<String, Object> enriched = reloaded.enrichProxyMap(Map.of("id", "prx_1", "status", "alive"), dirtyUrl);
        if (!Boolean.TRUE.equals(enriched.get("shield_scanned"))
                || !Boolean.FALSE.equals(enriched.get("shield_passed"))
                || !"VN".equals(enriched.get("shield_rdap_country"))) {
            throw new AssertionError("enrichProxyMap missing expected shield fields: " + enriched);
        }
        svc.shutdown();
        reloaded.shutdown();
    }

    private static void testLocalProxyRelayKillSwitchAndFailover() throws Exception {
        // Reserve an unused loopback port and close it immediately so upstream connect fails deterministically
        int deadPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            deadPort = tmp.getLocalPort();
        }

        CountDownLatch failoverFired = new CountDownLatch(1);
        AtomicInteger seenFailCount = new AtomicInteger(0);

        try (LocalProxyRelay relay = LocalProxyRelay.start("http://127.0.0.1:" + deadPort)) {
            relay.updateShieldPolicy(true, false, true, 3);
            relay.setUpstreamFailureListener((fails, err) -> {
                seenFailCount.set(fails);
                failoverFired.countDown();
            });

            // 1. Trigger 3 consecutive failures while active -> MUST return 502 [Kill-Switch], NEVER DIRECT!
            for (int i = 0; i < 3; i++) {
                try (Socket client = new Socket("127.0.0.1", relay.getLocalPort())) {
                    client.setSoTimeout(3000);
                    client.getOutputStream().write("CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    client.getOutputStream().flush();
                    String resp = new String(client.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                    if (!resp.startsWith("HTTP/1.1 502") || !resp.contains("[Kill-Switch]")) {
                        throw new AssertionError("Expected Fail-Closed 502 [Kill-Switch], got: " + resp);
                    }
                }
            }
            if (!failoverFired.await(3, TimeUnit.SECONDS) || seenFailCount.get() < 3) {
                throw new AssertionError("Expected Runtime Auto-Failover callback at >= 3 failures, got: " + seenFailCount.get());
            }
            if (relay.getBlockedByKillSwitch() < 3) {
                throw new AssertionError("Expected blockedByKillSwitch >= 3, got: " + relay.getBlockedByKillSwitch());
            }

            // 2. Deactivate with strictKillSwitch=true -> non-loopback MUST return 503 [Strict Kill-Switch]
            relay.updateShieldPolicy(true, true, true, 3);
            relay.setActive(false);
            try (Socket client = new Socket("127.0.0.1", relay.getLocalPort())) {
                client.setSoTimeout(3000);
                client.getOutputStream().write("CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                client.getOutputStream().flush();
                String resp = new String(client.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                if (!resp.startsWith("HTTP/1.1 503") || !resp.contains("[Strict Kill-Switch]")) {
                    throw new AssertionError("Expected 503 [Strict Kill-Switch] when proxy OFF & strict=true, got: " + resp);
                }
            }

            // 3. Deactivate with strictKillSwitch=false -> DIRECT pass-through works cleanly (clean restore)
            relay.updateShieldPolicy(true, false, true, 3);
            try (ServerSocket directOrigin = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                int originPort = directOrigin.getLocalPort();
                Thread originThread = new Thread(() -> {
                    try (Socket s = directOrigin.accept()) {
                        s.getInputStream().readNBytes(4);
                        OutputStream out = s.getOutputStream();
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\nDIRECT_OK".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                    } catch (Exception ignored) {
                    }
                }, "test-direct-origin");
                originThread.setDaemon(true);
                originThread.start();

                try (Socket client = new Socket("127.0.0.1", relay.getLocalPort())) {
                    client.setSoTimeout(3000);
                    String req = "GET http://127.0.0.1:" + originPort + "/ping HTTP/1.1\r\nHost: 127.0.0.1:" + originPort + "\r\n\r\n";
                    client.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
                    client.getOutputStream().flush();
                    String resp = new String(client.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                    if (!resp.contains("DIRECT_OK")) {
                        throw new AssertionError("Expected clean DIRECT pass-through when proxy OFF & strict=false, got: " + resp);
                    }
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void testNativeProfileHardeningAndBootstrapScripts() throws Exception {
        Path profileDir = Files.createTempDirectory("muse-profile-harden-test");
        // Seed Local State with os_crypt to ensure atomic write preserves existing keys
        Map<String, Object> seedLs = new LinkedHashMap<>();
        seedLs.put("os_crypt", Map.of("encrypted_key", "PRESERVE_THIS_KEY_12345"));
        Files.writeString(profileDir.resolve("Local State"), LocalJson.stringify(seedLs), StandardCharsets.UTF_8);

        ProxyGeoProfile usGeo = makeGeo("73.15.20.1", "US", "US", "US", "residential", "low", List.of());
        BrowserLauncherService.ensureProfilePreferences(profileDir, usGeo);

        Map<String, Object> prefs = LocalJson.parseObject(
                Files.readString(profileDir.resolve("Default").resolve("Preferences"), StandardCharsets.UTF_8));
        Map<String, Object> webrtc = (Map<String, Object>) prefs.get("webrtc");
        Map<String, Object> intl = (Map<String, Object>) prefs.get("intl");
        Map<String, Object> spell = (Map<String, Object>) prefs.get("spellcheck");
        Map<String, Object> net = (Map<String, Object>) prefs.get("net");
        if (!"disable_non_proxied_udp".equals(webrtc.get("ip_handling_policy"))
                || !Boolean.FALSE.equals(webrtc.get("multiple_routes_enabled"))
                || !Integer.valueOf(2).equals(net.get("network_prediction_options"))
                || !"en-US,en".equals(intl.get("accept_languages"))
                || !"en-US".equals(spell.get("dictionary"))) {
            throw new AssertionError("Default/Preferences hardening mismatch: " + prefs);
        }

        Map<String, Object> ls = LocalJson.parseObject(
                Files.readString(profileDir.resolve("Local State"), StandardCharsets.UTF_8));
        Map<String, Object> osCrypt = (Map<String, Object>) ls.get("os_crypt");
        Map<String, Object> doh = (Map<String, Object>) ls.get("dns_over_https");
        Map<String, Object> lsIntl = (Map<String, Object>) ls.get("intl");
        if (osCrypt == null || !"PRESERVE_THIS_KEY_12345".equals(osCrypt.get("encrypted_key"))
                || !"off".equals(doh.get("mode"))
                || !"en-US".equals(lsIntl.get("app_locale"))) {
            throw new AssertionError("Local State hardening or os_crypt preservation failed: " + ls);
        }

        // Verify Zero-JS vs hard_block vs relay_filter vs Seeded Fingerprint Noise
        ProxyShieldService.Settings nativeCfg = new ProxyShieldService.Settings();
        if (BrowserLauncherService.needsExternalJsInjection(nativeCfg)) {
            throw new AssertionError("Default native_engine + !fingerprintNoise must be Zero-JS!");
        }
        String zeroJs = BrowserLauncherService.buildCdpBootstrapScript(usGeo, nativeCfg, "seed1234");
        if (!zeroJs.contains("__PROXY_SHIELD_CDP_ACTIVE__")
                || zeroJs.contains("RTCPeerConnection")
                || zeroJs.contains("CanvasRenderingContext2D")) {
            throw new AssertionError("Zero-JS script leaked unexpected hooks: " + zeroJs);
        }

        ProxyShieldService.Settings hardCfg = new ProxyShieldService.Settings();
        hardCfg.webrtcMode = "hard_block";
        String hardJs = BrowserLauncherService.buildCdpBootstrapScript(usGeo, hardCfg, "seed1234");
        if (!BrowserLauncherService.needsExternalJsInjection(hardCfg) || !hardJs.contains("RTCPeerConnection")) {
            throw new AssertionError("hard_block must override RTCPeerConnection");
        }

        ProxyShieldService.Settings relayCfg = new ProxyShieldService.Settings();
        relayCfg.webrtcMode = "relay_filter";
        String relayJs = BrowserLauncherService.buildCdpBootstrapScript(usGeo, relayCfg, "seed1234");
        if (!relayJs.contains("iceTransportPolicy") || !relayJs.contains("typ relay")) {
            throw new AssertionError("relay_filter must enforce iceTransportPolicy=relay");
        }

        ProxyShieldService.Settings noiseCfg = new ProxyShieldService.Settings();
        noiseCfg.fingerprintNoise = true;
        String noiseJs = BrowserLauncherService.buildCdpBootstrapScript(usGeo, noiseCfg, "abcd1234");
        if (!BrowserLauncherService.needsExternalJsInjection(noiseCfg)
                || !noiseJs.contains("CanvasRenderingContext2D")
                || !noiseJs.contains("WebGLRenderingContext")
                || !noiseJs.contains("AudioBuffer")
                || !noiseJs.contains("getBoundingClientRect")
                || !noiseJs.contains("abcd1234")) {
            throw new AssertionError("Seeded Fingerprint Noise script missing expected blocks");
        }

        // Verify local check URL detection (manual new tab to 127.0.0.1:8080/proxy-check gets marker, external sites get Zero-JS)
        if (!BrowserLauncherService.isLocalCheckUrl("http://127.0.0.1:8080/proxy-check")
                || !BrowserLauncherService.isLocalCheckUrl("http://localhost:8080/proxy-check?profile=acc1")
                || BrowserLauncherService.isLocalCheckUrl("https://muse.ai/proxy-check")
                || BrowserLauncherService.isLocalCheckUrl("https://google.com/")) {
            throw new AssertionError("isLocalCheckUrl classification failed");
        }

        // Verify ProxyShieldService writes initial state file on startup (for Python bridge) + formats 6/6 cookie summary
        Path startupState = Files.createTempDirectory("muse-shield-init").resolve("proxy_shield.json");
        ProxyShieldService initSvc = new ProxyShieldService(startupState);
        if (!Files.isRegularFile(startupState)) {
            throw new AssertionError("ProxyShieldService must create proxy_shield.json on startup for Python bridge");
        }
        ProxyShieldService.ScanRecord rec = new ProxyShieldService.ScanRecord(
                "http://1.2.3.4:8080", true, "http", 220, usGeo, "", System.currentTimeMillis());
        ProxyGatekeeper.GatekeeperResult gate = initSvc.evaluateRecord(rec);
        String summary = initSvc.formatCookieShieldSummary(rec, gate);
        if (!summary.contains("6/6") || !summary.contains("RDAP:US") || !summary.contains("CF:US") || !summary.contains("en-US")) {
            throw new AssertionError("Unexpected formatCookieShieldSummary: " + summary);
        }
    }
}
