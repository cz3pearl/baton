(function () {
  const API_BASE = window.location.protocol.startsWith("http")
    ? ""
    : "http://localhost:8080";

  const PAGE_SIZE = 25;

  let initialized = false;
  let treeRoot = null;
  let casesDirectory = "";
  let selectedNodeId = null;
  let caseStatusFilter = "ALL";
  let caseOffset = 0;
  let currentCasesPage = null;

  // Map<capName, { value: string, note: string }>
  const trialInputsByCap = new Map();
  // Map<capName, TryResponse>
  const trialResultByCap = new Map();
  // Set<caseId> for passed cases whose detail row is manually expanded
  const expandedPassedCases = new Set();
  // Most recent batch regression summary
  let lastBatchSummary = null;
  // Monotonically increasing navigation sequence to discard stale async responses
  let workbenchNavSeq = 0;
  // B6 capability origins from GET /api/progress/capabilities (fault-isolated)
  let capOriginsByCap = new Map();
  let capOriginsLoadError = false;
  // Highlighted target case ID in #wb-cases-tbody (from B5 "去试" or "带入试验")
  let highlightedCaseId = null;

  function esc(val) {
    return String(val ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function showGlobalAlert(msg) {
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

  function showRepoError(msg) {
    const errEl = document.getElementById("wb-repo-error");
    const layoutEl = document.getElementById("wb-main-layout");
    if (!errEl || !layoutEl) return;
    if (!msg) {
      errEl.classList.add("hidden");
      errEl.textContent = "";
      layoutEl.classList.remove("hidden");
      return;
    }
    errEl.textContent = "验证台加载或读取用例失败：" + msg;
    errEl.classList.remove("hidden");
    layoutEl.classList.add("hidden");
    showGlobalAlert("验证台用例读取失败：" + msg);
  }

  async function apiRequest(path, options = {}) {
    const headers = Object.assign({ "Content-Type": "application/json" }, options.headers || {});
    const resp = await fetch(API_BASE + path, Object.assign({}, options, { headers }));
    const text = await resp.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch (_) {
      data = { error: text };
    }
    if (!resp.ok) {
      const detail = (data && data.error) ? data.error : `${options.method || "GET"} ${path} -> HTTP ${resp.status}`;
      const err = new Error(detail);
      err.status = resp.status;
      throw err;
    }
    return data;
  }

  async function fetchCapabilityOrigins() {
    try {
      const resp = await fetch(API_BASE + "/api/progress/capabilities", {
        headers: { "Content-Type": "application/json" }
      });
      if (!resp.ok) {
        return { ok: false, map: new Map() };
      }
      const text = await resp.text();
      const data = text ? JSON.parse(text) : null;
      if (!data || !Array.isArray(data.capabilities)) {
        return { ok: false, map: new Map() };
      }
      const map = new Map();
      for (const item of data.capabilities) {
        if (item && item.name) {
          map.set(item.name, Array.isArray(item.origins) ? item.origins : []);
        }
      }
      return { ok: true, map };
    } catch (_) {
      return { ok: false, map: new Map() };
    }
  }

  function findNodeMeta(nodeId) {
    if (!treeRoot) return null;
    if (nodeId === "root") {
      return { kind: "ROOT", node: treeRoot, layer: null };
    }
    for (const layer of treeRoot.layers || []) {
      if (layer.nodeId === nodeId) {
        return { kind: "LAYER", node: layer, layer };
      }
      for (const cap of layer.capabilities || []) {
        if (cap.nodeId === nodeId) {
          return { kind: "CAPABILITY", node: cap, layer };
        }
      }
    }
    return null;
  }

  function findCapabilityByName(capName) {
    if (!treeRoot) return null;
    for (const layer of treeRoot.layers || []) {
      for (const cap of layer.capabilities || []) {
        if (cap.name === capName) {
          return cap;
        }
      }
    }
    return null;
  }

  function firstCapabilityNodeId() {
    if (!treeRoot || !treeRoot.layers || !treeRoot.layers.length) {
      return "root";
    }
    const firstLayer = treeRoot.layers[0];
    if (firstLayer.capabilities && firstLayer.capabilities.length) {
      return firstLayer.capabilities[0].nodeId;
    }
    return "root";
  }

  function formatTreeCountBadge(node) {
    if (node.executedCases === 0) {
      return `<span class="badge badge-off">未运行 · ${node.totalCases}</span>`;
    }
    if (node.failedCases > 0) {
      return `<span class="badge badge-danger">通过 ${node.passedCases}/${node.totalCases} · 失败 ${node.failedCases}</span>`;
    }
    if (node.passedCases === node.totalCases) {
      return `<span class="badge badge-ok">通过 ${node.passedCases}/${node.totalCases}</span>`;
    }
    return `<span class="badge badge-info">通过 ${node.passedCases}/${node.totalCases}</span>`;
  }

  function renderTree() {
    const dirNote = document.getElementById("wb-cases-dir-note");
    if (dirNote) {
      dirNote.textContent = casesDirectory ? `用例目录：${casesDirectory}` : "";
    }
    const container = document.getElementById("wb-tree-container");
    if (!container || !treeRoot) return;

    const rootActive = selectedNodeId === "root" ? " active" : "";
    const parts = [
      `<button type="button" class="wb-tree-node wb-tree-root${rootActive}" data-action="select-node" data-key="root">
         <span class="wb-tree-label">${esc(treeRoot.title)}</span>
         ${formatTreeCountBadge(treeRoot)}
       </button>`
    ];

    for (const layer of treeRoot.layers || []) {
      const layerActive = selectedNodeId === layer.nodeId ? " active" : "";
      parts.push(
        `<div class="wb-tree-layer-group">
           <button type="button" class="wb-tree-node wb-tree-layer${layerActive}" data-action="select-node" data-key="${esc(layer.nodeId)}">
             <span class="wb-tree-label">${esc(layer.title)}</span>
             ${formatTreeCountBadge(layer)}
           </button>
           <div class="wb-tree-caps">`
      );
      for (const cap of layer.capabilities || []) {
        const capActive = selectedNodeId === cap.nodeId ? " active" : "";
        parts.push(
          `<button type="button" class="wb-tree-node wb-tree-cap${capActive}" data-action="select-node" data-key="${esc(cap.nodeId)}">
             <span class="wb-tree-cap-text">
               <span class="wb-tree-cap-title">${esc(cap.title)}</span>
               <span class="wb-tree-cap-code mono">${esc(cap.name)}</span>
             </span>
             ${formatTreeCountBadge(cap)}
           </button>`
        );
      }
      parts.push(`</div></div>`);
    }

    container.innerHTML = parts.join("");
  }

  function renderNodeSummary() {
    const meta = findNodeMeta(selectedNodeId);
    if (!meta) return;
    const node = meta.node;

    const titleEl = document.getElementById("wb-node-title");
    const badgeIdEl = document.getElementById("wb-node-badge-id");
    const metaEl = document.getElementById("wb-node-meta");
    const statsEl = document.getElementById("wb-node-stats");
    const bannerEl = document.getElementById("wb-batch-banner");

    if (meta.kind === "CAPABILITY") {
      titleEl.textContent = node.title;
      badgeIdEl.textContent = node.name;
      const groupsText = (node.caseGroups || []).join("、");
      const rtText = node.hasRoundtrip ? "含正例往返检查" : "无往返检查";
      metaEl.innerHTML =
        `<span>层级：<strong>${esc(meta.layer.title)}</strong></span>` +
        ` · <span>输入格式：<strong>${esc(node.inputFormat)}</strong></span>` +
        ` · <span>关联用例组：<code class="mono">${esc(groupsText)}</code></span>` +
        ` · <span>${esc(rtText)}</span>` +
        `<div class="wb-output-desc">输出说明：${esc(node.outputDescription)}</div>`;
    } else if (meta.kind === "LAYER") {
      titleEl.textContent = node.title;
      badgeIdEl.textContent = node.nodeId;
      metaEl.textContent = `本层已注册 ${(node.capabilities || []).length} 个能力；点击右侧按钮可一次运行本层全部用例。`;
    } else {
      titleEl.textContent = node.title;
      badgeIdEl.textContent = "root";
      metaEl.textContent = `当前共激活 ${(node.layers || []).length} 个层级；点击右侧按钮或左栏顶部“全部运行”可回归全部已注册用例组。`;
    }

    const unrun = Math.max(0, node.totalCases - node.executedCases);
    const passCls = node.failedCases > 0
      ? "badge-danger"
      : (node.executedCases > 0 && node.passedCases === node.totalCases ? "badge-ok" : "badge-info");
    statsEl.innerHTML =
      `<span class="badge ${passCls}" id="wb-node-stats-badge">` +
      `共 ${node.totalCases} 个用例 · ${node.passedCases} 个通过 · ${node.failedCases} 个失败` +
      (unrun > 0 ? ` · ${unrun} 个未运行` : "") +
      `</span>`;

    const originsEl = document.getElementById("wb-cap-origins");
    if (originsEl) {
      if (meta.kind !== "CAPABILITY") {
        originsEl.classList.add("hidden");
        originsEl.innerHTML = "";
      } else {
        originsEl.classList.remove("hidden");
        if (capOriginsLoadError) {
          originsEl.innerHTML =
            `<span class="wb-cap-origins-label">构建进度归属：</span>` +
            `<span id="wb-cap-origins-error" class="badge badge-danger">构建进度数据有误</span>`;
        } else {
          const origins = capOriginsByCap.get(node.name) || [];
          if (origins.length === 0) {
            originsEl.innerHTML =
              `<span class="wb-cap-origins-label">构建进度归属：</span>` +
              `<span class="muted-note">暂无归属记录</span>`;
          } else {
            const btnsHtml = origins
              .map(
                (orig) =>
                  `<button type="button" class="btn btn-sm wb-origin-btn" ` +
                  `data-action="jump-progress-step" ` +
                  `data-key="${esc(orig.step)}:${esc(orig.feature_id)}" ` +
                  `data-step="${esc(orig.step)}">` +
                  `来自 ${esc(orig.step)} · ${esc(orig.feature_id)} ${esc(orig.feature_title)}` +
                  `</button>`
              )
              .join("");
            originsEl.innerHTML =
              `<span class="wb-cap-origins-label">构建进度归属：</span>` +
              `<div class="wb-cap-origins-list">${btnsHtml}</div>`;
          }
        }
      }
    }

    if (lastBatchSummary && lastBatchSummary.nodeId === selectedNodeId) {
      const ok = lastBatchSummary.failedCases === 0;
      bannerEl.className = "wb-batch-banner " + (ok ? "wb-batch-ok" : "wb-batch-fail");
      bannerEl.textContent =
        `本节点回归完成（${lastBatchSummary.title}）：共 ${lastBatchSummary.totalCases} 个用例，` +
        `${lastBatchSummary.passedCases} 个通过、${lastBatchSummary.failedCases} 个失败。`;
    } else {
      bannerEl.className = "wb-batch-banner hidden";
      bannerEl.textContent = "";
    }
  }

  function formatTraceJson(node) {
    if (node === null || node === undefined) return "";
    if (typeof node === "string") return node;
    try {
      return JSON.stringify(node, null, 2);
    } catch (_) {
      return String(node);
    }
  }

  function renderTraceTree(traceNode, depth = 0) {
    if (!traceNode) return "";
    const children = traceNode.children || [];
    const hasErr = Boolean(traceNode.exception);
    const hasCapErr = !hasErr && traceNode.output && Object.prototype.hasOwnProperty.call(traceNode.output, "error");
    const statusBadge = hasErr
      ? `<span class="badge badge-danger">运行异常</span>`
      : hasCapErr
        ? `<span class="badge badge-warn">错误码 ${esc(traceNode.output.error)}</span>`
        : `<span class="badge badge-ok">返回 ok</span>`;
    const subNote = children.length > 0
      ? `调用下层 ${children.length} 次`
      : "无下层调用";
    const openAttr = depth <= 1 ? " open" : "";

    const inputText = formatTraceJson(traceNode.input);
    const outputBlock = hasErr
      ? `<div class="wb-trace-io-col">
           <div class="wb-block-title wb-text-danger">抛出异常</div>
           <pre class="wb-code-pre wb-pre-error">${esc(traceNode.exception)}</pre>
         </div>`
      : `<div class="wb-trace-io-col">
           <div class="wb-block-title">输出</div>
           <pre class="wb-code-pre">${esc(formatTraceJson(traceNode.output))}</pre>
         </div>`;

    const childrenHtml = children.length > 0
      ? `<div class="wb-trace-children">
           ${children.map((ch) => renderTraceTree(ch, depth + 1)).join("")}
         </div>`
      : "";

    return `
      <details class="wb-trace-details"${openAttr}>
        <summary class="wb-trace-summary">
          <span class="mono wb-trace-cap">${esc(traceNode.capability)}</span>
          ${statusBadge}
          <span class="muted-note">${esc(subNote)}</span>
        </summary>
        <div class="wb-trace-body">
          <div class="wb-trace-io-grid">
            <div class="wb-trace-io-col">
              <div class="wb-block-title">输入</div>
              <pre class="wb-code-pre">${esc(inputText)}</pre>
            </div>
            ${outputBlock}
          </div>
          ${childrenHtml}
        </div>
      </details>
    `;
  }

  function ensureTrialDraft(cap) {
    if (!trialInputsByCap.has(cap.name)) {
      trialInputsByCap.set(cap.name, {
        value: cap.sampleInput || "",
        note: "默认示例输入"
      });
    }
    return trialInputsByCap.get(cap.name);
  }

  function syncTrialSampleButtonState(cap) {
    const sampleBtn = document.getElementById("btn-wb-trial-sample");
    if (!sampleBtn || !cap) return;
    const draft = ensureTrialDraft(cap);
    const isSample = draft.value === (cap.sampleInput || "") && draft.note === "默认示例输入";
    const hasResult = trialResultByCap.has(cap.name);
    sampleBtn.disabled = isSample && !hasResult;
  }

  function renderTrialPanel() {
    const panel = document.getElementById("wb-trial-panel");
    const meta = findNodeMeta(selectedNodeId);
    if (!panel || !meta || meta.kind !== "CAPABILITY") {
      if (panel) panel.classList.add("hidden");
      return;
    }
    panel.classList.remove("hidden");
    const cap = meta.node;
    const draft = ensureTrialDraft(cap);
    const isJson = cap.inputFormat === "JSON";

    document.getElementById("wb-trial-text-wrap").classList.toggle("hidden", isJson);
    document.getElementById("wb-trial-json-wrap").classList.toggle("hidden", !isJson);

    const textInput = document.getElementById("wb-trial-text-input");
    const jsonInput = document.getElementById("wb-trial-json-input");
    if (isJson) {
      jsonInput.value = draft.value;
    } else {
      textInput.value = draft.value;
    }

    document.getElementById("wb-trial-source-note").textContent = draft.note || "手动输入";
    syncTrialSampleButtonState(cap);
    renderTrialResult(cap);
  }

  function renderDiagnosticsBlock(diagnostics) {
    if (!diagnostics) return "";
    const errors = Array.isArray(diagnostics.errors) ? diagnostics.errors : [];
    const hasErrors = errors.length > 0;
    const summaryBadge = hasErrors
      ? `<span class="badge badge-danger">发现 ${errors.length} 条报错</span>`
      : `<span class="badge badge-ok">检查通过 · 0 条报错</span>`;
    const hintHtml = hasErrors
      ? `<span class="muted-note">点击任一报错项，可在下方输入 JSON 树视图中展开并高亮对应字段、参数或校验</span>`
      : `<span class="muted-note">全部静态规则检查通过</span>`;

    const listHtml = hasErrors
      ? `<div class="wb-diag-error-list" id="wb-diag-error-list">
           ${errors
             .map(
               (err, idx) => `
             <button
               type="button"
               class="wb-diag-error-btn"
               data-action="locate-diag"
               data-id="diag-${idx}"
               data-diag-idx="${idx}"
               data-diag-rule="${esc(err.rule)}"
               data-diag-at="${esc(err.at)}"
               data-target-path="${esc(err.targetPath || "")}"
             >
               <span class="wb-diag-error-main">
                 <span class="badge badge-danger mono wb-diag-rule">${esc(err.rule)}</span>
                 <span class="mono wb-diag-at">${esc(err.at)}</span>
               </span>
               <span class="wb-diag-jump muted-note">定位到输入树 →</span>
             </button>`
             )
             .join("")}
         </div>
         <div id="wb-diag-locate-status" class="wb-diag-locate-status hidden mono"></div>`
      : "";

    const inputTreeMaxOpen = hasErrors ? 2 : 3;
    const inputTreeHtml =
      diagnostics.inputTree !== null && diagnostics.inputTree !== undefined
        ? `<div class="wb-json-tree-wrap wb-input-json-tree-wrap">
             <div class="wb-json-tree-header">
               <div class="wb-block-title">输入 JSON 树视图（点击上方报错项自动展开并高亮对应位置）</div>
               <div class="wb-json-tree-actions">
                 <button type="button" id="btn-wb-input-tree-expand-all" class="btn btn-sm">全部展开</button>
                 <button type="button" id="btn-wb-input-tree-collapse-all" class="btn btn-sm">全部折叠</button>
               </div>
             </div>
             <div id="wb-input-json-tree-root" class="wb-json-tree-box mono">${renderJsonTreeRoot(
               diagnostics.inputTree,
               inputTreeMaxOpen,
               ""
             )}</div>
           </div>`
        : "";

    return `
      <div class="wb-diag-box">
        <div class="wb-result-header">
          <span class="wb-block-title wb-diag-title">报错清单</span>
          ${summaryBadge}
          ${hintHtml}
        </div>
        ${listHtml}
        ${inputTreeHtml}
      </div>
    `;
  }

  function renderTrialResult(cap) {
    const box = document.getElementById("wb-trial-result-box");
    if (!box) return;
    const res = trialResultByCap.get(cap.name);
    if (!res) {
      box.classList.add("hidden");
      box.innerHTML = "";
      return;
    }
    box.classList.remove("hidden");

    if (res.outcome === "INVALID_INPUT") {
      box.innerHTML = `
        <div class="wb-invalid-input-box">
          <div class="wb-result-header">
            <span class="badge badge-warn">输入本身不合法</span>
            <span class="muted-note">试验输入未通过协议/JSON 解析，尚未产生能力错误码</span>
          </div>
          <div class="wb-invalid-input-msg mono">${esc(res.inputError || "输入格式不合法")}</div>
        </div>
      `;
      return;
    }

    if (res.outcome === "RUNTIME_ERROR") {
      const traceHtml = res.trace
        ? `<div class="wb-trace-wrap"><div class="wb-block-title">调用链</div>${renderTraceTree(res.trace)}</div>`
        : "";
      box.innerHTML = `
        <div class="wb-runtime-err-box">
          <div class="wb-result-header">
            <span class="badge badge-danger">运行异常</span>
          </div>
          <pre class="wb-code-pre wb-pre-error">${esc(res.runtimeError || "未知运行异常")}</pre>
          ${traceHtml}
        </div>
      `;
      return;
    }

    const isOk = res.outcome === "OK";
    const headerBadge = isOk
      ? `<span class="badge badge-ok">能力返回 ok</span>`
      : `<span class="badge badge-danger">能力错误码：${esc(res.errorCode)}</span>`;

    const diagnosticsHtml = isOk && res.diagnostics ? renderDiagnosticsBlock(res.diagnostics) : "";

    let roundtripHtml = "";
    if (isOk && res.roundtrip) {
      const rtBadge = res.roundtrip.matched
        ? `<span class="badge badge-ok">与输入逐字一致</span>`
        : `<span class="badge badge-danger">与输入不一致</span>`;
      roundtripHtml = `
        <div class="wb-roundtrip-box">
          <div class="wb-result-header">
            <span class="wb-block-title">往返重新生成字符串</span>
            ${rtBadge}
          </div>
          <pre class="wb-code-pre">${esc(res.roundtrip.regeneratedText)}</pre>
        </div>
      `;
    }

    const traceHtml = res.trace
      ? `<div class="wb-trace-wrap">
           <div class="wb-block-title">调用链（可逐层展开查看输入与输出）</div>
           ${renderTraceTree(res.trace)}
         </div>`
      : "";

    const jsonTreeHtml = res.output !== null && res.output !== undefined
      ? `<div class="wb-json-tree-wrap">
           <div class="wb-json-tree-header">
             <div class="wb-block-title">结果树视图（可折叠，默认展开前 3 层）</div>
             <div class="wb-json-tree-actions">
               <button type="button" id="btn-wb-tree-expand-all" class="btn btn-sm">全部展开</button>
               <button type="button" id="btn-wb-tree-collapse-all" class="btn btn-sm">全部折叠</button>
             </div>
           </div>
           <div id="wb-json-tree-root" class="wb-json-tree-box mono">${renderJsonTreeRoot(res.output, 3, "")}</div>
         </div>`
      : "";

    box.innerHTML = `
      <div class="wb-exec-result-box">
        <div class="wb-result-header">
          ${headerBadge}
          <span class="mono muted-note">${esc(res.capability)}</span>
        </div>
        ${diagnosticsHtml}
        ${jsonTreeHtml}
        <div class="wb-block-title">格式化 JSON 结果</div>
        <pre class="wb-code-pre">${esc(res.outputDisplay || "")}</pre>
        ${roundtripHtml}
        ${traceHtml}
      </div>
    `;
    syncAllJsonTreeActionButtons();
  }

  function joinJsonPath(parentPath, segment) {
    const seg = String(segment);
    return parentPath ? `${parentPath}.${seg}` : seg;
  }

  function renderJsonTreeRoot(value, maxOpenDepth = 3, basePath = "") {
    if (value !== null && typeof value === "object" && !Array.isArray(value)) {
      const keys = Object.keys(value);
      if (keys.length === 0) {
        return `<div class="wb-json-leaf" data-json-path="${esc(basePath)}"><span class="wb-json-brace">{}</span></div>`;
      }
      return keys
        .map((k) => renderJsonTreeEntry(k, value[k], 1, maxOpenDepth, joinJsonPath(basePath, k)))
        .join("");
    }
    if (Array.isArray(value)) {
      if (value.length === 0) {
        return `<div class="wb-json-leaf" data-json-path="${esc(basePath)}"><span class="wb-json-brace">[]</span></div>`;
      }
      return value
        .map((item, idx) => renderJsonTreeEntry(`[${idx}]`, item, 1, maxOpenDepth, joinJsonPath(basePath, idx)))
        .join("");
    }
    return renderJsonTreeEntry(null, value, 1, maxOpenDepth, basePath);
  }

  function renderJsonTreeEntry(label, value, depth, maxOpenDepth, currentPath) {
    const keyHtml = label !== null
      ? `<span class="wb-json-key">${esc(label)}</span><span class="wb-json-colon">: </span>`
      : "";
    const openAttr = depth <= maxOpenDepth ? " open" : "";
    const pathAttr = ` data-json-path="${esc(currentPath)}"`;

    if (Array.isArray(value)) {
      if (value.length === 0) {
        return `<div class="wb-json-leaf"${pathAttr}>${keyHtml}<span class="wb-json-brace">[]</span></div>`;
      }
      const children = value
        .map((item, idx) =>
          renderJsonTreeEntry(`[${idx}]`, item, depth + 1, maxOpenDepth, joinJsonPath(currentPath, idx))
        )
        .join("");
      return `
        <details class="wb-json-tree-node"${openAttr}${pathAttr}>
          <summary class="wb-json-tree-summary">${keyHtml}<span class="wb-json-meta">[${value.length} 项]</span></summary>
          <div class="wb-json-tree-children">${children}</div>
        </details>
      `;
    }

    if (value !== null && typeof value === "object") {
      const keys = Object.keys(value);
      if (keys.length === 0) {
        return `<div class="wb-json-leaf"${pathAttr}>${keyHtml}<span class="wb-json-brace">{}</span></div>`;
      }
      const children = keys
        .map((k) => renderJsonTreeEntry(k, value[k], depth + 1, maxOpenDepth, joinJsonPath(currentPath, k)))
        .join("");
      return `
        <details class="wb-json-tree-node"${openAttr}${pathAttr}>
          <summary class="wb-json-tree-summary">${keyHtml}<span class="wb-json-meta">{${keys.length} 项}</span></summary>
          <div class="wb-json-tree-children">${children}</div>
        </details>
      `;
    }

    return `<div class="wb-json-leaf"${pathAttr}>${keyHtml}${renderJsonScalarHtml(value)}</div>`;
  }

  function renderJsonScalarHtml(value) {
    if (value === null || value === undefined) {
      return `<span class="wb-json-null">null</span>`;
    }
    if (typeof value === "boolean") {
      return `<span class="wb-json-bool">${value ? "true" : "false"}</span>`;
    }
    if (typeof value === "number") {
      return `<span class="wb-json-num">${esc(String(value))}</span>`;
    }
    const str = String(value);
    const hasNewline = str.indexOf("\n") >= 0 || str.indexOf("\r") >= 0;
    if (hasNewline || str.length > 120) {
      const firstLine = str.split(/\r?\n/, 1)[0].slice(0, 120);
      return `<span class="wb-json-str">${esc(JSON.stringify(firstLine))}</span> ` +
        `<span class="wb-json-meta">（共 ${str.length} 字符，完整文本见下方 JSON）</span>`;
    }
    return `<span class="wb-json-str">${esc(JSON.stringify(str))}</span>`;
  }

  function syncSingleJsonTreeActionButtons(rootId, expandBtnId, collapseBtnId) {
    const root = document.getElementById(rootId);
    const expandBtn = document.getElementById(expandBtnId);
    const collapseBtn = document.getElementById(collapseBtnId);
    if (!expandBtn || !collapseBtn) return;
    if (!root) {
      expandBtn.disabled = true;
      collapseBtn.disabled = true;
      return;
    }
    const nodes = Array.from(root.querySelectorAll("details.wb-json-tree-node"));
    if (nodes.length === 0) {
      expandBtn.disabled = true;
      collapseBtn.disabled = true;
      return;
    }
    expandBtn.disabled = nodes.every((d) => d.open);
    collapseBtn.disabled = nodes.every((d) => !d.open);
  }

  function syncAllJsonTreeActionButtons() {
    syncSingleJsonTreeActionButtons(
      "wb-json-tree-root",
      "btn-wb-tree-expand-all",
      "btn-wb-tree-collapse-all"
    );
    syncSingleJsonTreeActionButtons(
      "wb-input-json-tree-root",
      "btn-wb-input-tree-expand-all",
      "btn-wb-input-tree-collapse-all"
    );
  }

  function locateDiagnosticInInputTree(btn) {
    const errList = document.getElementById("wb-diag-error-list");
    if (errList) {
      errList.querySelectorAll(".wb-diag-error-btn").forEach((el) => el.classList.remove("active"));
    }
    btn.classList.add("active");

    const idx = Number(btn.getAttribute("data-diag-idx") || "0");
    const rule = btn.getAttribute("data-diag-rule") || "";
    const at = btn.getAttribute("data-diag-at") || "";
    const targetPath = btn.getAttribute("data-target-path") || "";

    const statusEl = document.getElementById("wb-diag-locate-status");
    const inputRoot = document.getElementById("wb-input-json-tree-root");
    if (!inputRoot) return;

    inputRoot.querySelectorAll(".wb-json-node-highlight").forEach((el) => {
      el.classList.remove("wb-json-node-highlight");
    });

    let targetEl = null;
    if (targetPath) {
      const candidates = inputRoot.querySelectorAll("[data-json-path]");
      for (const el of candidates) {
        if (el.getAttribute("data-json-path") === targetPath) {
          targetEl = el;
          break;
        }
      }
    } else {
      targetEl = inputRoot;
    }

    if (targetEl) {
      let cur = targetEl;
      while (cur && cur !== inputRoot) {
        if (cur.tagName === "DETAILS" && cur.classList.contains("wb-json-tree-node")) {
          cur.open = true;
        }
        cur = cur.parentElement;
      }
      targetEl.classList.add("wb-json-node-highlight");
      syncAllJsonTreeActionButtons();
      targetEl.scrollIntoView({ block: "nearest" });
      if (statusEl) {
        statusEl.textContent =
          `已定位第 ${idx + 1} 条报错：[${rule}] ${at}` +
          (targetPath ? `（输入树路径：${targetPath}）` : "");
        statusEl.classList.remove("hidden");
      }
    } else if (statusEl) {
      statusEl.textContent = `第 ${idx + 1} 条报错：[${rule}] ${at}（未在输入树中找到路径 ${targetPath}）`;
      statusEl.classList.remove("hidden");
    }
  }

  function renderCasesTable() {
    const tbody = document.getElementById("wb-cases-tbody");
    const subtitle = document.getElementById("wb-cases-subtitle");
    if (!tbody || !currentCasesPage) return;

    const items = currentCasesPage.cases || [];
    const showCapSub = selectedNodeId === "root" || (selectedNodeId && selectedNodeId.startsWith("layer:"));
    subtitle.textContent =
      `当前节点共 ${currentCasesPage.totalCases} 条用例，筛选后 ${currentCasesPage.filteredCases} 条；` +
      `可单个运行或一键带入试验区，失败时自动并排展示期望与实际。`;

    if (!items.length) {
      tbody.innerHTML = `<tr><td colspan="5" class="muted-note">当前筛选条件下没有匹配的用例</td></tr>`;
    } else {
      const rows = [];
      for (const item of items) {
        const lr = item.lastRun;
        let statusBadge;
        if (!lr) {
          statusBadge = `<span class="badge badge-off">未运行</span>`;
        } else if (lr.passed) {
          statusBadge = `<span class="badge badge-ok">通过</span>`;
        } else {
          statusBadge = `<span class="badge badge-danger">失败</span>`;
        }

        const coversHtml = (item.covers || [])
          .map((c) => `<div class="wb-cover-tag mono">${esc(c)}</div>`)
          .join("");
        const capKnown = Boolean(findCapabilityByName(item.capability));
        const fillAttr = capKnown ? "" : " disabled title=\"该能力尚未注册\"";
        const isExpandedPassed = Boolean(lr && lr.passed && expandedPassedCases.has(item.id));
        const toggleBtn = (lr && lr.passed)
          ? `<button type="button" class="btn btn-sm" data-action="toggle-detail" data-id="${esc(item.id)}">${
              isExpandedPassed ? "收起详情" : "查看详情"
            }</button>`
          : "";

        const capSubHtml = showCapSub
          ? `<div class="item-sub mono">${esc(item.capability)}</div>`
          : "";
        const isHighlighted = Boolean(highlightedCaseId && item.id === highlightedCaseId);
        const rowClsAttr = isHighlighted ? ` class="wb-case-row-highlight"` : "";
        const hlAttr = isHighlighted ? ` data-highlighted="true"` : "";

        rows.push(`
          <tr data-case-id="${esc(item.id)}"${rowClsAttr}${hlAttr}>
            <td>
              <div class="mono item-title">${esc(item.id)}</div>
              ${capSubHtml}
            </td>
            <td>${coversHtml}</td>
            <td>
              <div>${esc(item.title)}</div>
              <div class="item-sub mono wb-input-preview">输入：${esc(item.inputDisplay)}</div>
            </td>
            <td>${statusBadge}</td>
            <td class="wb-col-actions">
              <button type="button" class="btn btn-sm" data-action="run-case" data-id="${esc(item.id)}">运行</button>
              <button type="button" class="btn btn-sm" data-action="fill-trial" data-id="${esc(item.id)}"${fillAttr}>带入试验</button>
              ${toggleBtn}
            </td>
          </tr>
        `);

        if (lr && !lr.passed) {
          const traceHtml = lr.trace
            ? `<div class="wb-trace-wrap">
                 <div class="wb-block-title">调用链</div>
                 ${renderTraceTree(lr.trace)}
               </div>`
            : "";
          rows.push(`
            <tr class="wb-detail-row wb-fail-row">
              <td colspan="5">
                <div class="wb-fail-box">
                  <div class="wb-fail-reason">失败原因：${esc(lr.failureReason || "结果不匹配")}</div>
                  <div class="wb-diff-grid">
                    <div class="wb-diff-col">
                      <div class="wb-block-title">期望 (Expected)</div>
                      <pre class="wb-code-pre">${esc(lr.expectedDisplay ?? item.expectDisplay)}</pre>
                    </div>
                    <div class="wb-diff-col">
                      <div class="wb-block-title">实际 (Actual)</div>
                      <pre class="wb-code-pre wb-pre-error">${esc(lr.actualDisplay ?? "")}</pre>
                    </div>
                  </div>
                  ${traceHtml}
                </div>
              </td>
            </tr>
          `);
        } else if (isExpandedPassed) {
          const rtHtml = (lr.regeneratedText !== null && lr.regeneratedText !== undefined)
            ? `<div class="wb-roundtrip-inline">
                 <span class="wb-block-title">往返重生成：</span>
                 <code class="mono">${esc(lr.regeneratedText)}</code>
                 <span class="badge badge-ok">一致</span>
               </div>`
            : "";
          const traceHtml = lr.trace
            ? `<div class="wb-trace-wrap">
                 <div class="wb-block-title">调用链</div>
                 ${renderTraceTree(lr.trace)}
               </div>`
            : "";
          rows.push(`
            <tr class="wb-detail-row">
              <td colspan="5">
                <div class="wb-pass-detail-box">
                  <div class="wb-block-title">实际输出</div>
                  <pre class="wb-code-pre">${esc(lr.actualDisplay || "")}</pre>
                  ${rtHtml}
                  ${traceHtml}
                </div>
              </td>
            </tr>
          `);
        }
      }
      tbody.innerHTML = rows.join("");
    }

    renderCasesPager();
  }

  function renderCasesPager() {
    const bar = document.getElementById("wb-cases-pager");
    const info = document.getElementById("wb-cases-page-info");
    const prevBtn = document.getElementById("btn-wb-prev");
    const nextBtn = document.getElementById("btn-wb-next");
    if (!bar || !info || !prevBtn || !nextBtn || !currentCasesPage) return;

    const total = currentCasesPage.filteredCases;
    const items = currentCasesPage.cases || [];
    if (total <= 0) {
      bar.classList.add("hidden");
      return;
    }
    bar.classList.remove("hidden");
    const start = currentCasesPage.offset + 1;
    const end = Math.min(currentCasesPage.offset + items.length, total);
    const curPage = Math.floor(currentCasesPage.offset / PAGE_SIZE) + 1;
    const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
    info.textContent = `显示第 ${start}-${end} 条，共 ${total} 条（第 ${curPage}/${totalPages} 页）`;
    prevBtn.disabled = currentCasesPage.offset <= 0;
    nextBtn.disabled = currentCasesPage.offset + items.length >= total;
  }

  async function loadCasesPage(resetPage = false, expectedSeq = workbenchNavSeq) {
    if (resetPage) {
      caseOffset = 0;
    }
    const params = new URLSearchParams({
      nodeId: selectedNodeId || "root",
      status: caseStatusFilter,
      offset: String(caseOffset),
      limit: String(PAGE_SIZE)
    });
    const pageData = await apiRequest(`/api/workbench/cases?${params.toString()}`);
    if (expectedSeq !== workbenchNavSeq) return;
    currentCasesPage = pageData;
    if (
      currentCasesPage.cases.length === 0 &&
      caseOffset > 0 &&
      currentCasesPage.filteredCases > 0
    ) {
      caseOffset = Math.max(0, Math.floor((currentCasesPage.filteredCases - 1) / PAGE_SIZE) * PAGE_SIZE);
      return loadCasesPage(false, expectedSeq);
    }
    renderCasesTable();
  }

  async function refreshAll(preserveSelection = true) {
    const seq = ++workbenchNavSeq;
    try {
      const [treeData, originsRes] = await Promise.all([
        apiRequest("/api/workbench/tree"),
        fetchCapabilityOrigins()
      ]);
      if (seq !== workbenchNavSeq) return;
      showRepoError("");
      casesDirectory = treeData.casesDirectory || "";
      treeRoot = treeData.root;
      capOriginsLoadError = !originsRes.ok;
      capOriginsByCap = originsRes.map;

      if (!preserveSelection || !selectedNodeId || !findNodeMeta(selectedNodeId)) {
        selectedNodeId = firstCapabilityNodeId();
      }

      renderTree();
      renderNodeSummary();
      renderTrialPanel();
      await loadCasesPage(false, seq);
    } catch (err) {
      if (seq !== workbenchNavSeq) return;
      showRepoError(err.message);
    }
  }

  async function selectNode(nodeId, keepHighlightedCaseId = null) {
    const seq = ++workbenchNavSeq;
    selectedNodeId = nodeId;
    highlightedCaseId = keepHighlightedCaseId;
    renderTree();
    renderNodeSummary();
    renderTrialPanel();
    try {
      await loadCasesPage(true, seq);
    } catch (err) {
      if (seq !== workbenchNavSeq) return;
      showRepoError(err.message);
    }
  }

  async function openLayer(layerKeyOrNodeId) {
    bindEventsOnce();
    const seq = ++workbenchNavSeq;
    const raw = String(layerKeyOrNodeId || "");
    const targetNodeId = raw.startsWith("layer:") ? raw : `layer:${raw}`;
    try {
      const [treeData, originsRes] = await Promise.all([
        apiRequest("/api/workbench/tree"),
        fetchCapabilityOrigins()
      ]);
      if (seq !== workbenchNavSeq) return;
      showRepoError("");
      casesDirectory = treeData.casesDirectory || "";
      treeRoot = treeData.root;
      capOriginsLoadError = !originsRes.ok;
      capOriginsByCap = originsRes.map;

      selectedNodeId = findNodeMeta(targetNodeId) ? targetNodeId : firstCapabilityNodeId();
      lastBatchSummary = null;
      highlightedCaseId = null;
      caseOffset = 0;

      renderTree();
      renderNodeSummary();
      renderTrialPanel();
      await loadCasesPage(true, seq);
    } catch (err) {
      if (seq !== workbenchNavSeq) return;
      showRepoError(err.message);
    }
  }

  async function openCapability(capabilityName) {
    bindEventsOnce();
    const seq = ++workbenchNavSeq;
    try {
      const [treeData, originsRes] = await Promise.all([
        apiRequest("/api/workbench/tree"),
        fetchCapabilityOrigins()
      ]);
      if (seq !== workbenchNavSeq) return;
      showRepoError("");
      casesDirectory = treeData.casesDirectory || "";
      treeRoot = treeData.root;
      capOriginsLoadError = !originsRes.ok;
      capOriginsByCap = originsRes.map;

      const cap = findCapabilityByName(capabilityName);
      selectedNodeId = cap ? cap.nodeId : firstCapabilityNodeId();
      lastBatchSummary = null;
      highlightedCaseId = null;
      caseOffset = 0;

      renderTree();
      renderNodeSummary();
      renderTrialPanel();
      await loadCasesPage(true, seq);
    } catch (err) {
      if (seq !== workbenchNavSeq) return;
      showRepoError(err.message);
    }
  }

  async function openCapabilityCase(capabilityName, caseId) {
    bindEventsOnce();
    const seq = ++workbenchNavSeq;
    try {
      const [treeData, originsRes] = await Promise.all([
        apiRequest("/api/workbench/tree"),
        fetchCapabilityOrigins()
      ]);
      if (seq !== workbenchNavSeq) return;
      showRepoError("");
      casesDirectory = treeData.casesDirectory || "";
      treeRoot = treeData.root;
      capOriginsLoadError = !originsRes.ok;
      capOriginsByCap = originsRes.map;

      const cap = findCapabilityByName(capabilityName);
      if (!cap) {
        selectedNodeId = firstCapabilityNodeId();
        highlightedCaseId = null;
        renderTree();
        renderNodeSummary();
        renderTrialPanel();
        await loadCasesPage(true, seq);
        return;
      }

      selectedNodeId = cap.nodeId;
      lastBatchSummary = null;

      caseStatusFilter = "ALL";
      const filterEl = document.getElementById("wb-case-filter");
      if (filterEl) {
        filterEl.value = "ALL";
      }

      let scanOffset = 0;
      let targetItem = null;
      let targetIndex = -1;
      while (true) {
        const scanParams = new URLSearchParams({
          nodeId: cap.nodeId,
          status: "ALL",
          offset: String(scanOffset),
          limit: "1000"
        });
        const scanPage = await apiRequest(`/api/workbench/cases?${scanParams.toString()}`);
        if (seq !== workbenchNavSeq) return;
        const batch = scanPage.cases || [];
        for (let i = 0; i < batch.length; i++) {
          if (batch[i].id === caseId) {
            targetItem = batch[i];
            targetIndex = scanOffset + i;
            break;
          }
        }
        if (targetItem || batch.length === 0 || scanOffset + batch.length >= scanPage.totalCases) {
          break;
        }
        scanOffset += batch.length;
      }

      caseOffset = targetIndex >= 0 ? Math.floor(targetIndex / PAGE_SIZE) * PAGE_SIZE : 0;

      if (targetItem) {
        const formatted = cap.inputFormat === "JSON"
          ? JSON.stringify(targetItem.input, null, 2)
          : (typeof targetItem.input === "string" ? targetItem.input : targetItem.inputDisplay);
        trialInputsByCap.set(cap.name, {
          value: formatted,
          note: `已带入用例 ${targetItem.id} 的输入`
        });
        trialResultByCap.delete(cap.name);
        highlightedCaseId = targetItem.id;
      } else {
        highlightedCaseId = null;
      }

      renderTree();
      renderNodeSummary();
      renderTrialPanel();
      await loadCasesPage(false, seq);
      if (seq !== workbenchNavSeq) return;

      if (highlightedCaseId) {
        const tbody = document.getElementById("wb-cases-tbody");
        if (tbody) {
          const rows = tbody.querySelectorAll("tr[data-case-id]");
          for (const r of rows) {
            if (r.getAttribute("data-case-id") === highlightedCaseId) {
              r.scrollIntoView({ behavior: "instant", block: "nearest" });
              break;
            }
          }
        }
      }
    } catch (err) {
      if (seq !== workbenchNavSeq) return;
      showRepoError(err.message);
    }
  }

  async function executeNodeRegression(targetNodeId) {
    showGlobalAlert("");
    const seq = ++workbenchNavSeq;
    if (targetNodeId !== selectedNodeId) {
      highlightedCaseId = null;
    }
    const runRootBtn = document.getElementById("btn-wb-run-root");
    const runSelBtn = document.getElementById("btn-wb-run-selected");
    if (runRootBtn) runRootBtn.disabled = true;
    if (runSelBtn) runSelBtn.disabled = true;
    try {
      const res = await apiRequest("/api/workbench/run", {
        method: "POST",
        body: JSON.stringify({ nodeId: targetNodeId })
      });
      if (seq !== workbenchNavSeq) return;
      showRepoError("");
      treeRoot = res.tree;
      selectedNodeId = targetNodeId;
      lastBatchSummary = {
        nodeId: res.nodeId,
        title: res.title,
        totalCases: res.totalCases,
        passedCases: res.passedCases,
        failedCases: res.failedCases
      };
      renderTree();
      renderNodeSummary();
      renderTrialPanel();
      await loadCasesPage(true, seq);
    } catch (err) {
      if (seq !== workbenchNavSeq) return;
      showRepoError(err.message);
    } finally {
      if (runRootBtn) runRootBtn.disabled = false;
      if (runSelBtn) runSelBtn.disabled = false;
    }
  }

  async function executeSingleCase(caseId) {
    showGlobalAlert("");
    const seq = ++workbenchNavSeq;
    try {
      const res = await apiRequest(`/api/workbench/cases/${encodeURIComponent(caseId)}/run`, {
        method: "POST"
      });
      if (seq !== workbenchNavSeq) return;
      showRepoError("");
      treeRoot = res.tree;
      lastBatchSummary = null;
      renderTree();
      renderNodeSummary();
      await loadCasesPage(false, seq);
    } catch (err) {
      if (seq !== workbenchNavSeq) return;
      showRepoError(err.message);
    }
  }

  async function fillTrialFromCase(caseId) {
    if (!currentCasesPage || !currentCasesPage.cases) return;
    const item = currentCasesPage.cases.find((c) => c.id === caseId);
    if (!item) return;
    const cap = findCapabilityByName(item.capability);
    if (!cap) return;

    const formatted = cap.inputFormat === "JSON"
      ? JSON.stringify(item.input, null, 2)
      : (typeof item.input === "string" ? item.input : item.inputDisplay);
    trialInputsByCap.set(cap.name, {
      value: formatted,
      note: `已带入用例 ${item.id} 的输入`
    });
    highlightedCaseId = item.id;

    if (selectedNodeId !== cap.nodeId) {
      await selectNode(cap.nodeId, item.id);
    } else {
      renderTrialPanel();
      renderCasesTable();
    }
    const targetInput = cap.inputFormat === "JSON"
      ? document.getElementById("wb-trial-json-input")
      : document.getElementById("wb-trial-text-input");
    if (targetInput) {
      targetInput.focus();
    }
  }

  async function executeManualTrial() {
    const meta = findNodeMeta(selectedNodeId);
    if (!meta || meta.kind !== "CAPABILITY") return;
    const cap = meta.node;
    const isJson = cap.inputFormat === "JSON";
    const rawInput = isJson
      ? document.getElementById("wb-trial-json-input").value
      : document.getElementById("wb-trial-text-input").value;

    trialInputsByCap.set(cap.name, {
      value: rawInput,
      note: trialInputsByCap.get(cap.name)?.note || "手动输入"
    });

    const runBtn = document.getElementById("btn-wb-trial-run");
    if (runBtn) runBtn.disabled = true;
    showGlobalAlert("");
    try {
      const res = await apiRequest("/api/workbench/try", {
        method: "POST",
        body: JSON.stringify({ capability: cap.name, rawInput })
      });
      trialResultByCap.set(cap.name, res);
      syncTrialSampleButtonState(cap);
      renderTrialResult(cap);
    } catch (err) {
      showGlobalAlert("手动试验请求失败：" + err.message);
    } finally {
      if (runBtn) runBtn.disabled = false;
    }
  }

  function restoreSampleTrialInput() {
    const meta = findNodeMeta(selectedNodeId);
    if (!meta || meta.kind !== "CAPABILITY") return;
    const cap = meta.node;
    trialInputsByCap.set(cap.name, {
      value: cap.sampleInput || "",
      note: "默认示例输入"
    });
    trialResultByCap.delete(cap.name);
    renderTrialPanel();
  }

  function bindEventsOnce() {
    if (initialized) return;
    initialized = true;

    document.getElementById("wb-tree-container").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-action='select-node']");
      if (!btn) return;
      const key = btn.getAttribute("data-key");
      if (key) {
        selectNode(key);
      }
    });

    const originsBox = document.getElementById("wb-cap-origins");
    if (originsBox) {
      originsBox.addEventListener("click", (e) => {
        const btn = e.target.closest("button[data-action='jump-progress-step']");
        if (!btn) return;
        const step = btn.getAttribute("data-step");
        if (step && window.BatonApp && typeof window.BatonApp.requestSwitchTab === "function") {
          window.BatonApp.requestSwitchTab("progress", step);
        }
      });
    }

    document.getElementById("btn-wb-run-root").addEventListener("click", () => {
      executeNodeRegression("root");
    });

    document.getElementById("btn-wb-run-selected").addEventListener("click", () => {
      executeNodeRegression(selectedNodeId || "root");
    });

    document.getElementById("btn-wb-trial-run").addEventListener("click", () => {
      executeManualTrial();
    });

    document.getElementById("btn-wb-trial-sample").addEventListener("click", () => {
      restoreSampleTrialInput();
    });

    const trialResultBox = document.getElementById("wb-trial-result-box");
    trialResultBox.addEventListener("click", (e) => {
      const locateBtn = e.target.closest("button[data-action='locate-diag']");
      if (locateBtn) {
        locateDiagnosticInInputTree(locateBtn);
        return;
      }

      const outExpandBtn = e.target.closest("#btn-wb-tree-expand-all");
      const outCollapseBtn = e.target.closest("#btn-wb-tree-collapse-all");
      if (outExpandBtn || outCollapseBtn) {
        const root = document.getElementById("wb-json-tree-root");
        if (!root) return;
        const shouldOpen = Boolean(outExpandBtn);
        root.querySelectorAll("details.wb-json-tree-node").forEach((d) => {
          d.open = shouldOpen;
        });
        syncAllJsonTreeActionButtons();
        return;
      }

      const inExpandBtn = e.target.closest("#btn-wb-input-tree-expand-all");
      const inCollapseBtn = e.target.closest("#btn-wb-input-tree-collapse-all");
      if (inExpandBtn || inCollapseBtn) {
        const root = document.getElementById("wb-input-json-tree-root");
        if (!root) return;
        const shouldOpen = Boolean(inExpandBtn);
        root.querySelectorAll("details.wb-json-tree-node").forEach((d) => {
          d.open = shouldOpen;
        });
        syncAllJsonTreeActionButtons();
      }
    });
    trialResultBox.addEventListener("toggle", (e) => {
      if (e.target && e.target.classList && e.target.classList.contains("wb-json-tree-node")) {
        syncAllJsonTreeActionButtons();
      }
    }, true);

    const onTrialInputEdit = () => {
      const meta = findNodeMeta(selectedNodeId);
      if (!meta || meta.kind !== "CAPABILITY") return;
      const cap = meta.node;
      const val = cap.inputFormat === "JSON"
        ? document.getElementById("wb-trial-json-input").value
        : document.getElementById("wb-trial-text-input").value;
      trialInputsByCap.set(cap.name, { value: val, note: "手动编辑输入" });
      document.getElementById("wb-trial-source-note").textContent = "手动编辑输入";
      syncTrialSampleButtonState(cap);
    };

    document.getElementById("wb-trial-text-input").addEventListener("input", onTrialInputEdit);
    document.getElementById("wb-trial-text-input").addEventListener("keydown", (e) => {
      if (e.key === "Enter") {
        e.preventDefault();
        executeManualTrial();
      }
    });
    document.getElementById("wb-trial-json-input").addEventListener("input", onTrialInputEdit);

    document.getElementById("wb-case-filter").addEventListener("change", (e) => {
      caseStatusFilter = e.target.value || "ALL";
      highlightedCaseId = null;
      const seq = ++workbenchNavSeq;
      loadCasesPage(true, seq).catch((err) => {
        if (seq === workbenchNavSeq) showRepoError(err.message);
      });
    });

    document.getElementById("wb-cases-tbody").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-action]");
      if (!btn) return;
      const action = btn.getAttribute("data-action");
      const caseId = btn.getAttribute("data-id");
      if (!caseId) return;
      if (action === "run-case") {
        executeSingleCase(caseId);
      } else if (action === "fill-trial") {
        fillTrialFromCase(caseId);
      } else if (action === "toggle-detail") {
        if (expandedPassedCases.has(caseId)) {
          expandedPassedCases.delete(caseId);
        } else {
          expandedPassedCases.add(caseId);
        }
        renderCasesTable();
      }
    });

    document.getElementById("btn-wb-prev").addEventListener("click", () => {
      caseOffset = Math.max(0, caseOffset - PAGE_SIZE);
      const seq = ++workbenchNavSeq;
      loadCasesPage(false, seq).catch((err) => {
        if (seq === workbenchNavSeq) showRepoError(err.message);
      });
    });

    document.getElementById("btn-wb-next").addEventListener("click", () => {
      caseOffset += PAGE_SIZE;
      const seq = ++workbenchNavSeq;
      loadCasesPage(false, seq).catch((err) => {
        if (seq === workbenchNavSeq) showRepoError(err.message);
      });
    });
  }

  window.BatonWorkbench = {
    activate(mode) {
      bindEventsOnce();
      if (mode === "defer") {
        return;
      }
      return refreshAll(true);
    },
    refresh() {
      bindEventsOnce();
      return refreshAll(true);
    },
    openLayer,
    openCapability,
    openCapabilityCase
  };
})();
