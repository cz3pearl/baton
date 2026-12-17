#!/usr/bin/env python3
"""链接与执行计划的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》五、1–3、五、4、五、7、五、8、五、10、五、11、五、12（G2、G3）、五、15、五、16 及第七部分（V2、V3、V6、V9、V10），
复用 reference_lex、reference_syntax、reference_model、reference_check、reference_db、reference_library，
实现阶段 3 全部 7 个 link.* 能力、baton-plan/1 快照生成与全层结构校验、前置 state 联合校验及后状态核对。
结果结构、错误码与快照格式见 docs/tests/README.md 第三节第 7 小节。
"""
from collections import OrderedDict
import copy
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "design", "types", "tools"))
sys.path.insert(0, os.path.join(HERE, "..", "..", "design", "db", "tools"))
import convert  # noqa: E402
import roundtrip as RT  # noqa: E402
import reference_check as C  # noqa: E402
import reference_db as DB  # noqa: E402
import reference_lex as L  # noqa: E402
import reference_library as LIB  # noqa: E402
import reference_model as M  # noqa: E402
import reference_syntax as S  # noqa: E402

CaseStateError = LIB.CaseStateError
FormatError = CaseStateError

DEFAULT_SAMPLES_DIR = os.path.normpath(os.path.join(HERE, "..", "..", "design", "types"))

EXEC_STATUSES = {"已创建", "已就绪", "执行中", "已结束"}
EXEC_OUTCOMES = {"完成", "未完成", "已作废"}
CORRUPTED_ALLOWED_CAPABILITIES = {"link.check", "link.prepare_execution"}
SIX_VALUE_BUILTINS = C.VALUE_BUILTINS - {"def/core/type_ref"}
ALLOWED_ARG_VALUE_BUILTINS = SIX_VALUE_BUILTINS | C.COMPONENTS

MAX_IDENT_LEN = 32
MAX_STAGE_LEN = 64

PLAN_TOP_KEYS = ["format", "entry_type", "static_types", "dynamic_slots", "type_plans"]
STATIC_TYPE_KEYS = ["type", "identifier", "version", "name", "deprecated"]
DYNAMIC_SLOT_KEYS = ["defined_at", "owner_type", "field", "definition_kind", "usages"]
SLOT_USAGE_KEYS = ["used_at", "owner_type", "field", "quantity", "source_path", "via_reference", "arguments"]
USAGE_ARG_KEYS = ["param", "value", "value_type", "value_quantity"]
TYPE_PLAN_KEYS = [
    "type", "identifier", "version", "name",
    "params", "field_order", "fields", "checks", "recursion_points", "dependencies",
]
PARAM_PLAN_KEYS = ["identifier", "quantity", "type", "passing_mode"]
FIELD_PLAN_KEYS = ["identifier", "quantity", "category", "value_kind", "target", "dynamic_source", "fill_mode"]
CHECK_PLAN_KEYS = ["at", "kind", "field", "scope", "form", "judge", "used_fields", "when"]
CHECK_WHEN_KEYS = ["trigger", "after_field", "condition"]
RECURSION_POINT_KEYS = ["at", "field", "kind", "target_type", "compare_with"]
DEPENDENCY_KEYS = ["kind", "from_kind", "from_field", "from_param", "from_path", "to_field", "to_param", "defined_at"]

DEP_KIND_RANK = {"动态类型": 0, "引用": 1, "传参": 2}


def _ensure_samples_dir():
    if M.SAMPLES_DIR is None:
        M.SAMPLES_DIR = DEFAULT_SAMPLES_DIR
    return M.SAMPLES_DIR


def _load_builtin_pkg():
    with open(os.path.join(_ensure_samples_dir(), "builtin.json"), encoding="utf-8") as fh:
        return json.load(fh, object_pairs_hook=OrderedDict)


class _FinalizedEntryChecker(C.Checker):
    """按已定稿条目自身锁定的 @版本 在 U 并集中核对单类型 S 组规则（不启用草稿级 V3 最新版本限制与整树 V6）。"""

    def __init__(self, target_entries, all_u_entries, builtin_pkg):
        super().__init__({"types": list(target_entries)}, all_u_entries, builtin_pkg)
        self.drafts = {}
        self.draft_obj_ids = set()

    def resolve(self, text, from_draft=True):
        return super().resolve(text, from_draft=False)


# =====================================================================
# baton-plan/1 快照全层结构与键序校验
# =====================================================================

def _check_plan_obj(d, full_order, required, allowed, where, strict_key_order):
    if not isinstance(d, dict):
        raise CaseStateError(f"{where}: 必须是对象")
    for k, v in d.items():
        if v is None:
            raise CaseStateError(f"{where}.{k}: 不能为 null")
    unknown = set(d.keys()) - allowed
    if unknown:
        raise CaseStateError(f"{where}: 含未知键 {sorted(unknown)}")
    missing = required - set(d.keys())
    if missing:
        raise CaseStateError(f"{where}: 缺少必填键 {sorted(missing)}")
    expected_order = [k for k in full_order if k in d]
    if strict_key_order and list(d.keys()) != expected_order:
        raise CaseStateError(f"{where}: 键顺序不合规范，实际 {list(d.keys())}，期望 {expected_order}")
    return OrderedDict((k, d[k]) for k in expected_order)


def _require_ident(val, where):
    if not isinstance(val, str) or "error" in L.identifier(val):
        raise CaseStateError(f"{where}: 标识符不合法 {val!r}")
    return val


def _require_versioned_static_type(val, where):
    if not isinstance(val, str):
        raise CaseStateError(f"{where}: 类型名必须是字符串 {val!r}")
    r = L.type_ref(val)
    if "error" in r or r["ok"]["kind"] != "static" or "version" not in r["ok"]:
        raise CaseStateError(f"{where}: 必须是带版本的静态类型名 {val!r}")
    return r["ok"]["name"], r["ok"]["version"]


def _require_text(val, where):
    try:
        M.text_ok(val)
    except M.Bad:
        raise CaseStateError(f"{where}: 文本不合法 {val!r}")
    return val


def _require_def_field_pos(val, where):
    if not isinstance(val, str):
        raise CaseStateError(f"{where}: 定义位置必须是字符串 {val!r}")
    r = L.def_position(val)
    if "error" in r:
        raise CaseStateError(f"{where}: 定义位置不合法 {val!r}")
    ok = r["ok"]
    t = ok["type"]
    m = ok.get("member", {})
    if t["kind"] != "static" or "version" not in t or "field" not in m or len(m) != 1:
        raise CaseStateError(f"{where}: 必须是带版本静态类型的字段定义位置 {val!r}")
    return val


def validate_plan_snapshot(plan, strict_key_order=True):
    """递归核对 baton-plan/1 顶层与全部 11 类子对象的键集合、规范键序、空数组策略与取值，返回规范化 OrderedDict。"""
    top = _check_plan_obj(
        plan, PLAN_TOP_KEYS, set(PLAN_TOP_KEYS), set(PLAN_TOP_KEYS), "plan", strict_key_order
    )
    if top["format"] != "baton-plan/1":
        raise CaseStateError(f"plan.format: 必须为 'baton-plan/1'，实际为 {top['format']!r}")
    _require_versioned_static_type(top["entry_type"], "plan.entry_type")

    for arr_key in ("static_types", "dynamic_slots", "type_plans"):
        if not isinstance(top[arr_key], list):
            raise CaseStateError(f"plan.{arr_key}: 必须是数组")

    # 1. static_types[*]
    out_static = []
    static_idents = []
    for idx, st in enumerate(top["static_types"]):
        where = f"plan.static_types[{idx}]"
        st_obj = _check_plan_obj(
            st, STATIC_TYPE_KEYS, set(STATIC_TYPE_KEYS), set(STATIC_TYPE_KEYS), where, strict_key_order
        )
        t_name, t_ver = _require_versioned_static_type(st_obj["type"], f"{where}.type")
        if not isinstance(st_obj["identifier"], str):
            raise CaseStateError(f"{where}.identifier: 必须是字符串")
        ri = L.type_ref(st_obj["identifier"])
        if "error" in ri or ri["ok"]["kind"] != "static" or "version" in ri["ok"]:
            raise CaseStateError(f"{where}.identifier: 必须是不带版本的静态类型全名")
        if not (isinstance(st_obj["version"], int) and not isinstance(st_obj["version"], bool)
                and 1 <= st_obj["version"] <= L.MAX_INT):
            raise CaseStateError(f"{where}.version: 版本号不合法")
        if st_obj["identifier"] != t_name or st_obj["version"] != t_ver:
            raise CaseStateError(f"{where}: type 与 identifier@version 不一致")
        _require_text(st_obj["name"], f"{where}.name")
        if not isinstance(st_obj["deprecated"], bool):
            raise CaseStateError(f"{where}.deprecated: 必须是布尔值")
        static_idents.append(st_obj["identifier"])
        out_static.append(st_obj)
    if static_idents != sorted(static_idents) or len(static_idents) != len(set(static_idents)):
        raise CaseStateError("plan.static_types: 必须按 identifier 严格升序排列且不重复")
    if not out_static:
        raise CaseStateError("plan.static_types: 不能为空（至少包含 entry_type）")
    static_type_set = {st["type"] for st in out_static}
    if top["entry_type"] not in static_type_set:
        raise CaseStateError(f"plan.entry_type: {top['entry_type']!r} 必须出现在 plan.static_types 中")

    # 2. dynamic_slots[*]
    out_slots = []
    prev_slot_owner = None
    for idx, sl in enumerate(top["dynamic_slots"]):
        where = f"plan.dynamic_slots[{idx}]"
        sl_obj = _check_plan_obj(
            sl, DYNAMIC_SLOT_KEYS, set(DYNAMIC_SLOT_KEYS), set(DYNAMIC_SLOT_KEYS), where, strict_key_order
        )
        owner_ident, _ = _require_versioned_static_type(sl_obj["owner_type"], f"{where}.owner_type")
        _require_ident(sl_obj["field"], f"{where}.field")
        if sl_obj["defined_at"] != f"{sl_obj['owner_type']}#{sl_obj['field']}":
            raise CaseStateError(f"{where}.defined_at: 必须等于 owner_type#field")
        if sl_obj["definition_kind"] not in ("值类型定义", "复合类型定义"):
            raise CaseStateError(f"{where}.definition_kind: 取值不合法 {sl_obj['definition_kind']!r}")
        if not isinstance(sl_obj["usages"], list):
            raise CaseStateError(f"{where}.usages: 必须是数组")
        if prev_slot_owner is not None and owner_ident < prev_slot_owner:
            raise CaseStateError("plan.dynamic_slots: 必须按 owner_type 的 identifier 升序排列")
        prev_slot_owner = owner_ident

        out_usages = []
        prev_usage_owner = None
        for uidx, u in enumerate(sl_obj["usages"]):
            uwhere = f"{where}.usages[{uidx}]"
            u_obj = _check_plan_obj(
                u, SLOT_USAGE_KEYS, set(SLOT_USAGE_KEYS), set(SLOT_USAGE_KEYS), uwhere, strict_key_order
            )
            u_owner_ident, _ = _require_versioned_static_type(u_obj["owner_type"], f"{uwhere}.owner_type")
            _require_ident(u_obj["field"], f"{uwhere}.field")
            if u_obj["used_at"] != f"{u_obj['owner_type']}#{u_obj['field']}":
                raise CaseStateError(f"{uwhere}.used_at: 必须等于 owner_type#field")
            if u_obj["quantity"] not in M.QUANTITY:
                raise CaseStateError(f"{uwhere}.quantity: 取值不合法 {u_obj['quantity']!r}")
            if not isinstance(u_obj["source_path"], list) or not u_obj["source_path"]:
                raise CaseStateError(f"{uwhere}.source_path: 必须是非空标识符数组")
            for sidx, seg in enumerate(u_obj["source_path"]):
                _require_ident(seg, f"{uwhere}.source_path[{sidx}]")
            if u_obj["source_path"][-1] != sl_obj["field"]:
                raise CaseStateError(f"{uwhere}.source_path: 末段必须等于槽位定义字段 {sl_obj['field']!r}")
            if not isinstance(u_obj["via_reference"], bool):
                raise CaseStateError(f"{uwhere}.via_reference: 必须是布尔值")
            if len(u_obj["source_path"]) == 1 and u_obj["via_reference"] is not False:
                raise CaseStateError(f"{uwhere}.via_reference: 单段路径不能为 true")
            if not isinstance(u_obj["arguments"], list):
                raise CaseStateError(f"{uwhere}.arguments: 必须是数组")
            if prev_usage_owner is not None and u_owner_ident < prev_usage_owner:
                raise CaseStateError(f"{where}.usages: 必须按使用处 owner_type 的 identifier 升序排列")
            prev_usage_owner = u_owner_ident

            out_args = []
            seen_u_params = set()
            for aidx, arg in enumerate(u_obj["arguments"]):
                awhere = f"{uwhere}.arguments[{aidx}]"
                a_obj = _check_plan_obj(
                    arg, USAGE_ARG_KEYS, set(USAGE_ARG_KEYS), set(USAGE_ARG_KEYS), awhere, strict_key_order
                )
                aparam = _require_ident(a_obj["param"], f"{awhere}.param")
                if aparam in seen_u_params:
                    raise CaseStateError(f"{awhere}.param: 同一使用处参数 {aparam!r} 传参重复")
                seen_u_params.add(aparam)
                if not isinstance(a_obj["value"], str) or "error" in S.arg_value(a_obj["value"]):
                    raise CaseStateError(f"{awhere}.value: 传参值不合句法 {a_obj['value']!r}")
                if not isinstance(a_obj["value_type"], str):
                    raise CaseStateError(f"{awhere}.value_type: 必须是字符串")
                vt = L.type_ref(a_obj["value_type"])
                if "error" in vt:
                    raise CaseStateError(f"{awhere}.value_type: 类型名不合法 {a_obj['value_type']!r}")
                vtk = vt["ok"]
                if vtk["kind"] == "builtin":
                    if vtk["name"] not in ALLOWED_ARG_VALUE_BUILTINS:
                        raise CaseStateError(
                            f"{awhere}.value_type: 内置类型须为 6 种内置值类型或 5 种内置定义部件复合类型之一"
                        )
                elif vtk["kind"] == "static" and "version" in vtk:
                    if a_obj["value_type"] not in static_type_set:
                        raise CaseStateError(
                            f"{awhere}.value_type: 静态复合类型 {a_obj['value_type']!r} 不在 plan.static_types 闭包中"
                        )
                else:
                    raise CaseStateError(f"{awhere}.value_type: 复合类型须写带版本静态类型名")
                if a_obj["value_quantity"] not in M.QUANTITY:
                    raise CaseStateError(f"{awhere}.value_quantity: 数量不合法")
                out_args.append(a_obj)
            u_obj["arguments"] = out_args
            out_usages.append(u_obj)
        sl_obj["usages"] = out_usages
        out_slots.append(sl_obj)

    # 3. type_plans[*]
    out_type_plans = []
    tp_idents = []
    for idx, tp in enumerate(top["type_plans"]):
        where = f"plan.type_plans[{idx}]"
        tp_obj = _check_plan_obj(
            tp, TYPE_PLAN_KEYS, set(TYPE_PLAN_KEYS), set(TYPE_PLAN_KEYS), where, strict_key_order
        )
        t_name, t_ver = _require_versioned_static_type(tp_obj["type"], f"{where}.type")
        if not isinstance(tp_obj["identifier"], str):
            raise CaseStateError(f"{where}.identifier: 必须是字符串")
        ri = L.type_ref(tp_obj["identifier"])
        if "error" in ri or ri["ok"]["kind"] != "static" or "version" in ri["ok"]:
            raise CaseStateError(f"{where}.identifier: 必须是不带版本的静态类型全名")
        if not (isinstance(tp_obj["version"], int) and not isinstance(tp_obj["version"], bool)
                and 1 <= tp_obj["version"] <= L.MAX_INT):
            raise CaseStateError(f"{where}.version: 版本号不合法")
        if tp_obj["identifier"] != t_name or tp_obj["version"] != t_ver:
            raise CaseStateError(f"{where}: type 与 identifier@version 不一致")
        _require_text(tp_obj["name"], f"{where}.name")
        tp_idents.append(tp_obj["identifier"])

        for arr_key in ("params", "field_order", "fields", "checks", "recursion_points", "dependencies"):
            if not isinstance(tp_obj[arr_key], list):
                raise CaseStateError(f"{where}.{arr_key}: 必须是数组")

        # params[*]
        out_params = []
        param_map = {}
        for pidx, pm in enumerate(tp_obj["params"]):
            pwhere = f"{where}.params[{pidx}]"
            pm_obj = _check_plan_obj(
                pm, PARAM_PLAN_KEYS, set(PARAM_PLAN_KEYS), set(PARAM_PLAN_KEYS), pwhere, strict_key_order
            )
            pid = _require_ident(pm_obj["identifier"], f"{pwhere}.identifier")
            if pid in param_map:
                raise CaseStateError(f"{pwhere}.identifier: 参数标识符重复 {pid!r}")
            if pm_obj["quantity"] not in M.QUANTITY:
                raise CaseStateError(f"{pwhere}.quantity: 取值不合法")
            if not isinstance(pm_obj["type"], str):
                raise CaseStateError(f"{pwhere}.type: 必须是字符串")
            pt = L.type_ref(pm_obj["type"])
            if "error" in pt or pt["ok"]["kind"] == "dynamic":
                raise CaseStateError(f"{pwhere}.type: 参数类型不合法 {pm_obj['type']!r}")
            if pt["ok"]["kind"] == "builtin":
                if pt["ok"]["name"] not in SIX_VALUE_BUILTINS:
                    raise CaseStateError(f"{pwhere}.type: 内置参数类型须为 6 种值类型之一 {pm_obj['type']!r}")
            else:
                if "version" not in pt["ok"]:
                    raise CaseStateError(f"{pwhere}.type: 静态参数类型须带版本号")
                if pm_obj["type"] not in static_type_set:
                    raise CaseStateError(f"{pwhere}.type: 静态参数类型 {pm_obj['type']!r} 不在 plan.static_types 闭包中")
            if pm_obj["passing_mode"] not in ("按值", "按引用"):
                raise CaseStateError(f"{pwhere}.passing_mode: 取值不合法 {pm_obj['passing_mode']!r}")
            if pm_obj["passing_mode"] == "按引用" and pm_obj["quantity"] != "列表":
                raise CaseStateError(f"{pwhere}.passing_mode: 非列表参数不能按引用传递")
            param_map[pid] = pm_obj
            out_params.append(pm_obj)
        tp_obj["params"] = out_params
        param_names = set(param_map.keys())

        # field_order
        field_order = tp_obj["field_order"]
        if not field_order:
            raise CaseStateError(f"{where}.field_order: 至少须包含 1 个字段")
        seen_fo = set()
        for fidx, fid in enumerate(field_order):
            _require_ident(fid, f"{where}.field_order[{fidx}]")
            if fid in seen_fo:
                raise CaseStateError(f"{where}.field_order: 字段标识符重复 {fid!r}")
            seen_fo.add(fid)
        fo_index = {fid: i for i, fid in enumerate(field_order)}

        # fields[*]
        out_fields = []
        last_fo_pos = -1
        for fidx, fd in enumerate(tp_obj["fields"]):
            fwhere = f"{where}.fields[{fidx}]"
            f_req = {"identifier", "quantity", "category", "value_kind", "target"}
            f_all = set(FIELD_PLAN_KEYS)
            fd_obj = _check_plan_obj(fd, FIELD_PLAN_KEYS, f_req, f_all, fwhere, strict_key_order)
            fid = _require_ident(fd_obj["identifier"], f"{fwhere}.identifier")
            if fid not in fo_index:
                raise CaseStateError(f"{fwhere}.identifier: {fid!r} 不在 field_order 中")
            if fo_index[fid] <= last_fo_pos:
                raise CaseStateError(f"{fwhere}: fields 未按 field_order 的 S4 顺序排列")
            last_fo_pos = fo_index[fid]
            if fd_obj["quantity"] not in M.QUANTITY:
                raise CaseStateError(f"{fwhere}.quantity: 取值不合法")
            cat = fd_obj["category"]
            vk = fd_obj["value_kind"]
            tgt = fd_obj["target"]
            if cat == "值或引用":
                if vk not in ("内置值类型", "引用", "动态值类型"):
                    raise CaseStateError(f"{fwhere}.value_kind: 与 category='值或引用' 不匹配 ({vk!r})")
            elif cat == "定义":
                if vk not in ("值类型定义", "复合类型定义"):
                    raise CaseStateError(f"{fwhere}.value_kind: 与 category='定义' 不匹配 ({vk!r})")
                if fd_obj["quantity"] != "必填":
                    raise CaseStateError(f"{fwhere}.quantity: 定义字段必须为 '必填'")
            elif cat == "复合":
                if vk not in ("静态复合类型", "动态复合类型"):
                    raise CaseStateError(f"{fwhere}.value_kind: 与 category='复合' 不匹配 ({vk!r})")
            else:
                raise CaseStateError(f"{fwhere}.category: 取值不合法 {cat!r}")

            need_dyn_src = vk in ("动态值类型", "动态复合类型")
            if ("dynamic_source" in fd_obj) != need_dyn_src:
                raise CaseStateError(f"{fwhere}.dynamic_source: 条件键出现与否不符合 value_kind={vk!r}")
            if need_dyn_src:
                _require_def_field_pos(fd_obj["dynamic_source"], f"{fwhere}.dynamic_source")

            need_fill = cat == "值或引用"
            if ("fill_mode" in fd_obj) != need_fill:
                raise CaseStateError(f"{fwhere}.fill_mode: 仅当 category=='值或引用' 时写出")
            if need_fill:
                fm = fd_obj["fill_mode"]
                if vk == "动态值类型" and fm != "运行时确定":
                    raise CaseStateError(f"{fwhere}.fill_mode: 动态值类型必须为 '运行时确定'")
                elif vk == "引用" and fm != "选择":
                    raise CaseStateError(f"{fwhere}.fill_mode: 引用字段必须为 '选择'")
                elif vk == "内置值类型" and fm not in ("选择", "抽取"):
                    raise CaseStateError(f"{fwhere}.fill_mode: 内置值类型必须为 '选择' 或 '抽取'")

            if not isinstance(tgt, str):
                raise CaseStateError(f"{fwhere}.target: 必须是字符串")
            if vk == "引用":
                if not re.fullmatch(rf"\$?{L.IDENT}", tgt):
                    raise CaseStateError(f"{fwhere}.target: 引用目标不合法 {tgt!r}")
                if tgt.startswith("$"):
                    pref = param_map.get(tgt[1:])
                    if pref is None or pref["quantity"] != "列表":
                        raise CaseStateError(f"{fwhere}.target: 引用目标 {tgt!r} 必须是本类型已声明的列表参数")
                else:
                    if tgt not in fo_index or fo_index[tgt] >= fo_index[fid]:
                        raise CaseStateError(f"{fwhere}.target: 引用目标 {tgt!r} 必须是排在本字段前面的本类型字段")
                    prev_fd = next((x for x in out_fields if x["identifier"] == tgt), None)
                    if prev_fd is None or prev_fd["quantity"] != "列表":
                        raise CaseStateError(f"{fwhere}.target: 被引用字段 {tgt!r} 必须是列表字段")
            elif vk in ("动态值类型", "动态复合类型"):
                rt = L.type_ref(tgt)
                if "error" in rt or rt["ok"]["kind"] != "dynamic":
                    raise CaseStateError(f"{fwhere}.target: 动态类型路径不合法 {tgt!r}")
                d_path = rt["ok"]["path"]
                if d_path[0] not in fo_index or fo_index[d_path[0]] >= fo_index[fid]:
                    raise CaseStateError(f"{fwhere}.target: 动态路径首段 {d_path[0]!r} 必须是排在本字段前面的字段")
                ds_owner, ds_field = fd_obj["dynamic_source"].split("#", 1)
                if ds_owner not in static_type_set:
                    raise CaseStateError(f"{fwhere}.dynamic_source: 所属类型 {ds_owner!r} 不在 plan.static_types 闭包中")
                if d_path[-1] != ds_field:
                    raise CaseStateError(
                        f"{fwhere}.target: 动态路径末段 {d_path[-1]!r} 与 dynamic_source 定义字段 {ds_field!r} 不一致"
                    )
            elif vk == "内置值类型":
                if tgt not in SIX_VALUE_BUILTINS:
                    raise CaseStateError(f"{fwhere}.target: 内置值类型不合法 {tgt!r}")
            elif vk == "值类型定义":
                if tgt != "def/core/value_type_def":
                    raise CaseStateError(f"{fwhere}.target: 必须为 def/core/value_type_def")
            elif vk == "复合类型定义":
                if tgt != "def/core/composite_type_def":
                    raise CaseStateError(f"{fwhere}.target: 必须为 def/core/composite_type_def")
            elif vk == "静态复合类型":
                _require_versioned_static_type(tgt, f"{fwhere}.target")
                if tgt not in static_type_set:
                    raise CaseStateError(f"{fwhere}.target: 静态复合类型 {tgt!r} 不在 plan.static_types 闭包中")
            out_fields.append(fd_obj)
        if [f["identifier"] for f in out_fields] != field_order:
            raise CaseStateError(f"{where}.fields: 必须与 field_order 按 S4 顺序完整对应，不得缺项或为空")
        tp_obj["fields"] = out_fields
        field_map = {f["identifier"]: f for f in out_fields}

        # checks[*]
        out_checks = []
        seen_type_check = False
        last_check_field_pos = -1
        field_check_seq = 0
        type_check_seq = 0
        for cidx, ck in enumerate(tp_obj["checks"]):
            cwhere = f"{where}.checks[{cidx}]"
            c_req = {"at", "kind", "scope", "form", "judge", "when"}
            ck_obj = _check_plan_obj(ck, CHECK_PLAN_KEYS, c_req, set(CHECK_PLAN_KEYS), cwhere, strict_key_order)
            kind = ck_obj["kind"]
            if kind not in ("字段校验", "类型校验"):
                raise CaseStateError(f"{cwhere}.kind: 取值不合法 {kind!r}")
            if ("field" in ck_obj) != (kind == "字段校验"):
                raise CaseStateError(f"{cwhere}.field: 仅当 kind=='字段校验' 时写出")
            if not isinstance(ck_obj["at"], str) or "error" in L.def_position(ck_obj["at"]):
                raise CaseStateError(f"{cwhere}.at: 定义位置不合法 {ck_obj['at']!r}")
            if kind == "字段校验":
                if seen_type_check:
                    raise CaseStateError(f"{cwhere}: 字段校验必须排在类型校验之前")
                cf = _require_ident(ck_obj["field"], f"{cwhere}.field")
                if cf not in fo_index:
                    raise CaseStateError(f"{cwhere}.field: {cf!r} 不在 field_order 中")
                cur_cf_pos = fo_index[cf]
                if cur_cf_pos < last_check_field_pos:
                    raise CaseStateError(f"{cwhere}: 字段校验未按 S4 字段顺序排列")
                if cur_cf_pos > last_check_field_pos:
                    last_check_field_pos = cur_cf_pos
                    field_check_seq = 1
                else:
                    field_check_seq += 1
                exp_at = f"{tp_obj['type']}#{cf}/字段校验{field_check_seq}"
                if ck_obj["at"] != exp_at:
                    raise CaseStateError(f"{cwhere}.at: 序号须从 1 连续递增，期望 {exp_at!r}，实际 {ck_obj['at']!r}")
                cf_plan = field_map[cf]
                if cf_plan["quantity"] == "列表":
                    if ck_obj["scope"] not in ("每项", "整体"):
                        raise CaseStateError(f"{cwhere}.scope: 列表字段校验的 scope 须为 '每项' 或 '整体'")
                else:
                    if ck_obj["scope"] != "本身":
                        raise CaseStateError(f"{cwhere}.scope: 非列表字段校验的 scope 须为 '本身'")
            else:
                seen_type_check = True
                type_check_seq += 1
                exp_at = f"{tp_obj['type']}#类型校验{type_check_seq}"
                if ck_obj["at"] != exp_at:
                    raise CaseStateError(f"{cwhere}.at: 序号须从 1 连续递增，期望 {exp_at!r}，实际 {ck_obj['at']!r}")
                if ck_obj["scope"] != "本身":
                    raise CaseStateError(f"{cwhere}.scope: 类型校验的 scope 必须恒为 '本身'")

            form = ck_obj["form"]
            if form not in M.FORM:
                raise CaseStateError(f"{cwhere}.form: 取值不合法 {form!r}")
            exp_judge = "系统" if form == "表达式" else "AI"
            if ck_obj["judge"] != exp_judge:
                raise CaseStateError(f"{cwhere}.judge: 期望 {exp_judge!r}，实际 {ck_obj['judge']!r}")

            if ("used_fields" in ck_obj) != (form == "表达式"):
                raise CaseStateError(f"{cwhere}.used_fields: 仅当 form=='表达式' 时写出")
            if form == "表达式":
                uf = ck_obj["used_fields"]
                if not isinstance(uf, list):
                    raise CaseStateError(f"{cwhere}.used_fields: 必须是数组")
                prev_uf_pos = -1
                for uidx, ufid in enumerate(uf):
                    _require_ident(ufid, f"{cwhere}.used_fields[{uidx}]")
                    if ufid not in fo_index or fo_index[ufid] <= prev_uf_pos:
                        raise CaseStateError(f"{cwhere}.used_fields: 须属于本类型字段并按 S4 严格升序去重")
                    if kind == "字段校验" and fo_index[ufid] > fo_index[ck_obj["field"]]:
                        raise CaseStateError(f"{cwhere}.used_fields: 字段校验不能引用排在本字段后面的字段")
                    prev_uf_pos = fo_index[ufid]

            w_obj = _check_plan_obj(
                ck_obj["when"], CHECK_WHEN_KEYS, {"trigger"}, set(CHECK_WHEN_KEYS),
                f"{cwhere}.when", strict_key_order
            )
            if not isinstance(w_obj["trigger"], str) or not w_obj["trigger"]:
                raise CaseStateError(f"{cwhere}.when.trigger: 必须是非空字符串")

            if kind == "字段校验":
                exp_after = ck_obj["field"]
                cf_plan = field_map[ck_obj["field"]]
                fcat = cf_plan["category"]
                fq = cf_plan["quantity"]
                cscope = ck_obj["scope"]
                if form == "表达式":
                    if fcat == "定义":
                        exp_trig = "本字段生成定义数据后立即判定"
                        exp_cond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"
                    elif fq == "列表" and cscope == "每项":
                        exp_trig = "本字段每项处理完毕后立即判定"
                        exp_cond = "当前项及用到的字段均已处理完毕且无待引导、受阻、暂缺"
                    else:
                        exp_trig = "本字段处理完毕后立即判定"
                        exp_cond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"
                else:
                    exp_cond = None
                    if fcat == "值或引用":
                        if cscope == "本身":
                            exp_trig = "内容通过类型检查之后"
                        elif cscope == "每项":
                            exp_trig = "每项内容通过类型检查之后"
                        else:
                            exp_trig = "全部项通过类型检查之后"
                    elif fcat == "复合":
                        if fq != "列表":
                            exp_trig = "定位出处之后、进入下层实例之前"
                        elif cscope == "整体":
                            exp_trig = "列项通过列全核验之后、进入下层实例之前"
                        else:
                            exp_trig = "列项通过列全核验之后、该项进入下层实例之前"
                    else:
                        exp_trig = "生成定义数据之后、静态语义检查之前"
            else:
                if form == "表达式":
                    exp_cond = "用到的字段均已处理完毕且无待引导、受阻、暂缺"
                    if ck_obj["used_fields"]:
                        exp_after = ck_obj["used_fields"][-1]
                        exp_trig = "字段就绪后立即判定"
                    else:
                        exp_after = None
                        exp_trig = "实例开始时立即判定"
                else:
                    exp_after = None
                    exp_cond = None
                    exp_trig = "全部字段处理完后、还原检查之前"

            if w_obj["trigger"] != exp_trig:
                raise CaseStateError(f"{cwhere}.when.trigger: 期望 {exp_trig!r}，实际 {w_obj['trigger']!r}")

            if exp_after is None:
                if "after_field" in w_obj:
                    raise CaseStateError(f"{cwhere}.when.after_field: 此分支不应写出 after_field")
            else:
                if w_obj.get("after_field") != exp_after:
                    raise CaseStateError(f"{cwhere}.when.after_field: 期望 {exp_after!r}，实际 {w_obj.get('after_field')!r}")

            if ("condition" in w_obj) != (form == "表达式"):
                raise CaseStateError(f"{cwhere}.when.condition: 仅当 form=='表达式' 时写出")
            if form == "表达式":
                if w_obj["condition"] != exp_cond:
                    raise CaseStateError(f"{cwhere}.when.condition: 期望 {exp_cond!r}，实际 {w_obj['condition']!r}")

            ck_obj["when"] = w_obj
            out_checks.append(ck_obj)
        tp_obj["checks"] = out_checks

        # recursion_points[*]
        out_rps = []
        last_rp_pos = -1
        for ridx, rp in enumerate(tp_obj["recursion_points"]):
            rwhere = f"{where}.recursion_points[{ridx}]"
            r_req = {"at", "field", "kind", "compare_with"}
            rp_obj = _check_plan_obj(
                rp, RECURSION_POINT_KEYS, r_req, set(RECURSION_POINT_KEYS), rwhere, strict_key_order
            )
            rf = _require_ident(rp_obj["field"], f"{rwhere}.field")
            if rf not in fo_index or fo_index[rf] <= last_rp_pos:
                raise CaseStateError(f"{rwhere}: 须属于本类型字段并按 S4 严格升序排列")
            last_rp_pos = fo_index[rf]
            if rp_obj["at"] != f"{tp_obj['type']}#{rf}":
                raise CaseStateError(f"{rwhere}.at: 必须等于 {tp_obj['type']}#{rf}")
            rk = rp_obj["kind"]
            if rk not in ("静态类型重入", "动态复合类型"):
                raise CaseStateError(f"{rwhere}.kind: 取值不合法 {rk!r}")
            if ("target_type" in rp_obj) != (rk == "静态类型重入"):
                raise CaseStateError(f"{rwhere}.target_type: 仅当 kind=='静态类型重入' 时写出")
            rf_plan = field_map[rf]
            if rk == "静态类型重入":
                _require_versioned_static_type(rp_obj["target_type"], f"{rwhere}.target_type")
                if rp_obj["target_type"] not in static_type_set:
                    raise CaseStateError(f"{rwhere}.target_type: {rp_obj['target_type']!r} 不在 plan.static_types 闭包中")
                if rf_plan["value_kind"] != "静态复合类型" or rf_plan["target"] != rp_obj["target_type"]:
                    raise CaseStateError(
                        f"{rwhere}: 静态类型重入须对应 value_kind=='静态复合类型' 且 target=={rp_obj['target_type']!r} 的字段"
                    )
                if rp_obj["compare_with"] != "该静态类型上一次出现的实例":
                    raise CaseStateError(f"{rwhere}.compare_with: 静态类型重入取值不对")
            else:
                if rf_plan["value_kind"] != "动态复合类型":
                    raise CaseStateError(f"{rwhere}: 动态复合类型递归点须对应 value_kind=='动态复合类型' 的字段")
                if rp_obj["compare_with"] != "路径上最近的动态复合类型实例":
                    raise CaseStateError(f"{rwhere}.compare_with: 动态复合类型取值不对")
            out_rps.append(rp_obj)
        tp_obj["recursion_points"] = out_rps

        # dependencies[*]
        out_deps = []
        last_dep_sort_key = (-1, -1)
        seen_arg_to_params = set()
        dyn_dep_fields = []
        ref_dep_fields = []
        for didx, dp in enumerate(tp_obj["dependencies"]):
            dwhere = f"{where}.dependencies[{didx}]"
            d_req = {"kind", "from_kind", "from_path", "to_field"}
            dp_obj = _check_plan_obj(
                dp, DEPENDENCY_KEYS, d_req, set(DEPENDENCY_KEYS), dwhere, strict_key_order
            )
            dk = dp_obj["kind"]
            if dk not in DEP_KIND_RANK:
                raise CaseStateError(f"{dwhere}.kind: 取值不合法 {dk!r}")
            fk = dp_obj["from_kind"]
            if fk not in ("字段", "参数"):
                raise CaseStateError(f"{dwhere}.from_kind: 取值不合法 {fk!r}")
            if dk == "动态类型" and fk != "字段":
                raise CaseStateError(f"{dwhere}.from_kind: 动态类型依赖的起点必须是字段")
            if ("from_field" in dp_obj) != (fk == "字段") or ("from_param" in dp_obj) != (fk == "参数"):
                raise CaseStateError(f"{dwhere}: from_field 与 from_param 必须按 from_kind 二选一")

            fp = dp_obj["from_path"]
            if not isinstance(fp, list) or not fp or not all(isinstance(s, str) for s in fp):
                raise CaseStateError(f"{dwhere}.from_path: 必须是非空字符串数组")
            if fk == "字段":
                ff = _require_ident(dp_obj["from_field"], f"{dwhere}.from_field")
                if ff not in fo_index:
                    raise CaseStateError(f"{dwhere}.from_field: {ff!r} 不在 field_order 中")
                if fp[0] != ff:
                    raise CaseStateError(f"{dwhere}.from_path[0]: 必须等于 from_field")
                for sidx, seg in enumerate(fp):
                    _require_ident(seg, f"{dwhere}.from_path[{sidx}]")
            else:
                fpm = _require_ident(dp_obj["from_param"], f"{dwhere}.from_param")
                if fpm not in param_names:
                    raise CaseStateError(f"{dwhere}.from_param: 参数 {fpm!r} 未在本类型 params 中声明")
                if fp[0] != f"${fpm}":
                    raise CaseStateError(f"{dwhere}.from_path[0]: 必须等于 '$'+from_param")
                for sidx, seg in enumerate(fp[1:], 1):
                    _require_ident(seg, f"{dwhere}.from_path[{sidx}]")
            if dk == "引用" and len(fp) != 1:
                raise CaseStateError(f"{dwhere}.from_path: 引用依赖路径只能有 1 段")

            tf = _require_ident(dp_obj["to_field"], f"{dwhere}.to_field")
            if tf not in fo_index:
                raise CaseStateError(f"{dwhere}.to_field: {tf!r} 不在 field_order 中")
            if fk == "字段" and fo_index[dp_obj["from_field"]] >= fo_index[tf]:
                raise CaseStateError(f"{dwhere}: 字段间依赖必须从前序字段指向后续字段")

            if ("to_param" in dp_obj) != (dk == "传参"):
                raise CaseStateError(f"{dwhere}.to_param: 仅当 kind=='传参' 时写出")
            if dk == "传参":
                tp_param = _require_ident(dp_obj["to_param"], f"{dwhere}.to_param")
                if (tf, tp_param) in seen_arg_to_params:
                    raise CaseStateError(f"{dwhere}.to_param: 同一字段对同一参数的传参依赖边重复")
                seen_arg_to_params.add((tf, tp_param))

            if ("defined_at" in dp_obj) != (dk == "动态类型"):
                raise CaseStateError(f"{dwhere}.defined_at: 仅当 kind=='动态类型' 时写出")
            if dk == "动态类型":
                _require_def_field_pos(dp_obj["defined_at"], f"{dwhere}.defined_at")

            cur_sort_key = (fo_index[tf], DEP_KIND_RANK[dk])
            if cur_sort_key < last_dep_sort_key or (dk != "传参" and cur_sort_key == last_dep_sort_key):
                raise CaseStateError(f"{dwhere}: dependencies 排序违反 (to_field S4序, 动态类型->引用->传参)")
            last_dep_sort_key = cur_sort_key

            tf_plan = field_map[tf]
            if dk == "动态类型":
                if tf_plan["value_kind"] not in ("动态值类型", "动态复合类型"):
                    raise CaseStateError(f"{dwhere}: 动态类型依赖的目标字段 {tf!r} 必须是动态类型字段")
                if dp_obj["defined_at"] != tf_plan["dynamic_source"]:
                    raise CaseStateError(f"{dwhere}.defined_at: 与目标字段 {tf!r} 的 dynamic_source 不一致")
                if "{" + ".".join(fp) + "}" != tf_plan["target"]:
                    raise CaseStateError(f"{dwhere}.from_path: 与目标字段 {tf!r} 的 target 不一致")
                dyn_dep_fields.append(tf)
            elif dk == "引用":
                if tf_plan["value_kind"] != "引用" or fp != [tf_plan["target"]]:
                    raise CaseStateError(f"{dwhere}: 引用依赖必须对应引用字段且 from_path 等于其 target")
                ref_dep_fields.append(tf)
            else:
                if tf_plan["value_kind"] not in ("静态复合类型", "动态复合类型"):
                    raise CaseStateError(f"{dwhere}: 传参依赖的目标字段 {tf!r} 必须是复合类型字段")
            out_deps.append(dp_obj)

        exp_dyn_dep_fields = [
            f["identifier"] for f in out_fields if f["value_kind"] in ("动态值类型", "动态复合类型")
        ]
        if dyn_dep_fields != exp_dyn_dep_fields:
            raise CaseStateError(f"{where}.dependencies: 动态类型字段与 '动态类型' 依赖边不完整对应")
        exp_ref_dep_fields = [f["identifier"] for f in out_fields if f["value_kind"] == "引用"]
        if ref_dep_fields != exp_ref_dep_fields:
            raise CaseStateError(f"{where}.dependencies: 引用字段与 '引用' 依赖边不完整对应")

        tp_obj["dependencies"] = out_deps
        out_type_plans.append(tp_obj)

    if tp_idents != sorted(tp_idents) or len(tp_idents) != len(set(tp_idents)):
        raise CaseStateError("plan.type_plans: 必须按 identifier 严格升序排列且不重复")

    # 4. 跨节结构自洽校验：type_plans <-> static_types、跨类型传参/递归点、dynamic_slots <-> type_plans
    if len(out_type_plans) != len(out_static):
        raise CaseStateError(
            f"plan.type_plans: 元素个数 ({len(out_type_plans)}) 必须与 plan.static_types ({len(out_static)}) 相等"
        )
    for idx, (st_obj, tp_obj) in enumerate(zip(out_static, out_type_plans)):
        st_head = (st_obj["type"], st_obj["identifier"], st_obj["version"], st_obj["name"])
        tp_head = (tp_obj["type"], tp_obj["identifier"], tp_obj["version"], tp_obj["name"])
        if tp_head != st_head:
            raise CaseStateError(
                f"plan.type_plans[{idx}]: 头部元数据 {tp_head!r} 与 plan.static_types[{idx}] {st_head!r} 不一致"
            )

    tp_by_type = {tp["type"]: tp for tp in out_type_plans}
    comp_edges_check = {}
    has_dyn_comp_check = {}
    for tp_obj in out_type_plans:
        f_map = {f["identifier"]: f for f in tp_obj["fields"]}
        comp_edges_check[tp_obj["type"]] = [
            f["target"] for f in tp_obj["fields"] if f["value_kind"] == "静态复合类型"
        ]
        has_dyn_comp_check[tp_obj["type"]] = any(
            f["value_kind"] == "动态复合类型" for f in tp_obj["fields"]
        )
        for didx, dp_obj in enumerate(tp_obj["dependencies"]):
            if dp_obj["kind"] == "传参":
                tfd = f_map[dp_obj["to_field"]]
                if tfd["value_kind"] == "静态复合类型":
                    target_tp = tp_by_type[tfd["target"]]
                    target_pnames = {p["identifier"] for p in target_tp["params"]}
                    if dp_obj["to_param"] not in target_pnames:
                        raise CaseStateError(
                            f"plan.type_plans({tp_obj['type']}).dependencies[{didx}].to_param: "
                            f"{dp_obj['to_param']!r} 不在目标类型 {tfd['target']} 的 params 中"
                        )

    def _can_reach_dyn_comp_check(start_type):
        seen = set()
        stack = [start_type]
        while stack:
            cur = stack.pop()
            if cur in seen:
                continue
            seen.add(cur)
            if has_dyn_comp_check.get(cur, False):
                return True
            for nxt in comp_edges_check.get(cur, ()):
                if nxt not in seen:
                    stack.append(nxt)
        return False

    entry_reaches_dyn_check = _can_reach_dyn_comp_check(top["entry_type"])
    for tp_obj in out_type_plans:
        expected_rps = []
        if entry_reaches_dyn_check:
            for f in tp_obj["fields"]:
                if f["value_kind"] == "动态复合类型":
                    expected_rps.append((f["identifier"], "动态复合类型", None))
                elif f["value_kind"] == "静态复合类型" and _can_reach_dyn_comp_check(f["target"]):
                    expected_rps.append((f["identifier"], "静态类型重入", f["target"]))
        actual_rps = [
            (rp["field"], rp["kind"], rp.get("target_type"))
            for rp in tp_obj["recursion_points"]
        ]
        if actual_rps != expected_rps:
            raise CaseStateError(
                f"plan.type_plans({tp_obj['type']}).recursion_points: "
                f"与闭包复合可达性不一致，实际 {actual_rps!r}，期望 {expected_rps!r}"
            )

    expected_defs = OrderedDict()
    for tp_obj in out_type_plans:
        for fidx, fd_obj in enumerate(tp_obj["fields"]):
            if fd_obj["category"] == "定义":
                def_at = f"{tp_obj['type']}#{fd_obj['identifier']}"
                expected_defs[def_at] = {
                    "order_key": (tp_obj["identifier"], fidx),
                    "owner_type": tp_obj["type"],
                    "field": fd_obj["identifier"],
                    "definition_kind": fd_obj["value_kind"],
                }

    expected_usages_by_slot = OrderedDict((k, []) for k in expected_defs)
    for tp_obj in out_type_plans:
        dep_arg_by_field = {}
        for dp_obj in tp_obj["dependencies"]:
            if dp_obj["kind"] == "传参":
                dep_arg_by_field.setdefault(dp_obj["to_field"], []).append(
                    (dp_obj["to_param"], dp_obj["from_path"])
                )
        for fidx, fd_obj in enumerate(tp_obj["fields"]):
            if "dynamic_source" in fd_obj:
                dsrc = fd_obj["dynamic_source"]
                if dsrc not in expected_defs:
                    raise CaseStateError(
                        f"plan.type_plans({tp_obj['type']}).fields({fd_obj['identifier']}).dynamic_source: "
                        f"{dsrc!r} 未对应 type_plans 中的定义字段"
                    )
                exp_def = expected_defs[dsrc]
                exp_vk = "动态值类型" if exp_def["definition_kind"] == "值类型定义" else "动态复合类型"
                if fd_obj["value_kind"] != exp_vk:
                    raise CaseStateError(
                        f"plan.type_plans({tp_obj['type']}).fields({fd_obj['identifier']}).value_kind: "
                        f"与槽位 {dsrc} 的 definition_kind={exp_def['definition_kind']!r} 不匹配"
                    )
                expected_usages_by_slot[dsrc].append({
                    "used_at": f"{tp_obj['type']}#{fd_obj['identifier']}",
                    "order_key": (tp_obj["identifier"], fidx),
                    "owner_type": tp_obj["type"],
                    "field": fd_obj["identifier"],
                    "quantity": fd_obj["quantity"],
                    "source_path": fd_obj["target"][1:-1].split("."),
                    "dep_name_args": dep_arg_by_field.get(fd_obj["identifier"], []),
                })

    seen_slot_defs = set()
    prev_slot_order_key = None
    for sidx, sl_obj in enumerate(out_slots):
        swhere = f"plan.dynamic_slots[{sidx}]"
        def_at = sl_obj["defined_at"]
        if def_at in seen_slot_defs:
            raise CaseStateError(f"{swhere}.defined_at: 动态槽位重复 {def_at!r}")
        seen_slot_defs.add(def_at)
        if def_at not in expected_defs:
            raise CaseStateError(f"{swhere}.defined_at: {def_at!r} 未对应 type_plans 中的定义字段")
        exp_def = expected_defs[def_at]
        if (sl_obj["owner_type"] != exp_def["owner_type"]
                or sl_obj["field"] != exp_def["field"]
                or sl_obj["definition_kind"] != exp_def["definition_kind"]):
            raise CaseStateError(f"{swhere}: 槽位 owner_type/field/definition_kind 与所属 type_plan 定义字段不一致")
        if prev_slot_order_key is not None and exp_def["order_key"] <= prev_slot_order_key:
            raise CaseStateError(f"{swhere}: dynamic_slots 未按 (owner_identifier, S4 字段序) 严格升序排列")
        prev_slot_order_key = exp_def["order_key"]

    if [s["defined_at"] for s in out_slots] != list(expected_defs.keys()):
        raise CaseStateError("plan.dynamic_slots: 槽位集合或顺序与 type_plans 中全部定义字段不一致")

    for sidx, sl_obj in enumerate(out_slots):
        swhere = f"plan.dynamic_slots[{sidx}]"
        def_at = sl_obj["defined_at"]
        exp_ulist = expected_usages_by_slot[def_at]
        exp_umap = {eu["used_at"]: eu for eu in exp_ulist}
        seen_used_at = set()
        prev_usage_order_key = None
        for uidx, u_obj in enumerate(sl_obj["usages"]):
            uwhere = f"{swhere}.usages[{uidx}]"
            uat = u_obj["used_at"]
            if uat in seen_used_at:
                raise CaseStateError(f"{uwhere}.used_at: 使用处重复 {uat!r}")
            seen_used_at.add(uat)
            if uat not in exp_umap:
                raise CaseStateError(f"{uwhere}.used_at: {uat!r} 未对应引用槽位 {def_at!r} 的动态字段")
            eu = exp_umap[uat]
            if (u_obj["owner_type"] != eu["owner_type"]
                    or u_obj["field"] != eu["field"]
                    or u_obj["quantity"] != eu["quantity"]
                    or u_obj["source_path"] != eu["source_path"]):
                raise CaseStateError(f"{uwhere}: 使用处元数据与所属 type_plan 字段不一致")
            if prev_usage_order_key is not None and eu["order_key"] <= prev_usage_order_key:
                raise CaseStateError(f"{uwhere}: usages 未按 (owner_identifier, S4 字段序) 严格升序排列")
            prev_usage_order_key = eu["order_key"]
            if sl_obj["definition_kind"] == "值类型定义":
                if u_obj["arguments"]:
                    raise CaseStateError(f"{uwhere}.arguments: 动态值类型使用处不能带传参")
            else:
                usage_name_args = []
                for a_obj in u_obj["arguments"]:
                    av = S.arg_value(a_obj["value"])["ok"]
                    if "name" in av:
                        usage_name_args.append((a_obj["param"], av["name"]))
                if usage_name_args != eu["dep_name_args"]:
                    raise CaseStateError(
                        f"{uwhere}.arguments: 名字传参与所属 type_plan 的传参 dependencies 不一致"
                    )
        if [u["used_at"] for u in sl_obj["usages"]] != [eu["used_at"] for eu in exp_ulist]:
            raise CaseStateError(f"{swhere}.usages: 使用处集合或顺序与 type_plans 中引用该槽位的字段不一致")

    return OrderedDict([
        ("format", "baton-plan/1"),
        ("entry_type", top["entry_type"]),
        ("static_types", out_static),
        ("dynamic_slots", out_slots),
        ("type_plans", out_type_plans),
    ])


# =====================================================================
# 3.2 依赖树解析与 L1、L2 校验
# =====================================================================

def _format_static_type_summary(entry):
    ident = entry["identifier"]
    ver = entry["version"]
    return OrderedDict([
        ("type", f"{ident}@{ver}"),
        ("identifier", ident),
        ("version", ver),
        ("name", entry["name"]),
        ("deprecated", bool(entry.get("deprecated", False))),
    ])


def resolve_and_check_tree(runtime, entry_type_text):
    """解析入口定稿版本的 V2 依赖树并检查 L1、L2。
    返回 (resolved_entries_sorted_by_identifier, problems_sorted_and_deduped)。
    """
    parsed = L.type_ref(entry_type_text)["ok"]
    entry_key = (parsed["name"], parsed["version"])
    finals_map = {(e["identifier"], e["version"]): e for e in runtime.finalized}

    if entry_key not in finals_map:
        prob = OrderedDict([
            ("rule", "L1"),
            ("kind", "版本不可用"),
            ("at", entry_type_text),
            ("target", entry_type_text),
            ("hand_to", "设计"),
            ("outcome", "执行未开始"),
        ])
        return [], [prob]

    visited = set()
    stack = [entry_key]
    l1_seen = set()
    l1_problems = []

    def add_l1(at_pos, target_text):
        key = (at_pos, target_text)
        if key not in l1_seen:
            l1_seen.add(key)
            l1_problems.append(OrderedDict([
                ("rule", "L1"),
                ("kind", "版本不可用"),
                ("at", at_pos),
                ("target", target_text),
                ("hand_to", "设计"),
                ("outcome", "执行未开始"),
            ]))

    while stack:
        cur_key = stack.pop()
        if cur_key in visited:
            continue
        visited.add(cur_key)
        entry = finals_map[cur_key]
        owner_label = f"{cur_key[0]}@{cur_key[1]}"
        for member, ty in C._member_types(None, entry):
            at_pos = f"{owner_label}#{member}"
            r = L.type_ref(ty)
            if "error" in r or r["ok"]["kind"] == "dynamic":
                add_l1(at_pos, ty)
                continue
            tok = r["ok"]
            if tok["kind"] == "builtin":
                if tok["name"] not in runtime.builtin_names:
                    add_l1(at_pos, ty)
                continue
            if "version" not in tok:
                add_l1(at_pos, ty)
                continue
            dep_key = (tok["name"], tok["version"])
            if dep_key not in finals_map:
                add_l1(at_pos, ty)
            elif dep_key not in visited:
                stack.append(dep_key)

    versions_by_ident = {}
    for ident, ver in visited:
        versions_by_ident.setdefault(ident, set()).add(ver)

    l2_problems = []
    for ident in sorted(versions_by_ident):
        vers = sorted(versions_by_ident[ident])
        if len(vers) >= 2:
            l2_problems.append(OrderedDict([
                ("rule", "L2"),
                ("kind", "版本冲突"),
                ("at", entry_type_text),
                ("conflict_type", ident),
                ("versions", vers),
                ("hand_to", "设计"),
                ("outcome", "执行未开始"),
            ]))

    problems = sorted(
        l1_problems + l2_problems,
        key=lambda p: (p["rule"], p["at"], p.get("target") or p.get("conflict_type")),
    )
    if problems:
        return [], problems

    resolved_entries = [finals_map[k] for k in sorted(visited, key=lambda kv: kv[0])]
    return resolved_entries, []


# =====================================================================
# 3.3 执行计划（baton-plan/1）7 项内容精确推导
# =====================================================================

def _compute_tree_byref(helper, resolved_entries):
    """在依赖树全部已定稿静态类型上按 S10 自下而上不动点计算按引用传递参数集合。"""
    entries = {("final", e["identifier"], e["version"]): e for e in resolved_entries}
    byref = {k: set() for k in entries}
    changed = True
    while changed:
        changed = False
        for k, e in entries.items():
            list_params = {p["identifier"] for p in C.firsts(e.get("params", [])) if p["quantity"] == "列表"}
            for f in C.firsts(e["fields"]):
                rt = f.get("ref_target", "")
                if rt.startswith("$") and rt[1:] in list_params and rt[1:] not in byref[k]:
                    byref[k].add(rt[1:])
                    changed = True
                tgt = (helper.resolve(f["type"], from_draft=False)
                       if "type" in f and not f["type"].startswith("{") else None)
                passed = [a["param"] for a in f.get("arguments", [])]
                for a in f.get("arguments", []):
                    if passed.count(a["param"]) > 1:
                        continue
                    m = re.fullmatch(r"\{\$([a-z][a-z0-9_]*)\}", a["value"])
                    if (m and m.group(1) in list_params and tgt in byref
                            and a["param"] in byref[tgt] and m.group(1) not in byref[k]):
                        byref[k].add(m.group(1))
                        changed = True
    return byref


def _resolve_dynamic_field_target(helper, owner_entry, field_idx, type_text):
    """沿 S16 路径解析 {seg_1...seg_m} 指向的定义字段槽位及是否经过引用字段。"""
    segs = type_text[1:-1].split(".")
    cur = next(g for g in owner_entry["fields"][:field_idx] if g["identifier"] == segs[0])
    owner = owner_entry
    via_ref = False
    for seg in segs[1:]:
        if "ref_target" in cur:
            via_ref = True
        sub = helper.sub_entry(owner, cur)
        assert sub is not None and sub is not C.UNKNOWN, f"S16 动态路径解析失败：{owner_entry['identifier']} {type_text}"
        cur = next(g for g in sub["fields"] if g["identifier"] == seg)
        owner = sub
    defined_owner = f"{owner['identifier']}@{owner['version']}"
    defined_at = f"{defined_owner}#{cur['identifier']}"
    return defined_at, cur["type"], segs, via_ref


def _is_belongs_to_set_expr(field_ident, check_obj):
    """五、8 与 DEC-20261216-02：剥去最外层任意多层括号后根结点恰好为 {本字段} 属于 {集合字面量}。"""
    if check_obj["form"] != "表达式" or check_obj["scope"] not in ("本身", "每项"):
        return False
    r = S.expression(check_obj["content"])
    if "error" in r:
        return False
    node = r["ok"]
    while isinstance(node, dict) and "group" in node:
        node = node["group"]
    return (
        isinstance(node, dict)
        and node.get("op") == "属于"
        and node.get("left") == {"name": [field_ident]}
        and isinstance(node.get("right"), dict)
        and node["right"].get("literal") == "set"
    )


def _extract_used_fields_s4(expr_text, field_order):
    """从表达式句法树提取用到的本类型字段（不含 $参数 与文本字面量引号内文字），按 S4 去重排列。"""
    ast = S.expression(expr_text)["ok"]
    referenced = set()

    def walk(x):
        if isinstance(x, dict):
            if "name" in x and isinstance(x["name"], list):
                head = x["name"][0]
                if not head.startswith("$"):
                    referenced.add(head)
            for v in x.values():
                walk(v)
        elif isinstance(x, list):
            for v in x:
                walk(v)

    walk(ast)
    return [fid for fid in field_order if fid in referenced]


def _format_resolved_type(ra):
    kind, name, ver = ra
    if kind == "value":
        assert name in SIX_VALUE_BUILTINS, f"意外的内置值类型传参解析结果：{ra}"
        return name
    if kind == "builtin":
        assert name in C.COMPONENTS, f"意外的内置复合传参解析结果：{ra}"
        return name
    if kind == "final":
        return f"{name}@{ver}"
    raise AssertionError(f"意外的传参值类型解析结果：{ra}")


def build_execution_plan(runtime, entry_type_text, resolved_entries):
    """对已通过 L1、L2 的依赖树（按 identifier 升序排列的定稿版本列表）生成 baton-plan/1 快照。"""
    builtin_pkg = _load_builtin_pkg()
    helper = _FinalizedEntryChecker([], resolved_entries, builtin_pkg)
    byref_map = _compute_tree_byref(helper, resolved_entries)

    static_types = [_format_static_type_summary(e) for e in resolved_entries]

    # 先按 (owner_identifier, 定义字段 S4 序号) 建立全部动态定义槽位（含无使用处的空槽位）
    slot_map = OrderedDict()
    for e in resolved_entries:
        owner_label = f"{e['identifier']}@{e['version']}"
        for f in e["fields"]:
            ft = f.get("type")
            if ft in C.DEF_TYPES:
                defined_at = f"{owner_label}#{f['identifier']}"
                def_kind = "值类型定义" if ft == "def/core/value_type_def" else "复合类型定义"
                slot_map[defined_at] = OrderedDict([
                    ("defined_at", defined_at),
                    ("owner_type", owner_label),
                    ("field", f["identifier"]),
                    ("definition_kind", def_kind),
                    ("usages", []),
                ])

    # 第一遍：为每个类型推导 params、field_order、fields、checks、dependencies，并填充 dynamic_slots[*].usages
    per_type_raw = OrderedDict()
    comp_edges = {}
    has_dyn_comp = {}

    for e in resolved_entries:
        ident = e["identifier"]
        ver = e["version"]
        tp_label = f"{ident}@{ver}"
        fin_key = ("final", ident, ver)

        # 1. 参数传递方式（S10）
        params_out = []
        for p in e.get("params", []):
            mode = "按引用" if p["identifier"] in byref_map[fin_key] else "按值"
            params_out.append(OrderedDict([
                ("identifier", p["identifier"]),
                ("quantity", p["quantity"]),
                ("type", p["type"]),
                ("passing_mode", mode),
            ]))

        # 2. 字段处理顺序（S4）
        field_order = [f["identifier"] for f in e["fields"]]

        # 3 & 5 & 7. 字段类别/填写方式、动态槽位使用处、重生成依赖边
        fields_out = []
        field_cat_by_id = {}
        deps_out = []
        cur_comp_targets = []
        cur_has_dyn_comp = False

        for fidx, f in enumerate(e["fields"]):
            fid = f["identifier"]
            fq = f["quantity"]
            dyn_source = None
            fill_mode = None

            if "ref_target" in f:
                cat = "值或引用"
                vk = "引用"
                target = f["ref_target"]
                fill_mode = "选择"
            else:
                ft = f["type"]
                if ft.startswith("{"):
                    defined_at, def_type, segs, via_ref = _resolve_dynamic_field_target(helper, e, fidx, ft)
                    dyn_source = defined_at
                    target = ft
                    if def_type == "def/core/value_type_def":
                        cat = "值或引用"
                        vk = "动态值类型"
                        fill_mode = "运行时确定"
                    else:
                        cat = "复合"
                        vk = "动态复合类型"
                        cur_has_dyn_comp = True

                    arg_plans = []
                    for a in f.get("arguments", []):
                        ra, aq = helper.source(e, fidx, a["value"])
                        arg_plans.append(OrderedDict([
                            ("param", a["param"]),
                            ("value", a["value"]),
                            ("value_type", _format_resolved_type(ra)),
                            ("value_quantity", aq),
                        ]))
                    slot_map[defined_at]["usages"].append(OrderedDict([
                        ("used_at", f"{tp_label}#{fid}"),
                        ("owner_type", tp_label),
                        ("field", fid),
                        ("quantity", fq),
                        ("source_path", segs),
                        ("via_reference", via_ref),
                        ("arguments", arg_plans),
                    ]))
                elif ft in SIX_VALUE_BUILTINS:
                    cat = "值或引用"
                    vk = "内置值类型"
                    target = ft
                    if ft == "def/core/boolean" or any(
                        _is_belongs_to_set_expr(fid, c) for c in f.get("field_checks", [])
                    ):
                        fill_mode = "选择"
                    else:
                        fill_mode = "抽取"
                elif ft == "def/core/value_type_def":
                    cat = "定义"
                    vk = "值类型定义"
                    target = ft
                elif ft == "def/core/composite_type_def":
                    cat = "定义"
                    vk = "复合类型定义"
                    target = ft
                else:
                    cat = "复合"
                    vk = "静态复合类型"
                    target = ft
                    cur_comp_targets.append(ft)

            field_cat_by_id[fid] = cat
            f_item = OrderedDict([
                ("identifier", fid),
                ("quantity", fq),
                ("category", cat),
                ("value_kind", vk),
                ("target", target),
            ])
            if dyn_source is not None:
                f_item["dynamic_source"] = dyn_source
            if fill_mode is not None:
                f_item["fill_mode"] = fill_mode
            fields_out.append(f_item)

            # 同一 to_field 的重生成依赖边严格按：动态类型 -> 引用 -> 传参（按 arguments 定义序）
            if dyn_source is not None:
                d_segs = f["type"][1:-1].split(".")
                deps_out.append(OrderedDict([
                    ("kind", "动态类型"),
                    ("from_kind", "字段"),
                    ("from_field", d_segs[0]),
                    ("from_path", d_segs),
                    ("to_field", fid),
                    ("defined_at", dyn_source),
                ]))
            if "ref_target" in f:
                rt = f["ref_target"]
                if rt.startswith("$"):
                    deps_out.append(OrderedDict([
                        ("kind", "引用"),
                        ("from_kind", "参数"),
                        ("from_param", rt[1:]),
                        ("from_path", [rt]),
                        ("to_field", fid),
                    ]))
                else:
                    deps_out.append(OrderedDict([
                        ("kind", "引用"),
                        ("from_kind", "字段"),
                        ("from_field", rt),
                        ("from_path", [rt]),
                        ("to_field", fid),
                    ]))
            for a in f.get("arguments", []):
                parsed_arg = S.arg_value(a["value"])["ok"]
                if "name" in parsed_arg:
                    asegs = parsed_arg["name"]
                    if asegs[0].startswith("$"):
                        deps_out.append(OrderedDict([
                            ("kind", "传参"),
                            ("from_kind", "参数"),
                            ("from_param", asegs[0][1:]),
                            ("from_path", asegs),
                            ("to_field", fid),
                            ("to_param", a["param"]),
                        ]))
                    else:
                        deps_out.append(OrderedDict([
                            ("kind", "传参"),
                            ("from_kind", "字段"),
                            ("from_field", asegs[0]),
                            ("from_path", asegs),
                            ("to_field", fid),
                            ("to_param", a["param"]),
                        ]))

        comp_edges[tp_label] = cur_comp_targets
        has_dyn_comp[tp_label] = cur_has_dyn_comp

        # 4. 校验由谁判、何时判（先按 S4 字段序排 field_checks，再排 type_checks）
        checks_out = []
        for f in e["fields"]:
            fid = f["identifier"]
            fq = f["quantity"]
            fcat = field_cat_by_id[fid]
            for cidx, c in enumerate(f.get("field_checks", []), 1):
                cform = c["form"]
                cscope = c["scope"]
                at_pos = f"{tp_label}#{fid}/字段校验{cidx}"
                if cform == "表达式":
                    uf = _extract_used_fields_s4(c["content"], field_order)
                    if fcat == "定义":
                        trig = "本字段生成定义数据后立即判定"
                        cond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"
                    elif fq == "列表" and cscope == "每项":
                        trig = "本字段每项处理完毕后立即判定"
                        cond = "当前项及用到的字段均已处理完毕且无待引导、受阻、暂缺"
                    else:
                        trig = "本字段处理完毕后立即判定"
                        cond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"
                    when_obj = OrderedDict([
                        ("trigger", trig),
                        ("after_field", fid),
                        ("condition", cond),
                    ])
                    checks_out.append(OrderedDict([
                        ("at", at_pos),
                        ("kind", "字段校验"),
                        ("field", fid),
                        ("scope", cscope),
                        ("form", "表达式"),
                        ("judge", "系统"),
                        ("used_fields", uf),
                        ("when", when_obj),
                    ]))
                else:
                    if fcat == "值或引用":
                        if cscope == "本身":
                            trig = "内容通过类型检查之后"
                        elif cscope == "每项":
                            trig = "每项内容通过类型检查之后"
                        else:
                            trig = "全部项通过类型检查之后"
                    elif fcat == "复合":
                        if fq != "列表":
                            trig = "定位出处之后、进入下层实例之前"
                        elif cscope == "整体":
                            trig = "列项通过列全核验之后、进入下层实例之前"
                        else:
                            trig = "列项通过列全核验之后、该项进入下层实例之前"
                    else:
                        trig = "生成定义数据之后、静态语义检查之前"
                    when_obj = OrderedDict([
                        ("trigger", trig),
                        ("after_field", fid),
                    ])
                    checks_out.append(OrderedDict([
                        ("at", at_pos),
                        ("kind", "字段校验"),
                        ("field", fid),
                        ("scope", cscope),
                        ("form", "自然语言"),
                        ("judge", "AI"),
                        ("when", when_obj),
                    ]))

        for cidx, c in enumerate(e.get("type_checks", []), 1):
            cform = c["form"]
            at_pos = f"{tp_label}#类型校验{cidx}"
            if cform == "表达式":
                uf = _extract_used_fields_s4(c["content"], field_order)
                if uf:
                    when_obj = OrderedDict([
                        ("trigger", "字段就绪后立即判定"),
                        ("after_field", uf[-1]),
                        ("condition", "用到的字段均已处理完毕且无待引导、受阻、暂缺"),
                    ])
                else:
                    when_obj = OrderedDict([
                        ("trigger", "实例开始时立即判定"),
                        ("condition", "用到的字段均已处理完毕且无待引导、受阻、暂缺"),
                    ])
                checks_out.append(OrderedDict([
                    ("at", at_pos),
                    ("kind", "类型校验"),
                    ("scope", "本身"),
                    ("form", "表达式"),
                    ("judge", "系统"),
                    ("used_fields", uf),
                    ("when", when_obj),
                ]))
            else:
                when_obj = OrderedDict([
                    ("trigger", "全部字段处理完后、还原检查之前"),
                ])
                checks_out.append(OrderedDict([
                    ("at", at_pos),
                    ("kind", "类型校验"),
                    ("scope", "本身"),
                    ("form", "自然语言"),
                    ("judge", "AI"),
                    ("when", when_obj),
                ]))

        per_type_raw[tp_label] = (e, params_out, field_order, fields_out, checks_out, deps_out)

    # 6. 可能的递归点（G_comp 与 CanReachDynComp 充要判定）
    def can_reach_dyn_comp(start_label):
        seen = set()
        stack = [start_label]
        while stack:
            cur = stack.pop()
            if cur in seen:
                continue
            seen.add(cur)
            if has_dyn_comp.get(cur, False):
                return True
            for nxt in comp_edges.get(cur, ()):
                if nxt not in seen:
                    stack.append(nxt)
        return False

    entry_reaches_dyn = can_reach_dyn_comp(entry_type_text)

    type_plans = []
    for tp_label, (e, params_out, field_order, fields_out, checks_out, deps_out) in per_type_raw.items():
        rps_out = []
        if entry_reaches_dyn:
            for fp in fields_out:
                f_id = fp["identifier"]
                f_vk = fp["value_kind"]
                if f_vk == "动态复合类型":
                    rps_out.append(OrderedDict([
                        ("at", f"{tp_label}#{f_id}"),
                        ("field", f_id),
                        ("kind", "动态复合类型"),
                        ("compare_with", "路径上最近的动态复合类型实例"),
                    ]))
                elif f_vk == "静态复合类型" and can_reach_dyn_comp(fp["target"]):
                    rps_out.append(OrderedDict([
                        ("at", f"{tp_label}#{f_id}"),
                        ("field", f_id),
                        ("kind", "静态类型重入"),
                        ("target_type", fp["target"]),
                        ("compare_with", "该静态类型上一次出现的实例"),
                    ]))

        type_plans.append(OrderedDict([
            ("type", tp_label),
            ("identifier", e["identifier"]),
            ("version", e["version"]),
            ("name", e["name"]),
            ("params", params_out),
            ("field_order", field_order),
            ("fields", fields_out),
            ("checks", checks_out),
            ("recursion_points", rps_out),
            ("dependencies", deps_out),
        ]))

    plan = OrderedDict([
        ("format", "baton-plan/1"),
        ("entry_type", entry_type_text),
        ("static_types", static_types),
        ("dynamic_slots", list(slot_map.values())),
        ("type_plans", type_plans),
    ])
    return validate_plan_snapshot(plan, strict_key_order=True)


# =====================================================================
# LinkRuntime 与 7 个 link.* 能力
# =====================================================================

def _check_body_layer1(body, required, optional, allow_empty=False, has_state=False):
    if not isinstance(body, dict) or (not allow_empty and not has_state and not body):
        raise M.Bad("FORMAT_STRUCTURE_INVALID")
    for v in body.values():
        if v is None or v == [] or v == {}:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
    for k in body:
        if k not in required and k not in optional:
            raise M.Bad("FORMAT_KEY_UNKNOWN")
    for k in required:
        if k not in body:
            raise M.Bad("FORMAT_KEY_MISSING")


def _validate_entry_type_arg(entry_type):
    if not isinstance(entry_type, str):
        raise M.Bad("TYPE_INVALID")
    r = L.type_ref(entry_type)
    if "error" in r or r["ok"]["kind"] == "dynamic":
        raise M.Bad("TYPE_INVALID")
    tok = r["ok"]
    if tok["kind"] == "builtin":
        raise M.Bad("TYPE_BUILTIN")
    if "version" not in tok:
        raise M.Bad("NOT_FINALIZED")
    return tok["name"], tok["version"]


def _canon_execution_snapshot(ex, include_plan=True):
    out = OrderedDict([
        ("execution_id", ex["execution_id"]),
        ("root_instance_id", ex["execution_id"]),
        ("stage", ex["stage"]),
        ("entry_type", ex["entry_type"]),
        ("status", ex["status"]),
    ])
    if ex["status"] == "已结束":
        out["outcome"] = ex["outcome"]
    if ex.get("superseded_by") is not None:
        out["superseded_by"] = ex["superseded_by"]
    if include_plan and ex.get("plan") is not None:
        out["plan"] = copy.deepcopy(ex["plan"])
    return out


def _extract_versioned_fk_deps(entry, u_keys):
    """提取条目中指向 U 内已定稿版本的全部版本级外键引用（用于按外键拓扑顺序落库）。"""
    deps = set()

    def add_ref(text):
        if not isinstance(text, str) or text.startswith("{"):
            return
        r = L.type_ref(text)
        if "ok" in r and r["ok"]["kind"] == "static" and "version" in r["ok"]:
            k = (r["ok"]["name"], r["ok"]["version"])
            if k in u_keys:
                deps.add(k)

    for p in entry.get("params", []):
        add_ref(p["type"])
    for f in entry["fields"]:
        if "type" in f:
            add_ref(f["type"])
        for a in f.get("arguments", []):
            for lit in RT.extract_type_literals(a["value"], False):
                add_ref(lit)
        for c in f.get("field_checks", []):
            if c["form"] == "表达式":
                for lit in RT.extract_type_literals(c["content"], True):
                    add_ref(lit)
    for c in entry.get("type_checks", []):
        if c["form"] == "表达式":
            for lit in RT.extract_type_literals(c["content"], True):
                add_ref(lit)
    if entry.get("upgrade_reason") == "级联":
        for cause_text in entry.get("causes", []):
            add_ref(cause_text)
    return deps


def _count_corrupted_l1_defects(pure_entry, builtin_names, u_keys):
    """检查 corrupted_finalized 条目的外键可存性并统计其中包含的 L1 损坏数。"""
    all_param_ids = {p["identifier"] for p in pure_entry.get("params", [])}
    all_field_ids = {f["identifier"] for f in pure_entry["fields"]}
    defects = 0

    for p in pure_entry.get("params", []):
        DB.check_type_ref_resolvable(p["type"], builtin_names, u_keys, allow_unversioned_static=True)
        tp = L.type_ref(p["type"])["ok"]
        if tp["kind"] == "static" and "version" not in tp:
            defects += 1

    for f in pure_entry["fields"]:
        if "ref_target" in f:
            rt = f["ref_target"]
            if rt.startswith("$"):
                if rt[1:] not in all_param_ids:
                    raise M.Bad("REFERENCE_UNRESOLVED")
            elif rt not in all_field_ids:
                raise M.Bad("REFERENCE_UNRESOLVED")
        else:
            DB.check_type_ref_resolvable(f["type"], builtin_names, u_keys, allow_unversioned_static=True)
            if not f["type"].startswith("{"):
                tf = L.type_ref(f["type"])["ok"]
                if tf["kind"] == "static" and "version" not in tf:
                    defects += 1
        for a in f.get("arguments", []):
            for lit in RT.extract_type_literals(a["value"], False):
                DB.check_type_ref_resolvable(lit, builtin_names, u_keys, allow_unversioned_static=False)
        for c in f.get("field_checks", []):
            if c["form"] == "表达式":
                for lit in C.type_literals(c["content"]):
                    rl = L.type_ref(lit)
                    if "error" in rl:
                        defects += 1
                    elif rl["ok"]["kind"] == "builtin":
                        if rl["ok"]["name"] not in builtin_names:
                            defects += 1
                    elif "version" not in rl["ok"] or (rl["ok"]["name"], rl["ok"]["version"]) not in u_keys:
                        defects += 1

    for c in pure_entry.get("type_checks", []):
        if c["form"] == "表达式":
            for lit in C.type_literals(c["content"]):
                rl = L.type_ref(lit)
                if "error" in rl:
                    defects += 1
                elif rl["ok"]["kind"] == "builtin":
                    if rl["ok"]["name"] not in builtin_names:
                        defects += 1
                elif "version" not in rl["ok"] or (rl["ok"]["name"], rl["ok"]["version"]) not in u_keys:
                    defects += 1

    return defects


class LinkRuntime:
    def __init__(self, state=None, capability=None, state_present=False):
        _ensure_samples_dir()
        self.builtin_names = DB.load_builtin_names()
        self.finalized = []      # [canon_finalized_entry, ...]（合并存储全部 status='FINAL' 版本）
        self.designs = []        # [design dict, ...]
        self.allocated_ids = []  # [ident, ...] 按 run_ident.seq ASC
        self.next_seq = 1
        self.executions = []     # [OrderedDict, ...] 按 run_execution.id ASC
        self._has_state = state is not None or state_present
        self._load_state(state, capability=capability, state_present=state_present)

    def _append_preallocated_ident(self, ident):
        self.allocated_ids.append(ident)
        self.next_seq += 1

    def _peek_next_ident(self, count=1):
        used = set(self.allocated_ids)
        seq = self.next_seq
        out = []
        for _ in range(count):
            while True:
                cand = f"r{seq:02d}"
                seq += 1
                if cand not in used:
                    used.add(cand)
                    out.append((seq - 1, cand))
                    break
        return out

    def _commit_allocated(self, pairs):
        for seq_val, ident in pairs:
            self.allocated_ids.append(ident)
            self.next_seq = seq_val + 1
        return [ident for _, ident in pairs]

    def _load_state(self, state, capability=None, state_present=False):
        if state is None:
            if state_present:
                raise CaseStateError("state 给出时必须是对象，不能为 null")
            return
        if not isinstance(state, dict):
            raise CaseStateError(f"state 必须是对象：{state!r}")

        allowed_keys = {"finalized", "designs", "allocated_ids", "executions"}
        if "corrupted_finalized" in state:
            if capability not in CORRUPTED_ALLOWED_CAPABILITIES:
                raise CaseStateError(f"能力 {capability} 不允许携带 state.corrupted_finalized")
            allowed_keys.add("corrupted_finalized")
        if not set(state.keys()) <= allowed_keys:
            raise CaseStateError(f"state 含未知键：{sorted(set(state.keys()) - allowed_keys)}")

        raw_fin = state.get("finalized", [])
        raw_corrupt = state.get("corrupted_finalized", [])
        if not isinstance(raw_fin, list):
            raise CaseStateError("state.finalized 必须是数组")
        if not isinstance(raw_corrupt, list):
            raise CaseStateError("state.corrupted_finalized 必须是数组")

        u_map = OrderedDict()
        fin_key_set = set()
        corrupt_key_set = set()
        vers_by_ident = {}

        def parse_list(items, label, is_corrupt):
            last_ver_in_list = {}
            for raw in items:
                try:
                    ve = DB.validate_finalized_entry(raw, require_upgrade_reason=False)
                except M.Bad as b:
                    raise CaseStateError(f"{label} 条目格式不合法：{b.code}")
                ident, ver = ve["identifier"], ve["version"]
                if ident in last_ver_in_list and ver <= last_ver_in_list[ident]:
                    raise CaseStateError(f"{label} 同类型版本须按升序排列：{ident}@{ver}")
                last_ver_in_list[ident] = ver
                key = (ident, ver)
                if key in u_map:
                    raise CaseStateError(f"state 已定稿版本重号：{ident}@{ver}")
                e = DB.canon_finalized_entry(ve)
                pure = {k: v for k, v in e.items() if k not in DB.FINALIZED_META_KEYS}
                try:
                    DB.check_entry_storage_constraints(pure)
                except M.Bad as b:
                    raise CaseStateError(f"{label} 条目列宽或约束不合法：{ident}@{ver} ({b.code})")
                u_map[key] = e
                vers_by_ident.setdefault(ident, set()).add(ver)
                if is_corrupt:
                    corrupt_key_set.add(key)
                else:
                    fin_key_set.add(key)

        parse_list(raw_fin, "state.finalized", is_corrupt=False)
        parse_list(raw_corrupt, "state.corrupted_finalized", is_corrupt=True)

        # 并集 U 版本号连续性核对（每个类型须从 1 连续递增到 m）
        for ident, vset in vers_by_ident.items():
            expected_vset = set(range(1, len(vset) + 1))
            if vset != expected_vset:
                raise CaseStateError(
                    f"state 并集 U 中 {ident} 的版本号必须从 1 连续递增，实际为 {sorted(vset)}"
                )

        u_keys = set(u_map.keys())

        # 外键可存性与 causes 核对
        for key, e in u_map.items():
            ident, ver = key
            pure = {k: v for k, v in e.items() if k not in DB.FINALIZED_META_KEYS}
            if e["upgrade_reason"] == "级联":
                seen_cause_types = set()
                for c in e["causes"]:
                    cname, cver = c.split("@")[0], int(c.split("@")[1])
                    if (cname, cver) not in u_keys or cname == ident or cname in seen_cause_types:
                        raise CaseStateError(f"state 中 {ident}@{ver} 的 causes 不合法：{c}")
                    seen_cause_types.add(cname)
            if key in fin_key_set:
                try:
                    DB.check_entry_refs(pure, self.builtin_names, u_keys, allow_unversioned_static=False)
                except M.Bad as b:
                    raise CaseStateError(f"state.finalized 条目引用不合法：{ident}@{ver} ({b.code})")
            else:
                try:
                    defects = _count_corrupted_l1_defects(pure, self.builtin_names, u_keys)
                except M.Bad as b:
                    raise CaseStateError(f"state.corrupted_finalized 条目外键不可存：{ident}@{ver} ({b.code})")
                if defects < 1:
                    raise CaseStateError(f"state.corrupted_finalized 条目未包含任何 L1 损坏：{ident}@{ver}")

        # 版本级外键依赖图拓扑排序（支持跨列表多层夹心落库）
        fk_deps = {key: _extract_versioned_fk_deps(e, u_keys) for key, e in u_map.items()}
        try:
            topo_keys = LIB._topo_sort(u_keys, fk_deps)
        except RuntimeError:
            raise CaseStateError("state 已定稿版本之间存在版本级外键循环依赖")

        # 最新定稿版本类型级依赖图无环校验
        latest_u = {}
        for (ident, ver), e in u_map.items():
            if ident not in latest_u or ver > latest_u[ident]["version"]:
                latest_u[ident] = e
        latest_type_deps = {
            ident: {name for name, _ in LIB._static_deps_of_entry(entry) if name in latest_u}
            for ident, entry in latest_u.items()
        }
        try:
            LIB._topo_sort(latest_u.keys(), latest_type_deps)
        except RuntimeError:
            raise CaseStateError("state 最新定稿版本之间存在类型级循环依赖")

        # 单类型 S 组规则前置核对（复用 reference_check.Checker + _byref）
        topo_entries = [u_map[k] for k in topo_keys]
        builtin_pkg = _load_builtin_pkg()
        for key in topo_keys:
            e = u_map[key]
            checker = _FinalizedEntryChecker([e], topo_entries, builtin_pkg)
            checker.check_type(e)
            C._byref(checker)
            if key in fin_key_set:
                if checker.errors:
                    raise CaseStateError(
                        f"state.finalized 条目 {key[0]}@{key[1]} 违反静态语义规则：{checker.errors}"
                    )
            else:
                s_errs = [err for err in checker.errors if err["rule"] != "V3"]
                v3_errs = [err for err in checker.errors if err["rule"] == "V3"]
                if s_errs:
                    raise CaseStateError(
                        f"state.corrupted_finalized 条目 {key[0]}@{key[1]} 违反 S 组规则：{s_errs}"
                    )
                if not v3_errs:
                    raise CaseStateError(
                        f"state.corrupted_finalized 条目 {key[0]}@{key[1]} 未触发任何 L1/V3 损坏"
                    )

        self.finalized = topo_entries

        # designs 核对
        raw_designs = state.get("designs", [])
        if not isinstance(raw_designs, list):
            raise CaseStateError("state.designs 必须是数组")
        seen_design_names = set()
        seen_draft_types = set()
        by_type = set(vers_by_ident.keys())
        for rd in raw_designs:
            if not isinstance(rd, dict) or "name" not in rd:
                raise CaseStateError(f"state.designs 元素不合法：{rd}")
            d_allowed = {"name", "description", "status", "types", "cascade_causes"}
            if not set(rd.keys()) <= d_allowed:
                raise CaseStateError(f"state.designs 含未知键：{set(rd.keys()) - d_allowed}")
            try:
                M.text_ok(rd["name"])
                if "description" in rd:
                    M.text_ok(rd["description"])
                DB.check_design_storage_constraints(rd["name"], rd.get("description"))
            except M.Bad as b:
                raise CaseStateError(f"state.designs 名称或说明不合法：{rd['name']} ({b.code})")
            if rd["name"] in seen_design_names:
                raise CaseStateError(f"state.designs 设计重名：{rd['name']}")
            seen_design_names.add(rd["name"])
            status = rd.get("status", "进行中")
            if status not in LIB.DESIGN_STATUSES:
                raise CaseStateError(f"state.designs 状态非法：{status}")
            if status != "进行中" and ("types" in rd or "cascade_causes" in rd):
                raise CaseStateError(f"已定稿或已放弃的设计不能含草稿：{rd['name']}")
            if "types" in rd and not isinstance(rd["types"], list):
                raise CaseStateError(f"state.designs.types 必须是数组：{rd['name']}")
            types_list = []
            for t in rd.get("types", []):
                try:
                    M.check_type_entry(t, False)
                    DB.check_entry_refs(t, self.builtin_names, u_keys)
                    DB.check_entry_storage_constraints(t)
                except M.Bad as b:
                    raise CaseStateError(f"state.designs 草稿不合法：{rd['name']} ({b.code})")
                if t["identifier"] in seen_draft_types:
                    raise CaseStateError(f"state.designs 同一类型存在两份草稿：{t['identifier']}")
                seen_draft_types.add(t["identifier"])
                types_list.append(convert.canon_type(copy.deepcopy(t)))
            draft_ids_in_d = {t["identifier"] for t in types_list}
            cc_out = OrderedDict()
            if "cascade_causes" in rd:
                if not rd["name"].startswith(LIB.RESERVED_PREFIX):
                    raise CaseStateError(f"非级联设计不能带 cascade_causes：{rd['name']}")
                cc = rd["cascade_causes"]
                if not isinstance(cc, dict) or not cc:
                    raise CaseStateError(f"cascade_causes 必须是非空对象：{rd['name']}")
                for k, v in cc.items():
                    if k not in draft_ids_in_d or k not in by_type:
                        raise CaseStateError(f"cascade_causes 键不合法：{k}")
                    if not isinstance(v, list) or not v:
                        raise CaseStateError(f"cascade_causes[{k}] 必须是非空数组")
                    seen_ct = set()
                    norm_c = []
                    for c in v:
                        r = L.type_ref(c) if isinstance(c, str) else {"error": 1}
                        if "error" in r or r["ok"]["kind"] != "static" or "version" not in r["ok"]:
                            raise CaseStateError(f"cascade_causes[{k}] 原因写法非法：{c}")
                        cname, cver = r["ok"]["name"], r["ok"]["version"]
                        if (cname, cver) not in u_keys or cname in seen_ct:
                            raise CaseStateError(f"cascade_causes[{k}] 原因版本非法或重复：{c}")
                        seen_ct.add(cname)
                        norm_c.append(c)
                    cc_out[k] = sorted(norm_c, key=lambda s: s.split("@")[0])
            self.designs.append({
                "name": rd["name"],
                "description": rd.get("description"),
                "status": status,
                "types": types_list,
                "cascade_causes": cc_out,
            })

        # allocated_ids 核对
        raw_alloc = state.get("allocated_ids", [])
        if not isinstance(raw_alloc, list):
            raise CaseStateError("state.allocated_ids 必须是数组")
        seen_alloc = set()
        for aid in raw_alloc:
            if not isinstance(aid, str) or not re.fullmatch(L.INST_ID, aid) or len(aid) > MAX_IDENT_LEN:
                raise CaseStateError(f"state.allocated_ids 标识不合法：{aid!r}")
            if aid in seen_alloc:
                raise CaseStateError(f"state.allocated_ids 标识重复：{aid!r}")
            seen_alloc.add(aid)
            self._append_preallocated_ident(aid)

        # executions 核对（两遍校验 superseded_by 外键引用与防自指）
        raw_execs = state.get("executions", [])
        if not isinstance(raw_execs, list):
            raise CaseStateError("state.executions 必须是数组")
        seen_exec_ids = set()
        pending_superseded = []
        exec_allowed = {
            "execution_id", "root_instance_id", "stage", "entry_type",
            "status", "outcome", "superseded_by", "plan",
        }
        for idx, rx in enumerate(raw_execs):
            if not isinstance(rx, dict):
                raise CaseStateError(f"state.executions[{idx}] 必须是对象")
            if not set(rx.keys()) <= exec_allowed:
                raise CaseStateError(f"state.executions[{idx}] 含未知键：{set(rx.keys()) - exec_allowed}")
            for req_k in ("execution_id", "stage", "entry_type"):
                if req_k not in rx:
                    raise CaseStateError(f"state.executions[{idx}] 缺少必填键：{req_k}")
            eid = rx["execution_id"]
            if not isinstance(eid, str) or not re.fullmatch(L.INST_ID, eid) or len(eid) > MAX_IDENT_LEN:
                raise CaseStateError(f"state.executions[{idx}].execution_id 不合法：{eid!r}")
            if eid in seen_exec_ids:
                raise CaseStateError(f"state.executions 存在重复 execution_id：{eid!r}")
            seen_exec_ids.add(eid)

            if "root_instance_id" in rx:
                if not isinstance(rx["root_instance_id"], str) or rx["root_instance_id"] != eid:
                    raise CaseStateError(
                        f"state.executions[{idx}].root_instance_id 必须等于 execution_id ({eid!r})"
                    )
            if eid not in seen_alloc:
                seen_alloc.add(eid)
                self._append_preallocated_ident(eid)

            stg = rx["stage"]
            if not isinstance(stg, str) or not re.fullmatch(L.IDENT, stg) or len(stg) > MAX_STAGE_LEN:
                raise CaseStateError(f"state.executions[{idx}].stage 不合法：{stg!r}")

            et = rx["entry_type"]
            if not isinstance(et, str):
                raise CaseStateError(f"state.executions[{idx}].entry_type 必须是字符串")
            ret = L.type_ref(et)
            if "error" in ret or ret["ok"]["kind"] != "static" or "version" not in ret["ok"]:
                raise CaseStateError(f"state.executions[{idx}].entry_type 必须是带版本静态类型名：{et!r}")
            if (ret["ok"]["name"], ret["ok"]["version"]) not in fin_key_set:
                raise CaseStateError(f"state.executions[{idx}].entry_type 在 state.finalized 中不存在：{et!r}")

            st = rx.get("status", "已创建")
            if not isinstance(st, str) or st not in EXEC_STATUSES:
                raise CaseStateError(f"state.executions[{idx}].status 不合法：{st!r}")

            if st == "已结束":
                if "outcome" not in rx or not isinstance(rx["outcome"], str) or rx["outcome"] not in EXEC_OUTCOMES:
                    raise CaseStateError(f"state.executions[{idx}]: 已结束状态必须给出合法 outcome")
                outcome = rx["outcome"]
            else:
                if "outcome" in rx:
                    raise CaseStateError(f"state.executions[{idx}]: 非已结束状态不能写 outcome")
                outcome = None

            sb = None
            if "superseded_by" in rx:
                if not (st == "已结束" and outcome == "已作废"):
                    raise CaseStateError(f"state.executions[{idx}]: 仅 outcome=='已作废' 时允许写 superseded_by")
                sb = rx["superseded_by"]
                if not isinstance(sb, str) or not re.fullmatch(L.INST_ID, sb) or len(sb) > MAX_IDENT_LEN:
                    raise CaseStateError(f"state.executions[{idx}].superseded_by 标识不合法：{sb!r}")
                if sb == eid:
                    raise CaseStateError(f"state.executions[{idx}].superseded_by 不能指向自身：{eid!r}")
                pending_superseded.append((idx, sb))

            canon_plan = None
            if st == "已创建":
                if "plan" in rx:
                    raise CaseStateError(f"state.executions[{idx}]: 状态为 '已创建' 时不能携带 plan")
            elif capability in ("link.prepare_execution", "link.get_plan") and st in ("已就绪", "执行中"):
                if "plan" not in rx:
                    raise CaseStateError(
                        f"state.executions[{idx}]: 能力 {capability} 下状态为 {st!r} 时必须提供 plan"
                    )
            if "plan" in rx:
                canon_plan = validate_plan_snapshot(rx["plan"], strict_key_order=True)
                if canon_plan["entry_type"] != et:
                    raise CaseStateError(
                        f"state.executions[{idx}].plan.entry_type ({canon_plan['entry_type']!r}) "
                        f"与 entry_type ({et!r}) 不一致"
                    )

            rec = OrderedDict([
                ("execution_id", eid),
                ("root_instance_id", eid),
                ("stage", stg),
                ("entry_type", et),
                ("status", st),
            ])
            if outcome is not None:
                rec["outcome"] = outcome
            if sb is not None:
                rec["superseded_by"] = sb
            if canon_plan is not None:
                rec["plan"] = canon_plan
            self.executions.append(rec)

        for idx, sb in pending_superseded:
            if sb not in seen_exec_ids:
                raise CaseStateError(f"state.executions[{idx}].superseded_by 指向不存在的执行：{sb!r}")

    def export_state(self):
        """导出统一规范状态快照（顶层固定 ['library', 'allocated_ids', 'executions']）。"""
        designs_out = []
        for d in self.designs:
            item = OrderedDict([("name", d["name"])])
            if d.get("description") is not None:
                item["description"] = d["description"]
            item["status"] = d["status"]
            if d["status"] == "进行中" and d["types"]:
                item["types"] = [convert.canon_type(copy.deepcopy(t)) for t in d["types"]]
            if d["status"] == "进行中" and d["cascade_causes"]:
                item["cascade_causes"] = OrderedDict((k, list(v)) for k, v in d["cascade_causes"].items())
            designs_out.append(item)

        sorted_fin = sorted(
            (DB.canon_finalized_entry(copy.deepcopy(e)) for e in self.finalized),
            key=lambda e: (e["identifier"], e["version"]),
        )
        library_snap = OrderedDict([
            ("finalized", sorted_fin),
            ("designs", designs_out),
        ])
        execs_out = [_canon_execution_snapshot(ex, include_plan=True) for ex in self.executions]
        return OrderedDict([
            ("library", library_snap),
            ("allocated_ids", list(self.allocated_ids)),
            ("executions", execs_out),
        ])

    def _find_execution(self, eid):
        if len(eid) > MAX_IDENT_LEN:
            return None
        return next((ex for ex in self.executions if ex["execution_id"] == eid), None)

    # ---------- 7 个 link.* 能力 ----------

    def allocate_id(self, body):
        _check_body_layer1(body, required=(), optional=("count",), allow_empty=True, has_state=self._has_state)
        count = 1
        if "count" in body:
            c = body["count"]
            if not (isinstance(c, int) and not isinstance(c, bool) and 1 <= c <= 100):
                return {"error": "FORMAT_VALUE_INVALID"}
            count = c
        pairs = self._peek_next_ident(count)
        ids = self._commit_allocated(pairs)
        return {"ok": OrderedDict([("ids", ids)])}

    def create_execution(self, body):
        _check_body_layer1(body, required=("stage", "entry_type"), optional=(), allow_empty=False, has_state=self._has_state)
        stage = body["stage"]
        if not isinstance(stage, str) or not re.fullmatch(L.IDENT, stage):
            return {"error": "IDENTIFIER_INVALID"}
        name, ver = _validate_entry_type_arg(body["entry_type"])
        if not any(e["identifier"] == name and e["version"] == ver for e in self.finalized):
            return {"error": "VERSION_NOT_FOUND"}
        pairs = self._peek_next_ident(1)
        cand_id = pairs[0][1]
        if len(stage) > MAX_STAGE_LEN or len(cand_id) > MAX_IDENT_LEN:
            return {"error": "STORAGE_CONFLICT"}
        eid = self._commit_allocated(pairs)[0]
        rec = OrderedDict([
            ("execution_id", eid),
            ("root_instance_id", eid),
            ("stage", stage),
            ("entry_type", body["entry_type"]),
            ("status", "已创建"),
        ])
        self.executions.append(rec)
        return {"ok": OrderedDict([("execution", _canon_execution_snapshot(rec, include_plan=False))])}

    def get_execution(self, body):
        _check_body_layer1(body, required=("execution_id",), optional=(), allow_empty=False, has_state=self._has_state)
        eid = body["execution_id"]
        if not isinstance(eid, str) or not re.fullmatch(L.INST_ID, eid):
            return {"error": "EXECUTION_ID_INVALID"}
        rec = self._find_execution(eid)
        if rec is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        return {"ok": OrderedDict([("execution", _canon_execution_snapshot(rec, include_plan=False))])}

    def void_execution(self, body):
        _check_body_layer1(body, required=("execution_id",), optional=("superseded_by",), allow_empty=False, has_state=self._has_state)
        eid = body["execution_id"]
        if not isinstance(eid, str) or not re.fullmatch(L.INST_ID, eid):
            return {"error": "EXECUTION_ID_INVALID"}
        sb = body.get("superseded_by")
        if "superseded_by" in body:
            if not isinstance(sb, str) or not re.fullmatch(L.INST_ID, sb):
                return {"error": "EXECUTION_ID_INVALID"}
            if sb == eid:
                return {"error": "FORMAT_VALUE_INVALID"}
        rec = self._find_execution(eid)
        if rec is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        if sb is not None and self._find_execution(sb) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        if rec["status"] == "已结束":
            return {"error": "EXECUTION_ALREADY_ENDED"}

        old_stage = rec["stage"]
        old_entry_type = rec["entry_type"]
        old_plan = rec.get("plan")
        rec.clear()
        rec["execution_id"] = eid
        rec["root_instance_id"] = eid
        rec["stage"] = old_stage
        rec["entry_type"] = old_entry_type
        rec["status"] = "已结束"
        rec["outcome"] = "已作废"
        if sb is not None:
            rec["superseded_by"] = sb
        if old_plan is not None:
            rec["plan"] = old_plan
        return {"ok": OrderedDict([("execution", _canon_execution_snapshot(rec, include_plan=False))])}

    def check_link(self, body):
        _check_body_layer1(body, required=("entry_type",), optional=(), allow_empty=False, has_state=self._has_state)
        _validate_entry_type_arg(body["entry_type"])
        resolved_entries, problems = resolve_and_check_tree(self, body["entry_type"])
        if problems:
            return {"ok": OrderedDict([
                ("linked", False),
                ("outcome", "执行未开始"),
                ("problems", problems),
            ])}
        deps = [_format_static_type_summary(e) for e in resolved_entries]
        return {"ok": OrderedDict([
            ("linked", True),
            ("entry_type", body["entry_type"]),
            ("dependencies", deps),
        ])}

    def prepare_execution(self, body):
        _check_body_layer1(body, required=("stage", "entry_type"), optional=(), allow_empty=False, has_state=self._has_state)
        stage = body["stage"]
        if not isinstance(stage, str) or not re.fullmatch(L.IDENT, stage):
            return {"error": "IDENTIFIER_INVALID"}
        _validate_entry_type_arg(body["entry_type"])

        resolved_entries, problems = resolve_and_check_tree(self, body["entry_type"])
        if problems:
            return {"ok": OrderedDict([
                ("linked", False),
                ("outcome", "执行未开始"),
                ("problems", problems),
            ])}

        plan = build_execution_plan(self, body["entry_type"], resolved_entries)
        pairs = self._peek_next_ident(1)
        cand_id = pairs[0][1]
        if len(stage) > MAX_STAGE_LEN or len(cand_id) > MAX_IDENT_LEN:
            return {"error": "STORAGE_CONFLICT"}
        eid = self._commit_allocated(pairs)[0]
        rec = OrderedDict([
            ("execution_id", eid),
            ("root_instance_id", eid),
            ("stage", stage),
            ("entry_type", body["entry_type"]),
            ("status", "已就绪"),
            ("plan", copy.deepcopy(plan)),
        ])
        self.executions.append(rec)
        return {"ok": OrderedDict([
            ("linked", True),
            ("execution", _canon_execution_snapshot(rec, include_plan=False)),
            ("plan", plan),
        ])}

    def get_plan(self, body):
        _check_body_layer1(body, required=("execution_id",), optional=(), allow_empty=False, has_state=self._has_state)
        eid = body["execution_id"]
        if not isinstance(eid, str) or not re.fullmatch(L.INST_ID, eid):
            return {"error": "EXECUTION_ID_INVALID"}
        rec = self._find_execution(eid)
        if rec is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        if rec.get("plan") is None:
            return {"error": "PLAN_NOT_FOUND"}
        return {"ok": OrderedDict([
            ("execution", _canon_execution_snapshot(rec, include_plan=False)),
            ("plan", copy.deepcopy(rec["plan"])),
        ])}


METHODS = {
    "link.allocate_id": "allocate_id",
    "link.create_execution": "create_execution",
    "link.get_execution": "get_execution",
    "link.void_execution": "void_execution",
    "link.check": "check_link",
    "link.prepare_execution": "prepare_execution",
    "link.get_plan": "get_plan",
}


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability not in METHODS:
        raise ValueError(f"未知能力：{capability}")
    if not isinstance(inp, dict):
        rt = LinkRuntime(state=None, capability=capability)
        empty_snap = rt.export_state()
        return {"error": "FORMAT_STRUCTURE_INVALID"}, copy.deepcopy(empty_snap), empty_snap
    rt = LinkRuntime(
        state=inp.get("state"),
        capability=capability,
        state_present=("state" in inp),
    )
    before = copy.deepcopy(rt.export_state())
    body = {k: v for k, v in inp.items() if k != "state"}
    try:
        res = getattr(rt, METHODS[capability])(body)
    except M.Bad as b:
        res = {"error": b.code}
    after = rt.export_state()
    return res, before, after


def verify_post_state(capability, inp, res, before, after):
    """由执行前状态和返回结果机械构造完整期望后状态，与执行后导出状态做严格相等比较（README 三、7）。"""
    if after["library"] != before["library"]:
        return "链接阶段能力修改了类型库状态"
    if capability in ("link.get_execution", "link.check", "link.get_plan") or "error" in res:
        return None if after == before else "只读或报错后运行状态发生了变化"
    ok = res["ok"]
    if capability == "link.prepare_execution" and ok.get("linked") is False:
        return None if after == before else "链接未通过（执行未开始）时运行状态发生了变化"

    expected = copy.deepcopy(before)
    if capability == "link.allocate_id":
        ids = ok.get("ids")
        if not isinstance(ids, list) or not ids:
            return "allocate_id 返回的 ids 必须是非空数组"
        if len(set(ids)) != len(ids):
            return "allocate_id 返回的 ids 存在重复"
        if any(x in before["allocated_ids"] for x in ids):
            return "allocate_id 复用了已分配标识（违反 G3）"
        expected["allocated_ids"].extend(ids)
    elif capability == "link.create_execution":
        ex = ok.get("execution", {})
        eid = ex.get("execution_id")
        if ex.get("root_instance_id") != eid:
            return "create_execution 返回的 root_instance_id 与 execution_id 不一致"
        if eid in before["allocated_ids"]:
            return "create_execution 复用了已分配标识（违反 G3）"
        if ex.get("status") != "已创建" or "plan" in ex:
            return "create_execution 返回的状态或键不合规范"
        expected["allocated_ids"].append(eid)
        expected["executions"].append(_canon_execution_snapshot(ex, include_plan=False))
    elif capability == "link.void_execution":
        ex = ok.get("execution", {})
        eid = ex.get("execution_id")
        if ex.get("status") != "已结束" or ex.get("outcome") != "已作废":
            return "void_execution 返回的状态或结局不合规范"
        for i, old_ex in enumerate(expected["executions"]):
            if old_ex["execution_id"] == eid:
                merged = OrderedDict([
                    ("execution_id", eid),
                    ("root_instance_id", eid),
                    ("stage", old_ex["stage"]),
                    ("entry_type", old_ex["entry_type"]),
                    ("status", "已结束"),
                    ("outcome", "已作废"),
                ])
                if "superseded_by" in ex:
                    merged["superseded_by"] = ex["superseded_by"]
                if "plan" in old_ex:
                    merged["plan"] = copy.deepcopy(old_ex["plan"])
                expected["executions"][i] = merged
                break
        else:
            return "void_execution 目标执行在原状态中不存在"
    elif capability == "link.prepare_execution":
        if ok.get("linked") is not True:
            return "prepare_execution 通过分支的 linked 必须为 true"
        ex = ok.get("execution", {})
        eid = ex.get("execution_id")
        if ex.get("root_instance_id") != eid:
            return "prepare_execution 返回的 root_instance_id 与 execution_id 不一致"
        if eid in before["allocated_ids"]:
            return "prepare_execution 复用了已分配标识（违反 G3）"
        if ex.get("status") != "已就绪" or "plan" in ex:
            return "prepare_execution 返回的 execution 状态或键不合规范"
        expected["allocated_ids"].append(eid)
        with_plan = dict(ex)
        with_plan["plan"] = copy.deepcopy(ok["plan"])
        expected["executions"].append(_canon_execution_snapshot(with_plan, include_plan=True))
    else:
        return f"后状态核对尚未支持：{capability}"

    if after != expected:
        return "执行后导出的完整状态与机械构造的期望后状态不一致"
    return None


def run(capability, inp):
    res, _, _ = execute_with_state(capability, inp)
    return res
