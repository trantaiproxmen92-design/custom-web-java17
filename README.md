# MusePortal Studio — Java 17 Web & Lõi Python `muse2api` (All-in-One)

Toàn bộ mã nguồn **MusePortal Studio** được gộp trọn trong **1 thư mục duy nhất**: máy chủ **Java 17** thuần (không dùng framework ngoài), giao diện Web tiếng Việt hiện đại (HTML/CSS/JS + font `BeVietnamPro`), các Studio dựng Video/Ảnh/Truyện Tranh/Affiliate AI, cùng lõi Python **`muse2api`** đặt ngay tại `./muse2api`.

---

## Tính năng chính

### 1. Sáng tạo Video & Hình ảnh AI
- **Tổng quan & Trợ lý AI nổi:** Theo dõi trạng thái lõi Python `muse2api` (`127.0.0.1:18610`), RAM/Uptime JVM, nhật ký trực tiếp; bong bóng **Chatbot AI** kéo-thả tự do, nhìn theo trỏ chuột, đổi linh vật và Streaming SSE.
- **Tạo Ảnh AI & Tạo Video AI:** Chọn tỉ lệ khung hình, gợi ý prompt bằng AI, định tuyến đúng tài khoản theo năng lực (`image` vs `video`), chọn tài khoản rảnh & proxy trễ thấp nhất (hoặc tự động failover).
- **Video Kịch Bản (Đạo diễn AI):** Nhập tên phim, thể loại, thông điệp (có AI viết gợi ý), số tập/thời lượng (`20s`/`30s`/`1p`/`2p`), chọn `@tag` từ Kho Nhân Vật, xem/sửa từng cảnh trước khi dựng, xuất `.srt` và ghép phim hoàn chỉnh qua `ffmpeg`.
- **Video Drama & Hài Thú Nhân Hóa (3 bước):** Thiết lập nhân vật/thú hóa (kèm nút random AI & thêm nhanh vào Kho Nhân Vật) → lên hướng twist/hướng hài → dựng cảnh & ghép tập `.mp4` + `.srt`, tự động lưu lịch sử JSON theo tab.

### 2. Truyện Tranh AI (`ComicStudioService` + `ComicRenderer`)
- **Wizard 4 Bước kèm Badge tiến độ:** Theo dõi realtime số trang, sheet hoàn tất, trang hoàn tất và số lỗi OCR ngay trên thanh điều hướng (`#cmStepBadge1..4`).
- **Bước 1 — Ý tưởng → Kịch bản:**
  - Nút **✨ AI gợi ý ý tưởng**, chuyển cốt truyện thành `comic.json` chuẩn layout (`1-1-1`, `1-2`, `2-1`, `2x2`, `1-2-big`, `big-2`, `2-big`, `1-big-1`, `tall+2`, `splash`), lời thoại đặt trong ngoặc kép chuẩn dấu, hỗ trợ **4–28 trang/phần**, thêm/xóa/đảo trang (`↑`/`↓`), chip `refs` bấm trực tiếp và **Viết tiếp Phần mới** (bằng AI hoặc khung trống) + xóa Phần cuối.
  - Bộ preset thể loại **3D Donghua / Huyền huyễn / Tiên hiệp / Hệ thống** kèm từ khóa tình huống bấm chọn nhanh.
  - Kiểm tra kịch bản Preflight realtime (thoại > 12 từ, thiếu/sai `refs`, lệch số khung layout) kèm nút nhảy thẳng tới từng trang.
- **Bước 2 — Sheet Nhân vật & Bối cảnh:**
  - Quản lý đa look (`ck@look`), bối cảnh, đạo cụ với 4 trạng thái (`Chờ vẽ`, `⏳ Đang vẽ`, `Đã có`, `❌ Lỗi`) + nút **↻ Vẽ lại Sheet lỗi**; vẽ toàn bộ sheet còn thiếu song song qua nhiều tài khoản rảnh (chạy trực tiếp không qua proxy).
  - Modal **✏️ Sửa Sheet / + Look mới**, xóa sheet, và nút **💾 Kho NV** lưu ngược sheet sang Kho Nhân Vật dùng chung.
  - Nút **📁+ Thêm ảnh theo chương**: kéo-thả, chọn nhiều file hoặc cả thư mục (`webkitdirectory`), phân loại **5 Category** (`Người`, `Vật`, `Cảnh`, `Con vật`, `Khác`), tự gán vào `refs` theo Chương và đồng bộ Kho Nhân Vật.
- **Bước 3 — Vẽ Bìa, Trang Neo & So sánh Trước/Sau:**
  - Tham chiếu trực tiếp ảnh Sheet + Trang Neo qua nhiều tài khoản rảnh; đặt bất kỳ trang nào làm **⭐ Trang Neo**; hỗ trợ Lightbox phóng to so sánh **Trước / Sau** (`prevUrl`), modal **↻ Sửa & Vẽ lại trang** (chỉnh layout/refs/thoại + `redoNote` + kẹp ảnh cũ giữ bố cục), nút **↻ Vẽ lại Trang lỗi** và chuẩn hóa ảnh WebP → PNG qua `ffmpeg`.
- **Bước 4 — Proof, AI OCR Soát chữ & Xuất bản:**
  - Dò cắt khung theo khe trắng (Proof), chạy **🤖 AI Soát chữ OCR** đa phương thức đối chiếu từng bóng thoại tiếng Việt và vẽ lại hàng loạt trang lỗi chữ.
  - Tự sinh Cards Phần bằng font `BeVietnamPro`, đọc **Webtoon Reader**, xuất **Ảnh Cuộn Dọc (Long-Strip PNG)**, **Video Truyện MP4** (giọng đọc Muse TTS + hiệu ứng Pan/Zoom Ken Burns `ffmpeg` + burn-in phụ đề `.srt`), **ZIP / CBZ / PDF**.

### 3. Xưởng Affiliate AI & Sản xuất hàng loạt
- **Sản xuất hàng loạt & Clone Video:** Phân tích link FB Reel / YouTube Short hoặc MP4 mẫu, tách chế độ **Clone theo Video** / **Tạo Affiliate**, tùy chọn giữ nhạc gốc, sinh nhiều biến thể kèm thanh tiến trình từng sản phẩm.
- **Xưởng Affiliate AI (6 tab con):** Tạo video bán hàng KOC (39 format sẵn trong `AffiliatePresetCatalog`), **Nhảy theo trend** (Motion Transfer), **Nhạc trend** (lọc & remix audio), **Nhân vật KOC** đa góc, **Video từ prompt** (hàng loạt), và **Hàng đợi & Giám sát** thời gian thực.

### 4. Kho dữ liệu, Tài khoản, Proxy & Browser Antidetect
- **Kho Nhân Vật (`CharacterVaultService`):** Lưu `@tag`, phân loại (`Nhân vật`, `Động vật`, `Con vật`, `Đồ vật`, `Bối cảnh`, `Khác`), nhóm kịch bản, ảnh upload hoặc tự sinh qua Muse AI.
- **Kiến Thức (`SkillKnowledgeService`):** Đọc bộ tài liệu `.md` trong `data/skill/` để học và áp dụng trực tiếp vào chủ đề sáng tạo.
- **Giọng nói TTS:** Duyệt 334+ giọng đọc, nghe thử mẫu giọng và chuyển văn bản thành audio có chỉ dẫn cảm xúc.
- **Quản lý Tài khoản Muse (`AccountProxyRuntimeService`):**
  - Lưu trữ runtime bền vững tại `data/state/`, phân tách năng lực tài khoản (`video` vs `chat/image/speech`), nút **⏸ Ngừng / ▶ Kích hoạt**, Check Live, KeepAlive hàng loạt và cập nhật Quota.
  - Nút **🍪 Sửa Cookie** chỉnh sửa trực tiếp `Cookie Header` & tên gợi nhớ (hỗ trợ cả online và lưu offline chờ đồng bộ), sao chép nhanh và tự kiểm tra kết nối ngay sau khi lưu.
- **Quản lý Proxy & Kho Proxy Miễn Phí (`FreeProxyService`, `proxy_utils.py`, `muse_wss.py`):**
  - Hỗ trợ `http`, `https` (vượt lỗi chứng chỉ tự ký/lệch IP ở lớp proxy trong cả HTTP & WSS `hatch.metaaivm.com`), `socks5`, `socks5h`, `socks4`.
  - Tự động dò chuyển giao thức sang `socks5h` / `https` / `socks4` khi proxy `http://` trả lỗi `BadStatusLine` sai giao thức; ngăn sync ngược bản cũ vào SQLite.
  - Kiểm tra sống/chết đa tầng (**`ipinfo.io` + thông thẳng `https://muse.ai/api/session`**) để loại bỏ chính xác proxy bị Muse chặn/WAF/TLS.
  - Kho Proxy miễn phí hỗ trợ quét đa nguồn, **📂 Load từ Local** (nạp `data/nap-json-proxy/*.{json,txt}` chuẩn JSON mảng `proxy5`, JSON object hoặc TXT), **📄 Chọn file** trực tiếp từ máy và chế độ **🔥 One For All (3 vòng)**.
- **Browser Antidetect + `LocalProxyRelay`:** Khởi chạy Chrome/Edge/Brave theo `--remote-debugging-port` và profile riêng từng tài khoản, mở relay loopback `127.0.0.1` tự xử lý auth upstream (`Basic` cho HTTP/HTTPS, `RFC 1929` cho SOCKS5/SOCKS5H) để trình duyệt không bao giờ bật popup hỏi mật khẩu proxy.

---

## Yêu cầu hệ thống

- **Java JDK 17** (`C:\Program Files\Java\jdk-17\bin` hoặc trên `PATH`)
- **Python 3.11+ / 3.12+** và **`uv`** (để đồng bộ và chạy lõi `./muse2api/packages/backend`)
- *(Tuỳ chọn)* **`ffmpeg`** trên `PATH` (cần cho **Xuất Video Truyện MP4**, ghép video, và giải mã ảnh WebP) hoặc `imageio_ffmpeg` trong `.venv`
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

Hoặc nhấp đúp **`start.bat`**. Script sẽ tự tắt tiến trình cũ chiếm cổng `8080` (`PORTAL_PORT`) và `18610` (`MUSE2API_PORT`) nếu có, biên dịch `src/main/java` vào `target/classes`, copy tài nguyên web/fonts và khởi chạy `MusePortalApp` (tự động bật lõi Python `./muse2api`).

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
$mainFiles = (Get-ChildItem -Path src\main\java -Recurse -Filter *.java).FullName
javac --release 17 -encoding UTF-8 -d target\classes $mainFiles
Copy-Item -Path src\main\resources\* -Destination target\classes -Recurse -Force
$testFiles = (Get-ChildItem -Path src\test\java -Recurse -Filter *.java).FullName
javac --release 17 -encoding UTF-8 -cp target\classes -d target\test-classes $testFiles
java -cp "target\test-classes;target\classes" com.museportal.SelfTest
```

### Kiểm thử lõi Python `muse2api`

```powershell
cd muse2api\packages\backend
.\.venv\Scripts\python.exe -m unittest discover -s tests -v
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
│   │   ├── LocalProxyRelay.java            # Loopback auth proxy relay (HTTP Basic / SOCKS5 RFC 1929)
│   │   ├── AccountProxyRuntimeService.java # Đồng bộ runtime tài khoản, cookie, proxy & SSE
│   │   ├── WorkspaceStateService.java      # Lưu lịch sử làm việc JSON bền vững
│   │   ├── FreeProxyService.java           # Cào, load local & check proxy đa luồng (+ Muse AI)
│   │   ├── BrowserLauncherService.java     # Mở trình duyệt Antidetect theo port & LocalProxyRelay
│   │   ├── CharacterVaultService.java      # Kho Nhân Vật (@tag, ảnh tham chiếu)
│   │   ├── SkillKnowledgeService.java      # Nạp Skill .md & AI hỗ trợ kiến thức
│   │   ├── ScriptStudioService.java        # Kịch bản phim, Drama, Hài thú & ghép ffmpeg
│   │   ├── BatchStudioService.java         # Sản xuất hàng loạt & Clone video FB/YT
│   │   ├── AffiliatePresetCatalog.java     # Danh mục 39 format video Affiliate KOC
│   │   ├── AffiliateStudioService.java     # Xưởng Affiliate AI (KOC, Dance, Music, Batch)
│   │   ├── ComicStudioService.java         # Truyện Tranh AI 4 bước, OCR Proof & Video MP4
│   │   └── ComicRenderer.java              # Tách khung Proof, Cards, ZIP/CBZ/PDF/Strip & Pan/Zoom MP4
│   ├── main/resources/
│   │   ├── web/                            # index.html, styles.css, app.js, affiliate.js, comic.js
│   │   └── fonts/                          # BeVietnamPro (Black, ExtraBold, SemiBold + OFL.txt)
│   └── test/java/com/museportal/
│       └── SelfTest.java                   # Unit tests thuần Java 17
├── muse2api/                               # Lõi Python FastAPI, WSS pool, HTTPS/SOCKS5 proxy & tests
├── data/                                   # Dữ liệu runtime cục bộ (đã gitignore, không push GitHub)
├── pom.xml                                 # Cấu hình Maven Java 17
├── start.ps1 / start.bat                   # Script dọn cổng, biên dịch & khởi chạy nhanh
├── .env.example                            # Biến môi trường mẫu
└── .gitignore
```
