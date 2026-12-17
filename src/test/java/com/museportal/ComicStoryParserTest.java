package com.museportal;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class ComicStoryParserTest {

    public static void main(String[] args) throws Exception {
        testDocxAndTxtExtraction();
        testChapterDetectionAndFidelity();
        testBalancedChunkingAndParagraphIntegrity();
        testSingleParagraphSentenceSplitting();
        testServiceHelpersAndParseUpload();
        System.out.println("ALL COMIC STORY PARSER TESTS PASSED!");
    }

    private static byte[] buildSampleDocx(String documentXml) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zos.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"></Types>"
                    .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write(documentXml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static void testDocxAndTxtExtraction() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:r><w:t>Chương 1: Khởi đầu &amp; Bí mật</w:t></w:r></w:p>
                    <w:p><w:r><w:t>Từ Tiểu Thụ mở mắt ra.</w:t><w:br/><w:t>- Đáng chết!</w:t></w:r></w:p>
                    <w:p><w:r><w:t>Hệ thống báo:</w:t><w:tab/><w:t>"Điểm bị động +1"</w:t></w:r></w:p>
                  </w:body>
                </w:document>
                """;
        byte[] docx = buildSampleDocx(xml);
        String out = ComicStoryParser.extractTextFromFile("truyen_test.docx", docx);
        assertTrue(out.contains("Chương 1: Khởi đầu & Bí mật"), "DOCX title + entity decode");
        assertTrue(out.contains("Từ Tiểu Thụ mở mắt ra.\n- Đáng chết!"), "DOCX <w:br/> newline");
        assertTrue(out.contains("Hệ thống báo: \"Điểm bị động +1\""), "DOCX <w:tab/> space");

        byte[] bomTxt = ("\uFEFFChương 1: Test BOM\r\n\r\nDòng 2").getBytes(StandardCharsets.UTF_8);
        String txtOut = ComicStoryParser.extractTextFromFile("bom.txt", bomTxt);
        assertTrue(txtOut.startsWith("Chương 1: Test BOM"), "UTF-8 BOM stripped cleanly");
        assertTrue(!txtOut.contains("\r"), "CRLF normalized to LF");
        System.out.println("  [OK] testDocxAndTxtExtraction");
    }

    private static void testChapterDetectionAndFidelity() {
        StringBuilder sb = new StringBuilder();
        sb.append("Chương 1: Đĩa quay màu đen\n\n");
        sb.append("Từ Tiểu Thụ tỉnh dậy trong căn phòng tối phủ đầy mạng nhện và bụi bặm.\n");
        sb.append("- Chương 1 kiểu gì mà khổ thế này! - hắn lẩm bẩm không nên bị tách làm tiêu đề.\n");
        sb.append("Chiếc đĩa quay chia hai vùng vàng và đỏ hiện lên giữa thức hải của hắn.\n\n");
        sb.append("Chương 2 - Thổ Nạp Pháp\n\n");
        sb.append("Kim đồng hồ bất ngờ gãy đôi rơi thẳng vào khu vực màu đỏ rực.\n");
        sb.append("Hệ thống bị động khởi động, hiện ra dòng chữ: Thổ Nạp Pháp (hậu thiên Lv.1).\n");
        sb.append("Hắn tức giận hít một hơi thật sâu, linh khí trong phòng lập tức bạo động dữ dội.\n\n");
        sb.append("Chapter 3: Con muỗi đáng chết\n\n");
        sb.append("Sau khi đột phá tứ cảnh, hắn thấy cánh tay ngứa ngáy liền vung tay đập mạnh.\n");
        sb.append("Một tiếng bốp vang lên, giao diện đỏ chói thông báo: Bị công kích, điểm bị động +1.\n");
        sb.append("Từ Tiểu Thụ đứng hình giữa căn phòng yên ắng, dở khóc dở cười nhìn lòng bàn tay.\n");

        ComicStoryParser.ParseResult parsed = ComicStoryParser.analyzeStoryText(sb.toString(), "Ta Có Một Thân Bị Động Kỹ");
        assertTrue(parsed.hasChapterMarkers(), "Should detect chapter markers");
        assertEquals(3, parsed.chapters().size(), "Should detect exactly 3 chapters (not dialogue line)");
        assertTrue(parsed.chapters().get(0).title().startsWith("Chương 1"), "Ch1 title");
        assertTrue(parsed.chapters().get(0).content().contains("- Chương 1 kiểu gì"), "Dialogue preserved inside Ch1");
        assertTrue(parsed.chapters().get(1).title().startsWith("Chương 2"), "Ch2 title");
        assertTrue(parsed.chapters().get(2).title().startsWith("Chapter 3"), "Ch3 title");
        assertEquals("faithful", parsed.recommendedFidelity(), "Long story (>600 chars) recommends faithful");

        ComicStoryParser.ParseResult shortIdea = ComicStoryParser.analyzeStoryText(
                "Một cậu bé nhặt được chiếc đồng hồ quay ngược 5 phút trước cơn mưa.", "Ý tưởng ngắn");
        assertTrue(!shortIdea.hasChapterMarkers(), "Short idea has no chapter markers");
        assertEquals(1, shortIdea.chapters().size(), "Fallback single chapter");
        assertEquals("idea", shortIdea.recommendedFidelity(), "Short text recommends idea");
        System.out.println("  [OK] testChapterDetectionAndFidelity");
    }

    private static void testBalancedChunkingAndParagraphIntegrity() {
        List<String> origParas = new ArrayList<>();
        for (int i = 1; i <= 24; i++) {
            origParas.add("Đoạn văn số " + i + ": Từ Tiểu Thụ quan sát xung quanh căn phòng cũ kỹ và suy tính bước tiếp theo trong kỳ thi Phong Vân Tranh Bá.");
        }
        String longText = String.join("\n\n", origParas);

        // 24 pages / max 6 -> 4 chunks of 6+6+6+6
        List<ComicStoryParser.TextChunk> c24 = ComicStoryParser.sliceTextIntoChunks(longText, 24, 6);
        assertEquals(4, c24.size(), "24 pages -> 4 chunks");
        assertEquals(1, c24.get(0).startPage(), "c24[0] start");
        assertEquals(6, c24.get(0).endPage(), "c24[0] end");
        assertEquals(19, c24.get(3).startPage(), "c24[3] start");
        assertEquals(24, c24.get(3).endPage(), "c24[3] end");

        // Verify 100% paragraph integrity (zero dropped, zero duplicated)
        List<String> rejoined = new ArrayList<>();
        for (ComicStoryParser.TextChunk tc : c24) {
            for (String p : tc.sourceSlice().split("\\n\\n+")) {
                if (!p.isBlank()) rejoined.add(p.trim());
            }
        }
        assertEquals(origParas.size(), rejoined.size(), "All 24 paragraphs preserved without loss/duplication");
        for (int i = 0; i < origParas.size(); i++) {
            assertEquals(origParas.get(i), rejoined.get(i), "Paragraph #" + (i + 1) + " exact order match");
        }

        // 14 pages / max 6 -> 3 balanced chunks: 5+5+4 (never 6+6+2)
        List<ComicStoryParser.TextChunk> c14 = ComicStoryParser.sliceTextIntoChunks(longText, 14, 6);
        assertEquals(3, c14.size(), "14 pages -> 3 chunks");
        assertEquals(5, c14.get(0).pageCount(), "14 pages chunk 1 = 5");
        assertEquals(5, c14.get(1).pageCount(), "14 pages chunk 2 = 5");
        assertEquals(4, c14.get(2).pageCount(), "14 pages chunk 3 = 4");
        assertEquals(1, c14.get(0).startPage(), "14p c1 start");
        assertEquals(14, c14.get(2).endPage(), "14p c3 end");

        // 10 pages / max 6 -> 2 balanced chunks: 5+5
        List<ComicStoryParser.TextChunk> c10 = ComicStoryParser.sliceTextIntoChunks(longText, 10, 6);
        assertEquals(2, c10.size(), "10 pages -> 2 chunks");
        assertEquals(5, c10.get(0).pageCount(), "10p c1 = 5");
        assertEquals(5, c10.get(1).pageCount(), "10p c2 = 5");
        System.out.println("  [OK] testBalancedChunkingAndParagraphIntegrity");
    }

    private static void testSingleParagraphSentenceSplitting() {
        StringBuilder onePara = new StringBuilder();
        for (int i = 1; i <= 18; i++) {
            onePara.append("Câu thứ ").append(i).append(" diễn tả một hành động rất rõ ràng của nhân vật chính. ");
        }
        List<ComicStoryParser.TextChunk> chunks = ComicStoryParser.sliceTextIntoChunks(onePara.toString().trim(), 12, 6);
        assertEquals(2, chunks.size(), "12 pages -> 2 chunks");
        assertTrue(chunks.get(0).sourceSlice().contains("Câu thứ 1 "), "Chunk 1 starts at sentence 1");
        assertTrue(chunks.get(1).sourceSlice().contains("Câu thứ 18 "), "Chunk 2 ends at sentence 18");
        assertTrue(!chunks.get(0).sourceSlice().equals(chunks.get(1).sourceSlice()), "Single paragraph split across chunks");
        System.out.println("  [OK] testSingleParagraphSentenceSplitting");
    }

    @SuppressWarnings("unchecked")
    private static void testServiceHelpersAndParseUpload() throws Exception {
        String faithfulDir = ComicStudioService.buildFidelityDirective("faithful", "Vietnamese");
        assertTrue(faithfulDir.contains("100% NGUYÊN TÁC"), "Faithful directive formatted cleanly");
        assertTrue(faithfulDir.contains("Vietnamese"), "Language injected cleanly");

        String ideaDir = ComicStudioService.buildFidelityDirective("idea", "English");
        assertTrue(ideaDir.contains("SÁNG TẠO"), "Idea directive formatted cleanly");

        StringBuilder words1750 = new StringBuilder();
        for (int i = 0; i < 1750; i++) words1750.append("tu").append(i).append(' ');
        assertEquals(10, ComicStudioService.resolveRequestedPagesPerPart("auto", words1750.toString()), "1750 words -> ~10 pages auto");
        assertEquals(24, ComicStudioService.resolveRequestedPagesPerPart(24, words1750.toString()), "Fixed 24 pages");
        assertEquals(40, ComicStudioService.resolveRequestedPagesPerPart(99, words1750.toString()), "Clamp max 40 pages");
        assertEquals(4, ComicStudioService.resolveRequestedPagesPerPart(2, words1750.toString()), "Clamp min 4 pages");

        assertEquals("idea", ComicStudioService.normalizeFidelityMode("", "Ý tưởng ngắn"), "Auto idea on short text");
        assertEquals("faithful", ComicStudioService.normalizeFidelityMode("", words1750.toString()), "Auto faithful on long text");
        assertEquals("faithful", ComicStudioService.normalizeFidelityMode("faithful", "Ngắn"), "Explicit faithful respected");

        // Test parseStoryUpload with base64 DOCX data URL
        Path tmp = Files.createTempDirectory("comic-story-parser-test");
        try {
            ComicStudioService svc = new ComicStudioService(null, null, null, tmp, null);
            String xml = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                      <w:body>
                        <w:p><w:r><w:t>Chương 1: Mở đầu</w:t></w:r></w:p>
                        <w:p><w:r><w:t>Nội dung chương một rất chi tiết.</w:t></w:r></w:p>
                        <w:p><w:r><w:t>Chương 2: Cao trào</w:t></w:r></w:p>
                        <w:p><w:r><w:t>Nội dung chương hai kịch tính.</w:t></w:r></w:p>
                      </w:body>
                    </w:document>
                    """;
            String b64 = "data:application/vnd.openxmlformats-officedocument.wordprocessingml.document;base64,"
                    + Base64.getEncoder().encodeToString(buildSampleDocx(xml));
            Map<String, Object> parsed = svc.parseStoryUpload(Map.of(
                    "fileName", "tien_hiep.docx",
                    "fileBase64", b64
            ));
            assertEquals(true, parsed.get("hasChapterMarkers"), "Upload DOCX detects chapters");
            List<Map<String, Object>> chs = (List<Map<String, Object>>) parsed.get("chapters");
            assertEquals(2, chs.size(), "Upload DOCX returns 2 chapters");
            assertTrue(String.valueOf(parsed.get("text")).contains("Nội dung chương hai"), "Upload DOCX returns full text");
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
        System.out.println("  [OK] testServiceHelpersAndParseUpload");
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
