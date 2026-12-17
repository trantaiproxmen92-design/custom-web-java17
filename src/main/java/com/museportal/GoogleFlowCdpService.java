package com.museportal;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Dieu khien Google Flow Web (https://labs.google/fx/tools/flow) qua Chrome Profile + CDP.
 * - Moi profile chi chay 1 job tai 1 thoi diem (ReentrantLock).
 * - Khong bao gio vuot/giai CAPTCHA: phat hien dang nhap Google hoac CAPTCHA se dung ngay
 *   va thong bao ro de nguoi dung thao tac truc tiep tren cua so Chrome dang mo.
 */
public final class GoogleFlowCdpService {
    public static final String FLOW_URL = "https://flow.google.com/";

    public static final class ManualActionRequiredException extends IOException {
        private final String reasonCode;

        public ManualActionRequiredException(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode != null ? reasonCode : "manual_action_required";
        }

        public String getReasonCode() {
            return reasonCode;
        }
    }

    public record ChatDeleteResult(
            boolean deleted,
            String reason,
            String chatPath,
            int attempts,
            boolean navigatedClean
    ) {}

    public record FlowResult(
            byte[] videoBytes,
            String mimeType,
            String model,
            String mode,
            String sourceUrl,
            Boolean chatDeleted,
            String chatDeleteNote
    ) {
        public FlowResult(byte[] videoBytes, String mimeType, String model, String mode, String sourceUrl) {
            this(videoBytes, mimeType, model, mode, sourceUrl, null, "");
        }
    }

    private final BrowserLauncherService browserLauncher;
    private final GoogleFlowAccountService accountService;
    private final long maxWaitMs;

    public GoogleFlowCdpService(
            BrowserLauncherService browserLauncher,
            GoogleFlowAccountService accountService) {
        this(browserLauncher, accountService, 360_000L);
    }

    public GoogleFlowCdpService(
            BrowserLauncherService browserLauncher,
            GoogleFlowAccountService accountService,
            long maxWaitMs) {
        this.browserLauncher = browserLauncher;
        this.accountService = accountService;
        this.maxWaitMs = Math.max(15_000L, maxWaitMs);
    }

    public static final int REF_MAX_LONG_SIDE = 1536;
    public static final float REF_JPEG_QUALITY = 0.90f;

    public record CompressedRef(byte[] bytes, String ext, int width, int height, boolean compressed) {}

    static CompressedRef compressReferenceImageForFlow(byte[] rawBytes, String rawMime) {
        return compressReferenceImageForFlow(rawBytes, rawMime, REF_MAX_LONG_SIDE, REF_JPEG_QUALITY);
    }

    static CompressedRef compressReferenceImageForFlow(
            byte[] rawBytes, String rawMime, int maxLongSide, float jpegQuality) {
        String lowMime = rawMime != null ? rawMime.toLowerCase(Locale.ROOT) : "";
        String fallbackExt = lowMime.contains("jpeg") || lowMime.contains("jpg")
                ? ".jpg"
                : (lowMime.contains("webp") ? ".webp" : ".png");
        if (rawBytes == null || rawBytes.length == 0) {
            return new CompressedRef(rawBytes != null ? rawBytes : new byte[0], fallbackExt, 0, 0, false);
        }
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(rawBytes));
            if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
                return new CompressedRef(rawBytes, fallbackExt, 0, 0, false);
            }
            int w = src.getWidth();
            int h = src.getHeight();
            int longSide = Math.max(w, h);
            int limit = Math.max(256, maxLongSide);
            int tw = w;
            int th = h;
            if (longSide > limit) {
                double scale = (double) limit / (double) longSide;
                tw = Math.max(1, (int) Math.round(w * scale));
                th = Math.max(1, (int) Math.round(h * scale));
            }
            BufferedImage rgb = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgb.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, tw, th);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.drawImage(src, 0, 0, tw, th, null);
            } finally {
                g.dispose();
            }

            Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
            if (!writers.hasNext()) {
                return new CompressedRef(rawBytes, fallbackExt, w, h, false);
            }
            ImageWriter writer = writers.next();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(rawBytes.length, 262_144));
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
                writer.setOutput(ios);
                ImageWriteParam param = writer.getDefaultWriteParam();
                if (param.canWriteCompressed()) {
                    param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    param.setCompressionQuality(Math.max(0.5f, Math.min(0.98f, jpegQuality)));
                }
                writer.write(null, new IIOImage(rgb, null, null), param);
            } finally {
                writer.dispose();
            }
            byte[] jpegBytes = baos.toByteArray();
            boolean wasAlreadyJpeg = lowMime.contains("jpeg") || lowMime.contains("jpg");
            if (wasAlreadyJpeg && tw == w && th == h && jpegBytes.length >= rawBytes.length) {
                return new CompressedRef(rawBytes, ".jpg", w, h, false);
            }
            return new CompressedRef(jpegBytes, ".jpg", tw, th, true);
        } catch (Exception ignored) {
            return new CompressedRef(rawBytes, fallbackExt, 0, 0, false);
        }
    }

    static int resolveMaxRefs(boolean isFlow20, String mode, int totalRefs) {
        if (totalRefs <= 0) return 0;
        if (isFlow20) {
            return Math.min(4, totalRefs);
        }
        return GoogleVeoApiClient.MODE_FRAMES.equals(mode)
                ? Math.min(2, totalRefs)
                : Math.min(3, totalRefs);
    }

    public static String mapModeDisplayLabel(String mode) {
        if (GoogleVeoApiClient.MODE_FRAMES.equalsIgnoreCase(mode)) return "Frames to Video";
        if (GoogleVeoApiClient.MODE_INGREDIENTS.equalsIgnoreCase(mode)) return "Ingredients to Video";
        return "Text to Video";
    }

    public static String mapModelDisplayLabel(String model) {
        String norm = GoogleVeoApiClient.normalizeModel(model);
        if (GoogleVeoApiClient.MODEL_FLOW_OMNI_FLASH.equals(norm)) return "Omni 1.2 Flash";
        if (GoogleVeoApiClient.MODEL_FLOW_VEO31_LITE_FREE.equals(norm)) return "Veo 3.1 - Lite [Lower Priority]";
        if (GoogleVeoApiClient.MODEL_FLOW_VEO31_LITE.equals(norm)) return "Veo 3.1 - Lite";
        if (GoogleVeoApiClient.MODEL_VEO_31_QUALITY.equals(norm)) return "Veo 3.1 - Quality";
        if (GoogleVeoApiClient.MODEL_VEO_20.equals(norm)) return "Veo 2";
        return "Veo 3.1 - Fast";
    }

    public Map<String, Object> launchProfile(GoogleFlowAccountService.FlowProfile profile) throws IOException {
        if (profile == null) {
            throw new IllegalArgumentException("Không tìm thấy Google Flow profile.");
        }
        if (GoogleFlowAccountService.isReservedMusePort(profile.cdpPort)) {
            throw new IllegalArgumentException(
                    "Port " + profile.cdpPort + " là cổng của Muse (9222–9299). Vui lòng đổi cổng Google Flow sang 9322+.");
        }
        // Google Flow Web luon ket noi truc tiep (khong dung proxy)
        Map<String, Object> res = browserLauncher.launchSimpleProfile(
                "gflow-" + profile.id,
                profile.cdpPort,
                FLOW_URL,
                "",
                ""
        );
        accountService.updateRuntimeStatus("flow", profile.id, "browser_open", "");
        res.put("profile_id", profile.id);
        res.put("label", profile.label);
        return res;
    }

    public Map<String, Object> checkProfileSession(GoogleFlowAccountService.FlowProfile profile) {
        Map<String, Object> res = new LinkedHashMap<>();
        if (profile == null) {
            res.put("ok", false);
            res.put("status", "not_found");
            res.put("message", "Không tìm thấy profile.");
            return res;
        }
        String browserWs = browserLauncher.queryBrowserWebSocketUrl(profile.cdpPort);
        if (browserWs.isEmpty()) {
            accountService.updateRuntimeStatus("flow", profile.id, "browser_closed", "");
            res.put("ok", false);
            res.put("status", "browser_closed");
            res.put("cdp_port", profile.cdpPort);
            res.put("message", "Chrome (port " + profile.cdpPort + ") chưa mở. Bấm \"Mở Chrome Flow\" để đăng nhập.");
            return res;
        }
        List<Map<String, Object>> pages = browserLauncher.listPageTargets(profile.cdpPort);
        String wsUrl = pickFlowTabWs(pages);
        if (wsUrl.isEmpty()) {
            accountService.updateRuntimeStatus("flow", profile.id, "needs_flow_tab", "");
            res.put("ok", false);
            res.put("status", "needs_flow_tab");
            res.put("cdp_port", profile.cdpPort);
            res.put("message", "Chrome đã mở nhưng chưa có tab Google Flow (labs.google/fx/tools/flow).");
            return res;
        }
        try (BrowserLauncherService.CdpSession cdp =
                     BrowserLauncherService.CdpSession.connect(browserLauncher.getHttpClient(), wsUrl)) {
            Map<String, Object> state = inspectPageState(cdp);
            String st = LocalJson.getString(state, "state", "unknown");
            String url = LocalJson.getString(state, "url", "");
            boolean ok = "ready".equals(st);
            String msg = switch (st) {
                case "ready" -> "Google Flow sẵn sàng trên port " + profile.cdpPort + " (" + url + ")";
                case "login_required" -> "Chưa đăng nhập Google. Vui lòng đăng nhập trực tiếp trong cửa sổ Chrome (port " + profile.cdpPort + ").";
                case "captcha_required" -> "Google đang hiện xác minh CAPTCHA. Vui lòng xác minh trực tiếp trong cửa sổ Chrome (port " + profile.cdpPort + ").";
                default -> "Trang Flow chưa sẵn sàng (" + url + "). Hãy mở vào giao diện tạo video Flow rồi kiểm tra lại.";
            };
            accountService.updateRuntimeStatus("flow", profile.id, st, ok ? "" : msg);
            res.put("ok", ok);
            res.put("status", st);
            res.put("url", url);
            res.put("cdp_port", profile.cdpPort);
            res.put("message", msg);
            return res;
        } catch (Exception e) {
            accountService.updateRuntimeStatus("flow", profile.id, "error", e.getMessage());
            res.put("ok", false);
            res.put("status", "error");
            res.put("message", "Không kiểm tra được tab Flow: " + e.getMessage());
            return res;
        }
    }

    public FlowResult generateVideo(
            GoogleFlowAccountService.FlowProfile profile,
            GoogleVeoApiClient.VeoRequest req,
            Path tempDir,
            GoogleVeoApiClient.ProgressCallback cb) throws IOException {
        if (profile == null) {
            throw new IOException("Google Flow profile null.");
        }
        ReentrantLock lock = accountService.getProfileLock(profile.id);
        lock.lock();
        List<Path> tempFiles = new ArrayList<>();
        try {
            if (cb != null) {
                cb.onProgress(8, "Đang kết nối Chrome Profile [" + profile.label + " · port " + profile.cdpPort + "]...");
            }
            if (browserLauncher.queryBrowserWebSocketUrl(profile.cdpPort).isEmpty()) {
                launchProfile(profile);
                sleepQuietly(1800);
            }

            String wsUrl = ensureFlowTabWs(profile.cdpPort);
            if (wsUrl.isEmpty()) {
                throw new IOException("Không mở được tab Google Flow trên Chrome port " + profile.cdpPort + ".");
            }

            String model = GoogleVeoApiClient.normalizeModel(req.model());
            String aspect = GoogleVeoApiClient.normalizeAspectRatio(req.aspectRatio());
            List<GoogleVeoApiClient.RefImage> refs = req.referenceImages() != null ? req.referenceImages() : List.of();
            String mode = GoogleVeoApiClient.resolveFlowMode(req.explicitMode(), refs, req.hasStartFrame());
            String modeLabel = mapModeDisplayLabel(mode);
            String modelLabel = mapModelDisplayLabel(model);

            try (BrowserLauncherService.CdpSession cdp =
                         BrowserLauncherService.CdpSession.connect(browserLauncher.getHttpClient(), wsUrl)) {
                cdp.call("Page.enable", Map.of(), 5000);
                cdp.call("DOM.enable", Map.of(), 5000);
                cdp.call("Runtime.enable", Map.of(), 5000);
                cdp.call("Network.enable", Map.of(), 5000);
                try {
                    cdp.call("Page.bringToFront", Map.of(), 3000);
                } catch (Exception ignored) {
                }

                // Ensure page is settled and check for login / CAPTCHA first
                Map<String, Object> initState = waitForFlowReadyOrGate(cdp, profile.cdpPort, 18_000L);
                assertNoManualGate(initState, profile.cdpPort);
                String pageUrl = LocalJson.getString(initState, "url", "").toLowerCase(Locale.ROOT);
                boolean isFlow20 = pageUrl.contains("flow.google.com");
                boolean autoDeleteChat = accountService == null || accountService.isAutoDeleteVideoChat();
                boolean promptSubmitted = false;

                if (isFlow20) {
                    dismissFlowWalkthroughIfPresent(cdp);
                }

                // Record existing chat session hrefs so project-page renders know which chat was newly created
                Set<String> existingChatHrefs = isFlow20 ? listSidebarChatHrefs(cdp) : Set.of();

                try {
                    // Record existing video URLs so we only grab the newly generated clip
                    Set<String> existingVideos = listVideoSources(cdp);

                    // 1. Select mode on legacy Labs Flow UI (skip unrelated clicks on Flow 2.0 chat UI)
                    if (cb != null) {
                        cb.onProgress(16, "Đang chuẩn bị Google Flow (" + modeLabel + " · " + modelLabel + " · " + aspect + ")...");
                    }
                    if (!isFlow20) {
                        selectFlowModeUi(cdp, modeLabel);
                        sleepQuietly(500);
                    }

                    // 2. Upload reference images via CDP Page.fileChooserOpened / DOM.setFileInputFiles
                    //    (Flow 2.0 Home clicks '+' directly; Flow 2.0 Project clicks '+' -> 'Upload media')
                    boolean uploadedRefs = false;
                    if (!refs.isEmpty() && !GoogleVeoApiClient.MODE_TEXT.equals(mode)) {
                        prepareCleanComposerBeforeUpload(cdp);
                        Files.createDirectories(tempDir);
                        int maxRefs = resolveMaxRefs(isFlow20, mode, refs.size());
                        if (cb != null) {
                            cb.onProgress(20, "Đang nén nhẹ " + maxRefs + " ảnh tham chiếu (JPEG q=90, max 1536px)...");
                        }
                        String batchTag = String.valueOf((System.nanoTime() / 1000L) % 1_000_000L);
                        List<String> filePaths = new ArrayList<>();
                        long rawTotalBytes = 0L;
                        long compTotalBytes = 0L;
                        for (int i = 0; i < maxRefs; i++) {
                            GoogleVeoApiClient.RefImage ref = refs.get(i);
                            byte[] raw = ref.bytes() != null ? ref.bytes() : new byte[0];
                            rawTotalBytes += raw.length;
                            CompressedRef comp = compressReferenceImageForFlow(raw, ref.mimeType());
                            compTotalBytes += comp.bytes().length;
                            Path tmp = tempDir.resolve("gf_" + batchTag + "_" + i + comp.ext()).toAbsolutePath();
                            Files.write(tmp, comp.bytes());
                            tempFiles.add(tmp);
                            filePaths.add(tmp.toString());
                        }
                        if (cb != null) {
                            cb.onProgress(22, "Đang batch upload " + filePaths.size() + " ảnh ("
                                    + Math.max(1, compTotalBytes / 1024) + " KB từ "
                                    + Math.max(1, rawTotalBytes / 1024) + " KB) lên Google Flow...");
                        }
                        uploadFilesToFlow(cdp, filePaths, cb);
                        uploadedRefs = true;
                        sleepQuietly(600);
                    }

                    // 3. Configure aspect ratio & model on legacy Labs Flow UI
                    if (!isFlow20) {
                        selectOptionByText(cdp, aspect);
                        selectOptionByText(cdp, modelLabel);
                    }

                    // 4. Fill prompt via trusted CDP Input.insertText & click Start generation via CDP mouse click
                    if (cb != null) {
                        cb.onProgress(32, "Đang nhập prompt và gửi lệnh dựng video trên Google Flow...");
                    }
                    String basePrompt = req.prompt() != null ? req.prompt().trim() : "";
                    String finalPrompt = isFlow20
                            ? buildFlow20VideoPrompt(basePrompt, modelLabel, aspect, req.durationSeconds())
                            : basePrompt;
                    boolean filled = fillPromptInFlow(cdp, finalPrompt, uploadedRefs);
                    if (!filled) {
                        throw new IOException("Không tìm thấy ô nhập prompt trên giao diện Google Flow (port " + profile.cdpPort + "). Hãy kiểm tra tab Flow trong Chrome.");
                    }
                    sleepQuietly(500);

                    boolean submitted = clickGenerateInFlow(cdp);
                    if (!submitted) {
                        throw new IOException("Không bấm được nút Start generation (→) trên Google Flow (port " + profile.cdpPort + ").");
                    }
                    promptSubmitted = true;

                    // 5. Poll for new video element while auto-approving credit dialog & guarding against CAPTCHA / login / errors
                    long startMs = System.currentTimeMillis();
                    long deadline = startMs + maxWaitMs;
                    int tick = 0;
                    boolean approvedOnce = false;
                    String generatedSrc = "";

                    while (System.currentTimeMillis() < deadline) {
                        tick++;
                        sleepQuietly(2500);

                        Map<String, Object> gate = inspectPageState(cdp);
                        assertNoManualGate(gate, profile.cdpPort);

                        if (tryApproveFlowCreditDialog(cdp)) {
                            approvedOnce = true;
                            if (cb != null) {
                                cb.onProgress(Math.min(55, 36 + tick * 2),
                                        "Google Flow [" + profile.label + "] đã xác nhận duyệt tạo video, đang render...");
                            }
                            sleepQuietly(1500);
                            continue;
                        }

                        String pageErr = detectFlowErrorBanner(cdp);
                        if (!pageErr.isEmpty()) {
                            throw new IOException("Google Flow báo lỗi: " + pageErr);
                        }

                        Set<String> currentVideos = listVideoSources(cdp);
                        for (String src : currentVideos) {
                            if (!src.isBlank() && !existingVideos.contains(src)) {
                                generatedSrc = src;
                                break;
                            }
                        }
                        if (!generatedSrc.isEmpty()) {
                            break;
                        }

                        if (cb != null) {
                            int pct = Math.min(84, 36 + tick * 2);
                            long elapsedSec = (System.currentTimeMillis() - startMs) / 1000L;
                            cb.onProgress(pct, "Google Flow [" + profile.label + "] đang render"
                                    + (approvedOnce ? " (đã duyệt)" : "") + " (" + elapsedSec + "s)...");
                        }
                    }

                    if (generatedSrc.isEmpty()) {
                        throw new IOException("Quá thời gian chờ Google Flow xuất video (" + (maxWaitMs / 1000L) + "s).");
                    }

                    if (cb != null) {
                        cb.onProgress(90, "Đang tải file MP4 từ Google Flow về máy...");
                    }
                    byte[] bytes = downloadFlowVideo(cdp, generatedSrc);
                    if (bytes == null || bytes.length == 0) {
                        throw new IOException("Không tải được dữ liệu MP4 từ Google Flow (" + generatedSrc + ").");
                    }

                    Boolean chatDeletedOut = null;
                    String chatDeleteNote = "";
                    if (isFlow20) {
                        if (autoDeleteChat) {
                            if (cb != null) {
                                cb.onProgress(95, "Đã tải video (" + (bytes.length / 1024) + " KB), đang xóa đoạn chat trên Google Flow...");
                            }
                            ChatDeleteResult delRes = deleteCurrentFlowChatWithRetry(cdp, existingChatHrefs, 3, true);
                            chatDeletedOut = delRes.deleted();
                            chatDeleteNote = delRes.reason();
                            if (cb != null) {
                                String suffix = delRes.deleted()
                                        ? " · 🧹 Đã xóa đoạn chat."
                                        : " · ⚠️ Chưa xóa được chat (" + delRes.reason() + ").";
                                cb.onProgress(98, "Đã lưu video Google Flow (" + (bytes.length / 1024) + " KB)" + suffix);
                            }
                        } else {
                            chatDeleteNote = "disabled";
                            if (cb != null) {
                                cb.onProgress(98, "Đã lưu video Google Flow (" + (bytes.length / 1024) + " KB) · Giữ đoạn chat (đang tắt tự xóa).");
                            }
                        }
                    } else {
                        chatDeleteNote = "legacy_flow_ui";
                        if (cb != null) {
                            cb.onProgress(98, "Đã lưu video Google Flow (" + (bytes.length / 1024) + " KB).");
                        }
                    }
                    return new FlowResult(bytes, "video/mp4", model, mode, generatedSrc, chatDeletedOut, chatDeleteNote);
                } catch (ManualActionRequiredException mare) {
                    // Keep the tab intact when user must solve CAPTCHA or sign in manually
                    throw mare;
                } catch (Exception innerEx) {
                    // Clean up failed / timed-out / rejected chat best-effort while CDP session is still open
                    if (isFlow20 && promptSubmitted && autoDeleteChat) {
                        try {
                            if (cb != null) {
                                cb.onProgress(95, "Đang dọn đoạn chat lỗi trên Google Flow...");
                            }
                            deleteCurrentFlowChatWithRetry(cdp, existingChatHrefs, 2, true);
                        } catch (Exception ignoredCleanup) {
                        }
                    }
                    throw innerEx;
                }
            } catch (ManualActionRequiredException mare) {
                throw mare;
            } catch (IOException ioe) {
                throw ioe;
            } catch (Exception ex) {
                String detail = (ex.getMessage() != null && !ex.getMessage().isBlank())
                        ? ex.getMessage()
                        : ex.getClass().getSimpleName();
                throw new IOException("Lỗi điều khiển Chrome CDP Google Flow: " + detail, ex);
            }
        } finally {
            for (Path tmp : tempFiles) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                }
            }
            lock.unlock();
        }
    }

    private String pickFlowTabWs(List<Map<String, Object>> pages) {
        if (pages == null || pages.isEmpty()) return "";
        for (Map<String, Object> p : pages) {
            String url = LocalJson.getString(p, "url", "").toLowerCase(Locale.ROOT);
            if (url.contains("flow.google.com") || (url.contains("labs.google") && url.contains("flow"))) {
                return LocalJson.getString(p, "webSocketDebuggerUrl", "");
            }
        }
        for (Map<String, Object> p : pages) {
            String url = LocalJson.getString(p, "url", "").toLowerCase(Locale.ROOT);
            if (url.contains("flow.google.com") || url.contains("labs.google") || url.contains("accounts.google.com")) {
                return LocalJson.getString(p, "webSocketDebuggerUrl", "");
            }
        }
        return "";
    }

    private String ensureFlowTabWs(int cdpPort) {
        List<Map<String, Object>> pages = browserLauncher.listPageTargets(cdpPort);
        String existing = pickFlowTabWs(pages);
        if (!existing.isEmpty()) return existing;
        try {
            HttpClient http = browserLauncher.getHttpClient();
            HttpRequest putReq = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + cdpPort + "/json/new?"
                            + URLEncoder.encode(FLOW_URL, StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(3))
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> resp = http.send(putReq, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                Map<String, Object> created = LocalJson.parseObject(resp.body());
                String newWs = LocalJson.getString(created, "webSocketDebuggerUrl", "");
                if (!newWs.isEmpty()) {
                    sleepQuietly(1800);
                    return newWs;
                }
            }
        } catch (Exception ignored) {
        }
        pages = browserLauncher.listPageTargets(cdpPort);
        if (!pages.isEmpty()) {
            return LocalJson.getString(pages.get(0), "webSocketDebuggerUrl", "");
        }
        return "";
    }

    private Map<String, Object> waitForFlowReadyOrGate(
            BrowserLauncherService.CdpSession cdp, int cdpPort, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Map<String, Object> last = Map.of("state", "loading", "url", "");
        boolean triedExitAbout = false;
        while (System.currentTimeMillis() < deadline) {
            last = inspectPageState(cdp);
            String st = LocalJson.getString(last, "state", "loading");
            if ("about_landing".equals(st) && !triedExitAbout) {
                triedExitAbout = true;
                String clicked = evalString(cdp, """
                        (() => {
                          const b = document.querySelector('button[aria-label="Create with Google Flow"]');
                          if (b) { b.click(); return 'clicked'; }
                          return '';
                        })()
                        """, 4000);
                if (!"clicked".equals(clicked)) {
                    cdp.call("Page.navigate", Map.of("url", FLOW_URL), 5000);
                }
                sleepQuietly(2000);
                continue;
            }
            if ("ready".equals(st) || "login_required".equals(st) || "captcha_required".equals(st)) {
                return last;
            }
            sleepQuietly(800);
        }
        return last;
    }

    private void assertNoManualGate(Map<String, Object> state, int cdpPort) throws ManualActionRequiredException {
        String st = LocalJson.getString(state, "state", "");
        if ("captcha_required".equals(st)) {
            throw new ManualActionRequiredException(
                    "captcha_required",
                    "Google Flow đang hiện xác minh CAPTCHA / chống bot. Vui lòng hoàn tất trực tiếp trong cửa sổ Chrome (port "
                            + cdpPort + ") rồi chạy lại.");
        }
        if ("login_required".equals(st)) {
            throw new ManualActionRequiredException(
                    "login_required",
                    "Chrome Profile (port " + cdpPort
                            + ") chưa đăng nhập tài khoản Google AI. Vui lòng đăng nhập trực tiếp trên cửa sổ Chrome rồi chạy lại.");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> inspectPageState(BrowserLauncherService.CdpSession cdp) throws Exception {
        String js = """
                (() => {
                  const url = String(location.href || '');
                  const lowerUrl = url.toLowerCase();
                  const text = String((document.body && document.body.innerText) || '').toLowerCase();
                  const isVisibleEl = (el) => {
                    if (!el) return false;
                    const r = el.getBoundingClientRect();
                    if (r.width < 120 || r.height < 120) return false;
                    let cur = el;
                    while (cur && cur.nodeType === 1) {
                      const cs = getComputedStyle(cur);
                      if (cs.visibility === 'hidden' || cs.display === 'none' || Number(cs.opacity) === 0) return false;
                      cur = cur.parentElement;
                    }
                    return true;
                  };
                  const challengeIframes = Array.from(document.querySelectorAll(
                    'iframe[src*="recaptcha"][src*="bframe"], iframe[src*="hcaptcha"], iframe[src*="turnstile"]'
                  ));
                  const hasVisibleChallenge = challengeIframes.some(isVisibleEl);
                  const hasCaptcha = hasVisibleChallenge
                    || text.includes('verify you are human')
                    || text.includes('unusual traffic from your computer')
                    || text.includes('i\\'m not a robot');
                  if (hasCaptcha) return JSON.stringify({ state: 'captcha_required', url });

                  if (lowerUrl.includes('flow.google.com/about')) {
                    return JSON.stringify({ state: 'about_landing', url });
                  }

                  const hasSignInBtn = Array.from(document.querySelectorAll('a,button')).some(el => {
                    const r = el.getBoundingClientRect();
                    if (r.width <= 0 || r.height <= 0) return false;
                    const t = (el.innerText || el.getAttribute('aria-label') || '').trim().toLowerCase();
                    return t === 'sign in' || t === 'sign in with google' || t === 'đăng nhập';
                  });
                  if (lowerUrl.includes('accounts.google.com') || hasSignInBtn) {
                    return JSON.stringify({ state: 'login_required', url });
                  }

                  const hasPrompt = Boolean(document.querySelector('textarea, [contenteditable="true"][role="textbox"], [contenteditable="true"]'));
                  const isFlowHost = lowerUrl.includes('flow.google.com') || lowerUrl.includes('labs.google');
                  if (isFlowHost && hasPrompt) {
                    return JSON.stringify({ state: 'ready', url });
                  }
                  if (isFlowHost) {
                    return JSON.stringify({ state: 'needs_flow_project', url });
                  }
                  return JSON.stringify({ state: 'loading', url });
                })()
                """;
        String json = evalString(cdp, js, 6000);
        if (json == null || json.isBlank()) return Map.of("state", "loading", "url", "");
        return LocalJson.parseObject(json);
    }

    private void selectFlowModeUi(BrowserLauncherService.CdpSession cdp, String modeLabel) {
        try {
            String js = """
                    ((targetLabel) => {
                      const want = targetLabel.toLowerCase();
                      const els = Array.from(document.querySelectorAll('button, [role="tab"], [role="option"], [role="menuitem"], div[tabindex]'));
                      for (const el of els) {
                        const txt = ((el.innerText || '') + ' ' + (el.getAttribute('aria-label') || '')).trim().toLowerCase();
                        if (txt.includes(want)) {
                          el.click();
                          return 'clicked';
                        }
                      }
                      // Try opening mode dropdown if collapsed
                      for (const el of els) {
                        const txt = ((el.innerText || '') + ' ' + (el.getAttribute('aria-label') || '')).trim().toLowerCase();
                        if (txt.includes('text to video') || txt.includes('frames to video') || txt.includes('ingredients to video')) {
                          el.click();
                          return 'opened_menu';
                        }
                      }
                      return 'none';
                    })(%s)
                    """.formatted(LocalJson.stringify(modeLabel));
            String r = evalString(cdp, js, 5000);
            if ("opened_menu".equals(r)) {
                sleepQuietly(450);
                evalString(cdp, js, 5000);
            }
        } catch (Exception ignored) {
        }
    }

    private void selectOptionByText(BrowserLauncherService.CdpSession cdp, String optionText) {
        if (optionText == null || optionText.isBlank()) return;
        try {
            String js = """
                    ((wantRaw) => {
                      const want = wantRaw.toLowerCase();
                      const els = Array.from(document.querySelectorAll('button, [role="option"], [role="menuitem"], [role="radio"], li'));
                      for (const el of els) {
                        const txt = ((el.innerText || '') + ' ' + (el.getAttribute('aria-label') || '')).trim().toLowerCase();
                        if (txt === want || txt.includes(want)) {
                          el.click();
                          return 'ok';
                        }
                      }
                      return 'none';
                    })(%s)
                    """.formatted(LocalJson.stringify(optionText));
            evalString(cdp, js, 4000);
        } catch (Exception ignored) {
        }
    }

    static int extractFileChooserBackendNodeId(Map<String, Object> cdpEvent) {
        if (cdpEvent == null) return 0;
        Map<String, Object> params = cdpEvent.get("params") instanceof Map<?, ?> m
                ? castMap(m) : cdpEvent;
        Object raw = params.get("backendNodeId");
        return raw instanceof Number n ? n.intValue() : 0;
    }

    static String extractFileChooserMode(Map<String, Object> cdpEvent) {
        if (cdpEvent == null) return "selectSingle";
        Map<String, Object> params = cdpEvent.get("params") instanceof Map<?, ?> m
                ? castMap(m) : cdpEvent;
        String mode = LocalJson.getString(params, "mode", "selectSingle");
        return mode.isBlank() ? "selectSingle" : mode;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> raw) {
        return (Map<String, Object>) raw;
    }

    private boolean dismissFlowWalkthroughIfPresent(BrowserLauncherService.CdpSession cdp) {
        boolean dismissedAny = false;
        for (int pass = 0; pass < 3; pass++) {
            try {
                String ptJson = evalString(cdp, """
                        (() => {
                          const isVis = (el) => {
                            if (!el) return false;
                            const r = el.getBoundingClientRect();
                            if (r.width <= 0 || r.height <= 0) return false;
                            const cs = getComputedStyle(el);
                            return cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                          };
                          const shield = document.querySelector('.walkthrough-click-shield, .walkthrough-dialog, .walkthrough-overlay');
                          if (!shield) return '';
                          const shieldVis = isVis(shield) || Array.from(document.querySelectorAll('.walkthrough-click-shield, .walkthrough-dialog')).some(isVis);
                          if (!shieldVis) return '';

                          const btns = Array.from(document.querySelectorAll(
                            '.walkthrough-actions button, .walkthrough-dialog button, .walkthrough-overlay button, button.walkthrough-action-button'
                          )).filter(b => isVis(b) && !b.disabled);
                          let pick = btns.find(b => {
                            const t = (b.innerText || b.getAttribute('aria-label') || '').trim().toLowerCase();
                            return t === 'skip' || t === 'bỏ qua' || t === 'dismiss' || t === 'close' || t === 'đóng'
                              || t === 'got it' || t === 'done' || t === 'xong';
                          });
                          if (!pick && btns.length > 0) {
                            pick = btns[btns.length - 1];
                          }
                          if (pick) {
                            const r = pick.getBoundingClientRect();
                            return JSON.stringify({ action: 'click', x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                          }
                          return JSON.stringify({ action: 'escape' });
                        })()
                        """, 3000);
                if (ptJson == null || !ptJson.startsWith("{")) {
                    break;
                }
                Map<String, Object> m = LocalJson.parseObject(ptJson);
                if ("click".equals(m.get("action"))) {
                    dispatchClick(cdp, ((Number) m.get("x")).intValue(), ((Number) m.get("y")).intValue());
                } else {
                    dispatchEscapeKey(cdp);
                }
                dismissedAny = true;
                sleepQuietly(350);
            } catch (Exception ignored) {
                break;
            }
        }
        return dismissedAny;
    }

    private void prepareCleanComposerBeforeUpload(BrowserLauncherService.CdpSession cdp) {
        try {
            dismissFlowWalkthroughIfPresent(cdp);
            closeAssetPickerIfOpen(cdp);
            String clearPt = evalString(cdp, """
                    (() => {
                      const clr = document.querySelector('button[aria-label="Clear prompt"]:not([disabled])');
                      if (!clr) return '';
                      const r = clr.getBoundingClientRect();
                      if (r.width <= 0 || r.height <= 0) return '';
                      return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                    })()
                    """, 3000);
            if (clearPt != null && clearPt.startsWith("{")) {
                Map<String, Object> pt = LocalJson.parseObject(clearPt);
                dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
                sleepQuietly(250);
            }
        } catch (Exception ignored) {
        }
    }

    private String findUploadMediaButtonPoint(BrowserLauncherService.CdpSession cdp) throws Exception {
        return evalString(cdp, """
                (() => {
                  const isVis = (el) => {
                    if (!el || el.disabled || el.getAttribute('aria-disabled') === 'true') return false;
                    const r = el.getBoundingClientRect();
                    if (r.width <= 0 || r.height <= 0) return false;
                    const cs = getComputedStyle(el);
                    return cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                  };
                  const els = Array.from(document.querySelectorAll('button, [role="button"], label, a, div[tabindex]'));
                  for (const el of els) {
                    if (!isVis(el)) continue;
                    const txt = (el.innerText || '').trim().toLowerCase().replace(/\\s+/g, ' ');
                    const aria = (el.getAttribute('aria-label') || '').trim().toLowerCase();
                    if (txt.includes('upload media')
                        || aria.includes('upload media')
                        || txt.includes('upload from')
                        || txt.includes('upload file')
                        || txt.includes('tải lên')) {
                      const r = el.getBoundingClientRect();
                      return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2), text: txt });
                    }
                  }
                  return '';
                })()
                """, 4000);
    }

    private String findPlusButtonPoint(BrowserLauncherService.CdpSession cdp) throws Exception {
        return evalString(cdp, """
                (() => {
                  const isVis = (el) => {
                    if (!el || el.disabled || el.getAttribute('aria-disabled') === 'true') return false;
                    const r = el.getBoundingClientRect();
                    if (r.width <= 0 || r.height <= 0) return false;
                    const cs = getComputedStyle(el);
                    return cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                  };
                  const prio = [
                    'button[aria-label="Add ingredients to the prompt box"]',
                    'button[aria-label="Upload"]',
                    'button[aria-label*="ingredient" i]',
                    'button[aria-label*="add media" i]',
                    'button[aria-label*="attach" i]',
                    'button[aria-label*="upload" i]'
                  ];
                  for (const sel of prio) {
                    const el = document.querySelector(sel);
                    if (isVis(el)) {
                      const r = el.getBoundingClientRect();
                      return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2), sel });
                    }
                  }
                  const ce = document.querySelector('[contenteditable="true"]');
                  const ceR = ce ? ce.getBoundingClientRect() : null;
                  if (ceR && ceR.width > 0) {
                    for (const b of Array.from(document.querySelectorAll('button'))) {
                      if (!isVis(b)) continue;
                      const r = b.getBoundingClientRect();
                      if (Math.abs((r.y + r.height / 2) - (ceR.y + ceR.height / 2)) > 140) continue;
                      const txt = (b.innerText || '').trim().toLowerCase();
                      const aria = (b.getAttribute('aria-label') || '').trim().toLowerCase();
                      if (txt === 'add' || txt === '+' || aria.includes('add')) {
                        return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2), sel: 'near-ce-add' });
                      }
                    }
                  }
                  return '';
                })()
                """, 4000);
    }

    private Map<String, Object> snapshotComposerAndPopover(BrowserLauncherService.CdpSession cdp) {
        try {
            String json = evalString(cdp, """
                    (() => {
                      const isVis = (el) => {
                        if (!el) return false;
                        const r = el.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) return false;
                        const cs = getComputedStyle(el);
                        return cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                      };
                      const popoverRoot = Array.from(document.querySelectorAll('.add-menu-popover-container, .flow-menu-panel, .cdk-overlay-pane'))
                        .find(el => isVis(el) && (
                          el.querySelector('input[placeholder*="Search assets" i]') ||
                          (el.innerText || '').toLowerCase().includes('upload media')
                        )) || null;
                      const searchEl = document.querySelector('input[placeholder*="Search assets" i]');
                      const popoverOpen = !!popoverRoot || isVis(searchEl);

                      // Detect enabled 'Add to prompt' button inside Asset Picker detail pane
                      let addToPromptBtn = null;
                      let addToPromptEnabled = false;
                      const scope = popoverRoot || document;
                      const exactAddBtn = scope.querySelector('button.detail-add-to-prompt-btn');
                      const addCandidates = exactAddBtn
                        ? [exactAddBtn, ...Array.from(scope.querySelectorAll('button, [role="button"]'))]
                        : Array.from(scope.querySelectorAll('button, [role="button"]'));
                      for (const b of addCandidates) {
                        if (!isVis(b)) continue;
                        const t = ((b.innerText || '') + ' ' + (b.getAttribute('aria-label') || '')).trim().toLowerCase().replace(/\\s+/g, ' ');
                        if (b === exactAddBtn || t.includes('add to prompt') || t.includes('thêm vào prompt')) {
                          const r = b.getBoundingClientRect();
                          addToPromptEnabled = !b.disabled && b.getAttribute('aria-disabled') !== 'true';
                          addToPromptBtn = { x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2), enabled: addToPromptEnabled };
                          break;
                        }
                      }

                      // Preview image + detail pane text + asset list rows inside popover
                      let previewAlt = '';
                      let previewSrc = '';
                      let detailText = '';
                      const popoverCards = [];
                      if (popoverRoot) {
                        const detailPane = popoverRoot.querySelector('flow-add-menu-detail-pane');
                        if (detailPane && isVis(detailPane)) {
                          detailText = (detailPane.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 300);
                        }
                        const prevImg = popoverRoot.querySelector('.detail-preview-box img, img[alt^="Preview of"]');
                        if (prevImg && isVis(prevImg)) {
                          previewAlt = (prevImg.alt || '').trim();
                          previewSrc = prevImg.currentSrc || prevImg.src || '';
                        }
                        const assetItems = Array.from(popoverRoot.querySelectorAll('flow-add-menu-asset-item'));
                        if (assetItems.length > 0) {
                          for (const it of assetItems) {
                            const row = it.closest('button, [role="option"], [role="listitem"]') || it.firstElementChild || it;
                            if (!isVis(row)) continue;
                            const rr = row.getBoundingClientRect();
                            const rowText = (it.innerText || row.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 140);
                            const lowRow = rowText.toLowerCase();
                            const rowUploading = lowRow === 'uploading' || lowRow.startsWith('uploading ') || lowRow.includes(' uploading ');
                            const img = it.querySelector('img');
                            const src = img ? (img.currentSrc || img.src || '') : '';
                            popoverCards.push({
                              src,
                              text: rowText,
                              uploading: rowUploading,
                              x: Math.round(rr.x + rr.width / 2),
                              y: Math.round(rr.y + rr.height / 2)
                            });
                          }
                        } else {
                          for (const img of Array.from(popoverRoot.querySelectorAll('.asset-thumbnail img, img'))) {
                            if (!isVis(img)) continue;
                            if (img.closest('.detail-preview-box')) continue;
                            const r = img.getBoundingClientRect();
                            if (r.width < 24 || r.height < 24) continue;
                            const src = img.currentSrc || img.src || '';
                            if (!src) continue;
                            const row = img.closest('button, [role="option"], [role="listitem"], [class*="row" i]') || img.parentElement;
                            const rowText = row ? (row.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 140) : '';
                            const rr = (row && isVis(row)) ? row.getBoundingClientRect() : r;
                            popoverCards.push({
                              src,
                              text: rowText,
                              uploading: rowText.toLowerCase().startsWith('uploading'),
                              x: Math.round(rr.x + Math.min(rr.width / 2, 80)),
                              y: Math.round(rr.y + rr.height / 2)
                            });
                          }
                        }
                      }

                      const ce = document.querySelector('[contenteditable="true"]');
                      let composerMediaCount = 0;
                      const ingredientChips = Array.from(document.querySelectorAll('flow-ingredient-chip'))
                        .filter(el => isVis(el) && !(popoverRoot && popoverRoot.contains(el))).length;
                      if (ce) {
                        const ceR = ce.getBoundingClientRect();
                        const inlineChips = ce.querySelectorAll(
                          'img, [contenteditable="false"], [data-node-view-wrapper], [class*="mention" i], [class*="chip" i], [class*="asset" i], [class*="ingredient" i]'
                        ).length;
                        let nearAttachImgs = 0;
                        for (const img of Array.from(document.querySelectorAll('img'))) {
                          if (popoverRoot && popoverRoot.contains(img)) continue;
                          if (!isVis(img)) continue;
                          const src = img.currentSrc || img.src || '';
                          if (!src || src.includes('/banners/') || src.includes('/zero_states/') || src.includes('gstatic.com/gb/') || src.includes('lh3.google.com')) continue;
                          const r = img.getBoundingClientRect();
                          if (r.width >= 20 && r.height >= 20 && r.width <= 180 && Math.abs(r.y - ceR.y) < 260) {
                            if (src.startsWith('blob:') || src.includes('/asb/') || src.startsWith('data:image/')) {
                              nearAttachImgs++;
                            }
                          }
                        }
                        let box = ce.closest('form, [class*="prompt" i], [class*="composer" i]');
                        if (!box) box = ce.parentElement && ce.parentElement.parentElement ? ce.parentElement.parentElement.parentElement : ce.parentElement;
                        let removeBtns = 0;
                        if (box) {
                          for (const b of Array.from(box.querySelectorAll('button[aria-label*="remove" i], button[aria-label*="delete" i]'))) {
                            if (popoverRoot && popoverRoot.contains(b)) continue;
                            if (isVis(b)) removeBtns++;
                          }
                        }
                        composerMediaCount = Math.max(ingredientChips, inlineChips, nearAttachImgs, removeBtns);
                      } else {
                        composerMediaCount = ingredientChips;
                      }

                      const hasSpinner = Array.from(document.querySelectorAll('[role="progressbar"], mat-spinner, mat-progress-spinner, [class*="spinner" i]'))
                        .some(el => {
                          if (!isVis(el)) return false;
                          if (popoverRoot && popoverRoot.contains(el)) return true;
                          const r = el.getBoundingClientRect();
                          return ce ? Math.abs(r.y - ce.getBoundingClientRect().y) < 320 : false;
                        });
                      let hasUploadingLabel = false;
                      if (popoverRoot) {
                        const lines = (popoverRoot.innerText || '').split(/\\r?\\n/).map(s => s.trim().toLowerCase());
                        hasUploadingLabel = lines.some(l => l === 'uploading' || l === 'uploading...' || l.startsWith('uploading '));
                      }
                      const uploading = hasSpinner || hasUploadingLabel;

                      return JSON.stringify({
                        popoverOpen,
                        uploading,
                        composerMediaCount,
                        addToPromptBtn,
                        previewAlt,
                        previewSrc,
                        detailText,
                        popoverCards
                      });
                    })()
                    """, 4500);
            if (json != null && json.startsWith("{")) {
                return LocalJson.parseObject(json);
            }
        } catch (Exception ignored) {
        }
        return Map.of();
    }

    private static String normalizeFlowAssetKey(String url) {
        if (url == null || url.isBlank()) return "";
        int eq = url.lastIndexOf('=');
        int slash = url.lastIndexOf('/');
        return (eq > slash && eq > 0) ? url.substring(0, eq) : url;
    }

    @SuppressWarnings("unchecked")
    private void waitForUploadSettlementAndAttach(
            BrowserLauncherService.CdpSession cdp,
            int beforeComposerCount,
            Set<String> beforePopoverImgs,
            String expectedFileName,
            boolean openedViaUploadMedia) throws Exception {
        long start = System.currentTimeMillis();
        long deadline = start + 25_000L;
        long lastRowClickMs = 0L;
        long lastAddClickMs = 0L;
        int addClickAttempts = 0;
        String lowerFile = expectedFileName != null ? expectedFileName.toLowerCase(Locale.ROOT) : "";

        while (System.currentTimeMillis() < deadline) {
            sleepQuietly(550);
            long elapsed = System.currentTimeMillis() - start;
            Map<String, Object> snap = snapshotComposerAndPopover(cdp);
            boolean popoverOpen = Boolean.TRUE.equals(snap.get("popoverOpen"));
            boolean uploading = Boolean.TRUE.equals(snap.get("uploading"));
            int composerCount = snap.get("composerMediaCount") instanceof Number n ? n.intValue() : 0;

            // Success condition: a new ingredient chip / thumbnail appeared in the prompt composer!
            if (composerCount > beforeComposerCount && (!popoverOpen || addClickAttempts > 0 || !openedViaUploadMedia)) {
                return;
            }

            // Flow 2.0 Project Asset Picker: upload places the image at the top of flow-add-menu-asset-list
            // as "Uploading <filename> Image" -> once uploaded becomes "image <filename> Image" (no <img> yet).
            // Wait until that row is no longer uploading, click the row to load it into the detail pane,
            // then click 'Add to prompt' to attach it as a <flow-ingredient-chip>.
            if (popoverOpen) {
                Map<String, Object> matchedRow = null;
                if (snap.get("popoverCards") instanceof List<?> cardsRaw) {
                    for (Object o : cardsRaw) {
                        if (!(o instanceof Map<?, ?> mRaw)) continue;
                        Map<String, Object> card = castMap(mRaw);
                        String rowText = LocalJson.getString(card, "text", "").toLowerCase(Locale.ROOT);
                        String cardKey = normalizeFlowAssetKey(LocalJson.getString(card, "src", ""));
                        if ((!lowerFile.isEmpty() && rowText.contains(lowerFile))
                                || (!cardKey.isEmpty() && !beforePopoverImgs.contains(cardKey))) {
                            matchedRow = card;
                            break;
                        }
                    }
                }

                boolean rowStillUploading = matchedRow != null && Boolean.TRUE.equals(matchedRow.get("uploading"));
                if (rowStillUploading) {
                    // Wait for Google's upload to complete before selecting/attaching
                    continue;
                }

                String previewAlt = LocalJson.getString(snap, "previewAlt", "").toLowerCase(Locale.ROOT);
                String detailText = LocalJson.getString(snap, "detailText", "").toLowerCase(Locale.ROOT);
                String previewKey = normalizeFlowAssetKey(LocalJson.getString(snap, "previewSrc", ""));
                boolean previewMatchesFile = !lowerFile.isEmpty()
                        && (previewAlt.contains(lowerFile) || detailText.contains(lowerFile));
                boolean previewIsNewAsset = !previewKey.isEmpty() && !beforePopoverImgs.contains(previewKey);

                // Click the uploaded asset row in the list so it loads into flow-add-menu-detail-pane
                if (!previewMatchesFile && !previewIsNewAsset
                        && matchedRow != null
                        && (System.currentTimeMillis() - lastRowClickMs) >= 1400L) {
                    int cx = matchedRow.get("x") instanceof Number n ? n.intValue() : 0;
                    int cy = matchedRow.get("y") instanceof Number n ? n.intValue() : 0;
                    if (cx > 0 && cy > 0) {
                        dispatchClick(cdp, cx, cy);
                        lastRowClickMs = System.currentTimeMillis();
                        sleepQuietly(700);
                        continue;
                    }
                }

                Map<String, Object> addBtn = snap.get("addToPromptBtn") instanceof Map<?, ?> m ? castMap(m) : null;
                boolean addBtnEnabled = addBtn != null && Boolean.TRUE.equals(addBtn.get("enabled"));
                boolean readyToClickAdd = addBtnEnabled
                        && (previewMatchesFile || previewIsNewAsset)
                        && addClickAttempts < 3
                        && (System.currentTimeMillis() - lastAddClickMs) >= 1800L;

                if (readyToClickAdd) {
                    int ax = addBtn.get("x") instanceof Number n ? n.intValue() : 0;
                    int ay = addBtn.get("y") instanceof Number n ? n.intValue() : 0;
                    if (ax > 0 && ay > 0) {
                        dispatchClick(cdp, ax, ay);
                        lastAddClickMs = System.currentTimeMillis();
                        addClickAttempts++;
                        sleepQuietly(850);
                        continue;
                    }
                }
            }

            if (addClickAttempts > 0 && !popoverOpen) {
                return;
            }
            if (!uploading && !popoverOpen && !openedViaUploadMedia && elapsed >= 2200L) {
                return;
            }
        }
    }

    private void closeAssetPickerIfOpen(BrowserLauncherService.CdpSession cdp) {
        try {
            Map<String, Object> snap = snapshotComposerAndPopover(cdp);
            if (!Boolean.TRUE.equals(snap.get("popoverOpen"))) return;
            dispatchEscapeKey(cdp);
            sleepQuietly(350);
            snap = snapshotComposerAndPopover(cdp);
            if (!Boolean.TRUE.equals(snap.get("popoverOpen"))) return;
            // Fallback: click close ('x') toggle button near composer
            String closePt = evalString(cdp, """
                    (() => {
                      const ce = document.querySelector('[contenteditable="true"]');
                      const ceR = ce ? ce.getBoundingClientRect() : null;
                      if (!ceR) return '';
                      for (const b of Array.from(document.querySelectorAll('button'))) {
                        const r = b.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) continue;
                        if (Math.abs((r.y + r.height / 2) - (ceR.y + ceR.height / 2)) > 120) continue;
                        const txt = (b.innerText || '').trim().toLowerCase();
                        const aria = (b.getAttribute('aria-label') || '').trim().toLowerCase();
                        if (txt === 'close' || txt === '×' || txt === 'x' || aria.includes('close')) {
                          return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                        }
                      }
                      return '';
                    })()
                    """, 3000);
            if (closePt != null && closePt.startsWith("{")) {
                Map<String, Object> pt = LocalJson.parseObject(closePt);
                dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
                sleepQuietly(300);
            }
        } catch (Exception ignored) {
        }
    }

    private void dispatchEscapeKey(BrowserLauncherService.CdpSession cdp) throws Exception {
        Map<String, Object> kd = new LinkedHashMap<>();
        kd.put("type", "rawKeyDown");
        kd.put("key", "Escape");
        kd.put("code", "Escape");
        kd.put("windowsVirtualKeyCode", 27);
        kd.put("nativeVirtualKeyCode", 27);
        cdp.call("Input.dispatchKeyEvent", kd, 3000);
        Map<String, Object> ku = new LinkedHashMap<>(kd);
        ku.put("type", "keyUp");
        cdp.call("Input.dispatchKeyEvent", ku, 3000);
    }

    private int readComposerMediaCount(BrowserLauncherService.CdpSession cdp) {
        Map<String, Object> snap = snapshotComposerAndPopover(cdp);
        return snap.get("composerMediaCount") instanceof Number n ? n.intValue() : 0;
    }

    private boolean ensureAssetPickerPopoverOpen(BrowserLauncherService.CdpSession cdp) throws Exception {
        Map<String, Object> snap = snapshotComposerAndPopover(cdp);
        if (Boolean.TRUE.equals(snap.get("popoverOpen"))) {
            return true;
        }
        String plusPt = findPlusButtonPoint(cdp);
        if (plusPt == null || !plusPt.startsWith("{")) {
            return false;
        }
        Map<String, Object> pt = LocalJson.parseObject(plusPt);
        dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
        for (int attempt = 0; attempt < 10; attempt++) {
            sleepQuietly(220);
            Map<String, Object> cur = snapshotComposerAndPopover(cdp);
            if (Boolean.TRUE.equals(cur.get("popoverOpen"))) {
                return true;
            }
        }
        return false;
    }

    private boolean uploadSingleFileIntoAssetPicker(
            BrowserLauncherService.CdpSession cdp, String singleFilePath) throws Exception {
        if (!ensureAssetPickerPopoverOpen(cdp)) {
            return false;
        }
        String uploadMediaPt = findUploadMediaButtonPoint(cdp);
        if (uploadMediaPt == null || !uploadMediaPt.startsWith("{")) {
            for (int attempt = 0; attempt < 6; attempt++) {
                sleepQuietly(250);
                uploadMediaPt = findUploadMediaButtonPoint(cdp);
                if (uploadMediaPt != null && uploadMediaPt.startsWith("{")) break;
            }
        }
        if (uploadMediaPt == null || !uploadMediaPt.startsWith("{")) {
            return false;
        }
        CompletableFuture<Map<String, Object>> chooserFut = cdp.expectEvent("Page.fileChooserOpened");
        Map<String, Object> chooserEv = null;
        try {
            Map<String, Object> um = LocalJson.parseObject(uploadMediaPt);
            dispatchClick(cdp, ((Number) um.get("x")).intValue(), ((Number) um.get("y")).intValue());
            try {
                chooserEv = chooserFut.get(4500, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
        } finally {
            cdp.clearEventWaiter("Page.fileChooserOpened", chooserFut);
        }
        if (chooserEv != null) {
            int backendNodeId = extractFileChooserBackendNodeId(chooserEv);
            if (backendNodeId > 0) {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("backendNodeId", backendNodeId);
                params.put("files", List.of(singleFilePath));
                Map<String, Object> resp = cdp.call("DOM.setFileInputFiles", params, 10_000);
                if (resp != null && !resp.containsKey("error")) {
                    return true;
                }
            }
        }
        List<Integer> fallbackIds = queryFileInputNodeIds(cdp);
        if (!fallbackIds.isEmpty()) {
            attachFilesByNodeIds(cdp, fallbackIds, List.of(singleFilePath));
            return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private boolean attachUploadedAssetByFileName(
            BrowserLauncherService.CdpSession cdp,
            String expectedFileName,
            int expectedComposerCount,
            long timeoutMs) throws Exception {
        String lowerFile = expectedFileName != null ? expectedFileName.trim().toLowerCase(Locale.ROOT) : "";
        if (lowerFile.isEmpty()) return false;

        if (!ensureAssetPickerPopoverOpen(cdp)) {
            return readComposerMediaCount(cdp) >= expectedComposerCount;
        }

        long start = System.currentTimeMillis();
        long deadline = start + Math.max(8_000L, timeoutMs);
        long lastRowClickMs = 0L;
        long lastAddClickMs = 0L;
        int addClickAttempts = 0;
        boolean everSawRow = false;

        while (System.currentTimeMillis() < deadline) {
            Map<String, Object> snap = snapshotComposerAndPopover(cdp);
            boolean popoverOpen = Boolean.TRUE.equals(snap.get("popoverOpen"));
            int composerCount = snap.get("composerMediaCount") instanceof Number n ? n.intValue() : 0;

            if (composerCount >= expectedComposerCount && (!popoverOpen || addClickAttempts > 0)) {
                return true;
            }
            if (addClickAttempts > 0 && !popoverOpen && composerCount >= expectedComposerCount) {
                return true;
            }

            if (!popoverOpen) {
                // Popover closed unexpectedly before expected chip count was reached — reopen once to verify/select
                if (composerCount >= expectedComposerCount) return true;
                if (!ensureAssetPickerPopoverOpen(cdp)) {
                    return readComposerMediaCount(cdp) >= expectedComposerCount;
                }
                sleepQuietly(350);
                continue;
            }

            Map<String, Object> matchedRow = null;
            if (snap.get("popoverCards") instanceof List<?> cardsRaw) {
                for (Object o : cardsRaw) {
                    if (!(o instanceof Map<?, ?> mRaw)) continue;
                    Map<String, Object> card = castMap(mRaw);
                    String rowText = LocalJson.getString(card, "text", "").toLowerCase(Locale.ROOT);
                    if (rowText.contains(lowerFile)) {
                        matchedRow = card;
                        everSawRow = true;
                        break;
                    }
                }
            }

            boolean rowStillUploading = matchedRow != null && Boolean.TRUE.equals(matchedRow.get("uploading"));
            if (rowStillUploading) {
                sleepQuietly(450);
                continue;
            }

            String previewAlt = LocalJson.getString(snap, "previewAlt", "").toLowerCase(Locale.ROOT);
            String detailText = LocalJson.getString(snap, "detailText", "").toLowerCase(Locale.ROOT);
            boolean previewMatchesFile = previewAlt.contains(lowerFile) || detailText.contains(lowerFile);

            // If this file has never shown up in the list or detail pane after 8.5s, bail early so 1-shot retry runs fast
            long elapsed = System.currentTimeMillis() - start;
            if (!everSawRow && !previewMatchesFile && elapsed >= 8_500L) {
                return false;
            }

            if (!previewMatchesFile && matchedRow != null && (System.currentTimeMillis() - lastRowClickMs) >= 1100L) {
                int cx = matchedRow.get("x") instanceof Number n ? n.intValue() : 0;
                int cy = matchedRow.get("y") instanceof Number n ? n.intValue() : 0;
                if (cx > 0 && cy > 0) {
                    dispatchClick(cdp, cx, cy);
                    lastRowClickMs = System.currentTimeMillis();
                    sleepQuietly(450);
                    continue;
                }
            }

            Map<String, Object> addBtn = snap.get("addToPromptBtn") instanceof Map<?, ?> m ? castMap(m) : null;
            boolean addBtnEnabled = addBtn != null && Boolean.TRUE.equals(addBtn.get("enabled"));
            if (previewMatchesFile && addBtnEnabled && addClickAttempts < 3
                    && (System.currentTimeMillis() - lastAddClickMs) >= 1400L) {
                int ax = addBtn.get("x") instanceof Number n ? n.intValue() : 0;
                int ay = addBtn.get("y") instanceof Number n ? n.intValue() : 0;
                if (ax > 0 && ay > 0) {
                    dispatchClick(cdp, ax, ay);
                    lastAddClickMs = System.currentTimeMillis();
                    addClickAttempts++;
                    sleepQuietly(650);
                    continue;
                }
            }

            sleepQuietly(400);
        }
        return readComposerMediaCount(cdp) >= expectedComposerCount;
    }

    private void uploadFilesToFlow(BrowserLauncherService.CdpSession cdp, List<String> filePaths) throws Exception {
        uploadFilesToFlow(cdp, filePaths, null);
    }

    @SuppressWarnings("unchecked")
    private void uploadFilesToFlow(
            BrowserLauncherService.CdpSession cdp,
            List<String> filePaths,
            GoogleVeoApiClient.ProgressCallback cb) throws Exception {
        if (filePaths == null || filePaths.isEmpty()) return;

        int totalFiles = filePaths.size();
        int initialComposerCount = readComposerMediaCount(cdp);

        // Fast path: if an <input type=file> is already mounted in the DOM (e.g. legacy Labs Flow
        // or Flow 2.0 Home after prior open), set all files directly in one call.
        List<Integer> existingInputs = queryFileInputNodeIds(cdp);
        if (!existingInputs.isEmpty()) {
            attachFilesByNodeIds(cdp, existingInputs, filePaths);
            long deadline = System.currentTimeMillis() + 8_000L;
            while (System.currentTimeMillis() < deadline) {
                sleepQuietly(400);
                if (readComposerMediaCount(cdp) >= initialComposerCount + totalFiles) break;
            }
            return;
        }

        // Flow 2.0 path: intercept native OS file chooser so Page.fileChooserOpened delivers
        // backendNodeId (works even for detached/off-DOM <input type=file> created by Angular).
        try {
            cdp.call("Page.setInterceptFileChooserDialog", Map.of("enabled", Boolean.TRUE), 4000);
        } catch (Exception ignored) {
        }
        try {
            CompletableFuture<Map<String, Object>> chooserFut = cdp.expectEvent("Page.fileChooserOpened");
            Map<String, Object> chooserEv = null;
            boolean openedViaUploadMedia = false;
            try {
                String uploadMediaPt = findUploadMediaButtonPoint(cdp);

                // Step 1: If 'Upload media' is not already visible, click '+' to open Asset Picker
                // (on Flow 2.0 Home page, '+' itself directly triggers Page.fileChooserOpened).
                if (uploadMediaPt == null || !uploadMediaPt.startsWith("{")) {
                    for (int openTry = 0; openTry < 2; openTry++) {
                        dismissFlowWalkthroughIfPresent(cdp);
                        String plusPt = findPlusButtonPoint(cdp);
                        if (plusPt != null && plusPt.startsWith("{")) {
                            Map<String, Object> pt = LocalJson.parseObject(plusPt);
                            dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
                            try {
                                chooserEv = chooserFut.get(950, TimeUnit.MILLISECONDS);
                            } catch (Exception ignored) {
                            }
                            if (chooserEv != null) break;
                            for (int attempt = 0; attempt < 8; attempt++) {
                                uploadMediaPt = findUploadMediaButtonPoint(cdp);
                                if (uploadMediaPt != null && uploadMediaPt.startsWith("{")) break;
                                sleepQuietly(220);
                            }
                            if (uploadMediaPt != null && uploadMediaPt.startsWith("{")) break;
                        }
                        if (openTry == 0) {
                            sleepQuietly(400);
                        }
                    }
                }

                // Step 2: Inside Flow 2.0 Project Asset Picker popover, click '↑ Upload media'
                if (chooserEv == null && uploadMediaPt != null && uploadMediaPt.startsWith("{")) {
                    openedViaUploadMedia = true;
                    Map<String, Object> um = LocalJson.parseObject(uploadMediaPt);
                    dispatchClick(cdp, ((Number) um.get("x")).intValue(), ((Number) um.get("y")).intValue());
                    try {
                        chooserEv = chooserFut.get(4500, TimeUnit.MILLISECONDS);
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                cdp.clearEventWaiter("Page.fileChooserOpened", chooserFut);
            }

            if (chooserEv == null) {
                List<Integer> fallbackIds = queryFileInputNodeIds(cdp);
                if (!fallbackIds.isEmpty()) {
                    attachFilesByNodeIds(cdp, fallbackIds, filePaths);
                    if (!openedViaUploadMedia) {
                        sleepQuietly(1500);
                        return;
                    }
                } else {
                    throw new IOException("Không tìm thấy ô upload ảnh (nút Upload media / <input type=file>) trên giao diện Google Flow.");
                }
            } else {
                int backendNodeId = extractFileChooserBackendNodeId(chooserEv);
                String chooserMode = extractFileChooserMode(chooserEv);
                boolean supportsMulti = "selectMultiple".equalsIgnoreCase(chooserMode) || totalFiles == 1;
                List<String> firstBatch = supportsMulti ? filePaths : List.of(filePaths.get(0));

                boolean setOk = false;
                if (backendNodeId > 0) {
                    Map<String, Object> params = new LinkedHashMap<>();
                    params.put("backendNodeId", backendNodeId);
                    params.put("files", firstBatch);
                    Map<String, Object> resp = cdp.call("DOM.setFileInputFiles", params, 12_000);
                    setOk = (resp != null && !resp.containsKey("error"));
                }
                if (!setOk) {
                    List<Integer> fallbackIds = queryFileInputNodeIds(cdp);
                    if (!fallbackIds.isEmpty()) {
                        attachFilesByNodeIds(cdp, fallbackIds, firstBatch);
                        setOk = true;
                    }
                }
                if (!setOk) {
                    throw new IOException("DOM.setFileInputFiles thất bại khi tải " + firstBatch.size() + " ảnh lên Google Flow.");
                }

                // Case A: Flow 2.0 Home Page ('+' directly attached files to composer without Asset Picker)
                if (!openedViaUploadMedia) {
                    if (!supportsMulti && totalFiles > 1) {
                        // Rare selectSingle on Home: attach remaining files one by one
                        for (int i = 1; i < totalFiles; i++) {
                            sleepQuietly(800);
                            CompletableFuture<Map<String, Object>> nextFut = cdp.expectEvent("Page.fileChooserOpened");
                            try {
                                String plusPt = findPlusButtonPoint(cdp);
                                if (plusPt != null && plusPt.startsWith("{")) {
                                    Map<String, Object> pt = LocalJson.parseObject(plusPt);
                                    dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
                                    Map<String, Object> ev2 = nextFut.get(3500, TimeUnit.MILLISECONDS);
                                    int b2 = extractFileChooserBackendNodeId(ev2);
                                    if (b2 > 0) {
                                        cdp.call("DOM.setFileInputFiles", Map.of(
                                                "backendNodeId", b2,
                                                "files", List.of(filePaths.get(i))
                                        ), 10_000);
                                    }
                                }
                            } finally {
                                cdp.clearEventWaiter("Page.fileChooserOpened", nextFut);
                            }
                        }
                    }
                    long homeDeadline = System.currentTimeMillis() + 12_000L;
                    while (System.currentTimeMillis() < homeDeadline) {
                        sleepQuietly(400);
                        if (readComposerMediaCount(cdp) >= initialComposerCount + totalFiles) break;
                    }
                    int homeActual = readComposerMediaCount(cdp) - initialComposerCount;
                    if (homeActual < totalFiles) {
                        throw new IOException("Google Flow Home chỉ nhận " + Math.max(0, homeActual) + "/" + totalFiles
                                + " ảnh tham chiếu — đã dừng để tránh đốt credit.");
                    }
                    return;
                }

                // Case B: Flow 2.0 Project Asset Picker (batch selectMultiple uploaded all files in parallel!)
                // Now attach strictly in #1 -> #2 -> #3 -> #4 order; if selectSingle, upload remaining individually.
                for (int idx = 0; idx < totalFiles; idx++) {
                    String fp = filePaths.get(idx);
                    String fileName = Path.of(fp).getFileName().toString();
                    int expectedCount = initialComposerCount + idx + 1;
                    if (cb != null) {
                        int pct = Math.min(30, 23 + ((idx + 1) * 7) / Math.max(1, totalFiles));
                        cb.onProgress(pct, "Đang gắn ảnh #" + (idx + 1) + "/" + totalFiles + " (" + fileName + ") vào prompt...");
                    }

                    if (!supportsMulti && idx > 0) {
                        if (!uploadSingleFileIntoAssetPicker(cdp, fp)) {
                            throw new IOException("Không mở được hộp tải lên cho ảnh #" + (idx + 1) + "/" + totalFiles + " (" + fileName + ").");
                        }
                    }

                    boolean attached = attachUploadedAssetByFileName(cdp, fileName, expectedCount, 24_000L);
                    if (!attached) {
                        // 1-shot single-file recovery retry ONLY for the missing file
                        if (cb != null) {
                            cb.onProgress(Math.min(30, 24 + (idx * 6) / Math.max(1, totalFiles)),
                                    "Ảnh #" + (idx + 1) + "/" + totalFiles + " chưa gắn — thử tải lại riêng (1 lần)...");
                        }
                        if (uploadSingleFileIntoAssetPicker(cdp, fp)) {
                            attached = attachUploadedAssetByFileName(cdp, fileName, expectedCount, 24_000L);
                        }
                    }
                    if (!attached) {
                        throw new IOException("Không gắn được ảnh tham chiếu #" + (idx + 1) + "/" + totalFiles
                                + " (" + fileName + ") lên Google Flow — đã dừng để tránh đốt credit.");
                    }
                }
            }

            // Final strict verification: confirm exact chip count attached before prompt submission
            closeAssetPickerIfOpen(cdp);
            int actualAttached = readComposerMediaCount(cdp) - initialComposerCount;
            if (actualAttached < totalFiles) {
                throw new IOException("Google Flow chỉ gắn " + Math.max(0, actualAttached) + "/" + totalFiles
                        + " ảnh tham chiếu — đã dừng trước khi gửi prompt để tránh đốt credit.");
            }
        } finally {
            try {
                cdp.call("Page.setInterceptFileChooserDialog", Map.of("enabled", Boolean.FALSE), 2000);
            } catch (Exception ignored) {
            }
            closeAssetPickerIfOpen(cdp);
        }
    }

    private void attachFilesByNodeIds(
            BrowserLauncherService.CdpSession cdp,
            List<Integer> inputNodeIds,
            List<String> filePaths) throws Exception {
        if (inputNodeIds.size() >= filePaths.size()) {
            for (int i = 0; i < filePaths.size(); i++) {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("nodeId", inputNodeIds.get(i));
                params.put("files", List.of(filePaths.get(i)));
                cdp.call("DOM.setFileInputFiles", params, 8000);
                sleepQuietly(350);
            }
        } else {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("nodeId", inputNodeIds.get(0));
            params.put("files", filePaths);
            cdp.call("DOM.setFileInputFiles", params, 10_000);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Integer> queryFileInputNodeIds(BrowserLauncherService.CdpSession cdp) throws Exception {
        List<Integer> ids = new ArrayList<>();
        Map<String, Object> docResp = cdp.call("DOM.getDocument", Map.of("depth", -1, "pierce", Boolean.TRUE), 6000);
        Map<String, Object> result = docResp.get("result") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        Map<String, Object> root = result != null && result.get("root") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        if (root == null || !(root.get("nodeId") instanceof Number rootId)) return ids;

        Map<String, Object> qParams = new LinkedHashMap<>();
        qParams.put("nodeId", rootId.intValue());
        qParams.put("selector", "input[type='file']");
        Map<String, Object> qResp = cdp.call("DOM.querySelectorAll", qParams, 6000);
        Map<String, Object> qRes = qResp.get("result") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        if (qRes != null && qRes.get("nodeIds") instanceof List<?> rawIds) {
            for (Object o : rawIds) {
                if (o instanceof Number n && n.intValue() > 0) {
                    ids.add(n.intValue());
                }
            }
        }
        return ids;
    }

    static String buildFlow20VideoPrompt(String rawPrompt, String modelLabel, String aspect, int durationSec) {
        String p = rawPrompt != null ? rawPrompt.replaceAll("\\s+", " ").trim() : "";
        if (p.isEmpty()) return "";
        String low = p.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(p);
        boolean hasVideoHint = low.contains("create 1 video") || low.contains("tạo 1 video") || low.contains("generate 1 video");
        if (!hasVideoHint) {
            String safeAspect = (aspect != null && !aspect.isBlank()) ? aspect : "16:9";
            String safeModel = (modelLabel != null && !modelLabel.isBlank()) ? modelLabel : "Omni 1.2 Flash";
            int dur;
            if (safeModel.toLowerCase(Locale.ROOT).contains("omni")) {
                dur = Math.max(3, Math.min(15, durationSec > 0 ? durationSec : 8));
            } else {
                dur = durationSec <= 4 ? 4 : (durationSec <= 6 ? 6 : 8);
            }
            sb.append(" Create 1 video immediately (")
                    .append(safeAspect)
                    .append(", ").append(dur).append("s")
                    .append(", model: ").append(safeModel)
                    .append("). If that exact model is unavailable on this account, automatically use Omni 1.2 Flash or Veo 3.1 - Lite [Lower Priority] and start generating without asking.");
        }
        return sb.toString();
    }

    private void dispatchClick(BrowserLauncherService.CdpSession cdp, int x, int y) throws Exception {
        Map<String, Object> down = new LinkedHashMap<>();
        down.put("type", "mousePressed");
        down.put("x", x);
        down.put("y", y);
        down.put("button", "left");
        down.put("clickCount", 1);
        cdp.call("Input.dispatchMouseEvent", down, 8000);
        sleepQuietly(60);
        Map<String, Object> up = new LinkedHashMap<>();
        up.put("type", "mouseReleased");
        up.put("x", x);
        up.put("y", y);
        up.put("button", "left");
        up.put("clickCount", 1);
        cdp.call("Input.dispatchMouseEvent", up, 8000);
    }

    private boolean fillPromptInFlow(BrowserLauncherService.CdpSession cdp, String prompt, boolean preserveExistingMedia) throws Exception {
        closeAssetPickerIfOpen(cdp);

        // 1. Click Clear prompt button only when no reference media were just attached
        if (!preserveExistingMedia) {
            String clearPt = evalString(cdp, """
                    (() => {
                      const clr = document.querySelector('button[aria-label="Clear prompt"]:not([disabled])');
                      if (!clr) return '';
                      const r = clr.getBoundingClientRect();
                      if (r.width <= 0 || r.height <= 0) return '';
                      return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                    })()
                    """, 4000);
            if (clearPt != null && clearPt.startsWith("{")) {
                Map<String, Object> pt = LocalJson.parseObject(clearPt);
                dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
                sleepQuietly(250);
            }
        }

        // 2. Locate visible contenteditable textbox (Flow 2.0) or visible textarea (ignore hidden 0x0 textareas!)
        String locJson = evalString(cdp, """
                (() => {
                  const candidates = [
                    ...Array.from(document.querySelectorAll('[contenteditable="true"][role="textbox"]')),
                    ...Array.from(document.querySelectorAll('[contenteditable="true"]')),
                    ...Array.from(document.querySelectorAll('textarea:not([disabled])'))
                  ];
                  for (const el of candidates) {
                    const r = el.getBoundingClientRect();
                    if (r.width < 40 || r.height < 10) continue;
                    const cs = getComputedStyle(el);
                    if (cs.visibility === 'hidden' || cs.display === 'none') continue;
                    el.scrollIntoView({ block: 'center' });
                    el.focus();
                    const r2 = el.getBoundingClientRect();
                    return JSON.stringify({
                      tag: el.tagName,
                      x: Math.round(r2.x + Math.min(r2.width / 2, 120)),
                      y: Math.round(r2.y + Math.min(r2.height / 2, 24))
                    });
                  }
                  return '';
                })()
                """, 6000);
        if (locJson == null || !locJson.startsWith("{")) {
            return false;
        }

        // 3. Focus + clear stale text (or collapse caret to end when preserving attached media chips)
        String cleanPrompt = prompt.replaceAll("[\\r\\n]+", " ").trim();
        String prepState = evalString(cdp, """
                ((preserve) => {
                  const el = document.activeElement;
                  if (!el) return 'none';
                  if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                    if (preserve) {
                      el.setSelectionRange(el.value.length, el.value.length);
                      return el.value.trim().length > 0 ? 'append' : 'empty';
                    }
                    el.select();
                    document.execCommand('delete', false);
                    return 'cleared';
                  }
                  if (el.isContentEditable) {
                    const sel = window.getSelection();
                    const range = document.createRange();
                    range.selectNodeContents(el);
                    if (preserve) {
                      range.collapse(false);
                      sel.removeAllRanges();
                      sel.addRange(range);
                      const hasContent = (el.innerText || '').trim().length > 0
                        || !!el.querySelector('img, [contenteditable="false"], [data-node-view-wrapper]');
                      return hasContent ? 'append' : 'empty';
                    }
                    sel.removeAllRanges();
                    sel.addRange(range);
                    document.execCommand('delete', false);
                    return 'cleared';
                  }
                  return 'none';
                })(%s)
                """.formatted(preserveExistingMedia ? "true" : "false"), 5000);
        sleepQuietly(120);

        String toInsert = "append".equals(prepState) ? (" " + cleanPrompt) : cleanPrompt;
        cdp.call("Input.insertText", Map.of("text", toInsert), 8000);
        sleepQuietly(450);

        // Verify text actually landed inside the visible editor; fallback to execCommand if needed
        String lenStr = evalString(cdp, """
                (() => {
                  const el = document.activeElement;
                  if (!el) return '0';
                  const v = (el.value !== undefined ? el.value : el.innerText) || '';
                  return String(v.trim().length);
                })()
                """, 4000);
        int len = 0;
        try { len = Integer.parseInt(lenStr.trim()); } catch (Exception ignored) {}
        if (len < 3) {
            evalString(cdp, """
                    ((txt) => {
                      const el = document.activeElement;
                      if (!el) return 'miss';
                      document.execCommand('insertText', false, txt);
                      return 'ok';
                    })(%s)
                    """.formatted(LocalJson.stringify(prompt)), 5000);
            sleepQuietly(300);
        }
        return true;
    }

    private void dispatchEnterKey(BrowserLauncherService.CdpSession cdp) throws Exception {
        Map<String, Object> kd = new LinkedHashMap<>();
        kd.put("type", "rawKeyDown");
        kd.put("key", "Enter");
        kd.put("code", "Enter");
        kd.put("windowsVirtualKeyCode", 13);
        kd.put("nativeVirtualKeyCode", 13);
        kd.put("text", "\r");
        cdp.call("Input.dispatchKeyEvent", kd, 3000);
        Map<String, Object> ch = new LinkedHashMap<>(kd);
        ch.put("type", "char");
        cdp.call("Input.dispatchKeyEvent", ch, 3000);
        Map<String, Object> ku = new LinkedHashMap<>(kd);
        ku.put("type", "keyUp");
        ku.remove("text");
        cdp.call("Input.dispatchKeyEvent", ku, 3000);
    }

    private Map<String, Object> snapshotSubmissionState(BrowserLauncherService.CdpSession cdp) {
        try {
            String s = evalString(cdp, """
                    (() => {
                      const ce = document.querySelector('[contenteditable="true"][role="textbox"], [contenteditable="true"]');
                      let textLen = 0;
                      if (ce) {
                        textLen = (ce.innerText || '').trim().length;
                      } else {
                        const tas = Array.from(document.querySelectorAll('textarea:not([disabled])')).filter(t => {
                          const r = t.getBoundingClientRect();
                          return r.width > 40 && r.height > 10;
                        });
                        if (tas.length) textLen = (tas[0].value || '').trim().length;
                      }
                      const stopVisible = Array.from(document.querySelectorAll('button')).some(b => {
                        const r = b.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) return false;
                        const a = (b.getAttribute('aria-label') || '').toLowerCase();
                        const t = (b.innerText || '').trim().toLowerCase();
                        return a.includes('stop') || a.includes('cancel generation') || t === 'stop' || t === 'stop_circle';
                      });
                      const permCount = document.querySelectorAll('flow-permission-message, [role="radio"].option-row').length;
                      const turnCount = document.querySelectorAll('flow-chat-turn, flow-message, [class*="message-bubble" i], [class*="user-message" i], .group-header').length;
                      const chipCount = document.querySelectorAll('flow-ingredient-chip').length;
                      return JSON.stringify({
                        url: location.href || '',
                        textLen,
                        stopVisible,
                        permCount,
                        turnCount,
                        chipCount
                      });
                    })()
                    """, 4000);
            if (s != null && s.startsWith("{")) {
                return LocalJson.parseObject(s);
            }
        } catch (Exception ignored) {
        }
        return Map.of();
    }

    private boolean waitForSubmissionAccepted(
            BrowserLauncherService.CdpSession cdp,
            String beforeUrl,
            int beforeTurnCount,
            int beforePermCount,
            long waitMs) {
        long deadline = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < deadline) {
            sleepQuietly(350);
            Map<String, Object> cur = snapshotSubmissionState(cdp);
            if (cur.isEmpty()) continue;
            int textLen = cur.get("textLen") instanceof Number n ? n.intValue() : 999;
            int turnCount = cur.get("turnCount") instanceof Number n ? n.intValue() : 0;
            int permCount = cur.get("permCount") instanceof Number n ? n.intValue() : 0;
            String curUrl = LocalJson.getString(cur, "url", "");
            boolean stopVisible = Boolean.TRUE.equals(cur.get("stopVisible"));
            boolean urlChanged = !beforeUrl.isEmpty() && !curUrl.isEmpty() && !curUrl.equals(beforeUrl);
            if (textLen < 15 || urlChanged || stopVisible || turnCount > beforeTurnCount || permCount > beforePermCount) {
                return true;
            }
        }
        return false;
    }

    private boolean clickGenerateInFlow(BrowserLauncherService.CdpSession cdp) throws Exception {
        Map<String, Object> before = snapshotSubmissionState(cdp);
        String beforeUrl = LocalJson.getString(before, "url", "");
        int beforeTurns = before.get("turnCount") instanceof Number n ? n.intValue() : 0;
        int beforePerms = before.get("permCount") instanceof Number n ? n.intValue() : 0;

        // 1. Focus ProseMirror editor, collapse caret to end, send trusted CDP Enter key
        evalString(cdp, """
                (() => {
                  const ce = document.querySelector('[contenteditable="true"][role="textbox"], [contenteditable="true"]');
                  if (ce) {
                    ce.focus();
                    const sel = window.getSelection();
                    const range = document.createRange();
                    range.selectNodeContents(ce);
                    range.collapse(false);
                    sel.removeAllRanges();
                    sel.addRange(range);
                  }
                  return 'ok';
                })()
                """, 3000);
        sleepQuietly(180);
        dispatchEnterKey(cdp);
        // Long prompts (2800+ chars) with 2-4 attached images may take 2-4s to serialize and clear composer
        if (waitForSubmissionAccepted(cdp, beforeUrl, beforeTurns, beforePerms, 4500L)) {
            return true;
        }

        // 2. Fallback: click Start generation / submit button via trusted CDP mouse click
        String findBtnJs = """
                (() => {
                  const isVisEnabled = (b) => {
                    if (!b || b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
                    const r = b.getBoundingClientRect();
                    if (r.width <= 0 || r.height <= 0) return false;
                    const cs = getComputedStyle(b);
                    return cs.visibility !== 'hidden' && cs.display !== 'none';
                  };
                  const selectors = [
                    'button[aria-label="Start generation"]',
                    'button.generate-icon-button',
                    'button[type="submit"]'
                  ];
                  for (const sel of selectors) {
                    for (const b of Array.from(document.querySelectorAll(sel))) {
                      if (!isVisEnabled(b)) continue;
                      b.scrollIntoView({ block: 'center' });
                      const r = b.getBoundingClientRect();
                      return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2), aria: b.getAttribute('aria-label') || '' });
                    }
                  }
                  for (const b of Array.from(document.querySelectorAll('button'))) {
                    if (!isVisEnabled(b)) continue;
                    const txt = ((b.innerText || '') + ' ' + (b.getAttribute('aria-label') || '')).trim().toLowerCase();
                    if (txt.includes('arrow_forward') || txt.includes('start generation') || txt === 'generate' || txt === 'send') {
                      if (txt.includes('see all')) continue;
                      b.scrollIntoView({ block: 'center' });
                      const r = b.getBoundingClientRect();
                      return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2), aria: txt });
                    }
                  }
                  return '';
                })()
                """;

        long deadline = System.currentTimeMillis() + 3000L;
        String btnJson = "";
        while (System.currentTimeMillis() < deadline) {
            if (waitForSubmissionAccepted(cdp, beforeUrl, beforeTurns, beforePerms, 400L)) {
                return true;
            }
            btnJson = evalString(cdp, findBtnJs, 4000);
            if (btnJson != null && btnJson.startsWith("{")) break;
        }
        if (btnJson != null && btnJson.startsWith("{")) {
            Map<String, Object> pt = LocalJson.parseObject(btnJson);
            dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
            if (waitForSubmissionAccepted(cdp, beforeUrl, beforeTurns, beforePerms, 4500L)) {
                return true;
            }
            // Retry Enter once more if button click did not consume composer
            evalString(cdp, "document.querySelector('[contenteditable=\"true\"][role=\"textbox\"], [contenteditable=\"true\"]')?.focus()", 3000);
            sleepQuietly(120);
            dispatchEnterKey(cdp);
            return waitForSubmissionAccepted(cdp, beforeUrl, beforeTurns, beforePerms, 3000L);
        }
        // Final check: if Start generation was disabled because Enter already submitted mid-flight
        return waitForSubmissionAccepted(cdp, beforeUrl, beforeTurns, beforePerms, 2000L);
    }

    private boolean tryApproveFlowCreditDialog(BrowserLauncherService.CdpSession cdp) {
        try {
            // Scroll the newest active permission option into view first, then read post-scroll coordinates
            String scrolled = evalString(cdp, """
                    (() => {
                      const nodes = Array.from(document.querySelectorAll(
                        'flow-permission-message [role="radio"], [role="radio"].option-row, flow-permission-message button, button, [role="button"]'
                      )).reverse();
                      const matchText = (t, needle) => {
                        if (!t || t.includes('reject')) return false;
                        return t === needle || t === ('check ' + needle) || t === ('done ' + needle)
                          || t.endsWith(' ' + needle) || (t.length <= 48 && t.includes(needle));
                      };
                      const pick = (needle) => nodes.find((b) => {
                        if (b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
                        if (b.getAttribute('aria-checked') === 'true') return false;
                        if (b.classList && (b.classList.contains('read-only') || b.classList.contains('selected'))) return false;
                        const parentMsg = b.closest('flow-permission-message');
                        if (parentMsg && parentMsg.querySelector('[aria-checked="true"], .read-only')) return false;
                        const r = b.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) return false;
                        const cs = getComputedStyle(b);
                        if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity || '1') <= 0) return false;
                        const t = (b.innerText || b.getAttribute('aria-label') || '').replace(/\\s+/g, ' ').trim().toLowerCase();
                        return matchText(t, needle);
                      });
                      const target = pick('always approve in project') || pick('approve');
                      if (!target) return '';
                      target.scrollIntoView({ block: 'center', behavior: 'instant' });
                      return 'scrolled';
                    })()
                    """, 4000);
            if (!"scrolled".equals(scrolled)) {
                return false;
            }
            sleepQuietly(150);
            String ptJson = evalString(cdp, """
                    (() => {
                      const nodes = Array.from(document.querySelectorAll(
                        'flow-permission-message [role="radio"], [role="radio"].option-row, flow-permission-message button, button, [role="button"]'
                      )).reverse();
                      const matchText = (t, needle) => {
                        if (!t || t.includes('reject')) return false;
                        return t === needle || t === ('check ' + needle) || t === ('done ' + needle)
                          || t.endsWith(' ' + needle) || (t.length <= 48 && t.includes(needle));
                      };
                      const pick = (needle) => nodes.find((b) => {
                        if (b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
                        if (b.getAttribute('aria-checked') === 'true') return false;
                        if (b.classList && (b.classList.contains('read-only') || b.classList.contains('selected'))) return false;
                        const parentMsg = b.closest('flow-permission-message');
                        if (parentMsg && parentMsg.querySelector('[aria-checked="true"], .read-only')) return false;
                        const r = b.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) return false;
                        const t = (b.innerText || b.getAttribute('aria-label') || '').replace(/\\s+/g, ' ').trim().toLowerCase();
                        return matchText(t, needle);
                      });
                      const target = pick('always approve in project') || pick('approve');
                      if (!target) return '';
                      const r = target.getBoundingClientRect();
                      return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                    })()
                    """, 4000);
            if (ptJson != null && ptJson.startsWith("{")) {
                Map<String, Object> pt = LocalJson.parseObject(ptJson);
                dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private String detectFlowErrorBanner(BrowserLauncherService.CdpSession cdp) {
        try {
            String js = """
                    (() => {
                      const nodes = Array.from(document.querySelectorAll('[role="alert"], [aria-live="assertive"], .error, [data-error]'));
                      for (const n of nodes) {
                        const t = (n.innerText || '').trim();
                        if (!t) continue;
                        const low = t.toLowerCase();
                        if (low.includes('out of credit') || low.includes('insufficient credit')
                            || low.includes('not enough credit') || low.includes('no credits')
                            || low.includes('failed') || low.includes('unable to generate')
                            || low.includes('policy') || low.includes('violat')) {
                          return t.slice(0, 260);
                        }
                      }
                      return '';
                    })()
                    """;
            String s = evalString(cdp, js, 4000);
            return s != null ? s.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private Set<String> listVideoSources(BrowserLauncherService.CdpSession cdp) throws Exception {
        String js = """
                (() => {
                  const out = [];
                  const seen = new Set();
                  const add = (u) => {
                    if (u && !seen.has(u)) {
                      seen.add(u);
                      out.push(u);
                    }
                  };
                  // 1. Mounted <video> elements
                  for (const v of Array.from(document.querySelectorAll('video'))) {
                    const src = v.currentSrc || v.src || (v.querySelector('source') && v.querySelector('source').src) || '';
                    if (src && (v.readyState >= 2 || v.videoWidth > 0)) {
                      add(src);
                    }
                  }
                  // 2. Flow 2.0 lazy video cards rendered as /asb/<token> poster <img> with play_circle overlay
                  for (const img of Array.from(document.querySelectorAll('img'))) {
                    const src = img.currentSrc || img.src || '';
                    if (!src.includes('/asb/')) continue;
                    const r = img.getBoundingClientRect();
                    if (r.width < 160 || r.height < 100) continue;
                    const box = img.parentElement && img.parentElement.parentElement ? img.parentElement.parentElement : img.parentElement;
                    const boxTxt = ((box && box.innerText) || '').toLowerCase();
                    if (boxTxt.includes('play_circle') || boxTxt.includes('play_arrow')) {
                      const eq = src.indexOf('=');
                      const base = eq > 0 ? src.substring(0, eq) : src;
                      add(base + '=mm,22,15');
                    }
                  }
                  return JSON.stringify(out);
                })()
                """;
        String json = evalString(cdp, js, 5000);
        Set<String> set = new LinkedHashSet<>();
        if (json != null && !json.isBlank()) {
            Object parsed = LocalJson.parse(json);
            if (parsed instanceof List<?> list) {
                for (Object o : list) {
                    if (o != null && !String.valueOf(o).isBlank()) {
                        set.add(String.valueOf(o));
                    }
                }
            }
        }
        return set;
    }

    private byte[] downloadFlowVideo(BrowserLauncherService.CdpSession cdp, String videoSrc) throws Exception {
        if (videoSrc == null || videoSrc.isBlank()) return null;
        if (videoSrc.startsWith("http://") || videoSrc.startsWith("https://")) {
            byte[] direct = downloadViaCdpCookiesPerHop(cdp, videoSrc);
            if (direct != null && direct.length > 1024) {
                return direct;
            }
        }
        return downloadVideoInsideBrowser(cdp, videoSrc);
    }

    @SuppressWarnings("unchecked")
    private byte[] downloadViaCdpCookiesPerHop(BrowserLauncherService.CdpSession cdp, String initialUrl) throws Exception {
        HttpClient noRedirectClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        String curUrl = initialUrl;
        for (int hop = 1; hop <= 8; hop++) {
            Map<String, Object> cResp = cdp.call("Network.getCookies", Map.of("urls", List.of(curUrl)), 8000);
            Map<String, Object> cRes = cResp.get("result") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            List<?> rawCookies = cRes.get("cookies") instanceof List<?> l ? l : List.of();
            StringBuilder cookieHdr = new StringBuilder();
            for (Object o : rawCookies) {
                if (!(o instanceof Map<?, ?> cm)) continue;
                String name = LocalJson.getString((Map<String, Object>) cm, "name", "");
                String val = LocalJson.getString((Map<String, Object>) cm, "value", "");
                if (!name.isEmpty()) {
                    if (cookieHdr.length() > 0) cookieHdr.append("; ");
                    cookieHdr.append(name).append("=").append(val);
                }
            }
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(curUrl))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36")
                    .timeout(Duration.ofSeconds(90))
                    .GET();
            if (cookieHdr.length() > 0) rb.header("Cookie", cookieHdr.toString());
            if (hop == 1) rb.header("Referer", "https://flow.google.com/");

            HttpResponse<byte[]> resp = noRedirectClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
            int code = resp.statusCode();
            String loc = resp.headers().firstValue("location").orElse("");
            if ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308) && !loc.isEmpty()) {
                curUrl = URI.create(curUrl).resolve(loc).toString();
                continue;
            }
            if (code >= 200 && code < 300) {
                String ct = resp.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
                byte[] bytes = resp.body();
                if (bytes != null && bytes.length > 1024 && !ct.contains("text/html")) {
                    return bytes;
                }
            }
            break;
        }
        return null;
    }

    private byte[] downloadVideoInsideBrowser(BrowserLauncherService.CdpSession cdp, String videoSrc) throws Exception {
        String js = """
                (async (url) => {
                  const resp = await fetch(url, { credentials: 'include' });
                  if (!resp.ok) throw new Error('HTTP ' + resp.status);
                  const buf = await resp.arrayBuffer();
                  const bytes = new Uint8Array(buf);
                  const chunk = 0x8000;
                  let bin = '';
                  for (let i = 0; i < bytes.length; i += chunk) {
                    bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
                  }
                  return btoa(bin);
                })(%s)
                """.formatted(LocalJson.stringify(videoSrc));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("expression", js);
        params.put("awaitPromise", Boolean.TRUE);
        params.put("returnByValue", Boolean.TRUE);
        Map<String, Object> resp = cdp.call("Runtime.evaluate", params, 90_000L);
        String b64 = extractEvalString(resp);
        if (b64 == null || b64.isBlank()) return null;
        return Base64.getDecoder().decode(b64);
    }

    static String extractFlowChatId(String pathname) {
        if (pathname == null || pathname.isBlank()) return "";
        String p = pathname.trim();
        int hash = p.indexOf('#');
        if (hash >= 0) p = p.substring(0, hash);
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        String low = p.toLowerCase(Locale.ROOT);
        for (String marker : List.of("/chat/", "/sessions/", "/session/")) {
            int idx = low.indexOf(marker);
            if (idx >= 0) {
                String tail = p.substring(idx + marker.length());
                String lowTail = tail.toLowerCase(Locale.ROOT);
                if (!tail.isEmpty() && !"new".equals(lowTail) && !tail.contains("/")) {
                    return tail;
                }
                return "";
            }
        }
        return "";
    }

    static boolean isDeletableFlowChatPath(String pathname) {
        return !extractFlowChatId(pathname).isEmpty();
    }

    static String buildCleanNewChatUrl(String currentHref) {
        if (currentHref == null || currentHref.isBlank()) {
            return FLOW_URL;
        }
        try {
            URI u = URI.create(currentHref.trim());
            String scheme = u.getScheme() != null ? u.getScheme() : "https";
            String host = u.getHost();
            if (host == null || host.isBlank()) return FLOW_URL;
            String origin = scheme + "://" + host + (u.getPort() > 0 ? ":" + u.getPort() : "");
            String path = u.getPath() != null ? u.getPath() : "";
            String lowPath = path.toLowerCase(Locale.ROOT);
            int chatIdx = lowPath.indexOf("/chat/");
            if (chatIdx > 0 && (lowPath.contains("/project/") || lowPath.contains("/projects/"))) {
                return origin + path.substring(0, chatIdx) + "/chat/new";
            }
        } catch (Exception ignored) {
        }
        return FLOW_URL;
    }

    static String extractSwitchChatTitle(String ariaLabel) {
        if (ariaLabel == null || ariaLabel.isBlank()) return "";
        String s = ariaLabel.trim();
        int colon = s.indexOf(':');
        if (colon < 0) return "";
        String title = s.substring(colon + 1).trim();
        String low = title.toLowerCase(Locale.ROOT);
        if (title.isEmpty() || "new chat".equals(low) || "cuộc trò chuyện mới".equals(low)
                || "đoạn chat mới".equals(low) || "chat mới".equals(low)) {
            return "";
        }
        return title;
    }

    private Set<String> listSidebarChatHrefs(BrowserLauncherService.CdpSession cdp) {
        Set<String> out = new LinkedHashSet<>();
        try {
            String json = evalString(cdp, """
                    (() => {
                      const hrefs = [];
                      for (const a of Array.from(document.querySelectorAll('.session-item a[href]'))) {
                        const h = (a.getAttribute('href') || '').trim();
                        if (h) hrefs.push(h);
                      }
                      return JSON.stringify(hrefs);
                    })()
                    """, 3000);
            if (json != null && json.startsWith("[")) {
                Object parsed = LocalJson.parse(json);
                if (parsed instanceof List<?> l) {
                    for (Object o : l) {
                        if (o != null && isDeletableFlowChatPath(String.valueOf(o))) {
                            out.add(String.valueOf(o));
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private ChatDeleteResult deleteCurrentFlowChatWithRetry(
            BrowserLauncherService.CdpSession cdp,
            Set<String> existingChatHrefs,
            int maxAttempts,
            boolean allowNavigateClean) {
        int attemptsLimit = Math.max(1, maxAttempts);
        String lastReason = "unknown";
        String lastChatPath = "";
        String lastHref = "";

        for (int attempt = 1; attempt <= attemptsLimit; attempt++) {
            try {
                sleepQuietly(attempt == 1 ? 450 : (attempt == 2 ? 700 : 1000));
                dismissFlowWalkthroughIfPresent(cdp);
                lastHref = evalString(cdp, "location.href || ''", 4000);
                String curPathname = evalString(cdp, "location.pathname || ''", 4000);
                String chatPath = "";
                boolean wasOnTargetPath = false;

                if (isDeletableFlowChatPath(curPathname)) {
                    chatPath = curPathname;
                    wasOnTargetPath = true;
                } else {
                    // Project page (/project/<id>): ensure sidebar + Chats accordion expanded before locating chat
                    ensureChatSessionVisibleInSidebar(cdp, "", "", 0);
                    // Priority 2: newly created chat href not present before prompt submission
                    Set<String> nowHrefs = listSidebarChatHrefs(cdp);
                    for (String h : nowHrefs) {
                        if (existingChatHrefs == null || !existingChatHrefs.contains(h)) {
                            chatPath = h;
                            break;
                        }
                    }
                    // Priority 3: active chat from sidebar / 'Switch chat, current: <Title>' pill
                    if (chatPath.isEmpty()) {
                        String activeHref = findActiveSidebarChatPath(cdp);
                        if (isDeletableFlowChatPath(activeHref)) {
                            chatPath = activeHref;
                        }
                    }
                    if (chatPath.isEmpty()) {
                        return new ChatDeleteResult(true, "already_clean", curPathname != null ? curPathname : "", attempt, false);
                    }
                }
                lastChatPath = chatPath;

                ChatDeleteResult single = tryDeleteFlowChatOnce(cdp, chatPath, wasOnTargetPath, attempt);
                if (single.deleted()) {
                    return single;
                }
                lastReason = single.reason();
            } catch (Exception ex) {
                lastReason = ex.getMessage() != null && !ex.getMessage().isBlank()
                        ? ex.getMessage()
                        : ex.getClass().getSimpleName();
            }
            try {
                dispatchEscapeKey(cdp);
            } catch (Exception ignored) {
            }
        }

        boolean navigated = false;
        if (allowNavigateClean) {
            navigated = navigateFlowToCleanChat(cdp, lastHref);
        }
        String finalNote = navigated
                ? (lastReason + " (đã chuyển về chat mới)")
                : lastReason;
        return new ChatDeleteResult(false, finalNote, lastChatPath, attemptsLimit, navigated);
    }

    private String findActiveSidebarChatPath(BrowserLauncherService.CdpSession cdp) {
        try {
            String direct = evalString(cdp, """
                    (() => {
                      const active = document.querySelector(
                        '.session-item a[aria-current="page"], .session-item.active a[href], flow-agent-session-nav-list a[aria-current="page"]'
                      );
                      if (active) return active.getAttribute('href') || '';
                      const sw = document.querySelector(
                        'button[aria-label^="Switch chat"], button[aria-label*="Switch chat" i], button[aria-label*="Chuyển" i]'
                      );
                      return sw ? ('__TITLE__' + (sw.getAttribute('aria-label') || '')) : '';
                    })()
                    """, 3000);
            if (direct == null || direct.isBlank()) return "";
            if (!direct.startsWith("__TITLE__")) {
                return direct;
            }
            String title = extractSwitchChatTitle(direct.substring("__TITLE__".length()));
            if (title.isEmpty()) return "";
            return evalString(cdp, """
                    ((wantTitle) => {
                      const norm = (s) => (s || '').trim().toLowerCase().replace(/\\s+/g, ' ');
                      const want = norm(wantTitle);
                      if (!want) return '';
                      const items = Array.from(document.querySelectorAll('.session-item'));
                      for (const it of items) {
                        const a = it.querySelector('a[href]');
                        if (!a) continue;
                        const txt = norm(it.innerText || a.innerText || '');
                        if (txt.includes(want)) {
                          return a.getAttribute('href') || '';
                        }
                      }
                      return '';
                    })(%s)
                    """.formatted(LocalJson.stringify(title)), 3000);
        } catch (Exception ignored) {
            return "";
        }
    }

    private boolean navigateFlowToCleanChat(BrowserLauncherService.CdpSession cdp, String currentHref) {
        try {
            // 1. Prefer clicking a visible "New chat" button if available in Flow 2.0 sidebar
            String newBtn = evalString(cdp, """
                    (() => {
                      const isVis = (el) => {
                        if (!el) return false;
                        const r = el.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) return false;
                        const cs = getComputedStyle(el);
                        return cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                      };
                      const candidates = Array.from(document.querySelectorAll('a[href*="/chat/new"], button, a'));
                      for (const el of candidates) {
                        if (!isVis(el)) continue;
                        const href = (el.getAttribute('href') || '').toLowerCase();
                        const lbl = (el.getAttribute('aria-label') || el.innerText || '').trim().toLowerCase();
                        if (href.endsWith('/chat/new')
                            || lbl === 'new chat'
                            || lbl === 'cuộc trò chuyện mới'
                            || lbl === 'đoạn chat mới'
                            || lbl === 'chat mới') {
                          const r = el.getBoundingClientRect();
                          return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                        }
                      }
                      return '';
                    })()
                    """, 3500);
            if (newBtn != null && newBtn.startsWith("{")) {
                Map<String, Object> pt = LocalJson.parseObject(newBtn);
                dispatchClick(cdp, ((Number) pt.get("x")).intValue(), ((Number) pt.get("y")).intValue());
                sleepQuietly(700);
                String afterPath = evalString(cdp, "location.pathname || ''", 3000);
                if (!isDeletableFlowChatPath(afterPath)) {
                    return true;
                }
            }
            // 2. Fallback: direct CDP Page.navigate to clean /chat/new (or Flow home)
            String cleanUrl = buildCleanNewChatUrl(currentHref);
            cdp.call("Page.navigate", Map.of("url", cleanUrl), 6000);
            sleepQuietly(1000);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private ChatDeleteResult tryDeleteFlowChatOnce(
            BrowserLauncherService.CdpSession cdp,
            String chatPath,
            boolean wasOnTargetPath,
            int attemptNum) throws Exception {
        String chatId = extractFlowChatId(chatPath);

        // 1. Ensure sidebar and 'Chats' list are expanded so the matching .session-item is visible
        ensureChatSessionVisibleInSidebar(cdp, chatPath, chatId, 0);

        // 2. Locate matching .session-item and its 'More options' (more_vert) button
        String moreBtnJson = findSessionMoreOptionsPoint(cdp, chatPath, chatId);
        if (moreBtnJson == null || !moreBtnJson.startsWith("{")) {
            return new ChatDeleteResult(false, "session_item_not_found", chatPath, attemptNum, false);
        }
        Map<String, Object> morePt = LocalJson.parseObject(moreBtnJson);
        if (Boolean.TRUE.equals(morePt.get("needsHover"))) {
            int hx = ((Number) morePt.get("rowX")).intValue();
            int hy = ((Number) morePt.get("rowY")).intValue();
            Map<String, Object> move = new LinkedHashMap<>();
            move.put("type", "mouseMoved");
            move.put("x", hx);
            move.put("y", hy);
            cdp.call("Input.dispatchMouseEvent", move, 4000);
            sleepQuietly(280);
            moreBtnJson = findSessionMoreOptionsPoint(cdp, chatPath, chatId);
            if (moreBtnJson == null || !moreBtnJson.startsWith("{")) {
                return new ChatDeleteResult(false, "more_options_lost_after_hover", chatPath, attemptNum, false);
            }
            morePt = LocalJson.parseObject(moreBtnJson);
        }
        int mx = ((Number) morePt.get("x")).intValue();
        int my = ((Number) morePt.get("y")).intValue();
        if (mx <= 0 || my <= 0) {
            return new ChatDeleteResult(false, "more_options_invalid_point", chatPath, attemptNum, false);
        }
        dispatchClick(cdp, mx, my);

        // 3. Click 'Delete' / 'Xóa' menuitem inside .cdk-overlay-pane (or role="menu")
        String delMenuJson = "";
        for (int poll = 0; poll < 8; poll++) {
            sleepQuietly(250);
            delMenuJson = evalString(cdp, """
                    (() => {
                      const isVis = (el) => {
                        if (!el) return false;
                        const r = el.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) return false;
                        const cs = getComputedStyle(el);
                        return cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                      };
                      const items = [
                        ...Array.from(document.querySelectorAll('.cdk-overlay-pane [role="menuitem"], [role="menu"] [role="menuitem"]')),
                        ...Array.from(document.querySelectorAll('.cdk-overlay-pane button, [role="menu"] button'))
                      ];
                      for (const el of items) {
                        if (!isVis(el)) continue;
                        const t = (el.innerText || el.getAttribute('aria-label') || '').trim().toLowerCase();
                        if (t.includes('cancel') || t.includes('hủy') || t.includes('huỷ')) continue;
                        if (t.includes('delete') || t.includes('xóa') || t.includes('xoá') || t.includes('remove')) {
                          const r = el.getBoundingClientRect();
                          return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                        }
                      }
                      return '';
                    })()
                    """, 4000);
            if (delMenuJson != null && delMenuJson.startsWith("{")) break;
        }
        if (delMenuJson == null || !delMenuJson.startsWith("{")) {
            dispatchEscapeKey(cdp);
            return new ChatDeleteResult(false, "delete_menu_not_found", chatPath, attemptNum, false);
        }
        Map<String, Object> dm = LocalJson.parseObject(delMenuJson);
        dispatchClick(cdp, ((Number) dm.get("x")).intValue(), ((Number) dm.get("y")).intValue());

        // 4. Confirm 'Delete chat' dialog (EN + VI)
        String confirmJson = "";
        for (int poll = 0; poll < 10; poll++) {
            sleepQuietly(300);
            confirmJson = evalString(cdp, """
                    (() => {
                      const isVis = (el) => {
                        if (!el) return false;
                        const r = el.getBoundingClientRect();
                        if (r.width <= 0 || r.height <= 0) return false;
                        const cs = getComputedStyle(el);
                        return cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                      };
                      const dlgs = Array.from(document.querySelectorAll('mat-dialog-container, [role="dialog"], [role="alertdialog"]')).filter(isVis);
                      for (const dlg of dlgs) {
                        for (const b of Array.from(dlg.querySelectorAll('button'))) {
                          if (!isVis(b) || b.disabled) continue;
                          const t = (b.innerText || b.getAttribute('aria-label') || '').trim().toLowerCase();
                          if (t.includes('cancel') || t.includes('hủy') || t.includes('huỷ') || t.includes('close') || t.includes('đóng')) continue;
                          if (t === 'delete' || t === 'xóa' || t === 'xoá' || t === 'confirm' || t === 'xác nhận'
                              || t === 'delete chat' || t === 'xóa đoạn chat' || t === 'xoá đoạn chat'
                              || t === 'xóa cuộc trò chuyện' || t === 'xoá cuộc trò chuyện') {
                            const r = b.getBoundingClientRect();
                            return JSON.stringify({ x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                          }
                        }
                      }
                      return '';
                    })()
                    """, 4000);
            if (confirmJson != null && confirmJson.startsWith("{")) break;
        }
        if (confirmJson != null && confirmJson.startsWith("{")) {
            Map<String, Object> cm = LocalJson.parseObject(confirmJson);
            dispatchClick(cdp, ((Number) cm.get("x")).intValue(), ((Number) cm.get("y")).intValue());
        }

        // 5. Wait until the deleted chat session disappears (or URL navigates away when we were on that chat URL)
        for (int poll = 0; poll < 12; poll++) {
            sleepQuietly(350);
            String status = evalString(cdp, """
                    ((targetPath, targetId, startedOnTarget) => {
                      const dlgOpen = Array.from(document.querySelectorAll('mat-dialog-container, [role="dialog"], [role="alertdialog"]'))
                        .some(el => el.getBoundingClientRect().width > 0);
                      if (dlgOpen) return 'dialog_open';
                      const curPath = location.pathname || '';
                      if (startedOnTarget && curPath !== targetPath && (!targetId || !curPath.includes(targetId))) return 'deleted';
                      const stillThere = Array.from(document.querySelectorAll('.session-item a[href]'))
                        .some(a => {
                          const h = a.getAttribute('href') || '';
                          return h === targetPath || (targetId && h.includes(targetId));
                        });
                      return stillThere ? 'waiting' : 'deleted';
                    })(%s, %s, %s)
                    """.formatted(
                            LocalJson.stringify(chatPath),
                            LocalJson.stringify(chatId),
                            wasOnTargetPath ? "true" : "false"), 4000);
            if ("deleted".equals(status)) {
                return new ChatDeleteResult(true, "deleted", chatPath, attemptNum, false);
            }
        }
        return new ChatDeleteResult(false, "confirm_timeout", chatPath, attemptNum, false);
    }

    private void ensureChatSessionVisibleInSidebar(
            BrowserLauncherService.CdpSession cdp, String chatPath, String chatId, int depth) throws Exception {
        if (depth > 2) return;
        String state = evalString(cdp, """
                ((targetPath, targetId) => {
                  const isVis = (el) => {
                    if (!el) return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0 && getComputedStyle(el).display !== 'none';
                  };
                  const hasSession = targetPath
                    ? Array.from(document.querySelectorAll('.session-item a[href]'))
                        .some(a => {
                          if (!isVis(a)) return false;
                          const h = a.getAttribute('href') || '';
                          return h === targetPath || targetPath.endsWith(h) || (targetId && h.includes(targetId));
                        })
                    : Array.from(document.querySelectorAll('.session-item a[href]')).some(isVis);
                  if (hasSession) return 'visible';

                  // Check if sidebar itself is collapsed (EN + VI)
                  const nav = document.querySelector('flow-agent-session-nav-list');
                  if (!isVis(nav)) {
                    const exp = document.querySelector(
                      'button[aria-label="Expand"], button[aria-label*="expand" i], button[aria-label*="open navigation" i], button[aria-label*="mở rộng" i], button[aria-label*="điều hướng" i]'
                    ) || Array.from(document.querySelectorAll('button')).find(b => {
                         if (!isVis(b)) return false;
                         const t = (b.innerText || '').trim().toLowerCase();
                         return t === 'left_panel_open' || t === 'menu' || t === 'dock_to_right';
                       });
                    if (exp && isVis(exp)) {
                      const r = exp.getBoundingClientRect();
                      return JSON.stringify({ action: 'expand_sidebar', x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                    }
                  }

                  // Check if 'Toggle chats' accordion is collapsed (EN + VI)
                  const toggle = document.querySelector(
                    'button[aria-label="Toggle chats"], button[aria-label*="chats" i], button[aria-label*="đoạn chat" i], button[aria-label*="trò chuyện" i]'
                  );
                  if (isVis(toggle)) {
                    const txt = (toggle.innerText || '').toLowerCase();
                    const expandedAttr = toggle.getAttribute('aria-expanded');
                    if (txt.includes('down') || txt.includes('chevron_right') || expandedAttr === 'false') {
                      const r = toggle.getBoundingClientRect();
                      return JSON.stringify({ action: 'expand_chats', x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
                    }
                  }
                  return 'none';
                })(%s, %s)
                """.formatted(LocalJson.stringify(chatPath), LocalJson.stringify(chatId)), 4000);
        if (state != null && state.startsWith("{")) {
            Map<String, Object> m = LocalJson.parseObject(state);
            dispatchClick(cdp, ((Number) m.get("x")).intValue(), ((Number) m.get("y")).intValue());
            sleepQuietly(550);
            if ("expand_sidebar".equals(m.get("action"))) {
                ensureChatSessionVisibleInSidebar(cdp, chatPath, chatId, depth + 1);
            }
        }
    }

    private String findSessionMoreOptionsPoint(
            BrowserLauncherService.CdpSession cdp, String chatPath, String chatId) throws Exception {
        return evalString(cdp, """
                ((targetPath, targetId) => {
                  const items = Array.from(document.querySelectorAll('.session-item'));
                  const match = items.find(it => {
                    const a = it.querySelector('a[href]');
                    if (!a) return false;
                    const h = a.getAttribute('href') || '';
                    return h === targetPath
                      || (h.length > 6 && targetPath.endsWith(h))
                      || (targetId && h.includes(targetId));
                  });
                  if (!match) return '';
                  match.scrollIntoView({ block: 'center' });
                  const rr = match.getBoundingClientRect();
                  if (rr.width <= 0 || rr.height <= 0) return '';
                  const btn = match.querySelector(
                    'button[aria-label="More options"], button[aria-label*="more" i], button[aria-label*="tùy chọn" i], button[aria-label*="thêm" i]'
                  ) || Array.from(match.querySelectorAll('button')).find(b => {
                    const t = (b.innerText || '').trim().toLowerCase();
                    return t.includes('more_vert') || t.includes('more_horiz');
                  }) || match.querySelector('button');
                  if (!btn) return '';
                  const br = btn.getBoundingClientRect();
                  const cs = getComputedStyle(btn);
                  const vis = br.width > 0 && br.height > 0 && cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0;
                  return JSON.stringify({
                    needsHover: !vis,
                    rowX: Math.round(rr.x + rr.width / 2),
                    rowY: Math.round(rr.y + rr.height / 2),
                    x: Math.round(br.x + br.width / 2),
                    y: Math.round(br.y + br.height / 2)
                  });
                })(%s, %s)
                """.formatted(LocalJson.stringify(chatPath), LocalJson.stringify(chatId)), 4000);
    }

    private String evalString(BrowserLauncherService.CdpSession cdp, String expression, long timeoutMs) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("expression", expression);
        params.put("returnByValue", Boolean.TRUE);
        Map<String, Object> resp = cdp.call("Runtime.evaluate", params, timeoutMs);
        return extractEvalString(resp);
    }

    @SuppressWarnings("unchecked")
    private static String extractEvalString(Map<String, Object> resp) {
        if (resp == null) return "";
        Map<String, Object> res = resp.get("result") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        if (res == null) return "";
        Map<String, Object> inner = res.get("result") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        if (inner == null) return "";
        Object val = inner.get("value");
        return val != null ? String.valueOf(val) : "";
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
