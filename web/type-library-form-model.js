(function (root, factory) {
  if (typeof module === "object" && module.exports) {
    module.exports = factory();
  } else {
    root.BatonTypeFormModel = factory();
  }
})(typeof globalThis !== "undefined" ? globalThis : window, function () {
  "use strict";

  const ALLOWED_ENTRY_KEYS = new Set([
    "identifier",
    "name",
    "description",
    "params",
    "sentence",
    "fields",
    "type_checks"
  ]);
  const ALLOWED_PARAM_KEYS = new Set(["identifier", "name", "quantity", "type"]);
  const ALLOWED_FIELD_KEYS = new Set([
    "identifier",
    "name",
    "quantity",
    "list_spec",
    "type",
    "ref_target",
    "arguments",
    "description",
    "field_checks"
  ]);
  const ALLOWED_LIST_SPEC_KEYS = new Set(["min_items", "max_items"]);
  const ALLOWED_ARG_KEYS = new Set(["param", "value"]);
  const ALLOWED_CHECK_KEYS = new Set(["scope", "form", "content"]);

  function isPlainObject(v) {
    return v !== null && typeof v === "object" && !Array.isArray(v);
  }

  function isJsonSafeInt(v) {
    return typeof v === "number" && Number.isInteger(v) && !Object.is(v, -0);
  }

  /**
   * 检查输入 JSON 对象是否满足 baton-types/2 设计包类型条目的无损表单结构契约。
   * 仅检查结构、未知键与条件键互斥关系（确保转入表单不会静默丢弃未知键或冲突条件键）；
   * 具体标识符词法、类型是否存在、表达式语义一律留给服务端权威检查。
   */
  function analyzeCompatibility(entry) {
    const reasons = [];
    if (!isPlainObject(entry)) {
      return { compatible: false, reasons: ["条目顶层不是 JSON 对象"] };
    }

    for (const k of Object.keys(entry)) {
      if (!ALLOWED_ENTRY_KEYS.has(k)) {
        reasons.push(`条目顶层含有未知键: ${k}`);
      }
    }
    if (typeof entry.identifier !== "string") {
      reasons.push("identifier 必须是字符串");
    }
    if (typeof entry.name !== "string") {
      reasons.push("name 必须是字符串");
    }
    if ("description" in entry) {
      if (typeof entry.description !== "string" || entry.description === "") {
        reasons.push("description 存在时必须是非空字符串");
      }
    }
    if (typeof entry.sentence !== "string") {
      reasons.push("sentence 必须是字符串");
    }

    if ("params" in entry) {
      if (!Array.isArray(entry.params) || entry.params.length === 0) {
        reasons.push("params 存在时必须是非空数组");
      } else {
        entry.params.forEach((p, idx) => {
          if (!isPlainObject(p)) {
            reasons.push(`params[${idx}] 不是对象`);
            return;
          }
          for (const k of Object.keys(p)) {
            if (!ALLOWED_PARAM_KEYS.has(k)) {
              reasons.push(`params[${idx}] 含有未知键: ${k}`);
            }
          }
          for (const req of ["identifier", "name", "quantity", "type"]) {
            if (typeof p[req] !== "string") {
              reasons.push(`params[${idx}].${req} 必须是字符串`);
            }
          }
        });
      }
    }

    if (!Array.isArray(entry.fields) || entry.fields.length === 0) {
      reasons.push("fields 必须是非空数组");
    } else {
      entry.fields.forEach((f, idx) => {
        if (!isPlainObject(f)) {
          reasons.push(`fields[${idx}] 不是对象`);
          return;
        }
        for (const k of Object.keys(f)) {
          if (!ALLOWED_FIELD_KEYS.has(k)) {
            reasons.push(`fields[${idx}] 含有未知键: ${k}`);
          }
        }
        for (const req of ["identifier", "name", "quantity"]) {
          if (typeof f[req] !== "string") {
            reasons.push(`fields[${idx}].${req} 必须是字符串`);
          }
        }
        const isList = f.quantity === "列表";
        const hasListSpec = "list_spec" in f;
        if (isList !== hasListSpec) {
          reasons.push(`fields[${idx}] 的 quantity 与 list_spec 出现条件冲突`);
        }
        if (hasListSpec) {
          const ls = f.list_spec;
          if (!isPlainObject(ls)) {
            reasons.push(`fields[${idx}].list_spec 不是对象`);
          } else {
            for (const k of Object.keys(ls)) {
              if (!ALLOWED_LIST_SPEC_KEYS.has(k)) {
                reasons.push(`fields[${idx}].list_spec 含有未知键: ${k}`);
              }
            }
            if (!isJsonSafeInt(ls.min_items)) {
              reasons.push(`fields[${idx}].list_spec.min_items 必须是整数`);
            }
            if ("max_items" in ls && !isJsonSafeInt(ls.max_items)) {
              reasons.push(`fields[${idx}].list_spec.max_items 存在时必须是整数`);
            }
          }
        }
        const hasType = "type" in f;
        const hasRef = "ref_target" in f;
        if (hasType === hasRef) {
          reasons.push(`fields[${idx}] 必须且只能包含 type 与 ref_target 之一`);
        }
        if (hasType && typeof f.type !== "string") {
          reasons.push(`fields[${idx}].type 必须是字符串`);
        }
        if (hasRef && typeof f.ref_target !== "string") {
          reasons.push(`fields[${idx}].ref_target 必须是字符串`);
        }
        if ("description" in f) {
          if (typeof f.description !== "string" || f.description === "") {
            reasons.push(`fields[${idx}].description 存在时必须是非空字符串`);
          }
        }
        if ("arguments" in f) {
          if (!Array.isArray(f.arguments) || f.arguments.length === 0) {
            reasons.push(`fields[${idx}].arguments 存在时必须是非空数组`);
          } else {
            f.arguments.forEach((a, aIdx) => {
              if (!isPlainObject(a)) {
                reasons.push(`fields[${idx}].arguments[${aIdx}] 不是对象`);
                return;
              }
              for (const k of Object.keys(a)) {
                if (!ALLOWED_ARG_KEYS.has(k)) {
                  reasons.push(`fields[${idx}].arguments[${aIdx}] 含有未知键: ${k}`);
                }
              }
              if (typeof a.param !== "string" || typeof a.value !== "string") {
                reasons.push(`fields[${idx}].arguments[${aIdx}] 的 param/value 必须是字符串`);
              }
            });
          }
        }
        if ("field_checks" in f) {
          if (!Array.isArray(f.field_checks) || f.field_checks.length === 0) {
            reasons.push(`fields[${idx}].field_checks 存在时必须是非空数组`);
          } else {
            validateChecksArray(f.field_checks, `fields[${idx}].field_checks`, reasons);
          }
        }
      });
    }

    if ("type_checks" in entry) {
      if (!Array.isArray(entry.type_checks) || entry.type_checks.length === 0) {
        reasons.push("type_checks 存在时必须是非空数组");
      } else {
        validateChecksArray(entry.type_checks, "type_checks", reasons);
      }
    }

    return {
      compatible: reasons.length === 0,
      reasons
    };
  }

  function validateChecksArray(arr, pathPrefix, reasons) {
    arr.forEach((c, cIdx) => {
      if (!isPlainObject(c)) {
        reasons.push(`${pathPrefix}[${cIdx}] 不是对象`);
        return;
      }
      for (const k of Object.keys(c)) {
        if (!ALLOWED_CHECK_KEYS.has(k)) {
          reasons.push(`${pathPrefix}[${cIdx}] 含有未知键: ${k}`);
        }
      }
      for (const req of ["scope", "form", "content"]) {
        if (typeof c[req] !== "string") {
          reasons.push(`${pathPrefix}[${cIdx}].${req} 必须是字符串`);
        }
      }
    });
  }

  function createBlankParamState() {
    return {
      identifier: "",
      name: "",
      quantity: "必填",
      type: "def/core/text"
    };
  }

  function createBlankArgumentState() {
    return {
      param: "",
      value: ""
    };
  }

  function createBlankCheckState(defaultScope) {
    return {
      scope: defaultScope || "本身",
      form: "表达式",
      content: ""
    };
  }

  function createBlankFieldState() {
    return {
      identifier: "",
      name: "",
      quantity: "必填",
      listSpec: {
        minItemsText: "1",
        maxItemsText: ""
      },
      valueMode: "type",
      type: "def/core/text",
      refTarget: "",
      arguments: [],
      description: "",
      fieldChecks: []
    };
  }

  function createBlankFormState() {
    return {
      identifier: "",
      name: "",
      description: "",
      params: [],
      sentence: "",
      fields: [createBlankFieldState()],
      typeChecks: []
    };
  }

  /**
   * 规范类型条目 JSON -> 结构化表单状态（无损，不执行任何 .trim() 或枚举静默篡改）。
   */
  function entryToFormState(entry) {
    const compat = analyzeCompatibility(entry);
    if (!compat.compatible) {
      throw new Error("条目结构无法无损映射至表单：" + compat.reasons.join("；"));
    }

    const params = Array.isArray(entry.params)
      ? entry.params.map((p) => ({
          identifier: p.identifier,
          name: p.name,
          quantity: p.quantity,
          type: p.type
        }))
      : [];

    const fields = entry.fields.map((f) => {
      const hasRef = "ref_target" in f;
      const ls = f.list_spec;
      return {
        identifier: f.identifier,
        name: f.name,
        quantity: f.quantity,
        listSpec: {
          minItemsText: ls ? String(ls.min_items) : "1",
          maxItemsText: ls && "max_items" in ls ? String(ls.max_items) : ""
        },
        valueMode: hasRef ? "ref_target" : "type",
        type: hasRef ? "" : f.type,
        refTarget: hasRef ? f.ref_target : "",
        arguments: Array.isArray(f.arguments)
          ? f.arguments.map((a) => ({
              param: a.param,
              value: a.value
            }))
          : [],
        description: "description" in f ? f.description : "",
        fieldChecks: Array.isArray(f.field_checks)
          ? f.field_checks.map((fc) => ({
              scope: fc.scope,
              form: fc.form,
              content: fc.content
            }))
          : []
      };
    });

    const typeChecks = Array.isArray(entry.type_checks)
      ? entry.type_checks.map((tc) => ({
          scope: tc.scope,
          form: tc.form,
          content: tc.content
        }))
      : [];

    return {
      identifier: entry.identifier,
      name: entry.name,
      description: "description" in entry ? entry.description : "",
      params,
      sentence: entry.sentence,
      fields,
      typeChecks
    };
  }

  /**
   * 表单整数输入解析：
   * - 标准十进制整数（无前导零、无 "-0"，且在 JS 安全整数范围内）转为 Number；
   * - 其他非空输入（如 "01"、"-0"、"1.5"、"abc" 或超大整数）原样保留字符串，交由服务端报 FORMAT_VALUE_INVALID。
   */
  function parseFormIntOrRaw(text) {
    if (/^(0|[1-9][0-9]*)$/.test(text) || /^-[1-9][0-9]*$/.test(text)) {
      const num = Number(text);
      if (Number.isSafeInteger(num)) {
        return num;
      }
    }
    return text;
  }

  /**
   * 结构化表单状态 -> 条目 JSON 对象（键序严格按附录 A 排列）。
   */
  function formStateToEntry(state) {
    const out = {};
    out.identifier = String(state.identifier ?? "");
    out.name = String(state.name ?? "");
    if (state.description !== undefined && state.description !== null && state.description !== "") {
      out.description = String(state.description);
    }

    if (Array.isArray(state.params) && state.params.length > 0) {
      out.params = state.params.map((p) => ({
        identifier: String(p.identifier ?? ""),
        name: String(p.name ?? ""),
        quantity: String(p.quantity ?? ""),
        type: String(p.type ?? "")
      }));
    }

    out.sentence = String(state.sentence ?? "");

    const rawFields = Array.isArray(state.fields) ? state.fields : [];
    out.fields = rawFields.map((f) => {
      const fo = {};
      fo.identifier = String(f.identifier ?? "");
      fo.name = String(f.name ?? "");
      fo.quantity = String(f.quantity ?? "");

      if (fo.quantity === "列表") {
        const ls = {};
        const minText = String((f.listSpec && f.listSpec.minItemsText) ?? "");
        const maxText = String((f.listSpec && f.listSpec.maxItemsText) ?? "");
        if (minText !== "") {
          ls.min_items = parseFormIntOrRaw(minText);
        }
        if (maxText !== "") {
          ls.max_items = parseFormIntOrRaw(maxText);
        }
        fo.list_spec = ls;
      }

      if (f.valueMode === "ref_target") {
        fo.ref_target = String(f.refTarget ?? "");
      } else {
        fo.type = String(f.type ?? "");
      }

      if (Array.isArray(f.arguments) && f.arguments.length > 0) {
        fo.arguments = f.arguments.map((a) => ({
          param: String(a.param ?? ""),
          value: String(a.value ?? "")
        }));
      }

      if (f.description !== undefined && f.description !== null && f.description !== "") {
        fo.description = String(f.description);
      }

      if (Array.isArray(f.fieldChecks) && f.fieldChecks.length > 0) {
        fo.field_checks = f.fieldChecks.map((fc) => ({
          scope: String(fc.scope ?? ""),
          form: String(fc.form ?? ""),
          content: String(fc.content ?? "")
        }));
      }

      return fo;
    });

    if (Array.isArray(state.typeChecks) && state.typeChecks.length > 0) {
      out.type_checks = state.typeChecks.map((tc) => ({
        scope: String(tc.scope ?? ""),
        form: String(tc.form ?? ""),
        content: String(tc.content ?? "")
      }));
    }

    return out;
  }

  /**
   * 严格比较两个 JSON 值是否相等（对象不计键序、数组比较顺序、布尔与数字不相等、缺键与 null 不相等）。
   */
  function jsonEqualsStrict(a, b) {
    if (a === b) {
      return true;
    }
    if (a === null || b === null || typeof a !== typeof b) {
      return false;
    }
    if (Array.isArray(a) || Array.isArray(b)) {
      if (!Array.isArray(a) || !Array.isArray(b) || a.length !== b.length) {
        return false;
      }
      for (let i = 0; i < a.length; i++) {
        if (!jsonEqualsStrict(a[i], b[i])) {
          return false;
        }
      }
      return true;
    }
    if (typeof a === "object") {
      const keysA = Object.keys(a);
      const keysB = Object.keys(b);
      if (keysA.length !== keysB.length) {
        return false;
      }
      for (const k of keysA) {
        if (!Object.prototype.hasOwnProperty.call(b, k)) {
          return false;
        }
        if (!jsonEqualsStrict(a[k], b[k])) {
          return false;
        }
      }
      return true;
    }
    return false;
  }

  /**
   * 计算两份规范文本的逐行差异（LCS），返回 [{kind: "same"|"del"|"add", oldLineNo, newLineNo, text}]。
   * oldText 为空串时表示新建草稿，newText 各行全部记为 "add"。
   */
  function computeLineDiff(oldText, newText) {
    const splitLines = (txt) => {
      if (!txt) return [];
      const normalized = String(txt).replace(/\r\n/g, "\n");
      const trimmedEnd = normalized.endsWith("\n") ? normalized.slice(0, -1) : normalized;
      return trimmedEnd === "" ? [] : trimmedEnd.split("\n");
    };

    const a = splitLines(oldText);
    const b = splitLines(newText);
    const m = a.length;
    const n = b.length;

    // 防御极端大文本：超过 600x600 行时退化为前后公共行 + 中间删除/新增块
    if (m * n > 360000) {
      let pre = 0;
      while (pre < m && pre < n && a[pre] === b[pre]) pre++;
      let suf = 0;
      while (suf < m - pre && suf < n - pre && a[m - 1 - suf] === b[n - 1 - suf]) suf++;
      const out = [];
      for (let i = 0; i < pre; i++) {
        out.push({ kind: "same", oldLineNo: i + 1, newLineNo: i + 1, text: a[i] });
      }
      for (let i = pre; i < m - suf; i++) {
        out.push({ kind: "del", oldLineNo: i + 1, newLineNo: null, text: a[i] });
      }
      for (let j = pre; j < n - suf; j++) {
        out.push({ kind: "add", oldLineNo: null, newLineNo: j + 1, text: b[j] });
      }
      for (let k = 0; k < suf; k++) {
        const oi = m - suf + k;
        const nj = n - suf + k;
        out.push({ kind: "same", oldLineNo: oi + 1, newLineNo: nj + 1, text: a[oi] });
      }
      return out;
    }

    const dp = Array.from({ length: m + 1 }, () => new Int32Array(n + 1));
    for (let i = m - 1; i >= 0; i--) {
      for (let j = n - 1; j >= 0; j--) {
        if (a[i] === b[j]) {
          dp[i][j] = dp[i + 1][j + 1] + 1;
        } else {
          dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
        }
      }
    }

    const result = [];
    let i = 0;
    let j = 0;
    while (i < m && j < n) {
      if (a[i] === b[j]) {
        result.push({ kind: "same", oldLineNo: i + 1, newLineNo: j + 1, text: a[i] });
        i++;
        j++;
      } else if (dp[i + 1][j] >= dp[i][j + 1]) {
        result.push({ kind: "del", oldLineNo: i + 1, newLineNo: null, text: a[i] });
        i++;
      } else {
        result.push({ kind: "add", oldLineNo: null, newLineNo: j + 1, text: b[j] });
        j++;
      }
    }
    while (i < m) {
      result.push({ kind: "del", oldLineNo: i + 1, newLineNo: null, text: a[i] });
      i++;
    }
    while (j < n) {
      result.push({ kind: "add", oldLineNo: null, newLineNo: j + 1, text: b[j] });
      j++;
    }
    return result;
  }

  return {
    analyzeCompatibility,
    createBlankParamState,
    createBlankArgumentState,
    createBlankCheckState,
    createBlankFieldState,
    createBlankFormState,
    entryToFormState,
    formStateToEntry,
    parseFormIntOrRaw,
    jsonEqualsStrict,
    computeLineDiff
  };
});
