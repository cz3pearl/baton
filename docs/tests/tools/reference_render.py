#!/usr/bin/env python3
"""按值渲染（计划 5.7 unit.render）的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》一、5，二、3，三、2，四、1（S1），五、14，附录 A 及库表设计原则 R6，
以及 docs/tests/README.md 第三节第 9 小节：
基于第 A 级运行态 ProbRuntime（V5–V11），同源复用 reference_lex、reference_syntax、
reference_model、reference_link、reference_inst、reference_prob，不平行重写词法或定义句解析，
实现纯只读能力 unit.render 及供第 7/8 层同源复用的句子渲染函数 render_instance、
_strip_one_trailing_sentence_punct。
"""
from collections import OrderedDict
import copy

import reference_inst as INST
import reference_link as RL
import reference_model as M
import reference_prob as PROB
import reference_syntax as S

CaseStateError = PROB.CaseStateError

TRAILING_SENTENCE_PUNCTS = frozenset({"。", "！", "？", "；", ".", "!", "?", ";"})


def _strip_one_trailing_sentence_punct(text):
    """下层复合句子或指向复合列表项的引用嵌入上层句子时，仅剥离末尾 1 个句末点号，保留配对 ） 与 ” 等符号。"""
    if isinstance(text, str) and text and text[-1] in TRAILING_SENTENCE_PUNCTS:
        return text[:-1]
    return text


def validate_stage5_exec_instance_consistency(rt):
    """阶段 5 跨表前置一致性硬约束：'已创建' / '已就绪' 执行不得存在归属该 execution_id 的运行期实例记录。"""
    non_running_execs = {
        ex["execution_id"]: ex["status"]
        for ex in rt.executions
        if ex["status"] in ("已创建", "已就绪")
    }
    if not non_running_execs:
        return
    for row in rt.instance_rows:
        eid = row["execution_id"]
        if eid in non_running_execs:
            raise CaseStateError(
                f"执行 {eid} 状态为 {non_running_execs[eid]!r}，不能预置归属该执行的实例记录（{row['ident']}）"
            )


class RenderRuntime(PROB.ProbRuntime):
    """步骤 5.7 第 A 级运行态：在 ProbRuntime 上补充阶段 5 跨表前置一致性核对与只读 unit.render 能力。"""

    def _load_state(self, state, capability=None, state_present=False):
        super()._load_state(state, capability=capability, state_present=state_present)
        validate_stage5_exec_instance_consistency(self)

    def render(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id",),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        iid = self._require_inst_id_lex(body["instance_id"])
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        rendered = render_instance(self, iid)
        return {"ok": OrderedDict([
            ("instance_id", inst["ident"]),
            ("position", self._derive_instance_position(inst)),
            ("type", inst["type"]),
            ("rendered", rendered),
        ])}


def _builtin_value_type_name_map():
    pkg = RL._load_builtin_pkg()
    out = {vt["identifier"]: vt["name"] for vt in pkg.get("value_types", ())}
    for ct in pkg.get("types", ()):
        out[ct["identifier"]] = ct["name"]
    return out


_BUILTIN_NAME_MAP = _builtin_value_type_name_map()


def _find_active_value_type_def_for_dyn(rt, eid, dyn_ident):
    """在本执行活跃实例树中查找身份为 dyn/... 的定义字段所绑定的活跃 value_type_def 实例。"""
    target_field_pos = "inst/" + dyn_ident[4:]
    for row in rt.instance_rows:
        if row["node_kind"] != "COMPOSITE" or row["voided"] or row["execution_id"] != eid:
            continue
        host_pos = rt._derive_instance_position(row)
        if not target_field_pos.startswith(host_pos + "/"):
            continue
        rem = target_field_pos[len(host_pos) + 1:]
        if "/" in rem or "[" in rem:
            continue
        f_rec = row["fields"].get(rem)
        if f_rec is None or f_rec["status"] != "已确认":
            return None
        res = f_rec.get("result")
        if res is None or res["value_kind"] != "定义数据" or res["status"] != "已确认":
            return None
        def_inst = rt._find_composite_instance(res["child_instance_id"])
        if def_inst is not None and not def_inst["voided"] and def_inst["type"] == "def/core/value_type_def":
            return def_inst
        return None
    return None


def _find_active_value_type_def_for_path(rt, vtd_inst, path_expr):
    """从 value_type_def 的活跃宿主父实例沿 {seg1.seg2...} 查找活跃 value_type_def 实例。"""
    pid = vtd_inst.get("parent_instance_id")
    if pid is None:
        return None
    cur = rt._find_composite_instance(pid)
    if cur is None or cur["voided"]:
        return None
    segs = path_expr[1:-1].split(".")
    for seg in segs[:-1]:
        f_rec = cur["fields"].get(seg)
        if f_rec is None or f_rec["status"] != "已确认" or f_rec.get("result") is None:
            return None
        res = f_rec["result"]
        if res["status"] != "已确认":
            return None
        if res["value_kind"] == "下层实例":
            nxt = rt._find_composite_instance(res["child_instance_id"])
            if nxt is None or nxt["voided"]:
                return None
            cur = nxt
        elif res["value_kind"] == "引用":
            ref_row = rt._find_any_instance(res["ref_target_id"])
            ult_row, _ = rt._chase_ref_to_ultimate_row(ref_row, require_active=True)
            if ult_row is None or ult_row["node_kind"] != "COMPOSITE" or ult_row["voided"]:
                return None
            cur = ult_row
        else:
            return None

    def_rec = cur["fields"].get(segs[-1])
    if def_rec is None or def_rec["status"] != "已确认" or def_rec.get("result") is None:
        return None
    def_res = def_rec["result"]
    if def_res["value_kind"] != "定义数据" or def_res["status"] != "已确认":
        return None
    target = rt._find_composite_instance(def_res["child_instance_id"])
    if target is not None and not target["voided"] and target["type"] == "def/core/value_type_def":
        return target
    return None


def _render_value_type_def_base_name(rt, vtd_inst, base_val, visited_ids):
    """无任何限定时渲染 value_type_def#base：内置类型取中文名，活跃树动态基础递归渲染，未落地 dyn/… 原样回退。"""
    if base_val in _BUILTIN_NAME_MAP:
        return _BUILTIN_NAME_MAP[base_val]
    if base_val.startswith("dyn/"):
        dyn_vtd = _find_active_value_type_def_for_dyn(rt, vtd_inst["execution_id"], base_val)
        if dyn_vtd is not None and dyn_vtd["ident"] not in visited_ids:
            return _render_instance_internal(rt, dyn_vtd["ident"], visited_ids)
        return base_val
    if base_val.startswith("{") and base_val.endswith("}"):
        path_vtd = _find_active_value_type_def_for_path(rt, vtd_inst, base_val)
        if path_vtd is not None and path_vtd["ident"] not in visited_ids:
            return _render_instance_internal(rt, path_vtd["ident"], visited_ids)
        return base_val
    t_entry = rt._get_composite_type_entry(base_val)
    if t_entry is not None:
        return t_entry["name"]
    return base_val


def _render_value_type_def(rt, inst, visited_ids):
    base_rec = inst["fields"]["base"]
    if base_rec["status"] != "已确认" or base_rec.get("result") is None or base_rec["result"]["status"] != "已确认":
        return "（待补：基础）"
    base_val = base_rec["result"]["value"]

    # 1. 可选值部分
    opts_rec = inst["fields"]["options"]
    oo_rec = inst["fields"]["options_ordered"]
    opts_items = opts_rec.get("items", [])
    oo_confirmed = (
        oo_rec["status"] == "已确认"
        and oo_rec.get("result") is not None
        and oo_rec["result"]["status"] == "已确认"
    )
    oo_val = oo_rec["result"]["value"] if oo_confirmed else None

    if opts_rec["status"] == "已确认" and len(opts_items) == 0:
        options_part = None
    elif len(opts_items) == 0:
        options_part = "（待补：可选值）"
        if oo_confirmed and oo_val == "是":
            options_part += "（有序）"
    else:
        rendered_opts = []
        for it in opts_items:
            if it["status"] == "已确认":
                rendered_opts.append(it["value"])
            else:
                rendered_opts.append("（待补：可选值）")
        options_part = "、".join(rendered_opts)
        if oo_confirmed:
            if oo_val == "是":
                options_part += "（有序）"
        else:
            options_part += "（（待补：可选值有序））"

    # 2. 上下界部分
    def _bound_display(field_ident, field_cn_name):
        rec = inst["fields"][field_ident]
        if rec["status"] == "已确认":
            res = rec.get("result")
            if res is None:
                return None
            if res["status"] == "已确认":
                return res["value"]
        return f"（待补：{field_cn_name}）"

    min_str = _bound_display("min_value", "最小值")
    max_str = _bound_display("max_value", "最大值")
    if min_str is not None and max_str is not None:
        bounds_part = f"{min_str} ~ {max_str}"
    elif min_str is not None:
        bounds_part = f"不低于 {min_str}"
    elif max_str is not None:
        bounds_part = f"不高于 {max_str}"
    else:
        bounds_part = None

    non_empty = [p for p in (options_part, bounds_part) if p is not None]
    if not non_empty:
        return _render_value_type_def_base_name(rt, inst, base_val, visited_ids)
    return "，".join(non_empty)


def _render_composite_type_def(inst):
    name_rec = inst["fields"]["name"]
    if (name_rec["status"] == "已确认"
            and name_rec.get("result") is not None
            and name_rec["result"]["status"] == "已确认"):
        return name_rec["result"]["value"]
    return "（待补：名称）"


def _render_confirmed_extraction(rt, host_inst, er, visited_ids):
    vk = er["value_kind"]
    if vk == "字面量":
        return er["value"]
    if vk == "下层实例":
        child_rendered = _render_instance_internal(rt, er["child_instance_id"], visited_ids)
        return _strip_one_trailing_sentence_punct(child_rendered)
    if vk == "定义数据":
        return _render_instance_internal(rt, er["child_instance_id"], visited_ids)
    if vk == "引用":
        ref_row = rt._find_any_instance(er["ref_target_id"])
        require_active = not host_inst["voided"]
        ult_row, landed = rt._chase_ref_to_ultimate_row(ref_row, require_active=require_active)
        if ult_row is None or landed is None:
            ult_row, landed = rt._chase_ref_to_ultimate_row(ref_row, require_active=False)
        if ult_row["node_kind"] == "COMPOSITE":
            comp_rendered = _render_instance_internal(rt, ult_row["ident"], visited_ids)
            return _strip_one_trailing_sentence_punct(comp_rendered)
        # LIST_ITEM_LEAF（最终目标为值类型列表项）
        if landed["status"] == "已确认":
            return landed["value"]
        ult_parent = rt._find_composite_instance(ult_row["parent_instance_id"])
        ult_entry = rt._get_composite_type_entry(ult_parent["type"])
        ult_f_def = next(f for f in ult_entry["fields"] if f["identifier"] == ult_row["parent_field"])
        return f"（待补：{ult_f_def['name']}）"
    raise ValueError(f"未知的 value_kind：{vk!r}")


def _render_field_slot(rt, inst, f_def, f_rec, visited_ids):
    fname = f_def["name"]
    placeholder = f"（待补：{fname}）"
    if f_def["quantity"] != "列表":
        if f_rec["status"] != "已确认":
            return placeholder
        er = f_rec.get("result")
        if er is None or er["status"] != "已确认":
            return placeholder
        return _render_confirmed_extraction(rt, inst, er, visited_ids)

    # 列表字段
    items = f_rec.get("items", [])
    if not items:
        return "" if f_rec["status"] == "已确认" else placeholder
    rendered_items = []
    for it in items:
        if it["status"] != "已确认":
            rendered_items.append(placeholder)
        else:
            rendered_items.append(_render_confirmed_extraction(rt, inst, it, visited_ids))
    return "、".join(rendered_items)


def _is_fragment_confirmed_empty(f_def, f_rec):
    if f_rec["status"] != "已确认":
        return False
    if f_def["quantity"] == "可选":
        return f_rec.get("result") is None
    if f_def["quantity"] == "列表":
        return len(f_rec.get("items", ())) == 0
    return False


def _render_template_parts(rt, inst, parts, f_def_by_id, visited_ids):
    out = []
    for p in parts:
        if "text" in p:
            out.append(p["text"])
        elif "slot" in p:
            fid = p["slot"]
            out.append(_render_field_slot(rt, inst, f_def_by_id[fid], inst["fields"][fid], visited_ids))
        else:
            fparts = p["fragment"]
            nullable_fid = next(
                (
                    fp["slot"]
                    for fp in fparts
                    if "slot" in fp and f_def_by_id[fp["slot"]]["quantity"] in ("可选", "列表")
                ),
                None,
            )
            if nullable_fid is not None and _is_fragment_confirmed_empty(
                f_def_by_id[nullable_fid], inst["fields"][nullable_fid]
            ):
                out.append(p["empty"])
            else:
                out.append(_render_template_parts(rt, inst, fparts, f_def_by_id, visited_ids))
    return "".join(out)


def _render_instance_internal(rt, instance_ident, visited_ids):
    inst = rt._find_composite_instance(instance_ident)
    if inst is None:
        raise ValueError(f"未找到复合实例：{instance_ident!r}")
    ty = inst["type"]
    next_visited = visited_ids | {inst["ident"]}
    if ty == "def/core/composite_type_def":
        return _render_composite_type_def(inst)
    if ty == "def/core/value_type_def":
        return _render_value_type_def(rt, inst, next_visited)

    t_entry = rt._get_composite_type_entry(ty)
    tmpl = S.template(t_entry["sentence"])
    assert "ok" in tmpl, f"类型 {ty} 定义句解析失败：{t_entry['sentence']!r}"
    f_def_by_id = {f["identifier"]: f for f in t_entry["fields"]}
    return _render_template_parts(rt, inst, tmpl["ok"]["parts"], f_def_by_id, next_visited)


def render_instance(rt, instance_ident):
    """按规范五、14 与 R6 顶层渲染指定 COMPOSITE 实例（顶层保留句末标点）。"""
    return _render_instance_internal(rt, instance_ident, frozenset())


METHODS = {
    "unit.render": "render",
}


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability not in METHODS:
        raise ValueError(f"未知能力：{capability}")
    if not isinstance(inp, dict):
        rt = RenderRuntime(state=None, capability=capability)
        empty_snap = rt.export_state()
        return {"error": "FORMAT_STRUCTURE_INVALID"}, copy.deepcopy(empty_snap), empty_snap
    rt = RenderRuntime(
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


def verify_post_state(capability, _inp, _res, before, after):
    """unit.render 为纯只读能力，无论返回 ok 或 error，执行前后状态快照必须逐字一致。"""
    if capability not in METHODS:
        return f"后状态核对尚未支持：{capability}"
    return None if after == before else "纯只读能力 unit.render 执行后状态发生了变化"


def run(capability, inp):
    res, _, _ = execute_with_state(capability, inp)
    return res
