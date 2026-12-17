package com.museportal;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Client thuan JDK 17 goi Google Veo REST API (Gemini API v1beta):
 * POST /models/{model}:predictLongRunning -> poll GET /{operationName} -> tai MP4.
 * Khong can thu vien ngoai, ho tro smart mode (text / frames / ingredients toi da 3 anh).
 */
public final class GoogleVeoApiClient {
    public static final String DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta";

    public static final String MODEL_VEO_31_FAST = "veo-3.1-fast-generate-preview";
    public static final String MODEL_VEO_31_QUALITY = "veo-3.1-generate-preview";
    public static final String MODEL_VEO_20 = "veo-2.0-generate-001";
    public static final String MODEL_FLOW_OMNI_FLASH = "omni-1.2-flash";
    public static final String MODEL_FLOW_VEO31_LITE = "veo-3.1-lite";
    public static final String MODEL_FLOW_VEO31_LITE_FREE = "veo-3.1-lite-free";

    public static final String MODE_TEXT = "text";
    public static final String MODE_FRAMES = "frames";
    public static final String MODE_INGREDIENTS = "ingredients";

    public record RefImage(byte[] bytes, String mimeType, String role) {}

    public record VeoRequest(
            String prompt,
            String model,
            String aspectRatio,
            int durationSeconds,
            String explicitMode,
            List<RefImage> referenceImages,
            boolean hasStartFrame,
            String negativePrompt,
            boolean generateAudio
    ) {}

    public record VeoResult(
            byte[] videoBytes,
            String mimeType,
            String model,
            String mode,
            int durationSeconds,
            String operationName
    ) {}

    @FunctionalInterface
    public interface ProgressCallback {
        void onProgress(int percent, String message);
    }

    private final HttpClient httpClient;
    private final String baseUrl;
    private final long pollIntervalMs;
    private final long maxWaitMs;

    public GoogleVeoApiClient(HttpClient httpClient) {
        this(httpClient, DEFAULT_BASE_URL, 5000L, 360_000L);
    }

    public GoogleVeoApiClient(HttpClient httpClient, String baseUrl, long pollIntervalMs, long maxWaitMs) {
        this.httpClient = httpClient != null ? httpClient : HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        String b = (baseUrl != null && !baseUrl.isBlank()) ? baseUrl.trim() : DEFAULT_BASE_URL;
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        this.baseUrl = b;
        this.pollIntervalMs = Math.max(50L, pollIntervalMs);
        this.maxWaitMs = Math.max(2000L, maxWaitMs);
    }

    public static String normalizeModel(String raw) {
        if (raw == null || raw.isBlank()) return MODEL_VEO_31_FAST;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.contains("omni") || s.equals("default")) {
            return MODEL_FLOW_OMNI_FLASH;
        }
        if (s.contains("lite-free") || s.contains("lower priority") || s.contains("lite_free")) {
            return MODEL_FLOW_VEO31_LITE_FREE;
        }
        if (s.contains("veo-3.1-lite") || s.contains("3.1-lite") || s.equals("lite")) {
            return MODEL_FLOW_VEO31_LITE;
        }
        if (s.contains("veo-3.1-fast") || s.contains("3.1-fast") || s.equals("fast")) {
            return MODEL_VEO_31_FAST;
        }
        if (s.contains("veo-3.1") || s.contains("3.1-quality") || s.equals("quality")) {
            return MODEL_VEO_31_QUALITY;
        }
        if (s.contains("veo-2") || s.equals("veo2") || s.equals("2.0")) {
            return MODEL_VEO_20;
        }
        if (s.startsWith("veo-") || s.startsWith("omni-")) {
            return raw.trim();
        }
        return MODEL_VEO_31_FAST;
    }

    /** Chuyen model Flow Web (omni / lite) ve model REST Gemini API hop le neu goi qua API key. */
    public static String toGeminiRestModel(String raw) {
        String norm = normalizeModel(raw);
        if (MODEL_FLOW_OMNI_FLASH.equals(norm)
                || MODEL_FLOW_VEO31_LITE.equals(norm)
                || MODEL_FLOW_VEO31_LITE_FREE.equals(norm)) {
            return MODEL_VEO_31_FAST;
        }
        return norm;
    }

    public static String normalizeAspectRatio(String raw) {
        if (raw == null || raw.isBlank()) return "16:9";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.contains("9:16") || s.contains("portrait") || s.contains("vertical") || s.contains("doc")) {
            return "9:16";
        }
        return "16:9";
    }

    /**
     * Veo 3.1 ho tro 4/6/8s (va 8s khi co referenceImages / interpolation); Veo 2 ho tro 5..8s.
     * Tu dong clamp 5/8/10s thanh gia tri hop le de tranh 400 tu API.
     */
    public static int clampDurationSeconds(int requestedSec, String model, boolean hasReferenceImages) {
        String normModel = normalizeModel(model);
        int req = requestedSec > 0 ? requestedSec : 6;
        if (MODEL_VEO_20.equals(normModel)) {
            if (req < 5) return 5;
            if (req > 8) return 8;
            return req;
        }
        if (hasReferenceImages) {
            return 8;
        }
        if (req <= 4) return 4;
        if (req <= 6) return 6;
        return 8;
    }

    /**
     * Smart Mode mapping:
     * - 0 anh tham chieu -> text (Text to Video)
     * - hasStartFrame = true (noi canh lien mach) -> frames (Frames to Video)
     * - 1..3 anh sheet nhan vat/boi canh (khong phai frame noi canh) -> ingredients (Ingredients to Video)
     */
    public static String resolveFlowMode(String explicitMode, List<RefImage> refs, boolean hasStartFrame) {
        boolean hasRefs = refs != null && !refs.isEmpty();
        if (!hasRefs) return MODE_TEXT;
        if (explicitMode != null && !explicitMode.isBlank()) {
            String m = explicitMode.trim().toLowerCase(Locale.ROOT);
            if ("text".equals(m) || "t2v".equals(m)) return MODE_TEXT;
            if ("frames".equals(m) || "frame".equals(m) || "i2v".equals(m)) return MODE_FRAMES;
            if ("ingredients".equals(m) || "ingredient".equals(m) || "assets".equals(m)) return MODE_INGREDIENTS;
        }
        if (hasStartFrame) return MODE_FRAMES;
        return MODE_INGREDIENTS;
    }

    public static Map<String, Object> buildPredictRequestBody(VeoRequest req) {
        String model = toGeminiRestModel(req.model());
        String aspect = normalizeAspectRatio(req.aspectRatio());
        List<RefImage> refs = req.referenceImages() != null ? req.referenceImages() : List.of();
        String mode = resolveFlowMode(req.explicitMode(), refs, req.hasStartFrame());
        boolean useIngredients = MODE_INGREDIENTS.equals(mode) && !MODEL_VEO_20.equals(model);
        int duration = clampDurationSeconds(req.durationSeconds(), model, useIngredients);

        Map<String, Object> instance = new LinkedHashMap<>();
        instance.put("prompt", req.prompt() != null ? req.prompt().trim() : "");

        if (MODE_FRAMES.equals(mode) && !refs.isEmpty()) {
            RefImage first = refs.get(0);
            instance.put("image", encodeInlineImage(first));
            if (refs.size() >= 2 && "end_frame".equalsIgnoreCase(refs.get(1).role())) {
                instance.put("lastFrame", encodeInlineImage(refs.get(1)));
            }
        } else if (MODE_INGREDIENTS.equals(mode) && !refs.isEmpty()) {
            if (MODEL_VEO_20.equals(model)) {
                // Veo 2 API chi nhan 1 image chinh
                instance.put("image", encodeInlineImage(refs.get(0)));
            } else {
                List<Map<String, Object>> refList = new ArrayList<>();
                int max = Math.min(3, refs.size());
                for (int i = 0; i < max; i++) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("image", encodeInlineImage(refs.get(i)));
                    item.put("referenceType", "asset");
                    refList.add(item);
                }
                instance.put("referenceImages", refList);
            }
        }

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("aspectRatio", aspect);
        params.put("durationSeconds", duration);
        params.put("personGeneration", "allow_adult");
        if (req.negativePrompt() != null && !req.negativePrompt().isBlank()) {
            params.put("negativePrompt", req.negativePrompt().trim());
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("instances", List.of(instance));
        payload.put("parameters", params);
        return payload;
    }

    private static Map<String, Object> encodeInlineImage(RefImage ref) {
        Map<String, Object> img = new LinkedHashMap<>();
        img.put("bytesBase64Encoded", Base64.getEncoder().encodeToString(ref.bytes()));
        String mime = (ref.mimeType() != null && !ref.mimeType().isBlank()) ? ref.mimeType() : "image/png";
        img.put("mimeType", mime);
        return img;
    }

    public Map<String, Object> testApiKey(String apiKey) {
        Map<String, Object> res = new LinkedHashMap<>();
        if (apiKey == null || apiKey.isBlank()) {
            res.put("ok", false);
            res.put("status", "invalid");
            res.put("message", "API key trống.");
            return res;
        }
        long start = System.currentTimeMillis();
        try {
            String url = baseUrl + "/models/" + MODEL_VEO_31_FAST;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("x-goog-api-key", apiKey.trim())
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            long latency = System.currentTimeMillis() - start;
            res.put("latency_ms", latency);
            res.put("http_status", resp.statusCode());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                res.put("ok", true);
                res.put("status", "ready");
                res.put("model", MODEL_VEO_31_FAST);
                res.put("message", "Gemini Veo API Key hợp lệ (" + latency + "ms)");
                return res;
            }
            String errMsg = extractErrorMessage(resp.body(), "HTTP " + resp.statusCode());
            res.put("ok", false);
            res.put("status", resp.statusCode() == 401 || resp.statusCode() == 403 ? "auth_error" : "error");
            res.put("message", "Lỗi kiểm tra API Key: " + errMsg);
            return res;
        } catch (Exception e) {
            res.put("ok", false);
            res.put("status", "error");
            res.put("latency_ms", System.currentTimeMillis() - start);
            res.put("message", "Lỗi kết nối Google Veo API: " + e.getMessage());
            return res;
        }
    }

    @SuppressWarnings("unchecked")
    public VeoResult generateVideo(String apiKey, VeoRequest req, ProgressCallback cb) throws IOException {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IOException("Thiếu Gemini API key.");
        }
        String model = toGeminiRestModel(req.model());
        List<RefImage> refs = req.referenceImages() != null ? req.referenceImages() : List.of();
        String mode = resolveFlowMode(req.explicitMode(), refs, req.hasStartFrame());
        boolean useIngredients = MODE_INGREDIENTS.equals(mode) && !MODEL_VEO_20.equals(model);
        int duration = clampDurationSeconds(req.durationSeconds(), model, useIngredients);

        Map<String, Object> body = buildPredictRequestBody(req);
        if (cb != null) {
            cb.onProgress(12, "Đang gửi yêu cầu tới Google Veo API (" + model + " · " + mode + ")...");
        }

        String startUrl = baseUrl + "/models/" + model + ":predictLongRunning";
        HttpRequest startReq = HttpRequest.newBuilder()
                .uri(URI.create(startUrl))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey.trim())
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(body)))
                .build();

        HttpResponse<String> startResp;
        try {
            startResp = httpClient.send(startReq, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Bị hủy khi gọi Google Veo API.", ie);
        }

        if (startResp.statusCode() < 200 || startResp.statusCode() >= 300) {
            String errMsg = extractErrorMessage(startResp.body(), "HTTP " + startResp.statusCode());
            throw new IOException("Google Veo API từ chối (HTTP " + startResp.statusCode() + "): " + errMsg);
        }

        Map<String, Object> opRoot = LocalJson.parseObject(startResp.body());
        String opName = LocalJson.getString(opRoot, "name", "").trim();
        if (opName.isEmpty()) {
            throw new IOException("Google Veo API không trả về operation name.");
        }

        long startMs = System.currentTimeMillis();
        long deadline = startMs + maxWaitMs;
        int pollCount = 0;

        while (System.currentTimeMillis() < deadline) {
            pollCount++;
            if (!Boolean.TRUE.equals(opRoot.get("done"))) {
                try {
                    Thread.sleep(pollIntervalMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Bị hủy khi chờ Google Veo render.", ie);
                }
                String pollPath = opName.startsWith("/") ? opName.substring(1) : opName;
                String pollUrl = opName.startsWith("http://") || opName.startsWith("https://")
                        ? opName : (baseUrl + "/" + pollPath);
                HttpRequest pollReq = HttpRequest.newBuilder()
                        .uri(URI.create(pollUrl))
                        .header("x-goog-api-key", apiKey.trim())
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build();
                HttpResponse<String> pollResp;
                try {
                    pollResp = httpClient.send(pollReq, HttpResponse.BodyHandlers.ofString());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Bị hủy khi kiểm tra tiến độ Veo.", ie);
                }
                if (pollResp.statusCode() < 200 || pollResp.statusCode() >= 300) {
                    String errMsg = extractErrorMessage(pollResp.body(), "HTTP " + pollResp.statusCode());
                    throw new IOException("Lỗi poll Google Veo (HTTP " + pollResp.statusCode() + "): " + errMsg);
                }
                opRoot = LocalJson.parseObject(pollResp.body());
            }

            if (Boolean.TRUE.equals(opRoot.get("done"))) {
                if (opRoot.get("error") instanceof Map<?, ?> errMap) {
                    String errMsg = LocalJson.getString((Map<String, Object>) errMap, "message", LocalJson.stringify(errMap));
                    throw new IOException("Google Veo render lỗi: " + errMsg);
                }
                if (cb != null) {
                    cb.onProgress(88, "Veo đã dựng xong, đang tải file MP4...");
                }
                byte[] mp4 = extractOrDownloadVideo(opRoot, apiKey.trim());
                if (mp4 == null || mp4.length == 0) {
                    throw new IOException("Google Veo hoàn tất nhưng không có dữ liệu video MP4 trả về.");
                }
                if (cb != null) {
                    cb.onProgress(98, "Đã tải video MP4 (" + (mp4.length / 1024) + " KB).");
                }
                return new VeoResult(mp4, "video/mp4", model, mode, duration, opName);
            }

            if (cb != null) {
                int pct = Math.min(82, 18 + pollCount * 5);
                long elapsedSec = (System.currentTimeMillis() - startMs) / 1000L;
                cb.onProgress(pct, "Google Veo đang render (" + model + ", " + elapsedSec + "s)...");
            }
        }

        throw new IOException("Quá thời gian chờ Google Veo API (" + (maxWaitMs / 1000L) + "s).");
    }

    @SuppressWarnings("unchecked")
    private byte[] extractOrDownloadVideo(Map<String, Object> opRoot, String apiKey) throws IOException {
        Map<String, Object> resp = opRoot.get("response") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        if (resp == null) return null;

        String videoUri = "";
        String inlineB64 = "";

        if (resp.get("generateVideoResponse") instanceof Map<?, ?> gvrRaw) {
            Map<String, Object> gvr = (Map<String, Object>) gvrRaw;
            if (gvr.get("generatedSamples") instanceof List<?> samples && !samples.isEmpty()) {
                Object first = samples.get(0);
                if (first instanceof Map<?, ?> sm) {
                    Object vidObj = sm.get("video");
                    if (vidObj instanceof Map<?, ?> vm) {
                        videoUri = LocalJson.getString((Map<String, Object>) vm, "uri", "");
                        inlineB64 = LocalJson.getString((Map<String, Object>) vm, "bytesBase64Encoded", "");
                    }
                }
            }
        }
        if (videoUri.isEmpty() && inlineB64.isEmpty() && resp.get("videos") instanceof List<?> vids && !vids.isEmpty()) {
            if (vids.get(0) instanceof Map<?, ?> vm) {
                videoUri = LocalJson.getString((Map<String, Object>) vm, "uri", "");
                inlineB64 = LocalJson.getString((Map<String, Object>) vm, "bytesBase64Encoded", "");
            }
        }
        if (videoUri.isEmpty() && inlineB64.isEmpty() && resp.get("predictions") instanceof List<?> preds && !preds.isEmpty()) {
            if (preds.get(0) instanceof Map<?, ?> pm) {
                videoUri = LocalJson.getString((Map<String, Object>) pm, "uri", "");
                inlineB64 = LocalJson.getString((Map<String, Object>) pm, "bytesBase64Encoded", "");
            }
        }

        if (!inlineB64.isEmpty()) {
            return Base64.getDecoder().decode(inlineB64);
        }
        if (videoUri.isEmpty()) {
            return null;
        }

        String dlUrl = videoUri;
        if (dlUrl.startsWith("/")) {
            dlUrl = baseUrl + dlUrl;
        }
        HttpRequest dlReq = HttpRequest.newBuilder()
                .uri(URI.create(dlUrl))
                .header("x-goog-api-key", apiKey)
                .timeout(Duration.ofSeconds(120))
                .GET()
                .build();
        try {
            HttpResponse<byte[]> dlResp = httpClient.send(dlReq, HttpResponse.BodyHandlers.ofByteArray());
            if (dlResp.statusCode() < 200 || dlResp.statusCode() >= 300) {
                throw new IOException("Không tải được video MP4 từ Google Veo (HTTP " + dlResp.statusCode() + ").");
            }
            return dlResp.body();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Bị hủy khi tải video từ Google Veo.", ie);
        }
    }

    @SuppressWarnings("unchecked")
    private static String extractErrorMessage(String body, String fallback) {
        if (body == null || body.isBlank()) return fallback;
        try {
            Map<String, Object> parsed = LocalJson.parseObject(body);
            if (parsed.get("error") instanceof Map<?, ?> err) {
                String msg = LocalJson.getString((Map<String, Object>) err, "message", "");
                if (!msg.isBlank()) return msg;
            }
        } catch (Exception ignored) {
        }
        return body.length() > 260 ? body.substring(0, 260) + "..." : body;
    }
}
