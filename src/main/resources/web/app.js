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
    if (tabId === "video") loadVideoSelectors();
    if (tabId === "characters") loadCharacters();
    if (tabId === "knowledge") { loadKnowledgeSkills(); loadKnowledgeHistory(); }
    if (tabId === "script-video") { loadCharacters(); loadScriptVideoSelectors(); loadSavedScripts(); }
    if (tabId === "drama") { loadCharacters().then(renderDramaTagPicker); }
    if (tabId === "animal-comedy") { loadCharacters().then(renderAnimalTagPicker); }
    if (tabId === "comic") { loadCharacters(); }
    if (tabId === "batch") { loadCharacters().then(renderBatchCharPicker); loadBatchVoices(); loadBatchHistory(); }
    if (tabId === "tts" && state.voices.length === 0) loadVoices();
    if (tabId === "accounts") { loadAccounts(); loadProxies(); loadFreeProxies(); }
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

  // --- 3. Tạo Ảnh AI ---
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
      if (res.prompt) $("imgPrompt").value = res.prompt;
      toast("Đã gợi ý ý tưởng tạo ảnh!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ AI gợi ý ý tưởng";
    }
  });

  $("imageForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = $("imgSubmitBtn");
    btn.disabled = true;
    $("imgStatusText").textContent = "Đang tạo ảnh...";
    startProgress("img", "Đang gửi yêu cầu tạo ảnh tới Muse AI...", 12);

    try {
      const basePrompt = $("imgPrompt").value.trim();
      const styleAddon = $("imgStylePreset")?.value?.trim() || "";
      const finalPrompt = styleAddon && !basePrompt.includes(styleAddon)
        ? `${basePrompt}. Style: ${styleAddon}`
        : basePrompt;
      const res = await apiJson("/api/images/generations", {
        method: "POST",
        body: JSON.stringify({
          model: "muse-image",
          prompt: finalPrompt,
          aspect_ratio: $("imgSize").value,
          n: parseInt($("imgCount").value, 10),
          response_format: "url"
        })
      });

      const items = res.data || [];
      if (!items.length) {
        $("imgGallery").innerHTML = `<div class="empty-state">Không có ảnh trả về.</div>`;
      } else {
        $("imgGallery").innerHTML = items.map((item, idx) => {
          const url = item.url || (item.b64_json ? `data:image/png;base64,${item.b64_json}` : "");
          return `
            <div class="media-item">
              <img src="${url}" alt="Ảnh AI ${idx + 1}" />
              <div class="media-item-foot">
                <span>Ảnh #${idx + 1}</span>
                <a class="btn btn-secondary btn-sm" href="${url}" download="muse-image-${idx + 1}.png">Tải về</a>
              </div>
            </div>`;
        }).join("");
      }
      $("imgStatusText").textContent = `Hoàn tất (${items.length} ảnh)`;
      finishProgress("img", true, `Hoàn tất (${items.length} ảnh)`);
      const urls = items.map((item) => item.url || (item.b64_json ? `data:image/png;base64,${item.b64_json}` : ""));
      saveWorkspaceState({
        image: {
          prompt: $("imgPrompt").value.trim(),
          urls
        }
      });
      if (urls[0]) recordPortalTask("Tạo Ảnh AI", "image", $("imgPrompt").value.trim(), urls[0]);
      toast("Tạo ảnh thành công!", "ok");
    } catch (err) {
      $("imgStatusText").textContent = "Thất bại";
      finishProgress("img", false, "Lỗi tạo ảnh: " + err.message);
      toast("Lỗi tạo ảnh: " + err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  // --- 4. Tạo Video AI ---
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
      if (res.prompt) $("vidPrompt").value = res.prompt;
      toast("Đã gợi ý ý tưởng tạo video!", "ok");
    } catch (err) { toast(err.message, "err"); } finally {
      btn.disabled = false;
      btn.textContent = "✨ AI gợi ý ý tưởng";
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
      accSel.innerHTML = `<option value="">Tự động (chỉ TK Tạo Video)</option>` +
        accounts.map((a) => `<option value="${a.id}">${a.label || a.id} (${a.status || "?"})</option>`).join("");
      if (curAcc && accounts.some((a) => a.id === curAcc)) accSel.value = curAcc;

      const prxSel = $("vidProxySelect");
      const curPrx = prxSel.value;
      const proxies = (prxData.proxies || []).filter((p) => p.status === "alive");
      prxSel.innerHTML = `<option value="">Tự động (rảnh + nhanh nhất)</option>` +
        proxies.map((p) => `<option value="${p.id}">${p.proxy_masked} (${p.latency_ms} ms${p.country ? " · " + p.country : ""})</option>`).join("");
      if (curPrx && proxies.some((p) => p.id === curPrx)) prxSel.value = curPrx;
    } catch {
      // ignore
    }
  }

  $("btnVidOpenBrowser").addEventListener("click", async () => {
    const btn = $("btnVidOpenBrowser");
    btn.disabled = true;
    try {
      const port = parseInt($("vidBrowserPort").value.trim(), 10) || 9222;
      const accountId = $("vidAccountSelect").value;
      const proxyId = $("vidProxySelect").value;
      const res = await apiJson("/api/browser/launch", {
        method: "POST",
        body: JSON.stringify({ port, url: "https://muse.ai", accountId, proxyId })
      });
      toast(res.message || `Đã mở Browser trên port ${port}`, "ok");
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
      const res = await apiJson("/api/browser/launch", {
        method: "POST",
        body: JSON.stringify({ port, url: lastVideoSessionUrl, accountId, proxyId })
      });
      toast(res.message || "Đã mở đoạn chat trên Browser!", "ok");
    } catch (err) {
      toast("Không mở được Browser: " + err.message, "err");
    }
  });

  $("btnVidRetry").addEventListener("click", () => {
    $("videoForm").requestSubmit();
  });

  async function pollVideoTaskById(taskId, promptVal, accountId) {
    const btn = $("vidSubmitBtn");
    const poll = async () => {
      const status = await apiJson(`/api/videos/${taskId}`);
      const pct = status.progress ?? 0;
      $("vidProgressBox").classList.remove("hidden");
      $("vidProgressPct").textContent = `${pct}%`;
      $("vidProgressFill").style.width = `${Math.max(5, pct)}%`;
      $("vidProgressText").textContent = `Trạng thái: ${status.status || "đang xử lý"}`;

      if (status.session_id) {
        lastVideoSessionUrl = `https://muse.ai/c/${status.session_id}`;
        lastVideoAccountId = status.account_id || accountId || "";
        $("vidSessionMeta").textContent = `Session: ${status.session_id}` +
          (status.account_label ? ` · Tài khoản: ${status.account_label}` : "");
        $("vidSessionMeta").classList.remove("hidden");
        $("vidSessionActions").classList.remove("hidden");
      }

      if (status.status === "completed" || status.status === "succeeded") {
        const videoUrl = status.url || status?.data?.[0]?.url || "";
        if (videoUrl) {
          $("vidStage").innerHTML = `<video controls autoplay src="${videoUrl}"></video>`;
          recordPortalTask("Tạo Video AI", "video", promptVal, videoUrl);
        }
        saveWorkspaceState({
          video: {
            prompt: promptVal,
            duration: $("vidDuration")?.value || "5",
            aspect: $("vidAspect")?.value || "16:9",
            port: $("vidBrowserPort")?.value || "9222",
            accountId: $("vidAccountSelect")?.value || "",
            proxyId: $("vidProxySelect")?.value || "",
            lastTaskId: "",
            lastVideoUrl: videoUrl,
            lastSessionUrl: lastVideoSessionUrl,
            lastAccountId: lastVideoAccountId
          }
        });
        toast("Video đã hoàn tất!", "ok");
        btn.disabled = false;
        return;
      }
      if (status.status === "failed" || status.status === "error") {
        const errDetail = status.error || "Tạo video thất bại";
        $("vidProgressText").textContent = "Thất bại: " + errDetail;
        $("vidStage").innerHTML = `<div class="empty-state" style="color:var(--danger);">${errDetail}</div>`;
        $("vidSessionActions").classList.remove("hidden");
        saveWorkspaceState({ video: { prompt: promptVal, lastTaskId: "", lastSessionUrl: lastVideoSessionUrl, lastAccountId: lastVideoAccountId } });
        throw new Error(errDetail);
      }
      setTimeout(() => poll().catch((err) => {
        toast(err.message, "err");
        btn.disabled = false;
      }), 3000);
    };
    await poll();
  }

  $("videoForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = $("vidSubmitBtn");
    btn.disabled = true;
    $("vidProgressBox").classList.remove("hidden");
    $("vidProgressText").textContent = "Đang gửi yêu cầu tạo video...";
    $("vidProgressPct").textContent = "0%";
    $("vidProgressFill").style.width = "5%";
    $("vidSessionActions").classList.add("hidden");
    $("vidSessionMeta").classList.add("hidden");

    const promptVal = $("vidPrompt").value.trim();
    const accountId = $("vidAccountSelect").value;
    const proxyId = $("vidProxySelect").value;

    try {
      const vidResp = await fetch("/api/videos/generations", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          model: "muse-video",
          prompt: promptVal,
          duration: parseInt($("vidDuration").value, 10),
          aspect_ratio: $("vidAspect").value,
          account_id: accountId || undefined,
          proxy_id: proxyId || undefined
        })
      });
      const autoProxy = vidResp.headers.get("X-Auto-Proxy");
      const vidText = await vidResp.text();
      const task = vidText ? JSON.parse(vidText) : {};
      if (!vidResp.ok) {
        throw new Error(task?.error?.message || task?.error || task?.detail || `Lỗi HTTP ${vidResp.status}`);
      }
      if (autoProxy) {
        toast(`Đang dùng: ${autoProxy}`, "info");
      }

      const taskId = task.id || task.task_id;
      if (!taskId) {
        throw new Error("Không nhận được mã tác vụ video.");
      }

      saveWorkspaceState({
        video: {
          prompt: promptVal,
          duration: $("vidDuration").value,
          aspect: $("vidAspect").value,
          port: $("vidBrowserPort").value,
          accountId,
          proxyId,
          lastTaskId: taskId
        }
      });

      setTimeout(() => pollVideoTaskById(taskId, promptVal, accountId).catch((err) => {
        toast(err.message, "err");
        btn.disabled = false;
      }), 2500);
    } catch (err) {
      toast("Lỗi tạo video: " + err.message, "err");
      $("vidSessionActions").classList.remove("hidden");
      btn.disabled = false;
    }
  });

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

  // --- 4c. Video Kịch Bản ---
  const selectedSvTags = new Set();
  let currentScriptPlan = null;
  let savedScriptsCache = [];

  async function loadSavedScripts() {
    try {
      const data = await apiJson("/api/script-video/saved");
      savedScriptsCache = data.scripts || [];
      const box = $("svSavedList");
      if (!savedScriptsCache.length) {
        box.innerHTML = `<span class="muted">Chưa có kịch bản nào được lưu.</span>`;
        return;
      }
      box.innerHTML = savedScriptsCache.map((s, idx) => `
        <span class="tag-chip">
          <span onclick="window.__loadSavedScript(${idx})" style="cursor:pointer;">
            <strong>${s.movieTitle}</strong> · ${s.genre || "Chính kịch"} (${s.episodeCount || 1} tập · ${s.episodeDuration || "1p"})
          </span>
          <button class="btn btn-ghost btn-sm" style="padding:2px 6px;" onclick="window.__deleteSavedScript('${s.id}')" title="Xóa">✕</button>
        </span>`).join("");
    } catch {
      // ignore
    }
  }

  window.__loadSavedScript = (idx) => {
    const s = savedScriptsCache[idx];
    if (!s) return;
    $("svSavedId").value = s.id || "";
    $("svMovieTitle").value = s.movieTitle || "";
    if (s.genre) $("svGenre").value = s.genre;
    if (s.episodeCount) $("svEpisodeCount").value = String(s.episodeCount);
    if (s.episodeDuration) $("svEpDuration").value = s.episodeDuration;
    if (s.aspectRatio) $("svAspectRatio").value = s.aspectRatio;
    $("svMessage").value = s.message || "";
    $("svCustomChars").value = s.customCharacters || "";
    $("svConsistencyGuide").value = s.consistencyGuide || "";
    selectedSvTags.clear();
    for (const t of (s.selectedTags || [])) selectedSvTags.add(t);
    renderScriptTagPicker();
    if (s.plan) {
      currentScriptPlan = s.plan;
      renderScriptReview(currentScriptPlan);
    }
    toast(`Đã tải kịch bản "${s.movieTitle}"!`, "ok");
  };

  window.__deleteSavedScript = async (id) => {
    try {
      await apiJson(`/api/script-video/saved/${id}`, { method: "DELETE" });
      toast("Đã xóa kịch bản đã lưu.", "ok");
      loadSavedScripts();
    } catch (err) { toast(err.message, "err"); }
  };

  $("btnSvReloadSaved").addEventListener("click", loadSavedScripts);

  $("btnSvSaveScript").addEventListener("click", async () => {
    const movieTitle = $("svMovieTitle").value.trim();
    if (!movieTitle) {
      toast("Vui lòng nhập TÊN PHIM trước khi lưu.", "err");
      return;
    }
    try {
      const res = await apiJson("/api/script-video/saved", {
        method: "POST",
        body: JSON.stringify({
          id: $("svSavedId").value,
          movieTitle,
          genre: $("svGenre").value,
          episodeCount: parseInt($("svEpisodeCount").value, 10),
          episodeDuration: $("svEpDuration").value,
          aspectRatio: $("svAspectRatio").value,
          message: $("svMessage").value.trim(),
          selectedTags: Array.from(selectedSvTags),
          customCharacters: $("svCustomChars").value.trim(),
          consistencyGuide: $("svConsistencyGuide").value.trim(),
          plan: currentScriptPlan || undefined
        })
      });
      if (res.script?.id) $("svSavedId").value = res.script.id;
      toast(`Đã lưu kịch bản "${movieTitle}"!`, "ok");
      loadSavedScripts();
    } catch (err) {
      toast("Lỗi lưu kịch bản: " + err.message, "err");
    }
  });

  async function loadScriptVideoSelectors() {
    try {
      const [accData, prxData] = await Promise.all([
        apiJson("/api/admin/accounts").catch(() => ({ accounts: [] })),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] }))
      ]);
      const accSel = $("svAccountSelect");
      const curAcc = accSel.value;
      const accounts = (accData.accounts || []).filter((a) => a.enabled !== false && isVideoAccount(a));
      accSel.innerHTML = `<option value="">Tự động (chỉ TK Tạo Video)</option>` +
        accounts.map((a) => `<option value="${a.id}">${a.label || a.id} (${a.status || "?"})</option>`).join("");
      if (curAcc && accounts.some((a) => a.id === curAcc)) accSel.value = curAcc;

      const prxSel = $("svProxySelect");
      const curPrx = prxSel.value;
      const proxies = (prxData.proxies || []).filter((p) => p.status === "alive");
      prxSel.innerHTML = `<option value="">Tự động (rảnh + nhanh nhất)</option>` +
        proxies.map((p) => `<option value="${p.id}">${p.proxy_masked} (${p.latency_ms} ms${p.country ? " · " + p.country : ""})</option>`).join("");
      if (curPrx && proxies.some((p) => p.id === curPrx)) prxSel.value = curPrx;
    } catch {
      // ignore
    }
  }

  function renderScriptTagPicker() {
    const box = $("svTagPicker");
    if (!vaultCharacters.length) {
      box.innerHTML = `<span class="muted">Kho Nhân Vật đang trống — Muse AI sẽ tự sáng tạo nhân vật nếu bạn chưa thêm.</span>`;
      return;
    }
    box.innerHTML = vaultCharacters.map((ch) => `
      <span class="tag-chip ${selectedSvTags.has(ch.tag) ? "selected" : ""}" data-tag="${ch.tag}">
        <strong>${ch.tag}</strong> · ${ch.name} (${ch.category})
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
    $("svConsistencyGuide").value = lines.join("\n");
  }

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

  $("scriptVideoForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = $("svPlanBtn");
    btn.disabled = true;
    btn.textContent = "⏳ Muse AI đang lên kịch bản & tạo ảnh...";
    startProgress("sv", "Đang lên kịch bản & tạo ảnh nhân vật...", 12);
    try {
      const res = await apiJson("/api/script-video/plan", {
        method: "POST",
        body: JSON.stringify({
          movieTitle: $("svMovieTitle").value.trim(),
          genre: $("svGenre").value,
          episodeCount: parseInt($("svEpisodeCount").value, 10),
          episodeDuration: $("svEpDuration").value,
          aspectRatio: $("svAspectRatio").value,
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
      renderScriptReview(currentScriptPlan);
      finishProgress("sv", true, "Đã lên kịch bản & ảnh xong!");
      toast("Đã lên kịch bản & ảnh xong! Vui lòng duyệt trước khi tạo video.", "ok");
    } catch (err) {
      finishProgress("sv", false, "Lỗi: " + err.message);
      toast("Lỗi lên kịch bản: " + err.message, "err");
    } finally {
      btn.disabled = false;
      btn.textContent = "✨ Lên Kịch Bản & Chuẩn Bị Duyệt";
    }
  });

  function renderScriptReview(plan) {
    $("svReviewSection").classList.remove("hidden");
    $("svReviewTitle").textContent = `Duyệt kịch bản: ${plan.movieTitle || ""}`;

    const chars = plan.characters || [];
    $("svReviewChars").innerHTML = chars.map((ch, idx) => `
      <div class="char-card">
        ${ch.imageUrl
          ? `<img src="${ch.imageUrl}" alt="${ch.name}" style="cursor:pointer;" onclick="window.__openPlanCharDetail(${idx})" title="Bấm để xem ảnh &amp; giới thiệu chi tiết" />`
          : `<div class="empty-state" style="cursor:pointer;" onclick="window.__openPlanCharDetail(${idx})">Chưa có ảnh</div>`}
        <div style="display:flex;justify-content:space-between;align-items:center;">
          <strong>${ch.name}</strong>
          <span class="badge badge-java">${ch.tag}</span>
        </div>
        ${!ch.fromVault ? `<button class="btn btn-secondary btn-sm" onclick="window.__saveAiCharToVault(${idx})">💾 Lưu vào Kho Nhân Vật</button>` : `<span class="badge badge-ok">Đã có trong Kho</span>`}
      </div>`).join("");

    const episodes = plan.episodes || [];
    $("svEpisodesContainer").innerHTML = episodes.map((ep, epIdx) => {
      const scenes = ep.scenes || [];
      return `
        <div class="episode-box" data-ep="${epIdx}">
          <div class="card-header">
            <div>
              <strong>Tập ${ep.episodeNumber || epIdx + 1}: ${ep.title || ""}</strong>
              <div class="muted">Thẻ đầu: ${ep.titleCard || ""} · Câu cuối: ${ep.hookEnd || ""}</div>
            </div>
            <div class="btn-group">
              <button class="btn btn-ghost btn-sm" onclick="window.__downloadEpSrt(${epIdx})">⬇ Tải .srt</button>
              <button class="btn btn-secondary btn-sm" onclick="window.__mergeEpVideos(${epIdx})">🎞️ Ghép tập (ffmpeg)</button>
              <button class="btn btn-primary btn-sm" onclick="window.__renderAllScenes(${epIdx})">🎬 Duyệt &amp; Tạo Video cả tập</button>
            </div>
          </div>
          <div id="svEpMerged_${epIdx}"></div>
          ${scenes.map((sc, scIdx) => `
            <div class="scene-card" id="svSceneCard_${epIdx}_${scIdx}">
              <div style="display:flex;justify-content:space-between;align-items:center;">
                <strong>Cảnh ${sc.sceneNumber || scIdx + 1} (${sc.timeRange || ""})</strong>
                <button class="btn btn-secondary btn-sm" onclick="window.__renderSingleScene(${epIdx}, ${scIdx})">🎬 Tạo Video cảnh này</button>
              </div>
              <textarea rows="2" onchange="window.__updateSceneField(${epIdx},${scIdx},'visualPrompt',this.value)">${sc.visualPrompt || ""}</textarea>
              <div class="form-row">
                <input type="text" value="${(sc.dialogue || "").replace(/"/g, "&quot;")}" placeholder="Lời thoại (4-5 chữ/giây)" onchange="window.__updateSceneField(${epIdx},${scIdx},'dialogue',this.value)" />
                <input type="text" value="${(sc.subtitle || "").replace(/"/g, "&quot;")}" placeholder="Phụ đề chuẩn dấu" onchange="window.__updateSceneField(${epIdx},${scIdx},'subtitle',this.value)" />
              </div>
              <div class="muted" id="svSceneStatus_${epIdx}_${scIdx}">Chờ duyệt</div>
              <div id="svSceneVideo_${epIdx}_${scIdx}"></div>
            </div>`).join("")}
        </div>`;
    }).join("");
  }

  window.__updateSceneField = (epIdx, scIdx, field, val) => {
    if (currentScriptPlan?.episodes?.[epIdx]?.scenes?.[scIdx]) {
      currentScriptPlan.episodes[epIdx].scenes[scIdx][field] = val;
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
    } catch (err) { toast(err.message, "err"); }
  };

  window.__renderSingleScene = async (epIdx, scIdx) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    const sc = ep?.scenes?.[scIdx];
    if (!sc) return;

    const statusEl = $(`svSceneStatus_${epIdx}_${scIdx}`);
    const videoEl = $(`svSceneVideo_${epIdx}_${scIdx}`);
    statusEl.textContent = "Đang gửi tạo video 10 giây...";

    const refImages = [];
    for (const tag of (sc.characterTags || [])) {
      const ch = (currentScriptPlan.characters || []).find((c) => c.tag === tag);
      if (ch?.imageUrl) refImages.push(ch.imageUrl);
    }

    try {
      const task = await apiJson("/api/script-video/render-scene", {
        method: "POST",
        body: JSON.stringify({
          movieTitle: currentScriptPlan.movieTitle,
          episodeTitle: ep.title,
          titleCard: ep.titleCard,
          hookEnd: ep.hookEnd,
          sceneNumber: sc.sceneNumber || scIdx + 1,
          totalScenes: ep.scenes.length,
          timeRange: sc.timeRange,
          visualPrompt: sc.visualPrompt,
          dialogue: sc.dialogue,
          subtitle: sc.subtitle,
          consistencyGuide: $("svConsistencyGuide").value.trim(),
          aspectRatio: currentScriptPlan.aspectRatio || "9:16",
          account_id: $("svAccountSelect").value,
          proxy_id: $("svProxySelect").value,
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
            statusEl.textContent = "Lỗi: " + (st.error || "Tạo cảnh thất bại");
            reject(new Error(st.error || "Tạo cảnh thất bại"));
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

  window.__renderAllScenes = async (epIdx) => {
    const ep = currentScriptPlan?.episodes?.[epIdx];
    if (!ep) return;
    const total = (ep.scenes || []).length;
    if (!total) return;
    const workers = $("svAccountSelect")?.value ? 1 : await getFreeConcurrency("video");
    $("svReviewBadge").textContent = `Đang render song song (${Math.min(workers, total)} luồng)...`;
    let doneCnt = 0;
    await runWithConcurrency(
      ep.scenes.map((_, i) => i),
      workers,
      async (i) => {
        await window.__renderSingleScene(epIdx, i);
        doneCnt++;
        $("svReviewBadge").textContent = `Đã xong ${doneCnt}/${total} cảnh...`;
      }
    );
    $("svReviewBadge").textContent = "Hoàn tất";
    toast(`Đã tạo xong toàn bộ cảnh của Tập ${ep.episodeNumber || epIdx + 1}!`, "ok");
  };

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
    startProgress("sv", `Đang ghép Tập ${ep.episodeNumber || epIdx + 1} bằng ffmpeg...`, 20);
    try {
      const res = await apiJson("/api/script-video/merge", {
        method: "POST",
        body: JSON.stringify({ urls, title: `${currentScriptPlan.movieTitle || "phim"}-tap-${ep.episodeNumber || epIdx + 1}` })
      });
      if (!res.ok) {
        finishProgress("sv", false, res.message || "Không ghép được video.");
        toast(res.message || "Không ghép được video.", "err");
        return;
      }
      $(`svEpMerged_${epIdx}`).innerHTML = `
        <div class="card" style="padding:12px;">
          <strong>Video hoàn chỉnh Tập ${ep.episodeNumber || epIdx + 1}</strong>
          <video controls src="${res.url}" style="width:100%;max-height:360px;border-radius:10px;margin-top:8px;background:#000;"></video>
          <a class="btn btn-secondary btn-sm" href="${res.url}" download="${res.filename}" style="margin-top:8px;">⬇ Tải tập hoàn chỉnh</a>
        </div>`;
      finishProgress("sv", true, "Đã ghép tập hoàn chỉnh!");
      toast(res.message, "ok");
      recordPortalTask("Video Kịch Bản", "video",
        `${currentScriptPlan?.movieTitle || "Kịch bản"} (Ghép Tập ${ep.episodeNumber || epIdx + 1})`, res.url);
    } catch (err) {
      finishProgress("sv", false, "Lỗi ghép video: " + err.message);
      toast(err.message, "err");
    }
  };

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

  function escAccHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function formatRuntimeTs(sec) {
    if (!sec || Number(sec) <= 0) return "";
    const d = new Date(Number(sec) * 1000);
    return d.toLocaleTimeString("vi-VN", { hour: "2-digit", minute: "2-digit", second: "2-digit" });
  }

  function refreshAllAccountDependents() {
    loadAccounts();
    loadProxies();
    loadVideoSelectors();
    loadScriptVideoSelectors();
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
        accProxySel.innerHTML = `<option value="">Tự động (dùng Proxy xịn nhất)</option>` +
          cachedProxiesList.map((p) => `<option value="${p.id}">${p.proxy_masked} (${p.latency_ms || "--"} ms · ${p.status})</option>`).join("");
        if (prev) accProxySel.value = prev;
      }

      const list = data.accounts || (Array.isArray(data) ? data : []);
      cachedAccountsList = list;
      if (!list.length) {
        $("accountsTableBody").innerHTML = `<tr><td colspan="7" class="empty-cell">Chưa có tài khoản Muse nào.</td></tr>`;
        return;
      }
      $("accountsTableBody").innerHTML = list.map((a) => {
        const weeklyPct = a.quota?.weekly_pct ?? a.weekly_pct ?? "--";
        const extraPct = a.quota?.extra_pct ?? a.extra_pct ?? "--";
        const isEnabled = a.enabled !== false;
        const roleType = getAccountRoleType(a);
        const kaTime = formatRuntimeTs(a.last_keepalive_at);
        const cookieMeta = a.cookies_masked || (a.cookie_count ? `${a.cookie_count} cookies` : "Chưa có cookie");
        const proxyOptions = `<option value="__AUTO__">⚡ Tự động (Proxy xịn nhất)</option>` +
          cachedProxiesList.map((p) =>
            `<option value="${p.id}" ${a.proxy_id === p.id ? "selected" : ""}>${p.proxy_masked} (${p.latency_ms || "--"} ms · ${p.status})</option>`
          ).join("");
        const statusCls = !isEnabled ? "badge-err" : (a.status === "healthy" ? "badge-ok" : "badge-warn");
        const statusTxt = !isEnabled ? "Đã ngừng" : (a.status === "pending_sync" ? "Chờ đồng bộ" : (a.status || "unknown"));
        return `
        <tr style="${isEnabled ? "" : "opacity:0.65;"}">
          <td>
            <strong>${escAccHtml(a.label || a.name || "Tài khoản #" + a.id)}</strong>
            <div class="muted" style="font-size:11px;font-family:var(--font-mono);max-width:240px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${escAccHtml(cookieMeta)}">🍪 ${escAccHtml(cookieMeta)}</div>
            ${data.offlineCache ? `<div class="muted" style="font-size:11px;">💾 Runtime cục bộ</div>` : ""}
          </td>
          <td>
            <select style="min-width:190px;padding:6px 8px;font-size:12px;" onchange="window.__changeAccountRole('${a.id}', this.value)">
              <option value="all" ${roleType === "all" ? "selected" : ""}>🌟 Đa năng (Video + Ảnh + Chat)</option>
              <option value="video" ${roleType === "video" ? "selected" : ""}>🎬 Tạo Video</option>
              <option value="creative" ${roleType === "creative" ? "selected" : ""}>🎨 Tạo ảnh & Ý tưởng</option>
            </select>
          </td>
          <td>
            <span class="badge ${statusCls}">${statusTxt}</span>
            ${kaTime ? `<div class="muted" style="font-size:11px;margin-top:2px;">KeepAlive: ${kaTime}</div>` : ""}
            ${a.last_error ? `<div class="muted" style="max-width:240px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${escAccHtml(a.last_error)}">${escAccHtml(a.last_error)}</div>` : ""}
          </td>
          <td>${weeklyPct}%</td>
          <td>${extraPct}%</td>
          <td>
            <select style="min-width:210px;padding:6px 8px;font-size:12px;" onchange="window.__assignAccountProxy('${a.id}', this.value)">
              ${!a.proxy_id ? `<option value="" selected>Chưa gắn (sẽ dùng Proxy xịn nhất)</option>` : ""}
              ${proxyOptions}
            </select>
          </td>
          <td class="btn-group">
            <button class="btn btn-secondary btn-sm" type="button" onclick="window.__openEditAccount('${a.id}')">🍪 Sửa Cookie</button>
            <button class="btn ${isEnabled ? "btn-ghost" : "btn-primary"} btn-sm" type="button" onclick="window.__toggleAccountEnabled('${a.id}', ${!isEnabled}, this)">${isEnabled ? "⏸ Ngừng" : "▶ Kích hoạt"}</button>
            <button class="btn btn-ghost btn-sm" type="button" onclick="window.__accAction('${a.id}', 'test', this)">Kiểm tra</button>
            <button class="btn btn-ghost btn-sm" type="button" onclick="window.__accAction('${a.id}', 'keepalive', this)">KeepAlive</button>
            <button class="btn btn-danger btn-sm" type="button" onclick="window.__deleteAcc('${a.id}', this)">Xóa</button>
          </td>
        </tr>`;
      }).join("");
    } catch (err) {
      $("accountsTableBody").innerHTML = `<tr><td colspan="7" class="empty-cell">${err.message}</td></tr>`;
    }
  }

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
      btn.textContent = nextEnabled ? "⏳ Đang bật..." : "⏳ Đang ngừng...";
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
      btn.textContent = action === "test" ? "⏳ Kiểm tra..." : "⏳ KeepAlive...";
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

  async function loadProxies() {
    try {
      const data = await apiJson("/api/admin/proxies");
      const list = data.proxies || (Array.isArray(data) ? data : []);
      if (!list.length) {
        $("proxiesTableBody").innerHTML = `<tr><td colspan="5" class="empty-cell">Chưa có proxy nào.</td></tr>`;
        return;
      }
      $("proxiesTableBody").innerHTML = list.map((p) => `
        <tr>
          <td>
            <code>${p.proxy_masked || p.url || p.proxy_url || ""}</code>
            <span class="badge badge-ghost" style="font-size:10px;margin-left:4px;">${String(p.scheme || "http").toUpperCase()}</span>
          </td>
          <td>${p.country || ""} ${p.ip || ""}</td>
          <td>${p.latency_ms != null ? p.latency_ms + " ms" : "--"}</td>
          <td>
            <span class="badge ${p.status === "alive" ? "badge-ok" : "badge-err"}">${p.status || "--"}</span>
            ${p.last_error ? `<div class="muted" style="max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${String(p.last_error).replace(/"/g, "&quot;")}">${p.last_error}</div>` : ""}
          </td>
          <td class="btn-group">
            <button class="btn btn-ghost btn-sm" type="button" onclick="window.__checkProxy('${p.id}', this)">Kiểm tra</button>
            <button class="btn btn-danger btn-sm" type="button" onclick="window.__delProxy('${p.id}', this)">Xóa</button>
          </td>
        </tr>`).join("");
    } catch {
      // ignore
    }
  }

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

  // --- 6b. Kho Proxy Miễn Phí (DEFAULT_PUBLIC_SOURCES) ---
  let fpPollTimer = null;

  function buildFreeProxyQuery() {
    const status = $("fpStatusFilter").value;
    const country = $("fpCountryFilter").value;
    const onlyNew = $("fpOnlyNew").checked;
    const qs = new URLSearchParams();
    if (status) qs.set("status", status);
    if (country) qs.set("country", country);
    if (onlyNew) qs.set("onlyNew", "true");
    return qs.toString();
  }

  async function loadFreeProxies() {
    try {
      const data = await apiJson(`/api/free-proxies?${buildFreeProxyQuery()}`);
      renderFreeProxies(data);
    } catch {
      // ignore
    }
  }

  function renderFreeProxies(data) {
    $("fpTotalBadge").textContent = `Tổng lấy: ${data.total ?? 0}`;
    $("fpAliveBadge").textContent = `${data.aliveCount ?? 0} sống`;
    $("fpDeadBadge").textContent = `${data.deadCount ?? 0} chết`;
    $("fpUncheckedBadge").textContent = `${data.uncheckedCount ?? 0} chưa check`;

    const isBusy = !!(data.checking || data.oneForAllRunning);
    $("btnFpOneForAll").disabled = isBusy;

    if (data.checking) {
      const done = data.checkDone ?? 0;
      const total = data.checkTotal ?? 0;
      const pct = total > 0 ? Math.min(100, Math.round((done * 100) / total)) : 0;
      $("fpProgressBox").classList.remove("hidden");
      $("fpProgressText").textContent = (data.oneForAllRunning && data.message)
        ? `${data.message} (${done.toLocaleString("vi-VN")}/${total.toLocaleString("vi-VN")})`
        : `Đang kiểm tra đa luồng: ${done.toLocaleString("vi-VN")} / ${total.toLocaleString("vi-VN")} proxy`;
      $("fpProgressPct").textContent = `${pct}%`;
      $("fpProgressFill").style.width = `${pct}%`;
      $("fpMessageText").textContent = data.message || `Đang kiểm tra: ${done} / ${total} (${pct}%)`;
    } else if (data.oneForAllRunning) {
      $("fpProgressBox").classList.remove("hidden");
      $("fpProgressText").textContent = data.message || "Đang chạy One For All (3 vòng)...";
      $("fpMessageText").textContent = data.message || "Đang chạy One For All (3 vòng)...";
    } else {
      if ((data.checkTotal ?? 0) > 0 && (data.checkDone ?? 0) >= (data.checkTotal ?? 0)) {
        $("fpProgressBox").classList.remove("hidden");
        $("fpProgressText").textContent = `Hoàn tất kiểm tra ${data.checkTotal.toLocaleString("vi-VN")} proxy`;
        $("fpProgressPct").textContent = "100%";
        $("fpProgressFill").style.width = "100%";
      } else {
        $("fpProgressBox").classList.add("hidden");
      }
      if (data.message) {
        const filteredInfo = data.filteredTotal != null && data.filteredTotal > (data.proxies?.length || 0)
          ? ` (Đang hiển thị ${data.proxies.length}/${data.filteredTotal} kết quả)`
          : "";
        $("fpMessageText").textContent = data.message + filteredInfo;
      }
    }

    if (Array.isArray(data.countries) && data.countries.length > 0) {
      const sel = $("fpCountryFilter");
      const current = sel.value;
      const merged = Array.from(new Set([...data.countries, ...(current ? [current] : [])])).sort();
      sel.innerHTML = `<option value="">Tất cả quốc gia (${merged.length})</option>` +
        merged.map((c) => `<option value="${c}">${c}</option>`).join("");
      if (current) {
        sel.value = current;
      }
    }

    const list = data.proxies || [];
    if (!list.length) {
      $("freeProxiesTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">Không có proxy nào phù hợp bộ lọc.</td></tr>`;
    } else {
      $("freeProxiesTableBody").innerHTML = list.map((p) => {
        const badgeCls = p.status === "alive" ? "badge-ok" : (p.status === "dead" ? "badge-err" : "badge-warn");
        const statusLabel = p.status === "alive" ? "Sống" : (p.status === "dead" ? "Chết" : "Chưa check");
        const latencyText = p.latencyMs > 0 ? `${p.latencyMs} ms` : "--";
        const newTag = p.isNew ? ` <span class="badge badge-java">Mới</span>` : "";
        const addBtn = p.promoted
          ? `<button class="btn btn-ghost btn-sm" disabled>✓ Đã thêm</button>`
          : `<button class="btn btn-primary btn-sm" ${p.status !== "alive" ? "disabled" : ""} onclick="window.__promoteSingleFreeProxy('${p.proxyUrl}')">+ Thêm lên</button>`;
        const errTip = p.lastError ? escAccHtml(p.lastError) : "";
        return `
          <tr>
            <td><code>${p.proxyUrl}</code>${newTag}</td>
            <td>${p.source || "--"}</td>
            <td>${p.country || "--"}</td>
            <td><strong>${latencyText}</strong></td>
            <td>
              <span class="badge ${badgeCls}" title="${errTip}">${statusLabel}</span>
              ${p.status === "dead" && p.lastError ? `<div class="muted" style="font-size:11px;max-width:210px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${errTip}">${errTip}</div>` : ""}
            </td>
            <td class="btn-group">
              <button class="btn btn-ghost btn-sm" onclick="window.__checkSingleFreeProxy('${p.proxyUrl}')">⚡ Check</button>
              ${addBtn}
            </td>
          </tr>`;
      }).join("");
    }

    if ((data.checking || data.oneForAllRunning) && !fpPollTimer) {
      fpPollTimer = setInterval(async () => {
        const cur = await apiJson(`/api/free-proxies?${buildFreeProxyQuery()}`).catch(() => null);
        if (cur) {
          renderFreeProxies(cur);
          if (!cur.checking && !cur.oneForAllRunning) {
            clearInterval(fpPollTimer);
            fpPollTimer = null;
            toast(cur.message || "Đã kiểm tra xong toàn bộ sống/chết!", "ok");
          }
        }
      }, 800);
    } else if (!data.checking && !data.oneForAllRunning && fpPollTimer) {
      clearInterval(fpPollTimer);
      fpPollTimer = null;
    }
  }

  $("btnFpOneForAll").addEventListener("click", async () => {
    try {
      const country = $("fpCountryFilter").value;
      const data = await apiJson("/api/free-proxies/one-for-all", {
        method: "POST",
        body: JSON.stringify({ includeOptional: true, country })
      });
      renderFreeProxies(data);
      toast(data.message || "Đang chạy One For All (3 vòng)...", "ok");
    } catch (err) {
      toast(err.message, "err");
    }
  });

  $("btnFpFetch").addEventListener("click", async () => {
    const btn = $("btnFpFetch");
    btn.disabled = true;
    const country = $("fpCountryFilter").value;
    $("fpMessageText").textContent = country
      ? `Đang lấy proxy mới cho quốc gia ${country}...`
      : "Đang lấy proxy từ các nguồn công khai...";
    try {
      const data = await apiJson("/api/free-proxies/fetch", {
        method: "POST",
        body: JSON.stringify({ includeOptional: true, country })
      });
      renderFreeProxies(data);
      toast(data.message || "Đã cập nhật proxy mới!", "ok");
    } catch (err) {
      toast("Lỗi lấy proxy miễn phí: " + err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  if ($("btnFpLoadLocal")) {
    $("btnFpLoadLocal").addEventListener("click", async () => {
      const btn = $("btnFpLoadLocal");
      const oldText = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang nạp Local...";
      const country = $("fpCountryFilter").value;
      try {
        const data = await apiJson("/api/free-proxies/load-local", {
          method: "POST",
          body: JSON.stringify({ country })
        });
        renderFreeProxies(data);
        toast(data.message || "Đã nạp proxy từ Local!", data.ok ? "ok" : "warn");
      } catch (err) {
        toast("Lỗi load proxy local: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = oldText;
      }
    });
  }

  if ($("fpLocalFileInput")) {
    $("fpLocalFileInput").addEventListener("change", async (e) => {
      const input = e.target;
      const filesList = Array.from(input?.files || []);
      if (!filesList.length) return;
      const btn = $("btnFpLoadLocal");
      if (btn) btn.disabled = true;
      const country = $("fpCountryFilter").value;
      try {
        const filesPayload = await Promise.all(filesList.map(async (f) => ({
          name: f.name,
          content: await f.text()
        })));
        const data = await apiJson("/api/free-proxies/load-local", {
          method: "POST",
          body: JSON.stringify({ files: filesPayload, country, saveToLocal: true })
        });
        renderFreeProxies(data);
        toast(data.message || `Đã nạp ${filesPayload.length} file proxy từ máy!`, data.ok ? "ok" : "warn");
      } catch (err) {
        toast("Lỗi đọc file proxy local: " + err.message, "err");
      } finally {
        if (input) input.value = "";
        if (btn) btn.disabled = false;
      }
    });
  }

  $("btnFpCheck").addEventListener("click", async () => {
    try {
      const data = await apiJson("/api/free-proxies/check", {
        method: "POST",
        body: "{}"
      });
      renderFreeProxies(data);
      toast(data.message || "Đang kiểm tra toàn bộ sống/chết...", "ok");
    } catch (err) {
      toast(err.message, "err");
    }
  });

  $("btnFpClearDead").addEventListener("click", async () => {
    try {
      const data = await apiJson("/api/free-proxies/clear-dead", {
        method: "POST"
      });
      renderFreeProxies(data);
      toast(data.message || "Đã xóa toàn bộ proxy chết!", "ok");
    } catch (err) {
      toast(err.message, "err");
    }
  });

  $("btnFpPromoteBest").addEventListener("click", async () => {
    try {
      const count = parseInt($("fpPromoteCount").value, 10) || 3;
      const res = await apiJson("/api/free-proxies/promote", {
        method: "POST",
        body: JSON.stringify({ count })
      });
      toast(res.message || "Đã thêm proxy tốt nhất lên Quản lý Proxy!", "ok");
      refreshAllAccountDependents();
      loadFreeProxies();
    } catch (err) {
      toast(err.message, "err");
    }
  });

  window.__checkSingleFreeProxy = async (proxyUrl) => {
    try {
      const res = await apiJson("/api/free-proxies/check-one", {
        method: "POST",
        body: JSON.stringify({ proxyUrl })
      });
      toast(res.message || "Đã kiểm tra proxy.", res.proxy?.status === "alive" ? "ok" : "err");
      loadFreeProxies();
    } catch (err) {
      toast(err.message, "err");
    }
  };

  window.__promoteSingleFreeProxy = async (proxyUrl) => {
    try {
      const res = await apiJson("/api/free-proxies/promote", {
        method: "POST",
        body: JSON.stringify({ proxyUrl })
      });
      toast(res.message || "Đã thêm proxy lên Quản lý Proxy!", "ok");
      refreshAllAccountDependents();
      loadFreeProxies();
    } catch (err) {
      toast(err.message, "err");
    }
  };

  $("fpStatusFilter").addEventListener("change", loadFreeProxies);
  $("fpCountryFilter").addEventListener("change", loadFreeProxies);
  $("fpOnlyNew").addEventListener("change", loadFreeProxies);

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
      if (st.image?.urls?.length) {
        if (st.image.prompt) $("imgPrompt").value = st.image.prompt;
        $("imgGallery").innerHTML = st.image.urls.map((url, idx) => `
          <div class="media-item">
            <img src="${url}" alt="Ảnh AI ${idx + 1}" />
            <div class="media-item-foot">
              <span>Ảnh #${idx + 1}</span>
              <a class="btn btn-secondary btn-sm" href="${url}" download="muse-image-${idx + 1}.png">Tải về</a>
            </div>
          </div>`).join("");
      }
      if (st.video) {
        const v = st.video;
        if (v.prompt && $("vidPrompt")) $("vidPrompt").value = v.prompt;
        if (v.duration && $("vidDuration")) $("vidDuration").value = String(v.duration);
        if (v.aspect && $("vidAspect")) $("vidAspect").value = v.aspect;
        if (v.port && $("vidBrowserPort")) $("vidBrowserPort").value = String(v.port);
        if (v.lastSessionUrl) {
          lastVideoSessionUrl = v.lastSessionUrl;
          lastVideoAccountId = v.lastAccountId || "";
          $("vidSessionActions")?.classList.remove("hidden");
        }
        if (v.lastVideoUrl) {
          $("vidStage").innerHTML = `<video controls src="${v.lastVideoUrl}"></video>`;
        } else if (v.lastTaskId) {
          pollVideoTaskById(v.lastTaskId, v.prompt || "", v.accountId || "").catch(() => {});
        }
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
    for (let i = 0; i < 60; i++) {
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
    es.addEventListener("free_proxies_changed", () => debounce("fp", () => loadFreeProxies(), 250));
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

  // Khởi tạo ban đầu
  connectRuntimeEvents();
  refreshSystemAndDashboard();
  loadWorkspaceState();
  setInterval(refreshSystemAndDashboard, 10000);
})();
