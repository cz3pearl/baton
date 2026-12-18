(function () {
  const API_BASE = window.location.protocol.startsWith("http")
    ? ""
    : "http://localhost:8080";

  let allTypes = [];
  let activeSubtab = "types"; // "types" | "designs"
  let currentView = "list"; // "list" | "detail"
  let currentDetail = null;
  let currentVersionHistory = [];
  let pendingDeprecateTarget = null;
  const expandedTypeDescIds = new Set();

  const CONCEPT_MODAL_IDS = [
    "ai-pack-modal",
    "tl-create-design-modal",
    "tl-create-draft-modal",
    "tl-delete-draft-modal",
    "tl-abandon-design-modal",
    "tl-unsaved-confirm-modal",
    "tl-finalize-preview-modal",
    "tl-direct-finalize-modal",
    "tl-import-design-modal",
    "tl-deprecate-modal"
  ];
  const CONCEPT_MODAL_ID_SET = new Set(CONCEPT_MODAL_IDS);

  function esc(val) {
    return String(val ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  /**
   * 按库内原样输出的时间字符串（yyyy-MM-ddTHH:mm:ss）仅将分隔符 T 换为空格显示，不做任何 Date 时区换算。
   */
  function fmtStoredTime(val) {
    if (!val) return "-";
    return String(val).replace("T", " ");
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

  function hideAllConceptToasts() {
    document.querySelectorAll("#tab-concepts .tl-toast-ok").forEach((el) => {
      el.classList.add("hidden");
      el.textContent = "";
    });
  }

  function clearConceptToast(toastId) {
    const el = document.getElementById(toastId);
    if (!el) return;
    el.classList.add("hidden");
    el.textContent = "";
  }

  function showConceptToast(toastId, msg) {
    hideAllConceptToasts();
    if (!toastId || !msg) return;
    const el = document.getElementById(toastId);
    if (!el) return;
    el.textContent = msg;
    el.classList.remove("hidden");
    el.scrollIntoView({ behavior: "instant", block: "nearest" });
  }

  function getModalTabbableElements(dialogEl) {
    if (!dialogEl) return [];
    const candidates = dialogEl.querySelectorAll(
      'a[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]'
    );
    return Array.from(candidates).filter((el) => {
      if (!el || el.matches(":disabled") || el.tabIndex < 0) {
        return false;
      }
      if (el.closest(".hidden")) {
        return false;
      }
      const closedDetails = el.closest("details:not([open])");
      if (closedDetails && closedDetails.querySelector(":scope > summary") !== el) {
        return false;
      }
      let cur = el;
      while (cur && cur !== document.body) {
        const st = window.getComputedStyle(cur);
        if (st.display === "none" || st.visibility === "hidden") {
          return false;
        }
        cur = cur.parentElement;
      }
      const rect = el.getBoundingClientRect();
      return rect.width > 0 && rect.height > 0;
    });
  }

  function getActiveConceptModalDialog() {
    const visibleBackdrops = document.querySelectorAll(".modal-backdrop:not(.hidden)");
    let activeBackdrop = null;
    for (const el of visibleBackdrops) {
      if (CONCEPT_MODAL_ID_SET.has(el.id) && el.offsetWidth > 0 && el.offsetHeight > 0) {
        activeBackdrop = el;
      }
    }
    return activeBackdrop ? activeBackdrop.querySelector(".modal") : null;
  }

  function openConceptModal(modalId) {
    const backdrop = document.getElementById(modalId);
    if (!backdrop) return;
    backdrop.classList.remove("hidden");
    const dialogEl = backdrop.querySelector(".modal");
    if (!dialogEl) return;
    const tabbable = getModalTabbableElements(dialogEl);
    if (tabbable.length > 0) {
      tabbable[0].focus({ preventScroll: true });
    } else {
      if (!dialogEl.hasAttribute("tabindex")) {
        dialogEl.setAttribute("tabindex", "-1");
      }
      dialogEl.focus({ preventScroll: true });
    }
  }

  function handleConceptModalKeydown(e) {
    if (e.key !== "Tab") return;
    const dialogEl = getActiveConceptModalDialog();
    if (!dialogEl) return;

    const tabbable = getModalTabbableElements(dialogEl);
    if (tabbable.length === 0) {
      e.preventDefault();
      if (!dialogEl.hasAttribute("tabindex")) {
        dialogEl.setAttribute("tabindex", "-1");
      }
      dialogEl.focus({ preventScroll: true });
      return;
    }

    const first = tabbable[0];
    const last = tabbable[tabbable.length - 1];
    const active = document.activeElement;

    if (!active || active === dialogEl || !dialogEl.contains(active)) {
      e.preventDefault();
      (e.shiftKey ? last : first).focus({ preventScroll: true });
      return;
    }

    if (e.shiftKey) {
      if (active === first) {
        e.preventDefault();
        last.focus({ preventScroll: true });
        return;
      }
      if (!tabbable.includes(active)) {
        const pos = active.compareDocumentPosition(first);
        if ((pos & Node.DOCUMENT_POSITION_FOLLOWING) !== 0 || active.contains(first)) {
          e.preventDefault();
          last.focus({ preventScroll: true });
        }
      }
      return;
    }

    if (active === last) {
      e.preventDefault();
      first.focus({ preventScroll: true });
      return;
    }
    if (!tabbable.includes(active)) {
      const pos = last.compareDocumentPosition(active);
      if ((pos & Node.DOCUMENT_POSITION_FOLLOWING) !== 0) {
        e.preventDefault();
        first.focus({ preventScroll: true });
      }
    }
  }

  async function apiGet(path) {
    const resp = await fetch(API_BASE + path, {
      method: "GET",
      headers: { Accept: "application/json" }
    });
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
      throw new Error(message);
    }
    return data;
  }

  async function apiPost(path, bodyObj) {
    const resp = await fetch(API_BASE + path, {
      method: "POST",
      headers: {
        Accept: "application/json",
        "Content-Type": "application/json;charset=UTF-8"
      },
      body: JSON.stringify(bodyObj)
    });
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
      throw new Error(message);
    }
    return data;
  }

  function categoryBadgeHtml(category) {
    if (category === "已定稿") {
      return `<span class="badge badge-ok">已定稿</span>`;
    }
    if (category === "只有草稿") {
      return `<span class="badge badge-warn">只有草稿</span>`;
    }
    return `<span class="badge badge-off">内置</span>`;
  }

  function syncResetButtonState() {
    const catEl = document.getElementById("tl-filter-category");
    const kwEl = document.getElementById("tl-filter-keyword");
    const resetBtn = document.getElementById("btn-tl-filter-reset");
    if (!catEl || !kwEl || !resetBtn) return;
    const hasFilter = catEl.value !== "" || kwEl.value.trim() !== "";
    resetBtn.disabled = !hasFilter;
  }

  function getFilteredTypes() {
    const catEl = document.getElementById("tl-filter-category");
    const kwEl = document.getElementById("tl-filter-keyword");
    const cat = catEl ? catEl.value : "";
    const kw = kwEl ? kwEl.value.trim().toLowerCase() : "";

    return allTypes.filter((row) => {
      if (cat && row.category !== cat) {
        return false;
      }
      if (kw) {
        const idMatch = (row.identifier || "").toLowerCase().includes(kw);
        const nameMatch = (row.name || "").toLowerCase().includes(kw);
        const descMatch = (row.description || "").toLowerCase().includes(kw);
        if (!idMatch && !nameMatch && !descMatch) {
          return false;
        }
      }
      return true;
    });
  }

  function renderTypeList() {
    syncResetButtonState();
    const filtered = getFilteredTypes();
    const countEl = document.getElementById("tl-list-count");
    if (countEl) {
      countEl.textContent = `显示 ${filtered.length} / ${allTypes.length} 个类型`;
    }

    const tbody = document.getElementById("tl-types-tbody");
    if (!tbody) return;

    if (!filtered.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="muted-note">没有匹配筛选条件的类型</td></tr>`;
      return;
    }

    tbody.innerHTML = filtered
      .map((row) => {
        const isDescExpanded = expandedTypeDescIds.has(row.identifier);
        const descHtml = row.description
          ? `<div class="item-sub tl-row-desc${isDescExpanded ? " tl-row-desc-expanded" : ""}" title="${esc(row.description)}">${esc(row.description)}</div>` +
            `<button type="button" class="btn btn-sm tl-desc-toggle-btn${isDescExpanded ? "" : " hidden"}" data-action="toggle-type-desc" data-key="${esc(row.identifier)}">${isDescExpanded ? "收起全文" : "展开全文"}</button>`
          : "";

        let latestVerHtml = `<span class="muted-note">-</span>`;
        if (row.latest_version !== undefined && row.latest_version !== null) {
          const depBadge = row.deprecated
            ? ` <span class="badge badge-off">不再推荐</span>`
            : "";
          latestVerHtml = `<span class="mono">@${esc(row.latest_version)}</span>${depBadge}`;
        }

        const draftHtml = row.has_draft
          ? `<span class="badge badge-warn">草稿</span> <span class="tl-draft-design">${esc(row.draft_design || "")}</span>`
          : `<span class="muted-note">-</span>`;

        let outdatedHtml = `<span class="muted-note">-</span>`;
        if (row.category === "已定稿") {
          outdatedHtml = row.outdated
            ? `<span class="badge badge-warn">落后</span>`
            : `<span class="badge badge-ok">最新</span>`;
        }

        return `
          <tr class="clickable-row" data-clickable="true" data-action="open-type" data-key="${esc(row.identifier)}">
            <td class="mono">${esc(row.identifier)}</td>
            <td>
              <div class="tl-row-name">${esc(row.name)}</div>
              ${descHtml}
            </td>
            <td>${categoryBadgeHtml(row.category)}</td>
            <td>${latestVerHtml}</td>
            <td>${draftHtml}</td>
            <td>${outdatedHtml}</td>
          </tr>
        `;
      })
      .join("");
    syncTypeListDescOverflowButtons();
  }

  function syncTypeListDescOverflowButtons() {
    const listPanel = document.getElementById("tl-list-panel");
    const tbody = document.getElementById("tl-types-tbody");
    if (!listPanel || !tbody || listPanel.closest(".hidden")) {
      return;
    }
    tbody.querySelectorAll("tr[data-action='open-type']").forEach((tr) => {
      const typeId = tr.getAttribute("data-key");
      const descEl = tr.querySelector(".tl-row-desc");
      const btnEl = tr.querySelector("button[data-action='toggle-type-desc']");
      if (!descEl || !btnEl) return;
      const isExpanded = expandedTypeDescIds.has(typeId);
      if (isExpanded) {
        descEl.classList.add("tl-row-desc-expanded");
        btnEl.textContent = "收起全文";
        btnEl.classList.remove("hidden");
      } else {
        descEl.classList.remove("tl-row-desc-expanded");
        btnEl.textContent = "展开全文";
        const isOverflowing = descEl.scrollWidth > descEl.clientWidth;
        btnEl.classList.toggle("hidden", !isOverflowing);
      }
    });
  }

  async function loadTypeList() {
    const data = await apiGet("/api/type-library/types");
    allTypes = Array.isArray(data && data.types) ? data.types : [];
    renderTypeList();
  }

  function showListPanel() {
    currentView = "list";
    clearConceptToast("tl-detail-toast");
    document.getElementById("tl-list-panel").classList.remove("hidden");
    document.getElementById("tl-detail-panel").classList.add("hidden");
    syncTypeListDescOverflowButtons();
  }

  function showDetailPanel() {
    currentView = "detail";
    document.getElementById("tl-list-panel").classList.add("hidden");
    document.getElementById("tl-detail-panel").classList.remove("hidden");
  }

  function encodeDetailQuery(targetSpec) {
    const params = new URLSearchParams();
    params.set("name", targetSpec.name);
    if (targetSpec.view) {
      params.set("view", targetSpec.view);
    }
    return "/api/type-library/types/detail?" + params.toString();
  }

  function buildJumpButtonHtml(targetText, labelSuffix, jumpName, jumpView) {
    const keyAttr = jumpView ? `${jumpName}#${jumpView}` : jumpName;
    const viewAttr = jumpView ? ` data-tl-view="${esc(jumpView)}"` : "";
    const suffixHtml = labelSuffix ? ` · ${esc(labelSuffix)}` : "";
    return `<button type="button" class="link-jump-btn" data-action="jump-type" data-key="${esc(keyAttr)}" data-tl-name="${esc(jumpName)}"${viewAttr}><span class="mono">${esc(targetText)}</span>${suffixHtml}</button>`;
  }

  function renderMemberTypeRefHtml(typeText, dependenciesMap, allowJump) {
    if (!typeText) {
      return `<span class="muted-note">-</span>`;
    }
    if (typeText.startsWith("{") && typeText.endsWith("}")) {
      return `<code class="tl-dynamic-type">${esc(typeText)}</code> <span class="muted-note">（动态类型）</span>`;
    }
    if (!allowJump) {
      return `<code>${esc(typeText)}</code>`;
    }
    if (typeText.startsWith("def/core/")) {
      return buildJumpButtonHtml(typeText, null, typeText, null);
    }
    const dep = dependenciesMap ? dependenciesMap.get(typeText) : null;
    if (!dep) {
      return `<code>${esc(typeText)}</code>`;
    }
    if (!dep.exists) {
      return `<code>${esc(typeText)}</code> <span class="badge badge-off">尚未建草稿</span>`;
    }
    if (dep.version !== undefined && dep.version !== null) {
      return buildJumpButtonHtml(dep.target, dep.name || null, dep.target, null);
    }
    const jumpView = dep.has_draft ? "draft" : null;
    return buildJumpButtonHtml(dep.target, dep.name || null, dep.identifier, jumpView);
  }

  function buildParamsBlockHtml(params, dependenciesMap, allowJump, tbodyIdAttr) {
    const list = Array.isArray(params) ? params : [];
    if (!list.length) {
      return `<div class="concept-card-box muted-note">无依据参数</div>`;
    }
    const rowsHtml = list
      .map(
        (p, idx) => `
          <tr>
            <td class="mono">${idx + 1}</td>
            <td>${esc(p.name)}</td>
            <td class="mono">$${esc(p.identifier)}</td>
            <td>${esc(p.quantity)}</td>
            <td>${renderMemberTypeRefHtml(p.type, dependenciesMap, allowJump)}</td>
          </tr>
        `
      )
      .join("");
    const idAttr = tbodyIdAttr ? ` id="${esc(tbodyIdAttr)}"` : "";
    return `
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>#</th>
              <th>名称</th>
              <th>标识符</th>
              <th>数量</th>
              <th>类型</th>
            </tr>
          </thead>
          <tbody${idAttr}>${rowsHtml}</tbody>
        </table>
      </div>
    `;
  }

  function buildFieldsBlockHtml(fields, dependenciesMap, allowJump, tbodyIdAttr) {
    const list = Array.isArray(fields) ? fields : [];
    const fieldRowsHtml = list
      .map((f, idx) => {
        let qtyText = esc(f.quantity);
        if (f.quantity === "列表" && f.list_spec) {
          const minItems = f.list_spec.min_items;
          const maxPart =
            f.list_spec.max_items !== undefined && f.list_spec.max_items !== null
              ? `最多 ${esc(f.list_spec.max_items)} 项`
              : "不限最多";
          qtyText = `列表（至少 ${esc(minItems)} 项，${maxPart}）`;
        }

        let typeOrRefHtml;
        if (f.ref_target) {
          typeOrRefHtml = `<span>引用 <code>{${esc(f.ref_target)}}</code></span>`;
        } else {
          typeOrRefHtml = renderMemberTypeRefHtml(f.type, dependenciesMap, allowJump);
        }

        const args = Array.isArray(f.arguments) ? f.arguments : [];
        const argsHtml = args.length
          ? `<ul class="tl-compact-list">${args
              .map((a) => `<li><code class="mono">${esc(a.param)} = ${esc(a.value)}</code></li>`)
              .join("")}</ul>`
          : `<span class="muted-note">-</span>`;

        const descHtml = f.description ? esc(f.description) : `<span class="muted-note">-</span>`;

        const fChecks = Array.isArray(f.field_checks) ? f.field_checks : [];
        const fChecksHtml = fChecks.length
          ? `<ul class="tl-compact-list">${fChecks
              .map(
                (fc, cIdx) =>
                  `<li><span class="badge badge-off">字段校验${cIdx + 1} · ${esc(fc.scope)} · ${esc(fc.form)}</span> <code>${esc(fc.content)}</code></li>`
              )
              .join("")}</ul>`
          : `<span class="muted-note">-</span>`;

        return `
          <tr>
            <td class="mono">${idx + 1}</td>
            <td>${esc(f.name)}</td>
            <td class="mono">${esc(f.identifier)}</td>
            <td>${qtyText}</td>
            <td>${typeOrRefHtml}</td>
            <td>${argsHtml}</td>
            <td>${descHtml}</td>
            <td>${fChecksHtml}</td>
          </tr>
        `;
      })
      .join("");
    const idAttr = tbodyIdAttr ? ` id="${esc(tbodyIdAttr)}"` : "";
    return `
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>#</th>
              <th>名称</th>
              <th>标识符</th>
              <th>数量 / 列表规格</th>
              <th>类型 / 引用目标</th>
              <th>传参</th>
              <th>描述</th>
              <th>字段校验</th>
            </tr>
          </thead>
          <tbody${idAttr}>${fieldRowsHtml}</tbody>
        </table>
      </div>
    `;
  }

  function buildTypeChecksBlockHtml(typeChecks, tbodyIdAttr) {
    const list = Array.isArray(typeChecks) ? typeChecks : [];
    if (!list.length) {
      return `<div class="concept-card-box muted-note">无类型校验</div>`;
    }
    const tcRows = list
      .map(
        (tc, idx) => `
          <tr>
            <td class="mono">类型校验${idx + 1}</td>
            <td><span class="badge badge-off">${esc(tc.form)}</span></td>
            <td><code>${esc(tc.content)}</code></td>
          </tr>
        `
      )
      .join("");
    const idAttr = tbodyIdAttr ? ` id="${esc(tbodyIdAttr)}"` : "";
    return `
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>序号</th>
              <th>写法</th>
              <th>内容</th>
            </tr>
          </thead>
          <tbody${idAttr}>${tcRows}</tbody>
        </table>
      </div>
    `;
  }

  /**
   * 供 2.9a 保存前核验（B14）与底稿核验（B12）复用的 2.8 结构化定义视图（B4 定义句 + B5 依据参数 + B6 字段 + B7 类型校验）。
   */
  function buildStructuredDefinitionHtml(def, sentenceDisplay, sentenceDisplayError) {
    const safeDef = def || {};
    let sentenceBoxHtml;
    if (sentenceDisplay !== undefined && sentenceDisplay !== null) {
      sentenceBoxHtml = `<div class="concept-sentence-box">${esc(sentenceDisplay)}</div>`;
    } else {
      sentenceBoxHtml = `<div class="concept-sentence-box tl-sentence-error">无法按字段名显示（${esc(sentenceDisplayError || "定义句不合句法或含未知槽位")}）</div>`;
    }
    const descLine = safeDef.description
      ? `<div class="item-sub">描述：${esc(safeDef.description)}</div>`
      : `<div class="item-sub muted-note">描述：无描述</div>`;

    return `
      <div class="tl-reused-structured-view">
        <div class="tl-reused-header">
          <strong>${esc(safeDef.name || "-")}</strong>
          <span class="req-code mono">${esc(safeDef.identifier || "-")}</span>
          ${descLine}
        </div>
        <div class="concept-section">
          <h4 class="concept-section-title">定义句</h4>
          ${sentenceBoxHtml}
          <div class="item-sub">原文：<code>${esc(safeDef.sentence || "")}</code></div>
        </div>
        <div class="concept-section">
          <h4 class="concept-section-title">依据参数</h4>
          ${buildParamsBlockHtml(safeDef.params, null, false, null)}
        </div>
        <div class="concept-section">
          <h4 class="concept-section-title">字段</h4>
          ${buildFieldsBlockHtml(safeDef.fields, null, false, null)}
        </div>
        <div class="concept-section">
          <h4 class="concept-section-title">类型校验</h4>
          ${buildTypeChecksBlockHtml(safeDef.type_checks, null)}
        </div>
      </div>
    `;
  }

  /**
   * 供 2.9a 保存前核验（B14）与底稿核验（B12）复用的 2.8 静态检查结果视图（B3 措辞与存储边界说明完全同源）。
   */
  function buildStaticCheckBoxHtml(cr) {
    if (!cr) return "";
    const ownErrors = Array.isArray(cr.errors) ? cr.errors : [];
    const otherCount = Number(cr.other_draft_error_count || 0);
    const totalIssues = ownErrors.length + otherCount;
    const storageNote = "不含定稿时才会发现的存储问题（如文字超过列宽）";

    if (cr.passed) {
      return `
        <div class="tl-check-box tl-check-ok">
          <div class="tl-check-headline">静态检查：通过</div>
          <div class="tl-check-storage-note">${esc(storageNote)}</div>
        </div>
      `;
    }

    const itemsHtml =
      ownErrors.length > 0
        ? ownErrors
            .map(
              (err) =>
                `<li class="tl-check-error-item"><span class="badge badge-danger mono">${esc(err.rule)}</span> <code class="tl-check-error-at">${esc(err.at)}</code></li>`
            )
            .join("")
        : `<li class="muted-note">本草稿自身无报错，问题位于同一设计的其他草稿中。</li>`;

    return `
      <div class="tl-check-box tl-check-fail">
        <div class="tl-check-headline">静态检查：有 ${totalIssues} 处问题</div>
        <div class="tl-check-storage-note">${esc(storageNote)}</div>
        <div class="tl-check-breakdown">本草稿 ${ownErrors.length} 处问题；同一设计内其他草稿 ${otherCount} 处问题。</div>
        <ul class="tl-check-errors-list">${itemsHtml}</ul>
      </div>
    `;
  }

  function renderDetailHeader(detail) {
    const def = detail.definition || {};
    document.getElementById("tl-detail-name").textContent = def.name || "-";
    document.getElementById("tl-detail-id").textContent = detail.identifier || "-";

    const descEl = document.getElementById("tl-detail-desc");
    descEl.textContent = def.description ? `描述：${def.description}` : "描述：无描述";

    const metaParts = [categoryBadgeHtml(detail.category)];
    if (detail.builtin_kind) {
      metaParts.push(`<span class="badge badge-info">${esc(detail.builtin_kind)}</span>`);
    }

    const sel = detail.selected || {};
    if (sel.kind === "已定稿") {
      metaParts.push(`<span class="badge badge-info mono">当前查看 @${esc(sel.version)}</span>`);
      metaParts.push(`<span class="muted-note">定稿时间：${esc(fmtStoredTime(sel.finalized_at))}</span>`);
      const causesText =
        Array.isArray(sel.causes) && sel.causes.length
          ? `（原因：${sel.causes.join(", ")}）`
          : "";
      metaParts.push(`<span class="muted-note">升级原因：${esc(sel.upgrade_reason)}${esc(causesText)}</span>`);
      if (sel.deprecated) {
        metaParts.push(`<span class="badge badge-off">不再推荐</span>`);
      }
      if (sel.outdated) {
        metaParts.push(`<span class="badge badge-warn">落后</span>`);
      }
    } else if (sel.kind === "草稿") {
      metaParts.push(`<span class="badge badge-warn">当前查看：草稿</span>`);
      metaParts.push(`<span class="muted-note">所在设计：${esc(sel.design)}</span>`);
      if (Array.isArray(sel.cascade_causes) && sel.cascade_causes.length) {
        metaParts.push(`<span class="muted-note">级联草稿原因：${esc(sel.cascade_causes.join(", "))}</span>`);
      }
    }
    document.getElementById("tl-detail-meta").innerHTML = metaParts.join(" ");

    const labelEl = document.getElementById("tl-detail-target-label");
    const selectEl = document.getElementById("tl-detail-target-select");
    const jumpExecBtn = document.getElementById("btn-tl-jump-exec-preview");
    const deprecateBtn = document.getElementById("btn-tl-deprecate-version");
    if (jumpExecBtn) {
      const canJumpExec = detail.category !== "内置" && sel.kind === "已定稿" && Boolean(sel.version);
      jumpExecBtn.classList.toggle("hidden", !canJumpExec);
    }
    if (deprecateBtn) {
      const canDeprecate = sel.kind === "已定稿" && sel.version && !sel.deprecated;
      deprecateBtn.classList.toggle("hidden", !canDeprecate);
    }
    if (detail.category === "内置") {
      labelEl.classList.add("hidden");
      selectEl.classList.add("hidden");
      selectEl.innerHTML = "";
      return;
    }

    const options = [];
    if (detail.draft) {
      const selectedAttr = sel.kind === "草稿" ? " selected" : "";
      options.push(
        `<option value="draft"${selectedAttr}>草稿（设计：${esc(detail.draft.design)}）</option>`
      );
    }
    const versionsDesc = Array.isArray(detail.versions) ? [...detail.versions].reverse() : [];
    for (const v of versionsDesc) {
      const isLatest = detail.latest_version === v;
      const selectedAttr = sel.kind === "已定稿" && sel.version === v ? " selected" : "";
      const latestNote = isLatest ? "（最新）" : "";
      options.push(`<option value="v:${esc(v)}"${selectedAttr}>已定稿 @${esc(v)}${latestNote}</option>`);
    }

    selectEl.innerHTML = options.join("");
    labelEl.classList.remove("hidden");
    selectEl.classList.remove("hidden");
  }

  function renderCheckSection(detail) {
    const section = document.getElementById("tl-section-check");
    const box = document.getElementById("tl-check-box");
    const headline = document.getElementById("tl-check-headline");
    const breakdown = document.getElementById("tl-check-breakdown");
    const listEl = document.getElementById("tl-check-errors-list");

    const cr = detail.check_result;
    if (!cr || !detail.selected || detail.selected.kind !== "草稿") {
      section.classList.add("hidden");
      return;
    }

    section.classList.remove("hidden");
    const ownErrors = Array.isArray(cr.errors) ? cr.errors : [];
    const otherCount = Number(cr.other_draft_error_count || 0);
    const totalIssues = ownErrors.length + otherCount;

    if (cr.passed) {
      box.className = "tl-check-box tl-check-ok";
      headline.textContent = "静态检查：通过";
      breakdown.classList.add("hidden");
      breakdown.textContent = "";
      listEl.classList.add("hidden");
      listEl.innerHTML = "";
    } else {
      box.className = "tl-check-box tl-check-fail";
      headline.textContent = `静态检查：有 ${totalIssues} 处问题`;
      breakdown.textContent = `本草稿 ${ownErrors.length} 处问题；同一设计内其他草稿 ${otherCount} 处问题。`;
      breakdown.classList.remove("hidden");

      if (ownErrors.length > 0) {
        listEl.innerHTML = ownErrors
          .map(
            (err) =>
              `<li class="tl-check-error-item"><span class="badge badge-danger mono">${esc(err.rule)}</span> <code class="tl-check-error-at">${esc(err.at)}</code></li>`
          )
          .join("");
        listEl.classList.remove("hidden");
      } else {
        listEl.innerHTML = `<li class="muted-note">本草稿自身无报错，问题位于同一设计的其他草稿中。</li>`;
        listEl.classList.remove("hidden");
      }
    }
  }

  function renderCompositeDefinitionSections(detail, dependenciesMap) {
    const isBuiltinValue = detail.category === "内置" && detail.builtin_kind === "值类型";
    const valueNote = document.getElementById("tl-builtin-value-note");
    const sentenceSec = document.getElementById("tl-section-sentence");
    const paramsSec = document.getElementById("tl-section-params");
    const fieldsSec = document.getElementById("tl-section-fields");
    const checksSec = document.getElementById("tl-section-type-checks");

    if (isBuiltinValue) {
      valueNote.classList.remove("hidden");
      sentenceSec.classList.add("hidden");
      paramsSec.classList.add("hidden");
      fieldsSec.classList.add("hidden");
      checksSec.classList.add("hidden");
      return;
    }

    valueNote.classList.add("hidden");
    sentenceSec.classList.remove("hidden");
    paramsSec.classList.remove("hidden");
    fieldsSec.classList.remove("hidden");
    checksSec.classList.remove("hidden");

    const def = detail.definition || {};

    // B4 定义句
    const displayEl = document.getElementById("tl-sentence-display");
    if (detail.sentence_display !== undefined && detail.sentence_display !== null) {
      displayEl.textContent = detail.sentence_display;
      displayEl.classList.remove("tl-sentence-error");
    } else {
      displayEl.textContent = `无法按字段名显示（${detail.sentence_display_error || "定义句不合句法或含未知槽位"}）`;
      displayEl.classList.add("tl-sentence-error");
    }
    document.getElementById("tl-sentence-raw").textContent = def.sentence || "";

    // B5 依据参数
    document.getElementById("tl-params-container").innerHTML = buildParamsBlockHtml(
      def.params,
      dependenciesMap,
      true,
      "tl-params-tbody"
    );

    // B6 字段
    document.getElementById("tl-fields-container").innerHTML = buildFieldsBlockHtml(
      def.fields,
      dependenciesMap,
      true,
      "tl-fields-tbody"
    );

    // B7 类型校验
    document.getElementById("tl-type-checks-container").innerHTML = buildTypeChecksBlockHtml(
      def.type_checks,
      "tl-type-checks-tbody"
    );
  }

  function renderRelationsSection(detail) {
    const depsBox = document.getElementById("tl-dependencies-box");
    const finDepsBox = document.getElementById("tl-dependents-finalized-box");
    const draftDepsBox = document.getElementById("tl-dependents-drafts-box");

    if (detail.category === "内置") {
      depsBox.innerHTML = `<span class="muted-note">内置类型不依赖静态类型</span>`;
      finDepsBox.innerHTML = `<span class="muted-note">内置类型无版本号，不参与静态类型级联</span>`;
      draftDepsBox.innerHTML = `<span class="muted-note">-</span>`;
      return;
    }

    const deps = Array.isArray(detail.dependencies) ? detail.dependencies : [];
    if (!deps.length) {
      depsBox.innerHTML = `<span class="muted-note">无静态类型依赖</span>`;
    } else {
      depsBox.innerHTML = `<ul class="tl-relation-list">${deps
        .map((dep) => {
          let linkHtml;
          if (!dep.exists) {
            linkHtml = `<code class="mono">${esc(dep.target)}</code> <span class="badge badge-off">尚未建草稿</span>`;
          } else if (dep.version !== undefined && dep.version !== null) {
            linkHtml = buildJumpButtonHtml(dep.target, dep.name || null, dep.target, null);
          } else {
            linkHtml = buildJumpButtonHtml(
              dep.target,
              dep.name || null,
              dep.identifier,
              dep.has_draft ? "draft" : null
            );
          }
          const outdatedHtml = dep.outdated
            ? ` <span class="badge badge-warn">落后（最新 @${esc(dep.latest_version)}）</span>`
            : "";
          return `<li class="tl-relation-item">${linkHtml}${outdatedHtml}</li>`;
        })
        .join("")}</ul>`;
    }

    const dependents = detail.dependents || {};
    const finList = Array.isArray(dependents.finalized) ? dependents.finalized : [];
    if (!finList.length) {
      finDepsBox.innerHTML = `<span class="muted-note">无已定稿上层类型直接依赖本类型</span>`;
    } else {
      finDepsBox.innerHTML = `<ul class="tl-relation-list">${finList
        .map((item) => {
          const btnHtml = buildJumpButtonHtml(
            `${item.identifier}@${item.latest_version}`,
            item.name,
            item.identifier,
            null
          );
          const refTag = ` <span class="muted-note">引用本类型 <code class="mono">@${esc(item.referenced_version)}</code></span>`;
          const lagBadge = item.outdated ? ` <span class="badge badge-warn">落后</span>` : "";
          return `<li class="tl-relation-item">${btnHtml}${refTag}${lagBadge}</li>`;
        })
        .join("")}</ul>`;
    }

    const draftList = Array.isArray(dependents.drafts) ? dependents.drafts : [];
    if (!draftList.length) {
      draftDepsBox.innerHTML = `<span class="muted-note">无进行中草稿引用本类型</span>`;
    } else {
      draftDepsBox.innerHTML = `<ul class="tl-relation-list">${draftList
        .map((item) => {
          const btnHtml = buildJumpButtonHtml(item.identifier, item.name, item.identifier, "draft");
          const designTag = ` <span class="muted-note">所在设计：${esc(item.design)}</span>`;
          return `<li class="tl-relation-item">${btnHtml}${designTag}</li>`;
        })
        .join("")}</ul>`;
    }
  }

  function renderVersionHistorySection(detail, versionsList) {
    const sec = document.getElementById("tl-section-versions");
    const container = document.getElementById("tl-versions-container");

    if (detail.category === "内置") {
      sec.classList.add("hidden");
      container.innerHTML = "";
      return;
    }

    sec.classList.remove("hidden");
    if (!Array.isArray(detail.versions) || detail.versions.length === 0) {
      container.innerHTML = `<div class="concept-card-box muted-note">尚无已定稿版本</div>`;
      return;
    }

    const sel = detail.selected || {};
    const rowsHtml = [...versionsList]
      .reverse()
      .map((v) => {
        const isCurrent = sel.kind === "已定稿" && sel.version === v.version;
        const causes = Array.isArray(v.causes) ? v.causes : [];
        const causesHtml = causes.length
          ? causes.map((c) => buildJumpButtonHtml(c, null, c, null)).join(" ")
          : `<span class="muted-note">-</span>`;
        const depHtml = v.deprecated
          ? `<span class="badge badge-off">不再推荐</span>`
          : `<span class="muted-note">否</span>`;
        const switchHtml = isCurrent
          ? `<span class="badge badge-info">当前查看</span>`
          : `<button type="button" class="btn btn-sm" data-action="switch-ver" data-key="${esc(detail.identifier + "@" + v.version)}" data-tl-name="${esc(detail.identifier + "@" + v.version)}">查看 @${esc(v.version)}</button>`;

        return `
          <tr>
            <td class="mono">@${esc(v.version)}</td>
            <td class="mono">${esc(fmtStoredTime(v.finalized_at))}</td>
            <td>${esc(v.upgrade_reason)}</td>
            <td>${causesHtml}</td>
            <td>${depHtml}</td>
            <td>${switchHtml}</td>
          </tr>
        `;
      })
      .join("");

    container.innerHTML = `
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>版本号</th>
              <th>定稿时间</th>
              <th>升级原因</th>
              <th>级联原因</th>
              <th>不再推荐</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody id="tl-versions-tbody">${rowsHtml}</tbody>
        </table>
      </div>
    `;
  }

  async function openTypeDetail(targetSpec) {
    showGlobalError("");
    clearConceptToast("tl-detail-toast");
    const detail = await apiGet(encodeDetailQuery(targetSpec));
    let versionsList = [];
    if (Array.isArray(detail.versions) && detail.versions.length > 0) {
      const verData = await apiGet(
        "/api/type-library/versions?identifier=" + encodeURIComponent(detail.identifier)
      );
      versionsList = Array.isArray(verData && verData.versions) ? verData.versions : [];
    }

    currentDetail = detail;
    currentVersionHistory = versionsList;

    const dependenciesMap = new Map();
    if (Array.isArray(detail.dependencies)) {
      for (const dep of detail.dependencies) {
        dependenciesMap.set(dep.target, dep);
      }
    }

    renderDetailHeader(detail);
    renderCheckSection(detail);
    renderCompositeDefinitionSections(detail, dependenciesMap);
    renderRelationsSection(detail);
    renderVersionHistorySection(detail, versionsList);
    showDetailPanel();
  }

  async function navigateToTypeDetail(targetSpec) {
    applySubtabSwitch("types", true);
    await loadTypeList();
    await openTypeDetail(targetSpec);
  }

  // ==================== B20 标为不再推荐 ====================

  function setDeprecateError(msg) {
    const el = document.getElementById("tl-deprecate-error");
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  async function openDeprecateModal() {
    if (!currentDetail || !currentDetail.selected || currentDetail.selected.kind !== "已定稿") {
      return;
    }
    const ver = currentDetail.selected.version;
    const targetName = `${currentDetail.identifier}@${ver}`;
    setDeprecateError("");
    const fresh = await apiGet(encodeDetailQuery({ name: targetName }));
    const freshVer = fresh && fresh.selected ? fresh.selected.version : ver;
    const freshTarget = `${fresh.identifier}@${freshVer}`;

    pendingDeprecateTarget = freshTarget;
    document.getElementById("tl-deprecate-target-label").textContent = freshTarget;

    const dependents = (fresh && fresh.dependents) || {};
    const allFinalDeps = Array.isArray(dependents.finalized) ? dependents.finalized : [];
    const matchingFinalDeps = allFinalDeps.filter((d) => d.referenced_version === freshVer);
    const otherVersionCount = allFinalDeps.length - matchingFinalDeps.length;

    const finBox = document.getElementById("tl-deprecate-finalized-box");
    if (!matchingFinalDeps.length) {
      const otherNote =
        otherVersionCount > 0
          ? `（另有 ${otherVersionCount} 个已定稿上层类型的最新版本引用该类型的其他版本）`
          : "";
      finBox.innerHTML = `<div class="muted-note">当前没有已定稿上层类型的最新版本直接引用 <code class="mono">@${esc(freshVer)}</code>${esc(otherNote)}</div>`;
    } else {
      const otherNote =
        otherVersionCount > 0
          ? `<div class="muted-note item-sub">另有 ${otherVersionCount} 个已定稿上层类型的最新版本引用该类型的其他版本。</div>`
          : "";
      finBox.innerHTML =
        `<ul class="tl-relation-list" id="tl-deprecate-finalized-list">${matchingFinalDeps
          .map(
            (d) =>
              `<li class="tl-relation-item"><code class="mono">${esc(d.identifier)}@${esc(d.latest_version)}</code> · <span>${esc(d.name)}</span> <span class="muted-note">（引用 @${esc(d.referenced_version)}）</span></li>`
          )
          .join("")}</ul>` + otherNote;
    }

    const draftDeps = Array.isArray(dependents.drafts) ? dependents.drafts : [];
    const draftBox = document.getElementById("tl-deprecate-drafts-box");
    if (!draftDeps.length) {
      draftBox.innerHTML = `<div class="muted-note">当前没有进行中草稿引用该类型。</div>`;
    } else {
      draftBox.innerHTML = `<ul class="tl-relation-list" id="tl-deprecate-drafts-list">${draftDeps
        .map(
          (d) =>
            `<li class="tl-relation-item"><code class="mono">${esc(d.identifier)}</code> · <span>${esc(d.name)}</span> <span class="muted-note">（所在设计：${esc(d.design)}）</span></li>`
        )
        .join("")}</ul>`;
    }

    openConceptModal("tl-deprecate-modal");
    const depBody = document.getElementById("tl-deprecate-modal-body");
    if (depBody) depBody.scrollTop = 0;
  }

  async function confirmDeprecateVersion() {
    if (!pendingDeprecateTarget) return;
    setDeprecateError("");
    const targetName = pendingDeprecateTarget;
    try {
      const res = await apiPost("/api/type-library/versions/deprecate", { name: targetName });
      const deprecatedName = res && res.name ? res.name : targetName;
      pendingDeprecateTarget = null;
      document.getElementById("tl-deprecate-modal").classList.add("hidden");
      await loadTypeList();
      await openTypeDetail({ name: deprecatedName });
      showConceptToast("tl-detail-toast", `已将版本 ${deprecatedName} 标为不再推荐。`);
    } catch (err) {
      setDeprecateError(err.message);
    }
  }

  function applySubtabSwitch(subtabName, updateHash) {
    activeSubtab = subtabName === "designs" ? "designs" : "types";
    document.querySelectorAll("#tab-concepts .subtab-nav button[data-tl-subtab]").forEach((btn) => {
      btn.classList.toggle("active", btn.getAttribute("data-tl-subtab") === activeSubtab);
    });
    const typesPane = document.getElementById("tl-subtab-types");
    const designsPane = document.getElementById("tl-subtab-designs");
    if (typesPane) {
      typesPane.classList.toggle("hidden", activeSubtab !== "types");
    }
    if (designsPane) {
      designsPane.classList.toggle("hidden", activeSubtab !== "designs");
    }
    if (updateHash) {
      window.location.hash = activeSubtab === "designs" ? "concepts/designs" : "concepts";
    }
    showGlobalError("");
    if (activeSubtab === "designs") {
      if (window.BatonTypeLibraryDesigns && typeof window.BatonTypeLibraryDesigns.activate === "function") {
        window.BatonTypeLibraryDesigns.activate();
      }
    } else {
      loadTypeList().catch((err) => showGlobalError("加载类型库列表失败：" + err.message));
    }
  }

  function requestSubtabSwitch(targetSubtab) {
    const normalized = targetSubtab === "designs" ? "designs" : "types";
    if (normalized === activeSubtab) {
      return;
    }
    if (
      activeSubtab === "designs" &&
      window.BatonTypeLibraryDesigns &&
      typeof window.BatonTypeLibraryDesigns.confirmBeforeLeave === "function"
    ) {
      window.BatonTypeLibraryDesigns.confirmBeforeLeave(() => applySubtabSwitch(normalized, true));
      return;
    }
    applySubtabSwitch(normalized, true);
  }

  function confirmBeforeLeave(onProceed) {
    if (
      activeSubtab === "designs" &&
      window.BatonTypeLibraryDesigns &&
      typeof window.BatonTypeLibraryDesigns.confirmBeforeLeave === "function"
    ) {
      window.BatonTypeLibraryDesigns.confirmBeforeLeave(onProceed);
      return;
    }
    if (typeof onProceed === "function") {
      onProceed();
    }
  }

  function bindEvents() {
    document.addEventListener("keydown", handleConceptModalKeydown);
    window.addEventListener("resize", syncTypeListDescOverflowButtons);

    document.querySelectorAll("#tab-concepts .subtab-nav button[data-tl-subtab]").forEach((btn) => {
      btn.addEventListener("click", () => requestSubtabSwitch(btn.getAttribute("data-tl-subtab")));
    });

    const catEl = document.getElementById("tl-filter-category");
    const kwEl = document.getElementById("tl-filter-keyword");
    const resetBtn = document.getElementById("btn-tl-filter-reset");
    const tbody = document.getElementById("tl-types-tbody");
    const backBtn = document.getElementById("btn-tl-back");
    const targetSelect = document.getElementById("tl-detail-target-select");
    const detailPanel = document.getElementById("tl-detail-panel");

    if (catEl) {
      catEl.addEventListener("change", () => renderTypeList());
    }
    if (kwEl) {
      kwEl.addEventListener("input", () => renderTypeList());
    }
    if (resetBtn) {
      resetBtn.addEventListener("click", () => {
        if (catEl) catEl.value = "";
        if (kwEl) kwEl.value = "";
        renderTypeList();
      });
    }
    if (tbody) {
      tbody.addEventListener("click", (e) => {
        const toggleBtn = e.target.closest("button[data-action='toggle-type-desc']");
        if (toggleBtn) {
          const typeId = toggleBtn.getAttribute("data-key");
          if (typeId) {
            if (expandedTypeDescIds.has(typeId)) {
              expandedTypeDescIds.delete(typeId);
            } else {
              expandedTypeDescIds.add(typeId);
            }
            syncTypeListDescOverflowButtons();
          }
          return;
        }
        const row = e.target.closest("tr[data-action='open-type']");
        if (!row) return;
        const typeId = row.getAttribute("data-key");
        if (!typeId) return;
        openTypeDetail({ name: typeId }).catch((err) =>
          showGlobalError("加载类型详情失败：" + err.message)
        );
      });
    }
    if (backBtn) {
      backBtn.addEventListener("click", () => {
        showGlobalError("");
        showListPanel();
        loadTypeList().catch((err) => showGlobalError("刷新类型库列表失败：" + err.message));
      });
    }
    if (targetSelect) {
      targetSelect.addEventListener("change", () => {
        if (!currentDetail) return;
        const val = targetSelect.value;
        if (val === "draft") {
          openTypeDetail({ name: currentDetail.identifier, view: "draft" }).catch((err) =>
            showGlobalError("切换到草稿失败：" + err.message)
          );
        } else if (val && val.startsWith("v:")) {
          const ver = val.slice(2);
          openTypeDetail({ name: `${currentDetail.identifier}@${ver}` }).catch((err) =>
            showGlobalError("切换版本失败：" + err.message)
          );
        }
      });
    }
    if (detailPanel) {
      detailPanel.addEventListener("click", (e) => {
        const jumpBtn = e.target.closest("button[data-tl-name]");
        if (!jumpBtn) return;
        const targetName = jumpBtn.getAttribute("data-tl-name");
        const targetView = jumpBtn.getAttribute("data-tl-view") || null;
        if (!targetName) return;
        openTypeDetail({ name: targetName, view: targetView }).catch((err) =>
          showGlobalError("跳转类型详情失败：" + err.message)
        );
      });
    }
    const jumpExecBtn = document.getElementById("btn-tl-jump-exec-preview");
    if (jumpExecBtn) {
      jumpExecBtn.addEventListener("click", () => {
        if (!currentDetail || currentDetail.category === "内置" || !currentDetail.selected) {
          return;
        }
        const sel = currentDetail.selected;
        if (sel.kind !== "已定稿" || !sel.version) {
          return;
        }
        const versionedType = `${currentDetail.identifier}@${sel.version}`;
        const openPreview = () => {
          if (window.BatonExecutions && typeof window.BatonExecutions.openPreviewForType === "function") {
            window.BatonExecutions.openPreviewForType(versionedType).catch((err) =>
              showGlobalError("跳转执行计划预览失败：" + err.message)
            );
          }
        };
        if (window.BatonApp && typeof window.BatonApp.requestSwitchTab === "function") {
          window.BatonApp.requestSwitchTab("executions", undefined, openPreview);
        }
      });
    }
    const deprecateBtn = document.getElementById("btn-tl-deprecate-version");
    if (deprecateBtn) {
      deprecateBtn.addEventListener("click", () => {
        openDeprecateModal().catch((err) => showGlobalError("加载被依赖信息失败：" + err.message));
      });
    }
    const confirmDeprecateBtn = document.getElementById("btn-tl-confirm-deprecate");
    if (confirmDeprecateBtn) {
      confirmDeprecateBtn.addEventListener("click", () => {
        confirmDeprecateVersion();
      });
    }
  }

  async function refresh() {
    if (activeSubtab === "designs") {
      if (window.BatonTypeLibraryDesigns && typeof window.BatonTypeLibraryDesigns.refresh === "function") {
        await window.BatonTypeLibraryDesigns.refresh();
      }
      return;
    }
    await loadTypeList();
    if (currentView === "detail" && currentDetail) {
      const sel = currentDetail.selected || {};
      if (sel.kind === "草稿") {
        await openTypeDetail({ name: currentDetail.identifier, view: "draft" });
      } else if (sel.kind === "已定稿" && sel.version) {
        await openTypeDetail({ name: `${currentDetail.identifier}@${sel.version}` });
      } else {
        await openTypeDetail({ name: currentDetail.identifier });
      }
    }
  }

  function activate(subtabName) {
    showGlobalError("");
    if (subtabName === "designs") {
      applySubtabSwitch("designs", false);
      return;
    }
    if (subtabName === "types") {
      applySubtabSwitch("types", false);
      return;
    }
    applySubtabSwitch(activeSubtab, false);
  }

  bindEvents();

  window.BatonTypeLibrary = {
    activate,
    refresh,
    getActiveSubtab: () => activeSubtab,
    confirmBeforeLeave,
    navigateToTypeDetail,
    buildStructuredDefinitionHtml,
    buildStaticCheckBoxHtml,
    showConceptToast,
    clearConceptToast,
    openConceptModal,
    getModalTabbableElements
  };
})();
