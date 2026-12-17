package com.museportal;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Xuong Tao Video CG Technical Director & Procedural Generation:
 * - Phan tich anh mau / y tuong -> JSON kịch bản kỹ thuật chuẩn schema
 * - Sinh code Procedural: WebGL2/GLSL+WebAudio (.html chay live) va Blender Python bpy (.py)
 * - Sinh prompt & chia hoi (storyboard acts) cho Muse Image-to-Video (5s/10s)
 */
public final class CgVideoStudioService {

    public static final String DEFAULT_CG_PROMPT_TEMPLATE = """
# ROLE & OBJECTIVE
Bạn là một Giám đốc Kỹ thuật Đồ họa Máy tính (CG Technical Director) và Nghệ sĩ Procedural (Procedural Artist). Nhiệm vụ của bạn là phân tích hình ảnh tham chiếu (Reference Image) và ý tưởng nội dung do tôi cung cấp, sau đó xuất ra một cấu hình kịch bản kỹ thuật dưới dạng **JSON duy nhất, chuẩn cú pháp, không kèm giải thích thừa**.

Cấu hình JSON này dùng để lập trình tạo video đồ họa 100% bằng code (Procedural Generation - ví dụ: Blender Python, Houdini VEX, GLSL Shaders, Three.js, TouchDesigner) mà không sử dụng bất kỳ tài nguyên (image/video) có sẵn hay AI video nào.

# INPUT ANALYSIS INSTRUCTIONS
1. **Phân tích ảnh mẫu (Visual Style Extraction):**
   - Trích xuất chính xác mã màu Hex chủ đạo từ ảnh mẫu (nền, chủ thể chính, điểm nhấn sáng, điểm nhấn tối) đưa vào `palette`.
   - Xác định trường phái nghệ thuật, chất liệu bề mặt, kỹ thuật đổ bóng (shader), ánh sáng và không khí từ ảnh mẫu đưa vào `aesthetic` và `surface_and_material_details`.
   - Xác định các lỗi thị giác cần tránh (`avoid`) để giữ đúng chất lượng nghệ thuật của ảnh gốc (ví dụ: tránh nhựa giả, tránh hoạt hình rẻ tiền, tránh lộ lưới đa giác).
2. **Xây dựng kịch bản (Storyboard & Kinematics):**
   - Chia nội dung thành các hồi (`act`) nối tiếp nhau mượt mà, khớp chính xác với tổng thời lượng (`duration_seconds`) và tổng số khung hình (`total_frames = duration_seconds * fps`).
   - Mô tả chi tiết chuyển động vật lý, góc máy (camera), tương tác hạt/chất lỏng/ánh sáng trong từng hồi.
3. **Đặc tả kỹ thuật (Technical & Audio Specs):**
   - Chuyển hóa các yếu tố thị giác thành thuật toán đồ họa trong `core_technical_requirements` (ví dụ: fluid simulation, particle advection, procedural noise, SDF, skeletal rigging, custom shaders).
   - Thiết kế âm thanh (`audio_design`) đồng bộ chính xác từng giây với các cao trào hình ảnh.

# STRICT JSON OUTPUT SCHEMA
Bắt buộc tuân thủ cấu trúc JSON sau đây (giữ nguyên các khóa kỹ thuật cốt lõi và tùy biến nội dung bên trong theo ảnh & ý tưởng):

{
  "project_title": "<Tên dự án bằng tiếng Việt / Anh / Hán Việt phù hợp chủ đề>",
  "format_spec": {
    "duration_seconds": <Số giây, mặc định 20 nếu không chỉ định>,
    "resolution": {
      "width": 3840,
      "height": 2160,
      "label": "4K"
    },
    "fps": 60,
    "total_frames": <duration_seconds * 60>,
    "aspect_ratio": "16:9",
    "output_format": "MP4",
    "audio_included": true
  },
  "generation_constraints": {
    "code_only": true,
    "forbidden_sources": [
      "ai_generated_images",
      "ai_generated_videos",
      "pre_existing_images",
      "pre_existing_videos"
    ],
    "procedural_only": [
      "visuals",
      "main_subject_geometry",
      "environment_and_landscape",
      "particles",
      "fluids_and_physics",
      "lighting_and_shaders",
      "vfx",
      "music_and_sfx"
    ],
    "hardware_utilization": "Maximize local CPU and GPU compute for detail, artistic expression, physical realism, and cinematic quality"
  },
  "visual_style": {
    "palette": {
      "<ten_mau_1_tu_anh>": "<#HEX>",
      "<ten_mau_2_tu_anh>": "<#HEX>",
      "<ten_mau_3_tu_anh>": "<#HEX>",
      "<ten_mau_4_tu_anh>": "<#HEX>"
    },
    "aesthetic": "<Mô tả phong cách nghệ thuật, ánh sáng, không khí trích xuất từ ảnh mẫu>",
    "surface_and_material_details": [
      "<Chi tiết bề mặt/shader 1 trích xuất từ ảnh>",
      "<Chi tiết bề mặt/shader 2 trích xuất từ ảnh>",
      "<Chi tiết hiệu ứng môi trường/khí quyển từ ảnh>"
    ],
    "avoid": [
      "obvious game-engine look",
      "plastic look",
      "cartoony look",
      "cheap VFX",
      "<Các yếu tố phá vỡ phong cách của ảnh mẫu>"
    ]
  },
  "storyboard": [
    {
      "act": 1,
      "name": "<Tên hồi 1>",
      "time_range_sec": [0.0, <end_sec>],
      "frame_range": [0, <end_frame>],
      "description": "<Mô tả cực kỳ chi tiết về bối cảnh, vật lý, hiệu ứng hạt/chất lỏng, ánh sáng và chuyển động camera>"
    }
  ],
  "hero_subject_spec": {
    "type": "<Tên/Loại chủ thể chính trong kịch bản>",
    "demeanor": ["<Tính chất 1>", "<Tính chất 2>", "<Tính chất 3>"],
    "structural_features": [
      "<Đặc điểm cấu trúc hình học 1>",
      "<Đặc điểm cấu trúc hình học 2>"
    ],
    "surface_and_secondary_details": [
      "<Chi tiết bề mặt, vảy/lông/giáp/vật liệu 1>",
      "<Chi tiết chuyển động phụ trợ 2>"
    ],
    "kinematics": "<Cơ chế chuyển động xương, đường cong không gian, quán tính và vật lý thứ cấp>",
    "forbidden_traits": [
      "simple primitive shapes",
      "stiff mechanical joints",
      "obvious geometric seams",
      "<Các đặc điểm sai lệch với thiết kế>"
    ]
  },
  "core_technical_requirements": [
    "<Yêu cầu thuật toán 1: Mô phỏng vật lý / chất lỏng / hạt>",
    "<Yêu cầu thuật toán 2: Hình học procedural / đường cong / rigging>",
    "<Yêu cầu thuật toán 3: Custom shader / ánh sáng / vật liệu giống ảnh mẫu>",
    "<Yêu cầu thuật toán 4: Hậu kỳ điện ảnh (DOF, motion blur, volumetric lighting, camera spline)>"
  ],
  "audio_design": {
    "style": "<Phong cách âm nhạc và thiết kế âm thanh đồng bộ với thị giác>",
    "timeline_cues": [
      { "time_sec": [0.0, <end_sec>], "elements": ["<Nhạc cụ / SFX 1>", "<SFX 2>"] }
    ]
  }
}

---
# [INPUT CỦA BẠN - ĐIỀN THÔNG TIN VÀO ĐÂY KHI SỬ DỤNG]
- **Ảnh mẫu:** [Đính kèm ảnh vào khung chat]
- **Tên dự án (Project Title):** [Ví dụ: Phượng Hoàng Lửa / Cyber Lotus / Hắc Long...]
- **Nội dung & Kịch bản mong muốn:** [Mô tả ngắn gọn diễn biến từ đầu đến cuối, hoặc để trống nếu muốn AI tự sáng tạo dựa trên ảnh mẫu]
- **Thông số tùy chỉnh (nếu có):** [Ví dụ: Thời lượng 15s, tỷ lệ 9:16 dọc, hoặc giữ mặc định 20s 4K 16:9]""";

    private final PortalConfig config;
    private final HttpClient httpClient;
    private final ScriptStudioService scriptStudio;
    private final Supplier<String> apiKeySupplier;

    public CgVideoStudioService(PortalConfig config, HttpClient httpClient, Supplier<String> apiKeySupplier) {
        this(config, httpClient, new ScriptStudioService(config, httpClient, new CharacterVaultService()), apiKeySupplier);
    }

    public CgVideoStudioService(
            PortalConfig config,
            HttpClient httpClient,
            ScriptStudioService scriptStudio,
            Supplier<String> apiKeySupplier) {
        this.config = config;
        this.httpClient = httpClient;
        this.scriptStudio = scriptStudio;
        this.apiKeySupplier = apiKeySupplier;
    }

    public Map<String, Object> analyzeToCgJson(Map<String, Object> req) throws Exception {
        String mode = LocalJson.getString(req, "mode", "image").trim().toLowerCase(Locale.ROOT);
        String projectTitle = LocalJson.getString(req, "projectTitle", "").trim();
        String storyInput = LocalJson.getString(req, "storyInput", "").trim();
        int durationSec = clampDuration(parseIntSafe(req.get("duration"), 20));
        String aspectRatio = normalizeAspectRatio(LocalJson.getString(req, "aspectRatio", "16:9"));
        String resolutionLabel = LocalJson.getString(req, "resolutionLabel", "4K").trim();
        String customTpl = LocalJson.getString(req, "customPromptTemplate", "").trim();

        List<String> images = extractStringList(req.get("images"));
        if ("image".equals(mode) && images.isEmpty()) {
            throw new IllegalArgumentException("Chế độ Tạo video theo ảnh cần upload ít nhất 1 ảnh mẫu.");
        }
        if ("idea".equals(mode) && storyInput.isEmpty() && projectTitle.isEmpty() && images.isEmpty()) {
            throw new IllegalArgumentException("Hãy nhập nội dung ý tưởng hoặc tên dự án trước khi phân tích CG.");
        }

        int[] resDims = computeResolution(resolutionLabel, aspectRatio);
        int suggestedActs = computeSuggestedActCount(durationSec);
        String template = customTpl.isEmpty() ? DEFAULT_CG_PROMPT_TEMPLATE : customTpl;
        String filledPrompt = fillTemplateInputs(
                template, images.size(), projectTitle, storyInput,
                durationSec, aspectRatio, resDims[0], resDims[1], resolutionLabel, suggestedActs);

        String systemPrompt = """
                You are a Senior CG Technical Director & Procedural Artist.
                Return ONLY ONE strictly valid RFC-8259 JSON object matching the user's schema.
                CRITICAL SYNTAX RULES:
                - NO markdown code fences (```json), NO commentary before or after the JSON.
                - NO JavaScript comments (// or /* */) inside the JSON.
                - Every hex color in visual_style.palette MUST be a valid 6-digit hex string like "#1A2B3C".
                - Divide storyboard into %d seamless acts covering 0.0 to %d.0 seconds total (prefer 5s or 10s per act so each act maps cleanly to AI clip segments and procedural splines).
                - Include top-level "lock_block" (concrete verbatim subject/wardrobe/prop/setting descriptor kept identical across every act — NEVER vague like "a man") and "visual_anchor" (lens, weather, time of day, color grade).
                - On every storyboard act also include: "action" (continuous motion continuing from previous act), "camera" (camera trajectory flow), "transition" ("match_cut"|"whip_pan"|"object_wipe"|"push_pull"|"auto"), and "transition_focus" (object for push_pull, else "").
                - audio_design.timeline_cues must align cleanly with storyboard time_range_sec intervals.
                """.formatted(suggestedActs, durationSec);

        List<Object> userContent = new ArrayList<>();
        userContent.add(Map.of("type", "text", "text", filledPrompt));
        for (String img : images) {
            if (img.startsWith("data:image/") || img.startsWith("http://") || img.startsWith("https://")) {
                userContent.add(Map.of("type", "image_url", "image_url", Map.of("url", img)));
            }
        }

        String rawReply = callMuseChat(systemPrompt, userContent, 0.35);
        Map<String, Object> hints = new LinkedHashMap<>();
        hints.put("projectTitle", projectTitle.isEmpty() ? "Procedural CG Scene" : projectTitle);
        hints.put("duration", durationSec);
        hints.put("aspectRatio", aspectRatio);
        hints.put("resolutionLabel", resolutionLabel);

        Map<String, Object> normalized = parseAndNormalizeConfig(rawReply, hints);
        String prettyJson = prettyPrintJson(normalized);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("mode", mode);
        out.put("config", normalized);
        out.put("jsonText", prettyJson);
        out.put("clipPlan", buildClipPlan(normalized));
        return out;
    }

    public Map<String, Object> parseAndNormalizeConfig(String rawText, Map<String, Object> hints) {
        String cleaned = extractJsonObjectText(rawText);
        Map<String, Object> parsed = LocalJson.parseObject(cleaned);
        return normalizeConfigMap(parsed, hints != null ? hints : Map.of());
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> normalizeConfigMap(Map<String, Object> src, Map<String, Object> hints) {
        Map<String, Object> root = new LinkedHashMap<>(src != null ? src : Map.of());

        String fallbackTitle = LocalJson.getString(hints, "projectTitle", "Procedural CG Project");
        String title = LocalJson.getString(root, "project_title", "").trim();
        if (title.isEmpty() || title.startsWith("<")) title = fallbackTitle;
        root.put("project_title", title);

        int fallbackDur = clampDuration(parseIntSafe(hints.get("duration"), 20));
        String fallbackAspect = normalizeAspectRatio(LocalJson.getString(hints, "aspectRatio", "16:9"));
        String fallbackResLabel = LocalJson.getString(hints, "resolutionLabel", "4K").trim();
        if (fallbackResLabel.isEmpty()) fallbackResLabel = "4K";

        Map<String, Object> fmt = asMutableMap(root.get("format_spec"));
        int durationSec = clampDuration(parseIntSafe(fmt.get("duration_seconds"), fallbackDur));
        String aspect = normalizeAspectRatio(LocalJson.getString(fmt, "aspect_ratio", fallbackAspect));
        int fps = parseIntSafe(fmt.get("fps"), 60);
        if (fps <= 0 || fps > 240) fps = 60;

        Map<String, Object> resMap = asMutableMap(fmt.get("resolution"));
        String resLabel = LocalJson.getString(resMap, "label", fallbackResLabel).trim();
        if (resLabel.isEmpty() || resLabel.startsWith("<")) resLabel = fallbackResLabel;
        int[] expectedDims = computeResolution(resLabel, aspect);
        int width = parseIntSafe(resMap.get("width"), expectedDims[0]);
        int height = parseIntSafe(resMap.get("height"), expectedDims[1]);
        if (width <= 0) width = expectedDims[0];
        if (height <= 0) height = expectedDims[1];
        resMap.put("width", width);
        resMap.put("height", height);
        resMap.put("label", resLabel);

        fmt.put("duration_seconds", durationSec);
        fmt.put("resolution", resMap);
        fmt.put("fps", fps);
        fmt.put("total_frames", durationSec * fps);
        fmt.put("aspect_ratio", aspect);
        fmt.put("output_format", LocalJson.getString(fmt, "output_format", "MP4"));
        if (!fmt.containsKey("audio_included")) fmt.put("audio_included", true);
        root.put("format_spec", fmt);

        if (!(root.get("generation_constraints") instanceof Map<?, ?>)) {
            Map<String, Object> gc = new LinkedHashMap<>();
            gc.put("code_only", true);
            gc.put("forbidden_sources", List.of("ai_generated_images", "ai_generated_videos", "pre_existing_images", "pre_existing_videos"));
            gc.put("procedural_only", List.of("visuals", "main_subject_geometry", "environment_and_landscape",
                    "particles", "fluids_and_physics", "lighting_and_shaders", "vfx", "music_and_sfx"));
            gc.put("hardware_utilization", "Maximize local CPU and GPU compute for detail, artistic expression, physical realism, and cinematic quality");
            root.put("generation_constraints", gc);
        }

        Map<String, Object> vs = asMutableMap(root.get("visual_style"));
        Map<String, Object> rawPalette = asMutableMap(vs.get("palette"));
        Map<String, Object> palette = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : rawPalette.entrySet()) {
            String k = e.getKey().trim();
            if (k.startsWith("<")) k = "color_" + (palette.size() + 1);
            String hex = normalizeHexColor(String.valueOf(e.getValue()));
            palette.put(k, hex);
        }
        if (palette.isEmpty()) {
            palette.put("deep_background", "#07111E");
            palette.put("primary_subject", "#38BDF8");
            palette.put("highlight_accent", "#F59E0B");
            palette.put("shadow_core", "#1E1B4B");
        }
        vs.put("palette", palette);
        if (LocalJson.getString(vs, "aesthetic", "").isBlank()) {
            vs.put("aesthetic", "Cinematic procedural CGI with volumetric rim lighting and crisp subsurface scattering");
        }
        if (!(vs.get("surface_and_material_details") instanceof List<?>) || ((List<?>) vs.get("surface_and_material_details")).isEmpty()) {
            vs.put("surface_and_material_details", List.of(
                    "Physically based anisotropic micro-surface reflections",
                    "Volumetric atmospheric scattering with depth fog",
                    "Emissive energy veins reacting to turbulence velocity"
            ));
        }
        if (!(vs.get("avoid") instanceof List<?>) || ((List<?>) vs.get("avoid")).isEmpty()) {
            vs.put("avoid", List.of("obvious game-engine look", "plastic look", "cartoony look", "cheap VFX"));
        }
        root.put("visual_style", vs);

        List<Map<String, Object>> normalizedActs = new ArrayList<>();
        Object rawSb = root.get("storyboard");
        if (rawSb instanceof List<?> sbList) {
            int idx = 1;
            for (Object item : sbList) {
                if (!(item instanceof Map<?, ?> rawAct)) continue;
                Map<String, Object> act = new LinkedHashMap<>((Map<String, Object>) rawAct);
                act.put("act", parseIntSafe(act.get("act"), idx));
                String actName = LocalJson.getString(act, "name", "Hồi " + idx).trim();
                if (actName.isEmpty() || actName.startsWith("<")) actName = "Hồi " + idx;
                act.put("name", actName);
                String desc = LocalJson.getString(act, "description", "").trim();
                if (desc.isEmpty()) desc = "Chuyển động máy quay điện ảnh theo trường năng lượng và hạt ánh sáng.";
                act.put("description", desc);
                normalizedActs.add(act);
                idx++;
            }
        }
        if (normalizedActs.isEmpty()) {
            int count = computeSuggestedActCount(durationSec);
            double step = (double) durationSec / count;
            for (int i = 0; i < count; i++) {
                double t0 = Math.round(i * step * 10.0) / 10.0;
                double t1 = Math.round((i + 1) * step * 10.0) / 10.0;
                Map<String, Object> act = new LinkedHashMap<>();
                act.put("act", i + 1);
                act.put("name", "Hồi " + (i + 1));
                act.put("time_range_sec", List.of(t0, t1));
                act.put("frame_range", List.of((int) Math.round(t0 * fps), (int) Math.round(t1 * fps)));
                act.put("description", "Cảnh mở triển khai không gian 3D procedural và ánh sáng điện ảnh theo chủ thể chính.");
                normalizedActs.add(act);
            }
        } else {
            // Ensure valid numeric time_range_sec and frame_range on every act
            double cursor = 0.0;
            double defaultSlice = (double) durationSec / normalizedActs.size();
            for (int i = 0; i < normalizedActs.size(); i++) {
                Map<String, Object> act = normalizedActs.get(i);
                double t0 = cursor;
                double t1 = Math.min(durationSec, cursor + defaultSlice);
                if (act.get("time_range_sec") instanceof List<?> tr && tr.size() >= 2) {
                    double p0 = parseDoubleSafe(tr.get(0), t0);
                    double p1 = parseDoubleSafe(tr.get(1), t1);
                    if (p1 > p0) {
                        t0 = p0;
                        t1 = p1;
                    }
                }
                if (i == normalizedActs.size() - 1 && t1 < durationSec) {
                    t1 = durationSec;
                }
                t0 = Math.round(t0 * 100.0) / 100.0;
                t1 = Math.round(t1 * 100.0) / 100.0;
                act.put("time_range_sec", List.of(t0, t1));
                act.put("frame_range", List.of((int) Math.round(t0 * fps), (int) Math.round(t1 * fps)));
                cursor = t1;
            }
        }
        root.put("storyboard", normalizedActs);

        Map<String, Object> hero = asMutableMap(root.get("hero_subject_spec"));
        if (LocalJson.getString(hero, "type", "").isBlank()) {
            hero.put("type", "Procedural Luminance Core & Organic Flowing Sculpture");
        }
        if (!(hero.get("demeanor") instanceof List<?>)) hero.put("demeanor", List.of("Dynamic", "Ethereal", "Precise"));
        if (!(hero.get("structural_features") instanceof List<?>)) {
            hero.put("structural_features", List.of("Multi-layered displaced manifold", "Spline-guided flowing ribbons"));
        }
        if (!(hero.get("surface_and_secondary_details") instanceof List<?>)) {
            hero.put("surface_and_secondary_details", List.of("Fresnel rim highlights", "Advected micro-particles"));
        }
        if (LocalJson.getString(hero, "kinematics", "").isBlank()) {
            hero.put("kinematics", "Continuous orbital curve motion with curl-noise secondary inertia");
        }
        if (!(hero.get("forbidden_traits") instanceof List<?>)) {
            hero.put("forbidden_traits", List.of("simple primitive shapes", "stiff mechanical joints", "obvious geometric seams"));
        }
        root.put("hero_subject_spec", hero);

        if (!(root.get("core_technical_requirements") instanceof List<?>)
                || ((List<?>) root.get("core_technical_requirements")).isEmpty()) {
            root.put("core_technical_requirements", List.of(
                    "GPU curl-noise particle advection & fluid shimmer",
                    "Procedural displaced SDF/NURBS hero geometry",
                    "Custom PBR + Fresnel chromatic rim shader matching extracted palette",
                    "Cinematic spline camera with physically-based DOF and bloom"
            ));
        }

        Map<String, Object> audio = asMutableMap(root.get("audio_design"));
        if (LocalJson.getString(audio, "style", "").isBlank()) {
            audio.put("style", "Cinematic ambient synth & sub-bass risers synced to visual acts");
        }
        if (!(audio.get("timeline_cues") instanceof List<?>) || ((List<?>) audio.get("timeline_cues")).isEmpty()) {
            List<Map<String, Object>> cues = new ArrayList<>();
            for (Map<String, Object> act : normalizedActs) {
                Map<String, Object> cue = new LinkedHashMap<>();
                cue.put("time_sec", act.get("time_range_sec"));
                cue.put("elements", List.of("Atmospheric pad swell", "Harmonic pulse aligned with " + act.get("name")));
                cues.add(cue);
            }
            audio.put("timeline_cues", cues);
        }
        root.put("audio_design", audio);

        // Normalize 4-part continuity fields (lock_block, visual_anchor, and per-act action/camera/transition)
        Map<String, Object> defaultHero = asMutableMap(root.get("hero_subject_spec"));
        Map<String, Object> defaultVs = asMutableMap(root.get("visual_style"));
        Map<String, Object> defaultPal = asMutableMap(defaultVs.get("palette"));
        if (LocalJson.getString(root, "lock_block", "").isBlank()) {
            StringBuilder lb = new StringBuilder(title).append(". ");
            String ht = LocalJson.getString(defaultHero, "type", "");
            if (!ht.isEmpty()) lb.append(ht).append(". ");
            for (String k : List.of("structural_features", "surface_and_secondary_details")) {
                if (defaultHero.get(k) instanceof List<?> l && !l.isEmpty()) {
                    lb.append(String.join(", ", extractStringList(l))).append(". ");
                }
            }
            root.put("lock_block", lb.toString().trim());
        }
        if (LocalJson.getString(root, "visual_anchor", "").isBlank()) {
            StringBuilder ab = new StringBuilder(LocalJson.getString(defaultVs, "aesthetic", "Cinematic CGI")).append(". ");
            if (!defaultPal.isEmpty()) {
                List<String> cols = new ArrayList<>();
                defaultPal.forEach((k, v) -> cols.add(k + " (" + v + ")"));
                ab.append("Palette: ").append(String.join(", ", cols)).append(". ");
            }
            ab.append("Consistent lens, volumetric lighting, preserve exact colors.");
            root.put("visual_anchor", ab.toString().trim());
        }
        String defaultKin = LocalJson.getString(defaultHero, "kinematics", "Continuous cinematic camera flow");
        for (int i = 0; i < normalizedActs.size(); i++) {
            Map<String, Object> act = normalizedActs.get(i);
            String desc = LocalJson.getString(act, "description", "");
            if (LocalJson.getString(act, "action", "").isBlank()) act.put("action", desc);
            if (LocalJson.getString(act, "camera", "").isBlank()) act.put("camera", defaultKin);
            String tr = ScenePromptComposer.normalize(LocalJson.getString(act, "transition", "auto"));
            act.put("transition", tr);
            String tFocus = LocalJson.getString(act, "transition_focus", "").trim();
            act.put("transition_focus", tFocus);
        }
        for (int i = 0; i < normalizedActs.size(); i++) {
            Map<String, Object> act = normalizedActs.get(i);
            if (i > 0) {
                Map<String, Object> prev = normalizedActs.get(i - 1);
                String rt = ScenePromptComposer.resolve(LocalJson.getString(prev, "transition", "auto"), false, i - 1);
                if (LocalJson.getString(act, "transition_in", "").isBlank()) {
                    act.put("transition_in", ScenePromptComposer.intro(rt, LocalJson.getString(prev, "transition_focus", "")));
                }
            } else {
                act.putIfAbsent("transition_in", "");
            }
            if (i + 1 < normalizedActs.size()) {
                String rt = ScenePromptComposer.resolve(LocalJson.getString(act, "transition", "auto"), false, i);
                if (LocalJson.getString(act, "transition_out", "").isBlank()) {
                    act.put("transition_out", ScenePromptComposer.outro(rt, LocalJson.getString(act, "transition_focus", "")));
                }
            } else {
                act.putIfAbsent("transition_out", "");
            }
        }

        return root;
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> buildClipPlan(Map<String, Object> normalizedConfig) {
        List<Map<String, Object>> plan = new ArrayList<>();
        Object rawSb = normalizedConfig.get("storyboard");
        if (!(rawSb instanceof List<?> sbList)) return plan;

        for (int i = 0; i < sbList.size(); i++) {
            if (!(sbList.get(i) instanceof Map<?, ?> actRaw)) continue;
            Map<String, Object> act = (Map<String, Object>) actRaw;
            double t0 = 0;
            double t1 = 5;
            if (act.get("time_range_sec") instanceof List<?> tr && tr.size() >= 2) {
                t0 = parseDoubleSafe(tr.get(0), 0);
                t1 = parseDoubleSafe(tr.get(1), t0 + 5);
            }
            double span = Math.max(1.0, t1 - t0);
            int museDur = span >= 7.5 ? 10 : 5;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("actIndex", i);
            entry.put("actNumber", parseIntSafe(act.get("act"), i + 1));
            entry.put("name", LocalJson.getString(act, "name", "Hồi " + (i + 1)));
            entry.put("timeRangeSec", List.of(t0, t1));
            entry.put("museDurationSec", museDur);
            entry.put("description", LocalJson.getString(act, "description", ""));
            plan.add(entry);
        }
        return plan;
    }

    @SuppressWarnings("unchecked")
    public String buildMuseVideoPromptForAct(Map<String, Object> configMap, Map<String, Object> act, int actIndex, int totalActs) {
        String title = LocalJson.getString(configMap, "project_title", "Cinematic CG");
        Map<String, Object> vs = asMutableMap(configMap.get("visual_style"));
        Map<String, Object> palette = asMutableMap(vs.get("palette"));
        Map<String, Object> hero = asMutableMap(configMap.get("hero_subject_spec"));

        // 1) Khoa nhan vat & Boi canh (dung chung, copy y nguyen giua cac hoi)
        String lock = LocalJson.getString(configMap, "lock_block", "").trim();
        if (lock.isEmpty()) {
            StringBuilder lb = new StringBuilder(title).append(". ");
            String heroType = LocalJson.getString(hero, "type", "");
            if (!heroType.isEmpty()) lb.append("Hero subject: ").append(heroType).append(". ");
            for (String k : List.of("structural_features", "surface_and_secondary_details")) {
                if (hero.get(k) instanceof List<?> l && !l.isEmpty()) {
                    lb.append(String.join(", ", extractStringList(l))).append(". ");
                }
            }
            lock = lb.toString().trim();
        }

        // 4) Anh sang & Phong cach (Visual Anchor, dung chung)
        String anchor = LocalJson.getString(configMap, "visual_anchor", "").trim();
        if (anchor.isEmpty()) {
            StringBuilder ab = new StringBuilder(LocalJson.getString(vs, "aesthetic", "High-end cinematic 3D animation")).append(". ");
            StringBuilder colors = new StringBuilder();
            for (Map.Entry<String, Object> e : palette.entrySet()) {
                if (!colors.isEmpty()) colors.append(", ");
                colors.append(e.getKey()).append(" (").append(e.getValue()).append(")");
            }
            if (!colors.isEmpty()) ab.append("Strict color palette matching reference image: ").append(colors).append(". ");
            ab.append("Volumetric lighting, preserve exact colors and design from reference image.");
            anchor = ab.toString().trim();
        }

        // 2) Hanh dong tiep noi + 3) Camera flow
        String action = LocalJson.getString(act, "action", "").trim();
        if (action.isEmpty()) action = LocalJson.getString(act, "description", "").trim();
        String camera = LocalJson.getString(act, "camera", "").trim();
        if (camera.isEmpty()) {
            String kin = LocalJson.getString(hero, "kinematics", "");
            camera = kin.isEmpty() ? "Smooth continuous cinematic camera motion" : "Smooth continuous cinematic camera motion; subject motion: " + kin;
        }

        // Transition: outro cua hoi nay + intro tu hoi truoc
        String introText = "";
        String outroText = "";
        List<?> sb = configMap.get("storyboard") instanceof List<?> l ? l : List.of();
        if (actIndex > 0 && actIndex - 1 < sb.size() && sb.get(actIndex - 1) instanceof Map<?, ?> prevRaw) {
            @SuppressWarnings("unchecked")
            Map<String, Object> prev = (Map<String, Object>) prevRaw;
            String t = ScenePromptComposer.resolve(LocalJson.getString(prev, "transition", "auto"), false, actIndex - 1);
            introText = ScenePromptComposer.intro(t, LocalJson.getString(prev, "transition_focus", ""));
        }
        if (actIndex + 1 < totalActs) {
            String t = ScenePromptComposer.resolve(LocalJson.getString(act, "transition", "auto"), false, actIndex);
            outroText = ScenePromptComposer.outro(t, LocalJson.getString(act, "transition_focus", ""));
        }
        String actName = LocalJson.getString(act, "name", "Act " + (actIndex + 1));
        String actionFull = "Scene " + (actIndex + 1) + "/" + Math.max(1, totalActs) + " (" + actName + "): " + action;
        return ScenePromptComposer.compose(lock, actionFull, camera, anchor, introText, outroText, 2000);
    }

    /**
     * Chuan hoa payload Image-to-Video cho chuoi Video lien mach:
     * - Dat Frame cuoi video truoc (startFrame) len vi tri dau tien (Start Image)
     * - Giu kem anh goc nhan vat (neu bat) de chong troi khuon mat/trang phuc
     * - Ghep cong thuc 4 phan + Transition + ma Seed co dinh chong mo ho
     */
    public void prepareChainedVideoPayload(Map<String, Object> body) {
        if (body == null) return;
        String startFrame = LocalJson.getString(body, "startFrame", "").trim();
        String lockedDna = LocalJson.getString(body, "lockedDna", "").trim();
        String visualAnchor = LocalJson.getString(body, "visualAnchor", "").trim();
        String cameraFlow = LocalJson.getString(body, "cameraFlow", "").trim();
        String transition = ScenePromptComposer.normalize(LocalJson.getString(body, "transition", "auto"));
        String transitionFocus = LocalJson.getString(body, "transitionFocus", "").trim();
        String seed = LocalJson.getString(body, "seed", "").trim();
        boolean includeOrigRefs = !(body.get("includeOriginalRefs") instanceof Boolean b) || b;

        List<String> baseImages = extractStringList(body.get("images"));
        List<String> origImages = extractStringList(body.get("originalImages"));
        if (origImages.isEmpty()) origImages = baseImages;

        LinkedHashSet<String> mergedImages = new LinkedHashSet<>();
        if (!startFrame.isEmpty()) {
            mergedImages.add(startFrame);
        }
        if (startFrame.isEmpty() || includeOrigRefs) {
            for (String img : origImages) {
                if (mergedImages.size() >= 4) break;
                mergedImages.add(img);
            }
            for (String img : baseImages) {
                if (mergedImages.size() >= 4) break;
                mergedImages.add(img);
            }
        }
        if (!mergedImages.isEmpty()) {
            body.put("images", new ArrayList<>(mergedImages));
        }

        String prompt = LocalJson.getString(body, "prompt", "").trim();
        StringBuilder enriched = new StringBuilder();
        if (!startFrame.isEmpty()) {
            enriched.append("[CONTINUITY START FRAME]: The FIRST attached reference image is the exact last frame of the preceding clip. ")
                    .append("Begin at frame 0 seamlessly from this exact composition, pose, wardrobe, camera position, and lighting—continue natural motion with zero cut or scene reset. ");
            String intro = ScenePromptComposer.intro(
                    ScenePromptComposer.resolve(transition, true, 0), transitionFocus);
            if (!intro.isEmpty()) enriched.append(intro).append(' ');
        }
        if (!lockedDna.isEmpty() || !visualAnchor.isEmpty() || !cameraFlow.isEmpty()) {
            enriched.append(ScenePromptComposer.compose(lockedDna, prompt, cameraFlow, visualAnchor, "", "", 2100));
        } else if (!prompt.isEmpty()) {
            enriched.append(prompt);
        }
        if (!seed.isEmpty()) {
            enriched.append("\n[FIXED SEED IDENTIFIER: #").append(seed)
                    .append(" — maintain identical geometry, facial traits, clothing textures, and lighting direction]");
        }
        String finalPrompt = enriched.toString().trim();
        if (!finalPrompt.isEmpty()) {
            body.put("prompt", finalPrompt.length() > 2400 ? finalPrompt.substring(0, 2400) : finalPrompt);
        }

        body.remove("startFrame");
        body.remove("originalImages");
        body.remove("lockedDna");
        body.remove("visualAnchor");
        body.remove("cameraFlow");
        body.remove("transition");
        body.remove("transitionFocus");
        body.remove("seed");
        body.remove("includeOriginalRefs");
    }

    /**
     * AI chiet xuat & loai bo tu ngu mo ho thanh Khoa DNA nhan vat / boi canh + Visual Anchor chi tiet.
     */
    public Map<String, Object> refineContinuityDna(Map<String, Object> req) throws Exception {
        String draftPrompt = LocalJson.getString(req, "prompt", "").trim();
        String dnaInput = LocalJson.getString(req, "dnaInput", "").trim();
        String anchorInput = LocalJson.getString(req, "visualAnchor", "").trim();
        String aspect = normalizeAspectRatio(LocalJson.getString(req, "aspectRatio", "16:9"));
        String seed = LocalJson.getString(req, "seed", "").trim();
        if (seed.isEmpty()) {
            seed = String.valueOf(100000 + Math.abs(UUID.randomUUID().hashCode() % 899999));
        }
        List<String> images = extractStringList(req.get("images"));
        if (draftPrompt.isEmpty() && dnaInput.isEmpty() && anchorInput.isEmpty() && images.isEmpty()) {
            throw new IllegalArgumentException("Hãy nhập mô tả prompt hoặc upload ảnh tham chiếu để AI khóa DNA chi tiết.");
        }

        String sys = """
                You are an AI Video Continuity & Prompt Engineering Director.
                ELIMINATE ALL vague wording (like "a man", "a woman", "beautiful lighting", "nice background").
                Split locked visual continuity into Part 1 (Subject & Setting Lock) and Part 4 (Visual Anchor: lens, weather, lighting, color grade) so multi-clip generation stays 99% consistent across sequential shots.
                Return ONLY ONE valid JSON object (no markdown fences, no commentary):
                {
                  "dnaBlock": "Concise dense concrete English descriptor locking exact age, ethnicity, hair, face, exact clothing layers/colors/materials, props, and environment textures",
                  "visualAnchor": "Concrete lighting & visual style anchor (e.g. 35mm lens, golden hour, light direction, color palette teal & warm amber, atmospheric fog/rain)",
                  "improvedPrompt": "Concrete rewritten action & camera prompt in the same language as the user's input without vague placeholders"
                }
                """;
        List<Object> userContent = new ArrayList<>();
        userContent.add(Map.of("type", "text", "text",
                "Aspect ratio: " + aspect + " | Fixed Seed: #" + seed + "\n"
                + "Draft prompt: " + (draftPrompt.isEmpty() ? "(none)" : draftPrompt) + "\n"
                + "Existing Lock Block: " + (dnaInput.isEmpty() ? "(none — derive from prompt/reference images)" : dnaInput) + "\n"
                + "Existing Visual Anchor: " + (anchorInput.isEmpty() ? "(derive)" : anchorInput)));
        for (String img : images) {
            if (img.startsWith("data:image/") || img.startsWith("http://") || img.startsWith("https://")) {
                userContent.add(Map.of("type", "image_url", "image_url", Map.of("url", img)));
            }
        }
        String reply = callMuseChat(sys, userContent, 0.3);
        Map<String, Object> parsed = LocalJson.parseObject(extractJsonObjectText(reply));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("seed", seed);
        out.put("dnaBlock", LocalJson.getString(parsed, "dnaBlock", dnaInput));
        out.put("visualAnchor", LocalJson.getString(parsed, "visualAnchor", anchorInput));
        out.put("improvedPrompt", LocalJson.getString(parsed, "improvedPrompt", draftPrompt));
        return out;
    }

    /**
     * Dung ffmpeg trich xuat frame cuoi cung sac net cua video (URL hoac base64 upload) tra ve JPEG data URL.
     */
    public Map<String, Object> extractLastFrame(Map<String, Object> req) throws Exception {
        String source = LocalJson.getString(req, "videoUrl", "").trim();
        String videoDataUrl = LocalJson.getString(req, "videoDataUrl", "").trim();
        boolean stageUpload = req.get("stageUpload") instanceof Boolean b && b;
        if (source.isEmpty() && videoDataUrl.isEmpty()) {
            throw new IllegalArgumentException("Thiếu videoUrl hoặc videoDataUrl để trích khung hình cuối.");
        }
        String ffmpegExe = scriptStudio.resolveFfmpegExecutable();
        if (ffmpegExe == null) {
            return Map.of(
                    "ok", false,
                    "ffmpegAvailable", false,
                    "error", "Không tìm thấy ffmpeg (kiểm tra PATH hoặc .venv imageio-ffmpeg)."
            );
        }

        byte[] videoBytes = !videoDataUrl.isEmpty()
                ? scriptStudio.resolveVideoBytes(videoDataUrl)
                : scriptStudio.resolveVideoBytes(source);
        if (videoBytes == null || videoBytes.length == 0) {
            throw new IllegalStateException("Không tải hoặc đọc được dữ liệu video đầu vào.");
        }

        String stagedClipUrl = source;
        if (stageUpload && !videoDataUrl.isEmpty()) {
            Files.createDirectories(scriptStudio.getMergedDir());
            String upName = "clip_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 6) + ".mp4";
            Path upPath = scriptStudio.getMergedDir().resolve(upName);
            Files.write(upPath, videoBytes);
            stagedClipUrl = "/merged/" + upName;
        }

        Path tmpDir = Files.createTempDirectory("cg_lastframe_");
        try {
            Path inMp4 = tmpDir.resolve("input.mp4");
            Path outJpg = tmpDir.resolve("last_frame.jpg");
            Files.write(inMp4, videoBytes);

            if (!ComicRenderer.extractCrispLastFrameJpg(ffmpegExe, inMp4, outJpg)) {
                throw new IllegalStateException("ffmpeg không thể giải mã frame cuối của video.");
            }
            byte[] jpgBytes = Files.readAllBytes(outJpg);
            String dataUrl = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpgBytes);

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("ffmpegAvailable", true);
            res.put("imageDataUrl", dataUrl);
            res.put("clipUrl", stagedClipUrl);
            res.put("bytes", jpgBytes.length);
            return res;
        } finally {
            deleteDirQuietly(tmpDir);
        }
    }

    /**
     * Ghep chuoi clip lien mach bang ffmpeg:
     * - Tu clip thu 2 tro di (i >= 1), cat nhe trimJoinSec (mac dinh 0.08s) o dau clip de loai bo frame trung voi frame cuoi clip truoc
     * - Chuan hoa stream H.264/yuv420p (co fallback khong audio) de ghep concat khong giat/khung hinh
     */
    public Map<String, Object> mergeSeamlessClips(List<String> mediaUrls, String title, double trimJoinSec) throws Exception {
        if (mediaUrls == null || mediaUrls.isEmpty()) {
            throw new IllegalArgumentException("Chưa có video clip nào để ghép chuỗi liền mạch.");
        }
        String ffmpegExe = scriptStudio.resolveFfmpegExecutable();
        if (ffmpegExe == null) {
            return Map.of(
                    "ok", false,
                    "ffmpegAvailable", false,
                    "message", "Không tìm thấy ffmpeg (kiểm tra PATH hoặc .venv imageio-ffmpeg)."
            );
        }
        double safeTrim = Math.max(0.0, Math.min(0.4, trimJoinSec));
        Path mergedDir = scriptStudio.getMergedDir();
        Files.createDirectories(mergedDir);
        Path jobDir = Files.createTempDirectory(mergedDir, "seamless_");
        try {
            List<Path> normFiles = new ArrayList<>();
            StringBuilder concatList = new StringBuilder();
            for (int i = 0; i < mediaUrls.size(); i++) {
                String u = mediaUrls.get(i) == null ? "" : mediaUrls.get(i).trim();
                if (u.isEmpty()) continue;
                byte[] bytes = scriptStudio.resolveVideoBytes(u);
                if (bytes == null || bytes.length == 0) continue;

                Path rawPart = jobDir.resolve("raw_" + i + ".mp4");
                Path normPart = jobDir.resolve("norm_" + i + ".mp4");
                Files.write(rawPart, bytes);

                List<String> normCmd = new ArrayList<>();
                normCmd.add(ffmpegExe);
                normCmd.add("-y");
                if (i > 0 && safeTrim > 0.0) {
                    normCmd.add("-ss");
                    normCmd.add(String.format(Locale.US, "%.3f", safeTrim));
                }
                normCmd.addAll(List.of(
                        "-i", rawPart.toString(),
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p",
                        "-c:a", "aac", "-movflags", "+faststart", normPart.toString()
                ));
                int code = runFfmpeg(ffmpegExe, normCmd);
                if (code != 0 || !Files.isRegularFile(normPart) || Files.size(normPart) == 0) {
                    // Retry without audio stream in case silent clip causes mapper issues
                    List<String> noAudioCmd = new ArrayList<>();
                    noAudioCmd.add(ffmpegExe);
                    noAudioCmd.add("-y");
                    if (i > 0 && safeTrim > 0.0) {
                        noAudioCmd.add("-ss");
                        noAudioCmd.add(String.format(Locale.US, "%.3f", safeTrim));
                    }
                    noAudioCmd.addAll(List.of(
                            "-i", rawPart.toString(),
                            "-an", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p",
                            "-movflags", "+faststart", normPart.toString()
                    ));
                    code = runFfmpeg(ffmpegExe, noAudioCmd);
                }
                if (code == 0 && Files.isRegularFile(normPart) && Files.size(normPart) > 0) {
                    normFiles.add(normPart);
                    concatList.append("file '").append(normPart.toString().replace("'", "'\\''")).append("'\n");
                }
            }
            if (normFiles.isEmpty()) {
                throw new IllegalStateException("Không chuẩn hóa được clip nào để ghép chuỗi liền mạch.");
            }

            Path listFile = jobDir.resolve("list.txt");
            Files.writeString(listFile, concatList.toString(), StandardCharsets.UTF_8);

            String safeName = slugify(title) + "_seamless_" + System.currentTimeMillis() + ".mp4";
            Path outFile = mergedDir.resolve(safeName);

            int concatCode = runFfmpeg(ffmpegExe, List.of(
                    ffmpegExe, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                    "-c", "copy", "-movflags", "+faststart", outFile.toString()
            ));
            if (concatCode != 0 || !Files.isRegularFile(outFile) || Files.size(outFile) == 0) {
                concatCode = runFfmpeg(ffmpegExe, List.of(
                        ffmpegExe, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                        "-an", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p",
                        "-movflags", "+faststart", outFile.toString()
                ));
            }
            if (concatCode != 0 || !Files.isRegularFile(outFile) || Files.size(outFile) == 0) {
                throw new IllegalStateException("ffmpeg ghép chuỗi liền mạch thất bại.");
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("ffmpegAvailable", true);
            out.put("url", "/merged/" + safeName);
            out.put("filename", safeName);
            out.put("clipCount", normFiles.size());
            out.put("trimJoinSec", safeTrim);
            out.put("message", "Đã ghép liền mạch " + normFiles.size() + " đoạn video (cắt điểm nối "
                    + String.format(Locale.US, "%.2fs", safeTrim) + ")!");
            return out;
        } finally {
            deleteDirQuietly(jobDir);
        }
    }

    private static int runFfmpeg(String ignoredExe, List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        return p.waitFor();
    }

    private static void deleteDirQuietly(Path dir) {
        if (dir == null) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    public Map<String, Object> generateProceduralArtifacts(Map<String, Object> req) {
        Map<String, Object> rawCfg;
        if (req.get("config") instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) m;
            rawCfg = cast;
        } else {
            String jsonText = LocalJson.getString(req, "jsonText", "").trim();
            if (jsonText.isEmpty()) {
                throw new IllegalArgumentException("Thiếu cấu hình CG JSON để sinh code procedural.");
            }
            rawCfg = parseAndNormalizeConfig(jsonText, Map.of());
        }
        Map<String, Object> cfg = normalizeConfigMap(rawCfg, Map.of());
        String target = LocalJson.getString(req, "target", "both").trim().toLowerCase(Locale.ROOT);
        String slug = slugify(LocalJson.getString(cfg, "project_title", "procedural-cg"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("filenameBase", slug);
        out.put("config", cfg);
        out.put("jsonText", prettyPrintJson(cfg));
        if ("threejs".equals(target) || "both".equals(target) || target.isEmpty()) {
            out.put("threejsHtml", buildProceduralWebGlHtml(cfg));
        }
        if ("blender".equals(target) || "both".equals(target) || target.isEmpty()) {
            out.put("blenderPy", buildBlenderPythonScript(cfg));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public String buildProceduralWebGlHtml(Map<String, Object> cfg) {
        String title = escapeHtml(LocalJson.getString(cfg, "project_title", "Procedural CG Scene"));
        Map<String, Object> vs = asMutableMap(cfg.get("visual_style"));
        Map<String, Object> palette = asMutableMap(vs.get("palette"));
        List<String> hexColors = new ArrayList<>();
        for (Object v : palette.values()) hexColors.add(normalizeHexColor(String.valueOf(v)));
        while (hexColors.size() < 4) hexColors.add("#38BDF8");

        String jsonSafe = LocalJson.stringify(cfg).replace("</", "<\\/");
        String paletteHtmlBadges = buildPaletteBadgesHtml(palette);

        return """
<!DOCTYPE html>
<html lang="vi">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width,initial-scale=1.0" />
<title>%s — Procedural WebGL2 / GLSL Studio</title>
<style>
  *{box-sizing:border-box;margin:0;padding:0}
  html,body{width:100%%;height:100%%;background:%s;color:#e2e8f0;font-family:system-ui,-apple-system,Segoe UI,sans-serif;overflow:hidden}
  canvas#cg{position:fixed;inset:0;width:100%%;height:100%%;display:block;cursor:grab}
  canvas#cg:active{cursor:grabbing}
  .hud{position:fixed;left:16px;right:16px;bottom:16px;background:rgba(8,13,26,0.78);backdrop-filter:blur(12px);border:1px solid rgba(148,163,184,0.22);border-radius:14px;padding:12px 16px;display:flex;flex-direction:column;gap:8px;transition:opacity .25s}
  .hud.min{opacity:.18}
  .hud.min:hover{opacity:1}
  .hud-top{display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap}
  .hud-title{font-size:15px;font-weight:700;letter-spacing:.02em;color:#f8fafc}
  .hud-act{font-size:12px;color:#38bdf8;font-weight:600}
  .hud-desc{font-size:12px;color:#cbd5e1;line-height:1.45;max-height:54px;overflow:auto}
  .controls{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
  button{background:rgba(56,189,248,0.16);color:#e0f2fe;border:1px solid rgba(56,189,248,0.4);border-radius:8px;padding:5px 11px;font-size:12px;font-weight:600;cursor:pointer}
  button:hover{background:rgba(56,189,248,0.32)}
  input[type=range]{flex:1;min-width:140px;accent-color:#38bdf8}
  .time-lbl{font-family:ui-monospace,monospace;font-size:12px;color:#94a3b8}
  .swatches{display:flex;gap:6px;flex-wrap:wrap}
  .sw{display:inline-flex;align-items:center;gap:5px;font-size:11px;padding:2px 7px;border-radius:999px;background:rgba(15,23,42,0.85);border:1px solid rgba(148,163,184,0.25)}
  .sw i{width:10px;height:10px;border-radius:50%%;display:inline-block}
</style>
</head>
<body>
<canvas id="cg"></canvas>
<div class="hud" id="hud">
  <div class="hud-top">
    <div>
      <div class="hud-title">%s</div>
      <div class="hud-act" id="actTitle">Act 1</div>
    </div>
    <div class="swatches">%s</div>
  </div>
  <div class="hud-desc" id="actDesc">Loading procedural shader...</div>
  <div class="controls">
    <button id="btnPlay">⏸ Pause</button>
    <button id="btnReset">↺ 0.0s</button>
    <button id="btnAudio">🔇 Sound: OFF</button>
    <button id="btnHud">👁️ HUD</button>
    <input type="range" id="scrubber" min="0" max="1000" value="0" />
    <span class="time-lbl" id="timeLbl">00.0s / 20.0s</span>
  </div>
</div>
<script>
const CFG = %s;
(function(){
  const canvas = document.getElementById("cg");
  const gl = canvas.getContext("webgl2", { antialias: true, preserveDrawingBuffer: false });
  const fmt = CFG.format_spec || {};
  const duration = Math.max(1, Number(fmt.duration_seconds) || 20);
  const acts = Array.isArray(CFG.storyboard) && CFG.storyboard.length ? CFG.storyboard : [{ act: 1, name: "Procedural", time_range_sec: [0, duration], description: "" }];
  const palObj = (CFG.visual_style && CFG.visual_style.palette) || {};
  const palHex = Object.values(palObj).filter(Boolean);
  while (palHex.length < 4) palHex.push("#38BDF8");

  function hexToVec3(h) {
    const clean = String(h || "#38bdf8").replace("#", "");
    const full = clean.length === 3 ? clean.split("").map(c => c + c).join("") : clean.padEnd(6, "0");
    const n = parseInt(full.slice(0, 6), 16) || 0;
    return [((n >> 16) & 255) / 255, ((n >> 8) & 255) / 255, (n & 255) / 255];
  }
  const c0 = hexToVec3(palHex[0]);
  const c1 = hexToVec3(palHex[1]);
  const c2 = hexToVec3(palHex[2]);
  const c3 = hexToVec3(palHex[3]);

  let playing = true;
  let simTime = 0;
  let lastTs = performance.now();
  let yaw = 0.0, pitch = 0.15, dragging = false, lx = 0, ly = 0;

  canvas.addEventListener("pointerdown", e => { dragging = true; lx = e.clientX; ly = e.clientY; });
  window.addEventListener("pointerup", () => { dragging = false; });
  window.addEventListener("pointermove", e => {
    if (!dragging) return;
    yaw += (e.clientX - lx) * 0.008;
    pitch = Math.max(-1.0, Math.min(1.0, pitch + (e.clientY - ly) * 0.006));
    lx = e.clientX; ly = e.clientY;
  });

  // WebAudio procedural soundtrack driven by audio_design & act transitions
  let audioCtx = null, masterGain = null, osc1 = null, osc2 = null, audioOn = false;
  function toggleAudio() {
    if (!audioOn) {
      if (!audioCtx) {
        const AC = window.AudioContext || window.webkitAudioContext;
        audioCtx = new AC();
        masterGain = audioCtx.createGain();
        masterGain.gain.value = 0.12;
        masterGain.connect(audioCtx.destination);
        osc1 = audioCtx.createOscillator();
        osc2 = audioCtx.createOscillator();
        const flt = audioCtx.createBiquadFilter();
        flt.type = "lowpass";
        flt.frequency.value = 520;
        osc1.type = "sine"; osc1.frequency.value = 110;
        osc2.type = "triangle"; osc2.frequency.value = 164.81;
        osc1.connect(flt); osc2.connect(flt); flt.connect(masterGain);
        osc1.start(); osc2.start();
      } else if (audioCtx.state === "suspended") {
        audioCtx.resume();
      }
      masterGain.gain.value = 0.12;
      audioOn = true;
      document.getElementById("btnAudio").textContent = "🔊 Sound: ON";
    } else {
      if (masterGain) masterGain.gain.value = 0.0;
      audioOn = false;
      document.getElementById("btnAudio").textContent = "🔇 Sound: OFF";
    }
  }

  document.getElementById("btnPlay").onclick = () => {
    playing = !playing;
    document.getElementById("btnPlay").textContent = playing ? "⏸ Pause" : "▶ Play";
  };
  document.getElementById("btnReset").onclick = () => { simTime = 0; };
  document.getElementById("btnAudio").onclick = toggleAudio;
  document.getElementById("btnHud").onclick = () => document.getElementById("hud").classList.toggle("min");
  document.getElementById("scrubber").oninput = (e) => {
    simTime = (Number(e.target.value) / 1000) * duration;
  };

  function resize() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    canvas.width = Math.max(2, Math.floor(window.innerWidth * dpr));
    canvas.height = Math.max(2, Math.floor(window.innerHeight * dpr));
    if (gl) gl.viewport(0, 0, canvas.width, canvas.height);
  }
  window.addEventListener("resize", resize);
  resize();

  if (!gl) {
    const ctx2d = canvas.getContext("2d");
    function drawFallback(now) {
      const dt = Math.min(0.1, (now - lastTs) / 1000); lastTs = now;
      if (playing) simTime = (simTime + dt) %% duration;
      ctx2d.fillStyle = palHex[0];
      ctx2d.fillRect(0, 0, canvas.width, canvas.height);
      const grd = ctx2d.createRadialGradient(canvas.width/2, canvas.height/2, 10, canvas.width/2, canvas.height/2, canvas.height*0.48);
      grd.addColorStop(0, palHex[2]); grd.addColorStop(0.45, palHex[1]); grd.addColorStop(1, palHex[0]);
      ctx2d.fillStyle = grd; ctx2d.fillRect(0, 0, canvas.width, canvas.height);
      updateHud(simTime);
      requestAnimationFrame(drawFallback);
    }
    requestAnimationFrame(drawFallback);
    return;
  }

  const vsSrc = `#version 300 es
  in vec2 aPos;
  out vec2 vUv;
  void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }`;

  const fsSrc = `#version 300 es
  precision highp float;
  in vec2 vUv;
  out vec4 fragColor;
  uniform vec2 uRes;
  uniform float uTime;
  uniform float uProgress;
  uniform float uActIdx;
  uniform vec2 uCam;
  uniform vec3 uC0, uC1, uC2, uC3;

  float hash(vec3 p) {
    p = fract(p * 0.3183099 + vec3(0.1, 0.2, 0.3));
    p *= 17.0;
    return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
  }
  float noise(vec3 x) {
    vec3 i = floor(x), f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
      mix(mix(hash(i + vec3(0,0,0)), hash(i + vec3(1,0,0)), f.x),
          mix(hash(i + vec3(0,1,0)), hash(i + vec3(1,1,0)), f.x), f.y),
      mix(mix(hash(i + vec3(0,0,1)), hash(i + vec3(1,0,1)), f.x),
          mix(hash(i + vec3(0,1,1)), hash(i + vec3(1,1,1)), f.x), f.y), f.z);
  }
  float fbm(vec3 p) {
    float v = 0.0, a = 0.5;
    for (int i = 0; i < 4; i++) { v += a * noise(p); p = p * 2.04 + vec3(0.7, -0.5, 0.3); a *= 0.5; }
    return v;
  }
  float sdHero(vec3 p) {
    float warp = fbm(p * 1.6 + vec3(0.0, uTime * 0.45, uActIdx * 0.7)) * 0.38;
    float base = length(p) - (0.88 + 0.12 * sin(uProgress * 6.28318));
    float ring = abs(length(vec2(length(p.xz) - (1.35 + 0.15 * sin(uTime * 0.6)), p.y + 0.25 * sin(p.x * 2.5 + uTime))) - 0.08);
    return min(base + warp, ring - 0.03 * warp);
  }
  vec3 calcNormal(vec3 p) {
    vec2 e = vec2(0.003, 0.0);
    return normalize(vec3(sdHero(p+e.xyy)-sdHero(p-e.xyy), sdHero(p+e.yxy)-sdHero(p-e.yxy), sdHero(p+e.yyx)-sdHero(p-e.yyx)));
  }
  void main() {
    vec2 uv = (gl_FragCoord.xy - 0.5 * uRes) / uRes.y;
    float camAngle = uTime * 0.28 + uCam.x;
    vec3 ro = vec3(sin(camAngle) * 3.4, uCam.y * 1.8 + 0.35 * sin(uTime * 0.4), cos(camAngle) * 3.4);
    vec3 fwd = normalize(-ro);
    vec3 right = normalize(cross(vec3(0.0, 1.0, 0.0), fwd));
    vec3 up = cross(fwd, right);
    vec3 rd = normalize(fwd * 1.45 + uv.x * right + uv.y * up);

    // Volumetric atmospheric gradient
    float atm = fbm(rd * 2.4 + vec3(uTime * 0.08, -uTime * 0.05, 0.0));
    vec3 col = mix(uC0 * 0.55 + uC3 * 0.45, uC1 * 0.45, smoothstep(0.25, 0.85, atm + uv.y * 0.25));

    // Raymarch hero SDF + volumetric glow
    float t = 0.0, glow = 0.0;
    bool hit = false;
    vec3 hitP = vec3(0.0);
    for (int i = 0; i < 64; i++) {
      vec3 p = ro + rd * t;
      float d = sdHero(p);
      glow += exp(-max(d, 0.02) * 5.2) * 0.025;
      if (d < 0.002) { hit = true; hitP = p; break; }
      t += max(0.02, d * 0.65);
      if (t > 9.0) break;
    }
    if (hit) {
      vec3 n = calcNormal(hitP);
      vec3 lDir = normalize(vec3(1.5, 2.2, 1.8));
      float diff = max(dot(n, lDir), 0.0);
      float fres = pow(1.0 - max(dot(n, -rd), 0.0), 3.0);
      vec3 surf = mix(uC3, uC1, diff) + uC2 * fres * 1.25;
      col = mix(col, surf, 0.92);
    }
    col += uC2 * glow * 1.35 + uC1 * glow * 0.55;

    // Advected procedural energy dust
    for (int j = 0; j < 18; j++) {
      float fi = float(j);
      vec2 sp = vec2(sin(fi * 2.3 + uTime * (0.3 + 0.03 * fi)), cos(fi * 1.7 + uTime * 0.25)) * vec2(0.75, 0.42);
      float pt = exp(-length(uv - sp) * 42.0);
      col += mix(uC1, uC2, fract(fi * 0.37)) * pt * 0.8;
    }

    // Filmic vignette & tone mapping
    col = col / (1.0 + col * 0.45);
    col *= 1.0 - 0.32 * dot(uv, uv);
    fragColor = vec4(pow(clamp(col, 0.0, 1.0), vec3(0.9)), 1.0);
  }`;

  function compile(type, src) {
    const s = gl.createShader(type);
    gl.shaderSource(s, src);
    gl.compileShader(s);
    return s;
  }
  const prog = gl.createProgram();
  gl.attachShader(prog, compile(gl.VERTEX_SHADER, vsSrc));
  gl.attachShader(prog, compile(gl.FRAGMENT_SHADER, fsSrc));
  gl.linkProgram(prog);
  gl.useProgram(prog);

  const buf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, buf);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1, 1,-1, -1,1, 1,1]), gl.STATIC_DRAW);
  const loc = gl.getAttribLocation(prog, "aPos");
  gl.enableVertexAttribArray(loc);
  gl.vertexAttribPointer(loc, 2, gl.FLOAT, false, 0, 0);

  const uRes = gl.getUniformLocation(prog, "uRes");
  const uTime = gl.getUniformLocation(prog, "uTime");
  const uProgress = gl.getUniformLocation(prog, "uProgress");
  const uActIdx = gl.getUniformLocation(prog, "uActIdx");
  const uCam = gl.getUniformLocation(prog, "uCam");
  const uC0 = gl.getUniformLocation(prog, "uC0");
  const uC1 = gl.getUniformLocation(prog, "uC1");
  const uC2 = gl.getUniformLocation(prog, "uC2");
  const uC3 = gl.getUniformLocation(prog, "uC3");

  function updateHud(t) {
    let cur = acts[0], idx = 0;
    for (let i = 0; i < acts.length; i++) {
      const tr = acts[i].time_range_sec || [0, duration];
      if (t >= Number(tr[0]) && t <= Number(tr[1]) + 0.05) { cur = acts[i]; idx = i; break; }
    }
    document.getElementById("actTitle").textContent = `Hồi ${cur.act || (idx + 1)}: ${cur.name || ""}`;
    document.getElementById("actDesc").textContent = cur.description || "";
    document.getElementById("timeLbl").textContent = `${t.toFixed(1)}s / ${duration.toFixed(1)}s`;
    document.getElementById("scrubber").value = String(Math.round((t / duration) * 1000));
    if (audioOn && osc1 && osc2) {
      const baseHz = 98 + idx * 24 + Math.sin(t * 0.7) * 8;
      osc1.frequency.setTargetAtTime(baseHz, audioCtx.currentTime, 0.08);
      osc2.frequency.setTargetAtTime(baseHz * 1.5, audioCtx.currentTime, 0.08);
    }
    return idx;
  }

  function frame(now) {
    const dt = Math.min(0.1, (now - lastTs) / 1000);
    lastTs = now;
    if (playing) simTime = (simTime + dt) %% duration;
    const activeIdx = updateHud(simTime);

    gl.uniform2f(uRes, canvas.width, canvas.height);
    gl.uniform1f(uTime, simTime);
    gl.uniform1f(uProgress, simTime / duration);
    gl.uniform1f(uActIdx, activeIdx);
    gl.uniform2f(uCam, yaw, pitch);
    gl.uniform3fv(uC0, c0);
    gl.uniform3fv(uC1, c1);
    gl.uniform3fv(uC2, c2);
    gl.uniform3fv(uC3, c3);
    gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
})();
</script>
</body>
</html>
""".formatted(title, hexColors.get(0), title, paletteHtmlBadges, jsonSafe);
    }

    @SuppressWarnings("unchecked")
    public String buildBlenderPythonScript(Map<String, Object> cfg) {
        String title = escapePy(LocalJson.getString(cfg, "project_title", "Procedural CG Scene"));
        Map<String, Object> fmt = asMutableMap(cfg.get("format_spec"));
        Map<String, Object> res = asMutableMap(fmt.get("resolution"));
        int width = parseIntSafe(res.get("width"), 3840);
        int height = parseIntSafe(res.get("height"), 2160);
        int fps = parseIntSafe(fmt.get("fps"), 60);
        int totalFrames = parseIntSafe(fmt.get("total_frames"), 1200);

        Map<String, Object> vs = asMutableMap(cfg.get("visual_style"));
        Map<String, Object> palette = asMutableMap(vs.get("palette"));
        String aesthetic = escapePy(LocalJson.getString(vs, "aesthetic", "Cinematic CGI"));

        Map<String, Object> hero = asMutableMap(cfg.get("hero_subject_spec"));
        String heroType = escapePy(LocalJson.getString(hero, "type", "Procedural Hero Core"));

        StringBuilder palPy = new StringBuilder();
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, Object> e : palette.entrySet()) {
            String k = escapePy(e.getKey());
            keys.add(k);
            double[] rgb = hexToLinearRgb(String.valueOf(e.getValue()));
            palPy.append(String.format(Locale.US, "    \"%s\": (%.4f, %.4f, %.4f, 1.0),\n", k, rgb[0], rgb[1], rgb[2]));
        }
        String kBg = keys.size() > 0 ? keys.get(0) : "bg";
        String kPri = keys.size() > 1 ? keys.get(1) : kBg;
        String kHi = keys.size() > 2 ? keys.get(2) : kPri;

        StringBuilder actsPy = new StringBuilder();
        Object sbObj = cfg.get("storyboard");
        if (sbObj instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                if (!(list.get(i) instanceof Map<?, ?> m)) continue;
                int actNum = parseIntSafe(m.get("act"), i + 1);
                String name = escapePy(LocalJson.getString((Map<String, Object>) m, "name", "Act " + actNum));
                int f0 = 0, f1 = totalFrames;
                if (m.get("frame_range") instanceof List<?> fr && fr.size() >= 2) {
                    f0 = parseIntSafe(fr.get(0), 0);
                    f1 = parseIntSafe(fr.get(1), totalFrames);
                }
                actsPy.append(String.format(Locale.US, "    {\"act\": %d, \"name\": \"%s\", \"f0\": %d, \"f1\": %d},\n",
                        actNum, name, f0, f1));
            }
        }

        return """
# -*- coding: utf-8 -*-
\"\"\"
Procedural CG Generator for: %s
Generated from strict CG Technical Director JSON Config.
Run headless MP4 render:
    blender -b -P render_procedural.py
\"\"\"
import math
import bpy

SCENE_TITLE = "%s"
AESTHETIC = "%s"
HERO_SPEC = "%s"
WIDTH = %d
HEIGHT = %d
FPS = %d
TOTAL_FRAMES = %d

PALETTE = {
%s}

STORYBOARD_ACTS = [
%s]

def reset_scene():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.render.engine = 'CYCLES' if 'CYCLES' in [e.identifier for e in bpy.types.RenderSettings.bl_rna.properties['engine'].enum_items] else 'BLENDER_EEVEE'
    scene.render.resolution_x = WIDTH
    scene.render.resolution_y = HEIGHT
    scene.render.resolution_percentage = 100
    scene.render.fps = FPS
    scene.frame_start = 0
    scene.frame_end = TOTAL_FRAMES
    scene.render.image_settings.file_format = 'FFMPEG'
    scene.render.ffmpeg.format = 'MPEG4'
    scene.render.ffmpeg.codec = 'H264'
    scene.render.filepath = "//" + SCENE_TITLE.replace(" ", "_") + "_procedural.mp4"
    return scene

def setup_world(scene):
    world = bpy.data.worlds.new("CGWorld")
    scene.world = world
    world.use_nodes = True
    nt = world.node_tree
    bg = nt.nodes.get("Background")
    if bg:
        bg.inputs[0].default_value = PALETTE.get("%s", (0.03, 0.05, 0.1, 1.0))
        bg.inputs[1].default_value = 0.85

def create_procedural_hero():
    bpy.ops.mesh.primitive_ico_sphere_add(subdivisions=5, radius=1.25, location=(0, 0, 0))
    hero = bpy.context.active_object
    hero.name = "HeroSubject_Procedural"

    tex = bpy.data.textures.new("FlowNoise", type='DISTORTED_NOISE')
    tex.noise_scale = 0.75
    mod = hero.modifiers.new("ProceduralDisplace", type='DISPLACE')
    mod.texture = tex
    mod.strength = 0.42

    mat = bpy.data.materials.new("HeroProceduralShader")
    mat.use_nodes = True
    nt = mat.node_tree
    bsdf = nt.nodes.get("Principled BSDF")
    if bsdf:
        bsdf.inputs["Base Color"].default_value = PALETTE.get("%s", (0.2, 0.7, 0.95, 1.0))
        if "Metallic" in bsdf.inputs:
            bsdf.inputs["Metallic"].default_value = 0.35
        if "Roughness" in bsdf.inputs:
            bsdf.inputs["Roughness"].default_value = 0.18
        if "Emission Color" in bsdf.inputs:
            bsdf.inputs["Emission Color"].default_value = PALETTE.get("%s", (0.95, 0.6, 0.1, 1.0))
        if "Emission Strength" in bsdf.inputs:
            bsdf.inputs["Emission Strength"].default_value = 1.6
    hero.data.materials.append(mat)
    return hero, mod, mat

def setup_lights_and_camera(hero):
    bpy.ops.object.light_add(type='AREA', location=(4.0, -3.5, 4.5))
    key_light = bpy.context.active_object
    key_light.data.energy = 850.0
    key_light.data.size = 3.5

    bpy.ops.object.light_add(type='POINT', location=(-4.0, 3.0, 2.0))
    rim_light = bpy.context.active_object
    c_hi = PALETTE.get("%s", (1.0, 0.7, 0.2, 1.0))
    rim_light.data.color = (c_hi[0], c_hi[1], c_hi[2])
    rim_light.data.energy = 600.0

    bpy.ops.object.camera_add(location=(0.0, -5.5, 1.6))
    cam = bpy.context.active_object
    cam.data.lens = 45.0
    cam.data.dof.use_dof = True
    cam.data.dof.focus_object = hero
    cam.data.dof.aperture_fstop = 2.8
    bpy.context.scene.camera = cam

    track = cam.constraints.new(type='TRACK_TO')
    track.target = hero
    track.track_axis = 'TRACK_NEGATIVE_Z'
    track.up_axis = 'UP_Y'
    return cam

def animate_acts(hero, mod, cam):
    steps = max(2, len(STORYBOARD_ACTS) * 2)
    for i in range(steps + 1):
        t_norm = i / steps
        frame = int(round(t_norm * TOTAL_FRAMES))
        angle = t_norm * math.pi * 2.0
        radius = 5.4 - 1.3 * math.sin(t_norm * math.pi)
        cam.location = (math.sin(angle) * radius, -math.cos(angle) * radius, 1.4 + 0.9 * math.sin(angle * 2.0))
        cam.keyframe_insert(data_path="location", frame=frame)

        hero.rotation_euler = (0.35 * math.sin(angle), 0.25 * math.cos(angle), angle * 0.75)
        hero.keyframe_insert(data_path="rotation_euler", frame=frame)

        mod.strength = 0.35 + 0.25 * abs(math.sin(angle * 1.5))
        mod.keyframe_insert(data_path="strength", frame=frame)

def main():
    scene = reset_scene()
    setup_world(scene)
    hero, mod, _ = create_procedural_hero()
    cam = setup_lights_and_camera(hero)
    animate_acts(hero, mod, cam)
    print(f"[CG Studio] Ready to render {SCENE_TITLE} ({WIDTH}x{HEIGHT} @ {FPS}fps, {TOTAL_FRAMES} frames)")

if __name__ == "__main__":
    main()
""".formatted(
                title, title, aesthetic, heroType, width, height, fps, totalFrames,
                palPy.toString(), actsPy.toString(),
                kBg, kPri, kHi, kHi
        );
    }

    // ==================== PRIVATE HELPERS ====================

    private String callMuseChat(String systemPrompt, List<Object> userContent, double temp)
            throws IOException, InterruptedException {
        Map<String, Object> chatBody = new LinkedHashMap<>();
        chatBody.put("model", "muse-spark");
        chatBody.put("stream", false);
        chatBody.put("temperature", temp);
        chatBody.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userContent)
        ));
        HttpRequest.Builder reqB = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(LocalJson.stringify(chatBody)));
        String key = apiKeySupplier != null ? apiKeySupplier.get() : "";
        if (key != null && !key.isEmpty()) {
            reqB.header("Authorization", "Bearer " + key);
        }
        HttpResponse<String> resp = httpClient.send(reqB.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Muse AI phân tích CG lỗi (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        Map<String, Object> root = LocalJson.parseObject(resp.body());
        if (root.get("choices") instanceof List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> c0 && c0.get("message") instanceof Map<?, ?> msg) {
            Object content = msg.get("content");
            if (content != null) return String.valueOf(content).trim();
        }
        throw new IllegalStateException("Không nhận được phản hồi JSON từ Muse AI.");
    }

    private static String fillTemplateInputs(
            String template, int imageCount, String projectTitle, String storyInput,
            int durationSec, String aspectRatio, int w, int h, String resLabel, int suggestedActs) {
        String imgNote = imageCount > 0
                ? ("Đã đính kèm " + imageCount + " ảnh tham chiếu trực tiếp trong tin nhắn này — BẮT BUỘC trích xuất chính xác mã màu Hex & chất liệu từ ảnh")
                : ("Không có ảnh đính kèm — tự thiết kế bảng màu Hex & phong cách CG đồng nhất với ý tưởng");
        String titleVal = projectTitle.isEmpty() ? "(Tự đặt tên dự án ấn tượng phù hợp nội dung)" : projectTitle;
        String storyVal = storyInput.isEmpty() ? "(Tự sáng tạo kịch bản điện ảnh dựa trên ảnh tham chiếu)" : storyInput;
        String specVal = String.format(Locale.US,
                "Thời lượng %ds, FPS 60, Tổng khung hình %d, Tỉ lệ %s, Độ phân giải %dx%d (%s), Chia làm %d hồi mượt mà (ưu tiên 5s hoặc 10s mỗi hồi)",
                durationSec, durationSec * 60, aspectRatio, w, h, resLabel, suggestedActs);

        String filled = template
                .replace("[Đính kèm ảnh vào khung chat]", imgNote)
                .replace("[Ví dụ: Phượng Hoàng Lửa / Cyber Lotus / Hắc Long...]", titleVal)
                .replace("[Mô tả ngắn gọn diễn biến từ đầu đến cuối, hoặc để trống nếu muốn AI tự sáng tạo dựa trên ảnh mẫu]", storyVal)
                .replace("[Ví dụ: Thời lượng 15s, tỷ lệ 9:16 dọc, hoặc giữ mặc định 20s 4K 16:9]", specVal);

        return filled + "\n\n# RUNTIME INPUT OVERRIDE\n"
                + "- Ảnh mẫu: " + imgNote + "\n"
                + "- project_title: " + titleVal + "\n"
                + "- Nội dung kịch bản: " + storyVal + "\n"
                + "- format_spec bắt buộc: duration_seconds=" + durationSec
                + ", width=" + w + ", height=" + h + ", label=\"" + resLabel + "\", fps=60, total_frames=" + (durationSec * 60)
                + ", aspect_ratio=\"" + aspectRatio + "\"\n"
                + "- Số hồi storyboard đề xuất: " + suggestedActs + " hồi nối tiếp khít từ 0.0 đến " + durationSec + ".0 giây.\n";
    }

    public static String extractJsonObjectText(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Phản hồi rỗng, không tìm thấy JSON.");
        }
        String s = raw.trim();
        int fb = s.indexOf('{');
        int lb = s.lastIndexOf('}');
        if (fb < 0 || lb <= fb) {
            throw new IllegalArgumentException("Không tìm thấy khối JSON {...} trong phản hồi AI.");
        }
        s = s.substring(fb, lb + 1);
        return stripCommentsAndTrailingCommas(s);
    }

    /**
     * Loai bo // comment va /* ... *\/ comment ben ngoai chuoi string + dau phay thua truoc } hoac ].
     */
    private static String stripCommentsAndTrailingCommas(String input) {
        StringBuilder noComments = new StringBuilder(input.length());
        boolean inStr = false;
        boolean escape = false;
        int n = input.length();
        for (int i = 0; i < n; i++) {
            char c = input.charAt(i);
            if (escape) {
                noComments.append(c);
                escape = false;
                continue;
            }
            if (inStr) {
                noComments.append(c);
                if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inStr = false;
                }
                continue;
            }
            if (c == '"') {
                inStr = true;
                noComments.append(c);
                continue;
            }
            if (c == '/' && i + 1 < n && input.charAt(i + 1) == '/') {
                while (i < n && input.charAt(i) != '\n') i++;
                noComments.append('\n');
                continue;
            }
            if (c == '/' && i + 1 < n && input.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(input.charAt(i) == '*' && input.charAt(i + 1) == '/')) i++;
                i++;
                continue;
            }
            noComments.append(c);
        }

        // Remove trailing commas before } or ] outside strings
        String intermediate = noComments.toString();
        StringBuilder clean = new StringBuilder(intermediate.length());
        inStr = false;
        escape = false;
        int m = intermediate.length();
        for (int i = 0; i < m; i++) {
            char c = intermediate.charAt(i);
            if (escape) {
                clean.append(c);
                escape = false;
                continue;
            }
            if (inStr) {
                clean.append(c);
                if (c == '\\') escape = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') {
                inStr = true;
                clean.append(c);
                continue;
            }
            if (c == ',') {
                int j = i + 1;
                while (j < m && Character.isWhitespace(intermediate.charAt(j))) j++;
                if (j < m && (intermediate.charAt(j) == '}' || intermediate.charAt(j) == ']')) {
                    continue;
                }
            }
            clean.append(c);
        }
        return clean.toString();
    }

    public static String prettyPrintJson(Object val) {
        StringBuilder sb = new StringBuilder();
        writePretty(sb, val, 0);
        return sb.toString();
    }

    private static void writePretty(StringBuilder sb, Object val, int indent) {
        if (val instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            int idx = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                appendIndent(sb, indent + 2);
                sb.append(LocalJson.stringify(String.valueOf(e.getKey()))).append(": ");
                writePretty(sb, e.getValue(), indent + 2);
                if (++idx < map.size()) sb.append(',');
                sb.append('\n');
            }
            appendIndent(sb, indent);
            sb.append('}');
        } else if (val instanceof List<?> list) {
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            boolean allSimple = list.size() <= 4 && list.stream().allMatch(x -> x instanceof Number || (x instanceof String s && s.length() < 24));
            if (allSimple) {
                sb.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(LocalJson.stringify(list.get(i)));
                }
                sb.append(']');
                return;
            }
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                appendIndent(sb, indent + 2);
                writePretty(sb, list.get(i), indent + 2);
                if (i + 1 < list.size()) sb.append(',');
                sb.append('\n');
            }
            appendIndent(sb, indent);
            sb.append(']');
        } else {
            sb.append(LocalJson.stringify(val));
        }
    }

    private static void appendIndent(StringBuilder sb, int n) {
        for (int i = 0; i < n; i++) sb.append(' ');
    }

    private static int clampDuration(int d) {
        if (d <= 5) return 5;
        if (d <= 10) return 10;
        if (d <= 15) return 15;
        if (d <= 20) return 20;
        return 30;
    }

    private static int computeSuggestedActCount(int durationSec) {
        if (durationSec <= 5) return 1;
        if (durationSec <= 10) return 2;
        if (durationSec <= 15) return 3;
        if (durationSec <= 20) return 4;
        return 3; // 3 x 10s = 30s
    }

    private static String normalizeAspectRatio(String ar) {
        String s = ar == null ? "" : ar.trim();
        if ("9:16".equals(s) || "1:1".equals(s)) return s;
        return "16:9";
    }

    private static int[] computeResolution(String label, String aspect) {
        String l = label == null ? "4K" : label.toUpperCase(Locale.ROOT);
        int longEdge = 3840;
        int shortEdge = 2160;
        if (l.contains("720")) {
            longEdge = 1280;
            shortEdge = 720;
        } else if (l.contains("1080") || l.contains("FHD") || l.contains("FULL")) {
            longEdge = 1920;
            shortEdge = 1080;
        }
        return switch (aspect) {
            case "9:16" -> new int[]{shortEdge, longEdge};
            case "1:1" -> new int[]{shortEdge, shortEdge};
            default -> new int[]{longEdge, shortEdge};
        };
    }

    private static String normalizeHexColor(String raw) {
        if (raw == null) return "#38BDF8";
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if (s.startsWith("#")) s = s.substring(1);
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F')) hex.append(c);
        }
        if (hex.length() == 3) {
            return "#" + hex.charAt(0) + hex.charAt(0) + hex.charAt(1) + hex.charAt(1) + hex.charAt(2) + hex.charAt(2);
        }
        if (hex.length() >= 6) {
            return "#" + hex.substring(0, 6);
        }
        return "#38BDF8";
    }

    private static double[] hexToLinearRgb(String raw) {
        String h = normalizeHexColor(raw).substring(1);
        int v = Integer.parseInt(h, 16);
        double r = ((v >> 16) & 255) / 255.0;
        double g = ((v >> 8) & 255) / 255.0;
        double b = (v & 255) / 255.0;
        return new double[]{Math.pow(r, 2.2), Math.pow(g, 2.2), Math.pow(b, 2.2)};
    }

    private static String buildPaletteBadgesHtml(Map<String, Object> palette) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> e : palette.entrySet()) {
            String hex = normalizeHexColor(String.valueOf(e.getValue()));
            sb.append("<span class=\"sw\"><i style=\"background:")
              .append(hex)
              .append("\"></i>")
              .append(escapeHtml(e.getKey()))
              .append(" ")
              .append(hex)
              .append("</span>");
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMutableMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return new LinkedHashMap<>();
    }

    private static List<String> extractStringList(Object obj) {
        List<String> out = new ArrayList<>();
        if (obj instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        }
        return out;
    }

    private static int parseIntSafe(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        if (o == null) return fallback;
        try {
            return (int) Math.round(Double.parseDouble(String.valueOf(o).trim()));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double parseDoubleSafe(Object o, double fallback) {
        if (o instanceof Number n) return n.doubleValue();
        if (o == null) return fallback;
        try {
            return Double.parseDouble(String.valueOf(o).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String slugify(String s) {
        String base = (s == null ? "" : s).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return base.isEmpty() ? "procedural-cg" : base;
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String escapePy(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", " ").replace("\n", " ");
    }
}
