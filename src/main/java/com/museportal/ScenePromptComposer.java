package com.museportal;

import java.util.List;
import java.util.Locale;

/**
 * Bo ghep prompt canh theo cong thuc 4 phan + 4 ky thuat noi canh (Transition):
 * [Khoa nhan vat & Boi canh] + [Hanh dong tiep noi] + [Chuyen dong may quay] + [Anh sang & Phong cach].
 */
public final class ScenePromptComposer {
    private ScenePromptComposer() {}

    public static final String AUTO = "auto";
    public static final String NONE = "none";
    public static final String MATCH_CUT = "match_cut";
    public static final String WHIP_PAN = "whip_pan";
    public static final String OBJECT_WIPE = "object_wipe";
    public static final String PUSH_PULL = "push_pull";

    private static final List<String> REAL = List.of(MATCH_CUT, WHIP_PAN, OBJECT_WIPE, PUSH_PULL);
    private static final List<String> VARIED = List.of(WHIP_PAN, OBJECT_WIPE, PUSH_PULL);

    /** Chuan hoa gia tri ky thuat tu UI/AI ve 1 trong: auto, none, match_cut, whip_pan, object_wipe, push_pull. */
    public static String normalize(String raw) {
        if (raw == null) return AUTO;
        String s = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        if (s.isEmpty() || AUTO.equals(s)) return AUTO;
        if (NONE.equals(s) || "off".equals(s) || "khong".equals(s)) return NONE;
        if (s.startsWith("match")) return MATCH_CUT;
        if (s.startsWith("whip")) return WHIP_PAN;
        if (s.startsWith("object") || s.contains("wipe")) return OBJECT_WIPE;
        if (s.startsWith("push") || s.contains("pull")) return PUSH_PULL;
        return AUTO;
    }

    /**
     * Chon ky thuat thuc te cho cap canh (K -> K+1).
     * Cung mach hanh dong (next noi tiep) -> Match Cut; doi goc/boi canh -> xoay Whip Pan / Object Wipe / Push-Pull.
     * Khi canh sau noi Start Frame (nextContinuesPrevious=true), tranh whip_pan/object_wipe de frame cuoi sac net.
     */
    public static String resolve(String requested, boolean nextContinuesPrevious, int pairIndex) {
        String t = normalize(requested);
        if (NONE.equals(t)) return NONE;
        if (nextContinuesPrevious) {
            if (PUSH_PULL.equals(t) || MATCH_CUT.equals(t)) return t;
            return MATCH_CUT;
        }
        if (REAL.contains(t)) return t;
        return VARIED.get(Math.floorMod(pairIndex, VARIED.size()));
    }

    /** Tu khoa outro cho canh K. */
    public static String outro(String technique, String focus) {
        String f = (focus == null || focus.isBlank()) ? "the focal subject" : focus.trim();
        return switch (technique) {
            case MATCH_CUT -> "Ending on a crisp, sharp final pose with clear subject visibility, seamless action match.";
            case WHIP_PAN -> "Ending with a fast whip pan to the right with motion blur.";
            case OBJECT_WIPE -> "Ending as a person or object walks closely past the camera obscuring the frame.";
            case PUSH_PULL -> "Ending with an extreme close-up push into " + f + ".";
            default -> "";
        };
    }

    /** Tu khoa intro cho canh K+1. */
    public static String intro(String technique, String focus) {
        String f = (focus == null || focus.isBlank()) ? "the focal subject" : focus.trim();
        return switch (technique) {
            case MATCH_CUT -> "Continuing the motion, seamless action match, immediately following the previous shot.";
            case WHIP_PAN -> "Opening with a whip pan from the left settling on the subject.";
            case OBJECT_WIPE -> "Opening as the obstruction clears the lens to reveal the scene.";
            case PUSH_PULL -> "Opening by pulling back from " + f + " to reveal the new surroundings.";
            default -> "";
        };
    }

    private static String clean(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }

    /** Cat chuoi theo ranh gioi cau/tu sach se, khong bao gio cat cut giua tu. */
    public static String truncateAtWordBoundary(String raw, int maxChars) {
        String s = clean(raw);
        if (maxChars <= 0 || s.length() <= maxChars) return s;
        String slice = s.substring(0, maxChars);
        int minKeep = Math.max(20, (int) (maxChars * 0.60));
        int cut = Math.max(
                Math.max(slice.lastIndexOf(". "), slice.lastIndexOf("; ")),
                Math.max(slice.lastIndexOf(", "), slice.lastIndexOf(' '))
        );
        if (cut >= minKeep) {
            slice = slice.substring(0, cut);
        }
        return slice.replaceAll("[,;:\\-\\s]+$", "").trim();
    }

    private static void add(StringBuilder sb, String part) {
        String p = clean(part);
        if (p.isEmpty()) return;
        if (!sb.isEmpty()) sb.append(' ');
        sb.append(p);
        char last = p.charAt(p.length() - 1);
        if (last != '.' && last != '!' && last != '?' && last != ']') sb.append('.');
    }

    /**
     * Ghep prompt: lockBlock + intro + action + camera + outro + visualAnchor.
     * Giu nguyen toan ven action, camera, outro va visualAnchor; chi thu gon lockBlock theo ranh gioi tu neu vuot maxChars.
     */
    public static String compose(
            String lockBlock, String action, String camera, String visualAnchor,
            String introText, String outroText, int maxChars) {
        StringBuilder body = new StringBuilder();
        add(body, introText);
        add(body, action);
        add(body, camera);
        add(body, outroText);
        add(body, visualAnchor);

        String cleanLock = clean(lockBlock);
        if (maxChars > 0 && !cleanLock.isEmpty()) {
            int budgetForLock = maxChars - body.length() - (body.isEmpty() ? 0 : 2);
            if (budgetForLock < cleanLock.length()) {
                cleanLock = budgetForLock >= 80 ? truncateAtWordBoundary(cleanLock, budgetForLock) : "";
            }
        }
        StringBuilder sb = new StringBuilder();
        add(sb, cleanLock);
        if (!body.isEmpty()) {
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(body);
        }
        String out = sb.toString().trim();
        if (maxChars > 0 && out.length() > maxChars) {
            out = truncateAtWordBoundary(out, maxChars);
        }
        return out;
    }
}
