package com.museportal;

import java.util.List;
import java.util.Map;

/**
 * Kiem thu nhanh LocalJson va PortalConfig khong can thu vien ngoai.
 */
public final class SelfTest {
    public static void main(String[] args) throws Exception {
        // 1. Test JSON parse & stringify
        String sample = "{\"ok\":true,\"count\":3,\"text\":\"Xin chào Việt Nam\\nDòng 2\",\"items\":[1,2,\"ba\"]}";
        Map<String, Object> parsed = LocalJson.parseObject(sample);
        if (!Boolean.TRUE.equals(parsed.get("ok"))) {
            throw new AssertionError("Expected ok=true");
        }
        if (!Integer.valueOf(3).equals(parsed.get("count"))) {
            throw new AssertionError("Expected count=3");
        }
        String text = LocalJson.getString(parsed, "text", "");
        if (!text.contains("Xin chào Việt Nam\nDòng 2")) {
            throw new AssertionError("Unexpected text: " + text);
        }
        @SuppressWarnings("unchecked")
        List<Object> items = (List<Object>) parsed.get("items");
        if (items.size() != 3 || !"ba".equals(items.get(2))) {
            throw new AssertionError("Unexpected items: " + items);
        }

        String serialized = LocalJson.stringify(parsed);
        Map<String, Object> roundTrip = LocalJson.parseObject(serialized);
        if (!"ba".equals(((List<?>) roundTrip.get("items")).get(2))) {
            throw new AssertionError("Round-trip failed");
        }

        // 2. Test PortalConfig defaults
        PortalConfig cfg = PortalConfig.load();
        if (cfg.getPort() <= 0 || cfg.getPythonPort() <= 0) {
            throw new AssertionError("Invalid port configuration");
        }

        // 3. Test CharacterVaultService normalizeTag & upsert/list/delete in temp dir
        if (!"@tam".equals(CharacterVaultService.normalizeTag("Tâm"))) {
            throw new AssertionError("Tag normalization failed");
        }
        java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("char-vault-test");
        CharacterVaultService vault = new CharacterVaultService(tempDir);
        var saved = vault.upsert(Map.of(
                "name", "Tâm",
                "tag", "@tam",
                "category", "Nhân vật",
                "group", "Phim ngắn",
                "description", "Tâm 32 tuổi"
        ));
        if (!Boolean.TRUE.equals(saved.get("ok"))) {
            throw new AssertionError("Character upsert failed");
        }
        var listed = vault.list("Phim ngắn", "", "@tam");
        if (!Integer.valueOf(1).equals(listed.get("total"))) {
            throw new AssertionError("Expected 1 character in vault");
        }

        // 4. Test ScriptStudioService SRT generation
        ScriptStudioService studio = new ScriptStudioService(cfg, null, vault);
        String srt = studio.generateSrt(Map.of(
                "scenes", List.of(Map.of("subtitle", "Xin chào Sài Gòn"))
        ));
        if (!srt.contains("00:00:00,000 --> 00:00:10,000") || !srt.contains("Xin chào Sài Gòn")) {
            throw new AssertionError("SRT generation failed: " + srt);
        }

        // 5. Test SkillKnowledgeService against temp skill dir and temp history
        java.nio.file.Path skillTempDir = java.nio.file.Files.createTempDirectory("knw-skills");
        java.nio.file.Files.writeString(skillTempDir.resolve("comparison-video.md"), "# Comparison Video\nSample skill guide.\n", java.nio.charset.StandardCharsets.UTF_8);
        java.nio.file.Path histTemp = java.nio.file.Files.createTempFile("knw-hist", ".json");
        SkillKnowledgeService knw = new SkillKnowledgeService(skillTempDir, histTemp);
        var skillsRes = knw.listSkills();
        @SuppressWarnings("unchecked")
        List<Object> skillList = (List<Object>) skillsRes.get("skills");
        if (skillList == null || skillList.isEmpty()) {
            throw new AssertionError("Expected skills in skillTempDir");
        }
        var payload = knw.buildChatPayload(List.of("comparison-video.md"), "So sánh Java 17 và Python", "", true);
        if (!Boolean.TRUE.equals(payload.get("stream"))) {
            throw new AssertionError("Expected stream=true in knowledge payload");
        }

        // 6. Test MuseApiProxy.supportsCapability for video vs creative accounts
        Map<String, Object> videoOnlyAcc = Map.of("supported_models", List.of("video"));
        Map<String, Object> creativeAcc = Map.of("supported_models", List.of("chat", "image", "speech"));
        if (!MuseApiProxy.supportsCapability(videoOnlyAcc, "video")
                || MuseApiProxy.supportsCapability(videoOnlyAcc, "chat")
                || MuseApiProxy.supportsCapability(videoOnlyAcc, "image")) {
            throw new AssertionError("Video-only account should only support video");
        }
        if (MuseApiProxy.supportsCapability(creativeAcc, "video")
                || !MuseApiProxy.supportsCapability(creativeAcc, "chat")
                || !MuseApiProxy.supportsCapability(creativeAcc, "image")) {
            throw new AssertionError("Creative account should support chat/image and NOT video");
        }

        // 7. Test BatchStudioService resolution dimensions
        int[] d1080v = BatchStudioService.resolveDimensions("9:16", "1080p");
        int[] d720h = BatchStudioService.resolveDimensions("16:9", "720p");
        int[] d1440s = BatchStudioService.resolveDimensions("1:1", "1440p");
        if (d1080v[0] != 1080 || d1080v[1] != 1920) {
            throw new AssertionError("Expected 1080x1920 for 9:16 1080p");
        }
        if (d720h[0] != 1280 || d720h[1] != 720) {
            throw new AssertionError("Expected 1280x720 for 16:9 720p");
        }
        if (d1440s[0] != 1440 || d1440s[1] != 1440) {
            throw new AssertionError("Expected 1440x1440 for 1:1 1440p");
        }

        // 8. Test Affiliate CSV, SRT, and ZIP export
        String csvSample = new String(BatchStudioService.buildSampleCsv(), java.nio.charset.StandardCharsets.UTF_8);
        if (!csvSample.contains("Link Affiliate") || !csvSample.contains("Gia Sale")) {
            throw new AssertionError("Sample CSV missing Affiliate headers");
        }
        String affSrt = BatchStudioService.buildSrtFromScenes(List.of(
                Map.of("durationSec", 4.5, "subtitle", "Bấm giỏ hàng góc trái ngay")
        ));
        if (!affSrt.contains("00:00:00,000 --> 00:00:04,500") || !affSrt.contains("Bấm giỏ hàng góc trái ngay")) {
            throw new AssertionError("Affiliate SRT failed: " + affSrt);
        }
        BatchStudioService batchSvc = new BatchStudioService(cfg, null, vault, studio);
        byte[] zipBytes = batchSvc.exportAffiliateZip(Map.of("items", List.of(
                Map.of("name", "Sản phẩm A", "affiliateLink", "https://shope.ee/a", "salePrice", "199k")
        )));
        if (zipBytes == null || zipBytes.length < 50) {
            throw new AssertionError("Affiliate ZIP export returned empty bytes");
        }

        // 9. Test AffiliatePresetCatalog (39 built-in formats across 3 groups) & AffiliateStudioService
        AffiliatePresetCatalog presetCatalog = new AffiliatePresetCatalog();
        var allPresets = presetCatalog.listAllFormats();
        if (allPresets.size() < 39) {
            throw new AssertionError("Expected >= 39 Affiliate presets, got " + allPresets.size());
        }
        AffiliateStudioService affStudio = new AffiliateStudioService(cfg, null, studio, () -> "");
        byte[] studioZip = affStudio.exportJobsZip(Map.of());
        if (studioZip == null || studioZip.length < 20) {
            throw new AssertionError("AffiliateStudioService ZIP failed");
        }

        // 10. Test LocalProxyRelay for HTTP Basic CONNECT and SOCKS5 RFC 1929 auth
        testHttpProxyRelay();
        testSocks5ProxyRelay();

        // 11. Test FreeProxyService local JSON array + TXT parsing (pure in-memory)
        testFreeProxyLocalLoad();

        System.out.println("ALL_SELF_TESTS_PASSED");
    }

    private static void testFreeProxyLocalLoad() {
        String sampleArrayJson = """
                [
                  {"ip_address": "116.212.140.129", "port": 8080, "protocols": ["HTTP", "HTTPS"], "country_code": "KH"},
                  {"ip_address": "203.189.151.98", "port": 1080, "protocols": ["SOCKS5"], "country_code": "KH"}
                ]
                """;
        String sampleTxt = "http://1.2.3.4:8080\nsocks5://5.6.7.8:1080\n";
        var listJson = FreeProxyService.parseLocalFile("proxy5.json", sampleArrayJson);
        var listTxt = FreeProxyService.parseLocalFile("extra.txt", sampleTxt);
        if (listJson.size() != 3 || listTxt.size() != 2) {
            throw new AssertionError("Expected 3 JSON + 2 TXT proxies, got " + listJson.size() + " + " + listTxt.size());
        }
        if (!FreeProxyService.isValidMuseSessionProbe(401, "{\"error\":\"Authentication required\"}")
                || !FreeProxyService.isValidMuseSessionProbe(200, "{\"status\":\"assigned\"}")
                || FreeProxyService.isValidMuseSessionProbe(403, "<html>Just a moment</html>")
                || FreeProxyService.isValidMuseSessionProbe(502, "")) {
            throw new AssertionError("FreeProxyService.isValidMuseSessionProbe contract failed");
        }
    }

    private static void testHttpProxyRelay() throws Exception {
        try (java.net.ServerSocket mockUpstream = new java.net.ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress())) {
            int upPort = mockUpstream.getLocalPort();
            java.util.concurrent.CompletableFuture<String> seenHeader = new java.util.concurrent.CompletableFuture<>();
            Thread t = new Thread(() -> {
                try (java.net.Socket s = mockUpstream.accept()) {
                    java.io.ByteArrayOutputStream reqBuf = new java.io.ByteArrayOutputStream();
                    int b;
                    while ((b = s.getInputStream().read()) != -1) {
                        reqBuf.write(b);
                        byte[] arr = reqBuf.toByteArray();
                        int n = arr.length;
                        if (n >= 4 && arr[n - 4] == '\r' && arr[n - 3] == '\n' && arr[n - 2] == '\r' && arr[n - 1] == '\n') {
                            break;
                        }
                    }
                    seenHeader.complete(reqBuf.toString(java.nio.charset.StandardCharsets.ISO_8859_1));
                    s.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\nPING".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    s.getOutputStream().flush();
                } catch (Exception e) {
                    seenHeader.completeExceptionally(e);
                }
            }, "test-http-up");
            t.setDaemon(true);
            t.start();

            try (LocalProxyRelay relay = LocalProxyRelay.start("http://u1:p%401@127.0.0.1:" + upPort);
                 java.net.Socket client = new java.net.Socket("127.0.0.1", relay.getLocalPort())) {
                client.setSoTimeout(3000);
                client.getOutputStream().write("CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                client.getOutputStream().flush();
                String resp = new String(client.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
                String upHdr = seenHeader.get(3, java.util.concurrent.TimeUnit.SECONDS);
                String expectedB64 = java.util.Base64.getEncoder().encodeToString("u1:p@1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (!upHdr.contains("Proxy-Authorization: Basic " + expectedB64)) {
                    throw new AssertionError("Missing Proxy-Authorization in upstream header: " + upHdr);
                }
                if (!resp.contains("200 Connection Established") || !resp.endsWith("PING")) {
                    throw new AssertionError("Unexpected relay response: " + resp);
                }
            }
        }
    }

    private static void testSocks5ProxyRelay() throws Exception {
        try (java.net.ServerSocket mockSocks = new java.net.ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress())) {
            int socksPort = mockSocks.getLocalPort();
            java.util.concurrent.CompletableFuture<String> seenCredsAndTarget = new java.util.concurrent.CompletableFuture<>();
            Thread t = new Thread(() -> {
                try (java.net.Socket s = mockSocks.accept()) {
                    java.io.InputStream in = s.getInputStream();
                    java.io.OutputStream out = s.getOutputStream();
                    int ver = in.read();
                    int nMeth = in.read();
                    byte[] meths = in.readNBytes(nMeth);
                    if (ver != 5 || nMeth < 2) throw new AssertionError("Bad SOCKS5 greeting");
                    out.write(new byte[]{0x05, 0x02});
                    out.flush();

                    int subVer = in.read();
                    int uLen = in.read();
                    String u = new String(in.readNBytes(uLen), java.nio.charset.StandardCharsets.UTF_8);
                    int pLen = in.read();
                    String p = new String(in.readNBytes(pLen), java.nio.charset.StandardCharsets.UTF_8);
                    if (subVer != 1) throw new AssertionError("Bad RFC 1929 subver");
                    out.write(new byte[]{0x01, 0x00});
                    out.flush();

                    byte[] reqHdr = in.readNBytes(4);
                    int hLen = in.read();
                    String targetHost = new String(in.readNBytes(hLen), java.nio.charset.StandardCharsets.UTF_8);
                    byte[] portBytes = in.readNBytes(2);
                    int targetPort = ((portBytes[0] & 0xFF) << 8) | (portBytes[1] & 0xFF);
                    seenCredsAndTarget.complete(u + ":" + p + "@" + targetHost + ":" + targetPort);
                    out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80});
                    out.write("SOCKS_OK".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    out.flush();
                } catch (Exception e) {
                    seenCredsAndTarget.completeExceptionally(e);
                }
            }, "test-socks-up");
            t.setDaemon(true);
            t.start();

            try (LocalProxyRelay relay = LocalProxyRelay.start("socks5h://xPu:WBGL@127.0.0.1:" + socksPort);
                 java.net.Socket client = new java.net.Socket("127.0.0.1", relay.getLocalPort())) {
                client.setSoTimeout(3000);
                client.getOutputStream().write("CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                client.getOutputStream().flush();
                String resp = new String(client.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
                String observed = seenCredsAndTarget.get(3, java.util.concurrent.TimeUnit.SECONDS);
                if (!"xPu:WBGL@muse.ai:443".equals(observed)) {
                    throw new AssertionError("Unexpected SOCKS5 handshake: " + observed);
                }
                if (!resp.contains("200 Connection Established") || !resp.endsWith("SOCKS_OK")) {
                    throw new AssertionError("Unexpected SOCKS5 relay response: " + resp);
                }
            }
        }
    }
}
