package com.museportal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Quan ly danh sach Skill (.md) trong data/skill/ va lich su bai hoc/san pham da tao.
 */
public final class SkillKnowledgeService {
    private final Path skillDir;
    private final Path historyFile;
    private final Object lock = new Object();

    public SkillKnowledgeService() {
        this(Paths.get("data", "skill"), Paths.get("data", "knowledge", "history.json"));
    }

    public SkillKnowledgeService(Path skillDir, Path historyFile) {
        this.skillDir = skillDir.toAbsolutePath();
        this.historyFile = historyFile.toAbsolutePath();
        try {
            Files.createDirectories(this.skillDir);
            Files.createDirectories(this.historyFile.getParent());
        } catch (IOException ignored) {
        }
    }

    public Map<String, Object> listSkills() throws IOException {
        Files.createDirectories(skillDir);
        List<Map<String, Object>> skills = new ArrayList<>();
        try (Stream<Path> stream = Files.list(skillDir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".md"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase()))
                    .toList();
            for (Path p : files) {
                String filename = p.getFileName().toString();
                String content = Files.readString(p, StandardCharsets.UTF_8);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("filename", filename);
                item.put("title", extractTitle(filename, content));
                item.put("description", extractDescription(content));
                item.put("sizeBytes", Files.size(p));
                item.put("preview", content.length() > 260 ? content.substring(0, 260) + "..." : content);
                skills.add(item);
            }
        }
        return Map.of("ok", true, "skillDir", skillDir.toString(), "skills", skills);
    }

    public Map<String, Object> getSkillContent(String filename) throws IOException {
        Path p = resolveSafeSkillFile(filename);
        if (!Files.isRegularFile(p)) {
            throw new IllegalArgumentException("Không tìm thấy tệp skill: " + filename);
        }
        String content = Files.readString(p, StandardCharsets.UTF_8);
        return Map.of(
                "ok", true,
                "filename", p.getFileName().toString(),
                "title", extractTitle(p.getFileName().toString(), content),
                "content", content
        );
    }

    public Map<String, Object> saveSkill(String rawFilename, String content) throws IOException {
        Files.createDirectories(skillDir);
        String fn = normalizeSkillFilename(rawFilename);
        Path p = resolveSafeSkillFile(fn);
        Files.writeString(p, content == null ? "" : content, StandardCharsets.UTF_8);
        return Map.of("ok", true, "filename", fn, "message", "Đã lưu skill: " + fn);
    }

    public Map<String, Object> deleteSkill(String filename) throws IOException {
        Path p = resolveSafeSkillFile(filename);
        if (!Files.isRegularFile(p)) {
            throw new IllegalArgumentException("Không tìm thấy tệp skill: " + filename);
        }
        Files.delete(p);
        return Map.of("ok", true, "filename", filename);
    }

    public Map<String, Object> buildChatPayload(List<String> skillFilenames, String topic, String extraNotes, boolean stream)
            throws IOException {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("Vui lòng nhập Chủ đề.");
        }
        StringBuilder skillsText = new StringBuilder();
        int loadedCount = 0;
        if (skillFilenames != null) {
            for (String fn : skillFilenames) {
                if (fn == null || fn.isBlank()) continue;
                Path p = resolveSafeSkillFile(fn.trim());
                if (Files.isRegularFile(p)) {
                    String content = Files.readString(p, StandardCharsets.UTF_8);
                    // Gioi han an toan 32000 ky tu de giu nguyen ven skill lon nhu content-to-video.md
                    if (content.length() > 32000) {
                        content = content.substring(0, 32000) + "\n...[đã rút gọn]...";
                    }
                    skillsText.append("=== SKILL: ").append(p.getFileName()).append(" ===\n")
                            .append(content).append("\n\n");
                    loadedCount++;
                }
            }
        }
        if (loadedCount == 0) {
            throw new IllegalArgumentException("Vui lòng chọn ít nhất 1 Skill từ data/skill.");
        }

        String sysPrompt = """
                Bạn là Chuyên gia sáng tạo nội dung & Đạo diễn AI.
                Hãy đọc kỹ toàn bộ hướng dẫn, cấu trúc và quy tắc trong các SKILL dưới đây, sau đó áp dụng triệt để vào CHỦ ĐỀ mà người dùng đưa ra để tạo thành sản phẩm hoàn chỉnh bằng tiếng Việt rõ ràng, mạch lạc, có thể dùng ngay.
                """;

        String userPrompt = "CHỦ ĐỀ: " + topic.trim() + "\n"
                + (extraNotes != null && !extraNotes.isBlank() ? ("YÊU CẦU BỔ SUNG: " + extraNotes.trim() + "\n\n") : "\n")
                + "TÀI LIỆU SKILL CẦN ÁP DỤNG:\n" + skillsText;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "muse-spark");
        body.put("stream", stream);
        body.put("temperature", 0.7);
        body.put("messages", List.of(
                Map.of("role", "system", "content", sysPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        return body;
    }

    public String buildVideoPrompt(List<String> skillFilenames, String topic, String extraNotes) throws IOException {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("Vui lòng nhập Chủ đề.");
        }
        StringBuilder skillsText = new StringBuilder();
        int loadedCount = 0;
        if (skillFilenames != null) {
            for (String fn : skillFilenames) {
                if (fn == null || fn.isBlank()) continue;
                Path p = resolveSafeSkillFile(fn.trim());
                if (Files.isRegularFile(p)) {
                    String content = Files.readString(p, StandardCharsets.UTF_8);
                    if (content.length() > 32000) {
                        content = content.substring(0, 32000) + "\n...[đã rút gọn]...";
                    }
                    skillsText.append("=== SKILL: ").append(p.getFileName()).append(" ===\n")
                            .append(content).append("\n\n");
                    loadedCount++;
                }
            }
        }
        if (loadedCount == 0) {
            throw new IllegalArgumentException("Vui lòng chọn ít nhất 1 Skill từ data/skill.");
        }
        return "Thực hiện tạo video hoàn chỉnh theo đúng hướng dẫn SKILL bên dưới.\n"
                + "CHỦ ĐỀ: " + topic.trim() + "\n"
                + (extraNotes != null && !extraNotes.isBlank() ? ("YÊU CẦU BỔ SUNG: " + extraNotes.trim() + "\n\n") : "\n")
                + "TÀI LIỆU SKILL:\n" + skillsText;
    }

    public Map<String, Object> listHistory() {
        synchronized (lock) {
            return Map.of("ok", true, "items", loadHistory());
        }
    }

    public Map<String, Object> saveHistory(Map<String, Object> input) throws IOException {
        synchronized (lock) {
            List<Map<String, Object>> all = loadHistory();
            String id = "knw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("topic", LocalJson.getString(input, "topic", ""));
            item.put("skills", input.get("skills") instanceof List<?> l ? l : List.of());
            item.put("extraNotes", LocalJson.getString(input, "extraNotes", ""));
            item.put("output", LocalJson.getString(input, "output", ""));
            item.put("createdAt", System.currentTimeMillis());
            all.add(0, item);
            if (all.size() > 100) {
                all = new ArrayList<>(all.subList(0, 100));
            }
            Files.createDirectories(historyFile.getParent());
            Files.writeString(historyFile, LocalJson.stringify(all), StandardCharsets.UTF_8);
            return Map.of("ok", true, "item", item);
        }
    }

    public Map<String, Object> deleteHistory(String id) throws IOException {
        synchronized (lock) {
            List<Map<String, Object>> all = loadHistory();
            boolean removed = all.removeIf(x -> id.equals(LocalJson.getString(x, "id", "")));
            if (!removed) throw new IllegalArgumentException("Không tìm thấy mục lịch sử: " + id);
            Files.writeString(historyFile, LocalJson.stringify(all), StandardCharsets.UTF_8);
            return Map.of("ok", true, "id", id);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadHistory() {
        if (!Files.isRegularFile(historyFile)) return new ArrayList<>();
        try {
            Object parsed = LocalJson.parse(Files.readString(historyFile, StandardCharsets.UTF_8));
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

    private Path resolveSafeSkillFile(String filename) {
        if (filename == null || filename.isBlank() || filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
            throw new IllegalArgumentException("Tên tệp skill không hợp lệ: " + filename);
        }
        Path p = skillDir.resolve(filename.trim()).normalize();
        if (!p.startsWith(skillDir)) {
            throw new IllegalArgumentException("Đường dẫn skill không hợp lệ.");
        }
        return p;
    }

    private static String normalizeSkillFilename(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) throw new IllegalArgumentException("Tên tệp skill không được để trống.");
        if (!s.toLowerCase().endsWith(".md")) s += ".md";
        return s.replaceAll("[\\\\/:*?\"<>|]", "-");
    }

    private static String extractTitle(String filename, String content) {
        for (String line : content.split("\\R")) {
            String t = line.trim();
            if (t.startsWith("name:")) {
                String v = t.substring(5).trim().replaceAll("^[\"']|[\"']$", "");
                if (!v.isEmpty()) return v;
            }
            if (t.startsWith("# ")) {
                return t.substring(2).trim();
            }
        }
        return filename.replaceFirst("(?i)\\.md$", "");
    }

    private static String extractDescription(String content) {
        boolean inFrontmatter = false;
        for (String line : content.split("\\R")) {
            String t = line.trim();
            if (t.equals("---")) {
                inFrontmatter = !inFrontmatter;
                continue;
            }
            if (t.startsWith("description:")) {
                return t.substring("description:".length()).trim().replaceAll("^[\"']|[\"']$", "");
            }
            if (!inFrontmatter && !t.isEmpty() && !t.startsWith("#")) {
                return t.length() > 220 ? t.substring(0, 220) + "..." : t;
            }
        }
        return "";
    }
}
