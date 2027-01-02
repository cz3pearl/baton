(function () {
  const API_BASE = window.location.protocol.startsWith("http")
    ? ""
    : "http://localhost:8080";

  const TAB_LABELS = {
    requirements: "需求管理",
    concepts: "概念定义",
    executions: "执行",
    "ai-models": "AI模型",
    progress: "构建进度",
    workbench: "验证台",
    "legacy-concepts": "旧概念（只读）"
  };

  const FEATURE_KIND_META = {
    capability: { label: "能力", cls: "badge-info" },
    page: { label: "页面", cls: "badge-ok" },
    api: { label: "接口", cls: "badge-warn" },
    document: { label: "文档", cls: "badge-off" }
  };

  const MILESTONE_HASH_PREFIX = "milestone-";

  let initialized = false;
  let currentView = "overview";
  let currentStepId = null;
  let currentStepDetail = null;
  let currentMilestoneStageKey = null;
  let currentMilestoneDetail = null;
  let isRunningStepCases = false;

  let inFlightRefresh = null;
  let inFlightTargetKey = null;
  let refreshSeq = 0;

  let hasInitializedStageOpenSet = false;
  const openStageKeys = new Set();

  function esc(val) {
    return String(val ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function renderInlineMarkdown(val) {
    let html = esc(val);
    html = html.replace(/`([^`\n]+)`/g, '<code class="mono">$1</code>');
    html = html.replace(/\*\*([^*\n]+)\*\*/g, "<strong>$1</strong>");
    return html;
  }

  function isMdTableSeparatorLine(trimmed) {
    if (!trimmed.startsWith("|") || !trimmed.endsWith("|") || trimmed.length < 3) {
      return false;
    }
    const cols = trimmed.slice(1, -1).split("|");
    return cols.length >= 1 && cols.every((c) => /^\s*:?-{2,}:?\s*$/.test(c));
  }

  function splitMdTableCells(trimmed) {
    return trimmed
      .slice(1, -1)
      .split("|")
      .map((c) => c.trim());
  }

  function renderSafeMarkdownBlock(rawMd) {
    const text = String(rawMd ?? "").replace(/\r\n/g, "\n").replace(/\r/g, "\n");
    if (!text.trim()) {
      return `<div class="muted-note">（本小节无额外正文）</div>`;
    }
    const lines = text.split("\n");
    const blocks = [];
    let i = 0;

    while (i < lines.length) {
      const line = lines[i];
      const strippedLead = line.replace(/^\s+/, "");

      // 1. Fenced code block
      const fenceMatch = strippedLead.match(/^(`{3,}|~{3,})/);
      if (fenceMatch) {
        const marker = fenceMatch[1];
        const codeLines = [];
        i++;
        while (i < lines.length) {
          const curStripped = lines[i].replace(/^\s+/, "");
          const closeMatch = curStripped.match(/^(`{3,}|~{3,})\s*$/);
          if (
            closeMatch &&
            closeMatch[1].charAt(0) === marker.charAt(0) &&
            closeMatch[1].length >= marker.length
          ) {
            i++;
            break;
          }
          codeLines.push(lines[i]);
          i++;
        }
        blocks.push(`<pre class="mono prog-ms-code-pre">${esc(codeLines.join("\n"))}</pre>`);
        continue;
      }

      const trimmed = line.trim();
      if (!trimmed) {
        i++;
        continue;
      }

      // 2. Horizontal rule
      if (trimmed === "---") {
        blocks.push(`<hr class="prog-ms-hr" />`);
        i++;
        continue;
      }

      // 3. Headings
      if (trimmed.startsWith("#### ")) {
        blocks.push(`<h5 class="prog-ms-h5">${renderInlineMarkdown(trimmed.slice(5).trim())}</h5>`);
        i++;
        continue;
      }
      if (trimmed.startsWith("### ")) {
        blocks.push(`<h4 class="prog-ms-h4">${renderInlineMarkdown(trimmed.slice(4).trim())}</h4>`);
        i++;
        continue;
      }

      // 4. GFM pipe table
      if (
        trimmed.startsWith("|") &&
        trimmed.endsWith("|") &&
        i + 1 < lines.length &&
        isMdTableSeparatorLine(lines[i + 1].trim())
      ) {
        const headers = splitMdTableCells(trimmed);
        i += 2;
        const bodyRows = [];
        while (i < lines.length) {
          const rowTrim = lines[i].trim();
          if (!rowTrim.startsWith("|") || !rowTrim.endsWith("|")) {
            break;
          }
          bodyRows.push(splitMdTableCells(rowTrim));
          i++;
        }
        const thHtml = headers.map((h) => `<th>${renderInlineMarkdown(h)}</th>`).join("");
        const trHtml = bodyRows
          .map(
            (cells) =>
              `<tr>${headers
                .map((_, colIdx) => `<td>${renderInlineMarkdown(cells[colIdx] ?? "")}</td>`)
                .join("")}</tr>`
          )
          .join("");
        blocks.push(
          `<div class="table-wrap prog-ms-md-table-wrap"><table class="prog-ms-md-table"><thead><tr>${thHtml}</tr></thead><tbody>${trHtml}</tbody></table></div>`
        );
        continue;
      }

      // 5. Ordered / Unordered lists (including indented continuation lines)
      const ulMatch = trimmed.match(/^[-*]\s+(.+)$/);
      const olMatch = trimmed.match(/^\d+\.\s+(.+)$/);
      if (ulMatch || olMatch) {
        const isOrdered = Boolean(olMatch);
        const firstText = isOrdered ? olMatch[1] : ulMatch[1];
        const items = [[renderInlineMarkdown(firstText)]];
        i++;
        while (i < lines.length) {
          const curLine = lines[i];
          const curTrim = curLine.trim();
          if (!curTrim) {
            if (
              i + 1 < lines.length &&
              /^\s{2,}/.test(lines[i + 1]) &&
              !lines[i + 1].trim().startsWith("|") &&
              !lines[i + 1].replace(/^\s+/, "").match(/^(`{3,}|~{3,})/)
            ) {
              i++;
              continue;
            }
            break;
          }
          if (curLine.replace(/^\s+/, "").match(/^(`{3,}|~{3,})/) || curTrim.startsWith("|") || curTrim.startsWith("#")) {
            break;
          }
          const isIndented = /^\s{2,}/.test(curLine);
          const nextUl = !isIndented ? curTrim.match(/^[-*]\s+(.+)$/) : null;
          const nextOl = !isIndented ? curTrim.match(/^\d+\.\s+(.+)$/) : null;
          if (isOrdered && nextOl) {
            items.push([renderInlineMarkdown(nextOl[1])]);
            i++;
            continue;
          }
          if (!isOrdered && nextUl) {
            items.push([renderInlineMarkdown(nextUl[1])]);
            i++;
            continue;
          }
          if (isIndented && items.length > 0) {
            const subClean = curTrim.replace(/^[-*]\s+/, "• ");
            items[items.length - 1].push(
              `<div class="prog-ms-list-sub">${renderInlineMarkdown(subClean)}</div>`
            );
            i++;
            continue;
          }
          break;
        }
        const tag = isOrdered ? "ol" : "ul";
        const liHtml = items.map((parts) => `<li>${parts.join("")}</li>`).join("");
        blocks.push(`<${tag} class="prog-ms-md-list">${liHtml}</${tag}>`);
        continue;
      }

      // 6. Blockquote
      if (trimmed.startsWith(">")) {
        const quoteLines = [];
        while (i < lines.length && lines[i].trim().startsWith(">")) {
          quoteLines.push(renderInlineMarkdown(lines[i].trim().replace(/^>\s?/, "")));
          i++;
        }
        blocks.push(`<blockquote class="prog-ms-blockquote">${quoteLines.join("<br />")}</blockquote>`);
        continue;
      }

      // 7. Paragraph
      blocks.push(`<p class="prog-ms-md-p">${renderInlineMarkdown(trimmed)}</p>`);
      i++;
    }

    return blocks.join("");
  }

  async function progressFetch(path, options = {}) {
    const headers = Object.assign({ "Content-Type": "application/json" }, options.headers || {});
    try {
      const resp = await fetch(API_BASE + path, Object.assign({}, options, { headers }));
      const text = await resp.text();
      let data = null;
      try {
        data = text ? JSON.parse(text) : null;
      } catch (_) {
        data = text ? { message: text } : null;
      }
      return { ok: resp.ok, status: resp.status, data };
    } catch (err) {
      return {
        ok: false,
        status: 0,
        data: {
          error: "NETWORK_ERROR",
          message: "请求构建进度接口失败：" + (err && err.message ? err.message : String(err)),
          issues: []
        }
      };
    }
  }

  function currentTargetKey() {
    if (currentView === "detail" && currentStepId !== null) {
      return `detail:${currentStepId}`;
    }
    if (currentView === "milestone" && currentMilestoneStageKey !== null) {
      return `milestone:${currentMilestoneStageKey}`;
    }
    return "overview";
  }

  function getCurrentHashTarget() {
    if (currentView === "detail" && currentStepId) {
      return `progress/${currentStepId}`;
    }
    if (currentView === "milestone" && currentMilestoneStageKey) {
      return `progress/${MILESTONE_HASH_PREFIX}${currentMilestoneStageKey}`;
    }
    return "progress";
  }

  function setExclusiveView(viewName) {
    const overviewEl = document.getElementById("prog-overview-view");
    const detailEl = document.getElementById("prog-detail-view");
    const milestoneEl = document.getElementById("prog-milestone-view");
    const notFoundEl = document.getElementById("prog-step-not-found-panel");
    const milestoneNotFoundEl = document.getElementById("prog-milestone-not-found-panel");
    const sourceErrEl = document.getElementById("prog-source-error-panel");

    if (overviewEl) overviewEl.classList.toggle("hidden", viewName !== "overview");
    if (detailEl) detailEl.classList.toggle("hidden", viewName !== "detail");
    if (milestoneEl) milestoneEl.classList.toggle("hidden", viewName !== "milestone");
    if (notFoundEl) notFoundEl.classList.toggle("hidden", viewName !== "not-found");
    if (milestoneNotFoundEl) {
      milestoneNotFoundEl.classList.toggle("hidden", viewName !== "milestone-not-found");
    }
    if (sourceErrEl) sourceErrEl.classList.toggle("hidden", viewName !== "source-error");
  }

  function clearAllProgressDynamicContent() {
    const dynamicIds = [
      "prog-plan-file",
      "prog-overall-steps",
      "prog-next-step-card",
      "prog-stages-tbody",
      "prog-layers-tbody",
      "prog-b3-stages-container",
      "prog-detail-title",
      "prog-detail-badges",
      "prog-detail-case-summary",
      "prog-run-banner",
      "prog-detail-summary-box",
      "prog-plan-what",
      "prog-plan-acceptance",
      "prog-plan-spec",
      "prog-detail-case-groups-box",
      "prog-b5-features-list",
      "prog-detail-not-included-box",
      "prog-step-not-found-msg",
      "prog-milestone-title",
      "prog-milestone-badges",
      "prog-milestone-goal-box",
      "prog-milestone-achievements-box",
      "prog-milestone-report-box",
      "prog-milestone-not-found-msg"
    ];
    for (const id of dynamicIds) {
      const el = document.getElementById(id);
      if (el) {
        el.innerHTML = "";
      }
    }
    const runBanner = document.getElementById("prog-run-banner");
    if (runBanner) {
      runBanner.className = "wb-batch-banner hidden";
    }
    const runBtn = document.getElementById("btn-prog-run-step-cases");
    if (runBtn) {
      runBtn.disabled = true;
      runBtn.textContent = "运行这一步的全部用例";
    }
    const prevMsBtn = document.getElementById("btn-prog-prev-milestone");
    if (prevMsBtn) {
      prevMsBtn.disabled = true;
      prevMsBtn.removeAttribute("data-stage-key");
      prevMsBtn.textContent = "← 上一阶段";
    }
    const nextMsBtn = document.getElementById("btn-prog-next-milestone");
    if (nextMsBtn) {
      nextMsBtn.disabled = true;
      nextMsBtn.removeAttribute("data-stage-key");
      nextMsBtn.textContent = "下一阶段 →";
    }
    currentStepDetail = null;
    currentMilestoneDetail = null;
  }

  function renderStageStatusBadge(status) {
    if (status === "已完成") {
      return `<span class="badge badge-ok">已完成</span>`;
    }
    if (status === "进行中") {
      return `<span class="badge badge-info">进行中</span>`;
    }
    return `<span class="badge badge-off">${esc(status || "未开始")}</span>`;
  }

  function renderMilestoneStatusBadge(milestoneStatus) {
    if (milestoneStatus === "已过里程碑") {
      return `<span class="badge badge-ok">已过里程碑</span>`;
    }
    if (milestoneStatus === "不设独立门禁") {
      return `<span class="badge badge-info">不设独立门禁</span>`;
    }
    if (milestoneStatus === "阶段已完成（对话评审封板）") {
      return `<span class="badge badge-ok">阶段已完成（对话评审封板）</span>`;
    }
    if (milestoneStatus === "待里程碑验证") {
      return `<span class="badge badge-warn">待里程碑验证</span>`;
    }
    return `<span class="badge badge-off">${esc(milestoneStatus || "待推进")}</span>`;
  }

  function renderStepStatusBadge(status, mergedInto) {
    if (status === "已完成") {
      return `<span class="badge badge-ok">已完成</span>`;
    }
    if (status === "已并入") {
      const targetText = mergedInto ? ` ${mergedInto}` : "";
      return `<span class="badge badge-info">已并入${esc(targetText)}</span>`;
    }
    return `<span class="badge badge-off">${esc(status || "未开始")}</span>`;
  }

  function formatCaseCountsBadge(counts, zeroLabel) {
    const total = Number(counts?.total || 0);
    const executed = Number(counts?.executed || 0);
    const passed = Number(counts?.passed || 0);
    const failed = Number(counts?.failed || 0);

    if (total <= 0) {
      return `<span class="badge badge-off">${esc(zeroLabel || "无用例（0）")}</span>`;
    }
    if (executed <= 0) {
      return `<span class="badge badge-off">未运行 · 0/${total}</span>`;
    }
    const unrun = Math.max(0, total - executed);
    if (failed > 0) {
      const unrunPart = unrun > 0 ? ` · 未运行 ${unrun}` : "";
      return `<span class="badge badge-danger">通过 ${passed}/${total} · 失败 ${failed}${unrunPart}</span>`;
    }
    if (executed >= total) {
      return `<span class="badge badge-ok">通过 ${passed}/${total}</span>`;
    }
    return `<span class="badge badge-info">通过 ${passed}/${total} · 未运行 ${unrun}</span>`;
  }

  function ensureInitialOpenStages(stages, nextStep) {
    const validKeys = new Set((stages || []).map((s) => s.key));
    for (const k of Array.from(openStageKeys)) {
      if (!validKeys.has(k)) {
        openStageKeys.delete(k);
      }
    }
    if (hasInitializedStageOpenSet) {
      return;
    }
    hasInitializedStageOpenSet = true;
    const inProgress = (stages || []).filter((s) => s.status === "进行中");
    if (inProgress.length > 0) {
      for (const s of inProgress) {
        openStageKeys.add(s.key);
      }
      return;
    }
    if (nextStep && nextStep.stage_key && validKeys.has(nextStep.stage_key)) {
      openStageKeys.add(nextStep.stage_key);
      return;
    }
    if (stages && stages.length > 0) {
      openStageKeys.add(stages[stages.length - 1].key);
    }
  }

  function syncStageToggleControls() {
    const container = document.getElementById("prog-b3-stages-container");
    const stagesTbody = document.getElementById("prog-stages-tbody");
    const expandAllBtn = document.getElementById("btn-prog-expand-all-stages");
    const collapseAllBtn = document.getElementById("btn-prog-collapse-all-stages");
    if (!container) return;

    const detailsList = Array.from(container.querySelectorAll("details.prog-stage-details"));
    openStageKeys.clear();
    const openMap = new Map();
    for (const d of detailsList) {
      const key = d.getAttribute("data-stage-key");
      if (key) {
        openMap.set(key, d.open);
        if (d.open) {
          openStageKeys.add(key);
        }
      }
    }

    if (stagesTbody) {
      stagesTbody.querySelectorAll("button[data-action='toggle-stage']").forEach((btn) => {
        const key = btn.getAttribute("data-stage-key");
        const isOpen = Boolean(key && openMap.get(key));
        btn.textContent = isOpen ? "收起步骤" : "展开步骤";
      });
    }

    if (expandAllBtn) {
      expandAllBtn.disabled = detailsList.length === 0 || detailsList.every((d) => d.open);
    }
    if (collapseAllBtn) {
      collapseAllBtn.disabled = detailsList.length === 0 || detailsList.every((d) => !d.open);
    }
  }

  function renderOverview(data) {
    const stages = Array.isArray(data.stages) ? data.stages : [];
    const layers = Array.isArray(data.layers) ? data.layers : [];
    const nextStep = data.next_step || null;

    ensureInitialOpenStages(stages, nextStep);

    // B1 顶栏元数据与醒目“下一步”卡片
    const planFileEl = document.getElementById("prog-plan-file");
    if (planFileEl) {
      planFileEl.textContent = data.plan_file || "";
    }
    const overallStepsEl = document.getElementById("prog-overall-steps");
    if (overallStepsEl) {
      overallStepsEl.textContent = `已完成 ${data.completed_steps} / ${data.total_steps} 步`;
    }

    const nextCardEl = document.getElementById("prog-next-step-card");
    if (nextCardEl) {
      if (nextStep) {
        nextCardEl.className = "prog-next-step-card";
        nextCardEl.innerHTML = `
          <div class="prog-next-main">
            <div class="prog-next-head">
              <span class="badge badge-info">下一步</span>
              <span class="req-code mono">${esc(nextStep.step)}</span>
              <span class="prog-next-title">${esc(nextStep.short_title)}</span>
              <span class="badge badge-off">阶段 ${esc(nextStep.stage_key)}：${esc(nextStep.stage_name)}</span>
            </div>
            <div class="prog-next-what">${esc(nextStep.what_to_do)}</div>
          </div>
          <div class="prog-next-actions">
            <button type="button" id="btn-prog-next-step" class="btn btn-primary" data-step="${esc(nextStep.step)}">查看步骤详情</button>
          </div>
        `;
      } else {
        nextCardEl.className = "prog-next-step-card prog-next-step-done";
        nextCardEl.innerHTML = `
          <div class="prog-next-main">
            <div class="prog-next-head">
              <span class="badge badge-ok">全部计划步骤均已完成</span>
              <span class="muted-note">共 ${data.total_steps} / ${data.total_steps} 步已完成</span>
            </div>
          </div>
        `;
      }
    }

    // B1 阶段总览表
    const stagesTbody = document.getElementById("prog-stages-tbody");
    if (stagesTbody) {
      stagesTbody.innerHTML = stages
        .map((stage) => {
          const isOpen = openStageKeys.has(stage.key);
          const statusBadge = renderMilestoneStatusBadge(stage.milestone_status);
          const filePart =
            stage.milestone_passed && stage.milestone_file
              ? ` <code class="mono">${esc(stage.milestone_file)}</code>`
              : "";
          const targetSub = stage.milestone_target
            ? `<div class="item-sub prog-milestone-target-sub">目标：${esc(stage.milestone_target)}</div>`
            : !stage.milestone_passed
              ? `<div class="item-sub muted-note">未设或未过里程碑</div>`
              : "";
          const milestoneHtml = `<div class="prog-stage-milestone-cell"><div>${statusBadge}${filePart}</div>${targetSub}</div>`;

          return `
            <tr data-stage-key="${esc(stage.key)}">
              <td>
                <div class="item-title">阶段 ${esc(stage.key)}：${esc(stage.name)}</div>
                ${stage.stage_scope ? `<div class="item-sub">${esc(stage.stage_scope)}</div>` : ""}
              </td>
              <td>${renderStageStatusBadge(stage.status)}</td>
              <td class="mono">${stage.completed_steps} / ${stage.total_steps}</td>
              <td>${milestoneHtml}</td>
              <td class="col-actions">
                <div class="prog-stage-actions">
                  <button
                    type="button"
                    class="btn btn-sm prog-link-btn"
                    data-action="open-milestone"
                    data-key="milestone:${esc(stage.key)}"
                    data-stage-key="${esc(stage.key)}"
                  >查看里程碑</button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    data-action="toggle-stage"
                    data-key="stage:${esc(stage.key)}"
                    data-stage-key="${esc(stage.key)}"
                  >${isOpen ? "收起步骤" : "展开步骤"}</button>
                </div>
              </td>
            </tr>
          `;
        })
        .join("");
    }

    // B2 固定第 1–9 层汇总表
    const layersTbody = document.getElementById("prog-layers-tbody");
    if (layersTbody) {
      layersTbody.innerHTML = layers
        .map((layer) => {
          const hasCap = Number(layer.capability_count || 0) > 0;
          const labelHtml = hasCap
            ? `<button
                 type="button"
                 class="btn btn-sm prog-link-btn"
                 data-action="jump-wb-layer"
                 data-key="layer:${esc(layer.key)}"
                 data-layer-key="${esc(layer.key)}"
               >${esc(layer.display_label)}</button>`
            : `<span class="muted-note">${esc(layer.display_label)}</span>`;
          const capCountHtml = hasCap
            ? `<span>${layer.capability_count} 个能力</span>`
            : `<span class="badge badge-off">尚无能力</span>`;
          const caseCountsHtml = hasCap
            ? formatCaseCountsBadge(layer.case_counts, "无用例（0）")
            : `<span class="muted-note">-</span>`;
          const layerSteps = Array.isArray(layer.steps) ? layer.steps : [];
          const stepsHtml = layerSteps.length === 0
            ? `<span class="muted-note">—</span>`
            : `<div class="prog-step-chips-wrap">${layerSteps
                .map(
                  (st) =>
                    `<button
                       type="button"
                       class="btn btn-sm prog-step-chip mono"
                       data-action="open-step-from-layer"
                       data-key="${layer.number}:${esc(st)}"
                       data-step="${esc(st)}"
                     >${esc(st)}</button>`
                )
                .join("")}</div>`;

          return `
            <tr data-layer-number="${layer.number}" data-layer-key="${esc(layer.key)}">
              <td>${labelHtml}</td>
              <td>${capCountHtml}</td>
              <td>${caseCountsHtml}</td>
              <td>${stepsHtml}</td>
            </tr>
          `;
        })
        .join("");
    }

    // B3 各阶段可展开步骤列表
    const b3Container = document.getElementById("prog-b3-stages-container");
    if (b3Container) {
      b3Container.innerHTML = stages
        .map((stage) => {
          const isOpen = openStageKeys.has(stage.key);
          const steps = Array.isArray(stage.steps) ? stage.steps : [];
          const rowsHtml = steps
            .map((st) => {
              const summarySub =
                st.summary !== null && st.summary !== undefined && st.summary !== ""
                  ? `<div class="item-sub">${esc(st.summary)}</div>`
                  : "";
              const stLayers = Array.isArray(st.layers) ? st.layers : [];
              const layersHtml = stLayers.length > 0
                ? `<div class="prog-layer-chips">${stLayers
                    .map((l) => `<span class="badge badge-info">${esc(l.display_label)}</span>`)
                    .join("")}</div>`
                : `<span class="muted-note">—</span>`;
              const hasCases = st.case_counts && Number(st.case_counts.total || 0) > 0;
              const countsHtml = hasCases
                ? formatCaseCountsBadge(st.case_counts, "无用例组")
                : `<span class="muted-note">无用例组</span>`;

              return `
                <tr
                  class="clickable-row"
                  data-clickable="true"
                  data-action="open-step-row"
                  data-key="${esc(st.step)}"
                  data-step="${esc(st.step)}"
                >
                  <td>
                    <button
                      type="button"
                      class="btn btn-sm mono"
                      data-action="open-step"
                      data-key="${esc(st.step)}"
                      data-step="${esc(st.step)}"
                    >${esc(st.step)}</button>
                  </td>
                  <td>
                    <div class="item-title">${esc(st.short_title)}</div>
                    ${summarySub}
                  </td>
                  <td>${renderStepStatusBadge(st.status, st.merged_into)}</td>
                  <td>${layersHtml}</td>
                  <td>${countsHtml}</td>
                </tr>
              `;
            })
            .join("");

          return `
            <details class="prog-stage-details" data-stage-key="${esc(stage.key)}"${isOpen ? " open" : ""}>
              <summary
                class="prog-stage-summary"
                data-clickable="true"
                data-action="summary-stage"
                data-key="stage:${esc(stage.key)}"
              >
                <span class="prog-stage-summary-left">
                  <span class="prog-stage-summary-title">阶段 ${esc(stage.key)}：${esc(stage.name)}</span>
                  ${renderStageStatusBadge(stage.status)}
                </span>
                <span class="muted-note mono">${stage.completed_steps} / ${stage.total_steps} 步</span>
              </summary>
              <div class="prog-b3-milestone-bar">
                <div class="prog-b3-milestone-info">
                  ${renderMilestoneStatusBadge(stage.milestone_status)}
                  ${stage.milestone_passed && stage.milestone_file ? `<code class="mono">${esc(stage.milestone_file)}</code>` : ""}
                  ${stage.milestone_target ? `<span class="muted-note">里程碑目标：${esc(stage.milestone_target)}</span>` : ""}
                </div>
                <button
                  type="button"
                  class="btn btn-sm prog-link-btn"
                  data-action="open-milestone-b3"
                  data-key="milestone-b3:${esc(stage.key)}"
                  data-stage-key="${esc(stage.key)}"
                >查看里程碑详情 →</button>
              </div>
              <div class="table-wrap prog-stage-steps-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>步骤</th>
                      <th>简称与一句话交付</th>
                      <th>状态</th>
                      <th>所属层</th>
                      <th>用例通过 / 总数</th>
                    </tr>
                  </thead>
                  <tbody>${rowsHtml}</tbody>
                </table>
              </div>
            </details>
          `;
        })
        .join("");
    }

    syncStageToggleControls();
  }

  function renderFeatureCard(feat) {
    const kindMeta = FEATURE_KIND_META[feat.kind] || { label: feat.kind, cls: "badge-off" };
    let bodyHtml = "";

    if (feat.kind === "capability") {
      const caps = Array.isArray(feat.capabilities) ? feat.capabilities : [];
      const capsHtml = caps
        .map(
          (cap) => `
            <button
              type="button"
              class="btn btn-sm prog-cap-chip"
              data-action="jump-wb-cap"
              data-key="${esc(feat.id)}:${esc(cap.name)}"
              data-capability="${esc(cap.name)}"
            ><span class="mono">${esc(cap.name)}</span> · ${esc(cap.title)}（${esc(cap.layer?.display_label || "")}）</button>`
        )
        .join("");

      const tryouts = Array.isArray(feat.tryouts) ? feat.tryouts : [];
      const tryoutsHtml = tryouts
        .map((tr) => {
          const lr = tr.last_run || { status: "未运行", failure_reason: null };
          let runBadge = `<span class="badge badge-off">未运行</span>`;
          if (lr.status === "通过") {
            runBadge = `<span class="badge badge-ok">通过</span>`;
          } else if (lr.status === "失败") {
            runBadge = `<span class="badge badge-danger">失败</span>`;
          }
          const failReasonHtml =
            lr.status === "失败" && lr.failure_reason
              ? `<div class="prog-tryout-fail-reason">失败原因：${esc(lr.failure_reason)}</div>`
              : "";

          return `
            <div class="prog-tryout-item" data-tryout-case="${esc(tr.case)}">
              <div class="prog-tryout-head">
                <div class="prog-tryout-head-main">
                  <span class="req-code mono">${esc(tr.case)}</span>
                  <span class="prog-tryout-title">${esc(tr.title)}</span>
                  <code class="mono prog-tryout-cap">${esc(tr.capability)}</code>
                  ${runBadge}
                </div>
                <button
                  type="button"
                  class="btn btn-primary btn-sm"
                  data-action="try-capability"
                  data-key="${esc(tr.case)}"
                  data-capability="${esc(tr.capability)}"
                  data-case-id="${esc(tr.case)}"
                >去试</button>
              </div>
              ${failReasonHtml}
              <div class="prog-tryout-lookfor"><span class="prog-meta-label">看什么：</span>${esc(tr.look_for)}</div>
            </div>
          `;
        })
        .join("");

      bodyHtml = `
        <div class="prog-feature-meta-row">
          <span class="prog-meta-label">关联能力：</span>
          <div class="prog-step-chips-wrap">${capsHtml}</div>
        </div>
        <div class="prog-tryouts-wrap">${tryoutsHtml}</div>
      `;
    } else if (feat.kind === "page") {
      const tabKey = feat.page?.tab || "";
      const tabLabel = TAB_LABELS[tabKey] || tabKey;
      const locationText = feat.page?.location || "";
      const tryouts = Array.isArray(feat.tryouts) ? feat.tryouts : [];
      const tryoutsHtml = tryouts
        .map((tr, idx) => {
          const stepsItems = (Array.isArray(tr.steps) ? tr.steps : [])
            .map((s) => `<li>${esc(s)}</li>`)
            .join("");
          return `
            <div class="prog-tryout-item">
              <div class="prog-tryout-head">
                <div class="prog-tryout-head-main">
                  <span class="prog-meta-label">页面试验 #${idx + 1}</span>
                  <span class="muted-note">冒烟测试：<code class="mono">${esc(tr.test)}</code></span>
                </div>
                <button
                  type="button"
                  class="btn btn-primary btn-sm"
                  data-action="try-page"
                  data-key="${esc(feat.id)}:${idx}"
                  data-target-tab="${esc(tabKey)}"
                >去试</button>
              </div>
              <ol class="prog-tryout-steps">${stepsItems}</ol>
              <div class="prog-tryout-lookfor"><span class="prog-meta-label">看什么：</span>${esc(tr.look_for)}</div>
            </div>
          `;
        })
        .join("");

      bodyHtml = `
        <div class="prog-feature-meta-row">
          <span class="prog-meta-label">页面位置：</span>
          <span class="badge badge-info">${esc(tabLabel)}（${esc(tabKey)}）</span>
          <span>${esc(locationText)}</span>
        </div>
        <div class="prog-tryouts-wrap">${tryoutsHtml}</div>
      `;
    } else if (feat.kind === "api") {
      const endpoints = Array.isArray(feat.endpoints) ? feat.endpoints : [];
      const epHtml = endpoints
        .map((ep) => `<code class="mono prog-endpoint-chip">${esc(ep)}</code>`)
        .join("");
      const tryouts = Array.isArray(feat.tryouts) ? feat.tryouts : [];
      const tryoutsHtml = tryouts
        .map(
          (tr, idx) => `
            <div class="prog-tryout-item">
              <div class="prog-tryout-head">
                <div class="prog-tryout-head-main">
                  <span class="prog-meta-label">接口验证 #${idx + 1}</span>
                  <span class="muted-note">测试方法：<code class="mono">${esc(tr.test)}</code></span>
                </div>
              </div>
              <div class="prog-tryout-lookfor"><span class="prog-meta-label">看什么：</span>${esc(tr.look_for)}</div>
            </div>
          `
        )
        .join("");

      bodyHtml = `
        <div class="prog-feature-meta-row">
          <span class="prog-meta-label">提供接口：</span>
          <div class="prog-step-chips-wrap">${epHtml}</div>
        </div>
        <div class="prog-tryouts-wrap">${tryoutsHtml}</div>
      `;
    } else if (feat.kind === "document") {
      const files = Array.isArray(feat.files) ? feat.files : [];
      const filesHtml = files
        .map((f) => `<li><code class="mono">${esc(f)}</code></li>`)
        .join("");
      bodyHtml = `
        <div class="prog-feature-meta-row">
          <span class="prog-meta-label">交付文件：</span>
          <ul class="prog-files-list">${filesHtml}</ul>
        </div>
      `;
    }

    return `
      <article class="prog-feature-card" data-feature-id="${esc(feat.id)}" data-feature-kind="${esc(feat.kind)}">
        <div class="prog-feature-head">
          <span class="req-code mono">${esc(feat.id)}</span>
          <span class="badge ${kindMeta.cls}">${esc(kindMeta.label)}</span>
          <h4 class="prog-feature-title">${esc(feat.title)}</h4>
        </div>
        <p class="prog-feature-desc">${esc(feat.description)}</p>
        ${bodyHtml}
      </article>
    `;
  }

  function renderStepDetail(detail, runBannerSummary) {
    const titleEl = document.getElementById("prog-detail-title");
    if (titleEl) {
      titleEl.textContent = `${detail.step} · ${detail.short_title}`;
    }

    const badgesEl = document.getElementById("prog-detail-badges");
    if (badgesEl) {
      const badgeParts = [
        `<span class="badge badge-off">阶段 ${esc(detail.stage_key)}：${esc(detail.stage_name)}</span>`,
        renderStepStatusBadge(detail.status, detail.merged_into)
      ];
      if (detail.status === "已并入" && detail.merged_into) {
        badgeParts.push(
          `<button
             type="button"
             class="btn btn-sm prog-link-btn"
             data-action="open-merged-step"
             data-key="${esc(detail.merged_into)}"
             data-step="${esc(detail.merged_into)}"
           >查看并入目标 ${esc(detail.merged_into)} →</button>`
        );
      }
      const stepLayers = Array.isArray(detail.layers) ? detail.layers : [];
      if (stepLayers.length > 0) {
        for (const l of stepLayers) {
          badgeParts.push(`<span class="badge badge-info">所属层：${esc(l.display_label)}</span>`);
        }
      } else {
        badgeParts.push(`<span class="badge badge-off">所属层：无</span>`);
      }
      badgesEl.innerHTML = badgeParts.join("");
    }

    const caseGroups = Array.isArray(detail.case_groups) ? detail.case_groups : [];
    const caseSummaryEl = document.getElementById("prog-detail-case-summary");
    if (caseSummaryEl) {
      caseSummaryEl.innerHTML = caseGroups.length > 0
        ? formatCaseCountsBadge(detail.case_counts, "无用例（0）")
        : `<span class="badge badge-off">无关联实现用例组</span>`;
    }

    const runBtn = document.getElementById("btn-prog-run-step-cases");
    if (runBtn) {
      runBtn.disabled = caseGroups.length === 0 || isRunningStepCases;
      runBtn.textContent = isRunningStepCases ? "运行中…" : "运行这一步的全部用例";
    }

    const runBannerEl = document.getElementById("prog-run-banner");
    if (runBannerEl) {
      if (runBannerSummary) {
        const ok = runBannerSummary.failedCases === 0;
        runBannerEl.className = "wb-batch-banner " + (ok ? "wb-batch-ok" : "wb-batch-fail");
        runBannerEl.textContent =
          `已完成本步全部用例运行（共 ${runBannerSummary.groupCount} 个用例组，` +
          `${runBannerSummary.totalCases} 个用例：${runBannerSummary.passedCases} 个通过，` +
          `${runBannerSummary.failedCases} 个失败）。`;
      } else {
        runBannerEl.className = "wb-batch-banner hidden";
        runBannerEl.textContent = "";
      }
    }

    const summaryBox = document.getElementById("prog-detail-summary-box");
    if (summaryBox) {
      if (detail.summary !== null && detail.summary !== undefined) {
        const mergedHint =
          detail.status === "已并入" && detail.merged_into
            ? `<div class="muted-note prog-merged-note">本步骤已并入步骤 ${esc(detail.merged_into)} 一并交付，功能清单与试验请查看步骤 ${esc(detail.merged_into)}。</div>`
            : "";
        summaryBox.innerHTML = `<div>${esc(detail.summary)}</div>${mergedHint}`;
      } else {
        summaryBox.innerHTML = `<div class="muted-note">该步骤尚未开始（仓库中尚无交付说明）。</div>`;
      }
    }

    const whatEl = document.getElementById("prog-plan-what");
    const accEl = document.getElementById("prog-plan-acceptance");
    const specEl = document.getElementById("prog-plan-spec");
    if (whatEl) whatEl.textContent = detail.what_to_do || "";
    if (accEl) accEl.textContent = detail.acceptance || "";
    if (specEl) specEl.textContent = detail.spec || "";

    const caseGroupsBox = document.getElementById("prog-detail-case-groups-box");
    if (caseGroupsBox) {
      if (caseGroups.length === 0) {
        caseGroupsBox.innerHTML = `<div class="concept-card-box muted-note">本步无关联实现用例组。</div>`;
      } else {
        const cgRows = caseGroups
          .map((cg) => {
            const cc = cg.case_counts || { total: 0, executed: 0, passed: 0, failed: 0 };
            return `
              <tr data-case-group="${esc(cg.group)}">
                <td class="mono item-title">${esc(cg.group)}</td>
                <td>${esc(cg.title)}</td>
                <td><code class="mono">${esc(cg.node_id)}</code></td>
                <td class="mono">${cc.total}</td>
                <td class="mono">${cc.executed}</td>
                <td class="mono">${cc.passed}</td>
                <td class="mono">${cc.failed}</td>
                <td>${formatCaseCountsBadge(cc, "无用例（0）")}</td>
              </tr>
            `;
          })
          .join("");
        caseGroupsBox.innerHTML = `
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>用例组</th>
                  <th>名称</th>
                  <th>验证台运行节点</th>
                  <th>总数</th>
                  <th>已运行</th>
                  <th>通过</th>
                  <th>失败</th>
                  <th>运行状态</th>
                </tr>
              </thead>
              <tbody>${cgRows}</tbody>
            </table>
          </div>
        `;
      }
    }

    const featuresListEl = document.getElementById("prog-b5-features-list");
    if (featuresListEl) {
      const features = Array.isArray(detail.features) ? detail.features : [];
      if (features.length === 0) {
        if (detail.status === "已并入") {
          featuresListEl.innerHTML = `<div class="concept-card-box muted-note">本步已并入步骤 ${esc(detail.merged_into || "")}，无独立功能条目。</div>`;
        } else {
          featuresListEl.innerHTML = `<div class="concept-card-box muted-note">该步骤尚未开始，暂无已交付功能。</div>`;
        }
      } else {
        featuresListEl.innerHTML = features.map((f) => renderFeatureCard(f)).join("");
      }
    }

    const notIncBox = document.getElementById("prog-detail-not-included-box");
    if (notIncBox) {
      const notInc = Array.isArray(detail.not_included) ? detail.not_included : [];
      if (notInc.length === 0) {
        notIncBox.innerHTML = `<div class="concept-card-box muted-note">无单独列出的排除事项。</div>`;
      } else {
        notIncBox.innerHTML = `<ul class="prog-not-included-list">${notInc
          .map((item) => `<li>${esc(item)}</li>`)
          .join("")}</ul>`;
      }
    }
  }

  function renderMilestoneDetail(detail) {
    const titleEl = document.getElementById("prog-milestone-title");
    if (titleEl) {
      titleEl.textContent = `阶段 ${detail.stage_key}：${detail.stage_name} · 里程碑详情`;
    }

    const badgesEl = document.getElementById("prog-milestone-badges");
    if (badgesEl) {
      const badgeParts = [
        renderStageStatusBadge(detail.status),
        renderMilestoneStatusBadge(detail.milestone_status),
        `<span class="badge badge-off mono">完成步数 ${detail.completed_steps} / ${detail.total_steps}</span>`,
        `<span class="badge badge-info">交付功能 ${Number(detail.feature_count || 0)} 项</span>`
      ];
      const cc = detail.case_counts || { total: 0, executed: 0, passed: 0, failed: 0 };
      if (Number(cc.total || 0) > 0) {
        badgeParts.push(formatCaseCountsBadge(cc, "无用例组"));
      } else {
        badgeParts.push(`<span class="badge badge-off">无关联实现用例组</span>`);
      }
      const stageLayers = Array.isArray(detail.layers) ? detail.layers : [];
      if (stageLayers.length > 0) {
        for (const l of stageLayers) {
          badgeParts.push(`<span class="badge badge-info">涉及层：${esc(l.display_label)}</span>`);
        }
      } else {
        badgeParts.push(`<span class="badge badge-off">涉及层：无</span>`);
      }
      badgesEl.innerHTML = badgeParts.join("");
    }

    const prevBtn = document.getElementById("btn-prog-prev-milestone");
    if (prevBtn) {
      if (detail.prev_stage_key) {
        prevBtn.disabled = false;
        prevBtn.setAttribute("data-stage-key", detail.prev_stage_key);
        prevBtn.textContent = `← 上一阶段（阶段 ${detail.prev_stage_key}）`;
      } else {
        prevBtn.disabled = true;
        prevBtn.removeAttribute("data-stage-key");
        prevBtn.textContent = "← 上一阶段";
      }
    }

    const nextBtn = document.getElementById("btn-prog-next-milestone");
    if (nextBtn) {
      if (detail.next_stage_key) {
        nextBtn.disabled = false;
        nextBtn.setAttribute("data-stage-key", detail.next_stage_key);
        nextBtn.textContent = `下一阶段（阶段 ${detail.next_stage_key}）→`;
      } else {
        nextBtn.disabled = true;
        nextBtn.removeAttribute("data-stage-key");
        nextBtn.textContent = "下一阶段 →";
      }
    }

    const goalBox = document.getElementById("prog-milestone-goal-box");
    if (goalBox) {
      const scopeText = detail.stage_scope
        ? esc(detail.stage_scope)
        : "（当前计划未单列第三节阶段内容摘要）";
      const targetText = detail.milestone_target
        ? esc(detail.milestone_target)
        : "（当前计划未单列第三节里程碑验收目标）";
      goalBox.innerHTML = `
        <div class="prog-plan-item">
          <div class="prog-plan-label">阶段定位与核心范围（计划第三、四节）</div>
          <div class="prog-plan-val"><strong>阶段 ${esc(detail.stage_key)}：${esc(detail.raw_heading_title)}</strong></div>
          <div class="prog-plan-val">${scopeText}</div>
        </div>
        <div class="prog-plan-item prog-milestone-target-card">
          <div class="prog-plan-label">里程碑验收标准（怎么验证）</div>
          <div class="prog-plan-val">${targetText}</div>
        </div>
      `;
    }

    const achBox = document.getElementById("prog-milestone-achievements-box");
    if (achBox) {
      const achievements = Array.isArray(detail.achievements) ? detail.achievements : [];
      const rowsHtml = achievements
        .map((ach) => {
          const isStarted = ach.status !== "未开始";
          const mainSummaryHtml = isStarted && ach.summary
            ? `<div class="prog-ms-ach-summary">${esc(ach.summary)}</div>`
            : `<div class="item-sub">做什么：${esc(ach.what_to_do)}</div>
               <div class="item-sub muted-note">验收：${esc(ach.acceptance)}（规范：${esc(ach.spec)}）</div>`;

          const featTitles = Array.isArray(ach.feature_titles) ? ach.feature_titles : [];
          let featHtml = `<span class="muted-note">待实现</span>`;
          if (featTitles.length > 0) {
            featHtml = `<div class="prog-step-chips-wrap">${featTitles
              .map((ft) => `<span class="prog-ms-feat-chip">${esc(ft)}</span>`)
              .join("")}</div>`;
          } else if (ach.status === "已并入") {
            featHtml = `<span class="muted-note">并入步骤 ${esc(ach.merged_into || "")}</span>`;
          }

          const cgs = Array.isArray(ach.case_groups) ? ach.case_groups : [];
          const hasCases = ach.case_counts && Number(ach.case_counts.total || 0) > 0;
          const countsHtml = hasCases
            ? `<div>${formatCaseCountsBadge(ach.case_counts, "无用例组")}</div>
               <div class="item-sub mono">${esc(cgs.join("、"))}</div>`
            : `<span class="muted-note">无用例组</span>`;

          return `
            <tr data-milestone-step="${esc(ach.step)}">
              <td>
                <button
                  type="button"
                  class="btn btn-sm mono"
                  data-action="open-step-from-milestone"
                  data-key="ms-step:${esc(ach.step)}"
                  data-step="${esc(ach.step)}"
                >${esc(ach.step)}</button>
              </td>
              <td>${renderStepStatusBadge(ach.status, ach.merged_into)}</td>
              <td>
                <div class="item-title">${esc(ach.short_title)}</div>
                ${mainSummaryHtml}
              </td>
              <td>${featHtml}</td>
              <td>${countsHtml}</td>
            </tr>
          `;
        })
        .join("");

      achBox.innerHTML = `
        <div class="table-wrap">
          <table id="prog-milestone-achievements-table">
            <thead>
              <tr>
                <th>步骤</th>
                <th>状态</th>
                <th>核心成就 / 计划目标</th>
                <th>交付功能</th>
                <th>用例通过 / 总数</th>
              </tr>
            </thead>
            <tbody>${rowsHtml}</tbody>
          </table>
        </div>
      `;
    }

    const reportBox = document.getElementById("prog-milestone-report-box");
    if (reportBox) {
      if (detail.milestone_passed && detail.report) {
        const rep = detail.report;
        const metaList = Array.isArray(rep.metadata) ? rep.metadata : [];
        const metaHtml = metaList.length > 0
          ? `<div class="prog-ms-meta-grid">${metaList
              .map(
                (m) => `
                  <div class="prog-ms-meta-item">
                    <div class="prog-plan-label">${esc(m.label)}</div>
                    <div class="prog-ms-meta-val">${renderInlineMarkdown(m.value)}</div>
                  </div>
                `
              )
              .join("")}</div>`
          : "";

        const sections = Array.isArray(rep.sections) ? rep.sections : [];
        const sectionsHtml = sections
          .map((sec, idx) => {
            const sumItems = Array.isArray(sec.summary) ? sec.summary : [];
            const sumHtml = sumItems.length > 0
              ? `<div class="prog-ms-sec-highlights">
                   <div class="prog-plan-label">章节核心要点</div>
                   <ul>${sumItems.map((s) => `<li>${esc(s)}</li>`).join("")}</ul>
                 </div>`
              : "";
            return `
              <details class="prog-ms-section-details" data-section-index="${idx}"${idx === 0 ? " open" : ""}>
                <summary
                  class="prog-stage-summary"
                  data-clickable="true"
                  data-action="toggle-ms-section"
                  data-key="ms-sec:${esc(detail.stage_key)}:${idx}"
                >
                  <span class="prog-stage-summary-left">
                    <span class="prog-stage-summary-title">${esc(sec.heading)}</span>
                  </span>
                  <span class="muted-note">${sumItems.length > 0 ? `提炼要点 ${sumItems.length} 条` : "展开原文"}</span>
                </summary>
                <div class="prog-ms-section-body">
                  ${sumHtml}
                  <div class="prog-ms-markdown-body">${renderSafeMarkdownBlock(sec.content_markdown)}</div>
                </div>
              </details>
            `;
          })
          .join("");

        reportBox.innerHTML = `
          <div class="prog-ms-report-shell">
            <div class="prog-ms-report-header">
              <div class="prog-next-head">
                <span class="badge badge-ok">已归档核验报告</span>
                <code class="mono">${esc(detail.milestone_file || "")}</code>
              </div>
              <h4 class="prog-ms-report-doc-title">${esc(rep.document_title)}</h4>
            </div>
            ${metaHtml}
            <div class="prog-stages-container">${sectionsHtml}</div>
          </div>
        `;
      } else if (detail.milestone_status === "不设独立门禁") {
        const jumpStage4Html =
          detail.stage_key === "P"
            ? `<div class="prog-ms-empty-actions">
                 <button
                   type="button"
                   class="btn btn-sm btn-primary"
                   data-action="open-related-milestone"
                   data-key="related-ms:4"
                   data-stage-key="4"
                 >查看一并验收的阶段 4 里程碑档案 →</button>
               </div>`
            : "";
        reportBox.innerHTML = `
          <div class="concept-card-box prog-ms-empty-card">
            <div class="prog-ms-empty-title"><span class="badge badge-info">不设独立门禁</span> 本阶段按计划第三节不单独设立里程碑停机门禁</div>
            <p class="muted-note">本阶段全部步骤的核心交付与核对规则已列于上方“阶段核心成就与步骤交付底账”；其中阶段 P（构建进度）已在阶段 4 里程碑隔离验证与真实浏览器走查中一并完成验收留痕。</p>
            ${jumpStage4Html}
          </div>
        `;
      } else if (detail.milestone_status === "阶段已完成（对话评审封板）") {
        reportBox.innerHTML = `
          <div class="concept-card-box prog-ms-empty-card">
            <div class="prog-ms-empty-title"><span class="badge badge-ok">阶段已完成（对话评审封板）</span> 历史封板阶段（早于阶段 2 引入独立里程碑归档机制）</div>
            <p class="muted-note">阶段 ${esc(detail.stage_key)} 在项目初期通过对话评审与验证台回归完成封板，当时尚未设立 <code>docs/milestones/stage-*.md</code> 归档目录；为坚守真实底账原则不补造事后追认档案，本阶段全部 ${detail.total_steps} 个步骤的交付产物、已注册能力与回归用例统计均已完整列于上方底账，点击任一步骤即可进入验证台现场核验。</p>
          </div>
        `;
      } else if (detail.milestone_status === "待里程碑验证") {
        reportBox.innerHTML = `
          <div class="concept-card-box prog-ms-empty-card">
            <div class="prog-ms-empty-title"><span class="badge badge-warn">待里程碑验证</span> 本阶段步骤已全部合入，待执行隔离里程碑验证与复盘归档</div>
            <p class="muted-note">阶段 ${esc(detail.stage_key)} 的 ${detail.completed_steps} / ${detail.total_steps} 个步骤均已完成交付说明核对，尚待在独立临时库与隔离演示实例上完成里程碑验收并归档 <code>docs/milestones/stage-${esc(detail.stage_key)}.md</code>。</p>
          </div>
        `;
      } else {
        const remaining = Math.max(0, Number(detail.total_steps || 0) - Number(detail.completed_steps || 0));
        reportBox.innerHTML = `
          <div class="concept-card-box prog-ms-empty-card">
            <div class="prog-ms-empty-title"><span class="badge badge-off">待推进</span> 后续里程碑规划（尚有 ${remaining} 个步骤待推进）</div>
            <p class="muted-note">待阶段 ${esc(detail.stage_key)} 全部 ${detail.total_steps} 个步骤实现合入后，将按上方“里程碑验收标准”在独立临时库与隔离实例上执行机械回归、参考实现双算与视觉走查，并归档 <code>docs/milestones/stage-${esc(detail.stage_key)}.md</code>。</p>
          </div>
        `;
      }
    }
  }

  function renderStepNotFound(message) {
    clearAllProgressDynamicContent();
    const msgEl = document.getElementById("prog-step-not-found-msg");
    if (msgEl) {
      msgEl.textContent = message || `计划步骤不存在：${currentStepId || ""}`;
    }
    setExclusiveView("not-found");
  }

  function renderMilestoneNotFound(message) {
    clearAllProgressDynamicContent();
    const msgEl = document.getElementById("prog-milestone-not-found-msg");
    if (msgEl) {
      msgEl.textContent = message || `计划阶段不存在：${currentMilestoneStageKey || ""}`;
    }
    setExclusiveView("milestone-not-found");
  }

  function renderSourceError(errData, httpStatus) {
    clearAllProgressDynamicContent();
    const headlineEl = document.getElementById("prog-error-headline");
    const tbodyEl = document.getElementById("prog-issues-tbody");
    if (headlineEl) {
      headlineEl.textContent =
        errData && errData.message
          ? errData.message
          : `构建进度与交付说明读取核对失败（HTTP ${httpStatus}）`;
    }
    if (tbodyEl) {
      const issues = errData && Array.isArray(errData.issues) ? errData.issues : [];
      if (issues.length === 0) {
        tbodyEl.innerHTML = `<tr><td colspan="3" class="muted-note">未能获取具体核对问题明细</td></tr>`;
      } else {
        tbodyEl.innerHTML = issues
          .map(
            (iss) => `
              <tr>
                <td class="mono">${esc(iss.file)}</td>
                <td><span class="badge badge-danger mono">${esc(iss.rule)}</span></td>
                <td>${esc(iss.message)}</td>
              </tr>
            `
          )
          .join("");
      }
    }
    setExclusiveView("source-error");
  }

  async function doRefresh(seq) {
    if (currentView === "milestone" && currentMilestoneStageKey !== null) {
      const targetStage = currentMilestoneStageKey;
      if (!targetStage || targetStage.includes("/")) {
        const checkRes = await progressFetch("/api/progress");
        if (seq !== refreshSeq) return;
        if (!checkRes.ok) {
          renderSourceError(checkRes.data, checkRes.status);
          return;
        }
        renderMilestoneNotFound(`计划阶段不存在：${targetStage}`);
        return;
      }

      const res = await progressFetch(`/api/progress/milestones/${encodeURIComponent(targetStage)}`);
      if (seq !== refreshSeq) return;
      if (res.ok && res.data) {
        currentMilestoneDetail = res.data;
        renderMilestoneDetail(res.data);
        setExclusiveView("milestone");
      } else if (res.status === 404 && res.data && res.data.error === "MILESTONE_STAGE_NOT_FOUND") {
        renderMilestoneNotFound(res.data.message || `计划阶段不存在：${targetStage}`);
      } else {
        renderSourceError(res.data, res.status);
      }
      return;
    }

    if (currentView === "detail" && currentStepId) {
      const targetStep = currentStepId;
      // 含 "/" 的非法步骤锚点：先走 GET /api/progress 执行 R1-R8 核对（500 优先于未找到提示）
      if (targetStep.includes("/")) {
        const checkRes = await progressFetch("/api/progress");
        if (seq !== refreshSeq) return;
        if (!checkRes.ok) {
          renderSourceError(checkRes.data, checkRes.status);
          return;
        }
        renderStepNotFound(`计划步骤不存在：${targetStep}`);
        return;
      }

      const res = await progressFetch(`/api/progress/steps/${encodeURIComponent(targetStep)}`);
      if (seq !== refreshSeq) return;
      if (res.ok && res.data) {
        currentStepDetail = res.data;
        renderStepDetail(res.data, null);
        setExclusiveView("detail");
      } else if (res.status === 404 && res.data && res.data.error === "STEP_NOT_FOUND") {
        renderStepNotFound(res.data.message || `计划步骤不存在：${targetStep}`);
      } else {
        renderSourceError(res.data, res.status);
      }
      return;
    }

    const res = await progressFetch("/api/progress");
    if (seq !== refreshSeq) return;
    if (res.ok && res.data) {
      renderOverview(res.data);
      setExclusiveView("overview");
    } else {
      renderSourceError(res.data, res.status);
    }
  }

  function refresh(options = {}) {
    bindEventsOnce();
    const forceNew = Boolean(options && options.forceNew);
    const targetKey = currentTargetKey();
    if (!forceNew && inFlightRefresh && inFlightTargetKey === targetKey) {
      return inFlightRefresh;
    }

    const seq = ++refreshSeq;
    inFlightTargetKey = targetKey;
    const p = doRefresh(seq).finally(() => {
      if (inFlightRefresh === p) {
        inFlightRefresh = null;
        inFlightTargetKey = null;
      }
    });
    inFlightRefresh = p;
    return p;
  }

  function openOverview(updateHash = true) {
    bindEventsOnce();
    currentView = "overview";
    currentStepId = null;
    currentMilestoneStageKey = null;
    if (updateHash) {
      window.location.hash = "progress";
    }
    return refresh({ forceNew: true });
  }

  function openStepDetail(stepId, updateHash = true) {
    bindEventsOnce();
    if (!stepId) {
      return openOverview(updateHash);
    }
    currentView = "detail";
    currentStepId = String(stepId);
    currentMilestoneStageKey = null;
    if (updateHash) {
      window.location.hash = `progress/${currentStepId}`;
    }
    return refresh({ forceNew: true });
  }

  function openMilestoneDetail(stageKey, updateHash = true) {
    bindEventsOnce();
    if (stageKey === null || stageKey === undefined || String(stageKey) === "") {
      return openOverview(updateHash);
    }
    currentView = "milestone";
    currentMilestoneStageKey = String(stageKey);
    currentStepId = null;
    if (updateHash) {
      window.location.hash = `progress/${MILESTONE_HASH_PREFIX}${currentMilestoneStageKey}`;
    }
    return refresh({ forceNew: true });
  }

  function activate(target) {
    bindEventsOnce();
    if (target && target !== "overview") {
      const targetStr = String(target);
      if (targetStr.startsWith(MILESTONE_HASH_PREFIX)) {
        currentView = "milestone";
        currentMilestoneStageKey = targetStr.slice(MILESTONE_HASH_PREFIX.length);
        currentStepId = null;
      } else {
        currentView = "detail";
        currentStepId = targetStr;
        currentMilestoneStageKey = null;
      }
    } else {
      currentView = "overview";
      currentStepId = null;
      currentMilestoneStageKey = null;
    }
    return refresh();
  }

  async function runCurrentStepCaseGroups() {
    if (
      isRunningStepCases ||
      !currentStepDetail ||
      !Array.isArray(currentStepDetail.case_groups) ||
      currentStepDetail.case_groups.length === 0
    ) {
      return;
    }

    const targetStep = currentStepDetail.step;
    const groups = currentStepDetail.case_groups.slice();
    isRunningStepCases = true;

    const runBtn = document.getElementById("btn-prog-run-step-cases");
    if (runBtn) {
      runBtn.disabled = true;
      runBtn.textContent = "运行中…";
    }

    let totalCases = 0;
    let passedCases = 0;
    let failedCases = 0;

    try {
      for (const cg of groups) {
        const runRes = await progressFetch("/api/workbench/run", {
          method: "POST",
          body: JSON.stringify({ nodeId: cg.node_id })
        });
        if (!runRes.ok || !runRes.data) {
          const bannerEl = document.getElementById("prog-run-banner");
          if (bannerEl) {
            bannerEl.className = "wb-batch-banner wb-batch-fail";
            bannerEl.textContent =
              `运行用例组 ${cg.group} 失败：` +
              ((runRes.data && (runRes.data.message || runRes.data.error)) || `HTTP ${runRes.status}`);
          }
          return;
        }
        totalCases += Number(runRes.data.totalCases || 0);
        passedCases += Number(runRes.data.passedCases || 0);
        failedCases += Number(runRes.data.failedCases || 0);
      }

      const seq = ++refreshSeq;
      const detailRes = await progressFetch(`/api/progress/steps/${encodeURIComponent(targetStep)}`);
      if (seq !== refreshSeq) return;
      if (detailRes.ok && detailRes.data) {
        isRunningStepCases = false;
        if (currentView === "detail" && currentStepId === targetStep) {
          currentStepDetail = detailRes.data;
          renderStepDetail(detailRes.data, {
            groupCount: groups.length,
            totalCases,
            passedCases,
            failedCases
          });
          setExclusiveView("detail");
        }
      } else if (detailRes.status === 404 && detailRes.data && detailRes.data.error === "STEP_NOT_FOUND") {
        isRunningStepCases = false;
        renderStepNotFound(detailRes.data.message);
      } else {
        isRunningStepCases = false;
        renderSourceError(detailRes.data, detailRes.status);
      }
    } finally {
      isRunningStepCases = false;
      const btnNow = document.getElementById("btn-prog-run-step-cases");
      if (btnNow) {
        const hasGroups =
          currentStepDetail &&
          Array.isArray(currentStepDetail.case_groups) &&
          currentStepDetail.case_groups.length > 0;
        btnNow.disabled = !hasGroups;
        btnNow.textContent = "运行这一步的全部用例";
      }
    }
  }

  function bindEventsOnce() {
    if (initialized) return;
    initialized = true;

    const nextCard = document.getElementById("prog-next-step-card");
    if (nextCard) {
      nextCard.addEventListener("click", (e) => {
        const btn = e.target.closest("#btn-prog-next-step");
        if (!btn) return;
        const step = btn.getAttribute("data-step");
        if (step) {
          openStepDetail(step, true);
        }
      });
    }

    const stagesTbody = document.getElementById("prog-stages-tbody");
    if (stagesTbody) {
      stagesTbody.addEventListener("click", (e) => {
        const msBtn = e.target.closest("button[data-action='open-milestone']");
        if (msBtn) {
          const stageKey = msBtn.getAttribute("data-stage-key");
          if (stageKey) {
            openMilestoneDetail(stageKey, true);
          }
          return;
        }
        const btn = e.target.closest("button[data-action='toggle-stage']");
        if (!btn) return;
        const stageKey = btn.getAttribute("data-stage-key");
        if (!stageKey) return;
        const b3Container = document.getElementById("prog-b3-stages-container");
        if (!b3Container) return;
        const detailsList = b3Container.querySelectorAll("details.prog-stage-details");
        for (const d of detailsList) {
          if (d.getAttribute("data-stage-key") === stageKey) {
            d.open = !d.open;
            syncStageToggleControls();
            if (d.open) {
              d.scrollIntoView({ behavior: "instant", block: "nearest" });
            }
            break;
          }
        }
      });
    }

    const layersTbody = document.getElementById("prog-layers-tbody");
    if (layersTbody) {
      layersTbody.addEventListener("click", (e) => {
        const layerBtn = e.target.closest("button[data-action='jump-wb-layer']");
        if (layerBtn) {
          const layerKey = layerBtn.getAttribute("data-layer-key");
          if (layerKey && window.BatonApp && typeof window.BatonApp.requestSwitchTab === "function") {
            window.BatonApp.requestSwitchTab("workbench", "defer", () => {
              if (window.BatonWorkbench && typeof window.BatonWorkbench.openLayer === "function") {
                return window.BatonWorkbench.openLayer(layerKey);
              }
            });
          }
          return;
        }
        const stepBtn = e.target.closest("button[data-action='open-step-from-layer']");
        if (stepBtn) {
          const step = stepBtn.getAttribute("data-step");
          if (step) {
            openStepDetail(step, true);
          }
        }
      });
    }

    const expandAllBtn = document.getElementById("btn-prog-expand-all-stages");
    if (expandAllBtn) {
      expandAllBtn.addEventListener("click", () => {
        const b3Container = document.getElementById("prog-b3-stages-container");
        if (!b3Container) return;
        b3Container.querySelectorAll("details.prog-stage-details").forEach((d) => {
          d.open = true;
        });
        syncStageToggleControls();
      });
    }

    const collapseAllBtn = document.getElementById("btn-prog-collapse-all-stages");
    if (collapseAllBtn) {
      collapseAllBtn.addEventListener("click", () => {
        const b3Container = document.getElementById("prog-b3-stages-container");
        if (!b3Container) return;
        b3Container.querySelectorAll("details.prog-stage-details").forEach((d) => {
          d.open = false;
        });
        syncStageToggleControls();
      });
    }

    const b3Container = document.getElementById("prog-b3-stages-container");
    if (b3Container) {
      b3Container.addEventListener(
        "toggle",
        (e) => {
          if (e.target && e.target.classList && e.target.classList.contains("prog-stage-details")) {
            syncStageToggleControls();
          }
        },
        true
      );

      b3Container.addEventListener("click", (e) => {
        const msB3Btn = e.target.closest("button[data-action='open-milestone-b3']");
        if (msB3Btn) {
          const stageKey = msB3Btn.getAttribute("data-stage-key");
          if (stageKey) {
            openMilestoneDetail(stageKey, true);
          }
          return;
        }
        const stepBtn = e.target.closest("button[data-action='open-step']");
        if (stepBtn) {
          const step = stepBtn.getAttribute("data-step");
          if (step) {
            openStepDetail(step, true);
          }
          return;
        }
        const stepRow = e.target.closest("tr[data-action='open-step-row']");
        if (stepRow) {
          const step = stepRow.getAttribute("data-step");
          if (step) {
            openStepDetail(step, true);
          }
        }
      });
    }

    const backBtn = document.getElementById("btn-prog-back");
    if (backBtn) {
      backBtn.addEventListener("click", () => {
        openOverview(true);
      });
    }

    const msBackBtn = document.getElementById("btn-prog-milestone-back");
    if (msBackBtn) {
      msBackBtn.addEventListener("click", () => {
        openOverview(true);
      });
    }

    const notFoundBackBtn = document.getElementById("btn-prog-not-found-back");
    if (notFoundBackBtn) {
      notFoundBackBtn.addEventListener("click", () => {
        openOverview(true);
      });
    }

    const msNotFoundBackBtn = document.getElementById("btn-prog-milestone-not-found-back");
    if (msNotFoundBackBtn) {
      msNotFoundBackBtn.addEventListener("click", () => {
        openOverview(true);
      });
    }

    const prevMsBtn = document.getElementById("btn-prog-prev-milestone");
    if (prevMsBtn) {
      prevMsBtn.addEventListener("click", () => {
        const key = prevMsBtn.getAttribute("data-stage-key");
        if (key) {
          openMilestoneDetail(key, true);
        }
      });
    }

    const nextMsBtn = document.getElementById("btn-prog-next-milestone");
    if (nextMsBtn) {
      nextMsBtn.addEventListener("click", () => {
        const key = nextMsBtn.getAttribute("data-stage-key");
        if (key) {
          openMilestoneDetail(key, true);
        }
      });
    }

    const msAchBox = document.getElementById("prog-milestone-achievements-box");
    if (msAchBox) {
      msAchBox.addEventListener("click", (e) => {
        const stepBtn = e.target.closest("button[data-action='open-step-from-milestone']");
        if (!stepBtn) return;
        const step = stepBtn.getAttribute("data-step");
        if (step) {
          openStepDetail(step, true);
        }
      });
    }

    const msReportBox = document.getElementById("prog-milestone-report-box");
    if (msReportBox) {
      msReportBox.addEventListener("click", (e) => {
        const relBtn = e.target.closest("button[data-action='open-related-milestone']");
        if (!relBtn) return;
        const stageKey = relBtn.getAttribute("data-stage-key");
        if (stageKey) {
          openMilestoneDetail(stageKey, true);
        }
      });
    }

    const retryBtn = document.getElementById("btn-prog-error-retry");
    if (retryBtn) {
      retryBtn.addEventListener("click", () => {
        refresh({ forceNew: true });
      });
    }

    const runStepBtn = document.getElementById("btn-prog-run-step-cases");
    if (runStepBtn) {
      runStepBtn.addEventListener("click", () => {
        runCurrentStepCaseGroups();
      });
    }

    const detailBadges = document.getElementById("prog-detail-badges");
    if (detailBadges) {
      detailBadges.addEventListener("click", (e) => {
        const mergedBtn = e.target.closest("button[data-action='open-merged-step']");
        if (!mergedBtn) return;
        const step = mergedBtn.getAttribute("data-step");
        if (step) {
          openStepDetail(step, true);
        }
      });
    }

    const featuresListEl = document.getElementById("prog-b5-features-list");
    if (featuresListEl) {
      featuresListEl.addEventListener("click", (e) => {
        const capBtn = e.target.closest("button[data-action='jump-wb-cap']");
        if (capBtn) {
          const capName = capBtn.getAttribute("data-capability");
          if (capName && window.BatonApp && typeof window.BatonApp.requestSwitchTab === "function") {
            window.BatonApp.requestSwitchTab("workbench", "defer", () => {
              if (window.BatonWorkbench && typeof window.BatonWorkbench.openCapability === "function") {
                return window.BatonWorkbench.openCapability(capName);
              }
            });
          }
          return;
        }

        const tryCapBtn = e.target.closest("button[data-action='try-capability']");
        if (tryCapBtn) {
          const capName = tryCapBtn.getAttribute("data-capability");
          const caseId = tryCapBtn.getAttribute("data-case-id") || tryCapBtn.getAttribute("data-key");
          if (capName && caseId && window.BatonApp && typeof window.BatonApp.requestSwitchTab === "function") {
            window.BatonApp.requestSwitchTab("workbench", "defer", () => {
              if (window.BatonWorkbench && typeof window.BatonWorkbench.openCapabilityCase === "function") {
                return window.BatonWorkbench.openCapabilityCase(capName, caseId);
              }
            });
          }
          return;
        }

        const tryPageBtn = e.target.closest("button[data-action='try-page']");
        if (tryPageBtn) {
          const targetTab = tryPageBtn.getAttribute("data-target-tab");
          if (targetTab && window.BatonApp && typeof window.BatonApp.requestSwitchTab === "function") {
            if (targetTab === "progress") {
              window.BatonApp.requestSwitchTab("progress", "overview");
            } else {
              window.BatonApp.requestSwitchTab(targetTab);
            }
          }
        }
      });
    }
  }

  window.BatonProgress = {
    activate,
    refresh,
    openOverview,
    openStepDetail,
    openMilestoneDetail,
    getCurrentHashTarget
  };
})();
