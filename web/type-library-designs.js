(function () {
  "use strict";

  const API_BASE = window.location.protocol.startsWith("http")
    ? ""
    : "http://localhost:8080";

  let designsView = "list"; // "list" | "workspace"
  let allDesigns = [];
  let knownTypes = [];

  // 当前工作台的设计对象：{ name, description?, status, types: [...], cascade_causes?: {...} }
  let currentDesign = null;

  // 当前草稿编辑器状态
  let editorMode = null; // null | "create" | "save"
  let currentDraftId = null; // save 模式下正在编辑的草稿 identifier
  let loadedEntry = null; // save 模式下加载时的条目对象
  let loadedCanonicalText = null; // save 模式下加载时的服务端规范文本（作为 PUT /drafts 的 expected_text）
  let initialBlankSnapshot = null; // create 模式下空白初始快照（用于判断是否有未保存输入）
  let formState = null;

  // 保存前核验状态
  let hasUnverifiedChanges = false;
  let lastVerifiedResult = null;

  // 弹窗暂存上下文
  let pendingBaseVerify = null;
  let pendingDeleteContext = null;
  let pendingAbandonContext = null;
  let pendingLeaveCallback = null;
  let pendingFinalizePreview = null;
  let pendingImportState = null;

  function esc(val) {
    return String(val ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function showGlobalError(msg) {
    const el = document.getElementById("global-alert");
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  function setBoxMessage(boxId, msg) {
    const el = document.getElementById(boxId);
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  function showConceptToast(toastId, msg) {
    window.BatonTypeLibrary?.showConceptToast?.(toastId, msg);
  }

  function clearConceptToast(toastId) {
    window.BatonTypeLibrary?.clearConceptToast?.(toastId);
  }

  function openConceptModal(modalId) {
    window.BatonTypeLibrary?.openConceptModal?.(modalId);
  }

  async function apiRequest(method, path, bodyObj) {
    const opts = {
      method,
      headers: { Accept: "application/json" }
    };
    if (bodyObj !== undefined) {
      opts.headers["Content-Type"] = "application/json;charset=UTF-8";
      opts.body = JSON.stringify(bodyObj);
    }
    const resp = await fetch(API_BASE + path, opts);
    const text = await resp.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch (_) {
      data = { error: text };
    }
    if (!resp.ok) {
      const code = data && data.error ? data.error : `HTTP ${resp.status}`;
      const message = data && data.message ? `${code}: ${data.message}` : code;
      const err = new Error(message);
      err.code = code;
      err.status = resp.status;
      err.payload = data;
      throw err;
    }
    return data;
  }

  function isCascadeDesignName(name) {
    return typeof name === "string" && name.startsWith("级联：");
  }

  function designStatusBadgeHtml(status) {
    if (status === "进行中") {
      return `<span class="badge badge-info">进行中</span>`;
    }
    if (status === "已定稿") {
      return `<span class="badge badge-ok">已定稿</span>`;
    }
    return `<span class="badge badge-off">${esc(status || "已放弃")}</span>`;
  }

  function model() {
    return window.BatonTypeFormModel;
  }

  // ==================== 未保存修改检测与离开守卫 ====================

  function hasUnsavedChanges() {
    if (!editorMode || !formState) {
      return false;
    }
    const M = model();
    const currentEntry = M.formStateToEntry(formState);
    if (editorMode === "save") {
      if (!loadedEntry) return false;
      return (
        !M.jsonEqualsStrict(currentEntry, loadedEntry) ||
        JSON.stringify(currentEntry) !== JSON.stringify(loadedEntry)
      );
    }
    if (editorMode === "create") {
      if (!initialBlankSnapshot) return false;
      return JSON.stringify(currentEntry) !== JSON.stringify(initialBlankSnapshot);
    }
    return false;
  }

  function clearEditorState() {
    editorMode = null;
    currentDraftId = null;
    loadedEntry = null;
    loadedCanonicalText = null;
    initialBlankSnapshot = null;
    formState = null;
    hasUnverifiedChanges = false;
    lastVerifiedResult = null;
  }

  function confirmBeforeLeave(onProceed) {
    if (!hasUnsavedChanges()) {
      if (typeof onProceed === "function") {
        onProceed();
      }
      return;
    }
    pendingLeaveCallback = onProceed;
    openConceptModal("tl-unsaved-confirm-modal");
  }

  // ==================== B10 设计列表与新建设计 ====================

  function showDesignsListPanel() {
    designsView = "list";
    clearEditorState();
    hideFinalizeReport();
    clearConceptToast("tl-designs-list-toast");
    clearConceptToast("tl-design-ws-toast");
    currentDesign = null;
    document.getElementById("tl-designs-list-panel").classList.remove("hidden");
    document.getElementById("tl-design-workspace-panel").classList.add("hidden");
  }

  function showDesignWorkspacePanel() {
    designsView = "workspace";
    document.getElementById("tl-designs-list-panel").classList.add("hidden");
    document.getElementById("tl-design-workspace-panel").classList.remove("hidden");
  }

  async function loadDesignsList() {
    const statusEl = document.getElementById("tl-design-status-filter");
    const statusVal = statusEl ? statusEl.value : "";
    const query = statusVal ? "?status=" + encodeURIComponent(statusVal) : "";
    const data = await apiRequest("GET", "/api/type-library/designs" + query);
    allDesigns = Array.isArray(data && data.designs) ? data.designs : [];
    renderDesignsList();
  }

  function renderDesignsList() {
    const countEl = document.getElementById("tl-designs-count");
    if (countEl) {
      countEl.textContent = `共 ${allDesigns.length} 个设计`;
    }
    const tbody = document.getElementById("tl-designs-tbody");
    if (!tbody) return;

    if (!allDesigns.length) {
      tbody.innerHTML = `<tr><td colspan="5" class="muted-note">当前没有匹配的设计，可点击右上角“+ 新建设计”创建，或点击“导入设计包”导入。</td></tr>`;
      return;
    }

    tbody.innerHTML = allDesigns
      .map((d) => {
        const cascadeBadge = isCascadeDesignName(d.name)
          ? ` <span class="badge badge-warn tl-cascade-design-badge">级联设计</span>`
          : "";
        const descHtml = d.description ? esc(d.description) : `<span class="muted-note">-</span>`;
        const openLabel = d.status === "进行中" ? "进入工作台" : "查看设计";
        const abandonBtnHtml =
          d.status === "进行中"
            ? ` <button type="button" class="btn btn-sm btn-danger" data-action="abandon-design-row" data-design="${esc(d.name)}" data-danger="true">放弃设计</button>`
            : "";

        return `
          <tr data-design-row="${esc(d.name)}">
            <td>
              <span class="tl-row-name">${esc(d.name)}</span>${cascadeBadge}
            </td>
            <td>${descHtml}</td>
            <td>${designStatusBadgeHtml(d.status)}</td>
            <td class="mono">${esc(d.draft_count)}</td>
            <td class="tl-table-actions">
              <button type="button" class="btn btn-sm" data-action="open-design-row" data-design="${esc(d.name)}">${openLabel}</button>${abandonBtnHtml}
            </td>
          </tr>
        `;
      })
      .join("");
  }

  function openCreateDesignModal() {
    setBoxMessage("tl-create-design-error", "");
    document.getElementById("tl-new-design-name").value = "";
    document.getElementById("tl-new-design-desc").value = "";
    openConceptModal("tl-create-design-modal");
  }

  async function submitCreateDesign() {
    setBoxMessage("tl-create-design-error", "");
    const nameVal = document.getElementById("tl-new-design-name").value;
    const descVal = document.getElementById("tl-new-design-desc").value;
    const payload = { name: nameVal };
    if (descVal !== "") {
      payload.description = descVal;
    }
    try {
      const res = await apiRequest("POST", "/api/type-library/designs", payload);
      document.getElementById("tl-create-design-modal").classList.add("hidden");
      const createdName = res && res.design ? res.design.name : nameVal;
      await openDesignWorkspace(createdName, null);
      showConceptToast("tl-design-ws-toast", `已创建设计“${createdName}”。`);
    } catch (err) {
      setBoxMessage("tl-create-design-error", err.message);
    }
  }

  // ==================== B11 单设计工作台与草稿栏 ====================

  async function refreshKnownTypesDatalist() {
    try {
      const data = await apiRequest("GET", "/api/type-library/types");
      knownTypes = Array.isArray(data && data.types) ? data.types : [];
    } catch (_) {
      knownTypes = [];
    }
    const dl = document.getElementById("tl-known-types-datalist");
    if (!dl) return;
    const opts = [];
    for (const t of knownTypes) {
      if (t.category === "内置") {
        opts.push(`<option value="${esc(t.identifier)}">${esc(t.name)}（内置）</option>`);
      } else if (t.category === "已定稿" && t.latest_version) {
        opts.push(
          `<option value="${esc(t.identifier + "@" + t.latest_version)}">${esc(t.name)}（最新已定稿）</option>`
        );
        opts.push(`<option value="${esc(t.identifier)}">${esc(t.name)}（同设计不带版本）</option>`);
      } else {
        opts.push(`<option value="${esc(t.identifier)}">${esc(t.name)}（草稿）</option>`);
      }
    }
    dl.innerHTML = opts.join("");
  }

  async function fetchDesignDetail(designName) {
    const data = await apiRequest(
      "GET",
      "/api/type-library/designs/detail?name=" + encodeURIComponent(designName)
    );
    return data.design;
  }

  async function openDesignWorkspace(designName, preferredDraftId, preserveReport) {
    showGlobalError("");
    clearConceptToast("tl-designs-list-toast");
    clearConceptToast("tl-design-ws-toast");
    if (!preserveReport) {
      hideFinalizeReport();
    }
    const copyTipEl = document.getElementById("tl-ws-copy-tip");
    if (copyTipEl) {
      copyTipEl.classList.add("hidden");
      copyTipEl.textContent = "";
    }
    const [designObj] = await Promise.all([
      fetchDesignDetail(designName),
      refreshKnownTypesDatalist()
    ]);
    currentDesign = designObj;
    clearEditorState();
    showDesignWorkspacePanel();
    renderWorkspaceHeaderAndSidebar();

    const drafts = Array.isArray(currentDesign.types) ? currentDesign.types : [];
    if (currentDesign.status === "进行中" && drafts.length > 0) {
      const targetId =
        preferredDraftId && drafts.some((t) => t.identifier === preferredDraftId)
          ? preferredDraftId
          : drafts[0].identifier;
      await loadExistingDraftIntoEditor(targetId, "");
    } else {
      renderEditorEmptyState();
    }
  }

  function renderWorkspaceHeaderAndSidebar() {
    if (!currentDesign) return;
    document.getElementById("tl-ws-design-name").textContent = currentDesign.name;

    const drafts = Array.isArray(currentDesign.types) ? currentDesign.types : [];
    const metaParts = [designStatusBadgeHtml(currentDesign.status)];
    if (isCascadeDesignName(currentDesign.name)) {
      metaParts.push(`<span class="badge badge-warn tl-cascade-design-badge">级联设计</span>`);
    }
    metaParts.push(`<span class="muted-note">草稿数：<strong class="mono">${drafts.length}</strong></span>`);
    document.getElementById("tl-ws-design-meta").innerHTML = metaParts.join(" ");

    document.getElementById("tl-ws-design-desc").textContent = currentDesign.description
      ? `说明：${currentDesign.description}`
      : "说明：无说明";

    const isOpen = currentDesign.status === "进行中";
    const hasDrafts = drafts.length > 0;
    const exportBtn = document.getElementById("btn-tl-export-package");
    const aiPackBtn = document.getElementById("btn-tl-copy-aipack");
    const previewFinBtn = document.getElementById("btn-tl-preview-finalize");
    const directFinBtn = document.getElementById("btn-tl-direct-finalize");
    if (exportBtn) {
      exportBtn.classList.toggle("hidden", !isOpen);
      exportBtn.disabled = !hasDrafts;
    }
    if (aiPackBtn) {
      aiPackBtn.classList.toggle("hidden", !isOpen);
      aiPackBtn.disabled = !hasDrafts;
    }
    if (previewFinBtn) {
      previewFinBtn.classList.toggle("hidden", !isOpen);
      previewFinBtn.disabled = !hasDrafts;
    }
    if (directFinBtn) {
      directFinBtn.classList.toggle("hidden", !isOpen);
      directFinBtn.disabled = !hasDrafts;
    }
    document.getElementById("btn-tl-open-create-draft").classList.toggle("hidden", !isOpen);
    document.getElementById("btn-tl-abandon-current-design").classList.toggle("hidden", !isOpen);

    const listEl = document.getElementById("tl-design-drafts-list");
    if (!drafts.length) {
      listEl.innerHTML = `<div class="muted-note tl-sidebar-empty">${
        isOpen ? "当前设计尚无草稿，请点击顶栏“+ 新建草稿”。" : `该设计${esc(currentDesign.status)}，无进行中草稿。`
      }</div>`;
      return;
    }

    const causesMap = currentDesign.cascade_causes || {};
    listEl.innerHTML = drafts
      .map((t) => {
        const isActive = editorMode === "save" && currentDraftId === t.identifier;
        const causes = Array.isArray(causesMap[t.identifier]) ? causesMap[t.identifier] : [];
        const causeBadge = causes.length
          ? `<div class="item-sub"><span class="badge badge-warn">级联草稿</span> ${esc(causes.join(", "))}</div>`
          : "";
        return `
          <button type="button" class="tl-draft-nav-btn${isActive ? " active" : ""}" data-draft-id="${esc(t.identifier)}">
            <div class="tl-draft-nav-title">${esc(t.name)}</div>
            <div class="mono item-sub">${esc(t.identifier)}</div>
            ${causeBadge}
          </button>
        `;
      })
      .join("");
  }

  function renderEditorEmptyState() {
    const emptyEl = document.getElementById("tl-editor-empty-placeholder");
    const editorEl = document.getElementById("tl-draft-editor-container");
    editorEl.classList.add("hidden");
    emptyEl.classList.remove("hidden");

    if (!currentDesign) {
      emptyEl.textContent = "请选择一个设计。";
    } else if (currentDesign.status !== "进行中") {
      emptyEl.textContent = `当前设计处于“${currentDesign.status}”状态，不可新建或编辑草稿。`;
    } else {
      emptyEl.textContent = "当前设计内还没有草稿；点击顶栏“+ 新建草稿”可创建全新类型或以已定稿类型的最新版本为底稿。";
    }
  }

  // ==================== B12 新建草稿引导 ====================

  function switchCreateDraftModalTab(tabKind) {
    const isBase = tabKind === "base";
    document.getElementById("btn-tl-create-kind-new").classList.toggle("active", !isBase);
    document.getElementById("btn-tl-create-kind-base").classList.toggle("active", isBase);
    document.getElementById("tl-create-new-box").classList.toggle("hidden", isBase);
    document.getElementById("tl-create-base-box").classList.toggle("hidden", !isBase);
    const newBody = document.getElementById("tl-create-new-scroll-body");
    const baseBody = document.getElementById("tl-create-base-scroll-body");
    if (newBody) newBody.scrollTop = 0;
    if (baseBody) baseBody.scrollTop = 0;
  }

  async function openCreateDraftModal() {
    if (!currentDesign || currentDesign.status !== "进行中") return;
    await refreshKnownTypesDatalist();

    pendingBaseVerify = null;
    setBoxMessage("tl-base-verify-error", "");
    document.getElementById("tl-base-verify-result").classList.add("hidden");
    document.getElementById("btn-tl-confirm-create-base-draft").disabled = true;

    const candidates = knownTypes.filter((t) => t.category === "已定稿" && !t.has_draft);
    const selectEl = document.getElementById("tl-base-type-select");
    const inputEl = document.getElementById("tl-base-type-input");
    if (!candidates.length) {
      selectEl.innerHTML = `<option value="">（当前无可用的无草稿已定稿类型，可在下方手动输入全名）</option>`;
      inputEl.value = "";
    } else {
      selectEl.innerHTML = candidates
        .map((c) => {
          const depNote = c.deprecated ? " · 不再推荐" : "";
          return `<option value="${esc(c.identifier)}">${esc(c.identifier)}（@${esc(c.latest_version)} · ${esc(c.name)}${depNote}）</option>`;
        })
        .join("");
      inputEl.value = candidates[0].identifier;
    }

    switchCreateDraftModalTab("new");
    openConceptModal("tl-create-draft-modal");
  }

  function invalidateBaseVerifyState() {
    pendingBaseVerify = null;
    document.getElementById("btn-tl-confirm-create-base-draft").disabled = true;
  }

  async function verifyBaseDraftInModal() {
    if (!currentDesign) return;
    setBoxMessage("tl-base-verify-error", "");
    invalidateBaseVerifyState();
    const ident = document.getElementById("tl-base-type-input").value;
    try {
      const resp = await apiRequest("POST", "/api/type-library/drafts/verify", {
        mode: "create",
        design: currentDesign.name,
        identifier: ident
      });
      pendingBaseVerify = resp;
      document.getElementById("tl-base-verify-check-box").innerHTML =
        window.BatonTypeLibrary.buildStaticCheckBoxHtml(resp.check_result);
      document.getElementById("tl-base-verify-structured-box").innerHTML =
        window.BatonTypeLibrary.buildStructuredDefinitionHtml(
          resp.entry,
          resp.sentence_display,
          resp.sentence_display_error
        );
      document.getElementById("tl-base-verify-canonical-pre").textContent = resp.canonical_text;
      document.getElementById("tl-base-verify-result").classList.remove("hidden");
      document.getElementById("btn-tl-confirm-create-base-draft").disabled = false;
    } catch (err) {
      document.getElementById("tl-base-verify-result").classList.add("hidden");
      setBoxMessage("tl-base-verify-error", err.message);
    }
  }

  async function confirmCreateBaseDraftFromModal() {
    if (!currentDesign || !pendingBaseVerify) return;
    setBoxMessage("tl-base-verify-error", "");
    const targetId = pendingBaseVerify.entry.identifier;
    const expectedCanonical = pendingBaseVerify.canonical_text;
    const confirmBtn = document.getElementById("btn-tl-confirm-create-base-draft");
    confirmBtn.disabled = true;
    try {
      await apiRequest("POST", "/api/type-library/drafts", {
        design: currentDesign.name,
        identifier: targetId
      });
      const readBack = await apiRequest(
        "GET",
        "/api/type-library/types/detail?name=" + encodeURIComponent(targetId) + "&view=draft"
      );
      if (
        !readBack ||
        !readBack.selected ||
        readBack.selected.kind !== "草稿" ||
        readBack.selected.design !== currentDesign.name ||
        readBack.canonical_text !== expectedCanonical
      ) {
        const msg = "建立底稿后服务端读回核验失败：读回的规范文本与核验时的规范文本不一致！";
        setBoxMessage("tl-base-verify-error", msg);
        showGlobalError(msg);
        return;
      }
      document.getElementById("tl-create-draft-modal").classList.add("hidden");
      currentDesign = await fetchDesignDetail(currentDesign.name);
      await refreshKnownTypesDatalist();
      applyLoadedDraftDetail(
        readBack,
        "已以最新定稿版本建立底稿，并经服务端读回逐字核对一致。"
      );
      renderWorkspaceHeaderAndSidebar();
    } catch (err) {
      confirmBtn.disabled = false;
      setBoxMessage("tl-base-verify-error", err.message);
    }
  }

  function startBlankNewTypeDraft() {
    document.getElementById("tl-create-draft-modal").classList.add("hidden");
    const M = model();
    editorMode = "create";
    currentDraftId = null;
    loadedEntry = null;
    loadedCanonicalText = null;
    formState = M.createBlankFormState();
    initialBlankSnapshot = M.formStateToEntry(formState);
    hasUnverifiedChanges = true;
    lastVerifiedResult = null;

    renderWorkspaceHeaderAndSidebar();
    showDraftEditorContainer("");
    renderFullStructuredForm();
    resetVerifyPanelForFreshEdit();
    syncCanonicalSidePane();
  }

  // ==================== B13 结构化表单加载与渲染 ====================

  async function loadExistingDraftIntoEditor(identifier, toastMessage) {
    if (!currentDesign) return;
    showGlobalError("");
    const detail = await apiRequest(
      "GET",
      "/api/type-library/types/detail?name=" + encodeURIComponent(identifier) + "&view=draft"
    );
    applyLoadedDraftDetail(detail, toastMessage || "");
    renderWorkspaceHeaderAndSidebar();
  }

  function applyLoadedDraftDetail(detail, toastMessage) {
    const M = model();
    const compat = M.analyzeCompatibility(detail.definition);
    if (!compat.compatible) {
      showGlobalError("草稿条目包含表单不直接支持的结构：" + compat.reasons.join("；"));
      return;
    }

    editorMode = "save";
    currentDraftId = detail.identifier;
    loadedEntry = JSON.parse(JSON.stringify(detail.definition));
    loadedCanonicalText = detail.canonical_text;
    initialBlankSnapshot = null;
    formState = M.entryToFormState(detail.definition);
    hasUnverifiedChanges = false;
    lastVerifiedResult = null;

    showDraftEditorContainer(toastMessage);
    renderFullStructuredForm();
    resetVerifyPanelForFreshEdit();
    syncCanonicalSidePane();
  }

  function showDraftEditorContainer(toastMessage) {
    document.getElementById("tl-editor-empty-placeholder").classList.add("hidden");
    document.getElementById("tl-draft-editor-container").classList.remove("hidden");
    if (toastMessage) {
      showConceptToast("tl-editor-save-toast", toastMessage);
    } else {
      clearConceptToast("tl-editor-save-toast");
    }
  }

  function resetVerifyPanelForFreshEdit() {
    document.getElementById("tl-draft-verify-panel").classList.add("hidden");
    document.getElementById("tl-verify-stale-banner").classList.add("hidden");
    setBoxMessage("tl-verify-error-box", "");
    document.getElementById("tl-verify-ok-body").classList.add("hidden");
    document.getElementById("tl-verify-external-change-warn").classList.add("hidden");
    const confirmBtn = document.getElementById("btn-tl-confirm-save-draft");
    confirmBtn.disabled = true;
    confirmBtn.textContent = editorMode === "create" ? "确认新建草稿" : "确认保存草稿";
  }

  function syncCanonicalSidePane() {
    const statusEl = document.getElementById("tl-canonical-status");
    const preEl = document.getElementById("tl-canonical-json-pre");
    const baseDetails = document.getElementById("tl-loaded-base-details");
    const basePre = document.getElementById("tl-loaded-base-canonical-pre");

    if (editorMode === "save" && loadedCanonicalText) {
      baseDetails.classList.remove("hidden");
      basePre.textContent = loadedCanonicalText;
    } else {
      baseDetails.classList.add("hidden");
      basePre.textContent = "";
    }

    if (!hasUnverifiedChanges && lastVerifiedResult) {
      statusEl.className = "badge badge-ok";
      statusEl.textContent = "将要保存的服务端规范 JSON（已核验）";
      preEl.textContent = lastVerifiedResult.canonical_text;
    } else if (editorMode === "save" && !hasUnverifiedChanges && loadedCanonicalText) {
      statusEl.className = "badge badge-info";
      statusEl.textContent = "当前库中已保存的服务端规范 JSON";
      preEl.textContent = loadedCanonicalText;
    } else if (editorMode === "save" && loadedCanonicalText) {
      statusEl.className = "badge badge-warn";
      statusEl.textContent = "表单有未核验修改 — 请点击“核验”生成将要保存的服务端规范 JSON";
      preEl.textContent = loadedCanonicalText;
    } else {
      statusEl.className = "badge badge-warn";
      statusEl.textContent = "新建草稿尚未核验 — 请点击“核验”生成将要保存的服务端规范 JSON";
      preEl.textContent = "（点击左侧“核验”后由服务端生成规范 JSON）";
    }
  }

  function markFormModified() {
    setBoxMessage("tl-editor-save-toast", "");
    hasUnverifiedChanges = true;
    lastVerifiedResult = null;
    const confirmBtn = document.getElementById("btn-tl-confirm-save-draft");
    if (confirmBtn) {
      confirmBtn.disabled = true;
    }
    const verifyPanel = document.getElementById("tl-draft-verify-panel");
    if (verifyPanel && !verifyPanel.classList.contains("hidden")) {
      document.getElementById("tl-verify-stale-banner").classList.remove("hidden");
    }
    syncCanonicalSidePane();
  }

  function renderSelectOptionsHtml(standardValues, currentVal, labelMap) {
    const htmlParts = [];
    let matched = false;
    for (const v of standardValues) {
      const isSel = v === currentVal;
      if (isSel) matched = true;
      const label = labelMap && labelMap[v] ? labelMap[v] : v;
      htmlParts.push(`<option value="${esc(v)}"${isSel ? " selected" : ""}>${esc(label)}</option>`);
    }
    if (!matched && currentVal !== undefined && currentVal !== null && currentVal !== "") {
      htmlParts.push(
        `<option value="${esc(currentVal)}" selected>${esc(currentVal)}（原值保留）</option>`
      );
    }
    return htmlParts.join("");
  }

  function renderFullStructuredForm() {
    if (!formState) return;
    const modeHeading = document.getElementById("tl-editor-mode-heading");
    modeHeading.textContent =
      editorMode === "create"
        ? "新建全新类型草稿（结构化表单）"
        : `编辑草稿：${currentDraftId}`;

    const idInput = document.getElementById("tl-form-identifier");
    idInput.value = formState.identifier;
    idInput.readOnly = editorMode === "save";
    idInput.classList.toggle("tl-readonly-input", editorMode === "save");

    document.getElementById("tl-form-name").value = formState.name;
    document.getElementById("tl-form-description").value = formState.description;
    document.getElementById("tl-form-sentence").value = formState.sentence;

    document.getElementById("btn-tl-verify-draft").textContent =
      editorMode === "create" ? "核验新草稿" : "核验修改";
    document.getElementById("btn-tl-delete-draft").classList.toggle("hidden", editorMode !== "save");

    renderParamsFormList();
    renderFieldsFormList();
    renderTypeChecksFormList();
  }

  function renderParamsFormList() {
    const container = document.getElementById("tl-form-params-list");
    if (!formState.params.length) {
      container.innerHTML = `<div class="muted-note tl-empty-sublist">无依据参数（点击右上角“+ 添加参数”新增）</div>`;
      return;
    }
    container.innerHTML = formState.params
      .map(
        (p, idx) => `
          <div class="tl-subcard" data-param-idx="${idx}">
            <div class="tl-subcard-head">
              <span class="mono tl-subcard-index">参数 #${idx + 1}</span>
              <div class="tl-subcard-actions">
                <button type="button" class="btn btn-sm" data-form-action="move-param-up" data-param-idx="${idx}" ${idx === 0 ? "disabled" : ""}>上移</button>
                <button type="button" class="btn btn-sm" data-form-action="move-param-down" data-param-idx="${idx}" ${idx === formState.params.length - 1 ? "disabled" : ""}>下移</button>
                <button type="button" class="btn btn-sm" data-form-action="remove-param" data-param-idx="${idx}">移除参数</button>
              </div>
            </div>
            <div class="tl-form-grid-4">
              <label class="tl-field-item">
                <span>标识符（不带 $）</span>
                <input type="text" class="mono" data-param-prop="identifier" data-param-idx="${idx}" value="${esc(p.identifier)}" placeholder="如 beneficiaries" />
              </label>
              <label class="tl-field-item">
                <span>名称</span>
                <input type="text" data-param-prop="name" data-param-idx="${idx}" value="${esc(p.name)}" placeholder="如 受益者" />
              </label>
              <label class="tl-field-item">
                <span>数量</span>
                <select data-param-prop="quantity" data-param-idx="${idx}">
                  ${renderSelectOptionsHtml(["必填", "可选", "列表"], p.quantity)}
                </select>
              </label>
              <label class="tl-field-item">
                <span>参数类型</span>
                <input type="text" class="mono" list="tl-known-types-datalist" data-param-prop="type" data-param-idx="${idx}" value="${esc(p.type)}" placeholder="如 def/core/text 或 def/x/y@1" />
              </label>
            </div>
          </div>
        `
      )
      .join("");
  }

  function renderFieldsFormList() {
    const container = document.getElementById("tl-form-fields-list");
    if (!formState.fields.length) {
      container.innerHTML = `<div class="muted-note tl-empty-sublist">当前未保留任何字段（至少需 1 个字段；点击“+ 添加字段”新增）</div>`;
      return;
    }
    container.innerHTML = formState.fields
      .map((f, fIdx) => {
        const isList = f.quantity === "列表";
        const isRef = f.valueMode === "ref_target";
        const allowedScopes = isList ? ["每项", "整体"] : ["本身"];

        const argsRows = f.arguments.length
          ? f.arguments
              .map(
                (a, aIdx) => `
                  <div class="tl-inline-subrow" data-arg-row="${fIdx}-${aIdx}">
                    <input type="text" class="mono" data-arg-prop="param" data-field-idx="${fIdx}" data-arg-idx="${aIdx}" value="${esc(a.param)}" placeholder="参数标识符（不带 $）" aria-label="传参参数名" />
                    <span class="mono">=</span>
                    <input type="text" class="mono tl-flex-grow" data-arg-prop="value" data-field-idx="${fIdx}" data-arg-idx="${aIdx}" value="${esc(a.value)}" placeholder='值原文，如 {$people}、{due}、"人民币"' aria-label="传参值" />
                    <button type="button" class="btn btn-sm" data-form-action="remove-arg" data-field-idx="${fIdx}" data-arg-idx="${aIdx}">移除传参</button>
                  </div>
                `
              )
              .join("")
          : `<div class="muted-note item-sub">无传参</div>`;

        const fChecksRows = f.fieldChecks.length
          ? f.fieldChecks
              .map(
                (fc, cIdx) => `
                  <div class="tl-check-subrow" data-fcheck-row="${fIdx}-${cIdx}">
                    <span class="mono item-sub">字段校验${cIdx + 1}</span>
                    <select data-fcheck-prop="scope" data-field-idx="${fIdx}" data-check-idx="${cIdx}" aria-label="字段校验作用对象">
                      ${renderSelectOptionsHtml(allowedScopes, fc.scope)}
                    </select>
                    <select data-fcheck-prop="form" data-field-idx="${fIdx}" data-check-idx="${cIdx}" aria-label="字段校验写法">
                      ${renderSelectOptionsHtml(["表达式", "自然语言"], fc.form)}
                    </select>
                    <textarea rows="3" class="mono tl-flex-grow tl-check-content-textarea" data-fcheck-prop="content" data-field-idx="${fIdx}" data-check-idx="${cIdx}" placeholder="校验内容原文">${esc(fc.content)}</textarea>
                    <button type="button" class="btn btn-sm" data-form-action="remove-field-check" data-field-idx="${fIdx}" data-check-idx="${cIdx}">移除校验</button>
                  </div>
                `
              )
              .join("")
          : `<div class="muted-note item-sub">无字段校验</div>`;

        return `
          <div class="tl-subcard tl-field-card" data-field-idx="${fIdx}">
            <div class="tl-subcard-head">
              <span class="mono tl-subcard-index">字段 #${fIdx + 1}</span>
              <div class="tl-subcard-actions">
                <button type="button" class="btn btn-sm" data-form-action="move-field-up" data-field-idx="${fIdx}" ${fIdx === 0 ? "disabled" : ""}>上移</button>
                <button type="button" class="btn btn-sm" data-form-action="move-field-down" data-field-idx="${fIdx}" ${fIdx === formState.fields.length - 1 ? "disabled" : ""}>下移</button>
                <button type="button" class="btn btn-sm" data-form-action="remove-field" data-field-idx="${fIdx}">移除字段</button>
              </div>
            </div>

            <div class="tl-form-grid-3">
              <label class="tl-field-item">
                <span>标识符</span>
                <input type="text" class="mono" data-field-prop="identifier" data-field-idx="${fIdx}" value="${esc(f.identifier)}" placeholder="如 current" />
              </label>
              <label class="tl-field-item">
                <span>名称</span>
                <input type="text" data-field-prop="name" data-field-idx="${fIdx}" value="${esc(f.name)}" placeholder="如 现状" />
              </label>
              <label class="tl-field-item">
                <span>数量</span>
                <select data-field-prop="quantity" data-field-idx="${fIdx}">
                  ${renderSelectOptionsHtml(["必填", "可选", "列表"], f.quantity)}
                </select>
              </label>
            </div>

            <div class="tl-form-grid-2 tl-field-list-spec-row${isList ? "" : " hidden"}" data-list-spec-for="${fIdx}">
              <label class="tl-field-item">
                <span>列表规格 · 至少几项（min_items）</span>
                <input type="text" class="mono" data-field-prop="minItemsText" data-field-idx="${fIdx}" value="${esc(f.listSpec.minItemsText)}" placeholder="非负整数，如 1" />
              </label>
              <label class="tl-field-item">
                <span>列表规格 · 最多几项（max_items，可选）</span>
                <input type="text" class="mono" data-field-prop="maxItemsText" data-field-idx="${fIdx}" value="${esc(f.listSpec.maxItemsText)}" placeholder="留空表示不限最多" />
              </label>
            </div>

            <div class="tl-form-grid-2">
              <label class="tl-field-item">
                <span>取值方式</span>
                <select data-field-prop="valueMode" data-field-idx="${fIdx}">
                  ${renderSelectOptionsHtml(["type", "ref_target"], f.valueMode, {
                    type: "自己存值（类型 type）",
                    ref_target: "引用已有列表项（引用目标 ref_target）"
                  })}
                </select>
              </label>
              <label class="tl-field-item${isRef ? " hidden" : ""}" data-type-wrap="${fIdx}">
                <span>字段类型（type）</span>
                <input type="text" class="mono" list="tl-known-types-datalist" data-field-prop="type" data-field-idx="${fIdx}" value="${esc(f.type)}" placeholder="如 def/core/text、def/x/y@1、{indicator.value_form}" />
              </label>
              <label class="tl-field-item${isRef ? "" : " hidden"}" data-ref-wrap="${fIdx}">
                <span>引用目标（ref_target）</span>
                <input type="text" class="mono" data-field-prop="refTarget" data-field-idx="${fIdx}" value="${esc(f.refTarget)}" placeholder="如 members 或 $beneficiaries" />
              </label>
            </div>

            <label class="tl-field-item">
              <span>字段描述（可选）</span>
              <textarea rows="1" data-field-prop="description" data-field-idx="${fIdx}" placeholder="纯文本说明，留空则不写 description">${esc(f.description)}</textarea>
            </label>

            <div class="tl-nested-group">
              <div class="tl-nested-head">
                <span>传参（arguments）</span>
                <button type="button" class="btn btn-sm" data-form-action="add-arg" data-field-idx="${fIdx}">+ 添加传参</button>
              </div>
              <div class="tl-nested-list">${argsRows}</div>
            </div>

            <div class="tl-nested-group">
              <div class="tl-nested-head">
                <span>字段校验（field_checks）</span>
                <button type="button" class="btn btn-sm" data-form-action="add-field-check" data-field-idx="${fIdx}">+ 添加字段校验</button>
              </div>
              <div class="tl-nested-list">${fChecksRows}</div>
            </div>
          </div>
        `;
      })
      .join("");
  }

  function renderTypeChecksFormList() {
    const container = document.getElementById("tl-form-type-checks-list");
    if (!formState.typeChecks.length) {
      container.innerHTML = `<div class="muted-note tl-empty-sublist">无类型校验（点击右上角“+ 添加类型校验”新增）</div>`;
      return;
    }
    container.innerHTML = formState.typeChecks
      .map(
        (tc, idx) => `
          <div class="tl-subcard" data-tcheck-idx="${idx}">
            <div class="tl-check-subrow">
              <span class="mono item-sub">类型校验${idx + 1}</span>
              <select data-tcheck-prop="scope" data-check-idx="${idx}" aria-label="类型校验作用对象">
                ${renderSelectOptionsHtml(["本身"], tc.scope)}
              </select>
              <select data-tcheck-prop="form" data-check-idx="${idx}" aria-label="类型校验写法">
                ${renderSelectOptionsHtml(["表达式", "自然语言"], tc.form)}
              </select>
              <textarea rows="3" class="mono tl-flex-grow tl-check-content-textarea" data-tcheck-prop="content" data-check-idx="${idx}" placeholder="类型校验内容原文">${esc(tc.content)}</textarea>
              <button type="button" class="btn btn-sm" data-form-action="move-tcheck-up" data-check-idx="${idx}" ${idx === 0 ? "disabled" : ""}>上移</button>
              <button type="button" class="btn btn-sm" data-form-action="move-tcheck-down" data-check-idx="${idx}" ${idx === formState.typeChecks.length - 1 ? "disabled" : ""}>下移</button>
              <button type="button" class="btn btn-sm" data-form-action="remove-type-check" data-check-idx="${idx}">移除校验</button>
            </div>
          </div>
        `
      )
      .join("");
  }

  function swapArrayItems(arr, i, j) {
    if (i < 0 || j < 0 || i >= arr.length || j >= arr.length) return;
    const tmp = arr[i];
    arr[i] = arr[j];
    arr[j] = tmp;
  }

  function handleFormInputOrChange(target, isChangeEvent) {
    if (!formState || !target) return;

    if (target.id === "tl-form-identifier") {
      if (editorMode === "create") {
        formState.identifier = target.value;
        markFormModified();
      }
      return;
    }
    if (target.id === "tl-form-name") {
      formState.name = target.value;
      markFormModified();
      return;
    }
    if (target.id === "tl-form-description") {
      formState.description = target.value;
      markFormModified();
      return;
    }
    if (target.id === "tl-form-sentence") {
      formState.sentence = target.value;
      markFormModified();
      return;
    }

    if (target.hasAttribute("data-param-prop")) {
      const pIdx = Number(target.getAttribute("data-param-idx"));
      const prop = target.getAttribute("data-param-prop");
      const p = formState.params[pIdx];
      if (!p) return;
      p[prop] = target.value;
      markFormModified();
      return;
    }

    if (target.hasAttribute("data-field-prop")) {
      const fIdx = Number(target.getAttribute("data-field-idx"));
      const prop = target.getAttribute("data-field-prop");
      const f = formState.fields[fIdx];
      if (!f) return;
      if (prop === "minItemsText" || prop === "maxItemsText") {
        f.listSpec[prop] = target.value;
        markFormModified();
        return;
      }
      if (prop === "quantity") {
        if (!isChangeEvent) return;
        f.quantity = target.value;
        if (f.quantity === "列表") {
          f.fieldChecks.forEach((fc) => {
            if (fc.scope === "本身") fc.scope = "每项";
          });
        } else {
          f.fieldChecks.forEach((fc) => {
            if (fc.scope === "每项" || fc.scope === "整体") fc.scope = "本身";
          });
        }
        renderFieldsFormList();
        markFormModified();
        return;
      }
      if (prop === "valueMode") {
        if (!isChangeEvent) return;
        f.valueMode = target.value;
        renderFieldsFormList();
        markFormModified();
        return;
      }
      f[prop] = target.value;
      markFormModified();
      return;
    }

    if (target.hasAttribute("data-arg-prop")) {
      const fIdx = Number(target.getAttribute("data-field-idx"));
      const aIdx = Number(target.getAttribute("data-arg-idx"));
      const prop = target.getAttribute("data-arg-prop");
      const f = formState.fields[fIdx];
      if (!f || !f.arguments[aIdx]) return;
      f.arguments[aIdx][prop] = target.value;
      markFormModified();
      return;
    }

    if (target.hasAttribute("data-fcheck-prop")) {
      const fIdx = Number(target.getAttribute("data-field-idx"));
      const cIdx = Number(target.getAttribute("data-check-idx"));
      const prop = target.getAttribute("data-fcheck-prop");
      const f = formState.fields[fIdx];
      if (!f || !f.fieldChecks[cIdx]) return;
      f.fieldChecks[cIdx][prop] = target.value;
      markFormModified();
      return;
    }

    if (target.hasAttribute("data-tcheck-prop")) {
      const cIdx = Number(target.getAttribute("data-check-idx"));
      const prop = target.getAttribute("data-tcheck-prop");
      const tc = formState.typeChecks[cIdx];
      if (!tc) return;
      tc[prop] = target.value;
      markFormModified();
    }
  }

  function handleFormActionClick(btn) {
    if (!formState || !btn) return;
    const M = model();
    const action = btn.getAttribute("data-form-action");

    if (action === "move-param-up" || action === "move-param-down") {
      const idx = Number(btn.getAttribute("data-param-idx"));
      swapArrayItems(formState.params, idx, action === "move-param-up" ? idx - 1 : idx + 1);
      renderParamsFormList();
      markFormModified();
    } else if (action === "remove-param") {
      const idx = Number(btn.getAttribute("data-param-idx"));
      formState.params.splice(idx, 1);
      renderParamsFormList();
      markFormModified();
    } else if (action === "move-field-up" || action === "move-field-down") {
      const idx = Number(btn.getAttribute("data-field-idx"));
      swapArrayItems(formState.fields, idx, action === "move-field-up" ? idx - 1 : idx + 1);
      renderFieldsFormList();
      markFormModified();
    } else if (action === "remove-field") {
      const idx = Number(btn.getAttribute("data-field-idx"));
      formState.fields.splice(idx, 1);
      renderFieldsFormList();
      markFormModified();
    } else if (action === "add-arg") {
      const fIdx = Number(btn.getAttribute("data-field-idx"));
      if (formState.fields[fIdx]) {
        formState.fields[fIdx].arguments.push(M.createBlankArgumentState());
        renderFieldsFormList();
        markFormModified();
      }
    } else if (action === "remove-arg") {
      const fIdx = Number(btn.getAttribute("data-field-idx"));
      const aIdx = Number(btn.getAttribute("data-arg-idx"));
      if (formState.fields[fIdx]) {
        formState.fields[fIdx].arguments.splice(aIdx, 1);
        renderFieldsFormList();
        markFormModified();
      }
    } else if (action === "add-field-check") {
      const fIdx = Number(btn.getAttribute("data-field-idx"));
      const f = formState.fields[fIdx];
      if (f) {
        const defaultScope = f.quantity === "列表" ? "每项" : "本身";
        f.fieldChecks.push(M.createBlankCheckState(defaultScope));
        renderFieldsFormList();
        markFormModified();
      }
    } else if (action === "remove-field-check") {
      const fIdx = Number(btn.getAttribute("data-field-idx"));
      const cIdx = Number(btn.getAttribute("data-check-idx"));
      if (formState.fields[fIdx]) {
        formState.fields[fIdx].fieldChecks.splice(cIdx, 1);
        renderFieldsFormList();
        markFormModified();
      }
    } else if (action === "move-tcheck-up" || action === "move-tcheck-down") {
      const idx = Number(btn.getAttribute("data-check-idx"));
      swapArrayItems(formState.typeChecks, idx, action === "move-tcheck-up" ? idx - 1 : idx + 1);
      renderTypeChecksFormList();
      markFormModified();
    } else if (action === "remove-type-check") {
      const idx = Number(btn.getAttribute("data-check-idx"));
      formState.typeChecks.splice(idx, 1);
      renderTypeChecksFormList();
      markFormModified();
    }
  }

  function resetCurrentDraftForm() {
    if (!formState) return;
    const M = model();
    setBoxMessage("tl-editor-save-toast", "");
    if (editorMode === "save" && loadedEntry) {
      formState = M.entryToFormState(loadedEntry);
      hasUnverifiedChanges = false;
      lastVerifiedResult = null;
    } else if (editorMode === "create") {
      formState = M.createBlankFormState();
      initialBlankSnapshot = M.formStateToEntry(formState);
      hasUnverifiedChanges = true;
      lastVerifiedResult = null;
    }
    renderFullStructuredForm();
    resetVerifyPanelForFreshEdit();
    syncCanonicalSidePane();
  }

  // ==================== B14 保存前核验与确认保存 ====================

  function buildLineDiffHtml(oldText, newText, isCreateMode) {
    const M = model();
    const baseOld = isCreateMode ? "" : oldText || "";
    const targetNew = newText || "";
    const diffRows = M.computeLineDiff(baseOld, targetNew);
    let addCount = 0;
    let delCount = 0;
    let newLineCount = 0;
    for (const row of diffRows) {
      if (row.kind === "add") {
        addCount++;
        newLineCount++;
      } else if (row.kind === "del") {
        delCount++;
      } else {
        newLineCount++;
      }
    }
    const summaryHtml = `<div id="tl-verify-diff-summary" class="tl-diff-summary">新增 ${addCount} 行 / 删除 ${delCount} 行 / 新文本共 ${newLineCount} 行</div>`;
    const noChangeNoteHtml =
      !isCreateMode && baseOld === targetNew
        ? `<div class="muted-note item-sub tl-diff-nochange-note">与当前库中已保存的规范文本完全一致（无逐行差异）。</div>`
        : "";
    const linesHtml = diffRows
      .map((row) => {
        const prefix = row.kind === "add" ? "+" : row.kind === "del" ? "-" : " ";
        const cls =
          row.kind === "add"
            ? "tl-diff-line tl-diff-add"
            : row.kind === "del"
              ? "tl-diff-line tl-diff-del"
              : "tl-diff-line tl-diff-same";
        const oldNo = row.oldLineNo !== null ? String(row.oldLineNo) : "";
        const newNo = row.newLineNo !== null ? String(row.newLineNo) : "";
        return `<div class="${cls}"><span class="tl-diff-gutter mono">${esc(oldNo.padStart(3, " "))} ${esc(newNo.padStart(3, " "))}</span><span class="tl-diff-sign mono">${prefix}</span><span class="tl-diff-code mono">${esc(row.text)}</span></div>`;
      })
      .join("");
    return `${summaryHtml}${noChangeNoteHtml}<div class="tl-diff-container">${linesHtml}</div>`;
  }

  async function verifyCurrentDraft() {
    if (!currentDesign || !editorMode || !formState) return;
    const M = model();
    const candidateEntry = M.formStateToEntry(formState);

    const verifyPanel = document.getElementById("tl-draft-verify-panel");
    verifyPanel.classList.remove("hidden");
    document.getElementById("tl-verify-stale-banner").classList.add("hidden");
    setBoxMessage("tl-verify-error-box", "");
    setBoxMessage("tl-editor-save-toast", "");

    const confirmBtn = document.getElementById("btn-tl-confirm-save-draft");
    confirmBtn.disabled = true;

    try {
      const resp = await apiRequest("POST", "/api/type-library/drafts/verify", {
        mode: editorMode,
        design: currentDesign.name,
        entry: candidateEntry
      });
      lastVerifiedResult = resp;
      hasUnverifiedChanges = false;
      syncCanonicalSidePane();

      const extWarn = document.getElementById("tl-verify-external-change-warn");
      if (
        editorMode === "save" &&
        loadedCanonicalText &&
        resp.saved_canonical_text &&
        resp.saved_canonical_text !== loadedCanonicalText
      ) {
        extWarn.textContent =
          "注意：库中已保存的草稿在您编辑期间已被外部修改！下方逐行差异对比的是库中当前最新版本；直接点击保存将被防覆盖机制（DRAFT_CHANGED）拒绝。";
        extWarn.classList.remove("hidden");
      } else {
        extWarn.classList.add("hidden");
        extWarn.textContent = "";
      }

      document.getElementById("tl-verify-diff-box").innerHTML = buildLineDiffHtml(
        resp.saved_canonical_text || "",
        resp.canonical_text,
        editorMode === "create"
      );
      document.getElementById("tl-verify-check-box").innerHTML =
        window.BatonTypeLibrary.buildStaticCheckBoxHtml(resp.check_result);
      document.getElementById("tl-verify-structured-box").innerHTML =
        window.BatonTypeLibrary.buildStructuredDefinitionHtml(
          resp.entry,
          resp.sentence_display,
          resp.sentence_display_error
        );
      document.getElementById("tl-verify-canonical-pre").textContent = resp.canonical_text;

      document.getElementById("tl-verify-ok-body").classList.remove("hidden");
      confirmBtn.textContent = editorMode === "create" ? "确认新建草稿" : "确认保存草稿";
      confirmBtn.disabled = false;
      verifyPanel.scrollIntoView({ behavior: "instant", block: "start" });
    } catch (err) {
      lastVerifiedResult = null;
      hasUnverifiedChanges = true;
      syncCanonicalSidePane();
      document.getElementById("tl-verify-ok-body").classList.add("hidden");
      setBoxMessage("tl-verify-error-box", err.message);
      verifyPanel.scrollIntoView({ behavior: "instant", block: "start" });
    }
  }

  async function confirmSaveVerifiedDraft() {
    if (!currentDesign || !editorMode || hasUnverifiedChanges || !lastVerifiedResult) {
      return;
    }
    setBoxMessage("tl-verify-error-box", "");
    setBoxMessage("tl-editor-save-toast", "");

    const confirmBtn = document.getElementById("btn-tl-confirm-save-draft");
    confirmBtn.disabled = true;

    const submittedCanonical = lastVerifiedResult.canonical_text;
    const submittedEntry = lastVerifiedResult.entry;
    const targetId = submittedEntry.identifier;

    try {
      if (editorMode === "save") {
        await apiRequest("PUT", "/api/type-library/drafts", {
          design: currentDesign.name,
          entry: submittedEntry,
          expected_text: loadedCanonicalText
        });
      } else {
        await apiRequest("POST", "/api/type-library/drafts", {
          design: currentDesign.name,
          entry: submittedEntry
        });
      }

      // 保存成功后独立从服务端读回并与提交的规范文本逐字比对
      const readBack = await apiRequest(
        "GET",
        "/api/type-library/types/detail?name=" + encodeURIComponent(targetId) + "&view=draft"
      );
      if (
        !readBack ||
        !readBack.selected ||
        readBack.selected.kind !== "草稿" ||
        readBack.selected.design !== currentDesign.name ||
        readBack.canonical_text !== submittedCanonical
      ) {
        const msg = "保存后服务端读回核验失败：服务端读回的规范文本与提交的规范文本不一致！";
        setBoxMessage("tl-verify-error-box", msg);
        showGlobalError(msg);
        return;
      }

      currentDesign = await fetchDesignDetail(currentDesign.name);
      await refreshKnownTypesDatalist();
      applyLoadedDraftDetail(readBack, "已保存并经服务端读回逐字核对一致。");
      renderWorkspaceHeaderAndSidebar();
    } catch (err) {
      confirmBtn.disabled = hasUnverifiedChanges || !lastVerifiedResult;
      setBoxMessage("tl-verify-error-box", err.message);
    }
  }

  // ==================== B15 删除草稿与放弃设计影响确认 ====================

  async function openDeleteDraftModal() {
    if (!currentDesign || editorMode !== "save" || !currentDraftId) return;
    setBoxMessage("tl-delete-draft-error", "");
    const detail = await apiRequest(
      "GET",
      "/api/type-library/types/detail?name=" + encodeURIComponent(currentDraftId) + "&view=draft"
    );
    const allDraftDeps =
      detail.dependents && Array.isArray(detail.dependents.drafts)
        ? detail.dependents.drafts
        : [];
    const otherReferencingDrafts = allDraftDeps.filter((d) => d.identifier !== currentDraftId);

    pendingDeleteContext = {
      design: currentDesign.name,
      identifier: currentDraftId,
      expectedText: detail.canonical_text
    };

    document.getElementById("tl-delete-draft-target-label").textContent =
      `${currentDraftId}（所在设计：${currentDesign.name}）`;

    const depsBox = document.getElementById("tl-delete-draft-dependents-box");
    if (!otherReferencingDrafts.length) {
      depsBox.innerHTML = `<div class="muted-note">当前没有其他进行中草稿引用本草稿。</div>`;
    } else {
      depsBox.innerHTML = `<ul class="tl-relation-list" id="tl-delete-draft-dependents-list">${otherReferencingDrafts
        .map(
          (item) =>
            `<li class="tl-relation-item"><code class="mono">${esc(item.identifier)}</code> · <span>${esc(item.name)}</span> <span class="muted-note">（所在设计：${esc(item.design)}）</span></li>`
        )
        .join("")}</ul>`;
    }

    document.getElementById("tl-delete-draft-expected-pre").textContent = detail.canonical_text;
    openConceptModal("tl-delete-draft-modal");
    const delBody = document.getElementById("tl-delete-draft-modal-body");
    if (delBody) delBody.scrollTop = 0;
  }

  async function confirmDeleteDraft() {
    if (!pendingDeleteContext) return;
    setBoxMessage("tl-delete-draft-error", "");
    try {
      const res = await apiRequest("POST", "/api/type-library/drafts/delete", {
        design: pendingDeleteContext.design,
        identifier: pendingDeleteContext.identifier,
        expected_text: pendingDeleteContext.expectedText
      });
      const targetDesignName = pendingDeleteContext.design;
      const deletedId = res && res.deleted ? res.deleted : pendingDeleteContext.identifier;
      pendingDeleteContext = null;
      document.getElementById("tl-delete-draft-modal").classList.add("hidden");
      await openDesignWorkspace(targetDesignName, null);
      showConceptToast("tl-design-ws-toast", `已删除草稿“${deletedId}”。`);
    } catch (err) {
      setBoxMessage("tl-delete-draft-error", err.message);
    }
  }

  async function openAbandonDesignModal(designName) {
    if (!designName) return;
    setBoxMessage("tl-abandon-design-error", "");
    const designObj = await fetchDesignDetail(designName);
    const drafts = Array.isArray(designObj.types) ? designObj.types : [];

    pendingAbandonContext = {
      design: designObj.name,
      expectedDrafts: drafts.map((t) => t.identifier)
    };

    document.getElementById("tl-abandon-design-target-label").textContent = designObj.name;
    const box = document.getElementById("tl-abandon-drafts-box");
    if (!drafts.length) {
      box.innerHTML = `<div class="muted-note" id="tl-abandon-empty-note">该设计当前没有草稿；放弃后设计状态将置为“已放弃”。</div>`;
    } else {
      box.innerHTML = `<ul class="tl-relation-list" id="tl-abandon-drafts-list">${drafts
        .map(
          (t) =>
            `<li class="tl-relation-item tl-abandon-draft-item"><code class="mono tl-abandon-draft-id">${esc(t.identifier)}</code> · <span>${esc(t.name)}</span></li>`
        )
        .join("")}</ul>`;
    }

    openConceptModal("tl-abandon-design-modal");
    const abandonBody = document.getElementById("tl-abandon-design-modal-body");
    if (abandonBody) abandonBody.scrollTop = 0;
  }

  async function confirmAbandonDesign() {
    if (!pendingAbandonContext) return;
    setBoxMessage("tl-abandon-design-error", "");
    try {
      const targetName = pendingAbandonContext.design;
      const res = await apiRequest("POST", "/api/type-library/designs/abandon", {
        design: targetName,
        expected_drafts: pendingAbandonContext.expectedDrafts
      });
      const abandonedDesign = res && res.design ? res.design : targetName;
      pendingAbandonContext = null;
      document.getElementById("tl-abandon-design-modal").classList.add("hidden");
      if (designsView === "workspace" && currentDesign && currentDesign.name === targetName) {
        showDesignsListPanel();
      }
      await loadDesignsList();
      showConceptToast("tl-designs-list-toast", `已放弃设计“${abandonedDesign}”。`);
    } catch (err) {
      setBoxMessage("tl-abandon-design-error", err.message);
    }
  }

  // ==================== 事件绑定 ====================

  function bindEvents() {
    window.addEventListener("beforeunload", (e) => {
      if (hasUnsavedChanges()) {
        e.preventDefault();
        e.returnValue = "";
      }
    });

    const statusFilter = document.getElementById("tl-design-status-filter");
    if (statusFilter) {
      statusFilter.addEventListener("change", () => {
        loadDesignsList().catch((err) => showGlobalError("加载设计列表失败：" + err.message));
      });
    }

    const openCreateDesignBtn = document.getElementById("btn-tl-open-create-design");
    if (openCreateDesignBtn) {
      openCreateDesignBtn.addEventListener("click", openCreateDesignModal);
    }

    const submitCreateDesignBtn = document.getElementById("btn-tl-submit-create-design");
    if (submitCreateDesignBtn) {
      submitCreateDesignBtn.addEventListener("click", () => {
        submitCreateDesign();
      });
    }

    const designsTbody = document.getElementById("tl-designs-tbody");
    if (designsTbody) {
      designsTbody.addEventListener("click", (e) => {
        const openBtn = e.target.closest("button[data-action='open-design-row']");
        if (openBtn) {
          const dName = openBtn.getAttribute("data-design");
          if (dName) {
            openDesignWorkspace(dName, null).catch((err) =>
              showGlobalError("打开设计工作台失败：" + err.message)
            );
          }
          return;
        }
        const abandonBtn = e.target.closest("button[data-action='abandon-design-row']");
        if (abandonBtn) {
          const dName = abandonBtn.getAttribute("data-design");
          if (dName) {
            openAbandonDesignModal(dName).catch((err) =>
              showGlobalError("加载放弃设计确认信息失败：" + err.message)
            );
          }
        }
      });
    }

    const backToDesignsBtn = document.getElementById("btn-tl-back-to-designs");
    if (backToDesignsBtn) {
      backToDesignsBtn.addEventListener("click", () => {
        confirmBeforeLeave(() => {
          showDesignsListPanel();
          loadDesignsList().catch((err) => showGlobalError("刷新设计列表失败：" + err.message));
        });
      });
    }

    const openCreateDraftBtn = document.getElementById("btn-tl-open-create-draft");
    if (openCreateDraftBtn) {
      openCreateDraftBtn.addEventListener("click", () => {
        confirmBeforeLeave(() => {
          openCreateDraftModal().catch((err) =>
            showGlobalError("打开新建草稿向导失败：" + err.message)
          );
        });
      });
    }

    const abandonCurrentDesignBtn = document.getElementById("btn-tl-abandon-current-design");
    if (abandonCurrentDesignBtn) {
      abandonCurrentDesignBtn.addEventListener("click", () => {
        if (!currentDesign) return;
        openAbandonDesignModal(currentDesign.name).catch((err) =>
          showGlobalError("加载放弃设计确认信息失败：" + err.message)
        );
      });
    }

    const draftsSidebar = document.getElementById("tl-design-drafts-list");
    if (draftsSidebar) {
      draftsSidebar.addEventListener("click", (e) => {
        const navBtn = e.target.closest("button[data-draft-id]");
        if (!navBtn) return;
        const targetId = navBtn.getAttribute("data-draft-id");
        if (!targetId) return;
        if (editorMode === "save" && currentDraftId === targetId) {
          return;
        }
        confirmBeforeLeave(() => {
          loadExistingDraftIntoEditor(targetId, "").catch((err) =>
            showGlobalError("加载草稿失败：" + err.message)
          );
        });
      });
    }

    // 新建草稿弹窗内部事件
    document.getElementById("btn-tl-create-kind-new")?.addEventListener("click", () =>
      switchCreateDraftModalTab("new")
    );
    document.getElementById("btn-tl-create-kind-base")?.addEventListener("click", () =>
      switchCreateDraftModalTab("base")
    );
    document.getElementById("btn-tl-start-blank-draft")?.addEventListener("click", startBlankNewTypeDraft);

    const baseSelect = document.getElementById("tl-base-type-select");
    const baseInput = document.getElementById("tl-base-type-input");
    if (baseSelect && baseInput) {
      baseSelect.addEventListener("change", () => {
        if (baseSelect.value) {
          baseInput.value = baseSelect.value;
        }
        invalidateBaseVerifyState();
      });
      baseInput.addEventListener("input", () => {
        invalidateBaseVerifyState();
      });
    }
    document.getElementById("btn-tl-verify-base-draft")?.addEventListener("click", () => {
      verifyBaseDraftInModal();
    });
    document.getElementById("btn-tl-confirm-create-base-draft")?.addEventListener("click", () => {
      confirmCreateBaseDraftFromModal();
    });

    // 结构化表单事件
    const formEl = document.getElementById("tl-draft-structured-form");
    if (formEl) {
      formEl.addEventListener("input", (e) => handleFormInputOrChange(e.target, false));
      formEl.addEventListener("change", (e) => handleFormInputOrChange(e.target, true));
      formEl.addEventListener("click", (e) => {
        const actionBtn = e.target.closest("button[data-form-action]");
        if (actionBtn) {
          handleFormActionClick(actionBtn);
        }
      });
    }

    document.getElementById("btn-tl-add-param")?.addEventListener("click", () => {
      if (!formState) return;
      formState.params.push(model().createBlankParamState());
      renderParamsFormList();
      markFormModified();
    });

    document.getElementById("btn-tl-add-field")?.addEventListener("click", () => {
      if (!formState) return;
      formState.fields.push(model().createBlankFieldState());
      renderFieldsFormList();
      markFormModified();
    });

    document.getElementById("btn-tl-add-type-check")?.addEventListener("click", () => {
      if (!formState) return;
      formState.typeChecks.push(model().createBlankCheckState("本身"));
      renderTypeChecksFormList();
      markFormModified();
    });

    document.getElementById("btn-tl-verify-draft")?.addEventListener("click", () => {
      verifyCurrentDraft();
    });
    document.getElementById("btn-tl-reset-draft")?.addEventListener("click", resetCurrentDraftForm);
    document.getElementById("btn-tl-delete-draft")?.addEventListener("click", () => {
      openDeleteDraftModal().catch((err) => showGlobalError("加载草稿删除影响失败：" + err.message));
    });
    document.getElementById("btn-tl-confirm-save-draft")?.addEventListener("click", () => {
      confirmSaveVerifiedDraft();
    });

    // 删除草稿、放弃设计、未保存离开确认弹窗按钮
    document.getElementById("btn-tl-confirm-delete-draft")?.addEventListener("click", () => {
      confirmDeleteDraft();
    });
    document.getElementById("btn-tl-confirm-abandon-design")?.addEventListener("click", () => {
      confirmAbandonDesign();
    });
    document.getElementById("btn-tl-unsaved-stay")?.addEventListener("click", () => {
      pendingLeaveCallback = null;
      document.getElementById("tl-unsaved-confirm-modal").classList.add("hidden");
    });
    document.getElementById("btn-tl-unsaved-discard")?.addEventListener("click", () => {
      const cb = pendingLeaveCallback;
      pendingLeaveCallback = null;
      document.getElementById("tl-unsaved-confirm-modal").classList.add("hidden");
      clearEditorState();
      if (typeof cb === "function") {
        cb();
      }
    });

    // B16–B19 定稿、级联报告、导出、ai-pack、导入协作事件
    document.getElementById("btn-tl-export-package")?.addEventListener("click", () => {
      confirmBeforeLeave(() => {
        exportCurrentDesignPackage().catch((err) => showGlobalError("导出设计包失败：" + err.message));
      });
    });
    document.getElementById("btn-tl-copy-aipack")?.addEventListener("click", () => {
      confirmBeforeLeave(() => {
        copyCurrentDesignAiPack().catch((err) => showGlobalError("复制 ai-pack 失败：" + err.message));
      });
    });
    document.getElementById("btn-tl-open-import")?.addEventListener("click", () => {
      openImportDesignModal();
    });
    document.getElementById("btn-tl-ws-open-import")?.addEventListener("click", () => {
      confirmBeforeLeave(() => {
        openImportDesignModal();
      });
    });

    document.getElementById("btn-tl-preview-finalize")?.addEventListener("click", () => {
      confirmBeforeLeave(() => {
        openFinalizePreviewModal().catch((err) => showGlobalError("定稿前预演失败：" + err.message));
      });
    });
    document.getElementById("btn-tl-confirm-finalize-expected")?.addEventListener("click", () => {
      confirmFinalizeWithExpected();
    });
    document.getElementById("tl-finalize-concepts-list")?.addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-action='preview-jump-type']");
      if (!btn) return;
      const target = btn.getAttribute("data-target");
      const ident = btn.getAttribute("data-identifier");
      const preferDraft = btn.getAttribute("data-prefer-draft") === "true";
      const inDesign = btn.getAttribute("data-in-design") === "true";
      document.getElementById("tl-finalize-preview-modal")?.classList.add("hidden");
      const spec = preferDraft || inDesign
        ? { name: ident || target, view: "draft" }
        : { name: target };
      window.BatonTypeLibrary?.navigateToTypeDetail?.(spec)?.catch((err) =>
        showGlobalError("跳转类型详情失败：" + err.message)
      );
    });

    document.getElementById("btn-tl-direct-finalize")?.addEventListener("click", () => {
      confirmBeforeLeave(() => {
        openDirectFinalizeModal();
      });
    });
    document.getElementById("btn-tl-confirm-direct-finalize")?.addEventListener("click", () => {
      confirmDirectFinalize();
    });

    document.getElementById("btn-tl-close-finalize-report")?.addEventListener("click", () => {
      hideFinalizeReport();
    });
    document.getElementById("tl-finalize-report-panel")?.addEventListener("click", (e) => {
      const typeBtn = e.target.closest("button[data-action='report-jump-type']");
      if (typeBtn) {
        const target = typeBtn.getAttribute("data-target");
        if (target) {
          window.BatonTypeLibrary?.navigateToTypeDetail?.({ name: target })?.catch((err) =>
            showGlobalError("跳转类型详情失败：" + err.message)
          );
        }
        return;
      }
      const designBtn = e.target.closest("button[data-action='report-open-design']");
      if (designBtn) {
        const dName = designBtn.getAttribute("data-design");
        if (dName) {
          openDesignWorkspace(dName, null).catch((err) =>
            showGlobalError("打开级联设计失败：" + err.message)
          );
        }
      }
    });

    const importFileInput = document.getElementById("tl-import-file");
    const importUploadBtn = document.getElementById("btn-tl-import-upload");
    const importTextarea = document.getElementById("tl-import-textarea");
    if (importUploadBtn && importFileInput) {
      importUploadBtn.addEventListener("click", () => importFileInput.click());
      importFileInput.addEventListener("change", () => {
        const file = importFileInput.files && importFileInput.files[0];
        if (!file) return;
        const nameEl = document.getElementById("tl-import-file-name");
        if (nameEl) nameEl.textContent = file.name;
        const reader = new FileReader();
        reader.onload = () => {
          if (importTextarea) {
            importTextarea.value = String(reader.result || "");
            markImportTextareaDirty();
          }
        };
        reader.readAsText(file, "UTF-8");
      });
    }
    importTextarea?.addEventListener("input", () => {
      markImportTextareaDirty();
    });
    document.getElementById("btn-tl-import-preview")?.addEventListener("click", () => {
      runImportPreview().catch((err) => showGlobalError("导入预览失败：" + err.message));
    });
    document.getElementById("btn-tl-confirm-import")?.addEventListener("click", () => {
      confirmImportDesign();
    });
    document.getElementById("btn-tl-copy-import-problems")?.addEventListener("click", () => {
      copyImportProblemList();
    });
  }

  // ==================== B16 预演并定稿（按概念审阅） ====================

  async function openFinalizePreviewModal() {
    if (!currentDesign || currentDesign.status !== "进行中") return;
    setBoxMessage("tl-finalize-preview-error", "");
    document.getElementById("tl-finalize-preview-design-name").textContent = currentDesign.name;
    const confirmBtn = document.getElementById("btn-tl-confirm-finalize-expected");
    confirmBtn.disabled = true;

    const resp = await apiRequest("POST", "/api/type-library/designs/preview", {
      design: currentDesign.name,
      include_concepts: true
    });

    const concepts = Array.isArray(resp && resp.concepts) ? resp.concepts : [];
    const expected = concepts.map((c) => ({
      identifier: c.identifier,
      canonical_text: c.canonical_text,
      version: c.target_version,
      check_passed: Boolean(c.check_result && c.check_result.passed)
    }));
    const allPassed =
      Boolean(resp && resp.finalized) &&
      concepts.length > 0 &&
      concepts.every((c) => c.check_result && c.check_result.passed);

    pendingFinalizePreview = {
      design: currentDesign.name,
      expected,
      allPassed
    };

    const summaryEl = document.getElementById("tl-finalize-preview-summary");
    const storageNote = "不含定稿时才会发现的存储问题（如文字超过列宽）";
    if (allPassed) {
      summaryEl.className = "tl-check-box tl-check-ok";
      summaryEl.innerHTML = `<div class="tl-check-headline">静态检查：通过（共 ${concepts.length} 个概念可定稿）</div><div class="tl-check-storage-note">${esc(storageNote)}</div>`;
    } else {
      const totalErrs = Array.isArray(resp && resp.errors) ? resp.errors.length : 0;
      summaryEl.className = "tl-check-box tl-check-fail";
      summaryEl.innerHTML = `<div class="tl-check-headline">静态检查：有 ${totalErrs} 处问题，当前不能定稿</div><div class="tl-check-storage-note">${esc(storageNote)}</div>`;
    }

    const listEl = document.getElementById("tl-finalize-concepts-list");
    listEl.innerHTML = concepts.map((c) => renderPreviewConceptCardHtml(c)).join("");
    confirmBtn.disabled = !allPassed;
    openConceptModal("tl-finalize-preview-modal");
    const previewBody = document.getElementById("tl-finalize-preview-body");
    const previewDialog = document.querySelector("#tl-finalize-preview-modal .tl-finalize-preview-dialog");
    const previewBackdrop = document.getElementById("tl-finalize-preview-modal");
    if (previewBody) previewBody.scrollTop = 0;
    if (previewDialog) previewDialog.scrollTop = 0;
    if (previewBackdrop) previewBackdrop.scrollTop = 0;
  }

  function renderPreviewConceptCardHtml(c) {
    const checkHtml = window.BatonTypeLibrary.buildStaticCheckBoxHtml(c.check_result);
    const refs = Array.isArray(c.referenced_types) ? c.referenced_types : [];
    const refsHtml = refs.length
      ? `<ul class="tl-preview-refs-list">${refs
          .map((r) => {
            const label = r.name ? `${r.target} · ${r.name}` : r.target;
            const badge = r.in_design
              ? ` <span class="badge badge-info">本设计将定稿</span>`
              : "";
            return `<li class="tl-relation-item"><button type="button" class="link-jump-btn" data-action="preview-jump-type" data-target="${esc(r.target)}" data-identifier="${esc(r.identifier)}" data-in-design="${r.in_design ? "true" : "false"}"><span class="mono">${esc(label)}</span></button>${badge}</li>`;
          })
          .join("")}</ul>`
      : `<div class="muted-note">无引用的其他静态类型</div>`;

    const dynList = Array.isArray(c.dynamic_fields) ? c.dynamic_fields : [];
    const dynHtml = dynList.length
      ? `<div class="tl-preview-subblock"><h5 class="concept-section-title">动态结构</h5><ul class="tl-preview-dynamic-list">${dynList
          .map((df) => {
            if (df.runtime_check) {
              const ownerWithVer =
                df.source_owner +
                (df.source_owner_version !== undefined && df.source_owner_version !== null
                  ? `@${df.source_owner_version}`
                  : "");
              return `<li class="tl-preview-dynamic-item"><span class="badge badge-warn tl-runtime-badge">运行时核验</span> <code class="mono">${esc(df.field_identifier)}</code>（类型 <code>{${esc(df.path)}}</code>）：结构由定义字段 <code class="mono">${esc(ownerWithVer)}#${esc(df.source_field)}</code>（<strong>${esc(df.kind_label || "")}</strong>）决定</li>`;
            }
            return `<li class="tl-preview-dynamic-item"><span class="badge badge-danger">${esc(df.kind)}</span> <code class="mono">${esc(df.field_identifier)}</code>（类型 <code>{${esc(df.path)}}</code>）：来源路径无法解析</li>`;
          })
          .join("")}</ul></div>`
      : "";

    const structuredHtml = window.BatonTypeLibrary.buildStructuredDefinitionHtml(
      c.definition,
      c.sentence_display,
      c.sentence_display_error
    );

    return `
      <div class="tl-preview-concept-card" data-preview-concept="${esc(c.identifier)}">
        <div class="tl-preview-concept-head">
          <div class="tl-preview-concept-title">
            <strong>${esc(c.name)}</strong>
            <code class="mono">${esc(c.identifier)}</code>
            <span class="badge badge-info mono">将成为 @${esc(c.target_version)}</span>
          </div>
          <button type="button" class="btn btn-sm" data-action="preview-jump-type" data-target="${esc(c.identifier)}" data-identifier="${esc(c.identifier)}" data-prefer-draft="true">被依赖</button>
        </div>
        ${checkHtml}
        <div class="tl-preview-subblock">
          <h5 class="concept-section-title">引用的其他类型</h5>
          ${refsHtml}
        </div>
        ${dynHtml}
        <details class="tl-preview-structure-details">
          <summary data-clickable="true">展开查看本概念自身结构（定义句、依据参数、字段、类型校验）</summary>
          <div class="tl-preview-structure-body">${structuredHtml}</div>
        </details>
      </div>
    `;
  }

  async function confirmFinalizeWithExpected() {
    if (!pendingFinalizePreview || !pendingFinalizePreview.allPassed) return;
    setBoxMessage("tl-finalize-preview-error", "");
    const confirmBtn = document.getElementById("btn-tl-confirm-finalize-expected");
    confirmBtn.disabled = true;
    const targetDesignName = pendingFinalizePreview.design;
    try {
      const res = await apiRequest("POST", "/api/type-library/designs/finalize", {
        design: targetDesignName,
        expected: pendingFinalizePreview.expected
      });
      pendingFinalizePreview = null;
      document.getElementById("tl-finalize-preview-modal").classList.add("hidden");
      if (res && res.finalized === true) {
        await openDesignWorkspace(targetDesignName, null, true);
      }
      renderFinalizeReport(res);
      if (res && res.finalized === true) {
        showConceptToast("tl-design-ws-toast", `已将设计“${targetDesignName}”定稿。`);
      }
    } catch (err) {
      setBoxMessage("tl-finalize-preview-error", err.message);
    }
  }

  // ==================== B17 直接定稿确认 & B18 定稿后报告 ====================

  function openDirectFinalizeModal() {
    if (!currentDesign || currentDesign.status !== "进行中") return;
    setBoxMessage("tl-direct-finalize-error", "");
    document.getElementById("tl-direct-finalize-design-name").textContent = currentDesign.name;
    openConceptModal("tl-direct-finalize-modal");
  }

  async function confirmDirectFinalize() {
    if (!currentDesign) return;
    setBoxMessage("tl-direct-finalize-error", "");
    clearConceptToast("tl-design-ws-toast");
    clearConceptToast("tl-editor-save-toast");
    const targetDesignName = currentDesign.name;
    try {
      const res = await apiRequest("POST", "/api/type-library/designs/finalize", {
        design: targetDesignName
      });
      document.getElementById("tl-direct-finalize-modal").classList.add("hidden");
      if (res && res.finalized === true) {
        await openDesignWorkspace(targetDesignName, null, true);
      }
      renderFinalizeReport(res);
      if (res && res.finalized === true) {
        showConceptToast("tl-design-ws-toast", `已将设计“${targetDesignName}”定稿。`);
      }
    } catch (err) {
      setBoxMessage("tl-direct-finalize-error", err.message);
    }
  }

  function hideFinalizeReport() {
    const panel = document.getElementById("tl-finalize-report-panel");
    if (panel) panel.classList.add("hidden");
    setBoxMessage("tl-finalize-report-error", "");
    const okEl = document.getElementById("tl-finalize-report-ok");
    if (okEl) okEl.classList.add("hidden");
  }

  function renderFinalizeReport(res) {
    const panel = document.getElementById("tl-finalize-report-panel");
    const titleEl = document.getElementById("tl-finalize-report-title");
    const okEl = document.getElementById("tl-finalize-report-ok");
    if (!panel || !okEl) return;

    if (!res || !res.finalized) {
      if (titleEl) titleEl.textContent = "定稿未通过（整个设计不定稿，状态不变）";
      okEl.classList.add("hidden");
      const errs = Array.isArray(res && res.errors) ? res.errors : [];
      const text = errs.map((e) => `[${e.rule}] ${e.at}`).join("\n");
      setBoxMessage("tl-finalize-report-error", text || "静态检查未通过");
      panel.classList.remove("hidden");
      return;
    }

    if (titleEl) titleEl.textContent = "定稿完成报告";
    setBoxMessage("tl-finalize-report-error", "");
    okEl.classList.remove("hidden");

    const versions = Array.isArray(res.versions) ? res.versions : [];
    const versionsTitleEl = document.getElementById("tl-finalize-report-versions-title");
    if (versionsTitleEl) {
      versionsTitleEl.textContent = `本设计新定稿版本（共 ${versions.length} 项）`;
    }
    document.getElementById("tl-finalize-report-versions").innerHTML = versions.length
      ? `<ul class="tl-relation-list">${versions
          .map((v) => {
            const target = `${v.identifier}@${v.version}`;
            return `<li class="tl-relation-item"><button type="button" class="link-jump-btn" data-action="report-jump-type" data-target="${esc(target)}"><span class="mono">${esc(target)}</span> · ${esc(v.name || "")}</button></li>`;
          })
          .join("")}</ul>`
      : `<div class="muted-note">无新定稿版本</div>`;

    const cascade = Array.isArray(res.cascade) ? res.cascade : [];
    const cascadeTitleEl = document.getElementById("tl-finalize-report-cascade-title");
    if (cascadeTitleEl) {
      cascadeTitleEl.textContent = `级联记录（共 ${cascade.length} 项）`;
    }
    let cascadeHtml = cascade.length
      ? `<ul class="tl-relation-list">${cascade
          .map((item) => {
            if (item.result === "已升级") {
              const target = `${item.identifier}@${item.version}`;
              return `<li class="tl-relation-item"><span class="badge badge-ok">已升级</span> <button type="button" class="link-jump-btn" data-action="report-jump-type" data-target="${esc(target)}"><span class="mono">${esc(target)}</span></button></li>`;
            }
            if (item.result === "检查不通过") {
              const errText = Array.isArray(item.errors)
                ? item.errors.map((e) => `[${e.rule}] ${e.at}`).join("；")
                : "";
              return `<li class="tl-relation-item"><span class="badge badge-danger">检查不通过</span> <code class="mono">${esc(item.identifier)}</code> <span class="muted-note">${esc(errText)}</span></li>`;
            }
            return `<li class="tl-relation-item"><span class="badge badge-info">${esc(item.result)}</span> <code class="mono">${esc(item.identifier)}</code></li>`;
          })
          .join("")}</ul>`
      : `<div class="muted-note">没有受影响的已定稿上层类型</div>`;

    if (res.cascade_design) {
      cascadeHtml += `<div class="item-sub">级联设计：<button type="button" class="link-jump-btn" data-action="report-open-design" data-design="${esc(res.cascade_design)}">${esc(res.cascade_design)}</button></div>`;
    }
    document.getElementById("tl-finalize-report-cascade").innerHTML = cascadeHtml;
    panel.classList.remove("hidden");
  }

  // ==================== B19 导出、ai-pack 与导入协作 ====================

  async function exportCurrentDesignPackage() {
    if (!currentDesign) return;
    showGlobalError("");
    const resp = await fetch(
      API_BASE + "/api/type-library/designs/export?name=" + encodeURIComponent(currentDesign.name),
      { method: "GET", headers: { Accept: "application/json" } }
    );
    const text = await resp.text();
    if (!resp.ok) {
      let errMsg = `HTTP ${resp.status}`;
      try {
        const d = JSON.parse(text);
        if (d && d.error) errMsg = `${d.error}: ${d.message || ""}`;
      } catch (_) {}
      showGlobalError(errMsg);
      return;
    }
    const blob = new Blob([text], { type: "application/json;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = currentDesign.name.replace(/[/\\:*?"<>|]/g, "_") + ".baton-types.json";
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  }

  async function copyCurrentDesignAiPack() {
    if (!currentDesign) return;
    showGlobalError("");
    const tipEl = document.getElementById("tl-ws-copy-tip");
    if (tipEl) {
      tipEl.classList.add("hidden");
      tipEl.textContent = "";
    }
    const resp = await fetch(
      API_BASE + "/api/type-library/designs/ai-pack?name=" + encodeURIComponent(currentDesign.name),
      { method: "GET", headers: { Accept: "text/plain, application/json" } }
    );
    const rawText = await resp.text();
    if (!resp.ok) {
      let errMsg = `HTTP ${resp.status}`;
      try {
        const d = JSON.parse(rawText);
        if (d && d.error) errMsg = `${d.error}: ${d.message || ""}`;
      } catch (_) {}
      showGlobalError(errMsg);
      return;
    }
    window.__batonLastAiPackText = rawText;
    let copied = false;
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      try {
        await navigator.clipboard.writeText(rawText);
        copied = true;
      } catch (_) {
        copied = false;
      }
    }
    if (copied && tipEl) {
      tipEl.textContent = "已复制 ai-pack 原文";
      tipEl.classList.remove("hidden");
    } else {
      const modal = document.getElementById("ai-pack-modal");
      const titleEl = document.getElementById("ai-pack-modal-title");
      const taEl = document.getElementById("ai-pack-modal-textarea");
      if (modal && taEl) {
        if (titleEl) titleEl.textContent = `复制 ai-pack 原文（${currentDesign.name}）`;
        taEl.value = rawText;
        openConceptModal("ai-pack-modal");
        const aiBody = document.getElementById("ai-pack-modal-body");
        if (aiBody) aiBody.scrollTop = 0;
      }
    }
  }

  function openImportDesignModal() {
    pendingImportState = null;
    const ta = document.getElementById("tl-import-textarea");
    const fileInput = document.getElementById("tl-import-file");
    const fileNameEl = document.getElementById("tl-import-file-name");
    if (ta) ta.value = "";
    if (fileInput) fileInput.value = "";
    if (fileNameEl) fileNameEl.textContent = "";
    setBoxMessage("tl-import-extract-notice", "");
    setBoxMessage("tl-import-error", "");
    document.getElementById("tl-import-dirty-hint")?.classList.add("hidden");
    document.getElementById("tl-import-preview-changes")?.classList.add("hidden");
    document.getElementById("tl-import-problems-box")?.classList.add("hidden");
    setBoxMessage("tl-import-problems-copy-tip", "");
    const problemPre = document.getElementById("tl-import-problem-text");
    if (problemPre) problemPre.textContent = "";
    const confirmBtn = document.getElementById("btn-tl-confirm-import");
    if (confirmBtn) confirmBtn.disabled = true;
    openConceptModal("tl-import-design-modal");
    const importBody = document.getElementById("tl-import-modal-body");
    if (importBody) importBody.scrollTop = 0;
  }

  function markImportTextareaDirty() {
    setBoxMessage("tl-import-extract-notice", "");
    if (pendingImportState) {
      pendingImportState = null;
      const confirmBtn = document.getElementById("btn-tl-confirm-import");
      if (confirmBtn) confirmBtn.disabled = true;
      document.getElementById("tl-import-dirty-hint")?.classList.remove("hidden");
    }
  }

  function extractSingleJsonCodeBlock(rawText) {
    const raw = String(rawText ?? "");
    const matches = Array.from(raw.matchAll(/```json[ \t]*\r?\n([\s\S]*?)```/g));
    if (matches.length === 1) {
      return { extracted: true, text: matches[0][1] };
    }
    return { extracted: false, text: raw };
  }

  function buildImportProblemListFromErrors(errors) {
    const lines = ["导入检查发现以下问题，请修正后重新输出完整的设计包："];
    for (const err of errors || []) {
      lines.push(`- [${err.rule}] 位置：${err.at}`);
    }
    return lines.join("\n");
  }

  function buildImportProblemListFromApiError(code, message) {
    return `导入检查发现以下问题，请修正后重新输出完整的设计包：\n- [${code}] ${message}`;
  }

  async function runImportPreview() {
    const ta = document.getElementById("tl-import-textarea");
    if (!ta) return;
    pendingImportState = null;
    document.getElementById("btn-tl-confirm-import").disabled = true;
    document.getElementById("tl-import-dirty-hint").classList.add("hidden");
    document.getElementById("tl-import-preview-changes").classList.add("hidden");
    document.getElementById("tl-import-problems-box").classList.add("hidden");
    setBoxMessage("tl-import-problems-copy-tip", "");
    setBoxMessage("tl-import-error", "");

    const extraction = extractSingleJsonCodeBlock(ta.value);
    if (extraction.extracted) {
      ta.value = extraction.text;
      setBoxMessage("tl-import-extract-notice", "已从回复中提取 JSON 代码块");
    } else {
      setBoxMessage("tl-import-extract-notice", "");
    }

    const submitText = ta.value;
    try {
      const resp = await apiRequest("POST", "/api/type-library/designs/import/preview", {
        text: submitText
      });
      if (resp && resp.valid) {
        pendingImportState = { text: submitText, preview: resp };
        const metaEl = document.getElementById("tl-import-preview-meta");
        const descNote = resp.description ? `（说明：${resp.description}）` : "";
        metaEl.textContent = `设计：${resp.design}（${resp.design_action}） · 说明操作：${resp.description_action}${descNote}`;
        const types = Array.isArray(resp.types) ? resp.types : [];
        document.getElementById("tl-import-preview-tbody").innerHTML = types
          .map(
            (t) =>
              `<tr><td class="mono">${esc(t.identifier)}</td><td>${esc(t.action)}</td><td class="mono">${
                t.base_version !== undefined && t.base_version !== null ? "@" + esc(t.base_version) : "-"
              }</td></tr>`
          )
          .join("");
        document.getElementById("tl-import-preview-changes").classList.remove("hidden");
        document.getElementById("btn-tl-confirm-import").disabled = false;
      } else {
        const errs = (resp && resp.errors) || [];
        document.getElementById("tl-import-problem-text").textContent =
          buildImportProblemListFromErrors(errs);
        document.getElementById("tl-import-problems-box").classList.remove("hidden");
      }
    } catch (err) {
      setBoxMessage("tl-import-error", err.message);
      const rawMsg =
        err.payload && err.payload.message ? err.payload.message : err.message;
      document.getElementById("tl-import-problem-text").textContent =
        buildImportProblemListFromApiError(err.code || "ERROR", rawMsg);
      document.getElementById("tl-import-problems-box").classList.remove("hidden");
    }
  }

  async function confirmImportDesign() {
    if (!pendingImportState) return;
    const ta = document.getElementById("tl-import-textarea");
    const submitText = ta ? ta.value : pendingImportState.text;
    setBoxMessage("tl-import-error", "");
    try {
      const res = await apiRequest("POST", "/api/type-library/designs/import", {
        text: submitText,
        preview: pendingImportState.preview
      });
      const targetDesign = res && res.design ? res.design : pendingImportState.preview.design;
      const designAction =
        res && res.design_action ? res.design_action : pendingImportState.preview.design_action;
      pendingImportState = null;
      document.getElementById("tl-import-design-modal").classList.add("hidden");
      await loadDesignsList();
      await openDesignWorkspace(targetDesign, null);
      showConceptToast("tl-design-ws-toast", `已导入设计包“${targetDesign}”（${designAction}设计）。`);
    } catch (err) {
      document.getElementById("btn-tl-confirm-import").disabled = true;
      if (err && err.code === "IMPORT_PREVIEW_STALE") {
        pendingImportState = null;
        document.getElementById("tl-import-problems-box")?.classList.add("hidden");
        const problemPre = document.getElementById("tl-import-problem-text");
        if (problemPre) problemPre.textContent = "";
        setBoxMessage("tl-import-error", "预览已过期，请重新预览");
        return;
      }
      setBoxMessage("tl-import-error", err.message);
      const rawMsg =
        err.payload && err.payload.message ? err.payload.message : err.message;
      document.getElementById("tl-import-problem-text").textContent =
        buildImportProblemListFromApiError(err.code || "ERROR", rawMsg);
      document.getElementById("tl-import-problems-box").classList.remove("hidden");
    }
  }

  function copyImportProblemList() {
    const problemText = document.getElementById("tl-import-problem-text")?.textContent || "";
    if (!problemText) return;
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      navigator.clipboard
        .writeText(problemText)
        .then(() => {
          setBoxMessage("tl-import-problems-copy-tip", "已复制问题清单");
        })
        .catch(() => {
          setBoxMessage("tl-import-problems-copy-tip", "剪贴板不可用，请手动从下方框内复制");
        });
    } else {
      setBoxMessage("tl-import-problems-copy-tip", "剪贴板不可用，请手动从下方框内复制");
    }
  }

  async function refresh() {
    if (designsView === "workspace" && currentDesign) {
      if (hasUnsavedChanges()) {
        // 有未保存修改时不覆盖用户当前编辑表单，仅同步设计元信息与侧栏草稿列表
        currentDesign = await fetchDesignDetail(currentDesign.name);
        renderWorkspaceHeaderAndSidebar();
        return;
      }
      await openDesignWorkspace(currentDesign.name, currentDraftId);
      return;
    }
    await loadDesignsList();
  }

  function activate() {
    if (designsView === "workspace" && currentDesign) {
      refresh().catch((err) => showGlobalError("刷新设计工作台失败：" + err.message));
      return;
    }
    showDesignsListPanel();
    loadDesignsList().catch((err) => showGlobalError("加载设计列表失败：" + err.message));
  }

  bindEvents();

  window.BatonTypeLibraryDesigns = {
    activate,
    refresh,
    hasUnsavedChanges,
    confirmBeforeLeave
  };
})();
