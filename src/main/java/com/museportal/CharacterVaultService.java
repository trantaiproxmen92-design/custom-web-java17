package com.museportal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Quan ly Kho Nhan Vat / Do vat / Con vat ben vung tren o dia (JSON + anh tham chieu).
 */
public final class CharacterVaultService {
    private final Path baseDir;
    private final Path imagesDir;
    private final Path dbFile;
    private final Object lock = new Object();

    public CharacterVaultService() {
        this(Paths.get("data", "characters"));
    }

    public CharacterVaultService(Path baseDir) {
        this.baseDir = baseDir.toAbsolutePath();
        this.imagesDir = this.baseDir.resolve("images");
        this.dbFile = this.baseDir.resolve("characters.json");
        try {
            Files.createDirectories(this.imagesDir);
        } catch (IOException ignored) {
        }
    }

    public Map<String, Object> list(String groupFilter, String categoryFilter, String query) {
        synchronized (lock) {
            List<Map<String, Object>> all = loadAll();
            java.util.Set<String> groups = new java.util.TreeSet<>();
            groups.add("Phim ngắn");
            java.util.Set<String> categories = new java.util.TreeSet<>(List.of("Nhân vật", "Đồ vật", "Con vật", "Bối cảnh"));

            for (Map<String, Object> c : all) {
                String g = LocalJson.getString(c, "group", "").trim();
                String cat = LocalJson.getString(c, "category", "").trim();
                if (!g.isEmpty()) groups.add(g);
                if (!cat.isEmpty()) categories.add(cat);
            }

            String gf = groupFilter == null ? "" : groupFilter.trim().toLowerCase();
            String cf = categoryFilter == null ? "" : categoryFilter.trim().toLowerCase();
            String q = query == null ? "" : query.trim().toLowerCase();

            List<Map<String, Object>> filtered = all.stream()
                    .filter(c -> gf.isEmpty() || gf.equals(LocalJson.getString(c, "group", "").toLowerCase()))
                    .filter(c -> cf.isEmpty() || cf.equals(LocalJson.getString(c, "category", "").toLowerCase()))
                    .filter(c -> q.isEmpty()
                            || LocalJson.getString(c, "name", "").toLowerCase().contains(q)
                            || LocalJson.getString(c, "tag", "").toLowerCase().contains(q)
                            || LocalJson.getString(c, "description", "").toLowerCase().contains(q))
                    .toList();

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("total", all.size());
            res.put("groups", new ArrayList<>(groups));
            res.put("categories", new ArrayList<>(categories));
            res.put("characters", filtered);
            return res;
        }
    }

    public Map<String, Object> upsert(Map<String, Object> input) throws IOException {
        synchronized (lock) {
            List<Map<String, Object>> all = loadAll();
            String id = LocalJson.getString(input, "id", "").trim();
            String name = LocalJson.getString(input, "name", "").trim();
            String tag = normalizeTag(LocalJson.getString(input, "tag", name));
            String category = LocalJson.getString(input, "category", "Nhân vật").trim();
            String group = LocalJson.getString(input, "group", "Phim ngắn").trim();
            String description = LocalJson.getString(input, "description", "").trim();
            String imageData = LocalJson.getString(input, "imageData", "").trim();
            String existingImageUrl = LocalJson.getString(input, "imageUrl", "").trim();

            if (name.isEmpty()) {
                throw new IllegalArgumentException("Tên gợi nhớ không được để trống.");
            }
            if (category.isEmpty()) category = "Nhân vật";
            if (group.isEmpty()) group = "Phim ngắn";

            String imageUrl = existingImageUrl;
            if (!imageData.isEmpty()) {
                imageUrl = saveImageDataUrl(imageData, tag);
            }

            Map<String, Object> target = null;
            if (!id.isEmpty()) {
                for (Map<String, Object> c : all) {
                    if (id.equals(LocalJson.getString(c, "id", ""))) {
                        target = c;
                        break;
                    }
                }
            }
            if (target == null) {
                id = "chr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
                target = new LinkedHashMap<>();
                target.put("id", id);
                target.put("createdAt", System.currentTimeMillis());
                all.add(0, target);
            }

            target.put("name", name);
            target.put("tag", tag);
            target.put("category", category);
            target.put("group", group);
            target.put("description", description);
            target.put("imageUrl", imageUrl);
            target.put("updatedAt", System.currentTimeMillis());

            saveAll(all);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("character", target);
            return res;
        }
    }

    public Map<String, Object> delete(String id) throws IOException {
        synchronized (lock) {
            List<Map<String, Object>> all = loadAll();
            boolean removed = all.removeIf(c -> id.equals(LocalJson.getString(c, "id", "")));
            if (!removed) {
                throw new IllegalArgumentException("Không tìm thấy nhân vật: " + id);
            }
            saveAll(all);
            return Map.of("ok", true, "id", id);
        }
    }

    public List<Map<String, Object>> findByTags(List<String> tags) {
        synchronized (lock) {
            if (tags == null || tags.isEmpty()) return List.of();
            java.util.Set<String> norm = new java.util.HashSet<>();
            for (String t : tags) {
                norm.add(normalizeTag(t).toLowerCase());
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> c : loadAll()) {
                if (norm.contains(LocalJson.getString(c, "tag", "").toLowerCase())) {
                    out.add(c);
                }
            }
            return out;
        }
    }

    public byte[] readImageBytes(String filename) throws IOException {
        if (filename == null || filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
            return null;
        }
        Path p = imagesDir.resolve(filename).normalize();
        if (!p.startsWith(imagesDir) || !Files.isRegularFile(p)) {
            return null;
        }
        return Files.readAllBytes(p);
    }

    public String getImageDataUrlIfLocal(String imageUrl) {
        if (imageUrl == null || !imageUrl.startsWith("/character-images/")) {
            return "";
        }
        String fn = imageUrl.substring("/character-images/".length());
        try {
            byte[] bytes = readImageBytes(fn);
            if (bytes != null && bytes.length > 0) {
                String mime = fn.endsWith(".jpg") || fn.endsWith(".jpeg") ? "image/jpeg"
                        : (fn.endsWith(".webp") ? "image/webp" : "image/png");
                return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    private String saveImageDataUrl(String dataUrl, String tag) throws IOException {
        Files.createDirectories(imagesDir);
        String ext = ".png";
        String b64 = dataUrl;
        int comma = dataUrl.indexOf(',');
        if (dataUrl.startsWith("data:") && comma > 0) {
            String header = dataUrl.substring(0, comma).toLowerCase();
            if (header.contains("jpeg") || header.contains("jpg")) ext = ".jpg";
            else if (header.contains("webp")) ext = ".webp";
            b64 = dataUrl.substring(comma + 1);
        }
        byte[] bytes = Base64.getDecoder().decode(b64.trim());
        String safeTag = tag.replaceAll("[^a-zA-Z0-9_-]", "");
        if (safeTag.isEmpty()) safeTag = "char";
        String filename = safeTag + "_" + System.currentTimeMillis() + ext;
        Files.write(imagesDir.resolve(filename), bytes);
        return "/character-images/" + filename;
    }

    public static String normalizeTag(String raw) {
        if (raw == null || raw.isBlank()) return "@nhanvat";
        String s = raw.trim().toLowerCase();
        if (s.startsWith("@")) s = s.substring(1);
        s = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replaceAll("[^a-z0-9_]", "");
        if (s.isEmpty()) s = "nhanvat";
        return "@" + s;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadAll() {
        if (!Files.isRegularFile(dbFile)) {
            return new ArrayList<>();
        }
        try {
            String raw = Files.readString(dbFile, StandardCharsets.UTF_8);
            Object parsed = LocalJson.parse(raw);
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

    private void saveAll(List<Map<String, Object>> all) throws IOException {
        Files.createDirectories(baseDir);
        Files.writeString(dbFile, LocalJson.stringify(all), StandardCharsets.UTF_8);
    }
}
