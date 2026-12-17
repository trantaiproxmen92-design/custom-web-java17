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

public class ComicStep5AudioTextlessTest {

    public static void main(String[] args) throws Exception {
        testSpokenDialogueFilterExcludesSfxAndLayout();
        testBuildPagePromptTextlessVsNormal();
        testAudioMixGatingHelpers();
        testStep5PlanSaveAndPromptComposition();
        System.out.println("ALL COMIC STEP 5 AUDIO & TEXTLESS TESTS PASSED!");
    }

    private static void testSpokenDialogueFilterExcludesSfxAndLayout() {
        String p1 = "Wide establishing shot of dusty wooden room. Sound effect: \"KÉT!\" Ambient sound: \"VO VE...\" Caption: \"Bối cảnh: Ngoại viện Thiên Tang\"";
        List<String> q1 = ComicStudioService.extractSpokenDialogueQuotes(p1);
        assertEquals(0, q1.size(), "Pure SFX/ambient/layout labels must be excluded: " + q1);

        String p2 = "Close-up of Tu Tieu Thu waking up. Speech bubble: \"Đáng chết! Đây là đâu?\" Sound effect: \"RẦM!\"";
        List<String> q2 = ComicStudioService.extractSpokenDialogueQuotes(p2);
        assertEquals(1, q2.size(), "Only spoken dialogue should remain: " + q2);
        assertEquals("Đáng chết! Đây là đâu?", q2.get(0), "Exact spoken line preserved");

        assertEquals("ambient_only", ComicStudioService.normalizeSceneAudioType("", "", p1), "Empty dialogue defaults to ambient_only");
        assertEquals("dialogue", ComicStudioService.normalizeSceneAudioType("", "Đáng chết!", p2), "Spoken line defaults to dialogue");
        assertEquals("ambient_only", ComicStudioService.normalizeSceneAudioType("ambient_only", "Old text", p2), "Explicit ambient_only overrides dialogue");
        System.out.println("  [OK] testSpokenDialogueFilterExcludesSfxAndLayout");
    }

    private static void testBuildPagePromptTextlessVsNormal() {
        Map<String, Object> page = Map.of(
                "id", "1-01",
                "layout", "1-2",
                "panels", List.of(
                        "Wide shot of dusty wooden room with flickering candle. Sound effect: \"KÉT!\"",
                        "Close-up of boy waking up. Speech bubble: \"Đáng chết!\"",
                        "Medium shot looking at bronze mirror. Thought bubble: \"Gương mặt này là ai?\""
                )
        );
        String normal = ComicStudioService.buildPagePrompt("3D xianxia", "Vietnamese", "9:16", page, "", false);
        assertTrue(normal.contains("LETTERING:"), "Normal mode includes lettering block");
        assertTrue(normal.contains("Đáng chết!"), "Normal mode preserves bubble quotes");

        String textless = ComicStudioService.buildPagePrompt("3D xianxia", "Vietnamese", "9:16", page, "", true);
        assertTrue(textless.contains("STRICTLY TEXTLESS ARTWORK"), "Textless mode includes STRICTLY TEXTLESS ARTWORK");
        assertTrue(!textless.contains("LETTERING:"), "Textless mode omits LETTERING block");
        assertTrue(!textless.contains("Đáng chết!"), "Textless mode strips speech bubble text");
        assertTrue(!textless.contains("KÉT!"), "Textless mode strips SFX text");
        assertTrue(textless.contains("flickering candle"), "Textless mode keeps visual scene description");
        System.out.println("  [OK] testBuildPagePromptTextlessVsNormal");
    }

    private static void testAudioMixGatingHelpers() {
        Map<String, Object> ambientScene = Map.of("audioType", "ambient_only", "dialogue", "Leftover text");
        Map<String, Object> dialogueScene = Map.of("audioType", "dialogue", "dialogue", "Đáng chết!");
        Map<String, Object> narrationScene = Map.of("audioType", "narration", "dialogue", "Ba năm trôi qua trong tĩnh lặng.");

        assertTrue(!ComicStudioService.shouldGenerateTtsForScene("tts", ambientScene), "ambient_only NEVER runs TTS even if dialogue field kept");
        assertTrue(ComicStudioService.shouldGenerateTtsForScene("tts", dialogueScene), "dialogue runs TTS");
        assertTrue(ComicStudioService.shouldGenerateTtsForScene("tts", narrationScene), "narration runs TTS");
        assertTrue(!ComicStudioService.shouldGenerateTtsForScene("native", dialogueScene), "native mode skips TTS");

        assertTrue(ComicStudioService.shouldKeepFullNativeAudioForScene("tts", false, ambientScene, false),
                "ambient_only keeps 100% 0dB environmental audio even when audioMode=tts and mixNativeSfx=false");
        assertTrue(!ComicStudioService.shouldKeepFullNativeAudioForScene("tts", true, dialogueScene, true),
                "Spoken TTS scene uses mixed/ducked track, not full 0dB override");
        System.out.println("  [OK] testAudioMixGatingHelpers");
    }

    @SuppressWarnings("unchecked")
    private static void testStep5PlanSaveAndPromptComposition() throws Exception {
        Path tmp = Files.createTempDirectory("comic-step5-audio-test");
        HttpServer mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String baseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();

        mockServer.createContext("/v1beta/models/", ex -> {
            String replyJson = LocalJson.stringify(Map.of(
                    "scenes", List.of(
                            Map.ofEntries(
                                    Map.entry("sceneId", "anim_1_01"),
                                    Map.entry("action", "Dust motes drift through dim candlelight while cobwebs sway gently in the night breeze across the old wooden desk"),
                                    Map.entry("camera", "Slow wide establishing dolly-in across the dusty room"),
                                    Map.entry("transition", "match_cut"),
                                    Map.entry("transitionFocus", ""),
                                    Map.entry("linkPrevFrame", false),
                                    Map.entry("useTargetKeyframe", false),
                                    Map.entry("audioType", "ambient_only"),
                                    Map.entry("ambientSfx", "soft crackling candle flame, distant summer night cicadas, faint wooden creak"),
                                    Map.entry("speaker", ""),
                                    Map.entry("dialogue", ""),
                                    Map.entry("durationSec", 5)
                            ),
                            Map.ofEntries(
                                    Map.entry("sceneId", "anim_1_02"),
                                    Map.entry("action", "Tu Tieu Thu snaps his eyes open on the narrow wooden bed, chest rising sharply as candle shadows flicker across his face"),
                                    Map.entry("camera", "Medium close-up push in onto his startled expression"),
                                    Map.entry("transition", "match_cut"),
                                    Map.entry("transitionFocus", ""),
                                    Map.entry("linkPrevFrame", true),
                                    Map.entry("useTargetKeyframe", false),
                                    Map.entry("audioType", "dialogue"),
                                    Map.entry("ambientSfx", "quiet night room tone and soft fabric rustle"),
                                    Map.entry("speaker", "tu_tieu_thu"),
                                    Map.entry("dialogue", "Đáng chết! Đây là đâu?"),
                                    Map.entry("durationSec", 5)
                            )
                    )
            ));
            Map<String, Object> resp = Map.of("candidates", List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", replyJson))))));
            byte[] bytes = LocalJson.stringify(resp).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        });
        mockServer.start();

        try {
            PortalConfig cfg = PortalConfig.load();
            cfg.setPythonBaseUrl(baseUrl);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            GoogleFlowAccountService gf = new GoogleFlowAccountService(tmp.resolve("gf.json"));
            gf.addGeminiKey(Map.of("label", "TestGemini", "api_key", "TEST_KEY", "default_model", "veo-3.1-fast-generate-preview"));

            ComicStudioService svc = new ComicStudioService(cfg, http, null, tmp.resolve("comics"), () -> "");
            svc.setGoogleVideoServices(gf, null);
            svc.setGeminiApiBaseUrl(baseUrl);

            String pid = "test_step5_proj";
            Path pDir = Files.createDirectories(tmp.resolve("comics").resolve(pid));
            Path pagesDir = Files.createDirectories(pDir.resolve("pages"));
            writeDummyPng(pagesDir.resolve("1-01.png"));
            writeDummyPng(pagesDir.resolve("1-02.png"));

            Map<String, Object> comic = Map.of(
                    "title", "Test Step 5",
                    "language", "Vietnamese",
                    "aspectRatio", "9:16",
                    "visualStyle", "Chinese 3D donghua xianxia",
                    "textlessPages", true,
                    "characters", Map.of("tu_tieu_thu", Map.of("name", "Từ Tiểu Thụ", "appearance", "18yo boy", "looks", Map.of("day", "OUTFIT: dark robe"))),
                    "locations", Map.of("phong_cu", Map.of("name", "Phòng cũ", "description", "Dusty wooden room")),
                    "props", Map.of(),
                    "parts", Map.of("1", Map.of("title", "Phần 1", "summary", "Test")),
                    "pages", List.of(
                            Map.of("id", "1-01", "part", 1, "layout", "splash", "refs", List.of("phong_cu"),
                                    "panels", List.of("Wide establishing shot of dusty room with candle. Sound effect: \"KÉT!\"")),
                            Map.of("id", "1-02", "part", 1, "layout", "splash", "refs", List.of("tu_tieu_thu@day", "phong_cu"),
                                    "panels", List.of("Close-up of boy waking up. Speech bubble: \"Đáng chết! Đây là đâu?\""))
                    )
            );
            svc.saveProject(pid, comic);
            // Register page PNGs in img/manifest.json
            Path imgDir = Files.createDirectories(pDir.resolve("img"));
            Files.writeString(imgDir.resolve("manifest.json"), LocalJson.stringify(Map.of(
                    "1-01", Map.of("path", "pages/1-01.png", "width", 128, "height", 224),
                    "1-02", Map.of("path", "pages/1-02.png", "width", 128, "height", 224)
            )), StandardCharsets.UTF_8);

            // Verify textlessPages persisted through saveProject
            Map<String, Object> savedProj = svc.getProject(pid);
            assertEquals(true, ((Map<String, Object>) savedProj.get("comic")).get("textlessPages"), "textlessPages persisted in comic.json");

            // Plan Step 5 storyboard in page mode
            Map<String, Object> planRes = svc.planAnimationStoryboard(pid, Map.of("inputMode", "page", "part", 1));
            Map<String, Object> anim = (Map<String, Object>) planRes.get("animation");
            List<Map<String, Object>> scenes = (List<Map<String, Object>>) anim.get("scenes");
            assertEquals(2, scenes.size(), "2 scenes planned");

            Map<String, Object> s1 = scenes.get(0);
            Map<String, Object> s2 = scenes.get(1);
            assertEquals("ambient_only", s1.get("audioType"), "Scene 1 classified as ambient_only");
            assertEquals("", s1.get("dialogue"), "Scene 1 ambient_only has empty dialogue");
            assertTrue(String.valueOf(s1.get("ambientSfx")).contains("candle"), "Scene 1 has ambientSfx");

            assertEquals("dialogue", s2.get("audioType"), "Scene 2 classified as dialogue");
            assertEquals("Đáng chết! Đây là đâu?", s2.get("dialogue"), "Scene 2 keeps spoken dialogue");

            // Check composed video prompts
            Map<String, Object> pr1 = svc.previewAnimationScenePrompt(pid, Map.of("sceneId", "anim_1_01"));
            String pStr1 = String.valueOf(pr1.get("prompt"));
            assertTrue(pStr1.contains("STRICTLY TEXTLESS VISUAL"), "Scene 1 prompt enforces STRICTLY TEXTLESS VISUAL");
            assertTrue(pStr1.contains("AUDIO DIRECTION: natural environmental SFX only"), "Scene 1 prompt enforces ambient-only audio");
            assertTrue(pStr1.contains("STRICTLY NO spoken dialogue, NO human voice, NO narration"), "Scene 1 prompt blocks AI voiceover");

            Map<String, Object> pr2 = svc.previewAnimationScenePrompt(pid, Map.of("sceneId", "anim_1_02"));
            String pStr2 = String.valueOf(pr2.get("prompt"));
            assertTrue(pStr2.contains("STRICTLY TEXTLESS VISUAL"), "Scene 2 prompt enforces STRICTLY TEXTLESS VISUAL");
            assertTrue(!pStr2.contains("STRICTLY NO spoken dialogue"), "Scene 2 spoken scene does not block speech");
            assertTrue(pStr2.contains("Subtle background ambience:"), "Scene 2 includes subtle ambient cue");

            // Save edited audioType (flip s2 to narration and custom ambientSfx) and verify persistence
            Map<String, Object> editedS2 = new java.util.LinkedHashMap<>(s2);
            editedS2.put("audioType", "narration");
            editedS2.put("ambientSfx", "distant thunder and rain");
            svc.saveAnimationStoryboard(pid, Map.of("scenes", List.of(s1, editedS2)));
            Map<String, Object> reloadedAnim = (Map<String, Object>) svc.getProject(pid).get("animation");
            List<Map<String, Object>> reloadedScenes = (List<Map<String, Object>>) reloadedAnim.get("scenes");
            assertEquals("narration", reloadedScenes.get(1).get("audioType"), "Saved audioType persisted");
            assertEquals("distant thunder and rain", reloadedScenes.get(1).get("ambientSfx"), "Saved ambientSfx persisted");
            System.out.println("  [OK] testStep5PlanSaveAndPromptComposition");
        } finally {
            mockServer.stop(0);
            try (var walk = Files.walk(tmp)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static void writeDummyPng(Path dest) throws Exception {
        BufferedImage img = new BufferedImage(128, 224, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(22, 32, 54));
        g.fillRect(0, 0, 128, 224);
        g.dispose();
        ImageIO.write(img, "png", dest.toFile());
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
