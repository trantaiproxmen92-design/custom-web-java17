package com.museportal;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Bo xu ly hinh anh thuan Java 17 cho tab Truyện Tranh AI (port tu comic-skill):
 * - Do le trang & cat tung o khung thoai (panels)
 * - Ve Cards dau/cuoi phan bang font BeVietnamPro
 * - Xuat anh Carousel ZIP theo tung phan, sach truyen CBZ va PDF nhieu trang
 */
public final class ComicRenderer {
    public static final int CARD_W = 1152;
    public static final int CARD_H = 2048;
    private static final Color CARD_RED = new Color(179, 18, 27);
    private static final Color CARD_YELLOW = new Color(245, 197, 24);
    private static final Color CARD_WHITE = Color.WHITE;
    private static final Color CARD_DARK_BG = new Color(14, 12, 18);

    private static volatile String cachedFfmpeg = null;

    private ComicRenderer() {
    }

    public static String detectImageMime(byte[] bytes, String fallback) {
        if (bytes != null && bytes.length >= 12) {
            if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
                return "image/webp";
            }
            if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
                return "image/png";
            }
            if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
                return "image/jpeg";
            }
            if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') {
                return "image/gif";
            }
        }
        return (fallback == null || fallback.isBlank()) ? "image/png" : fallback;
    }

    public static byte[] normalizeToPngBytes(byte[] raw) {
        if (raw == null || raw.length == 0) return raw;
        String mime = detectImageMime(raw, "");
        if ("image/png".equals(mime)) return raw;
        try {
            BufferedImage direct = ImageIO.read(new ByteArrayInputStream(raw));
            if (direct != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(direct, "png", baos);
                return baos.toByteArray();
            }
        } catch (IOException ignored) {
        }
        String ff = resolveFfmpegExecutable();
        if (ff == null) return raw;
        Path tmpIn = null;
        Path tmpOut = null;
        try {
            tmpIn = Files.createTempFile("comic_in_", ".img");
            tmpOut = Files.createTempFile("comic_out_", ".png");
            Files.write(tmpIn, raw);
            if (transcodeViaFfmpeg(ff, tmpIn, tmpOut)) {
                byte[] converted = Files.readAllBytes(tmpOut);
                if (converted.length > 0) return converted;
            }
        } catch (Exception ignored) {
        } finally {
            deleteQuietly(tmpIn);
            deleteQuietly(tmpOut);
        }
        return raw;
    }

    /**
     * Compact oversized raster images into bounded JPEGs for AI reference data URLs.
     * Small files (<= targetMaxBytes) and unreadable payloads pass through untouched.
     */
    public static String encodeCompactRefDataUrl(Path file, int maxEdge, long targetMaxBytes) throws IOException {
        byte[] raw = Files.readAllBytes(file);
        String name = file.getFileName().toString().toLowerCase();
        String fallback = name.endsWith(".jpg") || name.endsWith(".jpeg") ? "image/jpeg"
                : name.endsWith(".webp") ? "image/webp" : "image/png";
        String origMime = detectImageMime(raw, fallback);
        if (raw.length <= targetMaxBytes && !"image/webp".equals(origMime)) {
            return "data:" + origMime + ";base64," + Base64.getEncoder().encodeToString(raw);
        }
        try {
            BufferedImage src = readImage(file);
            if (src != null) {
                int w = Math.max(1, src.getWidth());
                int h = Math.max(1, src.getHeight());
                int safeEdge = Math.max(256, maxEdge);
                byte[] bestBytes = null;
                int[][] passes = {
                        {safeEdge, 85},
                        {Math.min(safeEdge, 1024), 76},
                        {Math.min(safeEdge, 896), 70},
                        {Math.min(safeEdge, 768), 60}
                };
                for (int[] pass : passes) {
                    int edgeCap = pass[0];
                    float quality = pass[1] / 100.0f;
                    double scale = Math.min(1.0, (double) edgeCap / Math.max(w, h));
                    int nw = Math.max(1, (int) Math.round(w * scale));
                    int nh = Math.max(1, (int) Math.round(h * scale));
                    BufferedImage rgb = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
                    Graphics2D g = rgb.createGraphics();
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, nw, nh);
                    g.drawImage(src, 0, 0, nw, nh, null);
                    g.dispose();

                    byte[] encoded = writeJpegBytes(rgb, quality);
                    if (encoded.length > 0 && (bestBytes == null || encoded.length < bestBytes.length)) {
                        bestBytes = encoded;
                    }
                    if (bestBytes != null && bestBytes.length <= targetMaxBytes) {
                        break;
                    }
                }
                if (bestBytes != null && bestBytes.length > 0 && bestBytes.length < raw.length) {
                    return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bestBytes);
                }
            }
        } catch (Exception ignored) {
        }
        return "data:" + origMime + ";base64," + Base64.getEncoder().encodeToString(raw);
    }

    private static byte[] writeJpegBytes(BufferedImage rgb, float quality) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (!writers.hasNext()) {
            ImageIO.write(rgb, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter iw = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            ImageWriteParam param = iw.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(Math.max(0.1f, Math.min(1.0f, quality)));
            }
            iw.setOutput(ios);
            iw.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            iw.dispose();
        }
        return baos.toByteArray();
    }

    public static BufferedImage readImage(Path imgPath) throws IOException {
        if (imgPath == null || !Files.isRegularFile(imgPath)) {
            throw new IOException("Không tìm thấy tệp ảnh: " + (imgPath != null ? imgPath.getFileName() : "null"));
        }
        BufferedImage direct = ImageIO.read(imgPath.toFile());
        if (direct != null) return direct;

        String ff = resolveFfmpegExecutable();
        if (ff == null) {
            throw new IOException("Không đọc được ảnh trang (định dạng WebP/AVIF cần ffmpeg): " + imgPath.getFileName());
        }
        Path tmpOut = Files.createTempFile("comic_dec_", ".png");
        try {
            if (!transcodeViaFfmpeg(ff, imgPath, tmpOut)) {
                throw new IOException("Không giải mã được ảnh trang: " + imgPath.getFileName());
            }
            BufferedImage decoded = ImageIO.read(tmpOut.toFile());
            if (decoded == null) {
                throw new IOException("Không đọc được ảnh trang sau giải mã: " + imgPath.getFileName());
            }
            if (imgPath.getFileName().toString().toLowerCase().endsWith(".png")) {
                try {
                    Files.move(tmpOut, imgPath, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                }
            }
            return decoded;
        } finally {
            deleteQuietly(tmpOut);
        }
    }

    private static void ensureStandardImageOnDisk(Path path) {
        if (path == null || !Files.isRegularFile(path)) return;
        try {
            byte[] head = new byte[12];
            try (InputStream is = Files.newInputStream(path)) {
                if (is.read(head) < 12) return;
            }
            if ("image/webp".equals(detectImageMime(head, "")) && path.getFileName().toString().toLowerCase().endsWith(".png")) {
                readImage(path);
            }
        } catch (IOException ignored) {
        }
    }

    private static boolean transcodeViaFfmpeg(String ff, Path src, Path dstPng) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    ff, "-y", "-v", "error",
                    "-i", src.toAbsolutePath().toString(),
                    "-frames:v", "1", "-update", "1", "-f", "image2",
                    dstPng.toAbsolutePath().toString()
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0 && Files.isRegularFile(dstPng) && Files.size(dstPng) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static String resolveFfmpegExecutable() {
        if (cachedFfmpeg != null) return cachedFfmpeg;
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").start();
            p.getInputStream().readAllBytes();
            if (p.waitFor() == 0) {
                cachedFfmpeg = "ffmpeg";
                return cachedFfmpeg;
            }
        } catch (Exception ignored) {
        }
        String repoEnv = System.getenv("MUSE2API_REPO");
        Path[] candidates = new Path[]{
                Paths.get("muse2api", "packages", "backend", ".venv", "Lib", "site-packages", "imageio_ffmpeg", "binaries").toAbsolutePath(),
                repoEnv != null && !repoEnv.isBlank()
                        ? Paths.get(repoEnv, "packages", "backend", ".venv", "Lib", "site-packages", "imageio_ffmpeg", "binaries").toAbsolutePath()
                        : null
        };
        for (Path venvBins : candidates) {
            if (venvBins != null && Files.isDirectory(venvBins)) {
                try (var s = Files.list(venvBins)) {
                    var found = s.filter(Files::isRegularFile)
                            .filter(f -> f.getFileName().toString().toLowerCase().contains("ffmpeg"))
                            .findFirst();
                    if (found.isPresent()) {
                        cachedFfmpeg = found.get().toString();
                        return cachedFfmpeg;
                    }
                } catch (IOException ignored) {
                }
            }
        }
        Path cFfmpeg = Paths.get("C:\\ffmpeg\\bin\\ffmpeg.exe");
        if (Files.isRegularFile(cFfmpeg)) {
            cachedFfmpeg = cFfmpeg.toString();
            return cachedFfmpeg;
        }
        return null;
    }

    private static void deleteQuietly(Path p) {
        if (p != null) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
            }
        }
    }

    public static Font loadBeVietnamFont(String weight, float size) {
        String fileName = "BeVietnamPro-" + weight + ".ttf";
        Path devFont = Paths.get("src", "main", "resources", "fonts", fileName);
        try {
            if (Files.isRegularFile(devFont)) {
                try (InputStream is = Files.newInputStream(devFont)) {
                    return Font.createFont(Font.TRUETYPE_FONT, is).deriveFont(size);
                }
            }
            try (InputStream cp = ComicRenderer.class.getClassLoader().getResourceAsStream("fonts/" + fileName)) {
                if (cp != null) {
                    return Font.createFont(Font.TRUETYPE_FONT, cp).deriveFont(size);
                }
            }
        } catch (Exception ignored) {
        }
        return new Font("SansSerif", Font.BOLD, Math.round(size));
    }

    // ==================== PANEL WHITE-GUTTER DETECTOR ====================

    public static List<Map<String, Object>> detectAndCropPanels(
            Path pageImgPath, Path proofDir, String pageId, String layout, int expectedCount) throws IOException {
        Files.createDirectories(proofDir);
        BufferedImage img = readImage(pageImgPath);
        int w = img.getWidth();
        int h = img.getHeight();

        // Port tu comic-skill/scripts/panels.py: quet dai ngang & doc co do sang > 235
        boolean[] nonWhiteRows = new boolean[h];
        for (int y = 0; y < h; y++) {
            int whiteCnt = 0;
            for (int x = 0; x < w; x++) {
                if (isNearWhite(img.getRGB(x, y))) whiteCnt++;
            }
            double whiteMean = (double) whiteCnt / Math.max(1, w);
            nonWhiteRows[y] = whiteMean <= 0.97;
        }

        List<int[]> bands = findRuns(nonWhiteRows, Math.max(8, (int) (h * 0.04)));
        List<double[]> boxes = new ArrayList<>();
        for (int[] b : bands) {
            int y0 = b[0], y1 = b[1];
            boolean[] nonWhiteCols = new boolean[w];
            for (int x = 0; x < w; x++) {
                int whiteCnt = 0;
                for (int y = y0; y < y1; y++) {
                    if (isNearWhite(img.getRGB(x, y))) whiteCnt++;
                }
                double whiteMean = (double) whiteCnt / Math.max(1, y1 - y0);
                nonWhiteCols[x] = whiteMean <= 0.97;
            }
            for (int[] c : findRuns(nonWhiteCols, Math.max(8, (int) (w * 0.08)))) {
                int x0 = c[0], x1 = c[1];
                boxes.add(new double[]{(double) x0 / w, (double) y0 / h, (double) (x1 - x0) / w, (double) (y1 - y0) / h});
            }
        }

        // Neu thieu so luong khung du kien (vi du gutter ve tay hoac trang splash khong vien trang), fallback theo layout chuan
        if (boxes.isEmpty() || (expectedCount > 1 && boxes.size() != expectedCount)) {
            List<double[]> fallback = fallbackLayoutBoxes(layout, expectedCount);
            if (!fallback.isEmpty()) {
                boxes = fallback;
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        String safePageId = pageId.replaceAll("[^a-zA-Z0-9_-]", "_");
        for (int i = 0; i < boxes.size(); i++) {
            double[] box = boxes.get(i);
            int px = Math.max(0, Math.min(w - 1, (int) Math.round(box[0] * w)));
            int py = Math.max(0, Math.min(h - 1, (int) Math.round(box[1] * h)));
            int pw = Math.max(1, Math.min(w - px, (int) Math.round(box[2] * w)));
            int ph = Math.max(1, Math.min(h - py, (int) Math.round(box[3] * h)));
            BufferedImage crop = img.getSubimage(px, py, pw, ph);
            String cropName = safePageId + "_p" + (i + 1) + ".png";
            Path cropFile = proofDir.resolve(cropName);
            ImageIO.write(crop, "png", cropFile.toFile());

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("index", i + 1);
            item.put("cropRel", "proof/" + cropName);
            item.put("box", Map.of(
                    "x", round3(box[0]),
                    "y", round3(box[1]),
                    "w", round3(box[2]),
                    "h", round3(box[3])
            ));
            out.add(item);
        }
        return out;
    }

    private static boolean isNearWhite(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        double lum = 0.299 * r + 0.587 * g + 0.114 * b;
        return lum > 235.0;
    }

    private static List<int[]> findRuns(boolean[] mask, int minLen) {
        List<int[]> out = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= mask.length; i++) {
            boolean v = i < mask.length && mask[i];
            if (v && start < 0) start = i;
            if (!v && start >= 0) {
                if (i - start >= minLen) out.add(new int[]{start, i});
                start = -1;
            }
        }
        return out;
    }

    private static List<double[]> fallbackLayoutBoxes(String layout, int expectedCount) {
        String key = layout == null ? "" : layout.trim().toLowerCase();
        return switch (key) {
            case "1-1-1" -> List.of(
                    new double[]{0.02, 0.02, 0.96, 0.30},
                    new double[]{0.02, 0.35, 0.96, 0.30},
                    new double[]{0.02, 0.68, 0.96, 0.30}
            );
            case "1-2" -> List.of(
                    new double[]{0.02, 0.02, 0.96, 0.38},
                    new double[]{0.02, 0.43, 0.46, 0.55},
                    new double[]{0.52, 0.43, 0.46, 0.55}
            );
            case "2-1" -> List.of(
                    new double[]{0.02, 0.02, 0.46, 0.43},
                    new double[]{0.52, 0.02, 0.46, 0.43},
                    new double[]{0.02, 0.48, 0.96, 0.50}
            );
            case "2x2" -> List.of(
                    new double[]{0.02, 0.02, 0.46, 0.46},
                    new double[]{0.52, 0.02, 0.46, 0.46},
                    new double[]{0.02, 0.52, 0.46, 0.46},
                    new double[]{0.52, 0.52, 0.46, 0.46}
            );
            case "1-2-big" -> List.of(
                    new double[]{0.02, 0.02, 0.96, 0.19},
                    new double[]{0.02, 0.23, 0.46, 0.26},
                    new double[]{0.52, 0.23, 0.46, 0.26},
                    new double[]{0.02, 0.51, 0.96, 0.47}
            );
            case "big-2" -> List.of(
                    new double[]{0.02, 0.02, 0.96, 0.53},
                    new double[]{0.02, 0.57, 0.46, 0.41},
                    new double[]{0.52, 0.57, 0.46, 0.41}
            );
            case "2-big" -> List.of(
                    new double[]{0.02, 0.02, 0.46, 0.38},
                    new double[]{0.52, 0.02, 0.46, 0.38},
                    new double[]{0.02, 0.43, 0.96, 0.55}
            );
            case "1-big-1" -> List.of(
                    new double[]{0.02, 0.02, 0.96, 0.21},
                    new double[]{0.02, 0.25, 0.96, 0.48},
                    new double[]{0.02, 0.75, 0.96, 0.23}
            );
            case "tall+2" -> List.of(
                    new double[]{0.02, 0.02, 0.47, 0.96},
                    new double[]{0.52, 0.02, 0.46, 0.46},
                    new double[]{0.52, 0.52, 0.46, 0.46}
            );
            case "splash" -> List.of(new double[]{0.0, 0.0, 1.0, 1.0});
            default -> {
                List<double[]> rows = new ArrayList<>();
                int cnt = Math.max(1, expectedCount);
                double slice = 0.96 / cnt;
                for (int i = 0; i < cnt; i++) {
                    rows.add(new double[]{0.02, 0.02 + i * slice, 0.96, slice - 0.02});
                }
                yield rows;
            }
        };
    }

    // ==================== CARDS RENDERER (BeVietnamPro) ====================

    @SuppressWarnings("unchecked")
    public static Map<String, Path> renderCards(
            Map<String, Object> comic, Path imgDir, Map<String, Path> assetFiles) throws IOException {
        Files.createDirectories(imgDir);
        Map<String, Path> generated = new LinkedHashMap<>();

        Map<String, Object> parts = comic.get("parts") instanceof Map<?, ?> pm
                ? (Map<String, Object>) pm
                : Map.of();
        if (parts.isEmpty()) return generated;

        Map<String, String> labels = new LinkedHashMap<>(Map.of(
                "part", "PHẦN",
                "previously", "PHẦN TRƯỚC",
                "next", "CÒN TIẾP…",
                "end", "HẾT",
                "follow", "Theo dõi để đọc tiếp",
                "nextPart", "Phần {n}: {title}",
                "ask", "Bạn muốn đọc truyện nào tiếp theo?"
        ));
        if (comic.get("labels") instanceof Map<?, ?> lm) {
            lm.forEach((k, v) -> {
                if (v != null && !String.valueOf(v).isBlank()) labels.put(String.valueOf(k), String.valueOf(v));
            });
        }

        List<Integer> partNums = new ArrayList<>();
        for (String k : parts.keySet()) {
            try {
                partNums.add(Integer.parseInt(k.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        partNums.sort(Integer::compareTo);
        int totalParts = partNums.size();
        Path coverPath = assetFiles.get("cover");

        for (int p : partNums) {
            Map<String, Object> info = parts.get(String.valueOf(p)) instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : Map.of();
            String partTitle = LocalJson.getString(info, "title", "Phần " + p);

            // 1. Card bia phan (neu co cover)
            if (coverPath != null && Files.isRegularFile(coverPath)) {
                BufferedImage cov = coverFit(readImage(coverPath), CARD_W, CARD_H);
                Graphics2D g = prepareG2d(cov);
                GradientPaint gp = new GradientPaint(
                        0, (float) (CARD_H * 0.52), new Color(0, 0, 0, 0),
                        0, (float) (CARD_H * 0.84), new Color(0, 0, 0, 248));
                g.setPaint(gp);
                g.fillRect(0, (int) (CARD_H * 0.50), CARD_W, CARD_H);

                int y = drawPillTag(g, (int) (CARD_H * 0.70), labels.get("part") + " " + p + "/" + totalParts, 54f, CARD_RED, CARD_WHITE);
                drawCenteredWrapped(g, y + 8, partTitle, loadBeVietnamFont("Black", 88f), CARD_WHITE, CARD_W - 140, 1.24, true);
                g.dispose();

                Path out = imgDir.resolve("card_cover_" + p + ".png");
                ImageIO.write(cov, "png", out.toFile());
                generated.put("card_cover_" + p, out);
            }

            // 2. Card tom tat phan truoc (tu phan 2 tro di)
            if (p > 1) {
                Map<String, Object> prev = parts.get(String.valueOf(p - 1)) instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
                BufferedImage recapImg = new BufferedImage(CARD_W, CARD_H, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = prepareG2d(recapImg);
                g.setColor(CARD_DARK_BG);
                g.fillRect(0, 0, CARD_W, CARD_H);

                int y = drawPillTag(g, 190, labels.get("previously"), 52f, CARD_RED, CARD_WHITE);
                drawCenteredWrapped(g, y + 6, LocalJson.getString(prev, "title", "Phần " + (p - 1)),
                        loadBeVietnamFont("Black", 74f), CARD_YELLOW, CARD_W - 140, 1.25, true);

                List<Path> thumbs = new ArrayList<>();
                if (prev.get("recap") instanceof List<?> rl) {
                    for (Object o : rl) {
                        Path fp = assetFiles.get(String.valueOf(o));
                        if (fp != null && Files.isRegularFile(fp)) {
                            thumbs.add(fp);
                            if (thumbs.size() >= 3) break;
                        }
                    }
                }
                if (!thumbs.isEmpty()) {
                    int tw = 340, th = 604, gap = 24;
                    int x0 = (CARD_W - (tw * thumbs.size() + gap * (thumbs.size() - 1))) / 2;
                    for (int i = 0; i < thumbs.size(); i++) {
                        BufferedImage tImg = coverFit(readImage(thumbs.get(i)), tw, th);
                        g.drawImage(tImg, x0 + i * (tw + gap), 510, null);
                    }
                }
                String summary = LocalJson.getString(prev, "summary", "");
                if (!summary.isEmpty()) {
                    drawCenteredWrapped(g, 1200, summary, loadBeVietnamFont("ExtraBold", 48f), CARD_WHITE, CARD_W - 210, 1.42, false);
                }
                g.dispose();

                Path out = imgDir.resolve("card_recap_" + p + ".png");
                ImageIO.write(recapImg, "png", out.toFile());
                generated.put("card_recap_" + p, out);
            }

            // 3. Card Con tiep / Het cuoi phan
            String endBgKey = LocalJson.getString(info, "endBg", "");
            Path bgPath = assetFiles.get(endBgKey);
            BufferedImage endImg;
            if (bgPath != null && Files.isRegularFile(bgPath)) {
                BufferedImage fitted = coverFit(readImage(bgPath), CARD_W, CARD_H);
                endImg = blurDarken(fitted);
            } else {
                endImg = new BufferedImage(CARD_W, CARD_H, BufferedImage.TYPE_INT_RGB);
                Graphics2D dg = endImg.createGraphics();
                dg.setColor(new Color(10, 10, 14));
                dg.fillRect(0, 0, CARD_W, CARD_H);
                dg.dispose();
            }

            Graphics2D g = prepareG2d(endImg);
            if (p < totalParts) {
                Map<String, Object> nxt = parts.get(String.valueOf(p + 1)) instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
                String nextTitle = LocalJson.getString(nxt, "title", "Phần " + (p + 1));
                int y = drawCenteredWrapped(g, 760, labels.get("next"), loadBeVietnamFont("Black", 112f), CARD_WHITE, CARD_W - 140, 1.22, true);
                String nextSub = labels.get("nextPart")
                        .replace("{n}", String.valueOf(p + 1))
                        .replace("{title}", nextTitle);
                y = drawCenteredWrapped(g, y + 32, nextSub, loadBeVietnamFont("ExtraBold", 56f), CARD_YELLOW, CARD_W - 160, 1.3, true);
                drawPillTag(g, y + 72, labels.get("follow"), 48f, CARD_YELLOW, new Color(17, 17, 17));
            } else {
                int y = drawCenteredWrapped(g, 760, labels.get("end"), loadBeVietnamFont("Black", 136f), CARD_WHITE, CARD_W - 140, 1.2, true);
                y = drawCenteredWrapped(g, y + 32, labels.get("ask"), loadBeVietnamFont("ExtraBold", 56f), CARD_YELLOW, CARD_W - 160, 1.3, true);
                drawPillTag(g, y + 72, labels.get("follow"), 48f, CARD_YELLOW, new Color(17, 17, 17));
            }
            g.dispose();

            Path out = imgDir.resolve("card_end_" + p + ".png");
            ImageIO.write(endImg, "png", out.toFile());
            generated.put("card_end_" + p, out);
        }
        return generated;
    }

    private static Graphics2D prepareG2d(BufferedImage img) {
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        return g;
    }

    private static BufferedImage coverFit(BufferedImage src, int targetW, int targetH) {
        double scale = Math.max((double) targetW / src.getWidth(), (double) targetH / src.getHeight());
        int sw = Math.max(targetW, (int) Math.round(src.getWidth() * scale));
        int sh = Math.max(targetH, (int) Math.round(src.getHeight() * scale));
        BufferedImage scaled = new BufferedImage(sw, sh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = prepareG2d(scaled);
        g.drawImage(src, 0, 0, sw, sh, null);
        g.dispose();
        int cx = Math.max(0, (sw - targetW) / 2);
        int cy = Math.max(0, (sh - targetH) / 2);
        BufferedImage out = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = out.createGraphics();
        g2.drawImage(scaled.getSubimage(cx, cy, Math.min(targetW, sw - cx), Math.min(targetH, sh - cy)), 0, 0, null);
        g2.dispose();
        return out;
    }

    private static BufferedImage blurDarken(BufferedImage src) {
        int r = 5;
        int kSize = r * 2 + 1;
        float[] weights = new float[kSize * kSize];
        float v = 1.0f / (kSize * kSize);
        for (int i = 0; i < weights.length; i++) weights[i] = v;
        ConvolveOp op = new ConvolveOp(new Kernel(kSize, kSize, weights), ConvolveOp.EDGE_NO_OP, null);
        BufferedImage blurred = op.filter(src, null);
        Graphics2D g = blurred.createGraphics();
        g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.65f));
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, blurred.getWidth(), blurred.getHeight());
        g.dispose();
        return blurred;
    }

    private static int drawPillTag(Graphics2D g, int y, String text, float fontSize, Color bg, Color fg) {
        Font font = loadBeVietnamFont("Black", fontSize);
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        int textW = fm.stringWidth(text);
        int boxW = textW + 76;
        int boxH = fm.getHeight() + 26;
        int boxX = (CARD_W - boxW) / 2;
        g.setColor(bg);
        g.fill(new RoundRectangle2D.Float(boxX, y - 10, boxW, boxH, 28, 28));
        g.setColor(fg);
        g.drawString(text, (CARD_W - textW) / 2, y - 10 + ((boxH - fm.getHeight()) / 2) + fm.getAscent());
        return y + boxH + 24;
    }

    private static int drawCenteredWrapped(
            Graphics2D g, int startY, String text, Font font, Color color, int maxW, double lineGap, boolean shadow) {
        if (text == null || text.isBlank()) return startY;
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        List<String> lines = wrapWords(text, fm, maxW);
        int y = startY;
        int step = (int) Math.round(font.getSize2D() * lineGap);
        for (String line : lines) {
            int lw = fm.stringWidth(line);
            int x = (CARD_W - lw) / 2;
            int baseline = y + fm.getAscent();
            if (shadow) {
                g.setColor(new Color(0, 0, 0, 210));
                g.drawString(line, x + 3, baseline + 4);
            }
            g.setColor(color);
            g.drawString(line, x, baseline);
            y += step;
        }
        return y;
    }

    private static List<String> wrapWords(String text, FontMetrics fm, int maxW) {
        List<String> lines = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String w : text.trim().split("\\s+")) {
            String candidate = cur.isEmpty() ? w : cur + " " + w;
            if (fm.stringWidth(candidate) <= maxW || cur.isEmpty()) {
                cur.setLength(0);
                cur.append(candidate);
            } else {
                lines.add(cur.toString());
                cur.setLength(0);
                cur.append(w);
            }
        }
        if (!cur.isEmpty()) lines.add(cur.toString());
        return lines;
    }

    // ==================== EXPORT: PDF, CBZ, ZIP PART ====================

    public static void exportPartsZip(Map<Integer, List<Path>> partsMap, Path outZip) throws IOException {
        Files.createDirectories(outZip.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outZip))) {
            for (var entry : partsMap.entrySet()) {
                String folder = "part_" + entry.getKey() + "/";
                List<Path> imgs = entry.getValue();
                for (int i = 0; i < imgs.size(); i++) {
                    Path src = imgs.get(i);
                    if (src == null || !Files.isRegularFile(src)) continue;
                    ensureStandardImageOnDisk(src);
                    String entryName = folder + String.format("%02d_%s", i + 1, src.getFileName().toString());
                    zos.putNextEntry(new ZipEntry(entryName));
                    Files.copy(src, zos);
                    zos.closeEntry();
                }
            }
        }
    }

    public static void exportSinglePartZip(int partNum, List<Path> imgs, Path outZip) throws IOException {
        Files.createDirectories(outZip.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outZip))) {
            for (int i = 0; i < imgs.size(); i++) {
                Path src = imgs.get(i);
                if (src == null || !Files.isRegularFile(src)) continue;
                ensureStandardImageOnDisk(src);
                String entryName = String.format("%02d_%s", i + 1, src.getFileName().toString());
                zos.putNextEntry(new ZipEntry(entryName));
                Files.copy(src, zos);
                zos.closeEntry();
            }
        }
    }

    public static void exportCbz(List<Path> orderedImages, Path outCbz) throws IOException {
        Files.createDirectories(outCbz.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outCbz))) {
            int seq = 0;
            for (Path src : orderedImages) {
                if (src == null || !Files.isRegularFile(src)) continue;
                ensureStandardImageOnDisk(src);
                String entryName = String.format("%04d_%s", ++seq, src.getFileName().toString());
                zos.putNextEntry(new ZipEntry(entryName));
                Files.copy(src, zos);
                zos.closeEntry();
            }
        }
    }

    /**
     * Xuat PDF 1.4 chuan gom cac trang anh JPEG (/DCTDecode) khong can thu vien ngoai.
     */
    public static void exportPdf(List<Path> orderedImages, Path outPdf) throws IOException {
        List<Path> valid = new ArrayList<>();
        for (Path p : orderedImages) {
            if (p != null && Files.isRegularFile(p)) valid.add(p);
        }
        if (valid.isEmpty()) {
            throw new IllegalStateException("Chưa có ảnh trang truyện nào để xuất PDF.");
        }
        Files.createDirectories(outPdf.getParent());

        ByteArrayOutputStream pdf = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        pdf.write("%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n".getBytes(StandardCharsets.ISO_8859_1));

        int totalPages = valid.size();
        // Object IDs: 1 = Catalog, 2 = Pages, moi trang chiem 3 object: Page, Contents, ImageXObject
        int totalObjs = 2 + totalPages * 3;
        while (offsets.size() <= totalObjs) offsets.add(0);

        // Build per-page data first
        List<Integer> pageObjIds = new ArrayList<>();
        List<byte[]> imgStreams = new ArrayList<>();
        List<int[]> imgDims = new ArrayList<>();
        for (int i = 0; i < totalPages; i++) {
            BufferedImage raw = readImage(valid.get(i));
            BufferedImage rgb = new BufferedImage(raw.getWidth(), raw.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgb.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
            g.drawImage(raw, 0, 0, null);
            g.dispose();

            ByteArrayOutputStream jpgBaos = new ByteArrayOutputStream();
            ImageIO.write(rgb, "jpg", jpgBaos);
            imgStreams.add(jpgBaos.toByteArray());
            imgDims.add(new int[]{rgb.getWidth(), rgb.getHeight()});
            pageObjIds.add(3 + i * 3);
        }

        // Obj 1: Catalog
        offsets.set(1, pdf.size());
        writeAscii(pdf, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");

        // Obj 2: Pages
        offsets.set(2, pdf.size());
        StringBuilder kids = new StringBuilder();
        for (int pid : pageObjIds) kids.append(pid).append(" 0 R ");
        writeAscii(pdf, "2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + totalPages + " >>\nendobj\n");

        // Page + Contents + Image objects
        for (int i = 0; i < totalPages; i++) {
            int pObj = 3 + i * 3;
            int cObj = pObj + 1;
            int iObj = pObj + 2;
            int wPx = imgDims.get(i)[0];
            int hPx = imgDims.get(i)[1];
            double wPt = 595.0;
            double hPt = Math.max(100.0, Math.round(wPt * hPx / Math.max(1, wPx)));
            byte[] jpg = imgStreams.get(i);
            byte[] content = String.format("q %.2f 0 0 %.2f 0 0 cm /Im%d Do Q", wPt, hPt, i).getBytes(StandardCharsets.US_ASCII);

            offsets.set(pObj, pdf.size());
            writeAscii(pdf, pObj + " 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 "
                    + String.format("%.2f %.2f", wPt, hPt)
                    + "] /Resources << /XObject << /Im" + i + " " + iObj + " 0 R >> >> /Contents " + cObj + " 0 R >>\nendobj\n");

            offsets.set(cObj, pdf.size());
            writeAscii(pdf, cObj + " 0 obj\n<< /Length " + content.length + " >>\nstream\n");
            pdf.write(content);
            writeAscii(pdf, "\nendstream\nendobj\n");

            offsets.set(iObj, pdf.size());
            writeAscii(pdf, iObj + " 0 obj\n<< /Type /XObject /Subtype /Image /Width " + wPx + " /Height " + hPx
                    + " /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length " + jpg.length + " >>\nstream\n");
            pdf.write(jpg);
            writeAscii(pdf, "\nendstream\nendobj\n");
        }

        int xrefOffset = pdf.size();
        writeAscii(pdf, "xref\n0 " + (totalObjs + 1) + "\n0000000000 65535 f \n");
        for (int id = 1; id <= totalObjs; id++) {
            writeAscii(pdf, String.format("%010d 00000 n \n", offsets.get(id)));
        }
        writeAscii(pdf, "trailer\n<< /Size " + (totalObjs + 1) + " /Root 1 0 R >>\nstartxref\n" + xrefOffset + "\n%%EOF\n");
        Files.write(outPdf, pdf.toByteArray());
    }

    /**
     * Noi doc danh sach anh thanh 1 anh Webtoon dai (Long-strip PNG), tu dong co ti le neu chieu cao vuot 22000px.
     */
    public static void exportLongStripPng(List<Path> orderedImages, int targetWidth, Path outPng) throws IOException {
        List<BufferedImage> imgs = new ArrayList<>();
        int width = Math.max(480, Math.min(targetWidth, 1440));
        long rawTotalH = 0;
        int gap = 12;
        for (Path p : orderedImages) {
            if (p == null || !Files.isRegularFile(p)) continue;
            BufferedImage bi = readImage(p);
            imgs.add(bi);
            int h = Math.max(1, (int) Math.round((double) bi.getHeight() * width / Math.max(1, bi.getWidth())));
            rawTotalH += h + gap;
        }
        if (imgs.isEmpty()) {
            throw new IllegalStateException("Chưa có ảnh trang truyện nào để ghép dải cuộn dọc.");
        }
        double scale = rawTotalH > 22000 ? (22000.0 / rawTotalH) : 1.0;
        int finalW = Math.max(360, (int) Math.round(width * scale));
        int scaledGap = Math.max(4, (int) Math.round(gap * scale));
        int totalH = scaledGap;
        List<Integer> heights = new ArrayList<>();
        for (BufferedImage bi : imgs) {
            int h = Math.max(1, (int) Math.round((double) bi.getHeight() * finalW / Math.max(1, bi.getWidth())));
            heights.add(h);
            totalH += h + scaledGap;
        }

        Files.createDirectories(outPng.getParent());
        BufferedImage canvas = new BufferedImage(finalW, Math.max(100, totalH), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = prepareG2d(canvas);
        g.setColor(new Color(11, 13, 19));
        g.fillRect(0, 0, finalW, totalH);
        int y = scaledGap;
        for (int i = 0; i < imgs.size(); i++) {
            int h = heights.get(i);
            g.drawImage(imgs.get(i), 0, y, finalW, h, null);
            y += h + scaledGap;
        }
        g.dispose();
        ImageIO.write(canvas, "png", outPng.toFile());
    }

    public record MediaInfo(double durationSec, boolean hasAudio) {}

    public static MediaInfo probeMediaInfo(String ffmpeg, Path mediaFile) {
        if (ffmpeg == null || mediaFile == null || !Files.isRegularFile(mediaFile)) {
            return new MediaInfo(0, false);
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(ffmpeg, "-i", mediaFile.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            double dur = 0;
            var m = java.util.regex.Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)").matcher(out);
            if (m.find()) {
                dur = Double.parseDouble(m.group(1)) * 3600
                        + Double.parseDouble(m.group(2)) * 60
                        + Double.parseDouble(m.group(3));
            }
            boolean hasAudio = out.contains("Audio:");
            return new MediaInfo(dur, hasAudio);
        } catch (Exception ignored) {
        }
        return new MediaInfo(0, false);
    }

    public static double probeDurationSeconds(String ffmpeg, Path mediaFile) {
        return probeMediaInfo(ffmpeg, mediaFile).durationSec();
    }

    /**
     * Chuan hoa 1 clip hoat hinh Muse AI ve dung kich thuoc/fps/aac 44.1kHz de ghep noi -c copy
     * va chen giong thuyet minh TTS, giu am thanh goc hoac tat tieng. Tra ve thoi luong thuc te (giay).
     */
    public static double normalizeAnimatedSceneClip(
            String ffmpeg,
            Path rawVideo,
            Path ttsAudioOrNull,
            boolean keepVideoAudio,
            Path outClip,
            int w,
            int h,
            double fallbackDurSec) throws IOException, InterruptedException {
        return normalizeAnimatedSceneClip(ffmpeg, rawVideo, ttsAudioOrNull, keepVideoAudio, outClip, w, h, fallbackDurSec, 0.0);
    }

    /** startTrimSec > 0: cat bo phan dau clip (frame trung voi frame cuoi canh truoc) khi noi canh lien mach. */
    public static double normalizeAnimatedSceneClip(
            String ffmpeg,
            Path rawVideo,
            Path ttsAudioOrNull,
            boolean keepVideoAudio,
            Path outClip,
            int w,
            int h,
            double fallbackDurSec,
            double startTrimSec) throws IOException, InterruptedException {
        return normalizeAnimatedSceneClip(
                ffmpeg, rawVideo, ttsAudioOrNull, keepVideoAudio, false, -14.0, outClip, w, h, fallbackDurSec, startTrimSec);
    }

    /**
     * Chuan hoa clip hoat hinh:
     * - Tu dong co nhip thong minh tranh dong bang khung cuoi (atempo <= 1.22x; neu van dai thi lam cham muot video setpts <= 1.25x).
     * - Ho tro tron nhe SFX goc tu clip AI Video (-14dB) cung giong doc TTS.
     */
    public static double normalizeAnimatedSceneClip(
            String ffmpeg,
            Path rawVideo,
            Path ttsAudioOrNull,
            boolean keepVideoAudio,
            boolean mixNativeWithTts,
            double nativeSfxDb,
            Path outClip,
            int w,
            int h,
            double fallbackDurSec,
            double startTrimSec) throws IOException, InterruptedException {
        MediaInfo vInfo = probeMediaInfo(ffmpeg, rawVideo);
        double trim = Math.max(0.0, Math.min(0.4, startTrimSec));
        double rawDur = vInfo.durationSec() > 0.4 ? vInfo.durationSec() : Math.max(1.0, fallbackDurSec);
        double vidDur = Math.max(0.5, rawDur - trim);
        boolean hasTts = ttsAudioOrNull != null && Files.isRegularFile(ttsAudioOrNull);
        double ttsDur = hasTts ? probeDurationSeconds(ffmpeg, ttsAudioOrNull) : 0.0;

        double ttsTempo = 1.0;
        double videoSlowFactor = 1.0;
        double effectiveTtsDur = ttsDur;
        if (hasTts && ttsDur > vidDur - 0.08) {
            double ratio = (ttsDur + 0.14) / vidDur;
            if (ratio <= 1.25) {
                ttsTempo = Math.min(1.22, Math.max(1.0, ratio));
                effectiveTtsDur = ttsDur / ttsTempo;
            } else {
                ttsTempo = 1.22;
                effectiveTtsDur = ttsDur / ttsTempo;
                videoSlowFactor = Math.min(1.25, Math.max(1.0, (effectiveTtsDur + 0.14) / vidDur));
            }
        }
        double stretchedVidDur = vidDur * videoSlowFactor;
        double finalDur = hasTts && effectiveTtsDur > 0.3
                ? Math.max(stretchedVidDur, effectiveTtsDur + 0.16)
                : stretchedVidDur;

        StringBuilder vf = new StringBuilder();
        vf.append("scale=").append(w).append(':').append(h).append(":force_original_aspect_ratio=decrease,")
                .append("pad=").append(w).append(':').append(h).append(":(ow-iw)/2:(oh-ih)/2:color=#0b0d13");
        if (videoSlowFactor > 1.01) {
            vf.append(",setpts=").append(String.format(java.util.Locale.US, "%.4f*PTS", videoSlowFactor));
        }
        vf.append(",fps=30,setsar=1,format=yuv420p");
        if (hasTts && finalDur > stretchedVidDur + 0.15) {
            vf.append(",tpad=stop_mode=clone:stop_duration=")
                    .append(String.format(java.util.Locale.US, "%.2f", Math.min(20.0, finalDur - stretchedVidDur + 0.4)));
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");
        if (trim > 0.0) {
            cmd.add("-ss");
            cmd.add(String.format(java.util.Locale.US, "%.3f", trim));
        }
        cmd.add("-i");
        cmd.add(rawVideo.toAbsolutePath().toString());

        if (hasTts) {
            cmd.add("-i");
            cmd.add(ttsAudioOrNull.toAbsolutePath().toString());
            String ttsChain = (ttsTempo > 1.01
                    ? "atempo=" + String.format(java.util.Locale.US, "%.3f", ttsTempo) + ","
                    : "")
                    + "aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo,apad";
            if (mixNativeWithTts && vInfo.hasAudio()) {
                double clampedDb = Math.max(-30.0, Math.min(-4.0, nativeSfxDb));
                String nativeAt = videoSlowFactor > 1.01
                        ? "atempo=" + String.format(java.util.Locale.US, "%.3f", 1.0 / videoSlowFactor) + ","
                        : "";
                String fc = "[0:v]" + vf + "[vout];"
                        + "[0:a]" + nativeAt + "aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo,"
                        + "volume=" + String.format(java.util.Locale.US, "%.1fdB", clampedDb) + ",apad[sfx];"
                        + "[1:a]" + ttsChain + "[tts];"
                        + "[sfx][tts]amix=inputs=2:duration=first:dropout_transition=0:normalize=0,alimiter=limit=0.95[aout]";
                cmd.addAll(List.of("-filter_complex", fc, "-map", "[vout]", "-map", "[aout]"));
            } else {
                cmd.addAll(List.of("-map", "0:v:0", "-map", "1:a:0", "-vf", vf.toString(), "-af", ttsChain));
            }
        } else if (keepVideoAudio && vInfo.hasAudio()) {
            cmd.addAll(List.of(
                    "-map", "0:v:0", "-map", "0:a:0",
                    "-vf", vf.toString(),
                    "-af", "aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo,apad"
            ));
        } else {
            cmd.add("-f");
            cmd.add("lavfi");
            cmd.add("-i");
            cmd.add("anullsrc=channel_layout=stereo:sample_rate=44100");
            cmd.addAll(List.of("-map", "0:v:0", "-map", "1:a:0", "-vf", vf.toString()));
        }

        cmd.add("-t");
        cmd.add(String.format(java.util.Locale.US, "%.3f", finalDur));
        cmd.addAll(List.of(
                "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2",
                outClip.toAbsolutePath().toString()
        ));
        runFfmpegCmd(cmd, null, 180);
        double outDur = probeDurationSeconds(ffmpeg, outClip);
        return outDur > 0.3 ? outDur : finalDur;
    }

    public static void renderMotionClip(
            String ffmpeg, Path imgPath, Path audioPath, Path outClip, int w, int h, double durSec, int idx, String panSpeed)
            throws IOException, InterruptedException {
        ensureStandardImageOnDisk(imgPath);
        int fps = 30;
        int frames = Math.max(30, (int) Math.ceil(durSec * fps));
        String step = "fast".equalsIgnoreCase(panSpeed) ? "0.0018" : ("slow".equalsIgnoreCase(panSpeed) ? "0.0007" : "0.0012");
        String zoomExpr = (idx % 2 == 0)
                ? "min(zoom+" + step + ",1.16)"
                : "if(lte(zoom,1.0),1.16,max(1.001,zoom-" + step + "))";
        String vf = "scale=" + (w * 2) + ":" + (h * 2) + ":force_original_aspect_ratio=decrease,"
                + "pad=" + (w * 2) + ":" + (h * 2) + ":(ow-iw)/2:(oh-ih)/2:color=#0b0d13,"
                + "zoompan=z='" + zoomExpr + "':x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)':d=" + frames
                + ":s=" + w + "x" + h + ":fps=" + fps + ",setsar=1";

        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");
        cmd.add("-loop");
        cmd.add("1");
        cmd.add("-i");
        cmd.add(imgPath.toAbsolutePath().toString());
        if (audioPath != null && Files.isRegularFile(audioPath)) {
            cmd.add("-i");
            cmd.add(audioPath.toAbsolutePath().toString());
        } else {
            cmd.add("-f");
            cmd.add("lavfi");
            cmd.add("-i");
            cmd.add("anullsrc=channel_layout=stereo:sample_rate=44100");
        }
        cmd.add("-vf");
        cmd.add(vf);
        cmd.add("-t");
        cmd.add(String.format(java.util.Locale.US, "%.2f", durSec));
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add("veryfast");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-b:a");
        cmd.add("128k");
        cmd.add("-ar");
        cmd.add("44100");
        cmd.add("-ac");
        cmd.add("2");
        cmd.add("-shortest");
        cmd.add(outClip.toAbsolutePath().toString());
        runFfmpegCmd(cmd, null, 120);
    }

    public static void concatVideoClips(String ffmpeg, Path workDir, List<Path> clips, Path outMp4)
            throws IOException, InterruptedException {
        if (clips == null || clips.isEmpty()) {
            throw new IllegalStateException("Không có phân đoạn video nào để ghép.");
        }
        Files.createDirectories(outMp4.getParent());
        if (clips.size() == 1) {
            Files.copy(clips.get(0), outMp4, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Path listFile = workDir.resolve("concat_" + System.nanoTime() + ".txt");
        StringBuilder sb = new StringBuilder();
        for (Path c : clips) {
            sb.append("file '").append(c.toAbsolutePath().toString().replace("'", "'\\''")).append("'\n");
        }
        Files.writeString(listFile, sb.toString(), StandardCharsets.UTF_8);
        List<String> cmd = List.of(
                ffmpeg, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toAbsolutePath().toString(),
                "-c", "copy", "-movflags", "+faststart", outMp4.toAbsolutePath().toString()
        );
        runFfmpegCmd(cmd, null, 180);
    }

    public record ConcatTimelineResult(List<Double> clipStartSec, double totalDurationSec) {}

    /**
     * Ghep danh sach clip theo ranh gioi chuyen canh thong minh:
     * - Nhom cac canh noi lien mach (crossfadeBefore=false) bang concat -c copy (khong bong mo, khong lech A/V).
     * - Tai diem doi boi canh (crossfadeBefore=true) chen xfade + acrossfade dong bo (0.30s) theo tung lo nho.
     * Tra ve moc bat dau chinh xac (giay) cho tung clip de dong bo phu de .SRT.
     */
    public static ConcatTimelineResult concatAnimatedClipsWithTransitions(
            String ffmpeg,
            Path workDir,
            List<Path> clips,
            List<Double> clipDurations,
            List<Boolean> crossfadeBefore,
            double crossfadeSec,
            Path outMp4) throws IOException, InterruptedException {
        if (clips == null || clips.isEmpty()) {
            throw new IllegalStateException("Không có phân đoạn video nào để ghép.");
        }
        Files.createDirectories(outMp4.getParent());
        double fade = Math.max(0.0, Math.min(0.6, crossfadeSec));

        // Gom cac clip lien mach thanh chuoi (chain) de chi xfade o ranh gioi doi boi canh
        List<List<Integer>> chains = new ArrayList<>();
        for (int i = 0; i < clips.size(); i++) {
            boolean doFade = i > 0 && fade >= 0.08
                    && crossfadeBefore != null && i < crossfadeBefore.size()
                    && Boolean.TRUE.equals(crossfadeBefore.get(i));
            if (chains.isEmpty() || doFade) {
                chains.add(new ArrayList<>(List.of(i)));
            } else {
                chains.get(chains.size() - 1).add(i);
            }
        }

        // Khong co diem xfade nao -> concat -c copy thang cuc nhanh
        if (chains.size() <= 1) {
            concatVideoClips(ffmpeg, workDir, clips, outMp4);
            List<Double> starts = new ArrayList<>();
            double cur = 0.0;
            for (int i = 0; i < clips.size(); i++) {
                starts.add(cur);
                cur += Math.max(0.1, clipDurations.get(i));
            }
            return new ConcatTimelineResult(starts, cur);
        }

        List<Path> chainFiles = new ArrayList<>();
        List<Double> chainDurs = new ArrayList<>();
        List<List<Double>> localOffsets = new ArrayList<>();
        for (int ci = 0; ci < chains.size(); ci++) {
            List<Integer> idxs = chains.get(ci);
            List<Path> subClips = new ArrayList<>();
            List<Double> offsets = new ArrayList<>();
            double sum = 0.0;
            for (int idx : idxs) {
                offsets.add(sum);
                subClips.add(clips.get(idx));
                sum += Math.max(0.1, clipDurations.get(idx));
            }
            Path chainFile = workDir.resolve("chain_" + ci + ".mp4");
            concatVideoClips(ffmpeg, workDir, subClips, chainFile);
            double measured = probeDurationSeconds(ffmpeg, chainFile);
            chainFiles.add(chainFile);
            chainDurs.add(measured > 0.3 ? measured : sum);
            localOffsets.add(offsets);
        }

        // Tinh toan moc thoi gian + xfade tung cap/lo (toi da 6 chain/lenh de nhe RAM)
        List<Double> chainStartTimes = new ArrayList<>();
        double accDur = 0.0;
        List<Double> overlaps = new ArrayList<>();
        for (int ci = 0; ci < chainFiles.size(); ci++) {
            double d = chainDurs.get(ci);
            if (ci == 0) {
                chainStartTimes.add(0.0);
                accDur = d;
            } else {
                double ov = Math.min(fade, Math.min(chainDurs.get(ci - 1), d) / 3.0);
                if (ov < 0.08) ov = 0.0;
                overlaps.add(ov);
                chainStartTimes.add(Math.max(0.0, accDur - ov));
                accDur = accDur + d - ov;
            }
        }

        Path curMerged = chainFiles.get(0);
        double curMergedDur = chainDurs.get(0);
        int ci = 1;
        int batchIdx = 0;
        while (ci < chainFiles.size()) {
            int end = Math.min(chainFiles.size(), ci + 5); // 1 prev + toi da 5 chain moi = 6 inputs
            List<Path> inputs = new ArrayList<>();
            List<Double> inDurs = new ArrayList<>();
            List<Double> inOvs = new ArrayList<>();
            inputs.add(curMerged);
            inDurs.add(curMergedDur);
            for (int k = ci; k < end; k++) {
                inputs.add(chainFiles.get(k));
                inDurs.add(chainDurs.get(k));
                inOvs.add(overlaps.get(k - 1));
            }
            Path nextOut = (end == chainFiles.size()) ? outMp4 : workDir.resolve("xfade_batch_" + (batchIdx++) + ".mp4");
            runXfadeBatch(ffmpeg, inputs, inDurs, inOvs, nextOut);
            curMerged = nextOut;
            double m = probeDurationSeconds(ffmpeg, nextOut);
            double expected = curMergedDur;
            for (int k = 1; k < inDurs.size(); k++) expected += inDurs.get(k) - inOvs.get(k - 1);
            curMergedDur = m > 0.3 ? m : expected;
            ci = end;
        }

        List<Double> clipStarts = new ArrayList<>(java.util.Collections.nCopies(clips.size(), 0.0));
        for (int c = 0; c < chains.size(); c++) {
            double base = chainStartTimes.get(c);
            List<Integer> idxs = chains.get(c);
            List<Double> offs = localOffsets.get(c);
            for (int j = 0; j < idxs.size(); j++) {
                clipStarts.set(idxs.get(j), base + offs.get(j));
            }
        }
        return new ConcatTimelineResult(clipStarts, curMergedDur);
    }

    private static void runXfadeBatch(
            String ffmpeg, List<Path> inputs, List<Double> durs, List<Double> overlaps, Path outMp4)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");
        for (Path p : inputs) {
            cmd.add("-i");
            cmd.add(p.toAbsolutePath().toString());
        }
        StringBuilder fc = new StringBuilder();
        for (int i = 0; i < inputs.size(); i++) {
            fc.append("[").append(i).append(":v]settb=AVTB,fps=30,format=yuv420p[v").append(i).append("];");
            fc.append("[").append(i).append(":a]aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo[a").append(i).append("];");
        }
        String prevV = "v0";
        String prevA = "a0";
        double running = durs.get(0);
        for (int i = 1; i < inputs.size(); i++) {
            double ov = overlaps.get(i - 1);
            String outV = (i == inputs.size() - 1) ? "vout" : ("vx" + i);
            String outA = (i == inputs.size() - 1) ? "aout" : ("ax" + i);
            if (ov >= 0.08) {
                double offset = Math.max(0.05, running - ov);
                fc.append("[").append(prevV).append("][v").append(i).append("]xfade=transition=fade:duration=")
                        .append(String.format(java.util.Locale.US, "%.3f", ov))
                        .append(":offset=").append(String.format(java.util.Locale.US, "%.3f", offset))
                        .append("[").append(outV).append("];");
                fc.append("[").append(prevA).append("][a").append(i).append("]acrossfade=d=")
                        .append(String.format(java.util.Locale.US, "%.3f", ov))
                        .append(":c1=tri:c2=tri[").append(outA).append("];");
                running = running + durs.get(i) - ov;
            } else {
                fc.append("[").append(prevV).append("][v").append(i).append("]concat=n=2:v=1:a=0[").append(outV).append("];");
                fc.append("[").append(prevA).append("][a").append(i).append("]concat=n=2:v=0:a=1[").append(outA).append("];");
                running += durs.get(i);
            }
            prevV = outV;
            prevA = outA;
        }
        String fcStr = fc.toString();
        if (fcStr.endsWith(";")) fcStr = fcStr.substring(0, fcStr.length() - 1);
        cmd.addAll(List.of(
                "-filter_complex", fcStr,
                "-map", "[vout]", "-map", "[aout]",
                "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2",
                "-movflags", "+faststart",
                outMp4.toAbsolutePath().toString()
        ));
        runFfmpegCmd(cmd, null, 300);
    }

    /**
     * Tron nhac nen BGM co auto-ducking (-16dB khi co giong noi) giu nguyen luong hinh (-c:v copy).
     */
    public static void mixBgmWithDucking(
            String ffmpeg, Path inVideoMp4, Path bgmFile, double bgmVolumeDb, Path outMp4)
            throws IOException, InterruptedException {
        double clampedBgm = Math.max(-32.0, Math.min(-4.0, bgmVolumeDb));
        String fc = "[0:a]aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo,asplit=2[voc][sc];"
                + "[1:a]aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo,volume="
                + String.format(java.util.Locale.US, "%.1fdB", clampedBgm) + "[bgm];"
                + "[bgm][sc]sidechaincompress=threshold=0.025:ratio=8:attack=50:release=420:makeup=1[bgmd];"
                + "[voc][bgmd]amix=inputs=2:duration=first:dropout_transition=0:normalize=0,alimiter=limit=0.95[aout]";
        List<String> cmd = List.of(
                ffmpeg, "-y",
                "-i", inVideoMp4.toAbsolutePath().toString(),
                "-stream_loop", "-1", "-i", bgmFile.toAbsolutePath().toString(),
                "-filter_complex", fc,
                "-map", "0:v:0", "-map", "[aout]",
                "-c:v", "copy",
                "-c:a", "aac", "-b:a", "160k", "-ar", "44100", "-ac", "2",
                "-shortest", "-movflags", "+faststart",
                outMp4.toAbsolutePath().toString()
        );
        runFfmpegCmd(cmd, null, 240);
    }

    public static void burnSubtitlesOnMp4(String ffmpeg, Path workDir, Path inMp4, String relativeSrtName, Path outMp4)
            throws IOException, InterruptedException {
        String vf = "subtitles='" + relativeSrtName + "':force_style='FontName=Arial,FontSize=20,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,Outline=2,Shadow=1,Alignment=2,MarginV=42'";
        List<String> cmd = List.of(
                ffmpeg, "-y", "-i", inMp4.toAbsolutePath().toString(),
                "-vf", vf,
                "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                "-c:a", "copy", "-movflags", "+faststart",
                outMp4.toAbsolutePath().toString()
        );
        runFfmpegCmd(cmd, workDir, 180);
    }

    private static void runFfmpegCmd(List<String> cmd, Path workDir, int timeoutSec)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (workDir != null) pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean ok = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
        if (!ok) {
            throw new IOException("ffmpeg xử lý video lỗi: " + (out.length() > 400 ? out.substring(out.length() - 400) : out));
        }
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.US_ASCII));
    }

    public record FrameQuality(double meanLuma, double sharpness, boolean darkWarning, boolean blurWarning, String label) {}

    /**
     * Chot bao ve Auto-Quality Guard: frame qua toi den (<14) hoac qua nhoe (<4.0) khong duoc lam Start Frame
     * de tranh lam hong day chuyen ca cac canh phia sau.
     */
    public static boolean isSeverelyDegradedStartFrame(FrameQuality q) {
        if (q == null) return true;
        return q.meanLuma() < 14.0 || q.sharpness() < 4.0;
    }

    /**
     * Uoc luong do sang trung binh (0-255) cua anh frame; anh fade-den thuong < 16.
     */
    public static double estimateMeanLuma(Path imgPath) {
        if (imgPath == null || !Files.isRegularFile(imgPath)) return 0.0;
        try {
            BufferedImage img = ImageIO.read(imgPath.toFile());
            return estimateMeanLuma(img);
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    private static double estimateMeanLuma(BufferedImage img) {
        if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) return 0.0;
        int w = img.getWidth(), h = img.getHeight();
        int stepX = Math.max(1, w / 32);
        int stepY = Math.max(1, h / 32);
        double sum = 0.0;
        int cnt = 0;
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int rgb = img.getRGB(x, y);
                sum += lumaOf(rgb);
                cnt++;
            }
        }
        return cnt > 0 ? sum / cnt : 0.0;
    }

    private static double lumaOf(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return 0.299 * r + 0.587 * g + 0.114 * b;
    }

    /**
     * Uoc luong do sac net canh (mean gradient / Laplacian) tren anh frame de phat hien motion blur.
     * Frame nhòe whip-pan / phang thuong < 5.5; frame sac net thuong >= 8.0.
     */
    public static double estimateSharpness(Path imgPath) {
        if (imgPath == null || !Files.isRegularFile(imgPath)) return 0.0;
        try {
            BufferedImage img = ImageIO.read(imgPath.toFile());
            return estimateSharpness(img);
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    private static double estimateSharpness(BufferedImage img) {
        if (img == null || img.getWidth() < 4 || img.getHeight() < 4) return 0.0;
        int w = img.getWidth(), h = img.getHeight();
        int gridW = Math.min(144, w);
        int gridH = Math.min(144, h);
        double[][] lum = new double[gridH][gridW];
        for (int gy = 0; gy < gridH; gy++) {
            int sy = (int) ((long) gy * (h - 1) / Math.max(1, gridH - 1));
            for (int gx = 0; gx < gridW; gx++) {
                int sx = (int) ((long) gx * (w - 1) / Math.max(1, gridW - 1));
                lum[gy][gx] = lumaOf(img.getRGB(sx, sy));
            }
        }
        double sum = 0.0;
        int cnt = 0;
        for (int y = 1; y < gridH - 1; y++) {
            for (int x = 1; x < gridW - 1; x++) {
                double lap = Math.abs(4.0 * lum[y][x] - lum[y - 1][x] - lum[y + 1][x] - lum[y][x - 1] - lum[y][x + 1]);
                sum += lap;
                cnt++;
            }
        }
        return cnt > 0 ? sum / cnt : 0.0;
    }

    public static FrameQuality assessFrameQuality(Path imgPath) {
        if (imgPath == null || !Files.isRegularFile(imgPath)) {
            return new FrameQuality(0.0, 0.0, true, true, "missing");
        }
        try {
            BufferedImage img = ImageIO.read(imgPath.toFile());
            double luma = Math.round(estimateMeanLuma(img) * 10.0) / 10.0;
            double sharp = Math.round(estimateSharpness(img) * 10.0) / 10.0;
            boolean dark = luma < 18.0;
            boolean blur = sharp < 5.5;
            String label = dark && blur ? "Tối & nhòe"
                    : (dark ? "Frame tối" : (blur ? "Frame hơi nhòe" : "Sắc nét"));
            return new FrameQuality(luma, sharp, dark, blur, label);
        } catch (Exception ignored) {
            return new FrameQuality(0.0, 0.0, true, true, "error");
        }
    }

    private static double scoreTailFrame(double luma, double sharp, int idx) {
        double lumaPart = luma >= 18.0 ? 50.0 + Math.min(10.0, (luma - 18.0) * 0.2) : luma * 2.5;
        double sharpPart = Math.min(60.0, sharp * 3.0);
        double recencyPenalty = idx * 1.6;
        return lumaPart + sharpPart - recencyPenalty;
    }

    /**
     * Trich xuat frame cuoi sac net va tranh dinh khung den (fade-out) hoac nhòe chuyen dong (whip-pan)
     * bang cach cham diem ket hop do sang (luma) va do net canh (sharpness).
     */
    public static boolean extractCrispLastFrameJpg(String ffmpeg, Path mp4, Path outJpg)
            throws IOException, InterruptedException {
        if (ffmpeg == null || mp4 == null || !Files.isRegularFile(mp4)) return false;
        Files.createDirectories(outJpg.getParent());
        String[] fastOffsets = {"-0.06", "-0.16", "-0.32", "-0.55"};
        Path probeJpg = Files.createTempFile(outJpg.getParent(), "probe_lf_", ".jpg");
        boolean haveBest = false;
        double bestScore = -1e9;
        double bestLuma = 0.0;
        double bestSharp = 0.0;
        try {
            for (int i = 0; i < fastOffsets.length; i++) {
                if (!runSingleFrameExtract(ffmpeg, mp4, fastOffsets[i], probeJpg)) continue;
                FrameQuality q = assessFrameQuality(probeJpg);
                double sc = scoreTailFrame(q.meanLuma(), q.sharpness(), i);
                if (!haveBest || sc > bestScore) {
                    Files.copy(probeJpg, outJpg, StandardCopyOption.REPLACE_EXISTING);
                    haveBest = true;
                    bestScore = sc;
                    bestLuma = q.meanLuma();
                    bestSharp = q.sharpness();
                }
                if (i == 0 && !q.darkWarning() && q.sharpness() >= 10.0) {
                    return true;
                }
            }
            if (!haveBest || bestLuma < 18.0 || bestSharp < 5.5) {
                String[] deeperOffsets = {"-0.85", "-1.25", "-1.75", "-2.20"};
                for (int j = 0; j < deeperOffsets.length; j++) {
                    if (!runSingleFrameExtract(ffmpeg, mp4, deeperOffsets[j], probeJpg)) continue;
                    FrameQuality q = assessFrameQuality(probeJpg);
                    double sc = scoreTailFrame(q.meanLuma(), q.sharpness(), fastOffsets.length + j);
                    if (!haveBest || sc > bestScore + 2.0) {
                        Files.copy(probeJpg, outJpg, StandardCopyOption.REPLACE_EXISTING);
                        haveBest = true;
                        bestScore = sc;
                        bestLuma = q.meanLuma();
                        bestSharp = q.sharpness();
                    }
                    if (bestLuma >= 18.0 && bestSharp >= 8.5) break;
                }
            }
            if (!haveBest && runSingleFrameExtract(ffmpeg, mp4, null, outJpg)) {
                haveBest = true;
            }
        } finally {
            deleteQuietly(probeJpg);
        }
        return haveBest && Files.isRegularFile(outJpg) && Files.size(outJpg) > 0;
    }

    private static boolean runSingleFrameExtract(String ffmpeg, Path mp4, String sseof, Path dstJpg)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");
        if (sseof != null && !sseof.isBlank()) {
            cmd.add("-sseof");
            cmd.add(sseof);
        }
        cmd.addAll(List.of("-i", mp4.toAbsolutePath().toString(), "-update", "1", "-frames:v", "1", "-q:v", "2",
                dstJpg.toAbsolutePath().toString()));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        return p.waitFor() == 0 && Files.isRegularFile(dstJpg) && Files.size(dstJpg) > 0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
