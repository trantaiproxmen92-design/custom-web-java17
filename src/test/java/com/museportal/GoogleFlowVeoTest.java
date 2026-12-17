package com.museportal;

import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bo kiem thu doc lap cho Google Flow Web CDP + Google Veo REST API + Task Failover & Fallback.
 */
public final class GoogleFlowVeoTest {
    public static void main(String[] args) throws Exception {
        testAccountPersistenceAndScheduling();
        testVeoSmartModeDurationAndPayload();
        testVeoApiClientMockEndToEndAndFailover();
        testComicFreeAccountScaling();
        testFileChooserEventParsing();
        testRefImageJpegCompression();
        System.out.println("GOOGLE_FLOW_VEO_TESTS_PASSED");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }

    @SuppressWarnings("unchecked")
    private static void testAccountPersistenceAndScheduling() throws Exception {
        Path tmp = Files.createTempDirectory("gf_acc_test_");
        Path stateFile = tmp.resolve("google_flow_accounts.json");
        GoogleFlowAccountService svc = new GoogleFlowAccountService(stateFile);

        var p1 = svc.addFlowProfile(Map.of("label", "Flow Pro 1", "proxy_id", "prx_99", "proxy_url", "http://1.2.3.4:8080"));
        var p2 = svc.addFlowProfile(Map.of("label", "Flow Pro 2"));
        assertEquals(9322, p1.cdpPort, "First profile auto CDP port 9322");
        assertEquals(9323, p2.cdpPort, "Second profile auto CDP port 9323");
        assertEquals("", p1.proxyId, "Google Flow must strip proxyId");
        assertEquals("", p1.proxyUrl, "Google Flow must strip proxyUrl");

        // Reject Muse reserved port range (9222-9299) and duplicate Flow ports
        boolean rejectedMusePort = false;
        try {
            svc.addFlowProfile(Map.of("label", "Bad Muse Port", "cdp_port", 9222));
        } catch (IllegalArgumentException expected) {
            rejectedMusePort = true;
        }
        assertTrue(rejectedMusePort, "Muse reserved port 9222 must be rejected");

        boolean rejectedDupPort = false;
        try {
            svc.addFlowProfile(Map.of("label", "Dup Port", "cdp_port", 9322));
        } catch (IllegalArgumentException expected) {
            rejectedDupPort = true;
        }
        assertTrue(rejectedDupPort, "Duplicate Flow port 9322 must be rejected");

        var k1 = svc.addGeminiKey(Map.of("label", "Key A", "api_key", "AIzaSyTestSecretKey1111"));
        var k2 = svc.addGeminiKey(Map.of("label", "Key B", "api_key", "AIzaSyTestSecretKey2222"));

        // Ensure API keys are masked in UI response
        Map<String, Object> ui = svc.listStateForUi();
        String uiJson = LocalJson.stringify(ui);
        assertTrue(!uiJson.contains("AIzaSyTestSecretKey1111"), "Raw API key must never leak in UI JSON");
        assertTrue(uiJson.contains("AIza...1111"), "Masked API key must be shown");

        // Reload from disk verifies persistence
        GoogleFlowAccountService reloaded = new GoogleFlowAccountService(stateFile);
        assertEquals(2, reloaded.countEnabledAccounts(GoogleFlowAccountService.PROVIDER_FLOW), "Reloaded flow count");
        assertEquals(2, reloaded.countEnabledAccounts(GoogleFlowAccountService.PROVIDER_VEO), "Reloaded veo count");

        // Job scheduling prefers idle account over busy account
        reloaded.markJobStarted(p1.id);
        assertEquals(1, reloaded.countFreeAccounts(GoogleFlowAccountService.PROVIDER_FLOW), "Free flow count with 1 busy");
        List<GoogleFlowAccountService.FlowProfile> cands = reloaded.pickFlowCandidates("");
        assertEquals(p2.id, cands.get(0).id, "Idle profile must be scheduled first");
        reloaded.markJobFinished(p1.id, true, "ready", "");
        assertEquals(2, reloaded.countFreeAccounts(GoogleFlowAccountService.PROVIDER_FLOW), "Free flow count restored");

        // Toggle disable & delete
        reloaded.updateAccount("veo", k1.id, Map.of("enabled", false));
        assertEquals(1, reloaded.countEnabledAccounts(GoogleFlowAccountService.PROVIDER_VEO), "Disabled key excluded");
        assertTrue(reloaded.deleteAccount("veo", k2.id), "Delete key returns true");
        assertEquals(0, reloaded.countEnabledAccounts(GoogleFlowAccountService.PROVIDER_VEO), "No enabled keys left");
    }

    @SuppressWarnings("unchecked")
    private static void testVeoSmartModeDurationAndPayload() {
        assertEquals(GoogleVeoApiClient.MODEL_VEO_31_FAST, GoogleVeoApiClient.normalizeModel("fast"), "fast -> veo-3.1-fast");
        assertEquals(GoogleVeoApiClient.MODEL_VEO_31_QUALITY, GoogleVeoApiClient.normalizeModel("veo-3.1-generate-preview"), "quality model");
        assertEquals(GoogleVeoApiClient.MODEL_VEO_20, GoogleVeoApiClient.normalizeModel("veo-2"), "veo2 normalize");

        // Duration clamping
        assertEquals(6, GoogleVeoApiClient.clampDurationSeconds(5, GoogleVeoApiClient.MODEL_VEO_31_FAST, false), "5s -> 6s on Veo 3.1");
        assertEquals(8, GoogleVeoApiClient.clampDurationSeconds(10, GoogleVeoApiClient.MODEL_VEO_31_FAST, false), "10s -> 8s on Veo 3.1");
        assertEquals(8, GoogleVeoApiClient.clampDurationSeconds(5, GoogleVeoApiClient.MODEL_VEO_31_FAST, true), "refs -> 8s on Veo 3.1");
        assertEquals(5, GoogleVeoApiClient.clampDurationSeconds(5, GoogleVeoApiClient.MODEL_VEO_20, false), "5s stays 5s on Veo 2");
        assertEquals(8, GoogleVeoApiClient.clampDurationSeconds(10, GoogleVeoApiClient.MODEL_VEO_20, false), "10s clamps to 8s on Veo 2");

        // Smart Mode mapping
        byte[] dummyPng = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4};
        var r1 = new GoogleVeoApiClient.RefImage(dummyPng, "image/png", "asset");
        var r2 = new GoogleVeoApiClient.RefImage(dummyPng, "image/png", "asset");
        var r3 = new GoogleVeoApiClient.RefImage(dummyPng, "image/png", "asset");
        var r4 = new GoogleVeoApiClient.RefImage(dummyPng, "image/png", "asset");

        assertEquals("text", GoogleVeoApiClient.resolveFlowMode("", List.of(), false), "0 refs -> text");
        assertEquals("frames", GoogleVeoApiClient.resolveFlowMode("", List.of(r1, r2), true), "hasStartFrame -> frames");
        assertEquals("ingredients", GoogleVeoApiClient.resolveFlowMode("", List.of(r1, r2, r3, r4), false), "sheets without startFrame -> ingredients");

        // Payload checks: Frames mode
        var framesPayload = GoogleVeoApiClient.buildPredictRequestBody(new GoogleVeoApiClient.VeoRequest(
                "Continue walking", GoogleVeoApiClient.MODEL_VEO_31_FAST, "9:16", 5, "", List.of(r1, r2), true, "", true));
        Map<String, Object> fInst = (Map<String, Object>) ((List<?>) framesPayload.get("instances")).get(0);
        assertTrue(fInst.containsKey("image"), "Frames mode populates instance.image");
        assertTrue(!fInst.containsKey("referenceImages"), "Frames mode omits referenceImages");

        // Payload checks: Ingredients mode capped at 3
        var ingPayload = GoogleVeoApiClient.buildPredictRequestBody(new GoogleVeoApiClient.VeoRequest(
                "Hero enters temple", GoogleVeoApiClient.MODEL_VEO_31_FAST, "16:9", 5, "", List.of(r1, r2, r3, r4), false, "", true));
        Map<String, Object> iInst = (Map<String, Object>) ((List<?>) ingPayload.get("instances")).get(0);
        List<?> refList = (List<?>) iInst.get("referenceImages");
        assertEquals(3, refList.size(), "Ingredients mode caps referenceImages at 3");
        Map<String, Object> iParams = (Map<String, Object>) ingPayload.get("parameters");
        assertEquals(8, iParams.get("durationSeconds"), "Ingredients forces 8s duration on Veo 3.1");

        // Display labels & ManualActionRequiredException
        assertEquals("Frames to Video", GoogleFlowCdpService.mapModeDisplayLabel("frames"), "Flow Frames label");
        assertEquals("Ingredients to Video", GoogleFlowCdpService.mapModeDisplayLabel("ingredients"), "Flow Ingredients label");
        assertEquals("Veo 3.1 - Fast", GoogleFlowCdpService.mapModelDisplayLabel("veo-3.1-fast-generate-preview"), "Flow Model label");
        assertEquals("Omni 1.2 Flash", GoogleFlowCdpService.mapModelDisplayLabel("omni-1.2-flash"), "Flow Omni label");
        assertEquals("Veo 3.1 - Lite [Lower Priority]", GoogleFlowCdpService.mapModelDisplayLabel("veo-3.1-lite-free"), "Flow Free Lite label");
        assertEquals("Veo 3.1 - Lite", GoogleFlowCdpService.mapModelDisplayLabel("veo-3.1-lite"), "Flow Lite label");
        assertEquals(GoogleVeoApiClient.MODEL_VEO_31_FAST, GoogleVeoApiClient.toGeminiRestModel("omni-1.2-flash"), "Flow Omni maps to Veo REST model");
        String flowPrompt = GoogleFlowCdpService.buildFlow20VideoPrompt("A golden cat", "Veo 3.1 - Lite [Lower Priority]", "16:9", 8);
        assertTrue(flowPrompt.contains("Veo 3.1 - Lite [Lower Priority]") && flowPrompt.contains("8s") && flowPrompt.contains("without asking"), "Flow 2.0 prompt directive complete");
        var mare = new GoogleFlowCdpService.ManualActionRequiredException("captcha_required", "Please solve in Chrome");
        assertEquals("captcha_required", mare.getReasonCode(), "ManualActionRequired reasonCode");
    }

    private static void testVeoApiClientMockEndToEndAndFailover() throws Exception {
        byte[] fakeMp4 = "ftypisom-mock-veo-video-bytes-1234567890".getBytes(StandardCharsets.UTF_8);
        AtomicInteger pollCounter = new AtomicInteger(0);
        AtomicInteger key1Hits = new AtomicInteger(0);
        AtomicInteger key2Hits = new AtomicInteger(0);

        HttpServer mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockServer.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port + "/v1beta";

        mockServer.createContext("/v1beta/", ex -> {
            String path = ex.getRequestURI().getPath();
            String key = ex.getRequestHeaders().getFirst("x-goog-api-key");
            if (path.endsWith("/models/veo-3.1-fast-generate-preview") && "GET".equals(ex.getRequestMethod())) {
                int code = "GOOD_KEY_2".equals(key) ? 200 : 403;
                byte[] b = (code == 200
                        ? "{\"name\":\"models/veo-3.1-fast-generate-preview\"}"
                        : "{\"error\":{\"message\":\"API key invalid\"}}").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(code, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                return;
            }
            if (path.endsWith(":predictLongRunning")) {
                if ("QUOTA_KEY_1".equals(key)) {
                    key1Hits.incrementAndGet();
                    byte[] b = "{\"error\":{\"message\":\"Resource exhausted: quota exceeded\"}}".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(429, b.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                    return;
                }
                if ("GOOD_KEY_2".equals(key)) {
                    key2Hits.incrementAndGet();
                    byte[] b = "{\"name\":\"operations/op-veo-42\",\"done\":false}".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, b.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                    return;
                }
                byte[] b = "{\"error\":{\"message\":\"Unauthorized\"}}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(401, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                return;
            }
            if (path.endsWith("/operations/op-veo-42")) {
                int n = pollCounter.incrementAndGet();
                String json = n == 1
                        ? "{\"name\":\"operations/op-veo-42\",\"done\":false}"
                        : ("{\"name\":\"operations/op-veo-42\",\"done\":true,\"response\":{\"generateVideoResponse\":{\"generatedSamples\":[{\"video\":{\"uri\":\"http://127.0.0.1:"
                            + port + "/v1beta/files/vid42.mp4\"}}]}}}");
                byte[] b = json.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                return;
            }
            if (path.endsWith("/files/vid42.mp4")) {
                ex.getResponseHeaders().set("Content-Type", "video/mp4");
                ex.sendResponseHeaders(200, fakeMp4.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(fakeMp4); }
                return;
            }
            ex.sendResponseHeaders(404, -1);
        });
        mockServer.start();

        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            GoogleVeoApiClient client = new GoogleVeoApiClient(http, baseUrl, 60L, 10_000L);

            // 1. Key check
            Map<String, Object> badChk = client.testApiKey("QUOTA_KEY_1");
            assertEquals(false, badChk.get("ok"), "Invalid key test must fail");
            Map<String, Object> okChk = client.testApiKey("GOOD_KEY_2");
            assertEquals(true, okChk.get("ok"), "Valid key test must pass");

            // 2. Multi-key failover via GoogleVideoTaskService async createTask + getTask
            Path tmp = Files.createTempDirectory("gf_task_test_");
            GoogleFlowAccountService accSvc = new GoogleFlowAccountService(tmp.resolve("acc.json"));
            accSvc.addGeminiKey(Map.of("label", "Key 1 Quota", "api_key", "QUOTA_KEY_1"));
            accSvc.addGeminiKey(Map.of("label", "Key 2 Live", "api_key", "GOOD_KEY_2"));

            GoogleVideoTaskService taskSvc = new GoogleVideoTaskService(
                    accSvc, client, null, http, tmp.resolve("google-media"));

            String tinyPngDataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1});
            Map<String, Object> created = taskSvc.createTask(Map.of(
                    "video_provider", "google_veo",
                    "prompt", "A glowing jade sword flying through misty clouds",
                    "aspect_ratio", "9:16",
                    "duration", 5,
                    "startFrame", tinyPngDataUrl,
                    "images", List.of(tinyPngDataUrl),
                    "fallback_to_muse", false
            ), null);

            String taskId = LocalJson.getString(created, "id", "");
            assertTrue(GoogleVideoTaskService.isGoogleTaskId(taskId), "Task ID starts with gvid_");

            Map<String, Object> done = null;
            long deadline = System.currentTimeMillis() + 8000L;
            while (System.currentTimeMillis() < deadline) {
                Map<String, Object> st = taskSvc.getTask(taskId);
                String s = LocalJson.getString(st, "status", "");
                if ("completed".equals(s) || "failed".equals(s)) {
                    done = st;
                    break;
                }
                Thread.sleep(80);
            }
            assertTrue(done != null, "Async task finished before timeout");
            assertEquals("completed", done.get("status"), "Task completed via Key 2 failover");
            assertEquals("frames", done.get("mode"), "StartFrame resolved to frames mode");
            assertTrue(key1Hits.get() >= 1 && key2Hits.get() >= 1, "Both keys attempted during failover");
            String url = LocalJson.getString(done, "url", "");
            assertTrue(url.startsWith("/google-media/gvid_"), "Saved under /google-media/");
            Path saved = taskSvc.resolveMediaFile(LocalJson.getString(done, "filename", ""));
            assertTrue(saved != null && Files.size(saved) == fakeMp4.length, "Saved MP4 matches mock bytes");

            // 3. Fallback to Muse when all Google keys fail
            GoogleFlowAccountService accFail = new GoogleFlowAccountService(tmp.resolve("acc_fail.json"));
            accFail.addGeminiKey(Map.of("label", "Only Quota Key", "api_key", "QUOTA_KEY_1"));
            GoogleVideoTaskService taskFb = new GoogleVideoTaskService(
                    accFail, client, null, http, tmp.resolve("google-media-fb"));
            var fbRes = taskFb.generateVideoBlocking(
                    new GoogleVideoTaskService.VideoGenRequest(
                            "google_veo", "Fallback test", "", "16:9", 5, "", List.of(), false, "", "", true),
                    reason -> new GoogleVideoTaskService.VideoGenResult(
                            true, "/media/muse_fb.mp4", "muse_fb.mp4", null, "muse", "muse-video", "fallback",
                            "m1", "Muse AI (Fallback)", 120L, "", false));
            assertTrue(fbRes.ok(), "Fallback to Muse succeeded");
            assertEquals("/media/muse_fb.mp4", fbRes.url(), "Fallback returned Muse URL");
        } finally {
            mockServer.stop(0);
        }
    }

    private static void testComicFreeAccountScaling() throws Exception {
        Path tmp = Files.createTempDirectory("gf_comic_scale_");
        GoogleFlowAccountService accSvc = new GoogleFlowAccountService(tmp.resolve("acc.json"));
        accSvc.addFlowProfile(Map.of("label", "Flow 1"));
        accSvc.addFlowProfile(Map.of("label", "Flow 2"));
        accSvc.addFlowProfile(Map.of("label", "Flow 3"));
        accSvc.addGeminiKey(Map.of("label", "Veo 1", "api_key", "AIzaKey1"));
        accSvc.addGeminiKey(Map.of("label", "Veo 2", "api_key", "AIzaKey2"));

        PortalConfig cfg = PortalConfig.load();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        CharacterVaultService vault = new CharacterVaultService();
        ComicStudioService comic = new ComicStudioService(cfg, http, vault, tmp.resolve("comics"), () -> "");
        comic.setGoogleVideoServices(accSvc, null);

        assertEquals(3, comic.countFreeVideoAccounts("google_flow"), "Comic scales to 3 Google Flow profiles");
        assertEquals(2, comic.countFreeVideoAccounts("google_veo"), "Comic scales to 2 Google Veo keys");
    }

    private static void testFileChooserEventParsing() {
        Map<String, Object> evMulti = Map.of(
                "method", "Page.fileChooserOpened",
                "params", Map.of("frameId", "F1", "mode", "selectMultiple", "backendNodeId", 4821)
        );
        assertEquals(4821, GoogleFlowCdpService.extractFileChooserBackendNodeId(evMulti), "Extract backendNodeId from CDP event");
        assertEquals("selectMultiple", GoogleFlowCdpService.extractFileChooserMode(evMulti), "Extract selectMultiple mode");

        Map<String, Object> evSingle = Map.of(
                "method", "Page.fileChooserOpened",
                "params", Map.of("backendNodeId", 99)
        );
        assertEquals(99, GoogleFlowCdpService.extractFileChooserBackendNodeId(evSingle), "Extract backendNodeId when mode omitted");
        assertEquals("selectSingle", GoogleFlowCdpService.extractFileChooserMode(evSingle), "Default mode is selectSingle");
        assertEquals(0, GoogleFlowCdpService.extractFileChooserBackendNodeId(null), "Null event yields 0");

        assertTrue(GoogleFlowCdpService.isDeletableFlowChatPath("/project/221e0674/chat/b8435b0e-d8c0"), "Real chat UUID path is deletable");
        assertTrue(!GoogleFlowCdpService.isDeletableFlowChatPath("/project/221e0674/chat/new"), "/chat/new is not deletable");
        assertTrue(!GoogleFlowCdpService.isDeletableFlowChatPath("/project/221e0674"), "Project root is not deletable");
        assertTrue(!GoogleFlowCdpService.isDeletableFlowChatPath("/"), "Home root is not deletable");

        assertEquals(4, GoogleFlowCdpService.resolveMaxRefs(true, GoogleVeoApiClient.MODE_FRAMES, 4), "Flow 2.0 keeps all 4 refs even with Start Frame");
        assertEquals(4, GoogleFlowCdpService.resolveMaxRefs(true, GoogleVeoApiClient.MODE_INGREDIENTS, 6), "Flow 2.0 caps at 4 refs");
        assertEquals(2, GoogleFlowCdpService.resolveMaxRefs(false, GoogleVeoApiClient.MODE_FRAMES, 4), "Legacy Labs Flow frames caps at 2");
        assertEquals(3, GoogleFlowCdpService.resolveMaxRefs(false, GoogleVeoApiClient.MODE_INGREDIENTS, 4), "Legacy Labs Flow ingredients caps at 3");
    }

    private static void testRefImageJpegCompression() throws Exception {
        // 1. Oversized 2400x1350 textured PNG (realistic 2D pixel noise) -> resized to 1536x864 JPEG q=0.90, much smaller
        java.awt.image.BufferedImage big = new java.awt.image.BufferedImage(2400, 1350, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.util.Random rnd = new java.util.Random(42);
        int[] pixels = new int[2400 * 1350];
        for (int y = 0; y < 1350; y++) {
            for (int x = 0; x < 2400; x++) {
                int r = ((x * 255) / 2400 + rnd.nextInt(24)) & 0xFF;
                int g2 = ((y * 255) / 1350 + rnd.nextInt(24)) & 0xFF;
                int b = (((x + y) * 127) / 3750 + rnd.nextInt(24)) & 0xFF;
                pixels[y * 2400 + x] = (r << 16) | (g2 << 8) | b;
            }
        }
        big.setRGB(0, 0, 2400, 1350, pixels, 0, 2400);
        java.io.ByteArrayOutputStream pngOut = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(big, "png", pngOut);
        byte[] rawPng = pngOut.toByteArray();

        GoogleFlowCdpService.CompressedRef compBig = GoogleFlowCdpService.compressReferenceImageForFlow(rawPng, "image/png");
        assertTrue(compBig.compressed(), "Big PNG compressed to JPEG");
        assertEquals(".jpg", compBig.ext(), "Extension normalized to .jpg");
        assertEquals(1536, compBig.width(), "Long side capped at 1536");
        assertEquals(864, compBig.height(), "Aspect ratio preserved (16:9 -> 864)");
        assertTrue((compBig.bytes()[0] & 0xFF) == 0xFF && (compBig.bytes()[1] & 0xFF) == 0xD8, "Valid JPEG SOI header");
        assertTrue(compBig.bytes().length < rawPng.length, "JPEG smaller than raw PNG");

        // 2. Small 720x1280 PNG -> not upscaled
        java.awt.image.BufferedImage small = new java.awt.image.BufferedImage(720, 1280, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream smallOut = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(small, "png", smallOut);
        GoogleFlowCdpService.CompressedRef compSmall = GoogleFlowCdpService.compressReferenceImageForFlow(smallOut.toByteArray(), "image/png");
        assertEquals(720, compSmall.width(), "Small image width preserved");
        assertEquals(1280, compSmall.height(), "Small image height preserved");
        assertEquals(".jpg", compSmall.ext(), "Small PNG converted to .jpg");

        // 3. Undecodable bytes (e.g. WebP) -> safe fallback without crashing
        byte[] fakeWebp = "RIFF0000WEBPVP8 ".getBytes(StandardCharsets.US_ASCII);
        GoogleFlowCdpService.CompressedRef fallback = GoogleFlowCdpService.compressReferenceImageForFlow(fakeWebp, "image/webp");
        assertTrue(!fallback.compressed(), "Undecodable WebP falls back safely");
        assertEquals(".webp", fallback.ext(), "Fallback preserves .webp ext");
        assertEquals(fakeWebp.length, fallback.bytes().length, "Fallback preserves raw bytes");
    }
}
