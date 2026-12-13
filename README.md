# MusePortal Studio — Java 17 Web & Lõi Python `muse2api` (All-in-One)

Toàn bộ mã nguồn **MusePortal Studio** được gộp trọn trong **1 thư mục duy nhất**: máy chủ **Java 17** thuần (không dùng framework ngoài), giao diện Web tiếng Việt hiện đại (HTML/CSS/JS + font `BeVietnamPro`), các Studio dựng Video/Ảnh/Truyện Tranh/Affiliate AI, cùng lõi Python **`muse2api`** đặt ngay tại `./muse2api`.

---

## Tính năng chính

### 1. Sáng tạo Video & Hình ảnh AI
- **Tổng quan & Trợ lý AI nổi:** Theo dõi trạng thái lõi Python `muse2api` (`127.0.0.1:18610`), RAM/Uptime JVM, nhật ký trực tiếp; bong bóng **Chatbot AI** kéo-thả tự do, đổi linh vật và Streaming SSE.
- **Tạo Ảnh AI & Tạo Video AI:** Chọn tỉ lệ khung hình, gợi ý prompt bằng AI, định tuyến đúng tài khoản theo năng lực (`image` vs `video`), chọn tài khoản rảnh & proxy trễ thấp nhất (hoặc tự động failover).
- **Video Kịch Bản (Đạo diễn AI):** Nhập tên phim, thể loại, thông điệp (có AI viết gợi ý), số tập/thời lượng (`20s`/`30s`/`1p`/`2p`), chọn `@tag` từ Kho Nhân Vật, xem/sửa từng cảnh trước khi dựng, xuất `.srt` và ghép phim hoàn chỉnh qua `ffmpeg`.
- **Video Drama & Hài Thú Nhân Hóa (3 bước):** Thiết lập nhân vật/thú hóa (kèm nút random AI & thêm nhanh vào Kho Nhân Vật) → lên hướng twist/hướng hài → dựng cảnh & ghép tập `.mp4` + `.srt`.

### 2. Truyện Tranh AI (`ComicStudioService` + `ComicRenderer`)
- **Bước 1 — Ý tưởng → Kịch bản:** Chuyển cốt truyện thành `comic.json` chuẩn layout (`1-1-1`, `1-2`, `2-1`, `2x2`, `1-2-big`, `big-2`, `2-big`, `1-big-1`, `tall+2`, `splash`), lời thoại đặt trong ngoặc kép chuẩn dấu, hỗ trợ 10–20 trang/phần và **Viết tiếp Phần mới**.
- **Bước 2 — Sheet Nhân vật & Bối cảnh:** Quản lý đa look (`ck@look`), bối cảnh, đạo cụ, vẽ toàn bộ sheet còn thiếu song song qua nhiều tài khoản rảnh (chạy trực tiếp không qua proxy), và nút **📁+ Thêm ảnh theo chương**:
  - Kéo-thả, chọn nhiều file hoặc chọn cả thư mục (`webkitdirectory`).
  - Phân loại **5 Category** (`Người`, `Vật`, `Cảnh`, `Con vật`, `Khác`), gán theo **Chương/Phần** (`Phần 1`, `Phần 2`, `Dùng chung`), lọc ngay trên lưới Bước 2.
  - Tự tách tên, gợi ý khớp với sheet sẵn có, tự động gán vào `refs` của các trang cùng Chương (tối đa 5 refs/trang) và tùy chọn lưu thêm vào **Kho Nhân Vật**.
- **Bước 3 — Vẽ Bìa, Trang Neo & Hàng loạt:** Tham chiếu trực tiếp ảnh Sheet + Trang Neo qua các tài khoản rảnh; tự chuẩn hóa ảnh WebP sang PNG qua `ffmpeg`.
- **Bước 4 — Soát khung chữ (Proof), Webtoon Reader & Xuất bản:** Tự tách khung theo khe trắng, sửa thoại và vẽ lại từng trang, tự sinh Cards đầu/cuối/tóm tắt phần bằng font `BeVietnamPro`, đọc cuộn dọc Webtoon và xuất **ZIP / CBZ / PDF**.

### 3. Xưởng Affiliate AI & Sản xuất hàng loạt
- **Sản xuất hàng loạt & Clone Video:** Phân tích link FB Reel / YouTube Short hoặc MP4 mẫu, tách chế độ **Clone theo Video** / **Tạo Affiliate**, tùy chọn giữ nhạc gốc, sinh nhiều biến thể kèm thanh tiến trình từng sản phẩm.
- **Xưởng Affiliate AI (6 tab con):** Tạo video bán hàng KOC (39 format sẵn trong `AffiliatePresetCatalog`), **Nhảy theo trend** (Motion Transfer), **Nhạc trend** (lọc & remix audio), **Nhân vật KOC** đa góc, **Video từ prompt** (hàng loạt), và **Hàng đợi & Giám sát** thời gian thực.

### 4. Kho dữ liệu & Quản trị hệ thống
- **Kho Nhân Vật (`CharacterVaultService`):** Lưu `@tag`, phân loại (`Nhân vật`, `Động vật`, `Con vật`, `Đồ vật`, `Bối cảnh`, `Khác`), nhóm kịch bản, ảnh upload hoặc tự sinh qua Muse AI.
- **Kiến Thức (`SkillKnowledgeService`):** Đọc bộ tài liệu `.md` trong `data/skill/` để học/trích xuất hướng dẫn sản xuất nội dung bằng AI.
- **Giọng nói TTS:** Duyệt 334+ giọng đọc, nghe thử mẫu giọng và chuyển văn bản thành audio có chỉ dẫn cảm xúc.
- **Tài khoản, Proxy & Browser Antidetect (`AccountProxyRuntimeService`, `FreeProxyService`, `BrowserLauncherService`):**
  - Lưu trữ runtime bền vững tại `data/state/`, phân tách năng lực tài khoản (`video` vs `chat/image/speech`), nút Ngừng/Kích hoạt, Check Live & KeepAlive.
  - Kho Proxy miễn phí quét đa nguồn, lọc theo quốc gia, check sống/chết đa luồng qua HTTPS và chế độ **One For All (3 vòng)**.
  - Khởi chạy Chrome/Edge/Brave Antidetect theo `--remote-debugging-port`, tự nạp Cookie Muse và tự động điền TK/MK proxy.

---

## Yêu cầu hệ thống

- **Java JDK 17** (`C:\Program Files\Java\jdk-17\bin` hoặc trên `PATH`)
- **Python 3.11+ / 3.12+** và **`uv`** (để đồng bộ và chạy lõi `./muse2api/packages/backend`)
- *(Tuỳ chọn)* **`ffmpeg`** trên `PATH` hoặc dùng sẵn binary `imageio_ffmpeg` trong `./muse2api/packages/backend/.venv` (cần cho ghép video và giải mã ảnh WebP)
- *(Tuỳ chọn)* **Google Chrome / Brave / Microsoft Edge** cho tính năng Browser Antidetect

---

## Cài đặt & Khởi chạy

### 1. Cài phụ thuộc lõi Python (`muse2api`, chỉ cần lần đầu)

```powershell
cd muse2api\packages\backend
uv sync
cd ..\..\..
```

### 2. Chạy toàn bộ hệ thống từ thư mục gốc

Trên Windows, chạy bằng PowerShell:

```powershell
.\start.ps1
```

Hoặc nhấp đúp **`start.bat`**. Script sẽ tự tắt tiến trình cũ chiếm cổng `8080` (nếu có), biên dịch `src/main/java` vào `target/classes`, copy tài nguyên web/fonts và khởi chạy `MusePortalApp` (tự động bật lõi Python `./muse2api`).

Mở trình duyệt tại: **http://127.0.0.1:8080**

---

## Cấu hình (`.env`)

Sao chép `.env.example` thành `.env` khi cần đổi cổng hoặc cấu hình kết nối:

```env
PORTAL_HOST=127.0.0.1
PORTAL_PORT=8080
MUSE2API_URL=http://127.0.0.1:18610
MUSE2API_REPO=muse2api
MUSE2API_AUTO_START=true
MUSE2API_KEY=
```

---

## Kiểm thử

### Biên dịch & chạy `SelfTest` (Java 17)

```powershell
$files = (Get-ChildItem -Path src\main\java, src\test\java -Recurse -Filter *.java).FullName
javac --release 17 -encoding UTF-8 -d target\test-classes $files
java -cp target\test-classes com.museportal.SelfTest
```

### Kiểm thử lõi Python `muse2api`

```powershell
cd muse2api\packages\backend
uv run python -m unittest discover -s tests -v
```

---

## Cấu trúc thư mục

```text
custom-web-java17/
├── src/
│   ├── main/java/com/museportal/
│   │   ├── MusePortalApp.java              # Entry point HTTP server Java 17 (:8080)
│   │   ├── MuseApiProxy.java               # Router API & SSE proxy giữa Web UI và Java/Python
│   │   ├── PortalConfig.java               # Đọc cấu hình .env / mặc định nội bộ ./muse2api
│   │   ├── PythonCoreManager.java          # Quản lý tiến trình uvicorn lõi muse2api (:18610)
│   │   ├── StaticAssetHandler.java         # Phục vụ tài nguyên tĩnh & web frontend
│   │   ├── LocalJson.java                  # JSON parser/serializer thuần Java
│   │   ├── AccountProxyRuntimeService.java # Đồng bộ runtime tài khoản, proxy & SSE
│   │   ├── WorkspaceStateService.java      # Lưu lịch sử làm việc JSON bền vững
│   │   ├── FreeProxyService.java           # Cào & check proxy đa luồng qua HTTPS
│   │   ├── BrowserLauncherService.java     # Mở trình duyệt Antidetect theo port & proxy auth
│   │   ├── CharacterVaultService.java      # Kho Nhân Vật (@tag, ảnh tham chiếu)
│   │   ├── SkillKnowledgeService.java      # Nạp Skill .md & AI hỗ trợ kiến thức
│   │   ├── ScriptStudioService.java        # Kịch bản phim, Drama, Hài thú & ghép ffmpeg
│   │   ├── BatchStudioService.java         # Sản xuất hàng loạt & Clone video FB/YT
│   │   ├── AffiliatePresetCatalog.java     # Danh mục 39 format video Affiliate KOC
│   │   ├── AffiliateStudioService.java     # Xưởng Affiliate AI (KOC, Dance, Music, Batch)
│   │   ├── ComicStudioService.java         # Truyện Tranh AI + batch sheet theo Chương/Category
│   │   └── ComicRenderer.java              # Tách khung Proof, sinh Cards, xuất ZIP/CBZ/PDF & WebP→PNG
│   ├── main/resources/
│   │   ├── web/                            # index.html, styles.css, app.js, affiliate.js, comic.js
│   │   └── fonts/                          # BeVietnamPro (Black, ExtraBold, SemiBold + OFL.txt)
│   └── test/java/com/museportal/
│       └── SelfTest.java                   # Unit tests thuần Java 17
├── muse2api/                               # Lõi Python FastAPI, WSS pool, extension & pytest
├── data/                                   # Dữ liệu runtime cục bộ (đã gitignore, không push GitHub)
├── pom.xml                                 # Cấu hình Maven Java 17
├── start.ps1 / start.bat                   # Script biên dịch & khởi chạy nhanh
├── .env.example                            # Biến môi trường mẫu
└── .gitignore
```
