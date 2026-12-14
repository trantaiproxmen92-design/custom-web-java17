package com.museportal;

import java.io.ByteArrayOutputStream;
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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Dich vu San xuat hang loat & Clone Video (FB Reel / YouTube Short / MP4):
 * - Phan tich video nguon bang yt-dlp + ffmpeg + Muse AI
 * - Len kich ban hang loat theo danh sach san pham
 * - Dung Storyboard (Anh phan canh Pan/Zoom + Giong TV) hoac ghep Video goc Muse AI theo do phan giai
 */
public final class BatchStudioService {
    private final PortalConfig config;
    private final HttpClient httpClient;
    private final CharacterVaultService characterVault;
    private final ScriptStudioService scriptStudio;
    private final Path batchDir;
    private final Path uploadsDir;
    private final Path clonesDir;
    private final Path mergedDir;
    private final Path batchesFile;
    private final Object lock = new Object();
    private final java.util.concurrent.ExecutorService scenePool = java.util.concurrent.Executors.newFixedThreadPool(24, r -> {
        Thread t = new Thread(r, "batch-scene-worker");
        t.setDaemon(true);
        return t;
    });

    public BatchStudioService(
            PortalConfig config,
            HttpClient httpClient,
            CharacterVaultService characterVault,
            ScriptStudioService scriptStudio) {
        this.config = config;
        this.httpClient = httpClient;
        this.characterVault = characterVault;
        this.scriptStudio = scriptStudio;
        this.batchDir = Paths.get("data", "batch").toAbsolutePath();
        this.uploadsDir = this.batchDir.resolve("uploads");
        this.clonesDir = this.batchDir.resolve("clones");
        this.mergedDir = Paths.get("data", "merged").toAbsolutePath();
        this.batchesFile = this.batchDir.resolve("batches.json");
        try {
            Files.createDirectories(this.uploadsDir);
            Files.createDirectories(this.clonesDir);
            Files.createDirectories(this.mergedDir);
        } catch (IOException ignored) {
        }
    }

    public Map<String, Object> listBatches() {
        return Map.of("ok", true, "items", loadBatchItems());
    }

    public Map<String, Object> saveBatch(Map<String, Object> body) throws IOException {
        synchronized (lock) {
            List<Map<String, Object>> items = loadBatchItems();
            String rawId = LocalJson.getString(body, "id", "").trim();
            final String id = rawId.isEmpty() ? ("batch_" + UUID.randomUUID().toString().substring(0, 8)) : rawId;
            Map<String, Object> entry = new LinkedHashMap<>(body);
            entry.put("id", id);
            entry.put("updatedAt", System.currentTimeMillis());
            if (!entry.containsKey("createdAt")) {
                entry.put("createdAt", System.currentTimeMillis());
            }
            items.removeIf(x -> id.equals(LocalJson.getString(x, "id", "")));
            items.add(0, entry);
            if (items.size() > 40) items = new ArrayList<>(items.subList(0, 40));
            Files.writeString(batchesFile, LocalJson.stringify(Map.of("items", items)), StandardCharsets.UTF_8);
            return Map.of("ok", true, "id", id, "item", entry);
        }
    }

    public Map<String, Object> deleteBatch(String id) throws IOException {
        synchronized (lock) {
            List<Map<String, Object>> items = loadBatchItems();
            boolean removed = items.removeIf(x -> id.equals(LocalJson.getString(x, "id", "")));
            Files.writeString(batchesFile, LocalJson.stringify(Map.of("items", items)), StandardCharsets.UTF_8);
            return Map.of("ok", true, "deleted", removed);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadBatchItems() {
        synchronized (lock) {
            try {
                if (!Files.isRegularFile(batchesFile)) return new ArrayList<>();
                Map<String, Object> root = LocalJson.parseObject(Files.readString(batchesFile, StandardCharsets.UTF_8));
                List<Map<String, Object>> out = new ArrayList<>();
                if (root.get("items") instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m) out.add(new LinkedHashMap<>((Map<String, Object>) m));
                    }
                }
                return out;
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }
    }

    public Map<String, Object> saveUpload(Map<String, Object> body) throws IOException {
        String filename = LocalJson.getString(body, "filename", "upload.bin").trim();
        String dataUrl = LocalJson.getString(body, "dataUrl", "").trim();
        if (dataUrl.isEmpty()) {
            return Map.of("ok", false, "error", "Thiếu dữ liệu file upload");
        }
        String b64 = dataUrl;
        int comma = dataUrl.indexOf(',');
        if (comma >= 0) b64 = dataUrl.substring(comma + 1);
        byte[] bytes = Base64.getDecoder().decode(b64);

        String ext = "";
        int dot = filename.lastIndexOf('.');
        if (dot >= 0) ext = filename.substring(dot).replaceAll("[^a-zA-Z0-9.]", "");
        if (ext.isEmpty()) ext = ".bin";
        String safeName = "up_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 6) + ext;
        Path dest = uploadsDir.resolve(safeName);
        Files.write(dest, bytes);
        return Map.of("ok", true, "filename", safeName, "url", "/batch-uploads/" + safeName, "size", bytes.length);
    }

    public byte[] readUploadBytes(String filename) throws IOException {
        if (filename == null || filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
            return null;
        }
        Path p = uploadsDir.resolve(filename).normalize();
        if (!p.startsWith(uploadsDir) || !Files.isRegularFile(p)) return null;
        return Files.readAllBytes(p);
    }

    /**
     * Phan tich video nguon (link FB Reel / YouTube Short hoac file MP4 upload)
     * bang yt-dlp + ffmpeg trich xuat khung hinh + Muse AI phan tich cau truc.
     */
    public Map<String, Object> analyzeCloneSource(Map<String, Object> req, String apiKey) throws Exception {
        String sourceUrl = LocalJson.getString(req, "sourceUrl", "").trim();
        String uploadedFile = LocalJson.getString(req, "uploadedFile", "").trim();
        String manualNotes = LocalJson.getString(req, "manualNotes", "").trim();
        boolean isAffiliate = Boolean.TRUE.equals(req.get("isAffiliate"));

        StringBuilder metaInfo = new StringBuilder();
        List<String> keyframeDataUrls = new ArrayList<>();
        Path downloadedVideo = null;

        if (!uploadedFile.isEmpty()) {
            Path p = uploadsDir.resolve(Paths.get(uploadedFile).getFileName().toString()).normalize();
            if (p.startsWith(uploadsDir) && Files.isRegularFile(p)) {
                downloadedVideo = p;
                metaInfo.append("Video tải lên từ máy: ").append(p.getFileName()).append("\n");
            }
        } else if (!sourceUrl.isEmpty()) {
            metaInfo.append("Link video nguồn: ").append(sourceUrl).append("\n");
            Path ytdlp = resolveYtDlpExecutable();
            if (ytdlp != null) {
                try {
                    String outPrefix = "clone_" + System.currentTimeMillis();
                    Path outTpl = clonesDir.resolve(outPrefix + ".%(ext)s");
                    ProcessBuilder pb = new ProcessBuilder(
                            ytdlp.toString(),
                            "--no-playlist",
                            "--max-filesize", "80M",
                            "-f", "mp4/best[height<=720]/best",
                            "--write-info-json",
                            "-o", outTpl.toString(),
                            sourceUrl
                    );
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    String ytOut = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    boolean finished = p.waitFor(90, java.util.concurrent.TimeUnit.SECONDS);
                    if (finished) {
                        downloadedVideo = findDownloadedFile(outPrefix, ".mp4", ".webm", ".mkv", ".mov");
                        Path infoJson = findDownloadedFile(outPrefix, ".info.json");
                        if (infoJson != null && Files.isRegularFile(infoJson)) {
                            Map<String, Object> info = LocalJson.parseObject(Files.readString(infoJson, StandardCharsets.UTF_8));
                            String title = LocalJson.getString(info, "title", "");
                            String desc = LocalJson.getString(info, "description", "");
                            String uploader = LocalJson.getString(info, "uploader", "");
                            if (!title.isEmpty()) metaInfo.append("Tiêu đề gốc: ").append(title).append("\n");
                            if (!uploader.isEmpty()) metaInfo.append("Kênh/Tác giả: ").append(uploader).append("\n");
                            if (!desc.isEmpty()) {
                                metaInfo.append("Mô tả gốc: ").append(desc.length() > 600 ? desc.substring(0, 600) : desc).append("\n");
                            }
                        }
                        if (downloadedVideo == null && !ytOut.isBlank()) {
                            metaInfo.append("Ghi chú yt-dlp: ").append(ytOut.length() > 300 ? ytOut.substring(0, 300) : ytOut).append("\n");
                        }
                    }
                } catch (Exception ex) {
                    metaInfo.append("Không tải được video gốc trực tiếp (").append(ex.getMessage()).append("), phân tích theo link & mô tả.\n");
                }
            } else {
                metaInfo.append("Chưa có yt-dlp, phân tích theo link & mô tả.\n");
            }
        }

        String cloneAudioFile = "";
        if (downloadedVideo != null) {
            keyframeDataUrls = extractKeyframes(downloadedVideo, 4);
            cloneAudioFile = extractAudioTrack(downloadedVideo);
        }
        if (!manualNotes.isEmpty()) {
            metaInfo.append("Ghi chú thêm của người dùng: ").append(manualNotes).append("\n");
        }

        String sysPrompt = isAffiliate
                ? """
                Bạn là chuyên gia phân tích video ngắn bán hàng Affiliate (Facebook Reels, YouTube Shorts, TikTok) tại Việt Nam.
                Hãy phân tích video nguồn (dựa trên thông tin/khung hình kèm theo) để tạo MẪU CLONE phục vụ sản xuất hàng loạt cho nhiều sản phẩm khác nhau.
                TRẢ VỀ DUY NHẤT JSON HỢP LỆ (không markdown, không giải thích ngoài JSON):
                {
                  "hook": "Câu/hình ảnh mở đầu giữ chân người xem 3 giây đầu",
                  "style": "Phong cách hình ảnh, nhịp cắt cảnh, tông giọng đọc, ánh sáng",
                  "sceneStructure": "Cấu trúc các cảnh mẫu (ví dụ: Cảnh 1 Hook -> Cảnh 2 Nỗi đau -> Cảnh 3 Giải pháp/Sản phẩm -> Cảnh 4 CTA)",
                  "suggestedSceneCount": 4,
                  "cloneTemplate": "Hướng dẫn chi tiết cách dựng lại công thức video này cho từng sản phẩm mới"
                }
                """
                : """
                Bạn là chuyên gia phân tích video ngắn giải trí/viral (Facebook Reels, YouTube Shorts, TikTok).
                Hãy quan sát thật kỹ các khung hình và thông tin video nguồn (nhân vật là ai/con gì, đang làm hành động gì, nhảy múa/biểu cảm/bối cảnh/âm nhạc ra sao) để tạo MẪU CLONE tái hiện đúng nội dung & không khí video đó (KHÔNG bịa đặt sang bán hàng hay giới thiệu sản phẩm nếu video gốc không phải bán hàng).
                TRẢ VỀ DUY NHẤT JSON HỢP LỆ (không markdown, không giải thích ngoài JSON):
                {
                  "hook": "Mô tả chính xác cảnh/hành động mở đầu 3 giây đầu trong video gốc",
                  "style": "Phong cách hình ảnh, nhân vật/con vật, bối cảnh, chuyển động, nhịp điệu",
                  "sceneStructure": "Cấu trúc diễn biến các cảnh theo đúng video gốc",
                  "suggestedSceneCount": 4,
                  "cloneTemplate": "Mô tả chi tiết hành động nhân vật, góc máy, bối cảnh để Muse AI tái hiện lại tương tự"
                }
                """;

        List<Object> userContent = new ArrayList<>();
        userContent.add(Map.of("type", "text", "text",
                "Hãy phân tích video nguồn sau và trả về JSON cấu trúc clone:\n" + metaInfo));
        for (String dataUrl : keyframeDataUrls) {
            userContent.add(Map.of("type", "image_url", "image_url", Map.of("url", dataUrl)));
        }

        Map<String, Object> chatReq = new LinkedHashMap<>();
        chatReq.put("model", "muse-spark");
        chatReq.put("stream", false);
        chatReq.put("temperature", 0.65);
        chatReq.put("messages", List.of(
                Map.of("role", "system", "content", sysPrompt),
                Map.of("role", "user", "content", userContent)
        ));

        String raw = "";
        String chatErr = "";
        try {
            raw = callMuseChat(chatReq, apiKey);
        } catch (Exception ex) {
            chatErr = ex.getMessage() != null ? ex.getMessage() : "Lỗi Muse AI chat";
        }
        Map<String, Object> analysis = parseJsonFromReply(raw);
        boolean aiAnalyzed = !analysis.isEmpty();
        if (analysis.isEmpty()) {
            analysis = new LinkedHashMap<>();
            if (isAffiliate) {
                analysis.put("hook", "Mở đầu bằng câu hỏi đánh trúng nhu cầu thực tế trong 3 giây đầu");
                analysis.put("style", "Nhịp nhanh, cận cảnh sản phẩm + nhân vật trải nghiệm thực tế, phụ đề to rõ");
                analysis.put("sceneStructure", "Cảnh 1: Hook gây chú ý -> Cảnh 2: Vấn đề thường gặp -> Cảnh 3: Giới thiệu sản phẩm -> Cảnh 4: Kết quả & CTA");
                analysis.put("suggestedSceneCount", 4);
                analysis.put("cloneTemplate", raw.isBlank() ? "Dựng 4 cảnh theo nhịp ngắn viral FB Reel / YT Short." : raw);
            } else {
                String cleanMeta = metaInfo.toString().replaceAll("(?m)^Link video nguồn:.*\\R?", "").trim();
                analysis.put("hook", cleanMeta.isEmpty() ? "Tái hiện cảnh mở đầu đúng theo khung hình tham chiếu từ video gốc" : cleanMeta.lines().findFirst().orElse("Tái hiện cảnh mở đầu theo video gốc"));
                analysis.put("style", "Giữ đúng nhân vật/chủ thể, hành động, ánh sáng và nhịp chuyển động từ 4 khung hình gốc");
                analysis.put("sceneStructure", "Cảnh 1: Mở đầu theo khung hình gốc -> Cảnh 2-3: Diễn biến chính & chuyển động -> Cảnh 4: Cao trào kết thúc");
                analysis.put("suggestedSceneCount", 4);
                analysis.put("cloneTemplate", (manualNotes.isEmpty() ? "Dựng video bám sát 100% khung hình tham chiếu & chuyển động của video gốc." : manualNotes));
            }
        }

        return Map.of(
                "ok", true,
                "aiAnalyzed", aiAnalyzed,
                "aiError", chatErr,
                "downloaded", downloadedVideo != null,
                "keyframesCount", keyframeDataUrls.size(),
                "keyframeDataUrls", keyframeDataUrls,
                "cloneAudioFile", cloneAudioFile,
                "metaText", metaInfo.toString(),
                "analysis", analysis
        );
    }

    /**
     * Len kich ban cho 1 san pham trong danh sach san xuat hang loat Affiliate.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> planItemScript(Map<String, Object> req, String apiKey) throws Exception {
        String productName = LocalJson.getString(req, "productName", "Sản phẩm").trim();
        String productDesc = LocalJson.getString(req, "productDesc", "").trim();
        String affiliateLink = LocalJson.getString(req, "affiliateLink", "").trim();
        String originalPrice = LocalJson.getString(req, "originalPrice", "").trim();
        String salePrice = LocalJson.getString(req, "salePrice", "").trim();
        String discountBadge = LocalJson.getString(req, "discountBadge", "").trim();
        String ctaText = LocalJson.getString(req, "ctaText", "Bấm giỏ hàng góc trái").trim();
        String affiliateStyle = LocalJson.getString(req, "affiliateStyle", "review").trim();
        boolean isAffiliate = !(req.get("isAffiliate") instanceof Boolean b) || b;
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        String voiceGender = LocalJson.getString(req, "voiceGender", "female").trim();
        String renderMode = LocalJson.getString(req, "renderMode", "storyboard").trim();
        String characterMode = LocalJson.getString(req, "characterMode", "auto").trim();
        String backgroundMode = LocalJson.getString(req, "backgroundMode", "auto").trim();
        String backgroundDesc = LocalJson.getString(req, "backgroundDesc", "").trim();
        String cloneTemplate = LocalJson.getString(req, "cloneTemplate", "").trim();
        int sceneCount = Math.max(2, Math.min(getInt(req, "sceneCount", 4), 8));

        String styleDesc = switch (affiliateStyle.toLowerCase()) {
            case "unboxing" -> "Mở hộp / Unboxing: tạo sự háo hức khi khui hộp, soi chi tiết chất liệu và phụ kiện";
            case "flash_sale" -> "Săn Deal / Flash Sale: nhấn mạnh giá hời, ưu đãi có hạn, tạo cảm giác FOMO chốt đơn nhanh";
            case "pain_solution" -> "Giải quyết nỗi đau -> Giải pháp: nêu vấn đề khó chịu hằng ngày ở cảnh 1, đưa sản phẩm ra giải quyết dứt điểm";
            case "before_after" -> "So sánh Trước - Sau: đối chiếu rõ rệt kết quả trước và sau khi dùng sản phẩm";
            default -> "Review chân thực (Trải nghiệm): chia sẻ tự nhiên như người dùng thật, nêu điểm thích nhất và lưu ý";
        };

        List<String> charTags = new ArrayList<>();
        if (req.get("characterTags") instanceof List<?> list) {
            for (Object o : list) {
                String t = String.valueOf(o).trim();
                if (!t.isEmpty()) charTags.add(t);
            }
        }
        List<Map<String, Object>> vaultChars = "vault".equalsIgnoreCase(characterMode)
                ? characterVault.findByTags(charTags)
                : List.of();

        StringBuilder charCtx = new StringBuilder();
        for (Map<String, Object> c : vaultChars) {
            charCtx.append("- ").append(LocalJson.getString(c, "tag", "")).append(" (")
                    .append(LocalJson.getString(c, "name", "")).append("): ")
                    .append(LocalJson.getString(c, "description", "")).append("\n");
        }
        if (charCtx.isEmpty()) {
            charCtx.append("Tự động sáng tạo nhân vật người Việt tự nhiên, phù hợp với sản phẩm.\n");
        }

        String bgCtx = "custom".equalsIgnoreCase(backgroundMode) && !backgroundDesc.isEmpty()
                ? backgroundDesc
                : "Tự động chọn bối cảnh đời thực đẹp, phù hợp với sản phẩm (phòng khách sáng sủa, bàn làm việc, quán cà phê, studio...)";

        String sysPrompt = isAffiliate
                ? """
                Bạn là chuyên gia sản xuất video bán hàng Affiliate (TikTok Shop, Shopee Video, FB Reels, YT Shorts) tại Việt Nam.
                Hãy viết kịch bản chi tiết gồm %d cảnh theo phong cách: %s.
                YÊU CẦU:
                - Lời thoại tiếng Việt tự nhiên (12-22 chữ/cảnh, đọc trong khoảng 4-6 giây), giọng %s, cảnh cuối phải lồng ghép khéo léo lời kêu gọi hành động (CTA: "%s").
                - Mô tả hình ảnh (visualPrompt) rõ ràng, giữ đồng nhất nhân vật và bối cảnh xuyên suốt các cảnh, phù hợp tỉ lệ %s và chế độ %s.
                - Xuất kèm Caption đăng bài thu hút, Hashtag chuẩn SEO và Mẫu bình luận ghim gắn link Affiliate.
                - Trả về DUY NHẤT JSON HỢP LỆ:
                {
                  "title": "Tiêu đề ngắn gọn cho video sản phẩm",
                  "hook": "Câu hook mở đầu",
                  "caption": "Caption đăng bài hấp dẫn có emoji và kêu gọi mua hàng",
                  "hashtags": "#review #sanpham #affiliatetiktok #dealhot",
                  "pinnedComment": "Mẫu bình luận ghim ngắn gọn kèm chỗ gắn link mua hàng chính hãng",
                  "scenes": [
                    {
                      "index": 1,
                      "durationSec": 5,
                      "visualPrompt": "Mô tả chi tiết khung hình, nhân vật, sản phẩm, bối cảnh, ánh sáng, góc máy...",
                      "narration": "Lời thoại đọc voiceover tiếng Việt",
                      "subtitle": "Phụ đề hiển thị ngắn gọn chuẩn dấu tiếng Việt"
                    }
                  ]
                }
                """.formatted(
                sceneCount,
                styleDesc,
                "male".equalsIgnoreCase(voiceGender) ? "Nam truyền cảm" : "Nữ tự nhiên",
                ctaText,
                aspectRatio,
                "muse_video".equalsIgnoreCase(renderMode) ? "Video chuyển động Muse AI" : "Ảnh phân cảnh Storyboard"
        )
                : """
                Bạn là đạo diễn sáng tạo video ngắn viral (Facebook Reels, YouTube Shorts, TikTok) tại Việt Nam.
                Hãy viết 1 kịch bản biến thể mới gồm %d cảnh bám sát công thức Clone từ video mẫu (giữ nhịp dựng, hook và cấu trúc nhưng làm mới góc nhìn/nội dung).
                YÊU CẦU:
                - Lời thoại tiếng Việt tự nhiên (12-22 chữ/cảnh, đọc trong khoảng 4-6 giây), giọng %s, cuốn hút từ 3 giây đầu.
                - Mô tả hình ảnh (visualPrompt) rõ ràng, giữ đồng nhất nhân vật và bối cảnh xuyên suốt các cảnh, phù hợp tỉ lệ %s và chế độ %s.
                - Trả về DUY NHẤT JSON HỢP LỆ:
                {
                  "title": "Tiêu đề ngắn gọn cho video",
                  "hook": "Câu hook mở đầu",
                  "scenes": [
                    {
                      "index": 1,
                      "durationSec": 5,
                      "visualPrompt": "Mô tả chi tiết khung hình, nhân vật, bối cảnh, ánh sáng, góc máy...",
                      "narration": "Lời thoại đọc voiceover tiếng Việt",
                      "subtitle": "Phụ đề hiển thị ngắn gọn chuẩn dấu tiếng Việt"
                    }
                  ]
                }
                """.formatted(
                sceneCount,
                "male".equalsIgnoreCase(voiceGender) ? "Nam truyền cảm" : "Nữ tự nhiên",
                aspectRatio,
                "muse_video".equalsIgnoreCase(renderMode) ? "Video chuyển động Muse AI" : "Ảnh phân cảnh Storyboard"
        );

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("Sản phẩm: ").append(productName).append("\n");
        if (!productDesc.isEmpty()) userPrompt.append("Mô tả / Điểm nổi bật: ").append(productDesc).append("\n");
        if (!originalPrice.isEmpty()) userPrompt.append("Giá gốc: ").append(originalPrice).append("\n");
        if (!salePrice.isEmpty()) userPrompt.append("Giá Sale: ").append(salePrice).append("\n");
        if (!discountBadge.isEmpty()) userPrompt.append("Ưu đãi / Voucher: ").append(discountBadge).append("\n");
        if (!affiliateLink.isEmpty()) userPrompt.append("Link Affiliate: ").append(affiliateLink).append("\n");
        userPrompt.append("Nhân vật:\n").append(charCtx);
        userPrompt.append("Bối cảnh: ").append(bgCtx).append("\n");
        if (!cloneTemplate.isEmpty()) {
            userPrompt.append("Công thức Clone từ video mẫu cần bám sát:\n").append(cloneTemplate).append("\n");
        }

        Map<String, Object> chatReq = new LinkedHashMap<>();
        chatReq.put("model", "muse-spark");
        chatReq.put("stream", false);
        chatReq.put("temperature", 0.7);
        chatReq.put("messages", List.of(
                Map.of("role", "system", "content", sysPrompt),
                Map.of("role", "user", "content", userPrompt.toString())
        ));

        String raw = "";
        try {
            raw = callMuseChat(chatReq, apiKey);
        } catch (Exception ignored) {
        }
        Map<String, Object> plan = parseJsonFromReply(raw);
        if (plan.isEmpty() || !(plan.get("scenes") instanceof List<?> sList) || sList.isEmpty()) {
            List<Map<String, Object>> fallbackScenes = new ArrayList<>();
            for (int i = 1; i <= sceneCount; i++) {
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("index", i);
                sc.put("durationSec", 5);
                if (isAffiliate) {
                    sc.put("visualPrompt", "Cảnh " + i + ": Giới thiệu " + productName + " trong bối cảnh " + bgCtx + ", ánh sáng điện ảnh, tỉ lệ " + aspectRatio);
                    String line = i == 1
                            ? ("Bạn đã thử " + productName + " chưa? Giá hôm nay cực hời luôn!")
                            : (i == sceneCount
                                ? ("Đặt ngay " + productName + " tại " + ctaText + " kẻo hết deal nhé!")
                                : (productName + " giúp trải nghiệm hằng ngày tiện lợi và chất lượng hơn hẳn."));
                    sc.put("narration", line);
                    sc.put("subtitle", line);
                } else {
                    String cloneHint = cloneTemplate.isEmpty() ? productName : cloneTemplate;
                    sc.put("visualPrompt", "Cảnh " + i + ": Tái hiện chuyển động và chủ thể bám sát khung hình tham chiếu (" + cloneHint + "), ánh sáng tự nhiên, tỉ lệ " + aspectRatio);
                    sc.put("narration", "");
                    sc.put("subtitle", "");
                }
                fallbackScenes.add(sc);
            }
            plan = new LinkedHashMap<>();
            plan.put("title", productName);
            plan.put("hook", isAffiliate ? ("Khám phá ngay " + productName) : productName);
            plan.put("scenes", fallbackScenes);
        }

        if (isAffiliate) {
            if (LocalJson.getString(plan, "caption", "").isEmpty()) {
                plan.put("caption", "🔥 " + productName + (salePrice.isEmpty() ? "" : " chỉ còn " + salePrice) + " — " + ctaText + "!");
            }
            if (LocalJson.getString(plan, "hashtags", "").isEmpty()) {
                plan.put("hashtags", "#review #affiliate #sandead #xuhuong");
            }
            if (LocalJson.getString(plan, "pinnedComment", "").isEmpty()) {
                plan.put("pinnedComment", "👉 Link mua " + productName + " chính hãng giá ưu đãi ở đây nhé: " + (affiliateLink.isEmpty() ? "[Dán link Affiliate]" : affiliateLink));
            }
        }

        // Dinh kem danh sach anh tham chieu tu Kho nhan vat neu co
        List<String> charRefUrls = new ArrayList<>();
        for (Map<String, Object> c : vaultChars) {
            String u = LocalJson.getString(c, "imageUrl", "");
            if (!u.isEmpty()) charRefUrls.add(u);
        }
        plan.put("characterRefUrls", charRefUrls);
        return Map.of("ok", true, "plan", plan);
    }

    /**
     * Dung 1 video Storyboard hoan chinh (Sinh anh tung canh + Giong doc TV + Pan/Zoom ffmpeg + ghep MP4).
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> renderStoryboardItem(Map<String, Object> req, String apiKey) throws Exception {
        String ffmpeg = scriptStudio.resolveFfmpegExecutable();
        if (ffmpeg == null) {
            return Map.of("ok", false, "error", "Không tìm thấy ffmpeg trong hệ thống hoặc .venv.");
        }

        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        String resolution = LocalJson.getString(req, "resolution", "1080p").trim();
        String voiceId = LocalJson.getString(req, "voiceId", "").trim();
        String voiceGender = LocalJson.getString(req, "voiceGender", "female").trim();
        String itemTitle = LocalJson.getString(req, "title", "batch-storyboard").trim();
        if (voiceId.isEmpty()) {
            voiceId = resolveDefaultVoiceId(voiceGender, apiKey);
        }

        List<Map<String, Object>> scenes = new ArrayList<>();
        if (req.get("scenes") instanceof List<?> rawScenes) {
            for (Object o : rawScenes) {
                if (o instanceof Map<?, ?> m) scenes.add((Map<String, Object>) m);
            }
        }
        if (scenes.isEmpty()) {
            return Map.of("ok", false, "error", "Danh sách cảnh trống.");
        }

        List<String> refImages = collectReferenceDataUrls(req);
        int[] dims = resolveDimensions(aspectRatio, resolution);
        int width = dims[0];
        int height = dims[1];

        Path workDir = Files.createTempDirectory("muse-storyboard-");
        final String fVoiceId = voiceId;
        Path[] clipArr = new Path[scenes.size()];
        @SuppressWarnings("unchecked")
        Map<String, Object>[] sceneOutArr = new Map[scenes.size()];
        java.util.concurrent.atomic.AtomicReference<String> sceneErr = new java.util.concurrent.atomic.AtomicReference<>("");

        java.util.concurrent.CompletionService<Void> ecs = new java.util.concurrent.ExecutorCompletionService<>(scenePool);
        List<java.util.concurrent.Future<Void>> futs = new ArrayList<>();
        for (int idx = 0; idx < scenes.size(); idx++) {
            final int i = idx;
            futs.add(ecs.submit(() -> {
                Map<String, Object> sc = scenes.get(i);
                String visualPrompt = LocalJson.getString(sc, "visualPrompt", itemTitle);
                String narration = LocalJson.getString(sc, "narration", "").trim();
                int fallbackDur = Math.max(3, Math.min(getInt(sc, "durationSec", 5), 15));

                Path imgPath = workDir.resolve("scene_" + i + ".png");
                String imgUrl = generateSceneImage(visualPrompt, aspectRatio, refImages, imgPath, apiKey);
                if (!Files.isRegularFile(imgPath)) {
                    sceneErr.compareAndSet("", "Không tạo được ảnh cho cảnh " + (i + 1) + " (Muse AI không trả về dữ liệu ảnh).");
                    return null;
                }

                Path audioPath = workDir.resolve("voice_" + i + ".mp3");
                boolean hasAudio = false;
                double durSec = fallbackDur;
                if (!narration.isEmpty() && !fVoiceId.isEmpty()) {
                    hasAudio = generateSpeechAudio(narration, fVoiceId, audioPath, apiKey);
                    if (hasAudio) {
                        double probed = probeDurationSeconds(ffmpeg, audioPath);
                        if (probed > 0.5) durSec = probed + 0.45;
                    }
                }

                Path clipPath = workDir.resolve("clip_" + i + ".mp4");
                renderKenBurnsClip(ffmpeg, imgPath, hasAudio ? audioPath : null, clipPath, width, height, durSec, i);
                clipArr[i] = clipPath;

                Map<String, Object> scOut = new LinkedHashMap<>(sc);
                scOut.put("imageUrl", imgUrl);
                scOut.put("durationSec", Math.round(durSec * 10.0) / 10.0);
                sceneOutArr[i] = scOut;
                return null;
            }));
        }
        for (int idx = 0; idx < futs.size(); idx++) {
            try {
                ecs.take().get();
            } catch (Exception ex) {
                sceneErr.compareAndSet("", "Lỗi dựng cảnh: " + (ex.getCause() != null ? ex.getCause().getMessage() : ex.getMessage()));
            }
        }
        if (!sceneErr.get().isEmpty()) {
            return Map.of("ok", false, "error", sceneErr.get());
        }
        List<Path> sceneClips = new ArrayList<>();
        List<Map<String, Object>> renderedScenes = new ArrayList<>();
        for (int i = 0; i < scenes.size(); i++) {
            if (clipArr[i] == null || sceneOutArr[i] == null) {
                return Map.of("ok", false, "error", "Không tạo đủ cảnh cho " + itemTitle);
            }
            sceneClips.add(clipArr[i]);
            renderedScenes.add(sceneOutArr[i]);
        }

        // 4. Ghep cac clip thanh 1 video hoan chinh trong data/merged
        String safePrefix = itemTitle.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (safePrefix.isEmpty()) safePrefix = "batch";
        String outName = safePrefix + "-" + System.currentTimeMillis() + ".mp4";
        Path outPath = mergedDir.resolve(outName);
        concatClips(ffmpeg, workDir, sceneClips, outPath);
        applyAffiliatePostProcess(ffmpeg, workDir, outPath, renderedScenes, req, width, height);

        return Map.of(
                "ok", true,
                "url", "/merged/" + outName,
                "filename", outName,
                "resolution", width + "x" + height,
                "scenes", renderedScenes
        );
    }

    /**
     * Ghep danh sach video clip (tu che do Muse Video goc) theo dung do phan giai da chon.
     */
    public Map<String, Object> mergeVideoClips(Map<String, Object> req) throws Exception {
        String ffmpeg = scriptStudio.resolveFfmpegExecutable();
        if (ffmpeg == null) {
            return Map.of("ok", false, "error", "Không tìm thấy ffmpeg trong hệ thống hoặc .venv.");
        }
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        String resolution = LocalJson.getString(req, "resolution", "1080p").trim();
        String title = LocalJson.getString(req, "title", "batch-video").trim();

        List<String> urls = new ArrayList<>();
        if (req.get("videoUrls") instanceof List<?> raw) {
            for (Object o : raw) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) urls.add(s);
            }
        }
        if (urls.isEmpty()) {
            return Map.of("ok", false, "error", "Chưa có video cảnh nào để ghép.");
        }

        int[] dims = resolveDimensions(aspectRatio, resolution);
        Path workDir = Files.createTempDirectory("muse-batch-merge-");
        List<Path> normClips = new ArrayList<>();
        for (int i = 0; i < urls.size(); i++) {
            String u = urls.get(i);
            String fullUrl = u.startsWith("http") ? u : (config.getPythonBaseUrl() + (u.startsWith("/v1/") ? u : "/v1" + u));
            HttpResponse<byte[]> dl = httpClient.send(
                    HttpRequest.newBuilder().uri(URI.create(fullUrl)).timeout(Duration.ofSeconds(60)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (dl.statusCode() != 200 || dl.body().length == 0) continue;

            Path rawClip = workDir.resolve("raw_" + i + ".mp4");
            Files.write(rawClip, dl.body());
            Path scaledClip = workDir.resolve("norm_" + i + ".mp4");
            String vf = "scale=" + dims[0] + ":" + dims[1] + ":force_original_aspect_ratio=decrease,pad="
                    + dims[0] + ":" + dims[1] + ":(ow-iw)/2:(oh-ih)/2,setsar=1";
            runProcess(List.of(
                    ffmpeg, "-y", "-i", rawClip.toString(),
                    "-vf", vf,
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-ar", "44100", "-ac", "2",
                    scaledClip.toString()
            ), 120);
            if (Files.isRegularFile(scaledClip)) normClips.add(scaledClip);
        }
        if (normClips.isEmpty()) {
            return Map.of("ok", false, "error", "Không tải được clip nào để ghép.");
        }

        String safePrefix = title.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (safePrefix.isEmpty()) safePrefix = "batch";
        String outName = safePrefix + "-" + System.currentTimeMillis() + ".mp4";
        Path outPath = mergedDir.resolve(outName);
        concatClips(ffmpeg, workDir, normClips, outPath);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> scenes = req.get("scenes") instanceof List<?> sl ? (List<Map<String, Object>>) sl : List.of();
        applyAffiliatePostProcess(ffmpeg, workDir, outPath, scenes, req, dims[0], dims[1]);

        return Map.of(
                "ok", true,
                "url", "/merged/" + outName,
                "filename", outName,
                "resolution", dims[0] + "x" + dims[1]
        );
    }

    public static int[] resolveDimensions(String aspectRatio, String resolution) {
        int shortEdge = 1080;
        if ("720p".equalsIgnoreCase(resolution)) shortEdge = 720;
        else if ("1440p".equalsIgnoreCase(resolution) || "2k".equalsIgnoreCase(resolution)) shortEdge = 1440;

        if ("16:9".equals(aspectRatio)) {
            int w = ((int) Math.round(shortEdge * 16.0 / 9.0)) & ~1;
            return new int[]{w, shortEdge};
        }
        if ("1:1".equals(aspectRatio)) {
            return new int[]{shortEdge, shortEdge};
        }
        int h = ((int) Math.round(shortEdge * 16.0 / 9.0)) & ~1;
        return new int[]{shortEdge, h};
    }

    private Path resolveYtDlpExecutable() {
        Path venvExe = Paths.get("muse2api", "packages", "backend", ".venv", "Scripts", "yt-dlp.exe").toAbsolutePath();
        if (Files.isRegularFile(venvExe)) return venvExe;
        try {
            Process p = new ProcessBuilder("yt-dlp", "--version").start();
            if (p.waitFor() == 0) return Paths.get("yt-dlp");
        } catch (Exception ignored) {
        }
        return null;
    }

    private Path findDownloadedFile(String prefix, String... exts) throws IOException {
        try (var s = Files.list(clonesDir)) {
            List<Path> candidates = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith(prefix))
                    .toList();
            for (String ext : exts) {
                for (Path c : candidates) {
                    if (c.getFileName().toString().toLowerCase().endsWith(ext)) return c;
                }
            }
        }
        return null;
    }

    private List<String> extractKeyframes(Path videoPath, int maxFrames) {
        List<String> out = new ArrayList<>();
        String ffmpeg = scriptStudio.resolveFfmpegExecutable();
        if (ffmpeg == null) return out;
        try {
            Path tmp = Files.createTempDirectory("clone-frames-");
            runProcess(List.of(
                    ffmpeg, "-y", "-i", videoPath.toString(),
                    "-vf", "fps=1/3,scale=512:-1",
                    "-frames:v", String.valueOf(maxFrames),
                    tmp.resolve("frame_%02d.jpg").toString()
            ), 30);
            try (var s = Files.list(tmp)) {
                List<Path> frames = s.filter(Files::isRegularFile).sorted().toList();
                for (Path f : frames) {
                    byte[] bytes = Files.readAllBytes(f);
                    out.add("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private List<String> collectReferenceDataUrls(Map<String, Object> req) {
        List<String> out = new ArrayList<>();
        if (req.get("referenceImages") instanceof List<?> list) {
            for (Object o : list) {
                String u = String.valueOf(o).trim();
                if (u.isEmpty()) continue;
                if (u.startsWith("data:")) {
                    out.add(u);
                } else if (u.startsWith("/character-images/")) {
                    String dataUrl = characterVault.getImageDataUrlIfLocal(u);
                    if (!dataUrl.isEmpty()) out.add(dataUrl);
                } else if (u.startsWith("/batch-uploads/")) {
                    try {
                        String fn = u.substring("/batch-uploads/".length());
                        byte[] b = readUploadBytes(fn);
                        if (b != null && b.length > 0) {
                            String mime = fn.toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg";
                            out.add("data:" + mime + ";base64," + Base64.getEncoder().encodeToString(b));
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private String generateSceneImage(
            String prompt, String aspectRatio, List<String> refImages, Path dest, String apiKey)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "muse-image");
        body.put("prompt", prompt);
        body.put("n", 1);
        body.put("size", aspectRatio);
        if (!refImages.isEmpty()) {
            body.put("images", refImages.subList(0, Math.min(refImages.size(), 3)));
        }

        String lastErr = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest.Builder reqB = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/images/generations"))
                    .timeout(Duration.ofMinutes(2))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
            if (apiKey != null && !apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

            HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> parsed = LocalJson.parseObject(resp.body());
                if (parsed.get("data") instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
                    Map<String, Object> firstMap = (Map<String, Object>) first;
                    String url = LocalJson.getString(firstMap, "url", "");
                    if (!url.isEmpty()) {
                        String full = url.startsWith("http")
                                ? url
                                : (config.getPythonBaseUrl() + (url.startsWith("/v1/") ? url : "/v1" + url));
                        HttpResponse<byte[]> dl = httpClient.send(
                                HttpRequest.newBuilder().uri(URI.create(full)).timeout(Duration.ofSeconds(30)).GET().build(),
                                HttpResponse.BodyHandlers.ofByteArray());
                        if (dl.statusCode() == 200 && dl.body().length > 0) {
                            Files.write(dest, dl.body());
                            return url.startsWith("/v1/media/") ? url.substring(3) : url;
                        }
                    }
                    String b64 = LocalJson.getString(firstMap, "b64_json", "");
                    if (!b64.isEmpty()) {
                        byte[] imgBytes = Base64.getDecoder().decode(b64);
                        if (imgBytes.length > 0) {
                            Files.write(dest, imgBytes);
                            return "";
                        }
                    }
                }
            } else {
                lastErr = "HTTP " + resp.statusCode() + ": " + resp.body();
            }
            if (attempt == 0) Thread.sleep(1500);
        }
        if (!lastErr.isEmpty()) {
            throw new IOException("Muse AI tạo ảnh lỗi (" + (lastErr.length() > 180 ? lastErr.substring(0, 180) : lastErr) + ")");
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private String resolveDefaultVoiceId(String gender, String apiKey) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/audio/voices?language=vi"))
                    .timeout(Duration.ofSeconds(15))
                    .GET();
            if (apiKey != null && !apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> root = LocalJson.parseObject(resp.body());
                Object raw = root.get("voices");
                if (!(raw instanceof List<?>)) raw = root.get("data");
                if (raw instanceof List<?> list) {
                    String want = "male".equalsIgnoreCase(gender) ? "male" : "female";
                    String fallback = "";
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> vm = (Map<String, Object>) m;
                        String id = LocalJson.getString(vm, "id", "");
                        if (fallback.isEmpty()) fallback = id;
                        String g = LocalJson.getString(vm, "gender", "").toLowerCase();
                        String name = LocalJson.getString(vm, "name", "").toLowerCase();
                        if (g.contains(want) || ("male".equals(want) && name.contains("nam")) || ("female".equals(want) && (name.contains("nữ") || name.contains("nu")))) {
                            return id;
                        }
                    }
                    return fallback;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private boolean generateSpeechAudio(String text, String voiceId, Path dest, String apiKey) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", "muse-tts");
            body.put("input", text);
            body.put("voice", voiceId);
            body.put("response_format", "mp3");
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/audio/speech"))
                    .timeout(Duration.ofSeconds(45))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
            if (apiKey != null && !apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
            HttpResponse<byte[]> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body().length > 100) {
                Files.write(dest, resp.body());
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private double probeDurationSeconds(String ffmpeg, Path mediaFile) {
        try {
            ProcessBuilder pb = new ProcessBuilder(ffmpeg, "-i", mediaFile.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            var matcher = java.util.regex.Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)").matcher(out);
            if (matcher.find()) {
                double h = Double.parseDouble(matcher.group(1));
                double m = Double.parseDouble(matcher.group(2));
                double s = Double.parseDouble(matcher.group(3));
                return h * 3600 + m * 60 + s;
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    private void renderKenBurnsClip(
            String ffmpeg, Path imgPath, Path audioPath, Path outClip, int w, int h, double durSec, int idx)
            throws IOException, InterruptedException {
        int fps = 30;
        int frames = Math.max(30, (int) Math.ceil(durSec * fps));
        // Xen ke zoom-in va pan nhe giua cac canh de video sinh dong
        String zoomExpr = (idx % 2 == 0)
                ? "min(zoom+0.0012,1.15)"
                : "if(lte(zoom,1.0),1.15,max(1.001,zoom-0.0012))";
        String vf = "scale=" + (w * 2) + ":" + (h * 2) + ":force_original_aspect_ratio=increase,"
                + "crop=" + (w * 2) + ":" + (h * 2) + ","
                + "zoompan=z='" + zoomExpr + "':x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)':d=" + frames
                + ":s=" + w + "x" + h + ":fps=" + fps + ",setsar=1";

        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");
        cmd.add("-loop");
        cmd.add("1");
        cmd.add("-i");
        cmd.add(imgPath.toString());
        if (audioPath != null && Files.isRegularFile(audioPath)) {
            cmd.add("-i");
            cmd.add(audioPath.toString());
        } else {
            cmd.add("-f");
            cmd.add("lavfi");
            cmd.add("-i");
            cmd.add("anullsrc=channel_layout=stereo:sample_rate=44100");
        }
        cmd.add("-vf");
        cmd.add(vf);
        cmd.add("-t");
        cmd.add(String.format(java.util.Locale.US, "%.2f", durSec));
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add("veryfast");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-ar");
        cmd.add("44100");
        cmd.add("-ac");
        cmd.add("2");
        cmd.add("-shortest");
        cmd.add(outClip.toString());

        int code = runProcess(cmd, 120);
        if (code != 0 || !Files.isRegularFile(outClip)) {
            throw new IOException("Lỗi render cảnh Storyboard bằng ffmpeg (exit " + code + ")");
        }
    }

    private void concatClips(String ffmpeg, Path workDir, List<Path> clips, Path outPath)
            throws IOException, InterruptedException {
        Path listFile = workDir.resolve("concat.txt");
        StringBuilder sb = new StringBuilder();
        for (Path p : clips) {
            sb.append("file '").append(p.toAbsolutePath().toString().replace("'", "'\\''")).append("'\n");
        }
        Files.writeString(listFile, sb.toString(), StandardCharsets.UTF_8);

        int code = runProcess(List.of(
                ffmpeg, "-y", "-f", "concat", "-safe", "0",
                "-i", listFile.toString(),
                "-c", "copy",
                outPath.toString()
        ), 120);
        if (code != 0 || !Files.isRegularFile(outPath)) {
            // Fallback re-encode neu stream khac tham so
            code = runProcess(List.of(
                    ffmpeg, "-y", "-f", "concat", "-safe", "0",
                    "-i", listFile.toString(),
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-ar", "44100", "-ac", "2",
                    outPath.toString()
            ), 180);
            if (code != 0 || !Files.isRegularFile(outPath)) {
                throw new IOException("Lỗi ghép video bằng ffmpeg (exit " + code + ")");
            }
        }
    }

    private int runProcess(List<String> cmd, int timeoutSec) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        boolean ok = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
        if (!ok) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }

    @SuppressWarnings("unchecked")
    private String callMuseChat(Map<String, Object> body, String apiKey) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
        if (apiKey != null && !apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Muse AI lỗi (" + resp.statusCode() + "): " + resp.body());
        }
        Map<String, Object> parsed = LocalJson.parseObject(resp.body());
        if (parsed.get("choices") instanceof List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> ch0
                && ((Map<String, Object>) ch0).get("message") instanceof Map<?, ?> msg) {
            return LocalJson.getString((Map<String, Object>) msg, "content", "").trim();
        }
        return "";
    }

    private static Map<String, Object> parseJsonFromReply(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        String s = raw.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                return LocalJson.parseObject(s.substring(start, end + 1));
            } catch (Exception ignored) {
            }
        }
        return Map.of();
    }

    /**
     * Burn-in phu de tieng Viet, badge Gia Sale / CTA, va chen anh san pham that o cuoi video neu duoc bat.
     */
    private void applyAffiliatePostProcess(
            String ffmpeg,
            Path workDir,
            Path videoPath,
            List<Map<String, Object>> scenes,
            Map<String, Object> req,
            int width,
            int height) {
        boolean burnSubtitles = Boolean.TRUE.equals(req.get("burnSubtitles"));
        boolean showPriceBadge = Boolean.TRUE.equals(req.get("showPriceBadge"));
        boolean overlayProductImage = Boolean.TRUE.equals(req.get("overlayProductImage"));
        boolean keepOriginalAudio = Boolean.TRUE.equals(req.get("keepOriginalAudio"));
        String originalAudioMode = LocalJson.getString(req, "originalAudioMode", "mix").trim();
        String cloneAudioFile = LocalJson.getString(req, "cloneAudioFile", "").trim();
        String salePrice = LocalJson.getString(req, "salePrice", "").trim();
        String discountBadge = LocalJson.getString(req, "discountBadge", "").trim();
        String ctaText = LocalJson.getString(req, "ctaText", "").trim();
        String productImageUrl = LocalJson.getString(req, "productImageUrl", "").trim();

        // Luon luu file .srt cung ten de phuc vu Export ZIP
        Path srtSidecar = Paths.get(videoPath.toString().replaceAll("\\.mp4$", ".srt"));
        if (!scenes.isEmpty()) {
            try {
                Files.writeString(srtSidecar, buildSrtFromScenes(scenes), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }

        if (burnSubtitles || showPriceBadge || overlayProductImage) {
            try {
            List<String> vfParts = new ArrayList<>();
            if (burnSubtitles && Files.isRegularFile(srtSidecar)) {
                String escapedSrt = srtSidecar.toAbsolutePath().toString()
                        .replace("\\", "/")
                        .replace(":", "\\:")
                        .replace("'", "\\'");
                vfParts.add("subtitles='" + escapedSrt + "':force_style='Fontsize=17,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,BackColour=&H80000000,BorderStyle=3,Outline=1,Alignment=2,MarginV=36'");
            }
            if (showPriceBadge && (!salePrice.isEmpty() || !discountBadge.isEmpty() || !ctaText.isEmpty())) {
                StringBuilder badge = new StringBuilder();
                if (!discountBadge.isEmpty()) badge.append(discountBadge).append(" ");
                if (!salePrice.isEmpty()) badge.append(salePrice).append(" ");
                if (!ctaText.isEmpty()) badge.append("| ").append(ctaText);
                String safeText = badge.toString().trim()
                        .replace("\\", "\\\\")
                        .replace(":", "\\:")
                        .replace("'", "\\'")
                        .replace("%", "\\%");
                String fontOpt = Files.isRegularFile(Paths.get("C:/Windows/Fonts/arial.ttf"))
                        ? "fontfile='C\\:/Windows/Fonts/arial.ttf':"
                        : "";
                vfParts.add("drawbox=x=24:y=28:w=iw-48:h=58:color=black@0.62:t=fill");
                vfParts.add("drawtext=" + fontOpt + "text='" + safeText + "':fontcolor=yellow:fontsize="
                        + Math.max(22, width / 32) + ":x=(w-text_w)/2:y=44");
            }

            Path prodImgPath = null;
            if (overlayProductImage && !productImageUrl.isEmpty()) {
                if (productImageUrl.startsWith("/batch-uploads/")) {
                    byte[] bytes = readUploadBytes(productImageUrl.substring("/batch-uploads/".length()));
                    if (bytes != null && bytes.length > 0) {
                        prodImgPath = workDir.resolve("prod_overlay.png");
                        Files.write(prodImgPath, bytes);
                    }
                }
            }

            Path tempOut = workDir.resolve("post_" + System.currentTimeMillis() + ".mp4");
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpeg);
            cmd.add("-y");
            cmd.add("-i");
            cmd.add(videoPath.toString());

            if (prodImgPath != null && Files.isRegularFile(prodImgPath)) {
                double totalDur = probeDurationSeconds(ffmpeg, videoPath);
                double startAt = Math.max(0.0, totalDur - 4.0);
                int thumbSize = Math.max(180, width / 4);
                cmd.add("-i");
                cmd.add(prodImgPath.toString());
                String baseChain = vfParts.isEmpty() ? "[0:v]null[vbase]" : ("[0:v]" + String.join(",", vfParts) + "[vbase]");
                String filterComplex = baseChain + ";[1:v]scale=" + thumbSize + ":" + thumbSize
                        + ":force_original_aspect_ratio=decrease[pimg];[vbase][pimg]overlay=W-w-28:H-h-140:enable='gte(t,"
                        + String.format(java.util.Locale.US, "%.2f", startAt) + ")'[vout]";
                cmd.add("-filter_complex");
                cmd.add(filterComplex);
                cmd.add("-map");
                cmd.add("[vout]");
                cmd.add("-map");
                cmd.add("0:a?");
            } else if (!vfParts.isEmpty()) {
                cmd.add("-vf");
                cmd.add(String.join(",", vfParts));
            }
            if ((prodImgPath != null && Files.isRegularFile(prodImgPath)) || !vfParts.isEmpty()) {
                cmd.add("-c:v");
                cmd.add("libx264");
                cmd.add("-preset");
                cmd.add("veryfast");
                cmd.add("-pix_fmt");
                cmd.add("yuv420p");
                cmd.add("-c:a");
                cmd.add("copy");
                cmd.add(tempOut.toString());

                if (runProcess(cmd, 180) == 0 && Files.isRegularFile(tempOut)) {
                    Files.copy(tempOut, videoPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (Exception ignored) {
        }
        }

        if (keepOriginalAudio && !cloneAudioFile.isEmpty()) {
            applyOriginalAudioTrack(ffmpeg, workDir, videoPath, cloneAudioFile, originalAudioMode);
        }
    }

    private String extractAudioTrack(Path videoPath) {
        String ffmpeg = scriptStudio.resolveFfmpegExecutable();
        if (ffmpeg == null) return "";
        try {
            String outName = "clone_audio_" + System.currentTimeMillis() + ".mp3";
            Path outAudio = clonesDir.resolve(outName);
            int code = runProcess(List.of(
                    ffmpeg, "-y", "-i", videoPath.toString(),
                    "-vn", "-acodec", "libmp3lame", "-q:a", "4",
                    outAudio.toString()
            ), 60);
            if (code == 0 && Files.isRegularFile(outAudio) && Files.size(outAudio) > 512) {
                return outName;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private void applyOriginalAudioTrack(
            String ffmpeg, Path workDir, Path videoPath, String cloneAudioFile, String mode) {
        try {
            String safeName = Paths.get(cloneAudioFile).getFileName().toString();
            Path audioPath = clonesDir.resolve(safeName).normalize();
            if (!audioPath.startsWith(clonesDir) || !Files.isRegularFile(audioPath)) return;

            Path tempOut = workDir.resolve("aud_" + System.currentTimeMillis() + ".mp4");
            int code = -1;
            if (!"replace".equalsIgnoreCase(mode)) {
                // Tron nhac goc lam nhac nen nhe (25%) duoi am thanh moi
                code = runProcess(List.of(
                        ffmpeg, "-y",
                        "-i", videoPath.toString(),
                        "-stream_loop", "-1", "-i", audioPath.toString(),
                        "-filter_complex", "[1:a]volume=0.25[bg];[0:a][bg]amix=inputs=2:duration=first:dropout_transition=2[aout]",
                        "-map", "0:v", "-map", "[aout]",
                        "-c:v", "copy", "-c:a", "aac", "-ar", "44100", "-ac", "2", "-shortest",
                        tempOut.toString()
                ), 120);
            }
            if (code != 0 || !Files.isRegularFile(tempOut)) {
                // Thay the 100% am thanh goc (hoac fallback neu video moi khong co audio)
                code = runProcess(List.of(
                        ffmpeg, "-y",
                        "-i", videoPath.toString(),
                        "-stream_loop", "-1", "-i", audioPath.toString(),
                        "-map", "0:v", "-map", "1:a",
                        "-c:v", "copy", "-c:a", "aac", "-ar", "44100", "-ac", "2", "-shortest",
                        tempOut.toString()
                ), 120);
            }
            if (code == 0 && Files.isRegularFile(tempOut)) {
                Files.copy(tempOut, videoPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {
        }
    }

    public static String buildSrtFromScenes(List<Map<String, Object>> scenes) {
        StringBuilder sb = new StringBuilder();
        double cursor = 0.0;
        for (int i = 0; i < scenes.size(); i++) {
            Map<String, Object> sc = scenes.get(i);
            double dur = 5.0;
            Object dObj = sc.get("durationSec");
            if (dObj instanceof Number n && n.doubleValue() > 0.5) dur = n.doubleValue();
            String sub = LocalJson.getString(sc, "subtitle", "");
            if (sub.isEmpty()) sub = LocalJson.getString(sc, "narration", "");
            if (sub.isEmpty()) sub = "Cảnh " + (i + 1);
            sb.append(i + 1).append("\n")
                    .append(formatSrtTime(cursor)).append(" --> ").append(formatSrtTime(cursor + dur)).append("\n")
                    .append(sub.trim()).append("\n\n");
            cursor += dur;
        }
        return sb.toString();
    }

    private static String formatSrtTime(double sec) {
        long msTotal = Math.round(Math.max(0.0, sec) * 1000.0);
        long h = msTotal / 3600000;
        long m = (msTotal % 3600000) / 60000;
        long s = (msTotal % 60000) / 1000;
        long ms = msTotal % 1000;
        return String.format("%02d:%02d:%02d,%03d", h, m, s, ms);
    }

    /**
     * Trich xuat thong tin san pham tu link Shopee/TikTok/Lazada/Web bang HTTP + Muse AI.
     */
    public Map<String, Object> fetchProductFromUrl(Map<String, Object> req, String apiKey) {
        String url = LocalJson.getString(req, "url", "").trim();
        if (url.isEmpty()) {
            return Map.of("ok", false, "error", "Vui lòng nhập link sản phẩm.");
        }
        String htmlSnippet = "";
        try {
            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 400 && resp.body() != null) {
                String body = resp.body();
                StringBuilder meta = new StringBuilder();
                var mTitle = java.util.regex.Pattern.compile("<title[^>]*>(.*?)</title>", java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL).matcher(body);
                if (mTitle.find()) meta.append("Title: ").append(mTitle.group(1).replaceAll("\\s+", " ").trim()).append("\n");
                var mOg = java.util.regex.Pattern.compile("<meta[^>]+(?:property|name)=[\"'](og:title|og:description|description|product:price:amount)[\"'][^>]+content=[\"']([^\"']*)[\"']", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(body);
                while (mOg.find()) {
                    meta.append(mOg.group(1)).append(": ").append(mOg.group(2)).append("\n");
                }
                htmlSnippet = meta.toString();
            }
        } catch (Exception ignored) {
        }

        try {
            String sys = """
                    Bạn là trợ lý trích xuất dữ liệu sản phẩm Affiliate Việt Nam.
                    Dựa vào URL và metadata trang web (nếu có), hãy suy luận/chuẩn hóa thông tin sản phẩm.
                    Trả về DUY NHẤT JSON:
                    {"name":"Tên sản phẩm ngắn gọn","desc":"Điểm nổi bật ngắn gọn","originalPrice":"","salePrice":"","discountBadge":""}
                    """;
            Map<String, Object> chatReq = new LinkedHashMap<>();
            chatReq.put("model", "muse-spark");
            chatReq.put("stream", false);
            chatReq.put("temperature", 0.4);
            chatReq.put("messages", List.of(
                    Map.of("role", "system", "content", sys),
                    Map.of("role", "user", "content", "URL: " + url + "\nMetadata:\n" + htmlSnippet)
            ));
            Map<String, Object> parsed = parseJsonFromReply(callMuseChat(chatReq, apiKey));
            if (!parsed.isEmpty()) {
                return Map.of("ok", true, "product", parsed);
            }
        } catch (Exception ignored) {
        }
        return Map.of("ok", true, "product", Map.of("name", "Sản phẩm từ link", "desc", url));
    }

    /**
     * Xuat goi ZIP hang loat Affiliate gom: Video MP4 + file .srt + affiliate-summary.csv (UTF-8 BOM).
     */
    @SuppressWarnings("unchecked")
    public byte[] exportAffiliateZip(Map<String, Object> req) throws IOException {
        List<Map<String, Object>> items = new ArrayList<>();
        if (req.get("items") instanceof List<?> raw) {
            for (Object o : raw) {
                if (o instanceof Map<?, ?> m) items.add((Map<String, Object>) m);
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        StringBuilder csv = new StringBuilder("\uFEFF");
        csv.append("STT,Ten San Pham,Link Affiliate,Gia Goc,Gia Sale,Giam Gia,CTA,Caption,Hashtag,Comment Ghim,File Video\r\n");

        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            int stt = 1;
            for (Map<String, Object> item : items) {
                String name = LocalJson.getString(item, "name", "SanPham_" + stt);
                String link = LocalJson.getString(item, "affiliateLink", "");
                String origPrice = LocalJson.getString(item, "originalPrice", "");
                String salePrice = LocalJson.getString(item, "salePrice", "");
                String discount = LocalJson.getString(item, "discountBadge", "");
                String cta = LocalJson.getString(item, "ctaText", "");
                String videoUrl = LocalJson.getString(item, "videoUrl", "");
                Map<String, Object> plan = item.get("plan") instanceof Map<?, ?> pm ? (Map<String, Object>) pm : Map.of();
                String caption = LocalJson.getString(plan, "caption", "");
                String hashtags = LocalJson.getString(plan, "hashtags", "");
                String pinned = LocalJson.getString(plan, "pinnedComment", "");

                String videoFileEntry = "";
                if (videoUrl.startsWith("/merged/")) {
                    String fn = videoUrl.substring("/merged/".length());
                    byte[] vidBytes = scriptStudio.readMergedBytes(fn);
                    if (vidBytes != null && vidBytes.length > 0) {
                        videoFileEntry = stt + "_" + fn;
                        zos.putNextEntry(new ZipEntry("videos/" + videoFileEntry));
                        zos.write(vidBytes);
                        zos.closeEntry();

                        String srtName = fn.replaceAll("\\.mp4$", ".srt");
                        byte[] srtBytes = scriptStudio.readMergedBytes(srtName);
                        if (srtBytes == null && plan.get("scenes") instanceof List<?> scList) {
                            srtBytes = buildSrtFromScenes((List<Map<String, Object>>) scList).getBytes(StandardCharsets.UTF_8);
                        }
                        if (srtBytes != null) {
                            zos.putNextEntry(new ZipEntry("subtitles/" + stt + "_" + srtName));
                            zos.write(srtBytes);
                            zos.closeEntry();
                        }
                    }
                }

                csv.append(stt).append(",")
                        .append(csvCell(name)).append(",")
                        .append(csvCell(link)).append(",")
                        .append(csvCell(origPrice)).append(",")
                        .append(csvCell(salePrice)).append(",")
                        .append(csvCell(discount)).append(",")
                        .append(csvCell(cta)).append(",")
                        .append(csvCell(caption)).append(",")
                        .append(csvCell(hashtags)).append(",")
                        .append(csvCell(pinned)).append(",")
                        .append(csvCell(videoFileEntry)).append("\r\n");
                stt++;
            }
            zos.putNextEntry(new ZipEntry("affiliate-summary.csv"));
            zos.write(csv.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    public static byte[] buildSampleCsv() {
        String sample = "\uFEFFTen San Pham,Mo Ta USP,Link Affiliate,Gia Goc,Gia Sale,Giam Gia,CTA\r\n"
                + "Noi chien khong dau Lock&Lock,Dung tich 5.5L giam 80% dau mo,https://shope.ee/sample1,2500000,1490000,-40%,Bam gio hang goc trai\r\n"
                + "Ban chai dien song am,Pin 14 ngay chong nuoc IPX7,https://vt.tiktok.com/sample2,690000,399000,-42%,Mua ngay keo het deal\r\n";
        return sample.getBytes(StandardCharsets.UTF_8);
    }

    private static String csvCell(String val) {
        if (val == null) return "\"\"";
        return "\"" + val.replace("\"", "\"\"").replace("\r", " ").replace("\n", " ") + "\"";
    }

    private static int getInt(Map<String, Object> map, String key, int fallback) {
        Object v = map.get(key);
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (Exception e) {
            return fallback;
        }
    }
}
