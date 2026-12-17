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
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Dich vu cho tab Tao Anh AI:
 * - Luu tru lich su anh ben vung tren dia (data/images/history.json) de F5 khong mat
 * - Ghep prompt sach (style + cleanNoText + negativePrompt)
 * - Nen nhieu anh thanh 1 file .zip de tai nhanh
 */
public final class ImageStudioService {
    private static final int MAX_HISTORY_ITEMS = 240;

    private final PortalConfig config;
    private final HttpClient httpClient;
    private final Path historyFile;
    private final Path characterImagesDir;
    private final Object historyLock = new Object();

    public ImageStudioService(PortalConfig config, HttpClient httpClient) {
        this(config, httpClient, Paths.get("data"));
    }

    ImageStudioService(PortalConfig config, HttpClient httpClient, Path dataRoot) {
        this.config = config;
        this.httpClient = httpClient;
        Path root = (dataRoot == null ? Paths.get("data") : dataRoot).toAbsolutePath();
        this.historyFile = root.resolve("images").resolve("history.json");
        this.characterImagesDir = root.resolve("characters").resolve("images");
        try {
            Files.createDirectories(this.historyFile.getParent());
        } catch (IOException ignored) {
        }
    }

    public static String composeImagePrompt(
            String basePrompt,
            String styleAddon,
            String negativePrompt,
            boolean cleanNoText) {
        String base = basePrompt == null ? "" : basePrompt.trim();
        String style = styleAddon == null ? "" : styleAddon.trim();
        String neg = negativePrompt == null ? "" : negativePrompt.trim();

        StringBuilder sb = new StringBuilder(base);
        if (!style.isEmpty() && !base.toLowerCase(Locale.ROOT).contains(style.toLowerCase(Locale.ROOT))) {
            if (sb.length() > 0 && !base.endsWith(".")) sb.append(".");
            if (sb.length() > 0) sb.append(" ");
            sb.append("Style: ").append(style);
        }
        if (cleanNoText) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("[STRICT CLEAN IMAGE]: No on-screen text, no watermark, no logo, no signature, no caption, no border.");
        }
        if (!neg.isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("[AVOID / NEGATIVE]: ").append(neg);
        }
        return sb.toString().trim();
    }

    public Map<String, Object> listHistory() {
        synchronized (historyLock) {
            List<Map<String, Object>> all = loadHistoryLocked();
            return Map.of("ok", true, "total", all.size(), "items", all);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> appendHistory(Map<String, Object> input) throws IOException {
        synchronized (historyLock) {
            List<Map<String, Object>> all = loadHistoryLocked();
            List<Map<String, Object>> added = new ArrayList<>();
            long now = System.currentTimeMillis();

            List<Map<String, Object>> incoming = new ArrayList<>();
            if (input.get("items") instanceof List<?> rawList) {
                for (Object o : rawList) {
                    if (o instanceof Map<?, ?> m) {
                        incoming.add(new LinkedHashMap<>((Map<String, Object>) m));
                    }
                }
            } else if (!LocalJson.getString(input, "url", "").trim().isEmpty()) {
                incoming.add(new LinkedHashMap<>(input));
            }

            if (incoming.isEmpty()) {
                throw new IllegalArgumentException("Không có dữ liệu ảnh hợp lệ để lưu vào lịch sử.");
            }

            // Insert newest batch at front preserving order within the batch
            for (int i = incoming.size() - 1; i >= 0; i--) {
                Map<String, Object> item = incoming.get(i);
                String url = LocalJson.getString(item, "url", "").trim();
                if (url.isEmpty()) continue;
                String id = LocalJson.getString(item, "id", "").trim();
                if (id.isEmpty()) {
                    id = "img_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
                }
                final String finalId = id;
                item.put("id", finalId);
                if (!(item.get("createdAt") instanceof Number)) {
                    item.put("createdAt", now);
                }
                all.removeIf(existing -> finalId.equals(LocalJson.getString(existing, "id", "")));
                all.add(0, item);
                added.add(0, item);
            }

            if (all.size() > MAX_HISTORY_ITEMS) {
                all = new ArrayList<>(all.subList(0, MAX_HISTORY_ITEMS));
            }
            saveHistoryLocked(all);
            return Map.of("ok", true, "added", added, "total", all.size());
        }
    }

    public Map<String, Object> deleteHistoryItem(String id) throws IOException {
        synchronized (historyLock) {
            String target = id == null ? "" : id.trim();
            if (target.isEmpty()) {
                throw new IllegalArgumentException("Thiếu mã ảnh cần xóa.");
            }
            List<Map<String, Object>> all = loadHistoryLocked();
            boolean removed = all.removeIf(item -> target.equals(LocalJson.getString(item, "id", "")));
            if (!removed) {
                throw new IllegalArgumentException("Không tìm thấy ảnh trong lịch sử: " + target);
            }
            saveHistoryLocked(all);
            return Map.of("ok", true, "id", target, "total", all.size());
        }
    }

    public Map<String, Object> clearHistory() throws IOException {
        synchronized (historyLock) {
            saveHistoryLocked(List.of());
            return Map.of("ok", true, "total", 0);
        }
    }

    public byte[] buildImagesZip(List<String> urls, String prefix) throws IOException, InterruptedException {
        if (urls == null || urls.isEmpty()) {
            throw new IllegalArgumentException("Chưa có ảnh nào để tải ZIP.");
        }
        String safePrefix = (prefix == null || prefix.isBlank())
                ? "muse-images"
                : prefix.replaceAll("[^a-zA-Z0-9_-]", "_");
        if (safePrefix.length() > 36) safePrefix = safePrefix.substring(0, 36);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int written = 0;
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (int i = 0; i < urls.size(); i++) {
                String u = urls.get(i) == null ? "" : urls.get(i).trim();
                if (u.isEmpty()) continue;
                ResolvedImage img = resolveImageBytes(u);
                if (img == null || img.bytes == null || img.bytes.length == 0) continue;
                written++;
                String entryName = String.format(Locale.ROOT, "%s_%02d.%s", safePrefix, written, img.ext);
                zos.putNextEntry(new ZipEntry(entryName));
                zos.write(img.bytes);
                zos.closeEntry();
            }
        }
        if (written == 0) {
            throw new IllegalStateException("Không tải được tệp ảnh nào để nén ZIP.");
        }
        return baos.toByteArray();
    }

    private record ResolvedImage(byte[] bytes, String ext) {}

    private ResolvedImage resolveImageBytes(String source) throws IOException, InterruptedException {
        if (source == null || source.isBlank()) return null;
        String u = source.trim();
        if (u.startsWith("data:")) {
            int comma = u.indexOf(',');
            if (comma > 0) {
                String header = u.substring(5, comma).toLowerCase(Locale.ROOT);
                String ext = header.contains("jpeg") || header.contains("jpg") ? "jpg"
                        : (header.contains("webp") ? "webp" : "png");
                String payload = u.substring(comma + 1);
                int hash = payload.indexOf('#');
                if (hash >= 0) payload = payload.substring(0, hash);
                byte[] decoded = Base64.getDecoder().decode(payload.replaceAll("\\s+", ""));
                return new ResolvedImage(decoded, ext);
            }
            return null;
        }
        if (u.startsWith("/character-images/")) {
            String fn = stripQuery(u.substring("/character-images/".length()));
            if (!fn.contains("..") && !fn.contains("/") && !fn.contains("\\")) {
                Path p = characterImagesDir.resolve(fn).normalize();
                if (p.startsWith(characterImagesDir) && Files.isRegularFile(p)) {
                    return new ResolvedImage(Files.readAllBytes(p), extFromName(fn, "png"));
                }
            }
            return null;
        }
        String fullUrl;
        if (u.startsWith("http://") || u.startsWith("https://")) {
            fullUrl = u;
        } else if (u.startsWith("/api/media/")) {
            fullUrl = config.getPythonBaseUrl() + "/v1/media/" + u.substring("/api/media/".length());
        } else if (u.startsWith("/v1/")) {
            fullUrl = config.getPythonBaseUrl() + u;
        } else if (u.startsWith("/")) {
            fullUrl = config.getPythonBaseUrl() + "/v1" + u;
        } else {
            fullUrl = config.getPythonBaseUrl() + "/v1/media/" + u;
        }
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(fullUrl))
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 0) {
            String ct = resp.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            String ext = ct.contains("jpeg") || ct.contains("jpg") ? "jpg"
                    : (ct.contains("webp") ? "webp" : extFromName(stripQuery(fullUrl), "png"));
            return new ResolvedImage(resp.body(), ext);
        }
        return null;
    }

    private static String stripQuery(String s) {
        int q = s.indexOf('?');
        return q >= 0 ? s.substring(0, q) : s;
    }

    private static String extFromName(String name, String fallback) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "jpg";
        if (lower.endsWith(".webp")) return "webp";
        if (lower.endsWith(".png")) return "png";
        return fallback;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadHistoryLocked() {
        if (!Files.isRegularFile(historyFile)) return new ArrayList<>();
        try {
            Object parsed = LocalJson.parse(Files.readString(historyFile, StandardCharsets.UTF_8));
            if (parsed instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        out.add(new LinkedHashMap<>((Map<String, Object>) m));
                    }
                }
                return out;
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>();
    }

    private void saveHistoryLocked(List<Map<String, Object>> items) throws IOException {
        Files.createDirectories(historyFile.getParent());
        Files.writeString(historyFile, LocalJson.stringify(items), StandardCharsets.UTF_8);
    }
}
