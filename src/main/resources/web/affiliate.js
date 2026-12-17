(() => {
  const $ = (id) => document.getElementById(id);

  function toast(msg, type = "info") {
    const box = $("toastContainer");
    if (!box) return;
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
    if (!res.ok || data.ok === false) {
      const msg = data?.error?.message || data?.error || data?.detail || `Lỗi HTTP ${res.status}`;
      throw new Error(typeof msg === "string" ? msg : JSON.stringify(msg));
    }
    return data;
  }

  function fileToDataUrl(file) {
    return new Promise((resolve, reject) => {
      const r = new FileReader();
      r.onload = () => resolve(String(r.result || ""));
      r.onerror = () => reject(new Error("Không đọc được file"));
      r.readAsDataURL(file);
    });
  }

  async function uploadAffFile(file) {
    const dataUrl = await fileToDataUrl(file);
    return apiJson("/api/affiliate/upload", {
      method: "POST",
      body: JSON.stringify({ filename: file.name, dataUrl })
    });
  }

  function openAffTab(tabId) {
    const btn = document.querySelector(`.nav-item[data-tab="${tabId}"]`);
    if (btn) btn.click();
  }

  // --- Collapsible Sidebar Group ---
  if ($("btnToggleAffNavGroup") && $("affNavGroup")) {
    $("btnToggleAffNavGroup").addEventListener("click", () => {
      $("affNavGroup").classList.toggle("collapsed");
    });
  }

  // --- Shared State ---
  let affFormats = [];
  let affProducts = [];
  let affKocs = [];
  let affMusicTracks = [];
  let affJobs = [];
  let affQueuePaused = false;
  let draftColors = [];
  let plannedSalesScenes = [];
  let danceWatchlist = [];
  let scannedDanceItems = [];
  let danceLastCronAt = 0;
  const selectedProductIds = new Set();
  const selectedSalesKocIds = new Set();
  const selectedDanceKocIds = new Set();
  const selectedDanceSampleUrls = new Set();
  const selectedDanceColors = new Set();

  function escHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  // --- Real-time SSE (no setInterval polling) ---
  function connectSse() {
    if (!$("affQueueList")) return;
    const es = new EventSource("/api/affiliate/events");
    es.addEventListener("init", (ev) => {
      try {
        const d = JSON.parse(ev.data || "{}");
        affQueuePaused = !!d.paused;
        updateQueuePauseBtn();
      } catch {}
      if ($("affSseBadge")) {
        $("affSseBadge").textContent = "🟢 SSE Real-time";
        $("affSseBadge").className = "badge badge-ok";
      }
    });
    es.addEventListener("job_update", (ev) => {
      try {
        const job = JSON.parse(ev.data || "{}");
        if (!job.id) return;
        const idx = affJobs.findIndex((x) => x.id === job.id);
        if (idx >= 0) affJobs[idx] = job;
        else affJobs.unshift(job);
        renderQueueJobs();
      } catch {}
    });
    es.addEventListener("jobs_changed", () => loadAffJobs());
    es.addEventListener("queue_state", (ev) => {
      try {
        const d = JSON.parse(ev.data || "{}");
        affQueuePaused = !!d.paused;
        updateQueuePauseBtn();
      } catch {}
    });
    es.addEventListener("koc_changed", () => loadAffKocs());
    es.addEventListener("music_changed", () => loadAffMusic());
    es.addEventListener("dance_watchlist_changed", () => loadAffDanceWatchlist());
    es.addEventListener("dance_catalog_changed", () => loadAffDanceWatchlist());
    es.addEventListener("dance_screen_update", (ev) => {
      try {
        const item = JSON.parse(ev.data || "{}");
        if (!item.url) return;
        const idx = scannedDanceItems.findIndex((x) => x.url === item.url || (item.dedupKey && x.dedupKey === item.dedupKey));
        if (idx >= 0) scannedDanceItems[idx] = item;
        else scannedDanceItems.unshift(item);
        renderScannedDanceGrid();
      } catch {}
    });
    es.onerror = () => {
      if ($("affSseBadge")) {
        $("affSseBadge").textContent = "🟡 SSE Đang kết nối lại...";
        $("affSseBadge").className = "badge badge-warn";
      }
    };
  }

  // --- Loaders ---
  async function loadAffFormats() {
    try {
      const res = await apiJson("/api/affiliate/presets");
      affFormats = res.formats || [];
      renderSalesFormatOptions();
    } catch {}
  }

  async function loadAffProducts() {
    try {
      const res = await apiJson("/api/affiliate/products");
      affProducts = res.products || [];
      renderSavedProductsPicker();
      renderProductDropdowns();
    } catch {}
  }

  async function loadAffKocs() {
    try {
      const res = await apiJson("/api/affiliate/kocs");
      affKocs = res.kocs || [];
      renderKocPickersAndLibrary();
    } catch {}
  }

  async function loadAffMusic() {
    try {
      const res = await apiJson("/api/affiliate/music");
      affMusicTracks = res.tracks || [];
      renderMusicLibraryAndDropdown();
    } catch {}
  }

  async function loadAffJobs() {
    try {
      const res = await apiJson("/api/affiliate/jobs");
      affJobs = res.jobs || [];
      affQueuePaused = !!res.paused;
      updateQueuePauseBtn();
      renderQueueJobs();
    } catch {}
  }

  async function loadAffDanceWatchlist() {
    try {
      const res = await apiJson("/api/affiliate/dance/watchlist");
      danceWatchlist = res.channels || [];
      scannedDanceItems = res.catalog || [];
      danceLastCronAt = res.lastCronRunAt || 0;
      renderDanceWatchlist();
      renderScannedDanceGrid();
    } catch {}
  }

  async function loadAllAffiliateData() {
    await Promise.all([
      loadAffFormats(),
      loadAffProducts(),
      loadAffKocs(),
      loadAffMusic(),
      loadAffJobs(),
      loadAffDanceWatchlist()
    ]);
  }

  // ==================== TAB 1: TẠO VIDEO BÁN HÀNG ====================
  function renderDraftColors() {
    const box = $("affColorsList");
    if (!box) return;
    if (!draftColors.length) {
      box.innerHTML = `<div class="muted" style="font-size:12px;">Chưa thêm ảnh phân loại màu nào (bạn có thể thêm nhiều màu để AI soi chi tiết từng màu).</div>`;
      return;
    }
    box.innerHTML = draftColors.map((c, idx) => `
      <div class="char-card">
        ${c.imageUrl ? `<img src="${c.imageUrl}" alt="${c.name}" />` : `<div class="empty-state">Chưa có ảnh</div>`}
        <div style="display:flex;justify-content:space-between;align-items:center;">
          <strong>${c.name}</strong>
          <button class="btn btn-danger btn-sm" type="button" onclick="window.__affRemoveDraftColor(${idx})">✕</button>
        </div>
        <div class="muted" style="font-size:11.5px;">${c.designDetails || "Chờ AI soi thiết kế..."}</div>
      </div>`).join("");
  }

  window.__affRemoveDraftColor = (idx) => {
    draftColors.splice(idx, 1);
    renderDraftColors();
  };

  if ($("btnAffAddColor")) {
    $("btnAffAddColor").addEventListener("click", async () => {
      const name = $("affColorName").value.trim() || `Màu #${draftColors.length + 1}`;
      const file = $("affColorFile")?.files?.[0];
      let imageUrl = "";
      if (file) {
        try {
          const up = await uploadAffFile(file);
          imageUrl = up.url;
        } catch (err) {
          toast("Lỗi upload ảnh màu: " + err.message, "err");
          return;
        }
      }
      draftColors.push({ name, imageUrl, designDetails: "" });
      $("affColorName").value = "";
      if ($("affColorFile")) $("affColorFile").value = "";
      renderDraftColors();
      toast(`Đã thêm phân loại màu "${name}".`, "ok");
    });
  }

  if ($("btnAffInspectProduct")) {
    $("btnAffInspectProduct").addEventListener("click", async () => {
      const btn = $("btnAffInspectProduct");
      btn.disabled = true;
      btn.textContent = "⏳ AI đang bóc link & soi từng màu...";
      try {
        const res = await apiJson("/api/affiliate/products/ingest", {
          method: "POST",
          body: JSON.stringify({
            url: $("affProdUrl").value.trim(),
            name: $("affProdName").value.trim(),
            price: $("affProdPrice").value.trim(),
            soldCount: $("affProdSold").value.trim(),
            sizes: $("affProdSizes").value.trim(),
            description: $("affProdDesc").value.trim(),
            forceReinspect: !!$("affForceReinspect")?.checked,
            colors: draftColors
          })
        });
        const p = res.product || {};
        if (p.name) $("affProdName").value = p.name;
        if (p.price) $("affProdPrice").value = p.price;
        if (p.soldCount) $("affProdSold").value = p.soldCount;
        if (p.sizes) $("affProdSizes").value = p.sizes;
        if (p.description) $("affProdDesc").value = p.description;
        if (Array.isArray(p.colors)) {
          draftColors = p.colors;
          renderDraftColors();
        }
        if (p.id) {
          selectedProductIds.clear();
          selectedProductIds.add(p.id);
        }
        $("affProdCacheBadge").textContent = res.cached
          ? "⚡ Lấy từ Cache · Miễn phí!"
          : "✅ Đã soi chi tiết & lưu Cache";
        await loadAffProducts();
        toast(res.cached ? "Đã tải thông tin & chi tiết màu từ Cache (0 tốn AI)!" : "Đã soi xong thiết kế từng màu và lưu vào kho!", "ok");
      } catch (err) {
        toast("Lỗi soi sản phẩm: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "🔍 Bóc Link & AI Soi kỹ từng màu";
      }
    });
  }

  function renderSavedProductsPicker() {
    const box = $("affSavedProductsPicker");
    if (!box) return;
    if (!affProducts.length) {
      box.innerHTML = `<span class="muted">Chưa có sản phẩm nào được lưu.</span>`;
      return;
    }
    box.innerHTML = affProducts.map((p) => {
      const sel = selectedProductIds.has(p.id);
      const cnt = Array.isArray(p.colors) ? p.colors.length : 0;
      return `<button type="button" class="tag-pill ${sel ? "active" : ""}" onclick="window.__affToggleProd('${p.id}')">${p.name} (${cnt} màu${p.price ? " · " + p.price : ""})</button>`;
    }).join("");
  }

  window.__affToggleProd = (pid) => {
    if (selectedProductIds.has(pid)) selectedProductIds.delete(pid);
    else selectedProductIds.add(pid);
    const p = affProducts.find((x) => x.id === pid);
    if (p && selectedProductIds.has(pid)) {
      $("affProdUrl").value = p.url || "";
      $("affProdName").value = p.name || "";
      $("affProdPrice").value = p.price || "";
      $("affProdSold").value = p.soldCount || "";
      $("affProdSizes").value = p.sizes || "";
      $("affProdDesc").value = p.description || "";
      draftColors = Array.isArray(p.colors) ? JSON.parse(JSON.stringify(p.colors)) : [];
      renderDraftColors();
    }
    renderSavedProductsPicker();
  };

  function renderProductDropdowns() {
    const opts = `<option value="">-- Chọn sản phẩm --</option>` +
      affProducts.map((p) => `<option value="${p.id}">${escHtml(p.name)}${p.price ? " (" + escHtml(p.price) + ")" : ""}</option>`).join("");
    if ($("affDanceProduct")) {
      const prev = $("affDanceProduct").value;
      $("affDanceProduct").innerHTML = opts;
      if (prev) $("affDanceProduct").value = prev;
      renderDanceColorPicker();
    }
    if ($("affPrmProduct")) {
      const prevPrm = $("affPrmProduct").value;
      $("affPrmProduct").innerHTML = opts;
      if (prevPrm) $("affPrmProduct").value = prevPrm;
    }
  }

  function renderDanceColorPicker() {
    const box = $("affDanceColorPicker");
    if (!box) return;
    const pid = $("affDanceProduct")?.value || "";
    const prod = affProducts.find((p) => p.id === pid);
    if (!prod || !Array.isArray(prod.colors) || !prod.colors.length) {
      box.innerHTML = `<span class="muted">Chọn sản phẩm phía trên để xem &amp; lọc từng màu sản phẩm.</span>`;
      return;
    }
    box.innerHTML = prod.colors.map((c) => {
      const name = c.name || "Mặc định";
      const act = selectedDanceColors.size === 0 || selectedDanceColors.has(name);
      return `<button type="button" class="tag-pill ${act ? "active" : ""}" onclick="window.__affToggleDanceColor('${name.replace(/'/g, "\\'")}')">${escHtml(name)}</button>`;
    }).join("");
  }

  window.__affToggleDanceColor = (name) => {
    const pid = $("affDanceProduct")?.value || "";
    const prod = affProducts.find((p) => p.id === pid);
    const allNames = (prod?.colors || []).map((c) => c.name || "Mặc định");
    if (selectedDanceColors.size === 0) {
      allNames.forEach((n) => { if (n !== name) selectedDanceColors.add(n); });
    } else if (selectedDanceColors.has(name)) {
      selectedDanceColors.delete(name);
    } else {
      selectedDanceColors.add(name);
    }
    if (selectedDanceColors.size >= allNames.length) selectedDanceColors.clear();
    renderDanceColorPicker();
  };

  if ($("affDanceProduct")) {
    $("affDanceProduct").addEventListener("change", () => {
      selectedDanceColors.clear();
      renderDanceColorPicker();
      const prod = affProducts.find((p) => p.id === $("affDanceProduct").value);
      if (prod && $("affDanceCtaText") && !$("affDanceCtaText").value.trim()) {
        $("affDanceCtaText").value = prod.price ? `${prod.price} · Bấm giỏ hàng góc trái` : `${prod.name} · Chốt đơn ngay`;
      }
    });
  }

  function renderSalesFormatOptions() {
    const groupSel = $("affSalesFormatGroup");
    const fmtSel = $("affSalesFormatSelect");
    if (!fmtSel) return;
    const grp = groupSel?.value || "";
    const filtered = grp ? affFormats.filter((f) => f.group === grp) : affFormats;
    fmtSel.innerHTML = `<option value="auto">✨ Tự động chọn dạng hợp nhất với SP</option>` +
      `<option value="__AI_NEW__">🧠 AI tự sáng tạo dạng MỚI riêng cho SP này</option>` +
      filtered.map((f) => `<option value="${f.id}">${f.groupLabel} — ${f.name}</option>`).join("");
  }

  if ($("affSalesFormatGroup")) {
    $("affSalesFormatGroup").addEventListener("change", renderSalesFormatOptions);
  }

  if ($("btnAffAiCustomFormat")) {
    $("btnAffAiCustomFormat").addEventListener("click", async () => {
      const pName = $("affProdName")?.value.trim() || "Sản phẩm Affiliate";
      const btn = $("btnAffAiCustomFormat");
      btn.disabled = true;
      try {
        const res = await apiJson("/api/affiliate/presets/custom", {
          method: "POST",
          body: JSON.stringify({ productInfo: pName, hint: $("affSalesCustomPrompt")?.value.trim() || "" })
        });
        affFormats = res.formats || affFormats;
        if ($("affSalesFormatGroup")) $("affSalesFormatGroup").value = "custom_ai";
        renderSalesFormatOptions();
        if (res.format?.id && $("affSalesFormatSelect")) $("affSalesFormatSelect").value = res.format.id;
        toast(`AI đã sáng tạo & lưu dạng mới: "${res.format?.name}"`, "ok");
      } catch (err) {
        toast("Lỗi sáng tạo dạng mới: " + err.message, "err");
      } finally {
        btn.disabled = false;
      }
    });
  }

  if ($("btnAffSalesPlan")) {
    $("btnAffSalesPlan").addEventListener("click", async () => {
      const pid = Array.from(selectedProductIds)[0] || "";
      if (!pid && !$("affProdName").value.trim()) {
        toast("Vui lòng nhập hoặc Soi 1 sản phẩm trước.", "err");
        return;
      }
      const btn = $("btnAffSalesPlan");
      btn.disabled = true;
      btn.textContent = "⏳ Đang lên kịch bản...";
      try {
        const res = await apiJson("/api/affiliate/sales/plan", {
          method: "POST",
          body: JSON.stringify({
            productId: pid,
            product: pid ? undefined : {
              name: $("affProdName").value.trim(),
              price: $("affProdPrice").value.trim(),
              description: $("affProdDesc").value.trim(),
              colors: draftColors
            },
            kocId: Array.from(selectedSalesKocIds)[0] || "",
            formatId: $("affSalesFormatSelect").value,
            durationSec: parseInt($("affSalesDuration").value, 10) || 10,
            aspectRatio: $("affSalesAspect").value,
            customPrompt: $("affSalesCustomPrompt").value.trim()
          })
        });
        plannedSalesScenes = res.scenes || [];
        renderReviewedSalesScenes();
        $("affSalesReviewCard").classList.remove("hidden");
        toast(`Đã lên kịch bản dạng "${res.format?.name || "Tự động"}"!`, "ok");
      } catch (err) {
        toast("Lỗi lên kịch bản: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "📝 Lên Kịch Bản Duyệt / Sửa từng cảnh";
      }
    });
  }

  function renderReviewedSalesScenes() {
    const box = $("affSalesScenesReview");
    if (!box) return;
    box.innerHTML = plannedSalesScenes.map((sc, i) => `
      <div class="batch-scene-mini">
        <strong>Cảnh ${i + 1} (${sc.durationSec || 5}s)</strong>
        <label class="muted" style="display:block;margin-top:4px;">Prompt hình ảnh</label>
        <textarea rows="3" onchange="window.__affEditDraftScene(${i},'visualPrompt',this.value)">${sc.visualPrompt || ""}</textarea>
        <label class="muted" style="display:block;margin-top:4px;">Chuyển động</label>
        <input type="text" value="${(sc.motionPrompt || "").replace(/"/g, "&quot;")}" onchange="window.__affEditDraftScene(${i},'motionPrompt',this.value)" />
        <label class="muted" style="display:block;margin-top:4px;">Lời thoại KOC / Voiceover</label>
        <textarea rows="2" onchange="window.__affEditDraftScene(${i},'narration',this.value)">${sc.narration || ""}</textarea>
      </div>`).join("");
  }

  window.__affEditDraftScene = (i, k, v) => {
    if (plannedSalesScenes[i]) {
      plannedSalesScenes[i][k] = v;
      if (k === "narration") plannedSalesScenes[i].subtitle = v;
    }
  };

  async function submitSalesBatch(useReviewedScenes) {
    let pids = Array.from(selectedProductIds);
    if (!pids.length) {
      if ($("affProdName").value.trim()) {
        // Tu dong luu san pham dang nhap truoc khi chay A-Z
        const ing = await apiJson("/api/affiliate/products/ingest", {
          method: "POST",
          body: JSON.stringify({
            url: $("affProdUrl").value.trim(),
            name: $("affProdName").value.trim(),
            price: $("affProdPrice").value.trim(),
            soldCount: $("affProdSold").value.trim(),
            sizes: $("affProdSizes").value.trim(),
            description: $("affProdDesc").value.trim(),
            colors: draftColors
          })
        });
        if (ing.product?.id) pids = [ing.product.id];
      } else {
        toast("Vui lòng chọn ít nhất 1 sản phẩm (hoặc nhập tên SP).", "err");
        return;
      }
    }
    const res = await apiJson("/api/affiliate/sales/submit", {
      method: "POST",
      body: JSON.stringify({
        productIds: pids,
        kocIds: Array.from(selectedSalesKocIds),
        formatId: $("affSalesFormatSelect").value,
        durationSec: parseInt($("affSalesDuration").value, 10) || 10,
        aspectRatio: $("affSalesAspect").value,
        resolution: $("affSalesResolution").value,
        musicId: $("affSalesMusicSelect").value,
        burnSubtitles: !!$("affSalesBurnSub")?.checked,
        customPrompt: $("affSalesCustomPrompt").value.trim(),
        videoProvider: $("affVideoProvider")?.value || "muse",
        googleModel: $("affGoogleModel")?.value || "veo-3.1-fast-generate-preview",
        fallbackToMuse: $("affFallbackMuse") ? !!$("affFallbackMuse").checked : true,
        autoAZ: true,
        scenes: useReviewedScenes ? plannedSalesScenes : []
      })
    });
    toast(`Đã đẩy ${res.queuedCount || 0} job vào Hàng đợi đa luồng SSE!`, "ok");
    await loadAffJobs();
    openAffTab("aff-queue");
  }

  if ($("btnAffSalesSubmitAZ")) {
    $("btnAffSalesSubmitAZ").addEventListener("click", async () => {
      try { await submitSalesBatch(false); } catch (err) { toast(err.message, "err"); }
    });
  }
  if ($("btnAffSalesRenderReviewed")) {
    $("btnAffSalesRenderReviewed").addEventListener("click", async () => {
      try { await submitSalesBatch(true); } catch (err) { toast(err.message, "err"); }
    });
  }

  // ==================== TAB 2: NHẢY THEO TREND ====================
  function renderDanceWatchlist() {
    const statusEl = $("affDanceCronStatus");
    if (statusEl) {
      const lastStr = danceLastCronAt
        ? new Date(danceLastCronAt).toLocaleString("vi-VN")
        : "Tự động kiểm tra mỗi 24h";
      statusEl.textContent = `Đang theo dõi ${danceWatchlist.length} kênh/hashtag · Cron quét 24h/lần miễn phí · Lần gần nhất: ${lastStr}`;
    }
    const box = $("affDanceWatchlist");
    if (!box) return;
    if (!danceWatchlist.length) {
      box.innerHTML = `<span class="muted">Chưa có kênh theo dõi nào — thêm kênh TikTok/FB/YT ở trên.</span>`;
      return;
    }
    box.innerHTML = danceWatchlist.map((ch) => {
      const scanInfo = ch.lastScanAt ? ` · +${ch.lastNewCount || 0} mới` : "";
      return `
        <div class="tag-pill active" style="display:inline-flex;align-items:center;gap:6px;cursor:default;">
          <span>${ch.dailyCron ? "🕒" : "📌"} ${escHtml(ch.label || ch.query)}${scanInfo}</span>
          <button type="button" class="btn btn-ghost btn-sm" style="padding:1px 6px;font-size:11px;" onclick="window.__affScanOneWl('${ch.id}')">Quét</button>
          <button type="button" class="btn btn-danger btn-sm" style="padding:1px 6px;font-size:11px;" onclick="window.__affDelWl('${ch.id}')">✕</button>
        </div>`;
    }).join("");
  }

  window.__affScanOneWl = async (id) => {
    toast("Đang quét kênh theo dõi & lọc trùng + soi Muse Vision...", "info");
    try {
      const res = await apiJson("/api/affiliate/dance/watchlist/run-now", {
        method: "POST",
        body: JSON.stringify({ channelId: id })
      });
      danceWatchlist = res.channels || danceWatchlist;
      scannedDanceItems = res.catalog || scannedDanceItems;
      danceLastCronAt = res.lastCronRunAt || Date.now();
      renderDanceWatchlist();
      renderScannedDanceGrid();
      toast(`Quét xong! Tìm thấy ${res.newCount || 0} video nhảy mới (đã lọc trùng).`, "ok");
    } catch (err) { toast("Lỗi quét kênh: " + err.message, "err"); }
  };

  window.__affDelWl = async (id) => {
    try {
      await apiJson(`/api/affiliate/dance/watchlist/${id}`, { method: "DELETE" });
      await loadAffDanceWatchlist();
    } catch (err) { toast(err.message, "err"); }
  };

  if ($("btnAffDanceWlAdd")) {
    $("btnAffDanceWlAdd").addEventListener("click", async () => {
      const query = $("affDanceWlQuery")?.value.trim() || "";
      if (!query) { toast("Nhập link kênh, #hashtag hoặc từ khóa.", "err"); return; }
      const btn = $("btnAffDanceWlAdd");
      btn.disabled = true;
      btn.textContent = "⏳ Đang thêm...";
      try {
        const res = await apiJson("/api/affiliate/dance/watchlist/add", {
          method: "POST",
          body: JSON.stringify({
            label: $("affDanceWlLabel")?.value.trim() || "",
            query,
            limit: 6,
            dailyCron: !!$("affDanceWlDaily")?.checked,
            autoScreen: !!$("affDanceWlAutoScreen")?.checked,
            runNow: true
          })
        });
        $("affDanceWlLabel").value = "";
        $("affDanceWlQuery").value = "";
        danceWatchlist = res.channels || danceWatchlist;
        if (res.catalog) scannedDanceItems = res.catalog;
        danceLastCronAt = res.lastCronRunAt || Date.now();
        renderDanceWatchlist();
        renderScannedDanceGrid();
        toast(`Đã thêm kênh theo dõi & quét được ${res.newCount || 0} video mới!`, "ok");
      } catch (err) { toast("Lỗi thêm kênh: " + err.message, "err"); }
      finally {
        btn.disabled = false;
        btn.textContent = "+ Theo dõi kênh";
      }
    });
  }

  if ($("btnAffDanceRunCron")) {
    $("btnAffDanceRunCron").addEventListener("click", async () => {
      const btn = $("btnAffDanceRunCron");
      btn.disabled = true;
      btn.textContent = "⏳ Đang quét toàn bộ kênh...";
      try {
        const res = await apiJson("/api/affiliate/dance/watchlist/run-now", { method: "POST", body: "{}" });
        danceWatchlist = res.channels || danceWatchlist;
        scannedDanceItems = res.catalog || scannedDanceItems;
        danceLastCronAt = res.lastCronRunAt || Date.now();
        renderDanceWatchlist();
        renderScannedDanceGrid();
        toast(`Đã quét hết Watchlist · Có ${res.newCount || 0} video mới đạt chuẩn!`, "ok");
      } catch (err) { toast("Lỗi chạy Watchlist: " + err.message, "err"); }
      finally {
        btn.disabled = false;
        btn.textContent = "⚡ Quét tất cả kênh ngay";
      }
    });
  }

  if ($("btnAffDanceClearCatalog")) {
    $("btnAffDanceClearCatalog").addEventListener("click", async () => {
      try {
        await apiJson("/api/affiliate/dance/catalog/clear", { method: "POST", body: "{}" });
        scannedDanceItems = [];
        selectedDanceSampleUrls.clear();
        renderScannedDanceGrid();
        toast("Đã dọn sạch kho video nhảy mẫu.", "ok");
      } catch (err) { toast(err.message, "err"); }
    });
  }

  if ($("affDanceFilterPassed")) {
    $("affDanceFilterPassed").addEventListener("change", renderScannedDanceGrid);
  }

  if ($("affDanceAudioMode")) {
    $("affDanceAudioMode").addEventListener("change", () => {
      const mode = $("affDanceAudioMode").value;
      const sel = $("affDanceMusicSelect");
      if (sel) sel.disabled = mode !== "trend_music";
    });
  }

  if ($("btnAffDanceScan")) {
    $("btnAffDanceScan").addEventListener("click", async () => {
      const btn = $("btnAffDanceScan");
      btn.disabled = true;
      btn.textContent = "⏳ Đang quét & chấm điểm Vision...";
      try {
        const res = await apiJson("/api/affiliate/dance/scan", {
          method: "POST",
          body: JSON.stringify({
            query: $("affDanceQuery").value.trim(),
            limit: 12,
            autoScreen: !!$("affDanceAutoScreen")?.checked,
            excludeWarning: false,
            appendCatalog: true
          })
        });
        scannedDanceItems = res.catalog || res.items || [];
        renderScannedDanceGrid();
        const foundCnt = (res.items || []).length;
        toast(`Quét xong ${foundCnt} video nhảy · Đã cập nhật kho mẫu!`, "ok");
      } catch (err) {
        toast("Lỗi quét trend: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "🔍 Quét Video Nhảy Hot";
      }
    });
  }

  if ($("btnAffDanceScreenManual")) {
    $("btnAffDanceScreenManual").addEventListener("click", async () => {
      const urls = ($("affDanceManualUrls")?.value || "").split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
      if (!urls.length) { toast("Dán ít nhất 1 link video vào ô trên trước.", "err"); return; }
      const btn = $("btnAffDanceScreenManual");
      btn.disabled = true;
      btn.textContent = "⏳ Đang trích khung & soi Muse Vision...";
      try {
        const res = await apiJson("/api/affiliate/dance/screen", {
          method: "POST",
          body: JSON.stringify({ urls })
        });
        scannedDanceItems = res.catalog || scannedDanceItems;
        (res.items || []).forEach((it) => {
          if (selectedDanceSampleUrls.size < 12 && it.screeningStatus !== "warning") {
            selectedDanceSampleUrls.add(it.url);
          }
        });
        renderScannedDanceGrid();
        toast(`Đã soi xong ${(res.items || []).length} link và tự đếm số người nhảy!`, "ok");
      } catch (err) {
        toast("Lỗi soi Vision: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "🧠 Soi Vision link vừa dán";
      }
    });
  }

  function renderScannedDanceGrid() {
    if ($("affDanceSelectedCount")) {
      $("affDanceSelectedCount").textContent = `Đã chọn: ${selectedDanceSampleUrls.size} / 12 mẫu`;
    }
    const box = $("affDanceResultsGrid");
    if (!box) return;
    const onlyPassed = !!$("affDanceFilterPassed")?.checked;
    const list = onlyPassed
      ? scannedDanceItems.filter((it) => it.screeningStatus === "passed" || Number(it.qualityScore || 0) >= 60)
      : scannedDanceItems;

    if (!list.length) {
      box.innerHTML = `<div class="empty-state">${onlyPassed ? "Chưa có video đạt chuẩn >=60đ — bỏ tick lọc hoặc bấm Quét mới." : "Chưa có video quét được — bấm Quét Video Nhảy Hot hoặc dán link ở trên."}</div>`;
      return;
    }
    box.innerHTML = list.map((it) => {
      const url = it.url || "";
      const sel = selectedDanceSampleUrls.has(url);
      const st = it.screeningStatus || "unscreened";
      const score = Number(it.qualityScore || 0);
      const badgeClass = st === "passed" ? "badge-ok" : (st === "warning" ? "badge-err" : "badge-ghost");
      const badgeLabel = st === "passed"
        ? `✓ Đạt ${score}đ · ${it.personCount || 1} người`
        : (st === "warning" ? `⚠ Thấp ${score}đ · ${it.personCount || 1} người` : `Chưa soi · ~${it.personCount || 1} người`);
      const visTags = [
        it.fullBodyVisible ? "Toàn thân" : "Cận cảnh",
        it.goodLighting ? "Đủ sáng" : "Thiếu sáng"
      ].join(" · ");
      const segs = Array.isArray(it.motionSegments) ? it.motionSegments.length : 0;
      const safeOnClick = url.replace(/\\/g, "\\\\").replace(/'/g, "\\'");

      return `
        <div class="char-card" style="border-color:${sel ? "#22c55e" : "var(--border)"};cursor:pointer;" onclick="window.__affToggleDanceSample('${safeOnClick}')">
          ${it.thumbnail ? `<img src="${escHtml(it.thumbnail)}" alt="${escHtml(it.title)}" loading="lazy" />` : `<div class="empty-state">💃 Trend</div>`}
          <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;flex-wrap:wrap;">
            <span class="badge ${badgeClass}">${badgeLabel}</span>
            <span class="badge badge-ghost">${it.duration || 15}s</span>
          </div>
          <strong style="font-size:12.5px;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden;">${escHtml(it.title || "Video Trend")}</strong>
          <div class="muted" style="font-size:11px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${escHtml(it.channel || "Creator VN")} · ${visTags}${segs ? ` · ${segs} nhịp` : ""}</div>
          ${it.screeningSummary ? `<div class="muted" style="font-size:11px;line-height:1.35;">${escHtml(it.screeningSummary)}</div>` : ""}
          <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;margin-top:auto;">
            <span class="badge ${sel ? "badge-ok" : "badge-ghost"}">${sel ? "✓ Đã chọn" : "+ Chọn mẫu"}</span>
            <button type="button" class="btn btn-ghost btn-sm" style="padding:2px 6px;font-size:11px;" onclick="event.stopPropagation();window.__affDelCatalogItem('${it.id}')">Xóa</button>
          </div>
        </div>`;
    }).join("");
  }

  window.__affDelCatalogItem = async (id) => {
    try {
      await apiJson(`/api/affiliate/dance/catalog/${id}`, { method: "DELETE" });
      scannedDanceItems = scannedDanceItems.filter((x) => x.id !== id);
      renderScannedDanceGrid();
    } catch (err) { toast(err.message, "err"); }
  };

  window.__affToggleDanceSample = (url) => {
    if (selectedDanceSampleUrls.has(url)) selectedDanceSampleUrls.delete(url);
    else if (selectedDanceSampleUrls.size < 12) selectedDanceSampleUrls.add(url);
    else toast("Chỉ chọn tối đa 12 video mẫu trong một lần.", "warn");
    renderScannedDanceGrid();
  };

  if ($("btnAffDanceSubmit")) {
    $("btnAffDanceSubmit").addEventListener("click", async () => {
      const manualLines = ($("affDanceManualUrls")?.value || "").split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
      const samples = [];
      const personMode = $("affDancePersons")?.value || "auto";
      selectedDanceSampleUrls.forEach((u) => {
        const found = scannedDanceItems.find((x) => x.url === u);
        const pCount = personMode === "auto"
          ? (Number(found?.personCount || 0) || Math.max(1, selectedDanceKocIds.size))
          : (parseInt(personMode, 10) || 1);
        samples.push({
          url: u,
          title: found?.title || "Nhảy Trend",
          dedupKey: found?.dedupKey || "",
          motionSegments: found?.motionSegments || [],
          personCount: Math.max(1, Math.min(3, pCount))
        });
      });
      manualLines.forEach((u, idx) => {
        if (!selectedDanceSampleUrls.has(u) && samples.length < 12) {
          const found = scannedDanceItems.find((x) => x.url === u);
          const pCount = personMode === "auto"
            ? (Number(found?.personCount || 0) || Math.max(1, selectedDanceKocIds.size))
            : (parseInt(personMode, 10) || 1);
          samples.push({
            url: u,
            title: found?.title || `Nhảy Trend #${idx + 1}`,
            dedupKey: found?.dedupKey || "",
            motionSegments: found?.motionSegments || [],
            personCount: Math.max(1, Math.min(3, pCount))
          });
        }
      });
      if (!samples.length) {
        toast("Vui lòng chọn ít nhất 1 video nhảy mẫu hoặc dán link.", "err");
        return;
      }
      const durVal = $("affDanceDur")?.value || "match_sample";
      const durationMode = durVal === "match_sample" ? "match_sample" : "fixed";
      const targetDurationSec = durVal === "match_sample" ? 30 : (parseInt(durVal, 10) || 20);
      const audioMode = $("affDanceAudioMode")?.value || "original";
      const musicId = $("affDanceMusicSelect")?.value || "";
      if (audioMode === "trend_music" && !musicId) {
        toast("Bạn đã chọn đổi nhạc — vui lòng chọn 1 bài trong Kho Nhạc Trend!", "err");
        return;
      }

      const btn = $("btnAffDanceSubmit");
      btn.disabled = true;
      try {
        const res = await apiJson("/api/affiliate/dance/submit", {
          method: "POST",
          body: JSON.stringify({
            samples,
            kocIds: Array.from(selectedDanceKocIds),
            productId: $("affDanceProduct")?.value || "",
            colorNames: Array.from(selectedDanceColors),
            durationMode,
            targetDurationSec,
            audioMode,
            musicId,
            showCtaOverlay: !!$("affDanceShowCta")?.checked,
            ctaText: $("affDanceCtaText")?.value.trim() || "",
            aspectRatio: "9:16",
            resolution: "1080p",
            videoProvider: $("affVideoProvider")?.value || "muse",
            googleModel: $("affGoogleModel")?.value || "veo-3.1-fast-generate-preview",
            fallbackToMuse: $("affFallbackMuse") ? !!$("affFallbackMuse").checked : true
          })
        });
        toast(`Đã đẩy ${res.queuedCount} job Nhảy Trend vào Hàng đợi (xoay vòng 12 bối cảnh)!`, "ok");
        await loadAffJobs();
        openAffTab("aff-queue");
      } catch (err) {
        toast("Lỗi gửi job nhảy: " + err.message, "err");
      } finally {
        btn.disabled = false;
      }
    });
  }

  // ==================== TAB 3: NHẠC TREND ====================
  if ($("btnAffMusAdd")) {
    $("btnAffMusAdd").addEventListener("click", async () => {
      const btn = $("btnAffMusAdd");
      btn.disabled = true;
      btn.textContent = "⏳ Đang xử lý nhạc...";
      try {
        let uploadedUrl = "";
        const file = $("affMusFile")?.files?.[0];
        if (file) {
          const up = await uploadAffFile(file);
          uploadedUrl = up.url;
        }
        await apiJson("/api/affiliate/music/add", {
          method: "POST",
          body: JSON.stringify({
            title: $("affMusTitle").value.trim() || file?.name || "Nhạc Trend Mới",
            region: $("affMusRegion").value,
            category: $("affMusCategory").value.trim(),
            trimLengthSec: parseInt($("affMusTrim").value, 10) || 0,
            commercialUse: !!$("affMusCommercial")?.checked,
            sourceUrl: $("affMusUrl").value.trim(),
            uploadedUrl
          })
        });
        $("affMusTitle").value = "";
        $("affMusUrl").value = "";
        if ($("affMusFile")) $("affMusFile").value = "";
        await loadAffMusic();
        toast("Đã thêm nhạc trend vào kho!", "ok");
      } catch (err) {
        toast("Lỗi thêm nhạc: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "+ Lưu vào Kho Nhạc Trend";
      }
    });
  }

  function renderMusicLibraryAndDropdown() {
    const trackOpts = affMusicTracks.map((t) => `<option value="${t.id}">🎵 ${escHtml(t.title)} (${t.durationSec}s${t.commercialUse ? " · ✅ Thương mại" : ""})</option>`).join("");
    if ($("affSalesMusicSelect")) {
      const cur = $("affSalesMusicSelect").value;
      $("affSalesMusicSelect").innerHTML = `<option value="">🔇 Không chèn nhạc nền</option>` + trackOpts;
      if (cur) $("affSalesMusicSelect").value = cur;
    }
    if ($("affDanceMusicSelect")) {
      const curD = $("affDanceMusicSelect").value;
      $("affDanceMusicSelect").innerHTML = `<option value="">-- Chọn bài nhạc trend --</option>` + trackOpts;
      if (curD) $("affDanceMusicSelect").value = curD;
    }
    const box = $("affMusicList");
    if (!box) return;
    if (!affMusicTracks.length) {
      box.innerHTML = `<div class="empty-state">Chưa có bài nhạc trend nào trong kho.</div>`;
      return;
    }
    box.innerHTML = affMusicTracks.map((t) => `
      <div class="voice-item" style="display:flex;flex-wrap:wrap;justify-content:space-between;align-items:center;gap:10px;">
        <div style="flex:1;min-width:220px;">
          <strong>🎵 ${t.title}</strong>
          <div class="muted" style="font-size:12px;">${t.region} · ${t.category} · ${t.durationSec}s · ${t.commercialUse ? "✅ An toàn thương mại" : "⚠ Kiểm tra bản quyền"}</div>
        </div>
        <audio controls src="${t.audioUrl}" style="height:32px;"></audio>
        <button class="btn btn-danger btn-sm" type="button" onclick="window.__affDelMusic('${t.id}')">Xóa</button>
      </div>`).join("");
  }

  window.__affDelMusic = async (id) => {
    try {
      await apiJson(`/api/affiliate/music/${id}`, { method: "DELETE" });
      loadAffMusic();
    } catch (err) { toast(err.message, "err"); }
  };

  // ==================== TAB 4: NHÂN VẬT KOC ====================
  async function loadAffKocVoices() {
    const sel = $("affKocVoice");
    if (!sel) return;
    try {
      const data = await apiJson("/api/voices?language=vi");
      const voices = data.voices || data.data || [];
      const gWant = $("affKocGender")?.value || "female";
      const filtered = voices.filter((v) => {
        const g = (v.gender || "").toLowerCase();
        const n = (v.name || "").toLowerCase();
        return gWant === "male" ? (g.includes("male") || n.includes("nam")) : (g.includes("female") || n.includes("nữ") || n.includes("nu"));
      });
      const list = filtered.length ? filtered : voices;
      sel.innerHTML = `<option value="">Tự động theo giới tính</option>` +
        list.map((v) => `<option value="${v.id}">${v.name || v.id}</option>`).join("");
    } catch {}
  }

  if ($("affKocGender")) $("affKocGender").addEventListener("change", loadAffKocVoices);

  if ($("btnAffKocAutoDesign")) {
    $("btnAffKocAutoDesign").addEventListener("click", async () => {
      const btn = $("btnAffKocAutoDesign");
      btn.disabled = true;
      btn.textContent = "⏳ AI đang thiết kế KOC...";
      try {
        const res = await apiJson("/api/affiliate/kocs/auto-design", {
          method: "POST",
          body: JSON.stringify({
            productInfo: $("affProdName")?.value.trim() || $("affKocPersona").value.trim() || "Thời trang & Gia dụng",
            channel: $("affKocChannel").value.trim()
          })
        });
        const d = res.design || {};
        if (d.name) $("affKocName").value = d.name;
        if (d.gender) { $("affKocGender").value = d.gender; loadAffKocVoices(); }
        if (d.persona) $("affKocPersona").value = d.persona;
        $("affKocPersona").dataset.promptDna = d.promptDna || "";
        toast(`AI đã thiết kế KOC "${d.name || "mới"}" hợp ngành hàng!`, "ok");
      } catch (err) {
        toast("Lỗi thiết kế KOC: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "🤖 AI Tự thiết kế KOC hợp ngành hàng";
      }
    });
  }

  if ($("btnAffKocCreate")) {
    $("btnAffKocCreate").addEventListener("click", async () => {
      const btn = $("btnAffKocCreate");
      btn.disabled = true;
      btn.textContent = "⏳ Đang tạo bộ ảnh KOC đa góc...";
      try {
        const sampleImages = [];
        const file = $("affKocSampleFile")?.files?.[0];
        if (file) {
          const up = await uploadAffFile(file);
          sampleImages.push(up.url);
        }
        await apiJson("/api/affiliate/kocs/create", {
          method: "POST",
          body: JSON.stringify({
            name: $("affKocName").value.trim() || "KOC Việt",
            channel: $("affKocChannel").value.trim() || "Kênh chính",
            gender: $("affKocGender").value,
            voiceId: $("affKocVoice").value,
            persona: $("affKocPersona").value.trim(),
            promptDna: $("affKocPersona").dataset.promptDna || "",
            autoGenerateSheet: !!$("affKocGenSheet")?.checked,
            sampleImages
          })
        });
        $("affKocName").value = "";
        if ($("affKocSampleFile")) $("affKocSampleFile").value = "";
        await loadAffKocs();
        toast("Đã tạo & lưu KOC vào thư viện kênh!", "ok");
      } catch (err) {
        toast("Lỗi tạo KOC: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = "💾 Tạo & Lưu KOC vào Kênh";
      }
    });
  }

  function renderKocPickersAndLibrary() {
    if ($("affSalesKocPicker")) {
      $("affSalesKocPicker").innerHTML = affKocs.length
        ? affKocs.map((k) => `<button type="button" class="tag-pill ${selectedSalesKocIds.has(k.id) ? "active" : ""}" onclick="window.__affToggleSalesKoc('${k.id}')">${k.name} (${k.channel})</button>`).join("")
        : `<span class="muted">Chưa có KOC — bấm Chạy A-Z hệ thống sẽ tự thiết kế, hoặc qua tab "Nhân vật KOC" để tạo trước.</span>`;
    }
    if ($("affDanceKocPicker")) {
      $("affDanceKocPicker").innerHTML = affKocs.length
        ? affKocs.map((k) => `<button type="button" class="tag-pill ${selectedDanceKocIds.has(k.id) ? "active" : ""}" onclick="window.__affToggleDanceKoc('${k.id}')">${k.name} (${k.channel})</button>`).join("")
        : `<span class="muted">Chưa có KOC — hệ thống sẽ dùng KOC tự động.</span>`;
    }
    if ($("affPrmKoc")) {
      const cur = $("affPrmKoc").value;
      $("affPrmKoc").innerHTML = `<option value="">Không chọn KOC</option>` +
        affKocs.map((k) => `<option value="${k.id}">${k.name} (${k.channel})</option>`).join("");
      if (cur) $("affPrmKoc").value = cur;
    }
    const grid = $("affKocGrid");
    if (!grid) return;
    if (!affKocs.length) {
      grid.innerHTML = `<div class="empty-state">Chưa có KOC nào được lưu.</div>`;
      return;
    }
    grid.innerHTML = affKocs.map((k) => {
      const imgs = Array.isArray(k.imageUrls) ? k.imageUrls : [];
      return `
        <div class="char-card">
          ${k.frontUrl ? `<img src="${k.frontUrl}" alt="${k.name}" />` : `<div class="empty-state">KOC</div>`}
          <div style="display:flex;justify-content:space-between;align-items:center;">
            <strong>${k.name}</strong>
            <span class="badge badge-java">${k.channel}</span>
          </div>
          <div class="muted" style="font-size:11.5px;">${k.persona || ""}</div>
          ${imgs.length > 1 ? `<div style="display:flex;gap:4px;margin-top:6px;">${imgs.map((u) => `<img src="${u}" style="height:44px;width:44px;object-fit:cover;border-radius:6px;" />`).join("")}</div>` : ""}
          <button class="btn btn-danger btn-sm" style="margin-top:8px;" type="button" onclick="window.__affDelKoc('${k.id}')">Xóa KOC</button>
        </div>`;
    }).join("");
  }

  window.__affToggleSalesKoc = (id) => {
    if (selectedSalesKocIds.has(id)) selectedSalesKocIds.delete(id);
    else selectedSalesKocIds.add(id);
    renderKocPickersAndLibrary();
  };

  window.__affToggleDanceKoc = (id) => {
    if (selectedDanceKocIds.has(id)) selectedDanceKocIds.delete(id);
    else if (selectedDanceKocIds.size < 3) selectedDanceKocIds.add(id);
    else toast("Tối đa 3 KOC cho video nhảy.", "warn");
    renderKocPickersAndLibrary();
  };

  window.__affDelKoc = async (id) => {
    try {
      await apiJson(`/api/affiliate/kocs/${id}`, { method: "DELETE" });
      loadAffKocs();
    } catch (err) { toast(err.message, "err"); }
  };

  // ==================== TAB 5: VIDEO TỪ PROMPT ====================
  if ($("affPrmLines")) {
    $("affPrmLines").addEventListener("input", () => {
      const count = $("affPrmLines").value.split(/\r?\n/).map((l) => l.trim()).filter(Boolean).length;
      if ($("affPromptEstimate")) $("affPromptEstimate").textContent = `Ước tính: ${count} video`;
    });
  }

  if ($("btnAffPromptDispatch")) {
    $("btnAffPromptDispatch").addEventListener("click", async () => {
      const prompts = ($("affPrmLines")?.value || "").split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
      if (!prompts.length) {
        toast("Vui lòng nhập ít nhất 1 dòng prompt.", "err");
        return;
      }
      try {
        const res = await apiJson("/api/affiliate/prompt/dispatch", {
          method: "POST",
          body: JSON.stringify({
            prompts,
            productId: $("affPrmProduct").value,
            kocId: $("affPrmKoc").value,
            aspectRatio: $("affPrmAspect").value,
            durationSec: parseInt($("affPrmDur").value, 10) || 10,
            resolution: "1080p",
            videoProvider: $("affVideoProvider")?.value || "muse",
            googleModel: $("affGoogleModel")?.value || "veo-3.1-fast-generate-preview",
            fallbackToMuse: $("affFallbackMuse") ? !!$("affFallbackMuse").checked : true
          })
        });
        toast(`Đã đẩy ${res.queuedCount} video prompt vào Hàng đợi đa luồng!`, "ok");
        await loadAffJobs();
        openAffTab("aff-queue");
      } catch (err) {
        toast("Lỗi gửi batch prompt: " + err.message, "err");
      }
    });
  }

  // ==================== TAB 6: HÀNG ĐỢI & GIÁM SÁT (SSE + PARTIAL RETRY) ====================
  function updateQueuePauseBtn() {
    const btn = $("btnAffQueuePause");
    if (!btn) return;
    btn.textContent = affQueuePaused ? "▶ Tiếp tục Hàng đợi" : "⏸ Tạm dừng";
    btn.classList.toggle("btn-primary", affQueuePaused);
    btn.classList.toggle("btn-secondary", !affQueuePaused);
  }

  if ($("btnAffQueuePause")) {
    $("btnAffQueuePause").addEventListener("click", async () => {
      try {
        await apiJson("/api/affiliate/jobs/pause", {
          method: "POST",
          body: JSON.stringify({ paused: !affQueuePaused })
        });
      } catch (err) { toast(err.message, "err"); }
    });
  }

  if ($("btnAffQueueClear")) {
    $("btnAffQueueClear").addEventListener("click", async () => {
      try {
        await apiJson("/api/affiliate/jobs/clear", { method: "POST", body: "{}" });
        affJobs = [];
        renderQueueJobs();
      } catch (err) { toast(err.message, "err"); }
    });
  }

  if ($("btnAffQueueExportZip")) {
    $("btnAffQueueExportZip").addEventListener("click", async () => {
      try {
        const res = await fetch("/api/affiliate/jobs/export-zip", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ jobIds: [] })
        });
        if (!res.ok) throw new Error(await res.text());
        const blob = await res.blob();
        const a = document.createElement("a");
        a.href = URL.createObjectURL(blob);
        a.download = "xuong-affiliate-ai.zip";
        a.click();
        toast("Đã tải gói ZIP Xưởng Affiliate AI!", "ok");
      } catch (err) { toast("Lỗi xuất ZIP: " + err.message, "err"); }
    });
  }

  function renderQueueJobs() {
    const box = $("affQueueList");
    if (!box) return;
    if (!affJobs.length) {
      box.innerHTML = `<div class="empty-state">Chưa có job nào trong Xưởng Affiliate AI.</div>`;
      return;
    }
    const badges = {
      queued: `<span class="badge badge-warn">⏳ Chờ worker</span>`,
      processing: `<span class="badge badge-java">⚙️ Đang xử lý</span>`,
      succeeded: `<span class="badge badge-ok">✅ Hoàn tất</span>`,
      failed: `<span class="badge badge-err">❌ Thất bại</span>`
    };
    const musicOptions = `<option value="">🔇 Bản sạch không nhạc</option>` +
      affMusicTracks.map((m) => `<option value="${m.id}">🎵 ${escHtml(m.title)}</option>`).join("");

    box.innerHTML = affJobs.map((j) => {
      const jobMusicOpts = (j.type === "dance" && j.sampleAudioUrl
        ? `<option value="__ORIGINAL_SAMPLE__">🔊 Khôi phục nhạc gốc Video mẫu</option>`
        : "") + musicOptions;
      const scenes = Array.isArray(j.scenes) ? j.scenes : [];
      const scenesHtml = scenes.length ? `<div class="batch-scene-grid">${scenes.map((sc, sIdx) => `
        <div class="batch-scene-mini">
          <div style="display:flex;justify-content:space-between;align-items:center;">
            <strong>Cảnh ${sIdx + 1} (${sc.durationSec || 5}s)</strong>
            <span class="badge ${sc.status === "succeeded" ? "badge-ok" : (sc.status === "failed" ? "badge-err" : "badge-ghost")}">${sc.status || "pending"}</span>
          </div>
          <textarea rows="2" id="affScPrm_${j.id}_${sIdx}" style="margin-top:4px;">${sc.visualPrompt || ""}</textarea>
          <input type="text" id="affScNar_${j.id}_${sIdx}" value="${(sc.narration || "").replace(/"/g, "&quot;")}" placeholder="Lời thoại cảnh này..." style="margin-top:4px;" />
          <div style="display:flex;gap:6px;margin-top:6px;">
            <button class="btn btn-secondary btn-sm" type="button" onclick="window.__affRetryScene('${j.id}', ${sIdx})">🔄 Sửa &amp; Chạy lại cảnh ${sIdx + 1}</button>
          </div>
        </div>`).join("")}</div>` : "";

      const videoHtml = j.finalVideoUrl ? `
        <div style="margin-top:12px;">
          <video controls src="${j.finalVideoUrl}" style="max-height:300px;border-radius:10px;background:#000;"></video>
          <div class="btn-group" style="margin-top:8px;flex-wrap:wrap;align-items:center;">
            <a class="btn btn-secondary btn-sm" href="${j.finalVideoUrl}" download="${j.id}.mp4">⬇ Tải MP4</a>
            ${j.cleanMasterUrl && j.cleanMasterUrl !== j.finalVideoUrl ? `<a class="btn btn-ghost btn-sm" href="${j.cleanMasterUrl}" download="${j.id}_clean.mp4">⬇ Bản sạch (Clean)</a>` : ""}
            ${j.srtUrl ? `<a class="btn btn-ghost btn-sm" href="${j.srtUrl}" download="${j.id}.srt">⬇ Tải .srt</a>` : ""}
            <select id="affRemixSel_${j.id}" style="width:auto;padding:5px 8px;font-size:12px;">${jobMusicOpts}</select>
            <button class="btn btn-primary btn-sm" type="button" onclick="window.__affRemixJob('${j.id}')">🎵 Đổi nhạc tức thì (&lt;2s)</button>
          </div>
        </div>` : "";

      return `
        <div class="batch-item-card">
          <div class="batch-item-head">
            <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
              <strong>${escHtml(j.title || j.id)}</strong>
              ${badges[j.status] || badges.queued}
              <span class="badge badge-ghost">${escHtml(j.type || "sales")}</span>
              ${j.formatName ? `<span class="badge badge-ghost">${escHtml(j.formatName)}</span>` : ""}
              ${j.kocName ? `<span class="badge badge-java">👤 ${escHtml(j.kocName)}</span>` : ""}
              ${j.backgroundName ? `<span class="badge badge-ghost">📍 ${escHtml(j.backgroundName.split(",")[0])}</span>` : ""}
            </div>
            <div class="btn-group">
              <button class="btn btn-ghost btn-sm" type="button" onclick="window.__affRetryFullJob('${j.id}')">↻ Chạy lại</button>
              <button class="btn btn-danger btn-sm" type="button" onclick="window.__affDelJob('${j.id}')">✕</button>
            </div>
          </div>
          <div class="progress-box" style="margin-top:6px;">
            <div class="progress-label">
              <span style="font-size:12px;">${j.currentStep || "Đang chờ..."}</span>
              <span style="font-size:12px;">${j.progress || 0}%</span>
            </div>
            <div class="progress-track">
              <div class="progress-fill" style="width:${j.progress || 0}%;${j.status === "failed" ? "background:#ef4444;" : ""}"></div>
            </div>
          </div>
          ${scenesHtml}
          ${videoHtml}
        </div>`;
    }).join("");
  }

  window.__affRetryScene = async (jobId, sIdx) => {
    const vp = $(`affScPrm_${jobId}_${sIdx}`)?.value || "";
    const nar = $(`affScNar_${jobId}_${sIdx}`)?.value || "";
    try {
      await apiJson("/api/affiliate/jobs/retry-scene", {
        method: "POST",
        body: JSON.stringify({ jobId, sceneIndex: sIdx, visualPrompt: vp, narration: nar })
      });
      toast(`Đang chạy lại đúng Cảnh ${sIdx + 1} (giữ nguyên các cảnh đã xong)!`, "ok");
    } catch (err) { toast(err.message, "err"); }
  };

  window.__affRetryFullJob = async (jobId) => {
    try {
      await apiJson("/api/affiliate/jobs/retry", { method: "POST", body: JSON.stringify({ jobId }) });
      toast("Đã xếp hàng chạy lại job!", "ok");
    } catch (err) { toast(err.message, "err"); }
  };

  window.__affDelJob = async (jobId) => {
    try {
      await apiJson(`/api/affiliate/jobs/${jobId}`, { method: "DELETE" });
      loadAffJobs();
    } catch (err) { toast(err.message, "err"); }
  };

  window.__affRemixJob = async (jobId) => {
    const musicId = $(`affRemixSel_${jobId}`)?.value || "";
    const job = affJobs.find((x) => x.id === jobId);
    try {
      await apiJson("/api/affiliate/music/remix", {
        method: "POST",
        body: JSON.stringify({ jobId, musicId, duckVoice: job?.type !== "dance" })
      });
      toast("Đã đổi nhạc nền tức thì (< 2 giây)!", "ok");
    } catch (err) { toast("Lỗi đổi nhạc: " + err.message, "err"); }
  };

  // --- Google Flow / Veo Engine Selector Toggle ---
  function syncAffVideoProviderUi() {
    const prov = $("affVideoProvider")?.value || "muse";
    const isGoogle = prov === "google_flow" || prov === "google_veo";
    $("affGoogleModelWrap")?.classList.toggle("hidden", !isGoogle);
    $("affFallbackMuseWrap")?.classList.toggle("hidden", !isGoogle);
  }
  if ($("affVideoProvider")) {
    $("affVideoProvider").addEventListener("change", syncAffVideoProviderUi);
    syncAffVideoProviderUi();
  }

  // --- Activation Listener ---
  window.addEventListener("muse:tab", (ev) => {
    const tabId = ev.detail || "";
    if (tabId.startsWith("aff-")) {
      loadAllAffiliateData();
      if (tabId === "aff-koc") loadAffKocVoices();
    }
  });

  // Initial SSE & preset preload
  connectSse();
  loadAllAffiliateData();
  renderDraftColors();
})();
