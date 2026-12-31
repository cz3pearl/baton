(function () {
  const API_BASE = window.location.protocol.startsWith("http")
    ? ""
    : "http://localhost:8080";

  let currentView = "main"; // "main" | "detail"
  let candidateVersions = []; // [{ fullType, identifier, version, name, isLatest, deprecated }]
  const knownFinalizedVersionsSet = new Set();
  const knownBuiltinTypesSet = new Set();

  let executionList = [];
  let allKnownExecutionIds = [];
  let currentPreviewResult = null;
  let currentDetailExecution = null;
  let currentDetailPlanSnapshot = null;
  let currentDetailRuntime = null;
  let aiModelInstances = [];
  let startRawDocDrafts = [{ source: "原始数据", content: "" }];
  let activeHighlightPositions = [];
  const collapsedInstanceIds = new Set();
  let actionSubmitting = false;
  let currentGuideTargetKey = null;
  let currentGuideQuestionState = null;
  let guideAnswerDraft = "";
  let missingProvidedByDraft = "";
  let missingProvideWhenDraft = "";
  let currentComputedGuideQueue = [];
  let pendingVoidContext = null;
  let inFlightRefresh = null;

  const STAGE5_SUPPORTED_VALUE_KINDS = new Set([
    "内置值类型",
    "静态复合类型",
    "引用"
  ]);

  const R6_BUILTIN_COMPOSITES = new Set([
    "def/core/value_type_def",
    "def/core/composite_type_def",
    "def/core/field",
    "def/core/param",
    "def/core/list_spec",
    "def/core/check",
    "def/core/argument"
  ]);

  function hasOwn(obj, key) {
    return Boolean(obj) && Object.prototype.hasOwnProperty.call(obj, key);
  }

  function hasUnicodeNonWhiteSpace(str) {
    if (typeof str !== "string" || str.length === 0) return false;
    return !/^\p{White_Space}*$/u.test(str);
  }

  function hasControlChar(str) {
    if (typeof str !== "string" || str.length === 0) return false;
    return /[\u0000-\u001F\u007F-\u009F\u2028\u2029]/.test(str);
  }

  function isPlainTextNoQuotesValid(str) {
    if (typeof str !== "string" || str.length === 0) return false;
    if (str.includes('"')) return false;
    if (hasControlChar(str)) return false;
    return hasUnicodeNonWhiteSpace(str);
  }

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

  function setBoxAlert(elId, msg) {
    const el = document.getElementById(elId);
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  // ==================== 视野内单条互斥完成提示 (.tl-toast-ok) ====================

  function hideAllExecToasts() {
    document.querySelectorAll("#tab-executions .tl-toast-ok").forEach((el) => {
      el.classList.add("hidden");
      el.textContent = "";
    });
  }

  function showExecToast(toastId, msg) {
    hideAllExecToasts();
    if (!toastId || !msg) return;
    const el = document.getElementById(toastId);
    if (!el) return;
    el.textContent = msg;
    el.classList.remove("hidden");
    el.scrollIntoView({ behavior: "instant", block: "nearest" });
  }

  // ==================== HTTP 调用封装 ====================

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
      const code = data && data.error ? data.error : `HTTP_${resp.status}`;
      const message = data && data.message ? data.message : code;
      const err = new Error(`${code}: ${message}`);
      err.status = resp.status;
      err.code = code;
      err.serverMessage = message;
      throw err;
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
      const code = data && data.error ? data.error : `HTTP_${resp.status}`;
      const message = data && data.message ? data.message : code;
      const err = new Error(`${code}: ${message}`);
      err.status = resp.status;
      err.code = code;
      err.serverMessage = message;
      throw err;
    }
    return data;
  }

  // ==================== 状态与徽章渲染辅助 ====================

  function execStatusBadgeHtml(status) {
    if (status === "已就绪") {
      return `<span class="badge badge-info">已就绪</span>`;
    }
    if (status === "执行中") {
      return `<span class="badge badge-warn">执行中</span>`;
    }
    if (status === "已结束") {
      return `<span class="badge badge-off">已结束</span>`;
    }
    if (status === "已创建") {
      return `<span class="badge badge-off">已创建</span>`;
    }
    return `<span class="badge badge-off">${esc(status || "-")}</span>`;
  }

  function execOutcomeBadgeHtml(outcome) {
    if (outcome === "完成") {
      return `<span class="badge badge-ok">完成</span>`;
    }
    if (outcome === "未完成") {
      return `<span class="badge badge-warn">未完成</span>`;
    }
    if (outcome === "已作废") {
      return `<span class="badge badge-danger">已作废</span>`;
    }
    return `<span class="badge badge-off">${esc(outcome || "-")}</span>`;
  }

  function fieldCategoryBadgeClass(category) {
    if (category === "复合") return "badge-info";
    if (category === "定义") return "badge-warn";
    return "badge-off";
  }

  function fillModeBadgeHtml(fillMode) {
    if (fillMode === "选择") {
      return `<span class="badge badge-info">选择</span>`;
    }
    if (fillMode === "抽取") {
      return `<span class="badge badge-ok">抽取</span>`;
    }
    if (fillMode === "运行时确定") {
      return `<span class="badge badge-warn">运行时确定</span>`;
    }
    return `<span class="badge badge-off">${esc(fillMode)}</span>`;
  }

  function depKindBadgeClass(kind) {
    if (kind === "动态类型") return "badge-warn";
    if (kind === "引用") return "badge-info";
    return "badge-off";
  }

  function buildTypeJumpBtnHtml(targetType, labelSuffix) {
    const suffixHtml = labelSuffix ? ` · ${esc(labelSuffix)}` : "";
    return `<button type="button" class="link-jump-btn" data-exec-jump-type="${esc(targetType)}"><span class="mono">${esc(targetType)}</span>${suffixHtml}</button>`;
  }

  function renderPlanTypeTargetHtml(typeStr) {
    if (!typeStr) {
      return `<span class="muted-note">-</span>`;
    }
    if (typeStr.startsWith("def/core/") || /^def\/.+@\d+$/.test(typeStr)) {
      return buildTypeJumpBtnHtml(typeStr, null);
    }
    return `<code class="mono">${esc(typeStr)}</code>`;
  }

  function isKnownJumpableType(typeStr) {
    if (!typeStr) return false;
    if (knownBuiltinTypesSet.has(typeStr)) return true;
    if (knownFinalizedVersionsSet.has(typeStr)) return true;
    return false;
  }

  function renderProblemAtHtml(atText) {
    if (!atText) return `<span class="muted-note">-</span>`;
    const hashIdx = atText.indexOf("#");
    const baseType = hashIdx >= 0 ? atText.slice(0, hashIdx) : atText;
    if (isKnownJumpableType(baseType)) {
      if (hashIdx < 0) {
        return buildTypeJumpBtnHtml(baseType, null);
      }
      const memberPart = atText.slice(hashIdx);
      return `${buildTypeJumpBtnHtml(baseType, null)} <code class="mono">${esc(memberPart)}</code>`;
    }
    return `<code class="mono">${esc(atText)}</code>`;
  }

  function renderProblemDetailHtml(prob) {
    if (!prob) return `<span class="muted-note">-</span>`;
    if (prob.rule === "L1" || hasOwn(prob, "target")) {
      const t = prob.target || "";
      const targetHtml = isKnownJumpableType(t)
        ? buildTypeJumpBtnHtml(t, null)
        : `<code class="mono">${esc(t)}</code>`;
      return `不可用目标：${targetHtml}`;
    }
    if (prob.rule === "L2" || hasOwn(prob, "conflict_type")) {
      const ct = prob.conflict_type || "";
      const vers = Array.isArray(prob.versions) ? prob.versions : [];
      const versHtml = vers
        .map((v) => {
          const full = `${ct}@${v}`;
          return isKnownJumpableType(full)
            ? buildTypeJumpBtnHtml(full, null)
            : `<code class="mono">${esc(full)}</code>`;
        })
        .join(" ");
      return `冲突类型：<code class="mono">${esc(ct)}</code> · 冲突版本：[${esc(vers.join(", "))}] ${versHtml}`;
    }
    return `<span class="muted-note">-</span>`;
  }

  // ==================== B5 同源 baton-plan/1 七项结构化视图 ====================

  function buildExecutionPlanViewHtml(plan) {
    const safePlan = plan || {};
    const format = safePlan.format || "baton-plan/1";
    const entryType = safePlan.entry_type || "";
    const staticTypes = Array.isArray(safePlan.static_types) ? safePlan.static_types : [];
    const dynamicSlots = Array.isArray(safePlan.dynamic_slots) ? safePlan.dynamic_slots : [];
    const typePlans = Array.isArray(safePlan.type_plans) ? safePlan.type_plans : [];

    // 1. 顶层总览栏
    const summaryBarHtml = `
      <div class="exec-plan-summary-bar">
        <div class="exec-plan-summary-left">
          <span class="badge badge-info mono">${esc(format)}</span>
          <span>入口类型：${renderPlanTypeTargetHtml(entryType)}</span>
        </div>
        <div class="exec-plan-summary-stats">
          <span class="badge badge-off">依赖树静态类型 ${staticTypes.length} 个</span>
          <span class="badge badge-off">动态类型定义槽位 ${dynamicSlots.length} 个</span>
          <span class="badge badge-off">按类型执行安排 ${typePlans.length} 份</span>
        </div>
      </div>
    `;

    // 2. 第 ① 项：依赖树已定稿静态类型清单（D1 边界）
    const staticRowsHtml = staticTypes
      .map((st, idx) => {
        const entryBadge =
          st.type === entryType ? ` <span class="badge badge-info">入口类型</span>` : "";
        const depBadge = st.deprecated
          ? `<span class="badge badge-warn">不再推荐</span>`
          : `<span class="badge badge-ok">正常</span>`;
        return `
          <tr data-static-type="${esc(st.type)}">
            <td class="mono">${idx + 1}</td>
            <td>${buildTypeJumpBtnHtml(st.type, null)}${entryBadge}</td>
            <td class="mono">${esc(st.identifier)}</td>
            <td class="mono">@${esc(st.version)}</td>
            <td>${esc(st.name)}</td>
            <td>${depBadge}</td>
          </tr>
        `;
      })
      .join("");

    const staticSectionHtml = `
      <div class="exec-plan-section exec-plan-static-types">
        <div class="exec-plan-section-head">
          <h3 class="concept-section-title">① 依赖树已定稿静态类型清单（D1 边界，共 ${staticTypes.length} 个）</h3>
        </div>
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>#</th>
                <th>带版本类型名（type）</th>
                <th>类型全名（identifier）</th>
                <th>锁定版本</th>
                <th>名称</th>
                <th>推荐状态</th>
              </tr>
            </thead>
            <tbody>${staticRowsHtml}</tbody>
          </table>
        </div>
      </div>
    `;

    // 3. 第 ② 项：动态类型定义槽位与 D2 预解析传参
    let dynamicBodyHtml;
    if (dynamicSlots.length === 0) {
      dynamicBodyHtml = `<div class="concept-card-box muted-note exec-empty-dynamic-slots">本依赖树无动态类型定义槽位（dynamic_slots: []）</div>`;
    } else {
      const slotCardsHtml = dynamicSlots
        .map((slot) => {
          const usages = Array.isArray(slot.usages) ? slot.usages : [];
          const defBadgeCls = slot.definition_kind === "复合类型定义" ? "badge-info" : "badge-ok";
          let usagesHtml;
          if (usages.length === 0) {
            usagesHtml = `<div class="concept-card-box muted-note exec-empty-slot-usages">无静态字段直接使用该动态类型槽位（usages: []）</div>`;
          } else {
            const usageRows = usages
              .map((u) => {
                const srcPath = Array.isArray(u.source_path) ? u.source_path.join(".") : "";
                const viaBadge = u.via_reference
                  ? `<span class="badge badge-warn">经由引用</span>`
                  : `<span class="badge badge-off">直接路径</span>`;
                const args = Array.isArray(u.arguments) ? u.arguments : [];
                let argsHtml;
                if (args.length === 0) {
                  argsHtml = `<span class="muted-note">无传参（[]）</span>`;
                } else {
                  argsHtml = `<ul class="exec-arg-list">${args
                    .map(
                      (a) =>
                        `<li><code class="mono">${esc(a.param)} = ${esc(a.value)}</code> → 类型：${renderPlanTypeTargetHtml(a.value_type)} · 数量：<span class="badge badge-off">${esc(a.value_quantity)}</span></li>`
                    )
                    .join("")}</ul>`;
                }
                return `
                  <tr data-used-at="${esc(u.used_at)}">
                    <td class="mono">${esc(u.used_at)}</td>
                    <td>${renderPlanTypeTargetHtml(u.owner_type)}</td>
                    <td class="mono">#${esc(u.field)}</td>
                    <td>${esc(u.quantity)}</td>
                    <td class="mono">{${esc(srcPath)}}</td>
                    <td>${viaBadge}</td>
                    <td>${argsHtml}</td>
                  </tr>
                `;
              })
              .join("");
            usagesHtml = `
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>使用位置（used_at）</th>
                      <th>所属类型</th>
                      <th>使用字段</th>
                      <th>数量</th>
                      <th>来源路径（source_path）</th>
                      <th>路径特征（via_reference）</th>
                      <th>D2 预解析传参（arguments）</th>
                    </tr>
                  </thead>
                  <tbody>${usageRows}</tbody>
                </table>
              </div>
            `;
          }

          return `
            <div class="exec-slot-card" data-defined-at="${esc(slot.defined_at)}">
              <div class="exec-slot-card-head">
                <div class="exec-slot-head-main">
                  <code class="mono item-title">${esc(slot.defined_at)}</code>
                  <span class="badge ${defBadgeCls}">${esc(slot.definition_kind)}</span>
                  <span class="muted-note">所属类型：</span>${renderPlanTypeTargetHtml(slot.owner_type)}
                  <span class="muted-note">定义字段：</span><code class="mono">#${esc(slot.field)}</code>
                </div>
                <span class="badge badge-off">共 ${usages.length} 处使用</span>
              </div>
              ${usagesHtml}
            </div>
          `;
        })
        .join("");
      dynamicBodyHtml = `<div class="exec-slot-list">${slotCardsHtml}</div>`;
    }

    const dynamicSectionHtml = `
      <div class="exec-plan-section exec-plan-dynamic-slots">
        <div class="exec-plan-section-head">
          <h3 class="concept-section-title">② 动态类型定义槽位与 D2 预解析传参（共 ${dynamicSlots.length} 个槽位）</h3>
        </div>
        ${dynamicBodyHtml}
      </div>
    `;

    // 4. 第 ③–⑦ 项：按静态类型展开的执行安排卡片（type_plans[*]）
    const typeCardsHtml = typePlans
      .map((tp) => {
        const params = Array.isArray(tp.params) ? tp.params : [];
        const fieldOrder = Array.isArray(tp.field_order) ? tp.field_order : [];
        const fields = Array.isArray(tp.fields) ? tp.fields : [];
        const checks = Array.isArray(tp.checks) ? tp.checks : [];
        const recursionPoints = Array.isArray(tp.recursion_points) ? tp.recursion_points : [];
        const dependencies = Array.isArray(tp.dependencies) ? tp.dependencies : [];

        // (a) 第 ③ 项：依据参数与传递方式（S10）
        let paramsHtml;
        if (params.length === 0) {
          paramsHtml = `<div class="concept-card-box muted-note">无依据参数（params: []）</div>`;
        } else {
          const paramRows = params
            .map((p, idx) => {
              const modeBadge =
                p.passing_mode === "按引用"
                  ? `<span class="badge badge-warn">按引用</span>`
                  : `<span class="badge badge-info">按值</span>`;
              return `
                <tr>
                  <td class="mono">${idx + 1}</td>
                  <td class="mono">$${esc(p.identifier)}</td>
                  <td>${esc(p.quantity)}</td>
                  <td>${renderPlanTypeTargetHtml(p.type)}</td>
                  <td>${modeBadge}</td>
                </tr>
              `;
            })
            .join("");
          paramsHtml = `
            <div class="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>#</th>
                    <th>参数标识符</th>
                    <th>数量</th>
                    <th>参数类型</th>
                    <th>传递方式（passing_mode）</th>
                  </tr>
                </thead>
                <tbody>${paramRows}</tbody>
              </table>
            </div>
          `;
        }

        // (b) 第 ④ 项：S4 字段处理顺序、类别与填写方式
        const orderChipsHtml = fieldOrder
          .map((fid, idx) => `<span class="exec-order-chip mono">${idx + 1}. ${esc(fid)}</span>`)
          .join(`<span class="exec-order-arrow">→</span>`);

        const fieldRows = fields
          .map((f, idx) => {
            let targetHtml;
            if (f.value_kind === "引用") {
              targetHtml = `<code class="mono">${esc(f.target)}</code>`;
            } else if (f.target && f.target.startsWith("def/")) {
              targetHtml = renderPlanTypeTargetHtml(f.target);
            } else {
              targetHtml = `<code class="mono">${esc(f.target)}</code>`;
            }

            // 条件子键 #1 dynamic_source
            const dynSourceHtml = hasOwn(f, "dynamic_source")
              ? `<code class="mono">${esc(f.dynamic_source)}</code>`
              : `<span class="muted-note">-</span>`;

            // 条件子键 #2 fill_mode
            const fillModeHtml = hasOwn(f, "fill_mode")
              ? fillModeBadgeHtml(f.fill_mode)
              : `<span class="muted-note">-</span>`;

            return `
              <tr data-field-id="${esc(f.identifier)}">
                <td class="mono">${idx + 1}</td>
                <td class="mono">${esc(f.identifier)}</td>
                <td>${esc(f.quantity)}</td>
                <td><span class="badge ${fieldCategoryBadgeClass(f.category)}">${esc(f.category)}</span></td>
                <td>${esc(f.value_kind)}</td>
                <td>${targetHtml}</td>
                <td>${dynSourceHtml}</td>
                <td>${fillModeHtml}</td>
              </tr>
            `;
          })
          .join("");

        const fieldsHtml = `
          <div class="exec-field-order-chain">
            <strong>S4 字段处理顺序（field_order）：</strong>
            ${orderChipsHtml}
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>S4 序号</th>
                  <th>字段标识符</th>
                  <th>数量</th>
                  <th>处理类别（category）</th>
                  <th>值种类（value_kind）</th>
                  <th>目标（target）</th>
                  <th>动态定义来源（dynamic_source）</th>
                  <th>填写方式（fill_mode）</th>
                </tr>
              </thead>
              <tbody>${fieldRows}</tbody>
            </table>
          </div>
        `;

        // (c) 第 ⑤ 项：校验判定人与判定时机
        let checksHtml;
        if (checks.length === 0) {
          checksHtml = `<div class="concept-card-box muted-note">无字段校验与类型校验（checks: []）</div>`;
        } else {
          const checkRows = checks
            .map((chk) => {
              // 条件子键 #3 field
              const fieldCellHtml = hasOwn(chk, "field")
                ? `<code class="mono">#${esc(chk.field)}</code>`
                : `<span class="muted-note">-</span>`;

              const judgeBadge =
                chk.judge === "系统"
                  ? `<span class="badge badge-ok">系统</span>`
                  : `<span class="badge badge-warn">AI</span>`;

              // 条件子键 #4 used_fields
              let usedFieldsHtml;
              if (hasOwn(chk, "used_fields")) {
                const uf = Array.isArray(chk.used_fields) ? chk.used_fields : [];
                if (uf.length === 0) {
                  usedFieldsHtml = `<span class="muted-note">无本类型字段（[]）</span>`;
                } else {
                  usedFieldsHtml = uf.map((f) => `<code class="mono">${esc(f)}</code>`).join(", ");
                }
              } else {
                usedFieldsHtml = `<span class="muted-note">-</span>`;
              }

              // when + 条件子键 #5 after_field + 条件子键 #6 condition
              const whenObj = chk.when || {};
              const whenParts = [`<div class="exec-when-trigger">${esc(whenObj.trigger || "-")}</div>`];
              if (hasOwn(whenObj, "after_field")) {
                whenParts.push(
                  `<div class="exec-when-sub">锚定字段：<code class="mono">${esc(whenObj.after_field)}</code></div>`
                );
              }
              if (hasOwn(whenObj, "condition")) {
                whenParts.push(`<div class="exec-when-sub">前置条件：${esc(whenObj.condition)}</div>`);
              }

              return `
                <tr data-check-at="${esc(chk.at)}">
                  <td class="mono">${esc(chk.at)}</td>
                  <td><span class="badge badge-off">${esc(chk.kind)}</span></td>
                  <td>${fieldCellHtml}</td>
                  <td>${esc(chk.scope)}</td>
                  <td>${esc(chk.form)}</td>
                  <td>${judgeBadge}</td>
                  <td>${usedFieldsHtml}</td>
                  <td><div class="exec-when-cell">${whenParts.join("")}</div></td>
                </tr>
              `;
            })
            .join("");
          checksHtml = `
            <div class="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>定义位置（at）</th>
                    <th>校验类别（kind）</th>
                    <th>所属字段（field）</th>
                    <th>作用对象（scope）</th>
                    <th>写法（form）</th>
                    <th>判定人（judge）</th>
                    <th>用到本类型字段（used_fields）</th>
                    <th>判定时机（when）</th>
                  </tr>
                </thead>
                <tbody>${checkRows}</tbody>
              </table>
            </div>
          `;
        }

        // (d) 第 ⑥ 项：可能的递归点
        let recursionHtml;
        if (recursionPoints.length === 0) {
          recursionHtml = `<div class="concept-card-box muted-note">无可能递归点（recursion_points: []）</div>`;
        } else {
          const recRows = recursionPoints
            .map((rp) => {
              const kindBadge =
                rp.kind === "静态类型重入"
                  ? `<span class="badge badge-info">${esc(rp.kind)}</span>`
                  : `<span class="badge badge-warn">${esc(rp.kind)}</span>`;
              // 条件子键 #7 target_type
              const targetTypeHtml = hasOwn(rp, "target_type")
                ? renderPlanTypeTargetHtml(rp.target_type)
                : `<span class="muted-note">-</span>`;
              return `
                <tr data-recursion-at="${esc(rp.at)}">
                  <td class="mono">${esc(rp.at)}</td>
                  <td class="mono">#${esc(rp.field)}</td>
                  <td>${kindBadge}</td>
                  <td>${targetTypeHtml}</td>
                  <td>${esc(rp.compare_with)}</td>
                </tr>
              `;
            })
            .join("");
          recursionHtml = `
            <div class="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>定义位置（at）</th>
                    <th>所在字段（field）</th>
                    <th>递归点种类（kind）</th>
                    <th>重入目标类型（target_type）</th>
                    <th>收敛比较对象（compare_with）</th>
                  </tr>
                </thead>
                <tbody>${recRows}</tbody>
              </table>
            </div>
          `;
        }

        // (e) 第 ⑦ 项：重新生成依赖关系
        let depsHtml;
        if (dependencies.length === 0) {
          depsHtml = `<div class="concept-card-box muted-note">无同实例重新生成依赖边（dependencies: []）</div>`;
        } else {
          const depRows = dependencies
            .map((dep) => {
              // 条件子键 #8 from_field / from_param 二选一
              let fromMemberHtml = `<span class="muted-note">-</span>`;
              if (hasOwn(dep, "from_field")) {
                fromMemberHtml = `<code class="mono">${esc(dep.from_field)}</code>`;
              } else if (hasOwn(dep, "from_param")) {
                fromMemberHtml = `<code class="mono">$${esc(dep.from_param)}</code>`;
              }

              const fromPathStr = Array.isArray(dep.from_path) ? dep.from_path.join(".") : "";

              // 条件子键 #9 to_param
              const toParamHtml = hasOwn(dep, "to_param")
                ? `<code class="mono">$${esc(dep.to_param)}</code>`
                : `<span class="muted-note">-</span>`;

              // 条件子键 #10 defined_at
              const definedAtHtml = hasOwn(dep, "defined_at")
                ? `<code class="mono">${esc(dep.defined_at)}</code>`
                : `<span class="muted-note">-</span>`;

              return `
                <tr>
                  <td><span class="badge ${depKindBadgeClass(dep.kind)}">${esc(dep.kind)}</span></td>
                  <td>${esc(dep.from_kind)}</td>
                  <td>${fromMemberHtml}</td>
                  <td class="mono">{${esc(fromPathStr)}}</td>
                  <td class="mono">#${esc(dep.to_field)}</td>
                  <td>${toParamHtml}</td>
                  <td>${definedAtHtml}</td>
                </tr>
              `;
            })
            .join("");
          depsHtml = `
            <div class="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>依赖种类（kind）</th>
                    <th>来源种类（from_kind）</th>
                    <th>来源成员</th>
                    <th>来源路径（from_path）</th>
                    <th>受影响目标字段（to_field）</th>
                    <th>目标下层参数（to_param）</th>
                    <th>动态定义位置（defined_at）</th>
                  </tr>
                </thead>
                <tbody>${depRows}</tbody>
              </table>
            </div>
          `;
        }

        return `
          <details open class="exec-type-plan-card" data-type-plan="${esc(tp.type)}">
            <summary class="exec-type-plan-summary" data-clickable="true">
              <div class="exec-type-plan-summary-left">
                <span class="mono">${esc(tp.type)}</span>
                <span>· ${esc(tp.name)}</span>
                <span class="badge badge-off mono">@${esc(tp.version)}</span>
                ${buildTypeJumpBtnHtml(tp.type, "查看类型详情")}
              </div>
              <div class="exec-type-plan-summary-counts muted-note">
                参数 ${params.length} · 字段 ${fields.length} · 校验 ${checks.length} · 递归点 ${recursionPoints.length} · 依赖边 ${dependencies.length}
              </div>
            </summary>
            <div class="exec-type-plan-body">
              <div class="exec-type-subblock exec-subblock-params">
                <h4 class="concept-section-title">③ 依据参数与传递方式（S10）</h4>
                ${paramsHtml}
              </div>
              <div class="exec-type-subblock exec-subblock-fields">
                <h4 class="concept-section-title">④ S4 字段处理顺序、类别与填写方式</h4>
                ${fieldsHtml}
              </div>
              <div class="exec-type-subblock exec-subblock-checks">
                <h4 class="concept-section-title">⑤ 校验判定人与判定时机</h4>
                ${checksHtml}
              </div>
              <div class="exec-type-subblock exec-subblock-recursion">
                <h4 class="concept-section-title">⑥ 可能的递归点</h4>
                ${recursionHtml}
              </div>
              <div class="exec-type-subblock exec-subblock-dependencies">
                <h4 class="concept-section-title">⑦ 重新生成依赖关系</h4>
                ${depsHtml}
              </div>
            </div>
          </details>
        `;
      })
      .join("");

    const typePlansSectionHtml = `
      <div class="exec-plan-section exec-plan-types-section">
        <div class="exec-plan-section-head">
          <h3 class="concept-section-title">③–⑦ 按静态类型展开的执行安排（共 ${typePlans.length} 份）</h3>
        </div>
        <div class="exec-plan-type-cards">${typeCardsHtml}</div>
      </div>
    `;

    return summaryBarHtml + staticSectionHtml + dynamicSectionHtml + typePlansSectionHtml;
  }

  // ==================== B1 候选已定稿静态类型加载与联动 ====================

  function syncPreviewAndPrepareControls() {
    const entryInput = document.getElementById("exec-entry-input");
    const entrySelect = document.getElementById("exec-entry-select");
    const previewBtn = document.getElementById("btn-exec-preview");
    const clearBtn = document.getElementById("btn-exec-clear-preview");
    const stageInput = document.getElementById("exec-stage-input");
    const prepareBtn = document.getElementById("btn-exec-prepare");
    const staleHint = document.getElementById("exec-preview-stale-hint");
    const apiErrEl = document.getElementById("exec-preview-api-error");
    if (!entryInput || !previewBtn || !prepareBtn) return;

    const currentEntry = entryInput.value.trim();
    previewBtn.disabled = currentEntry.length === 0;

    if (entrySelect && !entrySelect.disabled) {
      const hasMatch = candidateVersions.some((c) => c.fullType === currentEntry);
      entrySelect.value = hasMatch ? currentEntry : "";
    }

    const hasApiErr = Boolean(apiErrEl && !apiErrEl.classList.contains("hidden"));
    if (clearBtn) {
      clearBtn.classList.toggle("hidden", currentPreviewResult === null && !hasApiErr);
    }

    const hasPassedPreview = Boolean(currentPreviewResult && currentPreviewResult.linked === true);
    const entryChangedAfterPreview =
      hasPassedPreview && currentEntry !== currentPreviewResult.entry_type;
    if (staleHint) {
      staleHint.classList.toggle("hidden", !entryChangedAfterPreview);
    }
    const isForceStale = Boolean(hasPassedPreview && currentPreviewResult.forceStale);
    const hasStage = Boolean(stageInput && stageInput.value.trim().length > 0);
    prepareBtn.disabled = !(hasPassedPreview && !entryChangedAfterPreview && !isForceStale && hasStage);
  }

  function renderCandidateSelect() {
    const selectEl = document.getElementById("exec-entry-select");
    if (!selectEl) return;

    if (candidateVersions.length === 0) {
      selectEl.innerHTML = `<option value="">（当前无已定稿静态类型）</option>`;
      selectEl.disabled = true;
      syncPreviewAndPrepareControls();
      return;
    }

    const options = [`<option value="">-- 选择已定稿静态类型版本（共 ${candidateVersions.length} 项） --</option>`];
    for (const item of candidateVersions) {
      const latestTag = item.isLatest ? "（最新）" : "";
      const depTag = item.deprecated ? "（不再推荐）" : "";
      options.push(
        `<option value="${esc(item.fullType)}">${esc(item.fullType)} · ${esc(item.name)}${latestTag}${depTag}</option>`
      );
    }
    selectEl.innerHTML = options.join("");
    selectEl.disabled = false;
    syncPreviewAndPrepareControls();
  }

  async function loadCandidateTypes() {
    const data = await apiGet("/api/type-library/types");
    const rows = Array.isArray(data && data.types) ? data.types : [];

    knownBuiltinTypesSet.clear();
    knownFinalizedVersionsSet.clear();

    const finalizedTypes = [];
    for (const row of rows) {
      if (row.category === "内置") {
        knownBuiltinTypesSet.add(row.identifier);
      } else if (
        row.category === "已定稿" &&
        row.latest_version !== undefined &&
        row.latest_version !== null
      ) {
        finalizedTypes.push(row);
      }
    }

    finalizedTypes.sort((a, b) => (a.identifier || "").localeCompare(b.identifier || ""));

    const perTypeLists = await Promise.all(
      finalizedTypes.map(async (row) => {
        const latestVer = Number(row.latest_version);
        if (latestVer <= 1) {
          return [
            {
              fullType: `${row.identifier}@${latestVer}`,
              identifier: row.identifier,
              version: latestVer,
              name: row.name || row.identifier,
              isLatest: true,
              deprecated: Boolean(row.deprecated)
            }
          ];
        }
        const verResp = await apiGet(
          "/api/type-library/versions?identifier=" + encodeURIComponent(row.identifier)
        );
        const vers = Array.isArray(verResp && verResp.versions) ? verResp.versions : [];
        return [...vers]
          .sort((a, b) => Number(b.version) - Number(a.version))
          .map((v) => ({
            fullType: `${row.identifier}@${v.version}`,
            identifier: row.identifier,
            version: Number(v.version),
            name: v.name || row.name || row.identifier,
            isLatest: Number(v.version) === latestVer,
            deprecated: Boolean(v.deprecated)
          }));
      })
    );

    const flat = [];
    for (const list of perTypeLists) {
      for (const item of list) {
        flat.push(item);
        knownFinalizedVersionsSet.add(item.fullType);
      }
    }
    candidateVersions = flat;
    renderCandidateSelect();
  }

  // ==================== B1–B2 只读预览与准备执行 ====================

  function clearPreviewState() {
    currentPreviewResult = null;
    setBoxAlert("exec-preview-api-error", "");
    setBoxAlert("exec-prepare-error", "");
    const resBox = document.getElementById("exec-preview-result-box");
    const probsWrap = document.getElementById("exec-link-problems-wrap");
    const probsTbody = document.getElementById("exec-link-problems-tbody");
    const prepBar = document.getElementById("exec-prepare-bar");
    const planBox = document.getElementById("exec-preview-plan-box");
    const rawDetails = document.getElementById("exec-preview-raw-json-details");
    const rawPre = document.getElementById("exec-preview-raw-json-pre");
    const staleHint = document.getElementById("exec-preview-stale-hint");

    if (resBox) resBox.classList.add("hidden");
    if (probsWrap) probsWrap.classList.add("hidden");
    if (probsTbody) probsTbody.innerHTML = "";
    if (prepBar) prepBar.classList.add("hidden");
    if (planBox) {
      planBox.classList.add("hidden");
      planBox.innerHTML = "";
    }
    if (rawDetails) {
      rawDetails.classList.add("hidden");
      rawDetails.open = false;
    }
    if (rawPre) rawPre.textContent = "";
    if (staleHint) staleHint.classList.add("hidden");
    syncPreviewAndPrepareControls();
  }

  function renderPreviewResult(data) {
    const resBox = document.getElementById("exec-preview-result-box");
    const bannerEl = document.getElementById("exec-link-banner");
    const probsWrap = document.getElementById("exec-link-problems-wrap");
    const probsTbody = document.getElementById("exec-link-problems-tbody");
    const prepBar = document.getElementById("exec-prepare-bar");
    const planBox = document.getElementById("exec-preview-plan-box");
    const rawDetails = document.getElementById("exec-preview-raw-json-details");
    const rawPre = document.getElementById("exec-preview-raw-json-pre");
    if (!resBox || !bannerEl) return;

    resBox.classList.remove("hidden");
    setBoxAlert("exec-prepare-error", "");

    if (!data.linked) {
      const problems = Array.isArray(data.problems) ? data.problems : [];
      bannerEl.className = "exec-link-banner exec-link-banner-fail";
      bannerEl.textContent = `链接校验未通过（结局：${data.outcome || "执行未开始"}，共 ${problems.length} 处问题）`;

      if (probsTbody) {
        probsTbody.innerHTML = problems
          .map(
            (p) => `
              <tr>
                <td><span class="badge badge-danger mono">${esc(p.rule)}</span></td>
                <td>${esc(p.kind)}</td>
                <td>${renderProblemAtHtml(p.at)}</td>
                <td>${renderProblemDetailHtml(p)}</td>
                <td><span class="badge badge-warn">${esc(p.hand_to)}</span></td>
                <td>${esc(p.outcome)}</td>
              </tr>
            `
          )
          .join("");
      }
      if (probsWrap) probsWrap.classList.remove("hidden");
      if (prepBar) prepBar.classList.add("hidden");
      if (planBox) {
        planBox.classList.add("hidden");
        planBox.innerHTML = "";
      }
      if (rawDetails) {
        rawDetails.classList.add("hidden");
        rawDetails.open = false;
      }
      if (rawPre) rawPre.textContent = "";
      syncPreviewAndPrepareControls();
      return;
    }

    const deps = Array.isArray(data.dependencies) ? data.dependencies : [];
    bannerEl.className = "exec-link-banner exec-link-banner-ok";
    bannerEl.textContent = `链接校验通过（入口 ${data.entry_type}，依赖树共 ${deps.length} 个已定稿静态类型）`;

    if (probsWrap) probsWrap.classList.add("hidden");
    if (probsTbody) probsTbody.innerHTML = "";
    if (prepBar) prepBar.classList.remove("hidden");

    if (planBox) {
      planBox.innerHTML = buildExecutionPlanViewHtml(data.plan);
      planBox.classList.remove("hidden");
    }
    if (rawPre) {
      rawPre.textContent = data.plan_json || "";
    }
    if (rawDetails) {
      rawDetails.open = false;
      rawDetails.classList.remove("hidden");
    }
    syncPreviewAndPrepareControls();
  }

  async function runPreview(explicitEntryType) {
    showGlobalError("");
    hideAllExecToasts();
    setBoxAlert("exec-preview-api-error", "");
    setBoxAlert("exec-prepare-error", "");

    const entryInput = document.getElementById("exec-entry-input");
    if (!entryInput) return;
    if (explicitEntryType !== undefined && explicitEntryType !== null) {
      entryInput.value = explicitEntryType;
    }
    const targetEntry = entryInput.value.trim();
    syncPreviewAndPrepareControls();
    if (!targetEntry) return;

    try {
      const data = await apiPost("/api/executions/preview", { entry_type: targetEntry });
      if (data && data.linked) {
        currentPreviewResult = {
          linked: true,
          entry_type: data.entry_type,
          dependencies: data.dependencies || [],
          plan: data.plan,
          plan_json: data.plan_json,
          forceStale: false
        };
      } else {
        currentPreviewResult = {
          linked: false,
          data
        };
      }
      renderPreviewResult(data);
    } catch (err) {
      currentPreviewResult = null;
      const resBox = document.getElementById("exec-preview-result-box");
      if (resBox) resBox.classList.add("hidden");
      setBoxAlert("exec-preview-api-error", err.message);
      syncPreviewAndPrepareControls();
    }
  }

  async function runPrepareExecution() {
    if (!currentPreviewResult || currentPreviewResult.linked !== true) return;
    const entryInput = document.getElementById("exec-entry-input");
    const stageInput = document.getElementById("exec-stage-input");
    if (!entryInput || !stageInput) return;

    const currentEntry = entryInput.value.trim();
    if (currentEntry !== currentPreviewResult.entry_type) {
      syncPreviewAndPrepareControls();
      return;
    }
    const stage = stageInput.value.trim();
    if (!stage) {
      syncPreviewAndPrepareControls();
      return;
    }

    showGlobalError("");
    setBoxAlert("exec-prepare-error", "");

    const payload = {
      stage,
      entry_type: currentPreviewResult.entry_type,
      expected_preview: {
        entry_type: currentPreviewResult.entry_type,
        plan_json: currentPreviewResult.plan_json
      }
    };

    try {
      const res = await apiPost("/api/executions/prepare", payload);
      const exec = res && res.execution ? res.execution : null;
      clearPreviewState();
      await loadExecutionList();
      if (exec && exec.execution_id) {
        await openExecutionDetail(exec.execution_id, { keepToast: true });
        showExecToast(
          "exec-detail-toast",
          `已生成并保存执行 ${exec.execution_id}（环节 ${exec.stage}，入口 ${exec.entry_type}）的执行计划。`
        );
      }
    } catch (err) {
      if (err.status === 409 && err.code === "PLAN_PREVIEW_STALE") {
        currentPreviewResult.forceStale = true;
        syncPreviewAndPrepareControls();
        setBoxAlert(
          "exec-prepare-error",
          `预览结果已过期，请重新点击“预览执行计划”刷新后再保存（${err.message}）`
        );
      } else {
        setBoxAlert("exec-prepare-error", err.message);
      }
    }
  }

  // ==================== B3 执行记录列表与筛选 ====================

  function syncListFilterResetState() {
    const statusEl = document.getElementById("exec-filter-status");
    const kwEl = document.getElementById("exec-filter-keyword");
    const resetBtn = document.getElementById("btn-exec-filter-reset");
    if (!statusEl || !kwEl || !resetBtn) return;
    const hasFilter = statusEl.value !== "" || kwEl.value.trim() !== "";
    resetBtn.disabled = !hasFilter;
  }

  function getFilteredExecutions() {
    const kwEl = document.getElementById("exec-filter-keyword");
    const kw = kwEl ? kwEl.value.trim().toLowerCase() : "";
    if (!kw) {
      return executionList;
    }
    return executionList.filter((row) => {
      const idMatch = (row.execution_id || "").toLowerCase().includes(kw);
      const stageMatch = (row.stage || "").toLowerCase().includes(kw);
      const typeMatch = (row.entry_type || "").toLowerCase().includes(kw);
      const nameMatch = (row.entry_type_name || "").toLowerCase().includes(kw);
      return idMatch || stageMatch || typeMatch || nameMatch;
    });
  }

  function renderOtherIdsDatalist(excludeId) {
    const dl = document.getElementById("exec-other-ids-datalist");
    if (!dl) return;
    dl.innerHTML = allKnownExecutionIds
      .filter((id) => id && id !== excludeId)
      .map((id) => `<option value="${esc(id)}"></option>`)
      .join("");
  }

  function renderExecutionList() {
    syncListFilterResetState();
    const statusEl = document.getElementById("exec-filter-status");
    const statusVal = statusEl ? statusEl.value : "";
    const filtered = getFilteredExecutions();

    const countEl = document.getElementById("exec-list-count");
    if (countEl) {
      const scopeText = statusVal ? `状态：${statusVal}` : "全部状态";
      countEl.textContent = `显示 ${filtered.length} / ${executionList.length} 条执行记录（${scopeText}）`;
    }

    const tbody = document.getElementById("exec-list-tbody");
    if (!tbody) return;

    if (!filtered.length) {
      tbody.innerHTML = `<tr><td colspan="9" class="muted-note">当前没有匹配的执行记录；可在上方选择已定稿静态类型预览并生成执行计划。</td></tr>`;
      return;
    }

    tbody.innerHTML = filtered
      .map((row) => {
        let outcomeHtml = `<span class="muted-note">-</span>`;
        if (row.outcome) {
          const supPart = row.superseded_by
            ? `<div class="item-sub">取代: <button type="button" class="link-jump-btn" data-action="open-superseded-exec" data-exec-id="${esc(row.superseded_by)}"><span class="mono">${esc(row.superseded_by)}</span></button></div>`
            : "";
          outcomeHtml = `${execOutcomeBadgeHtml(row.outcome)}${supPart}`;
        }

        const planBadgeHtml = row.has_plan
          ? `<span class="badge badge-ok">已保存</span>`
          : `<span class="badge badge-off">无计划</span>`;

        const viewLabel = row.has_plan ? "查看计划" : "查看记录";
        const voidBtnHtml =
          row.status !== "已结束"
            ? ` <button type="button" class="btn btn-sm btn-danger" data-danger="true" data-action="void-exec-row" data-exec-id="${esc(row.execution_id)}">作废执行</button>`
            : "";

        return `
          <tr class="clickable-row" data-clickable="true" data-action="open-exec-row" data-exec-id="${esc(row.execution_id)}">
            <td>
              <div class="item-title mono">${esc(row.execution_id)}</div>
              <div class="item-sub mono">根实例: ${esc(row.root_instance_id)}</div>
            </td>
            <td class="mono">${esc(row.stage)}</td>
            <td>${buildTypeJumpBtnHtml(row.entry_type, row.entry_type_name)}</td>
            <td>${execStatusBadgeHtml(row.status)}</td>
            <td>${outcomeHtml}</td>
            <td>${planBadgeHtml}</td>
            <td class="mono">${esc(fmtStoredTime(row.created_at))}</td>
            <td class="mono">${esc(fmtStoredTime(row.ended_at))}</td>
            <td class="col-actions">
              <button type="button" class="btn btn-sm" data-action="open-exec-btn" data-exec-id="${esc(row.execution_id)}">${viewLabel}</button>${voidBtnHtml}
            </td>
          </tr>
        `;
      })
      .join("");
  }

  async function loadExecutionList() {
    const statusEl = document.getElementById("exec-filter-status");
    const statusVal = statusEl ? statusEl.value : "";
    const query = statusVal ? `?status=${encodeURIComponent(statusVal)}` : "";
    const data = await apiGet("/api/executions" + query);
    const list = Array.isArray(data && data.executions) ? data.executions : [];
    executionList = list;
    if (!statusVal) {
      allKnownExecutionIds = list.map((r) => r.execution_id);
    } else {
      const merged = new Set(allKnownExecutionIds);
      for (const r of list) {
        if (r.execution_id) merged.add(r.execution_id);
      }
      allKnownExecutionIds = Array.from(merged);
    }
    renderExecutionList();
  }

  // ==================== B4–B6 & B8–B13 单条执行详情、五维运行态查看与原样计划快照 ====================

  function showMainView() {
    currentView = "main";
    const mainEl = document.getElementById("exec-main-view");
    const detailEl = document.getElementById("exec-detail-panel");
    if (mainEl) mainEl.classList.remove("hidden");
    if (detailEl) detailEl.classList.add("hidden");
  }

  function showDetailView() {
    currentView = "detail";
    const mainEl = document.getElementById("exec-main-view");
    const detailEl = document.getElementById("exec-detail-panel");
    if (mainEl) mainEl.classList.add("hidden");
    if (detailEl) detailEl.classList.remove("hidden");
  }

  function instanceStatusBadgeHtml(status) {
    if (status === "已完成") {
      return `<span class="badge badge-ok">已完成</span>`;
    }
    if (status === "处理中") {
      return `<span class="badge badge-warn">处理中</span>`;
    }
    return `<span class="badge badge-off">${esc(status || "-")}</span>`;
  }

  function fieldStatusBadgeHtml(status) {
    if (status === "已确认") {
      return `<span class="badge badge-ok">已确认</span>`;
    }
    if (status === "待引导") {
      return `<span class="badge badge-warn">待引导</span>`;
    }
    if (status === "受阻") {
      return `<span class="badge badge-danger">受阻</span>`;
    }
    if (status === "暂缺") {
      return `<span class="badge badge-info">暂缺</span>`;
    }
    if (status === "待处理") {
      return `<span class="badge badge-off">待处理</span>`;
    }
    return `<span class="badge badge-off">${esc(status || "-")}</span>`;
  }

  function unassignedStatusBadgeHtml(status) {
    if (status === "已消去") {
      return `<span class="badge badge-ok">已消去</span>`;
    }
    if (status === "已上报") {
      return `<span class="badge badge-warn">已上报</span>`;
    }
    if (status === "待汇总") {
      return `<span class="badge badge-info">待汇总</span>`;
    }
    return `<span class="badge badge-off">${esc(status || "-")}</span>`;
  }

  function problemOutcomeBadgeHtml(outcome) {
    if (!outcome) {
      return `<span class="badge badge-warn">未结</span>`;
    }
    if (outcome.startsWith("已解决")) {
      return `<span class="badge badge-ok">${esc(outcome)}</span>`;
    }
    if (outcome === "执行未开始") {
      return `<span class="badge badge-danger">${esc(outcome)}</span>`;
    }
    if (outcome === "暂缺") {
      return `<span class="badge badge-info">${esc(outcome)}</span>`;
    }
    return `<span class="badge badge-warn">${esc(outcome)}</span>`;
  }

  function renderMaterialPosChipHtml(posStr, labelSuffix) {
    if (!posStr) return "";
    const isActive = activeHighlightPositions.includes(posStr);
    const activeCls = isActive ? " active" : "";
    const suffix = labelSuffix ? `（${esc(labelSuffix)}）` : "";
    return `<button type="button" class="btn btn-sm exec-pos-chip mono${activeCls}" data-material-pos="${esc(posStr)}">${esc(posStr)}${suffix}</button>`;
  }

  function renderRuntimeDefPosHtml(atText) {
    if (!atText) return `<span class="muted-note">-</span>`;
    const hashIdx = atText.indexOf("#");
    const baseType = hashIdx >= 0 ? atText.slice(0, hashIdx) : atText;
    if (
      isKnownJumpableType(baseType) ||
      baseType.startsWith("def/core/") ||
      /^def\/.+@\d+$/.test(baseType)
    ) {
      if (hashIdx < 0) {
        return buildTypeJumpBtnHtml(baseType, null);
      }
      const memberPart = atText.slice(hashIdx);
      return `${buildTypeJumpBtnHtml(baseType, null)} <code class="mono">${esc(memberPart)}</code>`;
    }
    return `<code class="mono">${esc(atText)}</code>`;
  }

  async function loadAiModelInstances() {
    try {
      const data = await apiGet("/api/ai/instances");
      if (Array.isArray(data)) {
        aiModelInstances = data;
      } else if (data && Array.isArray(data.instances)) {
        aiModelInstances = data.instances;
      } else {
        aiModelInstances = [];
      }
    } catch (_) {
      aiModelInstances = [];
    }
  }

  function populateModelSelectElement(selectEl, preserveCurrent) {
    if (!selectEl) return;
    const prevVal = preserveCurrent ? selectEl.value : "";
    const defaultAvail = aiModelInstances.find(
      (m) => Boolean(m && m.isDefault) && Boolean(m && m.available)
    );
    const readyList = aiModelInstances.filter(
      (m) => Boolean(m && m.available) && Boolean(m && m.enabled)
    );

    const options = [];
    if (defaultAvail) {
      options.push(
        `<option value="">系统默认可用模型：${esc(defaultAvail.name)}（${esc(defaultAvail.instanceKey)} · ${esc(defaultAvail.modelId)}）</option>`
      );
    } else {
      options.push(
        `<option value="">（系统默认模型 — 当前未配置可用默认实例）</option>`
      );
    }
    for (const inst of readyList) {
      const defTag = inst.isDefault ? " [默认]" : "";
      const provLabel = inst.providerType || inst.providerName || "-";
      options.push(
        `<option value="${esc(inst.instanceKey)}">${esc(inst.name)}（${esc(inst.instanceKey)} · ${esc(provLabel)} / ${esc(inst.modelId)}）${defTag}</option>`
      );
    }
    selectEl.innerHTML = options.join("");
    if (prevVal && readyList.some((m) => m.instanceKey === prevVal)) {
      selectEl.value = prevVal;
    } else {
      selectEl.value = "";
    }
  }

  function evaluatePlanStartSupport(planSnapshot) {
    if (!planSnapshot || !planSnapshot.plan) {
      return {
        supported: false,
        reason: "当前执行未保存可用的执行计划快照（PLAN_NOT_FOUND），无法直接启动执行。"
      };
    }
    const plan = planSnapshot.plan;
    const dynamicSlots = Array.isArray(plan.dynamic_slots) ? plan.dynamic_slots : [];
    const typePlans = Array.isArray(plan.type_plans) ? plan.type_plans : [];

    let unsupportedFieldDesc = "";
    for (const tp of typePlans) {
      const fields = Array.isArray(tp.fields) ? tp.fields : [];
      for (const f of fields) {
        if (!STAGE5_SUPPORTED_VALUE_KINDS.has(f.value_kind)) {
          unsupportedFieldDesc = `${tp.type}#${f.identifier}（${f.value_kind}）`;
          break;
        }
      }
      if (unsupportedFieldDesc) break;
    }

    if (dynamicSlots.length > 0 || unsupportedFieldDesc) {
      const detail =
        dynamicSlots.length > 0
          ? `含动态类型定义槽位 ${dynamicSlots.length} 个`
          : `含非静态字段 ${unsupportedFieldDesc}`;
      return {
        supported: false,
        reason: `当前执行计划${detail}（阶段 7 动态类型能力暂未实现），阶段 5 暂不支持直接启动执行（DYNAMIC_TYPE_NOT_SUPPORTED）。`
      };
    }

    const entryTp =
      typePlans.find((tp) => tp.type === plan.entry_type) || typePlans[0] || null;
    const entryParams = entryTp && Array.isArray(entryTp.params) ? entryTp.params : [];
    if (entryParams.length > 0) {
      const paramList = entryParams.map((p) => "$" + p.identifier).join("、");
      return {
        supported: false,
        reason: `入口类型 ${plan.entry_type} 声明了未绑定的依据参数（${paramList}），需在阶段 8 执行链中绑定上游输出后运行，当前暂不支持单环节直接启动（ENTRY_PARAMS_UNBOUND）。`
      };
    }

    return { supported: true, reason: "" };
  }

  function syncStartControlsState() {
    const startBtn = document.getElementById("btn-exec-start");
    const addDocBtn = document.getElementById("btn-exec-add-raw-doc");
    const modelSelect = document.getElementById("exec-start-model-select");
    const unsupportedBanner = document.getElementById("exec-start-unsupported-banner");
    if (!startBtn) return;

    const support = evaluatePlanStartSupport(currentDetailPlanSnapshot);
    if (unsupportedBanner) {
      if (!support.supported) {
        unsupportedBanner.textContent = support.reason;
        unsupportedBanner.classList.remove("hidden");
      } else {
        unsupportedBanner.textContent = "";
        unsupportedBanner.classList.add("hidden");
      }
    }

    const disableInputs = actionSubmitting || !support.supported;
    if (addDocBtn) addDocBtn.disabled = disableInputs;
    if (modelSelect) modelSelect.disabled = disableInputs;

    document
      .querySelectorAll(
        "#exec-raw-docs-list select.exec-raw-doc-source, #exec-raw-docs-list textarea.exec-raw-doc-textarea, #exec-raw-docs-list button[data-action='remove-raw-doc']"
      )
      .forEach((el) => {
        el.disabled = disableInputs;
      });

    const allDocsValid =
      startRawDocDrafts.length > 0 &&
      startRawDocDrafts.every(
        (d) =>
          typeof d.content === "string" &&
          d.content.trim().length > 0 &&
          !d.content.includes("\u0000")
      );
    startBtn.disabled = disableInputs || !allDocsValid;
  }

  function renderStartRawDocsList() {
    const listEl = document.getElementById("exec-raw-docs-list");
    if (!listEl) return;
    if (!Array.isArray(startRawDocDrafts) || startRawDocDrafts.length === 0) {
      startRawDocDrafts = [{ source: "原始数据", content: "" }];
    }
    const canRemove = startRawDocDrafts.length >= 2;

    listEl.innerHTML = startRawDocDrafts
      .map((item, idx) => {
        const cpLen = Array.from(item.content || "").length;
        const removeBtnHtml = canRemove
          ? `<button type="button" class="btn btn-sm" data-action="remove-raw-doc" data-doc-idx="${idx}">移除文档</button>`
          : "";
        const isSupp = item.source === "用户补充";
        return `
          <div class="exec-raw-doc-item" data-raw-doc-item="${idx}">
            <div class="exec-raw-doc-item-head">
              <div class="exec-raw-doc-item-meta">
                <strong class="mono">src/d${idx + 1}</strong>
                <label class="inline-field-label">来源</label>
                <select class="filter-select exec-raw-doc-source" data-doc-idx="${idx}" aria-label="素材文档 ${idx + 1} 来源">
                  <option value="原始数据"${!isSupp ? " selected" : ""}>原始数据</option>
                  <option value="用户补充"${isSupp ? " selected" : ""}>用户补充</option>
                </select>
                <span class="badge badge-off mono" data-doc-cp-count="${idx}">Unicode 码点：${cpLen} 字符</span>
              </div>
              <div>${removeBtnHtml}</div>
            </div>
            <textarea class="mono exec-raw-doc-textarea" data-doc-idx="${idx}" rows="3" placeholder="输入第 ${idx + 1} 份原始数据素材正文...">${esc(item.content || "")}</textarea>
          </div>
        `;
      })
      .join("");
    syncStartControlsState();
  }

  function buildRunningPauseNoteText(runtime) {
    if (runtime && runtime.pending_missing_confirmation) {
      return "活跃实例树已完成其余字段核验与终态还原检查，当前存在待人工确认的暂缺字段，请在下方“待确认暂缺字段与暂缓校验”面板核对后确认完成或放弃。";
    }
    const instances = Array.isArray(runtime && runtime.instances) ? runtime.instances : [];
    const activeInsts = instances.filter((i) => !i.voided);
    const logs = Array.isArray(runtime && runtime.ai_call_logs) ? runtime.ai_call_logs : [];
    const lastLog = logs.length > 0 ? logs[logs.length - 1] : null;
    const lastFailed = Boolean(lastLog && lastLog.status === "FAILED");

    let hasPendingField = false;
    let hasGuidedOrBlockedField = false;
    for (const inst of activeInsts) {
      const fields = Array.isArray(inst.fields) ? inst.fields : [];
      for (const f of fields) {
        if (f.status === "待处理") {
          hasPendingField = true;
        } else if (f.status === "待引导" || f.status === "受阻") {
          hasGuidedOrBlockedField = true;
        }
      }
    }

    if (lastFailed || hasPendingField || activeInsts.length === 0) {
      return "当前执行存在待处理字段或前次模型调用失败中断记录，选择可用模型点击“继续执行”即可从中断处复用缓存增量恢复推进。";
    }
    if (hasGuidedOrBlockedField) {
      return "当前执行停在“待引导 / 受阻”暂停态（可在下方人工引导面板生成问题、提交补充回答或记为暂缺）；也可点击“继续执行”核对当前暂停状态。";
    }
    return "当前执行处于“执行中”状态，可选择可用模型点击“继续执行”增量推进。";
  }

  function renderActionBox(exec, planSnapshot, runtime, options = {}) {
    const actionBox = document.getElementById("exec-action-box");
    const startForm = document.getElementById("exec-start-form");
    const resumeForm = document.getElementById("exec-resume-form");
    const pauseNote = document.getElementById("exec-running-pause-note");
    const resumeBtn = document.getElementById("btn-exec-resume");
    const startModelSelect = document.getElementById("exec-start-model-select");
    const resumeModelSelect = document.getElementById("exec-resume-model-select");
    const errEl = document.getElementById("exec-action-error");
    if (!actionBox || !startForm || !resumeForm) return;

    if (!options.keepActionError) {
      setBoxAlert("exec-action-error", "");
    }
    const hasActionError = Boolean(errEl && !errEl.classList.contains("hidden"));

    if (exec.status === "已就绪") {
      actionBox.classList.remove("hidden");
      startForm.classList.remove("hidden");
      resumeForm.classList.add("hidden");
      populateModelSelectElement(startModelSelect, Boolean(options.preserveFormInputs));
      renderStartRawDocsList();
    } else if (exec.status === "执行中") {
      actionBox.classList.remove("hidden");
      startForm.classList.add("hidden");
      resumeForm.classList.remove("hidden");
      populateModelSelectElement(resumeModelSelect, Boolean(options.preserveFormInputs));
      if (pauseNote) {
        pauseNote.textContent = buildRunningPauseNoteText(runtime);
      }
      if (resumeModelSelect) {
        resumeModelSelect.disabled = actionSubmitting;
      }
      if (resumeBtn) {
        resumeBtn.disabled = actionSubmitting;
      }
    } else {
      startForm.classList.add("hidden");
      resumeForm.classList.add("hidden");
      actionBox.classList.toggle("hidden", !hasActionError);
    }
  }

  // ==================== B14 人工引导队列同构计算、一问一答与记暂缺面板（步骤 6.2 / 6.3） ====================

  function buildGuideTargetKey(executionId, problemId, askingField) {
    if (!executionId || !problemId || !askingField) return null;
    return `${executionId}::${problemId}::${askingField}`;
  }

  function resetGuideInteractiveDrafts(nextTargetKey) {
    currentGuideTargetKey = nextTargetKey || null;
    currentGuideQuestionState = null;
    guideAnswerDraft = "";
    missingProvidedByDraft = "";
    missingProvideWhenDraft = "";
  }

  function parseRuntimeInstancePosition(posStr) {
    if (typeof posStr !== "string" || !posStr.startsWith("inst/")) return null;
    const m = /^inst\/([a-z][a-z0-9_]*)\[([a-z][a-z0-9]*)\](?:\/(.+))?$/.exec(posStr);
    if (!m) return null;
    const stage = m[1];
    const root = m[2];
    const rest = m[3] || "";
    const path = [];
    if (rest.length > 0) {
      const rawSegs = rest.split("/");
      for (const rawSeg of rawSegs) {
        const sm = /^([a-z][a-z0-9_]*)(?:\[([a-z][a-z0-9]*)\])?$/.exec(rawSeg);
        if (!sm) return null;
        path.push({
          field: sm[1],
          id: sm[2] || null
        });
      }
    }
    return { stage, root, path };
  }

  function findInstanceFieldState(inst, fieldIdent) {
    const fields = Array.isArray(inst && inst.fields) ? inst.fields : [];
    for (const f of fields) {
      if (f && f.field === fieldIdent) {
        return f;
      }
    }
    return null;
  }

  function getFieldOrderOfInstance(inst, typePlanByType) {
    const tPlan = inst && inst.type ? typePlanByType.get(inst.type) : null;
    if (tPlan && Array.isArray(tPlan.field_order)) {
      return tPlan.field_order;
    }
    const fields = Array.isArray(inst && inst.fields) ? inst.fields : [];
    return fields.map((f) => f.field).filter(Boolean);
  }

  function iterActiveFieldInterleavedPreorderJs(runtime, compositeById, typePlanByType) {
    const activeRootId =
      runtime && runtime.active_root_instance_id ? runtime.active_root_instance_id : null;
    if (!activeRootId) return [];
    const activeRoot = compositeById.get(activeRootId);
    if (!activeRoot || activeRoot.voided) return [];

    const slots = [];
    const visited = new Set();

    function walk(inst) {
      if (!inst || inst.voided || R6_BUILTIN_COMPOSITES.has(inst.type)) return;
      if (visited.has(inst.instance_id)) return;
      visited.add(inst.instance_id);

      const fieldOrder = getFieldOrderOfInstance(inst, typePlanByType);
      for (const fid of fieldOrder) {
        slots.push({ instance: inst, field: fid });
        const fRec = findInstanceFieldState(inst, fid);
        if (!fRec) continue;
        if (fRec.quantity !== "列表") {
          const er = fRec.result;
          if (
            er &&
            (er.value_kind === "复合实例" || hasOwn(er, "child_instance_id")) &&
            er.child_instance_id
          ) {
            const child = compositeById.get(er.child_instance_id);
            if (child && !child.voided) {
              walk(child);
            }
          }
        } else {
          const items = Array.isArray(fRec.items) ? fRec.items : [];
          for (const it of items) {
            if (
              it &&
              (it.value_kind === "复合实例" || hasOwn(it, "child_instance_id")) &&
              it.child_instance_id
            ) {
              const child = compositeById.get(it.child_instance_id);
              if (child && !child.voided) {
                walk(child);
              }
            }
          }
        }
      }
    }

    walk(activeRoot);
    return slots;
  }

  function tryLookupInstanceLevelProblemRawFieldsJs(runtime, hostInst, tPlan, fieldOrder, prob) {
    const logs = Array.isArray(runtime && runtime.ai_call_logs) ? runtime.ai_call_logs : [];
    const fa = (prob && prob.found_at) || {};
    const jg = (prob && prob.judgment) || {};

    if (prob.kind === "矛盾" && fa.kind === "校验") {
      const checks = tPlan && Array.isArray(tPlan.checks) ? tPlan.checks : [];
      const cPlan =
        checks.find((chk) => chk && chk.kind === "类型校验" && chk.at === fa.position) || null;
      if (cPlan) {
        if (cPlan.form === "表达式") {
          if (
            jg.kind === "系统计算" &&
            (!fa.check_text || fa.check_text === jg.expression)
          ) {
            const used = Array.isArray(cPlan.used_fields) ? cPlan.used_fields : [];
            return used.length === 0 ? fieldOrder : used;
          }
        } else if (cPlan.form === "自然语言" && jg.kind === "判断") {
          for (let i = logs.length - 1; i >= 0; i--) {
            const log = logs[i];
            if (
              !log ||
              log.instance_position !== hostInst.position ||
              log.call_kind !== "类型校验（自然语言）" ||
              log.status !== "SUCCESS" ||
              typeof log.reply !== "string"
            ) {
              continue;
            }
            let pObj = null;
            let rObj = null;
            try {
              if (typeof log.prompt === "string") {
                const nlIdx = log.prompt.indexOf("\n");
                if (nlIdx >= 0) {
                  pObj = JSON.parse(log.prompt.slice(nlIdx + 1));
                }
              }
              rObj = JSON.parse(log.reply);
            } catch (_) {
              continue;
            }
            if (!rObj || rObj.conclusion !== "否") continue;
            if (fa.check_text && (!pObj || pObj.check_text !== fa.check_text)) continue;
            const invSet = new Set(
              Array.isArray(rObj.involved_fields)
                ? rObj.involved_fields.filter((x) => typeof x === "string")
                : []
            );
            const ordered = fieldOrder.filter((fid) => invSet.has(fid));
            return ordered.length === 0 ? fieldOrder : ordered;
          }
        }
      }
    } else if (prob.kind === "遗漏") {
      for (let i = logs.length - 1; i >= 0; i--) {
        const log = logs[i];
        if (
          !log ||
          log.instance_position !== hostInst.position ||
          log.call_kind !== "还原检查" ||
          log.status !== "SUCCESS" ||
          typeof log.reply !== "string"
        ) {
          continue;
        }
        let rObj = null;
        try {
          rObj = JSON.parse(log.reply);
        } catch (_) {
          continue;
        }
        if (!rObj || !Array.isArray(rObj.omitted) || rObj.omitted.length === 0) continue;
        const omiSet = new Set(
          rObj.omitted
            .map((o) => (o && typeof o.field === "string" ? o.field : null))
            .filter(Boolean)
        );
        return fieldOrder.filter((fid) => omiSet.has(fid));
      }
    }

    return null;
  }

  function selectFieldAndHistoryForProblemJs(allProbs, allAnnotations, targetProblem, fList) {
    const probById = new Map();
    for (const p of allProbs) {
      if (p && p.problem_id) {
        probById.set(p.problem_id, p);
      }
    }

    const lineagePids = new Set();
    let cur = targetProblem;
    while (cur && cur.problem_id && !lineagePids.has(cur.problem_id)) {
      lineagePids.add(cur.problem_id);
      cur = cur.cause_problem_id ? probById.get(cur.cause_problem_id) || null : null;
    }

    const sortedAnnotations = [...allAnnotations].sort(
      (a, b) => Number(a.annotation_no || 0) - Number(b.annotation_no || 0)
    );
    const lineageAnns = [];
    const askedQuestions = [];
    for (const ann of sortedAnnotations) {
      if (ann && lineagePids.has(ann.problem_id)) {
        lineageAnns.push(ann);
        if (typeof ann.question_text === "string") {
          askedQuestions.push(ann.question_text);
        }
      }
    }

    const fSet = new Set(fList);
    const askedInRound = new Set();
    for (const ann of lineageAnns) {
      const af = ann.asking_field;
      if (fSet.has(af)) {
        askedInRound.add(af);
        if (askedInRound.size === fList.length) {
          askedInRound.clear();
        }
      }
    }

    const askingField = fList.find((f) => !askedInRound.has(f)) || fList[0];
    return { askingField, askedQuestions };
  }

  function buildProblemReasonSummary(prob) {
    if (!prob) return "-";
    const jg = prob.judgment || {};
    if (jg.kind === "系统计算") {
      return `系统表达式 ${jg.expression || ""} → ${jg.result || "不成立"}`;
    }
    if (jg.reason) {
      return jg.reason;
    }
    return prob.kind || "-";
  }

  /**
   * 与内核 GuideTargetSelector 完全同构的活跃树待引导队列计算函数：
   * 按 S4 字段交错深入子实例的前序遍历 + 同锚点 (tier ASC, problem_no ASC) 排序，
   * 并沿 cause_problem_id 谱系从已落库 annotations 做满轮清零字段轮询。
   */
  function computeActiveAwaitingGuideQueue(runtime, planSnapshot) {
    if (!runtime) return [];
    const typePlanByType = new Map();
    const rawTypePlans =
      planSnapshot && planSnapshot.plan && Array.isArray(planSnapshot.plan.type_plans)
        ? planSnapshot.plan.type_plans
        : [];
    for (const tp of rawTypePlans) {
      if (tp && tp.type) {
        typePlanByType.set(tp.type, tp);
      }
    }

    const instances = Array.isArray(runtime.instances) ? runtime.instances : [];
    const compositeById = new Map();
    for (const inst of instances) {
      if (inst && inst.instance_id) {
        compositeById.set(inst.instance_id, inst);
      }
    }

    const activeSlots = iterActiveFieldInterleavedPreorderJs(runtime, compositeById, typePlanByType);
    if (activeSlots.length === 0) return [];

    const activeTreeIds = new Set(activeSlots.map((s) => s.instance.instance_id));
    const allProbs = Array.isArray(runtime.problems) ? runtime.problems : [];
    const allAnnotations = Array.isArray(runtime.annotations) ? runtime.annotations : [];

    const supersededIds = new Set();
    for (const p of allProbs) {
      if (p && p.cause_problem_id) {
        supersededIds.add(p.cause_problem_id);
      }
    }

    const rawCandidates = [];
    const fieldClaimedByInst = new Map();

    for (const p of allProbs) {
      if (!p) continue;
      if ((hasOwn(p, "outcome") && p.outcome) || p.hand_to !== "用户") continue;
      if (supersededIds.has(p.problem_id) || p.position_kind !== "实例位置") continue;

      const parsed = parseRuntimeInstancePosition(p.position);
      if (!parsed) continue;

      let hostInst = null;
      let probFid = null;
      if (parsed.path.length === 0) {
        hostInst = compositeById.get(parsed.root) || null;
        probFid = null;
      } else {
        const last = parsed.path[parsed.path.length - 1];
        const parentIdent =
          parsed.path.length === 1 ? parsed.root : parsed.path[parsed.path.length - 2].id;
        if (!last.id) {
          hostInst = parentIdent ? compositeById.get(parentIdent) || null : null;
          probFid = last.field;
        } else {
          const maybeComp = compositeById.get(last.id) || null;
          if (maybeComp) {
            hostInst = maybeComp;
            probFid = null;
          } else {
            hostInst = parentIdent ? compositeById.get(parentIdent) || null : null;
            probFid = last.field;
          }
        }
      }

      if (
        !hostInst ||
        hostInst.voided ||
        hostInst.status !== "处理中" ||
        !activeTreeIds.has(hostInst.instance_id)
      ) {
        continue;
      }

      rawCandidates.push({ problem: p, hostInst, probFid });
      if (probFid !== null) {
        const fs = findInstanceFieldState(hostInst, probFid);
        if (fs && fs.status === "待引导") {
          if (!fieldClaimedByInst.has(hostInst.instance_id)) {
            fieldClaimedByInst.set(hostInst.instance_id, new Set());
          }
          fieldClaimedByInst.get(hostInst.instance_id).add(probFid);
        }
      }
    }

    if (rawCandidates.length === 0) return [];

    const byAnchor = new Map();
    for (const cand of rawCandidates) {
      const p = cand.problem;
      const hostInst = cand.hostInst;
      const probFid = cand.probFid;
      const tPlan = typePlanByType.get(hostInst.type) || null;
      const fieldOrder = getFieldOrderOfInstance(hostInst, typePlanByType);

      let info = null;
      if (probFid !== null) {
        const fs = findInstanceFieldState(hostInst, probFid);
        if (!fs || fs.status !== "待引导") continue;
        info = {
          problem: p,
          hostInstance: hostInst,
          isFieldLevel: true,
          tier: 0,
          anchorField: probFid,
          fields: [probFid]
        };
      } else {
        const rawFids = tryLookupInstanceLevelProblemRawFieldsJs(
          runtime,
          hostInst,
          tPlan,
          fieldOrder,
          p
        );
        let fList;
        if (rawFids !== null) {
          const rawSet = new Set(rawFids);
          fList = fieldOrder.filter((fid) => {
            if (!rawSet.has(fid)) return false;
            const fs = findInstanceFieldState(hostInst, fid);
            return Boolean(fs && fs.status === "待引导");
          });
        } else {
          const claimed = fieldClaimedByInst.get(hostInst.instance_id) || new Set();
          const allGuide = fieldOrder.filter((fid) => {
            const fs = findInstanceFieldState(hostInst, fid);
            return Boolean(fs && fs.status === "待引导");
          });
          const unclaimed = allGuide.filter((fid) => !claimed.has(fid));
          fList = unclaimed.length > 0 ? unclaimed : allGuide;
        }
        if (fList.length === 0) continue;
        info = {
          problem: p,
          hostInstance: hostInst,
          isFieldLevel: false,
          tier: 1,
          anchorField: fList[0],
          fields: fList
        };
      }

      const anchorKey = `${hostInst.instance_id}::${info.anchorField}`;
      if (!byAnchor.has(anchorKey)) {
        byAnchor.set(anchorKey, []);
      }
      byAnchor.get(anchorKey).push(info);
    }

    const typeMetaMap = runtime.type_metadata || {};
    const orderedQueue = [];
    const emittedAnchors = new Set();

    for (const slot of activeSlots) {
      const anchorKey = `${slot.instance.instance_id}::${slot.field}`;
      if (emittedAnchors.has(anchorKey)) continue;
      emittedAnchors.add(anchorKey);

      const ancList = byAnchor.get(anchorKey);
      if (!ancList || ancList.length === 0) continue;

      const sorted = [...ancList].sort(
        (a, b) =>
          a.tier - b.tier ||
          Number(a.problem.problem_no || 0) - Number(b.problem.problem_no || 0)
      );
      for (const item of sorted) {
        const sel = selectFieldAndHistoryForProblemJs(
          allProbs,
          allAnnotations,
          item.problem,
          item.fields
        );
        const tm = typeMetaMap[item.hostInstance.type] || null;
        const fm = tm && tm.fields ? tm.fields[sel.askingField] : null;
        const fieldChineseName = fm && fm.name ? fm.name : sel.askingField;
        orderedQueue.push({
          problem: item.problem,
          hostInstance: item.hostInstance,
          isFieldLevel: item.isFieldLevel,
          tier: item.tier,
          anchorField: item.anchorField,
          fields: item.fields,
          askingField: sel.askingField,
          askingFieldPos: `${item.hostInstance.position}/${sel.askingField}`,
          fieldChineseName,
          askedQuestions: sel.askedQuestions,
          reasonSummary: buildProblemReasonSummary(item.problem)
        });
      }
    }

    return orderedQueue;
  }

  function hasMatchingGeneratedGuideQuestion(exec, headItem) {
    if (!exec || !headItem || !currentGuideQuestionState) return false;
    const expectedKey = buildGuideTargetKey(
      exec.execution_id,
      headItem.problem.problem_id,
      headItem.askingField
    );
    const actualKey = buildGuideTargetKey(
      currentGuideQuestionState.execution_id,
      currentGuideQuestionState.problem_id,
      currentGuideQuestionState.asking_field
    );
    return Boolean(expectedKey && expectedKey === actualKey);
  }

  function syncGuideControlsState() {
    const guideBtn = document.getElementById("btn-exec-guide-question");
    const guideModelSel = document.getElementById("exec-guide-model-select");
    const answerTa = document.getElementById("exec-guide-answer-textarea");
    const submitAnswerBtn = document.getElementById("btn-exec-submit-answer");
    const provByInput = document.getElementById("exec-missing-provided-by");
    const provWhenInput = document.getElementById("exec-missing-provide-when");
    const submitMissBtn = document.getElementById("btn-exec-submit-missing-temp");
    const confirmCompleteBtn = document.getElementById("btn-exec-confirm-missing-complete");
    const confirmAbandonBtn = document.getElementById("btn-exec-confirm-missing-abandon");

    const head =
      currentDetailExecution &&
      currentDetailExecution.status === "执行中" &&
      currentComputedGuideQueue.length > 0
        ? currentComputedGuideQueue[0]
        : null;
    const hasMatchQuestion = hasMatchingGeneratedGuideQuestion(currentDetailExecution, head);

    if (guideBtn) {
      guideBtn.disabled = actionSubmitting || !head;
      guideBtn.textContent = hasMatchQuestion ? "重新生成引导问题" : "生成引导问题";
    }
    if (guideModelSel) {
      guideModelSel.disabled = actionSubmitting || !head;
    }
    if (answerTa) {
      answerTa.disabled = actionSubmitting || !head;
      answerTa.placeholder = hasMatchQuestion
        ? "输入针对该引导问题的补充回答（将作为“用户补充”新素材文档与人工注解提交，经影响范围判定后从判定起点重新生成）..."
        : "请先点击上方“生成引导问题”，再在此输入补充回答正文...";
    }
    document
      .querySelectorAll("#exec-guide-options-bar button.exec-guide-option-btn")
      .forEach((btn) => {
        btn.disabled = actionSubmitting || !hasMatchQuestion;
      });

    const answerValid =
      hasUnicodeNonWhiteSpace(guideAnswerDraft) && !guideAnswerDraft.includes("\u0000");
    if (submitAnswerBtn) {
      submitAnswerBtn.disabled =
        actionSubmitting || !head || !hasMatchQuestion || !answerValid;
    }

    if (provByInput) {
      provByInput.disabled = actionSubmitting || !head;
    }
    if (provWhenInput) {
      provWhenInput.disabled = actionSubmitting || !head;
    }
    const missingValid =
      isPlainTextNoQuotesValid(missingProvidedByDraft) &&
      isPlainTextNoQuotesValid(missingProvideWhenDraft);
    if (submitMissBtn) {
      submitMissBtn.disabled = actionSubmitting || !head || !missingValid;
    }

    const hasPendingMissingConfirm = Boolean(
      currentDetailExecution &&
        currentDetailExecution.status === "执行中" &&
        currentDetailRuntime &&
        currentDetailRuntime.pending_missing_confirmation
    );
    if (confirmCompleteBtn) {
      confirmCompleteBtn.disabled = actionSubmitting || !hasPendingMissingConfirm;
    }
    if (confirmAbandonBtn) {
      confirmAbandonBtn.disabled = actionSubmitting || !hasPendingMissingConfirm;
    }

    // 同步继续执行表单的互斥防重锁
    const resumeBtn = document.getElementById("btn-exec-resume");
    const resumeModelSelect = document.getElementById("exec-resume-model-select");
    if (currentDetailExecution && currentDetailExecution.status === "执行中") {
      if (resumeBtn) resumeBtn.disabled = actionSubmitting;
      if (resumeModelSelect) resumeModelSelect.disabled = actionSubmitting;
    }
  }

  function renderGuideBox(exec, planSnapshot, runtime, options = {}) {
    const guideBox = document.getElementById("exec-guide-box");
    const targetSummaryEl = document.getElementById("exec-guide-target-summary");
    const guideModelSelect = document.getElementById("exec-guide-model-select");
    const emptyHintEl = document.getElementById("exec-guide-question-empty-hint");
    const activeWrapEl = document.getElementById("exec-guide-question-active-wrap");
    const fillModeBadgeEl = document.getElementById("exec-guide-fill-mode-badge");
    const questionTextEl = document.getElementById("exec-guide-question-text");
    const askedHistoryEl = document.getElementById("exec-guide-asked-history");
    const optionsBarEl = document.getElementById("exec-guide-options-bar");
    const answerTa = document.getElementById("exec-guide-answer-textarea");
    const answerCpCountEl = document.getElementById("exec-guide-answer-cp-count");
    const provByInput = document.getElementById("exec-missing-provided-by");
    const provWhenInput = document.getElementById("exec-missing-provide-when");
    if (!guideBox) return;

    currentComputedGuideQueue =
      exec && exec.status === "执行中"
        ? computeActiveAwaitingGuideQueue(runtime, planSnapshot)
        : [];

    if (!exec || exec.status !== "执行中" || currentComputedGuideQueue.length === 0) {
      resetGuideInteractiveDrafts(null);
      guideBox.classList.add("hidden");
      return;
    }

    const head = currentComputedGuideQueue[0];
    const headKey = buildGuideTargetKey(
      exec.execution_id,
      head.problem.problem_id,
      head.askingField
    );
    if (currentGuideTargetKey !== headKey) {
      resetGuideInteractiveDrafts(headKey);
    }

    guideBox.classList.remove("hidden");
    populateModelSelectElement(guideModelSelect, Boolean(options.preserveFormInputs));

    if (targetSummaryEl) {
      const multiFieldsNote =
        head.fields.length > 1
          ? `<span class="badge badge-off mono">关联待引导字段：${esc(head.fields.map((f) => "#" + f).join("、"))}</span>`
          : "";
      targetSummaryEl.innerHTML = `
        <div class="exec-guide-target-row">
          <h3 class="concept-section-title">人工引导问答与记暂缺</h3>
          <span class="badge badge-warn">待引导共 ${currentComputedGuideQueue.length} 项 · 一次一小项（按位置先序）</span>
        </div>
        <div class="exec-guide-target-row">
          <span>当前首项：问题 <button type="button" class="link-jump-btn" data-jump-problem="${esc(head.problem.problem_id)}"><span class="mono">${esc(head.problem.problem_id)}</span></button></span>
          <span class="badge badge-warn">${esc(head.problem.kind)}</span>
          <span>提问位置：<button type="button" class="link-jump-btn" data-jump-instance-pos="${esc(head.askingFieldPos)}"><span class="mono">${esc(head.hostInstance.position)}</span></button></span>
          <span>目标字段：<strong>${esc(head.fieldChineseName)}</strong> <code class="mono">#${esc(head.askingField)}</code></span>
          ${multiFieldsNote}
        </div>
        <div class="exec-guide-reason-text">原因摘要：${esc(head.reasonSummary)}</div>
      `;
    }

    const hasMatchQuestion = hasMatchingGeneratedGuideQuestion(exec, head);
    if (hasMatchQuestion) {
      if (emptyHintEl) emptyHintEl.classList.add("hidden");
      if (activeWrapEl) activeWrapEl.classList.remove("hidden");
      if (fillModeBadgeEl) {
        fillModeBadgeEl.innerHTML = fillModeBadgeHtml(currentGuideQuestionState.fill_mode);
      }
      if (questionTextEl) {
        questionTextEl.textContent = currentGuideQuestionState.question || "";
      }
    } else {
      if (emptyHintEl) emptyHintEl.classList.remove("hidden");
      if (activeWrapEl) activeWrapEl.classList.add("hidden");
      if (fillModeBadgeEl) fillModeBadgeEl.innerHTML = "";
      if (questionTextEl) questionTextEl.textContent = "";
    }

    const askedList =
      hasMatchQuestion && Array.isArray(currentGuideQuestionState.asked_questions)
        ? currentGuideQuestionState.asked_questions
        : head.askedQuestions;
    if (askedHistoryEl) {
      if (Array.isArray(askedList) && askedList.length > 0) {
        const itemsHtml = askedList
          .map((q) => `<li>${esc(q)}</li>`)
          .join("");
        askedHistoryEl.innerHTML = `<div><strong>历史已追问（共 ${askedList.length} 条）：</strong></div><ol class="exec-guide-asked-list">${itemsHtml}</ol>`;
        askedHistoryEl.classList.remove("hidden");
      } else {
        askedHistoryEl.classList.add("hidden");
        askedHistoryEl.innerHTML = "";
      }
    }

    const opts =
      hasMatchQuestion && Array.isArray(currentGuideQuestionState.options)
        ? currentGuideQuestionState.options
        : [];
    if (optionsBarEl) {
      if (opts.length > 0) {
        const btnsHtml = opts
          .map((opt) => {
            if (typeof opt === "string") {
              return `<button type="button" class="btn btn-sm exec-guide-option-btn" data-option-fill="${esc(opt)}">${esc(opt)}</button>`;
            }
            if (opt && typeof opt === "object") {
              const displayLabel = `${opt.key ?? ""}. ${opt.label ?? ""}`;
              const fillText = typeof opt.label === "string" && opt.label.length > 0 ? opt.label : String(opt.key ?? "");
              return `<button type="button" class="btn btn-sm exec-guide-option-btn" data-option-fill="${esc(fillText)}">${esc(displayLabel)}</button>`;
            }
            return "";
          })
          .join("");
        optionsBarEl.innerHTML = `<span class="inline-field-label">候选项快捷填入：</span>${btnsHtml}`;
        optionsBarEl.classList.remove("hidden");
      } else {
        optionsBarEl.classList.add("hidden");
        optionsBarEl.innerHTML = "";
      }
    }

    if (answerTa) {
      answerTa.value = guideAnswerDraft;
    }
    if (answerCpCountEl) {
      answerCpCountEl.textContent = `Unicode 码点：${Array.from(guideAnswerDraft).length} 字符`;
    }
    if (provByInput) {
      provByInput.value = missingProvidedByDraft;
    }
    if (provWhenInput) {
      provWhenInput.value = missingProvideWhenDraft;
    }

    syncGuideControlsState();
  }

  // ==================== B16 待确认暂缺字段与暂缓校验人工确认面板（步骤 6.4） ====================

  function resolveMissingFieldDisplayMeta(runtime, fieldPos) {
    const rawPos = typeof fieldPos === "string" ? fieldPos : "";
    const slashIdx = rawPos.lastIndexOf("/");
    const instPos = slashIdx > 0 ? rawPos.slice(0, slashIdx) : "";
    const fieldIdent = slashIdx >= 0 ? rawPos.slice(slashIdx + 1) : rawPos;

    const instances = Array.isArray(runtime && runtime.instances) ? runtime.instances : [];
    const hostInst =
      instances.find((i) => i && !i.voided && i.position === instPos) ||
      instances.find((i) => i && i.position === instPos) ||
      null;
    const fState = hostInst ? findInstanceFieldState(hostInst, fieldIdent) : null;
    const tm =
      hostInst && hostInst.type && runtime && runtime.type_metadata
        ? runtime.type_metadata[hostInst.type]
        : null;
    const fm = tm && tm.fields ? tm.fields[fieldIdent] : null;
    const fieldChineseName = fm && fm.name ? fm.name : fieldIdent;
    const providedBy = fState && fState.provided_by ? fState.provided_by : "-";
    const provideWhen = fState && fState.provide_when ? fState.provide_when : "-";

    return {
      fieldPos: rawPos,
      instPos,
      fieldIdent,
      fieldChineseName,
      providedBy,
      provideWhen
    };
  }

  function renderMissingConfirmBox(exec, planSnapshot, runtime) {
    const boxEl = document.getElementById("exec-missing-confirm-box");
    const badgesEl = document.getElementById("exec-missing-confirm-badges");
    const fieldsListEl = document.getElementById("exec-missing-confirm-fields-list");
    const checksListEl = document.getElementById("exec-missing-confirm-checks-list");
    if (!boxEl) return;

    const pmc =
      exec &&
      exec.status === "执行中" &&
      runtime &&
      runtime.pending_missing_confirmation
        ? runtime.pending_missing_confirmation
        : null;

    if (!pmc) {
      boxEl.classList.add("hidden");
      if (badgesEl) badgesEl.innerHTML = "";
      if (fieldsListEl) fieldsListEl.innerHTML = "";
      if (checksListEl) checksListEl.innerHTML = "";
      syncGuideControlsState();
      return;
    }

    const missingFields = Array.isArray(pmc.missing_fields) ? pmc.missing_fields : [];
    const deferredChecks = Array.isArray(pmc.deferred_checks) ? pmc.deferred_checks : [];

    boxEl.classList.remove("hidden");
    if (badgesEl) {
      badgesEl.innerHTML = `
        <span class="badge badge-info">暂缺字段 ${missingFields.length} 项</span>
        <span class="badge badge-warn">暂缓校验 ${deferredChecks.length} 项</span>
      `;
    }

    if (fieldsListEl) {
      fieldsListEl.innerHTML = missingFields
        .map((fieldPos) => {
          const meta = resolveMissingFieldDisplayMeta(runtime, fieldPos);
          return `
            <div class="exec-missing-confirm-item" data-missing-field-pos="${esc(meta.fieldPos)}">
              <button type="button" class="link-jump-btn" data-jump-instance-pos="${esc(meta.fieldPos)}"><span class="mono">${esc(meta.fieldPos)}</span></button>
              <span>· <strong>${esc(meta.fieldChineseName)}</strong> <code class="mono">#${esc(meta.fieldIdent)}</code></span>
              <span class="badge badge-info">暂缺</span>
              <span>提供人：<strong>${esc(meta.providedBy)}</strong></span>
              <span>提供时机：<strong>${esc(meta.provideWhen)}</strong></span>
            </div>
          `;
        })
        .join("");
    }

    if (checksListEl) {
      if (deferredChecks.length === 0) {
        checksListEl.innerHTML = `<div class="concept-card-box muted-note">本次暂缺未影响任何字段校验或类型校验（共 0 项暂缓校验）</div>`;
      } else {
        checksListEl.innerHTML = deferredChecks
          .map(
            (at) => `
              <div class="exec-missing-confirm-item" data-deferred-check-at="${esc(at)}">
                ${renderRuntimeDefPosHtml(at)}
              </div>
            `
          )
          .join("");
      }
    }

    syncGuideControlsState();
  }

  // ==================== B9 素材原文与 1-based Unicode 码点精确高亮 ====================

  function buildUnicodeHighlightedDocHtml(docObj, activePositions) {
    const docId = docObj.doc || "";
    const content = typeof docObj.content === "string" ? docObj.content : "";
    const codePoints = Array.from(content);
    const totalCp = codePoints.length;

    const rawIntervals = [];
    if (totalCp > 0 && Array.isArray(activePositions)) {
      for (const rawPos of activePositions) {
        if (!rawPos || typeof rawPos !== "string") continue;
        if (rawPos === docId) {
          rawIntervals.push([1, totalCp]);
        } else if (rawPos.startsWith(docId + "/")) {
          const rangePart = rawPos.slice(docId.length + 1);
          const m = /^(\d+)~(\d+)$/.exec(rangePart);
          if (m) {
            let s = Number(m[1]);
            let e = Number(m[2]);
            if (s <= totalCp && e >= 1 && s <= e) {
              s = Math.max(1, s);
              e = Math.min(totalCp, e);
              rawIntervals.push([s, e]);
            }
          }
        }
      }
    }

    if (rawIntervals.length === 0) {
      return esc(content);
    }

    rawIntervals.sort((a, b) => a[0] - b[0] || a[1] - b[1]);
    // 严格仅合并实际重叠区间（nextStart <= curEnd），相邻不重叠区间（nextStart === curEnd + 1）保持独立分段
    const merged = [];
    for (const [s, e] of rawIntervals) {
      if (merged.length === 0) {
        merged.push([s, e]);
      } else {
        const last = merged[merged.length - 1];
        if (s <= last[1]) {
          last[1] = Math.max(last[1], e);
        } else {
          merged.push([s, e]);
        }
      }
    }

    let cursor = 1;
    const htmlParts = [];
    for (const [s, e] of merged) {
      if (cursor < s) {
        htmlParts.push(esc(codePoints.slice(cursor - 1, s - 1).join("")));
      }
      const markedText = codePoints.slice(s - 1, e).join("");
      htmlParts.push(
        `<mark class="exec-source-mark" data-range="${s}~${e}">${esc(markedText)}</mark>`
      );
      cursor = e + 1;
    }
    if (cursor <= totalCp) {
      htmlParts.push(esc(codePoints.slice(cursor - 1).join("")));
    }
    return htmlParts.join("");
  }

  function renderMaterialsBox(runtime) {
    const statusBar = document.getElementById("exec-highlight-status-bar");
    const statusText = document.getElementById("exec-highlight-status-text");
    const clearBtn = document.getElementById("btn-exec-clear-highlight");
    const listEl = document.getElementById("exec-materials-list");
    if (!listEl) return;

    const docs = Array.isArray(runtime && runtime.material_docs) ? runtime.material_docs : [];
    if (docs.length === 0) {
      if (statusBar) statusBar.classList.add("hidden");
      listEl.innerHTML = `<div class="concept-card-box muted-note">尚未登记任何素材文档。</div>`;
      return;
    }

    if (statusBar) statusBar.classList.remove("hidden");
    const hasHighlight = activeHighlightPositions.length > 0;
    if (statusText) {
      statusText.textContent = hasHighlight
        ? `当前高亮位置：${activeHighlightPositions.join("，")}`
        : "点击下方实例、字段、问题或未归属记录中的素材位置芯片以按 Unicode 码点高亮原文";
    }
    if (clearBtn) {
      clearBtn.disabled = !hasHighlight;
    }

    const sortedDocs = [...docs].sort((a, b) => Number(a.doc_no) - Number(b.doc_no));
    listEl.innerHTML = sortedDocs
      .map((doc) => {
        const srcBadgeCls = doc.source === "用户补充" ? "badge-info" : "badge-off";
        const replacesHtml = doc.replaces_doc
          ? `<span class="badge badge-warn mono">替换自 ${esc(doc.replaces_doc)}</span>`
          : "";
        const replacedByHtml = doc.replaced_by
          ? `<span class="badge badge-off mono">已被 ${esc(doc.replaced_by)} 替换</span>`
          : "";
        const bodyHtml = buildUnicodeHighlightedDocHtml(doc, activeHighlightPositions);

        return `
          <div class="exec-material-doc-card" data-doc="${esc(doc.doc)}">
            <div class="exec-material-doc-head">
              <div class="exec-material-doc-meta">
                <code class="req-code mono">${esc(doc.doc)}</code>
                <span class="badge ${srcBadgeCls}">${esc(doc.source)}</span>
                <span class="badge badge-off mono">${esc(doc.char_count)} 字符（Unicode 码点）</span>
                ${replacesHtml}
                ${replacedByHtml}
                <span class="muted-note mono">登记于 ${esc(fmtStoredTime(doc.created_at))}</span>
              </div>
              <div>
                ${renderMaterialPosChipHtml(doc.doc, "整篇高亮")}
              </div>
            </div>
            <pre class="exec-material-content mono" data-doc-content="${esc(doc.doc)}">${bodyHtml}</pre>
          </div>
        `;
      })
      .join("");
  }

  function syncActiveMaterialChipClasses() {
    const activeSet = new Set(activeHighlightPositions);
    document
      .querySelectorAll("#exec-runtime-section button.exec-pos-chip[data-material-pos]")
      .forEach((btn) => {
        const pos = btn.getAttribute("data-material-pos") || "";
        btn.classList.toggle("active", activeSet.has(pos));
      });
  }

  function activateMaterialHighlight(positions, shouldScroll = true) {
    const clean = Array.isArray(positions)
      ? positions.filter((p) => typeof p === "string" && p.length > 0)
      : [];
    activeHighlightPositions = Array.from(new Set(clean));
    renderMaterialsBox(currentDetailRuntime);
    syncActiveMaterialChipClasses();
    if (shouldScroll && activeHighlightPositions.length > 0) {
      const firstMark = document.querySelector("#exec-materials-box mark.exec-source-mark");
      if (firstMark) {
        firstMark.scrollIntoView({ behavior: "instant", block: "nearest" });
      }
    }
  }

  // ==================== B10 & B11 活跃实例树、已作废历史实例与未归属片段汇总 ====================

  function buildProblemsByPositionMap(runtime) {
    const map = new Map();
    const problems = Array.isArray(runtime && runtime.problems) ? runtime.problems : [];
    for (const p of problems) {
      if (!p || !p.position) continue;
      if (!map.has(p.position)) {
        map.set(p.position, []);
      }
      map.get(p.position).push(p);
    }
    return map;
  }

  function renderExtractionResultEntryHtml(er, isListItem, problemsByPos) {
    if (!er) return `<span class="muted-note">-</span>`;
    const parts = [];

    if (isListItem) {
      parts.push(
        `<span class="badge badge-off mono">#${esc(er.item_seq)}</span>`,
        `<code class="mono">${esc(er.item_id)}</code>`,
        `<span class="muted-note mono">(${esc(er.item_position)})</span>`,
        fieldStatusBadgeHtml(er.status)
      );
      if (hasOwn(er, "blocked_by_problem") && er.blocked_by_problem) {
        parts.push(
          `<span>受阻于 <button type="button" class="link-jump-btn" data-jump-problem="${esc(er.blocked_by_problem)}"><span class="mono">${esc(er.blocked_by_problem)}</span></button></span>`
        );
      }
      const itemProbs =
        er.item_position && problemsByPos.has(er.item_position)
          ? problemsByPos.get(er.item_position)
          : [];
      for (const ip of itemProbs) {
        if (ip.problem_id !== er.blocked_by_problem) {
          parts.push(
            `<span>关联问题 <button type="button" class="link-jump-btn" data-jump-problem="${esc(ip.problem_id)}"><span class="mono">${esc(ip.problem_id)}</span></button></span>`
          );
        }
      }
      if (hasOwn(er, "provided_by") || hasOwn(er, "provide_when")) {
        parts.push(
          `<span class="muted-note">（提供人：${esc(er.provided_by || "-")}，提供时机：${esc(er.provide_when || "-")}）</span>`
        );
      }
    }

    if (er.value_kind === "字面量" || hasOwn(er, "value")) {
      parts.push(`<code class="mono exec-literal-val">${esc(er.value)}</code>`);
    } else if (
      er.value_kind === "复合实例" ||
      er.value_kind === "定义数据" ||
      hasOwn(er, "child_instance_id")
    ) {
      parts.push(
        `<span>子实例：<button type="button" class="link-jump-btn" data-jump-instance-id="${esc(er.child_instance_id)}"><span class="mono">${esc(er.child_instance_id)}</span></button></span>`
      );
    } else if (er.value_kind === "引用" || hasOwn(er, "ref_target_id")) {
      const refLabel = er.ref_position
        ? `${er.ref_position}（${er.ref_target_id}）`
        : er.ref_target_id;
      parts.push(
        `<span>引用目标：<button type="button" class="link-jump-btn" data-jump-ref-target="${esc(er.ref_target_id)}" data-jump-instance-pos="${esc(er.ref_position || "")}"><span class="mono">${esc(refLabel)}</span></button></span>`
      );
    }

    const src = er.source || {};
    if (src.kind) {
      parts.push(`<span class="badge badge-off">出处：${esc(src.kind)}</span>`);
    }
    const srcMats = Array.isArray(src.materials) ? src.materials : [];
    for (const mp of srcMats) {
      parts.push(renderMaterialPosChipHtml(mp, null));
    }
    const basisList = Array.isArray(src.basis_positions) ? src.basis_positions : [];
    for (const bp of basisList) {
      parts.push(
        `<span>依据：<button type="button" class="link-jump-btn" data-jump-instance-pos="${esc(bp)}"><span class="mono">${esc(bp)}</span></button></span>`
      );
    }

    return `<div class="exec-extraction-entry">${parts.join(" ")}</div>`;
  }

  function renderInstanceFieldsTableHtml(inst, typeMetaMap, problemsByPos) {
    const tm = typeMetaMap && inst.type ? typeMetaMap[inst.type] : null;
    const fieldsMeta = tm && tm.fields ? tm.fields : {};
    const fields = Array.isArray(inst.fields) ? inst.fields : [];

    const rowsHtml = fields
      .map((f, idx) => {
        const fm = fieldsMeta[f.field] || null;
        const fieldChineseName = fm && fm.name ? fm.name : f.field;
        const fieldPos = `${inst.position}/${f.field}`;

        const statusParts = [fieldStatusBadgeHtml(f.status)];
        if (hasOwn(f, "blocked_by_problem") && f.blocked_by_problem) {
          statusParts.push(
            `<div class="item-sub">受阻于：<button type="button" class="link-jump-btn" data-jump-problem="${esc(f.blocked_by_problem)}"><span class="mono">${esc(f.blocked_by_problem)}</span></button></div>`
          );
        }
        const directFieldProbs = problemsByPos.get(fieldPos) || [];
        for (const fp of directFieldProbs) {
          if (fp.problem_id !== f.blocked_by_problem) {
            statusParts.push(
              `<div class="item-sub">关联问题：<button type="button" class="link-jump-btn" data-jump-problem="${esc(fp.problem_id)}"><span class="mono">${esc(fp.problem_id)}</span></button></div>`
            );
          }
        }
        if (hasOwn(f, "provided_by") || hasOwn(f, "provide_when")) {
          statusParts.push(
            `<div class="item-sub">提供人：${esc(f.provided_by || "-")} · 时机：${esc(f.provide_when || "-")}</div>`
          );
        }

        let valueCellHtml;
        if (f.quantity === "列表") {
          const items = Array.isArray(f.items) ? f.items : [];
          if (items.length === 0) {
            valueCellHtml =
              f.status === "已确认"
                ? `<span class="muted-note">已确认空列表（0 项）</span>`
                : `<span class="muted-note">暂无已落地列表项（0 项）</span>`;
          } else {
            valueCellHtml = `<ul class="exec-field-items-list">${items
              .map(
                (it) =>
                  `<li class="exec-field-item-row" data-item-id="${esc(it.item_id)}" data-item-pos="${esc(it.item_position)}">${renderExtractionResultEntryHtml(it, true, problemsByPos)}</li>`
              )
              .join("")}</ul>`;
          }
        } else if (hasOwn(f, "result") && f.result) {
          valueCellHtml = renderExtractionResultEntryHtml(f.result, false, problemsByPos);
        } else if (f.status === "已确认") {
          valueCellHtml = `<span class="muted-note">已确认无值（空）</span>`;
        } else {
          valueCellHtml = `<span class="muted-note">尚未产出提取值</span>`;
        }

        return `
          <tr data-field-ident="${esc(f.field)}" data-field-pos="${esc(fieldPos)}">
            <td class="mono">${idx + 1}</td>
            <td>
              <div><strong>${esc(fieldChineseName)}</strong> <code class="mono">#${esc(f.field)}</code></div>
            </td>
            <td>${esc(f.quantity)}</td>
            <td>${statusParts.join("")}</td>
            <td>${valueCellHtml}</td>
          </tr>
        `;
      })
      .join("");

    return `
      <div class="table-wrap">
        <table class="exec-inst-fields-table">
          <thead>
            <tr>
              <th>S4</th>
              <th>字段（名称 / 标识符）</th>
              <th>数量</th>
              <th>字段状态与问题</th>
              <th>提取值与出处明细</th>
            </tr>
          </thead>
          <tbody>${rowsHtml}</tbody>
        </table>
      </div>
    `;
  }

  function collectOrderedActiveChildren(parentInst, activeById, childrenByParentId) {
    const ordered = [];
    const seen = new Set();
    const fields = Array.isArray(parentInst.fields) ? parentInst.fields : [];
    for (const f of fields) {
      if (f.result && f.result.child_instance_id && activeById.has(f.result.child_instance_id)) {
        const cid = f.result.child_instance_id;
        if (!seen.has(cid)) {
          seen.add(cid);
          ordered.push(activeById.get(cid));
        }
      }
      if (Array.isArray(f.items)) {
        for (const it of f.items) {
          if (it.child_instance_id && activeById.has(it.child_instance_id)) {
            const cid = it.child_instance_id;
            if (!seen.has(cid)) {
              seen.add(cid);
              ordered.push(activeById.get(cid));
            }
          }
        }
      }
    }
    const extra = childrenByParentId.get(parentInst.instance_id) || [];
    for (const child of extra) {
      if (!seen.has(child.instance_id)) {
        seen.add(child.instance_id);
        ordered.push(child);
      }
    }
    return ordered;
  }

  function renderActiveInstanceSubtreeHtml(
    inst,
    activeById,
    childrenByParentId,
    typeMetaMap,
    problemsByPos,
    visitedIds
  ) {
    if (!inst || visitedIds.has(inst.instance_id)) return "";
    visitedIds.add(inst.instance_id);

    const isCollapsed = collapsedInstanceIds.has(inst.instance_id);
    const tm = typeMetaMap && inst.type ? typeMetaMap[inst.type] : null;
    const typeName = tm && tm.name ? tm.name : null;
    const mats = Array.isArray(inst.materials) ? inst.materials : [];
    const matsHtml = mats
      .map((m) => renderMaterialPosChipHtml(m.position, m.source))
      .join(" ");

    const instProbs = problemsByPos.get(inst.position) || [];
    const instProbsHtml = instProbs
      .map(
        (p) =>
          `<button type="button" class="link-jump-btn" data-jump-problem="${esc(p.problem_id)}">问题 <span class="mono">${esc(p.problem_id)}</span></button>`
      )
      .join(" ");

    const children = collectOrderedActiveChildren(inst, activeById, childrenByParentId);
    const childrenHtml =
      children.length > 0
        ? `<div class="exec-inst-children">${children
            .map((child) =>
              renderActiveInstanceSubtreeHtml(
                child,
                activeById,
                childrenByParentId,
                typeMetaMap,
                problemsByPos,
                visitedIds
              )
            )
            .join("")}</div>`
        : "";

    return `
      <div class="exec-inst-node" data-instance-id="${esc(inst.instance_id)}" data-instance-pos="${esc(inst.position)}">
        <div class="exec-inst-node-head">
          <div class="exec-inst-node-title">
            <button type="button" class="btn btn-sm exec-inst-toggle-btn" data-action="toggle-inst-node" data-instance-id="${esc(inst.instance_id)}">${isCollapsed ? "▸ 展开" : "▾ 收起"}</button>
            <code class="req-code mono">${esc(inst.instance_id)}</code>
            <code class="mono">${esc(inst.position)}</code>
            ${buildTypeJumpBtnHtml(inst.type, typeName)}
            ${instanceStatusBadgeHtml(inst.status)}
            ${instProbsHtml}
          </div>
          <div class="exec-inst-node-mats">
            ${matsHtml}
          </div>
        </div>
        <div class="exec-inst-node-body${isCollapsed ? " hidden" : ""}">
          <div class="exec-inst-sentence">${esc(inst.rendered_sentence || "")}</div>
          ${renderInstanceFieldsTableHtml(inst, typeMetaMap, problemsByPos)}
          ${childrenHtml}
        </div>
      </div>
    `;
  }

  function renderInstancesBox(runtime) {
    const controlsEl = document.getElementById("exec-instances-controls");
    const rootBox = document.getElementById("exec-rendered-root-box");
    const treeEl = document.getElementById("exec-instances-tree");
    if (!treeEl) return;

    const activeRootId = runtime && runtime.active_root_instance_id ? runtime.active_root_instance_id : null;
    const allInsts = Array.isArray(runtime && runtime.instances) ? runtime.instances : [];
    const activeInsts = allInsts.filter((i) => !i.voided);

    if (!activeRootId || activeInsts.length === 0) {
      if (controlsEl) controlsEl.classList.add("hidden");
      if (rootBox) {
        rootBox.classList.add("hidden");
        rootBox.innerHTML = "";
      }
      treeEl.innerHTML = `<div class="concept-card-box muted-note">当前尚无活跃复合实例（执行启动后在此展示实例树与按值渲染句子）。</div>`;
      return;
    }

    if (controlsEl) controlsEl.classList.remove("hidden");
    if (rootBox) {
      rootBox.innerHTML = `
        <div class="exec-rendered-root-label">存活根实例（<code class="mono">${esc(activeRootId)}</code>）单源按值渲染完整句子</div>
        <div class="exec-rendered-root-text">${esc(runtime.rendered_root || "")}</div>
      `;
      rootBox.classList.remove("hidden");
    }

    const activeById = new Map();
    const childrenByParentId = new Map();
    for (const inst of activeInsts) {
      activeById.set(inst.instance_id, inst);
      if (inst.parent_instance_id) {
        if (!childrenByParentId.has(inst.parent_instance_id)) {
          childrenByParentId.set(inst.parent_instance_id, []);
        }
        childrenByParentId.get(inst.parent_instance_id).push(inst);
      }
    }

    const typeMetaMap = (runtime && runtime.type_metadata) || {};
    const problemsByPos = buildProblemsByPositionMap(runtime);
    const visited = new Set();
    const rootInst = activeById.get(activeRootId) || activeInsts[0];
    const parts = [
      renderActiveInstanceSubtreeHtml(
        rootInst,
        activeById,
        childrenByParentId,
        typeMetaMap,
        problemsByPos,
        visited
      )
    ];
    for (const inst of activeInsts) {
      if (!visited.has(inst.instance_id)) {
        parts.push(
          renderActiveInstanceSubtreeHtml(
            inst,
            activeById,
            childrenByParentId,
            typeMetaMap,
            problemsByPos,
            visited
          )
        );
      }
    }
    treeEl.innerHTML = parts.join("");
  }

  function renderHistoryAndUnassignedBox(runtime) {
    const voidedWrap = document.getElementById("exec-voided-instances-wrap");
    const unassignedEmpty = document.getElementById("exec-unassigned-empty");
    const unassignedTableWrap = document.getElementById("exec-unassigned-table-wrap");
    const unassignedTbody = document.getElementById("exec-unassigned-tbody");

    const allInsts = Array.isArray(runtime && runtime.instances) ? runtime.instances : [];
    const voidedInsts = allInsts.filter((i) => i.voided === true);
    const typeMetaMap = (runtime && runtime.type_metadata) || {};
    const problemsByPos = buildProblemsByPositionMap(runtime);

    if (voidedWrap) {
      if (voidedInsts.length === 0) {
        voidedWrap.innerHTML = `<div class="concept-card-box muted-note">无已作废历史实例。</div>`;
      } else {
        voidedWrap.innerHTML = voidedInsts
          .map((inst) => {
            const tm = typeMetaMap[inst.type] || null;
            const typeName = tm && tm.name ? tm.name : null;
            const mats = Array.isArray(inst.materials) ? inst.materials : [];
            const matsHtml = mats
              .map((m) => renderMaterialPosChipHtml(m.position, m.source))
              .join(" ");
            const voidedByHtml = inst.voided_by
              ? `<span>取代实例：<button type="button" class="link-jump-btn" data-jump-instance-id="${esc(inst.voided_by)}"><span class="mono">${esc(inst.voided_by)}</span></button></span>`
              : "";

            return `
              <details class="exec-voided-inst-card" data-voided-instance-id="${esc(inst.instance_id)}" data-instance-pos="${esc(inst.position)}">
                <summary class="exec-voided-inst-summary" data-clickable="true">
                  <div class="exec-inline-chips">
                    <code class="mono"><strong>${esc(inst.instance_id)}</strong></code>
                    <code class="mono">${esc(inst.position)}</code>
                    <span class="badge badge-danger">已作废</span>
                    <span class="badge badge-off">原状态：${esc(inst.status)}</span>
                    <span>原因：${esc(inst.void_reason || "-")}</span>
                  </div>
                  <div class="exec-inline-chips">
                    ${voidedByHtml}
                  </div>
                </summary>
                <div class="exec-voided-inst-body">
                  <div class="exec-inline-chips">
                    <span>类型：${buildTypeJumpBtnHtml(inst.type, typeName)}</span>
                    ${matsHtml}
                  </div>
                  <div class="exec-inst-sentence">${esc(inst.rendered_sentence || "")}</div>
                  ${renderInstanceFieldsTableHtml(inst, typeMetaMap, problemsByPos)}
                </div>
              </details>
            `;
          })
          .join("");
      }
    }

    const unassignedList = Array.isArray(runtime && runtime.unassigned) ? runtime.unassigned : [];
    if (unassignedList.length === 0) {
      if (unassignedEmpty) unassignedEmpty.classList.remove("hidden");
      if (unassignedTableWrap) unassignedTableWrap.classList.add("hidden");
      if (unassignedTbody) unassignedTbody.innerHTML = "";
    } else {
      if (unassignedEmpty) unassignedEmpty.classList.add("hidden");
      if (unassignedTableWrap) unassignedTableWrap.classList.remove("hidden");
      if (unassignedTbody) {
        unassignedTbody.innerHTML = unassignedList
          .map((u) => {
            let detailHtml = `<span class="muted-note">等待向上层汇总</span>`;
            if (u.status === "已消去" || u.eliminated) {
              detailHtml = `由上层实例 <button type="button" class="link-jump-btn" data-jump-instance-id="${esc(u.eliminated_by_instance_id)}"><span class="mono">${esc(u.eliminated_by_instance_id)}</span></button> 字段 <code class="mono">#${esc(u.eliminated_by_field)}</code> 覆盖消去`;
            } else if (u.status === "已上报" || hasOwn(u, "reported_problem_id")) {
              detailHtml = `已上报为问题 <button type="button" class="link-jump-btn" data-jump-problem="${esc(u.reported_problem_id)}"><span class="mono">${esc(u.reported_problem_id)}</span></button>`;
            }
            return `
              <tr data-unassigned-instance="${esc(u.instance_id)}" data-unassigned-seq="${esc(u.seq)}">
                <td><button type="button" class="link-jump-btn" data-jump-instance-id="${esc(u.instance_id)}"><span class="mono">${esc(u.instance_id)}</span></button></td>
                <td class="mono">${esc(u.seq)}</td>
                <td>${renderMaterialPosChipHtml(u.position, null)}</td>
                <td>${unassignedStatusBadgeHtml(u.status)}</td>
                <td>${detailHtml}</td>
              </tr>
            `;
          })
          .join("");
      }
    }
  }

  // ==================== B12 问题清单与双向因果链 ====================

  function matchesProblemFilter(prob, filterVal, derivedChildrenByCause) {
    if (!filterVal) return true;
    const outcome = hasOwn(prob, "outcome") ? prob.outcome : "";
    const handTo = hasOwn(prob, "hand_to") ? prob.hand_to : "";
    if (filterVal === "OPEN") {
      return !outcome;
    }
    if (filterVal === "REDONE") {
      const hasRegenStep =
        Array.isArray(prob.steps) &&
        prob.steps.some(
          (st) =>
            (st.action || "").includes("重新生成") || (st.action || "").includes("重新")
        );
      return hasRegenStep || derivedChildrenByCause.has(prob.problem_id);
    }
    if (filterVal === "HAND_TO_USER") {
      return handTo === "用户";
    }
    if (filterVal === "HAND_TO_DESIGN") {
      return handTo === "设计" || outcome === "已交给设计";
    }
    return outcome === filterVal;
  }

  function renderProblemsBox(runtime) {
    const listEl = document.getElementById("exec-problems-list");
    const filterEl = document.getElementById("exec-problem-filter");
    if (!listEl) return;

    const problems = Array.isArray(runtime && runtime.problems) ? runtime.problems : [];
    if (problems.length === 0) {
      listEl.innerHTML = `<div class="concept-card-box muted-note">当前执行无问题记录。</div>`;
      return;
    }

    const derivedChildrenByCause = new Map();
    for (const p of problems) {
      if (p && p.cause_problem_id) {
        if (!derivedChildrenByCause.has(p.cause_problem_id)) {
          derivedChildrenByCause.set(p.cause_problem_id, []);
        }
        derivedChildrenByCause.get(p.cause_problem_id).push(p.problem_id);
      }
    }

    const filterVal = filterEl ? filterEl.value : "";
    const filtered = problems.filter((p) =>
      matchesProblemFilter(p, filterVal, derivedChildrenByCause)
    );

    if (filtered.length === 0) {
      listEl.innerHTML = `<div class="concept-card-box muted-note">当前筛选条件下没有匹配的问题记录（共 ${problems.length} 条问题）。</div>`;
      return;
    }

    listEl.innerHTML = filtered
      .map((p) => {
        const posHtml =
          p.position_kind === "定义位置" || (p.position && p.position.startsWith("def/"))
            ? renderRuntimeDefPosHtml(p.position)
            : `<button type="button" class="link-jump-btn" data-jump-instance-pos="${esc(p.position)}"><span class="mono">${esc(p.position)}</span></button>`;

        const handToBadge = hasOwn(p, "hand_to")
          ? `<span class="badge badge-info">交向：${esc(p.hand_to)}</span>`
          : "";
        const outcomeBadge = problemOutcomeBadgeHtml(hasOwn(p, "outcome") ? p.outcome : null);

        const candList = Array.isArray(p.candidate_sources) ? p.candidate_sources : [];
        const candHtml =
          candList.length > 0
            ? `<div class="exec-problem-row"><span class="muted-note">候选项出处：</span><div class="exec-inline-chips">${candList
                .map((mp) => renderMaterialPosChipHtml(mp, null))
                .join(" ")}</div></div>`
            : "";

        const fa = p.found_at || {};
        let foundAtHtml;
        if (fa.kind === "校验") {
          const chkTextPart = fa.check_text ? ` · <code class="mono">${esc(fa.check_text)}</code>` : "";
          foundAtHtml = `校验定义：${renderRuntimeDefPosHtml(fa.position)}${chkTextPart}`;
        } else {
          foundAtHtml = `核验环节：<strong>${esc(fa.name || "-")}</strong>`;
        }

        const jg = p.judgment || {};
        let judgmentHtml;
        if (jg.kind === "系统计算") {
          judgmentHtml = `系统表达式：<code class="mono">${esc(jg.expression)}</code> → 求值结果：<span class="badge badge-warn">${esc(jg.result)}</span>`;
        } else {
          const evList = Array.isArray(jg.evidence) ? jg.evidence : [];
          const evChips =
            evList.length > 0
              ? ` · 证据出处：${evList.map((ev) => renderMaterialPosChipHtml(ev, null)).join(" ")}`
              : "";
          judgmentHtml = `判断结论：<span class="badge badge-info">${esc(jg.conclusion)}</span> · 理由：${esc(jg.reason)}${evChips}`;
        }

        const causalBtns = [];
        if (p.cause_problem_id) {
          causalBtns.push(
            `<button type="button" class="btn btn-sm exec-causal-btn" data-jump-problem="${esc(p.cause_problem_id)}">起因问题：<span class="mono">${esc(p.cause_problem_id)}</span></button>`
          );
        }
        const derivedIds = derivedChildrenByCause.get(p.problem_id) || [];
        for (const cid of derivedIds) {
          causalBtns.push(
            `<button type="button" class="btn btn-sm exec-causal-btn" data-jump-problem="${esc(cid)}">衍生问题：<span class="mono">${esc(cid)}</span></button>`
          );
        }
        const causalRowHtml =
          causalBtns.length > 0
            ? `<div class="exec-problem-row"><span class="muted-note">重新生成因果链：</span><div class="exec-inline-chips">${causalBtns.join(" ")}</div></div>`
            : "";

        const steps = Array.isArray(p.steps) ? p.steps : [];
        let stepsHtml;
        if (steps.length === 0) {
          stepsHtml = `<div class="muted-note">尚无处理经过步骤（steps: []）</div>`;
        } else {
          const stepRows = steps
            .map(
              (st) => `
                <tr>
                  <td class="mono">${esc(st.step_no)}</td>
                  <td>${esc(st.action)}</td>
                  <td>${esc(st.result)}</td>
                </tr>
              `
            )
            .join("");
          stepsHtml = `
            <div class="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>步骤</th>
                    <th>处理动作（action）</th>
                    <th>处理结果（result）</th>
                  </tr>
                </thead>
                <tbody>${stepRows}</tbody>
              </table>
            </div>
          `;
        }

        return `
          <div class="exec-problem-card" data-problem-id="${esc(p.problem_id)}">
            <div class="exec-problem-head">
              <div class="exec-problem-head-left">
                <code class="req-code mono">${esc(p.problem_id)}</code>
                <span class="badge badge-warn">${esc(p.kind)}</span>
                <span class="badge badge-off">${esc(p.position_kind)}</span>
                ${posHtml}
              </div>
              <div class="exec-problem-head-right">
                ${handToBadge}
                ${outcomeBadge}
              </div>
            </div>
            ${candHtml}
            <div class="exec-problem-row"><span class="muted-note">发现于：</span><span>${foundAtHtml}</span></div>
            <div class="exec-problem-row"><span class="muted-note">计算 / 判断：</span><span>${judgmentHtml}</span></div>
            ${causalRowHtml}
            <div>${stepsHtml}</div>
          </div>
        `;
      })
      .join("");
  }

  // ==================== B15 人工注解记录区（步骤 6.2 / 6.3） ====================

  function annotationImpactStatusBadgeHtml(impactStatus) {
    if (impactStatus === "DEFAULT_LOCAL") {
      return `<span class="badge badge-info">默认本实例重生成（DEFAULT_LOCAL）</span>`;
    }
    if (impactStatus === "NO_PROPAGATE") {
      return `<span class="badge badge-ok">判定不向上传递（NO_PROPAGATE）</span>`;
    }
    if (impactStatus === "PROPAGATED") {
      return `<span class="badge badge-warn">已向上传递重生成（PROPAGATED）</span>`;
    }
    return `<span class="badge badge-off">${esc(impactStatus || "-")}</span>`;
  }

  function resolveAnnotationFieldChineseName(runtime, askingInstanceId, askingField) {
    if (!runtime || !askingField) return askingField || "-";
    const instances = Array.isArray(runtime.instances) ? runtime.instances : [];
    const inst = instances.find((i) => i && i.instance_id === askingInstanceId) || null;
    if (!inst || !inst.type) return askingField;
    const tm = runtime.type_metadata ? runtime.type_metadata[inst.type] : null;
    const fm = tm && tm.fields ? tm.fields[askingField] : null;
    return fm && fm.name ? fm.name : askingField;
  }

  function renderAnnotationsBox(runtime) {
    const countEl = document.getElementById("exec-annotations-count");
    const listEl = document.getElementById("exec-annotations-list");
    if (!listEl) return;

    const annotations = Array.isArray(runtime && runtime.annotations)
      ? runtime.annotations
      : [];
    if (countEl) {
      countEl.textContent = `共 ${annotations.length} 条`;
    }

    if (annotations.length === 0) {
      listEl.innerHTML = `<div class="concept-card-box muted-note">尚无人工注解记录。</div>`;
      return;
    }

    const sorted = [...annotations].sort(
      (a, b) => Number(a.annotation_no || 0) - Number(b.annotation_no || 0)
    );

    listEl.innerHTML = sorted
      .map((ann) => {
        const fieldChineseName = resolveAnnotationFieldChineseName(
          runtime,
          ann.asking_instance_id,
          ann.asking_field
        );
        const askingFieldPos =
          ann.asking_position && ann.asking_field
            ? `${ann.asking_position}/${ann.asking_field}`
            : ann.asking_position || "";

        const regenRowHtml =
          hasOwn(ann, "regen_start_instance_id") && ann.regen_start_instance_id
            ? `<div class="exec-annotation-row">
                 <span class="muted-note">重新生成追溯：</span>
                 <span>旧起点实例 <button type="button" class="link-jump-btn" data-jump-instance-id="${esc(ann.regen_start_instance_id)}"><span class="mono">${esc(ann.regen_start_instance_id)}</span></button></span>
                 <span>→</span>
                 <span>新建实例 <button type="button" class="link-jump-btn" data-jump-instance-id="${esc(ann.new_start_instance_id)}"><span class="mono">${esc(ann.new_start_instance_id)}</span></button></span>
               </div>`
            : "";

        const targetRowHtml =
          hasOwn(ann, "target_position") && ann.target_position
            ? `<div class="exec-annotation-row">
                 <span class="muted-note">传递终点位置：</span>
                 <button type="button" class="link-jump-btn" data-jump-instance-pos="${esc(ann.target_position)}"><span class="mono">${esc(ann.target_position)}</span></button>
                 ${
                   hasOwn(ann, "target_instance_id") && ann.target_instance_id
                     ? `<span>（实例 <button type="button" class="link-jump-btn" data-jump-instance-id="${esc(ann.target_instance_id)}"><span class="mono">${esc(ann.target_instance_id)}</span></button>）</span>`
                     : ""
                 }
               </div>`
            : "";

        const evList = Array.isArray(ann.evidence_positions) ? ann.evidence_positions : [];
        const evidenceRowHtml =
          evList.length > 0
            ? `<div class="exec-annotation-row">
                 <span class="muted-note">影响判定依据出处：</span>
                 <div class="exec-inline-chips">${evList.map((ep) => renderMaterialPosChipHtml(ep, null)).join(" ")}</div>
               </div>`
            : "";

        const impactReasonRowHtml =
          hasOwn(ann, "impact_reason") && ann.impact_reason
            ? `<div class="exec-annotation-row"><span class="muted-note">影响范围判定理由：</span><span>${esc(ann.impact_reason)}</span></div>`
            : "";

        return `
          <div class="exec-annotation-card" data-annotation-id="${esc(ann.annotation_id)}">
            <div class="exec-annotation-head">
              <div class="exec-inline-chips">
                <code class="req-code mono">${esc(ann.annotation_id)}</code>
                ${annotationImpactStatusBadgeHtml(ann.impact_status)}
                <span>关联问题：<button type="button" class="link-jump-btn" data-jump-problem="${esc(ann.problem_id)}"><span class="mono">${esc(ann.problem_id)}</span></button></span>
              </div>
              <div class="exec-inline-chips">
                ${renderMaterialPosChipHtml(ann.material_doc, "用户补充")}
              </div>
            </div>
            <div class="exec-annotation-row">
              <span class="muted-note">提问位置与字段：</span>
              <button type="button" class="link-jump-btn" data-jump-instance-pos="${esc(askingFieldPos)}"><span class="mono">${esc(ann.asking_position)}</span></button>
              <span>（原实例 <button type="button" class="link-jump-btn" data-jump-instance-id="${esc(ann.asking_instance_id)}"><span class="mono">${esc(ann.asking_instance_id)}</span></button>）</span>
              <span>· <strong>${esc(fieldChineseName)}</strong> <code class="mono">#${esc(ann.asking_field)}</code></span>
            </div>
            <div class="exec-annotation-row">
              <span class="muted-note">当次引导问题：</span>
              <span>${esc(ann.question_text)}</span>
            </div>
            ${targetRowHtml}
            ${evidenceRowHtml}
            ${impactReasonRowHtml}
            ${regenRowHtml}
          </div>
        `;
      })
      .join("");
  }

  // ==================== B13 AI 调用记录与缓存统计 ====================

  function renderAiLogsBox(runtime) {
    const summaryEl = document.getElementById("exec-ai-summary-bar");
    const listEl = document.getElementById("exec-ai-logs-list");
    const statusFilterEl = document.getElementById("exec-ai-status-filter");
    const cacheFilterEl = document.getElementById("exec-ai-cache-filter");
    if (!summaryEl || !listEl) return;

    const sum = (runtime && runtime.ai_call_summary) || {
      total_calls: 0,
      cache_hit_calls: 0,
      model_invoked_calls: 0,
      succeeded_calls: 0,
      failed_calls: 0
    };

    summaryEl.innerHTML = `
      <span class="badge badge-info">总调用：${esc(sum.total_calls)}</span>
      <span class="badge badge-ok">命中缓存：${esc(sum.cache_hit_calls)}</span>
      <span class="badge badge-off">实际调模型：${esc(sum.model_invoked_calls)}</span>
      <span class="badge badge-ok">成功：${esc(sum.succeeded_calls)}</span>
      <span class="badge ${Number(sum.failed_calls) > 0 ? "badge-danger" : "badge-off"}">失败：${esc(sum.failed_calls)}</span>
    `;

    const logs = Array.isArray(runtime && runtime.ai_call_logs) ? runtime.ai_call_logs : [];
    if (logs.length === 0) {
      listEl.innerHTML = `<div class="concept-card-box muted-note">尚无 AI 调用记录。</div>`;
      return;
    }

    const statusVal = statusFilterEl ? statusFilterEl.value : "";
    const cacheVal = cacheFilterEl ? cacheFilterEl.value : "";
    const filtered = logs.filter((log) => {
      if (statusVal && log.status !== statusVal) return false;
      if (cacheVal === "CACHE_HIT" && !log.cache_hit) return false;
      if (cacheVal === "MODEL_INVOKED" && log.cache_hit) return false;
      return true;
    });

    if (filtered.length === 0) {
      listEl.innerHTML = `<div class="concept-card-box muted-note">当前筛选条件下没有匹配的 AI 调用记录（共 ${logs.length} 条记录）。</div>`;
      return;
    }

    listEl.innerHTML = filtered
      .map((log) => {
        const isFailed = log.status === "FAILED";
        const statusBadge = isFailed
          ? `<span class="badge badge-danger">FAILED</span>`
          : `<span class="badge badge-ok">SUCCESS</span>`;
        const cacheBadge = log.cache_hit
          ? `<span class="badge badge-info">命中缓存</span>`
          : `<span class="badge badge-off">实际调用</span>`;
        const kindBadge = log.call_kind
          ? `<span class="badge badge-off">${esc(log.call_kind)}</span>`
          : "";
        const verBadge = log.prompt_version
          ? `<span class="badge badge-off mono">${esc(log.prompt_version)}</span>`
          : "";
        const modelInfo = [
          log.instance_key || "-",
          log.provider_type ? `(${log.provider_type}${log.model_id ? " / " + log.model_id : ""})` : ""
        ]
          .filter(Boolean)
          .join(" ");

        const posHtml = log.instance_position
          ? `<span>关联实例位置：<button type="button" class="link-jump-btn" data-jump-instance-pos="${esc(log.instance_position)}"><span class="mono">${esc(log.instance_position)}</span></button></span>`
          : "";
        const fpHtml = log.fingerprint
          ? `<span>指纹：<code class="mono">${esc(log.fingerprint)}</code></span>`
          : "";

        const errBlockHtml =
          hasOwn(log, "error_message") && log.error_message
            ? `<div class="req-block call-log-error">
                 <div class="req-block-label">失败原因（error_message）</div>
                 <div class="req-block-text mono">${esc(log.error_message)}</div>
               </div>`
            : "";
        const replyBlockHtml = hasOwn(log, "reply")
          ? `<div class="req-block req-block-spec">
               <div class="req-block-label">模型原始回复（reply）</div>
               <pre class="mono exec-ai-pre">${esc(log.reply)}</pre>
             </div>`
          : `<div class="req-block">
               <div class="req-block-label">模型原始回复（reply）</div>
               <div class="muted-note">（本次调用无回复正文）</div>
             </div>`;

        return `
          <div class="exec-ai-log-card" data-ai-seq="${esc(log.seq)}" data-ai-status="${esc(log.status)}" data-ai-cache-hit="${log.cache_hit ? "true" : "false"}">
            <div class="exec-ai-log-head">
              <div class="exec-ai-log-head-left">
                <code class="req-code mono">#${esc(log.seq)}</code>
                ${kindBadge}
                ${verBadge}
                <span class="mono">${esc(modelInfo)}</span>
                ${cacheBadge}
                ${statusBadge}
              </div>
              <div class="exec-ai-log-head-right">
                <span class="badge badge-off mono">${esc(log.duration_ms)} ms</span>
                <span class="muted-note mono">${esc(fmtStoredTime(log.created_at))}</span>
              </div>
            </div>
            <div class="exec-ai-log-meta-row">
              ${posHtml}
              ${fpHtml}
            </div>
            <details class="exec-ai-log-details"${isFailed ? " open" : ""}>
              <summary data-clickable="true">查看提示词与回复全文</summary>
              ${errBlockHtml}
              <div class="req-block">
                <div class="req-block-label">完整提示词（prompt）</div>
                <pre class="mono exec-ai-pre">${esc(log.prompt || "")}</pre>
              </div>
              ${replyBlockHtml}
            </details>
          </div>
        `;
      })
      .join("");
  }

  function renderRuntimeSection(exec, planSnapshot, runtime, options = {}) {
    renderActionBox(exec, planSnapshot, runtime, options);
    renderGuideBox(exec, planSnapshot, runtime, options);
    renderMissingConfirmBox(exec, planSnapshot, runtime);
    renderMaterialsBox(runtime);
    renderInstancesBox(runtime);
    renderHistoryAndUnassignedBox(runtime);
    renderProblemsBox(runtime);
    renderAnnotationsBox(runtime);
    renderAiLogsBox(runtime);
    syncActiveMaterialChipClasses();
  }

  // ==================== 跨区块定位联动 ====================

  function clearJumpTargetHighlights() {
    document
      .querySelectorAll("#exec-detail-panel .exec-jump-target-highlight")
      .forEach((el) => el.classList.remove("exec-jump-target-highlight"));
  }

  function expandActiveAncestorChain(targetInstanceId) {
    const instances = Array.isArray(currentDetailRuntime && currentDetailRuntime.instances)
      ? currentDetailRuntime.instances
      : [];
    const byId = new Map();
    for (const inst of instances) {
      byId.set(inst.instance_id, inst);
    }
    let cur = byId.get(targetInstanceId);
    let changed = false;
    const guard = new Set();
    while (cur && !guard.has(cur.instance_id)) {
      guard.add(cur.instance_id);
      if (collapsedInstanceIds.has(cur.instance_id)) {
        collapsedInstanceIds.delete(cur.instance_id);
        changed = true;
      }
      cur = cur.parent_instance_id ? byId.get(cur.parent_instance_id) : null;
    }
    if (changed) {
      renderInstancesBox(currentDetailRuntime);
      syncActiveMaterialChipClasses();
    }
  }

  function findElementByAttr(containerSelector, itemSelector, attrName, attrVal) {
    const root = document.querySelector(containerSelector);
    if (!root) return null;
    const list = root.querySelectorAll(itemSelector);
    for (const el of list) {
      if (el.getAttribute(attrName) === attrVal) {
        return el;
      }
    }
    return null;
  }

  function jumpToInstanceById(targetId, optionalFieldIdent, optionalItemId) {
    if (!targetId || !currentDetailRuntime) return;
    const instances = Array.isArray(currentDetailRuntime.instances)
      ? currentDetailRuntime.instances
      : [];
    const targetInst = instances.find((i) => i.instance_id === targetId) || null;

    if (targetInst && !targetInst.voided) {
      expandActiveAncestorChain(targetInst.instance_id);
      clearJumpTargetHighlights();
      const nodeEl = findElementByAttr(
        "#exec-instances-tree",
        ".exec-inst-node",
        "data-instance-id",
        targetInst.instance_id
      );
      if (!nodeEl) return;
      nodeEl.classList.add("exec-jump-target-highlight");
      let scrollEl = nodeEl;
      if (optionalItemId) {
        const itemEl = Array.from(nodeEl.querySelectorAll("[data-item-id]")).find(
          (el) => el.getAttribute("data-item-id") === optionalItemId
        );
        if (itemEl) {
          itemEl.classList.add("exec-jump-target-highlight");
          scrollEl = itemEl;
        }
      } else if (optionalFieldIdent) {
        const rowEl = Array.from(nodeEl.querySelectorAll("tr[data-field-ident]")).find(
          (el) => el.getAttribute("data-field-ident") === optionalFieldIdent
        );
        if (rowEl) {
          rowEl.classList.add("exec-jump-target-highlight");
          scrollEl = rowEl;
        }
      }
      scrollEl.scrollIntoView({ behavior: "instant", block: "nearest" });
      return;
    }

    if (targetInst && targetInst.voided) {
      clearJumpTargetHighlights();
      const voidedCard = findElementByAttr(
        "#exec-voided-instances-wrap",
        ".exec-voided-inst-card",
        "data-voided-instance-id",
        targetInst.instance_id
      );
      if (!voidedCard) return;
      voidedCard.open = true;
      voidedCard.classList.add("exec-jump-target-highlight");
      let scrollEl = voidedCard;
      if (optionalFieldIdent) {
        const rowEl = Array.from(voidedCard.querySelectorAll("tr[data-field-ident]")).find(
          (el) => el.getAttribute("data-field-ident") === optionalFieldIdent
        );
        if (rowEl) {
          rowEl.classList.add("exec-jump-target-highlight");
          scrollEl = rowEl;
        }
      }
      scrollEl.scrollIntoView({ behavior: "instant", block: "nearest" });
      return;
    }

    // 目标可能是值/引用列表项的叶子 item_id
    for (const inst of instances) {
      const fields = Array.isArray(inst.fields) ? inst.fields : [];
      for (const f of fields) {
        const items = Array.isArray(f.items) ? f.items : [];
        for (const it of items) {
          if (it.item_id === targetId) {
            if (it.child_instance_id) {
              jumpToInstanceById(it.child_instance_id, null, null);
            } else {
              jumpToInstanceById(inst.instance_id, f.field, it.item_id);
            }
            return;
          }
        }
      }
    }
  }

  function jumpToInstanceByPosition(posStr) {
    if (!posStr || !currentDetailRuntime) return;
    const instances = Array.isArray(currentDetailRuntime.instances)
      ? currentDetailRuntime.instances
      : [];

    // 1) 精确匹配复合实例 position（优先活跃实例）
    const exactActive = instances.find((i) => !i.voided && i.position === posStr);
    if (exactActive) {
      jumpToInstanceById(exactActive.instance_id, null, null);
      return;
    }
    const exactVoided = instances.find((i) => i.voided && i.position === posStr);
    if (exactVoided) {
      jumpToInstanceById(exactVoided.instance_id, null, null);
      return;
    }

    // 2) 精确匹配列表项 item_position 或字段级 position
    const orderedInsts = [
      ...instances.filter((i) => !i.voided),
      ...instances.filter((i) => i.voided)
    ];
    for (const inst of orderedInsts) {
      const fields = Array.isArray(inst.fields) ? inst.fields : [];
      for (const f of fields) {
        if (`${inst.position}/${f.field}` === posStr) {
          jumpToInstanceById(inst.instance_id, f.field, null);
          return;
        }
        const items = Array.isArray(f.items) ? f.items : [];
        for (const it of items) {
          if (it.item_position === posStr) {
            if (it.child_instance_id) {
              jumpToInstanceById(it.child_instance_id, null, null);
            } else {
              jumpToInstanceById(inst.instance_id, f.field, it.item_id);
            }
            return;
          }
        }
      }
    }

    // 3) 最长前缀回退匹配到所属复合实例
    let bestMatch = null;
    for (const inst of orderedInsts) {
      if (inst.position && posStr.startsWith(inst.position + "/")) {
        if (!bestMatch || inst.position.length > bestMatch.position.length) {
          bestMatch = inst;
        }
      }
    }
    if (bestMatch) {
      const rest = posStr.slice(bestMatch.position.length + 1);
      const firstSeg = rest.split("/")[0].split("[")[0];
      jumpToInstanceById(bestMatch.instance_id, firstSeg || null, null);
    }
  }

  function jumpToProblemById(problemId) {
    if (!problemId || !currentDetailRuntime) return;
    const filterEl = document.getElementById("exec-problem-filter");
    let cardEl = findElementByAttr(
      "#exec-problems-list",
      ".exec-problem-card",
      "data-problem-id",
      problemId
    );
    if (!cardEl && filterEl && filterEl.value !== "") {
      filterEl.value = "";
      renderProblemsBox(currentDetailRuntime);
      syncActiveMaterialChipClasses();
      cardEl = findElementByAttr(
        "#exec-problems-list",
        ".exec-problem-card",
        "data-problem-id",
        problemId
      );
    }
    if (!cardEl) return;
    clearJumpTargetHighlights();
    cardEl.classList.add("exec-jump-target-highlight");
    cardEl.scrollIntoView({ behavior: "instant", block: "nearest" });
  }

  // ==================== B8 启动执行与继续执行提交及 502 自动刷新留痕 ====================

  async function refreshRuntimeAfterNon2xx(executionId, errorMsg) {
    hideAllExecToasts();
    try {
      const [detailData, runtimeData] = await Promise.all([
        apiGet("/api/executions/detail?execution_id=" + encodeURIComponent(executionId)),
        apiGet("/api/executions/runtime?execution_id=" + encodeURIComponent(executionId)),
        loadExecutionList()
      ]);
      const freshExec =
        (runtimeData && runtimeData.execution) ||
        (detailData && detailData.execution) ||
        currentDetailExecution;
      if (freshExec) {
        renderDetailView(freshExec, currentDetailPlanSnapshot, runtimeData, {
          keepActionError: true,
          preserveFormInputs: true
        });
      }
    } catch (_) {
      // 保留主错误横幅
    }
    hideAllExecToasts();
    setBoxAlert("exec-action-error", errorMsg);
  }

  async function runStartExecution() {
    if (actionSubmitting || !currentDetailExecution) return;
    if (currentDetailExecution.status !== "已就绪") return;
    const support = evaluatePlanStartSupport(currentDetailPlanSnapshot);
    if (!support.supported) {
      syncStartControlsState();
      return;
    }

    const rawDocsPayload = startRawDocDrafts.map((d) => ({
      source: d.source === "用户补充" ? "用户补充" : "原始数据",
      content: d.content || ""
    }));
    if (
      rawDocsPayload.length === 0 ||
      rawDocsPayload.some((d) => d.content.trim().length === 0 || d.content.includes("\u0000"))
    ) {
      syncStartControlsState();
      return;
    }

    const modelSelect = document.getElementById("exec-start-model-select");
    const selectedModel = modelSelect ? modelSelect.value.trim() : "";
    const targetId = currentDetailExecution.execution_id;

    const payload = {
      execution_id: targetId,
      expected_current: {
        stage: currentDetailExecution.stage,
        entry_type: currentDetailExecution.entry_type,
        status: currentDetailExecution.status
      },
      raw_docs: rawDocsPayload
    };
    if (selectedModel.length > 0) {
      payload.model_instance = selectedModel;
    }

    showGlobalError("");
    hideAllExecToasts();
    setBoxAlert("exec-action-error", "");
    actionSubmitting = true;
    syncStartControlsState();

    try {
      const runtimeResp = await apiPost("/api/executions/start", payload);
      actionSubmitting = false;
      activeHighlightPositions = [];
      collapsedInstanceIds.clear();
      const updatedExec =
        (runtimeResp && runtimeResp.execution) || currentDetailExecution;
      renderDetailView(updatedExec, currentDetailPlanSnapshot, runtimeResp);
      await loadExecutionList();

      if (updatedExec.status === "已结束") {
        showExecToast(
          "exec-detail-toast",
          `已启动执行 ${updatedExec.execution_id} 并完成运行（状态：${updatedExec.status}，结局：${updatedExec.outcome}）。`
        );
      } else if (updatedExec.status === "执行中") {
        const probCount = Array.isArray(runtimeResp && runtimeResp.problems)
          ? runtimeResp.problems.length
          : 0;
        showExecToast(
          "exec-detail-toast",
          `已启动执行 ${updatedExec.execution_id}，当前停在“${updatedExec.status}”暂停态（问题 ${probCount} 条）。`
        );
      }
    } catch (err) {
      actionSubmitting = false;
      await refreshRuntimeAfterNon2xx(targetId, err.message);
    }
  }

  async function runResumeExecution() {
    if (actionSubmitting || !currentDetailExecution) return;
    if (currentDetailExecution.status !== "执行中") return;

    const modelSelect = document.getElementById("exec-resume-model-select");
    const selectedModel = modelSelect ? modelSelect.value.trim() : "";
    const targetId = currentDetailExecution.execution_id;

    const payload = {
      execution_id: targetId,
      expected_current: {
        stage: currentDetailExecution.stage,
        entry_type: currentDetailExecution.entry_type,
        status: currentDetailExecution.status
      }
    };
    if (selectedModel.length > 0) {
      payload.model_instance = selectedModel;
    }

    showGlobalError("");
    hideAllExecToasts();
    setBoxAlert("exec-action-error", "");
    actionSubmitting = true;
    const resumeBtn = document.getElementById("btn-exec-resume");
    if (resumeBtn) resumeBtn.disabled = true;
    if (modelSelect) modelSelect.disabled = true;
    syncGuideControlsState();

    try {
      const runtimeResp = await apiPost("/api/executions/resume", payload);
      actionSubmitting = false;
      activeHighlightPositions = [];
      collapsedInstanceIds.clear();
      const updatedExec =
        (runtimeResp && runtimeResp.execution) || currentDetailExecution;
      renderDetailView(updatedExec, currentDetailPlanSnapshot, runtimeResp);
      await loadExecutionList();

      if (updatedExec.status === "已结束") {
        showExecToast(
          "exec-detail-toast",
          `已继续执行 ${updatedExec.execution_id} 并完成运行（状态：${updatedExec.status}，结局：${updatedExec.outcome}）。`
        );
      } else if (updatedExec.status === "执行中") {
        const probCount = Array.isArray(runtimeResp && runtimeResp.problems)
          ? runtimeResp.problems.length
          : 0;
        showExecToast(
          "exec-detail-toast",
          `已继续执行 ${updatedExec.execution_id}，当前仍处于“${updatedExec.status}”暂停态（问题 ${probCount} 条）。`
        );
      }
    } catch (err) {
      actionSubmitting = false;
      await refreshRuntimeAfterNon2xx(targetId, err.message);
    }
  }

  async function runGenerateGuideQuestion() {
    if (actionSubmitting || !currentDetailExecution) return;
    if (currentDetailExecution.status !== "执行中") return;
    if (currentComputedGuideQueue.length === 0) return;

    const guideModelSelect = document.getElementById("exec-guide-model-select");
    const selectedModel = guideModelSelect ? guideModelSelect.value.trim() : "";
    const targetId = currentDetailExecution.execution_id;

    const payload = {
      execution_id: targetId,
      expected_current: {
        stage: currentDetailExecution.stage,
        entry_type: currentDetailExecution.entry_type,
        status: currentDetailExecution.status
      }
    };
    if (selectedModel.length > 0) {
      payload.model_instance = selectedModel;
    }

    showGlobalError("");
    hideAllExecToasts();
    setBoxAlert("exec-action-error", "");
    actionSubmitting = true;
    syncGuideControlsState();

    try {
      const resp = await apiPost("/api/executions/guide-question", payload);
      actionSubmitting = false;
      const guide = resp && resp.guide ? resp.guide : null;
      const runtimeResp = (resp && resp.runtime) || currentDetailRuntime;
      if (guide) {
        const returnedKey = buildGuideTargetKey(
          guide.execution_id,
          guide.problem_id,
          guide.asking_field
        );
        if (currentGuideTargetKey !== returnedKey) {
          guideAnswerDraft = "";
        }
        currentGuideTargetKey = returnedKey;
        currentGuideQuestionState = guide;
      }
      const updatedExec =
        (runtimeResp && runtimeResp.execution) || currentDetailExecution;
      renderDetailView(updatedExec, currentDetailPlanSnapshot, runtimeResp, {
        preserveFormInputs: true
      });
      await loadExecutionList();

      if (guide) {
        showExecToast(
          "exec-detail-toast",
          `已为问题 ${guide.problem_id}（字段 #${guide.asking_field}）生成引导问题。`
        );
      }
    } catch (err) {
      actionSubmitting = false;
      await refreshRuntimeAfterNon2xx(targetId, err.message);
    }
  }

  async function runSubmitGuideAnswer() {
    if (actionSubmitting || !currentDetailExecution) return;
    if (currentDetailExecution.status !== "执行中") return;
    if (currentComputedGuideQueue.length === 0) return;

    const head = currentComputedGuideQueue[0];
    if (!hasMatchingGeneratedGuideQuestion(currentDetailExecution, head)) {
      syncGuideControlsState();
      return;
    }
    if (!hasUnicodeNonWhiteSpace(guideAnswerDraft) || guideAnswerDraft.includes("\u0000")) {
      syncGuideControlsState();
      return;
    }

    const guideModelSelect = document.getElementById("exec-guide-model-select");
    const selectedModel = guideModelSelect ? guideModelSelect.value.trim() : "";
    const targetId = currentDetailExecution.execution_id;

    const payload = {
      execution_id: targetId,
      expected_current: {
        stage: currentDetailExecution.stage,
        entry_type: currentDetailExecution.entry_type,
        status: currentDetailExecution.status
      },
      problem_id: currentGuideQuestionState.problem_id,
      asking_field: currentGuideQuestionState.asking_field,
      question_text: currentGuideQuestionState.question,
      answer_text: guideAnswerDraft
    };
    if (selectedModel.length > 0) {
      payload.model_instance = selectedModel;
    }

    showGlobalError("");
    hideAllExecToasts();
    setBoxAlert("exec-action-error", "");
    actionSubmitting = true;
    syncGuideControlsState();

    try {
      const runtimeResp = await apiPost("/api/executions/answer", payload);
      actionSubmitting = false;
      resetGuideInteractiveDrafts(null);
      activeHighlightPositions = [];
      collapsedInstanceIds.clear();
      const updatedExec =
        (runtimeResp && runtimeResp.execution) || currentDetailExecution;
      renderDetailView(updatedExec, currentDetailPlanSnapshot, runtimeResp, {
        preserveFormInputs: true
      });
      await loadExecutionList();

      const anns = Array.isArray(runtimeResp && runtimeResp.annotations)
        ? runtimeResp.annotations
        : [];
      const lastAnn = anns.length > 0 ? anns[anns.length - 1] : null;
      const docLabel = lastAnn && lastAnn.material_doc ? lastAnn.material_doc : "用户补充文档";
      const annLabel = lastAnn && lastAnn.annotation_id ? lastAnn.annotation_id : "-";

      if (updatedExec.status === "已结束") {
        showExecToast(
          "exec-detail-toast",
          `已提交补充回答（登记 ${docLabel}、人工注解 ${annLabel}）并完成运行（状态：${updatedExec.status}，结局：${updatedExec.outcome}）。`
        );
      } else {
        const remCount = currentComputedGuideQueue.length;
        const suffix =
          remCount > 0
            ? `剩余待引导 ${remCount} 项。`
            : `当前状态：${updatedExec.status}。`;
        showExecToast(
          "exec-detail-toast",
          `已提交补充回答（登记 ${docLabel}、人工注解 ${annLabel}）并完成重新生成，${suffix}`
        );
      }
    } catch (err) {
      actionSubmitting = false;
      await refreshRuntimeAfterNon2xx(targetId, err.message);
    }
  }

  async function runSubmitMarkMissingTemp() {
    if (actionSubmitting || !currentDetailExecution) return;
    if (currentDetailExecution.status !== "执行中") return;
    if (currentComputedGuideQueue.length === 0) return;

    const head = currentComputedGuideQueue[0];
    const provBy = missingProvidedByDraft;
    const provWhen = missingProvideWhenDraft;
    if (!isPlainTextNoQuotesValid(provBy) || !isPlainTextNoQuotesValid(provWhen)) {
      syncGuideControlsState();
      return;
    }

    const guideModelSelect = document.getElementById("exec-guide-model-select");
    const selectedModel = guideModelSelect ? guideModelSelect.value.trim() : "";
    const targetId = currentDetailExecution.execution_id;
    const submittedProbId = head.problem.problem_id;

    const payload = {
      execution_id: targetId,
      expected_current: {
        stage: currentDetailExecution.stage,
        entry_type: currentDetailExecution.entry_type,
        status: currentDetailExecution.status
      },
      problem_id: submittedProbId,
      provided_by: provBy,
      provide_when: provWhen
    };
    if (selectedModel.length > 0) {
      payload.model_instance = selectedModel;
    }

    showGlobalError("");
    hideAllExecToasts();
    setBoxAlert("exec-action-error", "");
    actionSubmitting = true;
    syncGuideControlsState();

    try {
      const runtimeResp = await apiPost("/api/executions/mark-missing-temp", payload);
      actionSubmitting = false;
      resetGuideInteractiveDrafts(null);
      activeHighlightPositions = [];
      collapsedInstanceIds.clear();
      const updatedExec =
        (runtimeResp && runtimeResp.execution) || currentDetailExecution;
      renderDetailView(updatedExec, currentDetailPlanSnapshot, runtimeResp, {
        preserveFormInputs: true
      });
      await loadExecutionList();

      if (updatedExec && updatedExec.status === "执行中") {
        showExecToast(
          "exec-detail-toast",
          `已将问题 ${submittedProbId} 记为暂缺（由 ${provBy} 于 ${provWhen} 提供；剩余待引导 ${currentComputedGuideQueue.length} 项）。`
        );
      } else {
        const stLabel = (updatedExec && updatedExec.status) || "-";
        const outPart =
          updatedExec && updatedExec.outcome ? `，结局：${updatedExec.outcome}` : "";
        showExecToast(
          "exec-detail-toast",
          `已将问题 ${submittedProbId} 记为暂缺（由 ${provBy} 于 ${provWhen} 提供）并完成运行（状态：${stLabel}${outPart}）。`
        );
      }
    } catch (err) {
      actionSubmitting = false;
      await refreshRuntimeAfterNon2xx(targetId, err.message);
    }
  }

  async function runSubmitConfirmMissingTemp(decision) {
    if (actionSubmitting || !currentDetailExecution || !currentDetailRuntime) return;
    if (currentDetailExecution.status !== "执行中") return;
    const pmc = currentDetailRuntime.pending_missing_confirmation;
    if (!pmc) {
      syncGuideControlsState();
      return;
    }
    if (decision !== "确认完成" && decision !== "放弃") return;

    const targetId = currentDetailExecution.execution_id;
    const expectedMissingFields = Array.isArray(pmc.missing_fields)
      ? [...pmc.missing_fields]
      : [];
    const expectedDeferredChecks = Array.isArray(pmc.deferred_checks)
      ? [...pmc.deferred_checks]
      : [];

    const payload = {
      execution_id: targetId,
      expected_current: {
        stage: currentDetailExecution.stage,
        entry_type: currentDetailExecution.entry_type,
        status: currentDetailExecution.status
      },
      decision,
      expected_missing_fields: expectedMissingFields,
      expected_deferred_checks: expectedDeferredChecks
    };

    showGlobalError("");
    hideAllExecToasts();
    setBoxAlert("exec-action-error", "");
    actionSubmitting = true;
    syncGuideControlsState();

    try {
      const runtimeResp = await apiPost("/api/executions/confirm-missing-temp", payload);
      actionSubmitting = false;
      activeHighlightPositions = [];
      collapsedInstanceIds.clear();
      const updatedExec =
        (runtimeResp && runtimeResp.execution) || currentDetailExecution;
      renderDetailView(updatedExec, currentDetailPlanSnapshot, runtimeResp);
      await loadExecutionList();

      if (decision === "确认完成") {
        showExecToast(
          "exec-detail-toast",
          `已确认暂缺字段与暂缓校验，执行 ${updatedExec.execution_id} 已封板完结（状态：${updatedExec.status}，结局：${updatedExec.outcome}）。`
        );
      } else {
        showExecToast(
          "exec-detail-toast",
          `已放弃暂缺确认，执行 ${updatedExec.execution_id} 已结束（状态：${updatedExec.status}，结局：${updatedExec.outcome}）。`
        );
      }
    } catch (err) {
      actionSubmitting = false;
      await refreshRuntimeAfterNon2xx(targetId, err.message);
    }
  }

  function renderDetailView(exec, planSnapshot, runtimeSnapshot, options = {}) {
    currentDetailExecution = exec;
    currentDetailPlanSnapshot = planSnapshot || null;
    currentDetailRuntime = runtimeSnapshot || null;

    const titleEl = document.getElementById("exec-detail-title");
    const badgesEl = document.getElementById("exec-detail-badges");
    const voidBtn = document.getElementById("btn-exec-detail-void");
    const metaGrid = document.getElementById("exec-detail-meta-grid");
    const noPlanNote = document.getElementById("exec-detail-no-plan-note");
    const planBox = document.getElementById("exec-detail-plan-box");
    const rawDetails = document.getElementById("exec-detail-raw-json-details");
    const rawPre = document.getElementById("exec-detail-raw-json-pre");

    if (titleEl) {
      titleEl.textContent = `执行 ${exec.execution_id}`;
    }
    if (badgesEl) {
      const badgeParts = [execStatusBadgeHtml(exec.status)];
      if (exec.outcome) {
        badgeParts.push(execOutcomeBadgeHtml(exec.outcome));
      }
      badgesEl.innerHTML = badgeParts.join(" ");
    }
    if (voidBtn) {
      voidBtn.classList.toggle("hidden", exec.status === "已结束");
    }

    const supHtml = exec.superseded_by
      ? `<button type="button" class="link-jump-btn" data-action="open-superseded-exec" data-exec-id="${esc(exec.superseded_by)}"><span class="mono">${esc(exec.superseded_by)}</span></button>`
      : `<span class="muted-note">-</span>`;

    const activeRootId =
      currentDetailRuntime && currentDetailRuntime.active_root_instance_id
        ? currentDetailRuntime.active_root_instance_id
        : null;
    const regeneratedRootSubHtml =
      activeRootId && activeRootId !== exec.root_instance_id
        ? `<div class="item-sub">当前存活根实例：<button type="button" class="link-jump-btn" data-jump-instance-id="${esc(activeRootId)}"><span class="mono">${esc(activeRootId)}</span></button> <span class="muted-note mono">（inst/${esc(exec.stage)}[${esc(activeRootId)}]）</span></div>`
        : "";

    const metaItems = [
      `<div class="exec-meta-item"><span class="exec-meta-label">执行标识（execution_id）</span><span class="exec-meta-val mono">${esc(exec.execution_id)}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">根实例标识与规范位置</span><span class="exec-meta-val"><code class="mono">${esc(exec.root_instance_id)}</code> <span class="muted-note mono">（inst/${esc(exec.stage)}[${esc(exec.root_instance_id)}]）</span>${regeneratedRootSubHtml}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">环节标识（stage）</span><span class="exec-meta-val mono">${esc(exec.stage)}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">入口类型版本（entry_type）</span><span class="exec-meta-val">${buildTypeJumpBtnHtml(exec.entry_type, exec.entry_type_name)}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">运行状态（status）</span><span class="exec-meta-val">${execStatusBadgeHtml(exec.status)}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">执行结局（outcome）</span><span class="exec-meta-val">${exec.outcome ? execOutcomeBadgeHtml(exec.outcome) : '<span class="muted-note">-</span>'}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">被取代执行（superseded_by）</span><span class="exec-meta-val">${supHtml}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">创建时间（created_at）</span><span class="exec-meta-val mono">${esc(fmtStoredTime(exec.created_at))}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">更新时间（updated_at）</span><span class="exec-meta-val mono">${esc(fmtStoredTime(exec.updated_at))}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">结束时间（ended_at）</span><span class="exec-meta-val mono">${esc(fmtStoredTime(exec.ended_at))}</span></div>`
    ];

    if (planSnapshot) {
      metaItems.push(
        `<div class="exec-meta-item"><span class="exec-meta-label">计划快照格式（format_version）</span><span class="exec-meta-val mono">${esc(planSnapshot.format_version)}</span></div>`,
        `<div class="exec-meta-item"><span class="exec-meta-label">快照保存时间（plan_created_at）</span><span class="exec-meta-val mono">${esc(fmtStoredTime(planSnapshot.plan_created_at))}</span></div>`,
        `<div class="exec-meta-item exec-meta-item-wide"><span class="exec-meta-val"><strong>快照来源：原样读取自 run_plan.plan_json（V9 固化保留，不随当前类型库重算）</strong></span></div>`
      );
    }

    if (metaGrid) {
      metaGrid.innerHTML = metaItems.join("");
    }

    renderRuntimeSection(exec, planSnapshot, currentDetailRuntime, options);

    if (!exec.has_plan || !planSnapshot) {
      if (noPlanNote) {
        noPlanNote.textContent = `该执行处于“${exec.status}”状态，未保存执行计划快照。`;
        noPlanNote.classList.remove("hidden");
      }
      if (planBox) {
        planBox.classList.add("hidden");
        planBox.innerHTML = "";
      }
      if (rawDetails) {
        rawDetails.classList.add("hidden");
        rawDetails.open = false;
      }
      if (rawPre) rawPre.textContent = "";
    } else {
      if (noPlanNote) {
        noPlanNote.classList.add("hidden");
        noPlanNote.textContent = "";
      }
      if (planBox) {
        planBox.innerHTML = buildExecutionPlanViewHtml(planSnapshot.plan);
        planBox.classList.remove("hidden");
      }
      if (rawPre) {
        rawPre.textContent = planSnapshot.plan_json || "";
      }
      if (rawDetails) {
        rawDetails.open = false;
        rawDetails.classList.remove("hidden");
      }
    }
  }

  async function openExecutionDetail(executionId, options = {}) {
    if (!executionId) return;
    showGlobalError("");
    if (!options.keepToast) {
      hideAllExecToasts();
    }

    const isSameExecution =
      Boolean(currentDetailExecution) &&
      currentDetailExecution.execution_id === executionId;
    if (!isSameExecution || !options.preserveFormInputs) {
      startRawDocDrafts = [{ source: "原始数据", content: "" }];
      resetGuideInteractiveDrafts(null);
      activeHighlightPositions = [];
      collapsedInstanceIds.clear();
      const probFilter = document.getElementById("exec-problem-filter");
      const aiStatusFilter = document.getElementById("exec-ai-status-filter");
      const aiCacheFilter = document.getElementById("exec-ai-cache-filter");
      if (probFilter) probFilter.value = "";
      if (aiStatusFilter) aiStatusFilter.value = "";
      if (aiCacheFilter) aiCacheFilter.value = "";
    }

    const [detailData, runtimeData] = await Promise.all([
      apiGet("/api/executions/detail?execution_id=" + encodeURIComponent(executionId)),
      apiGet("/api/executions/runtime?execution_id=" + encodeURIComponent(executionId)),
      loadAiModelInstances()
    ]);
    const exec =
      (detailData && detailData.execution) ||
      (runtimeData && runtimeData.execution) ||
      null;
    if (!exec) return;

    if (!exec.has_plan) {
      renderDetailView(exec, null, runtimeData);
      showDetailView();
      return;
    }

    const planData = await apiGet(
      "/api/executions/plan?execution_id=" + encodeURIComponent(executionId)
    );
    const freshExec =
      (runtimeData && runtimeData.execution) ||
      (planData && planData.execution) ||
      exec;
    renderDetailView(freshExec, planData, runtimeData);
    showDetailView();
  }

  // ==================== B7 作废执行确认弹窗（焦点循环 + 滚动复位 + 确认依据） ====================

  function getModalTabbableElements(dialogEl) {
    if (
      window.BatonTypeLibrary &&
      typeof window.BatonTypeLibrary.getModalTabbableElements === "function"
    ) {
      return window.BatonTypeLibrary.getModalTabbableElements(dialogEl);
    }
    if (!dialogEl) return [];
    const candidates = dialogEl.querySelectorAll(
      'a[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]'
    );
    return Array.from(candidates).filter((el) => {
      if (!el || el.matches(":disabled") || el.tabIndex < 0) return false;
      if (el.closest(".hidden")) return false;
      const closedDetails = el.closest("details:not([open])");
      if (closedDetails && closedDetails.querySelector(":scope > summary") !== el) return false;
      let cur = el;
      while (cur && cur !== document.body) {
        const st = window.getComputedStyle(cur);
        if (st.display === "none" || st.visibility === "hidden") return false;
        cur = cur.parentElement;
      }
      const rect = el.getBoundingClientRect();
      return rect.width > 0 && rect.height > 0;
    });
  }

  function getActiveVoidModalDialog() {
    const backdrop = document.getElementById("exec-void-modal");
    if (!backdrop || backdrop.classList.contains("hidden")) return null;
    if (backdrop.offsetWidth <= 0 || backdrop.offsetHeight <= 0) return null;
    return backdrop.querySelector(".modal");
  }

  function openVoidModalElement() {
    const backdrop = document.getElementById("exec-void-modal");
    if (!backdrop) return;
    backdrop.classList.remove("hidden");
    const scrollBody = document.getElementById("exec-void-modal-body");
    const dialogEl = backdrop.querySelector(".modal");
    if (scrollBody) scrollBody.scrollTop = 0;
    if (dialogEl) dialogEl.scrollTop = 0;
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

  function handleVoidModalKeydown(e) {
    if (e.key !== "Tab") return;
    const dialogEl = getActiveVoidModalDialog();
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

  async function openVoidModalForExecution(executionId, triggerSource) {
    if (!executionId) return;
    showGlobalError("");
    setBoxAlert("exec-void-error", "");

    const detailData = await apiGet(
      "/api/executions/detail?execution_id=" + encodeURIComponent(executionId)
    );
    const fresh = detailData && detailData.execution ? detailData.execution : null;
    if (!fresh) return;

    if (fresh.status === "已结束") {
      await loadExecutionList();
      if (triggerSource === "detail") {
        await openExecutionDetail(fresh.execution_id, { keepToast: true });
        showExecToast("exec-detail-toast", `执行 ${fresh.execution_id} 已处于“已结束”状态，无需重复作废。`);
      } else {
        showExecToast("exec-main-toast", `执行 ${fresh.execution_id} 已处于“已结束”状态，无需重复作废。`);
      }
      return;
    }

    pendingVoidContext = {
      execution_id: fresh.execution_id,
      triggerSource,
      expected_current: {
        stage: fresh.stage,
        entry_type: fresh.entry_type,
        status: fresh.status
      }
    };

    const cardEl = document.getElementById("exec-void-current-card");
    if (cardEl) {
      cardEl.innerHTML = `
        <h4 class="concept-section-title">即将作废的执行与确认依据（expected_current）</h4>
        <div class="exec-meta-grid">
          <div class="exec-meta-item">
            <span class="exec-meta-label">目标执行标识</span>
            <span class="exec-meta-val mono"><strong>${esc(fresh.execution_id)}</strong>（根实例: ${esc(fresh.root_instance_id)}）</span>
          </div>
          <div class="exec-meta-item">
            <span class="exec-meta-label">环节标识（stage）</span>
            <span class="exec-meta-val mono">${esc(fresh.stage)}</span>
          </div>
          <div class="exec-meta-item">
            <span class="exec-meta-label">入口类型版本（entry_type）</span>
            <span class="exec-meta-val"><code class="mono">${esc(fresh.entry_type)}</code> · ${esc(fresh.entry_type_name)}</span>
          </div>
          <div class="exec-meta-item">
            <span class="exec-meta-label">当前状态（status）</span>
            <span class="exec-meta-val">${execStatusBadgeHtml(fresh.status)}</span>
          </div>
        </div>
      `;
    }

    const supInput = document.getElementById("exec-void-superseded-by");
    if (supInput) {
      supInput.value = "";
    }
    renderOtherIdsDatalist(fresh.execution_id);
    openVoidModalElement();
  }

  async function confirmVoidExecution() {
    if (!pendingVoidContext) return;
    setBoxAlert("exec-void-error", "");

    const supInput = document.getElementById("exec-void-superseded-by");
    const supVal = supInput ? supInput.value.trim() : "";

    const payload = {
      execution_id: pendingVoidContext.execution_id,
      expected_current: {
        stage: pendingVoidContext.expected_current.stage,
        entry_type: pendingVoidContext.expected_current.entry_type,
        status: pendingVoidContext.expected_current.status
      }
    };
    if (supVal.length > 0) {
      payload.superseded_by = supVal;
    }

    try {
      const res = await apiPost("/api/executions/void", payload);
      const voided = res && res.execution ? res.execution : null;
      const triggerSource = pendingVoidContext.triggerSource;
      const targetId = (voided && voided.execution_id) || pendingVoidContext.execution_id;
      const supersededBy = voided && voided.superseded_by ? voided.superseded_by : null;

      pendingVoidContext = null;
      const backdrop = document.getElementById("exec-void-modal");
      if (backdrop) backdrop.classList.add("hidden");

      const toastMsg = supersededBy
        ? `已将执行 ${targetId} 作废（由 ${supersededBy} 取代）。`
        : `已将执行 ${targetId} 作废。`;

      await loadExecutionList();
      if (triggerSource === "detail" || (currentView === "detail" && currentDetailExecution && currentDetailExecution.execution_id === targetId)) {
        await openExecutionDetail(targetId, { keepToast: true });
        showExecToast("exec-detail-toast", toastMsg);
      } else {
        showExecToast("exec-main-toast", toastMsg);
      }
    } catch (err) {
      setBoxAlert("exec-void-error", err.message);
    }
  }

  // ==================== 跨页签跳转与公共入口 ====================

  function jumpToTypeLibraryDetail(targetType) {
    if (!targetType) return;
    const doNavigate = () => {
      if (
        window.BatonTypeLibrary &&
        typeof window.BatonTypeLibrary.navigateToTypeDetail === "function"
      ) {
        window.BatonTypeLibrary.navigateToTypeDetail({ name: targetType }).catch((err) =>
          showGlobalError("跳转类型详情失败：" + err.message)
        );
      }
    };
    if (window.BatonApp && typeof window.BatonApp.requestSwitchTab === "function") {
      window.BatonApp.requestSwitchTab("concepts", "types", doNavigate);
    }
  }

  async function openPreviewForType(versionedType) {
    if (!versionedType) return;
    hideAllExecToasts();
    showMainView();
    const entryInput = document.getElementById("exec-entry-input");
    if (entryInput) {
      entryInput.value = versionedType;
    }
    syncPreviewAndPrepareControls();
    await refresh();
    await runPreview(versionedType);
  }

  async function refresh() {
    if (inFlightRefresh) {
      return inFlightRefresh;
    }
    inFlightRefresh = (async () => {
      try {
        await Promise.all([loadCandidateTypes(), loadExecutionList()]);
        if (
          currentView === "detail" &&
          currentDetailExecution &&
          currentDetailExecution.execution_id
        ) {
          await openExecutionDetail(currentDetailExecution.execution_id, { keepToast: true });
        }
      } finally {
        inFlightRefresh = null;
      }
    })();
    return inFlightRefresh;
  }

  function activate() {
    showGlobalError("");
    hideAllExecToasts();
    refresh().catch((err) => showGlobalError("加载执行页面数据失败：" + err.message));
  }

  // ==================== 事件绑定 ====================

  function bindEvents() {
    document.addEventListener("keydown", handleVoidModalKeydown);

    const entrySelect = document.getElementById("exec-entry-select");
    const entryInput = document.getElementById("exec-entry-input");
    const previewBtn = document.getElementById("btn-exec-preview");
    const clearBtn = document.getElementById("btn-exec-clear-preview");
    const stageInput = document.getElementById("exec-stage-input");
    const prepareBtn = document.getElementById("btn-exec-prepare");

    if (entrySelect) {
      entrySelect.addEventListener("change", () => {
        if (entryInput) {
          entryInput.value = entrySelect.value || "";
        }
        syncPreviewAndPrepareControls();
      });
    }
    if (entryInput) {
      entryInput.addEventListener("input", () => {
        syncPreviewAndPrepareControls();
      });
      entryInput.addEventListener("keydown", (e) => {
        if (e.key === "Enter") {
          e.preventDefault();
          if (entryInput.value.trim().length > 0) {
            runPreview();
          }
        }
      });
    }
    if (previewBtn) {
      previewBtn.addEventListener("click", () => {
        runPreview();
      });
    }
    if (clearBtn) {
      clearBtn.addEventListener("click", () => {
        clearPreviewState();
      });
    }
    if (stageInput) {
      stageInput.addEventListener("input", () => {
        syncPreviewAndPrepareControls();
      });
      stageInput.addEventListener("keydown", (e) => {
        if (e.key === "Enter") {
          e.preventDefault();
          if (prepareBtn && !prepareBtn.disabled) {
            runPrepareExecution();
          }
        }
      });
    }
    if (prepareBtn) {
      prepareBtn.addEventListener("click", () => {
        runPrepareExecution();
      });
    }

    const filterStatus = document.getElementById("exec-filter-status");
    const filterKeyword = document.getElementById("exec-filter-keyword");
    const filterReset = document.getElementById("btn-exec-filter-reset");
    const refreshListBtn = document.getElementById("btn-exec-refresh-list");
    const listTbody = document.getElementById("exec-list-tbody");

    if (filterStatus) {
      filterStatus.addEventListener("change", () => {
        loadExecutionList().catch((err) => showGlobalError("筛选执行列表失败：" + err.message));
      });
    }
    if (filterKeyword) {
      filterKeyword.addEventListener("input", () => {
        renderExecutionList();
      });
    }
    if (filterReset) {
      filterReset.addEventListener("click", () => {
        const hadStatus = filterStatus && filterStatus.value !== "";
        if (filterStatus) filterStatus.value = "";
        if (filterKeyword) filterKeyword.value = "";
        if (hadStatus) {
          loadExecutionList().catch((err) => showGlobalError("重置执行列表失败：" + err.message));
        } else {
          renderExecutionList();
        }
      });
    }
    if (refreshListBtn) {
      refreshListBtn.addEventListener("click", () => {
        hideAllExecToasts();
        refresh().catch((err) => showGlobalError("刷新执行列表失败：" + err.message));
      });
    }
    if (listTbody) {
      listTbody.addEventListener("click", (e) => {
        const jumpTypeBtn = e.target.closest("button[data-exec-jump-type]");
        if (jumpTypeBtn) {
          e.preventDefault();
          e.stopPropagation();
          jumpToTypeLibraryDetail(jumpTypeBtn.getAttribute("data-exec-jump-type"));
          return;
        }
        const voidBtn = e.target.closest("button[data-action='void-exec-row']");
        if (voidBtn) {
          e.stopPropagation();
          const execId = voidBtn.getAttribute("data-exec-id");
          openVoidModalForExecution(execId, "list").catch((err) =>
            showGlobalError("加载执行当前状态失败：" + err.message)
          );
          return;
        }
        const openBtn = e.target.closest(
          "button[data-action='open-exec-btn'], button[data-action='open-superseded-exec']"
        );
        if (openBtn) {
          e.stopPropagation();
          const execId = openBtn.getAttribute("data-exec-id");
          openExecutionDetail(execId).catch((err) =>
            showGlobalError("加载执行计划详情失败：" + err.message)
          );
          return;
        }
        const row = e.target.closest("tr[data-action='open-exec-row']");
        if (!row) return;
        const execId = row.getAttribute("data-exec-id");
        openExecutionDetail(execId).catch((err) =>
          showGlobalError("加载执行计划详情失败：" + err.message)
        );
      });
    }

    const backBtn = document.getElementById("btn-exec-back");
    const detailRefreshBtn = document.getElementById("btn-exec-detail-refresh");
    const repreviewBtn = document.getElementById("btn-exec-repreview-entry");
    const detailVoidBtn = document.getElementById("btn-exec-detail-void");

    if (backBtn) {
      backBtn.addEventListener("click", () => {
        hideAllExecToasts();
        showMainView();
        loadExecutionList().catch((err) => showGlobalError("刷新执行列表失败：" + err.message));
      });
    }
    if (detailRefreshBtn) {
      detailRefreshBtn.addEventListener("click", () => {
        if (!currentDetailExecution || !currentDetailExecution.execution_id) return;
        hideAllExecToasts();
        setBoxAlert("exec-action-error", "");
        openExecutionDetail(currentDetailExecution.execution_id, {
          preserveFormInputs: true
        }).catch((err) => showGlobalError("刷新执行运行态失败：" + err.message));
      });
    }
    if (repreviewBtn) {
      repreviewBtn.addEventListener("click", () => {
        if (!currentDetailExecution || !currentDetailExecution.entry_type) return;
        openPreviewForType(currentDetailExecution.entry_type).catch((err) =>
          showGlobalError("重新预览执行计划失败：" + err.message)
        );
      });
    }
    if (detailVoidBtn) {
      detailVoidBtn.addEventListener("click", () => {
        if (!currentDetailExecution || !currentDetailExecution.execution_id) return;
        openVoidModalForExecution(currentDetailExecution.execution_id, "detail").catch((err) =>
          showGlobalError("加载执行当前状态失败：" + err.message)
        );
      });
    }

    const addRawDocBtn = document.getElementById("btn-exec-add-raw-doc");
    const rawDocsListEl = document.getElementById("exec-raw-docs-list");
    const startExecBtn = document.getElementById("btn-exec-start");
    const resumeExecBtn = document.getElementById("btn-exec-resume");
    const guideQuestionBtn = document.getElementById("btn-exec-guide-question");
    const guideOptionsBarEl = document.getElementById("exec-guide-options-bar");
    const guideAnswerTa = document.getElementById("exec-guide-answer-textarea");
    const submitAnswerBtn = document.getElementById("btn-exec-submit-answer");
    const missingProvByInput = document.getElementById("exec-missing-provided-by");
    const missingProvWhenInput = document.getElementById("exec-missing-provide-when");
    const submitMissingBtn = document.getElementById("btn-exec-submit-missing-temp");
    const confirmMissingCompleteBtn = document.getElementById("btn-exec-confirm-missing-complete");
    const confirmMissingAbandonBtn = document.getElementById("btn-exec-confirm-missing-abandon");
    const clearHighlightBtn = document.getElementById("btn-exec-clear-highlight");
    const expandAllTreeBtn = document.getElementById("btn-exec-tree-expand-all");
    const collapseAllTreeBtn = document.getElementById("btn-exec-tree-collapse-all");
    const problemFilterEl = document.getElementById("exec-problem-filter");
    const aiStatusFilterEl = document.getElementById("exec-ai-status-filter");
    const aiCacheFilterEl = document.getElementById("exec-ai-cache-filter");

    if (addRawDocBtn) {
      addRawDocBtn.addEventListener("click", () => {
        startRawDocDrafts.push({ source: "原始数据", content: "" });
        renderStartRawDocsList();
      });
    }
    if (rawDocsListEl) {
      rawDocsListEl.addEventListener("input", (e) => {
        const ta = e.target.closest("textarea.exec-raw-doc-textarea");
        if (!ta) return;
        const idx = Number(ta.getAttribute("data-doc-idx"));
        if (!Number.isInteger(idx) || idx < 0 || idx >= startRawDocDrafts.length) return;
        startRawDocDrafts[idx].content = ta.value;
        const cpBadge = rawDocsListEl.querySelector(`[data-doc-cp-count="${idx}"]`);
        if (cpBadge) {
          cpBadge.textContent = `Unicode 码点：${Array.from(ta.value).length} 字符`;
        }
        syncStartControlsState();
      });
      rawDocsListEl.addEventListener("change", (e) => {
        const sel = e.target.closest("select.exec-raw-doc-source");
        if (!sel) return;
        const idx = Number(sel.getAttribute("data-doc-idx"));
        if (!Number.isInteger(idx) || idx < 0 || idx >= startRawDocDrafts.length) return;
        startRawDocDrafts[idx].source = sel.value === "用户补充" ? "用户补充" : "原始数据";
      });
      rawDocsListEl.addEventListener("click", (e) => {
        const rmBtn = e.target.closest("button[data-action='remove-raw-doc']");
        if (!rmBtn) return;
        const idx = Number(rmBtn.getAttribute("data-doc-idx"));
        if (!Number.isInteger(idx) || idx < 0 || idx >= startRawDocDrafts.length) return;
        if (startRawDocDrafts.length <= 1) return;
        startRawDocDrafts.splice(idx, 1);
        renderStartRawDocsList();
      });
    }
    if (startExecBtn) {
      startExecBtn.addEventListener("click", () => {
        runStartExecution();
      });
    }
    if (resumeExecBtn) {
      resumeExecBtn.addEventListener("click", () => {
        runResumeExecution();
      });
    }
    if (guideQuestionBtn) {
      guideQuestionBtn.addEventListener("click", () => {
        runGenerateGuideQuestion();
      });
    }
    if (guideOptionsBarEl) {
      guideOptionsBarEl.addEventListener("click", (e) => {
        const optBtn = e.target.closest("button.exec-guide-option-btn[data-option-fill]");
        if (!optBtn || optBtn.disabled) return;
        e.preventDefault();
        e.stopPropagation();
        const fillVal = optBtn.getAttribute("data-option-fill") || "";
        guideAnswerDraft = fillVal;
        if (guideAnswerTa) {
          guideAnswerTa.value = fillVal;
        }
        const cpEl = document.getElementById("exec-guide-answer-cp-count");
        if (cpEl) {
          cpEl.textContent = `Unicode 码点：${Array.from(fillVal).length} 字符`;
        }
        syncGuideControlsState();
      });
    }
    if (guideAnswerTa) {
      guideAnswerTa.addEventListener("input", () => {
        guideAnswerDraft = guideAnswerTa.value;
        const cpEl = document.getElementById("exec-guide-answer-cp-count");
        if (cpEl) {
          cpEl.textContent = `Unicode 码点：${Array.from(guideAnswerDraft).length} 字符`;
        }
        syncGuideControlsState();
      });
    }
    if (submitAnswerBtn) {
      submitAnswerBtn.addEventListener("click", () => {
        runSubmitGuideAnswer();
      });
    }
    if (missingProvByInput) {
      missingProvByInput.addEventListener("input", () => {
        missingProvidedByDraft = missingProvByInput.value;
        syncGuideControlsState();
      });
    }
    if (missingProvWhenInput) {
      missingProvWhenInput.addEventListener("input", () => {
        missingProvideWhenDraft = missingProvWhenInput.value;
        syncGuideControlsState();
      });
    }
    if (submitMissingBtn) {
      submitMissingBtn.addEventListener("click", () => {
        runSubmitMarkMissingTemp();
      });
    }
    if (confirmMissingCompleteBtn) {
      confirmMissingCompleteBtn.addEventListener("click", () => {
        runSubmitConfirmMissingTemp("确认完成");
      });
    }
    if (confirmMissingAbandonBtn) {
      confirmMissingAbandonBtn.addEventListener("click", () => {
        runSubmitConfirmMissingTemp("放弃");
      });
    }
    if (clearHighlightBtn) {
      clearHighlightBtn.addEventListener("click", () => {
        activateMaterialHighlight([], false);
      });
    }
    if (expandAllTreeBtn) {
      expandAllTreeBtn.addEventListener("click", () => {
        collapsedInstanceIds.clear();
        renderInstancesBox(currentDetailRuntime);
        syncActiveMaterialChipClasses();
      });
    }
    if (collapseAllTreeBtn) {
      collapseAllTreeBtn.addEventListener("click", () => {
        const insts = Array.isArray(currentDetailRuntime && currentDetailRuntime.instances)
          ? currentDetailRuntime.instances
          : [];
        for (const inst of insts) {
          if (!inst.voided) {
            collapsedInstanceIds.add(inst.instance_id);
          }
        }
        renderInstancesBox(currentDetailRuntime);
        syncActiveMaterialChipClasses();
      });
    }
    if (problemFilterEl) {
      problemFilterEl.addEventListener("change", () => {
        renderProblemsBox(currentDetailRuntime);
        syncActiveMaterialChipClasses();
      });
    }
    if (aiStatusFilterEl) {
      aiStatusFilterEl.addEventListener("change", () => {
        renderAiLogsBox(currentDetailRuntime);
      });
    }
    if (aiCacheFilterEl) {
      aiCacheFilterEl.addEventListener("change", () => {
        renderAiLogsBox(currentDetailRuntime);
      });
    }

    const tabExecPane = document.getElementById("tab-executions");
    if (tabExecPane) {
      tabExecPane.addEventListener("click", (e) => {
        const jumpTypeBtn = e.target.closest("button[data-exec-jump-type]");
        if (jumpTypeBtn) {
          e.preventDefault();
          e.stopPropagation();
          jumpToTypeLibraryDetail(jumpTypeBtn.getAttribute("data-exec-jump-type"));
          return;
        }
        const supBtn = e.target.closest("button[data-action='open-superseded-exec']");
        if (supBtn) {
          e.preventDefault();
          const supId = supBtn.getAttribute("data-exec-id");
          openExecutionDetail(supId).catch((err) =>
            showGlobalError("加载取代执行详情失败：" + err.message)
          );
          return;
        }
        const matChip = e.target.closest("button.exec-pos-chip[data-material-pos]");
        if (matChip) {
          e.preventDefault();
          e.stopPropagation();
          const pos = matChip.getAttribute("data-material-pos");
          if (pos) {
            activateMaterialHighlight([pos], true);
          }
          return;
        }
        const toggleInstBtn = e.target.closest("button[data-action='toggle-inst-node']");
        if (toggleInstBtn) {
          e.preventDefault();
          e.stopPropagation();
          const instId = toggleInstBtn.getAttribute("data-instance-id");
          if (instId) {
            if (collapsedInstanceIds.has(instId)) {
              collapsedInstanceIds.delete(instId);
            } else {
              collapsedInstanceIds.add(instId);
            }
            renderInstancesBox(currentDetailRuntime);
            syncActiveMaterialChipClasses();
          }
          return;
        }
        const jumpProblemBtn = e.target.closest("button[data-jump-problem]");
        if (jumpProblemBtn) {
          e.preventDefault();
          e.stopPropagation();
          jumpToProblemById(jumpProblemBtn.getAttribute("data-jump-problem"));
          return;
        }
        const jumpRefBtn = e.target.closest("button[data-jump-ref-target]");
        if (jumpRefBtn) {
          e.preventDefault();
          e.stopPropagation();
          const refId = jumpRefBtn.getAttribute("data-jump-ref-target");
          const refPos = jumpRefBtn.getAttribute("data-jump-instance-pos");
          if (refId) {
            jumpToInstanceById(refId, null, null);
          } else if (refPos) {
            jumpToInstanceByPosition(refPos);
          }
          return;
        }
        const jumpInstIdBtn = e.target.closest("button[data-jump-instance-id]");
        if (jumpInstIdBtn) {
          e.preventDefault();
          e.stopPropagation();
          jumpToInstanceById(jumpInstIdBtn.getAttribute("data-jump-instance-id"), null, null);
          return;
        }
        const jumpInstPosBtn = e.target.closest("button[data-jump-instance-pos]");
        if (jumpInstPosBtn) {
          e.preventDefault();
          e.stopPropagation();
          jumpToInstanceByPosition(jumpInstPosBtn.getAttribute("data-jump-instance-pos"));
        }
      });
    }

    const confirmVoidBtn = document.getElementById("btn-exec-confirm-void");
    if (confirmVoidBtn) {
      confirmVoidBtn.addEventListener("click", () => {
        confirmVoidExecution();
      });
    }

    document.querySelectorAll("#exec-void-modal [data-close='exec-void-modal']").forEach((btn) => {
      btn.addEventListener("click", () => {
        pendingVoidContext = null;
        setBoxAlert("exec-void-error", "");
      });
    });
  }

  bindEvents();

  window.BatonExecutions = {
    activate,
    refresh,
    openPreviewForType,
    openExecutionDetail,
    buildExecutionPlanViewHtml,
    computeActiveAwaitingGuideQueue
  };
})();
