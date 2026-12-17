package com.museportal;

import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

public class ComicStep1DualEngineTest {

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("comic-step1-dual-test");
        HttpServer mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockServer.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        AtomicBoolean geminiAllFail = new AtomicBoolean(false);
        List<String> seenPrompts = new CopyOnWriteArrayList<>();

        // Mock Gemini REST API (/v1beta/models/gemini-2.5-flash:generateContent)
        mockServer.createContext("/v1beta/models/", ex -> {
            String query = ex.getRequestURI().getQuery() != null ? ex.getRequestURI().getQuery() : "";
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seenPrompts.add("GEMINI:" + reqBody);

            if (geminiAllFail.get()) {
                respondJson(ex, 500, Map.of("error", Map.of("message", "Simulated Gemini outage")));
                return;
            }
            if (query.contains("KEY_BAD_429")) {
                respondJson(ex, 429, Map.of("error", Map.of("message", "Quota exceeded 429")));
                return;
            }

            String replyJson;
            if (reqBody.contains("VIẾT LẠI duy nhất 1 trang truyện")) {
                replyJson = LocalJson.stringify(Map.of(
                        "id", "1-02",
                        "part", 1,
                        "layout", "2x2",
                        "refs", List.of("tu_tieu_thu@battle", "phong_cu"),
                        "panels", List.of(
                                "Close-up panel 1 rewritten by Gemini. Speech bubble: \"Đột phá rồi!\"",
                                "Medium shot panel 2 rewritten.",
                                "Reaction close-up panel 3 rewritten.",
                                "Wide shot panel 4 rewritten."
                        )
                ));
            } else if (reqBody.contains("CHỈ lập Story Bible")) {
                replyJson = LocalJson.stringify(Map.of(
                        "title", "TA CÓ BỊ ĐỘNG KỸ",
                        "visualStyle", "Chinese 3D donghua xianxia",
                        "characters", Map.of(
                                "tu_tieu_thu", Map.of(
                                        "name", "Từ Tiểu Thụ",
                                        "appearance", "18yo pale slender boy, black hair",
                                        "looks", Map.of("day", "OUTFIT: faded disciple robe")
                                )
                        ),
                        "locations", Map.of(
                                "phong_cu", Map.of("name", "Phòng cũ", "description", "Dusty dim wooden room with cobwebs")
                        ),
                        "props", Map.of(),
                        "parts", Map.of("1", Map.of("title", "Chương 1", "summary", "Khởi đầu hệ thống bị động")),
                        "beats", List.of(Map.of("part", 1, "beat", "Tỉnh dậy và nhận hệ thống", "pagesHint", "1-01..1-10")),
                        "cover", Map.of("id", "cover", "refs", List.of("tu_tieu_thu@day", "phong_cu"), "p", "Comic book cover vertical 9:16")
                ));
            } else {
                // Redo chunk 1 (1-01..1-05)
                List<Map<String, Object>> pgs = new ArrayList<>();
                for (int pg = 1; pg <= 5; pg++) {
                    pgs.add(Map.of(
                            "id", String.format("1-%02d", pg),
                            "part", 1,
                            "layout", "1-2",
                            "refs", List.of("tu_tieu_thu@battle", "phong_cu"),
                            "panels", List.of(
                                    "Redone panel 1 for page " + pg + ". Speech bubble: \"Bố khỉ!\"",
                                    "Redone panel 2 for page " + pg + ".",
                                    "Redone panel 3 for page " + pg + "."
                            )
                    ));
                }
                replyJson = LocalJson.stringify(Map.of("pages", pgs, "beats", List.of()));
            }

            Map<String, Object> geminiResp = Map.of(
                    "candidates", List.of(Map.of(
                            "content", Map.of("parts", List.of(Map.of("text", replyJson)))
                    ))
            );
            respondJson(ex, 200, geminiResp);
        });

        // Mock Muse Admin Accounts + Muse Chat (/v1/chat/completions)
        mockServer.createContext("/admin/accounts", ex -> respondJson(ex, 200, Map.of(
                "accounts", List.of(Map.of("id", "muse_acc_1", "enabled", true, "status", "ready", "supported_models", List.of("chat")))
        )));
        mockServer.createContext("/v1/chat/completions", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seenPrompts.add("MUSE:" + reqBody);
            int start = reqBody.contains("1-06") && !reqBody.contains("1-01, 1-02") ? 6 : 1;
            int end = start == 1 ? 5 : 10;
            List<Map<String, Object>> pgs = new ArrayList<>();
            for (int pg = start; pg <= end; pg++) {
                pgs.add(Map.of(
                        "id", String.format("1-%02d", pg),
                        "part", 1,
                        "layout", "1-2",
                        "refs", List.of("tu_tieu_thu@battle", "phong_cu"),
                        "panels", List.of(
                                "Muse panel 1 page " + pg + ". Speech bubble: \"Lời thoại gốc " + pg + "\"",
                                "Muse panel 2 page " + pg + ".",
                                "Muse panel 3 page " + pg + "."
                        )
                ));
            }
            String content = LocalJson.stringify(Map.of("pages", pgs, "beats", List.of()));
            respondJson(ex, 200, Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", content)))
            ));
        });
        mockServer.start();

        try {
            PortalConfig cfg = PortalConfig.load();
            cfg.setPythonBaseUrl(baseUrl);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            GoogleFlowAccountService gf = new GoogleFlowAccountService(tmp.resolve("gf.json"));
            gf.addGeminiKey(Map.of("label", "Key1Bad", "api_key", "KEY_BAD_429", "default_model", "veo-3.1-fast-generate-preview"));
            gf.addGeminiKey(Map.of("label", "Key2Good", "api_key", "KEY_GOOD_200", "default_model", "veo-3.1-fast-generate-preview"));

            ComicStudioService svc = new ComicStudioService(cfg, http, null, tmp.resolve("comics"), () -> "");
            svc.setGoogleVideoServices(gf, null);
            svc.setGeminiApiBaseUrl(baseUrl);

            // 1. Start script job with pauseAfterBible=true & 10 pages (2 balanced chunks: 5+5)
            StringBuilder story = new StringBuilder();
            for (int i = 1; i <= 14; i++) {
                story.append("Đoạn ").append(i).append(": Từ Tiểu Thụ khám phá chiếc đĩa quay màu đen trong phòng cũ. ");
                if (i % 2 == 0) story.append("\n\n");
            }
            Map<String, Object> startRes = svc.startScriptJob(Map.of(
                    "mode", "idea",
                    "title", "Ta Có Bị Động Kỹ",
                    "storyInput", story.toString(),
                    "pagesPerPart", 10,
                    "fidelity", "faithful",
                    "pauseAfterBible", true
            ));
            String pid = String.valueOf(startRes.get("projectId"));
            Map<String, Object> job1 = (Map<String, Object>) startRes.get("job");
            waitJobDone(svc, String.valueOf(job1.get("id")));

            Map<String, Object> projAfterBible = svc.getProject(pid);
            Map<String, Object> comic1 = (Map<String, Object>) projAfterBible.get("comic");
            Map<String, Object> plan1 = (Map<String, Object>) comic1.get("scriptPlan");
            assertEquals("awaiting_bible", plan1.get("status"), "Should pause at awaiting_bible");
            assertEquals(true, plan1.get("bibleDone"), "Bible should be marked done");
            assertTrue(String.valueOf(plan1.get("bibleEngineUsed")).contains("Key2Good"),
                    "Should rotate past Key1Bad (429) to Key2Good: " + plan1.get("bibleEngineUsed"));
            System.out.println("  [OK] 1. Dual-Engine Gemini 429 rotation + pauseAfterBible=awaiting_bible");

            // 2. Edit Story Bible in Step 1 (add @battle look + black_wheel prop)
            Map<String, Object> chars = new java.util.LinkedHashMap<>((Map<String, Object>) comic1.get("characters"));
            Map<String, Object> ttt = new java.util.LinkedHashMap<>((Map<String, Object>) chars.get("tu_tieu_thu"));
            Map<String, Object> looks = new java.util.LinkedHashMap<>((Map<String, Object>) ttt.get("looks"));
            looks.put("battle", "OUTFIT: dark combat robe with glowing sword aura");
            ttt.put("looks", looks);
            chars.put("tu_tieu_thu", ttt);
            Map<String, Object> props = Map.of("black_wheel", Map.of("name", "Đĩa quay màu đen", "description", "Black roulette wheel with red and gold zones"));

            svc.updateStoryBible(pid, Map.of("characters", chars, "props", props));
            Map<String, Object> comicEdited = (Map<String, Object>) svc.getProject(pid).get("comic");
            assertTrue(((Map<String, Object>) comicEdited.get("props")).containsKey("black_wheel"), "Edited prop persisted");
            System.out.println("  [OK] 2. updateStoryBible persisted new look + prop");

            // 3. Force Gemini outage -> Resume after Bible approval -> falls back to Muse Chat cleanly!
            geminiAllFail.set(true);
            seenPrompts.clear();
            Map<String, Object> resumeRes = svc.resumeScriptJob(pid, Map.of("approveBible", true));
            Map<String, Object> job2 = (Map<String, Object>) resumeRes.get("job");
            waitJobDone(svc, String.valueOf(job2.get("id")));

            Map<String, Object> comic2 = (Map<String, Object>) svc.getProject(pid).get("comic");
            Map<String, Object> plan2 = (Map<String, Object>) comic2.get("scriptPlan");
            assertEquals("completed", plan2.get("status"), "All chunks completed via Muse fallback");
            List<Map<String, Object>> pages2 = (List<Map<String, Object>>) comic2.get("pages");
            assertEquals(11, pages2.size(), "Cover + 10 story pages");
            List<Map<String, Object>> chunks2 = (List<Map<String, Object>>) plan2.get("chunks");
            assertTrue(String.valueOf(chunks2.get(0).get("accountUsed")).startsWith("Muse"),
                    "Chunk 1 fell back to Muse: " + chunks2.get(0).get("accountUsed"));
            assertTrue(seenPrompts.stream().anyMatch(s -> s.startsWith("MUSE:") && s.contains("black_wheel") && s.contains("battle")),
                    "Muse chunk prompt received edited Story Bible (@battle + black_wheel)");
            System.out.println("  [OK] 3. Gemini 500 -> Muse Chat fallback + edited Bible injected into Stage 2");

            // 4. Redo ONLY chunk 1 (p1_c1) with custom note via Gemini!
            geminiAllFail.set(false);
            seenPrompts.clear();
            Map<String, Object> redoRes = svc.redoScriptChunk(pid, Map.of(
                    "chunkId", "p1_c1",
                    "note", "Giữ nguyên thoại Bố khỉ ở lô 1"
            ));
            Map<String, Object> job3 = (Map<String, Object>) redoRes.get("job");
            waitJobDone(svc, String.valueOf(job3.get("id")));

            Map<String, Object> comic3 = (Map<String, Object>) svc.getProject(pid).get("comic");
            List<Map<String, Object>> pages3 = (List<Map<String, Object>>) comic3.get("pages");
            Map<String, Object> p101 = findPage(pages3, "1-01");
            Map<String, Object> p107 = findPage(pages3, "1-07");
            assertTrue(String.valueOf(p101.get("panels")).contains("Bố khỉ"), "Chunk 1 page 1-01 redone via Gemini");
            assertTrue(String.valueOf(p107.get("panels")).contains("Muse panel 1 page 7"), "Chunk 2 page 1-07 untouched");
            assertTrue(seenPrompts.stream().anyMatch(s -> s.contains("Giữ nguyên thoại Bố khỉ ở lô 1")), "Redo note injected into prompt");
            System.out.println("  [OK] 4. redoScriptChunk updated only p1_c1 (with note) and left p1_c2 untouched");

            // 5. AI Rewrite Single Page (1-02) + undo snapshot returned
            Map<String, Object> rwRes = svc.rewriteScriptPage(pid, Map.of(
                    "pageId", "1-02",
                    "instruction", "Đổi sang 4 khung 2x2 cận cảnh"
            ));
            assertEquals(true, rwRes.get("ok"), "rewriteScriptPage ok");
            assertTrue(String.valueOf(rwRes.get("engineUsed")).contains("Gemini"), "rewrite used Gemini");
            Map<String, Object> prevPage = (Map<String, Object>) rwRes.get("previousPage");
            Map<String, Object> newPage = (Map<String, Object>) rwRes.get("page");
            assertEquals("1-2", prevPage.get("layout"), "Previous page snapshot preserved old layout");
            assertEquals("2x2", newPage.get("layout"), "Rewritten page applied 2x2 layout");
            assertEquals(4, ((List<?>) newPage.get("panels")).size(), "Rewritten 2x2 page has 4 panels");
            System.out.println("  [OK] 5. rewriteScriptPage updated 1-02 + returned previousPage undo snapshot");

            System.out.println("ALL COMIC STEP 1 DUAL-ENGINE TESTS PASSED!");
        } finally {
            mockServer.stop(0);
            try (var walk = Files.walk(tmp)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> findPage(List<Map<String, Object>> pages, String id) {
        for (Map<String, Object> p : pages) {
            if (id.equals(p.get("id"))) return p;
        }
        throw new AssertionError("Missing page " + id);
    }

    @SuppressWarnings("unchecked")
    private static void waitJobDone(ComicStudioService svc, String jobId) throws Exception {
        for (int i = 0; i < 80; i++) {
            Map<String, Object> st = svc.getJobStatus(jobId);
            Map<String, Object> job = (Map<String, Object>) st.get("job");
            String status = String.valueOf(job.get("status"));
            if (!"queued".equals(status) && !"running".equals(status)) {
                if (!"completed".equals(status)) {
                    throw new AssertionError("Job " + jobId + " ended with status=" + status + " err=" + job.get("stopReason"));
                }
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for job " + jobId);
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange ex, int status, Object body) throws java.io.IOException {
        byte[] bytes = LocalJson.stringify(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("FAIL: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }
}
