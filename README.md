# MusePortal — Giao diện Web Java 17 thuần Tiếng Việt + Lõi Python `muse2api`

Ứng dụng web viết bằng **Java 17** (không phụ thuộc framework nặng) kết hợp trực tiếp với lõi xử lý Python **`muse2api`** nằm sẵn trong thư mục `./muse2api`. Giao diện thuần Tiếng Việt hiện đại, hỗ trợ chế độ **Sáng / Tối** và tích hợp đầy đủ các studio AI cùng hệ thống quản trị Proxy / Tài khoản / Antidetect.

---

## Tính năng nổi bật

- **Tổng quan & Điều khiển Lõi Python:** Tự động khởi chạy, dừng, khởi động lại lõi Python `muse2api` (`127.0.0.1:18610`), theo dõi RAM/Uptime JVM Java 17 và xem nhật ký (log) lõi Python trực tiếp.
- **Trò chuyện AI (Chat Studio):** Phản hồi trực tiếp theo thời gian thực (**Streaming SSE**), chọn mô hình (`muse-spark`, `gpt-4o`, `claude-*`...), System Prompt và Temperature.
- **Tạo Ảnh AI & Tạo Video AI:**
  - Sinh ảnh theo tỉ lệ khung hình (`1:1`, `16:9`, `9:16`, `4:3`, `3:4`).
  - Tạo video AI hỗ trợ chọn Tài khoản / Proxy thủ công hoặc **Tự động dùng proxy rảnh có độ trễ thấp nhất + tự động failover**, theo dõi `session_id`, nút **Mở đoạn chat trên Browser** và **Tạo lại (Retry)**.
- **🎭 Kho Nhân Vật:**
  - Lưu trữ bền vững (`data/characters/`) theo **Tên gợi nhớ**, **`@tag`**, **Phân loại** (`Nhân vật`, `Đồ vật`, `Con vật`, `Bối cảnh`), **Nhóm kịch bản** (`Phim ngắn`...), mô tả chi tiết và ảnh tham chiếu (upload từ máy hoặc **tự động tạo bằng Muse AI**).
  - Bấm vào ảnh để xem phóng to kèm giới thiệu chi tiết nhân vật.
- **🎞️ Video Kịch Bản (Đạo diễn AI):**
  - Chọn **TÊN PHIM**, **Thể loại** (Chính kịch, Hài hước, Kinh dị, Lịch sử, Hoạt hình, Sci-Fi...), **Số lượng tập**, **Thời lượng** (`20s` / `30s` / `1p` = 6 cảnh × 10s / `2p`), **Thông điệp** (có nút **✨ AI viết thông điệp**), chọn nhiều `@tag` nhân vật và cách giữ đồng nhất nhân vật.
  - AI tự lên kịch bản chi tiết từng cảnh (mốc giây, thẻ tên phim đầu tập, thoại nhịp 4–5 chữ/giây, phụ đề chuẩn dấu, câu gợi tò mò cuối tập) + tự sinh ảnh cho nhân vật thiếu.
  - Giao diện **Chờ người dùng duyệt** (chỉnh sửa trực tiếp trước khi render), xuất phụ đề **`.srt`** và ghép thành 1 tập hoàn chỉnh bằng **`ffmpeg`**.
- **🎙️ Giọng nói TTS:** Duyệt 334+ giọng đọc, nghe thử mẫu giọng và chuyển văn bản thành MP3/WAV có chỉ dẫn cảm xúc.
- **🔑 Quản lý Tài khoản, Proxy & Kho Proxy Miễn Phí:**
  - Gắn Proxy trực tiếp cho từng tài khoản (hoặc tự động lấy proxy xịn nhất), nút **Ngừng / Kích hoạt**, kiểm tra kết nối, KeepAlive, cập nhật Quota.
  - **Kho Proxy Miễn Phí** quét từ 15 nguồn công khai (`http`/`https`), lọc theo quốc gia, **Check sống/chết đa luồng (400 luồng)** qua **HTTPS (`ipinfo.io` / fallback `muse.ai`)**, thanh tiến trình `%`, xóa proxy chết, và chế độ **🔥 One For All (3 vòng)**.
- **🌐 Browser Antidetect theo Port & Profile:**
  - Mở Chrome/Edge/Brave theo `--remote-debugging-port` với profile cố định từng tài khoản (`data/browser-profiles/`), giả lập WebGL, AudioContext, Canvas, Screen, Timezone theo quốc gia proxy, chặn rò rỉ WebRTC, tự động nạp Cookie Muse và **tự động truyền TK/MK proxy (`onAuthRequired`)**.

---

## Yêu cầu hệ thống

- **Java JDK 17** trở lên (`javac`, `java`)
- **Python 3.12+** và **`uv`** (để tự động cài và chạy lõi Python trong `./muse2api/packages/backend`)
- *(Tuỳ chọn)* **Google Chrome / Brave / Microsoft Edge** (cho tính năng Browser Antidetect) và **`ffmpeg`** (cho tính năng ghép video cả tập)

---

## Cài đặt & Khởi chạy nhanh

### 1. Cài đặt phụ thuộc lõi Python (lần đầu)

```powershell
cd muse2api\packages\backend
uv sync
```

### 2. Chạy ứng dụng Web Java 17

Trên Windows, nhấp đúp **`start.bat`** hoặc chạy từ terminal tại thư mục gốc:

```bat
start.bat
```

Hoặc bằng PowerShell:

```powershell
.\start.ps1
```

Sau khi khởi chạy, mở trình duyệt tại: **http://127.0.0.1:8080**

---

## Cấu hình (`.env`)

Sao chép `.env.example` thành `.env` nếu muốn tùy chỉnh:

```env
PORTAL_HOST=127.0.0.1
PORTAL_PORT=8080
MUSE2API_URL=http://127.0.0.1:18610
MUSE2API_REPO=muse2api
MUSE2API_AUTO_START=true
MUSE2API_KEY=
```

---

## Cấu trúc thư mục

```text
custom-web-java17/
├── src/main/java/com/museportal/   # Mã nguồn máy chủ Java 17, Proxy API, Kho Nhân Vật, Kịch Bản, Browser Antidetect
├── src/main/resources/web/         # Giao diện Web thuần Tiếng Việt (HTML / CSS / JS)
├── src/test/java/com/museportal/   # SelfTest kiểm thử tự động
├── muse2api/                       # Lõi Python FastAPI + WSS cho muse.ai
├── pom.xml                         # Cấu hình Maven Java 17
├── start.bat / start.ps1           # Script biên dịch & khởi chạy nhanh
└── .env.example                    # Cấu hình mẫu
```
