package com.museportal;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ScriptVideoStudioTest {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        // 1. Duration normalization (5 / 8 / 10)
        assertEq(5, ScriptStudioService.normalizeSceneDuration(3), "dur 3 -> 5");
        assertEq(5, ScriptStudioService.normalizeSceneDuration(5), "dur 5 -> 5");
        assertEq(5, ScriptStudioService.normalizeSceneDuration(6), "dur 6 -> 5");
        assertEq(8, ScriptStudioService.normalizeSceneDuration(7), "dur 7 -> 8");
        assertEq(8, ScriptStudioService.normalizeSceneDuration(8), "dur 8 -> 8");
        assertEq(8, ScriptStudioService.normalizeSceneDuration(9), "dur 9 -> 8");
        assertEq(10, ScriptStudioService.normalizeSceneDuration(10), "dur 10 -> 10");
        assertEq(10, ScriptStudioService.normalizeSceneDuration(15), "dur 15 -> 10");

        // 2. Plan normalization: cumulative timeRange for mixed 5/8/10s, scene 1 chainFromPrev=false, location continuity
        Map<String, Object> s1 = new LinkedHashMap<>();
        s1.put("durationSec", 5);
        s1.put("locationKey", "phong_khach");
        s1.put("chainFromPrev", true); // must be forced false on scene 1
        s1.put("subtitle", "Xin chào buổi sáng.");

        Map<String, Object> s2 = new LinkedHashMap<>();
        s2.put("durationSec", 8);
        s2.put("locationKey", "phong_khach");
        // omit chainFromPrev -> inferred true from same locationKey
        s2.put("dialogue", "Hôm nay trời đẹp quá.");

        Map<String, Object> s3 = new LinkedHashMap<>();
        s3.put("durationSec", 10);
        s3.put("locationKey", "san_truong");
        // different locationKey -> inferred false
        s3.put("subtitle", "Vào lớp thôi nào!");

        Map<String, Object> ep1 = new LinkedHashMap<>();
        ep1.put("episodeNumber", 1);
        ep1.put("scenes", new ArrayList<>(List.of(s1, s2, s3)));

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("episodes", new ArrayList<>(List.of(ep1)));

        ScriptStudioService.normalizePlanEpisodes(plan, 8);
        assertEq(1, ((Number) s1.get("sceneNumber")).intValue(), "s1 sceneNumber");
        assertEq("00:00-00:05", s1.get("timeRange"), "s1 timeRange");
        assertEq(false, s1.get("chainFromPrev"), "s1 forced chainFromPrev=false");
        assertEq("00:05-00:13", s2.get("timeRange"), "s2 timeRange");
        assertEq(true, s2.get("chainFromPrev"), "s2 inferred chainFromPrev=true");
        assertEq("Match Cut", s2.get("transition"), "s2 default chained transition");
        assertEq("00:13-00:23", s3.get("timeRange"), "s3 timeRange");
        assertEq(false, s3.get("chainFromPrev"), "s3 inferred chainFromPrev=false");
        assertEq("Hard Cut", s3.get("transition"), "s3 default unchained transition");

        Path tmp = Files.createTempDirectory("script_studio_test_");
        try {
            PortalConfig cfg = PortalConfig.load();
            ScriptStudioService svc = new ScriptStudioService(cfg, HttpClient.newHttpClient(), new CharacterVaultService(), tmp);

            // 3. Accurate SRT generation with mixed 5s / 8s / 10s durations
            String srt = svc.generateSrt(ep1);
            assertTrue(srt.contains("00:00:00,000 --> 00:00:05,000\nXin chào buổi sáng."), "SRT scene 1 timing: " + srt);
            assertTrue(srt.contains("00:00:05,000 --> 00:00:13,000\nHôm nay trời đẹp quá."), "SRT scene 2 timing: " + srt);
            assertTrue(srt.contains("00:00:13,000 --> 00:00:23,000\nVào lớp thôi nào!"), "SRT scene 3 timing: " + srt);

            // 4. 4-part continuity prompt builder: textless default + startFrame continuity + spoken dialogue + seed
            Map<String, Object> promptReq = new LinkedHashMap<>();
            promptReq.put("movieTitle", "Chuyến Tàu Đêm");
            promptReq.put("genre", "Chính kịch (Đời thường)");
            promptReq.put("sceneNumber", 2);
            promptReq.put("totalScenes", 6);
            promptReq.put("durationSec", 8);
            promptReq.put("chainFromPrev", true);
            promptReq.put("startFrame", "data:image/jpeg;base64,AA==");
            promptReq.put("transition", "Match Cut");
            promptReq.put("lockedDna", "Minh, 24yo Vietnamese man in dark navy jacket, short messy hair");
            promptReq.put("visualAnchor", "35mm anamorphic lens, warm tungsten rain reflections");
            promptReq.put("cameraFlow", "Slow dolly-in tracking left");
            promptReq.put("visualPrompt", "Minh turns around at the rainy platform and smiles softly.");
            promptReq.put("dialogue", "Anh chờ em nãy giờ rồi.");
            promptReq.put("seed", "847291");

            String builtPrompt = svc.buildSceneVideoPrompt(promptReq);
            assertTrue(builtPrompt.contains("[CONTINUITY START FRAME]"), "Missing continuity start frame header");
            assertTrue(builtPrompt.contains("[LOCKED CHARACTER & SETTING DNA]: Minh, 24yo"), "Missing locked DNA");
            assertTrue(builtPrompt.contains("[ACTION & SCENE 2/6 (8s)]: Continuing the motion"), "Missing Match Cut + action");
            assertTrue(builtPrompt.contains("[CAMERA FLOW]: Slow dolly-in tracking left"), "Missing camera flow");
            assertTrue(builtPrompt.contains("[VISUAL ANCHOR & LIGHTING]: 35mm anamorphic"), "Missing visual anchor");
            assertTrue(builtPrompt.contains("[SPOKEN VIETNAMESE DIALOGUE"), "Missing spoken dialogue");
            assertTrue(builtPrompt.contains("Anh chờ em nãy giờ rồi."), "Missing Vietnamese dialogue text");
            assertTrue(builtPrompt.contains("[STRICT CLEAN FRAME]: Absolutely NO on-screen text, NO subtitles"), "Missing strict clean textless rule");
            assertTrue(builtPrompt.contains("[FIXED SEED IDENTIFIER: #847291"), "Missing seed lock");

            // 4b. allowOnScreenText=true override (backwards compat)
            Map<String, Object> textAllowedReq = new LinkedHashMap<>(promptReq);
            textAllowedReq.put("sceneNumber", 1);
            textAllowedReq.put("chainFromPrev", false);
            textAllowedReq.remove("startFrame");
            textAllowedReq.put("allowOnScreenText", true);
            String builtWithText = svc.buildSceneVideoPrompt(textAllowedReq);
            assertTrue(!builtWithText.contains("[STRICT CLEAN FRAME]"), "allowOnScreenText=true should omit STRICT CLEAN FRAME");
            assertTrue(!builtWithText.contains("[CONTINUITY START FRAME]"), "scene 1 unchained should omit CONTINUITY START FRAME");
            assertTrue(builtWithText.contains("[Title context]: Chuyến Tàu Đêm"), "allowOnScreenText=true should include title context");

            // 5. Windows ffmpeg subtitle path escaping
            String escaped = ScriptStudioService.escapeFfmpegSubtitlePath(Path.of("C:\\tmp\\a'b\\subs.srt"));
            assertTrue(escaped.contains("C\\:/tmp/a\\'b/subs.srt"), "Unexpected escaped ffmpeg subtitle path: " + escaped);

            // 6. Full project save / list / update / delete round-trip (preserving plan + scene videoUrl + mergedVideoUrl)
            s1.put("videoUrl", "/api/videos/v1.mp4");
            s1.put("lastFrame", "data:image/jpeg;base64,/9j/test");
            ep1.put("mergedVideoUrl", "/merged/ep1_test.mp4");
            Map<String, Object> savePayload = new LinkedHashMap<>();
            savePayload.put("movieTitle", "Chuyến Tàu Đêm");
            savePayload.put("genre", "Chính kịch (Đời thường)");
            savePayload.put("sceneDurationSec", 8);
            savePayload.put("scenesPerEpisode", 3);
            savePayload.put("seed", "847291");
            savePayload.put("plan", plan);

            Map<String, Object> savedResp = svc.saveScript(savePayload);
            Map<String, Object> savedScript = (Map<String, Object>) savedResp.get("script");
            String savedId = LocalJson.getString(savedScript, "id", "");
            assertTrue(savedId.startsWith("scr_"), "Expected scr_ id, got: " + savedId);

            // Update existing project in-place
            savePayload.put("id", savedId);
            savePayload.put("movieTitle", "Chuyến Tàu Đêm v2");
            svc.saveScript(savePayload);

            Map<String, Object> listResp = svc.listSavedScripts();
            List<Map<String, Object>> listed = (List<Map<String, Object>>) listResp.get("scripts");
            assertEq(1, listed.size(), "Expected exactly 1 saved script after in-place update");
            assertEq("Chuyến Tàu Đêm v2", listed.get(0).get("movieTitle"), "Updated movieTitle");
            Map<String, Object> reloadedPlan = (Map<String, Object>) listed.get(0).get("plan");
            List<Map<String, Object>> reloadedEps = (List<Map<String, Object>>) reloadedPlan.get("episodes");
            assertEq("/merged/ep1_test.mp4", reloadedEps.get(0).get("mergedVideoUrl"), "Merged video URL persisted");
            List<Map<String, Object>> reloadedScenes = (List<Map<String, Object>>) reloadedEps.get(0).get("scenes");
            assertEq("/api/videos/v1.mp4", reloadedScenes.get(0).get("videoUrl"), "Scene videoUrl persisted");
            assertEq("data:image/jpeg;base64,/9j/test", reloadedScenes.get(0).get("lastFrame"), "Scene lastFrame persisted");

            svc.deleteSavedScript(savedId);
            assertEq(0, ((List<?>) svc.listSavedScripts().get("scripts")).size(), "Script deleted cleanly");

            // 7. FFmpeg seamless merge + SRT burn-in verification (if ffmpeg is available)
            String ffmpeg = svc.resolveFfmpegExecutable();
            if (ffmpeg != null) {
                Path c1 = tmp.resolve("c1.mp4");
                Path c2 = tmp.resolve("c2.mp4");
                makeTestClip(ffmpeg, c1, 1.0, 220);
                makeTestClip(ffmpeg, c2, 1.0, 330);
                String u1 = "data:video/mp4;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(c1));
                String u2 = "data:video/mp4;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(c2));
                String miniSrt = "1\n00:00:00,000 --> 00:00:01,000\nXin chào thử nghiệm\n\n";

                Map<String, Object> merged = svc.mergeScenesFfmpeg(List.of(u1, u2), "test_ep1", 0.08, miniSrt, true);
                assertEq(true, merged.get("ok"), "Merge ok");
                String fn = LocalJson.getString(merged, "filename", "");
                byte[] mergedBytes = svc.readMergedBytes(fn);
                assertTrue(mergedBytes != null && mergedBytes.length > 500, "Merged MP4 file must exist and be non-empty");
                System.out.println("SCRIPT_VIDEO_STUDIO_TEST_PASSED (with ffmpeg merge, subtitlesBurned=" + merged.get("subtitlesBurned") + ")");
            } else {
                System.out.println("SCRIPT_VIDEO_STUDIO_TEST_PASSED (ffmpeg unavailable, skipped merge check)");
            }
        } finally {
            deleteRecursive(tmp);
        }
    }

    private static void makeTestClip(String ffmpeg, Path out, double sec, int freq) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                ffmpeg, "-y",
                "-f", "lavfi", "-i", "testsrc2=size=160x120:rate=24:duration=" + sec,
                "-f", "lavfi", "-i", "sine=frequency=" + freq + ":duration=" + sec,
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-ar", "44100", "-ac", "2", "-shortest",
                out.toString()
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IllegalStateException("ffmpeg gen clip failed: " + log);
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " — expected: " + expected + ", actual: " + actual);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void deleteRecursive(Path p) {
        if (p == null || !Files.exists(p)) return;
        try (var s = Files.walk(p)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(f -> {
                try { Files.deleteIfExists(f); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
