package com.museportal;

import com.sun.net.httpserver.HttpServer;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public class ComicStep5SmartDirectorTest {

    public static void main(String[] args) throws Exception {
        testSmartDurationCalculation();
        testFlashbackAndAngleShiftDetection();
        testAutoAssignVoiceCast();
        testStartFrameAutoQualityGuardAndAutoDnaPlan();
        System.out.println("ALL COMIC STEP 5 SMART DIRECTOR TESTS PASSED!");
    }

    private static void testSmartDurationCalculation() {
        assertEquals(5, ComicStudioService.computeSmartSceneDurationSec("ambient_only", "", 8), "ambient_only -> 5s");
        assertEquals(5, ComicStudioService.computeSmartSceneDurationSec("dialogue", "Đáng chết! Đây là đâu?", 5), "5 words -> 5s");
        assertEquals(8, ComicStudioService.computeSmartSceneDurationSec("dialogue",
                "Từ Tiểu Thụ mở mắt ra, nhìn quanh căn phòng tối đầy mạng nhện và bụi bặm trên bàn gỗ.", 5), "19 words -> 8s");
        assertEquals(10, ComicStudioService.computeSmartSceneDurationSec("narration",
                "Ba năm trước khi chiến đấu với căn bệnh quái ác trong phòng bệnh trắng lạnh lẽo, hắn đã từng mơ ước được một lần sống cuộc đời tự do rực rỡ.", 5), "31 words -> 10s");
        System.out.println("  [OK] testSmartDurationCalculation");
    }

    private static void testFlashbackAndAngleShiftDetection() {
        assertTrue(ComicStudioService.isFlashbackOrTimeJump(
                "Wooden disciple room at night with candle",
                "Flashback three years ago in cold white hospital room"), "Normal -> flashback detected");
        assertTrue(ComicStudioService.isFlashbackOrTimeJump(
                "Hồi tưởng ba năm trước trong phòng bệnh",
                "Từ Tiểu Thụ giật mình tỉnh lại trên giường gỗ"), "Flashback -> present detected");
        assertTrue(!ComicStudioService.isFlashbackOrTimeJump(
                "Wooden room at night with candle",
                "Same wooden room looking at bronze mirror"), "Same timeline not flashback");
        assertTrue(ComicStudioService.isStrongCameraAngleShift(
                "Extreme close-up on his dilated eyes", "slow push in"), "Extreme close-up triggers angle shift");
        assertTrue(ComicStudioService.isStrongCameraAngleShift(
                "Boy stands up", "dramatic low-angle sweep upward"), "Low-angle camera triggers angle shift");
        assertTrue(!ComicStudioService.isStrongCameraAngleShift(
                "Boy nods calmly", "steady medium shot holding on face"), "Steady medium shot no angle shift");
        System.out.println("  [OK] testFlashbackAndAngleShiftDetection");
    }

    private static void testAutoAssignVoiceCast() {
        Map<String, Object> comic = Map.of(
                "characters", Map.of(
                        "tu_tieu_thu", Map.of("name", "Từ Tiểu Thụ", "appearance", "18yo slender young man, black hair"),
                        "linh_nhi", Map.of("name", "Linh Nhi", "appearance", "17yo young woman, flowing silk dress")
                )
        );
        List<Map<String, Object>> voices = List.of(
                Map.of("id", "vi_male_1", "name", "Minh Nam", "gender", "male", "language", "vi-VN"),
                Map.of("id", "vi_male_2", "name", "Hung Nam", "gender", "male", "language", "vi-VN"),
                Map.of("id", "vi_female_1", "name", "Linh Nu", "gender", "female", "language", "vi-VN"),
                Map.of("id", "vi_female_2", "name", "Mai Nu", "gender", "female", "language", "vi-VN")
        );
        List<Map<String, Object>> scenes = List.of(
                Map.of("speaker", "tu_tieu_thu"),
                Map.of("speaker", "linh_nhi")
        );
        Map<String, Object> existing = Map.of("narrator", "custom_narrator_id");
        Map<String, Object> cast = ComicStudioService.autoAssignVoiceCast(comic, scenes, voices, existing);
        assertEquals("custom_narrator_id", cast.get("narrator"), "Existing user manual cast preserved");
        assertTrue(String.valueOf(cast.get("tu_tieu_thu")).startsWith("vi_male_"), "Male char gets male voice: " + cast);
        assertTrue(String.valueOf(cast.get("linh_nhi")).startsWith("vi_female_"), "Female char gets female voice: " + cast);
        assertTrue(!String.valueOf(cast.get("system")).isEmpty(), "System voice assigned");
        System.out.println("  [OK] testAutoAssignVoiceCast");
    }

    @SuppressWarnings("unchecked")
    private static void testStartFrameAutoQualityGuardAndAutoDnaPlan() throws Exception {
        Path tmp = Files.createTempDirectory("comic-step5-smart-test");
        HttpServer mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String baseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();

        // Mock Muse TTS voices list
        mockServer.createContext("/v1/audio/voices", ex -> {
            byte[] b = LocalJson.stringify(Map.of(
                    "voices", List.of(
                            Map.of("id", "vi_male_a", "name", "Minh", "gender", "male", "language", "vi-VN"),
                            Map.of("id", "vi_female_a", "name", "Ngoc", "gender", "female", "language", "vi-VN")
                    )
            )).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(b); }
        });

        // Mock Gemini API for storyboard + Auto DNA synthesis
        mockServer.createContext("/v1beta/models/", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String replyJson;
            if (reqBody.contains("ELIMINATE ALL vague wording")) {
                replyJson = LocalJson.stringify(Map.of(
                        "lockBlock", "Tu Tieu Thu (18yo slender cultivator, pale porcelain skin, ink-black hair, faded dark teal outer-disciple robe)",
                        "visualAnchor", "35mm cinematic lens, warm 1800K candle key light, cool twilight teal shadow palette"
                ));
            } else {
                replyJson = LocalJson.stringify(Map.of(
                        "scenes", List.of(
                                Map.ofEntries(
                                        Map.entry("sceneId", "anim_1_01"),
                                        Map.entry("action", "Tu Tieu Thu wakes up startled on the wooden bed"),
                                        Map.entry("camera", "Medium shot holding on his face"),
                                        Map.entry("transition", "auto"),
                                        Map.entry("transitionFocus", ""),
                                        Map.entry("linkPrevFrame", false),
                                        Map.entry("useTargetKeyframe", false),
                                        Map.entry("audioType", "dialogue"),
                                        Map.entry("ambientSfx", "crackling candle flame"),
                                        Map.entry("speaker", "tu_tieu_thu"),
                                        Map.entry("dialogue", "Từ Tiểu Thụ mở mắt ra, nhìn quanh căn phòng tối đầy mạng nhện và bụi bặm trên bàn gỗ."),
                                        Map.entry("durationSec", 5)
                                ),
                                Map.ofEntries(
                                        Map.entry("sceneId", "anim_1_02"),
                                        Map.entry("action", "Flashback memory three years ago in cold hospital ward"),
                                        Map.entry("camera", "Slow pull back"),
                                        Map.entry("transition", "auto"),
                                        Map.entry("transitionFocus", ""),
                                        Map.entry("linkPrevFrame", true),
                                        Map.entry("useTargetKeyframe", false),
                                        Map.entry("audioType", "ambient_only"),
                                        Map.entry("ambientSfx", "steady hospital monitor beep"),
                                        Map.entry("speaker", ""),
                                        Map.entry("dialogue", ""),
                                        Map.entry("durationSec", 8)
                                ),
                                Map.ofEntries(
                                        Map.entry("sceneId", "anim_1_03"),
                                        Map.entry("action", "Tu Tieu Thu stares intently at the glowing red panel"),
                                        Map.entry("camera", "Extreme close-up push in onto his eyes"),
                                        Map.entry("transition", "auto"),
                                        Map.entry("transitionFocus", ""),
                                        Map.entry("linkPrevFrame", true),
                                        Map.entry("useTargetKeyframe", false),
                                        Map.entry("audioType", "dialogue"),
                                        Map.entry("ambientSfx", "subtle holographic hum"),
                                        Map.entry("speaker", "tu_tieu_thu"),
                                        Map.entry("dialogue", "Hệ thống bị động sao?"),
                                        Map.entry("durationSec", 5)
                                )
                        )
                ));
            }
            Map<String, Object> resp = Map.of("candidates", List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", replyJson))))));
            byte[] bytes = LocalJson.stringify(resp).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
        });
        mockServer.start();

        try {
            PortalConfig cfg = PortalConfig.load();
            cfg.setPythonBaseUrl(baseUrl);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            GoogleFlowAccountService gf = new GoogleFlowAccountService(tmp.resolve("gf.json"));
            gf.addGeminiKey(Map.of("label", "TestG", "api_key", "TEST_G_KEY", "default_model", "veo-3.1-fast-generate-preview"));

            ComicStudioService svc = new ComicStudioService(cfg, http, null, tmp.resolve("comics"), () -> "");
            svc.setGoogleVideoServices(gf, null);
            svc.setGeminiApiBaseUrl(baseUrl);

            String pid = "smart_dir_proj";
            Path pDir = Files.createDirectories(tmp.resolve("comics").resolve(pid));
            Path pagesDir = Files.createDirectories(pDir.resolve("pages"));
            Path imgDir = Files.createDirectories(pDir.resolve("img"));
            writeCrispPng(pagesDir.resolve("1-01.png"));
            writeCrispPng(pagesDir.resolve("1-02.png"));
            writeCrispPng(pagesDir.resolve("1-03.png"));

            svc.saveProject(pid, Map.of(
                    "title", "Smart Director Test",
                    "language", "Vietnamese",
                    "aspectRatio", "9:16",
                    "visualStyle", "Chinese 3D donghua",
                    "characters", Map.of("tu_tieu_thu", Map.of("name", "Từ Tiểu Thụ", "appearance", "18yo young man", "looks", Map.of("day", "OUTFIT: dark robe"))),
                    "locations", Map.of("phong_cu", Map.of("name", "Phòng cũ", "description", "Dusty room")),
                    "props", Map.of(),
                    "parts", Map.of("1", Map.of("title", "Phần 1", "summary", "Test")),
                    "pages", List.of(
                            Map.of("id", "1-01", "part", 1, "layout", "splash", "refs", List.of("tu_tieu_thu@day", "phong_cu"),
                                    "panels", List.of("Tu Tieu Thu wakes in dusty room. Speech bubble: \"Từ Tiểu Thụ mở mắt ra, nhìn quanh căn phòng tối đầy mạng nhện và bụi bặm trên bàn gỗ.\"")),
                            Map.of("id", "1-02", "part", 1, "layout", "splash", "refs", List.of("tu_tieu_thu@day"),
                                    "panels", List.of("Flashback three years ago in cold hospital room")),
                            Map.of("id", "1-03", "part", 1, "layout", "splash", "refs", List.of("tu_tieu_thu@day"),
                                    "panels", List.of("Extreme close-up on hospital flashback eyes. Speech bubble: \"Hệ thống bị động sao?\""))
                    )
            ));
            Files.writeString(imgDir.resolve("manifest.json"), LocalJson.stringify(Map.of(
                    "1-01", Map.of("path", "pages/1-01.png", "width", 128, "height", 224),
                    "1-02", Map.of("path", "pages/1-02.png", "width", 128, "height", 224),
                    "1-03", Map.of("path", "pages/1-03.png", "width", 128, "height", 224)
            )), StandardCharsets.UTF_8);

            // 1. Plan Storyboard -> verify Smart Duration, Flashback Break, Auto DNA, Auto Voice Cast!
            Map<String, Object> res = svc.planAnimationStoryboard(pid, Map.of("inputMode", "page", "part", 1));
            Map<String, Object> anim = (Map<String, Object>) res.get("animation");
            List<Map<String, Object>> scenes = (List<Map<String, Object>>) anim.get("scenes");

            assertEquals(8, ((Number) scenes.get(0).get("durationSec")).intValue(), "Scene 1 (19 words) auto-set to 8s");
            assertEquals(5, ((Number) scenes.get(1).get("durationSec")).intValue(), "Scene 2 (ambient_only) auto-set to 5s");
            assertEquals(false, scenes.get(1).get("linkPrevFrame"), "Scene 2 (flashback shift) auto-broke linkPrevFrame");
            assertEquals(true, scenes.get(2).get("linkPrevFrame"), "Scene 3 (same flashback) kept linkPrevFrame=true");
            assertEquals(true, scenes.get(2).get("useTargetKeyframe"), "Scene 3 (extreme close-up shift) auto-enabled useTargetKeyframe");

            assertTrue(String.valueOf(anim.get("lockBlock")).contains("faded dark teal outer-disciple robe"), "Auto DNA refined lockBlock");
            assertTrue(String.valueOf(anim.get("visualAnchor")).contains("35mm cinematic lens"), "Auto DNA refined visualAnchor");
            Map<String, Object> vc = (Map<String, Object>) anim.get("voiceCast");
            assertEquals("vi_male_a", vc.get("tu_tieu_thu"), "Auto Voice Cast assigned male voice to Tu Tieu Thu");
            assertEquals("vi_female_a", vc.get("system"), "Auto Voice Cast assigned female voice to System");

            // 2. Test Start Frame Auto-Quality Guard: attach a PITCH-BLACK lastFrame to scene 2 -> scene 3 must reject it!
            Path framesDir = Files.createDirectories(pDir.resolve("anim").resolve("frames"));
            Path pitchBlack = framesDir.resolve("anim_1_02_last.jpg");
            writeBlackJpg(pitchBlack);
            ComicRenderer.FrameQuality blackQ = ComicRenderer.assessFrameQuality(pitchBlack);
            assertTrue(ComicRenderer.isSeverelyDegradedStartFrame(blackQ), "Pitch-black JPG must be flagged severely degraded");

            Map<String, Object> animRaw = LocalJson.parseObject(Files.readString(pDir.resolve("anim").resolve("animation.json"), StandardCharsets.UTF_8));
            List<Map<String, Object>> rawScenes = (List<Map<String, Object>>) animRaw.get("scenes");
            rawScenes.get(1).put("lastFrameRel", "anim/frames/anim_1_02_last.jpg");
            Files.writeString(pDir.resolve("anim").resolve("animation.json"), LocalJson.stringify(animRaw), StandardCharsets.UTF_8);

            Map<String, Object> previewBlack = svc.previewAnimationScenePrompt(pid, Map.of("sceneId", "anim_1_03"));
            assertEquals(false, previewBlack.get("hasStartFrame"), "Auto-Quality Guard MUST reject pitch-black Start Frame and fallback to clean Keyframe!");

            // Now replace with a crisp textured JPG -> scene 3 MUST accept it as Start Frame!
            writeCrispJpg(pitchBlack);
            ComicRenderer.FrameQuality crispQ = ComicRenderer.assessFrameQuality(pitchBlack);
            assertTrue(!ComicRenderer.isSeverelyDegradedStartFrame(crispQ), "Crisp JPG must pass quality guard");
            Map<String, Object> previewCrisp = svc.previewAnimationScenePrompt(pid, Map.of("sceneId", "anim_1_03"));
            assertEquals(true, previewCrisp.get("hasStartFrame"), "Crisp Start Frame accepted cleanly!");
            System.out.println("  [OK] testStartFrameAutoQualityGuardAndAutoDnaPlan");
        } finally {
            mockServer.stop(0);
            try (var walk = Files.walk(tmp)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static void writeCrispPng(Path dest) throws Exception {
        BufferedImage img = buildCrispPattern();
        ImageIO.write(img, "png", dest.toFile());
    }

    private static void writeCrispJpg(Path dest) throws Exception {
        BufferedImage img = buildCrispPattern();
        ImageIO.write(img, "jpg", dest.toFile());
    }

    private static void writeBlackJpg(Path dest) throws Exception {
        BufferedImage img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(3, 3, 4));
        g.fillRect(0, 0, 128, 128);
        g.dispose();
        ImageIO.write(img, "jpg", dest.toFile());
    }

    private static BufferedImage buildCrispPattern() {
        BufferedImage img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(40, 65, 95));
        g.fillRect(0, 0, 128, 128);
        g.setColor(new Color(230, 195, 130));
        for (int i = 8; i < 120; i += 16) {
            g.fillRect(i, 12, 8, 104);
            g.fillRect(12, i, 104, 6);
        }
        g.dispose();
        return img;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("FAIL: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }
}
