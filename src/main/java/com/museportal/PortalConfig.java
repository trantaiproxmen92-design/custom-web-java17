package com.museportal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * Cau hinh he thong cho Java 17 Web Portal va ket noi loi Python muse2api.
 */
public final class PortalConfig {
    private final String host;
    private final int port;
    private volatile String pythonBaseUrl;
    private volatile String museRepoPath;
    private volatile boolean autoStartPython;
    private final String uvExecutable;
    private final String explicitApiKey;

    private PortalConfig(
            String host,
            int port,
            String pythonBaseUrl,
            String museRepoPath,
            boolean autoStartPython,
            String uvExecutable,
            String explicitApiKey) {
        this.host = host;
        this.port = port;
        this.pythonBaseUrl = trimTrailingSlash(pythonBaseUrl);
        this.museRepoPath = museRepoPath;
        this.autoStartPython = autoStartPython;
        this.uvExecutable = uvExecutable;
        this.explicitApiKey = explicitApiKey;
    }

    public static PortalConfig load() {
        Map<String, String> envFile = loadDotEnv(Paths.get(".env"));
        String host = getVal("PORTAL_HOST", envFile, "127.0.0.1");
        int port = parseInt(getVal("PORTAL_PORT", envFile, "8080"), 8080);
        String pythonUrl = getVal("MUSE2API_URL", envFile, "http://127.0.0.1:18610");
        String repoPath = getVal("MUSE2API_REPO", envFile, defaultMuseRepoPath());
        boolean autoStart = parseBool(getVal("MUSE2API_AUTO_START", envFile, "true"), true);
        String uvExe = getVal("UV_PATH", envFile, defaultUvPath());
        String apiKey = getVal("MUSE2API_KEY", envFile, "");
        return new PortalConfig(host, port, pythonUrl, repoPath, autoStart, uvExe, apiKey);
    }

    private static String defaultMuseRepoPath() {
        Path localRepo = Paths.get("muse2api").toAbsolutePath();
        if (Files.isRegularFile(localRepo.resolve("packages").resolve("backend").resolve("main.py"))) {
            return localRepo.toString();
        }
        return "D:\\Project\\muse2api";
    }

    private static String defaultUvPath() {
        String userHome = System.getProperty("user.home", "");
        Path localUv = Paths.get(userHome, ".local", "bin", "uv.exe");
        if (Files.isRegularFile(localUv)) {
            return localUv.toString();
        }
        return "uv";
    }

    private static Map<String, String> loadDotEnv(Path path) {
        Map<String, String> map = new HashMap<>();
        if (!Files.isRegularFile(path)) {
            return map;
        }
        try {
            for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) {
                    continue;
                }
                int idx = line.indexOf('=');
                String k = line.substring(0, idx).trim();
                String v = line.substring(idx + 1).trim();
                if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                    if (v.length() >= 2) {
                        v = v.substring(1, v.length() - 1);
                    }
                }
                if (!k.isEmpty()) {
                    map.put(k, v);
                }
            }
        } catch (IOException ignored) {
        }
        return map;
    }

    private static String getVal(String key, Map<String, String> envFile, String fallback) {
        String sys = System.getenv(key);
        if (sys != null && !sys.isBlank()) {
            return sys.trim();
        }
        String fileVal = envFile.get(key);
        if (fileVal != null && !fileVal.isBlank()) {
            return fileVal.trim();
        }
        return fallback;
    }

    private static int parseInt(String val, int fallback) {
        try {
            int p = Integer.parseInt(val);
            return (p >= 1 && p <= 65535) ? p : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean parseBool(String val, boolean fallback) {
        if (val == null) return fallback;
        String s = val.trim().toLowerCase();
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return false;
        return fallback;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) return "http://127.0.0.1:18610";
        String u = url.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public String getPythonBaseUrl() {
        return pythonBaseUrl;
    }

    public void setPythonBaseUrl(String pythonBaseUrl) {
        if (pythonBaseUrl != null && !pythonBaseUrl.isBlank()) {
            this.pythonBaseUrl = trimTrailingSlash(pythonBaseUrl);
        }
    }

    public String getMuseRepoPath() {
        return museRepoPath;
    }

    public void setMuseRepoPath(String museRepoPath) {
        if (museRepoPath != null && !museRepoPath.isBlank()) {
            this.museRepoPath = museRepoPath.trim();
        }
    }

    public boolean isAutoStartPython() {
        return autoStartPython;
    }

    public void setAutoStartPython(boolean autoStartPython) {
        this.autoStartPython = autoStartPython;
    }

    public String getUvExecutable() {
        return uvExecutable;
    }

    public String getExplicitApiKey() {
        return explicitApiKey;
    }

    public int getPythonPort() {
        try {
            java.net.URI uri = java.net.URI.create(pythonBaseUrl);
            if (uri.getPort() > 0) {
                return uri.getPort();
            }
            return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        } catch (Exception e) {
            return 18610;
        }
    }
}
