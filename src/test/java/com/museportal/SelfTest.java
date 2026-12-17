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

        // 11. Test CgVideoStudioService JSON parsing, normalization & procedural code generation
        testCgVideoStudio();

        // 13. Test ScenePromptComposer 4-part prompt structure & 4 transition techniques
        testScenePromptComposer();

        // 14. Test LocalProxyRelay fixed-port upstream switch + 502 gateway errors + CDP cookies & scheme routing
        testRelayFixedPortSwitchAnd502Error();
        testBrowserCdpCookiesAndPinnedSchemeRouting();

        // 15. Test Comic Step 5 anim_auto stop-on-error vs anim_render continue behavior
        testComicStep5AnimAutoStopOnError();

        System.out.println("ALL_SELF_TESTS_PASSED");
    }

    private static void testScenePromptComposer() {
        if (!ScenePromptComposer.MATCH_CUT.equals(ScenePromptComposer.resolve("auto", true, 0))) {
            throw new AssertionError("Expected MATCH_CUT when next continues previous");
        }
        if (!ScenePromptComposer.WHIP_PAN.equals(ScenePromptComposer.resolve("Whip Pan", false, 0))) {
            throw new AssertionError("Expected normalize/resolve Whip Pan");
        }
        if (!ScenePromptComposer.OBJECT_WIPE.equals(ScenePromptComposer.resolve("object-wipe", false, 0))) {
            throw new AssertionError("Expected normalize/resolve Object Wipe");
        }
        if (!ScenePromptComposer.PUSH_PULL.equals(ScenePromptComposer.resolve("push_pull", false, 0))) {
            throw new AssertionError("Expected normalize/resolve Push/Pull");
        }
        String outroPush = ScenePromptComposer.outro(ScenePromptComposer.PUSH_PULL, "character eyes");
        String introPush = ScenePromptComposer.intro(ScenePromptComposer.PUSH_PULL, "character eyes");
        if (!outroPush.contains("push into character eyes") || !introPush.contains("pulling back from character eyes")) {
            throw new AssertionError("Unexpected push_pull outro/intro: " + outroPush + " / " + introPush);
        }
        String composed = ScenePromptComposer.compose(
                "30yo man, navy hoodie",
                "He lifts the teacup sharply",
                "Medium close-up pan right",
                "35mm lens, golden hour",
                ScenePromptComposer.intro(ScenePromptComposer.WHIP_PAN, ""),
                ScenePromptComposer.outro(ScenePromptComposer.WHIP_PAN, ""),
                1500);
        int iLock = composed.indexOf("30yo man");
        int iIntro = composed.indexOf("whip pan from the left");
        int iAct = composed.indexOf("teacup");
        int iCam = composed.indexOf("Medium close-up");
        int iOut = composed.indexOf("fast whip pan to the right");
        int iVis = composed.indexOf("35mm lens");
        if (!(iLock >= 0 && iLock < iIntro && iIntro < iAct && iAct < iCam && iCam < iOut && iOut < iVis)) {
            throw new AssertionError("Unexpected 4-part + transition order in composed prompt: " + composed);
        }
    }

    private static void testCgVideoStudio() {
        PortalConfig cfg = PortalConfig.load();
        CgVideoStudioService cg = new CgVideoStudioService(cfg, null, () -> "");
        String messyAiReply = """
                ```json
                {
                  "project_title": "Phượng Hoàng Lửa",
                  "format_spec": {
                    "duration_seconds": 20,
                    "fps": 60,
                    "aspect_ratio": "9:16",
                    "resolution": {"label": "4K"}
                  },
                  "visual_style": {
                    "palette": {
                      "obsidian_bg": "#0A0710",
                      "ember_gold": "#fbbf24", // edge fire accent
                      "crimson_flame": "e11d48",
                      "core_white": "#fff",
                    },
                    "aesthetic": "Procedural phoenix embers with volumetric glow"
                  },
                  "storyboard": [
                    {
                      "act": 1,
                      "name": "Thức tỉnh tro tàn",
                      "time_range_sec": [0.0, 10.0],
                      "description": "Ember vortex rises in dark void // URL safe http://example.com"
                    },
                    {
                      "act": 2,
                      "name": "Tung cánh rực cháy",
                      "time_range_sec": [10.0, 20.0],
                      "description": "Wings unfold with glowing trail"
                    },
                  ],
                }
                ```
                """;
        Map<String, Object> normalized = cg.parseAndNormalizeConfig(messyAiReply, Map.of("aspectRatio", "9:16"));
        @SuppressWarnings("unchecked")
        Map<String, Object> fmt = (Map<String, Object>) normalized.get("format_spec");
        @SuppressWarnings("unchecked")
        Map<String, Object> resObj = (Map<String, Object>) fmt.get("resolution");
        if (!Integer.valueOf(2160).equals(resObj.get("width")) || !Integer.valueOf(3840).equals(resObj.get("height"))) {
            throw new AssertionError("Expected 9:16 4K dimensions 2160x3840, got " + resObj);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> vs = (Map<String, Object>) normalized.get("visual_style");
        @SuppressWarnings("unchecked")
        Map<String, Object> pal = (Map<String, Object>) vs.get("palette");
        if (!"#E11D48".equals(pal.get("crimson_flame")) || !"#FFFFFF".equals(pal.get("core_white"))) {
            throw new AssertionError("Palette hex normalization failed: " + pal);
        }

        var plan = cg.buildClipPlan(normalized);
        if (plan.size() != 2 || !Integer.valueOf(10).equals(plan.get(0).get("museDurationSec"))) {
            throw new AssertionError("Clip plan split failed: " + plan);
        }

        @SuppressWarnings("unchecked")
        var acts = (List<Map<String, Object>>) normalized.get("storyboard");
        String vidPrompt = cg.buildMuseVideoPromptForAct(normalized, acts.get(0), 0, acts.size());
        if (!vidPrompt.contains("Phượng Hoàng Lửa") || !vidPrompt.contains("#FB") && !vidPrompt.contains("#FBBF24")) {
            throw new AssertionError("Muse video prompt missing expected tokens: " + vidPrompt);
        }

        Map<String, Object> proc = cg.generateProceduralArtifacts(Map.of("config", normalized, "target", "both"));
        String html = LocalJson.getString(proc, "threejsHtml", "");
        String py = LocalJson.getString(proc, "blenderPy", "");
        if (!html.contains("<!DOCTYPE html>") || !html.contains("#0A0710") || !html.contains("Thức tỉnh tro tàn")) {
            throw new AssertionError("Generated WebGL2 HTML invalid");
        }
        if (!py.contains("import bpy") || !py.contains("WIDTH = 2160") || !py.contains("TOTAL_FRAMES = 1200")) {
            throw new AssertionError("Generated Blender Python script invalid");
        }

        // Test prepareChainedVideoPayload ordering, DNA lock, seed, and stripping helper fields
        Map<String, Object> chainedReq = new java.util.LinkedHashMap<>();
        chainedReq.put("prompt", "He steps onto the wet rooftop");
        chainedReq.put("startFrame", "data:image/jpeg;base64,LASTFRAME");
        chainedReq.put("originalImages", List.of("data:image/png;base64,HERO", "data:image/jpeg;base64,LASTFRAME"));
        chainedReq.put("lockedDna", "30yo man, messy black hair, navy hoodie");
        chainedReq.put("seed", "482910");
        chainedReq.put("includeOriginalRefs", true);
        cg.prepareChainedVideoPayload(chainedReq);
        @SuppressWarnings("unchecked")
        List<Object> outImgs = (List<Object>) chainedReq.get("images");
        if (outImgs == null || outImgs.size() != 2
                || !"data:image/jpeg;base64,LASTFRAME".equals(outImgs.get(0))
                || !"data:image/png;base64,HERO".equals(outImgs.get(1))) {
            throw new AssertionError("StartFrame must be placed first & deduplicated: " + outImgs);
        }
        String enrichedPrompt = LocalJson.getString(chainedReq, "prompt", "");
        if (!enrichedPrompt.contains("[CONTINUITY START FRAME]")
                || !enrichedPrompt.contains("30yo man, messy black hair, navy hoodie")
                || !enrichedPrompt.contains("#482910")) {
            throw new AssertionError("Enriched continuity prompt missing expected blocks: " + enrichedPrompt);
        }
        if (chainedReq.containsKey("startFrame") || chainedReq.containsKey("lockedDna") || chainedReq.containsKey("seed")) {
            throw new AssertionError("Frontend continuity helper keys were not stripped");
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

    private static void testRelayFixedPortSwitchAnd502Error() throws Exception {
        int chosenPort = 39100 + (int) (System.nanoTime() % 500);
        try (java.net.ServerSocket upA = new java.net.ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress());
             java.net.ServerSocket upB = new java.net.ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress())) {
            Thread tA = new Thread(() -> {
                try (java.net.Socket s = upA.accept()) {
                    s.getInputStream().readNBytes(10);
                    s.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\nFROM_A".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    s.getOutputStream().flush();
                } catch (Exception ignored) {}
            }, "relay-a");
            tA.setDaemon(true);
            tA.start();

            Thread tB = new Thread(() -> {
                try (java.net.Socket s = upB.accept()) {
                    s.getInputStream().readNBytes(10);
                    s.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    s.getOutputStream().flush();
                } catch (Exception ignored) {}
            }, "relay-b");
            tB.setDaemon(true);
            tB.start();

            try (LocalProxyRelay relay = LocalProxyRelay.startOnPort("http://127.0.0.1:" + upA.getLocalPort(), chosenPort)) {
                int port1 = relay.getLocalPort();
                if (port1 != chosenPort) {
                    throw new AssertionError("Expected deterministic port " + chosenPort + ", got " + port1);
                }
                try (java.net.Socket c1 = new java.net.Socket("127.0.0.1", port1)) {
                    c1.setSoTimeout(3000);
                    c1.getOutputStream().write("CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    c1.getOutputStream().flush();
                    String r1 = new String(c1.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
                    if (!r1.contains("FROM_A")) throw new AssertionError("Missing FROM_A: " + r1);
                }

                // Swap upstream without closing listening port
                relay.updateUpstream("http://bad:wrong@127.0.0.1:" + upB.getLocalPort());
                try (java.net.Socket c2 = new java.net.Socket("127.0.0.1", port1)) {
                    c2.setSoTimeout(3000);
                    c2.getOutputStream().write("CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    c2.getOutputStream().flush();
                    String r2 = new String(c2.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
                    if (!r2.startsWith("HTTP/1.1 502") || !r2.contains("407")) {
                        throw new AssertionError("Expected clean 502 error on rejected 407 upstream, got: " + r2);
                    }
                }
            }
        }
    }

    private static void testBrowserCdpCookiesAndPinnedSchemeRouting() {
        Map<String, String> cookies = new java.util.LinkedHashMap<>();
        cookies.put("__Host-hatch_one_tap", "tok_host");
        cookies.put("hatch_sess", "tok_sess");
        List<Map<String, Object>> cdpCookies = BrowserLauncherService.buildCdpCookiesList(cookies);
        if (cdpCookies.size() != 2) throw new AssertionError("Expected 2 CDP cookies");
        for (Map<String, Object> c : cdpCookies) {
            if ("__Host-hatch_one_tap".equals(c.get("name")) && c.containsKey("domain")) {
                throw new AssertionError("__Host- cookie must NOT specify domain for CDP");
            }
            if ("hatch_sess".equals(c.get("name")) && !".muse.ai".equals(c.get("domain"))) {
                throw new AssertionError("Expected .muse.ai domain for hatch_sess");
            }
        }
        int p1 = BrowserLauncherService.deterministicRelayPort("acc_test-port-9222");
        int p2 = BrowserLauncherService.deterministicRelayPort("acc_test-port-9222");
        if (p1 != p2 || p1 < 31000 || p1 >= 41000) {
            throw new AssertionError("Expected stable deterministic relay port, got " + p1 + " vs " + p2);
        }

        // Verify MuseApiProxy accepts socks5/socks5h and selects lowest-latency alive SOCKS5
        List<Map<String, Object>> proxyPool = List.of(
                Map.of("id", "p_http", "status", "alive", "scheme", "http", "latency_ms", 1900, "account_count", 0),
                Map.of("id", "p_s5", "status", "alive", "scheme", "socks5h", "latency_ms", 180, "account_count", 0)
        );
        Map<String, Object> best = MuseApiProxy.findLowestLatencyAliveProxy(proxyPool, true, java.util.Set.of());
        if (best == null || !"p_s5".equals(best.get("id"))) {
            throw new AssertionError("Expected socks5h proxy to be eligible and selected, got: " + best);
        }
    }

    private static void testComicStep5AnimAutoStopOnError() {
        var autoJob = new ComicStudioService.ComicJob("proj_1", "anim_auto");
        List<String> executedAuto = new java.util.ArrayList<>();
        boolean completedAuto = ComicStudioService.runAnimSceneSequence(
                autoJob,
                List.of("sc_1", "sc_2", "sc_3"),
                true,
                sid -> {
                    executedAuto.add(sid);
                    if ("sc_2".equals(sid)) {
                        autoJob.markFailed(sid, "Muse Video timeout (36.2s · TK: acc_demo)");
                        return false;
                    }
                    autoJob.markDone(sid);
                    return true;
                });
        if (completedAuto || !autoJob.abortOnError.get() || !executedAuto.equals(List.of("sc_1", "sc_2"))) {
            throw new AssertionError("Expected anim_auto to stop right after sc_2 error, executed=" + executedAuto);
        }
        if (!autoJob.stopReason.contains("sc_2") || !autoJob.stopReason.contains("Muse Video timeout")) {
            throw new AssertionError("Expected stopReason to capture failing scene details, got: " + autoJob.stopReason);
        }

        var manualJob = new ComicStudioService.ComicJob("proj_1", "anim_render");
        List<String> executedManual = new java.util.ArrayList<>();
        boolean completedManual = ComicStudioService.runAnimSceneSequence(
                manualJob,
                List.of("sc_1", "sc_2", "sc_3"),
                false,
                sid -> {
                    executedManual.add(sid);
                    if ("sc_2".equals(sid)) {
                        manualJob.markFailed(sid, "err2");
                        return false;
                    }
                    manualJob.markDone(sid);
                    return true;
                });
        if (!completedManual || manualJob.abortOnError.get() || !executedManual.equals(List.of("sc_1", "sc_2", "sc_3"))) {
            throw new AssertionError("Expected manual anim_render to continue after sc_2 error, executed=" + executedManual);
        }
    }
}
