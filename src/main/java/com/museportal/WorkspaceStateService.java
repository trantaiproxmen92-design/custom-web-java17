package com.museportal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Luu tru trang thai & lich su cac chuc nang (Chat, Anh, Video, Drama, Hai Thu) vao JSON tren o dia.
 */
public final class WorkspaceStateService {
    private final Path stateFile;
    private final Path tasksFile;
    private final Object lock = new Object();

    public WorkspaceStateService() {
        this(Paths.get("data", "state", "workspace_history.json"));
    }

    public WorkspaceStateService(Path stateFile) {
        this.stateFile = stateFile.toAbsolutePath();
        this.tasksFile = this.stateFile.getParent().resolve("portal_tasks.json");
        try {
            Files.createDirectories(this.stateFile.getParent());
        } catch (IOException ignored) {
        }
    }

    public Map<String, Object> getState() {
        synchronized (lock) {
            return Map.of("ok", true, "state", loadInternal());
        }
    }

    public Map<String, Object> updateState(Map<String, Object> patch) throws IOException {
        synchronized (lock) {
            Map<String, Object> cur = loadInternal();
            if (patch != null) {
                for (Map.Entry<String, Object> e : patch.entrySet()) {
                    if (e.getValue() != null) {
                        cur.put(e.getKey(), e.getValue());
                    }
                }
            }
            cur.put("updatedAt", System.currentTimeMillis());
            Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile, LocalJson.stringify(cur), StandardCharsets.UTF_8);
            return Map.of("ok", true, "state", cur);
        }
    }

    public Map<String, Object> listPortalTasks(String tabFilter) {
        synchronized (lock) {
            java.util.List<Map<String, Object>> all = loadTasksInternal();
            java.util.Set<String> tabs = new java.util.TreeSet<>();
            for (Map<String, Object> t : all) {
                String tn = LocalJson.getString(t, "tabName", "").trim();
                if (!tn.isEmpty()) tabs.add(tn);
            }
            String tf = tabFilter == null ? "" : tabFilter.trim();
            java.util.List<Map<String, Object>> filtered = all.stream()
                    .filter(t -> tf.isEmpty() || tf.equals(LocalJson.getString(t, "tabName", "")))
                    .toList();
            return Map.of(
                    "ok", true,
                    "tabs", new java.util.ArrayList<>(tabs),
                    "tasks", filtered
            );
        }
    }

    public Map<String, Object> addPortalTask(Map<String, Object> input) throws IOException {
        synchronized (lock) {
            java.util.List<Map<String, Object>> all = loadTasksInternal();
            String id = "pt_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("tabName", LocalJson.getString(input, "tabName", "Khác"));
            item.put("kind", LocalJson.getString(input, "kind", "text"));
            item.put("title", LocalJson.getString(input, "title", ""));
            item.put("mediaUrl", LocalJson.getString(input, "mediaUrl", ""));
            item.put("status", LocalJson.getString(input, "status", "completed"));
            item.put("createdAt", System.currentTimeMillis());
            all.add(0, item);
            if (all.size() > 300) {
                all = new java.util.ArrayList<>(all.subList(0, 300));
            }
            saveTasksInternal(all);
            return Map.of("ok", true, "task", item);
        }
    }

    public Map<String, Object> deletePortalTask(String id) throws IOException {
        synchronized (lock) {
            java.util.List<Map<String, Object>> all = loadTasksInternal();
            all.removeIf(t -> id.equals(LocalJson.getString(t, "id", "")));
            saveTasksInternal(all);
            return Map.of("ok", true);
        }
    }

    public Map<String, Object> clearPortalTasks() throws IOException {
        synchronized (lock) {
            saveTasksInternal(java.util.List.of());
            return Map.of("ok", true);
        }
    }

    @SuppressWarnings("unchecked")
    private java.util.List<Map<String, Object>> loadTasksInternal() {
        if (!Files.isRegularFile(tasksFile)) return new java.util.ArrayList<>();
        try {
            Object parsed = LocalJson.parse(Files.readString(tasksFile, StandardCharsets.UTF_8));
            if (parsed instanceof java.util.List<?> list) {
                java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) out.add(new LinkedHashMap<>((Map<String, Object>) m));
                }
                return out;
            }
        } catch (Exception ignored) {
        }
        return new java.util.ArrayList<>();
    }

    private void saveTasksInternal(java.util.List<Map<String, Object>> all) throws IOException {
        Files.createDirectories(tasksFile.getParent());
        Files.writeString(tasksFile, LocalJson.stringify(all), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadInternal() {
        if (!Files.isRegularFile(stateFile)) {
            return new LinkedHashMap<>();
        }
        try {
            Object parsed = LocalJson.parse(Files.readString(stateFile, StandardCharsets.UTF_8));
            if (parsed instanceof Map<?, ?> m) {
                return new LinkedHashMap<>((Map<String, Object>) m);
            }
        } catch (Exception ignored) {
        }
        return new LinkedHashMap<>();
    }
}
