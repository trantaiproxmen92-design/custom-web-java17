package com.museportal;

import java.io.IOException;
import java.net.URI;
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

/**
 * Dich vu len kich ban phim ngan bang Muse AI, sinh anh nhan vat con thieu,
 * xuat phu de .srt, va ghep video tap bang ffmpeg.
 */
public final class ScriptStudioService {
    private final PortalConfig config;
    private final HttpClient httpClient;
    private final CharacterVaultService characterVault;
    private final Path mergedDir;
    private final Path scriptsFile;
    private final Object scriptsLock = new Object();

    public ScriptStudioService(PortalConfig config, HttpClient httpClient, CharacterVaultService characterVault) {
        this(config, httpClient, characterVault, Paths.get("data"));
    }

    ScriptStudioService(PortalConfig config, HttpClient httpClient, CharacterVaultService characterVault, Path dataRoot) {
        this.config = config;
        this.httpClient = httpClient;
        this.characterVault = characterVault;
        Path root = (dataRoot == null ? Paths.get("data") : dataRoot).toAbsolutePath();
        this.mergedDir = root.resolve("merged");
        this.scriptsFile = root.resolve("scripts").resolve("scripts.json");
        try {
            Files.createDirectories(this.mergedDir);
            Files.createDirectories(this.scriptsFile.getParent());
        } catch (IOException ignored) {
        }
    }

    public static int normalizeSceneDuration(int raw) {
        if (raw <= 6) return 5;
        if (raw <= 9) return 8;
        return 10;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> generatePlan(Map<String, Object> req, String apiKey) throws Exception {
        String movieTitle = LocalJson.getString(req, "movieTitle", "Phim ngắn mới").trim();
        String genre = LocalJson.getString(req, "genre", "Chính kịch (Đời thường)").trim();
        int episodeCount = Math.max(1, Math.min(getInt(req, "episodeCount", 1), 10));
        String epDuration = LocalJson.getString(req, "episodeDuration", "1p").trim();
        int sceneDur = req.containsKey("sceneDurationSec")
                ? normalizeSceneDuration(getInt(req, "sceneDurationSec", 8))
                : 10;
        int scenesPerEp = req.containsKey("scenesPerEpisode")
                ? Math.max(2, Math.min(getInt(req, "scenesPerEpisode", 6), 16))
                : durationToScenes(epDuration);
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        String message = LocalJson.getString(req, "message", "").trim();
        String customChars = LocalJson.getString(req, "customCharacters", "").trim();
        String consistencyGuide = LocalJson.getString(req, "consistencyGuide", "").trim();
        String reqSeed = LocalJson.getString(req, "seed", "").trim();
        String fixedSeed = reqSeed.isEmpty()
                ? String.valueOf(100000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(900000))
                : reqSeed;
        boolean autoGenImages = !(req.get("autoGenerateMissingImages") instanceof Boolean b) || b;

        List<String> selectedTags = new ArrayList<>();
        if (req.get("selectedTags") instanceof List<?> list) {
            for (Object o : list) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) selectedTags.add(s);
            }
        }
        List<Map<String, Object>> vaultChars = characterVault.findByTags(selectedTags);

        StringBuilder charContext = new StringBuilder();
        for (Map<String, Object> c : vaultChars) {
            charContext.append("- ").append(LocalJson.getString(c, "tag", ""))
                    .append(" (").append(LocalJson.getString(c, "name", ""))
                    .append(" - ").append(LocalJson.getString(c, "category", ""))
                    .append("): ").append(LocalJson.getString(c, "description", ""))
                    .append("\n");
        }
        if (!customChars.isEmpty()) {
            charContext.append("- Nhân vật bổ sung do người dùng nhập:\n").append(customChars).append("\n");
        }

        String systemPrompt = """
                Bạn là Đạo diễn & Biên kịch phim ngắn AI chuyên nghiệp chuẩn liền mạch điện ảnh (4 phần: Khóa DNA + Hành động tiếp nối + Chuyển động máy quay + Ánh sáng & Phong cách).
                Hãy trả về DUY NHẤT một JSON hợp lệ (không giải thích ngoài JSON) theo đúng schema sau:
                {
                  "movieTitle": "...",
                  "lockedDna": "Mô tả khóa cứng ngoại hình, trang phục, đạo cụ chính của các nhân vật chính bằng tiếng Anh ngắn gọn rõ nét để giữ đồng nhất 100%",
                  "visualAnchor": "Khóa cứng phong cách ống kính, màu sắc, ánh sáng, thời tiết (vd: 35mm cinematic lens, moody golden hour lighting, shallow depth of field)",
                  "characters": [
                    {"name": "...", "tag": "@...", "category": "Nhân vật", "description": "mô tả ngoại hình, trang phục, tính cách chi tiết để giữ đồng nhất", "fromVault": false}
                  ],
                  "episodes": [
                    {
                      "episodeNumber": 1,
                      "title": "Tên tập",
                      "titleCard": "Tên thẻ tập (chỉ dùng cho metadata/.srt, KHÔNG vẽ chữ lên video)",
                      "hookEnd": "Câu gợi tò mò ở cuối tập",
                      "scenes": [
                        {
                          "sceneNumber": 1,
                          "durationSec": 8,
                          "timeRange": "00:00-00:08",
                          "locationKey": "slug_boi_canh",
                          "chainFromPrev": false,
                          "transition": "Match Cut",
                          "cameraFlow": "Slow dolly-in from medium shot to close-up",
                          "visualPrompt": "Mô tả cực chi tiết hành động, biểu cảm, bối cảnh, trang phục nhân vật tiếp nối mượt từ cảnh trước (TUYỆT ĐỐI KHÔNG yêu cầu vẽ chữ, phụ đề hay title card trên hình)",
                          "dialogue": "Lời thoại tiếng Việt ngắn tự nhiên đúng nhịp 3-4 chữ/giây (hoặc rỗng nếu cảnh hành động/câm)",
                          "subtitle": "Phụ đề tiếng Việt chuẩn dấu cho file .srt",
                          "characterTags": ["@tag"]
                        }
                      ]
                    }
                  ]
                }
                """;

        String styleDirective = resolveGenreStyleDirective(genre);
        String styleLine = styleDirective.isEmpty()
                ? ""
                : "\n                - Định hướng visualAnchor & visualPrompt chuẩn phong cách 3D/hệ thống bắt buộc cho mọi cảnh & nhân vật:\n                  " + styleDirective;
        int maxWords = Math.max(12, sceneDur * 4);

        String userPrompt = String.format("""
                Tạo kịch bản chi tiết liền mạch cho phim: "%s"
                - Thể loại: %s%s
                - Tỉ lệ khung hình: %s
                - Số lượng tập: %d tập
                - Mỗi tập chia đúng %d cảnh × %d giây (tổng ~%d giây/tập).
                - Thông điệp phim: %s
                - Danh sách nhân vật có sẵn:
                %s
                - Yêu cầu giữ đồng nhất nhân vật: %s
                - Quy tắc bắt buộc:
                  1. Nếu danh sách nhân vật trống hoặc thiếu nhân vật phụ, hãy tự tạo thêm với @tag rõ ràng và mô tả ngoại hình/trang phục chi tiết trong "characters".
                  2. Mỗi cảnh dài đúng %d giây, lời thoại tự nhiên tối đa ~%d chữ, phụ đề tiếng Việt chuẩn dấu trong "subtitle".
                  3. Đặt "chainFromPrev": true cho mọi cảnh nối tiếp cùng bối cảnh/mạch hành động với cảnh trước (điểm kết thúc cảnh trước = điểm bắt đầu cảnh sau); đặt "chainFromPrev": false cho cảnh 1 hoặc khi cắt sang bối cảnh/thời điểm khác hẳn.
                  4. Chọn "transition" phù hợp trong 5 giá trị: "Match Cut", "Whip Pan", "Object Wipe", "Push/Pull", "Hard Cut".
                  5. Trong "visualPrompt" TUYỆT ĐỐI KHÔNG đưa chữ, phụ đề, logo hay thẻ tên phim vào khung hình.
                  6. Bối cảnh, nhịp điệu, ánh sáng, phong cách hình ảnh phải đúng thể loại "%s".
                """,
                movieTitle, genre, styleLine, aspectRatio, episodeCount, scenesPerEp, sceneDur, scenesPerEp * sceneDur,
                message.isEmpty() ? "(ấm áp, đời thường, tự nhiên)" : message,
                charContext.length() == 0 ? "(Chưa chọn nhân vật nào — hãy tự sáng tạo đầy đủ nhân vật phù hợp)" : charContext.toString(),
                consistencyGuide.isEmpty() ? "Giữ nguyên khuôn mặt, kiểu tóc, trang phục của từng @tag xuyên suốt mọi cảnh" : consistencyGuide,
                sceneDur, maxWords, genre
        );

        Map<String, Object> chatBody = new LinkedHashMap<>();
        chatBody.put("model", "muse-spark");
        chatBody.put("stream", false);
        chatBody.put("temperature", 0.7);
        chatBody.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));

        String rawReply = callMuseChat(chatBody, apiKey);
        Map<String, Object> plan = parseJsonFromAssistant(rawReply);

        // Hop nhat nhan vat tu Kho Nhan Vat + nhan vat AI moi tao va sinh anh cho nhan vat thieu anh
        List<Map<String, Object>> mergedChars = mergeAndGenerateCharacterImages(
                vaultChars,
                plan.get("characters") instanceof List<?> cl ? cl : List.of(),
                aspectRatio,
                autoGenImages,
                apiKey,
                styleDirective
        );
        plan.put("characters", mergedChars);
        plan.put("movieTitle", LocalJson.getString(plan, "movieTitle", movieTitle));
        plan.put("genre", genre);
        plan.put("aspectRatio", aspectRatio);
        plan.put("episodeDuration", epDuration);
        plan.put("sceneDurationSec", sceneDur);
        plan.put("scenesPerEpisode", scenesPerEp);
        plan.put("seed", fixedSeed);
        if (LocalJson.getString(plan, "lockedDna", "").trim().isEmpty()) {
            plan.put("lockedDna", consistencyGuide);
        }
        if (LocalJson.getString(plan, "visualAnchor", "").trim().isEmpty() && !styleDirective.isEmpty()) {
            plan.put("visualAnchor", styleDirective);
        }
        normalizePlanEpisodes(plan, sceneDur);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("plan", plan);
        return res;
    }

    @SuppressWarnings("unchecked")
    public static void normalizePlanEpisodes(Map<String, Object> plan, int defaultSceneDur) {
        if (plan == null || !(plan.get("episodes") instanceof List<?> rawEps)) return;
        int fallbackDur = normalizeSceneDuration(defaultSceneDur);
        for (int ei = 0; ei < rawEps.size(); ei++) {
            if (!(rawEps.get(ei) instanceof Map<?, ?> rawEp)) continue;
            Map<String, Object> ep = (Map<String, Object>) rawEp;
            if (!(ep.get("scenes") instanceof List<?> rawScenes)) continue;
            int cursor = 0;
            String prevLoc = "";
            for (int si = 0; si < rawScenes.size(); si++) {
                if (!(rawScenes.get(si) instanceof Map<?, ?> rawSc)) continue;
                Map<String, Object> sc = (Map<String, Object>) rawSc;
                int dur = sc.containsKey("durationSec")
                        ? normalizeSceneDuration(getInt(sc, "durationSec", fallbackDur))
                        : fallbackDur;
                sc.put("sceneNumber", si + 1);
                sc.put("durationSec", dur);
                sc.put("timeRange", formatMmSs(cursor) + "-" + formatMmSs(cursor + dur));
                cursor += dur;

                String loc = LocalJson.getString(sc, "locationKey", "").trim().toLowerCase(java.util.Locale.ROOT);
                boolean chain;
                if (si == 0) {
                    chain = false;
                } else if (sc.get("chainFromPrev") instanceof Boolean b) {
                    chain = b;
                } else {
                    chain = !loc.isEmpty() && loc.equals(prevLoc);
                }
                sc.put("chainFromPrev", chain);
                prevLoc = loc;

                String tr = LocalJson.getString(sc, "transition", "").trim();
                if (tr.isEmpty()) {
                    sc.put("transition", chain ? "Match Cut" : "Hard Cut");
                }
                if (LocalJson.getString(sc, "cameraFlow", "").trim().isEmpty()) {
                    sc.put("cameraFlow", si == 0 ? "Establishing medium shot with gentle push-in" : "Smooth medium tracking shot");
                }
            }
        }
    }

    private static String formatMmSs(int sec) {
        int s = Math.max(0, sec);
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> rewriteScene(Map<String, Object> req, String apiKey) throws Exception {
        String movieTitle = LocalJson.getString(req, "movieTitle", "Phim ngắn").trim();
        String genre = LocalJson.getString(req, "genre", "Chính kịch (Đời thường)").trim();
        String lockedDna = LocalJson.getString(req, "lockedDna", "").trim();
        String visualAnchor = LocalJson.getString(req, "visualAnchor", "").trim();
        String note = LocalJson.getString(req, "note", "").trim();
        int sceneNumber = getInt(req, "sceneNumber", 1);
        int dur = normalizeSceneDuration(getInt(req, "durationSec", 8));
        Map<String, Object> cur = req.get("currentScene") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> prev = req.get("prevScene") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> next = req.get("nextScene") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();

        String sys = """
                Bạn là Đạo diễn chỉnh sửa 1 cảnh quay đơn lẻ trong phim ngắn AI.
                Trả về DUY NHẤT 1 JSON hợp lệ (không giải thích thừa):
                {
                  "visualPrompt": "...",
                  "cameraFlow": "...",
                  "transition": "Match Cut|Whip Pan|Object Wipe|Push/Pull|Hard Cut",
                  "chainFromPrev": true,
                  "locationKey": "...",
                  "dialogue": "...",
                  "subtitle": "...",
                  "characterTags": ["@tag"]
                }
                Tuyệt đối KHÔNG đưa chữ, phụ đề hay title card vào visualPrompt.
                """;
        String usr = String.format("""
                Viết lại Cảnh %d (%d giây) của phim "%s" (thể loại: %s).
                - Locked DNA: %s
                - Visual Anchor: %s
                - Cảnh trước: %s
                - Cảnh hiện tại cần sửa: %s
                - Cảnh sau: %s
                - Yêu cầu chỉnh sửa của người dùng: %s
                """,
                sceneNumber, dur, movieTitle, genre,
                lockedDna.isEmpty() ? "(giữ nhất quán)" : lockedDna,
                visualAnchor.isEmpty() ? "(giữ nhất quán)" : visualAnchor,
                prev.isEmpty() ? "(đây là cảnh đầu)" : LocalJson.stringify(prev),
                LocalJson.stringify(cur),
                next.isEmpty() ? "(đây là cảnh cuối)" : LocalJson.stringify(next),
                note.isEmpty() ? "Làm hình ảnh điện ảnh hơn, hành động tiếp nối mượt hơn và thoại tự nhiên hơn" : note
        );
        Map<String, Object> chatBody = new LinkedHashMap<>();
        chatBody.put("model", "muse-spark");
        chatBody.put("stream", false);
        chatBody.put("temperature", 0.75);
        chatBody.put("messages", List.of(
                Map.of("role", "system", "content", sys),
                Map.of("role", "user", "content", usr)
        ));
        String raw = callMuseChat(chatBody, apiKey);
        Map<String, Object> rewritten = parseJsonFromAssistant(raw);
        if (sceneNumber <= 1) {
            rewritten.put("chainFromPrev", false);
        }
        rewritten.put("durationSec", dur);
        return Map.of("ok", true, "scene", rewritten);
    }

    public Map<String, Object> regenerateCharacterImage(Map<String, Object> req, String apiKey) throws Exception {
        String name = LocalJson.getString(req, "name", "Nhân vật").trim();
        String desc = LocalJson.getString(req, "description", "").trim();
        String genre = LocalJson.getString(req, "genre", "").trim();
        String aspect = LocalJson.getString(req, "aspectRatio", "1:1").trim();
        String styleDirective = resolveGenreStyleDirective(genre);
        String prefix = !styleDirective.isEmpty() ? ("Style: " + styleDirective + "\n") : "";
        String prompt = prefix + "Character reference portrait sheet, clean cinematic lighting, clear face and outfit, no text, no watermark: "
                + name + ". " + desc;
        String url = callMuseImage(prompt, aspect, apiKey);
        if (url.isEmpty()) {
            throw new IllegalStateException("Muse AI chưa tạo được ảnh nhân vật. Vui lòng thử lại.");
        }
        return Map.of("ok", true, "imageUrl", url);
    }

    private static String resolveGenreStyleDirective(String genre) {
        if (genre == null) return "";
        String g = genre.toLowerCase(java.util.Locale.ROOT);
        if (g.contains("mạt thế") || g.contains("khoa huyễn") || g.contains("tiến hóa")) {
            return "Chinese 3D sci-fi post-apocalyptic donghua animation style, stylized 3D CGI render, character wearing futuristic tactical dark armor with glowing energy lines, surrounded by floating red and cyan holographic system warning screens and DNA data streams, ruined futuristic city under stormy dark clouds, dramatic high-contrast lighting, sharp details, Unreal Engine 5 quality.";
        }
        if (g.contains("hệ thống đô thị") || g.contains("thần hào") || g.contains("siêu năng lực")) {
            return "Chinese 3D modern urban fantasy donghua style, stylized semi-realistic 3D character render, sleek modern outfit, subtle glowing cyan holographic AR interface floating near the eyes, sleek cyberpunk-lite neon reflections, moody night city skyline with bokeh lights in background, smooth skin texture with realistic specular highlights, Unreal Engine 5 render quality, cinematic lighting. Situational keywords: glowing golden AR data overlay, luxury night atmosphere, confident expression; electric blue energy arcs, glowing HUD targeting reticle in eye reflection, dynamic action pose.";
        }
        if (g.contains("hệ thống cổ trang") || g.contains("tu tiên") || g.contains("xuyên không")) {
            return "Chinese 3D donghua xianxia animation style, stylized 3D CGI character render, a young cultivator in ornate ancient robes looking at a floating translucent glowing blue holographic system interface in mid-air, futuristic digital runes and status bars mixed with ancient fantasy world, dramatic neon blue and gold rim lighting, smooth porcelain skin, intricate details, Unreal Engine 5 aesthetic, cinematic depth of field. Situational keywords: floating translucent blue holographic UI panel with glowing geometric symbols and data streams; burst of golden digital particles and glowing circuit-like aura surrounding the character; materializing glowing weapon from a shimmering digital portal.";
        }
        if (g.contains("huyền huyễn") || g.contains("chiến đấu kịch tính")) {
            return "Chinese 3D xuanhuan animation style, stylized 3D character render, sharp facial features, glowing mystical runes and purple energy effects, ornate metallic armor and dark flowing robes, high-contrast dramatic rim lighting, moody twilight sky, cinematic 3D CGI quality.";
        }
        if (g.contains("thanh thoát") || g.contains("lung linh")) {
            return "Chinese 3D xianxia fantasy art, high-end 3D CGI animation style, delicate ethereal features, flowing hair strands, intricate crystal and silk ancient attire, soft glowing highlights, misty mountain and cloudy night background, smooth 3D shading, cinematic depth of field.";
        }
        if (g.contains("tiên hiệp") || g.contains("cân bằng giữa 3d")) {
            return "Chinese 3D donghua xianxia animation art, semi-realistic stylized 3D rendering, smooth porcelain skin with subtle sheen, intricate fantasy ancient costumes, dramatic cinematic lighting, glowing magical energy, rich atmospheric colors, Unreal Engine 5 aesthetic, not 2D, not ink lines.";
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> mergeAndGenerateCharacterImages(
            List<Map<String, Object>> vaultChars,
            List<?> aiChars,
            String aspectRatio,
            boolean autoGenImages,
            String apiKey,
            String styleDirective) {
        Map<String, Map<String, Object>> byTag = new LinkedHashMap<>();
        for (Map<String, Object> vc : vaultChars) {
            String tag = CharacterVaultService.normalizeTag(LocalJson.getString(vc, "tag", ""));
            Map<String, Object> copy = new LinkedHashMap<>(vc);
            copy.put("fromVault", true);
            byTag.put(tag, copy);
        }
        for (Object o : aiChars) {
            if (!(o instanceof Map<?, ?> raw)) continue;
            Map<String, Object> ac = (Map<String, Object>) raw;
            String name = LocalJson.getString(ac, "name", "Nhân vật");
            String tag = CharacterVaultService.normalizeTag(LocalJson.getString(ac, "tag", name));
            if (!byTag.containsKey(tag)) {
                Map<String, Object> copy = new LinkedHashMap<>(ac);
                copy.put("tag", tag);
                copy.put("fromVault", false);
                copy.putIfAbsent("imageUrl", "");
                byTag.put(tag, copy);
            }
        }

        if (autoGenImages) {
            for (Map<String, Object> c : byTag.values()) {
                String img = LocalJson.getString(c, "imageUrl", "").trim();
                if (!img.isEmpty()) continue;
                String desc = LocalJson.getString(c, "description", "").trim();
                String name = LocalJson.getString(c, "name", "");
                if (desc.isEmpty() && name.isEmpty()) continue;
                try {
                    String prefix = (styleDirective != null && !styleDirective.isEmpty())
                            ? ("Style: " + styleDirective + "\n")
                            : "";
                    String prompt = prefix + "Character reference portrait sheet, clean lighting, clear face and outfit: "
                            + name + ". " + desc;
                    String generatedUrl = callMuseImage(prompt, aspectRatio, apiKey);
                    if (!generatedUrl.isEmpty()) {
                        c.put("imageUrl", generatedUrl);
                        c.put("autoGeneratedImage", true);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return new ArrayList<>(byTag.values());
    }

    private static String transitionDirective(String transition) {
        if (transition == null) return "";
        String t = transition.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.contains("match")) return "Continuing the motion, seamless action match, immediately following the previous shot.";
        if (t.contains("whip")) return "Whip pan from the left with motion blur settling smoothly onto the subject.";
        if (t.contains("wipe") || t.contains("object")) return "A foreground object passes close across the lens revealing this scene seamlessly.";
        if (t.contains("push") || t.contains("pull")) return "Pulling back smoothly from the close-up focal point of the previous shot to reveal the action.";
        return "";
    }

    public String buildSceneVideoPrompt(Map<String, Object> req) {
        String movieTitle = LocalJson.getString(req, "movieTitle", "").trim();
        String episodeTitle = LocalJson.getString(req, "episodeTitle", "").trim();
        String genre = LocalJson.getString(req, "genre", "").trim();
        int sceneNumber = getInt(req, "sceneNumber", 1);
        int totalScenes = getInt(req, "totalScenes", 6);
        int durationSec = normalizeSceneDuration(getInt(req, "durationSec", getInt(req, "duration", 10)));
        String visualPrompt = LocalJson.getString(req, "visualPrompt", "").trim();
        String cameraFlow = LocalJson.getString(req, "cameraFlow", "").trim();
        String transition = LocalJson.getString(req, "transition", "").trim();
        boolean chainFromPrev = Boolean.TRUE.equals(req.get("chainFromPrev"))
                || !LocalJson.getString(req, "startFrame", "").trim().isEmpty();
        String dialogue = LocalJson.getString(req, "dialogue", "").trim();
        String consistencyGuide = LocalJson.getString(req, "consistencyGuide", "").trim();
        String lockedDna = LocalJson.getString(req, "lockedDna", "").trim();
        String visualAnchor = LocalJson.getString(req, "visualAnchor", "").trim();
        String seed = LocalJson.getString(req, "seed", "").trim();
        boolean allowOnScreenText = Boolean.TRUE.equals(req.get("allowOnScreenText"));

        StringBuilder sb = new StringBuilder();
        if (chainFromPrev) {
            sb.append("[CONTINUITY START FRAME]: Reference #1 is the exact last frame of the preceding scene. ")
              .append("Begin at frame 0 seamlessly from its exact pose, wardrobe, camera position and lighting — zero cut or reset.\n");
        }
        String dnaText = !lockedDna.isEmpty() ? lockedDna : consistencyGuide;
        if (!dnaText.isEmpty()) {
            sb.append("[LOCKED CHARACTER & SETTING DNA]: ").append(dnaText).append("\n");
        }
        sb.append("[ACTION & SCENE ").append(sceneNumber).append("/").append(totalScenes)
          .append(" (").append(durationSec).append("s)]: ");
        String trDir = chainFromPrev ? transitionDirective(transition) : "";
        if (!trDir.isEmpty()) {
            sb.append(trDir).append(" ");
        }
        sb.append(visualPrompt).append("\n");
        if (!cameraFlow.isEmpty()) {
            sb.append("[CAMERA FLOW]: ").append(cameraFlow).append("\n");
        }
        String styleDir = resolveGenreStyleDirective(genre);
        String anchorCombined = !visualAnchor.isEmpty() ? visualAnchor : styleDir;
        if (!anchorCombined.isEmpty()) {
            sb.append("[VISUAL ANCHOR & LIGHTING]: ").append(anchorCombined).append("\n");
        }
        if (!dialogue.isEmpty()) {
            sb.append("[SPOKEN VIETNAMESE DIALOGUE — natural voice & lip-sync ONLY, do NOT display captions]: \"")
              .append(dialogue).append("\"\n");
        }
        if (!allowOnScreenText) {
            sb.append("[STRICT CLEAN FRAME]: Absolutely NO on-screen text, NO subtitles, NO captions, NO title cards, NO logos, NO watermarks, NO comic borders.\n");
        } else if (sceneNumber == 1 && !movieTitle.isEmpty()) {
            sb.append("[Title context]: ").append(movieTitle)
              .append(episodeTitle.isEmpty() ? "" : (" - " + episodeTitle)).append("\n");
        }
        if (!seed.isEmpty()) {
            sb.append("[FIXED SEED IDENTIFIER: #").append(seed)
              .append(" — keep identical faces, costumes, textures and light direction]");
        }
        return sb.toString().trim();
    }

    public String generateSrt(Map<String, Object> episode) {
        StringBuilder srt = new StringBuilder();
        if (!(episode.get("scenes") instanceof List<?> scenes)) {
            return "";
        }
        int idx = 1;
        int cursorSec = 0;
        for (int i = 0; i < scenes.size(); i++) {
            if (!(scenes.get(i) instanceof Map<?, ?> raw)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> sc = (Map<String, Object>) raw;
            int dur = sc.containsKey("durationSec")
                    ? normalizeSceneDuration(getInt(sc, "durationSec", 10))
                    : 10;
            int startSec = cursorSec;
            int endSec = cursorSec + dur;
            cursorSec = endSec;

            String text = LocalJson.getString(sc, "subtitle", "").trim();
            if (text.isEmpty()) text = LocalJson.getString(sc, "dialogue", "").trim();
            if (text.isEmpty()) continue;
            srt.append(idx++).append("\n")
                    .append(formatSrtTime(startSec)).append(" --> ").append(formatSrtTime(endSec)).append("\n")
                    .append(text).append("\n\n");
        }
        return srt.toString();
    }

    public Map<String, Object> mergeScenesFfmpeg(List<String> mediaUrls, String title) throws Exception {
        return mergeScenesFfmpeg(mediaUrls, title, 0.0, "", false);
    }

    public Map<String, Object> mergeScenesFfmpeg(
            List<String> mediaUrls,
            String title,
            double trimJoinSec,
            String srtContent,
            boolean burnSubtitles) throws Exception {
        if (mediaUrls == null || mediaUrls.isEmpty()) {
            throw new IllegalArgumentException("Chưa có video cảnh nào để ghép.");
        }
        String ffmpegExe = resolveFfmpegExecutable();
        if (ffmpegExe == null) {
            return Map.of(
                    "ok", false,
                    "ffmpegAvailable", false,
                    "message", "Máy chưa cài ffmpeg. Hãy cài ffmpeg hoặc imageio-ffmpeg trong Python venv."
            );
        }

        Path jobDir = Files.createTempDirectory(mergedDir, "job_");
        List<Path> localFiles = new ArrayList<>();
        StringBuilder concatList = new StringBuilder();
        double safeTrim = Math.max(0.0, Math.min(trimJoinSec, 0.35));

        for (int i = 0; i < mediaUrls.size(); i++) {
            String u = mediaUrls.get(i).trim();
            if (u.isEmpty()) continue;
            byte[] bytes = resolveVideoBytes(u);
            if (bytes != null && bytes.length > 0) {
                Path rawPart = jobDir.resolve("part_" + i + ".mp4");
                Files.write(rawPart, bytes);
                Path finalPart = rawPart;
                if (safeTrim > 0.001 && !localFiles.isEmpty()) {
                    Path trimmed = jobDir.resolve("part_" + i + "_trim.mp4");
                    ProcessBuilder tb = new ProcessBuilder(
                            ffmpegExe, "-y",
                            "-ss", String.format(java.util.Locale.ROOT, "%.2f", safeTrim),
                            "-i", rawPart.toString(),
                            "-c:v", "libx264", "-preset", "veryfast", "-crf", "21",
                            "-c:a", "aac", "-ar", "44100", "-ac", "2",
                            trimmed.toString()
                    );
                    tb.redirectErrorStream(true);
                    Process tp = tb.start();
                    tp.getInputStream().readAllBytes();
                    if (tp.waitFor() == 0 && Files.isRegularFile(trimmed) && Files.size(trimmed) > 0) {
                        finalPart = trimmed;
                    }
                }
                localFiles.add(finalPart);
                concatList.append("file '").append(finalPart.toString().replace("'", "'\\''")).append("'\n");
            }
        }
        if (localFiles.isEmpty()) {
            throw new IllegalStateException("Không tải được tệp video cảnh nào để ghép.");
        }

        Path listFile = jobDir.resolve("list.txt");
        Files.writeString(listFile, concatList.toString(), StandardCharsets.UTF_8);

        String safeName = (title == null || title.isBlank()) ? "episode" : title.replaceAll("[^a-zA-Z0-9_-]", "_");
        String outName = safeName + "_" + System.currentTimeMillis() + ".mp4";
        Path outFile = mergedDir.resolve(outName);

        boolean wantSubBurn = burnSubtitles && srtContent != null && !srtContent.isBlank();
        boolean subtitlesBurned = false;
        String subWarning = "";

        if (wantSubBurn) {
            Path subFile = jobDir.resolve("subs.srt");
            Files.writeString(subFile, srtContent, StandardCharsets.UTF_8);
            String escapedSub = escapeFfmpegSubtitlePath(subFile);
            String vf = "subtitles='" + escapedSub + "':charenc=UTF-8:force_style='FontName=Arial,FontSize=16,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,BorderStyle=1,Outline=2,Shadow=1,MarginV=26'";
            ProcessBuilder subPb = new ProcessBuilder(
                    ffmpegExe, "-y", "-f", "concat", "-safe", "0",
                    "-i", listFile.toString(),
                    "-vf", vf,
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "21",
                    "-c:a", "aac", "-movflags", "+faststart",
                    outFile.toString()
            );
            subPb.redirectErrorStream(true);
            Process sp = subPb.start();
            String subLog = new String(sp.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int subCode = sp.waitFor();
            if (subCode == 0 && Files.isRegularFile(outFile) && Files.size(outFile) > 0) {
                subtitlesBurned = true;
            } else {
                subWarning = "Không gắn được phụ đề cứng (fallback ghép MP4 thường): "
                        + subLog.substring(Math.max(0, subLog.length() - 180)).trim();
            }
        }

        if (!subtitlesBurned) {
            int code = -1;
            String log = "";
            if (safeTrim <= 0.001) {
                ProcessBuilder pb = new ProcessBuilder(
                        ffmpegExe, "-y", "-f", "concat", "-safe", "0",
                        "-i", listFile.toString(), "-c", "copy", "-movflags", "+faststart", outFile.toString()
                );
                pb.redirectErrorStream(true);
                Process p = pb.start();
                log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                code = p.waitFor();
            }
            if (code != 0 || !Files.isRegularFile(outFile) || Files.size(outFile) == 0) {
                ProcessBuilder pb2 = new ProcessBuilder(
                        ffmpegExe, "-y", "-f", "concat", "-safe", "0",
                        "-i", listFile.toString(),
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "21",
                        "-c:a", "aac", "-movflags", "+faststart", outFile.toString()
                );
                pb2.redirectErrorStream(true);
                Process p2 = pb2.start();
                log = new String(p2.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                code = p2.waitFor();
            }
            if (code != 0 || !Files.isRegularFile(outFile)) {
                throw new IllegalStateException("ffmpeg ghép video thất bại: " + log);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("ffmpegAvailable", true);
        out.put("url", "/merged/" + outName);
        out.put("filename", outName);
        out.put("subtitlesBurned", subtitlesBurned);
        if (!subWarning.isEmpty()) out.put("warning", subWarning);
        out.put("message", "Đã ghép thành công " + localFiles.size() + " cảnh"
                + (subtitlesBurned ? " (đã gắn phụ đề cứng .srt)" : "") + " thành 1 tập hoàn chỉnh!");
        return out;
    }

    public static String escapeFfmpegSubtitlePath(Path p) {
        String s = p.toAbsolutePath().toString().replace("\\", "/");
        return s.replace(":", "\\:").replace("'", "\\'");
    }

    public Path getMergedDir() {
        return mergedDir;
    }

    public byte[] resolveVideoBytes(String source) throws IOException, InterruptedException {
        if (source == null) return null;
        String u = source.trim();
        if (u.isEmpty()) return null;
        if (u.startsWith("data:")) {
            int comma = u.indexOf(',');
            if (comma > 0) {
                return java.util.Base64.getDecoder().decode(u.substring(comma + 1).replaceAll("\\s+", ""));
            }
            return null;
        }
        if (u.startsWith("/merged/")) {
            return readMergedBytes(u.substring("/merged/".length()));
        }
        if (u.startsWith("/google-media/")) {
            String fn = u.substring("/google-media/".length());
            int q = fn.indexOf('?');
            if (q >= 0) fn = fn.substring(0, q);
            if (!fn.contains("..") && !fn.contains("/") && !fn.contains("\\")) {
                Path gmDir = Paths.get("data", "google-media").toAbsolutePath();
                Path p = gmDir.resolve(fn).normalize();
                if (p.startsWith(gmDir) && Files.isRegularFile(p)) {
                    return Files.readAllBytes(p);
                }
            }
            return null;
        }
        String fullUrl = u.startsWith("http")
                ? u
                : (config.getPythonBaseUrl() + (u.startsWith("/v1/") ? u : (u.startsWith("/") ? "/v1" + u : "/v1/" + u)));
        HttpRequest dlReq = HttpRequest.newBuilder().uri(URI.create(fullUrl)).timeout(Duration.ofSeconds(60)).GET().build();
        HttpResponse<byte[]> dlResp = httpClient.send(dlReq, HttpResponse.BodyHandlers.ofByteArray());
        if (dlResp.statusCode() == 200 && dlResp.body().length > 0) {
            return dlResp.body();
        }
        return null;
    }

    public byte[] readMergedBytes(String filename) throws IOException {
        if (filename == null || filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
            return null;
        }
        Path p = mergedDir.resolve(filename).normalize();
        if (!p.startsWith(mergedDir) || !Files.isRegularFile(p)) return null;
        return Files.readAllBytes(p);
    }

    public String resolveFfmpegExecutable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").start();
            if (p.waitFor() == 0) return "ffmpeg";
        } catch (Exception ignored) {
        }
        // Tim ffmpeg trong .venv cua muse2api (imageio-ffmpeg)
        Path venvBins = Paths.get("muse2api", "packages", "backend", ".venv",
                "Lib", "site-packages", "imageio_ffmpeg", "binaries").toAbsolutePath();
        if (Files.isDirectory(venvBins)) {
            try (var s = Files.list(venvBins)) {
                var found = s.filter(Files::isRegularFile)
                        .filter(f -> f.getFileName().toString().toLowerCase().contains("ffmpeg"))
                        .findFirst();
                if (found.isPresent()) return found.get().toString();
            } catch (IOException ignored) {
            }
        }
        Path cFfmpeg = Paths.get("C:\\ffmpeg\\bin\\ffmpeg.exe");
        if (Files.isRegularFile(cFfmpeg)) return cFfmpeg.toString();
        return null;
    }

    private String callMuseChat(Map<String, Object> body, String apiKey) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
        if (apiKey != null && !apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Muse AI từ chối lên kịch bản (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        Map<String, Object> root = LocalJson.parseObject(resp.body());
        if (root.get("choices") instanceof List<?> choices && !choices.isEmpty()) {
            if (choices.get(0) instanceof Map<?, ?> c0 && c0.get("message") instanceof Map<?, ?> msg) {
                Object content = msg.get("content");
                if (content != null) return String.valueOf(content);
            }
        }
        throw new IllegalStateException("Không đọc được nội dung kịch bản từ Muse AI.");
    }

    private String callMuseImage(String prompt, String aspectRatio, String apiKey)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "muse-image");
        body.put("prompt", prompt);
        body.put("aspect_ratio", aspectRatio.isEmpty() ? "1:1" : aspectRatio);
        body.put("n", 1);
        body.put("response_format", "url");

        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/images/generations"))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
        if (apiKey != null && !apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
            Map<String, Object> root = LocalJson.parseObject(resp.body());
            if (root.get("data") instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> item) {
                Object url = item.get("url");
                if (url != null) return String.valueOf(url);
            }
        }
        return "";
    }

    private static Map<String, Object> parseJsonFromAssistant(String raw) {
        String s = raw == null ? "" : raw.trim();
        int firstBrace = s.indexOf('{');
        int lastBrace = s.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            s = s.substring(firstBrace, lastBrace + 1);
        }
        return LocalJson.parseObject(s);
    }

    private static int durationToScenes(String dur) {
        return switch (dur.toLowerCase()) {
            case "20s" -> 2;
            case "30s" -> 3;
            case "2p", "2m" -> 12;
            default -> 6; // 1p
        };
    }

    private static String formatSrtTime(int totalSec) {
        int h = totalSec / 3600;
        int m = (totalSec % 3600) / 60;
        int s = totalSec % 60;
        return String.format("%02d:%02d:%02d,000", h, m, s);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> listSavedScripts() {
        synchronized (scriptsLock) {
            List<Map<String, Object>> all = loadSavedScripts();
            return Map.of("ok", true, "scripts", all);
        }
    }

    public Map<String, Object> saveScript(Map<String, Object> input) throws IOException {
        synchronized (scriptsLock) {
            List<Map<String, Object>> all = loadSavedScripts();
            String id = LocalJson.getString(input, "id", "").trim();
            String movieTitle = LocalJson.getString(input, "movieTitle", "").trim();
            if (movieTitle.isEmpty()) {
                throw new IllegalArgumentException("Vui lòng nhập TÊN PHIM trước khi lưu.");
            }
            Map<String, Object> target = null;
            if (!id.isEmpty()) {
                for (Map<String, Object> s : all) {
                    if (id.equals(LocalJson.getString(s, "id", ""))) {
                        target = s;
                        break;
                    }
                }
            }
            if (target == null) {
                id = "scr_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10);
                target = new LinkedHashMap<>();
                target.put("id", id);
                target.put("createdAt", System.currentTimeMillis());
                all.add(0, target);
            }
            target.putAll(input);
            target.put("id", id);
            target.put("updatedAt", System.currentTimeMillis());
            Files.createDirectories(scriptsFile.getParent());
            Files.writeString(scriptsFile, LocalJson.stringify(all), StandardCharsets.UTF_8);
            return Map.of("ok", true, "script", target);
        }
    }

    public Map<String, Object> deleteSavedScript(String id) throws IOException {
        synchronized (scriptsLock) {
            List<Map<String, Object>> all = loadSavedScripts();
            boolean removed = all.removeIf(s -> id.equals(LocalJson.getString(s, "id", "")));
            if (!removed) {
                throw new IllegalArgumentException("Không tìm thấy kịch bản: " + id);
            }
            Files.writeString(scriptsFile, LocalJson.stringify(all), StandardCharsets.UTF_8);
            return Map.of("ok", true, "id", id);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadSavedScripts() {
        if (!Files.isRegularFile(scriptsFile)) return new ArrayList<>();
        try {
            Object parsed = LocalJson.parse(Files.readString(scriptsFile, StandardCharsets.UTF_8));
            if (parsed instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) out.add(new LinkedHashMap<>((Map<String, Object>) m));
                }
                return out;
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>();
    }

    private static int getInt(Map<String, Object> m, String k, int fallback) {
        Object v = m.get(k);
        return (v instanceof Number n) ? n.intValue() : fallback;
    }
}
