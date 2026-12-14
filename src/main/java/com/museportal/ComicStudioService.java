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
        int pagesPerPart = Math.max(3, Math.min(getInt(req, "pagesPerPart", 8), 28));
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
            String requestedPartTitle = LocalJson.getString(req, "partTitle", "").trim();
            mergedInput = mergeContinuedPart(baseComic, parsed, continuePartNum, requestedPartTitle);
        } else {
            mergedInput = parsed;
            if (LocalJson.getString(mergedInput, "title", "").isBlank()) mergedInput.put("title", title);
            if (!visualStyle.isBlank()) mergedInput.put("visualStyle", visualStyle);
            mergedInput.put("language", language);
            mergedInput.put("aspectRatio", aspectRatio);
            mergedInput.put("storyInput", storyInput);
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
                Map<String, Object> anim = loadAnimationRaw(dir);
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
                if (!job.cancelled.get()) {
                    try {
                        job.log("🎞️ Đang ghép tập Hoạt Hình MP4 + phụ đề .srt...");
                        notifyChanged();
                        job.result = mergeAnimationEpisode(job.projectId, job.jobOptions);
                        job.log("✅ Đã hoàn tất ghép phim Hoạt Hình!");
                    } catch (Exception ex) {
                        job.log("⚠️ Lưu ý ghép phim: " + ex.getMessage());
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
            prompt = buildPagePrompt(style, lang, defaultAspect, pg, String.join("; ", legendParts));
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
    private String fetchDefaultTtsVoice() {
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
                    String fallback = "";
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> vm)) continue;
                        String id = LocalJson.getString((Map<String, Object>) vm, "id", "");
                        if (fallback.isEmpty()) fallback = id;
                        String lang = LocalJson.getString((Map<String, Object>) vm, "language", "").toLowerCase();
                        String name = LocalJson.getString((Map<String, Object>) vm, "name", "").toLowerCase();
                        if (lang.contains("vi") || name.contains("viet") || name.contains("tiếng việt")) return id;
                    }
                    return fallback;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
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
        if (!(out.get("scenes") instanceof List<?>)) out.put("scenes", new ArrayList<>());
        if (!(out.get("episodes") instanceof Map<?, ?>)) out.put("episodes", new LinkedHashMap<>());
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadAnimationView(String projectId, Path dir) {
        Map<String, Object> raw = loadAnimationRaw(dir);
        List<Map<String, Object>> decoratedScenes = new ArrayList<>();
        if (raw.get("scenes") instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> sm)) continue;
                Map<String, Object> sc = new LinkedHashMap<>((Map<String, Object>) sm);
                String kfRel = LocalJson.getString(sc, "keyframeRel", "");
                long ts = getLong(sc, "updatedAt", 0L);
                if (!kfRel.isEmpty() && Files.isRegularFile(dir.resolve(kfRel))) {
                    sc.put("keyframeUrl", "/comic-media/" + projectId + "/" + kfRel + (ts > 0 ? "?t=" + ts : ""));
                }
                String vRel = LocalJson.getString(sc, "videoRel", "");
                if (!vRel.isEmpty() && Files.isRegularFile(dir.resolve(vRel))) {
                    sc.put("videoUrl", "/comic-media/" + projectId + "/" + vRel + (ts > 0 ? "?t=" + ts : ""));
                } else {
                    sc.remove("videoUrl");
                    if ("done".equals(LocalJson.getString(sc, "status", ""))) {
                        sc.put("status", "pending");
                    }
                }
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
        int defaultDur = (body != null && getInt(body, "defaultDuration", 5) == 10) ? 10 : 5;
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
                            if (!qs.isEmpty()) quotes.add(qs);
                        }
                    }
                    if (quotes.isEmpty()) quotes.addAll(extractQuotedTexts(desc));
                    String sid = "anim_" + slugKey(pid, "pg") + "_p" + panelIdx;
                    seeds.add(new AnimShotSeed(sid, pNum, pid, panelIdx, cropRel, refs, desc, String.join(". ", quotes)));
                }
            } else {
                String pageRel = man.get(pid) instanceof Map<?, ?> me ? LocalJson.getString((Map<String, Object>) me, "path", "") : "";
                if (pageRel.isEmpty() || !Files.isRegularFile(dir.resolve(pageRel))) continue;
                List<String> quotes = new ArrayList<>();
                for (String rp : rawPanels) quotes.addAll(extractQuotedTexts(rp));
                String sid = "anim_" + slugKey(pid, "pg");
                seeds.add(new AnimShotSeed(sid, pNum, pid, 1, pageRel, refs, String.join(" | ", rawPanels), String.join(". ", quotes)));
            }
        }

        if (seeds.isEmpty()) {
            throw new IllegalStateException("Chưa có trang truyện nào đã vẽ (Bước 3) trong phạm vi đã chọn để lập Storyboard Hoạt Hình.");
        }

        String visualStyle = LocalJson.getString(comic, "visualStyle", "Vietnamese anime / donghua animation");
        String lang = LocalJson.getString(comic, "language", "Vietnamese");
        Map<String, Map<String, Object>> aiByScene = new LinkedHashMap<>();
        String warning = "";
        boolean usedFallback = false;

        int chunkSize = 12;
        for (int start = 0; start < seeds.size(); start += chunkSize) {
            List<AnimShotSeed> chunk = seeds.subList(start, Math.min(seeds.size(), start + chunkSize));
            try {
                routeCapability("chat", accId, prxId);
                String sysPrompt = """
                        You are an Anime/Donghua Animation Director adapting sequential comic panels into Image-to-Video animation shots.
                        Art style: %s
                        Return ONLY a valid JSON object (no markdown fences) with key "scenes":
                        {"scenes":[{"sceneId":"...","motionPrompt":"...","dialogue":"...","durationSec":5}]}
                        Rules for each scene:
                        1. "sceneId": EXACTLY match the input sceneId.
                        2. "motionPrompt": English prompt (25-50 words) describing ONLY motion to animate from the keyframe image: dynamic camera movement (slow push-in, pan, parallax), character expressions/blinking/turning/gestures, hair/clothing/particle physics, atmospheric lighting. Explicitly EXCLUDE static comic panels, gutters, speech bubbles, and text overlays.
                        3. "dialogue": Natural spoken %s voiceover/dialogue faithful to the input dialogueSeed (short enough to speak in durationSec; "" if silent action shot).
                        4. "durationSec": either 5 or 10 (prefer %d unless heavy dialogue/action needs 10).
                        """.formatted(visualStyle, lang, defaultDur);
                List<Map<String, Object>> compactInput = new ArrayList<>();
                for (AnimShotSeed s : chunk) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sceneId", s.sceneId());
                    m.put("part", s.part());
                    m.put("pageId", s.pageId());
                    m.put("panel", s.panelIndex());
                    m.put("visualDesc", s.rawDesc());
                    m.put("dialogueSeed", s.dialogueSeed());
                    compactInput.add(m);
                }
                Map<String, Object> chatReq = new LinkedHashMap<>();
                chatReq.put("model", "muse-chat");
                chatReq.put("temperature", 0.35);
                chatReq.put("messages", List.of(
                        Map.of("role", "system", "content", sysPrompt),
                        Map.of("role", "user", "content", "Adapt these comic panels into animated video scenes JSON:\n" + LocalJson.stringify(compactInput))
                ));
                String reply = callMuseChat(chatReq);
                Map<String, Object> parsed = parseJsonFromAssistant(reply);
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
                    warning = "AI Chat tạm bận — đã tự chuyển kịch bản góc thành prompt hoạt hình để bạn chỉnh sửa/render ngay (" + ex.getMessage() + ").";
                }
            }
        }

        List<Map<String, Object>> generatedForPart = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (AnimShotSeed seed : seeds) {
            Map<String, Object> ai = aiByScene.getOrDefault(seed.sceneId(), Map.of());
            String motionPrompt = LocalJson.getString(ai, "motionPrompt", "").trim();
            if (motionPrompt.isEmpty()) {
                usedFallback = true;
                motionPrompt = buildFallbackMotionPrompt(visualStyle, seed.rawDesc());
            }
            String dialogue = ai.containsKey("dialogue")
                    ? LocalJson.getString(ai, "dialogue", "").trim()
                    : seed.dialogueSeed();
            int dur = getInt(ai, "durationSec", defaultDur) >= 8 ? 10 : defaultDur;

            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("sceneId", seed.sceneId());
            sc.put("part", seed.part());
            sc.put("pageId", seed.pageId());
            sc.put("panelIndex", seed.panelIndex());
            sc.put("keyframeRel", seed.keyframeRel());
            sc.put("refs", seed.refs());
            sc.put("motionPrompt", motionPrompt);
            sc.put("dialogue", dialogue);
            sc.put("durationSec", dur);
            sc.put("enabled", true);
            sc.put("status", "pending");
            sc.put("videoRel", "");
            sc.put("lastError", "");
            sc.put("updatedAt", now);
            generatedForPart.add(sc);
        }

        synchronized (projectLock) {
            Map<String, Object> anim = loadAnimationRaw(dir);
            anim.put("aspectRatio", aspect);
            anim.put("defaultDuration", defaultDur);
            anim.put("inputMode", inputMode);
            anim.put("audioMode", audioMode);
            anim.put("voice", voice);
            anim.put("burnSubtitles", burnSubtitles);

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

            anim.put("scenes", mergedScenes);
            anim.put("updatedAt", now);
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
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
                if (body.containsKey("defaultDuration")) anim.put("defaultDuration", getInt(body, "defaultDuration", 5) == 10 ? 10 : 5);
                if (body.containsKey("inputMode")) anim.put("inputMode", LocalJson.getString(body, "inputMode", "panel"));
                if (body.containsKey("audioMode")) anim.put("audioMode", LocalJson.getString(body, "audioMode", "tts"));
                if (body.containsKey("voice")) anim.put("voice", LocalJson.getString(body, "voice", ""));
                if (body.containsKey("burnSubtitles")) anim.put("burnSubtitles", !Boolean.FALSE.equals(body.get("burnSubtitles")));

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
                        if (inSc.containsKey("dialogue")) base.put("dialogue", LocalJson.getString(inSc, "dialogue", "").trim());
                        if (inSc.containsKey("durationSec")) base.put("durationSec", getInt(inSc, "durationSec", 5) >= 8 ? 10 : 5);
                        if (inSc.containsKey("enabled")) base.put("enabled", !Boolean.FALSE.equals(inSc.get("enabled")));
                        updated.add(base);
                    }
                    anim.put("scenes", updated);
                }
            }
            anim.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
        }
        notifyChanged();
        return Map.of("ok", true, "animation", loadAnimationView(projectId, dir));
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

    private void processAnimationScenes(
            ComicJob job,
            Path dir,
            Map<String, Object> comic,
            Map<String, Object> man,
            List<String> sceneIds,
            String accId,
            String prxId) {
        if (sceneIds.isEmpty()) return;
        int freeAccs = (accId == null || accId.isBlank()) ? countFreeVideoAccounts() : 1;
        int workers = Math.max(1, Math.min(sceneIds.size(), Math.min(freeAccs, 32)));
        if (workers == 1) {
            for (String sid : sceneIds) {
                if (job.cancelled.get()) break;
                executeSingleAnimationScene(job, dir, comic, man, sid, accId, prxId);
            }
            return;
        }
        ExecutorService exec = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "comic-anim-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            CompletionService<Void> ecs = new ExecutorCompletionService<>(exec);
            List<Future<Void>> futures = new ArrayList<>();
            job.log("🎬 Phân phối song song qua " + workers + " luồng tài khoản Video rảnh...");
            notifyChanged();
            for (String sid : sceneIds) {
                futures.add(ecs.submit(() -> {
                    if (job.cancelled.get()) return null;
                    executeSingleAnimationScene(job, dir, comic, man, sid, accId, prxId);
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
    private void executeSingleAnimationScene(
            ComicJob job, Path dir, Map<String, Object> comic, Map<String, Object> man,
            String sceneId, String accId, String prxId) {
        job.activeKeys.add(sceneId);
        updateConcurrentCurrentKey(job, job.activeKeys);
        job.log("🎬 Đang dựng clip " + sceneId + "...");
        notifyChanged();
        try {
            renderSingleAnimationScene(job, dir, comic, man, sceneId, accId, prxId);
            job.markDone(sceneId);
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : "Lỗi tạo video cảnh";
            job.markFailed(sceneId, err);
            synchronized (projectLock) {
                try {
                    Map<String, Object> anim = loadAnimationRaw(dir);
                    if (anim.get("scenes") instanceof List<?> list) {
                        for (Object o : list) {
                            if (o instanceof Map<?, ?> m && sceneId.equals(LocalJson.getString((Map<String, Object>) m, "sceneId", ""))) {
                                Map<String, Object> sc = (Map<String, Object>) m;
                                sc.put("status", "failed");
                                sc.put("lastError", err);
                                sc.put("updatedAt", System.currentTimeMillis());
                                break;
                            }
                        }
                    }
                    writeJsonFile(dir.resolve("anim").resolve("animation.json"), anim);
                } catch (Exception ignored) {
                }
            }
        } finally {
            job.activeKeys.remove(sceneId);
            updateConcurrentCurrentKey(job, job.activeKeys);
            notifyChanged();
        }
    }

    @SuppressWarnings("unchecked")
    private void renderSingleAnimationScene(
            ComicJob job, Path dir, Map<String, Object> comic, Map<String, Object> man,
            String sceneId, String accId, String prxId) throws Exception {
        Map<String, Object> animSnapshot;
        Map<String, Object> targetScene = null;
        synchronized (projectLock) {
            animSnapshot = loadAnimationRaw(dir);
            if (animSnapshot.get("scenes") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m && sceneId.equals(LocalJson.getString((Map<String, Object>) m, "sceneId", ""))) {
                        targetScene = new LinkedHashMap<>((Map<String, Object>) m);
                        break;
                    }
                }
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

        List<String> refDataUrls = new ArrayList<>();
        refDataUrls.add(toDataUrl(kfFile));
        List<String> refNotes = new ArrayList<>();
        if (targetScene.get("refs") instanceof List<?> rl) {
            for (Object o : rl) {
                if (refDataUrls.size() >= 4) break;
                String refKey = String.valueOf(o).trim();
                if (refKey.isEmpty() || !haveAsset(dir, man, refKey)) continue;
                refDataUrls.add(toDataUrl(resolveAssetFile(dir, man, refKey)));
                refNotes.add("Reference #" + refDataUrls.size() + " = " + resolveRefLabel(comic, refKey));
            }
        }

        String motionPrompt = LocalJson.getString(targetScene, "motionPrompt", "").trim();
        if (motionPrompt.isEmpty()) {
            motionPrompt = "Smooth cinematic anime camera motion and natural character animation";
        }
        int durationSec = getInt(targetScene, "durationSec", getInt(animSnapshot, "defaultDuration", 5)) >= 8 ? 10 : 5;
        String aspect = LocalJson.getString(animSnapshot, "aspectRatio", LocalJson.getString(comic, "aspectRatio", "9:16"));
        if (job != null && job.jobOptions.get("aspectRatio") != null) {
            String optAsp = LocalJson.getString(job.jobOptions, "aspectRatio", "").trim();
            if (!optAsp.isEmpty()) aspect = optAsp;
        }

        StringBuilder fullPrompt = new StringBuilder();
        fullPrompt.append("Animate Reference Image #1 (exact scene keyframe) into fluid cinematic motion: ")
                .append(motionPrompt);
        if (!refNotes.isEmpty()) {
            fullPrompt.append(" Keep character faces, hair, and costumes faithful to: ").append(String.join("; ", refNotes)).append(".");
        }
        fullPrompt.append(" Continuous fluid animation, expressive motion, dynamic lighting, NO comic borders, NO gutters, NO speech bubbles, NO text overlays.");

        routeCapability("video", accId, prxId);
        byte[] mp4Bytes = callMuseVideoBytes(fullPrompt.toString(), aspect, durationSec, refDataUrls, job);

        String safeName = sceneId.replaceAll("[^a-zA-Z0-9_.-]", "_");
        String clipRel = "anim/clips/" + safeName + ".mp4";
        Path clipFile = dir.resolve(clipRel);
        Files.createDirectories(clipFile.getParent());
        Files.write(clipFile, mp4Bytes);

        synchronized (projectLock) {
            Map<String, Object> fresh = loadAnimationRaw(dir);
            if (fresh.get("scenes") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m && sceneId.equals(LocalJson.getString((Map<String, Object>) m, "sceneId", ""))) {
                        Map<String, Object> sc = (Map<String, Object>) m;
                        sc.put("status", "done");
                        sc.put("videoRel", clipRel);
                        sc.remove("lastError");
                        sc.put("lastError", "");
                        sc.put("updatedAt", System.currentTimeMillis());
                        break;
                    }
                }
            }
            fresh.put("updatedAt", System.currentTimeMillis());
            writeJsonFile(dir.resolve("anim").resolve("animation.json"), fresh);
        }
    }

    private byte[] callMuseVideoBytes(
            String prompt, String aspect, int durationSec, List<String> refDataUrls, ComicJob jobOrNull)
            throws IOException, InterruptedException {
        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("model", "muse-video");
        reqBody.put("prompt", prompt);
        reqBody.put("aspect_ratio", (aspect == null || aspect.isBlank()) ? "9:16" : aspect);
        reqBody.put("duration", durationSec >= 8 ? 10 : 5);
        if (refDataUrls != null && !refDataUrls.isEmpty()) {
            reqBody.put("images", refDataUrls);
        }

        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos"))
                .timeout(Duration.ofSeconds(60))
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

        if (videoUrl.isEmpty()) {
            if (taskId.isEmpty()) {
                throw new IllegalStateException("Muse AI không trả về mã tác vụ video hợp lệ.");
            }
            for (int poll = 0; poll < 140; poll++) {
                if (jobOrNull != null && jobOrNull.cancelled.get()) {
                    throw new InterruptedException("Tác vụ đã bị hủy bởi người dùng.");
                }
                Thread.sleep(2500);
                HttpRequest.Builder gb = HttpRequest.newBuilder()
                        .uri(URI.create(config.getPythonBaseUrl() + "/v1/videos/" + taskId))
                        .timeout(Duration.ofSeconds(15))
                        .GET();
                if (key != null && !key.isBlank()) gb.header("Authorization", "Bearer " + key);
                HttpResponse<String> gResp = httpClient.send(gb.build(), HttpResponse.BodyHandlers.ofString());
                if (gResp.statusCode() >= 200 && gResp.statusCode() < 300) {
                    Map<String, Object> st = LocalJson.parseObject(gResp.body());
                    String status = LocalJson.getString(st, "status", "");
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
        HttpRequest.Builder dlB = HttpRequest.newBuilder().uri(URI.create(videoUrl)).timeout(Duration.ofSeconds(90)).GET();
        if (key != null && !key.isBlank()) dlB.header("Authorization", "Bearer " + key);
        HttpResponse<byte[]> dlResp = httpClient.send(dlB.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (dlResp.statusCode() < 200 || dlResp.statusCode() >= 300 || dlResp.body().length < 256) {
            throw new IllegalStateException("Tải file MP4 từ Muse AI thất bại (HTTP " + dlResp.statusCode() + ").");
        }
        return dlResp.body();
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

        Path workDir = Files.createTempDirectory("comic-anim-");
        try {
            List<Path> normClips = new ArrayList<>();
            StringBuilder srt = new StringBuilder();
            double cursorSec = 0.0;
            int srtIdx = 1;
            boolean keepVideoAudio = "native".equalsIgnoreCase(audioMode);

            for (int i = 0; i < readyScenes.size(); i++) {
                Map<String, Object> sc = readyScenes.get(i);
                Path rawClip = dir.resolve(LocalJson.getString(sc, "videoRel", ""));
                String dialogue = LocalJson.getString(sc, "dialogue", "").trim();
                double sceneDur = Math.max(3.0, getInt(sc, "durationSec", 5));

                Path ttsFile = null;
                if ("tts".equalsIgnoreCase(audioMode) && !dialogue.isEmpty() && !voiceId.isEmpty()) {
                    Path candidateTts = workDir.resolve("tts_" + i + ".mp3");
                    if (generateComicSpeech(dialogue, voiceId, candidateTts)) {
                        ttsFile = candidateTts;
                    }
                }
                Path normClip = workDir.resolve(String.format("norm_%03d.mp4", i));
                double segDur = ComicRenderer.normalizeAnimatedSceneClip(
                        ffmpeg, rawClip, ttsFile, keepVideoAudio, normClip, w, h, sceneDur);
                normClips.add(normClip);

                if (!dialogue.isEmpty()) {
                    srt.append(srtIdx++).append("\n")
                            .append(formatSrtTime(cursorSec)).append(" --> ").append(formatSrtTime(cursorSec + segDur)).append("\n")
                            .append(dialogue).append("\n\n");
                }
                cursorSec += segDur;
            }

            String safeTitle = slugKey(LocalJson.getString(comic, "title", "comic"), "comic");
            String suffix = "_anim" + (partFilter > 0 ? ("_part_" + partFilter) : "");
            Path outDir = Files.createDirectories(dir.resolve("out"));
            Path srtOut = outDir.resolve(safeTitle + suffix + ".srt");
            Files.writeString(srtOut, srt.toString(), StandardCharsets.UTF_8);

            Path rawConcat = workDir.resolve("raw_concat.mp4");
            ComicRenderer.concatVideoClips(ffmpeg, workDir, normClips, rawConcat);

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
            double totalDur = Math.round(cursorSec * 10.0) / 10.0;

            synchronized (projectLock) {
                Map<String, Object> fresh = loadAnimationRaw(dir);
                fresh.put("audioMode", audioMode);
                fresh.put("voice", voiceId);
                fresh.put("burnSubtitles", burnSubtitles);
                fresh.put("aspectRatio", aspect);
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
                epMeta.put("updatedAt", ts);
                eps.put(String.valueOf(partFilter), epMeta);
                fresh.put("episodes", eps);
                fresh.put("updatedAt", ts);
                writeJsonFile(dir.resolve("anim").resolve("animation.json"), fresh);
            }
            notifyChanged();

            return Map.of(
                    "ok", true,
                    "part", partFilter,
                    "videoUrl", "/comic-media/" + projectId + "/" + vidRel + "?t=" + ts,
                    "srtUrl", "/comic-media/" + projectId + "/" + srtRel + "?t=" + ts,
                    "filename", finalMp4.getFileName().toString(),
                    "durationSec", totalDur,
                    "segmentCount", normClips.size(),
                    "animation", loadAnimationView(projectId, dir)
            );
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
