(() => {
  const $ = (id) => document.getElementById(id);

  const STYLE_PRESETS = {
    webtoon: "Modern Vietnamese manhwa/webtoon color comic art, crisp ink lines, soft cel shading, expressive faces, NOT photorealistic",
    manga: "Japanese black-and-white manga comic art, clean ink linework, screentone shading, dramatic angles, NOT photorealistic",
    manhua: "Chinese manhua wuxia/historical comic art, ink brush lines, rich atmospheric muted colors, NOT photorealistic",
    "3d": "Stylized 3D animated comic film art, vibrant lighting, expressive stylized characters, clean frames",
    chibi: "Cute pastel chibi children's comic art, rounded proportions, warm playful ink outlines, clean colors",
    donghua_xianxia_balanced: "Chinese 3D donghua xianxia animation art, semi-realistic stylized 3D rendering, smooth porcelain skin with subtle sheen, intricate fantasy ancient costumes, dramatic cinematic lighting, glowing magical energy, rich atmospheric colors, Unreal Engine 5 aesthetic, not 2D, not ink lines.",
    donghua_xuanhuan_battle: "Chinese 3D xuanhuan animation style, stylized 3D character render, sharp facial features, glowing mystical runes and purple energy effects, ornate metallic armor and dark flowing robes, high-contrast dramatic rim lighting, moody twilight sky, cinematic 3D CGI quality.",
    donghua_xianxia_ethereal: "Chinese 3D xianxia fantasy art, high-end 3D CGI animation style, delicate ethereal features, flowing hair strands, intricate crystal and silk ancient attire, soft glowing highlights, misty mountain and cloudy night background, smooth 3D shading, cinematic depth of field.",
    system_xianxia: "Chinese 3D donghua xianxia animation style, stylized 3D CGI character render, a young cultivator in ornate ancient robes looking at a floating translucent glowing blue holographic system interface in mid-air, futuristic digital runes and status bars mixed with ancient fantasy world, dramatic neon blue and gold rim lighting, smooth porcelain skin, intricate details, Unreal Engine 5 aesthetic, cinematic depth of field.",
    system_urban: "Chinese 3D modern urban fantasy donghua style, stylized semi-realistic 3D character render, sleek modern outfit, subtle glowing cyan holographic AR interface floating near the eyes, sleek cyberpunk-lite neon reflections, moody night city skyline with bokeh lights in background, smooth skin texture with realistic specular highlights, Unreal Engine 5 render quality, cinematic lighting.",
    system_apocalypse: "Chinese 3D sci-fi post-apocalyptic donghua animation style, stylized 3D CGI render, character wearing futuristic tactical dark armor with glowing energy lines, surrounded by floating red and cyan holographic system warning screens and DNA data streams, ruined futuristic city under stormy dark clouds, dramatic high-contrast lighting, sharp details, Unreal Engine 5 quality."
  };

  const STYLE_META = {
    system_xianxia: {
      note: "Xuyên không mang theo hệ thống cổ trang / tu tiên. Bấm chip bên dưới để chèn nhanh hoặc tự động lồng vào tình huống truyện:",
      situations: [
        { label: "Đang mở bảng chỉ số / nhiệm vụ", prompt: "floating translucent blue holographic UI panel with glowing geometric symbols and data streams" },
        { label: "Đột phá cảnh giới / nhận thưởng hệ thống", prompt: "burst of golden digital particles and glowing circuit-like aura surrounding the character" },
        { label: "Triệu hồi thần khí từ kho đồ hệ thống", prompt: "materializing glowing weapon from a shimmering digital portal" }
      ]
    },
    system_urban: {
      note: "Đô thị / Thần hào / Siêu năng lực hiện đại. Bấm chip để chèn hoặc giữ làm từ khóa tình huống cho kịch bản AI:",
      situations: [
        { label: "Thần hào / Quét thông tin tài sản", prompt: "glowing golden AR data overlay, luxury night atmosphere, confident expression" },
        { label: "Thức tỉnh dị năng / Hệ thống chiến đấu", prompt: "electric blue energy arcs, glowing HUD targeting reticle in eye reflection, dynamic action pose" }
      ]
    },
    system_apocalypse: {
      note: "Phù hợp với thể loại sinh tồn tận thế, cơ giáp (mecha), hoặc tiến hóa gen. Tạo hình 3D sắc lạnh, trang phục chiến thuật/giáp công nghệ kết hợp bảng điều khiển hệ thống màu đỏ cảnh báo hoặc xanh lam công nghệ.",
      situations: []
    }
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
  const contVaultTags = new Set();
  let cachedVaultChars = [];
  let activeStep1Part = 0;
  let activeStep3Part = 0;
  let activeStep4Part = 0;
  let activeStep5Part = 0;
  let currentAnimation = null;
  let cachedAnimVoices = [];
  let cachedAnimBgmTracks = [];
  let animStatusFilter = "all";
  const notifiedFinishedJobs = new Set();
  let animTimerTick = null;
  let dismissedStopAlertJobId = "";
  let sheetFilterCat = "all";
  let sheetFilterPart = "all";
  let sheetSearchQuery = "";
  let batchSheetItems = [];
  let batchProjectId = "";
  let batchSeq = 1;
  let editSheetContext = null;
  let redoPageContext = null;
  let lightboxContext = null;
  let detectedChapters = [];
  let selectedChapterIndices = new Set();
  let fidelityTouchedByUser = false;
  let uploadedStoryFileName = "";
  let lastScriptDoneCount = -1;
  let activeBibleTab = "characters";
  let biblePanelExpanded = true;
  let activeStep1WsTab = "pages";
  let autoSwitchedBibleKey = "";
  let redoChunkContext = null;
  let rewritePageContext = null;
  const pageUndoSnapshots = new Map();

  function renderLayoutWireframeSvg(layoutKey) {
    const stroke = "rgba(125,211,252,0.72)";
    const fill = "rgba(56,189,248,0.14)";
    const r = (x, y, w, h) =>
      `<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="1.2" fill="${fill}" stroke="${stroke}" stroke-width="1"/>`;
    const cells = (() => {
      switch (String(layoutKey || "1-2")) {
        case "splash": return [r(1, 1, 18, 26)];
        case "1-1-1": return [r(1, 1, 18, 7.5), r(1, 10.2, 18, 7.5), r(1, 19.5, 18, 7.5)];
        case "2-1": return [r(1, 1, 8.2, 13), r(10.8, 1, 8.2, 13), r(1, 15.8, 18, 11.2)];
        case "big-2": return [r(1, 1, 18, 15), r(1, 17.8, 8.2, 9.2), r(10.8, 17.8, 8.2, 9.2)];
        case "2-big": return [r(1, 1, 8.2, 9.2), r(10.8, 1, 8.2, 9.2), r(1, 12, 18, 15)];
        case "1-big-1": return [r(1, 1, 18, 5.5), r(1, 8.2, 18, 11.6), r(1, 21.5, 18, 5.5)];
        case "tall+2": return [r(1, 1, 8.5, 26), r(11, 1, 8, 12.2), r(11, 14.8, 8, 12.2)];
        case "2x2": return [r(1, 1, 8.2, 12.2), r(10.8, 1, 8.2, 12.2), r(1, 14.8, 8.2, 12.2), r(10.8, 14.8, 8.2, 12.2)];
        case "1-2-big": return [r(1, 1, 18, 5.2), r(1, 7.8, 8.2, 7.5), r(10.8, 7.8, 8.2, 7.5), r(1, 17, 18, 10)];
        case "1-2":
        default: return [r(1, 1, 18, 10.5), r(1, 13.2, 8.2, 13.8), r(10.8, 13.2, 8.2, 13.8)];
      }
    })();
    return `<span class="cm-layout-wireframe" title="Bố cục ${escHtml(layoutKey || "1-2")}"><svg viewBox="0 0 20 28" aria-hidden="true">${cells.join("")}</svg></span>`;
  }

  function renderPanelBubbleChipsHtml(panelText) {
    const s = String(panelText || "");
    const re = /"([^"]+)"|“([^”]+)”/g;
    const chips = [];
    let m;
    while ((m = re.exec(s)) !== null) {
      const q = (m[1] || m[2] || "").trim();
      if (!q) continue;
      const wc = countStoryWords(q);
      const isLong = wc > 12;
      const cls = isLong ? "warn" : "ok";
      const ico = isLong ? "⚠" : "💬";
      chips.push(
        `<span class="cm-bubble-chip ${cls}" title="${escHtml(q)} (${wc} từ${isLong ? " — nên tách ≤ 12 từ cho dễ đọc trên điện thoại" : ""})">`
        + `<span>${ico}</span>`
        + `<span class="cm-bubble-chip-quote">"${escHtml(q)}"</span>`
        + `<span class="cm-bubble-chip-cnt">${wc}t</span>`
        + `</span>`
      );
    }
    return chips.join("");
  }

  function setStep1WorkspaceTab(tabName) {
    const valid = ["pages", "bible", "chunks"].includes(tabName) ? tabName : "pages";
    activeStep1WsTab = valid;
    document.querySelectorAll("#cmStep1WsTabs [data-ws-tab]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.wsTab === valid);
    });
    $("cmWsPanePages")?.classList.toggle("hidden", valid !== "pages");
    $("cmWsPaneBible")?.classList.toggle("hidden", valid !== "bible");
    $("cmWsPaneChunks")?.classList.toggle("hidden", valid !== "chunks");
    if (valid === "bible") {
      biblePanelExpanded = true;
      renderStep1BiblePanel();
    }
  }

  function syncFidelitySegUi() {
    const cur = $("cmFidelityMode")?.value || "faithful";
    document.querySelectorAll("#cmFidelitySeg [data-fidelity]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.fidelity === cur);
    });
  }

  function updateStep1CtaAndAdvSummary() {
    const ctaEl = $("cmCtaSummary");
    if (ctaEl) {
      const fid = ($("cmFidelityMode")?.value || "faithful") === "faithful" ? "Bám sát 100%" : "Sáng tạo";
      const pagesRaw = $("cmPagesPerPart")?.value || "auto";
      const words = countStoryWords($("cmStoryInput")?.value || "");
      let scopeLabel = pagesRaw === "auto"
        ? `Tự động (~${estimateStoryPages(words)} tr)`
        : `${pagesRaw} tr/phần`;
      if (detectedChapters.length > 0 && selectedChapterIndices.size > 0) {
        const splitMode = $("cmChapterSplitMode")?.value === "merge_one" ? "gom 1 Phần" : "mỗi chương 1 Phần";
        scopeLabel = `${selectedChapterIndices.size} chương (${splitMode})`;
      }
      const biblePause = $("cmPauseAfterBible")?.checked ? "Dừng duyệt Bible" : "Chạy liền A→Z";
      ctaEl.textContent = `${fid} · ${scopeLabel} · ${biblePause}`;
    }
    const advEl = $("cmAdvSummaryBadge");
    if (advEl) {
      const langSel = $("cmLanguage");
      const langTxt = langSel?.options?.[langSel.selectedIndex]?.text || "Tiếng Việt";
      const parts = [langTxt];
      if (selectedVaultTags.size > 0) parts.push(`${selectedVaultTags.size} NV kho`);
      if ($("cmAccountSelect")?.value) parts.push("TK riêng");
      advEl.textContent = parts.join(" · ");
    }
  }

  function isScriptJobAction(job) {
    const act = String(job?.action || "");
    return act === "script" || act === "script_resume" || act === "script_redo_chunk";
  }

  function countStoryWords(text) {
    const s = String(text || "").trim();
    if (!s) return 0;
    return s.split(/\s+/).filter(Boolean).length;
  }

  function estimateStoryPages(words) {
    if (!words || words <= 0) return 4;
    return Math.max(4, Math.min(40, Math.round(words / 175)));
  }

  function updateStoryInputStats() {
    const ta = $("cmStoryInput");
    const statsEl = $("cmStoryStats");
    const fidelitySel = $("cmFidelityMode");
    const hintEl = $("cmFidelityAutoHint");
    const text = ta ? ta.value : "";
    const chars = text.length;
    const words = countStoryWords(text);
    const estPages = estimateStoryPages(words);

    if (!fidelityTouchedByUser && fidelitySel) {
      if (chars > 600) {
        fidelitySel.value = "faithful";
        if (hintEl) {
          hintEl.textContent = "🎯 Tự bật Bám sát (> 600 ký tự)";
          hintEl.className = "badge badge-ok";
        }
      } else if (chars > 0) {
        fidelitySel.value = "idea";
        if (hintEl) {
          hintEl.textContent = "✨ Ý tưởng ngắn (< 600 ký tự)";
          hintEl.className = "badge badge-ghost";
        }
      } else {
        fidelitySel.value = "faithful";
        if (hintEl) {
          hintEl.textContent = "Tự bật Bám sát khi > 600 ký tự";
          hintEl.className = "badge badge-ghost";
        }
      }
    }

    if (statsEl) {
      if (detectedChapters.length > 0 && selectedChapterIndices.size > 0) {
        let selWords = 0;
        let selPages = 0;
        detectedChapters.forEach((ch, idx) => {
          if (selectedChapterIndices.has(idx)) {
            const w = Number(ch.wordCount || countStoryWords(ch.content));
            selWords += w;
            selPages += Number(ch.estimatedPages || estimateStoryPages(w));
          }
        });
        statsEl.textContent = `Đang chọn ${selectedChapterIndices.size}/${detectedChapters.length} chương · ${selWords.toLocaleString("vi-VN")} từ · ước tính ~${selPages} trang`;
      } else if (chars === 0) {
        statsEl.textContent = "0 từ · 0 ký tự · ước tính ~8 trang";
      } else {
        const chunks = Math.max(1, Math.ceil(estPages / 6));
        statsEl.textContent = `${words.toLocaleString("vi-VN")} từ · ${chars.toLocaleString("vi-VN")} ký tự · ước tính ~${estPages} trang (${chunks} lô ≤ 6 trang)`;
      }
    }
    syncFidelitySegUi();
    updateStep1CtaAndAdvSummary();
  }

  function renderChapterPicker() {
    const box = $("cmChapterPickerBox");
    const listEl = $("cmChapterList");
    const titleEl = $("cmChapterPickerTitle");
    const subEl = $("cmChapterPickerSub");
    if (!box || !listEl) return;
    if (!detectedChapters.length) {
      box.classList.add("hidden");
      listEl.innerHTML = "";
      updateStoryInputStats();
      return;
    }
    box.classList.remove("hidden");
    let selPages = 0;
    detectedChapters.forEach((ch, idx) => {
      if (selectedChapterIndices.has(idx)) {
        selPages += Number(ch.estimatedPages || estimateStoryPages(countStoryWords(ch.content)));
      }
    });
    if (titleEl) titleEl.textContent = `📚 Phát hiện ${detectedChapters.length} chương truyện`;
    if (subEl) {
      const splitMode = $("cmChapterSplitMode")?.value || "per_part";
      const modeDesc = splitMode === "merge_one"
        ? "gom thành 1 Phần lớn"
        : `${selectedChapterIndices.size} Phần riêng`;
      subEl.textContent = `Đã chọn ${selectedChapterIndices.size}/${detectedChapters.length} chương (${modeDesc} · ~${selPages} trang)`;
    }
    listEl.innerHTML = detectedChapters.map((ch, idx) => {
      const checked = selectedChapterIndices.has(idx);
      const w = Number(ch.wordCount || countStoryWords(ch.content));
      const p = Number(ch.estimatedPages || estimateStoryPages(w));
      return `
        <label class="cm-chapter-item ${checked ? "checked" : ""}">
          <span class="cm-chapter-item-left">
            <input type="checkbox" ${checked ? "checked" : ""} onchange="window.__cmToggleDetectedChapter(${idx}, this.checked)" />
            <span class="cm-chapter-item-title" title="${escHtml(ch.title || `Chương ${idx + 1}`)}">${escHtml(ch.title || `Chương ${idx + 1}`)}</span>
          </span>
          <span class="cm-chapter-item-meta">${w.toLocaleString("vi-VN")} từ · ~${p} tr</span>
        </label>`;
    }).join("");
    updateStoryInputStats();
  }

  window.__cmToggleDetectedChapter = (idx, isChecked) => {
    if (isChecked) selectedChapterIndices.add(idx);
    else selectedChapterIndices.delete(idx);
    renderChapterPicker();
  };

  async function detectChaptersFromText(text, notifyIfSingle = false) {
    const clean = String(text || "").trim();
    if (!clean) {
      detectedChapters = [];
      selectedChapterIndices.clear();
      renderChapterPicker();
      if (notifyIfSingle) toast("Hãy dán nội dung truyện trước khi tách chương.", "err");
      return null;
    }
    const res = await apiJson("/api/comic/parse-story-file", {
      method: "POST",
      body: JSON.stringify({
        text: clean,
        title: $("cmTitle")?.value.trim() || ""
      })
    });
    if (res.hasChapterMarkers && Array.isArray(res.chapters) && res.chapters.length > 0) {
      detectedChapters = res.chapters;
      selectedChapterIndices = new Set(res.chapters.map((_, i) => i));
      renderChapterPicker();
      if (notifyIfSingle) toast(`Đã tách được ${res.chapters.length} chương (~${res.estimatedPages || 8} trang)!`, "ok");
    } else {
      detectedChapters = [];
      selectedChapterIndices.clear();
      renderChapterPicker();
      if (notifyIfSingle) {
        toast(`Không thấy dấu đầu chương (Chương N / Chapter N / Hồi N) — sẽ chuyển thể toàn bộ (~${res.estimatedPages || 8} trang).`, "info");
      }
    }
    return res;
  }

  async function uploadStoryFileToTarget(file, target = "main") {
    if (!file) return;
    const dataUrl = await new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result || ""));
      reader.onerror = () => reject(new Error("Không đọc được file từ máy."));
      reader.readAsDataURL(file);
    });
    const res = await apiJson("/api/comic/parse-story-file", {
      method: "POST",
      body: JSON.stringify({
        fileName: file.name,
        fileBase64: dataUrl
      })
    });
    const extracted = String(res.text || "");
    if (!extracted.trim()) {
      throw new Error("File không có nội dung văn bản.");
    }
    if (target === "continue") {
      if ($("cmContStoryInput")) $("cmContStoryInput").value = extracted;
      if ($("cmContPartTitle") && !$("cmContPartTitle").value.trim()) {
        const firstCh = Array.isArray(res.chapters) && res.chapters.length ? res.chapters[0].title : "";
        const baseName = file.name.replace(/\.[^.]+$/, "");
        $("cmContPartTitle").value = firstCh || baseName;
      }
      if ($("cmContStoryStats")) {
        $("cmContStoryStats").textContent = `📄 ${file.name} · ${(res.wordCount || 0).toLocaleString("vi-VN")} từ · ước tính ~${res.estimatedPages || 8} trang`;
      }
      toast(`Đã nạp file "${file.name}" (${res.wordCount || 0} từ, ~${res.estimatedPages || 8} trang)!`, "ok");
      return;
    }
    if ($("cmStoryInput")) $("cmStoryInput").value = extracted;
    if ($("cmTitle") && !$("cmTitle").value.trim()) {
      $("cmTitle").value = file.name.replace(/\.[^.]+$/, "").replace(/[_-]+/g, " ").trim();
    }
    uploadedStoryFileName = file.name;
    if ($("cmUploadedFileBadge")) {
      $("cmUploadedFileBadge").textContent = `📄 ${file.name}`;
      $("cmUploadedFileBadge").classList.remove("hidden");
    }
    fidelityTouchedByUser = false;
    if (res.hasChapterMarkers && Array.isArray(res.chapters) && res.chapters.length > 0) {
      detectedChapters = res.chapters;
      selectedChapterIndices = new Set(res.chapters.map((_, i) => i));
    } else {
      detectedChapters = [];
      selectedChapterIndices.clear();
    }
    renderChapterPicker();
    updateStoryInputStats();
    toast(
      res.hasChapterMarkers
        ? `Đã đọc "${file.name}" · phát hiện ${res.chapters.length} chương (${res.wordCount || 0} từ)!`
        : `Đã đọc "${file.name}" (${res.wordCount || 0} từ · ước tính ~${res.estimatedPages || 8} trang)!`,
      "ok"
    );
  }

  function renderStep1ScriptJobBanner() {
    const box = $("cmScriptJobBox");
    if (box) {
      const plan = currentComic?.scriptPlan || null;
      const isScriptJob = isScriptJobAction(activeJob);
      const isRunning = isScriptJob && ["queued", "running"].includes(activeJob.status);
      const chunks = Array.isArray(plan?.chunks) ? plan.chunks : [];
      const bibleDone = !!plan?.bibleDone;
      const awaitingBible = !!plan && plan.status === "awaiting_bible" && !isRunning;
      const doneChunks = chunks.filter((c) => c?.status === "done").length;
      const failedChunks = chunks.filter((c) => c?.status === "failed").length;
      const pendingChunks = chunks.length - doneChunks;
      const hasIncomplete = !!plan && (!bibleDone || pendingChunks > 0 || plan.status === "partial" || awaitingBible);
      const hasAnyChunks = chunks.length > 0;

      if (!isRunning && !hasIncomplete && !hasAnyChunks && !(isScriptJob && activeJob?.status === "completed")) {
        box.classList.add("hidden");
      } else {
        box.classList.remove("hidden");
        box.classList.toggle("is-partial", !isRunning && hasIncomplete);
        box.classList.toggle("is-done", !isRunning && !hasIncomplete);
        if (awaitingBible) biblePanelExpanded = true;

        const totalSteps = (chunks.length || 0) + 1; // +1 Bible
        const doneSteps = (bibleDone ? 1 : 0) + doneChunks;
        const pct = isRunning
          ? Number(activeJob.progress || Math.round((doneSteps * 100) / Math.max(1, totalSteps)))
          : Math.round((doneSteps * 100) / Math.max(1, totalSteps));

        if ($("cmScriptJobPct")) $("cmScriptJobPct").textContent = `${pct}%`;
        if ($("cmScriptJobFill")) $("cmScriptJobFill").style.width = `${Math.max(0, Math.min(100, pct))}%`;
        if ($("btnCmCancelScriptJob")) $("btnCmCancelScriptJob").classList.toggle("hidden", !isRunning);
        if ($("btnCmResumeScript")) {
          $("btnCmResumeScript").classList.toggle("hidden", isRunning || !hasIncomplete);
          $("btnCmResumeScript").textContent = awaitingBible
            ? "▶ Xác nhận Bible & Viết tiếp lô trang"
            : "↻ Viết tiếp các lô còn thiếu";
        }

        const titleEl = $("cmScriptJobTitle");
        const subEl = $("cmScriptJobSub");
        if (isRunning) {
          if (titleEl) titleEl.textContent = `✍️ Đang viết kịch bản chia lô: ${activeJob.currentKey || "Đang khởi tạo..."}`;
          if (subEl) {
            const fidLabel = plan?.fidelity === "idea" ? "Sáng tạo" : "Bám sát 100% nguyên tác";
            subEl.textContent = `${fidLabel} · Đã xong ${doneChunks}/${chunks.length} lô · Dual-Engine Gemini → Muse`;
          }
        } else if (awaitingBible) {
          if (titleEl) titleEl.textContent = `⏸ Đã lập xong Story Bible — mời duyệt/sửa trước khi viết ${chunks.length} lô trang`;
          if (subEl) {
            const eng = plan?.bibleEngineUsed ? `Engine: ${plan.bibleEngineUsed} · ` : "";
            subEl.textContent = `${eng}Kiểm tra & chỉnh Nhân vật, Trang phục, Bối cảnh, Đạo cụ ở khung Story Bible bên dưới rồi bấm Xác nhận.`;
          }
        } else if (hasIncomplete) {
          if (titleEl) {
            titleEl.textContent = failedChunks > 0
              ? `⚠️ Tạm dừng ở lô lỗi (${doneChunks}/${chunks.length} lô đã lưu an toàn)`
              : `⏸ Kịch bản chưa hoàn tất (${doneChunks}/${chunks.length} lô đã lưu)`;
          }
          if (subEl) {
            subEl.textContent = (isScriptJob && (activeJob?.stopReason || activeJob?.lastError))
              || "Các trang đã viết xong vẫn được giữ nguyên. Bấm '↻ Viết tiếp các lô còn thiếu' để chạy tiếp ngay từ chỗ dừng.";
          }
        } else {
          const pagesNow = (currentComic?.pages || []).filter((p) => p?.id !== "cover").length;
          if (titleEl) titleEl.textContent = `✅ Hoàn tất kịch bản chia lô (${pagesNow} trang truyện)`;
          if (subEl) {
            const fidLabel = plan?.fidelity === "idea" ? "Chế độ Sáng tạo" : "Chế độ Bám sát 100% nguyên tác";
            const eng = plan?.bibleEngineUsed ? ` · Bible: ${plan.bibleEngineUsed}` : "";
            subEl.textContent = `${fidLabel} · Đủ ${chunks.length}/${chunks.length} lô${eng}`;
          }
        }

        const pillsEl = $("cmScriptChunkPills");
        if (pillsEl) {
          const pills = [];
          const bibleCls = bibleDone ? "done" : (isRunning && !bibleDone ? "running" : "pending");
          const bibleIco = bibleDone ? "✓" : (isRunning && !bibleDone ? "⏳" : "○");
          const bibleEngTip = plan?.bibleEngineUsed ? ` · ${plan.bibleEngineUsed}` : "";
          pills.push(`<span class="cm-chunk-pill clickable ${bibleCls}" onclick="window.__cmFocusBiblePanel()" title="Tầng 1: Story Bible${escHtml(bibleEngTip)} (Bấm để mở khung sửa Bible)">${bibleIco} Bible</span>`);
          chunks.forEach((c) => {
            const st = String(c.status || "pending");
            const ico = st === "done" ? "✓" : (st === "running" ? "⏳" : (st === "failed" ? "✗" : "○"));
            const pNum = c.part || 1;
            const sPg = String(c.startPage || 1).padStart(2, "0");
            const ePg = String(c.endPage || 1).padStart(2, "0");
            const cid = String(c.chunkId || "");
            const engShort = c.accountUsed
              ? (String(c.accountUsed).startsWith("Gemini") ? " · G" : " · M")
              : "";
            const tipParts = [`Phần ${pNum} · Lô ${c.chunkIndexInPart || 1}/${c.chunksInPart || 1} (${pNum}-${sPg}..${pNum}-${ePg})`];
            if (c.accountUsed) tipParts.push(`Engine: ${c.accountUsed}`);
            if (c.error) tipParts.push(`Lỗi: ${c.error}`);
            tipParts.push("Bấm để xem nguyên tác & viết lại riêng lô này");
            pills.push(`<button type="button" class="cm-chunk-pill clickable ${escHtml(st)}" onclick="window.__cmOpenRedoChunkModal('${escHtml(cid)}')" title="${escHtml(tipParts.join(" · "))}">${ico} P${pNum}·${sPg}-${ePg}${escHtml(engShort)}</button>`);
          });
          pillsEl.innerHTML = pills.join("");
        }

        const logEl = $("cmScriptJobLog");
        if (logEl) {
          const logs = isScriptJob && Array.isArray(activeJob?.logs) ? activeJob.logs.slice(-4) : [];
          if (logs.length) {
            logEl.textContent = logs.join("\n");
            logEl.classList.remove("hidden");
          } else {
            logEl.textContent = "";
            logEl.classList.add("hidden");
          }
        }
      }

      // Sync top compact live progress strip + 3-tab badges
      const strip = $("cmStep1LiveStrip");
      if (strip) {
        const showStrip = isRunning || awaitingBible || hasIncomplete;
        strip.classList.toggle("hidden", !showStrip);
        strip.classList.toggle("is-awaiting", awaitingBible);
        strip.classList.toggle("is-failed", !isRunning && !awaitingBible && failedChunks > 0);
        if (showStrip) {
          const totalS = (chunks.length || 0) + 1;
          const doneS = (bibleDone ? 1 : 0) + doneChunks;
          const pctStrip = isRunning
            ? Number(activeJob.progress || Math.round((doneS * 100) / Math.max(1, totalS)))
            : Math.round((doneS * 100) / Math.max(1, totalS));
          if ($("cmLiveStripPct")) $("cmLiveStripPct").textContent = `${pctStrip}%`;
          if ($("cmLiveStripFill")) $("cmLiveStripFill").style.width = `${Math.max(0, Math.min(100, pctStrip))}%`;
          if ($("cmLiveStripTitle")) {
            $("cmLiveStripTitle").textContent = isRunning
              ? `✍️ Đang chạy: ${activeJob.currentKey || "Đang khởi tạo..."}`
              : (awaitingBible
                ? `⏸ Đã lập xong Story Bible — duyệt/sửa rồi bấm Xác nhận`
                : `⚠️ Dừng giữa chừng (${doneChunks}/${chunks.length} lô đã lưu)`);
          }
          if ($("btnCmLiveStripResume")) {
            $("btnCmLiveStripResume").classList.toggle("hidden", isRunning || !hasIncomplete);
            $("btnCmLiveStripResume").textContent = awaitingBible ? "▶ Xác nhận Bible" : "↻ Viết tiếp";
          }
          if ($("btnCmLiveStripCancel")) $("btnCmLiveStripCancel").classList.toggle("hidden", !isRunning);
        }
      }

      if ($("cmWsChunksCount")) $("cmWsChunksCount").textContent = String(chunks.length || 0);
      if ($("cmWsBibleDot")) $("cmWsBibleDot").classList.toggle("hidden", !awaitingBible);
      const hasAlertsOrFail = failedChunks > 0 || (!!$("cmScriptAlerts") && !$("cmScriptAlerts").classList.contains("hidden"));
      if ($("cmWsAlertsDot")) $("cmWsAlertsDot").classList.toggle("hidden", !hasAlertsOrFail);
      const hasChunksTabContent = !box.classList.contains("hidden")
        || (!!$("cmBeatsBox") && !$("cmBeatsBox").classList.contains("hidden"))
        || (!!$("cmScriptAlerts") && !$("cmScriptAlerts").classList.contains("hidden"));
      if ($("cmWsChunksEmpty")) $("cmWsChunksEmpty").classList.toggle("hidden", hasChunksTabContent);

      if (awaitingBible && currentProjectId) {
        const key = `${currentProjectId}:awaiting`;
        if (autoSwitchedBibleKey !== key) {
          autoSwitchedBibleKey = key;
          setStep1WorkspaceTab("bible");
        }
      }
    }
    renderStep1BiblePanel();
  }

  window.__cmFocusBiblePanel = () => {
    setStep1WorkspaceTab("bible");
    $("cmBiblePanel")?.scrollIntoView({ behavior: "smooth", block: "nearest" });
  };

  function renderStep1BiblePanel() {
    const panel = $("cmBiblePanel");
    if (!panel) return;
    const chars = currentComic?.characters || {};
    const locs = currentComic?.locations || {};
    const props = currentComic?.props || {};
    const cCount = Object.keys(chars).length;
    const lCount = Object.keys(locs).length;
    const pCount = Object.keys(props).length;
    const totalBible = cCount + lCount + pCount;
    const plan = currentComic?.scriptPlan || null;
    const isRunning = isScriptJobAction(activeJob) && ["queued", "running"].includes(activeJob.status);
    const awaitingBible = !!plan && plan.status === "awaiting_bible" && !isRunning;

    if ($("cmWsBibleCount")) $("cmWsBibleCount").textContent = String(totalBible);
    if ($("cmBibleCounts")) $("cmBibleCounts").textContent = `${cCount} NV · ${lCount} Cảnh · ${pCount} Vật`;
    if ($("cmBibleAwaitingChip")) $("cmBibleAwaitingChip").classList.toggle("hidden", !awaitingBible);
    if ($("btnCmApproveBible")) $("btnCmApproveBible").classList.toggle("hidden", !awaitingBible);
    panel.classList.remove("hidden");
    panel.classList.toggle("awaiting", awaitingBible);
    if ($("cmBibleBody")) $("cmBibleBody").classList.remove("hidden");

    const listEl = $("cmBibleItemsList");
    if (!listEl) return;

    document.querySelectorAll("#cmBibleTabs [data-bible-tab]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.bibleTab === activeBibleTab);
    });
    if ($("btnCmAddBibleItem")) {
      $("btnCmAddBibleItem").textContent = activeBibleTab === "characters"
        ? "+ Thêm Nhân vật"
        : (activeBibleTab === "locations" ? "+ Thêm Bối cảnh" : "+ Thêm Đạo cụ");
    }

    if (!currentComic || (!totalBible && !plan?.bibleDone)) {
      listEl.innerHTML = `<div class="empty-state" style="padding:22px 12px;">Chưa có Story Bible — chạy Bước 1 để AI tự trích xuất Nhân vật, Trang phục, Bối cảnh &amp; Đạo cụ vào đây để bạn duyệt trước khi viết lô trang.</div>`;
      return;
    }

    if (activeBibleTab === "characters") {
      const entries = Object.entries(chars);
      if (!entries.length) {
        listEl.innerHTML = `<div class="muted" style="font-size:12px;padding:8px;">Chưa có nhân vật nào — bấm "+ Thêm Nhân vật" để tạo.</div>`;
        return;
      }
      listEl.innerHTML = entries.map(([ck, ch]) => {
        const looks = ch?.looks && typeof ch.looks === "object" ? ch.looks : { default: "" };
        const looksHtml = Object.entries(looks).map(([lk, desc]) => `
          <div class="cm-bible-look-row">
            <span class="badge badge-ghost" style="font-size:11px;min-width:64px;text-align:center;">@${escHtml(lk)}</span>
            <input type="text" style="flex:1;font-size:12px;padding:4px 7px;" value="${escHtml(String(desc || ""))}"
              placeholder="OUTFIT: mô tả trang phục tiếng Anh..."
              oninput="window.__cmBibleUpdateLook('${escHtml(ck)}', '${escHtml(lk)}', this.value)" />
            <button type="button" class="btn btn-ghost btn-xs" title="Xóa Look này" onclick="window.__cmBibleDeleteLook('${escHtml(ck)}', '${escHtml(lk)}')">✕</button>
          </div>
        `).join("");
        return `
          <div class="cm-bible-card">
            <div class="cm-bible-card-head">
              <div style="display:flex;align-items:center;gap:6px;flex:1;min-width:0;">
                <code style="font-size:11px;">${escHtml(ck)}</code>
                <input type="text" style="flex:1;font-size:12px;padding:4px 7px;font-weight:600;" value="${escHtml(ch?.name || ck)}"
                  placeholder="Tên nhân vật"
                  oninput="window.__cmBibleField('characters', '${escHtml(ck)}', 'name', this.value)" />
              </div>
              <div style="display:flex;gap:4px;">
                <button type="button" class="btn btn-secondary btn-xs" onclick="window.__cmBibleAddLook('${escHtml(ck)}')">+ Look</button>
                <button type="button" class="btn btn-ghost btn-xs" title="Xóa nhân vật" onclick="window.__cmBibleDeleteItem('characters', '${escHtml(ck)}')">🗑️</button>
              </div>
            </div>
            <div>
              <label class="muted" style="font-size:11px;">Ngoại hình khóa mặt (appearance · tiếng Anh, không ghi quần áo)</label>
              <textarea rows="2" style="font-size:12px;" oninput="window.__cmBibleField('characters', '${escHtml(ck)}', 'appearance', this.value)">${escHtml(ch?.appearance || "")}</textarea>
            </div>
            <div class="cm-bible-looks-box">
              <div class="muted" style="font-size:11px;">Trang phục theo cảnh (Looks · key dùng làm <code>${escHtml(ck)}@look</code>)</div>
              ${looksHtml}
            </div>
          </div>`;
      }).join("");
    } else {
      const targetMap = activeBibleTab === "locations" ? locs : props;
      const entries = Object.entries(targetMap);
      const labelDesc = activeBibleTab === "locations"
        ? "Mô tả kiến trúc / ánh sáng / không gian (tiếng Anh)"
        : "Mô tả đạo cụ / vật phẩm (tiếng Anh)";
      if (!entries.length) {
        listEl.innerHTML = `<div class="muted" style="font-size:12px;padding:8px;">Chưa có mục nào — bấm nút "+ Thêm" ở trên.</div>`;
        return;
      }
      listEl.innerHTML = entries.map(([key, item]) => `
        <div class="cm-bible-card">
          <div class="cm-bible-card-head">
            <div style="display:flex;align-items:center;gap:6px;flex:1;min-width:0;">
              <code style="font-size:11px;">${escHtml(key)}</code>
              <input type="text" style="flex:1;font-size:12px;padding:4px 7px;font-weight:600;" value="${escHtml(item?.name || key)}"
                placeholder="Tên hiển thị"
                oninput="window.__cmBibleField('${activeBibleTab}', '${escHtml(key)}', 'name', this.value)" />
            </div>
            <button type="button" class="btn btn-ghost btn-xs" title="Xóa mục này" onclick="window.__cmBibleDeleteItem('${activeBibleTab}', '${escHtml(key)}')">🗑️</button>
          </div>
          <div>
            <label class="muted" style="font-size:11px;">${labelDesc}</label>
            <textarea rows="2" style="font-size:12px;" oninput="window.__cmBibleField('${activeBibleTab}', '${escHtml(key)}', 'description', this.value)">${escHtml(item?.description || "")}</textarea>
          </div>
        </div>
      `).join("");
    }
  }

  window.__cmBibleField = (bucket, key, field, val) => {
    if (!currentComic?.[bucket]?.[key]) return;
    currentComic[bucket][key][field] = val;
  };
  window.__cmBibleUpdateLook = (charKey, lookKey, val) => {
    const ch = currentComic?.characters?.[charKey];
    if (!ch) return;
    ch.looks = ch.looks || {};
    ch.looks[lookKey] = val;
  };
  window.__cmBibleAddLook = (charKey) => {
    const ch = currentComic?.characters?.[charKey];
    if (!ch) return;
    const raw = prompt("Nhập mã Look mới (chữ thường không dấu, vd: night, battle, formal):", "night");
    if (!raw || !raw.trim()) return;
    const lk = foldViSlug(raw) || "look2";
    ch.looks = ch.looks || {};
    if (ch.looks[lk] !== undefined) return toast(`Look @${lk} đã tồn tại.`, "info");
    ch.looks[lk] = "OUTFIT: ";
    renderStep1BiblePanel();
  };
  window.__cmBibleDeleteLook = (charKey, lookKey) => {
    const ch = currentComic?.characters?.[charKey];
    if (!ch?.looks) return;
    if (Object.keys(ch.looks).length <= 1) return toast("Mỗi nhân vật cần giữ lại ít nhất 1 Look.", "info");
    delete ch.looks[lookKey];
    renderStep1BiblePanel();
  };
  window.__cmBibleDeleteItem = (bucket, key) => {
    if (!currentComic?.[bucket]?.[key]) return;
    if (!confirm(`Xóa "${key}" khỏi Story Bible?`)) return;
    delete currentComic[bucket][key];
    renderStep1BiblePanel();
  };

  async function saveStoryBibleToServer(silent = false) {
    if (!currentProjectId || !currentComic) return false;
    const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/bible`, {
      method: "POST",
      body: JSON.stringify({
        title: $("cmTitle")?.value.trim() || currentComic.title || "",
        visualStyle: $("cmVisualStyle")?.value.trim() || currentComic.visualStyle || "",
        characters: currentComic.characters || {},
        locations: currentComic.locations || {},
        props: currentComic.props || {}
      })
    });
    if (res.project) {
      currentComic = res.project.comic || currentComic;
      currentAssets = res.project.assets || currentAssets;
      currentEstimate = res.project.estimate || currentEstimate;
    }
    renderEstimateBadge();
    renderStep1BiblePanel();
    renderPagesEditor();
    if (!silent) toast("💾 Đã lưu Story Bible khóa cứng!", "ok");
    return true;
  }

  // --- Redo Single Chunk Modal ---
  function closeRedoChunkModal() {
    $("cmRedoChunkModal")?.classList.add("hidden");
    redoChunkContext = null;
  }
  window.__cmOpenRedoChunkModal = (chunkId) => {
    const chunks = currentComic?.scriptPlan?.chunks || [];
    const chunk = chunks.find((c) => String(c.chunkId || "") === String(chunkId || ""));
    if (!chunk) return toast("Không tìm thấy dữ liệu lô kịch bản này.", "err");
    redoChunkContext = { chunkId: chunk.chunkId, chunk };
    const pNum = chunk.part || 1;
    const sPg = String(chunk.startPage || 1).padStart(2, "0");
    const ePg = String(chunk.endPage || 1).padStart(2, "0");
    if ($("cmRedoChunkTitle")) {
      $("cmRedoChunkTitle").textContent = `↻ Viết lại Phần ${pNum} · Lô ${chunk.chunkIndexInPart || 1}/${chunk.chunksInPart || 1} (${pNum}-${sPg}..${pNum}-${ePg})`;
    }
    if ($("cmRedoChunkMeta")) {
      const parts = [`Trạng thái: ${chunk.status || "pending"}`, `${chunk.pageCount || 0} trang`];
      if (chunk.accountUsed) parts.push(`Engine: ${chunk.accountUsed}`);
      if (chunk.error) parts.push(`Lỗi gần nhất: ${chunk.error}`);
      $("cmRedoChunkMeta").textContent = parts.join(" · ");
    }
    if ($("cmRedoChunkSource")) {
      $("cmRedoChunkSource").textContent = chunk.sourceSlice || "(Không có đoạn nguyên tác lưu kèm)";
    }
    if ($("cmRedoChunkNote")) $("cmRedoChunkNote").value = chunk.redoNote || "";
    $("cmRedoChunkModal")?.classList.remove("hidden");
  };

  // --- AI Rewrite Single Page Modal & 1-Step Undo ---
  function closeRewritePageModal() {
    $("cmRewritePageModal")?.classList.add("hidden");
    rewritePageContext = null;
  }
  window.__cmOpenRewritePageModal = (pageId) => {
    if (!currentComic || !pageId) return;
    const pg = (currentComic.pages || []).find((p) => p.id === pageId);
    if (!pg) return toast("Không tìm thấy trang " + pageId, "err");
    rewritePageContext = { pageId };
    if ($("cmRewritePageTitle")) {
      $("cmRewritePageTitle").textContent = pageId === "cover"
        ? "✨ AI sửa Trang Bìa (cover)"
        : `✨ AI sửa Trang ${pageId} (${pg.layout || "1-2"})`;
    }
    if ($("cmRewritePageNote")) $("cmRewritePageNote").value = "";
    $("cmRewritePageModal")?.classList.remove("hidden");
  };
  window.__cmUndoRewritePage = async (pageId) => {
    const snap = pageUndoSnapshots.get(pageId);
    if (!snap || !currentComic?.pages) return;
    const idx = currentComic.pages.findIndex((p) => p.id === pageId);
    if (idx < 0) return;
    currentComic.pages[idx] = JSON.parse(JSON.stringify(snap));
    pageUndoSnapshots.delete(pageId);
    renderPagesEditor();
    try { await saveCurrentComic(true); } catch { /* ignore */ }
    toast(`↩ Đã hoàn tác Trang ${pageId} về bản trước khi AI sửa!`, "info");
  };

  function renderPartPills(container, allParts, activePart, onSelectFnName) {
    if (!container) return;
    const pills = [
      `<button type="button" class="tag-chip ${activePart === 0 ? "active" : ""}" onclick="window.${onSelectFnName}(0)">Tất cả (${allParts.length || 1})</button>`,
      ...allParts.map((p) => {
        const title = currentComic?.parts?.[String(p)]?.title;
        const lbl = title ? `Phần ${p}: ${title}` : `Phần ${p}`;
        return `<button type="button" class="tag-chip ${activePart === p ? "active" : ""}" onclick="window.${onSelectFnName}(${p})" title="${escHtml(lbl)}">Phần ${p}</button>`;
      })
    ];
    container.innerHTML = pills.join("");
  }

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

  // --- Navigation Steps (5 Steps) ---
  function setStep(stepNum) {
    const n = Math.max(1, Math.min(5, Number(stepNum) || 1));
    currentStep = n;
    if ($("cmStepBar")) {
      $("cmStepBar").querySelectorAll(".wizard-step").forEach((b) => {
        b.classList.toggle("active", Number(b.dataset.step) === n);
      });
    }
    for (let i = 1; i <= 5; i++) {
      const el = $(`cmStep${i}`);
      if (el) el.classList.toggle("hidden", i !== n);
    }
    if (n === 1) { renderPagesEditor(); validateCurrentComicScript(); }
    if (n === 2) renderSheetsGrid();
    if (n === 3) renderPagesGallery();
    if (n === 4) { renderProofList(); renderWebtoonReader(); }
    if (n === 5) { renderAnimationStudio(); loadAnimVoices(); loadAnimBgmTracks(); }
  }
  window.__cmSetStep = setStep;

  if ($("cmStepBar")) {
    $("cmStepBar").addEventListener("click", (e) => {
      const btn = e.target.closest(".wizard-step");
      if (btn) setStep(btn.dataset.step);
    });
  }

  function renderStyleHints(presetKey) {
    const box = $("cmStyleHintsRow");
    if (!box) return;
    const meta = STYLE_META[presetKey];
    if (!meta) {
      box.classList.add("hidden");
      box.innerHTML = "";
      return;
    }
    const curVal = $("cmVisualStyle")?.value || "";
    const chips = (meta.situations || []).map((s, idx) => {
      const active = curVal.includes(s.prompt) ? "active" : "";
      return `<button type="button" class="tag-chip ${active}" onclick="window.__cmToggleSituationKeyword('${escHtml(presetKey)}', ${idx})" title="${escHtml(s.prompt)}">+ ${escHtml(s.label)}</button>`;
    }).join("");
    box.innerHTML = `
      <div class="muted" style="font-size:11px;margin-bottom:${chips ? "6px" : "0"};">${escHtml(meta.note || "")}</div>
      ${chips ? `<div style="display:flex;flex-wrap:wrap;gap:6px;">${chips}</div>` : ""}`;
    box.classList.remove("hidden");
  }

  window.__cmToggleSituationKeyword = (presetKey, idx) => {
    const meta = STYLE_META[presetKey];
    const item = meta?.situations?.[idx];
    const input = $("cmVisualStyle");
    if (!item || !input) return;
    let val = input.value.trim();
    if (val.includes(item.prompt)) {
      val = val
        .replace(", " + item.prompt, "")
        .replace(item.prompt + ", ", "")
        .replace(item.prompt, "")
        .replace(/,\s*,/g, ",")
        .replace(/,\s*$/, "")
        .trim();
    } else {
      val = val ? `${val.replace(/[.,]\s*$/, "")}, ${item.prompt}` : item.prompt;
    }
    input.value = val;
    renderStyleHints(presetKey);
  };

  if ($("cmStylePreset")) {
    $("cmStylePreset").addEventListener("change", () => {
      const val = $("cmStylePreset").value;
      if (STYLE_PRESETS[val] && $("cmVisualStyle")) {
        $("cmVisualStyle").value = STYLE_PRESETS[val];
      }
      renderStyleHints(val);
    });
  }
  if ($("cmVisualStyle")) {
    $("cmVisualStyle").addEventListener("input", () => {
      if ($("cmStylePreset")) renderStyleHints($("cmStylePreset").value);
    });
  }

  if ($("btnCmToVault")) {
    $("btnCmToVault").addEventListener("click", () => {
      const nav = document.querySelector('.nav-item[data-tab="characters"]');
      if (nav) nav.click();
    });
  }

  // --- Selectors: Accounts, Proxies, Vault Characters, Google Flow/Veo ---
  let cachedMuseVideoAccs = [];
  let cachedGoogleAccs = { flow_profiles: [], gemini_keys: [] };

  function refreshAnimAccountSelector() {
    const provider = $("cmAnimVideoProvider")?.value || "muse";
    const isGoogle = provider === "google_flow" || provider === "google_veo";
    $("cmAnimGoogleModelWrap")?.classList.toggle("hidden", !isGoogle);
    $("cmAnimFallbackMuseWrap")?.classList.toggle("hidden", !isGoogle);
    $("cmAnimProxyWrap")?.classList.toggle("hidden", isGoogle);
    const lbl = $("cmAnimAccountLabel");
    if (lbl) {
      lbl.textContent = provider === "google_flow"
        ? "Profile Google Flow"
        : (provider === "google_veo" ? "Gemini Veo API Key" : "Tài khoản Video Muse");
    }
    const animAccSel = $("cmAnimAccountSelect");
    if (!animAccSel) return;
    const prev = animAccSel.value;
    if (provider === "google_flow") {
      const list = (cachedGoogleAccs.flow_profiles || []).filter((p) => p.enabled !== false);
      const ports = list.map((p) => p.cdp_port || 9322).join(", ");
      const autoLbl = list.length
        ? `Tự động (${list.length} Profile Flow · Port ${ports} · Không proxy)`
        : "⚠ Chưa có Google Flow Profile (vào Tài khoản & Proxy)";
      animAccSel.innerHTML = `<option value="">${escHtml(autoLbl)}</option>` +
        list.map((p) => `<option value="${escHtml(p.id)}">${escHtml(p.label || p.id)} · Port ${escHtml(String(p.cdp_port || 9322))} · Không proxy (${escHtml(p.status || "idle")})</option>`).join("");
    } else if (provider === "google_veo") {
      const list = (cachedGoogleAccs.gemini_keys || []).filter((k) => k.enabled !== false);
      const autoLbl = list.length
        ? `Tự động (${list.length} Gemini Key rảnh song song)`
        : "⚠ Chưa có Gemini API Key (vào Tài khoản & Proxy)";
      animAccSel.innerHTML = `<option value="">${escHtml(autoLbl)}</option>` +
        list.map((k) => `<option value="${escHtml(k.id)}">${escHtml(k.label || k.id)} (${escHtml(k.status || "idle")})</option>`).join("");
    } else {
      const vidAccs = cachedMuseVideoAccs;
      const autoLbl = vidAccs.length
        ? `Tự động (${vidAccs.length} TK Video rảnh song song)`
        : "⚠ Chưa có TK bật Video (vào Tài khoản & Proxy)";
      animAccSel.innerHTML = `<option value="">${escHtml(autoLbl)}</option>` +
        vidAccs.map((a) => `<option value="${escHtml(a.id)}">${escHtml(a.label || a.id)} (${escHtml(a.status || "unknown")})</option>`).join("");
    }
    if ([...animAccSel.options].some((o) => o.value === prev)) animAccSel.value = prev;
  }

  async function loadAccountAndProxySelectors() {
    try {
      const [accData, prxData, googleData] = await Promise.all([
        apiJson("/api/admin/accounts").catch(() => ({ accounts: [] })),
        apiJson("/api/admin/proxies").catch(() => ({ proxies: [] })),
        apiJson("/api/google/accounts").catch(() => ({ flow_profiles: [], gemini_keys: [] }))
      ]);
      cachedGoogleAccs = googleData || { flow_profiles: [], gemini_keys: [] };
      const dualBadge = $("cmDualEngineBadge");
      if (dualBadge) {
        const activeGKeys = (cachedGoogleAccs.gemini_keys || []).filter((k) => k.enabled !== false).length;
        if (activeGKeys > 0) {
          dualBadge.textContent = `⚡ Gemini (${activeGKeys}) → Muse`;
          dualBadge.className = "badge badge-ok";
        } else {
          dualBadge.textContent = "🧠 Muse Chat";
          dualBadge.title = "Thêm Gemini Key ở Tài khoản & Proxy để kích hoạt Dual-Engine Gemini → Muse";
          dualBadge.className = "badge badge-ghost";
        }
      }
      const accSel = $("cmAccountSelect");
      const accs = (accData.accounts || []).filter((a) => a.enabled);
      if (accSel) {
        const prev = accSel.value;
        accSel.innerHTML = `<option value="">Tự động (tất cả TK rảnh chạy song song)</option>` +
          accs.map((a) => `<option value="${escHtml(a.id)}">${escHtml(a.label || a.id)} (${escHtml(a.status || "unknown")})</option>`).join("");
        if ([...accSel.options].some((o) => o.value === prev)) accSel.value = prev;
      }
      cachedMuseVideoAccs = accs.filter((a) => !Array.isArray(a.supported_models) || !a.supported_models.length
        || a.supported_models.some((m) => String(m).toLowerCase() === "video"));
      refreshAnimAccountSelector();
      const list = (prxData.proxies || [])
        .filter((p) => p.enabled !== false)
        .slice()
        .sort((a, b) => (a.latency_ms || 99999) - (b.latency_ms || 99999));
      const prxHtml = `<option value="">Tự động (rảnh + nhanh nhất)</option>` +
        list.map((p) => {
          const st = p.status === "alive" ? `✓ ${p.latency_ms || 0}ms` : (p.status || "chưa ktra");
          return `<option value="${escHtml(p.id)}">${escHtml(p.proxy_masked || p.id)} (${st})</option>`;
        }).join("");
      ["cmProxySelect", "cmAnimProxySelect"].forEach((id) => {
        const sel = $(id);
        if (!sel) return;
        const prev = sel.value;
        sel.innerHTML = prxHtml;
        if ([...sel.options].some((o) => o.value === prev)) sel.value = prev;
      });
    } catch {
      // ignore
    }
  }

  async function loadVaultPicker() {
    const box = $("cmVaultPicker");
    try {
      const data = await apiJson("/api/characters");
      const chars = data.characters || [];
      cachedVaultChars = chars;
      if (!box) return;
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
      if (box) box.innerHTML = `<span class="muted" style="font-size:12px;">Chưa tải được Kho Nhân Vật.</span>`;
    }
  }

  window.__cmToggleVaultTag = (tag) => {
    if (selectedVaultTags.has(tag)) selectedVaultTags.delete(tag);
    else selectedVaultTags.add(tag);
    loadVaultPicker();
    updateStep1CtaAndAdvSummary();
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
      const prevPid = currentProjectId;
      const data = await apiJson(`/api/comic/projects/${encodeURIComponent(projectId)}`);
      currentProjectId = data.projectId || projectId;
      if (prevPid !== currentProjectId) {
        activeStep1Part = 0;
        activeStep3Part = 0;
        activeStep4Part = 0;
        activeStep5Part = 0;
      }
      currentComic = data.comic || null;
      currentAssets = data.assets || {};
      currentEstimate = data.estimate || null;
      currentProof = data.proof || null;
      currentAnimation = data.animation || null;
      activeJob = data.activeJob || null;
      if (prevPid !== currentProjectId && activeJob?.id && !["queued", "running"].includes(activeJob.status)) {
        notifiedFinishedJobs.add(activeJob.id);
      }

      if ($("cmProjectSelect")) {
        $("cmProjectSelect").value = currentProjectId;
        const opt = $("cmProjectSelect").selectedOptions?.[0];
        if (opt && currentEstimate) {
          opt.textContent = `${currentComic?.title || currentProjectId} (${currentEstimate.pagesDone || 0}/${currentEstimate.pagesTotal || 0} trang)`;
        }
      }
      if ($("btnCmDeleteProject")) $("btnCmDeleteProject").classList.remove("hidden");
      if ($("btnCmContinuePart")) $("btnCmContinuePart").classList.remove("hidden");
      if ($("btnCmGoStep2")) $("btnCmGoStep2").classList.remove("hidden");
      if ($("btnCmAddBlankPage")) $("btnCmAddBlankPage").classList.remove("hidden");

      populateFormFromComic();
      renderEstimateBadge();
      renderPagesEditor();
      if (currentStep === 2) renderSheetsGrid();
      if (currentStep === 3) renderPagesGallery();
      if (currentStep === 4) { renderProofList(); renderWebtoonReader(); }
      if (currentStep === 5) renderAnimationStudio();
      renderJobStatus();
      if (activeJob && ["queued", "running"].includes(activeJob.status) && !jobWatchTimer) {
        startJobWatcher();
      }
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
    currentAnimation = null;
    activeJob = null;
    activeStep1Part = 0;
    activeStep3Part = 0;
    activeStep4Part = 0;
    activeStep5Part = 0;
    detectedChapters = [];
    selectedChapterIndices.clear();
    fidelityTouchedByUser = false;
    uploadedStoryFileName = "";
    lastScriptDoneCount = -1;
    biblePanelExpanded = true;
    autoSwitchedBibleKey = "";
    pageUndoSnapshots.clear();
    setStep1WorkspaceTab("pages");
    if ($("btnCmDeleteProject")) $("btnCmDeleteProject").classList.add("hidden");
    if ($("btnCmContinuePart")) $("btnCmContinuePart").classList.add("hidden");
    if ($("btnCmGoStep2")) $("btnCmGoStep2").classList.add("hidden");
    if ($("btnCmAddBlankPage")) $("btnCmAddBlankPage").classList.add("hidden");
    if ($("cmStep1PartBar")) $("cmStep1PartBar").classList.add("hidden");
    if ($("cmStep1LiveStrip")) $("cmStep1LiveStrip").classList.add("hidden");
    if ($("cmScriptAlerts")) { $("cmScriptAlerts").innerHTML = ""; $("cmScriptAlerts").classList.add("hidden"); }
    if ($("cmTitle")) $("cmTitle").value = "";
    if ($("cmStoryInput")) $("cmStoryInput").value = "";
    if ($("cmFidelityMode")) $("cmFidelityMode").value = "faithful";
    if ($("cmTextlessPages")) $("cmTextlessPages").checked = false;
    if ($("cmUploadedFileBadge")) { $("cmUploadedFileBadge").textContent = ""; $("cmUploadedFileBadge").classList.add("hidden"); }
    if ($("cmChapterPickerBox")) $("cmChapterPickerBox").classList.add("hidden");
    if ($("cmChapterList")) $("cmChapterList").innerHTML = "";
    if ($("cmScriptJobBox")) $("cmScriptJobBox").classList.add("hidden");
    if ($("cmWsPagesCount")) $("cmWsPagesCount").textContent = "0";
    if ($("cmWsBibleCount")) $("cmWsBibleCount").textContent = "0";
    if ($("cmWsChunksCount")) $("cmWsChunksCount").textContent = "0";
    if ($("cmWsBibleDot")) $("cmWsBibleDot").classList.add("hidden");
    if ($("cmWsAlertsDot")) $("cmWsAlertsDot").classList.add("hidden");
    if ($("cmBeatsBox")) { $("cmBeatsBox").innerHTML = ""; $("cmBeatsBox").classList.add("hidden"); }
    if ($("cmScriptSummary")) $("cmScriptSummary").textContent = "Chưa có kịch bản — nhập ý tưởng bên trái để AI chia trang & bóng thoại";
    if ($("cmPagesEditor")) {
      $("cmPagesEditor").innerHTML = `<div class="empty-state">Kịch bản chia theo chuẩn <code>comic-skill</code>: mỗi khung thoại ≤ 12 chữ đọc rõ trên điện thoại, tự chọn layout (<code>1-2</code>, <code>2x2</code>, <code>1-2-big</code>, <code>splash</code>...) sẽ hiện ở đây để bạn duyệt và sửa trực tiếp.</div>`;
    }
    updateStoryInputStats();
    renderEstimateBadge();
    renderSheetsGrid();
    renderPagesGallery();
    renderProofList();
    renderAnimationStudio();
    renderJobStatus();
  }

  function populateFormFromComic() {
    if (!currentComic) return;
    if ($("cmTitle")) $("cmTitle").value = currentComic.title || "";
    if ($("cmVisualStyle") && currentComic.visualStyle) $("cmVisualStyle").value = currentComic.visualStyle;
    if ($("cmStylePreset") && currentComic.visualStyle) {
      const vs = currentComic.visualStyle.trim();
      const matchedEntry = Object.entries(STYLE_PRESETS).find(([, p]) => vs.startsWith(p.replace(/[.]\s*$/, "")));
      $("cmStylePreset").value = matchedEntry ? matchedEntry[0] : "custom";
      renderStyleHints($("cmStylePreset").value);
    }
    if ($("cmAspectRatio") && currentComic.aspectRatio) $("cmAspectRatio").value = currentComic.aspectRatio;
    if ($("cmLanguage") && currentComic.language) $("cmLanguage").value = currentComic.language;
    if ($("cmTextlessPages")) $("cmTextlessPages").checked = !!currentComic.textlessPages;
    if ($("cmStoryInput") && currentComic.storyInput) $("cmStoryInput").value = currentComic.storyInput;
    if ($("cmFidelityMode") && currentComic.fidelity) {
      $("cmFidelityMode").value = currentComic.fidelity;
      fidelityTouchedByUser = true;
    } else {
      fidelityTouchedByUser = false;
    }
    detectedChapters = [];
    selectedChapterIndices.clear();
    if ($("cmChapterPickerBox")) $("cmChapterPickerBox").classList.add("hidden");
    updateStoryInputStats();
    renderStep1ScriptJobBanner();
  }

  function renderEstimateBadge() {
    const b = $("cmEstimateBadge");
    if (b) {
      if (!currentEstimate) {
        b.textContent = "Chưa có kịch bản";
      } else {
        const e = currentEstimate;
        b.textContent = `Sheet: ${e.sheetsDone}/${e.sheetsTotal} · Trang: ${e.pagesDone}/${e.pagesTotal} · Dự toán: ~${e.budgetEstimate} ảnh`;
      }
    }
    renderStepBadges();
  }

  function renderStepBadges() {
    const b1 = $("cmStepBadge1");
    const b2 = $("cmStepBadge2");
    const b3 = $("cmStepBadge3");
    const b4 = $("cmStepBadge4");
    const pagesCount = Array.isArray(currentComic?.pages) ? currentComic.pages.length : 0;
    const est = currentEstimate || {};
    if (b1) b1.textContent = pagesCount ? `${pagesCount} tr` : "0 tr";
    if (b2) b2.textContent = `${est.sheetsDone || 0}/${est.sheetsTotal || 0}`;
    if (b3) b3.textContent = `${est.pagesDone || 0}/${est.pagesTotal || 0}`;
    if (b4) {
      const pp = currentProof?.pages || {};
      const pKeys = Object.keys(pp);
      let ocrErrs = 0;
      pKeys.forEach((k) => {
        if (pp[k]?.ocrOk === false) ocrErrs++;
      });
      b4.textContent = ocrErrs > 0 ? `! ${ocrErrs} lỗi` : (pKeys.length ? `${pKeys.length} proof` : "Xuất");
      b4.className = `badge comic-step-badge ${ocrErrs > 0 ? "badge-err" : "badge-ghost"}`;
    }
    const b5 = $("cmStepBadge5");
    if (b5) {
      const animScenes = Array.isArray(currentAnimation?.scenes) ? currentAnimation.scenes : [];
      const doneClips = animScenes.filter((s) => s.status === "done" && s.videoUrl).length;
      const failClips = animScenes.filter((s) => s.status === "failed").length;
      b5.textContent = animScenes.length ? `${doneClips}/${animScenes.length}` : "0/0";
      b5.className = `badge comic-step-badge ${failClips > 0 ? "badge-err" : (doneClips > 0 && doneClips === animScenes.length ? "badge-ok" : "badge-ghost")}`;
    }
  }

  function getKnownSheetKeys() {
    const out = [];
    const seen = new Set();
    const add = (key, label) => {
      if (!key || seen.has(key)) return;
      seen.add(key);
      out.push({ key, label: label || key });
    };
    if (!currentComic) return out;
    Object.entries(currentComic.characters || {}).forEach(([ck, ch]) => {
      const looks = ch?.looks || {};
      const lookKeys = Object.keys(looks);
      if (lookKeys.length) {
        lookKeys.forEach((lk) => add(`${ck}@${lk}`, `${ch?.name || ck}@${lk}`));
      } else {
        add(ck, ch?.name || ck);
      }
    });
    Object.entries(currentComic.locations || {}).forEach(([lk, loc]) => add(lk, loc?.name || lk));
    Object.entries(currentComic.props || {}).forEach(([pk, prop]) => add(pk, prop?.name || pk));
    return out;
  }

  function isRefResolvedInComic(refKey, knownSet) {
    if (!refKey) return false;
    if (knownSet.has(refKey)) return true;
    const base = String(refKey).split("@")[0];
    return !!(base && currentComic?.characters?.[base]);
  }

  function countWords(text) {
    return String(text || "").trim().split(/\s+/).filter(Boolean).length;
  }

  function validateCurrentComicScript() {
    const box = $("cmScriptAlerts");
    if (!box) return [];
    if (!currentComic || !Array.isArray(currentComic.pages) || !currentComic.pages.length) {
      box.innerHTML = "";
      box.classList.add("hidden");
      return [];
    }
    const knownKeys = getKnownSheetKeys().map((x) => x.key);
    const knownSet = new Set(knownKeys);
    const alerts = [];

    currentComic.pages.forEach((pg, idx) => {
      const pid = pg.id || `#${idx + 1}`;
      const refs = Array.isArray(pg.refs) ? pg.refs : [];
      if (pg.id === "cover") {
        refs.forEach((r) => {
          if (!isRefResolvedInComic(r, knownSet)) {
            alerts.push({ idx, pid, level: "err", msg: `Bìa: ref '${r}' chưa có trong Sheet Bước 2` });
          }
        });
        return;
      }
      if (!refs.length) {
        alerts.push({ idx, pid, level: "warn", msg: `Trang ${pid}: chưa gắn nhân vật/bối cảnh (refs trống)` });
      } else {
        refs.forEach((r) => {
          if (!isRefResolvedInComic(r, knownSet)) {
            alerts.push({ idx, pid, level: "err", msg: `Trang ${pid}: ref '${r}' chưa có trong Sheet Bước 2` });
          }
        });
      }
      const layout = pg.layout || "1-2";
      const panels = Array.isArray(pg.panels) ? pg.panels : [];
      const expectedCount = LAYOUT_PANEL_COUNT[layout] || 0;
      if (expectedCount && panels.length !== expectedCount) {
        alerts.push({ idx, pid, level: "warn", msg: `Trang ${pid}: layout ${layout} cần ${expectedCount} khung (đang có ${panels.length})` });
      }
      panels.forEach((txt, pIdx) => {
        const matches = [...String(txt || "").matchAll(/["“]([^"”]+)["”]/g)];
        for (const m of matches) {
          const wc = countWords(m[1]);
          if (wc > 12) {
            alerts.push({
              idx,
              pid,
              level: "warn",
              msg: `Trang ${pid} khung ${pIdx + 1}: lời thoại ${wc} từ (> 12 từ dễ vỡ bóng chữ)`
            });
            break;
          }
        }
      });
    });

    if (!alerts.length) {
      box.innerHTML = "";
      box.classList.add("hidden");
      const failedChunks = (currentComic?.scriptPlan?.chunks || []).filter((c) => c?.status === "failed").length;
      if ($("cmWsAlertsDot")) $("cmWsAlertsDot").classList.toggle("hidden", failedChunks === 0);
      return alerts;
    }
    box.classList.remove("hidden");
    if ($("cmWsAlertsDot")) $("cmWsAlertsDot").classList.remove("hidden");
    if ($("cmWsChunksEmpty")) $("cmWsChunksEmpty").classList.add("hidden");
    const visible = alerts.slice(0, 10);
    box.innerHTML = `
      <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;">
        <strong>⚠️ Kiểm tra kịch bản phát hiện ${alerts.length} lưu ý:</strong>
        ${alerts.length > visible.length ? `<span class="muted">Hiện ${visible.length}/${alerts.length}</span>` : ""}
      </div>
      ${visible.map((a) => `
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;">
          <span style="color:${a.level === "err" ? "#fda4af" : "#fde047"};">• ${escHtml(a.msg)}</span>
          <button type="button" class="btn btn-ghost btn-xs" onclick="window.__cmJumpToPage(${a.idx})">Tới trang ↗</button>
        </div>
      `).join("")}`;
    return alerts;
  }

  window.__cmJumpToPage = (idx) => {
    const row = $("cmPagesEditor")?.querySelector(`.comic-page-row[data-page-idx="${idx}"]`);
    if (row) {
      row.scrollIntoView({ behavior: "smooth", block: "center" });
      row.style.outline = "2px solid var(--accent)";
      setTimeout(() => { row.style.outline = ""; }, 1600);
    }
  };

  function renumberPartPages() {
    if (!currentComic || !Array.isArray(currentComic.pages)) return;
    const counters = new Map();
    const oldToNew = new Map();
    const oldAnchor = currentComic.anchor || "1-01";
    currentComic.pages.forEach((pg) => {
      if (pg.id === "cover") return;
      const pNum = Math.max(1, Number(pg.part || 1));
      const nextNum = (counters.get(pNum) || 0) + 1;
      counters.set(pNum, nextNum);
      const newId = `${pNum}-${String(nextNum).padStart(2, "0")}`;
      if (pg.id && pg.id !== newId) oldToNew.set(pg.id, newId);
      pg.id = newId;
    });
    if (oldToNew.has(oldAnchor)) {
      currentComic.anchor = oldToNew.get(oldAnchor);
    }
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

  // --- Step 1 Actions: Generate Script (Async 2-Stage Chunked Job) & Inline Edit ---
  async function triggerGenerateScript(mode, overrideStoryInput = "") {
    const title = $("cmTitle")?.value.trim() || "Truyện tranh mới";
    let storyInput = overrideStoryInput || $("cmStoryInput")?.value.trim() || "";
    if (mode === "continue_part" && currentComic && storyInput === (currentComic.storyInput || "").trim()) {
      const nextHint = prompt("Nhập diễn biến tiếp theo cho Phần mới (bỏ trống để hủy):");
      if (!nextHint || !nextHint.trim()) return false;
      storyInput = nextHint.trim();
    }
    const chosenChapters = (mode !== "continue_part" && detectedChapters.length > 0 && selectedChapterIndices.size > 0)
      ? detectedChapters
          .filter((_, idx) => selectedChapterIndices.has(idx))
          .map((ch) => ({ title: ch.title || "", content: ch.content || "" }))
      : [];
    if (!storyInput && !chosenChapters.length) {
      toast("Vui lòng nhập ý tưởng, dán chương truyện hoặc tải file .txt/.md/.docx trước.", "err");
      return false;
    }
    if (mode !== "continue_part" && detectedChapters.length > 0 && selectedChapterIndices.size === 0) {
      toast("Bạn đã bỏ chọn hết chương — hãy tick ít nhất 1 chương hoặc đóng bảng tách chương.", "err");
      return false;
    }
    const btn = mode === "continue_part" ? $("btnCmContinuePart") : $("btnCmGenerateScript");
    const prevTxt = btn ? btn.textContent : "";
    if (btn) { btn.disabled = true; btn.textContent = "⏳ Đang khởi chạy kịch bản..."; }
    try {
      const presetKey = $("cmStylePreset")?.value || "";
      const styleSituations = STYLE_META[presetKey]?.situations || [];
      const pagesRaw = $("cmPagesPerPart")?.value || "auto";
      const payload = {
        mode,
        projectId: mode === "continue_part" ? currentProjectId : "",
        title,
        storyInput,
        visualStyle: $("cmVisualStyle")?.value.trim() || "",
        styleSituations,
        language: $("cmLanguage")?.value || "Vietnamese",
        aspectRatio: $("cmAspectRatio")?.value || "9:16",
        partCount: Number($("cmPartCount")?.value || 1),
        pagesPerPart: pagesRaw === "auto" ? "auto" : Number(pagesRaw || 8),
        fidelity: $("cmFidelityMode")?.value || "faithful",
        pauseAfterBible: mode === "continue_part" ? false : !!$("cmPauseAfterBible")?.checked,
        chapterMode: $("cmChapterSplitMode")?.value || "per_part",
        selectedChapters: chosenChapters,
        selectedVaultTags: [...selectedVaultTags],
        account_id: $("cmAccountSelect")?.value || "",
        proxy_id: $("cmProxySelect")?.value || ""
      };
      const res = await apiJson("/api/comic/script-job", {
        method: "POST",
        body: JSON.stringify(payload)
      });
      const pid = res.projectId || "";
      lastScriptDoneCount = -1;
      toast("🚀 Đã khởi chạy sinh kịch bản chia lô (Bible → từng lô ≤ 6 trang)!", "ok");
      if (pid) {
        await loadComicProjects(pid);
        if (res.job) {
          activeJob = res.job;
          renderJobStatus();
          renderStep1ScriptJobBanner();
          if (["queued", "running"].includes(activeJob.status)) startJobWatcher();
        }
      }
      return true;
    } catch (err) {
      toast("Lỗi lên kịch bản: " + err.message, "err");
      return false;
    } finally {
      if (btn) { btn.disabled = false; btn.textContent = prevTxt; }
    }
  }

  // Step 1 Long-Story File Upload, Drag-Drop, Segmented Fidelity, 3-Tab Workspace & Live Stats
  if ($("cmFidelitySeg") && $("cmFidelityMode")) {
    $("cmFidelitySeg").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-fidelity]");
      if (!btn) return;
      const val = btn.dataset.fidelity || "faithful";
      $("cmFidelityMode").value = val;
      $("cmFidelityMode").dispatchEvent(new Event("change"));
    });
  }
  if ($("cmFidelityMode")) {
    $("cmFidelityMode").addEventListener("change", () => {
      fidelityTouchedByUser = true;
      syncFidelitySegUi();
      updateStep1CtaAndAdvSummary();
      const hintEl = $("cmFidelityAutoHint");
      if (hintEl) {
        hintEl.textContent = $("cmFidelityMode").value === "faithful"
          ? "🎯 Đã chọn: Bám sát 100%"
          : "✨ Đã chọn: Sáng tạo";
        hintEl.className = $("cmFidelityMode").value === "faithful" ? "badge badge-ok" : "badge badge-ghost";
      }
    });
  }
  if ($("cmStep1WsTabs")) {
    $("cmStep1WsTabs").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-ws-tab]");
      if (!btn) return;
      setStep1WorkspaceTab(btn.dataset.wsTab || "pages");
    });
  }
  if ($("btnCmLiveStripOpenChunks")) {
    $("btnCmLiveStripOpenChunks").addEventListener("click", () => setStep1WorkspaceTab("chunks"));
  }
  if ($("btnCmLiveStripResume")) {
    $("btnCmLiveStripResume").addEventListener("click", () => $("btnCmResumeScript")?.click());
  }
  if ($("btnCmLiveStripCancel")) {
    $("btnCmLiveStripCancel").addEventListener("click", () => $("btnCmCancelScriptJob")?.click());
  }
  ["cmPagesPerPart", "cmPartCount", "cmPauseAfterBible", "cmLanguage", "cmAccountSelect", "cmProxySelect", "cmChapterSplitMode"].forEach((id) => {
    $(id)?.addEventListener("change", () => updateStep1CtaAndAdvSummary());
  });
  if ($("cmStoryDropzone")) {
    const dz = $("cmStoryDropzone");
    const stopEv = (e) => { e.preventDefault(); e.stopPropagation(); };
    ["dragenter", "dragover"].forEach((ev) => {
      dz.addEventListener(ev, (e) => {
        stopEv(e);
        dz.classList.add("is-dragover");
      });
    });
    ["dragleave", "dragend"].forEach((ev) => {
      dz.addEventListener(ev, (e) => {
        stopEv(e);
        if (!dz.contains(e.relatedTarget)) dz.classList.remove("is-dragover");
      });
    });
    dz.addEventListener("drop", async (e) => {
      stopEv(e);
      dz.classList.remove("is-dragover");
      const file = e.dataTransfer?.files?.[0];
      if (!file) return;
      try {
        await uploadStoryFileToTarget(file, "main");
      } catch (err) {
        toast("Lỗi đọc file kéo-thả: " + err.message, "err");
      }
    });
  }
  let storyInputChapterDebounce = null;
  if ($("cmStoryInput")) {
    $("cmStoryInput").addEventListener("input", () => {
      updateStoryInputStats();
      const val = $("cmStoryInput").value || "";
      if (storyInputChapterDebounce) clearTimeout(storyInputChapterDebounce);
      if (/(?:^|\n)\s*(?:#{1,3}\s*)?(?:chương|chuong|chapter|hồi|hoi|phần|phan|tập|tap|quyển|quyen)\s*\d+/i.test(val)) {
        storyInputChapterDebounce = setTimeout(() => {
          detectChaptersFromText(val, false).catch(() => {});
        }, 650);
      } else if (detectedChapters.length > 0 && !val.trim()) {
        detectedChapters = [];
        selectedChapterIndices.clear();
        renderChapterPicker();
      }
    });
    updateStoryInputStats();
  }
  if ($("btnCmUploadStoryFile") && $("cmStoryFileInput")) {
    $("btnCmUploadStoryFile").addEventListener("click", () => $("cmStoryFileInput").click());
    $("cmStoryFileInput").addEventListener("change", async (e) => {
      const file = e.target.files?.[0];
      if (!file) return;
      const btn = $("btnCmUploadStoryFile");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang đọc file...";
      try {
        await uploadStoryFileToTarget(file, "main");
      } catch (err) {
        toast("Lỗi đọc file truyện: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
        e.target.value = "";
      }
    });
  }
  if ($("btnCmDetectChapters")) {
    $("btnCmDetectChapters").addEventListener("click", async () => {
      const btn = $("btnCmDetectChapters");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang tách...";
      try {
        await detectChaptersFromText($("cmStoryInput")?.value || "", true);
      } catch (err) {
        toast("Lỗi tách chương: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }
  if ($("cmChapterSplitMode")) {
    $("cmChapterSplitMode").addEventListener("change", () => renderChapterPicker());
  }
  if ($("btnCmChSelectAll")) {
    $("btnCmChSelectAll").addEventListener("click", () => {
      selectedChapterIndices = new Set(detectedChapters.map((_, i) => i));
      renderChapterPicker();
    });
  }
  if ($("btnCmChClearAll")) {
    $("btnCmChClearAll").addEventListener("click", () => {
      selectedChapterIndices.clear();
      renderChapterPicker();
    });
  }
  if ($("btnCmChDismiss")) {
    $("btnCmChDismiss").addEventListener("click", () => {
      detectedChapters = [];
      selectedChapterIndices.clear();
      renderChapterPicker();
    });
  }
  if ($("btnCmResumeScript")) {
    $("btnCmResumeScript").addEventListener("click", async () => {
      if (!currentProjectId) return;
      const btn = $("btnCmResumeScript");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang nối tiếp...";
      try {
        if (currentComic?.scriptPlan?.status === "awaiting_bible") {
          await saveStoryBibleToServer(true);
        }
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/script-resume`, {
          method: "POST",
          body: JSON.stringify({
            approveBible: true,
            account_id: $("cmAccountSelect")?.value || "",
            proxy_id: $("cmProxySelect")?.value || ""
          })
        });
        if (res.alreadyComplete) {
          toast("Toàn bộ các lô kịch bản đã hoàn tất rồi!", "ok");
          await openComicProject(currentProjectId);
        } else if (res.job) {
          activeJob = res.job;
          lastScriptDoneCount = -1;
          renderJobStatus();
          renderStep1ScriptJobBanner();
          startJobWatcher();
          toast("▶ Đã chạy tiếp các lô kịch bản!", "ok");
        }
      } catch (err) {
        toast("Lỗi viết tiếp kịch bản: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }
  if ($("btnCmToggleBible")) {
    $("btnCmToggleBible").addEventListener("click", () => {
      biblePanelExpanded = !biblePanelExpanded;
      renderStep1BiblePanel();
    });
  }
  if ($("cmBibleTabs")) {
    $("cmBibleTabs").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-bible-tab]");
      if (!btn) return;
      activeBibleTab = btn.dataset.bibleTab || "characters";
      renderStep1BiblePanel();
    });
  }
  if ($("btnCmAddBibleItem")) {
    $("btnCmAddBibleItem").addEventListener("click", () => {
      if (!currentComic) return;
      const label = activeBibleTab === "characters" ? "nhân vật" : (activeBibleTab === "locations" ? "bối cảnh" : "đạo cụ");
      const name = prompt(`Nhập tên ${label} mới:`);
      if (!name || !name.trim()) return;
      const slug = foldViSlug(name) || `${activeBibleTab.slice(0, 3)}_${Date.now().toString().slice(-3)}`;
      currentComic[activeBibleTab] = currentComic[activeBibleTab] || {};
      if (currentComic[activeBibleTab][slug]) return toast(`Mã "${slug}" đã tồn tại.`, "info");
      if (activeBibleTab === "characters") {
        currentComic.characters[slug] = {
          name: name.trim(),
          appearance: "",
          looks: { day: "OUTFIT: " }
        };
      } else {
        currentComic[activeBibleTab][slug] = {
          name: name.trim(),
          description: ""
        };
      }
      biblePanelExpanded = true;
      renderStep1BiblePanel();
    });
  }
  if ($("btnCmSaveBible")) {
    $("btnCmSaveBible").addEventListener("click", async () => {
      const btn = $("btnCmSaveBible");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang lưu...";
      try {
        await saveStoryBibleToServer(false);
      } catch (err) {
        toast("Lỗi lưu Story Bible: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }
  if ($("btnCmApproveBible")) {
    $("btnCmApproveBible").addEventListener("click", async () => {
      if (!currentProjectId) return;
      const btn = $("btnCmApproveBible");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang xác nhận...";
      try {
        await saveStoryBibleToServer(true);
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/script-resume`, {
          method: "POST",
          body: JSON.stringify({
            approveBible: true,
            account_id: $("cmAccountSelect")?.value || "",
            proxy_id: $("cmProxySelect")?.value || ""
          })
        });
        if (res.job) {
          activeJob = res.job;
          lastScriptDoneCount = -1;
          renderJobStatus();
          renderStep1ScriptJobBanner();
          startJobWatcher();
          toast("▶ Đã khóa Story Bible và bắt đầu viết toàn bộ các lô trang!", "ok");
        } else if (res.alreadyComplete) {
          await openComicProject(currentProjectId);
        }
      } catch (err) {
        toast("Lỗi xác nhận Bible: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }

  // Redo Chunk Modal Listeners
  if ($("closeCmRedoChunk")) $("closeCmRedoChunk").addEventListener("click", closeRedoChunkModal);
  if ($("cancelCmRedoChunk")) $("cancelCmRedoChunk").addEventListener("click", closeRedoChunkModal);
  if ($("cmRedoChunkModal")) {
    $("cmRedoChunkModal").addEventListener("click", (e) => {
      if (e.target === $("cmRedoChunkModal")) closeRedoChunkModal();
    });
  }
  if ($("cmRedoChunkChips")) {
    $("cmRedoChunkChips").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-chip]");
      if (!btn || !$("cmRedoChunkNote")) return;
      const cur = $("cmRedoChunkNote").value.trim();
      const add = btn.dataset.chip || "";
      $("cmRedoChunkNote").value = cur ? `${cur}\n- ${add}` : add;
    });
  }
  if ($("btnCmRedoChunkSubmit")) {
    $("btnCmRedoChunkSubmit").addEventListener("click", async () => {
      if (!currentProjectId || !redoChunkContext?.chunkId) return;
      const btn = $("btnCmRedoChunkSubmit");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang chạy lại lô...";
      try {
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/script-redo-chunk`, {
          method: "POST",
          body: JSON.stringify({
            chunkId: redoChunkContext.chunkId,
            note: $("cmRedoChunkNote")?.value.trim() || "",
            account_id: $("cmAccountSelect")?.value || "",
            proxy_id: $("cmProxySelect")?.value || ""
          })
        });
        closeRedoChunkModal();
        if (res.job) {
          activeJob = res.job;
          lastScriptDoneCount = -1;
          renderJobStatus();
          renderStep1ScriptJobBanner();
          startJobWatcher();
          toast("↻ Đang viết lại lô kịch bản đã chọn (không ảnh hưởng các lô khác)!", "ok");
        }
      } catch (err) {
        toast("Lỗi viết lại lô: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }

  // AI Rewrite Single Page Modal Listeners
  if ($("closeCmRewritePage")) $("closeCmRewritePage").addEventListener("click", closeRewritePageModal);
  if ($("cancelCmRewritePage")) $("cancelCmRewritePage").addEventListener("click", closeRewritePageModal);
  if ($("cmRewritePageModal")) {
    $("cmRewritePageModal").addEventListener("click", (e) => {
      if (e.target === $("cmRewritePageModal")) closeRewritePageModal();
    });
  }
  if ($("cmRewritePageChips")) {
    $("cmRewritePageChips").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-chip]");
      if (!btn || !$("cmRewritePageNote")) return;
      const cur = $("cmRewritePageNote").value.trim();
      const add = btn.dataset.chip || "";
      $("cmRewritePageNote").value = cur ? `${cur}\n- ${add}` : add;
    });
  }
  if ($("btnCmRewritePageSubmit")) {
    $("btnCmRewritePageSubmit").addEventListener("click", async () => {
      if (!currentProjectId || !rewritePageContext?.pageId) return;
      const pageId = rewritePageContext.pageId;
      const btn = $("btnCmRewritePageSubmit");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ AI đang viết lại trang...";
      try {
        await saveCurrentComic(true);
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/script-rewrite-page`, {
          method: "POST",
          body: JSON.stringify({
            pageId,
            instruction: $("cmRewritePageNote")?.value.trim() || "",
            account_id: $("cmAccountSelect")?.value || "",
            proxy_id: $("cmProxySelect")?.value || ""
          })
        });
        if (res.previousPage) pageUndoSnapshots.set(pageId, res.previousPage);
        if (res.project) {
          currentComic = res.project.comic || currentComic;
          currentEstimate = res.project.estimate || currentEstimate;
        }
        closeRewritePageModal();
        renderEstimateBadge();
        renderPagesEditor();
        toast(`✨ Đã AI sửa xong Trang ${pageId} (${res.engineUsed || "AI"})! Bấm '↩ Hoàn tác' nếu muốn quay lại.`, "ok");
      } catch (err) {
        toast("Lỗi AI sửa trang: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }
  if ($("btnCmCancelScriptJob")) {
    $("btnCmCancelScriptJob").addEventListener("click", async () => {
      if (!activeJob?.id) return;
      try {
        const res = await apiJson(`/api/comic/jobs/${encodeURIComponent(activeJob.id)}/cancel`, { method: "POST" });
        activeJob = res.job;
        renderJobStatus();
        renderStep1ScriptJobBanner();
        toast("Đã yêu cầu dừng viết kịch bản — các lô đã xong vẫn được giữ nguyên.", "info");
      } catch (err) {
        toast("Lỗi dừng tác vụ: " + err.message, "err");
      }
    });
  }

  if ($("btnCmSuggestIdea")) {
    $("btnCmSuggestIdea").addEventListener("click", async () => {
      const btn = $("btnCmSuggestIdea");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ AI đang nghĩ...";
      try {
        const sel = $("cmStylePreset");
        const styleLabel = sel?.options?.[sel.selectedIndex]?.text || "";
        const res = await apiJson("/api/comic/suggest-idea", {
          method: "POST",
          body: JSON.stringify({
            title: $("cmTitle")?.value.trim() || "",
            styleLabel,
            visualStyle: $("cmVisualStyle")?.value.trim() || "",
            account_id: $("cmAccountSelect")?.value || "",
            proxy_id: $("cmProxySelect")?.value || ""
          })
        });
        if ($("cmTitle") && !$("cmTitle").value.trim() && res.suggestedTitle) {
          $("cmTitle").value = res.suggestedTitle;
        }
        if ($("cmStoryInput") && res.suggestedStory) {
          $("cmStoryInput").value = res.suggestedStory;
          fidelityTouchedByUser = false;
          updateStoryInputStats();
        }
        toast("Đã gợi ý ý tưởng truyện mới!", "ok");
      } catch (err) {
        toast("Không gợi ý được ý tưởng: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }

  if ($("btnCmAddBlankPage")) {
    $("btnCmAddBlankPage").addEventListener("click", async () => {
      if (!currentComic || !Array.isArray(currentComic.pages)) {
        return toast("Hãy tạo kịch bản trước khi thêm trang.", "err");
      }
      const allParts = collectAllComicParts(currentComic);
      const targetPart = activeStep1Part > 0 ? activeStep1Part : (allParts.length ? Math.max(...allParts) : 1);
      const samePartPages = currentComic.pages.filter((p) => p.id !== "cover" && Number(p.part || 1) === targetPart);
      const lastPage = samePartPages[samePartPages.length - 1];
      const defaultRefs = Array.isArray(lastPage?.refs) && lastPage.refs.length
        ? [...lastPage.refs]
        : getKnownSheetKeys().slice(0, 2).map((x) => x.key);
      const newPage = {
        id: `${targetPart}-new`,
        part: targetPart,
        layout: "1-2",
        refs: defaultRefs,
        panels: [
          "Wide shot establishing scene. Nhân vật: \"...\"",
          "Medium shot reaction shot.",
          "Close-up expressive detail. Nhân vật: \"...\""
        ]
      };
      let insertAt = currentComic.pages.length;
      if (lastPage) {
        const lastIdx = currentComic.pages.indexOf(lastPage);
        if (lastIdx >= 0) insertAt = lastIdx + 1;
      }
      currentComic.pages.splice(insertAt, 0, newPage);
      renumberPartPages();
      renderPagesEditor();
      renderEstimateBadge();
      try { await saveCurrentComic(true); } catch { /* saved locally until explicit save */ }
      toast(`Đã thêm trang ${newPage.id} vào Phần ${targetPart}!`, "ok");
    });
  }

  if ($("btnCmGenerateScript")) $("btnCmGenerateScript").addEventListener("click", () => triggerGenerateScript("idea"));
  if ($("btnCmContinuePart")) $("btnCmContinuePart").addEventListener("click", openContinuePartModal);
  if ($("btnCmGoStep2")) $("btnCmGoStep2").addEventListener("click", () => setStep(2));

  function syncFormIntoCurrentComic() {
    if (!currentComic) return;
    if ($("cmTitle")) currentComic.title = $("cmTitle").value.trim() || currentComic.title;
    if ($("cmVisualStyle")) currentComic.visualStyle = $("cmVisualStyle").value.trim();
    if ($("cmLanguage")) currentComic.language = $("cmLanguage").value;
    if ($("cmAspectRatio")) currentComic.aspectRatio = $("cmAspectRatio").value;
    if ($("cmFidelityMode")) currentComic.fidelity = $("cmFidelityMode").value;
    if ($("cmTextlessPages")) currentComic.textlessPages = !!$("cmTextlessPages").checked;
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

  window.__cmSelectStep1Part = (p) => {
    activeStep1Part = Number(p) || 0;
    renderPagesEditor();
  };

  if ($("cmPartTitleInput")) {
    $("cmPartTitleInput").addEventListener("input", () => {
      if (!currentComic || activeStep1Part <= 0) return;
      currentComic.parts = currentComic.parts || {};
      const key = String(activeStep1Part);
      currentComic.parts[key] = currentComic.parts[key] || {};
      currentComic.parts[key].title = $("cmPartTitleInput").value;
    });
  }
  if ($("cmPartSummaryInput")) {
    $("cmPartSummaryInput").addEventListener("input", () => {
      if (!currentComic || activeStep1Part <= 0) return;
      currentComic.parts = currentComic.parts || {};
      const key = String(activeStep1Part);
      currentComic.parts[key] = currentComic.parts[key] || {};
      currentComic.parts[key].summary = $("cmPartSummaryInput").value;
    });
  }
  if ($("btnCmDeleteLastPart")) {
    $("btnCmDeleteLastPart").addEventListener("click", async () => {
      if (!currentProjectId || !currentComic) return;
      const allParts = collectAllComicParts(currentComic);
      const maxPart = allParts.length ? Math.max(...allParts) : 1;
      if (maxPart < 2) return toast("Chỉ có thể xóa từ Phần 2 trở đi.", "err");
      if (!confirm(`Xóa toàn bộ trang, ảnh & cards của Phần ${maxPart}?`)) return;
      const btn = $("btnCmDeleteLastPart");
      btn.disabled = true;
      try {
        await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/parts/${maxPart}`, { method: "DELETE" });
        activeStep1Part = 0;
        activeStep3Part = 0;
        activeStep4Part = 0;
        toast(`Đã xóa Phần ${maxPart}!`, "info");
        await loadComicProjects(currentProjectId);
      } catch (err) {
        toast("Không xóa được phần: " + err.message, "err");
      } finally {
        btn.disabled = false;
      }
    });
  }

  function renderPagesEditor() {
    const beatsBox = $("cmBeatsBox");
    const box = $("cmPagesEditor");
    const summaryEl = $("cmScriptSummary");
    const partBar = $("cmStep1PartBar");
    if (!box) return;
    if (!currentComic || !Array.isArray(currentComic.pages) || !currentComic.pages.length) {
      if ($("cmWsPagesCount")) $("cmWsPagesCount").textContent = "0";
      if (beatsBox) { beatsBox.innerHTML = ""; beatsBox.classList.add("hidden"); }
      if (partBar) partBar.classList.add("hidden");
      if ($("cmScriptAlerts")) { $("cmScriptAlerts").innerHTML = ""; $("cmScriptAlerts").classList.add("hidden"); }
      const isWriting = isScriptJobAction(activeJob) && ["queued", "running"].includes(activeJob.status);
      if (summaryEl) {
        summaryEl.textContent = isWriting
          ? "⏳ Dual-Engine đang lập Story Bible và viết lô trang đầu tiên..."
          : "Chưa có trang kịch bản nào — dán truyện hoặc kéo-thả file bên trái để bắt đầu";
      }
      box.innerHTML = isWriting
        ? `<div class="empty-state">✍️ Đang chạy Tầng 1 (Khóa Story Bible) → Tầng 2 (từng lô ≤ 6 trang). Các trang truyện sẽ hiện tự động ngay khi từng lô hoàn tất!</div>`
        : `<div class="empty-state">Kịch bản chia theo chuẩn <code>comic-skill</code>: mỗi khung tự hiện sơ đồ bố cục mini, chip đếm từ bóng thoại tiếng Việt và nút <strong>✨ AI sửa</strong> cục bộ từng trang.</div>`;
      return;
    }
    if ($("cmWsPagesCount")) $("cmWsPagesCount").textContent = String(currentComic.pages.length);

    const allParts = collectAllComicParts(currentComic);
    if (!allParts.length) allParts.push(1);
    const maxPart = Math.max(...allParts, 1);
    if (activeStep1Part > maxPart) activeStep1Part = 0;

    if (partBar) {
      partBar.classList.remove("hidden");
      renderPartPills($("cmPartTabsStep1"), allParts, activeStep1Part, "__cmSelectStep1Part");
      if ($("btnCmDeleteLastPart")) {
        $("btnCmDeleteLastPart").classList.toggle("hidden", maxPart < 2);
        $("btnCmDeleteLastPart").textContent = `🗑️ Xóa Phần ${maxPart}`;
      }
      const metaBox = $("cmPartMetaBox");
      if (metaBox) {
        if (activeStep1Part > 0) {
          const pInfo = currentComic.parts?.[String(activeStep1Part)] || {};
          if ($("cmPartTitleInput")) $("cmPartTitleInput").value = pInfo.title || `Phần ${activeStep1Part}`;
          if ($("cmPartSummaryInput")) $("cmPartSummaryInput").value = pInfo.summary || "";
          metaBox.classList.remove("hidden");
        } else {
          metaBox.classList.add("hidden");
        }
      }
    }

    const beats = (Array.isArray(currentComic.beats) ? currentComic.beats : []).filter((b) =>
      activeStep1Part <= 0 || Number(b?.part || 1) === activeStep1Part
    );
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
    if ($("cmWsChunksEmpty")) {
      const hasChunksOrBeats = (!!$("cmScriptJobBox") && !$("cmScriptJobBox").classList.contains("hidden"))
        || (!!beatsBox && !beatsBox.classList.contains("hidden"))
        || (!!$("cmScriptAlerts") && !$("cmScriptAlerts").classList.contains("hidden"));
      $("cmWsChunksEmpty").classList.toggle("hidden", hasChunksOrBeats);
    }

    const parts = currentComic.parts || {};
    const est = currentEstimate || {};
    if (summaryEl) {
      summaryEl.textContent = `${Object.keys(parts).length || allParts.length} phần · ${currentComic.pages.length} trang · ${est.sheetsTotal || 0} sheet · Dự toán ~${est.budgetEstimate || 0} ảnh`;
    }

    const knownSheets = getKnownSheetKeys();
    const indexedPages = currentComic.pages
      .map((pg, origIdx) => ({ pg, origIdx }))
      .filter(({ pg }) => {
        if (activeStep1Part <= 0) return true;
        const pgPart = pg.id === "cover" ? 1 : Number(pg.part || 1);
        return pgPart === activeStep1Part;
      });

    box.innerHTML = indexedPages.map(({ pg, origIdx }) => {
      const pid = pg.id || `p-${origIdx}`;
      const isCover = pid === "cover";
      const isAnchor = pid === (currentComic.anchor || "1-01");
      const refsArr = Array.isArray(pg.refs) ? pg.refs : [];
      const refsStr = refsArr.join(", ");
      const refsChipsHtml = knownSheets.length ? `
        <div class="comic-refs-chips">
          ${knownSheets.map((k) => {
            const active = refsArr.includes(k.key) ? "active" : "";
            return `<button type="button" class="tag-chip ${active}" style="padding:2px 7px;font-size:11px;" onclick="window.__cmTogglePageRef(${origIdx}, '${escHtml(k.key)}')" title="${escHtml(k.label)}">${escHtml(k.key)}</button>`;
          }).join("")}
        </div>` : "";
      if (isCover) {
        const hasUndoCover = pageUndoSnapshots.has("cover");
        return `
          <div class="comic-page-row" data-page-idx="${origIdx}">
            <div class="comic-page-row-head">
              <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
                <strong>📘 Trang Bìa (cover)</strong>
                <span class="badge badge-java">Cover ${escHtml(currentComic.aspectRatio || "9:16")}</span>
              </div>
              <div style="display:flex;align-items:center;gap:4px;flex-wrap:wrap;">
                <button type="button" class="btn btn-secondary btn-xs" title="AI viết lại mô tả trang bìa theo Story Bible" onclick="window.__cmOpenRewritePageModal('cover')">✨ AI sửa</button>
                ${hasUndoCover ? `<button type="button" class="btn btn-ghost btn-xs" title="Khôi phục bản trước khi AI sửa" onclick="window.__cmUndoRewritePage('cover')">↩ Hoàn tác</button>` : ""}
              </div>
            </div>
            <div class="form-group" style="margin-bottom:6px;">
              <label style="font-size:12px;">Nhân vật / Bối cảnh tham chiếu (refs)</label>
              <input type="text" id="cmPageRefs_${origIdx}" value="${escHtml(refsStr)}" oninput="window.__cmUpdatePageRefs(${origIdx}, this.value)" />
              ${refsChipsHtml}
            </div>
            <div class="form-group" style="margin-bottom:0;">
              <label style="font-size:12px;">Mô tả trang bìa</label>
              <textarea rows="2" oninput="window.__cmUpdateCoverPrompt(${origIdx}, this.value)">${escHtml(pg.p || "")}</textarea>
            </div>
          </div>`;
      }

      const layout = pg.layout || "1-2";
      const panels = Array.isArray(pg.panels) ? pg.panels : [];
      const hasUndo = pageUndoSnapshots.has(pid);
      const layoutOpts = LAYOUT_OPTIONS.map(([k, lbl]) =>
        `<option value="${k}" ${layout === k ? "selected" : ""}>${escHtml(lbl)}</option>`
      ).join("");

      return `
        <div class="comic-page-row" data-page-idx="${origIdx}">
          <div class="comic-page-row-head">
            <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
              ${renderLayoutWireframeSvg(layout)}
              <div>
                <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
                  <strong>Trang ${escHtml(pid)}</strong>
                  <span class="muted" style="font-size:11.5px;">Phần ${pg.part || 1} · ${panels.length} khung</span>
                  ${isAnchor ? `<span class="badge badge-ok" style="font-size:10.5px;">⭐ Neo</span>` : ""}
                </div>
              </div>
            </div>
            <div style="display:flex;align-items:center;gap:4px;flex-wrap:wrap;">
              <button type="button" class="btn btn-secondary btn-xs" title="AI viết lại riêng trang này kèm Story Bible & nguyên tác" onclick="window.__cmOpenRewritePageModal('${escHtml(pid)}')">✨ AI sửa</button>
              ${hasUndo ? `<button type="button" class="btn btn-ghost btn-xs" title="Khôi phục bản trước khi AI sửa" onclick="window.__cmUndoRewritePage('${escHtml(pid)}')">↩ Hoàn tác</button>` : ""}
              <select style="width:auto;padding:4px 8px;font-size:12px;" onchange="window.__cmUpdatePageLayout(${origIdx}, this.value)">
                ${layoutOpts}
              </select>
              <button type="button" class="btn btn-ghost btn-xs" title="Đưa lên" onclick="window.__cmMovePage(${origIdx}, -1)">↑</button>
              <button type="button" class="btn btn-ghost btn-xs" title="Đưa xuống" onclick="window.__cmMovePage(${origIdx}, 1)">↓</button>
              <button type="button" class="btn btn-ghost btn-xs" title="Xóa trang" onclick="window.__cmDeletePage(${origIdx})">🗑️</button>
            </div>
          </div>
          <div class="form-group" style="margin-bottom:8px;">
            <label class="cm-s1-label" style="margin-bottom:4px;">Refs tham chiếu</label>
            <input type="text" id="cmPageRefs_${origIdx}" value="${escHtml(refsStr)}" oninput="window.__cmUpdatePageRefs(${origIdx}, this.value)" style="font-size:12px;padding:5px 8px;" />
            ${refsChipsHtml}
          </div>
          <div style="display:flex;flex-direction:column;gap:7px;">
            ${panels.map((txt, pIdx) => `
              <div class="cm-panel-block">
                <div class="cm-panel-block-head">
                  <label style="font-size:11px;font-weight:600;" class="muted">Khung ${pIdx + 1}</label>
                  <span class="muted" style="font-size:10.5px;">giữ chữ thoại tiếng Việt trong dấu "..."</span>
                </div>
                <textarea rows="2" style="font-size:12px;" oninput="window.__cmUpdatePanelText(${origIdx}, ${pIdx}, this.value)">${escHtml(txt)}</textarea>
                <div class="cm-bubble-chips" id="cmPanelBubbles_${origIdx}_${pIdx}">${renderPanelBubbleChipsHtml(txt)}</div>
              </div>`).join("")}
          </div>
        </div>`;
    }).join("");
    validateCurrentComicScript();
  }

  window.__cmUpdatePageRefs = (idx, val) => {
    if (!currentComic?.pages?.[idx]) return;
    currentComic.pages[idx].refs = val.split(",").map((s) => s.trim()).filter(Boolean);
    const row = $("cmPagesEditor")?.querySelector(`.comic-page-row[data-page-idx="${idx}"]`);
    if (row) {
      const refsSet = new Set(currentComic.pages[idx].refs);
      row.querySelectorAll(".comic-refs-chips .tag-chip").forEach((chip) => {
        chip.classList.toggle("active", refsSet.has(chip.textContent.trim()));
      });
    }
    validateCurrentComicScript();
  };
  window.__cmTogglePageRef = (idx, refKey) => {
    const pg = currentComic?.pages?.[idx];
    if (!pg || !refKey) return;
    pg.refs = Array.isArray(pg.refs) ? [...pg.refs] : [];
    const pos = pg.refs.indexOf(refKey);
    if (pos >= 0) pg.refs.splice(pos, 1);
    else pg.refs.push(refKey);
    const input = $(`cmPageRefs_${idx}`);
    if (input) input.value = pg.refs.join(", ");
    window.__cmUpdatePageRefs(idx, pg.refs.join(", "));
  };
  window.__cmMovePage = (idx, dir) => {
    if (!currentComic?.pages?.[idx]) return;
    const target = idx + dir;
    if (target < 0 || target >= currentComic.pages.length) return;
    const a = currentComic.pages[idx];
    const b = currentComic.pages[target];
    if (a.id === "cover" || b.id === "cover") return;
    if (Number(a.part || 1) !== Number(b.part || 1)) {
      return toast("Chỉ đổi thứ tự trang trong cùng 1 Phần.", "info");
    }
    currentComic.pages[idx] = b;
    currentComic.pages[target] = a;
    renumberPartPages();
    renderPagesEditor();
  };
  window.__cmDeletePage = (idx) => {
    if (!currentComic?.pages?.[idx]) return;
    const pg = currentComic.pages[idx];
    if (pg.id === "cover") return toast("Không thể xóa trang bìa.", "err");
    const nonCoverCount = currentComic.pages.filter((p) => p.id !== "cover").length;
    if (nonCoverCount <= 1) return toast("Truyện cần giữ lại ít nhất 1 trang nội dung.", "err");
    if (!confirm(`Xóa trang ${pg.id} khỏi kịch bản?`)) return;
    currentComic.pages.splice(idx, 1);
    renumberPartPages();
    renderEstimateBadge();
    renderPagesEditor();
  };
  window.__cmUpdateCoverPrompt = (idx, val) => {
    if (!currentComic?.pages?.[idx]) return;
    currentComic.pages[idx].p = val;
    validateCurrentComicScript();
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
    const chipBox = $(`cmPanelBubbles_${idx}_${pIdx}`);
    if (chipBox) chipBox.innerHTML = renderPanelBubbleChipsHtml(val);
    validateCurrentComicScript();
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
    const failedSheets = entries.filter((e) => isAssetFailed(e.key));
    if ($("btnCmRetryFailedSheets")) {
      $("btnCmRetryFailedSheets").classList.toggle("hidden", !failedSheets.length);
      $("btnCmRetryFailedSheets").textContent = `↻ Vẽ lại ${failedSheets.length} Sheet lỗi`;
    }
    if (!visible.length) {
      box.innerHTML = `<div class="empty-state">${entries.length ? "Không có sheet nào khớp bộ lọc Chương / Category hiện tại." : "Kịch bản chưa có nhân vật hay bối cảnh nào. Hãy bấm <b>📁+ Thêm ảnh theo chương</b>."}</div>`;
      return;
    }

    const drawingKeys = getActiveDrawingKeysSet();
    box.innerHTML = visible.map((e) => {
      const catMeta = SHEET_CAT_META[e.category] || SHEET_CAT_META["Người"];
      const isDrawing = drawingKeys.has(e.key);
      const isFailed = !isDrawing && isAssetFailed(e.key);
      const failErr = e.asset?.lastError || "";
      const thumb = e.asset?.url
        ? `<img class="comic-sheet-thumb" src="${escHtml(e.asset.url)}" alt="${escHtml(e.key)}" onclick="window.__cmOpenLightbox('${escHtml(e.key)}', 'sheet')" title="Bấm xem ảnh to / so sánh" />`
        : `<div class="comic-sheet-thumb" style="display:flex;align-items:center;justify-content:center;color:${isDrawing ? "#38bdf8" : (isFailed ? "#fda4af" : "var(--text-secondary)")};font-size:12px;">${isDrawing ? "⏳ Muse AI đang vẽ sheet này..." : (isFailed ? "❌ Vẽ lỗi — bấm Vẽ lại" : escHtml(e.placeholder))}</div>`;
      return `
        <div class="comic-sheet-card ${isDrawing ? "is-drawing" : ""} ${isFailed ? "is-failed" : ""}">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;flex-wrap:wrap;">
            <strong>${catMeta.icon} ${escHtml(e.name)} · <code>${escHtml(e.key)}</code></strong>
            ${renderAssetStatusBadge(isDrawing, !!e.asset?.url, isFailed, failErr)}
          </div>
          <div style="display:flex;gap:6px;flex-wrap:wrap;align-items:center;">
            <span class="badge badge-ghost" style="font-size:11px;">${catMeta.icon} ${escHtml(catMeta.label)}</span>
            <span class="badge badge-java" style="font-size:11px;">${escHtml(formatPartLabel(e.partsSet))}</span>
            ${e.vaultTag ? `<span class="muted" style="font-size:11px;">🔗 ${escHtml(e.vaultTag)}</span>` : ""}
          </div>
          ${thumb}
          ${isFailed && failErr ? `<div style="font-size:11px;color:#fda4af;">${escHtml(failErr.slice(0, 120))}</div>` : ""}
          <div class="muted" style="font-size:12px;max-height:48px;overflow:hidden;">${escHtml(e.desc)}</div>
          <div class="btn-group" style="flex-wrap:wrap;">
            <button class="btn btn-secondary btn-sm" type="button" ${isDrawing ? "disabled" : ""} onclick="window.__cmRunJob('${e.asset?.url || isFailed ? "redo" : "sheets"}', ['${escHtml(e.key)}'])">${isDrawing ? "⏳ Đang vẽ..." : (e.asset?.url ? "↻ Vẽ lại" : (isFailed ? "↻ Thử lại" : "🎨 Vẽ Sheet"))}</button>
            <label class="btn btn-ghost btn-sm" style="cursor:pointer;margin:0;">
              📤 Upload
              <input type="file" accept="image/*" style="display:none;" onchange="window.__cmUploadAsset('${escHtml(e.key)}', this)" />
            </label>
            <button class="btn btn-ghost btn-sm" type="button" onclick="window.__cmOpenEditSheet('${escHtml(e.key)}', 'update')">✏️ Sửa</button>
            ${e.kind === "char" && e.isFirstLook ? `<button class="btn btn-ghost btn-sm" type="button" onclick="window.__cmOpenEditSheet('${escHtml(e.key)}', 'add_look')">+ Look mới</button>` : ""}
            <button class="btn btn-ghost btn-sm" type="button" title="Lưu sheet này vào Kho Nhân Vật dùng chung" onclick="window.__cmSaveSheetToVault('${escHtml(e.key)}')">💾 Kho NV</button>
            <button class="btn btn-ghost btn-sm" type="button" title="Xóa sheet khỏi dự án" onclick="window.__cmDeleteSheet('${escHtml(e.key)}')">🗑️</button>
          </div>
        </div>`;
    }).join("");
  }

  function getActiveDrawingKeysSet() {
    const out = new Set();
    if (!activeJob || !["queued", "running"].includes(activeJob.status)) return out;
    if (Array.isArray(activeJob.activeKeys)) {
      activeJob.activeKeys.forEach((k) => { if (k) out.add(String(k)); });
    }
    const ck = String(activeJob.currentKey || "").trim();
    if (ck) {
      const paren = ck.match(/\(([^)]+)\)/);
      if (paren) {
        paren[1].split(",").map((s) => s.trim()).filter(Boolean).forEach((k) => out.add(k));
      } else {
        out.add(ck);
      }
    }
    return out;
  }

  function isAssetFailed(key) {
    if (!key || getActiveDrawingKeysSet().has(key)) return false;
    if (currentAssets[key]?.failed === true) return true;
    return Array.isArray(activeJob?.failedKeys) && activeJob.failedKeys.includes(key);
  }

  function renderAssetStatusBadge(isDrawing, hasUrl, isFailed = false, failErr = "") {
    if (isDrawing) return `<span class="badge badge-drawing">⏳ Đang vẽ</span>`;
    if (isFailed) return `<span class="badge badge-err" title="${escHtml(failErr || "Lỗi vẽ")}">❌ Lỗi</span>`;
    if (hasUrl) return `<span class="badge badge-ok">Đã có</span>`;
    return `<span class="badge badge-warn">Chờ vẽ</span>`;
  }

  function findSheetMeta(key) {
    if (!currentComic || !key) return null;
    if (key.includes("@")) {
      const [ck, lk] = key.split("@", 2);
      const ch = currentComic.characters?.[ck];
      if (!ch) return null;
      return {
        key,
        kind: "char",
        name: ch.name || ck,
        category: normSheetCategory(ch.category, "Người"),
        part: Number(ch.part || currentAssets[key]?.part || 0),
        desc: ch.looks?.[lk] || ""
      };
    }
    if (currentComic.locations?.[key]) {
      const loc = currentComic.locations[key];
      return {
        key,
        kind: "loc",
        name: loc.name || key,
        category: normSheetCategory(loc.category, "Cảnh"),
        part: Number(loc.part || currentAssets[key]?.part || 0),
        desc: loc.description || ""
      };
    }
    if (currentComic.props?.[key]) {
      const prop = currentComic.props[key];
      return {
        key,
        kind: "prop",
        name: prop.name || key,
        category: normSheetCategory(prop.category, "Vật"),
        part: Number(prop.part || currentAssets[key]?.part || 0),
        desc: prop.description || ""
      };
    }
    return null;
  }

  function closeEditSheetModal() {
    $("cmEditSheetModal")?.classList.add("hidden");
    editSheetContext = null;
  }

  window.__cmOpenEditSheet = (key, mode = "update") => {
    const meta = findSheetMeta(key);
    if (!meta) return toast("Không tìm thấy thông tin sheet.", "err");
    editSheetContext = { key, mode };
    const isAddLook = mode === "add_look";
    if ($("cmEditSheetTitle")) $("cmEditSheetTitle").textContent = isAddLook ? "+ Thêm Look / Trang phục mới" : "✏️ Chỉnh sửa Sheet";
    if ($("cmEditSheetKeyLabel")) $("cmEditSheetKeyLabel").textContent = `Mã sheet: ${key}`;
    if ($("cmEditSheetLookRow")) $("cmEditSheetLookRow").classList.toggle("hidden", !isAddLook);
    if ($("cmEditSheetLookKey")) $("cmEditSheetLookKey").value = "";
    if ($("cmEditSheetName")) {
      $("cmEditSheetName").value = meta.name || "";
      $("cmEditSheetName").disabled = isAddLook;
    }
    if ($("cmEditSheetCat")) {
      $("cmEditSheetCat").value = meta.category || "Người";
      $("cmEditSheetCat").disabled = isAddLook;
    }
    if ($("cmEditSheetPart")) {
      $("cmEditSheetPart").value = String(meta.part || 0);
      $("cmEditSheetPart").disabled = isAddLook;
    }
    if ($("cmEditSheetDesc")) $("cmEditSheetDesc").value = isAddLook ? "OUTFIT: " : (meta.desc || "");
    $("cmEditSheetModal")?.classList.remove("hidden");
  };

  window.__cmAddLook = (ck) => {
    const firstLook = Object.keys(currentComic?.characters?.[ck]?.looks || {})[0] || "day";
    window.__cmOpenEditSheet(`${ck}@${firstLook}`, "add_look");
  };

  window.__cmSaveSheetToVault = async (key) => {
    if (!currentProjectId || !key) return;
    try {
      const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/sheets/to-vault`, {
        method: "POST",
        body: JSON.stringify({ key })
      });
      if (res.project) {
        currentComic = res.project.comic || currentComic;
        currentAssets = res.project.assets || currentAssets;
        currentEstimate = res.project.estimate || currentEstimate;
      }
      renderEstimateBadge();
      renderSheetsGrid();
      loadVaultPicker();
      toast(`Đã lưu ${res.character?.tag || key} vào Kho Nhân Vật!`, "ok");
    } catch (err) {
      toast("Lỗi lưu Kho NV: " + err.message, "err");
    }
  };

  window.__cmDeleteSheet = async (key) => {
    if (!currentProjectId || !key) return;
    if (!confirm(`Xóa sheet "${key}" (bao gồm ảnh đã vẽ và gỡ khỏi refs các trang)?`)) return;
    try {
      const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/sheets/delete`, {
        method: "POST",
        body: JSON.stringify({ key })
      });
      if (res.project) {
        currentComic = res.project.comic || currentComic;
        currentAssets = res.project.assets || currentAssets;
        currentEstimate = res.project.estimate || currentEstimate;
      }
      renderEstimateBadge();
      renderPagesEditor();
      renderSheetsGrid();
      toast(`Đã xóa sheet ${key}!`, "info");
    } catch (err) {
      toast("Lỗi xóa sheet: " + err.message, "err");
    }
  };

  window.__cmSelectStep3Part = (p) => {
    activeStep3Part = Number(p) || 0;
    renderPagesGallery();
  };

  // --- Step 3: Pages Gallery ---
  function renderPagesGallery() {
    const box = $("cmPagesGallery");
    if (!box) return;
    const allParts = currentComic ? collectAllComicParts(currentComic) : [];
    if (currentComic && !allParts.length) allParts.push(1);
    const maxPart = allParts.length ? Math.max(...allParts) : 1;
    if (activeStep3Part > maxPart) activeStep3Part = 0;

    renderPartPills($("cmPartTabsStep3"), allParts, activeStep3Part, "__cmSelectStep3Part");
    if ($("btnCmRenderPartPages")) {
      $("btnCmRenderPartPages").classList.toggle("hidden", activeStep3Part <= 0);
      $("btnCmRenderPartPages").textContent = `🖼️ Vẽ trang Phần ${activeStep3Part}`;
    }

    if (!currentComic || !Array.isArray(currentComic.pages) || !currentComic.pages.length) {
      if ($("btnCmRetryFailedPages")) $("btnCmRetryFailedPages").classList.add("hidden");
      box.innerHTML = `<div class="empty-state">Chưa có trang truyện nào. Hãy hoàn thành Bước 1 trước.</div>`;
      return;
    }
    const anchorId = currentComic.anchor || "1-01";
    const drawingKeys = getActiveDrawingKeysSet();
    const failedPages = currentComic.pages.filter((pg) => pg?.id && isAssetFailed(pg.id));
    if ($("btnCmRetryFailedPages")) {
      $("btnCmRetryFailedPages").classList.toggle("hidden", !failedPages.length);
      $("btnCmRetryFailedPages").textContent = `↻ Vẽ lại ${failedPages.length} Trang lỗi`;
    }
    const visiblePages = currentComic.pages.filter((pg) => {
      if (activeStep3Part <= 0) return true;
      const p = pg.id === "cover" ? 1 : Number(pg.part || 1);
      return p === activeStep3Part;
    });
    if (!visiblePages.length) {
      box.innerHTML = `<div class="empty-state">Phần ${activeStep3Part} chưa có trang nào.</div>`;
      return;
    }
    box.innerHTML = visiblePages.map((pg) => {
      const pid = pg.id || "";
      const asset = currentAssets[pid];
      const isAnchor = pid === anchorId;
      const isCover = pid === "cover";
      const isDrawing = drawingKeys.has(pid);
      const isFailed = !isDrawing && isAssetFailed(pid);
      const failErr = asset?.lastError || "";
      const thumb = asset?.url
        ? `<img class="comic-page-thumb" src="${escHtml(asset.url)}" alt="${escHtml(pid)}" onclick="window.__cmOpenLightbox('${escHtml(pid)}', 'page')" title="Bấm phóng to / so sánh Trước-Sau" />`
        : `<div class="comic-page-placeholder" style="color:${isDrawing ? "#38bdf8" : (isFailed ? "#fda4af" : "inherit")};">${isDrawing ? "⏳ Muse AI đang vẽ trang này..." : (isFailed ? `❌ Trang ${escHtml(pid)} bị lỗi` : (isCover ? "Bìa truyện 9:16" : `Trang ${escHtml(pid)} (${escHtml(pg.layout || "1-2")})<br>Chưa vẽ`))}</div>`;
      return `
        <div class="comic-page-card ${isAnchor ? "is-anchor" : ""} ${isDrawing ? "is-drawing" : ""} ${isFailed ? "is-failed" : ""}">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:4px;flex-wrap:wrap;">
            <strong>${isCover ? "📘 Bìa (cover)" : `📄 ${escHtml(pid)}`}</strong>
            <div style="display:flex;align-items:center;gap:4px;">
              ${isAnchor ? `<span class="badge badge-ok">⭐ Neo</span>` : `<span class="muted" style="font-size:11px;">${escHtml(pg.layout || "cover")} · P${pg.part || 1}</span>`}
              ${renderAssetStatusBadge(isDrawing, !!asset?.url, isFailed, failErr)}
            </div>
          </div>
          ${thumb}
          ${isFailed && failErr ? `<div style="font-size:11px;color:#fda4af;">${escHtml(failErr.slice(0, 120))}</div>` : ""}
          <div class="btn-group" style="flex-wrap:wrap;">
            ${asset?.url || isFailed
              ? `<button class="btn ${isFailed ? "btn-secondary" : "btn-ghost"} btn-sm" type="button" ${isDrawing ? "disabled" : ""} onclick="window.__cmOpenRedoPageModal('${escHtml(pid)}')">${isDrawing ? "⏳ Đang vẽ..." : `↻ Sửa &amp; Vẽ lại${asset?.redoCount ? ` (${asset.redoCount})` : ""}`}</button>`
              : `<button class="btn btn-secondary btn-sm" type="button" ${isDrawing ? "disabled" : ""} onclick="window.__cmRunJob('pages', ['${escHtml(pid)}'])">${isDrawing ? "⏳ Đang vẽ..." : "🎨 Vẽ trang"}</button>`}
            ${!isCover && !isAnchor ? `<button class="btn btn-ghost btn-sm" type="button" title="Đặt trang này làm Trang Neo giữ nét" onclick="window.__cmSetAnchorPage('${escHtml(pid)}')">⭐ Đặt Neo</button>` : ""}
            <label class="btn btn-ghost btn-sm" style="cursor:pointer;margin:0;">📤<input type="file" accept="image/*" style="display:none;" onchange="window.__cmUploadAsset('${escHtml(pid)}', this)" /></label>
          </div>
        </div>`;
    }).join("");
  }

  function syncStep4PartSelect() {
    const sel = $("cmStep4PartSelect");
    if (!sel || !currentComic) return;
    const allParts = collectAllComicParts(currentComic);
    if (!allParts.length) allParts.push(1);
    const maxPart = Math.max(...allParts);
    if (activeStep4Part > maxPart) activeStep4Part = 0;

    sel.innerHTML = [
      `<option value="0">Tất cả các Phần (${allParts.length} phần)</option>`,
      ...allParts.map((p) => {
        const title = currentComic.parts?.[String(p)]?.title;
        return `<option value="${p}">Chỉ Phần ${p}${title ? ` · ${escHtml(title)}` : ""}</option>`;
      })
    ].join("");
    sel.value = String(activeStep4Part);

    const suf = activeStep4Part > 0 ? ` (Phần ${activeStep4Part})` : "";
    if ($("btnCmRunProof")) $("btnCmRunProof").textContent = `🔍 Dò & Cắt khung Proof${suf}`;
    if ($("btnCmExportZip")) $("btnCmExportZip").textContent = activeStep4Part > 0 ? `📦 Tải ZIP Phần ${activeStep4Part}` : "📦 Tải ZIP theo Phần";
    if ($("btnCmExportPdf")) $("btnCmExportPdf").textContent = `📕 Xuất PDF${suf}`;
    if ($("btnCmExportCbz")) $("btnCmExportCbz").textContent = `📚 Xuất CBZ${suf}`;
  }

  // --- Step 4: Proofread + Webtoon Reader + Export ---
  function buildOcrRedoNote(pp) {
    if (!pp || !Array.isArray(pp.panels)) return "";
    const bad = pp.panels.filter((c) => c?.ocrStatus === "error");
    if (!bad.length) return "";
    return bad.map((c) => {
      const exp = Array.isArray(c.expectedTexts) ? c.expectedTexts.join(" / ") : "";
      const got = c.ocrText || "";
      const iss = c.ocrIssue || "";
      return `Khung #${c.index}: phải viết chính xác "${exp}"${got ? ` (ảnh cũ đọc sai thành "${got}")` : ""}${iss ? ` (${iss})` : ""}`;
    }).join("; ");
  }

  function renderProofList() {
    syncStep4PartSelect();
    renderStepBadges();
    const box = $("cmProofContainer");
    const redoOcrBtn = $("btnCmRedoOcrErrors");
    if (!box) return;
    if (!currentComic) {
      if (redoOcrBtn) redoOcrBtn.classList.add("hidden");
      box.innerHTML = `<div class="empty-state">Chưa có dữ liệu dự án.</div>`;
      return;
    }
    const pagesProof = currentProof?.pages || {};
    const keys = Object.keys(pagesProof);
    if (!keys.length) {
      if (redoOcrBtn) redoOcrBtn.classList.add("hidden");
      box.innerHTML = `<div class="empty-state">Bấm <b>🔍 Dò &amp; Cắt khung soát chữ (Proof)</b> để AI tự động tách từng ô khung, hoặc bấm <b>🤖 AI Soát chữ OCR</b> để kiểm tra lỗi chính tả trên ảnh.</div>`;
      return;
    }
    const matched = (currentComic.pages || []).filter((pg) => {
      if (!pagesProof[pg.id]) return false;
      if (activeStep4Part <= 0) return true;
      const pNum = pg.id === "cover" ? 1 : Number(pg.part || 1);
      return pNum === activeStep4Part;
    });
    const ocrErrPages = matched.filter((pg) => pagesProof[pg.id]?.ocrOk === false);
    if (redoOcrBtn) {
      redoOcrBtn.classList.toggle("hidden", !ocrErrPages.length);
      redoOcrBtn.textContent = `↻ Vẽ lại ${ocrErrPages.length} trang lỗi chữ`;
    }
    if (!matched.length) {
      box.innerHTML = `<div class="empty-state">Phần ${activeStep4Part} chưa chạy Proof. Hãy bấm <b>🔍 Dò &amp; Cắt khung Proof (Phần ${activeStep4Part})</b>.</div>`;
      return;
    }
    box.innerHTML = matched
      .map((pg) => {
        const pid = pg.id;
        const pp = pagesProof[pid];
        const origIdx = currentComic.pages.findIndex((p) => p.id === pid);
        const crops = pp.panels || [];
        const hasOcr = pp.ocrOk === true || pp.ocrOk === false;
        const errCnt = crops.filter((c) => c?.ocrStatus === "error").length;
        const ocrBadge = hasOcr
          ? (pp.ocrOk ? `<span class="badge badge-ok">✅ OCR Chuẩn</span>` : `<span class="badge badge-err">⚠️ ${errCnt || 1} khung lệch chữ</span>`)
          : "";
        return `
          <div class="comic-proof-page">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;">
              <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
                <strong>🔍 Trang ${escHtml(pid)} · Layout <code>${escHtml(pp.layout || pg.layout || "")}</code> (${crops.length} khung)</strong>
                ${ocrBadge}
              </div>
              <div class="btn-group">
                <button class="btn btn-ghost btn-sm" type="button" onclick="window.__cmOpenRedoPageModal('${escHtml(pid)}')">✏️ Sửa nâng cao</button>
                <button class="btn btn-secondary btn-sm" type="button" onclick="window.__cmSaveAndRedoPage('${escHtml(pid)}')">💾 Lưu thoại &amp; ↻ Vẽ lại ${escHtml(pid)}</button>
              </div>
            </div>
            ${pp.ocrSummary ? `<div class="muted" style="font-size:12px;margin-top:4px;">🤖 ${escHtml(pp.ocrSummary)}</div>` : ""}
            <div class="comic-proof-panels">
              ${crops.map((c, ci) => {
                const expected = (c.expectedTexts || []).length ? c.expectedTexts : [];
                const panelText = origIdx >= 0 && Array.isArray(currentComic.pages[origIdx].panels) ? (currentComic.pages[origIdx].panels[ci] || "") : (pg.p || "");
                const cStatus = c.ocrStatus || "";
                const cBadge = cStatus === "error"
                  ? `<span class="badge badge-err" style="font-size:10.5px;">❌ Lệch chữ</span>`
                  : (cStatus === "ok" ? `<span class="badge badge-ok" style="font-size:10.5px;">✅ Khớp</span>` : "");
                return `
                  <div class="comic-proof-crop-card">
                    <div style="display:flex;justify-content:space-between;align-items:center;gap:4px;">
                      <span style="font-size:12px;font-weight:600;">Khung #${c.index}</span>
                      ${cBadge}
                    </div>
                    <img src="${escHtml(c.cropUrl)}" alt="${escHtml(pid)} p${c.index}" />
                    <div style="font-size:11px;" class="muted">Chữ thoại chuẩn cần khớp:</div>
                    <div style="font-size:12px;font-weight:600;color:var(--accent);">${expected.length ? expected.map((t) => `"${escHtml(t)}"`).join(" · ") : "(Không có bóng chữ)"}</div>
                    ${c.ocrText || c.ocrIssue ? `<div style="font-size:11px;color:${cStatus === "error" ? "#fda4af" : "var(--success)"};">${c.ocrText ? `OCR đọc: "${escHtml(c.ocrText)}"` : ""}${c.ocrIssue ? ` · ${escHtml(c.ocrIssue)}` : ""}</div>` : ""}
                    ${Array.isArray(pg.panels) ? `<textarea rows="2" style="font-size:12px;" oninput="window.__cmUpdatePanelText(${origIdx}, ${ci}, this.value)">${escHtml(panelText)}</textarea>` : ""}
                  </div>`;
              }).join("")}
            </div>
          </div>`;
      }).join("");
  }

  function renderWebtoonReader() {
    syncStep4PartSelect();
    const strip = $("cmWebtoonStrip");
    if (!strip || !currentComic) return;
    const urls = [];
    const pages = currentComic.pages || [];
    const parts = currentComic.parts || {};
    const partNums = Object.keys(parts).map(Number).filter((n) => !Number.isNaN(n)).sort((a, b) => a - b);
    const scopedParts = activeStep4Part > 0
      ? [activeStep4Part]
      : partNums;

    if (scopedParts.length) {
      for (const pn of scopedParts) {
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
  async function runComicJob(action, keys = [], partNum = 0, extraBody = {}) {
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
          part: partNum,
          account_id: $("cmAccountSelect")?.value || "",
          proxy_id: $("cmProxySelect")?.value || "",
          ...extraBody
        })
      });
      activeJob = res.job || null;
      if (activeJob?.id && String(action || "").startsWith("anim")) {
        dismissedStopAlertJobId = "";
      }
      if (activeJob && (!Array.isArray(activeJob.activeKeys) || !activeJob.activeKeys.length) && Array.isArray(keys) && keys.length) {
        activeJob.activeKeys = [...keys];
      }
      renderJobStatus();
      if (currentStep === 2) renderSheetsGrid();
      if (currentStep === 3) renderPagesGallery();
      if (currentStep === 5) renderAnimationStudio();
      startJobWatcher();
      const isAnim = action.startsWith("anim");
      toast(res.alreadyRunning
        ? "Dự án đang có tác vụ chạy nền!"
        : (isAnim ? "🎬 Đã bắt đầu dựng video hoạt hình bằng Muse AI..." : "Đã bắt đầu vẽ bằng Muse AI..."), "info");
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

  function notifyComicJobCompletion(job) {
    if (!job?.id || ["queued", "running"].includes(job.status)) return;
    if (notifiedFinishedJobs.has(job.id)) return;
    notifiedFinishedJobs.add(job.id);
    const act = String(job.action || "");
    if (act === "script" || act === "script_resume" || act === "script_redo_chunk") {
      if (job.status === "completed") {
        if (currentComic?.scriptPlan?.status === "awaiting_bible") {
          toast("⏸ Đã lập xong Story Bible — kiểm tra/sửa rồi bấm '▶ Xác nhận Bible & Viết tiếp lô trang'!", "info");
        } else if (act === "script_redo_chunk") {
          toast("✅ Đã viết lại lô kịch bản thành công!", "ok");
        } else {
          toast("✅ Đã hoàn tất viết toàn bộ kịch bản chia lô!", "ok");
        }
      } else if (job.status === "failed") {
        toast("❌ Viết kịch bản dừng ở lô lỗi — các lô xong đã được lưu, bấm 'Viết tiếp các lô còn thiếu' để chạy tiếp.", "err");
      }
      return;
    }
    if (!act.startsWith("anim")) return;
    if (job.status === "failed" || job.abortedOnError || Number(job.failed || 0) > 0) {
      dismissedStopAlertJobId = "";
      const reason = job.stopReason || job.lastError || "Xem chi tiết lỗi ở từng cảnh.";
      toast(
        (act === "anim_auto" ? "🛑 Dừng Tự Động A-Z Bước 5 do render cảnh bị lỗi: " : "❌ Render cảnh Bước 5 bị lỗi: ") + reason,
        "err"
      );
    } else if (job.status === "completed" && act === "anim_auto") {
      toast("✅ Đã hoàn tất Chạy Tự Động A-Z Bước 5!", "ok");
    }
  }

  function renderJobStatus() {
    const box = $("cmJobBox");
    renderStep1ScriptJobBanner();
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
      const act = String(activeJob.action || "");
      const isAnimJob = act.startsWith("anim");
      const isScriptJob = act === "script" || act === "script_resume" || act === "script_redo_chunk";
      const verb = isScriptJob ? "✍️ Đang viết kịch bản" : (isAnimJob ? "🎬 Đang dựng hoạt hình" : "Đang vẽ");
      let donePrefix = "✅ Hoàn tất";
      if (activeJob.status === "cancelled") {
        donePrefix = "⏹ Đã dừng";
      } else if (activeJob.status === "failed") {
        donePrefix = act === "anim_auto" ? "🛑 Dừng A-Z do lỗi cảnh" : "❌ Kết thúc (lỗi)";
      }
      $("cmJobText").textContent = isRunning
        ? `${verb} (${activeJob.done || 0}/${activeJob.total || 0}): ${activeJob.currentKey || "..."}`
        : `${donePrefix} (${activeJob.done || 0}/${activeJob.total || 0}${activeJob.failed ? `, lỗi ${activeJob.failed}` : ""})`;
    }
    if ($("cmJobLog")) {
      const logs = Array.isArray(activeJob.logs) ? activeJob.logs.slice(-4) : [];
      const errTail = activeJob.status === "failed" && (activeJob.stopReason || activeJob.lastError)
        ? [`⚠️ ${activeJob.stopReason || activeJob.lastError}`]
        : [];
      $("cmJobLog").textContent = [...logs, ...errTail.filter((x) => !logs.includes(x))].slice(-5).join("\n");
    }
  }

  function startJobWatcher() {
    if (jobWatchTimer) clearInterval(jobWatchTimer);
    jobWatchTimer = setInterval(async () => {
      if (!activeJob?.id || !["queued", "running"].includes(activeJob.status)) {
        if (activeJob?.id) notifyComicJobCompletion(activeJob);
        clearInterval(jobWatchTimer);
        jobWatchTimer = null;
        return;
      }
      try {
        const res = await apiJson(`/api/comic/jobs/${encodeURIComponent(activeJob.id)}`);
        activeJob = res.job;
        const isScript = isScriptJobAction(activeJob);
        if (isScript && currentProjectId && Number(activeJob.done || 0) !== lastScriptDoneCount) {
          lastScriptDoneCount = Number(activeJob.done || 0);
          try {
            const proj = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}`);
            if (proj.comic) currentComic = proj.comic;
            if (proj.estimate) currentEstimate = proj.estimate;
            renderEstimateBadge();
            renderPagesEditor();
          } catch { /* ignore transient poll read error */ }
        }
        renderJobStatus();
        if (currentStep === 2) renderSheetsGrid();
        if (currentStep === 3) renderPagesGallery();
        if (currentStep === 5) renderAnimationStudio();
        if (!["queued", "running"].includes(activeJob.status)) {
          notifyComicJobCompletion(activeJob);
          clearInterval(jobWatchTimer);
          jobWatchTimer = null;
          if (currentProjectId) await openComicProject(currentProjectId);
        }
      } catch {
        clearInterval(jobWatchTimer);
        jobWatchTimer = null;
      }
    }, 1500);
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
  if ($("btnCmRetryFailedSheets")) {
    $("btnCmRetryFailedSheets").addEventListener("click", () => {
      const failedKeys = [];
      if (currentComic) {
        Object.entries(currentComic.characters || {}).forEach(([ck, ch]) => {
          Object.keys(ch?.looks || {}).forEach((lk) => {
            const k = `${ck}@${lk}`;
            if (isAssetFailed(k)) failedKeys.push(k);
          });
        });
        Object.keys(currentComic.locations || {}).forEach((lk) => {
          if (isAssetFailed(lk)) failedKeys.push(lk);
        });
        Object.keys(currentComic.props || {}).forEach((pk) => {
          if (isAssetFailed(pk)) failedKeys.push(pk);
        });
      }
      if (!failedKeys.length) return toast("Không có Sheet nào đang lỗi.", "info");
      runComicJob("redo", failedKeys);
    });
  }
  if ($("btnCmRenderAnchor")) $("btnCmRenderAnchor").addEventListener("click", () => runComicJob("anchor"));
  if ($("btnCmRenderPartPages")) {
    $("btnCmRenderPartPages").addEventListener("click", () => {
      if (activeStep3Part > 0) runComicJob("pages", [], activeStep3Part);
    });
  }
  if ($("btnCmRetryFailedPages")) {
    $("btnCmRetryFailedPages").addEventListener("click", () => {
      const failedKeys = (currentComic?.pages || [])
        .map((pg) => pg?.id)
        .filter((pid) => pid && isAssetFailed(pid));
      if (!failedKeys.length) return toast("Không có trang nào đang lỗi.", "info");
      runComicJob("redo", failedKeys);
    });
  }
  if ($("cmTextlessPages")) {
    $("cmTextlessPages").addEventListener("change", async () => {
      if (!currentComic) return;
      currentComic.textlessPages = !!$("cmTextlessPages").checked;
      try {
        await saveCurrentComic(true);
        toast(
          currentComic.textlessPages
            ? "🖼️ Đã bật chế độ Vẽ ảnh sạch không chữ (Textless) — ảnh Bước 3 sẽ không có bóng chữ để tối ưu Bước 5 Hoạt Hình!"
            : "💬 Đã tắt Textless — Bước 3 sẽ vẽ đầy đủ bóng thoại truyện tranh.",
          "info"
        );
      } catch (err) {
        toast("Không lưu được cài đặt Textless: " + err.message, "err");
      }
    });
  }

  if ($("btnCmRenderAllPages")) $("btnCmRenderAllPages").addEventListener("click", () => runComicJob("pages"));
  if ($("btnCmAutoAll")) {
    $("btnCmAutoAll").addEventListener("click", async () => {
      if (activeJob && isScriptJobAction(activeJob) && ["queued", "running"].includes(activeJob.status)) {
        return toast("Đang chạy sinh kịch bản chia lô — hãy đợi kịch bản xong rồi bấm Chạy Tự Động A-Z nhé.", "info");
      }
      if (!currentProjectId && $("cmStoryInput")?.value.trim()) {
        const ok = await triggerGenerateScript("idea");
        if (!ok) return;
        toast("Đã khởi chạy sinh kịch bản chia lô — sau khi hoàn tất Bước 1, bấm lại Chạy Tự Động A-Z để vẽ Sheet + Trang!", "info");
        return;
      }
      await runComicJob("auto");
    });
  }

  if ($("cmStep4PartSelect")) {
    $("cmStep4PartSelect").addEventListener("change", () => {
      activeStep4Part = Number($("cmStep4PartSelect").value || 0);
      renderProofList();
      renderWebtoonReader();
    });
  }

  if ($("btnCmRunProof")) {
    $("btnCmRunProof").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án truyện.", "err");
      const btn = $("btnCmRunProof");
      btn.disabled = true;
      try {
        await saveCurrentComic(true);
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/proof`, {
          method: "POST",
          body: JSON.stringify({ pageIds: [], part: activeStep4Part })
        });
        currentProof = res.proof || currentProof;
        renderProofList();
        toast(activeStep4Part > 0 ? `Đã dò & cắt khung xong cho Phần ${activeStep4Part}!` : "Đã dò & cắt khung từng trang xong!", "ok");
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
        await saveCurrentComic(true);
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
    const partParam = activeStep4Part > 0 ? `&part=${encodeURIComponent(activeStep4Part)}` : "";
    window.open(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/export?format=${encodeURIComponent(format)}${partParam}`, "_blank");
  }
  if ($("btnCmExportZip")) $("btnCmExportZip").addEventListener("click", () => triggerExport("zip"));
  if ($("btnCmExportPdf")) $("btnCmExportPdf").addEventListener("click", () => triggerExport("pdf"));
  if ($("btnCmExportCbz")) $("btnCmExportCbz").addEventListener("click", () => triggerExport("cbz"));
  if ($("btnCmExportStrip")) $("btnCmExportStrip").addEventListener("click", () => triggerExport("strip"));

  if ($("btnCmRunOcrProof")) {
    $("btnCmRunOcrProof").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án truyện.", "err");
      const btn = $("btnCmRunOcrProof");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ AI đang đọc chữ trên ảnh...";
      try {
        await saveCurrentComic(true);
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/proof-ocr`, {
          method: "POST",
          body: JSON.stringify({
            part: activeStep4Part,
            pageIds: [],
            account_id: $("cmAccountSelect")?.value || "",
            proxy_id: $("cmProxySelect")?.value || ""
          })
        });
        currentProof = res.proof || currentProof;
        renderProofList();
        const errCnt = Number(res.errorCount || 0);
        toast(errCnt > 0
          ? `OCR đã soát ${res.checkedCount || 0} trang — phát hiện ${errCnt} trang lệch chữ!`
          : `OCR đã soát ${res.checkedCount || 0} trang — chữ thoại khớp chuẩn!`,
        errCnt > 0 ? "warn" : "ok");
      } catch (err) {
        toast("Lỗi AI OCR Proof: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }

  if ($("btnCmRedoOcrErrors")) {
    $("btnCmRedoOcrErrors").addEventListener("click", async () => {
      if (!currentProjectId || !currentProof?.pages || !currentComic?.pages) return;
      const keyNotes = {};
      const errKeys = [];
      for (const pg of currentComic.pages) {
        const pid = pg.id;
        if (activeStep4Part > 0) {
          const pNum = pid === "cover" ? 1 : Number(pg.part || 1);
          if (pNum !== activeStep4Part) continue;
        }
        const pp = currentProof.pages[pid];
        if (pp && pp.ocrOk === false) {
          errKeys.push(pid);
          keyNotes[pid] = buildOcrRedoNote(pp) || "Fix Vietnamese speech bubble spelling accurately";
        }
      }
      if (!errKeys.length) return toast("Không có trang nào bị OCR báo lỗi chữ.", "info");
      await runComicJob("redo", errKeys, 0, {
        redoNote: "Fix Vietnamese spelling inside speech bubbles cleanly while preserving panel composition",
        keepLayout: true,
        keyNotes
      });
    });
  }

  // --- Modal Sửa Sheet / Thêm Look mới ---
  if ($("closeCmEditSheet")) $("closeCmEditSheet").addEventListener("click", closeEditSheetModal);
  if ($("cancelCmEditSheet")) $("cancelCmEditSheet").addEventListener("click", closeEditSheetModal);
  if ($("cmEditSheetModal")) {
    $("cmEditSheetModal").addEventListener("click", (e) => {
      if (e.target === $("cmEditSheetModal")) closeEditSheetModal();
    });
  }
  if ($("btnCmEditSheetSave")) {
    $("btnCmEditSheetSave").addEventListener("click", async () => {
      if (!currentProjectId || !editSheetContext) return;
      const btn = $("btnCmEditSheetSave");
      btn.disabled = true;
      try {
        const payload = {
          key: editSheetContext.key,
          mode: editSheetContext.mode,
          lookKey: $("cmEditSheetLookKey")?.value.trim() || "",
          name: $("cmEditSheetName")?.value.trim() || "",
          category: $("cmEditSheetCat")?.value || "Người",
          part: Number($("cmEditSheetPart")?.value || 0),
          description: $("cmEditSheetDesc")?.value.trim() || ""
        };
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/sheets/update`, {
          method: "POST",
          body: JSON.stringify(payload)
        });
        if (res.project) {
          currentComic = res.project.comic || currentComic;
          currentAssets = res.project.assets || currentAssets;
          currentEstimate = res.project.estimate || currentEstimate;
        }
        closeEditSheetModal();
        renderEstimateBadge();
        renderPagesEditor();
        renderSheetsGrid();
        toast(`Đã lưu sheet ${res.key || editSheetContext.key}!`, "ok");
      } catch (err) {
        toast("Lỗi lưu sheet: " + err.message, "err");
      } finally {
        btn.disabled = false;
      }
    });
  }

  // --- Modal Sửa & Vẽ lại Trang thông minh + Đặt Trang Neo ---
  window.__cmSetAnchorPage = async (pageId) => {
    if (!currentProjectId || !pageId || pageId === "cover") return;
    try {
      const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anchor-page`, {
        method: "POST",
        body: JSON.stringify({ pageId })
      });
      if (res.project) {
        currentComic = res.project.comic || currentComic;
        currentAssets = res.project.assets || currentAssets;
        currentEstimate = res.project.estimate || currentEstimate;
      }
      renderEstimateBadge();
      renderPagesEditor();
      renderPagesGallery();
      toast(`Đã đặt ${pageId} làm Trang Neo!`, "ok");
    } catch (err) {
      toast("Không đặt được Trang Neo: " + err.message, "err");
    }
  };

  function closeRedoPageModal() {
    $("cmRedoPageModal")?.classList.add("hidden");
    redoPageContext = null;
  }

  function renderRedoModalPanels(panels) {
    const box = $("cmRedoPagePanels");
    if (!box) return;
    if (redoPageContext?.isCover) {
      box.innerHTML = `
        <div class="form-group" style="margin-bottom:0;">
          <label style="font-size:12px;">Mô tả trang bìa</label>
          <textarea rows="3" data-redo-cover="1">${escHtml(redoPageContext.coverPrompt || "")}</textarea>
        </div>`;
      return;
    }
    box.innerHTML = (panels || []).map((txt, idx) => `
      <div class="form-group" style="margin-bottom:0;">
        <label style="font-size:11px;" class="muted">Khung #${idx + 1} (giữ thoại trong "..." )</label>
        <textarea rows="2" style="font-size:12px;" data-redo-panel="${idx}">${escHtml(txt)}</textarea>
      </div>
    `).join("");
  }

  window.__cmOpenRedoPageModal = (pageId) => {
    if (!currentComic || !pageId) return;
    const origIdx = (currentComic.pages || []).findIndex((p) => p.id === pageId);
    if (origIdx < 0) return toast("Không tìm thấy trang " + pageId, "err");
    const pg = currentComic.pages[origIdx];
    const isCover = pageId === "cover";
    redoPageContext = {
      pageId,
      origIdx,
      isCover,
      coverPrompt: pg.p || "",
      panels: Array.isArray(pg.panels) ? [...pg.panels] : []
    };
    if ($("cmRedoPageTitle")) $("cmRedoPageTitle").textContent = isCover ? "↻ Sửa & Vẽ lại Bìa (cover)" : `↻ Sửa & Vẽ lại Trang ${pageId}`;
    if ($("cmRedoPageLayout")) {
      $("cmRedoPageLayout").value = pg.layout || "1-2";
      $("cmRedoPageLayout").disabled = isCover;
    }
    if ($("cmRedoPageRefs")) $("cmRedoPageRefs").value = Array.isArray(pg.refs) ? pg.refs.join(", ") : "";
    if ($("cmRedoPageNote")) {
      const ocrNote = buildOcrRedoNote(currentProof?.pages?.[pageId]);
      $("cmRedoPageNote").value = ocrNote;
    }
    if ($("cmRedoKeepLayout")) $("cmRedoKeepLayout").checked = !!currentAssets[pageId]?.url;
    renderRedoModalPanels(redoPageContext.panels);
    $("cmRedoPageModal")?.classList.remove("hidden");
  };

  if ($("cmRedoPageLayout")) {
    $("cmRedoPageLayout").addEventListener("change", () => {
      if (!redoPageContext || redoPageContext.isCover) return;
      const box = $("cmRedoPagePanels");
      const currentVals = box
        ? [...box.querySelectorAll("textarea[data-redo-panel]")].map((el) => el.value)
        : [...redoPageContext.panels];
      const needed = LAYOUT_PANEL_COUNT[$("cmRedoPageLayout").value] || 3;
      while (currentVals.length < needed) currentVals.push("Close-up reaction shot.");
      redoPageContext.panels = currentVals.slice(0, needed);
      renderRedoModalPanels(redoPageContext.panels);
    });
  }
  if ($("closeCmRedoPage")) $("closeCmRedoPage").addEventListener("click", closeRedoPageModal);
  if ($("cancelCmRedoPage")) $("cancelCmRedoPage").addEventListener("click", closeRedoPageModal);
  if ($("cmRedoPageModal")) {
    $("cmRedoPageModal").addEventListener("click", (e) => {
      if (e.target === $("cmRedoPageModal")) closeRedoPageModal();
    });
  }
  if ($("btnCmRedoPageSubmit")) {
    $("btnCmRedoPageSubmit").addEventListener("click", async () => {
      if (!redoPageContext || !currentComic?.pages?.[redoPageContext.origIdx]) return;
      const pg = currentComic.pages[redoPageContext.origIdx];
      pg.refs = ($("cmRedoPageRefs")?.value || "").split(",").map((s) => s.trim()).filter(Boolean);
      const box = $("cmRedoPagePanels");
      if (redoPageContext.isCover) {
        const ta = box?.querySelector("textarea[data-redo-cover]");
        if (ta) pg.p = ta.value;
      } else {
        if ($("cmRedoPageLayout")) pg.layout = $("cmRedoPageLayout").value;
        pg.panels = box ? [...box.querySelectorAll("textarea[data-redo-panel]")].map((el) => el.value) : pg.panels;
      }
      const redoNote = $("cmRedoPageNote")?.value.trim() || "";
      const keepLayout = !!$("cmRedoKeepLayout")?.checked;
      const pid = redoPageContext.pageId;
      closeRedoPageModal();
      renderPagesEditor();
      await runComicJob("redo", [pid], 0, { redoNote, keepLayout });
    });
  }

  // --- Lightbox Xem & So sánh Trước / Sau ---
  function closeLightboxModal() {
    $("cmLightboxModal")?.classList.add("hidden");
    lightboxContext = null;
  }

  window.__cmOpenLightbox = (key, kind = "page") => {
    const asset = currentAssets?.[key];
    if (!asset?.url) return;
    lightboxContext = { key, kind };
    if ($("cmLbTitle")) $("cmLbTitle").textContent = kind === "sheet" ? `🎨 Sheet ${key}` : `📄 Trang ${key}`;
    const metaParts = [];
    if (asset.width && asset.height) metaParts.push(`${asset.width}×${asset.height}`);
    if (asset.redoCount) metaParts.push(`Đã vẽ lại ${asset.redoCount} lần`);
    if (asset.prevUrl) metaParts.push("Có ảnh cũ để so sánh Trước / Sau");
    if ($("cmLbMeta")) $("cmLbMeta").textContent = metaParts.join(" · ") || "Bấm ngoài vùng tối hoặc ESC để đóng";
    if ($("cmLbCurImg")) $("cmLbCurImg").src = asset.url;
    if ($("cmLbCurLabel")) $("cmLbCurLabel").textContent = asset.prevUrl ? "Bản mới nhất (After)" : "Bản hiện tại";
    if ($("cmLbPrevWrap") && $("cmLbPrevImg")) {
      if (asset.prevUrl) {
        $("cmLbPrevImg").src = asset.prevUrl;
        $("cmLbPrevWrap").classList.remove("hidden");
      } else {
        $("cmLbPrevImg").src = "";
        $("cmLbPrevWrap").classList.add("hidden");
      }
    }
    const anchorId = currentComic?.anchor || "1-01";
    if ($("btnCmLbAnchor")) $("btnCmLbAnchor").classList.toggle("hidden", !(kind === "page" && key !== "cover" && key !== anchorId));
    if ($("btnCmLbRedo")) $("btnCmLbRedo").classList.remove("hidden");
    $("cmLightboxModal")?.classList.remove("hidden");
  };

  if ($("closeCmLightbox")) $("closeCmLightbox").addEventListener("click", closeLightboxModal);
  if ($("btnCmLbCloseFooter")) $("btnCmLbCloseFooter").addEventListener("click", closeLightboxModal);
  if ($("cmLightboxModal")) {
    $("cmLightboxModal").addEventListener("click", (e) => {
      if (e.target === $("cmLightboxModal")) closeLightboxModal();
    });
  }
  if ($("btnCmLbAnchor")) {
    $("btnCmLbAnchor").addEventListener("click", async () => {
      const key = lightboxContext?.key;
      if (!key) return;
      closeLightboxModal();
      await window.__cmSetAnchorPage(key);
    });
  }
  if ($("btnCmLbRedo")) {
    $("btnCmLbRedo").addEventListener("click", () => {
      if (!lightboxContext) return;
      const { key, kind } = lightboxContext;
      closeLightboxModal();
      if (kind === "page") window.__cmOpenRedoPageModal(key);
      else runComicJob("redo", [key]);
    });
  }

  // --- Modal Xuất Video Truyện MP4 ---
  function closeVideoModal() {
    $("cmVideoModal")?.classList.add("hidden");
  }

  async function openVideoModal() {
    if (!currentProjectId || !currentComic) return toast("Chưa mở dự án truyện.", "err");
    const partSel = $("cmVidPart");
    if (partSel) {
      const allParts = collectAllComicParts(currentComic);
      if (!allParts.length) allParts.push(1);
      partSel.innerHTML = [
        `<option value="0">Tất cả các Phần (${allParts.length} phần)</option>`,
        ...allParts.map((p) => {
          const title = currentComic.parts?.[String(p)]?.title;
          return `<option value="${p}">Chỉ Phần ${p}${title ? ` · ${escHtml(title)}` : ""}</option>`;
        })
      ].join("");
      partSel.value = String(activeStep4Part || 0);
    }
    if ($("cmVidStatus")) $("cmVidStatus").textContent = "Chọn giọng đọc Muse TTS và nhấn Tạo Video MP4.";
    if ($("cmVidResultBox")) $("cmVidResultBox").classList.add("hidden");
    $("cmVideoModal")?.classList.remove("hidden");

    const vSel = $("cmVidVoice");
    if (vSel) {
      const prevVoice = vSel.value;
      try {
        const res = await apiJson("/api/voices?language=vi");
        const list = res.voices || res.data || (Array.isArray(res) ? res : []);
        vSel.innerHTML = [
          `<option value="">(Không thuyết minh — tự căn 4s/trang)</option>`,
          ...list.map((v) => {
            const vid = v.voice_id || v.id || v.name || "";
            const lbl = `${v.name || vid}${v.gender ? ` (${v.gender})` : ""}`;
            return `<option value="${escHtml(vid)}">${escHtml(lbl)}</option>`;
          })
        ].join("");
        if (prevVoice && [...vSel.options].some((o) => o.value === prevVoice)) {
          vSel.value = prevVoice;
        } else if (list.length) {
          vSel.value = list[0].voice_id || list[0].id || "";
        }
      } catch {
        // Python TTS offline -> keep silent fallback option usable
      }
    }
  }

  if ($("btnCmOpenVideoModal")) $("btnCmOpenVideoModal").addEventListener("click", openVideoModal);
  if ($("closeCmVideoModal")) $("closeCmVideoModal").addEventListener("click", closeVideoModal);
  if ($("cancelCmVideoModal")) $("cancelCmVideoModal").addEventListener("click", closeVideoModal);
  if ($("cmVideoModal")) {
    $("cmVideoModal").addEventListener("click", (e) => {
      if (e.target === $("cmVideoModal")) closeVideoModal();
    });
  }
  if ($("btnCmGenerateVideo")) {
    $("btnCmGenerateVideo").addEventListener("click", async () => {
      if (!currentProjectId) return;
      const btn = $("btnCmGenerateVideo");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang ghép Video MP4...";
      if ($("cmVidStatus")) $("cmVidStatus").textContent = "⏳ Đang tạo giọng đọc TTS + render pan/zoom ffmpeg...";
      try {
        await saveCurrentComic(true);
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/video`, {
          method: "POST",
          body: JSON.stringify({
            part: Number($("cmVidPart")?.value || 0),
            voice: $("cmVidVoice")?.value || "",
            panSpeed: $("cmVidPanSpeed")?.value || "normal",
            burnSubtitles: !!$("cmVidBurnSubs")?.checked,
            includeCards: !!$("cmVidIncludeCards")?.checked
          })
        });
        if ($("cmVidStatus")) {
          $("cmVidStatus").textContent = `✅ Hoàn tất ${res.segmentCount || 0} phân đoạn (~${Number(res.durationSec || 0).toFixed(1)}s).`;
        }
        if ($("cmVidPlayer") && res.videoUrl) {
          $("cmVidPlayer").src = res.videoUrl;
          $("cmVidPlayer").load();
        }
        if ($("cmVidDownloadMp4") && res.videoUrl) {
          $("cmVidDownloadMp4").href = res.videoUrl;
          $("cmVidDownloadMp4").download = res.filename || "comic.mp4";
        }
        if ($("cmVidDownloadSrt")) {
          $("cmVidDownloadSrt").classList.toggle("hidden", !res.srtUrl);
          if (res.srtUrl) {
            $("cmVidDownloadSrt").href = res.srtUrl;
          }
        }
        $("cmVidResultBox")?.classList.remove("hidden");
        toast("Đã xuất Video Truyện MP4 thành công!", "ok");
      } catch (err) {
        if ($("cmVidStatus")) $("cmVidStatus").textContent = "❌ " + err.message;
        toast("Lỗi xuất Video MP4: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }

  // --- Continue Part Modal (AI tiếp mạch / Phần trống) ---
  function renderContVaultPicker() {
    const box = $("cmContVaultPicker");
    if (!box) return;
    if (!cachedVaultChars.length) {
      box.innerHTML = `<span class="muted" style="font-size:12px;">Kho Nhân Vật đang trống.</span>`;
      return;
    }
    box.innerHTML = cachedVaultChars.map((c) => {
      const tag = c.tag || "";
      const active = contVaultTags.has(tag) ? "active" : "";
      return `<button type="button" class="tag-chip ${active}" onclick="window.__cmToggleContVaultTag('${escHtml(tag)}')">${escHtml(c.name || tag)} <span>${escHtml(tag)}</span></button>`;
    }).join("");
  }

  window.__cmToggleContVaultTag = (tag) => {
    if (contVaultTags.has(tag)) contVaultTags.delete(tag);
    else contVaultTags.add(tag);
    renderContVaultPicker();
  };

  function syncContModeUi() {
    const isBlank = !!$("cmContModeBlank")?.checked;
    const allParts = currentComic ? collectAllComicParts(currentComic) : [];
    const nextPart = allParts.length ? Math.max(...allParts) + 1 : 2;
    $("cmContAiBox")?.classList.toggle("hidden", isBlank);
    $("cmContVaultWrap")?.classList.toggle("hidden", isBlank);
    $("cmContBlankBox")?.classList.toggle("hidden", !isBlank);
    if ($("btnCmContSubmit")) {
      $("btnCmContSubmit").textContent = isBlank
        ? `📝 Tạo khung Phần ${nextPart} trống`
        : `➕ Tạo Phần ${nextPart} bằng AI`;
    }
  }

  function closeContinuePartModal() {
    $("cmContinuePartModal")?.classList.add("hidden");
  }

  async function openContinuePartModal() {
    if (!currentProjectId || !currentComic) {
      toast("Vui lòng mở 1 dự án truyện trước khi thêm Phần mới.", "err");
      return;
    }
    if (!cachedVaultChars.length) await loadVaultPicker();
    contVaultTags.clear();
    renderContVaultPicker();

    const allParts = collectAllComicParts(currentComic);
    const prevPart = allParts.length ? Math.max(...allParts) : 1;
    const nextPart = prevPart + 1;
    const prevMeta = currentComic.parts?.[String(prevPart)] || {};
    const prevPages = (currentComic.pages || []).filter((p) => p.id !== "cover" && Number(p.part || 1) === prevPart);
    const lastPg = prevPages[prevPages.length - 1];
    const lastPanels = Array.isArray(lastPg?.panels) ? lastPg.panels.slice(-2).join(" / ") : "";

    if ($("cmContModalTitle")) $("cmContModalTitle").textContent = `➕ Viết tiếp Phần ${nextPart}`;
    if ($("cmContPrevContext")) {
      $("cmContPrevContext").innerHTML = `
        <div><strong>Tiếp nối từ Phần ${prevPart}:</strong> ${escHtml(prevMeta.title || `Phần ${prevPart}`)} (${prevPages.length} trang)</div>
        ${prevMeta.summary ? `<div class="muted" style="margin-top:3px;">Tóm tắt: ${escHtml(prevMeta.summary)}</div>` : ""}
        ${lastPg ? `<div class="muted" style="margin-top:3px;">Kết trang <code>${escHtml(lastPg.id)}</code>: ${escHtml(lastPanels.slice(0, 220))}${lastPanels.length > 220 ? "..." : ""}</div>` : ""}`;
    }
    if ($("cmContPagesCount") && $("cmPagesPerPart")) {
      $("cmContPagesCount").value = $("cmPagesPerPart").value || "auto";
    }
    if ($("cmContPartTitle")) $("cmContPartTitle").value = "";
    if ($("cmContStoryInput")) $("cmContStoryInput").value = "";
    if ($("cmContStoryStats")) $("cmContStoryStats").textContent = "0 từ · 0 ký tự";
    if ($("cmContBlankSummary")) $("cmContBlankSummary").value = "";
    if ($("cmContModeAi")) $("cmContModeAi").checked = true;
    syncContModeUi();
    $("cmContinuePartModal")?.classList.remove("hidden");
  }

  if ($("cmContStoryInput")) {
    $("cmContStoryInput").addEventListener("input", () => {
      const txt = $("cmContStoryInput").value || "";
      const w = countStoryWords(txt);
      const p = estimateStoryPages(w);
      if ($("cmContStoryStats")) {
        $("cmContStoryStats").textContent = txt.trim()
          ? `${w.toLocaleString("vi-VN")} từ · ${txt.length.toLocaleString("vi-VN")} ký tự · ước tính ~${p} trang`
          : "0 từ · 0 ký tự";
      }
    });
  }
  if ($("btnCmContUploadFile") && $("cmContFileInput")) {
    $("btnCmContUploadFile").addEventListener("click", () => $("cmContFileInput").click());
    $("cmContFileInput").addEventListener("change", async (e) => {
      const file = e.target.files?.[0];
      if (!file) return;
      const btn = $("btnCmContUploadFile");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang đọc...";
      try {
        await uploadStoryFileToTarget(file, "continue");
      } catch (err) {
        toast("Lỗi đọc file chương: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
        e.target.value = "";
      }
    });
  }

  if ($("closeCmContModal")) $("closeCmContModal").addEventListener("click", closeContinuePartModal);
  if ($("cancelCmContModal")) $("cancelCmContModal").addEventListener("click", closeContinuePartModal);
  if ($("cmContinuePartModal")) {
    $("cmContinuePartModal").addEventListener("click", (e) => {
      if (e.target === $("cmContinuePartModal")) closeContinuePartModal();
    });
  }
  if ($("cmContModeAi")) $("cmContModeAi").addEventListener("change", syncContModeUi);
  if ($("cmContModeBlank")) $("cmContModeBlank").addEventListener("change", syncContModeUi);

  if ($("btnCmContSuggest")) {
    $("btnCmContSuggest").addEventListener("click", async () => {
      if (!currentProjectId) return;
      const btn = $("btnCmContSuggest");
      const prevTxt = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang nghĩ mạch tiếp...";
      try {
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/suggest-next-part`, {
          method: "POST",
          body: JSON.stringify({
            hint: $("cmContStoryInput")?.value.trim() || "",
            account_id: $("cmAccountSelect")?.value || "",
            proxy_id: $("cmProxySelect")?.value || ""
          })
        });
        if (res.suggestedTitle && $("cmContPartTitle") && !$("cmContPartTitle").value.trim()) {
          $("cmContPartTitle").value = res.suggestedTitle;
        }
        if (res.suggestedOutline && $("cmContStoryInput")) {
          $("cmContStoryInput").value = res.suggestedOutline;
        }
        toast(`Đã gợi ý diễn biến Phần ${res.nextPart || "mới"}!`, "ok");
      } catch (err) {
        toast("Lỗi gợi ý tiếp mạch: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prevTxt;
      }
    });
  }

  if ($("btnCmContSubmit")) {
    $("btnCmContSubmit").addEventListener("click", async () => {
      if (!currentProjectId || !currentComic) return;
      const isBlank = !!$("cmContModeBlank")?.checked;
      const partTitle = $("cmContPartTitle")?.value.trim() || "";
      const pagesRaw = $("cmContPagesCount")?.value || "auto";
      const pagesPerPart = pagesRaw === "auto" ? "auto" : Number(pagesRaw || 8);
      const btn = $("btnCmContSubmit");
      const prevTxt = btn.textContent;
      btn.disabled = true;

      try {
        if (isBlank) {
          btn.textContent = "⏳ Đang tạo khung trang...";
          await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/parts/blank`, {
            method: "POST",
            body: JSON.stringify({
              partTitle,
              pagesPerPart: typeof pagesPerPart === "number" ? pagesPerPart : 8,
              summary: $("cmContBlankSummary")?.value.trim() || ""
            })
          });
          toast("Đã tạo khung Phần mới trống!", "ok");
        } else {
          const storyInput = $("cmContStoryInput")?.value.trim() || "";
          if (!storyInput) {
            toast("Vui lòng nhập diễn biến, tải file chương hoặc bấm 'AI gợi ý tiếp mạch' trước.", "err");
            btn.disabled = false;
            return;
          }
          btn.textContent = "⏳ Đang khởi chạy Phần mới...";
          const presetKey = $("cmStylePreset")?.value || "";
          const styleSituations = STYLE_META[presetKey]?.situations || [];
          const res = await apiJson("/api/comic/script-job", {
            method: "POST",
            body: JSON.stringify({
              mode: "continue_part",
              projectId: currentProjectId,
              title: currentComic.title || "",
              partTitle,
              storyInput,
              visualStyle: $("cmVisualStyle")?.value.trim() || currentComic.visualStyle || "",
              styleSituations,
              language: $("cmLanguage")?.value || currentComic.language || "Vietnamese",
              aspectRatio: $("cmAspectRatio")?.value || currentComic.aspectRatio || "9:16",
              pagesPerPart,
              fidelity: $("cmFidelityMode")?.value || currentComic.fidelity || "faithful",
              selectedVaultTags: [...contVaultTags],
              account_id: $("cmAccountSelect")?.value || "",
              proxy_id: $("cmProxySelect")?.value || ""
            })
          });
          lastScriptDoneCount = -1;
          if (res.job) activeJob = res.job;
          toast("🚀 Đã khởi chạy viết tiếp Phần mới theo lô ≤ 6 trang!", "ok");
        }
        const allParts = collectAllComicParts(currentComic);
        const nextPart = allParts.length ? Math.max(...allParts) + 1 : 2;
        activeStep1Part = nextPart;
        activeStep3Part = nextPart;
        activeStep4Part = nextPart;
        closeContinuePartModal();
        setStep(1);
        await loadComicProjects(currentProjectId);
        if (activeJob && ["queued", "running"].includes(activeJob.status)) startJobWatcher();
      } catch (err) {
        toast("Lỗi tạo Phần mới: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prevTxt;
      }
    });
  }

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

  // --- Step 5: Animation Studio (Storyboard + Video Clips + Merge MP4/SRT) ---
  async function loadAnimVoices() {
    const vSel = $("cmAnimVoice");
    if (!vSel) return;
    const prevVoice = currentAnimation?.voice || vSel.value || "";
    try {
      const res = await apiJson("/api/voices?language=vi");
      const list = res.voices || res.data || (Array.isArray(res) ? res : []);
      if (!list.length) return;
      cachedAnimVoices = list.map((v) => ({
        id: v.voice_id || v.id || v.name || "",
        label: `${v.name || v.voice_id || v.id || ""}${v.gender ? ` (${v.gender})` : ""}`
      })).filter((v) => v.id);
      vSel.innerHTML = [
        `<option value="">Tự động chọn giọng Việt</option>`,
        ...cachedAnimVoices.map((v) => `<option value="${escHtml(v.id)}">${escHtml(v.label)}</option>`)
      ].join("");
      if (prevVoice && [...vSel.options].some((o) => o.value === prevVoice)) {
        vSel.value = prevVoice;
      } else if (cachedAnimVoices[0]) {
        vSel.value = cachedAnimVoices[0].id;
      }
      renderAnimVoiceCastGrid();
    } catch {
      // Python TTS offline -> keep auto fallback
    }
  }

  async function loadAnimBgmTracks() {
    try {
      const res = await apiJson("/api/affiliate/music");
      const list = Array.isArray(res?.tracks) ? res.tracks : [];
      cachedAnimBgmTracks = list;
    } catch {
      cachedAnimBgmTracks = [];
    }
    syncAnimBgmSelect();
  }

  function syncAnimBgmSelect() {
    const sel = $("cmAnimBgmSelect");
    if (!sel) return;
    const anim = currentAnimation || {};
    const curSrc = anim.bgmSource || "";
    const curName = anim.bgmName || "";
    const opts = [`<option value="">Không dùng nhạc nền BGM</option>`];
    if (curSrc.startsWith("project:")) {
      opts.push(`<option value="${escHtml(curSrc)}">📁 Đã tải lên: ${escHtml(curName || curSrc.replace(/^project:/, ""))}</option>`);
    }
    cachedAnimBgmTracks.forEach((t) => {
      const val = `affiliate:${t.id}`;
      const lbl = `🎵 Kho nhạc: ${t.title || t.name || t.filename || t.id}`;
      opts.push(`<option value="${escHtml(val)}">${escHtml(lbl)}</option>`);
    });
    sel.innerHTML = opts.join("");
    if (curSrc && [...sel.options].some((o) => o.value === curSrc)) {
      sel.value = curSrc;
    } else {
      sel.value = "";
    }
    const audioEl = $("cmAnimBgmPreview");
    if (audioEl) {
      if (anim.bgmUrl && curSrc.startsWith("project:")) {
        audioEl.classList.remove("hidden");
        if (audioEl.getAttribute("data-src") !== anim.bgmUrl) {
          audioEl.setAttribute("data-src", anim.bgmUrl);
          audioEl.src = anim.bgmUrl;
        }
      } else {
        audioEl.classList.add("hidden");
      }
    }
  }

  function getAnimSpeakerRoles() {
    const roles = [
      { key: "narrator", label: "🎙️ Người dẫn truyện (Narrator)" },
      { key: "system", label: "🤖 Giọng Hệ thống / Thông báo" }
    ];
    const chars = currentComic?.characters || {};
    Object.entries(chars).forEach(([k, info]) => {
      const name = (info && typeof info === "object" && info.name) ? info.name : k;
      roles.push({ key: k, label: `👤 ${name} (${k})` });
    });
    return roles;
  }

  function renderAnimVoiceCastGrid() {
    const box = $("cmAnimVoiceCastGrid");
    if (!box) return;
    const roles = getAnimSpeakerRoles();
    const cast = (currentAnimation && typeof currentAnimation.voiceCast === "object" && currentAnimation.voiceCast)
      ? currentAnimation.voiceCast
      : {};
    const voiceOpts = [
      `<option value="">Mặc định chung</option>`,
      ...cachedAnimVoices.map((v) => `<option value="${escHtml(v.id)}">${escHtml(v.label)}</option>`)
    ];
    box.innerHTML = roles.map((r) => {
      const cur = cast[r.key] || "";
      const optsHtml = voiceOpts.map((o) => o.replace(`value="${escHtml(cur)}"`, `value="${escHtml(cur)}" selected`)).join("");
      return `
        <div class="comic-anim-cast-row">
          <label>${escHtml(r.label)}</label>
          <select style="font-size:12px;padding:4px 8px;" onchange="window.__cmAnimVoiceCastChange('${escHtml(r.key)}', this.value)">
            ${optsHtml}
          </select>
        </div>`;
    }).join("");
  }

  window.__cmAnimVoiceCastChange = (roleKey, voiceId) => {
    if (!currentAnimation) return;
    if (!currentAnimation.voiceCast || typeof currentAnimation.voiceCast !== "object") {
      currentAnimation.voiceCast = {};
    }
    currentAnimation.voiceCast[roleKey] = voiceId || "";
    saveAnimationChanges(true).catch(() => {});
  };

  function syncAnimControlsFromState() {
    const partSel = $("cmAnimPart");
    if (partSel && currentComic) {
      const allParts = collectAllComicParts(currentComic);
      if (!allParts.length) allParts.push(1);
      partSel.innerHTML = [
        `<option value="0">Tất cả các Phần (${allParts.length} phần)</option>`,
        ...allParts.map((p) => {
          const title = currentComic.parts?.[String(p)]?.title;
          return `<option value="${p}">Chỉ Phần ${p}${title ? ` · ${escHtml(title)}` : ""}</option>`;
        })
      ].join("");
      partSel.value = String(activeStep5Part || 0);
    }
    const anim = currentAnimation || {};
    if ($("cmAnimInputMode") && anim.inputMode) $("cmAnimInputMode").value = anim.inputMode;
    if ($("cmAnimAspect")) $("cmAnimAspect").value = anim.aspectRatio || currentComic?.aspectRatio || "9:16";
    if ($("cmAnimDuration") && anim.defaultDuration) {
      const nd = Number(anim.defaultDuration) >= 9 ? 10 : (Number(anim.defaultDuration) >= 7 ? 8 : 5);
      $("cmAnimDuration").value = String(nd);
      document.querySelectorAll("[data-cm-dur-all]").forEach((b) => {
        b.classList.toggle("active", Number(b.dataset.cmDurAll) === nd);
      });
    }
    if ($("cmAnimAudioMode") && anim.audioMode) $("cmAnimAudioMode").value = anim.audioMode;
    if ($("cmAnimVoice") && anim.voice && [...$("cmAnimVoice").options].some((o) => o.value === anim.voice)) {
      $("cmAnimVoice").value = anim.voice;
    }
    if ($("cmAnimBurnSubs") && typeof anim.burnSubtitles === "boolean") {
      $("cmAnimBurnSubs").checked = anim.burnSubtitles;
    }
    if ($("cmAnimSeamless") && typeof anim.seamless === "boolean") $("cmAnimSeamless").checked = anim.seamless;
    if ($("cmAnimMixSfx") && typeof anim.mixNativeSfx === "boolean") $("cmAnimMixSfx").checked = anim.mixNativeSfx;
    if ($("cmAnimSfxDb") && anim.nativeSfxDb !== undefined) {
      const sv = String(Math.round(Number(anim.nativeSfxDb)));
      if ([...$("cmAnimSfxDb").options].some((o) => o.value === sv)) $("cmAnimSfxDb").value = sv;
    }
    if ($("cmAnimCrossfade") && typeof anim.crossfadeSceneCut === "boolean") $("cmAnimCrossfade").checked = anim.crossfadeSceneCut;
    if ($("cmAnimBgmVol") && anim.bgmVolumeDb !== undefined) {
      const bv = String(Math.round(Number(anim.bgmVolumeDb)));
      if ([...$("cmAnimBgmVol").options].some((o) => o.value === bv)) $("cmAnimBgmVol").value = bv;
    }
    if ($("cmAnimVideoProvider") && anim.videoProvider) {
      $("cmAnimVideoProvider").value = anim.videoProvider;
    }
    if ($("cmAnimGoogleModel") && anim.googleModel) {
      if ([...$("cmAnimGoogleModel").options].some((o) => o.value === anim.googleModel)) {
        $("cmAnimGoogleModel").value = anim.googleModel;
      }
    }
    if ($("cmAnimFallbackMuse") && typeof anim.fallbackToMuse === "boolean") {
      $("cmAnimFallbackMuse").checked = anim.fallbackToMuse;
    }
    refreshAnimAccountSelector();
    const lockEl = $("cmAnimLockBlock");
    if (lockEl && document.activeElement !== lockEl) lockEl.value = anim.lockBlock || "";
    const anchorEl = $("cmAnimVisualAnchor");
    if (anchorEl && document.activeElement !== anchorEl) anchorEl.value = anim.visualAnchor || "";
    const seedEl = $("cmAnimSeed");
    if (seedEl && document.activeElement !== seedEl) seedEl.value = anim.lockedSeed || "";
    const dnaBadge = $("cmAnimDnaBadge");
    if (dnaBadge) {
      if (anim.lockBlock) {
        dnaBadge.textContent = `✓ Đã tự khóa DNA${anim.lockedSeed ? ` · Seed #${anim.lockedSeed}` : ""}`;
        dnaBadge.className = "badge badge-ok";
      } else {
        dnaBadge.textContent = "Tự khóa khi lập Storyboard";
        dnaBadge.className = "badge badge-ghost";
      }
    }
    syncAnimBgmSelect();
    renderAnimVoiceCastGrid();
  }

  function getFilteredAnimScenes() {
    const all = Array.isArray(currentAnimation?.scenes) ? currentAnimation.scenes : [];
    const part = Number(activeStep5Part || 0);
    return all.filter((s) => part === 0 || Number(s.part || 1) === part);
  }

  function renderAnimFinalEpisodeBox() {
    const box = $("cmAnimFinalBox");
    if (!box) return;
    const eps = currentAnimation?.episodes || {};
    const partKey = String(Number(activeStep5Part || 0));
    const ep = eps[partKey] || (partKey === "0" ? Object.values(eps)[0] : null);
    const player = $("cmAnimFinalPlayer");
    if (!ep?.videoUrl) {
      box.classList.add("hidden");
      if (player) {
        player.pause();
        player.removeAttribute("data-src");
        player.removeAttribute("src");
      }
      return;
    }
    box.classList.remove("hidden");
    if ($("cmAnimFinalTitle")) {
      $("cmAnimFinalTitle").textContent = Number(partKey) > 0
        ? `🎬 Tập Hoạt Hình · Phần ${partKey}`
        : `🎬 Tập Hoạt Hình Hoàn Chỉnh`;
    }
    if ($("cmAnimFinalStatus")) {
      $("cmAnimFinalStatus").textContent = `${ep.segmentCount || 0} cảnh · ~${Number(ep.durationSec || 0).toFixed(1)}s`;
    }
    if (player && player.getAttribute("data-src") !== ep.videoUrl) {
      player.setAttribute("data-src", ep.videoUrl);
      player.src = ep.videoUrl;
      player.load();
    }
    if ($("cmAnimFinalDownloadMp4")) {
      $("cmAnimFinalDownloadMp4").href = ep.videoUrl;
      $("cmAnimFinalDownloadMp4").download = ep.filename || "comic_anim.mp4";
    }
    if ($("cmAnimFinalDownloadSrt")) {
      $("cmAnimFinalDownloadSrt").classList.toggle("hidden", !ep.srtUrl);
      if (ep.srtUrl) $("cmAnimFinalDownloadSrt").href = ep.srtUrl;
    }
  }

  function formatRenderDuration(ms) {
    const val = Number(ms || 0);
    if (!Number.isFinite(val) || val <= 0) return "--";
    const sec = val / 1000;
    if (sec >= 60) {
      const m = Math.floor(sec / 60);
      const s = Math.round(sec % 60);
      return `${m}m ${s}s`;
    }
    return `${sec.toFixed(1)}s`;
  }

  function renderAnimStatusBadge(sc, isDrawing, isDone, isFailed) {
    const stage = String(sc?.renderStage || "").toLowerCase();
    if (isDrawing) {
      if (stage === "queued") return `<span class="badge badge-drawing">⏳ Hàng đợi</span>`;
      if (stage === "compressing") return `<span class="badge badge-drawing">🗜️ Nén ảnh</span>`;
      if (stage === "uploading") return `<span class="badge badge-drawing">⬆️ Tải ảnh</span>`;
      if (stage === "attaching") return `<span class="badge badge-drawing">📎 Gắn ảnh</span>`;
      if (stage === "submitting") return `<span class="badge badge-drawing">📤 Gửi lệnh</span>`;
      if (stage === "approved") return `<span class="badge badge-drawing">✅ Đã duyệt</span>`;
      if (stage === "downloading") return `<span class="badge badge-drawing">⬇️ Tải MP4</span>`;
      if (stage === "cleaning_chat") return `<span class="badge badge-drawing">🧹 Xóa chat</span>`;
      return `<span class="badge badge-drawing">🎬 Đang render</span>`;
    }
    if (isFailed) return `<span class="badge badge-err" title="${escHtml(sc?.lastError || "Lỗi render")}">❌ Lỗi</span>`;
    if (isDone) return `<span class="badge badge-ok">✅ Đã xong</span>`;
    if (stage === "stopped") return `<span class="badge badge-warn">⏹ Đã dừng</span>`;
    return `<span class="badge badge-warn">⏸ Chờ render</span>`;
  }

  function renderAnimChatCleanupBadge(sc) {
    if (!sc) return "";
    const cd = sc.chatDeleted;
    const note = String(sc.chatDeleteNote || "").trim();
    if (cd === true) {
      return `<span class="badge badge-ok" title="${escHtml(note || "Đã xóa đoạn chat sau khi nhận video")}">🧹 Đã xóa chat</span>`;
    }
    if (cd === false) {
      const shortNote = note ? ` (${note.slice(0, 42)})` : "";
      return `<span class="badge badge-warn" title="${escHtml(note || "Chưa xóa được đoạn chat")}">⚠️ Chưa xóa chat${escHtml(shortNote)}</span>`;
    }
    if (note === "disabled") {
      return `<span class="badge badge-ghost" title="Đang tắt công tắc tự xóa chat">Giữ chat</span>`;
    }
    return "";
  }

  function renderAnimStatusText(sc, isDrawing, isDone, isFailed) {
    const stage = String(sc?.renderStage || "").toLowerCase();
    const detail = String(sc?.renderStageDetail || "").trim();
    if (isDrawing) {
      if (detail) return detail;
      if (stage === "queued") return "Đang xếp hàng (queued)";
      if (stage === "compressing") return "Đang nén ảnh tham chiếu";
      if (stage === "uploading") return "Đang batch upload ảnh lên Google Flow";
      if (stage === "attaching") return "Đang gắn ảnh tham chiếu vào prompt";
      if (stage === "submitting") return "Đang gửi prompt dựng video";
      if (stage === "approved") return "Đã duyệt tạo video, đang render";
      if (stage === "downloading") return "Đang tải MP4";
      if (stage === "cleaning_chat") return "Đang xóa đoạn chat Google Flow";
      return "Đang render (running)";
    }
    if (isFailed) return "Render lỗi";
    if (isDone) return "Hoàn tất";
    if (stage === "stopped") return "Đã dừng (lỗi cảnh trước)";
    return "Chờ render";
  }

  function syncLiveAnimTimers() {
    const updateAll = () => {
      const els = document.querySelectorAll('#cmAnimScenesList .cm-anim-timer[data-started]');
      let anyActive = false;
      const now = Date.now();
      els.forEach((el) => {
        const st = Number(el.getAttribute("data-started") || 0);
        if (st > 0) {
          anyActive = true;
          el.textContent = formatRenderDuration(Math.max(0, now - st));
        }
      });
      if (!anyActive && animTimerTick) {
        clearInterval(animTimerTick);
        animTimerTick = null;
      }
    };
    const hasLive = !!document.querySelector('#cmAnimScenesList .cm-anim-timer[data-started]:not([data-started="0"])');
    if (hasLive) {
      updateAll();
      if (!animTimerTick) animTimerTick = setInterval(updateAll, 500);
    } else if (animTimerTick) {
      clearInterval(animTimerTick);
      animTimerTick = null;
    }
  }

  function renderAnimStopAlert(visibleScenes) {
    const box = $("cmAnimStopAlert");
    if (!box) return;
    const isAnimJob = activeJob && String(activeJob.action || "").startsWith("anim");
    const jobStoppedOnErr = isAnimJob
      && activeJob.id !== dismissedStopAlertJobId
      && (activeJob.status === "failed" || activeJob.abortedOnError);
    const failedScene = (visibleScenes || []).find((s) => s.status === "failed");

    if (!jobStoppedOnErr && !failedScene) {
      box.classList.add("hidden");
      box.innerHTML = "";
      return;
    }

    const msg = (jobStoppedOnErr && (activeJob.stopReason || activeJob.lastError))
      || (failedScene ? `${failedScene.sceneId}: ${failedScene.lastError || "Render cảnh lỗi"}` : "Render cảnh Bước 5 bị lỗi.");
    const accTxt = failedScene?.renderAccountLabel || failedScene?.renderAccountId || "";
    const durTxt = Number(failedScene?.renderDurationMs || 0) > 0 ? formatRenderDuration(failedScene.renderDurationMs) : "";
    const metaBits = [
      accTxt ? `TK: ${escHtml(accTxt)}` : "",
      durTxt ? `Thời gian: ${escHtml(durTxt)}` : ""
    ].filter(Boolean).join(" · ");

    box.classList.remove("hidden");
    box.innerHTML = `
      <div style="flex:1;min-width:220px;">
        <strong>🛑 ${jobStoppedOnErr && activeJob.action === "anim_auto" ? "Tự động A-Z Bước 5 đã dừng vì render cảnh bị lỗi" : "Có cảnh Bước 5 render bị lỗi"}</strong>
        <div style="margin-top:4px;font-size:12px;color:#fecdd3;">${escHtml(msg)}${metaBits ? ` (${metaBits})` : ""}</div>
      </div>
      <div class="btn-group">
        ${failedScene ? `<button class="btn btn-secondary btn-sm" type="button" onclick="window.__cmAnimRenderOne('${escHtml(failedScene.sceneId)}')">↻ Render lại cảnh lỗi</button>` : ""}
        <button class="btn btn-ghost btn-sm" type="button" onclick="window.__cmDismissStopAlert()">Đóng</button>
      </div>`;
  }

  window.__cmDismissStopAlert = () => {
    if (activeJob?.id) dismissedStopAlertJobId = activeJob.id;
    const box = $("cmAnimStopAlert");
    if (box) {
      box.classList.add("hidden");
      box.innerHTML = "";
    }
  };

  function renderFrameQualityBadge(q) {
    if (!q || typeof q !== "object") return "";
    const luma = Number(q.meanLuma || 0).toFixed(1);
    const sharp = Number(q.sharpness || 0).toFixed(1);
    const isWarn = !!(q.darkWarning || q.blurWarning);
    const lbl = q.label || (isWarn ? "Cảnh báo frame" : "Sắc nét");
    const tip = `Độ sáng: ${luma} · Độ nét cạnh: ${sharp}`;
    return `<span class="comic-anim-frame-badge ${isWarn ? "warn" : "ok"}" title="${escHtml(tip)}">${isWarn ? "⚠️" : "✓"} ${escHtml(lbl)}</span>`;
  }

  function renderAnimFilterBar(allVisible, drawingKeys, jobRunning) {
    const bar = $("cmAnimFilterBar");
    if (!bar) return;
    if (!allVisible.length) {
      bar.classList.add("hidden");
      bar.innerHTML = "";
      return;
    }
    let cntPending = 0, cntRunning = 0, cntDone = 0, cntFailed = 0, cntAmbient = 0;
    allVisible.forEach((sc) => {
      const dr = drawingKeys.has(sc.sceneId) || (sc.status === "rendering" && jobRunning);
      const dn = !dr && sc.status === "done" && !!sc.videoUrl;
      const fl = !dr && sc.status === "failed";
      const aType = sc.audioType || (String(sc.dialogue || "").trim() ? "dialogue" : "ambient_only");
      if (aType === "ambient_only") cntAmbient++;
      if (dr) cntRunning++;
      else if (dn) cntDone++;
      else if (fl) cntFailed++;
      else cntPending++;
    });
    const pills = [
      ["all", `Tất cả (${allVisible.length})`],
      ["pending", `⏸ Chờ render (${cntPending})`],
      ["rendering", `⏳ Đang chạy (${cntRunning})`],
      ["done", `✅ Đã xong (${cntDone})`],
      ["failed", `❌ Lỗi (${cntFailed})`],
      ["ambient_only", `🌿 Chỉ môi trường (${cntAmbient})`]
    ];
    const normDurs = new Set(allVisible.map((sc) => {
      const n = Number(sc.durationSec || 5);
      return n >= 9 ? 10 : (n >= 7 ? 8 : 5);
    }));
    const uniformDur = normDurs.size === 1 ? [...normDurs][0] : 0;
    bar.classList.remove("hidden");
    bar.innerHTML = pills.map(([k, lbl]) =>
      `<button type="button" class="tag-chip ${animStatusFilter === k ? "active" : ""}" onclick="window.__cmSetAnimFilter('${k}')">${lbl}</button>`
    ).join("") + `
      <span class="cm-dur-all-inline" role="group" aria-label="Đặt thời lượng cho tất cả cảnh">
        <span class="muted" style="font-size:12px;white-space:nowrap;">⏱ Tất cả:</span>
        ${[5, 8, 10].map((sec) => `<button type="button" class="cm-dur-pill ${uniformDur === sec ? "active" : ""}" onclick="window.__cmAnimSetAllDuration(${sec})" title="Đặt ${sec} giây cho tất cả ${allVisible.length} cảnh">${sec}s</button>`).join("")}
      </span>`;
  }

  window.__cmSetAnimFilter = (k) => {
    animStatusFilter = k || "all";
    renderAnimationStudio();
  };

  window.__cmAnimSetAllDuration = (sec) => {
    applyDurationToAllAnimScenes(sec);
  };

  function renderAnimationStudio() {
    syncAnimControlsFromState();
    renderAnimFinalEpisodeBox();
    const listBox = $("cmAnimScenesList");
    if (!listBox) return;

    if (!currentProjectId || !currentComic) {
      if ($("cmAnimSummaryBadge")) $("cmAnimSummaryBadge").textContent = "Chưa mở dự án";
      renderAnimStopAlert([]);
      renderAnimFilterBar([], new Set(), false);
      syncLiveAnimTimers();
      listBox.innerHTML = `<div class="empty-state">Mở 1 dự án truyện đã vẽ trang ở Bước 3, sau đó bấm <b>🧠 Lên Storyboard Hoạt Hình</b>.</div>`;
      return;
    }

    const partVisible = getFilteredAnimScenes();
    renderAnimStopAlert(partVisible);
    const drawingKeys = getActiveDrawingKeysSet();
    const jobRunning = !!(activeJob && ["queued", "running"].includes(activeJob.status));
    renderAnimFilterBar(partVisible, drawingKeys, jobRunning);

    const doneCount = partVisible.filter((s) => s.status === "done" && s.videoUrl).length;
    const failCount = partVisible.filter((s) => s.status === "failed" && !drawingKeys.has(s.sceneId)).length;

    if ($("cmAnimSummaryBadge")) {
      $("cmAnimSummaryBadge").textContent = partVisible.length
        ? `${doneCount}/${partVisible.length} cảnh đã render${failCount ? ` · ${failCount} lỗi` : ""}`
        : "Chưa có Storyboard";
    }
    if ($("btnCmAnimRetryFailed")) {
      $("btnCmAnimRetryFailed").classList.toggle("hidden", failCount === 0);
      $("btnCmAnimRetryFailed").textContent = `↻ Render lại ${failCount} cảnh lỗi`;
    }

    if (!partVisible.length) {
      syncLiveAnimTimers();
      listBox.innerHTML = `<div class="empty-state">Chưa có danh sách cảnh hoạt hình cho phạm vi này.<br/>Bấm <b>🧠 Lên Storyboard Hoạt Hình</b> để AI chuyển các khung truyện đã vẽ (Bước 3) thành kịch bản chuyển động Video + lời thoại, hoặc bấm <b>⚡ Chạy Tự Động A-Z</b>.</div>`;
      return;
    }

    const visible = partVisible.filter((sc) => {
      if (animStatusFilter === "all") return true;
      if (animStatusFilter === "ambient_only") {
        const aType = sc.audioType || (String(sc.dialogue || "").trim() ? "dialogue" : "ambient_only");
        return aType === "ambient_only";
      }
      const dr = drawingKeys.has(sc.sceneId) || (sc.status === "rendering" && jobRunning);
      const dn = !dr && sc.status === "done" && !!sc.videoUrl;
      const fl = !dr && sc.status === "failed";
      if (animStatusFilter === "rendering") return dr;
      if (animStatusFilter === "done") return dn;
      if (animStatusFilter === "failed") return fl;
      return !dr && !dn && !fl;
    });

    if (!visible.length) {
      syncLiveAnimTimers();
      listBox.innerHTML = `<div class="empty-state">Không có cảnh nào thuộc bộ lọc hiện tại. Bấm <b>Tất cả</b> ở thanh lọc phía trên để xem đủ ${partVisible.length} cảnh.</div>`;
      return;
    }

    const speakerRoles = getAnimSpeakerRoles();
    const allScenes = currentAnimation.scenes || [];
    listBox.innerHTML = visible.map((sc) => {
      const realIdx = allScenes.indexOf(sc);
      const partIdx = partVisible.indexOf(sc);
      const isDrawing = drawingKeys.has(sc.sceneId) || (sc.status === "rendering" && jobRunning);
      const isDone = !isDrawing && sc.status === "done" && !!sc.videoUrl;
      const isFailed = !isDrawing && sc.status === "failed";
      const failErr = sc.lastError || "";
      const accDisplay = sc.renderAccountLabel || sc.renderAccountId || (isDrawing ? "Đang phân bổ TK..." : "--");
      const startedAtNum = isDrawing ? Number(sc.renderStartedAt || 0) : 0;
      const durText = isDrawing
        ? formatRenderDuration(startedAtNum > 0 ? Math.max(0, Date.now() - startedAtNum) : Number(sc.renderDurationMs || 0))
        : formatRenderDuration(sc.renderDurationMs);
      const refsHtml = (Array.isArray(sc.refs) ? sc.refs : [])
        .map((r) => `<span class="badge badge-ghost" style="font-size:10px;">${escHtml(r)}</span>`)
        .join(" ");
      const kfHtml = sc.keyframeUrl
        ? `<img class="comic-anim-thumb" src="${escHtml(sc.keyframeUrl)}" alt="${escHtml(sc.sceneId)}" title="Ảnh keyframe đầu vào" onclick="window.__cmPreviewUrl('${escHtml(sc.keyframeUrl)}', '${escHtml(sc.sceneId)}')" />`
        : `<div class="comic-anim-placeholder">Chưa có ảnh khung hình</div>`;
      const videoHtml = isDone
        ? `<video class="comic-anim-clip-video" controls playsinline preload="metadata" src="${escHtml(sc.videoUrl)}"></video>`
        : `<div class="comic-anim-placeholder">${isDrawing ? "⏳ Muse AI Video đang tạo chuyển động..." : (isFailed ? "❌ Render lỗi — xem chi tiết bên dưới" : "Chưa render clip MP4")}</div>`;
      const teleHtml = `
        <div class="comic-anim-telemetry">
          <div class="comic-anim-tele-row">
            <span class="comic-anim-tele-lbl">Status render:</span>
            <span class="comic-anim-tele-val" title="${escHtml(renderAnimStatusText(sc, isDrawing, isDone, isFailed))}">${escHtml(renderAnimStatusText(sc, isDrawing, isDone, isFailed))}</span>
          </div>
          <div class="comic-anim-tele-row">
            <span class="comic-anim-tele-lbl">Tài khoản:</span>
            <span class="comic-anim-tele-val" title="${escHtml(accDisplay)}">${escHtml(accDisplay)}</span>
          </div>
          <div class="comic-anim-tele-row">
            <span class="comic-anim-tele-lbl">Thời gian:</span>
            <span class="comic-anim-tele-val cm-anim-timer" data-started="${startedAtNum}">${escHtml(durText)}</span>
          </div>
          ${sc.chatDeleted === true || sc.chatDeleted === false || sc.chatDeleteNote === "disabled" ? `
          <div class="comic-anim-tele-row">
            <span class="comic-anim-tele-lbl">Đoạn chat:</span>
            <span class="comic-anim-tele-val">${renderAnimChatCleanupBadge(sc)}</span>
          </div>` : ""}
        </div>`;

      const prevVisible = partIdx > 0 ? partVisible[partIdx - 1] : null;
      const samePartPrev = !!(prevVisible && Number(prevVisible.part || 1) === Number(sc.part || 1));
      const normDur = Number(sc.durationSec || 5) >= 9 ? 10 : (Number(sc.durationSec || 5) >= 7 ? 8 : 5);
      const refHint = sc.usedStartFrame
        ? `<div class="muted" style="font-size:10.5px;color:#4ade80;">✅ Đã nối Start Frame${sc.usedTargetKeyframe ? " + Keyframe đích" : ""}</div>`
        : (sc.linkPrevFrame && samePartPrev && isDone
            ? `<div class="muted" style="font-size:10.5px;color:#fbbf24;">⚠️ Clip cũ chưa nối Frame cuối — bấm render lại để nối</div>`
            : "");
      const startPreviewHtml = sc.startFrameUrl
        ? `<div style="display:flex;align-items:center;justify-content:space-between;gap:4px;flex-wrap:wrap;"><span class="muted" style="font-size:10.5px;">Start Frame</span>${renderFrameQualityBadge(sc.startFrameQuality)}</div><img class="comic-anim-thumb" style="max-height:68px;" src="${escHtml(sc.startFrameUrl)}" title="Start Frame lấy từ Frame cuối cảnh trước" onclick="window.__cmPreviewUrl('${escHtml(sc.startFrameUrl)}', 'Start Frame ${escHtml(sc.sceneId)}')" />`
        : (sc.linkPrevFrame && samePartPrev
            ? `<div class="muted" style="font-size:10.5px;">🔗 Sẽ tự lấy Frame cuối của <b>${escHtml(prevVisible.sceneId)}</b> làm Start Frame khi render</div>`
            : "");
      const curSpeaker = sc.speaker || "narrator";
      const speakerOptsHtml = [
        ...speakerRoles.map((r) => `<option value="${escHtml(r.key)}" ${curSpeaker === r.key ? "selected" : ""}>${escHtml(r.label)}</option>`),
        (!speakerRoles.some((r) => r.key === curSpeaker) && curSpeaker)
          ? `<option value="${escHtml(curSpeaker)}" selected>${escHtml(curSpeaker)}</option>`
          : ""
      ].join("");

      return `
        <div class="comic-anim-card ${isDrawing ? "is-drawing" : ""} ${isFailed ? "is-failed" : ""}">
          <div class="comic-anim-left">
            ${kfHtml}
            <label class="checkbox-inline" style="margin:0;font-size:12px;">
              <input type="checkbox" ${sc.enabled !== false ? "checked" : ""} onchange="window.__cmAnimFieldChange(${realIdx}, 'enabled', this.checked)" />
              <span>Gộp khi ghép tập</span>
            </label>
            <div class="cm-dur-pills" role="group" aria-label="Chọn thời lượng cảnh">
              ${[5, 8, 10].map((sec) => `<button type="button" class="cm-dur-pill ${normDur === sec ? "active" : ""}" onclick="window.__cmAnimSetSceneDuration(${realIdx}, ${sec})">${sec}s</button>`).join("")}
            </div>
            <label class="checkbox-inline" style="margin:0;font-size:12px;">
              <input type="checkbox" ${sc.linkPrevFrame ? "checked" : ""} onchange="window.__cmAnimFieldChange(${realIdx}, 'linkPrevFrame', this.checked)" />
              <span>🔗 Nối tiếp cảnh trước (Frame cuối → Start)</span>
            </label>
            <label class="checkbox-inline" style="margin:0;font-size:11.5px;${sc.linkPrevFrame ? "" : "opacity:0.55;"}" title="Khi đã bật Nối Frame cuối, tick thêm ô này nếu cảnh đổi góc máy/thêm đạo cụ mới để gửi kèm Keyframe Bước 3 làm bố cục đích (bỏ bóng thoại)">
              <input type="checkbox" ${sc.useTargetKeyframe ? "checked" : ""} ${sc.linkPrevFrame ? "" : "disabled"} onchange="window.__cmAnimFieldChange(${realIdx}, 'useTargetKeyframe', this.checked)" />
              <span>🎯 Kèm Keyframe panel đích</span>
            </label>
            ${refHint}
            ${startPreviewHtml}
            ${sc.lastFrameUrl ? `<div style="display:flex;align-items:center;justify-content:space-between;gap:4px;flex-wrap:wrap;"><span class="muted" style="font-size:10.5px;">Frame cuối</span>${renderFrameQualityBadge(sc.lastFrameQuality)}</div><img class="comic-anim-thumb" style="max-height:68px;" src="${escHtml(sc.lastFrameUrl)}" title="Frame cuối cảnh này (dùng làm Start Frame cảnh sau)" onclick="window.__cmPreviewUrl('${escHtml(sc.lastFrameUrl)}', 'Frame cuối ${escHtml(sc.sceneId)}')" />` : ""}
          </div>
          <div class="comic-anim-fields">
            <div class="comic-anim-head">
              <strong>#${partIdx + 1} · Phần ${escHtml(sc.part || 1)} · Trang <code>${escHtml(sc.pageId || "")}</code> · Khung ${escHtml(sc.panelIndex || 1)}</strong>
              <span style="display:inline-flex;align-items:center;gap:6px;flex-wrap:wrap;">
                ${renderAnimChatCleanupBadge(sc)}
                ${renderAnimStatusBadge(sc, isDrawing, isDone, isFailed)}
              </span>
            </div>
            ${refsHtml ? `<div style="display:flex;gap:4px;flex-wrap:wrap;">${refsHtml}</div>` : ""}
            <div class="cm-anim-motion-grid">
              <div class="form-group" style="margin:0;">
                <label style="font-size:11px;">② Hành động tiếp nối (tiếng Anh)</label>
                <textarea rows="2" style="font-size:12px;" oninput="window.__cmAnimFieldChange(${realIdx}, 'action', this.value)">${escHtml(sc.action || sc.motionPrompt || "")}</textarea>
              </div>
              <div class="form-group" style="margin:0;">
                <label style="font-size:11px;">③ Chuyển động máy quay (Camera)</label>
                <textarea rows="2" style="font-size:12px;" oninput="window.__cmAnimFieldChange(${realIdx}, 'camera', this.value)">${escHtml(sc.camera || "")}</textarea>
              </div>
            </div>
            ${(() => {
              const aType = sc.audioType || (String(sc.dialogue || "").trim() ? "dialogue" : "ambient_only");
              const isAmb = aType === "ambient_only";
              const modeBtns = [
                ["dialogue", "🗣️ Thoại"],
                ["narration", "📖 Dẫn truyện"],
                ["ambient_only", "🌿 Chỉ môi trường"]
              ].map(([m, lbl]) =>
                `<button type="button" class="cm-anim-audio-pill ${aType === m ? "active" : ""}" data-mode="${m}" onclick="window.__cmAnimSetAudioType(${realIdx}, '${m}')">${lbl}</button>`
              ).join("");
              return `
                <div class="cm-anim-audio-box ${isAmb ? "is-ambient" : ""}">
                  <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;flex-wrap:wrap;">
                    <label style="font-size:11px;margin:0;font-weight:600;">🔊 Chế độ âm thanh cảnh này</label>
                    <span class="muted" style="font-size:10.5px;">${isAmb ? "Không lồng tiếng · Chỉ tiếng môi trường" : (aType === "narration" ? "Giọng kể chuyện + SFX nhẹ" : "Giọng nhân vật + SFX nhẹ")}</span>
                  </div>
                  <div class="cm-anim-audio-pills" role="group" aria-label="Chế độ âm thanh cảnh">${modeBtns}</div>
                  <div class="form-group" style="margin:0;">
                    <label style="font-size:10.5px;" class="muted">🌿 Tiếng môi trường / SFX (gửi vào Video AI)</label>
                    <input type="text" style="font-size:12px;padding:4px 8px;" value="${escHtml(sc.ambientSfx || "")}" placeholder="VD: crackling candle flame, distant night cicadas, soft wind..." oninput="window.__cmAnimFieldChange(${realIdx}, 'ambientSfx', this.value)" />
                  </div>
                  ${isAmb ? `<div class="cm-anim-ambient-note">🔇 Tắt TTS &amp; tắt phụ đề cảnh này — giữ 100% âm thanh môi trường (0dB) khi ghép MP4 và khóa prompt Video AI không sinh giọng nói.</div>` : ""}
                  <div class="cm-anim-tts-wrap ${isAmb ? "is-muted" : ""}" style="display:flex;flex-direction:column;gap:6px;">
                    <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;">
                      <label style="font-size:11px;margin:0;">Người nói (TTS):</label>
                      <select style="font-size:12px;padding:3px 8px;max-width:240px;" ${isAmb ? "disabled" : ""} onchange="window.__cmAnimFieldChange(${realIdx}, 'speaker', this.value)">
                        ${speakerOptsHtml}
                      </select>
                    </div>
                    <div class="form-group" style="margin:0;">
                      <label style="font-size:11px;">Lời thoại TTS / Phụ đề tiếng Việt</label>
                      <textarea rows="2" style="font-size:12px;" ${isAmb ? "disabled" : ""} placeholder="${isAmb ? "Đang bật Chỉ môi trường (không lồng tiếng)..." : "Nhập lời thoại hoặc dẫn truyện tiếng Việt..."}" oninput="window.__cmAnimFieldChange(${realIdx}, 'dialogue', this.value)">${escHtml(sc.dialogue || "")}</textarea>
                    </div>
                  </div>
                </div>`;
            })()}
            ${isFailed && failErr ? `<div style="font-size:11px;color:#fda4af;">${escHtml(failErr.slice(0, 260))}</div>` : ""}
          </div>
          <div class="comic-anim-right">
            ${videoHtml}
            ${teleHtml}
            <div class="btn-group" style="flex-wrap:wrap;">
              <button class="btn btn-secondary btn-sm" type="button" ${isDrawing ? "disabled" : ""} onclick="window.__cmAnimRenderOne('${escHtml(sc.sceneId)}')">${isDrawing ? "⏳ Đang dựng..." : (isDone ? "↻ Render lại" : "🎬 Render cảnh")}</button>
              <button class="btn btn-ghost btn-sm" type="button" title="Xem chính xác prompt cuối và thứ tự 1-4 ảnh gửi lên Muse AI" onclick="window.__cmAnimPreviewPrompt('${escHtml(sc.sceneId)}')">👁️ Prompt</button>
              ${isDone ? `<button class="btn btn-ghost btn-sm" type="button" title="Trích lại Frame cuối sang cảnh sau" onclick="window.__cmAnimExtractFrame('${escHtml(sc.sceneId)}')">📸 Lấy Frame cuối</button>` : ""}
              ${isDone ? `<a class="btn btn-ghost btn-sm" href="${escHtml(sc.videoUrl)}" download="${escHtml(sc.sceneId)}.mp4">⬇️ MP4</a>` : ""}
              <button class="btn btn-ghost btn-sm" type="button" title="Xóa cảnh khỏi Storyboard" onclick="window.__cmAnimRemoveScene(${realIdx})">🗑️</button>
            </div>
          </div>
        </div>`;
    }).join("");
    syncLiveAnimTimers();
  }

  window.__cmClosePromptPreview = () => {
    $("cmAnimPromptModal")?.classList.add("hidden");
  };

  window.__cmAnimPreviewPrompt = async (sceneId) => {
    if (!currentProjectId || !sceneId) return;
    try {
      await saveAnimationChanges(true);
      const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anim/preview-prompt`, {
        method: "POST",
        body: JSON.stringify({ sceneId })
      });
      if ($("cmAnimPromptTitle")) $("cmAnimPromptTitle").textContent = `👁️ Prompt cuối · ${sceneId}`;
      if ($("cmAnimPromptMeta")) {
        $("cmAnimPromptMeta").textContent =
          `Tỉ lệ: ${res.aspectRatio || "9:16"} · Thời lượng: ${res.durationSec || 5}s · Độ dài: ${res.promptLength || 0} ký tự · `
          + (res.hasStartFrame ? (res.usedTargetKeyframe ? "Nối Start Frame + Keyframe đích" : "Nối Start Frame + Sheet sạch") : "Khởi đầu từ Keyframe Bước 3");
      }
      if ($("cmAnimPromptRefs")) {
        const refs = Array.isArray(res.refs) ? res.refs : [];
        $("cmAnimPromptRefs").innerHTML = refs.length
          ? refs.map((r) => `
              <div class="comic-anim-prompt-ref-card">
                ${r.url ? `<img src="${escHtml(r.url)}" alt="#${r.slot}" onclick="window.__cmPreviewUrl('${escHtml(r.url)}', 'Ref #${r.slot}')" />` : ""}
                <div><strong>#${r.slot}</strong> · ${escHtml(r.label || r.role || "")}</div>
              </div>`).join("")
          : `<div class="muted">Không có ảnh tham chiếu nào.</div>`;
      }
      if ($("cmAnimPromptText")) $("cmAnimPromptText").value = res.prompt || "";
      $("cmAnimPromptModal")?.classList.remove("hidden");
    } catch (err) {
      toast("Lỗi xem trước Prompt: " + err.message, "err");
    }
  };

  window.__cmPreviewUrl = (url, title) => {
    if (!url) return;
    lightboxContext = null;
    if ($("cmLbTitle")) $("cmLbTitle").textContent = title || "🎬 Keyframe Hoạt Hình";
    if ($("cmLbMeta")) $("cmLbMeta").textContent = "Bấm ngoài vùng tối hoặc ESC để đóng";
    if ($("cmLbCurImg")) $("cmLbCurImg").src = url;
    if ($("cmLbCurLabel")) $("cmLbCurLabel").textContent = "Ảnh keyframe đầu vào";
    if ($("cmLbPrevWrap")) $("cmLbPrevWrap").classList.add("hidden");
    if ($("cmLbPrevImg")) $("cmLbPrevImg").src = "";
    if ($("btnCmLbAnchor")) $("btnCmLbAnchor").classList.add("hidden");
    if ($("btnCmLbRedo")) $("btnCmLbRedo").classList.add("hidden");
    $("cmLightboxModal")?.classList.remove("hidden");
  };

  window.__cmAnimSetSceneDuration = async (idx, sec) => {
    if (!currentAnimation?.scenes?.[idx]) return;
    const dur = Number(sec) >= 9 ? 10 : (Number(sec) >= 7 ? 8 : 5);
    currentAnimation.scenes[idx].durationSec = dur;
    renderAnimationStudio();
    if (currentProjectId) {
      await saveAnimationChanges(true).catch(() => {});
    }
  };

  window.__cmAnimSetAudioType = async (idx, mode) => {
    const sc = currentAnimation?.scenes?.[idx];
    if (!sc) return;
    const norm = (mode === "ambient_only" || mode === "narration") ? mode : "dialogue";
    sc.audioType = norm;
    if (norm === "narration" && !sc.speaker) sc.speaker = "narrator";
    renderAnimationStudio();
    if (currentProjectId) {
      await saveAnimationChanges(true).catch(() => {});
    }
  };

  window.__cmAnimFieldChange = (idx, field, val) => {
    if (!currentAnimation?.scenes?.[idx]) return;
    currentAnimation.scenes[idx][field] = val;
    if (field === "transition" || field === "transitionFocus" || field === "linkPrevFrame") {
      delete currentAnimation.scenes[idx].transitionOut;
      if (currentAnimation.scenes[idx + 1]) delete currentAnimation.scenes[idx + 1].transitionIn;
    }
    if (field === "linkPrevFrame") {
      const prev = idx > 0 ? currentAnimation.scenes[idx - 1] : null;
      const samePart = !!(prev && Number(prev.part || 1) === Number(currentAnimation.scenes[idx].part || 1));
      if (prev && samePart) {
        prev.transition = "auto";
        delete prev.transitionOut;
      }
      currentAnimation.scenes[idx].startFrameUrl = (val && samePart && prev?.lastFrameUrl) ? prev.lastFrameUrl : "";
      currentAnimation.scenes[idx].startFrameQuality = (val && samePart && prev?.lastFrameQuality) ? prev.lastFrameQuality : null;
      if (!val) currentAnimation.scenes[idx].useTargetKeyframe = false;
      renderAnimationStudio();
      if (currentProjectId) saveAnimationChanges(true).catch(() => {});
    }
  };

  window.__cmAnimExtractFrame = async (sceneId) => {
    if (!currentProjectId || !sceneId) return;
    try {
      const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anim/extract-frame`, {
        method: "POST",
        body: JSON.stringify({ sceneId })
      });
      if (res.animation) currentAnimation = res.animation;
      renderAnimationStudio();
      toast("📸 Đã trích Frame cuối làm Start Image cho cảnh sau!", "ok");
    } catch (err) {
      toast("Lỗi trích Frame cuối: " + err.message, "err");
    }
  };

  if ($("btnCmAnimGenSeed")) {
    $("btnCmAnimGenSeed").addEventListener("click", async () => {
      const s = String(100000 + Math.floor(Math.random() * 899999));
      if ($("cmAnimSeed")) $("cmAnimSeed").value = s;
      if (currentAnimation) currentAnimation.lockedSeed = s;
      await saveAnimationChanges(true).catch(() => {});
      toast("Đã tạo Seed cố định #" + s, "ok");
    });
  }
  if ($("btnCmAnimRefineDna")) {
    $("btnCmAnimRefineDna").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án truyện.", "err");
      const btn = $("btnCmAnimRefineDna");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang khóa DNA...";
      try {
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anim/refine-dna`, {
          method: "POST",
          body: JSON.stringify(collectAnimPayload(0))
        });
        if (res.animation) currentAnimation = res.animation;
        renderAnimationStudio();
        toast("✨ Đã chiết xuất Khóa DNA & Visual Anchor chống từ mơ hồ!", "ok");
      } catch (err) {
        toast("Lỗi chiết xuất DNA: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }
  if ($("cmAnimAutoDeleteChat")) {
    $("cmAnimAutoDeleteChat").addEventListener("change", (ev) => {
      const checked = !!ev.target.checked;
      if (window.__videoChatCleanup?.save) {
        window.__videoChatCleanup.save(checked);
      } else {
        apiJson("/api/video/chat-cleanup-setting", {
          method: "POST",
          body: JSON.stringify({ enabled: checked })
        }).catch(() => {});
      }
    });
  }

  ["cmAnimSeamless", "cmAnimLockBlock", "cmAnimVisualAnchor", "cmAnimSeed",
   "cmAnimMixSfx", "cmAnimSfxDb", "cmAnimCrossfade", "cmAnimBgmSelect", "cmAnimBgmVol",
   "cmAnimVideoProvider", "cmAnimGoogleModel", "cmAnimFallbackMuse"].forEach((id) => {
    const el = $(id);
    if (el) {
      el.addEventListener("change", () => {
        if (id === "cmAnimVideoProvider") {
          refreshAnimAccountSelector();
        }
        if (!currentProjectId || !currentAnimation) return;
        if (id === "cmAnimBgmSelect") {
          const sel = $("cmAnimBgmSelect");
          currentAnimation.bgmSource = sel?.value || "";
          currentAnimation.bgmName = sel?.selectedOptions?.[0]?.textContent || "";
          syncAnimBgmSelect();
        }
        saveAnimationChanges(true).catch(() => {});
      });
    }
  });

  if ($("btnCmAnimUploadBgm") && $("cmAnimBgmUpload")) {
    $("btnCmAnimUploadBgm").addEventListener("click", () => {
      if (!currentProjectId) return toast("Vui lòng mở 1 dự án truyện trước.", "err");
      $("cmAnimBgmUpload").value = "";
      $("cmAnimBgmUpload").click();
    });
    $("cmAnimBgmUpload").addEventListener("change", async (ev) => {
      const file = ev.target.files?.[0];
      if (!file || !currentProjectId) return;
      const btn = $("btnCmAnimUploadBgm");
      const prevTxt = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang tải...";
      try {
        const dataUrl = await new Promise((resolve, reject) => {
          const r = new FileReader();
          r.onload = () => resolve(String(r.result || ""));
          r.onerror = () => reject(new Error("Không đọc được file nhạc"));
          r.readAsDataURL(file);
        });
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anim/upload-bgm`, {
          method: "POST",
          body: JSON.stringify({ filename: file.name, dataUrl })
        });
        if (res.animation) currentAnimation = res.animation;
        syncAnimControlsFromState();
        toast(`🎵 Đã nạp nhạc nền BGM: ${file.name}`, "ok");
      } catch (err) {
        toast("Lỗi tải lên BGM: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prevTxt;
      }
    });
  }

  if ($("btnCmAnimCopyPrompt")) {
    $("btnCmAnimCopyPrompt").addEventListener("click", async () => {
      const txt = $("cmAnimPromptText")?.value || "";
      if (!txt) return;
      try {
        await navigator.clipboard.writeText(txt);
        toast("📋 Đã copy Prompt cuối vào clipboard!", "ok");
      } catch {
        $("cmAnimPromptText")?.select();
        document.execCommand("copy");
        toast("📋 Đã copy Prompt cuối!", "ok");
      }
    });
  }

  window.__cmAnimRemoveScene = (idx) => {
    if (!currentAnimation?.scenes?.[idx]) return;
    currentAnimation.scenes.splice(idx, 1);
    renderAnimationStudio();
    renderStepBadges();
  };

  function collectAnimPayload(partOverride = null) {
    const part = partOverride !== null ? partOverride : Number($("cmAnimPart")?.value || activeStep5Part || 0);
    const bgmSel = $("cmAnimBgmSelect");
    const bgmSource = bgmSel ? (bgmSel.value || "") : (currentAnimation?.bgmSource || "");
    const bgmName = bgmSource
      ? (bgmSel?.selectedOptions?.[0]?.textContent || currentAnimation?.bgmName || "")
      : "";
    return {
      part,
      inputMode: $("cmAnimInputMode")?.value || "panel",
      aspectRatio: $("cmAnimAspect")?.value || "9:16",
      defaultDuration: Number($("cmAnimDuration")?.value || 5),
      audioMode: $("cmAnimAudioMode")?.value || "tts",
      voice: $("cmAnimVoice")?.value || "",
      burnSubtitles: !!$("cmAnimBurnSubs")?.checked,
      seamless: $("cmAnimSeamless") ? !!$("cmAnimSeamless").checked : true,
      mixNativeSfx: $("cmAnimMixSfx") ? !!$("cmAnimMixSfx").checked : true,
      nativeSfxDb: Number($("cmAnimSfxDb")?.value ?? -14),
      crossfadeSceneCut: $("cmAnimCrossfade") ? !!$("cmAnimCrossfade").checked : true,
      bgmSource,
      bgmName,
      bgmVolumeDb: Number($("cmAnimBgmVol")?.value ?? -16),
      voiceCast: (currentAnimation?.voiceCast && typeof currentAnimation.voiceCast === "object") ? currentAnimation.voiceCast : {},
      lockBlock: $("cmAnimLockBlock")?.value.trim() ?? "",
      visualAnchor: $("cmAnimVisualAnchor")?.value.trim() ?? "",
      lockedSeed: $("cmAnimSeed")?.value.trim() ?? "",
      videoProvider: $("cmAnimVideoProvider")?.value || "muse",
      googleModel: $("cmAnimGoogleModel")?.value || "veo-3.1-fast-generate-preview",
      fallbackToMuse: $("cmAnimFallbackMuse") ? !!$("cmAnimFallbackMuse").checked : true,
      account_id: $("cmAnimAccountSelect")?.value || "",
      proxy_id: $("cmAnimProxySelect")?.value || ""
    };
  }

  async function saveAnimationChanges(silent = false) {
    if (!currentProjectId || !currentAnimation) return;
    const payload = {
      ...collectAnimPayload(0),
      scenes: currentAnimation.scenes || []
    };
    const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anim/save`, {
      method: "POST",
      body: JSON.stringify(payload)
    });
    if (res.animation) currentAnimation = res.animation;
    renderStepBadges();
    if (!silent) toast("Đã lưu Storyboard Hoạt Hình!", "ok");
  }

  window.__cmAnimRenderOne = async (sceneId) => {
    if (!currentProjectId || !sceneId) return;
    await saveAnimationChanges(true);
    const p = collectAnimPayload();
    await runComicJob("anim/render", [sceneId], p.part, p);
  };

  if ($("cmAnimPart")) {
    $("cmAnimPart").addEventListener("change", () => {
      activeStep5Part = Number($("cmAnimPart").value || 0);
      renderAnimationStudio();
    });
  }
  if ($("btnCmAnimPlan")) {
    $("btnCmAnimPlan").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Vui lòng mở 1 dự án truyện trước.", "err");
      const btn = $("btnCmAnimPlan");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ AI đang lập Storyboard...";
      try {
        await saveCurrentComic(true);
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anim/plan`, {
          method: "POST",
          body: JSON.stringify(collectAnimPayload())
        });
        if (res.animation) currentAnimation = res.animation;
        if (res.project) {
          currentComic = res.project.comic || currentComic;
          currentAssets = res.project.assets || currentAssets;
          currentProof = res.project.proof || currentProof;
        }
        renderAnimationStudio();
        renderStepBadges();
        toast(res.warning ? res.warning : `Đã tạo Storyboard Hoạt Hình gồm ${res.sceneCount || 0} cảnh!`, res.warning ? "info" : "ok");
      } catch (err) {
        toast("Lỗi lập Storyboard Hoạt Hình: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }
  if ($("btnCmAnimSave")) {
    $("btnCmAnimSave").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án.", "err");
      try {
        await saveAnimationChanges(false);
        renderAnimationStudio();
      } catch (err) {
        toast("Lỗi lưu Storyboard: " + err.message, "err");
      }
    });
  }
  if ($("btnCmAnimRenderAll")) {
    $("btnCmAnimRenderAll").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án.", "err");
      await saveAnimationChanges(true);
      const p = collectAnimPayload();
      await runComicJob("anim/render", [], p.part, p);
    });
  }
  if ($("btnCmAnimRetryFailed")) {
    $("btnCmAnimRetryFailed").addEventListener("click", async () => {
      if (!currentProjectId) return;
      await saveAnimationChanges(true);
      const p = collectAnimPayload();
      await runComicJob("anim/render", ["__failed__"], p.part, p);
    });
  }
  if ($("btnCmAnimMerge")) {
    $("btnCmAnimMerge").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án.", "err");
      const btn = $("btnCmAnimMerge");
      const prev = btn.textContent;
      btn.disabled = true;
      btn.textContent = "⏳ Đang ghép MP4 + SRT...";
      try {
        await saveAnimationChanges(true);
        const res = await apiJson(`/api/comic/projects/${encodeURIComponent(currentProjectId)}/anim/merge`, {
          method: "POST",
          body: JSON.stringify(collectAnimPayload())
        });
        if (res.animation) currentAnimation = res.animation;
        renderAnimationStudio();
        renderStepBadges();
        toast(`Đã ghép xong tập phim (${res.segmentCount || 0} cảnh, ~${Number(res.durationSec || 0).toFixed(1)}s)!`, "ok");
      } catch (err) {
        toast("Lỗi ghép phim: " + err.message, "err");
      } finally {
        btn.disabled = false;
        btn.textContent = prev;
      }
    });
  }
  if ($("btnCmAnimAutoAll")) {
    $("btnCmAnimAutoAll").addEventListener("click", async () => {
      if (!currentProjectId) return toast("Chưa mở dự án.", "err");
      await saveAnimationChanges(true);
      const p = collectAnimPayload();
      await runComicJob("anim/auto", [], p.part, p);
    });
  }
  if ($("btnCmAnimLinkAll")) {
    $("btnCmAnimLinkAll").addEventListener("click", async () => {
      if (!currentProjectId || !Array.isArray(currentAnimation?.scenes) || !currentAnimation.scenes.length) {
        return toast("Chưa có danh sách cảnh Hoạt Hình.", "err");
      }
      const partFilter = Number($("cmAnimPart")?.value || activeStep5Part || 0);
      const all = currentAnimation.scenes;
      let changed = 0;
      for (let i = 1; i < all.length; i++) {
        const cur = all[i];
        const prev = all[i - 1];
        if (partFilter > 0 && Number(cur.part || 1) !== partFilter) continue;
        if (Number(prev?.part || 1) === Number(cur.part || 1)) {
          if (!cur.linkPrevFrame) changed++;
          cur.linkPrevFrame = true;
        }
      }
      if ($("cmAnimSeamless")) $("cmAnimSeamless").checked = true;
      await saveAnimationChanges(true);
      renderAnimationStudio();
      toast(`Đã bật nối Frame cuối → Start Frame cho mọi cảnh trong phần${changed ? ` (+${changed} cảnh)` : ""} và cập nhật ảnh Frame cuối!`, "ok");
    });
  }
  async function applyDurationToAllAnimScenes(rawSec) {
    const dur = Number(rawSec) >= 9 ? 10 : (Number(rawSec) >= 7 ? 8 : 5);
    if ($("cmAnimDuration")) $("cmAnimDuration").value = String(dur);
    document.querySelectorAll("[data-cm-dur-all]").forEach((b) => {
      b.classList.toggle("active", Number(b.dataset.cmDurAll) === dur);
    });
    if (!currentProjectId || !Array.isArray(currentAnimation?.scenes) || !currentAnimation.scenes.length) {
      return toast(`Đã chọn mặc định ${dur} giây / cảnh.`, "info");
    }
    const partFilter = Number($("cmAnimPart")?.value || activeStep5Part || 0);
    let count = 0;
    currentAnimation.scenes.forEach((sc) => {
      if (partFilter > 0 && Number(sc.part || 1) !== partFilter) return;
      sc.durationSec = dur;
      count++;
    });
    currentAnimation.defaultDuration = dur;
    await saveAnimationChanges(true);
    renderAnimationStudio();
    toast(`Đã đặt thời lượng ${dur} giây cho ${count} cảnh!`, "ok");
  }
  if ($("btnCmAnimApplyDuration")) {
    $("btnCmAnimApplyDuration").addEventListener("click", () => {
      applyDurationToAllAnimScenes($("cmAnimDuration")?.value || 5);
    });
  }
  document.querySelectorAll("[data-cm-dur-all]").forEach((btn) => {
    btn.addEventListener("click", () => applyDurationToAllAnimScenes(btn.dataset.cmDurAll));
  });

  // --- Shared App Events & SSE Runtime ---
  window.addEventListener("muse:tab", (ev) => {
    if (ev.detail === "comic") {
      loadAccountAndProxySelectors();
      loadVaultPicker();
      loadAnimBgmTracks();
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
        currentAnimation = data.animation || currentAnimation;
        activeJob = data.activeJob || activeJob;
        const scriptModeActive = isScriptJobAction(activeJob);
        if ((currentStep !== 1 || scriptModeActive) && data.comic) {
          currentComic = data.comic;
          if (currentStep === 1) {
            renderPagesEditor();
            renderStep1ScriptJobBanner();
          }
        }
        notifyComicJobCompletion(activeJob);
        renderEstimateBadge();
        renderJobStatus();
        if (currentStep === 2) renderSheetsGrid();
        if (currentStep === 3) renderPagesGallery();
        if (currentStep === 4) { renderProofList(); renderWebtoonReader(); }
        if (currentStep === 5) renderAnimationStudio();
      }).catch(() => {});
    } else if (t === "accounts_changed" || t === "proxies_changed" || t === "system_changed" || t === "google_accounts_changed") {
      loadAccountAndProxySelectors();
    } else if (t === "characters_changed") {
      loadVaultPicker();
    }
  });
})();
