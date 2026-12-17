package com.museportal;

import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public final class ImageStudioTest {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        // 1. Prompt composition (style + strict clean textless + negative)
        String p1 = ImageStudioService.composeImagePrompt(
                "A cozy Hanoi coffee shop in autumn morning light",
                "35mm cinematic lens",
                "blurry, extra fingers",
                true
        );
        assertTrue(p1.contains("Style: 35mm cinematic lens"), "Missing style addon: " + p1);
        assertTrue(p1.contains("[STRICT CLEAN IMAGE]: No on-screen text, no watermark"), "Missing strict clean image");
        assertTrue(p1.contains("[AVOID / NEGATIVE]: blurry, extra fingers"), "Missing negative prompt");

        String p2 = ImageStudioService.composeImagePrompt("Simple portrait", "", "", false);
        assertEq("Simple portrait", p2, "Plain prompt should stay untouched when flags off");

        Path tmp = Files.createTempDirectory("img_studio_test_");
        try {
            PortalConfig cfg = PortalConfig.load();
            ImageStudioService svc = new ImageStudioService(cfg, HttpClient.newHttpClient(), tmp);

            // 2. Persistent History CRUD (batch append, order, reload, delete single, clear)
            Map<String, Object> itemA = new LinkedHashMap<>();
            itemA.put("url", "/v1/media/a.png");
            itemA.put("prompt", "Mèo cam trên bậu cửa");
            itemA.put("aspectRatio", "16:9");
            itemA.put("accountLabel", "Muse #1");
            itemA.put("shieldSummary", "Shield 6/6 · US");
            itemA.put("chatDeleted", true);

            Map<String, Object> itemB = new LinkedHashMap<>();
            itemB.put("url", "/v1/media/b.png");
            itemB.put("prompt", "Rồng lửa tiên hiệp 3D");
            itemB.put("aspectRatio", "9:16");
            itemB.put("accountLabel", "Muse #2");
            itemB.put("chatDeleted", true);

            Map<String, Object> appRes = svc.appendHistory(Map.of("items", List.of(itemA, itemB)));
            assertEq(true, appRes.get("ok"), "append ok");
            assertEq(2, ((Number) appRes.get("total")).intValue(), "total after batch append");
            List<Map<String, Object>> added = (List<Map<String, Object>>) appRes.get("added");
            String idA = LocalJson.getString(added.get(0), "id", "");
            assertTrue(idA.startsWith("img_"), "expected img_ prefix id: " + idA);

            // Reload from disk in fresh instance
            ImageStudioService svc2 = new ImageStudioService(cfg, HttpClient.newHttpClient(), tmp);
            Map<String, Object> listed = svc2.listHistory();
            List<Map<String, Object>> items = (List<Map<String, Object>>) listed.get("items");
            assertEq(2, items.size(), "reloaded items size");
            assertEq("/v1/media/a.png", items.get(0).get("url"), "first item preserved order");
            assertEq(true, items.get(0).get("chatDeleted"), "chatDeleted persisted");

            // Delete single
            svc2.deleteHistoryItem(idA);
            assertEq(1, ((List<?>) svc2.listHistory().get("items")).size(), "1 item left after delete");

            // Clear all
            svc2.clearHistory();
            assertEq(0, ((List<?>) svc2.listHistory().get("items")).size(), "0 items after clear");

            // 3. Batch ZIP download with valid PNG & JPEG data URLs
            byte[] fakePng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};
            byte[] fakeJpg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 5, 6, 7, 8};
            String pngUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(fakePng);
            String jpgUrl = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(fakeJpg);

            byte[] zipBytes = svc.buildImagesZip(List.of(pngUrl, jpgUrl), "my_batch");
            assertTrue(zipBytes.length > 40, "ZIP must be non-empty");

            List<String> entryNames = new ArrayList<>();
            Map<String, byte[]> entryData = new LinkedHashMap<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    entryNames.add(ze.getName());
                    entryData.put(ze.getName(), zis.readAllBytes());
                }
            }
            assertEq(List.of("my_batch_01.png", "my_batch_02.jpg"), entryNames, "ZIP entry names");
            assertTrue(java.util.Arrays.equals(fakePng, entryData.get("my_batch_01.png")), "PNG bytes exact match");
            assertTrue(java.util.Arrays.equals(fakeJpg, entryData.get("my_batch_02.jpg")), "JPG bytes exact match");

            System.out.println("IMAGE_STUDIO_TEST_PASSED");
        } finally {
            deleteRecursive(tmp);
        }
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " — expected: " + expected + ", actual: " + actual);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void deleteRecursive(Path p) {
        if (p == null || !Files.exists(p)) return;
        try (var s = Files.walk(p)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(f -> {
                try { Files.deleteIfExists(f); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
