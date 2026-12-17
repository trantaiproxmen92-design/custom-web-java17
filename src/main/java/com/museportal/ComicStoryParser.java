package com.museportal;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Pure-Java parser cho truyen dai / chuong chu Buoc 1 Truyen Tranh AI:
 * - Doc .txt, .md va .docx (ZipInputStream + word/document.xml, khong can thu vien ngoai).
 * - Tu dong nhan dien moc Chuong (Chuong 1, Chapter 1, Hoi 1, Phan 1...).
 * - Uoc tinh so trang tu dong theo do dai van ban (~175 tu/trang, [4..40] trang/phan).
 * - Chia van ban thanh cac lo can doi (<= 6 trang/lo) theo ranh gioi doan van khong bo sot chu.
 */
public final class ComicStoryParser {
    public static final int WORDS_PER_PAGE_TARGET = 175;
    public static final int MIN_PAGES_PER_PART = 4;
    public static final int MAX_PAGES_PER_PART = 40;
    public static final int DEFAULT_MAX_PAGES_PER_CHUNK = 6;
    public static final int FAITHFUL_AUTO_CHAR_THRESHOLD = 600;

    // Khop cac tieu de chuong pho bien: "Chuong 1: ...", "Chapter 2 - ...", "Hoi 3 ...", "Quyen 1 - Chuong 2: ..."
    private static final Pattern CHAPTER_HEADING_PATTERN = Pattern.compile(
            "^\\s*[#*\\-=\\s]*"
                    + "(?:(?:Quyển|Quyen|Book|Vol\\.?|Volume)\\s+[\\p{L}\\d]+\\s*[:\\-–—.,]?\\s*)?"
                    + "(?:Chương|Chuong|Chapter|Hồi|Hoi|Tập|Tap|Phần|Phan|Episode|Ep\\.?)\\s+"
                    + "(?:\\d+|[IVXLCDMivxlcdm]+)"
                    + "(?:\\s*[:\\-–—.\\s].*)?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    public record DetectedChapter(
            int index,
            String title,
            String content,
            int wordCount,
            int charCount,
            int estimatedPages
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", index);
            m.put("title", title);
            m.put("content", content);
            m.put("wordCount", wordCount);
            m.put("charCount", charCount);
            m.put("estimatedPages", estimatedPages);
            m.put("preview", content.length() > 140 ? content.substring(0, 140).replace('\n', ' ') + "..." : content.replace('\n', ' '));
            return m;
        }
    }

    public record ParseResult(
            String fullText,
            String suggestedTitle,
            int wordCount,
            int charCount,
            int estimatedPages,
            boolean hasChapterMarkers,
            String recommendedFidelity,
            List<DetectedChapter> chapters
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", true);
            m.put("text", fullText);
            m.put("suggestedTitle", suggestedTitle);
            m.put("wordCount", wordCount);
            m.put("charCount", charCount);
            m.put("estimatedPages", estimatedPages);
            m.put("hasChapterMarkers", hasChapterMarkers);
            m.put("recommendedFidelity", recommendedFidelity);
            List<Map<String, Object>> chList = new ArrayList<>();
            for (DetectedChapter ch : chapters) chList.add(ch.toMap());
            m.put("chapters", chList);
            return m;
        }
    }

    public record TextChunk(
            int chunkIndex,
            int startPage,
            int endPage,
            int pageCount,
            String sourceSlice
    ) {}

    private ComicStoryParser() {}

    public static String extractTextFromFile(String fileName, byte[] fileBytes) throws IOException {
        if (fileBytes == null || fileBytes.length == 0) {
            return "";
        }
        String lower = fileName != null ? fileName.trim().toLowerCase(Locale.ROOT) : "";
        boolean looksZip = fileBytes.length >= 4
                && fileBytes[0] == 'P' && fileBytes[1] == 'K' && fileBytes[2] == 3 && fileBytes[3] == 4;
        if (lower.endsWith(".docx") || looksZip) {
            return normalizeText(extractDocxText(fileBytes));
        }
        String raw = new String(fileBytes, StandardCharsets.UTF_8);
        return normalizeText(raw);
    }

    private static String extractDocxText(byte[] docxBytes) throws IOException {
        byte[] docXml = null;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(docxBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if ("word/document.xml".equalsIgnoreCase(entry.getName())) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = zis.read(buf)) > 0) {
                        baos.write(buf, 0, r);
                    }
                    docXml = baos.toByteArray();
                    break;
                }
            }
        }
        if (docXml == null || docXml.length == 0) {
            throw new IOException("File .docx không hợp lệ (không tìm thấy word/document.xml).");
        }
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            try {
                dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
                dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            } catch (Exception ignored) {
            }
            DocumentBuilder builder = dbf.newDocumentBuilder();
            Document doc = builder.parse(new ByteArrayInputStream(docXml));
            NodeList paragraphs = doc.getElementsByTagNameNS("*", "p");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < paragraphs.getLength(); i++) {
                Node p = paragraphs.item(i);
                StringBuilder pText = new StringBuilder();
                collectDocxNodeText(p, pText);
                String line = pText.toString().stripTrailing();
                if (!line.isBlank()) {
                    if (out.length() > 0) out.append("\n\n");
                    out.append(line.trim());
                }
            }
            return out.toString();
        } catch (Exception e) {
            throw new IOException("Lỗi đọc nội dung XML trong file .docx: " + e.getMessage(), e);
        }
    }

    private static void collectDocxNodeText(Node node, StringBuilder out) {
        if (node == null) return;
        if (node.getNodeType() == Node.ELEMENT_NODE) {
            Element el = (Element) node;
            String local = el.getLocalName() != null ? el.getLocalName() : el.getTagName();
            if ("t".equals(local)) {
                String txt = el.getTextContent();
                if (txt != null) out.append(txt);
                return;
            }
            if ("tab".equals(local)) {
                out.append(" ");
                return;
            }
            if ("br".equals(local) || "cr".equals(local)) {
                out.append("\n");
                return;
            }
        }
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            collectDocxNodeText(children.item(i), out);
        }
    }

    public static String normalizeText(String raw) {
        if (raw == null) return "";
        String s = raw;
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        s = s.replace("\r\n", "\n").replace("\r", "\n");
        s = s.replaceAll("[ \\t]+\\n", "\n");
        s = s.replaceAll("\\n{3,}", "\n\n");
        return s.trim();
    }

    public static int countWords(String text) {
        if (text == null || text.isBlank()) return 0;
        String[] parts = text.trim().split("\\s+");
        int count = 0;
        for (String p : parts) {
            if (!p.isEmpty()) count++;
        }
        return count;
    }

    public static int estimatePagesForText(String text) {
        int words = countWords(text);
        if (words <= 0) return 8;
        int est = (int) Math.round((double) words / (double) WORDS_PER_PAGE_TARGET);
        return Math.max(MIN_PAGES_PER_PART, Math.min(MAX_PAGES_PER_PART, est));
    }

    public static String recommendedFidelity(String text) {
        if (text != null && text.trim().length() > FAITHFUL_AUTO_CHAR_THRESHOLD) {
            return "faithful";
        }
        return "idea";
    }

    public static boolean isChapterHeadingLine(String line) {
        if (line == null) return false;
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.length() > 120) return false;
        // Bo qua cau thoai bat dau bang dau gach/ngoac kep (vd: "- Chuong 1 ta da doc...")
        if (trimmed.startsWith("\"") || trimmed.startsWith("“") || trimmed.startsWith("- ")) return false;
        Matcher m = CHAPTER_HEADING_PATTERN.matcher(trimmed);
        return m.matches();
    }

    public static ParseResult analyzeStoryText(String rawText, String fallbackTitle) {
        String text = normalizeText(rawText);
        int words = countWords(text);
        int chars = text.length();
        int estPages = estimatePagesForText(text);
        String fidelity = recommendedFidelity(text);

        if (text.isEmpty()) {
            return new ParseResult("", fallbackTitle != null ? fallbackTitle : "", 0, 0, 8, false, "idea", List.of());
        }

        String[] lines = text.split("\n");
        List<Integer> headingLineIndices = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (isChapterHeadingLine(lines[i])) {
                headingLineIndices.add(i);
            }
        }

        String suggestedTitle = fallbackTitle != null ? fallbackTitle.trim() : "";
        List<DetectedChapter> chapters = new ArrayList<>();
        boolean hasMarkers = !headingLineIndices.isEmpty();

        if (!hasMarkers) {
            String firstLine = lines[0].trim();
            if (suggestedTitle.isEmpty() && firstLine.length() >= 3 && firstLine.length() <= 68 && !firstLine.endsWith(".")) {
                suggestedTitle = stripDecorators(firstLine);
            }
            chapters.add(new DetectedChapter(
                    1,
                    suggestedTitle.isEmpty() ? "Phần 1" : suggestedTitle,
                    text,
                    words,
                    chars,
                    estPages
            ));
            return new ParseResult(text, suggestedTitle, words, chars, estPages, false, fidelity, chapters);
        }

        // Xu ly phan mo dau truoc Chuong 1 (neu ngan -> lay lam ten truyen; neu dai >= 120 ky tu -> them thanh chuong Mo dau)
        int firstHead = headingLineIndices.get(0);
        if (firstHead > 0) {
            StringBuilder pre = new StringBuilder();
            for (int i = 0; i < firstHead; i++) {
                if (pre.length() > 0) pre.append("\n");
                pre.append(lines[i]);
            }
            String preText = normalizeText(pre.toString());
            if (!preText.isEmpty()) {
                if (preText.length() < 120) {
                    if (suggestedTitle.isEmpty()) {
                        String firstPreLine = preText.split("\n")[0].trim();
                        suggestedTitle = stripDecorators(firstPreLine);
                    }
                } else {
                    chapters.add(new DetectedChapter(
                            chapters.size() + 1,
                            "Mở đầu",
                            preText,
                            countWords(preText),
                            preText.length(),
                            estimatePagesForText(preText)
                    ));
                }
            }
        }

        for (int idx = 0; idx < headingLineIndices.size(); idx++) {
            int startLine = headingLineIndices.get(idx);
            int endLine = (idx + 1 < headingLineIndices.size()) ? headingLineIndices.get(idx + 1) : lines.length;
            String heading = stripDecorators(lines[startLine]);
            StringBuilder body = new StringBuilder();
            for (int j = startLine + 1; j < endLine; j++) {
                if (body.length() > 0) body.append("\n");
                body.append(lines[j]);
            }
            String bodyText = normalizeText(body.toString());
            if (bodyText.isEmpty()) {
                bodyText = heading;
            }
            chapters.add(new DetectedChapter(
                    chapters.size() + 1,
                    heading,
                    bodyText,
                    countWords(bodyText),
                    bodyText.length(),
                    estimatePagesForText(bodyText)
            ));
        }

        if (suggestedTitle.isEmpty() && !chapters.isEmpty()) {
            suggestedTitle = chapters.get(0).title();
        }
        return new ParseResult(text, suggestedTitle, words, chars, estPages, true, fidelity, chapters);
    }

    private static String stripDecorators(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        s = s.replaceAll("^[#*\\-=\\s]+", "").replaceAll("[#*\\-=\\s]+$", "").trim();
        return s;
    }

    /**
     * Chia van ban thanh N lo can doi (moi lo <= maxPagesPerChunk trang, mac dinh 6),
     * cat dung ranh gioi doan van (hoac cau neu chi co 1 doan dai) de bao toan 100% nguyen tac.
     */
    public static List<TextChunk> sliceTextIntoChunks(String rawText, int totalPages, int maxPagesPerChunk) {
        String text = normalizeText(rawText);
        int safeTotalPages = Math.max(1, Math.min(MAX_PAGES_PER_PART, totalPages));
        int cap = Math.max(2, Math.min(10, maxPagesPerChunk > 0 ? maxPagesPerChunk : DEFAULT_MAX_PAGES_PER_CHUNK));

        int numChunks = (int) Math.ceil((double) safeTotalPages / (double) cap);
        if (numChunks <= 1) {
            return List.of(new TextChunk(0, 1, safeTotalPages, safeTotalPages, text));
        }

        int basePages = safeTotalPages / numChunks;
        int remPages = safeTotalPages % numChunks;
        int[] pagesPerChunk = new int[numChunks];
        for (int i = 0; i < numChunks; i++) {
            pagesPerChunk[i] = basePages + (i < remPages ? 1 : 0);
        }

        List<String> units = splitIntoOrderedUnits(text, numChunks);
        List<TextChunk> out = new ArrayList<>();
        if (units.isEmpty()) {
            int curPage = 1;
            for (int i = 0; i < numChunks; i++) {
                int endPage = curPage + pagesPerChunk[i] - 1;
                out.add(new TextChunk(i, curPage, endPage, pagesPerChunk[i], text));
                curPage = endPage + 1;
            }
            return out;
        }

        int totalLen = 0;
        for (String u : units) totalLen += u.length();

        int unitIdx = 0;
        int curPage = 1;
        int cumTargetPages = 0;
        int consumedLen = 0;

        for (int c = 0; c < numChunks; c++) {
            int countP = pagesPerChunk[c];
            int endPage = curPage + countP - 1;
            cumTargetPages += countP;
            double targetCumLen = (double) totalLen * ((double) cumTargetPages / (double) safeTotalPages);

            StringBuilder slice = new StringBuilder();
            if (c == numChunks - 1) {
                while (unitIdx < units.size()) {
                    if (slice.length() > 0) slice.append("\n\n");
                    slice.append(units.get(unitIdx++));
                }
            } else {
                int remainingChunksAfter = numChunks - c - 1;
                while (unitIdx < units.size() - remainingChunksAfter) {
                    String u = units.get(unitIdx);
                    if (slice.length() > 0 && consumedLen + u.length() * 0.5 > targetCumLen) {
                        break;
                    }
                    if (slice.length() > 0) slice.append("\n\n");
                    slice.append(u);
                    consumedLen += u.length();
                    unitIdx++;
                    if (consumedLen >= targetCumLen) {
                        break;
                    }
                }
                if (slice.length() == 0 && unitIdx < units.size()) {
                    String u = units.get(unitIdx++);
                    slice.append(u);
                    consumedLen += u.length();
                }
            }
            out.add(new TextChunk(c, curPage, endPage, countP, slice.toString().trim()));
            curPage = endPage + 1;
        }
        return out;
    }

    private static List<String> splitIntoOrderedUnits(String text, int minDesiredUnits) {
        List<String> units = new ArrayList<>();
        if (text == null || text.isBlank()) return units;

        // 1. Uu tien tach theo doan van (\n\n)
        for (String p : text.split("\\n\\n+")) {
            String t = p.trim();
            if (!t.isEmpty()) units.add(t);
        }
        if (units.size() >= minDesiredUnits) return units;

        // 2. Neu it doan qua, tach theo tung dong (\n)
        units.clear();
        for (String l : text.split("\\n+")) {
            String t = l.trim();
            if (!t.isEmpty()) units.add(t);
        }
        if (units.size() >= minDesiredUnits) return units;

        // 3. Neu toan bo la 1 doan lien khong xuong dong, tach theo cau (. ! ? …)
        units.clear();
        String[] sents = text.split("(?<=[.!?…])\\s+");
        for (String s : sents) {
            String t = s.trim();
            if (!t.isEmpty()) units.add(t);
        }
        if (units.size() >= minDesiredUnits) return units;

        // 4. Fallback cuoi cung: cat theo ranh gioi khoang trang
        units.clear();
        int step = Math.max(1, text.length() / Math.max(1, minDesiredUnits));
        int pos = 0;
        for (int i = 0; i < minDesiredUnits && pos < text.length(); i++) {
            int end = (i == minDesiredUnits - 1) ? text.length() : Math.min(text.length(), pos + step);
            if (end < text.length()) {
                int sp = text.indexOf(' ', end);
                if (sp > pos && sp - end < 80) end = sp;
            }
            String chunk = text.substring(pos, end).trim();
            if (!chunk.isEmpty()) units.add(chunk);
            pos = end;
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
        }
        return units;
    }
}
