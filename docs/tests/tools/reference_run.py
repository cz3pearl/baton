#!/usr/bin/env python3
"""阶段 5 第 8 层执行器（计划 5.1 骨架能力与 5.8 单环节闭环能力 run.*）的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》四、1（S4），五、2–9，五、11–12（G1–G4），五、14–16，第六部分，
以及 docs/tests/README.md 第三节第 9 小节：
- 第 A 级运行态（SkeletonRuntime 继承 ProbRuntime）：完整实现 baton-step-script/1 白名单校验器、
  StepScriptDriver、run.start_skeleton、run.resume_skeleton、run.get_state（永久固定骨架结束判定口径，
  不访问 AI 表与 run_unassigned 表）；
- 第 C 级运行态（复用 reference_unit.ReconRuntime）：实现同轮两阶段依赖调度与暂缓解锁引擎 ExecutionEngine，
  公开 run.execute 与 run.resume（含增量解锁不重跑既有已执行校验、四项充要条件实例完成与未归属收敛）。
"""
from collections import OrderedDict
import copy
import json

import reference_ai as AI
import reference_check as C
import reference_inst as INST
import reference_lex as L
import reference_link as RL
import reference_model as M
import reference_prob as PROB
import reference_render as RENDER
import reference_src as SRC
import reference_unit as UNIT

CaseStateError = PROB.CaseStateError

STEP_SCRIPT_ACTIONS = frozenset({
    "confirm_literal",
    "confirm_empty",
    "confirm_ref",
    "confirm_composite",
    "fail_problem",
})
STEP_SCRIPT_PROBLEM_KINDS = frozenset({
    "缺失",
    "不清楚",
    "矛盾",
    "遗漏",
    "未列全",
    "重复",
})


# =====================================================================
# baton-step-script/1 脚本全层白名单校验器（5.1）
# =====================================================================

def _validate_nonempty_mat_pos_list(raw_list, err_code="STEP_SCRIPT_INVALID"):
    if not isinstance(raw_list, list) or not raw_list:
        raise M.Bad(err_code)
    out = []
    for mp in raw_list:
        if not isinstance(mp, str) or "error" in L.material_position(mp):
            raise M.Bad(err_code)
        out.append(mp)
    return out


def validate_step_script_obj(raw_script):
    """严格白名单校验并规范化 baton-step-script/1 对象；任何结构、键、词法或取值违规统一抛 M.Bad('STEP_SCRIPT_INVALID')。"""
    if not isinstance(raw_script, dict) or not raw_script:
        raise M.Bad("STEP_SCRIPT_INVALID")
    for v in raw_script.values():
        if v is None:
            raise M.Bad("STEP_SCRIPT_INVALID")
    if set(raw_script.keys()) != {"format", "steps"}:
        raise M.Bad("STEP_SCRIPT_INVALID")
    if raw_script["format"] != "baton-step-script/1":
        raise M.Bad("STEP_SCRIPT_INVALID")
    raw_steps = raw_script["steps"]
    if not isinstance(raw_steps, list):
        raise M.Bad("STEP_SCRIPT_INVALID")

    norm_steps = []
    for stp in raw_steps:
        if not isinstance(stp, dict) or not stp:
            raise M.Bad("STEP_SCRIPT_INVALID")
        for v in stp.values():
            if v is None or v == {} or v == []:
                raise M.Bad("STEP_SCRIPT_INVALID")
        if "match" not in stp or "action" not in stp:
            raise M.Bad("STEP_SCRIPT_INVALID")

        m_raw = stp["match"]
        if not isinstance(m_raw, dict) or not m_raw:
            raise M.Bad("STEP_SCRIPT_INVALID")
        for mv in m_raw.values():
            if mv is None or mv == {} or mv == []:
                raise M.Bad("STEP_SCRIPT_INVALID")
        if not set(m_raw.keys()) <= {"field", "type", "instance_position"} or "field" not in m_raw:
            raise M.Bad("STEP_SCRIPT_INVALID")
        m_field = m_raw["field"]
        if not isinstance(m_field, str) or "error" in L.identifier(m_field):
            raise M.Bad("STEP_SCRIPT_INVALID")
        norm_match = OrderedDict([("field", m_field)])
        if "type" in m_raw:
            m_ty = m_raw["type"]
            if not isinstance(m_ty, str):
                raise M.Bad("STEP_SCRIPT_INVALID")
            if m_ty not in INST.R6_BUILTIN_COMPOSITES:
                tr = L.type_ref(m_ty)
                if "error" in tr or tr["ok"]["kind"] != "static" or "version" not in tr["ok"]:
                    raise M.Bad("STEP_SCRIPT_INVALID")
            norm_match["type"] = m_ty
        if "instance_position" in m_raw:
            m_ipos = m_raw["instance_position"]
            if not isinstance(m_ipos, str) or "error" in L.instance_position(m_ipos):
                raise M.Bad("STEP_SCRIPT_INVALID")
            norm_match["instance_position"] = m_ipos

        times = 1
        if "times" in stp:
            t_val = stp["times"]
            if not (isinstance(t_val, int) and not isinstance(t_val, bool) and 1 <= t_val <= 1000):
                raise M.Bad("STEP_SCRIPT_INVALID")
            times = t_val

        act = stp["action"]
        if not isinstance(act, str) or act not in STEP_SCRIPT_ACTIONS:
            raise M.Bad("STEP_SCRIPT_INVALID")

        norm_step = OrderedDict([
            ("match", norm_match),
            ("times", times),
            ("action", act),
        ])

        if act == "confirm_literal":
            if not set(stp.keys()) <= {"match", "times", "action", "value", "materials"} or "value" not in stp:
                raise M.Bad("STEP_SCRIPT_INVALID")
            val = stp["value"]
            if isinstance(val, str):
                if not val or "\x00" in val:
                    raise M.Bad("STEP_SCRIPT_INVALID")
                norm_step["value"] = val
            elif isinstance(val, list) and val:
                vals = []
                for elem in val:
                    if not isinstance(elem, str) or not elem or "\x00" in elem:
                        raise M.Bad("STEP_SCRIPT_INVALID")
                    vals.append(elem)
                norm_step["value"] = vals
            else:
                raise M.Bad("STEP_SCRIPT_INVALID")
            if "materials" in stp:
                norm_step["materials"] = _validate_nonempty_mat_pos_list(stp["materials"])

        elif act == "confirm_empty":
            if not set(stp.keys()) <= {"match", "times", "action"}:
                raise M.Bad("STEP_SCRIPT_INVALID")

        elif act == "confirm_ref":
            if not set(stp.keys()) <= {"match", "times", "action", "target_index", "target_indices", "materials"}:
                raise M.Bad("STEP_SCRIPT_INVALID")
            has_single = "target_index" in stp
            has_multi = "target_indices" in stp
            if has_single == has_multi:
                raise M.Bad("STEP_SCRIPT_INVALID")
            if has_single:
                ti = stp["target_index"]
                if not (isinstance(ti, int) and not isinstance(ti, bool) and 1 <= ti <= L.MAX_INT):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                norm_step["target_index"] = ti
            else:
                tis = stp["target_indices"]
                if not isinstance(tis, list) or not tis:
                    raise M.Bad("STEP_SCRIPT_INVALID")
                for ti in tis:
                    if not (isinstance(ti, int) and not isinstance(ti, bool) and 1 <= ti <= L.MAX_INT):
                        raise M.Bad("STEP_SCRIPT_INVALID")
                norm_step["target_indices"] = list(tis)
            if "materials" in stp:
                norm_step["materials"] = _validate_nonempty_mat_pos_list(stp["materials"])

        elif act == "confirm_composite":
            if not set(stp.keys()) <= {"match", "times", "action", "materials", "item_materials"}:
                raise M.Bad("STEP_SCRIPT_INVALID")
            if "materials" in stp and "item_materials" in stp:
                raise M.Bad("STEP_SCRIPT_INVALID")
            if "materials" in stp:
                norm_step["materials"] = _validate_nonempty_mat_pos_list(stp["materials"])
            if "item_materials" in stp:
                im_raw = stp["item_materials"]
                if not isinstance(im_raw, list) or not im_raw:
                    raise M.Bad("STEP_SCRIPT_INVALID")
                norm_step["item_materials"] = [_validate_nonempty_mat_pos_list(sub) for sub in im_raw]

        else:
            # fail_problem
            if (not set(stp.keys()) <= {"match", "times", "action", "problem_kind", "reason"}
                    or "problem_kind" not in stp
                    or "reason" not in stp):
                raise M.Bad("STEP_SCRIPT_INVALID")
            pk = stp["problem_kind"]
            rsn = stp["reason"]
            if not isinstance(pk, str) or pk not in STEP_SCRIPT_PROBLEM_KINDS:
                raise M.Bad("STEP_SCRIPT_INVALID")
            if not INST._plain_text_ok(rsn):
                raise M.Bad("STEP_SCRIPT_INVALID")
            norm_step["problem_kind"] = pk
            norm_step["reason"] = rsn

        norm_steps.append(norm_step)

    return OrderedDict([
        ("format", "baton-step-script/1"),
        ("steps", norm_steps),
    ])


# =====================================================================
# 第 8 层启动输入（raw_docs 与 materials 互斥二选一）第 1–2 层公共校验
# =====================================================================

def _check_start_body_layer1(body, extra_required, optional, has_state):
    if not body:
        raise M.Bad("FORMAT_STRUCTURE_INVALID")
    for v in body.values():
        if v is None or v == {} or v == []:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
    allowed = set(extra_required) | set(optional) | {"raw_docs", "materials"}
    if not has_state and "state" in body:
        raise M.Bad("FORMAT_KEY_UNKNOWN")
    if not set(body.keys()) <= allowed:
        raise M.Bad("FORMAT_KEY_UNKNOWN")
    for rk in extra_required:
        if rk not in body:
            raise M.Bad("FORMAT_KEY_MISSING")
    has_raw = "raw_docs" in body
    has_mat = "materials" in body
    if not has_raw and not has_mat:
        raise M.Bad("FORMAT_KEY_MISSING")
    if has_raw and has_mat:
        raise M.Bad("FORMAT_STRUCTURE_INVALID")


def _validate_raw_docs_or_materials_layer2(body):
    """第 2 层校验 raw_docs 或 materials；返回 ('raw_docs', [(source, content), ...]) 或 ('materials', [pos, ...])。"""
    if "raw_docs" in body:
        raw_docs = body["raw_docs"]
        if not isinstance(raw_docs, list):
            raise M.Bad("FORMAT_VALUE_INVALID")
        parsed_docs = []
        for elem in raw_docs:
            if isinstance(elem, str):
                if not SRC._is_valid_doc_content(elem):
                    raise M.Bad("MATERIAL_CONTENT_EMPTY")
                parsed_docs.append(("原始数据", elem))
            elif isinstance(elem, dict):
                if not elem:
                    raise M.Bad("FORMAT_STRUCTURE_INVALID")
                for ev in elem.values():
                    if ev is None or ev == {} or ev == []:
                        raise M.Bad("FORMAT_STRUCTURE_INVALID")
                if not set(elem.keys()) <= {"content", "source"}:
                    raise M.Bad("FORMAT_KEY_UNKNOWN")
                if "content" not in elem:
                    raise M.Bad("FORMAT_KEY_MISSING")
                src = "原始数据"
                if "source" in elem:
                    s_val = elem["source"]
                    if not isinstance(s_val, str) or s_val not in ("原始数据", "用户补充"):
                        raise M.Bad("FORMAT_VALUE_INVALID")
                    src = s_val
                if not SRC._is_valid_doc_content(elem["content"]):
                    raise M.Bad("MATERIAL_CONTENT_EMPTY")
                parsed_docs.append((src, elem["content"]))
            elif elem is None:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            else:
                raise M.Bad("FORMAT_VALUE_INVALID")
        return ("raw_docs", parsed_docs)

    mats = body["materials"]
    if not isinstance(mats, list):
        raise M.Bad("FORMAT_VALUE_INVALID")
    out_mats = []
    for mp in mats:
        if not isinstance(mp, str) or "error" in L.material_position(mp):
            raise M.Bad("MATERIAL_POSITION_INVALID")
        out_mats.append(mp)
    return ("materials", out_mats)


def _find_active_root_instance(rt, eid):
    return next(
        (
            r for r in rt.instance_rows
            if r["execution_id"] == eid
            and r["node_kind"] == "COMPOSITE"
            and r["parent_instance_id"] is None
            and not r["voided"]
        ),
        None,
    )


def _export_exec_instances_and_problems(rt, eid):
    insts = [
        rt._snapshot_instance(r)
        for r in rt.instance_rows
        if r["node_kind"] == "COMPOSITE" and r["execution_id"] == eid
    ]
    probs = [rt._snapshot_problem(p) for p in rt._problems_by_exec.get(eid, ())]
    return insts, probs


# =====================================================================
# 第 A 级运行态：SkeletonRuntime 与 StepScriptDriver（计划 5.1）
# =====================================================================

class SkeletonRuntime(PROB.ProbRuntime):
    """步骤 5.1 第 A 级运行态（V5–V11）：严格隔离 AI 表与 run_unassigned 表，实现执行器骨架与字段依赖调度。"""

    # 同源复用 UnitAiRuntime 中不涉及 AI 账本的纯参数绑定与依赖解锁推导方法
    _type_plan_map = staticmethod(UNIT.UnitAiRuntime._type_plan_map)
    _validate_and_bind_inline_composite = UNIT.UnitAiRuntime._validate_and_bind_inline_composite
    _validate_and_bind_single_comp_value = UNIT.UnitAiRuntime._validate_and_bind_single_comp_value
    validate_and_bind_params_layer3 = UNIT.UnitAiRuntime.validate_and_bind_params_layer3
    _comp_bound_to_param_subsnapshot = UNIT.UnitAiRuntime._comp_bound_to_param_subsnapshot
    are_field_dependencies_ready = UNIT.UnitAiRuntime.are_field_dependencies_ready
    _check_path_confirmed_to_end = UNIT.UnitAiRuntime._check_path_confirmed_to_end
    compute_child_arguments = UNIT.UnitAiRuntime.compute_child_arguments
    _eval_arg_path_by_ref = UNIT.UnitAiRuntime._eval_arg_path_by_ref
    _walk_inst_path_for_ref_ids = UNIT.UnitAiRuntime._walk_inst_path_for_ref_ids
    _walk_inline_path_for_ref_ids = UNIT.UnitAiRuntime._walk_inline_path_for_ref_ids
    _eval_arg_path_by_value = UNIT.UnitAiRuntime._eval_arg_path_by_value
    _walk_inst_path_for_value_snap = UNIT.UnitAiRuntime._walk_inst_path_for_value_snap
    _walk_inline_path_for_value_snap = UNIT.UnitAiRuntime._walk_inline_path_for_value_snap
    derive_bound_params_along_ancestors = UNIT.UnitAiRuntime.derive_bound_params_along_ancestors

    def _load_state(self, state, capability=None, state_present=False):
        super()._load_state(state, capability=capability, state_present=state_present)
        if state_present:
            RENDER.validate_stage5_exec_instance_consistency(self)

    def _are_skeleton_field_deps_ready(self, inst, tp_map, bound_params, to_field):
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            # def/core/value_type_def 中 {base} 字段依赖首字段 base 已确认
            if inst["type"] == "def/core/value_type_def" and to_field in ("options", "min_value", "max_value"):
                return inst["fields"]["base"]["status"] == "已确认"
            return True
        t_plan = tp_map[inst["type"]]
        return UNIT.UnitAiRuntime.are_field_dependencies_ready(
            self, inst, t_plan, tp_map, bound_params, to_field
        )

    def _derive_skeleton_bound_params(self, target_inst, plan):
        """在 5.1 骨架运行态下沿活跃祖先链推导 target_inst 的 bound_params（R6 内置定义实例无参数）。"""
        if target_inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return OrderedDict()
        params_map = UNIT.UnitAiRuntime.derive_bound_params_along_ancestors(
            self, target_inst, plan, {}
        )
        return params_map[target_inst["ident"]]

    def _match_step_slot(self, slots, inst, fid):
        inst_pos = self._derive_instance_position(inst)
        inst_ty = inst["type"]
        for sl in slots:
            if sl["remaining"] <= 0:
                continue
            m = sl["match"]
            if m["field"] != fid:
                continue
            if "type" in m and m["type"] != inst_ty:
                continue
            if "instance_position" in m and m["instance_position"] != inst_pos:
                continue
            return sl
        return None

    def _validate_script_materials_in_exec(self, eid, mats):
        for mp in mats:
            try:
                self._validate_material_in_exec(eid, mp)
            except M.Bad:
                raise M.Bad("STEP_SCRIPT_INVALID")

    def _execute_skeleton_step_on_field(self, plan, tp_map, inst, t_entry, f_idx, f_def, bound_params, slot, advanced_fields):
        eid = inst["execution_id"]
        fid = f_def["identifier"]
        fq = f_def["quantity"]
        is_list = (fq == "列表")
        inst_pos = self._derive_instance_position(inst)
        field_pos = f"{inst_pos}/{fid}"
        act = slot["action"]
        slot["remaining"] -= 1

        is_r6_host = (inst["type"] in INST.R6_BUILTIN_COMPOSITES)
        is_def_field = (not is_r6_host and f_def.get("type") in C.DEF_TYPES)
        default_src_kind = "定义" if (is_r6_host or is_def_field) else "原文"

        if not inst["materials"]:
            raise M.Bad("STEP_SCRIPT_INVALID")
        default_first_mat = [inst["materials"][0]["position"]]

        created_children = []

        if act == "confirm_empty":
            if fq == "可选":
                put_res = self.put_field({"instance_id": inst["ident"], "field": fid, "status": "已确认"})
            elif is_list and f_def.get("list_spec", {}).get("min_items", 0) == 0:
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "items": [],
                })
            else:
                raise M.Bad("STEP_SCRIPT_INVALID")
            if "error" in put_res:
                raise M.Bad(put_res["error"] if put_res["error"] == "STORAGE_CONFLICT" else "STEP_SCRIPT_INVALID")

        elif act == "confirm_literal":
            if "ref_target" in f_def:
                raise M.Bad("STEP_SCRIPT_INVALID")
            ft = f_def["type"]
            is_val_type = (
                ft in C.VALUE_BUILTINS
                or (inst["type"] == "def/core/value_type_def" and ft == "{base}")
                or (not is_r6_host and ft.startswith("{") and self._static_dynamic_def_kind(t_entry, f_idx, ft) == "def/core/value_type_def")
            )
            if not is_val_type:
                raise M.Bad("STEP_SCRIPT_INVALID")

            mats = slot.get("materials", default_first_mat)
            self._validate_script_materials_in_exec(eid, mats)
            val = slot["value"]

            if not is_list:
                if not isinstance(val, str):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "result": OrderedDict([
                        ("value_kind", "字面量"),
                        ("value", val),
                        ("source", OrderedDict([("kind", default_src_kind), ("materials", list(mats))])),
                        ("status", "已确认"),
                    ]),
                })
            else:
                if not isinstance(val, list):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                ls = f_def.get("list_spec", {})
                if len(val) < ls.get("min_items", 0) or ("max_items" in ls and len(val) > ls["max_items"]):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                if "materials" in slot and len(mats) not in (1, len(val)):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                er_items = []
                for idx_i, v_str in enumerate(val):
                    item_mats = [mats[idx_i]] if ("materials" in slot and len(mats) == len(val)) else list(mats)
                    er_items.append(OrderedDict([
                        ("value_kind", "字面量"),
                        ("value", v_str),
                        ("source", OrderedDict([("kind", default_src_kind), ("materials", item_mats)])),
                        ("status", "已确认"),
                    ]))
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "items": er_items,
                })
            if "error" in put_res:
                raise M.Bad(put_res["error"] if put_res["error"] == "STORAGE_CONFLICT" else "STEP_SCRIPT_INVALID")

        elif act == "confirm_ref":
            if "ref_target" not in f_def:
                raise M.Bad("STEP_SCRIPT_INVALID")
            rt_name = f_def["ref_target"]
            if rt_name.startswith("$"):
                bp = bound_params.get(rt_name[1:])
                if bp is None or bp["passing_mode"] != "按引用":
                    raise M.Bad("STEP_SCRIPT_INVALID")
                cand_ids = list(bp["item_ids"])
            else:
                cand_ids = [it["item_id"] for it in inst["fields"][rt_name]["items"]]

            mats = slot.get("materials", default_first_mat)
            self._validate_script_materials_in_exec(eid, mats)

            if not is_list:
                if "target_index" not in slot:
                    raise M.Bad("STEP_SCRIPT_INVALID")
                t_idx = slot["target_index"]
                if t_idx < 1 or t_idx > len(cand_ids):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "result": OrderedDict([
                        ("value_kind", "引用"),
                        ("ref_target_id", cand_ids[t_idx - 1]),
                        ("source", OrderedDict([("kind", "原文"), ("materials", list(mats))])),
                        ("status", "已确认"),
                    ]),
                })
            else:
                if "target_indices" not in slot:
                    raise M.Bad("STEP_SCRIPT_INVALID")
                t_indices = slot["target_indices"]
                ls = f_def.get("list_spec", {})
                if len(t_indices) < ls.get("min_items", 0) or ("max_items" in ls and len(t_indices) > ls["max_items"]):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                if any(ti < 1 or ti > len(cand_ids) for ti in t_indices):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                if "materials" in slot and len(mats) not in (1, len(t_indices)):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                er_items = []
                for idx_i, ti in enumerate(t_indices):
                    item_mats = [mats[idx_i]] if ("materials" in slot and len(mats) == len(t_indices)) else list(mats)
                    er_items.append(OrderedDict([
                        ("value_kind", "引用"),
                        ("ref_target_id", cand_ids[ti - 1]),
                        ("source", OrderedDict([("kind", "原文"), ("materials", item_mats)])),
                        ("status", "已确认"),
                    ]))
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "items": er_items,
                })
            if "error" in put_res:
                raise M.Bad(put_res["error"] if put_res["error"] == "STORAGE_CONFLICT" else "STEP_SCRIPT_INVALID")

        elif act == "confirm_composite":
            if "ref_target" in f_def:
                raise M.Bad("STEP_SCRIPT_INVALID")
            ft = f_def["type"]
            if ft in C.VALUE_BUILTINS or ft.startswith("{"):
                raise M.Bad("STEP_SCRIPT_INVALID")

            er_vk = "定义数据" if is_def_field else "下层实例"
            if not is_list:
                if "item_materials" in slot:
                    raise M.Bad("STEP_SCRIPT_INVALID")
                c_mats = slot.get("materials", [m["position"] for m in inst["materials"]])
                self._validate_script_materials_in_exec(eid, c_mats)
                cc_res = self.create_child({
                    "parent_instance_id": inst["ident"],
                    "field": fid,
                    "type": ft,
                    "materials": list(c_mats),
                })
                if "error" in cc_res:
                    raise M.Bad(cc_res["error"] if cc_res["error"] == "STORAGE_CONFLICT" else "STEP_SCRIPT_INVALID")
                cid = cc_res["ok"]["instance"]["instance_id"]
                created_children.append(self._find_composite_instance(cid))
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "result": OrderedDict([
                        ("value_kind", er_vk),
                        ("child_instance_id", cid),
                        ("source", OrderedDict([("kind", default_src_kind), ("materials", list(c_mats))])),
                        ("status", "已确认"),
                    ]),
                })
                if "error" in put_res:
                    raise M.Bad(put_res["error"] if put_res["error"] == "STORAGE_CONFLICT" else "STEP_SCRIPT_INVALID")
            else:
                if "item_materials" not in slot or is_def_field:
                    raise M.Bad("STEP_SCRIPT_INVALID")
                item_mats_2d = slot["item_materials"]
                ls = f_def.get("list_spec", {})
                if len(item_mats_2d) < ls.get("min_items", 0) or ("max_items" in ls and len(item_mats_2d) > ls["max_items"]):
                    raise M.Bad("STEP_SCRIPT_INVALID")
                for sub_mats in item_mats_2d:
                    self._validate_script_materials_in_exec(eid, sub_mats)
                er_items = []
                for seq_i, sub_mats in enumerate(item_mats_2d, 1):
                    cc_res = self.create_child({
                        "parent_instance_id": inst["ident"],
                        "field": fid,
                        "item_seq": seq_i,
                        "type": ft,
                        "materials": list(sub_mats),
                    })
                    if "error" in cc_res:
                        raise M.Bad(cc_res["error"] if cc_res["error"] == "STORAGE_CONFLICT" else "STEP_SCRIPT_INVALID")
                    cid = cc_res["ok"]["instance"]["instance_id"]
                    created_children.append(self._find_composite_instance(cid))
                    er_items.append(OrderedDict([
                        ("value_kind", "下层实例"),
                        ("child_instance_id", cid),
                        ("source", OrderedDict([("kind", default_src_kind), ("materials", list(sub_mats))])),
                        ("status", "已确认"),
                    ]))
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "items": er_items,
                })
                if "error" in put_res:
                    raise M.Bad(put_res["error"] if put_res["error"] == "STORAGE_CONFLICT" else "STEP_SCRIPT_INVALID")

        else:
            # fail_problem
            pkind = slot["problem_kind"]
            if pkind in ("重复", "未列全") and not is_list:
                raise M.Bad("STEP_SCRIPT_INVALID")
            fa_name = "列全核验" if (is_list and pkind in ("重复", "未列全")) else "抽取查找"
            rec_res = self.record(OrderedDict([
                ("execution_id", eid),
                ("kind", pkind),
                ("position", field_pos),
                ("found_at", OrderedDict([("kind", "核验"), ("name", fa_name)])),
                ("judgment", OrderedDict([
                    ("kind", "判断"),
                    ("conclusion", "不通过"),
                    ("reason", slot["reason"]),
                ])),
            ]))
            if "error" in rec_res:
                raise M.Bad(rec_res["error"])
            pid = rec_res["ok"]["problem"]["problem_id"]
            hand_act = "交给设计" if pkind == "重复" else "交给用户"
            step_res = self.append_step({
                "execution_id": eid,
                "problem_id": pid,
                "action": hand_act,
                "result": "骨架步骤脚本标记未解决并交出",
            })
            if "error" in step_res:
                raise M.Bad(step_res["error"])
            resv_res = self.resolve({
                "execution_id": eid,
                "problem_id": pid,
                "action": hand_act,
                "involved_fields": [field_pos],
            })
            if "error" in resv_res:
                raise M.Bad(resv_res["error"])

        advanced_fields.append(OrderedDict([
            ("instance_id", inst["ident"]),
            ("field", fid),
            ("position", field_pos),
            ("action", act),
            ("after_status", inst["fields"][fid]["status"]),
        ]))
        return created_children

    def _run_skeleton_schedule(self, ex, plan, canon_script):
        eid = ex["execution_id"]
        tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
        slots = []
        for stp in canon_script["steps"]:
            sl = copy.deepcopy(stp)
            sl["remaining"] = stp["times"]
            slots.append(sl)

        advanced_fields = []

        def _dfs_advance(inst):
            if inst is None or inst["voided"] or inst["status"] == "已完成":
                return False
            progressed_any = False
            t_entry = self._get_composite_type_entry(inst["type"])
            f_def_map = {f["identifier"]: (idx, f) for idx, f in enumerate(t_entry["fields"])}
            if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
                field_order = [f["identifier"] for f in t_entry["fields"]]
            else:
                field_order = tp_map[inst["type"]]["field_order"]

            for fid in field_order:
                f_idx, f_def = f_def_map[fid]
                f_rec = inst["fields"][fid]

                if f_rec["status"] == "待处理":
                    bound_params = self._derive_skeleton_bound_params(inst, plan)
                    if not self._are_skeleton_field_deps_ready(inst, tp_map, bound_params, fid):
                        continue
                    slot = self._match_step_slot(slots, inst, fid)
                    if slot is None:
                        raise M.Bad("STEP_SCRIPT_NO_MATCH")
                    new_children = self._execute_skeleton_step_on_field(
                        plan, tp_map, inst, t_entry, f_idx, f_def, bound_params, slot, advanced_fields
                    )
                    progressed_any = True
                    for c_inst in new_children:
                        _dfs_advance(c_inst)
                elif f_rec["status"] == "已确认":
                    # 深度优先进入已确认字段下的活跃未完成子实例（处理 resume_skeleton 下层恢复推进）
                    if f_rec["quantity"] != "列表":
                        er = f_rec.get("result")
                        if er is not None and er["value_kind"] in ("下层实例", "定义数据"):
                            c_inst = self._find_composite_instance(er["child_instance_id"])
                            if _dfs_advance(c_inst):
                                progressed_any = True
                    else:
                        for it in f_rec["items"]:
                            if it["value_kind"] == "下层实例":
                                c_inst = self._find_composite_instance(it["child_instance_id"])
                                if _dfs_advance(c_inst):
                                    progressed_any = True
            return progressed_any

        while True:
            active_root = _find_active_root_instance(self, eid)
            assert active_root is not None
            if not _dfs_advance(active_root):
                break

        # 自底向上按 5.1 永久固定骨架完结规则流转实例与执行状态
        active_root = _find_active_root_instance(self, eid)

        def _complete_bottom_up(inst):
            if inst is None or inst["voided"]:
                return True
            if inst["status"] == "已完成":
                return True
            all_children_done = True
            for row in self.instance_rows:
                if (row["node_kind"] == "COMPOSITE"
                        and not row["voided"]
                        and row["parent_instance_id"] == inst["ident"]):
                    if not _complete_bottom_up(row):
                        all_children_done = False
            all_fields_confirmed = all(fr["status"] == "已确认" for fr in inst["fields"].values())
            if all_fields_confirmed and all_children_done:
                inst["status"] = "已完成"
                return True
            return False

        _complete_bottom_up(active_root)

        exec_probs = self._problems_by_exec.get(eid, ())
        superseded_pids = {p["cause_problem_id"] for p in exec_probs if p.get("cause_problem_id") is not None}
        has_unresolved_prob = any(
            p["outcome"] is None and p["problem_id"] not in superseded_pids
            for p in exec_probs
        )
        if active_root["status"] == "已完成" and not has_unresolved_prob:
            ex["status"] = "已结束"
            ex["outcome"] = "完成"

        insts_out, probs_out = _export_exec_instances_and_problems(self, eid)
        return OrderedDict([
            ("execution", RL._canon_execution_snapshot(ex, include_plan=False)),
            ("root_instance_id", active_root["ident"]),
            ("advanced_fields", advanced_fields),
            ("instances", insts_out),
            ("problems", probs_out),
        ])

    # =====================================================================
    # 公开 5.1 三个骨架能力：start_skeleton、resume_skeleton、get_state
    # =====================================================================

    def start_skeleton(self, body):
        _check_start_body_layer1(
            body,
            extra_required=("execution_id", "step_script"),
            optional=(),
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② raw_docs/materials -> ③ step_script
        eid = self._require_exec_id_lex(body["execution_id"])
        mat_mode, mat_payload = _validate_raw_docs_or_materials_layer2(body)
        canon_script = validate_step_script_obj(body["step_script"])

        # 第 3 层：① EXECUTION_NOT_FOUND -> ② PLAN_NOT_FOUND -> ③ EXECUTION_STATE_INVALID
        #        -> ④ ENTRY_PARAMS_UNBOUND -> ⑤ MATERIAL_*
        ex = self._find_execution(eid)
        if ex is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        plan = ex.get("plan")
        if plan is None:
            return {"error": "PLAN_NOT_FOUND"}
        if ex["status"] != "已就绪":
            return {"error": "EXECUTION_STATE_INVALID"}

        tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
        entry_tp = tp_map[plan["entry_type"]]
        if entry_tp["params"]:
            return {"error": "ENTRY_PARAMS_UNBOUND"}

        if mat_mode == "materials":
            for mp in mat_payload:
                self._validate_material_in_exec(eid, mp)
            root_mats = list(mat_payload)
        else:
            root_mats = []
            for doc_src, doc_content in mat_payload:
                reg = self.register_doc({
                    "execution_id": eid,
                    "source": doc_src,
                    "content": doc_content,
                })
                if "error" in reg:
                    return reg
                root_mats.append(reg["ok"]["doc"]["doc"])

        ex["status"] = "执行中"
        cr = self.create_root({"execution_id": eid, "materials": root_mats})
        if "error" in cr:
            return cr

        ok = self._run_skeleton_schedule(ex, plan, canon_script)
        return {"ok": ok}

    def resume_skeleton(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id", "step_script"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② step_script
        eid = self._require_exec_id_lex(body["execution_id"])
        canon_script = validate_step_script_obj(body["step_script"])

        # 第 3 层：① EXECUTION_NOT_FOUND -> ② PLAN_NOT_FOUND -> ③ EXECUTION_STATE_INVALID -> ④ ROOT_INSTANCE_NOT_FOUND
        ex = self._find_execution(eid)
        if ex is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        plan = ex.get("plan")
        if plan is None:
            return {"error": "PLAN_NOT_FOUND"}
        if ex["status"] != "执行中":
            return {"error": "EXECUTION_STATE_INVALID"}
        active_root = _find_active_root_instance(self, eid)
        if active_root is None:
            return {"error": "ROOT_INSTANCE_NOT_FOUND"}

        tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
        if active_root["type"] not in tp_map or tp_map[active_root["type"]]["params"]:
            raise CaseStateError(f"活跃根实例 {active_root['ident']} 类型与执行计划不匹配或入口含未绑定参数")

        ok = self._run_skeleton_schedule(ex, plan, canon_script)
        return {"ok": ok}

    def get_state(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id",),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        eid = self._require_exec_id_lex(body["execution_id"])
        ex = self._find_execution(eid)
        if ex is None:
            return {"error": "EXECUTION_NOT_FOUND"}

        active_root = _find_active_root_instance(self, eid)
        insts_out, probs_out = _export_exec_instances_and_problems(self, eid)
        out = OrderedDict([("execution", RL._canon_execution_snapshot(ex, include_plan=False))])
        if active_root is not None:
            out["root_instance_id"] = active_root["ident"]
        out["instances"] = insts_out
        out["problems"] = probs_out
        return {"ok": out}


# =====================================================================
# 第 C 级第 8 层同轮两阶段执行引擎：ExecutionEngine（计划 5.8 run.execute / run.resume）
# =====================================================================

class ExecutionEngine:
    """绑定第 C 级 ReconRuntime，串联 5.1–5.8 实现单环节同轮两阶段调度、暂缓解锁、作废重建与增量恢复。"""

    def __init__(self, rt, ex, plan, model_instance, prompt_version, provider_info, script_slots, is_resume=False):
        self.rt = rt
        self.ex = ex
        self.eid = ex["execution_id"]
        self.plan = plan
        self.tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
        self.mi = model_instance
        self.pv = prompt_version
        self.provider_info = provider_info
        self.script_slots = script_slots
        self.is_resume = is_resume

        self.executed_field_checks = set()   # (inst_ident, fid, check_at)
        self.executed_type_checks = set()    # (inst_ident, tc_idx1)
        self.pending_regen_injections = {}   # (inst_ident, fid) -> ProblemSnapshot
        self.contradiction_regen_lineage = {}  # new_inst_ident -> p1 ProblemSnapshot
        self.pending_contradiction_p1 = {}     # new_inst_ident -> p1 ProblemSnapshot (awaiting Phase 1 outcome)
        self.omission_regen_lineage = {}       # new_inst_ident -> p1 ProblemSnapshot

        if is_resume:
            self._seed_pre_executed_checks_for_resume()

    # =====================================================================
    # run.resume 增量边界：识别调用前已执行完毕的校验（严禁重跑）
    # =====================================================================

    def _seed_pre_executed_checks_for_resume(self):
        rt = self.rt
        eid = self.eid

        # 识别本次 resume 前刚由用户补充确认（所在实例尚处 '处理中'）的字段位置，用于区分“暂停前早已完结”与“用户补充新解锁”
        user_resolved_positions = {
            rt._snapshot_problem(p)["position"]
            for p in rt._problems_by_exec.get(eid, ())
            if p.get("outcome") == "已解决（用户补充）"
        }
        newly_supplemented = set()  # (inst_ident, fid)
        active_insts = [
            r for r in rt.instance_rows
            if r["execution_id"] == eid
            and r["node_kind"] == "COMPOSITE"
            and not r["voided"]
            and r["type"] not in INST.R6_BUILTIN_COMPOSITES
        ]

        for inst in active_insts:
            if inst["status"] != "处理中":
                continue
            ipos = rt._derive_instance_position(inst)
            for fid, f_rec in inst["fields"].items():
                if f_rec["status"] != "已确认":
                    continue
                fpos = f"{ipos}/{fid}"
                is_user_src = False
                if f_rec["quantity"] != "列表":
                    er = f_rec.get("result")
                    if er is not None and er["source"]["kind"] == "用户补充":
                        is_user_src = True
                else:
                    if any(it["source"]["kind"] == "用户补充" for it in f_rec["items"]):
                        is_user_src = True
                if is_user_src or fpos in user_resolved_positions:
                    newly_supplemented.add((inst["ident"], fid))

        def _pre_pause_subtree_ready(c_inst, seen=None):
            if c_inst is None or c_inst["node_kind"] != "COMPOSITE" or c_inst["voided"]:
                return False
            if seen is None:
                seen = set()
            if c_inst["ident"] in seen:
                return True
            nxt = seen | {c_inst["ident"]}
            for fid, fr in c_inst["fields"].items():
                if fr["status"] != "已确认" or (c_inst["ident"], fid) in newly_supplemented:
                    return False
                if fr["quantity"] != "列表":
                    er = fr.get("result")
                    if er is None:
                        continue
                    if er["value_kind"] in ("下层实例", "定义数据"):
                        if not _pre_pause_subtree_ready(rt._find_composite_instance(er["child_instance_id"]), nxt):
                            return False
                    elif er["value_kind"] == "引用":
                        ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(er["ref_target_id"]), require_active=True)
                        if ult is None or landed is None or landed["status"] != "已确认":
                            return False
                        if ult["node_kind"] == "COMPOSITE" and not _pre_pause_subtree_ready(ult, nxt):
                            return False
                else:
                    for it in fr["items"]:
                        if it["value_kind"] == "下层实例":
                            if not _pre_pause_subtree_ready(rt._find_composite_instance(it["child_instance_id"]), nxt):
                                return False
                        elif it["value_kind"] == "引用":
                            ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(it["ref_target_id"]), require_active=True)
                            if ult is None or landed is None or landed["status"] != "已确认":
                                return False
                            if ult["node_kind"] == "COMPOSITE" and not _pre_pause_subtree_ready(ult, nxt):
                                return False
            return True

        def _pre_pause_field_ready(owner, fid):
            if (owner["ident"], fid) in newly_supplemented:
                return False
            fr = owner["fields"].get(fid)
            if fr is None or fr["status"] != "已确认":
                return False
            if fr["quantity"] != "列表":
                er = fr.get("result")
                if er is None:
                    return True
                if er["value_kind"] in ("下层实例", "定义数据"):
                    return _pre_pause_subtree_ready(rt._find_composite_instance(er["child_instance_id"]))
                if er["value_kind"] == "引用":
                    ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(er["ref_target_id"]), require_active=True)
                    if ult is None or landed is None or landed["status"] != "已确认":
                        return False
                    return True if ult["node_kind"] != "COMPOSITE" else _pre_pause_subtree_ready(ult)
                return True
            for it in fr["items"]:
                if it["value_kind"] == "下层实例":
                    if not _pre_pause_subtree_ready(rt._find_composite_instance(it["child_instance_id"])):
                        return False
                elif it["value_kind"] == "引用":
                    ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(it["ref_target_id"]), require_active=True)
                    if ult is None or landed is None or landed["status"] != "已确认":
                        return False
                    if ult["node_kind"] == "COMPOSITE" and not _pre_pause_subtree_ready(ult):
                        return False
            return True

        def _pre_pause_param_ready(bp):
            if bp["passing_mode"] == "按值":
                return True
            for iid in bp["item_ids"]:
                ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(iid), require_active=True)
                if ult is None or landed is None or landed["status"] != "已确认":
                    return False
                if ult["node_kind"] == "COMPOSITE" and not _pre_pause_subtree_ready(ult):
                    return False
            return True

        # 收集已有 SUCCESS 自然语言校验日志（类型校验同时记录当时判定的紧凑规范化 bindings，防无关字段补充误重跑或关联绑定变更漏跑）
        logged_nl_field_passes = set()  # (ipos_field, check_text)
        logged_nl_type_passes = set()   # (ipos_inst, check_text, compact_bindings_json)
        for lg in rt.ai_call_logs:
            if lg.get("execution_id") != eid or lg.get("status") != "SUCCESS" or "reply" not in lg:
                continue
            ck = lg.get("call_kind")
            if ck not in ("字段校验（自然语言）", "类型校验（自然语言）"):
                continue
            ptxt = lg.get("prompt", "")
            nl_i = ptxt.find("\n")
            if nl_i < 0:
                continue
            try:
                p_obj = AI._strict_json_loads(ptxt[nl_i + 1:], "AI_OUTPUT_INVALID")
                r_obj = AI._strict_json_loads(lg["reply"], "AI_OUTPUT_INVALID")
            except M.Bad:
                continue
            if r_obj.get("conclusion") == "是":
                if ck == "字段校验（自然语言）":
                    logged_nl_field_passes.add((lg.get("instance_position"), p_obj.get("check_text")))
                else:
                    b_json = json.dumps(
                        p_obj.get("bindings"), ensure_ascii=False, separators=(",", ":")
                    )
                    logged_nl_type_passes.add(
                        (lg.get("instance_position"), p_obj.get("check_text"), b_json)
                    )

        for inst in active_insts:
            iid = inst["ident"]
            ipos = rt._derive_instance_position(inst)
            t_entry = rt._get_composite_type_entry(inst["type"])
            t_plan = self.tp_map[inst["type"]]
            bound_params = self._bound_params(inst)

            if inst["status"] == "已完成":
                for cp in t_plan["checks"]:
                    if cp["kind"] == "字段校验":
                        self.executed_field_checks.add((iid, cp["field"], cp["at"]))
                for idx1 in range(1, len([c for c in t_plan["checks"] if c["kind"] == "类型校验"]) + 1):
                    self.executed_type_checks.add((iid, idx1))
                continue

            for f_def in t_entry["fields"]:
                fid = f_def["identifier"]
                fq = f_def["quantity"]
                f_rec = inst["fields"][fid]
                if f_rec["status"] != "已确认":
                    continue
                f_cdefs = f_def.get("field_checks", ())
                f_cplans = [c for c in t_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
                if fq == "可选" and f_rec.get("result") is None:
                    for cp in f_cplans:
                        self.executed_field_checks.add((iid, fid, cp["at"]))
                    continue

                is_comp_f = ("ref_target" not in f_def and f_def["type"] not in RL.SIX_VALUE_BUILTINS)
                # 用户直接补充为 '已确认' 的标量/引用/列表字段不重跑其自身提取期的本字段校验（仅触发依赖它的其他暂缓校验）
                is_direct_user_scalar = ((iid, fid) in newly_supplemented and not is_comp_f)
                self_pre_rdy = True if is_direct_user_scalar else _pre_pause_field_ready(inst, fid)

                for cd, cp in zip(f_cdefs, f_cplans):
                    at = cp["at"]
                    if fq == "列表" and len(f_rec["items"]) == 0 and cp["scope"] == "每项":
                        self.executed_field_checks.add((iid, fid, at))
                        continue
                    if cp["form"] == "表达式":
                        _, f_heads, p_heads = UNIT._extract_expr_referenced_heads(cd["content"])
                        ext_rdy = all(
                            _pre_pause_field_ready(inst, uf) for uf in cp["used_fields"] if uf != fid
                        ) and all(
                            _pre_pause_param_ready(bound_params[pid]) for pid in p_heads
                        )
                        need_self = (fid in f_heads) or is_comp_f
                        if ext_rdy and (not need_self or self_pre_rdy):
                            self.executed_field_checks.add((iid, fid, at))
                    else:
                        if (f"{ipos}/{fid}", cd["content"]) in logged_nl_field_passes:
                            self.executed_field_checks.add((iid, fid, at))
                            continue
                        bps = UNIT._extract_nl_brace_paths(cd["content"])
                        uses_self_sub = any(s[0] == fid and len(s) >= 2 for _, s in bps)
                        ext_rdy = all(
                            (
                                _pre_pause_param_ready(bound_params[s[0][1:]])
                                if s[0].startswith("$")
                                else _pre_pause_field_ready(inst, s[0])
                            )
                            for _, s in bps
                            if s[0] != fid
                        )
                        if is_comp_f and not uses_self_sub:
                            if ext_rdy:
                                self.executed_field_checks.add((iid, fid, at))
                        else:
                            if self_pre_rdy and ext_rdy:
                                self.executed_field_checks.add((iid, fid, at))

            # 判定暂停前早已执行过的 type_checks
            tc_defs = t_entry.get("type_checks", ())
            tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
            has_no_pending = not any(fr["status"] == "待处理" for fr in inst["fields"].values())
            for idx1, (tcd, tcp) in enumerate(zip(tc_defs, tc_plans), 1):
                if tcp["form"] == "表达式":
                    _, _, p_heads = UNIT._extract_expr_referenced_heads(tcd["content"])
                    if (all(_pre_pause_field_ready(inst, uf) for uf in tcp["used_fields"])
                            and all(_pre_pause_param_ready(bound_params[pid]) for pid in p_heads)):
                        self.executed_type_checks.add((iid, idx1))
                else:
                    if not has_no_pending:
                        continue
                    bps = UNIT._extract_nl_brace_paths(tcd["content"])
                    if not bps:
                        refs_pre_ready = all(
                            _pre_pause_field_ready(inst, fn) for fn in t_plan["field_order"]
                        )
                    else:
                        refs_pre_ready = all(
                            (
                                _pre_pause_param_ready(bound_params[s[0][1:]])
                                if s[0].startswith("$")
                                else _pre_pause_field_ready(inst, s[0])
                            )
                            for _, s in bps
                        )
                    if refs_pre_ready:
                        self.executed_type_checks.add((iid, idx1))
                        continue
                    if rt.is_type_check_ready(inst, t_entry, t_plan, bound_params, tcd, tcp):
                        cur_bindings = rt.build_nl_type_check_bindings(
                            inst, t_entry, t_plan, bound_params, tcd
                        )
                        cur_b_json = json.dumps(
                            cur_bindings, ensure_ascii=False, separators=(",", ":")
                        )
                        if (ipos, tcd["content"], cur_b_json) in logged_nl_type_passes:
                            self.executed_type_checks.add((iid, idx1))

    # =====================================================================
    # 辅助：实时传参推导、重生成状态重置与校验失效传播
    # =====================================================================

    def _bound_params(self, inst):
        params_map = self.rt.derive_bound_params_along_ancestors(inst, self.plan, {})
        return params_map[inst["ident"]]

    def _invalidate_checks_for_changed_fields(self, inst, changed_fids):
        """当 inst 的字段 changed_fids 被局部重抽或重置时，清除本实例及活跃祖先上引用这些字段的已执行校验记录。"""
        rt = self.rt
        iid = inst["ident"]
        t_entry = rt._get_composite_type_entry(inst["type"])
        t_plan = self.tp_map[inst["type"]]
        changed_set = set(changed_fids)

        for f_def in t_entry["fields"]:
            fid = f_def["identifier"]
            if fid in changed_set:
                continue
            f_cdefs = f_def.get("field_checks", ())
            f_cplans = [c for c in t_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
            for cd, cp in zip(f_cdefs, f_cplans):
                if rt._field_check_references_any(cd, cp, changed_set):
                    self.executed_field_checks.discard((iid, fid, cp["at"]))

        tc_defs = t_entry.get("type_checks", ())
        tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
        for idx1, (tcd, tcp) in enumerate(zip(tc_defs, tc_plans), 1):
            if rt._type_check_references_any(tcd, tcp, changed_set):
                self.executed_type_checks.discard((iid, idx1))

        # 沿活跃祖先链向上失效引用了该子树的校验
        self._invalidate_ancestor_checks_for_subtree(inst)

    def _invalidate_ancestor_checks_for_subtree(self, inst):
        """沿活跃祖先链逐层向上失效引用了 inst 所在子树的已执行校验（及祖先当次会话终态还原检查缓存）。"""
        rt = self.rt
        cur = inst
        while cur["parent_instance_id"] is not None:
            p_inst = rt._find_composite_instance(cur["parent_instance_id"])
            if p_inst is None or p_inst["voided"]:
                break
            if p_inst["status"] == "已完成":
                p_inst["status"] = "处理中"
            rt._session_reconstructed.discard(p_inst["ident"])
            rt._terminal_covered_cache.pop(p_inst["ident"], None)
            rt._reconstruct_invalidated.add(p_inst["ident"])

            pf = cur["parent_field"]
            p_entry = rt._get_composite_type_entry(p_inst["type"])
            p_tp = self.tp_map[p_inst["type"]]
            # 父字段自身的落地后校验（表达式或 {pf.sub} 自然语言）亦需复核
            pf_def = next(f for f in p_entry["fields"] if f["identifier"] == pf)
            for cd, cp in zip(
                pf_def.get("field_checks", ()),
                [c for c in p_tp["checks"] if c["kind"] == "字段校验" and c["field"] == pf],
            ):
                if cp["form"] == "表达式":
                    self.executed_field_checks.discard((p_inst["ident"], pf, cp["at"]))
                else:
                    bps = UNIT._extract_nl_brace_paths(cd["content"])
                    if any(s[0] == pf and len(s) >= 2 for _, s in bps):
                        self.executed_field_checks.discard((p_inst["ident"], pf, cp["at"]))
            self._invalidate_checks_for_changed_fields(p_inst, {pf})
            break

    def _regenerate_instance_for_engine(self, target_inst, start_void_reason, inject_fields, inject_prob_snap):
        """在 ExecutionEngine 内按三步无冲突写库顺序将 target_inst 作废并创建空 '处理中' 新实例 C'，
        不重建活跃上层祖先链 P（切回 '处理中' 原位换绑），将受依赖波及的后序字段作废旧子节点并重置回 '待处理'，
        统一回填 voided_by = C'，交由第一阶段调度器统一推进 C' 与受波及字段。
        """
        rt = self.rt
        eid = self.eid
        if len(start_void_reason) > rt._col_width("run_instance", "void_reason"):
            raise M.Bad("STORAGE_CONFLICT")
        prop_void_reason = "因上游依赖重新生成而作废"

        ancestors = []
        cur_p_id = target_inst["parent_instance_id"]
        while cur_p_id is not None:
            p_row = rt._find_composite_instance(cur_p_id)
            ancestors.append(p_row)
            cur_p_id = p_row["parent_instance_id"]

        # ① 第一步：旧起点子树置 voided=True, voided_by=None（释放列表项活跃槽位）
        newly_voided_rows = []
        start_subtree = rt._subtree_idents(target_inst["ident"])
        for row in rt.instance_rows:
            if row["ident"] in start_subtree and not row["voided"]:
                row["voided"] = True
                row["void_reason"] = start_void_reason
                row["voided_by"] = None
                newly_voided_rows.append(row)

        # ② 第二步：分配新标识 C'，祖先切回 '处理中' 原位换绑，沿依赖传播作废旧子节点并重置字段为 '待处理'
        pairs = rt._peek_next_ident(1)
        cand_id = pairs[0][1]
        if len(cand_id) > rt._col_width("run_instance", "ident"):
            raise M.Bad("STORAGE_CONFLICT")
        new_id = rt._commit_allocated(pairs)[0]

        t_entry = rt._get_composite_type_entry(target_inst["type"])
        new_inst = {
            "id": len(rt.instance_rows) + 1,
            "ident": new_id,
            "execution_id": eid,
            "parent_instance_id": target_inst["parent_instance_id"],
            "parent_field": target_inst["parent_field"],
            "item_seq": target_inst["item_seq"],
            "node_kind": "COMPOSITE",
            "type_kind": "STATIC_OR_BUILTIN",
            "type": target_inst["type"],
            "status": "处理中",
            "voided": False,
            "void_reason": None,
            "voided_by": None,
            "materials": copy.deepcopy(target_inst["materials"]),
            "fields": rt._make_empty_fields_map(t_entry),
        }
        rt.instance_rows.append(new_inst)
        rt._inst_by_ident[new_id] = new_inst

        for anc in ancestors:
            if anc["status"] == "已完成":
                anc["status"] = "处理中"
            rt._session_reconstructed.discard(anc["ident"])
            rt._terminal_covered_cache.pop(anc["ident"], None)
            rt._reconstruct_invalidated.add(anc["ident"])

        if ancestors:
            p1_inst = ancestors[0]
            pf1 = target_inst["parent_field"]
            pf1_rec = p1_inst["fields"][pf1]
            if pf1_rec["quantity"] != "列表":
                old_er = pf1_rec["result"]
                pf1_rec["status"] = "已确认"
                pf1_rec["blocked_by_problem"] = None
                pf1_rec["provided_by"] = None
                pf1_rec["provide_when"] = None
                pf1_rec["result"] = {
                    "value_kind": "下层实例",
                    "child_instance_id": new_id,
                    "source": copy.deepcopy(old_er["source"]),
                    "status": "已确认",
                    "blocked_by_problem": None,
                    "provided_by": None,
                    "provide_when": None,
                }
            else:
                iseq = target_inst["item_seq"]
                slot_er = pf1_rec["items"][iseq - 1]
                slot_er["item_id"] = new_id
                slot_er["child_instance_id"] = new_id
                slot_er["status"] = "已确认"
                slot_er["blocked_by_problem"] = None
                slot_er["provided_by"] = None
                slot_er["provide_when"] = None
                agg_item = max(pf1_rec["items"], key=lambda x: INST.STATUS_AGG_RANK[x["status"]])
                agg_st = agg_item["status"]
                pf1_rec["status"] = agg_st
                pf1_rec["blocked_by_problem"] = agg_item["blocked_by_problem"] if agg_st == "受阻" else None
                pf1_rec["provided_by"] = agg_item["provided_by"] if agg_st == "暂缺" else None
                pf1_rec["provide_when"] = agg_item["provide_when"] if agg_st == "暂缺" else None

        child_whole_regenerated = True
        child_affected_fields = None
        origin_fid_in_parent = target_inst["parent_field"]

        for p_inst in ancestors:
            p_entry = rt._get_composite_type_entry(p_inst["type"])
            p_tp = self.tp_map[p_inst["type"]]
            pf_def = next(f for f in p_entry["fields"] if f["identifier"] == origin_fid_in_parent)

            # 失效 origin_fid_in_parent 上落地完结后才判定的表达式与 {本字段.子字段} 延后自然语言 field_checks
            for cd, cp in zip(
                pf_def.get("field_checks", ()),
                [c for c in p_tp["checks"] if c["kind"] == "字段校验" and c["field"] == origin_fid_in_parent],
            ):
                if cp["form"] == "表达式":
                    self.executed_field_checks.discard((p_inst["ident"], origin_fid_in_parent, cp["at"]))
                else:
                    bps = UNIT._extract_nl_brace_paths(cd["content"])
                    if any(s[0] == origin_fid_in_parent and len(s) >= 2 for _, s in bps):
                        self.executed_field_checks.discard((p_inst["ident"], origin_fid_in_parent, cp["at"]))

            affected_fields = {origin_fid_in_parent}
            origin_fo_idx = p_tp["field_order"].index(origin_fid_in_parent)

            for f_after in p_tp["field_order"][origin_fo_idx + 1:]:
                is_affected = False
                for dep in p_tp["dependencies"]:
                    if dep["to_field"] != f_after or dep["from_kind"] != "字段":
                        continue
                    ff = dep["from_field"]
                    if ff not in affected_fields:
                        continue
                    if ff == origin_fid_in_parent and not child_whole_regenerated:
                        fp_segs = dep["from_path"]
                        if len(fp_segs) >= 2 and fp_segs[1] not in child_affected_fields:
                            continue
                    is_affected = True
                    break
                if not is_affected:
                    continue

                cur_rec = p_inst["fields"][f_after]
                was_untouched = (
                    cur_rec["status"] == "待处理"
                    and cur_rec.get("result") is None
                    and not cur_rec.get("items")
                )
                if not was_untouched:
                    rt._void_field_existing_children_for_propagation(
                        p_inst, f_after, prop_void_reason, newly_voided_rows
                    )
                for cp in p_tp["checks"]:
                    if cp["kind"] == "字段校验" and cp["field"] == f_after:
                        self.executed_field_checks.discard((p_inst["ident"], f_after, cp["at"]))
                affected_fields.add(f_after)

            # 失效 P 上其他未重跑字段引用了 affected_fields 的 field_checks 以及 P 上引用了 affected_fields 的 type_checks
            for f_def in p_entry["fields"]:
                fid = f_def["identifier"]
                if fid in affected_fields:
                    continue
                for cd, cp in zip(
                    f_def.get("field_checks", ()),
                    [c for c in p_tp["checks"] if c["kind"] == "字段校验" and c["field"] == fid],
                ):
                    if rt._field_check_references_any(cd, cp, affected_fields):
                        self.executed_field_checks.discard((p_inst["ident"], fid, cp["at"]))

            tc_defs = p_entry.get("type_checks", ())
            tc_plans = [c for c in p_tp["checks"] if c["kind"] == "类型校验"]
            for idx1, (tcd, tcp) in enumerate(zip(tc_defs, tc_plans), 1):
                if rt._type_check_references_any(tcd, tcp, affected_fields):
                    self.executed_type_checks.discard((p_inst["ident"], idx1))

            child_whole_regenerated = False
            child_affected_fields = set(affected_fields)
            origin_fid_in_parent = p_inst["parent_field"]

        # ③ 第三步：按 run_instance.id ASC 统一回填 voided_by = new_id，并清理已作废实例缓存状态
        newly_voided_set = {id(r) for r in newly_voided_rows}
        voided_ident_set = set()
        for row in rt.instance_rows:
            if id(row) in newly_voided_set:
                row["voided_by"] = new_id
                voided_ident_set.add(row["ident"])

        self.executed_field_checks = {
            k for k in self.executed_field_checks if k[0] not in voided_ident_set
        }
        self.executed_type_checks = {
            k for k in self.executed_type_checks if k[0] not in voided_ident_set
        }
        for vid in voided_ident_set:
            self.pending_contradiction_p1.pop(vid, None)
            rt._session_reconstructed.discard(vid)
            rt._terminal_covered_cache.pop(vid, None)
            rt._reconstruct_invalidated.discard(vid)

        if inject_prob_snap is not None and inject_fields:
            for fid in inject_fields:
                self.pending_regen_injections[(new_id, fid)] = inject_prob_snap

        return new_inst

    # =====================================================================
    # 第一阶段：DFS + S4 推进待处理字段 + 实时扫描解锁暂缓 field_checks 与 type_checks
    # =====================================================================

    def _active_dfs_instances(self):
        """按活跃实例树 DFS（根 -> S4 字段序 -> 列表 1..k）顺序返回当前全部未作废业务 COMPOSITE 实例列表。"""
        rt = self.rt
        active_root = _find_active_root_instance(rt, self.eid)
        if active_root is None:
            return []
        ordered = []

        def _walk(inst):
            if inst is None or inst["voided"] or inst["type"] in INST.R6_BUILTIN_COMPOSITES:
                return
            ordered.append(inst)
            t_plan = self.tp_map[inst["type"]]
            for fid in t_plan["field_order"]:
                f_rec = inst["fields"][fid]
                if f_rec["quantity"] != "列表":
                    er = f_rec.get("result")
                    if er is not None and er["value_kind"] == "下层实例":
                        _walk(rt._find_composite_instance(er["child_instance_id"]))
                else:
                    for it in f_rec["items"]:
                        if it["value_kind"] == "下层实例":
                            _walk(rt._find_composite_instance(it["child_instance_id"]))

        _walk(active_root)
        return ordered

    def _scan_and_execute_ready_checks_once(self):
        """在活跃树上按 DFS 顺序扫描并执行第一条新满足就绪条件的暂缓 field_check 或 type_check。
        若执行了至少 1 条校验（或触发了重抽/重生成变动），返回 True；若全树无新就绪校验，返回 False。
        """
        rt = self.rt
        eid = self.eid

        for inst in self._active_dfs_instances():
            if inst["voided"] or inst["status"] == "已完成":
                continue
            iid = inst["ident"]
            inst_pos = rt._derive_instance_position(inst)
            t_entry = rt._get_composite_type_entry(inst["type"])
            t_plan = self.tp_map[inst["type"]]
            f_def_map = {f["identifier"]: f for f in t_entry["fields"]}
            f_plan_map = {f["identifier"]: f for f in t_plan["fields"]}
            bound_params = self._bound_params(inst)

            # 1. 先检查本实例已确认字段上尚未执行且现已满足就绪条件的 field_checks
            for fid in t_plan["field_order"]:
                f_rec = inst["fields"][fid]
                if f_rec["status"] != "已确认":
                    continue
                f_def = f_def_map[fid]
                f_cplans = [c for c in t_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
                unexecuted_ats = {
                    cp["at"] for cp in f_cplans if (iid, fid, cp["at"]) not in self.executed_field_checks
                }
                if not unexecuted_ats:
                    continue

                skip_ats = {cp["at"] for cp in f_cplans} - unexecuted_ats
                fc_st, fc_payload, newly_exec = rt.evaluate_post_landed_field_checks(
                    self.plan, inst, t_entry, t_plan, bound_params, f_def,
                    skip_check_ats=skip_ats,
                    model_instance=self.mi, prompt_version=self.pv,
                    provider_info=self.provider_info, script_slots=self.script_slots,
                )
                for at in newly_exec:
                    self.executed_field_checks.add((iid, fid, at))

                if fc_st == "fail":
                    field_pos = f"{inst_pos}/{fid}"
                    is_comp_f = (f_plan_map[fid]["value_kind"] == "静态复合类型")
                    if is_comp_f:
                        rt._record_and_hand_post_landed_composite_check_failure(eid, field_pos, fc_payload)
                        self._reset_downstream_fields_across_ancestors(inst, {fid})
                        return True

                    p1 = rt._record_problem_internal(
                        eid, "不清楚", field_pos, fc_payload["found_at"], fc_payload["judgment"]
                    )
                    if (not fc_payload["no_retry_rel_time"]
                            and not rt.has_completed_terminal_reconstruct(inst)
                            and rt.can_locally_reextract_unused_fields(inst, t_plan, [fid])
                            and not self.has_active_ancestor_consumer(inst, {fid})):
                        f_plan = f_plan_map[fid]
                        retry_act = "重新选择" if f_plan["fill_mode"] == "选择" else "重新抽取"
                        inst["fields"][fid] = {
                            "field": fid,
                            "quantity": f_def["quantity"],
                            "status": "待处理",
                            "blocked_by_problem": None,
                            "provided_by": None,
                            "provide_when": None,
                            "result": None,
                        }
                        deferred_after = rt._run_single_value_or_ref_core(
                            self.plan, inst, t_entry, t_plan, bound_params, f_def, f_plan,
                            self.mi, self.pv, self.provider_info, self.script_slots,
                            initial_prev_problem=p1,
                            allow_auto_retry=False,
                            cause_problem_for_no_retry=p1,
                        )
                        for cp in f_cplans:
                            self.executed_field_checks.discard((iid, fid, cp["at"]))
                        if inst["fields"][fid]["status"] == "已确认":
                            def_ats = {d["at"] for d in deferred_after}
                            for cp in f_cplans:
                                if cp["at"] not in def_ats:
                                    self.executed_field_checks.add((iid, fid, cp["at"]))
                            rt._append_step_internal(eid, p1["problem_id"], retry_act, "自动重试通过")
                            rt._resolve_problem_internal(eid, p1["problem_id"], "自动解决")
                            self._invalidate_checks_for_changed_fields(inst, {fid})
                        else:
                            self._reset_downstream_fields_across_ancestors(inst, {fid})
                    else:
                        step_msg = (
                            "相对时间先后无法确定，不自动重试，直接请用户确认"
                            if fc_payload["no_retry_rel_time"]
                            else "暂缓字段校验解锁后未通过，不原地重试，转交用户引导"
                        )
                        rt._hand_problem_directly(eid, p1, "交给用户", step_msg, [field_pos])
                        self._reset_downstream_fields_across_ancestors(inst, {fid})
                    return True

                if newly_exec:
                    return True

            # 2. 再按声明顺序 1..k 检查本实例尚未执行且现已满足判定时机与完结就绪的 type_checks
            tc_defs = t_entry.get("type_checks", ())
            tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
            for idx1, (tcd, tcp) in enumerate(zip(tc_defs, tc_plans), 1):
                if (iid, idx1) in self.executed_type_checks:
                    continue
                if not rt.is_type_check_ready(inst, t_entry, t_plan, bound_params, tcd, tcp):
                    continue

                self.executed_type_checks.add((iid, idx1))
                tc_res = rt.evaluate_single_ready_type_check(
                    self.plan, inst, t_entry, t_plan, bound_params, tcd, tcp,
                    self.mi, self.pv, self.provider_info, self.script_slots,
                )
                if tc_res["passed"]:
                    return True

                self._handle_type_check_failure_in_engine(
                    inst, t_entry, t_plan, bound_params, idx1, tc_res
                )
                return True

        return False

    def has_active_ancestor_consumer(self, inst, target_fids):
        """沿 parent_instance_id 向上核查各级活跃祖先在挂载字段之后的已触碰字段是否通过 plan.dependencies 消费 target_fids。"""
        rt = self.rt
        target_set = set(target_fids)
        chain_up = [inst]
        cur_pid = inst["parent_instance_id"]
        while cur_pid is not None:
            p_row = rt._find_composite_instance(cur_pid)
            if p_row is None or p_row["voided"] or p_row["type"] in INST.R6_BUILTIN_COMPOSITES:
                break
            chain_up.append(p_row)
            cur_pid = p_row["parent_instance_id"]

        for anc_depth in range(1, len(chain_up)):
            anc = chain_up[anc_depth]
            anc_tp = self.tp_map[anc["type"]]
            anc_f_plan_map = {f["identifier"]: f for f in anc_tp["fields"]}
            mount_segs = [chain_up[d]["parent_field"] for d in range(anc_depth - 1, -1, -1)]
            origin_fid = mount_segs[0]
            origin_fo_idx = anc_tp["field_order"].index(origin_fid)

            for f_after in anc_tp["field_order"][origin_fo_idx + 1:]:
                f_rec = anc["fields"][f_after]
                was_touched = (
                    f_rec["status"] != "待处理"
                    or f_rec.get("result") is not None
                    or bool(f_rec.get("items"))
                )
                if not was_touched:
                    continue
                for dep in anc_tp["dependencies"]:
                    if dep["to_field"] != f_after or dep["from_kind"] != "字段":
                        continue
                    fp = dep["from_path"]
                    if len(fp) > len(mount_segs) and fp[:len(mount_segs)] == mount_segs:
                        if fp[len(mount_segs)] in target_set:
                            return True
                    elif len(fp) <= len(mount_segs) and fp == mount_segs[:len(fp)]:
                        if dep["kind"] == "传参":
                            tf_p = anc_f_plan_map[f_after]
                            is_by_val = True
                            if tf_p["value_kind"] == "静态复合类型":
                                t_tp = self.tp_map[tf_p["target"]]
                                pm_o = next(p for p in t_tp["params"] if p["identifier"] == dep["to_param"])
                                is_by_val = (pm_o["passing_mode"] == "按值")
                            if is_by_val:
                                return True
        return False

    def _reset_downstream_fields_across_ancestors(self, inst, blocked_fids):
        """当 inst 上字段 blocked_fids 在解锁/复核校验后变为 '待引导'（或 '受阻'）时：
        不仅作废重置同实例 S4 后序依赖字段，还沿 parent_instance_id 向各级活跃祖先增量作废并重置依赖该子树的后序已落地字段。
        """
        rt = self.rt
        t_plan = self.tp_map[inst["type"]]
        fo = t_plan["field_order"]
        affected_here = {f for f in blocked_fids if f in fo}
        if not affected_here:
            return

        rt._session_reconstructed.discard(inst["ident"])
        rt._terminal_covered_cache.pop(inst["ident"], None)
        rt._reconstruct_invalidated.add(inst["ident"])

        min_idx = min(fo.index(f) for f in affected_here)
        newly_voided_here = []
        for dep_f in fo[min_idx + 1:]:
            if dep_f in affected_here:
                continue
            if any(
                d["to_field"] == dep_f and d["from_kind"] == "字段" and d["from_field"] in affected_here
                for d in t_plan["dependencies"]
            ):
                affected_here.add(dep_f)
                drec = inst["fields"][dep_f]
                if drec["status"] != "待处理" or drec.get("result") is not None or drec.get("items"):
                    rt._void_field_existing_children_for_propagation(
                        inst, dep_f, "因上游依赖重新生成而作废", newly_voided_here, voided_by=inst["ident"]
                    )
                    for cp in t_plan["checks"]:
                        if cp["kind"] == "字段校验" and cp["field"] == dep_f:
                            self.executed_field_checks.discard((inst["ident"], dep_f, cp["at"]))

        if newly_voided_here:
            voided_ids = set()
            for r in newly_voided_here:
                r["voided_by"] = inst["ident"]
                voided_ids.add(r["ident"])
            self.executed_field_checks = {k for k in self.executed_field_checks if k[0] not in voided_ids}
            self.executed_type_checks = {k for k in self.executed_type_checks if k[0] not in voided_ids}

        self._invalidate_checks_for_changed_fields(inst, affected_here)

        nodes_by_level = [inst]
        affected_by_level = [set(affected_here)]
        cur_child = inst

        while cur_child["parent_instance_id"] is not None:
            anc = rt._find_composite_instance(cur_child["parent_instance_id"])
            if anc is None or anc["voided"] or anc["type"] in INST.R6_BUILTIN_COMPOSITES:
                break
            if anc["status"] == "已完成":
                anc["status"] = "处理中"
            rt._session_reconstructed.discard(anc["ident"])
            rt._terminal_covered_cache.pop(anc["ident"], None)
            rt._reconstruct_invalidated.add(anc["ident"])

            anc_tp = self.tp_map[anc["type"]]
            anc_f_plan_map = {f["identifier"]: f for f in anc_tp["fields"]}
            origin_fid = cur_child["parent_field"]
            origin_fo_idx = anc_tp["field_order"].index(origin_fid)
            anc_newly_affected = set()
            newly_voided_anc = []

            for f_after in anc_tp["field_order"][origin_fo_idx + 1:]:
                depends = False
                for dep in anc_tp["dependencies"]:
                    if dep["to_field"] != f_after or dep["from_kind"] != "字段":
                        continue
                    ff = dep["from_field"]
                    if ff in anc_newly_affected:
                        depends = True
                        break
                    if ff == origin_fid:
                        fp = dep["from_path"]
                        if len(fp) == 1:
                            origin_not_confirmed = (anc["fields"][origin_fid]["status"] != "已确认")
                            is_by_val = False
                            if dep["kind"] == "传参":
                                tf_p = anc_f_plan_map[f_after]
                                is_by_val = True
                                if tf_p["value_kind"] == "静态复合类型":
                                    t_tp = self.tp_map[tf_p["target"]]
                                    pm_o = next(p for p in t_tp["params"] if p["identifier"] == dep["to_param"])
                                    is_by_val = (pm_o["passing_mode"] == "按值")
                            if origin_not_confirmed or is_by_val:
                                depends = True
                                break
                        else:
                            lvl = len(nodes_by_level) - 1
                            for seg_k in fp[1:]:
                                if lvl < 0:
                                    break
                                if seg_k in affected_by_level[lvl]:
                                    depends = True
                                    break
                                if lvl > 0 and nodes_by_level[lvl - 1]["parent_field"] == seg_k:
                                    lvl -= 1
                                else:
                                    break
                            if depends:
                                break

                if not depends:
                    continue
                anc_newly_affected.add(f_after)
                drec = anc["fields"][f_after]
                if drec["status"] != "待处理" or drec.get("result") is not None or drec.get("items"):
                    rt._void_field_existing_children_for_propagation(
                        anc, f_after, "因上游依赖重新生成而作废", newly_voided_anc, voided_by=anc["ident"]
                    )
                    for cp in anc_tp["checks"]:
                        if cp["kind"] == "字段校验" and cp["field"] == f_after:
                            self.executed_field_checks.discard((anc["ident"], f_after, cp["at"]))

            if newly_voided_anc:
                v_ids = set()
                for r in newly_voided_anc:
                    r["voided_by"] = anc["ident"]
                    v_ids.add(r["ident"])
                self.executed_field_checks = {k for k in self.executed_field_checks if k[0] not in v_ids}
                self.executed_type_checks = {k for k in self.executed_type_checks if k[0] not in v_ids}

            self._invalidate_checks_for_changed_fields(anc, {origin_fid} | anc_newly_affected)
            nodes_by_level.append(anc)
            affected_by_level.append(anc_newly_affected)
            cur_child = anc

    def _handle_type_check_failure_in_engine(self, inst, t_entry, t_plan, bound_params, idx1, tc_res):
        rt = self.rt
        eid = self.eid
        iid = inst["ident"]
        inst_pos = rt._derive_instance_position(inst)
        tc_total = len(t_entry.get("type_checks", ()))

        # 若本实例已是由矛盾重生成出来的 C'，不再二次自动重生成
        if iid in self.contradiction_regen_lineage:
            cause_p1 = self.contradiction_regen_lineage[iid]
            self.pending_contradiction_p1.pop(iid, None)
            p2 = rt._record_problem_internal(
                eid, tc_res["problem_kind"], inst_pos, tc_res["found_at"], tc_res["judgment"],
                cause_problem_id=cause_p1["problem_id"],
            )
            inv2 = tc_res["inv_fields"] or list(t_plan["field_order"])
            inv2_pos = [f"{inst_pos}/{f}" for f in inv2]
            rt._finalize_retry_failure_chain(
                eid, cause_p1["problem_id"], "重新生成实例", p2, inv2_pos
            )
            for rest_idx in range(1, tc_total + 1):
                self.executed_type_checks.add((iid, rest_idx))
            self._reset_downstream_fields_across_ancestors(inst, set(inv2))
            return

        p1 = rt._record_problem_internal(
            eid, tc_res["problem_kind"], inst_pos, tc_res["found_at"], tc_res["judgment"]
        )

        # 相对时间无法比较 -> 不重试直交用户
        if tc_res["problem_kind"] == "不清楚":
            inv_rel = list(tc_res["inv_fields"] or t_plan["field_order"])
            inv_pos = [f"{inst_pos}/{f}" for f in inv_rel]
            rt._hand_problem_directly(
                eid, p1, "交给用户", "相对时间先后无法确定，不自动重试，直接请用户确认", inv_pos
            )
            for rest_idx in range(1, tc_total + 1):
                self.executed_type_checks.add((iid, rest_idx))
            self._reset_downstream_fields_across_ancestors(inst, set(inv_rel))
            return

        inv_fields = tc_res["inv_fields"]
        # 纯参数类型校验矛盾（used_fields == []）-> 不重生成直交用户
        if not inv_fields:
            all_pos = [f"{inst_pos}/{f}" for f in t_plan["field_order"]]
            rt._hand_problem_directly(
                eid, p1, "交给用户",
                "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                all_pos,
            )
            for rest_idx in range(1, tc_total + 1):
                self.executed_type_checks.add((iid, rest_idx))
            self._reset_downstream_fields_across_ancestors(inst, set(t_plan["field_order"]))
            return

        # 尚未完成终态还原检查且涉及字段均为无已处理下游消费者（含跨层祖先消费者）的单值值/引用字段 -> 5.5 单次局部重抽
        if (not rt.has_completed_terminal_reconstruct(inst)
                and rt.can_locally_reextract_unused_fields(inst, t_plan, inv_fields)
                and not self.has_active_ancestor_consumer(inst, set(inv_fields))):
            rechecked_info = {}
            resolved, _ = rt.execute_local_reextract_for_contradiction(
                self.plan, inst, t_entry, t_plan, bound_params,
                p1, inv_fields, idx1,
                self.mi, self.pv, self.provider_info, self.script_slots,
                rechecked_info=rechecked_info,
            )
            # 保留本次局部重抽期间已在 inst 上实际复核通过的就绪 field_checks（含重抽字段自身与引用 inv_fields 的兄弟字段），
            # 仅清除转为暂缓的 field_checks，避免下一轮循环重复判定兄弟 field_checks
            for fid_chk, at_chk in rechecked_info.get("deferred_field_checks", ()):
                self.executed_field_checks.discard((iid, fid_chk, at_chk))
            for fid_chk, at_chk in rechecked_info.get("verified_field_checks", ()):
                self.executed_field_checks.add((iid, fid_chk, at_chk))
            failed_other_fid = rechecked_info.get("failed_other_fid")
            newly_blocked = {
                f for f in (set(inv_fields) | ({failed_other_fid} if failed_other_fid else set()))
                if inst["fields"][f]["status"] in ("待引导", "受阻")
            }
            if newly_blocked:
                self._reset_downstream_fields_across_ancestors(inst, newly_blocked)
            else:
                self._invalidate_ancestor_checks_for_subtree(inst)

            if resolved:
                for tc_i in rechecked_info.get("deferred_type_checks", ()):
                    self.executed_type_checks.discard((iid, tc_i))
                for tc_i in rechecked_info.get("verified_type_checks", ()):
                    self.executed_type_checks.add((iid, tc_i))
                tc_defs = t_entry.get("type_checks", ())
                tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
                inv_set = set(inv_fields)
                for rest_idx in range(idx1 + 1, tc_total + 1):
                    if rt._type_check_references_any(
                        tc_defs[rest_idx - 1], tc_plans[rest_idx - 1], inv_set
                    ):
                        self.executed_type_checks.discard((iid, rest_idx))
            else:
                for rest_idx in range(1, tc_total + 1):
                    self.executed_type_checks.add((iid, rest_idx))
            return

        # 其余情况（涉及字段已被使用、涉及列表/复合字段、或该实例在 resume 前已跑过终态还原检查）-> 本实例重新生成 1 次
        new_inst = self._regenerate_instance_for_engine(
            inst,
            start_void_reason=f"因问题 {p1['problem_id']} 重新生成",
            inject_fields=inv_fields,
            inject_prob_snap=p1,
        )
        self.contradiction_regen_lineage[new_inst["ident"]] = p1
        self.pending_contradiction_p1[new_inst["ident"]] = p1

    def _cascade_field_to_missing_temp(self, inst, fid, prov_by, prov_when, void_reason="因上游字段暂缺级联而作废"):
        """将活跃复合实例 inst 的字段 fid 机械级联置为 '暂缺'（若已有旧提取结果或旧子节点则先作废清空），并失效本实例及祖先终态还原检查。"""
        rt = self.rt
        if (len(prov_by) > rt._col_width("run_field_state", "missing_provided_by")
                or len(prov_when) > rt._col_width("run_field_state", "missing_provide_when")):
            raise M.Bad("STORAGE_CONFLICT")
        f_rec = inst["fields"][fid]
        fq = f_rec["quantity"]
        newly_voided = []
        if f_rec.get("result") is not None or f_rec.get("items"):
            rt._void_field_existing_children_for_propagation(
                inst, fid, void_reason, newly_voided, voided_by=inst["ident"]
            )
            v_ids = {r["ident"] for r in newly_voided}
            for r in newly_voided:
                r["voided_by"] = inst["ident"]
            self.executed_field_checks = {k for k in self.executed_field_checks if k[0] not in v_ids}
            self.executed_type_checks = {k for k in self.executed_type_checks if k[0] not in v_ids}

        new_rec = {
            "field": fid,
            "quantity": fq,
            "status": "暂缺",
            "blocked_by_problem": None,
            "provided_by": prov_by,
            "provide_when": prov_when,
        }
        if fq == "列表":
            new_rec["items"] = []
        else:
            new_rec["result"] = None
        inst["fields"][fid] = new_rec

        t_plan = self.tp_map[inst["type"]]
        for cp in t_plan["checks"]:
            if cp["kind"] == "字段校验" and cp["field"] == fid:
                self.executed_field_checks.discard((inst["ident"], fid, cp["at"]))

        rt._session_reconstructed.discard(inst["ident"])
        rt._terminal_covered_cache.pop(inst["ident"], None)
        rt._reconstruct_invalidated.add(inst["ident"])
        self._invalidate_checks_for_changed_fields(inst, {fid})

    def _advance_one_unlocked_pending_field(self):
        """按活跃实例树 DFS + S4 顺序推进第一个依赖已解锁的静态 '待处理' 字段（含规范五、4 第 2 步机械暂缺级联与 6.1 查找链）；若有推进返回 True，否则返回 False。"""
        rt = self.rt
        for inst in self._active_dfs_instances():
            if inst["voided"] or inst["status"] == "已完成":
                continue
            iid = inst["ident"]
            t_entry = rt._get_composite_type_entry(inst["type"])
            t_plan = self.tp_map[inst["type"]]
            f_def_map = {f["identifier"]: f for f in t_entry["fields"]}
            f_plan_map = {f["identifier"]: f for f in t_plan["fields"]}
            bound_params = self._bound_params(inst)

            for fid in t_plan["field_order"]:
                if inst["fields"][fid]["status"] != "待处理":
                    continue
                f_def = f_def_map[fid]
                f_plan = f_plan_map[fid]
                vk = f_plan["value_kind"]
                if vk not in ("内置值类型", "静态复合类型", "引用"):
                    continue

                dep_cls, missing_info = rt._classify_field_dependencies(
                    inst, t_plan, self.tp_map, bound_params, fid
                )
                if dep_cls == "wait":
                    continue
                if dep_cls == "cascade_missing":
                    prov_by, prov_when = missing_info
                    self.pending_regen_injections.pop((iid, fid), None)
                    self._cascade_field_to_missing_temp(inst, fid, prov_by, prov_when)
                    return True

                inj_prob = self.pending_regen_injections.pop((iid, fid), None)
                fq = f_def["quantity"]
                f_cplans = [c for c in t_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]

                if fq != "列表" and vk in ("内置值类型", "引用"):
                    if fq == "必填":
                        _, deferred = rt._run_lookup_chain_core(
                            self.plan, self.tp_map, inst, t_entry, t_plan, bound_params, f_def, f_plan,
                            self.mi, self.pv, self.provider_info, self.script_slots,
                            initial_prev_problem=inj_prob,
                        )
                    else:
                        deferred = rt._run_single_value_or_ref_core(
                            self.plan, inst, t_entry, t_plan, bound_params, f_def, f_plan,
                            self.mi, self.pv, self.provider_info, self.script_slots,
                            initial_prev_problem=inj_prob,
                        )
                    if inst["fields"][fid]["status"] == "已确认":
                        def_ats = {d["at"] for d in deferred}
                        for cp in f_cplans:
                            if cp["at"] not in def_ats:
                                self.executed_field_checks.add((iid, fid, cp["at"]))
                elif fq != "列表" and vk == "静态复合类型":
                    _, _, _, _, exec_ats = rt._run_composite_field_core(
                        self.plan, self.tp_map, inst, t_entry, t_plan, bound_params, f_def,
                        enter_child=False, child_recurse_mode="none",
                        model_instance=self.mi, prompt_version=self.pv,
                        provider_info=self.provider_info, script_slots=self.script_slots,
                        initial_prev_problem=inj_prob,
                    )
                    for at in exec_ats:
                        self.executed_field_checks.add((iid, fid, at))
                else:
                    _, _, _, _, exec_ats = rt._run_list_field_core(
                        self.plan, self.tp_map, inst, t_entry, t_plan, bound_params, f_def, f_plan,
                        enter_children=False, child_recurse_mode="none",
                        model_instance=self.mi, prompt_version=self.pv,
                        provider_info=self.provider_info, script_slots=self.script_slots,
                        initial_prev_problem=inj_prob,
                    )
                    for at in exec_ats:
                        self.executed_field_checks.add((iid, fid, at))

                return True

        return False

    def _run_phase1_to_fixed_point(self):
        """第一阶段循环：优先扫描执行全部已就绪的字段/类型校验（含实例开头纯参数校验），再推进下一个解锁字段，直至全树不动点。"""
        while True:
            if self._scan_and_execute_ready_checks_once():
                continue
            if self._advance_one_unlocked_pending_field():
                continue
            break

        # 第一阶段达不动点后，结算所有尚未失败结案的矛盾重建问题 p1
        rt = self.rt
        for new_iid, p1 in list(self.pending_contradiction_p1.items()):
            del self.pending_contradiction_p1[new_iid]
            c_inst = rt._find_composite_instance(new_iid)
            if c_inst is None or c_inst["voided"]:
                continue
            t_entry = rt._get_composite_type_entry(c_inst["type"])
            t_plan = self.tp_map[c_inst["type"]]
            bound_params = self._bound_params(c_inst)
            tc_defs = t_entry.get("type_checks", ())
            tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
            any_deferred = any(
                not rt.is_type_check_ready(c_inst, t_entry, t_plan, bound_params, tcd, tcp)
                for tcd, tcp in zip(tc_defs, tc_plans)
            )
            if any_deferred:
                rt._append_step_internal(
                    self.eid, p1["problem_id"], "重新生成实例",
                    "已触发本实例重新生成，新实例存在未完结字段暂缓类型校验复核",
                )
            else:
                rt._append_step_internal(self.eid, p1["problem_id"], "重新生成实例", "自动重试通过")
                rt._resolve_problem_internal(self.eid, p1["problem_id"], "自动解决")

    # =====================================================================
    # 第二阶段：自底向上执行终态还原检查、未归属汇总消去/上报与四项充要条件完结
    # =====================================================================

    def _active_postorder_instances(self):
        """按后序遍历（先全部下层子实例、后父实例）返回当前活跃业务 COMPOSITE 实例列表。"""
        rt = self.rt
        active_root = _find_active_root_instance(rt, self.eid)
        if active_root is None:
            return []
        ordered = []

        def _post(inst):
            if inst is None or inst["voided"] or inst["type"] in INST.R6_BUILTIN_COMPOSITES:
                return
            t_plan = self.tp_map[inst["type"]]
            for fid in t_plan["field_order"]:
                f_rec = inst["fields"][fid]
                if f_rec["quantity"] != "列表":
                    er = f_rec.get("result")
                    if er is not None and er["value_kind"] == "下层实例":
                        _post(rt._find_composite_instance(er["child_instance_id"]))
                else:
                    for it in f_rec["items"]:
                        if it["value_kind"] == "下层实例":
                            _post(rt._find_composite_instance(it["child_instance_id"]))
            ordered.append(inst)

        _post(active_root)
        return ordered

    def _run_phase2_reconstruct_and_complete(self):
        rt = self.rt
        eid = self.eid
        unsolved_omission_insts = set()
        deferred_omission_p1 = {}  # new_inst_ident -> p1 (awaiting reconstruct)

        while True:
            restarted_by_omission_regen = False

            for inst in self._active_postorder_instances():
                if inst["voided"] or inst["status"] == "已完成":
                    continue
                iid = inst["ident"]

                # 含 '待处理' 字段的实例暂缓还原检查
                if any(fr["status"] == "待处理" for fr in inst["fields"].values()):
                    if iid in deferred_omission_p1:
                        p1 = deferred_omission_p1.pop(iid)
                        rt._append_step_internal(
                            eid, p1["problem_id"], "重新生成实例",
                            "已触发本实例重新生成，新实例存在待处理字段暂缓复核",
                        )
                    continue

                # 调用前或本轮已完成有效终态还原检查（且未因自身字段或下层重生成/新推进而失效）的实例不重跑还原检查
                if rt.has_completed_terminal_reconstruct(inst):
                    continue

                t_entry = rt._get_composite_type_entry(inst["type"])
                t_plan = self.tp_map[inst["type"]]
                _, _, omi_out, una_raw, cov_map = rt._run_single_reconstruct_call(
                    inst, t_entry, t_plan, self.mi, self.pv, self.provider_info, self.script_slots
                )

                if not omi_out:
                    if iid in deferred_omission_p1:
                        p1 = deferred_omission_p1.pop(iid)
                        rt._append_step_internal(eid, p1["problem_id"], "重新生成实例", "自动重试通过")
                        rt._resolve_problem_internal(eid, p1["problem_id"], "自动解决")
                    rt._persist_terminal_unassigned_rows(inst, una_raw, cov_map)
                    rt.bubble_and_report_unassigned(eid, self.plan, self.tp_map, inst)
                    continue

                # 发现非空 omitted
                if iid in self.omission_regen_lineage:
                    # 已因遗漏重建过 1 次，本轮为终态第 2 轮：落表 unassigned，记 p2 交用户，不再二次重建
                    cause_p1 = self.omission_regen_lineage[iid]
                    deferred_omission_p1.pop(iid, None)
                    p2, inv_fids2 = rt._record_omission_problem(
                        inst, t_entry, t_plan, omi_out, cause_problem_id=cause_p1["problem_id"]
                    )
                    ipos = rt._derive_instance_position(inst)
                    rt._finalize_retry_failure_chain(
                        eid, cause_p1["problem_id"], "重新生成实例", p2,
                        [f"{ipos}/{f}" for f in inv_fids2],
                    )
                    unsolved_omission_insts.add(iid)
                    rt._persist_terminal_unassigned_rows(inst, una_raw, cov_map)
                    rt.bubble_and_report_unassigned(eid, self.plan, self.tp_map, inst)
                    continue

                # 首轮发现遗漏：记 p1（首轮 unassigned 绝不落表），触发 1 次本实例重生成，回到第一阶段推进新子树
                p1, inv_fids1 = rt._record_omission_problem(inst, t_entry, t_plan, omi_out)
                new_inst = self._regenerate_instance_for_engine(
                    inst,
                    start_void_reason=f"因问题 {p1['problem_id']} 重新生成",
                    inject_fields=inv_fids1,
                    inject_prob_snap=p1,
                )
                self.omission_regen_lineage[new_inst["ident"]] = p1
                deferred_omission_p1 = {
                    k: v for k, v in deferred_omission_p1.items()
                    if not rt._find_composite_instance(k)["voided"]
                }
                unsolved_omission_insts = {
                    k for k in unsolved_omission_insts
                    if not rt._find_composite_instance(k)["voided"]
                }
                deferred_omission_p1[new_inst["ident"]] = p1
                self._run_phase1_to_fixed_point()
                restarted_by_omission_regen = True
                break

            if not restarted_by_omission_regen:
                break

        # 全树未归属最终双向消去与根守卫上报扫描 + 自底向上四项充要条件实例完结
        active_root = _find_active_root_instance(rt, eid)
        if active_root is not None:
            rt.bubble_and_report_unassigned(eid, self.plan, self.tp_map, active_root)

        for inst in self._active_postorder_instances():
            if inst["voided"] or inst["status"] == "已完成":
                continue
            t_entry = rt._get_composite_type_entry(inst["type"])
            t_plan = self.tp_map[inst["type"]]
            bound_params = self._bound_params(inst)
            rt.try_complete_instance_58(
                inst,
                t_entry,
                t_plan,
                bound_params,
                has_unsolved_omission=(inst["ident"] in unsolved_omission_insts),
            )

        self._finalize_execution_ending_64()

    def _finalize_execution_ending_64(self):
        """按 6.4 三分支规则判定执行结束状态：
        1. 全树无 待处理/待引导/受阻/暂缺 且根已完成、无未结问题 -> 已结束 / 完成；
        2. 全树无 待处理/待引导 但存在至少 1 个 受阻 字段 -> 已结束 / 未完成；
        3. 其余情况（存在 待引导，或无 受阻 但含 暂缺） -> 保持 执行中。
        """
        rt = self.rt
        eid = self.eid
        active_biz = self._active_dfs_instances()
        all_statuses = [fr["status"] for inst in active_biz for fr in inst["fields"].values()]
        has_pending = ("待处理" in all_statuses)
        has_guide = ("待引导" in all_statuses)
        has_blocked = ("受阻" in all_statuses)
        has_missing = ("暂缺" in all_statuses)

        active_root = _find_active_root_instance(rt, eid)
        exec_probs = rt._problems_by_exec.get(eid, ())
        superseded_pids = {p["cause_problem_id"] for p in exec_probs if p.get("cause_problem_id") is not None}
        has_unresolved_prob = any(
            p["outcome"] is None and p["problem_id"] not in superseded_pids
            for p in exec_probs
        )

        if (not has_pending
                and not has_guide
                and not has_blocked
                and not has_missing
                and active_root is not None
                and active_root["status"] == "已完成"
                and not has_unresolved_prob):
            self.ex["status"] = "已结束"
            self.ex["outcome"] = "完成"
        elif not has_pending and not has_guide and has_blocked:
            self.ex["status"] = "已结束"
            self.ex["outcome"] = "未完成"
        else:
            self.ex["status"] = "执行中"
            self.ex.pop("outcome", None)

    def run_to_completion_or_pause(self):
        self._run_phase1_to_fixed_point()
        self._run_phase2_reconstruct_and_complete()

        rt = self.rt
        active_root = _find_active_root_instance(rt, self.eid)
        assert active_root is not None
        rendered_root = RENDER.render_instance(rt, active_root["ident"])
        insts_out, probs_out = _export_exec_instances_and_problems(rt, self.eid)
        una_out = rt._export_unassigned_for_exec(self.eid)

        return OrderedDict([
            ("execution", RL._canon_execution_snapshot(self.ex, include_plan=False)),
            ("root_instance_id", active_root["ident"]),
            ("rendered_root", rendered_root),
            ("instances", insts_out),
            ("problems", probs_out),
            ("unassigned", una_out),
        ])


# =====================================================================
# 第 C 级公开能力实现：run.execute 与 run.resume（5.8）
# =====================================================================

def _run_execute_on_recon_rt(rt, body):
    _check_start_body_layer1(
        body,
        extra_required=("execution_id", "fake_ai"),
        optional=("model_instance", "prompt_version"),
        has_state=rt._has_state,
    )
    # 第 2 层：① execution_id -> ② raw_docs/materials -> ③ model_instance/prompt_version -> ④ fake_ai
    eid = rt._require_exec_id_lex(body["execution_id"])
    mat_mode, mat_payload = _validate_raw_docs_or_materials_layer2(body)
    mi, pv = rt._validate_model_and_prompt_layer2(body)
    canon_script = rt._validate_fake_ai_layer2(body)

    # 第 3 层：① EXECUTION_NOT_FOUND -> ② PLAN_NOT_FOUND -> ③ EXECUTION_STATE_INVALID
    #        -> ④ ENTRY_PARAMS_UNBOUND -> ⑤ MATERIAL_* -> ⑥ MODEL_INSTANCE_*
    ex = rt._find_execution(eid)
    if ex is None:
        return {"error": "EXECUTION_NOT_FOUND"}
    plan = ex.get("plan")
    if plan is None:
        return {"error": "PLAN_NOT_FOUND"}
    if ex["status"] != "已就绪":
        return {"error": "EXECUTION_STATE_INVALID"}

    tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
    entry_tp = tp_map[plan["entry_type"]]
    if entry_tp["params"]:
        return {"error": "ENTRY_PARAMS_UNBOUND"}

    if mat_mode == "materials":
        for mp in mat_payload:
            rt._validate_material_in_exec(eid, mp)
    provider_info = rt._check_model_enabled_layer3(mi)

    if mat_mode == "materials":
        root_mats = list(mat_payload)
    else:
        root_mats = []
        for doc_src, doc_content in mat_payload:
            reg = rt.register_doc({
                "execution_id": eid,
                "source": doc_src,
                "content": doc_content,
            })
            if "error" in reg:
                return reg
            root_mats.append(reg["ok"]["doc"]["doc"])

    ex["status"] = "执行中"
    cr = rt.create_root({"execution_id": eid, "materials": root_mats})
    if "error" in cr:
        return cr

    script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
    engine = ExecutionEngine(rt, ex, plan, mi, pv, provider_info, script_slots, is_resume=False)
    return {"ok": engine.run_to_completion_or_pause()}


def _run_resume_on_recon_rt(rt, body):
    INST._check_body_layer1_inst(
        body,
        required=("execution_id", "fake_ai"),
        optional=("model_instance", "prompt_version"),
        allow_empty=False,
        has_state=rt._has_state,
    )
    # 第 2 层：① execution_id -> ② model_instance/prompt_version -> ③ fake_ai
    eid = rt._require_exec_id_lex(body["execution_id"])
    mi, pv = rt._validate_model_and_prompt_layer2(body)
    canon_script = rt._validate_fake_ai_layer2(body)

    # 第 3 层：① EXECUTION_NOT_FOUND -> ② PLAN_NOT_FOUND -> ③ EXECUTION_STATE_INVALID
    #        -> ④ ROOT_INSTANCE_NOT_FOUND -> ⑤ MODEL_INSTANCE_*
    ex = rt._find_execution(eid)
    if ex is None:
        return {"error": "EXECUTION_NOT_FOUND"}
    plan = ex.get("plan")
    if plan is None:
        return {"error": "PLAN_NOT_FOUND"}
    if ex["status"] != "执行中":
        return {"error": "EXECUTION_STATE_INVALID"}
    active_root = _find_active_root_instance(rt, eid)
    if active_root is None:
        return {"error": "ROOT_INSTANCE_NOT_FOUND"}

    tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
    if active_root["type"] not in tp_map or tp_map[active_root["type"]]["params"]:
        raise CaseStateError(f"活跃根实例 {active_root['ident']} 类型与执行计划不匹配或入口含未绑定参数")

    provider_info = rt._check_model_enabled_layer3(mi)
    script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
    engine = ExecutionEngine(rt, ex, plan, mi, pv, provider_info, script_slots, is_resume=True)
    return {"ok": engine.run_to_completion_or_pause()}


# =====================================================================
# 第 D 级公开能力实现：run.answer_local、run.mark_missing_temp、run.answer_with_impact、run.confirm_missing_temp（6.2–6.4）
# =====================================================================

def _composite_structural_slot(rt, inst):
    """计算业务复合实例从根向下的结构槽位路径 tuple((parent_field, item_seq), ...)，严格保留列表项 item_seq。"""
    segs = []
    cur = inst
    while cur["parent_instance_id"] is not None:
        segs.append((cur["parent_field"], cur["item_seq"]))
        cur = rt._find_composite_instance(cur["parent_instance_id"])
        if cur is None:
            return None
    segs.reverse()
    return tuple(segs)


def _subtree_contains_missing_temp(rt, comp_inst, seen=None):
    if comp_inst is None or comp_inst["node_kind"] != "COMPOSITE" or comp_inst["voided"]:
        return False
    if seen is None:
        seen = set()
    if comp_inst["ident"] in seen:
        return False
    nxt = seen | {comp_inst["ident"]}
    for f_rec in comp_inst["fields"].values():
        if f_rec["status"] == "暂缺":
            return True
        if f_rec["quantity"] != "列表":
            er = f_rec.get("result")
            if er is None:
                continue
            if er["status"] == "暂缺":
                return True
            if er["value_kind"] in ("下层实例", "定义数据"):
                if _subtree_contains_missing_temp(rt, rt._find_composite_instance(er["child_instance_id"]), nxt):
                    return True
            elif er["value_kind"] == "引用":
                ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(er["ref_target_id"]), require_active=True)
                if landed is not None and landed["status"] == "暂缺":
                    return True
                if ult is not None and ult["node_kind"] == "COMPOSITE" and _subtree_contains_missing_temp(rt, ult, nxt):
                    return True
        else:
            for it in f_rec["items"]:
                if it["status"] == "暂缺":
                    return True
                if it["value_kind"] == "下层实例":
                    if _subtree_contains_missing_temp(rt, rt._find_composite_instance(it["child_instance_id"]), nxt):
                        return True
                elif it["value_kind"] == "引用":
                    ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(it["ref_target_id"]), require_active=True)
                    if landed is not None and landed["status"] == "暂缺":
                        return True
                    if ult is not None and ult["node_kind"] == "COMPOSITE" and _subtree_contains_missing_temp(rt, ult, nxt):
                        return True
    return False


def _field_touches_missing_temp(rt, inst, fid):
    if UNIT.is_field_value_ready(rt, inst, fid):
        return False
    f_rec = inst["fields"].get(fid)
    if f_rec is None:
        return False
    if f_rec["status"] == "暂缺":
        return True
    if f_rec["status"] != "已确认":
        return False
    if f_rec["quantity"] != "列表":
        er = f_rec.get("result")
        if er is None:
            return False
        if er["value_kind"] in ("下层实例", "定义数据"):
            return _subtree_contains_missing_temp(rt, rt._find_composite_instance(er["child_instance_id"]))
        if er["value_kind"] == "引用":
            ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(er["ref_target_id"]), require_active=True)
            if landed is not None and landed["status"] == "暂缺":
                return True
            if ult is not None and ult["node_kind"] == "COMPOSITE":
                return _subtree_contains_missing_temp(rt, ult)
        return False
    for it in f_rec["items"]:
        if it["status"] == "暂缺":
            return True
        if it["value_kind"] == "下层实例":
            if _subtree_contains_missing_temp(rt, rt._find_composite_instance(it["child_instance_id"])):
                return True
        elif it["value_kind"] == "引用":
            ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(it["ref_target_id"]), require_active=True)
            if landed is not None and landed["status"] == "暂缺":
                return True
            if ult is not None and ult["node_kind"] == "COMPOSITE" and _subtree_contains_missing_temp(rt, ult):
                return True
    return False


def _param_touches_missing_temp(rt, bp):
    if UNIT.is_param_value_ready(rt, bp):
        return False
    if bp["passing_mode"] == "按引用":
        for iid in bp["item_ids"]:
            ult, landed = rt._chase_ref_to_ultimate_row(rt._find_any_instance(iid), require_active=True)
            if landed is not None and landed["status"] == "暂缺":
                return True
            if ult is not None and ult["node_kind"] == "COMPOSITE" and _subtree_contains_missing_temp(rt, ult):
                return True
    return False


def _collect_active_missing_fields_and_deferred_checks(rt, eid, plan, tp_map):
    """汇总活跃树全部 '暂缺' 字段位置（按实例 S4 字段交织深入子实例的前序遍历）
    与因 '暂缺' 未能判定的暂缓校验定义位置 at（按活跃实例前序遍历保序去重）。
    """
    missing_fields = []
    for inst, fid in rt.iter_active_field_interleaved_preorder(eid, tp_map):
        if inst["fields"][fid]["status"] == "暂缺":
            missing_fields.append(f"{rt._derive_instance_position(inst)}/{fid}")

    active_root = _find_active_root_instance(rt, eid)
    active_dfs = []

    def _walk_insts(node):
        if node is None or node["voided"] or node["type"] in INST.R6_BUILTIN_COMPOSITES:
            return
        active_dfs.append(node)
        t_p = tp_map[node["type"]]
        for f_n in t_p["field_order"]:
            fr = node["fields"][f_n]
            if fr["quantity"] != "列表":
                er = fr.get("result")
                if er is not None and er["value_kind"] == "下层实例":
                    _walk_insts(rt._find_composite_instance(er["child_instance_id"]))
            else:
                for it in fr["items"]:
                    if it["value_kind"] == "下层实例":
                        _walk_insts(rt._find_composite_instance(it["child_instance_id"]))

    _walk_insts(active_root)

    deferred_ats = []
    seen_ats = set()

    for inst in active_dfs:
        t_entry = rt._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]
        f_def_map = {f["identifier"]: f for f in t_entry["fields"]}
        bound_params = rt.derive_bound_params_along_ancestors(inst, plan, {})[inst["ident"]]

        # 1. 先按 S4 扫描已确认非空字段上因 '暂缺' 未能判定的 field_checks
        for fid in t_plan["field_order"]:
            f_rec = inst["fields"][fid]
            if f_rec["status"] != "已确认":
                continue
            f_def = f_def_map[fid]
            fq = f_def["quantity"]
            if fq == "可选" and f_rec.get("result") is None:
                continue
            is_comp_f = ("ref_target" not in f_def and f_def["type"] not in RL.SIX_VALUE_BUILTINS)
            f_cdefs = f_def.get("field_checks", ())
            f_cplans = [c for c in t_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
            for cd, cp in zip(f_cdefs, f_cplans):
                if fq == "列表" and len(f_rec["items"]) == 0 and cp["scope"] == "每项":
                    continue
                if cp["form"] == "表达式":
                    _, f_heads, p_heads = UNIT._extract_expr_referenced_heads(cd["content"])
                    ref_fids = set(cp["used_fields"])
                    if is_comp_f or fid in f_heads:
                        ref_fids.add(fid)
                    ref_pids = set(p_heads)
                else:
                    bps = UNIT._extract_nl_brace_paths(cd["content"])
                    uses_self_sub = any(s[0] == fid and len(s) >= 2 for _, s in bps)
                    ref_fids = {s[0] for _, s in bps if not s[0].startswith("$") and s[0] != fid}
                    if not is_comp_f or uses_self_sub:
                        ref_fids.add(fid)
                    ref_pids = {s[0][1:] for _, s in bps if s[0].startswith("$")}

                if (any(_field_touches_missing_temp(rt, inst, uf) for uf in ref_fids)
                        or any(_param_touches_missing_temp(rt, bound_params[pid]) for pid in ref_pids)):
                    at = cp["at"]
                    if at not in seen_ats:
                        seen_ats.add(at)
                        deferred_ats.append(at)

        # 2. 再按 1..k 扫描因 '暂缺' 未能满足 is_type_check_ready 的 type_checks
        tc_defs = t_entry.get("type_checks", ())
        tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
        for tcd, tcp in zip(tc_defs, tc_plans):
            if rt.is_type_check_ready(inst, t_entry, t_plan, bound_params, tcd, tcp):
                continue
            if tcp["form"] == "表达式":
                _, _, p_heads = UNIT._extract_expr_referenced_heads(tcd["content"])
                ref_fids = set(tcp["used_fields"])
                ref_pids = set(p_heads)
            else:
                bps = UNIT._extract_nl_brace_paths(tcd["content"])
                if not bps:
                    ref_fids = set(t_plan["field_order"])
                    ref_pids = set()
                else:
                    ref_fids = {s[0] for _, s in bps if not s[0].startswith("$")}
                    ref_pids = {s[0][1:] for _, s in bps if s[0].startswith("$")}

            if (any(_field_touches_missing_temp(rt, inst, uf) for uf in ref_fids)
                    or any(_param_touches_missing_temp(rt, bound_params[pid]) for pid in ref_pids)):
                at = tcp["at"]
                if at not in seen_ats:
                    seen_ats.add(at)
                    deferred_ats.append(at)

    return missing_fields, deferred_ats


def _settle_voided_subtree_user_problems(
    rt,
    eid,
    plan,
    tp_map,
    p_orig,
    pre_active_guide_infos,
    pre_voided_ids,
    prev_prob_count,
):
    """按从根向下的 ((parent_field, item_seq), ...) 结构槽位路径一对一结算本次被作废子树内全部原未结用户问题（p_orig 及并存的 p_other）。"""
    newly_voided_ids = {r["ident"] for r in rt.instance_rows if r["voided"]} - pre_voided_ids
    old_entries = []
    for info in pre_active_guide_infos:
        old_host = info["host_inst"]
        if old_host["ident"] not in newly_voided_ids:
            continue
        old_entries.append({
            "problem": info["problem"],
            "slot": _composite_structural_slot(rt, old_host),
            "is_field_level": info["is_field_level"],
            "field": info["anchor_fid"] if info["is_field_level"] else None,
            "kind": info["problem"]["kind"],
        })

    # 先处理当次回答针对的 p_orig，再按 problem_no 升序处理其余 p_other
    old_entries.sort(
        key=lambda e: (
            0 if e["problem"]["problem_id"] == p_orig["problem_id"] else 1,
            e["problem"]["problem_no"],
        )
    )

    new_probs = rt._problems_by_exec.get(eid, ())[prev_prob_count:]
    new_prob_by_id = {p["problem_id"]: p for p in new_probs}

    unclaimed_cands = []
    seen_roots = set()
    for new_info in rt.list_active_awaiting_guide_problems(eid, plan, tp_map):
        p_tip = new_info["problem"]
        if p_tip["problem_id"] not in new_prob_by_id:
            continue
        cur_p = p_tip
        while cur_p.get("cause_problem_id") in new_prob_by_id:
            cur_p = new_prob_by_id[cur_p["cause_problem_id"]]
        p_new_root = cur_p
        if p_new_root.get("cause_problem_id") is not None or p_new_root["problem_id"] in seen_roots:
            continue
        seen_roots.add(p_new_root["problem_id"])
        unclaimed_cands.append({
            "tip": p_tip,
            "root": p_new_root,
            "root_no": p_new_root["problem_no"],
            "slot": _composite_structural_slot(rt, new_info["host_inst"]),
            "is_field_level": new_info["is_field_level"],
            "field": new_info["anchor_fid"] if new_info["is_field_level"] else None,
            "tip_kind": p_tip["kind"],
        })
    unclaimed_cands.sort(key=lambda c: c["root_no"])

    for idx_old, old_e in enumerate(old_entries):
        p_old = old_e["problem"]
        is_orig = (p_old["problem_id"] == p_orig["problem_id"])
        same_slot = [c for c in unclaimed_cands if c["slot"] == old_e["slot"]]
        remaining_field_claims_on_slot = {
            rem["field"]
            for rem in old_entries[idx_old + 1:]
            if rem["slot"] == old_e["slot"] and rem["is_field_level"]
        }

        chosen_c = None
        if old_e["is_field_level"]:
            chosen_c = next(
                (c for c in same_slot if c["is_field_level"] and c["field"] == old_e["field"]),
                None,
            )
            if chosen_c is None and is_orig:
                chosen_c = next(
                    (
                        c for c in same_slot
                        if not (c["is_field_level"] and c["field"] in remaining_field_claims_on_slot)
                    ),
                    None,
                )
        else:
            chosen_c = next(
                (c for c in same_slot if not c["is_field_level"] and c["tip_kind"] == old_e["kind"]),
                None,
            )
            if chosen_c is None:
                chosen_c = next((c for c in same_slot if not c["is_field_level"]), None)
            if chosen_c is None:
                chosen_c = next(
                    (
                        c for c in same_slot
                        if c["field"] not in remaining_field_claims_on_slot
                    ),
                    None,
                )

        if chosen_c is not None:
            unclaimed_cands.remove(chosen_c)
            p_new_root = chosen_c["root"]
            p_new_root["cause_problem_id"] = p_old["problem_id"]
            rt._append_step_internal(
                eid,
                p_old["problem_id"],
                "用户补充",
                f"用户补充回答后重新生成，仍有待引导问题 {p_new_root['problem_id']}",
            )
        else:
            rt._append_step_internal(
                eid,
                p_old["problem_id"],
                "用户补充解决",
                "用户补充回答后重新生成，问题已消除",
            )
            rt._resolve_problem_internal(eid, p_old["problem_id"], "用户补充解决")


def _validate_answer_layer1_to_3(rt, body):
    """run.answer_local 与 run.answer_with_impact 共用的第 1–3 层前置校验与目标问题/字段解析。"""
    INST._check_body_layer1_inst(
        body,
        required=("execution_id", "question_text", "answer_text", "fake_ai"),
        optional=("problem_id", "asking_field", "model_instance", "prompt_version"),
        allow_empty=False,
        has_state=rt._has_state,
    )
    # 第 2 层：① execution_id -> ② problem_id -> ③ asking_field & 配对 -> ④ question_text -> ⑤ answer_text -> ⑥ model/prompt -> ⑦ fake_ai
    eid = rt._require_exec_id_lex(body["execution_id"])
    explicit_pid = None
    if "problem_id" in body:
        explicit_pid, _ = rt._require_prob_id_lex(body["problem_id"])
    explicit_af = None
    if "asking_field" in body:
        explicit_af = rt._require_ident_lex(body["asking_field"])
        if explicit_pid is None:
            raise M.Bad("FORMAT_VALUE_INVALID")
    q_txt = body["question_text"]
    if not AI._non_blank_no_control(q_txt):
        raise M.Bad("FORMAT_VALUE_INVALID")
    ans_txt = body["answer_text"]
    if not SRC._is_valid_doc_content(ans_txt):
        raise M.Bad("MATERIAL_CONTENT_EMPTY")
    mi, pv = rt._validate_model_and_prompt_layer2(body)
    canon_script = rt._validate_fake_ai_layer2(body)

    # 第 3 层：① EXECUTION_NOT_FOUND -> ② PLAN_NOT_FOUND -> ③ EXECUTION_STATE_INVALID
    #        -> ④ ROOT_INSTANCE_NOT_FOUND -> ⑤ 目标问题与字段解析 -> ⑥ MODEL_INSTANCE_*
    ex = rt._find_execution(eid)
    if ex is None:
        raise M.Bad("EXECUTION_NOT_FOUND")
    plan = ex.get("plan")
    if plan is None:
        raise M.Bad("PLAN_NOT_FOUND")
    if ex["status"] != "执行中":
        raise M.Bad("EXECUTION_STATE_INVALID")
    active_root = _find_active_root_instance(rt, eid)
    if active_root is None:
        raise M.Bad("ROOT_INSTANCE_NOT_FOUND")

    tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
    if active_root["type"] not in tp_map or tp_map[active_root["type"]]["params"]:
        raise CaseStateError(f"活跃根实例 {active_root['ident']} 类型与执行计划不匹配或入口含未绑定参数")

    if explicit_pid is None:
        selected = rt.select_next_awaiting_guide_target(eid, plan, tp_map)
        if selected is None:
            raise M.Bad("NO_GUIDANCE_PENDING")
        p_orig = selected["problem"]
        asking_inst = selected["host_inst"]
        chosen_af = selected["asking_field"]
    else:
        p_orig = rt._find_problem_in_exec(eid, explicit_pid)
        if p_orig is None:
            raise M.Bad("PROBLEM_NOT_FOUND")
        p_info = rt.resolve_awaiting_guide_problem_info(eid, plan, tp_map, p_orig)
        if p_info is None:
            raise M.Bad("PROBLEM_NOT_AWAITING_GUIDE")
        asking_inst = p_info["host_inst"]
        ask_tp = tp_map[asking_inst["type"]]
        if explicit_af is not None:
            if explicit_af not in ask_tp["field_order"]:
                raise M.Bad("FIELD_NOT_DECLARED")
            if explicit_af not in p_info["fields"]:
                raise M.Bad("FORMAT_VALUE_INVALID")
            chosen_af = explicit_af
        else:
            chosen_af, _ = rt._select_field_and_history_for_problem(eid, p_orig, p_info["fields"])

    if len(chosen_af) > UNIT._annotation_col_width("asking_field_ident"):
        raise M.Bad("STORAGE_CONFLICT")
    provider_info = rt._check_model_enabled_layer3(mi)

    return {
        "eid": eid,
        "ex": ex,
        "plan": plan,
        "tp_map": tp_map,
        "p_orig": p_orig,
        "asking_inst": asking_inst,
        "asking_field": chosen_af,
        "question_text": q_txt,
        "answer_text": ans_txt,
        "mi": mi,
        "pv": pv,
        "provider_info": provider_info,
        "canon_script": canon_script,
    }


def _run_answer_local_on_guide_rt(rt, body):
    ctx = _validate_answer_layer1_to_3(rt, body)
    eid = ctx["eid"]
    ex = ctx["ex"]
    plan = ctx["plan"]
    tp_map = ctx["tp_map"]
    p_orig = ctx["p_orig"]
    asking_inst = ctx["asking_inst"]
    chosen_af = ctx["asking_field"]

    pre_voided_ids = {r["ident"] for r in rt.instance_rows if r["voided"]}
    prev_prob_count = len(rt._problems_by_exec.get(eid, ()))
    pre_guide_infos = rt.list_active_awaiting_guide_problems(eid, plan, tp_map)

    reg = rt.register_doc({
        "execution_id": eid,
        "source": "用户补充",
        "content": ctx["answer_text"],
    })
    if "error" in reg:
        return reg
    answer_doc = reg["ok"]["doc"]["doc"]

    am = rt.append_material({
        "instance_id": asking_inst["ident"],
        "position": answer_doc,
        "source": "用户补充",
    })
    if "error" in am:
        return am

    script_slots = AI.AiRuntime._prepare_runtime_script_slots(ctx["canon_script"])
    engine = ExecutionEngine(
        rt, ex, plan, ctx["mi"], ctx["pv"], ctx["provider_info"], script_slots, is_resume=True
    )
    new_start_inst = engine._regenerate_instance_for_engine(
        asking_inst,
        start_void_reason="用户补充回答触发本实例重新生成",
        inject_fields=None,
        inject_prob_snap=None,
    )

    engine._run_phase1_to_fixed_point()
    engine._run_phase2_reconstruct_and_complete()
    ann_snap = rt._record_annotation_internal(
        eid=eid,
        asking_inst=asking_inst,
        asking_field=chosen_af,
        problem_id=p_orig["problem_id"],
        material_doc=answer_doc,
        question_text=ctx["question_text"],
        impact_status="DEFAULT_LOCAL",
        regen_start_id=asking_inst["ident"],
        new_start_id=new_start_inst["ident"],
    )
    _settle_voided_subtree_user_problems(
        rt, eid, plan, tp_map, p_orig, pre_guide_infos, pre_voided_ids, prev_prob_count
    )
    engine._finalize_execution_ending_64()

    active_root = _find_active_root_instance(rt, eid)
    assert active_root is not None
    rendered_root = RENDER.render_instance(rt, active_root["ident"])
    insts_out, probs_out = _export_exec_instances_and_problems(rt, eid)
    una_out = rt._export_unassigned_for_exec(eid)
    anns_out = rt._export_annotations_for_exec(eid)

    return {"ok": OrderedDict([
        ("execution", RL._canon_execution_snapshot(ex, include_plan=False)),
        ("annotation", ann_snap),
        ("root_instance_id", active_root["ident"]),
        ("rendered_root", rendered_root),
        ("instances", insts_out),
        ("problems", probs_out),
        ("unassigned", una_out),
        ("annotations", anns_out),
    ])}


def _run_answer_with_impact_on_guide_rt(rt, body):
    ctx = _validate_answer_layer1_to_3(rt, body)
    eid = ctx["eid"]
    ex = ctx["ex"]
    plan = ctx["plan"]
    tp_map = ctx["tp_map"]
    p_orig = ctx["p_orig"]
    asking_inst = ctx["asking_inst"]
    chosen_af = ctx["asking_field"]

    pre_voided_ids = {r["ident"] for r in rt.instance_rows if r["voided"]}
    prev_prob_count = len(rt._problems_by_exec.get(eid, ()))
    pre_guide_infos = rt.list_active_awaiting_guide_problems(eid, plan, tp_map)

    script_slots = AI.AiRuntime._prepare_runtime_script_slots(ctx["canon_script"])

    reg = rt.register_doc({
        "execution_id": eid,
        "source": "用户补充",
        "content": ctx["answer_text"],
    })
    if "error" in reg:
        return reg
    answer_doc = reg["ok"]["doc"]["doc"]

    am_ask = rt.append_material({
        "instance_id": asking_inst["ident"],
        "position": answer_doc,
        "source": "用户补充",
    })
    if "error" in am_ask:
        return am_ask

    imp_out, ev_positions, target_inst = rt.invoke_impact_scope_ai_for_answer(
        asking_inst,
        answer_doc,
        ctx["answer_text"],
        ctx["question_text"],
        ctx["mi"],
        ctx["pv"],
        ctx["provider_info"],
        script_slots,
    )

    if imp_out["propagate"] is True:
        if target_inst["status"] == "已完成":
            target_inst["status"] = "处理中"
        if answer_doc not in rt._instance_material_positions(target_inst):
            am_tgt = rt.append_material({
                "instance_id": target_inst["ident"],
                "position": answer_doc,
                "source": "用户补充",
            })
            if "error" in am_tgt:
                return am_tgt
        regen_start_inst = target_inst
        void_rsn = "影响范围判定向上传递触发终点祖先重新生成"
        imp_status = "PROPAGATED"
    else:
        regen_start_inst = asking_inst
        void_rsn = "用户补充回答触发本实例重新生成"
        imp_status = "NO_PROPAGATE"

    engine = ExecutionEngine(
        rt, ex, plan, ctx["mi"], ctx["pv"], ctx["provider_info"], script_slots, is_resume=True
    )
    new_start_inst = engine._regenerate_instance_for_engine(
        regen_start_inst,
        start_void_reason=void_rsn,
        inject_fields=None,
        inject_prob_snap=None,
    )

    engine._run_phase1_to_fixed_point()
    engine._run_phase2_reconstruct_and_complete()
    ann_snap = rt._record_annotation_internal(
        eid=eid,
        asking_inst=asking_inst,
        asking_field=chosen_af,
        problem_id=p_orig["problem_id"],
        material_doc=answer_doc,
        question_text=ctx["question_text"],
        impact_status=imp_status,
        target_inst=(target_inst if imp_status == "PROPAGATED" else None),
        evidence_positions=(ev_positions if imp_status == "PROPAGATED" else None),
        impact_reason=imp_out["reason"],
        regen_start_id=regen_start_inst["ident"],
        new_start_id=new_start_inst["ident"],
    )
    _settle_voided_subtree_user_problems(
        rt, eid, plan, tp_map, p_orig, pre_guide_infos, pre_voided_ids, prev_prob_count
    )
    engine._finalize_execution_ending_64()

    active_root = _find_active_root_instance(rt, eid)
    assert active_root is not None
    rendered_root = RENDER.render_instance(rt, active_root["ident"])
    insts_out, probs_out = _export_exec_instances_and_problems(rt, eid)
    una_out = rt._export_unassigned_for_exec(eid)
    anns_out = rt._export_annotations_for_exec(eid)

    return {"ok": OrderedDict([
        ("execution", RL._canon_execution_snapshot(ex, include_plan=False)),
        ("annotation", ann_snap),
        ("root_instance_id", active_root["ident"]),
        ("rendered_root", rendered_root),
        ("instances", insts_out),
        ("problems", probs_out),
        ("unassigned", una_out),
        ("annotations", anns_out),
    ])}


def _run_mark_missing_temp_on_guide_rt(rt, body):
    INST._check_body_layer1_inst(
        body,
        required=("execution_id", "provided_by", "provide_when", "fake_ai"),
        optional=("problem_id", "model_instance", "prompt_version"),
        allow_empty=False,
        has_state=rt._has_state,
    )
    # 第 2 层：① execution_id -> ② problem_id -> ③ provided_by/provide_when -> ④ model/prompt -> ⑤ fake_ai
    eid = rt._require_exec_id_lex(body["execution_id"])
    explicit_pid = None
    if "problem_id" in body:
        explicit_pid, _ = rt._require_prob_id_lex(body["problem_id"])
    prov_by = body["provided_by"]
    prov_when = body["provide_when"]
    if not INST._plain_text_ok(prov_by, quotes=False) or not INST._plain_text_ok(prov_when, quotes=False):
        return {"error": "FORMAT_VALUE_INVALID"}
    mi, pv = rt._validate_model_and_prompt_layer2(body)
    canon_script = rt._validate_fake_ai_layer2(body)

    # 第 3 层：① EXECUTION_NOT_FOUND -> ② PLAN_NOT_FOUND -> ③ EXECUTION_STATE_INVALID
    #        -> ④ ROOT_INSTANCE_NOT_FOUND -> ⑤ 目标问题解析 -> ⑥ MODEL_INSTANCE_* -> ⑦ VARCHAR(255) 列宽预检
    ex = rt._find_execution(eid)
    if ex is None:
        return {"error": "EXECUTION_NOT_FOUND"}
    plan = ex.get("plan")
    if plan is None:
        return {"error": "PLAN_NOT_FOUND"}
    if ex["status"] != "执行中":
        return {"error": "EXECUTION_STATE_INVALID"}
    active_root = _find_active_root_instance(rt, eid)
    if active_root is None:
        return {"error": "ROOT_INSTANCE_NOT_FOUND"}

    tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
    if active_root["type"] not in tp_map or tp_map[active_root["type"]]["params"]:
        raise CaseStateError(f"活跃根实例 {active_root['ident']} 类型与执行计划不匹配或入口含未绑定参数")

    if explicit_pid is None:
        selected = rt.select_next_awaiting_guide_target(eid, plan, tp_map)
        if selected is None:
            return {"error": "NO_GUIDANCE_PENDING"}
        p_target = selected["problem"]
        host_inst = selected["host_inst"]
        target_fields = list(selected["fields"])
    else:
        p_target = rt._find_problem_in_exec(eid, explicit_pid)
        if p_target is None:
            return {"error": "PROBLEM_NOT_FOUND"}
        p_info = rt.resolve_awaiting_guide_problem_info(eid, plan, tp_map, p_target)
        if p_info is None:
            return {"error": "PROBLEM_NOT_AWAITING_GUIDE"}
        host_inst = p_info["host_inst"]
        target_fields = list(p_info["fields"])

    provider_info = rt._check_model_enabled_layer3(mi)
    if (len(prov_by) > rt._col_width("run_field_state", "missing_provided_by")
            or len(prov_when) > rt._col_width("run_field_state", "missing_provide_when")):
        return {"error": "STORAGE_CONFLICT"}

    script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
    engine = ExecutionEngine(rt, ex, plan, mi, pv, provider_info, script_slots, is_resume=True)

    # 1. 先作废并清空 F(p_target) 关联字段已有的旧子节点或旧提取结果（voided_by = host_inst.ident）
    host_pos = rt._derive_instance_position(host_inst)
    for fid in target_fields:
        f_rec = host_inst["fields"][fid]
        fq = f_rec["quantity"]
        newly_voided = []
        if f_rec.get("result") is not None or f_rec.get("items"):
            rt._void_field_existing_children_for_propagation(
                host_inst, fid, "字段记为暂缺而作废旧节点", newly_voided, voided_by=host_inst["ident"]
            )
            v_ids = {r["ident"] for r in newly_voided}
            for r in newly_voided:
                r["voided_by"] = host_inst["ident"]
            engine.executed_field_checks = {k for k in engine.executed_field_checks if k[0] not in v_ids}
            engine.executed_type_checks = {k for k in engine.executed_type_checks if k[0] not in v_ids}
        # 恢复为无值的 '待引导' 供 prob.resolve(action='记为暂缺') 原子写入暂缺状态
        clean_rec = {
            "field": fid,
            "quantity": fq,
            "status": "待引导",
            "blocked_by_problem": None,
            "provided_by": None,
            "provide_when": None,
        }
        if fq == "列表":
            clean_rec["items"] = []
        else:
            clean_rec["result"] = None
        host_inst["fields"][fid] = clean_rec

    # 2. 为 p_target 追加步骤并整单记为暂缺
    f_positions = [f"{host_pos}/{fid}" for fid in target_fields]
    rt._append_step_internal(
        eid,
        p_target["problem_id"],
        "记为暂缺",
        f"用户确认暂时无法提供（由{prov_by}于{prov_when}提供），已记为暂缺",
    )
    resv = rt.resolve({
        "execution_id": eid,
        "problem_id": p_target["problem_id"],
        "action": "记为暂缺",
        "involved_fields": f_positions,
        "provided_by": prov_by,
        "provide_when": prov_when,
    })
    if "error" in resv:
        return resv
    prob_snap = resv["ok"]["problem"]

    rt._session_reconstructed.discard(host_inst["ident"])
    rt._terminal_covered_cache.pop(host_inst["ident"], None)
    rt._reconstruct_invalidated.add(host_inst["ident"])
    engine._invalidate_checks_for_changed_fields(host_inst, set(target_fields))

    # 3. 沿活跃树 plan.dependencies 与父子传参边执行机械不动点暂缺级联（含已确认下游字段）
    while True:
        cascaded_any = False
        for inst in engine._active_dfs_instances():
            if inst["voided"]:
                continue
            t_plan = tp_map[inst["type"]]
            bound_params = engine._bound_params(inst)
            for fid in t_plan["field_order"]:
                cur_st = inst["fields"][fid]["status"]
                if cur_st == "暂缺":
                    continue
                dep_cls, missing_info = rt._classify_field_dependencies(
                    inst, t_plan, tp_map, bound_params, fid
                )
                if dep_cls == "cascade_missing":
                    if inst["status"] == "已完成":
                        inst["status"] = "处理中"
                    c_by, c_when = missing_info
                    engine._cascade_field_to_missing_temp(
                        inst, fid, c_by, c_when, void_reason="因上游字段暂缺级联而作废"
                    )
                    cascaded_any = True
        if not cascaded_any:
            break

    # 4. 继续推进其余就绪分支与终态还原检查，并执行 6.4 结束判定
    engine._run_phase1_to_fixed_point()
    engine._run_phase2_reconstruct_and_complete()

    missing_fields, deferred_checks = _collect_active_missing_fields_and_deferred_checks(
        rt, eid, plan, tp_map
    )
    active_root = _find_active_root_instance(rt, eid)
    assert active_root is not None
    rendered_root = RENDER.render_instance(rt, active_root["ident"])
    insts_out, probs_out = _export_exec_instances_and_problems(rt, eid)
    una_out = rt._export_unassigned_for_exec(eid)
    anns_out = rt._export_annotations_for_exec(eid)

    return {"ok": OrderedDict([
        ("execution", RL._canon_execution_snapshot(ex, include_plan=False)),
        ("problem", prob_snap),
        ("missing_fields", missing_fields),
        ("deferred_checks", deferred_checks),
        ("root_instance_id", active_root["ident"]),
        ("rendered_root", rendered_root),
        ("instances", insts_out),
        ("problems", probs_out),
        ("unassigned", una_out),
        ("annotations", anns_out),
    ])}


def _run_confirm_missing_temp_on_guide_rt(rt, body):
    # 第 1 层：仅允许 expected_deferred_checks 为空数组 []（expected_missing_fields 不可为空数组）
    if not body:
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    for k, v in body.items():
        if v is None or v == {}:
            return {"error": "FORMAT_STRUCTURE_INVALID"}
        if v == [] and k != "expected_deferred_checks":
            return {"error": "FORMAT_STRUCTURE_INVALID"}
    req_keys = ("execution_id", "decision", "expected_missing_fields", "expected_deferred_checks")
    if not rt._has_state and "state" in body:
        return {"error": "FORMAT_KEY_UNKNOWN"}
    if not set(body.keys()) <= set(req_keys):
        return {"error": "FORMAT_KEY_UNKNOWN"}
    for rk in req_keys:
        if rk not in body:
            return {"error": "FORMAT_KEY_MISSING"}

    # 第 2 层：① execution_id -> ② decision -> ③ expected_missing_fields -> ④ expected_deferred_checks
    eid = rt._require_exec_id_lex(body["execution_id"])
    decision = body["decision"]
    if not isinstance(decision, str) or decision not in ("确认完成", "放弃"):
        return {"error": "FORMAT_VALUE_INVALID"}

    exp_missing = body["expected_missing_fields"]
    if not isinstance(exp_missing, list):
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    for mp in exp_missing:
        if not isinstance(mp, str) or "error" in L.instance_position(mp):
            return {"error": "INSTANCE_POSITION_INVALID"}
    seen_m = set()
    for mp in exp_missing:
        p_ok = L.instance_position(mp)["ok"]
        if not p_ok["path"] or "id" in p_ok["path"][-1] or mp in seen_m:
            return {"error": "FORMAT_VALUE_INVALID"}
        seen_m.add(mp)

    exp_deferred = body["expected_deferred_checks"]
    if not isinstance(exp_deferred, list):
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    for dp_str in exp_deferred:
        if not isinstance(dp_str, str) or "error" in L.def_position(dp_str):
            return {"error": "DEF_POSITION_INVALID"}
    seen_d = set()
    for dp_str in exp_deferred:
        d_ok = L.def_position(dp_str)["ok"]
        mem = d_ok.get("member")
        if mem is None or ("type_check" not in mem and "field_check" not in mem) or dp_str in seen_d:
            return {"error": "FORMAT_VALUE_INVALID"}
        seen_d.add(dp_str)

    # 第 3 层：① EXECUTION_NOT_FOUND -> ② PLAN_NOT_FOUND -> ③ ex.status != '执行中'
    #        -> ④ ROOT_INSTANCE_NOT_FOUND -> ⑤ 活跃树收敛与暂缺存在性门卫 -> ⑥ MISSING_CONFIRMATION_STALE
    ex = rt._find_execution(eid)
    if ex is None:
        return {"error": "EXECUTION_NOT_FOUND"}
    plan = ex.get("plan")
    if plan is None:
        return {"error": "PLAN_NOT_FOUND"}
    if ex["status"] != "执行中":
        return {"error": "EXECUTION_STATE_INVALID"}
    active_root = _find_active_root_instance(rt, eid)
    if active_root is None:
        return {"error": "ROOT_INSTANCE_NOT_FOUND"}

    tp_map = UNIT.UnitAiRuntime._type_plan_map(plan)
    active_postorder = []

    def _collect_postorder(node):
        if node is None or node["voided"] or node["type"] in INST.R6_BUILTIN_COMPOSITES:
            return
        t_p = tp_map[node["type"]]
        for fn in t_p["field_order"]:
            fr = node["fields"][fn]
            if fr["quantity"] != "列表":
                er = fr.get("result")
                if er is not None and er["value_kind"] == "下层实例":
                    _collect_postorder(rt._find_composite_instance(er["child_instance_id"]))
            else:
                for it in fr["items"]:
                    if it["value_kind"] == "下层实例":
                        _collect_postorder(rt._find_composite_instance(it["child_instance_id"]))
        active_postorder.append(node)

    _collect_postorder(active_root)

    for inst in active_postorder:
        if any(fr["status"] in ("待处理", "待引导", "受阻") for fr in inst["fields"].values()):
            return {"error": "EXECUTION_STATE_INVALID"}
        if not rt.has_completed_terminal_reconstruct(inst):
            return {"error": "EXECUTION_STATE_INVALID"}

    exec_probs = rt._problems_by_exec.get(eid, ())
    superseded_pids = {p["cause_problem_id"] for p in exec_probs if p.get("cause_problem_id") is not None}
    if any(p["outcome"] is None and p["problem_id"] not in superseded_pids for p in exec_probs):
        return {"error": "EXECUTION_STATE_INVALID"}

    actual_missing, actual_deferred = _collect_active_missing_fields_and_deferred_checks(
        rt, eid, plan, tp_map
    )
    if not actual_missing:
        return {"error": "EXECUTION_STATE_INVALID"}

    if set(exp_missing) != set(actual_missing) or set(exp_deferred) != set(actual_deferred):
        return {"error": "MISSING_CONFIRMATION_STALE"}

    if decision == "确认完成":
        for inst in active_postorder:
            inst["status"] = "已完成"
        ex["status"] = "已结束"
        ex["outcome"] = "完成"
    else:
        ex["status"] = "已结束"
        ex["outcome"] = "未完成"

    rendered_root = RENDER.render_instance(rt, active_root["ident"])
    insts_out, probs_out = _export_exec_instances_and_problems(rt, eid)
    una_out = rt._export_unassigned_for_exec(eid)
    anns_out = rt._export_annotations_for_exec(eid)

    return {"ok": OrderedDict([
        ("execution", RL._canon_execution_snapshot(ex, include_plan=False)),
        ("decision", decision),
        ("confirmed_missing_fields", actual_missing),
        ("confirmed_deferred_checks", actual_deferred),
        ("root_instance_id", active_root["ident"]),
        ("rendered_root", rendered_root),
        ("instances", insts_out),
        ("problems", probs_out),
        ("unassigned", una_out),
        ("annotations", anns_out),
    ])}


# =====================================================================
# 统一事务执行包装与后状态核对（execute_with_state / verify_post_state / run）
# =====================================================================

LEVEL_A_RUN_METHODS = {
    "run.start_skeleton": "start_skeleton",
    "run.resume_skeleton": "resume_skeleton",
    "run.get_state": "get_state",
}
LEVEL_C_RUN_FUNCS = {
    "run.execute": _run_execute_on_recon_rt,
    "run.resume": _run_resume_on_recon_rt,
}
LEVEL_D_RUN_FUNCS = {
    "run.answer_local": _run_answer_local_on_guide_rt,
    "run.mark_missing_temp": _run_mark_missing_temp_on_guide_rt,
    "run.answer_with_impact": _run_answer_with_impact_on_guide_rt,
    "run.confirm_missing_temp": _run_confirm_missing_temp_on_guide_rt,
}
ALL_RUN_CAPABILITIES = (
    set(LEVEL_A_RUN_METHODS.keys())
    | set(LEVEL_C_RUN_FUNCS.keys())
    | set(LEVEL_D_RUN_FUNCS.keys())
)


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability not in ALL_RUN_CAPABILITIES:
        raise ValueError(f"未知能力：{capability}")

    is_level_a = (capability in LEVEL_A_RUN_METHODS)
    is_level_d = (capability in LEVEL_D_RUN_FUNCS)
    if is_level_a:
        rt_cls = SkeletonRuntime
    elif is_level_d:
        rt_cls = UNIT.GuideRuntime
    else:
        rt_cls = UNIT.ReconRuntime

    if not isinstance(inp, dict):
        rt = rt_cls(state=None, capability=capability)
        empty_snap = rt.export_state()
        return {"error": "FORMAT_STRUCTURE_INVALID"}, copy.deepcopy(empty_snap), empty_snap

    rt = rt_cls(
        state=inp.get("state"),
        capability=capability,
        state_present=("state" in inp),
    )
    before = copy.deepcopy(rt.export_state())
    body = {k: v for k, v in inp.items() if k != "state"}

    try:
        if is_level_a:
            res = getattr(rt, LEVEL_A_RUN_METHODS[capability])(body)
        elif is_level_d:
            res = LEVEL_D_RUN_FUNCS[capability](rt, body)
        else:
            res = LEVEL_C_RUN_FUNCS[capability](rt, body)
    except UNIT._AiInvocationAbort as ab:
        res = {"error": ab.code}
    except M.Bad as b:
        res = {"error": b.code}

    # 非调用期 AI 三类错误（含 STEP_SCRIPT_INVALID、STEP_SCRIPT_NO_MATCH、STORAGE_CONFLICT 等）严格整单回滚零副作用
    if "error" in res and res["error"] not in UNIT.INVOCATION_AI_ERRORS:
        return res, before, copy.deepcopy(before)

    after = rt.export_state()
    return res, before, after


def exported_after_to_loadable_state(after, level="A"):
    """将 export_state() 导出的快照转换为对应运行态分级（'A' | 'B' | 'C' | 'D'）可直接装入的前置 state 对象。"""
    doc_allow = {"execution_id", "doc", "doc_no", "source", "content", "replaces_doc"}
    inst_allow = {
        "instance_id", "execution_id", "type",
        "parent_instance_id", "parent_field", "item_seq",
        "status", "voided", "void_reason", "voided_by",
        "materials", "fields",
    }
    prob_allow = {
        "problem_id", "problem_no", "execution_id", "kind", "position",
        "candidate_sources", "found_at", "judgment", "cause_problem_id",
        "steps", "hand_to", "outcome",
    }

    st = OrderedDict([
        ("finalized", copy.deepcopy(after["library"]["finalized"])),
        ("designs", copy.deepcopy(after["library"]["designs"])),
        ("allocated_ids", copy.deepcopy(after["allocated_ids"])),
        ("executions", copy.deepcopy(after["executions"])),
        ("material_docs", [
            OrderedDict((k, copy.deepcopy(v)) for k, v in d.items() if k in doc_allow)
            for d in after["material_docs"]
        ]),
        ("instances", [
            OrderedDict((k, copy.deepcopy(v)) for k, v in inst.items() if k in inst_allow)
            for inst in after["instances"]
        ]),
        ("problems", [
            OrderedDict(
                (k, copy.deepcopy(v))
                for k, v in p.items()
                if k in prob_allow and not (k == "steps" and v == [])
            )
            for p in after["problems"]
        ]),
    ])
    if level in ("B", "C", "D"):
        if after.get("model_instances"):
            st["model_instances"] = copy.deepcopy(after["model_instances"])
        real_inp_by_fp = {}
        for lg in after.get("ai_call_logs", ()):
            fp = lg.get("fingerprint")
            ptxt = lg.get("prompt", "")
            if fp and fp not in real_inp_by_fp and "\n" in ptxt:
                try:
                    real_inp_by_fp[fp] = AI._strict_json_loads(ptxt.split("\n", 1)[1], "AI_OUTPUT_INVALID")
                except M.Bad:
                    pass
        cache_out = []
        for c in after.get("ai_cache", ()):
            chosen_in = copy.deepcopy(
                real_inp_by_fp.get(c["fingerprint"], c.get("input", c.get("canonical_input")))
            )
            chosen_out = AI._rebind_cached_output_for_call(c["call_kind"], c["output"], chosen_in)
            cache_out.append(OrderedDict([
                ("call_kind", c["call_kind"]),
                ("prompt_version", c["prompt_version"]),
                ("model_instance", c["model_instance"]),
                ("fingerprint", c["fingerprint"]),
                ("input", chosen_in),
                ("output", chosen_out),
            ]))
        st["ai_cache"] = cache_out
        log_allow = {
            "instance_key", "provider_type", "model_id",
            "call_kind", "prompt_version", "fingerprint", "cache_hit",
            "execution_id", "instance_position",
            "status", "prompt", "reply", "error_message",
        }
        st["ai_call_logs"] = [
            OrderedDict((k, copy.deepcopy(v)) for k, v in lg.items() if k in log_allow)
            for lg in after.get("ai_call_logs", ())
        ]
    if level in ("C", "D"):
        una_allow = {
            "instance_id", "seq", "position", "status",
            "eliminated_by_instance_id", "eliminated_by_field", "reported_problem_id",
        }
        st["unassigned"] = [
            OrderedDict((k, copy.deepcopy(v)) for k, v in u.items() if k in una_allow)
            for u in after.get("unassigned", ())
        ]
    if level == "D":
        ann_allow = {
            "annotation_id", "annotation_no", "execution_id",
            "asking_instance_id", "asking_position", "asking_field",
            "problem_id", "material_doc", "question_text",
            "impact_status", "target_instance_id", "target_position",
            "evidence_positions", "impact_reason",
            "regen_start_instance_id", "new_start_instance_id",
        }
        st["annotations"] = [
            OrderedDict((k, copy.deepcopy(v)) for k, v in a.items() if k in ann_allow)
            for a in after.get("annotations", ())
        ]
    return st


def verify_post_state(capability, inp, res, before, after):
    if capability not in ALL_RUN_CAPABILITIES:
        return f"后状态核对尚未支持：{capability}"

    inv_err = UNIT.verify_stage5_invariants(capability, inp, res, before, after, is_layer8=True)
    if inv_err is not None:
        return inv_err

    if "error" in res:
        return None

    ok = res["ok"]
    eid = inp["execution_id"]
    active_root = next(
        (
            x for x in after["instances"]
            if x["execution_id"] == eid and "parent_instance_id" not in x and not x["voided"]
        ),
        None,
    )

    if capability == "run.get_state":
        if active_root is None:
            if "root_instance_id" in ok:
                return "run.get_state 无存活根实例时不应输出顶层 root_instance_id"
        else:
            if ok.get("root_instance_id") != active_root["instance_id"]:
                return "run.get_state 的顶层 root_instance_id 与存活根实例不一致"
        return None

    if active_root is None or ok.get("root_instance_id") != active_root["instance_id"]:
        return f"{capability} 的顶层 root_instance_id ({ok.get('root_instance_id')}) 与存活根实例不一致"

    if capability in (
        "run.execute", "run.resume",
        "run.answer_local", "run.mark_missing_temp",
        "run.answer_with_impact", "run.confirm_missing_temp",
    ):
        render_state = exported_after_to_loadable_state(after, level="A")
        r_res, _, _ = RENDER.execute_with_state(
            "unit.render",
            {"state": render_state, "instance_id": active_root["instance_id"]},
        )
        if "ok" not in r_res or r_res["ok"]["rendered"] != ok["rendered_root"]:
            return f"{capability} 的 ok.rendered_root 与按值渲染活跃根实例结果不一致"

    return None


def run(capability, inp):
    res, _, _ = execute_with_state(capability, inp)
    return res
