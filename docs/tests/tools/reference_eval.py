#!/usr/bin/env python3
"""表达式四值求值的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》一、5，二、2–4（E1–E3），三、1–2，四、1（S11、S12、S16），五、3（D3），五、6，附录 A，
以及 DEC-20261220-01 与 docs/tests/README.md 第三节第 8 小节（三）（七）：
直接复用 reference_lex、reference_syntax.expression、reference_model、reference_check._condition_ok、
reference_db 与 reference_link，不平行重写词法、句法或静态 S12 推导，实现步骤 4.3 的无状态能力 eval.expression。
"""
from collections import OrderedDict
from decimal import Decimal
import re

import reference_check as C
import reference_db as DB
import reference_lex as L
import reference_link as RL
import reference_model as M
import reference_syntax as S

SIX_VALUE_BUILTINS = RL.SIX_VALUE_BUILTINS
LANGUAGE_RAW_TEXT_FIELDS = {
    ("def/core/composite_type_def", "sentence"),
    ("def/core/check", "content"),
    ("def/core/argument", "value"),
}

AND_RANK = {
    "不成立": 3,
    "因空不成立": 2,
    "不清楚": 1,
    "成立": 0,
}

OR_RANK = {
    "成立": 3,
    "不清楚": 2,
    "因空不成立": 1,
    "不成立": 0,
}


class _EvalErr(Exception):
    def __init__(self, code):
        super().__init__(code)
        self.code = code


# =====================================================================
# 公历 400 年全闰年周期（2000-01-01 .. 2399-12-31，共 146,097 日）无溢出序数算法
# =====================================================================

def _is_leap_year(y):
    return y % 4 == 0 and (y % 100 != 0 or y % 400 == 0)


def _days_in_month(y, m):
    if m == 2:
        return 29 if _is_leap_year(y) else 28
    if m in (4, 6, 9, 11):
        return 30
    return 31


def _to_ordinal(y, m, d):
    """64 位有符号整数无溢出公历序数日（Howard Hinnant days_from_civil 算法，支持任意正负年份）。"""
    y_adj = y - (1 if m <= 2 else 0)
    era = y_adj // 400
    yoe = y_adj - era * 400
    mp = m + (-3 if m > 2 else 9)
    doy = (153 * mp + 2) // 5 + d - 1
    doe = yoe * 365 + yoe // 4 - yoe // 100 + doy
    return era * 146097 + doe


def _build_400y_month_table():
    """预计算 2000..2399 共 4,800 个月的 (total_month, first_day_ordinal, days_in_month)，覆盖全部 146,097 日。"""
    months = []
    total_days = 0
    for y in range(2000, 2400):
        for m in range(1, 13):
            dim = _days_in_month(y, m)
            first_ord = _to_ordinal(y, m, 1)
            months.append((y * 12 + (m - 1), first_ord, dim))
            total_days += dim
    assert total_days == 146097, f"公历 400 年周期总天数应为 146097，实际为 {total_days}"
    return tuple(months)


_CYCLE_400Y_MONTHS = _build_400y_month_table()


def _compare_relative_time_order(op, left_text, right_text):
    """按规范一、5 与五、6 比较两个相对时间的先后（op 为 '不低于' 或 '不高于'）。"""
    lr = L._relative(left_text)
    rr = L._relative(right_text)
    if lr["event"] != rr["event"]:
        return "不清楚"

    l_sign = 1 if lr["direction"] == "后" else -1
    r_sign = 1 if rr["direction"] == "后" else -1
    l_unit, l_amt = lr["unit"], lr["amount"]
    r_unit, r_amt = rr["unit"], rr["amount"]

    if l_unit != "月" and r_unit != "月":
        l_days = l_sign * (l_amt * 7 if l_unit == "周" else l_amt)
        r_days = r_sign * (r_amt * 7 if r_unit == "周" else r_amt)
        ok = (l_days >= r_days) if op == "不低于" else (l_days <= r_days)
        return "成立" if ok else "不成立"

    l_day_off = None if l_unit == "月" else l_sign * (l_amt * 7 if l_unit == "周" else l_amt)
    r_day_off = None if r_unit == "月" else r_sign * (r_amt * 7 if r_unit == "周" else r_amt)
    l_m_off = l_sign * l_amt if l_unit == "月" else 0
    r_m_off = r_sign * r_amt if r_unit == "月" else 0

    saw_true = False
    saw_false = False
    is_ge = (op == "不低于")

    for tot_m, first_ord, dim in _CYCLE_400Y_MONTHS:
        if l_day_off is None:
            l_ty, l_tm0 = divmod(tot_m + l_m_off, 12)
            l_tm = l_tm0 + 1
            l_first = _to_ordinal(l_ty, l_tm, 1)
            l_max_d = _days_in_month(l_ty, l_tm)
        if r_day_off is None:
            r_ty, r_tm0 = divmod(tot_m + r_m_off, 12)
            r_tm = r_tm0 + 1
            r_first = _to_ordinal(r_ty, r_tm, 1)
            r_max_d = _days_in_month(r_ty, r_tm)

        for d in range(1, dim + 1):
            base_ord = first_ord + (d - 1)
            if l_day_off is not None:
                tl = base_ord + l_day_off
            else:
                tl = l_first + ((d - 1) if d <= l_max_d else (l_max_d - 1))
            if r_day_off is not None:
                tr = base_ord + r_day_off
            else:
                tr = r_first + ((d - 1) if d <= r_max_d else (r_max_d - 1))

            cond = (tl >= tr) if is_ge else (tl <= tr)
            if cond:
                saw_true = True
            else:
                saw_false = True
            if saw_true and saw_false:
                return "不清楚"

    return "成立" if saw_true else "不成立"


# =====================================================================
# 字面量与具体有序值比较辅助
# =====================================================================

def _plain_text_ok(val, quotes=False):
    try:
        M.text_ok(val, quotes=quotes)
        return True
    except M.Bad:
        return False


def _valid_dyn_type_identity(val):
    if not isinstance(val, str) or not val.startswith("dyn/"):
        return False
    dp = L.def_position(val)
    return "ok" in dp and "member" not in dp["ok"]


def _valid_value_literal(type_name, val, allow_quotes=False):
    if not isinstance(val, str):
        return False
    if type_name == "def/core/text":
        return _plain_text_ok(val, quotes=allow_quotes)
    if type_name in SIX_VALUE_BUILTINS:
        lit_kind = type_name.split("/")[-1]
        return "ok" in L.literal({"kind": lit_kind, "text": val})
    return False


def _tp_instant_pair(tp_text):
    tp = L._time_point(tp_text)
    return (tp["date"], tp.get("time", "00:00"))


def _compare_order_values(op, base_type, l_text, r_text, ordered_opts=None):
    """在已确认有序相容的前提下比较两个值（op 为 '不低于' 或 '不高于'），返回 '成立'|'不成立'|'不清楚'。"""
    if ordered_opts is not None:
        li = ordered_opts.index(l_text)
        ri = ordered_opts.index(r_text)
        ok = (li >= ri) if op == "不低于" else (li <= ri)
        return "成立" if ok else "不成立"
    if base_type == "def/core/number":
        ld = Decimal(l_text)
        rd = Decimal(r_text)
        ok = (ld >= rd) if op == "不低于" else (ld <= rd)
        return "成立" if ok else "不成立"
    if base_type == "def/core/time_point":
        lt = _tp_instant_pair(l_text)
        rt = _tp_instant_pair(r_text)
        ok = (lt >= rt) if op == "不低于" else (lt <= rt)
        return "成立" if ok else "不成立"
    if base_type == "def/core/relative_time":
        return _compare_relative_time_order(op, l_text, r_text)
    raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")


def _logic_not(v):
    if v == "成立":
        return "不成立"
    if v == "不成立":
        return "成立"
    return v


def _logic_and(vals):
    return max(vals, key=lambda v: AND_RANK[v])


def _logic_or(vals):
    return max(vals, key=lambda v: OR_RANK[v])


# =====================================================================
# 求值环境（第 2b 步绑定校验、第 2c 步路径 S11 与静态 S12、第 3 步四值求值）
# =====================================================================

class _EvalEnv:
    def __init__(self, raw_types, raw_dyn_types, raw_bindings, self_field):
        builtin_pkg = RL._load_builtin_pkg()
        self.builtin_value_names = {v["identifier"] for v in builtin_pkg["value_types"]}
        self.builtin_composites = {t["identifier"]: t for t in builtin_pkg["types"]}
        self.builtin_all_names = self.builtin_value_names | set(self.builtin_composites.keys())

        self.self_field = self_field
        self.finalized_map = {}          # (ident, ver) -> entry
        self.finalized_str_map = {}      # "ident@ver" -> entry
        self.dyn_types = {}              # "dyn/..." -> spec dict
        self.top_static_descs = {}       # binding_key -> static descriptor entry
        self.top_runtime_vals = {}       # binding_key -> runtime value object

        self._load_types(raw_types)
        self._load_dynamic_types_and_bindings(raw_dyn_types, raw_bindings)

    # ---------- 第 2b 步：(1) types 校验 ----------

    def _load_types(self, raw_types):
        parsed_entries = []
        for raw_t in raw_types:
            try:
                ve = DB.validate_finalized_entry(raw_t, require_upgrade_reason=False)
            except M.Bad:
                raise _EvalErr("EVAL_BINDING_INVALID")
            key = (ve["identifier"], ve["version"])
            if key in self.finalized_map:
                raise _EvalErr("EVAL_BINDING_INVALID")
            seen_member_ids = set()
            for p in ve.get("params", ()):
                if p["identifier"] in seen_member_ids:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                seen_member_ids.add(p["identifier"])
            for f in ve["fields"]:
                if f["identifier"] in seen_member_ids:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                seen_member_ids.add(f["identifier"])
            self.finalized_map[key] = ve
            self.finalized_str_map[f"{key[0]}@{key[1]}"] = ve
            parsed_entries.append(ve)

        fin_keys = set(self.finalized_map.keys())
        builtin_pkg = RL._load_builtin_pkg()
        helper = RL._FinalizedEntryChecker([], parsed_entries, builtin_pkg)
        for ve in parsed_entries:
            pure = {k: v for k, v in ve.items() if k not in DB.FINALIZED_META_KEYS}
            try:
                DB.check_entry_refs(pure, self.builtin_all_names, fin_keys, allow_unversioned_static=False)
            except M.Bad:
                raise _EvalErr("EVAL_BINDING_INVALID")
            for idx, f in enumerate(ve["fields"]):
                if "ref_target" in f:
                    if not helper.ref_ok(ve, f) or helper.element_type(ve, f) is None:
                        raise _EvalErr("EVAL_BINDING_INVALID")
                elif f["type"].startswith("{"):
                    if helper.dynamic_def_type(ve, idx, f["type"]) not in C.DEF_TYPES:
                        raise _EvalErr("EVAL_BINDING_INVALID")

    # ---------- 第 2b 步：(2) dynamic_types 与 bindings 联合校验 ----------

    def _validate_vtd_invariants(self, base, options, options_ordered, min_val, max_val):
        """核对附录 A def/core/value_type_def 的四条类型不变量。"""
        if base not in SIX_VALUE_BUILTINS:
            raise _EvalErr("EVAL_BINDING_INVALID")
        if not isinstance(options_ordered, bool):
            raise _EvalErr("EVAL_BINDING_INVALID")
        if not isinstance(options, list):
            raise _EvalErr("EVAL_BINDING_INVALID")
        for opt in options:
            if not _valid_value_literal(base, opt, allow_quotes=False):
                raise _EvalErr("EVAL_BINDING_INVALID")
        if min_val is not None and not _valid_value_literal(base, min_val, allow_quotes=False):
            raise _EvalErr("EVAL_BINDING_INVALID")
        if max_val is not None and not _valid_value_literal(base, max_val, allow_quotes=False):
            raise _EvalErr("EVAL_BINDING_INVALID")

        # 1. bounds_need_ordered_base
        if (min_val is not None or max_val is not None) and base not in C.ORDERED:
            raise _EvalErr("EVAL_BINDING_INVALID")
        # 2. ordered_base_keeps_order
        if base in C.ORDERED and options_ordered:
            raise _EvalErr("EVAL_BINDING_INVALID")
        # 3. {options_ordered} 等于 否 或 {options} 不为空（有序可选值不得重复以保持唯一先后序）
        if options_ordered and (len(options) == 0 or len(set(options)) != len(options)):
            raise _EvalErr("EVAL_BINDING_INVALID")
        # 4. {min_value} 为空 或 {max_value} 为空 或 {min_value} 不高于 {max_value}
        if min_val is not None and max_val is not None:
            if _compare_order_values("不高于", base, min_val, max_val, None) != "成立":
                raise _EvalErr("EVAL_BINDING_INVALID")

        spec = {
            "kind": "value_type",
            "base": base,
            "options": list(options),
            "options_ordered": options_ordered,
        }
        if min_val is not None:
            spec["min_value"] = min_val
        if max_val is not None:
            spec["max_value"] = max_val
        return spec

    def _check_dict_hygiene(self, d, allowed_empty_list_keys=()):
        if not isinstance(d, dict) or not d:
            raise _EvalErr("EVAL_BINDING_INVALID")
        for k, v in d.items():
            if v is None or v == {}:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if v == [] and k not in allowed_empty_list_keys:
                raise _EvalErr("EVAL_BINDING_INVALID")

    def _prescan_defined_types_in_binding(self, node, collected_names):
        """预扫描 bindings 中所有定义字段声明的 defined_type 名称集合，供第一轮类型引用存在性判断。"""
        if not isinstance(node, dict) or not node:
            raise _EvalErr("EVAL_BINDING_INVALID")
        for k, v in node.items():
            if v is None or v == {}:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if v == [] and k != "items":
                raise _EvalErr("EVAL_BINDING_INVALID")
        if node.get("type") in C.DEF_TYPES and "fields" in node:
            dt = node.get("defined_type")
            if not _valid_dyn_type_identity(dt):
                raise _EvalErr("EVAL_BINDING_INVALID")
            collected_names.add(dt)
        if "fields" in node:
            fdict = node["fields"]
            if not isinstance(fdict, dict) or not fdict:
                raise _EvalErr("EVAL_BINDING_INVALID")
            for sub in fdict.values():
                self._prescan_defined_types_in_binding(sub, collected_names)
        if "items" in node:
            items = node["items"]
            if not isinstance(items, list):
                raise _EvalErr("EVAL_BINDING_INVALID")
            for it in items:
                self._prescan_defined_types_in_binding(it, collected_names)
        if "target" in node:
            self._prescan_defined_types_in_binding(node["target"], collected_names)

    def _register_or_verify_dyn_spec(self, dyn_name, spec):
        if dyn_name in self.dyn_types:
            if self.dyn_types[dyn_name] != spec:
                raise _EvalErr("EVAL_BINDING_INVALID")
        else:
            self.dyn_types[dyn_name] = spec

    def _is_known_type_for_eval(self, type_str, known_dyn_names):
        if not isinstance(type_str, str):
            return False
        if type_str in self.builtin_all_names:
            return True
        if type_str in self.finalized_str_map:
            return True
        if type_str in known_dyn_names:
            return True
        return False

    def _parse_dyn_composite_fields_spec(self, raw_fields, known_dyn_names):
        if not isinstance(raw_fields, list) or not raw_fields:
            raise _EvalErr("EVAL_BINDING_INVALID")
        seen_fids = set()
        out_fields = []
        def_fids_so_far = {}
        for rf in raw_fields:
            self._check_dict_hygiene(rf)
            allowed = {"identifier", "quantity", "type", "ref_target"}
            if not set(rf.keys()) <= allowed:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if "identifier" not in rf or "quantity" not in rf:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if ("type" in rf) == ("ref_target" in rf):
                raise _EvalErr("EVAL_BINDING_INVALID")
            fid = rf["identifier"]
            if not isinstance(fid, str) or "error" in L.identifier(fid) or fid in seen_fids:
                raise _EvalErr("EVAL_BINDING_INVALID")
            fq = rf["quantity"]
            if not isinstance(fq, str) or fq not in M.QUANTITY:
                raise _EvalErr("EVAL_BINDING_INVALID")
            f_clean = {"identifier": fid, "quantity": fq}
            if "type" in rf:
                ft = rf["type"]
                if not isinstance(ft, str):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if ft in C.DEF_TYPES:
                    if fq != "必填":
                        raise _EvalErr("EVAL_BINDING_INVALID")
                    def_fids_so_far[fid] = ft
                elif ft in {"def/core/type_ref"} | C.COMPONENTS:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                elif ft.startswith("{"):
                    tr = L.type_ref(ft)
                    if "error" in tr or tr["ok"]["kind"] != "dynamic":
                        raise _EvalErr("EVAL_BINDING_INVALID")
                    dpath = tr["ok"]["path"]
                    if len(dpath) == 1 and dpath[0] not in def_fids_so_far:
                        raise _EvalErr("EVAL_BINDING_INVALID")
                elif not self._is_known_type_for_eval(ft, known_dyn_names):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                f_clean["type"] = ft
            else:
                rt = rf["ref_target"]
                if not isinstance(rt, str) or not re.fullmatch(rf"\$?{L.IDENT}", rt):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if not rt.startswith("$"):
                    prev = next((x for x in out_fields if x["identifier"] == rt), None)
                    if prev is None or prev["quantity"] != "列表":
                        raise _EvalErr("EVAL_BINDING_INVALID")
                f_clean["ref_target"] = rt
            seen_fids.add(fid)
            out_fields.append(f_clean)
        return {"kind": "composite_type", "fields": out_fields}

    def _load_dynamic_types_and_bindings(self, raw_dyn_types, raw_bindings):
        # 校验顶层绑定键与预收集全部 dyn/... 身份
        for bk in raw_bindings:
            if not isinstance(bk, str):
                raise _EvalErr("EVAL_BINDING_INVALID")
            if bk.startswith("$"):
                if "error" in L.identifier(bk[1:]):
                    raise _EvalErr("EVAL_BINDING_INVALID")
            else:
                if "error" in L.identifier(bk):
                    raise _EvalErr("EVAL_BINDING_INVALID")

        known_dyn_names = set()
        for dk in raw_dyn_types:
            if not _valid_dyn_type_identity(dk):
                raise _EvalErr("EVAL_BINDING_INVALID")
            known_dyn_names.add(dk)
        for bv in raw_bindings.values():
            self._prescan_defined_types_in_binding(bv, known_dyn_names)

        # 解析 dynamic_types
        for dk, spec in raw_dyn_types.items():
            self._check_dict_hygiene(spec, allowed_empty_list_keys=("options",))
            kind = spec.get("kind")
            if kind == "value_type":
                allowed = {"kind", "base", "options", "options_ordered", "min_value", "max_value"}
                required = {"kind", "base", "options", "options_ordered"}
                if not set(spec.keys()) <= allowed or not required <= set(spec.keys()):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                v_spec = self._validate_vtd_invariants(
                    spec["base"],
                    spec["options"],
                    spec["options_ordered"],
                    spec.get("min_value"),
                    spec.get("max_value"),
                )
                self._register_or_verify_dyn_spec(dk, v_spec)
            elif kind == "composite_type":
                if set(spec.keys()) != {"kind", "fields"}:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                c_spec = self._parse_dyn_composite_fields_spec(spec["fields"], known_dyn_names)
                self._register_or_verify_dyn_spec(dk, c_spec)
            else:
                raise _EvalErr("EVAL_BINDING_INVALID")

        # 先深度解析 bindings 内嵌的所有定义字段以注册其 defined_type 规格（使跨字段引用无序依赖可解）
        self._extract_all_def_specs_from_bindings(raw_bindings, known_dyn_names)

        # 逐项完整校验并构建全部顶层 bindings
        for bk, bv in raw_bindings.items():
            is_self_item = (self.self_field is not None and bk == self.self_field)
            if is_self_item:
                if "items" in bv or bv.get("kind") == "ref_list":
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if bv.get("optional") is True or "empty" in bv:
                    raise _EvalErr("EVAL_BINDING_INVALID")
            s_desc, r_val = self._parse_binding_node(
                bv,
                known_dyn_names=known_dyn_names,
                context="top",
                expected_type=None,
                expected_quantity=None,
                owner_type_name=None,
                field_ident=bk,
                force_pending=False,
            )
            if is_self_item:
                s_desc = dict(s_desc)
                s_desc["list"] = False
                s_desc["can_empty"] = False
            self.top_static_descs[bk] = s_desc
            self.top_runtime_vals[bk] = r_val

    def _extract_all_def_specs_from_bindings(self, raw_bindings, known_dyn_names):
        def walk(node):
            if not isinstance(node, dict):
                return
            if "fields" in node and isinstance(node["fields"], dict):
                for sub in node["fields"].values():
                    walk(sub)
            if "items" in node and isinstance(node["items"], list):
                for it in node["items"]:
                    walk(it)
            if "target" in node and isinstance(node["target"], dict):
                walk(node["target"])
            if node.get("type") in C.DEF_TYPES and "fields" in node:
                self._build_and_register_def_binding_spec(node, known_dyn_names)

        for bv in raw_bindings.values():
            walk(bv)

    def _build_and_register_def_binding_spec(self, node, known_dyn_names):
        def_ty = node["type"]
        dt_name = node.get("defined_type")
        if not _valid_dyn_type_identity(dt_name):
            raise _EvalErr("EVAL_BINDING_INVALID")
        fdict = node.get("fields")
        builtin_entry = self.builtin_composites[def_ty]
        expected_fkeys = {f["identifier"] for f in builtin_entry["fields"]}
        if not isinstance(fdict, dict) or set(fdict.keys()) != expected_fkeys:
            raise _EvalErr("EVAL_BINDING_INVALID")

        if def_ty == "def/core/value_type_def":
            base_node = fdict["base"]
            if (not isinstance(base_node, dict)
                    or base_node.get("type") != "def/core/type_ref"
                    or "value" not in base_node
                    or "empty" in base_node
                    or "optional" in base_node):
                raise _EvalErr("EVAL_BINDING_INVALID")
            base_val = base_node["value"]
            if base_val not in SIX_VALUE_BUILTINS:
                raise _EvalErr("EVAL_BINDING_INVALID")

            oo_node = fdict["options_ordered"]
            if (not isinstance(oo_node, dict)
                    or oo_node.get("type") != "def/core/boolean"
                    or oo_node.get("value") not in ("是", "否")
                    or "empty" in oo_node
                    or "optional" in oo_node):
                raise _EvalErr("EVAL_BINDING_INVALID")
            oo_bool = (oo_node["value"] == "是")

            opts_node = fdict["options"]
            if (not isinstance(opts_node, dict)
                    or opts_node.get("type") not in (base_val, "{base}")
                    or not isinstance(opts_node.get("items"), list)
                    or "optional" in opts_node
                    or "empty" in opts_node):
                raise _EvalErr("EVAL_BINDING_INVALID")
            opt_vals = []
            for o_it in opts_node["items"]:
                if (not isinstance(o_it, dict)
                        or o_it.get("type") not in (base_val, "{base}")
                        or "value" not in o_it
                        or "empty" in o_it
                        or "optional" in o_it):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                opt_vals.append(o_it["value"])

            def _extract_opt_bound(bnode):
                if not isinstance(bnode, dict) or "optional" in bnode:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if bnode.get("type") not in (base_val, "{base}"):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if "empty" in bnode:
                    if bnode["empty"] is not True or "value" in bnode:
                        raise _EvalErr("EVAL_BINDING_INVALID")
                    return None
                if "value" not in bnode:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                return bnode["value"]

            min_v = _extract_opt_bound(fdict["min_value"])
            max_v = _extract_opt_bound(fdict["max_value"])
            spec = self._validate_vtd_invariants(base_val, opt_vals, oo_bool, min_v, max_v)
            self._register_or_verify_dyn_spec(dt_name, spec)
        else:
            # def/core/composite_type_def -> 提取 fields 列表生成 composite_type 规格
            flist_node = fdict["fields"]
            if (not isinstance(flist_node, dict)
                    or flist_node.get("type") != "def/core/field"
                    or not isinstance(flist_node.get("items"), list)
                    or not flist_node["items"]):
                raise _EvalErr("EVAL_BINDING_INVALID")
            extracted_raw_fields = []
            for f_item in flist_node["items"]:
                if not isinstance(f_item, dict) or f_item.get("type") != "def/core/field":
                    raise _EvalErr("EVAL_BINDING_INVALID")
                ff = f_item.get("fields")
                if not isinstance(ff, dict):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                id_n = ff.get("identifier", {})
                q_n = ff.get("quantity", {})
                ty_n = ff.get("type", {})
                rt_n = ff.get("ref_target", {})
                if not isinstance(id_n, dict) or "value" not in id_n:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if not isinstance(q_n, dict) or "value" not in q_n:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if not isinstance(ty_n, dict) or not isinstance(rt_n, dict):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                ty_has = ("value" in ty_n and "empty" not in ty_n)
                rt_has = ("value" in rt_n and "empty" not in rt_n)
                if ty_has == rt_has:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                rf_entry = {"identifier": id_n["value"], "quantity": q_n["value"]}
                if ty_has:
                    rf_entry["type"] = ty_n["value"]
                else:
                    rf_entry["ref_target"] = rt_n["value"]
                extracted_raw_fields.append(rf_entry)
            c_spec = self._parse_dyn_composite_fields_spec(extracted_raw_fields, known_dyn_names)
            self._register_or_verify_dyn_spec(dt_name, c_spec)

    # ---------- 类型分类与运行时类型信息 ----------

    def _classify_type_name(self, type_str):
        """将具体类型名分类为 ('builtin_val'|'type_ref'|'def_type'|'static_comp'|'builtin_comp'|'dyn_val'|'dyn_comp', detail)；无效抛 EVAL_BINDING_INVALID。"""
        if not isinstance(type_str, str):
            raise _EvalErr("EVAL_BINDING_INVALID")
        if type_str in SIX_VALUE_BUILTINS:
            return ("builtin_val", type_str)
        if type_str == "def/core/type_ref":
            return ("type_ref", type_str)
        if type_str in C.DEF_TYPES:
            return ("def_type", type_str)
        if type_str in C.COMPONENTS:
            return ("builtin_comp", self.builtin_composites[type_str])
        if type_str in self.finalized_str_map:
            return ("static_comp", self.finalized_str_map[type_str])
        if type_str in self.dyn_types:
            dspec = self.dyn_types[type_str]
            return ("dyn_val" if dspec["kind"] == "value_type" else "dyn_comp", dspec)
        raise _EvalErr("EVAL_BINDING_INVALID")

    def _runtime_type_info_of(self, type_str):
        ck, detail = self._classify_type_name(type_str)
        if ck == "builtin_val":
            return {"tkind": "value", "base": type_str, "dyn_id": None, "ordered_opts": None}
        if ck == "dyn_val":
            return {
                "tkind": "value",
                "base": detail["base"],
                "dyn_id": type_str,
                "ordered_opts": list(detail["options"]) if detail["options_ordered"] else None,
            }
        if ck in ("type_ref", "def_type"):
            return {"tkind": "type"}
        if ck in ("static_comp", "builtin_comp", "dyn_comp"):
            return {"tkind": "comp", "comp_type": type_str}
        raise _EvalErr("EVAL_BINDING_INVALID")

    def _static_elem_desc_of_type(self, type_str, is_pending=False):
        """生成与 reference_check._condition_ok 同源的静态单元素描述符（不含 list/can_empty）。"""
        ck, _ = self._classify_type_name(type_str)
        if ck == "builtin_val":
            if is_pending:
                return {"cat": "pending", "kind": type_str, "elem_type": type_str}
            return {"cat": "value", "kind": type_str, "elem_type": type_str}
        if ck == "dyn_val":
            return {"cat": "pending", "kind": type_str, "elem_type": type_str}
        if ck in ("type_ref", "def_type"):
            if is_pending:
                raise _EvalErr("EVAL_BINDING_INVALID")
            return {"cat": "type", "kind": None, "elem_type": type_str}
        if ck in ("static_comp", "builtin_comp"):
            if is_pending:
                raise _EvalErr("EVAL_BINDING_INVALID")
            return {"cat": "comp", "kind": ("static", type_str), "elem_type": type_str}
        if ck == "dyn_comp":
            if is_pending:
                raise _EvalErr("EVAL_BINDING_INVALID")
            return {"cat": "comp", "kind": ("dyn", type_str), "elem_type": type_str}
        raise _EvalErr("EVAL_BINDING_INVALID")

    def _validate_value_meets_dyn_vtd(self, dyn_name, val_str):
        spec = self.dyn_types[dyn_name]
        base = spec["base"]
        if not _valid_value_literal(base, val_str, allow_quotes=False):
            raise _EvalErr("EVAL_BINDING_INVALID")
        if spec["options"] and val_str not in spec["options"]:
            raise _EvalErr("EVAL_BINDING_INVALID")
        if "min_value" in spec:
            if _compare_order_values("不低于", base, val_str, spec["min_value"], None) != "成立":
                raise _EvalErr("EVAL_BINDING_INVALID")
        if "max_value" in spec:
            if _compare_order_values("不高于", base, val_str, spec["max_value"], None) != "成立":
                raise _EvalErr("EVAL_BINDING_INVALID")

    def _resolve_dynamic_slot_type_in_comp_fields(self, dyn_path_text, parsed_subfields):
        """在复合实例已解析的前序子字段中解析形如 '{target}' 或 '{indicator.value_form}' 的动态类型身份 'dyn/...'。"""
        segs = dyn_path_text[1:-1].split(".")
        cur_r = parsed_subfields.get(segs[0])
        if cur_r is None:
            raise _EvalErr("EVAL_BINDING_INVALID")
        for seg in segs[1:]:
            if cur_r["rkind"] == "ref":
                _, cur_r = self._chase_ref(cur_r)
            if cur_r["rkind"] != "comp":
                raise _EvalErr("EVAL_BINDING_INVALID")
            cur_r = cur_r["fields"].get(seg)
            if cur_r is None:
                raise _EvalErr("EVAL_BINDING_INVALID")
        if cur_r["rkind"] == "ref":
            _, cur_r = self._chase_ref(cur_r)
        if cur_r["rkind"] != "type_val" or not cur_r.get("is_def_field"):
            raise _EvalErr("EVAL_BINDING_INVALID")
        return cur_r["type_identity"]

    def _resolve_declared_ref_elem_type_in_comp(self, owner_fields_list, field_idx, ref_target, parsed_subfields):
        """在复合实例内求声明了 ref_target 的子字段若指向本实例前序列表字段时的期望元素类型（指向 $参数时返回 None）。"""
        if ref_target.startswith("$"):
            return None
        prev_r = parsed_subfields.get(ref_target)
        prev_f = next((f for f in owner_fields_list[:field_idx] if f["identifier"] == ref_target), None)
        if prev_f is None or prev_f["quantity"] != "列表" or prev_r is None or prev_r["rkind"] != "list":
            raise _EvalErr("EVAL_BINDING_INVALID")
        return prev_r["declared_elem_type"]

    # ---------- 递归校验并构造单节点 (static_desc, runtime_val) ----------

    def _parse_binding_node(
        self,
        node,
        known_dyn_names,
        context,            # 'top' | 'subfield' | 'list_item' | 'ref_target'
        expected_type,      # None 或期望类型字符串
        expected_quantity,  # None | '必填' | '可选' | '列表'
        owner_type_name,    # 所属复合类型全名或 None
        field_ident,        # 字段名或绑定键
        force_pending,      # value_type_def 的 {base} 子字段为 True
        expect_ref=False,   # 子字段声明为 ref_target 时为 True
    ):
        is_top = (context == "top")
        allow_item_id = context in ("list_item", "ref_target")
        self._check_dict_hygiene(node, allowed_empty_list_keys=("items",))

        if not is_top and "optional" in node:
            raise _EvalErr("EVAL_BINDING_INVALID")

        # 1. 引用列表绑定（kind == "ref_list"）
        if node.get("kind") == "ref_list":
            if context not in ("top", "subfield"):
                raise _EvalErr("EVAL_BINDING_INVALID")
            if expected_quantity is not None and expected_quantity != "列表":
                raise _EvalErr("EVAL_BINDING_INVALID")
            if context == "subfield" and not expect_ref:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if "optional" in node or "empty" in node:
                raise _EvalErr("EVAL_BINDING_INVALID")
            allowed = {"kind", "target_type", "pending", "items"}
            required = {"kind", "target_type", "items"}
            if not set(node.keys()) <= allowed or not required <= set(node.keys()):
                raise _EvalErr("EVAL_BINDING_INVALID")
            pending_flag = False
            if "pending" in node:
                if node["pending"] is not True:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                pending_flag = True
            tgt_ty = node["target_type"]
            if expected_type is not None and tgt_ty != expected_type:
                raise _EvalErr("EVAL_BINDING_INVALID")
            base_sdesc = self._static_elem_desc_of_type(tgt_ty, is_pending=(pending_flag or force_pending))
            elem_rinfo = self._runtime_type_info_of(tgt_ty)
            items_raw = node["items"]
            if not isinstance(items_raw, list):
                raise _EvalErr("EVAL_BINDING_INVALID")
            r_items = []
            for it in items_raw:
                if not isinstance(it, dict) or it.get("kind") != "ref" or "empty" in it:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                _, r_it = self._parse_binding_node(
                    it,
                    known_dyn_names=known_dyn_names,
                    context="list_item",
                    expected_type=tgt_ty,
                    expected_quantity="必填",
                    owner_type_name=None,
                    field_ident=None,
                    force_pending=False,
                    expect_ref=True,
                )
                r_items.append(r_it)
            s_desc = dict(base_sdesc, list=True, can_empty=True)
            r_val = {
                "rkind": "list",
                "elem_info": elem_rinfo,
                "declared_elem_type": tgt_ty,
                "items": r_items,
            }
            return s_desc, r_val

        # 2. 引用单值绑定（kind == "ref"）
        if node.get("kind") == "ref":
            if expected_quantity == "列表":
                raise _EvalErr("EVAL_BINDING_INVALID")
            if context == "subfield" and not expect_ref:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if context == "list_item" and not expect_ref:
                raise _EvalErr("EVAL_BINDING_INVALID")

            if "empty" in node:
                if context not in ("top", "subfield"):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if expected_quantity == "必填":
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if node["empty"] is not True:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if is_top and "optional" in node and node["optional"] is not True:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                allowed = {"kind", "target_type", "empty", "pending"} | ({"optional"} if is_top else set())
                required = {"kind", "target_type", "empty"}
                if not set(node.keys()) <= allowed or not required <= set(node.keys()):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                pending_flag = False
                if "pending" in node:
                    if node["pending"] is not True:
                        raise _EvalErr("EVAL_BINDING_INVALID")
                    pending_flag = True
                tgt_ty = node["target_type"]
                if expected_type is not None and tgt_ty != expected_type:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                base_sdesc = self._static_elem_desc_of_type(tgt_ty, is_pending=(pending_flag or force_pending))
                s_desc = dict(base_sdesc, list=False, can_empty=True)
                return s_desc, {"rkind": "empty_single"}

            # 有值引用单值
            allowed = (
                {"kind", "target_id", "target"}
                | ({"optional"} if is_top else set())
                | ({"item_id"} if allow_item_id else set())
            )
            required = {"kind", "target_id", "target"}
            if not set(node.keys()) <= allowed or not required <= set(node.keys()):
                raise _EvalErr("EVAL_BINDING_INVALID")
            opt_flag = False
            if is_top and "optional" in node:
                if not isinstance(node["optional"], bool):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                opt_flag = node["optional"]
            tid = node["target_id"]
            if not isinstance(tid, str) or not re.fullmatch(L.INST_ID, tid):
                raise _EvalErr("EVAL_BINDING_INVALID")
            if "item_id" in node:
                iid = node["item_id"]
                if not isinstance(iid, str) or not re.fullmatch(L.INST_ID, iid):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if iid == tid:
                    raise _EvalErr("EVAL_BINDING_INVALID")
            tgt_node = node["target"]
            if not isinstance(tgt_node, dict) or "items" in tgt_node or tgt_node.get("kind") == "ref_list" or "empty" in tgt_node:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if "item_id" in tgt_node and tgt_node["item_id"] != tid:
                raise _EvalErr("EVAL_BINDING_INVALID")
            tgt_is_ref = (tgt_node.get("kind") == "ref")
            t_sdesc, t_rval = self._parse_binding_node(
                tgt_node,
                known_dyn_names=known_dyn_names,
                context="ref_target",
                expected_type=expected_type,
                expected_quantity="必填",
                owner_type_name=None,
                field_ident=None,
                force_pending=force_pending,
                expect_ref=tgt_is_ref,
            )
            can_emp = opt_flag if is_top else (expected_quantity == "可选")
            s_desc = dict(t_sdesc, list=False, can_empty=can_emp)
            r_val = {
                "rkind": "ref",
                "target_id": tid,
                "target": t_rval,
            }
            return s_desc, r_val

        # 若子字段声明为引用但节点既非 ref 也非 ref_list，则不合法
        if expect_ref:
            raise _EvalErr("EVAL_BINDING_INVALID")

        # 3. 普通列表绑定（"items" in node）
        if "items" in node:
            if context not in ("top", "subfield"):
                raise _EvalErr("EVAL_BINDING_INVALID")
            if expected_quantity is not None and expected_quantity != "列表":
                raise _EvalErr("EVAL_BINDING_INVALID")
            if "optional" in node or "empty" in node:
                raise _EvalErr("EVAL_BINDING_INVALID")
            allowed = {"type", "pending", "items"}
            required = {"type", "items"}
            if not set(node.keys()) <= allowed or not required <= set(node.keys()):
                raise _EvalErr("EVAL_BINDING_INVALID")
            pending_flag = False
            if "pending" in node:
                if node["pending"] is not True:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                pending_flag = True
            elem_ty = node["type"]
            if force_pending and elem_ty == "{base}" and expected_type is not None:
                elem_ty = expected_type
            if expected_type is not None and elem_ty != expected_type:
                raise _EvalErr("EVAL_BINDING_INVALID")
            base_sdesc = self._static_elem_desc_of_type(elem_ty, is_pending=(pending_flag or force_pending))
            elem_rinfo = self._runtime_type_info_of(elem_ty)
            items_raw = node["items"]
            if not isinstance(items_raw, list):
                raise _EvalErr("EVAL_BINDING_INVALID")
            r_items = []
            for it in items_raw:
                if not isinstance(it, dict) or it.get("kind") in ("ref", "ref_list") or "items" in it or "empty" in it:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                _, r_it = self._parse_binding_node(
                    it,
                    known_dyn_names=known_dyn_names,
                    context="list_item",
                    expected_type=elem_ty,
                    expected_quantity="必填",
                    owner_type_name=None,
                    field_ident=None,
                    force_pending=(pending_flag or force_pending),
                    expect_ref=False,
                )
                r_items.append(r_it)
            s_desc = dict(base_sdesc, list=True, can_empty=True)
            r_val = {
                "rkind": "list",
                "elem_info": elem_rinfo,
                "declared_elem_type": elem_ty,
                "items": r_items,
            }
            return s_desc, r_val

        # 非列表节点：若期望为列表则不合法
        if expected_quantity == "列表":
            raise _EvalErr("EVAL_BINDING_INVALID")

        if "type" not in node or not isinstance(node["type"], str):
            raise _EvalErr("EVAL_BINDING_INVALID")
        ty_str = node["type"]
        if force_pending and ty_str == "{base}" and expected_type is not None:
            ty_str = expected_type
        if expected_type is not None and ty_str != expected_type:
            raise _EvalErr("EVAL_BINDING_INVALID")

        ck, detail = self._classify_type_name(ty_str)

        # 4. 定义字段绑定（def/core/value_type_def 或 def/core/composite_type_def，恒为必填）
        if ck == "def_type":
            if "optional" in node or "empty" in node or "pending" in node:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if expected_quantity == "可选":
                raise _EvalErr("EVAL_BINDING_INVALID")
            allowed = {"type", "defined_type", "fields"} | ({"item_id"} if allow_item_id else set())
            required = {"type", "defined_type", "fields"}
            if not set(node.keys()) <= allowed or not required <= set(node.keys()):
                raise _EvalErr("EVAL_BINDING_INVALID")
            if "item_id" in node and (not isinstance(node["item_id"], str) or not re.fullmatch(L.INST_ID, node["item_id"])):
                raise _EvalErr("EVAL_BINDING_INVALID")
            dt_name = node["defined_type"]
            if not _valid_dyn_type_identity(dt_name) or dt_name not in self.dyn_types:
                raise _EvalErr("EVAL_BINDING_INVALID")
            builtin_entry = self.builtin_composites[ty_str]
            sub_rfields = self._parse_composite_subfields(
                ty_str,
                builtin_entry["fields"],
                node["fields"],
                known_dyn_names,
            )
            s_desc = {"cat": "type", "kind": None, "elem_type": ty_str, "list": False, "can_empty": False}
            r_val = {
                "rkind": "type_val",
                "type_info": {"tkind": "type"},
                "type_identity": dt_name,
                "is_def_field": True,
                "def_type_name": ty_str,
                "fields": sub_rfields,
            }
            return s_desc, r_val

        # 5. 复合类型单值绑定（静态复合、内置定义部件复合、动态复合）
        if ck in ("static_comp", "builtin_comp", "dyn_comp"):
            if "pending" in node or "value" in node:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if "empty" in node:
                if context not in ("top", "subfield") or expected_quantity == "必填":
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if node["empty"] is not True or "fields" in node:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                if is_top and "optional" in node and node["optional"] is not True:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                allowed = {"type", "empty"} | ({"optional"} if is_top else set())
                if not set(node.keys()) <= allowed:
                    raise _EvalErr("EVAL_BINDING_INVALID")
                base_sdesc = self._static_elem_desc_of_type(ty_str, is_pending=False)
                s_desc = dict(base_sdesc, list=False, can_empty=True)
                return s_desc, {"rkind": "empty_single"}

            allowed = (
                {"type", "fields"}
                | ({"optional"} if is_top else set())
                | ({"item_id"} if allow_item_id else set())
            )
            required = {"type", "fields"}
            if not set(node.keys()) <= allowed or not required <= set(node.keys()):
                raise _EvalErr("EVAL_BINDING_INVALID")
            opt_flag = False
            if is_top and "optional" in node:
                if not isinstance(node["optional"], bool):
                    raise _EvalErr("EVAL_BINDING_INVALID")
                opt_flag = node["optional"]
            if "item_id" in node and (not isinstance(node["item_id"], str) or not re.fullmatch(L.INST_ID, node["item_id"])):
                raise _EvalErr("EVAL_BINDING_INVALID")
            declared_fields = detail["fields"]
            sub_rfields = self._parse_composite_subfields(
                ty_str,
                declared_fields,
                node["fields"],
                known_dyn_names,
            )
            base_sdesc = self._static_elem_desc_of_type(ty_str, is_pending=False)
            can_emp = opt_flag if is_top else (expected_quantity == "可选")
            s_desc = dict(base_sdesc, list=False, can_empty=can_emp)
            r_val = {
                "rkind": "comp",
                "type_info": self._runtime_type_info_of(ty_str),
                "fields": sub_rfields,
            }
            return s_desc, r_val

        # 6. 值类型单值绑定（6 种内置值类型、def/core/type_ref、动态值类型 dyn/...）
        pending_flag = False
        if "pending" in node:
            if node["pending"] is not True or ck == "type_ref":
                raise _EvalErr("EVAL_BINDING_INVALID")
            pending_flag = True

        if "empty" in node:
            if context not in ("top", "subfield") or expected_quantity == "必填":
                raise _EvalErr("EVAL_BINDING_INVALID")
            if node["empty"] is not True or "value" in node:
                raise _EvalErr("EVAL_BINDING_INVALID")
            if is_top and "optional" in node and node["optional"] is not True:
                raise _EvalErr("EVAL_BINDING_INVALID")
            allowed = {"type", "empty", "pending"} | ({"optional"} if is_top else set())
            if not set(node.keys()) <= allowed:
                raise _EvalErr("EVAL_BINDING_INVALID")
            base_sdesc = self._static_elem_desc_of_type(ty_str, is_pending=(pending_flag or force_pending))
            s_desc = dict(base_sdesc, list=False, can_empty=True)
            return s_desc, {"rkind": "empty_single"}

        allowed = (
            {"type", "value", "pending"}
            | ({"optional"} if is_top else set())
            | ({"item_id"} if allow_item_id else set())
        )
        required = {"type", "value"}
        if not set(node.keys()) <= allowed or not required <= set(node.keys()):
            raise _EvalErr("EVAL_BINDING_INVALID")
        opt_flag = False
        if is_top and "optional" in node:
            if not isinstance(node["optional"], bool):
                raise _EvalErr("EVAL_BINDING_INVALID")
            opt_flag = node["optional"]
        if "item_id" in node and (not isinstance(node["item_id"], str) or not re.fullmatch(L.INST_ID, node["item_id"])):
            raise _EvalErr("EVAL_BINDING_INVALID")

        val_str = node["value"]
        if not isinstance(val_str, str):
            raise _EvalErr("EVAL_BINDING_INVALID")

        if ck == "builtin_val":
            allow_q = (owner_type_name, field_ident) in LANGUAGE_RAW_TEXT_FIELDS
            if not _valid_value_literal(ty_str, val_str, allow_quotes=allow_q):
                raise _EvalErr("EVAL_BINDING_INVALID")
            r_val = {
                "rkind": "value",
                "type_info": self._runtime_type_info_of(ty_str),
                "value": val_str,
            }
        elif ck == "dyn_val":
            self._validate_value_meets_dyn_vtd(ty_str, val_str)
            r_val = {
                "rkind": "value",
                "type_info": self._runtime_type_info_of(ty_str),
                "value": val_str,
            }
        elif ck == "type_ref":
            if not self._is_known_type_for_eval(val_str, self.dyn_types.keys()):
                raise _EvalErr("EVAL_BINDING_INVALID")
            r_val = {
                "rkind": "type_val",
                "type_info": {"tkind": "type"},
                "type_identity": val_str,
                "is_def_field": False,
            }
        else:
            raise _EvalErr("EVAL_BINDING_INVALID")

        base_sdesc = self._static_elem_desc_of_type(ty_str, is_pending=(pending_flag or force_pending))
        can_emp = opt_flag if is_top else (expected_quantity == "可选")
        s_desc = dict(base_sdesc, list=False, can_empty=can_emp)
        return s_desc, r_val

    def _parse_composite_subfields(self, comp_type_name, declared_fields, raw_fields_dict, known_dyn_names):
        if not isinstance(raw_fields_dict, dict):
            raise _EvalErr("EVAL_BINDING_INVALID")
        expected_keys = {f["identifier"] for f in declared_fields}
        if set(raw_fields_dict.keys()) != expected_keys:
            raise _EvalErr("EVAL_BINDING_INVALID")

        parsed = OrderedDict()
        vtd_base_val = None
        if comp_type_name == "def/core/value_type_def":
            base_b = raw_fields_dict.get("base")
            if not isinstance(base_b, dict) or "value" not in base_b:
                raise _EvalErr("EVAL_BINDING_INVALID")
            vtd_base_val = base_b["value"]

        for f_idx, f_def in enumerate(declared_fields):
            fid = f_def["identifier"]
            sub_raw = raw_fields_dict[fid]
            fq = f_def["quantity"]
            if "ref_target" in f_def:
                exp_ref_ty = self._resolve_declared_ref_elem_type_in_comp(
                    declared_fields, f_idx, f_def["ref_target"], parsed
                )
                _, sub_r = self._parse_binding_node(
                    sub_raw,
                    known_dyn_names=known_dyn_names,
                    context="subfield",
                    expected_type=exp_ref_ty,
                    expected_quantity=fq,
                    owner_type_name=comp_type_name,
                    field_ident=fid,
                    force_pending=False,
                    expect_ref=True,
                )
            else:
                ft = f_def["type"]
                force_p = False
                if comp_type_name == "def/core/value_type_def" and ft == "{base}":
                    exp_ty = vtd_base_val
                    force_p = True
                elif ft.startswith("{"):
                    exp_ty = self._resolve_dynamic_slot_type_in_comp_fields(ft, parsed)
                else:
                    exp_ty = ft
                _, sub_r = self._parse_binding_node(
                    sub_raw,
                    known_dyn_names=known_dyn_names,
                    context="subfield",
                    expected_type=exp_ty,
                    expected_quantity=fq,
                    owner_type_name=comp_type_name,
                    field_ident=fid,
                    force_pending=force_p,
                    expect_ref=False,
                )
            parsed[fid] = sub_r
        return parsed

    # =====================================================================
    # 第 2c 步：路径解析 S11（EVAL_NAME_UNRESOLVED）与静态 S12（EVAL_TYPE_INVALID）
    # =====================================================================

    def _sub_composite_entry_for_s11(self, elem_type_str):
        """给定当前段的元素类型名，返回可继续按 S11 向下取子字段的静态/内置定义类型条目；值类型或动态复合返回 None。"""
        if elem_type_str in self.builtin_composites:
            return self.builtin_composites[elem_type_str]
        if elem_type_str in self.finalized_str_map:
            return self.finalized_str_map[elem_type_str]
        return None

    def _static_field_elem_desc_on_entry(self, owner_entry, field_idx, f_def, cur_comp_rval=None, prefix=()):
        """在静态/内置复合类型条目上推导子字段 f_def 的静态 S12 单元素描述符（不含 list/can_empty）。"""
        owner_id = owner_entry["identifier"]
        if "ref_target" in f_def:
            rt = f_def["ref_target"]
            if rt.startswith("$"):
                p = next((p for p in owner_entry.get("params", ()) if p["identifier"] == rt[1:]), None)
                if p is None:
                    raise _EvalErr("EVAL_NAME_UNRESOLVED")
                return self._static_elem_desc_of_type(p["type"], is_pending=False)
            prev_i = next((i for i, g in enumerate(owner_entry["fields"][:field_idx]) if g["identifier"] == rt), None)
            if prev_i is None:
                raise _EvalErr("EVAL_NAME_UNRESOLVED")
            return self._static_field_elem_desc_on_entry(
                owner_entry, prev_i, owner_entry["fields"][prev_i], cur_comp_rval=cur_comp_rval, prefix=prefix
            )

        ft = f_def["type"]
        if owner_id == "def/core/value_type_def" and ft == "{base}":
            return {"cat": "pending", "kind": ("base",), "elem_type": "{base}"}
        if ft.startswith("{"):
            builtin_pkg = RL._load_builtin_pkg()
            helper = RL._FinalizedEntryChecker([], list(self.finalized_map.values()), builtin_pkg)
            dt = helper.dynamic_def_type(owner_entry, field_idx, ft)
            if dt == "def/core/composite_type_def":
                if cur_comp_rval is not None and cur_comp_rval.get("rkind") == "comp":
                    dyn_id = self._resolve_dynamic_slot_type_in_comp_fields(ft, cur_comp_rval["fields"])
                    return {"cat": "comp", "kind": ("dyn", dyn_id), "elem_type": dyn_id}
                rel_key = tuple(list(prefix) + ft[1:-1].split("."))
                return {"cat": "comp", "kind": ("dyn_rel", rel_key), "elem_type": ft}
            return {"cat": "pending", "kind": ("dyn_val_path", owner_id, owner_entry.get("version"), ft), "elem_type": ft}
        return self._static_elem_desc_of_type(ft, is_pending=False)

    def resolve_path_s11(self, segs):
        """按 S11 解析 {名字(.子字段)…}，返回供 _condition_ok 使用的静态描述符及终点字段轨迹。"""
        head = segs[0]
        if head not in self.top_static_descs:
            raise _EvalErr("EVAL_NAME_UNRESOLVED")
        cur_s = self.top_static_descs[head]
        cur_r = self.top_runtime_vals[head]
        is_list = cur_s["list"]
        can_empty = cur_s["can_empty"]
        cur_elem_type = cur_s["elem_type"]
        step_schema_chain = []  # [(owner_entry, field_idx, f_def), ...]
        prefix = [head]

        for seg in segs[1:]:
            if is_list:
                raise _EvalErr("EVAL_NAME_UNRESOLVED")
            sub_entry = self._sub_composite_entry_for_s11(cur_elem_type)
            if sub_entry is None:
                raise _EvalErr("EVAL_NAME_UNRESOLVED")
            f_idx = next((i for i, f in enumerate(sub_entry["fields"]) if f["identifier"] == seg), None)
            if f_idx is None:
                raise _EvalErr("EVAL_NAME_UNRESOLVED")
            f_def = sub_entry["fields"][f_idx]
            step_schema_chain.append((sub_entry, f_idx, f_def))
            comp_r = None
            if cur_r is not None:
                if cur_r["rkind"] == "empty_single":
                    cur_r = None
                else:
                    unw = self._chase_ref(cur_r)[1] if cur_r["rkind"] == "ref" else cur_r
                    comp_r = unw if unw.get("rkind") in ("comp", "type_val") and "fields" in unw else None
                    cur_r = comp_r["fields"].get(seg) if comp_r is not None else None
            cur_s = self._static_field_elem_desc_on_entry(
                sub_entry, f_idx, f_def, cur_comp_rval=comp_r, prefix=prefix
            )
            cur_elem_type = cur_s["elem_type"]
            prefix.append(seg)
            can_empty = can_empty or (f_def["quantity"] == "可选")
            is_list = (f_def["quantity"] == "列表")

        s12_desc = {
            "cat": cur_s["cat"],
            "kind": cur_s["kind"],
            "list": is_list,
            "empty": can_empty or is_list,
            "schema_chain": step_schema_chain,
        }
        return s12_desc

    def check_ast_s11_and_s12(self, ast):
        """第 2c 步：先遍历整棵句法树完成全部路径 S11 解析，再遍历整棵句法树完成静态 S12 检查。"""
        path_cache = {}

        def walk_s11(node):
            if "or" in node or "and" in node:
                for ch in node.get("or", node.get("and")):
                    walk_s11(ch)
                return
            if "not" in node:
                walk_s11(node["not"])
                return
            if "group" in node:
                walk_s11(node["group"])
                return
            if "operand" in node:
                v = node["operand"]
                key = tuple(v["name"])
                if key not in path_cache:
                    path_cache[key] = self.resolve_path_s11(v["name"])
                return
            for side in ("left", "right"):
                v = node[side]
                if "name" in v:
                    key = tuple(v["name"])
                    if key not in path_cache:
                        path_cache[key] = self.resolve_path_s11(v["name"])

        def operand_s12(v):
            if "name" in v:
                return path_cache[tuple(v["name"])]
            if "type" in v:
                ty = v["type"]
                if ty["kind"] == "builtin":
                    if ty["name"] not in self.builtin_all_names:
                        raise _EvalErr("EVAL_TYPE_INVALID")
                else:
                    if "version" not in ty or (ty["name"], ty["version"]) not in self.finalized_map:
                        raise _EvalErr("EVAL_TYPE_INVALID")
                return {"cat": "type", "kind": None, "list": False, "empty": False}
            if v["literal"] == "set":
                return {
                    "cat": "set",
                    "kind": C.LITERAL_TYPE.get(v["value"]["element_kind"]),
                    "list": False,
                    "empty": False,
                }
            return {
                "cat": "value",
                "kind": C.LITERAL_TYPE.get(v["literal"]),
                "list": False,
                "empty": False,
            }

        def walk_s12(node):
            if "or" in node or "and" in node:
                for ch in node.get("or", node.get("and")):
                    walk_s12(ch)
                return
            if "not" in node:
                walk_s12(node["not"])
                return
            if "group" in node:
                walk_s12(node["group"])
                return
            if "operand" in node:
                d = operand_s12(node["operand"])
                if not d["empty"]:
                    raise _EvalErr("EVAL_TYPE_INVALID")
                return
            ld = operand_s12(node["left"])
            rd = operand_s12(node["right"])
            if not C._condition_ok(node["op"], ld, rd):
                raise _EvalErr("EVAL_TYPE_INVALID")

        walk_s11(ast)
        walk_s12(ast)
        return path_cache

    # =====================================================================
    # 第 3 步：运行时路径取值、引用追链、类型相容性检查与四值逻辑求值
    # =====================================================================

    def _chase_ref(self, ref_rval):
        cur = ref_rval
        last_id = None
        seen = set()
        while cur["rkind"] == "ref":
            tid = cur["target_id"]
            if tid in seen:
                raise _EvalErr("EVAL_BINDING_INVALID")
            seen.add(tid)
            last_id = tid
            cur = cur["target"]
        return last_id, cur

    def _unwrapped_type_info(self, rval):
        if rval["rkind"] == "ref":
            _, ult = self._chase_ref(rval)
            return ult["type_info"]
        return rval["type_info"]

    def _empty_list_elem_rinfo_from_schema(self, owner_entry, f_idx, f_def):
        """当路径途中经过空可选复合或空可选引用而终点声明为 '列表' 时，推导该空列表 [] 的元素运行时类型信息。"""
        if "ref_target" in f_def:
            rt = f_def["ref_target"]
            if rt.startswith("$"):
                p = next((p for p in owner_entry.get("params", ()) if p["identifier"] == rt[1:]), None)
                elem_ty = p["type"]
            else:
                prev_i = next(i for i, g in enumerate(owner_entry["fields"][:f_idx]) if g["identifier"] == rt)
                return self._empty_list_elem_rinfo_from_schema(owner_entry, prev_i, owner_entry["fields"][prev_i])
        else:
            elem_ty = f_def["type"]
        if elem_ty.startswith("{"):
            return {"tkind": "uninstantiated_pending"}
        return self._runtime_type_info_of(elem_ty)

    def _eval_path_runtime(self, segs, path_s12):
        cur = self.top_runtime_vals[segs[0]]
        schema_chain = path_s12["schema_chain"]

        for idx, seg in enumerate(segs[1:]):
            if cur["rkind"] == "empty_single":
                end_owner, end_f_idx, end_f_def = schema_chain[-1]
                if end_f_def["quantity"] == "列表":
                    elem_info = self._empty_list_elem_rinfo_from_schema(end_owner, end_f_idx, end_f_def)
                    return {"rkind": "list", "elem_info": elem_info, "items": []}
                return {"rkind": "empty_single"}

            if cur["rkind"] == "ref":
                _, cur = self._chase_ref(cur)
            cur = cur["fields"][seg]

        return cur

    def _eval_operand_runtime(self, v, path_cache):
        if "name" in v:
            key = tuple(v["name"])
            return self._eval_path_runtime(v["name"], path_cache[key])
        if "type" in v:
            ty = v["type"]
            t_str = ty["name"] + (f"@{ty['version']}" if "version" in ty else "")
            return {
                "rkind": "type_val",
                "type_info": {"tkind": "type"},
                "type_identity": t_str,
                "is_def_field": False,
            }
        if v["literal"] == "set":
            ek = v["value"]["element_kind"]
            base_ty = C.LITERAL_TYPE[ek]
            elem_texts = [S.gen_literal(ek, e) for e in v["value"]["elements"]]
            if ek == "text":
                # 统一表示法：普通文本值不带外层表达式引号
                elem_texts = [e["value"] for e in v["value"]["elements"]]
            return {
                "rkind": "set",
                "base": base_ty,
                "elements": elem_texts,
            }
        lk = v["literal"]
        base_ty = C.LITERAL_TYPE[lk]
        val_text = v["value"]["value"] if lk == "text" else S.gen_literal(lk, v["value"])
        return {
            "rkind": "value",
            "type_info": {"tkind": "value", "base": base_ty, "dyn_id": None, "ordered_opts": None},
            "value": val_text,
        }

    def _values_equal(self, lv, rv):
        """按规范二、4（E1–E3）与五、6 判断两个非空运行时值（含引用、类型、复合、列表、字面量）是否相等。"""
        l_is_ref = (lv["rkind"] == "ref")
        r_is_ref = (rv["rkind"] == "ref")
        if l_is_ref and r_is_ref:
            l_uid, _ = self._chase_ref(lv)
            r_uid, _ = self._chase_ref(rv)
            return l_uid == r_uid
        if l_is_ref:
            _, l_ult = self._chase_ref(lv)
            return self._values_equal(l_ult, rv)
        if r_is_ref:
            _, r_ult = self._chase_ref(rv)
            return self._values_equal(lv, r_ult)

        if lv["rkind"] == "type_val" and rv["rkind"] == "type_val":
            return lv["type_identity"] == rv["type_identity"]

        if lv["rkind"] == "value" and rv["rkind"] == "value":
            return lv["value"] == rv["value"]

        if lv["rkind"] == "list" and rv["rkind"] == "list":
            if len(lv["items"]) != len(rv["items"]):
                return False
            return all(self._values_equal(a, b) for a, b in zip(lv["items"], rv["items"]))

        if lv["rkind"] == "comp" and rv["rkind"] == "comp":
            if lv["type_info"]["comp_type"] != rv["type_info"]["comp_type"]:
                return False
            for fid, lf in lv["fields"].items():
                rf = rv["fields"][fid]
                l_emp = (lf["rkind"] == "empty_single")
                r_emp = (rf["rkind"] == "empty_single")
                if l_emp and r_emp:
                    continue
                if l_emp or r_emp:
                    return False
                if not self._values_equal(lf, rf):
                    return False
            return True

        return False

    def _eval_belongs_to_type(self, lv, type_rval):
        l_unwrapped = self._chase_ref(lv)[1] if lv["rkind"] == "ref" else lv
        target_id = type_rval["type_identity"]
        lt = l_unwrapped["type_info"]

        if target_id in SIX_VALUE_BUILTINS:
            return "成立" if (lt["tkind"] == "value" and lt["base"] == target_id) else "不成立"
        if target_id == "def/core/type_ref":
            return "不成立"
        if target_id in self.finalized_str_map or target_id in self.builtin_composites:
            return "成立" if (lt["tkind"] == "comp" and lt["comp_type"] == target_id) else "不成立"

        # target_id 是动态类型 dyn/...
        dspec = self.dyn_types[target_id]
        if dspec["kind"] == "composite_type":
            return "成立" if (lt["tkind"] == "comp" and lt["comp_type"] == target_id) else "不成立"

        # 动态值类型 value_type
        if lt["tkind"] == "value" and lt["dyn_id"] == target_id:
            return "成立"
        if lt["tkind"] != "value" or lt["base"] != dspec["base"]:
            return "不成立"

        val_str = l_unwrapped["value"]
        parts = []
        if dspec["options"]:
            parts.append("成立" if val_str in dspec["options"] else "不成立")
        if "min_value" in dspec:
            parts.append(_compare_order_values("不低于", dspec["base"], val_str, dspec["min_value"], None))
        if "max_value" in dspec:
            parts.append(_compare_order_values("不高于", dspec["base"], val_str, dspec["max_value"], None))
        return _logic_and(parts) if parts else "成立"

    def _eval_binary_condition(self, op, lv, rv):
        # 3.1 空单个值优先得 "因空不成立"（空列表 [] 不是空单个值）
        if lv["rkind"] == "empty_single" or rv["rkind"] == "empty_single":
            return "因空不成立"

        # 3.2 运行时取值待定实际类型相容性检查（DEC-20261220-01 第 4 条）与 3.3 具体值运算
        if op in ("等于", "不等于"):
            if lv["rkind"] == "list":
                le = lv["elem_info"]
                re_info = rv["elem_info"]
                if "value" in (le.get("tkind"), re_info.get("tkind")):
                    if le.get("tkind") != "value" or re_info.get("tkind") != "value" or le["base"] != re_info["base"]:
                        raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")
            else:
                lt = self._unwrapped_type_info(lv)
                rt = self._unwrapped_type_info(rv)
                if lt["tkind"] == "type" and rt["tkind"] == "type":
                    pass
                elif lt["tkind"] == "value" or rt["tkind"] == "value":
                    if lt["tkind"] != "value" or rt["tkind"] != "value" or lt["base"] != rt["base"]:
                        raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")
            eq = self._values_equal(lv, rv)
            if op == "等于":
                return "成立" if eq else "不成立"
            return "不成立" if eq else "成立"

        if op in ("属于", "不属于"):
            lt = self._unwrapped_type_info(lv)
            if rv["rkind"] == "set":
                if lt["tkind"] != "value" or lt["base"] != rv["base"]:
                    raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")
                l_unwrapped = self._chase_ref(lv)[1] if lv["rkind"] == "ref" else lv
                hit = l_unwrapped["value"] in rv["elements"]
                res = "成立" if hit else "不成立"
            elif rv["rkind"] == "list":
                re_info = rv["elem_info"]
                if lt["tkind"] == "value" or re_info.get("tkind") == "value":
                    if (lt["tkind"] != "value"
                            or re_info.get("tkind") != "value"
                            or lt["base"] != re_info["base"]):
                        raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")
                hit = any(self._values_equal(lv, it) for it in rv["items"])
                res = "成立" if hit else "不成立"
            else:
                r_unwrapped = self._chase_ref(rv)[1] if rv["rkind"] == "ref" else rv
                if r_unwrapped["rkind"] == "type_val":
                    res = self._eval_belongs_to_type(lv, r_unwrapped)
                else:
                    # 单个非类型值：右边必须是 time_span 且左边必须是 time_point
                    rt = r_unwrapped["type_info"]
                    if (rt["tkind"] != "value"
                            or rt["base"] != "def/core/time_span"
                            or lt["tkind"] != "value"
                            or lt["base"] != "def/core/time_point"):
                        raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")
                    l_unwrapped = self._chase_ref(lv)[1] if lv["rkind"] == "ref" else lv
                    span = L._time_span(r_unwrapped["value"])
                    tp_inst = _tp_instant_pair(l_unwrapped["value"])
                    s_inst = (span["start"]["date"], span["start"].get("time", "00:00"))
                    e_inst = (span["end"]["date"], span["end"].get("time", "23:59"))
                    res = "成立" if (s_inst <= tp_inst <= e_inst) else "不成立"

            return res if op == "属于" else _logic_not(res)

        # 不低于 / 不高于
        lt = self._unwrapped_type_info(lv)
        rt = self._unwrapped_type_info(rv)
        if lt["tkind"] != "value" or rt["tkind"] != "value":
            raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")

        if lt["ordered_opts"] is not None or rt["ordered_opts"] is not None:
            if lt["dyn_id"] is None or lt["dyn_id"] != rt["dyn_id"]:
                raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")
            ordered_opts = lt["ordered_opts"]
        else:
            if lt["base"] != rt["base"] or lt["base"] not in C.ORDERED:
                raise _EvalErr("EVAL_PENDING_TYPE_INCOMPATIBLE")
            ordered_opts = None

        l_unwrapped = self._chase_ref(lv)[1] if lv["rkind"] == "ref" else lv
        r_unwrapped = self._chase_ref(rv)[1] if rv["rkind"] == "ref" else rv
        return _compare_order_values(op, lt["base"], l_unwrapped["value"], r_unwrapped["value"], ordered_opts)

    def eval_ast(self, node, path_cache):
        """四值逻辑递归求值（且/或不短路跳过子式求值，确保不掩盖非空分支上的 EVAL_PENDING_TYPE_INCOMPATIBLE）。"""
        if "or" in node:
            sub_vals = [self.eval_ast(ch, path_cache) for ch in node["or"]]
            return _logic_or(sub_vals)
        if "and" in node:
            sub_vals = [self.eval_ast(ch, path_cache) for ch in node["and"]]
            return _logic_and(sub_vals)
        if "not" in node:
            return _logic_not(self.eval_ast(node["not"], path_cache))
        if "group" in node:
            return self.eval_ast(node["group"], path_cache)
        if "operand" in node:
            rv = self._eval_operand_runtime(node["operand"], path_cache)
            is_emp = (rv["rkind"] == "empty_single") or (rv["rkind"] == "list" and len(rv["items"]) == 0)
            if node["op"] == "为空":
                return "成立" if is_emp else "不成立"
            return "不成立" if is_emp else "成立"

        lv = self._eval_operand_runtime(node["left"], path_cache)
        rv = self._eval_operand_runtime(node["right"], path_cache)
        return self._eval_binary_condition(node["op"], lv, rv)


def eval_expression(inp):
    # 第 0 层：顶层非对象
    if not isinstance(inp, dict):
        return {"error": "FORMAT_STRUCTURE_INVALID"}

    # 第 1 层：① 空对象或直接属性值为 null/{}/[] -> ② 未知顶层键 -> ③ 缺必填键 -> ④ 可选顶层容器键类型
    if not inp:
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    for v in inp.values():
        if v is None or v == {} or v == []:
            return {"error": "FORMAT_STRUCTURE_INVALID"}
    allowed_top = {"expression", "types", "dynamic_types", "self_field", "bindings"}
    for k in inp:
        if k not in allowed_top:
            return {"error": "FORMAT_KEY_UNKNOWN"}
    if "expression" not in inp:
        return {"error": "FORMAT_KEY_MISSING"}
    if "types" in inp and not isinstance(inp["types"], list):
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    if "dynamic_types" in inp and not isinstance(inp["dynamic_types"], dict):
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    if "bindings" in inp and not isinstance(inp["bindings"], dict):
        return {"error": "FORMAT_STRUCTURE_INVALID"}

    # 第 2 层顶层标量参数：① expression 非字符串 -> ② self_field 非字符串或不合 lex.identifier
    expr_text = inp["expression"]
    if not isinstance(expr_text, str):
        return {"error": "FORMAT_VALUE_INVALID"}
    self_field = None
    if "self_field" in inp:
        sf = inp["self_field"]
        if not isinstance(sf, str) or "error" in L.identifier(sf):
            return {"error": "FORMAT_VALUE_INVALID"}
        self_field = sf

    # 第 2a 步：syntax.expression（含 "" -> EXPRESSION_INVALID）
    parsed = S.expression(expr_text)
    if "error" in parsed:
        return {"error": "EXPRESSION_INVALID"}
    ast = parsed["ok"]

    try:
        # 第 2b 步：types / dynamic_types / bindings / self_field 内部结构与字面量校验
        env = _EvalEnv(
            raw_types=inp.get("types", []),
            raw_dyn_types=inp.get("dynamic_types", {}),
            raw_bindings=inp.get("bindings", {}),
            self_field=self_field,
        )
        # 第 2c 步：整棵句法树 S11（EVAL_NAME_UNRESOLVED）与静态 S12（EVAL_TYPE_INVALID）
        path_cache = env.check_ast_s11_and_s12(ast)
        # 第 3 步：四值逻辑求值与运行时取值待定相容性（EVAL_PENDING_TYPE_INCOMPATIBLE）
        res_str = env.eval_ast(ast, path_cache)
    except _EvalErr as e:
        return {"error": e.code}

    return {"ok": OrderedDict([
        ("result", res_str),
        ("passed", res_str == "成立"),
    ])}


CAPABILITIES = {
    "eval.expression": eval_expression,
}


def run(capability, inp):
    if capability not in CAPABILITIES:
        raise ValueError(f"未知能力：{capability}")
    return CAPABILITIES[capability](inp)
