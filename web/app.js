(function () {
  const API_BASE = window.location.protocol.startsWith("http")
    ? ""
    : "http://localhost:8080";

  const HTTP_TYPES = new Set(["openai", "anthropic", "gemini"]);
  const DEFAULT_BASE_URLS = {
    openai: "https://api.openai.com",
    anthropic: "https://api.anthropic.com",
    gemini: "https://generativelanguage.googleapis.com"
  };
  const DEFAULT_COMMANDS = {
    "agy-cli": "agy",
    "gemini-cli": "gemini",
    "claude-cli": "claude",
    "codex-cli": "codex"
  };
  const STATUS_META = {
    CAPTURED: { label: "已记录待确认", cls: "badge-warn" },
    IN_PROGRESS: { label: "实施中", cls: "badge-info" },
    COMPLETED: { label: "已完成", cls: "badge-ok" },
    CANCELED: { label: "已取消", cls: "badge-off" }
  };
  const SOURCE_LABELS = {
    AI_CHAT: "对话录入",
    WEB_UI: "网页录入",
    API: "接口录入"
  };

  const REQ_PAGE_SIZE = 20;
  const CALL_LOG_PAGE_SIZE = 20;
  const AI_SUBTABS = new Set(["providers", "instances", "playground", "call-logs"]);

  let activeTab = "requirements";
  let activeAiSubtab = "providers";
  let requirements = [];
  let reqOffset = 0;
  let reqTotal = 0;
  let providers = [];
  let instances = [];
  let callLogs = [];
  let callLogOffset = 0;
  let callLogTotal = 0;
  const callLogDetailsCache = new Map();

  function esc(val) {
    return String(val ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function fmtTime(val) {
    if (!val) return "-";
    return String(val).replace("T", " ").slice(0, 19);
  }

  function showAlert(msg) {
    const el = document.getElementById("global-alert");
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  async function apiFetchWithHeaders(path, options = {}) {
    const headers = Object.assign({ "Content-Type": "application/json" }, options.headers || {});
    const resp = await fetch(API_BASE + path, Object.assign({}, options, { headers }));
    if (resp.status === 204) {
      return { data: null, headers: resp.headers };
    }
    const text = await resp.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch (_) {
      data = { error: text };
    }
    if (!resp.ok) {
      const method = options.method || "GET";
      const rawErr = data && data.error;
      const detail =
        rawErr && rawErr !== "Not Found"
          ? rawErr
          : `${method} ${path} -> HTTP ${resp.status}${rawErr ? " (" + rawErr + ")" : ""}`;
      throw new Error(detail);
    }
    return { data, headers: resp.headers };
  }

  async function apiFetch(path, options = {}) {
    const res = await apiFetchWithHeaders(path, options);
    return res.data;
  }

  function parseTotalHeader(headers, fallbackCount) {
    const raw = headers && headers.get("X-Total-Count");
    const parsed = raw !== null && raw !== undefined ? Number(raw) : NaN;
    return Number.isFinite(parsed) && parsed >= 0 ? parsed : fallbackCount;
  }

  function renderPager({ barId, infoId, prevId, nextId, offset, pageSize, itemCount, total }) {
    const bar = document.getElementById(barId);
    const info = document.getElementById(infoId);
    const prevBtn = document.getElementById(prevId);
    const nextBtn = document.getElementById(nextId);
    if (!bar || !info || !prevBtn || !nextBtn) return;

    if (total <= 0) {
      bar.classList.add("hidden");
      return;
    }
    bar.classList.remove("hidden");
    const start = offset + 1;
    const end = Math.min(offset + itemCount, total);
    const currentPage = Math.floor(offset / pageSize) + 1;
    const totalPages = Math.max(1, Math.ceil(total / pageSize));
    info.textContent = `显示第 ${start}-${end} 条，共 ${total} 条（第 ${currentPage}/${totalPages} 页）`;
    prevBtn.disabled = offset <= 0;
    nextBtn.disabled = offset + itemCount >= total;
  }

  function switchAiSubtab(subtabName, updateHash = true) {
    activeAiSubtab = AI_SUBTABS.has(subtabName) ? subtabName : "providers";
    document.querySelectorAll("#tab-ai-models .subtab-btn").forEach((btn) => {
      btn.classList.toggle("active", btn.getAttribute("data-subtab") === activeAiSubtab);
    });
    document.querySelectorAll("#tab-ai-models .subtab-pane").forEach((pane) => {
      pane.classList.toggle("hidden", pane.id !== `subtab-${activeAiSubtab}`);
    });
    if (updateHash && activeTab === "ai-models") {
      window.location.hash = `ai-models/${activeAiSubtab}`;
    }
    if (activeAiSubtab === "call-logs") {
      loadCallLogs().catch((err) => showAlert("加载调用日志失败：" + err.message));
    }
  }

  function switchTab(tabName, subtabName, updateHash = true) {
    if (tabName === "ai-models" || tabName === "models") {
      activeTab = "ai-models";
    } else if (tabName === "concepts" || tabName === "type-library") {
      activeTab = "concepts";
    } else if (tabName === "executions") {
      activeTab = "executions";
    } else if (tabName === "progress") {
      activeTab = "progress";
    } else if (tabName === "legacy-concepts") {
      activeTab = "legacy-concepts";
    } else if (tabName === "workbench") {
      activeTab = "workbench";
    } else {
      activeTab = "requirements";
    }

    document.querySelectorAll(".tab-btn").forEach((btn) => {
      btn.classList.toggle("active", btn.getAttribute("data-tab") === activeTab);
    });
    document.getElementById("tab-requirements").classList.toggle("hidden", activeTab !== "requirements");
    const conceptsTabEl = document.getElementById("tab-concepts");
    if (conceptsTabEl) {
      conceptsTabEl.classList.toggle("hidden", activeTab !== "concepts");
    }
    const executionsTabEl = document.getElementById("tab-executions");
    if (executionsTabEl) {
      executionsTabEl.classList.toggle("hidden", activeTab !== "executions");
    }
    const progressTabEl = document.getElementById("tab-progress");
    if (progressTabEl) {
      progressTabEl.classList.toggle("hidden", activeTab !== "progress");
    }
    const legacyConceptsTabEl = document.getElementById("tab-legacy-concepts");
    if (legacyConceptsTabEl) {
      legacyConceptsTabEl.classList.toggle("hidden", activeTab !== "legacy-concepts");
    }
    document.getElementById("tab-ai-models").classList.toggle("hidden", activeTab !== "ai-models");
    const workbenchTabEl = document.getElementById("tab-workbench");
    if (workbenchTabEl) {
      workbenchTabEl.classList.toggle("hidden", activeTab !== "workbench");
    }

    if (activeTab === "ai-models") {
      switchAiSubtab(subtabName || activeAiSubtab, updateHash);
    } else if (activeTab === "concepts") {
      const tlSub = subtabName === "designs" ? "designs" : subtabName === "types" ? "types" : undefined;
      if (updateHash) {
        const resolvedSub =
          tlSub ||
          (window.BatonTypeLibrary && typeof window.BatonTypeLibrary.getActiveSubtab === "function"
            ? window.BatonTypeLibrary.getActiveSubtab()
            : "types");
        window.location.hash = resolvedSub === "designs" ? "concepts/designs" : "concepts";
      }
      if (window.BatonTypeLibrary && typeof window.BatonTypeLibrary.activate === "function") {
        window.BatonTypeLibrary.activate(tlSub);
      }
    } else if (activeTab === "executions") {
      if (updateHash) {
        window.location.hash = "executions";
      }
      if (window.BatonExecutions && typeof window.BatonExecutions.activate === "function") {
        window.BatonExecutions.activate();
      }
    } else if (activeTab === "progress") {
      const stepTarget =
        subtabName && subtabName !== "overview" ? String(subtabName) : undefined;
      if (updateHash) {
        window.location.hash = stepTarget ? `progress/${stepTarget}` : "progress";
      }
      if (window.BatonProgress && typeof window.BatonProgress.activate === "function") {
        window.BatonProgress.activate(stepTarget || "overview");
      }
    } else if (activeTab === "legacy-concepts") {
      if (window.BatonConcepts && typeof window.BatonConcepts.activate === "function") {
        window.BatonConcepts.activate(subtabName, updateHash);
      }
    } else if (activeTab === "workbench") {
      if (updateHash) {
        window.location.hash = "workbench";
      }
      if (window.BatonWorkbench && typeof window.BatonWorkbench.activate === "function") {
        window.BatonWorkbench.activate(subtabName);
      }
    } else if (updateHash) {
      window.location.hash = "requirements";
    }
  }

  function requestSwitchTab(targetTab, subtabName, afterSwitch) {
    const proceed = () => {
      switchTab(targetTab, subtabName, true);
      if (typeof afterSwitch === "function") {
        return afterSwitch();
      }
    };
    if (
      activeTab === "concepts" &&
      targetTab !== "concepts" &&
      targetTab !== "type-library" &&
      window.BatonTypeLibrary &&
      typeof window.BatonTypeLibrary.confirmBeforeLeave === "function"
    ) {
      window.BatonTypeLibrary.confirmBeforeLeave(proceed);
      return;
    }
    return proceed();
  }

  async function loadRequirements(resetPage = false) {
    if (resetPage) {
      reqOffset = 0;
    }
    const status = document.getElementById("req-filter-status").value;
    const keyword = document.getElementById("req-filter-keyword").value.trim();
    const params = new URLSearchParams({
      limit: String(REQ_PAGE_SIZE),
      offset: String(reqOffset)
    });
    if (status) params.set("status", status);
    if (keyword) params.set("keyword", keyword);
    const { data, headers } = await apiFetchWithHeaders(`/api/requirements?${params.toString()}`);
    requirements = data || [];
    reqTotal = parseTotalHeader(headers, requirements.length);
    if (requirements.length === 0 && reqOffset > 0 && reqTotal > 0) {
      reqOffset = Math.max(0, Math.floor((reqTotal - 1) / REQ_PAGE_SIZE) * REQ_PAGE_SIZE);
      return loadRequirements(false);
    }
    renderRequirements();
  }

  async function loadCallLogs(resetPage = false) {
    if (resetPage) {
      callLogOffset = 0;
    }
    const status = document.getElementById("call-log-filter-status").value;
    const instanceKey = document.getElementById("call-log-filter-instance").value;
    const params = new URLSearchParams({
      limit: String(CALL_LOG_PAGE_SIZE),
      offset: String(callLogOffset)
    });
    if (status) params.set("status", status);
    if (instanceKey) params.set("instanceKey", instanceKey);
    const { data, headers } = await apiFetchWithHeaders(`/api/ai/call-logs?${params.toString()}`);
    callLogs = data || [];
    callLogTotal = parseTotalHeader(headers, callLogs.length);
    if (callLogs.length === 0 && callLogOffset > 0 && callLogTotal > 0) {
      callLogOffset = Math.max(0, Math.floor((callLogTotal - 1) / CALL_LOG_PAGE_SIZE) * CALL_LOG_PAGE_SIZE);
      return loadCallLogs(false);
    }
    renderCallLogs();
  }

  async function loadModels() {
    const onlyAvailable = document.getElementById("chk-only-available").checked;
    const [provList, instList] = await Promise.all([
      apiFetch("/api/ai/providers"),
      apiFetch(`/api/ai/instances?onlyAvailable=${onlyAvailable}`)
    ]);
    providers = provList || [];
    instances = instList || [];
    renderProviders();
    renderInstances();
    renderCallSelector();
    renderCallLogFilterInstances();
    await loadCallLogs(false);
  }

  async function loadAll() {
    showAlert("");
    try {
      const tasks = [loadRequirements(false), loadModels()];
      if (activeTab === "concepts" && window.BatonTypeLibrary && typeof window.BatonTypeLibrary.refresh === "function") {
        tasks.push(window.BatonTypeLibrary.refresh());
      }
      if (activeTab === "executions" && window.BatonExecutions && typeof window.BatonExecutions.refresh === "function") {
        tasks.push(window.BatonExecutions.refresh());
      }
      if (activeTab === "progress" && window.BatonProgress && typeof window.BatonProgress.refresh === "function") {
        tasks.push(window.BatonProgress.refresh());
      }
      if (activeTab === "legacy-concepts" && window.BatonConcepts && typeof window.BatonConcepts.refresh === "function") {
        tasks.push(window.BatonConcepts.refresh());
      }
      if (activeTab === "workbench" && window.BatonWorkbench && typeof window.BatonWorkbench.refresh === "function") {
        tasks.push(window.BatonWorkbench.refresh());
      }
      await Promise.all(tasks);
    } catch (err) {
      showAlert("加载数据失败：" + err.message);
    }
  }

  function renderRequirements() {
    const listEl = document.getElementById("requirements-list");
    if (!requirements.length) {
      listEl.innerHTML = `<div class="muted-note">暂无匹配的需求记录</div>`;
    } else {
      listEl.innerHTML = requirements
        .map((req) => {
          const st = STATUS_META[req.status] || { label: req.status, cls: "badge-off" };
          const src = SOURCE_LABELS[req.source] || req.source;
          const specHtml = req.clarifiedSpec
            ? `<div class="req-block req-block-spec">
                 <div class="req-block-label">澄清确认口径</div>
                 <div class="req-block-text">${esc(req.clarifiedSpec)}</div>
               </div>`
            : "";
          const deliveryHtml = req.deliveryNote
            ? `<div class="req-delivery">交付记录：${esc(req.deliveryNote)}</div>`
            : "";
          const convText = req.conversationId ? ` · 会话 ${esc(req.conversationId.slice(0, 8))}` : "";

          return `
            <article class="req-card">
              <div class="req-card-header">
                <div>
                  <div class="req-title-row">
                    <span class="req-code mono">${esc(req.reqCode)}</span>
                    <span class="req-title">${esc(req.title)}</span>
                    <span class="badge ${st.cls}">${esc(st.label)}</span>
                  </div>
                  <div class="req-meta">来源：${esc(src)}${convText} · 提出时间：${esc(fmtTime(req.createdAt))} · 更新时间：${esc(fmtTime(req.updatedAt))}</div>
                </div>
                <div>
                  <button class="btn btn-sm" data-req-action="edit" data-id="${req.id}">编辑 / 更新</button>
                  <button class="btn btn-sm btn-danger" data-req-action="del" data-id="${req.id}">删除</button>
                </div>
              </div>
              <div class="req-block">
                <div class="req-block-label">原始需求描述</div>
                <div class="req-block-text">${esc(req.rawDescription)}</div>
              </div>
              ${specHtml}
              ${deliveryHtml}
            </article>
          `;
        })
        .join("");
    }
    renderPager({
      barId: "requirements-pager",
      infoId: "req-page-info",
      prevId: "btn-req-prev",
      nextId: "btn-req-next",
      offset: reqOffset,
      pageSize: REQ_PAGE_SIZE,
      itemCount: requirements.length,
      total: reqTotal
    });
  }

  function openRequirementModal(req) {
    document.getElementById("requirement-form").reset();
    document.getElementById("req-id").value = req ? req.id : "";
    document.getElementById("req-modal-title").textContent = req
      ? `编辑需求 (${req.reqCode})`
      : "新增需求记录";

    if (req) {
      document.getElementById("req-title").value = req.title || "";
      document.getElementById("req-status").value = req.status || "CAPTURED";
      document.getElementById("req-raw").value = req.rawDescription || "";
      document.getElementById("req-spec").value = req.clarifiedSpec || "";
      document.getElementById("req-delivery").value = req.deliveryNote || "";
    } else {
      document.getElementById("req-status").value = "CAPTURED";
    }
    document.getElementById("requirement-modal").classList.remove("hidden");
  }

  function renderInstances() {
    const tbody = document.getElementById("instances-tbody");
    if (!instances.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="muted-note">暂无匹配的模型调用实例</td></tr>`;
      return;
    }
    tbody.innerHTML = instances
      .map((inst) => {
        const defaultBadge = inst.isDefault
          ? `<span class="badge badge-default">系统默认</span>`
          : "";
        const statusBadge = inst.available
          ? `<span class="badge badge-ok">就绪</span>`
          : `<span class="badge badge-warn">未就绪</span>`;
        const toggleLabel = inst.enabled ? "停用" : "启用";
        const setDefaultBtn =
          inst.available && !inst.isDefault
            ? `<button class="btn btn-sm" data-action="default-inst" data-id="${inst.id}">设为默认</button>`
            : "";
        const tryBtn = inst.available
          ? `<button class="btn btn-sm" data-action="try-inst" data-key="${esc(inst.instanceKey)}">试调</button>`
          : "";

        return `
          <tr>
            <td>
              <div class="item-title">${esc(inst.name)}${defaultBadge}</div>
              <div class="item-sub mono">${esc(inst.instanceKey)}</div>
            </td>
            <td>
              <div>${esc(inst.providerName)}</div>
              <div class="item-sub mono">${esc(inst.providerType)}</div>
            </td>
            <td class="mono">${esc(inst.modelId)}</td>
            <td>
              ${statusBadge}
              <div class="item-sub">${esc(inst.statusMessage)}</div>
            </td>
            <td>${esc(inst.description || "-")}</td>
            <td class="col-actions">
              ${tryBtn}
              ${setDefaultBtn}
              <button class="btn btn-sm" data-action="toggle-inst" data-id="${inst.id}">${toggleLabel}</button>
              <button class="btn btn-sm" data-action="edit-inst" data-id="${inst.id}">编辑</button>
              <button class="btn btn-sm btn-danger" data-action="del-inst" data-id="${inst.id}">删除</button>
            </td>
          </tr>
        `;
      })
      .join("");
  }

  function renderProviders() {
    const tbody = document.getElementById("providers-tbody");
    if (!providers.length) {
      tbody.innerHTML = `<tr><td colspan="7" class="muted-note">暂无通道配置</td></tr>`;
      return;
    }
    tbody.innerHTML = providers
      .map((p) => {
        const connInfo = p.httpProvider
          ? `<div class="mono">${esc(p.baseUrl || "-")}</div>
             <div class="item-sub">API Key: ${
               p.hasApiKey ? `<span class="mono">${esc(p.apiKeyMasked)}</span>` : "未配置"
             }</div>`
          : `<div class="mono">命令: ${esc(p.commandPath || "-")}</div>`;

        const paramInfo = `${p.timeoutSeconds}s` + (p.maxTokens ? ` / maxTokens=${p.maxTokens}` : "");
        const stateBadge = p.enabled
          ? `<span class="badge badge-ok">已启用</span>`
          : `<span class="badge badge-off">已停用</span>`;
        const toggleLabel = p.enabled ? "停用" : "启用";

        return `
          <tr>
            <td>
              <div class="item-title">${esc(p.name)}</div>
              <div class="item-sub mono">${esc(p.configKey)}</div>
            </td>
            <td class="mono">${esc(p.providerType)}</td>
            <td>${connInfo}</td>
            <td class="mono">${esc(paramInfo)}</td>
            <td>${stateBadge}</td>
            <td>${esc(p.description || "-")}</td>
            <td class="col-actions">
              <button class="btn btn-sm" data-action="edit-prov" data-id="${p.id}">配置</button>
              <button class="btn btn-sm" data-action="toggle-prov" data-id="${p.id}">${toggleLabel}</button>
              <button class="btn btn-sm btn-danger" data-action="del-prov" data-id="${p.id}">删除</button>
            </td>
          </tr>
        `;
      })
      .join("");
  }

  function renderCallSelector(selectedKey) {
    const select = document.getElementById("call-instance-select");
    const currentVal = selectedKey !== undefined ? selectedKey : select.value;
    const readyList = instances.filter((i) => i.available);

    const options = [`<option value="">(使用系统默认实例)</option>`];
    readyList.forEach((inst) => {
      const defMark = inst.isDefault ? " [默认]" : "";
      options.push(
        `<option value="${esc(inst.instanceKey)}">${esc(inst.name)} (${esc(inst.instanceKey)})${defMark}</option>`
      );
    });
    select.innerHTML = options.join("");
    if (currentVal && readyList.some((i) => i.instanceKey === currentVal)) {
      select.value = currentVal;
    }
  }

  function renderCallLogFilterInstances() {
    const select = document.getElementById("call-log-filter-instance");
    const currentVal = select.value;
    const options = [`<option value="">全部实例</option>`];
    instances.forEach((inst) => {
      options.push(`<option value="${esc(inst.instanceKey)}">${esc(inst.name)} (${esc(inst.instanceKey)})</option>`);
    });
    select.innerHTML = options.join("");
    if (currentVal && instances.some((i) => i.instanceKey === currentVal)) {
      select.value = currentVal;
    }
  }

  function renderCallLogDetailBody(detail) {
    const isOk = detail.status === "SUCCESS";
    const resultBlock = isOk
      ? `<div class="req-block req-block-spec">
           <div class="req-block-label">模型回复全文</div>
           <div class="req-block-text">${esc(detail.reply || "")}</div>
         </div>`
      : `<div class="req-block call-log-error">
           <div class="req-block-label">失败原因</div>
           <div class="req-block-text">${esc(detail.errorMessage || "未知错误")}</div>
         </div>`;

    return `
      <div class="req-block">
        <div class="req-block-label">完整 Prompt</div>
        <div class="req-block-text">${esc(detail.prompt || "")}</div>
      </div>
      ${resultBlock}
    `;
  }

  function renderCallLogs() {
    const listEl = document.getElementById("call-logs-list");
    if (!callLogs.length) {
      listEl.innerHTML = `<div class="muted-note">暂无模型调用记录</div>`;
    } else {
      listEl.innerHTML = callLogs
        .map((item) => {
          const isOk = item.status === "SUCCESS";
          const statusBadge = isOk
            ? `<span class="badge badge-ok">成功</span>`
            : `<span class="badge badge-danger">失败</span>`;
          const reqIdPart = item.requestId ? ` · reqId: ${esc(item.requestId)}` : "";
          const targetTitle = item.instanceKey || item.providerType || "未知通道";
          const modelPart = item.modelId ? ` / ${esc(item.modelId)}` : "";
          const lenMeta = isOk
            ? ` · Prompt ${item.promptLength ?? 0} 字 / 回复 ${item.replyLength ?? 0} 字`
            : ` · Prompt ${item.promptLength ?? 0} 字`;
          const previewPrompt = item.promptPreview ?? "";
          const errorSummaryBlock =
            !isOk && item.errorMessage
              ? `<div class="req-block call-log-error">
                   <div class="req-block-label">错误摘要</div>
                   <div class="req-block-text">${esc(item.errorMessage)}</div>
                 </div>`
              : "";
          const cached = callLogDetailsCache.get(item.id);
          const detailInner = cached
            ? renderCallLogDetailBody(cached)
            : `<div class="muted-note">正在加载全文详情...</div>`;

          return `
            <article class="req-card">
              <div class="req-card-header">
                <div>
                  <div class="req-title-row">
                    ${statusBadge}
                    <span class="req-code mono">#${item.id}</span>
                    <span class="req-title mono">${esc(targetTitle)}${modelPart}</span>
                  </div>
                  <div class="req-meta">通道：${esc(item.providerType || "-")} · 耗时：${item.durationMs} ms${lenMeta}${reqIdPart} · 时间：${esc(fmtTime(item.createdAt))}</div>
                </div>
              </div>
              <div class="req-block">
                <div class="req-block-label">Prompt 摘要</div>
                <div class="req-block-text">${esc(previewPrompt)}</div>
              </div>
              ${errorSummaryBlock}
              <details class="call-log-details" data-log-id="${item.id}">
                <summary>按需展开完整 Prompt 与${isOk ? "回复" : "错误"}详情</summary>
                <div class="call-log-detail-content">${detailInner}</div>
              </details>
            </article>
          `;
        })
        .join("");
    }
    renderPager({
      barId: "call-logs-pager",
      infoId: "call-logs-page-info",
      prevId: "btn-logs-prev",
      nextId: "btn-logs-next",
      offset: callLogOffset,
      pageSize: CALL_LOG_PAGE_SIZE,
      itemCount: callLogs.length,
      total: callLogTotal
    });
  }

  function syncProviderFormFields() {
    const type = document.getElementById("prov-type").value;
    const isHttp = HTTP_TYPES.has(type);
    document.getElementById("prov-http-fields").classList.toggle("hidden", !isHttp);
    document.getElementById("prov-cli-fields").classList.toggle("hidden", isHttp);

    const id = document.getElementById("prov-id").value;
    if (!id) {
      if (isHttp) {
        document.getElementById("prov-baseurl").value = DEFAULT_BASE_URLS[type] || "";
        document.getElementById("prov-maxtokens").value = type === "anthropic" ? "4096" : "";
        document.getElementById("prov-timeout").value = "120";
      } else {
        document.getElementById("prov-cmd").value = DEFAULT_COMMANDS[type] || "";
        document.getElementById("prov-timeout").value = "180";
      }
    } else if (isHttp && !document.getElementById("prov-baseurl").value) {
      document.getElementById("prov-baseurl").value = DEFAULT_BASE_URLS[type] || "";
    } else if (!isHttp && !document.getElementById("prov-cmd").value) {
      document.getElementById("prov-cmd").value = DEFAULT_COMMANDS[type] || "";
    }
  }

  function openProviderModal(provider) {
    document.getElementById("provider-form").reset();
    document.getElementById("prov-id").value = provider ? provider.id : "";
    document.getElementById("provider-modal-title").textContent = provider
      ? "编辑调用通道"
      : "新增调用通道";

    if (provider) {
      document.getElementById("prov-key").value = provider.configKey;
      document.getElementById("prov-name").value = provider.name;
      document.getElementById("prov-type").value = provider.providerType;
      document.getElementById("prov-timeout").value = provider.timeoutSeconds;
      document.getElementById("prov-baseurl").value = provider.baseUrl || "";
      document.getElementById("prov-apikey").value = "";
      document.getElementById("prov-apikey").placeholder = provider.hasApiKey
        ? `已保存 (${provider.apiKeyMasked})，留空保持不变`
        : "填入 API Key";
      document.getElementById("prov-clear-key-wrap").classList.toggle("hidden", !provider.hasApiKey);
      document.getElementById("prov-clear-key").checked = false;
      document.getElementById("prov-maxtokens").value = provider.maxTokens || "";
      document.getElementById("prov-cmd").value = provider.commandPath || "";
      document.getElementById("prov-desc").value = provider.description || "";
      document.getElementById("prov-enabled").checked = provider.enabled;
    } else {
      document.getElementById("prov-apikey").placeholder = "填入 API Key";
      document.getElementById("prov-clear-key-wrap").classList.add("hidden");
      document.getElementById("prov-enabled").checked = true;
    }

    syncProviderFormFields();
    document.getElementById("provider-modal").classList.remove("hidden");
  }

  function openInstanceModal(instance) {
    if (!providers.length) {
      showAlert("请先创建至少一个调用通道");
      return;
    }
    document.getElementById("instance-form").reset();
    document.getElementById("inst-id").value = instance ? instance.id : "";
    document.getElementById("instance-modal-title").textContent = instance
      ? "编辑模型调用实例"
      : "新增模型调用实例";

    const provSelect = document.getElementById("inst-provider");
    provSelect.innerHTML = providers
      .map(
        (p) =>
          `<option value="${p.id}">${esc(p.name)} (${esc(p.providerType)}${p.enabled ? "" : " · 未启用"})</option>`
      )
      .join("");

    if (instance) {
      document.getElementById("inst-key").value = instance.instanceKey;
      document.getElementById("inst-name").value = instance.name;
      provSelect.value = String(instance.providerConfigId);
      document.getElementById("inst-model").value = instance.modelId;
      document.getElementById("inst-desc").value = instance.description || "";
      document.getElementById("inst-enabled").checked = instance.enabled;
      document.getElementById("inst-default").checked = instance.isDefault;
    } else {
      document.getElementById("inst-enabled").checked = true;
      document.getElementById("inst-default").checked = false;
    }

    document.getElementById("instance-modal").classList.remove("hidden");
  }

  document.querySelectorAll(".tab-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      requestSwitchTab(btn.getAttribute("data-tab"));
    });
  });

  document.querySelectorAll("#tab-ai-models .subtab-btn").forEach((btn) => {
    btn.addEventListener("click", () => switchAiSubtab(btn.getAttribute("data-subtab")));
  });

  document.getElementById("btn-refresh").addEventListener("click", loadAll);
  document.getElementById("btn-search-req").addEventListener("click", () => {
    showAlert("");
    loadRequirements(true).catch((err) => showAlert("查询需求失败：" + err.message));
  });
  document.getElementById("req-filter-status").addEventListener("change", () => {
    showAlert("");
    loadRequirements(true).catch((err) => showAlert("查询需求失败：" + err.message));
  });
  document.getElementById("req-filter-keyword").addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      loadRequirements(true).catch((err) => showAlert("查询需求失败：" + err.message));
    }
  });
  document.getElementById("btn-req-prev").addEventListener("click", () => {
    reqOffset = Math.max(0, reqOffset - REQ_PAGE_SIZE);
    loadRequirements(false).catch((err) => showAlert("翻页失败：" + err.message));
  });
  document.getElementById("btn-req-next").addEventListener("click", () => {
    reqOffset += REQ_PAGE_SIZE;
    loadRequirements(false).catch((err) => showAlert("翻页失败：" + err.message));
  });
  document.getElementById("btn-new-req").addEventListener("click", () => openRequirementModal(null));

  document.getElementById("chk-only-available").addEventListener("change", () => {
    loadModels().catch((err) => showAlert("加载实例失败：" + err.message));
  });
  document.getElementById("btn-new-provider").addEventListener("click", () => openProviderModal(null));
  document.getElementById("btn-new-instance").addEventListener("click", () => openInstanceModal(null));
  document.getElementById("call-log-filter-status").addEventListener("change", () => {
    showAlert("");
    loadCallLogs(true).catch((err) => showAlert("加载调用记录失败：" + err.message));
  });
  document.getElementById("call-log-filter-instance").addEventListener("change", () => {
    showAlert("");
    loadCallLogs(true).catch((err) => showAlert("加载调用记录失败：" + err.message));
  });
  document.getElementById("btn-refresh-call-logs").addEventListener("click", () => {
    showAlert("");
    loadCallLogs(false).catch((err) => showAlert("加载调用记录失败：" + err.message));
  });
  document.getElementById("btn-logs-prev").addEventListener("click", () => {
    callLogOffset = Math.max(0, callLogOffset - CALL_LOG_PAGE_SIZE);
    loadCallLogs(false).catch((err) => showAlert("翻页失败：" + err.message));
  });
  document.getElementById("btn-logs-next").addEventListener("click", () => {
    callLogOffset += CALL_LOG_PAGE_SIZE;
    loadCallLogs(false).catch((err) => showAlert("翻页失败：" + err.message));
  });
  document.getElementById("call-logs-list").addEventListener(
    "toggle",
    async (e) => {
      const detailsEl = e.target;
      if (!detailsEl || detailsEl.tagName !== "DETAILS" || !detailsEl.open) {
        return;
      }
      const logId = Number(detailsEl.getAttribute("data-log-id"));
      if (!logId || callLogDetailsCache.has(logId)) {
        return;
      }
      const container = detailsEl.querySelector(".call-log-detail-content");
      if (container) {
        container.innerHTML = `<div class="muted-note">正在按需加载全文详情...</div>`;
      }
      try {
        const detail = await apiFetch(`/api/ai/call-logs/${logId}`);
        callLogDetailsCache.set(logId, detail);
        if (container) {
          container.innerHTML = renderCallLogDetailBody(detail);
        }
      } catch (err) {
        if (container) {
          container.innerHTML = `<div class="req-block call-log-error"><div class="req-block-text">加载详情失败：${esc(err.message)}</div></div>`;
        }
      }
    },
    true
  );
  document.getElementById("prov-type").addEventListener("change", syncProviderFormFields);

  document.querySelectorAll("[data-close]").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.getElementById(btn.getAttribute("data-close")).classList.add("hidden");
    });
  });

  document.getElementById("requirement-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    showAlert("");
    const id = document.getElementById("req-id").value;
    const titleVal = document.getElementById("req-title").value.trim();
    const payload = {
      title: titleVal || null,
      rawDescription: document.getElementById("req-raw").value,
      clarifiedSpec: document.getElementById("req-spec").value,
      status: document.getElementById("req-status").value,
      deliveryNote: document.getElementById("req-delivery").value
    };
    try {
      if (id) {
        await apiFetch(`/api/requirements/${id}`, { method: "PUT", body: JSON.stringify(payload) });
        await loadRequirements(false);
      } else {
        payload.source = "WEB_UI";
        await apiFetch("/api/requirements", { method: "POST", body: JSON.stringify(payload) });
        await loadRequirements(true);
      }
      document.getElementById("requirement-modal").classList.add("hidden");
    } catch (err) {
      showAlert("保存需求失败：" + err.message);
    }
  });

  document.getElementById("requirements-list").addEventListener("click", async (e) => {
    const btn = e.target.closest("button[data-req-action]");
    if (!btn) return;
    const action = btn.getAttribute("data-req-action");
    const id = Number(btn.getAttribute("data-id"));
    showAlert("");
    try {
      if (action === "edit") {
        const req = requirements.find((r) => r.id === id);
        if (req) openRequirementModal(req);
      } else if (action === "del") {
        if (!window.confirm("确认删除该需求记录？")) return;
        await apiFetch(`/api/requirements/${id}`, { method: "DELETE" });
        await loadRequirements(false);
      }
    } catch (err) {
      showAlert("操作失败：" + err.message);
    }
  });

  document.getElementById("provider-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    showAlert("");
    const id = document.getElementById("prov-id").value;
    const maxTokensVal = document.getElementById("prov-maxtokens").value;
    const payload = {
      configKey: document.getElementById("prov-key").value.trim(),
      name: document.getElementById("prov-name").value.trim(),
      providerType: document.getElementById("prov-type").value,
      timeoutSeconds: Number(document.getElementById("prov-timeout").value),
      baseUrl: document.getElementById("prov-baseurl").value.trim(),
      apiKey: document.getElementById("prov-apikey").value,
      clearApiKey: document.getElementById("prov-clear-key").checked,
      maxTokens: maxTokensVal ? Number(maxTokensVal) : null,
      commandPath: document.getElementById("prov-cmd").value.trim(),
      description: document.getElementById("prov-desc").value.trim(),
      enabled: document.getElementById("prov-enabled").checked
    };
    try {
      if (id) {
        await apiFetch(`/api/ai/providers/${id}`, { method: "PUT", body: JSON.stringify(payload) });
      } else {
        await apiFetch("/api/ai/providers", { method: "POST", body: JSON.stringify(payload) });
      }
      document.getElementById("provider-modal").classList.add("hidden");
      await loadModels();
    } catch (err) {
      showAlert("保存通道失败：" + err.message);
    }
  });

  document.getElementById("instance-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    showAlert("");
    const id = document.getElementById("inst-id").value;
    const payload = {
      instanceKey: document.getElementById("inst-key").value.trim(),
      name: document.getElementById("inst-name").value.trim(),
      providerConfigId: Number(document.getElementById("inst-provider").value),
      modelId: document.getElementById("inst-model").value.trim(),
      description: document.getElementById("inst-desc").value.trim(),
      enabled: document.getElementById("inst-enabled").checked,
      isDefault: document.getElementById("inst-default").checked
    };
    try {
      if (id) {
        await apiFetch(`/api/ai/instances/${id}`, { method: "PUT", body: JSON.stringify(payload) });
      } else {
        await apiFetch("/api/ai/instances", { method: "POST", body: JSON.stringify(payload) });
      }
      document.getElementById("instance-modal").classList.add("hidden");
      await loadModels();
    } catch (err) {
      showAlert("保存实例失败：" + err.message);
    }
  });

  document.getElementById("instances-tbody").addEventListener("click", async (e) => {
    const btn = e.target.closest("button[data-action]");
    if (!btn) return;
    const action = btn.getAttribute("data-action");
    const id = Number(btn.getAttribute("data-id"));
    showAlert("");
    try {
      if (action === "try-inst") {
        const key = btn.getAttribute("data-key");
        renderCallSelector(key);
        switchAiSubtab("playground");
        document.getElementById("call-prompt").focus();
      } else if (action === "default-inst") {
        await apiFetch(`/api/ai/instances/${id}/default`, { method: "POST" });
        await loadModels();
      } else if (action === "toggle-inst") {
        const inst = instances.find((i) => i.id === id);
        if (!inst) return;
        await apiFetch(`/api/ai/instances/${id}`, {
          method: "PUT",
          body: JSON.stringify({ enabled: !inst.enabled })
        });
        await loadModels();
      } else if (action === "edit-inst") {
        const inst = instances.find((i) => i.id === id);
        if (inst) openInstanceModal(inst);
      } else if (action === "del-inst") {
        if (!window.confirm("确认删除该模型实例？")) return;
        await apiFetch(`/api/ai/instances/${id}`, { method: "DELETE" });
        await loadModels();
      }
    } catch (err) {
      showAlert("操作失败：" + err.message);
    }
  });

  document.getElementById("providers-tbody").addEventListener("click", async (e) => {
    const btn = e.target.closest("button[data-action]");
    if (!btn) return;
    const action = btn.getAttribute("data-action");
    const id = Number(btn.getAttribute("data-id"));
    showAlert("");
    try {
      if (action === "edit-prov") {
        const prov = providers.find((p) => p.id === id);
        if (prov) openProviderModal(prov);
      } else if (action === "toggle-prov") {
        const prov = providers.find((p) => p.id === id);
        if (!prov) return;
        await apiFetch(`/api/ai/providers/${id}`, {
          method: "PUT",
          body: JSON.stringify({ enabled: !prov.enabled })
        });
        await loadModels();
      } else if (action === "del-prov") {
        if (!window.confirm("确认删除该调用通道？")) return;
        await apiFetch(`/api/ai/providers/${id}`, { method: "DELETE" });
        await loadModels();
      }
    } catch (err) {
      showAlert("操作失败：" + err.message);
    }
  });

  document.getElementById("call-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const prompt = document.getElementById("call-prompt").value.trim();
    if (!prompt) {
      showAlert("请输入测试 Prompt");
      return;
    }
    showAlert("");
    const sendBtn = document.getElementById("btn-send-call");
    const statusEl = document.getElementById("call-status");
    const resultBox = document.getElementById("call-result-box");
    const metaEl = document.getElementById("call-result-meta");
    const textEl = document.getElementById("call-result-text");

    sendBtn.disabled = true;
    statusEl.textContent = "调用中，请稍候...";
    resultBox.classList.add("hidden");

    try {
      const instanceKey = document.getElementById("call-instance-select").value;
      const body = instanceKey ? { instanceKey, prompt } : { prompt };
      const res = await apiFetch("/api/ai/call", {
        method: "POST",
        body: JSON.stringify(body)
      });
      metaEl.textContent = `实例: ${res.instanceKey || "-"} | 通道: ${res.provider} | 实际模型: ${res.model} | 耗时: ${res.durationMs} ms`;
      textEl.textContent = res.reply;
      resultBox.classList.remove("hidden");
      statusEl.textContent = "调用成功";
    } catch (err) {
      statusEl.textContent = "";
      showAlert("调用失败：" + err.message);
    } finally {
      sendBtn.disabled = false;
      loadCallLogs(true).catch(() => {});
    }
  });

  const initialHash = window.location.hash.replace(/^#/, "");
  if (initialHash === "models" || initialHash === "ai-models") {
    switchTab("ai-models", "providers");
  } else if (initialHash.startsWith("ai-models/")) {
    switchTab("ai-models", initialHash.slice("ai-models/".length));
  } else if (initialHash === "concepts") {
    switchTab("concepts", "types", false);
  } else if (initialHash.startsWith("concepts/")) {
    const sub = initialHash.slice("concepts/".length);
    switchTab("concepts", sub === "designs" ? "designs" : "types", false);
  } else if (initialHash === "type-library") {
    switchTab("concepts", "types", false);
  } else if (initialHash.startsWith("type-library/")) {
    const sub = initialHash.slice("type-library/".length);
    switchTab("concepts", sub === "designs" ? "designs" : "types", false);
  } else if (initialHash === "executions" || initialHash.startsWith("executions/")) {
    switchTab("executions", undefined, false);
  } else if (initialHash === "progress" || initialHash === "progress/") {
    switchTab("progress", "overview", false);
  } else if (initialHash.startsWith("progress/")) {
    const rawStep = initialHash.slice("progress/".length);
    let decodedStep = rawStep;
    try {
      decodedStep = decodeURIComponent(rawStep);
    } catch (_) {
      decodedStep = rawStep;
    }
    switchTab("progress", decodedStep || "overview", false);
  } else if (initialHash === "legacy-concepts") {
    switchTab("legacy-concepts", "list", false);
  } else if (initialHash.startsWith("legacy-concepts/")) {
    const sub = initialHash.slice("legacy-concepts/".length);
    switchTab("legacy-concepts", sub === "tree" ? "tree" : "list", false);
  } else if (initialHash === "workbench" || initialHash.startsWith("workbench/")) {
    switchTab("workbench", undefined, false);
  } else if (initialHash === "requirements") {
    switchTab("requirements", undefined, false);
  } else {
    switchTab("requirements");
  }
  loadAll();

  window.BatonApp = {
    switchTab,
    requestSwitchTab
  };
})();
