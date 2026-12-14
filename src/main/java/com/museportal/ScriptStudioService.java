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
        this.config = config;
        this.httpClient = httpClient;
        this.characterVault = characterVault;
        this.mergedDir = Paths.get("data", "merged").toAbsolutePath();
        this.scriptsFile = Paths.get("data", "scripts", "scripts.json").toAbsolutePath();
        try {
            Files.createDirectories(this.mergedDir);
            Files.createDirectories(this.scriptsFile.getParent());
        } catch (IOException ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> generatePlan(Map<String, Object> req, String apiKey) throws Exception {
        String movieTitle = LocalJson.getString(req, "movieTitle", "Phim ngắn mới").trim();
        String genre = LocalJson.getString(req, "genre", "Chính kịch (Đời thường)").trim();
        int episodeCount = Math.max(1, Math.min(getInt(req, "episodeCount", 1), 10));
        String epDuration = LocalJson.getString(req, "episodeDuration", "1p").trim();
        int scenesPerEp = durationToScenes(epDuration);
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        String message = LocalJson.getString(req, "message", "").trim();
        String customChars = LocalJson.getString(req, "customCharacters", "").trim();
        String consistencyGuide = LocalJson.getString(req, "consistencyGuide", "").trim();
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
                Bạn là Đạo diễn & Biên kịch phim ngắn tiếng Việt chuyên nghiệp.
                Hãy trả về DUY NHẤT một JSON hợp lệ (không giải thích ngoài JSON) theo đúng schema sau:
                {
                  "movieTitle": "...",
                  "characters": [
                    {"name": "...", "tag": "@...", "category": "Nhân vật", "description": "mô tả ngoại hình, trang phục, tính cách chi tiết để giữ đồng nhất", "fromVault": false}
                  ],
                  "episodes": [
                    {
                      "episodeNumber": 1,
                      "title": "Tên tập",
                      "titleCard": "Thẻ tên phim & tên tập ở đầu",
                      "hookEnd": "Câu gợi tò mò ở cuối tập",
                      "scenes": [
                        {
                          "sceneNumber": 1,
                          "timeRange": "00:00-00:10",
                          "visualPrompt": "Mô tả hình ảnh, góc máy, bối cảnh, ánh sáng, trang phục nhân vật chi tiết bằng tiếng Việt/Anh rõ ràng",
                          "dialogue": "Lời thoại ngắn đúng nhịp 4-5 chữ/giây (tối đa ~40 chữ cho 10 giây, hoặc rỗng nếu không thoại)",
                          "subtitle": "Phụ đề tiếng Việt chuẩn dấu hiển thị trên màn hình",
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
                : "\n                - Định hướng visualPrompt chuẩn phong cách 3D/hệ thống bắt buộc cho mọi cảnh & nhân vật:\n                  " + styleDirective;

        String userPrompt = String.format("""
                Tạo kịch bản chi tiết cho phim: "%s"
                - Thể loại: %s%s
                - Tỉ lệ khung hình: %s
                - Số lượng tập: %d tập
                - Mỗi tập chia đúng %d cảnh × 10 giây (tổng thời lượng %s/tập), có mốc giây chính xác (00:00-00:10, 00:10-00:20...).
                - Thông điệp phim: %s
                - Danh sách nhân vật có sẵn:
                %s
                - Yêu cầu giữ đồng nhất nhân vật: %s
                - Quy tắc bắt buộc:
                  1. Nếu danh sách nhân vật trống hoặc thiếu nhân vật phụ để câu chuyện trọn vẹn, hãy tự tạo thêm nhân vật mới với @tag rõ ràng và mô tả ngoại hình/trang phục chi tiết trong mảng "characters".
                  2. Mỗi cảnh đúng 10 giây, thoại ngắn gọn tự nhiên đúng nhịp 4-5 chữ/giây, phụ đề tiếng Việt chuẩn dấu.
                  3. Tập có thẻ tên phim/tên tập ở đầu (cảnh 1) và câu gợi tò mò ở cuối (hookEnd).
                  4. Bối cảnh, nhịp điệu, ánh sáng, phong cách hình ảnh phải đúng thể loại "%s".
                """,
                movieTitle, genre, styleLine, aspectRatio, episodeCount, scenesPerEp, epDuration,
                message.isEmpty() ? "(ấm áp, đời thường, tự nhiên)" : message,
                charContext.length() == 0 ? "(Chưa chọn nhân vật nào — hãy tự sáng tạo đầy đủ nhân vật phù hợp)" : charContext.toString(),
                consistencyGuide.isEmpty() ? "Giữ nguyên khuôn mặt, kiểu tóc, trang phục của từng @tag xuyên suốt mọi cảnh" : consistencyGuide,
                genre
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
        plan.put("aspectRatio", aspectRatio);
        plan.put("episodeDuration", epDuration);
        plan.put("scenesPerEpisode", scenesPerEp);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("plan", plan);
        return res;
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

    public String buildSceneVideoPrompt(Map<String, Object> req) {
        String movieTitle = LocalJson.getString(req, "movieTitle", "");
        String episodeTitle = LocalJson.getString(req, "episodeTitle", "");
        String titleCard = LocalJson.getString(req, "titleCard", "");
        String hookEnd = LocalJson.getString(req, "hookEnd", "");
        int sceneNumber = getInt(req, "sceneNumber", 1);
        int totalScenes = getInt(req, "totalScenes", 6);
        String timeRange = LocalJson.getString(req, "timeRange", "00:00-00:10");
        String visualPrompt = LocalJson.getString(req, "visualPrompt", "");
        String dialogue = LocalJson.getString(req, "dialogue", "");
        String subtitle = LocalJson.getString(req, "subtitle", "");
        String consistencyGuide = LocalJson.getString(req, "consistencyGuide", "");

        StringBuilder sb = new StringBuilder();
        sb.append("Cảnh ").append(sceneNumber).append("/").append(totalScenes)
                .append(" (").append(timeRange).append(") - Phim: ").append(movieTitle);
        if (!episodeTitle.isEmpty()) sb.append(" - ").append(episodeTitle);
        sb.append(".\n");

        if (sceneNumber == 1 && !titleCard.isEmpty()) {
            sb.append("[Thẻ tên phim/tên tập ở đầu]: \"").append(titleCard).append("\"\n");
        }
        if (!consistencyGuide.isEmpty()) {
            sb.append("[Giữ đồng nhất nhân vật]: ").append(consistencyGuide).append("\n");
        }
        sb.append("[Hình ảnh & hành động]: ").append(visualPrompt).append("\n");
        if (!dialogue.isEmpty()) {
            sb.append("[Thoại tiếng Việt đúng nhịp 4-5 chữ/giây]: \"").append(dialogue).append("\"\n");
        }
        if (!subtitle.isEmpty()) {
            sb.append("[Phụ đề tiếng Việt chuẩn dấu]: \"").append(subtitle).append("\"\n");
        }
        if (sceneNumber == totalScenes && !hookEnd.isEmpty()) {
            sb.append("[Câu gợi tò mò ở cuối]: \"").append(hookEnd).append("\"\n");
        }
        return sb.toString();
    }

    public String generateSrt(Map<String, Object> episode) {
        StringBuilder srt = new StringBuilder();
        if (!(episode.get("scenes") instanceof List<?> scenes)) {
            return "";
        }
        int idx = 1;
        for (int i = 0; i < scenes.size(); i++) {
            if (!(scenes.get(i) instanceof Map<?, ?> raw)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> sc = (Map<String, Object>) raw;
            String text = LocalJson.getString(sc, "subtitle", "").trim();
            if (text.isEmpty()) text = LocalJson.getString(sc, "dialogue", "").trim();
            if (text.isEmpty()) continue;
            int startSec = i * 10;
            int endSec = (i + 1) * 10;
            srt.append(idx++).append("\n")
                    .append(formatSrtTime(startSec)).append(" --> ").append(formatSrtTime(endSec)).append("\n")
                    .append(text).append("\n\n");
        }
        return srt.toString();
    }

    public Map<String, Object> mergeScenesFfmpeg(List<String> mediaUrls, String title) throws Exception {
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

        for (int i = 0; i < mediaUrls.size(); i++) {
            String u = mediaUrls.get(i).trim();
            if (u.isEmpty()) continue;
            String fullUrl = u.startsWith("http") ? u : (config.getPythonBaseUrl() + (u.startsWith("/v1/") ? u : "/v1" + u));
            HttpRequest dlReq = HttpRequest.newBuilder().uri(URI.create(fullUrl)).timeout(Duration.ofSeconds(60)).GET().build();
            HttpResponse<byte[]> dlResp = httpClient.send(dlReq, HttpResponse.BodyHandlers.ofByteArray());
            if (dlResp.statusCode() == 200 && dlResp.body().length > 0) {
                Path part = jobDir.resolve("part_" + i + ".mp4");
                Files.write(part, dlResp.body());
                localFiles.add(part);
                concatList.append("file '").append(part.toString().replace("'", "'\\''")).append("'\n");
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

        ProcessBuilder pb = new ProcessBuilder(
                ffmpegExe, "-y", "-f", "concat", "-safe", "0",
                "-i", listFile.toString(), "-c", "copy", outFile.toString()
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0 || !Files.isRegularFile(outFile)) {
            // Fallback re-encode neu cac canh khac codec/stream
            ProcessBuilder pb2 = new ProcessBuilder(
                    ffmpegExe, "-y", "-f", "concat", "-safe", "0",
                    "-i", listFile.toString(),
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "22",
                    "-c:a", "aac", outFile.toString()
            );
            pb2.redirectErrorStream(true);
            Process p2 = pb2.start();
            log = new String(p2.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            code = p2.waitFor();
        }
        if (code != 0 || !Files.isRegularFile(outFile)) {
            throw new IllegalStateException("ffmpeg ghép video thất bại: " + log);
        }

        return Map.of(
                "ok", true,
                "ffmpegAvailable", true,
                "url", "/merged/" + outName,
                "filename", outName,
                "message", "Đã ghép thành công " + localFiles.size() + " cảnh thành 1 tập hoàn chỉnh!"
        );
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
