(() => {
  const $ = (id) => document.getElementById(id);

  const STYLE_PRESETS = {
    webtoon: "Modern Vietnamese manhwa/webtoon color comic art, crisp ink lines, soft cel shading, expressive faces, NOT photorealistic",
    manga: "Japanese black-and-white manga comic art, clean ink linework, screentone shading, dramatic angles, NOT photorealistic",
    manhua: "Chinese manhua wuxia/historical comic art, ink brush lines, rich atmospheric muted colors, NOT photorealistic",
    "3d": "Stylized 3D animated comic film art, vibrant lighting, expressive stylized characters, clean frames",
    chibi: "Cute pastel chibi children's comic art, rounded proportions, warm playful ink outlines, clean colors"
  };

  const LAYOUT_OPTIONS = [
    ["1-1-1", "1-1-1 (3 hàng ngang)"],
    ["1-2", "1-2 (1 trên + 2 dưới)"],
    ["2-1", "2-1 (2 trên + 1 dưới)"],
    ["2x2", "2x2 (Lưới 4 khung)"],
    ["1-2-big", "1-2-big (1 + 2 + 1 lớn)"],
    ["big-2", "big-2 (1 lớn trên + 2 dưới)"],
    ["2-big", "2-big (2 trên + 1 lớn dưới)"],
    ["1-big-1", "1-big-1 (1 + 1 lớn giữa + 1)"],
    ["tall+2", "tall+2 (1 cao trái + 2 phải)"],
    ["splash", "splash (1 khung toàn trang)"]
  ];

  const LAYOUT_PANEL_COUNT = {
    "1-1-1": 3, "1-2": 3, "2-1": 3, "2x2": 4, "1-2-big": 4,
    "big-2": 3, "2-big": 3, "1-big-1": 3, "tall+2": 3, "splash": 1
  };

  let projectsList = [];
  let currentProjectId = "";
  let currentComic = null;
  let currentAssets = {};
  let currentEstimate = null;
  let currentProof = null;
  let activeJob = null;
  let jobWatchTimer = null;
  let currentStep = 1;
  const selectedVaultTags = new Set();
  let sheetFilterCat = "all";
  let sheetFilterPart = "all";
  let sheetSearchQuery = "";
  let batchSheetItems = [];
  let batchProjectId = "";
  let batchSeq = 1;

  const SHEET_CAT_META = {
    "Người": { icon: "👤", label: "Người" },
    "Vật": { icon: "🎒", label: "Vật" },
    "Cảnh": { icon: "🏞️", label: "Cảnh" },
    "Con vật": { icon: "🐾", label: "Con vật" },
    "Khác": { icon: "✨", label: "Khác" }
  };

  function normSheetCategory(raw, fallback = "Người") {
    const low = String(raw || "").trim().toLowerCase();
    if (!low) return fallback;
    if (low.includes("cảnh") || low.includes("canh") || low.includes("bối") || low.includes("boi") || low.includes("loc") || low.includes("scene") || low === "bg") return "Cảnh";
    if (low.includes("con vật") || low.includes("con vat") || low.includes("động vật") || low.includes("dong vat") || low.includes("thú") || low.includes("animal") || low.includes("pet")) return "Con vật";
    if (low.includes("vật") || low.includes("vat") || low.includes("đồ") || low.includes("đạo cụ") || low.includes("prop") || low.includes("item")) return "Vật";
    if (low.includes("khác") || low.includes("khac") || low.includes("other")) return "Khác";
    return "Người";
  }

  function foldViSlug(str) {
    return String(str || "")
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .replace(/[đĐ]/g, "d")
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, "_")
      .replace(/^_+|_+$/g, "");
  }

  function humanizeFileName(filename) {
    const stem = String(filename || "").replace(/\.[^/.]+$/, "").replace(/[_-]+/g, " ").trim();
    if (!stem) return "Ảnh mới";
    return stem.charAt(0).toUpperCase() + stem.slice(1);
  }

  function toast(msg, type = "info") {
    const box = $("toastContainer");
    if (!box) return;
    const el = document.createElement("div");
    el.className = `toast ${type}`;
    el.textContent = msg;
    box.appendChild(el);
    setTimeout(() => el.remove(), 4200);
  }

  function escHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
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

  // --- Navigation Steps (4 Steps) ---
  function setStep(stepNum) {
    const n = Math.max(1, Math.min(4, Number(stepNum) || 1));
    currentStep = n;
    if ($("cmStepBar")) {
      $("cmStepBar").querySelectorAll(".wizard-step").forEach((b) => {
        b.classList.toggle("active", Number(b.dataset.step) === n);
      });
    }
    for (let i = 1; i <= 4; i++) {
      const el = $(`cmStep${i}`);
      if (el) el.classList.toggle("hidden", i !== n);
    }
    if (n === 2) renderSheetsGrid();
    if (n === 3) renderPagesGallery();
    if (n === 4) { renderProofList(); renderWebtoonReader(); }
  }
  window.__cmSetStep = setStep;

  if ($("cmStepBar")) {
    $("cmStepBar").addEventListener("click", (e) => {
      const btn = e.target.closest(".wizard-step");
      if (btn) setStep(btn.dataset.step);
    });
  }

  if ($("cmStylePreset")) {
    $("cmStylePreset").addEventListener("change", () => {
      const val = $("cmStylePreset").value;
      if (STYLE_PRESETS[val] && $("cmVisualStyle")) {
        $("cmVisualStyle").value = STYLE_PRESETS[val];
      }
    });
  }

  if ($("btnCmToVault")) {
    $("btnCmToVault").addEventListener("click", () => {
      const nav = document.querySelector('.nav-item[data-tab="characters"]');
      if (nav) nav.click();
    });
  }

  // --- Selectors: Accounts, Proxies, Vault Characters ---
  async function loadAccountAndProxySelectors() {
    try {
      const [accData, prxData] = await Promise.all([
        apiJson("/api/admin/accounts").catch(() => ({ accounts: [] })),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] }))
      ]);
      const accSel = $("cmAccountSelect");
      if (accSel) {
        const prev = accSel.value;
        const accs = (accData.accounts || []).filter((a) => a.enabled);
        accSel.innerHTML = `<option value="">Tự động (tất cả TK rảnh chạy song song)</option>` +
          accs.map((a) => `<option value="${escHtml(a.id)}">${escHtml(a.label || a.id)} (${escHtml(a.status || "unknown")})</option>`).join("");
        if ([...accSel.options].some((o) => o.value === prev)) accSel.value = prev;
      }
      const prxSel = $("cmProxySelect");
      if (prxSel) {
        const prev = prxSel.value;
        const list = (prxData.proxies || []).slice().sort((a, b) => (a.latency_ms || 99999) - (b.latency_ms || 99999));
        prxSel.innerHTML = `<option value="">Tự động (rảnh + nhanh nhất)</option>` +
          list.map((p) => {
            const st = p.status === "alive" ? `✓ ${p.latency_ms || 0}ms` : (p.status || "chưa ktra");
            return `<option value="${escHtml(p.id)}">${escHtml(p.proxy_masked || p.id)} (${st})</option>`;
          }).join("");
        if ([...prxSel.options].some((o) => o.value === prev)) prxSel.value = prev;
      }
    } catch {
      // ignore
    }
  }

  async function loadVaultPicker() {
    const box = $("cmVaultPicker");
    if (!box) return;
    try {
      const data = await apiJson("/api/characters");
      const chars = data.characters || [];
      if (!chars.length) {
        box.innerHTML = `<span class="muted" style="font-size:12px;">Kho Nhân Vật đang trống — AI sẽ tự tạo mới hoặc bấm "+ Mở Kho NV".</span>`;
        return;
      }
      box.innerHTML = chars.map((c) => {
        const tag = c.tag || "";
        const active = selectedVaultTags.has(tag) ? "active" : "";
        return `<button type="button" class="tag-chip ${active}" onclick="window.__cmToggleVaultTag('${escHtml(tag)}')">${escHtml(c.name || tag)} <span>${escHtml(tag)}</span></button>`;
      }).join("");
    } catch {
      box.innerHTML = `<span class="muted" style="font-size:12px;">Chưa tải được Kho Nhân Vật.</span>`;
    }
  }

  window.__cmToggleVaultTag = (tag) => {
    if (selectedVaultTags.has(tag)) selectedVaultTags.delete(tag);
    else selectedVaultTags.add(tag);
    loadVaultPicker();
  };

  // --- Project List & Active Project Sync ---
  async function loadComicProjects(preferProjectId = "") {
    try {
      const data = await apiJson("/api/comic/projects");
      projectsList = data.projects || [];
      const sel = $("cmProjectSelect");
      if (sel) {
        if (!projectsList.length) {
          sel.innerHTML = `<option value="">-- Chưa có dự án truyện nào --</option>`;
        } else {
          sel.innerHTML = projectsList.map((p) => {
            const est = p.estimate || {};
            return `<option value="${escHtml(p.id)}">${escHtml(p.title || p.id)} (${est.pagesDone || 0}/${est.pagesTotal || 0} trang)</option>`;
          }).join("");
        }
      }
      const targetId = preferProjectId || (currentProjectId && projectsList.some((p) => p.id === currentProjectId) ? currentProjectId : (projectsList[0]?.id || ""));
      if (targetId && sel) {
        sel.value = targetId;
        await openComicProject(targetId);
      } else {
        resetNewProjectView();
      }
    } catch {
      // ignore initial error
    }
  }

  async function openComicProject(projectId) {
    if (!projectId) {
      resetNewProjectView();
      return;
    }
    try {
      const data = await apiJson(`/api/comic/projects/${encodeURIComponent(projectId)}`);
      currentProjectId = data.projectId || projectId;
      currentComic = data.comic || null;
      currentAssets = data.assets || {};
      currentEstimate = data.estimate || null;
      currentProof = data.proof || null;
      activeJob = data.activeJob || null;

      if ($("cmProjectSelect")) $("cmProjectSelect").value = currentProjectId;
      if ($("btnCmDeleteProject")) $("btnCmDeleteProject").classList.remove("hidden");
      if ($("btnCmContinuePart")) $("btnCmContinuePart").classList.remove("hidden");
      if ($("btnCmGoStep2")) $("btnCmGoStep2").classList.remove("hidden");

      populateFormFromComic();
      renderEstimateBadge();
      renderPagesEditor();
      if (currentStep === 2) renderSheetsGrid();
      if (currentStep === 3) renderPagesGallery();
      if (currentStep === 4) { renderProofList(); renderWebtoonReader(); }
      renderJobStatus();
    } catch (err) {
      toast("Không mở được dự án: " + err.message, "err");
    }
  }

  function resetNewProjectView() {
    currentProjectId = "";
    currentComic = null;
    currentAssets = {};
    currentEstimate = null;
    currentProof = null;
    activeJob = null;
    if ($("btnCmDeleteProject")) $("btnCmDeleteProject").classList.add("hidden");
    if ($("btnCmContinuePart")) $("btnCmContinuePart").classList.add("hidden");
    if ($("btnCmGoStep2")) $("btnCmGoStep2").classList.add("hidden");
    if ($("cmTitle")) $("cmTitle").value = "";
    if ($("cmStoryInput")) $("cmStoryInput").value = "";
    if ($("cmBeatsBox")) { $("cmBeatsBox").innerHTML = ""; $("cmBeatsBox").classList.add("hidden"); }
    if ($("cmScriptSummary")) $("cmScriptSummary").textContent = "Chưa có kịch bản — nhập ý tưởng bên trái để AI chia trang & bóng thoại";
    if ($("cmPagesEditor")) {
      $("cmPagesEditor").innerHTML = `<div class="empty-state">Kịch bản chia theo chuẩn <code>comic-skill</code>: mỗi khung thoại ≤ 12 chữ đọc rõ trên điện thoại, tự chọn layout (<code>1-2</code>, <code>2x2</code>, <code>1-2-big</code>, <code>splash</code>...) sẽ hiện ở đây để bạn duyệt và sửa trực tiếp.</div>`;
    }
    renderEstimateBadge();
    renderSheetsGrid();
    renderPagesGallery();
    renderProofList();
    renderJobStatus();
  }

  function populateFormFromComic() {
    if (!currentComic) return;
    if ($("cmTitle")) $("cmTitle").value = currentComic.title || "";
    if ($("cmVisualStyle") && currentComic.visualStyle) $("cmVisualStyle").value = currentComic.visualStyle;
    if ($("cmAspectRatio") && currentComic.aspectRatio) $("cmAspectRatio").value = currentComic.aspectRatio;
    if ($("cmLanguage") && currentComic.language) $("cmLanguage").value = currentComic.language;
    if ($("cmStoryInput") && currentComic.storyInput) $("cmStoryInput").value = currentComic.storyInput;
  }

  function renderEstimateBadge() {
    const b = $("cmEstimateBadge");
    if (!b) return;
    if (!currentEstimate) {
      b.textContent = "Chưa có kịch bản";
      return;
    }
    const e = currentEstimate;
    b.textContent = `Sheet: ${e.sheetsDone}/${e.sheetsTotal} · Trang: ${e.pagesDone}/${e.pagesTotal} · Dự toán: ~${e.budgetEstimate} ảnh`;
  }

  if ($("cmProjectSelect")) {
    $("cmProjectSelect").addEventListener("change", () => openComicProject($("cmProjectSelect").value));
  }
  if ($("btnCmNewProject")) {
    $("btnCmNewProject").addEventListener("click", () => {
      if ($("cmProjectSelect")) $("cmProjectSelect").value = "";
      resetNewProjectView();
      setStep(1);
    });
  }
  if ($("btnCmDeleteProject")) {
    $("btnCmDeleteProject").addEventListener("click", async () => {
      if (!currentProjectId) return;
      try {
        await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}`, { method: "DELETE" });
        toast("Đã xóa dự án truyện tranh.", "info");
        await loadComicProjects();
      } catch (err) {
        toast("Lỗi xóa dự án: " + err.message, "err");
      }
    });
  }

  // --- Step 1 Actions: Generate Script & Inline Edit ---
  async function triggerGenerateScript(mode, overrideStoryInput = "") {
    const title = $("cmTitle")?.value.trim() || "Truyện tranh mới";
    let storyInput = overrideStoryInput || $("cmStoryInput")?.value.trim() || "";
    if (mode === "continue_part" && currentComic && storyInput === (currentComic.storyInput || "").trim()) {
      const nextHint = prompt("Nhập diễn biến tiếp theo cho Phần mới (bỏ trống để hủy):");
      if (!nextHint || !nextHint.trim()) return false;
      storyInput = nextHint.trim();
    }
    if (!storyInput) {
      toast("Vui lòng nhập ý tưởng hoặc nội dung truyện trước.", "err");
      return false;
    }
    const btn = mode === "continue_part" ? $("btnCmContinuePart") : $("btnCmGenerateScript");
    const prevTxt = btn ? btn.textContent : "";
    if (btn) { btn.disabled = true; btn.textContent = "⏳ Muse AI đang viết kịch bản..."; }
    try {
      const payload = {
        mode,
        projectId: mode === "continue_part" ? currentProjectId : "",
        title,
        storyInput,
        visualStyle: $("cmVisualStyle")?.value.trim() || "",
        language: $("cmLanguage")?.value || "Vietnamese",
        aspectRatio: $("cmAspectRatio")?.value || "9:16",
        partCount: Number($("cmPartCount")?.value || 1),
        pagesPerPart: Number($("cmPagesPerPart")?.value || 8),
        selectedVaultTags: [...selectedVaultTags],
        account_id: $("cmAccountSelect")?.value || "",
        proxy_id: $("cmProxySelect")?.value || ""
      };
      const res = await apiJson("/api/comic/script", {
        method: "POST",
        body: JSON.stringify(payload)
      });
      toast(mode === "continue_part" ? "Đã viết tiếp phần mới thành công!" : "Đã lên kịch bản comic.json chuẩn comic-skill!", "ok");
      await loadComicProjects(res.projectId || res.comic?.id || "");
      return true;
    } catch (err) {
      toast("Lỗi lên kịch bản: " + err.message, "err");
      return false;
    } finally {
      if (btn) { btn.disabled = false; btn.textContent = prevTxt; }
    }
  }

  if ($("btnCmGenerateScript")) $("btnCmGenerateScript").addEventListener("click", () => triggerGenerateScript("idea"));
  if ($("btnCmContinuePart")) $("btnCmContinuePart").addEventListener("click", () => triggerGenerateScript("continue_part"));
  if ($("btnCmGoStep2")) $("btnCmGoStep2").addEventListener("click", () => setStep(2));

  function syncFormIntoCurrentComic() {
    if (!currentComic) return;
    if ($("cmTitle")) currentComic.title = $("cmTitle").value.trim() || currentComic.title;
    if ($("cmVisualStyle")) currentComic.visualStyle = $("cmVisualStyle").value.trim();
    if ($("cmLanguage")) currentComic.language = $("cmLanguage").value;
    if ($("cmAspectRatio")) currentComic.aspectRatio = $("cmAspectRatio").value;
    if ($("cmStoryInput")) currentComic.storyInput = $("cmStoryInput").value;
  }

  async function saveCurrentComic(silent = false) {
    if (!currentProjectId || !currentComic) {
      toast("Hãy tạo kịch bản trước khi lưu.", "err");
      return;
    }
    syncFormIntoCurrentComic();
    const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}`, {
      method: "POST",
      body: JSON.stringify(currentComic)
    });
    currentComic = res.comic || currentComic;
    currentAssets = res.assets || currentAssets;
    currentEstimate = res.estimate || currentEstimate;
    renderEstimateBadge();
    if (!silent) toast("Đã lưu kịch bản truyện tranh!", "ok");
  }

  if ($("btnCmSaveProject")) {
    $("btnCmSaveProject").addEventListener("click", async () => {
      try { await saveCurrentComic(false); } catch (e) { toast("Lỗi lưu: " + e.message, "err"); }
    });
  }

  function renderPagesEditor() {
    const beatsBox = $("cmBeatsBox");
    const box = $("cmPagesEditor");
    const summaryEl = $("cmScriptSummary");
    if (!box) return;
    if (!currentComic || !Array.isArray(currentComic.pages) || !currentComic.pages.length) {
      if (beatsBox) { beatsBox.innerHTML = ""; beatsBox.classList.add("hidden"); }
      return;
    }

    const beats = Array.isArray(currentComic.beats) ? currentComic.beats : [];
    if (beatsBox) {
      if (beats.length) {
        beatsBox.classList.remove("hidden");
        beatsBox.innerHTML = beats.map((b, i) =>
          `<span class="comic-beat-chip"><b>#${i + 1}</b> ${escHtml(b.beat || b)}</span>`
        ).join("");
      } else {
        beatsBox.innerHTML = "";
        beatsBox.classList.add("hidden");
      }
    }

    const parts = currentComic.parts || {};
    const est = currentEstimate || {};
    if (summaryEl) {
      summaryEl.textContent = `${Object.keys(parts).length || 1} phần · ${currentComic.pages.length} trang · ${est.sheetsTotal || 0} sheet · Dự toán ~${est.budgetEstimate || 0} ảnh`;
    }

    box.innerHTML = currentComic.pages.map((pg, idx) => {
      const pid = pg.id || `p-${idx}`;
      const isCover = pid === "cover";
      const isAnchor = pid === (currentComic.anchor || "1-01");
      const refsStr = Array.isArray(pg.refs) ? pg.refs.join(", ") : "";
      if (isCover) {
        return `
          <div class="comic-page-row">
            <div class="comic-page-row-head">
              <strong>📘 Trang Bìa (cover)</strong>
              <span class="badge badge-java">Cover 9:16</span>
            </div>
            <div class="form-group" style="margin-bottom:6px;">
              <label style="font-size:12px;">Nhân vật / Bối cảnh tham chiếu (refs)</label>
              <input type="text" value="${escHtml(refsStr)}" oninput="window.__cmUpdatePageRefs(${idx}, this.value)" />
            </div>
            <div class="form-group" style="margin-bottom:0;">
              <label style="font-size:12px;">Mô tả trang bìa</label>
              <textarea rows="2" oninput="window.__cmUpdateCoverPrompt(${idx}, this.value)">${escHtml(pg.p || "")}</textarea>
            </div>
          </div>`;
      }

      const layout = pg.layout || "1-2";
      const panels = Array.isArray(pg.panels) ? pg.panels : [];
      const layoutOpts = LAYOUT_OPTIONS.map(([k, lbl]) =>
        `<option value="${k}" ${layout === k ? "selected" : ""}>${escHtml(lbl)}</option>`
      ).join("");

      return `
        <div class="comic-page-row">
          <div class="comic-page-row-head">
            <div style="display:flex;align-items:center;gap:6px;">
              <strong>📄 Trang ${escHtml(pid)}</strong>
              <span class="muted" style="font-size:12px;">Phần ${pg.part || 1}</span>
              ${isAnchor ? `<span class="badge badge-ok">⭐ Trang Neo</span>` : ""}
            </div>
            <select style="width:auto;padding:4px 8px;font-size:12px;" onchange="window.__cmUpdatePageLayout(${idx}, this.value)">
              ${layoutOpts}
            </select>
          </div>
          <div class="form-group" style="margin-bottom:8px;">
            <label style="font-size:12px;">Refs trang này (cách nhau dấu phẩy)</label>
            <input type="text" value="${escHtml(refsStr)}" oninput="window.__cmUpdatePageRefs(${idx}, this.value)" />
          </div>
          <div style="display:flex;flex-direction:column;gap:6px;">
            ${panels.map((txt, pIdx) => `
              <div>
                <label style="font-size:11px;" class="muted">Khung ${pIdx + 1} (chữ thoại tiếng Việt giữ trong ngoặc kép "...")</label>
                <textarea rows="2" style="font-size:12px;" oninput="window.__cmUpdatePanelText(${idx}, ${pIdx}, this.value)">${escHtml(txt)}</textarea>
              </div>`).join("")}
          </div>
        </div>`;
    }).join("");
  }

  window.__cmUpdatePageRefs = (idx, val) => {
    if (!currentComic?.pages?.[idx]) return;
    currentComic.pages[idx].refs = val.split(",").map((s) => s.trim()).filter(Boolean);
  };
  window.__cmUpdateCoverPrompt = (idx, val) => {
    if (!currentComic?.pages?.[idx]) return;
    currentComic.pages[idx].p = val;
  };
  window.__cmUpdatePageLayout = (idx, newLayout) => {
    const pg = currentComic?.pages?.[idx];
    if (!pg) return;
    pg.layout = newLayout;
    const needed = LAYOUT_PANEL_COUNT[newLayout] || 3;
    pg.panels = Array.isArray(pg.panels) ? pg.panels : [];
    while (pg.panels.length < needed) pg.panels.push("Close-up reaction shot.");
    if (pg.panels.length > needed) pg.panels = pg.panels.slice(0, needed);
    renderPagesEditor();
  };
  window.__cmUpdatePanelText = (idx, pIdx, val) => {
    if (!currentComic?.pages?.[idx]?.panels) return;
    currentComic.pages[idx].panels[pIdx] = val;
  };

  // --- Step 2: Sheets (Characters + Looks, Locations, Props) ---
  function extractSheetExplicitParts(itemObj, assetObj) {
    const out = new Set();
    const p = Number(itemObj?.part ?? assetObj?.part ?? 0);
    if (p > 0) out.add(p);
    if (Array.isArray(itemObj?.parts)) {
      itemObj.parts.forEach((n) => {
        const num = Number(n);
        if (num > 0) out.add(num);
      });
    }
    return out;
  }

  function collectRefPartsMap(comic) {
    const map = new Map();
    const addRefPart = (key, partNum) => {
      if (!key || !(partNum > 0)) return;
      if (!map.has(key)) map.set(key, new Set());
      map.get(key).add(partNum);
    };
    for (const pg of comic?.pages || []) {
      const partNum = pg.id === "cover" ? 1 : Math.max(1, Number(pg.part || 1));
      for (const r of pg.refs || []) {
        addRefPart(String(r), partNum);
      }
    }
    return map;
  }

  function collectAllComicParts(comic) {
    const set = new Set();
    Object.keys(comic?.parts || {}).forEach((k) => {
      const n = Number(k);
      if (n > 0) set.add(n);
    });
    (comic?.pages || []).forEach((pg) => {
      if (pg.id !== "cover" && Number(pg.part) > 0) set.add(Number(pg.part));
    });
    const scanMeta = (obj) => {
      Object.values(obj || {}).forEach((it) => {
        extractSheetExplicitParts(it, null).forEach((n) => set.add(n));
      });
    };
    scanMeta(comic?.characters);
    scanMeta(comic?.locations);
    scanMeta(comic?.props);
    return [...set].sort((a, b) => a - b);
  }

  function formatPartLabel(partSet) {
    const arr = [...partSet].sort((a, b) => a - b);
    if (!arr.length) return "🌐 Mọi chương";
    return arr.length === 1 ? `📖 Phần ${arr[0]}` : `📖 Phần ${arr.join(", ")}`;
  }

  function renderSheetsGrid() {
    const box = $("cmSheetsContainer");
    if (!box) return;
    if (!currentComic) {
      box.innerHTML = `<div class="empty-state">Chưa mở dự án truyện nào. Hãy tạo kịch bản ở Bước 1 trước.</div>`;
      return;
    }

    const allParts = collectAllComicParts(currentComic);
    const refPartsMap = collectRefPartsMap(currentComic);

    // Dong bo dropdown loc Chuong/Phan
    const partSel = $("cmSheetFilterPart");
    if (partSel) {
      const opts = [
        `<option value="all">Tất cả chương</option>`,
        `<option value="0">Dùng chung (Mọi chương)</option>`,
        ...allParts.map((p) => {
          const pTitle = currentComic?.parts?.[String(p)]?.title;
          return `<option value="${p}">Phần ${p}${pTitle ? ` · ${escHtml(pTitle)}` : ""}</option>`;
        })
      ];
      partSel.innerHTML = opts.join("");
      if ([...partSel.options].some((o) => o.value === sheetFilterPart)) partSel.value = sheetFilterPart;
      else sheetFilterPart = "all";
    }

    const entries = [];
    const chars = currentComic.characters || {};
    for (const [ck, ch] of Object.entries(chars)) {
      const looks = ch.looks || {};
      const lookEntries = Object.entries(looks);
      const baseCat = normSheetCategory(ch.category, "Người");
      for (let i = 0; i < lookEntries.length; i++) {
        const [lk, ldesc] = lookEntries[i];
        const key = `${ck}@${lk}`;
        const asset = currentAssets[key];
        const partsSet = new Set([
          ...extractSheetExplicitParts(ch, asset),
          ...(refPartsMap.get(key) || [])
        ]);
        entries.push({
          key,
          ck,
          kind: "char",
          isFirstLook: i === 0,
          name: ch.name || ck,
          category: baseCat,
          partsSet,
          explicitZero: Number(ch.part ?? asset?.part ?? -1) === 0,
          desc: ldesc,
          vaultTag: ch.vaultTag || "",
          asset,
          placeholder: i === 0 ? "Sheet 4 góc gốc (chưa vẽ)" : "Look tham chiếu từ Look #1 (chưa vẽ)"
        });
      }
    }

    for (const [lk, loc] of Object.entries(currentComic.locations || {})) {
      const asset = currentAssets[lk];
      const partsSet = new Set([
        ...extractSheetExplicitParts(loc, asset),
        ...(refPartsMap.get(lk) || [])
      ]);
      entries.push({
        key: lk,
        kind: "loc",
        name: loc.name || lk,
        category: normSheetCategory(loc.category, "Cảnh"),
        partsSet,
        explicitZero: Number(loc.part ?? asset?.part ?? -1) === 0,
        desc: loc.description || "",
        vaultTag: loc.vaultTag || "",
        asset,
        placeholder: "Bối cảnh 4 góc (chưa vẽ)"
      });
    }

    for (const [pk, prop] of Object.entries(currentComic.props || {})) {
      const asset = currentAssets[pk];
      const partsSet = new Set([
        ...extractSheetExplicitParts(prop, asset),
        ...(refPartsMap.get(pk) || [])
      ]);
      entries.push({
        key: pk,
        kind: "prop",
        name: prop.name || pk,
        category: normSheetCategory(prop.category, "Vật"),
        partsSet,
        explicitZero: Number(prop.part ?? asset?.part ?? -1) === 0,
        desc: prop.description || "",
        vaultTag: prop.vaultTag || "",
        asset,
        placeholder: "Đạo cụ 4:3 (chưa vẽ)"
      });
    }

    const q = sheetSearchQuery.trim().toLowerCase();
    const matchPartAndSearch = (e) => {
      if (q) {
        const hay = `${e.name} ${e.key} ${e.desc} ${e.category} ${e.vaultTag}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      if (sheetFilterPart === "all") return true;
      if (sheetFilterPart === "0") return e.explicitZero || e.partsSet.size === 0;
      const pNum = Number(sheetFilterPart);
      return e.partsSet.has(pNum) || e.explicitZero;
    };

    const counts = { all: 0, "Người": 0, "Vật": 0, "Cảnh": 0, "Con vật": 0, "Khác": 0 };
    const partMatched = entries.filter(matchPartAndSearch);
    partMatched.forEach((e) => {
      counts.all++;
      counts[e.category] = (counts[e.category] || 0) + 1;
    });

    const catMap = {
      all: "cmCatCount_all",
      "Người": "cmCatCount_nguoi",
      "Vật": "cmCatCount_vat",
      "Cảnh": "cmCatCount_canh",
      "Con vật": "cmCatCount_convat",
      "Khác": "cmCatCount_khac"
    };
    Object.entries(catMap).forEach(([cat, domId]) => {
      if ($(domId)) $(domId).textContent = counts[cat] ?? 0;
    });
    if ($("cmSheetCatTabs")) {
      $("cmSheetCatTabs").querySelectorAll("[data-cat]").forEach((btn) => {
        btn.classList.toggle("active", btn.dataset.cat === sheetFilterCat);
      });
    }

    const visible = partMatched.filter((e) => sheetFilterCat === "all" || e.category === sheetFilterCat);
    if (!visible.length) {
      box.innerHTML = `<div class="empty-state">${entries.length ? "Không có sheet nào khớp bộ lọc Chương / Category hiện tại." : "Kịch bản chưa có nhân vật hay bối cảnh nào. Hãy bấm <b>📁+ Thêm ảnh theo chương</b>."}</div>`;
      return;
    }

    box.innerHTML = visible.map((e) => {
      const catMeta = SHEET_CAT_META[e.category] || SHEET_CAT_META["Người"];
      const thumb = e.asset?.url
        ? `<img class="comic-sheet-thumb" src="${escHtml(e.asset.url)}" alt="${escHtml(e.key)}" onclick="window.open('${escHtml(e.asset.url)}', '_blank')" />`
        : `<div class="comic-sheet-thumb" style="display:flex;align-items:center;justify-content:center;color:var(--text-secondary);font-size:12px;">${escHtml(e.placeholder)}</div>`;
      return `
        <div class="comic-sheet-card">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;flex-wrap:wrap;">
            <strong>${catMeta.icon} ${escHtml(e.name)} · <code>${escHtml(e.key)}</code></strong>
            <span class="badge ${e.asset?.url ? "badge-ok" : "badge-warn"}">${e.asset?.url ? "Đã có" : "Chờ vẽ"}</span>
          </div>
          <div style="display:flex;gap:6px;flex-wrap:wrap;align-items:center;">
            <span class="badge badge-ghost" style="font-size:11px;">${catMeta.icon} ${escHtml(catMeta.label)}</span>
            <span class="badge badge-java" style="font-size:11px;">${escHtml(formatPartLabel(e.partsSet))}</span>
            ${e.vaultTag ? `<span class="muted" style="font-size:11px;">🔗 ${escHtml(e.vaultTag)}</span>` : ""}
          </div>
          ${thumb}
          <div class="muted" style="font-size:12px;max-height:48px;overflow:hidden;">${escHtml(e.desc)}</div>
          <div class="btn-group" style="flex-wrap:wrap;">
            <button class="btn btn-secondary btn-sm" type="button" onclick="window.__cmRunJob('${e.asset?.url ? "redo" : "sheets"}', ['${escHtml(e.key)}'])">${e.asset?.url ? "↻ Vẽ lại" : "🎨 Vẽ Sheet"}</button>
            <label class="btn btn-ghost btn-sm" style="cursor:pointer;margin:0;">
              📤 Upload
              <input type="file" accept="image/*" style="display:none;" onchange="window.__cmUploadAsset('${escHtml(e.key)}', this)" />
            </label>
            ${e.kind === "char" && e.isFirstLook ? `<button class="btn btn-ghost btn-sm" type="button" onclick="window.__cmAddLook('${escHtml(e.ck)}')">+ Look mới</button>` : ""}
          </div>
        </div>`;
    }).join("");
  }

  window.__cmAddLook = async (ck) => {
    const lookKey = prompt(`Nhập mã trang phục mới cho "${ck}" (vd: night, casual, combat):`);
    if (!lookKey || !lookKey.trim()) return;
    const clean = lookKey.trim().toLowerCase().replace(/[^a-z0-9_]/g, "");
    if (!clean) return;
    const lookDesc = prompt(`Mô tả trang phục "${clean}" bằng tiếng Anh (hoặc Việt):`, "OUTFIT: ");
    if (!lookDesc) return;
    currentComic.characters[ck].looks = currentComic.characters[ck].looks || {};
    currentComic.characters[ck].looks[clean] = lookDesc;
    await saveCurrentComic(true);
    renderSheetsGrid();
    toast(`Đã thêm look ${ck}@${clean}!`, "ok");
  };

  // --- Step 3: Pages Gallery ---
  function renderPagesGallery() {
    const box = $("cmPagesGallery");
    if (!box) return;
    if (!currentComic || !Array.isArray(currentComic.pages) || !currentComic.pages.length) {
      box.innerHTML = `<div class="empty-state">Chưa có trang truyện nào. Hãy hoàn thành Bước 1 trước.</div>`;
      return;
    }
    const anchorId = currentComic.anchor || "1-01";
    box.innerHTML = currentComic.pages.map((pg) => {
      const pid = pg.id || "";
      const asset = currentAssets[pid];
      const isAnchor = pid === anchorId;
      const isCover = pid === "cover";
      const thumb = asset?.url
        ? `<img class="comic-page-thumb" src="${escHtml(asset.url)}" alt="${escHtml(pid)}" onclick="window.open('${escHtml(asset.url)}', '_blank')" />`
        : `<div class="comic-page-placeholder">${isCover ? "Bìa truyện 9:16" : `Trang ${escHtml(pid)} (${escHtml(pg.layout || "1-2")})<br>Chưa vẽ`}</div>`;
      return `
        <div class="comic-page-card ${isAnchor ? "is-anchor" : ""}">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:4px;">
            <strong>${isCover ? "📘 Bìa (cover)" : `📄 ${escHtml(pid)}`}</strong>
            ${isAnchor ? `<span class="badge badge-ok">⭐ Neo</span>` : `<span class="muted" style="font-size:11px;">${escHtml(pg.layout || "cover")}</span>`}
          </div>
          ${thumb}
          <div class="btn-group" style="flex-wrap:wrap;">
            <button class="btn ${asset?.url ? "btn-ghost" : "btn-secondary"} btn-sm" type="button" onclick="window.__cmRunJob('${asset?.url ? "redo" : "pages"}', ['${escHtml(pid)}'])">${asset?.url ? `↻ Vẽ lại${asset.redoCount ? ` (${asset.redoCount})` : ""}` : "🎨 Vẽ trang"}</button>
            <label class="btn btn-ghost btn-sm" style="cursor:pointer;margin:0;">📤<input type="file" accept="image/*" style="display:none;" onchange="window.__cmUploadAsset('${escHtml(pid)}', this)" /></label>
          </div>
        </div>`;
    }).join("");
  }

  // --- Step 4: Proofread + Webtoon Reader + Export ---
  function renderProofList() {
    const box = $("cmProofContainer");
    if (!box) return;
    if (!currentComic) {
      box.innerHTML = `<div class="empty-state">Chưa có dữ liệu dự án.</div>`;
      return;
    }
    const pagesProof = currentProof?.pages || {};
    const keys = Object.keys(pagesProof);
    if (!keys.length) {
      box.innerHTML = `<div class="empty-state">Bấm <b>🔍 Dò &amp; Cắt khung soát chữ (Proof)</b> để AI tự động tách từng ô khung và đối chiếu chính tả tiếng Việt trước khi xuất bản.</div>`;
      return;
    }
    box.innerHTML = (currentComic.pages || [])
      .filter((pg) => pagesProof[pg.id])
      .map((pg, idx) => {
        const pid = pg.id;
        const pp = pagesProof[pid];
        const origIdx = currentComic.pages.findIndex((p) => p.id === pid);
        const crops = pp.panels || [];
        return `
          <div class="comic-proof-page">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;">
              <strong>🔍 Trang ${escHtml(pid)} · Layout <code>${escHtml(pp.layout || pg.layout || "")}</code> (${crops.length} khung)</strong>
              <button class="btn btn-secondary btn-sm" type="button" onclick="window.__cmSaveAndRedoPage('${escHtml(pid)}')">💾 Lưu thoại vừa sửa &amp; ↻ Vẽ lại trang ${escHtml(pid)}</button>
            </div>
            <div class="comic-proof-panels">
              ${crops.map((c, ci) => {
                const expected = (c.expectedTexts || []).length ? c.expectedTexts : [];
                const panelText = origIdx >= 0 && Array.isArray(currentComic.pages[origIdx].panels) ? (currentComic.pages[origIdx].panels[ci] || "") : (pg.p || "");
                return `
                  <div class="comic-proof-crop-card">
                    <div style="font-size:12px;font-weight:600;">Khung #${c.index}</div>
                    <img src="${escHtml(c.cropUrl)}" alt="${escHtml(pid)} p${c.index}" />
                    <div style="font-size:11px;" class="muted">Chữ thoại chuẩn cần khớp:</div>
                    <div style="font-size:12px;font-weight:600;color:var(--accent);">${expected.length ? expected.map((t) => `"${escHtml(t)}"`).join(" · ") : "(Không có bóng chữ)"}</div>
                    ${Array.isArray(pg.panels) ? `<textarea rows="2" style="font-size:12px;" oninput="window.__cmUpdatePanelText(${origIdx}, ${ci}, this.value)">${escHtml(panelText)}</textarea>` : ""}
                  </div>`;
              }).join("")}
            </div>
          </div>`;
      }).join("");
  }

  function renderWebtoonReader() {
    const strip = $("cmWebtoonStrip");
    if (!strip || !currentComic) return;
    const urls = [];
    const pages = currentComic.pages || [];
    const parts = currentComic.parts || {};
    const partNums = Object.keys(parts).map(Number).filter((n) => !Number.isNaN(n)).sort((a, b) => a - b);

    if (partNums.length) {
      for (const pn of partNums) {
        if (currentAssets[`card_cover_${pn}`]?.url) urls.push(currentAssets[`card_cover_${pn}`].url);
        else if (pn === 1 && currentAssets.cover?.url) urls.push(currentAssets.cover.url);
        if (pn > 1 && currentAssets[`card_recap_${pn}`]?.url) urls.push(currentAssets[`card_recap_${pn}`].url);
        for (const pg of pages) {
          if (pg.id !== "cover" && Number(pg.part || 1) === pn && currentAssets[pg.id]?.url) {
            urls.push(currentAssets[pg.id].url);
          }
        }
        if (currentAssets[`card_end_${pn}`]?.url) urls.push(currentAssets[`card_end_${pn}`].url);
      }
    } else {
      for (const pg of pages) {
        if (currentAssets[pg.id]?.url) urls.push(currentAssets[pg.id].url);
      }
    }

    strip.innerHTML = urls.length
      ? urls.map((u, i) => `<img src="${escHtml(u)}" alt="Page ${i + 1}" loading="lazy" />`).join("")
      : `<div class="empty-state">Chưa có ảnh trang nào được vẽ để đọc.</div>`;
  }

  window.__cmSaveAndRedoPage = async (pageId) => {
    try {
      await saveCurrentComic(true);
      await window.__cmRunJob("redo", [pageId]);
    } catch (e) {
      toast("Lỗi vẽ lại: " + e.message, "err");
    }
  };

  // --- Background Job Runners ---
  async function runComicJob(action, keys = []) {
    if (!currentProjectId) {
      toast("Vui lòng tạo hoặc mở 1 dự án truyện trước.", "err");
      return;
    }
    try {
      await saveCurrentComic(true);
      const endpoint = action === "auto_all" ? "auto" : action;
      const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/${endpoint}`, {
        method: "POST",
        body: JSON.stringify({
          keys,
          account_id: $("cmAccountSelect")?.value || "",
          proxy_id: $("cmProxySelect")?.value || ""
        })
      });
      activeJob = res.job || null;
      renderJobStatus();
      startJobWatcher();
      toast(res.alreadyRunning ? "Dự án đang có tác vụ vẽ chạy nền!" : "Đã bắt đầu vẽ bằng Muse AI...", "info");
    } catch (err) {
      toast("Không khởi chạy được tác vụ vẽ: " + err.message, "err");
    }
  }
  window.__cmRunJob = runComicJob;

  window.__cmUploadAsset = async (key, inputEl) => {
    const file = inputEl?.files?.[0];
    if (!file || !currentProjectId) return;
    try {
      const dataUrl = await new Promise((resolve, reject) => {
        const r = new FileReader();
        r.onload = () => resolve(String(r.result || ""));
        r.onerror = () => reject(new Error("Không đọc được file ảnh"));
        r.readAsDataURL(file);
      });
      const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/upload`, {
        method: "POST",
        body: JSON.stringify({ key, dataUrl })
      });
      currentComic = res.comic || currentComic;
      currentAssets = res.assets || currentAssets;
      currentEstimate = res.estimate || currentEstimate;
      renderEstimateBadge();
      if (currentStep === 2) renderSheetsGrid();
      if (currentStep === 3) renderPagesGallery();
      if (currentStep === 4) { renderProofList(); renderWebtoonReader(); }
      toast(`Đã cập nhật ảnh cho ${key}!`, "ok");
    } catch (err) {
      toast("Upload ảnh lỗi: " + err.message, "err");
    } finally {
      inputEl.value = "";
    }
  };

  function renderJobStatus() {
    const box = $("cmJobBox");
    if (!box) return;
    if (!activeJob) {
      box.classList.add("hidden");
      return;
    }
    box.classList.remove("hidden");
    const isRunning = activeJob.status === "queued" || activeJob.status === "running";
    if ($("btnCmCancelJob")) $("btnCmCancelJob").classList.toggle("hidden", !isRunning);
    if ($("cmJobPct")) $("cmJobPct").textContent = `${activeJob.progress || 0}%`;
    if ($("cmJobFill")) $("cmJobFill").style.width = `${activeJob.progress || 0}%`;
    if ($("cmJobText")) {
      $("cmJobText").textContent = isRunning
        ? `Đang vẽ (${activeJob.done || 0}/${activeJob.total || 0}): ${activeJob.currentKey || "..."}`
        : `${activeJob.status === "completed" ? "✅ Hoàn tất" : activeJob.status === "cancelled" ? "⏹ Đã dừng" : "❌ Kết thúc"} (${activeJob.done || 0}/${activeJob.total || 0}${activeJob.failed ? `, lỗi ${activeJob.failed}` : ""})`;
    }
    if ($("cmJobLog")) {
      const logs = Array.isArray(activeJob.logs) ? activeJob.logs.slice(-4) : [];
      $("cmJobLog").textContent = logs.join("\n");
    }
  }

  function startJobWatcher() {
    if (jobWatchTimer) clearInterval(jobWatchTimer);
    jobWatchTimer = setInterval(async () => {
      if (!activeJob?.id || !["queued", "running"].includes(activeJob.status)) {
        clearInterval(jobWatchTimer);
        jobWatchTimer = null;
        return;
      }
      try {
        const res = await apiJson(`/api/comic/jobs/${encodeURIComponent(activeJob.id)}`);
        activeJob = res.job;
        renderJobStatus();
        if (!["queued", "running"].includes(activeJob.status)) {
          clearInterval(jobWatchTimer);
          jobWatchTimer = null;
          if (currentProjectId) await openComicProject(currentProjectId);
        }
      } catch {
        clearInterval(jobWatchTimer);
        jobWatchTimer = null;
      }
    }, 2200);
  }

  if ($("btnCmCancelJob")) {
    $("btnCmCancelJob").addEventListener("click", async () => {
      if (!activeJob?.id) return;
      try {
        const res = await apiJson(`/api/comic/jobs/${encodeURIComponent(activeJob.id)}/cancel`, { method: "POST" });
        activeJob = res.job;
        renderJobStatus();
        toast("Đã yêu cầu dừng tác vụ vẽ.", "info");
      } catch (e) { toast(e.message, "err"); }
    });
  }

  if ($("btnCmRenderAllSheets")) $("btnCmRenderAllSheets").addEventListener("click", () => runComicJob("sheets"));
  if ($("btnCmRenderAnchor")) $("btnCmRenderAnchor").addEventListener("click", () => runComicJob("anchor"));
  if ($("btnCmRenderAllPages")) $("btnCmRenderAllPages").addEventListener("click", () => runComicJob("pages"));
  if ($("btnCmAutoAll")) {
    $("btnCmAutoAll").addEventListener("click", async () => {
      if (!currentProjectId && $("cmStoryInput")?.value.trim()) {
        const ok = await triggerGenerateScript("idea");
        if (!ok) return;
      }
      await runComicJob("auto");
    });
  }

  if ($("btnCmRunProof")) {
    $("btnCmRunProof").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án truyện.", "err");
      const btn = $("btnCmRunProof");
      btn.disabled = true;
      try {
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/proof`, {
          method: "POST",
          body: JSON.stringify({ pageIds: [] })
        });
        currentProof = res.proof || currentProof;
        renderProofList();
        toast("Đã dò & cắt khung từng trang xong!", "ok");
      } catch (e) { toast("Lỗi proof: " + e.message, "err"); }
      finally { btn.disabled = false; }
    });
  }

  if ($("btnCmBuildCards")) {
    $("btnCmBuildCards").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án truyện.", "err");
      const btn = $("btnCmBuildCards");
      btn.disabled = true;
      try {
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/cards`, {
          method: "POST",
          body: JSON.stringify({})
        });
        if (res.project) {
          currentComic = res.project.comic || currentComic;
          currentAssets = res.project.assets || currentAssets;
        }
        renderWebtoonReader();
        $("cmWebtoonReaderCard")?.classList.remove("hidden");
        toast(`Đã tạo ${res.cardsCount || 0} Cards Phần bằng font BeVietnamPro!`, "ok");
      } catch (e) { toast("Lỗi tạo Cards: " + e.message, "err"); }
      finally { btn.disabled = false; }
    });
  }

  if ($("btnCmToggleReader")) {
    $("btnCmToggleReader").addEventListener("click", () => {
      renderWebtoonReader();
      $("cmWebtoonReaderCard")?.classList.toggle("hidden");
    });
  }
  if ($("btnCmCloseReader")) {
    $("btnCmCloseReader").addEventListener("click", () => $("cmWebtoonReaderCard")?.classList.add("hidden"));
  }

  function triggerExport(format) {
    if (!currentProjectId) return toast("Chưa mở dự án truyện.", "err");
    window.open(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/export?format=${encodeURIComponent(format)}`, "_blank");
  }
  if ($("btnCmExportZip")) $("btnCmExportZip").addEventListener("click", () => triggerExport("zip"));
  if ($("btnCmExportPdf")) $("btnCmExportPdf").addEventListener("click", () => triggerExport("pdf"));
  if ($("btnCmExportCbz")) $("btnCmExportCbz").addEventListener("click", () => triggerExport("cbz"));

  // --- Step 2 Filters & Batch Chapter Upload Modal ---
  if ($("cmSheetCatTabs")) {
    $("cmSheetCatTabs").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-cat]");
      if (!btn) return;
      sheetFilterCat = btn.dataset.cat || "all";
      renderSheetsGrid();
    });
  }
  if ($("cmSheetFilterPart")) {
    $("cmSheetFilterPart").addEventListener("change", () => {
      sheetFilterPart = $("cmSheetFilterPart").value || "all";
      renderSheetsGrid();
    });
  }
  if ($("cmSheetSearch")) {
    $("cmSheetSearch").addEventListener("input", () => {
      sheetSearchQuery = $("cmSheetSearch").value || "";
      renderSheetsGrid();
    });
  }

  function getBatchDefaultPart() {
    const sel = $("cmBatchDefaultPart")?.value || "1";
    if (sel === "custom") {
      return Math.max(1, Number($("cmBatchCustomPart")?.value || 2));
    }
    return Math.max(0, Number(sel) || 0);
  }

  function getExistingSheetOptions() {
    const opts = [];
    for (const [ck, ch] of Object.entries(currentComic?.characters || {})) {
      const cat = normSheetCategory(ch.category, "Người");
      for (const lk of Object.keys(ch.looks || {})) {
        const key = `${ck}@${lk}`;
        opts.push({
          key,
          label: `${SHEET_CAT_META[cat]?.icon || "👤"} ${ch.name || ck} (${key})`,
          category: cat,
          nameSlug: foldViSlug(ch.name || ck),
          baseSlug: foldViSlug(ck),
          keySlug: foldViSlug(key)
        });
      }
    }
    for (const [lk, loc] of Object.entries(currentComic?.locations || {})) {
      const cat = normSheetCategory(loc.category, "Cảnh");
      opts.push({
        key: lk,
        label: `${SHEET_CAT_META[cat]?.icon || "🏞️"} ${loc.name || lk} (${lk})`,
        category: cat,
        nameSlug: foldViSlug(loc.name || lk),
        baseSlug: foldViSlug(lk),
        keySlug: foldViSlug(lk)
      });
    }
    for (const [pk, prop] of Object.entries(currentComic?.props || {})) {
      const cat = normSheetCategory(prop.category, "Vật");
      opts.push({
        key: pk,
        label: `${SHEET_CAT_META[cat]?.icon || "🎒"} ${prop.name || pk} (${pk})`,
        category: cat,
        nameSlug: foldViSlug(prop.name || pk),
        baseSlug: foldViSlug(pk),
        keySlug: foldViSlug(pk)
      });
    }
    return opts;
  }

  function matchExistingSheet(name, fileSlug, existingOpts) {
    const slug = foldViSlug(name) || fileSlug;
    if (!slug) return null;
    for (const opt of existingOpts) {
      if (opt.nameSlug === slug || opt.baseSlug === slug || opt.keySlug === slug || opt.baseSlug === fileSlug) {
        return opt;
      }
    }
    if (slug.length >= 4) {
      for (const opt of existingOpts) {
        if ((opt.nameSlug && (slug.includes(opt.nameSlug) || opt.nameSlug.includes(slug)))
            || (opt.baseSlug.length >= 4 && (slug.includes(opt.baseSlug) || opt.baseSlug.includes(slug)))) {
          return opt;
        }
      }
    }
    return null;
  }

  function inferMetaFromRelativePath(file, fallbackCat, fallbackPart) {
    const rel = String(file.webkitRelativePath || file.name || "");
    const norm = foldViSlug(rel).replace(/_/g, " ");
    const dirPath = rel.includes("/") ? rel.substring(0, rel.lastIndexOf("/")) : "";

    let cat = fallbackCat;
    if (/\b(boi canh|boicanh|phong canh|phongcanh|canh|scene|location|background|bg)\b/.test(norm)) {
      cat = "Cảnh";
    } else if (/\b(con vat|convat|dong vat|dongvat|animal|pet|quai thu|quai)\b/.test(norm)) {
      cat = "Con vật";
    } else if (/\b(nhan vat|nhanvat|nguoi|character|person)\b/.test(norm)) {
      cat = "Người";
    } else if (/\b(do vat|dovat|dao cu|daocu|vat|prop|item|object|weapon|kiem|vu khi|vukhi)\b/.test(norm)) {
      cat = "Vật";
    } else if (/\b(khac|other|misc|effect|hieu ung)\b/.test(norm)) {
      cat = "Khác";
    }

    let part = fallbackPart;
    const pm = foldViSlug(dirPath).match(/(?:chuong|phan|part|ch|p)_?(\d+)/);
    if (pm) part = Math.max(1, Number(pm[1]) || fallbackPart);
    return { cat, part };
  }

  function syncBatchPartSelects() {
    const allParts = collectAllComicParts(currentComic);
    if (!allParts.length) allParts.push(1);
    const maxPart = Math.max(...allParts, 1);
    const sel = $("cmBatchDefaultPart");
    if (sel) {
      const prev = sel.value;
      sel.innerHTML = [
        ...allParts.map((p) => {
          const t = currentComic?.parts?.[String(p)]?.title;
          return `<option value="${p}">Phần ${p}${t ? ` · ${escHtml(t)}` : ""}</option>`;
        }),
        `<option value="${maxPart + 1}">Phần ${maxPart + 1} (Chương mới)</option>`,
        `<option value="0">Dùng chung (Mọi chương)</option>`,
        `<option value="custom">+ Nhập số chương...</option>`
      ].join("");
      if ([...sel.options].some((o) => o.value === prev)) sel.value = prev;
      else if (sheetFilterPart !== "all" && [...sel.options].some((o) => o.value === sheetFilterPart)) sel.value = sheetFilterPart;
      else sel.value = String(allParts[0]);
      $("cmBatchCustomPart")?.classList.toggle("hidden", sel.value !== "custom");
    }
  }

  function buildRowPartOptionsHtml(selectedPart) {
    const allParts = collectAllComicParts(currentComic);
    const extra = new Set(allParts);
    if (selectedPart > 0) extra.add(Number(selectedPart));
    if (!extra.size) extra.add(1);
    const sorted = [...extra].sort((a, b) => a - b);
    return [
      `<option value="0" ${Number(selectedPart) === 0 ? "selected" : ""}>Mọi chương</option>`,
      ...sorted.map((p) => `<option value="${p}" ${Number(selectedPart) === p ? "selected" : ""}>Phần ${p}</option>`)
    ].join("");
  }

  function updateBatchSummaryUi() {
    const cnt = batchSheetItems.length;
    if ($("btnCmClearBatchList")) $("btnCmClearBatchList").classList.toggle("hidden", cnt === 0);
    if ($("btnCmBatchSubmit")) {
      $("btnCmBatchSubmit").disabled = cnt === 0;
      $("btnCmBatchSubmit").textContent = `💾 Lưu toàn bộ (${cnt} ảnh)`;
    }
    if ($("cmBatchSummaryText")) {
      if (!cnt) {
        $("cmBatchSummaryText").textContent = "0 ảnh sẵn sàng";
      } else {
        const matched = batchSheetItems.filter((x) => !!x.targetKey).length;
        $("cmBatchSummaryText").textContent = `${cnt} ảnh sẵn sàng (${matched} ghép sheet cũ · ${cnt - matched} tạo mới)`;
      }
    }
  }

  function renderBatchPreviewList() {
    const box = $("cmBatchPreviewList");
    if (!box) return;
    updateBatchSummaryUi();
    if (!batchSheetItems.length) {
      box.innerHTML = `<div class="empty-state" style="padding:24px 12px;">Chưa có ảnh nào trong hàng chờ. Hãy chọn ảnh hoặc kéo-thả vào khung phía trên.</div>`;
      return;
    }

    const existingOpts = getExistingSheetOptions();
    const catOpts = ["Người", "Vật", "Cảnh", "Con vật", "Khác"];

    box.innerHTML = batchSheetItems.map((item, idx) => {
      const catSelect = catOpts.map((c) => {
        const m = SHEET_CAT_META[c];
        return `<option value="${c}" ${item.category === c ? "selected" : ""}>${m.icon} ${m.label}</option>`;
      }).join("");
      const targetSelect = [
        `<option value="">+ Tạo sheet mới (${escHtml(item.key || "auto")})</option>`,
        ...existingOpts.map((opt) =>
          `<option value="${escHtml(opt.key)}" ${item.targetKey === opt.key ? "selected" : ""}>Ghép: ${escHtml(opt.label)}</option>`
        )
      ].join("");

      return `
        <div class="comic-batch-row" data-idx="${idx}">
          <img class="comic-batch-thumb" src="${escHtml(item.dataUrl)}" alt="${escHtml(item.fileName)}" />
          <div class="comic-batch-fields">
            <div>
              <label style="font-size:11px;" class="muted">Tên hiển thị</label>
              <input type="text" value="${escHtml(item.name)}" oninput="window.__cmBatchField(${idx}, 'name', this.value)" style="font-size:12px;padding:5px 8px;" />
            </div>
            <div>
              <label style="font-size:11px;" class="muted">Category</label>
              <select onchange="window.__cmBatchField(${idx}, 'category', this.value)" style="font-size:12px;padding:5px 8px;">${catSelect}</select>
            </div>
            <div>
              <label style="font-size:11px;" class="muted">Chương / Phần</label>
              <select onchange="window.__cmBatchField(${idx}, 'part', Number(this.value))" style="font-size:12px;padding:5px 8px;">${buildRowPartOptionsHtml(item.part)}</select>
            </div>
            <div>
              <label style="font-size:11px;" class="muted">Ghép / Tạo mới</label>
              <select onchange="window.__cmBatchField(${idx}, 'targetKey', this.value)" style="font-size:12px;padding:5px 8px;">${targetSelect}</select>
            </div>
            <div class="is-span2">
              <input type="text" value="${escHtml(item.description)}" placeholder="Mô tả ngoại hình / bối cảnh / vật (tuỳ chọn)..." oninput="window.__cmBatchField(${idx}, 'description', this.value)" style="font-size:12px;padding:5px 8px;" />
            </div>
            <div class="is-span2" style="display:flex;align-items:center;gap:6px;font-size:11px;">
              <span class="muted" style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">File: <code>${escHtml(item.fileName)}</code> · key: <code>${escHtml(item.targetKey || item.key)}</code></span>
            </div>
          </div>
          <button class="btn btn-ghost btn-sm" type="button" title="Xóa ảnh này" onclick="window.__cmBatchRemove(${idx})" style="padding:4px 6px;">✕</button>
        </div>`;
    }).join("");
  }

  window.__cmBatchField = (idx, field, val) => {
    const it = batchSheetItems[idx];
    if (!it) return;
    it[field] = val;
    if (field === "name") {
      it.key = foldViSlug(val) || `sheet_${idx + 1}`;
      return;
    }
    if (field === "description") return;
    if (field === "targetKey" && val) {
      const match = getExistingSheetOptions().find((o) => o.key === val);
      if (match) it.category = match.category;
    }
    renderBatchPreviewList();
  };

  window.__cmBatchRemove = (idx) => {
    batchSheetItems.splice(idx, 1);
    renderBatchPreviewList();
  };

  async function addFilesToBatchQueue(fileList) {
    const files = [...(fileList || [])].filter((f) => {
      if (f.type && f.type.startsWith("image/")) return true;
      return /\.(png|jpe?g|webp|gif|bmp)$/i.test(f.name || "");
    });
    if (!files.length) {
      toast("Không tìm thấy file ảnh hợp lệ.", "err");
      return;
    }
    const defaultCat = $("cmBatchDefaultCat")?.value || "Người";
    const defaultPart = getBatchDefaultPart();
    const existingOpts = getExistingSheetOptions();

    const loaded = await Promise.all(files.map((file) => new Promise((resolve) => {
      const reader = new FileReader();
      reader.onload = () => {
        const displayName = humanizeFileName(file.name);
        const fileSlug = foldViSlug(displayName) || `sheet_${batchSeq}`;
        const inferred = inferMetaFromRelativePath(file, defaultCat, defaultPart);
        const matched = matchExistingSheet(displayName, fileSlug, existingOpts);
        resolve({
          id: batchSeq++,
          fileName: file.webkitRelativePath || file.name,
          name: displayName,
          key: fileSlug,
          category: matched ? matched.category : inferred.cat,
          part: inferred.part,
          targetKey: matched ? matched.key : "",
          description: "",
          dataUrl: String(reader.result || "")
        });
      };
      reader.onerror = () => resolve(null);
      reader.readAsDataURL(file);
    })));

    batchSheetItems.push(...loaded.filter(Boolean));
    renderBatchPreviewList();
    toast(`Đã nạp ${loaded.filter(Boolean).length} ảnh vào hàng chờ.`, "info");
  }

  function openBatchSheetsModal() {
    if (!currentProjectId || !currentComic) {
      toast("Vui lòng tạo hoặc mở 1 dự án truyện trước.", "err");
      return;
    }
    if (batchProjectId !== currentProjectId) {
      batchSheetItems = [];
      batchProjectId = currentProjectId;
    }
    syncBatchPartSelects();
    renderBatchPreviewList();
    $("cmBatchSheetsModal")?.classList.remove("hidden");
  }

  function closeBatchSheetsModal() {
    $("cmBatchSheetsModal")?.classList.add("hidden");
  }

  if ($("btnCmOpenBatchSheets")) $("btnCmOpenBatchSheets").addEventListener("click", openBatchSheetsModal);
  if ($("closeCmBatchModal")) $("closeCmBatchModal").addEventListener("click", closeBatchSheetsModal);
  if ($("cancelCmBatchModal")) $("cancelCmBatchModal").addEventListener("click", closeBatchSheetsModal);
  if ($("cmBatchSheetsModal")) {
    $("cmBatchSheetsModal").addEventListener("click", (e) => {
      if (e.target === $("cmBatchSheetsModal")) closeBatchSheetsModal();
    });
  }

  if ($("cmBatchDefaultPart")) {
    $("cmBatchDefaultPart").addEventListener("change", () => {
      $("cmBatchCustomPart")?.classList.toggle("hidden", $("cmBatchDefaultPart").value !== "custom");
    });
  }
  if ($("btnCmBatchApplyDefaults")) {
    $("btnCmBatchApplyDefaults").addEventListener("click", () => {
      if (!batchSheetItems.length) return toast("Chưa có ảnh nào trong hàng chờ.", "err");
      const p = getBatchDefaultPart();
      const c = $("cmBatchDefaultCat")?.value || "Người";
      batchSheetItems.forEach((it) => {
        it.part = p;
        it.category = c;
      });
      renderBatchPreviewList();
      toast(`Đã áp Chương ${p === 0 ? "Mọi chương" : p} · ${c} cho ${batchSheetItems.length} ảnh!`, "ok");
    });
  }
  if ($("btnCmPickBatchFiles")) $("btnCmPickBatchFiles").addEventListener("click", () => $("cmBatchFilesInput")?.click());
  if ($("btnCmPickBatchFolder")) $("btnCmPickBatchFolder").addEventListener("click", () => $("cmBatchFolderInput")?.click());
  if ($("btnCmClearBatchList")) {
    $("btnCmClearBatchList").addEventListener("click", () => {
      batchSheetItems = [];
      renderBatchPreviewList();
    });
  }
  if ($("cmBatchFilesInput")) {
    $("cmBatchFilesInput").addEventListener("change", async (e) => {
      await addFilesToBatchQueue(e.target.files);
      e.target.value = "";
    });
  }
  if ($("cmBatchFolderInput")) {
    $("cmBatchFolderInput").addEventListener("change", async (e) => {
      await addFilesToBatchQueue(e.target.files);
      e.target.value = "";
    });
  }
  if ($("cmBatchDropzone")) {
    const dz = $("cmBatchDropzone");
    dz.addEventListener("dragover", (e) => { e.preventDefault(); dz.classList.add("is-dragover"); });
    dz.addEventListener("dragleave", () => dz.classList.remove("is-dragover"));
    dz.addEventListener("drop", async (e) => {
      e.preventDefault();
      dz.classList.remove("is-dragover");
      await addFilesToBatchQueue(e.dataTransfer?.files);
    });
  }

  if ($("btnCmBatchSubmit")) {
    $("btnCmBatchSubmit").addEventListener("click", async () => {
      if (!currentProjectId || !batchSheetItems.length) return;
      const btn = $("btnCmBatchSubmit");
      btn.disabled = true;
      const defaultPart = getBatchDefaultPart();
      const defaultCategory = $("cmBatchDefaultCat")?.value || "Người";
      const saveToVault = !!$("cmBatchSaveVault")?.checked;
      const autoAttachRefs = !!$("cmBatchAutoRefs")?.checked;
      const total = batchSheetItems.length;
      const chunkSize = 5;
      let done = 0;
      let vaultTotal = 0;
      let lastRes = null;

      try {
        for (let i = 0; i < total; i += chunkSize) {
          const slice = batchSheetItems.slice(i, i + chunkSize).map((it) => ({
            name: it.name,
            key: it.key,
            targetKey: it.targetKey,
            category: it.category,
            part: it.part,
            description: it.description,
            dataUrl: it.dataUrl
          }));
          btn.textContent = `⏳ Đang lưu ${Math.min(i + slice.length, total)}/${total}...`;
          lastRes = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/sheets/batch`, {
            method: "POST",
            body: JSON.stringify({
              defaultPart,
              defaultCategory,
              saveToVault,
              autoAttachRefs,
              items: slice
            })
          });
          done += lastRes.addedCount || slice.length;
          vaultTotal += lastRes.vaultSavedCount || 0;
        }

        if (lastRes?.project) {
          currentComic = lastRes.project.comic || currentComic;
          currentAssets = lastRes.project.assets || currentAssets;
          currentEstimate = lastRes.project.estimate || currentEstimate;
        }
        batchSheetItems = [];
        sheetFilterPart = "all";
        sheetFilterCat = "all";
        closeBatchSheetsModal();
        renderEstimateBadge();
        renderPagesEditor();
        renderSheetsGrid();
        toast(`Đã thêm ${done} ảnh vào Sheet${vaultTotal ? ` (lưu ${vaultTotal} vào Kho NV)` : ""}!`, "ok");
      } catch (err) {
        toast("Lỗi lưu hàng loạt: " + err.message, "err");
      } finally {
        btn.disabled = false;
        updateBatchSummaryUi();
      }
    });
  }

  // --- Shared App Events & SSE Runtime ---
  window.addEventListener("muse:tab", (ev) => {
    if (ev.detail === "comic") {
      loadAccountAndProxySelectors();
      loadVaultPicker();
      loadComicProjects(currentProjectId);
    }
  });

  window.addEventListener("muse:runtime", (ev) => {
    const t = ev.detail?.type;
    if (t === "comic_changed" && currentProjectId) {
      apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}`).then((data) => {
        currentAssets = data.assets || currentAssets;
        currentEstimate = data.estimate || currentEstimate;
        currentProof = data.proof || currentProof;
        activeJob = data.activeJob || activeJob;
        if (currentStep !== 1 && data.comic) currentComic = data.comic;
        renderEstimateBadge();
        renderJobStatus();
        if (currentStep === 2) renderSheetsGrid();
        if (currentStep === 3) renderPagesGallery();
        if (currentStep === 4) { renderProofList(); renderWebtoonReader(); }
      }).catch(() => {});
    } else if (t === "accounts_changed" || t === "proxies_changed" || t === "system_changed") {
      loadAccountAndProxySelectors();
    } else if (t === "characters_changed") {
      loadVaultPicker();
    }
  });
})();
