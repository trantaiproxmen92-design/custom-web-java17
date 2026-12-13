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

    private final Object projectLock = new Object();
    private final ExecutorService jobExecutor = Executors.newFixedThreadPool(2, r -> {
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
            assets.put(e.getKey(), entry);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("projectId", projectId);
        res.put("comic", comic);
        res.put("assets", assets);
        res.put("estimate", computeEstimate(dir, comic, man));
        res.put("proof", proof);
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

    @SuppressWarnings("unchecked")
    public Map<String, Object> generateScript(Map<String, Object> req) throws Exception {
        String title = LocalJson.getString(req, "title", "Truyện tranh mới").trim();
        String storyInput = LocalJson.getString(req, "storyInput", "").trim();
        String mode = LocalJson.getString(req, "mode", "idea").trim();
        String visualStyle = LocalJson.getString(req, "visualStyle",
                "Modern Vietnamese manhwa/webtoon color art, clean linework, expressive faces, soft cel shading, NOT photorealistic").trim();
        String language = LocalJson.getString(req, "language", "Vietnamese").trim();
        String aspectRatio = LocalJson.getString(req, "aspectRatio", "9:16").trim();
        int partCount = Math.max(1, Math.min(getInt(req, "partCount", 1), 6));
        int pagesPerPart = Math.max(3, Math.min(getInt(req, "pagesPerPart", 8), 20));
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
        if ("continue_part".equals(mode) && baseComic != null) {
            int nextPart = (baseComic.get("parts") instanceof Map<?, ?> pm ? pm.size() : 0) + 1;
            userPrompt.append("HÃY VIẾT TIẾP PHẦN ").append(nextPart).append(" CHO BỘ TRUYỆN ĐANG CÓ!\n")
                    .append("Tiêu đề: ").append(LocalJson.getString(baseComic, "title", title)).append("\n")
                    .append("Giữ NGUYÊN các key `characters`, `locations`, `props` cũ nếu dùng lại (và có thể thêm nhân vật/look/bối cảnh mới):\n")
                    .append("Nhân vật/Bối cảnh hiện có: ").append(LocalJson.stringify(Map.of(
                            "characters", baseComic.getOrDefault("characters", Map.of()),
                            "locations", baseComic.getOrDefault("locations", Map.of()),
                            "props", baseComic.getOrDefault("props", Map.of()),
                            "parts", baseComic.getOrDefault("parts", Map.of())
                    ))).append("\n")
                    .append("Yêu cầu diễn biến tiếp theo cho Phần ").append(nextPart).append(":\n").append(storyInput).append("\n")
                    .append("Chỉ cần trả về JSON gồm `beats`, `characters`, `locations`, `props`, `parts` (key \"").append(nextPart)
                    .append("\"), và `pages` của phần mới (id \"").append(nextPart).append("-01\"..\").\n");
        } else {
            userPrompt.append("Tạo kịch bản truyện tranh hoàn chỉnh từ thông tin sau:\n")
                    .append("- Tiêu đề gợi ý: ").append(title).append("\n")
                    .append("- Ngôn ngữ bóng thoại: ").append(language).append("\n")
                    .append("- Tỉ lệ khung hình: ").append(aspectRatio).append("\n")
                    .append("- Phong cách hình ảnh (visualStyle): ").append(visualStyle).append("\n")
                    .append("- Số phần: ").append(partCount).append(" phần, mỗi phần ~").append(pagesPerPart).append(" trang truyện (+ trang bìa `cover` ở đầu).\n");
            if (vaultContext.length() > 0) {
                userPrompt.append("- Nhân vật bắt buộc lấy từ Kho Nhân Vật (hãy giữ đúng `key` của họ trong mục `characters`, dịch ngoại hình sang tiếng Anh vào `appearance` và tách trang phục vào `looks`):\n")
                        .append(vaultContext);
            }
            userPrompt.append("- Ý tưởng / Nội dung nguồn:\n").append(storyInput).append("\n");
        }
        userPrompt.append("\n").append(layoutRule);

        routeCapability("chat", preferredAcc, preferredProxy);
        Map<String, Object> chatBody = new LinkedHashMap<>();
        chatBody.put("model", "muse-spark");
        chatBody.put("stream", false);
        chatBody.put("temperature", 0.7);
        chatBody.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt.toString())
        ));

        String rawReply = callMuseChat(chatBody);
        Map<String, Object> parsed = parseJsonFromAssistant(rawReply);

        Map<String, Object> mergedInput;
        if ("continue_part".equals(mode) && baseComic != null) {
            mergedInput = mergeContinuedPart(baseComic, parsed);
        } else {
            mergedInput = parsed;
            if (LocalJson.getString(mergedInput, "title", "").isBlank()) mergedInput.put("title", title);
            if (LocalJson.getString(mergedInput, "visualStyle", "").isBlank()) mergedInput.put("visualStyle", visualStyle);
            mergedInput.put("language", language);
            mergedInput.put("aspectRatio", aspectRatio);
            mergedInput.put("storyInput", storyInput);
        }

        // Gan thong tin Vault tag/imageUrl neu khop key
        linkVaultCharacters(mergedInput, vaultByCleanKey, vaultChars);

        String targetPid = existingProjectId.isEmpty()
                ? (slugKey(LocalJson.getString(mergedInput, "title", "truyen"), "comic") + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 6))
                : existingProjectId;
        return saveProject(targetPid, mergedInput);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mergeContinuedPart(Map<String, Object> baseComic, Map<String, Object> cont) {
        Map<String, Object> merged = new LinkedHashMap<>(baseComic);

        List<Object> beats = new ArrayList<>();
        if (baseComic.get("beats") instanceof List<?> bl) beats.addAll(bl);
        if (cont.get("beats") instanceof List<?> cl) beats.addAll(cl);
        merged.put("beats", beats);

        Map<String, Object> chars = new LinkedHashMap<>();
        if (baseComic.get("characters") instanceof Map<?, ?> bm) bm.forEach((k, v) -> chars.put(String.valueOf(k), v));
        if (cont.get("characters") instanceof Map<?, ?> cm) {
            cm.forEach((k, v) -> {
                String ks = String.valueOf(k);
                if (chars.get(ks) instanceof Map<?, ?> existingChar && v instanceof Map<?, ?> newChar) {
                    Map<String, Object> combined = new LinkedHashMap<>((Map<String, Object>) existingChar);
                    Map<String, Object> looks = new LinkedHashMap<>();
                    if (existingChar.get("looks") instanceof Map<?, ?> el) el.forEach((lk, lv) -> looks.put(String.valueOf(lk), lv));
                    if (newChar.get("looks") instanceof Map<?, ?> nl) nl.forEach((lk, lv) -> looks.putIfAbsent(String.valueOf(lk), lv));
                    combined.put("looks", looks);
                    chars.put(ks, combined);
                } else {
                    chars.put(ks, v);
                }
            });
        }
        merged.put("characters", chars);

        Map<String, Object> locs = new LinkedHashMap<>();
        if (baseComic.get("locations") instanceof Map<?, ?> bl) bl.forEach((k, v) -> locs.put(String.valueOf(k), v));
        if (cont.get("locations") instanceof Map<?, ?> cl) cl.forEach((k, v) -> locs.putIfAbsent(String.valueOf(k), v));
        merged.put("locations", locs);

        Map<String, Object> props = new LinkedHashMap<>();
        if (baseComic.get("props") instanceof Map<?, ?> bp) bp.forEach((k, v) -> props.put(String.valueOf(k), v));
        if (cont.get("props") instanceof Map<?, ?> cp) cp.forEach((k, v) -> props.putIfAbsent(String.valueOf(k), v));
        merged.put("props", props);

        Map<String, Object> parts = new LinkedHashMap<>();
        if (baseComic.get("parts") instanceof Map<?, ?> bp) bp.forEach((k, v) -> parts.put(String.valueOf(k), v));
        if (cont.get("parts") instanceof Map<?, ?> cp) cp.forEach((k, v) -> parts.put(String.valueOf(k), v));
        merged.put("parts", parts);

        List<Object> pages = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        if (baseComic.get("pages") instanceof List<?> bp) {
            for (Object o : bp) {
                pages.add(o);
                if (o instanceof Map<?, ?> pm) seenIds.add(LocalJson.getString((Map<String, Object>) pm, "id", ""));
            }
        }
        if (cont.get("pages") instanceof List<?> cp) {
            for (Object o : cp) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                String id = LocalJson.getString((Map<String, Object>) pm, "id", "");
                if ("cover".equals(id) || seenIds.contains(id)) continue;
                pages.add(o);
            }
        }
        merged.put("pages", pages);
        return merged;
    }

    @SuppressWarnings("unchecked")
    private void linkVaultCharacters(
            Map<String, Object> comic,
            Map<String, Map<String, Object>> vaultByKey,
            List<Map<String, Object>> vaultChars) {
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
                // Tim theo ten gan dung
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

    @SuppressWarnings("unchecked")
    public static String buildPagePrompt(String style, String lang, String aspectRatio, Map<String, Object> pageSpec, String legend) {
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
                sb.append("Panel ").append(i + 1).append(" (").append(cellDesc).append("): ")
                        .append(panels.get(i)).append("\n");
            }
            body = sb.toString();
        } else {
            body = LocalJson.getString(pageSpec, "p", "") + "\n";
        }

        String lettering = "LETTERING: all text in " + lang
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
        volatile String status = "queued";
        volatile int total = 0;
        volatile int done = 0;
        volatile int failed = 0;
        volatile String currentKey = "";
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
            log("✓ Xong " + key);
        }

        synchronized void markFailed(String key, String err) {
            failed++;
            lastError = key + ": " + err;
            log("✗ Lỗi " + key + ": " + err);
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
            m.put("lastError", lastError);
            m.put("logs", new ArrayList<>(logs));
            m.put("startedAt", startedAt);
            m.put("finishedAt", finishedAt);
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
        String accId = reqBody != null ? LocalJson.getString(reqBody, "account_id", "").trim() : "";
        String prxId = reqBody != null ? LocalJson.getString(reqBody, "proxy_id", "").trim() : "";

        ComicJob job = new ComicJob(projectId, action);
        jobs.put(job.id, job);
        activeJobByProject.put(projectId, job.id);

        jobExecutor.submit(() -> runJobInternal(job, dir, keys, accId, prxId));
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
    private void runJobInternal(ComicJob job, Path dir, List<String> targetKeys, String accId, String prxId) {
        job.status = "running";
        notifyChanged();
        try {
            Map<String, Object> comic = readJsonObject(dir.resolve("comic.json"));
            Map<String, Object> man = new ConcurrentHashMap<>(loadManifest(dir));
            boolean force = "redo".equalsIgnoreCase(job.action) || Boolean.TRUE.equals(targetKeys.contains("__force__"));
            List<String> cleanKeys = targetKeys.stream().filter(k -> !"__force__".equals(k)).toList();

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
            }

            if (job.cancelled.get()) {
                job.status = "cancelled";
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
        int workers = Math.max(1, Math.min(pending.size(), Math.min(freeAccs, 6)));
        if (workers == 1) {
            for (String key : pending) {
                if (job.cancelled.get()) break;
                job.currentKey = key;
                job.log("Đang vẽ (trực tiếp không proxy): " + key + "...");
                notifyChanged();
                try {
                    renderSingleKey(dir, comic, man, key, accId, force);
                    job.markDone(key);
                } catch (Exception ex) {
                    job.markFailed(key, ex.getMessage());
                }
                notifyChanged();
            }
            return;
        }

        Set<String> inFlightKeys = ConcurrentHashMap.newKeySet();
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
                    inFlightKeys.add(key);
                    updateConcurrentCurrentKey(job, inFlightKeys);
                    job.log("Đang vẽ " + key + "...");
                    notifyChanged();
                    try {
                        renderSingleKey(dir, comic, man, key, accId, force);
                        job.markDone(key);
                    } catch (Exception ex) {
                        job.markFailed(key, ex.getMessage());
                    } finally {
                        inFlightKeys.remove(key);
                        updateConcurrentCurrentKey(job, inFlightKeys);
                        notifyChanged();
                    }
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

    private static void updateConcurrentCurrentKey(ComicJob job, Set<String> inFlightKeys) {
        if (inFlightKeys.isEmpty()) {
            job.currentKey = "";
        } else {
            job.currentKey = inFlightKeys.size() + " luồng (" + String.join(", ", inFlightKeys) + ")";
        }
    }

    @SuppressWarnings("unchecked")
    private int countFreeImageAccounts() {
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
                            boolean hasImg = sm.stream().anyMatch(x -> "image".equalsIgnoreCase(String.valueOf(x)));
                            if (!hasImg) continue;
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

    @SuppressWarnings("unchecked")
    private void renderSingleKey(
            Path dir, Map<String, Object> comic, Map<String, Object> man, String key,
            String accId, boolean isRedo) throws Exception {
        String style = LocalJson.getString(comic, "visualStyle", "Vietnamese webtoon art");
        String lang = LocalJson.getString(comic, "language", "Vietnamese");
        String defaultAspect = LocalJson.getString(comic, "aspectRatio", "9:16");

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
            List<String> pageRefs = new ArrayList<>();
            if (pg.get("refs") instanceof List<?> rl) {
                for (Object o : rl) pageRefs.add(String.valueOf(o));
            }
            List<String> legendParts = new ArrayList<>();
            for (String r : pageRefs) {
                if (refDataUrls.size() >= MAX_REFS_PER_CALL - 1) break;
                if (haveAsset(dir, man, r)) {
                    refDataUrls.add(toDataUrl(resolveAssetFile(dir, man, r)));
                    refLabels.add(r);
                    legendParts.add("image " + refDataUrls.size() + " = " + resolveRefLabel(comic, r));
                }
            }
            String anchorId = LocalJson.getString(comic, "anchor", "1-01");
            if (!"cover".equals(key) && !anchorId.equals(key) && haveAsset(dir, man, anchorId) && refDataUrls.size() < MAX_REFS_PER_CALL) {
                refDataUrls.add(toDataUrl(resolveAssetFile(dir, man, anchorId)));
                refLabels.add(anchorId);
                legendParts.add("image " + refDataUrls.size() + " = an earlier page of THIS comic — match its art style, colors, lettering font and gutters (do NOT copy its content)");
            }
            prompt = buildPagePrompt(style, lang, defaultAspect, pg, String.join("; ", legendParts));
        }

        // Chuc nang tao anh chay truc tiep (khong dung proxy) qua cac tai khoan dang ranh
        routeCapability("image", accId, "");
        byte[] imgBytes = ComicRenderer.normalizeToPngBytes(callMuseImageBytes(prompt, aspect, refDataUrls, accId));
        String outRel = "img/" + key.replace("@", "_").replaceAll("[^a-zA-Z0-9_.-]", "_") + ".png";
        Path outFile = dir.resolve(outRel);
        Files.createDirectories(outFile.getParent());
        Files.write(outFile, imgBytes);

        synchronized (projectLock) {
            Map<String, Object> freshMan = loadManifest(dir);
            Map<String, Object> entry = freshMan.get(key) instanceof Map<?, ?> m
                    ? new LinkedHashMap<>((Map<String, Object>) m)
                    : new LinkedHashMap<>();
            entry.put("path", outRel);
            entry.put("refsUsed", refLabels);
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
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("path", outRel);
            entry.put("uploaded", true);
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
                if (!pageIds.isEmpty() && !pageIds.contains(pid)) continue;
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

        // Tu sinh Cards neu co parts ma chua ve card
        if (comic.get("parts") instanceof Map<?, ?> parts && !parts.isEmpty() && !haveAsset(dir, man, "card_end_1")) {
            try {
                buildCards(projectId);
                man = loadManifest(dir);
            } catch (Exception ignored) {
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
        if ("pdf".equals(fmt)) {
            Path outPdf = outDir.resolve(safeTitle + ".pdf");
            ComicRenderer.exportPdf(orderedAll, outPdf);
            return new ExportResult(safeTitle + ".pdf", "application/pdf", Files.readAllBytes(outPdf));
        }
        if ("cbz".equals(fmt)) {
            Path outCbz = outDir.resolve(safeTitle + ".cbz");
            ComicRenderer.exportCbz(orderedAll, outCbz);
            return new ExportResult(safeTitle + ".cbz", "application/vnd.comicbook+zip", Files.readAllBytes(outCbz));
        }
        if (partFilter > 0 && partImages.containsKey(partFilter)) {
            Path outZip = outDir.resolve(safeTitle + "_part_" + partFilter + ".zip");
            ComicRenderer.exportSinglePartZip(partFilter, partImages.get(partFilter), outZip);
            return new ExportResult(safeTitle + "_part_" + partFilter + ".zip", "application/zip", Files.readAllBytes(outZip));
        }
        Path outZip = outDir.resolve(safeTitle + "_all_parts.zip");
        ComicRenderer.exportPartsZip(partImages, outZip);
        return new ExportResult(safeTitle + "_all_parts.zip", "application/zip", Files.readAllBytes(outZip));
    }

    public record ExportResult(String filename, String contentType, byte[] bytes) {
    }

    public byte[] readMediaBytes(String projectId, String relPath) throws IOException {
        if (relPath == null || relPath.contains("..")) return null;
        Path dir = resolveProjectDir(projectId);
        Path target = dir.resolve(relPath).normalize();
        if (!target.startsWith(dir) || !Files.isRegularFile(target)) return null;
        return Files.readAllBytes(target);
    }

    // ==================== INTERNAL HELPERS ====================

    private void routeCapability(String cap, String accId, String prxId) {
        CapabilityRouter r = this.capabilityRouter;
        if (r != null) {
            try {
                r.route(cap, accId != null ? accId : "", prxId != null ? prxId : "");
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

        HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Muse AI vẽ ảnh lỗi (HTTP " + resp.statusCode() + "): " + resp.body());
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
        byte[] bytes = Files.readAllBytes(file);
        String name = file.getFileName().toString().toLowerCase();
        String fallback = name.endsWith(".jpg") || name.endsWith(".jpeg") ? "image/jpeg"
                : name.endsWith(".webp") ? "image/webp" : "image/png";
        String mime = ComicRenderer.detectImageMime(bytes, fallback);
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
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
