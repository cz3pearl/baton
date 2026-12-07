(function () {
  const API_BASE = window.location.protocol.startsWith("http")
    ? ""
    : "http://localhost:8080";

  const CONCEPT_SUBTABS = new Set(["list", "tree"]);

  const TERMINATION_LABELS = {
    LEAF: { text: "不拆 (LEAF)", cls: "badge-ok" },
    SPLIT: { text: "要拆，尚未建立下一层 (SPLIT)", cls: "badge-warn" },
    DEFERRED: { text: "本阶段不拆 (DEFERRED)", cls: "badge-off" },
    UNDECIDED: { text: "待定 (UNDECIDED)", cls: "badge-info" }
  };

  // 与后端 ConceptCatalog.expandTree 的终止状态后缀完全一致
  const TREE_TERMINATION_SUFFIX = {
    LEAF: "",
    SPLIT: "（要拆，尚未建立下一层）",
    DEFERRED: "（本阶段不拆）",
    UNDECIDED: "（待定）"
  };

  const DIFF_FIELD_LABELS = {
    name: "名称 (name)",
    kind: "类型 (kind)",
    description: "是什么 (description)",
    criterion: "判据 (criterion)",
    termination: "终止状态 (termination)",
    childConcept: "下一层概念 (childConcept)",
    childVersion: "下一层版本 (childVersion)"
  };

  let initialized = false;
  let activeSubtab = "list";
  let concepts = [];
  let currentDetail = null; // { conceptKey, versionNo }
  let treeRootKey = "goal";
  let treeVersionNo = null;
  let treeVersions = [];
  const copyTipTimers = new Map();

  let importPreviewState = "idle"; // "idle" | "passed" | "failed" | "dirty"
  let importPreviewedText = null;
  let importIssuesText = "";
  let importBusy = false;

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
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  async function apiGet(path) {
    const resp = await fetch(API_BASE + path, {
      headers: { "Content-Type": "application/json" }
    });
    const text = await resp.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch (_) {
      data = { error: text };
    }
    if (!resp.ok) {
      const rawErr = data && data.error;
      const detail =
        rawErr && rawErr !== "Not Found"
          ? rawErr
          : `GET ${path} -> HTTP ${resp.status}${rawErr ? " (" + rawErr + ")" : ""}`;
      throw new Error(detail);
    }
    return data;
  }

  function switchSubtab(subtabName, updateHash = true, triggerLoad = true) {
    activeSubtab = CONCEPT_SUBTABS.has(subtabName) ? subtabName : "list";
    document.querySelectorAll("#tab-concepts [data-concept-subtab]").forEach((btn) => {
      btn.classList.toggle("active", btn.getAttribute("data-concept-subtab") === activeSubtab);
    });
    const listPane = document.getElementById("concept-subtab-list");
    const treePane = document.getElementById("concept-subtab-tree");
    if (listPane) listPane.classList.toggle("hidden", activeSubtab !== "list");
    if (treePane) treePane.classList.toggle("hidden", activeSubtab !== "tree");

    if (updateHash) {
      window.location.hash = `concepts/${activeSubtab}`;
    }

    if (triggerLoad && activeSubtab === "tree") {
      loadAndRenderTreeSection().catch((err) => showAlert("加载拆解树失败：" + err.message));
    }
  }

  async function loadConceptList() {
    concepts = (await apiGet("/api/concepts")) || [];
    renderConceptListTable();
  }

  function renderConceptListTable() {
    const tbody = document.getElementById("concepts-tbody");
    if (!tbody) return;

    if (!concepts.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="muted-note">暂无概念定义数据</td></tr>`;
      return;
    }

    tbody.innerHTML = concepts
      .map((item) => {
        const issueBadge =
          item.validationIssueCount === 0
            ? `<span class="badge badge-ok">通过</span>`
            : `<span class="badge badge-danger">${item.validationIssueCount} 个问题</span>`;

        return `
          <tr class="clickable-row" data-concept-key="${esc(item.conceptKey)}" data-version-no="${item.latestVersionNo}">
            <td><span class="item-title">${esc(item.name)}</span></td>
            <td class="mono">${esc(item.conceptKey)}</td>
            <td class="mono">v${item.latestVersionNo}</td>
            <td>${item.elementCount}</td>
            <td>${issueBadge}</td>
            <td class="mono">${esc(fmtTime(item.createdAt))}</td>
          </tr>
        `;
      })
      .join("");
  }

  function showListPanel() {
    currentDetail = null;
    hideCopyTip("concept-detail-copy-tip");
    document.getElementById("concept-detail-panel").classList.add("hidden");
    document.getElementById("concept-list-panel").classList.remove("hidden");
  }

  function showCopyTip(tipId, text, durationMs = 2500) {
    const el = document.getElementById(tipId);
    if (!el) return;
    if (copyTipTimers.has(tipId)) {
      clearTimeout(copyTipTimers.get(tipId));
    }
    el.textContent = text;
    el.classList.remove("hidden");
    const timer = setTimeout(() => {
      el.classList.add("hidden");
      el.textContent = "";
      copyTipTimers.delete(tipId);
    }, durationMs);
    copyTipTimers.set(tipId, timer);
  }

  function hideCopyTip(tipId) {
    const el = document.getElementById(tipId);
    if (!el) return;
    if (copyTipTimers.has(tipId)) {
      clearTimeout(copyTipTimers.get(tipId));
      copyTipTimers.delete(tipId);
    }
    el.classList.add("hidden");
    el.textContent = "";
  }

  function buildConceptIoQuery(conceptKey) {
    return conceptKey ? `?concept=${encodeURIComponent(conceptKey)}` : "";
  }

  function parseAttachmentFilename(dispositionHeader, fallbackName) {
    if (!dispositionHeader) return fallbackName;
    const match = dispositionHeader.match(/filename\*?=(?:UTF-8'')?"?([^";]+)"?/i);
    if (match && match[1]) {
      try {
        return decodeURIComponent(match[1].trim());
      } catch (_) {
        return match[1].trim();
      }
    }
    return fallbackName;
  }

  async function extractErrorMessage(resp, method, path) {
    const text = await resp.text();
    let rawErr = null;
    try {
      const parsed = text ? JSON.parse(text) : null;
      rawErr = parsed && parsed.error;
    } catch (_) {
      rawErr = text;
    }
    return rawErr && rawErr !== "Not Found"
      ? rawErr
      : `${method} ${path} -> HTTP ${resp.status}${rawErr ? " (" + rawErr + ")" : ""}`;
  }

  async function downloadExportJson(conceptKey) {
    showAlert("");
    const path = `/api/concept-io/export${buildConceptIoQuery(conceptKey)}`;
    const resp = await fetch(API_BASE + path);
    if (!resp.ok) {
      throw new Error(await extractErrorMessage(resp, "GET", path));
    }
    const fallback = conceptKey ? `baton-concepts-${conceptKey}.json` : "baton-concepts.json";
    const filename = parseAttachmentFilename(resp.headers.get("Content-Disposition"), fallback);
    const blob = await resp.blob();
    const blobUrl = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = blobUrl;
    link.download = filename;
    link.style.display = "none";
    document.body.appendChild(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(blobUrl), 1000);
  }

  function openAiPackFallbackModal(packText, customTitle) {
    const modal = document.getElementById("ai-pack-modal");
    const titleEl = document.getElementById("ai-pack-modal-title");
    const textarea = document.getElementById("ai-pack-modal-textarea");
    if (!modal || !textarea) return;
    if (titleEl) {
      titleEl.textContent = customTitle || "复制给 AI · 提示包";
    }
    textarea.value = packText;
    modal.classList.remove("hidden");
    textarea.focus();
    textarea.select();
  }

  async function writeTextToClipboardOrFallback(text, tipId, fallbackTitle) {
    let copied = false;
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      try {
        await navigator.clipboard.writeText(text);
        copied = true;
      } catch (_) {
        copied = false;
      }
    }
    if (copied) {
      showCopyTip(tipId, "已复制");
    } else {
      openAiPackFallbackModal(text, fallbackTitle);
    }
  }

  async function copyAiPromptPack(conceptKey, tipId) {
    showAlert("");
    const path = `/api/concept-io/ai-pack${buildConceptIoQuery(conceptKey)}`;
    const resp = await fetch(API_BASE + path);
    if (!resp.ok) {
      throw new Error(await extractErrorMessage(resp, "GET", path));
    }
    const packText = await resp.text();
    await writeTextToClipboardOrFallback(packText, tipId, "复制给 AI · 提示包");
  }

  function showImportModalError(msg) {
    const el = document.getElementById("concept-import-error");
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  function syncImportModalControls() {
    const textarea = document.getElementById("concept-import-textarea");
    const confirmBtn = document.getElementById("btn-concept-import-confirm");
    const previewBtn = document.getElementById("btn-concept-import-preview");
    const uploadBtn = document.getElementById("btn-concept-import-upload");
    const dirtyHint = document.getElementById("concept-import-dirty-hint");

    const currentText = textarea ? textarea.value : "";
    const canConfirm =
      !importBusy &&
      importPreviewState === "passed" &&
      importPreviewedText !== null &&
      currentText === importPreviewedText;

    if (confirmBtn) {
      confirmBtn.disabled = !canConfirm;
    }
    if (previewBtn) {
      previewBtn.disabled = importBusy;
    }
    if (uploadBtn) {
      uploadBtn.disabled = importBusy;
    }
    if (dirtyHint) {
      dirtyHint.classList.toggle("hidden", importPreviewState !== "dirty");
    }
  }

  function resetImportFeedbackPanels() {
    showImportModalError("");
    hideCopyTip("concept-issues-copy-tip");
    const previewBox = document.getElementById("concept-import-preview-box");
    const issuesBox = document.getElementById("concept-import-issues-box");
    const previewTbody = document.getElementById("concept-import-preview-tbody");
    const issuesList = document.getElementById("concept-import-issues-list");
    if (previewBox) previewBox.classList.add("hidden");
    if (issuesBox) issuesBox.classList.add("hidden");
    if (previewTbody) previewTbody.innerHTML = "";
    if (issuesList) issuesList.innerHTML = "";
  }

  function openImportModal() {
    showAlert("");
    const modal = document.getElementById("concept-import-modal");
    const textarea = document.getElementById("concept-import-textarea");
    const fileInput = document.getElementById("concept-import-file");
    const fileName = document.getElementById("concept-import-file-name");
    if (!modal || !textarea) return;

    importPreviewState = "idle";
    importPreviewedText = null;
    importIssuesText = "";
    importBusy = false;

    textarea.value = "";
    if (fileInput) fileInput.value = "";
    if (fileName) fileName.textContent = "";

    resetImportFeedbackPanels();
    syncImportModalControls();
    modal.classList.remove("hidden");
    textarea.focus();
  }

  function formatDiffVal(val) {
    if (val === null || val === undefined) {
      return "(无)";
    }
    if (val === "") {
      return '""';
    }
    return String(val);
  }

  function renderImportElementDiffHtml(outcome) {
    if (outcome.action === "UNCHANGED") {
      return `<span class="muted-note">无变化</span>`;
    }

    const lines = [];
    const added = outcome.addedElements || [];
    const removed = outcome.removedElements || [];
    const modified = outcome.modifiedElements || [];

    if (added.length > 0) {
      const label = outcome.action === "CREATED" ? "初始要素" : "新增要素";
      const tags = added.map((k) => `<code class="mono">${esc(k)}</code>`).join("、");
      lines.push(`<div class="concept-diff-line"><span class="badge badge-ok">${label}</span> ${tags}</div>`);
    }

    if (removed.length > 0) {
      const tags = removed.map((k) => `<code class="mono">${esc(k)}</code>`).join("、");
      lines.push(`<div class="concept-diff-line"><span class="badge badge-danger">删除要素</span> ${tags}</div>`);
    }

    modified.forEach((mod) => {
      const fieldItems = (mod.changes || [])
        .map((ch) => {
          const fieldLabel = DIFF_FIELD_LABELS[ch.field] || ch.field;
          return (
            `<li>` +
            `<span class="mono">${esc(fieldLabel)}</span>：` +
            `<span class="concept-diff-old">${esc(formatDiffVal(ch.oldValue))}</span>` +
            ` → ` +
            `<span class="concept-diff-new">${esc(formatDiffVal(ch.newValue))}</span>` +
            `</li>`
          );
        })
        .join("");
      lines.push(
        `<div class="concept-diff-line">` +
          `<div><span class="badge badge-warn">修改要素</span> <span class="concept-diff-elem-title">${esc(mod.elementName)}</span> <span class="mono muted-note">(${esc(mod.elementKey)})</span></div>` +
          `<ul class="concept-diff-fields">${fieldItems}</ul>` +
          `</div>`
      );
    });

    if (lines.length === 0) {
      return `<span class="muted-note">定义句模板或要素顺序变化</span>`;
    }
    return `<div class="concept-diff-group">${lines.join("")}</div>`;
  }

  function renderImportPreviewSuccess(outcomes) {
    const previewBox = document.getElementById("concept-import-preview-box");
    const issuesBox = document.getElementById("concept-import-issues-box");
    const summaryEl = document.getElementById("concept-import-preview-summary");
    const tbody = document.getElementById("concept-import-preview-tbody");
    if (!previewBox || !tbody) return;

    if (issuesBox) issuesBox.classList.add("hidden");
    hideCopyTip("concept-issues-copy-tip");

    const list = outcomes || [];
    const createdCount = list.filter((o) => o.action === "CREATED").length;
    const updatedCount = list.filter((o) => o.action === "UPDATED").length;
    const unchangedCount = list.filter((o) => o.action === "UNCHANGED").length;

    if (summaryEl) {
      summaryEl.textContent = `预览通过（共 ${list.length} 个概念：新建 ${createdCount}，更新 ${updatedCount}，无变化 ${unchangedCount}）`;
    }

    tbody.innerHTML = list
      .map((o) => {
        let actionBadgeCls = "badge-off";
        if (o.action === "CREATED") {
          actionBadgeCls = "badge-info";
        } else if (o.action === "UPDATED") {
          actionBadgeCls = "badge-warn";
        }
        return `
          <tr>
            <td>
              <div class="item-title">${esc(o.name)}</div>
              <div class="item-sub mono">${esc(o.conceptKey)}</div>
            </td>
            <td><span class="badge ${actionBadgeCls} mono">${esc(o.summary)}</span></td>
            <td>${renderImportElementDiffHtml(o)}</td>
          </tr>
        `;
      })
      .join("");

    previewBox.classList.remove("hidden");
  }

  function renderImportIssues(issues, issuesText) {
    const previewBox = document.getElementById("concept-import-preview-box");
    const issuesBox = document.getElementById("concept-import-issues-box");
    const summaryEl = document.getElementById("concept-import-issues-summary");
    const listEl = document.getElementById("concept-import-issues-list");
    if (!issuesBox || !listEl) return;

    if (previewBox) previewBox.classList.add("hidden");
    hideCopyTip("concept-issues-copy-tip");

    const list = issues || [];
    importIssuesText = issuesText || "";

    if (summaryEl) {
      summaryEl.textContent = `校验未通过（共 ${list.length} 个问题）`;
    }

    listEl.innerHTML = list
      .map(
        (iss, idx) =>
          `<li class="concept-import-issue-item">` +
          `<span class="mono muted-note">${idx + 1}.</span> ` +
          `<span class="badge badge-danger">${esc(iss.typeLabel || iss.type)}</span>` +
          `<code class="mono concept-import-issue-loc">${esc(iss.location || "-")}</code>：` +
          `<span>${esc(iss.message)}</span>` +
          `</li>`
      )
      .join("");

    issuesBox.classList.remove("hidden");
  }

  async function postImportEndpoint(path, rawText) {
    const resp = await fetch(API_BASE + path, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ text: rawText })
    });
    const bodyText = await resp.text();
    let data = null;
    try {
      data = bodyText ? JSON.parse(bodyText) : null;
    } catch (_) {
      data = null;
    }
    return { resp, data, bodyText };
  }

  async function runImportPreview() {
    if (importBusy) return;
    const textarea = document.getElementById("concept-import-textarea");
    if (!textarea) return;

    showImportModalError("");
    const snapshotText = textarea.value;
    importBusy = true;
    syncImportModalControls();

    try {
      const path = "/api/concept-io/import/preview";
      const { resp, data } = await postImportEndpoint(path, snapshotText);
      if (!data || typeof data.succeeded !== "boolean") {
        importPreviewState = "failed";
        importPreviewedText = null;
        const msg = (data && data.error) || `POST ${path} -> HTTP ${resp.status}`;
        showImportModalError("预览请求失败：" + msg);
        return;
      }

      if (data.succeeded) {
        renderImportPreviewSuccess(data.outcomes);
        if (textarea.value === snapshotText) {
          importPreviewState = "passed";
          importPreviewedText = snapshotText;
        } else {
          importPreviewState = "dirty";
          importPreviewedText = null;
        }
      } else {
        importPreviewState = "failed";
        importPreviewedText = null;
        renderImportIssues(data.issues, data.issuesText);
      }
    } catch (err) {
      importPreviewState = "failed";
      importPreviewedText = null;
      showImportModalError("预览请求失败：" + err.message);
    } finally {
      importBusy = false;
      syncImportModalControls();
    }
  }

  async function runImportConfirm() {
    const textarea = document.getElementById("concept-import-textarea");
    if (!textarea || importBusy) return;
    if (
      importPreviewState !== "passed" ||
      importPreviewedText === null ||
      textarea.value !== importPreviewedText
    ) {
      syncImportModalControls();
      return;
    }

    showImportModalError("");
    const confirmedText = importPreviewedText;
    importBusy = true;
    syncImportModalControls();

    try {
      const path = "/api/concept-io/import";
      const { resp, data } = await postImportEndpoint(path, confirmedText);
      if (resp.ok && data && data.succeeded) {
        const modal = document.getElementById("concept-import-modal");
        if (modal) modal.classList.add("hidden");

        importPreviewState = "idle";
        importPreviewedText = null;

        showListPanel();
        await loadConceptList();

        const outcomes = data.outcomes || [];
        const changed = outcomes.filter((o) => o.action !== "UNCHANGED");
        const summaryTip =
          changed.length > 0
            ? "导入成功：" + changed.map((o) => `${o.name} ${o.summary}`).join("，")
            : `导入完成：${outcomes.length} 个概念均无变化`;
        showCopyTip("concept-list-copy-tip", summaryTip, 4500);
        return;
      }

      importPreviewState = "failed";
      importPreviewedText = null;
      if (data && Array.isArray(data.issues) && data.issues.length > 0) {
        renderImportIssues(data.issues, data.issuesText);
      } else {
        const msg = (data && data.error) || `POST ${path} -> HTTP ${resp.status}`;
        showImportModalError("确认导入失败：" + msg);
      }
    } catch (err) {
      importPreviewState = "failed";
      importPreviewedText = null;
      showImportModalError("确认导入失败：" + err.message);
    } finally {
      importBusy = false;
      syncImportModalControls();
    }
  }

  function renderHighlightedSentence(template, elements) {
    const elementByKey = new Map();
    (elements || []).forEach((el) => {
      if (!elementByKey.has(el.elementKey)) {
        elementByKey.set(el.elementKey, el);
      }
    });

    const slotRegex = /\{([a-z][a-z0-9_]*)\}/g;
    let html = "";
    let lastIndex = 0;
    let match;

    while ((match = slotRegex.exec(template || "")) !== null) {
      if (match.index > lastIndex) {
        html += esc(template.slice(lastIndex, match.index));
      }
      const slotKey = match[1];
      const elem = elementByKey.get(slotKey);
      if (elem) {
        html += `<mark class="concept-slot-highlight" title="槽位 {${esc(slotKey)}}">${esc(elem.name)}</mark>`;
      } else {
        html += `<span class="concept-slot-missing">${esc(match[0])}</span>`;
      }
      lastIndex = slotRegex.lastIndex;
    }
    if (template && lastIndex < template.length) {
      html += esc(template.slice(lastIndex));
    }
    return html;
  }

  async function openConceptDetail(conceptKey, versionNo) {
    showAlert("");
    hideCopyTip("concept-detail-copy-tip");
    if (activeSubtab !== "list") {
      switchSubtab("list", true);
    }

    const versions = (await apiGet(`/api/concepts/${encodeURIComponent(conceptKey)}/versions`)) || [];
    const targetVersion =
      versionNo != null
        ? Number(versionNo)
        : versions.length > 0
          ? versions[0].versionNo
          : 1;

    const detail = await apiGet(
      `/api/concepts/${encodeURIComponent(conceptKey)}/versions/${targetVersion}`
    );

    currentDetail = { conceptKey: detail.conceptKey, versionNo: detail.versionNo };
    renderConceptDetail(detail, versions);

    document.getElementById("concept-list-panel").classList.add("hidden");
    document.getElementById("concept-detail-panel").classList.remove("hidden");
  }

  function renderConceptDetail(detail, versions) {
    document.getElementById("concept-detail-name").textContent = detail.name;
    document.getElementById("concept-detail-key").textContent = detail.conceptKey;

    const latestVersionNo = versions.length > 0 ? versions[0].versionNo : detail.versionNo;
    const versionSelect = document.getElementById("concept-detail-version-select");
    versionSelect.innerHTML = versions
      .map((v) => {
        const latestTag = v.versionNo === latestVersionNo ? " (最新)" : "";
        return `<option value="${v.versionNo}">v${v.versionNo}${latestTag}</option>`;
      })
      .join("");
    versionSelect.value = String(detail.versionNo);

    const metaNote = detail.changeNote
      ? `保存时间：${fmtTime(detail.createdAt)} · 变更说明：${detail.changeNote}`
      : `保存时间：${fmtTime(detail.createdAt)}`;
    document.getElementById("concept-detail-meta").textContent = metaNote;

    // 1. 定义句（要素名称高亮）
    document.getElementById("concept-detail-sentence").innerHTML = renderHighlightedSentence(
      detail.template,
      detail.elements
    );
    document.getElementById("concept-detail-template").textContent = detail.template || "";

    // 2. 要素表
    const elemTbody = document.getElementById("concept-detail-elements-tbody");
    if (!detail.elements || !detail.elements.length) {
      elemTbody.innerHTML = `<tr><td colspan="6" class="muted-note">该版本暂无要素</td></tr>`;
    } else {
      elemTbody.innerHTML = detail.elements
        .map((el) => {
          const isLinked = el.kind === "LINKED";
          const kindBadge = isLinked
            ? `<span class="badge badge-info">链接 (LINKED)</span>`
            : `<span class="badge badge-off">描述 (DESCRIBED)</span>`;

          let tailCellHtml;
          if (isLinked) {
            const label = `${el.childConceptName || el.childConceptKey} v${el.childVersionNo}`;
            tailCellHtml = `<button type="button" class="link-jump-btn" data-jump-concept="${esc(el.childConceptKey)}" data-jump-version="${el.childVersionNo}">${esc(label)}</button>`;
          } else {
            const meta = TERMINATION_LABELS[el.termination] || {
              text: el.termination || "-",
              cls: "badge-off"
            };
            tailCellHtml = `<span class="badge ${meta.cls}">${esc(meta.text)}</span>`;
          }

          return `
            <tr>
              <td class="item-title">${esc(el.name)}</td>
              <td class="mono">${esc(el.elementKey)}</td>
              <td>${kindBadge}</td>
              <td>${esc(el.description ?? "-")}</td>
              <td>${esc(el.criterion ?? "-")}</td>
              <td>${tailCellHtml}</td>
            </tr>
          `;
        })
        .join("");
    }

    // 3. 校验结果
    const validationBox = document.getElementById("concept-detail-validation");
    const issues = detail.validationIssues || [];
    if (issues.length === 0) {
      validationBox.innerHTML = `<span class="badge badge-ok">通过</span> <span class="muted-note">结构校验（V1～V6）无问题</span>`;
    } else {
      const itemsHtml = issues
        .map(
          (iss) =>
            `<li><span class="badge badge-danger mono">${esc(iss.rule)}</span> ${esc(iss.message)}</li>`
        )
        .join("");
      validationBox.innerHTML = `
        <div class="validation-summary"><span class="badge badge-danger">${issues.length} 个问题</span></div>
        <ul class="validation-issue-list">${itemsHtml}</ul>
      `;
    }

    // 4. 被以下上层链接
    const refBox = document.getElementById("concept-detail-referenced-by");
    const refs = detail.referencedBy || [];
    if (refs.length === 0) {
      refBox.innerHTML = `<span class="muted-note">暂无上层概念链接此版本</span>`;
    } else {
      refBox.innerHTML = refs
        .map((ref) => {
          const label = `${ref.conceptName} v${ref.versionNo}`;
          return `<button type="button" class="link-jump-btn" data-jump-concept="${esc(ref.conceptKey)}" data-jump-version="${ref.versionNo}">${esc(label)}</button>`;
        })
        .join("");
    }

    // 5. 版本历史
    const verTbody = document.getElementById("concept-detail-versions-tbody");
    if (!versions.length) {
      verTbody.innerHTML = `<tr><td colspan="3" class="muted-note">暂无版本记录</td></tr>`;
    } else {
      verTbody.innerHTML = versions
        .map((v) => {
          const isCurrent = v.versionNo === detail.versionNo;
          const currentMark = isCurrent
            ? ` <span class="badge badge-info">当前查看</span>`
            : "";
          const versionCell = isCurrent
            ? `<span class="mono item-title">v${v.versionNo}</span>${currentMark}`
            : `<button type="button" class="link-jump-btn mono" data-jump-concept="${esc(detail.conceptKey)}" data-jump-version="${v.versionNo}">v${v.versionNo}</button>`;
          return `
            <tr>
              <td>${versionCell}</td>
              <td class="mono">${esc(fmtTime(v.createdAt))}</td>
              <td>${esc(v.changeNote || "-")}</td>
            </tr>
          `;
        })
        .join("");
    }
  }

  async function loadAndRenderTreeSection() {
    if (!concepts.length) {
      await loadConceptList();
    }
    const rootSelect = document.getElementById("concept-tree-root-select");
    const versionSelect = document.getElementById("concept-tree-version-select");
    const container = document.getElementById("concept-tree-container");

    if (!concepts.length) {
      rootSelect.innerHTML = `<option value="">暂无概念</option>`;
      versionSelect.innerHTML = `<option value="">-</option>`;
      container.innerHTML = `<div class="muted-note">暂无可展示的概念拆解树</div>`;
      return;
    }

    if (!concepts.some((c) => c.conceptKey === treeRootKey)) {
      const goalConcept = concepts.find((c) => c.conceptKey === "goal");
      treeRootKey = goalConcept ? goalConcept.conceptKey : concepts[0].conceptKey;
      treeVersionNo = null;
    }

    rootSelect.innerHTML = concepts
      .map((c) => `<option value="${esc(c.conceptKey)}">${esc(c.name)} (${esc(c.conceptKey)})</option>`)
      .join("");
    rootSelect.value = treeRootKey;

    await syncTreeVersionsAndRender(treeVersionNo);
  }

  async function syncTreeVersionsAndRender(preferredVersionNo) {
    const versionSelect = document.getElementById("concept-tree-version-select");
    treeVersions =
      (await apiGet(`/api/concepts/${encodeURIComponent(treeRootKey)}/versions`)) || [];

    if (!treeVersions.length) {
      versionSelect.innerHTML = `<option value="">-</option>`;
      document.getElementById("concept-tree-container").innerHTML =
        `<div class="muted-note">该概念暂无版本</div>`;
      return;
    }

    const latestNo = treeVersions[0].versionNo;
    const validPreferred =
      preferredVersionNo != null && treeVersions.some((v) => v.versionNo === Number(preferredVersionNo))
        ? Number(preferredVersionNo)
        : latestNo;
    treeVersionNo = validPreferred;

    versionSelect.innerHTML = treeVersions
      .map((v) => {
        const tag = v.versionNo === latestNo ? " (最新)" : "";
        return `<option value="${v.versionNo}">v${v.versionNo}${tag}</option>`;
      })
      .join("");
    versionSelect.value = String(treeVersionNo);

    await renderDecompositionTree(treeRootKey, treeVersionNo);
  }

  async function renderDecompositionTree(conceptKey, versionNo) {
    const container = document.getElementById("concept-tree-container");
    try {
      const tree = await apiGet(
        `/api/concepts/${encodeURIComponent(conceptKey)}/versions/${versionNo}/tree`
      );
      const linesHtml = [];
      linesHtml.push(
        `<div class="concept-tree-node concept-tree-root" style="--tree-depth: 0;">` +
          `<button type="button" class="tree-node-link root-link" data-jump-concept="${esc(tree.conceptKey)}" data-jump-version="${tree.versionNo}">${esc(tree.name)}</button>` +
          `<span class="tree-ver-tag mono">v${tree.versionNo}</span>` +
          `</div>`
      );
      appendTreeNodesHtml(tree.children || [], 1, linesHtml);
      container.innerHTML = linesHtml.join("");
    } catch (err) {
      container.innerHTML = `<div class="req-block call-log-error"><div class="req-block-text">无法展开拆解树：${esc(err.message)}</div></div>`;
    }
  }

  function appendTreeNodesHtml(nodes, depth, linesHtml) {
    nodes.forEach((node) => {
      const isLinked = Boolean(node.childConceptKey);
      if (isLinked) {
        linesHtml.push(
          `<div class="concept-tree-node" style="--tree-depth: ${depth};">` +
            `<button type="button" class="tree-node-link" data-jump-concept="${esc(node.childConceptKey)}" data-jump-version="${node.childVersionNo}" title="点击查看 ${esc(node.childConceptName || node.childConceptKey)} v${node.childVersionNo} 详情">${esc(node.name)}</button>` +
            `<span class="tree-ver-tag mono">${esc(node.childConceptName || node.childConceptKey)} v${node.childVersionNo} ↗</span>` +
            `</div>`
        );
        appendTreeNodesHtml(node.children || [], depth + 1, linesHtml);
      } else {
        const suffix = TREE_TERMINATION_SUFFIX[node.termination] ?? "";
        const suffixHtml = suffix
          ? `<span class="tree-termination-note">${esc(suffix)}</span>`
          : "";
        linesHtml.push(
          `<div class="concept-tree-node" style="--tree-depth: ${depth};">` +
            `<span class="tree-leaf-name">${esc(node.name)}</span>${suffixHtml}` +
            `</div>`
        );
      }
    });
  }

  function bindEventsOnce() {
    if (initialized) return;
    initialized = true;

    document.querySelectorAll("#tab-concepts [data-concept-subtab]").forEach((btn) => {
      btn.addEventListener("click", () => {
        showAlert("");
        switchSubtab(btn.getAttribute("data-concept-subtab"), true);
      });
    });

    const tbody = document.getElementById("concepts-tbody");
    if (tbody) {
      tbody.addEventListener("click", (e) => {
        const row = e.target.closest("tr[data-concept-key]");
        if (!row) return;
        const key = row.getAttribute("data-concept-key");
        const ver = Number(row.getAttribute("data-version-no"));
        openConceptDetail(key, ver).catch((err) => showAlert("加载概念详情失败：" + err.message));
      });
    }

    const backBtn = document.getElementById("btn-concept-back");
    if (backBtn) {
      backBtn.addEventListener("click", () => {
        showAlert("");
        showListPanel();
      });
    }

    const importBtn = document.getElementById("btn-concept-import");
    if (importBtn) {
      importBtn.addEventListener("click", () => {
        openImportModal();
      });
    }

    const importUploadBtn = document.getElementById("btn-concept-import-upload");
    const importFileInput = document.getElementById("concept-import-file");
    if (importUploadBtn && importFileInput) {
      importUploadBtn.addEventListener("click", () => {
        if (importBusy) return;
        importFileInput.click();
      });
      importFileInput.addEventListener("change", async () => {
        const file = importFileInput.files && importFileInput.files[0];
        if (!file) return;
        try {
          const text = await file.text();
          const textarea = document.getElementById("concept-import-textarea");
          const fileNameEl = document.getElementById("concept-import-file-name");
          if (textarea) {
            textarea.value = text;
          }
          if (fileNameEl) {
            fileNameEl.textContent = `已加载文件：${file.name}`;
          }
          importPreviewState = "idle";
          importPreviewedText = null;
          resetImportFeedbackPanels();
          syncImportModalControls();
        } catch (err) {
          showImportModalError("读取上传文件失败：" + err.message);
        } finally {
          importFileInput.value = "";
        }
      });
    }

    const importTextarea = document.getElementById("concept-import-textarea");
    if (importTextarea) {
      importTextarea.addEventListener("input", () => {
        if (importPreviewState === "passed" && importTextarea.value !== importPreviewedText) {
          importPreviewState = "dirty";
          importPreviewedText = null;
        }
        syncImportModalControls();
      });
    }

    const importPreviewBtn = document.getElementById("btn-concept-import-preview");
    if (importPreviewBtn) {
      importPreviewBtn.addEventListener("click", () => {
        runImportPreview();
      });
    }

    const importConfirmBtn = document.getElementById("btn-concept-import-confirm");
    if (importConfirmBtn) {
      importConfirmBtn.addEventListener("click", () => {
        runImportConfirm();
      });
    }

    const copyIssuesBtn = document.getElementById("btn-concept-copy-issues");
    if (copyIssuesBtn) {
      copyIssuesBtn.addEventListener("click", () => {
        if (!importIssuesText) return;
        writeTextToClipboardOrFallback(
          importIssuesText,
          "concept-issues-copy-tip",
          "复制问题 · 修正提示"
        ).catch((err) => showImportModalError("复制问题失败：" + err.message));
      });
    }

    const exportAllBtn = document.getElementById("btn-concept-export-all");
    if (exportAllBtn) {
      exportAllBtn.addEventListener("click", () => {
        downloadExportJson(null).catch((err) => showAlert("导出全部概念失败：" + err.message));
      });
    }

    const copyAiAllBtn = document.getElementById("btn-concept-copy-ai-all");
    if (copyAiAllBtn) {
      copyAiAllBtn.addEventListener("click", () => {
        copyAiPromptPack(null, "concept-list-copy-tip").catch((err) =>
          showAlert("生成 AI 提示包失败：" + err.message)
        );
      });
    }

    const exportOneBtn = document.getElementById("btn-concept-export-one");
    if (exportOneBtn) {
      exportOneBtn.addEventListener("click", () => {
        if (!currentDetail) return;
        downloadExportJson(currentDetail.conceptKey).catch((err) =>
          showAlert("导出概念失败：" + err.message)
        );
      });
    }

    const copyAiOneBtn = document.getElementById("btn-concept-copy-ai-one");
    if (copyAiOneBtn) {
      copyAiOneBtn.addEventListener("click", () => {
        if (!currentDetail) return;
        copyAiPromptPack(currentDetail.conceptKey, "concept-detail-copy-tip").catch((err) =>
          showAlert("生成 AI 提示包失败：" + err.message)
        );
      });
    }

    const detailVerSelect = document.getElementById("concept-detail-version-select");
    if (detailVerSelect) {
      detailVerSelect.addEventListener("change", () => {
        if (!currentDetail) return;
        const nextVer = Number(detailVerSelect.value);
        openConceptDetail(currentDetail.conceptKey, nextVer).catch((err) =>
          showAlert("切换版本失败：" + err.message)
        );
      });
    }

    const tabConceptsEl = document.getElementById("tab-concepts");
    if (tabConceptsEl) {
      tabConceptsEl.addEventListener("click", (e) => {
        const jumpBtn = e.target.closest("[data-jump-concept]");
        if (!jumpBtn) return;
        const targetConcept = jumpBtn.getAttribute("data-jump-concept");
        const targetVer = Number(jumpBtn.getAttribute("data-jump-version"));
        if (!targetConcept || !targetVer) return;
        openConceptDetail(targetConcept, targetVer).catch((err) =>
          showAlert("跳转概念版本详情失败：" + err.message)
        );
      });
    }

    const treeRootSelect = document.getElementById("concept-tree-root-select");
    if (treeRootSelect) {
      treeRootSelect.addEventListener("change", () => {
        showAlert("");
        treeRootKey = treeRootSelect.value;
        treeVersionNo = null;
        syncTreeVersionsAndRender(null).catch((err) =>
          showAlert("加载拆解树失败：" + err.message)
        );
      });
    }

    const treeVerSelect = document.getElementById("concept-tree-version-select");
    if (treeVerSelect) {
      treeVerSelect.addEventListener("change", () => {
        showAlert("");
        treeVersionNo = Number(treeVerSelect.value);
        renderDecompositionTree(treeRootKey, treeVersionNo).catch((err) =>
          showAlert("加载拆解树失败：" + err.message)
        );
      });
    }
  }

  async function refresh() {
    bindEventsOnce();
    await loadConceptList();
    if (activeSubtab === "list" && currentDetail) {
      await openConceptDetail(currentDetail.conceptKey, currentDetail.versionNo);
    } else if (activeSubtab === "tree") {
      await loadAndRenderTreeSection();
    }
  }

  function activate(subtabName) {
    bindEventsOnce();
    const target = subtabName && CONCEPT_SUBTABS.has(subtabName) ? subtabName : activeSubtab;
    switchSubtab(target, true, false);
    loadConceptList()
      .then(() => {
        if (activeSubtab === "list" && currentDetail) {
          return openConceptDetail(currentDetail.conceptKey, currentDetail.versionNo);
        }
        if (activeSubtab === "tree") {
          return loadAndRenderTreeSection();
        }
        return null;
      })
      .catch((err) => showAlert("加载概念定义失败：" + err.message));
  }

  window.BatonConcepts = {
    activate,
    refresh
  };
})();
