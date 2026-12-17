package com.museportal;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

public final class RefMediaCompactTest {
    public static void main(String[] args) throws Exception {
        Path tmpDir = Files.createTempDirectory("ref_compact_test_");
        try {
            // 1. Large structured 1600x2400 PNG (> 260 KB) -> must compact to <=1280 JPEG under budget
            Path bigPng = tmpDir.resolve("big_sheet.png");
            BufferedImage big = new BufferedImage(1600, 2400, BufferedImage.TYPE_INT_ARGB);
            int[] pixels = new int[1600 * 2400];
            for (int y = 0; y < 2400; y++) {
                for (int x = 0; x < 1600; x++) {
                    int r = (x * 255 / 1600) ^ ((x / 17) * 9);
                    int g = (y * 255 / 2400) ^ ((y / 19) * 7);
                    int b = ((x + y) / 13) & 0xFF;
                    pixels[y * 1600 + x] = 0xFF000000 | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | b;
                }
            }
            big.setRGB(0, 0, 1600, 2400, pixels, 0, 1600);
            ImageIO.write(big, "png", bigPng.toFile());
            long origLen = Files.size(bigPng);
            if (origLen <= 260_000L) {
                throw new AssertionError("Expected big PNG > 260KB, got " + origLen);
            }

            String bigUrl = ComicRenderer.encodeCompactRefDataUrl(bigPng, 1280, 260_000L);
            if (!bigUrl.startsWith("data:image/jpeg;base64,")) {
                throw new AssertionError("Expected JPEG data URL for oversized PNG, got prefix: " + bigUrl.substring(0, Math.min(40, bigUrl.length())));
            }
            byte[] decodedJpg = Base64.getDecoder().decode(bigUrl.substring("data:image/jpeg;base64,".length()));
            if (decodedJpg.length >= origLen) {
                throw new AssertionError("Expected compacted bytes < original (" + decodedJpg.length + " vs " + origLen + ")");
            }
            BufferedImage decodedImg = ImageIO.read(new ByteArrayInputStream(decodedJpg));
            if (decodedImg == null || decodedImg.getWidth() > 1280 || decodedImg.getHeight() > 1280) {
                throw new AssertionError("Expected dimensions <= 1280, got "
                        + (decodedImg == null ? "null" : decodedImg.getWidth() + "x" + decodedImg.getHeight()));
            }

            // 2. Small PNG (< 260 KB) -> must pass through unmodified
            Path smallPng = tmpDir.resolve("small_icon.png");
            BufferedImage small = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
            ImageIO.write(small, "png", smallPng.toFile());
            byte[] smallOrig = Files.readAllBytes(smallPng);
            String smallUrl = ComicRenderer.encodeCompactRefDataUrl(smallPng, 1280, 260_000L);
            String expectedSmall = "data:image/png;base64," + Base64.getEncoder().encodeToString(smallOrig);
            if (!expectedSmall.equals(smallUrl)) {
                throw new AssertionError("Expected small PNG untouched");
            }
            System.out.println("REF_MEDIA_COMPACT_TESTS_PASSED orig=" + origLen + " compacted=" + decodedJpg.length);
        } finally {
            try {
                Files.walk(tmpDir)
                        .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                        .forEach(p -> {
                            try {
                                Files.deleteIfExists(p);
                            } catch (Exception ignored) {
                            }
                        });
            } catch (Exception ignored) {
            }
        }
    }
}
