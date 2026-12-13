package com.museportal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Danh muc 39 dang video Affiliate chuan chia 3 nhom lon + luu tru dang video moi do AI sang tao.
 */
public final class AffiliatePresetCatalog {
    public static final String GROUP_KOC_CAMERA = "koc_camera";
    public static final String GROUP_KOC_TREND = "koc_trend";
    public static final String GROUP_PRODUCT_HAND = "product_hand";
    public static final String GROUP_CUSTOM_AI = "custom_ai";

    private static final List<Map<String, Object>> BUILTIN_FORMATS = List.of(
            // --- NHOM 1: KOC noi truoc camera (13 dang) ---
            fmt("cam_review", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Review chân thực", "KOC cầm/mặc sản phẩm nói tự nhiên trước camera, nêu cảm nhận thật & điểm ăn tiền"),
            fmt("cam_tryon", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Thử đồ & cảm nhận", "KOC mặc thử lên dáng trực tiếp, xoay nhẹ và nhận xét form, chất liệu"),
            fmt("cam_grwm", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "GRWM (Chuẩn bị ra ngoài)", "KOC vừa chuẩn bị/phối đồ trước gương vừa trò chuyện giới thiệu sản phẩm"),
            fmt("cam_reply_cmt", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Trả lời bình luận khách", "Mở đầu gắn câu hỏi của khách hàng, KOC test trực tiếp để giải đáp thắc mắc"),
            fmt("cam_size_guide", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Hướng dẫn chọn size/màu", "KOC nêu chiều cao cân nặng, so sánh từng màu/size giúp người mua chọn chuẩn"),
            fmt("cam_top_reasons", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Top lý do nên mua", "Liệt kê 3-5 ưu điểm nổi bật nhịp nhanh, dứt khoát kèm minh họa từng điểm"),
            fmt("cam_before_after", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "So sánh Trước - Sau", "Đối chiếu trực diện vấn đề trước khi dùng và sự thay đổi sau khi dùng"),
            fmt("cam_honest_pros_cons", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Đánh giá ưu & nhược điểm", "KOC phân tích cả điểm khen lẫn điểm lưu ý tạo độ tin cậy cực cao"),
            fmt("cam_flash_sale", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Săn deal Flash Sale", "Nhịp nhanh năng lượng cao, nhấn mạnh giá hời/voucher sắp hết"),
            fmt("cam_pain_story", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Kể chuyện nỗi đau → Giải pháp", "Mở đầu bằng tình huống oái oăm đời thường rồi đưa sản phẩm ra cứu nguy"),
            fmt("cam_7days", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Review sau 7 ngày dùng", "Chia sẻ trải nghiệm thực tế sau 1 tuần sử dụng, độ bền và độ hài lòng"),
            fmt("cam_qa", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Hỏi đáp nhanh Q&A", "KOC trả lời dồn dập 3 câu hỏi phổ biến nhất về giá, chất lượng, bảo hành"),
            fmt("cam_live_clip", GROUP_KOC_CAMERA, "🗣️ KOC nói trước camera", "Chốt đơn phong cách Livestream", "KOC tương tác sôi nổi như đang livestream, ghim giỏ hàng góc trái"),

            // --- NHOM 2: KOC khong loi + nhac trend (13 dang) ---
            fmt("trend_mirror_selfie", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Selfie gương aesthetic", "KOC tạo dáng trước gương toàn thân khoe outfit/sản phẩm theo beat nhạc"),
            fmt("trend_lookbook", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Lookbook chuyển cảnh mượt", "Chuyển cảnh khớp beat nhạc qua nhiều góc quay & biểu cảm tự tin"),
            fmt("trend_outfit_swap", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Biến hình đổi outfit theo beat", "Búng tay hoặc che ống kính để biến đổi màu sắc/phong cách sản phẩm"),
            fmt("trend_spin_360", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Xoay 360° khoe form dáng", "KOC xoay 1 vòng chậm khoe trọn mặt trước, mặt sau và độ rủ/form sản phẩm"),
            fmt("trend_checkin_hanoi", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Check-in Hồ Gươm / Phố cổ HN", "KOC thả dáng tự nhiên tại phố đi bộ Hồ Gươm Hà Nội nắng nhẹ"),
            fmt("trend_checkin_saigon", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Check-in Phố đi bộ Nguyễn Huệ SG", "KOC sải bước năng động tại trung tâm Sài Gòn cùng sản phẩm"),
            fmt("trend_checkin_dalat", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Check-in Quán cafe sương Đà Lạt", "KOC chill nhẹ ở ban công gỗ ngắm rừng thông Đà Lạt cùng sản phẩm"),
            fmt("trend_checkin_danang", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Check-in Bãi biển Mỹ Khê Đà Nẵng", "KOC dạo biển nắng vàng gió mát làm nổi bật trang phục/phụ kiện"),
            fmt("trend_ootd_daily", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "OOTD đi làm / đi học", "Cảnh bước ra cửa buổi sáng với phong cách gọn gàng, thanh lịch"),
            fmt("trend_hand_transition", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Chuyển tiếp vỗ tay đổi màu", "Đưa tay che camera rồi mở ra với phân loại màu sắc mới của sản phẩm"),
            fmt("trend_slowmo_walk", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Slow-motion sải bước ngoài phố", "Camera bám theo từng bước đi chậm rãi, thần thái cuốn hút"),
            fmt("trend_cafe_chill", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Chill quán cafe cầm sản phẩm", "Ánh sáng ấm áp quán cafe, KOC ngồi thư giãn nâng niu sản phẩm"),
            fmt("trend_mix_3ways", GROUP_KOC_TREND, "🎵 KOC không lời + nhạc trend", "Mix & Match 3 cách phối đồ", "KOC phối cùng 1 sản phẩm theo 3 phong cách: đi chơi, đi làm, dạo phố"),

            // --- NHOM 3: Chi san pham / ban tay, khong lo mat (13 dang) ---
            fmt("hand_unbox", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Đập hộp ASMR (Unboxing)", "Chỉ quay đôi tay khui hộp, bóc seal gọn gàng và lấy sản phẩm ra"),
            fmt("hand_gift_wrap", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Gói quà tỉ mỉ aesthetic", "Đôi tay gói sản phẩm vào hộp giấy, thắt nơ xinh xắn góc quay từ trên xuống"),
            fmt("hand_try_pov", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Dùng thử tận tay (POV)", "Góc nhìn thứ nhất đôi tay thao tác sử dụng sản phẩm thực tế"),
            fmt("hand_hanger_swap", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Treo móc gạt chuyển màu", "Sản phẩm treo trên móc gỗ, bàn tay gạt lần lượt từng màu cho khách ngắm"),
            fmt("hand_shelf_display", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Trưng kệ gọn gàng aesthetic", "Camera trượt chậm qua kệ gỗ/kính nơi đặt sản phẩm lung linh"),
            fmt("hand_turntable", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Bàn xoay 360° studio", "Sản phẩm đặt trên bàn xoay phát sáng nhẹ quay đều phô diễn mọi góc cạnh"),
            fmt("hand_flatlay", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Flat lay sắp xếp góc chụp", "Góc chụp từ trên xuống kết hợp phụ kiện decor nổi bật sản phẩm chính"),
            fmt("hand_macro_detail", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Cận cảnh chất vải / hình in / logo", "Zoom cận siêu nét vào đường may, hình in, logo, chi tiết hoàn thiện"),
            fmt("hand_durability", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Test độ bền / co giãn / chống nước", "Đôi tay kéo giãn, nhỏ nước hoặc kiểm chứng độ chắc chắn thực tế"),
            fmt("hand_measure", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Cân đo kích thước thật", "Dùng thước dây hoặc đặt cạnh đồ vật quen thuộc để thấy kích thước thực"),
            fmt("hand_color_lineup", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Soi hàng loạt từng phân loại màu", "Xếp các phiên bản màu cạnh nhau, bàn tay chỉ rõ từng màu cho dễ chọn"),
            fmt("hand_packing", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Đóng đơn hàng gửi khách", "Bàn tay xếp sản phẩm vào túi/hộp kèm thiệp cảm ơn tạo uy tín shop"),
            fmt("hand_desk_setup", GROUP_PRODUCT_HAND, "📦 Chỉ sản phẩm / bàn tay", "Setup góc bàn / phòng ngủ chill", "Đặt sản phẩm vào không gian bàn làm việc/phòng ngủ ánh đèn ấm áp")
    );

    private final Path customFile;
    private final Object lock = new Object();

    public AffiliatePresetCatalog() {
        this.customFile = Paths.get("data", "affiliate", "custom_formats.json").toAbsolutePath();
        try {
            Files.createDirectories(customFile.getParent());
        } catch (IOException ignored) {
        }
    }

    public List<Map<String, Object>> listAllFormats() {
        List<Map<String, Object>> all = new ArrayList<>();
        for (Map<String, Object> f : BUILTIN_FORMATS) {
            all.add(new LinkedHashMap<>(f));
        }
        all.addAll(loadCustomFormats());
        return all;
    }

    public Map<String, Object> findById(String id) {
        if (id == null || id.isBlank()) return BUILTIN_FORMATS.get(0);
        for (Map<String, Object> f : listAllFormats()) {
            if (id.equals(LocalJson.getString(f, "id", ""))) {
                return f;
            }
        }
        return BUILTIN_FORMATS.get(0);
    }

    public Map<String, Object> addCustomFormat(String name, String description, String groupLabel) throws IOException {
        synchronized (lock) {
            List<Map<String, Object>> custom = loadCustomFormats();
            String id = "ai_" + System.currentTimeMillis();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("group", GROUP_CUSTOM_AI);
            item.put("groupLabel", groupLabel == null || groupLabel.isBlank() ? "🧠 Dạng mới do AI sáng tạo" : groupLabel);
            item.put("name", name);
            item.put("description", description);
            item.put("isCustom", true);
            custom.add(0, item);
            if (custom.size() > 60) custom = new ArrayList<>(custom.subList(0, 60));
            Files.writeString(customFile, LocalJson.stringify(Map.of("formats", custom)), StandardCharsets.UTF_8);
            return item;
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadCustomFormats() {
        synchronized (lock) {
            try {
                if (!Files.isRegularFile(customFile)) return new ArrayList<>();
                Map<String, Object> root = LocalJson.parseObject(Files.readString(customFile, StandardCharsets.UTF_8));
                List<Map<String, Object>> out = new ArrayList<>();
                if (root.get("formats") instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m) out.add(new LinkedHashMap<>((Map<String, Object>) m));
                    }
                }
                return out;
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }
    }

    private static Map<String, Object> fmt(String id, String group, String groupLabel, String name, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("group", group);
        m.put("groupLabel", groupLabel);
        m.put("name", name);
        m.put("description", desc);
        m.put("isCustom", false);
        return m;
    }
}
