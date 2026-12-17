package com.museportal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public final class AnimContinuityDurationTest {
    public static void main(String[] args) throws Exception {
        // 1. Duration normalization must support exact 5, 8, and 10 seconds
        if (ComicStudioService.normalizeAnimDurationSec(5) != 5
                || ComicStudioService.normalizeAnimDurationSec(8) != 8
                || ComicStudioService.normalizeAnimDurationSec(10) != 10
                || ComicStudioService.normalizeAnimDurationSec(7) != 8
                || ComicStudioService.normalizeAnimDurationSec(9) != 10
                || ComicStudioService.normalizeAnimDurationSec(4) != 5) {
            throw new AssertionError("Duration normalization failed for 5/8/10");
        }

        // 2. Word-boundary truncation & prompt compose preservation
        String cut = ScenePromptComposer.truncateAtWordBoundary(
                "pale porcelain skin, sharp handsome face, defined jawline, dark flowing robes", 44);
        if (cut.endsWith("def") || cut.endsWith("dar") || cut.length() > 44) {
            throw new AssertionError("Mid-word cut detected: " + cut);
        }
        String bigLock = "Tu Tieu Thu wears dark flowing xianxia robes with silver cloud embroidery and pale complexion. ".repeat(30);
        String anchor = "35mm lens, cinematic teal and orange rim light";
        String composed = ScenePromptComposer.compose(
                bigLock, "Tu Tieu Thu steps forward gripping his robe.", "Slow push in.", anchor, "", "", 450);
        if (!composed.contains(anchor) || composed.length() > 450) {
            throw new AssertionError("visualAnchor lost or maxChars exceeded: len=" + composed.length() + " out=" + composed);
        }

        // 3. Linked shots must NOT get whip_pan motion blur; unlinked shots may keep whip_pan
        if (!ScenePromptComposer.MATCH_CUT.equals(ScenePromptComposer.resolve("whip_pan", true, 0))) {
            throw new AssertionError("Linked shot should coerce whip_pan to match_cut");
        }
        if (ScenePromptComposer.outro(ScenePromptComposer.MATCH_CUT, "").toLowerCase().contains("motion blur")) {
            throw new AssertionError("Match cut outro must not include motion blur");
        }
        if (!ScenePromptComposer.WHIP_PAN.equals(ScenePromptComposer.resolve("whip_pan", false, 0))) {
            throw new AssertionError("Unlinked shot should preserve whip_pan");
        }

        // 4. Location switch, new prop detection, voice cast resolution, and chain partitioning
        Map<String, Object> fakeComic = Map.of(
                "characters", Map.of("tieuthu", Map.of("name", "Từ Tiểu Thụ")),
                "locations", Map.of("phongngu", Map.of("name", "Phòng ngủ"), "thuchai", Map.of("name", "Thức hải")),
                "props", Map.of("diaquay", Map.of("name", "Đĩa quay đen"))
        );
        if (!ComicStudioService.isLocationSwitch(fakeComic, List.of("tieuthu@night", "phongngu"), List.of("tieuthu@night", "thuchai"))) {
            throw new AssertionError("Expected location switch phongngu -> thuchai");
        }
        if (ComicStudioService.isLocationSwitch(fakeComic, List.of("tieuthu@night", "phongngu"), List.of("tieuthu@night", "phongngu"))) {
            throw new AssertionError("Same location should not be a switch");
        }
        if (!ComicStudioService.hasNewPropOrCharacter(fakeComic, List.of("tieuthu@night", "thuchai"), List.of("tieuthu@night", "thuchai", "diaquay"))) {
            throw new AssertionError("Expected new prop diaquay detected");
        }
        Map<String, Object> fakeAnim = Map.of(
                "voiceCast", Map.of("narrator", "v_narr", "tieuthu", "v_tt", "system", "v_sys")
        );
        if (!"v_tt".equals(ComicStudioService.resolveSceneVoiceId(fakeAnim, Map.of("speaker", "tieuthu"), "v_def"))) {
            throw new AssertionError("Speaker voice resolution failed");
        }
        if (!"v_ov".equals(ComicStudioService.resolveSceneVoiceId(fakeAnim, Map.of("speaker", "tieuthu", "voiceOverride", "v_ov"), "v_def"))) {
            throw new AssertionError("Voice override precedence failed");
        }
        List<Map<String, Object>> allScenes = List.of(
                Map.of("sceneId", "s1", "part", 1, "linkPrevFrame", false),
                Map.of("sceneId", "s2", "part", 1, "linkPrevFrame", true),
                Map.of("sceneId", "s3", "part", 1, "linkPrevFrame", false),
                Map.of("sceneId", "s4", "part", 1, "linkPrevFrame", true),
                Map.of("sceneId", "s5", "part", 2, "linkPrevFrame", true)
        );
        List<List<String>> chains = ComicStudioService.partitionAnimSceneChains(
                allScenes, List.of("s1", "s2", "s3", "s4", "s5"), true);
        if (chains.size() != 3
                || !chains.get(0).equals(List.of("s1", "s2"))
                || !chains.get(1).equals(List.of("s3", "s4"))
                || !chains.get(2).equals(List.of("s5"))) {
            throw new AssertionError("Unexpected chain partitioning: " + chains);
        }

        // 5. FFmpeg tests: crisp last frame (fade + sharpness), 3-layer audio fit, xfade concat, BGM ducking
        String ffmpeg = ComicRenderer.resolveFfmpegExecutable();
        if (ffmpeg == null) {
            System.out.println("ANIM_DURATION_TEST_PASSED (ffmpeg unavailable, skipped media pipeline checks)");
            return;
        }
        Path tmp = Files.createTempDirectory("anim_step5_test_");
        try {
            // 5a. Fade-out black tail recovery & sharpness check
            Path fadeMp4 = tmp.resolve("fade_tail.mp4");
            Path outJpg = tmp.resolve("last.jpg");
            run(List.of(
                    ffmpeg, "-y",
                    "-f", "lavfi", "-i", "testsrc2=size=160x160:rate=24:duration=1.5",
                    "-f", "lavfi", "-i", "color=c=black:s=160x160:d=0.5",
                    "-filter_complex", "[0:v][1:v]concat=n=2:v=1:a=0,format=yuv420p[v]",
                    "-map", "[v]", "-r", "24", "-c:v", "libx264", "-preset", "ultrafast",
                    fadeMp4.toString()
            ));
            boolean ok = ComicRenderer.extractCrispLastFrameJpg(ffmpeg, fadeMp4, outJpg);
            ComicRenderer.FrameQuality q = ComicRenderer.assessFrameQuality(outJpg);
            if (!ok || q.meanLuma() < 20.0 || q.sharpness() < 5.5) {
                throw new AssertionError("Expected crisp non-black last frame, ok=" + ok + " q=" + q);
            }

            // 5b. Normalize clip with longer TTS (atempo fit, no freeze) + native SFX mix + xfade concat + BGM ducking
            Path rawClip1 = tmp.resolve("raw1.mp4");
            Path rawClip2 = tmp.resolve("raw2.mp4");
            Path ttsAudio = tmp.resolve("tts.mp3");
            Path bgmAudio = tmp.resolve("bgm.mp3");
            run(List.of(
                    ffmpeg, "-y",
                    "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=30:duration=2.0",
                    "-f", "lavfi", "-i", "sine=frequency=220:duration=2.0",
                    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-shortest", rawClip1.toString()
            ));
            run(List.of(
                    ffmpeg, "-y",
                    "-f", "lavfi", "-i", "smptebars=size=320x180:rate=30:duration=2.0",
                    "-f", "lavfi", "-i", "sine=frequency=330:duration=2.0",
                    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-shortest", rawClip2.toString()
            ));
            run(List.of(
                    ffmpeg, "-y", "-f", "lavfi", "-i", "sine=frequency=520:duration=2.3",
                    "-c:a", "libmp3lame", ttsAudio.toString()
            ));
            run(List.of(
                    ffmpeg, "-y", "-f", "lavfi", "-i", "sine=frequency=140:duration=2.0",
                    "-c:a", "libmp3lame", bgmAudio.toString()
            ));

            Path norm1 = tmp.resolve("norm1.mp4");
            Path norm2 = tmp.resolve("norm2.mp4");
            double d1 = ComicRenderer.normalizeAnimatedSceneClip(
                    ffmpeg, rawClip1, ttsAudio, false, true, -14.0, norm1, 320, 180, 2.0, 0.0);
            double d2 = ComicRenderer.normalizeAnimatedSceneClip(
                    ffmpeg, rawClip2, null, true, false, -14.0, norm2, 320, 180, 2.0, 0.0);
            // TTS 2.3s on 2.0s clip -> ratio ~1.22 -> atempo speeds TTS up so clip stays near 2.0s instead of freezing to 2.65s!
            if (d1 < 1.8 || d1 > 2.35) {
                throw new AssertionError("Smart TTS atempo fit failed, expected ~2.0s got " + d1);
            }

            Path merged = tmp.resolve("merged_xfade.mp4");
            ComicRenderer.ConcatTimelineResult tl = ComicRenderer.concatAnimatedClipsWithTransitions(
                    ffmpeg, tmp, List.of(norm1, norm2), List.of(d1, d2), List.of(false, true), 0.30, merged);
            if (!Files.isRegularFile(merged) || Files.size(merged) < 1000
                    || tl.clipStartSec().size() != 2 || tl.clipStartSec().get(1) >= d1) {
                throw new AssertionError("Xfade concat timeline invalid: " + tl);
            }

            Path bgmOut = tmp.resolve("merged_bgm.mp4");
            ComicRenderer.mixBgmWithDucking(ffmpeg, merged, bgmAudio, -16.0, bgmOut);
            if (!Files.isRegularFile(bgmOut) || Files.size(bgmOut) < 1000) {
                throw new AssertionError("BGM ducking output invalid");
            }

            System.out.println("ANIM_CONTINUITY_DURATION_TESTS_PASSED fade_luma="
                    + String.format("%.1f", q.meanLuma())
                    + " sharp=" + String.format("%.1f", q.sharpness())
                    + " d1=" + String.format("%.2f", d1)
                    + " total=" + String.format("%.2f", tl.totalDurationSec()));
        } finally {
            try {
                Files.walk(tmp)
                        .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                        .forEach(f -> {
                            try {
                                Files.deleteIfExists(f);
                            } catch (Exception ignored) {
                            }
                        });
            } catch (Exception ignored) {
            }
        }
    }

    private static void run(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) {
            throw new AssertionError("Command failed: " + out);
        }
    }
}
