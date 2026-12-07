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

  let initialized = false;
  let activeSubtab = "list";
  let concepts = [];
  let currentDetail = null; // { conceptKey, versionNo }
  let treeRootKey = "goal";
  let treeVersionNo = null;
  let treeVersions = [];
  const copyTipTimers = new Map();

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

  function showCopyTip(tipId, text) {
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
    }, 2500);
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

  function openAiPackFallbackModal(packText) {
    const modal = document.getElementById("ai-pack-modal");
    const textarea = document.getElementById("ai-pack-modal-textarea");
    if (!modal || !textarea) return;
    textarea.value = packText;
    modal.classList.remove("hidden");
    textarea.focus();
    textarea.select();
  }

  async function copyAiPromptPack(conceptKey, tipId) {
    showAlert("");
    const path = `/api/concept-io/ai-pack${buildConceptIoQuery(conceptKey)}`;
    const resp = await fetch(API_BASE + path);
    if (!resp.ok) {
      throw new Error(await extractErrorMessage(resp, "GET", path));
    }
    const packText = await resp.text();

    let copied = false;
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      try {
        await navigator.clipboard.writeText(packText);
        copied = true;
      } catch (_) {
        copied = false;
      }
    }

    if (copied) {
      showCopyTip(tipId, "已复制");
    } else {
      openAiPackFallbackModal(packText);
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
