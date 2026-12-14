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
    const modal = document.getElementById("tl-unsaved-confirm-modal");
    if (modal) {
      modal.classList.remove("hidden");
    }
  }

  // ==================== B10 设计列表与新建设计 ====================

  function showDesignsListPanel() {
    designsView = "list";
    clearEditorState();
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
      tbody.innerHTML = `<tr><td colspan="5" class="muted-note">当前没有匹配的设计，可点击右上角“+ 新建设计”创建。</td></tr>`;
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
    document.getElementById("tl-create-design-modal").classList.remove("hidden");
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

  async function openDesignWorkspace(designName, preferredDraftId) {
    showGlobalError("");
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
    document.getElementById("btn-tl-open-create-draft").classList.toggle("hidden", !isOpen);
    document.getElementById("btn-tl-abandon-current-design").classList.toggle("hidden", !isOpen);

    const listEl = document.getElementById("tl-design-drafts-list");
    if (!drafts.length) {
      listEl.innerHTML = `<div class="muted-note tl-sidebar-empty">${
        isOpen ? "当前设计尚无草稿，请点击右上角“+ 新建草稿”。" : `该设计${esc(currentDesign.status)}，无进行中草稿。`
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
      emptyEl.textContent = "当前设计内还没有草稿；点击右上角“+ 新建草稿”可创建全新类型或以已定稿类型的最新版本为底稿。";
    }
  }

  // ==================== B12 新建草稿引导 ====================

  function switchCreateDraftModalTab(tabKind) {
    const isBase = tabKind === "base";
    document.getElementById("btn-tl-create-kind-new").classList.toggle("active", !isBase);
    document.getElementById("btn-tl-create-kind-base").classList.toggle("active", isBase);
    document.getElementById("tl-create-new-box").classList.toggle("hidden", isBase);
    document.getElementById("tl-create-base-box").classList.toggle("hidden", !isBase);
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
    document.getElementById("tl-create-draft-modal").classList.remove("hidden");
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
    setBoxMessage("tl-editor-save-toast", toastMessage);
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
                    <textarea rows="1" class="mono tl-flex-grow" data-fcheck-prop="content" data-field-idx="${fIdx}" data-check-idx="${cIdx}" placeholder="校验内容原文">${esc(fc.content)}</textarea>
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
              <textarea rows="1" class="mono tl-flex-grow" data-tcheck-prop="content" data-check-idx="${idx}" placeholder="类型校验内容原文">${esc(tc.content)}</textarea>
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
    if (!isCreateMode && oldText === newText) {
      return `<div class="concept-card-box muted-note">与当前库中已保存的规范文本完全一致（无逐行差异）。</div>`;
    }
    const diffRows = M.computeLineDiff(isCreateMode ? "" : oldText || "", newText || "");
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
    return `<div class="tl-diff-container">${linesHtml}</div>`;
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
    } catch (err) {
      lastVerifiedResult = null;
      hasUnverifiedChanges = true;
      syncCanonicalSidePane();
      document.getElementById("tl-verify-ok-body").classList.add("hidden");
      setBoxMessage("tl-verify-error-box", err.message);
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
    document.getElementById("tl-delete-draft-modal").classList.remove("hidden");
  }

  async function confirmDeleteDraft() {
    if (!pendingDeleteContext) return;
    setBoxMessage("tl-delete-draft-error", "");
    try {
      await apiRequest("POST", "/api/type-library/drafts/delete", {
        design: pendingDeleteContext.design,
        identifier: pendingDeleteContext.identifier,
        expected_text: pendingDeleteContext.expectedText
      });
      const targetDesignName = pendingDeleteContext.design;
      pendingDeleteContext = null;
      document.getElementById("tl-delete-draft-modal").classList.add("hidden");
      await openDesignWorkspace(targetDesignName, null);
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

    document.getElementById("tl-abandon-design-modal").classList.remove("hidden");
  }

  async function confirmAbandonDesign() {
    if (!pendingAbandonContext) return;
    setBoxMessage("tl-abandon-design-error", "");
    try {
      const targetName = pendingAbandonContext.design;
      await apiRequest("POST", "/api/type-library/designs/abandon", {
        design: targetName,
        expected_drafts: pendingAbandonContext.expectedDrafts
      });
      pendingAbandonContext = null;
      document.getElementById("tl-abandon-design-modal").classList.add("hidden");
      if (designsView === "workspace" && currentDesign && currentDesign.name === targetName) {
        showDesignsListPanel();
      }
      await loadDesignsList();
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
