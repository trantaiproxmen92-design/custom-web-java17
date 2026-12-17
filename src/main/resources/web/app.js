(() => {
  const TAB_META = {
    dashboard: ["Tổng quan hệ thống", "Giám sát cầu nối Java 17 và lõi Python muse2api"],
    image: ["Tạo Ảnh AI", "Biến ý tưởng thành hình ảnh chất lượng cao"],
    video: ["Tạo Video AI", "Tạo video từ mô tả văn bản và theo dõi tiến trình"],
    "script-video": ["Video Kịch Bản", "Đạo diễn AI lên kịch bản 6 cảnh × 10s, duyệt nhân vật & xuất tập phim"],
    drama: ["Video Drama (3 Bước)", "Thiết lập → Hướng Twist → Sản xuất & Ghép tập với AI"],
    "animal-comedy": ["Hài Thú Nhân Hóa (3 Bước)", "Đúc thú & Thiết lập → Hướng hài → Dựng cảnh & Ghép phim"],
    comic: ["Truyện Tranh AI (5 Bước)", "Core comic-skill · Nhân vật đa Look · Bóng thoại TV · Proof · Hoạt hình AI"],
    batch: ["Sản xuất hàng loạt", "Tự động Clone video FB Reel / YouTube Short hoặc bật Tạo Affiliate theo danh sách sản phẩm"],
    "aff-sales": ["Xưởng Affiliate AI · Tạo video bán hàng", "Bóc link TikTok Shop/Shopee · AI soi từng màu · 39 dạng video · Chạy A-Z"],
    "aff-dance": ["Xưởng Affiliate AI · Nhảy theo trend", "Quét trend nhảy VN · 1-3 KOC · Mặc đúng sản phẩm · Nối mượt tới 60s"],
    "aff-music": ["Xưởng Affiliate AI · Nhạc trend", "Kho nhạc thương mại · Cắt điệp khúc 15s/30s · Đổi nhạc tức thì (< 2s)"],
    "aff-koc": ["Xưởng Affiliate AI · Nhân vật KOC", "KOC ảo người Việt theo kênh · Character Sheet đa góc · Giọng nói riêng"],
    "aff-prompt": ["Xưởng Affiliate AI · Video từ prompt", "A/B testing hàng loạt prompt · Dùng chung ảnh SP & KOC"],
    "aff-queue": ["Xưởng Affiliate AI · Hàng đợi & Giám sát", "Tiến độ DAG Real-time SSE · Sửa/Retry từng cảnh · Tải ZIP"],
    characters: ["Kho Nhân Vật", "Lưu trữ nhân vật, @tag, ảnh tham chiếu và nhóm kịch bản"],
    knowledge: ["Kiến Thức & Skill", "Học hướng dẫn từ data/skill và áp dụng trực tiếp vào chủ đề"],
    tts: ["Giọng nói TTS", "334+ giọng đọc đa ngôn ngữ, hỗ trợ chỉ dẫn cảm xúc"],
    accounts: ["Tài khoản & Proxy", "Quản lý kho tài khoản Muse, Quota và Proxy"],
    tasks: ["Tác vụ & Media", "Lịch sử xử lý và thư viện tệp đã tạo"],
    settings: ["Cài đặt hệ thống", "Cấu hình cầu nối Java 17 - Python và API Key"]
  };

  const state = {
    chatHistory: [],
    voices: [],
    pythonHealthy: false
  };

  const $ = (id) => document.getElementById(id);

  async function getFreeConcurrency(capability = "video") {
    try {
      const c = await apiJson("/api/admin/concurrency");
      const n = Number(c?.[capability] || c?.totalEnabled || 1);
      return Math.max(1, Math.min(32, n));
    } catch {
      return 4;
    }
  }

  async function runWithConcurrency(indices, concurrency, workerFn, stopCheckFn = null) {
    const queue = [...indices];
    const limit = Math.max(1, Math.min(concurrency, queue.length || 1));
    const runners = Array.from({ length: limit }, async () => {
      while (queue.length > 0) {
        if (stopCheckFn && stopCheckFn()) return;
        const idx = queue.shift();
        await workerFn(idx);
      }
    });
    await Promise.all(runners);
  }

  function toast(msg, type = "info") {
    const box = $("toastContainer");
    const el = document.createElement("div");
    el.className = `toast ${type}`;
    el.textContent = msg;
    box.appendChild(el);
    setTimeout(() => el.remove(), 4200);
  }

  const progressTimers = {};
  function startProgress(prefix, label, initialPct = 10) {
    const box = $(`${prefix}ProgressBox`);
    const txt = $(`${prefix}ProgressText`);
    const pctEl = $(`${prefix}ProgressPct`);
    const fill = $(`${prefix}ProgressFill`);
    if (!box || !fill) return;
    if (progressTimers[prefix]) clearInterval(progressTimers[prefix]);
    box.classList.remove("hidden");
    let cur = initialPct;
    if (txt) txt.textContent = label || "Đang xử lý...";
    if (pctEl) pctEl.textContent = cur + "%";
    fill.style.width = cur + "%";
    progressTimers[prefix] = setInterval(() => {
      if (cur < 88) {
        cur += Math.max(1, Math.round((90 - cur) * 0.12));
        if (cur > 88) cur = 88;
        if (pctEl) pctEl.textContent = cur + "%";
        fill.style.width = cur + "%";
      }
    }, 650);
  }

  function updateProgress(prefix, pct, label) {
    const box = $(`${prefix}ProgressBox`);
    const txt = $(`${prefix}ProgressText`);
    const pctEl = $(`${prefix}ProgressPct`);
    const fill = $(`${prefix}ProgressFill`);
    if (!box || !fill) return;
    box.classList.remove("hidden");
    const safePct = Math.max(0, Math.min(100, Math.round(pct)));
    if (label && txt) txt.textContent = label;
    if (pctEl) pctEl.textContent = safePct + "%";
    fill.style.width = safePct + "%";
  }

  function finishProgress(prefix, ok = true, label = "") {
    if (progressTimers[prefix]) {
      clearInterval(progressTimers[prefix]);
      delete progressTimers[prefix];
    }
    const box = $(`${prefix}ProgressBox`);
    const txt = $(`${prefix}ProgressText`);
    const pctEl = $(`${prefix}ProgressPct`);
    const fill = $(`${prefix}ProgressFill`);
    if (!box || !fill) return;
    if (ok) {
      if (txt) txt.textContent = label || "Hoàn tất!";
      if (pctEl) pctEl.textContent = "100%";
      fill.style.width = "100%";
      setTimeout(() => box.classList.add("hidden"), 2500);
    } else {
      if (txt) txt.textContent = label || "Thất bại";
    }
  }

  async function apiJson(url, options = {}) {
    const res = await fetch(url, {
      headers: { "Content-Type": "application/json", ...(options.headers || {}) },
      ...options
    });
    const text = await res.text();
    let data = {};
    try { data = text ? JSON.parse(text) : {}; } catch { data = { raw: text }; }
    if (!res.ok) {
      const errMsg = data?.error?.message || data?.error || data?.detail || `Lỗi HTTP ${res.status}`;
      throw new Error(typeof errMsg === "string" ? errMsg : JSON.stringify(errMsg));
    }
    return data;
  }

  // --- Điều hướng Tab & Theme ---
  function switchTab(tabId, skipSave = false) {
    if (!tabId) return;
    document.querySelectorAll(".nav-item").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.tab === tabId);
    });
    document.querySelectorAll(".tab-panel").forEach((panel) => {
      panel.classList.toggle("active", panel.id === `tab-${tabId}`);
    });
    const [title, sub] = TAB_META[tabId] || ["MusePortal", ""];
    $("pageTitle").textContent = title;
    $("pageSubtitle").textContent = sub;
    $("sidebar").classList.remove("open");

    if (!skipSave) {
      saveWorkspaceState({ activeTab: tabId });
    }

    if (tabId === "dashboard") refreshSystemAndDashboard();
    if (tabId === "image") { loadImageSelectors(); loadCharacters(); loadImageHistory(); loadProxyShield(false); }
    if (tabId === "video") { loadVideoSelectors(); loadProxyShield(false); }
    if (tabId === "characters") loadCharacters();
    if (tabId === "knowledge") { loadKnowledgeSkills(); loadKnowledgeHistory(); }
    if (tabId === "script-video") { loadCharacters(); loadScriptVideoSelectors(); loadSavedScripts(); loadProxyShield(false); }
    if (tabId === "drama") { loadCharacters().then(renderDramaTagPicker); }
    if (tabId === "animal-comedy") { loadCharacters().then(renderAnimalTagPicker); }
    if (tabId === "comic") { loadCharacters(); }
    if (tabId === "batch") { loadCharacters().then(renderBatchCharPicker); loadBatchVoices(); loadBatchHistory(); }
    if (tabId === "tts" && state.voices.length === 0) loadVoices();
    if (tabId === "accounts") { loadAccounts(); loadProxies(); loadGoogleAccounts(); loadProxyShield(false); }
    if (tabId === "tasks") { loadPortalTasks(); loadMediaLibrary(); }
    if (tabId === "settings") loadSettings();
    window.dispatchEvent(new CustomEvent("muse:tab", { detail: tabId }));
  }

  document.querySelectorAll(".nav-item").forEach((btn) => {
    btn.addEventListener("click", () => switchTab(btn.dataset.tab));
  });

  $("mobileMenuBtn").addEventListener("click", () => {
    $("sidebar").classList.toggle("open");
  });

  $("themeToggleBtn").addEventListener("click", () => {
    const cur = document.documentElement.getAttribute("data-theme") || "dark";
    const next = cur === "dark" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", next);
    localStorage.setItem("muse_theme", next);
  });
  const savedTheme = localStorage.getItem("muse_theme");
  if (savedTheme) document.documentElement.setAttribute("data-theme", savedTheme);

  // --- Hiệu ứng Tuyết rơi Mùa Đông ---
  (() => {
    const canvas = $("snowCanvas");
    const toggleBtn = $("snowToggleBtn");
    if (!canvas || !toggleBtn) return;
    const ctx = canvas.getContext("2d");
    let snowEnabled = localStorage.getItem("muse_snow") === "1";
    let flakes = [];

    function resize() {
      canvas.width = window.innerWidth;
      canvas.height = window.innerHeight;
    }
    window.addEventListener("resize", resize);
    resize();

    for (let i = 0; i < 55; i++) {
      flakes.push({
        x: Math.random() * canvas.width,
        y: Math.random() * canvas.height,
        r: 1.2 + Math.random() * 2.6,
        vy: 0.45 + Math.random() * 1.1,
        vx: (Math.random() - 0.5) * 0.45,
        a: 0.25 + Math.random() * 0.55
      });
    }

    function updateLabel() {
      toggleBtn.textContent = snowEnabled ? "✨ Hiệu ứng nền: Bật" : "✨ Hiệu ứng nền: Tắt";
      canvas.style.display = snowEnabled ? "block" : "none";
      if (snowEnabled && !rafStarted) {
        rafStarted = true;
        requestAnimationFrame(tick);
      }
    }
    let rafStarted = false;
    updateLabel();

    toggleBtn.addEventListener("click", () => {
      snowEnabled = !snowEnabled;
      localStorage.setItem("muse_snow", snowEnabled ? "1" : "0");
      updateLabel();
    });

    function tick() {
      if (!snowEnabled) {
        rafStarted = false;
        return;
      }
      ctx.clearRect(0, 0, canvas.width, canvas.height);
        for (const f of flakes) {
          f.y += f.vy;
          f.x += f.vx + Math.sin(f.y * 0.015) * 0.25;
          if (f.y > canvas.height) { f.y = -6; f.x = Math.random() * canvas.width; }
          if (f.x > canvas.width) f.x = 0;
          if (f.x < 0) f.x = canvas.width;
          ctx.beginPath();
          ctx.arc(f.x, f.y, f.r, 0, Math.PI * 2);
          ctx.fillStyle = `rgba(224, 242, 254, ${f.a})`;
          ctx.fill();
      }
      requestAnimationFrame(tick);
    }
  })();

  // --- 1. Tổng quan & Điều khiển Lõi Python ---
  async function refreshSystemAndDashboard() {
    try {
      const sys = await apiJson("/api/system/status");
      const py = sys.python || {};
      const jv = sys.java || {};
      state.pythonHealthy = !!py.healthy;

      $("javaBadge").textContent = `Java ${jv.version || "17"}`;
      $("statJavaHeap").textContent = `${jv.heapUsedMb ?? 0} / ${jv.heapMaxMb ?? 0} MB`;
      $("statJavaUptime").textContent = `Thời gian chạy: ${jv.uptimeSeconds ?? 0} giây`;

      $("pyDot").className = `dot ${py.healthy ? "dot-ok" : "dot-err"}`;
      $("pyStatusLabel").textContent = py.healthy ? "Lõi Python: Đang chạy" : "Lõi Python: Chưa kết nối";
      $("statPyHealth").textContent = py.healthy ? "Hoạt động tốt" : "Chưa kết nối";
      $("statPyUrl").textContent = py.pythonBaseUrl || "";
      $("quickStartPythonBtn").classList.toggle("hidden", !!py.healthy);

      $("systemInfoList").innerHTML = `
        <div class="info-row"><span>Cổng Web Java 17</span><strong>${jv.portalUrl || ""}</strong></div>
        <div class="info-row"><span>Lõi Python (muse2api)</span><strong>${py.pythonBaseUrl || ""}</strong></div>
        <div class="info-row"><span>Thư mục Repo</span><code>${py.museRepoPath || ""}</code></div>
        <div class="info-row"><span>Quản lý bởi Java</span><strong>${py.managedByJava ? "Có (Tự quản lý)" : "Bên ngoài / Chưa bật"}</strong></div>
      `;

      // Populate settings form too
      $("cfgPythonUrl").value = py.pythonBaseUrl || "";
      $("cfgRepoPath").value = py.museRepoPath || "";
      $("cfgAutoStart").checked = !!py.autoStartPython;

      if (py.healthy) {
        try {
          const dash = await apiJson("/api/admin/dashboard");
          const accTotal = dash?.pool?.total_accounts ?? dash?.total_accounts ?? dash?.accounts?.total ?? "--";
          const accReady = dash?.pool?.healthy_accounts ?? dash?.healthy_accounts ?? dash?.accounts?.healthy ?? "--";
          const taskTotal = dash?.tasks?.total ?? dash?.total_tasks ?? "--";
          const proxyTotal = dash?.proxies?.total ?? dash?.total_proxies ?? "--";
          const proxyAlive = dash?.proxies?.alive;
          $("statAccounts").textContent = `${accReady} / ${accTotal}`;
          $("statTasks").textContent = `${taskTotal} tác vụ`;
          $("statProxies").textContent = proxyAlive != null
            ? `Tổng số Proxy: ${proxyTotal} (${proxyAlive} sống)`
            : `Tổng số Proxy: ${proxyTotal}`;
        } catch {
          // ignore partial dashboard errors
        }
      } else {
        $("statAccounts").textContent = "--";
        $("statTasks").textContent = "--";
        $("statProxies").textContent = "Cần bật lõi Python";
      }
    } catch (e) {
      toast("Không đọc được trạng thái hệ thống: " + e.message, "err");
    }
    refreshPythonLogs();
  }

  async function refreshPythonLogs() {
    try {
      const data = await apiJson("/api/system/python/logs");
      const lines = data.logs || [];
      const box = $("pythonLogBox");
      box.textContent = lines.length ? lines.join("\n") : "Chưa có nhật ký nào từ tiến trình Python.";
      box.scrollTop = box.scrollHeight;
    } catch {
      // ignore
    }
  }

  async function controlPython(action) {
    try {
      const res = await apiJson(`/api/system/python/${action}`, { method: "POST" });
      toast(res.message || "Đã thực hiện lệnh.", res.ok ? "ok" : "err");
      setTimeout(refreshSystemAndDashboard, 1200);
    } catch (e) {
      toast(e.message, "err");
    }
  }

  $("btnPyStart").addEventListener("click", () => controlPython("start"));
  $("quickStartPythonBtn").addEventListener("click", () => controlPython("start"));
  $("btnPyRestart").addEventListener("click", () => controlPython("restart"));
  $("btnPyStop").addEventListener("click", () => controlPython("stop"));
  $("btnRefreshLogs").addEventListener("click", refreshPythonLogs);

  // --- 2. Chatbot AI Nổi (Kéo thả + Nhìn theo chuột + Đổi hình linh vật) ---
  const MASCOT_SVGS = {
    robot: `
      <svg viewBox="0 0 64 64" fill="none">
        <line x1="32" y1="6" x2="32" y2="14" stroke="#22d3ee" stroke-width="3" stroke-linecap="round"/>
        <circle cx="32" cy="5" r="3" fill="#22d3ee"/>
        <rect x="12" y="14" width="40" height="36" rx="12" fill="#4f46e5" stroke="#a5b4fc" stroke-width="2"/>
        <rect x="17" y="22" width="30" height="16" rx="7" fill="#0f172a"/>
        <circle cx="25" cy="30" r="5" fill="#e0f2fe"/>
        <circle cx="39" cy="30" r="5" fill="#e0f2fe"/>
        <circle class="cb-pupil" cx="25" cy="30" r="2.6" fill="#0f172a"/>
        <circle class="cb-pupil" cx="39" cy="30" r="2.6" fill="#0f172a"/>
        <path d="M24 43 Q32 47 40 43" stroke="#e0f2fe" stroke-width="2.5" stroke-linecap="round"/>
      </svg>`,
    cat: `
      <svg viewBox="0 0 64 64" fill="none">
        <polygon points="14,24 18,8 29,18" fill="#f59e0b" stroke="#fde68a" stroke-width="1.5"/>
        <polygon points="50,24 46,8 35,18" fill="#f59e0b" stroke="#fde68a" stroke-width="1.5"/>
        <circle cx="32" cy="34" r="20" fill="#f59e0b" stroke="#fde68a" stroke-width="2"/>
        <circle cx="24" cy="32" r="5.2" fill="#fff"/>
        <circle cx="40" cy="32" r="5.2" fill="#fff"/>
        <circle class="cb-pupil" cx="24" cy="32" r="2.7" fill="#1e293b"/>
        <circle class="cb-pupil" cx="40" cy="32" r="2.7" fill="#1e293b"/>
        <polygon points="32,37 29,40 35,40" fill="#ec4899"/>
        <path d="M26 42 Q32 46 38 42" stroke="#1e293b" stroke-width="2" stroke-linecap="round"/>
      </svg>`,
    owl: `
      <svg viewBox="0 0 64 64" fill="none">
        <circle cx="32" cy="34" r="20" fill="#7c3aed" stroke="#ddd6fe" stroke-width="2"/>
        <circle cx="24" cy="30" r="7.5" fill="#fef3c7"/>
        <circle cx="40" cy="30" r="7.5" fill="#fef3c7"/>
        <circle class="cb-pupil" cx="24" cy="30" r="3.2" fill="#0f172a"/>
        <circle class="cb-pupil" cx="40" cy="30" r="3.2" fill="#0f172a"/>
        <polygon points="32,34 28,40 36,40" fill="#f59e0b"/>
      </svg>`,
    astronaut: `
      <svg viewBox="0 0 64 64" fill="none">
        <circle cx="32" cy="33" r="21" fill="#e2e8f0" stroke="#94a3b8" stroke-width="2"/>
        <rect x="16" y="20" width="32" height="22" rx="10" fill="#0f172a" stroke="#38bdf8" stroke-width="2"/>
        <circle cx="25" cy="31" r="4.5" fill="#f8fafc"/>
        <circle cx="39" cy="31" r="4.5" fill="#f8fafc"/>
        <circle class="cb-pupil" cx="25" cy="31" r="2.3" fill="#0284c7"/>
        <circle class="cb-pupil" cx="39" cy="31" r="2.3" fill="#0284c7"/>
      </svg>`,
    fox: `
      <svg viewBox="0 0 64 64" fill="none">
        <polygon points="12,24 16,7 28,18" fill="#ea580c"/>
        <polygon points="52,24 48,7 36,18" fill="#ea580c"/>
        <circle cx="32" cy="34" r="19" fill="#ea580c" stroke="#fed7aa" stroke-width="2"/>
        <path d="M15 36 Q32 54 49 36 Q32 42 15 36Z" fill="#fff7ed"/>
        <circle cx="24" cy="31" r="4.8" fill="#fff"/>
        <circle cx="40" cy="31" r="4.8" fill="#fff"/>
        <circle class="cb-pupil" cx="24" cy="31" r="2.5" fill="#0f172a"/>
        <circle class="cb-pupil" cx="40" cy="31" r="2.5" fill="#0f172a"/>
        <circle cx="32" cy="41" r="2.6" fill="#0f172a"/>
      </svg>`
  };

  function applyChatbotAvatar(type) {
    localStorage.setItem("muse_chatbot_avatar", type);
    const customImg = localStorage.getItem("muse_chatbot_custom_avatar") || "";
    const wrap = $("chatbotMascotWrap");
    const mini = $("chatbotMiniAvatar");
    if (type === "custom" && customImg) {
      wrap.innerHTML = `<img src="${customImg}" alt="Chatbot" />`;
      mini.innerHTML = `<img src="${customImg}" alt="Chatbot" style="width:28px;height:28px;border-radius:50%;object-fit:cover;" />`;
    } else {
      const svg = MASCOT_SVGS[type] || MASCOT_SVGS.robot;
      wrap.innerHTML = svg;
      mini.innerHTML = svg;
    }
    $("chatbotAvatarPicker").querySelectorAll("button[data-avatar]").forEach((b) => {
      b.classList.toggle("active-avatar", b.dataset.avatar === type);
    });
  }

  $("chatbotAvatarPicker").querySelectorAll("button[data-avatar]").forEach((btn) => {
    btn.addEventListener("click", () => applyChatbotAvatar(btn.dataset.avatar));
  });

  $("chatbotCustomAvatarFile").addEventListener("change", (e) => {
    const file = e.target.files?.[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      localStorage.setItem("muse_chatbot_custom_avatar", String(reader.result || ""));
      applyChatbotAvatar("custom");
      toast("Đã đổi ảnh riêng cho Chatbot!", "ok");
    };
    reader.readAsDataURL(file);
  });

  applyChatbotAvatar(localStorage.getItem("muse_chatbot_avatar") || "robot");

  // Hieu ung nhin theo chuot (Eye & Head Tracking)
  document.addEventListener("mousemove", (e) => {
    const bubble = $("chatbotBubble");
    const wrap = $("chatbotMascotWrap");
    if (!bubble || !wrap) return;
    const rect = bubble.getBoundingClientRect();
    const cx = rect.left + rect.width / 2;
    const cy = rect.top + rect.height / 2;
    const dx = e.clientX - cx;
    const dy = e.clientY - cy;
    const dist = Math.hypot(dx, dy);
    const maxDist = 520;
    const factor = dist > 0 ? Math.min(1, maxDist / Math.max(dist, 60)) : 0;
    const angle = Math.atan2(dy, dx);
    const eyeRadius = 3.8 * Math.min(1, dist / 90);
    const px = Math.cos(angle) * eyeRadius;
    const py = Math.sin(angle) * eyeRadius;

    wrap.querySelectorAll(".cb-pupil").forEach((pupil) => {
      pupil.style.transform = `translate(${px.toFixed(2)}px, ${py.toFixed(2)}px)`;
    });

    if (dist < maxDist) {
      const tx = Math.cos(angle) * 3 * factor;
      const ty = Math.sin(angle) * 3 * factor;
      const tilt = Math.max(-8, Math.min(8, dx / 45));
      wrap.style.transform = `translate(${tx.toFixed(1)}px, ${ty.toFixed(1)}px) rotate(${tilt.toFixed(1)}deg)`;
    } else {
      wrap.style.transform = "";
    }
  });

  // Keo tha quanh man hinh (Drag & Drop) + tu dong can vi tri de nhin cho khung chat
  function positionChatbotPanelSmart() {
    const panel = $("chatbotPanel");
    const bubble = $("chatbotBubble");
    if (!panel || !bubble || panel.classList.contains("hidden")) return;

    const bRect = bubble.getBoundingClientRect();
    const pRect = panel.getBoundingClientRect();
    const pw = pRect.width || Math.min(420, window.innerWidth - 24);
    const ph = pRect.height || Math.min(540, window.innerHeight - 24);

    // Uu tien dat ben trai/tren linh vat neu gan goc phai/duoi, luon nam gon trong man hinh
    let left = (bRect.left + bRect.width / 2 > window.innerWidth / 2)
      ? (bRect.right - pw)
      : bRect.left;
    let top = (bRect.top - ph - 12 >= 12)
      ? (bRect.top - ph - 12)
      : (bRect.bottom + 12);

    left = Math.max(12, Math.min(window.innerWidth - pw - 12, left));
    top = Math.max(12, Math.min(window.innerHeight - ph - 12, top));

    panel.style.left = left + "px";
    panel.style.top = top + "px";
    panel.style.right = "auto";
    panel.style.bottom = "auto";
  }

  function openChatbotPanel() {
    const panel = $("chatbotPanel");
    panel.classList.remove("hidden");
    positionChatbotPanelSmart();
    loadModels();
    $("chatInput").focus();
  }

  (() => {
    const floatEl = $("chatbotFloat");
    const panelEl = $("chatbotPanel");
    const savedPos = localStorage.getItem("muse_chatbot_pos");
    if (savedPos) {
      try {
        const pos = JSON.parse(savedPos);
        if (typeof pos.left === "number" && typeof pos.top === "number") {
          floatEl.style.left = Math.max(8, Math.min(window.innerWidth - 84, pos.left)) + "px";
          floatEl.style.top = Math.max(8, Math.min(window.innerHeight - 84, pos.top)) + "px";
          floatEl.style.right = "auto";
          floatEl.style.bottom = "auto";
        }
      } catch {}
    }

    let dragTarget = null; // "bubble" | "panel"
    let moved = false;
    let startX = 0, startY = 0, origLeft = 0, origTop = 0;

    $("chatbotBubble").addEventListener("pointerdown", (e) => {
      dragTarget = "bubble";
      moved = false;
      const rect = floatEl.getBoundingClientRect();
      startX = e.clientX;
      startY = e.clientY;
      origLeft = rect.left;
      origTop = rect.top;
      floatEl.style.left = origLeft + "px";
      floatEl.style.top = origTop + "px";
      floatEl.style.right = "auto";
      floatEl.style.bottom = "auto";
      $("chatbotBubble").classList.add("dragging");
    });

    $("chatbotDragHeader").addEventListener("pointerdown", (e) => {
      if (e.target.closest("button")) return;
      dragTarget = "panel";
      moved = false;
      const rect = panelEl.getBoundingClientRect();
      startX = e.clientX;
      startY = e.clientY;
      origLeft = rect.left;
      origTop = rect.top;
    });

    window.addEventListener("pointermove", (e) => {
      if (!dragTarget) return;
      const dx = e.clientX - startX;
      const dy = e.clientY - startY;
      if (Math.hypot(dx, dy) > 5) moved = true;
      const el = dragTarget === "bubble" ? floatEl : panelEl;
      const rect = el.getBoundingClientRect();
      const maxL = Math.max(8, window.innerWidth - rect.width - 8);
      const maxT = Math.max(8, window.innerHeight - rect.height - 8);
      el.style.left = Math.max(8, Math.min(maxL, origLeft + dx)) + "px";
      el.style.top = Math.max(8, Math.min(maxT, origTop + dy)) + "px";
      el.style.right = "auto";
      el.style.bottom = "auto";
    });

    window.addEventListener("pointerup", () => {
      if (!dragTarget) return;
      if (dragTarget === "bubble") {
        $("chatbotBubble").classList.remove("dragging");
        const rect = floatEl.getBoundingClientRect();
        localStorage.setItem("muse_chatbot_pos", JSON.stringify({ left: rect.left, top: rect.top }));
      }
      dragTarget = null;
    });

    $("chatbotBubble").addEventListener("click", () => {
      if (moved) { moved = false; return; }
      if (panelEl.classList.contains("hidden")) {
        openChatbotPanel();
      } else {
        panelEl.classList.add("hidden");
      }
    });

    window.addEventListener("resize", positionChatbotPanelSmart);
  })();

  $("btnCloseChatbot").addEventListener("click", () => $("chatbotPanel").classList.add("hidden"));
  $("btnToggleChatCfg").addEventListener("click", () => {
    $("chatbotConfigBox").classList.toggle("hidden");
    positionChatbotPanelSmart();
  });

  async function loadModels() {
    if (!state.pythonHealthy) return;
    try {
      const data = await apiJson("/api/models");
      const list = data.data || [];
      if (list.length) {
        const sel = $("chatModel");
        const current = sel.value;
        sel.innerHTML = list.map((m) => `<option value="${m.id}">${m.id}</option>`).join("");
        if ([...sel.options].some((o) => o.value === current)) sel.value = current;
      }
    } catch {
      // fallback to default options
    }
  }

  $("chatTemp").addEventListener("input", (e) => {
    $("chatTempVal").textContent = e.target.value;
  });

  $("btnClearChat").addEventListener("click", () => {
    state.chatHistory = [];
    $("chatMessages").innerHTML = `
      <div class="chat-empty">
        <div class="chat-empty-icon">✨</div>
        <h3>Cuộc trò chuyện mới đã sẵn sàng</h3>
        <p class="muted">Hãy nhập câu hỏi của bạn ở khung bên dưới.</p>
      </div>`;
  });

  function appendChatBubble(role, text) {
    const empty = $("chatMessages").querySelector(".chat-empty");
    if (empty) empty.remove();
    const div = document.createElement("div");
    div.className = `msg ${role === "user" ? "msg-user" : "msg-assistant"}`;
    div.textContent = text;
    $("chatMessages").appendChild(div);
    $("chatMessages").scrollTop = $("chatMessages").scrollHeight;
    return div;
  }

  $("chatInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      $("chatForm").requestSubmit();
    }
  });

  $("chatForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const prompt = $("chatInput").value.trim();
    if (!prompt) return;

    $("chatInput").value = "";
    appendChatBubble("user", prompt);
    state.chatHistory.push({ role: "user", content: prompt });

    const messages = [];
    const sysPrompt = $("chatSystemPrompt").value.trim();
    if (sysPrompt) messages.push({ role: "system", content: sysPrompt });
    messages.push(...state.chatHistory);

    const stream = $("chatStream").checked;
    const payload = {
      model: $("chatModel").value,
      messages,
      temperature: parseFloat($("chatTemp").value),
      stream
    };

    const botBubble = appendChatBubble("assistant", "Đang suy nghĩ...");
    $("chatSendBtn").disabled = true;

    try {
      const res = await fetch("/api/chat/completions", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload)
      });

      if (!res.ok) {
        const errText = await res.text();
        throw new Error(errText || `Lỗi HTTP ${res.status}`);
      }

      let fullReply = "";
      if (stream) {
        const reader = res.body.getReader();
        const decoder = new TextDecoder("utf-8");
        let buffer = "";
        botBubble.textContent = "";

        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          const lines = buffer.split("\n");
          buffer = lines.pop() || "";
          for (const line of lines) {
            const trimmed = line.trim();
            if (!trimmed.startsWith("data:")) continue;
            const dataStr = trimmed.slice(5).trim();
            if (dataStr === "[DONE]") continue;
            try {
              const chunk = JSON.parse(dataStr);
              const delta = chunk?.choices?.[0]?.delta?.content || "";
              if (delta) {
                fullReply += delta;
                botBubble.textContent = fullReply;
                $("chatMessages").scrollTop = $("chatMessages").scrollHeight;
              }
            } catch {
              // ignore malformed SSE chunk
            }
          }
        }
      } else {
        const data = await res.json();
        fullReply = data?.choices?.[0]?.message?.content || JSON.stringify(data);
        botBubble.textContent = fullReply;
      }

      if (fullReply) {
        state.chatHistory.push({ role: "assistant", content: fullReply });
        saveWorkspaceState({ chat: state.chatHistory });
        recordPortalTask("Chatbot AI", "text", fullReply);
      }
    } catch (err) {
      botBubble.textContent = "Lỗi: " + err.message;
      toast("Gửi tin nhắn thất bại: " + err.message, "err");
    } finally {
      $("chatSendBtn").disabled = false;
    }
  });

  // --- 3. Tạo Ảnh AI (Studio 2 cột + Image-to-Image + Shield 6/6 + Gallery bền vững + ZIP + 1-click Bridges) ---
  let lastCookieVideoShield = null;
  let imgRefImages = []; // array of { src, label, tag? }
  const imgSelectedVaultTags = new Set();
  let imgHistoryItems = [];
  let imgActiveJobs = [];
  let imgLightboxFiltered = [];
  let imgLightboxPos = -1;
  let imgJobSeq = 0;

  function updateImgCharCount() {
    const el = $("imgCharCount");
    const ta = $("imgPrompt");
    if (el && ta) el.textContent = `${ta.value.length} ký tự`;
  }

  function updateImgAdvancedSummary() {
    const ar = $("imgSize")?.value || "1:1";
    const cnt = parseInt($("imgCount")?.value || "1", 10) || 1;
    const strict = $("imgShieldStrict") ? !!$("imgShieldStrict").checked : true;
    const cleanNoText = $("imgCleanNoText") ? !!$("imgCleanNoText").checked : true;
    const autoDel = $("imgAutoDeleteChat") ? !!$("imgAutoDeleteChat").checked : true;
    const accEl = $("imgAccountSelect");
    const accTxt = accEl && accEl.value ? (accEl.selectedOptions[0]?.textContent?.split("·")[0]?.trim() || "TK chọn") : "Auto";

    const btn = $("imgSubmitBtn");
    if (btn) {
      const refTag = imgRefImages.length ? ` · ${imgRefImages.length} ảnh mẫu` : "";
      btn.textContent = `🎨 Tạo ${cnt} ảnh (${ar}${refTag})`;
    }
    const hint = $("imgParallelHint");
    if (hint) {
      hint.textContent = cnt > 1 && !(accEl && accEl.value)
        ? `${cnt} luồng song song (đa TK)`
        : `${cnt} ảnh`;
    }

    const cv = typeof lastCookieVideoShield !== "undefined" ? lastCookieVideoShield : null;
    let shieldLabel = strict ? "🛡️ 6/6 Shield" : "🛡️ Shield: Tắt";
    let shieldCls = strict ? "badge badge-ok" : "badge badge-ghost";
    if (strict && cv) {
      if (!cv.readyForVideo) {
        shieldLabel = "⛔ Shield chặn (0 proxy sạch)";
        shieldCls = "badge badge-err";
      } else if (cv.gatekeeperMode === "off") {
        shieldLabel = "🛡️ 5/6 (GK Tắt)";
        shieldCls = "badge badge-warn";
      }
    }
    const topBadge = $("imgShieldTopBadge");
    if (topBadge) {
      topBadge.textContent = shieldLabel;
      topBadge.className = shieldCls;
    }
    const sum = $("imgAdvancedSummary");
    if (sum) {
      const parts = [accTxt, shieldLabel];
      if (cleanNoText) parts.push("🚫 Không chữ");
      if (autoDel) parts.push("🧹 Xóa chat");
      sum.textContent = parts.join(" · ");
    }
  }

  function syncImgPillsFromSelects() {
    const ar = $("imgSize")?.value || "1:1";
    const cnt = String($("imgCount")?.value || "1");
    document.querySelectorAll("#imgAspectPills [data-img-ar]").forEach((b) => {
      b.classList.toggle("active", b.dataset.imgAr === ar);
    });
    document.querySelectorAll("#imgCountPills [data-img-n]").forEach((b) => {
      b.classList.toggle("active", b.dataset.imgN === cnt);
    });
    updateImgCharCount();
    updateImgAdvancedSummary();
  }

  document.querySelectorAll("#imgAspectPills [data-img-ar]").forEach((b) => {
    b.addEventListener("click", () => {
      if ($("imgSize")) $("imgSize").value = b.dataset.imgAr || "1:1";
      syncImgPillsFromSelects();
      persistImageComposer();
    });
  });

  document.querySelectorAll("#imgCountPills [data-img-n]").forEach((b) => {
    b.addEventListener("click", () => {
      if ($("imgCount")) $("imgCount").value = b.dataset.imgN || "1";
      syncImgPillsFromSelects();
      persistImageComposer();
    });
  });

  document.querySelectorAll("#imgQuickChips [data-img-chip]").forEach((chip) => {
    chip.addEventListener("click", () => {
      const ta = $("imgPrompt");
      if (!ta) return;
      const add = chip.dataset.imgChip || "";
      if (!add) return;
      const cur = ta.value.trim();
      if (!cur.toLowerCase().includes(add.toLowerCase())) {
        ta.value = cur ? `${cur}, ${add}` : add;
      }
      updateImgCharCount();
      ta.focus();
      persistImageComposer();
    });
  });

  if ($("imgPrompt")) {
    $("imgPrompt").addEventListener("input", () => {
      updateImgCharCount();
    });
    $("imgPrompt").addEventListener("keydown", (e) => {
      if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
        e.preventDefault();
        $("imageForm")?.requestSubmit();
      }
    });
  }

  ["imgStylePreset", "imgNegativePrompt", "imgAccountSelect", "imgProxySelect", "imgCleanNoText", "imgAutoDeleteChat", "imgShieldStrict"].forEach((id) => {
    const el = $(id);
    if (el) {
      el.addEventListener("change", () => {
        updateImgAdvancedSummary();
        persistImageComposer();
      });
    }
  });

  function persistImageComposer() {
    saveWorkspaceState({
      image: {
        prompt: $("imgPrompt")?.value || "",
        size: $("imgSize")?.value || "1:1",
        count: $("imgCount")?.value || "1",
        style: $("imgStylePreset")?.value || "",
        negative: $("imgNegativePrompt")?.value || ""
      }
    });
  }

  function renderImgRefThumbs() {
    const box = $("imgRefThumbs");
    const badge = $("imgRefCountBadge");
    const clearBtn = $("btnImgClearImages");
    if (badge) badge.textContent = `${imgRefImages.length}/4 ảnh`;
    if (clearBtn) clearBtn.classList.toggle("hidden", imgRefImages.length === 0);
    if (!box) return;
    if (!imgRefImages.length) {
      box.innerHTML = "";
      updateImgAdvancedSummary();
      return;
    }
    box.innerHTML = imgRefImages.map((item, idx) => `
      <div class="vid-ref-thumb" title="${escapeHtml(item.label || `Ảnh mẫu #${idx + 1}`)}">
        <img src="${escAccHtml(item.src)}" alt="Ảnh tham chiếu ${idx + 1}" />
        <span class="vid-ref-slot-tag">${item.tag ? escapeHtml(item.tag) : `#${idx + 1}`}</span>
        <button class="vid-ref-rm" type="button" data-img-rm-ref="${idx}" title="Bỏ ảnh này">×</button>
      </div>
    `).join("");
    box.querySelectorAll("[data-img-rm-ref]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const idx = parseInt(btn.dataset.imgRmRef, 10);
        if (!Number.isNaN(idx) && imgRefImages[idx]) {
          const rm = imgRefImages.splice(idx, 1)[0];
          if (rm?.tag) {
            imgSelectedVaultTags.delete(rm.tag);
            renderImgVaultTagPicker();
          }
          renderImgRefThumbs();
        }
      });
    });
    updateImgAdvancedSummary();
  }

  async function addImgRefFiles(fileList) {
    const files = Array.from(fileList || []).filter((f) => f && f.type && f.type.startsWith("image/"));
    if (!files.length) return;
    for (const f of files) {
      if (imgRefImages.length >= 4) {
        toast("Tối đa 4 ảnh tham chiếu mỗi lần tạo.", "warn");
        break;
      }
      try {
        const dataUrl = await compressImageFileToDataUrl(f, 1280);
        if (!imgRefImages.some((x) => x.src === dataUrl)) {
          imgRefImages.push({ src: dataUrl, label: f.name || "Ảnh tải lên" });
        }
      } catch (err) {
        toast("Không đọc được ảnh: " + err.message, "err");
      }
    }
    renderImgRefThumbs();
  }

  if ($("btnImgPickImages") && $("imgRefImagesInput")) {
    $("btnImgPickImages").addEventListener("click", () => $("imgRefImagesInput").click());
    $("imgRefImagesInput").addEventListener("change", (e) => {
      addImgRefFiles(e.target.files);
      e.target.value = "";
    });
  }

  if ($("btnImgClearImages")) {
    $("btnImgClearImages").addEventListener("click", () => {
      imgRefImages = [];
      imgSelectedVaultTags.clear();
      renderImgVaultTagPicker();
      renderImgRefThumbs();
    });
  }

  if ($("imgRefDropzone")) {
    const dz = $("imgRefDropzone");
    dz.addEventListener("dragover", (e) => {
      e.preventDefault();
      dz.classList.add("drag-over");
    });
    dz.addEventListener("dragleave", () => dz.classList.remove("drag-over"));
    dz.addEventListener("drop", (e) => {
      e.preventDefault();
      dz.classList.remove("drag-over");
      if (e.dataTransfer?.files?.length) addImgRefFiles(e.dataTransfer.files);
    });
  }

  document.addEventListener("paste", (e) => {
    if (!$("tab-image")?.classList.contains("active")) return;
    const items = e.clipboardData?.items || [];
    const files = [];
    for (const it of items) {
      if (it.type && it.type.startsWith("image/")) {
        const f = it.getAsFile();
        if (f) files.push(f);
      }
    }
    if (files.length) {
      e.preventDefault();
      addImgRefFiles(files);
      toast(`Đã dán ${files.length} ảnh tham chiếu vào Tạo Ảnh AI.`, "ok");
    }
  });

  function renderImgVaultTagPicker() {
    const box = $("imgVaultTagPicker");
    if (!box) return;
    const chars = typeof vaultCharacters !== "undefined" ? vaultCharacters : [];
    if (!chars.length) {
      box.innerHTML = `<span class="muted" style="font-size:11.5px;">Chưa có nhân vật trong Kho.</span>`;
      return;
    }
    box.innerHTML = chars.map((ch) => {
      const active = imgSelectedVaultTags.has(ch.tag);
      return `
        <button type="button" class="img-vault-chip ${active ? "active" : ""}" data-img-vtag="${escapeHtml(ch.tag)}" title="${escapeHtml(ch.description || ch.name)}">
          ${ch.imageUrl ? `<img src="${escAccHtml(ch.imageUrl)}" alt="${escapeHtml(ch.name)}" />` : `<span>👤</span>`}
          <span><strong>${escapeHtml(ch.tag)}</strong> ${escapeHtml(ch.name)}</span>
        </button>`;
    }).join("");
    box.querySelectorAll("[data-img-vtag]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const tag = btn.dataset.imgVtag;
        const ch = chars.find((c) => c.tag === tag);
        if (!ch) return;
        if (imgSelectedVaultTags.has(tag)) {
          imgSelectedVaultTags.delete(tag);
          imgRefImages = imgRefImages.filter((r) => r.tag !== tag);
        } else {
          imgSelectedVaultTags.add(tag);
          if (ch.imageUrl && !imgRefImages.some((r) => r.src === ch.imageUrl)) {
            if (imgRefImages.length < 4) {
              imgRefImages.push({ src: ch.imageUrl, label: ch.name, tag: ch.tag });
            } else {
              toast("Đã đủ 4 ảnh tham chiếu; vẫn gắn mô tả ngoại hình của " + tag, "info");
            }
          }
        }
        renderImgVaultTagPicker();
        renderImgRefThumbs();
      });
    });
  }

  if ($("btnImgReloadTags")) {
    $("btnImgReloadTags").addEventListener("click", () => loadCharacters());
  }

  async function loadImageSelectors() {
    try {
      const [accRes, prxRes] = await Promise.all([
        apiJson("/api/admin/accounts").catch(() => ({ accounts: [] })),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] }))
      ]);
      const accounts = (accRes.accounts || []).filter((a) => a.enabled);
      const imageAccounts = accounts.filter((a) => {
        const caps = Array.isArray(a.capabilities) ? a.capabilities : null;
        if (caps) return caps.includes("image");
        return a.image_enabled !== false;
      });
      if ($("imgRoleWarningBanner")) {
        $("imgRoleWarningBanner").classList.toggle("hidden", accounts.length === 0 || imageAccounts.length > 0);
      }
      if ($("imgAccountSelect")) {
        const cur = $("imgAccountSelect").value;
        $("imgAccountSelect").innerHTML =
          `<option value="">Tự động (${imageAccounts.length} TK Tạo Ảnh song song)</option>` +
          imageAccounts.map((a) => `<option value="${escapeHtml(a.id)}">${escapeHtml(a.label || a.id)} · ${escapeHtml(a.status || "healthy")}</option>`).join("");
        $("imgAccountSelect").value = cur;
      }
      if ($("imgProxySelect")) {
        const curP = $("imgProxySelect").value;
        const proxies = (prxRes.proxies || []).filter((p) => p.enabled !== false);
        $("imgProxySelect").innerHTML =
          `<option value="">Tự động (Gatekeeper sạch + nhanh nhất)</option>` +
          proxies.map((p) => `<option value="${escapeHtml(p.id)}">${escapeHtml(p.proxy_masked || p.id)} (${escapeHtml(p.status || "?")}${p.latency_ms ? ` · ${p.latency_ms}ms` : ""})</option>`).join("");
        $("imgProxySelect").value = proxies.some((p) => p.id === curP) ? curP : "";
      }
      updateImgAdvancedSummary();
    } catch {}
  }

  function renderImgActiveJobs() {
    const card = $("imgActiveJobsCard");
    const list = $("imgActiveJobsList");
    const badge = $("imgActiveJobsBadge");
    if (!card || !list) return;
    if (!imgActiveJobs.length) {
      card.classList.add("hidden");
      list.innerHTML = "";
      return;
    }
    card.classList.remove("hidden");
    if (badge) badge.textContent = `${imgActiveJobs.length} đợt đang chạy`;
    list.innerHTML = imgActiveJobs.map((j) => {
      const sec = Math.max(0, Math.floor((Date.now() - j.startedAt) / 1000));
      return `
        <div class="img-active-job-row">
          <div style="display:flex;align-items:center;gap:8px;min-width:0;flex:1;">
            <span class="vid-pulse-dot"></span>
            <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap;"><strong>${j.count} ảnh (${escapeHtml(j.aspectRatio)})</strong> · ${escapeHtml(j.prompt.slice(0, 80))}</span>
          </div>
          <span class="badge badge-java mono">⏱ ${sec}s</span>
        </div>`;
    }).join("");
  }

  setInterval(() => {
    if (imgActiveJobs.length > 0 && $("tab-image")?.classList.contains("active")) {
      renderImgActiveJobs();
    }
  }, 1000);

  function getFilteredImgHistory() {
    const q = ($("imgSearchInput")?.value || "").trim().toLowerCase();
    if (!q) return imgHistoryItems;
    return imgHistoryItems.filter((it) =>
      String(it.prompt || "").toLowerCase().includes(q)
      || String(it.accountLabel || "").toLowerCase().includes(q)
      || String(it.aspectRatio || "").toLowerCase().includes(q)
    );
  }

  function renderImgGallery() {
    const box = $("imgGallery");
    const cntBadge = $("imgGalleryCountBadge");
    const zipBtn = $("btnImgDownloadZip");
    if (!box) return;
    const filtered = getFilteredImgHistory();
    if (cntBadge) cntBadge.textContent = `${filtered.length} ảnh`;
    if (zipBtn) zipBtn.disabled = filtered.length === 0;
    if (!filtered.length) {
      box.innerHTML = imgHistoryItems.length
        ? `<div class="empty-state" style="grid-column:1/-1;padding:28px;">Không tìm thấy ảnh nào khớp từ khóa lọc.</div>`
        : `<div class="empty-state" style="grid-column:1/-1;padding:38px 16px;">
            <div style="font-size:30px;margin-bottom:6px;opacity:0.75;">🎨</div>
            <div>Nhập mô tả bên cột trái (hoặc thả ảnh tham chiếu / chọn <code>@tag</code>) rồi bấm <strong>Tạo ảnh</strong>.</div>
            <div class="muted" style="font-size:12px;margin-top:4px;">Ảnh tự lưu lịch sử (F5 không mất) · 1 chạm chuyển thẳng sang Tạo Video AI hoặc Kho Nhân Vật.</div>
          </div>`;
      return;
    }

    box.innerHTML = filtered.map((it) => {
      const idEsc = escapeHtml(it.id || "");
      const urlEsc = escAccHtml(it.url || "");
      const ratioEsc = escapeHtml(it.aspectRatio || "1:1");
      const promptShort = escapeHtml(it.prompt || "(Không có mô tả)");
      const shieldPill = it.shieldSummary
        ? `<span class="ps-pill ps-pill-pass" title="${escapeHtml(it.shieldSummary)}">🛡️ ${escapeHtml(it.shieldSummary.slice(0, 18))}</span>`
        : "";
      const accPill = it.accountLabel ? `<span class="ps-pill">👤 ${escapeHtml(it.accountLabel)}</span>` : "";
      const chatPill = it.chatDeleted === true
        ? `<span class="ps-pill ps-pill-pass">🧹 Đã xóa chat</span>`
        : (it.chatDeleted === false ? `<span class="ps-pill ps-pill-warn">⚠ Chưa xóa chat</span>` : "");
      const timePill = it.elapsedSec ? `<span class="ps-pill mono">⏱ ${it.elapsedSec}s</span>` : "";
      const refPill = it.hasRefs ? `<span class="ps-pill">🖼️ I2I</span>` : "";
      return `
        <div class="img-card-v2" data-img-card="${idEsc}">
          <div class="img-card-thumb" onclick="window.__imgOpenLightbox('${idEsc}')">
            <img src="${urlEsc}" alt="${promptShort}" loading="lazy" />
            <span class="img-card-ratio-pill mono">${ratioEsc}</span>
            <span class="img-card-zoom-hint">🔍 Phóng to</span>
          </div>
          <div class="img-card-body">
            <div class="img-card-prompt" title="${promptShort}">${promptShort}</div>
            <div class="img-card-meta">${accPill}${shieldPill}${chatPill}${refPill}${timePill}</div>
            <div class="img-card-actions">
              <button type="button" class="btn btn-primary btn-sm" title="Chuyển sang Tạo Video AI làm ảnh gốc I2V" onclick="window.__imgSendToVideo('${idEsc}')">🎬 Video</button>
              <button type="button" class="btn btn-secondary btn-sm" title="Dùng ảnh này làm ảnh tham chiếu vẽ tiếp" onclick="window.__imgUseAsRef('${idEsc}')">🖼️ Ref</button>
              <button type="button" class="btn btn-secondary btn-sm" title="Lưu ảnh này vào Kho Nhân Vật" onclick="window.__imgSendToCharVault('${idEsc}')">👤 Kho</button>
              <button type="button" class="btn btn-ghost btn-sm" title="Phóng to xem chi tiết" onclick="window.__imgOpenLightbox('${idEsc}')">🔍 Zoom</button>
              <a class="btn btn-ghost btn-sm" href="${urlEsc}" download="muse-image-${idEsc || "1"}.png" title="Tải ảnh PNG">⬇️ Tải</a>
              <button type="button" class="btn btn-ghost btn-sm" title="Xóa khỏi lịch sử" onclick="window.__imgDeleteItem('${idEsc}')">🗑️</button>
            </div>
          </div>
        </div>`;
    }).join("");
  }

  async function loadImageHistory() {
    try {
      const res = await apiJson("/api/images/history");
      imgHistoryItems = Array.isArray(res.items) ? res.items : [];
      renderImgGallery();
    } catch {}
  }

  if ($("imgSearchInput")) {
    $("imgSearchInput").addEventListener("input", () => renderImgGallery());
  }

  // Lightbox controller
  function renderImgLightboxCurrent() {
    const modal = $("imgLightboxModal");
    if (!modal || imgLightboxPos < 0 || imgLightboxPos >= imgLightboxFiltered.length) return;
    const it = imgLightboxFiltered[imgLightboxPos];
    $("imgLbImage").src = it.url || "";
    $("imgLbTitle").textContent = `Ảnh ${imgLightboxPos + 1}/${imgLightboxFiltered.length}`;
    $("imgLbRatio").textContent = it.aspectRatio || "1:1";
    $("imgLbPrompt").textContent = it.prompt || "(Không có mô tả)";
    $("btnImgLbDownload").href = it.url || "#";
    $("btnImgLbDownload").download = `muse-image-${it.id || (imgLightboxPos + 1)}.png`;
    if (it.shieldSummary) {
      $("imgLbShield").textContent = `🛡️ ${it.shieldSummary}`;
      $("imgLbShield").classList.remove("hidden");
    } else {
      $("imgLbShield").classList.add("hidden");
    }
    const metaParts = [];
    if (it.accountLabel) metaParts.push(`👤 ${it.accountLabel}`);
    if (it.elapsedSec) metaParts.push(`⏱ ${it.elapsedSec}s`);
    if (it.chatDeleted === true) metaParts.push("🧹 Đã xóa chat");
    if (metaParts.length) {
      $("imgLbMeta").textContent = metaParts.join(" · ");
      $("imgLbMeta").classList.remove("hidden");
    } else {
      $("imgLbMeta").classList.add("hidden");
    }
    $("btnImgLbPrev").disabled = imgLightboxPos <= 0;
    $("btnImgLbNext").disabled = imgLightboxPos >= imgLightboxFiltered.length - 1;
  }

  function closeImgLightbox() {
    $("imgLightboxModal")?.classList.add("hidden");
    imgLightboxPos = -1;
  }

  window.__imgOpenLightbox = (id) => {
    imgLightboxFiltered = getFilteredImgHistory();
    const idx = imgLightboxFiltered.findIndex((x) => x.id === id);
    if (idx < 0) return;
    imgLightboxPos = idx;
    renderImgLightboxCurrent();
    $("imgLightboxModal")?.classList.remove("hidden");
  };

  if ($("btnImgLbClose")) $("btnImgLbClose").addEventListener("click", closeImgLightbox);
  if ($("imgLightboxBackdrop")) $("imgLightboxBackdrop").addEventListener("click", closeImgLightbox);
  if ($("btnImgLbPrev")) {
    $("btnImgLbPrev").addEventListener("click", () => {
      if (imgLightboxPos > 0) { imgLightboxPos--; renderImgLightboxCurrent(); }
    });
  }
  if ($("btnImgLbNext")) {
    $("btnImgLbNext").addEventListener("click", () => {
      if (imgLightboxPos < imgLightboxFiltered.length - 1) { imgLightboxPos++; renderImgLightboxCurrent(); }
    });
  }
  document.addEventListener("keydown", (e) => {
    if ($("imgLightboxModal")?.classList.contains("hidden")) return;
    if (e.key === "Escape") closeImgLightbox();
    if (e.key === "ArrowLeft" && imgLightboxPos > 0) { imgLightboxPos--; renderImgLightboxCurrent(); }
    if (e.key === "ArrowRight" && imgLightboxPos < imgLightboxFiltered.length - 1) { imgLightboxPos++; renderImgLightboxCurrent(); }
  });

  if ($("btnImgLbToVideo")) {
    $("btnImgLbToVideo").addEventListener("click", () => {
      const it = imgLightboxFiltered[imgLightboxPos];
      if (it) { closeImgLightbox(); window.__imgSendToVideo(it.id); }
    });
  }
  if ($("btnImgLbAsRef")) {
    $("btnImgLbAsRef").addEventListener("click", () => {
      const it = imgLightboxFiltered[imgLightboxPos];
      if (it) { closeImgLightbox(); window.__imgUseAsRef(it.id); }
    });
  }
  if ($("btnImgLbToChar")) {
    $("btnImgLbToChar").addEventListener("click", () => {
      const it = imgLightboxFiltered[imgLightboxPos];
      if (it) { closeImgLightbox(); window.__imgSendToCharVault(it.id); }
    });
  }

  // 1-Click Bridges
  async function imageUrlToDataUrlSafe(url) {
    if (!url) return "";
    if (url.startsWith("data:")) return url;
    try {
      const r = await fetch(url);
      if (!r.ok) return url;
      const blob = await r.blob();
      return await new Promise((resolve) => {
        const fr = new FileReader();
        fr.onload = () => resolve(String(fr.result || url));
        fr.onerror = () => resolve(url);
        fr.readAsDataURL(blob);
      });
    } catch {
      return url;
    }
  }

  window.__imgUseAsRef = (id) => {
    const it = imgHistoryItems.find((x) => x.id === id);
    if (!it?.url) return;
    if (imgRefImages.some((r) => r.src === it.url)) {
      toast("Ảnh này đã có sẵn trong danh sách Ảnh tham chiếu.", "info");
      return;
    }
    if (imgRefImages.length >= 4) {
      imgRefImages.shift();
    }
    imgRefImages.push({ src: it.url, label: (it.prompt || "Ảnh từ thư viện").slice(0, 32) });
    renderImgRefThumbs();
    $("imgRefDropzone")?.scrollIntoView({ behavior: "smooth", block: "nearest" });
    toast("Đã đưa ảnh vào vùng Ảnh tham chiếu (Image-to-Image)!", "ok");
  };

  window.__imgSendToVideo = (id) => {
    const it = imgHistoryItems.find((x) => x.id === id);
    if (!it?.url) return;
    if (Array.isArray(vidRefImages)) {
      if (!vidRefImages.includes(it.url)) {
        if (vidRefImages.length >= 4) vidRefImages.pop();
        vidRefImages.unshift(it.url);
      }
      renderVidRefThumbs();
    }
    if ($("vidPrompt") && !$("vidPrompt").value.trim() && it.prompt) {
      $("vidPrompt").value = it.prompt;
      if (typeof updateVideoCharCount === "function") updateVideoCharCount();
    }
    if ($("vidAspect") && ["16:9", "9:16", "1:1"].includes(it.aspectRatio)) {
      $("vidAspect").value = it.aspectRatio;
      if (typeof syncVideoPillsFromSelects === "function") syncVideoPillsFromSelects();
    }
    persistVideoWorkspace();
    switchTab("video");
    toast("Đã chuyển ảnh sang Tạo Video AI làm ảnh tham chiếu #1!", "ok");
  };

  window.__imgSendToCharVault = async (id) => {
    const it = imgHistoryItems.find((x) => x.id === id);
    if (!it?.url) return;
    switchTab("characters");
    resetCharacterForm();
    if ($("chrDescription") && it.prompt) $("chrDescription").value = it.prompt;
    const dataUrl = await imageUrlToDataUrlSafe(it.url);
    pendingCharImageData = dataUrl;
    if ($("chrImagePreview")) {
      $("chrImagePreview").src = dataUrl;
      $("chrImagePreview").classList.remove("hidden");
    }
    $("chrName")?.focus();
    toast("Đã nạp ảnh vào form Kho Nhân Vật — nhập Tên & @tag rồi bấm Lưu!", "ok");
  };

  window.__imgDeleteItem = async (id) => {
    try {
      await apiJson(`/api/images/history/${encodeURIComponent(id)}`, { method: "DELETE" });
      imgHistoryItems = imgHistoryItems.filter((x) => x.id !== id);
      renderImgGallery();
      toast("Đã xóa ảnh khỏi lịch sử.", "info");
    } catch (err) {
      toast("Không xóa được ảnh: " + err.message, "err");
    }
  };

  if ($("btnImgClearHistory")) {
    $("btnImgClearHistory").addEventListener("click", async () => {
      if (!imgHistoryItems.length) return;
      try {
        await apiJson("/api/images/history", { method: "DELETE" });
        imgHistoryItems = [];
        renderImgGallery();
        toast("Đã xóa toàn bộ lịch sử ảnh.", "ok");
      } catch (err) {
        toast("Lỗi xóa lịch sử: " + err.message, "err");
      }
    });
  }

  if ($("btnImgDownloadZip")) {
    $("btnImgDownloadZip").addEventListener("click", async () => {
      const filtered = getFilteredImgHistory();
      if (!filtered.length) return;
      const btn = $("btnImgDownloadZip");
      btn.disabled = true;
      btn.textContent = "⏳ Đang nén...";
      try {
        const resp = await fetch("/api/images/download-zip", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            title: "muse-ai-images",
            urls: filtered.map((x) => x.url).filter(Boolean)
          })
        });
        if (!resp.ok) {
          const errTxt = await resp.text();
          throw new Error(errTxt || `HTTP ${resp.status}`);
        }
        const blob = await resp.blob();
        const a = document.createElement("a");
        a.href = URL.createObjectURL(blob);
        a.download = `muse-ai-images-${filtered.length}.zip`;
        a.click();
        setTimeout(() => URL.revokeObjectURL(a.href), 5000);
        toast(`Đã tải ZIP gồm ${filtered.length} ảnh!`, "ok");
      } catch (err) {
        toast("Lỗi tải ZIP: " + err.message, "err");
      } finally {
        btn.disabled = getFilteredImgHistory().length === 0;
        btn.textContent = "📦 Tải ZIP";
      }
    });
  }

  $("btnImgSuggestPrompt").addEventListener("click", async () => {
    const btn = $("btnImgSuggestPrompt");
    btn.disabled = true;
    btn.textContent = "⏳ Đang gợi ý...";
    try {
      const styleOpt = $("imgStylePreset")?.selectedOptions?.[0];
      const styleLabel = ($("imgStylePreset")?.value && styleOpt) ? styleOpt.textContent.trim() : "";
      const rawSeed = $("imgPrompt").value.trim();
      const combinedSeed = styleLabel
        ? (rawSeed ? `${rawSeed} (Thể loại: ${styleLabel})` : `Ý tưởng theo thể loại: ${styleLabel}`)
        : rawSeed;
      const res = await apiJson("/api/wizard/suggest-prompt", {
        method: "POST",
        body: JSON.stringify({
          kind: "image",
          seed: combinedSeed,
          aspectRatio: $("imgSize").value
        })
      });
      if (res.prompt) {
        $("imgPrompt").value = res.prompt;
        updateImgCharCount();
        persistImageComposer();
      }
      toast("Đã gợi ý ý tưởng tạo ảnh!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ AI gợi ý";
    }
  });

  $("imageForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const rawPrompt = $("imgPrompt").value.trim();
    if (!rawPrompt) {
      toast("Vui lòng nhập mô tả hình ảnh.", "warn");
      return;
    }

    const styleAddon = $("imgStylePreset")?.value?.trim() || "";
    const negativePrompt = $("imgNegativePrompt")?.value?.trim() || "";
    const cleanNoText = $("imgCleanNoText") ? !!$("imgCleanNoText").checked : true;
    const autoDeleteChat = $("imgAutoDeleteChat") ? !!$("imgAutoDeleteChat").checked : true;
    const shieldEnabled = $("imgShieldStrict") ? !!$("imgShieldStrict").checked : true;
    const aspectRatio = $("imgSize")?.value || "1:1";
    const count = parseInt($("imgCount")?.value || "1", 10) || 1;
    const accountId = $("imgAccountSelect")?.value || "";
    const proxyId = $("imgProxySelect")?.value || "";

    // Inject descriptions of selected @tag characters into prompt for high consistency
    const chars = typeof vaultCharacters !== "undefined" ? vaultCharacters : [];
    const tagDescLines = [];
    for (const tag of imgSelectedVaultTags) {
      const ch = chars.find((c) => c.tag === tag);
      if (ch && (ch.description || ch.name)) {
        tagDescLines.push(`${ch.tag} (${ch.name}): ${ch.description || ""}`.trim());
      }
    }

    let finalPrompt = rawPrompt;
    if (tagDescLines.length) {
      finalPrompt += `\n[LOCKED CHARACTERS]: ${tagDescLines.join(" | ")}`;
    }
    if (styleAddon && !finalPrompt.toLowerCase().includes(styleAddon.toLowerCase())) {
      finalPrompt += `\nStyle: ${styleAddon}`;
    }
    if (cleanNoText) {
      finalPrompt += `\n[STRICT CLEAN IMAGE]: No on-screen text, no watermark, no logo, no signature, no caption, no border.`;
    }
    if (negativePrompt) {
      finalPrompt += `\n[AVOID / NEGATIVE]: ${negativePrompt}`;
    }

    const refUrls = imgRefImages.map((r) => r.src).filter(Boolean).slice(0, 4);
    const jobId = `imgjob_${++imgJobSeq}_${Date.now()}`;
    const job = {
      id: jobId,
      prompt: rawPrompt,
      aspectRatio,
      count,
      startedAt: Date.now()
    };
    imgActiveJobs.unshift(job);
    renderImgActiveJobs();
    $("imgStatusText").textContent = `Đang chạy ${imgActiveJobs.length} đợt...`;
    persistImageComposer();

    // Non-blocking parallel submission — user can immediately submit another batch!
    (async () => {
      try {
        const reqBody = {
          model: "muse-image",
          prompt: finalPrompt,
          aspect_ratio: aspectRatio,
          n: count,
          response_format: "url",
          auto_delete_chat: autoDeleteChat,
          shield_enabled: shieldEnabled
        };
        if (refUrls.length) reqBody.images = refUrls;
        if (accountId) reqBody.account_id = accountId;
        if (proxyId) reqBody.proxy_id = proxyId;

        const resp = await fetch("/api/images/generations", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(reqBody)
        });
        const shieldHdr = resp.headers.get("X-Proxy-Shield") || "";
        const autoProxyHdr = resp.headers.get("X-Auto-Proxy") || "";
        const rawTxt = await resp.text();
        let data = {};
        try { data = rawTxt ? JSON.parse(rawTxt) : {}; } catch {}
        if (!resp.ok) {
          throw new Error(data?.detail?.error?.message || data?.error?.message || data?.error || `HTTP ${resp.status}`);
        }

        const items = Array.isArray(data.data) ? data.data : [];
        const elapsedSec = Math.max(1, Math.round((Date.now() - job.startedAt) / 1000));
        if (!items.length) {
          throw new Error("Muse AI không trả về ảnh nào.");
        }

        const newEntries = items.map((item) => {
          const url = item.url || (item.b64_json ? `data:image/png;base64,${item.b64_json}` : "");
          return {
            url,
            prompt: rawPrompt,
            aspectRatio,
            accountLabel: item.account_label || (autoProxyHdr ? autoProxyHdr.split("·").pop().trim() : ""),
            shieldSummary: shieldHdr,
            chatDeleted: item.chat_deleted,
            elapsedSec,
            batchId: jobId,
            hasRefs: refUrls.length > 0
          };
        }).filter((x) => !!x.url);

        if (newEntries.length) {
          try {
            const saved = await apiJson("/api/images/history", {
              method: "POST",
              body: JSON.stringify({ items: newEntries })
            });
            const added = Array.isArray(saved.added) ? saved.added : newEntries;
            imgHistoryItems = [...added, ...imgHistoryItems];
          } catch {
            const fallback = newEntries.map((x, idx) => ({ ...x, id: `local_${Date.now()}_${idx}` }));
            imgHistoryItems = [...fallback, ...imgHistoryItems];
          }
          renderImgGallery();
          if (newEntries[0]?.url) {
            recordPortalTask("Tạo Ảnh AI", "image", rawPrompt, newEntries[0].url);
          }
          toast(`Đã tạo xong ${newEntries.length} ảnh (${elapsedSec}s)!`, "ok");
        }
      } catch (err) {
        toast("Lỗi tạo ảnh: " + err.message, "err");
      } finally {
        imgActiveJobs = imgActiveJobs.filter((j) => j.id !== jobId);
        renderImgActiveJobs();
        $("imgStatusText").textContent = imgActiveJobs.length
          ? `Đang chạy ${imgActiveJobs.length} đợt...`
          : `Sẵn sàng (${imgHistoryItems.length} ảnh)`;
      }
    })();
  });

  syncImgPillsFromSelects();

  // --- 4. Tạo Video AI ---
  let vidMode = "idea";
  let vidCgDefaultTpl = "";
  let vidRefImages = [];
  let vidCgConfig = null;
  let vidCgActsState = {};
  let vidProcArtifacts = { threejsHtml: "", blenderPy: "", filenameBase: "procedural-cg" };
  let vidCgSubTab = "storyboard";
  let vidFfmpegAvailable = false;
  let vidLastVideoUrl = "";
  let vidChainStartFrame = "";
  let vidChainClips = [];

  function genRandomSeedStr() {
    return String(100000 + Math.floor(Math.random() * 899999));
  }
  if ($("vidLockedSeed") && !$("vidLockedSeed").value.trim()) {
    $("vidLockedSeed").value = genRandomSeedStr();
  }

  function setStageVideo(url, autoplay = true, meta = null) {
    vidLastVideoUrl = url || "";
    if ($("vidStage")) {
      $("vidStage").innerHTML = url
        ? `<video controls ${autoplay ? "autoplay" : ""} src="${escAccHtml(url)}"></video>`
        : `<div class="empty-state"><div style="font-size:28px;margin-bottom:6px;opacity:0.75;">🎬</div><div>Nhập ý tưởng ở cột trái và bấm <strong>Bắt đầu tạo Video</strong> (hoặc <code>Ctrl+Enter</code>).</div><div class="muted" style="font-size:12px;margin-top:4px;">Hỗ trợ gửi nhiều video song song trên toàn bộ tài khoản Muse / Google Flow.</div></div>`;
    }
    if ($("btnVidCaptureLastFrame")) {
      $("btnVidCaptureLastFrame").classList.toggle("hidden", !url);
    }
    const dlBtn = $("btnVidDownloadCurrent");
    if (dlBtn) {
      dlBtn.classList.toggle("hidden", !url);
      if (url) {
        dlBtn.href = url;
        const fname = (url.split("/").pop() || "muse-video.mp4").split("?")[0];
        dlBtn.setAttribute("download", fname.endsWith(".mp4") ? fname : "muse-video.mp4");
      }
    }
    if (meta && $("vidPlayerShieldBadge")) {
      const sb = $("vidPlayerShieldBadge");
      if (meta.shieldSummary) {
        sb.textContent = `🛡️ ${meta.shieldSummary}`;
        sb.classList.remove("hidden");
      } else {
        sb.classList.add("hidden");
      }
    }
    if (typeof renderVidQueueList === "function") {
      renderVidQueueList();
    }
  }

  function setChainStartFrame(dataUrl, persist = true) {
    vidChainStartFrame = dataUrl || "";
    if ($("vidStartFrameBanner")) {
      $("vidStartFrameBanner").classList.toggle("hidden", !vidChainStartFrame);
    }
    if ($("vidStartFrameThumb") && vidChainStartFrame) {
      $("vidStartFrameThumb").src = vidChainStartFrame;
    }
    renderVidRefThumbs();
    if (persist) persistVideoWorkspace();
  }

  function renderVidChainReel() {
    const box = $("vidChainBox");
    const list = $("vidChainList");
    const cnt = $("vidChainCount");
    if (!box || !list) return;
    if (cnt) cnt.textContent = String(vidChainClips.length);
    box.classList.toggle("hidden", vidChainClips.length === 0);
    if (!vidChainClips.length) {
      list.innerHTML = "";
      return;
    }
    list.innerHTML = vidChainClips.map((c, idx) => `
      <div class="vid-chain-node" data-chain-idx="${idx}">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;">
          <strong>Đoạn #${idx + 1}</strong>
          <div class="btn-group">
            <button class="btn btn-ghost btn-sm" type="button" data-chain-use="${idx}" title="Dùng Frame cuối đoạn này làm Start Frame">📸 Nối tiếp</button>
            <button class="btn btn-ghost btn-sm" type="button" data-chain-rm="${idx}" title="Xóa đoạn">×</button>
          </div>
        </div>
        <video controls src="${escAccHtml(c.clipUrl || "")}"></video>
        ${c.lastFrame ? `
          <div class="vid-chain-frame-pill">
            <img src="${c.lastFrame}" alt="Frame cuối #${idx + 1}" />
            <span>Frame cuối → Start cảnh ${idx + 2}</span>
          </div>` : `<div class="muted" style="font-size:11.5px;">Chưa trích frame cuối</div>`}
        <div class="muted" style="font-size:11.5px;max-height:34px;overflow:hidden;">${escAccHtml(c.prompt || "")}</div>
      </div>
    `).join("");

    list.querySelectorAll("[data-chain-rm]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const i = parseInt(btn.dataset.chainRm, 10);
        if (!Number.isNaN(i)) {
          vidChainClips.splice(i, 1);
          renderVidChainReel();
          persistVideoWorkspace();
        }
      });
    });
    list.querySelectorAll("[data-chain-use]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const i = parseInt(btn.dataset.chainUse, 10);
        const clip = vidChainClips[i];
        if (!clip) return;
        if (!clip.lastFrame && clip.clipUrl) {
          try {
            const ex = await apiJson("/api/video-studio/extract-last-frame", {
              method: "POST",
              body: JSON.stringify({ videoUrl: clip.clipUrl })
            });
            clip.lastFrame = ex.imageDataUrl || "";
            renderVidChainReel();
          } catch (err) {
            toast(err.message, "err");
            return;
          }
        }
        if (clip.lastFrame) {
          setChainStartFrame(clip.lastFrame);
          setVideoMode("idea", true);
          $("vidPrompt")?.focus();
          toast(`Đã lấy Frame cuối Đoạn #${i + 1} làm Start Frame!`, "ok");
        }
      });
    });
  }

  async function initCgVideoTemplate() {
    try {
      const res = await apiJson("/api/video-studio/template");
      if (res.defaultPromptTemplate) {
        vidCgDefaultTpl = res.defaultPromptTemplate;
        if ($("vidCgPromptTemplate") && !$("vidCgPromptTemplate").value.trim()) {
          $("vidCgPromptTemplate").value = vidCgDefaultTpl;
        }
      }
      vidFfmpegAvailable = !!res.ffmpegAvailable;
      if ($("vidFfmpegHint")) {
        $("vidFfmpegHint").textContent = vidFfmpegAvailable
          ? "✅ Máy đã có ffmpeg: có thể ghép toàn bộ hồi thành 1 MP4."
          : "ℹ️ Máy chưa có ffmpeg trên PATH: vẫn tải được từng clip hồi MP4 riêng.";
      }
    } catch {
      // ignore if core starting
    }
  }
  initCgVideoTemplate();

  function setVideoMode(mode, persist = true) {
    vidMode = "idea";
    if ($("vidIdeaPanel")) $("vidIdeaPanel").classList.remove("hidden");
    if ($("vidPrompt")) $("vidPrompt").required = true;
    if (persist) persistVideoWorkspace();
  }

  function setCgSubTab(tab) {
    vidCgSubTab = ["storyboard", "procedural", "json"].includes(tab) ? tab : "storyboard";
    document.querySelectorAll("#vidCgSubTabs [data-cg-tab]").forEach((b) => {
      b.classList.toggle("active", b.dataset.cgTab === vidCgSubTab);
    });
    if ($("vidCgSubStoryboard")) $("vidCgSubStoryboard").classList.toggle("hidden", vidCgSubTab !== "storyboard");
    if ($("vidCgSubProcedural")) $("vidCgSubProcedural").classList.toggle("hidden", vidCgSubTab !== "procedural");
    if ($("vidCgSubJson")) $("vidCgSubJson").classList.toggle("hidden", vidCgSubTab !== "json");
  }

  document.querySelectorAll("#vidModeSwitch [data-vid-mode]").forEach((btn) => {
    btn.addEventListener("click", () => setVideoMode(btn.dataset.vidMode, true));
  });
  document.querySelectorAll("#vidCgSubTabs [data-cg-tab]").forEach((btn) => {
    btn.addEventListener("click", () => setCgSubTab(btn.dataset.cgTab));
  });

  function persistVideoWorkspace(extra = {}) {
    if (extra.lastVideoUrl !== undefined) vidLastVideoUrl = extra.lastVideoUrl;
    const tplVal = $("vidCgPromptTemplate")?.value || "";
    saveWorkspaceState({
      video: {
        mode: vidMode,
        prompt: $("vidPrompt")?.value || "",
        duration: $("vidDuration")?.value || "5",
        aspect: $("vidAspect")?.value || "16:9",
        port: $("vidBrowserPort")?.value || "9222",
        accountId: $("vidAccountSelect")?.value || "",
        proxyId: $("vidProxySelect")?.value || "",
        lastVideoUrl: vidLastVideoUrl,
        lastSessionUrl: lastVideoSessionUrl,
        lastAccountId: lastVideoAccountId,
        lockedSeed: $("vidLockedSeed")?.value || "",
        lockedDna: $("vidLockedDna")?.value || "",
        visualAnchor: $("vidVisualAnchor")?.value || "",
        ideaCamera: $("vidIdeaCamera")?.value || "",
        ideaTransition: $("vidIdeaTransition")?.value || "auto",
        ideaTransitionFocus: $("vidIdeaTransitionFocus")?.value || "",
        includeOrigRefs: $("vidChainIncludeOrigRef")?.checked !== false,
        cgSeamless: $("vidCgSeamlessToggle")?.checked !== false,
        chainStartFrame: vidChainStartFrame,
        chainClips: vidChainClips,
        cgProjectTitle: $("vidCgProjectTitle")?.value || "",
        cgStoryInput: $("vidCgStoryInput")?.value || "",
        cgDuration: $("vidCgDuration")?.value || "20",
        cgAspect: $("vidCgAspect")?.value || "16:9",
        cgResolution: $("vidCgResolution")?.value || "4K",
        cgPromptTemplate: (vidCgDefaultTpl && tplVal === vidCgDefaultTpl) ? "" : tplVal,
        cgRefImages: vidRefImages,
        cgConfig: vidCgConfig,
        cgActsState: vidCgActsState,
        procTarget: $("vidProcTarget")?.value || "both",
        ...extra
      }
    });
  }

  function compressImageFileToDataUrl(file, maxDim = 1280) {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onerror = () => reject(new Error("Không đọc được file ảnh"));
      reader.onload = () => {
        const rawUrl = String(reader.result || "");
        const img = new Image();
        img.onerror = () => resolve(rawUrl);
        img.onload = () => {
          const w = img.naturalWidth || img.width;
          const h = img.naturalHeight || img.height;
          if (!w || !h) return resolve(rawUrl);
          const scale = Math.min(1, maxDim / Math.max(w, h));
          const tw = Math.max(1, Math.round(w * scale));
          const th = Math.max(1, Math.round(h * scale));
          const canvas = document.createElement("canvas");
          canvas.width = tw;
          canvas.height = th;
          const ctx = canvas.getContext("2d");
          ctx.drawImage(img, 0, 0, tw, th);
          resolve(canvas.toDataURL("image/jpeg", 0.88));
        };
        img.src = rawUrl;
      };
      reader.readAsDataURL(file);
    });
  }

  function renderVidRefThumbs() {
    const box = $("vidRefThumbs");
    const cntBadge = $("vidRefCountBadge");
    const clearBtn = $("btnVidClearImages");
    if (cntBadge) {
      cntBadge.textContent = `${vidRefImages.length}/4 ảnh`;
    }
    if (clearBtn) {
      clearBtn.classList.toggle("hidden", vidRefImages.length === 0);
    }
    if (!box) return;
    if (!vidRefImages.length) {
      box.innerHTML = "";
      return;
    }
    const offset = vidChainStartFrame ? 2 : 1;
    box.innerHTML = vidRefImages.map((src, idx) => `
      <div class="vid-ref-thumb">
        <img src="${src}" alt="Ảnh mẫu ${idx + 1}" />
        <span class="vid-ref-slot-tag">#${idx + offset}</span>
        <button class="vid-ref-rm" type="button" data-vid-rm-img="${idx}" title="Xóa ảnh">×</button>
      </div>
    `).join("");
    box.querySelectorAll("[data-vid-rm-img]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const i = parseInt(btn.dataset.vidRmImg, 10);
        if (!Number.isNaN(i)) {
          vidRefImages.splice(i, 1);
          renderVidRefThumbs();
          persistVideoWorkspace();
        }
      });
    });
  }

  async function addVidRefFiles(fileList) {
    const files = Array.from(fileList || []).filter((f) => f && f.type && f.type.startsWith("image/"));
    if (!files.length) return;
    for (const f of files) {
      if (vidRefImages.length >= 4) {
        toast("Tối đa 4 ảnh mẫu tham chiếu.", "info");
        break;
      }
      const dataUrl = await compressImageFileToDataUrl(f);
      vidRefImages.push(dataUrl);
    }
    renderVidRefThumbs();
    persistVideoWorkspace();
  }

  if ($("btnVidPickImages")) {
    $("btnVidPickImages").addEventListener("click", () => $("vidRefImagesInput")?.click());
  }
  if ($("vidRefImagesInput")) {
    $("vidRefImagesInput").addEventListener("change", (e) => {
      addVidRefFiles(e.target.files);
      e.target.value = "";
    });
  }
  if ($("btnVidClearImages")) {
    $("btnVidClearImages").addEventListener("click", () => {
      vidRefImages = [];
      renderVidRefThumbs();
      persistVideoWorkspace();
    });
  }
  if ($("vidRefDropzone")) {
    const dz = $("vidRefDropzone");
    dz.addEventListener("dragover", (e) => { e.preventDefault(); dz.classList.add("is-dragover"); });
    dz.addEventListener("dragleave", () => dz.classList.remove("is-dragover"));
    dz.addEventListener("drop", (e) => {
      e.preventDefault();
      dz.classList.remove("is-dragover");
      addVidRefFiles(e.dataTransfer?.files);
    });
  }
  if ($("tab-video")) {
    $("tab-video").addEventListener("paste", (e) => {
      const items = Array.from(e.clipboardData?.items || []);
      const imgFiles = items.filter((it) => it.type && it.type.startsWith("image/")).map((it) => it.getAsFile()).filter(Boolean);
      if (imgFiles.length) {
        e.preventDefault();
        addVidRefFiles(imgFiles);
        toast(`Đã dán ${imgFiles.length} ảnh tham chiếu!`, "ok");
      }
    });
  }

  if ($("btnVidResetPromptTpl")) {
    $("btnVidResetPromptTpl").addEventListener("click", () => {
      if (vidCgDefaultTpl && $("vidCgPromptTemplate")) {
        $("vidCgPromptTemplate").value = vidCgDefaultTpl;
        persistVideoWorkspace();
        toast("Đã khôi phục prompt CG mặc định.", "ok");
      }
    });
  }
  if ($("btnVidCopyPromptTpl")) {
    $("btnVidCopyPromptTpl").addEventListener("click", async () => {
      const val = $("vidCgPromptTemplate")?.value || "";
      await navigator.clipboard?.writeText(val).catch(() => {});
      toast("Đã sao chép Prompt CG!", "ok");
    });
  }
  ["vidCgProjectTitle", "vidCgStoryInput", "vidCgPromptTemplate", "vidCgDuration", "vidCgAspect", "vidCgResolution"].forEach((id) => {
    const el = $(id);
    if (el) el.addEventListener("change", () => persistVideoWorkspace());
  });

  function updateProcCodeViewer() {
    if (!$("vidProcCodePreview")) return;
    const view = $("vidProcCodeViewSelect")?.value || "blender";
    $("vidProcCodePreview").value = view === "threejs"
      ? (vidProcArtifacts.threejsHtml || "")
      : (vidProcArtifacts.blenderPy || "");
  }
  if ($("vidProcCodeViewSelect")) {
    $("vidProcCodeViewSelect").addEventListener("change", updateProcCodeViewer);
  }

  async function generateCgProcedural(silent = false) {
    if (!vidCgConfig) return;
    try {
      const target = $("vidProcTarget")?.value || "both";
      const res = await apiJson("/api/video-studio/procedural", {
        method: "POST",
        body: JSON.stringify({ config: vidCgConfig, target })
      });
      if (res.threejsHtml) vidProcArtifacts.threejsHtml = res.threejsHtml;
      if (res.blenderPy) vidProcArtifacts.blenderPy = res.blenderPy;
      if (res.filenameBase) vidProcArtifacts.filenameBase = res.filenameBase;

      if ($("vidProcPreviewFrame") && vidProcArtifacts.threejsHtml) {
        $("vidProcPreviewFrame").srcdoc = vidProcArtifacts.threejsHtml;
      }
      updateProcCodeViewer();
      if (!silent) toast("Đã sinh Code Procedural (WebGL2/GLSL & Blender Python)!", "ok");
    } catch (err) {
      if (!silent) toast("Lỗi sinh code procedural: " + err.message, "err");
    }
  }

  function renderCgStudio() {
    const card = $("vidCgStudioCard");
    if (!card) return;
    if (!vidCgConfig) {
      card.classList.add("hidden");
      return;
    }
    card.classList.remove("hidden");

    const fmt = vidCgConfig.format_spec || {};
    const resObj = fmt.resolution || {};
    if ($("vidCgResultTitle")) {
      $("vidCgResultTitle").textContent = vidCgConfig.project_title || "CG Technical Script & Studio";
    }
    if ($("vidCgMetaBadges")) {
      $("vidCgMetaBadges").innerHTML = `
        <span class="badge badge-ghost">${fmt.duration_seconds || 20}s · ${fmt.fps || 60}fps</span>
        <span class="badge badge-ghost">${resObj.label || "4K"} (${resObj.width || 3840}×${resObj.height || 2160})</span>
        <span class="badge badge-java">${escAccHtml(fmt.aspect_ratio || "16:9")}</span>`;
    }

    const palette = vidCgConfig.visual_style?.palette || {};
    if ($("vidCgPaletteBox")) {
      $("vidCgPaletteBox").innerHTML = Object.entries(palette).map(([k, hex]) => `
        <span class="vid-swatch-chip" title="${escAccHtml(k)}: ${escAccHtml(String(hex))}">
          <span class="vid-swatch-dot" style="background:${escAccHtml(String(hex))};"></span>
          <strong>${escAccHtml(k)}</strong>
          <code>${escAccHtml(String(hex))}</code>
        </span>
      `).join("");
    }

    if ($("vidCgJsonEditor")) {
      $("vidCgJsonEditor").value = JSON.stringify(vidCgConfig, null, 2);
    }
    if ($("vidCgLockBlock") && document.activeElement !== $("vidCgLockBlock")) {
      $("vidCgLockBlock").value = vidCgConfig.lock_block || $("vidLockedDna")?.value || "";
    }
    if ($("vidCgVisualAnchor") && document.activeElement !== $("vidCgVisualAnchor")) {
      $("vidCgVisualAnchor").value = vidCgConfig.visual_anchor || $("vidVisualAnchor")?.value || "";
    }

    renderCgStoryboardCards();
  }

  if ($("vidCgLockBlock")) {
    $("vidCgLockBlock").addEventListener("change", () => {
      const val = $("vidCgLockBlock").value.trim();
      if ($("vidLockedDna")) $("vidLockedDna").value = val;
      if (vidCgConfig) {
        vidCgConfig.lock_block = val;
        if ($("vidCgJsonEditor")) $("vidCgJsonEditor").value = JSON.stringify(vidCgConfig, null, 2);
      }
      persistVideoWorkspace();
    });
  }
  if ($("vidCgVisualAnchor")) {
    $("vidCgVisualAnchor").addEventListener("change", () => {
      const val = $("vidCgVisualAnchor").value.trim();
      if ($("vidVisualAnchor")) $("vidVisualAnchor").value = val;
      if (vidCgConfig) {
        vidCgConfig.visual_anchor = val;
        if ($("vidCgJsonEditor")) $("vidCgJsonEditor").value = JSON.stringify(vidCgConfig, null, 2);
      }
      persistVideoWorkspace();
    });
  }

  function renderCgStoryboardCards() {
    const box = $("vidStoryboardList");
    if (!box || !vidCgConfig) return;
    const acts = Array.isArray(vidCgConfig.storyboard) ? vidCgConfig.storyboard : [];
    if (!acts.length) {
      box.innerHTML = `<div class="empty-state">Chưa có hồi nào trong storyboard.</div>`;
      return;
    }
    box.innerHTML = acts.map((act, idx) => {
      const tr = Array.isArray(act.time_range_sec) ? act.time_range_sec : [0, 5];
      const fr = Array.isArray(act.frame_range) ? act.frame_range : [0, 300];
      const span = Math.max(1, Number(tr[1]) - Number(tr[0]));
      const st = vidCgActsState[idx] || {};
      const defaultDur = st.durationSec || (span >= 7.5 ? 10 : 5);
      const isDrawing = st.status === "drawing" || st.status === "processing";
      let statusBadge = `<span class="badge badge-ghost">Chờ render</span>`;
      if (isDrawing) statusBadge = `<span class="badge badge-drawing">⏳ Đang render (${st.progress ?? 0}%)</span>`;
      else if (st.status === "completed") statusBadge = `<span class="badge badge-ok">✓ Hoàn tất</span>`;
      else if (st.status === "failed") statusBadge = `<span class="badge badge-err">✕ Lỗi</span>`;

      const startFrameBadgeHtml = st.startFrameUrl
        ? `<div class="vid-chain-frame-pill">
             <img src="${st.startFrameUrl}" alt="Start Frame Hồi ${idx + 1}" />
             <span>Start Frame lấy từ Frame cuối Hồi ${idx}</span>
           </div>`
        : "";

      const playerHtml = st.videoUrl
        ? `<video controls src="${escAccHtml(st.videoUrl)}"></video>
           <div class="btn-group" style="margin-top:6px;">
             <a class="btn btn-secondary btn-sm" href="${escAccHtml(st.videoUrl)}" download="cg-act-${idx + 1}.mp4">⬇️ Tải Clip Hồi ${idx + 1}</a>
             <button class="btn btn-ghost btn-sm" type="button" data-cg-use-last="${idx}" title="Trích Frame cuối sang cảnh tiếp theo">📸 Lấy Frame cuối</button>
           </div>`
        : (st.error
            ? `<div class="comic-anim-placeholder" style="color:var(--danger);">${escAccHtml(st.error)}</div>`
            : `<div class="comic-anim-placeholder">Chưa render clip Hồi ${idx + 1}<br/>(Sẽ dùng ${st.startFrameUrl ? "Frame cuối Hồi " + idx + " + ảnh gốc" : "ảnh mẫu + mô tả hồi này"})</div>`);

      return `
        <div class="vid-act-card ${isDrawing ? "is-drawing" : ""}" data-cg-act-idx="${idx}">
          <div style="display:flex;flex-direction:column;gap:8px;min-width:0;">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;">
              <div>
                <strong>Hồi ${act.act || (idx + 1)}: ${escAccHtml(act.name || "")}</strong>
                <span class="muted" style="margin-left:8px;">${Number(tr[0]).toFixed(1)}s → ${Number(tr[1]).toFixed(1)}s · Frame ${fr[0]}–${fr[1]}</span>
              </div>
              ${statusBadge}
            </div>
            ${startFrameBadgeHtml}
            <div class="form-group" style="margin:0;">
              <label style="font-size:11.5px;">② Hành động tiếp nối (tiếng Anh / mô tả diễn biến hồi)</label>
              <textarea class="vid-act-desc" rows="2" data-cg-act-action="${idx}">${escAccHtml(act.action || act.description || "")}</textarea>
            </div>
            <div class="form-group" style="margin:0;">
              <label style="font-size:11.5px;">③ Chuyển động máy quay (Camera Flow)</label>
              <textarea rows="2" data-cg-act-camera="${idx}">${escAccHtml(act.camera || "")}</textarea>
            </div>
            <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;">
              <label style="font-size:11.5px;margin:0;">Nối sang hồi sau:</label>
              <select style="width:auto;padding:4px 8px;font-size:12px;" data-cg-act-transition="${idx}">
                ${[["auto", "Tự động"], ["match_cut", "Match Cut"], ["whip_pan", "Whip Pan"], ["object_wipe", "Object Wipe"], ["push_pull", "Push / Pull"], ["none", "Không dùng"]]
                  .map(([v, l]) => `<option value="${v}" ${(act.transition || "auto") === v ? "selected" : ""}>${l}</option>`).join("")}
              </select>
              <input type="text" style="flex:1;min-width:110px;padding:4px 8px;font-size:12px;" placeholder="Vật thể (Push/Pull)" value="${escAccHtml(act.transition_focus || "")}" data-cg-act-focus="${idx}" />
            </div>
            ${(act.transition_in || act.transition_out) ? `<div class="muted" style="font-size:11px;line-height:1.35;">${act.transition_in ? `<div><b>Intro:</b> ${escAccHtml(act.transition_in)}</div>` : ""}${act.transition_out ? `<div><b>Outro:</b> ${escAccHtml(act.transition_out)}</div>` : ""}</div>` : ""}
            <div class="btn-group">
              <select class="vid-act-dur" data-cg-act-dur="${idx}" style="width:auto;">
                <option value="5" ${defaultDur === 5 ? "selected" : ""}>Muse 5 giây</option>
                <option value="10" ${defaultDur === 10 ? "selected" : ""}>Muse 10 giây</option>
              </select>
              <button class="btn btn-primary btn-sm" type="button" data-cg-render-act="${idx}" ${isDrawing ? "disabled" : ""}>
                ${st.videoUrl ? "↻ Render lại hồi này" : "🎬 Render hồi này"}
              </button>
            </div>
          </div>
          <div>${playerHtml}</div>
        </div>`;
    }).join("");

    const syncActToJson = () => {
      if ($("vidCgJsonEditor")) $("vidCgJsonEditor").value = JSON.stringify(vidCgConfig, null, 2);
      persistVideoWorkspace();
    };
    box.querySelectorAll("[data-cg-act-action]").forEach((ta) => {
      ta.addEventListener("change", () => {
        const i = parseInt(ta.dataset.cgActAction, 10);
        if (vidCgConfig?.storyboard?.[i]) {
          vidCgConfig.storyboard[i].action = ta.value;
          vidCgConfig.storyboard[i].description = ta.value;
          syncActToJson();
        }
      });
    });
    box.querySelectorAll("[data-cg-act-camera]").forEach((ta) => {
      ta.addEventListener("change", () => {
        const i = parseInt(ta.dataset.cgActCamera, 10);
        if (vidCgConfig?.storyboard?.[i]) {
          vidCgConfig.storyboard[i].camera = ta.value;
          syncActToJson();
        }
      });
    });
    box.querySelectorAll("[data-cg-act-transition]").forEach((sel) => {
      sel.addEventListener("change", () => {
        const i = parseInt(sel.dataset.cgActTransition, 10);
        if (vidCgConfig?.storyboard?.[i]) {
          vidCgConfig.storyboard[i].transition = sel.value;
          delete vidCgConfig.storyboard[i].transition_out;
          syncActToJson();
        }
      });
    });
    box.querySelectorAll("[data-cg-act-focus]").forEach((inp) => {
      inp.addEventListener("change", () => {
        const i = parseInt(inp.dataset.cgActFocus, 10);
        if (vidCgConfig?.storyboard?.[i]) {
          vidCgConfig.storyboard[i].transition_focus = inp.value;
          syncActToJson();
        }
      });
    });
    box.querySelectorAll("[data-cg-act-dur]").forEach((sel) => {
      sel.addEventListener("change", () => {
        const i = parseInt(sel.dataset.cgActDur, 10);
        vidCgActsState[i] = { ...(vidCgActsState[i] || {}), durationSec: parseInt(sel.value, 10) || 5 };
        persistVideoWorkspace();
      });
    });
    box.querySelectorAll("[data-cg-render-act]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const i = parseInt(btn.dataset.cgRenderAct, 10);
        renderSingleCgAct(i);
      });
    });
    box.querySelectorAll("[data-cg-use-last]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const i = parseInt(btn.dataset.cgUseLast, 10);
        const clipUrl = vidCgActsState[i]?.videoUrl;
        if (!clipUrl) return;
        btn.disabled = true;
        try {
          const ex = await apiJson("/api/video-studio/extract-last-frame", {
            method: "POST",
            body: JSON.stringify({ videoUrl: clipUrl })
          });
          if (ex.imageDataUrl) {
            vidCgActsState[i] = { ...(vidCgActsState[i] || {}), lastFrameUrl: ex.imageDataUrl };
            if (i + 1 < acts.length) {
              vidCgActsState[i + 1] = { ...(vidCgActsState[i + 1] || {}), startFrameUrl: ex.imageDataUrl };
              toast(`Đã gắn Frame cuối Hồi ${i + 1} làm Start Frame cho Hồi ${i + 2}!`, "ok");
            } else {
              setChainStartFrame(ex.imageDataUrl);
              toast(`Đã lấy Frame cuối Hồi ${i + 1} làm Start Frame tiếp theo!`, "ok");
            }
            renderCgStoryboardCards();
            persistVideoWorkspace();
          }
        } catch (err) {
          toast("Lỗi trích frame cuối: " + err.message, "err");
        } finally {
          btn.disabled = false;
        }
      });
    });
  }

  async function pollCgActTask(actIndex, taskId) {
    const maxLoops = 150;
    for (let loop = 0; loop < maxLoops; loop++) {
      const status = await apiJson(`/api/videos/${taskId}`);
      const pct = status.progress ?? 10;
      if (status.status === "completed" || status.status === "succeeded") {
        const videoUrl = status.url || status?.data?.[0]?.url || "";
        vidCgActsState[actIndex] = {
          ...(vidCgActsState[actIndex] || {}),
          status: "completed",
          progress: 100,
          taskId: "",
          videoUrl,
          error: ""
        };
        renderCgStoryboardCards();
        persistVideoWorkspace();
        if (videoUrl) {
          recordPortalTask("Tạo Video AI", "video", `${vidCgConfig?.project_title || "CG"} · Hồi ${actIndex + 1}`, videoUrl);
        }
        return videoUrl;
      }
      if (status.status === "failed" || status.status === "error") {
        const errMsg = typeof status.error === "string"
          ? status.error
          : (status.error?.message || status.error_message || "Render hồi thất bại");
        vidCgActsState[actIndex] = {
          ...(vidCgActsState[actIndex] || {}),
          status: "failed",
          taskId: "",
          error: errMsg
        };
        renderCgStoryboardCards();
        persistVideoWorkspace();
        throw new Error(errMsg);
      }
      vidCgActsState[actIndex] = {
        ...(vidCgActsState[actIndex] || {}),
        status: "drawing",
        progress: pct,
        taskId
      };
      renderCgStoryboardCards();
      await new Promise((r) => setTimeout(r, 3000));
    }
    throw new Error("Hết thời gian chờ render Hồi " + (actIndex + 1));
  }

  async function renderSingleCgAct(actIndex, overrideStartFrame = "") {
    if (!vidCgConfig?.storyboard?.[actIndex]) return "";
    const act = vidCgConfig.storyboard[actIndex];
    const durSel = document.querySelector(`[data-cg-act-dur="${actIndex}"]`);
    const clipDur = parseInt(durSel?.value || (vidCgActsState[actIndex]?.durationSec) || "5", 10) || 5;
    const aspectRatio = vidCgConfig.format_spec?.aspect_ratio || $("vidCgAspect")?.value || "16:9";
    const accountId = $("vidAccountSelect")?.value || "";
    const proxyId = $("vidProxySelect")?.value || "";
    const startFrame = overrideStartFrame || vidCgActsState[actIndex]?.startFrameUrl || "";
    const lockedDna = $("vidLockedDna")?.value.trim() || "";
    const seed = $("vidLockedSeed")?.value.trim() || "";
    const includeOriginalRefs = $("vidChainIncludeOrigRef")?.checked !== false;

    vidCgActsState[actIndex] = {
      ...(vidCgActsState[actIndex] || {}),
      startFrameUrl: startFrame,
      status: "drawing",
      progress: 5,
      durationSec: clipDur,
      error: ""
    };
    renderCgStoryboardCards();
    persistVideoWorkspace();

    try {
      const resp = await apiJson("/api/video-studio/render-act", {
        method: "POST",
        body: JSON.stringify({
          config: vidCgConfig,
          actIndex,
          duration: clipDur,
          aspectRatio,
          descriptionOverride: act.description || "",
          images: vidRefImages,
          originalImages: vidRefImages,
          startFrame: startFrame || undefined,
          lockedDna: lockedDna || undefined,
          seed: seed || undefined,
          includeOriginalRefs,
          account_id: accountId || undefined,
          proxy_id: proxyId || undefined,
          video_provider: $("vidProviderSelect")?.value || "muse",
          google_model: $("vidGoogleModelSelect")?.value || undefined,
          google_mode: $("vidGoogleModeSelect")?.value || undefined,
          google_account_id: $("vidGoogleAccountSelect")?.value || undefined,
          fallback_to_muse: $("vidFallbackMuse") ? !!$("vidFallbackMuse").checked : true,
          auto_delete_chat: $("vidAutoDeleteChat") ? !!$("vidAutoDeleteChat").checked : true
        })
      });
      const taskId = resp.id || resp.task_id;
      if (!taskId) throw new Error("Không nhận được task ID từ Muse Video.");
      vidCgActsState[actIndex].taskId = taskId;
      persistVideoWorkspace();
      const videoUrl = await pollCgActTask(actIndex, taskId);
      toast(`Đã render xong Hồi ${actIndex + 1}!`, "ok");
      return videoUrl || "";
    } catch (err) {
      vidCgActsState[actIndex] = {
        ...(vidCgActsState[actIndex] || {}),
        status: "failed",
        taskId: "",
        error: err.message
      };
      renderCgStoryboardCards();
      persistVideoWorkspace();
      toast(`Hồi ${actIndex + 1}: ${err.message}`, "err");
      return "";
    }
  }

  async function runCgAnalyze(mode) {
    const projectTitle = $("vidCgProjectTitle")?.value.trim() || "";
    const storyInput = mode === "idea"
      ? ($("vidPrompt")?.value.trim() || "")
      : ($("vidCgStoryInput")?.value.trim() || "");
    const duration = parseInt($("vidCgDuration")?.value || "20", 10) || 20;
    const aspectRatio = mode === "idea"
      ? ($("vidAspect")?.value || "16:9")
      : ($("vidCgAspect")?.value || "16:9");
    const resolutionLabel = $("vidCgResolution")?.value || "4K";
    const customPromptTemplate = $("vidCgPromptTemplate")?.value || "";
    const accountId = $("vidAccountSelect")?.value || "";
    const proxyId = $("vidProxySelect")?.value || "";

    if (mode === "image" && !vidRefImages.length) {
      toast("Hãy upload hoặc dán ít nhất 1 ảnh mẫu trước!", "err");
      return;
    }
    if (mode === "idea" && !storyInput && !projectTitle) {
      toast("Hãy nhập ý tưởng video trước khi lên kịch bản CG JSON!", "err");
      return;
    }

    if ($("btnVidAnalyzeCg")) $("btnVidAnalyzeCg").disabled = true;
    if ($("btnVidIdeaToCg")) $("btnVidIdeaToCg").disabled = true;
    startProgress("vid", mode === "image" ? "Đang soi ảnh mẫu & trích xuất CG JSON..." : "Đang chuyển ý tưởng thành CG JSON...", 15);
    try {
      const res = await apiJson("/api/video-studio/analyze", {
        method: "POST",
        body: JSON.stringify({
          mode,
          images: vidRefImages,
          projectTitle: projectTitle || (mode === "idea" ? storyInput.slice(0, 48) : ""),
          storyInput,
          duration,
          aspectRatio,
          resolutionLabel,
          customPromptTemplate,
          account_id: accountId || undefined,
          proxy_id: proxyId || undefined
        })
      });
      vidCgConfig = res.config;
      vidCgActsState = {};
      // Auto-fill Khóa 4 phần (Nhân vật/Bối cảnh + Visual Anchor) nếu người dùng chưa nhập
      if ($("vidLockedDna") && !$("vidLockedDna").value.trim() && vidCgConfig) {
        if (vidCgConfig.lock_block) {
          $("vidLockedDna").value = vidCgConfig.lock_block;
        } else {
          const hero = vidCgConfig.hero_subject_spec || {};
          const autoDna = [hero.type, ...(hero.structural_features || [])].filter(Boolean).join("; ");
          $("vidLockedDna").value = autoDna;
        }
      }
      if ($("vidVisualAnchor") && !$("vidVisualAnchor").value.trim() && vidCgConfig) {
        if (vidCgConfig.visual_anchor) {
          $("vidVisualAnchor").value = vidCgConfig.visual_anchor;
        } else {
          const vs = vidCgConfig.visual_style || {};
          const pal = Object.entries(vs.palette || {}).map(([k, v]) => `${k}:${v}`).join(", ");
          $("vidVisualAnchor").value = [vs.aesthetic, pal ? `Palette(${pal})` : ""].filter(Boolean).join("; ");
        }
      }
      renderCgStudio();
      setCgSubTab("storyboard");
      await generateCgProcedural(true);
      persistVideoWorkspace();
      finishProgress("vid", true, "Đã xuất CG JSON & Code Procedural!");
      toast("Đã tạo cấu hình CG JSON & Live 3D Preview!", "ok");
    } catch (err) {
      finishProgress("vid", false, err.message);
      toast("Lỗi phân tích CG JSON: " + err.message, "err");
    } finally {
      if ($("btnVidAnalyzeCg")) $("btnVidAnalyzeCg").disabled = false;
      if ($("btnVidIdeaToCg")) $("btnVidIdeaToCg").disabled = false;
    }
  }

  if ($("btnVidAnalyzeCg")) $("btnVidAnalyzeCg").addEventListener("click", () => runCgAnalyze("image"));
  if ($("btnVidIdeaToCg")) $("btnVidIdeaToCg").addEventListener("click", () => runCgAnalyze("idea"));

  if ($("btnVidApplyJson")) {
    $("btnVidApplyJson").addEventListener("click", async () => {
      try {
        const res = await apiJson("/api/video-studio/validate-json", {
          method: "POST",
          body: JSON.stringify({ jsonText: $("vidCgJsonEditor").value })
        });
        vidCgConfig = res.config;
        renderCgStudio();
        await generateCgProcedural(true);
        persistVideoWorkspace();
        toast("Đã áp dụng & chuẩn hóa CG JSON!", "ok");
      } catch (err) {
        toast(err.message, "err");
      }
    });
  }
  if ($("btnVidCopyJson")) {
    $("btnVidCopyJson").addEventListener("click", async () => {
      await navigator.clipboard?.writeText($("vidCgJsonEditor")?.value || "").catch(() => {});
      toast("Đã sao chép CG JSON!", "ok");
    });
  }
  function triggerTextDownload(filename, text, mime = "text/plain;charset=utf-8") {
    const blob = new Blob([text], { type: mime });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
  if ($("btnVidDownloadJson")) {
    $("btnVidDownloadJson").addEventListener("click", () => {
      const base = vidProcArtifacts.filenameBase || "procedural-cg";
      triggerTextDownload(`${base}.json`, $("vidCgJsonEditor")?.value || JSON.stringify(vidCgConfig || {}, null, 2), "application/json");
    });
  }
  if ($("btnVidGenProcedural")) $("btnVidGenProcedural").addEventListener("click", () => generateCgProcedural(false));
  if ($("btnVidTogglePreview")) {
    $("btnVidTogglePreview").addEventListener("click", () => {
      $("vidProcPreviewWrap")?.classList.toggle("hidden");
    });
  }
  if ($("btnVidDownloadHtml")) {
    $("btnVidDownloadHtml").addEventListener("click", async () => {
      if (!vidProcArtifacts.threejsHtml) await generateCgProcedural(true);
      if (vidProcArtifacts.threejsHtml) {
        triggerTextDownload(`${vidProcArtifacts.filenameBase || "procedural-cg"}.html`, vidProcArtifacts.threejsHtml, "text/html");
      }
    });
  }
  if ($("btnVidDownloadPy")) {
    $("btnVidDownloadPy").addEventListener("click", async () => {
      if (!vidProcArtifacts.blenderPy) await generateCgProcedural(true);
      if (vidProcArtifacts.blenderPy) {
        triggerTextDownload(`${vidProcArtifacts.filenameBase || "procedural-cg"}_blender.py`, vidProcArtifacts.blenderPy, "text/x-python");
      }
    });
  }
  if ($("btnVidCopyProcCode")) {
    $("btnVidCopyProcCode").addEventListener("click", async () => {
      const code = $("vidProcCodePreview")?.value || vidProcArtifacts.blenderPy || vidProcArtifacts.threejsHtml || "";
      await navigator.clipboard?.writeText(code).catch(() => {});
      toast("Đã sao chép mã Procedural!", "ok");
    });
  }
  async function runSeamlessMerge(urls, titleLabel, trimJoinSec = 0.08) {
    const clean = (urls || []).filter(Boolean);
    if (!clean.length) {
      toast("Chưa có clip hoàn tất nào để ghép.", "err");
      return "";
    }
    const res = await apiJson("/api/video-studio/merge-seamless", {
      method: "POST",
      body: JSON.stringify({
        urls: clean,
        title: titleLabel || "cg-seamless",
        trimJoinSec
      })
    });
    if (!res.ok) {
      toast(res.message || "Không thể ghép video (kiểm tra ffmpeg).", "err");
      return "";
    }
    if (res.url) {
      setStageVideo(res.url, true);
      recordPortalTask("Tạo Video AI", "video", `${titleLabel || "Video"} (Ghép liền mạch ${res.clipCount || clean.length} đoạn)`, res.url);
      persistVideoWorkspace({ lastVideoUrl: res.url });
      toast(res.message || "Đã ghép hoàn chỉnh 1 file MP4 liền mạch!", "ok");
      return res.url;
    }
    return "";
  }

  if ($("btnVidRenderAllActs")) {
    $("btnVidRenderAllActs").addEventListener("click", async () => {
      const acts = vidCgConfig?.storyboard || [];
      if (!acts.length) return;
      const btn = $("btnVidRenderAllActs");
      btn.disabled = true;
      const seamless = $("vidCgSeamlessToggle")?.checked !== false;
      try {
        if (seamless) {
          toast(`🔗 Chế độ Liền mạch: render tuần tự ${acts.length} hồi (Frame cuối → Frame đầu)...`, "info");
          let carryFrame = vidCgActsState[0]?.startFrameUrl || "";
          for (let i = 0; i < acts.length; i++) {
            const st = vidCgActsState[i] || {};
            let clipUrl = st.status === "completed" && st.videoUrl ? st.videoUrl : "";
            if (!clipUrl) {
              clipUrl = await renderSingleCgAct(i, carryFrame);
            }
            if (!clipUrl) break;
            if (i + 1 < acts.length) {
              if (st.lastFrameUrl) {
                carryFrame = st.lastFrameUrl;
              } else {
                try {
                  toast(`📸 Đang trích Frame cuối Hồi ${i + 1} cho Hồi ${i + 2}...`, "info");
                  const ex = await apiJson("/api/video-studio/extract-last-frame", {
                    method: "POST",
                    body: JSON.stringify({ videoUrl: clipUrl })
                  });
                  carryFrame = ex.imageDataUrl || "";
                  if (carryFrame) {
                    vidCgActsState[i] = { ...(vidCgActsState[i] || {}), lastFrameUrl: carryFrame };
                    vidCgActsState[i + 1] = { ...(vidCgActsState[i + 1] || {}), startFrameUrl: carryFrame };
                    renderCgStoryboardCards();
                    persistVideoWorkspace();
                  }
                } catch (err) {
                  toast(`Cảnh báo trích frame Hồi ${i + 1}: ${err.message}`, "err");
                  carryFrame = "";
                }
              }
            }
          }
          const completedUrls = acts.map((_, i) => vidCgActsState[i]?.videoUrl).filter(Boolean);
          if (completedUrls.length >= 2) {
            await runSeamlessMerge(completedUrls, vidCgConfig?.project_title || "cg-seamless", 0.08);
          } else if (completedUrls.length === 1) {
            setStageVideo(completedUrls[0], true);
          }
        } else {
          const indices = acts.map((_, i) => i);
          const conc = await getFreeConcurrency("video");
          toast(`Đang render ${acts.length} hồi song song (${conc} luồng khả dụng)...`, "info");
          await runWithConcurrency(indices, conc, (i) => renderSingleCgAct(i));
        }
      } finally {
        btn.disabled = false;
      }
    });
  }
  if ($("btnVidMergeActs")) {
    $("btnVidMergeActs").addEventListener("click", async () => {
      const acts = vidCgConfig?.storyboard || [];
      const urls = acts.map((_, i) => vidCgActsState[i]?.videoUrl).filter(Boolean);
      const btn = $("btnVidMergeActs");
      btn.disabled = true;
      try {
        const trimSec = $("vidCgSeamlessToggle")?.checked !== false ? 0.08 : 0.0;
        await runSeamlessMerge(urls, vidCgConfig?.project_title || "cg-procedural", trimSec);
      } catch (err) {
        toast("Lỗi ghép video: " + err.message, "err");
      } finally {
        btn.disabled = false;
      }
    });
  }

  // --- Continuity Lock, Seed & Chain Reel Controls ---
  if ($("btnVidGenSeed")) {
    $("btnVidGenSeed").addEventListener("click", () => {
      if ($("vidLockedSeed")) $("vidLockedSeed").value = genRandomSeedStr();
      persistVideoWorkspace();
      toast("Đã tạo Seed cố định mới.", "ok");
    });
  }
  ["vidLockedSeed", "vidLockedDna", "vidVisualAnchor", "vidIdeaCamera", "vidIdeaTransition", "vidIdeaTransitionFocus", "vidChainIncludeOrigRef", "vidCgSeamlessToggle"].forEach((id) => {
    const el = $(id);
    if (el) el.addEventListener("change", () => persistVideoWorkspace());
  });
  if ($("btnVidRefineDna")) {
    $("btnVidRefineDna").addEventListener("click", async () => {
      const btn = $("btnVidRefineDna");
      const draftPrompt = vidMode === "idea"
        ? ($("vidPrompt")?.value.trim() || "")
        : ($("vidCgStoryInput")?.value.trim() || "");
      const dnaInput = $("vidLockedDna")?.value.trim() || "";
      const visualAnchor = $("vidVisualAnchor")?.value.trim() || "";
      const seed = $("vidLockedSeed")?.value.trim() || "";
      const aspectRatio = vidMode === "idea" ? ($("vidAspect")?.value || "16:9") : ($("vidCgAspect")?.value || "16:9");
      btn.disabled = true;
      btn.textContent = "⏳ Đang khóa DNA...";
      try {
        const res = await apiJson("/api/video-studio/refine-continuity", {
          method: "POST",
          body: JSON.stringify({
            prompt: draftPrompt,
            dnaInput,
            visualAnchor,
            seed,
            aspectRatio,
            images: vidRefImages,
            account_id: $("vidAccountSelect")?.value || undefined,
            proxy_id: $("vidProxySelect")?.value || undefined
          })
        });
        if (res.seed && $("vidLockedSeed")) $("vidLockedSeed").value = res.seed;
        if (res.dnaBlock && $("vidLockedDna")) $("vidLockedDna").value = res.dnaBlock;
        if (res.visualAnchor && $("vidVisualAnchor")) $("vidVisualAnchor").value = res.visualAnchor;
        if (vidCgConfig) {
          if (res.dnaBlock) vidCgConfig.lock_block = res.dnaBlock;
          if (res.visualAnchor) vidCgConfig.visual_anchor = res.visualAnchor;
          renderCgStudio();
        }
        if (res.improvedPrompt) {
          if (vidMode === "idea" && $("vidPrompt")) $("vidPrompt").value = res.improvedPrompt;
          else if (vidMode === "image" && $("vidCgStoryInput")) $("vidCgStoryInput").value = res.improvedPrompt;
        }
        persistVideoWorkspace();
        toast("Đã khóa DNA chi tiết & loại bỏ từ ngữ mơ hồ!", "ok");
      } catch (err) {
        toast("Lỗi khóa DNA: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "✨ AI Chiết xuất / Chống mơ hồ";
      }
    });
  }
  if ($("btnVidClearStartFrame")) {
    $("btnVidClearStartFrame").addEventListener("click", () => {
      setChainStartFrame("");
      toast("Đã bỏ Start Frame khóa.", "info");
    });
  }
  if ($("btnVidCaptureLastFrame")) {
    $("btnVidCaptureLastFrame").addEventListener("click", async () => {
      const url = vidLastVideoUrl || $("vidStage")?.querySelector("video")?.getAttribute("src") || "";
      if (!url) {
        toast("Chưa có video nào đang phát để chụp frame cuối.", "err");
        return;
      }
      const btn = $("btnVidCaptureLastFrame");
      btn.disabled = true;
      btn.textContent = "⏳ Đang trích Frame...";
      try {
        const ex = await apiJson("/api/video-studio/extract-last-frame", {
          method: "POST",
          body: JSON.stringify({ videoUrl: url })
        });
        if (!ex.imageDataUrl) throw new Error("Không lấy được ảnh frame cuối.");
        const existingIdx = vidChainClips.findIndex((c) => c.clipUrl === url);
        if (existingIdx >= 0) {
          vidChainClips[existingIdx].lastFrame = ex.imageDataUrl;
        } else {
          vidChainClips.push({
            clipUrl: url,
            startFrame: vidChainStartFrame || "",
            lastFrame: ex.imageDataUrl,
            prompt: $("vidPrompt")?.value.trim() || "Clip gốc"
          });
        }
        renderVidChainReel();
        setChainStartFrame(ex.imageDataUrl);
        setVideoMode("idea", true);
        $("vidPrompt")?.focus();
        toast("📸 Đã chụp Frame cuối làm Start Image cho cảnh tiếp theo!", "ok");
      } catch (err) {
        toast("Lỗi trích frame cuối: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "📸 Nối cảnh sau (Frame cuối)";
      }
    });
  }
  if ($("btnVidUploadBaseVideo")) {
    $("btnVidUploadBaseVideo").addEventListener("click", () => $("vidUploadBaseVideoInput")?.click());
  }
  if ($("vidUploadBaseVideoInput")) {
    $("vidUploadBaseVideoInput").addEventListener("change", (e) => {
      const file = e.target.files?.[0];
      e.target.value = "";
      if (!file) return;
      if (file.size > 48 * 1024 * 1024) {
        toast("File video quá lớn (hỗ trợ tối đa 48MB).", "err");
        return;
      }
      const reader = new FileReader();
      reader.onload = async () => {
        try {
          toast("⏳ Đang nạp video & trích xuất Frame cuối...", "info");
          const ex = await apiJson("/api/video-studio/extract-last-frame", {
            method: "POST",
            body: JSON.stringify({
              videoDataUrl: String(reader.result || ""),
              stageUpload: true
            })
          });
          if (ex.clipUrl) {
            setStageVideo(ex.clipUrl, false);
            vidChainClips.push({
              clipUrl: ex.clipUrl,
              startFrame: "",
              lastFrame: ex.imageDataUrl || "",
              prompt: file.name
            });
            renderVidChainReel();
          }
          if (ex.imageDataUrl) {
            setChainStartFrame(ex.imageDataUrl);
            setVideoMode("idea", true);
          }
          toast("Đã nạp MP4 gốc & khóa Frame cuối làm Start Image!", "ok");
        } catch (err) {
          toast("Lỗi xử lý video upload: " + err.message, "err");
        }
      };
      reader.readAsDataURL(file);
    });
  }
  if ($("btnVidMergeChain")) {
    $("btnVidMergeChain").addEventListener("click", async () => {
      const btn = $("btnVidMergeChain");
      btn.disabled = true;
      try {
        await runSeamlessMerge(vidChainClips.map((c) => c.clipUrl), "chain-seamless", 0.08);
      } catch (err) {
        toast("Lỗi ghép chuỗi MP4: " + err.message, "err");
      } finally {
        btn.disabled = false;
      }
    });
  }
  if ($("btnVidClearChain")) {
    $("btnVidClearChain").addEventListener("click", () => {
      vidChainClips = [];
      renderVidChainReel();
      persistVideoWorkspace();
    });
  }

  $("btnVidSuggestPrompt").addEventListener("click", async () => {
    const btn = $("btnVidSuggestPrompt");
    btn.disabled = true;
    btn.textContent = "⏳ Đang gợi ý...";
    try {
      const res = await apiJson("/api/wizard/suggest-prompt", {
        method: "POST",
        body: JSON.stringify({
          kind: "video",
          seed: $("vidPrompt").value.trim(),
          aspectRatio: $("vidAspect").value
        })
      });
      if (res.prompt) {
        $("vidPrompt").value = res.prompt;
        if (typeof updateVideoPromptMeta === "function") updateVideoPromptMeta();
      }
      toast("Đã gợi ý ý tưởng tạo video!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ AI gợi ý";
    }
  });

  let lastVideoSessionUrl = "https://muse.ai";
  let lastVideoAccountId = "";

  async function loadVideoSelectors() {
    try {
      const [accData, prxData] = await Promise.all([
        apiJson("/api/admin/accounts").catch(() => ({ accounts: [] })),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] }))
      ]);
      const accSel = $("vidAccountSelect");
      const curAcc = accSel.value;
      const accounts = (accData.accounts || []).filter((a) => a.enabled !== false && isVideoAccount(a));
      if ($("vidRoleWarningBanner")) {
        $("vidRoleWarningBanner").classList.toggle("hidden", accounts.length > 0);
      }
      accSel.innerHTML = `<option value="">Tự động (chỉ TK Tạo Video)</option>` +
        accounts.map((a) => `<option value="${a.id}">${a.label || a.id} (${a.status || "?"})</option>`).join("");
      if (curAcc && accounts.some((a) => a.id === curAcc)) accSel.value = curAcc;

      const prxSel = $("vidProxySelect");
      const curPrx = prxSel.value;
      const proxies = (prxData.proxies || []).filter((p) => p.enabled !== false && p.status === "alive");
      prxSel.innerHTML = `<option value="">Tự động (rảnh + nhanh nhất)</option>` +
        proxies.map((p) => `<option value="${p.id}">${p.proxy_masked} (${p.latency_ms} ms${p.country ? " · " + p.country : ""})</option>`).join("");
      if (curPrx && proxies.some((p) => p.id === curPrx)) prxSel.value = curPrx;

      const gfPrxSel = $("gfFlowProxy");
      if (gfPrxSel) {
        const curGfPrx = gfPrxSel.value;
        const allPrx = (prxData.proxies || []).filter((p) => p.enabled !== false);
        gfPrxSel.innerHTML = `<option value="">Trực tiếp (không proxy)</option>` +
          allPrx.map((p) => `<option value="${p.id}">${p.proxy_masked} (${p.status === "alive" ? `${p.latency_ms || 0}ms` : (p.status || "?")})</option>`).join("");
        if (curGfPrx && allPrx.some((p) => p.id === curGfPrx)) gfPrxSel.value = curGfPrx;
      }
      await loadGoogleAccounts();
      if (typeof updateVideoComposerSummary === "function") updateVideoComposerSummary();
    } catch {
      // ignore
    }
  }

  async function launchMuseBrowserWithGatekeeper(payload) {
    const reqInit = {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload || {})
    };
    const resp = await fetch("/api/browser/launch", reqInit);
    const data = await resp.json().catch(() => ({}));
    if (resp.status === 409 && data && data.gatekeeperBlocked) {
      const reasons = Array.isArray(data.reasons) && data.reasons.length
        ? data.reasons.map((r) => `• ${r}`).join("\n")
        : (data.message || "Proxy không đạt ngưỡng Gatekeeper.");
      const score = data.gatekeeper?.qualityScore != null ? `${data.gatekeeper.qualityScore}/100` : "--";
      const okForce = window.confirm(
        `🛡️ Gatekeeper đã chặn Proxy (${score}):\n\n${reasons}\n\nBạn có muốn MỞ CƯỠNG CHẾ (Force) trình duyệt với proxy này không?`
      );
      if (!okForce) {
        return { cancelled: true, ...data };
      }
      const forceResp = await fetch("/api/browser/launch", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ...(payload || {}), force: true })
      });
      const forceData = await forceResp.json().catch(() => ({}));
      if (!forceResp.ok || forceData.ok === false) {
        throw new Error(forceData.error || forceData.message || `HTTP ${forceResp.status}`);
      }
      return forceData;
    }
    if (!resp.ok || data.ok === false) {
      throw new Error(data.error || data.message || `HTTP ${resp.status}`);
    }
    return data;
  }

  $("btnVidOpenBrowser").addEventListener("click", async () => {
    const btn = $("btnVidOpenBrowser");
    btn.disabled = true;
    try {
      const port = parseInt($("vidBrowserPort").value.trim(), 10) || 9222;
      const accountId = $("vidAccountSelect").value;
      const proxyId = $("vidProxySelect").value;
      const res = await launchMuseBrowserWithGatekeeper({ port, url: "https://muse.ai", accountId, proxyId });
      if (res && !res.cancelled) {
        toast(res.message || `Đã mở Browser trên port ${port}`, "ok");
        loadProxyShield(false);
      }
    } catch (err) {
      toast("Không mở được Browser: " + err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  $("btnVidOpenChatSession").addEventListener("click", async () => {
    try {
      const port = parseInt($("vidBrowserPort").value.trim(), 10) || 9222;
      const accountId = lastVideoAccountId || $("vidAccountSelect").value;
      const proxyId = $("vidProxySelect").value;
      const res = await launchMuseBrowserWithGatekeeper({ port, url: lastVideoSessionUrl, accountId, proxyId });
      if (res && !res.cancelled) {
        toast(res.message || "Đã mở đoạn chat trên Browser!", "ok");
        loadProxyShield(false);
      }
    } catch (err) {
      toast("Không mở được Browser: " + err.message, "err");
    }
  });

  $("btnVidRetry").addEventListener("click", () => {
    $("videoForm").requestSubmit();
  });

  function renderVideoChatCleanupBadge(status) {
    const badgeEl = $("vidChatCleanupBadge");
    if (!badgeEl) return;
    if (!status) {
      badgeEl.classList.add("hidden");
      badgeEl.innerHTML = "";
      return;
    }
    const cd = status.chat_deleted;
    const note = String(status.chat_delete_note || "").trim();
    if (cd === true) {
      badgeEl.classList.remove("hidden");
      badgeEl.innerHTML = `<span class="badge badge-ok" title="${escapeHtml(note || "Đã xóa đoạn chat")}">🧹 Đã xóa chat</span>`;
      return;
    }
    if (cd === false) {
      const shortNote = note ? ` (${note.slice(0, 60)})` : "";
      badgeEl.classList.remove("hidden");
      badgeEl.innerHTML = `<span class="badge badge-warn" title="${escapeHtml(note || "Chưa xóa được đoạn chat")}">⚠️ Chưa xóa được chat${escapeHtml(shortNote)}</span>`;
      return;
    }
    if (note === "disabled") {
      badgeEl.classList.remove("hidden");
      badgeEl.innerHTML = `<span class="badge badge-ghost">Giữ đoạn chat (tắt tự xóa)</span>`;
      return;
    }
    badgeEl.classList.add("hidden");
    badgeEl.innerHTML = "";
  }

  // ==================== STUDIO 2 CỘT: PILLS, COMPOSER & HÀNG ĐỢI SONG SONG ====================
  const VID_QUEUE_STORAGE_KEY = "museportal_video_queue_v1";
  let vidJobsQueue = [];
  const vidActivePollIds = new Set();
  // (lastCookieVideoShield hoisted to top of media studio block)

  function formatVidElapsed(startedAt, finishedAt) {
    const endMs = finishedAt > 0 ? finishedAt : Date.now();
    const sec = Math.max(0, Math.floor((endMs - (startedAt || endMs)) / 1000));
    const m = Math.floor(sec / 60);
    const s = sec % 60;
    return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  }

  function saveVidQueue() {
    try {
      const trimmed = vidJobsQueue.slice(0, 30);
      localStorage.setItem(VID_QUEUE_STORAGE_KEY, JSON.stringify(trimmed));
    } catch {}
  }

  function updateVideoPromptMeta() {
    const len = ($("vidPrompt")?.value || "").trim().length;
    if ($("vidCharCount")) $("vidCharCount").textContent = `${len} ký tự`;
  }

  function syncVideoPillsFromSelects() {
    const prov = $("vidProviderSelect")?.value || "muse";
    const dur = $("vidDuration")?.value || "5";
    const aspect = $("vidAspect")?.value || "16:9";
    document.querySelectorAll("#vidProviderPills [data-vid-provider]").forEach((b) => {
      b.classList.toggle("active", b.dataset.vidProvider === prov);
    });
    document.querySelectorAll("#vidDurationPills [data-vid-dur]").forEach((b) => {
      b.classList.toggle("active", b.dataset.vidDur === String(dur));
    });
    document.querySelectorAll("#vidAspectPills [data-vid-aspect]").forEach((b) => {
      b.classList.toggle("active", b.dataset.vidAspect === aspect);
    });
    updateVideoComposerSummary();
  }

  function updateVideoComposerSummary() {
    const prov = $("vidProviderSelect")?.value || "muse";
    const dur = $("vidDuration")?.value || "5";
    const aspect = $("vidAspect")?.value || "16:9";
    const autoDel = $("vidAutoDeleteChat") ? !!$("vidAutoDeleteChat").checked : true;
    const runningCount = vidJobsQueue.filter((j) => j.status === "queued" || j.status === "running").length;

    const cta = $("vidSubmitBtn");
    if (cta && !cta.dataset.dispatching) {
      const runTag = runningCount > 0 ? ` (+${runningCount} đang chạy)` : "";
      cta.textContent = `🎬 Bắt đầu tạo Video (${dur}s · ${aspect})${runTag}`;
    }

    const topBadge = $("vidShieldTopBadge");
    const summaryEl = $("vidAdvancedSummary");
    if (prov === "google_flow") {
      const port = $("vidGoogleFlowPort")?.value || googleAccountsCache.next_cdp_port || "9322";
      if (topBadge) {
        topBadge.textContent = "🌐 Flow Direct";
        topBadge.className = "badge badge-java";
      }
      if (summaryEl) {
        summaryEl.textContent = `Flow Direct · Port ${port} · ${autoDel ? "🧹 Tự xóa" : "Giữ chat"}`;
      }
      return;
    }
    if (prov === "google_veo") {
      const modelTxt = ($("vidGoogleModelSelect")?.selectedOptions?.[0]?.textContent || "Veo API").split("(")[0].trim();
      if (topBadge) {
        topBadge.textContent = "⚡ Veo API";
        topBadge.className = "badge badge-java";
      }
      if (summaryEl) {
        summaryEl.textContent = `${modelTxt} · ${autoDel ? "🧹 Tự xóa" : "Giữ chat"}`;
      }
      return;
    }

    const accSel = $("vidAccountSelect");
    const accCount = accSel ? Math.max(0, accSel.options.length - 1) : 0;
    const accTxt = accSel && accSel.value
      ? (accSel.selectedOptions?.[0]?.textContent || "1 TK").split("(")[0].trim()
      : (accCount > 0 ? `Auto (${accCount} TK)` : "Auto");
    const cv = lastCookieVideoShield;
    let shieldShort = "🛡️ Shield 6/6";
    if (cv) {
      if (!cv.readyForVideo) {
        shieldShort = "⛔ Kill-Switch chặn";
        if (topBadge) { topBadge.textContent = "⛔ Kill-Switch chặn"; topBadge.className = "badge badge-err"; }
      } else if (cv.gatekeeperMode === "off") {
        shieldShort = "🛡️ 5/6 (GK tắt)";
        if (topBadge) { topBadge.textContent = "🛡️ 5/6 (GK tắt)"; topBadge.className = "badge badge-warn"; }
      } else {
        shieldShort = `🛡️ 6/6 (${cv.cleanAliveProxies || 0} sạch)`;
        if (topBadge) { topBadge.textContent = `🛡️ 6/6 Shield (${cv.cleanAliveProxies || 0} proxy)`; topBadge.className = "badge badge-ok"; }
      }
    } else if (topBadge) {
      topBadge.textContent = "🛡️ 6/6 Shield";
      topBadge.className = "badge badge-ok";
    }
    if (summaryEl) {
      summaryEl.textContent = `${accTxt} · ${shieldShort} · ${autoDel ? "🧹 Tự xóa" : "Giữ chat"}`;
    }
  }

  document.querySelectorAll("#vidProviderPills [data-vid-provider]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const sel = $("vidProviderSelect");
      if (!sel) return;
      sel.value = btn.dataset.vidProvider;
      sel.dispatchEvent(new Event("change"));
      syncVideoPillsFromSelects();
    });
  });
  document.querySelectorAll("#vidDurationPills [data-vid-dur]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const sel = $("vidDuration");
      if (!sel) return;
      sel.value = btn.dataset.vidDur;
      syncVideoPillsFromSelects();
      persistVideoWorkspace();
    });
  });
  document.querySelectorAll("#vidAspectPills [data-vid-aspect]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const sel = $("vidAspect");
      if (!sel) return;
      sel.value = btn.dataset.vidAspect;
      syncVideoPillsFromSelects();
      persistVideoWorkspace();
    });
  });
  ["vidAccountSelect", "vidProxySelect", "vidGoogleModelSelect", "vidGoogleModeSelect", "vidGoogleAccountSelect", "vidGoogleFlowPort", "vidAutoDeleteChat"].forEach((id) => {
    const el = $(id);
    if (el) el.addEventListener("change", () => updateVideoComposerSummary());
  });
  if ($("vidPrompt")) {
    $("vidPrompt").addEventListener("input", () => updateVideoPromptMeta());
    $("vidPrompt").addEventListener("keydown", (e) => {
      if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
        e.preventDefault();
        $("videoForm")?.requestSubmit();
      }
    });
  }
  document.querySelectorAll("#vidPromptChips [data-vid-chip]").forEach((chip) => {
    chip.addEventListener("click", () => {
      const ta = $("vidPrompt");
      if (!ta) return;
      const snippet = chip.dataset.vidChip || "";
      if (!snippet) return;
      const cur = ta.value.trim();
      if (cur.toLowerCase().includes(snippet.toLowerCase())) {
        ta.focus();
        return;
      }
      ta.value = cur ? `${cur}, ${snippet}` : snippet;
      updateVideoPromptMeta();
      ta.focus();
    });
  });

  function renderVidQueueList() {
    const listEl = $("vidQueueList");
    const activeBadge = $("vidQueueActiveBadge");
    const countBadge = $("vidQueueCountBadge");
    const clearBtn = $("btnVidClearFinished");
    const activePill = $("vidActiveJobPill");
    if (!listEl) return;

    const running = vidJobsQueue.filter((j) => j.status === "queued" || j.status === "running");
    const finishedCount = vidJobsQueue.length - running.length;
    if (activeBadge) {
      activeBadge.textContent = `${running.length} đang chạy`;
      activeBadge.className = `badge ${running.length > 0 ? "badge-java" : "badge-ghost"}`;
    }
    if (countBadge) {
      countBadge.textContent = `${vidJobsQueue.length} clip`;
    }
    if (clearBtn) {
      clearBtn.classList.toggle("hidden", finishedCount === 0);
    }
    if (activePill) {
      if (running.length > 0) {
        activePill.textContent = `⏳ ${running.length} clip đang render`;
        activePill.classList.remove("hidden");
      } else {
        activePill.classList.add("hidden");
      }
    }
    updateVideoComposerSummary();

    if (!vidJobsQueue.length) {
      listEl.innerHTML = `<div class="empty-state" style="padding:18px;">Chưa có video nào trong hàng đợi. Bạn có thể gửi liên tiếp nhiều prompt để chạy song song.</div>`;
      return;
    }

    listEl.innerHTML = vidJobsQueue.map((job) => {
      const isRun = job.status === "queued" || job.status === "running";
      const isDone = job.status === "completed";
      const isFail = job.status === "failed";
      const isPlaying = isDone && job.videoUrl && job.videoUrl === vidLastVideoUrl;
      const provLabel = job.provider === "google_flow" ? "🌐 Flow" : (job.provider === "google_veo" ? "⚡ Veo" : "🎬 Muse");
      const statusBadge = isRun
        ? `<span class="badge badge-java"><span class="vid-pulse-dot"></span>${escapeHtml(job.stage || "Đang render")} (${job.progress || 10}%)</span>`
        : (isDone
            ? `<span class="badge badge-ok">✓ Hoàn tất</span>`
            : `<span class="badge badge-err">✕ Thất bại</span>`);
      const elapsedStr = formatVidElapsed(job.startedAt, job.finishedAt);
      const shieldPill = job.shieldSummary
        ? `<span class="ps-pill ps-pill-pass" title="Bảo vệ 6 lớp Cookie Video">🛡️ ${escapeHtml(job.shieldSummary.slice(0, 34))}</span>`
        : (job.provider === "google_flow" ? `<span class="ps-pill">Direct · No Proxy</span>` : "");
      const chatPill = job.chatDeleted === true
        ? `<span class="ps-pill ps-pill-pass">🧹 Đã xóa chat</span>`
        : (job.chatDeleted === false ? `<span class="ps-pill ps-pill-warn">⚠ Chưa xóa chat</span>` : "");
      const accPill = job.accountLabel ? `<span class="ps-pill">${escapeHtml(job.accountLabel)}</span>` : "";
      const refPill = (job.hasStartFrame || job.refCount > 0)
        ? `<span class="ps-pill">🖼️ ${job.hasStartFrame ? "Start" : ""}${job.hasStartFrame && job.refCount ? "+" : ""}${job.refCount ? `${job.refCount} ảnh` : ""}</span>`
        : "";

      return `
        <div class="vid-q-card ${isPlaying ? "is-playing" : ""} ${isFail ? "is-failed" : ""}" data-vid-job="${escapeHtml(job.id)}">
          <div class="vid-q-top">
            <div class="vid-q-prompt" title="${escapeHtml(job.prompt)}">${escapeHtml(job.prompt)}</div>
            ${statusBadge}
          </div>
          <div class="vid-q-meta">
            <span class="ps-pill">${provLabel} · ${job.duration}s · ${escapeHtml(job.aspect)}</span>
            <span class="ps-pill mono" data-vid-elapsed="${escapeHtml(job.id)}">⏱ ${elapsedStr}</span>
            ${accPill}
            ${shieldPill}
            ${refPill}
            ${chatPill}
          </div>
          ${isRun ? `<div class="vid-q-bar"><div class="vid-q-bar-fill" style="width:${Math.max(8, job.progress || 10)}%"></div></div>` : ""}
          ${isFail && job.error ? `<div class="vid-q-err">${escapeHtml(job.error)}</div>` : ""}
          <div class="vid-q-actions">
            <span class="muted mono" style="font-size:10.5px;">${escapeHtml(job.taskId || job.id)}</span>
            <div class="btn-group">
              ${isDone && job.videoUrl ? `<button type="button" class="btn btn-secondary btn-sm" onclick="window.__vidJobAction('play','${escapeHtml(job.id)}')">▶ Phát</button>` : ""}
              ${isDone && job.videoUrl ? `<button type="button" class="btn btn-primary btn-sm" onclick="window.__vidJobAction('chain','${escapeHtml(job.id)}')" title="Trích Frame cuối tạo tiếp cảnh sau">📸 Nối cảnh</button>` : ""}
              ${isDone && job.videoUrl ? `<a class="btn btn-ghost btn-sm" href="${escAccHtml(job.videoUrl)}" download="video-${escapeHtml(job.id)}.mp4">⬇️</a>` : ""}
              ${!isRun ? `<button type="button" class="btn btn-ghost btn-sm" onclick="window.__vidJobAction('retry','${escapeHtml(job.id)}')" title="Gửi tạo lại">↻</button>` : ""}
              <button type="button" class="btn btn-ghost btn-sm" onclick="window.__vidJobAction('remove','${escapeHtml(job.id)}')" title="Xóa khỏi danh sách">✕</button>
            </div>
          </div>
        </div>`;
    }).join("");
  }

  // Tick live elapsed timers once per second without re-rendering full DOM
  setInterval(() => {
    const running = vidJobsQueue.filter((j) => j.status === "queued" || j.status === "running");
    if (!running.length) return;
    running.forEach((job) => {
      const el = document.querySelector(`[data-vid-elapsed="${job.id}"]`);
      if (el) el.textContent = `⏱ ${formatVidElapsed(job.startedAt, 0)}`;
    });
  }, 1000);

  if ($("btnVidClearFinished")) {
    $("btnVidClearFinished").addEventListener("click", () => {
      vidJobsQueue = vidJobsQueue.filter((j) => j.status === "queued" || j.status === "running");
      saveVidQueue();
      renderVidQueueList();
    });
  }

  window.__vidJobAction = async (action, jobId) => {
    const idx = vidJobsQueue.findIndex((j) => j.id === jobId);
    if (idx < 0) return;
    const job = vidJobsQueue[idx];
    if (action === "remove") {
      vidJobsQueue.splice(idx, 1);
      saveVidQueue();
      renderVidQueueList();
      return;
    }
    if (action === "play" && job.videoUrl) {
      if (job.sessionId) {
        lastVideoSessionUrl = `https://muse.ai/c/${job.sessionId}`;
        lastVideoAccountId = job.accountId || "";
        $("vidSessionMeta").textContent = `Session: ${job.sessionId}${job.accountLabel ? ` · ${job.accountLabel}` : ""}`;
        $("vidSessionMeta").classList.remove("hidden");
        $("vidSessionActions")?.classList.remove("hidden");
      } else if (job.accountLabel) {
        $("vidSessionMeta").textContent = `Nguồn: ${job.accountLabel}`;
        $("vidSessionMeta").classList.remove("hidden");
      }
      renderVideoChatCleanupBadge({ chat_deleted: job.chatDeleted, chat_delete_note: job.chatDeleteNote });
      setStageVideo(job.videoUrl, true, { shieldSummary: job.shieldSummary });
      return;
    }
    if (action === "chain" && job.videoUrl) {
      try {
        toast("⏳ Đang trích Frame cuối clip...", "info");
        const ex = await apiJson("/api/video-studio/extract-last-frame", {
          method: "POST",
          body: JSON.stringify({ videoUrl: job.videoUrl })
        });
        if (!ex.imageDataUrl) throw new Error("Không trích được frame cuối.");
        const existingIdx = vidChainClips.findIndex((c) => c.clipUrl === job.videoUrl);
        if (existingIdx >= 0) {
          vidChainClips[existingIdx].lastFrame = ex.imageDataUrl;
        } else {
          vidChainClips.push({
            clipUrl: job.videoUrl,
            startFrame: "",
            lastFrame: ex.imageDataUrl,
            prompt: job.prompt || "Clip"
          });
        }
        renderVidChainReel();
        setChainStartFrame(ex.imageDataUrl);
        setStageVideo(job.videoUrl, false, { shieldSummary: job.shieldSummary });
        $("vidPrompt")?.focus();
        toast("📸 Đã khóa Frame cuối làm Start Frame cho cảnh sau!", "ok");
      } catch (err) {
        toast("Lỗi trích frame cuối: " + err.message, "err");
      }
      return;
    }
    if (action === "retry") {
      if ($("vidPrompt")) $("vidPrompt").value = job.prompt || "";
      if ($("vidDuration") && job.duration) $("vidDuration").value = String(job.duration);
      if ($("vidAspect") && job.aspect) $("vidAspect").value = job.aspect;
      if ($("vidProviderSelect") && job.provider) {
        $("vidProviderSelect").value = job.provider;
        $("vidProviderSelect").dispatchEvent(new Event("change"));
      }
      syncVideoPillsFromSelects();
      updateVideoPromptMeta();
      $("videoForm")?.requestSubmit();
    }
  };

  function syncTopProgressFromQueue() {
    const box = $("vidProgressBox");
    if (!box) return;
    const latestRun = vidJobsQueue.find((j) => j.status === "queued" || j.status === "running");
    if (!latestRun) {
      box.classList.add("hidden");
      return;
    }
    box.classList.remove("hidden");
    const pct = latestRun.progress ?? 15;
    $("vidProgressPct").textContent = `${pct}%`;
    $("vidProgressFill").style.width = `${Math.max(8, pct)}%`;
    $("vidProgressText").textContent = `${latestRun.stage || "Đang render"} · ⏱ ${formatVidElapsed(latestRun.startedAt, 0)}`;
  }

  async function pollVideoJob(job) {
    if (!job || !job.taskId || vidActivePollIds.has(job.taskId)) return;
    vidActivePollIds.add(job.taskId);
    const poll = async () => {
      try {
        const status = await apiJson(`/api/videos/${job.taskId}`);
        job.progress = status.progress ?? job.progress ?? 20;
        job.stage = status.stage || (status.status === "queued" ? "Đang xếp hàng" : "Đang render MP4");
        if (status.account_label) job.accountLabel = status.account_label;
        if (status.account_id) job.accountId = status.account_id;
        if (status.session_id) job.sessionId = status.session_id;
        if (status.chat_deleted !== undefined) job.chatDeleted = status.chat_deleted;
        if (status.chat_delete_note) job.chatDeleteNote = status.chat_delete_note;

        if (status.session_id) {
          lastVideoSessionUrl = `https://muse.ai/c/${status.session_id}`;
          lastVideoAccountId = status.account_id || job.accountId || "";
          $("vidSessionMeta").textContent = `Session: ${status.session_id}` +
            (status.account_label ? ` · ${status.account_label}` : "");
          $("vidSessionMeta").classList.remove("hidden");
          $("vidSessionActions")?.classList.remove("hidden");
        } else if (status.account_label) {
          $("vidSessionMeta").textContent = `Nguồn: ${status.account_label}`
            + (status.model ? ` · ${status.model}` : "")
            + (status.mode ? ` · ${status.mode}` : "");
          $("vidSessionMeta").classList.remove("hidden");
        }

        if (status.status === "completed" || status.status === "succeeded") {
          job.status = "completed";
          job.progress = 100;
          job.stage = "Hoàn tất";
          job.finishedAt = Date.now();
          const videoUrl = status.url || status?.data?.[0]?.url || "";
          job.videoUrl = videoUrl;
          vidActivePollIds.delete(job.taskId);
          saveVidQueue();
          renderVidQueueList();
          syncTopProgressFromQueue();
          renderVideoChatCleanupBadge(status);

          if (videoUrl) {
            setStageVideo(videoUrl, true, { shieldSummary: job.shieldSummary });
            recordPortalTask("Tạo Video AI", "video", job.prompt, videoUrl);
            if (job.hasStartFrame || vidChainClips.length > 0) {
              const clipEntry = {
                clipUrl: videoUrl,
                startFrame: job.startFrameSnapshot || "",
                lastFrame: "",
                prompt: job.prompt
              };
              vidChainClips.push(clipEntry);
              renderVidChainReel();
              apiJson("/api/video-studio/extract-last-frame", {
                method: "POST",
                body: JSON.stringify({ videoUrl })
              }).then((ex) => {
                if (ex.imageDataUrl) {
                  clipEntry.lastFrame = ex.imageDataUrl;
                  renderVidChainReel();
                  setChainStartFrame(ex.imageDataUrl);
                }
              }).catch(() => {});
            }
          }
          persistVideoWorkspace({
            prompt: $("vidPrompt")?.value || job.prompt,
            lastTaskId: "",
            lastVideoUrl: videoUrl,
            lastSessionUrl: lastVideoSessionUrl,
            lastAccountId: lastVideoAccountId
          });
          toast(
            status.chat_deleted === true
              ? `Video hoàn tất (${formatVidElapsed(job.startedAt, job.finishedAt)}) · 🧹 Đã xóa chat!`
              : `Video hoàn tất (${formatVidElapsed(job.startedAt, job.finishedAt)})!`,
            status.chat_deleted === false ? "warn" : "ok"
          );
          return;
        }

        if (status.status === "failed" || status.status === "error") {
          const errDetail = typeof status.error === "string"
            ? status.error
            : (status.error?.message || status.error_message || "Tạo video thất bại");
          job.status = "failed";
          job.progress = 0;
          job.error = errDetail;
          job.finishedAt = Date.now();
          vidActivePollIds.delete(job.taskId);
          saveVidQueue();
          renderVidQueueList();
          syncTopProgressFromQueue();
          renderVideoChatCleanupBadge(status);
          $("vidSessionActions")?.classList.remove("hidden");
          toast("Video lỗi: " + errDetail, "err");
          return;
        }

        job.status = "running";
        saveVidQueue();
        renderVidQueueList();
        syncTopProgressFromQueue();
        setTimeout(poll, 3000);
      } catch (err) {
        job.status = "failed";
        job.error = err.message || "Mất kết nối khi theo dõi tiến độ";
        job.finishedAt = Date.now();
        vidActivePollIds.delete(job.taskId);
        saveVidQueue();
        renderVidQueueList();
        syncTopProgressFromQueue();
        toast("Lỗi theo dõi video: " + job.error, "err");
      }
    };
    await poll();
  }

  async function pollVideoTaskById(taskId, promptVal, accountId) {
    if (!taskId) return;
    let job = vidJobsQueue.find((j) => j.taskId === taskId);
    if (!job) {
      job = {
        id: "vj_" + Date.now() + "_" + Math.random().toString(36).slice(2, 6),
        taskId,
        prompt: promptVal || "Video đang render",
        duration: parseInt($("vidDuration")?.value || "5", 10) || 5,
        aspect: $("vidAspect")?.value || "16:9",
        provider: $("vidProviderSelect")?.value || "muse",
        status: "running",
        progress: 20,
        stage: "Đang khôi phục tiến độ",
        startedAt: Date.now(),
        finishedAt: 0,
        accountId: accountId || "",
        accountLabel: "",
        sessionId: "",
        shieldSummary: "",
        autoProxy: "",
        chatDeleted: null,
        chatDeleteNote: "",
        videoUrl: "",
        error: "",
        refCount: 0,
        hasStartFrame: false
      };
      vidJobsQueue.unshift(job);
      saveVidQueue();
      renderVidQueueList();
    }
    await pollVideoJob(job);
  }

  function restoreVideoQueue() {
    try {
      const raw = localStorage.getItem(VID_QUEUE_STORAGE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) {
          vidJobsQueue = parsed.slice(0, 30);
        }
      }
    } catch {}
    renderVidQueueList();
    const now = Date.now();
    vidJobsQueue.forEach((job) => {
      if ((job.status === "queued" || job.status === "running") && job.taskId) {
        if ((now - (job.startedAt || 0)) < 15 * 60 * 1000) {
          pollVideoJob(job).catch(() => {});
        } else {
          job.status = "failed";
          job.error = "Hết thời gian chờ (phiên trước đã đóng).";
          job.finishedAt = now;
        }
      }
    });
    saveVidQueue();
    renderVidQueueList();
    syncTopProgressFromQueue();
  }

  $("videoForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const promptVal = $("vidPrompt").value.trim();
    if (!promptVal) {
      toast("Vui lòng nhập mô tả cảnh quay / ý tưởng video.", "warn");
      $("vidPrompt")?.focus();
      return;
    }

    const btn = $("vidSubmitBtn");
    btn.dataset.dispatching = "1";
    btn.disabled = true;
    btn.textContent = "⏳ Đang gửi lệnh tạo...";

    const accountId = $("vidAccountSelect").value;
    const proxyId = $("vidProxySelect").value;
    const durVal = parseInt($("vidDuration").value, 10) || 5;
    const aspectVal = $("vidAspect").value || "16:9";
    const vidProvider = $("vidProviderSelect")?.value || "muse";

    try {
      const isFlow = vidProvider === "google_flow";
      const isGoogle = isFlow || vidProvider === "google_veo";
      const flowPortVal = parseInt($("vidGoogleFlowPort")?.value || "0", 10) || 0;
      if (isFlow && flowPortVal >= 9222 && flowPortVal <= 9299) {
        throw new Error(`Port ${flowPortVal} là cổng của Muse (9222–9299). Vui lòng chọn cổng riêng từ 9322 trở lên cho Google Flow.`);
      }
      const vidPayload = {
        model: "muse-video",
        prompt: promptVal,
        duration: durVal,
        aspect_ratio: aspectVal,
        account_id: isGoogle ? undefined : (accountId || undefined),
        proxy_id: isGoogle ? undefined : (proxyId || undefined),
        video_provider: vidProvider,
        google_model: $("vidGoogleModelSelect")?.value || undefined,
        google_mode: $("vidGoogleModeSelect")?.value || undefined,
        google_account_id: $("vidGoogleAccountSelect")?.value || undefined,
        google_cdp_port: isFlow && flowPortVal > 0 ? flowPortVal : undefined,
        fallback_to_muse: $("vidFallbackMuse") ? !!$("vidFallbackMuse").checked : true,
        auto_delete_chat: $("vidAutoDeleteChat") ? !!$("vidAutoDeleteChat").checked : true
      };
      const hasStart = !!vidChainStartFrame;
      if (vidChainStartFrame) vidPayload.startFrame = vidChainStartFrame;
      if (vidRefImages.length > 0) {
        vidPayload.images = vidRefImages.slice(0, 4);
      }

      const vidResp = await fetch("/api/videos/generations", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(vidPayload)
      });
      const autoProxy = vidResp.headers.get("X-Auto-Proxy") || "";
      const proxyShieldHdr = vidResp.headers.get("X-Proxy-Shield") || "";
      const vidText = await vidResp.text();
      const task = vidText ? JSON.parse(vidText) : {};
      if (!vidResp.ok) {
        throw new Error(task?.detail?.error?.message || task?.error?.message || task?.error || task?.detail || `Lỗi HTTP ${vidResp.status}`);
      }
      if (proxyShieldHdr) {
        toast(`🛡️ Bảo vệ Cookie Video ${proxyShieldHdr}${autoProxy ? ` · ${autoProxy}` : ""}`, "ok");
      } else if (autoProxy) {
        toast(`Đang dùng: ${autoProxy}`, "info");
      }

      const taskId = task.id || task.task_id;
      if (!taskId) {
        throw new Error("Không nhận được mã tác vụ video.");
      }

      const newJob = {
        id: "vj_" + Date.now() + "_" + Math.random().toString(36).slice(2, 6),
        taskId,
        prompt: promptVal,
        duration: durVal,
        aspect: aspectVal,
        provider: vidProvider,
        status: "queued",
        progress: 12,
        stage: isGoogle ? "Đang gửi Google Flow/Veo" : "Đã qua Shield 6/6 · Đang render",
        startedAt: Date.now(),
        finishedAt: 0,
        accountId: accountId || "",
        accountLabel: autoProxy ? autoProxy.split("·").pop().trim() : "",
        sessionId: "",
        shieldSummary: proxyShieldHdr,
        autoProxy,
        chatDeleted: null,
        chatDeleteNote: "",
        videoUrl: "",
        error: "",
        refCount: vidRefImages.length,
        hasStartFrame: hasStart,
        startFrameSnapshot: vidChainStartFrame || ""
      };
      vidJobsQueue.unshift(newJob);
      if (vidJobsQueue.length > 30) vidJobsQueue.length = 30;
      saveVidQueue();
      renderVidQueueList();
      syncTopProgressFromQueue();

      persistVideoWorkspace({
        prompt: promptVal,
        lastTaskId: taskId
      });

      setTimeout(() => pollVideoJob(newJob), 2200);
    } catch (err) {
      toast("Lỗi tạo video: " + err.message, "err");
      $("vidSessionActions")?.classList.remove("hidden");
    } finally {
      delete btn.dataset.dispatching;
      btn.disabled = false;
      updateVideoComposerSummary();
    }
  });

  syncVideoPillsFromSelects();
  updateVideoPromptMeta();
  restoreVideoQueue();

  window.__openCharDetail = (name, tag, meta, desc, imgUrl) => {
    $("cdModalTitle").textContent = name || "Chi tiết nhân vật";
    $("cdModalTag").textContent = tag || "";
    $("cdModalMeta").textContent = meta || "";
    $("cdModalDesc").textContent = desc || "(Chưa có giới thiệu chi tiết)";
    if (imgUrl) {
      $("cdModalImg").src = imgUrl;
      $("cdModalImgWrap").classList.remove("hidden");
    } else {
      $("cdModalImgWrap").classList.add("hidden");
    }
    $("charDetailModal").classList.remove("hidden");
  };
  $("closeCharDetailModal").addEventListener("click", () => $("charDetailModal").classList.add("hidden"));
  $("charDetailModal").addEventListener("click", (e) => {
    if (e.target === $("charDetailModal")) $("charDetailModal").classList.add("hidden");
  });

  // --- 4b. Kho Nhân Vật ---
  let vaultCharacters = [];
  let pendingCharImageData = "";

  $("chrName").addEventListener("input", () => {
    if (!$("chrId").value && !$("chrTag").dataset.touched) {
      const slug = $("chrName").value.trim().toLowerCase()
        .normalize("NFD").replace(/[\u0300-\u036f]/g, "").replace(/đ/g, "d").replace(/[^a-z0-9_]/g, "");
      $("chrTag").value = slug ? "@" + slug : "";
    }
  });
  $("chrTag").addEventListener("input", () => { $("chrTag").dataset.touched = "1"; });

  $("chrImageFile").addEventListener("change", (e) => {
    const file = e.target.files?.[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      pendingCharImageData = String(reader.result || "");
      $("chrImagePreview").src = pendingCharImageData;
      $("chrImagePreview").classList.remove("hidden");
    };
    reader.readAsDataURL(file);
  });

  function resetCharacterForm() {
    $("characterForm").reset();
    $("chrId").value = "";
    $("chrCategory").value = "Nhân vật";
    $("chrGroup").value = "Phim ngắn";
    delete $("chrTag").dataset.touched;
    pendingCharImageData = "";
    $("chrImagePreview").classList.add("hidden");
    $("chrFormTitle").textContent = "Thêm Nhân Vật / Tài Nguyên";
  }
  $("btnChrResetForm").addEventListener("click", resetCharacterForm);

  async function loadCharacters() {
    try {
      const qs = new URLSearchParams();
      const g = $("chrFilterGroup").value;
      const c = $("chrFilterCategory").value;
      const q = $("chrSearch").value.trim();
      if (g) qs.set("group", g);
      if (c) qs.set("category", c);
      if (q) qs.set("q", q);
      const data = await apiJson(`/api/characters?${qs.toString()}`);
      vaultCharacters = data.characters || [];
      $("chrTotalCount").textContent = data.total ?? vaultCharacters.length;

      if (Array.isArray(data.groups)) {
        const curG = $("chrFilterGroup").value;
        $("chrFilterGroup").innerHTML = `<option value="">Tất cả nhóm kịch bản</option>` +
          data.groups.map((x) => `<option value="${x}">${x}</option>`).join("");
        $("chrFilterGroup").value = curG;
        $("chrGroupList").innerHTML = data.groups.map((x) => `<option value="${x}"></option>`).join("");
      }
      if (Array.isArray(data.categories)) {
        const curC = $("chrFilterCategory").value;
        $("chrFilterCategory").innerHTML = `<option value="">Tất cả phân loại</option>` +
          data.categories.map((x) => `<option value="${x}">${x}</option>`).join("");
        $("chrFilterCategory").value = curC;
      }

      if (!vaultCharacters.length) {
        $("chrGrid").innerHTML = `<div class="empty-state">Chưa có nhân vật nào phù hợp.</div>`;
      } else {
        $("chrGrid").innerHTML = vaultCharacters.map((ch, idx) => `
          <div class="char-card">
            ${ch.imageUrl
              ? `<img src="${ch.imageUrl}" alt="${ch.name}" style="cursor:pointer;" onclick="window.__openVaultCharDetail(${idx})" title="Bấm để xem ảnh &amp; giới thiệu chi tiết" />`
              : `<div class="empty-state" style="cursor:pointer;padding:42px 8px;" onclick="window.__openVaultCharDetail(${idx})">Chưa có ảnh (bấm xem chi tiết)</div>`}
            <div style="display:flex;flex-direction:column;align-items:flex-start;gap:6px;min-width:0;">
              <strong style="word-break:break-word;">${ch.name}</strong>
              <span class="badge badge-java" title="${ch.tag}">${ch.tag}</span>
            </div>
            <div class="btn-group">
              <button class="btn btn-ghost btn-sm" onclick="window.__editCharacter('${ch.id}')">Sửa</button>
              <button class="btn btn-danger btn-sm" onclick="window.__deleteCharacter('${ch.id}')">Xóa</button>
            </div>
          </div>`).join("");
      }
      renderScriptTagPicker();
      if (typeof renderImgVaultTagPicker === "function") renderImgVaultTagPicker();
    } catch {
      // ignore
    }
  }

  window.__openVaultCharDetail = (idx) => {
    const ch = vaultCharacters[idx];
    if (!ch) return;
    window.__openCharDetail(ch.name, ch.tag, `${ch.category || "Nhân vật"} · ${ch.group || "Phim ngắn"}`, ch.description, ch.imageUrl);
  };

  window.__openPlanCharDetail = (idx) => {
    const ch = currentScriptPlan?.characters?.[idx];
    if (!ch) return;
    window.__openCharDetail(ch.name, ch.tag, ch.category || "Nhân vật", ch.description, ch.imageUrl);
  };

  window.__editCharacter = (id) => {
    const ch = vaultCharacters.find((x) => x.id === id);
    if (!ch) return;
    $("chrId").value = ch.id;
    $("chrName").value = ch.name || "";
    $("chrTag").value = ch.tag || "";
    $("chrTag").dataset.touched = "1";
    $("chrCategory").value = ch.category || "Nhân vật";
    $("chrGroup").value = ch.group || "Phim ngắn";
    $("chrDescription").value = ch.description || "";
    pendingCharImageData = "";
    if (ch.imageUrl) {
      $("chrImagePreview").src = ch.imageUrl;
      $("chrImagePreview").classList.remove("hidden");
    } else {
      $("chrImagePreview").classList.add("hidden");
    }
    $("chrFormTitle").textContent = "Chỉnh sửa: " + ch.name;
  };

  window.__deleteCharacter = async (id) => {
    try {
      await apiJson(`/api/characters/${id}`, { method: "DELETE" });
      toast("Đã xóa khỏi Kho Nhân Vật.", "ok");
      loadCharacters();
    } catch (err) { toast(err.message, "err"); }
  };

  $("btnChrGenImage").addEventListener("click", async () => {
    const name = $("chrName").value.trim();
    const desc = $("chrDescription").value.trim();
    if (!name && !desc) {
      toast("Vui lòng nhập Tên gợi nhớ và Giới thiệu trước khi tạo ảnh.", "err");
      return;
    }
    const btn = $("btnChrGenImage");
    btn.disabled = true;
    btn.textContent = "⏳ Đang tạo...";
    try {
      const res = await apiJson("/api/characters/generate-image", {
        method: "POST",
        body: JSON.stringify({
          name,
          category: $("chrCategory").value,
          description: desc
        })
      });
      if (res.imageData) {
        pendingCharImageData = res.imageData;
        $("chrImagePreview").src = pendingCharImageData;
        $("chrImagePreview").classList.remove("hidden");
        toast("Đã tạo ảnh bằng Muse AI! Bấm Lưu để lưu vào kho.", "ok");
      }
    } catch (err) {
      toast("Lỗi tạo ảnh Muse: " + err.message, "err");
    } finally {
      btn.disabled = false;
      btn.textContent = "🎨 Tạo ảnh Muse";
    }
  });

  $("characterForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const saveBtn = $("btnChrSave");
    const existing = vaultCharacters.find((x) => x.id === $("chrId").value);
    const hasImg = !!(pendingCharImageData || existing?.imageUrl);
    saveBtn.disabled = true;
    saveBtn.textContent = hasImg ? "⏳ Đang lưu..." : "⏳ Đang tạo ảnh Muse & lưu...";
    startProgress("char", hasImg ? "Đang lưu nhân vật..." : "Đang tạo ảnh nhân vật bằng Muse AI...", 15);
    try {
      await apiJson("/api/characters", {
        method: "POST",
        body: JSON.stringify({
          id: $("chrId").value,
          name: $("chrName").value.trim(),
          tag: $("chrTag").value.trim(),
          category: $("chrCategory").value,
          group: $("chrGroup").value.trim(),
          description: $("chrDescription").value.trim(),
          imageData: pendingCharImageData || undefined,
          imageUrl: existing?.imageUrl || "",
          autoGenerateImage: !hasImg
        })
      });
      toast("Đã lưu vào Kho Nhân Vật!", "ok");
      finishProgress("char", true, "Đã lưu nhân vật!");
      resetCharacterForm();
      loadCharacters();
    } catch (err) {
      finishProgress("char", false, "Lỗi: " + err.message);
      toast("Lỗi lưu nhân vật: " + err.message, "err");
    } finally {
      saveBtn.disabled = false;
      saveBtn.textContent = "💾 Lưu vào Kho Nhân Vật";
    }
  });

  $("btnReloadChars").addEventListener("click", loadCharacters);
  $("chrSearch").addEventListener("input", loadCharacters);
  $("chrFilterGroup").addEventListener("change", loadCharacters);
  $("chrFilterCategory").addEventListener("change", loadCharacters);

  // --- 4c. Video Kịch Bản (Studio 3 bước + Liền mạch thông minh + Đa nguồn + Tự lưu) ---
  const selectedSvTags = new Set();
  let currentScriptPlan = null;
  let savedScriptsCache = [];
  let svCurrentStep = 1;
  let svActiveFilter = "all";
  let svRenderMode = "smart_chain"; // smart_chain | parallel
  let svAutoSaveTimer = null;

  function formatSvMmSs(sec) {
    const s = Math.max(0, Math.floor(sec || 0));
    return `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
  }

  function recalcSvPlanTimings(plan) {
    if (!plan || !Array.isArray(plan.episodes)) return;
    plan.episodes.forEach((ep) => {
      const scenes = ep.scenes || [];
      let cursor = 0;
      scenes.forEach((sc, idx) => {
        const d = [5, 8, 10].includes(Number(sc.durationSec)) ? Number(sc.durationSec) : (Number(plan.sceneDurationSec) || 8);
        sc.sceneNumber = idx + 1;
        sc.durationSec = d;
        sc.timeRange = `${formatSvMmSs(cursor)}-${formatSvMmSs(cursor + d)}`;
        cursor += d;
        if (idx === 0) sc.chainFromPrev = false;
        if (!sc.transition) sc.transition = sc.chainFromPrev ? "Match Cut" : "Hard Cut";
      });
    });
  }

  function updateSvStepBadges() {
    let total = 0;
    let done = 0;
    let pending = 0;
    let running = 0;
    let errCnt = 0;
    (currentScriptPlan?.episodes || []).forEach((ep) => {
      (ep.scenes || []).forEach((sc) => {
        total++;
        const st = sc.renderStatus || (sc.videoUrl ? "done" : "pending");
        if (st === "done" || sc.videoUrl) done++;
        else if (st === "running") running++;
        else if (st === "error") errCnt++;
        else pending++;
      });
    });
    if ($("svStep2Badge")) $("svStep2Badge").textContent = `${total} cảnh`;
    if ($("svStep3Badge")) $("svStep3Badge").textContent = `${done}/${total} xong`;
    if ($("svCntAll")) $("svCntAll").textContent = String(total);
    if ($("svCntPending")) $("svCntPending").textContent = String(pending);
    if ($("svCntRunning")) $("svCntRunning").textContent = String(running);
    if ($("svCntDone")) $("svCntDone").textContent = String(done);
    if ($("svCntError")) $("svCntError").textContent = String(errCnt);
  }

  window.__svGoStep = (stepNum) => {
    const s = [1, 2, 3].includes(Number(stepNum)) ? Number(stepNum) : 1;
    svCurrentStep = s;
    [1, 2, 3].forEach((n) => {
      const panel = $(`svStepPanel${n}`);
      if (panel) panel.classList.toggle("hidden", n !== s);
    });
    document.querySelectorAll("#svStepper [data-sv-step]").forEach((btn) => {
      btn.classList.toggle("active", Number(btn.dataset.svStep) === s);
    });
    if (s === 2 && currentScriptPlan) renderScriptReview(currentScriptPlan);
    if (s === 3) renderScriptExport();
    updateSvStepBadges();
  };

  document.querySelectorAll("#svStepper [data-sv-step]").forEach((btn) => {
    btn.addEventListener("click", () => window.__svGoStep(Number(btn.dataset.svStep)));
  });

  function updateSvEstimateHint() {
    const eps = parseInt($("svEpisodeCount")?.value || "1", 10) || 1;
    const scs = parseInt($("svScenesPerEp")?.value || "6", 10) || 6;
    const dur = parseInt($("svSceneDur")?.value || "8", 10) || 8;
    const tot = scs * dur;
    if ($("svEpDuration")) {
      $("svEpDuration").value = tot <= 25 ? "20s" : (tot <= 40 ? "30s" : (tot >= 90 ? "2p" : "1p"));
    }
    if ($("svTotalEstHint")) {
      const noTxt = $("svCleanNoText")?.checked !== false ? "Video sạch 100% không chữ rác + .srt chuẩn dấu." : "Có cho phép text trên hình + .srt.";
      $("svTotalEstHint").textContent = `Dự kiến: ${eps} tập × ${scs} cảnh × ${dur}s ≈ ${tot} giây/tập · ${noTxt}`;
    }
  }

  function updateSvEngineSummary() {
    const prov = $("svProviderSelect")?.value || "muse";
    const isFlow = prov === "google_flow";
    const isGoogle = isFlow || prov === "google_veo";
    const autoDel = $("svAutoDeleteChat") ? !!$("svAutoDeleteChat").checked : true;
    if ($("svMuseRuntimeRow")) $("svMuseRuntimeRow").classList.toggle("hidden", isGoogle);
    if ($("svGoogleRuntimeRow")) $("svGoogleRuntimeRow").classList.toggle("hidden", !isGoogle);
    if ($("svFlowPortRow")) $("svFlowPortRow").classList.toggle("hidden", !isFlow);
    if ($("svFallbackMuseWrap")) $("svFallbackMuseWrap").classList.toggle("hidden", !isGoogle);

    const gAccSel = $("svGoogleAccountSelect");
    if (gAccSel && isGoogle) {
      const cur = gAccSel.value;
      const list = isFlow
        ? (googleAccountsCache.flow_profiles || []).filter((x) => x.enabled !== false)
        : (googleAccountsCache.gemini_keys || []).filter((x) => x.enabled !== false);
      gAccSel.innerHTML = `<option value="">Tự động (${list.length} ${isFlow ? "Flow Profile" : "Gemini Key"})</option>` +
        list.map((it) => `<option value="${escapeHtml(it.id)}">${escapeHtml(it.label || it.id)}${isFlow ? ` · Port ${it.cdp_port || 9322}` : ""}</option>`).join("");
      if (cur && list.some((it) => it.id === cur)) gAccSel.value = cur;
      if (isFlow && $("svGoogleFlowPort") && !$("svGoogleFlowPort").value) {
        $("svGoogleFlowPort").value = String(list[0]?.cdp_port || googleAccountsCache.next_cdp_port || 9322);
      }
    }

    const badge = $("svShieldTopBadge");
    const sum = $("svEngineSummary");
    if (isFlow) {
      const pt = $("svGoogleFlowPort")?.value || "9322";
      if (badge) { badge.textContent = "🌐 Flow Direct"; badge.className = "badge badge-java"; }
      if (sum) sum.textContent = `Google Flow Direct · Port ${pt} · ${autoDel ? "🧹 Tự xóa" : "Giữ chat"}`;
      return;
    }
    if (prov === "google_veo") {
      if (badge) { badge.textContent = "⚡ Veo API"; badge.className = "badge badge-java"; }
      if (sum) sum.textContent = `Google Veo API · ${autoDel ? "🧹 Tự xóa" : "Giữ chat"}`;
      return;
    }
    const cv = lastCookieVideoShield;
    let sTxt = "🛡️ Shield 6/6";
    if (cv) {
      if (!cv.readyForVideo) {
        sTxt = "⛔ Kill-Switch chặn";
        if (badge) { badge.textContent = "⛔ Kill-Switch chặn"; badge.className = "badge badge-err"; }
      } else {
        sTxt = `🛡️ 6/6 (${cv.cleanAliveProxies || 0} proxy)`;
        if (badge) { badge.textContent = sTxt; badge.className = "badge badge-ok"; }
      }
    } else if (badge) {
      badge.textContent = "🛡️ 6/6 Shield";
      badge.className = "badge badge-ok";
    }
    if (sum) sum.textContent = `Muse AI · ${sTxt} · ${autoDel ? "🧹 Tự xóa" : "Giữ chat"}`;
  }

  function syncSvPillsFromSelects() {
    const ep = $("svEpisodeCount")?.value || "1";
    const sc = $("svScenesPerEp")?.value || "6";
    const dur = $("svSceneDur")?.value || "8";
    const ar = $("svAspectRatio")?.value || "9:16";
    const prov = $("svProviderSelect")?.value || "muse";
    document.querySelectorAll("#svEpisodeCountPills [data-sv-ep]").forEach((b) => b.classList.toggle("active", b.dataset.svEp === String(ep)));
    document.querySelectorAll("#svScenesPerEpPills [data-sv-sc]").forEach((b) => b.classList.toggle("active", b.dataset.svSc === String(sc)));
    document.querySelectorAll("#svSceneDurPills [data-sv-dur]").forEach((b) => b.classList.toggle("active", b.dataset.svDur === String(dur)));
    document.querySelectorAll("#svAspectPills [data-sv-ar]").forEach((b) => b.classList.toggle("active", b.dataset.svAr === ar));
    document.querySelectorAll("#svProviderPills [data-sv-prov]").forEach((b) => b.classList.toggle("active", b.dataset.svProv === prov));
    document.querySelectorAll("#svRenderModePills [data-sv-rmode]").forEach((b) => b.classList.toggle("active", b.dataset.svRmode === svRenderMode));
    updateSvEstimateHint();
    updateSvEngineSummary();
  }

  document.querySelectorAll("#svEpisodeCountPills [data-sv-ep]").forEach((b) => b.addEventListener("click", () => {
    if ($("svEpisodeCount")) $("svEpisodeCount").value = b.dataset.svEp;
    syncSvPillsFromSelects();
  }));
  document.querySelectorAll("#svScenesPerEpPills [data-sv-sc]").forEach((b) => b.addEventListener("click", () => {
    if ($("svScenesPerEp")) $("svScenesPerEp").value = b.dataset.svSc;
    syncSvPillsFromSelects();
  }));
  document.querySelectorAll("#svSceneDurPills [data-sv-dur]").forEach((b) => b.addEventListener("click", () => {
    if ($("svSceneDur")) $("svSceneDur").value = b.dataset.svDur;
    syncSvPillsFromSelects();
  }));
  document.querySelectorAll("#svAspectPills [data-sv-ar]").forEach((b) => b.addEventListener("click", () => {
    if ($("svAspectRatio")) $("svAspectRatio").value = b.dataset.svAr;
    syncSvPillsFromSelects();
  }));
  document.querySelectorAll("#svProviderPills [data-sv-prov]").forEach((b) => b.addEventListener("click", () => {
    if ($("svProviderSelect")) $("svProviderSelect").value = b.dataset.svProv;
    syncSvPillsFromSelects();
  }));
  document.querySelectorAll("#svRenderModePills [data-sv-rmode]").forEach((b) => b.addEventListener("click", () => {
    svRenderMode = b.dataset.svRmode || "smart_chain";
    syncSvPillsFromSelects();
    scheduleSvAutoSave();
  }));
  document.querySelectorAll("#svFilterBar [data-sv-filter]").forEach((b) => b.addEventListener("click", () => {
    svActiveFilter = b.dataset.svFilter || "all";
    document.querySelectorAll("#svFilterBar [data-sv-filter]").forEach((x) => x.classList.toggle("active", x === b));
    if (currentScriptPlan) renderScriptReview(currentScriptPlan);
  }));
  ["svAutoDeleteChat", "svCleanNoText", "svGoogleFlowPort", "svGoogleModelSelect", "svGoogleAccountSelect"].forEach((id) => {
    const el = $(id);
    if (el) el.addEventListener("change", () => { updateSvEstimateHint(); updateSvEngineSummary(); });
  });

  async function saveScriptProject(silent = false) {
    const movieTitle = ($("svMovieTitle")?.value || currentScriptPlan?.movieTitle || "").trim();
    if (!movieTitle) {
      if (!silent) toast("Vui lòng nhập TÊN PHIM trước khi lưu.", "err");
      return null;
    }
    try {
      const res = await apiJson("/api/script-video/saved", {
        method: "POST",
        body: JSON.stringify({
          id: $("svSavedId")?.value || "",
          movieTitle,
          genre: $("svGenre")?.value || "Chính kịch (Đời thường)",
          episodeCount: parseInt($("svEpisodeCount")?.value || "1", 10) || 1,
          scenesPerEpisode: parseInt($("svScenesPerEp")?.value || "6", 10) || 6,
          sceneDurationSec: parseInt($("svSceneDur")?.value || "8", 10) || 8,
          episodeDuration: $("svEpDuration")?.value || "1p",
          aspectRatio: $("svAspectRatio")?.value || "9:16",
          videoProvider: $("svProviderSelect")?.value || "muse",
          googleModel: $("svGoogleModelSelect")?.value || "omni-1.2-flash",
          googleAccountId: $("svGoogleAccountSelect")?.value || "",
          googleFlowPort: parseInt($("svGoogleFlowPort")?.value || "0", 10) || 0,
          fallbackMuse: $("svFallbackMuse") ? !!$("svFallbackMuse").checked : true,
          autoDeleteChat: $("svAutoDeleteChat") ? !!$("svAutoDeleteChat").checked : true,
          cleanNoText: $("svCleanNoText") ? !!$("svCleanNoText").checked : true,
          renderMode: svRenderMode,
          message: $("svMessage")?.value.trim() || "",
          selectedTags: Array.from(selectedSvTags),
          customCharacters: $("svCustomChars")?.value.trim() || "",
          consistencyGuide: $("svConsistencyGuide")?.value.trim() || "",
          plan: currentScriptPlan || undefined
        })
      });
      if (res.script?.id && $("svSavedId")) {
        $("svSavedId").value = res.script.id;
      }
      if ($("btnSvDeleteSaved")) $("btnSvDeleteSaved").classList.toggle("hidden", !($("svSavedId")?.value));
      if ($("svAutoSaveBadge")) {
        $("svAutoSaveBadge").textContent = silent ? "✓ Đã tự lưu" : "✓ Đã lưu dự án";
        $("svAutoSaveBadge").classList.remove("hidden");
      }
      if (!silent) toast(`Đã lưu dự án "${movieTitle}" (kèm toàn bộ kịch bản & clip)!`, "ok");
      await loadSavedScripts();
      return res.script;
    } catch (err) {
      if (!silent) toast("Lỗi lưu dự án: " + err.message, "err");
      return null;
    }
  }

  function scheduleSvAutoSave() {
    if (!($("svMovieTitle")?.value.trim() || currentScriptPlan?.movieTitle)) return;
    if (svAutoSaveTimer) clearTimeout(svAutoSaveTimer);
    svAutoSaveTimer = setTimeout(() => { saveScriptProject(true); }, 900);
  }

  async function loadSavedScripts() {
    try {
      const data = await apiJson("/api/script-video/saved");
      savedScriptsCache = data.scripts || [];
      const curId = $("svSavedId")?.value || "";
      const sel = $("svSavedSelect");
      if (sel) {
        sel.innerHTML = `<option value="">-- Chọn dự án kịch bản đã lưu (${savedScriptsCache.length}) --</option>` +
          savedScriptsCache.map((s) => {
            const epCnt = s.plan?.episodes?.length || s.episodeCount || 1;
            const scCnt = (s.plan?.episodes || []).reduce((acc, e) => acc + (e.scenes?.length || 0), 0);
            const doneCnt = (s.plan?.episodes || []).reduce((acc, e) => acc + (e.scenes || []).filter((c) => !!c.videoUrl).length, 0);
            const statTag = scCnt > 0 ? ` · ${doneCnt}/${scCnt} cảnh` : ` · ${epCnt} tập`;
            return `<option value="${escapeHtml(s.id)}">${escapeHtml(s.movieTitle || "Không tên")} (${escapeHtml(s.genre || "Kịch bản")}${statTag})</option>`;
          }).join("");
        if (curId && savedScriptsCache.some((x) => x.id === curId)) sel.value = curId;
      }
      if ($("btnSvDeleteSaved")) $("btnSvDeleteSaved").classList.toggle("hidden", !curId);
    } catch {
      // ignore
    }
  }

  function loadSavedScriptByIndex(idx) {
    const s = savedScriptsCache[idx];
    if (!s) return;
    $("svSavedId").value = s.id || "";
    $("svMovieTitle").value = s.movieTitle || "";
    if (s.genre && $("svGenre")) $("svGenre").value = s.genre;
    if (s.episodeCount && $("svEpisodeCount")) $("svEpisodeCount").value = String(s.episodeCount);
    if (s.scenesPerEpisode && $("svScenesPerEp")) $("svScenesPerEp").value = String(s.scenesPerEpisode);
    if (s.sceneDurationSec && $("svSceneDur")) $("svSceneDur").value = String(s.sceneDurationSec);
    if (s.episodeDuration && $("svEpDuration")) $("svEpDuration").value = s.episodeDuration;
    if (s.aspectRatio && $("svAspectRatio")) $("svAspectRatio").value = s.aspectRatio;
    if (s.videoProvider && $("svProviderSelect")) $("svProviderSelect").value = s.videoProvider;
    if (s.googleModel && $("svGoogleModelSelect")) $("svGoogleModelSelect").value = s.googleModel;
    if (s.googleFlowPort && $("svGoogleFlowPort")) $("svGoogleFlowPort").value = String(s.googleFlowPort);
    if (typeof s.fallbackMuse === "boolean" && $("svFallbackMuse")) $("svFallbackMuse").checked = s.fallbackMuse;
    if (typeof s.autoDeleteChat === "boolean" && $("svAutoDeleteChat")) $("svAutoDeleteChat").checked = s.autoDeleteChat;
    if (typeof s.cleanNoText === "boolean" && $("svCleanNoText")) $("svCleanNoText").checked = s.cleanNoText;
    if (s.renderMode) svRenderMode = s.renderMode;
    $("svMessage").value = s.message || "";
    $("svCustomChars").value = s.customCharacters || "";
    $("svConsistencyGuide").value = s.consistencyGuide || "";
    selectedSvTags.clear();
    for (const t of (s.selectedTags || [])) selectedSvTags.add(t);
    renderScriptTagPicker();
    syncSvPillsFromSelects();
    if ($("btnSvDeleteSaved")) $("btnSvDeleteSaved").classList.remove("hidden");
    if (s.plan) {
      currentScriptPlan = s.plan;
      recalcSvPlanTimings(currentScriptPlan);
      renderScriptReview(currentScriptPlan);
      renderScriptExport();
      window.__svGoStep(2);
    } else {
      currentScriptPlan = null;
      window.__svGoStep(1);
    }
    updateSvStepBadges();
    toast(`Đã mở dự án "${s.movieTitle}"!`, "ok");
  }
  window.__loadSavedScript = loadSavedScriptByIndex;

  if ($("svSavedSelect")) {
    $("svSavedSelect").addEventListener("change", (e) => {
      const id = e.target.value;
      if (!id) return;
      const idx = savedScriptsCache.findIndex((x) => x.id === id);
      if (idx >= 0) loadSavedScriptByIndex(idx);
    });
  }

  if ($("btnSvNewProject")) {
    $("btnSvNewProject").addEventListener("click", () => {
      $("svSavedId").value = "";
      if ($("svSavedSelect")) $("svSavedSelect").value = "";
      $("svMovieTitle").value = "";
      $("svMessage").value = "";
      $("svCustomChars").value = "";
      $("svConsistencyGuide").value = "";
      selectedSvTags.clear();
      currentScriptPlan = null;
      renderScriptTagPicker();
      if ($("svEpisodesContainer")) $("svEpisodesContainer").innerHTML = `<div class="empty-state" style="padding:26px;">Chưa có kịch bản nào. Hãy sang <strong>Bước 1</strong> nhập ý tưởng rồi bấm <strong>Lên Kịch Bản</strong>.</div>`;
      if ($("svReviewChars")) $("svReviewChars").innerHTML = "";
      if ($("btnSvDeleteSaved")) $("btnSvDeleteSaved").classList.add("hidden");
      if ($("svAutoSaveBadge")) $("svAutoSaveBadge").classList.add("hidden");
      updateSvStepBadges();
      window.__svGoStep(1);
      $("svMovieTitle")?.focus();
      toast("Đã tạo dự án kịch bản mới.", "info");
    });
  }

  window.__deleteSavedScript = async (id) => {
    try {
      await apiJson(`/api/script-video/saved/${id}`, { method: "DELETE" });
      if ($("svSavedId")?.value === id) $("svSavedId").value = "";
      toast("Đã xóa dự án kịch bản.", "ok");
      loadSavedScripts();
    } catch (err) { toast(err.message, "err"); }
  };

  if ($("btnSvDeleteSaved")) {
    $("btnSvDeleteSaved").addEventListener("click", async () => {
      const id = $("svSavedId")?.value || $("svSavedSelect")?.value || "";
      if (!id) return;
      if (!window.confirm("Xóa vĩnh viễn dự án kịch bản đang chọn?")) return;
      await window.__deleteSavedScript(id);
    });
  }

  if ($("btnSvReloadSaved")) $("btnSvReloadSaved").addEventListener("click", loadSavedScripts);
  if ($("btnSvSaveScript")) $("btnSvSaveScript").addEventListener("click", () => saveScriptProject(false));

  async function loadScriptVideoSelectors() {
    try {
      const [accData, prxData] = await Promise.all([
        apiJson("/api/admin/accounts").catch(() => ({ accounts: [] })),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] }))
      ]);
      const accSel = $("svAccountSelect");
      if (accSel) {
        const curAcc = accSel.value;
        const accounts = (accData.accounts || []).filter((a) => a.enabled !== false && isVideoAccount(a));
        accSel.innerHTML = `<option value="">Tự động (All TK Video song song · ${accounts.length} TK)</option>` +
          accounts.map((a) => `<option value="${a.id}">${a.label || a.id} (${a.status || "?"})</option>`).join("");
        if (curAcc && accounts.some((a) => a.id === curAcc)) accSel.value = curAcc;
      }

      const prxSel = $("svProxySelect");
      if (prxSel) {
        const curPrx = prxSel.value;
        const proxies = (prxData.proxies || []).filter((p) => p.enabled !== false && p.status === "alive");
        prxSel.innerHTML = `<option value="">Tự động (Gatekeeper sạch + nhanh nhất)</option>` +
          proxies.map((p) => `<option value="${p.id}">${p.proxy_masked} (${p.latency_ms} ms${p.country ? " · " + p.country : ""})</option>`).join("");
        if (curPrx && proxies.some((p) => p.id === curPrx)) prxSel.value = curPrx;
      }
      await loadGoogleAccounts();
      updateSvEngineSummary();
    } catch {
      // ignore
    }
  }

  function renderScriptTagPicker() {
    const box = $("svTagPicker");
    if (!box) return;
    if (!vaultCharacters.length) {
      box.innerHTML = `<span class="muted">Kho Nhân Vật đang trống — AI sẽ tự sáng tạo nhân vật &amp; sinh ảnh nếu bạn chưa thêm.</span>`;
      return;
    }
    box.innerHTML = vaultCharacters.map((ch) => `
      <span class="tag-chip ${selectedSvTags.has(ch.tag) ? "selected" : ""}" data-tag="${escapeHtml(ch.tag)}">
        ${ch.imageUrl ? `<img class="sv-tag-avatar" src="${escAccHtml(ch.imageUrl)}" alt="" />` : ""}
        <strong>${escapeHtml(ch.tag)}</strong> · ${escapeHtml(ch.name)}
      </span>`).join("");

    box.querySelectorAll(".tag-chip").forEach((chip) => {
      chip.addEventListener("click", () => {
        const tag = chip.dataset.tag;
        if (selectedSvTags.has(tag)) selectedSvTags.delete(tag);
        else selectedSvTags.add(tag);
        renderScriptTagPicker();
        syncConsistencyGuideFromTags();
      });
    });
  }

  function syncConsistencyGuideFromTags() {
    const lines = [];
    for (const tag of selectedSvTags) {
      const ch = vaultCharacters.find((x) => x.tag === tag);
      if (ch) lines.push(`${ch.tag} (${ch.name}): ${ch.description}`);
    }
    if ($("svConsistencyGuide")) $("svConsistencyGuide").value = lines.join("\n");
  }

  if ($("btnSvSuggestMsg")) {
    $("btnSvSuggestMsg").addEventListener("click", async () => {
      const movieTitle = $("svMovieTitle").value.trim();
      if (!movieTitle) {
        toast("Vui lòng nhập TÊN PHIM trước khi nhờ AI viết thông điệp.", "err");
        return;
      }
      const btn = $("btnSvSuggestMsg");
      btn.disabled = true;
      btn.textContent = "⏳ Đang viết...";
      try {
        const res = await apiJson("/api/script-video/suggest-message", {
          method: "POST",
          body: JSON.stringify({ movieTitle, genre: $("svGenre").value })
        });
        if (res.message) {
          $("svMessage").value = res.message;
          toast("Đã tạo thông điệp phim bằng Muse AI!", "ok");
        }
      } catch (err) {
        toast("Lỗi viết thông điệp: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "✨ AI viết thông điệp";
      }
    });
  }

  $("scriptVideoForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = $("svPlanBtn");
    btn.disabled = true;
    btn.textContent = "⏳ AI đang viết kịch bản liền mạch & sinh ảnh nhân vật...";
    startProgress("sv", "Đang lên kịch bản 4 phần liền mạch & ảnh nhân vật...", 12);
    try {
      const res = await apiJson("/api/script-video/plan", {
        method: "POST",
        body: JSON.stringify({
          movieTitle: $("svMovieTitle").value.trim(),
          genre: $("svGenre").value,
          episodeCount: parseInt($("svEpisodeCount").value, 10) || 1,
          scenesPerEpisode: parseInt($("svScenesPerEp").value, 10) || 6,
          sceneDurationSec: parseInt($("svSceneDur").value, 10) || 8,
          episodeDuration: $("svEpDuration").value || "1p",
          aspectRatio: $("svAspectRatio").value || "9:16",
          account_id: $("svAccountSelect").value,
          proxy_id: $("svProxySelect").value,
          message: $("svMessage").value.trim(),
          selectedTags: Array.from(selectedSvTags),
          customCharacters: $("svCustomChars").value.trim(),
          consistencyGuide: $("svConsistencyGuide").value.trim(),
          autoGenerateMissingImages: $("svAutoGenImages").checked
        })
      });
      currentScriptPlan = res.plan;
      recalcSvPlanTimings(currentScriptPlan);
      renderScriptReview(currentScriptPlan);
      renderScriptExport();
      finishProgress("sv", true, "Đã lên kịch bản liền mạch xong!");
      await saveScriptProject(true);
      window.__svGoStep(2);
      toast("Đã lên kịch bản liền mạch xong & tự lưu dự án!", "ok");
    } catch (err) {
      finishProgress("sv", false, "Lỗi: " + err.message);
      toast("Lỗi lên kịch bản: " + err.message, "err");
    } finally {
      btn.disabled = false;
      btn.textContent = "✨ Lên Kịch Bản Liền Mạch & Sang Bước 2";
    }
  });

  ["svPlanLockedDna", "svPlanVisualAnchor", "svPlanSeed"].forEach((id) => {
    const el = $(id);
    if (!el) return;
    el.addEventListener("change", () => {
      if (!currentScriptPlan) return;
      if (id === "svPlanLockedDna") currentScriptPlan.lockedDna = el.value.trim();
      if (id === "svPlanVisualAnchor") currentScriptPlan.visualAnchor = el.value.trim();
      if (id === "svPlanSeed") currentScriptPlan.seed = el.value.trim();
      scheduleSvAutoSave();
    });
  });

  function renderScriptReview(plan) {
    if (!plan) return;
    recalcSvPlanTimings(plan);
    $("svReviewTitle").textContent = `Duyệt & Render: ${plan.movieTitle || ""}`;
    if ($("svPlanLockedDna")) $("svPlanLockedDna").value = plan.lockedDna || "";
    if ($("svPlanVisualAnchor")) $("svPlanVisualAnchor").value = plan.visualAnchor || "";
    if ($("svPlanSeed")) $("svPlanSeed").value = plan.seed || "";

    const chars = plan.characters || [];
    if ($("svBibleSummary")) {
      $("svBibleSummary").textContent = `${chars.length} nhân vật · Seed #${plan.seed || "auto"}`;
    }
    $("svReviewChars").innerHTML = chars.length
      ? chars.map((ch, idx) => `
          <div class="sv-char-mini">
            ${ch.imageUrl
              ? `<img src="${escAccHtml(ch.imageUrl)}" alt="${escapeHtml(ch.name)}" onclick="window.__openPlanCharDetail(${idx})" title="Xem ảnh &amp; mô tả chi tiết" />`
              : `<div class="empty-state" style="height:112px;padding:8px;cursor:pointer;" onclick="window.__openPlanCharDetail(${idx})">Chưa có ảnh</div>`}
            <div style="display:flex;justify-content:space-between;align-items:center;gap:4px;">
              <strong style="font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${escapeHtml(ch.name)}</strong>
              <span class="badge badge-java" style="font-size:10px;">${escapeHtml(ch.tag)}</span>
            </div>
            <div class="btn-group" style="gap:4px;">
              <button type="button" class="btn btn-ghost btn-sm" style="flex:1;padding:3px 6px;font-size:11px;" onclick="window.__svRegenCharImage(${idx}, this)">🎨 Tạo lại ảnh</button>
              ${!ch.fromVault
                ? `<button type="button" class="btn btn-secondary btn-sm" style="padding:3px 6px;font-size:11px;" onclick="window.__saveAiCharToVault(${idx})" title="Lưu vào Kho Nhân Vật">💾</button>`
                : `<span class="badge badge-ok" style="font-size:10px;">Kho</span>`}
            </div>
          </div>`).join("")
      : `<div class="muted">Chưa có nhân vật nào trong kịch bản.</div>`;

    const episodes = plan.episodes || [];
    const transitions = ["Match Cut", "Whip Pan", "Object Wipe", "Push/Pull", "Hard Cut"];
    $("svEpisodesContainer").innerHTML = episodes.map((ep, epIdx) => {
      const scenes = ep.scenes || [];
      const doneInEp = scenes.filter((c) => !!c.videoUrl).length;
      const errInEp = scenes.filter((c) => c.renderStatus === "error").length;
      const totalSecEp = scenes.reduce((acc, c) => acc + (Number(c.durationSec) || 8), 0);
      const filteredScenes = scenes
        .map((sc, scIdx) => ({ sc, scIdx }))
        .filter(({ sc }) => {
          const st = sc.renderStatus || (sc.videoUrl ? "done" : "pending");
          if (svActiveFilter === "all") return true;
          if (svActiveFilter === "done") return st === "done" || !!sc.videoUrl;
          return st === svActiveFilter;
        });

      return `
        <div class="episode-box" data-ep="${epIdx}">
          <div class="card-header" style="flex-wrap:wrap;gap:8px;">
            <div>
              <strong>Tập ${ep.episodeNumber || epIdx + 1}: ${escapeHtml(ep.title || "")}</strong>
              <span class="badge badge-ghost" style="margin-left:6px;">${doneInEp}/${scenes.length} cảnh · ~${totalSecEp}s</span>
              <div class="muted" style="font-size:11.5px;">${ep.hookEnd ? `Hook cuối: ${escapeHtml(ep.hookEnd)}` : ""}</div>
            </div>
            <div class="btn-group">
              <button type="button" class="btn btn-ghost btn-sm" onclick="window.__svAddScene(${epIdx})">+ Thêm cảnh</button>
              ${errInEp > 0 ? `<button type="button" class="btn btn-secondary btn-sm" onclick="window.__svRetryFailedScenes(${epIdx})">↻ Chạy lại ${errInEp} cảnh lỗi</button>` : ""}
              <button type="button" class="btn btn-primary btn-sm" onclick="window.__renderAllScenes(${epIdx})">🎬 Render cả tập</button>
              <button type="button" class="btn btn-secondary btn-sm" onclick="window.__svGoStep(3)">🎞️ Sang Bước 3</button>
            </div>
          </div>
          <div style="display:flex;flex-direction:column;gap:10px;margin-top:10px;">
            ${filteredScenes.length === 0
              ? `<div class="muted" style="padding:10px;">Không có cảnh nào khớp bộ lọc hiện tại.</div>`
              : filteredScenes.map(({ sc, scIdx }) => {
                  const st = sc.renderStatus || (sc.videoUrl ? "done" : "pending");
                  const dur = Number(sc.durationSec) || 8;
                  const stClass = st === "done" ? "is-done" : (st === "error" ? "is-error" : (st === "running" ? "is-running" : ""));
                  const stPill = st === "done"
                    ? `<span class="badge badge-ok">✅ Đã xong</span>`
                    : (st === "running"
                        ? `<span class="badge badge-java"><span class="vid-pulse-dot"></span>Đang render</span>`
                        : (st === "error" ? `<span class="badge badge-err">❌ Lỗi</span>` : `<span class="badge badge-ghost">⏸ Chờ</span>`));
                  const chatPill = sc.chatDeleted === true
                    ? `<span class="ps-pill ps-pill-pass">🧹 Đã xóa chat</span>`
                    : (sc.chatDeleted === false ? `<span class="ps-pill ps-pill-warn">⚠ Chưa xóa chat</span>` : "");
                  return `
                    <div class="sv-scene-card-v2 ${stClass}" id="svSceneCard_${epIdx}_${scIdx}">
                      <div class="sv-scene-left">
                        <div class="sv-scene-preview" id="svSceneVideo_${epIdx}_${scIdx}">
                          ${sc.videoUrl
                            ? `<video controls src="${escAccHtml(sc.videoUrl)}"></video>`
                            : `<div class="muted" style="font-size:11.5px;text-align:center;padding:12px;">Cảnh #${scIdx + 1}<br/>Chưa render MP4</div>`}
                        </div>
                        ${sc.startFrame ? `<div class="sv-scene-start-thumb"><img src="${sc.startFrame}" alt="Start" /><span>🔗 Start Frame từ cảnh #${scIdx}</span></div>` : ""}
                        <div class="vid-seg-group vid-seg-3">
                          ${[5, 8, 10].map((d) => `<button type="button" class="vid-seg-btn ${dur === d ? "active" : ""}" onclick="window.__svSetSceneDur(${epIdx},${scIdx},${d})">${d}s</button>`).join("")}
                        </div>
                        ${scIdx > 0 ? `
                          <label class="checkbox-inline" style="margin:0;font-size:11.5px;" title="Tự trích Frame cuối cảnh trước làm Start Frame khi chạy Liền mạch">
                            <input type="checkbox" ${sc.chainFromPrev ? "checked" : ""} onchange="window.__updateSceneField(${epIdx},${scIdx},'chainFromPrev',this.checked)" />
                            <span>🔗 Nối Frame cuối cảnh #${scIdx}</span>
                          </label>` : `<span class="muted" style="font-size:11px;">🎬 Cảnh mở đầu tập</span>`}
                        <div class="btn-group" style="gap:4px;">
                          <button type="button" class="btn btn-primary btn-sm" style="flex:1;" onclick="window.__renderSingleScene(${epIdx},${scIdx})">🎬 Render</button>
                          <button type="button" class="btn btn-secondary btn-sm" title="AI viết lại cảnh này" onclick="window.__svRewriteScene(${epIdx},${scIdx},this)">✨</button>
                          <button type="button" class="btn btn-ghost btn-sm" title="Lên" ${scIdx === 0 ? "disabled" : ""} onclick="window.__svMoveScene(${epIdx},${scIdx},-1)">↑</button>
                          <button type="button" class="btn btn-ghost btn-sm" title="Xuống" ${scIdx === scenes.length - 1 ? "disabled" : ""} onclick="window.__svMoveScene(${epIdx},${scIdx},1)">↓</button>
                          <button type="button" class="btn btn-ghost btn-sm" title="Xóa cảnh" onclick="window.__svDeleteScene(${epIdx},${scIdx})">✕</button>
                        </div>
                      </div>
                      <div class="sv-scene-right">
                        <div class="sv-scene-head">
                          <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
                            <strong>Cảnh ${sc.sceneNumber || scIdx + 1}</strong>
                            <span class="badge badge-ghost mono">${escapeHtml(sc.timeRange || "")}</span>
                            ${(sc.characterTags || []).map((t) => `<span class="badge badge-java" style="font-size:10px;">${escapeHtml(t)}</span>`).join("")}
                          </div>
                          ${stPill}
                        </div>
                        <textarea rows="2" placeholder="Mô tả hành động, biểu cảm, bối cảnh (không chữ/phụ đề)..." onchange="window.__updateSceneField(${epIdx},${scIdx},'visualPrompt',this.value)">${escapeHtml(sc.visualPrompt || "")}</textarea>
                        <div class="form-row" style="gap:8px;">
                          <input type="text" value="${escapeHtml(sc.cameraFlow || "")}" placeholder="Chuyển động máy quay (Camera Flow)" onchange="window.__updateSceneField(${epIdx},${scIdx},'cameraFlow',this.value)" />
                          <select style="max-width:155px;" onchange="window.__updateSceneField(${epIdx},${scIdx},'transition',this.value)" title="Kỹ thuật nối cảnh">
                            ${transitions.map((t) => `<option value="${t}" ${(sc.transition || "Match Cut") === t ? "selected" : ""}>${t}</option>`).join("")}
                          </select>
                        </div>
                        <div class="form-row" style="gap:8px;">
                          <input type="text" value="${escapeHtml(sc.dialogue || "")}" placeholder="Lời thoại tiếng Việt (phát giọng nói, không chữ)" onchange="window.__updateSceneField(${epIdx},${scIdx},'dialogue',this.value)" />
                          <input type="text" value="${escapeHtml(sc.subtitle || "")}" placeholder="Phụ đề chuẩn dấu (.srt)" onchange="window.__updateSceneField(${epIdx},${scIdx},'subtitle',this.value)" />
                        </div>
                        <div class="sv-scene-telemetry" id="svSceneStatus_${epIdx}_${scIdx}">
                          <span class="ps-pill mono" id="svSceneTime_${epIdx}_${scIdx}">⏱ ${sc.elapsedSec ? `${sc.elapsedSec}s` : "--"}</span>
                          ${sc.accountLabel ? `<span class="ps-pill">👤 ${escapeHtml(sc.accountLabel)}</span>` : ""}
                          ${sc.shieldSummary ? `<span class="ps-pill ps-pill-pass">🛡️ ${escapeHtml(sc.shieldSummary.slice(0, 32))}</span>` : ""}
                          ${chatPill}
                          <span class="muted" id="svSceneMsg_${epIdx}_${scIdx}">${escapeHtml(sc.lastError || (sc.videoUrl ? "Sẵn sàng ghép tập" : "Chờ render"))}</span>
                        </div>
                      </div>
                    </div>`;
                }).join("")}
          </div>
        </div>`;
    }).join("");
    updateSvStepBadges();
  }

  function renderScriptExport() {
    const box = $("svExportContainer");
    if (!box) return;
    const episodes = currentScriptPlan?.episodes || [];
    if (!episodes.length) {
      box.innerHTML = `<div class="empty-state" style="padding:26px;">Chưa có kịch bản nào. Hãy hoàn thành Bước 1 &amp; Bước 2 trước.</div>`;
      return;
    }
    box.innerHTML = episodes.map((ep, epIdx) => {
      const scenes = ep.scenes || [];
      const doneScenes = scenes.filter((s) => !!s.videoUrl);
      const totalSec = scenes.reduce((acc, c) => acc + (Number(c.durationSec) || 8), 0);
      return `
        <div class="sv-export-ep-card">
          <div class="sv-review-head">
            <div>
              <strong>Tập ${ep.episodeNumber || epIdx + 1}: ${escapeHtml(ep.title || "")}</strong>
              <span class="badge ${doneScenes.length === scenes.length && scenes.length > 0 ? "badge-ok" : "badge-warn"}" style="margin-left:6px;">${doneScenes.length}/${scenes.length} cảnh đã có MP4 · ~${totalSec}s</span>
            </div>
            <div class="btn-group">
              <button type="button" class="btn btn-secondary btn-sm" onclick="window.__downloadEpSrt(${epIdx})">⬇ Tải phụ đề .srt</button>
              <button type="button" class="btn btn-primary btn-sm" ${doneScenes.length === 0 ? "disabled" : ""} onclick="window.__mergeEpVideos(${epIdx})">🎞️ Ghép Tập ${ep.episodeNumber || epIdx + 1} (ffmpeg)</button>
            </div>
          </div>
          <div id="svEpMerged_${epIdx}">
            ${ep.mergedVideoUrl ? `
              <div class="vid-theater-stage" style="min-height:220px;">
                <video controls src="${escAccHtml(ep.mergedVideoUrl)}"></video>
              </div>
              <div style="display:flex;align-items:center;justify-content:space-between;margin-top:8px;gap:8px;flex-wrap:wrap;">
                <span class="badge badge-ok">✓ Đã ghép hoàn chỉnh${ep.subtitlesBurned ? " (có phụ đề cứng .srt)" : ""}</span>
                <a class="btn btn-secondary btn-sm" href="${escAccHtml(ep.mergedVideoUrl)}" download="${escapeHtml(ep.mergedFilename || `tap-${epIdx + 1}.mp4`)}">⬇️ Tải MP4 tập hoàn chỉnh</a>
              </div>` : `<div class="muted" style="font-size:12px;">Bấm <strong>Ghép Tập</strong> để nối ${doneScenes.length} cảnh thành 1 file MP4.</div>`}
          </div>
        </div>`;
    }).join("");
  }

  window.__updateSceneField = (epIdx, scIdx, field, val) => {
    const sc = currentScriptPlan?.episodes?.[epIdx]?.scenes?.[scIdx];
    if (!sc) return;
    sc[field] = val;
    scheduleSvAutoSave();
  };

  window.__svSetSceneDur = (epIdx, scIdx, dur) => {
    const sc = currentScriptPlan?.episodes?.[epIdx]?.scenes?.[scIdx];
    if (!sc) return;
    sc.durationSec = dur;
    recalcSvPlanTimings(currentScriptPlan);
    renderScriptReview(currentScriptPlan);
    scheduleSvAutoSave();
  };

  window.__svSetAllDuration = (dur) => {
    if (!currentScriptPlan?.episodes) return;
    currentScriptPlan.sceneDurationSec = dur;
    currentScriptPlan.episodes.forEach((ep) => (ep.scenes || []).forEach((sc) => { sc.durationSec = dur; }));
    recalcSvPlanTimings(currentScriptPlan);
    renderScriptReview(currentScriptPlan);
    scheduleSvAutoSave();
    toast(`Đã đặt toàn bộ cảnh về ${dur} giây.`, "ok");
  };

  window.__svAddScene = (epIdx) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    if (!ep) return;
    if (!Array.isArray(ep.scenes)) ep.scenes = [];
    const defaultDur = Number(currentScriptPlan.sceneDurationSec) || 8;
    const prev = ep.scenes[ep.scenes.length - 1];
    ep.scenes.push({
      sceneNumber: ep.scenes.length + 1,
      durationSec: defaultDur,
      timeRange: "",
      chainFromPrev: ep.scenes.length > 0,
      transition: "Match Cut",
      cameraFlow: "Medium tracking shot continuing naturally",
      visualPrompt: "",
      dialogue: "",
      subtitle: "",
      characterTags: prev?.characterTags ? [...prev.characterTags] : [],
      renderStatus: "pending"
    });
    recalcSvPlanTimings(currentScriptPlan);
    renderScriptReview(currentScriptPlan);
    scheduleSvAutoSave();
  };

  window.__svMoveScene = (epIdx, scIdx, delta) => {
    const scenes = currentScriptPlan?.episodes?.[epIdx]?.scenes;
    if (!Array.isArray(scenes)) return;
    const target = scIdx + delta;
    if (target < 0 || target >= scenes.length) return;
    const tmp = scenes[scIdx];
    scenes[scIdx] = scenes[target];
    scenes[target] = tmp;
    recalcSvPlanTimings(currentScriptPlan);
    renderScriptReview(currentScriptPlan);
    scheduleSvAutoSave();
  };

  window.__svDeleteScene = (epIdx, scIdx) => {
    const scenes = currentScriptPlan?.episodes?.[epIdx]?.scenes;
    if (!Array.isArray(scenes) || scenes.length <= 1) {
      toast("Mỗi tập cần ít nhất 1 cảnh.", "warn");
      return;
    }
    scenes.splice(scIdx, 1);
    recalcSvPlanTimings(currentScriptPlan);
    renderScriptReview(currentScriptPlan);
    scheduleSvAutoSave();
  };

  window.__svRewriteScene = async (epIdx, scIdx, btn) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    const sc = ep?.scenes?.[scIdx];
    if (!sc) return;
    const note = window.prompt("Nhập yêu cầu sửa cảnh này (để trống = AI tự nâng cấp điện ảnh & liền mạch hơn):", "");
    if (note === null) return;
    if (btn) { btn.disabled = true; btn.textContent = "⏳"; }
    try {
      const res = await apiJson("/api/script-video/rewrite-scene", {
        method: "POST",
        body: JSON.stringify({
          movieTitle: currentScriptPlan.movieTitle,
          genre: currentScriptPlan.genre || $("svGenre")?.value,
          lockedDna: currentScriptPlan.lockedDna || "",
          visualAnchor: currentScriptPlan.visualAnchor || "",
          sceneNumber: sc.sceneNumber || scIdx + 1,
          durationSec: sc.durationSec || 8,
          prevScene: scIdx > 0 ? ep.scenes[scIdx - 1] : {},
          currentScene: sc,
          nextScene: scIdx + 1 < ep.scenes.length ? ep.scenes[scIdx + 1] : {},
          note,
          account_id: $("svAccountSelect")?.value || "",
          proxy_id: $("svProxySelect")?.value || ""
        })
      });
      if (res.scene) {
        Object.assign(sc, res.scene);
        if (scIdx === 0) sc.chainFromPrev = false;
        recalcSvPlanTimings(currentScriptPlan);
        renderScriptReview(currentScriptPlan);
        scheduleSvAutoSave();
        toast(`Đã viết lại Cảnh ${scIdx + 1}!`, "ok");
      }
    } catch (err) {
      toast("Lỗi viết lại cảnh: " + err.message, "err");
    } finally {
      if (btn) { btn.disabled = false; btn.textContent = "✨"; }
    }
  };

  window.__svRegenCharImage = async (idx, btn) => {
    const ch = currentScriptPlan?.characters?.[idx];
    if (!ch) return;
    if (btn) { btn.disabled = true; btn.textContent = "⏳..."; }
    try {
      const res = await apiJson("/api/script-video/regen-char-image", {
        method: "POST",
        body: JSON.stringify({
          name: ch.name,
          description: ch.description || "",
          genre: currentScriptPlan.genre || $("svGenre")?.value || "",
          aspectRatio: currentScriptPlan.aspectRatio || "1:1"
        })
      });
      if (res.imageUrl) {
        ch.imageUrl = res.imageUrl;
        renderScriptReview(currentScriptPlan);
        scheduleSvAutoSave();
        toast(`Đã tạo ảnh mới cho ${ch.name}!`, "ok");
      }
    } catch (err) {
      toast("Lỗi tạo ảnh nhân vật: " + err.message, "err");
    } finally {
      if (btn) { btn.disabled = false; btn.textContent = "🎨 Tạo lại ảnh"; }
    }
  };

  window.__saveAiCharToVault = async (idx) => {
    const ch = currentScriptPlan?.characters?.[idx];
    if (!ch) return;
    try {
      await apiJson("/api/characters", {
        method: "POST",
        body: JSON.stringify({
          name: ch.name,
          tag: ch.tag,
          category: ch.category || "Nhân vật",
          group: "Phim ngắn",
          description: ch.description || "",
          imageUrl: ch.imageUrl || ""
        })
      });
      ch.fromVault = true;
      toast(`Đã lưu ${ch.name} (${ch.tag}) vào Kho Nhân Vật!`, "ok");
      loadCharacters();
      renderScriptReview(currentScriptPlan);
      scheduleSvAutoSave();
    } catch (err) { toast(err.message, "err"); }
  };

  window.__renderSingleScene = async (epIdx, scIdx, opts = {}) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    const sc = ep?.scenes?.[scIdx];
    if (!sc) return false;

    const t0 = Date.now();
    sc.renderStatus = "running";
    sc.lastError = "";
    if (opts.startFrameOverride) sc.startFrame = opts.startFrameOverride;
    renderScriptReview(currentScriptPlan);

    const timerId = setInterval(() => {
      const el = $(`svSceneTime_${epIdx}_${scIdx}`);
      if (el) el.textContent = `⏱ ${Math.floor((Date.now() - t0) / 1000)}s`;
    }, 1000);

    const refImages = [];
    for (const tag of (sc.characterTags || [])) {
      const ch = (currentScriptPlan.characters || []).find((c) => c.tag === tag);
      if (ch?.imageUrl) refImages.push(ch.imageUrl);
    }
    const prov = $("svProviderSelect")?.value || "muse";
    const isFlow = prov === "google_flow";
    const flowPort = parseInt($("svGoogleFlowPort")?.value || "0", 10) || 0;

    try {
      const resp = await fetch("/api/script-video/render-scene", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          movieTitle: currentScriptPlan.movieTitle,
          episodeTitle: ep.title,
          genre: currentScriptPlan.genre || $("svGenre")?.value || "",
          sceneNumber: sc.sceneNumber || scIdx + 1,
          totalScenes: ep.scenes.length,
          durationSec: Number(sc.durationSec) || 8,
          timeRange: sc.timeRange,
          visualPrompt: sc.visualPrompt,
          cameraFlow: sc.cameraFlow || "",
          transition: sc.transition || "Match Cut",
          chainFromPrev: !!sc.chainFromPrev,
          dialogue: sc.dialogue,
          subtitle: sc.subtitle,
          lockedDna: currentScriptPlan.lockedDna || $("svPlanLockedDna")?.value.trim() || "",
          visualAnchor: currentScriptPlan.visualAnchor || $("svPlanVisualAnchor")?.value.trim() || "",
          seed: currentScriptPlan.seed || $("svPlanSeed")?.value.trim() || "",
          consistencyGuide: $("svConsistencyGuide")?.value.trim() || "",
          allowOnScreenText: $("svCleanNoText") ? !$("svCleanNoText").checked : false,
          aspectRatio: currentScriptPlan.aspectRatio || $("svAspectRatio")?.value || "9:16",
          video_provider: prov,
          google_model: $("svGoogleModelSelect")?.value || undefined,
          google_account_id: $("svGoogleAccountSelect")?.value || undefined,
          google_cdp_port: isFlow && flowPort > 0 ? flowPort : undefined,
          fallback_to_muse: $("svFallbackMuse") ? !!$("svFallbackMuse").checked : true,
          auto_delete_chat: $("svAutoDeleteChat") ? !!$("svAutoDeleteChat").checked : true,
          account_id: $("svAccountSelect")?.value || "",
          proxy_id: $("svProxySelect")?.value || "",
          startFrame: sc.startFrame || "",
          referenceImages: refImages
        })
      });
      const shieldHdr = resp.headers.get("X-Proxy-Shield") || "";
      const autoProxyHdr = resp.headers.get("X-Auto-Proxy") || "";
      const rawTxt = await resp.text();
      const task = rawTxt ? JSON.parse(rawTxt) : {};
      if (!resp.ok) {
        throw new Error(task?.detail?.error?.message || task?.error?.message || task?.error || `HTTP ${resp.status}`);
      }
      if (shieldHdr) sc.shieldSummary = shieldHdr;
      if (autoProxyHdr && !sc.accountLabel) sc.accountLabel = autoProxyHdr.split("·").pop().trim();
      const taskId = task.id || task.task_id;
      if (!taskId) throw new Error("Không nhận được mã tác vụ.");

      await new Promise((resolve, reject) => {
        const check = async () => {
          const st = await apiJson(`/api/videos/${taskId}`);
          if (st.account_label) sc.accountLabel = st.account_label;
          if (st.chat_deleted !== undefined) sc.chatDeleted = st.chat_deleted;
          const msgEl = $(`svSceneMsg_${epIdx}_${scIdx}`);
          if (msgEl) msgEl.textContent = `${st.stage || st.status || "running"} (${st.progress ?? 0}%)`;
          if (st.status === "completed" || st.status === "succeeded") {
            sc.videoUrl = st.url || st?.data?.[0]?.url || "";
            sc.renderStatus = "done";
            sc.elapsedSec = Math.max(1, Math.round((Date.now() - t0) / 1000));
            if (sc.videoUrl) {
              recordPortalTask("Video Kịch Bản", "video",
                `${currentScriptPlan?.movieTitle || "Kịch bản"} - Cảnh ${sc.sceneNumber || scIdx + 1}`, sc.videoUrl);
            }
            resolve();
            return;
          }
          if (st.status === "failed" || st.status === "error") {
            reject(new Error(st.error || st.error_message || "Tạo cảnh thất bại"));
            return;
          }
          setTimeout(() => check().catch(reject), 3000);
        };
        setTimeout(() => check().catch(reject), 2200);
      });

      clearInterval(timerId);
      renderScriptReview(currentScriptPlan);
      renderScriptExport();
      scheduleSvAutoSave();
      return true;
    } catch (err) {
      clearInterval(timerId);
      sc.renderStatus = "error";
      sc.lastError = err.message || "Lỗi render cảnh";
      sc.elapsedSec = Math.max(1, Math.round((Date.now() - t0) / 1000));
      renderScriptReview(currentScriptPlan);
      scheduleSvAutoSave();
      toast(`Cảnh ${scIdx + 1} lỗi: ${sc.lastError}`, "err");
      return false;
    }
  };

  window.__renderAllScenes = async (epIdx, onlyFailed = false) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    if (!ep) return;
    const scenes = ep.scenes || [];
    if (!scenes.length) return;
    const targetIndices = scenes
      .map((s, i) => ({ s, i }))
      .filter(({ s }) => !onlyFailed || s.renderStatus === "error" || !s.videoUrl)
      .map(({ i }) => i);
    if (!targetIndices.length) {
      toast("Không có cảnh nào cần render thêm.", "info");
      return;
    }

    const prov = $("svProviderSelect")?.value || "muse";
    const workers = prov === "muse" && $("svAccountSelect")?.value
      ? 1
      : await getFreeConcurrency("video");

    if (svRenderMode === "parallel") {
      $("svReviewBadge").textContent = `⚡ Song song (${Math.min(workers, targetIndices.length)} luồng)...`;
      let doneCnt = 0;
      let failCnt = 0;
      await runWithConcurrency(targetIndices, workers, async (i) => {
        const ok = await window.__renderSingleScene(epIdx, i);
        if (ok) doneCnt++; else failCnt++;
        $("svReviewBadge").textContent = `⚡ Xong ${doneCnt}/${targetIndices.length}${failCnt ? ` · ${failCnt} lỗi` : ""}`;
      });
      $("svReviewBadge").textContent = failCnt ? `Hoàn tất (${failCnt} lỗi)` : "Hoàn tất";
      toast(`Render song song xong Tập ${ep.episodeNumber || epIdx + 1}: ${doneCnt}/${targetIndices.length} thành công!`, failCnt ? "warn" : "ok");
      return;
    }

    // Chế độ mặc định: 🔗 Liền mạch thông minh (cùng chuỗi nối Frame cuối chạy tuần tự, khác cụm chạy song song)
    const chains = [];
    for (const idx of targetIndices) {
      const sc = scenes[idx];
      const prevChain = chains[chains.length - 1];
      if (prevChain && sc.chainFromPrev && prevChain[prevChain.length - 1] === idx - 1) {
        prevChain.push(idx);
      } else {
        chains.push([idx]);
      }
    }
    $("svReviewBadge").textContent = `🔗 Liền mạch (${chains.length} cụm · tối đa ${Math.min(workers, chains.length)} luồng)...`;
    let okCount = 0;
    let errCount = 0;
    await runWithConcurrency(chains, Math.min(workers, chains.length), async (chain) => {
      for (let k = 0; k < chain.length; k++) {
        const scIdx = chain[k];
        const sc = scenes[scIdx];
        let startFrameOverride = "";
        if (sc.chainFromPrev && scIdx > 0 && scenes[scIdx - 1]?.videoUrl) {
          if (scenes[scIdx - 1].lastFrame) {
            startFrameOverride = scenes[scIdx - 1].lastFrame;
          } else {
            try {
              const ex = await apiJson("/api/video-studio/extract-last-frame", {
                method: "POST",
                body: JSON.stringify({ videoUrl: scenes[scIdx - 1].videoUrl })
              });
              if (ex.imageDataUrl) {
                scenes[scIdx - 1].lastFrame = ex.imageDataUrl;
                startFrameOverride = ex.imageDataUrl;
              }
            } catch {}
          }
        }
        const ok = await window.__renderSingleScene(epIdx, scIdx, { startFrameOverride });
        if (!ok) {
          errCount++;
          toast(`Đã dừng chuỗi liền mạch tại Cảnh ${scIdx + 1} để tránh đứt mạch. Sửa/thử lại cảnh này rồi chạy tiếp.`, "warn");
          break;
        }
        okCount++;
        $("svReviewBadge").textContent = `🔗 Đã xong ${okCount}/${targetIndices.length}${errCount ? ` · ${errCount} lỗi` : ""}`;
      }
    });
    $("svReviewBadge").textContent = errCount ? `Dừng (${errCount} lỗi)` : "Hoàn tất liền mạch";
    await saveScriptProject(true);
    toast(`Tập ${ep.episodeNumber || epIdx + 1}: xong ${okCount}/${targetIndices.length} cảnh${errCount ? ` (${errCount} lỗi)` : ""}!`, errCount ? "warn" : "ok");
  };

  window.__svRetryFailedScenes = (epIdx) => window.__renderAllScenes(epIdx, true);

  window.__downloadEpSrt = async (epIdx) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    if (!ep) return;
    try {
      const res = await fetch("/api/script-video/srt", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(ep)
      });
      const blob = await res.blob();
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = `tap-${ep.episodeNumber || epIdx + 1}.srt`;
      a.click();
    } catch (err) { toast(err.message, "err"); }
  };

  window.__mergeEpVideos = async (epIdx) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    if (!ep) return;
    const urls = (ep.scenes || []).map((s) => s.videoUrl).filter(Boolean);
    if (!urls.length) {
      toast("Chưa có cảnh nào hoàn tất để ghép.", "warn");
      return;
    }
    const seamless = $("svMergeSeamless") ? !!$("svMergeSeamless").checked : true;
    const burnSubtitles = $("svMergeBurnSrt") ? !!$("svMergeBurnSrt").checked : false;
    toast(`⏳ Đang ghép Tập ${ep.episodeNumber || epIdx + 1}${burnSubtitles ? " + gắn phụ đề cứng .srt" : ""}...`, "info");
    try {
      const res = await apiJson("/api/script-video/merge", {
        method: "POST",
        body: JSON.stringify({
          urls,
          title: `${currentScriptPlan.movieTitle || "phim"}-tap-${ep.episodeNumber || epIdx + 1}`,
          seamless,
          burnSubtitles,
          episode: ep
        })
      });
      if (!res.ok) {
        toast(res.message || "Không ghép được video.", "err");
        return;
      }
      ep.mergedVideoUrl = res.url;
      ep.mergedFilename = res.filename;
      ep.subtitlesBurned = !!res.subtitlesBurned;
      renderScriptExport();
      await saveScriptProject(true);
      toast(res.warning ? `${res.message} (${res.warning})` : res.message, res.warning ? "warn" : "ok");
      recordPortalTask("Video Kịch Bản", "video",
        `${currentScriptPlan?.movieTitle || "Kịch bản"} (Ghép Tập ${ep.episodeNumber || epIdx + 1})`, res.url);
    } catch (err) {
      toast("Lỗi ghép video: " + err.message, "err");
    }
  };

  syncSvPillsFromSelects();

  // --- 4d. Kiến Thức (Skill & Chủ đề) ---
  let knwSkills = [];
  const selectedKnwSkills = new Set();
  let knwHistory = [];
  let knwCurrentOutput = "";

  async function loadKnowledgeSkills() {
    try {
      const data = await apiJson("/api/knowledge/skills");
      knwSkills = data.skills || [];
      renderKnwSkillPicker();
    } catch (err) {
      $("knwSkillPicker").innerHTML = `<span class="muted">Lỗi tải skill: ${err.message}</span>`;
    }
  }

  function renderKnwSkillPicker() {
    const box = $("knwSkillPicker");
    if (!knwSkills.length) {
      box.innerHTML = `<span class="muted">Chưa có tệp .md nào trong data/skill.</span>`;
      return;
    }
    box.innerHTML = knwSkills.map((sk) => `
      <span class="tag-chip ${selectedKnwSkills.has(sk.filename) ? "selected" : ""}">
        <span onclick="window.__toggleKnwSkill('${sk.filename.replace(/'/g, "\\'")}')" style="cursor:pointer;">
          <strong>${sk.title || sk.filename}</strong> <span class="muted">(${sk.filename})</span>
        </span>
        <button class="btn btn-ghost btn-sm" style="padding:1px 6px;font-size:11px;" onclick="window.__openSkillModal('${sk.filename.replace(/'/g, "\\'")}')" title="Xem / Sửa Skill">✎</button>
      </span>`).join("");

    const sumBox = $("knwSkillSummary");
    if (selectedKnwSkills.size === 0) {
      sumBox.classList.add("hidden");
      sumBox.innerHTML = "";
    } else {
      const details = Array.from(selectedKnwSkills).map((fn) => {
        const s = knwSkills.find((x) => x.filename === fn);
        return s ? `<div style="margin-bottom:4px;"><strong>• ${s.title || fn}:</strong> ${s.description || s.preview || ""}</div>` : "";
      }).join("");
      sumBox.innerHTML = details;
      sumBox.classList.remove("hidden");
    }
  }

  window.__toggleKnwSkill = (fn) => {
    if (selectedKnwSkills.has(fn)) selectedKnwSkills.delete(fn);
    else selectedKnwSkills.add(fn);
    renderKnwSkillPicker();
  };

  window.__openSkillModal = async (fn) => {
    try {
      const data = await apiJson(`/api/knowledge/skills/${encodeURIComponent(fn)}`);
      $("skModalTitle").textContent = "Xem / Sửa Skill: " + data.filename;
      $("skFilename").value = data.filename;
      $("skFilename").readOnly = true;
      $("skContent").value = data.content || "";
      $("btnDeleteSkill").classList.remove("hidden");
      $("skillModal").classList.remove("hidden");
    } catch (err) { toast(err.message, "err"); }
  };

  $("btnKnwNewSkill").addEventListener("click", () => {
    $("skModalTitle").textContent = "Thêm Skill (.md) mới";
    $("skFilename").value = "";
    $("skFilename").readOnly = false;
    $("skContent").value = "# Tên Skill\n\n## Mục tiêu\n...\n\n## Quy trình\n1. ...\n";
    $("btnDeleteSkill").classList.add("hidden");
    $("skillModal").classList.remove("hidden");
  });

  $("closeSkillModal").addEventListener("click", () => $("skillModal").classList.add("hidden"));
  $("cancelSkillModal").addEventListener("click", () => $("skillModal").classList.add("hidden"));

  $("skillEditorForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    try {
      const res = await apiJson("/api/knowledge/skills", {
        method: "POST",
        body: JSON.stringify({
          filename: $("skFilename").value.trim(),
          content: $("skContent").value
        })
      });
      $("skillModal").classList.add("hidden");
      toast(res.message || "Đã lưu skill!", "ok");
      loadKnowledgeSkills();
    } catch (err) { toast(err.message, "err"); }
  });

  $("btnDeleteSkill").addEventListener("click", async () => {
    const fn = $("skFilename").value.trim();
    if (!fn) return;
    try {
      await apiJson(`/api/knowledge/skills/${encodeURIComponent(fn)}`, { method: "DELETE" });
      selectedKnwSkills.delete(fn);
      $("skillModal").classList.add("hidden");
      toast("Đã xóa skill: " + fn, "ok");
      loadKnowledgeSkills();
    } catch (err) { toast(err.message, "err"); }
  });

  async function loadKnowledgeHistory() {
    try {
      const data = await apiJson("/api/knowledge/history");
      knwHistory = data.items || [];
      const box = $("knwHistoryList");
      if (!knwHistory.length) {
        box.innerHTML = `<div class="empty-state">Chưa có bài nào được lưu.</div>`;
        return;
      }
      box.innerHTML = knwHistory.map((item, idx) => `
        <div class="voice-card" onclick="window.__loadKnwHistoryItem(${idx})">
          <div style="min-width:0;">
            <strong style="display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${item.topic}</strong>
            <div class="muted">${(item.skills || []).join(", ")}</div>
          </div>
          <button class="btn btn-ghost btn-sm" onclick="event.stopPropagation();window.__delKnwHistory('${item.id}')">✕</button>
        </div>`).join("");
    } catch {
      // ignore
    }
  }

  window.__loadKnwHistoryItem = (idx) => {
    const item = knwHistory[idx];
    if (!item) return;
    $("knwTopic").value = item.topic || "";
    $("knwExtraNotes").value = item.extraNotes || "";
    knwCurrentOutput = item.output || "";
    $("knwOutputBox").textContent = knwCurrentOutput;
  };

  window.__delKnwHistory = async (id) => {
    try {
      await apiJson(`/api/knowledge/history/${id}`, { method: "DELETE" });
      loadKnowledgeHistory();
    } catch (err) { toast(err.message, "err"); }
  };

  $("btnKnwReloadSkills").addEventListener("click", loadKnowledgeSkills);

  $("knowledgeForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    if (selectedKnwSkills.size === 0) {
      toast("Vui lòng chọn ít nhất 1 Skill trong danh sách.", "err");
      return;
    }
    const topic = $("knwTopic").value.trim();
    const extraNotes = $("knwExtraNotes").value.trim();
    const btn = $("btnKnwGenerate");
    btn.disabled = true;
    btn.textContent = "⏳ Đang học Skill & tạo sản phẩm...";
    knwCurrentOutput = "";
    $("knwOutputBox").textContent = "Đang kết nối Muse AI...";
    startProgress("knw", "Đang học Skill & sinh nội dung...", 12);

    try {
      const skillsArr = Array.from(selectedKnwSkills);
      const res = await fetch("/api/knowledge/generate", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ skills: skillsArr, topic, extraNotes, stream: true })
      });
      if (!res.ok) throw new Error(await res.text());

      const contentType = res.headers.get("Content-Type") || "";
      if (!contentType.includes("text/event-stream")) {
        const rawText = await res.text();
        try {
          const obj = JSON.parse(rawText);
          knwCurrentOutput = obj?.choices?.[0]?.message?.content || obj?.error?.message || obj?.error || rawText;
        } catch {
          knwCurrentOutput = rawText;
        }
        $("knwOutputBox").textContent = knwCurrentOutput || "(Không có nội dung trả về)";
      } else {
        const reader = res.body.getReader();
        const decoder = new TextDecoder("utf-8");
        let buffer = "";
        let rawFallback = "";
        $("knwOutputBox").textContent = "";

        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          const chunkText = decoder.decode(value, { stream: true });
          rawFallback += chunkText;
          buffer += chunkText;
          const lines = buffer.split("\n");
          buffer = lines.pop() || "";
          for (const line of lines) {
            const trimmed = line.trim();
            if (!trimmed.startsWith("data:")) continue;
            const dataStr = trimmed.slice(5).trim();
            if (dataStr === "[DONE]") continue;
            try {
              const chunk = JSON.parse(dataStr);
              const delta = chunk?.choices?.[0]?.delta?.content || chunk?.error?.message || "";
              if (delta) {
                knwCurrentOutput += delta;
                $("knwOutputBox").textContent = knwCurrentOutput;
                $("knwOutputBox").scrollTop = $("knwOutputBox").scrollHeight;
              }
            } catch {}
          }
        }
        if (!knwCurrentOutput && rawFallback.trim()) {
          knwCurrentOutput = rawFallback.trim();
          $("knwOutputBox").textContent = knwCurrentOutput;
        }
      }

      if (knwCurrentOutput) {
        await apiJson("/api/knowledge/history", {
          method: "POST",
          body: JSON.stringify({ skills: skillsArr, topic, extraNotes, output: knwCurrentOutput })
        }).catch(() => {});
        loadKnowledgeHistory();
        finishProgress("knw", true, "Đã tạo xong nội dung từ Skill!");
        toast("Đã hoàn tất và lưu vào lịch sử Kiến thức!", "ok");
      } else {
        finishProgress("knw", true, "Hoàn tất!");
      }
    } catch (err) {
      $("knwOutputBox").textContent = "Lỗi: " + err.message;
      finishProgress("knw", false, "Lỗi: " + err.message);
      toast("Lỗi tạo sản phẩm: " + err.message, "err");
    } finally {
      btn.disabled = false;
      btn.textContent = "✨ Tạo Kịch Bản / Nội Dung";
    }
  });

  $("btnKnwGenVideo").addEventListener("click", async () => {
    if (selectedKnwSkills.size === 0) {
      toast("Vui lòng chọn ít nhất 1 Skill trong danh sách.", "err");
      return;
    }
    const topic = $("knwTopic").value.trim();
    if (!topic) {
      toast("Vui lòng nhập Chủ đề trước.", "err");
      return;
    }
    const btn = $("btnKnwGenVideo");
    btn.disabled = true;
    btn.textContent = "⏳ Đang gửi tạo video...";
    startProgress("knw", "Đang gửi yêu cầu tạo video từ Skill...", 10);
    const stage = $("knwVideoStage");
    stage.classList.remove("hidden");
    stage.innerHTML = `<div class="muted">Đang khởi tạo tác vụ tạo video theo Skill...</div>`;

    try {
      const task = await apiJson("/api/knowledge/generate-video", {
        method: "POST",
        body: JSON.stringify({
          skills: Array.from(selectedKnwSkills),
          topic,
          extraNotes: $("knwExtraNotes").value.trim(),
          aspect_ratio: $("knwAspect").value,
          duration: parseInt($("knwDuration").value, 10) || 60
        })
      });
      const taskId = task.id || task.task_id;
      if (!taskId) throw new Error("Không nhận được mã tác vụ video.");

      const poll = async () => {
        const st = await apiJson(`/api/videos/${taskId}`);
        updateProgress("knw", st.progress ?? 30, `Đang tạo video (${st.status})...`);
        stage.innerHTML = `<div class="muted">Trạng thái video (${taskId}): <strong>${st.status}</strong> (${st.progress ?? 0}%)`
          + (st.session_id ? ` · Session: <code>${st.session_id}</code>` : "") + `</div>`;
        if (st.status === "completed" || st.status === "succeeded") {
          const url = st.url || st?.data?.[0]?.url || "";
          stage.innerHTML = url
            ? `<video controls autoplay src="${url}" style="width:100%;max-height:360px;border-radius:12px;background:#000;"></video>`
            : `<div class="badge badge-ok">Video hoàn tất!</div>`;
          finishProgress("knw", true, "Đã tạo Video từ Skill xong!");
          toast("Đã tạo Video từ Skill thành công!", "ok");
          btn.disabled = false;
          btn.textContent = "🎬 Tạo Video từ Skill";
          return;
        }
        if (st.status === "failed" || st.status === "error") {
          finishProgress("knw", false, "Lỗi tạo video: " + (st.error || "Thất bại"));
          stage.innerHTML = `<div style="color:var(--danger);">Lỗi tạo video: ${st.error || "Thất bại"}</div>`;
          btn.disabled = false;
          btn.textContent = "🎬 Tạo Video từ Skill";
          return;
        }
        setTimeout(() => poll().catch(() => {
          btn.disabled = false;
          btn.textContent = "🎬 Tạo Video từ Skill";
        }), 3000);
      };
      setTimeout(() => poll().catch(() => {
        btn.disabled = false;
        btn.textContent = "🎬 Tạo Video từ Skill";
      }), 2500);
    } catch (err) {
      stage.innerHTML = `<div style="color:var(--danger);">Lỗi: ${err.message}</div>`;
      toast("Lỗi tạo video: " + err.message, "err");
      btn.disabled = false;
      btn.textContent = "🎬 Tạo Video từ Skill";
    }
  });

  $("btnKnwCopy").addEventListener("click", () => {
    navigator.clipboard.writeText(knwCurrentOutput || $("knwOutputBox").textContent || "");
    toast("Đã sao chép kết quả!", "ok");
  });

  $("btnKnwToScript").addEventListener("click", () => {
    const topic = $("knwTopic").value.trim();
    const out = knwCurrentOutput || $("knwOutputBox").textContent || "";
    if (topic) $("svMovieTitle").value = topic;
    if (out) $("svMessage").value = out.slice(0, 1200);
    switchTab("script-video");
    toast("Đã chuyển chủ đề & nội dung sang tab Video Kịch Bản!", "ok");
  });

  $("btnKnwToChat").addEventListener("click", () => {
    const out = knwCurrentOutput || $("knwOutputBox").textContent || "";
    if (out) {
      $("chatInput").value = "Dựa trên nội dung sau, hãy giúp tôi tinh chỉnh thêm:\n\n" + out.slice(0, 2000);
    }
    openChatbotPanel();
  });

  // --- 4e. Video Drama (3 Bước) & 4f. Hài Thú Nhân Hóa (3 Bước) ---
  const selectedDrTags = new Set();
  const selectedAcTags = new Set();
  let dramaPlan = null;
  let animalPlan = null;
  let forgedAnimal = { name: "", description: "", imageData: "" };

  function renderTagPickerInto(boxId, tagSet, onToggle) {
    const box = $(boxId);
    if (!box) return;
    if (!vaultCharacters.length) {
      box.innerHTML = `<span class="muted">Kho Nhân Vật đang trống — AI sẽ tự sáng tạo nhân vật.</span>`;
      return;
    }
    box.innerHTML = vaultCharacters.map((ch) => `
      <span class="tag-chip ${tagSet.has(ch.tag) ? "selected" : ""}" data-tag="${ch.tag}">
        <strong>${ch.tag}</strong> · ${ch.name} (${ch.category})
      </span>`).join("");
    box.querySelectorAll(".tag-chip").forEach((chip) => {
      chip.addEventListener("click", () => {
        const tag = chip.dataset.tag;
        if (tagSet.has(tag)) tagSet.delete(tag);
        else tagSet.add(tag);
        onToggle();
      });
    });
  }

  function renderDramaTagPicker() { renderTagPickerInto("drTagPicker", selectedDrTags, renderDramaTagPicker); }
  function renderAnimalTagPicker() { renderTagPickerInto("acTagPicker", selectedAcTags, renderAnimalTagPicker); }

  function setWizardStep(prefix, stepNum) {
    for (let i = 1; i <= 3; i++) {
      $(`${prefix}Step${i}`).classList.toggle("hidden", i !== stepNum);
    }
    $(`${prefix}StepBar`).querySelectorAll(".wizard-step").forEach((b) => {
      b.classList.toggle("active", parseInt(b.dataset.step, 10) === stepNum);
    });
  }
  window.__setDrStep = (n) => setWizardStep("dr", n);
  window.__setAcStep = (n) => setWizardStep("ac", n);

  $("drStepBar").querySelectorAll(".wizard-step").forEach((b) => {
    b.addEventListener("click", () => setWizardStep("dr", parseInt(b.dataset.step, 10)));
  });
  $("acStepBar").querySelectorAll(".wizard-step").forEach((b) => {
    b.addEventListener("click", () => setWizardStep("ac", parseInt(b.dataset.step, 10)));
  });

  function renderWizardScenes(plan, scenesBoxId, prefix) {
    const ep = plan?.episodes?.[0];
    const scenes = ep?.scenes || [];
    $(scenesBoxId).innerHTML = scenes.map((sc, idx) => `
      <div class="scene-card">
        <div style="display:flex;justify-content:space-between;align-items:center;">
          <strong>Cảnh ${sc.sceneNumber || idx + 1} (${sc.timeRange || ""})</strong>
          <button class="btn btn-secondary btn-sm" onclick="window.__wizRenderOne('${prefix}', ${idx})">🎬 Tạo Video cảnh này</button>
        </div>
        <textarea rows="2" onchange="window.__wizUpdateField('${prefix}',${idx},'visualPrompt',this.value)">${sc.visualPrompt || ""}</textarea>
        <div class="form-row">
          <input type="text" value="${(sc.dialogue || "").replace(/"/g, "&quot;")}" placeholder="Lời thoại" onchange="window.__wizUpdateField('${prefix}',${idx},'dialogue',this.value)" />
          <input type="text" value="${(sc.subtitle || "").replace(/"/g, "&quot;")}" placeholder="Phụ đề chuẩn dấu" onchange="window.__wizUpdateField('${prefix}',${idx},'subtitle',this.value)" />
        </div>
        <div class="muted" id="${prefix}ScStatus_${idx}">Chờ tạo video</div>
        <div id="${prefix}ScVideo_${idx}"></div>
      </div>`).join("");
  }

  window.__wizUpdateField = (prefix, idx, field, val) => {
    const plan = prefix === "dr" ? dramaPlan : animalPlan;
    if (plan?.episodes?.[0]?.scenes?.[idx]) {
      plan.episodes[0].scenes[idx][field] = val;
    }
  };

  window.__wizRenderOne = async (prefix, scIdx) => {
    const plan = prefix === "dr" ? dramaPlan : animalPlan;
    const ep = plan?.episodes?.[0];
    const sc = ep?.scenes?.[scIdx];
    if (!sc) return;

    const statusEl = $(`${prefix}ScStatus_${scIdx}`);
    const videoEl = $(`${prefix}ScVideo_${scIdx}`);
    statusEl.textContent = "Đang gửi tạo video 10 giây...";

    const refImages = [];
    for (const tag of (sc.characterTags || [])) {
      const ch = (plan.characters || []).find((c) => c.tag === tag);
      if (ch?.imageUrl) refImages.push(ch.imageUrl);
    }
    if (prefix === "ac" && forgedAnimal.imageData && refImages.length === 0) {
      refImages.push(forgedAnimal.imageData);
    }

    try {
      const task = await apiJson("/api/script-video/render-scene", {
        method: "POST",
        body: JSON.stringify({
          movieTitle: plan.movieTitle,
          episodeTitle: ep.title,
          titleCard: ep.titleCard,
          hookEnd: ep.hookEnd,
          sceneNumber: sc.sceneNumber || scIdx + 1,
          totalScenes: ep.scenes.length,
          timeRange: sc.timeRange,
          visualPrompt: sc.visualPrompt,
          dialogue: sc.dialogue,
          subtitle: sc.subtitle,
          consistencyGuide: prefix === "ac" ? forgedAnimal.description : "",
          aspectRatio: plan.aspectRatio || "9:16",
          referenceImages: refImages
        })
      });
      const taskId = task.id || task.task_id;
      if (!taskId) throw new Error("Không nhận được mã tác vụ.");
      await new Promise((resolve, reject) => {
        const check = async () => {
          const st = await apiJson(`/api/videos/${taskId}`);
          statusEl.textContent = `Trạng thái: ${st.status} (${st.progress ?? 0}%)`;
          if (st.status === "completed" || st.status === "succeeded") {
            sc.videoUrl = st.url || st?.data?.[0]?.url || "";
            if (sc.videoUrl) {
              videoEl.innerHTML = `<video controls src="${sc.videoUrl}" style="width:100%;max-height:280px;border-radius:10px;background:#000;"></video>`;
              recordPortalTask("Video Kịch Bản", "video",
                `${currentScriptPlan?.movieTitle || "Kịch bản"} - Cảnh ${sc.sceneNumber || scIdx + 1}`, sc.videoUrl);
            }
            resolve();
            return;
          }
          if (st.status === "failed" || st.status === "error") {
            statusEl.textContent = "Lỗi: " + (st.error || "Thất bại");
            reject(new Error(st.error || "Thất bại"));
            return;
          }
          setTimeout(() => check().catch(reject), 3000);
        };
        setTimeout(() => check().catch(reject), 2500);
      });
    } catch (err) {
      statusEl.textContent = "Lỗi: " + err.message;
      toast(err.message, "err");
    }
  };

  async function wizRenderAll(prefix) {
    const plan = prefix === "dr" ? dramaPlan : animalPlan;
    const scenes = plan?.episodes?.[0]?.scenes || [];
    if (!scenes.length) return;
    const workers = await getFreeConcurrency("video");
    await runWithConcurrency(
      scenes.map((_, i) => i),
      workers,
      (i) => window.__wizRenderOne(prefix, i)
    );
    toast("Đã tạo xong toàn bộ cảnh!", "ok");
  }

  async function wizDownloadSrt(prefix) {
    const ep = (prefix === "dr" ? dramaPlan : animalPlan)?.episodes?.[0];
    if (!ep) return;
    const res = await fetch("/api/script-video/srt", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(ep)
    });
    const blob = await res.blob();
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = `${prefix}-phu-de.srt`;
    a.click();
  }

  async function wizMerge(prefix, mergedBoxId) {
    const plan = prefix === "dr" ? dramaPlan : animalPlan;
    const urls = (plan?.episodes?.[0]?.scenes || []).map((s) => s.videoUrl).filter(Boolean);
    try {
      const res = await apiJson("/api/script-video/merge", {
        method: "POST",
        body: JSON.stringify({ urls, title: plan?.movieTitle || prefix })
      });
      if (!res.ok) { toast(res.message || "Không ghép được.", "err"); return; }
      $(mergedBoxId).innerHTML = `
        <div class="card" style="margin-bottom:12px;padding:12px;">
          <video controls src="${res.url}" style="width:100%;max-height:340px;border-radius:10px;background:#000;"></video>
          <a class="btn btn-secondary btn-sm" href="${res.url}" download="${res.filename}" style="margin-top:8px;">⬇ Tải phim hoàn chỉnh</a>
        </div>`;
      toast(res.message, "ok");
      recordPortalTask(prefix === "dr" ? "Video Drama" : "Hài Thú Nhân Hóa", "video",
        `${plan?.movieTitle || prefix} (Ghép tập)`, res.url);
    } catch (err) { toast(err.message, "err"); }
  }

  // Drama handlers
  $("btnDrSuggestSetup").addEventListener("click", async () => {
    const btn = $("btnDrSuggestSetup");
    btn.disabled = true;
    try {
      const res = await apiJson("/api/wizard/drama/suggest-setup", {
        method: "POST",
        body: JSON.stringify({ title: $("drTitle").value.trim() })
      });
      if (res.suggestion) $("drSetup").value = res.suggestion;
      toast("Đã gợi ý thiết lập Drama!", "ok");
    } catch (err) { toast(err.message, "err"); } finally { btn.disabled = false; }
  });

  $("btnDrToStep2").addEventListener("click", () => setWizardStep("dr", 2));

  $("btnDrSuggestTwists").addEventListener("click", async () => {
    const btn = $("btnDrSuggestTwists");
    btn.disabled = true;
    btn.textContent = "⏳ Đang nghĩ Twist...";
    try {
      const res = await apiJson("/api/wizard/drama/suggest-twists", {
        method: "POST",
        body: JSON.stringify({ title: $("drTitle").value.trim(), setup: $("drSetup").value.trim() })
      });
      const opts = res.options || [];
      $("drTwistOptions").innerHTML = opts.map((o, idx) => `
        <div class="char-card" style="cursor:pointer;" onclick="window.__pickDrTwist(${idx})">
          <strong>${o.title || "Hướng " + (idx + 1)}</strong>
          <div style="font-size:12px;">${o.summary || ""}</div>
          <div class="muted" style="font-size:12px;">Chốt: ${o.hook || ""}</div>
        </div>`).join("");
      window.__drTwistOpts = opts;
      toast("Đã gợi ý 4 hướng Twist!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ AI đề xuất 4 Hướng Twist";
    }
  });

  window.__pickDrTwist = (idx) => {
    const o = (window.__drTwistOpts || [])[idx];
    if (!o) return;
    $("drSelectedTwist").value = `${o.title}: ${o.summary} (Kết: ${o.hook})`;
  };

  function renderDramaCharsBox() {
    $("drCharsBox").innerHTML = (dramaPlan?.characters || []).map((ch, idx) => `
      <div class="char-card">
        ${ch.imageUrl ? `<img src="${ch.imageUrl}" alt="${ch.name}" style="cursor:pointer;" onclick="window.__openCharDetail('${(ch.name || "").replace(/'/g, "\\'")}','${(ch.tag || "").replace(/'/g, "\\'")}','Drama','${(ch.description || "").replace(/'/g, "\\'").replace(/\n/g, " ")}','${ch.imageUrl}')" />` : ""}
        <strong>${ch.name} <span class="badge badge-java">${ch.tag}</span></strong>
        <div class="btn-group">
          <button class="btn btn-secondary btn-sm" onclick="window.__regenDramaCharImg(${idx})">🎨 Đổi ảnh AI</button>
          ${!ch.fromVault ? `<button class="btn btn-ghost btn-sm" onclick="window.__saveDramaCharToVault(${idx})">💾 Lưu Kho</button>` : `<span class="badge badge-ok">Trong Kho</span>`}
        </div>
      </div>`).join("");
  }

  window.__regenDramaCharImg = async (idx) => {
    const ch = dramaPlan?.characters?.[idx];
    if (!ch) return;
    toast(`Đang tạo ảnh mới cho ${ch.name}...`, "info");
    try {
      const res = await apiJson("/api/characters/generate-image", {
        method: "POST",
        body: JSON.stringify({
          name: ch.name,
          category: ch.category || "Nhân vật",
          description: ch.description || ch.name
        })
      });
      if (res.imageData) {
        ch.imageUrl = res.imageData;
        renderDramaCharsBox();
        saveDramaState();
        toast(`Đã đổi ảnh mới cho ${ch.name}!`, "ok");
      }
    } catch (err) { toast(err.message, "err"); }
  };

  window.__saveDramaCharToVault = async (idx) => {
    const ch = dramaPlan?.characters?.[idx];
    if (!ch) return;
    try {
      await apiJson("/api/characters", {
        method: "POST",
        body: JSON.stringify({
          name: ch.name,
          tag: ch.tag,
          category: ch.category || "Nhân vật",
          group: "Drama",
          description: ch.description || "",
          imageData: (ch.imageUrl || "").startsWith("data:") ? ch.imageUrl : undefined,
          imageUrl: (ch.imageUrl || "").startsWith("data:") ? "" : (ch.imageUrl || "")
        })
      });
      ch.fromVault = true;
      renderDramaCharsBox();
      loadCharacters().then(renderDramaTagPicker);
      toast(`Đã lưu ${ch.name} vào Kho Nhân Vật!`, "ok");
    } catch (err) { toast(err.message, "err"); }
  };

  function saveDramaState() {
    saveWorkspaceState({
      drama: {
        title: $("drTitle").value,
        setup: $("drSetup").value,
        twist: $("drSelectedTwist").value,
        aspect: $("drAspect").value,
        duration: $("drDuration").value,
        selectedTags: Array.from(selectedDrTags),
        plan: dramaPlan
      }
    });
  }

  function saveAnimalState() {
    saveWorkspaceState({
      animalComedy: {
        species: $("acSpecies").value,
        role: $("acRole").value,
        trait: $("acTrait").value,
        animalDesc: $("acAnimalDesc").value,
        setting: $("acSetting").value,
        comedy: $("acSelectedComedy").value,
        aspect: $("acAspect").value,
        duration: $("acDuration").value,
        selectedTags: Array.from(selectedAcTags),
        forgedAnimal,
        plan: animalPlan
      }
    });
  }

  $("btnDrAddChar").addEventListener("click", () => {
    resetCharacterForm();
    $("chrCategory").value = "Nhân vật";
    $("chrGroup").value = "Drama";
    switchTab("characters");
    toast("Hãy nhập nhân vật Drama và bấm Lưu vào Kho!", "info");
  });

  $("btnAcAddChar").addEventListener("click", async () => {
    const species = $("acSpecies").value.trim();
    const role = $("acRole").value.trim();
    const trait = $("acTrait").value.trim();
    const name = `${species} ${role}`.trim() || "Thú nhân hóa";
    const desc = $("acAnimalDesc").value.trim() || `${species}, vai trò ${role}, tính cách: ${trait}`;
    const btn = $("btnAcAddChar");
    btn.disabled = true;
    btn.textContent = "⏳ Đang lưu...";
    try {
      const res = await apiJson("/api/characters", {
        method: "POST",
        body: JSON.stringify({
          name,
          category: "Động vật",
          group: "Thú hóa",
          description: desc,
          imageData: forgedAnimal.imageData || undefined,
          autoGenerateImage: !forgedAnimal.imageData
        })
      });
      if (res.character?.tag) {
        selectedAcTags.add(res.character.tag);
      }
      await loadCharacters();
      renderAnimalTagPicker();
      saveAnimalState();
      toast(`Đã lưu "${name}" (${res.character?.tag || ""}) vào Kho Nhân Vật (Động vật · Thú hóa)!`, "ok");
    } catch (err) {
      toast("Lỗi lưu nhân vật: " + err.message, "err");
    } finally {
      btn.disabled = false;
      btn.textContent = "+ Thêm nhân vật (Động vật · Thú hóa)";
    }
  });

  $("btnDrToStep3").addEventListener("click", async () => {
    const btn = $("btnDrToStep3");
    btn.disabled = true;
    btn.textContent = "⏳ Đang tạo kịch bản & ảnh Drama...";
    try {
      const res = await apiJson("/api/script-video/plan", {
        method: "POST",
        body: JSON.stringify({
          movieTitle: $("drTitle").value.trim() || "Phim Drama ngắn",
          genre: "Drama / Kịch tính (có cú Twist)",
          episodeCount: 1,
          episodeDuration: $("drDuration").value,
          aspectRatio: $("drAspect").value,
          message: $("drSetup").value.trim() + "\nHướng Twist: " + $("drSelectedTwist").value.trim(),
          selectedTags: Array.from(selectedDrTags),
          autoGenerateMissingImages: true
        })
      });
      dramaPlan = res.plan;
      renderDramaCharsBox();
      renderWizardScenes(dramaPlan, "drScenesBox", "dr");
      setWizardStep("dr", 3);
      saveDramaState();
      toast("Đã xong kịch bản Drama! Bạn có thể bấm Tạo Video.", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ Tạo Kịch Bản 6 Cảnh & Sang Bước 3";
    }
  });

  $("btnDrRenderAll").addEventListener("click", async () => {
    startProgress("drama", "Đang dựng toàn bộ các cảnh Drama...", 10);
    try { await wizRenderAll("dr"); finishProgress("drama", true, "Đã dựng xong các cảnh Drama!"); }
    catch (err) { finishProgress("drama", false, "Lỗi: " + err.message); }
  });
  $("btnDrSrt").addEventListener("click", () => wizDownloadSrt("dr"));
  $("btnDrMerge").addEventListener("click", async () => {
    startProgress("drama", "Đang ghép tập Drama bằng ffmpeg...", 25);
    try { await wizMerge("dr", "drMergedBox"); finishProgress("drama", true, "Đã ghép xong tập Drama!"); }
    catch (err) { finishProgress("drama", false, "Lỗi: " + err.message); }
  });

  // Animal Comedy handlers
  $("btnAcRandom").addEventListener("click", async () => {
    const btn = $("btnAcRandom");
    btn.disabled = true;
    btn.textContent = "⏳ Đang random...";
    try {
      const res = await apiJson("/api/wizard/animal/random", { method: "POST", body: "{}" });
      if (res.species) $("acSpecies").value = res.species;
      if (res.role) $("acRole").value = res.role;
      if (res.trait) $("acTrait").value = res.trait;
      toast(`Đã random thú: ${res.species} (${res.role})!`, "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "🎲 Random (AI)";
    }
  });

  $("btnAcForge").addEventListener("click", async () => {
    const btn = $("btnAcForge");
    btn.disabled = true;
    btn.textContent = "⏳ Đang đúc thú & tạo ảnh...";
    try {
      const res = await apiJson("/api/wizard/animal/forge", {
        method: "POST",
        body: JSON.stringify({
          species: $("acSpecies").value.trim(),
          role: $("acRole").value.trim(),
          trait: $("acTrait").value.trim()
        })
      });
      forgedAnimal = {
        name: res.name || $("acSpecies").value.trim(),
        description: res.description || "",
        imageData: res.imageData || ""
      };
      $("acAnimalDesc").value = forgedAnimal.description;
      if (forgedAnimal.imageData) {
        $("acAnimalImg").src = forgedAnimal.imageData;
        $("acAnimalImg").classList.remove("hidden");
      }
      $("btnAcSaveVault").classList.remove("hidden");
      toast("Đã đúc xong Thú Nhân Hóa!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ AI Đúc Thú & Tạo Ảnh";
    }
  });

  $("btnAcSaveVault").addEventListener("click", async () => {
    try {
      await apiJson("/api/characters", {
        method: "POST",
        body: JSON.stringify({
          name: forgedAnimal.name || $("acSpecies").value.trim(),
          category: "Động vật",
          group: "Thú hóa",
          description: $("acAnimalDesc").value.trim(),
          imageData: forgedAnimal.imageData || undefined
        })
      });
      toast("Đã lưu vào Kho Nhân Vật (Phân loại: Động vật · Nhóm: Thú hóa)!", "ok");
      loadCharacters().then(renderAnimalTagPicker);
    } catch (err) { toast(err.message, "err"); }
  });

  $("btnAcToStep2").addEventListener("click", () => {
    saveAnimalState();
    setWizardStep("ac", 2);
  });

  function collectAnimalCharactersText() {
    const parts = [];
    for (const tag of selectedAcTags) {
      const ch = vaultCharacters.find((x) => x.tag === tag);
      if (ch) parts.push(`- ${ch.tag} (${ch.name}): ${ch.description}`);
    }
    const forged = $("acAnimalDesc").value.trim();
    if (forged) {
      parts.push(`- Nhân vật đúc mới (${$("acSpecies").value} - ${$("acRole").value}): ${forged}`);
    }
    if (parts.length === 0) {
      parts.push(`- ${$("acSpecies").value} (${$("acRole").value}, ${$("acTrait").value})`);
    }
    return parts.join("\n");
  }

  $("btnAcSuggestComedy").addEventListener("click", async () => {
    const btn = $("btnAcSuggestComedy");
    btn.disabled = true;
    btn.textContent = "⏳ Đang nghĩ tình huống & bối cảnh...";
    try {
      const res = await apiJson("/api/wizard/animal/suggest-comedy", {
        method: "POST",
        body: JSON.stringify({
          animalDesc: collectAnimalCharactersText(),
          setting: $("acSetting").value.trim()
        })
      });
      if (res.suggestedSetting) {
        $("acSetting").value = res.suggestedSetting;
      }
      const opts = res.options || [];
      $("acComedyOptions").innerHTML = opts.map((o, idx) => `
        <div class="char-card" style="cursor:pointer;" onclick="window.__pickAcComedy(${idx})">
          <strong>${o.title || "Hướng hài " + (idx + 1)}</strong>
          <div style="font-size:12px;">${o.summary || ""}</div>
          <div class="muted" style="font-size:12px;">Chốt hài: ${o.hook || ""}</div>
        </div>`).join("");
      window.__acComedyOpts = opts;
      saveAnimalState();
      toast("Đã tạo bối cảnh & 4 hướng hài từ các nhân vật Bước 1!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ AI đề xuất 4 Hướng Hài";
    }
  });

  window.__pickAcComedy = (idx) => {
    const o = (window.__acComedyOpts || [])[idx];
    if (!o) return;
    $("acSelectedComedy").value = `${o.title}: ${o.summary} (Chốt: ${o.hook})`;
  };

  $("btnAcToStep3").addEventListener("click", async () => {
    const btn = $("btnAcToStep3");
    btn.disabled = true;
    btn.textContent = "⏳ Đang dựng kịch bản Hài Thú...";
    try {
      const res = await apiJson("/api/script-video/plan", {
        method: "POST",
        body: JSON.stringify({
          movieTitle: `${$("acSpecies").value.trim()} ${$("acRole").value.trim()}`,
          genre: "Hoạt hình 3D Hài Thú Nhân Hóa",
          episodeCount: 1,
          episodeDuration: $("acDuration").value,
          aspectRatio: $("acAspect").value,
          message: `Bối cảnh: ${$("acSetting").value.trim()}\nHướng hài: ${$("acSelectedComedy").value.trim()}`,
          selectedTags: Array.from(selectedAcTags),
          customCharacters: $("acAnimalDesc").value.trim(),
          consistencyGuide: $("acAnimalDesc").value.trim(),
          autoGenerateMissingImages: !forgedAnimal.imageData
        })
      });
      animalPlan = res.plan;
      renderWizardScenes(animalPlan, "acScenesBox", "ac");
      setWizardStep("ac", 3);
      saveAnimalState();
      toast("Đã dựng xong kịch bản Hài Thú Nhân Hóa!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ Dựng Kịch Bản & Sang Bước 3";
    }
  });

  $("btnAcRenderAll").addEventListener("click", async () => {
    startProgress("ac", "Đang dựng các cảnh Hài Thú Nhân Hóa...", 10);
    try { await wizRenderAll("ac"); finishProgress("ac", true, "Đã dựng xong các cảnh Hài Thú!"); }
    catch (err) { finishProgress("ac", false, "Lỗi: " + err.message); }
  });
  $("btnAcSrt").addEventListener("click", () => wizDownloadSrt("ac"));
  $("btnAcMerge").addEventListener("click", async () => {
    startProgress("ac", "Đang ghép phim Hài Thú bằng ffmpeg...", 25);
    try { await wizMerge("ac", "acMergedBox"); finishProgress("ac", true, "Đã ghép xong phim Hài Thú!"); }
    catch (err) { finishProgress("ac", false, "Lỗi: " + err.message); }
  });

  // --- 5. Giọng nói TTS ---
  $("ttsSpeed").addEventListener("input", (e) => {
    $("ttsSpeedVal").textContent = e.target.value;
  });

  async function loadVoices() {
    try {
      const q = $("voiceSearch").value.trim();
      const gender = $("voiceGender").value;
      const params = new URLSearchParams();
      if (q) params.set("q", q);
      if (gender) params.set("gender", gender);
      const res = await apiJson(`/api/voices?${params.toString()}`);
      state.voices = res.voices || res.data || (Array.isArray(res) ? res : []);
      renderVoices();
    } catch (err) {
      $("voiceList").innerHTML = `<div class="empty-state">Không tải được giọng đọc: ${err.message}</div>`;
    }
  }

  function renderVoices() {
    const q = $("voiceSearch").value.trim().toLowerCase();
    const g = $("voiceGender").value.toLowerCase();
    const filtered = state.voices.filter((v) => {
      const text = `${v.name || ""} ${v.id || v.voice_id || ""} ${v.language || ""} ${v.language_group || ""}`.toLowerCase();
      const matchQ = !q || text.includes(q);
      const matchG = !g || (v.gender || "").toLowerCase() === g;
      return matchQ && matchG;
    }).slice(0, 80);

    if (!filtered.length) {
      $("voiceList").innerHTML = `<div class="empty-state">Không tìm thấy giọng đọc phù hợp.</div>`;
      return;
    }

    const selected = $("ttsVoiceId").value;
    $("voiceList").innerHTML = filtered.map((v) => {
      const id = v.voice_id || v.id || v.name;
      return `
        <div class="voice-card ${selected === id ? "selected" : ""}" data-voice-id="${id}">
          <div>
            <strong>${v.name || id}</strong>
            <div class="muted">${v.language_group || v.language || ""} · ${v.gender || ""}</div>
          </div>
          <button class="btn btn-ghost btn-sm btn-preview-voice" data-voice-id="${id}" type="button">▶ Nghe thử</button>
        </div>`;
    }).join("");

    $("voiceList").querySelectorAll(".voice-card").forEach((card) => {
      card.addEventListener("click", (ev) => {
        if (ev.target.classList.contains("btn-preview-voice")) return;
        $("ttsVoiceId").value = card.dataset.voiceId;
        renderVoices();
      });
    });

    $("voiceList").querySelectorAll(".btn-preview-voice").forEach((btn) => {
      btn.addEventListener("click", () => {
        const vid = encodeURIComponent(btn.dataset.voiceId);
        const audio = new Audio(`/api/voices/${vid}/preview`);
        audio.play().catch((err) => toast("Không phát được mẫu giọng: " + err.message, "err"));
      });
    });
  }

  $("btnReloadVoices").addEventListener("click", loadVoices);
  $("voiceSearch").addEventListener("input", renderVoices);
  $("voiceGender").addEventListener("change", renderVoices);

  $("ttsForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = $("ttsSubmitBtn");
    btn.disabled = true;
    startProgress("tts", "Đang tổng hợp giọng nói AI...", 15);
    try {
      const format = $("ttsFormat").value;
      const res = await fetch("/api/audio/speech", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          model: "muse-tts",
          voice: $("ttsVoiceId").value.trim(),
          input: $("ttsInput").value.trim(),
          instructions: $("ttsInstructions").value.trim() || undefined,
          speed: parseFloat($("ttsSpeed").value),
          response_format: format
        })
      });
      if (!res.ok) {
        throw new Error(await res.text());
      }
      const blob = await res.blob();
      const objUrl = URL.createObjectURL(blob);
      $("ttsAudioPlayer").src = objUrl;
      $("ttsDownloadLink").href = objUrl;
      $("ttsDownloadLink").download = `giong-noi.${format}`;
      $("ttsResultBox").classList.remove("hidden");
      $("ttsAudioPlayer").play().catch(() => {});
      finishProgress("tts", true, "Đã tạo giọng nói xong!");
      toast("Đã tạo giọng nói thành công!", "ok");
      saveWorkspaceState({
        tts: {
          input: $("ttsInput").value.trim(),
          voiceId: $("ttsVoiceId").value.trim(),
          instructions: $("ttsInstructions").value.trim(),
          speed: $("ttsSpeed").value,
          format
        }
      });
      recordPortalTask("Giọng nói TTS", "audio", $("ttsInput").value.trim(), "");
    } catch (err) {
      finishProgress("tts", false, "Lỗi: " + err.message);
      toast("Lỗi tạo giọng nói: " + err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  // --- 6. Tài khoản & Proxy ---
  let cachedProxiesList = [];
  let cachedAccountsList = [];
  let cachedAccountsOffline = false;
  let accFilterMode = "all";
  let accSearchQuery = "";
  let accSortMode = "default";
  let accExpanded = false;
  const selectedAccountIds = new Set();

  function escAccHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }
  function escapeHtml(str) {
    return escAccHtml(str);
  }

  function formatRuntimeTs(sec) {
    if (!sec || Number(sec) <= 0) return "";
    const d = new Date(Number(sec) * 1000);
    return d.toLocaleTimeString("vi-VN", { hour: "2-digit", minute: "2-digit", second: "2-digit" });
  }

  function refreshAllAccountDependents() {
    loadAccounts();
    loadProxies();
    if (typeof loadImageSelectors === "function") loadImageSelectors();
    loadVideoSelectors();
    loadScriptVideoSelectors();
    if (typeof loadProxyShield === "function") loadProxyShield(false);
    refreshSystemAndDashboard();
  }

  function getAccountRoleType(a) {
    const models = Array.isArray(a?.supported_models) ? a.supported_models : ["chat", "image", "video", "speech"];
    const hasVideo = models.includes("video");
    const hasCreative = models.includes("chat") || models.includes("image");
    if (hasVideo && hasCreative) return "all";
    if (hasVideo) return "video";
    if (hasCreative) return "creative";
    return "all";
  }

  function isVideoAccount(a) {
    if (!Array.isArray(a?.supported_models)) return true;
    return a.supported_models.includes("video");
  }

  function parseNumericPct(val) {
    if (val === null || val === undefined || val === "" || val === "--") return -1;
    const n = Number(val);
    return Number.isFinite(n) ? Math.max(0, Math.min(100, n)) : -1;
  }

  function classifyAccount(a) {
    const isEnabled = a.enabled !== false;
    const healthy = isEnabled && a.status === "healthy";
    const issue = isEnabled && a.status !== "healthy";
    const paused = !isEnabled;
    const noProxy = !a.proxy_id;
    return { isEnabled, healthy, issue, paused, noProxy };
  }

  function getFilteredSortedAccounts() {
    const q = accSearchQuery.trim().toLowerCase();
    const proxyMap = new Map(cachedProxiesList.map((p) => [p.id, p]));
    const filtered = (cachedAccountsList || []).filter((a) => {
      const c = classifyAccount(a);
      if (accFilterMode === "healthy" && !c.healthy) return false;
      if (accFilterMode === "issue" && !c.issue) return false;
      if (accFilterMode === "paused" && !c.paused) return false;
      if (accFilterMode === "no_proxy" && !c.noProxy) return false;
      if (q) {
        const prx = proxyMap.get(a.proxy_id);
        const hay = [
          a.label, a.name, a.id, a.status, a.last_error, a.cookies_masked,
          prx?.proxy_masked, prx?.ip, prx?.country
        ].filter(Boolean).join(" ").toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });
    if (accSortMode === "issues_first") {
      filtered.sort((a, b) => {
        const ca = classifyAccount(a);
        const cb = classifyAccount(b);
        const rank = (c) => (c.issue ? 0 : (c.paused ? 1 : 2));
        if (rank(ca) !== rank(cb)) return rank(ca) - rank(cb);
        return String(a.label || a.id).localeCompare(String(b.label || b.id));
      });
    } else if (accSortMode === "quota_desc") {
      filtered.sort((a, b) => parseNumericPct(b.quota?.weekly_pct ?? b.weekly_pct) - parseNumericPct(a.quota?.weekly_pct ?? a.weekly_pct));
    } else if (accSortMode === "quota_asc") {
      filtered.sort((a, b) => {
        const pa = parseNumericPct(a.quota?.weekly_pct ?? a.weekly_pct);
        const pb = parseNumericPct(b.quota?.weekly_pct ?? b.weekly_pct);
        return (pa < 0 ? 999 : pa) - (pb < 0 ? 999 : pb);
      });
    } else if (accSortMode === "name_asc") {
      filtered.sort((a, b) => String(a.label || a.name || a.id).localeCompare(String(b.label || b.name || b.id)));
    }
    return filtered;
  }

  function updateAccountsBulkBar(visibleList) {
    const validIds = new Set((cachedAccountsList || []).map((a) => a.id));
    for (const id of [...selectedAccountIds]) {
      if (!validIds.has(id)) selectedAccountIds.delete(id);
    }
    const bar = $("accBulkBar");
    const cnt = $("accBulkCount");
    const selAll = $("accSelectAll");
    if (bar) bar.classList.toggle("hidden", selectedAccountIds.size === 0);
    if (cnt) cnt.textContent = `Đã chọn ${selectedAccountIds.size} tài khoản`;
    if (selAll) {
      const vis = visibleList || getFilteredSortedAccounts();
      selAll.checked = vis.length > 0 && vis.every((a) => selectedAccountIds.has(a.id));
      selAll.indeterminate = vis.some((a) => selectedAccountIds.has(a.id)) && !selAll.checked;
    }
  }

  function renderQuotaBarRow(shortLbl, rawPct, tipLabel) {
    const pct = parseNumericPct(rawPct);
    const width = pct >= 0 ? pct : 0;
    const cls = pct < 0 ? "" : (pct <= 15 ? "q-low" : (pct <= 40 ? "q-warn" : ""));
    const txt = pct >= 0 ? `${Math.round(pct)}%` : "--";
    return `
      <div class="acc-q-row" title="${tipLabel}: ${txt}">
        <span class="acc-q-lbl">${shortLbl}</span>
        <div class="acc-q-bar"><div class="acc-q-fill ${cls}" style="width:${width}%;"></div></div>
        <span class="acc-q-val">${txt}</span>
      </div>`;
  }

  function renderAccountsTable() {
    const all = cachedAccountsList || [];
    let cHealthy = 0, cIssue = 0, cPaused = 0, cNoProxy = 0;
    let qSum = 0, qCnt = 0;
    for (const a of all) {
      const c = classifyAccount(a);
      if (c.healthy) cHealthy++;
      if (c.issue) cIssue++;
      if (c.paused) cPaused++;
      if (c.noProxy) cNoProxy++;
      const wp = parseNumericPct(a.quota?.weekly_pct ?? a.weekly_pct);
      if (wp >= 0 && c.isEnabled) { qSum += wp; qCnt++; }
    }
    const avgQ = qCnt > 0 ? `${Math.round(qSum / qCnt)}%` : "--";
    if ($("accKpiStrip")) {
      $("accKpiStrip").innerHTML = `
        <span class="acc-kpi-chip">Tổng <strong>${all.length}</strong></span>
        <span class="acc-kpi-chip">Khỏe <strong style="color:var(--success);">${cHealthy}</strong></span>
        ${cIssue ? `<span class="acc-kpi-chip">Lỗi <strong style="color:var(--warn);">${cIssue}</strong></span>` : ""}
        <span class="acc-kpi-chip">Quota TB <strong>${avgQ}</strong></span>`;
    }
    const cntMap = { all: all.length, healthy: cHealthy, issue: cIssue, paused: cPaused, no_proxy: cNoProxy };
    document.querySelectorAll("#accFilterPills [data-cnt]").forEach((el) => {
      el.textContent = String(cntMap[el.dataset.cnt] ?? 0);
    });
    document.querySelectorAll("#accFilterPills [data-acc-filter]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.accFilter === accFilterMode);
    });

    const visible = getFilteredSortedAccounts();
    updateAccountsBulkBar(visible);

    if (!all.length) {
      $("accountsTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">Chưa có tài khoản Muse nào.</td></tr>`;
      return;
    }
    if (!visible.length) {
      $("accountsTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">Không có tài khoản khớp bộ lọc hiện tại.</td></tr>`;
      return;
    }

    const proxyOptionsHtml = (selectedPid) => {
      const base = `<option value="__AUTO__">⚡ Tự động (tốt nhất)</option>`;
      return base + cachedProxiesList.filter((p) => p.enabled !== false).map((p) => {
        const shieldDot = p.shield_scanned ? (p.shield_passed ? "🟢" : "🔴") : (p.status === "alive" ? "🟡" : "⚫");
        const shortAddr = String(p.proxy_masked || p.id).replace(/^https?:\/\/(\*\*\*:\*\*\*@)?/i, "");
        return `<option value="${escAccHtml(p.id)}" ${selectedPid === p.id ? "selected" : ""}>${shieldDot} ${escAccHtml(shortAddr)} (${p.latency_ms || "--"}ms)</option>`;
      }).join("");
    };

    $("accountsTableBody").innerHTML = visible.map((a) => {
      const weeklyPct = a.quota?.weekly_pct ?? a.weekly_pct ?? "--";
      const extraPct = a.quota?.extra_pct ?? a.extra_pct ?? "--";
      const isEnabled = a.enabled !== false;
      const roleType = getAccountRoleType(a);
      const kaTime = formatRuntimeTs(a.last_keepalive_at);
      const cookieMeta = a.cookies_masked || (a.cookie_count ? `${a.cookie_count} cookies` : "Chưa có cookie");
      const statusCls = !isEnabled ? "badge-err" : (a.status === "healthy" ? "badge-ok" : "badge-warn");
      const statusTxt = !isEnabled ? "Ngừng" : (a.status === "pending_sync" ? "Chờ sync" : (a.status === "healthy" ? "Khỏe" : (a.status || "lỗi")));
      const dotCls = !isEnabled ? "dot-err" : (a.status === "healthy" ? "dot-ok" : "dot-warn");
      const checked = selectedAccountIds.has(a.id) ? "checked" : "";
      const errTip = a.last_error ? escAccHtml(a.last_error) : "";
      return `
      <tr style="${isEnabled ? "" : "opacity:0.62;"}">
        <td style="text-align:center;">
          <input type="checkbox" ${checked} onchange="window.__toggleSelectAccount('${escAccHtml(a.id)}', this.checked)" />
        </td>
        <td>
          <div class="acc-name-cell">
            <div class="acc-name-row">
              <span class="dot ${dotCls}"></span>
              <span class="acc-name-text" title="${escAccHtml(a.label || a.name || a.id)}">${escAccHtml(a.label || a.name || "TK #" + a.id)}</span>
            </div>
            <div class="acc-sub-meta" title="${escAccHtml(cookieMeta)}${kaTime ? " · KeepAlive " + kaTime : ""}">🍪 ${escAccHtml(cookieMeta)}${kaTime ? " · " + kaTime : ""}${cachedAccountsOffline ? " · 💾" : ""}</div>
          </div>
        </td>
        <td>
          <div class="acc-role-status">
            <select class="acc-mini-select" style="width:116px !important;" onchange="window.__changeAccountRole('${escAccHtml(a.id)}', this.value)" title="Phân quyền chạy model">
              <option value="all" ${roleType === "all" ? "selected" : ""}>🌟 Đa năng</option>
              <option value="video" ${roleType === "video" ? "selected" : ""}>🎬 Video</option>
              <option value="creative" ${roleType === "creative" ? "selected" : ""}>🎨 Ảnh/Chat</option>
            </select>
            <span class="badge ${statusCls}" ${errTip ? `title="${errTip}"` : ""}>${statusTxt}</span>
            ${errTip ? `<span title="${errTip}" style="cursor:help;color:var(--warn);font-size:12px;">⚠</span>` : ""}
          </div>
        </td>
        <td>
          <div class="acc-quota-stack">
            ${renderQuotaBarRow("T", weeklyPct, "Quota tuần")}
            ${renderQuotaBarRow("P", extraPct, "Token phụ")}
          </div>
        </td>
        <td>
          <select class="acc-mini-select" style="width:170px !important;" onchange="window.__assignAccountProxy('${escAccHtml(a.id)}', this.value)" title="Chọn Proxy cho tài khoản">
            ${!a.proxy_id ? `<option value="" selected>⚡ Chưa gắn (tự chọn)</option>` : ""}
            ${proxyOptionsHtml(a.proxy_id)}
          </select>
        </td>
        <td>
          <div class="acc-icon-actions">
            <button class="btn btn-ghost acc-ico-btn" type="button" onclick="window.__openAccountBrowser('${escAccHtml(a.id)}', '${escAccHtml(a.proxy_id || "")}', this)" title="Mở Chrome Muse kèm Proxy Shield 4 lớp">🌐</button>
            <button class="btn btn-secondary acc-ico-btn" type="button" onclick="window.__openEditAccount('${escAccHtml(a.id)}')" title="Sửa Cookie Header & tên">🍪</button>
            <button class="btn btn-ghost acc-ico-btn" type="button" onclick="window.__accAction('${escAccHtml(a.id)}', 'test', this)" title="Kiểm tra tài khoản">⚡</button>
            <button class="btn btn-ghost acc-ico-btn" type="button" onclick="window.__accAction('${escAccHtml(a.id)}', 'keepalive', this)" title="Chạy KeepAlive">💓</button>
            <button class="btn ${isEnabled ? "btn-ghost" : "btn-primary"} acc-ico-btn" type="button" onclick="window.__toggleAccountEnabled('${escAccHtml(a.id)}', ${!isEnabled}, this)" title="${isEnabled ? "Tạm ngừng tài khoản" : "Kích hoạt lại tài khoản"}">${isEnabled ? "⏸" : "▶"}</button>
            <button class="btn btn-danger acc-ico-btn" type="button" onclick="window.__deleteAcc('${escAccHtml(a.id)}', this)" title="Xóa tài khoản">🗑</button>
          </div>
        </td>
      </tr>`;
    }).join("");
  }

  async function loadAccounts() {
    try {
      const [data, prxData] = await Promise.all([
        apiJson("/api/admin/accounts"),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] }))
      ]);
      cachedProxiesList = prxData.proxies || [];
      const accProxySel = $("accProxyId");
      if (accProxySel) {
        const prev = accProxySel.value;
        const activePrx = cachedProxiesList.filter((p) => p.enabled !== false);
        accProxySel.innerHTML = `<option value="">Tự động (dùng Proxy xịn nhất)</option>` +
          activePrx.map((p) => `<option value="${escAccHtml(p.id)}">${escAccHtml(p.proxy_masked)} (${p.latency_ms || "--"} ms · ${escAccHtml(p.status)})</option>`).join("");
        accProxySel.value = activePrx.some((p) => p.id === prev) ? prev : "";
      }

      cachedAccountsList = data.accounts || (Array.isArray(data) ? data : []);
      cachedAccountsOffline = !!data.offlineCache;
      renderAccountsTable();
    } catch (err) {
      $("accountsTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">${escAccHtml(err.message)}</td></tr>`;
    }
  }

  window.__toggleSelectAccount = (accId, isChecked) => {
    if (isChecked) selectedAccountIds.add(accId);
    else selectedAccountIds.delete(accId);
    updateAccountsBulkBar();
  };

  window.__openAccountBrowser = async (accountId, proxyId, btn) => {
    if (btn) btn.disabled = true;
    try {
      const basePort = parseInt($("vidBrowserPort")?.value?.trim() || "9222", 10) || 9222;
      const idx = Math.max(0, cachedAccountsList.findIndex((a) => a.id === accountId));
      const port = basePort + (idx % 40);
      const res = await launchMuseBrowserWithGatekeeper({ port, url: "https://muse.ai", accountId, proxyId });
      if (res && !res.cancelled) {
        toast(res.message || `Đã mở Chrome Muse (Port ${port})!`, "ok");
        loadProxyShield(false);
      }
    } catch (err) {
      toast("Không mở được Browser: " + err.message, "err");
    } finally {
      if (btn && btn.isConnected) btn.disabled = false;
    }
  };

  document.querySelectorAll("#accFilterPills [data-acc-filter]").forEach((btn) => {
    btn.addEventListener("click", () => {
      accFilterMode = btn.dataset.accFilter || "all";
      renderAccountsTable();
    });
  });
  if ($("accSearchInput")) {
    $("accSearchInput").addEventListener("input", (e) => {
      accSearchQuery = e.target.value || "";
      renderAccountsTable();
    });
  }
  if ($("accSortSelect")) {
    $("accSortSelect").addEventListener("change", (e) => {
      accSortMode = e.target.value || "default";
      renderAccountsTable();
    });
  }
  if ($("accSelectAll")) {
    $("accSelectAll").addEventListener("change", (e) => {
      const visible = getFilteredSortedAccounts();
      if (e.target.checked) visible.forEach((a) => selectedAccountIds.add(a.id));
      else visible.forEach((a) => selectedAccountIds.delete(a.id));
      renderAccountsTable();
    });
  }
  if ($("btnAccToggleExpand")) {
    $("btnAccToggleExpand").addEventListener("click", () => {
      accExpanded = !accExpanded;
      $("accTableScroll")?.classList.toggle("is-expanded", accExpanded);
      $("btnAccToggleExpand").textContent = accExpanded ? "↕ Thu gọn" : "↕ Mở rộng";
    });
  }

  async function runBulkAccountOp(label, fn) {
    const ids = [...selectedAccountIds];
    if (!ids.length) return;
    let ok = 0, fail = 0;
    await Promise.all(ids.map(async (id) => {
      try { await fn(id); ok++; } catch { fail++; }
    }));
    toast(`${label}: ${ok} thành công${fail ? `, ${fail} lỗi` : ""}.`, fail ? "warn" : "ok");
    selectedAccountIds.clear();
    refreshAllAccountDependents();
  }
  if ($("btnAccBulkTest")) $("btnAccBulkTest").addEventListener("click", () => runBulkAccountOp("Kiểm tra", (id) => apiJson(`/api/admin/accounts/${id}/test`, { method: "POST" })));
  if ($("btnAccBulkKeepAlive")) $("btnAccBulkKeepAlive").addEventListener("click", () => runBulkAccountOp("KeepAlive", (id) => apiJson(`/api/admin/accounts/${id}/keepalive`, { method: "POST" })));
  if ($("btnAccBulkAutoProxy")) $("btnAccBulkAutoProxy").addEventListener("click", () => runBulkAccountOp("Gắn Proxy", (id) => apiJson(`/api/admin/accounts/${id}`, { method: "PATCH", body: JSON.stringify({ autoBestProxy: true }) })));
  if ($("btnAccBulkPause")) $("btnAccBulkPause").addEventListener("click", () => runBulkAccountOp("Tạm ngừng", (id) => apiJson(`/api/admin/accounts/${id}`, { method: "PATCH", body: JSON.stringify({ enabled: false }) })));
  if ($("btnAccBulkResume")) $("btnAccBulkResume").addEventListener("click", () => runBulkAccountOp("Kích hoạt", (id) => apiJson(`/api/admin/accounts/${id}`, { method: "PATCH", body: JSON.stringify({ enabled: true }) })));
  if ($("btnAccBulkDelete")) $("btnAccBulkDelete").addEventListener("click", () => {
    if (!selectedAccountIds.size) return;
    if (!window.confirm(`Xóa ${selectedAccountIds.size} tài khoản Muse đã chọn?`)) return;
    runBulkAccountOp("Xóa tài khoản", (id) => apiJson(`/api/admin/accounts/${id}`, { method: "DELETE" }));
  });
  if ($("btnAccBulkClear")) $("btnAccBulkClear").addEventListener("click", () => {
    selectedAccountIds.clear();
    renderAccountsTable();
  });

  window.__changeAccountRole = async (accId, roleVal) => {
    if (!roleVal) return;
    const supported_models = roleVal === "video"
      ? ["video"]
      : (roleVal === "all" ? ["chat", "image", "video", "speech"] : ["chat", "image", "speech"]);
    try {
      await apiJson(`/api/admin/accounts/${accId}`, {
        method: "PATCH",
        body: JSON.stringify({ supported_models })
      });
      toast(roleVal === "video"
        ? "Đã chuyển sang loại: 🎬 Tạo Video (chỉ dùng cho tạo video)."
        : (roleVal === "all"
          ? "Đã chuyển sang loại: 🌟 Đa năng (Video + Ảnh + Chat + TTS)."
          : "Đã chuyển sang loại: 🎨 Tạo ảnh, lên ý tưởng, chat..."), "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast("Lỗi đổi loại tài khoản: " + err.message, "err");
    }
  };

  window.__toggleAccountEnabled = async (accId, nextEnabled, btn) => {
    const oldText = btn ? btn.textContent : "";
    if (btn) {
      btn.disabled = true;
      btn.textContent = btn.classList.contains("acc-ico-btn") ? "⏳" : (nextEnabled ? "⏳ Đang bật..." : "⏳ Đang ngừng...");
    }
    try {
      await apiJson(`/api/admin/accounts/${accId}`, {
        method: "PATCH",
        body: JSON.stringify({ enabled: nextEnabled })
      });
      toast(nextEnabled
        ? "Đã kích hoạt lại tài khoản & lưu runtime!"
        : "Đã tạm ngừng tài khoản & lưu runtime (chức năng khác tự tránh TK này).", "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast("Lỗi đổi trạng thái tài khoản: " + err.message, "err");
    } finally {
      if (btn && btn.isConnected) {
        btn.disabled = false;
        btn.textContent = oldText;
      }
    }
  };

  window.__assignAccountProxy = async (accId, proxyVal) => {
    if (!proxyVal) return;
    try {
      const body = proxyVal === "__AUTO__"
        ? { autoBestProxy: true }
        : { proxy_id: proxyVal };
      await apiJson(`/api/admin/accounts/${accId}`, {
        method: "PATCH",
        body: JSON.stringify(body)
      });
      toast("Đã cập nhật Proxy cho tài khoản & lưu runtime!", "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast("Lỗi gắn proxy: " + err.message, "err");
    }
  };

  window.__accAction = async (id, action, btn) => {
    const oldText = btn ? btn.textContent : "";
    if (btn) {
      btn.disabled = true;
      btn.textContent = btn.classList.contains("acc-ico-btn") ? "⏳" : (action === "test" ? "⏳ Kiểm tra..." : "⏳ KeepAlive...");
    }
    try {
      const res = await apiJson(`/api/admin/accounts/${id}/${action}`, { method: "POST" });
      if (res && res.ok === false) {
        toast(`${action === "test" ? "Kiểm tra" : "KeepAlive"} thất bại: ${res.error || res.status || "expired"}`, "err");
      } else {
        const extra = res?.vm_state ? ` · VM: ${res.vm_state}` : (res?.latency_ms ? ` · ${res.latency_ms}ms` : "");
        toast(`Đã ${action === "test" ? "kiểm tra" : "KeepAlive"} thành công (${res?.status || "healthy"}${extra})`, "ok");
      }
      refreshAllAccountDependents();
    } catch (err) {
      toast(err.message, "err");
    } finally {
      if (btn && btn.isConnected) {
        btn.disabled = false;
        btn.textContent = oldText;
      }
    }
  };

  window.__deleteAcc = async (id, btn) => {
    if (btn) btn.disabled = true;
    try {
      await apiJson(`/api/admin/accounts/${id}`, { method: "DELETE" });
      toast("Đã xóa tài khoản khỏi máy & runtime.", "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast(err.message, "err");
      if (btn) btn.disabled = false;
    }
  };

  if ($("btnAllAccountsFullRole")) {
    $("btnAllAccountsFullRole").addEventListener("click", async () => {
      const btn = $("btnAllAccountsFullRole");
      const targets = (cachedAccountsList || []).filter((a) => a.enabled !== false);
      if (!targets.length) return toast("Chưa có tài khoản Muse nào.", "err");
      const oldText = btn.textContent;
      btn.disabled = true;
      btn.textContent = `⏳ Đang bật (${targets.length})...`;
      try {
        await Promise.all(targets.map((a) => apiJson(`/api/admin/accounts/${a.id}`, {
          method: "PATCH",
          body: JSON.stringify({ supported_models: ["chat", "image", "video", "speech"] })
        })));
        toast(`Đã bật 🌟 Đa năng (Video + Ảnh + Chat + TTS) cho ${targets.length} tài khoản!`, "ok");
        refreshAllAccountDependents();
      } catch (err) {
        toast("Lỗi cập nhật phân quyền: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = oldText;
      }
    });
  }

  if ($("btnTestAllAccounts")) {
    $("btnTestAllAccounts").addEventListener("click", async () => {
      const btn = $("btnTestAllAccounts");
      const oldText = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang kiểm tra...";
      try {
        const data = await apiJson("/api/admin/accounts/test-all", { method: "POST" });
        const list = data.results || [];
        const okCnt = list.filter((x) => x.ok).length;
        toast(`Đã kiểm tra ${list.length} tài khoản (${okCnt} healthy)!`, okCnt === list.length ? "ok" : "warn");
        refreshAllAccountDependents();
      } catch (err) {
        toast("Lỗi kiểm tra hàng loạt: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = oldText;
      }
    });
  }

  if ($("btnKeepAliveAllAccounts")) {
    $("btnKeepAliveAllAccounts").addEventListener("click", async () => {
      const btn = $("btnKeepAliveAllAccounts");
      const oldText = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang KeepAlive...";
      try {
        const data = await apiJson("/api/admin/accounts/keepalive", { method: "POST" });
        const list = data.results || [];
        const okCnt = list.filter((x) => x.ok).length;
        toast(`Đã KeepAlive ${list.length} tài khoản (${okCnt} sống)!`, okCnt === list.length ? "ok" : "warn");
        refreshAllAccountDependents();
      } catch (err) {
        toast("Lỗi KeepAlive hàng loạt: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = oldText;
      }
    });
  }

  $("btnRefreshAllQuota").addEventListener("click", async () => {
    const btn = $("btnRefreshAllQuota");
    const oldText = btn.textContent;
    btn.disabled = true;
    btn.textContent = "⏳ Đang cập nhật...";
    try {
      await apiJson("/api/admin/accounts/quota", { method: "POST" });
      toast("Đã cập nhật Quota tất cả tài khoản.", "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast(err.message, "err");
    } finally {
      btn.disabled = false;
      btn.textContent = oldText;
    }
  });

  $("btnOpenAddAccount").addEventListener("click", () => $("accountModal").classList.remove("hidden"));
  $("closeAccountModal").addEventListener("click", () => $("accountModal").classList.add("hidden"));
  $("cancelAccountModal").addEventListener("click", () => $("accountModal").classList.add("hidden"));

  $("addAccountForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const submitBtn = $("addAccountForm").querySelector('button[type="submit"]');
    const oldText = submitBtn ? submitBtn.textContent : "Lưu tài khoản";
    if (submitBtn) {
      submitBtn.disabled = true;
      submitBtn.textContent = "⏳ Đang lưu & kiểm tra...";
    }
    try {
      const roleVal = $("accRoleType")?.value || "creative";
      const supported_models = roleVal === "video"
        ? ["video"]
        : (roleVal === "all" ? ["chat", "image", "video", "speech"] : ["chat", "image", "speech"]);
      const res = await apiJson("/api/admin/accounts", {
        method: "POST",
        body: JSON.stringify({
          label: $("accLabel").value.trim() || "Tài khoản Muse",
          cookies_raw: $("accCookie").value.trim(),
          proxy_id: $("accProxyId")?.value || "",
          supported_models
        })
      });
      $("accountModal").classList.add("hidden");
      $("addAccountForm").reset();
      toast(res.savedLocal
        ? "Đã lưu tài khoản vào máy (sẽ tự đồng bộ khi bật Lõi Python)!"
        : "Đã thêm & lưu tài khoản vào máy runtime thành công!", "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast("Lỗi thêm tài khoản: " + err.message, "err");
    } finally {
      if (submitBtn) {
        submitBtn.disabled = false;
        submitBtn.textContent = oldText;
      }
    }
  });

  let editAccOrigCookie = "";

  function closeEditAccountModal() {
    $("editAccountModal")?.classList.add("hidden");
    editAccOrigCookie = "";
  }

  window.__openEditAccount = async (accId) => {
    const acc = cachedAccountsList.find((x) => x.id === accId) || { id: accId };
    editAccOrigCookie = "";
    if ($("editAccId")) $("editAccId").value = accId;
    if ($("editAccLabel")) $("editAccLabel").value = acc.label || acc.name || "";
    if ($("editAccSubTitle")) $("editAccSubTitle").textContent = `ID: ${accId} · Dán Cookie Header mới từ muse.ai rồi bấm Lưu`;
    if ($("editAccCookie")) $("editAccCookie").value = "";
    if ($("editAccCookieMeta")) $("editAccCookieMeta").textContent = "⏳ Đang tải Cookie Header hiện tại...";
    $("editAccountModal")?.classList.remove("hidden");
    try {
      const res = await apiJson(`/api/admin/accounts/${encodeURIComponent(accId)}/cookies`);
      const ch = (res.cookie_header || "").trim();
      if ($("editAccId")?.value === accId) {
        editAccOrigCookie = ch;
        if ($("editAccCookie")) $("editAccCookie").value = ch;
        if ($("editAccLabel") && !($("editAccLabel").value.trim()) && res.label) {
          $("editAccLabel").value = res.label;
        }
        const pairCnt = ch ? ch.split(";").filter((s) => s.includes("=")).length : 0;
        if ($("editAccCookieMeta")) {
          $("editAccCookieMeta").textContent = ch
            ? `Đang có ${pairCnt} cookie (${res.offlineCache ? "Runtime cục bộ" : "Lõi Python"}) — dán đè chuỗi mới để thay thế.`
            : "Chưa lấy được Cookie gốc từ bộ nhớ — hãy dán Cookie Header mới từ muse.ai.";
        }
      }
    } catch (err) {
      if ($("editAccCookieMeta")) {
        $("editAccCookieMeta").textContent = "Không tải được cookie cũ (" + err.message + ") — bạn vẫn có thể dán Cookie Header mới.";
      }
    }
  };

  if ($("closeEditAccountModal")) $("closeEditAccountModal").addEventListener("click", closeEditAccountModal);
  if ($("cancelEditAccountModal")) $("cancelEditAccountModal").addEventListener("click", closeEditAccountModal);
  if ($("editAccountModal")) {
    $("editAccountModal").addEventListener("click", (e) => {
      if (e.target === $("editAccountModal")) closeEditAccountModal();
    });
  }
  if ($("btnCopyEditCookie")) {
    $("btnCopyEditCookie").addEventListener("click", async () => {
      const val = $("editAccCookie")?.value || "";
      if (!val.trim()) return toast("Chưa có Cookie Header để sao chép.", "warn");
      try {
        await navigator.clipboard.writeText(val);
        toast("Đã sao chép Cookie Header!", "ok");
      } catch (err) {
        toast("Không sao chép được: " + err.message, "err");
      }
    });
  }
  if ($("editAccountForm")) {
    $("editAccountForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const accId = $("editAccId")?.value.trim() || "";
      if (!accId) return;
      const label = $("editAccLabel")?.value.trim() || "";
      const cookiesRaw = $("editAccCookie")?.value.trim() || "";
      if (!label && !cookiesRaw) {
        return toast("Vui lòng nhập Tên gợi nhớ hoặc Cookie Header mới.", "err");
      }
      const btn = $("btnSaveEditAccount");
      const oldText = btn ? btn.textContent : "💾 Lưu Cookie Header";
      if (btn) {
        btn.disabled = true;
        btn.textContent = "⏳ Đang lưu Cookie...";
      }
      try {
        const cookieChanged = Boolean(cookiesRaw && cookiesRaw !== editAccOrigCookie);
        const body = {};
        if (label) body.label = label;
        if (cookieChanged) body.cookies_raw = cookiesRaw;
        const patchRes = await apiJson(`/api/admin/accounts/${encodeURIComponent(accId)}`, {
          method: "PATCH",
          body: JSON.stringify(body)
        });
        if (patchRes?.skipped) {
          throw new Error(patchRes.error || "Tài khoản đang trong quá trình reset");
        }
        let testMsg = "";
        let testType = "ok";
        if (cookieChanged && $("editAccTestAfter")?.checked && !patchRes?.offlineSaved) {
          if (btn) btn.textContent = "⏳ Đang kiểm tra Cookie...";
          const testRes = await apiJson(`/api/admin/accounts/${encodeURIComponent(accId)}/test`, {
            method: "POST"
          }).catch((err) => ({ ok: false, error: err.message }));
          if (testRes?.ok) {
            const vm = testRes.vm_state ? ` · VM: ${testRes.vm_state}` : "";
            testMsg = ` (Kiểm tra sống OK${vm})`;
          } else {
            testType = "warn";
            testMsg = ` (Đã lưu Cookie nhưng kiểm tra báo: ${testRes?.error || "expired"})`;
          }
        }
        closeEditAccountModal();
        toast(patchRes?.offlineSaved
          ? "Đã lưu Cookie Header mới cục bộ — sẽ đồng bộ khi bật Lõi Python!"
          : (cookieChanged ? `Đã cập nhật Cookie Header & lưu runtime${testMsg}` : "Đã cập nhật tên tài khoản!"),
        testType);
        refreshAllAccountDependents();
      } catch (err) {
        toast("Lỗi cập nhật Cookie Header: " + err.message, "err");
      } finally {
        if (btn) {
          btn.disabled = false;
          btn.textContent = oldText;
        }
      }
    });
  }

  function renderProxyShieldCell(p) {
    if (!p || !p.shield_scanned) {
      return `<span class="ps-pill" title="Chưa quét sâu RDAP / Cloudflare Edge">Chưa quét sâu</span>`;
    }
    const passed = !!p.shield_passed;
    const score = p.shield_score != null ? p.shield_score : 0;
    const reasons = Array.isArray(p.shield_reasons) ? p.shield_reasons.join(" | ") : "";
    const tip = escAccHtml(reasons || (passed ? "Đạt tiêu chuẩn Gatekeeper" : "Bị Gatekeeper chặn"));
    const ipTypeMap = { residential: "RES", mobile: "MOB", hosting: "HOST", proxy: "PROXY", unknown: "?" };
    const ipTypeTag = ipTypeMap[String(p.shield_ip_type || "").toLowerCase()] || "";
    const rdap = p.shield_rdap_country ? `<span class="ps-pill" title="ARIN/RIR RDAP: ${escAccHtml(p.shield_rdap_org || p.shield_rdap_country)}">RDAP:${escAccHtml(p.shield_rdap_country)}</span>` : "";
    const edge = p.shield_edge_country ? `<span class="ps-pill" title="Cloudflare Edge">CF:${escAccHtml(p.shield_edge_country)}</span>` : "";
    const typePill = ipTypeTag ? `<span class="ps-pill ${ipTypeTag === "PROXY" ? "ps-pill-block" : (ipTypeTag === "HOST" ? "ps-pill-warn" : "")}">${ipTypeTag}</span>` : "";
    return `
      <div class="ps-shield-cell">
        <span class="ps-pill ${passed ? "ps-pill-pass" : "ps-pill-block"}" title="${tip}">${passed ? "PASS" : "BLOCK"} ${score}</span>
        ${rdap}${edge}${typePill}
      </div>`;
  }

  async function loadProxies() {
    try {
      const data = await apiJson("/api/admin/proxies");
      const list = data.proxies || (Array.isArray(data) ? data : []);
      if (!list.length) {
        $("proxiesTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">Chưa có proxy nào.</td></tr>`;
        return;
      }
      $("proxiesTableBody").innerHTML = list.map((p) => {
        const isEnabled = p.enabled !== false;
        return `
        <tr class="${isEnabled ? "" : "proxy-row-disabled"}">
          <td>
            <code>${escAccHtml(p.proxy_masked || p.url || p.proxy_url || "")}</code>
            <span class="badge badge-ghost" style="font-size:10px;margin-left:4px;">${escAccHtml(String(p.scheme || "http").toUpperCase())}</span>
            ${!isEnabled ? `<span class="badge badge-warn" style="font-size:10px;margin-left:4px;">⏸ Đã tắt</span>` : ""}
          </td>
          <td>
            <div>${escAccHtml(p.country || "")} ${escAccHtml(p.ip || "")}</div>
            ${p.shield_city ? `<div class="muted" style="font-size:11px;">${escAccHtml(p.shield_city)}${p.shield_timezone ? " · " + escAccHtml(p.shield_timezone) : ""}</div>` : ""}
          </td>
          <td>${renderProxyShieldCell(p)}</td>
          <td>${p.latency_ms != null ? p.latency_ms + " ms" : "--"}</td>
          <td>
            <span class="badge ${!isEnabled ? "badge-ghost" : (p.status === "alive" ? "badge-ok" : "badge-err")}">${!isEnabled ? "đã tắt" : escAccHtml(p.status || "--")}</span>
            ${p.last_error ? `<div class="muted" style="max-width:220px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${escAccHtml(String(p.last_error))}">${escAccHtml(p.last_error)}</div>` : ""}
          </td>
          <td class="btn-group">
            <button class="btn ${isEnabled ? "btn-secondary" : "btn-primary"} btn-sm" type="button" onclick="window.__toggleProxy('${escAccHtml(p.id)}', ${!isEnabled}, this)" title="${isEnabled ? "Tắt proxy để không thể chọn ở mọi chức năng" : "Bật lại proxy để sử dụng"}">${isEnabled ? "⏸ Tắt" : "▶ Bật"}</button>
            <button class="btn btn-ghost btn-sm" type="button" onclick="window.__checkProxy('${escAccHtml(p.id)}', this)">Kiểm tra</button>
            <button class="btn btn-ghost btn-sm" type="button" onclick="window.__scanProxyDeep('${escAccHtml(p.id)}', this)" title="Quét sâu GeoIP + RDAP + CF Edge + Gatekeeper">🛡️ Quét sâu</button>
            <button class="btn btn-ghost btn-sm" type="button" ${!isEnabled ? "disabled title=\"Proxy đang tắt\"" : "title=\"Mở Chrome Muse với Proxy Shield 4 lớp\""} onclick="window.__launchProxyBrowser('${escAccHtml(p.id)}', this)">🌐 Browser</button>
            <button class="btn btn-danger btn-sm" type="button" onclick="window.__delProxy('${escAccHtml(p.id)}', this)">Xóa</button>
          </td>
        </tr>`;
      }).join("");
    } catch {
      // ignore
    }
  }

  window.__toggleProxy = async (id, nextEnabled, btn) => {
    const oldText = btn ? btn.textContent : "";
    if (btn) { btn.disabled = true; btn.textContent = "⏳..."; }
    try {
      const res = await apiJson(`/api/admin/proxies/${encodeURIComponent(id)}`, {
        method: "PATCH",
        body: JSON.stringify({ enabled: !!nextEnabled })
      });
      const detached = Number(res.detached_accounts || 0);
      if (nextEnabled) {
        toast("Đã bật lại proxy — có thể chọn sử dụng bình thường.", "ok");
      } else {
        toast(`Đã tắt proxy (không thể chọn ở mọi chức năng)${detached > 0 ? ` · đã gỡ khỏi ${detached} tài khoản` : ""}.`, "info");
      }
      refreshAllAccountDependents();
    } catch (err) {
      toast("Lỗi đổi trạng thái proxy: " + err.message, "err");
      if (btn && btn.isConnected) { btn.disabled = false; btn.textContent = oldText; }
    }
  };

  window.__checkProxy = async (id, btn) => {
    const oldText = btn ? btn.textContent : "";
    if (btn) { btn.disabled = true; btn.textContent = "⏳..."; }
    try {
      const res = await apiJson(`/api/admin/proxies/${id}/check`, { method: "POST" });
      toast(res.ok ? `Proxy sống (${res.proxy?.latency_ms || 0} ms)!` : `Proxy lỗi: ${res.proxy?.last_error || "dead"}`, res.ok ? "ok" : "err");
      refreshAllAccountDependents();
    } catch (err) { toast(err.message, "err"); }
    finally { if (btn && btn.isConnected) { btn.disabled = false; btn.textContent = oldText; } }
  };

  window.__delProxy = async (id, btn) => {
    if (btn) btn.disabled = true;
    try {
      await apiJson(`/api/admin/proxies/${id}`, { method: "DELETE" });
      toast("Đã xóa proxy khỏi máy & runtime.", "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast(err.message, "err");
      if (btn) btn.disabled = false;
    }
  };

  $("btnCheckAllProxies").addEventListener("click", async () => {
    const btn = $("btnCheckAllProxies");
    const oldText = btn.textContent;
    btn.disabled = true;
    btn.textContent = "⏳ Đang kiểm tra...";
    try {
      await apiJson("/api/admin/proxies/check-all", { method: "POST" });
      toast("Đã kiểm tra xong toàn bộ proxy & lưu runtime!", "ok");
      refreshAllAccountDependents();
    } catch (err) {
      toast(err.message, "err");
    } finally {
      btn.disabled = false;
      btn.textContent = oldText;
    }
  });

  $("btnOpenImportProxy").addEventListener("click", () => $("proxyModal").classList.remove("hidden"));
  $("closeProxyModal").addEventListener("click", () => $("proxyModal").classList.add("hidden"));
  $("cancelProxyModal").addEventListener("click", () => $("proxyModal").classList.add("hidden"));

  $("importProxyForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    try {
      await apiJson("/api/admin/proxies/import", {
        method: "POST",
        body: JSON.stringify({ proxies_text: $("proxyLines").value.trim() })
      });
      $("proxyModal").classList.add("hidden");
      $("importProxyForm").reset();
      toast("Đã nhập & lưu proxy vào máy runtime!", "ok");
      refreshAllAccountDependents();
    } catch (err) { toast(err.message, "err"); }
  });

  async function recordPortalTask(tabName, kind, title, mediaUrl = "", status = "completed") {
    try {
      await fetch("/api/portal-tasks", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ tabName, kind, title: String(title || "").slice(0, 140), mediaUrl, status })
      });
    } catch {}
  }

  async function loadPortalTasks() {
    try {
      const tab = $("portalTasksTabFilter")?.value || "";
      const qs = tab ? `?tab=${encodeURIComponent(tab)}` : "";
      const data = await apiJson(`/api/portal-tasks${qs}`);
      const sel = $("portalTasksTabFilter");
      if (sel && Array.isArray(data.tabs)) {
        const cur = sel.value;
        sel.innerHTML = `<option value="">Tất cả các Tab</option>` +
          data.tabs.map((t) => `<option value="${t}">${t}</option>`).join("");
        if (cur && data.tabs.includes(cur)) sel.value = cur;
      }
      const list = data.tasks || [];
      if (!list.length) {
        $("portalTasksTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">Chưa có kết quả nào được lưu.</td></tr>`;
        return;
      }
      $("portalTasksTableBody").innerHTML = list.map((t) => {
        const dt = t.createdAt ? new Date(t.createdAt).toLocaleString("vi-VN") : "--";
        let mediaHtml = `<span class="muted">--</span>`;
        if (t.mediaUrl) {
          if (t.kind === "video") {
            mediaHtml = `<a class="btn btn-secondary btn-sm" href="${t.mediaUrl}" target="_blank">🎬 Xem Video</a>`;
          } else if (t.kind === "image") {
            mediaHtml = `<a href="${t.mediaUrl}" target="_blank"><img src="${t.mediaUrl}" style="height:44px;border-radius:6px;object-fit:cover;" /></a>`;
          } else if (t.kind === "audio") {
            mediaHtml = `<audio controls src="${t.mediaUrl}" style="height:30px;max-width:180px;"></audio>`;
          } else {
            mediaHtml = `<a href="${t.mediaUrl}" target="_blank">Mở tệp</a>`;
          }
        }
        return `
          <tr>
            <td><span class="badge badge-java">${t.tabName}</span></td>
            <td>${t.kind}</td>
            <td style="max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${(t.title || "").replace(/"/g, "&quot;")}">${t.title || "--"}</td>
            <td>${mediaHtml}</td>
            <td>${dt}</td>
            <td><button class="btn btn-danger btn-sm" onclick="window.__delPortalTask('${t.id}')">Xóa</button></td>
          </tr>`;
      }).join("");
    } catch {}
  }

  window.__delPortalTask = async (id) => {
    try {
      await apiJson(`/api/portal-tasks/${id}`, { method: "DELETE" });
      loadPortalTasks();
    } catch (err) { toast(err.message, "err"); }
  };

  $("portalTasksTabFilter").addEventListener("change", loadPortalTasks);
  $("btnReloadPortalTasks").addEventListener("click", loadPortalTasks);
  $("btnClearPortalTasks").addEventListener("click", async () => {
    try {
      await apiJson("/api/portal-tasks/clear", { method: "POST" });
      loadPortalTasks();
      toast("Đã xóa danh sách kết quả theo tab.", "ok");
    } catch (err) { toast(err.message, "err"); }
  });

  // --- 7. Thư viện Media đã tạo (tách theo tab) ---
  let cachedMediaFiles = [];
  let activeMediaSubTab = "image";

  function detectMediaKind(m) {
    if (m.kind) return m.kind;
    const name = m.filename || m.name || "";
    if (/\.(mp4|webm|mov)$/i.test(name)) return "video";
    if (/\.(mp3|wav|ogg|m4a)$/i.test(name)) return "audio";
    return "image";
  }

  function renderMediaLibraryTab() {
    const counts = { image: 0, video: 0, audio: 0, all: cachedMediaFiles.length };
    cachedMediaFiles.forEach((m) => {
      const k = detectMediaKind(m);
      if (k === "video") counts.video++;
      else if (k === "audio") counts.audio++;
      else counts.image++;
    });
    if ($("mediaCountImage")) $("mediaCountImage").textContent = String(counts.image);
    if ($("mediaCountVideo")) $("mediaCountVideo").textContent = String(counts.video);
    if ($("mediaCountAudio")) $("mediaCountAudio").textContent = String(counts.audio);
    if ($("mediaCountAll")) $("mediaCountAll").textContent = String(counts.all);

    const filtered = activeMediaSubTab === "all"
      ? cachedMediaFiles
      : cachedMediaFiles.filter((m) => detectMediaKind(m) === activeMediaSubTab);

    if (!filtered.length) {
      const labelMap = {
        image: "Chưa có hình ảnh nào được tạo.",
        video: "Chưa có video nào được tạo.",
        audio: "Chưa có tệp giọng nói / âm thanh nào.",
        all: "Chưa có tệp media nào."
      };
      $("mediaLibraryGrid").innerHTML = `<div class="empty-state">${labelMap[activeMediaSubTab] || "Chưa có tệp media nào."}</div>`;
      return;
    }

    $("mediaLibraryGrid").innerHTML = filtered.map((m) => {
      const name = m.filename || m.name || "";
      const url = `/media/${encodeURIComponent(name)}`;
      const kind = detectMediaKind(m);
      let previewHtml = `<img src="${url}" alt="${name}" loading="lazy" />`;
      if (kind === "video") {
        previewHtml = `<video controls src="${url}" preload="metadata"></video>`;
      } else if (kind === "audio") {
        previewHtml = `<div style="padding:18px 12px;text-align:center;"><div style="font-size:28px;margin-bottom:8px;">🔊</div><audio controls src="${url}" style="width:100%;"></audio></div>`;
      }
      return `
        <div class="media-item">
          ${previewHtml}
          <div class="media-item-foot">
            <span title="${name}">${name.slice(0, 18)}</span>
            <div class="btn-group" style="gap:4px;">
              <a class="btn btn-ghost btn-sm" href="${url}" download="${name}" title="Tải xuống">⬇</a>
              <button class="btn btn-danger btn-sm" type="button" title="Xóa" onclick="window.__deleteMediaFile('${encodeURIComponent(name)}')">✕</button>
            </div>
          </div>
        </div>`;
    }).join("");
  }

  async function loadMediaLibrary() {
    try {
      const data = await apiJson("/api/admin/media?page=1&page_size=200");
      cachedMediaFiles = data.files || data.items || [];
      renderMediaLibraryTab();
    } catch {
      // ignore
    }
  }

  window.__deleteMediaFile = async (encodedName) => {
    try {
      await apiJson(`/api/admin/media/${encodedName}`, { method: "DELETE" });
      toast("Đã xóa tệp media.", "ok");
      loadMediaLibrary();
    } catch (err) { toast("Lỗi xóa media: " + err.message, "err"); }
  };

  document.querySelectorAll("#mediaSubTabs .media-subtab").forEach((btn) => {
    btn.addEventListener("click", () => {
      activeMediaSubTab = btn.dataset.mediaTab || "image";
      document.querySelectorAll("#mediaSubTabs .media-subtab").forEach((b) => b.classList.remove("active"));
      btn.classList.add("active");
      renderMediaLibraryTab();
    });
  });

  $("btnReloadMedia").addEventListener("click", loadMediaLibrary);
  $("btnRunCleanup").addEventListener("click", async () => {
    try {
      await apiJson("/api/admin/cleanup/run", { method: "POST" });
      toast("Đã dọn dẹp tệp media cũ.", "ok");
      loadMediaLibrary();
    } catch (err) { toast(err.message, "err"); }
  });

  // --- 8. Cài đặt ---
  async function loadSettings() {
    await refreshSystemAndDashboard();
    try {
      const keyData = await apiJson("/api/admin/apikey");
      $("cfgApiKeyDisplay").value = keyData.raw_key || keyData.masked_key || "";
    } catch {
      $("cfgApiKeyDisplay").value = "Cần bật lõi Python để xem";
    }
  }

  $("portalConfigForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    try {
      const res = await apiJson("/api/system/config", {
        method: "POST",
        body: JSON.stringify({
          pythonBaseUrl: $("cfgPythonUrl").value.trim(),
          museRepoPath: $("cfgRepoPath").value.trim(),
          autoStartPython: $("cfgAutoStart").checked
        })
      });
      toast(res.message || "Đã lưu cấu hình!", "ok");
      refreshSystemAndDashboard();
    } catch (err) {
      toast(err.message, "err");
    }
  });

  $("btnCopyApiKey").addEventListener("click", () => {
    navigator.clipboard.writeText($("cfgApiKeyDisplay").value || "");
    toast("Đã sao chép API Key!", "ok");
  });

  $("btnRotateApiKey").addEventListener("click", async () => {
    try {
      const data = await apiJson("/api/admin/apikey/rotate", { method: "POST" });
      $("cfgApiKeyDisplay").value = data.raw_key || "";
      toast("Đã tạo API Key mới!", "ok");
    } catch (err) { toast(err.message, "err"); }
  });

  // --- Lưu & Khôi phục toàn bộ lịch sử Workspace qua JSON ---
  async function saveWorkspaceState(patch) {
    try {
      await fetch("/api/state/history", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(patch)
      });
    } catch {}
  }

  async function loadWorkspaceState() {
    try {
      const res = await apiJson("/api/state/history");
      const st = res.state || {};
      if (Array.isArray(st.chat) && st.chat.length) {
        state.chatHistory = st.chat;
        st.chat.forEach((m) => appendChatBubble(m.role, m.content));
      }
      if (st.image) {
        if (st.image.prompt && $("imgPrompt")) $("imgPrompt").value = st.image.prompt;
        if (st.image.size && $("imgSize")) $("imgSize").value = st.image.size;
        if (st.image.count && $("imgCount")) $("imgCount").value = String(st.image.count);
        if (st.image.style !== undefined && $("imgStylePreset")) $("imgStylePreset").value = st.image.style;
        if (st.image.negative !== undefined && $("imgNegativePrompt")) $("imgNegativePrompt").value = st.image.negative;
        if (typeof syncImgPillsFromSelects === "function") syncImgPillsFromSelects();
      }
      if (typeof loadImageHistory === "function") loadImageHistory();
      if (st.video) {
        const v = st.video;
        if (v.prompt && $("vidPrompt")) $("vidPrompt").value = v.prompt;
        if (v.duration && $("vidDuration")) $("vidDuration").value = String(v.duration);
        if (v.aspect && $("vidAspect")) $("vidAspect").value = v.aspect;
        if (v.port && $("vidBrowserPort")) $("vidBrowserPort").value = String(v.port);
        if (v.cgProjectTitle && $("vidCgProjectTitle")) $("vidCgProjectTitle").value = v.cgProjectTitle;
        if (v.cgStoryInput && $("vidCgStoryInput")) $("vidCgStoryInput").value = v.cgStoryInput;
        if (v.cgDuration && $("vidCgDuration")) $("vidCgDuration").value = String(v.cgDuration);
        if (v.cgAspect && $("vidCgAspect")) $("vidCgAspect").value = v.cgAspect;
        if (v.cgResolution && $("vidCgResolution")) $("vidCgResolution").value = v.cgResolution;
        if (v.cgPromptTemplate && $("vidCgPromptTemplate")) $("vidCgPromptTemplate").value = v.cgPromptTemplate;
        if (v.procTarget && $("vidProcTarget")) $("vidProcTarget").value = v.procTarget;
        if (Array.isArray(v.cgRefImages)) {
          vidRefImages = v.cgRefImages;
          renderVidRefThumbs();
        }
        if (v.cgActsState && typeof v.cgActsState === "object") {
          vidCgActsState = v.cgActsState;
        }
        if (v.cgConfig && typeof v.cgConfig === "object") {
          vidCgConfig = v.cgConfig;
          renderCgStudio();
          generateCgProcedural(true);
          Object.entries(vidCgActsState).forEach(([idxStr, stObj]) => {
            if (stObj && stObj.taskId && (stObj.status === "drawing" || stObj.status === "processing")) {
              pollCgActTask(parseInt(idxStr, 10), stObj.taskId).catch(() => {});
            }
          });
        }
        if (v.lockedSeed && $("vidLockedSeed")) $("vidLockedSeed").value = v.lockedSeed;
        if (v.lockedDna && $("vidLockedDna")) $("vidLockedDna").value = v.lockedDna;
        if (v.visualAnchor && $("vidVisualAnchor")) $("vidVisualAnchor").value = v.visualAnchor;
        if (v.ideaCamera && $("vidIdeaCamera")) $("vidIdeaCamera").value = v.ideaCamera;
        if (v.ideaTransition && $("vidIdeaTransition")) $("vidIdeaTransition").value = v.ideaTransition;
        if (v.ideaTransitionFocus && $("vidIdeaTransitionFocus")) $("vidIdeaTransitionFocus").value = v.ideaTransitionFocus;
        if (typeof v.includeOrigRefs === "boolean" && $("vidChainIncludeOrigRef")) $("vidChainIncludeOrigRef").checked = v.includeOrigRefs;
        if (typeof v.cgSeamless === "boolean" && $("vidCgSeamlessToggle")) $("vidCgSeamlessToggle").checked = v.cgSeamless;
        if (v.chainStartFrame) setChainStartFrame(v.chainStartFrame, false);
        if (Array.isArray(v.chainClips)) {
          vidChainClips = v.chainClips;
          renderVidChainReel();
        }
        if (v.mode) setVideoMode(v.mode, false);
        if (v.lastSessionUrl) {
          lastVideoSessionUrl = v.lastSessionUrl;
          lastVideoAccountId = v.lastAccountId || "";
          $("vidSessionActions")?.classList.remove("hidden");
        }
        if (v.lastVideoUrl) {
          setStageVideo(v.lastVideoUrl, false);
        } else if (v.lastTaskId) {
          pollVideoTaskById(v.lastTaskId, v.prompt || "", v.accountId || "").catch(() => {});
        }
        syncVideoPillsFromSelects();
        updateVideoPromptMeta();
      }
      if (st.tts) {
        const t = st.tts;
        if (t.input && $("ttsInput")) $("ttsInput").value = t.input;
        if (t.voiceId && $("ttsVoiceId")) $("ttsVoiceId").value = t.voiceId;
        if (t.instructions && $("ttsInstructions")) $("ttsInstructions").value = t.instructions;
        if (t.speed && $("ttsSpeed")) {
          $("ttsSpeed").value = String(t.speed);
          if ($("ttsSpeedVal")) $("ttsSpeedVal").textContent = String(t.speed);
        }
        if (t.format && $("ttsFormat")) $("ttsFormat").value = t.format;
      }
      if (st.drama) {
        const d = st.drama;
        if (d.title) $("drTitle").value = d.title;
        if (d.setup) $("drSetup").value = d.setup;
        if (d.twist) $("drSelectedTwist").value = d.twist;
        if (d.aspect) $("drAspect").value = d.aspect;
        if (d.duration) $("drDuration").value = d.duration;
        if (Array.isArray(d.selectedTags)) d.selectedTags.forEach((t) => selectedDrTags.add(t));
        if (d.plan) {
          dramaPlan = d.plan;
          renderDramaCharsBox();
          renderWizardScenes(dramaPlan, "drScenesBox", "dr");
        }
      }
      if (st.animalComedy) {
        const a = st.animalComedy;
        if (a.species) $("acSpecies").value = a.species;
        if (a.role) $("acRole").value = a.role;
        if (a.trait) $("acTrait").value = a.trait;
        if (a.animalDesc) $("acAnimalDesc").value = a.animalDesc;
        if (a.setting) $("acSetting").value = a.setting;
        if (a.comedy) $("acSelectedComedy").value = a.comedy;
        if (a.aspect) $("acAspect").value = a.aspect;
        if (a.duration) $("acDuration").value = a.duration;
        if (Array.isArray(a.selectedTags)) a.selectedTags.forEach((t) => selectedAcTags.add(t));
        if (a.forgedAnimal) {
          forgedAnimal = a.forgedAnimal;
          if (forgedAnimal.imageData) {
            $("acAnimalImg").src = forgedAnimal.imageData;
            $("acAnimalImg").classList.remove("hidden");
          }
        }
        if (a.plan) {
          animalPlan = a.plan;
          renderWizardScenes(animalPlan, "acScenesBox", "ac");
        }
      }
      if (st.activeTab && TAB_META[st.activeTab] && st.activeTab !== "dashboard") {
        switchTab(st.activeTab, true);
      }
    } catch {}
  }

  // --- 4e. Sản xuất hàng loạt (Clone Video mặc định / Tạo Affiliate khi kích nút) ---
  let batchQueue = [];
  let batchRunning = false;
  let batchPaused = false;
  let affiliateModeEnabled = false;
  let batchUploadedCloneFile = "";
  let batchUploadedBgUrl = "";
  let batchCloneAudioFile = "";
  let batchCloneKeyframes = [];
  const selectedBatchCharTags = new Set();

  function setAffiliateMode(enabled) {
    affiliateModeEnabled = !!enabled;
    document.querySelectorAll("#tab-batch .aff-only").forEach((el) => {
      el.classList.toggle("hidden", !affiliateModeEnabled);
    });
    document.querySelectorAll("#tab-batch .clone-only").forEach((el) => {
      el.classList.toggle("hidden", affiliateModeEnabled);
    });
    const btn = $("btnToggleAffiliateMode");
    const badge = $("batchModeBadge");
    if (btn) {
      btn.textContent = affiliateModeEnabled ? "🛒 Tạo Affiliate: BẬT" : "🛒 Tạo Affiliate: TẮT";
      btn.classList.toggle("btn-primary", affiliateModeEnabled);
      btn.classList.toggle("btn-secondary", !affiliateModeEnabled);
    }
    if (badge) {
      badge.textContent = affiliateModeEnabled
        ? "🛒 Chế độ: Sản xuất Affiliate (Danh sách SP)"
        : "🎬 Chế độ: Tự động Clone theo Video";
    }
  }

  if ($("btnToggleAffiliateMode")) {
    $("btnToggleAffiliateMode").addEventListener("click", () => {
      setAffiliateMode(!affiliateModeEnabled);
      toast(affiliateModeEnabled
        ? "Đã bật chế độ Tạo Affiliate — hiện Danh sách Sản phẩm Affiliate."
        : "Đã tắt Tạo Affiliate — chuyển về Tự động Clone theo Video.", "info");
    });
  }

  function fileToDataUrl(file) {
    return new Promise((resolve, reject) => {
      const r = new FileReader();
      r.onload = () => resolve(String(r.result || ""));
      r.onerror = () => reject(new Error("Không đọc được tệp"));
      r.readAsDataURL(file);
    });
  }

  async function uploadBatchFile(file) {
    const dataUrl = await fileToDataUrl(file);
    const res = await apiJson("/api/batch/upload", {
      method: "POST",
      body: JSON.stringify({ filename: file.name, dataUrl })
    });
    if (!res.ok) throw new Error(res.error || "Upload thất bại");
    return res;
  }

  async function loadBatchVoices() {
    const sel = $("batchVoiceSelect");
    if (!sel) return;
    try {
      const data = await apiJson("/api/voices?language=vi");
      const voices = data.voices || data.data || [];
      const gender = $("batchVoiceGender")?.value || "female";
      const filtered = voices.filter((v) => {
        const g = (v.gender || "").toLowerCase();
        const n = (v.name || "").toLowerCase();
        if (gender === "male") return g.includes("male") || n.includes("nam");
        return g.includes("female") || n.includes("nữ") || n.includes("nu");
      });
      const list = filtered.length ? filtered : voices;
      sel.innerHTML = `<option value="">Tự động theo giới tính</option>` +
        list.map((v) => `<option value="${v.id}">${v.name || v.id} (${v.gender || ""})</option>`).join("");
    } catch {
      // ignore
    }
  }

  if ($("batchVoiceGender")) {
    $("batchVoiceGender").addEventListener("change", loadBatchVoices);
  }

  function renderBatchCharPicker() {
    const box = $("batchCharPicker");
    if (!box) return;
    if (!vaultCharacters.length) {
      box.innerHTML = `<span class="muted">Kho Nhân Vật đang trống — có thể dùng chế độ Tự động hoặc thêm nhân vật ở tab Kho Nhân Vật.</span>`;
      return;
    }
    box.innerHTML = vaultCharacters.map((c) => {
      const sel = selectedBatchCharTags.has(c.tag);
      return `<button type="button" class="tag-pill ${sel ? "active" : ""}" onclick="window.__toggleBatchChar('${c.tag}')">${c.tag} · ${c.name}</button>`;
    }).join("");
  }

  window.__toggleBatchChar = (tag) => {
    if (selectedBatchCharTags.has(tag)) selectedBatchCharTags.delete(tag);
    else selectedBatchCharTags.add(tag);
    renderBatchCharPicker();
  };

  if ($("batchCharMode")) {
    $("batchCharMode").addEventListener("change", () => {
      const isVault = $("batchCharMode").value === "vault";
      $("batchCharPicker").classList.toggle("hidden", !isVault);
      if (isVault) loadCharacters().then(renderBatchCharPicker);
    });
  }

  if ($("batchBgMode")) {
    $("batchBgMode").addEventListener("change", () => {
      $("batchBgCustomBox").classList.toggle("hidden", $("batchBgMode").value !== "custom");
    });
  }

  if ($("batchBgFile")) {
    $("batchBgFile").addEventListener("change", async (e) => {
      const f = e.target.files?.[0];
      if (!f) return;
      try {
        const up = await uploadBatchFile(f);
        batchUploadedBgUrl = up.url;
        $("batchBgPreview").textContent = `Đã tải ảnh bối cảnh: ${f.name}`;
        toast("Đã tải ảnh bối cảnh!", "ok");
      } catch (err) {
        toast("Lỗi tải ảnh bối cảnh: " + err.message, "err");
      }
    });
  }

  if ($("batchCloneFile")) {
    $("batchCloneFile").addEventListener("change", async (e) => {
      const f = e.target.files?.[0];
      if (!f) return;
      try {
        toast("Đang tải video mẫu lên...", "info");
        const up = await uploadBatchFile(f);
        batchUploadedCloneFile = up.filename;
        toast("Đã tải video mẫu: " + f.name, "ok");
      } catch (err) {
        toast("Lỗi tải video mẫu: " + err.message, "err");
      }
    });
  }

  if ($("btnBatchAnalyzeClone")) {
    $("btnBatchAnalyzeClone").addEventListener("click", async () => {
      const url = $("batchCloneUrl").value.trim();
      const notes = $("batchCloneNotes").value.trim();
      if (!url && !batchUploadedCloneFile && !notes) {
        toast("Vui lòng nhập link FB Reel / YouTube Short hoặc upload file MP4.", "err");
        return;
      }
      const btn = $("btnBatchAnalyzeClone");
      btn.disabled = true;
      btn.textContent = "⏳ Đang phân tích...";
      startProgress("batch", "Đang tải & phân tích Clone Video (yt-dlp + Muse AI)...", 15);
      try {
        const res = await apiJson("/api/batch/clone-analyze", {
          method: "POST",
          body: JSON.stringify({
            isAffiliate: affiliateModeEnabled,
            sourceUrl: url,
            uploadedFile: batchUploadedCloneFile,
            manualNotes: notes
          })
        });
        const a = res.analysis || {};
        batchCloneAudioFile = res.cloneAudioFile || "";
        batchCloneKeyframes = Array.isArray(res.keyframeDataUrls) ? res.keyframeDataUrls : [];
        $("batchCloneHook").value = a.hook || "";
        $("batchCloneStyle").value = a.style || "";
        $("batchCloneTemplate").value = [a.sceneStructure, a.cloneTemplate].filter(Boolean).join("\n");
        $("batchCloneMetaBadge").textContent = res.downloaded
          ? `Đã trích xuất ${res.keyframesCount || 0} khung hình${batchCloneAudioFile ? " + nhạc gốc" : ""}${res.aiAnalyzed === false ? " (chưa có TK Chat AI — dùng mẫu khung hình)" : ""}`
          : "Phân tích từ link & mô tả";
        $("batchCloneResultBox").classList.remove("hidden");
        finishProgress("batch", true, "Đã phân tích xong mẫu Clone Video!");
        toast("Đã phân tích xong mẫu Clone Video!", "ok");
      } catch (err) {
        finishProgress("batch", false, "Lỗi phân tích Clone: " + err.message);
        toast("Lỗi phân tích Clone: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "🔍 Phân tích Clone";
      }
    });
  }

  if ($("btnBatchToggleBulk")) {
    $("btnBatchToggleBulk").addEventListener("click", () => {
      $("batchBulkImportBox").classList.toggle("hidden");
    });
  }

  if ($("btnBatchApplyBulk")) {
    $("btnBatchApplyBulk").addEventListener("click", () => {
      const lines = $("batchBulkText").value.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
      if (!lines.length) {
        toast("Chưa có dòng sản phẩm nào.", "err");
        return;
      }
      lines.forEach((line) => {
        const parts = line.split("|");
        const name = (parts[0] || "").trim();
        const desc = parts.slice(1).join(" | ").trim();
        if (name) {
          batchQueue.push({
            id: "prod_" + Date.now() + "_" + Math.random().toString(36).slice(2, 6),
            name,
            desc,
            imageUrl: "",
            status: "pending",
            plan: null,
            videoUrl: "",
            error: ""
          });
        }
      });
      $("batchBulkText").value = "";
      $("batchBulkImportBox").classList.add("hidden");
      renderBatchQueue();
      toast(`Đã thêm ${lines.length} sản phẩm vào hàng đợi!`, "ok");
    });
  }

  if ($("btnBatchFetchLink")) {
    $("btnBatchFetchLink").addEventListener("click", async () => {
      const url = $("batchProdLink").value.trim();
      if (!url) {
        toast("Vui lòng dán Link Affiliate sản phẩm trước.", "err");
        return;
      }
      const btn = $("btnBatchFetchLink");
      btn.disabled = true;
      btn.textContent = "⏳ Đang lấy...";
      startProgress("batch", "Đang lấy thông tin sản phẩm từ Link...", 20);
      try {
        const res = await apiJson("/api/batch/fetch-product", {
          method: "POST",
          body: JSON.stringify({ url })
        });
        const p = res.product || {};
        if (p.name) $("batchProdName").value = p.name;
        if (p.desc) $("batchProdDesc").value = p.desc;
        if (p.originalPrice) $("batchProdOrigPrice").value = p.originalPrice;
        if (p.salePrice) $("batchProdSalePrice").value = p.salePrice;
        if (p.discountBadge) $("batchProdDiscount").value = p.discountBadge;
        finishProgress("batch", true, "Đã lấy thông tin sản phẩm!");
        toast("Đã lấy thông tin sản phẩm từ link!", "ok");
      } catch (err) {
        finishProgress("batch", false, "Lỗi lấy từ link: " + err.message);
        toast("Không lấy được thông tin từ link: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "🔗 Lấy từ Link";
      }
    });
  }

  function parseCsvRow(line) {
    const out = [];
    let cur = "";
    let inQuotes = false;
    for (let i = 0; i < line.length; i++) {
      const ch = line[i];
      if (ch === "\"") {
        if (inQuotes && line[i + 1] === "\"") { cur += "\""; i++; }
        else inQuotes = !inQuotes;
      } else if (ch === "," && !inQuotes) {
        out.push(cur.trim());
        cur = "";
      } else {
        cur += ch;
      }
    }
    out.push(cur.trim());
    return out;
  }

  if ($("batchCsvFile")) {
    $("batchCsvFile").addEventListener("change", async (e) => {
      const f = e.target.files?.[0];
      if (!f) return;
      try {
        const txt = (await f.text()).replace(/^\uFEFF/, "");
        const lines = txt.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
        let added = 0;
        lines.forEach((line, i) => {
          const cols = parseCsvRow(line);
          if (i === 0 && /ten\s*san\s*pham|product/i.test(cols[0] || "")) return;
          const name = cols[0] || "";
          if (!name) return;
          batchQueue.push({
            id: "prod_" + Date.now() + "_" + Math.random().toString(36).slice(2, 6),
            name,
            desc: cols[1] || "",
            affiliateLink: cols[2] || "",
            originalPrice: cols[3] || "",
            salePrice: cols[4] || "",
            discountBadge: cols[5] || "",
            ctaText: cols[6] || "Bấm giỏ hàng góc trái",
            imageUrl: "",
            status: "pending",
            plan: null,
            videoUrl: "",
            error: ""
          });
          added++;
        });
        renderBatchQueue();
        toast(`Đã import ${added} sản phẩm từ file CSV!`, "ok");
      } catch (err) {
        toast("Lỗi đọc file CSV: " + err.message, "err");
      } finally {
        e.target.value = "";
      }
    });
  }

  if ($("btnBatchAddProduct")) {
    $("btnBatchAddProduct").addEventListener("click", async () => {
      const name = $("batchProdName").value.trim();
      const desc = $("batchProdDesc").value.trim();
      if (!name) {
        toast("Vui lòng nhập Tên sản phẩm.", "err");
        return;
      }
      let imageUrl = "";
      const file = $("batchProdImgFile")?.files?.[0];
      if (file) {
        try {
          const up = await uploadBatchFile(file);
          imageUrl = up.url;
        } catch (err) {
          toast("Lỗi tải ảnh sản phẩm: " + err.message, "err");
          return;
        }
      }
      batchQueue.push({
        id: "prod_" + Date.now() + "_" + Math.random().toString(36).slice(2, 6),
        name,
        desc,
        affiliateLink: $("batchProdLink")?.value.trim() || "",
        originalPrice: $("batchProdOrigPrice")?.value.trim() || "",
        salePrice: $("batchProdSalePrice")?.value.trim() || "",
        discountBadge: $("batchProdDiscount")?.value.trim() || "",
        ctaText: $("batchProdCta")?.value.trim() || "Bấm giỏ hàng góc trái",
        imageUrl,
        status: "pending",
        plan: null,
        videoUrl: "",
        error: ""
      });
      $("batchProdName").value = "";
      $("batchProdDesc").value = "";
      if ($("batchProdLink")) $("batchProdLink").value = "";
      if ($("batchProdOrigPrice")) $("batchProdOrigPrice").value = "";
      if ($("batchProdSalePrice")) $("batchProdSalePrice").value = "";
      if ($("batchProdDiscount")) $("batchProdDiscount").value = "";
      if ($("batchProdImgFile")) $("batchProdImgFile").value = "";
      renderBatchQueue();
      toast(`Đã thêm "${name}" vào hàng đợi Affiliate.`, "ok");
    });
  }

  function getBatchConfig() {
    return {
      renderMode: $("batchRenderMode").value,
      aspectRatio: $("batchAspect").value,
      resolution: $("batchResolution").value,
      voiceGender: $("batchVoiceGender").value,
      voiceId: $("batchVoiceSelect").value,
      sceneCount: parseInt($("batchSceneCount").value, 10) || 4,
      affiliateStyle: $("batchAffStyle")?.value || "review",
      burnSubtitles: !!$("batchBurnSub")?.checked,
      useCloneKeyframes: !!$("batchUseCloneKeyframes")?.checked,
      keepOriginalAudio: !!$("batchKeepOrigAudio")?.checked,
      originalAudioMode: $("batchOrigAudioMode")?.value || "mix",
      showPriceBadge: !!$("batchShowBadge")?.checked,
      overlayProductImage: !!$("batchOverlayProd")?.checked,
      characterMode: $("batchCharMode").value,
      characterTags: Array.from(selectedBatchCharTags),
      backgroundMode: $("batchBgMode").value,
      backgroundDesc: $("batchBgDesc")?.value.trim() || "",
      backgroundUrl: batchUploadedBgUrl,
      cloneHook: $("batchCloneHook")?.value.trim() || "",
      cloneStyle: $("batchCloneStyle")?.value.trim() || "",
      cloneTemplate: $("batchCloneTemplate")?.value.trim() || ""
    };
  }

  function renderBatchQueue() {
    if ($("batchQueueCount")) $("batchQueueCount").textContent = String(batchQueue.length);
    if ($("batchQueueCountMirror")) $("batchQueueCountMirror").textContent = String(batchQueue.length);
    const summaryEl = $("batchStatusSummary");
    if (summaryEl) {
      const counts = { total: batchQueue.length, pending: 0, planned: 0, running: 0, completed: 0, error: 0 };
      batchQueue.forEach((it) => {
        if (it.status === "planning" || it.status === "rendering") counts.running++;
        else if (it.status === "planned") counts.planned++;
        else if (it.status === "completed") counts.completed++;
        else if (it.status === "error") counts.error++;
        else counts.pending++;
      });
      summaryEl.innerHTML = `
        <span class="badge badge-java">Tổng: ${counts.total}</span>
        <span class="badge badge-warn">Chờ: ${counts.pending}</span>
        <span class="badge badge-ok">Đã lên KB: ${counts.planned}</span>
        <span class="badge badge-java">Đang chạy: ${counts.running}</span>
        <span class="badge badge-ok">Hoàn tất: ${counts.completed}</span>
        ${counts.error ? `<span class="badge badge-err">Lỗi: ${counts.error}</span>` : ""}
      `;
    }

    const filterVal = $("batchStatusFilter")?.value || "";
    const box = $("batchQueueList");
    const visibleItems = batchQueue
      .map((item, idx) => ({ item, idx }))
      .filter(({ item }) => !filterVal || item.status === filterVal);

    if (!visibleItems.length) {
      box.innerHTML = batchQueue.length
        ? `<div class="empty-state">Không có sản phẩm nào khớp bộ lọc trạng thái hiện tại.</div>`
        : `<div class="empty-state">Chưa có sản phẩm nào trong danh sách. Hãy thêm sản phẩm ở trên để bắt đầu.</div>`;
      return;
    }
    const statusBadge = {
      pending: `<span class="badge badge-warn">⏳ Chờ xử lý</span>`,
      planning: `<span class="badge badge-java">🧠 Đang lên kịch bản</span>`,
      planned: `<span class="badge badge-ok">📝 Đã lên kịch bản</span>`,
      rendering: `<span class="badge badge-java">🎬 Đang dựng video</span>`,
      completed: `<span class="badge badge-ok">✅ Hoàn tất</span>`,
      error: `<span class="badge badge-err">❌ Lỗi</span>`
    };
    box.innerHTML = visibleItems.map(({ item, idx }) => {
      const scenes = item.plan?.scenes || [];
      const pct = typeof item.progress === "number"
        ? item.progress
        : (item.status === "completed" ? 100 : item.status === "planned" ? 35 : item.status === "rendering" ? 65 : item.status === "planning" ? 20 : 0);
      const statusText = item.statusText || (item.status === "completed" ? "Đã dựng xong video hoàn chỉnh" : item.status === "planned" ? "Sẵn sàng dựng video" : item.status === "error" ? "Thất bại" : "Đang chờ xử lý");
      const scenesHtml = scenes.length
        ? `<div class="batch-scene-grid">${scenes.map((sc, sIdx) => `
            <div class="batch-scene-mini">
              <strong>Cảnh ${sIdx + 1} (${sc.durationSec || 5}s)</strong>
              <label class="muted" style="display:block;margin-top:4px;">Mô tả hình ảnh</label>
              <textarea rows="2" onchange="window.__batchEditScene(${idx}, ${sIdx}, 'visualPrompt', this.value)">${sc.visualPrompt || ""}</textarea>
              <label class="muted" style="display:block;margin-top:4px;">Lời thoại / Voiceover</label>
              <textarea rows="2" onchange="window.__batchEditScene(${idx}, ${sIdx}, 'narration', this.value)">${sc.narration || ""}</textarea>
            </div>`).join("")}</div>`
        : "";
      const affMetaHtml = [
        item.salePrice ? `<span class="badge badge-ok">Sale: ${item.salePrice}</span>` : "",
        item.originalPrice ? `<span class="badge badge-ghost" style="text-decoration:line-through;">${item.originalPrice}</span>` : "",
        item.discountBadge ? `<span class="badge badge-warn">${item.discountBadge}</span>` : "",
        item.ctaText ? `<span class="badge badge-java">CTA: ${item.ctaText}</span>` : "",
        item.affiliateLink ? `<a class="badge badge-java" href="${item.affiliateLink}" target="_blank">🔗 Link SP</a>` : ""
      ].filter(Boolean).join(" ");
      const socialHtml = (item.plan?.caption || item.plan?.hashtags || item.plan?.pinnedComment)
        ? `<div class="batch-scene-mini" style="margin-top:8px;">
            <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:4px;">
              <strong>📢 Nội dung đăng bài Affiliate</strong>
              <button class="btn btn-ghost btn-sm" type="button" onclick="window.__batchCopySocial(${idx})">📋 Copy toàn bộ</button>
            </div>
            ${item.plan.caption ? `<div style="font-size:12px;"><strong>Caption:</strong> ${item.plan.caption}</div>` : ""}
            ${item.plan.hashtags ? `<div style="font-size:12px;color:#7dd3fc;"><strong>Hashtag:</strong> ${item.plan.hashtags}</div>` : ""}
            ${item.plan.pinnedComment ? `<div style="font-size:12px;"><strong>Comment ghim:</strong> ${item.plan.pinnedComment}</div>` : ""}
          </div>`
        : "";
      const videoHtml = item.videoUrl
        ? `<div style="margin-top:10px;"><video controls src="${item.videoUrl}" style="max-height:280px;border-radius:10px;"></video>
            <div style="margin-top:6px;"><a class="btn btn-secondary btn-sm" href="${item.videoUrl}" download="affiliate-${idx + 1}.mp4">⬇ Tải Video MP4</a></div></div>`
        : "";
      return `
        <div class="batch-item-card">
          <div class="batch-item-head">
            <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;">
              <strong>#${idx + 1} · ${item.name}</strong>
              ${statusBadge[item.status] || statusBadge.pending}
              ${affMetaHtml}
              ${item.imageUrl ? `<img src="${item.imageUrl}" style="height:32px;width:32px;object-fit:cover;border-radius:6px;" />` : ""}
            </div>
            <div class="btn-group">
              <button class="btn btn-ghost btn-sm" type="button" onclick="window.__batchPlanSingle(${idx})">📝 Lên KB</button>
              <button class="btn btn-primary btn-sm" type="button" onclick="window.__batchRunSingle(${idx})">🎬 Dựng Video</button>
              <button class="btn btn-danger btn-sm" type="button" onclick="window.__batchRemoveItem(${idx})">✕</button>
            </div>
          </div>
          ${item.desc ? `<div class="muted" style="font-size:12px;">${item.desc}</div>` : ""}
          <div class="progress-box" style="margin-top:8px;">
            <div class="progress-label">
              <span style="font-size:12px;">${statusText}</span>
              <span style="font-size:12px;">${pct}%</span>
            </div>
            <div class="progress-track">
              <div class="progress-fill" style="width:${pct}%;${item.status === "error" ? "background:#ef4444;" : ""}"></div>
            </div>
          </div>
          ${item.error ? `<div style="color:#fda4af;font-size:12px;margin-top:6px;">Chi tiết lỗi: ${item.error}</div>` : ""}
          ${socialHtml}
          ${scenesHtml}
          ${videoHtml}
        </div>`;
    }).join("");
  }

  if ($("batchStatusFilter")) {
    $("batchStatusFilter").addEventListener("change", renderBatchQueue);
  }

  window.__batchCopySocial = async (idx) => {
    const p = batchQueue[idx]?.plan;
    if (!p) return;
    const text = [p.caption, p.hashtags, p.pinnedComment ? ("Comment ghim: " + p.pinnedComment) : ""].filter(Boolean).join("\n\n");
    try {
      await navigator.clipboard.writeText(text);
      toast("Đã copy Caption, Hashtag & Comment ghim!", "ok");
    } catch {
      toast("Không thể copy tự động.", "err");
    }
  };

  if ($("btnBatchExportZip")) {
    $("btnBatchExportZip").addEventListener("click", async () => {
      if (!batchQueue.length) {
        toast("Danh sách sản phẩm đang trống.", "err");
        return;
      }
      const btn = $("btnBatchExportZip");
      btn.disabled = true;
      startProgress("batch", "Đang đóng gói ZIP Affiliate (Video + .srt + CSV)...", 35);
      try {
        const res = await fetch("/api/batch/export-zip", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ items: batchQueue })
        });
        if (!res.ok) throw new Error(await res.text());
        const blob = await res.blob();
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = "affiliate-bundle.zip";
        a.click();
        finishProgress("batch", true, "Đã xuất gói ZIP Affiliate!");
        toast("Đã tải xuống gói ZIP Affiliate!", "ok");
      } catch (err) {
        finishProgress("batch", false, "Lỗi xuất ZIP: " + err.message);
        toast("Lỗi xuất ZIP: " + err.message, "err");
      } finally {
        btn.disabled = false;
      }
    });
  }

  window.__batchEditScene = (idx, sIdx, field, val) => {
    if (batchQueue[idx]?.plan?.scenes?.[sIdx]) {
      batchQueue[idx].plan.scenes[sIdx][field] = val;
    }
  };

  window.__batchRemoveItem = (idx) => {
    batchQueue.splice(idx, 1);
    renderBatchQueue();
  };

  async function planBatchItem(idx) {
    const item = batchQueue[idx];
    const cfg = getBatchConfig();
    item.status = "planning";
    item.progress = 20;
    item.statusText = "Đang dùng AI lên kịch bản...";
    item.error = "";
    renderBatchQueue();
    const res = await apiJson("/api/batch/plan-item", {
      method: "POST",
      body: JSON.stringify({
        isAffiliate: affiliateModeEnabled,
        productName: item.name,
        productDesc: item.desc,
        affiliateLink: item.affiliateLink || "",
        originalPrice: item.originalPrice || "",
        salePrice: item.salePrice || "",
        discountBadge: item.discountBadge || "",
        ctaText: item.ctaText || "Bấm giỏ hàng góc trái",
        affiliateStyle: cfg.affiliateStyle,
        aspectRatio: cfg.aspectRatio,
        voiceGender: cfg.voiceGender,
        renderMode: cfg.renderMode,
        characterMode: cfg.characterMode,
        characterTags: cfg.characterTags,
        backgroundMode: cfg.backgroundMode,
        backgroundDesc: cfg.backgroundDesc,
        cloneTemplate: [cfg.cloneHook, cfg.cloneStyle, cfg.cloneTemplate].filter(Boolean).join("\n"),
        sceneCount: cfg.sceneCount
      })
    });
    item.plan = res.plan;
    item.status = "planned";
    item.progress = 35;
    item.statusText = `Đã lên kịch bản (${(res.plan?.scenes || []).length} cảnh)`;
    renderBatchQueue();
  }

  async function pollVideoTaskUntilDone(taskId) {
    for (let i = 0; i < 150; i++) {
      await new Promise((r) => setTimeout(r, 3000));
      const st = await apiJson(`/api/videos/${taskId}`);
      if (st.status === "completed") {
        return st.url || (st.filename ? `/media/${encodeURIComponent(st.filename)}` : "");
      }
      if (st.status === "failed") {
        throw new Error(st.error || "Tạo video cảnh thất bại");
      }
    }
    throw new Error("Quá thời gian chờ tạo video cảnh");
  }

  async function renderBatchItem(idx) {
    const item = batchQueue[idx];
    const cfg = getBatchConfig();
    if (!item.plan || !Array.isArray(item.plan.scenes) || !item.plan.scenes.length) {
      await planBatchItem(idx);
    }
    item.status = "rendering";
    item.progress = 45;
    item.statusText = cfg.renderMode === "muse_video"
      ? "Đang dựng video từng cảnh trên Muse AI..."
      : "Đang tạo ảnh phân cảnh, giọng đọc TV & ghép Pan/Zoom...";
    item.error = "";
    renderBatchQueue();

    const refImages = [];
    if (item.imageUrl) refImages.push(item.imageUrl);
    if (cfg.backgroundMode === "custom" && cfg.backgroundUrl) refImages.push(cfg.backgroundUrl);
    if (Array.isArray(item.plan?.characterRefUrls)) {
      item.plan.characterRefUrls.forEach((u) => { if (u) refImages.push(u); });
    }
    if (cfg.useCloneKeyframes && Array.isArray(batchCloneKeyframes) && batchCloneKeyframes.length) {
      batchCloneKeyframes.slice(0, 2).forEach((kf) => { if (kf) refImages.push(kf); });
    }

    if (cfg.renderMode === "muse_video") {
      const totalSc = item.plan.scenes.length;
      const clipUrls = new Array(totalSc).fill("");
      let doneSc = 0;
      const vidWorkers = await getFreeConcurrency("video");
      item.statusText = `Đang dựng song song ${totalSc} cảnh (${Math.min(vidWorkers, totalSc)} luồng Video Muse AI)...`;
      renderBatchQueue();
      await runWithConcurrency(
        item.plan.scenes.map((_, sIdx) => sIdx),
        vidWorkers,
        async (sIdx) => {
          const sc = item.plan.scenes[sIdx];
          if (batchPaused) throw new Error("Đã tạm dừng bởi người dùng");
          const r = await apiJson("/api/script-video/render-scene", {
            method: "POST",
            body: JSON.stringify({
              aspectRatio: cfg.aspectRatio,
              visualPrompt: sc.visualPrompt,
              dialogue: sc.narration,
              subtitle: sc.subtitle || sc.narration,
              referenceImages: refImages.slice(0, 3)
            })
          });
          const taskId = r.id || r.task_id;
          if (!taskId) throw new Error(r.error || "Không tạo được tác vụ video");
          const clipUrl = await pollVideoTaskUntilDone(taskId);
          if (clipUrl) clipUrls[sIdx] = clipUrl;
          doneSc++;
          item.progress = 45 + Math.round((doneSc / Math.max(1, totalSc)) * 40);
          item.statusText = `Đã xong ${doneSc}/${totalSc} cảnh Video Muse AI...`;
          renderBatchQueue();
        },
        () => batchPaused
      );
      if (batchPaused) throw new Error("Đã tạm dừng bởi người dùng");
      const orderedClipUrls = clipUrls.filter(Boolean);
      item.progress = 90;
      item.statusText = "Đang ghép các cảnh theo độ phân giải " + cfg.resolution + "...";
      renderBatchQueue();
      const merged = await apiJson("/api/batch/merge", {
        method: "POST",
        body: JSON.stringify({
          title: item.name,
          aspectRatio: cfg.aspectRatio,
          resolution: cfg.resolution,
          videoUrls: orderedClipUrls,
          scenes: item.plan.scenes,
          burnSubtitles: cfg.burnSubtitles,
          keepOriginalAudio: cfg.keepOriginalAudio,
          originalAudioMode: cfg.originalAudioMode,
          cloneAudioFile: batchCloneAudioFile,
          showPriceBadge: affiliateModeEnabled && cfg.showPriceBadge,
          overlayProductImage: affiliateModeEnabled && cfg.overlayProductImage,
          salePrice: item.salePrice || "",
          discountBadge: item.discountBadge || "",
          ctaText: item.ctaText || "",
          productImageUrl: item.imageUrl || ""
        })
      });
      if (!merged.ok) throw new Error(merged.error || "Ghép video thất bại");
      item.videoUrl = merged.url;
    } else {
      const res = await apiJson("/api/batch/render-storyboard", {
        method: "POST",
        body: JSON.stringify({
          title: item.name,
          aspectRatio: cfg.aspectRatio,
          resolution: cfg.resolution,
          voiceGender: cfg.voiceGender,
          voiceId: cfg.voiceId,
          scenes: item.plan.scenes,
          referenceImages: refImages,
          burnSubtitles: cfg.burnSubtitles,
          keepOriginalAudio: cfg.keepOriginalAudio,
          originalAudioMode: cfg.originalAudioMode,
          cloneAudioFile: batchCloneAudioFile,
          showPriceBadge: affiliateModeEnabled && cfg.showPriceBadge,
          overlayProductImage: affiliateModeEnabled && cfg.overlayProductImage,
          salePrice: item.salePrice || "",
          discountBadge: item.discountBadge || "",
          ctaText: item.ctaText || "",
          productImageUrl: item.imageUrl || ""
        })
      });
      if (!res.ok) throw new Error(res.error || "Dựng Storyboard thất bại");
      item.videoUrl = res.url;
    }

    item.status = "completed";
    item.progress = 100;
    item.statusText = "Hoàn tất video (" + cfg.resolution + " · " + cfg.aspectRatio + ")";
    renderBatchQueue();
    recordPortalTask("Sản xuất hàng loạt", "video", item.name, item.videoUrl);
  }

  window.__batchPlanSingle = async (idx) => {
    startProgress("batch", `Đang lên kịch bản: ${batchQueue[idx].name}...`, 20);
    try {
      await planBatchItem(idx);
      finishProgress("batch", true, `Đã lên kịch bản xong cho "${batchQueue[idx].name}"!`);
      toast(`Đã lên kịch bản cho "${batchQueue[idx].name}"`, "ok");
    } catch (err) {
      batchQueue[idx].status = "error";
      batchQueue[idx].progress = 100;
      batchQueue[idx].statusText = "Lỗi lên kịch bản";
      batchQueue[idx].error = err.message;
      renderBatchQueue();
      finishProgress("batch", false, "Lỗi: " + err.message);
      toast("Lỗi lên kịch bản: " + err.message, "err");
    }
  };

  window.__batchRunSingle = async (idx) => {
    startProgress("batch", `Đang dựng video: ${batchQueue[idx].name}...`, 15);
    try {
      await renderBatchItem(idx);
      await saveBatchSession(true);
      finishProgress("batch", true, `Đã dựng xong video "${batchQueue[idx].name}"!`);
      toast(`Đã dựng xong video "${batchQueue[idx].name}"!`, "ok");
    } catch (err) {
      batchQueue[idx].status = "error";
      batchQueue[idx].progress = 100;
      batchQueue[idx].statusText = "Lỗi dựng video";
      batchQueue[idx].error = err.message;
      renderBatchQueue();
      finishProgress("batch", false, "Lỗi: " + err.message);
      toast("Lỗi dựng video: " + err.message, "err");
    }
  };

  async function runBatchLoop(planOnly) {
    if (batchRunning) return;
    if (!batchQueue.length) {
      toast("Danh sách sản phẩm đang trống.", "err");
      return;
    }
    batchRunning = true;
    batchPaused = false;
    $("batchProgressBox").classList.remove("hidden");
    if ($("btnBatchPause")) $("btnBatchPause").classList.remove("hidden");
    if ($("btnClonePause")) $("btnClonePause").classList.remove("hidden");
    if ($("btnBatchPlanAll")) $("btnBatchPlanAll").disabled = true;
    if ($("btnBatchRunAuto")) $("btnBatchRunAuto").disabled = true;
    if ($("btnClonePlanAll")) $("btnClonePlanAll").disabled = true;
    if ($("btnCloneRunAuto")) $("btnCloneRunAuto").disabled = true;

    try {
      const targetIndices = [];
      for (let i = 0; i < batchQueue.length; i++) {
        const item = batchQueue[i];
        if (!planOnly && item.status === "completed") continue;
        if (planOnly && item.status === "planned") continue;
        targetIndices.push(i);
      }
      if (targetIndices.length) {
        const cap = planOnly ? "chat" : ($("batchRenderMode")?.value === "muse_video" ? "video" : "image");
        const workers = await getFreeConcurrency(cap);
        const effWorkers = Math.min(workers, targetIndices.length);
        let completed = 0;
        $("batchProgressText").textContent = `${planOnly ? "Đang lên kịch bản" : "Đang sản xuất"} song song ${targetIndices.length} mục qua ${effWorkers} luồng tài khoản...`;
        await runWithConcurrency(
          targetIndices,
          workers,
          async (i) => {
            const item = batchQueue[i];
            try {
              if (planOnly) await planBatchItem(i);
              else await renderBatchItem(i);
            } catch (err) {
              item.status = "error";
              item.error = err.message;
              renderBatchQueue();
            } finally {
              completed++;
              const pct = Math.round((completed / targetIndices.length) * 100);
              $("batchProgressFill").style.width = pct + "%";
              $("batchProgressPct").textContent = pct + "%";
              $("batchProgressText").textContent = `${planOnly ? "Đã lên kịch bản" : "Đã xử lý"} (${completed}/${targetIndices.length}): ${item.name}`;
            }
          },
          () => {
            if (batchPaused) toast("Đã tạm dừng hàng đợi.", "info");
            return batchPaused;
          }
        );
      }
      if (!batchPaused) {
        $("batchProgressFill").style.width = "100%";
        $("batchProgressPct").textContent = "100%";
        $("batchProgressText").textContent = planOnly ? "Đã lên kịch bản xong toàn bộ!" : "Hoàn tất sản xuất hàng loạt!";
        await saveBatchSession(true);
      }
    } finally {
      batchRunning = false;
      if ($("btnBatchPause")) $("btnBatchPause").classList.add("hidden");
      if ($("btnClonePause")) $("btnClonePause").classList.add("hidden");
      if ($("btnBatchPlanAll")) $("btnBatchPlanAll").disabled = false;
      if ($("btnBatchRunAuto")) $("btnBatchRunAuto").disabled = false;
      if ($("btnClonePlanAll")) $("btnClonePlanAll").disabled = false;
      if ($("btnCloneRunAuto")) $("btnCloneRunAuto").disabled = false;
    }
  }

  async function startCloneBatchFlow(planOnly) {
    if (batchRunning) return;
    const url = $("batchCloneUrl")?.value.trim() || "";
    const notes = $("batchCloneNotes")?.value.trim() || "";
    const variantNotes = $("batchCloneVariantNotes")?.value.trim() || "";
    if (!url && !batchUploadedCloneFile && !notes && !($("batchCloneTemplate")?.value.trim())) {
      toast("Vui lòng nhập link FB Reel / YouTube Short hoặc upload file MP4 mẫu để Clone.", "err");
      return;
    }

    // Tu dong phan tich Clone neu nguoi dung chua bam Phan tich Clone truoc
    if (!$("batchCloneTemplate")?.value.trim()) {
      startProgress("batch", "Đang tự động phân tích video nguồn (yt-dlp + Muse AI)...", 12);
      try {
        const res = await apiJson("/api/batch/clone-analyze", {
          method: "POST",
          body: JSON.stringify({
            isAffiliate: affiliateModeEnabled,
            sourceUrl: url,
            uploadedFile: batchUploadedCloneFile,
            manualNotes: notes
          })
        });
        const a = res.analysis || {};
        batchCloneAudioFile = res.cloneAudioFile || "";
        batchCloneKeyframes = Array.isArray(res.keyframeDataUrls) ? res.keyframeDataUrls : [];
        $("batchCloneHook").value = a.hook || "";
        $("batchCloneStyle").value = a.style || "";
        $("batchCloneTemplate").value = [a.sceneStructure, a.cloneTemplate].filter(Boolean).join("\n");
        $("batchCloneMetaBadge").textContent = res.downloaded
          ? `Đã trích xuất ${res.keyframesCount || 0} khung hình${batchCloneAudioFile ? " + nhạc gốc" : ""}${res.aiAnalyzed === false ? " (chưa có TK Chat AI — dùng mẫu khung hình)" : ""}`
          : "Phân tích từ link & mô tả";
        $("batchCloneResultBox").classList.remove("hidden");
      } catch (err) {
        finishProgress("batch", false, "Lỗi phân tích Clone: " + err.message);
        toast("Lỗi phân tích Clone: " + err.message, "err");
        return;
      }
    }

    const count = Math.max(1, parseInt($("batchCloneCount")?.value || "3", 10) || 3);
    const baseLabel = variantNotes || $("batchCloneHook")?.value.trim() || "Clone Video";
    batchQueue = [];
    for (let i = 1; i <= count; i++) {
      batchQueue.push({
        id: "clone_" + Date.now() + "_" + i,
        name: `${baseLabel.slice(0, 42)} (Biến thể #${i})`,
        desc: [
          variantNotes ? `Hướng biến thể: ${variantNotes}` : "",
          `Biến thể số ${i}/${count} — đổi góc mở đầu và lời thoại mới nhưng giữ nhịp dựng chuẩn video nguồn.`
        ].filter(Boolean).join(" | "),
        imageUrl: "",
        status: "pending",
        progress: 0,
        statusText: "Chờ xử lý",
        plan: null,
        videoUrl: "",
        error: ""
      });
    }
    renderBatchQueue();
    await runBatchLoop(planOnly);
  }

  if ($("btnClonePlanAll")) $("btnClonePlanAll").addEventListener("click", () => startCloneBatchFlow(true));
  if ($("btnCloneRunAuto")) $("btnCloneRunAuto").addEventListener("click", () => startCloneBatchFlow(false));
  if ($("btnClonePause")) $("btnClonePause").addEventListener("click", () => { batchPaused = true; });

  if ($("btnBatchPlanAll")) $("btnBatchPlanAll").addEventListener("click", () => runBatchLoop(true));
  if ($("btnBatchRunAuto")) $("btnBatchRunAuto").addEventListener("click", () => runBatchLoop(false));
  if ($("btnBatchPause")) $("btnBatchPause").addEventListener("click", () => { batchPaused = true; });

  async function saveBatchSession(silent = false) {
    try {
      const cfg = getBatchConfig();
      const title = batchQueue[0]?.name ? `Batch: ${batchQueue[0].name} (+${Math.max(0, batchQueue.length - 1)})` : "Phiên Batch mới";
      await apiJson("/api/batch/history", {
        method: "POST",
        body: JSON.stringify({ title, config: cfg, queue: batchQueue })
      });
      if (!silent) toast("Đã lưu phiên Sản xuất hàng loạt!", "ok");
      loadBatchHistory();
    } catch (err) {
      if (!silent) toast("Lỗi lưu phiên: " + err.message, "err");
    }
  }

  if ($("btnBatchSaveHistory")) $("btnBatchSaveHistory").addEventListener("click", () => saveBatchSession(false));
  if ($("btnBatchResetAll")) {
    $("btnBatchResetAll").addEventListener("click", () => {
      batchQueue = [];
      batchUploadedCloneFile = "";
      batchUploadedBgUrl = "";
      batchCloneAudioFile = "";
      batchCloneKeyframes = [];
      $("batchCloneResultBox").classList.add("hidden");
      renderBatchQueue();
      toast("Đã tạo phiên Batch mới.", "info");
    });
  }

  async function loadBatchHistory() {
    const box = $("batchHistoryList");
    if (!box) return;
    try {
      const data = await apiJson("/api/batch/history");
      const items = data.items || [];
      if (!items.length) {
        box.innerHTML = `<div class="empty-state">Chưa có phiên sản xuất hàng loạt nào được lưu.</div>`;
        return;
      }
      window.__cachedBatches = items;
      box.innerHTML = items.map((b, i) => `
        <div class="voice-item" style="display:flex;justify-content:space-between;align-items:center;gap:8px;">
          <div style="cursor:pointer;flex:1;" onclick="window.__loadBatchSession(${i})">
            <strong>${b.title || "Phiên Batch"}</strong>
            <div class="muted" style="font-size:12px;">${(b.queue || []).length} sản phẩm · ${b.config?.resolution || "1080p"} · ${b.config?.aspectRatio || "9:16"}</div>
          </div>
          <button class="btn btn-danger btn-sm" type="button" onclick="window.__delBatchSession('${b.id}')">Xóa</button>
        </div>`).join("");
    } catch {
      // ignore
    }
  }

  window.__loadBatchSession = (idx) => {
    const b = (window.__cachedBatches || [])[idx];
    if (!b) return;
    batchQueue = Array.isArray(b.queue) ? JSON.parse(JSON.stringify(b.queue)) : [];
    const c = b.config || {};
    if (c.renderMode) $("batchRenderMode").value = c.renderMode;
    if (c.aspectRatio) $("batchAspect").value = c.aspectRatio;
    if (c.resolution) $("batchResolution").value = c.resolution;
    if (c.voiceGender) $("batchVoiceGender").value = c.voiceGender;
    if (c.sceneCount) $("batchSceneCount").value = String(c.sceneCount);
    if (c.characterMode) $("batchCharMode").value = c.characterMode;
    if (c.backgroundMode) $("batchBgMode").value = c.backgroundMode;
    renderBatchQueue();
    toast("Đã nạp lại phiên Batch!", "ok");
  };

  window.__delBatchSession = async (id) => {
    try {
      await apiJson(`/api/batch/history/${id}`, { method: "DELETE" });
      loadBatchHistory();
    } catch (err) { toast(err.message, "err"); }
  };

  // --- Đồng bộ Runtime SSE Toàn Cục (/api/runtime/events) ---
  function connectRuntimeEvents() {
    let debTimers = {};
    const debounce = (key, fn, ms = 160) => {
      clearTimeout(debTimers[key]);
      debTimers[key] = setTimeout(fn, ms);
    };
    const es = new EventSource("/api/runtime/events");
    const setBadge = (ok) => {
      const b = $("runtimeSseBadge");
      if (!b) return;
      b.textContent = ok ? "🟢 Runtime Sync" : "🟡 Đang kết nối lại...";
      b.className = `badge ${ok ? "badge-ok" : "badge-warn"}`;
    };
    const emitRuntime = (type, detail = {}) => window.dispatchEvent(new CustomEvent("muse:runtime", { detail: { type, ...detail } }));
    es.addEventListener("init", () => { setBadge(true); emitRuntime("init"); });
    es.addEventListener("accounts_changed", () => debounce("acc", () => {
      loadAccounts();
      loadVideoSelectors();
      loadScriptVideoSelectors();
      refreshSystemAndDashboard();
      emitRuntime("accounts_changed");
    }));
    es.addEventListener("proxies_changed", () => debounce("prx", () => {
      loadProxies();
      loadAccounts();
      loadVideoSelectors();
      loadScriptVideoSelectors();
      refreshSystemAndDashboard();
      emitRuntime("proxies_changed");
    }));
    es.addEventListener("proxy_shield_changed", () => debounce("ps", () => {
      loadProxyShield(false);
      loadProxies();
    }, 220));
    es.addEventListener("system_changed", () => debounce("sys", () => {
      refreshSystemAndDashboard();
      loadAccounts();
      loadProxies();
      loadModels();
      emitRuntime("system_changed");
    }));
    es.addEventListener("characters_changed", () => debounce("chr", () => {
      loadCharacters().then(() => {
        renderDramaTagPicker();
        renderAnimalTagPicker();
        renderBatchCharPicker();
        emitRuntime("characters_changed");
      });
    }));
    es.addEventListener("comic_changed", () => debounce("comic", () => emitRuntime("comic_changed"), 180));
    es.addEventListener("google_accounts_changed", () => debounce("gacc", () => {
      loadGoogleAccounts();
      emitRuntime("google_accounts_changed");
    }, 160));
    es.addEventListener("scripts_changed", () => debounce("scr", () => loadSavedScripts()));
    es.addEventListener("knowledge_changed", () => debounce("knw", () => {
      loadKnowledgeSkills();
      loadKnowledgeHistory();
    }));
    es.addEventListener("batch_changed", () => debounce("bat", () => loadBatchHistory()));
    es.addEventListener("portal_tasks_changed", () => debounce("tsk", () => {
      loadPortalTasks();
      loadMediaLibrary();
    }));
    es.onerror = () => setBadge(false);
  }

  // ==================== GOOGLE FLOW WEB & GOOGLE VEO API ACCOUNTS ====================
  let googleAccountsCache = { flow_profiles: [], gemini_keys: [], stats: {}, next_cdp_port: 9322 };

  function syncVideoFlowPortInput() {
    const portEl = $("vidGoogleFlowPort");
    if (!portEl) return;
    const flows = (googleAccountsCache.flow_profiles || []).filter((x) => x.enabled !== false);
    const selId = $("vidGoogleAccountSelect")?.value || "";
    const chosen = selId ? flows.find((x) => x.id === selId) : flows[0];
    if (chosen && chosen.cdp_port) {
      portEl.value = String(chosen.cdp_port);
    } else if (!portEl.value) {
      portEl.value = String(googleAccountsCache.next_cdp_port || 9322);
    }
  }

  function syncVideoProviderUi() {
    const provider = $("vidProviderSelect")?.value || "muse";
    const isFlow = provider === "google_flow";
    const isGoogle = isFlow || provider === "google_veo";
    document.querySelectorAll(".vid-google-only").forEach((el) => el.classList.toggle("hidden", !isGoogle));
    document.querySelectorAll(".vid-flow-only").forEach((el) => el.classList.toggle("hidden", !isFlow));
    if ($("vidMuseRuntimeRow")) {
      // An hoan toan hang Muse (Tai khoan Muse + Proxy + Port 9222) khi chon Google Flow / Veo
      $("vidMuseRuntimeRow").classList.toggle("hidden", isGoogle);
    }
    const gAccSel = $("vidGoogleAccountSelect");
    if (gAccSel && isGoogle) {
      const cur = gAccSel.value;
      const list = isFlow
        ? (googleAccountsCache.flow_profiles || []).filter((x) => x.enabled !== false)
        : (googleAccountsCache.gemini_keys || []).filter((x) => x.enabled !== false);
      const emptyHint = isFlow
        ? "⚠ Chưa có Flow Profile (vào Tài khoản & Proxy)"
        : "⚠ Chưa có Gemini Key (vào Tài khoản & Proxy)";
      const portsSummary = isFlow && list.length
        ? ` · Port ${list.map((it) => it.cdp_port || 9322).join(", ")}`
        : "";
      const autoLabel = list.length
        ? `Tự động (${list.length} ${isFlow ? "Profile Flow" : "Gemini Key"}${portsSummary})`
        : emptyHint;
      gAccSel.innerHTML = `<option value="">${escapeHtml(autoLabel)}</option>` +
        list.map((it) => {
          const portTag = isFlow ? ` · Port ${it.cdp_port || 9322}` : "";
          return `<option value="${escapeHtml(it.id)}">${escapeHtml(it.label || it.id)}${escapeHtml(portTag)} (${escapeHtml(it.status || "idle")})</option>`;
        }).join("");
      if (cur && list.some((it) => it.id === cur)) gAccSel.value = cur;
    }
    if (isFlow) syncVideoFlowPortInput();
    if (typeof syncVideoPillsFromSelects === "function") syncVideoPillsFromSelects();
  }

  function gfStatusBadge(status, activeJobs) {
    if (activeJobs > 0 || status === "running") return `<span class="badge badge-java">⚙ Đang chạy (${activeJobs || 1})</span>`;
    if (status === "ready") return `<span class="badge badge-ok">✓ Sẵn sàng</span>`;
    if (status === "browser_open") return `<span class="badge badge-java">🌐 Chrome đang mở</span>`;
    if (status === "login_required") return `<span class="badge badge-warn">🔐 Cần đăng nhập Google</span>`;
    if (status === "captcha_required") return `<span class="badge badge-warn">🧩 Cần xác minh CAPTCHA</span>`;
    if (status === "browser_closed" || status === "needs_flow_tab") return `<span class="badge badge-ghost">Chưa mở tab Flow</span>`;
    if (status === "error" || status === "auth_error") return `<span class="badge badge-err">✕ Lỗi</span>`;
    return `<span class="badge badge-ghost">Chờ kiểm tra</span>`;
  }

  function renderGoogleAccountsUi() {
    const flows = googleAccountsCache.flow_profiles || [];
    const keys = googleAccountsCache.gemini_keys || [];
    const st = googleAccountsCache.stats || {};
    if ($("gfFlowCountBadge")) $("gfFlowCountBadge").textContent = `${st.flow_enabled ?? flows.length}/${flows.length} Flow Profile`;
    if ($("gfVeoCountBadge")) $("gfVeoCountBadge").textContent = `${st.veo_enabled ?? keys.length}/${keys.length} Gemini Key`;
    if ($("gfFlowPort") && !$("gfFlowPort").value && googleAccountsCache.next_cdp_port) {
      $("gfFlowPort").placeholder = `Port CDP (${googleAccountsCache.next_cdp_port})`;
    }

    const flowBox = $("gfFlowList");
    if (flowBox) {
      if (!flows.length) {
        flowBox.innerHTML = `<div class="empty-state" style="padding:14px;">Chưa có Google Flow Profile nào. Thêm profile rồi bấm <strong>Mở Chrome Flow</strong> để đăng nhập.</div>`;
      } else {
        flowBox.innerHTML = flows.map((p) => `
          <div class="gf-item" style="${p.enabled ? "" : "opacity:0.55;"}">
            <div class="gf-item-top">
              <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
                <strong>${escapeHtml(p.label || p.id)}</strong>
                <span class="badge badge-ghost">Port ${escapeHtml(String(p.cdp_port || 9322))}</span>
                ${gfStatusBadge(p.status, p.active_jobs || 0)}
              </div>
              <div class="btn-group">
                <button class="btn btn-primary btn-sm" type="button" onclick="window.__gfLaunchFlow('${escapeHtml(p.id)}')">🌐 Mở Chrome Flow</button>
                <button class="btn btn-secondary btn-sm" type="button" onclick="window.__gfTestAccount('flow','${escapeHtml(p.id)}')">✓ Kiểm tra</button>
                <button class="btn btn-ghost btn-sm" type="button" onclick="window.__gfToggleAccount('flow','${escapeHtml(p.id)}',${p.enabled ? "false" : "true"})">${p.enabled ? "Tắt" : "Bật"}</button>
                <button class="btn btn-danger btn-sm" type="button" onclick="window.__gfDeleteAccount('flow','${escapeHtml(p.id)}')">Xóa</button>
              </div>
            </div>
            <div class="gf-item-meta">
              <span>Model: <code>${escapeHtml(p.default_model || "veo-3.1-fast-generate-preview")}</code></span>
              <span>· Kết nối: Trực tiếp (không dùng proxy)</span>
            </div>
            ${p.last_error ? `<div class="gf-item-err">${escapeHtml(p.last_error)}</div>` : ""}
          </div>`).join("");
      }
    }

    const veoBox = $("gfVeoList");
    if (veoBox) {
      if (!keys.length) {
        veoBox.innerHTML = `<div class="empty-state" style="padding:14px;">Chưa có Gemini API Key nào. Dán key từ Google AI Studio để tạo video trực tiếp không cần Chrome.</div>`;
      } else {
        veoBox.innerHTML = keys.map((k) => `
          <div class="gf-item" style="${k.enabled ? "" : "opacity:0.55;"}">
            <div class="gf-item-top">
              <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
                <strong>${escapeHtml(k.label || k.id)}</strong>
                <code>${escapeHtml(k.api_key_masked || "****")}</code>
                ${gfStatusBadge(k.status, k.active_jobs || 0)}
              </div>
              <div class="btn-group">
                <button class="btn btn-secondary btn-sm" type="button" onclick="window.__gfTestAccount('veo','${escapeHtml(k.id)}')">⚡ Test Key</button>
                <button class="btn btn-ghost btn-sm" type="button" onclick="window.__gfToggleAccount('veo','${escapeHtml(k.id)}',${k.enabled ? "false" : "true"})">${k.enabled ? "Tắt" : "Bật"}</button>
                <button class="btn btn-danger btn-sm" type="button" onclick="window.__gfDeleteAccount('veo','${escapeHtml(k.id)}')">Xóa</button>
              </div>
            </div>
            <div class="gf-item-meta">
              <span>Model mặc định: <code>${escapeHtml(k.default_model || "veo-3.1-fast-generate-preview")}</code></span>
            </div>
            ${k.last_error ? `<div class="gf-item-err">${escapeHtml(k.last_error)}</div>` : ""}
          </div>`).join("");
      }
    }
    syncVideoProviderUi();
  }

  async function loadGoogleAccounts() {
    try {
      const data = await apiJson("/api/google/accounts");
      if (data && data.ok) {
        googleAccountsCache = data;
        renderGoogleAccountsUi();
      }
    } catch {
      // ignore if backend not ready
    }
  }

  if ($("vidProviderSelect")) {
    $("vidProviderSelect").addEventListener("change", () => {
      const prov = $("vidProviderSelect").value;
      const mSel = $("vidGoogleModelSelect");
      if (mSel) {
        if (prov === "google_flow" && mSel.value === "veo-3.1-fast-generate-preview") {
          mSel.value = "omni-1.2-flash";
        } else if (prov === "google_veo" && (mSel.value === "omni-1.2-flash" || mSel.value.startsWith("veo-3.1-lite"))) {
          mSel.value = "veo-3.1-fast-generate-preview";
        }
      }
      syncVideoProviderUi();
    });
  }
  if ($("vidGoogleAccountSelect")) {
    $("vidGoogleAccountSelect").addEventListener("change", () => {
      if (($("vidProviderSelect")?.value || "") === "google_flow") {
        syncVideoFlowPortInput();
      }
    });
  }
  if ($("btnVidOpenFlowBrowser")) {
    $("btnVidOpenFlowBrowser").addEventListener("click", async () => {
      const flows = (googleAccountsCache.flow_profiles || []).filter((x) => x.enabled !== false);
      const selId = $("vidGoogleAccountSelect")?.value || "";
      const typedPort = parseInt($("vidGoogleFlowPort")?.value || "0", 10) || 0;
      if (typedPort >= 9222 && typedPort <= 9299) {
        toast(`Port ${typedPort} thuộc cổng của Muse (9222–9299). Hãy dùng cổng từ 9322 trở lên!`, "err");
        return;
      }
      let target = selId ? flows.find((x) => x.id === selId) : null;
      if (!target && typedPort > 0) target = flows.find((x) => Number(x.cdp_port) === typedPort);
      if (!target) target = flows[0];
      if (!target) {
        toast("Chưa có Google Flow Profile nào. Vào Tài khoản & Proxy để thêm profile trước.", "err");
        return;
      }
      if (typedPort > 0 && Number(target.cdp_port) !== typedPort) {
        try {
          await apiJson(`/api/google/accounts/flow/${encodeURIComponent(target.id)}`, {
            method: "PATCH",
            body: JSON.stringify({ cdp_port: typedPort })
          });
        } catch (err) {
          toast("Không đổi được port Flow: " + err.message, "err");
          return;
        }
      }
      await window.__gfLaunchFlow(target.id);
    });
  }
  if ($("btnGfReload")) {
    $("btnGfReload").addEventListener("click", () => loadGoogleAccounts());
  }
  if ($("btnGfAddFlow")) {
    $("btnGfAddFlow").addEventListener("click", async () => {
      try {
        const label = $("gfFlowLabel")?.value.trim() || "";
        const cdpPort = parseInt($("gfFlowPort")?.value || "0", 10) || 0;
        if (cdpPort >= 9222 && cdpPort <= 9299) {
          toast(`Port ${cdpPort} là cổng dành riêng cho Muse (9222–9299). Google Flow dùng cổng từ 9322+!`, "err");
          return;
        }
        const defaultModel = $("gfFlowModel")?.value || "veo-3.1-fast-generate-preview";
        await apiJson("/api/google/accounts/flow", {
          method: "POST",
          body: JSON.stringify({ label, cdp_port: cdpPort, default_model: defaultModel })
        });
        if ($("gfFlowLabel")) $("gfFlowLabel").value = "";
        if ($("gfFlowPort")) $("gfFlowPort").value = "";
        await loadGoogleAccounts();
        toast("Đã thêm Google Flow Chrome Profile (trực tiếp, không proxy)!", "ok");
      } catch (err) {
        toast("Lỗi thêm Flow Profile: " + err.message, "err");
      }
    });
  }
  if ($("btnGfAddVeo")) {
    $("btnGfAddVeo").addEventListener("click", async () => {
      try {
        const label = $("gfVeoLabel")?.value.trim() || "";
        const apiKey = $("gfVeoApiKey")?.value.trim() || "";
        const defaultModel = $("gfVeoModel")?.value || "veo-3.1-fast-generate-preview";
        if (!apiKey) {
          toast("Vui lòng dán Gemini API Key trước!", "err");
          return;
        }
        await apiJson("/api/google/accounts/veo", {
          method: "POST",
          body: JSON.stringify({ label, api_key: apiKey, default_model: defaultModel })
        });
        if ($("gfVeoLabel")) $("gfVeoLabel").value = "";
        if ($("gfVeoApiKey")) $("gfVeoApiKey").value = "";
        await loadGoogleAccounts();
        toast("Đã thêm Gemini Veo API Key!", "ok");
      } catch (err) {
        toast("Lỗi thêm Gemini Key: " + err.message, "err");
      }
    });
  }

  window.__gfLaunchFlow = async (id) => {
    try {
      const res = await apiJson(`/api/google/accounts/flow/${encodeURIComponent(id)}/launch`, { method: "POST", body: "{}" });
      toast(res.message || "Đã mở cửa sổ Chrome Google Flow!", "ok");
      loadGoogleAccounts();
    } catch (err) {
      toast("Không mở được Chrome Flow: " + err.message, "err");
    }
  };
  window.__gfTestAccount = async (kind, id) => {
    try {
      toast("Đang kiểm tra kết nối Google...", "info");
      const res = await apiJson(`/api/google/accounts/${encodeURIComponent(kind)}/${encodeURIComponent(id)}/test`, {
        method: "POST",
        body: "{}"
      });
      toast(res.message || (res.ok ? "Sẵn sàng!" : "Chưa sẵn sàng"), res.ok ? "ok" : "warn");
      loadGoogleAccounts();
    } catch (err) {
      toast("Lỗi kiểm tra: " + err.message, "err");
    }
  };
  window.__gfToggleAccount = async (kind, id, enabled) => {
    try {
      await apiJson(`/api/google/accounts/${encodeURIComponent(kind)}/${encodeURIComponent(id)}`, {
        method: "PATCH",
        body: JSON.stringify({ enabled: !!enabled })
      });
      loadGoogleAccounts();
    } catch (err) {
      toast("Lỗi cập nhật: " + err.message, "err");
    }
  };
  window.__gfDeleteAccount = async (kind, id) => {
    try {
      await apiJson(`/api/google/accounts/${encodeURIComponent(kind)}/${encodeURIComponent(id)}`, { method: "DELETE" });
      toast("Đã xóa tài khoản Google.", "ok");
      loadGoogleAccounts();
    } catch (err) {
      toast("Lỗi xóa: " + err.message, "err");
    }
  };

  function applyVideoChatCleanupCheckboxes(enabled) {
    const val = enabled !== false;
    if ($("vidAutoDeleteChat")) $("vidAutoDeleteChat").checked = val;
    if ($("cmAnimAutoDeleteChat")) $("cmAnimAutoDeleteChat").checked = val;
  }

  async function loadVideoChatCleanupSetting() {
    try {
      const res = await apiJson("/api/video/chat-cleanup-setting");
      applyVideoChatCleanupCheckboxes(res?.auto_delete_video_chat !== false);
    } catch (_) {
    }
  }

  async function saveVideoChatCleanupSetting(enabled) {
    const val = !!enabled;
    applyVideoChatCleanupCheckboxes(val);
    try {
      const res = await apiJson("/api/video/chat-cleanup-setting", {
        method: "POST",
        body: JSON.stringify({ enabled: val })
      });
      applyVideoChatCleanupCheckboxes(res?.auto_delete_video_chat !== false);
      toast(
        val
          ? "🧹 Đã BẬT tự xóa đoạn chat sau khi nhận video (Google Flow + Muse AI)."
          : "Đã TẮT tự xóa đoạn chat sau khi nhận video.",
        "info"
      );
    } catch (err) {
      toast("Không lưu được cài đặt tự xóa chat: " + err.message, "err");
      loadVideoChatCleanupSetting();
    }
  }

  window.__videoChatCleanup = {
    load: loadVideoChatCleanupSetting,
    save: saveVideoChatCleanupSetting,
    syncUi: applyVideoChatCleanupCheckboxes
  };

  if ($("vidAutoDeleteChat")) {
    $("vidAutoDeleteChat").addEventListener("change", (ev) => {
      saveVideoChatCleanupSetting(!!ev.target.checked);
    });
  }

  // ==================== PROXY SHIELD & GATEKEEPER CONTROLLER ====================
  let proxyShieldFormInitialized = false;

  function applyProxyShieldSettingsToUi(s) {
    if (!s) return;
    if ($("psGatekeeperMode")) $("psGatekeeperMode").value = s.gatekeeperMode || "region_clean";
    if ($("psAllowedCountries")) $("psAllowedCountries").value = s.allowedCountries != null ? s.allowedCountries : "US,CA";
    if ($("psMaxLatencyMs")) $("psMaxLatencyMs").value = String(s.maxLatencyMs != null ? s.maxLatencyMs : 3500);
    if ($("psWebrtcMode")) $("psWebrtcMode").value = s.webrtcMode || "native_engine";
    if ($("psFailoverThreshold")) $("psFailoverThreshold").value = String(s.failoverThreshold != null ? s.failoverThreshold : 3);
    if ($("psKillSwitch")) $("psKillSwitch").checked = s.killSwitch !== false;
    if ($("psStrictKillSwitch")) $("psStrictKillSwitch").checked = !!s.strictKillSwitch;
    if ($("psAutoFailover")) $("psAutoFailover").checked = s.autoFailover !== false;
    if ($("psSpoofTimezone")) $("psSpoofTimezone").checked = s.spoofTimezone !== false;
    if ($("psSpoofLanguage")) $("psSpoofLanguage").checked = s.spoofLanguage !== false;
    if ($("psSpoofGeolocation")) $("psSpoofGeolocation").checked = s.spoofGeolocation !== false;
    if ($("psFingerprintNoise")) $("psFingerprintNoise").checked = !!s.fingerprintNoise;
  }

  function renderProxyShieldSessions(sessions) {
    const listEl = $("psSessionsList");
    const cntBadge = $("psSessionCountBadge");
    const list = Array.isArray(sessions) ? sessions : [];
    const activeCount = list.filter((x) => x.activeProtection && x.cdpConnected).length;
    if (cntBadge) {
      cntBadge.textContent = `${activeCount} phiên đang bảo vệ`;
    }
    if (!listEl) return;
    if (!list.length) {
      listEl.innerHTML = `<div class="empty-state" style="padding:12px;">Chưa có phiên trình duyệt Muse nào đang chạy. Bấm 🌐 Browser để khởi chạy với bảo vệ 4 lớp.</div>`;
      return;
    }
    listEl.innerHTML = list.map((s) => {
      const geo = s.geo || {};
      const gate = s.gatekeeper || {};
      const relay = s.relay || {};
      const isOn = !!s.activeProtection;
      const alive = !!s.cdpConnected;
      const statusPill = isOn && alive
        ? `<span class="ps-pill ps-pill-pass">🛡️ Đang bảo vệ</span>`
        : (!alive ? `<span class="ps-pill">Đã đóng</span>` : `<span class="ps-pill ps-pill-warn">Đã tắt bảo vệ</span>`);
      return `
        <div class="ps-session-card ${isOn && alive ? "is-protected" : ""}">
          <div class="ps-session-head">
            <div>
              <strong>${escAccHtml(s.profile || "")}</strong>
              <span class="muted" style="font-size:11.5px;margin-left:6px;">${escAccHtml(s.browserName || "Chrome")} · CDP :${s.cdpPort} · Relay :${s.relayPort || "--"}</span>
            </div>
            ${statusPill}
          </div>
          <div class="ps-session-meta">
            <span class="ps-pill">IP: ${escAccHtml(geo.ip || "--")} (${escAccHtml(geo.countryCode || "--")})</span>
            ${geo.rdapCountry ? `<span class="ps-pill">RDAP:${escAccHtml(geo.rdapCountry)}</span>` : ""}
            ${geo.edgeCountry ? `<span class="ps-pill">CF:${escAccHtml(geo.edgeCountry)}</span>` : ""}
            ${gate.qualityScore != null ? `<span class="ps-pill ${gate.passed ? "ps-pill-pass" : "ps-pill-block"}">${gate.passed ? "PASS" : "BLOCK"} ${gate.qualityScore}</span>` : ""}
            <span class="ps-pill">Tunnels: ${relay.totalTunnels || 0} · Chặn KS: ${relay.blockedByKillSwitch || 0}</span>
            ${s.failoverCount ? `<span class="ps-pill ps-pill-warn" title="${escAccHtml(s.lastFailoverMessage || "")}">⚡ Failover ×${s.failoverCount}</span>` : ""}
          </div>
          ${s.lastFailoverMessage ? `<div class="muted" style="font-size:11.5px;">${escAccHtml(s.lastFailoverMessage)}</div>` : ""}
          <div class="btn-group">
            <button class="btn btn-primary btn-sm" type="button" onclick="window.__psCheckTab('${escAccHtml(s.profile)}', this)" ${!alive ? "disabled" : ""}>🛡️ Kiểm tra rò rỉ</button>
            <button class="btn btn-secondary btn-sm" type="button" onclick="window.__psRefreshGeo('${escAccHtml(s.profile)}', this)">↻ Quét lại GeoIP</button>
            <button class="btn btn-danger btn-sm" type="button" onclick="window.__psDeactivate('${escAccHtml(s.profile)}', this)" ${!isOn ? "disabled" : ""}>⏹ Tắt bảo vệ</button>
          </div>
        </div>`;
    }).join("");
  }

  function renderCookieVideoShieldBanner(cv) {
    lastCookieVideoShield = cv || null;
    if (typeof updateVideoComposerSummary === "function") updateVideoComposerSummary();
    if (typeof updateSvEngineSummary === "function") updateSvEngineSummary();
    if (typeof updateImgAdvancedSummary === "function") updateImgAdvancedSummary();
    const bar = $("psCookieVideoBanner");
    const badge = $("psCookieVideoLayersBadge");
    const summary = $("psCookieVideoSummary");
    const pills = $("psCookieVideoPills");
    if (!bar || !cv) return;
    const ready = !!cv.readyForVideo;
    const ks = cv.killSwitch !== false;
    const gkOff = cv.gatekeeperMode === "off";
    const cleanP = Number(cv.cleanAliveProxies || 0);
    const totalP = Number(cv.totalAliveProxies || 0);
    const deepP = Number(cv.deepScannedAlive || 0);
    const accTot = Number(cv.videoAccountsTotal || 0);
    const accProt = Number(cv.videoAccountsProtected || 0);
    const accSwap = Number(cv.videoAccountsAutoSwapReady || 0);

    bar.classList.toggle("is-blocked", !ready);
    if (badge) {
      badge.textContent = ready
        ? (gkOff ? "5/6 (Gatekeeper TẮT)" : "6/6 BẢO VỆ TOÀN DIỆN")
        : "⛔ KILL-SWITCH ĐANG CHẶN";
      badge.className = `ps-pill ${ready ? (gkOff ? "ps-pill-warn" : "ps-pill-pass") : "ps-pill-block"}`;
    }
    if (summary) {
      if (!ready) {
        summary.textContent = `0/${totalP} proxy sống đạt Gatekeeper · Kill-Switch sẽ chặn tạo video để không lộ IP VN.`;
      } else {
        const swapNote = accSwap > 0 ? ` (+${accSwap} tự đổi proxy sạch khi chạy)` : "";
        summary.textContent = `Proxy sạch: ${cleanP}/${totalP} (đã quét sâu: ${deepP}) · TK Video sẵn sàng: ${accProt + accSwap}/${accTot}${swapNote}`;
      }
    }
    if (pills) {
      const p1Cls = gkOff ? "ps-pill-warn" : (cleanP > 0 ? "ps-pill-pass" : "ps-pill-block");
      const p2Cls = ks ? "ps-pill-pass" : "ps-pill-warn";
      const p4Cls = cv.alignedHeaders !== false ? "ps-pill-pass" : "ps-pill-warn";
      pills.innerHTML = [
        `<span class="ps-pill ${p1Cls}">1. Gatekeeper Exit/RDAP/CF (${cleanP} sạch)</span>`,
        `<span class="ps-pill ${p2Cls}">2. Kill-Switch: ${ks ? "Fail-Closed" : "Tắt"}</span>`,
        `<span class="ps-pill ps-pill-pass">3. Remote DNS (socks5h/4a)</span>`,
        `<span class="ps-pill ${p4Cls}">4. Header/RPC Lang khớp GeoIP</span>`,
        `<span class="ps-pill ps-pill-pass">5. Chrome 135 UA + Sec-CH-UA</span>`,
        `<span class="ps-pill ps-pill-pass">6. Zero WebRTC/UDP (TCP WSS)</span>`
      ].join("");
    }
  }

  async function loadProxyShield(forceFormSync = false) {
    try {
      const data = await apiJson("/api/proxy-shield/status");
      const s = data.settings || {};
      if (!proxyShieldFormInitialized || forceFormSync) {
        applyProxyShieldSettingsToUi(s);
        proxyShieldFormInitialized = true;
      }
      const modeBadge = $("psModeBadge");
      if (modeBadge) {
        const labelMap = {
          region_clean: `Sạch vùng (${s.allowedCountries || "mọi nước ngoài VN"})`,
          strict_residential: `Siêu sạch Residential (${s.allowedCountries || "US,CA"})`,
          off: "Gatekeeper TẮT"
        };
        modeBadge.textContent = labelMap[s.gatekeeperMode] || s.gatekeeperMode || "Sạch vùng";
        modeBadge.className = `badge ${s.gatekeeperMode === "off" ? "badge-warn" : "badge-ok"}`;
      }
      const batchBadge = $("psBatchBadge");
      if (batchBadge) {
        if (data.batchRunning) {
          batchBadge.textContent = `⏳ Đang quét sâu ${data.batchDone || 0}/${data.batchTotal || 0}...`;
          batchBadge.classList.remove("hidden");
        } else {
          batchBadge.classList.add("hidden");
        }
      }
      renderCookieVideoShieldBanner(data.cookieVideoShield);
      renderProxyShieldSessions(data.sessions || []);
    } catch {
      // ignore if offline
    }
  }

  async function saveProxyShieldSettings() {
    const btn = $("btnPsSave");
    if (btn) btn.disabled = true;
    try {
      const payload = {
        gatekeeperMode: $("psGatekeeperMode")?.value || "region_clean",
        allowedCountries: $("psAllowedCountries")?.value || "",
        maxLatencyMs: parseInt($("psMaxLatencyMs")?.value || "3500", 10) || 0,
        webrtcMode: $("psWebrtcMode")?.value || "native_engine",
        failoverThreshold: parseInt($("psFailoverThreshold")?.value || "3", 10) || 3,
        killSwitch: !!$("psKillSwitch")?.checked,
        strictKillSwitch: !!$("psStrictKillSwitch")?.checked,
        autoFailover: !!$("psAutoFailover")?.checked,
        spoofTimezone: !!$("psSpoofTimezone")?.checked,
        spoofLanguage: !!$("psSpoofLanguage")?.checked,
        spoofGeolocation: !!$("psSpoofGeolocation")?.checked,
        fingerprintNoise: !!$("psFingerprintNoise")?.checked
      };
      const res = await apiJson("/api/proxy-shield/settings", {
        method: "PUT",
        body: JSON.stringify(payload)
      });
      toast(res.message || "Đã lưu cấu hình Proxy Shield!", "ok");
      await loadProxyShield(true);
      loadProxies();
    } catch (err) {
      toast("Lưu cấu hình Proxy Shield lỗi: " + err.message, "err");
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  async function triggerProxyShieldScanAll(btn) {
    if (btn) btn.disabled = true;
    try {
      const res = await apiJson("/api/proxy-shield/scan-all", {
        method: "POST",
        body: JSON.stringify({ force: true })
      });
      toast(res.message || "Đã bắt đầu quét sâu tất cả Proxy!", "ok");
      loadProxyShield(false);
    } catch (err) {
      toast("Lỗi quét sâu: " + err.message, "err");
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  if ($("btnPsSave")) $("btnPsSave").addEventListener("click", saveProxyShieldSettings);
  if ($("btnPsScanAll")) $("btnPsScanAll").addEventListener("click", () => triggerProxyShieldScanAll($("btnPsScanAll")));
  if ($("btnDeepScanProxiesTop")) $("btnDeepScanProxiesTop").addEventListener("click", () => triggerProxyShieldScanAll($("btnDeepScanProxiesTop")));

  window.__scanProxyDeep = async (proxyId, btn) => {
    const oldText = btn ? btn.textContent : "";
    if (btn) { btn.disabled = true; btn.textContent = "⏳..."; }
    try {
      const res = await apiJson("/api/proxy-shield/scan", {
        method: "POST",
        body: JSON.stringify({ proxyId, force: true })
      });
      const g = res.gatekeeper || {};
      const geo = res.geo || {};
      const msg = res.ok
        ? `Quét sâu xong: ${geo.ip || ""} (${geo.countryCode || "?"} · RDAP:${geo.rdapCountry || "?"} · CF:${geo.edgeCountry || "?"}) — ${g.passed ? "PASS" : "BLOCK"} ${g.qualityScore || 0}/100`
        : `Quét sâu thất bại: ${res.error || "Không kết nối được"}`;
      toast(msg, res.ok && g.passed ? "ok" : "err");
      loadProxies();
    } catch (err) {
      toast("Quét sâu lỗi: " + err.message, "err");
    } finally {
      if (btn && btn.isConnected) { btn.disabled = false; btn.textContent = oldText; }
    }
  };

  window.__launchProxyBrowser = async (proxyId, btn) => {
    const oldText = btn ? btn.textContent : "";
    if (btn) { btn.disabled = true; btn.textContent = "⏳..."; }
    try {
      const port = parseInt($("vidBrowserPort")?.value?.trim() || "9222", 10) || 9222;
      const res = await launchMuseBrowserWithGatekeeper({ port, url: "https://muse.ai", proxyId });
      if (res && !res.cancelled) {
        toast(res.message || "Đã mở Chrome Muse với bảo vệ 4 lớp!", "ok");
        loadProxyShield(false);
        loadProxies();
      }
    } catch (err) {
      toast("Không mở được Browser: " + err.message, "err");
    } finally {
      if (btn && btn.isConnected) { btn.disabled = false; btn.textContent = oldText; }
    }
  };

  window.__psCheckTab = async (profile, btn) => {
    if (btn) btn.disabled = true;
    try {
      const res = await apiJson("/api/proxy-shield/sessions/check-tab", {
        method: "POST",
        body: JSON.stringify({ profile })
      });
      toast(res.message || "Đã mở tab kiểm tra rò rỉ!", res.ok ? "ok" : "err");
    } catch (err) {
      toast("Lỗi mở tab kiểm tra: " + err.message, "err");
    } finally {
      if (btn && btn.isConnected) btn.disabled = false;
    }
  };

  window.__psRefreshGeo = async (profile, btn) => {
    if (btn) btn.disabled = true;
    try {
      const res = await apiJson("/api/proxy-shield/sessions/refresh-geo", {
        method: "POST",
        body: JSON.stringify({ profile })
      });
      toast(res.ok ? "Đã quét lại GeoIP & đồng bộ CDP!" : (res.error || "Quét lại thất bại"), res.ok ? "ok" : "err");
      loadProxyShield(false);
    } catch (err) {
      toast("Lỗi quét lại GeoIP: " + err.message, "err");
    } finally {
      if (btn && btn.isConnected) btn.disabled = false;
    }
  };

  window.__psDeactivate = async (profile, btn) => {
    if (btn) btn.disabled = true;
    try {
      const res = await apiJson("/api/proxy-shield/sessions/deactivate", {
        method: "POST",
        body: JSON.stringify({ profile, reloadTabs: true })
      });
      toast(res.message || "Đã tắt bảo vệ & khôi phục gốc!", "ok");
      loadProxyShield(false);
    } catch (err) {
      toast("Lỗi tắt bảo vệ: " + err.message, "err");
    } finally {
      if (btn && btn.isConnected) btn.disabled = false;
    }
  };

  // Khởi tạo ban đầu
  connectRuntimeEvents();
  refreshSystemAndDashboard();
  loadWorkspaceState();
  loadGoogleAccounts();
  loadVideoChatCleanupSetting();
  loadProxyShield(true);
  setInterval(refreshSystemAndDashboard, 10000);
})();
