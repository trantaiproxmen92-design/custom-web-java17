package com.museportal;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * Phuc vu giao dien web tinh (HTML, CSS, JS, SVG) tu classpath hoac thu muc resources.
 */
public final class StaticAssetHandler {
    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry(".html", "text/html; charset=utf-8"),
            Map.entry(".css", "text/css; charset=utf-8"),
            Map.entry(".js", "application/javascript; charset=utf-8"),
            Map.entry(".json", "application/json; charset=utf-8"),
            Map.entry(".svg", "image/svg+xml"),
            Map.entry(".png", "image/png"),
            Map.entry(".jpg", "image/jpeg"),
            Map.entry(".webp", "image/webp"),
            Map.entry(".ttf", "font/ttf"),
            Map.entry(".ico", "image/x-icon")
    );

    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase();
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            exchange.sendResponseHeaders(405, -1);
            return;
        }

        String rawPath = exchange.getRequestURI().getPath();
        if (rawPath == null || "/".equals(rawPath) || rawPath.isEmpty()) {
            rawPath = "/index.html";
        } else if ("/proxy-check".equals(rawPath) || "/proxy-check/".equals(rawPath)) {
            rawPath = "/proxy-check.html";
        }

        // Chong path traversal
        if (rawPath.contains("..")) {
            exchange.sendResponseHeaders(403, -1);
            return;
        }

        String relPath = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        byte[] bytes = loadAssetBytes(relPath);
        if (bytes == null) {
            // SPA fallback ve index.html neu khong co duoi mo rong
            if (!relPath.contains(".")) {
                relPath = "index.html";
                bytes = loadAssetBytes(relPath);
            }
        }

        if (bytes == null) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }

        String contentType = detectMimeType(relPath);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        if ("HEAD".equals(method)) {
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private byte[] loadAssetBytes(String relPath) throws IOException {
        Path devPath = Paths.get("src", "main", "resources", "web", relPath).normalize();
        if (Files.isRegularFile(devPath)) {
            return Files.readAllBytes(devPath);
        }
        String cpPath = "web/" + relPath;
        try (InputStream is = StaticAssetHandler.class.getClassLoader().getResourceAsStream(cpPath)) {
            if (is != null) {
                return is.readAllBytes();
            }
        }
        return null;
    }

    private String detectMimeType(String path) {
        int dot = path.lastIndexOf('.');
        if (dot >= 0) {
            String ext = path.substring(dot).toLowerCase();
            return MIME_TYPES.getOrDefault(ext, "application/octet-stream");
        }
        return "application/octet-stream";
    }
}
