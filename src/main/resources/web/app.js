(() => {
  const TAB_META = {
    dashboard: ["Tổng quan hệ thống", "Giám sát cầu nối Java 17 và lõi Python muse2api"],
    chat: ["Trò chuyện AI", "Hội thoại thông minh với phản hồi trực tiếp theo thời gian thực"],
    image: ["Tạo Ảnh AI", "Biến ý tưởng thành hình ảnh chất lượng cao"],
    video: ["Tạo Video AI", "Tạo video từ mô tả văn bản và theo dõi tiến trình"],
    "script-video": ["Video Kịch Bản", "Đạo diễn AI lên kịch bản 6 cảnh × 10s, duyệt nhân vật & xuất tập phim"],
    characters: ["Kho Nhân Vật", "Lưu trữ nhân vật, @tag, ảnh tham chiếu và nhóm kịch bản"],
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

  function toast(msg, type = "info") {
    const box = $("toastContainer");
    const el = document.createElement("div");
    el.className = `toast ${type}`;
    el.textContent = msg;
    box.appendChild(el);
    setTimeout(() => el.remove(), 4200);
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
  function switchTab(tabId) {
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

    if (tabId === "dashboard") refreshSystemAndDashboard();
    if (tabId === "chat") loadModels();
    if (tabId === "video") loadVideoSelectors();
    if (tabId === "characters") loadCharacters();
    if (tabId === "script-video") { loadCharacters(); loadScriptVideoSelectors(); loadSavedScripts(); }
    if (tabId === "tts" && state.voices.length === 0) loadVoices();
    if (tabId === "accounts") { loadAccounts(); loadProxies(); loadFreeProxies(); }
    if (tabId === "tasks") { loadTasks(); loadMediaLibrary(); }
    if (tabId === "settings") loadSettings();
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
          const accTotal = dash?.accounts?.total ?? dash?.total_accounts ?? "--";
          const accReady = dash?.accounts?.healthy ?? dash?.healthy_accounts ?? "--";
          const taskTotal = dash?.tasks?.total ?? dash?.total_tasks ?? "--";
          const proxyTotal = dash?.proxies?.total ?? dash?.total_proxies ?? "--";
          $("statAccounts").textContent = `${accReady} / ${accTotal}`;
          $("statTasks").textContent = `${taskTotal} tác vụ`;
          $("statProxies").textContent = `Tổng số Proxy: ${proxyTotal}`;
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

  // --- 2. Trò chuyện AI (Streaming SSE) ---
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
      }
    } catch (err) {
      botBubble.textContent = "Lỗi: " + err.message;
      toast("Gửi tin nhắn thất bại: " + err.message, "err");
    } finally {
      $("chatSendBtn").disabled = false;
    }
  });

  // --- 3. Tạo Ảnh AI ---
  $("imageForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = $("imgSubmitBtn");
    btn.disabled = true;
    $("imgStatusText").textContent = "Đang tạo ảnh...";

    try {
      const res = await apiJson("/api/images/generations", {
        method: "POST",
        body: JSON.stringify({
          model: "muse-image",
          prompt: $("imgPrompt").value.trim(),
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
      toast("Tạo ảnh thành công!", "ok");
    } catch (err) {
      $("imgStatusText").textContent = "Thất bại";
      toast("Lỗi tạo ảnh: " + err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  // --- 4. Tạo Video AI ---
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
      const accounts = (accData.accounts || []).filter((a) => a.enabled !== false);
      accSel.innerHTML = `<option value="">Tự động (khuyên dùng)</option>` +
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

    const accountId = $("vidAccountSelect").value;
    const proxyId = $("vidProxySelect").value;

    try {
      const vidResp = await fetch("/api/videos/generations", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          model: "muse-video",
          prompt: $("vidPrompt").value.trim(),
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

      const poll = async () => {
        const status = await apiJson(`/api/videos/${taskId}`);
        const pct = status.progress ?? 0;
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
          }
          toast("Video đã hoàn tất!", "ok");
          btn.disabled = false;
          return;
        }
        if (status.status === "failed" || status.status === "error") {
          const errDetail = status.error || "Tạo video thất bại";
          $("vidProgressText").textContent = "Thất bại: " + errDetail;
          $("vidStage").innerHTML = `<div class="empty-state" style="color:var(--danger);">${errDetail}</div>`;
          $("vidSessionActions").classList.remove("hidden");
          throw new Error(errDetail);
        }
        setTimeout(() => poll().catch((err) => {
          toast(err.message, "err");
          btn.disabled = false;
        }), 3000);
      };

      setTimeout(() => poll().catch((err) => {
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
            <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;">
              <strong>${ch.name}</strong>
              <span class="badge badge-java">${ch.tag}</span>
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
      resetCharacterForm();
      loadCharacters();
    } catch (err) {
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
      const accounts = (accData.accounts || []).filter((a) => a.enabled !== false);
      accSel.innerHTML = `<option value="">Tự động (khuyên dùng)</option>` +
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
      toast("Đã lên kịch bản & ảnh xong! Vui lòng duyệt trước khi tạo video.", "ok");
    } catch (err) {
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
    $("svReviewBadge").textContent = "Đang render tập...";
    for (let i = 0; i < (ep.scenes || []).length; i++) {
      await window.__renderSingleScene(epIdx, i);
    }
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
    try {
      const res = await apiJson("/api/script-video/merge", {
        method: "POST",
        body: JSON.stringify({ urls, title: `${currentScriptPlan.movieTitle || "phim"}-tap-${ep.episodeNumber || epIdx + 1}` })
      });
      if (!res.ok) {
        toast(res.message || "Không ghép được video.", "err");
        return;
      }
      $(`svEpMerged_${epIdx}`).innerHTML = `
        <div class="card" style="padding:12px;">
          <strong>Video hoàn chỉnh Tập ${ep.episodeNumber || epIdx + 1}</strong>
          <video controls src="${res.url}" style="width:100%;max-height:360px;border-radius:10px;margin-top:8px;background:#000;"></video>
          <a class="btn btn-secondary btn-sm" href="${res.url}" download="${res.filename}" style="margin-top:8px;">⬇ Tải tập hoàn chỉnh</a>
        </div>`;
      toast(res.message, "ok");
    } catch (err) { toast(err.message, "err"); }
  };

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
      toast("Đã tạo giọng nói thành công!", "ok");
    } catch (err) {
      toast("Lỗi tạo giọng nói: " + err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  // --- 6. Tài khoản & Proxy ---
  let cachedProxiesList = [];

  async function loadAccounts() {
    try {
      const [data, prxData] = await Promise.all([
        apiJson("/api/admin/accounts"),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] }))
      ]);
      cachedProxiesList = prxData.proxies || [];
      const accProxySel = $("accProxyId");
      if (accProxySel) {
        accProxySel.innerHTML = `<option value="">Tự động (dùng Proxy xịn nhất)</option>` +
          cachedProxiesList.map((p) => `<option value="${p.id}">${p.proxy_masked} (${p.latency_ms || "--"} ms · ${p.status})</option>`).join("");
      }

      const list = data.accounts || (Array.isArray(data) ? data : []);
      if (!list.length) {
        $("accountsTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">Chưa có tài khoản Muse nào.</td></tr>`;
        return;
      }
      $("accountsTableBody").innerHTML = list.map((a) => {
        const weeklyPct = a.quota?.weekly_pct ?? a.weekly_pct ?? "--";
        const extraPct = a.quota?.extra_pct ?? a.extra_pct ?? "--";
        const isEnabled = a.enabled !== false;
        const proxyOptions = `<option value="__AUTO__">⚡ Tự động (Proxy xịn nhất)</option>` +
          cachedProxiesList.map((p) =>
            `<option value="${p.id}" ${a.proxy_id === p.id ? "selected" : ""}>${p.proxy_masked} (${p.latency_ms || "--"} ms · ${p.status})</option>`
          ).join("");
        return `
        <tr style="${isEnabled ? "" : "opacity:0.65;"}">
          <td><strong>${a.label || a.name || "Tài khoản #" + a.id}</strong></td>
          <td>
            <span class="badge ${!isEnabled ? "badge-err" : (a.status === "healthy" ? "badge-ok" : "badge-warn")}">${!isEnabled ? "Đã ngừng" : (a.status || "unknown")}</span>
            ${a.last_error ? `<div class="muted" style="max-width:240px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${String(a.last_error).replace(/"/g, "&quot;")}">${a.last_error}</div>` : ""}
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
            <button class="btn ${isEnabled ? "btn-ghost" : "btn-primary"} btn-sm" onclick="window.__toggleAccountEnabled('${a.id}', ${!isEnabled})">${isEnabled ? "⏸ Ngừng" : "▶ Kích hoạt"}</button>
            <button class="btn btn-ghost btn-sm" onclick="window.__accAction('${a.id}', 'test')">Kiểm tra</button>
            <button class="btn btn-ghost btn-sm" onclick="window.__accAction('${a.id}', 'keepalive')">KeepAlive</button>
            <button class="btn btn-danger btn-sm" onclick="window.__deleteAcc('${a.id}')">Xóa</button>
          </td>
        </tr>`;
      }).join("");
    } catch (err) {
      $("accountsTableBody").innerHTML = `<tr><td colspan="6" class="empty-cell">${err.message}</td></tr>`;
    }
  }

  window.__toggleAccountEnabled = async (accId, nextEnabled) => {
    try {
      await apiJson(`/api/admin/accounts/${accId}`, {
        method: "PATCH",
        body: JSON.stringify({ enabled: nextEnabled })
      });
      toast(nextEnabled ? "Đã kích hoạt lại tài khoản!" : "Đã tạm ngừng tài khoản (hệ thống sẽ dùng tài khoản khác).", "ok");
      loadAccounts();
    } catch (err) {
      toast("Lỗi đổi trạng thái tài khoản: " + err.message, "err");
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
      toast("Đã cập nhật Proxy cho tài khoản!", "ok");
      loadAccounts();
      loadProxies();
    } catch (err) {
      toast("Lỗi gắn proxy: " + err.message, "err");
    }
  };

  window.__accAction = async (id, action) => {
    try {
      const res = await apiJson(`/api/admin/accounts/${id}/${action}`, { method: "POST" });
      if (res && res.ok === false) {
        toast(`${action} thất bại: ${res.error || res.status || "expired"}`, "err");
      } else {
        toast(`Đã chạy ${action} thành công (${res?.status || "healthy"})`, "ok");
      }
      loadAccounts();
    } catch (err) {
      toast(err.message, "err");
    }
  };

  window.__deleteAcc = async (id) => {
    try {
      await apiJson(`/api/admin/accounts/${id}`, { method: "DELETE" });
      toast("Đã xóa tài khoản.", "ok");
      loadAccounts();
    } catch (err) {
      toast(err.message, "err");
    }
  };

  $("btnRefreshAllQuota").addEventListener("click", async () => {
    try {
      await apiJson("/api/admin/accounts/quota", { method: "POST" });
      toast("Đã cập nhật Quota tất cả tài khoản.", "ok");
      loadAccounts();
    } catch (err) {
      toast(err.message, "err");
    }
  });

  $("btnOpenAddAccount").addEventListener("click", () => $("accountModal").classList.remove("hidden"));
  $("closeAccountModal").addEventListener("click", () => $("accountModal").classList.add("hidden"));
  $("cancelAccountModal").addEventListener("click", () => $("accountModal").classList.add("hidden"));

  $("addAccountForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    try {
      await apiJson("/api/admin/accounts", {
        method: "POST",
        body: JSON.stringify({
          label: $("accLabel").value.trim() || "Tài khoản Muse",
          cookies_raw: $("accCookie").value.trim(),
          proxy_id: $("accProxyId")?.value || ""
        })
      });
      $("accountModal").classList.add("hidden");
      $("addAccountForm").reset();
      toast("Đã thêm tài khoản thành công!", "ok");
      loadAccounts();
    } catch (err) {
      toast("Lỗi thêm tài khoản: " + err.message, "err");
    }
  });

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
          <td><code>${p.proxy_masked || p.url || p.proxy_url || ""}</code></td>
          <td>${p.country || ""} ${p.ip || ""}</td>
          <td>${p.latency_ms != null ? p.latency_ms + " ms" : "--"}</td>
          <td>
            <span class="badge ${p.status === "alive" ? "badge-ok" : "badge-err"}">${p.status || "--"}</span>
            ${p.last_error ? `<div class="muted" style="max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${String(p.last_error).replace(/"/g, "&quot;")}">${p.last_error}</div>` : ""}
          </td>
          <td class="btn-group">
            <button class="btn btn-ghost btn-sm" onclick="window.__checkProxy('${p.id}')">Kiểm tra</button>
            <button class="btn btn-danger btn-sm" onclick="window.__delProxy('${p.id}')">Xóa</button>
          </td>
        </tr>`).join("");
    } catch {
      // ignore
    }
  }

  window.__checkProxy = async (id) => {
    try {
      await apiJson(`/api/admin/proxies/${id}/check`, { method: "POST" });
      toast("Đã kiểm tra proxy.", "ok");
      loadProxies();
    } catch (err) { toast(err.message, "err"); }
  };

  window.__delProxy = async (id) => {
    try {
      await apiJson(`/api/admin/proxies/${id}`, { method: "DELETE" });
      toast("Đã xóa proxy.", "ok");
      loadProxies();
    } catch (err) { toast(err.message, "err"); }
  };

  $("btnCheckAllProxies").addEventListener("click", async () => {
    try {
      await apiJson("/api/admin/proxies/check-all", { method: "POST" });
      toast("Đang kiểm tra toàn bộ proxy...", "ok");
      setTimeout(loadProxies, 1500);
    } catch (err) { toast(err.message, "err"); }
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
      toast("Đã nhập proxy thành công!", "ok");
      loadProxies();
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
        return `
          <tr>
            <td><code>${p.proxyUrl}</code>${newTag}</td>
            <td>${p.source || "--"}</td>
            <td>${p.country || "--"}</td>
            <td><strong>${latencyText}</strong></td>
            <td><span class="badge ${badgeCls}">${statusLabel}</span></td>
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
      loadProxies();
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
      loadProxies();
      loadFreeProxies();
    } catch (err) {
      toast(err.message, "err");
    }
  };

  $("fpStatusFilter").addEventListener("change", loadFreeProxies);
  $("fpCountryFilter").addEventListener("change", loadFreeProxies);
  $("fpOnlyNew").addEventListener("change", loadFreeProxies);

  // --- 7. Tác vụ & Media ---
  async function loadTasks() {
    try {
      const data = await apiJson("/api/admin/tasks?limit=30");
      const list = data.tasks || data.items || [];
      if (!list.length) {
        $("tasksTableBody").innerHTML = `<tr><td colspan="5" class="empty-cell">Chưa có tác vụ nào.</td></tr>`;
        return;
      }
      $("tasksTableBody").innerHTML = list.map((t) => `
        <tr>
          <td><code>${t.id || t.task_id}</code></td>
          <td>${t.type || t.kind || "--"}</td>
          <td><span class="badge ${t.status === "completed" ? "badge-ok" : "badge-warn"}">${t.status}</span></td>
          <td>${t.created_at || "--"}</td>
          <td><button class="btn btn-danger btn-sm" onclick="window.__delTask('${t.id || t.task_id}')">Xóa</button></td>
        </tr>`).join("");
    } catch (err) {
      $("tasksTableBody").innerHTML = `<tr><td colspan="5" class="empty-cell">${err.message}</td></tr>`;
    }
  }

  window.__delTask = async (id) => {
    try {
      await apiJson(`/api/admin/tasks/${id}`, { method: "DELETE" });
      toast("Đã xóa tác vụ.", "ok");
      loadTasks();
    } catch (err) { toast(err.message, "err"); }
  };

  $("btnReloadTasks").addEventListener("click", loadTasks);
  $("btnClearTasks").addEventListener("click", async () => {
    try {
      await apiJson("/api/admin/tasks/clear", { method: "POST" });
      toast("Đã xóa toàn bộ lịch sử tác vụ.", "ok");
      loadTasks();
    } catch (err) { toast(err.message, "err"); }
  });

  async function loadMediaLibrary() {
    try {
      const data = await apiJson("/api/admin/media?limit=30");
      const items = data.files || data.items || [];
      if (!items.length) {
        $("mediaLibraryGrid").innerHTML = `<div class="empty-state">Chưa có tệp media nào.</div>`;
        return;
      }
      $("mediaLibraryGrid").innerHTML = items.map((m) => {
        const name = m.filename || m.name;
        const url = `/media/${encodeURIComponent(name)}`;
        const isVideo = /\.(mp4|webm)$/i.test(name);
        return `
          <div class="media-item">
            ${isVideo ? `<video controls src="${url}"></video>` : `<img src="${url}" alt="${name}" />`}
            <div class="media-item-foot">
              <span title="${name}">${name.slice(0, 18)}</span>
              <a class="btn btn-ghost btn-sm" href="${url}" download="${name}">⬇</a>
            </div>
          </div>`;
      }).join("");
    } catch {
      // ignore
    }
  }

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

  // Khởi tạo ban đầu
  refreshSystemAndDashboard();
  setInterval(refreshSystemAndDashboard, 10000);
})();
