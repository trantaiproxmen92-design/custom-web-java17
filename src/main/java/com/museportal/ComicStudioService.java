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
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dich vu Tao truyen tranh AI (port tu core huynhcongdac/comic-skill) chay 100% tren Muse AI noi bo.
 * Quan ly da du an truyen tai data/comics/<projectId>/, tao kich ban comic.json,
 * sinh sheet 4 goc giu dong nhat mat/nhieu look, ve trang 9:16, soat khung thoai va xuat Cards/ZIP/PDF/CBZ.
 */
public final class ComicStudioService {

    @FunctionalInterface
    public interface CapabilityRouter {
        void route(String capability, String accountId, String proxyId);
    }

    public record LayoutDef(String gridDesc, List<String> cells) {
        int panelCount() { return cells.size(); }
    }

    public static final Map<String, LayoutDef> LAYOUTS = createLayouts();
    private static final int MAX_REFS_PER_CALL = 6;
    private static final Pattern QUOTE_PATTERN = Pattern.compile("\"([^\"]+)\"|“([^”]+)”");

    private final PortalConfig config;
    private final HttpClient httpClient;
    private final CharacterVaultService characterVault;
    private final Path comicsRoot;
    private final Supplier<String> apiKeySupplier;

    private volatile CapabilityRouter capabilityRouter;
    private volatile Runnable onChangeCallback;
    private volatile GoogleFlowAccountService googleAccounts;
    private volatile GoogleVideoTaskService googleVideoTasks;
    private volatile String geminiApiBaseUrl = "https://generativelanguage.googleapis.com";

    void setGeminiApiBaseUrl(String baseUrl) {
        if (baseUrl != null && !baseUrl.isBlank()) {
            this.geminiApiBaseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        }
    }

    private final Object projectLock = new Object();
    private final ExecutorService jobExecutor = Executors.newFixedThreadPool(16, r -> {
        Thread t = new Thread(r, "comic-studio-worker");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<String, ComicJob> jobs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeJobByProject = new ConcurrentHashMap<>();

    public ComicStudioService(
            PortalConfig config,
            HttpClient httpClient,
            CharacterVaultService characterVault,
            Supplier<String> apiKeySupplier) {
        this(config, httpClient, characterVault, Paths.get("data", "comics"), apiKeySupplier);
    }

    public ComicStudioService(
            PortalConfig config,
            HttpClient httpClient,
            CharacterVaultService characterVault,
            Path comicsRoot,
            Supplier<String> apiKeySupplier) {
        this.config = config;
        this.httpClient = httpClient;
        this.characterVault = characterVault;
        this.comicsRoot = comicsRoot.toAbsolutePath();
        this.apiKeySupplier = apiKeySupplier != null ? apiKeySupplier : () -> "";
        try {
            Files.createDirectories(this.comicsRoot);
        } catch (IOException ignored) {
        }
    }

    public void setCapabilityRouter(CapabilityRouter router) {
        this.capabilityRouter = router;
    }

    public void setOnChangeCallback(Runnable cb) {
        this.onChangeCallback = cb;
    }

    public void setGoogleVideoServices(
            GoogleFlowAccountService googleAccounts,
            GoogleVideoTaskService googleVideoTasks) {
        this.googleAccounts = googleAccounts;
        this.googleVideoTasks = googleVideoTasks;
    }

    private void notifyChanged() {
        Runnable cb = this.onChangeCallback;
        if (cb != null) {
            try {
                cb.run();
            } catch (Exception ignored) {
            }
        }
    }

    private static Map<String, LayoutDef> createLayouts() {
        Map<String, LayoutDef> m = new LinkedHashMap<>();
        m.put("1-1-1", new LayoutDef("three full-width rows of about equal height.",
                List.of("top row, full width", "middle row, full width", "bottom row, full width")));
        m.put("1-2", new LayoutDef("top row one full-width panel (about 40% of the page height); bottom row split into two side-by-side panels (about 60%).",
                List.of("top, full width", "bottom left", "bottom right")));
        m.put("2-1", new LayoutDef("top row split into two side-by-side panels (about 45% of the page height); bottom row one full-width panel (about 55%).",
                List.of("top left", "top right", "bottom, full width")));
        m.put("2x2", new LayoutDef("a 2x2 grid: two rows, each split into two side-by-side panels of equal size.",
                List.of("top left", "top right", "bottom left", "bottom right")));
        m.put("1-2-big", new LayoutDef("row 1 one full-width panel (about 20% of the page height); row 2 split into two side-by-side panels (about 28%); row 3 one BIG full-width panel (about 52% of the page height) — the dramatic moment.",
                List.of("row 1, full width", "row 2 left", "row 2 right", "row 3, BIG full-width panel")));
        m.put("big-2", new LayoutDef("top: one BIG full-width panel (about 55% of the page height); bottom row split into two side-by-side panels (about 45%).",
                List.of("top, BIG full-width panel", "bottom left", "bottom right")));
        m.put("2-big", new LayoutDef("top row split into two side-by-side panels (about 40% of the page height); bottom: one BIG full-width panel (about 60%) — the dramatic moment.",
                List.of("top left", "top right", "bottom, BIG full-width panel")));
        m.put("1-big-1", new LayoutDef("row 1 one full-width panel (about 22%); row 2 one BIG full-width panel (about 50%) — the dramatic moment; row 3 one full-width panel (about 28%).",
                List.of("row 1, full width", "row 2, BIG full-width panel", "row 3, full width")));
        m.put("tall+2", new LayoutDef("left column one TALL panel spanning the full page height (about 50% of the width); right column two panels stacked vertically.",
                List.of("left, tall full-height panel", "right top", "right bottom")));
        m.put("splash", new LayoutDef("ONE single panel filling the whole page (splash page).",
                List.of("the whole page")));
        return m;
    }

    // ==================== PROJECT CRUD & ESTIMATE ====================

    public Map<String, Object> listProjects() {
        List<Map<String, Object>> items = new ArrayList<>();
        if (Files.isDirectory(comicsRoot)) {
            try (var stream = Files.list(comicsRoot)) {
                List<Path> dirs = stream.filter(Files::isDirectory).toList();
                for (Path dir : dirs) {
                    Path comicFile = dir.resolve("comic.json");
                    if (!Files.isRegularFile(comicFile)) continue;
                    try {
                        Map<String, Object> comic = readJsonObject(comicFile);
                        Map<String, Object> man = loadManifest(dir);
                        Map<String, Object> est = computeEstimate(dir, comic, man);
                        String pid = dir.getFileName().toString();
                        Map<String, Object> summary = new LinkedHashMap<>();
                        summary.put("id", pid);
                        summary.put("title", LocalJson.getString(comic, "title", "Truyện mới"));
                        summary.put("visualStyle", LocalJson.getString(comic, "visualStyle", ""));
                        summary.put("language", LocalJson.getString(comic, "language", "Vietnamese"));
                        summary.put("aspectRatio", LocalJson.getString(comic, "aspectRatio", "9:16"));
                        summary.put("anchor", LocalJson.getString(comic, "anchor", "1-01"));
                        summary.put("updatedAt", getLong(comic, "updatedAt", 0L));
                        summary.put("createdAt", getLong(comic, "createdAt", 0L));
                        summary.put("estimate", est);
                        if (haveAsset(dir, man, "cover")) {
                            summary.put("coverUrl", buildMediaUrl(pid, man, "cover"));
                        } else {
                            summary.put("coverUrl", "");
                        }
                        String jobId = activeJobByProject.get(pid);
                        if (jobId != null && jobs.containsKey(jobId)) {
                            summary.put("activeJob", jobs.get(jobId).toMap());
                        }
                        items.add(summary);
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
        items.sort((a, b) -> Long.compare(getLong(b, "updatedAt", 0L), getLong(a, "updatedAt", 0L)));
        return Map.of("ok", true, "projects", items);
    }

    public Map<String, Object> getProject(String projectId) throws IOException {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án truyện: " + projectId);
        }
        Map<String, Object> comic = readJsonObject(comicFile);
        Map<String, Object> man = loadManifest(dir);
        Map<String, Object> proof = Files.isRegularFile(dir.resolve("proof").resolve("checklist.json"))
                ? readJsonObject(dir.resolve("proof").resolve("checklist.json"))
                : Map.of();

        // Chuyen manifest thanh ban co previewUrl de UI hien thi ngay
        Map<String, Object> assets = new LinkedHashMap<>();
        for (var e : man.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> raw)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> entry = new LinkedHashMap<>((Map<String, Object>) raw);
            if (haveAsset(dir, man, e.getKey())) {
                entry.put("url", buildMediaUrl(projectId, man, e.getKey()));
            }
            String prevRel = LocalJson.getString(entry, "prevPath", "");
            if (!prevRel.isEmpty() && Files.isRegularFile(dir.resolve(prevRel))) {
                long ts = getLong(entry, "updatedAt", System.currentTimeMillis());
                entry.put("prevUrl", "/comic-media/" + projectId + "/" + prevRel + "?t=" + ts);
            }
            assets.put(e.getKey(), entry);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("projectId", projectId);
        res.put("comic", comic);
        res.put("assets", assets);
        res.put("estimate", computeEstimate(dir, comic, man));
        res.put("proof", proof);
        res.put("animation", loadAnimationView(projectId, dir));
        String jobId = activeJobByProject.get(projectId);
        if (jobId != null && jobs.containsKey(jobId)) {
            res.put("activeJob", jobs.get(jobId).toMap());
        }
        return res;
    }

    public Map<String, Object> saveProject(String projectId, Map<String, Object> payload) throws IOException {
        synchronized (projectLock) {
            String pid = sanitizeProjectId(projectId);
            if (pid.isEmpty()) {
                pid = "comic_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            }
            Path dir = comicsRoot.resolve(pid);
            Files.createDirectories(dir.resolve("img"));
            Files.createDirectories(dir.resolve("proof"));
            Files.createDirectories(dir.resolve("out"));

            Map<String, Object> existing = Files.isRegularFile(dir.resolve("comic.json"))
                    ? readJsonObject(dir.resolve("comic.json"))
                    : new LinkedHashMap<>();
            Map<String, Object> comic = normalizeComicProject(payload, existing);
            comic.put("id", pid);
            long now = System.currentTimeMillis();
            if (getLong(existing, "createdAt", 0L) > 0) {
                comic.put("createdAt", getLong(existing, "createdAt", now));
            } else {
                comic.putIfAbsent("createdAt", now);
            }
            comic.put("updatedAt", now);
            writeJsonFile(dir.resolve("comic.json"), comic);
            notifyChanged();
            return getProject(pid);
        }
    }

    public Map<String, Object> deleteProject(String projectId) throws IOException {
        Path dir = resolveProjectDir(projectId);
        String jobId = activeJobByProject.remove(projectId);
        if (jobId != null && jobs.containsKey(jobId)) {
            jobs.get(jobId).cancelled.set(true);
        }
        if (Files.isDirectory(dir)) {
            try (var walk = Files.walk(dir)) {
                List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
                for (Path p : paths) Files.deleteIfExists(p);
            }
        }
        notifyChanged();
        return Map.of("ok", true, "id", projectId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> computeEstimate(Path dir, Map<String, Object> comic, Map<String, Object> man) {
        int looksTotal = 0;
        int looksDone = 0;
        if (comic.get("characters") instanceof Map<?, ?> chars) {
            for (var ce : chars.entrySet()) {
                String ck = String.valueOf(ce.getKey());
                if (ce.getValue() instanceof Map<?, ?> cm && cm.get("looks") instanceof Map<?, ?> lks) {
                    for (Object lk : lks.keySet()) {
                        looksTotal++;
                        if (haveAsset(dir, man, ck + "@" + lk)) looksDone++;
                    }
                }
            }
        }
        int locTotal = comic.get("locations") instanceof Map<?, ?> lm ? lm.size() : 0;
        int locDone = 0;
        if (comic.get("locations") instanceof Map<?, ?> lm) {
            for (Object k : lm.keySet()) {
                if (haveAsset(dir, man, String.valueOf(k))) locDone++;
            }
        }
        int propTotal = comic.get("props") instanceof Map<?, ?> pm ? pm.size() : 0;
        int propDone = 0;
        if (comic.get("props") instanceof Map<?, ?> pm) {
            for (Object k : pm.keySet()) {
                if (haveAsset(dir, man, String.valueOf(k))) propDone++;
            }
        }
        int pagesTotal = 0;
        int pagesDone = 0;
        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (o instanceof Map<?, ?> pm) {
                    pagesTotal++;
                    if (haveAsset(dir, man, LocalJson.getString((Map<String, Object>) pm, "id", ""))) {
                        pagesDone++;
                    }
                }
            }
        }
        int sheetsTotal = looksTotal + locTotal + propTotal;
        int sheetsDone = looksDone + locDone + propDone;
        int sheetsLeft = Math.max(0, sheetsTotal - sheetsDone);
        int pagesLeft = Math.max(0, pagesTotal - pagesDone);
        int nowRemaining = sheetsLeft + pagesLeft;
        int budgetWithRedo = sheetsLeft + (int) Math.round(pagesLeft * 1.3);

        Map<String, Object> est = new LinkedHashMap<>();
        est.put("looksTotal", looksTotal);
        est.put("looksDone", looksDone);
        est.put("locationsTotal", locTotal);
        est.put("locationsDone", locDone);
        est.put("propsTotal", propTotal);
        est.put("propsDone", propDone);
        est.put("sheetsTotal", sheetsTotal);
        est.put("sheetsDone", sheetsDone);
        est.put("sheetsLeft", sheetsLeft);
        est.put("pagesTotal", pagesTotal);
        est.put("pagesDone", pagesDone);
        est.put("pagesLeft", pagesLeft);
        est.put("remainingImages", nowRemaining);
        est.put("budgetEstimate", budgetWithRedo);
        return est;
    }

    // ==================== STEP 1: LLM COMIC SCRIPT ENGINE (comic-skill) ====================

    public Map<String, Object> parseStoryUpload(Map<String, Object> body) throws IOException {
        if (body == null) body = Map.of();
        String fileName = LocalJson.getString(body, "fileName", "").trim();
        String fileBase64 = LocalJson.getString(body, "fileBase64", "").trim();
        String rawText = LocalJson.getString(body, "text", "");
        String fallbackTitle = LocalJson.getString(body, "title", "").trim();
        if (fallbackTitle.isEmpty() && !fileName.isEmpty()) {
            int dot = fileName.lastIndexOf('.');
            fallbackTitle = dot > 0 ? fileName.substring(0, dot) : fileName;
        }
        String extracted;
        if (!fileBase64.isEmpty()) {
            String b64 = fileBase64;
            int comma = b64.indexOf(',');
            if (b64.startsWith("data:") && comma > 0) {
                b64 = b64.substring(comma + 1);
            }
            byte[] bytes = Base64.getDecoder().decode(b64.replaceAll("\\s+", ""));
            extracted = ComicStoryParser.extractTextFromFile(fileName, bytes);
        } else {
            extracted = ComicStoryParser.normalizeText(rawText);
        }
        return ComicStoryParser.analyzeStoryText(extracted, fallbackTitle).toMap();
    }

    static String normalizeFidelityMode(String rawFidelity, String storyText) {
        String f = rawFidelity != null ? rawFidelity.trim().toLowerCase(Locale.ROOT) : "";
        if ("faithful".equals(f) || "strict".equals(f) || "adapt".equals(f)) return "faithful";
        if ("idea".equals(f) || "creative".equals(f)) return "idea";
        return ComicStoryParser.recommendedFidelity(storyText);
    }

    static int resolveRequestedPagesPerPart(Object rawPagesVal, String sourceText) {
        if (rawPagesVal != null) {
            String s = String.valueOf(rawPagesVal).trim().toLowerCase(Locale.ROOT);
            if ("auto".equals(s) || "0".equals(s) || s.isEmpty()) {
                return ComicStoryParser.estimatePagesForText(sourceText);
            }
            try {
                int parsed = Integer.parseInt(s);
                if (parsed <= 0) return ComicStoryParser.estimatePagesForText(sourceText);
                return Math.max(ComicStoryParser.MIN_PAGES_PER_PART, Math.min(ComicStoryParser.MAX_PAGES_PER_PART, parsed));
            } catch (NumberFormatException ignored) {
            }
        }
        return ComicStoryParser.estimatePagesForText(sourceText);
    }

    static String buildFidelityDirective(String fidelity, String language) {
        if ("faithful".equalsIgnoreCase(fidelity)) {
            return """
                    CHẾ ĐỘ BÁM SÁT 100%% NGUYÊN TÁC (BẮT BUỘC TUYỆT ĐỐI):
                    - Chuyển thể TRỌN VẸN từ câu đầu đến câu cuối đoạn nguyên tác được giao, KHÔNG tóm tắt gộp bỏ cảnh, KHÔNG nhảy cóc tình tiết, KHÔNG tự bịa thêm cốt truyện lệch nguyên tác.
                    - GIỮ NGUYÊN toàn bộ câu thoại, độc thoại nội tâm, thông báo hệ thống, tên nhân vật, địa danh, chiêu thức/cảnh giới và chất hài/cảm xúc của bản gốc bằng tiếng %s chuẩn dấu.
                    - Nếu câu thoại/độc thoại gốc dài (> 12 từ), KHÔNG được cắt xén làm mất ý — hãy TÁCH MƯỢT thành 2 bóng thoại liên tiếp trong cùng khung hoặc tách sang 2 khung (panel) liền kề để giữ đủ 100%% chữ gốc mà mỗi bóng vẫn gọn dễ đọc trên điện thoại!
                    """.formatted(language);
        }
        return """
                CHẾ ĐỘ SÁNG TẠO TỪ Ý TƯỞNG:
                - Phát triển cốt truyện mạch lạc, giàu hình ảnh và kịch tính từ ý tưởng nguồn; mỗi bóng thoại ≤ 12 từ đọc to rõ trên điện thoại, tối đa 3 bóng thoại/panel.
                """;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> startScriptJob(Map<String, Object> req) throws Exception {
        if (req == null) req = Map.of();
        String mode = LocalJson.getString(req, "mode", "idea").trim();
        String existingProjectId = sanitizeProjectId(LocalJson.getString(req, "projectId", ""));
        String title = LocalJson.getString(req, "title", "Truyện tranh mới").trim();
        String storyInput = ComicStoryParser.normalizeText(LocalJson.getString(req, "storyInput", ""));
        String visualStyle = LocalJson.getString(req, "visualStyle",
                "Modern Vietnamese manhwa/webtoon color art, clean linework, expressive faces, soft cel shading, NOT photorealistic").trim();
        String language = LocalJson.getString(req, "language", "Vietnamese").trim();
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        String preferredAcc = LocalJson.getString(req, "account_id", "").trim();
        String preferredProxy = LocalJson.getString(req, "proxy_id", "").trim();
        String chapterMode = LocalJson.getString(req, "chapterMode", "per_part").trim().toLowerCase(Locale.ROOT);
        Object rawPagesPerPart = req.get("pagesPerPart");

        Map<String, Object> baseComic = null;
        if ("continue_part".equals(mode) && !existingProjectId.isEmpty()
                && Files.isRegularFile(comicsRoot.resolve(existingProjectId).resolve("comic.json"))) {
            baseComic = readJsonObject(comicsRoot.resolve(existingProjectId).resolve("comic.json"));
            if (title.isBlank() || "Truyện tranh mới".equals(title)) {
                title = LocalJson.getString(baseComic, "title", title);
            }
            if (visualStyle.isBlank()) visualStyle = LocalJson.getString(baseComic, "visualStyle", "");
        }

        // Thu thap cac phan can sinh (tu danh sach chuong user chon HOAC tu storyInput + partCount)
        List<Map<String, Object>> plannedParts = new ArrayList<>();
        int startPartNum = ("continue_part".equals(mode) && baseComic != null)
                ? detectNextPartNumber(baseComic)
                : 1;

        List<Map<String, Object>> selectedChapters = new ArrayList<>();
        if (req.get("selectedChapters") instanceof List<?> rawChs) {
            for (Object o : rawChs) {
                if (!(o instanceof Map<?, ?> cmRaw)) continue;
                Map<String, Object> cm = (Map<String, Object>) cmRaw;
                String chContent = ComicStoryParser.normalizeText(LocalJson.getString(cm, "content", ""));
                if (chContent.isEmpty()) continue;
                String chTitle = LocalJson.getString(cm, "title", "").trim();
                selectedChapters.add(Map.of("title", chTitle, "content", chContent));
            }
        }

        String combinedStoryForBible = storyInput;
        if (!selectedChapters.isEmpty()) {
            StringBuilder fullSb = new StringBuilder();
            for (Map<String, Object> ch : selectedChapters) {
                if (fullSb.length() > 0) fullSb.append("\n\n");
                String ct = LocalJson.getString(ch, "title", "");
                if (!ct.isEmpty()) fullSb.append(ct).append("\n");
                fullSb.append(LocalJson.getString(ch, "content", ""));
            }
            combinedStoryForBible = fullSb.toString();
            if ("merge_one".equals(chapterMode)) {
                int targetPages = resolveRequestedPagesPerPart(rawPagesPerPart, combinedStoryForBible);
                String pTitle = LocalJson.getString(req, "partTitle", "").trim();
                if (pTitle.isEmpty()) pTitle = LocalJson.getString(selectedChapters.get(0), "title", "Phần " + startPartNum);
                plannedParts.add(Map.of(
                        "part", startPartNum,
                        "partTitle", pTitle,
                        "sourceText", combinedStoryForBible,
                        "targetPages", targetPages
                ));
            } else {
                for (int i = 0; i < selectedChapters.size(); i++) {
                    Map<String, Object> ch = selectedChapters.get(i);
                    int pNum = startPartNum + i;
                    String chText = LocalJson.getString(ch, "content", "");
                    String chTitle = LocalJson.getString(ch, "title", "Phần " + pNum);
                    if (chTitle.isBlank()) chTitle = "Phần " + pNum;
                    int targetPages = resolveRequestedPagesPerPart(rawPagesPerPart, chText);
                    plannedParts.add(Map.of(
                            "part", pNum,
                            "partTitle", chTitle,
                            "sourceText", chText,
                            "targetPages", targetPages
                    ));
                }
            }
        } else {
            if (storyInput.isEmpty()) {
                throw new IllegalArgumentException("Vui lòng nhập ý tưởng, dán chương truyện hoặc tải file .txt/.md/.docx trước.");
            }
            int partCount = "continue_part".equals(mode)
                    ? 1
                    : Math.max(1, Math.min(getInt(req, "partCount", 1), 6));
            String reqPartTitle = LocalJson.getString(req, "partTitle", "").trim();
            if (partCount == 1) {
                int targetPages = resolveRequestedPagesPerPart(rawPagesPerPart, storyInput);
                plannedParts.add(Map.of(
                        "part", startPartNum,
                        "partTitle", reqPartTitle.isEmpty() ? ("Phần " + startPartNum) : reqPartTitle,
                        "sourceText", storyInput,
                        "targetPages", targetPages
                ));
            } else {
                int totalPagesAll = isAutoPagesSpec(rawPagesPerPart)
                        ? Math.max(partCount * 4, Math.min(partCount * ComicStoryParser.MAX_PAGES_PER_PART, ComicStoryParser.estimatePagesForText(storyInput)))
                        : partCount * resolveRequestedPagesPerPart(rawPagesPerPart, storyInput);
                int perPartBase = Math.max(ComicStoryParser.MIN_PAGES_PER_PART, Math.min(ComicStoryParser.MAX_PAGES_PER_PART, totalPagesAll / partCount));
                List<ComicStoryParser.TextChunk> partSlices = ComicStoryParser.sliceTextIntoChunks(storyInput, partCount * perPartBase, perPartBase);
                for (int i = 0; i < partSlices.size(); i++) {
                    int pNum = startPartNum + i;
                    String slice = partSlices.get(i).sourceSlice();
                    int pPages = isAutoPagesSpec(rawPagesPerPart)
                            ? ComicStoryParser.estimatePagesForText(slice)
                            : perPartBase;
                    plannedParts.add(Map.of(
                            "part", pNum,
                            "partTitle", "Phần " + pNum,
                            "sourceText", slice,
                            "targetPages", pPages
                    ));
                }
            }
        }

        String fidelity = normalizeFidelityMode(LocalJson.getString(req, "fidelity", ""), combinedStoryForBible);

        // Chia moi Phan thanh cac lo <= 6 trang can doi
        List<Map<String, Object>> planChunks = new ArrayList<>();
        int totalPlannedPages = 0;
        for (Map<String, Object> pp : plannedParts) {
            int pNum = getInt(pp, "part", 1);
            String pTitle = LocalJson.getString(pp, "partTitle", "Phần " + pNum);
            String pSource = LocalJson.getString(pp, "sourceText", "");
            int pTargetPages = Math.max(ComicStoryParser.MIN_PAGES_PER_PART, Math.min(ComicStoryParser.MAX_PAGES_PER_PART, getInt(pp, "targetPages", 8)));
            totalPlannedPages += pTargetPages;
            List<ComicStoryParser.TextChunk> sliced = ComicStoryParser.sliceTextIntoChunks(
                    pSource, pTargetPages, ComicStoryParser.DEFAULT_MAX_PAGES_PER_CHUNK);
            for (int c = 0; c < sliced.size(); c++) {
                ComicStoryParser.TextChunk tc = sliced.get(c);
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("chunkId", "p" + pNum + "_c" + (c + 1));
                cm.put("part", pNum);
                cm.put("partTitle", pTitle);
                cm.put("partTotalPages", pTargetPages);
                cm.put("chunkIndexInPart", c + 1);
                cm.put("chunksInPart", sliced.size());
                cm.put("startPage", tc.startPage());
                cm.put("endPage", tc.endPage());
                cm.put("pageCount", tc.pageCount());
                cm.put("sourceSlice", tc.sourceSlice());
                cm.put("status", "pending");
                cm.put("error", "");
                cm.put("accountUsed", "");
                planChunks.add(cm);
            }
        }

        List<String> selectedTags = new ArrayList<>();
        if (req.get("selectedVaultTags") instanceof List<?> list) {
            for (Object o : list) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) selectedTags.add(s);
            }
        }
        List<Object> styleSituations = new ArrayList<>();
        if (req.get("styleSituations") instanceof List<?> sits) {
            styleSituations.addAll(sits);
        }

        // Neu chi co 1 Phan, < 10 trang va user goi generateScript dong bo thi van dung duoc,
        // nhung startScriptJob luon chay nen Async de co thanh tien do, failover TK va checkpoint!
        String targetPid = ("continue_part".equals(mode) && !existingProjectId.isEmpty())
                ? existingProjectId
                : (slugKey(title, "comic") + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 6));

        boolean defaultPause = !"continue_part".equals(mode);
        boolean pauseAfterBible = req.containsKey("pauseAfterBible")
                ? Boolean.parseBoolean(String.valueOf(req.get("pauseAfterBible")))
                : defaultPause;

        Map<String, Object> scriptPlan = new LinkedHashMap<>();
        scriptPlan.put("status", "running");
        scriptPlan.put("mode", mode);
        scriptPlan.put("fidelity", fidelity);
        scriptPlan.put("bibleDone", false);
        scriptPlan.put("pauseAfterBible", pauseAfterBible);
        scriptPlan.put("bibleApproved", !pauseAfterBible);
        scriptPlan.put("bibleEngineUsed", "");
        scriptPlan.put("totalPages", totalPlannedPages);
        scriptPlan.put("totalChunks", planChunks.size());
        scriptPlan.put("doneChunks", 0);
        scriptPlan.put("failedChunks", 0);
        scriptPlan.put("language", language);
        scriptPlan.put("aspectRatio", aspectRatio);
        scriptPlan.put("visualStyle", visualStyle);
        scriptPlan.put("title", title);
        scriptPlan.put("storyInput", combinedStoryForBible);
        scriptPlan.put("basePartNum", startPartNum);
        scriptPlan.put("selectedVaultTags", selectedTags);
        scriptPlan.put("styleSituations", styleSituations);
        scriptPlan.put("chunks", planChunks);
        scriptPlan.put("updatedAt", System.currentTimeMillis());

        // Tao hoac cap nhat scaffold comic.json ngay lap tuc
        Map<String, Object> scaffold = (baseComic != null) ? new LinkedHashMap<>(baseComic) : new LinkedHashMap<>();
        if (baseComic == null) {
            scaffold.put("title", title);
            scaffold.put("language", language);
            scaffold.put("aspectRatio", aspectRatio);
            scaffold.put("visualStyle", visualStyle);
            scaffold.put("storyInput", combinedStoryForBible);
            scaffold.put("anchor", "1-01");
            scaffold.put("beats", new ArrayList<>());
            scaffold.put("characters", new LinkedHashMap<>());
            scaffold.put("locations", new LinkedHashMap<>());
            scaffold.put("props", new LinkedHashMap<>());
            scaffold.put("parts", new LinkedHashMap<>());
            scaffold.put("pages", new ArrayList<>());
        }
        scaffold.put("fidelity", fidelity);
        scaffold.put("scriptPlan", scriptPlan);
        saveProject(targetPid, scaffold);

        return launchScriptJobForProject(targetPid, "script", preferredAcc, preferredProxy);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> resumeScriptJob(String projectId, Map<String, Object> req) throws Exception {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        Map<String, Object> comic = readJsonObject(comicFile);
        if (!(comic.get("scriptPlan") instanceof Map<?, ?> spRaw)) {
            throw new IllegalStateException("Dự án này không có kế hoạch sinh kịch bản chia lô (scriptPlan) để viết tiếp.");
        }
        Map<String, Object> sp = new LinkedHashMap<>((Map<String, Object>) spRaw);
        boolean bibleDone = Boolean.TRUE.equals(sp.get("bibleDone"));
        List<Map<String, Object>> chunks = new ArrayList<>();
        int pendingOrFailed = 0;
        if (sp.get("chunks") instanceof List<?> rawChunks) {
            for (Object o : rawChunks) {
                if (o instanceof Map<?, ?> cm) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) cm);
                    if (!"done".equals(LocalJson.getString(copy, "status", ""))) {
                        pendingOrFailed++;
                    }
                    chunks.add(copy);
                }
            }
        }
        sp.put("bibleApproved", true);
        if (bibleDone && pendingOrFailed == 0) {
            sp.put("status", "completed");
            persistScriptPlanCheckpoint(dir, comic, sp, chunks);
            return Map.of("ok", true, "alreadyComplete", true, "projectId", projectId, "project", getProject(projectId));
        }
        sp.put("status", "running");
        persistScriptPlanCheckpoint(dir, comic, sp, chunks);
        String accId = req != null ? LocalJson.getString(req, "account_id", "").trim() : "";
        String prxId = req != null ? LocalJson.getString(req, "proxy_id", "").trim() : "";
        return launchScriptJobForProject(projectId, "script_resume", accId, prxId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> updateStoryBible(String projectId, Map<String, Object> body) throws IOException {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        if (body == null) body = Map.of();
        Map<String, Object> comic;
        synchronized (projectLock) {
            comic = readJsonObject(comicFile);
        }
        if (body.get("title") instanceof String t && !t.isBlank()) {
            comic.put("title", t.trim());
        }
        if (body.get("visualStyle") instanceof String vs && !vs.isBlank()) {
            comic.put("visualStyle", vs.trim());
        }
        if (body.get("characters") instanceof Map<?, ?> rawChars) {
            Map<String, Object> prevChars = comic.get("characters") instanceof Map<?, ?> pm
                    ? (Map<String, Object>) pm : Map.of();
            Map<String, Object> nextChars = new LinkedHashMap<>();
            for (var e : rawChars.entrySet()) {
                String k = slugKey(String.valueOf(e.getKey()), "char");
                if (!(e.getValue() instanceof Map<?, ?> cmRaw)) continue;
                Map<String, Object> cm = new LinkedHashMap<>((Map<String, Object>) cmRaw);
                if (prevChars.get(k) instanceof Map<?, ?> oldC) {
                    if (!cm.containsKey("vaultTag") && oldC.get("vaultTag") != null) cm.put("vaultTag", oldC.get("vaultTag"));
                    if (!cm.containsKey("part") && oldC.get("part") != null) cm.put("part", oldC.get("part"));
                    if (!cm.containsKey("category") && oldC.get("category") != null) cm.put("category", oldC.get("category"));
                }
                Map<String, Object> looks = new LinkedHashMap<>();
                if (cm.get("looks") instanceof Map<?, ?> lkMap) {
                    for (var le : lkMap.entrySet()) {
                        String lk = slugKey(String.valueOf(le.getKey()), "default");
                        String desc = le.getValue() != null ? String.valueOf(le.getValue()).trim() : "";
                        if (!lk.isEmpty()) looks.put(lk, desc);
                    }
                }
                if (looks.isEmpty()) looks.put("default", "OUTFIT: signature outfit");
                cm.put("looks", looks);
                if (LocalJson.getString(cm, "name", "").isBlank()) cm.put("name", k);
                nextChars.put(k, cm);
            }
            comic.put("characters", nextChars);
        }
        if (body.get("locations") instanceof Map<?, ?> rawLocs) {
            Map<String, Object> prevLocs = comic.get("locations") instanceof Map<?, ?> pm
                    ? (Map<String, Object>) pm : Map.of();
            Map<String, Object> nextLocs = new LinkedHashMap<>();
            for (var e : rawLocs.entrySet()) {
                String k = slugKey(String.valueOf(e.getKey()), "loc");
                if (!(e.getValue() instanceof Map<?, ?> lmRaw)) continue;
                Map<String, Object> lm = new LinkedHashMap<>((Map<String, Object>) lmRaw);
                if (prevLocs.get(k) instanceof Map<?, ?> oldL) {
                    if (!lm.containsKey("part") && oldL.get("part") != null) lm.put("part", oldL.get("part"));
                    if (!lm.containsKey("category") && oldL.get("category") != null) lm.put("category", oldL.get("category"));
                }
                if (LocalJson.getString(lm, "name", "").isBlank()) lm.put("name", k);
                nextLocs.put(k, lm);
            }
            comic.put("locations", nextLocs);
        }
        if (body.get("props") instanceof Map<?, ?> rawProps) {
            Map<String, Object> prevProps = comic.get("props") instanceof Map<?, ?> pm
                    ? (Map<String, Object>) pm : Map.of();
            Map<String, Object> nextProps = new LinkedHashMap<>();
            for (var e : rawProps.entrySet()) {
                String k = slugKey(String.valueOf(e.getKey()), "prop");
                if (!(e.getValue() instanceof Map<?, ?> pmRaw)) continue;
                Map<String, Object> pm = new LinkedHashMap<>((Map<String, Object>) pmRaw);
                if (prevProps.get(k) instanceof Map<?, ?> oldP) {
                    if (!pm.containsKey("part") && oldP.get("part") != null) pm.put("part", oldP.get("part"));
                    if (!pm.containsKey("category") && oldP.get("category") != null) pm.put("category", oldP.get("category"));
                }
                if (LocalJson.getString(pm, "name", "").isBlank()) pm.put("name", k);
                nextProps.put(k, pm);
            }
            comic.put("props", nextProps);
        }
        saveProject(projectId, comic);
        notifyChanged();
        return Map.of("ok", true, "projectId", projectId, "project", getProject(projectId));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> redoScriptChunk(String projectId, Map<String, Object> req) throws Exception {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        if (req == null) req = Map.of();
        String chunkId = LocalJson.getString(req, "chunkId", "").trim();
        String note = LocalJson.getString(req, "note", "").trim();
        if (chunkId.isEmpty()) {
            throw new IllegalArgumentException("Thiếu mã lô (chunkId) cần viết lại.");
        }
        Map<String, Object> comic;
        synchronized (projectLock) {
            comic = readJsonObject(comicFile);
        }
        if (!(comic.get("scriptPlan") instanceof Map<?, ?> spRaw)) {
            throw new IllegalStateException("Dự án này không có scriptPlan chia lô để chạy lại.");
        }
        Map<String, Object> plan = new LinkedHashMap<>((Map<String, Object>) spRaw);
        List<Map<String, Object>> chunks = new ArrayList<>();
        boolean matched = false;
        if (plan.get("chunks") instanceof List<?> rawChunks) {
            for (Object o : rawChunks) {
                if (!(o instanceof Map<?, ?> cmRaw)) continue;
                Map<String, Object> cm = new LinkedHashMap<>((Map<String, Object>) cmRaw);
                if (chunkId.equals(LocalJson.getString(cm, "chunkId", ""))) {
                    cm.put("status", "pending");
                    cm.put("error", "");
                    cm.put("redoNote", note);
                    matched = true;
                }
                chunks.add(cm);
            }
        }
        if (!matched) {
            throw new IllegalArgumentException("Không tìm thấy lô kịch bản: " + chunkId);
        }
        plan.put("bibleApproved", true);
        plan.put("status", "running");
        persistScriptPlanCheckpoint(dir, comic, plan, chunks);
        String accId = LocalJson.getString(req, "account_id", "").trim();
        String prxId = LocalJson.getString(req, "proxy_id", "").trim();
        return launchScriptJobForProject(projectId, "script_redo_chunk", accId, prxId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> rewriteScriptPage(String projectId, Map<String, Object> req) throws Exception {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        if (req == null) req = Map.of();
        String pageId = LocalJson.getString(req, "pageId", "").trim();
        String instruction = LocalJson.getString(req, "instruction", "").trim();
        if (pageId.isEmpty()) {
            throw new IllegalArgumentException("Thiếu pageId cần AI sửa.");
        }
        if (instruction.isEmpty()) {
            instruction = "Cải thiện bố cục khung, giữ sát lời thoại nguyên tác, chia bóng thoại ngắn dễ đọc và khớp Story Bible.";
        }
        String accId = LocalJson.getString(req, "account_id", "").trim();
        String prxId = LocalJson.getString(req, "proxy_id", "").trim();

        Map<String, Object> comic;
        synchronized (projectLock) {
            comic = readJsonObject(comicFile);
        }
        List<Map<String, Object>> pages = new ArrayList<>();
        int targetIdx = -1;
        if (comic.get("pages") instanceof List<?> rawPages) {
            for (int i = 0; i < rawPages.size(); i++) {
                Object o = rawPages.get(i);
                if (o instanceof Map<?, ?> pm) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) pm);
                    if (pageId.equals(LocalJson.getString(copy, "id", ""))) targetIdx = pages.size();
                    pages.add(copy);
                }
            }
        }
        if (targetIdx < 0) {
            throw new IllegalArgumentException("Không tìm thấy trang: " + pageId);
        }

        Map<String, Object> oldPage = new LinkedHashMap<>(pages.get(targetIdx));
        boolean isCover = "cover".equals(pageId);
        int partNum = isCover ? 1 : getInt(oldPage, "part", 1);
        int pageNum = parsePageNumberFromId(pageId);
        String language = LocalJson.getString(comic, "language", "Vietnamese");
        String aspectRatio = LocalJson.getString(comic, "aspectRatio", "9:16");
        String visualStyle = LocalJson.getString(comic, "visualStyle", "");
        String fidelity = normalizeFidelityMode(LocalJson.getString(comic, "fidelity", ""), LocalJson.getString(comic, "storyInput", ""));

        // Tim doan nguyen tac cua lo tuong ung neu co scriptPlan
        String matchingSourceSlice = "";
        if (comic.get("scriptPlan") instanceof Map<?, ?> sp && sp.get("chunks") instanceof List<?> rawChunks) {
            for (Object o : rawChunks) {
                if (!(o instanceof Map<?, ?> cmRaw)) continue;
                Map<String, Object> cm = (Map<String, Object>) cmRaw;
                if (getInt(cm, "part", 1) == partNum) {
                    int sPg = getInt(cm, "startPage", 1);
                    int ePg = getInt(cm, "endPage", 99);
                    if (isCover || (pageNum >= sPg && pageNum <= ePg)) {
                        matchingSourceSlice = LocalJson.getString(cm, "sourceSlice", "");
                        break;
                    }
                }
            }
        }
        if (matchingSourceSlice.isEmpty()) {
            matchingSourceSlice = buildCompactBibleExcerpt(LocalJson.getString(comic, "storyInput", ""), 4000);
        }

        String sysPrompt;
        if (isCover) {
            sysPrompt = """
                    Bạn là Đạo diễn Kịch bản Truyện Tranh chuyên nghiệp chuẩn comic-skill.
                    Nhiệm vụ: VIẾT LẠI duy nhất Trang Bìa ("cover") theo yêu cầu chỉnh sửa, giữ đúng Story Bible khóa cứng.
                    Trả về DUY NHẤT JSON hợp lệ (không giải thích, không markdown):
                    {
                      "id": "cover",
                      "refs": ["char_key@look", "loc_key"],
                      "p": "A comic BOOK COVER, vertical %s. ... Big bold title lettering: \\"TÊN TRUYỆN\\" ..."
                    }
                    """.formatted(aspectRatio);
        } else {
            sysPrompt = """
                    Bạn là Đạo diễn & Họa sĩ Kịch bản Truyện Tranh chuyên nghiệp chuẩn comic-skill.
                    Nhiệm vụ: VIẾT LẠI duy nhất 1 trang truyện ID "%s" (Phần %d) theo yêu cầu chỉnh sửa.
                    Trả về DUY NHẤT JSON hợp lệ (không giải thích, không markdown):
                    {
                      "id": "%s",
                      "part": %d,
                      "layout": "1-2",
                      "refs": ["char_key@look", "loc_key"],
                      "panels": [
                        "English camera/action/expression description. Speech bubble: \\"Thoại %s chuẩn dấu\\"",
                        "English visual description...",
                        "English visual description..."
                      ]
                    }
                    QUY TẮC BẮT BUỘC:
                    1. Số phần tử trong `panels` PHẢI KHỚP layout: splash=1; 1-1-1/1-2/2-1/big-2/2-big/1-big-1/tall+2=3; 2x2/1-2-big=4.
                    2. Mô tả góc máy/hành động viết bằng TIẾNG ANH; chữ thoại trong dấu ngoặc kép "..." viết bằng %s chuẩn dấu.
                    3. Dùng ĐÚNG key nhân vật/bối cảnh/đạo cụ trong Story Bible (tối đa 5 refs).
                    """.formatted(pageId, partNum, pageId, partNum, language, language);
        }

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("Truyện: \"").append(LocalJson.getString(comic, "title", "")).append("\" · visualStyle: ").append(visualStyle).append("\n\n");
        userPrompt.append(buildFidelityDirective(fidelity, language)).append("\n");
        userPrompt.append("STORY BIBLE KHÓA CỨNG:\n").append(LocalJson.stringify(Map.of(
                "characters", comic.getOrDefault("characters", Map.of()),
                "locations", comic.getOrDefault("locations", Map.of()),
                "props", comic.getOrDefault("props", Map.of())
        ))).append("\n\n");
        if (!isCover && targetIdx > 0 && !"cover".equals(LocalJson.getString(pages.get(targetIdx - 1), "id", ""))) {
            userPrompt.append("TRANG NGAY TRƯỚC (để nối mạch):\n").append(LocalJson.stringify(pages.get(targetIdx - 1))).append("\n\n");
        }
        if (!isCover && targetIdx + 1 < pages.size()) {
            userPrompt.append("TRANG NGAY SAU (để khớp nhịp chuyển sang):\n").append(LocalJson.stringify(pages.get(targetIdx + 1))).append("\n\n");
        }
        userPrompt.append("TRANG HIỆN TẠI CẦN SỬA:\n").append(LocalJson.stringify(oldPage)).append("\n\n");
        if (!matchingSourceSlice.isBlank()) {
            userPrompt.append("ĐOẠN NGUYÊN TÁC THAM CHIẾU:\n").append(matchingSourceSlice).append("\n\n");
        }
        userPrompt.append("YÊU CẦU CHỈNH SỬA TỪ ĐẠO DIỄN (ƯU TIÊN CAO NHẤT):\n").append(instruction).append("\n");

        ChatJsonResult res = callScriptLlmJsonWithDualEngine(
                sysPrompt, userPrompt.toString(), "faithful".equals(fidelity) ? 0.5 : 0.65,
                accId, prxId, null, "AI sửa trang " + pageId);
        Map<String, Object> rewritten = new LinkedHashMap<>(res.json());
        if (rewritten.get("page") instanceof Map<?, ?> nested) {
            rewritten = new LinkedHashMap<>((Map<String, Object>) nested);
        }
        rewritten.put("id", pageId);
        if (!isCover) {
            rewritten.put("part", partNum);
            if (!(rewritten.get("panels") instanceof List<?> ps) || ps.isEmpty()) {
                throw new IllegalStateException("AI không trả về mảng `panels` hợp lệ cho trang " + pageId);
            }
        } else if (LocalJson.getString(rewritten, "p", "").isBlank()) {
            throw new IllegalStateException("AI không trả về mô tả bìa `p` hợp lệ.");
        }
        pages.set(targetIdx, rewritten);
        comic.put("pages", pages);
        saveProject(projectId, comic);
        notifyChanged();

        Map<String, Object> refreshed = getProject(projectId);
        Map<String, Object> savedPage = rewritten;
        if (refreshed.get("comic") instanceof Map<?, ?> rc && rc.get("pages") instanceof List<?> rps) {
            for (Object o : rps) {
                if (o instanceof Map<?, ?> pm && pageId.equals(LocalJson.getString((Map<String, Object>) pm, "id", ""))) {
                    savedPage = (Map<String, Object>) pm;
                    break;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("pageId", pageId);
        out.put("engineUsed", res.accountLabel());
        out.put("previousPage", oldPage);
        out.put("page", savedPage);
        out.put("project", refreshed);
        return out;
    }

    private Map<String, Object> launchScriptJobForProject(
            String projectId, String action, String accId, String prxId) throws IOException {
        String existingId = activeJobByProject.get(projectId);
        if (existingId != null && jobs.containsKey(existingId)) {
            ComicJob cur = jobs.get(existingId);
            if ("queued".equals(cur.status) || "running".equals(cur.status)) {
                return Map.of("ok", true, "alreadyRunning", true, "projectId", projectId, "job", cur.toMap());
            }
        }
        Path dir = resolveProjectDir(projectId);
        ComicJob job = new ComicJob(projectId, action);
        job.proxyId = prxId != null ? prxId : "";
        jobs.put(job.id, job);
        activeJobByProject.put(projectId, job.id);

        jobExecutor.submit(() -> runChunkedScriptJob(job, dir, accId != null ? accId : "", prxId != null ? prxId : ""));
        return Map.of("ok", true, "projectId", projectId, "job", job.toMap());
    }

    private static boolean isAutoPagesSpec(Object raw) {
        if (raw == null) return true;
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return s.isEmpty() || "auto".equals(s) || "0".equals(s);
    }

    @SuppressWarnings("unchecked")
    private void runChunkedScriptJob(ComicJob job, Path dir, String preferredAcc, String preferredProxy) {
        job.status = "running";
        notifyChanged();
        try {
            Map<String, Object> comic;
            synchronized (projectLock) {
                comic = readJsonObject(dir.resolve("comic.json"));
            }
            Map<String, Object> plan = comic.get("scriptPlan") instanceof Map<?, ?> spRaw
                    ? new LinkedHashMap<>((Map<String, Object>) spRaw)
                    : null;
            if (plan == null) {
                throw new IllegalStateException("Không tìm thấy scriptPlan trong comic.json.");
            }
            List<Map<String, Object>> chunks = new ArrayList<>();
            if (plan.get("chunks") instanceof List<?> rawChunks) {
                for (Object o : rawChunks) {
                    if (o instanceof Map<?, ?> cm) chunks.add(new LinkedHashMap<>((Map<String, Object>) cm));
                }
            }
            boolean bibleDone = Boolean.TRUE.equals(plan.get("bibleDone"));
            String mode = LocalJson.getString(plan, "mode", "idea");
            String fidelity = LocalJson.getString(plan, "fidelity", "faithful");
            String language = LocalJson.getString(plan, "language", "Vietnamese");
            String aspectRatio = LocalJson.getString(plan, "aspectRatio", "9:16");
            String visualStyle = LocalJson.getString(plan, "visualStyle", "");
            String title = LocalJson.getString(plan, "title", LocalJson.getString(comic, "title", "Truyện mới"));
            String fullStory = LocalJson.getString(plan, "storyInput", LocalJson.getString(comic, "storyInput", ""));
            int basePartNum = getInt(plan, "basePartNum", 1);

            List<String> selectedTags = new ArrayList<>();
            if (plan.get("selectedVaultTags") instanceof List<?> tl) {
                for (Object o : tl) selectedTags.add(String.valueOf(o));
            }
            List<Map<String, Object>> vaultChars = characterVault != null ? characterVault.findByTags(selectedTags) : List.of();
            Map<String, Map<String, Object>> vaultByCleanKey = new LinkedHashMap<>();
            StringBuilder vaultContext = new StringBuilder();
            for (Map<String, Object> vc : vaultChars) {
                String tag = LocalJson.getString(vc, "tag", "");
                String cleanKey = slugKey(tag, "char");
                vaultByCleanKey.put(cleanKey, vc);
                vaultContext.append("- key=\"").append(cleanKey).append("\" (tag gốc ").append(tag).append("), tên=\"")
                        .append(LocalJson.getString(vc, "name", "")).append("\", mô tả: ")
                        .append(LocalJson.getString(vc, "description", "")).append("\n");
            }
            StringBuilder sitHints = new StringBuilder();
            if (plan.get("styleSituations") instanceof List<?> sits && !sits.isEmpty()) {
                for (Object s : sits) {
                    if (s instanceof Map<?, ?> sm) {
                        String lbl = LocalJson.getString((Map<String, Object>) sm, "label", "");
                        String pmt = LocalJson.getString((Map<String, Object>) sm, "prompt", "");
                        if (!pmt.isEmpty()) sitHints.append("  + ").append(lbl).append(": ").append(pmt).append("\n");
                    } else if (s != null) {
                        sitHints.append("  + ").append(s).append("\n");
                    }
                }
            }

            int remainingChunks = 0;
            for (Map<String, Object> c : chunks) {
                if (!"done".equals(LocalJson.getString(c, "status", ""))) remainingChunks++;
            }
            boolean pauseAfterBible = Boolean.TRUE.equals(plan.get("pauseAfterBible"))
                    && !Boolean.TRUE.equals(plan.get("bibleApproved"));
            job.total = (!bibleDone && pauseAfterBible) ? 1 : ((bibleDone ? 0 : 1) + remainingChunks);
            plan.put("status", "running");
            persistScriptPlanCheckpoint(dir, comic, plan, chunks);
            notifyChanged();

            // ==================== STAGE 1: BIBLE & STORY BLUEPRINT ====================
            if (!bibleDone) {
                if (job.cancelled.get()) {
                    markPlanPartial(dir, comic, plan, chunks, job, "Đã dừng trước bước lập Bible.");
                    return;
                }
                job.currentKey = "Tầng 1: Lập Bible nhân vật, bối cảnh & trang bìa";
                job.log("🧠 " + job.currentKey + "...");
                notifyChanged();

                String bibleSys = """
                        Bạn là Đạo diễn Kịch bản Truyện Tranh chuyên nghiệp chuẩn comic-skill.
                        Nhiệm vụ bước này CHỈ lập Story Bible khóa cứng danh sách nhân vật, trang phục, bối cảnh, đạo cụ, trang bìa và khung dàn ý (KHÔNG viết nội dung các trang truyện 1-01.. ở bước này).
                        Trả về DUY NHẤT một JSON hợp lệ (không giải thích, không markdown):
                        {
                          "title": "Tên truyện ngắn gọn in hoa đẹp cho bìa",
                          "visualStyle": "English one-sentence unified art style description",
                          "characters": {
                            "char_key": {
                              "name": "Tên nhân vật tiếng Việt",
                              "appearance": "English appearance: age, BODY, FACE, HAIR (NO clothing here)",
                              "looks": {
                                "day": "OUTFIT: English detailed outfit description"
                              }
                            }
                          },
                          "locations": {
                            "loc_key": {"name": "Tên địa điểm tiếng Việt", "description": "English architectural/lighting/prop description"}
                          },
                          "props": {
                            "prop_key": {"name": "Tên đạo cụ tiếng Việt", "description": "English prop detail"}
                          },
                          "parts": {
                            "1": {"title": "Tên phần 1", "summary": "Tóm tắt 1-2 câu tiếng Việt"}
                          },
                          "beats": [
                            {"part": 1, "beat": "Tình tiết chính...", "pagesHint": "1-01..1-06"}
                          ],
                          "cover": {
                            "id": "cover",
                            "refs": ["char_key@day", "loc_key"],
                            "p": "A comic BOOK COVER, vertical %s. ... Big bold title lettering: \\"TÊN TRUYỆN\\" ..."
                          }
                        }
                        """.formatted(aspectRatio);

                StringBuilder bibleUser = new StringBuilder();
                bibleUser.append("Lập Story Bible khóa cứng nhân vật/bối cảnh/đạo cụ cho truyện sau:\n")
                        .append("- Tiêu đề gợi ý: ").append(title).append("\n")
                        .append("- Ngôn ngữ thoại: ").append(language).append("\n")
                        .append("- Tỉ lệ trang: ").append(aspectRatio).append("\n")
                        .append("- Phong cách vẽ (visualStyle): ").append(visualStyle).append("\n")
                        .append("- Chế độ: ").append("faithful".equals(fidelity) ? "Bám sát 100% nguyên tác" : "Sáng tạo từ ý tưởng").append("\n");
                if ("continue_part".equals(mode)) {
                    bibleUser.append("- Đây là chế độ VIẾT TIẾP TỪ PHẦN ").append(basePartNum)
                            .append(". Hãy GIỮ NGUYÊN toàn bộ key `characters`, `locations`, `props` đã có dưới đây và CHỈ thêm nhân vật/look/bối cảnh mới nếu xuất hiện:\n")
                            .append(LocalJson.stringify(Map.of(
                                    "characters", comic.getOrDefault("characters", Map.of()),
                                    "locations", comic.getOrDefault("locations", Map.of()),
                                    "props", comic.getOrDefault("props", Map.of())
                            ))).append("\n");
                }
                if (vaultContext.length() > 0) {
                    bibleUser.append("- Nhân vật bắt buộc lấy từ Kho Nhân Vật (giữ nguyên key):\n").append(vaultContext);
                }
                if (sitHints.length() > 0) {
                    bibleUser.append("- Từ khóa phong cách theo tình huống:\n").append(sitHints);
                }
                bibleUser.append("- Danh sách các Phần dự kiến:\n");
                Set<Integer> seenParts = new LinkedHashSet<>();
                for (Map<String, Object> cm : chunks) {
                    int pn = getInt(cm, "part", 1);
                    if (seenParts.add(pn)) {
                        bibleUser.append("  + Phần ").append(pn).append(": \"").append(LocalJson.getString(cm, "partTitle", "Phần " + pn))
                                .append("\" (~").append(getInt(cm, "partTotalPages", 8)).append(" trang)\n");
                    }
                }
                bibleUser.append("- Nội dung nguồn để trích xuất ĐẦY ĐỦ nhân vật, ngoại hình, trang phục, bối cảnh, đạo cụ:\n")
                        .append(buildCompactBibleExcerpt(fullStory, 14_000)).append("\n");

                ChatJsonResult bibleRes = callScriptLlmJsonWithDualEngine(
                        bibleSys, bibleUser.toString(), 0.55, preferredAcc, preferredProxy, job, "Bible");
                mergeBibleIntoComic(comic, bibleRes.json(), mode, title, visualStyle, language, aspectRatio, fullStory, chunks);
                linkVaultCharacters(comic, vaultByCleanKey, vaultChars, "continue_part".equals(mode) ? basePartNum : 0);
                plan.put("bibleDone", true);
                plan.put("bibleEngineUsed", bibleRes.accountLabel());
                plan.put("title", LocalJson.getString(comic, "title", title));
                job.markDone("Bible [" + bibleRes.accountLabel() + "]");

                if (pauseAfterBible) {
                    plan.put("status", "awaiting_bible");
                    persistScriptPlanCheckpoint(dir, comic, plan, chunks);
                    job.currentKey = "Chờ duyệt Story Bible";
                    job.status = "completed";
                    job.finishedAt = System.currentTimeMillis();
                    job.log("⏸ Đã lập xong Story Bible [" + bibleRes.accountLabel() + "] — kiểm tra/sửa Nhân vật, Bối cảnh, Đạo cụ rồi bấm 'Xác nhận Bible & Viết tiếp'!");
                    notifyChanged();
                    return;
                }
                persistScriptPlanCheckpoint(dir, comic, plan, chunks);
                notifyChanged();
            }

            // ==================== STAGE 2: 6-PAGE CHUNKS WITH CONTINUITY ====================
            for (int ci = 0; ci < chunks.size(); ci++) {
                Map<String, Object> cm = chunks.get(ci);
                if ("done".equals(LocalJson.getString(cm, "status", ""))) {
                    continue;
                }
                if (job.cancelled.get()) {
                    markPlanPartial(dir, comic, plan, chunks, job, "Đã dừng theo yêu cầu người dùng.");
                    return;
                }
                int pNum = getInt(cm, "part", 1);
                String pTitle = LocalJson.getString(cm, "partTitle", "Phần " + pNum);
                int idxInPart = getInt(cm, "chunkIndexInPart", 1);
                int totalInPart = getInt(cm, "chunksInPart", 1);
                int startPg = getInt(cm, "startPage", 1);
                int endPg = getInt(cm, "endPage", 6);
                int pageCount = getInt(cm, "pageCount", Math.max(1, endPg - startPg + 1));
                String sourceSlice = LocalJson.getString(cm, "sourceSlice", "");
                String startId = String.format("%d-%02d", pNum, startPg);
                String endId = String.format("%d-%02d", pNum, endPg);
                String chunkLabel = "Phần " + pNum + " · Lô " + idxInPart + "/" + totalInPart + " (" + startId + ".." + endId + ")";

                cm.put("status", "running");
                cm.put("error", "");
                job.currentKey = chunkLabel;
                job.log("✍️ Đang viết " + chunkLabel + " (" + pageCount + " trang)...");
                persistScriptPlanCheckpoint(dir, comic, plan, chunks);
                notifyChanged();

                String chunkSys = """
                        Bạn là Đạo diễn & Họa sĩ Kịch bản Truyện Tranh chuyên nghiệp chuẩn comic-skill.
                        Hãy viết ĐÚNG %d trang truyện từ "%s" đến "%s" (thuộc Phần %d) bám theo đoạn nội dung nguồn được giao.
                        Trả về DUY NHẤT một JSON hợp lệ (không giải thích, không markdown):
                        {
                          "pages": [
                            {
                              "id": "%s",
                              "part": %d,
                              "layout": "1-2",
                              "refs": ["char_key@look", "loc_key"],
                              "panels": [
                                "English camera/action/expression description. Speech bubble: \\"Thoại %s chuẩn dấu\\"",
                                "English visual description...",
                                "English visual description..."
                              ]
                            }
                          ],
                          "beats": [
                            {"part": %d, "beat": "Tóm tắt tình tiết chính của lô trang này", "pagesHint": "%s..%s"}
                          ],
                          "newCharacters": {},
                          "newLocations": {},
                          "newProps": {}
                        }
                        QUY TẮC BẮT BUỘC CỦA COMIC-SKILL:
                        1. Layout hợp lệ (SỐ phần tử trong `panels` PHẢI KHỚP CHÍNH XÁC layout):
                           - "splash": 1 panel (chỉ dùng cho cảnh lật / reveal cực mạnh)
                           - "1-1-1", "1-2", "2-1", "big-2", "2-big", "1-big-1", "tall+2": ĐÚNG 3 panels
                           - "2x2", "1-2-big": ĐÚNG 4 panels
                        2. Phần mô tả góc máy, hành động, biểu cảm, bối cảnh trong `panels` VIẾT BẰNG TIẾNG ANH chi tiết rõ ràng.
                           CHỈ chữ trong dấu ngoặc kép (Speech bubble: "...", Caption box: "...", Sound effect: "...") viết bằng %s chuẩn dấu.
                        3. Mọi nhân vật xuất hiện trong panel PHẢI ghi rõ tag đúng theo Bible khóa cứng (vd `Từ Tiểu Thụ (tu_tieu_thu@night)`) và liệt kê trong mảng `refs` của trang (tối đa 5 refs/trang).
                           Chỉ thêm vào `newCharacters`/`newLocations`/`newProps` nếu có nhân vật/bối cảnh MỚI HOÀN TOÀN chưa có trong Bible.
                        4. Không dùng gore/máu me thô bạo; diễn đạt bằng bóng đổ, biểu cảm và bối cảnh.
                        """.formatted(pageCount, startId, endId, pNum, startId, pNum, language, pNum, startId, endId, language);

                String continuityTail = buildChunkContinuityTail(comic, pNum, startPg);
                StringBuilder chunkUser = new StringBuilder();
                chunkUser.append("Truyện: \"").append(LocalJson.getString(comic, "title", title)).append("\" — Phần ").append(pNum)
                        .append(" (\"").append(pTitle).append("\")\n")
                        .append("Phong cách vẽ: ").append(LocalJson.getString(comic, "visualStyle", visualStyle)).append("\n")
                        .append("Tỉ lệ khung hình: ").append(aspectRatio).append("\n")
                        .append("Các ID trang BẮT BUỘC sinh đủ theo đúng thứ tự: ");
                List<String> reqIds = new ArrayList<>();
                for (int pg = startPg; pg <= endPg; pg++) reqIds.add(String.format("%d-%02d", pNum, pg));
                chunkUser.append(String.join(", ", reqIds)).append(" (tổng ĐÚNG ").append(pageCount).append(" trang).\n\n");
                chunkUser.append(buildFidelityDirective(fidelity, language)).append("\n");
                chunkUser.append("STORY BIBLE KHÓA CỨNG (BẮT BUỘC DÙNG ĐÚNG KEY):\n")
                        .append(LocalJson.stringify(Map.of(
                                "characters", comic.getOrDefault("characters", Map.of()),
                                "locations", comic.getOrDefault("locations", Map.of()),
                                "props", comic.getOrDefault("props", Map.of())
                        ))).append("\n\n");
                if (sitHints.length() > 0) {
                    chunkUser.append("Từ khóa mở rộng theo tình huống (lồng vào panel phù hợp):\n").append(sitHints).append("\n");
                }
                if (!continuityTail.isEmpty()) {
                    chunkUser.append("MẠCH NỐI TIẾP TỪ TRANG NGAY TRƯỚC ĐÓ (KHÔNG viết lại các cảnh này, hãy nối tiếp ngay sau khung cuối):\n")
                            .append(continuityTail).append("\n");
                }
                chunkUser.append("ĐOẠN NGUYÊN TÁC GIAO CHO LÔ ").append(startId).append("..").append(endId).append(":\n")
                        .append(sourceSlice).append("\n");
                String redoNote = LocalJson.getString(cm, "redoNote", "").trim();
                if (!redoNote.isEmpty()) {
                    chunkUser.append("\nYÊU CẦU SỬA LẠI RIÊNG CHO LÔ NÀY TỪ ĐẠO DIỄN (ƯU TIÊN CAO NHẤT):\n")
                            .append(redoNote).append("\n");
                }

                try {
                    ChatJsonResult chunkRes = callScriptLlmJsonWithDualEngine(
                            chunkSys, chunkUser.toString(), "faithful".equals(fidelity) ? 0.55 : 0.7,
                            preferredAcc, preferredProxy, job, chunkLabel);
                    mergeChunkResultIntoComic(comic, chunkRes.json(), pNum, pTitle, startPg, endPg);
                    cm.put("status", "done");
                    cm.put("error", "");
                    cm.put("redoNote", "");
                    cm.put("accountUsed", chunkRes.accountLabel());
                    persistScriptPlanCheckpoint(dir, comic, plan, chunks);
                    job.markDone(chunkLabel + " [" + chunkRes.accountLabel() + "]");
                    notifyChanged();
                } catch (Exception ex) {
                    String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    cm.put("status", "failed");
                    cm.put("error", errMsg);
                    plan.put("status", "partial");
                    persistScriptPlanCheckpoint(dir, comic, plan, chunks);
                    job.markFailed(chunkLabel, errMsg);
                    job.stopReason = "Dừng ở " + chunkLabel + ": " + errMsg + " (đã lưu toàn bộ các lô trước đó — bấm 'Viết tiếp các lô còn thiếu' để chạy tiếp).";
                    job.status = "failed";
                    job.finishedAt = System.currentTimeMillis();
                    notifyChanged();
                    return;
                }
            }

            // Hoan tat tat ca cac lo!
            plan.put("status", "completed");
            persistScriptPlanCheckpoint(dir, comic, plan, chunks);
            job.currentKey = "";
            job.status = "completed";
            job.finishedAt = System.currentTimeMillis();
            job.log("🎉 Hoàn tất toàn bộ kịch bản (" + countStoryPages(comic) + " trang truyện)!");
            notifyChanged();
        } catch (Exception ex) {
            String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            job.lastError = errMsg;
            job.stopReason = errMsg;
            job.status = "failed";
            job.finishedAt = System.currentTimeMillis();
            job.log("✗ Lỗi sinh kịch bản: " + errMsg);
            notifyChanged();
        }
    }

    private void markPlanPartial(
            Path dir, Map<String, Object> comic, Map<String, Object> plan,
            List<Map<String, Object>> chunks, ComicJob job, String reason) throws IOException {
        plan.put("status", "partial");
        persistScriptPlanCheckpoint(dir, comic, plan, chunks);
        job.status = "cancelled";
        job.stopReason = reason;
        job.finishedAt = System.currentTimeMillis();
        job.log("⏹ " + reason);
        notifyChanged();
    }

    private void persistScriptPlanCheckpoint(
            Path dir, Map<String, Object> comic, Map<String, Object> plan, List<Map<String, Object>> chunks) throws IOException {
        int doneCnt = 0;
        int failCnt = 0;
        for (Map<String, Object> c : chunks) {
            String st = LocalJson.getString(c, "status", "pending");
            if ("done".equals(st)) doneCnt++;
            else if ("failed".equals(st)) failCnt++;
        }
        plan.put("chunks", chunks);
        plan.put("totalChunks", chunks.size());
        plan.put("doneChunks", doneCnt);
        plan.put("failedChunks", failCnt);
        plan.put("updatedAt", System.currentTimeMillis());
        comic.put("scriptPlan", plan);
        synchronized (projectLock) {
            Path comicFile = dir.resolve("comic.json");
            Map<String, Object> existing = Files.isRegularFile(comicFile) ? readJsonObject(comicFile) : new LinkedHashMap<>();
            Map<String, Object> norm = normalizeComicProject(comic, existing);
            norm.put("id", dir.getFileName().toString());
            long now = System.currentTimeMillis();
            norm.put("createdAt", getLong(existing, "createdAt", now));
            norm.put("updatedAt", now);
            writeJsonFile(comicFile, norm);
        }
    }

    private static String buildCompactBibleExcerpt(String fullText, int maxChars) {
        if (fullText == null) return "";
        String t = fullText.trim();
        if (t.length() <= maxChars) return t;
        int head = (int) (maxChars * 0.55);
        int mid = (int) (maxChars * 0.25);
        int tail = maxChars - head - mid;
        int midStart = Math.max(head, (t.length() - mid) / 2);
        return t.substring(0, head)
                + "\n\n[... lược bớt phần giữa để tập trung Bible ...]\n\n"
                + t.substring(midStart, Math.min(t.length(), midStart + mid))
                + "\n\n[... phần kết ...]\n\n"
                + t.substring(Math.max(0, t.length() - tail));
    }

    @SuppressWarnings("unchecked")
    private static void mergeBibleIntoComic(
            Map<String, Object> comic,
            Map<String, Object> bible,
            String mode,
            String fallbackTitle,
            String visualStyle,
            String language,
            String aspectRatio,
            String storyInput,
            List<Map<String, Object>> plannedChunks) {
        if (bible == null) return;
        if (!"continue_part".equals(mode)) {
            String bt = LocalJson.getString(bible, "title", "").trim();
            comic.put("title", bt.isEmpty() ? fallbackTitle : bt);
            comic.put("visualStyle", !visualStyle.isBlank() ? visualStyle : LocalJson.getString(bible, "visualStyle", ""));
            comic.put("language", language);
            comic.put("aspectRatio", aspectRatio);
            comic.put("storyInput", storyInput);
        }
        mergeStringObjectMap(comic, "characters", bible.get("characters"));
        mergeStringObjectMap(comic, "locations", bible.get("locations"));
        mergeStringObjectMap(comic, "props", bible.get("props"));

        // Parts metadata
        Map<String, Object> parts = comic.get("parts") instanceof Map<?, ?> pm
                ? new LinkedHashMap<>((Map<String, Object>) pm) : new LinkedHashMap<>();
        if (bible.get("parts") instanceof Map<?, ?> bpm) {
            for (var e : bpm.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> pObj) {
                    parts.put(String.valueOf(e.getKey()), new LinkedHashMap<>((Map<String, Object>) pObj));
                }
            }
        }
        for (Map<String, Object> cm : plannedChunks) {
            String pk = String.valueOf(getInt(cm, "part", 1));
            parts.computeIfAbsent(pk, k -> {
                Map<String, Object> pmNew = new LinkedHashMap<>();
                pmNew.put("title", LocalJson.getString(cm, "partTitle", "Phần " + pk));
                pmNew.put("summary", "");
                pmNew.put("recap", new ArrayList<>());
                pmNew.put("endBg", "");
                return pmNew;
            });
        }
        comic.put("parts", parts);

        if (bible.get("beats") instanceof List<?> bl && !bl.isEmpty()) {
            List<Object> curBeats = comic.get("beats") instanceof List<?> cb ? new ArrayList<>(cb) : new ArrayList<>();
            curBeats.addAll(bl);
            comic.put("beats", curBeats);
        }

        // Cover page (only if not already present)
        List<Map<String, Object>> pages = new ArrayList<>();
        boolean hasCover = false;
        if (comic.get("pages") instanceof List<?> curPages) {
            for (Object o : curPages) {
                if (o instanceof Map<?, ?> pm) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) pm);
                    if ("cover".equals(LocalJson.getString(copy, "id", ""))) hasCover = true;
                    pages.add(copy);
                }
            }
        }
        if (!hasCover && bible.get("cover") instanceof Map<?, ?> covRaw) {
            Map<String, Object> cov = new LinkedHashMap<>((Map<String, Object>) covRaw);
            cov.put("id", "cover");
            pages.add(0, cov);
        }
        comic.put("pages", pages);
    }

    @SuppressWarnings("unchecked")
    private static void mergeStringObjectMap(Map<String, Object> target, String key, Object incomingRaw) {
        if (!(incomingRaw instanceof Map<?, ?> inMap) || inMap.isEmpty()) return;
        Map<String, Object> cur = target.get(key) instanceof Map<?, ?> cm
                ? new LinkedHashMap<>((Map<String, Object>) cm) : new LinkedHashMap<>();
        for (var e : inMap.entrySet()) {
            String k = String.valueOf(e.getKey()).trim();
            if (k.isEmpty() || e.getValue() == null) continue;
            if (!cur.containsKey(k)) {
                cur.put(k, e.getValue());
            } else if ("characters".equals(key) && cur.get(k) instanceof Map<?, ?> oldC && e.getValue() instanceof Map<?, ?> newC) {
                Map<String, Object> mergedC = new LinkedHashMap<>((Map<String, Object>) oldC);
                if (newC.get("looks") instanceof Map<?, ?> nl) {
                    Map<String, Object> mergedLooks = mergedC.get("looks") instanceof Map<?, ?> ol
                            ? new LinkedHashMap<>((Map<String, Object>) ol) : new LinkedHashMap<>();
                    for (var le : nl.entrySet()) {
                        mergedLooks.putIfAbsent(String.valueOf(le.getKey()), le.getValue());
                    }
                    mergedC.put("looks", mergedLooks);
                }
                cur.put(k, mergedC);
            }
        }
        target.put(key, cur);
    }

    @SuppressWarnings("unchecked")
    private static String buildChunkContinuityTail(Map<String, Object> comic, int partNum, int startPage) {
        List<Map<String, Object>> prior = new ArrayList<>();
        if (comic.get("pages") instanceof List<?> rawPages) {
            for (Object o : rawPages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> pg = (Map<String, Object>) pm;
                String pid = LocalJson.getString(pg, "id", "");
                if ("cover".equals(pid)) continue;
                int p = getInt(pg, "part", 1);
                int num = parsePageNumberFromId(pid);
                if (p < partNum || (p == partNum && num > 0 && num < startPage)) {
                    prior.add(pg);
                }
            }
        }
        if (prior.isEmpty()) return "";
        prior.sort(Comparator.comparingInt((Map<String, Object> m) -> getInt(m, "part", 1))
                .thenComparingInt(m -> parsePageNumberFromId(LocalJson.getString(m, "id", ""))));
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, prior.size() - 2);
        for (int i = from; i < prior.size(); i++) {
            Map<String, Object> pg = prior.get(i);
            sb.append("- Trang ").append(LocalJson.getString(pg, "id", "")).append(": ");
            if (pg.get("panels") instanceof List<?> panels && !panels.isEmpty()) {
                int pFrom = Math.max(0, panels.size() - 2);
                List<String> tailPs = new ArrayList<>();
                for (int j = pFrom; j < panels.size(); j++) tailPs.add(String.valueOf(panels.get(j)));
                sb.append(String.join(" | ", tailPs));
            } else {
                sb.append(LocalJson.getString(pg, "p", ""));
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static int parsePageNumberFromId(String id) {
        if (id == null || id.isBlank() || "cover".equals(id)) return 0;
        int dash = id.lastIndexOf('-');
        String tail = dash >= 0 ? id.substring(dash + 1) : id;
        try {
            return Integer.parseInt(tail.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergeChunkResultIntoComic(
            Map<String, Object> comic,
            Map<String, Object> chunkJson,
            int partNum,
            String partTitle,
            int startPage,
            int endPage) {
        if (chunkJson == null) return;
        mergeStringObjectMap(comic, "characters", chunkJson.get("newCharacters"));
        mergeStringObjectMap(comic, "characters", chunkJson.get("characters"));
        mergeStringObjectMap(comic, "locations", chunkJson.get("newLocations"));
        mergeStringObjectMap(comic, "locations", chunkJson.get("locations"));
        mergeStringObjectMap(comic, "props", chunkJson.get("newProps"));
        mergeStringObjectMap(comic, "props", chunkJson.get("props"));

        if (chunkJson.get("beats") instanceof List<?> bl && !bl.isEmpty()) {
            List<Object> curBeats = comic.get("beats") instanceof List<?> cb ? new ArrayList<>(cb) : new ArrayList<>();
            for (Object b : bl) {
                if (b instanceof Map<?, ?> bm) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) bm);
                    copy.putIfAbsent("part", partNum);
                    curBeats.add(copy);
                } else if (b != null) {
                    curBeats.add(b);
                }
            }
            comic.put("beats", curBeats);
        }

        List<Map<String, Object>> incomingPages = new ArrayList<>();
        if (chunkJson.get("pages") instanceof List<?> rawPages) {
            int expectedPg = startPage;
            for (Object o : rawPages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) pm);
                String pid = LocalJson.getString(copy, "id", "").trim();
                if ("cover".equalsIgnoreCase(pid)) continue;
                String enforcedId = String.format("%d-%02d", partNum, expectedPg);
                copy.put("id", enforcedId);
                copy.put("part", partNum);
                incomingPages.add(copy);
                expectedPg++;
                if (expectedPg > endPage) break;
            }
        }
        if (incomingPages.isEmpty()) {
            throw new IllegalStateException("Muse AI không trả về mảng `pages` hợp lệ cho lô trang " + startPage + ".." + endPage + ".");
        }

        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        Map<String, Object> coverPage = null;
        if (comic.get("pages") instanceof List<?> curPages) {
            for (Object o : curPages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) pm);
                String pid = LocalJson.getString(copy, "id", "");
                if ("cover".equals(pid)) coverPage = copy;
                else if (!pid.isEmpty()) byId.put(pid, copy);
            }
        }
        for (Map<String, Object> pg : incomingPages) {
            byId.put(LocalJson.getString(pg, "id", ""), pg);
        }

        List<Map<String, Object>> sortedStoryPages = new ArrayList<>(byId.values());
        sortedStoryPages.sort(Comparator
                .comparingInt((Map<String, Object> m) -> getInt(m, "part", 1))
                .thenComparingInt(m -> parsePageNumberFromId(LocalJson.getString(m, "id", ""))));

        List<Map<String, Object>> finalPages = new ArrayList<>();
        if (coverPage != null) finalPages.add(coverPage);
        finalPages.addAll(sortedStoryPages);
        comic.put("pages", finalPages);

        // Cap nhat recap & endBg cho Part nay
        List<String> partPageIds = new ArrayList<>();
        for (Map<String, Object> pg : sortedStoryPages) {
            if (getInt(pg, "part", 1) == partNum) {
                partPageIds.add(LocalJson.getString(pg, "id", ""));
            }
        }
        Map<String, Object> parts = comic.get("parts") instanceof Map<?, ?> pm
                ? new LinkedHashMap<>((Map<String, Object>) pm) : new LinkedHashMap<>();
        String pk = String.valueOf(partNum);
        Map<String, Object> pMeta = parts.get(pk) instanceof Map<?, ?> exP
                ? new LinkedHashMap<>((Map<String, Object>) exP) : new LinkedHashMap<>();
        if (LocalJson.getString(pMeta, "title", "").isBlank()) pMeta.put("title", partTitle);
        if (!partPageIds.isEmpty()) {
            List<String> recap = new ArrayList<>();
            recap.add(partPageIds.get(0));
            if (partPageIds.size() > 2) recap.add(partPageIds.get(partPageIds.size() / 2));
            if (partPageIds.size() > 1) recap.add(partPageIds.get(partPageIds.size() - 1));
            pMeta.put("recap", recap);
            pMeta.put("endBg", partPageIds.get(partPageIds.size() - 1));
        }
        parts.put(pk, pMeta);
        comic.put("parts", parts);
    }

    private static int countStoryPages(Map<String, Object> comic) {
        int cnt = 0;
        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (o instanceof Map<?, ?> pm && !"cover".equals(LocalJson.getString((Map<String, Object>) pm, "id", ""))) {
                    cnt++;
                }
            }
        }
        return cnt;
    }

    private record ChatJsonResult(Map<String, Object> json, String accountId, String accountLabel) {}

    private ChatJsonResult callScriptLlmJsonWithDualEngine(
            String systemPrompt,
            String userPrompt,
            double temperature,
            String preferredAcc,
            String preferredProxy,
            ComicJob job,
            String stageLabel) throws Exception {
        List<GoogleFlowAccountService.GeminiKey> geminiCandidates = googleAccounts != null
                ? googleAccounts.pickVeoCandidates("")
                : List.of();
        if (!geminiCandidates.isEmpty()) {
            int maxGeminiAttempts = Math.min(3, geminiCandidates.size());
            String lastGeminiErr = "";
            for (int i = 0; i < maxGeminiAttempts; i++) {
                GoogleFlowAccountService.GeminiKey gk = geminiCandidates.get(i);
                String keyLabel = (gk.label != null && !gk.label.isBlank()) ? gk.label : gk.id;
                try {
                    if (job != null) {
                        job.log("⚡ Dual-Engine: gọi Gemini API [" + keyLabel + "] cho " + stageLabel + "...");
                        notifyChanged();
                    }
                    Map<String, Object> parsed = callGeminiGenerateJson(gk.apiKey, systemPrompt, userPrompt, temperature);
                    googleAccounts.updateRuntimeStatus("veo", gk.id, "ready", "");
                    return new ChatJsonResult(parsed, gk.id, "Gemini · " + keyLabel);
                } catch (Exception ex) {
                    lastGeminiErr = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    boolean rateLimited = lastGeminiErr.contains("429") || lastGeminiErr.toLowerCase(Locale.ROOT).contains("quota");
                    googleAccounts.updateRuntimeStatus("veo", gk.id, rateLimited ? "cooldown" : "error", lastGeminiErr);
                    if (job != null) {
                        job.log("⚠️ Gemini [" + keyLabel + "] lỗi (" + lastGeminiErr + ") — thử key kế / fallback Muse Chat...");
                        notifyChanged();
                    }
                    if (job != null && job.cancelled.get()) {
                        throw ex;
                    }
                }
            }
            if (job != null) {
                job.log("↪ Chuyển sang Muse Chat cho " + stageLabel + " (sau lỗi Gemini: " + lastGeminiErr + ")...");
                notifyChanged();
            }
        }
        ChatJsonResult museRes = callMuseChatJsonWithFailover(
                systemPrompt, userPrompt, temperature, preferredAcc, preferredProxy, job, stageLabel);
        String label = museRes.accountLabel().startsWith("Muse") ? museRes.accountLabel() : ("Muse · " + museRes.accountLabel());
        return new ChatJsonResult(museRes.json(), museRes.accountId(), label);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> callGeminiGenerateJson(
            String apiKey,
            String systemPrompt,
            String userPrompt,
            double temperature) throws Exception {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Thiếu Gemini API Key.");
        }
        String[] models = { "gemini-2.5-flash", "gemini-2.0-flash" };
        Exception lastEx = null;
        for (int mi = 0; mi < models.length; mi++) {
            String model = models[mi];
            String url = geminiApiBaseUrl + "/v1beta/models/" + model + ":generateContent?key="
                    + java.net.URLEncoder.encode(apiKey.trim(), StandardCharsets.UTF_8);
            Map<String, Object> payload = new LinkedHashMap<>();
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", systemPrompt))));
            }
            payload.put("contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", userPrompt)))));
            Map<String, Object> genCfg = new LinkedHashMap<>();
            genCfg.put("temperature", temperature);
            genCfg.put("responseMimeType", "application/json");
            genCfg.put("maxOutputTokens", 8192);
            payload.put("generationConfig", genCfg);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(120))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            if (code == 404 && mi + 1 < models.length) {
                lastEx = new IOException("Gemini model " + model + " trả HTTP 404");
                continue;
            }
            if (code < 200 || code >= 300) {
                String snippet = resp.body() != null ? resp.body() : "";
                if (snippet.length() > 260) snippet = snippet.substring(0, 260);
                throw new IOException("Gemini HTTP " + code + ": " + snippet);
            }
            String text = extractGeminiReplyText(resp.body());
            return parseJsonFromAssistant(text);
        }
        throw lastEx != null ? lastEx : new IOException("Gemini API không trả kết quả hợp lệ.");
    }

    @SuppressWarnings("unchecked")
    static String extractGeminiReplyText(String responseBody) {
        Map<String, Object> root = LocalJson.parseObject(responseBody);
        if (root.get("candidates") instanceof List<?> cands && !cands.isEmpty()) {
            Object first = cands.get(0);
            if (first instanceof Map<?, ?> cm && cm.get("content") instanceof Map<?, ?> content
                    && content.get("parts") instanceof List<?> parts) {
                StringBuilder sb = new StringBuilder();
                for (Object p : parts) {
                    if (p instanceof Map<?, ?> pm && pm.get("text") != null) {
                        sb.append(pm.get("text"));
                    }
                }
                if (sb.length() > 0) return sb.toString().trim();
            }
        }
        throw new IllegalStateException("Phản hồi Gemini không chứa nội dung text hợp lệ.");
    }

    @SuppressWarnings("unchecked")
    private List<String> listHealthyAccountIdsForCapability(String capability) {
        List<String> ids = new ArrayList<>();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts"))
                    .timeout(Duration.ofSeconds(4))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> root = LocalJson.parseObject(resp.body());
                if (root.get("accounts") instanceof List<?> list) {
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> acc = (Map<String, Object>) m;
                        if (!Boolean.TRUE.equals(acc.get("enabled"))) continue;
                        String st = LocalJson.getString(acc, "status", "");
                        if ("expired".equals(st) || "resetting".equals(st)) continue;
                        if (acc.get("supported_models") instanceof List<?> sm && !sm.isEmpty()) {
                            boolean okCap = sm.stream().anyMatch(x -> capability.equalsIgnoreCase(String.valueOf(x)));
                            if (!okCap) continue;
                        }
                        String id = LocalJson.getString(acc, "id", "").trim();
                        if (!id.isEmpty()) ids.add(id);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return ids;
    }

    private ChatJsonResult callMuseChatJsonWithFailover(
            String systemPrompt,
            String userPrompt,
            double temperature,
            String preferredAcc,
            String preferredProxy,
            ComicJob job,
            String stageLabel) throws Exception {
        LinkedHashSet<String> candidateSet = new LinkedHashSet<>();
        if (preferredAcc != null && !preferredAcc.isBlank()) {
            candidateSet.add(preferredAcc.trim());
        }
        for (String id : listHealthyAccountIdsForCapability("chat")) {
            candidateSet.add(id);
        }
        if (candidateSet.isEmpty()) {
            candidateSet.add("");
        }
        List<String> candidates = new ArrayList<>(candidateSet);
        int maxAttempts = Math.min(3, Math.max(2, candidates.size()));
        Exception lastEx = null;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            String accId = candidates.get(attempt % candidates.size());
            String accTag = accId.isEmpty() ? "auto" : accId;
            try {
                if (attempt > 0 && job != null) {
                    job.log("↻ Thử lại " + stageLabel + " (lần " + (attempt + 1) + "/" + maxAttempts + ", đổi sang TK " + accTag + ")...");
                    notifyChanged();
                }
                routeCapability("chat", accId, preferredProxy);
                Map<String, Object> chatBody = new LinkedHashMap<>();
                chatBody.put("model", "muse-spark");
                chatBody.put("stream", false);
                chatBody.put("temperature", temperature);
                if (!accId.isEmpty()) chatBody.put("account_id", accId);
                chatBody.put("messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)
                ));
                String rawReply = callMuseChat(chatBody);
                Map<String, Object> parsed = parseJsonFromAssistant(rawReply);
                return new ChatJsonResult(parsed, accId, accTag);
            } catch (Exception ex) {
                lastEx = ex;
                if (job != null && job.cancelled.get()) {
                    throw ex;
                }
                try {
                    Thread.sleep(900L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw lastEx != null ? lastEx : new IllegalStateException("Muse AI không trả về kịch bản hợp lệ cho " + stageLabel);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> generateScript(Map<String, Object> req) throws Exception {
        String title = LocalJson.getString(req, "title", "Truyện tranh mới").trim();
        String storyInput = LocalJson.getString(req, "storyInput", "").trim();
        String mode = LocalJson.getString(req, "mode", "idea").trim();
        String fidelity = normalizeFidelityMode(LocalJson.getString(req, "fidelity", ""), storyInput);
        String visualStyle = LocalJson.getString(req, "visualStyle",
                "Modern Vietnamese manhwa/webtoon color art, clean linework, expressive faces, soft cel shading, NOT photorealistic").trim();
        String language = LocalJson.getString(req, "language", "Vietnamese").trim();
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        int partCount = Math.max(1, Math.min(getInt(req, "partCount", 1), 6));
        int pagesPerPart = resolveRequestedPagesPerPart(req.get("pagesPerPart"), storyInput);
        String existingProjectId = sanitizeProjectId(LocalJson.getString(req, "projectId", ""));
        String preferredAcc = LocalJson.getString(req, "account_id", "").trim();
        String preferredProxy = LocalJson.getString(req, "proxy_id", "").trim();

        if (storyInput.isEmpty() && !"continue_part".equals(mode)) {
            throw new IllegalArgumentException("Vui lòng nhập ý tưởng hoặc nội dung truyện.");
        }

        // Lay nhan vat tu Kho Nhan Vat neu user da chon
        List<String> selectedTags = new ArrayList<>();
        if (req.get("selectedVaultTags") instanceof List<?> list) {
            for (Object o : list) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) selectedTags.add(s);
            }
        }
        List<Map<String, Object>> vaultChars = characterVault != null ? characterVault.findByTags(selectedTags) : List.of();
        Map<String, Map<String, Object>> vaultByCleanKey = new LinkedHashMap<>();
        StringBuilder vaultContext = new StringBuilder();
        for (Map<String, Object> vc : vaultChars) {
            String tag = LocalJson.getString(vc, "tag", "");
            String cleanKey = slugKey(tag, "char");
            vaultByCleanKey.put(cleanKey, vc);
            vaultContext.append("- key=\"").append(cleanKey).append("\" (tag gốc ").append(tag).append("), tên=\"")
                    .append(LocalJson.getString(vc, "name", "")).append("\", mô tả: ")
                    .append(LocalJson.getString(vc, "description", "")).append("\n");
        }

        // Neu la che do viet tiep Phan moi tren du an cu
        Map<String, Object> baseComic = null;
        if (!existingProjectId.isEmpty() && Files.isRegularFile(comicsRoot.resolve(existingProjectId).resolve("comic.json"))) {
            baseComic = readJsonObject(comicsRoot.resolve(existingProjectId).resolve("comic.json"));
        }

        String systemPrompt = """
                Bạn là Đạo diễn & Họa sĩ Kịch bản Truyện Tranh chuyên nghiệp sử dụng chuẩn comic-skill.
                Hãy trả về DUY NHẤT một JSON hợp lệ (không giải thích, không markdown) theo đúng cấu trúc:
                {
                  "title": "Tên truyện ngắn gọn in hoa đẹp cho bìa",
                  "language": "Vietnamese",
                  "aspectRatio": "9:16",
                  "visualStyle": "English one-sentence unified art style description",
                  "anchor": "1-01",
                  "beats": [
                    {"part": 1, "beat": "Tình tiết 1...", "pagesHint": "1-01..1-02"}
                  ],
                  "characters": {
                    "minh": {
                      "name": "Tên tiếng Việt",
                      "appearance": "English appearance: age, BODY, FACE, HAIR (NO clothing here)",
                      "looks": {
                        "day": "OUTFIT: English detailed outfit description",
                        "night": "OUTFIT: English alternate outfit if story requires"
                      }
                    }
                  },
                  "locations": {
                    "cafe": {"name": "Quán cà phê", "description": "English architectural/lighting/prop description"}
                  },
                  "props": {
                    "keychain": {"name": "Móc khóa cũ", "description": "English prop detail"}
                  },
                  "parts": {
                    "1": {"title": "Tên phần 1", "recap": ["1-02", "1-05", "1-07"], "summary": "Tóm tắt 1-2 câu tiếng Việt", "endBg": "1-08"}
                  },
                  "pages": [
                    {"id": "cover", "refs": ["minh@day", "cafe"], "p": "A comic BOOK COVER, vertical 9:16. ... Big bold title lettering: \\"TÊN TRUYỆN\\" ..."},
                    {
                      "id": "1-01",
                      "part": 1,
                      "layout": "1-2",
                      "refs": ["minh@day", "cafe"],
                      "panels": [
                        "Wide establishing shot in cafe. Caption box: \\"Mưa lất phất trên con phố cũ.\\"",
                        "Medium shot Minh (minh@day) looking surprised at doorway.",
                        "Close-up Minh (minh@day) speaking. Speech bubble: \\"Sao cậu lại quay về đây?\\""
                      ]
                    }
                  ]
                }
                """;

        String layoutRule = """
                QUY TẮC BẮT BUỘC CỦA COMIC-SKILL:
                1. Layout hợp lệ (SỐ LƯỢNG phần tử trong `panels` PHẢI KHỚP CHÍNH XÁC layout):
                   - "splash": 1 panel (chỉ dùng cho cảnh lật / reveal cực mạnh)
                   - "1-1-1", "1-2", "2-1", "big-2", "2-big", "1-big-1", "tall+2": ĐÚNG 3 panels
                   - "2x2", "1-2-big": ĐÚNG 4 panels
                2. Ngôn ngữ trong JSON:
                   - `appearance`, `looks.*`, `locations.*.description`, `props.*.description`, và phần mô tả góc máy/hành động trong từng panel VIẾT BẰNG TIẾNG ANH chi tiết rõ ràng.
                   - CHỈ chữ trong dấu ngoặc kép (Speech bubble: "...", Caption box: "...", Sound effect: "...") viết bằng ngôn ngữ đích (%s) chuẩn dấu.
                   - MỖI bóng thoại tối đa ≤ 12 từ, tối đa 3 bóng thoại/panel để đọc to rõ trên điện thoại!
                   - Khi nhân vật xuất hiện trong panel, ghi rõ tag trong ngoặc: ví dụ `Minh (minh@day)` và liệt kê `minh@day`, tên location, tên prop vào mảng `refs` của trang đó (tối đa 5 refs/trang).
                3. Nhịp truyện:
                   - Tạo mảng `beats` rõ từng bước (setup, motive, reaction, reveal, cliffhanger cuối mỗi phần).
                   - Mỗi phần có khoảng %d trang (`p-01`, `p-02`...). Trang đầu luôn có id `"cover"` (dùng key `"p"` thay `"panels"`). `"anchor"` đặt là id trang truyện đầu tiên (ví dụ `"1-01"`).
                   - Không dùng gore/máu me thô bạo; diễn đạt bằng bóng đổ, biểu cảm và bối cảnh.
                """.formatted(language, pagesPerPart);

        StringBuilder userPrompt = new StringBuilder();
        int continuePartNum = 0;
        if ("continue_part".equals(mode) && baseComic != null) {
            int nextPart = detectNextPartNumber(baseComic);
            continuePartNum = nextPart;
            String requestedPartTitle = LocalJson.getString(req, "partTitle", "").trim();
            String prevSummary = buildPreviousPartContext(baseComic, nextPart - 1);

            userPrompt.append("HÃY VIẾT TIẾP PHẦN ").append(nextPart).append(" CHO BỘ TRUYỆN ĐANG CÓ!\n")
                    .append("Tiêu đề truyện: ").append(LocalJson.getString(baseComic, "title", title)).append("\n");
            if (!requestedPartTitle.isEmpty()) {
                userPrompt.append("Tiêu đề mong muốn cho Phần ").append(nextPart).append(": \"").append(requestedPartTitle).append("\"\n");
            }
            userPrompt.append("Số trang cần viết cho Phần ").append(nextPart).append(": ĐÚNG ").append(pagesPerPart)
                    .append(" trang (id từ \"").append(nextPart).append("-01\" đến \"").append(String.format("%d-%02d", nextPart, pagesPerPart)).append("\", part: ").append(nextPart).append(").\n")
                    .append("Tóm tắt & đoạn kết Phần trước (PHẢI nối tiếp trực tiếp mạch truyện và cảm xúc từ đây):\n")
                    .append(prevSummary).append("\n")
                    .append("Giữ NGUYÊN các key `characters`, `locations`, `props` cũ nếu dùng lại (và có thể thêm nhân vật/look/bối cảnh mới cho Phần ").append(nextPart).append("):\n")
                    .append("Nhân vật/Bối cảnh hiện có: ").append(LocalJson.stringify(Map.of(
                            "characters", baseComic.getOrDefault("characters", Map.of()),
                            "locations", baseComic.getOrDefault("locations", Map.of()),
                            "props", baseComic.getOrDefault("props", Map.of()),
                            "parts", baseComic.getOrDefault("parts", Map.of())
                    ))).append("\n");
            if (vaultContext.length() > 0) {
                userPrompt.append("Nhân vật mới từ Kho Nhân Vật cần đưa vào Phần ").append(nextPart).append(":\n").append(vaultContext);
            }
            if (req.get("styleSituations") instanceof List<?> sits && !sits.isEmpty()) {
                userPrompt.append("Từ khóa mở rộng theo tình huống cần lồng vào mô tả panel phù hợp:\n");
                for (Object s : sits) {
                    if (s instanceof Map<?, ?> sm) {
                        String lbl = LocalJson.getString((Map<String, Object>) sm, "label", "");
                        String pmt = LocalJson.getString((Map<String, Object>) sm, "prompt", "");
                        if (!pmt.isEmpty()) userPrompt.append("  + ").append(lbl).append(": ").append(pmt).append("\n");
                    }
                }
            }
            userPrompt.append("Yêu cầu diễn biến tiếp theo cho Phần ").append(nextPart).append(":\n").append(storyInput).append("\n")
                    .append("Trả về DUY NHẤT JSON gồm `beats` (có field `\"part\": ").append(nextPart).append("`), `characters`, `locations`, `props`, `parts` (key \"")
                    .append(nextPart).append("\" gồm `title`, `recap` 3 id trang tiêu biểu, `summary` 1-2 câu tiếng Việt, `endBg` id trang cuối), và `pages` của Phần ")
                    .append(nextPart).append(" (`\"id\": \"").append(nextPart).append("-01\"..`, `\"part\": ").append(nextPart).append(").\n");
        } else {
            userPrompt.append("Tạo kịch bản truyện tranh hoàn chỉnh từ thông tin sau:\n")
                    .append("- Tiêu đề gợi ý: ").append(title).append("\n")
                    .append("- Ngôn ngữ bóng thoại: ").append(language).append("\n")
                    .append("- Tỉ lệ khung hình: ").append(aspectRatio).append("\n")
                    .append("- Phong cách hình ảnh (visualStyle): ").append(visualStyle).append("\n");
            if (req.get("styleSituations") instanceof List<?> sits && !sits.isEmpty()) {
                userPrompt.append("- Từ khóa mở rộng theo tình huống (hãy tự động lồng các cụm tiếng Anh sau vào mô tả panel tương ứng khi có tình huống đó):\n");
                for (Object s : sits) {
                    if (s instanceof Map<?, ?> sm) {
                        String lbl = LocalJson.getString((Map<String, Object>) sm, "label", "");
                        String pmt = LocalJson.getString((Map<String, Object>) sm, "prompt", "");
                        if (!pmt.isEmpty()) userPrompt.append("  + ").append(lbl).append(": ").append(pmt).append("\n");
                    } else if (s != null) {
                        userPrompt.append("  + ").append(s).append("\n");
                    }
                }
            }
            userPrompt.append("- Số phần: ").append(partCount).append(" phần, mỗi phần ~").append(pagesPerPart).append(" trang truyện (+ trang bìa `cover` ở đầu).\n");
            if (vaultContext.length() > 0) {
                userPrompt.append("- Nhân vật bắt buộc lấy từ Kho Nhân Vật (hãy giữ đúng `key` của họ trong mục `characters`, dịch ngoại hình sang tiếng Anh vào `appearance` và tách trang phục vào `looks`):\n")
                        .append(vaultContext);
            }
            userPrompt.append("- Ý tưởng / Nội dung nguồn:\n").append(storyInput).append("\n");
        }
        userPrompt.append("\n").append(buildFidelityDirective(fidelity, language)).append("\n").append(layoutRule);

        ChatJsonResult singleRes = callScriptLlmJsonWithDualEngine(
                systemPrompt, userPrompt.toString(), "faithful".equals(fidelity) ? 0.55 : 0.7,
                preferredAcc, preferredProxy, null, "Kịch bản");
        Map<String, Object> parsed = singleRes.json();

        Map<String, Object> mergedInput;
        if ("continue_part".equals(mode) && baseComic != null) {
            String requestedPartTitle = LocalJson.getString(req, "partTitle", "").trim();
            mergedInput = mergeContinuedPart(baseComic, parsed, continuePartNum, requestedPartTitle);
        } else {
            mergedInput = parsed;
            if (LocalJson.getString(mergedInput, "title", "").isBlank()) mergedInput.put("title", title);
            if (!visualStyle.isBlank()) mergedInput.put("visualStyle", visualStyle);
            mergedInput.put("language", language);
            mergedInput.put("aspectRatio", aspectRatio);
            mergedInput.put("storyInput", storyInput);
            mergedInput.put("fidelity", fidelity);
        }

        // Gan thong tin Vault tag/imageUrl neu khop key
        linkVaultCharacters(mergedInput, vaultByCleanKey, vaultChars, continuePartNum);

        String targetPid = existingProjectId.isEmpty()
                ? (slugKey(LocalJson.getString(mergedInput, "title", "truyen"), "comic") + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 6))
                : existingProjectId;
        return saveProject(targetPid, mergedInput);
    }

    @SuppressWarnings("unchecked")
    private static int detectNextPartNumber(Map<String, Object> comic) {
        int max = 0;
        if (comic.get("parts") instanceof Map<?, ?> pm) {
            for (Object k : pm.keySet()) {
                try {
                    max = Math.max(max, Integer.parseInt(String.valueOf(k).trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (o instanceof Map<?, ?> pg && !"cover".equals(LocalJson.getString((Map<String, Object>) pg, "id", ""))) {
                    max = Math.max(max, getInt((Map<String, Object>) pg, "part", 1));
                }
            }
        }
        return max + 1;
    }

    @SuppressWarnings("unchecked")
    private static String buildPreviousPartContext(Map<String, Object> baseComic, int prevPart) {
        if (prevPart < 1) prevPart = 1;
        StringBuilder sb = new StringBuilder();
        if (baseComic.get("parts") instanceof Map<?, ?> pm && pm.get(String.valueOf(prevPart)) instanceof Map<?, ?> pInfo) {
            String pTitle = LocalJson.getString((Map<String, Object>) pInfo, "title", "Phần " + prevPart);
            String pSummary = LocalJson.getString((Map<String, Object>) pInfo, "summary", "");
            sb.append("- Phần ").append(prevPart).append(": \"").append(pTitle).append("\"");
            if (!pSummary.isEmpty()) sb.append(" — Tóm tắt: ").append(pSummary);
            sb.append("\n");
        }
        if (baseComic.get("beats") instanceof List<?> beats && !beats.isEmpty()) {
            int start = Math.max(0, beats.size() - 3);
            sb.append("- Các tình tiết gần nhất:\n");
            for (int i = start; i < beats.size(); i++) {
                Object b = beats.get(i);
                String txt = b instanceof Map<?, ?> bm ? LocalJson.getString((Map<String, Object>) bm, "beat", "") : String.valueOf(b);
                if (!txt.isEmpty()) sb.append("  + ").append(txt).append("\n");
            }
        }
        List<Map<String, Object>> prevPages = new ArrayList<>();
        if (baseComic.get("pages") instanceof List<?> rawPages) {
            for (Object o : rawPages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> pg = (Map<String, Object>) pm;
                if ("cover".equals(LocalJson.getString(pg, "id", ""))) continue;
                if (getInt(pg, "part", 1) == prevPart) prevPages.add(pg);
            }
        }
        if (!prevPages.isEmpty()) {
            int start = Math.max(0, prevPages.size() - 3);
            sb.append("- Diễn biến & thoại ở các trang cuối Phần ").append(prevPart).append(":\n");
            for (int i = start; i < prevPages.size(); i++) {
                Map<String, Object> pg = prevPages.get(i);
                sb.append("  * Trang ").append(LocalJson.getString(pg, "id", "")).append(": ");
                if (pg.get("panels") instanceof List<?> panels) {
                    List<String> ps = new ArrayList<>();
                    for (Object p : panels) ps.add(String.valueOf(p));
                    sb.append(String.join(" | ", ps));
                } else {
                    sb.append(LocalJson.getString(pg, "p", ""));
                }
                sb.append("\n");
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> suggestNextPart(String projectId, Map<String, Object> body) throws Exception {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án truyện: " + projectId);
        }
        Map<String, Object> comic = readJsonObject(comicFile);
        int nextPart = detectNextPartNumber(comic);
        String prevCtx = buildPreviousPartContext(comic, nextPart - 1);
        String title = LocalJson.getString(comic, "title", "Truyện tranh");
        String hint = body != null ? LocalJson.getString(body, "hint", "").trim() : "";
        String accId = body != null ? LocalJson.getString(body, "account_id", "").trim() : "";
        String prxId = body != null ? LocalJson.getString(body, "proxy_id", "").trim() : "";

        String sys = "Bạn là Đạo diễn kịch bản Truyện Tranh chuyên nghiệp. Hãy trả về DUY NHẤT một JSON hợp lệ (không markdown) có dạng: {\"suggestedTitle\": \"Tên ngắn gọn Phần " + nextPart + "\", \"suggestedOutline\": \"Tóm tắt diễn biến Phần " + nextPart + " gồm 3-5 câu tiếng Việt giàu cao trào, nối thẳng từ cliffhanger Phần trước\"}.";
        String usr = "Bộ truyện: \"" + title + "\"\nBối cảnh cuối Phần " + (nextPart - 1) + ":\n" + prevCtx
                + (hint.isEmpty() ? "" : ("\nGợi ý thêm từ tác giả: " + hint + "\n"))
                + "Hãy đề xuất tiêu đề và hướng diễn biến hấp dẫn nhất cho Phần " + nextPart + ".";

        routeCapability("chat", accId, prxId);
        String reply = callMuseChat(Map.of(
                "model", "muse-spark",
                "stream", false,
                "temperature", 0.8,
                "messages", List.of(
                        Map.of("role", "system", "content", sys),
                        Map.of("role", "user", "content", usr)
                )
        ));
        String sugTitle = "Phần " + nextPart;
        String sugOutline = reply.trim();
        try {
            Map<String, Object> parsed = parseJsonFromAssistant(reply);
            String t = LocalJson.getString(parsed, "suggestedTitle", "").trim();
            String o = LocalJson.getString(parsed, "suggestedOutline", "").trim();
            if (!t.isEmpty()) sugTitle = t;
            if (!o.isEmpty()) sugOutline = o;
        } catch (Exception ignored) {
        }
        return Map.of("ok", true, "nextPart", nextPart, "suggestedTitle", sugTitle, "suggestedOutline", sugOutline);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> createBlankPart(String projectId, Map<String, Object> body) throws IOException {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án truyện: " + projectId);
        }
        int pagesCount = Math.max(1, Math.min(getInt(body, "pagesPerPart", 8), 28));
        String reqTitle = LocalJson.getString(body, "partTitle", "").trim();
        String reqSummary = LocalJson.getString(body, "summary", "").trim();

        synchronized (projectLock) {
            Map<String, Object> comic = readJsonObject(comicFile);
            int nextPart = detectNextPartNumber(comic);
            String partTitle = reqTitle.isEmpty() ? ("Phần " + nextPart) : reqTitle;

            List<Map<String, Object>> pages = new ArrayList<>();
            if (comic.get("pages") instanceof List<?> rawPages) {
                for (Object o : rawPages) {
                    if (o instanceof Map<?, ?> pm) pages.add(new LinkedHashMap<>((Map<String, Object>) pm));
                }
            }
            List<String> newIds = new ArrayList<>();
            for (int i = 1; i <= pagesCount; i++) {
                String pid = String.format("%d-%02d", nextPart, i);
                newIds.add(pid);
                Map<String, Object> pg = new LinkedHashMap<>();
                pg.put("id", pid);
                pg.put("part", nextPart);
                pg.put("layout", "1-2");
                pg.put("refs", new ArrayList<>());
                pg.put("panels", new ArrayList<>(List.of(
                        "Establishing scene shot for page " + pid + ".",
                        "Medium action shot continuing the scene.",
                        "Close-up reaction shot. Speech bubble: \"...\""
                )));
                pages.add(pg);
            }

            Map<String, Object> parts = comic.get("parts") instanceof Map<?, ?> pm
                    ? new LinkedHashMap<>((Map<String, Object>) pm)
                    : new LinkedHashMap<>();
            List<String> recap = new ArrayList<>();
            if (!newIds.isEmpty()) {
                recap.add(newIds.get(0));
                if (newIds.size() > 2) recap.add(newIds.get(newIds.size() / 2));
                if (newIds.size() > 1) recap.add(newIds.get(newIds.size() - 1));
            }
            Map<String, Object> partMeta = new LinkedHashMap<>();
            partMeta.put("title", partTitle);
            partMeta.put("recap", recap);
            partMeta.put("summary", reqSummary);
            partMeta.put("endBg", newIds.isEmpty() ? "" : newIds.get(newIds.size() - 1));
            parts.put(String.valueOf(nextPart), partMeta);

            comic.put("parts", parts);
            comic.put("pages", pages);
            comic.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(comicFile, comic);
        }
        notifyChanged();
        Map<String, Object> res = new LinkedHashMap<>(getProject(projectId));
        res.put("createdBlankPart", true);
        return res;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> deleteLastPart(String projectId, int partNum) throws IOException {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án truyện: " + projectId);
        }
        synchronized (projectLock) {
            Map<String, Object> comic = readJsonObject(comicFile);
            int nextPart = detectNextPartNumber(comic);
            int maxPart = nextPart - 1;
            if (partNum < 2 || partNum != maxPart) {
                throw new IllegalArgumentException("Chỉ hỗ trợ xóa Phần cuối cùng (từ Phần 2 trở đi). Hiện tại Phần cuối là Phần " + maxPart + ".");
            }

            Set<String> removedPageIds = new LinkedHashSet<>();
            List<Map<String, Object>> keptPages = new ArrayList<>();
            if (comic.get("pages") instanceof List<?> rawPages) {
                for (Object o : rawPages) {
                    if (!(o instanceof Map<?, ?> pm)) continue;
                    Map<String, Object> pg = (Map<String, Object>) pm;
                    String pid = LocalJson.getString(pg, "id", "");
                    int p = "cover".equals(pid) ? 1 : getInt(pg, "part", 1);
                    if (p == partNum) {
                        removedPageIds.add(pid);
                    } else {
                        keptPages.add(pg);
                    }
                }
            }

            Map<String, Object> parts = comic.get("parts") instanceof Map<?, ?> pm
                    ? new LinkedHashMap<>((Map<String, Object>) pm)
                    : new LinkedHashMap<>();
            parts.remove(String.valueOf(partNum));

            List<Object> keptBeats = new ArrayList<>();
            if (comic.get("beats") instanceof List<?> beats) {
                for (Object b : beats) {
                    if (b instanceof Map<?, ?> bm && getInt((Map<String, Object>) bm, "part", 1) == partNum) {
                        continue;
                    }
                    keptBeats.add(b);
                }
            }

            comic.put("pages", keptPages);
            comic.put("parts", parts);
            comic.put("beats", keptBeats);
            comic.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(comicFile, comic);

            // Don dep anh trang & cards cua phan bi xoa
            Map<String, Object> man = loadManifest(dir);
            Set<String> keysToDelete = new LinkedHashSet<>(removedPageIds);
            keysToDelete.add("card_cover_" + partNum);
            keysToDelete.add("card_recap_" + partNum);
            keysToDelete.add("card_end_" + partNum);
            for (String dk : keysToDelete) {
                Path f = resolveAssetFile(dir, man, dk);
                if (f != null) {
                    try { Files.deleteIfExists(f); } catch (IOException ignored) {}
                }
                man.remove(dk);
            }
            writeJsonFile(dir.resolve("img").resolve("manifest.json"), man);

            // Don dep checklist proof cua cac trang da xoa
            Path proofFile = dir.resolve("proof").resolve("checklist.json");
            if (Files.isRegularFile(proofFile)) {
                Map<String, Object> proof = readJsonObject(proofFile);
                if (proof.get("pages") instanceof Map<?, ?> pp) {
                    Map<String, Object> cleanProof = new LinkedHashMap<>((Map<String, Object>) pp);
                    removedPageIds.forEach(cleanProof::remove);
                    proof.put("pages", cleanProof);
                    proof.put("updatedAt", System.currentTimeMillis());
                    writeJsonFile(proofFile, proof);
                }
            }
        }
        notifyChanged();
        Map<String, Object> res = new LinkedHashMap<>(getProject(projectId));
        res.put("deletedPart", partNum);
        return res;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mergeContinuedPart(
            Map<String, Object> baseComic,
            Map<String, Object> cont,
            int nextPart,
            String requestedPartTitle) {
        Map<String, Object> merged = new LinkedHashMap<>(baseComic);

        List<Object> beats = new ArrayList<>();
        if (baseComic.get("beats") instanceof List<?> bl) beats.addAll(bl);
        if (cont.get("beats") instanceof List<?> cl) {
            for (Object b : cl) {
                if (b instanceof Map<?, ?> bm) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) bm);
                    copy.putIfAbsent("part", nextPart);
                    beats.add(copy);
                } else {
                    beats.add(b);
                }
            }
        }
        merged.put("beats", beats);

        Map<String, Object> chars = new LinkedHashMap<>();
        if (baseComic.get("characters") instanceof Map<?, ?> bm) bm.forEach((k, v) -> chars.put(String.valueOf(k), v));
        if (cont.get("characters") instanceof Map<?, ?> cm) {
            cm.forEach((k, v) -> {
                String ks = String.valueOf(k);
                if (chars.get(ks) instanceof Map<?, ?> existingChar && v instanceof Map<?, ?> newChar) {
                    Map<String, Object> combined = new LinkedHashMap<>((Map<String, Object>) existingChar);
                    mergeSheetPartMetadata(combined, nextPart);
                    Map<String, Object> looks = new LinkedHashMap<>();
                    if (existingChar.get("looks") instanceof Map<?, ?> el) el.forEach((lk, lv) -> looks.put(String.valueOf(lk), lv));
                    if (newChar.get("looks") instanceof Map<?, ?> nl) nl.forEach((lk, lv) -> looks.putIfAbsent(String.valueOf(lk), lv));
                    combined.put("looks", looks);
                    chars.put(ks, combined);
                } else if (v instanceof Map<?, ?> newChar) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) newChar);
                    copy.putIfAbsent("category", "Người");
                    mergeSheetPartMetadata(copy, nextPart);
                    chars.put(ks, copy);
                } else {
                    chars.put(ks, v);
                }
            });
        }
        merged.put("characters", chars);

        Map<String, Object> locs = new LinkedHashMap<>();
        if (baseComic.get("locations") instanceof Map<?, ?> bl) bl.forEach((k, v) -> locs.put(String.valueOf(k), v));
        if (cont.get("locations") instanceof Map<?, ?> cl) {
            cl.forEach((k, v) -> {
                String ks = String.valueOf(k);
                if (!locs.containsKey(ks) && v instanceof Map<?, ?> newLoc) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) newLoc);
                    copy.putIfAbsent("category", "Cảnh");
                    mergeSheetPartMetadata(copy, nextPart);
                    locs.put(ks, copy);
                } else if (locs.get(ks) instanceof Map<?, ?> oldLoc) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) oldLoc);
                    mergeSheetPartMetadata(copy, nextPart);
                    locs.put(ks, copy);
                }
            });
        }
        merged.put("locations", locs);

        Map<String, Object> props = new LinkedHashMap<>();
        if (baseComic.get("props") instanceof Map<?, ?> bp) bp.forEach((k, v) -> props.put(String.valueOf(k), v));
        if (cont.get("props") instanceof Map<?, ?> cp) {
            cp.forEach((k, v) -> {
                String ks = String.valueOf(k);
                if (!props.containsKey(ks) && v instanceof Map<?, ?> newProp) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) newProp);
                    copy.putIfAbsent("category", "Vật");
                    mergeSheetPartMetadata(copy, nextPart);
                    props.put(ks, copy);
                } else if (props.get(ks) instanceof Map<?, ?> oldProp) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) oldProp);
                    mergeSheetPartMetadata(copy, nextPart);
                    props.put(ks, copy);
                }
            });
        }
        merged.put("props", props);

        List<Object> pages = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        if (baseComic.get("pages") instanceof List<?> bp) {
            for (Object o : bp) {
                pages.add(o);
                if (o instanceof Map<?, ?> pm) seenIds.add(LocalJson.getString((Map<String, Object>) pm, "id", ""));
            }
        }
        List<String> newPartPageIds = new ArrayList<>();
        if (cont.get("pages") instanceof List<?> cp) {
            int autoIdx = 1;
            for (Object o : cp) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> pgCopy = new LinkedHashMap<>((Map<String, Object>) pm);
                String id = LocalJson.getString(pgCopy, "id", "").trim();
                if ("cover".equals(id)) continue;
                if (id.isEmpty() || seenIds.contains(id)) {
                    do {
                        id = String.format("%d-%02d", nextPart, autoIdx++);
                    } while (seenIds.contains(id));
                    pgCopy.put("id", id);
                }
                seenIds.add(id);
                pgCopy.put("part", nextPart);
                pages.add(pgCopy);
                newPartPageIds.add(id);
            }
        }
        merged.put("pages", pages);

        Map<String, Object> parts = new LinkedHashMap<>();
        if (baseComic.get("parts") instanceof Map<?, ?> bp) bp.forEach((k, v) -> parts.put(String.valueOf(k), v));
        if (cont.get("parts") instanceof Map<?, ?> cp) cp.forEach((k, v) -> parts.put(String.valueOf(k), v));
        String partKey = String.valueOf(nextPart);
        Map<String, Object> nextMeta = parts.get(partKey) instanceof Map<?, ?> nm
                ? new LinkedHashMap<>((Map<String, Object>) nm)
                : new LinkedHashMap<>();
        if (!requestedPartTitle.isEmpty()) {
            nextMeta.put("title", requestedPartTitle);
        } else if (LocalJson.getString(nextMeta, "title", "").isBlank()) {
            nextMeta.put("title", "Phần " + nextPart);
        }
        if (!(nextMeta.get("recap") instanceof List<?> rl) || rl.isEmpty()) {
            List<String> recap = new ArrayList<>();
            if (!newPartPageIds.isEmpty()) {
                recap.add(newPartPageIds.get(0));
                if (newPartPageIds.size() > 2) recap.add(newPartPageIds.get(newPartPageIds.size() / 2));
                if (newPartPageIds.size() > 1) recap.add(newPartPageIds.get(newPartPageIds.size() - 1));
            }
            nextMeta.put("recap", recap);
        }
        if (LocalJson.getString(nextMeta, "endBg", "").isBlank() && !newPartPageIds.isEmpty()) {
            nextMeta.put("endBg", newPartPageIds.get(newPartPageIds.size() - 1));
        }
        nextMeta.putIfAbsent("summary", "");
        parts.put(partKey, nextMeta);
        merged.put("parts", parts);

        return merged;
    }

    @SuppressWarnings("unchecked")
    private void linkVaultCharacters(
            Map<String, Object> comic,
            Map<String, Map<String, Object>> vaultByKey,
            List<Map<String, Object>> vaultChars,
            int targetPart) {
        if (vaultChars == null || vaultChars.isEmpty()) return;
        Map<String, Object> chars = comic.get("characters") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>();
        for (Map<String, Object> vc : vaultChars) {
            String cleanKey = slugKey(LocalJson.getString(vc, "tag", ""), "char");
            String vName = LocalJson.getString(vc, "name", cleanKey);
            String vTag = LocalJson.getString(vc, "tag", "");
            String vImg = LocalJson.getString(vc, "imageUrl", "");
            String vDesc = LocalJson.getString(vc, "description", "");

            Map<String, Object> target = chars.get(cleanKey) instanceof Map<?, ?> cm
                    ? new LinkedHashMap<>((Map<String, Object>) cm)
                    : null;
            if (target == null) {
                for (var entry : chars.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> cm
                            && vName.equalsIgnoreCase(LocalJson.getString((Map<String, Object>) cm, "name", ""))) {
                        target = new LinkedHashMap<>((Map<String, Object>) cm);
                        cleanKey = String.valueOf(entry.getKey());
                        break;
                    }
                }
            }
            if (target == null) {
                target = new LinkedHashMap<>();
                target.put("name", vName);
                target.put("appearance", vDesc.isEmpty() ? ("Vietnamese character named " + vName) : vDesc);
                target.put("looks", new LinkedHashMap<>(Map.of("default", "OUTFIT: Consistent outfit matching character description.")));
                if (targetPart > 0) mergeSheetPartMetadata(target, targetPart);
            } else if (targetPart > 0) {
                mergeSheetPartMetadata(target, targetPart);
            }
            target.put("vaultTag", vTag);
            target.put("vaultImageUrl", vImg);
            chars.put(cleanKey, target);
        }
        comic.put("characters", chars);
    }

    // ==================== PROMPT BUILDERS (comic-skill/scripts/prompts.py) ====================

    public static String buildCharacterSheetPrompt(String style, String name, String appearance) {
        return "Style: " + style + "\n"
                + "Character design sheet: Name: " + name + ". " + appearance + "\n"
                + "Format: 16:9 landscape, four-panel layout. Left panel (largest, ~40% width): chest-up close-up portrait, "
                + "high detail, clearly showing face, hairstyle, accessories and upper outfit. Right side (3 panels, ~20% width each): "
                + "three full-body views — front, three-quarter, and back, static A-pose, complete figure head to toe.\n"
                + "BACKGROUND: pure white, completely empty. No scenery. The character must look identical across all four panels.\n"
                + "NO text, NO labels, NO captions, NO logos, NO watermarks.";
    }

    public static String buildLookSheetPrompt(String style, String name, String appearance) {
        return buildCharacterSheetPrompt(style, name, appearance) + "\n"
                + "The reference image is the SAME character (" + name + "). Keep the face, hair, body and proportions IDENTICAL — "
                + "change ONLY the outfit / appearance described above.";
    }

    public static String buildLocationSheetPrompt(String style, String name, String description) {
        return "Style: " + style + "\n"
                + "Location concept design sheet: Name: " + name + ". " + description + ".\n"
                + "Format: 16:9 landscape, at least 4 panels showing the SAME location from different camera angles: wide "
                + "establishing shot, reverse angle, overhead view, and a detail close-up.\n"
                + "No characters or people. Consistent layout across panels. No text, labels, arrows or watermarks.";
    }

    public static String buildPropSheetPrompt(String style, String name, String description) {
        return "Style: " + style + "\n"
                + "Prop design sheet: Name: " + name + ". " + description + ".\n"
                + "Format: 4:3 landscape. One large main view plus front, side and back views of the same prop. Pure white background.\n"
                + "No text, no dimension lines, no characters, no watermark.";
    }

    public static String buildPagePrompt(String style, String lang, String aspectRatio, Map<String, Object> pageSpec, String legend) {
        return buildPagePrompt(style, lang, aspectRatio, pageSpec, legend, false);
    }

    static String stripTextDirectivesForTextless(String panelText) {
        if (panelText == null || panelText.isBlank()) return "";
        String s = panelText;
        // Strip labeled bubble/caption/SFX/title clauses containing quotes
        s = s.replaceAll("(?i)\\b(?:speech\\s*bubbles?|thought\\s*bubbles?|dialogue\\s*bubbles?|caption\\s*box(?:es)?|narration\\s*box(?:es)?|sound\\s*effects?|sfx|title\\s*lettering|big\\s+bold\\s+title\\s+lettering|text\\s*overlay|bóng\\s*thoại|hộp\\s*chữ|âm\\s*thanh)\\s*[:\\-–]?\\s*(?:\"[^\"]*\"|“[^”]*”)", "");
        // Strip any remaining quoted text strings
        s = s.replaceAll("\"[^\"]*\"|“[^”]*”", "");
        // Clean orphaned labels or repeated punctuation
        s = s.replaceAll("(?i)\\b(?:speech\\s*bubble|thought\\s*bubble|caption\\s*box|sound\\s*effect|sfx)\\s*[:\\-–]?\\s*", "");
        s = s.replaceAll("\\s*[,.;:]+\\s*([,.;:])", "$1");
        s = s.replaceAll("\\s+", " ").trim();
        s = s.replaceAll("[:;,\\-]+$", "").trim();
        return s.isEmpty() ? "Clean cinematic visual frame matching the scene mood and character expression" : s;
    }

    @SuppressWarnings("unchecked")
    public static String buildPagePrompt(
            String style,
            String lang,
            String aspectRatio,
            Map<String, Object> pageSpec,
            String legend,
            boolean textlessPages) {
        String body;
        if (pageSpec.get("panels") instanceof List<?> panels && !panels.isEmpty()) {
            String layout = LocalJson.getString(pageSpec, "layout", "1-2");
            LayoutDef def = LAYOUTS.getOrDefault(layout, LAYOUTS.get("1-2"));
            StringBuilder sb = new StringBuilder();
            sb.append("A full comic book page, ").append(aspectRatio).append(", exactly ")
                    .append(panels.size()).append(" panels separated by thick WHITE gutters. ")
                    .append("PAGE LAYOUT: ").append(def.gridDesc())
                    .append(" No panel may be wider than 2:1. Reading order: left to right, top to bottom.\n");
            for (int i = 0; i < panels.size(); i++) {
                String cellDesc = i < def.cells().size() ? def.cells().get(i) : ("panel " + (i + 1));
                String pTxt = String.valueOf(panels.get(i));
                if (textlessPages) pTxt = stripTextDirectivesForTextless(pTxt);
                sb.append("Panel ").append(i + 1).append(" (").append(cellDesc).append("): ")
                        .append(pTxt).append("\n");
            }
            body = sb.toString();
        } else {
            String rawP = LocalJson.getString(pageSpec, "p", "");
            body = (textlessPages ? stripTextDirectivesForTextless(rawP) : rawP) + "\n";
        }

        String lettering = textlessPages
                ? "STRICTLY TEXTLESS ARTWORK (OPTIMIZED FOR ANIMATION KEYFRAMES): ZERO speech bubbles, ZERO thought bubbles, "
                  + "ZERO caption boxes, ZERO sound-effect letters, ZERO title text, ZERO floating words, ZERO UI text, "
                  + "ZERO watermarks, ZERO signatures anywhere in the image. Pure clean cinematic illustration only."
                : "LETTERING: all text in " + lang
                  + ", copied EXACTLY character by character from inside the quotes — double-check every diacritic / tone mark; "
                  + "never substitute a similar-looking word. Clean comic font, speech bubbles white with black text, "
                  + "caption boxes rectangular. No other text, no page numbers, no watermark, no signature.\n"
                  + "READABLE ON A PHONE: large bold lettering — the height of each text line about 1/25 of the page WIDTH; "
                  + "caption boxes use the SAME large bold size as speech bubbles; generous padding; high contrast.\n"
                  + "SAFE ZONE: keep every bubble, caption and sound effect out of the bottom 18% and the right 12% of the page "
                  + "(covered by app buttons on TikTok); artwork may extend there.";

        return body + "Art style: " + style + "\n"
                + (legend.isBlank() ? "" : "Reference images: " + legend
                + ". Characters must match their reference sheets exactly (same face, hair, outfit). Tags in parentheses like (minh@day) only say which reference to follow — never draw them.\n")
                + lettering;
    }

    // ==================== STEP 2 & 3: ASYNC GENERATION JOBS ====================

    public static final class ComicJob {
        final String id = "cjob_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        final String projectId;
        final String action;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean abortOnError = new AtomicBoolean(false);
        volatile String stopReason = "";
        volatile String status = "queued";
        volatile int total = 0;
        volatile int done = 0;
        volatile int failed = 0;
        volatile String currentKey = "";
        final Set<String> activeKeys = ConcurrentHashMap.newKeySet();
        final Map<String, String> failedKeys = new ConcurrentHashMap<>();
        volatile String redoNote = "";
        volatile boolean keepLayout = false;
        volatile int partFilter = 0;
        volatile String proxyId = "";
        volatile Map<String, Object> jobOptions = Map.of();
        volatile Map<String, Object> result = null;
        final Map<String, String> keyNotes = new ConcurrentHashMap<>();
        volatile String lastError = "";
        final List<String> logs = new ArrayList<>();
        volatile long startedAt = System.currentTimeMillis();
        volatile long finishedAt = 0;

        ComicJob(String projectId, String action) {
            this.projectId = projectId;
            this.action = action;
        }

        synchronized void log(String msg) {
            if (logs.size() >= 80) logs.remove(0);
            logs.add(msg);
        }

        synchronized void markDone(String key) {
            done++;
            failedKeys.remove(key);
            log("✓ Xong " + key);
        }

        synchronized void markFailed(String key, String err) {
            failed++;
            String msg = err != null ? err : "Lỗi không xác định";
            failedKeys.put(key, msg);
            lastError = key + ": " + msg;
            log("✗ Lỗi " + key + ": " + msg);
        }

        synchronized Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("projectId", projectId);
            m.put("action", action);
            m.put("status", status);
            m.put("total", total);
            m.put("done", done);
            m.put("failed", failed);
            int pct = total > 0 ? Math.min(100, Math.round((done + failed) * 100.0f / total))
                    : ("completed".equals(status) ? 100 : 0);
            m.put("progress", pct);
            m.put("currentKey", currentKey);
            m.put("activeKeys", new ArrayList<>(activeKeys));
            m.put("failedKeys", new LinkedHashMap<>(failedKeys));
            m.put("lastError", lastError);
            m.put("stopReason", stopReason);
            m.put("abortedOnError", abortOnError.get());
            m.put("logs", new ArrayList<>(logs));
            m.put("startedAt", startedAt);
            m.put("finishedAt", finishedAt);
            if (result != null) m.put("result", result);
            return m;
        }
    }

    public Map<String, Object> startJob(String projectId, String action, Map<String, Object> reqBody) throws IOException {
        Path dir = resolveProjectDir(projectId);
        if (!Files.isRegularFile(dir.resolve("comic.json"))) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }

        String existingId = activeJobByProject.get(projectId);
        if (existingId != null && jobs.containsKey(existingId)) {
            ComicJob cur = jobs.get(existingId);
            if ("queued".equals(cur.status) || "running".equals(cur.status)) {
                return Map.of("ok", true, "alreadyRunning", true, "job", cur.toMap());
            }
        }

        List<String> keys = new ArrayList<>();
        if (reqBody != null && reqBody.get("keys") instanceof List<?> kl) {
            for (Object o : kl) {
                String k = String.valueOf(o).trim();
                if (!k.isEmpty()) keys.add(k);
            }
        }
        int partFilter = reqBody != null ? Math.max(0, getInt(reqBody, "part", 0)) : 0;
        String accId = reqBody != null ? LocalJson.getString(reqBody, "account_id", "").trim() : "";
        String prxId = reqBody != null ? LocalJson.getString(reqBody, "proxy_id", "").trim() : "";

        ComicJob job = new ComicJob(projectId, action);
        job.partFilter = partFilter;
        job.proxyId = prxId;
        if (reqBody != null) {
            job.jobOptions = new LinkedHashMap<>(reqBody);
            job.redoNote = LocalJson.getString(reqBody, "redoNote", "").trim();
            job.keepLayout = Boolean.TRUE.equals(reqBody.get("keepLayout"));
            if (reqBody.get("keyNotes") instanceof Map<?, ?> kn) {
                kn.forEach((k, v) -> {
                    if (k != null && v != null) job.keyNotes.put(String.valueOf(k), String.valueOf(v));
                });
            }
        }
        jobs.put(job.id, job);
        activeJobByProject.put(projectId, job.id);

        jobExecutor.submit(() -> runJobInternal(job, dir, keys, partFilter, accId, prxId));
        return Map.of("ok", true, "job", job.toMap());
    }

    public Map<String, Object> getJobStatus(String jobId) {
        ComicJob j = jobs.get(jobId);
        if (j == null) throw new IllegalArgumentException("Không tìm thấy tác vụ: " + jobId);
        return Map.of("ok", true, "job", j.toMap());
    }

    public Map<String, Object> cancelJob(String jobId) {
        ComicJob j = jobs.get(jobId);
        if (j == null) throw new IllegalArgumentException("Không tìm thấy tác vụ: " + jobId);
        j.cancelled.set(true);
        j.log("Đã nhận lệnh dừng từ người dùng.");
        notifyChanged();
        return Map.of("ok", true, "job", j.toMap());
    }

    @SuppressWarnings("unchecked")
    private void runJobInternal(ComicJob job, Path dir, List<String> targetKeys, int partFilter, String accId, String prxId) {
        job.status = "running";
        notifyChanged();
        try {
            Map<String, Object> comic = readJsonObject(dir.resolve("comic.json"));
            Map<String, Object> man = new ConcurrentHashMap<>(loadManifest(dir));
            boolean force = "redo".equalsIgnoreCase(job.action) || Boolean.TRUE.equals(targetKeys.contains("__force__"));
            List<String> cleanKeys = targetKeys.stream().filter(k -> !"__force__".equals(k)).toList();
            if ("pages".equalsIgnoreCase(job.action) && cleanKeys.isEmpty() && partFilter > 0) {
                cleanKeys = collectPageIdsForPart(comic, partFilter);
            }

            if ("sheets".equalsIgnoreCase(job.action)) {
                List<String> round1 = collectSheetKeysRound(comic, man, cleanKeys, force, true);
                List<String> round2 = collectSheetKeysRound(comic, man, cleanKeys, force, false);
                job.total = round1.size() + round2.size();
                notifyChanged();
                processKeys(job, dir, comic, man, round1, force, accId);
                processKeys(job, dir, comic, man, round2, force, accId);
            } else if ("anchor".equalsIgnoreCase(job.action)) {
                List<String> anchorKeys = new ArrayList<>();
                if (hasPageId(comic, "cover") && (force || !haveAsset(dir, man, "cover"))) anchorKeys.add("cover");
                String anchorId = LocalJson.getString(comic, "anchor", "1-01");
                if (hasPageId(comic, anchorId) && (force || !haveAsset(dir, man, anchorId))) anchorKeys.add(anchorId);
                job.total = anchorKeys.size();
                notifyChanged();
                processKeys(job, dir, comic, man, anchorKeys, force, accId);
            } else if ("pages".equalsIgnoreCase(job.action)) {
                List<String> pgKeys = collectPageKeys(comic, man, cleanKeys, false);
                job.total = pgKeys.size();
                notifyChanged();
                processKeys(job, dir, comic, man, pgKeys, false, accId);
            } else if ("redo".equalsIgnoreCase(job.action)) {
                job.total = cleanKeys.size();
                notifyChanged();
                processKeys(job, dir, comic, man, cleanKeys, true, accId);
            } else if ("auto_all".equalsIgnoreCase(job.action)) {
                List<String> r1 = collectSheetKeysRound(comic, man, List.of(), false, true);
                List<String> r2 = collectSheetKeysRound(comic, man, List.of(), false, false);
                List<String> pgs = collectPageKeys(comic, man, List.of(), false);
                job.total = r1.size() + r2.size() + pgs.size();
                notifyChanged();
                processKeys(job, dir, comic, man, r1, false, accId);
                if (!job.cancelled.get()) processKeys(job, dir, comic, man, r2, false, accId);
                if (!job.cancelled.get()) {
                    // Dam bao cover va anchor chay truoc
                    List<String> firstBatch = new ArrayList<>();
                    if (pgs.contains("cover")) firstBatch.add("cover");
                    String anchorId = LocalJson.getString(comic, "anchor", "1-01");
                    if (pgs.contains(anchorId)) firstBatch.add(anchorId);
                    List<String> restBatch = new ArrayList<>(pgs);
                    restBatch.removeAll(firstBatch);
                    processKeys(job, dir, comic, man, firstBatch, false, accId);
                    if (!job.cancelled.get()) processKeys(job, dir, comic, man, restBatch, false, accId);
                }
                if (!job.cancelled.get()) {
                    try {
                        job.log("Đang dò khung & cắt panel soát lỗi...");
                        proofProject(job.projectId, List.of());
                        job.log("Đang tạo Cards đầu/cuối phần bằng font BeVietnamPro...");
                        buildCards(job.projectId);
                    } catch (Exception ex) {
                        job.log("Cảnh báo hậu kỳ: " + ex.getMessage());
                    }
                }
            } else if ("anim_render".equalsIgnoreCase(job.action)) {
                if (accId.isBlank() && countExactHealthyAccountsForCapability("video") == 0) {
                    throw new IllegalStateException("Chưa có tài khoản Muse nào bật quyền 'video'. Hãy vào tab 'Tài khoản & Proxy' đổi sang '🎬 Tạo Video' hoặc bấm '🌟 Bật Đa năng tất cả'.");
                }
                boolean onlyFailed = targetKeys.contains("__failed__");
                List<String> animKeys = cleanKeys.stream().filter(k -> !"__failed__".equals(k)).toList();
                boolean forceAnim = force || !animKeys.isEmpty();
                List<String> targets = collectAnimationSceneIds(dir, animKeys, partFilter, onlyFailed, forceAnim);
                job.total = targets.size();
                notifyChanged();
                processAnimationScenes(job, dir, comic, man, targets, accId, prxId);
            } else if ("anim_auto".equalsIgnoreCase(job.action)) {
                if (accId.isBlank() && countExactHealthyAccountsForCapability("video") == 0) {
                    throw new IllegalStateException("Chưa có tài khoản Muse nào bật quyền 'video'. Hãy vào tab 'Tài khoản & Proxy' đổi sang '🎬 Tạo Video' hoặc bấm '🌟 Bật Đa năng tất cả'.");
                }
                List<String> existingTargets = collectAnimationSceneIds(dir, List.of(), partFilter, false, true);
                if (existingTargets.isEmpty()) {
                    job.log("🧠 Đang lập Storyboard Hoạt Hình từ truyện & panel...");
                    notifyChanged();
                    planAnimationStoryboard(job.projectId, job.jobOptions);
                }
                List<String> renderTargets = collectAnimationSceneIds(dir, List.of(), partFilter, false, false);
                job.total = Math.max(renderTargets.size(), 1);
                notifyChanged();
                if (!renderTargets.isEmpty()) {
                    processAnimationScenes(job, dir, comic, man, renderTargets, accId, prxId);
                } else {
                    job.done = 1;
                }
                if (!job.cancelled.get() && !job.abortOnError.get() && job.failed == 0) {
                    try {
                        job.log("🎞️ Đang ghép tập Hoạt Hình MP4 + phụ đề .srt...");
                        notifyChanged();
                        job.result = mergeAnimationEpisode(job.projectId, job.jobOptions);
                        job.log("✅ Đã hoàn tất ghép phim Hoạt Hình!");
                    } catch (Exception ex) {
                        job.log("⚠️ Lưu ý ghép phim: " + ex.getMessage());
                    }
                } else if (job.abortOnError.get() || job.failed > 0) {
                    if (job.stopReason.isEmpty()) {
                        job.stopReason = !job.lastError.isEmpty()
                                ? job.lastError
                                : "Tự động A-Z Bước 5 đã dừng vì có cảnh render bị lỗi.";
                    }
                    job.lastError = job.stopReason;
                    job.log("🛑 Đã dừng Tự động A-Z (bỏ qua ghép tập) vì: " + job.stopReason);
                }
            }

            if (job.cancelled.get()) {
                job.status = "cancelled";
            } else if ("anim_auto".equalsIgnoreCase(job.action) && (job.abortOnError.get() || job.failed > 0)) {
                job.status = "failed";
            } else if (job.failed > 0 && job.done == 0) {
                job.status = "failed";
            } else {
                job.status = "completed";
            }
        } catch (Exception e) {
            job.status = "failed";
            job.lastError = e.getMessage();
            job.log("Lỗi tác vụ: " + e.getMessage());
        } finally {
            job.activeKeys.clear();
            job.currentKey = "";
            job.finishedAt = System.currentTimeMillis();
            notifyChanged();
        }
    }

    private void processKeys(
            ComicJob job,
            Path dir,
            Map<String, Object> comic,
            Map<String, Object> man,
            List<String> keys,
            boolean force,
            String accId) {
        List<String> pending = new ArrayList<>();
        for (String key : keys) {
            if (force || !haveAsset(dir, man, key)) pending.add(key);
        }
        if (pending.isEmpty()) return;

        int freeAccs = (accId == null || accId.isBlank()) ? countFreeImageAccounts() : 1;
        int workers = Math.max(1, Math.min(pending.size(), Math.min(freeAccs, 32)));
        if (workers == 1) {
            for (String key : pending) {
                if (job.cancelled.get()) break;
                executeSingleKeyRender(job, dir, comic, man, key, force, accId);
            }
            return;
        }

        ExecutorService exec = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "comic-render-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            CompletionService<Void> ecs = new ExecutorCompletionService<>(exec);
            List<Future<Void>> futures = new ArrayList<>();
            job.log("⚡ Phân phối song song qua " + workers + " luồng tài khoản rảnh (không dùng proxy)...");
            notifyChanged();
            for (String key : pending) {
                futures.add(ecs.submit(() -> {
                    if (job.cancelled.get()) return null;
                    executeSingleKeyRender(job, dir, comic, man, key, force, accId);
                    return null;
                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    ecs.take().get();
                } catch (Exception ignored) {
                }
            }
        } finally {
            exec.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private void executeSingleKeyRender(
            ComicJob job,
            Path dir,
            Map<String, Object> comic,
            Map<String, Object> man,
            String key,
            boolean force,
            String accId) {
        job.activeKeys.add(key);
        updateConcurrentCurrentKey(job, job.activeKeys);
        job.log("Đang vẽ " + key + "...");
        notifyChanged();
        try {
            String perNote = job.keyNotes.getOrDefault(key, job.redoNote);
            renderSingleKey(dir, comic, man, key, accId, force, perNote, job.keepLayout);
            job.markDone(key);
        } catch (Exception ex) {
            String msg = ex.getMessage();
            String err = (msg != null && !msg.isBlank()) ? msg : ex.getClass().getSimpleName();
            job.markFailed(key, err);
            synchronized (projectLock) {
                try {
                    Map<String, Object> freshMan = loadManifest(dir);
                    Map<String, Object> entry = freshMan.get(key) instanceof Map<?, ?> m
                            ? new LinkedHashMap<>((Map<String, Object>) m)
                            : new LinkedHashMap<>();
                    entry.put("failed", true);
                    entry.put("lastError", err);
                    entry.put("updatedAt", System.currentTimeMillis());
                    freshMan.put(key, entry);
                    writeJsonFile(dir.resolve("img").resolve("manifest.json"), freshMan);
                    man.put(key, entry);
                } catch (Exception ignored) {
                }
            }
        } finally {
            job.activeKeys.remove(key);
            updateConcurrentCurrentKey(job, job.activeKeys);
            notifyChanged();
        }
    }

    private static void updateConcurrentCurrentKey(ComicJob job, Set<String> inFlightKeys) {
        if (inFlightKeys.isEmpty()) {
            job.currentKey = "";
        } else if (inFlightKeys.size() == 1) {
            job.currentKey = inFlightKeys.iterator().next();
        } else {
            job.currentKey = inFlightKeys.size() + " luồng (" + String.join(", ", inFlightKeys) + ")";
        }
    }

    @SuppressWarnings("unchecked")
    private int countExactHealthyAccountsForCapability(String capability) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts"))
                    .timeout(Duration.ofSeconds(4))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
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
                            boolean okCap = sm.stream().anyMatch(x -> capability.equalsIgnoreCase(String.valueOf(x)));
                            if (!okCap) continue;
                        }
                        cnt++;
                    }
                    return cnt;
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private int countFreeAccountsForCapability(String capability) {
        return Math.max(1, countExactHealthyAccountsForCapability(capability));
    }

    private int countFreeImageAccounts() {
        return countFreeAccountsForCapability("image");
    }

    private int countFreeVideoAccounts() {
        return countFreeAccountsForCapability("video");
    }

    int countFreeVideoAccounts(String videoProvider) {
        String p = GoogleFlowAccountService.normalizeProvider(videoProvider);
        if ((GoogleFlowAccountService.PROVIDER_FLOW.equals(p) || GoogleFlowAccountService.PROVIDER_VEO.equals(p))
                && googleAccounts != null) {
            int enabled = googleAccounts.countEnabledAccounts(p);
            if (enabled > 0) return enabled;
        }
        return countFreeVideoAccounts();
    }

    @SuppressWarnings("unchecked")
    private void renderSingleKey(
            Path dir, Map<String, Object> comic, Map<String, Object> man, String key,
            String accId, boolean isRedo, String redoNote, boolean keepLayout) throws Exception {
        String style = LocalJson.getString(comic, "visualStyle", "Vietnamese webtoon art");
        String lang = LocalJson.getString(comic, "language", "Vietnamese");
        String defaultAspect = LocalJson.getString(comic, "aspectRatio", "9:16");

        String outRel = sheetRelativePath(key);
        Path outFile = dir.resolve(outRel);

        String prompt;
        String aspect = defaultAspect;
        List<String> refDataUrls = new ArrayList<>();
        List<String> refLabels = new ArrayList<>();

        if (key.contains("@")) {
            String[] parts = key.split("@", 2);
            String ck = parts[0];
            String lk = parts[1];
            Map<String, Object> chars = comic.get("characters") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if (!(chars.get(ck) instanceof Map<?, ?> cmRaw)) {
                throw new IllegalArgumentException("Không tìm thấy nhân vật: " + ck);
            }
            Map<String, Object> cm = (Map<String, Object>) cmRaw;
            String name = LocalJson.getString(cm, "name", ck);
            String app = LocalJson.getString(cm, "appearance", "");
            Map<String, Object> looks = cm.get("looks") instanceof Map<?, ?> lm ? (Map<String, Object>) lm : Map.of();
            String lookDesc = LocalJson.getString(looks, lk, "");
            String fullApp = (app + " " + lookDesc).trim();
            aspect = "16:9";

            List<String> lookKeys = new ArrayList<>();
            looks.keySet().forEach(o -> lookKeys.add(String.valueOf(o)));
            boolean isFirstLook = !lookKeys.isEmpty() && lookKeys.get(0).equals(lk);
            if (!isFirstLook && !lookKeys.isEmpty()) {
                String baseKey = ck + "@" + lookKeys.get(0);
                if (haveAsset(dir, man, baseKey)) {
                    refDataUrls.add(toDataUrl(resolveAssetFile(dir, man, baseKey)));
                    refLabels.add(baseKey);
                    prompt = buildLookSheetPrompt(style, name, fullApp);
                } else {
                    prompt = buildCharacterSheetPrompt(style, name, fullApp);
                }
            } else {
                String vaultImgUrl = LocalJson.getString(cm, "vaultImageUrl", "");
                if (!vaultImgUrl.isEmpty() && characterVault != null) {
                    String dataUrl = characterVault.getImageDataUrlIfLocal(vaultImgUrl);
                    if (!dataUrl.isEmpty()) {
                        refDataUrls.add(dataUrl);
                        refLabels.add("vault:" + ck);
                        prompt = buildLookSheetPrompt(style, name, fullApp);
                    } else {
                        prompt = buildCharacterSheetPrompt(style, name, fullApp);
                    }
                } else {
                    prompt = buildCharacterSheetPrompt(style, name, fullApp);
                }
            }
        } else if (comic.get("locations") instanceof Map<?, ?> locs && locs.containsKey(key)) {
            Map<String, Object> lm = (Map<String, Object>) locs.get(key);
            prompt = buildLocationSheetPrompt(style, LocalJson.getString(lm, "name", key), LocalJson.getString(lm, "description", ""));
            aspect = "16:9";
        } else if (comic.get("props") instanceof Map<?, ?> props && props.containsKey(key)) {
            Map<String, Object> pm = (Map<String, Object>) props.get(key);
            prompt = buildPropSheetPrompt(style, LocalJson.getString(pm, "name", key), LocalJson.getString(pm, "description", ""));
            aspect = "4:3";
        } else {
            Map<String, Object> pg = findPageById(comic, key);
            if (pg == null) throw new IllegalArgumentException("Không tìm thấy trang hoặc sheet: " + key);
            int pgPart = "cover".equals(key) ? 1 : getInt(pg, "part", 1);
            String anchorId = LocalJson.getString(comic, "anchor", "1-01");
            String prevLastPageId = (!"cover".equals(key) && pgPart > 1 && isFirstPageOfPart(comic, key, pgPart))
                    ? findPrevPartLastPageId(comic, pgPart)
                    : "";
            boolean attachAnchor = !"cover".equals(key) && !anchorId.equals(key) && haveAsset(dir, man, anchorId);
            boolean attachPrevLast = !prevLastPageId.isEmpty() && !prevLastPageId.equals(anchorId) && haveAsset(dir, man, prevLastPageId);
            int reservedSlots = (attachAnchor ? 1 : 0) + (attachPrevLast ? 1 : 0);
            int maxEntityRefs = Math.max(1, MAX_REFS_PER_CALL - reservedSlots);

            List<String> pageRefs = new ArrayList<>();
            if (pg.get("refs") instanceof List<?> rl) {
                for (Object o : rl) pageRefs.add(String.valueOf(o));
            }
            List<String> legendParts = new ArrayList<>();
            for (String r : pageRefs) {
                if (refDataUrls.size() >= maxEntityRefs) break;
                if (haveAsset(dir, man, r)) {
                    refDataUrls.add(toDataUrl(resolveAssetFile(dir, man, r)));
                    refLabels.add(r);
                    legendParts.add("image " + refDataUrls.size() + " = " + resolveRefLabel(comic, r));
                }
            }
            if (attachAnchor && refDataUrls.size() < MAX_REFS_PER_CALL) {
                refDataUrls.add(toDataUrl(resolveAssetFile(dir, man, anchorId)));
                refLabels.add(anchorId);
                legendParts.add("image " + refDataUrls.size() + " = an earlier page of THIS comic — match its art style, colors, lettering font and gutters (do NOT copy its content)");
            }
            if (attachPrevLast && !refLabels.contains(prevLastPageId) && refDataUrls.size() < MAX_REFS_PER_CALL) {
                refDataUrls.add(toDataUrl(resolveAssetFile(dir, man, prevLastPageId)));
                refLabels.add(prevLastPageId);
                legendParts.add("image " + refDataUrls.size() + " = final scene of previous Part (" + prevLastPageId + ") — continue lighting, mood, costumes and scene flow naturally from this ending");
            }
            boolean textlessPages = Boolean.TRUE.equals(comic.get("textlessPages"));
            prompt = buildPagePrompt(style, lang, defaultAspect, pg, String.join("; ", legendParts), textlessPages);
        }

        boolean hasExistingDraft = isRedo && Files.isRegularFile(outFile);
        if (hasExistingDraft && keepLayout && refDataUrls.size() < MAX_REFS_PER_CALL) {
            refDataUrls.add(toDataUrl(outFile));
            refLabels.add(key + " (draft)");
            prompt += "\nReference image #" + refDataUrls.size()
                    + " is the PREVIOUS DRAFT of this same asset/page — keep overall layout, character placement, and composition while applying the requested corrections.";
        }
        if (redoNote != null && !redoNote.isBlank()) {
            prompt += "\nREVISION INSTRUCTIONS (PRIORITY FIX): " + redoNote.trim();
        }

        // Chuc nang tao anh chay truc tiep (khong dung proxy) qua cac tai khoan dang ranh
        routeCapability("image", accId, "");
        byte[] imgBytes = ComicRenderer.normalizeToPngBytes(callMuseImageBytes(prompt, aspect, refDataUrls, accId));
        Files.createDirectories(outFile.getParent());
        String prevRel = "";
        if (Files.isRegularFile(outFile)) {
            prevRel = outRel.replaceAll("\\.png$", "") + "_prev.png";
            try {
                Files.copy(outFile, dir.resolve(prevRel), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                prevRel = "";
            }
        }
        Files.write(outFile, imgBytes);

        synchronized (projectLock) {
            Map<String, Object> freshMan = loadManifest(dir);
            Map<String, Object> entry = freshMan.get(key) instanceof Map<?, ?> m
                    ? new LinkedHashMap<>((Map<String, Object>) m)
                    : new LinkedHashMap<>();
            entry.put("path", outRel);
            if (!prevRel.isEmpty()) entry.put("prevPath", prevRel);
            entry.put("refsUsed", refLabels);
            entry.remove("failed");
            entry.remove("lastError");
            int prevRedo = getInt(entry, "redoCount", 0);
            entry.put("redoCount", isRedo ? prevRedo + 1 : prevRedo);
            entry.put("updatedAt", System.currentTimeMillis());
            freshMan.put(key, entry);
            writeJsonFile(dir.resolve("img").resolve("manifest.json"), freshMan);
            man.put(key, entry);
        }
    }

    public Map<String, Object> uploadAsset(String projectId, String key, String dataUrl) throws IOException {
        if (key == null || key.isBlank() || dataUrl == null || dataUrl.isBlank()) {
            throw new IllegalArgumentException("Thiếu key hoặc dữ liệu ảnh.");
        }
        Path dir = resolveProjectDir(projectId);
        byte[] bytes = decodeImageDataUrlToPngBytes(dataUrl);
        String outRel = sheetRelativePath(key);
        Path outFile = dir.resolve(outRel);
        Files.createDirectories(outFile.getParent());
        Files.write(outFile, bytes);

        synchronized (projectLock) {
            Map<String, Object> man = loadManifest(dir);
            Map<String, Object> entry = man.get(key) instanceof Map<?, ?> m
                    ? new LinkedHashMap<>((Map<String, Object>) m)
                    : new LinkedHashMap<>();
            entry.put("path", outRel);
            entry.put("uploaded", true);
            entry.remove("failed");
            entry.remove("lastError");
            entry.put("updatedAt", System.currentTimeMillis());
            man.put(key, entry);
            writeJsonFile(dir.resolve("img").resolve("manifest.json"), man);
        }
        notifyChanged();
        return getProject(projectId);
    }

    private static byte[] decodeImageDataUrlToPngBytes(String dataUrl) {
        String b64 = dataUrl.trim();
        int comma = b64.indexOf(',');
        if (b64.startsWith("data:") && comma > 0) {
            b64 = b64.substring(comma + 1).trim();
        }
        return ComicRenderer.normalizeToPngBytes(Base64.getDecoder().decode(b64));
    }

    private static String sheetRelativePath(String key) {
        return "img/" + key.replace("@", "_").replaceAll("[^a-zA-Z0-9_.-]", "_") + ".png";
    }

    public static String normalizeSheetCategory(String raw) {
        if (raw == null || raw.isBlank()) return "Người";
        String low = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (low.contains("cảnh") || low.contains("canh") || low.contains("bối") || low.contains("boi")
                || low.contains("loc") || low.contains("scene") || low.equals("bg") || low.contains("background")) {
            return "Cảnh";
        }
        if (low.contains("động vật") || low.contains("dong vat") || low.contains("con vật") || low.contains("con vat")
                || low.contains("thú") || low.contains("thu") || low.contains("animal") || low.contains("pet")) {
            return "Con vật";
        }
        if (low.contains("vật") || low.contains("vat") || low.contains("đồ") || low.contains("do")
                || low.contains("đạo cụ") || low.contains("dao cu") || low.contains("prop")
                || low.contains("item") || low.contains("object") || low.contains("weapon")) {
            return "Vật";
        }
        if (low.contains("khác") || low.contains("khac") || low.contains("other") || low.contains("misc")) {
            return "Khác";
        }
        return "Người";
    }

    private static String toVaultCategory(String comicCategory) {
        return switch (normalizeSheetCategory(comicCategory)) {
            case "Vật" -> "Đồ vật";
            case "Cảnh" -> "Bối cảnh";
            case "Con vật" -> "Con vật";
            case "Khác" -> "Khác";
            default -> "Nhân vật";
        };
    }

    private static String uniqueSheetSlug(
            String baseSlug,
            Map<String, Object> primary,
            Map<String, Object> secA,
            Map<String, Object> secB) {
        String candidate = baseSlug;
        int n = 2;
        while (primary.containsKey(candidate) || secA.containsKey(candidate) || secB.containsKey(candidate)) {
            candidate = baseSlug + "_" + n++;
        }
        return candidate;
    }

    private record PreparedBatchItem(
            String name,
            String baseSlug,
            String targetKey,
            String look,
            String category,
            int part,
            String description,
            boolean saveToVault,
            byte[] pngBytes
    ) {}

    private record AddedSheetRef(
            String key,
            String name,
            String slug,
            String category,
            int part
    ) {}

    @SuppressWarnings("unchecked")
    public Map<String, Object> batchAddSheets(String projectId, Map<String, Object> body) throws IOException {
        Object rawItemsObj = body.get("items");
        if (!(rawItemsObj instanceof List<?> rawItems) || rawItems.isEmpty()) {
            throw new IllegalArgumentException("Danh sách ảnh thêm mới đang trống.");
        }
        int defaultPart = Math.max(0, getInt(body, "defaultPart", 1));
        String defaultCategory = normalizeSheetCategory(LocalJson.getString(body, "defaultCategory", "Người"));
        boolean globalSaveVault = Boolean.TRUE.equals(body.get("saveToVault"));
        boolean autoAttachRefs = !Boolean.FALSE.equals(body.get("autoAttachRefs"));

        List<PreparedBatchItem> prepared = new ArrayList<>();
        for (int i = 0; i < rawItems.size(); i++) {
            if (!(rawItems.get(i) instanceof Map<?, ?> m)) continue;
            Map<String, Object> item = (Map<String, Object>) m;
            String dataUrl = LocalJson.getString(item, "dataUrl", "").trim();
            if (dataUrl.isEmpty()) continue;

            String name = LocalJson.getString(item, "name", "").trim();
            String rawKey = LocalJson.getString(item, "key", "").trim();
            if (name.isEmpty()) name = !rawKey.isEmpty() ? rawKey : ("Ảnh #" + (i + 1));
            String slug = slugKey(!rawKey.isEmpty() ? rawKey : name, "sheet_" + (i + 1));
            String targetKey = LocalJson.getString(item, "targetKey", "").trim();
            String look = slugKey(LocalJson.getString(item, "look", "default"), "default");
            String category = normalizeSheetCategory(LocalJson.getString(item, "category", defaultCategory));
            int part = item.containsKey("part") ? Math.max(0, getInt(item, "part", defaultPart)) : defaultPart;
            String description = LocalJson.getString(item, "description", "").trim();
            boolean itemSaveVault = item.containsKey("saveToVault")
                    ? Boolean.TRUE.equals(item.get("saveToVault"))
                    : globalSaveVault;
            byte[] pngBytes = decodeImageDataUrlToPngBytes(dataUrl);
            prepared.add(new PreparedBatchItem(name, slug, targetKey, look, category, part, description, itemSaveVault, pngBytes));
        }
        if (prepared.isEmpty()) {
            throw new IllegalArgumentException("Không có ảnh hợp lệ nào để lưu.");
        }

        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án truyện: " + projectId);
        }

        List<AddedSheetRef> addedRefs = new ArrayList<>();
        List<PreparedBatchItem> vaultSyncItems = new ArrayList<>();
        List<String> vaultSyncKeys = new ArrayList<>();

        synchronized (projectLock) {
            Map<String, Object> comic = readJsonObject(comicFile);
            Map<String, Object> man = loadManifest(dir);

            Map<String, Object> chars = comic.get("characters") instanceof Map<?, ?> cm
                    ? new LinkedHashMap<>((Map<String, Object>) cm)
                    : new LinkedHashMap<>();
            Map<String, Object> locs = comic.get("locations") instanceof Map<?, ?> lm
                    ? new LinkedHashMap<>((Map<String, Object>) lm)
                    : new LinkedHashMap<>();
            Map<String, Object> props = comic.get("props") instanceof Map<?, ?> pm
                    ? new LinkedHashMap<>((Map<String, Object>) pm)
                    : new LinkedHashMap<>();

            long now = System.currentTimeMillis();
            for (PreparedBatchItem item : prepared) {
                String resolvedKey = resolveOrInsertBatchSheet(item, chars, locs, props);
                String outRel = sheetRelativePath(resolvedKey);
                Path outFile = dir.resolve(outRel);
                Files.createDirectories(outFile.getParent());
                Files.write(outFile, item.pngBytes());

                Map<String, Object> manEntry = man.get(resolvedKey) instanceof Map<?, ?> me
                        ? new LinkedHashMap<>((Map<String, Object>) me)
                        : new LinkedHashMap<>();
                manEntry.put("path", outRel);
                manEntry.put("uploaded", true);
                manEntry.put("category", item.category());
                manEntry.put("part", item.part());
                manEntry.put("updatedAt", now);
                man.put(resolvedKey, manEntry);

                String refSlug = resolvedKey.contains("@") ? resolvedKey.substring(0, resolvedKey.indexOf('@')) : resolvedKey;
                addedRefs.add(new AddedSheetRef(resolvedKey, item.name(), refSlug, item.category(), item.part()));
                if (item.saveToVault()) {
                    vaultSyncItems.add(item);
                    vaultSyncKeys.add(resolvedKey);
                }
            }

            comic.put("characters", chars);
            comic.put("locations", locs);
            comic.put("props", props);
            if (autoAttachRefs) {
                attachBatchRefsToChapterPages(comic, addedRefs);
            }
            comic.put("updatedAt", now);
            writeJsonFile(comicFile, comic);
            writeJsonFile(dir.resolve("img").resolve("manifest.json"), man);
        }

        int vaultSaved = 0;
        if (characterVault != null && !vaultSyncItems.isEmpty()) {
            Map<String, String> vaultLinkedTags = new LinkedHashMap<>();
            Map<String, String> vaultLinkedUrls = new LinkedHashMap<>();
            for (int i = 0; i < vaultSyncItems.size(); i++) {
                PreparedBatchItem item = vaultSyncItems.get(i);
                String key = vaultSyncKeys.get(i);
                try {
                    String b64Url = "data:image/png;base64," + Base64.getEncoder().encodeToString(item.pngBytes());
                    Map<String, Object> vr = characterVault.upsert(Map.of(
                            "name", item.name(),
                            "tag", "@" + item.baseSlug(),
                            "category", toVaultCategory(item.category()),
                            "group", "Truyện tranh",
                            "description", item.description().isEmpty()
                                    ? ("Sheet " + item.category() + ": " + item.name())
                                    : item.description(),
                            "imageData", b64Url
                    ));
                    if (vr.get("character") instanceof Map<?, ?> vc) {
                        vaultLinkedTags.put(key, LocalJson.getString((Map<String, Object>) vc, "tag", "@" + item.baseSlug()));
                        vaultLinkedUrls.put(key, LocalJson.getString((Map<String, Object>) vc, "imageUrl", ""));
                    }
                    vaultSaved++;
                } catch (Exception ignored) {
                }
            }
            if (!vaultLinkedTags.isEmpty()) {
                synchronized (projectLock) {
                    Map<String, Object> comic = readJsonObject(comicFile);
                    linkBatchVaultMetadata(comic, vaultLinkedTags, vaultLinkedUrls);
                    writeJsonFile(comicFile, comic);
                }
            }
        }

        notifyChanged();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("addedCount", addedRefs.size());
        res.put("addedKeys", addedRefs.stream().map(AddedSheetRef::key).toList());
        res.put("vaultSavedCount", vaultSaved);
        res.put("project", getProject(projectId));
        return res;
    }

    @SuppressWarnings("unchecked")
    private String resolveOrInsertBatchSheet(
            PreparedBatchItem item,
            Map<String, Object> chars,
            Map<String, Object> locs,
            Map<String, Object> props) {
        String tk = item.targetKey();
        if (!tk.isEmpty()) {
            if (tk.contains("@")) {
                String[] sp = tk.split("@", 2);
                String ck = slugKey(sp[0], "char");
                String lk = slugKey(sp[1], "default");
                Map<String, Object> cm = chars.get(ck) instanceof Map<?, ?> m
                        ? new LinkedHashMap<>((Map<String, Object>) m)
                        : new LinkedHashMap<>();
                cm.putIfAbsent("name", item.name());
                cm.put("category", item.category());
                mergeSheetPartMetadata(cm, item.part());
                Map<String, Object> looks = cm.get("looks") instanceof Map<?, ?> lm
                        ? new LinkedHashMap<>((Map<String, Object>) lm)
                        : new LinkedHashMap<>();
                if (!item.description().isEmpty() || !looks.containsKey(lk)) {
                    looks.put(lk, item.description().isEmpty()
                            ? ("Visual design sheet for " + item.name())
                            : item.description());
                }
                if (!item.description().isEmpty() && !cm.containsKey("appearance")) {
                    cm.put("appearance", item.description());
                }
                cm.put("looks", looks);
                chars.put(ck, cm);
                return ck + "@" + lk;
            }
            if (locs.get(tk) instanceof Map<?, ?> m) {
                Map<String, Object> lm = new LinkedHashMap<>((Map<String, Object>) m);
                lm.put("category", item.category());
                mergeSheetPartMetadata(lm, item.part());
                if (!item.description().isEmpty()) lm.put("description", item.description());
                locs.put(tk, lm);
                return tk;
            }
            if (props.get(tk) instanceof Map<?, ?> m) {
                Map<String, Object> pm = new LinkedHashMap<>((Map<String, Object>) m);
                pm.put("category", item.category());
                mergeSheetPartMetadata(pm, item.part());
                if (!item.description().isEmpty()) pm.put("description", item.description());
                props.put(tk, pm);
                return tk;
            }
        }

        String cat = item.category();
        String desc = item.description().isEmpty()
                ? ("Consistent " + cat.toLowerCase(java.util.Locale.ROOT) + " visual reference for " + item.name())
                : item.description();
        if ("Vật".equals(cat)) {
            String pk = uniqueSheetSlug(item.baseSlug(), props, locs, chars);
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("name", item.name());
            pm.put("description", desc);
            pm.put("category", "Vật");
            mergeSheetPartMetadata(pm, item.part());
            props.put(pk, pm);
            return pk;
        }
        if ("Cảnh".equals(cat)) {
            String lk = uniqueSheetSlug(item.baseSlug(), locs, props, chars);
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("name", item.name());
            lm.put("description", desc);
            lm.put("category", "Cảnh");
            mergeSheetPartMetadata(lm, item.part());
            locs.put(lk, lm);
            return lk;
        }

        String ck = uniqueSheetSlug(item.baseSlug(), chars, locs, props);
        Map<String, Object> cm = new LinkedHashMap<>();
        cm.put("name", item.name());
        cm.put("appearance", desc);
        cm.put("category", cat);
        mergeSheetPartMetadata(cm, item.part());
        Map<String, Object> looks = new LinkedHashMap<>();
        looks.put(item.look(), desc);
        cm.put("looks", looks);
        chars.put(ck, cm);
        return ck + "@" + item.look();
    }

    @SuppressWarnings("unchecked")
    private static void mergeSheetPartMetadata(Map<String, Object> entry, int part) {
        if (part <= 0) {
            if (!entry.containsKey("part")) entry.put("part", 0);
            return;
        }
        int existing = getInt(entry, "part", 0);
        if (existing <= 0) {
            entry.put("part", part);
        }
        Set<Integer> parts = new LinkedHashSet<>();
        if (existing > 0) parts.add(existing);
        if (entry.get("parts") instanceof List<?> pl) {
            for (Object o : pl) {
                if (o instanceof Number n && n.intValue() > 0) parts.add(n.intValue());
            }
        }
        parts.add(part);
        entry.put("parts", new ArrayList<>(parts));
    }

    @SuppressWarnings("unchecked")
    private static void attachBatchRefsToChapterPages(Map<String, Object> comic, List<AddedSheetRef> addedRefs) {
        if (!(comic.get("pages") instanceof List<?> rawPages) || addedRefs.isEmpty()) return;
        int maxRefs = Math.max(1, MAX_REFS_PER_CALL - 1);
        for (int pass = 0; pass < 2; pass++) {
            for (Object o : rawPages) {
                if (!(o instanceof Map<?, ?>)) continue;
                Map<String, Object> pg = (Map<String, Object>) o;
                String pid = LocalJson.getString(pg, "id", "");
                boolean isCover = "cover".equals(pid);
                int pgPart = isCover ? 1 : getInt(pg, "part", 1);

                StringBuilder textBuf = new StringBuilder();
                if (pg.get("panels") instanceof List<?> panels) {
                    for (Object pItem : panels) textBuf.append(' ').append(String.valueOf(pItem));
                }
                textBuf.append(' ').append(LocalJson.getString(pg, "p", ""));
                String pageText = textBuf.toString().toLowerCase(java.util.Locale.ROOT);

                List<String> refs = new ArrayList<>();
                if (pg.get("refs") instanceof List<?> rl) {
                    for (Object r : rl) {
                        String s = String.valueOf(r).trim();
                        if (!s.isEmpty() && !refs.contains(s)) refs.add(s);
                    }
                }

                for (AddedSheetRef added : addedRefs) {
                    if (refs.size() >= maxRefs) break;
                    if (refs.contains(added.key())) continue;
                    boolean partMatch = added.part() == 0 || added.part() == pgPart;
                    if (!partMatch) continue;

                    String nLow = added.name().toLowerCase(java.util.Locale.ROOT);
                    String sLow = added.slug().toLowerCase(java.util.Locale.ROOT);
                    boolean mentioned = (!nLow.isEmpty() && pageText.contains(nLow))
                            || (!sLow.isEmpty() && pageText.contains(sLow));
                    if (pass == 0) {
                        if (mentioned) refs.add(added.key());
                    } else if (added.part() > 0 && !isCover) {
                        refs.add(added.key());
                    }
                }
                pg.put("refs", refs);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void linkBatchVaultMetadata(
            Map<String, Object> comic,
            Map<String, String> tagsByKey,
            Map<String, String> urlsByKey) {
        for (var e : tagsByKey.entrySet()) {
            String key = e.getKey();
            String vTag = e.getValue();
            String vUrl = urlsByKey.getOrDefault(key, "");
            if (key.contains("@")) {
                String ck = key.substring(0, key.indexOf('@'));
                if (comic.get("characters") instanceof Map<?, ?> chars && chars.get(ck) instanceof Map<?, ?> cm) {
                    ((Map<String, Object>) cm).put("vaultTag", vTag);
                    if (!vUrl.isEmpty()) ((Map<String, Object>) cm).put("vaultImageUrl", vUrl);
                }
            } else if (comic.get("locations") instanceof Map<?, ?> locs && locs.get(key) instanceof Map<?, ?> lm) {
                ((Map<String, Object>) lm).put("vaultTag", vTag);
                if (!vUrl.isEmpty()) ((Map<String, Object>) lm).put("vaultImageUrl", vUrl);
            } else if (comic.get("props") instanceof Map<?, ?> props && props.get(key) instanceof Map<?, ?> pm) {
                ((Map<String, Object>) pm).put("vaultTag", vTag);
                if (!vUrl.isEmpty()) ((Map<String, Object>) pm).put("vaultImageUrl", vUrl);
            }
        }
    }

    // ==================== STEP 4: PROOFREAD, CARDS & EXPORT ====================

    @SuppressWarnings("unchecked")
    public Map<String, Object> proofProject(String projectId, List<String> pageIds) throws IOException {
        return proofProject(projectId, pageIds, 0);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> proofProject(String projectId, List<String> pageIds, int partFilter) throws IOException {
        Path dir = resolveProjectDir(projectId);
        Map<String, Object> comic = readJsonObject(dir.resolve("comic.json"));
        Map<String, Object> man = loadManifest(dir);
        Path proofDir = dir.resolve("proof");
        Files.createDirectories(proofDir);

        Map<String, Object> existingChecklist = Files.isRegularFile(proofDir.resolve("checklist.json"))
                ? readJsonObject(proofDir.resolve("checklist.json"))
                : new LinkedHashMap<>();
        Map<String, Object> pagesProof = existingChecklist.get("pages") instanceof Map<?, ?> pm
                ? new LinkedHashMap<>((Map<String, Object>) pm)
                : new LinkedHashMap<>();

        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> pg = (Map<String, Object>) pm;
                String pid = LocalJson.getString(pg, "id", "");
                int pNum = "cover".equals(pid) ? 1 : getInt(pg, "part", 1);
                if (partFilter > 0 && pNum != partFilter) continue;
                if (pageIds != null && !pageIds.isEmpty() && !pageIds.contains(pid)) continue;
                if (!haveAsset(dir, man, pid)) continue;

                Path imgPath = resolveAssetFile(dir, man, pid);
                String layout = LocalJson.getString(pg, "layout", "1-2");
                List<?> rawPanels = pg.get("panels") instanceof List<?> pl ? pl : List.of();
                List<Map<String, Object>> crops = ComicRenderer.detectAndCropPanels(
                        imgPath, proofDir, pid, layout, Math.max(1, rawPanels.size()));

                for (int i = 0; i < crops.size(); i++) {
                    Map<String, Object> c = crops.get(i);
                    String rel = LocalJson.getString(c, "cropRel", "");
                    c.put("cropUrl", "/comic-media/" + projectId + "/" + rel + "?t=" + System.currentTimeMillis());
                    String panelPrompt = i < rawPanels.size() ? String.valueOf(rawPanels.get(i)) : LocalJson.getString(pg, "p", "");
                    c.put("panelPrompt", panelPrompt);
                    c.put("expectedTexts", extractQuotedTexts(panelPrompt));
                }
                pagesProof.put(pid, Map.of("pageId", pid, "layout", layout, "panels", crops));
            }
        }

        Map<String, Object> checklist = new LinkedHashMap<>();
        checklist.put("updatedAt", System.currentTimeMillis());
        checklist.put("pages", pagesProof);
        writeJsonFile(proofDir.resolve("checklist.json"), checklist);
        notifyChanged();
        return Map.of("ok", true, "proof", checklist);
    }

    public Map<String, Object> buildCards(String projectId) throws IOException {
        Path dir = resolveProjectDir(projectId);
        Map<String, Object> comic = readJsonObject(dir.resolve("comic.json"));
        Map<String, Object> man = loadManifest(dir);

        Map<String, Path> assetFiles = new LinkedHashMap<>();
        for (String key : man.keySet()) {
            Path p = resolveAssetFile(dir, man, key);
            if (p != null && Files.isRegularFile(p)) assetFiles.put(key, p);
        }

        Map<String, Path> createdCards = ComicRenderer.renderCards(comic, dir.resolve("img"), assetFiles);
        synchronized (projectLock) {
            Map<String, Object> freshMan = loadManifest(dir);
            for (var e : createdCards.entrySet()) {
                String rel = dir.relativize(e.getValue()).toString().replace("\\", "/");
                freshMan.put(e.getKey(), Map.of("path", rel, "updatedAt", System.currentTimeMillis()));
            }
            writeJsonFile(dir.resolve("img").resolve("manifest.json"), freshMan);
        }
        notifyChanged();
        return Map.of("ok", true, "cardsCount", createdCards.size(), "project", getProject(projectId));
    }

    @SuppressWarnings("unchecked")
    public ExportResult exportProject(String projectId, String format, int partFilter) throws IOException {
        Path dir = resolveProjectDir(projectId);
        Map<String, Object> comic = readJsonObject(dir.resolve("comic.json"));
        Map<String, Object> man = loadManifest(dir);

        // Tu sinh/cap nhat Cards neu co parts ma chua du card cho tat ca cac phan
        if (comic.get("parts") instanceof Map<?, ?> parts && !parts.isEmpty()) {
            boolean needCards = false;
            for (Object pk : parts.keySet()) {
                String pks = String.valueOf(pk);
                if (!haveAsset(dir, man, "card_cover_" + pks) || !haveAsset(dir, man, "card_end_" + pks)) {
                    needCards = true;
                    break;
                }
            }
            if (needCards) {
                try {
                    buildCards(projectId);
                    man = loadManifest(dir);
                } catch (Exception ignored) {
                }
            }
        }

        String safeTitle = slugKey(LocalJson.getString(comic, "title", "comic"), "comic");
        Path outDir = dir.resolve("out");
        Files.createDirectories(outDir);

        Map<Integer, List<Path>> partImages = new LinkedHashMap<>();
        List<Path> orderedAll = new ArrayList<>();
        if (haveAsset(dir, man, "cover")) orderedAll.add(resolveAssetFile(dir, man, "cover"));

        Map<Integer, List<Map<String, Object>>> pagesByPart = new LinkedHashMap<>();
        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (!(o instanceof Map<?, ?> raw)) continue;
                Map<String, Object> pg = (Map<String, Object>) raw;
                String pid = LocalJson.getString(pg, "id", "");
                if ("cover".equals(pid)) continue;
                int pNum = getInt(pg, "part", 1);
                pagesByPart.computeIfAbsent(pNum, k -> new ArrayList<>()).add(pg);
            }
        }

        List<Integer> partNums = new ArrayList<>(pagesByPart.keySet());
        if (comic.get("parts") instanceof Map<?, ?> partsMap) {
            for (Object pk : partsMap.keySet()) {
                try {
                    int pn = Integer.parseInt(String.valueOf(pk));
                    if (!partNums.contains(pn)) partNums.add(pn);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        partNums.sort(Integer::compareTo);

        for (int pn : partNums) {
            List<Path> list = new ArrayList<>();
            if (haveAsset(dir, man, "card_cover_" + pn)) list.add(resolveAssetFile(dir, man, "card_cover_" + pn));
            else if (pn == 1 && haveAsset(dir, man, "cover")) list.add(resolveAssetFile(dir, man, "cover"));
            if (pn > 1 && haveAsset(dir, man, "card_recap_" + pn)) list.add(resolveAssetFile(dir, man, "card_recap_" + pn));
            for (Map<String, Object> pg : pagesByPart.getOrDefault(pn, List.of())) {
                String pid = LocalJson.getString(pg, "id", "");
                if (haveAsset(dir, man, pid)) list.add(resolveAssetFile(dir, man, pid));
            }
            if (haveAsset(dir, man, "card_end_" + pn)) list.add(resolveAssetFile(dir, man, "card_end_" + pn));
            if (!list.isEmpty()) {
                partImages.put(pn, list);
                if (pn == 1 && haveAsset(dir, man, "card_cover_1") && orderedAll.contains(resolveAssetFile(dir, man, "cover"))) {
                    // Tranh trung card_cover_1 voi cover neu muon giu gon
                }
                orderedAll.addAll(list);
            }
        }
        if (orderedAll.isEmpty() && comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (o instanceof Map<?, ?> pm) {
                    String pid = LocalJson.getString((Map<String, Object>) pm, "id", "");
                    if (haveAsset(dir, man, pid)) orderedAll.add(resolveAssetFile(dir, man, pid));
                }
            }
        }
        if (orderedAll.isEmpty()) {
            throw new IllegalStateException("Chưa có ảnh trang nào để xuất bản.");
        }

        String fmt = format == null ? "zip" : format.trim().toLowerCase();
        List<Path> scopedList = orderedAll;
        String suffix = "";
        if (partFilter > 0) {
            List<Path> partOnly = partImages.get(partFilter);
            if (partOnly == null || partOnly.isEmpty()) {
                throw new IllegalStateException("Phần " + partFilter + " chưa có trang ảnh nào để xuất bản.");
            }
            scopedList = partOnly;
            suffix = "_part_" + partFilter;
        }
        if ("strip".equals(fmt)) {
            Path outStrip = outDir.resolve(safeTitle + suffix + "_strip.png");
            ComicRenderer.exportLongStripPng(scopedList, 1080, outStrip);
            return new ExportResult(safeTitle + suffix + "_strip.png", "image/png", Files.readAllBytes(outStrip));
        }
        if ("pdf".equals(fmt)) {
            Path outPdf = outDir.resolve(safeTitle + suffix + ".pdf");
            ComicRenderer.exportPdf(scopedList, outPdf);
            return new ExportResult(safeTitle + suffix + ".pdf", "application/pdf", Files.readAllBytes(outPdf));
        }
        if ("cbz".equals(fmt)) {
            Path outCbz = outDir.resolve(safeTitle + suffix + ".cbz");
            ComicRenderer.exportCbz(scopedList, outCbz);
            return new ExportResult(safeTitle + suffix + ".cbz", "application/vnd.comicbook+zip", Files.readAllBytes(outCbz));
        }
        if (partFilter > 0) {
            Path outZip = outDir.resolve(safeTitle + suffix + ".zip");
            ComicRenderer.exportSinglePartZip(partFilter, scopedList, outZip);
            return new ExportResult(safeTitle + suffix + ".zip", "application/zip", Files.readAllBytes(outZip));
        }
        Path outZip = outDir.resolve(safeTitle + "_all_parts.zip");
        ComicRenderer.exportPartsZip(partImages, outZip);
        return new ExportResult(safeTitle + "_all_parts.zip", "application/zip", Files.readAllBytes(outZip));
    }

    public record ExportResult(String filename, String contentType, byte[] bytes) {
    }

    // ==================== WIZARD UPGRADES: IDEA, SHEET CRUD, ANCHOR, OCR & MOTION VIDEO ====================

    public Map<String, Object> suggestIdea(Map<String, Object> body) throws Exception {
        String title = body != null ? LocalJson.getString(body, "title", "").trim() : "";
        String styleLabel = body != null ? LocalJson.getString(body, "styleLabel", "").trim() : "";
        String visualStyle = body != null ? LocalJson.getString(body, "visualStyle", "").trim() : "";
        String accId = body != null ? LocalJson.getString(body, "account_id", "").trim() : "";
        String prxId = body != null ? LocalJson.getString(body, "proxy_id", "").trim() : "";

        String sys = "Bạn là Biên kịch Truyện Tranh chuyên nghiệp. Hãy trả về DUY NHẤT JSON hợp lệ (không markdown): "
                + "{\"suggestedTitle\": \"Tên truyện ngắn gọn ấn tượng\", \"suggestedStory\": \"Tóm tắt cốt truyện mở đầu cao trào gồm 3-5 câu tiếng Việt giàu hình ảnh, có nhân vật chính, xung đột và hook cuối\"}";
        String usr = "Hãy nghĩ 1 ý tưởng truyện tranh thật cuốn theo thông tin sau:\n"
                + (title.isEmpty() ? "" : ("- Tiêu đề gợi ý: " + title + "\n"))
                + (styleLabel.isEmpty() ? "" : ("- Thể loại: " + styleLabel + "\n"))
                + (visualStyle.isEmpty() ? "" : ("- Định hướng hình ảnh: " + visualStyle + "\n"))
                + "Viết bằng tiếng Việt tự nhiên, dễ chuyển thành các cảnh có thoại ngắn.";

        routeCapability("chat", accId, prxId);
        String reply = callMuseChat(Map.of(
                "model", "muse-spark",
                "stream", false,
                "temperature", 0.85,
                "messages", List.of(
                        Map.of("role", "system", "content", sys),
                        Map.of("role", "user", "content", usr)
                )
        ));
        String sugTitle = title.isEmpty() ? "Bí Ẩn Đêm Mưa" : title;
        String sugStory = reply.trim();
        try {
            Map<String, Object> parsed = parseJsonFromAssistant(reply);
            String t = LocalJson.getString(parsed, "suggestedTitle", "").trim();
            String s = LocalJson.getString(parsed, "suggestedStory", "").trim();
            if (!t.isEmpty()) sugTitle = t;
            if (!s.isEmpty()) sugStory = s;
        } catch (Exception ignored) {
        }
        return Map.of("ok", true, "suggestedTitle", sugTitle, "suggestedStory", sugStory);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> updateSheetMeta(String projectId, Map<String, Object> body) throws IOException {
        String key = LocalJson.getString(body, "key", "").trim();
        if (key.isEmpty()) throw new IllegalArgumentException("Thiếu key sheet.");
        String mode = LocalJson.getString(body, "mode", "update").trim();
        String name = LocalJson.getString(body, "name", "").trim();
        String desc = LocalJson.getString(body, "description", "").trim();
        String rawCat = LocalJson.getString(body, "category", "").trim();
        boolean hasPart = body.containsKey("part");
        int partVal = hasPart ? Math.max(0, getInt(body, "part", 0)) : -1;

        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);

        String targetKeyOut = key;
        synchronized (projectLock) {
            Map<String, Object> comic = readJsonObject(comicFile);
            Map<String, Object> chars = comic.get("characters") instanceof Map<?, ?> cm
                    ? new LinkedHashMap<>((Map<String, Object>) cm)
                    : new LinkedHashMap<>();
            Map<String, Object> locs = comic.get("locations") instanceof Map<?, ?> lm
                    ? new LinkedHashMap<>((Map<String, Object>) lm)
                    : new LinkedHashMap<>();
            Map<String, Object> props = comic.get("props") instanceof Map<?, ?> pm
                    ? new LinkedHashMap<>((Map<String, Object>) pm)
                    : new LinkedHashMap<>();

            if ("add_look".equalsIgnoreCase(mode)) {
                String ck = key.contains("@") ? key.substring(0, key.indexOf('@')) : key;
                String lookKey = slugKey(LocalJson.getString(body, "lookKey", ""), "look");
                if (!(chars.get(ck) instanceof Map<?, ?> rawC)) {
                    throw new IllegalArgumentException("Không tìm thấy nhân vật: " + ck);
                }
                Map<String, Object> ch = new LinkedHashMap<>((Map<String, Object>) rawC);
                Map<String, Object> looks = ch.get("looks") instanceof Map<?, ?> lm
                        ? new LinkedHashMap<>((Map<String, Object>) lm)
                        : new LinkedHashMap<>();
                looks.put(lookKey, desc.isEmpty() ? "OUTFIT: Consistent alternate outfit." : desc);
                ch.put("looks", looks);
                if (hasPart && partVal > 0) mergeSheetPartMetadata(ch, partVal);
                chars.put(ck, ch);
                comic.put("characters", chars);
                targetKeyOut = ck + "@" + lookKey;
            } else if (key.contains("@")) {
                String[] sp = key.split("@", 2);
                String ck = sp[0];
                String lk = sp[1];
                if (!(chars.get(ck) instanceof Map<?, ?> rawC)) {
                    throw new IllegalArgumentException("Không tìm thấy sheet nhân vật: " + key);
                }
                Map<String, Object> ch = new LinkedHashMap<>((Map<String, Object>) rawC);
                if (!name.isEmpty()) ch.put("name", name);
                if (!rawCat.isEmpty()) ch.put("category", normalizeSheetCategory(rawCat));
                if (hasPart) setExplicitSheetPart(ch, partVal);
                Map<String, Object> looks = ch.get("looks") instanceof Map<?, ?> lm
                        ? new LinkedHashMap<>((Map<String, Object>) lm)
                        : new LinkedHashMap<>();
                if (!desc.isEmpty()) looks.put(lk, desc);
                ch.put("looks", looks);
                chars.put(ck, ch);
                comic.put("characters", chars);
            } else if (locs.get(key) instanceof Map<?, ?> rawL) {
                Map<String, Object> loc = new LinkedHashMap<>((Map<String, Object>) rawL);
                if (!name.isEmpty()) loc.put("name", name);
                if (!desc.isEmpty()) loc.put("description", desc);
                if (!rawCat.isEmpty()) loc.put("category", normalizeSheetCategory(rawCat));
                if (hasPart) setExplicitSheetPart(loc, partVal);
                locs.put(key, loc);
                comic.put("locations", locs);
            } else if (props.get(key) instanceof Map<?, ?> rawP) {
                Map<String, Object> prop = new LinkedHashMap<>((Map<String, Object>) rawP);
                if (!name.isEmpty()) prop.put("name", name);
                if (!desc.isEmpty()) prop.put("description", desc);
                if (!rawCat.isEmpty()) prop.put("category", normalizeSheetCategory(rawCat));
                if (hasPart) setExplicitSheetPart(prop, partVal);
                props.put(key, prop);
                comic.put("props", props);
            } else {
                throw new IllegalArgumentException("Không tìm thấy sheet: " + key);
            }

            comic.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(comicFile, comic);

            Map<String, Object> man = loadManifest(dir);
            if (man.get(targetKeyOut) instanceof Map<?, ?> me) {
                Map<String, Object> manEntry = new LinkedHashMap<>((Map<String, Object>) me);
                if (!rawCat.isEmpty()) manEntry.put("category", normalizeSheetCategory(rawCat));
                if (hasPart) manEntry.put("part", partVal);
                man.put(targetKeyOut, manEntry);
                writeJsonFile(dir.resolve("img").resolve("manifest.json"), man);
            }
        }
        notifyChanged();
        return Map.of("ok", true, "key", targetKeyOut, "project", getProject(projectId));
    }

    private static void setExplicitSheetPart(Map<String, Object> entry, int partVal) {
        if (partVal <= 0) {
            entry.put("part", 0);
            entry.remove("parts");
        } else {
            entry.put("part", partVal);
            entry.put("parts", new ArrayList<>(List.of(partVal)));
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> deleteSheet(String projectId, String key) throws IOException {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Thiếu key sheet cần xóa.");
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);

        synchronized (projectLock) {
            Map<String, Object> comic = readJsonObject(comicFile);
            boolean removed = false;
            if (key.contains("@")) {
                String[] sp = key.split("@", 2);
                if (comic.get("characters") instanceof Map<?, ?> cm && cm.get(sp[0]) instanceof Map<?, ?> chRaw) {
                    Map<String, Object> chars = new LinkedHashMap<>((Map<String, Object>) cm);
                    Map<String, Object> ch = new LinkedHashMap<>((Map<String, Object>) chRaw);
                    if (ch.get("looks") instanceof Map<?, ?> lm) {
                        Map<String, Object> looks = new LinkedHashMap<>((Map<String, Object>) lm);
                        if (looks.remove(sp[1]) != null) removed = true;
                        if (looks.isEmpty()) chars.remove(sp[0]);
                        else {
                            ch.put("looks", looks);
                            chars.put(sp[0], ch);
                        }
                        comic.put("characters", chars);
                    }
                }
            } else if (comic.get("locations") instanceof Map<?, ?> lm && lm.containsKey(key)) {
                Map<String, Object> locs = new LinkedHashMap<>((Map<String, Object>) lm);
                locs.remove(key);
                comic.put("locations", locs);
                removed = true;
            } else if (comic.get("props") instanceof Map<?, ?> pm && pm.containsKey(key)) {
                Map<String, Object> props = new LinkedHashMap<>((Map<String, Object>) pm);
                props.remove(key);
                comic.put("props", props);
                removed = true;
            }
            if (!removed) throw new IllegalArgumentException("Không tìm thấy sheet để xóa: " + key);

            if (comic.get("pages") instanceof List<?> rawPages) {
                for (Object o : rawPages) {
                    if (o instanceof Map<?, ?> pgRaw && pgRaw.get("refs") instanceof List<?> rl) {
                        List<Object> cleanRefs = new ArrayList<>();
                        for (Object r : rl) {
                            if (!key.equals(String.valueOf(r))) cleanRefs.add(r);
                        }
                        ((Map<String, Object>) pgRaw).put("refs", cleanRefs);
                    }
                }
            }
            comic.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(comicFile, comic);

            Map<String, Object> man = loadManifest(dir);
            Path f = resolveAssetFile(dir, man, key);
            if (f != null) {
                try { Files.deleteIfExists(f); } catch (IOException ignored) {}
            }
            if (man.get(key) instanceof Map<?, ?> me) {
                String prevRel = LocalJson.getString((Map<String, Object>) me, "prevPath", "");
                if (!prevRel.isEmpty()) {
                    try { Files.deleteIfExists(dir.resolve(prevRel)); } catch (IOException ignored) {}
                }
            }
            man.remove(key);
            writeJsonFile(dir.resolve("img").resolve("manifest.json"), man);
        }
        notifyChanged();
        return Map.of("ok", true, "deletedKey", key, "project", getProject(projectId));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> saveSheetToVault(String projectId, String key) throws IOException {
        if (characterVault == null) throw new IllegalStateException("Kho Nhân Vật chưa sẵn sàng.");
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Thiếu key sheet.");
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        Map<String, Object> comic = readJsonObject(comicFile);
        Map<String, Object> man = loadManifest(dir);

        String name = key;
        String category = "Người";
        String desc = "";
        String slugSource = key;

        if (key.contains("@")) {
            String[] sp = key.split("@", 2);
            if (comic.get("characters") instanceof Map<?, ?> chars && chars.get(sp[0]) instanceof Map<?, ?> chRaw) {
                Map<String, Object> ch = (Map<String, Object>) chRaw;
                name = LocalJson.getString(ch, "name", sp[0]);
                category = normalizeSheetCategory(LocalJson.getString(ch, "category", "Người"));
                String app = LocalJson.getString(ch, "appearance", "");
                String lookD = ch.get("looks") instanceof Map<?, ?> lm ? LocalJson.getString((Map<String, Object>) lm, sp[1], "") : "";
                desc = (app + " " + lookD).trim();
                slugSource = sp[0];
            }
        } else if (comic.get("locations") instanceof Map<?, ?> locs && locs.get(key) instanceof Map<?, ?> lmRaw) {
            Map<String, Object> lm = (Map<String, Object>) lmRaw;
            name = LocalJson.getString(lm, "name", key);
            category = normalizeSheetCategory(LocalJson.getString(lm, "category", "Cảnh"));
            desc = LocalJson.getString(lm, "description", "");
        } else if (comic.get("props") instanceof Map<?, ?> props && props.get(key) instanceof Map<?, ?> pmRaw) {
            Map<String, Object> pm = (Map<String, Object>) pmRaw;
            name = LocalJson.getString(pm, "name", key);
            category = normalizeSheetCategory(LocalJson.getString(pm, "category", "Vật"));
            desc = LocalJson.getString(pm, "description", "");
        } else {
            throw new IllegalArgumentException("Không tìm thấy sheet: " + key);
        }

        String dataUrl = "";
        Path imgFile = resolveAssetFile(dir, man, key);
        if (imgFile != null && Files.isRegularFile(imgFile)) {
            byte[] png = ComicRenderer.normalizeToPngBytes(Files.readAllBytes(imgFile));
            dataUrl = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(png);
        }
        String tag = "@" + slugKey(slugSource, "sheet");
        Map<String, Object> vr = characterVault.upsert(Map.of(
                "name", name,
                "tag", tag,
                "category", toVaultCategory(category),
                "group", "Truyện tranh",
                "description", desc.isEmpty() ? ("Sheet " + category + ": " + name) : desc,
                "imageData", dataUrl
        ));
        if (vr.get("character") instanceof Map<?, ?> vc) {
            String vTag = LocalJson.getString((Map<String, Object>) vc, "tag", tag);
            String vUrl = LocalJson.getString((Map<String, Object>) vc, "imageUrl", "");
            synchronized (projectLock) {
                Map<String, Object> fresh = readJsonObject(comicFile);
                linkBatchVaultMetadata(fresh, Map.of(key, vTag), Map.of(key, vUrl));
                writeJsonFile(comicFile, fresh);
            }
        }
        notifyChanged();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("character", vr.get("character"));
        out.put("project", getProject(projectId));
        return out;
    }

    public Map<String, Object> setAnchorPage(String projectId, String pageId) throws IOException {
        if (pageId == null || pageId.isBlank() || "cover".equals(pageId)) {
            throw new IllegalArgumentException("Chọn 1 trang truyện hợp lệ để đặt làm Trang Neo.");
        }
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        synchronized (projectLock) {
            Map<String, Object> comic = readJsonObject(comicFile);
            if (!hasPageId(comic, pageId)) {
                throw new IllegalArgumentException("Không tìm thấy trang: " + pageId);
            }
            comic.put("anchor", pageId);
            comic.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(comicFile, comic);
        }
        notifyChanged();
        return Map.of("ok", true, "anchor", pageId, "project", getProject(projectId));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> proofOcrProject(String projectId, Map<String, Object> body) throws Exception {
        int partFilter = body != null ? Math.max(0, getInt(body, "part", 0)) : 0;
        String accId = body != null ? LocalJson.getString(body, "account_id", "").trim() : "";
        String prxId = body != null ? LocalJson.getString(body, "proxy_id", "").trim() : "";
        List<String> reqPageIds = new ArrayList<>();
        if (body != null && body.get("pageIds") instanceof List<?> pl) {
            for (Object o : pl) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) reqPageIds.add(s);
            }
        }

        // Dam bao anh panel da duoc cat truoc
        proofProject(projectId, reqPageIds, partFilter);

        Path dir = resolveProjectDir(projectId);
        Map<String, Object> comic = readJsonObject(dir.resolve("comic.json"));
        Map<String, Object> man = loadManifest(dir);
        Path proofFile = dir.resolve("proof").resolve("checklist.json");
        Map<String, Object> checklist = Files.isRegularFile(proofFile)
                ? new LinkedHashMap<>(readJsonObject(proofFile))
                : new LinkedHashMap<>();
        Map<String, Object> pagesProof = checklist.get("pages") instanceof Map<?, ?> pm
                ? new LinkedHashMap<>((Map<String, Object>) pm)
                : new LinkedHashMap<>();

        int checkedCount = 0;
        int errorCount = 0;

        record OcrTask(String pid, Map<String, Object> pp, List<Map<String, Object>> panels, List<String> expectedPerPanel) {}
        List<OcrTask> ocrTasks = new ArrayList<>();

        if (comic.get("pages") instanceof List<?> rawPages) {
            for (Object o : rawPages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> pg = (Map<String, Object>) pm;
                String pid = LocalJson.getString(pg, "id", "");
                int pNum = "cover".equals(pid) ? 1 : getInt(pg, "part", 1);
                if (partFilter > 0 && pNum != partFilter) continue;
                if (!reqPageIds.isEmpty() && !reqPageIds.contains(pid)) continue;
                if (!haveAsset(dir, man, pid) || !(pagesProof.get(pid) instanceof Map<?, ?> ppRaw)) continue;

                Map<String, Object> pp = new LinkedHashMap<>((Map<String, Object>) ppRaw);
                List<Map<String, Object>> panels = pp.get("panels") instanceof List<?> pl
                        ? new ArrayList<>((List<Map<String, Object>>) (List<?>) pl)
                        : List.of();
                List<String> expectedPerPanel = new ArrayList<>();
                boolean hasAnyText = false;
                for (Map<String, Object> c : panels) {
                    List<?> exp = c.get("expectedTexts") instanceof List<?> el ? el : List.of();
                    if (!exp.isEmpty()) hasAnyText = true;
                    expectedPerPanel.add("Khung #" + LocalJson.getString(c, "index", "1") + ": " + exp);
                }
                if (!hasAnyText) {
                    pp.put("ocrOk", true);
                    pp.put("ocrSummary", "Trang không có bóng thoại.");
                    pagesProof.put(pid, pp);
                    continue;
                }
                ocrTasks.add(new OcrTask(pid, pp, panels, expectedPerPanel));
            }
        }

        if (!ocrTasks.isEmpty()) {
            int ocrWorkers = accId.isEmpty()
                    ? Math.max(1, Math.min(ocrTasks.size(), Math.min(countFreeAccountsForCapability("chat"), 32)))
                    : 1;
            java.util.concurrent.atomic.AtomicInteger checkedAtomic = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger errAtomic = new java.util.concurrent.atomic.AtomicInteger(0);
            Map<String, Map<String, Object>> resultsMap = new ConcurrentHashMap<>();
            ExecutorService ocrPool = Executors.newFixedThreadPool(ocrWorkers, r -> {
                Thread t = new Thread(r, "comic-ocr-worker");
                t.setDaemon(true);
                return t;
            });
            try {
                CompletionService<Void> ecs = new ExecutorCompletionService<>(ocrPool);
                List<Future<Void>> futs = new ArrayList<>();
                for (OcrTask task : ocrTasks) {
                    futs.add(ecs.submit(() -> {
                        Map<String, Object> pp = task.pp();
                        try {
                            Path imgPath = resolveAssetFile(dir, man, task.pid());
                            String dataUrl = toDataUrl(imgPath);
                            String sys = "Bạn là chuyên gia kiểm định chữ tiếng Việt trên truyện tranh. Hãy đọc kỹ từng bóng chữ/hộp thoại trong ảnh trang truyện và so sánh từng dấu thanh, chính tả với danh sách thoại chuẩn. Trả về DUY NHẤT JSON: {\"pageOk\": true/false, \"summary\": \"tóm tắt ngắn\", \"panels\": [{\"index\": 1, \"ocrText\": \"chữ đọc được\", \"ok\": true/false, \"issue\": \"mô tả lỗi nếu sai hoặc rỗng\"}]}.";
                            String usr = "Trang " + task.pid() + ". Thoại chuẩn từng khung:\n" + String.join("\n", task.expectedPerPanel());
                            routeCapability("chat", accId, prxId);
                            String reply = callMuseChat(Map.of(
                                    "model", "muse-spark",
                                    "stream", false,
                                    "temperature", 0.2,
                                    "messages", List.of(
                                            Map.of("role", "system", "content", sys),
                                            Map.of("role", "user", "content", List.of(
                                                    Map.of("type", "text", "text", usr),
                                                    Map.of("type", "image_url", "image_url", Map.of("url", dataUrl))
                                            ))
                                    )
                            ));
                            Map<String, Object> ocrRes = parseJsonFromAssistant(reply);
                            boolean pageOk = !Boolean.FALSE.equals(ocrRes.get("pageOk"));
                            String summary = LocalJson.getString(ocrRes, "summary", pageOk ? "Chữ khớp chuẩn dấu" : "Có lỗi chữ cần kiểm tra");

                            Map<Integer, Map<String, Object>> byIdx = new LinkedHashMap<>();
                            if (ocrRes.get("panels") instanceof List<?> oPanels) {
                                for (Object op : oPanels) {
                                    if (op instanceof Map<?, ?> opm) {
                                        int idx = getInt((Map<String, Object>) opm, "index", 0);
                                        byIdx.put(idx, (Map<String, Object>) opm);
                                    }
                                }
                            }
                            List<Map<String, Object>> updatedPanels = new ArrayList<>();
                            for (int i = 0; i < task.panels().size(); i++) {
                                Map<String, Object> cCopy = new LinkedHashMap<>(task.panels().get(i));
                                int idx = getInt(cCopy, "index", i + 1);
                                Map<String, Object> op = byIdx.get(idx);
                                if (op != null) {
                                    boolean okFlag = !Boolean.FALSE.equals(op.get("ok"));
                                    if (!okFlag) pageOk = false;
                                    cCopy.put("ocrStatus", okFlag ? "ok" : "error");
                                    cCopy.put("ocrText", LocalJson.getString(op, "ocrText", ""));
                                    cCopy.put("ocrIssue", LocalJson.getString(op, "issue", ""));
                                }
                                updatedPanels.add(cCopy);
                            }
                            pp.put("panels", updatedPanels);
                            pp.put("ocrOk", pageOk);
                            pp.put("ocrSummary", summary);
                            checkedAtomic.incrementAndGet();
                            if (!pageOk) errAtomic.incrementAndGet();
                        } catch (Exception ex) {
                            pp.put("ocrOk", true);
                            pp.put("ocrSummary", "Không chạy được OCR: " + ex.getMessage());
                        }
                        resultsMap.put(task.pid(), pp);
                        return null;
                    }));
                }
                for (int i = 0; i < futs.size(); i++) {
                    try { ecs.take().get(); } catch (Exception ignored) {}
                }
            } finally {
                ocrPool.shutdownNow();
            }
            pagesProof.putAll(resultsMap);
            checkedCount = checkedAtomic.get();
            errorCount = errAtomic.get();
        }

        checklist.put("updatedAt", System.currentTimeMillis());
        checklist.put("pages", pagesProof);
        writeJsonFile(proofFile, checklist);
        notifyChanged();
        return Map.of("ok", true, "checkedCount", checkedCount, "errorCount", errorCount, "proof", checklist);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> buildMotionComicVideo(String projectId, Map<String, Object> body) throws Exception {
        String ffmpeg = ComicRenderer.resolveFfmpegExecutable();
        if (ffmpeg == null) {
            throw new IllegalStateException("Chưa tìm thấy ffmpeg trong hệ thống hoặc .venv.");
        }
        int partFilter = body != null ? Math.max(0, getInt(body, "part", 0)) : 0;
        String voiceId = body != null ? LocalJson.getString(body, "voice", "").trim() : "";
        String panSpeed = body != null ? LocalJson.getString(body, "panSpeed", "normal").trim() : "normal";
        boolean burnSubtitles = body == null || !Boolean.FALSE.equals(body.get("burnSubtitles"));
        boolean includeCards = body == null || !Boolean.FALSE.equals(body.get("includeCards"));

        Path dir = resolveProjectDir(projectId);
        Map<String, Object> comic = readJsonObject(dir.resolve("comic.json"));
        Map<String, Object> man = loadManifest(dir);
        Path proofFile = dir.resolve("proof").resolve("checklist.json");
        Map<String, Object> proofPages = Files.isRegularFile(proofFile)
                && readJsonObject(proofFile).get("pages") instanceof Map<?, ?> pm
                ? (Map<String, Object>) pm
                : Map.of();

        String aspect = LocalJson.getString(comic, "aspectRatio", "9:16");
        int w = 1080;
        int h = "1:1".equals(aspect) ? 1080 : ("3:4".equals(aspect) ? 1440 : 1920);
        if (voiceId.isEmpty()) voiceId = fetchDefaultTtsVoice();

        record MotionBeat(Path image, String speechText, String subtitleText, double minDurSec) {}
        List<MotionBeat> beats = new ArrayList<>();
        Map<String, Object> partsMap = comic.get("parts") instanceof Map<?, ?> pm
                ? (Map<String, Object>) pm
                : Map.of();

        List<Map<String, Object>> pages = comic.get("pages") instanceof List<?> pl
                ? (List<Map<String, Object>>) (List<?>) pl
                : List.of();
        Set<Integer> seenPartCards = new LinkedHashSet<>();

        for (Map<String, Object> pg : pages) {
            String pid = LocalJson.getString(pg, "id", "");
            int pNum = "cover".equals(pid) ? 1 : getInt(pg, "part", 1);
            if (partFilter > 0 && pNum != partFilter) continue;

            if (includeCards && !"cover".equals(pid) && seenPartCards.add(pNum)) {
                Path cardCov = resolveAssetFile(dir, man, "card_cover_" + pNum);
                if (cardCov != null && Files.isRegularFile(cardCov)) {
                    String pTitle = partsMap.get(String.valueOf(pNum)) instanceof Map<?, ?> pInf
                            ? LocalJson.getString((Map<String, Object>) pInf, "title", "Phần " + pNum)
                            : ("Phần " + pNum);
                    beats.add(new MotionBeat(cardCov, pTitle, pTitle, 2.4));
                }
            }
            if (!haveAsset(dir, man, pid)) continue;
            Path pageFile = resolveAssetFile(dir, man, pid);

            if (!"cover".equals(pid) && proofPages.get(pid) instanceof Map<?, ?> pp
                    && pp.get("panels") instanceof List<?> crops && !crops.isEmpty()) {
                for (Object cObj : crops) {
                    if (!(cObj instanceof Map<?, ?> cmRaw)) continue;
                    Map<String, Object> cm = (Map<String, Object>) cmRaw;
                    String rel = LocalJson.getString(cm, "cropRel", "");
                    Path cropFile = !rel.isEmpty() ? dir.resolve(rel) : null;
                    Path useImg = (cropFile != null && Files.isRegularFile(cropFile)) ? cropFile : pageFile;
                    List<String> quotes = new ArrayList<>();
                    if (cm.get("expectedTexts") instanceof List<?> exp) {
                        for (Object q : exp) {
                            String qs = String.valueOf(q).trim();
                            if (!qs.isEmpty()) quotes.add(qs);
                        }
                    }
                    String spoken = String.join(". ", quotes);
                    beats.add(new MotionBeat(useImg, spoken, spoken, 2.5));
                }
            } else {
                List<String> quotes = new ArrayList<>();
                if (pg.get("panels") instanceof List<?> panels) {
                    for (Object p : panels) quotes.addAll(extractQuotedTexts(String.valueOf(p)));
                } else {
                    quotes.addAll(extractQuotedTexts(LocalJson.getString(pg, "p", "")));
                }
                String spoken = String.join(". ", quotes);
                beats.add(new MotionBeat(pageFile, spoken, spoken, "cover".equals(pid) ? 2.6 : 3.2));
            }
        }
        if (includeCards && partFilter > 0 && haveAsset(dir, man, "card_end_" + partFilter)) {
            beats.add(new MotionBeat(resolveAssetFile(dir, man, "card_end_" + partFilter), "", "", 2.4));
        }
        if (beats.isEmpty()) {
            throw new IllegalStateException("Chưa có trang ảnh nào đã vẽ để xuất Video.");
        }

        Path workDir = Files.createTempDirectory("comic-video-");
        try {
            List<Path> clipFiles = new ArrayList<>();
            StringBuilder srt = new StringBuilder();
            double cursorSec = 0.0;
            int srtIdx = 1;

            for (int i = 0; i < beats.size(); i++) {
                MotionBeat mb = beats.get(i);
                Path audioPath = workDir.resolve("tts_" + i + ".mp3");
                boolean hasAudio = false;
                double durSec = mb.minDurSec();
                if (!mb.speechText().isEmpty() && !voiceId.isEmpty()) {
                    hasAudio = generateComicSpeech(mb.speechText(), voiceId, audioPath);
                    if (hasAudio) {
                        double probed = ComicRenderer.probeDurationSeconds(ffmpeg, audioPath);
                        if (probed > 0.3) durSec = Math.max(mb.minDurSec(), probed + 0.45);
                    }
                }
                Path clipPath = workDir.resolve(String.format("clip_%03d.mp4", i));
                ComicRenderer.renderMotionClip(ffmpeg, mb.image(), hasAudio ? audioPath : null, clipPath, w, h, durSec, i, panSpeed);
                clipFiles.add(clipPath);

                if (!mb.subtitleText().isEmpty()) {
                    srt.append(srtIdx++).append("\n")
                            .append(formatSrtTime(cursorSec)).append(" --> ").append(formatSrtTime(cursorSec + durSec)).append("\n")
                            .append(mb.subtitleText()).append("\n\n");
                }
                cursorSec += durSec;
            }

            String safeTitle = slugKey(LocalJson.getString(comic, "title", "comic"), "comic");
            String suffix = partFilter > 0 ? ("_part_" + partFilter) : "";
            Path outDir = Files.createDirectories(dir.resolve("out"));
            Path srtOut = outDir.resolve(safeTitle + suffix + ".srt");
            Files.writeString(srtOut, srt.toString(), StandardCharsets.UTF_8);

            Path rawConcat = workDir.resolve("raw_concat.mp4");
            ComicRenderer.concatVideoClips(ffmpeg, workDir, clipFiles, rawConcat);

            Path finalMp4 = outDir.resolve(safeTitle + suffix + ".mp4");
            if (burnSubtitles && srt.length() > 0) {
                Files.writeString(workDir.resolve("subs.srt"), srt.toString(), StandardCharsets.UTF_8);
                try {
                    ComicRenderer.burnSubtitlesOnMp4(ffmpeg, workDir, rawConcat, "subs.srt", finalMp4);
                } catch (Exception ignored) {
                    Files.copy(rawConcat, finalMp4, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                Files.copy(rawConcat, finalMp4, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }

            long ts = System.currentTimeMillis();
            String vidRel = "out/" + finalMp4.getFileName();
            String srtRel = "out/" + srtOut.getFileName();
            return Map.of(
                    "ok", true,
                    "videoUrl", "/comic-media/" + projectId + "/" + vidRel + "?t=" + ts,
                    "srtUrl", "/comic-media/" + projectId + "/" + srtRel + "?t=" + ts,
                    "filename", finalMp4.getFileName().toString(),
                    "durationSec", Math.round(cursorSec * 10.0) / 10.0,
                    "segmentCount", beats.size()
            );
        } finally {
            try (var s = Files.walk(workDir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            } catch (Exception ignored) {
            }
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> fetchTtsVoicesList() {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/audio/voices"))
                    .timeout(Duration.ofSeconds(8))
                    .GET();
            String key = apiKeySupplier.get();
            if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key);
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> root = LocalJson.parseObject(resp.body());
                Object raw = root.get("voices") instanceof List<?> ? root.get("voices") : root.get("data");
                if (raw instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> vm) out.add((Map<String, Object>) vm);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private String fetchDefaultTtsVoice() {
        List<Map<String, Object>> list = fetchTtsVoicesList();
        String fallback = "";
        for (Map<String, Object> vm : list) {
            String id = LocalJson.getString(vm, "voice_id", LocalJson.getString(vm, "id", ""));
            if (id.isEmpty()) continue;
            if (fallback.isEmpty()) fallback = id;
            String lang = LocalJson.getString(vm, "language", "").toLowerCase(Locale.ROOT);
            String name = LocalJson.getString(vm, "name", "").toLowerCase(Locale.ROOT);
            if (lang.contains("vi") || name.contains("viet") || name.contains("tiếng việt")) return id;
        }
        return fallback;
    }

    static int computeSmartSceneDurationSec(String audioType, String dialogue, int aiSuggestedDur) {
        if ("ambient_only".equalsIgnoreCase(audioType) || dialogue == null || dialogue.isBlank()) {
            return 5;
        }
        int words = ComicStoryParser.countWords(dialogue);
        if (words >= 24) return 10;
        if (words >= 12) return 8;
        return 5;
    }

    private static final Pattern FLASHBACK_PATTERN = Pattern.compile(
            "\\b(?:flashback|memory|memories|years\\s+ago|past\\s+life|hospital|dream\\s+sequence)\\b|(?:hồi\\s*tưởng|ký\\s*ức|ba\\s+năm\\s+trước|năm\\s+trước|kiếp\\s+trước|đời\\s+trước|phòng\\s+bệnh|giấc\\s+mơ|mộng\\s+cảnh)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    static boolean isFlashbackOrTimeJump(String prevDesc, String curDesc) {
        boolean prevFb = prevDesc != null && FLASHBACK_PATTERN.matcher(prevDesc).find();
        boolean curFb = curDesc != null && FLASHBACK_PATTERN.matcher(curDesc).find();
        return prevFb != curFb;
    }

    private static final Pattern STRONG_ANGLE_SHIFT_PATTERN = Pattern.compile(
            "\\b(?:extreme\\s+close[- ]?up|bird'?s[- ]?eye|overhead|top[- ]?down|low[- ]?angle|high[- ]?angle|reverse\\s+angle|dutch\\s+angle|over[- ]?the[- ]?shoulder|wide\\s+establishing|pull\\s+back\\s+to\\s+reveal)\\b|(?:cận\\s+cảnh|toàn\\s+cảnh|góc\\s+cao|góc\\s+thấp|phóng\\s+to)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    static boolean isStrongCameraAngleShift(String curDesc, String curCamera) {
        String combined = (curDesc == null ? "" : curDesc) + " " + (curCamera == null ? "" : curCamera);
        return STRONG_ANGLE_SHIFT_PATTERN.matcher(combined).find();
    }

    private static boolean isFemaleCharacterHint(String text) {
        if (text == null || text.isBlank()) return false;
        String low = text.toLowerCase(Locale.ROOT);
        if (low.matches(".*\\b(?:female|woman|girl|lady|queen|princess|mother|sister|actress|heroine)\\b.*")) return true;
        return low.contains("nữ ") || low.contains("cô gái") || low.contains("thiếu nữ")
                || low.contains("tiểu thư") || low.contains("chị gái") || low.contains("nàng ");
    }

    private static boolean isMaleCharacterHint(String text) {
        if (text == null || text.isBlank()) return false;
        String low = text.toLowerCase(Locale.ROOT);
        if (low.matches(".*\\b(?:male|man|boy|young\\s+man|gentleman|prince|king|brother|hero|cultivator\\s+boy)\\b.*")) return true;
        return low.contains("nam ") || low.contains("chàng trai") || low.contains("thiếu niên")
                || low.contains("hắn ") || low.contains("cậu ") || low.contains("anh trai");
    }

    private static boolean isFemaleVoiceMeta(Map<String, Object> v) {
        String g = LocalJson.getString(v, "gender", "").toLowerCase(Locale.ROOT);
        if (g.contains("female") || g.equals("f") || g.contains("nữ") || g.contains("nu")) return true;
        if (g.contains("male") || g.equals("m") || g.contains("nam")) return false;
        String n = (LocalJson.getString(v, "name", "") + " " + LocalJson.getString(v, "id", "")).toLowerCase(Locale.ROOT);
        return n.contains("female") || n.contains("woman") || n.contains("hoai") || n.contains("linh")
                || n.contains("mai") || n.contains("lan") || n.contains("ngoc") || n.contains("thao") || n.contains("phuong");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> autoAssignVoiceCast(
            Map<String, Object> comic,
            List<Map<String, Object>> scenes,
            List<Map<String, Object>> voices,
            Map<String, Object> existingCast) {
        Map<String, Object> cast = new LinkedHashMap<>();
        if (existingCast != null) cast.putAll(existingCast);
        if (voices == null || voices.isEmpty()) return cast;

        // Uu tien giong tieng Viet neu co
        List<Map<String, Object>> viVoices = new ArrayList<>();
        for (Map<String, Object> v : voices) {
            String lang = LocalJson.getString(v, "language", "").toLowerCase(Locale.ROOT);
            String name = LocalJson.getString(v, "name", "").toLowerCase(Locale.ROOT);
            if (lang.contains("vi") || name.contains("viet") || name.contains("tiếng việt")) {
                viVoices.add(v);
            }
        }
        List<Map<String, Object>> pool = viVoices.isEmpty() ? voices : viVoices;
        List<String> allIds = new ArrayList<>();
        List<String> femaleIds = new ArrayList<>();
        List<String> maleIds = new ArrayList<>();
        for (Map<String, Object> v : pool) {
            String id = LocalJson.getString(v, "voice_id", LocalJson.getString(v, "id", "")).trim();
            if (id.isEmpty()) continue;
            allIds.add(id);
            if (isFemaleVoiceMeta(v)) femaleIds.add(id);
            else maleIds.add(id);
        }
        if (allIds.isEmpty()) return cast;

        int fIdx = 0;
        int mIdx = 0;
        int aIdx = 0;

        // 1. Narrator & System
        if (LocalJson.getString(cast, "narrator", "").isBlank()) {
            cast.put("narrator", !maleIds.isEmpty() ? maleIds.get(mIdx++ % maleIds.size()) : allIds.get(aIdx++ % allIds.size()));
        }
        if (LocalJson.getString(cast, "system", "").isBlank()) {
            String sysV = !femaleIds.isEmpty()
                    ? femaleIds.get(fIdx++ % femaleIds.size())
                    : allIds.get((aIdx++ + 1) % allIds.size());
            cast.put("system", sysV);
        }

        // 2. Collect speaking character roles
        LinkedHashSet<String> roles = new LinkedHashSet<>();
        if (comic != null && comic.get("characters") instanceof Map<?, ?> cm) {
            for (Object k : cm.keySet()) roles.add(String.valueOf(k));
        }
        if (scenes != null) {
            for (Map<String, Object> sc : scenes) {
                String sp = LocalJson.getString(sc, "speaker", "").trim();
                if (!sp.isEmpty() && !"narrator".equals(sp) && !"system".equals(sp)) roles.add(sp);
            }
        }

        Map<?, ?> charsMap = comic != null && comic.get("characters") instanceof Map<?, ?> cm ? cm : Map.of();
        for (String role : roles) {
            if (!LocalJson.getString(cast, role, "").isBlank()) continue;
            String hint = role;
            if (charsMap.get(role) instanceof Map<?, ?> cObj) {
                Map<String, Object> cm = (Map<String, Object>) cObj;
                hint = LocalJson.getString(cm, "name", "") + " " + LocalJson.getString(cm, "appearance", "");
            }
            if (isFemaleCharacterHint(hint) && !femaleIds.isEmpty()) {
                cast.put(role, femaleIds.get(fIdx++ % femaleIds.size()));
            } else if (isMaleCharacterHint(hint) && !maleIds.isEmpty()) {
                cast.put(role, maleIds.get(mIdx++ % maleIds.size()));
            } else {
                cast.put(role, allIds.get(aIdx++ % allIds.size()));
            }
        }
        return cast;
    }

    private boolean generateComicSpeech(String text, String voiceId, Path dest) {
        try {
            routeCapability("speech", "", "");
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
            String key = apiKeySupplier.get();
            if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key);
            HttpResponse<byte[]> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body().length > 100) {
                Files.write(dest, resp.body());
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String formatSrtTime(double sec) {
        long msTotal = Math.max(0L, Math.round(sec * 1000.0));
        long hrs = msTotal / 3600000;
        long mins = (msTotal % 3600000) / 60000;
        long secs = (msTotal % 60000) / 1000;
        long ms = msTotal % 1000;
        return String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", hrs, mins, secs, ms);
    }

    // ==================== STEP 5: ANIMATION STUDIO ====================

    private record AnimShotSeed(
            String sceneId,
            int part,
            String pageId,
            int panelIndex,
            String keyframeRel,
            List<String> refs,
            String rawDesc,
            String dialogueSeed
    ) {}

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadAnimationRaw(Path dir) {
        Path p = dir.resolve("anim").resolve("animation.json");
        Map<String, Object> out = new LinkedHashMap<>();
        if (Files.isRegularFile(p)) {
            try {
                out.putAll(readJsonObject(p));
            } catch (Exception ignored) {
            }
        }
        out.putIfAbsent("aspectRatio", "9:16");
        out.putIfAbsent("defaultDuration", 5);
        out.putIfAbsent("inputMode", "panel");
        out.putIfAbsent("audioMode", "tts");
        out.putIfAbsent("voice", "");
        out.putIfAbsent("burnSubtitles", true);
        out.putIfAbsent("seamless", true);
        out.putIfAbsent("lockBlock", "");
        out.putIfAbsent("visualAnchor", "");
        out.putIfAbsent("lockedSeed", "");
        out.putIfAbsent("mixNativeSfx", true);
        out.putIfAbsent("nativeSfxDb", -14.0);
        out.putIfAbsent("bgmSource", "");
        out.putIfAbsent("bgmName", "");
        out.putIfAbsent("bgmVolumeDb", -16.0);
        out.putIfAbsent("crossfadeSceneCut", true);
        out.putIfAbsent("videoProvider", GoogleFlowAccountService.PROVIDER_MUSE);
        out.putIfAbsent("googleModel", GoogleVeoApiClient.MODEL_VEO_31_FAST);
        out.putIfAbsent("fallbackToMuse", true);
        if (!(out.get("voiceCast") instanceof Map<?, ?>)) out.put("voiceCast", new LinkedHashMap<>());
        if (!(out.get("scenes") instanceof List<?>)) out.put("scenes", new ArrayList<>());
        if (!(out.get("episodes") instanceof Map<?, ?>)) out.put("episodes", new LinkedHashMap<>());
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadAnimationView(String projectId, Path dir) {
        Map<String, Object> raw = loadAnimationRaw(dir);
        String activeJid = activeJobByProject.get(projectId);
        ComicJob curJob = activeJid != null ? jobs.get(activeJid) : null;
        boolean jobRunning = curJob != null && ("queued".equals(curJob.status) || "running".equals(curJob.status));

        String bgmSrc = LocalJson.getString(raw, "bgmSource", "").trim();
        if (bgmSrc.startsWith("project:")) {
            String rel = bgmSrc.substring("project:".length()).trim();
            Path bf = !rel.isEmpty() ? dir.resolve(rel).normalize() : null;
            if (bf != null && bf.startsWith(dir) && Files.isRegularFile(bf)) {
                raw.put("bgmUrl", "/comic-media/" + projectId + "/" + rel);
            }
        }

        List<Map<String, Object>> decoratedScenes = new ArrayList<>();
        if (raw.get("scenes") instanceof List<?> list) {
            boolean seamlessView = !Boolean.FALSE.equals(raw.get("seamless"));
            String prevLastFrameUrl = "";
            Map<String, Object> prevQuality = null;
            int prevPart = -1;
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> sm)) continue;
                Map<String, Object> sc = new LinkedHashMap<>((Map<String, Object>) sm);
                int curPart = getInt(sc, "part", 1);
                if (curPart != prevPart) {
                    prevLastFrameUrl = "";
                    prevQuality = null;
                }
                String sceneId = LocalJson.getString(sc, "sceneId", "");
                String kfRel = LocalJson.getString(sc, "keyframeRel", "");
                long ts = getLong(sc, "updatedAt", 0L);
                if (!kfRel.isEmpty() && Files.isRegularFile(dir.resolve(kfRel))) {
                    sc.put("keyframeUrl", "/comic-media/" + projectId + "/" + kfRel + (ts > 0 ? "?t=" + ts : ""));
                }
                String vRel = LocalJson.getString(sc, "videoRel", "");
                String lfRel = LocalJson.getString(sc, "lastFrameRel", "");
                String curLfUrl = "";
                Map<String, Object> curQuality = null;
                if (!lfRel.isEmpty() && Files.isRegularFile(dir.resolve(lfRel))) {
                    curLfUrl = "/comic-media/" + projectId + "/" + lfRel + (ts > 0 ? "?t=" + ts : "");
                    sc.put("lastFrameUrl", curLfUrl);
                    curQuality = resolveSceneFrameQuality(sc, dir.resolve(lfRel));
                    sc.put("lastFrameQuality", curQuality);
                }
                if (seamlessView && Boolean.TRUE.equals(sc.get("linkPrevFrame")) && !prevLastFrameUrl.isEmpty()) {
                    sc.put("startFrameUrl", prevLastFrameUrl);
                    if (prevQuality != null) sc.put("startFrameQuality", prevQuality);
                }
                boolean hasVideoFile = !vRel.isEmpty() && Files.isRegularFile(dir.resolve(vRel));
                if (hasVideoFile) {
                    sc.put("videoUrl", "/comic-media/" + projectId + "/" + vRel + (ts > 0 ? "?t=" + ts : ""));
                } else {
                    sc.remove("videoUrl");
                    if ("done".equals(LocalJson.getString(sc, "status", ""))) {
                        sc.put("status", "pending");
                    }
                }
                if ("rendering".equals(LocalJson.getString(sc, "status", ""))
                        && !(jobRunning && curJob.activeKeys.contains(sceneId))) {
                    sc.put("status", hasVideoFile ? "done" : "pending");
                    if (!hasVideoFile) sc.put("renderStage", "stopped");
                }
                prevLastFrameUrl = curLfUrl;
                prevQuality = curQuality;
                prevPart = curPart;
                decoratedScenes.add(sc);
            }
        }
        raw.put("scenes", decoratedScenes);

        Map<String, Object> decoratedEpisodes = new LinkedHashMap<>();
        if (raw.get("episodes") instanceof Map<?, ?> eps) {
            for (var e : eps.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> em)) continue;
                Map<String, Object> ep = new LinkedHashMap<>((Map<String, Object>) em);
                String vRel = LocalJson.getString(ep, "videoRel", "");
                String sRel = LocalJson.getString(ep, "srtRel", "");
                long ts = getLong(ep, "updatedAt", System.currentTimeMillis());
                if (!vRel.isEmpty() && Files.isRegularFile(dir.resolve(vRel))) {
                    ep.put("videoUrl", "/comic-media/" + projectId + "/" + vRel + "?t=" + ts);
                }
                if (!sRel.isEmpty() && Files.isRegularFile(dir.resolve(sRel))) {
                    ep.put("srtUrl", "/comic-media/" + projectId + "/" + sRel + "?t=" + ts);
                }
                decoratedEpisodes.put(String.valueOf(e.getKey()), ep);
            }
        }
        raw.put("episodes", decoratedEpisodes);
        return raw;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> planAnimationStoryboard(String projectId, Map<String, Object> body) throws Exception {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }

        int partFilter = body != null ? Math.max(0, getInt(body, "part", 0)) : 0;
        String inputMode = body != null ? LocalJson.getString(body, "inputMode", "panel").trim().toLowerCase() : "panel";
        if (!"page".equals(inputMode)) inputMode = "panel";
        int defaultDur = normalizeAnimDurationSec(body != null ? getInt(body, "defaultDuration", 5) : 5);
        String aspect = body != null ? LocalJson.getString(body, "aspectRatio", "").trim() : "";
        String audioMode = body != null ? LocalJson.getString(body, "audioMode", "tts").trim() : "tts";
        String voice = body != null ? LocalJson.getString(body, "voice", "").trim() : "";
        boolean burnSubtitles = body == null || !Boolean.FALSE.equals(body.get("burnSubtitles"));
        String accId = body != null ? LocalJson.getString(body, "account_id", "").trim() : "";
        String prxId = body != null ? LocalJson.getString(body, "proxy_id", "").trim() : "";

        Map<String, Object> comic = readJsonObject(comicFile);
        Map<String, Object> man = loadManifest(dir);
        if (aspect.isEmpty()) aspect = LocalJson.getString(comic, "aspectRatio", "9:16");

        List<Map<String, Object>> pages = comic.get("pages") instanceof List<?> pl
                ? (List<Map<String, Object>>) (List<?>) pl
                : List.of();

        // Dam bao anh panel da duoc cat neu chon che do theo tung panel
        if ("panel".equals(inputMode)) {
            Path proofFile = dir.resolve("proof").resolve("checklist.json");
            Map<String, Object> proofPages = Files.isRegularFile(proofFile)
                    && readJsonObject(proofFile).get("pages") instanceof Map<?, ?> pm
                    ? (Map<String, Object>) pm
                    : Map.of();
            List<String> needProof = new ArrayList<>();
            for (Map<String, Object> pg : pages) {
                String pid = LocalJson.getString(pg, "id", "");
                if ("cover".equals(pid) || !haveAsset(dir, man, pid)) continue;
                int pNum = getInt(pg, "part", 1);
                if (partFilter > 0 && pNum != partFilter) continue;
                boolean hasCrops = proofPages.get(pid) instanceof Map<?, ?> pp
                        && pp.get("panels") instanceof List<?> cl && !cl.isEmpty();
                if (!hasCrops) needProof.add(pid);
            }
            if (!needProof.isEmpty()) {
                proofProject(projectId, needProof, partFilter);
            }
        }

        Path proofFile = dir.resolve("proof").resolve("checklist.json");
        Map<String, Object> proofPages = Files.isRegularFile(proofFile)
                && readJsonObject(proofFile).get("pages") instanceof Map<?, ?> pm
                ? (Map<String, Object>) pm
                : Map.of();

        List<AnimShotSeed> seeds = new ArrayList<>();
        for (Map<String, Object> pg : pages) {
            String pid = LocalJson.getString(pg, "id", "");
            if ("cover".equals(pid) || !haveAsset(dir, man, pid)) continue;
            int pNum = getInt(pg, "part", 1);
            if (partFilter > 0 && pNum != partFilter) continue;

            List<String> refs = new ArrayList<>();
            if (pg.get("refs") instanceof List<?> rl) {
                for (Object o : rl) {
                    String s = String.valueOf(o).trim();
                    if (!s.isEmpty()) refs.add(s);
                }
            }
            List<String> rawPanels = new ArrayList<>();
            if (pg.get("panels") instanceof List<?> pl) {
                for (Object o : pl) rawPanels.add(String.valueOf(o));
            } else {
                String pTxt = LocalJson.getString(pg, "p", "");
                if (!pTxt.isEmpty()) rawPanels.add(pTxt);
            }

            if ("panel".equals(inputMode)
                    && proofPages.get(pid) instanceof Map<?, ?> pp
                    && pp.get("panels") instanceof List<?> crops && !crops.isEmpty()) {
                for (int ci = 0; ci < crops.size(); ci++) {
                    if (!(crops.get(ci) instanceof Map<?, ?> cmRaw)) continue;
                    Map<String, Object> cm = (Map<String, Object>) cmRaw;
                    String cropRel = LocalJson.getString(cm, "cropRel", "");
                    if (cropRel.isEmpty() || !Files.isRegularFile(dir.resolve(cropRel))) continue;
                    int panelIdx = getInt(cm, "index", ci + 1);
                    String desc = (panelIdx - 1 >= 0 && panelIdx - 1 < rawPanels.size())
                            ? rawPanels.get(panelIdx - 1)
                            : (!rawPanels.isEmpty() ? rawPanels.get(0) : "");
                    List<String> quotes = new ArrayList<>();
                    if (cm.get("expectedTexts") instanceof List<?> eq) {
                        for (Object q : eq) {
                            String qs = String.valueOf(q).trim();
                            if (!qs.isEmpty() && !isNonSpokenSfxOrLayoutText(qs)) quotes.add(qs);
                        }
                    }
                    if (quotes.isEmpty()) quotes.addAll(extractSpokenDialogueQuotes(desc));
                    String sid = "anim_" + slugKey(pid, "pg") + "_p" + panelIdx;
                    seeds.add(new AnimShotSeed(sid, pNum, pid, panelIdx, cropRel, refs, desc, String.join(". ", quotes)));
                }
            } else {
                String pageRel = man.get(pid) instanceof Map<?, ?> me ? LocalJson.getString((Map<String, Object>) me, "path", "") : "";
                if (pageRel.isEmpty() || !Files.isRegularFile(dir.resolve(pageRel))) continue;
                List<String> quotes = new ArrayList<>();
                for (String rp : rawPanels) quotes.addAll(extractSpokenDialogueQuotes(rp));
                String sid = "anim_" + slugKey(pid, "pg");
                seeds.add(new AnimShotSeed(sid, pNum, pid, 1, pageRel, refs, String.join(" | ", rawPanels), String.join(". ", quotes)));
            }
        }

        if (seeds.isEmpty()) {
            throw new IllegalStateException("Chưa có trang truyện nào đã vẽ (Bước 3) trong phạm vi đã chọn để lập Storyboard Hoạt Hình.");
        }

        String visualStyle = LocalJson.getString(comic, "visualStyle", "Vietnamese anime / donghua animation");
        String lang = LocalJson.getString(comic, "language", "Vietnamese");
        List<String> charKeys = new ArrayList<>();
        if (comic.get("characters") instanceof Map<?, ?> cm) {
            for (Object ck : cm.keySet()) charKeys.add(String.valueOf(ck));
        }
        String speakerHint = charKeys.isEmpty() ? "\"narrator\" or \"system\"" : "\"narrator\", \"system\", or one of " + charKeys;
        Map<String, Map<String, Object>> aiByScene = new LinkedHashMap<>();
        String warning = "";
        boolean usedFallback = false;

        int chunkSize = 12;
        for (int start = 0; start < seeds.size(); start += chunkSize) {
            List<AnimShotSeed> chunk = seeds.subList(start, Math.min(seeds.size(), start + chunkSize));
            try {
                String sysPrompt = """
                        You are an Anime/Donghua Animation Director adapting sequential comic panels into clean textless Image-to-Video animation shots.
                        Art style: %s
                        Return ONLY a valid JSON object (no markdown fences) with key "scenes":
                        {"scenes":[{"sceneId":"...","action":"...","camera":"...","transition":"auto","transitionFocus":"","linkPrevFrame":false,"useTargetKeyframe":false,"audioType":"dialogue","ambientSfx":"...","speaker":"narrator","dialogue":"...","durationSec":5}]}
                        Rules for each scene:
                        1. "sceneId": EXACTLY match the input sceneId.
                        2. "action": English (20-40 words) describing ONLY visual motion to animate from the keyframe: character gestures/expressions/turning, hair/clothing/particle physics. Action continuity: the end pose of the previous scene is the start pose of this scene. Be concrete: NEVER use vague words like "a man", "a woman", "beautiful lighting"; refer to the character by name with visible traits. STRICTLY EXCLUDE comic panels, gutters, speech bubbles, captions, sound-effect letters, or text overlays.
                        3. "camera": English camera flow terms continuing from the previous shot (e.g. slow push in, then medium close-up and pan following the movement).
                        4. "transition": technique linking THIS scene to the NEXT one, one of "match_cut","whip_pan","object_wipe","push_pull","auto". Use "match_cut" whenever the next shot links Start Frame in the same location (NEVER blur/whip_pan before a linked shot); use "whip_pan"/"object_wipe"/"push_pull" only when changing location or flashback.
                        5. "transitionFocus": the object to push into when transition is push_pull, else "".
                        6. "linkPrevFrame": true ONLY when this shot continues in the SAME physical location/timeline right after the previous shot. Set false whenever location changes, flashback begins/ends, or a sharp scene cut occurs.
                        7. "useTargetKeyframe": false for direct same-angle match_cut continuations (keep clean Start Frame + Sheets only); set true when linkPrevFrame is true AND this shot swings to a dramatically new angle or highlights a new prop/object from the comic panel.
                        8. "audioType": one of "dialogue" (character speaks or inner thought), "narration" (storyteller voiceover), or "ambient_only" (establishing shot, location/layout intro, environment atmosphere, silent action, or sound-effect-only shot with NO spoken voiceover). CRITICAL RULE: If dialogueSeed is empty OR the shot only introduces scenery/layout/environment/SFX, you MUST set "audioType": "ambient_only", "speaker": "", and "dialogue": "" — NEVER invent spoken narration for layout or environment shots!
                        9. "ambientSfx": Concise English environmental sound cue for the video audio (6-14 words, e.g. "soft crackling candle flame, distant summer cicadas, gentle night breeze"). ALWAYS fill this even when spoken dialogue exists.
                        10. "speaker": who speaks the dialogue (%s; MUST be "" when audioType is "ambient_only").
                        11. "dialogue": Natural spoken %s voiceover/dialogue faithful to dialogueSeed (MUST be "" when audioType is "ambient_only"; exclude pure SFX words like "KÉT!", "RẦM!", "VO VE" and exclude scene/layout labels).
                        12. "durationSec": 5, 8, or 10 (prefer %d; choose 8 or 10 when heavy dialogue/action needs extra time).
                        """.formatted(visualStyle, speakerHint, lang, defaultDur);
                List<Map<String, Object>> compactInput = new ArrayList<>();
                for (AnimShotSeed s : chunk) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sceneId", s.sceneId());
                    m.put("part", s.part());
                    m.put("pageId", s.pageId());
                    m.put("panel", s.panelIndex());
                    m.put("refs", s.refs());
                    m.put("visualDesc", stripTextDirectivesForTextless(s.rawDesc()));
                    m.put("dialogueSeed", s.dialogueSeed());
                    compactInput.add(m);
                }
                ChatJsonResult llmRes = callScriptLlmJsonWithDualEngine(
                        sysPrompt,
                        "Adapt these comic panels into animated video scenes JSON:\n" + LocalJson.stringify(compactInput),
                        0.35, accId, prxId, null, "Storyboard Bước 5");
                Map<String, Object> parsed = llmRes.json();
                if (parsed.get("scenes") instanceof List<?> sList) {
                    for (Object o : sList) {
                        if (!(o instanceof Map<?, ?> sm)) continue;
                        String sid = LocalJson.getString((Map<String, Object>) sm, "sceneId", "").trim();
                        if (!sid.isEmpty()) aiByScene.put(sid, (Map<String, Object>) sm);
                    }
                }
            } catch (Exception ex) {
                usedFallback = true;
                if (warning.isEmpty()) {
                    warning = "AI Chat tạm bận — đã tự chuyển kịch bản gốc thành prompt hoạt hình để bạn chỉnh sửa/render ngay (" + ex.getMessage() + ").";
                }
            }
        }

        List<Map<String, Object>> generatedForPart = new ArrayList<>();
        long now = System.currentTimeMillis();
        int seedPos = 0;
        for (AnimShotSeed seed : seeds) {
            Map<String, Object> ai = aiByScene.getOrDefault(seed.sceneId(), Map.of());
            String action = LocalJson.getString(ai, "action", "").trim();
            String camera = LocalJson.getString(ai, "camera", "").trim();
            String motionPrompt = LocalJson.getString(ai, "motionPrompt", "").trim();
            if (action.isEmpty() && motionPrompt.isEmpty()) {
                usedFallback = true;
                motionPrompt = buildFallbackMotionPrompt(visualStyle, seed.rawDesc());
                action = motionPrompt;
            } else if (action.isEmpty()) {
                action = motionPrompt;
            }
            if (camera.isEmpty()) camera = "Subtle slow camera push-in continuing from the previous shot";
            if (motionPrompt.isEmpty()) motionPrompt = (action + " " + camera).trim();
            String rawDialogue = ai.containsKey("dialogue")
                    ? LocalJson.getString(ai, "dialogue", "").trim()
                    : seed.dialogueSeed();
            if (isNonSpokenSfxOrLayoutText(rawDialogue)) rawDialogue = "";
            String audioType = normalizeSceneAudioType(LocalJson.getString(ai, "audioType", ""), rawDialogue, seed.rawDesc());
            // Neu anh khong co chu thoai (dialogueSeed rong) ma AI tu bia narration/thoai cho canh moi truong -> ep ve ambient_only
            if (seed.dialogueSeed().isBlank() && !ai.containsKey("audioType")) {
                audioType = "ambient_only";
            }
            String dialogue = "ambient_only".equals(audioType) ? "" : rawDialogue;
            String ambientSfx = LocalJson.getString(ai, "ambientSfx", "").trim();
            if (ambientSfx.isEmpty()) {
                ambientSfx = buildFallbackAmbientSfx(seed.rawDesc());
            }
            int aiDur = normalizeAnimDurationSec(getInt(ai, "durationSec", defaultDur));
            int dur = computeSmartSceneDurationSec(audioType, dialogue, aiDur);
            String speaker = "ambient_only".equals(audioType) ? "" : LocalJson.getString(ai, "speaker", "").trim();
            if (speaker.isEmpty() && !dialogue.isEmpty()) {
                speaker = "narration".equals(audioType) ? "narrator" : inferSpeakerFromSeed(comic, seed.refs(), dialogue);
            }

            AnimShotSeed prevSeed = seedPos > 0 ? seeds.get(seedPos - 1) : null;
            boolean samePartAsPrev = prevSeed != null && prevSeed.part() == seed.part();
            boolean locationShifted = samePartAsPrev && isLocationSwitch(comic, prevSeed.refs(), seed.refs());
            boolean flashbackShifted = samePartAsPrev && isFlashbackOrTimeJump(prevSeed.rawDesc(), seed.rawDesc());
            boolean aiSaysLink = !(ai.get("linkPrevFrame") instanceof Boolean lb) || lb;
            boolean linkPrev = samePartAsPrev && !locationShifted && !flashbackShifted && aiSaysLink;
            String normTrans = ScenePromptComposer.normalize(LocalJson.getString(ai, "transition", "auto"));
            boolean useTargetKf = false;
            if (linkPrev) {
                if (ai.get("useTargetKeyframe") instanceof Boolean uk) {
                    useTargetKf = uk || isStrongCameraAngleShift(seed.rawDesc(), camera);
                } else {
                    useTargetKf = hasNewPropOrCharacter(comic, prevSeed.refs(), seed.refs())
                            || isStrongCameraAngleShift(seed.rawDesc(), camera)
                            || ScenePromptComposer.PUSH_PULL.equals(normTrans);
                }
            }

            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("sceneId", seed.sceneId());
            sc.put("part", seed.part());
            sc.put("pageId", seed.pageId());
            sc.put("panelIndex", seed.panelIndex());
            sc.put("keyframeRel", seed.keyframeRel());
            sc.put("refs", seed.refs());
            sc.put("motionPrompt", motionPrompt);
            sc.put("action", action);
            sc.put("camera", camera);
            sc.put("transition", normTrans);
            sc.put("transitionFocus", LocalJson.getString(ai, "transitionFocus", "").trim());
            sc.put("linkPrevFrame", linkPrev);
            sc.put("useTargetKeyframe", useTargetKf);
            sc.put("audioType", audioType);
            sc.put("ambientSfx", ambientSfx);
            sc.put("speaker", speaker);
            sc.put("voiceOverride", "");
            sc.put("dialogue", dialogue);
            sc.put("durationSec", dur);
            sc.put("enabled", true);
            sc.put("status", "pending");
            sc.put("videoRel", "");
            sc.put("lastFrameRel", "");
            sc.put("lastError", "");
            sc.put("updatedAt", now);
            generatedForPart.add(sc);
            seedPos++;
        }

        List<Map<String, Object>> availVoices = fetchTtsVoicesList();
        boolean needAutoDna;
        String dnaSeedSnapshot;
        String dnaLockSnapshot;
        String dnaAnchorSnapshot;
        synchronized (projectLock) {
            Map<String, Object> anim = loadAnimationRaw(dir);
            anim.put("aspectRatio", aspect);
            anim.put("defaultDuration", defaultDur);
            anim.put("inputMode", inputMode);
            anim.put("audioMode", audioMode);
            anim.put("voice", voice);
            anim.put("burnSubtitles", burnSubtitles);
            if (body != null) {
                if (body.containsKey("videoProvider")) {
                    anim.put("videoProvider", GoogleFlowAccountService.normalizeProvider(LocalJson.getString(body, "videoProvider", "muse")));
                }
                if (body.containsKey("googleModel")) {
                    anim.put("googleModel", GoogleVeoApiClient.normalizeModel(LocalJson.getString(body, "googleModel", "")));
                }
                if (body.containsKey("fallbackToMuse")) {
                    anim.put("fallbackToMuse", !Boolean.FALSE.equals(body.get("fallbackToMuse")));
                }
            }
            if (LocalJson.getString(anim, "lockedSeed", "").isBlank()) {
                anim.put("lockedSeed", String.valueOf(100000 + new java.util.Random().nextInt(899999)));
            }
            needAutoDna = LocalJson.getString(anim, "lockBlock", "").isBlank()
                    || LocalJson.getString(anim, "visualAnchor", "").isBlank();
            if (LocalJson.getString(anim, "lockBlock", "").isBlank()) {
                anim.put("lockBlock", buildDefaultLockBlock(comic));
            }
            if (LocalJson.getString(anim, "visualAnchor", "").isBlank()) {
                anim.put("visualAnchor", visualStyle + ", consistent color palette, consistent lens and lighting across every shot");
            }
            anim.putIfAbsent("seamless", true);

            List<Map<String, Object>> mergedScenes = new ArrayList<>();
            if (partFilter > 0 && anim.get("scenes") instanceof List<?> oldList) {
                for (Object o : oldList) {
                    if (!(o instanceof Map<?, ?> om)) continue;
                    Map<String, Object> oldSc = (Map<String, Object>) om;
                    if (getInt(oldSc, "part", 1) != partFilter) {
                        mergedScenes.add(new LinkedHashMap<>(oldSc));
                    }
                }
            }
            mergedScenes.addAll(generatedForPart);
            mergedScenes.sort((a, b) -> {
                int cp = Integer.compare(getInt(a, "part", 1), getInt(b, "part", 1));
                if (cp != 0) return cp;
                int cpg = LocalJson.getString(a, "pageId", "").compareTo(LocalJson.getString(b, "pageId", ""));
                if (cpg != 0) return cpg;
                return Integer.compare(getInt(a, "panelIndex", 1), getInt(b, "panelIndex", 1));
            });

            populateSceneTransitions(mergedScenes, !Boolean.FALSE.equals(anim.get("seamless")), true);
            anim.put("scenes", mergedScenes);

            // Auto Voice Cast thong minh theo vai tro & gioi tinh nhan vat (giu nguyen vai da chon tay)
            if (!availVoices.isEmpty()) {
                Map<String, Object> existingCast = anim.get("voiceCast") instanceof Map<?, ?> vc
                        ? new LinkedHashMap<>((Map<String, Object>) vc) : new LinkedHashMap<>();
                Map<String, Object> nextCast = autoAssignVoiceCast(comic, mergedScenes, availVoices, existingCast);
                anim.put("voiceCast", nextCast);
                anim.put("voiceCastAutoAssigned", true);
                if (LocalJson.getString(anim, "voice", "").isBlank() && !LocalJson.getString(nextCast, "narrator", "").isBlank()) {
                    anim.put("voice", LocalJson.getString(nextCast, "narrator", ""));
                }
            }
            dnaSeedSnapshot = LocalJson.getString(anim, "lockedSeed", "");
            dnaLockSnapshot = LocalJson.getString(anim, "lockBlock", "");
            dnaAnchorSnapshot = LocalJson.getString(anim, "visualAnchor", "");
            anim.put("updatedAt", now);
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
        }

        // Auto Khoa DNA & Visual Anchor ngoai projectLock (khong chan SSE/GET)
        if (needAutoDna) {
            try {
                Map<String, Object> dnaParsed = synthesizeContinuityDnaJson(
                        comic, dnaLockSnapshot, dnaAnchorSnapshot, dnaSeedSnapshot, accId, prxId);
                String newLock = LocalJson.getString(dnaParsed, "lockBlock", "").trim();
                String newAnchor = LocalJson.getString(dnaParsed, "visualAnchor", "").trim();
                synchronized (projectLock) {
                    Map<String, Object> freshAnim = loadAnimationRaw(dir);
                    if (!newLock.isEmpty()) freshAnim.put("lockBlock", newLock);
                    if (!newAnchor.isEmpty()) freshAnim.put("visualAnchor", newAnchor);
                    freshAnim.put("dnaAutoRefined", true);
                    freshAnim.put("updatedAt", System.currentTimeMillis());
                    writeJsonFile(dir.resolve("anim").resolve("animation.json"), freshAnim);
                }
            } catch (Exception ignored) {
                // Giu default lockBlock/visualAnchor an toan
            }
        }
        notifyChanged();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("sceneCount", generatedForPart.size());
        out.put("usedFallback", usedFallback);
        if (!warning.isEmpty()) out.put("warning", warning);
        out.put("animation", loadAnimationView(projectId, dir));
        out.put("project", getProject(projectId));
        return out;
    }

    private static String buildFallbackMotionPrompt(String visualStyle, String rawDesc) {
        String clean = String.valueOf(rawDesc == null ? "" : rawDesc)
                .replaceAll("\"[^\"]+\"|“[^”]+”", "")
                .replaceAll("\\([^)]*@[^)]*\\)", "")
                .replaceAll("\\s+", " ")
                .trim();
        if (clean.length() > 180) clean = clean.substring(0, 180).trim();
        if (clean.isEmpty()) clean = "Dynamic character expression and atmospheric environment movement";
        return clean + ". Smooth cinematic anime/donghua motion matching " + visualStyle
                + ", subtle camera push-in, gentle wind on hair and robes, dynamic lighting, NO speech bubbles, NO text overlays.";
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> saveAnimationStoryboard(String projectId, Map<String, Object> body) throws IOException {
        Path dir = resolveProjectDir(projectId);
        if (!Files.isRegularFile(dir.resolve("comic.json"))) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        int partFilter = body != null ? Math.max(0, getInt(body, "part", 0)) : 0;
        boolean partial = body != null && Boolean.TRUE.equals(body.get("partial")) && partFilter > 0;

        synchronized (projectLock) {
            Map<String, Object> anim = loadAnimationRaw(dir);
            if (body != null) {
                if (body.containsKey("aspectRatio")) anim.put("aspectRatio", LocalJson.getString(body, "aspectRatio", "9:16"));
                if (body.containsKey("defaultDuration")) anim.put("defaultDuration", normalizeAnimDurationSec(getInt(body, "defaultDuration", 5)));
                if (body.containsKey("inputMode")) anim.put("inputMode", LocalJson.getString(body, "inputMode", "panel"));
                if (body.containsKey("audioMode")) anim.put("audioMode", LocalJson.getString(body, "audioMode", "tts"));
                if (body.containsKey("voice")) anim.put("voice", LocalJson.getString(body, "voice", ""));
                if (body.containsKey("burnSubtitles")) anim.put("burnSubtitles", !Boolean.FALSE.equals(body.get("burnSubtitles")));
                if (body.containsKey("seamless")) anim.put("seamless", !Boolean.FALSE.equals(body.get("seamless")));
                if (body.containsKey("lockBlock")) anim.put("lockBlock", LocalJson.getString(body, "lockBlock", "").trim());
                if (body.containsKey("visualAnchor")) anim.put("visualAnchor", LocalJson.getString(body, "visualAnchor", "").trim());
                if (body.containsKey("lockedSeed")) anim.put("lockedSeed", LocalJson.getString(body, "lockedSeed", "").trim());
                if (body.containsKey("mixNativeSfx")) anim.put("mixNativeSfx", !Boolean.FALSE.equals(body.get("mixNativeSfx")));
                if (body.containsKey("nativeSfxDb") && body.get("nativeSfxDb") instanceof Number ndb) {
                    anim.put("nativeSfxDb", Math.max(-30.0, Math.min(-4.0, ndb.doubleValue())));
                }
                if (body.containsKey("bgmSource")) anim.put("bgmSource", LocalJson.getString(body, "bgmSource", "").trim());
                if (body.containsKey("bgmName")) anim.put("bgmName", LocalJson.getString(body, "bgmName", "").trim());
                if (body.containsKey("bgmVolumeDb") && body.get("bgmVolumeDb") instanceof Number bdb) {
                    anim.put("bgmVolumeDb", Math.max(-32.0, Math.min(-4.0, bdb.doubleValue())));
                }
                if (body.containsKey("crossfadeSceneCut")) anim.put("crossfadeSceneCut", !Boolean.FALSE.equals(body.get("crossfadeSceneCut")));
                if (body.containsKey("videoProvider")) {
                    anim.put("videoProvider", GoogleFlowAccountService.normalizeProvider(LocalJson.getString(body, "videoProvider", "muse")));
                }
                if (body.containsKey("googleModel")) {
                    anim.put("googleModel", GoogleVeoApiClient.normalizeModel(LocalJson.getString(body, "googleModel", "")));
                }
                if (body.containsKey("fallbackToMuse")) {
                    anim.put("fallbackToMuse", !Boolean.FALSE.equals(body.get("fallbackToMuse")));
                }
                if (body.get("voiceCast") instanceof Map<?, ?> vcMap) {
                    Map<String, Object> cleanCast = new LinkedHashMap<>();
                    for (var e : vcMap.entrySet()) {
                        String k = String.valueOf(e.getKey()).trim();
                        String v = e.getValue() != null ? String.valueOf(e.getValue()).trim() : "";
                        if (!k.isEmpty()) cleanCast.put(k, v);
                    }
                    anim.put("voiceCast", cleanCast);
                }

                Map<String, Map<String, Object>> oldById = new LinkedHashMap<>();
                if (anim.get("scenes") instanceof List<?> oldList) {
                    for (Object o : oldList) {
                        if (o instanceof Map<?, ?> m) {
                            String sid = LocalJson.getString((Map<String, Object>) m, "sceneId", "");
                            if (!sid.isEmpty()) oldById.put(sid, new LinkedHashMap<>((Map<String, Object>) m));
                        }
                    }
                }

                if (body.get("scenes") instanceof List<?> incoming) {
                    List<Map<String, Object>> updated = new ArrayList<>();
                    if (partial && anim.get("scenes") instanceof List<?> oldList) {
                        for (Object o : oldList) {
                            if (o instanceof Map<?, ?> m && getInt((Map<String, Object>) m, "part", 1) != partFilter) {
                                updated.add(new LinkedHashMap<>((Map<String, Object>) m));
                            }
                        }
                    }
                    for (Object o : incoming) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> inSc = (Map<String, Object>) m;
                        String sid = LocalJson.getString(inSc, "sceneId", "").trim();
                        if (sid.isEmpty()) continue;
                        Map<String, Object> base = oldById.containsKey(sid) ? new LinkedHashMap<>(oldById.get(sid)) : new LinkedHashMap<>();
                        base.put("sceneId", sid);
                        if (inSc.containsKey("part")) base.put("part", getInt(inSc, "part", 1));
                        if (inSc.containsKey("pageId")) base.put("pageId", LocalJson.getString(inSc, "pageId", ""));
                        if (inSc.containsKey("panelIndex")) base.put("panelIndex", getInt(inSc, "panelIndex", 1));
                        if (inSc.containsKey("keyframeRel")) base.put("keyframeRel", LocalJson.getString(inSc, "keyframeRel", ""));
                        if (inSc.get("refs") instanceof List<?> rl) base.put("refs", rl);
                        if (inSc.containsKey("motionPrompt")) base.put("motionPrompt", LocalJson.getString(inSc, "motionPrompt", "").trim());
                        if (inSc.containsKey("action")) base.put("action", LocalJson.getString(inSc, "action", "").trim());
                        if (inSc.containsKey("camera")) base.put("camera", LocalJson.getString(inSc, "camera", "").trim());
                        String oldTrans = LocalJson.getString(base, "transition", "auto");
                        String oldFocus = LocalJson.getString(base, "transitionFocus", "");
                        if (inSc.containsKey("transition")) base.put("transition", ScenePromptComposer.normalize(LocalJson.getString(inSc, "transition", "auto")));
                        if (inSc.containsKey("transitionFocus")) base.put("transitionFocus", LocalJson.getString(inSc, "transitionFocus", "").trim());
                        boolean transChanged = !oldTrans.equals(LocalJson.getString(base, "transition", "auto"))
                                || !oldFocus.equals(LocalJson.getString(base, "transitionFocus", ""));
                        if (inSc.containsKey("transitionIn") && !transChanged) {
                            base.put("transitionIn", LocalJson.getString(inSc, "transitionIn", "").trim());
                        } else if (transChanged) {
                            base.remove("transitionOut");
                        }
                        if (inSc.containsKey("transitionOut") && !transChanged) {
                            base.put("transitionOut", LocalJson.getString(inSc, "transitionOut", "").trim());
                        }
                        if (inSc.containsKey("linkPrevFrame")) {
                            boolean nv = Boolean.TRUE.equals(inSc.get("linkPrevFrame"));
                            if (!Boolean.valueOf(nv).equals(base.get("linkPrevFrame"))) {
                                base.remove("transitionIn");
                                if (!updated.isEmpty()) {
                                    Map<String, Object> prevSc = updated.get(updated.size() - 1);
                                    prevSc.put("transition", "auto");
                                    prevSc.remove("transitionOut");
                                }
                            }
                            base.put("linkPrevFrame", nv);
                        }
                        if (inSc.containsKey("useTargetKeyframe")) {
                            base.put("useTargetKeyframe", Boolean.TRUE.equals(inSc.get("useTargetKeyframe")));
                        }
                        if (inSc.containsKey("audioType")) {
                            String rawAt = LocalJson.getString(inSc, "audioType", "").trim().toLowerCase(Locale.ROOT);
                            String savedAt = switch (rawAt) {
                                case "ambient_only", "ambient", "silent", "sfx", "environment" -> "ambient_only";
                                case "narration", "narrator", "voiceover" -> "narration";
                                default -> "dialogue";
                            };
                            base.put("audioType", savedAt);
                        }
                        if (inSc.containsKey("ambientSfx")) base.put("ambientSfx", LocalJson.getString(inSc, "ambientSfx", "").trim());
                        if (inSc.containsKey("speaker")) base.put("speaker", LocalJson.getString(inSc, "speaker", "").trim());
                        if (inSc.containsKey("voiceOverride")) base.put("voiceOverride", LocalJson.getString(inSc, "voiceOverride", "").trim());
                        if (inSc.containsKey("dialogue")) base.put("dialogue", LocalJson.getString(inSc, "dialogue", "").trim());
                        if (inSc.containsKey("durationSec")) base.put("durationSec", normalizeAnimDurationSec(getInt(inSc, "durationSec", 5)));
                        if (inSc.containsKey("enabled")) base.put("enabled", !Boolean.FALSE.equals(inSc.get("enabled")));
                        updated.add(base);
                    }
                    populateSceneTransitions(updated, !Boolean.FALSE.equals(anim.get("seamless")), false);
                    anim.put("scenes", updated);
                }
            }
            anim.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
        }
        backfillMissingLastFrames(dir);
        notifyChanged();
        return Map.of("ok", true, "animation", loadAnimationView(projectId, dir));
    }

    private static Map<String, Object> resolveSceneFrameQuality(Map<String, Object> sc, Path imgFile) {
        if (sc != null && sc.get("lastFrameLuma") instanceof Number ln && sc.get("lastFrameSharpness") instanceof Number sn) {
            double luma = ln.doubleValue();
            double sharp = sn.doubleValue();
            boolean dark = luma < 18.0;
            boolean blur = sharp < 5.5;
            String lbl = LocalJson.getString(sc, "lastFrameQualityLabel",
                    dark && blur ? "Tối & nhòe" : (dark ? "Frame tối" : (blur ? "Frame hơi nhòe" : "Sắc nét")));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("meanLuma", luma);
            m.put("sharpness", sharp);
            m.put("darkWarning", dark);
            m.put("blurWarning", blur);
            m.put("label", lbl);
            return m;
        }
        ComicRenderer.FrameQuality q = ComicRenderer.assessFrameQuality(imgFile);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("meanLuma", q.meanLuma());
        m.put("sharpness", q.sharpness());
        m.put("darkWarning", q.darkWarning());
        m.put("blurWarning", q.blurWarning());
        m.put("label", q.label());
        return m;
    }

    private static Map<String, Object> buildFrameQualityFields(Path lfPath) {
        ComicRenderer.FrameQuality q = ComicRenderer.assessFrameQuality(lfPath);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lastFrameLuma", q.meanLuma());
        m.put("lastFrameSharpness", q.sharpness());
        m.put("lastFrameWarn", q.darkWarning() || q.blurWarning());
        m.put("lastFrameQualityLabel", q.label());
        return m;
    }

    static boolean isLocationSwitch(Map<String, Object> comic, List<String> prevRefs, List<String> curRefs) {
        if (comic == null || prevRefs == null || curRefs == null) return false;
        if (!(comic.get("locations") instanceof Map<?, ?> locs) || locs.isEmpty()) return false;
        Set<String> prevLocs = new LinkedHashSet<>();
        Set<String> curLocs = new LinkedHashSet<>();
        for (String r : prevRefs) if (locs.containsKey(r)) prevLocs.add(r);
        for (String r : curRefs) if (locs.containsKey(r)) curLocs.add(r);
        if (prevLocs.isEmpty() || curLocs.isEmpty()) return false;
        for (String c : curLocs) {
            if (prevLocs.contains(c)) return false;
        }
        return true;
    }

    static boolean hasNewPropOrCharacter(Map<String, Object> comic, List<String> prevRefs, List<String> curRefs) {
        if (curRefs == null || curRefs.isEmpty()) return false;
        Set<String> prevSet = new LinkedHashSet<>();
        if (prevRefs != null) prevSet.addAll(prevRefs);
        Map<?, ?> locs = comic != null && comic.get("locations") instanceof Map<?, ?> lm ? lm : Map.of();
        for (String r : curRefs) {
            if (r == null || r.isBlank() || locs.containsKey(r)) continue;
            if (!prevSet.contains(r)) return true;
        }
        return false;
    }

    private static String inferSpeakerFromSeed(Map<String, Object> comic, List<String> refs, String dialogue) {
        String low = dialogue == null ? "" : dialogue.toLowerCase(Locale.ROOT);
        if (low.contains("hệ thống") || low.contains("điểm bị động") || low.contains("khởi động") || low.contains("lv.")) {
            return "system";
        }
        if (refs != null) {
            for (String r : refs) {
                if (r != null && r.contains("@")) {
                    return r.substring(0, r.indexOf('@'));
                }
            }
        }
        return "narrator";
    }

    @SuppressWarnings("unchecked")
    private void backfillMissingLastFrames(Path dir) {
        String ffmpeg = ComicRenderer.resolveFfmpegExecutable();
        if (ffmpeg == null) return;
        List<String[]> work = new ArrayList<>();
        synchronized (projectLock) {
            Map<String, Object> anim = loadAnimationRaw(dir);
            if (!(anim.get("scenes") instanceof List<?> sl)) return;
            for (int i = 0; i < sl.size(); i++) {
                if (!(sl.get(i) instanceof Map<?, ?> rawSc)) continue;
                Map<String, Object> sc = (Map<String, Object>) rawSc;
                String sid = LocalJson.getString(sc, "sceneId", "");
                String vRel = LocalJson.getString(sc, "videoRel", "");
                if (sid.isEmpty() || vRel.isEmpty()) continue;
                Path vFile = dir.resolve(vRel).normalize();
                if (!vFile.startsWith(dir) || !Files.isRegularFile(vFile)) continue;
                String lfRel = LocalJson.getString(sc, "lastFrameRel", "");
                Path lfFile = lfRel.isEmpty() ? null : dir.resolve(lfRel).normalize();
                boolean need = (lfFile == null || !lfFile.startsWith(dir) || !Files.isRegularFile(lfFile)
                        || ComicRenderer.estimateMeanLuma(lfFile) < 16.0);
                if (need) {
                    String safeName = sid.replaceAll("[^a-zA-Z0-9_.-]", "_");
                    work.add(new String[]{sid, vRel, "anim/frames/" + safeName + "_last.jpg"});
                }
            }
        }
        for (String[] item : work) {
            try {
                Path vFile = dir.resolve(item[1]).normalize();
                Path lfPath = dir.resolve(item[2]).normalize();
                if (ComicRenderer.extractCrispLastFrameJpg(ffmpeg, vFile, lfPath)) {
                    Map<String, Object> upd = new LinkedHashMap<>();
                    upd.put("lastFrameRel", item[2]);
                    upd.putAll(buildFrameQualityFields(lfPath));
                    updateAnimationSceneFields(dir, item[0], upd);
                }
            } catch (Exception ignored) {
            }
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> collectAnimationSceneIds(
            Path dir, List<String> filter, int partFilter, boolean onlyFailed, boolean includeDone) {
        Map<String, Object> anim = loadAnimationRaw(dir);
        List<String> out = new ArrayList<>();
        if (!(anim.get("scenes") instanceof List<?> list)) return out;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Map<String, Object> sc = (Map<String, Object>) m;
            String sid = LocalJson.getString(sc, "sceneId", "");
            if (sid.isEmpty()) continue;
            if (!filter.isEmpty()) {
                if (filter.contains(sid)) out.add(sid);
                continue;
            }
            if (Boolean.FALSE.equals(sc.get("enabled"))) continue;
            if (partFilter > 0 && getInt(sc, "part", 1) != partFilter) continue;
            String st = LocalJson.getString(sc, "status", "pending");
            String vRel = LocalJson.getString(sc, "videoRel", "");
            boolean hasClip = "done".equals(st) && !vRel.isEmpty() && Files.isRegularFile(dir.resolve(vRel));
            if (onlyFailed) {
                if ("failed".equals(st)) out.add(sid);
            } else if (includeDone || !hasClip) {
                out.add(sid);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private void updateAnimationSceneFields(Path dir, String sceneId, Map<String, Object> fields) {
        if (dir == null || sceneId == null || sceneId.isBlank() || fields == null || fields.isEmpty()) return;
        synchronized (projectLock) {
            try {
                Map<String, Object> anim = loadAnimationRaw(dir);
                if (anim.get("scenes") instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m && sceneId.equals(LocalJson.getString((Map<String, Object>) m, "sceneId", ""))) {
                            Map<String, Object> sc = (Map<String, Object>) m;
                            for (Map.Entry<String, Object> e : fields.entrySet()) {
                                if (e.getValue() == null) sc.remove(e.getKey());
                                else sc.put(e.getKey(), e.getValue());
                            }
                            sc.put("updatedAt", System.currentTimeMillis());
                            break;
                        }
                    }
                }
                anim.put("updatedAt", System.currentTimeMillis());
                writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
            } catch (Exception ignored) {
            }
        }
    }

    private static String formatElapsedSec(long ms) {
        return String.format(Locale.US, "%.1fs", Math.max(0L, ms) / 1000.0);
    }

    private String resolveAccountLabelById(String accId) {
        if (accId == null || accId.isBlank()) return "";
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/accounts"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> root = LocalJson.parseObject(resp.body());
                if (root.get("accounts") instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m && accId.equals(LocalJson.getString((Map<String, Object>) m, "id", ""))) {
                            return LocalJson.getString((Map<String, Object>) m, "label", accId);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return accId;
    }

    @FunctionalInterface
    interface SceneAnimRunner {
        boolean runScene(String sceneId);
    }

    static boolean runAnimSceneSequence(
            ComicJob job, List<String> sceneIds, boolean stopOnError, SceneAnimRunner runner) {
        for (String sid : sceneIds) {
            if (job.cancelled.get() || (stopOnError && job.abortOnError.get())) {
                return false;
            }
            boolean ok = runner.runScene(sid);
            if (!ok && stopOnError) {
                job.abortOnError.set(true);
                if (job.stopReason.isEmpty()) {
                    job.stopReason = !job.lastError.isEmpty() ? job.lastError : ("Lỗi render cảnh " + sid);
                }
                job.log("🛑 Dừng chạy Tự động A-Z Bước 5 do render cảnh " + sid + " bị lỗi: " + job.stopReason);
                return false;
            }
        }
        return true;
    }

    /**
     * Tach danh sach canh can render thanh cac chuoi (chain) doc lap tai cac diem ngat Start Frame (linkPrevFrame=false
     * hoac doi phan/khong lien ke). Ben trong moi chuoi van chay tuan tu 100% de trich Frame cuoi, con cac chuoi doc lap
     * chay song song tren cac tai khoan Video ranh.
     */
    @SuppressWarnings("unchecked")
    static List<List<String>> partitionAnimSceneChains(
            List<Map<String, Object>> allScenes, List<String> requestedIds, boolean seamlessMode) {
        List<List<String>> chains = new ArrayList<>();
        if (requestedIds == null || requestedIds.isEmpty()) return chains;
        if (!seamlessMode || allScenes == null || allScenes.isEmpty()) {
            for (String sid : requestedIds) chains.add(List.of(sid));
            return chains;
        }
        Map<String, Integer> idxById = new LinkedHashMap<>();
        for (int i = 0; i < allScenes.size(); i++) {
            String id = LocalJson.getString(allScenes.get(i), "sceneId", "");
            if (!id.isEmpty()) idxById.put(id, i);
        }
        int prevGlobalIdx = -999;
        int prevPart = -999;
        for (String sid : requestedIds) {
            Integer gi = idxById.get(sid);
            Map<String, Object> sc = (gi != null && gi >= 0 && gi < allScenes.size()) ? allScenes.get(gi) : null;
            int curPart = sc != null ? getInt(sc, "part", 1) : 1;
            boolean linkPrev = sc != null && Boolean.TRUE.equals(sc.get("linkPrevFrame"));
            boolean continuesChain = !chains.isEmpty()
                    && linkPrev
                    && gi != null
                    && gi == prevGlobalIdx + 1
                    && curPart == prevPart;
            if (continuesChain) {
                chains.get(chains.size() - 1).add(sid);
            } else {
                List<String> fresh = new ArrayList<>();
                fresh.add(sid);
                chains.add(fresh);
            }
            prevGlobalIdx = gi != null ? gi : -999;
            prevPart = curPart;
        }
        return chains;
    }

    @SuppressWarnings("unchecked")
    private void processAnimationScenes(
            ComicJob job,
            Path dir,
            Map<String, Object> comic,
            Map<String, Object> man,
            List<String> sceneIds,
            String accId,
            String prxId) {
        if (sceneIds.isEmpty()) return;
        boolean stopOnError = "anim_auto".equalsIgnoreCase(job.action);
        Map<String, Object> animCfg = loadAnimationRaw(dir);
        String videoProvider = GoogleFlowAccountService.normalizeProvider(
                (job != null && job.jobOptions.get("videoProvider") != null)
                        ? LocalJson.getString(job.jobOptions, "videoProvider", "")
                        : LocalJson.getString(animCfg, "videoProvider", GoogleFlowAccountService.PROVIDER_MUSE));
        int freeAccs = (accId == null || accId.isBlank()) ? countFreeVideoAccounts(videoProvider) : 1;
        boolean seamlessMode = !Boolean.FALSE.equals(animCfg.get("seamless"));
        List<Map<String, Object>> allScenes = new ArrayList<>();
        if (animCfg.get("scenes") instanceof List<?> scl) {
            for (Object o : scl) if (o instanceof Map<?, ?> m) allScenes.add((Map<String, Object>) m);
        }

        List<List<String>> chains = partitionAnimSceneChains(allScenes, sceneIds, seamlessMode);
        int workers = Math.max(1, Math.min(chains.size(), Math.min(freeAccs, 32)));
        if (workers == 1) {
            if (seamlessMode && chains.stream().anyMatch(c -> c.size() > 1)) {
                job.log("🔗 Chế độ nối tiếp liền mạch: render tuần tự " + chains.size() + " chuỗi (" + sceneIds.size() + " cảnh) để lấy Frame cuối cảnh trước...");
            }
            runAnimSceneSequence(job, sceneIds, stopOnError, sid ->
                    executeSingleAnimationScene(job, dir, comic, man, sid, accId, prxId));
            notifyChanged();
            return;
        }
        ExecutorService exec = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "comic-anim-chain-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            CompletionService<Boolean> ecs = new ExecutorCompletionService<>(exec);
            List<Future<Boolean>> futures = new ArrayList<>();
            job.log("🎬 Phân phối song song " + chains.size() + " chuỗi cảnh độc lập qua " + workers + " luồng tài khoản Video (bên trong mỗi chuỗi vẫn nối Start Frame tuần tự)...");
            notifyChanged();
            for (List<String> chain : chains) {
                futures.add(ecs.submit(() -> {
                    if (job.cancelled.get() || (stopOnError && job.abortOnError.get())) return Boolean.TRUE;
                    return runAnimSceneSequence(job, chain, stopOnError, sid ->
                            executeSingleAnimationScene(job, dir, comic, man, sid, accId, prxId));
                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    ecs.take().get();
                } catch (Exception ignored) {
                }
                if (stopOnError && job.abortOnError.get()) {
                    for (Future<Boolean> f : futures) {
                        if (!f.isDone()) f.cancel(false);
                    }
                }
            }
        } finally {
            exec.shutdownNow();
        }
    }

    private boolean executeSingleAnimationScene(
            ComicJob job, Path dir, Map<String, Object> comic, Map<String, Object> man,
            String sceneId, String accId, String prxId) {
        long t0 = System.currentTimeMillis();
        job.activeKeys.add(sceneId);
        updateConcurrentCurrentKey(job, job.activeKeys);
        String accDisplay = (accId != null && !accId.isBlank()) ? resolveAccountLabelById(accId) : "Đang phân bổ TK...";
        Map<String, Object> initTelemetry = new LinkedHashMap<>();
        initTelemetry.put("status", "rendering");
        initTelemetry.put("renderStage", "queued");
        initTelemetry.put("renderStartedAt", t0);
        initTelemetry.put("renderDurationMs", 0L);
        initTelemetry.put("renderAccountId", accId != null ? accId : "");
        initTelemetry.put("renderAccountLabel", accDisplay);
        initTelemetry.put("lastError", "");
        updateAnimationSceneFields(dir, sceneId, initTelemetry);
        job.log("🎬 Đang dựng clip " + sceneId + "...");
        notifyChanged();
        try {
            AnimVideoResult res = renderSingleAnimationScene(job, dir, comic, man, sceneId, accId, prxId, t0);
            job.done++;
            job.failedKeys.remove(sceneId);
            String accTxt = !res.accountLabel().isEmpty() ? res.accountLabel() : (!res.accountId().isEmpty() ? res.accountId() : "Muse AI");
            job.log("✓ Xong " + sceneId + " (" + formatElapsedSec(res.elapsedMs()) + " · TK: " + accTxt + ")");
            return true;
        } catch (InterruptedException ie) {
            long elapsed = System.currentTimeMillis() - t0;
            if (job.abortOnError.get()) {
                Map<String, Object> stopFields = new LinkedHashMap<>();
                stopFields.put("status", "pending");
                stopFields.put("renderStage", "stopped");
                stopFields.put("renderStartedAt", 0L);
                stopFields.put("renderDurationMs", elapsed);
                updateAnimationSceneFields(dir, sceneId, stopFields);
                job.log("⏹ Đã dừng cảnh " + sceneId + " do có cảnh trước bị lỗi.");
                return true;
            }
            String err = ie.getMessage() != null ? ie.getMessage() : "Đã hủy bởi người dùng";
            Map<String, Object> errFields = new LinkedHashMap<>();
            errFields.put("status", "failed");
            errFields.put("renderStage", "failed");
            errFields.put("renderStartedAt", 0L);
            errFields.put("renderDurationMs", elapsed);
            errFields.put("lastError", err);
            updateAnimationSceneFields(dir, sceneId, errFields);
            job.markFailed(sceneId, err);
            return false;
        } catch (Exception ex) {
            long elapsed = System.currentTimeMillis() - t0;
            String failedAccId = accId != null ? accId : "";
            String failedAccLabel = accId != null && !accId.isBlank() ? accDisplay : "";
            if (ex instanceof AnimRenderFailedException arf) {
                elapsed = arf.elapsedMs;
                if (!arf.accountId.isEmpty()) failedAccId = arf.accountId;
                if (!arf.accountLabel.isEmpty()) failedAccLabel = arf.accountLabel;
            }
            String err = ex.getMessage() != null ? ex.getMessage() : "Lỗi tạo video cảnh";
            Map<String, Object> errFields = new LinkedHashMap<>();
            errFields.put("status", "failed");
            errFields.put("renderStage", "failed");
            errFields.put("renderStartedAt", 0L);
            errFields.put("renderDurationMs", elapsed);
            errFields.put("renderAccountId", failedAccId);
            errFields.put("renderAccountLabel", failedAccLabel);
            if (ex instanceof AnimRenderFailedException arf2) {
                if (arf2.chatDeleted != null) errFields.put("chatDeleted", arf2.chatDeleted);
                if (!arf2.chatDeleteNote.isEmpty()) errFields.put("chatDeleteNote", arf2.chatDeleteNote);
            }
            errFields.put("lastError", err);
            updateAnimationSceneFields(dir, sceneId, errFields);
            String accNote = !failedAccLabel.isEmpty() ? (" · TK: " + failedAccLabel) : "";
            job.markFailed(sceneId, err + " (" + formatElapsedSec(elapsed) + accNote + ")");
            return false;
        } finally {
            job.activeKeys.remove(sceneId);
            updateConcurrentCurrentKey(job, job.activeKeys);
            notifyChanged();
        }
    }

    private record ComposedAnimPrompt(
            String prompt,
            List<String> refDataUrls,
            List<Map<String, Object>> refPlan,
            boolean hasStartFrame,
            boolean usedTargetKeyframe,
            String aspect,
            int durationSec
    ) {}

    private int refPriorityRank(Map<String, Object> comic, String refKey, boolean preferLocationBeforeProp) {
        if (refKey == null) return 99;
        if (refKey.contains("@")) return 1;
        if (comic.get("characters") instanceof Map<?, ?> cm && cm.containsKey(refKey)) return 1;
        boolean isLoc = comic.get("locations") instanceof Map<?, ?> lm && lm.containsKey(refKey);
        boolean isProp = comic.get("props") instanceof Map<?, ?> pm && pm.containsKey(refKey);
        if (preferLocationBeforeProp) {
            if (isLoc) return 2;
            if (isProp) return 3;
        } else {
            if (isProp) return 2;
            if (isLoc) return 3;
        }
        return 4;
    }

    @SuppressWarnings("unchecked")
    private ComposedAnimPrompt composeAnimationScenePrompt(
            String projectId,
            Path dir,
            Map<String, Object> comic,
            Map<String, Object> man,
            Map<String, Object> animSnapshot,
            String sceneId,
            String aspectOverride,
            boolean allowExtractPrevFrame,
            boolean includeDataUrls) throws Exception {
        List<Map<String, Object>> allSceneMaps = new ArrayList<>();
        if (animSnapshot.get("scenes") instanceof List<?> asl) {
            for (Object o : asl) if (o instanceof Map<?, ?> om) allSceneMaps.add((Map<String, Object>) om);
        }
        int selfIdx = -1;
        Map<String, Object> targetScene = null;
        for (int i = 0; i < allSceneMaps.size(); i++) {
            if (sceneId.equals(LocalJson.getString(allSceneMaps.get(i), "sceneId", ""))) {
                selfIdx = i;
                targetScene = allSceneMaps.get(i);
                break;
            }
        }
        if (targetScene == null) {
            throw new IllegalArgumentException("Không tìm thấy cảnh hoạt hình: " + sceneId);
        }

        String kfRel = LocalJson.getString(targetScene, "keyframeRel", "");
        Path kfFile = !kfRel.isEmpty() ? dir.resolve(kfRel).normalize() : null;
        if (kfFile == null || !kfFile.startsWith(dir) || !Files.isRegularFile(kfFile)) {
            throw new IllegalStateException("Thiếu ảnh khung hình (keyframe) cho cảnh " + sceneId);
        }

        Map<String, Object> prevSceneMap = selfIdx > 0 ? allSceneMaps.get(selfIdx - 1) : null;
        Map<String, Object> nextSceneMap = (selfIdx >= 0 && selfIdx + 1 < allSceneMaps.size()) ? allSceneMaps.get(selfIdx + 1) : null;
        if (prevSceneMap != null && getInt(prevSceneMap, "part", 1) != getInt(targetScene, "part", 1)) prevSceneMap = null;
        if (nextSceneMap != null && getInt(nextSceneMap, "part", 1) != getInt(targetScene, "part", 1)) nextSceneMap = null;

        boolean seamless = !Boolean.FALSE.equals(animSnapshot.get("seamless"));
        boolean linkPrev = seamless && Boolean.TRUE.equals(targetScene.get("linkPrevFrame"));
        boolean wantTargetKf = Boolean.TRUE.equals(targetScene.get("useTargetKeyframe"));
        Path startFrameFile = null;
        String startFrameRel = "";
        if (linkPrev && prevSceneMap != null) {
            String lfRel = LocalJson.getString(prevSceneMap, "lastFrameRel", "");
            Path lfFile = lfRel.isEmpty() ? null : dir.resolve(lfRel).normalize();
            if (allowExtractPrevFrame && (lfFile == null || !lfFile.startsWith(dir) || !Files.isRegularFile(lfFile))) {
                String prevVidRel = LocalJson.getString(prevSceneMap, "videoRel", "");
                Path prevVidFile = prevVidRel.isEmpty() ? null : dir.resolve(prevVidRel).normalize();
                if (prevVidFile != null && prevVidFile.startsWith(dir) && Files.isRegularFile(prevVidFile)) {
                    String prevSid = LocalJson.getString(prevSceneMap, "sceneId", "prev").replaceAll("[^a-zA-Z0-9_.-]", "_");
                    Path extracted = dir.resolve("anim").resolve("frames").resolve(prevSid + "_last.jpg");
                    if (extractLastFrameJpg(prevVidFile, extracted)) {
                        lfRel = "anim/frames/" + prevSid + "_last.jpg";
                        lfFile = extracted;
                        String prevSceneId = LocalJson.getString(prevSceneMap, "sceneId", "");
                        Map<String, Object> qFields = buildFrameQualityFields(extracted);
                        synchronized (projectLock) {
                            Map<String, Object> curAnim = loadAnimationRaw(dir);
                            if (curAnim.get("scenes") instanceof List<?> sl) {
                                for (Object o : sl) {
                                    if (o instanceof Map<?, ?> m && prevSceneId.equals(LocalJson.getString((Map<String, Object>) m, "sceneId", ""))) {
                                        ((Map<String, Object>) m).put("lastFrameRel", lfRel);
                                        ((Map<String, Object>) m).putAll(qFields);
                                        break;
                                    }
                                }
                            }
                            writeJsonFile(dir.resolve("anim").resolve("animation.json"), curAnim);
                        }
                    }
                }
            }
            if (lfFile != null && lfFile.startsWith(dir) && Files.isRegularFile(lfFile)) {
                ComicRenderer.FrameQuality lfQ = ComicRenderer.assessFrameQuality(lfFile);
                if (ComicRenderer.isSeverelyDegradedStartFrame(lfQ) && allowExtractPrevFrame) {
                    String prevVidRel = LocalJson.getString(prevSceneMap, "videoRel", "");
                    Path prevVidFile = prevVidRel.isEmpty() ? null : dir.resolve(prevVidRel).normalize();
                    if (prevVidFile != null && prevVidFile.startsWith(dir) && Files.isRegularFile(prevVidFile)) {
                        extractLastFrameJpg(prevVidFile, lfFile);
                        lfQ = ComicRenderer.assessFrameQuality(lfFile);
                    }
                }
                if (!ComicRenderer.isSeverelyDegradedStartFrame(lfQ)) {
                    startFrameFile = lfFile;
                    startFrameRel = lfRel;
                }
            }
        }

        boolean hasStartFrame = startFrameFile != null;
        boolean usedTargetKeyframe = false;
        List<String> refDataUrls = new ArrayList<>();
        List<Map<String, Object>> refPlan = new ArrayList<>();
        List<String> sheetNotes = new ArrayList<>();

        // Thu tu uu tien 4 slot anh tham chieu:
        // - Khong noi Start Frame: #1 = Keyframe panel (bo thoai/vien) + #2..#4 = Sheet (Nhan vat -> Boi canh -> Dao cu)
        // - Noi Start Frame (match_cut): #1 = Start Frame cuoi + #2..#4 = Sheet sach (Nhan vat -> Dao cu -> Boi canh)
        // - Noi Start Frame + kem Keyframe dich: #1 = Start Frame cuoi + #2 = Keyframe panel (chi bo cuc, bo thoai) + #3..#4 = Sheet
        List<String> orderedRefKeys = new ArrayList<>();
        Object rawRefsObj = targetScene.get("refs");
        if (rawRefsObj instanceof List<?> rl) {
            Set<String> dedup = new LinkedHashSet<>();
            for (Object o : rl) {
                String refKey = String.valueOf(o).trim();
                if (!refKey.isEmpty() && haveAsset(dir, man, refKey)) dedup.add(refKey);
            }
            orderedRefKeys.addAll(dedup);
            boolean preferLocFirst = !hasStartFrame;
            orderedRefKeys.sort(Comparator.comparingInt(k -> refPriorityRank(comic, k, preferLocFirst)));
        }

        if (hasStartFrame) {
            if (includeDataUrls) refDataUrls.add(toDataUrl(startFrameFile));
            Map<String, Object> slot1 = new LinkedHashMap<>();
            slot1.put("slot", 1);
            slot1.put("role", "start_frame");
            slot1.put("label", "Start Frame (Frame cuối cảnh trước)");
            slot1.put("url", projectId.isEmpty() ? "" : ("/comic-media/" + projectId + "/" + startFrameRel));
            refPlan.add(slot1);
            if (wantTargetKf) {
                usedTargetKeyframe = true;
                if (includeDataUrls) refDataUrls.add(toDataUrl(kfFile));
                Map<String, Object> slot2 = new LinkedHashMap<>();
                slot2.put("slot", 2);
                slot2.put("role", "target_keyframe");
                slot2.put("label", "Target Keyframe Bước 3 (chỉ lấy bố cục/góc máy, bỏ bóng thoại)");
                slot2.put("url", projectId.isEmpty() ? "" : ("/comic-media/" + projectId + "/" + kfRel));
                refPlan.add(slot2);
            }
        } else {
            if (includeDataUrls) refDataUrls.add(toDataUrl(kfFile));
            Map<String, Object> slot1 = new LinkedHashMap<>();
            slot1.put("slot", 1);
            slot1.put("role", "keyframe");
            slot1.put("label", "Keyframe Bước 3 (ảnh gốc cảnh này — bỏ bóng thoại/viền)");
            slot1.put("url", projectId.isEmpty() ? "" : ("/comic-media/" + projectId + "/" + kfRel));
            refPlan.add(slot1);
        }

        for (String refKey : orderedRefKeys) {
            if (refPlan.size() >= 4) break;
            Path assetFile = resolveAssetFile(dir, man, refKey);
            if (assetFile == null || !Files.isRegularFile(assetFile)) continue;
            if (includeDataUrls) refDataUrls.add(toDataUrl(assetFile));
            int slotNo = refPlan.size() + 1;
            String lbl = resolveRefLabel(comic, refKey);
            sheetNotes.add("Reference #" + slotNo + " = " + lbl);
            Map<String, Object> slot = new LinkedHashMap<>();
            slot.put("slot", slotNo);
            slot.put("role", "sheet");
            slot.put("key", refKey);
            slot.put("label", "Sheet: " + lbl);
            slot.put("url", projectId.isEmpty() ? "" : buildMediaUrl(projectId, man, refKey));
            refPlan.add(slot);
        }
        if (hasStartFrame && !usedTargetKeyframe && sheetNotes.isEmpty() && refPlan.size() < 4) {
            usedTargetKeyframe = true;
            if (includeDataUrls) refDataUrls.add(toDataUrl(kfFile));
            Map<String, Object> slotFb = new LinkedHashMap<>();
            slotFb.put("slot", refPlan.size() + 1);
            slotFb.put("role", "target_keyframe");
            slotFb.put("label", "Target Keyframe (fallback khi cảnh không có Sheet)");
            slotFb.put("url", projectId.isEmpty() ? "" : ("/comic-media/" + projectId + "/" + kfRel));
            refPlan.add(slotFb);
        }

        String motionPrompt = LocalJson.getString(targetScene, "motionPrompt", "").trim();
        if (motionPrompt.isEmpty()) {
            motionPrompt = "Smooth cinematic anime camera motion and natural character animation";
        }
        int durationSec = normalizeAnimDurationSec(getInt(targetScene, "durationSec", getInt(animSnapshot, "defaultDuration", 5)));
        String aspect = (aspectOverride != null && !aspectOverride.isBlank())
                ? aspectOverride.trim()
                : LocalJson.getString(animSnapshot, "aspectRatio", LocalJson.getString(comic, "aspectRatio", "9:16"));

        String lockBlock = buildSceneScopedLock(comic, LocalJson.getString(animSnapshot, "lockBlock", "").trim(), rawRefsObj);
        String visualAnchor = LocalJson.getString(animSnapshot, "visualAnchor", "").trim();
        String seedStr = LocalJson.getString(animSnapshot, "lockedSeed", "").trim();
        String action = LocalJson.getString(targetScene, "action", "").trim();
        if (action.isEmpty()) action = motionPrompt;
        String camera = LocalJson.getString(targetScene, "camera", "").trim();

        String introText = "";
        String outroText = "";
        if (prevSceneMap != null) {
            String customIn = LocalJson.getString(targetScene, "transitionIn", "").trim();
            if (!customIn.isEmpty()) {
                introText = customIn;
            } else {
                String t = ScenePromptComposer.resolve(LocalJson.getString(prevSceneMap, "transition", "auto"), linkPrev, Math.max(0, selfIdx - 1));
                introText = ScenePromptComposer.intro(t, LocalJson.getString(prevSceneMap, "transitionFocus", ""));
            }
        }
        if (nextSceneMap != null) {
            boolean nextLinks = seamless && Boolean.TRUE.equals(nextSceneMap.get("linkPrevFrame"));
            String customOut = LocalJson.getString(targetScene, "transitionOut", "").trim();
            if (!customOut.isEmpty() && (!nextLinks || !customOut.toLowerCase(Locale.ROOT).contains("motion blur"))) {
                outroText = customOut;
            } else {
                String t = ScenePromptComposer.resolve(LocalJson.getString(targetScene, "transition", "auto"), nextLinks, Math.max(0, selfIdx));
                outroText = ScenePromptComposer.outro(t, LocalJson.getString(targetScene, "transitionFocus", ""));
            }
        }

        StringBuilder fullPrompt = new StringBuilder();
        if (hasStartFrame && usedTargetKeyframe) {
            fullPrompt.append("[CONTINUITY START FRAME + TARGET COMPOSITION]: Reference Image #1 is the exact last frame of the preceding clip. Begin at frame 0 seamlessly from Reference #1's exact pose, wardrobe, and lighting, then transition smoothly into the target framing and subject layout of Reference Image #2. IMPORTANT: use Reference #2 strictly for composition/angle only—completely strip and ignore ALL speech bubbles, caption boxes, text, and comic panel borders from Reference #2. ");
        } else if (hasStartFrame) {
            fullPrompt.append("[CONTINUITY START FRAME]: Reference Image #1 is the exact last frame of the preceding clip. Begin at frame 0 seamlessly from this exact composition, pose, wardrobe, camera position, and lighting—continue natural motion with zero cut or scene reset. ");
        } else {
            fullPrompt.append("Animate Reference Image #1 (scene keyframe) into clean borderless textless cinematic animation—completely strip and ignore ALL speech bubbles, caption boxes, text labels, and comic panel borders from Reference #1, reconstructing the artwork cleanly. ");
        }
        fullPrompt.append(ScenePromptComposer.compose(lockBlock, action, camera, visualAnchor, introText, outroText, 2000));
        if (!sheetNotes.isEmpty()) {
            fullPrompt.append(" Keep character faces, hair, and costumes strictly faithful to: ").append(String.join("; ", sheetNotes)).append(".");
        }
        fullPrompt.append(" STRICTLY TEXTLESS VISUAL: continuous fluid animation, expressive motion, ZERO comic borders, ZERO gutters, ZERO speech bubbles, ZERO captions, ZERO subtitles, ZERO floating text overlays.");
        String sceneDlg = LocalJson.getString(targetScene, "dialogue", "").trim();
        String sceneAudioType = normalizeSceneAudioType(LocalJson.getString(targetScene, "audioType", ""), sceneDlg, action);
        String ambientSfx = LocalJson.getString(targetScene, "ambientSfx", "").trim();
        if ("ambient_only".equals(sceneAudioType)) {
            String sfxDesc = ambientSfx.isEmpty() ? buildFallbackAmbientSfx(action) : ambientSfx;
            fullPrompt.append(" AUDIO DIRECTION: natural environmental SFX only (").append(sfxDesc)
                    .append(") — STRICTLY NO spoken dialogue, NO human voice, NO narration, NO voiceover.");
        } else if (!ambientSfx.isEmpty()) {
            fullPrompt.append(" Subtle background ambience: ").append(ambientSfx).append(".");
        }
        if (!seedStr.isEmpty()) {
            fullPrompt.append(" [FIXED SEED IDENTIFIER: #").append(seedStr).append(" - keep identical faces, costumes, textures and light direction]");
        }

        return new ComposedAnimPrompt(fullPrompt.toString(), refDataUrls, refPlan, hasStartFrame, usedTargetKeyframe, aspect, durationSec);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> previewAnimationScenePrompt(String projectId, Map<String, Object> body) throws Exception {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        String sceneId = body != null ? LocalJson.getString(body, "sceneId", "").trim() : "";
        if (sceneId.isEmpty()) {
            throw new IllegalArgumentException("Thiếu sceneId để xem trước prompt.");
        }
        Map<String, Object> comic = readJsonObject(comicFile);
        Map<String, Object> man = loadManifest(dir);
        Map<String, Object> anim = loadAnimationRaw(dir);
        ComposedAnimPrompt composed = composeAnimationScenePrompt(
                projectId, dir, comic, man, anim, sceneId, "", false, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("sceneId", sceneId);
        out.put("prompt", composed.prompt());
        out.put("promptLength", composed.prompt().length());
        out.put("aspectRatio", composed.aspect());
        out.put("durationSec", composed.durationSec());
        out.put("hasStartFrame", composed.hasStartFrame());
        out.put("usedTargetKeyframe", composed.usedTargetKeyframe());
        out.put("refs", composed.refPlan());
        return out;
    }

    @SuppressWarnings("unchecked")
    private AnimVideoResult renderSingleAnimationScene(
            ComicJob job, Path dir, Map<String, Object> comic, Map<String, Object> man,
            String sceneId, String accId, String prxId, long t0) throws Exception {
        Map<String, Object> animSnapshot;
        synchronized (projectLock) {
            animSnapshot = loadAnimationRaw(dir);
        }
        String optAsp = (job != null && job.jobOptions.get("aspectRatio") != null)
                ? LocalJson.getString(job.jobOptions, "aspectRatio", "").trim()
                : "";
        ComposedAnimPrompt composed = composeAnimationScenePrompt(
                "", dir, comic, man, animSnapshot, sceneId, optAsp, true, true);

        String videoProvider = GoogleFlowAccountService.normalizeProvider(
                (job != null && job.jobOptions.get("videoProvider") != null)
                        ? LocalJson.getString(job.jobOptions, "videoProvider", "")
                        : LocalJson.getString(animSnapshot, "videoProvider", GoogleFlowAccountService.PROVIDER_MUSE));
        String googleModel = GoogleVeoApiClient.normalizeModel(
                (job != null && job.jobOptions.get("googleModel") != null)
                        ? LocalJson.getString(job.jobOptions, "googleModel", "")
                        : LocalJson.getString(animSnapshot, "googleModel", GoogleVeoApiClient.MODEL_VEO_31_FAST));
        boolean fallbackToMuse = (job != null && job.jobOptions.containsKey("fallbackToMuse"))
                ? !Boolean.FALSE.equals(job.jobOptions.get("fallbackToMuse"))
                : !Boolean.FALSE.equals(animSnapshot.get("fallbackToMuse"));

        AnimVideoResult vidRes;
        if ((GoogleFlowAccountService.PROVIDER_FLOW.equals(videoProvider)
                || GoogleFlowAccountService.PROVIDER_VEO.equals(videoProvider))
                && googleVideoTasks != null) {
            vidRes = renderAnimationSceneViaGoogle(
                    videoProvider, googleModel, fallbackToMuse,
                    dir, sceneId, composed, accId, prxId, job, t0);
        } else {
            routeCapability("video", accId, prxId);
            vidRes = callMuseVideoWithTelemetry(
                    composed.prompt(),
                    composed.aspect(),
                    composed.durationSec(),
                    composed.refDataUrls(),
                    accId,
                    job,
                    t0,
                    telemetry -> {
                        updateAnimationSceneFields(dir, sceneId, telemetry);
                        notifyChanged();
                    });
        }

        String safeName = sceneId.replaceAll("[^a-zA-Z0-9_.-]", "_");
        String clipRel = "anim/clips/" + safeName + ".mp4";
        Path clipFile = dir.resolve(clipRel);
        Files.createDirectories(clipFile.getParent());
        Files.write(clipFile, vidRes.mp4Bytes());

        boolean seamless = !Boolean.FALSE.equals(animSnapshot.get("seamless"));
        String lastFrameRelOut = "";
        Map<String, Object> qualityFields = Map.of();
        if (seamless) {
            try {
                Path lf = dir.resolve("anim").resolve("frames").resolve(safeName + "_last.jpg");
                if (extractLastFrameJpg(clipFile, lf)) {
                    lastFrameRelOut = "anim/frames/" + safeName + "_last.jpg";
                    qualityFields = buildFrameQualityFields(lf);
                }
            } catch (Exception ignored) {
            }
        }
        long finalElapsedMs = System.currentTimeMillis() - t0;
        Map<String, Object> doneFields = new LinkedHashMap<>();
        doneFields.put("status", "done");
        doneFields.put("renderStage", "completed");
        doneFields.put("renderStageDetail", "");
        doneFields.put("renderStartedAt", 0L);
        doneFields.put("renderDurationMs", finalElapsedMs);
        doneFields.put("renderAccountId", vidRes.accountId());
        doneFields.put("renderAccountLabel", vidRes.accountLabel());
        doneFields.put("chatDeleted", vidRes.chatDeleted());
        doneFields.put("chatDeleteNote", vidRes.chatDeleteNote() != null ? vidRes.chatDeleteNote() : "");
        doneFields.put("videoRel", clipRel);
        doneFields.put("lastFrameRel", lastFrameRelOut);
        doneFields.put("usedStartFrame", composed.hasStartFrame());
        doneFields.put("usedTargetKeyframe", composed.usedTargetKeyframe());
        doneFields.put("lastError", "");
        doneFields.putAll(qualityFields);
        updateAnimationSceneFields(dir, sceneId, doneFields);
        return new AnimVideoResult(
                vidRes.mp4Bytes(),
                vidRes.accountId(),
                vidRes.accountLabel(),
                finalElapsedMs,
                vidRes.chatDeleted(),
                vidRes.chatDeleteNote());
    }

    private AnimVideoResult renderAnimationSceneViaGoogle(
            String videoProvider,
            String googleModel,
            boolean fallbackToMuse,
            Path dir,
            String sceneId,
            ComposedAnimPrompt composed,
            String accId,
            String prxId,
            ComicJob job,
            long t0) throws Exception {
        String providerTitle = GoogleFlowAccountService.PROVIDER_FLOW.equals(videoProvider)
                ? "Google Flow Web" : "Google Veo API";
        Map<String, Object> startPatch = new LinkedHashMap<>();
        startPatch.put("renderStage", "google_rendering");
        startPatch.put("renderStageDetail", "Đang kết nối " + providerTitle + " (" + googleModel + ")...");
        startPatch.put("renderAccountLabel", providerTitle + " (" + googleModel + ")");
        updateAnimationSceneFields(dir, sceneId, startPatch);
        notifyChanged();

        java.util.concurrent.atomic.AtomicReference<AnimVideoResult> museFallbackCapture =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicLong lastTeleWriteMs = new java.util.concurrent.atomic.AtomicLong(0L);
        java.util.concurrent.atomic.AtomicReference<String> lastStageCode = new java.util.concurrent.atomic.AtomicReference<>("");

        GoogleVeoApiClient.ProgressCallback liveProgressCb = (pct, msg) -> {
            String cleanMsg = msg != null ? msg.trim() : "";
            if (cleanMsg.isEmpty()) return;
            String low = cleanMsg.toLowerCase(java.util.Locale.ROOT);
            String stageCode;
            if (low.contains("nén")) stageCode = "compressing";
            else if (low.contains("gắn ảnh") || low.contains("tải lại riêng")) stageCode = "attaching";
            else if ((low.contains("batch upload") || low.contains("tải ") || low.contains("upload")) && pct < 32) stageCode = "uploading";
            else if (low.contains("nhập prompt") || low.contains("gửi lệnh")) stageCode = "submitting";
            else if (low.contains("xác nhận duyệt")) stageCode = "approved";
            else if (low.contains("xóa đoạn chat")) stageCode = "cleaning_chat";
            else if (low.contains("tải file mp4") || low.contains("tải mp4") || low.contains("lưu video")) stageCode = "downloading";
            else if (low.contains("kết nối") || low.contains("chuẩn bị")) stageCode = "queued";
            else stageCode = "rendering";

            long now = System.currentTimeMillis();
            boolean stageChanged = !stageCode.equals(lastStageCode.get());
            if (!stageChanged && (now - lastTeleWriteMs.get()) < 700L) {
                return;
            }
            lastStageCode.set(stageCode);
            lastTeleWriteMs.set(now);

            Map<String, Object> prog = new LinkedHashMap<>();
            prog.put("status", "rendering");
            prog.put("renderStage", stageCode);
            prog.put("renderStageDetail", cleanMsg);
            prog.put("renderDurationMs", Math.max(0L, now - t0));
            updateAnimationSceneFields(dir, sceneId, prog);
            notifyChanged();
            if (job != null && stageChanged) {
                job.log("[" + sceneId + "] " + cleanMsg);
            }
        };

        GoogleVideoTaskService.MuseFallbackBlocking fallbackHandler = fallbackToMuse ? (reason -> {
            if (job != null) {
                job.log("⚠ " + providerTitle + " lỗi (" + reason + ") -> tự động chuyển sang Muse AI cho cảnh " + sceneId);
            }
            routeCapability("video", "", prxId);
            AnimVideoResult mRes = callMuseVideoWithTelemetry(
                    composed.prompt(),
                    composed.aspect(),
                    composed.durationSec(),
                    composed.refDataUrls(),
                    "",
                    job,
                    t0,
                    telemetry -> {
                        updateAnimationSceneFields(dir, sceneId, telemetry);
                        notifyChanged();
                    });
            museFallbackCapture.set(mRes);
            return new GoogleVideoTaskService.VideoGenResult(
                    true, "", "", null, "muse", "muse-video", "fallback",
                    mRes.accountId(), mRes.accountLabel() + " (Fallback)",
                    mRes.elapsedMs(), "", false,
                    mRes.chatDeleted(), mRes.chatDeleteNote());
        }) : null;

        GoogleVideoTaskService.VideoGenRequest gReq = new GoogleVideoTaskService.VideoGenRequest(
                videoProvider,
                composed.prompt(),
                googleModel,
                composed.aspect(),
                composed.durationSec(),
                "",
                composed.refDataUrls(),
                composed.hasStartFrame(),
                accId,
                "",
                fallbackToMuse
        );
        GoogleVideoTaskService.VideoGenResult gRes = googleVideoTasks.generateVideoBlocking(gReq, fallbackHandler, liveProgressCb);
        if (museFallbackCapture.get() != null) {
            AnimVideoResult mr = museFallbackCapture.get();
            return new AnimVideoResult(
                    mr.mp4Bytes(),
                    mr.accountId(),
                    mr.accountLabel() + " (Fallback)",
                    mr.elapsedMs(),
                    mr.chatDeleted(),
                    mr.chatDeleteNote());
        }
        if (!gRes.ok() || gRes.filePath() == null || !Files.isRegularFile(gRes.filePath())) {
            throw new IllegalStateException(providerTitle + " lỗi: "
                    + (gRes.error() != null && !gRes.error().isBlank() ? gRes.error() : "Không xuất được video MP4."));
        }
        byte[] bytes = Files.readAllBytes(gRes.filePath());
        return new AnimVideoResult(
                bytes,
                gRes.accountId() != null ? gRes.accountId() : "",
                (gRes.accountLabel() != null && !gRes.accountLabel().isBlank()) ? gRes.accountLabel() : providerTitle,
                System.currentTimeMillis() - t0,
                gRes.chatDeleted(),
                gRes.chatDeleteNote());
    }

    static int normalizeAnimDurationSec(int raw) {
        if (raw >= 9) return 10;
        if (raw >= 7) return 8;
        return 5;
    }

    @SuppressWarnings("unchecked")
    private String buildSceneScopedLock(Map<String, Object> comic, String rawLock, Object rawRefsObj) {
        if (rawLock == null || rawLock.isBlank()) return "";
        if (!(rawRefsObj instanceof List<?> rl) || rl.isEmpty()) {
            return ScenePromptComposer.truncateAtWordBoundary(rawLock, 750);
        }
        List<String> wantNames = new ArrayList<>();
        for (Object o : rl) {
            String key = String.valueOf(o).trim();
            if (key.isEmpty()) continue;
            String lbl = resolveRefLabel(comic, key).toLowerCase(Locale.ROOT);
            int paren = lbl.indexOf(" (");
            if (paren > 0) lbl = lbl.substring(0, paren).trim();
            if (!lbl.isEmpty()) wantNames.add(lbl);
        }
        if (wantNames.isEmpty()) return ScenePromptComposer.truncateAtWordBoundary(rawLock, 800);
        String[] segments = rawLock.split(";");
        if (segments.length <= 1) return ScenePromptComposer.truncateAtWordBoundary(rawLock, 800);

        List<String> matched = new ArrayList<>();
        for (String seg : segments) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            String low = s.toLowerCase(Locale.ROOT);
            for (String w : wantNames) {
                if (low.startsWith(w) || low.contains(w)) {
                    matched.add(s);
                    break;
                }
            }
        }
        if (matched.isEmpty()) return ScenePromptComposer.truncateAtWordBoundary(rawLock, 800);
        String joined = String.join("; ", matched);
        return ScenePromptComposer.truncateAtWordBoundary(joined, 820);
    }

    private boolean extractLastFrameJpg(Path mp4, Path outJpg) throws IOException, InterruptedException {
        String ffmpeg = ComicRenderer.resolveFfmpegExecutable();
        return ComicRenderer.extractCrispLastFrameJpg(ffmpeg, mp4, outJpg);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> extractSceneLastFrame(String projectId, String sceneId) throws Exception {
        Path dir = resolveProjectDir(projectId);
        if (!Files.isRegularFile(dir.resolve("comic.json"))) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        if (sceneId == null || sceneId.isBlank()) {
            throw new IllegalArgumentException("Thiếu sceneId để trích Frame cuối.");
        }
        String videoRel = "";
        synchronized (projectLock) {
            Map<String, Object> anim = loadAnimationRaw(dir);
            if (anim.get("scenes") instanceof List<?> sl) {
                for (Object o : sl) {
                    if (o instanceof Map<?, ?> m && sceneId.equals(LocalJson.getString((Map<String, Object>) m, "sceneId", ""))) {
                        videoRel = LocalJson.getString((Map<String, Object>) m, "videoRel", "");
                        break;
                    }
                }
            }
        }
        if (videoRel.isEmpty() || !Files.isRegularFile(dir.resolve(videoRel))) {
            throw new IllegalStateException("Cảnh này chưa render clip MP4 hoặc file không tồn tại.");
        }
        String safeName = sceneId.replaceAll("[^a-zA-Z0-9_.-]", "_");
        String lfRel = "anim/frames/" + safeName + "_last.jpg";
        Path lfPath = dir.resolve(lfRel);
        if (!extractLastFrameJpg(dir.resolve(videoRel), lfPath)) {
            throw new IllegalStateException("ffmpeg không trích được Frame cuối từ clip này (kiểm tra ffmpeg trong .venv hoặc PATH).");
        }
        Map<String, Object> qFields = buildFrameQualityFields(lfPath);
        synchronized (projectLock) {
            Map<String, Object> anim = loadAnimationRaw(dir);
            if (anim.get("scenes") instanceof List<?> sl) {
                for (Object o : sl) {
                    if (o instanceof Map<?, ?> m && sceneId.equals(LocalJson.getString((Map<String, Object>) m, "sceneId", ""))) {
                        Map<String, Object> sc = (Map<String, Object>) m;
                        sc.put("lastFrameRel", lfRel);
                        sc.putAll(qFields);
                        sc.put("updatedAt", System.currentTimeMillis());
                        break;
                    }
                }
            }
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
        }
        notifyChanged();
        return Map.of(
                "ok", true,
                "sceneId", sceneId,
                "lastFrameUrl", "/comic-media/" + projectId + "/" + lfRel + "?t=" + System.currentTimeMillis(),
                "frameQuality", resolveSceneFrameQuality(qFields, lfPath),
                "animation", loadAnimationView(projectId, dir)
        );
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> synthesizeContinuityDnaJson(
            Map<String, Object> comic,
            String lockIn,
            String anchorIn,
            String seed,
            String preferredAcc,
            String preferredProxy) throws Exception {
        String sys = """
                You are an AI Video Continuity & Prompt Engineering Director.
                ELIMINATE ALL vague wording (like "a man", "a woman", "beautiful lighting", "nice background").
                Synthesize a concrete, copy-paste-locked English visual continuity Bible split into Part 1 (lockBlock) and Part 4 (visualAnchor) from the comic project's characters/locations/style.
                Return ONLY ONE valid JSON object (no markdown fences, no explanation):
                {
                  "lockBlock": "Concise dense English lock describing exact age, facial features, hair cut/color, outfit fabrics/colors/accessories, props, and recurring environment materials/props for every shot",
                  "visualAnchor": "Concrete lens focal length, lighting angle/color temperature, weather/atmosphere, color grading palette (e.g. 35mm lens, cool moonlight teal & warm amber rim light)"
                }
                """;
        String userPayload = LocalJson.stringify(Map.of(
                "title", LocalJson.getString(comic, "title", ""),
                "visualStyle", LocalJson.getString(comic, "visualStyle", ""),
                "characters", comic.getOrDefault("characters", Map.of()),
                "locations", comic.getOrDefault("locations", Map.of()),
                "props", comic.getOrDefault("props", Map.of()),
                "currentLockBlock", lockIn,
                "currentVisualAnchor", anchorIn,
                "lockedSeed", seed
        ));
        ChatJsonResult res = callScriptLlmJsonWithDualEngine(sys, userPayload, 0.3, preferredAcc, preferredProxy, null, "Khóa DNA Bước 5");
        return res.json();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> refineAnimContinuityDna(String projectId, Map<String, Object> body) throws Exception {
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        Map<String, Object> comic = readJsonObject(comicFile);
        Map<String, Object> anim = loadAnimationRaw(dir);

        String seed = body != null ? LocalJson.getString(body, "lockedSeed", "").trim() : "";
        if (seed.isEmpty()) seed = LocalJson.getString(anim, "lockedSeed", "").trim();
        if (seed.isEmpty()) seed = String.valueOf(100000 + new java.util.Random().nextInt(899999));

        String lockIn = body != null ? LocalJson.getString(body, "lockBlock", "").trim() : "";
        if (lockIn.isEmpty()) lockIn = LocalJson.getString(anim, "lockBlock", "").trim();
        if (lockIn.isEmpty()) lockIn = buildDefaultLockBlock(comic);

        String anchorIn = body != null ? LocalJson.getString(body, "visualAnchor", "").trim() : "";
        if (anchorIn.isEmpty()) anchorIn = LocalJson.getString(anim, "visualAnchor", "").trim();
        if (anchorIn.isEmpty()) anchorIn = LocalJson.getString(comic, "visualStyle", "3D donghua anime");

        String accId = body != null ? LocalJson.getString(body, "account_id", "").trim() : "";
        String prxId = body != null ? LocalJson.getString(body, "proxy_id", "").trim() : "";
        Map<String, Object> parsed = synthesizeContinuityDnaJson(comic, lockIn, anchorIn, seed, accId, prxId);
        String newLock = LocalJson.getString(parsed, "lockBlock", lockIn).trim();
        String newAnchor = LocalJson.getString(parsed, "visualAnchor", anchorIn).trim();

        synchronized (projectLock) {
            Map<String, Object> fresh = loadAnimationRaw(dir);
            fresh.put("lockBlock", newLock);
            fresh.put("visualAnchor", newAnchor);
            fresh.put("lockedSeed", seed);
            fresh.put("dnaAutoRefined", true);
            fresh.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), fresh);
        }
        notifyChanged();
        return Map.of(
                "ok", true,
                "lockBlock", newLock,
                "visualAnchor", newAnchor,
                "lockedSeed", seed,
                "animation", loadAnimationView(projectId, dir)
        );
    }

    @SuppressWarnings("unchecked")
    private static void populateSceneTransitions(List<Map<String, Object>> scenes, boolean seamless, boolean forceRebuild) {
        if (scenes == null) return;
        for (int i = 0; i < scenes.size(); i++) {
            Map<String, Object> cur = scenes.get(i);
            boolean samePartNext = (i + 1 < scenes.size())
                    && getInt(cur, "part", 1) == getInt(scenes.get(i + 1), "part", 1);
            if (!samePartNext) {
                if (forceRebuild || LocalJson.getString(cur, "transitionOut", "").isBlank()) cur.put("transitionOut", "");
                if (i == 0 || getInt(cur, "part", 1) != getInt(scenes.get(i - 1), "part", 1)) cur.put("transitionIn", "");
                continue;
            }
            Map<String, Object> nxt = scenes.get(i + 1);
            boolean nextLinks = seamless && Boolean.TRUE.equals(nxt.get("linkPrevFrame"));
            String resolved = ScenePromptComposer.resolve(LocalJson.getString(cur, "transition", "auto"), nextLinks, i);
            String focus = LocalJson.getString(cur, "transitionFocus", "");
            if (forceRebuild || LocalJson.getString(cur, "transitionOut", "").isBlank()) {
                cur.put("transitionOut", ScenePromptComposer.outro(resolved, focus));
            }
            if (forceRebuild || LocalJson.getString(nxt, "transitionIn", "").isBlank()) {
                nxt.put("transitionIn", ScenePromptComposer.intro(resolved, focus));
            }
        }
        if (!scenes.isEmpty() && (forceRebuild || LocalJson.getString(scenes.get(0), "transitionIn", "").isBlank())) {
            scenes.get(0).put("transitionIn", "");
        }
    }

    @SuppressWarnings("unchecked")
    private static String buildDefaultLockBlock(Map<String, Object> comic) {
        StringBuilder sb = new StringBuilder();
        if (comic.get("characters") instanceof Map<?, ?> gm) {
            for (Object v : gm.values()) {
                if (!(v instanceof Map<?, ?> raw)) continue;
                Map<String, Object> m = (Map<String, Object>) raw;
                String name = LocalJson.getString(m, "name", "").trim();
                String app = LocalJson.getString(m, "appearance", "").trim();
                if (app.isEmpty()) app = LocalJson.getString(m, "description", "").trim();
                String lookStr = "";
                if (m.get("looks") instanceof Map<?, ?> lm && !lm.isEmpty()) {
                    Object firstLook = lm.values().iterator().next();
                    lookStr = String.valueOf(firstLook == null ? "" : firstLook).trim();
                } else {
                    lookStr = LocalJson.getString(m, "outfit", "").trim();
                }
                String combined = (app + (app.isEmpty() || lookStr.isEmpty() ? "" : ", ") + lookStr).trim();
                if (name.isEmpty() && combined.isEmpty()) continue;
                combined = ScenePromptComposer.truncateAtWordBoundary(combined, 260);
                if (sb.length() > 1650) break;
                sb.append(name).append(combined.isEmpty() ? "" : " (" + combined + ")").append("; ");
            }
        }
        for (String group : new String[]{"locations", "props"}) {
            if (!(comic.get(group) instanceof Map<?, ?> gm)) continue;
            for (Object v : gm.values()) {
                if (!(v instanceof Map<?, ?> raw)) continue;
                Map<String, Object> m = (Map<String, Object>) raw;
                String name = LocalJson.getString(m, "name", "").trim();
                String desc = LocalJson.getString(m, "description", LocalJson.getString(m, "desc", "")).trim();
                if (name.isEmpty() && desc.isEmpty()) continue;
                desc = ScenePromptComposer.truncateAtWordBoundary(desc, 200);
                if (sb.length() > 1850) break;
                sb.append(name).append(desc.isEmpty() ? "" : " - " + desc).append("; ");
            }
        }
        return sb.toString().trim();
    }

    private record AnimVideoResult(
            byte[] mp4Bytes,
            String accountId,
            String accountLabel,
            long elapsedMs,
            Boolean chatDeleted,
            String chatDeleteNote
    ) {
        AnimVideoResult(byte[] mp4Bytes, String accountId, String accountLabel, long elapsedMs) {
            this(mp4Bytes, accountId, accountLabel, elapsedMs, null, "");
        }
    }

    private static final class AnimRenderFailedException extends RuntimeException {
        final String accountId;
        final String accountLabel;
        final long elapsedMs;
        final Boolean chatDeleted;
        final String chatDeleteNote;

        AnimRenderFailedException(String message, String accountId, String accountLabel, long elapsedMs, Throwable cause) {
            this(message, accountId, accountLabel, elapsedMs, null, "", cause);
        }

        AnimRenderFailedException(
                String message,
                String accountId,
                String accountLabel,
                long elapsedMs,
                Boolean chatDeleted,
                String chatDeleteNote,
                Throwable cause) {
            super(message, cause);
            this.accountId = accountId != null ? accountId : "";
            this.accountLabel = accountLabel != null ? accountLabel : "";
            this.elapsedMs = elapsedMs;
            this.chatDeleted = chatDeleted;
            this.chatDeleteNote = chatDeleteNote != null ? chatDeleteNote : "";
        }
    }

    private AnimVideoResult callMuseVideoWithTelemetry(
            String prompt,
            String aspect,
            int durationSec,
            List<String> refDataUrls,
            String preferredAccountId,
            ComicJob jobOrNull,
            long startedAtMs,
            Consumer<Map<String, Object>> onProgress)
            throws IOException, InterruptedException {
        long t0 = startedAtMs > 0 ? startedAtMs : System.currentTimeMillis();
        String lastAccId = preferredAccountId != null ? preferredAccountId.trim() : "";
        String lastAccLabel = lastAccId.isEmpty() ? "" : resolveAccountLabelById(lastAccId);
        Boolean lastChatDeleted = null;
        String lastChatDeleteNote = "";
        try {
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", "muse-video");
            reqBody.put("prompt", prompt);
            reqBody.put("aspect_ratio", (aspect == null || aspect.isBlank()) ? "9:16" : aspect);
            reqBody.put("duration", normalizeAnimDurationSec(durationSec));
            if (googleAccounts != null) {
                reqBody.put("auto_delete_chat", googleAccounts.isAutoDeleteVideoChat());
            }
            if (!lastAccId.isEmpty()) {
                reqBody.put("account_id", lastAccId);
            }
            if (refDataUrls != null && !refDataUrls.isEmpty()) {
                reqBody.put("images", refDataUrls);
            }

            HttpRequest.Builder reqB = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos"))
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(reqBody)));
            String key = apiKeySupplier.get();
            if (key != null && !key.isBlank()) reqB.header("Authorization", "Bearer " + key);

            HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Muse AI tạo video lỗi (HTTP " + resp.statusCode() + "): " + resp.body());
            }
            Map<String, Object> created = LocalJson.parseObject(resp.body());
            String videoUrl = LocalJson.getString(created, "url", "");
            String taskId = LocalJson.getString(created, "id", LocalJson.getString(created, "task_id", ""));
            String lastReportedStage = "";
            String lastReportedAcc = lastAccId;

            if (videoUrl.isEmpty()) {
                if (taskId.isEmpty()) {
                    throw new IllegalStateException("Muse AI không trả về mã tác vụ video hợp lệ.");
                }
                for (int poll = 0; poll < 180; poll++) {
                    if (jobOrNull != null && (jobOrNull.cancelled.get() || jobOrNull.abortOnError.get())) {
                        throw new InterruptedException(jobOrNull.abortOnError.get()
                                ? "Đã dừng do có cảnh khác bị lỗi."
                                : "Tác vụ đã bị hủy bởi người dùng.");
                    }
                    Thread.sleep(2500);
                    if (jobOrNull != null && (jobOrNull.cancelled.get() || jobOrNull.abortOnError.get())) {
                        throw new InterruptedException(jobOrNull.abortOnError.get()
                                ? "Đã dừng do có cảnh khác bị lỗi."
                                : "Tác vụ đã bị hủy bởi người dùng.");
                    }
                    HttpRequest.Builder gb = HttpRequest.newBuilder()
                            .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/" + taskId))
                            .timeout(Duration.ofSeconds(45))
                            .GET();
                    if (key != null && !key.isBlank()) gb.header("Authorization", "Bearer " + key);
                    HttpResponse<String> gResp = httpClient.send(gb.build(), HttpResponse.BodyHandlers.ofString());
                    if (gResp.statusCode() >= 200 && gResp.statusCode() < 300) {
                        Map<String, Object> st = LocalJson.parseObject(gResp.body());
                        String status = LocalJson.getString(st, "status", "");
                        String pollAccId = LocalJson.getString(st, "account_id", "").trim();
                        String pollAccLabel = LocalJson.getString(st, "account_label", "").trim();
                        if (!pollAccId.isEmpty()) lastAccId = pollAccId;
                        if (!pollAccLabel.isEmpty()) lastAccLabel = pollAccLabel;
                        else if (!lastAccId.isEmpty() && lastAccLabel.isEmpty()) lastAccLabel = resolveAccountLabelById(lastAccId);
                        if (st.get("chat_deleted") instanceof Boolean b) lastChatDeleted = b;
                        String pollDelNote = LocalJson.getString(st, "chat_delete_note", "").trim();
                        if (!pollDelNote.isEmpty()) lastChatDeleteNote = pollDelNote;

                        if (onProgress != null && (!status.equals(lastReportedStage) || !lastAccId.equals(lastReportedAcc) || poll % 2 == 0)) {
                            lastReportedStage = status;
                            lastReportedAcc = lastAccId;
                            Map<String, Object> prog = new LinkedHashMap<>();
                            prog.put("status", "rendering");
                            prog.put("renderStage", status.isEmpty() ? "running" : status);
                            prog.put("renderDurationMs", System.currentTimeMillis() - t0);
                            if (!lastAccId.isEmpty()) prog.put("renderAccountId", lastAccId);
                            if (!lastAccLabel.isEmpty()) prog.put("renderAccountLabel", lastAccLabel);
                            onProgress.accept(prog);
                        }

                        if ("completed".equalsIgnoreCase(status) || "succeeded".equalsIgnoreCase(status)) {
                            videoUrl = LocalJson.getString(st, "url", "");
                            break;
                        }
                        if ("failed".equalsIgnoreCase(status) || "error".equalsIgnoreCase(status)) {
                            String err = LocalJson.getString(st, "error", "Muse Video thất bại");
                            throw new IllegalStateException(err);
                        }
                    }
                }
            }
            if (videoUrl.isEmpty()) {
                throw new IllegalStateException("Muse Video quá thời gian chờ hoặc không trả URL MP4.");
            }
            if (onProgress != null) {
                Map<String, Object> dlProg = new LinkedHashMap<>();
                dlProg.put("status", "rendering");
                dlProg.put("renderStage", "downloading");
                dlProg.put("renderDurationMs", System.currentTimeMillis() - t0);
                if (!lastAccId.isEmpty()) dlProg.put("renderAccountId", lastAccId);
                if (!lastAccLabel.isEmpty()) dlProg.put("renderAccountLabel", lastAccLabel);
                onProgress.accept(dlProg);
            }
            HttpRequest.Builder dlB = HttpRequest.newBuilder().uri(URI.create(videoUrl)).timeout(Duration.ofSeconds(120)).GET();
            if (key != null && !key.isBlank()) dlB.header("Authorization", "Bearer " + key);
            HttpResponse<byte[]> dlResp = httpClient.send(dlB.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (dlResp.statusCode() < 200 || dlResp.statusCode() >= 300 || dlResp.body().length < 256) {
                throw new IllegalStateException("Tải file MP4 từ Muse AI thất bại (HTTP " + dlResp.statusCode() + ").");
            }
            return new AnimVideoResult(
                    dlResp.body(), lastAccId, lastAccLabel, System.currentTimeMillis() - t0,
                    lastChatDeleted, lastChatDeleteNote);
        } catch (InterruptedException ie) {
            throw ie;
        } catch (Exception ex) {
            String msg = ex.getMessage() != null && !ex.getMessage().isBlank() ? ex.getMessage() : ex.getClass().getSimpleName();
            throw new AnimRenderFailedException(
                    msg, lastAccId, lastAccLabel, System.currentTimeMillis() - t0,
                    lastChatDeleted, lastChatDeleteNote, ex);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> uploadAnimationBgm(String projectId, Map<String, Object> body) throws Exception {
        Path dir = resolveProjectDir(projectId);
        if (!Files.isRegularFile(dir.resolve("comic.json"))) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        String dataUrl = body != null ? LocalJson.getString(body, "dataUrl", "").trim() : "";
        String fileName = body != null ? LocalJson.getString(body, "filename", "bgm.mp3").trim() : "bgm.mp3";
        if (dataUrl.isEmpty()) {
            throw new IllegalArgumentException("Thiếu dữ liệu file nhạc nền BGM.");
        }
        int comma = dataUrl.indexOf(',');
        String b64 = comma >= 0 ? dataUrl.substring(comma + 1).trim() : dataUrl;
        byte[] raw = Base64.getDecoder().decode(b64);
        if (raw.length < 256 || raw.length > 35_000_000) {
            throw new IllegalArgumentException("File nhạc nền BGM không hợp lệ (hỗ trợ tối đa 35MB).");
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        String ext = lower.endsWith(".wav") ? ".wav"
                : (lower.endsWith(".m4a") ? ".m4a"
                : (lower.endsWith(".ogg") ? ".ogg" : ".mp3"));
        String baseSlug = slugKey(fileName.replaceFirst("\\.[^.]+$", ""), "custom_bgm");
        Path bgmDir = Files.createDirectories(dir.resolve("anim").resolve("bgm"));
        String rel = "anim/bgm/" + baseSlug + "_" + (System.currentTimeMillis() % 100000) + ext;
        Files.write(dir.resolve(rel), raw);

        String bgmSource = "project:" + rel;
        synchronized (projectLock) {
            Map<String, Object> anim = loadAnimationRaw(dir);
            anim.put("bgmSource", bgmSource);
            anim.put("bgmName", fileName);
            anim.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
        }
        notifyChanged();
        return Map.of(
                "ok", true,
                "bgmSource", bgmSource,
                "bgmName", fileName,
                "bgmUrl", "/comic-media/" + projectId + "/" + rel,
                "animation", loadAnimationView(projectId, dir)
        );
    }

    @SuppressWarnings("unchecked")
    static String resolveSceneVoiceId(Map<String, Object> anim, Map<String, Object> scene, String defaultVoice) {
        String ov = scene != null ? LocalJson.getString(scene, "voiceOverride", "").trim() : "";
        if (!ov.isEmpty()) return ov;
        Map<?, ?> cast = (anim != null && anim.get("voiceCast") instanceof Map<?, ?> vc) ? vc : Map.of();
        String speaker = scene != null ? LocalJson.getString(scene, "speaker", "").trim() : "";
        if (!speaker.isEmpty()) {
            Object v = cast.get(speaker);
            if (v != null && !String.valueOf(v).trim().isEmpty()) return String.valueOf(v).trim();
        }
        Object narr = cast.get("narrator");
        if (narr != null && !String.valueOf(narr).trim().isEmpty()) return String.valueOf(narr).trim();
        return defaultVoice != null ? defaultVoice.trim() : "";
    }

    private static String sha256Hex16(String input) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", digest[i] & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString((input == null ? "" : input).hashCode());
        }
    }

    @SuppressWarnings("unchecked")
    private Path resolveBgmAudioFile(Path dir, String bgmSource) {
        if (bgmSource == null || bgmSource.isBlank()) return null;
        String src = bgmSource.trim();
        if (src.startsWith("project:")) {
            String rel = src.substring("project:".length()).trim();
            if (rel.isEmpty()) return null;
            Path p = dir.resolve(rel).normalize();
            return (p.startsWith(dir) && Files.isRegularFile(p)) ? p : null;
        }
        if (src.startsWith("affiliate:")) {
            String id = src.substring("affiliate:".length()).trim();
            if (id.isEmpty()) return null;
            try {
                Path affDir = comicsRoot.getParent() != null ? comicsRoot.getParent().resolve("affiliate") : Paths.get("data", "affiliate");
                Path musicJson = affDir.resolve("music.json");
                if (Files.isRegularFile(musicJson)) {
                    Map<String, Object> root = readJsonObject(musicJson);
                    if (root.get("tracks") instanceof List<?> tracks) {
                        for (Object o : tracks) {
                            if (!(o instanceof Map<?, ?> tm)) continue;
                            Map<String, Object> t = (Map<String, Object>) tm;
                            if (id.equals(LocalJson.getString(t, "id", ""))) {
                                String fn = LocalJson.getString(t, "filename", LocalJson.getString(t, "file", "")).trim();
                                if (!fn.isEmpty()) {
                                    Path f = affDir.resolve("music").resolve(fn).normalize();
                                    if (f.startsWith(affDir.resolve("music").normalize()) && Files.isRegularFile(f)) return f;
                                }
                                String fp = LocalJson.getString(t, "filePath", LocalJson.getString(t, "path", "")).trim();
                                if (!fp.isEmpty()) {
                                    Path f = Paths.get(fp).normalize();
                                    if (Files.isRegularFile(f)) return f;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> mergeAnimationEpisode(String projectId, Map<String, Object> body) throws Exception {
        String ffmpeg = ComicRenderer.resolveFfmpegExecutable();
        if (ffmpeg == null) {
            throw new IllegalStateException("Máy chưa cài ffmpeg trong PATH hoặc .venv. Bạn vẫn có thể xem và tải từng cảnh MP4 ở danh sách bên dưới.");
        }
        Path dir = resolveProjectDir(projectId);
        Path comicFile = dir.resolve("comic.json");
        if (!Files.isRegularFile(comicFile)) {
            throw new IllegalArgumentException("Không tìm thấy dự án: " + projectId);
        }
        Map<String, Object> comic = readJsonObject(comicFile);
        Map<String, Object> anim = loadAnimationRaw(dir);

        int partFilter = body != null ? Math.max(0, getInt(body, "part", 0)) : 0;
        String audioMode = body != null ? LocalJson.getString(body, "audioMode", LocalJson.getString(anim, "audioMode", "tts")) : "tts";
        String voiceId = body != null ? LocalJson.getString(body, "voice", LocalJson.getString(anim, "voice", "")).trim() : "";
        boolean burnSubtitles = body == null ? !Boolean.FALSE.equals(anim.get("burnSubtitles")) : !Boolean.FALSE.equals(body.get("burnSubtitles"));
        boolean mixNativeSfx = body != null && body.containsKey("mixNativeSfx")
                ? !Boolean.FALSE.equals(body.get("mixNativeSfx"))
                : !Boolean.FALSE.equals(anim.get("mixNativeSfx"));
        double nativeSfxDb = body != null && body.get("nativeSfxDb") instanceof Number n1
                ? n1.doubleValue()
                : (anim.get("nativeSfxDb") instanceof Number n2 ? n2.doubleValue() : -14.0);
        String bgmSource = body != null && body.containsKey("bgmSource")
                ? LocalJson.getString(body, "bgmSource", "").trim()
                : LocalJson.getString(anim, "bgmSource", "").trim();
        double bgmVolumeDb = body != null && body.get("bgmVolumeDb") instanceof Number b1
                ? b1.doubleValue()
                : (anim.get("bgmVolumeDb") instanceof Number b2 ? b2.doubleValue() : -16.0);
        boolean crossfadeSceneCut = body != null && body.containsKey("crossfadeSceneCut")
                ? !Boolean.FALSE.equals(body.get("crossfadeSceneCut"))
                : !Boolean.FALSE.equals(anim.get("crossfadeSceneCut"));
        if (body != null && body.get("voiceCast") instanceof Map<?, ?> vcIn) {
            anim.put("voiceCast", vcIn);
        }
        String aspect = body != null ? LocalJson.getString(body, "aspectRatio", LocalJson.getString(anim, "aspectRatio", "9:16")).trim()
                : LocalJson.getString(anim, "aspectRatio", "9:16");
        if (aspect.isEmpty()) aspect = LocalJson.getString(comic, "aspectRatio", "9:16");

        int w;
        int h;
        if ("16:9".equals(aspect)) { w = 1280; h = 720; }
        else if ("1:1".equals(aspect)) { w = 1080; h = 1080; }
        else if ("3:4".equals(aspect)) { w = 1080; h = 1440; }
        else { w = 1080; h = 1920; }

        if ("tts".equalsIgnoreCase(audioMode) && voiceId.isEmpty()) {
            voiceId = fetchDefaultTtsVoice();
        }

        List<Map<String, Object>> readyScenes = new ArrayList<>();
        if (anim.get("scenes") instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Map<String, Object> sc = (Map<String, Object>) m;
                if (Boolean.FALSE.equals(sc.get("enabled"))) continue;
                if (partFilter > 0 && getInt(sc, "part", 1) != partFilter) continue;
                String vRel = LocalJson.getString(sc, "videoRel", "");
                if (vRel.isEmpty() || !Files.isRegularFile(dir.resolve(vRel))) continue;
                readyScenes.add(sc);
            }
        }
        if (readyScenes.isEmpty()) {
            throw new IllegalStateException("Chưa có cảnh MP4 nào được render xong để ghép phim.");
        }

        Path ttsCacheDir = Files.createDirectories(dir.resolve("anim").resolve("tts"));
        Path workDir = Files.createTempDirectory("comic-anim-");
        try {
            List<Path> normClips = new ArrayList<>();
            List<Double> normDurs = new ArrayList<>();
            List<Boolean> crossfadeBefore = new ArrayList<>();
            List<String> dialogues = new ArrayList<>();
            boolean keepVideoAudio = "native".equalsIgnoreCase(audioMode);
            boolean mixSfxOnTts = "tts".equalsIgnoreCase(audioMode) && mixNativeSfx;
            int ttsCacheHits = 0;

            for (int i = 0; i < readyScenes.size(); i++) {
                Map<String, Object> sc = readyScenes.get(i);
                Path rawClip = dir.resolve(LocalJson.getString(sc, "videoRel", ""));
                String dialogue = LocalJson.getString(sc, "dialogue", "").trim();
                String sceneAudioType = normalizeSceneAudioType(LocalJson.getString(sc, "audioType", ""), dialogue, "");
                boolean isAmbientOnly = "ambient_only".equals(sceneAudioType);
                double sceneDur = Math.max(3.0, getInt(sc, "durationSec", 5));

                Path ttsFile = null;
                if (shouldGenerateTtsForScene(audioMode, sc)) {
                    String sceneVoice = resolveSceneVoiceId(anim, sc, voiceId);
                    if (!sceneVoice.isEmpty()) {
                        String hash = sha256Hex16(sceneVoice + "|" + dialogue);
                        Path cachedTts = ttsCacheDir.resolve("tts_" + hash + ".mp3");
                        if (Files.isRegularFile(cachedTts) && Files.size(cachedTts) > 100) {
                            ttsFile = cachedTts;
                            ttsCacheHits++;
                        } else if (generateComicSpeech(dialogue, sceneVoice, cachedTts)) {
                            ttsFile = cachedTts;
                        }
                    }
                }
                Path normClip = workDir.resolve(String.format("norm_%03d.mp4", i));
                boolean isLinkedJoin = !Boolean.FALSE.equals(anim.get("seamless"))
                        && Boolean.TRUE.equals(sc.get("linkPrevFrame")) && Boolean.TRUE.equals(sc.get("usedStartFrame")) && i > 0;
                boolean sceneKeepFullAudio = shouldKeepFullNativeAudioForScene(audioMode, mixNativeSfx, sc, ttsFile != null);
                double segDur = ComicRenderer.normalizeAnimatedSceneClip(
                        ffmpeg, rawClip, ttsFile, sceneKeepFullAudio, mixSfxOnTts, nativeSfxDb,
                        normClip, w, h, sceneDur, isLinkedJoin ? 0.08 : 0.0);
                normClips.add(normClip);
                normDurs.add(segDur);
                dialogues.add(isAmbientOnly ? "" : dialogue);
                boolean doXfade = i > 0 && crossfadeSceneCut && !Boolean.TRUE.equals(sc.get("linkPrevFrame"));
                crossfadeBefore.add(doXfade);
            }

            Path rawConcat = workDir.resolve("raw_concat.mp4");
            ComicRenderer.ConcatTimelineResult timeline = ComicRenderer.concatAnimatedClipsWithTransitions(
                    ffmpeg, workDir, normClips, normDurs, crossfadeBefore, crossfadeSceneCut ? 0.30 : 0.0, rawConcat);

            StringBuilder srt = new StringBuilder();
            int srtIdx = 1;
            for (int i = 0; i < readyScenes.size(); i++) {
                String dlg = dialogues.get(i);
                if (dlg.isEmpty()) continue;
                double stSec = timeline.clipStartSec().get(i);
                double endSec = stSec + normDurs.get(i);
                if (i + 1 < readyScenes.size()) {
                    double nextStart = timeline.clipStartSec().get(i + 1);
                    if (endSec > nextStart - 0.04) endSec = Math.max(stSec + 0.3, nextStart - 0.04);
                }
                srt.append(srtIdx++).append("\n")
                        .append(formatSrtTime(stSec)).append(" --> ").append(formatSrtTime(endSec)).append("\n")
                        .append(dlg).append("\n\n");
            }

            Path audioMaster = rawConcat;
            Path bgmFile = resolveBgmAudioFile(dir, bgmSource);
            if (bgmFile != null) {
                Path bgmMixed = workDir.resolve("bgm_mixed.mp4");
                try {
                    ComicRenderer.mixBgmWithDucking(ffmpeg, rawConcat, bgmFile, bgmVolumeDb, bgmMixed);
                    audioMaster = bgmMixed;
                } catch (Exception ignored) {
                }
            }

            String safeTitle = slugKey(LocalJson.getString(comic, "title", "comic"), "comic");
            String suffix = "_anim" + (partFilter > 0 ? ("_part_" + partFilter) : "");
            Path outDir = Files.createDirectories(dir.resolve("out"));
            Path srtOut = outDir.resolve(safeTitle + suffix + ".srt");
            Files.writeString(srtOut, srt.toString(), StandardCharsets.UTF_8);

            Path finalMp4 = outDir.resolve(safeTitle + suffix + ".mp4");
            if (burnSubtitles && srt.length() > 0) {
                Files.writeString(workDir.resolve("subs.srt"), srt.toString(), StandardCharsets.UTF_8);
                try {
                    ComicRenderer.burnSubtitlesOnMp4(ffmpeg, workDir, audioMaster, "subs.srt", finalMp4);
                } catch (Exception ignored) {
                    Files.copy(audioMaster, finalMp4, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                Files.copy(audioMaster, finalMp4, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }

            long ts = System.currentTimeMillis();
            String vidRel = "out/" + finalMp4.getFileName();
            String srtRel = "out/" + srtOut.getFileName();
            double totalDur = Math.round(timeline.totalDurationSec() * 10.0) / 10.0;

            synchronized (projectLock) {
                Map<String, Object> fresh = loadAnimationRaw(dir);
                fresh.put("audioMode", audioMode);
                fresh.put("voice", voiceId);
                fresh.put("burnSubtitles", burnSubtitles);
                fresh.put("aspectRatio", aspect);
                fresh.put("mixNativeSfx", mixNativeSfx);
                fresh.put("nativeSfxDb", nativeSfxDb);
                fresh.put("bgmSource", bgmSource);
                fresh.put("bgmVolumeDb", bgmVolumeDb);
                fresh.put("crossfadeSceneCut", crossfadeSceneCut);
                Map<String, Object> eps = fresh.get("episodes") instanceof Map<?, ?> em
                        ? new LinkedHashMap<>((Map<String, Object>) em)
                        : new LinkedHashMap<>();
                Map<String, Object> epMeta = new LinkedHashMap<>();
                epMeta.put("part", partFilter);
                epMeta.put("videoRel", vidRel);
                epMeta.put("srtRel", srtRel);
                epMeta.put("filename", finalMp4.getFileName().toString());
                epMeta.put("durationSec", totalDur);
                epMeta.put("segmentCount", normClips.size());
                epMeta.put("ttsCacheHits", ttsCacheHits);
                epMeta.put("bgmApplied", bgmFile != null);
                epMeta.put("updatedAt", ts);
                eps.put(String.valueOf(partFilter), epMeta);
                fresh.put("episodes", eps);
                fresh.put("updatedAt", ts);
                writeJsonFile(dir.resolve("anim").resolve("animation.json"), fresh);
            }
            notifyChanged();

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ok", true);
            resp.put("part", partFilter);
            resp.put("videoUrl", "/comic-media/" + projectId + "/" + vidRel + "?t=" + ts);
            resp.put("srtUrl", "/comic-media/" + projectId + "/" + srtRel + "?t=" + ts);
            resp.put("filename", finalMp4.getFileName().toString());
            resp.put("durationSec", totalDur);
            resp.put("segmentCount", normClips.size());
            resp.put("ttsCacheHits", ttsCacheHits);
            resp.put("bgmApplied", bgmFile != null);
            resp.put("animation", loadAnimationView(projectId, dir));
            return resp;
        } finally {
            try (var s = Files.walk(workDir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            } catch (Exception ignored) {
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> collectPageIdsForPart(Map<String, Object> comic, int partFilter) {
        List<String> out = new ArrayList<>();
        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                Map<String, Object> pg = (Map<String, Object>) pm;
                String id = LocalJson.getString(pg, "id", "");
                if (id.isEmpty()) continue;
                int p = "cover".equals(id) ? 1 : getInt(pg, "part", 1);
                if (p == partFilter) out.add(id);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static boolean isFirstPageOfPart(Map<String, Object> comic, String targetId, int partNum) {
        if (!(comic.get("pages") instanceof List<?> pages)) return false;
        for (Object o : pages) {
            if (!(o instanceof Map<?, ?> pm)) continue;
            Map<String, Object> pg = (Map<String, Object>) pm;
            String id = LocalJson.getString(pg, "id", "");
            if ("cover".equals(id)) continue;
            if (getInt(pg, "part", 1) == partNum) {
                return id.equals(targetId);
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static String findPrevPartLastPageId(Map<String, Object> comic, int currentPart) {
        if (currentPart <= 1 || !(comic.get("pages") instanceof List<?> pages)) return "";
        int prevPart = currentPart - 1;
        String lastId = "";
        for (Object o : pages) {
            if (!(o instanceof Map<?, ?> pm)) continue;
            Map<String, Object> pg = (Map<String, Object>) pm;
            String id = LocalJson.getString(pg, "id", "");
            if ("cover".equals(id)) continue;
            if (getInt(pg, "part", 1) == prevPart) {
                lastId = id;
            }
        }
        return lastId;
    }

    public Path resolveMediaFile(String projectId, String relPath) {
        if (relPath == null || relPath.contains("..")) return null;
        try {
            Path dir = resolveProjectDir(projectId);
            Path target = dir.resolve(relPath).normalize();
            if (!target.startsWith(dir) || !Files.isRegularFile(target)) return null;
            return target;
        } catch (Exception ignored) {
            return null;
        }
    }

    public byte[] readMediaBytes(String projectId, String relPath) throws IOException {
        Path target = resolveMediaFile(projectId, relPath);
        return target != null ? Files.readAllBytes(target) : null;
    }

    // ==================== INTERNAL HELPERS ====================

    private void routeCapability(String cap, String accId, String prxId) {
        CapabilityRouter r = this.capabilityRouter;
        if (r != null) {
            try {
                r.route(cap, accId != null ? accId : "", prxId != null ? prxId : "");
            } catch (ProxyShieldService.ShieldBlockedException e) {
                throw e;
            } catch (Exception ignored) {
            }
        }
    }

    private String callMuseChat(Map<String, Object> chatBody) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(chatBody)));
        String key = apiKeySupplier.get();
        if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key);
        HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Muse AI lỗi viết kịch bản (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        Map<String, Object> root = LocalJson.parseObject(resp.body());
        if (root.get("choices") instanceof List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> c0 && c0.get("message") instanceof Map<?, ?> msg) {
            Object content = msg.get("content");
            if (content != null) return String.valueOf(content);
        }
        throw new IllegalStateException("Không đọc được phản hồi kịch bản từ Muse AI.");
    }

    private byte[] callMuseImageBytes(String prompt, String aspect, List<String> refDataUrls, String preferredAccountId)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "muse-image");
        body.put("prompt", prompt);
        body.put("aspect_ratio", aspect == null || aspect.isBlank() ? "9:16" : aspect);
        body.put("n", 1);
        body.put("response_format", "url");
        if (preferredAccountId != null && !preferredAccountId.isBlank()) {
            body.put("account_id", preferredAccountId.trim());
        }
        if (refDataUrls != null && !refDataUrls.isEmpty()) {
            body.put("images", refDataUrls);
        }

        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/images/generations"))
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)));
        String key = apiKeySupplier.get();
        if (key != null && !key.isBlank()) reqB.header("Authorization", "Bearer " + key);

        HttpResponse<String> resp = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
                break;
            } catch (IOException ioEx) {
                if (attempt == 1) throw ioEx;
                Thread.sleep(200);
            }
        }
        if (resp == null || resp.statusCode() < 200 || resp.statusCode() >= 300) {
            int code = resp != null ? resp.statusCode() : 0;
            String errBody = resp != null ? resp.body() : "No response";
            throw new IllegalStateException("Muse AI vẽ ảnh lỗi (HTTP " + code + "): " + errBody);
        }
        Map<String, Object> root = LocalJson.parseObject(resp.body());
        if (root.get("data") instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> item) {
            Object urlObj = item.get("url");
            if (urlObj != null) {
                String u = String.valueOf(urlObj);
                HttpRequest dl = HttpRequest.newBuilder().uri(URI.create(u)).timeout(Duration.ofSeconds(45)).GET().build();
                HttpResponse<byte[]> dlResp = httpClient.send(dl, HttpResponse.BodyHandlers.ofByteArray());
                if (dlResp.statusCode() == 200 && dlResp.body().length > 0) return dlResp.body();
            }
            Object b64Obj = item.get("b64_json");
            if (b64Obj != null) {
                return Base64.getDecoder().decode(String.valueOf(b64Obj));
            }
        }
        throw new IllegalStateException("Muse AI không trả về dữ liệu ảnh hợp lệ.");
    }

    @SuppressWarnings("unchecked")
    private List<String> collectSheetKeysRound(
            Map<String, Object> comic, Map<String, Object> man, List<String> filter, boolean force, boolean roundOne) {
        List<String> keys = new ArrayList<>();
        if (comic.get("characters") instanceof Map<?, ?> chars) {
            for (var ce : chars.entrySet()) {
                String ck = String.valueOf(ce.getKey());
                if (ce.getValue() instanceof Map<?, ?> cm && cm.get("looks") instanceof Map<?, ?> looks) {
                    int idx = 0;
                    for (Object lk : looks.keySet()) {
                        String k = ck + "@" + lk;
                        boolean wantThisRound = roundOne ? (idx == 0) : (idx > 0);
                        idx++;
                        if (!wantThisRound) continue;
                        if (!filter.isEmpty() && !filter.contains(k)) continue;
                        if (force || !haveAsset(findDirForMan(man, comic), man, k)) keys.add(k);
                    }
                }
            }
        }
        if (roundOne) {
            if (comic.get("locations") instanceof Map<?, ?> locs) {
                for (Object k : locs.keySet()) {
                    String ks = String.valueOf(k);
                    if (!filter.isEmpty() && !filter.contains(ks)) continue;
                    if (force || !haveAsset(findDirForMan(man, comic), man, ks)) keys.add(ks);
                }
            }
            if (comic.get("props") instanceof Map<?, ?> props) {
                for (Object k : props.keySet()) {
                    String ks = String.valueOf(k);
                    if (!filter.isEmpty() && !filter.contains(ks)) continue;
                    if (force || !haveAsset(findDirForMan(man, comic), man, ks)) keys.add(ks);
                }
            }
        }
        return keys;
    }

    private Path findDirForMan(Map<String, Object> man, Map<String, Object> comic) {
        String id = LocalJson.getString(comic, "id", "");
        return id.isEmpty() ? comicsRoot : comicsRoot.resolve(id);
    }

    @SuppressWarnings("unchecked")
    private List<String> collectPageKeys(Map<String, Object> comic, Map<String, Object> man, List<String> filter, boolean force) {
        List<String> keys = new ArrayList<>();
        Path dir = findDirForMan(man, comic);
        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                String id = LocalJson.getString((Map<String, Object>) pm, "id", "");
                if (id.isEmpty()) continue;
                if (!filter.isEmpty() && !filter.contains(id)) continue;
                if (force || !haveAsset(dir, man, id)) keys.add(id);
            }
        }
        return keys;
    }

    @SuppressWarnings("unchecked")
    private boolean hasPageId(Map<String, Object> comic, String target) {
        return findPageById(comic, target) != null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> findPageById(Map<String, Object> comic, String id) {
        if (comic.get("pages") instanceof List<?> pages) {
            for (Object o : pages) {
                if (o instanceof Map<?, ?> pm && id.equals(LocalJson.getString((Map<String, Object>) pm, "id", ""))) {
                    return (Map<String, Object>) pm;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeComicProject(Map<String, Object> in, Map<String, Object> existing) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", LocalJson.getString(in, "title", LocalJson.getString(existing, "title", "Truyện mới")));
        out.put("language", LocalJson.getString(in, "language", LocalJson.getString(existing, "language", "Vietnamese")));
        out.put("aspectRatio", LocalJson.getString(in, "aspectRatio", LocalJson.getString(existing, "aspectRatio", "9:16")));
        out.put("visualStyle", LocalJson.getString(in, "visualStyle", LocalJson.getString(existing, "visualStyle", "")));
        out.put("storyInput", LocalJson.getString(in, "storyInput", LocalJson.getString(existing, "storyInput", "")));
        out.put("fidelity", LocalJson.getString(in, "fidelity", LocalJson.getString(existing, "fidelity", "")));
        boolean textless = in.containsKey("textlessPages")
                ? Boolean.TRUE.equals(in.get("textlessPages"))
                : Boolean.TRUE.equals(existing.get("textlessPages"));
        out.put("textlessPages", textless);
        if (in.get("scriptPlan") instanceof Map<?, ?> sp) {
            out.put("scriptPlan", sp);
        } else if (existing.get("scriptPlan") instanceof Map<?, ?> esp) {
            out.put("scriptPlan", esp);
        }
        out.put("beats", in.get("beats") instanceof List<?> bl ? bl : existing.getOrDefault("beats", List.of()));
        out.put("characters", in.get("characters") instanceof Map<?, ?> cm ? cm : existing.getOrDefault("characters", Map.of()));
        out.put("locations", in.get("locations") instanceof Map<?, ?> lm ? lm : existing.getOrDefault("locations", Map.of()));
        out.put("props", in.get("props") instanceof Map<?, ?> pm ? pm : existing.getOrDefault("props", Map.of()));
        out.put("parts", in.get("parts") instanceof Map<?, ?> ptm ? ptm : existing.getOrDefault("parts", Map.of()));

        List<Map<String, Object>> normPages = new ArrayList<>();
        String anchor = LocalJson.getString(in, "anchor", LocalJson.getString(existing, "anchor", "1-01"));
        String firstStoryId = "";
        if (in.get("pages") instanceof List<?> rawPages) {
            for (Object o : rawPages) {
                if (!(o instanceof Map<?, ?> rawPg)) continue;
                Map<String, Object> pg = new LinkedHashMap<>((Map<String, Object>) rawPg);
                String pid = LocalJson.getString(pg, "id", "");
                if (!"cover".equals(pid) && firstStoryId.isEmpty()) firstStoryId = pid;
                if (pg.get("panels") instanceof List<?> rawPanels && !rawPanels.isEmpty()) {
                    List<String> ps = new ArrayList<>();
                    for (Object pItem : rawPanels) ps.add(String.valueOf(pItem));
                    String layout = LocalJson.getString(pg, "layout", "1-2");
                    LayoutDef def = LAYOUTS.get(layout);
                    if (def == null || def.panelCount() != ps.size()) {
                        layout = matchLayoutByPanelCount(ps.size());
                        int needed = LAYOUTS.get(layout).panelCount();
                        while (ps.size() < needed) ps.add("Reaction shot showing character emotion cleanly.");
                        if (ps.size() > needed) ps = new ArrayList<>(ps.subList(0, needed));
                    }
                    pg.put("layout", layout);
                    pg.put("panels", ps);
                }
                normPages.add(pg);
            }
        } else if (existing.get("pages") instanceof List<?> exPages) {
            for (Object o : exPages) {
                if (o instanceof Map<?, ?> rawPg) normPages.add(new LinkedHashMap<>((Map<String, Object>) rawPg));
            }
        }
        if ((anchor.isBlank() || !findPageInList(normPages, anchor)) && !firstStoryId.isEmpty()) {
            anchor = firstStoryId;
        }
        out.put("anchor", anchor);
        out.put("pages", normPages);
        return out;
    }

    private static boolean findPageInList(List<Map<String, Object>> pages, String id) {
        for (Map<String, Object> p : pages) {
            if (id.equals(LocalJson.getString(p, "id", ""))) return true;
        }
        return false;
    }

    private static String matchLayoutByPanelCount(int cnt) {
        if (cnt <= 1) return "splash";
        if (cnt >= 4) return "2x2";
        return "1-2";
    }

    private static List<String> extractQuotedTexts(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        Matcher m = QUOTE_PATTERN.matcher(text);
        while (m.find()) {
            String q = m.group(1) != null ? m.group(1) : m.group(2);
            if (q != null && !q.isBlank()) out.add(q.trim());
        }
        return out;
    }

    private static final Pattern NON_SPOKEN_PREFIX_PATTERN = Pattern.compile(
            "(?:sound\\s*effects?|sfx|onomatopoeia|ambient(?:\\s+sound)?|environment(?:al)?|layout|sign(?:board)?|label|banner|title\\s+lettering|âm\\s*thanh|tiếng\\s*động|tiếng\\s*môi\\s*trường|môi\\s*trường|bố\\s*cục|biển\\s*hiệu|nhãn)\\s*[:\\-–]?\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern PURE_SFX_OR_LABEL_PATTERN = Pattern.compile(
            "^(?:[.\\-–—!?~…\\s]+|(?:két|rầm|bốp|vù|xoẹt|bùm|cộp|lộc\\s*cộc|vo\\s*ve|xào\\s*xạc|tách|cạch|phập|ầm|vút|crack|snap|boom|whoosh|bam|thud|creak|buzz|drip|hiss|splash|clang|shing|rustle)[!?….~\\s]*|(?:bối\\s*cảnh|địa\\s*điểm|thời\\s*gian|bố\\s*cục|cảnh\\s+\\d+|scene\\s+\\d+|location|setting)\\s*[:\\-–].*)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    static boolean isNonSpokenSfxOrLayoutText(String quotedText) {
        if (quotedText == null || quotedText.isBlank()) return true;
        String t = quotedText.trim();
        if (PURE_SFX_OR_LABEL_PATTERN.matcher(t).matches()) return true;
        // All-caps 1-2 short exclamation words like "BOOM!" / "KÉT!" / "CRACK!"
        String lettersOnly = t.replaceAll("[^\\p{L}\\s]", "").trim();
        if (!lettersOnly.isEmpty() && lettersOnly.length() <= 14
                && lettersOnly.equals(lettersOnly.toUpperCase(Locale.ROOT))
                && !lettersOnly.equals(lettersOnly.toLowerCase(Locale.ROOT))
                && lettersOnly.split("\\s+").length <= 2
                && (t.endsWith("!") || t.endsWith("...") || t.endsWith("…"))) {
            return true;
        }
        return false;
    }

    /**
     * Trich chi loi thoai / doc thoai / dan truyen (BO QUA Sound effect, SFX, nhan bo cuc/moi truong).
     */
    static List<String> extractSpokenDialogueQuotes(String panelDesc) {
        List<String> out = new ArrayList<>();
        if (panelDesc == null || panelDesc.isBlank()) return out;
        Matcher m = QUOTE_PATTERN.matcher(panelDesc);
        while (m.find()) {
            String q = m.group(1) != null ? m.group(1) : m.group(2);
            if (q == null || q.isBlank()) continue;
            String trimmed = q.trim();
            int prefixStart = Math.max(0, m.start() - 42);
            String before = panelDesc.substring(prefixStart, m.start());
            if (NON_SPOKEN_PREFIX_PATTERN.matcher(before).find()) continue;
            if (isNonSpokenSfxOrLayoutText(trimmed)) continue;
            out.add(trimmed);
        }
        return out;
    }

    static String normalizeSceneAudioType(String raw, String dialogue, String visualDesc) {
        String s = raw != null ? raw.trim().toLowerCase(Locale.ROOT) : "";
        if ("ambient_only".equals(s) || "ambient".equals(s) || "silent".equals(s) || "sfx".equals(s) || "sfx_only".equals(s) || "environment".equals(s)) {
            return "ambient_only";
        }
        if ("narration".equals(s) || "narrator".equals(s) || "voiceover".equals(s)) {
            return (dialogue == null || dialogue.isBlank()) ? "ambient_only" : "narration";
        }
        if ("dialogue".equals(s) || "speech".equals(s) || "spoken".equals(s)) {
            return (dialogue == null || dialogue.isBlank()) ? "ambient_only" : "dialogue";
        }
        if (dialogue == null || dialogue.isBlank()) {
            return "ambient_only";
        }
        String vd = visualDesc != null ? visualDesc.toLowerCase(Locale.ROOT) : "";
        if ((vd.contains("caption box") || vd.contains("narration") || vd.contains("narrator"))
                && !vd.contains("speech bubble") && !vd.contains("thought bubble")) {
            return "narration";
        }
        return "dialogue";
    }

    static String buildFallbackAmbientSfx(String visualDesc) {
        String low = visualDesc != null ? visualDesc.toLowerCase(Locale.ROOT) : "";
        List<String> cues = new ArrayList<>();
        if (low.contains("candle") || low.contains("flame") || low.contains("fire") || low.contains("nến")) {
            cues.add("soft crackling candle flame");
        }
        if (low.contains("rain") || low.contains("storm") || low.contains("mưa")) {
            cues.add("gentle rainfall and distant thunder");
        }
        if (low.contains("wind") || low.contains("mountain") || low.contains("mist") || low.contains("cloud") || low.contains("gió")) {
            cues.add("soft wind rustling robes and foliage");
        }
        if (low.contains("night") || low.contains("cicada") || low.contains("mosquito") || low.contains("đêm") || low.contains("muỗi")) {
            cues.add("distant summer night cicadas and quiet room tone");
        }
        if (low.contains("sword") || low.contains("energy") || low.contains("rune") || low.contains("aura") || low.contains("hologram") || low.contains("magic") || low.contains("linh khí")) {
            cues.add("subtle mystical energy hum and airy shimmer");
        }
        if (low.contains("wood") || low.contains("desk") || low.contains("room") || low.contains("cobweb") || low.contains("door") || low.contains("phòng")) {
            cues.add("quiet wooden interior ambience and faint creak");
        }
        if (low.contains("city") || low.contains("street") || low.contains("neon") || low.contains("hospital")) {
            cues.add("soft distant urban ambient hum");
        }
        if (cues.isEmpty()) {
            cues.add("subtle natural environmental ambience and gentle cloth movement");
        }
        return String.join(", ", cues.subList(0, Math.min(2, cues.size())));
    }

    static boolean shouldGenerateTtsForScene(String globalAudioMode, Map<String, Object> scene) {
        if (!"tts".equalsIgnoreCase(globalAudioMode) || scene == null) return false;
        String dlg = LocalJson.getString(scene, "dialogue", "").trim();
        String aType = normalizeSceneAudioType(LocalJson.getString(scene, "audioType", ""), dlg, "");
        return !"ambient_only".equals(aType) && !dlg.isEmpty();
    }

    static boolean shouldKeepFullNativeAudioForScene(String globalAudioMode, boolean mixNativeSfx, Map<String, Object> scene, boolean hasTts) {
        if ("native".equalsIgnoreCase(globalAudioMode)) return true;
        if (hasTts) return false;
        String dlg = scene != null ? LocalJson.getString(scene, "dialogue", "").trim() : "";
        String aType = normalizeSceneAudioType(scene != null ? LocalJson.getString(scene, "audioType", "") : "", dlg, "");
        return "ambient_only".equals(aType) || mixNativeSfx;
    }

    @SuppressWarnings("unchecked")
    private String resolveRefLabel(Map<String, Object> comic, String ref) {
        if (ref.contains("@")) {
            String[] ps = ref.split("@", 2);
            if (comic.get("characters") instanceof Map<?, ?> chars && chars.get(ps[0]) instanceof Map<?, ?> cm) {
                return LocalJson.getString((Map<String, Object>) cm, "name", ps[0]) + " (" + ps[1] + ")";
            }
            return ref;
        }
        if (comic.get("locations") instanceof Map<?, ?> locs && locs.get(ref) instanceof Map<?, ?> lm) {
            return LocalJson.getString((Map<String, Object>) lm, "name", ref);
        }
        if (comic.get("props") instanceof Map<?, ?> props && props.get(ref) instanceof Map<?, ?> pm) {
            return LocalJson.getString((Map<String, Object>) pm, "name", ref);
        }
        return ref;
    }

    private String toDataUrl(Path file) throws IOException {
        return ComicRenderer.encodeCompactRefDataUrl(file, 1280, 260_000L);
    }

    private Path resolveProjectDir(String projectId) {
        String safe = sanitizeProjectId(projectId);
        if (safe.isEmpty()) throw new IllegalArgumentException("Mã dự án không hợp lệ.");
        Path dir = comicsRoot.resolve(safe).normalize();
        if (!dir.startsWith(comicsRoot)) throw new IllegalArgumentException("Đường dẫn dự án không hợp lệ.");
        return dir;
    }

    private String sanitizeProjectId(String raw) {
        if (raw == null) return "";
        return raw.trim().replaceAll("[^a-zA-Z0-9_-]", "");
    }

    private static String slugKey(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String s = java.text.Normalizer.normalize(raw.trim().toLowerCase(), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        if (s.isEmpty()) return fallback;
        return s.length() > 32 ? s.substring(0, 32) : s;
    }

    private Map<String, Object> loadManifest(Path dir) {
        Path mp = dir.resolve("img").resolve("manifest.json");
        if (!Files.isRegularFile(mp)) return new LinkedHashMap<>();
        try {
            return new LinkedHashMap<>(readJsonObject(mp));
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    private boolean haveAsset(Path dir, Map<String, Object> man, String key) {
        Path f = resolveAssetFile(dir, man, key);
        return f != null && Files.isRegularFile(f);
    }

    @SuppressWarnings("unchecked")
    private Path resolveAssetFile(Path dir, Map<String, Object> man, String key) {
        if (man != null && man.get(key) instanceof Map<?, ?> entry) {
            String rel = LocalJson.getString((Map<String, Object>) entry, "path", "");
            if (!rel.isEmpty()) return dir.resolve(rel).normalize();
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private String buildMediaUrl(String projectId, Map<String, Object> man, String key) {
        if (man.get(key) instanceof Map<?, ?> entry) {
            String rel = LocalJson.getString((Map<String, Object>) entry, "path", "");
            if (!rel.isEmpty()) {
                long ts = getLong((Map<String, Object>) entry, "updatedAt", 0L);
                return "/comic-media/" + projectId + "/" + rel + (ts > 0 ? "?t=" + ts : "");
            }
        }
        return "";
    }

    private static Map<String, Object> readJsonObject(Path p) throws IOException {
        return LocalJson.parseObject(Files.readString(p, StandardCharsets.UTF_8));
    }

    private static void writeJsonFile(Path p, Object data) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, LocalJson.stringify(data), StandardCharsets.UTF_8);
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

    private static int getInt(Map<String, Object> m, String k, int fallback) {
        Object v = m != null ? m.get(k) : null;
        return v instanceof Number n ? n.intValue() : fallback;
    }

    private static long getLong(Map<String, Object> m, String k, long fallback) {
        Object v = m != null ? m.get(k) : null;
        return v instanceof Number n ? n.longValue() : fallback;
    }
}
