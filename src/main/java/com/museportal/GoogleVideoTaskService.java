package com.museportal;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bo dieu phoi task tao video cho Google Flow Web (Chrome CDP) va Google Veo API (Gemini Key).
 * - Sinh task ID prefix `gvid_` tuong thich hoan toan voi /api/videos va /api/videos/{id}.
 * - Ho tro multi-account failover trong pool Google va tuy chon fallback sang Muse AI.
 * - Luu MP4 vao data/google-media/ phuc vu qua /google-media/{filename}.
 */
public final class GoogleVideoTaskService {
    public static final String TASK_ID_PREFIX = "gvid_";

    public record VideoGenRequest(
            String provider,
            String prompt,
            String model,
            String aspectRatio,
            int durationSeconds,
            String mode,
            List<String> referenceInputs,
            boolean hasStartFrame,
            String accountId,
            String negativePrompt,
            boolean fallbackToMuse
    ) {}

    public record VideoGenResult(
            boolean ok,
            String url,
            String filename,
            Path filePath,
            String provider,
            String model,
            String mode,
            String accountId,
            String accountLabel,
            long latencyMs,
            String error,
            boolean manualActionRequired,
            Boolean chatDeleted,
            String chatDeleteNote
    ) {
        public VideoGenResult(
                boolean ok,
                String url,
                String filename,
                Path filePath,
                String provider,
                String model,
                String mode,
                String accountId,
                String accountLabel,
                long latencyMs,
                String error,
                boolean manualActionRequired) {
            this(ok, url, filename, filePath, provider, model, mode,
                    accountId, accountLabel, latencyMs, error, manualActionRequired, null, "");
        }
    }

    @FunctionalInterface
    public interface MuseFallbackBlocking {
        VideoGenResult runFallback(String reason) throws Exception;
    }

    private static final class TaskState {
        final String id;
        final String provider;
        final String model;
        volatile String mode;
        volatile String status;
        volatile int progress;
        volatile String stageMessage;
        volatile String url;
        volatile String filename;
        volatile String accountId;
        volatile String accountLabel;
        volatile String error;
        volatile boolean manualActionRequired;
        volatile Boolean chatDeleted;
        volatile String chatDeleteNote;
        final long createdAtMs;
        volatile long finishedAtMs;

        TaskState(String id, String provider, String model, String mode) {
            this.id = id;
            this.provider = provider;
            this.model = model;
            this.mode = mode;
            this.status = "queued";
            this.progress = 5;
            this.stageMessage = "Đang xếp hàng Google Video...";
            this.url = "";
            this.filename = "";
            this.accountId = "";
            this.accountLabel = "";
            this.error = "";
            this.manualActionRequired = false;
            this.chatDeleted = null;
            this.chatDeleteNote = "";
            this.createdAtMs = System.currentTimeMillis();
            this.finishedAtMs = 0L;
        }

        Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("status", status);
            m.put("progress", progress);
            m.put("stage", stageMessage);
            m.put("video_provider", provider);
            m.put("provider", provider);
            m.put("model", model);
            m.put("mode", mode);
            if (!url.isEmpty()) m.put("url", url);
            if (!filename.isEmpty()) m.put("filename", filename);
            if (!accountId.isEmpty()) m.put("account_id", accountId);
            if (!accountLabel.isEmpty()) m.put("account_label", accountLabel);
            long lat = (finishedAtMs > 0 ? finishedAtMs : System.currentTimeMillis()) - createdAtMs;
            m.put("latency_ms", Math.max(0L, lat));
            m.put("manual_action_required", manualActionRequired);
            if (chatDeleted != null) m.put("chat_deleted", chatDeleted);
            if (chatDeleteNote != null && !chatDeleteNote.isEmpty()) m.put("chat_delete_note", chatDeleteNote);
            if (!error.isEmpty()) {
                m.put("error", Map.of("message", error));
                m.put("error_message", error);
            }
            return m;
        }
    }

    private final GoogleFlowAccountService accountService;
    private final GoogleVeoApiClient veoApiClient;
    private final GoogleFlowCdpService flowCdpService;
    private final HttpClient httpClient;
    private final Path mediaDir;
    private final Path tempDir;
    private final ConcurrentHashMap<String, TaskState> tasks = new ConcurrentHashMap<>();
    private final ExecutorService executor;

    public GoogleVideoTaskService(
            GoogleFlowAccountService accountService,
            GoogleVeoApiClient veoApiClient,
            GoogleFlowCdpService flowCdpService,
            HttpClient httpClient) {
        this(accountService, veoApiClient, flowCdpService, httpClient, Paths.get("data", "google-media"));
    }

    public GoogleVideoTaskService(
            GoogleFlowAccountService accountService,
            GoogleVeoApiClient veoApiClient,
            GoogleFlowCdpService flowCdpService,
            HttpClient httpClient,
            Path mediaDir) {
        this.accountService = accountService;
        this.veoApiClient = veoApiClient;
        this.flowCdpService = flowCdpService;
        this.httpClient = httpClient;
        this.mediaDir = mediaDir;
        this.tempDir = mediaDir.resolve("tmp");
        try {
            Files.createDirectories(this.mediaDir);
        } catch (IOException ignored) {
        }
        AtomicInteger tid = new AtomicInteger(1);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "google-video-worker-" + tid.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    public static boolean isGoogleTaskId(String taskId) {
        return taskId != null && taskId.startsWith(TASK_ID_PREFIX);
    }

    public Path resolveMediaFile(String filename) {
        if (filename == null || filename.isBlank()) return null;
        String clean = filename.replace("\\", "/");
        if (clean.contains("..") || clean.contains("/")) return null;
        Path p = mediaDir.resolve(clean).normalize();
        if (!p.startsWith(mediaDir.normalize())) return null;
        return Files.isRegularFile(p) ? p : null;
    }

    public Map<String, Object> getTask(String taskId) {
        TaskState st = tasks.get(taskId);
        return st != null ? st.toApiMap() : null;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> createTask(Map<String, Object> reqBody, MuseFallbackBlocking museFallback) {
        String provider = GoogleFlowAccountService.normalizeProvider(
                LocalJson.getString(reqBody, "video_provider", LocalJson.getString(reqBody, "provider", GoogleFlowAccountService.PROVIDER_VEO)));
        String prompt = LocalJson.getString(reqBody, "prompt", "").trim();
        String model = GoogleVeoApiClient.normalizeModel(
                LocalJson.getString(reqBody, "google_model", LocalJson.getString(reqBody, "model", "")));
        String aspect = GoogleVeoApiClient.normalizeAspectRatio(
                LocalJson.getString(reqBody, "aspect_ratio", LocalJson.getString(reqBody, "size", "16:9")));
        int duration = parseDuration(reqBody != null ? reqBody.get("seconds") : null,
                parseDuration(reqBody != null ? reqBody.get("duration") : null, 6));
        String explicitMode = LocalJson.getString(reqBody, "google_mode", LocalJson.getString(reqBody, "mode", ""));
        String accountId = LocalJson.getString(reqBody, "google_account_id", LocalJson.getString(reqBody, "account_id", "")).trim();
        if (accountId.isEmpty() && GoogleFlowAccountService.PROVIDER_FLOW.equals(provider) && reqBody != null) {
            int reqPort = parseDuration(reqBody.get("google_cdp_port"), 0);
            if (reqPort > 0) {
                GoogleFlowAccountService.FlowProfile byPort = accountService.findFlowProfileByPort(reqPort);
                if (byPort != null) accountId = byPort.id;
            }
        }
        String negPrompt = LocalJson.getString(reqBody, "negative_prompt", "").trim();
        boolean fallbackToMuse = Boolean.TRUE.equals(reqBody != null ? reqBody.get("fallback_to_muse") : null);
        String startFrameRaw = LocalJson.getString(reqBody, "startFrame", "").trim();
        boolean hasStartFrame = Boolean.TRUE.equals(reqBody != null ? reqBody.get("has_start_frame") : null)
                || !startFrameRaw.isEmpty();

        List<String> refInputs = new ArrayList<>();
        if (reqBody != null && reqBody.get("reference_images") instanceof List<?> rl) {
            for (Object o : rl) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    refInputs.add(String.valueOf(o));
                }
            }
        }
        if (refInputs.isEmpty() && reqBody != null && reqBody.get("images") instanceof List<?> il) {
            for (Object o : il) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    refInputs.add(String.valueOf(o));
                }
            }
        }
        String singleRef = LocalJson.getString(reqBody, "reference_image", "");
        if (!singleRef.isBlank() && refInputs.isEmpty()) {
            refInputs.add(singleRef);
            hasStartFrame = true;
        }

        VideoGenRequest req = new VideoGenRequest(
                provider, prompt, model, aspect, duration, explicitMode,
                refInputs, hasStartFrame, accountId, negPrompt, fallbackToMuse);

        String taskId = TASK_ID_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        TaskState st = new TaskState(taskId, provider, model, explicitMode.isBlank() ? "auto" : explicitMode);
        tasks.put(taskId, st);

        executor.submit(() -> {
            st.status = "in_progress";
            st.progress = 8;
            try {
                VideoGenResult res = executeInternal(taskId, req, museFallback, (pct, msg) -> {
                    st.progress = Math.max(st.progress, Math.min(99, pct));
                    if (msg != null && !msg.isBlank()) st.stageMessage = msg;
                });
                st.mode = res.mode() != null ? res.mode() : st.mode;
                st.accountId = res.accountId() != null ? res.accountId() : "";
                st.accountLabel = res.accountLabel() != null ? res.accountLabel() : "";
                st.manualActionRequired = res.manualActionRequired();
                st.chatDeleted = res.chatDeleted();
                st.chatDeleteNote = res.chatDeleteNote() != null ? res.chatDeleteNote() : "";
                st.finishedAtMs = System.currentTimeMillis();
                if (res.ok()) {
                    st.status = "completed";
                    st.progress = 100;
                    st.url = res.url();
                    st.filename = res.filename();
                    String chatSuffix = "";
                    if (Boolean.TRUE.equals(st.chatDeleted)) {
                        chatSuffix = " · 🧹 Đã xóa chat";
                    } else if (Boolean.FALSE.equals(st.chatDeleted)) {
                        chatSuffix = " · ⚠️ Chưa xóa được chat"
                                + (!st.chatDeleteNote.isEmpty() ? " (" + st.chatDeleteNote + ")" : "");
                    }
                    st.stageMessage = "Hoàn tất video (" + st.accountLabel + ")" + chatSuffix;
                } else {
                    st.status = "failed";
                    st.error = res.error() != null ? res.error() : "Không tạo được video.";
                    st.stageMessage = st.error;
                }
            } catch (Exception e) {
                st.finishedAtMs = System.currentTimeMillis();
                st.status = "failed";
                st.error = e.getMessage() != null ? e.getMessage() : "Lỗi tạo video Google.";
                st.stageMessage = st.error;
            }
        });

        return st.toApiMap();
    }

    public VideoGenResult generateVideoBlocking(VideoGenRequest req, MuseFallbackBlocking museFallback) {
        return generateVideoBlocking(req, museFallback, null);
    }

    public VideoGenResult generateVideoBlocking(
            VideoGenRequest req,
            MuseFallbackBlocking museFallback,
            GoogleVeoApiClient.ProgressCallback cb) {
        String taskId = TASK_ID_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return executeInternal(taskId, req, museFallback, cb);
    }

    private VideoGenResult executeInternal(
            String taskId,
            VideoGenRequest req,
            MuseFallbackBlocking museFallback,
            GoogleVeoApiClient.ProgressCallback cb) {
        long startMs = System.currentTimeMillis();
        String provider = GoogleFlowAccountService.normalizeProvider(req.provider());
        String model = GoogleVeoApiClient.normalizeModel(req.model());

        if (req.prompt() == null || req.prompt().isBlank()) {
            return new VideoGenResult(false, "", "", null, provider, model, "", "", "",
                    System.currentTimeMillis() - startMs, "Prompt tạo video đang trống.", false);
        }

        List<GoogleVeoApiClient.RefImage> refImages = decodeReferenceInputs(req.referenceInputs(), req.hasStartFrame());
        String resolvedMode = GoogleVeoApiClient.resolveFlowMode(req.mode(), refImages, req.hasStartFrame());
        GoogleVeoApiClient.VeoRequest veoReq = new GoogleVeoApiClient.VeoRequest(
                req.prompt(),
                model,
                GoogleVeoApiClient.normalizeAspectRatio(req.aspectRatio()),
                req.durationSeconds() > 0 ? req.durationSeconds() : 6,
                resolvedMode,
                refImages,
                req.hasStartFrame(),
                req.negativePrompt(),
                true
        );

        String lastErr = "";
        boolean manualRequired = false;

        if (GoogleFlowAccountService.PROVIDER_VEO.equals(provider)) {
            List<GoogleFlowAccountService.GeminiKey> candidates = accountService.pickVeoCandidates(req.accountId());
            if (candidates.isEmpty()) {
                lastErr = "Chưa có Gemini API Key nào đang bật trong Tài khoản & Proxy -> Google Flow / Veo.";
            } else {
                for (int i = 0; i < candidates.size(); i++) {
                    GoogleFlowAccountService.GeminiKey key = candidates.get(i);
                    String effModel = (req.model() == null || req.model().isBlank()) ? key.defaultModel : model;
                    GoogleVeoApiClient.VeoRequest perKeyReq = new GoogleVeoApiClient.VeoRequest(
                            veoReq.prompt(), effModel, veoReq.aspectRatio(), veoReq.durationSeconds(),
                            veoReq.explicitMode(), veoReq.referenceImages(), veoReq.hasStartFrame(),
                            veoReq.negativePrompt(), veoReq.generateAudio());
                    accountService.markJobStarted(key.id);
                    try {
                        if (cb != null) {
                            cb.onProgress(10, "Đang dùng Gemini Key [" + key.label + "] (" + effModel + ")...");
                        }
                        GoogleVeoApiClient.VeoResult vr = veoApiClient.generateVideo(key.apiKey, perKeyReq, cb);
                        Path saved = saveMp4(taskId, vr.videoBytes());
                        String fn = saved.getFileName().toString();
                        accountService.markJobFinished(key.id, true, "ready", "");
                        return new VideoGenResult(
                                true,
                                "/google-media/" + fn,
                                fn,
                                saved,
                                provider,
                                vr.model(),
                                vr.mode(),
                                key.id,
                                "Google Veo · " + key.label,
                                System.currentTimeMillis() - startMs,
                                "",
                                false
                        );
                    } catch (Exception e) {
                        lastErr = "[" + key.label + "] " + e.getMessage();
                        accountService.markJobFinished(key.id, false, "error", e.getMessage());
                    }
                }
            }
        } else if (GoogleFlowAccountService.PROVIDER_FLOW.equals(provider)) {
            List<GoogleFlowAccountService.FlowProfile> candidates = accountService.pickFlowCandidates(req.accountId());
            if (candidates.isEmpty()) {
                lastErr = "Chưa có Google Flow Chrome Profile nào đang bật trong Tài khoản & Proxy -> Google Flow / Veo.";
            } else {
                for (int i = 0; i < candidates.size(); i++) {
                    GoogleFlowAccountService.FlowProfile prof = candidates.get(i);
                    String effModel = (req.model() == null || req.model().isBlank()) ? prof.defaultModel : model;
                    GoogleVeoApiClient.VeoRequest perProfReq = new GoogleVeoApiClient.VeoRequest(
                            veoReq.prompt(), effModel, veoReq.aspectRatio(), veoReq.durationSeconds(),
                            veoReq.explicitMode(), veoReq.referenceImages(), veoReq.hasStartFrame(),
                            veoReq.negativePrompt(), veoReq.generateAudio());
                    accountService.markJobStarted(prof.id);
                    try {
                        GoogleFlowCdpService.FlowResult fr = flowCdpService.generateVideo(prof, perProfReq, tempDir, cb);
                        Path saved = saveMp4(taskId, fr.videoBytes());
                        String fn = saved.getFileName().toString();
                        accountService.markJobFinished(prof.id, true, "ready", "");
                        return new VideoGenResult(
                                true,
                                "/google-media/" + fn,
                                fn,
                                saved,
                                provider,
                                fr.model(),
                                fr.mode(),
                                prof.id,
                                "Google Flow · " + prof.label,
                                System.currentTimeMillis() - startMs,
                                "",
                                false,
                                fr.chatDeleted(),
                                fr.chatDeleteNote()
                        );
                    } catch (GoogleFlowCdpService.ManualActionRequiredException mare) {
                        lastErr = "[" + prof.label + "] " + mare.getMessage();
                        manualRequired = true;
                        accountService.markJobFinished(prof.id, false, mare.getReasonCode(), mare.getMessage());
                    } catch (Exception e) {
                        lastErr = "[" + prof.label + "] " + e.getMessage();
                        accountService.markJobFinished(prof.id, false, "error", e.getMessage());
                    }
                }
            }
        } else {
            lastErr = "Provider không hợp lệ cho GoogleVideoTaskService: " + provider;
        }

        if (req.fallbackToMuse() && museFallback != null) {
            try {
                if (cb != null) {
                    cb.onProgress(40, "Google không tạo được (" + lastErr + ") -> Đang fallback sang Muse AI...");
                }
                VideoGenResult fb = museFallback.runFallback(lastErr);
                if (fb != null && fb.ok()) {
                    return fb;
                }
                if (fb != null && fb.error() != null && !fb.error().isBlank()) {
                    lastErr = lastErr + " | Fallback Muse cũng lỗi: " + fb.error();
                }
            } catch (Exception e) {
                lastErr = lastErr + " | Fallback Muse lỗi: " + e.getMessage();
            }
        }

        return new VideoGenResult(
                false,
                "",
                "",
                null,
                provider,
                model,
                resolvedMode,
                "",
                "",
                System.currentTimeMillis() - startMs,
                lastErr.isEmpty() ? "Không tạo được video qua Google." : lastErr,
                manualRequired
        );
    }

    private Path saveMp4(String taskId, byte[] bytes) throws IOException {
        Files.createDirectories(mediaDir);
        String filename = taskId + ".mp4";
        Path out = mediaDir.resolve(filename);
        Files.write(out, bytes);
        return out;
    }

    public List<GoogleVeoApiClient.RefImage> decodeReferenceInputs(List<String> inputs, boolean hasStartFrame) {
        List<GoogleVeoApiClient.RefImage> out = new ArrayList<>();
        if (inputs == null || inputs.isEmpty()) return out;
        for (int i = 0; i < inputs.size(); i++) {
            String raw = inputs.get(i);
            if (raw == null || raw.isBlank()) continue;
            String role = (i == 0 && hasStartFrame) ? "start_frame" : "asset";
            GoogleVeoApiClient.RefImage decoded = decodeSingleRef(raw.trim(), role);
            if (decoded != null && decoded.bytes() != null && decoded.bytes().length > 0) {
                out.add(decoded);
            }
        }
        return out;
    }

    private GoogleVeoApiClient.RefImage decodeSingleRef(String raw, String role) {
        try {
            if (raw.startsWith("data:")) {
                int comma = raw.indexOf(',');
                if (comma > 0) {
                    String header = raw.substring(5, comma);
                    String mime = header.split(";")[0].trim();
                    if (mime.isEmpty()) mime = "image/png";
                    byte[] bytes = Base64.getDecoder().decode(raw.substring(comma + 1).trim());
                    return new GoogleVeoApiClient.RefImage(bytes, mime, role);
                }
            }
            // Local file path directly
            Path directPath = resolveLocalPortalPath(raw);
            if (directPath != null && Files.isRegularFile(directPath)) {
                byte[] bytes = Files.readAllBytes(directPath);
                return new GoogleVeoApiClient.RefImage(bytes, guessImageMime(directPath.toString()), role);
            }
            // HTTP(S) URL
            if (raw.startsWith("http://") || raw.startsWith("https://")) {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(raw))
                        .timeout(Duration.ofSeconds(20))
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body().length > 0) {
                    String ct = resp.headers().firstValue("content-type").orElse(guessImageMime(raw));
                    if (ct.contains(";")) ct = ct.split(";")[0].trim();
                    return new GoogleVeoApiClient.RefImage(resp.body(), ct, role);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private Path resolveLocalPortalPath(String raw) {
        String cleaned = raw;
        int q = cleaned.indexOf('?');
        if (q >= 0) cleaned = cleaned.substring(0, q);
        if (cleaned.startsWith("/comic-media/")) {
            return Paths.get("data", "comic-studio", cleaned.substring("/comic-media/".length()));
        }
        if (cleaned.startsWith("/affiliate-media/")) {
            return Paths.get("data", "affiliate-studio", cleaned.substring("/affiliate-media/".length()));
        }
        if (cleaned.startsWith("/google-media/")) {
            return mediaDir.resolve(cleaned.substring("/google-media/".length()));
        }
        if (cleaned.startsWith("/media/")) {
            return Paths.get("data", "media", cleaned.substring("/media/".length()));
        }
        try {
            Path p = Paths.get(cleaned);
            if (Files.isRegularFile(p)) return p;
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String guessImageMime(String path) {
        String low = path.toLowerCase(Locale.ROOT);
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".webp")) return "image/webp";
        return "image/png";
    }

    private static int parseDuration(Object val, int fallback) {
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.replaceAll("[^0-9]", ""));
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }
}
