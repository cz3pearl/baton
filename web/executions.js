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
  let pendingVoidContext = null;
  let inFlightRefresh = null;

  function hasOwn(obj, key) {
    return Boolean(obj) && Object.prototype.hasOwnProperty.call(obj, key);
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

  // ==================== B4–B6 单条执行详情与原样计划快照 ====================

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

  function renderDetailView(exec, planSnapshot) {
    currentDetailExecution = exec;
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

    const metaItems = [
      `<div class="exec-meta-item"><span class="exec-meta-label">执行标识（execution_id）</span><span class="exec-meta-val mono">${esc(exec.execution_id)}</span></div>`,
      `<div class="exec-meta-item"><span class="exec-meta-label">根实例标识与规范位置</span><span class="exec-meta-val"><code class="mono">${esc(exec.root_instance_id)}</code> <span class="muted-note mono">（inst/${esc(exec.stage)}[${esc(exec.root_instance_id)}]）</span></span></div>`,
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
    const detailData = await apiGet(
      "/api/executions/detail?execution_id=" + encodeURIComponent(executionId)
    );
    const exec = detailData && detailData.execution ? detailData.execution : null;
    if (!exec) return;

    if (!exec.has_plan) {
      renderDetailView(exec, null);
      showDetailView();
      return;
    }

    const planData = await apiGet(
      "/api/executions/plan?execution_id=" + encodeURIComponent(executionId)
    );
    const freshExec = (planData && planData.execution) || exec;
    renderDetailView(freshExec, planData);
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
    const repreviewBtn = document.getElementById("btn-exec-repreview-entry");
    const detailVoidBtn = document.getElementById("btn-exec-detail-void");

    if (backBtn) {
      backBtn.addEventListener("click", () => {
        hideAllExecToasts();
        showMainView();
        loadExecutionList().catch((err) => showGlobalError("刷新执行列表失败：" + err.message));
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
    buildExecutionPlanViewHtml
  };
})();
