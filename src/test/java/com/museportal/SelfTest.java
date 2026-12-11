package com.museportal;

import java.util.List;
import java.util.Map;

/**
 * Kiem thu nhanh LocalJson va PortalConfig khong can thu vien ngoai.
 */
public final class SelfTest {
    public static void main(String[] args) throws Exception {
        // 1. Test JSON parse & stringify
        String sample = "{\"ok\":true,\"count\":3,\"text\":\"Xin chào Việt Nam\\nDòng 2\",\"items\":[1,2,\"ba\"]}";
        Map<String, Object> parsed = LocalJson.parseObject(sample);
        if (!Boolean.TRUE.equals(parsed.get("ok"))) {
            throw new AssertionError("Expected ok=true");
        }
        if (!Integer.valueOf(3).equals(parsed.get("count"))) {
            throw new AssertionError("Expected count=3");
        }
        String text = LocalJson.getString(parsed, "text", "");
        if (!text.contains("Xin chào Việt Nam\nDòng 2")) {
            throw new AssertionError("Unexpected text: " + text);
        }
        @SuppressWarnings("unchecked")
        List<Object> items = (List<Object>) parsed.get("items");
        if (items.size() != 3 || !"ba".equals(items.get(2))) {
            throw new AssertionError("Unexpected items: " + items);
        }

        String serialized = LocalJson.stringify(parsed);
        Map<String, Object> roundTrip = LocalJson.parseObject(serialized);
        if (!"ba".equals(((List<?>) roundTrip.get("items")).get(2))) {
            throw new AssertionError("Round-trip failed");
        }

        // 2. Test PortalConfig defaults
        PortalConfig cfg = PortalConfig.load();
        if (cfg.getPort() <= 0 || cfg.getPythonPort() <= 0) {
            throw new AssertionError("Invalid port configuration");
        }

        // 3. Test CharacterVaultService normalizeTag & upsert/list/delete in temp dir
        if (!"@tam".equals(CharacterVaultService.normalizeTag("Tâm"))) {
            throw new AssertionError("Tag normalization failed");
        }
        java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("char-vault-test");
        CharacterVaultService vault = new CharacterVaultService(tempDir);
        var saved = vault.upsert(Map.of(
                "name", "Tâm",
                "tag", "@tam",
                "category", "Nhân vật",
                "group", "Phim ngắn",
                "description", "Tâm 32 tuổi"
        ));
        if (!Boolean.TRUE.equals(saved.get("ok"))) {
            throw new AssertionError("Character upsert failed");
        }
        var listed = vault.list("Phim ngắn", "", "@tam");
        if (!Integer.valueOf(1).equals(listed.get("total"))) {
            throw new AssertionError("Expected 1 character in vault");
        }

        // 4. Test ScriptStudioService SRT generation
        ScriptStudioService studio = new ScriptStudioService(cfg, null, vault);
        String srt = studio.generateSrt(Map.of(
                "scenes", List.of(Map.of("subtitle", "Xin chào Sài Gòn"))
        ));
        if (!srt.contains("00:00:00,000 --> 00:00:10,000") || !srt.contains("Xin chào Sài Gòn")) {
            throw new AssertionError("SRT generation failed: " + srt);
        }

        System.out.println("ALL_SELF_TESTS_PASSED");
    }
}
