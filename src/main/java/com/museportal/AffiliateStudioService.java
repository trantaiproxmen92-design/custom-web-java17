package com.museportal;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Loi Xuong Affiliate AI:
 * - Real-time SSE (/api/affiliate/events)
 * - Hang doi DAG da luong + Retry + Partial Scene Retry
 * - Soi anh tung phan loai mau bang Muse Vision (cache mien phi lan sau)
 * - Kho KOC da goc theo kenh + Copy nhay trend (toi da 12 clip/60s)
 * - Kho nhac trend + Non-destructive Audio Remix (<2s)
 */
public final class AffiliateStudioService {
    private final PortalConfig config;
    private final HttpClient httpClient;
    private final ScriptStudioService scriptStudio;
    private final AffiliatePresetCatalog presetCatalog;
    private final Supplier<String> apiKeySupplier;

    private final Path baseDir;
    private final Path kocsDir;
    private final Path musicDir;
    private final Path uploadsDir;
    private final Path rendersDir;
    private final Path danceCacheDir;
    private final Path productsFile;
    private final Path kocsFile;
    private final Path musicFile;
    private final Path jobsFile;
    private final Path danceWatchlistFile;
    private final Path danceCatalogFile;

    private final Object dataLock = new Object();
    private final CopyOnWriteArrayList<OutputStream> sseClients = new CopyOnWriteArrayList<>();
    private final ExecutorService workerPool = Executors.newFixedThreadPool(32, r -> {
        Thread t = new Thread(r, "affiliate-dag-worker");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService scenePool = Executors.newFixedThreadPool(36, r -> {
        Thread t = new Thread(r, "affiliate-scene-worker");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService danceCronScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "affiliate-dance-cron");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean queuePaused = false;
    private volatile boolean danceCronRunning = false;
    private volatile long lastDanceCronRunAt = 0L;
    private volatile java.util.function.Consumer<String> capabilityRouter;
    private volatile GoogleFlowAccountService googleAccounts;
    private volatile GoogleVideoTaskService googleVideoTasks;

    public void setCapabilityRouter(java.util.function.Consumer<String> router) {
        this.capabilityRouter = router;
    }

    public void setGoogleVideoServices(
            GoogleFlowAccountService googleAccounts,
            GoogleVideoTaskService googleVideoTasks) {
        this.googleAccounts = googleAccounts;
        this.googleVideoTasks = googleVideoTasks;
    }

    private void routeCapability(String capability) {
        java.util.function.Consumer<String> r = this.capabilityRouter;
        if (r != null) {
            try {
                r.accept(capability);
            } catch (ProxyShieldService.ShieldBlockedException e) {
                throw e;
            } catch (Exception ignored) {
            }
        }
    }

    public AffiliateStudioService(
            PortalConfig config,
            HttpClient httpClient,
            ScriptStudioService scriptStudio,
            Supplier<String> apiKeySupplier) {
        this.config = config;
        this.httpClient = httpClient;
        this.scriptStudio = scriptStudio;
        this.apiKeySupplier = apiKeySupplier;
        this.presetCatalog = new AffiliatePresetCatalog();
        this.baseDir = Paths.get("data", "affiliate").toAbsolutePath();
        this.kocsDir = baseDir.resolve("kocs");
        this.musicDir = baseDir.resolve("music");
        this.uploadsDir = baseDir.resolve("uploads");
        this.rendersDir = baseDir.resolve("renders");
        this.danceCacheDir = baseDir.resolve("dance_cache");
        this.productsFile = baseDir.resolve("products.json");
        this.kocsFile = baseDir.resolve("kocs.json");
        this.musicFile = baseDir.resolve("music.json");
        this.jobsFile = baseDir.resolve("jobs.json");
        this.danceWatchlistFile = baseDir.resolve("dance_watchlist.json");
        this.danceCatalogFile = baseDir.resolve("dance_catalog.json");
        try {
            Files.createDirectories(kocsDir);
            Files.createDirectories(musicDir);
            Files.createDirectories(uploadsDir);
            Files.createDirectories(rendersDir);
            Files.createDirectories(danceCacheDir);
        } catch (IOException ignored) {
        }
        seedDefaultDanceWatchlistIfEmpty();
        initDanceCronScheduler();
    }

    public AffiliatePresetCatalog getPresetCatalog() {
        return presetCatalog;
    }

    // ==================== HTTP & SSE ROUTER ====================

    public void handleHttp(HttpExchange exchange, String method, String path, String query) throws Exception {
        if ("/api/affiliate/events".equals(path) && "GET".equals(method)) {
            handleSseConnect(exchange);
            return;
        }
        if ("/api/affiliate/presets".equals(path) && "GET".equals(method)) {
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true, "formats", presetCatalog.listAllFormats()));
            return;
        }
        if ("/api/affiliate/products".equals(path) && "GET".equals(method)) {
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true, "products", loadList(productsFile, "products")));
            return;
        }
        if ("/api/affiliate/kocs".equals(path) && "GET".equals(method)) {
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true, "kocs", loadList(kocsFile, "kocs")));
            return;
        }
        if ("/api/affiliate/music".equals(path) && "GET".equals(method)) {
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true, "tracks", loadList(musicFile, "tracks")));
            return;
        }
        if ("/api/affiliate/jobs".equals(path) && "GET".equals(method)) {
            MuseApiProxy.sendJson(exchange, 200, Map.of(
                    "ok", true,
                    "paused", queuePaused,
                    "jobs", loadList(jobsFile, "jobs")));
            return;
        }
        if ("/api/affiliate/dance/watchlist".equals(path) && "GET".equals(method)) {
            MuseApiProxy.sendJson(exchange, 200, Map.of(
                    "ok", true,
                    "channels", loadList(danceWatchlistFile, "channels"),
                    "catalog", loadList(danceCatalogFile, "items"),
                    "cronRunning", danceCronRunning,
                    "lastCronRunAt", lastDanceCronRunAt));
            return;
        }
        if (path.startsWith("/api/affiliate/products/") && "DELETE".equals(method)) {
            String id = path.substring("/api/affiliate/products/".length());
            deleteById(productsFile, "products", id);
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            return;
        }
        if (path.startsWith("/api/affiliate/kocs/") && "DELETE".equals(method)) {
            String id = path.substring("/api/affiliate/kocs/".length());
            deleteById(kocsFile, "kocs", id);
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            return;
        }
        if (path.startsWith("/api/affiliate/music/") && "DELETE".equals(method)) {
            String id = path.substring("/api/affiliate/music/".length());
            deleteById(musicFile, "tracks", id);
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            return;
        }
        if (path.startsWith("/api/affiliate/dance/watchlist/") && "DELETE".equals(method)) {
            String id = path.substring("/api/affiliate/dance/watchlist/".length());
            deleteById(danceWatchlistFile, "channels", id);
            broadcastEvent("dance_watchlist_changed", Map.of("deletedId", id));
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            return;
        }
        if (path.startsWith("/api/affiliate/dance/catalog/") && "DELETE".equals(method)) {
            String id = path.substring("/api/affiliate/dance/catalog/".length());
            deleteById(danceCatalogFile, "items", id);
            broadcastEvent("dance_catalog_changed", Map.of("deletedId", id));
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            return;
        }
        if (path.startsWith("/api/affiliate/jobs/") && "DELETE".equals(method)) {
            String id = path.substring("/api/affiliate/jobs/".length());
            deleteById(jobsFile, "jobs", id);
            broadcastEvent("jobs_changed", Map.of("deletedId", id));
            MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            return;
        }

        if (!"POST".equals(method)) {
            MuseApiProxy.sendError(exchange, 405, "Chỉ hỗ trợ GET/POST/DELETE");
            return;
        }

        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = raw.length > 0
                ? LocalJson.parseObject(new String(raw, StandardCharsets.UTF_8))
                : Map.of();

        switch (path) {
            case "/api/affiliate/upload" -> MuseApiProxy.sendJson(exchange, 200, saveUploadFile(body));
            case "/api/affiliate/products/ingest" -> MuseApiProxy.sendJson(exchange, 200, ingestAndInspectProduct(body));
            case "/api/affiliate/presets/custom" -> MuseApiProxy.sendJson(exchange, 200, createAiCustomFormat(body));
            case "/api/affiliate/kocs/auto-design" -> MuseApiProxy.sendJson(exchange, 200, autoDesignKoc(body));
            case "/api/affiliate/kocs/create" -> MuseApiProxy.sendJson(exchange, 200, createOrGenerateKocSheet(body));
            case "/api/affiliate/sales/plan" -> MuseApiProxy.sendJson(exchange, 200, planSalesVideo(body));
            case "/api/affiliate/sales/submit" -> MuseApiProxy.sendJson(exchange, 200, submitSalesJobs(body));
            case "/api/affiliate/dance/scan" -> MuseApiProxy.sendJson(exchange, 200, scanTrendDance(body));
            case "/api/affiliate/dance/screen" -> MuseApiProxy.sendJson(exchange, 200, screenDanceSamplesEndpoint(body));
            case "/api/affiliate/dance/watchlist/add" -> MuseApiProxy.sendJson(exchange, 200, addDanceWatchlistChannel(body));
            case "/api/affiliate/dance/watchlist/run-now" -> MuseApiProxy.sendJson(exchange, 200, runDanceWatchlistCron(body));
            case "/api/affiliate/dance/catalog/clear" -> {
                saveList(danceCatalogFile, "items", List.of());
                broadcastEvent("dance_catalog_changed", Map.of("cleared", true));
                MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            }
            case "/api/affiliate/dance/submit" -> MuseApiProxy.sendJson(exchange, 200, submitDanceBatch(body));
            case "/api/affiliate/music/add" -> MuseApiProxy.sendJson(exchange, 200, addMusicTrack(body));
            case "/api/affiliate/music/remix" -> MuseApiProxy.sendJson(exchange, 200, remixJobAudioEndpoint(body));
            case "/api/affiliate/prompt/dispatch" -> MuseApiProxy.sendJson(exchange, 200, dispatchPromptBatch(body));
            case "/api/affiliate/jobs/pause" -> {
                queuePaused = Boolean.TRUE.equals(body.get("paused"));
                broadcastEvent("queue_state", Map.of("paused", queuePaused));
                MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true, "paused", queuePaused));
            }
            case "/api/affiliate/jobs/clear" -> {
                saveList(jobsFile, "jobs", List.of());
                broadcastEvent("jobs_changed", Map.of("cleared", true));
                MuseApiProxy.sendJson(exchange, 200, Map.of("ok", true));
            }
            case "/api/affiliate/jobs/retry-scene" -> MuseApiProxy.sendJson(exchange, 200, retryOrEditJobScene(body));
            case "/api/affiliate/jobs/retry" -> MuseApiProxy.sendJson(exchange, 200, retryFullJob(body));
            case "/api/affiliate/jobs/export-zip" -> {
                byte[] zip = exportJobsZip(body);
                Headers h = exchange.getResponseHeaders();
                h.set("Access-Control-Allow-Origin", "*");
                h.set("Content-Type", "application/zip");
                h.set("Content-Disposition", "attachment; filename=\"xuong-affiliate-ai.zip\"");
                exchange.sendResponseHeaders(200, zip.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(zip);
                }
            }
            default -> MuseApiProxy.sendError(exchange, 404, "Endpoint không tồn tại: " + path);
        }
    }

    public void serveAffiliateMedia(HttpExchange exchange, String subPath) throws IOException {
        if (subPath == null || subPath.contains("..")) {
            MuseApiProxy.sendError(exchange, 403, "Đường dẫn không hợp lệ");
            return;
        }
        String clean = subPath.startsWith("/") ? subPath.substring(1) : subPath;
        Path p = baseDir.resolve(clean).normalize();
        if (!p.startsWith(baseDir) || !Files.isRegularFile(p)) {
            MuseApiProxy.sendError(exchange, 404, "Không tìm thấy media Affiliate");
            return;
        }
        byte[] bytes = Files.readAllBytes(p);
        String lower = clean.toLowerCase();
        String ct = lower.endsWith(".mp4") ? "video/mp4"
                : lower.endsWith(".mp3") ? "audio/mpeg"
                : lower.endsWith(".wav") ? "audio/wav"
                : lower.endsWith(".srt") ? "text/plain; charset=utf-8"
                : (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) ? "image/jpeg"
                : lower.endsWith(".webp") ? "image/webp"
                : "image/png";
        Headers h = exchange.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Content-Type", ct);
        h.set("Cache-Control", "public, max-age=3600");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void handleSseConnect(HttpExchange exchange) throws IOException {
        Headers h = exchange.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-cache");
        h.set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        sseClients.add(out);
        sendSseEventTo(out, "init", Map.of(
                "paused", queuePaused,
                "jobsCount", loadList(jobsFile, "jobs").size()));
    }

    private void broadcastEvent(String eventName, Map<String, Object> payload) {
        for (OutputStream client : sseClients) {
            if (!sendSseEventTo(client, eventName, payload)) {
                sseClients.remove(client);
                try {
                    client.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean sendSseEventTo(OutputStream out, String eventName, Map<String, Object> payload) {
        try {
            String msg = "event: " + eventName + "\ndata: " + LocalJson.stringify(payload) + "\n\n";
            out.write(msg.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ==================== 1. INGESTION & MUSE VISION COLOR INSPECTOR ====================

    @SuppressWarnings("unchecked")
    public Map<String, Object> ingestAndInspectProduct(Map<String, Object> req) throws Exception {
        String url = LocalJson.getString(req, "url", "").trim();
        String manualName = LocalJson.getString(req, "name", "").trim();
        String manualDesc = LocalJson.getString(req, "description", "").trim();
        boolean forceReinspect = Boolean.TRUE.equals(req.get("forceReinspect"));

        List<Map<String, Object>> uploadedColors = new ArrayList<>();
        if (req.get("colors") instanceof List<?> rawC) {
            for (Object o : rawC) {
                if (o instanceof Map<?, ?> m) uploadedColors.add(new LinkedHashMap<>((Map<String, Object>) m));
            }
        }

        // Kiem tra cache theo URL de soi 1 lan dung lai mien phi
        if (!forceReinspect && !url.isEmpty() && uploadedColors.isEmpty()) {
            for (Map<String, Object> cached : loadList(productsFile, "products")) {
                if (url.equalsIgnoreCase(LocalJson.getString(cached, "url", ""))) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("ok", true);
                    out.put("cached", true);
                    out.put("product", cached);
                    return out;
                }
            }
        }

        String scrapedMeta = url.isEmpty() ? "" : fetchHtmlProductMeta(url);
        String name = manualName;
        String price = LocalJson.getString(req, "price", "");
        String sizes = LocalJson.getString(req, "sizes", "");
        String sold = LocalJson.getString(req, "soldCount", "");
        String description = manualDesc;

        if (!scrapedMeta.isEmpty() || (name.isEmpty() && !url.isEmpty())) {
            try {
                String sys = """
                        Bạn là hệ thống bóc tách sản phẩm TikTok Shop / Shopee.
                        Từ URL và HTML meta, trả về DUY NHẤT JSON:
                        {"name":"Tên SP chuẩn","price":"Giá bán","sizes":"Các size nếu có (VD: S,M,L,XL)","soldCount":"Lượt bán ước tính/thật","description":"Mô tả nổi bật chất liệu, công dụng","suggestedColors":["Màu 1","Màu 2"]}
                        """;
                String reply = callMuseChat(sys, List.of(Map.of("type", "text", "text", "URL: " + url + "\nMeta:\n" + scrapedMeta)), 0.35);
                Map<String, Object> parsed = parseJsonFromReply(reply);
                if (name.isEmpty()) name = LocalJson.getString(parsed, "name", "");
                if (price.isEmpty()) price = LocalJson.getString(parsed, "price", "");
                if (sizes.isEmpty()) sizes = LocalJson.getString(parsed, "sizes", "");
                if (sold.isEmpty()) sold = LocalJson.getString(parsed, "soldCount", "");
                if (description.isEmpty()) description = LocalJson.getString(parsed, "description", "");
            } catch (Exception ignored) {
            }
        }
        if (name.isEmpty()) name = url.isEmpty() ? "Sản phẩm Affiliate mới" : ("Sản phẩm " + url.replaceAll("https?://(www\\.)?", "").split("/")[0]);

        // Soi ky thiet ke tung phan loai mau bang Muse Vision (hinh in, logo, chi tiet, so ngoi sao)
        List<Map<String, Object>> inspectedColors = new ArrayList<>();
        for (int i = 0; i < uploadedColors.size(); i++) {
            Map<String, Object> c = uploadedColors.get(i);
            String cName = LocalJson.getString(c, "name", "Màu #" + (i + 1)).trim();
            String imgUrl = LocalJson.getString(c, "imageUrl", "").trim();
            String details = LocalJson.getString(c, "designDetails", "").trim();
            if (!imgUrl.isEmpty() && (details.isEmpty() || forceReinspect)) {
                details = inspectSingleColorImage(name, cName, imgUrl);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", cName);
            entry.put("imageUrl", imgUrl);
            entry.put("designDetails", details.isEmpty() ? ("Màu " + cName + " của " + name + ", giữ nguyên phom dáng & chi tiết") : details);
            inspectedColors.add(entry);
        }

        if (inspectedColors.isEmpty()) {
            inspectedColors.add(Map.of(
                    "name", "Mặc định",
                    "imageUrl", "",
                    "designDetails", "Giữ đúng kiểu dáng, màu sắc và mô tả của " + name
            ));
        }

        String pid = LocalJson.getString(req, "id", "").trim();
        if (pid.isEmpty()) pid = "prod_" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> product = new LinkedHashMap<>();
        product.put("id", pid);
        product.put("url", url);
        product.put("name", name);
        product.put("price", price);
        product.put("sizes", sizes);
        product.put("soldCount", sold);
        product.put("description", description);
        product.put("colors", inspectedColors);
        product.put("inspectedAt", System.currentTimeMillis());

        upsertById(productsFile, "products", pid, product, 80);
        return Map.of("ok", true, "cached", false, "product", product);
    }

    private String inspectSingleColorImage(String productName, String colorName, String imageUrl) {
        try {
            String dataUrl = resolveLocalMediaAsDataUrl(imageUrl);
            if (dataUrl.isEmpty()) return "";
            String sys = """
                    Bạn là chuyên gia kiểm định thiết kế thời trang & sản phẩm thương mại điện tử.
                    Hãy soi thật kỹ bức ảnh phân loại màu này để mô tả CHÍNH XÁC từng chi tiết nhỏ giúp AI vẽ KOC mặc/cầm KHÔNG BỊ SAI LỆCH:
                    - Tông màu chính & màu phối phụ
                    - Hình in / họa tiết / chữ viết / logo nằm ở vị trí nào, kích thước, màu sắc
                    - Số lượng chi tiết đặc biệt (số ngôi sao, số cúc áo, số túi, sọc viền, dây rút, khóa kéo...)
                    - Chất liệu bề mặt & phom dáng tổng thể
                    Trả về 1 đoạn mô tả tiếng Việt ngắn gọn súc tích (2-3 câu) chứa đủ các chi tiết nhận diện này.
                    """;
            return callMuseChat(sys, List.of(
                    Map.of("type", "text", "text", "Sản phẩm: " + productName + " | Phân loại màu: " + colorName),
                    Map.of("type", "image_url", "image_url", Map.of("url", dataUrl))
            ), 0.3);
        } catch (Exception e) {
            return "";
        }
    }

    // ==================== 2. KOC VIRTUAL CHARACTER REGISTRY ====================

    public Map<String, Object> autoDesignKoc(Map<String, Object> req) throws Exception {
        String productInfo = LocalJson.getString(req, "productInfo", "").trim();
        String channel = LocalJson.getString(req, "channel", "Kênh chính").trim();
        String sys = """
                Bạn là giám đốc casting KOC ảo người Việt cho TikTok Shop & Shopee.
                Dựa vào ngành hàng/sản phẩm, hãy thiết kế 1 hồ sơ KOC người Việt hoàn toàn tự nhiên, khớp đúng tệp khách hàng mua sản phẩm này (VD: đồ ngủ -> chị gái 26 tuổi dịu dàng; đồ thể thao -> bạn trẻ năng động 23 tuổi; sản phẩm sức khỏe -> người dùng trung niên gần gũi...).
                Trả về DUY NHẤT JSON:
                {"name":"Tên KOC Việt Nam","gender":"female hoặc male","age":"25","niche":"Ngành hàng","persona":"Ngoại hình, kiểu tóc, thần thái, gu ăn mặc chi tiết (cố định khuôn mặt)","promptDna":"English visual DNA prompt for consistent Vietnamese person face, hair, skin tone across every video"}
                """;
        try {
            String raw = callMuseChat(sys, List.of(Map.of("type", "text", "text", "Sản phẩm/Ngành hàng: " + productInfo + "\nKênh: " + channel)), 0.75);
            Map<String, Object> parsed = parseJsonFromReply(raw);
            if (!parsed.isEmpty()) {
                return Map.of("ok", true, "design", parsed);
            }
        } catch (Exception ignored) {
        }
        return Map.of("ok", true, "design", Map.of(
                "name", "Minh Anh KOC",
                "gender", "female",
                "age", "25",
                "niche", productInfo.isEmpty() ? "Thời trang & Đời sống" : productInfo,
                "persona", "Cô gái Việt Nam 25 tuổi, da sáng tự nhiên, tóc nâu hạt dẻ dài ngang vai buộc nửa, nụ cười thân thiện dễ mến, phong cách trẻ trung đời thường.",
                "promptDna", "25-year-old Vietnamese woman with natural bright skin, shoulder-length chestnut hair, warm authentic smile, casual modern lifestyle aesthetic"
        ));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> createOrGenerateKocSheet(Map<String, Object> req) throws Exception {
        String id = LocalJson.getString(req, "id", "").trim();
        if (id.isEmpty()) id = "koc_" + UUID.randomUUID().toString().substring(0, 8);
        String name = LocalJson.getString(req, "name", "KOC Việt").trim();
        String channel = LocalJson.getString(req, "channel", "Kênh chính").trim();
        String gender = LocalJson.getString(req, "gender", "female").trim();
        String voiceId = LocalJson.getString(req, "voiceId", "").trim();
        String persona = LocalJson.getString(req, "persona", "").trim();
        String promptDna = LocalJson.getString(req, "promptDna", "").trim();

        if (voiceId.isEmpty()) {
            voiceId = resolveDefaultVoiceId(gender);
        }

        List<String> refUploads = new ArrayList<>();
        if (req.get("sampleImages") instanceof List<?> list) {
            for (Object o : list) {
                String u = String.valueOf(o).trim();
                if (!u.isEmpty()) refUploads.add(u);
            }
        }

        String frontUrl = refUploads.size() >= 1 ? refUploads.get(0) : "";
        String sideUrl = refUploads.size() >= 2 ? refUploads.get(1) : "";
        String fullUrl = refUploads.size() >= 3 ? refUploads.get(2) : "";

        boolean autoGenSheet = Boolean.TRUE.equals(req.get("autoGenerateSheet"));
        if (autoGenSheet || frontUrl.isEmpty()) {
            String baseDesc = promptDna.isEmpty() ? persona : (promptDna + ". " + persona);
            List<String> refsData = new ArrayList<>();
            if (!frontUrl.isEmpty()) {
                String d = resolveLocalMediaAsDataUrl(frontUrl);
                if (!d.isEmpty()) refsData.add(d);
            }
            if (frontUrl.isEmpty()) {
                frontUrl = generateKocAngleImage(baseDesc, "chân dung chính diện nhìn thẳng camera, ánh sáng studio tự nhiên", "3:4", refsData, id + "_front.png");
                String d = resolveLocalMediaAsDataUrl(frontUrl);
                if (!d.isEmpty()) refsData.add(d);
            }
            if (autoGenSheet) {
                if (sideUrl.isEmpty()) {
                    sideUrl = generateKocAngleImage(baseDesc, "góc nghiêng 45 độ giữ nguyên y hệt khuôn mặt và kiểu tóc", "3:4", refsData, id + "_side.png");
                }
                if (fullUrl.isEmpty()) {
                    fullUrl = generateKocAngleImage(baseDesc, "toàn thân đứng tự nhiên trong phòng khách sáng sủa, giữ nguyên y hệt khuôn mặt và kiểu tóc", "9:16", refsData, id + "_full.png");
                }
            }
        }

        List<String> imageUrls = new ArrayList<>();
        if (!frontUrl.isEmpty()) imageUrls.add(frontUrl);
        if (!sideUrl.isEmpty()) imageUrls.add(sideUrl);
        if (!fullUrl.isEmpty()) imageUrls.add(fullUrl);

        Map<String, Object> koc = new LinkedHashMap<>();
        koc.put("id", id);
        koc.put("name", name);
        koc.put("channel", channel);
        koc.put("gender", gender);
        koc.put("voiceId", voiceId);
        koc.put("persona", persona);
        koc.put("promptDna", promptDna);
        koc.put("frontUrl", frontUrl);
        koc.put("sideUrl", sideUrl);
        koc.put("fullBodyUrl", fullUrl);
        koc.put("imageUrls", imageUrls);
        koc.put("createdAt", System.currentTimeMillis());

        upsertById(kocsFile, "kocs", id, koc, 100);
        broadcastEvent("koc_changed", Map.of("kocId", id));
        return Map.of("ok", true, "koc", koc);
    }

    private String generateKocAngleImage(
            String baseDesc, String angleDesc, String aspect, List<String> refs, String filename) {
        try {
            Path dest = kocsDir.resolve(filename);
            String prompt = "Ảnh chân dung thật của KOC người Việt Nam (" + baseDesc + "), " + angleDesc + ", chất lượng ảnh chụp thực tế sắc nét.";
            generateImageToFile(prompt, aspect, refs, dest);
            if (Files.isRegularFile(dest)) {
                return "/affiliate-media/kocs/" + filename;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    // ==================== 3. 39 VIDEO FORMATS + SALES PLANNER ====================

    public Map<String, Object> createAiCustomFormat(Map<String, Object> req) throws Exception {
        String productInfo = LocalJson.getString(req, "productInfo", "").trim();
        String hint = LocalJson.getString(req, "hint", "").trim();
        String sys = """
                Bạn là giám đốc sáng tạo nội dung TikTok / Reels bán hàng.
                Hãy sáng tạo 1 DẠNG VIDEO MỚI ĐỘC ĐÁO (không trùng 39 dạng thông thường) phù hợp nhất với sản phẩm dưới đây.
                Trả về DUY NHẤT JSON:
                {"name":"Tên dạng video mới ngắn gọn","description":"Mô tả cấu trúc 1 câu để tái sử dụng cho nhiều sản phẩm khác","groupLabel":"🧠 Dạng mới do AI sáng tạo"}
                """;
        String name = "Góc quay sáng tạo cho " + (productInfo.isEmpty() ? "Sản phẩm" : productInfo);
        String desc = "Mở đầu bất ngờ trong 2s đầu rồi chuyển sang trải nghiệm thực tế và chốt đơn nhanh.";
        String groupLabel = "🧠 Dạng mới do AI sáng tạo";
        try {
            String raw = callMuseChat(sys, List.of(Map.of("type", "text", "text", "Sản phẩm: " + productInfo + "\nGợi ý: " + hint)), 0.8);
            Map<String, Object> parsed = parseJsonFromReply(raw);
            if (!LocalJson.getString(parsed, "name", "").isEmpty()) {
                name = LocalJson.getString(parsed, "name", name);
                desc = LocalJson.getString(parsed, "description", desc);
                groupLabel = LocalJson.getString(parsed, "groupLabel", groupLabel);
            }
        } catch (Exception ignored) {
        }
        Map<String, Object> created = presetCatalog.addCustomFormat(name, desc, groupLabel);
        return Map.of("ok", true, "format", created, "formats", presetCatalog.listAllFormats());
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> planSalesVideo(Map<String, Object> req) throws Exception {
        String productId = LocalJson.getString(req, "productId", "").trim();
        Map<String, Object> product = findById(productsFile, "products", productId);
        if (product == null && req.get("product") instanceof Map<?, ?> pm) {
            product = (Map<String, Object>) pm;
        }
        if (product == null) {
            return Map.of("ok", false, "error", "Chưa chọn hoặc phân tích sản phẩm.");
        }

        String formatId = LocalJson.getString(req, "formatId", "auto").trim();
        Map<String, Object> format;
        if ("__AI_NEW__".equals(formatId)) {
            Map<String, Object> res = createAiCustomFormat(Map.of("productInfo", LocalJson.getString(product, "name", "")));
            format = (Map<String, Object>) res.get("format");
        } else if ("auto".equalsIgnoreCase(formatId) || formatId.isEmpty()) {
            format = autoSelectFormat(product);
        } else {
            format = presetCatalog.findById(formatId);
        }

        String colorName = LocalJson.getString(req, "colorName", "").trim();
        String colorDesign = "";
        if (product.get("colors") instanceof List<?> cl && !cl.isEmpty()) {
            for (Object o : cl) {
                if (!(o instanceof Map<?, ?> cm)) continue;
                String n = LocalJson.getString((Map<String, Object>) cm, "name", "");
                if (colorName.isEmpty() || colorName.equalsIgnoreCase(n)) {
                    colorName = n;
                    colorDesign = LocalJson.getString((Map<String, Object>) cm, "designDetails", "");
                    break;
                }
            }
        }

        String kocId = LocalJson.getString(req, "kocId", "").trim();
        Map<String, Object> koc = findById(kocsFile, "kocs", kocId);
        String kocDesc = koc != null
                ? (LocalJson.getString(koc, "name", "") + ": " + LocalJson.getString(koc, "persona", ""))
                : "KOC người Việt tự nhiên phù hợp ngành hàng";

        int targetDuration = Math.max(6, Math.min(getInt(req, "durationSec", 10), 25));
        int sceneCount = targetDuration <= 10 ? 2 : (targetDuration <= 15 ? 3 : 4);
        int perSceneDur = Math.max(3, Math.round((float) targetDuration / sceneCount));
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16");
        String customPrompt = LocalJson.getString(req, "customPrompt", "").trim();
        String formatGroup = LocalJson.getString(format, "group", "");
        boolean noSpeech = AffiliatePresetCatalog.GROUP_KOC_TREND.equals(formatGroup)
                || AffiliatePresetCatalog.GROUP_PRODUCT_HAND.equals(formatGroup);

        List<Map<String, Object>> scenes = buildStructuredScript(
                product, colorName, colorDesign, format, kocDesc, aspectRatio, sceneCount, perSceneDur, noSpeech, customPrompt);

        return Map.of(
                "ok", true,
                "format", format,
                "colorName", colorName,
                "scenes", scenes
        );
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> buildStructuredScript(
            Map<String, Object> product,
            String colorName,
            String colorDesign,
            Map<String, Object> format,
            String kocDesc,
            String aspectRatio,
            int sceneCount,
            int perSceneDur,
            boolean noSpeech,
            String customPrompt) {
        String pName = LocalJson.getString(product, "name", "Sản phẩm");
        String pPrice = LocalJson.getString(product, "price", "");
        String fmtName = LocalJson.getString(format, "name", "Review");
        String fmtDesc = LocalJson.getString(format, "description", "");

        String sys = """
                Bạn là biên kịch & đạo diễn AI Xưởng Affiliate AI.
                Viết kịch bản %d cảnh (mỗi cảnh ~%d giây), tỉ lệ %s theo đúng dạng: "%s" (%s).
                %s
                QUAN TRỌNG: Bám sát tuyệt đối chi tiết màu sắc & thiết kế: "%s".
                Trả về DUY NHẤT JSON:
                {"scenes":[{"index":1,"durationSec":%d,"visualPrompt":"Mô tả hình ảnh cực chi tiết gồm KOC, hành động, sản phẩm đúng màu/hình in, bối cảnh Việt Nam, ánh sáng","motionPrompt":"Chuyển động camera & nhân vật","narration":"Lời thoại tiếng Việt tự nhiên hoặc để trống nếu video chỉ nhạc","subtitle":"Phụ đề tiếng Việt ngắn chuẩn dấu"}]}
                """.formatted(
                sceneCount, perSceneDur, aspectRatio, fmtName, fmtDesc,
                noSpeech ? "LƯU Ý: Dạng video này KHÔNG LỜI THOẠI, để narration=\"\" và tập trung mô tả diễn xuất/góc quay theo nhạc trend." : "LƯU Ý: Lời thoại tiếng Việt tự nhiên, khẩu hình nói trước camera, mỗi cảnh 10-18 chữ.",
                colorDesign, perSceneDur);

        String userMsg = "Sản phẩm: " + pName + (pPrice.isEmpty() ? "" : " (Giá: " + pPrice + ")")
                + "\nPhân loại màu: " + colorName + " — " + colorDesign
                + "\nKOC: " + kocDesc
                + (customPrompt.isEmpty() ? "" : ("\nYêu cầu bổ sung: " + customPrompt));

        try {
            String raw = callMuseChat(sys, List.of(Map.of("type", "text", "text", userMsg)), 0.72);
            Map<String, Object> parsed = parseJsonFromReply(raw);
            if (parsed.get("scenes") instanceof List<?> rawList && !rawList.isEmpty()) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (int i = 0; i < rawList.size(); i++) {
                    if (rawList.get(i) instanceof Map<?, ?> m) {
                        Map<String, Object> sc = new LinkedHashMap<>((Map<String, Object>) m);
                        sc.putIfAbsent("index", i + 1);
                        sc.putIfAbsent("durationSec", perSceneDur);
                        sc.put("status", "pending");
                        out.add(sc);
                    }
                }
                if (!out.isEmpty()) return out;
            }
        } catch (Exception ignored) {
        }

        List<Map<String, Object>> fallback = new ArrayList<>();
        for (int i = 1; i <= sceneCount; i++) {
            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("index", i);
            sc.put("durationSec", perSceneDur);
            sc.put("visualPrompt", fmtName + " cảnh " + i + ": " + kocDesc + " giới thiệu " + pName + " màu " + colorName + " (" + colorDesign + "), ánh sáng tự nhiên, tỉ lệ " + aspectRatio);
            sc.put("motionPrompt", "Camera chuyển động mượt cận cảnh tới trung cảnh");
            String line = noSpeech ? "" : (i == 1 ? ("Mọi người xem thử " + pName + " màu " + colorName + " này nha!") : ("Chất lượng quá ổn áp, bấm giỏ hàng góc trái chốt đơn ngay!"));
            sc.put("narration", line);
            sc.put("subtitle", line);
            sc.put("status", "pending");
            fallback.add(sc);
        }
        return fallback;
    }

    private Map<String, Object> autoSelectFormat(Map<String, Object> product) {
        List<Map<String, Object>> all = presetCatalog.listAllFormats();
        String name = LocalJson.getString(product, "name", "") + " " + LocalJson.getString(product, "description", "");
        try {
            StringBuilder listTxt = new StringBuilder();
            for (Map<String, Object> f : all) {
                listTxt.append(f.get("id")).append(": ").append(f.get("name")).append(" (").append(f.get("groupLabel")).append(")\n");
            }
            String sys = "Chọn 1 id dạng video phù hợp nhất cho sản phẩm. Trả về JSON: {\"formatId\":\"...\"}";
            String reply = callMuseChat(sys, List.of(Map.of("type", "text", "text", "SP: " + name + "\nDanh sách:\n" + listTxt)), 0.3);
            String picked = LocalJson.getString(parseJsonFromReply(reply), "formatId", "");
            if (!picked.isEmpty()) return presetCatalog.findById(picked);
        } catch (Exception ignored) {
        }
        return all.get(0);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> submitSalesJobs(Map<String, Object> req) throws Exception {
        // Ho tro chay hang loat: Nhieu san pham x Nhieu KOC trong 1 lan bam!
        List<String> productIds = extractStringList(req, "productIds");
        if (productIds.isEmpty()) {
            String singlePid = LocalJson.getString(req, "productId", "").trim();
            if (!singlePid.isEmpty()) productIds.add(singlePid);
        }
        List<String> kocIds = extractStringList(req, "kocIds");
        if (kocIds.isEmpty()) {
            kocIds.add(LocalJson.getString(req, "kocId", "").trim());
        }

        List<Map<String, Object>> prebuiltScenes = req.get("scenes") instanceof List<?> sl
                ? new ArrayList<>((List<Map<String, Object>>) sl)
                : List.of();

        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16");
        String resolution = LocalJson.getString(req, "resolution", "1080p");
        int durationSec = getInt(req, "durationSec", 10);
        String formatId = LocalJson.getString(req, "formatId", "auto");
        String musicId = LocalJson.getString(req, "musicId", "");
        boolean autoAZ = Boolean.TRUE.equals(req.get("autoAZ"));
        boolean burnSubtitles = !(req.get("burnSubtitles") instanceof Boolean b) || b;

        List<Map<String, Object>> createdJobs = new ArrayList<>();
        List<String> colorPick = extractStringList(req, "colors");

        for (String pid : productIds) {
            Map<String, Object> product = findById(productsFile, "products", pid);
            if (product == null) continue;

            // Xac dinh danh sach mau se tao (neu nhieu SP x nhieu KOC -> moi video 1 mau / 1 boi canh)
            List<String> colorsForProd = new ArrayList<>(colorPick);
            if (colorsForProd.isEmpty() && product.get("colors") instanceof List<?> cl) {
                for (Object o : cl) {
                    if (o instanceof Map<?, ?> cm) {
                        colorsForProd.add(LocalJson.getString((Map<String, Object>) cm, "name", "Mặc định"));
                    }
                }
            }
            if (colorsForProd.isEmpty()) colorsForProd.add("Mặc định");

            int colorCursor = 0;
            for (String kid : kocIds) {
                Map<String, Object> koc = findById(kocsFile, "kocs", kid);
                if (koc == null && kid.isEmpty() && autoAZ) {
                    // AI tu tao KOC moi hop nganh hang neu chua chon KOC
                    Map<String, Object> des = autoDesignKoc(Map.of("productInfo", LocalJson.getString(product, "name", "")));
                    Map<String, Object> d = (Map<String, Object>) des.get("design");
                    Map<String, Object> createdKocRes = createOrGenerateKocSheet(Map.of(
                            "name", LocalJson.getString(d, "name", "KOC AI"),
                            "gender", LocalJson.getString(d, "gender", "female"),
                            "persona", LocalJson.getString(d, "persona", ""),
                            "promptDna", LocalJson.getString(d, "promptDna", ""),
                            "channel", LocalJson.getString(req, "channel", "Kênh tự động"),
                            "autoGenerateSheet", false
                    ));
                    koc = (Map<String, Object>) createdKocRes.get("koc");
                }

                String cName = colorsForProd.get(colorCursor % colorsForProd.size());
                colorCursor++;

                Map<String, Object> job = new LinkedHashMap<>();
                String jid = "job_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 5);
                job.put("id", jid);
                job.put("type", "sales");
                job.put("status", "queued");
                job.put("progress", 5);
                job.put("currentStep", "Đang chờ worker trong hàng đợi DAG...");
                job.put("productId", pid);
                job.put("title", LocalJson.getString(product, "name", "Video SP") + " · " + cName);
                job.put("colorName", cName);
                job.put("kocId", koc != null ? LocalJson.getString(koc, "id", "") : "");
                job.put("kocName", koc != null ? LocalJson.getString(koc, "name", "KOC Tự động") : "KOC Tự động");
                job.put("channel", koc != null ? LocalJson.getString(koc, "channel", "Kênh chính") : LocalJson.getString(req, "channel", "Kênh chính"));
                job.put("formatId", formatId);
                job.put("aspectRatio", aspectRatio);
                job.put("resolution", resolution);
                job.put("durationSec", durationSec);
                job.put("musicId", musicId);
                job.put("burnSubtitles", burnSubtitles);
                job.put("videoProvider", GoogleFlowAccountService.normalizeProvider(LocalJson.getString(req, "videoProvider", "muse")));
                job.put("googleModel", GoogleVeoApiClient.normalizeModel(LocalJson.getString(req, "googleModel", "")));
                job.put("fallbackToMuse", !Boolean.FALSE.equals(req.get("fallbackToMuse")));
                job.put("customPrompt", LocalJson.getString(req, "customPrompt", ""));
                if (productIds.size() == 1 && kocIds.size() == 1 && !prebuiltScenes.isEmpty()) {
                    job.put("scenes", prebuiltScenes);
                } else {
                    job.put("scenes", new ArrayList<>());
                }
                job.put("createdAt", System.currentTimeMillis());
                job.put("updatedAt", System.currentTimeMillis());

                prependJob(job);
                createdJobs.add(job);
                enqueueJobExecution(jid);
            }
        }
        return Map.of("ok", true, "queuedCount", createdJobs.size(), "jobs", createdJobs);
    }

    // ==================== 4. COPY NHAY TREND (WATCHLIST CRON, VISION SCREENING, 1-3 KOC, 12 MAU, DEN 60S) ====================

    private static final String[] DANCE_BACKGROUNDS_12 = {
            "phòng tập nhảy ánh đèn LED tím-xanh chuyên nghiệp, sàn bóng phản chiếu hiện đại",
            "phố đi bộ Hồ Gươm Hà Nội nắng nhẹ buổi sáng, hàng cây xanh tươi mát",
            "phố đi bộ Nguyễn Huệ Sài Gòn lung linh ánh đèn đô thị về đêm",
            "sân thượng rooftop view thành phố lúc hoàng hôn vàng ấm rực rỡ",
            "quán cafe ban công gỗ Đà Lạt sương nhẹ ngắm rừng thông xanh",
            "bãi biển Mỹ Khê Đà Nẵng cát trắng nắng vàng gió biển mát mẻ",
            "studio nhảy có gương lớn toàn thân và hệ thống đèn trần dịu mắt",
            "căn hộ chung cư hiện đại tối giản phong cách Hàn Quốc tràn ánh sáng tự nhiên",
            "công viên cây xanh rộng thoáng cuối tuần nắng đẹp tự nhiên",
            "góc phố cổ Hội An tường vàng cổ kính treo đèn lồng ấm áp",
            "phòng ngủ aesthetic tone trắng-kem có đèn trang trí ấm áp",
            "phông nền studio vô cực tối giản màu xám nhạt làm nổi bật tối đa trang phục"
    };

    private void seedDefaultDanceWatchlistIfEmpty() {
        synchronized (dataLock) {
            if (Files.isRegularFile(danceWatchlistFile)) return;
            long now = System.currentTimeMillis();
            List<Map<String, Object>> defaults = new ArrayList<>();
            Map<String, Object> c1 = new LinkedHashMap<>();
            c1.put("id", "wl_vn_trend");
            c1.put("label", "Nhảy Trend TikTok VN");
            c1.put("query", "nhảy trend tiktok việt nam");
            c1.put("limit", 6);
            c1.put("dailyCron", true);
            c1.put("autoScreen", true);
            c1.put("enabled", true);
            c1.put("createdAt", now);
            c1.put("lastScanAt", 0L);
            c1.put("lastNewCount", 0);
            defaults.add(c1);

            Map<String, Object> c2 = new LinkedHashMap<>();
            c2.put("id", "wl_dance_cover");
            c2.put("label", "Dance Cover Shorts VN");
            c2.put("query", "dance cover vietnam tiktok shorts");
            c2.put("limit", 6);
            c2.put("dailyCron", true);
            c2.put("autoScreen", true);
            c2.put("enabled", true);
            c2.put("createdAt", now);
            c2.put("lastScanAt", 0L);
            c2.put("lastNewCount", 0);
            defaults.add(c2);

            saveList(danceWatchlistFile, "channels", defaults);
        }
    }

    private void initDanceCronScheduler() {
        danceCronScheduler.scheduleAtFixedRate(() -> {
            try {
                if (danceCronRunning) return;
                long now = System.currentTimeMillis();
                List<Map<String, Object>> channels = loadList(danceWatchlistFile, "channels");
                boolean anyDue = false;
                for (Map<String, Object> ch : channels) {
                    if (!Boolean.TRUE.equals(ch.get("enabled"))) continue;
                    if (!Boolean.TRUE.equals(ch.get("dailyCron"))) continue;
                    long lastRun = getLong(ch, "lastScanAt", 0L);
                    long createdAt = getLong(ch, "createdAt", now);
                    long refTime = lastRun > 0 ? lastRun : createdAt;
                    if (now - refTime >= 23L * 3600L * 1000L) {
                        anyDue = true;
                        break;
                    }
                }
                if (anyDue) {
                    runDanceWatchlistCron(Map.of("dueOnly", true));
                }
            } catch (Exception ignored) {
            }
        }, 60, 3600, TimeUnit.SECONDS);
    }

    public Map<String, Object> addDanceWatchlistChannel(Map<String, Object> req) {
        String query = LocalJson.getString(req, "query", "").trim();
        if (query.isEmpty()) {
            return Map.of("ok", false, "error", "Vui lòng nhập link kênh, #hashtag hoặc từ khóa theo dõi.");
        }
        String label = LocalJson.getString(req, "label", "").trim();
        if (label.isEmpty()) label = query.length() > 36 ? query.substring(0, 36) + "..." : query;
        int limit = Math.max(1, Math.min(getInt(req, "limit", 6), 12));
        boolean dailyCron = !(req.get("dailyCron") instanceof Boolean b) || b;
        boolean autoScreen = !(req.get("autoScreen") instanceof Boolean b2) || b2;
        boolean runNow = Boolean.TRUE.equals(req.get("runNow"));

        String cid = "wl_" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> ch = new LinkedHashMap<>();
        ch.put("id", cid);
        ch.put("label", label);
        ch.put("query", query);
        ch.put("limit", limit);
        ch.put("dailyCron", dailyCron);
        ch.put("autoScreen", autoScreen);
        ch.put("enabled", true);
        ch.put("createdAt", System.currentTimeMillis());
        ch.put("lastScanAt", 0L);
        ch.put("lastNewCount", 0);

        upsertById(danceWatchlistFile, "channels", cid, ch, 40);
        broadcastEvent("dance_watchlist_changed", Map.of("channelId", cid));

        if (runNow) {
            return runDanceWatchlistCron(Map.of("channelId", cid));
        }
        return Map.of("ok", true, "channel", ch, "channels", loadList(danceWatchlistFile, "channels"));
    }

    public Map<String, Object> runDanceWatchlistCron(Map<String, Object> req) {
        String onlyChannelId = LocalJson.getString(req, "channelId", "").trim();
        boolean dueOnly = Boolean.TRUE.equals(req.get("dueOnly"));
        danceCronRunning = true;
        int totalNew = 0;
        try {
            long now = System.currentTimeMillis();
            List<Map<String, Object>> channels = loadList(danceWatchlistFile, "channels");
            List<Map<String, Object>> existingCatalog = loadList(danceCatalogFile, "items");
            Set<String> knownKeys = new LinkedHashSet<>();
            for (Map<String, Object> it : existingCatalog) {
                String k = LocalJson.getString(it, "dedupKey", "");
                if (!k.isEmpty()) knownKeys.add(k);
                String fh = LocalJson.getString(it, "fileHash", "");
                if (!fh.isEmpty()) knownKeys.add(fh);
            }

            List<Map<String, Object>> newlyFoundAll = new ArrayList<>();
            for (Map<String, Object> ch : channels) {
                String id = LocalJson.getString(ch, "id", "");
                if (!onlyChannelId.isEmpty() && !onlyChannelId.equals(id)) continue;
                if (onlyChannelId.isEmpty() && !Boolean.TRUE.equals(ch.get("enabled"))) continue;
                if (dueOnly) {
                    long lastRun = getLong(ch, "lastScanAt", 0L);
                    long createdAt = getLong(ch, "createdAt", now);
                    if (now - (lastRun > 0 ? lastRun : createdAt) < 23L * 3600L * 1000L) continue;
                }

                String q = LocalJson.getString(ch, "query", "");
                int lim = Math.max(1, Math.min(getInt(ch, "limit", 6), 12));
                boolean autoScreen = !(ch.get("autoScreen") instanceof Boolean b) || b;

                List<Map<String, Object>> crawled = crawlDanceMetadata(q, lim);
                List<Map<String, Object>> freshItems = new ArrayList<>();
                for (Map<String, Object> item : crawled) {
                    String dk = LocalJson.getString(item, "dedupKey", "");
                    if (dk.isEmpty() || knownKeys.contains(dk)) continue;
                    knownKeys.add(dk);
                    item.put("watchlistId", id);
                    item.put("watchlistLabel", LocalJson.getString(ch, "label", ""));
                    item.put("isNew", true);
                    freshItems.add(item);
                }

                if (autoScreen && !freshItems.isEmpty()) {
                    screenDanceSamplesParallel(freshItems, Math.max(3, countFreeAccounts("chat")));
                    // Khu trung lap noi dung fileHash neu co video re-up
                    freshItems.removeIf(item -> {
                        String fh = LocalJson.getString(item, "fileHash", "");
                        if (fh.isEmpty()) return false;
                        if (knownKeys.contains(fh)) return true;
                        knownKeys.add(fh);
                        return false;
                    });
                }

                ch.put("lastScanAt", System.currentTimeMillis());
                ch.put("lastNewCount", freshItems.size());
                totalNew += freshItems.size();
                newlyFoundAll.addAll(freshItems);
            }

            saveList(danceWatchlistFile, "channels", channels);
            if (!newlyFoundAll.isEmpty()) {
                for (int i = newlyFoundAll.size() - 1; i >= 0; i--) {
                    Map<String, Object> item = newlyFoundAll.get(i);
                    upsertCatalogItem(item);
                }
            }
            lastDanceCronRunAt = System.currentTimeMillis();
            broadcastEvent("dance_watchlist_changed", Map.of("newCount", totalNew));
            broadcastEvent("dance_catalog_changed", Map.of("newCount", totalNew));

            return Map.of(
                    "ok", true,
                    "newCount", totalNew,
                    "channels", loadList(danceWatchlistFile, "channels"),
                    "catalog", loadList(danceCatalogFile, "items"),
                    "lastCronRunAt", lastDanceCronRunAt
            );
        } finally {
            danceCronRunning = false;
        }
    }

    public Map<String, Object> scanTrendDance(Map<String, Object> req) {
        String queryOrUrl = LocalJson.getString(req, "query", "nhảy trend tiktok việt nam").trim();
        int limit = Math.max(1, Math.min(getInt(req, "limit", 8), 12));
        boolean autoScreen = !(req.get("autoScreen") instanceof Boolean b) || b;
        boolean excludeWarning = Boolean.TRUE.equals(req.get("excludeWarning"));
        boolean appendCatalog = !(req.get("appendCatalog") instanceof Boolean b2) || b2;

        List<Map<String, Object>> results = crawlDanceMetadata(queryOrUrl, limit);

        // Gan lai trang thai tu catalog neu da tung soi truoc do de tiet kiem luot Muse Vision
        Map<String, Map<String, Object>> catalogByKey = new LinkedHashMap<>();
        for (Map<String, Object> c : loadList(danceCatalogFile, "items")) {
            String dk = LocalJson.getString(c, "dedupKey", "");
            if (!dk.isEmpty()) catalogByKey.put(dk, c);
        }

        List<Map<String, Object>> needScreen = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            Map<String, Object> it = results.get(i);
            String dk = LocalJson.getString(it, "dedupKey", "");
            Map<String, Object> cached = catalogByKey.get(dk);
            if (cached != null && !"unscreened".equals(LocalJson.getString(cached, "screeningStatus", "unscreened"))) {
                results.set(i, new LinkedHashMap<>(cached));
            } else if (autoScreen) {
                needScreen.add(it);
            }
        }

        if (autoScreen && !needScreen.isEmpty()) {
            screenDanceSamplesParallel(needScreen, Math.max(3, countFreeAccounts("chat")));
        }

        if (appendCatalog && !results.isEmpty()) {
            for (int i = results.size() - 1; i >= 0; i--) {
                upsertCatalogItem(results.get(i));
            }
            broadcastEvent("dance_catalog_changed", Map.of("count", results.size()));
        }

        List<Map<String, Object>> visible = new ArrayList<>();
        for (Map<String, Object> r : results) {
            if (excludeWarning && "warning".equals(LocalJson.getString(r, "screeningStatus", ""))) {
                continue;
            }
            visible.add(r);
        }
        return Map.of(
                "ok", true,
                "items", visible,
                "totalFound", results.size(),
                "catalog", loadList(danceCatalogFile, "items"));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> screenDanceSamplesEndpoint(Map<String, Object> req) {
        List<Map<String, Object>> targets = new ArrayList<>();
        if (req.get("items") instanceof List<?> rawList) {
            for (Object o : rawList) {
                if (o instanceof Map<?, ?> m) targets.add(new LinkedHashMap<>((Map<String, Object>) m));
                else if (o instanceof String s && !s.isBlank()) targets.add(buildManualDanceItem(s.trim(), targets.size()));
                if (targets.size() >= 12) break;
            }
        } else if (req.get("urls") instanceof List<?> urlList) {
            for (Object o : urlList) {
                String u = String.valueOf(o).trim();
                if (!u.isEmpty()) targets.add(buildManualDanceItem(u, targets.size()));
                if (targets.size() >= 12) break;
            }
        }
        if (targets.isEmpty()) {
            return Map.of("ok", false, "error", "Không có video nào để sàng lọc Vision.");
        }

        screenDanceSamplesParallel(targets, Math.max(3, countFreeAccounts("chat")));
        for (int i = targets.size() - 1; i >= 0; i--) {
            upsertCatalogItem(targets.get(i));
        }
        broadcastEvent("dance_catalog_changed", Map.of("screened", targets.size()));
        return Map.of("ok", true, "items", targets, "catalog", loadList(danceCatalogFile, "items"));
    }

    private Map<String, Object> buildManualDanceItem(String url, int idx) {
        String dk = computeUrlDedupKey(url, "");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", "tr_" + dk);
        item.put("dedupKey", dk);
        item.put("url", url);
        item.put("title", "Video Nhảy Mẫu #" + (idx + 1));
        item.put("duration", 15);
        item.put("thumbnail", "");
        item.put("channel", "Link dán trực tiếp");
        item.put("personCount", 1);
        item.put("screeningStatus", "unscreened");
        item.put("qualityScore", 0);
        item.put("createdAt", System.currentTimeMillis());
        return item;
    }

    private List<Map<String, Object>> crawlDanceMetadata(String queryOrUrl, int limit) {
        List<Map<String, Object>> results = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        Path ytdlp = resolveYtDlpExecutable();
        if (ytdlp == null || queryOrUrl == null || queryOrUrl.isBlank()) return results;
        try {
            String target = (queryOrUrl.startsWith("http://") || queryOrUrl.startsWith("https://"))
                    ? queryOrUrl
                    : ("ytsearch" + limit + ":" + queryOrUrl + " shorts");
            ProcessBuilder pb = new ProcessBuilder(
                    ytdlp.toString(),
                    "--dump-json",
                    "--flat-playlist",
                    "--no-warnings",
                    "--playlist-end", String.valueOf(Math.max(limit, 12)),
                    target
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(45, TimeUnit.SECONDS);

            for (String line : out.split("\\R")) {
                String t = line.trim();
                if (!t.startsWith("{")) continue;
                try {
                    Map<String, Object> m = LocalJson.parseObject(t);
                    String vidUrl = LocalJson.getString(m, "webpage_url", "");
                    if (vidUrl.isEmpty()) vidUrl = LocalJson.getString(m, "url", "");
                    String rawId = LocalJson.getString(m, "id", "");
                    if (!vidUrl.startsWith("http") && !rawId.isEmpty()) {
                        vidUrl = "https://www.youtube.com/watch?v=" + rawId;
                    }
                    if (vidUrl.isEmpty()) continue;

                    String extractor = LocalJson.getString(m, "extractor_key", LocalJson.getString(m, "ie_key", ""));
                    String dk = computeUrlDedupKey(vidUrl, extractor.isEmpty() || rawId.isEmpty() ? "" : (extractor + ":" + rawId));
                    if (seenKeys.contains(dk)) continue;
                    seenKeys.add(dk);

                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", "tr_" + dk);
                    item.put("dedupKey", dk);
                    item.put("url", vidUrl);
                    item.put("title", LocalJson.getString(m, "title", "Video Nhảy Trend"));
                    item.put("duration", Math.max(5, Math.min(60, getInt(m, "duration", 15))));
                    item.put("thumbnail", LocalJson.getString(m, "thumbnail", ""));
                    item.put("channel", LocalJson.getString(m, "uploader", LocalJson.getString(m, "channel", "Creator VN")));
                    item.put("personCount", 1);
                    item.put("screeningStatus", "unscreened");
                    item.put("qualityScore", 0);
                    item.put("fullBodyVisible", true);
                    item.put("goodLighting", true);
                    item.put("faceVisible", true);
                    item.put("screeningSummary", "Chưa chấm điểm Vision");
                    item.put("motionSegments", List.of());
                    item.put("createdAt", System.currentTimeMillis());
                    results.add(item);
                    if (results.size() >= limit) break;
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return results;
    }

    @SuppressWarnings("unchecked")
    private int countFreeAccounts(String capability) {
        try {
            String apiKey = resolveApiKeySafe();
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts"))
                    .timeout(Duration.ofSeconds(4))
                    .GET();
            if (!apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> root = LocalJson.parseObject(resp.body());
                if (root.get("accounts") instanceof List<?> list) {
                    int cnt = 0;
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> acc = (Map<String, Object>) m;
                        if (!Boolean.TRUE.equals(acc.get("enabled"))) continue;
                        String st = LocalJson.getString(acc, "status", "");
                        if ("expired".equals(st) || "resetting".equals(st)) continue;
                        if (acc.get("supported_models") instanceof List<?> sm && !sm.isEmpty()) {
                            boolean ok = sm.stream().anyMatch(x -> capability.equalsIgnoreCase(String.valueOf(x)));
                            if (!ok) continue;
                        }
                        cnt++;
                    }
                    return Math.max(1, cnt);
                }
            }
        } catch (Exception ignored) {
        }
        return 1;
    }

    private void screenDanceSamplesParallel(List<Map<String, Object>> items, int concurrency) {
        if (items == null || items.isEmpty()) return;
        int eff = Math.max(1, Math.min(24, Math.min(concurrency, items.size())));
        ExecutorService pool = Executors.newFixedThreadPool(eff);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (Map<String, Object> item : items) {
                futures.add(pool.submit(() -> {
                    try {
                        screenSingleDanceSample(item);
                    } catch (Exception ignored) {
                    }
                }));
            }
            for (var f : futures) {
                try {
                    f.get(90, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private void screenSingleDanceSample(Map<String, Object> item) {
        String url = LocalJson.getString(item, "url", "").trim();
        String dk = LocalJson.getString(item, "dedupKey", "");
        if (dk.isEmpty()) {
            dk = computeUrlDedupKey(url, "");
            item.put("dedupKey", dk);
            item.put("id", "tr_" + dk);
        }
        Path cachedMp4 = ensureDanceSampleCached(url, dk);
        if (cachedMp4 == null || !Files.isRegularFile(cachedMp4)) {
            item.put("screeningStatus", "warning");
            item.put("qualityScore", 35);
            item.put("screeningSummary", "Không tải được clip xem trước từ link này.");
            return;
        }
        item.put("fileHash", computeFileSha256Short(cachedMp4));

        String ffmpeg = scriptStudio.resolveFfmpegExecutable();
        if (ffmpeg == null) {
            item.put("screeningStatus", "unscreened");
            item.put("screeningSummary", "Thiếu ffmpeg để trích khung hình.");
            return;
        }

        double dur = probeDurationSeconds(ffmpeg, cachedMp4);
        if (dur > 2.0) {
            item.put("duration", Math.min(60, (int) Math.round(dur)));
        } else {
            dur = Math.max(6, getInt(item, "duration", 15));
        }

        List<String> frameDataUrls = extractDanceRepresentativeFrames(ffmpeg, cachedMp4, dur, dk);
        Path thumbFile = danceCacheDir.resolve(dk + "_thumb.jpg");
        if (Files.isRegularFile(thumbFile)) {
            item.put("thumbnail", "/affiliate-media/dance_cache/" + dk + "_thumb.jpg");
        }
        if (frameDataUrls.isEmpty()) {
            item.put("screeningStatus", "unscreened");
            item.put("screeningSummary", "Không trích được khung hình đại diện.");
            return;
        }

        int targetSegments = Math.min(6, Math.max(1, (int) Math.ceil(Math.min(60.0, dur) / 10.0)));
        String sys = """
                Bạn là hệ thống AI Vision kiểm định video nhảy Trend cho Xưởng Affiliate AI.
                Quan sát 4 khung hình đại diện theo trình tự thời gian của video để chấm điểm & tách nhịp vũ đạo.
                Trả về DUY NHẤT JSON:
                {"personCount":1,"fullBodyVisible":true,"goodLighting":true,"faceVisible":true,"isDance":true,"qualityScore":85,"summary":"Mô tả ngắn 1 câu tiếng Việt (VD: 1 nữ nhảy rõ toàn thân đủ sáng, bối cảnh phòng tập)","motionSegments":["Mô tả động tác nhịp 1 (0-10s)","Mô tả động tác nhịp 2 (10-20s)"]}
                Quy tắc:
                - personCount: đếm số vũ công chính xuất hiện rõ trong khung hình (chỉ trong khoảng 1..3).
                - qualityScore (0-100): >70 nếu thấy rõ người, đủ ánh sáng, rõ chuyển động nhảy; <55 nếu tối mù, bị che mặt, quá mờ, hoặc không phải người nhảy.
                - motionSegments: trả về đúng %d mô tả nhịp động tác tay/chân/xoay người liên tục theo từng đoạn 10s.
                """.formatted(targetSegments);

        List<Object> content = new ArrayList<>();
        content.add(Map.of("type", "text", "text", "Tiêu đề mẫu: " + LocalJson.getString(item, "title", "") + " | Thời lượng: " + Math.round(dur) + "s"));
        for (String fUrl : frameDataUrls) {
            content.add(Map.of("type", "image_url", "image_url", Map.of("url", fUrl)));
        }

        try {
            String reply = callMuseChat(sys, content, 0.25);
            Map<String, Object> parsed = parseJsonFromReply(reply);
            if (!parsed.isEmpty()) {
                int pCount = Math.max(1, Math.min(3, getInt(parsed, "personCount", 1)));
                boolean fullBody = !(parsed.get("fullBodyVisible") instanceof Boolean b1) || b1;
                boolean goodLight = !(parsed.get("goodLighting") instanceof Boolean b2) || b2;
                boolean faceVis = !(parsed.get("faceVisible") instanceof Boolean b3) || b3;
                boolean isDance = !(parsed.get("isDance") instanceof Boolean b4) || b4;
                int score = Math.max(0, Math.min(100, getInt(parsed, "qualityScore", 75)));
                String summary = LocalJson.getString(parsed, "summary", "Đạt chuẩn vũ đạo");

                List<String> segs = new ArrayList<>();
                if (parsed.get("motionSegments") instanceof List<?> rawSegs) {
                    for (Object o : rawSegs) {
                        String s = String.valueOf(o).trim();
                        if (!s.isEmpty()) segs.add(s);
                    }
                }
                boolean passed = isDance && fullBody && goodLight && score >= 60;
                item.put("personCount", pCount);
                item.put("fullBodyVisible", fullBody);
                item.put("goodLighting", goodLight);
                item.put("faceVisible", faceVis);
                item.put("isDance", isDance);
                item.put("qualityScore", score);
                item.put("screeningStatus", passed ? "passed" : "warning");
                item.put("screeningSummary", summary);
                item.put("motionSegments", segs);
                broadcastEvent("dance_screen_update", item);
                return;
            }
        } catch (Exception ignored) {
        }
        item.put("screeningStatus", "unscreened");
        item.put("screeningSummary", "Muse Vision tạm bận — giữ mẫu để người dùng tự chọn.");
    }

    private List<String> extractDanceRepresentativeFrames(String ffmpeg, Path mp4, double durSec, String dk) {
        List<String> urls = new ArrayList<>();
        double safeDur = Math.max(4.0, durSec);
        double[] fractions = {0.15, 0.40, 0.65, 0.85};
        try {
            Path tmpDir = Files.createTempDirectory("dance-vf-");
            for (int i = 0; i < fractions.length; i++) {
                double ts = Math.max(0.2, Math.min(safeDur - 0.3, safeDur * fractions[i]));
                Path outJpg = tmpDir.resolve("f_" + i + ".jpg");
                runProcess(List.of(
                        ffmpeg, "-y",
                        "-ss", String.format(Locale.US, "%.2f", ts),
                        "-i", mp4.toString(),
                        "-frames:v", "1",
                        "-vf", "scale=448:-1",
                        "-q:v", "4",
                        outJpg.toString()
                ), 20);
                if (Files.isRegularFile(outJpg)) {
                    if (i == 1) {
                        Files.copy(outJpg, danceCacheDir.resolve(dk + "_thumb.jpg"), StandardCopyOption.REPLACE_EXISTING);
                    }
                    byte[] bytes = Files.readAllBytes(outJpg);
                    urls.add("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes));
                    Files.deleteIfExists(outJpg);
                }
            }
            Files.deleteIfExists(tmpDir);
        } catch (Exception ignored) {
        }
        return urls;
    }

    private Path ensureDanceSampleCached(String url, String dedupKey) {
        if (url == null || url.isBlank()) return null;
        if (dedupKey == null || dedupKey.isBlank()) dedupKey = computeUrlDedupKey(url, "");
        Path cached = danceCacheDir.resolve(dedupKey + ".mp4");
        if (Files.isRegularFile(cached)) {
            try {
                if (Files.size(cached) > 10_000L) return cached;
            } catch (IOException ignored) {
            }
        }
        Path ytdlp = resolveYtDlpExecutable();
        if (ytdlp == null) return null;
        try {
            Path outTpl = danceCacheDir.resolve(dedupKey + ".%(ext)s");
            runProcess(List.of(
                    ytdlp.toString(), "--no-playlist", "--max-filesize", "60M",
                    "-f", "mp4[height<=720]/best[height<=720]/mp4/best",
                    "-o", outTpl.toString(), url
            ), 90);
            Path found = findPrefixFileMatchingVideo(danceCacheDir, dedupKey);
            if (found != null && !found.equals(cached)) {
                String ffmpeg = scriptStudio.resolveFfmpegExecutable();
                if (ffmpeg != null && !found.getFileName().toString().toLowerCase().endsWith(".mp4")) {
                    runProcess(List.of(ffmpeg, "-y", "-i", found.toString(), "-c:v", "libx264", "-preset", "veryfast", "-c:a", "aac", cached.toString()), 90);
                    if (Files.isRegularFile(cached)) return cached;
                }
            }
            return found;
        } catch (Exception e) {
            return null;
        }
    }

    private Path findPrefixFileMatchingVideo(Path dir, String prefix) throws IOException {
        try (var s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(prefix + ".") && !n.endsWith(".jpg") && !n.endsWith(".part");
                    })
                    .findFirst().orElse(null);
        }
    }

    private void upsertCatalogItem(Map<String, Object> item) {
        String dk = LocalJson.getString(item, "dedupKey", "");
        String id = LocalJson.getString(item, "id", "");
        synchronized (dataLock) {
            List<Map<String, Object>> list = loadList(danceCatalogFile, "items");
            list.removeIf(x -> (!dk.isEmpty() && dk.equals(LocalJson.getString(x, "dedupKey", "")))
                    || (!id.isEmpty() && id.equals(LocalJson.getString(x, "id", ""))));
            list.add(0, item);
            if (list.size() > 80) list = new ArrayList<>(list.subList(0, 80));
            saveList(danceCatalogFile, "items", list);
        }
    }

    private static String computeUrlDedupKey(String url, String extractorId) {
        String raw = extractorId != null && !extractorId.isBlank()
                ? extractorId.trim().toLowerCase()
                : url.trim()
                    .replaceAll("([?&])(si|fbclid|is_from_webapp|sender_device|_t|utm_[^=]+)=[^&]*", "$1")
                    .replaceAll("[?&]+$", "");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", hash[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static String computeFileSha256Short(Path p) {
        try {
            byte[] bytes = Files.readAllBytes(p);
            int len = Math.min(bytes.length, 512 * 1024); // Fast 512KB head + file length digest
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(bytes, 0, len);
            md.update(String.valueOf(bytes.length).getBytes(StandardCharsets.UTF_8));
            byte[] h = md.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> submitDanceBatch(Map<String, Object> req) {
        List<Map<String, Object>> samples = new ArrayList<>();
        if (req.get("samples") instanceof List<?> raw) {
            for (Object o : raw) {
                if (o instanceof Map<?, ?> m) samples.add(new LinkedHashMap<>((Map<String, Object>) m));
                else if (o instanceof String s && !s.isBlank()) samples.add(new LinkedHashMap<>(Map.of("url", s.trim(), "title", "Mẫu nhảy")));
                if (samples.size() >= 12) break; // toi da 12 video mau
            }
        }
        if (samples.isEmpty()) {
            return Map.of("ok", false, "error", "Chưa chọn hoặc nhập link video nhảy mẫu.");
        }

        List<String> kocIds = extractStringList(req, "kocIds");
        String productId = LocalJson.getString(req, "productId", "").trim();
        List<String> chosenColors = extractStringList(req, "colorNames");
        String durationMode = LocalJson.getString(req, "durationMode", "match_sample").trim();
        int targetDur = Math.max(5, Math.min(getInt(req, "targetDurationSec", 20), 60));
        String audioMode = LocalJson.getString(req, "audioMode", "original").trim();
        String musicId = LocalJson.getString(req, "musicId", "").trim();
        boolean showCtaOverlay = Boolean.TRUE.equals(req.get("showCtaOverlay"));
        String ctaText = LocalJson.getString(req, "ctaText", "").trim();
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16");
        String resolution = LocalJson.getString(req, "resolution", "1080p");

        Map<String, Object> product = findById(productsFile, "products", productId);
        List<Map<String, Object>> productColors = new ArrayList<>();
        if (product != null && product.get("colors") instanceof List<?> cl) {
            for (Object o : cl) {
                if (o instanceof Map<?, ?> cm) {
                    Map<String, Object> cmap = (Map<String, Object>) cm;
                    String cn = LocalJson.getString(cmap, "name", "");
                    if (chosenColors.isEmpty() || chosenColors.contains(cn)) {
                        productColors.add(cmap);
                    }
                }
            }
            if (productColors.isEmpty() && !cl.isEmpty()) {
                for (Object o : cl) if (o instanceof Map<?, ?> cm) productColors.add((Map<String, Object>) cm);
            }
        }

        List<Map<String, Object>> allKocs = loadList(kocsFile, "kocs");
        List<Map<String, Object>> created = new ArrayList<>();
        for (int i = 0; i < samples.size(); i++) {
            Map<String, Object> s = samples.get(i);
            String sampleUrl = LocalJson.getString(s, "url", "").trim();
            String sampleTitle = LocalJson.getString(s, "title", "Nhảy Trend #" + (i + 1));
            int reqPersons = getInt(s, "personCount", 0);
            int personCount = Math.max(1, Math.min(reqPersons > 0 ? reqPersons : (kocIds.isEmpty() ? 1 : kocIds.size()), 3));

            // Phan bo 1-3 KOC va moi KOC mac mot phan loai mau khac nhau
            List<Map<String, Object>> dancerSlots = new ArrayList<>();
            List<String> slotKocIds = new ArrayList<>();
            List<String> slotSummary = new ArrayList<>();
            for (int d = 0; d < personCount; d++) {
                Map<String, Object> kocObj = null;
                if (d < kocIds.size()) {
                    kocObj = findById(kocsFile, "kocs", kocIds.get(d));
                } else {
                    for (Map<String, Object> cand : allKocs) {
                        String cid = LocalJson.getString(cand, "id", "");
                        if (!slotKocIds.contains(cid)) {
                            kocObj = cand;
                            break;
                        }
                    }
                }
                Map<String, Object> colorObj = !productColors.isEmpty()
                        ? productColors.get((i + d) % productColors.size())
                        : Map.of();

                Map<String, Object> slot = new LinkedHashMap<>();
                String kId = kocObj != null ? LocalJson.getString(kocObj, "id", "") : "";
                String kName = kocObj != null ? LocalJson.getString(kocObj, "name", "KOC #" + (d + 1)) : ("KOC Tự động #" + (d + 1));
                String cName = LocalJson.getString(colorObj, "name", "");
                if (!kId.isEmpty()) slotKocIds.add(kId);
                slot.put("slot", d + 1);
                slot.put("kocId", kId);
                slot.put("kocName", kName);
                slot.put("kocPersona", kocObj != null ? LocalJson.getString(kocObj, "persona", "") : "Vũ công trẻ Việt Nam năng động");
                slot.put("kocFrontUrl", kocObj != null ? LocalJson.getString(kocObj, "frontUrl", "") : "");
                slot.put("colorName", cName);
                slot.put("colorDesign", LocalJson.getString(colorObj, "designDetails", ""));
                slot.put("colorImageUrl", LocalJson.getString(colorObj, "imageUrl", ""));
                dancerSlots.add(slot);
                slotSummary.add(cName.isEmpty() ? kName : (kName + "·" + cName));
            }

            int bgIdx = i % DANCE_BACKGROUNDS_12.length;
            String jid = "dance_" + System.currentTimeMillis() + "_" + i;
            Map<String, Object> job = new LinkedHashMap<>();
            job.put("id", jid);
            job.put("type", "dance");
            job.put("status", "queued");
            job.put("progress", 5);
            job.put("currentStep", "Chờ tải mẫu & khớp " + personCount + " KOC (" + String.join(", ", slotSummary) + ")...");
            job.put("title", sampleTitle + " (" + personCount + " KOC)");
            job.put("sampleUrl", sampleUrl);
            job.put("dedupKey", LocalJson.getString(s, "dedupKey", computeUrlDedupKey(sampleUrl, "")));
            job.put("motionSegments", s.get("motionSegments") instanceof List<?> ms ? ms : List.of());
            job.put("personCount", personCount);
            job.put("kocIds", slotKocIds);
            job.put("dancerSlots", dancerSlots);
            job.put("kocName", String.join(" + ", slotSummary));
            job.put("productId", productId);
            job.put("durationMode", durationMode);
            job.put("targetDurationSec", targetDur);
            job.put("audioMode", audioMode);
            job.put("musicId", "trend_music".equals(audioMode) ? musicId : "");
            job.put("showCtaOverlay", showCtaOverlay);
            job.put("ctaText", ctaText);
            job.put("aspectRatio", aspectRatio);
            job.put("resolution", resolution);
            job.put("sceneIndexBg", bgIdx);
            job.put("backgroundName", DANCE_BACKGROUNDS_12[bgIdx]);
            job.put("videoProvider", GoogleFlowAccountService.normalizeProvider(LocalJson.getString(req, "videoProvider", "muse")));
            job.put("googleModel", GoogleVeoApiClient.normalizeModel(LocalJson.getString(req, "googleModel", "")));
            job.put("fallbackToMuse", !Boolean.FALSE.equals(req.get("fallbackToMuse")));
            job.put("scenes", new ArrayList<>());
            job.put("createdAt", System.currentTimeMillis());
            job.put("updatedAt", System.currentTimeMillis());

            prependJob(job);
            created.add(job);
            enqueueJobExecution(jid);
        }
        return Map.of("ok", true, "queuedCount", created.size(), "jobs", created);
    }

    // ==================== 5. NHAC TREND & NON-DESTRUCTIVE AUDIO REMIX ====================

    public Map<String, Object> addMusicTrack(Map<String, Object> req) throws Exception {
        String title = LocalJson.getString(req, "title", "Nhạc Trend").trim();
        String region = LocalJson.getString(req, "region", "Việt Nam").trim();
        String category = LocalJson.getString(req, "category", "Sôi động / Dance").trim();
        boolean commercialUse = !(req.get("commercialUse") instanceof Boolean b) || b;
        int trimStart = Math.max(0, getInt(req, "trimStartSec", 0));
        int trimLen = getInt(req, "trimLengthSec", 0); // 0 = full, 15 = 15s, 30 = 30s
        String sourceUrl = LocalJson.getString(req, "sourceUrl", "").trim();
        String uploadedUrl = LocalJson.getString(req, "uploadedUrl", "").trim();

        String trackId = "mus_" + UUID.randomUUID().toString().substring(0, 8);
        String outName = trackId + ".mp3";
        Path outFile = musicDir.resolve(outName);
        String ffmpeg = scriptStudio.resolveFfmpegExecutable();

        Path rawAudio = null;
        if (!uploadedUrl.isEmpty() && uploadedUrl.startsWith("/affiliate-media/uploads/")) {
            rawAudio = uploadsDir.resolve(Paths.get(uploadedUrl).getFileName().toString());
        } else if (!sourceUrl.isEmpty()) {
            Path ytdlp = resolveYtDlpExecutable();
            if (ytdlp != null) {
                Path dlTmp = musicDir.resolve("dl_" + trackId + ".%(ext)s");
                runProcess(List.of(ytdlp.toString(), "--no-playlist", "-x", "--audio-format", "mp3", "-o", dlTmp.toString(), sourceUrl), 60);
                Path found = findPrefixFile(musicDir, "dl_" + trackId);
                if (found != null) rawAudio = found;
            }
        }

        if (rawAudio == null || !Files.isRegularFile(rawAudio)) {
            return Map.of("ok", false, "error", "Không tải được hoặc chưa upload tệp nhạc MP3/WAV.");
        }

        if (ffmpeg != null) {
            List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-y", "-ss", String.valueOf(trimStart), "-i", rawAudio.toString()));
            if (trimLen > 0) {
                cmd.add("-t");
                cmd.add(String.valueOf(trimLen));
            }
            cmd.addAll(List.of("-acodec", "libmp3lame", "-q:a", "4", outFile.toString()));
            runProcess(cmd, 45);
        } else {
            Files.copy(rawAudio, outFile, StandardCopyOption.REPLACE_EXISTING);
        }

        double dur = ffmpeg != null ? probeDurationSeconds(ffmpeg, outFile) : 15.0;
        Map<String, Object> track = new LinkedHashMap<>();
        track.put("id", trackId);
        track.put("title", title);
        track.put("region", region);
        track.put("category", category);
        track.put("commercialUse", commercialUse);
        track.put("durationSec", Math.round(dur * 10.0) / 10.0);
        track.put("audioUrl", "/affiliate-media/music/" + outName);
        track.put("filename", outName);
        track.put("createdAt", System.currentTimeMillis());

        upsertById(musicFile, "tracks", trackId, track, 120);
        broadcastEvent("music_changed", Map.of("trackId", trackId));
        return Map.of("ok", true, "track", track);
    }

    public Map<String, Object> remixJobAudioEndpoint(Map<String, Object> req) throws Exception {
        String jobId = LocalJson.getString(req, "jobId", "").trim();
        String musicId = LocalJson.getString(req, "musicId", "").trim();
        Map<String, Object> job = findById(jobsFile, "jobs", jobId);
        if (job == null) return Map.of("ok", false, "error", "Không tìm thấy job");

        boolean isDance = "dance".equals(LocalJson.getString(job, "type", ""));
        boolean duckVoice = !isDance && (!(req.get("duckVoice") instanceof Boolean b) || b);

        String cleanUrl = LocalJson.getString(job, "cleanMasterUrl", "");
        if (cleanUrl.isEmpty()) cleanUrl = LocalJson.getString(job, "finalVideoUrl", "");
        Path cleanPath = resolveAffiliateMediaPath(cleanUrl);
        if (cleanPath == null || !Files.isRegularFile(cleanPath)) {
            return Map.of("ok", false, "error", "Job chưa có video master để remix nhạc.");
        }

        String ffmpeg = scriptStudio.resolveFfmpegExecutable();
        if (ffmpeg == null) return Map.of("ok", false, "error", "Không tìm thấy ffmpeg.");

        if (musicId.isEmpty()) {
            updateJobFields(jobId, Map.of("musicId", "", "finalVideoUrl", cleanUrl));
            broadcastEvent("job_update", findById(jobsFile, "jobs", jobId));
            return Map.of("ok", true, "finalVideoUrl", cleanUrl);
        }

        Path audioPath = null;
        if ("__ORIGINAL_SAMPLE__".equals(musicId)) {
            String sampleAudioUrl = LocalJson.getString(job, "sampleAudioUrl", "");
            audioPath = resolveAffiliateMediaPath(sampleAudioUrl);
            if (audioPath == null) {
                String sp = LocalJson.getString(job, "sampleAudioPath", "");
                if (!sp.isEmpty()) audioPath = Paths.get(sp);
            }
            if (audioPath == null || !Files.isRegularFile(audioPath)) {
                return Map.of("ok", false, "error", "Không tìm thấy track nhạc gốc của video mẫu.");
            }
            duckVoice = false;
        } else {
            Map<String, Object> track = findById(musicFile, "tracks", musicId);
            if (track == null) return Map.of("ok", false, "error", "Không tìm thấy bài nhạc.");
            audioPath = resolveAffiliateMediaPath(LocalJson.getString(track, "audioUrl", ""));
            if (audioPath == null || !Files.isRegularFile(audioPath)) {
                return Map.of("ok", false, "error", "Thiếu file audio trong kho.");
            }
        }

        String outName = jobId + "_remix_" + System.currentTimeMillis() + ".mp4";
        Path outPath = rendersDir.resolve(outName);
        applyMusicMixFast(ffmpeg, cleanPath, audioPath, outPath, duckVoice);
        if (!Files.isRegularFile(outPath)) {
            return Map.of("ok", false, "error", "Lỗi ghép nhạc nhanh bằng ffmpeg.");
        }
        String finalUrl = "/affiliate-media/renders/" + outName;
        updateJobFields(jobId, Map.of("musicId", musicId, "finalVideoUrl", finalUrl));
        broadcastEvent("job_update", findById(jobsFile, "jobs", jobId));
        return Map.of("ok", true, "finalVideoUrl", finalUrl);
    }

    // ==================== 6. VIDEO TU PROMPT HANG LOAT ====================

    @SuppressWarnings("unchecked")
    public Map<String, Object> dispatchPromptBatch(Map<String, Object> req) {
        List<String> lines = extractStringList(req, "prompts");
        if (lines.isEmpty()) {
            return Map.of("ok", false, "error", "Chưa nhập dòng prompt nào.");
        }
        String productId = LocalJson.getString(req, "productId", "").trim();
        String kocId = LocalJson.getString(req, "kocId", "").trim();
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16");
        String resolution = LocalJson.getString(req, "resolution", "1080p");
        int durationSec = Math.max(5, Math.min(getInt(req, "durationSec", 10), 20));
        String musicId = LocalJson.getString(req, "musicId", "").trim();

        Map<String, Object> product = findById(productsFile, "products", productId);
        Map<String, Object> koc = findById(kocsFile, "kocs", kocId);
        String pName = product != null ? LocalJson.getString(product, "name", "Sản phẩm") : "Sản phẩm";

        List<Map<String, Object>> created = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String expanded = lines.get(i)
                    .replace("{product}", pName)
                    .replace("{koc}", koc != null ? LocalJson.getString(koc, "name", "KOC") : "KOC");
            String jid = "prm_" + System.currentTimeMillis() + "_" + i;

            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("index", 1);
            sc.put("durationSec", Math.min(durationSec, 10));
            sc.put("visualPrompt", expanded);
            sc.put("motionPrompt", "Cinematic smooth motion");
            sc.put("narration", "");
            sc.put("subtitle", "");
            sc.put("status", "pending");

            List<Map<String, Object>> scList = new ArrayList<>();
            scList.add(sc);
            if (durationSec > 10) {
                Map<String, Object> sc2 = new LinkedHashMap<>(sc);
                sc2.put("index", 2);
                sc2.put("visualPrompt", expanded + " (Cảnh cận chi tiết & chốt đơn)");
                scList.add(sc2);
            }

            Map<String, Object> job = new LinkedHashMap<>();
            job.put("id", jid);
            job.put("type", "prompt");
            job.put("status", "queued");
            job.put("progress", 5);
            job.put("currentStep", "Đang chờ worker trong hàng đợi...");
            job.put("title", "Prompt #" + (i + 1) + ": " + (expanded.length() > 48 ? expanded.substring(0, 48) + "..." : expanded));
            job.put("productId", productId);
            job.put("kocId", kocId);
            job.put("kocName", koc != null ? LocalJson.getString(koc, "name", "KOC Tự động") : "Không KOC");
            job.put("aspectRatio", aspectRatio);
            job.put("resolution", resolution);
            job.put("durationSec", durationSec);
            job.put("musicId", musicId);
            job.put("videoProvider", GoogleFlowAccountService.normalizeProvider(LocalJson.getString(req, "videoProvider", "muse")));
            job.put("googleModel", GoogleVeoApiClient.normalizeModel(LocalJson.getString(req, "googleModel", "")));
            job.put("fallbackToMuse", !Boolean.FALSE.equals(req.get("fallbackToMuse")));
            job.put("scenes", scList);
            job.put("createdAt", System.currentTimeMillis());
            job.put("updatedAt", System.currentTimeMillis());

            prependJob(job);
            created.add(job);
            enqueueJobExecution(jid);
        }
        return Map.of("ok", true, "queuedCount", created.size(), "jobs", created);
    }

    // ==================== 7. DAG WORKER POOL & CHECKPOINT RETRY ====================

    private void enqueueJobExecution(String jobId) {
        workerPool.submit(() -> runJobDagPipeline(jobId, -1));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> retryOrEditJobScene(Map<String, Object> req) {
        String jobId = LocalJson.getString(req, "jobId", "").trim();
        int sceneIndex = getInt(req, "sceneIndex", -1);
        Map<String, Object> job = findById(jobsFile, "jobs", jobId);
        if (job == null) return Map.of("ok", false, "error", "Không tìm thấy job.");

        if (job.get("scenes") instanceof List<?> list && sceneIndex >= 0 && sceneIndex < list.size()) {
            Map<String, Object> sc = (Map<String, Object>) list.get(sceneIndex);
            String newPrompt = LocalJson.getString(req, "visualPrompt", "");
            String newNarration = LocalJson.getString(req, "narration", "");
            String newMotion = LocalJson.getString(req, "motionPrompt", "");
            String editNote = LocalJson.getString(req, "editNote", "");
            if (!newPrompt.isEmpty()) sc.put("visualPrompt", newPrompt);
            if (!editNote.isEmpty()) sc.put("visualPrompt", LocalJson.getString(sc, "visualPrompt", "") + ". Yêu cầu sửa: " + editNote);
            if (req.containsKey("narration")) {
                sc.put("narration", newNarration);
                sc.put("subtitle", newNarration);
            }
            if (!newMotion.isEmpty()) sc.put("motionPrompt", newMotion);
            sc.put("status", "pending");
            sc.put("clipUrl", "");
            sc.put("error", "");
            job.put("scenes", list);
            job.put("status", "queued");
            job.put("currentStep", "Chờ chạy lại Cảnh " + (sceneIndex + 1));
            upsertById(jobsFile, "jobs", jobId, job, 120);
            broadcastEvent("job_update", job);
            workerPool.submit(() -> runJobDagPipeline(jobId, sceneIndex));
            return Map.of("ok", true);
        }
        return Map.of("ok", false, "error", "Cảnh không hợp lệ.");
    }

    public Map<String, Object> retryFullJob(Map<String, Object> req) {
        String jobId = LocalJson.getString(req, "jobId", "").trim();
        Map<String, Object> job = findById(jobsFile, "jobs", jobId);
        if (job == null) return Map.of("ok", false, "error", "Không tìm thấy job.");
        job.put("status", "queued");
        job.put("error", "");
        job.put("currentStep", "Đang xếp hàng chạy lại...");
        upsertById(jobsFile, "jobs", jobId, job, 120);
        broadcastEvent("job_update", job);
        workerPool.submit(() -> runJobDagPipeline(jobId, -1));
        return Map.of("ok", true);
    }

    @SuppressWarnings("unchecked")
    private void runJobDagPipeline(String jobId, int onlySceneIdx) {
        try {
            while (queuePaused) {
                Thread.sleep(1200);
            }
            Map<String, Object> job = findById(jobsFile, "jobs", jobId);
            if (job == null) return;

            updateJobProgress(jobId, "processing", 10, "Khởi tạo tài nguyên DAG (KOC + Sản phẩm)...");

            String type = LocalJson.getString(job, "type", "sales");
            String aspectRatio = LocalJson.getString(job, "aspectRatio", "9:16");
            String resolution = LocalJson.getString(job, "resolution", "1080p");
            String productId = LocalJson.getString(job, "productId", "");
            Map<String, Object> product = findById(productsFile, "products", productId);
            String colorName = LocalJson.getString(job, "colorName", "");

            // Gom anh tham chieu KOC + San pham (dedup, toi da 6 anh)
            List<String> refDataUrls = new ArrayList<>();
            Set<String> seenRefSrcUrls = new LinkedHashSet<>();
            List<String> kocIds = extractStringList(job, "kocIds");
            String singleKocId = LocalJson.getString(job, "kocId", "");
            if (!singleKocId.isEmpty() && !kocIds.contains(singleKocId)) kocIds.add(0, singleKocId);

            String voiceId = "";
            String colorDesign = "";
            if ("dance".equals(type) && job.get("dancerSlots") instanceof List<?> slotsList && !slotsList.isEmpty()) {
                for (Object so : slotsList) {
                    if (!(so instanceof Map<?, ?> sm)) continue;
                    Map<String, Object> slot = (Map<String, Object>) sm;
                    String kid = LocalJson.getString(slot, "kocId", "");
                    if (voiceId.isEmpty() && !kid.isEmpty()) {
                        Map<String, Object> ko = findById(kocsFile, "kocs", kid);
                        if (ko != null) voiceId = LocalJson.getString(ko, "voiceId", "");
                    }
                    String kf = LocalJson.getString(slot, "kocFrontUrl", "");
                    if (!kf.isEmpty() && seenRefSrcUrls.add(kf)) {
                        String d = resolveLocalMediaAsDataUrl(kf);
                        if (!d.isEmpty()) refDataUrls.add(d);
                    }
                    String ci = LocalJson.getString(slot, "colorImageUrl", "");
                    if (!ci.isEmpty() && seenRefSrcUrls.add(ci)) {
                        String d = resolveLocalMediaAsDataUrl(ci);
                        if (!d.isEmpty()) refDataUrls.add(d);
                    }
                    String cd = LocalJson.getString(slot, "colorDesign", "");
                    if (colorDesign.isEmpty() && !cd.isEmpty()) colorDesign = cd;
                }
            } else {
                for (String kid : kocIds) {
                    Map<String, Object> koc = findById(kocsFile, "kocs", kid);
                    if (koc == null) continue;
                    if (voiceId.isEmpty()) voiceId = LocalJson.getString(koc, "voiceId", "");
                    String kf = LocalJson.getString(koc, "frontUrl", "");
                    if (!kf.isEmpty() && seenRefSrcUrls.add(kf)) {
                        String d = resolveLocalMediaAsDataUrl(kf);
                        if (!d.isEmpty()) refDataUrls.add(d);
                    }
                }
                if (product != null && product.get("colors") instanceof List<?> cl) {
                    for (Object o : cl) {
                        if (!(o instanceof Map<?, ?> cm)) continue;
                        Map<String, Object> cmap = (Map<String, Object>) cm;
                        if (colorName.isEmpty() || colorName.equalsIgnoreCase(LocalJson.getString(cmap, "name", ""))) {
                            colorDesign = LocalJson.getString(cmap, "designDetails", "");
                            String ci = LocalJson.getString(cmap, "imageUrl", "");
                            if (!ci.isEmpty() && seenRefSrcUrls.add(ci)) {
                                String d = resolveLocalMediaAsDataUrl(ci);
                                if (!d.isEmpty()) refDataUrls.add(d);
                            }
                            break;
                        }
                    }
                }
            }
            if (voiceId.isEmpty()) voiceId = resolveDefaultVoiceId("female");

            // Buoc A: Neu chua co scenes (sales / dance), tao kich ban + tai mau nhay neu la dance
            List<Map<String, Object>> scenes = job.get("scenes") instanceof List<?> sl
                    ? new ArrayList<>((List<Map<String, Object>>) sl)
                    : new ArrayList<>();
            String customAudioFile = LocalJson.getString(job, "sampleAudioPath", "");
            String sampleAudioUrl = LocalJson.getString(job, "sampleAudioUrl", "");

            if (scenes.isEmpty() && "dance".equals(type)) {
                updateJobProgress(jobId, "processing", 16, "Lấy video nhảy mẫu & trích âm thanh + phân tích vũ đạo...");
                String sampleUrl = LocalJson.getString(job, "sampleUrl", "");
                String dedupKey = LocalJson.getString(job, "dedupKey", "");
                String durationMode = LocalJson.getString(job, "durationMode", "match_sample");
                int targetDur = Math.max(5, Math.min(getInt(job, "targetDurationSec", 20), 60));
                int bgIdx = getInt(job, "sceneIndexBg", 0);

                Path dlVideo = ensureDanceSampleCached(sampleUrl, dedupKey);
                if (dlVideo == null) dlVideo = downloadSampleVideo(sampleUrl, jobId);
                String ffmpegExe = scriptStudio.resolveFfmpegExecutable();
                if (dlVideo != null && Files.isRegularFile(dlVideo)) {
                    Path aud = rendersDir.resolve(jobId + "_sample_audio.mp3");
                    if (ffmpegExe != null) {
                        runProcess(List.of(ffmpegExe, "-y", "-i", dlVideo.toString(), "-vn", "-acodec", "libmp3lame", "-q:a", "4", aud.toString()), 45);
                        if (Files.isRegularFile(aud)) {
                            customAudioFile = aud.toString();
                            sampleAudioUrl = "/affiliate-media/renders/" + aud.getFileName();
                        }
                    }
                    double actualDur = ffmpegExe != null ? probeDurationSeconds(ffmpegExe, dlVideo) : 0;
                    if ("match_sample".equals(durationMode) && actualDur > 4.0) {
                        targetDur = Math.min(60, Math.max(5, (int) Math.round(actualDur)));
                    }
                }

                int clipsNeeded = Math.min(6, Math.max(1, (int) Math.ceil(targetDur / 10.0)));
                List<String> motionSegs = extractStringList(job, "motionSegments");
                if (dlVideo != null && ffmpegExe != null && motionSegs.size() < clipsNeeded) {
                    updateJobProgress(jobId, "processing", 21, "Muse Vision đang đọc nhịp vũ đạo (" + clipsNeeded + " đoạn)...");
                    List<String> analyzed = analyzeDanceChoreographySegments(ffmpegExe, dlVideo, targetDur, clipsNeeded);
                    if (!analyzed.isEmpty()) motionSegs = analyzed;
                }

                String bgSpot = DANCE_BACKGROUNDS_12[bgIdx % DANCE_BACKGROUNDS_12.length];
                int personCount = Math.max(1, getInt(job, "personCount", 1));
                StringBuilder wardrobeSpec = new StringBuilder();
                if (job.get("dancerSlots") instanceof List<?> slotsList && !slotsList.isEmpty()) {
                    for (int idx = 0; idx < slotsList.size(); idx++) {
                        if (!(slotsList.get(idx) instanceof Map<?, ?> sm)) continue;
                        Map<String, Object> slMap = (Map<String, Object>) sm;
                        if (idx > 0) wardrobeSpec.append("; ");
                        wardrobeSpec.append("Người #").append(idx + 1).append(" (")
                                .append(LocalJson.getString(slMap, "kocName", "KOC"))
                                .append(", ").append(LocalJson.getString(slMap, "kocPersona", "")).append(")");
                        String cn = LocalJson.getString(slMap, "colorName", "");
                        String cd = LocalJson.getString(slMap, "colorDesign", "");
                        if (!cn.isEmpty() || !cd.isEmpty()) {
                            wardrobeSpec.append(" mặc đúng màu [").append(cn).append("]: ").append(cd);
                        }
                    }
                } else {
                    wardrobeSpec.append(personCount).append(" KOC mặc sản phẩm: ").append(colorDesign);
                }

                int remaining = targetDur;
                for (int s = 1; s <= clipsNeeded; s++) {
                    int segDur = s < clipsNeeded ? 10 : Math.max(5, Math.min(10, remaining));
                    remaining -= segDur;
                    String segChoreo = (s - 1) < motionSegs.size()
                            ? motionSegs.get(s - 1)
                            : ("Vũ đạo bắt trend nhịp " + s + "/" + clipsNeeded + ", lắc hông + chuyển động tay khớp beat dứt khoát");

                    Map<String, Object> sc = new LinkedHashMap<>();
                    sc.put("index", s);
                    sc.put("durationSec", segDur);
                    sc.put("visualPrompt", "Video nhảy trend Việt Nam (" + personCount + " người). "
                            + wardrobeSpec
                            + ". Bối cảnh quay: " + bgSpot
                            + ". Vũ đạo đoạn " + s + "/" + clipsNeeded + ": " + segChoreo
                            + (s > 1 ? ". Nối tiếp mượt mà từ tư thế cuối cảnh trước" : "")
                            + ", giữ đúng khuôn mặt KOC và từng chi tiết hình in trang phục, quay toàn thân sắc nét, tỉ lệ " + aspectRatio);
                    sc.put("motionPrompt", segChoreo);
                    sc.put("narration", "");
                    sc.put("subtitle", "");
                    sc.put("status", "pending");
                    scenes.add(sc);
                }
                updateJobFields(jobId, Map.of(
                        "scenes", scenes,
                        "targetDurationSec", targetDur,
                        "sampleAudioPath", customAudioFile,
                        "sampleAudioUrl", sampleAudioUrl));
            } else if (scenes.isEmpty()) {
                updateJobProgress(jobId, "processing", 18, "AI tự chọn dạng video & viết kịch bản chi tiết...");
                Map<String, Object> planRes = planSalesVideo(Map.of(
                        "productId", productId,
                        "kocId", singleKocId,
                        "colorName", colorName,
                        "formatId", LocalJson.getString(job, "formatId", "auto"),
                        "durationSec", getInt(job, "durationSec", 10),
                        "aspectRatio", aspectRatio,
                        "customPrompt", LocalJson.getString(job, "customPrompt", "")
                ));
                if (planRes.get("scenes") instanceof List<?> ps) {
                    scenes = new ArrayList<>((List<Map<String, Object>>) ps);
                }
                if (planRes.get("format") instanceof Map<?, ?> fm) {
                    updateJobFields(jobId, Map.of(
                            "formatName", LocalJson.getString((Map<String, Object>) fm, "name", ""),
                            "scenes", scenes));
                }
            }

            if (scenes.isEmpty()) {
                updateJobProgress(jobId, "failed", 100, "Không tạo được danh sách cảnh.");
                return;
            }

            // Buoc B + C: Chay song song/tuan tu tung canh voi Checkpointing & Retry mang
            String ffmpeg = scriptStudio.resolveFfmpegExecutable();
            if (ffmpeg == null) {
                updateJobProgress(jobId, "failed", 100, "Không tìm thấy ffmpeg.");
                return;
            }

            final int totalScenes = scenes.size();
            final Path[] readyClipArr = new Path[totalScenes];
            final List<Integer> toRunIndices = new ArrayList<>();
            for (int i = 0; i < totalScenes; i++) {
                Map<String, Object> sc = scenes.get(i);
                String scStatus = LocalJson.getString(sc, "status", "pending");
                String existingClip = LocalJson.getString(sc, "clipUrl", "");
                Path localClipPath = resolveAffiliateMediaPath(existingClip);
                boolean shouldRun = (onlySceneIdx < 0 || onlySceneIdx == i)
                        && (!"succeeded".equals(scStatus) || localClipPath == null || !Files.isRegularFile(localClipPath));
                if (!shouldRun && localClipPath != null && Files.isRegularFile(localClipPath)) {
                    readyClipArr[i] = localClipPath;
                } else if (shouldRun) {
                    toRunIndices.add(i);
                }
            }

            if (!toRunIndices.isEmpty()) {
                final int[] dims = BatchStudioService.resolveDimensions(aspectRatio, resolution);
                final java.util.concurrent.atomic.AtomicInteger doneScenes = new java.util.concurrent.atomic.AtomicInteger(0);
                final java.util.concurrent.atomic.AtomicInteger failedIdx = new java.util.concurrent.atomic.AtomicInteger(-1);
                final String fVoiceId = voiceId;
                final List<Map<String, Object>> fScenes = scenes;
                final String fVideoProvider = GoogleFlowAccountService.normalizeProvider(
                        LocalJson.getString(job, "videoProvider", GoogleFlowAccountService.PROVIDER_MUSE));
                final String fGoogleModel = GoogleVeoApiClient.normalizeModel(
                        LocalJson.getString(job, "googleModel", GoogleVeoApiClient.MODEL_VEO_31_FAST));
                final boolean fFallbackToMuse = !Boolean.FALSE.equals(job.get("fallbackToMuse"));
                String engLabel = GoogleFlowAccountService.PROVIDER_FLOW.equals(fVideoProvider) ? "Google Flow Web"
                        : (GoogleFlowAccountService.PROVIDER_VEO.equals(fVideoProvider) ? "Google Veo API" : "Muse AI");
                updateJobProgress(jobId, "processing", 25, "Đang chạy song song " + toRunIndices.size() + " cảnh qua " + engLabel + "...");

                java.util.concurrent.CompletionService<Void> ecs = new java.util.concurrent.ExecutorCompletionService<>(scenePool);
                List<java.util.concurrent.Future<Void>> futs = new ArrayList<>();
                for (int idxVal : toRunIndices) {
                    final int i = idxVal;
                    futs.add(ecs.submit(() -> {
                        while (queuePaused) Thread.sleep(1000);
                        Map<String, Object> sc = fScenes.get(i);
                        String prompt = LocalJson.getString(sc, "visualPrompt", "");
                        String narration = LocalJson.getString(sc, "narration", "").trim();
                        int dur = Math.max(5, Math.min(getInt(sc, "durationSec", 5), 10));

                        Path voiceFile = rendersDir.resolve(jobId + "_voice_" + i + ".mp3");
                        boolean hasVoice = false;
                        if (!narration.isEmpty() && !fVoiceId.isEmpty()) {
                            hasVoice = generateSpeechToFile(narration, fVoiceId, voiceFile);
                            if (hasVoice) {
                                double vd = probeDurationSeconds(ffmpeg, voiceFile);
                                if (vd > 1.0) {
                                    synchronized (fScenes) { sc.put("durationSec", Math.round(vd * 10.0) / 10.0); }
                                }
                            }
                        }

                        String vidTaskUrl = submitVideoClipForAffiliate(
                                fVideoProvider, fGoogleModel, fFallbackToMuse,
                                prompt, dur >= 8 ? 10 : 5, aspectRatio, refDataUrls);
                        if (vidTaskUrl.isEmpty()) {
                            synchronized (fScenes) {
                                sc.put("status", "failed");
                                sc.put("error", "Tạo video cảnh " + (i + 1) + " thất bại.");
                                updateJobFields(jobId, Map.of("scenes", fScenes));
                            }
                            failedIdx.compareAndSet(-1, i);
                            return null;
                        }

                        Path rawClip = rendersDir.resolve(jobId + "_raw_" + i + ".mp4");
                        downloadMediaFile(vidTaskUrl, rawClip);
                        Path normClip = rendersDir.resolve(jobId + "_scene_" + i + ".mp4");
                        normalizeAndMuxScene(ffmpeg, rawClip, hasVoice ? voiceFile : null, normClip, dims[0], dims[1]);

                        int finishedCount = doneScenes.incrementAndGet();
                        int pct = 25 + Math.round((finishedCount / (float) Math.max(1, toRunIndices.size())) * 60);
                        synchronized (fScenes) {
                            sc.put("status", "succeeded");
                            sc.put("clipUrl", "/affiliate-media/renders/" + normClip.getFileName());
                            sc.put("error", "");
                            readyClipArr[i] = normClip;
                            updateJobFields(jobId, Map.of("scenes", fScenes));
                        }
                        updateJobProgress(jobId, "processing", pct, "Xong cảnh " + (i + 1) + " (" + finishedCount + "/" + toRunIndices.size() + ")");
                        return null;
                    }));
                }
                for (int k = 0; k < futs.size(); k++) {
                    try { ecs.take().get(); } catch (Exception ignored) {}
                }
                if (failedIdx.get() >= 0) {
                    int fi = failedIdx.get();
                    updateJobProgress(jobId, "failed", 40, "Cảnh " + (fi + 1) + " lỗi — có thể bấm Sửa/Retry riêng cảnh này.");
                    return;
                }
            }

            List<Path> readyClips = new ArrayList<>();
            for (Path p : readyClipArr) {
                if (p != null && Files.isRegularFile(p)) readyClips.add(p);
            }

            // Buoc D: Ghep clean_master.mp4 + xfade (neu la dance) + CTA / subtitles + audio remix
            updateJobProgress(jobId, "processing", 88, "FFmpeg ghép mượt các cảnh & xuất Clean Master...");
            String cleanName = jobId + "_clean.mp4";
            Path cleanOut = rendersDir.resolve(cleanName);
            Map<String, Object> latestJob = findById(jobsFile, "jobs", jobId);
            int finalTargetDur = getInt(latestJob != null ? latestJob : job, "targetDurationSec", 20);
            if ("dance".equals(type) && readyClips.size() > 1) {
                concatDanceWithXfade(ffmpeg, readyClips, cleanOut, 0.35, finalTargetDur);
            } else {
                concatSceneClips(ffmpeg, readyClips, cleanOut);
            }

            if ("dance".equals(type) && Boolean.TRUE.equals(job.get("showCtaOverlay"))) {
                String ctaTxt = LocalJson.getString(job, "ctaText", "").trim();
                if (ctaTxt.isEmpty() && product != null) {
                    String price = LocalJson.getString(product, "price", "").trim();
                    String pName = LocalJson.getString(product, "name", "").trim();
                    ctaTxt = (price.isEmpty() ? pName : (pName + " · " + price)) + " | Bấm giỏ hàng góc trái";
                }
                if (!ctaTxt.isEmpty()) {
                    int[] dims = BatchStudioService.resolveDimensions(aspectRatio, resolution);
                    applyDanceCtaOverlayEnd(ffmpeg, cleanOut, ctaTxt, dims[0], dims[1]);
                }
            }

            Path srtPath = rendersDir.resolve(jobId + ".srt");
            Files.writeString(srtPath, BatchStudioService.buildSrtFromScenes(scenes), StandardCharsets.UTF_8);

            boolean burnSub = !(job.get("burnSubtitles") instanceof Boolean b) || b;
            boolean hasAnySub = scenes.stream().anyMatch(s -> !LocalJson.getString(s, "subtitle", "").trim().isEmpty());
            if (burnSub && hasAnySub && Files.isRegularFile(srtPath)) {
                Path subbed = rendersDir.resolve(jobId + "_sub.mp4");
                String esc = srtPath.toAbsolutePath().toString().replace("\\", "/").replace(":", "\\:").replace("'", "\\'");
                int c = runProcess(List.of(
                        ffmpeg, "-y", "-i", cleanOut.toString(),
                        "-vf", "subtitles='" + esc + "':force_style='Fontsize=17,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,BackColour=&H80000000,BorderStyle=3,Outline=1,Alignment=2,MarginV=36'",
                        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-c:a", "copy",
                        subbed.toString()
                ), 120);
                if (c == 0 && Files.isRegularFile(subbed)) {
                    Files.copy(subbed, cleanOut, StandardCopyOption.REPLACE_EXISTING);
                }
            }

            String cleanUrl = "/affiliate-media/renders/" + cleanName;
            String finalUrl = cleanUrl;

            // Long nhac trend hoac nhac goc cua video nhay
            Path audioToMux = null;
            boolean duck = true;
            String audioMode = LocalJson.getString(job, "audioMode", "original").trim();
            if ("dance".equals(type)) {
                duck = false;
                if ("trend_music".equals(audioMode)) {
                    String musicId = LocalJson.getString(job, "musicId", "").trim();
                    if (!musicId.isEmpty()) {
                        Map<String, Object> track = findById(musicFile, "tracks", musicId);
                        if (track != null) {
                            audioToMux = resolveAffiliateMediaPath(LocalJson.getString(track, "audioUrl", ""));
                        }
                    }
                } else if (!"mute".equals(audioMode) && !customAudioFile.isEmpty() && Files.isRegularFile(Paths.get(customAudioFile))) {
                    audioToMux = Paths.get(customAudioFile);
                }
            } else {
                if (!customAudioFile.isEmpty() && Files.isRegularFile(Paths.get(customAudioFile))) {
                    audioToMux = Paths.get(customAudioFile);
                    duck = false;
                } else {
                    String musicId = LocalJson.getString(job, "musicId", "").trim();
                    if (!musicId.isEmpty()) {
                        Map<String, Object> track = findById(musicFile, "tracks", musicId);
                        if (track != null) {
                            audioToMux = resolveAffiliateMediaPath(LocalJson.getString(track, "audioUrl", ""));
                        }
                    }
                }
            }
            if (audioToMux != null && Files.isRegularFile(audioToMux)) {
                String finalName = jobId + "_final.mp4";
                Path finalPath = rendersDir.resolve(finalName);
                applyMusicMixFast(ffmpeg, cleanOut, audioToMux, finalPath, duck);
                if (Files.isRegularFile(finalPath)) {
                    finalUrl = "/affiliate-media/renders/" + finalName;
                }
            }

            Map<String, Object> finishPatch = new LinkedHashMap<>();
            finishPatch.put("cleanMasterUrl", cleanUrl);
            finishPatch.put("finalVideoUrl", finalUrl);
            if (!sampleAudioUrl.isEmpty()) finishPatch.put("sampleAudioUrl", sampleAudioUrl);
            finishPatch.put("srtUrl", "/affiliate-media/renders/" + srtPath.getFileName());
            finishPatch.put("status", "succeeded");
            finishPatch.put("progress", 100);
            finishPatch.put("currentStep", "Hoàn tất video! Sẵn sàng đăng kênh hoặc đổi nhạc tức thì.");
            updateJobFields(jobId, finishPatch);
            broadcastEvent("job_update", findById(jobsFile, "jobs", jobId));
        } catch (Exception e) {
            updateJobProgress(jobId, "failed", 100, "Lỗi pipeline: " + e.getMessage());
        }
    }

    // ==================== HELPERS ====================

    private String submitVideoClipForAffiliate(
            String videoProvider,
            String googleModel,
            boolean fallbackToMuse,
            String prompt,
            int dur,
            String aspect,
            List<String> refDataUrls) {
        String p = GoogleFlowAccountService.normalizeProvider(videoProvider);
        if ((GoogleFlowAccountService.PROVIDER_FLOW.equals(p) || GoogleFlowAccountService.PROVIDER_VEO.equals(p))
                && googleVideoTasks != null) {
            GoogleVideoTaskService.MuseFallbackBlocking fb = fallbackToMuse ? (reason -> {
                String mUrl = submitMuseVideoWithRetry(prompt, dur, aspect, refDataUrls);
                if (mUrl != null && !mUrl.isBlank()) {
                    return new GoogleVideoTaskService.VideoGenResult(
                            true, mUrl, "", null, "muse", "muse-video", "fallback",
                            "", "Muse AI (Fallback)", 0L, "", false);
                }
                return new GoogleVideoTaskService.VideoGenResult(
                        false, "", "", null, "muse", "muse-video", "fallback",
                        "", "Muse AI (Fallback)", 0L, "Muse AI fallback thất bại.", false);
            }) : null;
            GoogleVideoTaskService.VideoGenRequest req = new GoogleVideoTaskService.VideoGenRequest(
                    p, prompt, googleModel, aspect, dur, "",
                    refDataUrls != null ? refDataUrls : List.of(),
                    false, "", "", fallbackToMuse);
            GoogleVideoTaskService.VideoGenResult res = googleVideoTasks.generateVideoBlocking(req, fb);
            return (res != null && res.ok() && res.url() != null) ? res.url() : "";
        }
        return submitMuseVideoWithRetry(prompt, dur, aspect, refDataUrls);
    }

    private String submitMuseVideoWithRetry(String prompt, int dur, String aspect, List<String> refDataUrls) {
        routeCapability("video");
        String apiKey = resolveApiKeySafe();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", "muse-video");
                body.put("prompt", prompt);
                body.put("duration", dur);
                body.put("aspect_ratio", aspect);
                if (!refDataUrls.isEmpty()) {
                    body.put("images", refDataUrls.subList(0, Math.min(refDataUrls.size(), 6)));
                }
                HttpRequest.Builder reqB = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/generations"))
                        .timeout(Duration.ofMinutes(2))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
                if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

                HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    Map<String, Object> obj = LocalJson.parseObject(resp.body());
                    String taskId = LocalJson.getString(obj, "id", "");
                    if (taskId.isEmpty()) taskId = LocalJson.getString(obj, "task_id", "");
                    if (!taskId.isEmpty()) {
                        for (int poll = 0; poll < 150; poll++) {
                            Thread.sleep(3000);
                            HttpRequest.Builder gb = HttpRequest.newBuilder()
                                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/" + taskId))
                                    .timeout(Duration.ofSeconds(30))
                                    .GET();
                            if (!apiKey.isEmpty()) gb.header("Authorization", "Bearer " + apiKey);
                            HttpResponse<String> gResp = httpClient.send(gb.build(), HttpResponse.BodyHandlers.ofString());
                            if (gResp.statusCode() >= 200 && gResp.statusCode() < 300) {
                                Map<String, Object> st = LocalJson.parseObject(gResp.body());
                                String s = LocalJson.getString(st, "status", "");
                                if ("completed".equals(s) || "succeeded".equals(s)) {
                                    return LocalJson.getString(st, "url", "");
                                }
                                if ("failed".equals(s) || "error".equals(s)) break;
                            }
                        }
                    }
                }
                Thread.sleep(2000L * (attempt + 1));
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    private void generateImageToFile(String prompt, String aspect, List<String> refs, Path dest)
            throws IOException, InterruptedException {
        routeCapability("image");
        String apiKey = resolveApiKeySafe();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "muse-image");
        body.put("prompt", prompt);
        body.put("n", 1);
        body.put("size", aspect);
        if (!refs.isEmpty()) body.put("images", refs.subList(0, Math.min(refs.size(), 3)));

        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/images/generations"))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
        if (!apiKey.isEmpty()) reqB.header("Authorization", "Bearer " + apiKey);

        HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
            Map<String, Object> parsed = LocalJson.parseObject(resp.body());
            if (parsed.get("data") instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> rawFirst) {
                @SuppressWarnings("unchecked")
                Map<String, Object> first = (Map<String, Object>) rawFirst;
                String url = LocalJson.getString(first, "url", "");
                if (!url.isEmpty()) {
                    downloadMediaFile(url, dest);
                } else {
                    String b64 = LocalJson.getString(first, "b64_json", "");
                    if (!b64.isEmpty()) Files.write(dest, Base64.getDecoder().decode(b64));
                }
            }
        }
    }

    private boolean generateSpeechToFile(String text, String voiceId, Path dest) {
        try {
            routeCapability("speech");
            String apiKey = resolveApiKeySafe();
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
            if (!apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
            HttpResponse<byte[]> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body().length > 100) {
                Files.write(dest, resp.body());
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private String resolveDefaultVoiceId(String gender) {
        try {
            String apiKey = resolveApiKeySafe();
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/audio/voices?language=vi"))
                    .timeout(Duration.ofSeconds(10))
                    .GET();
            if (!apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> root = LocalJson.parseObject(resp.body());
                Object raw = root.get("voices") instanceof List<?> ? root.get("voices") : root.get("data");
                if (raw instanceof List<?> list) {
                    String want = "male".equalsIgnoreCase(gender) ? "male" : "female";
                    String fallback = "";
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> vm = (Map<String, Object>) m;
                        String id = LocalJson.getString(vm, "id", "");
                        if (fallback.isEmpty()) fallback = id;
                        String g = LocalJson.getString(vm, "gender", "").toLowerCase();
                        String n = LocalJson.getString(vm, "name", "").toLowerCase();
                        if (g.contains(want) || ("male".equals(want) && n.contains("nam")) || ("female".equals(want) && (n.contains("nữ") || n.contains("nu")))) {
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

    private void normalizeAndMuxScene(String ffmpeg, Path rawClip, Path voiceFile, Path outClip, int w, int h)
            throws IOException, InterruptedException {
        String vf = "scale=" + w + ":" + h + ":force_original_aspect_ratio=decrease,pad=" + w + ":" + h + ":(ow-iw)/2:(oh-ih)/2,setsar=1";
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(rawClip.toString());
        if (voiceFile != null && Files.isRegularFile(voiceFile)) {
            cmd.add("-i");
            cmd.add(voiceFile.toString());
            cmd.addAll(List.of("-map", "0:v", "-map", "1:a", "-vf", vf,
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-ar", "44100", "-ac", "2", "-shortest", outClip.toString()));
        } else {
            cmd.addAll(List.of("-vf", vf,
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-ar", "44100", "-ac", "2", outClip.toString()));
        }
        runProcess(cmd, 120);
    }

    private List<String> analyzeDanceChoreographySegments(String ffmpeg, Path dlVideo, int targetDur, int clipsNeeded) {
        List<String> out = new ArrayList<>();
        try {
            List<String> frames = extractDanceRepresentativeFrames(ffmpeg, dlVideo, targetDur, "seg_" + System.currentTimeMillis());
            if (frames.isEmpty()) return out;
            String sys = """
                    Bạn là đạo diễn vũ đạo AI. Dựa theo chuỗi khung hình trích xuất từ video nhảy mẫu (~%ds), hãy mô tả CHÍNH XÁC chuỗi động tác cho đúng %d đoạn video nối tiếp (mỗi đoạn ~5-10s) để ghép thành video nhảy dài %ds liền mạch không ngắt quãng.
                    Trả về DUY NHẤT JSON: {"segments":["Đoạn 1: ...","Đoạn 2: ..."]}
                    """.formatted(targetDur, clipsNeeded, targetDur);
            List<Object> content = new ArrayList<>();
            content.add(Map.of("type", "text", "text", "Hãy chia đúng " + clipsNeeded + " đoạn động tác khớp tiến trình video:"));
            for (String f : frames) content.add(Map.of("type", "image_url", "image_url", Map.of("url", f)));
            String raw = callMuseChat(sys, content, 0.35);
            Map<String, Object> parsed = parseJsonFromReply(raw);
            if (parsed.get("segments") instanceof List<?> segList) {
                for (Object o : segList) {
                    String s = String.valueOf(o).trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void concatDanceWithXfade(String ffmpeg, List<Path> clips, Path outPath, double fadeSec, int maxDurationSec)
            throws IOException, InterruptedException {
        if (clips.size() <= 1) {
            concatSceneClips(ffmpeg, clips, outPath);
            return;
        }
        try {
            List<Double> durs = new ArrayList<>();
            double minDur = 99.0;
            for (Path c : clips) {
                double d = probeDurationSeconds(ffmpeg, c);
                if (d <= 0.5) d = 10.0;
                durs.add(d);
                if (d < minDur) minDur = d;
            }
            double safeFade = Math.max(0.15, Math.min(fadeSec, minDur / 4.0));

            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpeg);
            cmd.add("-y");
            for (Path c : clips) {
                cmd.add("-i");
                cmd.add(c.toString());
            }
            cmd.addAll(List.of("-f", "lavfi", "-i", "anullsrc=channel_layout=stereo:sample_rate=44100"));

            StringBuilder fc = new StringBuilder();
            for (int i = 0; i < clips.size(); i++) {
                fc.append("[").append(i).append(":v]fps=30,format=yuv420p,setsar=1[v").append(i).append("];");
            }
            String prev = "v0";
            double accDur = durs.get(0);
            for (int i = 1; i < clips.size(); i++) {
                double offset = Math.max(0.5, accDur - safeFade);
                String nextOut = (i == clips.size() - 1) ? "vout" : ("vx" + i);
                fc.append("[").append(prev).append("][v").append(i).append("]xfade=transition=fade:duration=")
                        .append(String.format(Locale.US, "%.2f", safeFade))
                        .append(":offset=").append(String.format(Locale.US, "%.2f", offset))
                        .append("[").append(nextOut).append("]");
                if (i < clips.size() - 1) fc.append(";");
                accDur = offset + durs.get(i);
                prev = nextOut;
            }

            int anullIdx = clips.size();
            cmd.addAll(List.of(
                    "-filter_complex", fc.toString(),
                    "-map", "[vout]",
                    "-map", anullIdx + ":a",
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-ar", "44100", "-ac", "2",
                    "-t", String.valueOf(Math.max(5, Math.min(60, maxDurationSec))),
                    "-shortest",
                    outPath.toString()
            ));
            int code = runProcess(cmd, 240);
            if (code == 0 && Files.isRegularFile(outPath) && Files.size(outPath) > 10_000L) {
                return;
            }
        } catch (Exception ignored) {
        }
        concatSceneClips(ffmpeg, clips, outPath);
    }

    private void applyDanceCtaOverlayEnd(String ffmpeg, Path videoPath, String ctaText, int width, int height) {
        try {
            double totalDur = probeDurationSeconds(ffmpeg, videoPath);
            double startAt = Math.max(0.0, totalDur - 4.0);
            String cleanText = ctaText.trim()
                    .replace("\\", "\\\\")
                    .replace(":", "\\:")
                    .replace("'", "\\'")
                    .replace("%", "\\%");
            String fontOpt = Files.isRegularFile(Paths.get("C:/Windows/Fonts/arial.ttf"))
                    ? "fontfile='C\\:/Windows/Fonts/arial.ttf':"
                    : "";
            int fs = Math.max(20, width / 34);
            String vf = "drawbox=x=24:y=h-120:w=iw-48:h=68:color=black@0.68:t=fill:enable='gte(t,"
                    + String.format(Locale.US, "%.2f", startAt) + ")',"
                    + "drawtext=" + fontOpt + "text='" + cleanText + "':fontcolor=#fde047:fontsize=" + fs
                    + ":x=(w-text_w)/2:y=h-98:enable='gte(t," + String.format(Locale.US, "%.2f", startAt) + ")'";
            Path tmp = rendersDir.resolve("cta_" + System.currentTimeMillis() + ".mp4");
            int c = runProcess(List.of(
                    ffmpeg, "-y", "-i", videoPath.toString(),
                    "-vf", vf,
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-c:a", "copy",
                    tmp.toString()
            ), 120);
            if (c == 0 && Files.isRegularFile(tmp)) {
                Files.copy(tmp, videoPath, StandardCopyOption.REPLACE_EXISTING);
                Files.deleteIfExists(tmp);
            }
        } catch (Exception ignored) {
        }
    }

    private void concatSceneClips(String ffmpeg, List<Path> clips, Path outPath) throws IOException, InterruptedException {
        if (clips.size() == 1) {
            Files.copy(clips.get(0), outPath, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Path listFile = rendersDir.resolve("concat_" + System.currentTimeMillis() + ".txt");
        StringBuilder sb = new StringBuilder();
        for (Path p : clips) {
            sb.append("file '").append(p.toAbsolutePath().toString().replace("'", "'\\''")).append("'\n");
        }
        Files.writeString(listFile, sb.toString(), StandardCharsets.UTF_8);
        int code = runProcess(List.of(ffmpeg, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toString(), "-c", "copy", outPath.toString()), 120);
        if (code != 0 || !Files.isRegularFile(outPath)) {
            runProcess(List.of(ffmpeg, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-ar", "44100", "-ac", "2", outPath.toString()), 180);
        }
        Files.deleteIfExists(listFile);
    }

    private void applyMusicMixFast(String ffmpeg, Path videoIn, Path musicIn, Path videoOut, boolean duckVoice)
            throws IOException, InterruptedException {
        int code = -1;
        if (duckVoice) {
            // Ducking nhac nen -18dB duoi giong noi chinh
            code = runProcess(List.of(
                    ffmpeg, "-y", "-i", videoIn.toString(), "-stream_loop", "-1", "-i", musicIn.toString(),
                    "-filter_complex", "[1:a]volume=-18dB[bg];[0:a][bg]amix=inputs=2:duration=first:dropout_transition=2[aout]",
                    "-map", "0:v", "-map", "[aout]",
                    "-c:v", "copy", "-c:a", "aac", "-ar", "44100", "-ac", "2", "-shortest", videoOut.toString()
            ), 60);
        }
        if (code != 0 || !Files.isRegularFile(videoOut)) {
            runProcess(List.of(
                    ffmpeg, "-y", "-i", videoIn.toString(), "-stream_loop", "-1", "-i", musicIn.toString(),
                    "-map", "0:v", "-map", "1:a",
                    "-c:v", "copy", "-c:a", "aac", "-ar", "44100", "-ac", "2", "-shortest", videoOut.toString()
            ), 60);
        }
    }

    public byte[] exportJobsZip(Map<String, Object> req) throws IOException {
        List<String> wantIds = extractStringList(req, "jobIds");
        List<Map<String, Object>> jobs = loadList(jobsFile, "jobs");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        StringBuilder csv = new StringBuilder("\uFEFFSTT,Title,Type,Channel,KOC,Resolution,VideoFile\r\n");

        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            int stt = 1;
            for (Map<String, Object> j : jobs) {
                String jid = LocalJson.getString(j, "id", "");
                if (!wantIds.isEmpty() && !wantIds.contains(jid)) continue;
                if (!"succeeded".equals(LocalJson.getString(j, "status", ""))) continue;

                Path vid = resolveAffiliateMediaPath(LocalJson.getString(j, "finalVideoUrl", ""));
                String entryName = "";
                if (vid != null && Files.isRegularFile(vid)) {
                    entryName = stt + "_" + vid.getFileName();
                    zos.putNextEntry(new ZipEntry("videos/" + entryName));
                    zos.write(Files.readAllBytes(vid));
                    zos.closeEntry();
                }
                Path srt = resolveAffiliateMediaPath(LocalJson.getString(j, "srtUrl", ""));
                if (srt != null && Files.isRegularFile(srt)) {
                    zos.putNextEntry(new ZipEntry("subtitles/" + stt + "_" + srt.getFileName()));
                    zos.write(Files.readAllBytes(srt));
                    zos.closeEntry();
                }
                csv.append(stt).append(",")
                        .append(csvCell(LocalJson.getString(j, "title", ""))).append(",")
                        .append(csvCell(LocalJson.getString(j, "type", ""))).append(",")
                        .append(csvCell(LocalJson.getString(j, "channel", ""))).append(",")
                        .append(csvCell(LocalJson.getString(j, "kocName", ""))).append(",")
                        .append(csvCell(LocalJson.getString(j, "aspectRatio", "") + " " + LocalJson.getString(j, "resolution", ""))).append(",")
                        .append(csvCell(entryName)).append("\r\n");
                stt++;
            }
            zos.putNextEntry(new ZipEntry("affiliate-studio-summary.csv"));
            zos.write(csv.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private Map<String, Object> saveUploadFile(Map<String, Object> body) throws IOException {
        String filename = LocalJson.getString(body, "filename", "file.bin").trim();
        String dataUrl = LocalJson.getString(body, "dataUrl", "").trim();
        if (dataUrl.isEmpty()) return Map.of("ok", false, "error", "Thiếu dữ liệu upload");
        int comma = dataUrl.indexOf(',');
        byte[] bytes = Base64.getDecoder().decode(comma >= 0 ? dataUrl.substring(comma + 1) : dataUrl);
        int dot = filename.lastIndexOf('.');
        String ext = dot >= 0 ? filename.substring(dot).replaceAll("[^a-zA-Z0-9.]", "") : ".bin";
        String safe = "aff_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 5) + ext;
        Files.write(uploadsDir.resolve(safe), bytes);
        return Map.of("ok", true, "filename", safe, "url", "/affiliate-media/uploads/" + safe);
    }

    private Path downloadSampleVideo(String url, String jobId) {
        if (url == null || url.isBlank()) return null;
        Path ytdlp = resolveYtDlpExecutable();
        if (ytdlp == null) return null;
        try {
            Path outTpl = rendersDir.resolve(jobId + "_src.%(ext)s");
            runProcess(List.of(ytdlp.toString(), "--no-playlist", "--max-filesize", "80M", "-f", "mp4/best[height<=720]/best", "-o", outTpl.toString(), url), 90);
            return findPrefixFile(rendersDir, jobId + "_src");
        } catch (Exception e) {
            return null;
        }
    }

    private void downloadMediaFile(String url, Path dest) throws IOException, InterruptedException {
        if (url != null && url.startsWith("/google-media/") && googleVideoTasks != null) {
            String fn = url.substring("/google-media/".length());
            Path localGoogle = googleVideoTasks.resolveMediaFile(fn);
            if (localGoogle != null && Files.isRegularFile(localGoogle)) {
                Files.copy(localGoogle, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return;
            }
        }
        String full = url.startsWith("http") ? url : (config.getPythonBaseUrl() + (url.startsWith("/v1/") ? url : "/v1" + url));
        HttpResponse<byte[]> dl = httpClient.send(
                HttpRequest.newBuilder().uri(URI.create(full)).timeout(Duration.ofSeconds(60)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (dl.statusCode() >= 200 && dl.statusCode() < 300 && dl.body().length > 0) {
            Files.write(dest, dl.body());
        }
    }

    private String resolveLocalMediaAsDataUrl(String url) {
        if (url == null || url.isBlank()) return "";
        if (url.startsWith("data:")) return url;
        Path p = resolveAffiliateMediaPath(url);
        if (p != null && Files.isRegularFile(p)) {
            try {
                byte[] b = Files.readAllBytes(p);
                String l = p.getFileName().toString().toLowerCase();
                String mime = l.endsWith(".jpg") || l.endsWith(".jpeg") ? "image/jpeg" : (l.endsWith(".webp") ? "image/webp" : "image/png");
                return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(b);
            } catch (IOException ignored) {
            }
        }
        return "";
    }

    private Path resolveAffiliateMediaPath(String url) {
        if (url == null || !url.startsWith("/affiliate-media/")) return null;
        String rel = url.substring("/affiliate-media/".length());
        Path p = baseDir.resolve(rel).normalize();
        return p.startsWith(baseDir) ? p : null;
    }

    private String fetchHtmlProductMeta(String url) {
        try {
            HttpResponse<String> resp = httpClient.send(
                    HttpRequest.newBuilder().uri(URI.create(url)).timeout(Duration.ofSeconds(12))
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 400 && resp.body() != null) {
                String b = resp.body();
                StringBuilder sb = new StringBuilder();
                var mt = java.util.regex.Pattern.compile("<title[^>]*>(.*?)</title>", java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL).matcher(b);
                if (mt.find()) sb.append("Title: ").append(mt.group(1).replaceAll("\\s+", " ").trim()).append("\n");
                var mm = java.util.regex.Pattern.compile("<meta[^>]+(?:property|name)=[\"'](og:title|og:description|description)[\"'][^>]+content=[\"']([^\"']*)[\"']", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(b);
                while (mm.find()) sb.append(mm.group(1)).append(": ").append(mm.group(2)).append("\n");
                return sb.toString();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private String callMuseChat(String sysPrompt, List<Object> userContent, double temp) throws IOException, InterruptedException {
        routeCapability("chat");
        String apiKey = resolveApiKeySafe();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "muse-spark");
        body.put("stream", false);
        body.put("temperature", temp);
        body.put("messages", List.of(
                Map.of("role", "system", "content", sysPrompt),
                Map.of("role", "user", "content", userContent)
        ));
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
        if (!apiKey.isEmpty()) b.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Muse AI (" + resp.statusCode() + "): " + resp.body());
        }
        Map<String, Object> parsed = LocalJson.parseObject(resp.body());
        if (parsed.get("choices") instanceof List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> ch0
                && ((Map<String, Object>) ch0).get("message") instanceof Map<?, ?> msg) {
            return LocalJson.getString((Map<String, Object>) msg, "content", "").trim();
        }
        return "";
    }

    private String resolveApiKeySafe() {
        try {
            return apiKeySupplier != null ? apiKeySupplier.get() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private Path resolveYtDlpExecutable() {
        Path venv = Paths.get("muse2api", "packages", "backend", ".venv", "Scripts", "yt-dlp.exe").toAbsolutePath();
        if (Files.isRegularFile(venv)) return venv;
        try {
            if (new ProcessBuilder("yt-dlp", "--version").start().waitFor() == 0) return Paths.get("yt-dlp");
        } catch (Exception ignored) {
        }
        return null;
    }

    private Path findPrefixFile(Path dir, String prefix) throws IOException {
        try (var s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().startsWith(prefix)).findFirst().orElse(null);
        }
    }

    private double probeDurationSeconds(String ffmpeg, Path media) {
        try {
            Process p = new ProcessBuilder(ffmpeg, "-i", media.toString()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            var m = java.util.regex.Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)").matcher(out);
            if (m.find()) {
                return Double.parseDouble(m.group(1)) * 3600 + Double.parseDouble(m.group(2)) * 60 + Double.parseDouble(m.group(3));
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    private int runProcess(List<String> cmd, int timeoutSec) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        boolean ok = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
        if (!ok) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadList(Path file, String key) {
        synchronized (dataLock) {
            try {
                if (!Files.isRegularFile(file)) return new ArrayList<>();
                Map<String, Object> root = LocalJson.parseObject(Files.readString(file, StandardCharsets.UTF_8));
                List<Map<String, Object>> out = new ArrayList<>();
                if (root.get(key) instanceof List<?> l) {
                    for (Object o : l) if (o instanceof Map<?, ?> m) out.add(new LinkedHashMap<>((Map<String, Object>) m));
                }
                return out;
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }
    }

    private void saveList(Path file, String key, List<Map<String, Object>> items) {
        synchronized (dataLock) {
            try {
                Files.writeString(file, LocalJson.stringify(Map.of(key, items)), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
    }

    private Map<String, Object> findById(Path file, String key, String id) {
        if (id == null || id.isBlank()) return null;
        for (Map<String, Object> m : loadList(file, key)) {
            if (id.equals(LocalJson.getString(m, "id", ""))) return m;
        }
        return null;
    }

    private void upsertById(Path file, String key, String id, Map<String, Object> entry, int maxItems) {
        synchronized (dataLock) {
            List<Map<String, Object>> list = loadList(file, key);
            list.removeIf(x -> id.equals(LocalJson.getString(x, "id", "")));
            list.add(0, entry);
            if (list.size() > maxItems) list = new ArrayList<>(list.subList(0, maxItems));
            saveList(file, key, list);
        }
    }

    private void deleteById(Path file, String key, String id) {
        synchronized (dataLock) {
            List<Map<String, Object>> list = loadList(file, key);
            list.removeIf(x -> id.equals(LocalJson.getString(x, "id", "")));
            saveList(file, key, list);
        }
    }

    private void prependJob(Map<String, Object> job) {
        upsertById(jobsFile, "jobs", LocalJson.getString(job, "id", ""), job, 120);
        broadcastEvent("job_update", job);
    }

    private void updateJobFields(String jobId, Map<String, Object> patch) {
        synchronized (dataLock) {
            List<Map<String, Object>> jobs = loadList(jobsFile, "jobs");
            for (Map<String, Object> j : jobs) {
                if (jobId.equals(LocalJson.getString(j, "id", ""))) {
                    j.putAll(patch);
                    j.put("updatedAt", System.currentTimeMillis());
                    saveList(jobsFile, "jobs", jobs);
                    return;
                }
            }
        }
    }

    private void updateJobProgress(String jobId, String status, int pct, String stepMsg) {
        updateJobFields(jobId, Map.of("status", status, "progress", pct, "currentStep", stepMsg));
        Map<String, Object> j = findById(jobsFile, "jobs", jobId);
        if (j != null) broadcastEvent("job_update", j);
    }

    private static List<String> extractStringList(Map<String, Object> map, String key) {
        List<String> out = new ArrayList<>();
        if (map != null && map.get(key) instanceof List<?> l) {
            for (Object o : l) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private static Map<String, Object> parseJsonFromReply(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        int s = raw.indexOf('{');
        int e = raw.lastIndexOf('}');
        if (s >= 0 && e > s) {
            try {
                return LocalJson.parseObject(raw.substring(s, e + 1));
            } catch (Exception ignored) {
            }
        }
        return Map.of();
    }

    private static int getInt(Map<String, Object> m, String key, int fb) {
        Object v = m.get(key);
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (Exception e) {
            return fb;
        }
    }

    private static long getLong(Map<String, Object> m, String key, long fb) {
        Object v = m.get(key);
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return fb;
        }
    }

    private static String csvCell(String val) {
        if (val == null) return "\"\"";
        return "\"" + val.replace("\"", "\"\"").replace("\r", " ").replace("\n", " ") + "\"";
    }
}
