package com.museportal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Quan ly tien trinh loi Python (repo muse2api) va giam sat trang thai ket noi.
 */
public final class PythonCoreManager {
    private static final int MAX_LOG_LINES = 300;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final PortalConfig config;
    private final HttpClient httpClient;
    private final Deque<String> logs = new ArrayDeque<>();
    private final Object lock = new Object();

    private Process process;
    private volatile boolean managedByJava;
    private volatile String lastError = "";

    public PythonCoreManager(PortalConfig config, HttpClient httpClient) {
        this.config = config;
        this.httpClient = httpClient;
    }

    public boolean isHealthy() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/healthz"))
                    .timeout(Duration.ofMillis(1500))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }

    public Map<String, Object> start() {
        synchronized (lock) {
            if (isHealthy()) {
                lastError = "";
                if (process == null || !process.isAlive()) {
                    managedByJava = false;
                }
                appendLog("Lõi Python đã sẵn sàng tại " + config.getPythonBaseUrl());
                return resultMap(true, "Lõi Python đang hoạt động tại " + config.getPythonBaseUrl());
            }

            if (process != null && process.isAlive()) {
                return resultMap(true, "Lõi Python đang khởi động...");
            }

            Path repoDir = Paths.get(config.getMuseRepoPath());
            Path backendDir = repoDir.resolve("packages").resolve("backend");
            Path mainPy = backendDir.resolve("main.py");
            if (!Files.isRegularFile(mainPy)) {
                String msg = "Không tìm thấy mã nguồn muse2api tại: " + mainPy;
                lastError = msg;
                appendLog("[LỖI] " + msg);
                return resultMap(false, msg);
            }

            List<String> cmd = buildLaunchCommand(backendDir);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(backendDir.toFile());
            pb.redirectErrorStream(true);
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            pb.environment().put("PYTHONUNBUFFERED", "1");

            try {
                appendLog("Đang khởi chạy lõi Python: " + String.join(" ", cmd));
                process = pb.start();
                managedByJava = true;
                lastError = "";
                startLogReader(process);
                return resultMap(true, "Đã gửi lệnh khởi chạy lõi Python (muse2api).");
            } catch (IOException e) {
                String msg = "Không thể khởi chạy lõi Python: " + e.getMessage();
                lastError = msg;
                appendLog("[LỖI] " + msg);
                return resultMap(false, msg);
            }
        }
    }

    private List<String> buildLaunchCommand(Path backendDir) {
        String port = String.valueOf(config.getPythonPort());
        Path venvPython = backendDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
        if (Files.isRegularFile(venvPython)) {
            return List.of(
                    venvPython.toString(),
                    "-m", "uvicorn",
                    "main:app",
                    "--host", "127.0.0.1",
                    "--port", port
            );
        }
        return List.of(
                config.getUvExecutable(),
                "run",
                "uvicorn",
                "main:app",
                "--host", "127.0.0.1",
                "--port", port
        );
    }

    private void startLogReader(Process proc) {
        Thread readerThread = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    appendLog(line);
                }
            } catch (IOException ignored) {
            } finally {
                int code = -1;
                try {
                    if (!proc.isAlive()) {
                        code = proc.exitValue();
                    }
                } catch (Exception ignored) {
                }
                appendLog("Tiến trình lõi Python đã dừng (mã thoát: " + code + ").");
            }
        }, "python-core-logger");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    public Map<String, Object> stop() {
        synchronized (lock) {
            if (process == null || !process.isAlive()) {
                managedByJava = false;
                return resultMap(true, "Không có tiến trình lõi Python nào do Java quản lý đang chạy.");
            }
            appendLog("Đang dừng tiến trình lõi Python...");
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();
            try {
                if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            managedByJava = false;
            return resultMap(true, "Đã dừng lõi Python.");
        }
    }

    public Map<String, Object> restart() {
        stop();
        return start();
    }

    public Map<String, Object> statusSnapshot() {
        boolean healthy = isHealthy();
        boolean processAlive = process != null && process.isAlive();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("healthy", healthy);
        map.put("processAlive", processAlive);
        map.put("managedByJava", managedByJava && processAlive);
        map.put("pythonBaseUrl", config.getPythonBaseUrl());
        map.put("museRepoPath", config.getMuseRepoPath());
        map.put("autoStartPython", config.isAutoStartPython());
        map.put("lastError", lastError);
        return map;
    }

    public List<String> getLogs() {
        synchronized (logs) {
            return new ArrayList<>(logs);
        }
    }

    public void appendLog(String line) {
        String formatted = "[" + LocalTime.now().format(TIME_FMT) + "] " + line;
        synchronized (logs) {
            if (logs.size() >= MAX_LOG_LINES) {
                logs.removeFirst();
            }
            logs.addLast(formatted);
        }
    }

    private Map<String, Object> resultMap(boolean ok, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", ok);
        m.put("message", message);
        m.put("status", statusSnapshot());
        return m;
    }
}
