#!/usr/bin/env python3
"""阶段 5 第 7 层运行单元（计划 5.2–5.8 unit.*）及第 B/C 级运行态的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》一、3，一、5，二、4（E1–E3），三、1–2，四、1（S1–S20），五、2–9，五、11–12（G1–G4），
五、14–16，第六部分（8 种已实现 AI 调用契约）及库表设计原则 R1–R4、R6–R7，
以及 docs/tests/README.md 第三节第 9 小节：
同源复用 reference_lex、reference_syntax、reference_model、reference_check、reference_link、
reference_src、reference_inst、reference_eval、reference_prob、reference_ai、reference_render，
从 README.md 第三节第 9 小节步骤 5.8 的 SQL 代码块机械解析 run_unassigned 列宽，
完整实现 UnitAiRuntime（第 B 级）、ReconRuntime（第 C 级）、全部 8 个 unit.* 能力及十项强不变量后状态核对。
"""
from collections import OrderedDict
import copy
import os
import re

import reference_ai as AI
import reference_check as C
import reference_eval as EVAL
import reference_inst as INST
import reference_lex as L
import reference_link as RL
import reference_model as M
import reference_prob as PROB
import reference_render as RENDER
import reference_src as SRC
import reference_syntax as S

CaseStateError = PROB.CaseStateError

HERE = os.path.dirname(os.path.abspath(__file__))
README_PATH = os.path.normpath(os.path.join(HERE, "..", "README.md"))

FIELD_LEVEL_AI_CALLS = frozenset({
    "抽取",
    "选择",
    "定位出处",
    "列项",
    "列全核验",
    "字段校验（自然语言）",
    "回查核验（归属）",
    "推断",
    "推断核验",
    "生成引导问题",
})
INSTANCE_LEVEL_AI_CALLS = frozenset({
    "类型校验（自然语言）",
    "还原检查",
    "影响范围判定",
})
INVOCATION_AI_ERRORS = frozenset({
    "FAKE_AI_NO_MATCH",
    "AI_INVOCATION_FAILED",
    "AI_OUTPUT_INVALID",
})
BLOCKING_FILLING_PROBLEM_KINDS = frozenset({
    "缺失",
    "来源不成立",
    "不清楚",
    "矛盾",
    "遗漏",
    "未列全",
    "定义失败",
    "重复",
    "不收敛",
})
UNASSIGNED_STATUSES = ("待汇总", "已消去", "已上报")
UNASSIGNED_DB_CODE_MAP = {
    "待汇总": "PENDING",
    "已消去": "ELIMINATED",
    "已上报": "REPORTED",
}


class _AiInvocationAbort(Exception):
    """调用期 AI 三类错误（已写入失败留痕，不回滚已完成留痕，立即中止当前能力返回错误码）。"""

    def __init__(self, code):
        super().__init__(code)
        self.code = code


def _load_stage58_column_widths(readme_path):
    """从 docs/tests/README.md 第三节第 9 小节步骤 5.8 的 SQL 代码块机械读取 run_unassigned 的 VARCHAR(N) 列宽。"""
    with open(readme_path, encoding="utf-8") as fh:
        readme = fh.read()
    section_pos = readme.find("### 9. 最小抽取闭环（计划 5.1–5.8）")
    assert section_pos >= 0, f"未能在 {readme_path} 找到第三节第 9 小节标题"
    anchor = "1. **步骤 `5.8` 建表：`run_unassigned`"
    pos = readme.find(anchor, section_pos)
    assert pos >= 0, f"未能在 {readme_path} 找到步骤 5.8 run_unassigned 建表锚点"
    fence_start = "```sql\n"
    s = readme.find(fence_start, pos)
    assert s > pos, f"未能在 {readme_path} 步骤 5.8 锚点后找到 SQL 代码块"
    s += len(fence_start)
    e = readme.find("\n```", s)
    assert e > s, f"未能在 {readme_path} 完整提取步骤 5.8 SQL 代码块"
    ddl = readme[s:e]

    widths = {}
    for m in re.finditer(r"CREATE TABLE (\w+)\s*\((.*?)\)\s*ENGINE=", ddl, re.S):
        tname, body = m.group(1), m.group(2)
        cols = {
            cm.group(1): int(cm.group(2))
            for cm in re.finditer(r"^\s*(\w+)\s+VARCHAR\((\d+)\)", body, re.M)
        }
        if cols:
            widths[tname] = cols

    assert set(widths.keys()) == {"run_unassigned"}, (
        f"未能从 {readme_path} 准确解析 run_unassigned 列宽：{set(widths.keys())}"
    )
    assert {"status", "eliminated_by_field_ident"} <= set(widths["run_unassigned"].keys())
    return widths


STAGE58_COLUMN_WIDTHS = _load_stage58_column_widths(README_PATH)


def _unassigned_col_width(col):
    return STAGE58_COLUMN_WIDTHS["run_unassigned"][col]


def _load_stage62_column_widths(readme_path):
    """从 docs/tests/README.md 第三节第 10 小节步骤 6.2 的 SQL 代码块机械读取 run_annotation 的 VARCHAR(N) 列宽。"""
    with open(readme_path, encoding="utf-8") as fh:
        readme = fh.read()
    section_pos = readme.find("### 10. 异常修补与人工交互（计划 6.1–6.4）")
    assert section_pos >= 0, f"未能在 {readme_path} 找到第三节第 10 小节标题"
    anchor = "1. **步骤 `6.2` 建表与补加唯一键：`run_annotation`、`run_annotation_evidence`**"
    pos = readme.find(anchor, section_pos)
    assert pos >= 0, f"未能在 {readme_path} 找到步骤 6.2 run_annotation 建表锚点"
    fence_start = "```sql\n"
    s = readme.find(fence_start, pos)
    assert s > pos, f"未能在 {readme_path} 步骤 6.2 锚点后找到 SQL 代码块"
    s += len(fence_start)
    e = readme.find("\n```", s)
    assert e > s, f"未能在 {readme_path} 完整提取步骤 6.2 SQL 代码块"
    ddl = readme[s:e]

    widths = {}
    for m in re.finditer(r"CREATE TABLE (\w+)\s*\((.*?)\)\s*ENGINE=", ddl, re.S):
        tname, body = m.group(1), m.group(2)
        cols = {
            cm.group(1): int(cm.group(2))
            for cm in re.finditer(r"^\s*(\w+)\s+VARCHAR\((\d+)\)", body, re.M)
        }
        if cols:
            widths[tname] = cols

    assert "run_annotation" in widths, f"未能从 {readme_path} 准确解析 run_annotation 列宽：{set(widths.keys())}"
    assert {"asking_field_ident", "impact_status"} <= set(widths["run_annotation"].keys())
    return widths


STAGE62_COLUMN_WIDTHS = _load_stage62_column_widths(README_PATH)


def _annotation_col_width(col):
    return STAGE62_COLUMN_WIDTHS["run_annotation"][col]


def _dedup_preserve_order(items):
    seen = set()
    out = []
    for it in items:
        if it not in seen:
            seen.add(it)
            out.append(it)
    return out


def _intervals_cover_closed_range(intervals, target_start, target_end):
    """按整数码点闭区间合并规则（next_start <= cur_end + 1 即合并相连）判断 intervals 并集是否完整覆盖 [target_start, target_end]。"""
    if not intervals:
        return False
    sorted_ivs = sorted(intervals, key=lambda iv: (iv[0], iv[1]))
    merged = []
    cur_s, cur_e = sorted_ivs[0]
    for nxt_s, nxt_e in sorted_ivs[1:]:
        if nxt_s <= cur_e + 1:
            if nxt_e > cur_e:
                cur_e = nxt_e
        else:
            merged.append((cur_s, cur_e))
            cur_s, cur_e = nxt_s, nxt_e
    merged.append((cur_s, cur_e))
    return any(ms <= target_start and me >= target_end for ms, me in merged)


def _extract_nl_brace_paths(check_text):
    """按首次出现顺序去重提取自然语言校验文本中成对花括号 {...} 内的规范名字路径列表（每项为 (raw_ref, segs)）。"""
    out = []
    seen = set()
    for m in re.finditer(r"\{([^{}]+)\}", check_text):
        raw_ref = m.group(1)
        if AI.NAME_OK_RE.fullmatch(raw_ref) and raw_ref not in seen:
            seen.add(raw_ref)
            out.append((raw_ref, raw_ref.split(".")))
    return out


def _extract_expr_referenced_heads(expr_text):
    """从表达式句法树提取实际引用的本类型字段集合与 $参数集合。"""
    ast = S.expression(expr_text)["ok"]
    field_heads = set()
    param_heads = set()

    def walk(x):
        if isinstance(x, dict):
            if "name" in x and isinstance(x["name"], list) and x["name"]:
                head = x["name"][0]
                if head.startswith("$"):
                    param_heads.add(head[1:])
                else:
                    field_heads.add(head)
            for v in x.values():
                walk(v)
        elif isinstance(x, list):
            for v in x:
                walk(v)

    walk(ast)
    return ast, field_heads, param_heads


# =====================================================================
# params / root_params 第 2 层词法与 JSON 形态白名单校验
# =====================================================================

def _validate_inline_value_subnode_layer2(node, allow_plain_str=False):
    if allow_plain_str and isinstance(node, str):
        if not node:
            raise M.Bad("PARAM_BINDING_INVALID")
        return
    if not isinstance(node, dict) or not node:
        raise M.Bad("PARAM_BINDING_INVALID")
    for k, v in node.items():
        if v is None or v == {}:
            raise M.Bad("PARAM_BINDING_INVALID")
        if v == [] and k != "items":
            raise M.Bad("PARAM_BINDING_INVALID")

    allowed = {"kind", "value", "empty", "instance_id", "fields", "items", "ref_target_id"}
    if not set(node.keys()) <= allowed:
        raise M.Bad("PARAM_BINDING_INVALID")
    if "kind" in node and node["kind"] not in ("value", "ref"):
        raise M.Bad("PARAM_BINDING_INVALID")

    payload_keys = [k for k in ("value", "empty", "instance_id", "fields", "items", "ref_target_id") if k in node]
    if len(payload_keys) != 1:
        raise M.Bad("PARAM_BINDING_INVALID")
    pk = payload_keys[0]
    if node.get("kind") == "ref" and pk not in ("ref_target_id", "empty"):
        raise M.Bad("PARAM_BINDING_INVALID")
    if pk == "ref_target_id":
        if not isinstance(node["ref_target_id"], str) or not re.fullmatch(L.INST_ID, node["ref_target_id"]):
            raise M.Bad("PARAM_BINDING_INVALID")
    elif pk == "value":
        if not isinstance(node["value"], str):
            raise M.Bad("PARAM_BINDING_INVALID")
    elif pk == "empty":
        if node["empty"] is not True:
            raise M.Bad("PARAM_BINDING_INVALID")
    elif pk == "instance_id":
        if not isinstance(node["instance_id"], str) or not re.fullmatch(L.INST_ID, node["instance_id"]):
            raise M.Bad("PARAM_BINDING_INVALID")
    elif pk == "fields":
        fdict = node["fields"]
        if not isinstance(fdict, dict) or not fdict:
            raise M.Bad("PARAM_BINDING_INVALID")
        for fk, fv in fdict.items():
            if not isinstance(fk, str) or "error" in L.identifier(fk):
                raise M.Bad("PARAM_BINDING_INVALID")
            _validate_inline_value_subnode_layer2(fv, allow_plain_str=False)
    else:
        items = node["items"]
        if not isinstance(items, list):
            raise M.Bad("PARAM_BINDING_INVALID")
        for it in items:
            _validate_inline_value_subnode_layer2(it, allow_plain_str=True)


def validate_params_layer2(raw_params):
    """第 2 层校验 params / root_params 的纯 JSON 形态与词法；不合规抛 M.Bad('PARAM_BINDING_INVALID')。"""
    if not isinstance(raw_params, dict) or not raw_params:
        raise M.Bad("PARAM_BINDING_INVALID")
    for p_ident, p_node in raw_params.items():
        if not isinstance(p_ident, str) or "error" in L.identifier(p_ident):
            raise M.Bad("PARAM_BINDING_INVALID")
        if not isinstance(p_node, dict) or not p_node:
            raise M.Bad("PARAM_BINDING_INVALID")
        for k, v in p_node.items():
            if v is None or v == {}:
                raise M.Bad("PARAM_BINDING_INVALID")
            if v == [] and k not in ("item_ids", "items"):
                raise M.Bad("PARAM_BINDING_INVALID")
        if "kind" not in p_node or not isinstance(p_node["kind"], str):
            raise M.Bad("PARAM_BINDING_INVALID")
        pkind = p_node["kind"]
        if pkind == "ref_list":
            if set(p_node.keys()) != {"kind", "item_ids"}:
                raise M.Bad("PARAM_BINDING_INVALID")
            iids = p_node["item_ids"]
            if not isinstance(iids, list):
                raise M.Bad("PARAM_BINDING_INVALID")
            seen_ids = set()
            for iid in iids:
                if not isinstance(iid, str) or not re.fullmatch(L.INST_ID, iid) or iid in seen_ids:
                    raise M.Bad("PARAM_BINDING_INVALID")
                seen_ids.add(iid)
        elif pkind == "value":
            allowed = {"kind", "value", "empty", "instance_id", "fields", "items"}
            if not set(p_node.keys()) <= allowed:
                raise M.Bad("PARAM_BINDING_INVALID")
            pkeys = [k for k in ("value", "empty", "instance_id", "fields", "items") if k in p_node]
            if len(pkeys) != 1:
                raise M.Bad("PARAM_BINDING_INVALID")
            _validate_inline_value_subnode_layer2(p_node, allow_plain_str=False)
        else:
            raise M.Bad("PARAM_BINDING_INVALID")


# =====================================================================
# 完结谓词、内联复合值渲染与 Eval 转换辅助
# =====================================================================

def is_composite_subtree_data_ready(rt, inst, _seen=None):
    """判断活跃复合实例 inst 及其整棵复合/引用目标子树是否全部字段已确认完结。"""
    if inst is None or inst["node_kind"] != "COMPOSITE" or inst["voided"]:
        return False
    if _seen is None:
        _seen = set()
    if inst["ident"] in _seen:
        return True
    next_seen = _seen | {inst["ident"]}

    for f_rec in inst["fields"].values():
        if f_rec["status"] != "已确认":
            return False
        if f_rec["quantity"] != "列表":
            er = f_rec.get("result")
            if er is None:
                continue
            if er["status"] != "已确认":
                return False
            vk = er["value_kind"]
            if vk in ("下层实例", "定义数据"):
                child = rt._find_composite_instance(er["child_instance_id"])
                if not is_composite_subtree_data_ready(rt, child, next_seen):
                    return False
            elif vk == "引用":
                ref_row = rt._find_any_instance(er["ref_target_id"])
                ult_row, landed = rt._chase_ref_to_ultimate_row(ref_row, require_active=True)
                if ult_row is None or landed is None or landed["status"] != "已确认":
                    return False
                if ult_row["node_kind"] == "COMPOSITE":
                    if not is_composite_subtree_data_ready(rt, ult_row, next_seen):
                        return False
        else:
            for it in f_rec["items"]:
                if it["status"] != "已确认":
                    return False
                vk = it["value_kind"]
                if vk == "下层实例":
                    child = rt._find_composite_instance(it["child_instance_id"])
                    if not is_composite_subtree_data_ready(rt, child, next_seen):
                        return False
                elif vk == "引用":
                    ref_row = rt._find_any_instance(it["ref_target_id"])
                    ult_row, landed = rt._chase_ref_to_ultimate_row(ref_row, require_active=True)
                    if ult_row is None or landed is None or landed["status"] != "已确认":
                        return False
                    if ult_row["node_kind"] == "COMPOSITE":
                        if not is_composite_subtree_data_ready(rt, ult_row, next_seen):
                            return False
    return True


def is_field_value_ready(rt, inst, fid):
    """判断实例 inst 的字段 fid 是否自身已确认且关联/引用的复合子树均完结就绪。"""
    f_rec = inst["fields"].get(fid)
    if f_rec is None or f_rec["status"] != "已确认":
        return False
    if f_rec["quantity"] != "列表":
        er = f_rec.get("result")
        if er is None:
            return True
        if er["status"] != "已确认":
            return False
        vk = er["value_kind"]
        if vk in ("下层实例", "定义数据"):
            return is_composite_subtree_data_ready(rt, rt._find_composite_instance(er["child_instance_id"]))
        if vk == "引用":
            ult_row, landed = rt._chase_ref_to_ultimate_row(
                rt._find_any_instance(er["ref_target_id"]), require_active=True
            )
            if ult_row is None or landed is None or landed["status"] != "已确认":
                return False
            if ult_row["node_kind"] == "COMPOSITE":
                return is_composite_subtree_data_ready(rt, ult_row)
            return True
        return True

    for it in f_rec["items"]:
        if it["status"] != "已确认":
            return False
        vk = it["value_kind"]
        if vk == "下层实例":
            if not is_composite_subtree_data_ready(rt, rt._find_composite_instance(it["child_instance_id"])):
                return False
        elif vk == "引用":
            ult_row, landed = rt._chase_ref_to_ultimate_row(
                rt._find_any_instance(it["ref_target_id"]), require_active=True
            )
            if ult_row is None or landed is None or landed["status"] != "已确认":
                return False
            if ult_row["node_kind"] == "COMPOSITE" and not is_composite_subtree_data_ready(rt, ult_row):
                return False
    return True


def is_param_value_ready(rt, bound_param):
    """判断依据参数 $p 是否完结就绪（按值参数恒就绪；按引用列表参数要求每项活跃列表项子树均完结就绪）。"""
    if bound_param["passing_mode"] == "按值":
        return True
    for iid in bound_param["item_ids"]:
        ref_row = rt._find_any_instance(iid)
        ult_row, landed = rt._chase_ref_to_ultimate_row(ref_row, require_active=True)
        if ult_row is None or landed is None or landed["status"] != "已确认":
            return False
        if ult_row["node_kind"] == "COMPOSITE" and not is_composite_subtree_data_ready(rt, ult_row):
            return False
    return True


# =====================================================================
# 第 B 级运行态：UnitAiRuntime（计划 5.2–5.6）
# =====================================================================

class UnitAiRuntime(PROB.ProbRuntime):
    """阶段 5 第 B 级运行态（V5–V12）：在 ProbRuntime 之上组合同源 AiRuntime 账本，实现 5.2–5.6 运行单元。"""

    def _allowed_state_keys(self):
        return super()._allowed_state_keys() | {"model_instances", "ai_cache", "ai_call_logs"}

    def _load_state(self, state, capability=None, state_present=False):
        self._ai_rt = AI.AiRuntime(state=None)
        if state is None:
            if state_present:
                raise CaseStateError("state 给出时必须是对象，不能为 null")
            super()._load_state(None, capability=capability, state_present=False)
            self._bind_ai_ledgers()
            return
        if not isinstance(state, dict):
            raise CaseStateError(f"state 必须是对象：{state!r}")

        allowed = self._allowed_state_keys()
        if not set(state.keys()) <= allowed:
            raise CaseStateError(f"state 含未知键：{sorted(set(state.keys()) - allowed)}")

        prob_keys = PROB.ProbRuntime._allowed_state_keys(self)
        prob_state = {k: v for k, v in state.items() if k in prob_keys}
        super()._load_state(prob_state, capability=capability, state_present=True)
        RENDER.validate_stage5_exec_instance_consistency(self)

        self._ai_rt.executions = self.executions
        self._ai_rt._load_model_instances_state(state.get("model_instances", []))
        self._ai_rt._load_ai_cache_state(state.get("ai_cache", []))
        self._ai_rt._load_ai_call_logs_state(state.get("ai_call_logs", []))
        self._bind_ai_ledgers()

    def _bind_ai_ledgers(self):
        self._ai_rt.executions = self.executions
        self.model_instances = self._ai_rt.model_instances
        self._model_instances_by_key = self._ai_rt._model_instances_by_key
        self.ai_cache = self._ai_rt.ai_cache
        self._cache_by_fp = self._ai_rt._cache_by_fp
        self.ai_call_logs = self._ai_rt.ai_call_logs

    def export_state(self):
        base = super().export_state()
        ai_snap = self._ai_rt.export_state()
        base["model_instances"] = ai_snap["model_instances"]
        base["ai_cache"] = ai_snap["ai_cache"]
        base["ai_call_logs"] = ai_snap["ai_call_logs"]
        return base

    # =====================================================================
    # 计划获取、素材读取与模型配置核对
    # =====================================================================

    def _get_or_derive_plan(self, eid):
        ex = self._find_execution(eid)
        if ex is None:
            raise CaseStateError(f"未找到执行：{eid!r}")
        if ex.get("plan") is not None:
            return ex["plan"]
        resolved_entries, problems = RL.resolve_and_check_tree(self, ex["entry_type"])
        if problems:
            raise CaseStateError(f"执行 {eid} 未提供 plan 且当前 finalized 无法通过 L1/L2：{problems}")
        return RL.build_execution_plan(self, ex["entry_type"], resolved_entries)

    @staticmethod
    def _type_plan_map(plan):
        return {tp["type"]: tp for tp in plan["type_plans"]}

    def _slice_material_text(self, eid, pos_str):
        res = self.read_doc({"execution_id": eid, "position": pos_str})
        assert "ok" in res, f"读取素材切片失败：{eid} {pos_str} -> {res}"
        return res["ok"]["text"]

    def _instance_material_positions(self, inst):
        return [m["position"] for m in inst["materials"]]

    def _instance_material_texts(self, inst):
        eid = inst["execution_id"]
        return [self._slice_material_text(eid, m["position"]) for m in inst["materials"]]

    def _validate_model_and_prompt_layer2(self, body):
        mi = "fake-default"
        if "model_instance" in body:
            mi = body["model_instance"]
            if not isinstance(mi, str) or not AI.KEY_IDENT_64_RE.fullmatch(mi):
                raise M.Bad("FORMAT_VALUE_INVALID")
        pv = "v1"
        if "prompt_version" in body:
            pv = body["prompt_version"]
            if not isinstance(pv, str) or not AI.PROMPT_VER_32_RE.fullmatch(pv):
                raise M.Bad("FORMAT_VALUE_INVALID")
        return mi, pv

    def _validate_fake_ai_layer2(self, body):
        try:
            return AI.validate_fake_ai_script_obj(body["fake_ai"])
        except M.Bad:
            raise M.Bad("FAKE_AI_SCRIPT_INVALID")

    def _check_model_enabled_layer3(self, model_instance):
        if model_instance == "fake-default":
            return ("fake-ai", "fake-script")
        mi_rec = self._model_instances_by_key.get(model_instance)
        if mi_rec is None:
            raise M.Bad("MODEL_INSTANCE_NOT_FOUND")
        if not mi_rec["enabled"] or not mi_rec["provider_enabled"]:
            raise M.Bad("MODEL_INSTANCE_DISABLED")
        return (mi_rec["provider_type"], mi_rec["model_id"])

    # =====================================================================
    # 第 7/8 层统一 AI 调用封装（含 8 种调用唯一 instance_position 映射与引文定位钩子）
    # =====================================================================

    def _invoke_unit_ai(
        self,
        inst,
        call_kind,
        field_ident,
        raw_input,
        scope_positions,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        allow_ambiguous_lookback_quote=False,
    ):
        """发起一次第 7/8 层 AI 调用，返回 (canon_output, located_info, cache_hit)。
        - instance_position > 512 在调用前抛 M.Bad('STORAGE_CONFLICT')；
        - cache_hit==False 时引文定位在入 ai_cache 前校验；cache_hit==True 时在当前 scope_positions 复核；
        - 调用期 AI 错误抛 _AiInvocationAbort(err_code)。
        """
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        if call_kind in FIELD_LEVEL_AI_CALLS:
            assert field_ident is not None, f"字段级调用 {call_kind} 必须提供 field_ident"
            log_ipos = f"{inst_pos}/{field_ident}"
        elif call_kind in INSTANCE_LEVEL_AI_CALLS:
            assert field_ident is None, f"实例级调用 {call_kind} 不应提供 field_ident"
            log_ipos = inst_pos
        else:
            raise AssertionError(f"未知的第 7/8 层 AI 调用种类：{call_kind!r}")

        if len(log_ipos) > AI.AI_COLUMN_WIDTHS["ai_call_log"]["instance_position"]:
            raise M.Bad("STORAGE_CONFLICT")

        canon_in = AI.validate_and_canonicalize_call_input(call_kind, raw_input)
        parsed_call = {
            "call_kind": call_kind,
            "model_instance": model_instance,
            "prompt_version": prompt_version,
            "execution_id": eid,
            "instance_position": log_ipos,
            "real_canon_input": canon_in,
        }

        located_holder = {}

        def _locate_one(qt):
            loc_res = self.locate_quote({
                "execution_id": eid,
                "scope": list(scope_positions),
                "quote": qt,
            })
            if "error" in loc_res:
                raise M.Bad("AI_OUTPUT_INVALID")
            return loc_res["ok"]["position"]

        def _locate_all_in_scope(qt):
            if not isinstance(qt, str) or qt == "" or "\x00" in qt:
                raise M.Bad("AI_OUTPUT_INVALID")
            seen_hits = set()
            ordered_positions = []
            qlen = len(qt)
            for item in scope_positions:
                doc, mp = self._validate_material_in_exec(eid, item)
                seg_start = mp.get("start", 1)
                seg_end = mp.get("end", doc["char_count"])
                slice_text = doc["content"][seg_start - 1 : seg_end]
                pos = 0
                while True:
                    idx = slice_text.find(qt, pos)
                    if idx == -1:
                        break
                    abs_start = seg_start + idx
                    abs_end = abs_start + qlen - 1
                    hit_key = (doc["doc_no"], abs_start, abs_end)
                    if hit_key not in seen_hits:
                        seen_hits.add(hit_key)
                        ordered_positions.append(f"src/d{doc['doc_no']}/{abs_start}~{abs_end}")
                    pos = idx + 1
            if not ordered_positions:
                raise M.Bad("AI_OUTPUT_INVALID")
            return ordered_positions

        def _post_validator(canon_out):
            if call_kind in ("抽取", "选择"):
                if canon_out["found"] is True:
                    if allow_ambiguous_lookback_quote:
                        matched = _locate_all_in_scope(canon_out["quote"])
                        located_holder["matched_positions"] = matched
                        located_holder["pos"] = matched[0]
                    else:
                        p = _locate_one(canon_out["quote"])
                        located_holder["matched_positions"] = [p]
                        located_holder["pos"] = p
                else:
                    located_holder["matched_positions"] = []
                    located_holder["pos"] = None
            elif call_kind == "定位出处":
                if canon_out["found"] is True:
                    if "quote" in canon_out:
                        p = _locate_one(canon_out["quote"])
                        located_holder["pos"] = p
                        located_holder["positions"] = [p]
                    else:
                        ps = [_locate_one(q) for q in canon_out["quotes"]]
                        if len(ps) != len(set(ps)):
                            raise M.Bad("AI_OUTPUT_INVALID")
                        located_holder["pos"] = ps[0]
                        located_holder["positions"] = ps
                else:
                    located_holder["pos"] = None
                    located_holder["positions"] = []
            elif call_kind == "列项":
                item_pos_lists = []
                for it in canon_out["items"]:
                    if "quote" in it:
                        item_pos_lists.append([_locate_one(it["quote"])])
                    else:
                        ps = [_locate_one(q) for q in it["quotes"]]
                        if len(ps) != len(set(ps)):
                            raise M.Bad("AI_OUTPUT_INVALID")
                        item_pos_lists.append(ps)
                located_holder["item_position_lists"] = item_pos_lists
                located_holder["item_positions"] = [ps[0] for ps in item_pos_lists]
            elif call_kind == "列全核验":
                ev_positions = []
                for m_it in canon_out.get("missing_items", ()):
                    ev_positions.append(_locate_one(m_it["quote"]))
                if "explicit_more_quote" in canon_out:
                    ev_positions.append(_locate_one(canon_out["explicit_more_quote"]))
                located_holder["evidence_positions"] = ev_positions
            elif call_kind in ("字段校验（自然语言）", "类型校验（自然语言）"):
                located_holder["evidence_positions"] = [
                    _locate_one(qt) for qt in canon_out.get("evidence_quotes", ())
                ]
            elif call_kind == "推断":
                if canon_out["found"] is True:
                    located_holder["evidence_positions"] = _dedup_preserve_order([
                        _locate_one(qt) for qt in canon_out["evidence_quotes"]
                    ])
                else:
                    located_holder["evidence_positions"] = []
            elif call_kind == "影响范围判定":
                if canon_out["propagate"] is True:
                    located_holder["evidence_positions"] = _dedup_preserve_order([
                        _locate_one(qt) for qt in canon_out["evidence_quotes"]
                    ])
                else:
                    located_holder["evidence_positions"] = []
            elif call_kind == "还原检查":
                cov_locs = []
                for c_it in canon_out["covered"]:
                    if "quote" in c_it:
                        cov_locs.append(_locate_one(c_it["quote"]))
                    else:
                        cov_locs.append(None)
                omi_locs = [_locate_one(o_it["quote"]) for o_it in canon_out["omitted"]]
                una_locs = [_locate_one(u_it["quote"]) for u_it in canon_out["unassigned"]]
                located_holder["covered_positions"] = cov_locs
                located_holder["omitted_positions"] = omi_locs
                located_holder["unassigned_positions"] = una_locs

        res = self._ai_rt._execute_invocation_step3(
            parsed_call,
            provider_info,
            script_slots,
            post_output_validator=_post_validator,
        )
        if "error" in res:
            raise _AiInvocationAbort(res["error"])
        ok = res["ok"]
        return ok["output"], located_holder, ok["cache_hit"]

    # =====================================================================
    # params / root_params 第 3 层语义核对与内联值/实例统一编码
    # =====================================================================

    def _validate_and_bind_inline_composite(self, eid, type_name, raw_fields):
        """第 3 层递归核对内联复合对象 {"fields": {...}}，返回规范化内联树结构。"""
        comp_entry = self._get_composite_type_entry(type_name)
        if comp_entry is None or type_name in INST.R6_BUILTIN_COMPOSITES:
            raise M.Bad("PARAM_BINDING_INVALID")
        declared = {f["identifier"]: f for f in comp_entry["fields"]}
        if set(raw_fields.keys()) != set(declared.keys()):
            raise M.Bad("PARAM_BINDING_INVALID")

        parsed_fields = OrderedDict()
        for f_idx, f_def in enumerate(comp_entry["fields"]):
            fid = f_def["identifier"]
            fq = f_def["quantity"]
            sub_node = raw_fields[fid]
            if "ref_target" in f_def:
                rt_name = f_def["ref_target"]
                if rt_name.startswith("$"):
                    raise M.Bad("PARAM_BINDING_INVALID")
                if fq == "列表":
                    if "items" not in sub_node:
                        raise M.Bad("PARAM_BINDING_INVALID")
                    # 内联引用列表要求每项提供 ref_target_id 指向同执行活跃列表项，或按目标元素类型核对
                    ref_ids = []
                    for r_it in sub_node["items"]:
                        if not isinstance(r_it, dict) or "ref_target_id" not in r_it:
                            raise M.Bad("PARAM_BINDING_INVALID")
                        rid = r_it["ref_target_id"]
                        t_row = self._find_any_instance(rid)
                        if t_row is None or t_row["execution_id"] != eid or t_row["voided"]:
                            raise M.Bad("PARAM_BINDING_INVALID")
                        ult_row, landed = self._chase_ref_to_ultimate_row(t_row, require_active=True)
                        if ult_row is None or landed is None or landed["status"] != "已确认":
                            raise M.Bad("PARAM_BINDING_INVALID")
                        if ult_row["node_kind"] == "COMPOSITE" and not is_composite_subtree_data_ready(self, ult_row):
                            raise M.Bad("PARAM_BINDING_INVALID")
                        ref_ids.append(rid)
                    ls = f_def.get("list_spec", {})
                    if len(ref_ids) < ls.get("min_items", 0):
                        raise M.Bad("PARAM_BINDING_INVALID")
                    if "max_items" in ls and len(ref_ids) > ls["max_items"]:
                        raise M.Bad("PARAM_BINDING_INVALID")
                    parsed_fields[fid] = {"vkind": "ref_list", "item_ids": ref_ids}
                else:
                    if "empty" in sub_node:
                        if fq == "必填":
                            raise M.Bad("PARAM_BINDING_INVALID")
                        parsed_fields[fid] = {"vkind": "empty"}
                    elif "ref_target_id" in sub_node:
                        rid = sub_node["ref_target_id"]
                        t_row = self._find_any_instance(rid)
                        if t_row is None or t_row["execution_id"] != eid or t_row["voided"]:
                            raise M.Bad("PARAM_BINDING_INVALID")
                        ult_row, landed = self._chase_ref_to_ultimate_row(t_row, require_active=True)
                        if ult_row is None or landed is None or landed["status"] != "已确认":
                            raise M.Bad("PARAM_BINDING_INVALID")
                        if ult_row["node_kind"] == "COMPOSITE" and not is_composite_subtree_data_ready(self, ult_row):
                            raise M.Bad("PARAM_BINDING_INVALID")
                        parsed_fields[fid] = {"vkind": "ref_single", "ref_target_id": rid}
                    else:
                        raise M.Bad("PARAM_BINDING_INVALID")
                continue

            ft = f_def["type"]
            if ft.startswith("{") or ft in C.DEF_TYPES:
                raise M.Bad("PARAM_BINDING_INVALID")

            if fq == "列表":
                if "items" not in sub_node:
                    raise M.Bad("PARAM_BINDING_INVALID")
                raw_items = sub_node["items"]
                ls = f_def.get("list_spec", {})
                if len(raw_items) < ls.get("min_items", 0):
                    raise M.Bad("PARAM_BINDING_INVALID")
                if "max_items" in ls and len(raw_items) > ls["max_items"]:
                    raise M.Bad("PARAM_BINDING_INVALID")
                if ft in RL.SIX_VALUE_BUILTINS:
                    vals = []
                    for it in raw_items:
                        v_str = it if isinstance(it, str) else (it.get("value") if isinstance(it, dict) else None)
                        if v_str is None or not INST._valid_builtin_literal_value(ft, v_str, allow_quotes=False):
                            raise M.Bad("PARAM_BINDING_INVALID")
                        vals.append(v_str)
                    parsed_fields[fid] = {"vkind": "val_list", "elem_type": ft, "items": vals}
                else:
                    comp_items = []
                    for it in raw_items:
                        comp_items.append(self._validate_and_bind_single_comp_value(eid, ft, it))
                    parsed_fields[fid] = {"vkind": "comp_list", "elem_type": ft, "items": comp_items}
            else:
                if "empty" in sub_node:
                    if fq == "必填":
                        raise M.Bad("PARAM_BINDING_INVALID")
                    parsed_fields[fid] = {"vkind": "empty", "elem_type": ft}
                elif ft in RL.SIX_VALUE_BUILTINS:
                    if "value" not in sub_node or not INST._valid_builtin_literal_value(
                        ft, sub_node["value"], allow_quotes=False
                    ):
                        raise M.Bad("PARAM_BINDING_INVALID")
                    parsed_fields[fid] = {"vkind": "literal", "elem_type": ft, "value": sub_node["value"]}
                else:
                    c_bound = self._validate_and_bind_single_comp_value(eid, ft, sub_node)
                    parsed_fields[fid] = c_bound

        return {"vkind": "inline_comp", "type": type_name, "fields": parsed_fields}

    def _validate_and_bind_single_comp_value(self, eid, expected_type, node):
        if not isinstance(node, dict):
            raise M.Bad("PARAM_BINDING_INVALID")
        if "instance_id" in node:
            cid = node["instance_id"]
            c_inst = self._find_composite_instance(cid)
            if (c_inst is None
                    or c_inst["execution_id"] != eid
                    or c_inst["voided"]
                    or c_inst["type"] != expected_type
                    or not is_composite_subtree_data_ready(self, c_inst)):
                raise M.Bad("PARAM_BINDING_INVALID")
            return {"vkind": "inst_comp", "type": expected_type, "instance_id": cid}
        if "fields" in node:
            return self._validate_and_bind_inline_composite(eid, expected_type, node["fields"])
        raise M.Bad("PARAM_BINDING_INVALID")

    def validate_and_bind_params_layer3(self, eid, type_entry, type_plan, raw_params):
        """第 3 层对照目标类型 TypeDef.params 与 type_plan.params 核对参数绑定语义与完结性，返回 OrderedDict[param_id, BoundParam]。"""
        raw_params = raw_params or {}
        plan_params = type_plan["params"]
        def_params_by_id = {p["identifier"]: p for p in type_entry.get("params", ())}
        expected_pnames = {p["identifier"] for p in plan_params}
        if set(raw_params.keys()) != expected_pnames:
            raise M.Bad("PARAM_BINDING_INVALID")

        bound = OrderedDict()
        for pm in plan_params:
            pid = pm["identifier"]
            pq = pm["quantity"]
            pty = pm["type"]
            pmode = pm["passing_mode"]
            p_def = def_params_by_id[pid]
            p_node = raw_params[pid]

            if pmode == "按引用":
                if p_node.get("kind") != "ref_list" or pq != "列表":
                    raise M.Bad("PARAM_BINDING_INVALID")
                item_ids = []
                for iid in p_node["item_ids"]:
                    t_row = self._find_any_instance(iid)
                    if (t_row is None
                            or t_row["execution_id"] != eid
                            or t_row["voided"]
                            or t_row["parent_instance_id"] is None
                            or t_row["item_seq"] is None):
                        raise M.Bad("PARAM_BINDING_INVALID")
                    t_parent = self._find_composite_instance(t_row["parent_instance_id"])
                    if t_parent is None or t_parent["voided"]:
                        raise M.Bad("PARAM_BINDING_INVALID")
                    tp_field = t_parent["fields"].get(t_row["parent_field"])
                    if tp_field is None or "items" not in tp_field:
                        raise M.Bad("PARAM_BINDING_INVALID")
                    if not any(it["item_id"] == iid for it in tp_field["items"]):
                        raise M.Bad("PARAM_BINDING_INVALID")
                    elem_ty = self._ultimate_list_item_element_type(t_row, require_active=True)
                    if elem_ty != pty:
                        raise M.Bad("PARAM_BINDING_INVALID")
                    item_ids.append(iid)
                bound[pid] = {
                    "identifier": pid,
                    "name": p_def["name"],
                    "quantity": pq,
                    "type": pty,
                    "passing_mode": "按引用",
                    "item_ids": item_ids,
                    "snapshot": OrderedDict([("kind", "ref_list"), ("item_ids", list(item_ids))]),
                }
                continue

            # passing_mode == "按值"
            if p_node.get("kind") != "value":
                raise M.Bad("PARAM_BINDING_INVALID")

            if pq == "列表":
                if "items" not in p_node:
                    raise M.Bad("PARAM_BINDING_INVALID")
                raw_items = p_node["items"]
                if pty in RL.SIX_VALUE_BUILTINS:
                    vals = []
                    for it in raw_items:
                        v_str = it if isinstance(it, str) else (it.get("value") if isinstance(it, dict) else None)
                        if v_str is None or not INST._valid_builtin_literal_value(pty, v_str, allow_quotes=False):
                            raise M.Bad("PARAM_BINDING_INVALID")
                        vals.append(v_str)
                    bound[pid] = {
                        "identifier": pid,
                        "name": p_def["name"],
                        "quantity": "列表",
                        "type": pty,
                        "passing_mode": "按值",
                        "val_data": {"vkind": "val_list", "elem_type": pty, "items": vals},
                        "snapshot": OrderedDict([("kind", "value"), ("items", list(vals))]),
                    }
                else:
                    comp_items = []
                    snap_items = []
                    for it in raw_items:
                        cb = self._validate_and_bind_single_comp_value(eid, pty, it)
                        comp_items.append(cb)
                        snap_items.append(self._comp_bound_to_param_subsnapshot(cb))
                    bound[pid] = {
                        "identifier": pid,
                        "name": p_def["name"],
                        "quantity": "列表",
                        "type": pty,
                        "passing_mode": "按值",
                        "val_data": {"vkind": "comp_list", "elem_type": pty, "items": comp_items},
                        "snapshot": OrderedDict([("kind", "value"), ("items", snap_items)]),
                    }
            else:
                if "items" in p_node:
                    raise M.Bad("PARAM_BINDING_INVALID")
                if "empty" in p_node:
                    if pq != "可选":
                        raise M.Bad("PARAM_BINDING_INVALID")
                    bound[pid] = {
                        "identifier": pid,
                        "name": p_def["name"],
                        "quantity": "可选",
                        "type": pty,
                        "passing_mode": "按值",
                        "val_data": {"vkind": "empty", "elem_type": pty},
                        "snapshot": OrderedDict([("kind", "value"), ("empty", True)]),
                    }
                elif pty in RL.SIX_VALUE_BUILTINS:
                    if "value" not in p_node or not INST._valid_builtin_literal_value(
                        pty, p_node["value"], allow_quotes=False
                    ):
                        raise M.Bad("PARAM_BINDING_INVALID")
                    v_str = p_node["value"]
                    bound[pid] = {
                        "identifier": pid,
                        "name": p_def["name"],
                        "quantity": pq,
                        "type": pty,
                        "passing_mode": "按值",
                        "val_data": {"vkind": "literal", "elem_type": pty, "value": v_str},
                        "snapshot": OrderedDict([("kind", "value"), ("value", v_str)]),
                    }
                else:
                    cb = self._validate_and_bind_single_comp_value(eid, pty, p_node)
                    sub_snap = self._comp_bound_to_param_subsnapshot(cb)
                    snap = OrderedDict([("kind", "value")])
                    for sk, sv in sub_snap.items():
                        snap[sk] = sv
                    bound[pid] = {
                        "identifier": pid,
                        "name": p_def["name"],
                        "quantity": pq,
                        "type": pty,
                        "passing_mode": "按值",
                        "val_data": cb,
                        "snapshot": snap,
                    }
        return bound

    def _comp_bound_to_param_subsnapshot(self, cb):
        if cb["vkind"] == "inst_comp":
            return OrderedDict([("instance_id", cb["instance_id"])])
        f_out = OrderedDict()
        for fk, fv in cb["fields"].items():
            vk = fv["vkind"]
            if vk == "empty":
                f_out[fk] = OrderedDict([("empty", True)])
            elif vk == "literal":
                f_out[fk] = OrderedDict([("value", fv["value"])])
            elif vk == "ref_single":
                f_out[fk] = OrderedDict([("ref_target_id", fv["ref_target_id"])])
            elif vk == "ref_list":
                f_out[fk] = OrderedDict([
                    ("items", [OrderedDict([("ref_target_id", rid)]) for rid in fv["item_ids"]])
                ])
            elif vk == "val_list":
                f_out[fk] = OrderedDict([("items", list(fv["items"]))])
            elif vk == "comp_list":
                f_out[fk] = OrderedDict([
                    ("items", [self._comp_bound_to_param_subsnapshot(x) for x in fv["items"]])
                ])
            else:
                f_out[fk] = self._comp_bound_to_param_subsnapshot(fv)
        return OrderedDict([("fields", f_out)])

    # =====================================================================
    # 渲染内联复合值、统一值编码（AI 输入）、路径取值与传参推导
    # =====================================================================

    def _render_inline_comp(self, inline_cb):
        comp_entry = self._get_composite_type_entry(inline_cb["type"])
        tmpl = S.template(comp_entry["sentence"])["ok"]
        f_def_by_id = {f["identifier"]: f for f in comp_entry["fields"]}
        f_vals = inline_cb["fields"]

        def _render_sub_item(fv):
            vk = fv["vkind"]
            if vk == "literal":
                return fv["value"]
            if vk == "inst_comp":
                return RENDER._strip_one_trailing_sentence_punct(
                    RENDER.render_instance(self, fv["instance_id"])
                )
            if vk == "inline_comp":
                return RENDER._strip_one_trailing_sentence_punct(self._render_inline_comp(fv))
            if vk == "ref_single":
                return self._encode_ref_target_for_embed(fv["ref_target_id"])
            raise AssertionError(f"意外的内联单值类型：{vk!r}")

        def _is_empty(fid):
            fv = f_vals[fid]
            if fv["vkind"] == "empty":
                return True
            if fv["vkind"] in ("val_list", "comp_list", "ref_list"):
                items = fv.get("items") if "items" in fv else fv["item_ids"]
                return len(items) == 0
            return False

        def _render_slot(fid):
            fv = f_vals[fid]
            vk = fv["vkind"]
            if vk == "val_list":
                return "、".join(fv["items"])
            if vk == "comp_list":
                return "、".join(_render_sub_item(x) for x in fv["items"])
            if vk == "ref_list":
                return "、".join(self._encode_ref_target_for_embed(rid) for rid in fv["item_ids"])
            if vk == "empty":
                return ""
            return _render_sub_item(fv)

        def _render_parts(parts):
            out = []
            for p in parts:
                if "text" in p:
                    out.append(p["text"])
                elif "slot" in p:
                    out.append(_render_slot(p["slot"]))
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
                    if nullable_fid is not None and _is_empty(nullable_fid):
                        out.append(p["empty"])
                    else:
                        out.append(_render_parts(fparts))
            return "".join(out)

        return _render_parts(tmpl["parts"])

    def _encode_ref_target_for_embed(self, ref_target_id):
        ult_row, landed = self._chase_ref_to_ultimate_row(
            self._find_any_instance(ref_target_id), require_active=True
        )
        if ult_row["node_kind"] == "COMPOSITE":
            return RENDER._strip_one_trailing_sentence_punct(
                RENDER.render_instance(self, ult_row["ident"])
            )
        return landed["value"]

    def _encode_ref_target_top_value(self, ref_target_id):
        """引用目标统一值编码（顶层保留完整渲染句句末标点）。"""
        ult_row, landed = self._chase_ref_to_ultimate_row(
            self._find_any_instance(ref_target_id), require_active=True
        )
        if ult_row["node_kind"] == "COMPOSITE":
            return RENDER.render_instance(self, ult_row["ident"])
        return landed["value"]

    def _encode_comp_bound_top_value(self, cb):
        if cb["vkind"] == "inst_comp":
            return RENDER.render_instance(self, cb["instance_id"])
        return self._render_inline_comp(cb)

    def encode_bound_param_for_ai(self, bp):
        """将已完结就绪的 BoundParam 按统一确定性编码转为字符串或字符串数组。"""
        if bp["passing_mode"] == "按引用":
            return [self._encode_ref_target_top_value(iid) for iid in bp["item_ids"]]
        vd = bp["val_data"]
        vk = vd["vkind"]
        if vk == "empty":
            return "（空）"
        if vk == "literal":
            return vd["value"]
        if vk in ("inst_comp", "inline_comp"):
            return self._encode_comp_bound_top_value(vd)
        if vk == "val_list":
            return list(vd["items"])
        if vk == "comp_list":
            return [self._encode_comp_bound_top_value(x) for x in vd["items"]]
        raise AssertionError(f"未知的按值参数 vkind：{vk!r}")

    def encode_instance_field_for_ai(self, inst, fid):
        """将已满足 is_field_value_ready 的实例字段按统一确定性编码转为字符串或字符串数组。"""
        f_rec = inst["fields"][fid]
        if f_rec["quantity"] != "列表":
            er = f_rec.get("result")
            if er is None:
                return "（空）"
            vk = er["value_kind"]
            if vk == "字面量":
                return er["value"]
            if vk in ("下层实例", "定义数据"):
                return RENDER.render_instance(self, er["child_instance_id"])
            if vk == "引用":
                return self._encode_ref_target_top_value(er["ref_target_id"])
            raise AssertionError(f"未知 value_kind：{vk!r}")

        out = []
        for it in f_rec["items"]:
            vk = it["value_kind"]
            if vk == "字面量":
                out.append(it["value"])
            elif vk == "下层实例":
                out.append(RENDER.render_instance(self, it["child_instance_id"]))
            elif vk == "引用":
                out.append(self._encode_ref_target_top_value(it["ref_target_id"]))
            else:
                raise AssertionError(f"未知列表项 value_kind：{vk!r}")
        return out

    def _resolve_path_display_and_encoded_value(
        self,
        inst,
        type_entry,
        bound_params,
        segs,
        self_override=None,
    ):
        """解析自然语言校验花括号路径 segs，返回 (display_name, encoded_value)。
        self_override: None 或 {"field": self_fid, "mode": "pre_comp"|"ready_single"|"ready_item", "value": ..., "comp_inst": ...}。
        """
        head = segs[0]
        if self_override is not None and head == self_override["field"]:
            f_def = next(f for f in type_entry["fields"] if f["identifier"] == head)
            if len(segs) == 1:
                return f_def["name"], self_override["value"]
            cur_inst = self_override["comp_inst"]
            cur_entry = self._get_composite_type_entry(cur_inst["type"])
            name_parts = [f_def["name"]]
            return self._walk_composite_path_for_ai(cur_inst, cur_entry, segs[1:], name_parts)

        if head.startswith("$"):
            pid = head[1:]
            bp = bound_params[pid]
            if len(segs) == 1:
                return bp["name"], self.encode_bound_param_for_ai(bp)
            name_parts = [bp["name"]]
            cur_entry = self._get_composite_type_entry(bp["type"])
            vd = bp["val_data"]
            if vd["vkind"] == "empty":
                return self._walk_empty_schema_tail_for_ai(cur_entry, segs[1:], name_parts)
            if vd["vkind"] == "inst_comp":
                cur_inst = self._find_composite_instance(vd["instance_id"])
                return self._walk_composite_path_for_ai(cur_inst, cur_entry, segs[1:], name_parts)
            return self._walk_inline_comp_path_for_ai(vd, cur_entry, segs[1:], name_parts)

        f_def = next(f for f in type_entry["fields"] if f["identifier"] == head)
        if len(segs) == 1:
            return f_def["name"], self.encode_instance_field_for_ai(inst, head)

        name_parts = [f_def["name"]]
        f_rec = inst["fields"][head]
        er = f_rec.get("result")
        sub_entry = self._resolve_single_field_target_composite_entry(type_entry, f_def)
        if er is None:
            return self._walk_empty_schema_tail_for_ai(sub_entry, segs[1:], name_parts)
        if er["value_kind"] in ("下层实例", "定义数据"):
            cur_inst = self._find_composite_instance(er["child_instance_id"])
        else:
            cur_inst, _ = self._chase_ref_to_ultimate_row(
                self._find_any_instance(er["ref_target_id"]), require_active=True
            )
        return self._walk_composite_path_for_ai(cur_inst, sub_entry, segs[1:], name_parts)

    def _resolve_single_field_target_composite_entry(self, owner_entry, f_def):
        if "ref_target" in f_def:
            rt = f_def["ref_target"]
            if rt.startswith("$"):
                p_def = next(p for p in owner_entry.get("params", ()) if p["identifier"] == rt[1:])
                return self._get_composite_type_entry(p_def["type"])
            prev_f = next(f for f in owner_entry["fields"] if f["identifier"] == rt)
            return self._resolve_single_field_target_composite_entry(owner_entry, prev_f)
        return self._get_composite_type_entry(f_def["type"])

    def _walk_empty_schema_tail_for_ai(self, cur_entry, rem_segs, name_parts):
        cur = cur_entry
        last_f_def = None
        for seg in rem_segs:
            last_f_def = next(f for f in cur["fields"] if f["identifier"] == seg)
            name_parts.append(last_f_def["name"])
            if seg != rem_segs[-1]:
                cur = self._resolve_single_field_target_composite_entry(cur, last_f_def)
        val = [] if last_f_def["quantity"] == "列表" else "（空）"
        return ".".join(name_parts), val

    def _walk_composite_path_for_ai(self, cur_inst, cur_entry, rem_segs, name_parts):
        for idx, seg in enumerate(rem_segs):
            f_def = next(f for f in cur_entry["fields"] if f["identifier"] == seg)
            name_parts.append(f_def["name"])
            is_last = (idx == len(rem_segs) - 1)
            if is_last:
                return ".".join(name_parts), self.encode_instance_field_for_ai(cur_inst, seg)
            er = cur_inst["fields"][seg].get("result")
            nxt_entry = self._resolve_single_field_target_composite_entry(cur_entry, f_def)
            if er is None:
                return self._walk_empty_schema_tail_for_ai(nxt_entry, rem_segs[idx + 1:], name_parts)
            if er["value_kind"] in ("下层实例", "定义数据"):
                cur_inst = self._find_composite_instance(er["child_instance_id"])
            else:
                cur_inst, _ = self._chase_ref_to_ultimate_row(
                    self._find_any_instance(er["ref_target_id"]), require_active=True
                )
            cur_entry = nxt_entry
        raise AssertionError("rem_segs 不能为空")

    def _walk_inline_comp_path_for_ai(self, inline_cb, cur_entry, rem_segs, name_parts):
        cur_cb = inline_cb
        for idx, seg in enumerate(rem_segs):
            f_def = next(f for f in cur_entry["fields"] if f["identifier"] == seg)
            name_parts.append(f_def["name"])
            fv = cur_cb["fields"][seg]
            is_last = (idx == len(rem_segs) - 1)
            if is_last:
                vk = fv["vkind"]
                if vk == "empty":
                    val = "（空）"
                elif vk == "literal":
                    val = fv["value"]
                elif vk in ("inst_comp", "inline_comp"):
                    val = self._encode_comp_bound_top_value(fv)
                elif vk == "ref_single":
                    val = self._encode_ref_target_top_value(fv["ref_target_id"])
                elif vk == "val_list":
                    val = list(fv["items"])
                elif vk == "comp_list":
                    val = [self._encode_comp_bound_top_value(x) for x in fv["items"]]
                elif vk == "ref_list":
                    val = [self._encode_ref_target_top_value(rid) for rid in fv["item_ids"]]
                else:
                    raise AssertionError(f"意外内联字段 vkind：{vk!r}")
                return ".".join(name_parts), val

            nxt_entry = self._resolve_single_field_target_composite_entry(cur_entry, f_def)
            if fv["vkind"] == "empty":
                return self._walk_empty_schema_tail_for_ai(nxt_entry, rem_segs[idx + 1:], name_parts)
            if fv["vkind"] == "inst_comp":
                c_inst = self._find_composite_instance(fv["instance_id"])
                return self._walk_composite_path_for_ai(c_inst, nxt_entry, rem_segs[idx + 1:], name_parts)
            if fv["vkind"] == "ref_single":
                ult_inst, _ = self._chase_ref_to_ultimate_row(
                    self._find_any_instance(fv["ref_target_id"]), require_active=True
                )
                return self._walk_composite_path_for_ai(ult_inst, nxt_entry, rem_segs[idx + 1:], name_parts)
            cur_cb = fv
            cur_entry = nxt_entry
        raise AssertionError("rem_segs 不能为空")

    # =====================================================================
    # 三类 dependencies 解锁检查与向子实例计算传参
    # =====================================================================

    def _normal_extract_source_kind(self, eid, mat_positions):
        for mp in mat_positions:
            doc, _ = self._validate_material_in_exec(eid, mp)
            if doc["source"] == "用户补充":
                return "用户补充"
        return "原文"

    def are_field_dependencies_ready(self, inst, type_plan, tp_map, bound_params, to_field):
        """检查 to_field 的全部入边是否已满足三类 dependencies 解锁条件。"""
        field_plan_map = {f["identifier"]: f for f in type_plan["fields"]}
        tf_plan = field_plan_map[to_field]

        for dep in type_plan["dependencies"]:
            if dep["to_field"] != to_field:
                continue
            dk = dep["kind"]
            fk = dep["from_kind"]
            fp = dep["from_path"]

            if dk == "动态类型":
                if not self._check_path_confirmed_to_end(inst, fp, require_end_value_ready=False, allow_empty_short_circuit=False):
                    return False
                continue

            is_by_ref = (dk == "引用")
            if dk == "传参":
                if tf_plan["value_kind"] == "静态复合类型":
                    target_tp = tp_map[tf_plan["target"]]
                    pm_obj = next(p for p in target_tp["params"] if p["identifier"] == dep["to_param"])
                    is_by_ref = (pm_obj["passing_mode"] == "按引用")
                else:
                    is_by_ref = False

            if is_by_ref:
                if fk == "参数":
                    # 参数在进入本实例时身份已绑定（或按值复合参数已完结）
                    continue
                if not self._check_path_confirmed_to_end(inst, fp, require_end_value_ready=False, allow_empty_short_circuit=True):
                    return False
            else:
                # 按值传参：要求终点满足完结就绪（途中遇空可选单值短路为空视为解锁）
                if fk == "参数":
                    bp = bound_params[dep["from_param"]]
                    if not is_param_value_ready(self, bp):
                        return False
                else:
                    if not self._check_path_confirmed_to_end(inst, fp, require_end_value_ready=True, allow_empty_short_circuit=True):
                        return False
        return True

    def _inspect_composite_subtree_tri_or_missing(self, comp_inst, tp_map, _seen=None):
        """检查复合实例子树是否存在未决三态（待处理/待引导/受阻）或暂缺字段。
        返回 ('undecided', None) | ('missing', (provided_by, provide_when)) | ('ready', None)。
        终点子树按实例 S4 字段交织深入子实例的前序遍历取首个 '暂缺' 字段说明。
        """
        if comp_inst is None or comp_inst["node_kind"] != "COMPOSITE" or comp_inst["voided"]:
            return ("undecided", None)
        if _seen is None:
            _seen = set()
        if comp_inst["ident"] in _seen:
            return ("ready", None)
        next_seen = _seen | {comp_inst["ident"]}

        t_plan = tp_map.get(comp_inst["type"])
        f_order = (
            t_plan["field_order"]
            if t_plan is not None
            else list(comp_inst["fields"].keys())
        )
        first_missing = None
        for fid in f_order:
            f_rec = comp_inst["fields"][fid]
            st = f_rec["status"]
            if st in ("待处理", "待引导", "受阻"):
                return ("undecided", None)
            if st == "暂缺":
                if first_missing is None:
                    first_missing = (f_rec["provided_by"], f_rec["provide_when"])
                continue
            # st == '已确认'，立即按字段交织前序递归深入关联/引用子实例
            if f_rec["quantity"] != "列表":
                er = f_rec.get("result")
                if er is None:
                    continue
                if er["value_kind"] in ("下层实例", "定义数据"):
                    sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(
                        self._find_composite_instance(er["child_instance_id"]), tp_map, next_seen
                    )
                    if sub_st == "undecided":
                        return ("undecided", None)
                    if sub_st == "missing" and first_missing is None:
                        first_missing = sub_info
                elif er["value_kind"] == "引用":
                    ult_row, landed = self._chase_ref_to_ultimate_row(
                        self._find_any_instance(er["ref_target_id"]), require_active=True
                    )
                    if ult_row is None or landed is None:
                        return ("undecided", None)
                    if landed["status"] in ("待处理", "待引导", "受阻"):
                        return ("undecided", None)
                    if landed["status"] == "暂缺":
                        if first_missing is None:
                            first_missing = (landed["provided_by"], landed["provide_when"])
                    elif ult_row["node_kind"] == "COMPOSITE":
                        sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(
                            ult_row, tp_map, next_seen
                        )
                        if sub_st == "undecided":
                            return ("undecided", None)
                        if sub_st == "missing" and first_missing is None:
                            first_missing = sub_info
            else:
                for it in f_rec["items"]:
                    if it["status"] in ("待处理", "待引导", "受阻"):
                        return ("undecided", None)
                    if it["status"] == "暂缺":
                        if first_missing is None:
                            first_missing = (it["provided_by"], it["provide_when"])
                        continue
                    if it["value_kind"] == "下层实例":
                        sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(
                            self._find_composite_instance(it["child_instance_id"]), tp_map, next_seen
                        )
                        if sub_st == "undecided":
                            return ("undecided", None)
                        if sub_st == "missing" and first_missing is None:
                            first_missing = sub_info
                    elif it["value_kind"] == "引用":
                        ult_row, landed = self._chase_ref_to_ultimate_row(
                            self._find_any_instance(it["ref_target_id"]), require_active=True
                        )
                        if ult_row is None or landed is None:
                            return ("undecided", None)
                        if landed["status"] in ("待处理", "待引导", "受阻"):
                            return ("undecided", None)
                        if landed["status"] == "暂缺":
                            if first_missing is None:
                                first_missing = (landed["provided_by"], landed["provide_when"])
                        elif ult_row["node_kind"] == "COMPOSITE":
                            sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(
                                ult_row, tp_map, next_seen
                            )
                            if sub_st == "undecided":
                                return ("undecided", None)
                            if sub_st == "missing" and first_missing is None:
                                first_missing = sub_info

        if first_missing is not None:
            return ("missing", first_missing)
        return ("ready", None)

    def _classify_path_tri_or_missing(self, inst, segs, tp_map, require_end_value_ready, allow_empty_short_circuit):
        """对字段依赖路径 segs 分类：返回 ('undecided', None) | ('missing', (by, when)) | ('ready', None)。"""
        cur = inst
        for idx, seg in enumerate(segs):
            f_rec = cur["fields"].get(seg)
            if f_rec is None:
                return ("undecided", None)
            st = f_rec["status"]
            if st in ("待处理", "待引导", "受阻"):
                return ("undecided", None)
            if st == "暂缺":
                return ("missing", (f_rec["provided_by"], f_rec["provide_when"]))

            is_last = (idx == len(segs) - 1)
            if not is_last:
                er = f_rec.get("result")
                if er is None:
                    return ("ready", None) if allow_empty_short_circuit else ("undecided", None)
                if er["status"] in ("待处理", "待引导", "受阻"):
                    return ("undecided", None)
                if er["status"] == "暂缺":
                    return ("missing", (er["provided_by"], er["provide_when"]))
                if er["value_kind"] in ("下层实例", "定义数据"):
                    cur = self._find_composite_instance(er["child_instance_id"])
                elif er["value_kind"] == "引用":
                    cur, _ = self._chase_ref_to_ultimate_row(
                        self._find_any_instance(er["ref_target_id"]), require_active=True
                    )
                else:
                    return ("undecided", None)
                if cur is None or cur["node_kind"] != "COMPOSITE" or cur["voided"]:
                    return ("undecided", None)
                continue

            if not require_end_value_ready:
                return ("ready", None)
            if is_field_value_ready(self, cur, seg):
                return ("ready", None)

            # require_end_value_ready 为 True 且自身已确认但子树未完结：扫描终点复合/引用子树
            first_missing = None
            if f_rec["quantity"] != "列表":
                er = f_rec.get("result")
                if er is None:
                    return ("ready", None)
                if er["value_kind"] in ("下层实例", "定义数据"):
                    sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(
                        self._find_composite_instance(er["child_instance_id"]), tp_map
                    )
                    if sub_st == "undecided":
                        return ("undecided", None)
                    if sub_st == "missing":
                        first_missing = sub_info
                elif er["value_kind"] == "引用":
                    ult_row, landed = self._chase_ref_to_ultimate_row(
                        self._find_any_instance(er["ref_target_id"]), require_active=True
                    )
                    if ult_row is None or landed is None or landed["status"] in ("待处理", "待引导", "受阻"):
                        return ("undecided", None)
                    if landed["status"] == "暂缺":
                        first_missing = (landed["provided_by"], landed["provide_when"])
                    elif ult_row["node_kind"] == "COMPOSITE":
                        sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(ult_row, tp_map)
                        if sub_st == "undecided":
                            return ("undecided", None)
                        if sub_st == "missing":
                            first_missing = sub_info
            else:
                for it in f_rec["items"]:
                    if it["value_kind"] == "下层实例":
                        sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(
                            self._find_composite_instance(it["child_instance_id"]), tp_map
                        )
                        if sub_st == "undecided":
                            return ("undecided", None)
                        if sub_st == "missing" and first_missing is None:
                            first_missing = sub_info
                    elif it["value_kind"] == "引用":
                        ult_row, landed = self._chase_ref_to_ultimate_row(
                            self._find_any_instance(it["ref_target_id"]), require_active=True
                        )
                        if ult_row is None or landed is None or landed["status"] in ("待处理", "待引导", "受阻"):
                            return ("undecided", None)
                        if landed["status"] == "暂缺":
                            if first_missing is None:
                                first_missing = (landed["provided_by"], landed["provide_when"])
                        elif ult_row["node_kind"] == "COMPOSITE":
                            sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(ult_row, tp_map)
                            if sub_st == "undecided":
                                return ("undecided", None)
                            if sub_st == "missing" and first_missing is None:
                                first_missing = sub_info

            if first_missing is not None:
                return ("missing", first_missing)
            return ("undecided", None)
        return ("ready", None)

    def _classify_field_dependencies(self, inst, type_plan, tp_map, bound_params, to_field):
        """统一依赖三态/暂缺分类器（供 ExecutionEngine 五、4 第 2 步与 run.mark_missing_temp 不动点级联同源共用）：
        - 若任一入边尚触及 待处理/待引导/受阻 -> 返回 ('wait', None)；
        - 若全部入边均已脱离三态且存在至少一条 暂缺 阻塞入边 -> 返回 ('cascade_missing', (provided_by, provide_when))（取首个阻塞入边）；
        - 若全部入边均已解锁就绪（含空可选单值正常短路） -> 返回 ('ready', None)。
        """
        field_plan_map = {f["identifier"]: f for f in type_plan["fields"]}
        tf_plan = field_plan_map[to_field]
        first_missing_info = None

        for dep in type_plan["dependencies"]:
            if dep["to_field"] != to_field:
                continue
            dk = dep["kind"]
            fk = dep["from_kind"]
            fp = dep["from_path"]

            if dk == "动态类型":
                edge_st, edge_info = self._classify_path_tri_or_missing(
                    inst, fp, tp_map, require_end_value_ready=False, allow_empty_short_circuit=False
                )
            else:
                is_by_ref = (dk == "引用")
                if dk == "传参":
                    if tf_plan["value_kind"] == "静态复合类型":
                        target_tp = tp_map[tf_plan["target"]]
                        pm_obj = next(p for p in target_tp["params"] if p["identifier"] == dep["to_param"])
                        is_by_ref = (pm_obj["passing_mode"] == "按引用")
                    else:
                        is_by_ref = False

                if is_by_ref:
                    if fk == "参数":
                        edge_st, edge_info = ("ready", None)
                    else:
                        edge_st, edge_info = self._classify_path_tri_or_missing(
                            inst, fp, tp_map, require_end_value_ready=False, allow_empty_short_circuit=True
                        )
                else:
                    if fk == "参数":
                        bp = bound_params[dep["from_param"]]
                        if is_param_value_ready(self, bp):
                            edge_st, edge_info = ("ready", None)
                        else:
                            # 按引用列表参数转按值传参：检查各项子树三态/暂缺
                            p_first_missing = None
                            p_undecided = False
                            for iid in bp["item_ids"]:
                                ult_row, landed = self._chase_ref_to_ultimate_row(
                                    self._find_any_instance(iid), require_active=True
                                )
                                if ult_row is None or landed is None or landed["status"] in ("待处理", "待引导", "受阻"):
                                    p_undecided = True
                                    break
                                if landed["status"] == "暂缺":
                                    if p_first_missing is None:
                                        p_first_missing = (landed["provided_by"], landed["provide_when"])
                                elif ult_row["node_kind"] == "COMPOSITE":
                                    sub_st, sub_info = self._inspect_composite_subtree_tri_or_missing(ult_row, tp_map)
                                    if sub_st == "undecided":
                                        p_undecided = True
                                        break
                                    if sub_st == "missing" and p_first_missing is None:
                                        p_first_missing = sub_info
                            if p_undecided:
                                edge_st, edge_info = ("undecided", None)
                            elif p_first_missing is not None:
                                edge_st, edge_info = ("missing", p_first_missing)
                            else:
                                edge_st, edge_info = ("ready", None)
                    else:
                        edge_st, edge_info = self._classify_path_tri_or_missing(
                            inst, fp, tp_map, require_end_value_ready=True, allow_empty_short_circuit=True
                        )

            if edge_st == "undecided":
                return ("wait", None)
            if edge_st == "missing" and first_missing_info is None:
                first_missing_info = edge_info

        if first_missing_info is not None:
            return ("cascade_missing", first_missing_info)
        return ("ready", None)

    def _check_path_confirmed_to_end(self, inst, segs, require_end_value_ready, allow_empty_short_circuit):
        cur = inst
        for idx, seg in enumerate(segs):
            f_rec = cur["fields"].get(seg)
            if f_rec is None or f_rec["status"] != "已确认":
                return False
            is_last = (idx == len(segs) - 1)
            if is_last:
                if require_end_value_ready:
                    return is_field_value_ready(self, cur, seg)
                return True
            er = f_rec.get("result")
            if er is None:
                return allow_empty_short_circuit
            if er["status"] != "已确认":
                return False
            if er["value_kind"] in ("下层实例", "定义数据"):
                cur = self._find_composite_instance(er["child_instance_id"])
            elif er["value_kind"] == "引用":
                cur, _ = self._chase_ref_to_ultimate_row(
                    self._find_any_instance(er["ref_target_id"]), require_active=True
                )
            else:
                return False
            if cur is None or cur["node_kind"] != "COMPOSITE" or cur["voided"]:
                return False
        return True

    def compute_child_arguments(self, inst, parent_entry, parent_bound_params, field_def, child_type_plan):
        """按子类型 params 声明顺序计算传入参数，返回 (child_bound_params, child_args_snapshot)。"""
        eid = inst["execution_id"]
        child_entry = self._get_composite_type_entry(child_type_plan["type"])
        arg_expr_by_param = {a["param"]: a["value"] for a in field_def.get("arguments", ())}

        raw_child_params = OrderedDict()
        child_args_out = []

        for pm in child_type_plan["params"]:
            pid = pm["identifier"]
            pq = pm["quantity"]
            pmode = pm["passing_mode"]
            arg_text = arg_expr_by_param[pid]
            ast = S.arg_value(arg_text)["ok"]

            if "literal" in ast:
                lk = ast["literal"]
                lv = ast["value"]
                if lk == "set":
                    ek = lv["element_kind"]
                    elems = (
                        [e["value"] for e in lv["elements"]]
                        if ek == "text"
                        else [S.gen_literal(ek, e) for e in lv["elements"]]
                    )
                    p_snap = OrderedDict([("kind", "value"), ("items", elems)])
                else:
                    val_str = lv["value"] if lk == "text" else S.gen_literal(lk, lv)
                    p_snap = OrderedDict([("kind", "value"), ("value", val_str)])
            else:
                segs = ast["name"]
                if pmode == "按引用":
                    iids = self._eval_arg_path_by_ref(inst, parent_bound_params, segs)
                    p_snap = OrderedDict([("kind", "ref_list"), ("item_ids", iids)])
                else:
                    p_snap = self._eval_arg_path_by_value(inst, parent_entry, parent_bound_params, segs, pq)

            raw_child_params[pid] = p_snap
            child_args_out.append(OrderedDict([
                ("param", pid),
                ("passing_mode", pmode),
                ("value", copy.deepcopy(p_snap)),
            ]))

        child_bound = self.validate_and_bind_params_layer3(eid, child_entry, child_type_plan, raw_child_params)
        return child_bound, child_args_out

    def _eval_arg_path_by_ref(self, inst, parent_bound_params, segs):
        head = segs[0]
        if head.startswith("$"):
            bp = parent_bound_params[head[1:]]
            if len(segs) == 1:
                assert bp["passing_mode"] == "按引用"
                return list(bp["item_ids"])
            vd = bp["val_data"]
            if vd["vkind"] == "empty":
                return []
            if vd["vkind"] == "inst_comp":
                cur_inst = self._find_composite_instance(vd["instance_id"])
                return self._walk_inst_path_for_ref_ids(cur_inst, segs[1:])
            return self._walk_inline_path_for_ref_ids(vd, segs[1:])
        return self._walk_inst_path_for_ref_ids(inst, segs)

    def _walk_inst_path_for_ref_ids(self, cur_inst, segs):
        cur = cur_inst
        for idx, seg in enumerate(segs):
            f_rec = cur["fields"][seg]
            if idx == len(segs) - 1:
                return [it["item_id"] for it in f_rec["items"]]
            er = f_rec.get("result")
            if er is None:
                return []
            if er["value_kind"] in ("下层实例", "定义数据"):
                cur = self._find_composite_instance(er["child_instance_id"])
            else:
                cur, _ = self._chase_ref_to_ultimate_row(
                    self._find_any_instance(er["ref_target_id"]), require_active=True
                )
        return []

    def _walk_inline_path_for_ref_ids(self, inline_cb, segs):
        cur_cb = inline_cb
        for idx, seg in enumerate(segs):
            fv = cur_cb["fields"][seg]
            if idx == len(segs) - 1:
                if fv["vkind"] == "ref_list":
                    return list(fv["item_ids"])
                if fv["vkind"] == "comp_list":
                    return [x["instance_id"] for x in fv["items"] if x["vkind"] == "inst_comp"]
                return []
            if fv["vkind"] == "empty":
                return []
            if fv["vkind"] == "inst_comp":
                return self._walk_inst_path_for_ref_ids(self._find_composite_instance(fv["instance_id"]), segs[idx + 1:])
            if fv["vkind"] == "ref_single":
                ult, _ = self._chase_ref_to_ultimate_row(
                    self._find_any_instance(fv["ref_target_id"]), require_active=True
                )
                return self._walk_inst_path_for_ref_ids(ult, segs[idx + 1:])
            cur_cb = fv
        return []

    def _eval_arg_path_by_value(self, inst, parent_entry, parent_bound_params, segs, target_param_qty):
        head = segs[0]
        if head.startswith("$"):
            bp = parent_bound_params[head[1:]]
            if len(segs) == 1:
                if bp["passing_mode"] == "按值":
                    return copy.deepcopy(bp["snapshot"])
                # 按引用列表参数转按值列表参数
                items_snap = []
                for iid in bp["item_ids"]:
                    ult_row, landed = self._chase_ref_to_ultimate_row(
                        self._find_any_instance(iid), require_active=True
                    )
                    if ult_row["node_kind"] == "COMPOSITE":
                        items_snap.append(OrderedDict([("instance_id", ult_row["ident"])]))
                    else:
                        items_snap.append(landed["value"])
                return OrderedDict([("kind", "value"), ("items", items_snap)])

            vd = bp["val_data"]
            if vd["vkind"] == "empty":
                return (
                    OrderedDict([("kind", "value"), ("items", [])])
                    if target_param_qty == "列表"
                    else OrderedDict([("kind", "value"), ("empty", True)])
                )
            if vd["vkind"] == "inst_comp":
                return self._walk_inst_path_for_value_snap(
                    self._find_composite_instance(vd["instance_id"]), segs[1:], target_param_qty
                )
            return self._walk_inline_path_for_value_snap(vd, segs[1:], target_param_qty)

        return self._walk_inst_path_for_value_snap(inst, segs, target_param_qty)

    def _walk_inst_path_for_value_snap(self, cur_inst, segs, target_param_qty):
        cur = cur_inst
        for idx, seg in enumerate(segs):
            f_rec = cur["fields"][seg]
            is_last = (idx == len(segs) - 1)
            if not is_last:
                er = f_rec.get("result")
                if er is None:
                    return (
                        OrderedDict([("kind", "value"), ("items", [])])
                        if target_param_qty == "列表"
                        else OrderedDict([("kind", "value"), ("empty", True)])
                    )
                if er["value_kind"] in ("下层实例", "定义数据"):
                    cur = self._find_composite_instance(er["child_instance_id"])
                else:
                    cur, _ = self._chase_ref_to_ultimate_row(
                        self._find_any_instance(er["ref_target_id"]), require_active=True
                    )
                continue

            if f_rec["quantity"] == "列表":
                items_out = []
                for it in f_rec["items"]:
                    vk = it["value_kind"]
                    if vk == "字面量":
                        items_out.append(it["value"])
                    elif vk == "下层实例":
                        items_out.append(OrderedDict([("instance_id", it["child_instance_id"])]))
                    else:
                        ult_row, landed = self._chase_ref_to_ultimate_row(
                            self._find_any_instance(it["ref_target_id"]), require_active=True
                        )
                        if ult_row["node_kind"] == "COMPOSITE":
                            items_out.append(OrderedDict([("instance_id", ult_row["ident"])]))
                        else:
                            items_out.append(landed["value"])
                return OrderedDict([("kind", "value"), ("items", items_out)])

            er = f_rec.get("result")
            if er is None:
                return (
                    OrderedDict([("kind", "value"), ("items", [])])
                    if target_param_qty == "列表"
                    else OrderedDict([("kind", "value"), ("empty", True)])
                )
            vk = er["value_kind"]
            if vk == "字面量":
                return OrderedDict([("kind", "value"), ("value", er["value"])])
            if vk in ("下层实例", "定义数据"):
                return OrderedDict([("kind", "value"), ("instance_id", er["child_instance_id"])])
            ult_row, landed = self._chase_ref_to_ultimate_row(
                self._find_any_instance(er["ref_target_id"]), require_active=True
            )
            if ult_row["node_kind"] == "COMPOSITE":
                return OrderedDict([("kind", "value"), ("instance_id", ult_row["ident"])])
            return OrderedDict([("kind", "value"), ("value", landed["value"])])
        raise AssertionError("segs 不能为空")

    def _walk_inline_path_for_value_snap(self, inline_cb, segs, target_param_qty):
        cur_cb = inline_cb
        for idx, seg in enumerate(segs):
            fv = cur_cb["fields"][seg]
            is_last = (idx == len(segs) - 1)
            if not is_last:
                if fv["vkind"] == "empty":
                    return (
                        OrderedDict([("kind", "value"), ("items", [])])
                        if target_param_qty == "列表"
                        else OrderedDict([("kind", "value"), ("empty", True)])
                    )
                if fv["vkind"] == "inst_comp":
                    return self._walk_inst_path_for_value_snap(
                        self._find_composite_instance(fv["instance_id"]), segs[idx + 1:], target_param_qty
                    )
                if fv["vkind"] == "ref_single":
                    ult, _ = self._chase_ref_to_ultimate_row(
                        self._find_any_instance(fv["ref_target_id"]), require_active=True
                    )
                    return self._walk_inst_path_for_value_snap(ult, segs[idx + 1:], target_param_qty)
                cur_cb = fv
                continue

            vk = fv["vkind"]
            if vk == "empty":
                return (
                    OrderedDict([("kind", "value"), ("items", [])])
                    if target_param_qty == "列表"
                    else OrderedDict([("kind", "value"), ("empty", True)])
                )
            if vk == "literal":
                return OrderedDict([("kind", "value"), ("value", fv["value"])])
            if vk == "val_list":
                return OrderedDict([("kind", "value"), ("items", list(fv["items"]))])
            if vk == "comp_list":
                return OrderedDict([
                    ("kind", "value"),
                    ("items", [self._comp_bound_to_param_subsnapshot(x) for x in fv["items"]]),
                ])
            if vk == "ref_list":
                items_out = []
                for rid in fv["item_ids"]:
                    ult_row, landed = self._chase_ref_to_ultimate_row(
                        self._find_any_instance(rid), require_active=True
                    )
                    if ult_row["node_kind"] == "COMPOSITE":
                        items_out.append(OrderedDict([("instance_id", ult_row["ident"])]))
                    else:
                        items_out.append(landed["value"])
                return OrderedDict([("kind", "value"), ("items", items_out)])
            if vk == "ref_single":
                ult_row, landed = self._chase_ref_to_ultimate_row(
                    self._find_any_instance(fv["ref_target_id"]), require_active=True
                )
                if ult_row["node_kind"] == "COMPOSITE":
                    return OrderedDict([("kind", "value"), ("instance_id", ult_row["ident"])])
                return OrderedDict([("kind", "value"), ("value", landed["value"])])
            sub_snap = self._comp_bound_to_param_subsnapshot(fv)
            out = OrderedDict([("kind", "value")])
            for sk, sv in sub_snap.items():
                out[sk] = sv
            return out
        raise AssertionError("segs 不能为空")

    def derive_bound_params_along_ancestors(self, target_inst, plan, root_params_raw):
        """从 target_inst 所在活跃树的根实例绑定 root_params_raw，并沿活跃祖先链向下逐级推导各层 bound_params。
        返回 {inst_ident: bound_params} 映射。
        """
        chain = []
        cur = target_inst
        while cur is not None:
            chain.append(cur)
            pid = cur["parent_instance_id"]
            cur = self._find_composite_instance(pid) if pid is not None else None
        chain.reverse()
        root_inst = chain[0]
        tp_map = self._type_plan_map(plan)
        root_entry = self._get_composite_type_entry(root_inst["type"])
        root_tp = tp_map[root_inst["type"]]
        params_by_inst = {
            root_inst["ident"]: self.validate_and_bind_params_layer3(
                root_inst["execution_id"], root_entry, root_tp, root_params_raw
            )
        }

        for idx in range(len(chain) - 1):
            p_inst = chain[idx]
            c_inst = chain[idx + 1]
            p_entry = self._get_composite_type_entry(p_inst["type"])
            pf_def = next(f for f in p_entry["fields"] if f["identifier"] == c_inst["parent_field"])
            c_tp = tp_map[c_inst["type"]]
            c_bound, _ = self.compute_child_arguments(
                p_inst, p_entry, params_by_inst[p_inst["ident"]], pf_def, c_tp
            )
            params_by_inst[c_inst["ident"]] = c_bound
        return params_by_inst

    # =====================================================================
    # 按需构造 4.3 EvalEnvironment bindings 与表达式/自然语言校验求值
    # =====================================================================

    def _collect_plan_finalized_entries(self, plan):
        static_keys = {(st["identifier"], st["version"]) for st in plan["static_types"]}
        return [copy.deepcopy(e) for e in self.finalized if (e["identifier"], e["version"]) in static_keys]

    def _inst_to_eval_comp_binding(self, inst, is_top=False, optional=False, item_id=None):
        """将已满足 is_composite_subtree_data_ready 的 COMPOSITE 实例递归转换为 4.3 _EvalEnv 复合绑定节点。"""
        t_entry = self._get_composite_type_entry(inst["type"])
        fields_dict = OrderedDict()
        for f_def in t_entry["fields"]:
            fid = f_def["identifier"]
            fields_dict[fid] = self._field_to_eval_binding(inst, t_entry, f_def, is_top=False)
        out = OrderedDict([
            ("type", inst["type"]),
            ("fields", fields_dict),
        ])
        if is_top and optional:
            out["optional"] = True
        if item_id is not None:
            out["item_id"] = item_id
        return out

    def _ref_row_to_eval_ref_binding(self, ref_target_id, is_top=False, optional=False, item_id=None):
        target_row = self._find_any_instance(ref_target_id)
        t_parent = self._find_composite_instance(target_row["parent_instance_id"])
        tp_entry = self._get_composite_type_entry(t_parent["type"])
        tp_fdef = next(f for f in tp_entry["fields"] if f["identifier"] == target_row["parent_field"])
        landed = next(it for it in t_parent["fields"][target_row["parent_field"]]["items"] if it["item_id"] == ref_target_id)

        if landed["value_kind"] == "字面量":
            tgt_node = OrderedDict([
                ("type", tp_fdef["type"]),
                ("value", landed["value"]),
                ("item_id", ref_target_id),
            ])
        elif landed["value_kind"] == "下层实例":
            c_inst = self._find_composite_instance(landed["child_instance_id"])
            tgt_node = self._inst_to_eval_comp_binding(c_inst, is_top=False, item_id=ref_target_id)
        else:
            tgt_node = self._ref_row_to_eval_ref_binding(
                landed["ref_target_id"], is_top=False, item_id=ref_target_id
            )

        out = OrderedDict([
            ("kind", "ref"),
            ("target_id", ref_target_id),
            ("target", tgt_node),
        ])
        if is_top and optional:
            out["optional"] = True
        if item_id is not None:
            out["item_id"] = item_id
        return out

    def _resolve_ref_ultimate_elem_type(self, owner_entry, field_def, bound_params=None):
        rt = field_def["ref_target"]
        if rt.startswith("$"):
            p_def = next(p for p in owner_entry.get("params", ()) if p["identifier"] == rt[1:])
            return p_def["type"]
        prev_f = next(f for f in owner_entry["fields"] if f["identifier"] == rt)
        if "ref_target" in prev_f:
            return self._resolve_ref_ultimate_elem_type(owner_entry, prev_f, bound_params)
        return prev_f["type"]

    def _field_to_eval_binding(self, inst, owner_entry, f_def, is_top=True, bound_params=None):
        fid = f_def["identifier"]
        fq = f_def["quantity"]
        f_rec = inst["fields"][fid]
        is_opt = (fq == "可选")

        if "ref_target" in f_def:
            tgt_ty = self._resolve_ref_ultimate_elem_type(owner_entry, f_def, bound_params)
            if fq == "列表":
                items = [
                    self._ref_row_to_eval_ref_binding(it["ref_target_id"], is_top=False, item_id=it["item_id"])
                    for it in f_rec["items"]
                ]
                return OrderedDict([
                    ("kind", "ref_list"),
                    ("target_type", tgt_ty),
                    ("items", items),
                ])
            er = f_rec.get("result")
            if er is None:
                out = OrderedDict([
                    ("kind", "ref"),
                    ("target_type", tgt_ty),
                    ("empty", True),
                ])
                if is_top:
                    out["optional"] = True
                return out
            return self._ref_row_to_eval_ref_binding(er["ref_target_id"], is_top=is_top, optional=is_opt)

        ft = f_def["type"]
        if fq == "列表":
            if ft in RL.SIX_VALUE_BUILTINS:
                items = [
                    OrderedDict([("type", ft), ("value", it["value"]), ("item_id", it["item_id"])])
                    for it in f_rec["items"]
                ]
            else:
                items = [
                    self._inst_to_eval_comp_binding(
                        self._find_composite_instance(it["child_instance_id"]),
                        is_top=False,
                        item_id=it["item_id"],
                    )
                    for it in f_rec["items"]
                ]
            return OrderedDict([("type", ft), ("items", items)])

        er = f_rec.get("result")
        if er is None:
            out = OrderedDict([("type", ft), ("empty", True)])
            if is_top:
                out["optional"] = True
            return out
        if ft in RL.SIX_VALUE_BUILTINS or ft == "def/core/type_ref":
            out = OrderedDict([("type", ft), ("value", er["value"])])
            if is_top and is_opt:
                out["optional"] = True
            return out
        c_inst = self._find_composite_instance(er["child_instance_id"])
        return self._inst_to_eval_comp_binding(c_inst, is_top=is_top, optional=is_opt)

    def _inline_comp_to_eval_binding(self, cb, is_top=False, optional=False):
        comp_entry = self._get_composite_type_entry(cb["type"])
        f_out = OrderedDict()
        for f_def in comp_entry["fields"]:
            fid = f_def["identifier"]
            fv = cb["fields"][fid]
            vk = fv["vkind"]
            if "ref_target" in f_def:
                tgt_ty = self._resolve_ref_ultimate_elem_type(comp_entry, f_def)
                if f_def["quantity"] == "列表":
                    f_out[fid] = OrderedDict([
                        ("kind", "ref_list"),
                        ("target_type", tgt_ty),
                        ("items", [self._ref_row_to_eval_ref_binding(rid, is_top=False) for rid in fv["item_ids"]]),
                    ])
                elif vk == "empty":
                    f_out[fid] = OrderedDict([("kind", "ref"), ("target_type", tgt_ty), ("empty", True)])
                else:
                    f_out[fid] = self._ref_row_to_eval_ref_binding(fv["ref_target_id"], is_top=False)
                continue

            ft = f_def["type"]
            if vk == "empty":
                f_out[fid] = OrderedDict([("type", ft), ("empty", True)])
            elif vk == "literal":
                f_out[fid] = OrderedDict([("type", ft), ("value", fv["value"])])
            elif vk == "inst_comp":
                f_out[fid] = self._inst_to_eval_comp_binding(
                    self._find_composite_instance(fv["instance_id"]), is_top=False
                )
            elif vk == "inline_comp":
                f_out[fid] = self._inline_comp_to_eval_binding(fv, is_top=False)
            elif vk == "val_list":
                f_out[fid] = OrderedDict([
                    ("type", ft),
                    ("items", [OrderedDict([("type", ft), ("value", v)]) for v in fv["items"]]),
                ])
            elif vk == "comp_list":
                items = [
                    (
                        self._inst_to_eval_comp_binding(
                            self._find_composite_instance(x["instance_id"]), is_top=False
                        )
                        if x["vkind"] == "inst_comp"
                        else self._inline_comp_to_eval_binding(x, is_top=False)
                    )
                    for x in fv["items"]
                ]
                f_out[fid] = OrderedDict([("type", ft), ("items", items)])
        out = OrderedDict([("type", cb["type"]), ("fields", f_out)])
        if is_top and optional:
            out["optional"] = True
        return out

    def _bound_param_to_eval_binding(self, bp):
        pty = bp["type"]
        pq = bp["quantity"]
        is_opt = (pq == "可选")
        if bp["passing_mode"] == "按引用":
            items = [
                self._ref_row_to_eval_ref_binding(iid, is_top=False)
                for iid in bp["item_ids"]
            ]
            return OrderedDict([
                ("kind", "ref_list"),
                ("target_type", pty),
                ("items", items),
            ])
        vd = bp["val_data"]
        vk = vd["vkind"]
        if vk == "empty":
            return OrderedDict([("type", pty), ("empty", True), ("optional", True)])
        if vk == "literal":
            out = OrderedDict([("type", pty), ("value", vd["value"])])
            if is_opt:
                out["optional"] = True
            return out
        if vk == "inst_comp":
            return self._inst_to_eval_comp_binding(
                self._find_composite_instance(vd["instance_id"]), is_top=True, optional=is_opt
            )
        if vk == "inline_comp":
            return self._inline_comp_to_eval_binding(vd, is_top=True, optional=is_opt)
        if vk == "val_list":
            return OrderedDict([
                ("type", pty),
                ("items", [OrderedDict([("type", pty), ("value", v)]) for v in vd["items"]]),
            ])
        if vk == "comp_list":
            items = [
                (
                    self._inst_to_eval_comp_binding(
                        self._find_composite_instance(x["instance_id"]), is_top=False
                    )
                    if x["vkind"] == "inst_comp"
                    else self._inline_comp_to_eval_binding(x, is_top=False)
                )
                for x in vd["items"]
            ]
            return OrderedDict([("type", pty), ("items", items)])
        raise AssertionError(f"未知的按值参数 vkind：{vk!r}")

    def evaluate_expression_on_demand(
        self,
        plan,
        inst,
        owner_entry,
        bound_params,
        expr_text,
        self_field_for_each=None,
        self_override_binding=None,
    ):
        """按需构造表达式实际引用的字段与 $参数 bindings 并调用 4.3 eval.expression，返回四值结果字符串。"""
        _, field_heads, param_heads = _extract_expr_referenced_heads(expr_text)
        f_def_map = {f["identifier"]: f for f in owner_entry["fields"]}
        bindings = OrderedDict()

        for fid in sorted(field_heads):
            if self_override_binding is not None and fid == self_override_binding[0]:
                bindings[fid] = self_override_binding[1]
            else:
                bindings[fid] = self._field_to_eval_binding(
                    inst, owner_entry, f_def_map[fid], is_top=True, bound_params=bound_params
                )
        for pid in sorted(param_heads):
            bindings[f"${pid}"] = self._bound_param_to_eval_binding(bound_params[pid])

        eval_inp = OrderedDict([
            ("expression", expr_text),
            ("types", self._collect_plan_finalized_entries(plan)),
        ])
        if self_field_for_each is not None:
            eval_inp["self_field"] = self_field_for_each
        if bindings:
            eval_inp["bindings"] = bindings

        res = EVAL.eval_expression(eval_inp)
        assert "ok" in res, f"按需表达式求值意外报错：{expr_text!r} -> {res}"
        return res["ok"]["result"]

    # =====================================================================
    # 问题记录创建、步骤追加、交出/自动解决与 previous_problem 投影
    # =====================================================================

    def _record_problem_internal(
        self,
        eid,
        kind,
        position,
        found_at,
        judgment,
        candidate_sources=None,
        cause_problem_id=None,
    ):
        body = OrderedDict([
            ("execution_id", eid),
            ("kind", kind),
            ("position", position),
            ("found_at", found_at),
            ("judgment", judgment),
        ])
        if candidate_sources:
            body["candidate_sources"] = list(candidate_sources)
        if cause_problem_id is not None:
            body["cause_problem_id"] = cause_problem_id
        res = self.record(body)
        if "error" in res:
            raise M.Bad(res["error"])
        return res["ok"]["problem"]

    def _append_step_internal(self, eid, problem_id, action, result_text):
        res = self.append_step({
            "execution_id": eid,
            "problem_id": problem_id,
            "action": action,
            "result": result_text,
        })
        if "error" in res:
            raise M.Bad(res["error"])
        return res["ok"]["problem"]

    def _resolve_problem_internal(self, eid, problem_id, action, involved_fields=None):
        body = OrderedDict([
            ("execution_id", eid),
            ("problem_id", problem_id),
            ("action", action),
        ])
        if involved_fields is not None:
            body["involved_fields"] = list(involved_fields)
        res = self.resolve(body)
        if "error" in res:
            raise M.Bad(res["error"])
        return res["ok"]["problem"]

    @staticmethod
    def project_previous_problem(prob_snap, include_candidate_sources=False):
        """将 ProblemSnapshot 按确定性规则投影为 AI 调用输入的 previous_problem 对象。"""
        fa = prob_snap["found_at"]
        fa_str = fa["position"] if fa["kind"] == "校验" else fa["name"]
        jg = prob_snap["judgment"]
        if jg["kind"] == "判断":
            rsn_str = jg["reason"]
        else:
            rsn_str = f"表达式 {jg['expression']} 计算结果为：{jg['result']}"

        out = OrderedDict([
            ("kind", prob_snap["kind"]),
            ("position", prob_snap["position"]),
        ])
        if include_candidate_sources and "candidate_sources" in prob_snap:
            out["candidate_sources"] = list(prob_snap["candidate_sources"])
        out["found_at"] = fa_str
        out["reason"] = rsn_str
        return out

    def _hand_problem_directly(self, eid, prob_snap, step_action, step_result, involved_fields=None):
        pid = prob_snap["problem_id"]
        self._append_step_internal(eid, pid, step_action, step_result)
        return self._resolve_problem_internal(eid, pid, step_action, involved_fields=involved_fields)

    def _finalize_retry_failure_chain(
        self,
        eid,
        p1_id,
        retry_action,
        p2_snap,
        involved_fields,
    ):
        p2_id = p2_snap["problem_id"]
        self._append_step_internal(eid, p1_id, retry_action, f"自动重试未解决，引出问题 {p2_id}")
        if p2_snap["kind"] == "重复":
            self._append_step_internal(eid, p2_id, "交给设计", "自动重新列项1次后仍存在重复，转交设计处理")
            self._resolve_problem_internal(eid, p2_id, "交给设计", involved_fields=involved_fields)
        else:
            self._append_step_internal(eid, p2_id, "交给用户", "自动处理1次后仍未解决，转交用户引导")
            self._resolve_problem_internal(eid, p2_id, "交给用户", involved_fields=involved_fields)

    # =====================================================================
    # 字段校验（单值、列表落地前、复合子实例完结落地后）统一判定引擎
    # =====================================================================

    def _build_prior_fields_for_extract(self, inst, type_entry, type_plan, current_fid):
        f_def_map = {f["identifier"]: f for f in type_entry["fields"]}
        priors = []
        for fid in type_plan["field_order"]:
            if fid == current_fid:
                break
            if is_field_value_ready(self, inst, fid):
                priors.append(OrderedDict([
                    ("name", f_def_map[fid]["name"]),
                    ("value", self.encode_instance_field_for_ai(inst, fid)),
                ]))
        return priors

    def _build_params_for_extract(self, type_entry, bound_params):
        out = []
        for p_def in type_entry.get("params", ()):
            pid = p_def["identifier"]
            bp = bound_params[pid]
            if is_param_value_ready(self, bp):
                out.append(OrderedDict([
                    ("name", p_def["name"]),
                    ("value", self.encode_bound_param_for_ai(bp)),
                ]))
        return out

    def _get_value_select_options(self, field_def):
        fid = field_def["identifier"]
        ft = field_def["type"]
        for c in field_def.get("field_checks", ()):
            if RL._is_belongs_to_set_expr(fid, c):
                node = S.expression(c["content"])["ok"]
                while isinstance(node, dict) and "group" in node:
                    node = node["group"]
                sv = node["right"]["value"]
                ek = sv["element_kind"]
                if ek == "text":
                    return [e["value"] for e in sv["elements"]]
                return [S.gen_literal(ek, e) for e in sv["elements"]]
        assert ft == "def/core/boolean"
        return ["是", "否"]

    def _get_ref_target_candidates(self, inst, type_entry, field_def, bound_params):
        """获取引用字段目标列表当前已落地项列表 [(item_ident, label_str), ...]（按 1..m 顺序）。"""
        rt = field_def["ref_target"]
        if rt.startswith("$"):
            bp = bound_params[rt[1:]]
            item_ids = bp["item_ids"]
        else:
            item_ids = [it["item_id"] for it in inst["fields"][rt]["items"]]
        out = []
        for iid in item_ids:
            out.append((iid, self._encode_ref_target_top_value(iid)))
        return out

    def _make_deferred_entry(self, check_plan):
        return OrderedDict([
            ("at", check_plan["at"]),
            ("scope", check_plan["scope"]),
            ("form", check_plan["form"]),
            ("reason", "依赖字段尚未确认完结"),
        ])

    def _check_single_value_or_ref_field_checks(
        self,
        plan,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        cand_kind,      # "literal" | "ref"
        cand_val,       # literal_str | ref_target_id
        cand_quote,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        nl_locate_scope=None,
    ):
        """按声明顺序 1..m 判定单值值/引用字段的 field_checks。
        返回 ("ok", deferred_checks) 或 ("fail", fail_info)。
        """
        fid = field_def["identifier"]
        f_checks_def = field_def.get("field_checks", ())
        f_checks_plan = [c for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
        assert len(f_checks_def) == len(f_checks_plan)

        cand_comp_inst = None
        cand_ready = True
        if cand_kind == "ref":
            ult_row, landed = self._chase_ref_to_ultimate_row(
                self._find_any_instance(cand_val), require_active=True
            )
            if ult_row is None or landed is None or landed["status"] != "已确认":
                cand_ready = False
            elif ult_row["node_kind"] == "COMPOSITE":
                cand_comp_inst = ult_row
                cand_ready = is_composite_subtree_data_ready(self, ult_row)

        deferred = []
        for c_def, c_plan in zip(f_checks_def, f_checks_plan):
            if c_plan["form"] == "表达式":
                _, f_heads, p_heads = _extract_expr_referenced_heads(c_def["content"])
                ext_ready = all(
                    is_field_value_ready(self, inst, ufid)
                    for ufid in c_plan["used_fields"]
                    if ufid != fid
                ) and all(
                    is_param_value_ready(self, bound_params[pid])
                    for pid in p_heads
                )
                self_ready = True if (fid not in f_heads) else cand_ready
                if not (ext_ready and self_ready):
                    deferred.append(self._make_deferred_entry(c_plan))
                    continue

                is_opt = (field_def["quantity"] == "可选")
                if cand_kind == "literal":
                    self_bind = OrderedDict([("type", field_def["type"]), ("value", cand_val)])
                    if is_opt:
                        self_bind["optional"] = True
                else:
                    self_bind = self._ref_row_to_eval_ref_binding(cand_val, is_top=True, optional=is_opt)

                eval_res = self.evaluate_expression_on_demand(
                    plan,
                    inst,
                    type_entry,
                    bound_params,
                    c_def["content"],
                    self_override_binding=(fid, self_bind),
                )
                if eval_res != "成立":
                    return "fail", {
                        "found_at": OrderedDict([("kind", "校验"), ("position", c_plan["at"])]),
                        "judgment": OrderedDict([
                            ("kind", "系统计算"),
                            ("expression", c_def["content"]),
                            ("result", eval_res),
                        ]),
                        "no_retry_rel_time": (eval_res == "不清楚"),
                    }
            else:
                brace_paths = _extract_nl_brace_paths(c_def["content"])
                if not cand_ready:
                    deferred.append(self._make_deferred_entry(c_plan))
                    continue
                ext_ready = True
                for _, segs in brace_paths:
                    h = segs[0]
                    if h == fid:
                        continue
                    if h.startswith("$"):
                        if not is_param_value_ready(self, bound_params[h[1:]]):
                            ext_ready = False
                            break
                    else:
                        if not is_field_value_ready(self, inst, h):
                            ext_ready = False
                            break
                if not ext_ready:
                    deferred.append(self._make_deferred_entry(c_plan))
                    continue

                cur_encoded = (
                    cand_val if cand_kind == "literal" else self._encode_ref_target_top_value(cand_val)
                )
                self_ov = {
                    "field": fid,
                    "mode": "ready_single",
                    "value": cur_encoded,
                    "comp_inst": cand_comp_inst,
                }
                nl_bindings = []
                for raw_ref, segs in brace_paths:
                    dname, enc_v = self._resolve_path_display_and_encoded_value(
                        inst, type_entry, bound_params, segs, self_override=self_ov
                    )
                    nl_bindings.append(OrderedDict([
                        ("ref", raw_ref),
                        ("name", dname),
                        ("value", enc_v),
                    ]))
                fld_meta = OrderedDict([("name", field_def["name"])])
                if "description" in field_def:
                    fld_meta["description"] = field_def["description"]
                nl_inp = OrderedDict([
                    ("field", fld_meta),
                    ("scope", "本身"),
                    ("check_text", c_def["content"]),
                    ("current", OrderedDict([("value", cur_encoded), ("quote", cand_quote)])),
                    ("bindings", nl_bindings),
                ])
                eff_nl_scope = (
                    self._instance_material_positions(inst)
                    if nl_locate_scope is None
                    else list(nl_locate_scope)
                )
                nl_out, loc_info, _ = self._invoke_unit_ai(
                    inst,
                    "字段校验（自然语言）",
                    fid,
                    nl_inp,
                    eff_nl_scope,
                    model_instance,
                    prompt_version,
                    provider_info,
                    script_slots,
                )
                if nl_out["conclusion"] == "否":
                    jg = OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "否"),
                    ])
                    if loc_info["evidence_positions"]:
                        jg["evidence"] = list(loc_info["evidence_positions"])
                    jg["reason"] = nl_out["reason"]
                    return "fail", {
                        "found_at": OrderedDict([("kind", "校验"), ("position", c_plan["at"])]),
                        "judgment": jg,
                        "no_retry_rel_time": False,
                    }

        return "ok", deferred

    def _check_pre_child_composite_nl_field_checks(
        self,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        quote_items,  # [{"is_multi": bool, "quotes": [str, ...], "positions": [pos, ...]}, ...]
        is_list,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """判定复合字段在进入子实例前（尚未落入 run_instance）可立即判定的自然语言 field_checks。
        表达式 field_checks 及引用 {本字段.子字段} 或外部未就绪绑定的自然语言 field_checks 在落地前跳过，记录在 pre_skipped_ats 中留待落地完结后判定。
        返回 ("ok", executed_pre_nl_ats) 或 ("fail", fail_info)。
        """
        fid = field_def["identifier"]
        f_checks_def = field_def.get("field_checks", ())
        f_checks_plan = [c for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
        executed_ats = set()

        for c_def, c_plan in zip(f_checks_def, f_checks_plan):
            if c_plan["form"] == "表达式":
                continue
            cscope = c_plan["scope"]
            if is_list and len(quote_items) == 0 and cscope == "每项":
                executed_ats.add(c_plan["at"])
                continue

            brace_paths = _extract_nl_brace_paths(c_def["content"])
            uses_self_subfield = any(segs[0] == fid and len(segs) >= 2 for _, segs in brace_paths)
            if uses_self_subfield:
                continue

            ext_ready = True
            for _, segs in brace_paths:
                h = segs[0]
                if h == fid:
                    continue
                if h.startswith("$"):
                    if not is_param_value_ready(self, bound_params[h[1:]]):
                        ext_ready = False
                        break
                else:
                    if not is_field_value_ready(self, inst, h):
                        ext_ready = False
                        break
            if not ext_ready:
                continue

            fld_meta = OrderedDict([("name", field_def["name"])])
            if "description" in field_def:
                fld_meta["description"] = field_def["description"]

            if cscope in ("本身", "每项"):
                for qi in quote_items:
                    joined_qt = "\n".join(qi["quotes"])
                    cur_obj = (
                        OrderedDict([("quotes", list(qi["quotes"]))])
                        if qi["is_multi"]
                        else OrderedDict([("quote", qi["quotes"][0])])
                    )
                    self_ov = {"field": fid, "mode": "pre_comp", "value": joined_qt, "comp_inst": None}
                    nl_bindings = []
                    for raw_ref, segs in brace_paths:
                        dname, enc_v = self._resolve_path_display_and_encoded_value(
                            inst, type_entry, bound_params, segs, self_override=self_ov
                        )
                        nl_bindings.append(OrderedDict([("ref", raw_ref), ("name", dname), ("value", enc_v)]))
                    nl_inp = OrderedDict([
                        ("field", fld_meta),
                        ("scope", cscope),
                        ("check_text", c_def["content"]),
                        ("current", cur_obj),
                        ("bindings", nl_bindings),
                    ])
                    nl_out, loc_info, _ = self._invoke_unit_ai(
                        inst,
                        "字段校验（自然语言）",
                        fid,
                        nl_inp,
                        self._instance_material_positions(inst),
                        model_instance,
                        prompt_version,
                        provider_info,
                        script_slots,
                    )
                    if nl_out["conclusion"] == "否":
                        jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
                        if loc_info["evidence_positions"]:
                            jg["evidence"] = list(loc_info["evidence_positions"])
                        jg["reason"] = nl_out["reason"]
                        return "fail", {
                            "found_at": OrderedDict([("kind", "校验"), ("position", c_plan["at"])]),
                            "judgment": jg,
                        }
            else:
                # 整体
                all_joined_quotes = ["\n".join(qi["quotes"]) for qi in quote_items]
                cur_items = [
                    (
                        OrderedDict([("quotes", list(qi["quotes"]))])
                        if qi["is_multi"]
                        else OrderedDict([("quote", qi["quotes"][0])])
                    )
                    for qi in quote_items
                ]
                self_ov = {"field": fid, "mode": "pre_comp", "value": all_joined_quotes, "comp_inst": None}
                nl_bindings = []
                for raw_ref, segs in brace_paths:
                    dname, enc_v = self._resolve_path_display_and_encoded_value(
                        inst, type_entry, bound_params, segs, self_override=self_ov
                    )
                    nl_bindings.append(OrderedDict([("ref", raw_ref), ("name", dname), ("value", enc_v)]))
                nl_inp = OrderedDict([
                    ("field", fld_meta),
                    ("scope", "整体"),
                    ("check_text", c_def["content"]),
                    ("current", OrderedDict([("items", cur_items)])),
                    ("bindings", nl_bindings),
                ])
                nl_out, loc_info, _ = self._invoke_unit_ai(
                    inst,
                    "字段校验（自然语言）",
                    fid,
                    nl_inp,
                    self._instance_material_positions(inst),
                    model_instance,
                    prompt_version,
                    provider_info,
                    script_slots,
                )
                if nl_out["conclusion"] == "否":
                    jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
                    if loc_info["evidence_positions"]:
                        jg["evidence"] = list(loc_info["evidence_positions"])
                    jg["reason"] = nl_out["reason"]
                    return "fail", {
                        "found_at": OrderedDict([("kind", "校验"), ("position", c_plan["at"])]),
                        "judgment": jg,
                    }

            executed_ats.add(c_plan["at"])

        return "ok", executed_ats

    def evaluate_post_landed_field_checks(
        self,
        plan,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        skip_check_ats,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        only_check_ats=None,
    ):
        """对已确认落地的字段（含单值复合、静态复合列表，以及复核期的已确认值/引用/列表字段）按 1..m 判定尚未执行或需复核的 field_checks。
        返回 ("ok", deferred_checks, newly_executed_ats) 或 ("fail", fail_info, newly_executed_ats)。
        """
        fid = field_def["identifier"]
        fq = field_def["quantity"]
        f_rec = inst["fields"][fid]
        f_checks_def = field_def.get("field_checks", ())
        f_checks_plan = [c for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]

        # 空可选单值跳过自身全部字段校验
        if fq == "可选" and f_rec["status"] == "已确认" and f_rec.get("result") is None:
            return "ok", [], {c["at"] for c in f_checks_plan}

        self_ready = is_field_value_ready(self, inst, fid)
        deferred = []
        newly_executed = set()
        eid = inst["execution_id"]

        for c_def, c_plan in zip(f_checks_def, f_checks_plan):
            at = c_plan["at"]
            if at in skip_check_ats:
                continue
            if only_check_ats is not None and at not in only_check_ats:
                continue
            cscope = c_plan["scope"]
            if fq == "列表" and f_rec["status"] == "已确认" and len(f_rec["items"]) == 0 and cscope == "每项":
                newly_executed.add(at)
                continue

            if c_plan["form"] == "表达式":
                _, _, p_heads = _extract_expr_referenced_heads(c_def["content"])
                ext_ready = all(
                    is_field_value_ready(self, inst, ufid)
                    for ufid in c_plan["used_fields"]
                    if ufid != fid
                ) and all(
                    is_param_value_ready(self, bound_params[pid])
                    for pid in p_heads
                )
                if not (self_ready and ext_ready):
                    deferred.append(self._make_deferred_entry(c_plan))
                    continue

                if fq == "列表" and cscope == "每项":
                    for it in f_rec["items"]:
                        item_bind = self._landed_list_item_to_top_eval_binding(field_def, type_entry, it)
                        eval_res = self.evaluate_expression_on_demand(
                            plan,
                            inst,
                            type_entry,
                            bound_params,
                            c_def["content"],
                            self_field_for_each=fid,
                            self_override_binding=(fid, item_bind),
                        )
                        if eval_res != "成立":
                            newly_executed.add(at)
                            return "fail", {
                                "at": at,
                                "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                                "judgment": OrderedDict([
                                    ("kind", "系统计算"),
                                    ("expression", c_def["content"]),
                                    ("result", eval_res),
                                ]),
                                "no_retry_rel_time": (eval_res == "不清楚"),
                            }, newly_executed
                else:
                    eval_res = self.evaluate_expression_on_demand(
                        plan, inst, type_entry, bound_params, c_def["content"]
                    )
                    if eval_res != "成立":
                        newly_executed.add(at)
                        return "fail", {
                            "at": at,
                            "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                            "judgment": OrderedDict([
                                ("kind", "系统计算"),
                                ("expression", c_def["content"]),
                                ("result", eval_res),
                            ]),
                            "no_retry_rel_time": (eval_res == "不清楚"),
                        }, newly_executed
                newly_executed.add(at)
            else:
                brace_paths = _extract_nl_brace_paths(c_def["content"])
                ext_ready = all(
                    (
                        is_param_value_ready(self, bound_params[segs[0][1:]])
                        if segs[0].startswith("$")
                        else is_field_value_ready(self, inst, segs[0])
                    )
                    for _, segs in brace_paths
                    if segs[0] != fid
                )
                if not (self_ready and ext_ready):
                    deferred.append(self._make_deferred_entry(c_plan))
                    continue

                fld_meta = OrderedDict([("name", field_def["name"])])
                if "description" in field_def:
                    fld_meta["description"] = field_def["description"]

                if fq != "列表":
                    er = f_rec["result"]
                    qt = self._slice_material_text(eid, er["source"]["materials"][0])
                    cur_val = self.encode_instance_field_for_ai(inst, fid)
                    comp_inst = self._resolve_er_target_comp_inst(er)
                    self_ov = {"field": fid, "mode": "ready_single", "value": cur_val, "comp_inst": comp_inst}
                    nl_bindings = [
                        OrderedDict([
                            ("ref", raw_ref),
                            ("name", self._resolve_path_display_and_encoded_value(
                                inst, type_entry, bound_params, segs, self_override=self_ov
                            )[0]),
                            ("value", self._resolve_path_display_and_encoded_value(
                                inst, type_entry, bound_params, segs, self_override=self_ov
                            )[1]),
                        ])
                        for raw_ref, segs in brace_paths
                    ]
                    nl_inp = OrderedDict([
                        ("field", fld_meta),
                        ("scope", "本身"),
                        ("check_text", c_def["content"]),
                        ("current", OrderedDict([("value", cur_val), ("quote", qt)])),
                        ("bindings", nl_bindings),
                    ])
                    nl_out, loc_info, _ = self._invoke_unit_ai(
                        inst, "字段校验（自然语言）", fid, nl_inp,
                        self._instance_material_positions(inst),
                        model_instance, prompt_version, provider_info, script_slots,
                    )
                    if nl_out["conclusion"] == "否":
                        newly_executed.add(at)
                        jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
                        if loc_info["evidence_positions"]:
                            jg["evidence"] = list(loc_info["evidence_positions"])
                        jg["reason"] = nl_out["reason"]
                        return "fail", {
                            "at": at,
                            "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                            "judgment": jg,
                            "no_retry_rel_time": False,
                        }, newly_executed
                elif cscope == "每项":
                    enc_list = self.encode_instance_field_for_ai(inst, fid)
                    for it, item_val in zip(f_rec["items"], enc_list):
                        qt = self._slice_material_text(eid, it["source"]["materials"][0])
                        comp_inst = self._resolve_er_target_comp_inst(it)
                        self_ov = {"field": fid, "mode": "ready_item", "value": item_val, "comp_inst": comp_inst}
                        nl_bindings = []
                        for raw_ref, segs in brace_paths:
                            dname, enc_v = self._resolve_path_display_and_encoded_value(
                                inst, type_entry, bound_params, segs, self_override=self_ov
                            )
                            nl_bindings.append(OrderedDict([("ref", raw_ref), ("name", dname), ("value", enc_v)]))
                        nl_inp = OrderedDict([
                            ("field", fld_meta),
                            ("scope", "每项"),
                            ("check_text", c_def["content"]),
                            ("current", OrderedDict([("value", item_val), ("quote", qt)])),
                            ("bindings", nl_bindings),
                        ])
                        nl_out, loc_info, _ = self._invoke_unit_ai(
                            inst, "字段校验（自然语言）", fid, nl_inp,
                            self._instance_material_positions(inst),
                            model_instance, prompt_version, provider_info, script_slots,
                        )
                        if nl_out["conclusion"] == "否":
                            newly_executed.add(at)
                            jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
                            if loc_info["evidence_positions"]:
                                jg["evidence"] = list(loc_info["evidence_positions"])
                            jg["reason"] = nl_out["reason"]
                            return "fail", {
                                "at": at,
                                "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                                "judgment": jg,
                                "no_retry_rel_time": False,
                            }, newly_executed
                else:
                    # 列表 "整体"
                    enc_list = self.encode_instance_field_for_ai(inst, fid)
                    cur_items = []
                    for it, item_val in zip(f_rec["items"], enc_list):
                        qt = self._slice_material_text(eid, it["source"]["materials"][0])
                        cur_items.append(OrderedDict([("value", item_val), ("quote", qt)]))
                    self_ov = {"field": fid, "mode": "ready_single", "value": enc_list, "comp_inst": None}
                    nl_bindings = []
                    for raw_ref, segs in brace_paths:
                        dname, enc_v = self._resolve_path_display_and_encoded_value(
                            inst, type_entry, bound_params, segs, self_override=self_ov
                        )
                        nl_bindings.append(OrderedDict([("ref", raw_ref), ("name", dname), ("value", enc_v)]))
                    nl_inp = OrderedDict([
                        ("field", fld_meta),
                        ("scope", "整体"),
                        ("check_text", c_def["content"]),
                        ("current", OrderedDict([("items", cur_items)])),
                        ("bindings", nl_bindings),
                    ])
                    nl_out, loc_info, _ = self._invoke_unit_ai(
                        inst, "字段校验（自然语言）", fid, nl_inp,
                        self._instance_material_positions(inst),
                        model_instance, prompt_version, provider_info, script_slots,
                    )
                    if nl_out["conclusion"] == "否":
                        newly_executed.add(at)
                        jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
                        if loc_info["evidence_positions"]:
                            jg["evidence"] = list(loc_info["evidence_positions"])
                        jg["reason"] = nl_out["reason"]
                        return "fail", {
                            "at": at,
                            "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                            "judgment": jg,
                            "no_retry_rel_time": False,
                        }, newly_executed
                newly_executed.add(at)

        return "ok", deferred, newly_executed

    def _resolve_er_target_comp_inst(self, er):
        vk = er["value_kind"]
        if vk in ("下层实例", "定义数据"):
            return self._find_composite_instance(er["child_instance_id"])
        if vk == "引用":
            ult_row, _ = self._chase_ref_to_ultimate_row(
                self._find_any_instance(er["ref_target_id"]), require_active=True
            )
            if ult_row is not None and ult_row["node_kind"] == "COMPOSITE":
                return ult_row
        return None

    def _landed_list_item_to_top_eval_binding(self, field_def, owner_entry, it):
        vk = it["value_kind"]
        if vk == "字面量":
            return OrderedDict([("type", field_def["type"]), ("value", it["value"])])
        if vk == "下层实例":
            return self._inst_to_eval_comp_binding(
                self._find_composite_instance(it["child_instance_id"]), is_top=True, optional=False
            )
        return self._ref_row_to_eval_ref_binding(it["ref_target_id"], is_top=True, optional=False)

    # =====================================================================
    # 5.2 单值内置值字段与 5.4 单值引用字段核心执行逻辑
    # =====================================================================

    def _run_single_value_or_ref_core(
        self,
        plan,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        field_plan,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        initial_prev_problem=None,
        allow_auto_retry=True,
        cause_problem_for_no_retry=None,
    ):
        """执行单值内置值字段（5.2）或单值引用字段（5.4）提取/选择、类型检查、字段校验与最多 1 次重试。
        返回 deferred_checks 列表。
        """
        eid = inst["execution_id"]
        fid = field_def["identifier"]
        fname = field_def["name"]
        fq = field_def["quantity"]
        is_ref = ("ref_target" in field_def)
        fill_mode = field_plan["fill_mode"]
        retry_action = "重新选择" if fill_mode == "选择" else "重新抽取"
        inst_pos = self._derive_instance_position(inst)
        field_pos = f"{inst_pos}/{fid}"

        # 单值引用特判：目标列表已确认但为 0 项空列表时，不调 "选择" AI
        ref_candidates = None
        if is_ref:
            ref_candidates = self._get_ref_target_candidates(inst, type_entry, field_def, bound_params)
            if len(ref_candidates) == 0:
                if fq == "可选":
                    res = self.put_field({"instance_id": inst["ident"], "field": fid, "status": "已确认"})
                    if "error" in res:
                        raise M.Bad(res["error"])
                    return []
                p_miss = self._record_problem_internal(
                    eid,
                    "缺失",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "未找到"),
                        ("reason", f"被引用目标列表为空，无法填写必填引用字段{fname}"),
                    ]),
                    cause_problem_id=(
                        cause_problem_for_no_retry["problem_id"] if cause_problem_for_no_retry else None
                    ),
                )
                if cause_problem_for_no_retry is not None:
                    self._finalize_retry_failure_chain(
                        eid, cause_problem_for_no_retry["problem_id"], retry_action, p_miss, [field_pos]
                    )
                else:
                    self._hand_problem_directly(
                        eid, p_miss, "交给用户", "本实例素材未找到内容，转交用户引导补充", [field_pos]
                    )
                return []

        prev_prob_snap = initial_prev_problem
        p1_for_retry = None

        for attempt in range(2):
            is_retry_round = (attempt == 1)
            mat_positions = self._instance_material_positions(inst)
            mat_texts = self._instance_material_texts(inst)

            if fill_mode == "选择":
                if is_ref:
                    opts = [
                        OrderedDict([("key", str(idx)), ("label", lbl)])
                        for idx, (_, lbl) in enumerate(ref_candidates, 1)
                    ]
                else:
                    opts = self._get_value_select_options(field_def)
                ai_inp = OrderedDict([
                    ("materials", mat_texts),
                    ("field", OrderedDict([
                        ("name", fname),
                        ("description", field_def["description"]),
                    ])),
                    ("options", opts),
                ])
                if prev_prob_snap is not None:
                    ai_inp["previous_problem"] = self.project_previous_problem(prev_prob_snap)
                ai_out, loc_info, _ = self._invoke_unit_ai(
                    inst, "选择", fid, ai_inp, mat_positions,
                    model_instance, prompt_version, provider_info, script_slots,
                )
            else:
                ai_inp = OrderedDict([
                    ("materials", mat_texts),
                    ("field", OrderedDict([
                        ("name", fname),
                        ("description", field_def["description"]),
                        ("type", OrderedDict([("base", field_def["type"])])),
                    ])),
                    ("params", self._build_params_for_extract(type_entry, bound_params)),
                    ("prior_fields", self._build_prior_fields_for_extract(inst, type_entry, type_plan, fid)),
                ])
                if prev_prob_snap is not None:
                    ai_inp["previous_problem"] = self.project_previous_problem(prev_prob_snap)
                ai_out, loc_info, _ = self._invoke_unit_ai(
                    inst, "抽取", fid, ai_inp, mat_positions,
                    model_instance, prompt_version, provider_info, script_slots,
                )

            if ai_out["found"] is False:
                if fq == "可选":
                    if p1_for_retry is not None:
                        self._append_step_internal(eid, p1_for_retry["problem_id"], retry_action, "自动重试通过")
                        self._resolve_problem_internal(eid, p1_for_retry["problem_id"], "自动解决")
                    put_res = self.put_field({"instance_id": inst["ident"], "field": fid, "status": "已确认"})
                    if "error" in put_res:
                        raise M.Bad(put_res["error"])
                    return []

                # 必填未找到 -> 缺失（不触发 5.2/5.4 重试；若处于第 2 轮重试后未找到，作为 p2 结案不再二次重试）
                cause_p = p1_for_retry if is_retry_round else cause_problem_for_no_retry
                p_miss = self._record_problem_internal(
                    eid,
                    "缺失",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "未找到"),
                        ("reason", f"本实例素材中未找到字段{fname}的内容"),
                    ]),
                    cause_problem_id=(cause_p["problem_id"] if cause_p is not None else None),
                )
                if cause_p is not None:
                    act_for_p1 = retry_action
                    self._finalize_retry_failure_chain(
                        eid, cause_p["problem_id"], act_for_p1, p_miss, [field_pos]
                    )
                else:
                    self._hand_problem_directly(
                        eid, p_miss, "交给用户", "本实例素材未找到内容，转交用户引导补充", [field_pos]
                    )
                return []

            located_pos = loc_info["pos"]
            quote_text = ai_out["quote"]

            if is_ref:
                sel_idx = int(ai_out["selected"])
                cand_kind = "ref"
                cand_val = ref_candidates[sel_idx - 1][0]
            elif fill_mode == "选择":
                cand_kind = "literal"
                cand_val = ai_out["selected"]
            else:
                cand_kind = "literal"
                cand_val = ai_out["value"]

            # 字面量类型检查
            type_ok = True
            if cand_kind == "literal":
                type_ok = INST._valid_builtin_literal_value(field_def["type"], cand_val, allow_quotes=False)

            fail_info = None
            deferred = []
            if not type_ok:
                fail_info = {
                    "found_at": OrderedDict([("kind", "核验"), ("name", "类型检查")]),
                    "judgment": OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "类型不符"),
                        ("evidence", [located_pos]),
                        ("reason", "提取内容不符合目标值类型的规范字面量写法"),
                    ]),
                    "no_retry_rel_time": False,
                }
            else:
                chk_st, chk_payload = self._check_single_value_or_ref_field_checks(
                    plan, inst, type_entry, type_plan, bound_params, field_def,
                    cand_kind, cand_val, quote_text,
                    model_instance, prompt_version, provider_info, script_slots,
                )
                if chk_st == "fail":
                    fail_info = chk_payload
                else:
                    deferred = chk_payload

            if fail_info is None:
                # 列宽核对并写入 run_field_value
                src_kind = self._normal_extract_source_kind(inst["execution_id"], [located_pos])
                if cand_kind == "literal":
                    er_body = OrderedDict([
                        ("value_kind", "字面量"),
                        ("value", cand_val),
                        ("source", OrderedDict([("kind", src_kind), ("materials", [located_pos])])),
                        ("status", "已确认"),
                    ])
                else:
                    er_body = OrderedDict([
                        ("value_kind", "引用"),
                        ("ref_target_id", cand_val),
                        ("source", OrderedDict([("kind", src_kind), ("materials", [located_pos])])),
                        ("status", "已确认"),
                    ])
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "result": er_body,
                })
                if "error" in put_res:
                    raise M.Bad(put_res["error"])
                if p1_for_retry is not None:
                    self._append_step_internal(eid, p1_for_retry["problem_id"], retry_action, "自动重试通过")
                    self._resolve_problem_internal(eid, p1_for_retry["problem_id"], "自动解决")
                return deferred

            # 本轮类型检查或字段校验不通过
            cause_p = p1_for_retry if is_retry_round else cause_problem_for_no_retry
            prob = self._record_problem_internal(
                eid,
                "不清楚",
                field_pos,
                fail_info["found_at"],
                fail_info["judgment"],
                cause_problem_id=(cause_p["problem_id"] if cause_p is not None else None),
            )

            if not allow_auto_retry:
                assert cause_problem_for_no_retry is not None
                self._finalize_retry_failure_chain(
                    eid, cause_problem_for_no_retry["problem_id"], retry_action, prob, [field_pos]
                )
                return []

            if not is_retry_round and fail_info["no_retry_rel_time"]:
                self._hand_problem_directly(
                    eid,
                    prob,
                    "交给用户",
                    "相对时间先后无法确定，不自动重试，直接请用户确认",
                    [field_pos],
                )
                return []

            if not is_retry_round:
                p1_for_retry = prob
                prev_prob_snap = prob
                continue

            self._finalize_retry_failure_chain(
                eid, p1_for_retry["problem_id"], retry_action, prob, [field_pos]
            )
            return []

        return []

    # =====================================================================
    # 5.3 单值静态复合字段核心执行逻辑
    # =====================================================================

    def _run_composite_field_core(
        self,
        plan,
        tp_map,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        enter_child,
        child_recurse_mode,  # "53_only" | "54_static" | "56_with_type_check" | "none"
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        initial_prev_problem=None,
    ):
        """执行单值静态复合字段（5.3）定位出处、前置自然语言校验、创建子实例、计算传参、可选递归及落地后校验。
        返回 (child_inst_or_None, child_args_or_None, child_bound_or_None, deferred_checks, executed_check_ats)。
        """
        eid = inst["execution_id"]
        fid = field_def["identifier"]
        fname = field_def["name"]
        fq = field_def["quantity"]
        target_type_name = field_def["type"]
        target_entry = self._get_composite_type_entry(target_type_name)
        target_tp = tp_map[target_type_name]
        inst_pos = self._derive_instance_position(inst)
        field_pos = f"{inst_pos}/{fid}"

        prev_prob_snap = initial_prev_problem
        p1_for_retry = None

        for attempt in range(2):
            is_retry_round = (attempt == 1)
            mat_positions = self._instance_material_positions(inst)
            mat_texts = self._instance_material_texts(inst)

            fld_meta = OrderedDict([("name", fname)])
            if "description" in field_def:
                fld_meta["description"] = field_def["description"]
            tt_meta = OrderedDict([("name", target_entry["name"])])
            if "description" in target_entry:
                tt_meta["description"] = target_entry["description"]
            tt_meta["sentence"] = target_entry["sentence"]

            ai_inp = OrderedDict([
                ("materials", mat_texts),
                ("field", fld_meta),
                ("target_type", tt_meta),
            ])
            if prev_prob_snap is not None:
                ai_inp["previous_problem"] = self.project_previous_problem(prev_prob_snap)

            ai_out, loc_info, _ = self._invoke_unit_ai(
                inst, "定位出处", fid, ai_inp, mat_positions,
                model_instance, prompt_version, provider_info, script_slots,
            )

            if ai_out["found"] is False:
                if fq == "可选":
                    if p1_for_retry is not None:
                        self._append_step_internal(eid, p1_for_retry["problem_id"], "重新定位出处", "自动重试通过")
                        self._resolve_problem_internal(eid, p1_for_retry["problem_id"], "自动解决")
                    put_res = self.put_field({"instance_id": inst["ident"], "field": fid, "status": "已确认"})
                    if "error" in put_res:
                        raise M.Bad(put_res["error"])
                    all_ats = {c["at"] for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid}
                    return None, None, None, [], all_ats

                p_miss = self._record_problem_internal(
                    eid,
                    "缺失",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "未找到"),
                        ("reason", f"本实例素材中未定位到复合字段{fname}的出处"),
                    ]),
                    cause_problem_id=(p1_for_retry["problem_id"] if is_retry_round else None),
                )
                if is_retry_round:
                    self._finalize_retry_failure_chain(
                        eid, p1_for_retry["problem_id"], "重新定位出处", p_miss, [field_pos]
                    )
                else:
                    self._hand_problem_directly(
                        eid, p_miss, "交给用户", "本实例素材未找到内容，转交用户引导补充", [field_pos]
                    )
                return None, None, None, [], set()

            located_positions = list(loc_info["positions"])
            if "quote" in ai_out:
                quote_item = {
                    "is_multi": False,
                    "quotes": [ai_out["quote"]],
                    "positions": located_positions,
                }
            else:
                quote_item = {
                    "is_multi": True,
                    "quotes": list(ai_out["quotes"]),
                    "positions": located_positions,
                }

            pre_st, pre_payload = self._check_pre_child_composite_nl_field_checks(
                inst, type_entry, type_plan, bound_params, field_def,
                [quote_item], is_list=False,
                model_instance=model_instance, prompt_version=prompt_version,
                provider_info=provider_info, script_slots=script_slots,
            )
            if pre_st == "fail":
                prob = self._record_problem_internal(
                    eid,
                    "不清楚",
                    field_pos,
                    pre_payload["found_at"],
                    pre_payload["judgment"],
                    cause_problem_id=(p1_for_retry["problem_id"] if is_retry_round else None),
                )
                if not is_retry_round:
                    p1_for_retry = prob
                    prev_prob_snap = prob
                    continue
                self._finalize_retry_failure_chain(
                    eid, p1_for_retry["problem_id"], "重新定位出处", prob, [field_pos]
                )
                return None, None, None, [], set()

            # 前置自然语言校验通过：若曾重试则结案 p1，创建子实例并落表绑定
            executed_pre_ats = pre_payload
            if p1_for_retry is not None:
                self._append_step_internal(eid, p1_for_retry["problem_id"], "重新定位出处", "自动重试通过")
                self._resolve_problem_internal(eid, p1_for_retry["problem_id"], "自动解决")

            cc_res = self.create_child({
                "parent_instance_id": inst["ident"],
                "field": fid,
                "type": target_type_name,
                "materials": located_positions,
            })
            if "error" in cc_res:
                raise M.Bad(cc_res["error"])
            child_id = cc_res["ok"]["instance"]["instance_id"]
            child_inst = self._find_composite_instance(child_id)

            child_src_kind = self._normal_extract_source_kind(inst["execution_id"], located_positions)
            put_res = self.put_field({
                "instance_id": inst["ident"],
                "field": fid,
                "status": "已确认",
                "result": OrderedDict([
                    ("value_kind", "下层实例"),
                    ("child_instance_id", child_id),
                    ("source", OrderedDict([("kind", child_src_kind), ("materials", located_positions)])),
                    ("status", "已确认"),
                ]),
            })
            if "error" in put_res:
                raise M.Bad(put_res["error"])

            child_bound, child_args_out = self.compute_child_arguments(
                inst, type_entry, bound_params, field_def, target_tp
            )

            if enter_child and child_recurse_mode != "none":
                self._advance_instance_by_mode(
                    plan, tp_map, child_inst, child_bound, child_recurse_mode,
                    model_instance, prompt_version, provider_info, script_slots,
                )

            # 子实例落表并可选推进后：判定单值复合字段自身的表达式与延后自然语言 field_checks
            post_st, deferred, post_exec_ats = self.evaluate_post_landed_field_checks(
                plan, inst, type_entry, type_plan, bound_params, field_def,
                skip_check_ats=executed_pre_ats,
                model_instance=model_instance, prompt_version=prompt_version,
                provider_info=provider_info, script_slots=script_slots,
            )
            all_exec_ats = executed_pre_ats | post_exec_ats
            if post_st == "fail":
                self._record_and_hand_post_landed_composite_check_failure(eid, field_pos, deferred)
                return child_inst, child_args_out, child_bound, [], all_exec_ats

            return child_inst, child_args_out, child_bound, deferred, all_exec_ats

        return None, None, None, [], set()

    def _record_and_hand_post_landed_composite_check_failure(self, eid, field_pos, fail_info):
        prob = self._record_problem_internal(
            eid,
            "不清楚",
            field_pos,
            fail_info["found_at"],
            fail_info["judgment"],
        )
        step_msg = (
            "相对时间先后无法确定，不自动重试，直接请用户确认"
            if fail_info["no_retry_rel_time"]
            else "子实例已落地后的复合字段校验未通过，不原地重试，转交用户引导"
        )
        self._hand_problem_directly(eid, prob, "交给用户", step_msg, [field_pos])

    # =====================================================================
    # 5.4 列表字段（值列表、引用列表、静态复合列表）四步流程核心执行逻辑
    # =====================================================================

    def _build_list_element_type_meta(self, type_entry, field_def, field_plan):
        vk = field_plan["value_kind"]
        if vk == "内置值类型":
            elem_ty = field_def["type"]
        elif vk == "静态复合类型":
            elem_ty = field_def["type"]
        else:
            elem_ty = self._resolve_ref_ultimate_elem_type(type_entry, field_def)

        if elem_ty in RL.SIX_VALUE_BUILTINS:
            builtin_pkg = RL._load_builtin_pkg()
            vt = next(v for v in builtin_pkg["value_types"] if v["identifier"] == elem_ty)
            out = OrderedDict([("name", vt["name"])])
            if "description" in vt:
                out["description"] = vt["description"]
            return elem_ty, out

        comp_entry = self._get_composite_type_entry(elem_ty)
        out = OrderedDict([("name", comp_entry["name"])])
        if "description" in comp_entry:
            out["description"] = comp_entry["description"]
        out["sentence"] = comp_entry["sentence"]
        return elem_ty, out

    def _check_pre_landed_value_or_ref_list_checks(
        self,
        plan,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        is_ref_list,
        cand_items,  # [{"val": lit_or_ref_id, "quote": str, "pos": str, "ready": bool, "comp_inst": row_or_None}, ...]
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """落地前第 ③ 步后半段：按声明顺序 1..m 依次判定值/引用列表字段可立即判定的每项与整体 field_checks。
        返回 ("ok", deferred_checks, executed_ats) 或 ("fail", fail_info, executed_ats)。
        """
        fid = field_def["identifier"]
        f_checks_def = field_def.get("field_checks", ())
        f_checks_plan = [c for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
        k = len(cand_items)
        deferred = []
        executed_ats = set()
        tgt_elem_ty = (
            self._resolve_ref_ultimate_elem_type(type_entry, field_def)
            if is_ref_list
            else field_def["type"]
        )

        for c_def, c_plan in zip(f_checks_def, f_checks_plan):
            at = c_plan["at"]
            cscope = c_plan["scope"]
            if k == 0 and cscope == "每项":
                executed_ats.add(at)
                continue

            if c_plan["form"] == "表达式":
                _, f_heads, p_heads = _extract_expr_referenced_heads(c_def["content"])
                ext_ready = all(
                    is_field_value_ready(self, inst, ufid)
                    for ufid in c_plan["used_fields"]
                    if ufid != fid
                ) and all(
                    is_param_value_ready(self, bound_params[pid])
                    for pid in p_heads
                )
                if not ext_ready:
                    deferred.append(self._make_deferred_entry(c_plan))
                    continue

                if cscope == "每项":
                    if (fid in f_heads) and any(not ci["ready"] for ci in cand_items):
                        deferred.append(self._make_deferred_entry(c_plan))
                        continue
                    for ci in cand_items:
                        if is_ref_list:
                            item_bind = self._ref_row_to_eval_ref_binding(ci["val"], is_top=True, optional=False)
                        else:
                            item_bind = OrderedDict([("type", tgt_elem_ty), ("value", ci["val"])])
                        eval_res = self.evaluate_expression_on_demand(
                            plan, inst, type_entry, bound_params, c_def["content"],
                            self_field_for_each=fid,
                            self_override_binding=(fid, item_bind),
                        )
                        if eval_res != "成立":
                            return "fail", {
                                "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                                "judgment": OrderedDict([
                                    ("kind", "系统计算"),
                                    ("expression", c_def["content"]),
                                    ("result", eval_res),
                                ]),
                                "no_retry_rel_time": (eval_res == "不清楚"),
                            }, executed_ats
                else:
                    # 整体
                    if (fid in f_heads) and any(not ci["ready"] for ci in cand_items):
                        deferred.append(self._make_deferred_entry(c_plan))
                        continue
                    if is_ref_list:
                        list_bind = OrderedDict([
                            ("kind", "ref_list"),
                            ("target_type", tgt_elem_ty),
                            ("items", [
                                self._ref_row_to_eval_ref_binding(ci["val"], is_top=False)
                                for ci in cand_items
                            ]),
                        ])
                    else:
                        list_bind = OrderedDict([
                            ("type", tgt_elem_ty),
                            ("items", [OrderedDict([("type", tgt_elem_ty), ("value", ci["val"])]) for ci in cand_items]),
                        ])
                    eval_res = self.evaluate_expression_on_demand(
                        plan, inst, type_entry, bound_params, c_def["content"],
                        self_override_binding=(fid, list_bind),
                    )
                    if eval_res != "成立":
                        return "fail", {
                            "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                            "judgment": OrderedDict([
                                ("kind", "系统计算"),
                                ("expression", c_def["content"]),
                                ("result", eval_res),
                            ]),
                            "no_retry_rel_time": (eval_res == "不清楚"),
                        }, executed_ats
                executed_ats.add(at)
            else:
                brace_paths = _extract_nl_brace_paths(c_def["content"])
                ext_ready = all(
                    (
                        is_param_value_ready(self, bound_params[segs[0][1:]])
                        if segs[0].startswith("$")
                        else is_field_value_ready(self, inst, segs[0])
                    )
                    for _, segs in brace_paths
                    if segs[0] != fid
                )
                if not ext_ready or any(not ci["ready"] for ci in cand_items):
                    deferred.append(self._make_deferred_entry(c_plan))
                    continue

                fld_meta = OrderedDict([("name", field_def["name"])])
                if "description" in field_def:
                    fld_meta["description"] = field_def["description"]

                if cscope == "每项":
                    for ci in cand_items:
                        enc_val = ci["val"] if not is_ref_list else self._encode_ref_target_top_value(ci["val"])
                        self_ov = {
                            "field": fid,
                            "mode": "ready_item",
                            "value": enc_val,
                            "comp_inst": ci["comp_inst"],
                        }
                        nl_bindings = []
                        for raw_ref, segs in brace_paths:
                            dname, enc_v = self._resolve_path_display_and_encoded_value(
                                inst, type_entry, bound_params, segs, self_override=self_ov
                            )
                            nl_bindings.append(OrderedDict([("ref", raw_ref), ("name", dname), ("value", enc_v)]))
                        nl_inp = OrderedDict([
                            ("field", fld_meta),
                            ("scope", "每项"),
                            ("check_text", c_def["content"]),
                            ("current", OrderedDict([("value", enc_val), ("quote", ci["quote"])])),
                            ("bindings", nl_bindings),
                        ])
                        nl_out, loc_info, _ = self._invoke_unit_ai(
                            inst, "字段校验（自然语言）", fid, nl_inp,
                            self._instance_material_positions(inst),
                            model_instance, prompt_version, provider_info, script_slots,
                        )
                        if nl_out["conclusion"] == "否":
                            jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
                            if loc_info["evidence_positions"]:
                                jg["evidence"] = list(loc_info["evidence_positions"])
                            jg["reason"] = nl_out["reason"]
                            return "fail", {
                                "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                                "judgment": jg,
                                "no_retry_rel_time": False,
                            }, executed_ats
                else:
                    all_enc = [
                        (ci["val"] if not is_ref_list else self._encode_ref_target_top_value(ci["val"]))
                        for ci in cand_items
                    ]
                    cur_items = [
                        OrderedDict([("value", ev), ("quote", ci["quote"])])
                        for ev, ci in zip(all_enc, cand_items)
                    ]
                    self_ov = {"field": fid, "mode": "ready_single", "value": all_enc, "comp_inst": None}
                    nl_bindings = []
                    for raw_ref, segs in brace_paths:
                        dname, enc_v = self._resolve_path_display_and_encoded_value(
                            inst, type_entry, bound_params, segs, self_override=self_ov
                        )
                        nl_bindings.append(OrderedDict([("ref", raw_ref), ("name", dname), ("value", enc_v)]))
                    nl_inp = OrderedDict([
                        ("field", fld_meta),
                        ("scope", "整体"),
                        ("check_text", c_def["content"]),
                        ("current", OrderedDict([("items", cur_items)])),
                        ("bindings", nl_bindings),
                    ])
                    nl_out, loc_info, _ = self._invoke_unit_ai(
                        inst, "字段校验（自然语言）", fid, nl_inp,
                        self._instance_material_positions(inst),
                        model_instance, prompt_version, provider_info, script_slots,
                    )
                    if nl_out["conclusion"] == "否":
                        jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
                        if loc_info["evidence_positions"]:
                            jg["evidence"] = list(loc_info["evidence_positions"])
                        jg["reason"] = nl_out["reason"]
                        return "fail", {
                            "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                            "judgment": jg,
                            "no_retry_rel_time": False,
                        }, executed_ats
                executed_ats.add(at)

        return "ok", deferred, executed_ats

    def _run_list_field_core(
        self,
        plan,
        tp_map,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        field_plan,
        enter_children,
        child_recurse_mode,  # "54_static" | "56_with_type_check" | "none"
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        initial_prev_problem=None,
    ):
        """执行 5.4 列表字段（内置值列表、引用列表、静态复合列表）四步流程、单轮最多 1 次重新列项、一次性落地与落地后校验。
        返回 (is_comp_list_landed, child_instances_list_or_None, child_bounds_map, deferred_checks, executed_check_ats)。
        """
        eid = inst["execution_id"]
        fid = field_def["identifier"]
        fname = field_def["name"]
        vk = field_plan["value_kind"]
        is_comp_list = (vk == "静态复合类型")
        is_ref_list = (vk == "引用")
        fill_mode = field_plan.get("fill_mode")
        list_spec = field_def["list_spec"]
        min_items = list_spec["min_items"]
        max_items = list_spec.get("max_items")
        inst_pos = self._derive_instance_position(inst)
        field_pos = f"{inst_pos}/{fid}"

        _, elem_meta = self._build_list_element_type_meta(type_entry, field_def, field_plan)
        ref_candidates = (
            self._get_ref_target_candidates(inst, type_entry, field_def, bound_params)
            if is_ref_list
            else None
        )

        prev_prob_snap = initial_prev_problem
        p1_for_retry = None

        for attempt in range(2):
            is_retry_round = (attempt == 1)
            mat_positions = self._instance_material_positions(inst)
            mat_texts = self._instance_material_texts(inst)

            fld_meta = OrderedDict([("name", fname)])
            if "description" in field_def:
                fld_meta["description"] = field_def["description"]

            # ① 列项
            list_inp = OrderedDict([
                ("materials", mat_texts),
                ("field", fld_meta),
                ("element_type", copy.deepcopy(elem_meta)),
            ])
            if prev_prob_snap is not None:
                list_inp["previous_problem"] = self.project_previous_problem(
                    prev_prob_snap, include_candidate_sources=True
                )
            list_out, list_loc, _ = self._invoke_unit_ai(
                inst, "列项", fid, list_inp, mat_positions,
                model_instance, prompt_version, provider_info, script_slots,
            )
            quote_items = []
            for it, pos_list in zip(list_out["items"], list_loc["item_position_lists"]):
                if "quote" in it:
                    quote_items.append({
                        "is_multi": False,
                        "quotes": [it["quote"]],
                        "positions": list(pos_list),
                    })
                else:
                    quote_items.append({
                        "is_multi": True,
                        "quotes": list(it["quotes"]),
                        "positions": list(pos_list),
                    })
            k = len(quote_items)
            cand_sources = [p for qi in quote_items for p in qi["positions"]] if k >= 1 else None

            # ② 列全核验（0 项照常核验；同时发现重复与未列全时优先按重复处理）与项数检查
            comp_inp = OrderedDict([
                ("materials", mat_texts),
                ("field", copy.deepcopy(fld_meta)),
                ("items", [
                    (
                        OrderedDict([("index", i), ("quotes", list(qi["quotes"]))])
                        if qi["is_multi"]
                        else OrderedDict([("index", i), ("quote", qi["quotes"][0])])
                    )
                    for i, qi in enumerate(quote_items, 1)
                ]),
            ])
            comp_out, comp_loc, _ = self._invoke_unit_ai(
                inst, "列全核验", fid, comp_inp, mat_positions,
                model_instance, prompt_version, provider_info, script_slots,
            )

            round_fail = None
            if comp_out["has_duplicate"] is True:
                dup_indices = sorted({idx for grp in comp_out["duplicate_groups"] for idx in grp})
                dup_ev = [p for idx in dup_indices for p in quote_items[idx - 1]["positions"]]
                round_fail = {
                    "kind": "重复",
                    "found_at": OrderedDict([("kind", "核验"), ("name", "列全核验")]),
                    "judgment": OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "存在重复项"),
                        ("evidence", dup_ev),
                        ("reason", comp_out["reason"]),
                    ]),
                    "no_retry_rel_time": False,
                }
            elif comp_out["complete"] is False:
                round_fail = {
                    "kind": "未列全",
                    "found_at": OrderedDict([("kind", "核验"), ("name", "列全核验")]),
                    "judgment": OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "未列全"),
                        ("evidence", list(comp_loc["evidence_positions"])),
                        ("reason", comp_out["reason"]),
                    ]),
                    "no_retry_rel_time": False,
                }
            elif k < min_items:
                round_fail = {
                    "kind": "缺失",
                    "found_at": OrderedDict([("kind", "核验"), ("name", "列表项数检查")]),
                    "judgment": OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "项数不足"),
                        ("reason", f"列项数量为{k}项，少于最少{min_items}项的要求"),
                    ]),
                    "no_retry_rel_time": False,
                }
            elif max_items is not None and k > max_items:
                round_fail = {
                    "kind": "不清楚",
                    "found_at": OrderedDict([("kind", "核验"), ("name", "列表项数检查")]),
                    "judgment": OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "项数超限"),
                        ("reason", f"列项数量为{k}项，多于最多{max_items}项的限制"),
                    ]),
                    "no_retry_rel_time": False,
                }

            # ③ 落地前逐项提取/类型检查（1..k）+ 可立即判定的本字段 field_checks（1..m）
            cand_items = []
            deferred = []
            executed_ats = set()

            if round_fail is None:
                if is_comp_list:
                    pre_st, pre_payload = self._check_pre_child_composite_nl_field_checks(
                        inst, type_entry, type_plan, bound_params, field_def,
                        quote_items, is_list=True,
                        model_instance=model_instance, prompt_version=prompt_version,
                        provider_info=provider_info, script_slots=script_slots,
                    )
                    if pre_st == "fail":
                        round_fail = {
                            "kind": "不清楚",
                            "found_at": pre_payload["found_at"],
                            "judgment": pre_payload["judgment"],
                            "no_retry_rel_time": False,
                        }
                    else:
                        executed_ats = pre_payload
                else:
                    # 值列表或引用列表：先 1..k 提取/选择与类型检查（多段 quotes 按 \n 拼接切片并以该项区间列表为定位 scope）
                    for idx_i, qi in enumerate(quote_items, 1):
                        item_pos_list = list(qi["positions"])
                        if is_ref_list and len(ref_candidates) == 0:
                            round_fail = {
                                "kind": "不清楚",
                                "found_at": OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                                "judgment": OrderedDict([
                                    ("kind", "判断"),
                                    ("conclusion", "无法选择"),
                                    ("evidence", item_pos_list),
                                    ("reason", "被引用目标列表为空，无法选择引用项"),
                                ]),
                                "no_retry_rel_time": False,
                            }
                            break

                        item_slice = "\n".join(self._slice_material_text(eid, p) for p in item_pos_list)
                        if fill_mode == "选择":
                            if is_ref_list:
                                opts = [
                                    OrderedDict([("key", str(o_i)), ("label", lbl)])
                                    for o_i, (_, lbl) in enumerate(ref_candidates, 1)
                                ]
                            else:
                                opts = self._get_value_select_options(field_def)
                            sel_inp = OrderedDict([
                                ("materials", [item_slice]),
                                ("field", OrderedDict([
                                    ("name", fname),
                                    ("description", field_def["description"]),
                                ])),
                                ("options", opts),
                            ])
                            sel_out, sel_loc, _ = self._invoke_unit_ai(
                                inst, "选择", fid, sel_inp, item_pos_list,
                                model_instance, prompt_version, provider_info, script_slots,
                            )
                            if sel_out["found"] is False:
                                round_fail = {
                                    "kind": "不清楚",
                                    "found_at": OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                                    "judgment": OrderedDict([
                                        ("kind", "判断"),
                                        ("conclusion", "列表项无法提取"),
                                        ("evidence", item_pos_list),
                                        ("reason", f"第{idx_i}项按其出处无法提取或选择有效值"),
                                    ]),
                                    "no_retry_rel_time": False,
                                }
                                break
                            sub_pos = sel_loc["pos"]
                            sub_qt = sel_out["quote"]
                            if is_ref_list:
                                rid = ref_candidates[int(sel_out["selected"]) - 1][0]
                                ult_row, landed = self._chase_ref_to_ultimate_row(
                                    self._find_any_instance(rid), require_active=True
                                )
                                c_inst = ult_row if (ult_row and ult_row["node_kind"] == "COMPOSITE") else None
                                rdy = (
                                    landed is not None
                                    and landed["status"] == "已确认"
                                    and (c_inst is None or is_composite_subtree_data_ready(self, c_inst))
                                )
                                cand_items.append({
                                    "val": rid,
                                    "quote": sub_qt,
                                    "pos": sub_pos,
                                    "ready": rdy,
                                    "comp_inst": c_inst,
                                })
                            else:
                                cand_items.append({
                                    "val": sel_out["selected"],
                                    "quote": sub_qt,
                                    "pos": sub_pos,
                                    "ready": True,
                                    "comp_inst": None,
                                })
                        else:
                            ext_inp = OrderedDict([
                                ("materials", [item_slice]),
                                ("field", OrderedDict([
                                    ("name", fname),
                                    ("description", field_def["description"]),
                                    ("type", OrderedDict([("base", field_def["type"])])),
                                ])),
                                ("params", self._build_params_for_extract(type_entry, bound_params)),
                                ("prior_fields", self._build_prior_fields_for_extract(inst, type_entry, type_plan, fid)),
                            ])
                            ext_out, ext_loc, _ = self._invoke_unit_ai(
                                inst, "抽取", fid, ext_inp, item_pos_list,
                                model_instance, prompt_version, provider_info, script_slots,
                            )
                            if ext_out["found"] is False:
                                round_fail = {
                                    "kind": "不清楚",
                                    "found_at": OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                                    "judgment": OrderedDict([
                                        ("kind", "判断"),
                                        ("conclusion", "列表项无法提取"),
                                        ("evidence", item_pos_list),
                                        ("reason", f"第{idx_i}项按其出处无法提取或选择有效值"),
                                    ]),
                                    "no_retry_rel_time": False,
                                }
                                break
                            sub_pos = ext_loc["pos"]
                            sub_qt = ext_out["quote"]
                            v_str = ext_out["value"]
                            if not INST._valid_builtin_literal_value(field_def["type"], v_str, allow_quotes=False):
                                round_fail = {
                                    "kind": "不清楚",
                                    "found_at": OrderedDict([("kind", "核验"), ("name", "类型检查")]),
                                    "judgment": OrderedDict([
                                        ("kind", "判断"),
                                        ("conclusion", "类型不符"),
                                        ("evidence", [sub_pos]),
                                        ("reason", f"第{idx_i}项提取内容不符合目标值类型的规范字面量写法"),
                                    ]),
                                    "no_retry_rel_time": False,
                                }
                                break
                            cand_items.append({
                                "val": v_str,
                                "quote": sub_qt,
                                "pos": sub_pos,
                                "ready": True,
                                "comp_inst": None,
                            })

                    # 全部 1..k 项提取与类型检查通过后，按 1..m 依次判定可立即判定的 field_checks
                    if round_fail is None:
                        fc_st, fc_payload, fc_exec = self._check_pre_landed_value_or_ref_list_checks(
                            plan, inst, type_entry, type_plan, bound_params, field_def,
                            is_ref_list, cand_items,
                            model_instance, prompt_version, provider_info, script_slots,
                        )
                        if fc_st == "fail":
                            round_fail = {
                                "kind": "不清楚",
                                "found_at": fc_payload["found_at"],
                                "judgment": fc_payload["judgment"],
                                "no_retry_rel_time": fc_payload["no_retry_rel_time"],
                            }
                        else:
                            deferred = fc_payload
                            executed_ats = fc_exec

            # ④ 落地前任一步失败 -> 最多 1 次重新列项（相对时间无法比较不重列直交用户）；仍失败则 items: [] 零标识消耗
            if round_fail is not None:
                prob = self._record_problem_internal(
                    eid,
                    round_fail["kind"],
                    field_pos,
                    round_fail["found_at"],
                    round_fail["judgment"],
                    candidate_sources=cand_sources,
                    cause_problem_id=(p1_for_retry["problem_id"] if is_retry_round else None),
                )
                if not is_retry_round and round_fail["no_retry_rel_time"]:
                    self._hand_problem_directly(
                        eid, prob, "交给用户",
                        "相对时间先后无法确定，不自动重试，直接请用户确认",
                        [field_pos],
                    )
                    return False, None, {}, [], set()
                if not is_retry_round:
                    p1_for_retry = prob
                    prev_prob_snap = prob
                    continue
                self._finalize_retry_failure_chain(
                    eid, p1_for_retry["problem_id"], "重新列项", prob, [field_pos]
                )
                return False, None, {}, [], set()

            # 落地前全部通过：若曾重新列项则结案 p1，一次性分配全局唯一标识落地
            if p1_for_retry is not None:
                self._append_step_internal(eid, p1_for_retry["problem_id"], "重新列项", "自动重试通过")
                self._resolve_problem_internal(eid, p1_for_retry["problem_id"], "自动解决")

            if not is_comp_list:
                er_items = []
                for ci in cand_items:
                    item_src_kind = self._normal_extract_source_kind(inst["execution_id"], [ci["pos"]])
                    if is_ref_list:
                        er_items.append(OrderedDict([
                            ("value_kind", "引用"),
                            ("ref_target_id", ci["val"]),
                            ("source", OrderedDict([("kind", item_src_kind), ("materials", [ci["pos"]])])),
                            ("status", "已确认"),
                        ]))
                    else:
                        er_items.append(OrderedDict([
                            ("value_kind", "字面量"),
                            ("value", ci["val"]),
                            ("source", OrderedDict([("kind", item_src_kind), ("materials", [ci["pos"]])])),
                            ("status", "已确认"),
                        ]))
                put_res = self.put_field({
                    "instance_id": inst["ident"],
                    "field": fid,
                    "status": "已确认",
                    "items": er_items,
                })
                if "error" in put_res:
                    raise M.Bad(put_res["error"])
                return False, None, {}, deferred, executed_ats

            # 静态复合列表：一次性创建 1..k 个 COMPOSITE 子实例并绑定落地
            child_type_name = field_def["type"]
            child_tp = tp_map[child_type_name]
            child_insts = []
            er_items = []
            for seq_i, qi in enumerate(quote_items, 1):
                item_pos_list = list(qi["positions"])
                cc_res = self.create_child({
                    "parent_instance_id": inst["ident"],
                    "field": fid,
                    "item_seq": seq_i,
                    "type": child_type_name,
                    "materials": item_pos_list,
                })
                if "error" in cc_res:
                    raise M.Bad(cc_res["error"])
                cid = cc_res["ok"]["instance"]["instance_id"]
                child_insts.append(self._find_composite_instance(cid))
                item_src_kind = self._normal_extract_source_kind(inst["execution_id"], item_pos_list)
                er_items.append(OrderedDict([
                    ("value_kind", "下层实例"),
                    ("child_instance_id", cid),
                    ("source", OrderedDict([("kind", item_src_kind), ("materials", item_pos_list)])),
                    ("status", "已确认"),
                ]))

            put_res = self.put_field({
                "instance_id": inst["ident"],
                "field": fid,
                "status": "已确认",
                "items": er_items,
            })
            if "error" in put_res:
                raise M.Bad(put_res["error"])

            child_bounds_map = {}
            for c_inst in child_insts:
                c_bound, _ = self.compute_child_arguments(inst, type_entry, bound_params, field_def, child_tp)
                child_bounds_map[c_inst["ident"]] = c_bound
                if enter_children and child_recurse_mode != "none":
                    self._advance_instance_by_mode(
                        plan, tp_map, c_inst, c_bound, child_recurse_mode,
                        model_instance, prompt_version, provider_info, script_slots,
                    )

            # 子实例完结落地后（含 0 项静态复合列表确认落地 items: [] 后）判定表达式与延后自然语言 field_checks
            post_st, post_deferred, post_exec_ats = self.evaluate_post_landed_field_checks(
                plan, inst, type_entry, type_plan, bound_params, field_def,
                skip_check_ats=executed_ats,
                model_instance=model_instance, prompt_version=prompt_version,
                provider_info=provider_info, script_slots=script_slots,
            )
            all_exec_ats = executed_ats | post_exec_ats
            if post_st == "fail":
                self._record_and_hand_post_landed_composite_check_failure(eid, field_pos, post_deferred)
                return True, child_insts, child_bounds_map, [], all_exec_ats

            return True, child_insts, child_bounds_map, post_deferred, all_exec_ats

        return False, None, {}, [], set()

    # =====================================================================
    # 5.3 / 5.4 / 5.6 固定递归推进引擎
    # =====================================================================

    def _advance_instance_by_mode(
        self,
        plan,
        tp_map,
        inst,
        bound_params,
        mode,  # "53_only" | "54_static" | "56_with_type_check"
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        inject_problem_map=None,  # {field_ident: ProblemSnapshot} 仅用于新建起点实例 C'
    ):
        """按各第 7 层单元永久固定的推进范围推进 inst：
        - '53_only': 仅按 S4 推进 5.2 单值内置值字段与 5.3 单值静态复合字段；
        - '54_static': 仅按 S4 推进 5.2–5.4 全部静态字段（单值/列表值、单值/列表静态复合、单值/列表引用）；
        - '56_with_type_check': 推进 5.2–5.4 静态字段与 5.5 类型校验（含实例开始纯参数校验与字段就绪后类型校验）。
        """
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]
        f_def_map = {f["identifier"]: f for f in t_entry["fields"]}
        f_plan_map = {f["identifier"]: f for f in t_plan["fields"]}
        executed_tcs = set()

        if mode == "56_with_type_check":
            self._run_ready_expr_type_checks_56(
                plan, tp_map, inst, t_entry, t_plan, bound_params,
                executed_tcs, empty_only=True,
            )

        for fid in t_plan["field_order"]:
            if inst["fields"][fid]["status"] != "待处理":
                continue
            f_def = f_def_map[fid]
            f_plan = f_plan_map[fid]
            fq = f_def["quantity"]
            vk = f_plan["value_kind"]

            if mode == "53_only":
                if fq == "列表" or vk not in ("内置值类型", "静态复合类型"):
                    continue
            else:
                if vk not in ("内置值类型", "静态复合类型", "引用"):
                    continue

            if not self.are_field_dependencies_ready(inst, t_plan, tp_map, bound_params, fid):
                continue

            inj_prob = inject_problem_map.get(fid) if inject_problem_map else None

            if fq != "列表" and vk in ("内置值类型", "引用"):
                self._run_single_value_or_ref_core(
                    plan, inst, t_entry, t_plan, bound_params, f_def, f_plan,
                    model_instance, prompt_version, provider_info, script_slots,
                    initial_prev_problem=inj_prob,
                )
            elif fq != "列表" and vk == "静态复合类型":
                self._run_composite_field_core(
                    plan, tp_map, inst, t_entry, t_plan, bound_params, f_def,
                    enter_child=True, child_recurse_mode=mode,
                    model_instance=model_instance, prompt_version=prompt_version,
                    provider_info=provider_info, script_slots=script_slots,
                    initial_prev_problem=inj_prob,
                )
            elif fq == "列表":
                self._run_list_field_core(
                    plan, tp_map, inst, t_entry, t_plan, bound_params, f_def, f_plan,
                    enter_children=True, child_recurse_mode=mode,
                    model_instance=model_instance, prompt_version=prompt_version,
                    provider_info=provider_info, script_slots=script_slots,
                    initial_prev_problem=inj_prob,
                )

            if inst["fields"][fid]["status"] == "已确认":
                self._unlock_deferred_sibling_field_checks_on_inst(
                    plan, inst, t_entry, t_plan, bound_params, fid,
                    model_instance, prompt_version, provider_info, script_slots,
                )

            if mode == "56_with_type_check":
                self._run_ready_expr_type_checks_56(
                    plan, tp_map, inst, t_entry, t_plan, bound_params,
                    executed_tcs, empty_only=False,
                    model_instance=model_instance, prompt_version=prompt_version,
                    provider_info=provider_info, script_slots=script_slots,
                )

        if mode == "56_with_type_check":
            self._run_remaining_type_checks_56(
                plan, tp_map, inst, t_entry, t_plan, bound_params,
                executed_tcs,
                model_instance=model_instance, prompt_version=prompt_version,
                provider_info=provider_info, script_slots=script_slots,
            )

    def _unlock_deferred_sibling_field_checks_on_inst(
        self,
        plan,
        inst,
        t_entry,
        t_plan,
        bound_params,
        newly_confirmed_fid,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """当 inst 的后序字段 newly_confirmed_fid 新变为完结就绪时，解锁执行前序已确认字段上因引用它而暂缓的 field_checks。"""
        if not is_field_value_ready(self, inst, newly_confirmed_fid):
            return
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        f_def_map = {f["identifier"]: f for f in t_entry["fields"]}
        f_plan_map = {f["identifier"]: f for f in t_plan["fields"]}

        for prev_fid in t_plan["field_order"]:
            if prev_fid == newly_confirmed_fid:
                break
            if inst["fields"][prev_fid]["status"] != "已确认":
                continue
            prev_fdef = f_def_map[prev_fid]
            prev_cdefs = prev_fdef.get("field_checks", ())
            prev_cplans = [c for c in t_plan["checks"] if c["kind"] == "字段校验" and c["field"] == prev_fid]
            target_ats = {
                cp["at"]
                for cd, cp in zip(prev_cdefs, prev_cplans)
                if self._field_check_references_any(cd, cp, {newly_confirmed_fid})
            }
            if not target_ats:
                continue
            fc_st, fc_fail, _ = self.evaluate_post_landed_field_checks(
                plan, inst, t_entry, t_plan, bound_params, prev_fdef,
                skip_check_ats=set(),
                only_check_ats=target_ats,
                model_instance=model_instance, prompt_version=prompt_version,
                provider_info=provider_info, script_slots=script_slots,
            )
            if fc_st == "fail":
                prev_pos = f"{inst_pos}/{prev_fid}"
                p1 = self._record_problem_internal(
                    eid, "不清楚", prev_pos, fc_fail["found_at"], fc_fail["judgment"]
                )
                if (not fc_fail["no_retry_rel_time"]
                        and self.can_locally_reextract_unused_fields(inst, t_plan, [prev_fid])):
                    prev_fplan = f_plan_map[prev_fid]
                    retry_act = "重新选择" if prev_fplan["fill_mode"] == "选择" else "重新抽取"
                    inst["fields"][prev_fid] = {
                        "field": prev_fid,
                        "quantity": prev_fdef["quantity"],
                        "status": "待处理",
                        "blocked_by_problem": None,
                        "provided_by": None,
                        "provide_when": None,
                        "result": None,
                    }
                    self._run_single_value_or_ref_core(
                        plan, inst, t_entry, t_plan, bound_params, prev_fdef, prev_fplan,
                        model_instance, prompt_version, provider_info, script_slots,
                        initial_prev_problem=p1,
                        allow_auto_retry=False,
                        cause_problem_for_no_retry=p1,
                    )
                    if inst["fields"][prev_fid]["status"] == "已确认":
                        self._append_step_internal(eid, p1["problem_id"], retry_act, "自动重试通过")
                        self._resolve_problem_internal(eid, p1["problem_id"], "自动解决")
                else:
                    step_msg = (
                        "相对时间先后无法确定，不自动重试，直接请用户确认"
                        if fc_fail["no_retry_rel_time"]
                        else "暂缓字段校验解锁后未通过，不原地重试，转交用户引导"
                    )
                    self._hand_problem_directly(eid, p1, "交给用户", step_msg, [prev_pos])

    # =====================================================================
    # 5.5 类型校验判定时机、局部重抽与复核核心逻辑
    # =====================================================================

    def is_type_check_ready(self, inst, type_entry, type_plan, bound_params, tc_def, tc_plan):
        """判断单条类型校验是否已满足判定时机与完结就绪条件（不满足即暂缓）。"""
        if tc_plan["form"] == "表达式":
            _, _, p_heads = _extract_expr_referenced_heads(tc_def["content"])
            if not all(is_field_value_ready(self, inst, ufid) for ufid in tc_plan["used_fields"]):
                return False
            if not all(is_param_value_ready(self, bound_params[pid]) for pid in p_heads):
                return False
            return True

        # 自然语言类型校验：本实例存在任何 '待处理' 字段时一律暂缓
        if any(f_rec["status"] == "待处理" for f_rec in inst["fields"].values()):
            return False
        brace_paths = _extract_nl_brace_paths(tc_def["content"])
        if not brace_paths:
            return all(is_field_value_ready(self, inst, fid) for fid in type_plan["field_order"])
        for _, segs in brace_paths:
            h = segs[0]
            if h.startswith("$"):
                if not is_param_value_ready(self, bound_params[h[1:]]):
                    return False
            else:
                if not is_field_value_ready(self, inst, h):
                    return False
        return True

    def evaluate_single_ready_type_check(
        self,
        plan,
        inst,
        type_entry,
        type_plan,
        bound_params,
        tc_def,
        tc_plan,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """对已确认 is_type_check_ready==True 的单条类型校验执行求值或 AI 判断。
        返回:
        - {"passed": True, "eval_result"?: "成立"}
        - {"passed": False, "problem_kind": "不清楚"|"矛盾", "inv_fields": [...], "found_at": ..., "judgment": ..., "eval_result"?: ...}
        """
        at = tc_plan["at"]
        if tc_plan["form"] == "表达式":
            eval_res = self.evaluate_expression_on_demand(
                plan, inst, type_entry, bound_params, tc_def["content"]
            )
            if eval_res == "成立":
                return {"passed": True, "eval_result": "成立"}
            pkind = "不清楚" if eval_res == "不清楚" else "矛盾"
            return {
                "passed": False,
                "problem_kind": pkind,
                "inv_fields": list(tc_plan["used_fields"]),
                "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
                "judgment": OrderedDict([
                    ("kind", "系统计算"),
                    ("expression", tc_def["content"]),
                    ("result", eval_res),
                ]),
                "eval_result": eval_res,
            }

        nl_bindings = self.build_nl_type_check_bindings(
            inst, type_entry, type_plan, bound_params, tc_def
        )

        nl_inp = OrderedDict([
            ("sentence", type_entry["sentence"]),
            ("check_text", tc_def["content"]),
            ("bindings", nl_bindings),
        ])
        nl_out, loc_info, _ = self._invoke_unit_ai(
            inst, "类型校验（自然语言）", None, nl_inp,
            self._instance_material_positions(inst),
            model_instance, prompt_version, provider_info, script_slots,
        )
        if nl_out["conclusion"] == "是":
            return {"passed": True}

        # 按 S4 去重保序排列 involved_fields
        raw_inv = set(nl_out["involved_fields"])
        inv_s4 = [fid for fid in type_plan["field_order"] if fid in raw_inv]
        jg = OrderedDict([("kind", "判断"), ("conclusion", "否")])
        if loc_info["evidence_positions"]:
            jg["evidence"] = list(loc_info["evidence_positions"])
        jg["reason"] = nl_out["reason"]
        return {
            "passed": False,
            "problem_kind": "矛盾",
            "inv_fields": inv_s4,
            "found_at": OrderedDict([("kind", "校验"), ("position", at)]),
            "judgment": jg,
        }

    def build_nl_type_check_bindings(self, inst, type_entry, type_plan, bound_params, tc_def):
        """构造已满足 is_type_check_ready 的自然语言类型校验 bindings 列表。"""
        brace_paths = _extract_nl_brace_paths(tc_def["content"])
        nl_bindings = []
        if brace_paths:
            for raw_ref, segs in brace_paths:
                dname, enc_v = self._resolve_path_display_and_encoded_value(
                    inst, type_entry, bound_params, segs
                )
                nl_bindings.append(OrderedDict([("ref", raw_ref), ("name", dname), ("value", enc_v)]))
        else:
            f_def_map = {f["identifier"]: f for f in type_entry["fields"]}
            for fid in type_plan["field_order"]:
                nl_bindings.append(OrderedDict([
                    ("ref", fid),
                    ("name", f_def_map[fid]["name"]),
                    ("value", self.encode_instance_field_for_ai(inst, fid)),
                ]))
        return nl_bindings

    def can_locally_reextract_unused_fields(self, inst, type_plan, inv_fields):
        """判断矛盾涉及字段 inv_fields 是否非空、全部为单值内置值/单值引用字段，且在 dependencies 中无任何已开始处理的下游消费字段。"""
        if not inv_fields:
            return False
        f_plan_map = {f["identifier"]: f for f in type_plan["fields"]}
        for fid in inv_fields:
            fp = f_plan_map[fid]
            if fp["quantity"] == "列表" or fp["value_kind"] not in ("内置值类型", "引用"):
                return False
            for dep in type_plan["dependencies"]:
                if dep["from_kind"] == "字段" and dep["from_field"] == fid:
                    consumer_fid = dep["to_field"]
                    if inst["fields"][consumer_fid]["status"] != "待处理":
                        return False
        return True

    def _field_check_references_any(self, c_def, c_plan, target_fids):
        if c_plan["form"] == "表达式":
            return bool(set(c_plan["used_fields"]) & set(target_fids))
        brace_paths = _extract_nl_brace_paths(c_def["content"])
        return any((not segs[0].startswith("$")) and segs[0] in target_fids for _, segs in brace_paths)

    def _type_check_references_any(self, tc_def, tc_plan, target_fids):
        if tc_plan["form"] == "表达式":
            return bool(set(tc_plan["used_fields"]) & set(target_fids))
        brace_paths = _extract_nl_brace_paths(tc_def["content"])
        if not brace_paths:
            return bool(target_fids)
        return any((not segs[0].startswith("$")) and segs[0] in target_fids for _, segs in brace_paths)

    def execute_local_reextract_for_contradiction(
        self,
        plan,
        inst,
        type_entry,
        type_plan,
        bound_params,
        p1_snap,
        inv_fields,
        up_to_tc_idx_1based,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        rechecked_info=None,
    ):
        """对无已处理下游消费者的单值值/引用字段按 S4 顺序携带 p1 局部重抽 1 次（不套娃二轮重试），
        全部重抽通过后按 S4 复核其他已确认字段上引用了 inv_fields 的 field_checks，再按 1..c_idx 复核前置与当前 type_checks。
        若传入 dict 类型的 rechecked_info，同步记录本次已在 inst 上实际复核通过或转为暂缓的 field_checks 与 type_checks。
        返回 (resolved_bool, retried_fields_list)。
        """
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        p1_id = p1_snap["problem_id"]
        f_def_map = {f["identifier"]: f for f in type_entry["fields"]}
        f_plan_map = {f["identifier"]: f for f in type_plan["fields"]}
        inv_s4 = [fid for fid in type_plan["field_order"] if fid in set(inv_fields)]

        verified_field_checks = set()   # (fid, check_at)
        deferred_field_checks = set()   # (fid, check_at)
        verified_type_checks = set()    # tc_idx_1based
        deferred_type_checks = set()    # tc_idx_1based
        failed_other_fid = None

        retried = []
        last_action = "重新抽取"
        try:
            for fid in inv_s4:
                f_def = f_def_map[fid]
                f_plan = f_plan_map[fid]
                f_cplans = [c for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
                for cp in f_cplans:
                    verified_field_checks.discard((fid, cp["at"]))
                    deferred_field_checks.add((fid, cp["at"]))
                last_action = "重新选择" if f_plan["fill_mode"] == "选择" else "重新抽取"
                retried.append(fid)
                # 先将待重抽单值字段在内存中重置为待处理无结果，再执行单次无套娃提取/选择
                inst["fields"][fid] = {
                    "field": fid,
                    "quantity": f_def["quantity"],
                    "status": "待处理",
                    "blocked_by_problem": None,
                    "provided_by": None,
                    "provide_when": None,
                    "result": None,
                }
                deferred_after = self._run_single_value_or_ref_core(
                    plan, inst, type_entry, type_plan, bound_params, f_def, f_plan,
                    model_instance, prompt_version, provider_info, script_slots,
                    initial_prev_problem=p1_snap,
                    allow_auto_retry=False,
                    cause_problem_for_no_retry=p1_snap,
                )
                if inst["fields"][fid]["status"] != "已确认":
                    return False, retried
                def_ats = {d["at"] for d in deferred_after}
                for cp in f_cplans:
                    if cp["at"] not in def_ats:
                        deferred_field_checks.discard((fid, cp["at"]))
                        verified_field_checks.add((fid, cp["at"]))

            # 全部重抽通过：先按 S4 复核其他已确认字段（及重抽字段间前指后）上引用了 inv_s4 且绑定已完结就绪的 field_checks
            inv_set = set(inv_s4)
            for other_fid in type_plan["field_order"]:
                if inst["fields"][other_fid]["status"] != "已确认":
                    continue
                if other_fid in inv_set:
                    idx_in_inv = inv_s4.index(other_fid)
                    ref_targets = set(inv_s4[idx_in_inv + 1:])
                    if not ref_targets:
                        continue
                else:
                    ref_targets = inv_set
                other_fdef = f_def_map[other_fid]
                other_checks_def = other_fdef.get("field_checks", ())
                other_checks_plan = [
                    c for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == other_fid
                ]
                target_ats = {
                    cp["at"]
                    for cd, cp in zip(other_checks_def, other_checks_plan)
                    if self._field_check_references_any(cd, cp, ref_targets)
                }
                if not target_ats:
                    continue
                for at in target_ats:
                    verified_field_checks.discard((other_fid, at))
                    deferred_field_checks.add((other_fid, at))
                fc_st, fc_payload, newly_exec_ats = self.evaluate_post_landed_field_checks(
                    plan, inst, type_entry, type_plan, bound_params, other_fdef,
                    skip_check_ats=set(),
                    only_check_ats=target_ats,
                    model_instance=model_instance, prompt_version=prompt_version,
                    provider_info=provider_info, script_slots=script_slots,
                )
                for at in newly_exec_ats:
                    deferred_field_checks.discard((other_fid, at))
                    verified_field_checks.add((other_fid, at))
                if fc_st == "fail":
                    failed_other_fid = other_fid
                    other_pos = f"{inst_pos}/{other_fid}"
                    p2 = self._record_problem_internal(
                        eid, "不清楚", other_pos, fc_payload["found_at"], fc_payload["judgment"],
                        cause_problem_id=p1_id,
                    )
                    self._finalize_retry_failure_chain(eid, p1_id, last_action, p2, [other_pos])
                    return False, retried

            # 再按 1..c_idx 顺序复核前置已通过的 type_checks 与当前 c_idx 校验
            tc_defs = type_entry.get("type_checks", ())
            tc_plans = [c for c in type_plan["checks"] if c["kind"] == "类型校验"]
            for idx0 in range(up_to_tc_idx_1based):
                tc_i = idx0 + 1
                tcd, tcp = tc_defs[idx0], tc_plans[idx0]
                if idx0 < up_to_tc_idx_1based - 1 and not self._type_check_references_any(tcd, tcp, inv_set):
                    continue
                if not self.is_type_check_ready(inst, type_entry, type_plan, bound_params, tcd, tcp):
                    deferred_type_checks.add(tc_i)
                    continue
                tc_res = self.evaluate_single_ready_type_check(
                    plan, inst, type_entry, type_plan, bound_params, tcd, tcp,
                    model_instance, prompt_version, provider_info, script_slots,
                )
                if not tc_res["passed"]:
                    p2 = self._record_problem_internal(
                        eid, tc_res["problem_kind"], inst_pos, tc_res["found_at"], tc_res["judgment"],
                        cause_problem_id=p1_id,
                    )
                    inv2 = tc_res["inv_fields"] or list(type_plan["field_order"])
                    inv2_pos = [f"{inst_pos}/{f}" for f in inv2]
                    self._finalize_retry_failure_chain(eid, p1_id, last_action, p2, inv2_pos)
                    return False, retried
                verified_type_checks.add(tc_i)

            # 全部复核通过：p1 记自动解决
            self._append_step_internal(eid, p1_id, last_action, "自动重试通过")
            self._resolve_problem_internal(eid, p1_id, "自动解决")
            return True, retried
        finally:
            if rechecked_info is not None:
                rechecked_info["verified_field_checks"] = set(verified_field_checks)
                rechecked_info["deferred_field_checks"] = set(deferred_field_checks)
                rechecked_info["verified_type_checks"] = set(verified_type_checks)
                rechecked_info["deferred_type_checks"] = set(deferred_type_checks)
                rechecked_info["failed_other_fid"] = failed_other_fid

    def _run_ready_expr_type_checks_56(
        self,
        plan,
        tp_map,
        inst,
        type_entry,
        type_plan,
        bound_params,
        executed_tcs,
        empty_only=False,
        model_instance="fake-default",
        prompt_version="v1",
        provider_info=("fake-ai", "fake-script"),
        script_slots=(),
    ):
        """在 5.6 新建实例推进过程中按时机执行已就绪的表达式 type_checks（不二次整实例重生成 C'）。"""
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        tc_defs = type_entry.get("type_checks", ())
        tc_plans = [c for c in type_plan["checks"] if c["kind"] == "类型校验"]

        for idx1, (tcd, tcp) in enumerate(zip(tc_defs, tc_plans), 1):
            if idx1 in executed_tcs or tcp["form"] != "表达式":
                continue
            if empty_only and tcp["used_fields"]:
                continue
            if not self.is_type_check_ready(inst, type_entry, type_plan, bound_params, tcd, tcp):
                continue
            executed_tcs.add(idx1)
            tc_res = self.evaluate_single_ready_type_check(
                plan, inst, type_entry, type_plan, bound_params, tcd, tcp,
                model_instance, prompt_version, provider_info, script_slots,
            )
            if tc_res["passed"]:
                continue
            self._handle_type_check_failure_on_56_instance(
                plan, inst, type_entry, type_plan, bound_params,
                idx1, tc_res, eid, inst_pos,
                model_instance, prompt_version, provider_info, script_slots,
            )
            return

    def _run_remaining_type_checks_56(
        self,
        plan,
        tp_map,
        inst,
        type_entry,
        type_plan,
        bound_params,
        executed_tcs,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        tc_defs = type_entry.get("type_checks", ())
        tc_plans = [c for c in type_plan["checks"] if c["kind"] == "类型校验"]

        for idx1, (tcd, tcp) in enumerate(zip(tc_defs, tc_plans), 1):
            if idx1 in executed_tcs:
                continue
            if not self.is_type_check_ready(inst, type_entry, type_plan, bound_params, tcd, tcp):
                continue
            executed_tcs.add(idx1)
            tc_res = self.evaluate_single_ready_type_check(
                plan, inst, type_entry, type_plan, bound_params, tcd, tcp,
                model_instance, prompt_version, provider_info, script_slots,
            )
            if tc_res["passed"]:
                continue
            self._handle_type_check_failure_on_56_instance(
                plan, inst, type_entry, type_plan, bound_params,
                idx1, tc_res, eid, inst_pos,
                model_instance, prompt_version, provider_info, script_slots,
            )
            return

    def _handle_type_check_failure_on_56_instance(
        self,
        plan,
        inst,
        type_entry,
        type_plan,
        bound_params,
        idx1,
        tc_res,
        eid,
        inst_pos,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        cause_p1 = inst.get("_regen_cause_contradiction_p1")
        if cause_p1 is not None:
            p2 = self._record_problem_internal(
                eid, tc_res["problem_kind"], inst_pos, tc_res["found_at"], tc_res["judgment"],
                cause_problem_id=cause_p1["problem_id"],
            )
            inv2 = tc_res["inv_fields"] or list(type_plan["field_order"])
            inv2_pos = [f"{inst_pos}/{f}" for f in inv2]
            self._finalize_retry_failure_chain(
                eid, cause_p1["problem_id"], "重新生成实例", p2, inv2_pos
            )
            inst["_regen_contradiction_failed"] = True
            return

        p1 = self._record_problem_internal(
            eid, tc_res["problem_kind"], inst_pos, tc_res["found_at"], tc_res["judgment"]
        )
        if tc_res["problem_kind"] == "不清楚":
            inv_pos = [f"{inst_pos}/{f}" for f in (tc_res["inv_fields"] or type_plan["field_order"])]
            self._hand_problem_directly(
                eid, p1, "交给用户", "相对时间先后无法确定，不自动重试，直接请用户确认", inv_pos
            )
            return
        if not tc_res["inv_fields"]:
            all_pos = [f"{inst_pos}/{f}" for f in type_plan["field_order"]]
            self._hand_problem_directly(
                eid, p1, "交给用户",
                "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                all_pos,
            )
            return
        if self.can_locally_reextract_unused_fields(inst, type_plan, tc_res["inv_fields"]):
            self.execute_local_reextract_for_contradiction(
                plan, inst, type_entry, type_plan, bound_params,
                p1, tc_res["inv_fields"], idx1,
                model_instance, prompt_version, provider_info, script_slots,
            )
            return
        inv_pos = [f"{inst_pos}/{f}" for f in tc_res["inv_fields"]]
        self._hand_problem_directly(
            eid, p1, "交给用户",
            "涉及字段已被使用或非单值字段，当前单元转交用户处理",
            inv_pos,
        )

    # =====================================================================
    # 5.6 重新生成（三步无冲突写库、不重建上层原位换绑与依赖传播）核心逻辑
    # =====================================================================

    def _lookup_contradiction_involved_fields_from_problem(self, target_inst, type_entry, type_plan, prob_snap):
        """对 trigger=='类型校验矛盾' 或显式重建实例级 '矛盾' 问题反查按 S4 去重保序的 inv_fields。
        预置状态缺失匹配自然语言日志时抛 CaseStateError。
        """
        fa = prob_snap["found_at"]
        jg = prob_snap["judgment"]
        if fa["kind"] != "校验":
            raise M.Bad("FORMAT_VALUE_INVALID")
        tc_defs = type_entry.get("type_checks", ())
        tc_plans = [c for c in type_plan["checks"] if c["kind"] == "类型校验"]
        matched_pair = next(
            ((cd, cp) for cd, cp in zip(tc_defs, tc_plans) if cp["at"] == fa["position"]),
            None,
        )
        if matched_pair is None:
            raise M.Bad("FORMAT_VALUE_INVALID")
        c_def, c_plan = matched_pair
        if c_plan["form"] == "表达式":
            if jg["kind"] != "系统计算" or jg["expression"] != c_def["content"]:
                raise M.Bad("FORMAT_VALUE_INVALID")
            return list(c_plan["used_fields"]), tc_plans.index(c_plan) + 1

        if jg["kind"] != "判断":
            raise M.Bad("FORMAT_VALUE_INVALID")

        eid = target_inst["execution_id"]
        target_pos = self._derive_instance_position(target_inst)
        for lg in reversed(self.ai_call_logs):
            if (lg.get("execution_id") == eid
                    and lg.get("instance_position") == target_pos
                    and lg.get("call_kind") == "类型校验（自然语言）"
                    and lg.get("status") == "SUCCESS"
                    and "reply" in lg):
                prompt_txt = lg["prompt"]
                nl_idx = prompt_txt.find("\n")
                if nl_idx < 0:
                    continue
                try:
                    p_obj = AI._strict_json_loads(prompt_txt[nl_idx + 1:], "AI_OUTPUT_INVALID")
                    r_obj = AI._strict_json_loads(lg["reply"], "AI_OUTPUT_INVALID")
                except M.Bad:
                    continue
                if p_obj.get("check_text") == c_def["content"] and r_obj.get("conclusion") == "否":
                    raw_inv = set(r_obj.get("involved_fields", ()))
                    return [fid for fid in type_plan["field_order"] if fid in raw_inv], tc_plans.index(c_plan) + 1

        raise CaseStateError(
            f"预置 state 缺少与自然语言类型校验矛盾问题 {prob_snap['problem_id']} ({target_pos}, {c_plan['at']}) 匹配的 ai_call_logs 记录"
        )

    def _lookup_omission_involved_fields_from_logs(self, target_inst, type_plan):
        eid = target_inst["execution_id"]
        target_pos = self._derive_instance_position(target_inst)
        for lg in reversed(self.ai_call_logs):
            if (lg.get("execution_id") == eid
                    and lg.get("instance_position") == target_pos
                    and lg.get("call_kind") == "还原检查"
                    and lg.get("status") == "SUCCESS"
                    and "reply" in lg):
                try:
                    r_obj = AI._strict_json_loads(lg["reply"], "AI_OUTPUT_INVALID")
                except M.Bad:
                    continue
                omi = r_obj.get("omitted", ())
                if omi:
                    raw_fids = {o["field"] for o in omi}
                    return [fid for fid in type_plan["field_order"] if fid in raw_fids]
        raise CaseStateError(
            f"预置 state 缺少与实例级遗漏问题 ({target_pos}) 匹配的非空 omitted 还原检查 ai_call_logs 记录"
        )

    def _propagate_incremental_affected_to_upper_ancestors(
        self,
        ancestors,
        pre_level_records_by_anc,
        tp_map,
        start_upper_idx,
        initial_child_affected,
        prop_void_reason,
        new_start_id,
        newly_voided_rows,
    ):
        """当第 anc_idx 层祖先因未重跑兄弟字段复核校验失败新增受影响字段时，立即沿更高层祖先增量传播作废并重置下游字段（对齐 Java UnitRuntimeService.propagateIncrementalAffectedToUpperAncestors）。"""
        latest_child_affected = set(initial_child_affected)
        for upper_idx in range(start_upper_idx, len(pre_level_records_by_anc)):
            upper_inst = ancestors[upper_idx]
            upper_origin_fid, upper_affected, upper_level_records = pre_level_records_by_anc[upper_idx]
            upper_tp = tp_map[upper_inst["type"]]
            prev_size = len(upper_affected)
            upper_fo = upper_tp["field_order"]
            upper_origin_fo_idx = upper_fo.index(upper_origin_fid)

            for u_after in upper_fo[upper_origin_fo_idx + 1:]:
                if u_after in upper_affected:
                    continue
                is_affected = False
                for dep in upper_tp["dependencies"]:
                    if dep["to_field"] != u_after or dep["from_kind"] != "字段":
                        continue
                    ff = dep["from_field"]
                    if ff not in upper_affected:
                        continue
                    if ff == upper_origin_fid:
                        fp_segs = dep["from_path"]
                        if len(fp_segs) == 2 and fp_segs[1] not in latest_child_affected:
                            continue
                        if len(fp_segs) > 2:
                            matched_deep = False
                            for depth_k in range(1, min(len(fp_segs), upper_idx + 1)):
                                child_anc_idx = upper_idx - depth_k
                                child_orig, child_aff, _ = pre_level_records_by_anc[child_anc_idx]
                                seg_k = fp_segs[depth_k]
                                if depth_k == len(fp_segs) - 1:
                                    matched_deep = (seg_k in child_aff)
                                    break
                                if seg_k != child_orig:
                                    matched_deep = (seg_k in child_aff)
                                    break
                            if not matched_deep:
                                continue
                    is_affected = True
                    break
                if not is_affected:
                    continue

                cur_rec = upper_inst["fields"][u_after]
                was_untouched_pending = (
                    cur_rec["status"] == "待处理"
                    and cur_rec.get("result") is None
                    and not cur_rec.get("items")
                )
                if not was_untouched_pending:
                    self._void_field_existing_children_for_propagation(
                        upper_inst, u_after, prop_void_reason, newly_voided_rows, voided_by=new_start_id
                    )
                upper_affected.add(u_after)
                upper_level_records[u_after] = "依赖传播"

            if len(upper_affected) == prev_size:
                break
            latest_child_affected = set(upper_affected)

    def _void_field_existing_children_for_propagation(self, parent_inst, fid, void_reason, newly_voided_rows, voided_by=None):
        """将父实例受依赖传播波及字段下已落地的旧复合子实例子树及旧 LIST_ITEM_LEAF 节点置 voided=True。"""
        f_rec = parent_inst["fields"][fid]
        target_roots = []
        if f_rec["quantity"] != "列表":
            er = f_rec.get("result")
            if er is not None and er["value_kind"] in ("下层实例", "定义数据"):
                target_roots.append(er["child_instance_id"])
        else:
            for it in f_rec["items"]:
                if it["value_kind"] == "下层实例":
                    target_roots.append(it["child_instance_id"])
                else:
                    target_roots.append(it["item_id"])

        all_sub_ids = set()
        for r_id in target_roots:
            all_sub_ids |= self._subtree_idents(r_id)

        for row in self.instance_rows:
            if row["ident"] in all_sub_ids and not row["voided"]:
                row["voided"] = True
                row["void_reason"] = void_reason
                row["voided_by"] = voided_by
                newly_voided_rows.append(row)
                if hasattr(self, "_reconstruct_invalidated"):
                    self._session_reconstructed.discard(row["ident"])
                    self._terminal_covered_cache.pop(row["ident"], None)
                    self._reconstruct_invalidated.discard(row["ident"])

        # 重置字段状态回 '待处理'
        fq = f_rec["quantity"]
        reset_rec = {
            "field": fid,
            "quantity": fq,
            "status": "待处理",
            "blocked_by_problem": None,
            "provided_by": None,
            "provide_when": None,
        }
        if fq == "列表":
            reset_rec["items"] = []
        else:
            reset_rec["result"] = None
        parent_inst["fields"][fid] = reset_rec

    def execute_regenerate_core(
        self,
        plan,
        tp_map,
        target_inst,
        params_by_inst,
        start_void_reason,
        inject_fields,
        inject_prob_snap,
        contradiction_p1_for_outcome,
        child_recurse_mode,  # "56_with_type_check"
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """按三步无冲突写库顺序以 target_inst 为起点作废重建，并沿活跃祖先链原位换绑、传播重跑受影响后序字段与复核校验。
        返回 (new_target_inst, voided_ids, regenerated_fields_out)。
        """
        eid = target_inst["execution_id"]
        if len(start_void_reason) > self._col_width("run_instance", "void_reason"):
            raise M.Bad("STORAGE_CONFLICT")
        prop_void_reason = "因上游依赖重新生成而作废"

        # 收集活跃上层祖先链 [P1, P2, ..., Root]
        ancestors = []
        cur_p_id = target_inst["parent_instance_id"]
        while cur_p_id is not None:
            p_row = self._find_composite_instance(cur_p_id)
            ancestors.append(p_row)
            cur_p_id = p_row["parent_instance_id"]

        # ① 第一步：将旧起点子树置 voided=True, voided_by=None（释放列表项活跃槽位）
        newly_voided_rows = []
        start_subtree = self._subtree_idents(target_inst["ident"])
        for row in self.instance_rows:
            if row["ident"] in start_subtree and not row["voided"]:
                row["voided"] = True
                row["void_reason"] = start_void_reason
                row["voided_by"] = None
                newly_voided_rows.append(row)

        # ② 第二步：分配新标识 C' 插入同槽位存活起点实例，将祖先链切回 '处理中' 原位换绑并沿依赖传播
        pairs = self._peek_next_ident(1)
        cand_id = pairs[0][1]
        if len(cand_id) > self._col_width("run_instance", "ident"):
            raise M.Bad("STORAGE_CONFLICT")
        new_id = self._commit_allocated(pairs)[0]

        t_entry = self._get_composite_type_entry(target_inst["type"])
        t_plan = tp_map[target_inst["type"]]
        new_inst = {
            "id": len(self.instance_rows) + 1,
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
            "fields": self._make_empty_fields_map(t_entry),
        }
        if contradiction_p1_for_outcome is not None:
            new_inst["_regen_cause_contradiction_p1"] = contradiction_p1_for_outcome

        self.instance_rows.append(new_inst)
        self._inst_by_ident[new_id] = new_inst

        for anc in ancestors:
            if anc["status"] == "已完成":
                anc["status"] = "处理中"
            if hasattr(self, "_reconstruct_invalidated"):
                self._session_reconstructed.discard(anc["ident"])
                self._terminal_covered_cache.pop(anc["ident"], None)
                self._reconstruct_invalidated.add(anc["ident"])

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

        # 在发起任何重跑 AI 调用前，先沿活跃祖先链把受依赖波及的后序字段旧子节点同步作废并重置为待处理（落实 G2），
        # 并执行第 ③ 步将本次新置作废行的 voided_by 统一回填指向 new_id（保证后续任意 AI 调用期失败均满足 G2 与不变量 4/6）
        pre_level_records_by_anc = []
        child_whole_regenerated = True
        child_affected_fields = None
        origin_fid_in_parent = target_inst["parent_field"]
        for p_idx, p_inst in enumerate(ancestors):
            p_tp = tp_map[p_inst["type"]]
            level_records = OrderedDict()
            if p_idx == 0:
                level_records[origin_fid_in_parent] = "起点换绑"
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
                was_untouched_pending = (
                    cur_rec["status"] == "待处理"
                    and cur_rec.get("result") is None
                    and not cur_rec.get("items")
                )
                if not was_untouched_pending:
                    self._void_field_existing_children_for_propagation(
                        p_inst, f_after, prop_void_reason, newly_voided_rows, voided_by=new_id
                    )
                affected_fields.add(f_after)
                level_records[f_after] = "依赖传播"
            pre_level_records_by_anc.append((origin_fid_in_parent, affected_fields, level_records))
            child_whole_regenerated = False
            child_affected_fields = set(affected_fields)
            origin_fid_in_parent = p_inst["parent_field"]

        for r in newly_voided_rows:
            r["voided_by"] = new_id
            if hasattr(self, "_reconstruct_invalidated"):
                self._session_reconstructed.discard(r["ident"])
                self._terminal_covered_cache.pop(r["ident"], None)
                self._reconstruct_invalidated.discard(r["ident"])

        # 推进 C' 子树
        target_bound_params = params_by_inst[target_inst["ident"]]
        params_by_inst[new_id] = target_bound_params
        inject_map = (
            {fid: inject_prob_snap for fid in inject_fields}
            if (inject_prob_snap is not None and inject_fields)
            else None
        )
        try:
            self._advance_instance_by_mode(
                plan, tp_map, new_inst, target_bound_params, child_recurse_mode,
                model_instance, prompt_version, provider_info, script_slots,
                inject_problem_map=inject_map,
            )

            # 若本次由类型校验矛盾 p1 触发整实例重建，按 C' 类型校验终态更新 p1
            if contradiction_p1_for_outcome is not None and not new_inst.get("_regen_contradiction_failed"):
                tc_defs = t_entry.get("type_checks", ())
                tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
                any_deferred = any(
                    not self.is_type_check_ready(new_inst, t_entry, t_plan, target_bound_params, tcd, tcp)
                    for tcd, tcp in zip(tc_defs, tc_plans)
                )
                p1_id = contradiction_p1_for_outcome["problem_id"]
                if any_deferred:
                    self._append_step_internal(
                        eid, p1_id, "重新生成实例",
                        "已触发本实例重新生成，新实例存在未完结字段暂缓类型校验复核",
                    )
                else:
                    self._append_step_internal(eid, p1_id, "重新生成实例", "自动重试通过")
                    self._resolve_problem_internal(eid, p1_id, "自动解决")
        finally:
            new_inst.pop("_regen_cause_contradiction_p1", None)
            new_inst.pop("_regen_contradiction_failed", None)

        # 沿活跃祖先链逐层向上重跑受依赖传播字段与受影响校验复核
        regenerated_fields_out = []

        for anc_idx, (p_inst, (origin_fid_in_parent, affected_fields, level_records)) in enumerate(
            zip(ancestors, pre_level_records_by_anc)
        ):
            p_entry = self._get_composite_type_entry(p_inst["type"])
            p_tp = tp_map[p_inst["type"]]
            p_bound = params_by_inst[p_inst["ident"]]
            p_pos = self._derive_instance_position(p_inst)
            pf_def_map = {f["identifier"]: f for f in p_entry["fields"]}
            pf_plan_map = {f["identifier"]: f for f in p_tp["fields"]}

            # 复核 origin_fid_in_parent 上子实例落地完结后才判定的表达式或 {本字段.子字段} 延后自然语言 field_checks
            origin_fdef = pf_def_map[origin_fid_in_parent]
            if p_inst["fields"][origin_fid_in_parent]["status"] == "已确认":
                pre_nl_ats = set()
                for cd, cp in zip(
                    origin_fdef.get("field_checks", ()),
                    [c for c in p_tp["checks"] if c["kind"] == "字段校验" and c["field"] == origin_fid_in_parent],
                ):
                    if cp["form"] == "自然语言":
                        bps = _extract_nl_brace_paths(cd["content"])
                        if not any(s[0] == origin_fid_in_parent and len(s) >= 2 for _, s in bps):
                            pre_nl_ats.add(cp["at"])
                post_st, post_fail, _ = self.evaluate_post_landed_field_checks(
                    plan, p_inst, p_entry, p_tp, p_bound, origin_fdef,
                    skip_check_ats=pre_nl_ats,
                    model_instance=model_instance, prompt_version=prompt_version,
                    provider_info=provider_info, script_slots=script_slots,
                )
                if post_st == "fail":
                    self._record_and_hand_post_landed_composite_check_failure(
                        eid, f"{p_pos}/{origin_fid_in_parent}", post_fail
                    )

            origin_fo_idx = p_tp["field_order"].index(origin_fid_in_parent)

            # 按 S4 顺序重跑此前已标记依赖传播的后序字段
            for f_after in p_tp["field_order"][origin_fo_idx + 1:]:
                if level_records.get(f_after) != "依赖传播":
                    continue

                f_def = pf_def_map[f_after]
                f_plan = pf_plan_map[f_after]
                vk = f_plan["value_kind"]
                if vk not in ("内置值类型", "静态复合类型", "引用"):
                    continue
                if not self.are_field_dependencies_ready(p_inst, p_tp, tp_map, p_bound, f_after):
                    continue

                if f_def["quantity"] != "列表" and vk in ("内置值类型", "引用"):
                    self._run_single_value_or_ref_core(
                        plan, p_inst, p_entry, p_tp, p_bound, f_def, f_plan,
                        model_instance, prompt_version, provider_info, script_slots,
                    )
                elif f_def["quantity"] != "列表" and vk == "静态复合类型":
                    self._run_composite_field_core(
                        plan, tp_map, p_inst, p_entry, p_tp, p_bound, f_def,
                        enter_child=True, child_recurse_mode=child_recurse_mode,
                        model_instance=model_instance, prompt_version=prompt_version,
                        provider_info=provider_info, script_slots=script_slots,
                    )
                else:
                    self._run_list_field_core(
                        plan, tp_map, p_inst, p_entry, p_tp, p_bound, f_def, f_plan,
                        enter_children=True, child_recurse_mode=child_recurse_mode,
                        model_instance=model_instance, prompt_version=prompt_version,
                        provider_info=provider_info, script_slots=script_slots,
                    )

            # 按 S4 复核 P 上未重跑的 '已确认' 兄弟字段中引用了 affected_fields 的 field_checks
            for sib_f in p_tp["field_order"]:
                if sib_f in level_records or p_inst["fields"][sib_f]["status"] != "已确认":
                    continue
                sib_fdef = pf_def_map[sib_f]
                sib_cdefs = sib_fdef.get("field_checks", ())
                sib_cplans = [c for c in p_tp["checks"] if c["kind"] == "字段校验" and c["field"] == sib_f]
                target_ats = {
                    cp["at"]
                    for cd, cp in zip(sib_cdefs, sib_cplans)
                    if self._field_check_references_any(cd, cp, affected_fields)
                }
                if not target_ats:
                    continue
                fc_st, fc_fail, _ = self.evaluate_post_landed_field_checks(
                    plan, p_inst, p_entry, p_tp, p_bound, sib_fdef,
                    skip_check_ats=set(),
                    only_check_ats=target_ats,
                    model_instance=model_instance, prompt_version=prompt_version,
                    provider_info=provider_info, script_slots=script_slots,
                )
                if fc_st == "fail":
                    sib_pos = f"{p_pos}/{sib_f}"
                    prob = self._record_problem_internal(
                        eid, "不清楚", sib_pos, fc_fail["found_at"], fc_fail["judgment"]
                    )
                    step_msg = (
                        "相对时间先后无法确定，不自动重试，直接请用户确认"
                        if fc_fail["no_retry_rel_time"]
                        else "上层复核字段校验未通过，转交用户引导"
                    )
                    self._hand_problem_directly(eid, prob, "交给用户", step_msg, [sib_pos])
                    prev_affected_size = len(affected_fields)
                    affected_fields.add(sib_f)
                    # 若有依赖 sib_f 的已落地后序字段，按 S4 传递作废其旧子节点并重置回待处理
                    sib_fo_idx = p_tp["field_order"].index(sib_f)
                    sib_cascade = {sib_f}
                    for dep_f in p_tp["field_order"][sib_fo_idx + 1:]:
                        if any(
                            d["to_field"] == dep_f and d["from_kind"] == "字段" and d["from_field"] in sib_cascade
                            for d in p_tp["dependencies"]
                        ):
                            sib_cascade.add(dep_f)
                            drec = p_inst["fields"][dep_f]
                            if drec["status"] != "待处理" or drec.get("result") is not None or drec.get("items"):
                                self._void_field_existing_children_for_propagation(
                                    p_inst, dep_f, prop_void_reason, newly_voided_rows, voided_by=new_id
                                )
                                affected_fields.add(dep_f)
                                level_records[dep_f] = "依赖传播"
                    if len(affected_fields) > prev_affected_size and anc_idx + 1 < len(pre_level_records_by_anc):
                        self._propagate_incremental_affected_to_upper_ancestors(
                            ancestors,
                            pre_level_records_by_anc,
                            tp_map,
                            anc_idx + 1,
                            set(affected_fields),
                            prop_void_reason,
                            new_id,
                            newly_voided_rows,
                        )

            # 按 1..k 复核 P 上引用了 affected_fields 且满足判定时机与完结就绪的 type_checks
            p_tc_defs = p_entry.get("type_checks", ())
            p_tc_plans = [c for c in p_tp["checks"] if c["kind"] == "类型校验"]
            for tcd, tcp in zip(p_tc_defs, p_tc_plans):
                if not self._type_check_references_any(tcd, tcp, affected_fields):
                    continue
                if not self.is_type_check_ready(p_inst, p_entry, p_tp, p_bound, tcd, tcp):
                    continue
                tc_res = self.evaluate_single_ready_type_check(
                    plan, p_inst, p_entry, p_tp, p_bound, tcd, tcp,
                    model_instance, prompt_version, provider_info, script_slots,
                )
                if not tc_res["passed"]:
                    prob = self._record_problem_internal(
                        eid, tc_res["problem_kind"], p_pos, tc_res["found_at"], tc_res["judgment"]
                    )
                    inv_fids = tc_res["inv_fields"] or list(p_tp["field_order"])
                    inv_pos = [f"{p_pos}/{f}" for f in inv_fids]
                    step_msg = (
                        "相对时间先后无法确定，不自动重试，直接请用户确认"
                        if tc_res["problem_kind"] == "不清楚"
                        else "上层复核类型校验出现矛盾，不自动扩大重建范围，转交用户引导"
                    )
                    self._hand_problem_directly(eid, prob, "交给用户", step_msg, inv_pos)
                    break

            for fid_k in p_tp["field_order"]:
                if fid_k in level_records:
                    regenerated_fields_out.append(OrderedDict([
                        ("instance_id", p_inst["ident"]),
                        ("field", fid_k),
                        ("position", f"{p_pos}/{fid_k}"),
                        ("reason", level_records[fid_k]),
                        ("after_status", p_inst["fields"][fid_k]["status"]),
                    ]))

            child_whole_regenerated = False
            child_affected_fields = set(affected_fields)
            origin_fid_in_parent = p_inst["parent_field"]

        # ③ 第三步：按 run_instance.id ASC 统一回填 voided_by = new_id
        newly_voided_set = {id(r) for r in newly_voided_rows}
        voided_ids = []
        for row in self.instance_rows:
            if id(row) in newly_voided_set:
                row["voided_by"] = new_id
                voided_ids.append(row["ident"])

        return new_inst, voided_ids, regenerated_fields_out

    # =====================================================================
    # 公开第 7 层能力 5.2–5.6（unit.value_field .. unit.regenerate）
    # =====================================================================

    def _new_problems_slice(self, eid, prev_count):
        all_probs = self._problems_by_exec.get(eid, ())
        return [self._snapshot_problem(p) for p in all_probs[prev_count:]]

    def value_field(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "field", "fake_ai"),
            optional=("params", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② field -> ③ params -> ④ model_instance/prompt_version -> ⑤ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        fld = self._require_ident_lex(body["field"])
        if "params" in body:
            validate_params_layer2(body["params"])
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_IMMUTABLE -> ③ R6 内置拦截 -> ④ params 语义
        #        -> ⑤ FIELD_NOT_DECLARED -> FIELD_KIND_MISMATCH -> FIELD_NOT_PENDING
        #        -> ⑥ INSTANCE_MATERIAL_EMPTY -> ⑦ MODEL_INSTANCE_*
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]
        bound_params = self.validate_and_bind_params_layer3(eid, t_entry, t_plan, body.get("params"))

        f_def = next((f for f in t_entry["fields"] if f["identifier"] == fld), None)
        if f_def is None:
            return {"error": "FIELD_NOT_DECLARED"}
        f_plan = next(f for f in t_plan["fields"] if f["identifier"] == fld)
        if f_def["quantity"] not in ("必填", "可选") or f_plan["value_kind"] != "内置值类型":
            return {"error": "FIELD_KIND_MISMATCH"}
        if inst["fields"][fld]["status"] != "待处理":
            return {"error": "FIELD_NOT_PENDING"}
        if not inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_prob_count = len(self._problems_by_exec.get(eid, ()))

        deferred = self._run_single_value_or_ref_core(
            plan, inst, t_entry, t_plan, bound_params, f_def, f_plan,
            mi, pv, provider_info, script_slots,
        )
        return {"ok": OrderedDict([
            ("instance", self._snapshot_instance(inst)),
            ("deferred_checks", deferred),
            ("problems", self._new_problems_slice(eid, prev_prob_count)),
        ])}

    def composite_field(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "field", "fake_ai"),
            optional=("params", "enter_child", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② field -> ③ params -> ④ enter_child -> ⑤ model/prompt -> ⑥ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        fld = self._require_ident_lex(body["field"])
        if "params" in body:
            validate_params_layer2(body["params"])
        enter_child = True
        if "enter_child" in body:
            if not isinstance(body["enter_child"], bool):
                return {"error": "FORMAT_VALUE_INVALID"}
            enter_child = body["enter_child"]
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]
        bound_params = self.validate_and_bind_params_layer3(eid, t_entry, t_plan, body.get("params"))

        f_def = next((f for f in t_entry["fields"] if f["identifier"] == fld), None)
        if f_def is None:
            return {"error": "FIELD_NOT_DECLARED"}
        f_plan = next(f for f in t_plan["fields"] if f["identifier"] == fld)
        if f_def["quantity"] not in ("必填", "可选") or f_plan["value_kind"] != "静态复合类型":
            return {"error": "FIELD_KIND_MISMATCH"}
        if inst["fields"][fld]["status"] != "待处理":
            return {"error": "FIELD_NOT_PENDING"}
        if not self.are_field_dependencies_ready(inst, t_plan, tp_map, bound_params, fld):
            return {"error": "DEPENDENCY_NOT_READY"}
        if not inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_prob_count = len(self._problems_by_exec.get(eid, ()))

        child_inst, child_args_out, _, deferred, _ = self._run_composite_field_core(
            plan, tp_map, inst, t_entry, t_plan, bound_params, f_def,
            enter_child=enter_child,
            child_recurse_mode=("53_only" if enter_child else "none"),
            model_instance=mi, prompt_version=pv,
            provider_info=provider_info, script_slots=script_slots,
        )

        out = OrderedDict([("instance", self._snapshot_instance(inst))])
        if child_inst is not None:
            out["child_instance"] = self._snapshot_instance(child_inst)
            out["child_args"] = child_args_out
        out["deferred_checks"] = deferred
        out["problems"] = self._new_problems_slice(eid, prev_prob_count)
        return {"ok": out}

    def list_field(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "field", "fake_ai"),
            optional=("params", "enter_children", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② field -> ③ params -> ④ enter_children -> ⑤ model/prompt -> ⑥ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        fld = self._require_ident_lex(body["field"])
        if "params" in body:
            validate_params_layer2(body["params"])
        enter_children = True
        if "enter_children" in body:
            if not isinstance(body["enter_children"], bool):
                return {"error": "FORMAT_VALUE_INVALID"}
            enter_children = body["enter_children"]
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]
        bound_params = self.validate_and_bind_params_layer3(eid, t_entry, t_plan, body.get("params"))

        f_def = next((f for f in t_entry["fields"] if f["identifier"] == fld), None)
        if f_def is None:
            return {"error": "FIELD_NOT_DECLARED"}
        f_plan = next(f for f in t_plan["fields"] if f["identifier"] == fld)
        if f_def["quantity"] != "列表" or f_plan["value_kind"] not in ("内置值类型", "静态复合类型", "引用"):
            return {"error": "FIELD_KIND_MISMATCH"}
        if inst["fields"][fld]["status"] != "待处理":
            return {"error": "FIELD_NOT_PENDING"}
        if not self.are_field_dependencies_ready(inst, t_plan, tp_map, bound_params, fld):
            return {"error": "DEPENDENCY_NOT_READY"}
        if not inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_prob_count = len(self._problems_by_exec.get(eid, ()))

        is_comp_landed, child_insts, _, deferred, _ = self._run_list_field_core(
            plan, tp_map, inst, t_entry, t_plan, bound_params, f_def, f_plan,
            enter_children=enter_children,
            child_recurse_mode=("54_static" if enter_children else "none"),
            model_instance=mi, prompt_version=pv,
            provider_info=provider_info, script_slots=script_slots,
        )

        out = OrderedDict([("instance", self._snapshot_instance(inst))])
        if is_comp_landed:
            out["child_instances"] = [self._snapshot_instance(ci) for ci in child_insts]
        out["deferred_checks"] = deferred
        out["problems"] = self._new_problems_slice(eid, prev_prob_count)
        return {"ok": out}

    def ref_field(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "field", "fake_ai"),
            optional=("params", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② field -> ③ params -> ④ model/prompt -> ⑤ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        fld = self._require_ident_lex(body["field"])
        if "params" in body:
            validate_params_layer2(body["params"])
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]
        bound_params = self.validate_and_bind_params_layer3(eid, t_entry, t_plan, body.get("params"))

        f_def = next((f for f in t_entry["fields"] if f["identifier"] == fld), None)
        if f_def is None:
            return {"error": "FIELD_NOT_DECLARED"}
        f_plan = next(f for f in t_plan["fields"] if f["identifier"] == fld)
        if f_def["quantity"] not in ("必填", "可选") or f_plan["value_kind"] != "引用":
            return {"error": "FIELD_KIND_MISMATCH"}
        if inst["fields"][fld]["status"] != "待处理":
            return {"error": "FIELD_NOT_PENDING"}
        if not self.are_field_dependencies_ready(inst, t_plan, tp_map, bound_params, fld):
            return {"error": "DEPENDENCY_NOT_READY"}
        if not inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_prob_count = len(self._problems_by_exec.get(eid, ()))

        deferred = self._run_single_value_or_ref_core(
            plan, inst, t_entry, t_plan, bound_params, f_def, f_plan,
            mi, pv, provider_info, script_slots,
        )
        return {"ok": OrderedDict([
            ("instance", self._snapshot_instance(inst)),
            ("deferred_checks", deferred),
            ("problems", self._new_problems_slice(eid, prev_prob_count)),
        ])}

    def type_check(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "fake_ai"),
            optional=("params", "check_index", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② params -> ③ check_index -> ④ model/prompt -> ⑤ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        if "params" in body:
            validate_params_layer2(body["params"])
        chk_idx_arg = None
        if "check_index" in body:
            ci = body["check_index"]
            if not (isinstance(ci, int) and not isinstance(ci, bool) and 1 <= ci <= L.MAX_INT):
                return {"error": "FORMAT_VALUE_INVALID"}
            chk_idx_arg = ci
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_IMMUTABLE -> ③ R6 内置 -> ④ params
        #        -> ⑤ CHECK_NOT_DECLARED -> ⑥ INSTANCE_MATERIAL_EMPTY -> ⑦ MODEL_INSTANCE_*
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]
        bound_params = self.validate_and_bind_params_layer3(eid, t_entry, t_plan, body.get("params"))

        tc_defs = t_entry.get("type_checks", ())
        tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
        if chk_idx_arg is not None and chk_idx_arg > len(tc_defs):
            return {"error": "CHECK_NOT_DECLARED"}
        if not inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_prob_count = len(self._problems_by_exec.get(eid, ()))
        inst_pos = self._derive_instance_position(inst)

        indices_to_run = [chk_idx_arg] if chk_idx_arg is not None else list(range(1, len(tc_defs) + 1))
        check_results = []

        for idx1 in indices_to_run:
            tcd, tcp = tc_defs[idx1 - 1], tc_plans[idx1 - 1]
            cform = tcp["form"]
            if not self.is_type_check_ready(inst, t_entry, t_plan, bound_params, tcd, tcp):
                check_results.append(OrderedDict([
                    ("check_index", idx1),
                    ("at", tcp["at"]),
                    ("form", cform),
                    ("status", "暂缓"),
                ]))
                continue

            tc_res = self.evaluate_single_ready_type_check(
                plan, inst, t_entry, t_plan, bound_params, tcd, tcp,
                mi, pv, provider_info, script_slots,
            )
            if tc_res["passed"]:
                cr = OrderedDict([
                    ("check_index", idx1),
                    ("at", tcp["at"]),
                    ("form", cform),
                    ("status", "通过"),
                ])
                if "eval_result" in tc_res:
                    cr["eval_result"] = tc_res["eval_result"]
                check_results.append(cr)
                continue

            # 不通过：记录问题并按 5.5 单元契约处置
            p1 = self._record_problem_internal(
                eid, tc_res["problem_kind"], inst_pos, tc_res["found_at"], tc_res["judgment"]
            )
            p1_id = p1["problem_id"]

            if tc_res["problem_kind"] == "不清楚":
                inv_pos = [f"{inst_pos}/{f}" for f in (tc_res["inv_fields"] or t_plan["field_order"])]
                self._hand_problem_directly(
                    eid, p1, "交给用户", "相对时间先后无法确定，不自动重试，直接请用户确认", inv_pos
                )
                cr = OrderedDict([
                    ("check_index", idx1),
                    ("at", tcp["at"]),
                    ("form", cform),
                    ("status", "未通过（待引导）"),
                ])
                if "eval_result" in tc_res:
                    cr["eval_result"] = tc_res["eval_result"]
                cr["problem_id"] = p1_id
                check_results.append(cr)
                continue

            inv_fields = tc_res["inv_fields"]
            if not inv_fields:
                all_pos = [f"{inst_pos}/{f}" for f in t_plan["field_order"]]
                self._hand_problem_directly(
                    eid, p1, "交给用户",
                    "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                    all_pos,
                )
                cr = OrderedDict([
                    ("check_index", idx1),
                    ("at", tcp["at"]),
                    ("form", cform),
                    ("status", "未通过（待引导）"),
                ])
                if "eval_result" in tc_res:
                    cr["eval_result"] = tc_res["eval_result"]
                cr["problem_id"] = p1_id
                check_results.append(cr)
                continue

            if self.can_locally_reextract_unused_fields(inst, t_plan, inv_fields):
                resolved, retried_list = self.execute_local_reextract_for_contradiction(
                    plan, inst, t_entry, t_plan, bound_params,
                    p1, inv_fields, idx1,
                    mi, pv, provider_info, script_slots,
                )
                cr = OrderedDict([
                    ("check_index", idx1),
                    ("at", tcp["at"]),
                    ("form", cform),
                    ("status", "重试后通过" if resolved else "未通过（待引导）"),
                ])
                if "eval_result" in tc_res:
                    cr["eval_result"] = "成立" if (resolved and cform == "表达式") else tc_res["eval_result"]
                cr["problem_id"] = p1_id
                cr["retried_fields"] = retried_list
                cr["retry_resolved"] = resolved
                check_results.append(cr)
                continue

            # 5.5 单元其余情况（涉及字段已被下游使用，或涉及列表/复合字段）：暂时交给用户
            inv_pos = [f"{inst_pos}/{f}" for f in inv_fields]
            self._hand_problem_directly(
                eid, p1, "交给用户",
                "涉及字段已被使用或非单值字段，当前单元转交用户处理",
                inv_pos,
            )
            cr = OrderedDict([
                ("check_index", idx1),
                ("at", tcp["at"]),
                ("form", cform),
                ("status", "未通过（待引导）"),
            ])
            if "eval_result" in tc_res:
                cr["eval_result"] = tc_res["eval_result"]
            cr["problem_id"] = p1_id
            check_results.append(cr)

        return {"ok": OrderedDict([
            ("instance", self._snapshot_instance(inst)),
            ("check_results", check_results),
            ("problems", self._new_problems_slice(eid, prev_prob_count)),
        ])}

    def regenerate(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("target_instance_id", "trigger", "fake_ai"),
            optional=("reason", "previous_problem_id", "root_params", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① target_instance_id -> ② trigger -> ③ reason -> ④ previous_problem_id -> ⑤ root_params -> ⑥ model/prompt -> ⑦ fake_ai
        tid = self._require_inst_id_lex(body["target_instance_id"])
        trigger = body["trigger"]
        if not isinstance(trigger, str) or trigger not in ("显式重建", "类型校验矛盾"):
            return {"error": "FORMAT_VALUE_INVALID"}
        reason_arg = None
        if "reason" in body:
            if trigger == "类型校验矛盾":
                return {"error": "FORMAT_VALUE_INVALID"}
            if not INST._plain_text_ok(body["reason"]):
                return {"error": "FORMAT_VALUE_INVALID"}
            reason_arg = body["reason"]

        prev_pid = None
        if "previous_problem_id" in body:
            prev_pid, _ = self._require_prob_id_lex(body["previous_problem_id"])
        if "root_params" in body:
            validate_params_layer2(body["root_params"])
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_ALREADY_VOIDED -> ③ R6 内置
        #        -> ④ root_params -> ⑤ PROBLEM_NOT_FOUND & 问题配对 -> ⑥ INSTANCE_MATERIAL_EMPTY -> ⑦ MODEL_INSTANCE_*
        target_inst = self._find_composite_instance(tid)
        if target_inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if target_inst["voided"]:
            return {"error": "INSTANCE_ALREADY_VOIDED"}
        if target_inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = target_inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        params_by_inst = self.derive_bound_params_along_ancestors(target_inst, plan, body.get("root_params"))
        t_entry = self._get_composite_type_entry(target_inst["type"])
        t_plan = tp_map[target_inst["type"]]
        target_pos = self._derive_instance_position(target_inst)

        prev_prob_snap = None
        inject_fields = []
        contradiction_tc_idx1 = None

        if prev_pid is not None:
            prob_rec = self._find_problem_in_exec(eid, prev_pid)
            if prob_rec is None:
                return {"error": "PROBLEM_NOT_FOUND"}
            prev_prob_snap = self._snapshot_problem(prob_rec)

            if trigger == "类型校验矛盾":
                if (prev_prob_snap["position"] != target_pos
                        or prev_prob_snap["kind"] != "矛盾"
                        or "hand_to" in prev_prob_snap
                        or "outcome" in prev_prob_snap):
                    return {"error": "FORMAT_VALUE_INVALID"}
                inject_fields, contradiction_tc_idx1 = self._lookup_contradiction_involved_fields_from_problem(
                    target_inst, t_entry, t_plan, prev_prob_snap
                )
            else:
                # 显式重建传入 previous_problem_id
                if prev_prob_snap["kind"] not in BLOCKING_FILLING_PROBLEM_KINDS:
                    return {"error": "FORMAT_VALUE_INVALID"}
                p_pos = prev_prob_snap["position"]
                declared_fids = set(t_plan["field_order"])
                if p_pos == target_pos:
                    if prev_prob_snap["kind"] == "矛盾":
                        inject_fields, _ = self._lookup_contradiction_involved_fields_from_problem(
                            target_inst, t_entry, t_plan, prev_prob_snap
                        )
                    elif prev_prob_snap["kind"] == "遗漏":
                        inject_fields = self._lookup_omission_involved_fields_from_logs(target_inst, t_plan)
                    else:
                        inject_fields = []
                elif p_pos.startswith(target_pos + "/"):
                    rem = p_pos[len(target_pos) + 1:]
                    if "/" in rem or "[" in rem or rem not in declared_fids:
                        return {"error": "FORMAT_VALUE_INVALID"}
                    inject_fields = [rem]
                else:
                    return {"error": "FORMAT_VALUE_INVALID"}

        if not target_inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        if reason_arg is not None and len(reason_arg) > self._col_width("run_instance", "void_reason"):
            return {"error": "STORAGE_CONFLICT"}

        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_log_count = len(self.ai_call_logs)

        def _make_regen_response(regenerated_flag, new_tid_or_none, voided_ids_list, regen_fields_list):
            new_logs = self.ai_call_logs[prev_log_count:]
            hit_cnt = sum(1 for lg in new_logs if lg.get("cache_hit") is True and lg.get("status") == "SUCCESS")
            insts_out = [
                self._snapshot_instance(r)
                for r in self.instance_rows
                if r["node_kind"] == "COMPOSITE" and r["execution_id"] == eid
            ]
            probs_out = [self._snapshot_problem(p) for p in self._problems_by_exec.get(eid, ())]
            out = OrderedDict([("regenerated", regenerated_flag)])
            if regenerated_flag:
                out["new_target_instance_id"] = new_tid_or_none
            out["voided_ids"] = voided_ids_list
            out["regenerated_fields"] = regen_fields_list
            out["cache_hit_count"] = hit_cnt
            out["instances"] = insts_out
            out["problems"] = probs_out
            return {"ok": out}

        target_bound = params_by_inst[target_inst["ident"]]

        if trigger == "类型校验矛盾":
            if prev_prob_snap is None:
                # 现场按 1..k 判定 target_inst 的类型校验寻找首条不通过项
                tc_defs = t_entry.get("type_checks", ())
                tc_plans = [c for c in t_plan["checks"] if c["kind"] == "类型校验"]
                found_failure = None
                for idx1, (tcd, tcp) in enumerate(zip(tc_defs, tc_plans), 1):
                    if not self.is_type_check_ready(target_inst, t_entry, t_plan, target_bound, tcd, tcp):
                        continue
                    tc_res = self.evaluate_single_ready_type_check(
                        plan, target_inst, t_entry, t_plan, target_bound, tcd, tcp,
                        mi, pv, provider_info, script_slots,
                    )
                    if not tc_res["passed"]:
                        found_failure = (idx1, tc_res)
                        break

                if found_failure is None:
                    return _make_regen_response(False, None, [], [])

                idx1, tc_res = found_failure
                if target_inst["status"] == "已完成":
                    target_inst["status"] = "处理中"
                p1 = self._record_problem_internal(
                    eid, tc_res["problem_kind"], target_pos, tc_res["found_at"], tc_res["judgment"]
                )
                if tc_res["problem_kind"] == "不清楚":
                    inv_pos = [f"{target_pos}/{f}" for f in (tc_res["inv_fields"] or t_plan["field_order"])]
                    self._hand_problem_directly(
                        eid, p1, "交给用户", "相对时间先后无法确定，不自动重试，直接请用户确认", inv_pos
                    )
                    return _make_regen_response(False, None, [], [])

                prev_prob_snap = p1
                inject_fields = tc_res["inv_fields"]
                contradiction_tc_idx1 = idx1

            # 此时 prev_prob_snap 为未交出未完结的 '矛盾' 问题 p1
            if not inject_fields:
                if target_inst["status"] == "已完成":
                    target_inst["status"] = "处理中"
                all_pos = [f"{target_pos}/{f}" for f in t_plan["field_order"]]
                self._hand_problem_directly(
                    eid, prev_prob_snap, "交给用户",
                    "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                    all_pos,
                )
                return _make_regen_response(False, None, [], [])

            if self.can_locally_reextract_unused_fields(target_inst, t_plan, inject_fields):
                if target_inst["status"] == "已完成":
                    target_inst["status"] = "处理中"
                self.execute_local_reextract_for_contradiction(
                    plan, target_inst, t_entry, t_plan, target_bound,
                    prev_prob_snap, inject_fields, contradiction_tc_idx1,
                    mi, pv, provider_info, script_slots,
                )
                return _make_regen_response(False, None, [], [])

            start_void_reason = f"因问题 {prev_prob_snap['problem_id']} 重新生成"
            new_inst, voided_ids, regen_fields = self.execute_regenerate_core(
                plan, tp_map, target_inst, params_by_inst,
                start_void_reason=start_void_reason,
                inject_fields=inject_fields,
                inject_prob_snap=prev_prob_snap,
                contradiction_p1_for_outcome=prev_prob_snap,
                child_recurse_mode="56_with_type_check",
                model_instance=mi, prompt_version=pv,
                provider_info=provider_info, script_slots=script_slots,
            )
            return _make_regen_response(True, new_inst["ident"], voided_ids, regen_fields)

        # trigger == "显式重建"（保持原问题 steps/hand_to/outcome 一字不改）
        if reason_arg is not None:
            start_void_reason = reason_arg
        elif prev_prob_snap is not None:
            start_void_reason = f"因问题 {prev_prob_snap['problem_id']} 重新生成"
        else:
            start_void_reason = "显式重新生成"

        new_inst, voided_ids, regen_fields = self.execute_regenerate_core(
            plan, tp_map, target_inst, params_by_inst,
            start_void_reason=start_void_reason,
            inject_fields=inject_fields,
            inject_prob_snap=prev_prob_snap,
            contradiction_p1_for_outcome=None,
            child_recurse_mode="56_with_type_check",
            model_instance=mi, prompt_version=pv,
            provider_info=provider_info, script_slots=script_slots,
        )
        return _make_regen_response(True, new_inst["ident"], voided_ids, regen_fields)

    # =====================================================================
    # 6.1 缺失的异常修补：回查与推断（_run_lookup_chain_core 与 unit.lookup）
    # =====================================================================

    def _mat_pos_to_doc_interval(self, eid, pos_str):
        doc, mp = self._validate_material_in_exec(eid, pos_str)
        s = mp.get("start", 1)
        e = mp.get("end", doc["char_count"])
        return (doc["doc_no"], s, e)

    def _collect_occupied_sibling_intervals_on_path(self, eid, down_path):
        """收集 anc -> ... -> inst 向下路径各层复合列表中除本分支外其余活跃兄弟项已占用的 (doc_no, start, end) 区间。"""
        occupied = []
        for idx in range(len(down_path) - 1):
            p_node = down_path[idx]
            c_node = down_path[idx + 1]
            pf_name = c_node["parent_field"]
            pf_rec = p_node["fields"][pf_name]
            if pf_rec["quantity"] != "列表":
                continue
            for it in pf_rec["items"]:
                if it.get("child_instance_id") == c_node["ident"] or it.get("item_id") == c_node["ident"]:
                    continue
                for mp_str in it["source"]["materials"]:
                    occupied.append(self._mat_pos_to_doc_interval(eid, mp_str))
                if it["value_kind"] == "下层实例":
                    sib_inst = self._find_composite_instance(it["child_instance_id"])
                    if sib_inst is not None and not sib_inst["voided"]:
                        for m in sib_inst["materials"]:
                            occupied.append(self._mat_pos_to_doc_interval(eid, m["position"]))
        return occupied

    def _walk_inst_segs_to_field_position(self, start_inst, segs):
        cur = start_inst
        for s in segs[:-1]:
            if cur is None or cur["node_kind"] != "COMPOSITE" or cur["voided"]:
                return None
            er = cur["fields"].get(s, {}).get("result")
            if er is None:
                return None
            if er["value_kind"] in ("下层实例", "定义数据"):
                cur = self._find_composite_instance(er["child_instance_id"])
            elif er["value_kind"] == "引用":
                cur, _ = self._chase_ref_to_ultimate_row(
                    self._find_any_instance(er["ref_target_id"]), require_active=True
                )
            else:
                return None
        if cur is None or cur["node_kind"] != "COMPOSITE" or cur["voided"]:
            return None
        last_f = segs[-1]
        if last_f not in cur["fields"]:
            return None
        return f"{self._derive_instance_position(cur)}/{last_f}"

    def _trace_param_basis_positions(self, cur_inst, cur_pid, bound_params_or_none, tail_segs=()):
        """沿活跃父传参链逆向追溯依据参数对应的源实例位置列表（纯字面量参数返回 []）。"""
        if cur_inst["parent_instance_id"] is not None:
            p_inst = self._find_composite_instance(cur_inst["parent_instance_id"])
            if p_inst is not None and not p_inst["voided"] and p_inst["type"] not in INST.R6_BUILTIN_COMPOSITES:
                p_entry = self._get_composite_type_entry(p_inst["type"])
                pf_def = next(
                    (f for f in p_entry["fields"] if f["identifier"] == cur_inst["parent_field"]),
                    None,
                )
                if pf_def is not None:
                    arg_map = {a["param"]: a["value"] for a in pf_def.get("arguments", ())}
                    if cur_pid in arg_map:
                        ast = S.arg_value(arg_map[cur_pid])["ok"]
                        if "literal" in ast:
                            return []
                        segs = list(ast["name"]) + list(tail_segs)
                        if segs[0].startswith("$"):
                            return self._trace_param_basis_positions(
                                p_inst, segs[0][1:], None, tuple(segs[1:])
                            )
                        pos = self._walk_inst_segs_to_field_position(p_inst, segs)
                        return [pos] if pos is not None else []

        if bound_params_or_none is None or cur_pid not in bound_params_or_none:
            return []
        bp = bound_params_or_none[cur_pid]
        if bp["passing_mode"] == "按引用":
            if tail_segs:
                return []
            out = []
            for iid in bp["item_ids"]:
                r_row = self._find_any_instance(iid)
                if r_row is not None and not r_row["voided"]:
                    out.append(self._derive_instance_position(r_row))
            return out
        vd = bp["val_data"]
        if vd["vkind"] == "inst_comp":
            c_inst = self._find_composite_instance(vd["instance_id"])
            if c_inst is None or c_inst["voided"]:
                return []
            if not tail_segs:
                return [self._derive_instance_position(c_inst)]
            pos = self._walk_inst_segs_to_field_position(c_inst, list(tail_segs))
            return [pos] if pos is not None else []
        if vd["vkind"] == "comp_list" and not tail_segs:
            out = []
            for x in vd["items"]:
                if x["vkind"] == "inst_comp":
                    c_inst = self._find_composite_instance(x["instance_id"])
                    if c_inst is not None and not c_inst["voided"]:
                        out.append(self._derive_instance_position(c_inst))
            return out
        return []

    def _resolve_inference_basis_positions(self, inst, type_entry, bound_params, basis_field_names):
        """将 '推断' 输出的中文 basis_fields 按顺序逆向映射为去重保序的 basis_positions。"""
        inst_pos = self._derive_instance_position(inst)
        field_by_name = {f["name"]: f["identifier"] for f in type_entry["fields"]}
        param_by_name = {p["name"]: p["identifier"] for p in type_entry.get("params", ())}
        positions = []
        for bname in basis_field_names:
            if bname in field_by_name:
                positions.append(f"{inst_pos}/{field_by_name[bname]}")
            elif bname in param_by_name:
                pid = param_by_name[bname]
                positions.extend(self._trace_param_basis_positions(inst, pid, bound_params))
        return _dedup_preserve_order(positions)

    def _run_lookup_chain_core(
        self,
        plan,
        tp_map,
        inst,
        type_entry,
        type_plan,
        bound_params,
        field_def,
        field_plan,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
        initial_prev_problem=None,
    ):
        """执行规范第五章第 5 节单值必填内置值字段 / 单值必填引用字段完整三步查找链（本实例 -> 逐层回查 -> 单次推断）。
        返回 (resolution, deferred_checks)，其中 resolution 取 '原文' | '用户补充' | '原文（回查）' | '推断' | '待引导'。
        """
        eid = inst["execution_id"]
        fid = field_def["identifier"]
        fname = field_def["name"]
        is_ref = ("ref_target" in field_def)
        fill_mode = field_plan["fill_mode"]
        retry_action = "重新选择" if fill_mode == "选择" else "重新抽取"
        inst_pos = self._derive_instance_position(inst)
        field_pos = f"{inst_pos}/{fid}"
        f_def_map = {f["identifier"]: f for f in type_entry["fields"]}

        # 被引用目标列表已确认但为 0 项空列表时，直接记 '缺失' 交用户（不调 AI、不回查、不推断）
        ref_candidates = None
        if is_ref:
            ref_candidates = self._get_ref_target_candidates(inst, type_entry, field_def, bound_params)
            if len(ref_candidates) == 0:
                p_miss = self._record_problem_internal(
                    eid,
                    "缺失",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "未找到"),
                        ("reason", f"被引用目标列表为空，无法填写必填引用字段{fname}"),
                    ]),
                )
                self._hand_problem_directly(
                    eid, p_miss, "交给用户", "本实例素材未找到内容，转交用户引导补充", [field_pos]
                )
                return "待引导", []

        def _build_gen_input_on_mats(mat_texts, prev_prob=None):
            if fill_mode == "选择":
                if is_ref:
                    opts = [
                        OrderedDict([("key", str(idx)), ("label", lbl)])
                        for idx, (_, lbl) in enumerate(ref_candidates, 1)
                    ]
                else:
                    opts = self._get_value_select_options(field_def)
                inp = OrderedDict([
                    ("materials", mat_texts),
                    ("field", OrderedDict([
                        ("name", fname),
                        ("description", field_def["description"]),
                    ])),
                    ("options", opts),
                ])
                ck = "选择"
            else:
                inp = OrderedDict([
                    ("materials", mat_texts),
                    ("field", OrderedDict([
                        ("name", fname),
                        ("description", field_def["description"]),
                        ("type", OrderedDict([("base", field_def["type"])])),
                    ])),
                    ("params", self._build_params_for_extract(type_entry, bound_params)),
                    ("prior_fields", self._build_prior_fields_for_extract(inst, type_entry, type_plan, fid)),
                ])
                ck = "抽取"
            if prev_prob is not None:
                inp["previous_problem"] = self.project_previous_problem(prev_prob)
            return ck, inp

        def _extract_cand_from_gen_out(gen_out):
            if is_ref:
                sel_idx = int(gen_out["selected"])
                return "ref", ref_candidates[sel_idx - 1][0]
            if fill_mode == "选择":
                return "literal", gen_out["selected"]
            return "literal", gen_out["value"]

        def _validate_candidate_value(cand_kind, cand_val, cand_quote, ev_for_type_err, nl_scope=None):
            if cand_kind == "literal" and not INST._valid_builtin_literal_value(
                field_def["type"], cand_val, allow_quotes=False
            ):
                return "fail", {
                    "found_at": OrderedDict([("kind", "核验"), ("name", "类型检查")]),
                    "judgment": OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "类型不符"),
                        ("evidence", list(ev_for_type_err)),
                        ("reason", "提取内容不符合目标值类型的规范字面量写法"),
                    ]),
                    "no_retry_rel_time": False,
                }
            return self._check_single_value_or_ref_field_checks(
                plan, inst, type_entry, type_plan, bound_params, field_def,
                cand_kind, cand_val, cand_quote,
                model_instance, prompt_version, provider_info, script_slots,
                nl_locate_scope=nl_scope,
            )

        def _write_confirmed_value(cand_kind, cand_val, source_obj):
            if cand_kind == "literal":
                er_body = OrderedDict([
                    ("value_kind", "字面量"),
                    ("value", cand_val),
                    ("source", source_obj),
                    ("status", "已确认"),
                ])
            else:
                er_body = OrderedDict([
                    ("value_kind", "引用"),
                    ("ref_target_id", cand_val),
                    ("source", source_obj),
                    ("status", "已确认"),
                ])
            put_res = self.put_field({
                "instance_id": inst["ident"],
                "field": fid,
                "status": "已确认",
                "result": er_body,
            })
            if "error" in put_res:
                raise M.Bad(put_res["error"])

        # ---------- 第 1 步：本实例素材提取 / 选择 ----------
        prev_prob_snap = initial_prev_problem
        p1_for_retry = None
        p_cur = None

        for attempt in range(2):
            is_retry_round = (attempt == 1)
            mat_positions = self._instance_material_positions(inst)
            mat_texts = self._instance_material_texts(inst)
            ck, ai_inp = _build_gen_input_on_mats(mat_texts, prev_prob=prev_prob_snap)
            ai_out, loc_info, _ = self._invoke_unit_ai(
                inst, ck, fid, ai_inp, mat_positions,
                model_instance, prompt_version, provider_info, script_slots,
            )

            if ai_out["found"] is False:
                p_cur = self._record_problem_internal(
                    eid,
                    "缺失",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "抽取查找")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "未找到"),
                        ("reason", f"本实例素材中未找到字段{fname}的内容"),
                    ]),
                    cause_problem_id=(p1_for_retry["problem_id"] if is_retry_round else None),
                )
                if is_retry_round and p1_for_retry is not None:
                    self._append_step_internal(
                        eid,
                        p1_for_retry["problem_id"],
                        retry_action,
                        f"自动重试未解决，引出问题 {p_cur['problem_id']}",
                    )
                break

            located_pos = loc_info["pos"]
            quote_text = ai_out["quote"]
            cand_kind, cand_val = _extract_cand_from_gen_out(ai_out)
            chk_st, chk_payload = _validate_candidate_value(
                cand_kind, cand_val, quote_text, [located_pos]
            )
            if chk_st == "ok":
                src_kind = self._normal_extract_source_kind(eid, [located_pos])
                _write_confirmed_value(
                    cand_kind,
                    cand_val,
                    OrderedDict([("kind", src_kind), ("materials", [located_pos])]),
                )
                if p1_for_retry is not None:
                    self._append_step_internal(eid, p1_for_retry["problem_id"], retry_action, "自动重试通过")
                    self._resolve_problem_internal(eid, p1_for_retry["problem_id"], "自动解决")
                return src_kind, chk_payload

            prob = self._record_problem_internal(
                eid,
                "不清楚",
                field_pos,
                chk_payload["found_at"],
                chk_payload["judgment"],
                cause_problem_id=(p1_for_retry["problem_id"] if is_retry_round else None),
            )
            if not is_retry_round and chk_payload["no_retry_rel_time"]:
                self._hand_problem_directly(
                    eid,
                    prob,
                    "交给用户",
                    "相对时间先后无法确定，不自动重试，直接请用户确认",
                    [field_pos],
                )
                return "待引导", []
            if not is_retry_round:
                p1_for_retry = prob
                prev_prob_snap = prob
                continue
            self._finalize_retry_failure_chain(
                eid, p1_for_retry["problem_id"], retry_action, prob, [field_pos]
            )
            return "待引导", []

        assert p_cur is not None

        # ---------- 第 2 步：沿活跃祖先链自近向远逐层回查 ----------
        chain_up = [inst]
        cur_pid = inst["parent_instance_id"]
        while cur_pid is not None:
            p_row = self._find_composite_instance(cur_pid)
            if p_row is None or p_row["voided"] or p_row["type"] in INST.R6_BUILTIN_COMPOSITES:
                break
            chain_up.append(p_row)
            cur_pid = p_row["parent_instance_id"]

        for anc_depth in range(1, len(chain_up)):
            anc = chain_up[anc_depth]
            anc_pos = self._derive_instance_position(anc)
            anc_mat_positions = self._instance_material_positions(anc)

            # 微契约 ①：祖先无素材时跳过该层 AI 调用直接继续向上
            if not anc_mat_positions:
                self._append_step_internal(
                    eid, p_cur["problem_id"], "回查", f"祖先实例 {anc_pos} 无素材，跳过该层回查"
                )
                continue

            anc_mat_texts = self._instance_material_texts(anc)
            ck, lk_inp = _build_gen_input_on_mats(anc_mat_texts, prev_prob=None)
            lk_out, lk_loc, _ = self._invoke_unit_ai(
                inst, ck, fid, lk_inp, anc_mat_positions,
                model_instance, prompt_version, provider_info, script_slots,
                allow_ambiguous_lookback_quote=True,
            )

            if lk_out["found"] is False:
                self._append_step_internal(
                    eid, p_cur["problem_id"], "回查", f"在祖先实例 {anc_pos} 素材中未找到"
                )
                continue

            matched_positions = lk_loc["matched_positions"]
            cand_quote = lk_out["quote"]

            # 回查核验 ①：唯一（机械）
            if len(matched_positions) >= 2:
                p_next = self._record_problem_internal(
                    eid,
                    "来源不成立",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "回查核验")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "不唯一"),
                        ("evidence", list(matched_positions)),
                        ("reason", f"回查引文在祖先实例 {anc_pos} 素材中出现多处，无法唯一定位"),
                    ]),
                    cause_problem_id=p_cur["problem_id"],
                )
                self._append_step_internal(
                    eid,
                    p_cur["problem_id"],
                    "回查",
                    f"在祖先实例 {anc_pos} 回查引文不唯一，引出问题 {p_next['problem_id']}",
                )
                p_cur = p_next
                continue

            cand_pos = matched_positions[0]
            cand_doc_no, cand_s, cand_e = self._mat_pos_to_doc_interval(eid, cand_pos)

            # 回查核验 ②：未被占用（机械）
            down_path = list(reversed(chain_up[: anc_depth + 1]))
            occupied_ivs = self._collect_occupied_sibling_intervals_on_path(eid, down_path)
            is_occupied = any(
                occ_doc == cand_doc_no and max(cand_s, occ_s) <= min(cand_e, occ_e)
                for occ_doc, occ_s, occ_e in occupied_ivs
            )
            if is_occupied:
                p_next = self._record_problem_internal(
                    eid,
                    "来源不成立",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "回查核验")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "已被占用"),
                        ("evidence", [cand_pos]),
                        ("reason", f"回查出处在祖先实例 {anc_pos} 下已被兄弟列表项占用"),
                    ]),
                    cause_problem_id=p_cur["problem_id"],
                )
                self._append_step_internal(
                    eid,
                    p_cur["problem_id"],
                    "回查",
                    f"在祖先实例 {anc_pos} 回查出处已被兄弟项占用，引出问题 {p_next['problem_id']}",
                )
                p_cur = p_next
                continue

            # 回查核验 ③：归属（AI，微契约 ②）
            filled_fields = [
                OrderedDict([
                    ("name", f_def_map[ofid]["name"]),
                    ("value", self.encode_instance_field_for_ai(inst, ofid)),
                ])
                for ofid in type_plan["field_order"]
                if is_field_value_ready(self, inst, ofid)
            ]
            nearest_list_child = next(
                (chain_up[d] for d in range(0, anc_depth) if chain_up[d]["item_seq"] is not None),
                None,
            )
            sibling_items = []
            if nearest_list_child is not None:
                list_parent = self._find_composite_instance(nearest_list_child["parent_instance_id"])
                pf_items = list_parent["fields"][nearest_list_child["parent_field"]]["items"]
                for it in pf_items:
                    if it["value_kind"] != "下层实例" or it["child_instance_id"] == nearest_list_child["ident"]:
                        continue
                    sib_inst = self._find_composite_instance(it["child_instance_id"])
                    if sib_inst is None or sib_inst["voided"]:
                        continue
                    sib_entry = self._get_composite_type_entry(sib_inst["type"])
                    sib_tp = tp_map[sib_inst["type"]]
                    sib_fmap = {f["identifier"]: f for f in sib_entry["fields"]}
                    sib_fields = [
                        OrderedDict([
                            ("name", sib_fmap[sfid]["name"]),
                            ("value", self.encode_instance_field_for_ai(sib_inst, sfid)),
                        ])
                        for sfid in sib_tp["field_order"]
                        if is_field_value_ready(self, sib_inst, sfid)
                    ]
                    sibling_items.append(OrderedDict([("fields", sib_fields)]))

            attr_inp = OrderedDict([
                ("filled_fields", filled_fields),
                ("candidate_quote", cand_quote),
                ("sibling_items", sibling_items),
            ])
            attr_out, _, _ = self._invoke_unit_ai(
                inst, "回查核验（归属）", fid, attr_inp, anc_mat_positions,
                model_instance, prompt_version, provider_info, script_slots,
            )
            if attr_out["conclusion"] == "否":
                p_next = self._record_problem_internal(
                    eid,
                    "来源不成立",
                    field_pos,
                    OrderedDict([("kind", "核验"), ("name", "回查核验")]),
                    OrderedDict([
                        ("kind", "判断"),
                        ("conclusion", "归属不符"),
                        ("evidence", [cand_pos]),
                        ("reason", attr_out["reason"]),
                    ]),
                    cause_problem_id=p_cur["problem_id"],
                )
                self._append_step_internal(
                    eid,
                    p_cur["problem_id"],
                    "回查",
                    f"在祖先实例 {anc_pos} 回查归属核验未通过，引出问题 {p_next['problem_id']}",
                )
                p_cur = p_next
                continue

            # 三项回查核验通过 -> 字面量类型检查与即时字段校验（微契约 ④ 前半）
            cand_kind, cand_val = _extract_cand_from_gen_out(lk_out)
            union_nl_scope = _dedup_preserve_order(
                self._instance_material_positions(inst) + [cand_pos]
            )
            chk_st, chk_payload = _validate_candidate_value(
                cand_kind, cand_val, cand_quote, [cand_pos], nl_scope=union_nl_scope
            )
            if chk_st == "fail":
                p_next = self._record_problem_internal(
                    eid,
                    "不清楚",
                    field_pos,
                    chk_payload["found_at"],
                    chk_payload["judgment"],
                    cause_problem_id=p_cur["problem_id"],
                )
                self._append_step_internal(
                    eid,
                    p_cur["problem_id"],
                    "回查",
                    f"在祖先实例 {anc_pos} 回查内容未通过类型或字段校验，引出问题 {p_next['problem_id']}",
                )
                p_cur = p_next
                continue

            # 回查采纳：并入素材（若尚未存在）、落库原文（回查）、结案 p_cur 并上报派发不足
            if cand_pos not in self._instance_material_positions(inst):
                am_res = self.append_material({
                    "instance_id": inst["ident"],
                    "position": cand_pos,
                    "source": "回查并入",
                })
                if "error" in am_res:
                    raise M.Bad(am_res["error"])
            _write_confirmed_value(
                cand_kind,
                cand_val,
                OrderedDict([("kind", "原文（回查）"), ("materials", [cand_pos])]),
            )
            self._append_step_internal(
                eid,
                p_cur["problem_id"],
                "回查",
                f"在祖先实例 {anc_pos} 回查并通过核验，已并入素材采用",
            )
            self._resolve_problem_internal(eid, p_cur["problem_id"], "自动解决")
            self._record_problem_internal(
                eid,
                "派发不足",
                field_pos,
                OrderedDict([("kind", "核验"), ("name", "回查核验")]),
                OrderedDict([
                    ("kind", "判断"),
                    ("conclusion", "派发不足"),
                    ("evidence", [cand_pos]),
                    ("reason", f"本实例所需素材留在祖先实例 {anc_pos} 未向下派发"),
                ]),
                cause_problem_id=p_cur["problem_id"],
            )
            return "原文（回查）", chk_payload

        # ---------- 第 3 步：单次推断与推断核验（微契约 ③ 与 ④ 后半） ----------
        inf_params = self._build_params_for_extract(type_entry, bound_params)
        inf_priors = [
            OrderedDict([
                ("name", f_def_map[ofid]["name"]),
                ("value", self.encode_instance_field_for_ai(inst, ofid)),
            ])
            for ofid in type_plan["field_order"]
            if ofid != fid and is_field_value_ready(self, inst, ofid)
        ]
        encoded_by_name = {
            item["name"]: item["value"]
            for item in (inf_params + inf_priors)
        }

        inst_mat_positions = self._instance_material_positions(inst)
        inst_mat_texts = self._instance_material_texts(inst)
        if fill_mode == "选择":
            if is_ref:
                opts = [
                    OrderedDict([("key", str(idx)), ("label", lbl)])
                    for idx, (_, lbl) in enumerate(ref_candidates, 1)
                ]
            else:
                opts = self._get_value_select_options(field_def)
            inf_inp = OrderedDict([
                ("materials", inst_mat_texts),
                ("field", OrderedDict([
                    ("name", fname),
                    ("description", field_def["description"]),
                ])),
                ("options", opts),
                ("params", inf_params),
                ("prior_fields", inf_priors),
            ])
        else:
            inf_inp = OrderedDict([
                ("materials", inst_mat_texts),
                ("field", OrderedDict([
                    ("name", fname),
                    ("description", field_def["description"]),
                    ("type", OrderedDict([("base", field_def["type"])])),
                ])),
                ("params", inf_params),
                ("prior_fields", inf_priors),
            ])

        inf_out, inf_loc, _ = self._invoke_unit_ai(
            inst, "推断", fid, inf_inp, inst_mat_positions,
            model_instance, prompt_version, provider_info, script_slots,
        )
        if inf_out["found"] is False:
            self._append_step_internal(
                eid, p_cur["problem_id"], "推断", "本实例现有素材与字段无法推断出该字段的值"
            )
            self._append_step_internal(
                eid, p_cur["problem_id"], "交给用户", "回查与推断均未找到内容，转交用户引导补充"
            )
            self._resolve_problem_internal(
                eid, p_cur["problem_id"], "交给用户", involved_fields=[field_pos]
            )
            return "待引导", []

        ev_positions = inf_loc["evidence_positions"]
        cand_kind, cand_val = _extract_cand_from_gen_out(inf_out)
        if is_ref:
            inferred_value_for_verify = ref_candidates[int(inf_out["selected"]) - 1][1]
        else:
            inferred_value_for_verify = cand_val

        verify_bfs = [
            OrderedDict([
                ("name", bname),
                ("value", copy.deepcopy(encoded_by_name[bname])),
            ])
            for bname in inf_out["basis_fields"]
        ]
        vinf_inp = OrderedDict([
            ("field", OrderedDict([
                ("name", fname),
                ("description", field_def["description"]),
            ])),
            ("inferred_value", inferred_value_for_verify),
            ("basis_fields", verify_bfs),
            ("evidence_quotes", list(inf_out["evidence_quotes"])),
            ("reasoning", inf_out["reasoning"]),
        ])
        vinf_out, _, _ = self._invoke_unit_ai(
            inst, "推断核验", fid, vinf_inp, inst_mat_positions,
            model_instance, prompt_version, provider_info, script_slots,
        )
        if vinf_out["conclusion"] == "否":
            p_next = self._record_problem_internal(
                eid,
                "来源不成立",
                field_pos,
                OrderedDict([("kind", "核验"), ("name", "推断核验")]),
                OrderedDict([
                    ("kind", "判断"),
                    ("conclusion", "推断不成立"),
                    ("evidence", list(ev_positions)),
                    ("reason", vinf_out["reason"]),
                ]),
                cause_problem_id=p_cur["problem_id"],
            )
            self._append_step_internal(
                eid,
                p_cur["problem_id"],
                "推断",
                f"推断未通过核验，引出问题 {p_next['problem_id']}",
            )
            self._hand_problem_directly(
                eid, p_next, "交给用户", "推断结果未通过核验，转交用户引导补充", [field_pos]
            )
            return "待引导", []

        # 推断核验通过 -> 字面量类型检查与即时字段校验（不做二次推断）
        chk_st, chk_payload = _validate_candidate_value(
            cand_kind,
            cand_val,
            inf_out["evidence_quotes"][0],
            ev_positions,
            nl_scope=None,
        )
        if chk_st == "fail":
            p_next = self._record_problem_internal(
                eid,
                "不清楚",
                field_pos,
                chk_payload["found_at"],
                chk_payload["judgment"],
                cause_problem_id=p_cur["problem_id"],
            )
            self._append_step_internal(
                eid,
                p_cur["problem_id"],
                "推断",
                f"推断值未通过类型或字段校验，引出问题 {p_next['problem_id']}",
            )
            step_msg = (
                "相对时间先后无法确定，不自动重试，直接请用户确认"
                if chk_payload["no_retry_rel_time"]
                else "推断值未通过类型或字段校验，不二次推断，转交用户引导"
            )
            self._hand_problem_directly(eid, p_next, "交给用户", step_msg, [field_pos])
            return "待引导", []

        basis_positions = self._resolve_inference_basis_positions(
            inst, type_entry, bound_params, inf_out["basis_fields"]
        )
        _write_confirmed_value(
            cand_kind,
            cand_val,
            OrderedDict([
                ("kind", "推断"),
                ("basis_positions", basis_positions),
                ("materials", list(ev_positions)),
            ]),
        )
        self._append_step_internal(
            eid, p_cur["problem_id"], "推断", "推断并通过核验，已采用推断值"
        )
        self._resolve_problem_internal(eid, p_cur["problem_id"], "自动解决")
        return "推断", chk_payload

    def lookup(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "field", "fake_ai"),
            optional=("params", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② field -> ③ params -> ④ model_instance/prompt_version -> ⑤ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        fld = self._require_ident_lex(body["field"])
        if "params" in body:
            validate_params_layer2(body["params"])
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_IMMUTABLE -> ③ R6 内置拦截 -> ④ params 语义
        #        -> ⑤ FIELD_NOT_DECLARED -> ⑥ FIELD_KIND_MISMATCH -> ⑦ FIELD_NOT_PENDING
        #        -> ⑧ DEPENDENCY_NOT_READY -> ⑨ INSTANCE_MATERIAL_EMPTY -> ⑩ MODEL_INSTANCE_*
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]

        if "params" in body or inst["parent_instance_id"] is None:
            bound_params = self.validate_and_bind_params_layer3(eid, t_entry, t_plan, body.get("params"))
        else:
            # 省略 params 且目标为非根活跃子实例时，若活跃根无未绑定必填参数且上层传参就绪则自动沿祖先链推导
            try:
                chain_anc = []
                cur_a = inst
                while cur_a is not None:
                    chain_anc.append(cur_a)
                    pid_a = cur_a["parent_instance_id"]
                    cur_a = self._find_composite_instance(pid_a) if pid_a is not None else None
                chain_anc.reverse()
                root_a = chain_anc[0]
                if root_a["voided"] or root_a["parent_instance_id"] is not None:
                    raise M.Bad("PARAM_BINDING_INVALID")
                params_by_inst = {
                    root_a["ident"]: self.validate_and_bind_params_layer3(
                        eid,
                        self._get_composite_type_entry(root_a["type"]),
                        tp_map[root_a["type"]],
                        None,
                    )
                }
                for a_idx in range(len(chain_anc) - 1):
                    pa = chain_anc[a_idx]
                    ca = chain_anc[a_idx + 1]
                    pa_tp = tp_map[pa["type"]]
                    if not self.are_field_dependencies_ready(
                        pa, pa_tp, tp_map, params_by_inst[pa["ident"]], ca["parent_field"]
                    ):
                        raise M.Bad("PARAM_BINDING_INVALID")
                    pa_entry = self._get_composite_type_entry(pa["type"])
                    pf_def = next(f for f in pa_entry["fields"] if f["identifier"] == ca["parent_field"])
                    ca_bound, _ = self.compute_child_arguments(
                        pa, pa_entry, params_by_inst[pa["ident"]], pf_def, tp_map[ca["type"]]
                    )
                    params_by_inst[ca["ident"]] = ca_bound
                bound_params = params_by_inst[inst["ident"]]
            except M.Bad:
                bound_params = self.validate_and_bind_params_layer3(eid, t_entry, t_plan, None)

        f_def = next((f for f in t_entry["fields"] if f["identifier"] == fld), None)
        if f_def is None:
            return {"error": "FIELD_NOT_DECLARED"}
        f_plan = next(f for f in t_plan["fields"] if f["identifier"] == fld)
        if f_def["quantity"] != "必填" or f_plan["value_kind"] not in ("内置值类型", "引用"):
            return {"error": "FIELD_KIND_MISMATCH"}
        if inst["fields"][fld]["status"] != "待处理":
            return {"error": "FIELD_NOT_PENDING"}
        if not self.are_field_dependencies_ready(inst, t_plan, tp_map, bound_params, fld):
            return {"error": "DEPENDENCY_NOT_READY"}
        if not inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_prob_count = len(self._problems_by_exec.get(eid, ()))

        resolution, deferred = self._run_lookup_chain_core(
            plan, tp_map, inst, t_entry, t_plan, bound_params, f_def, f_plan,
            mi, pv, provider_info, script_slots,
        )
        return {"ok": OrderedDict([
            ("instance", self._snapshot_instance(inst)),
            ("resolution", resolution),
            ("deferred_checks", deferred),
            ("problems", self._new_problems_slice(eid, prev_prob_count)),
        ])}


# =====================================================================
# 第 C 级运行态：ReconRuntime（计划 5.8 unit.reconstruct 及第 8 层 run.execute/resume）
# =====================================================================

class ReconRuntime(UnitAiRuntime):
    """阶段 5 第 C 级运行态（V5–V13）：在 UnitAiRuntime 之上管理 run_unassigned 表、双向消去、根守卫上报与 5.8 完结流转。"""

    def _allowed_state_keys(self):
        return super()._allowed_state_keys() | {"unassigned"}

    def _load_state(self, state, capability=None, state_present=False):
        self.unassigned_rows = []
        self._terminal_covered_cache = {}   # inst_ident -> {field_ident: [(doc_no, start, end), ...]}
        self._session_reconstructed = set()  # 本次调用已完成最新终态轮还原检查的 inst_ident
        self._reconstruct_invalidated = set()  # 因下层重生成需重新判定终态还原检查的活跃祖先 inst_ident

        if state is None:
            if state_present:
                raise CaseStateError("state 给出时必须是对象，不能为 null")
            super()._load_state(None, capability=capability, state_present=False)
            return
        if not isinstance(state, dict):
            raise CaseStateError(f"state 必须是对象：{state!r}")

        allowed = self._allowed_state_keys()
        if not set(state.keys()) <= allowed:
            raise CaseStateError(f"state 含未知键：{sorted(set(state.keys()) - allowed)}")

        b_keys = UnitAiRuntime._allowed_state_keys(self)
        b_state = {k: v for k, v in state.items() if k in b_keys}
        super()._load_state(b_state, capability=capability, state_present=True)
        self._load_unassigned_state(state.get("unassigned", []))

    def _find_strict_ancestor_dispatch_field(self, child_inst, ancestor_ident):
        """若 ancestor_ident 是 child_inst 的严格祖先复合实例，返回该祖先派发此子树的直接复合字段名；否则返回 None。"""
        cur = child_inst
        while cur["parent_instance_id"] is not None:
            pid = cur["parent_instance_id"]
            pf = cur["parent_field"]
            if pid == ancestor_ident:
                return pf
            cur = self._find_composite_instance(pid)
            if cur is None:
                return None
        return None

    def _load_unassigned_state(self, raw_unassigned):
        if not isinstance(raw_unassigned, list):
            raise CaseStateError("state.unassigned 必须是数组")

        u_allowed = {
            "instance_id", "seq", "position", "status",
            "eliminated_by_instance_id", "eliminated_by_field", "reported_problem_id",
        }
        u_required = {"instance_id", "position", "status"}
        non_running_execs = {
            ex["execution_id"]: ex["status"]
            for ex in self.executions
            if ex["status"] in ("已创建", "已就绪")
        }
        seq_by_inst = {}
        seen_reported_probs = set()

        for idx, ru in enumerate(raw_unassigned):
            where = f"state.unassigned[{idx}]"
            if not isinstance(ru, dict) or not ru:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in ru.items():
                if v is None or v == {} or v == []:
                    raise CaseStateError(f"{where}.{k} 不能为 null 或空容器")
            if not set(ru.keys()) <= u_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(ru.keys()) - u_allowed)}")
            if not u_required <= set(ru.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(u_required - set(ru.keys()))}")

            iid = ru["instance_id"]
            inst_row = self._find_composite_instance(iid) if isinstance(iid, str) else None
            if inst_row is None:
                raise CaseStateError(f"{where}.instance_id 在 state.instances 中不存在：{iid!r}")
            eid = inst_row["execution_id"]
            if eid in non_running_execs:
                raise CaseStateError(
                    f"执行 {eid} 状态为 {non_running_execs[eid]!r}，不能预置归属该执行的未归属记录（{where}）"
                )

            exp_seq = seq_by_inst.get(iid, 0) + 1
            if "seq" in ru:
                sq = ru["seq"]
                if not (isinstance(sq, int) and not isinstance(sq, bool) and sq == exp_seq):
                    raise CaseStateError(f"{where}.seq 同一实例 ({iid}) 下必须从 1 连续递增，期望 {exp_seq}，实际 {sq!r}")
            seq_by_inst[iid] = exp_seq

            pos = ru["position"]
            if not isinstance(pos, str) or "error" in L.material_position(pos):
                raise CaseStateError(f"{where}.position 词法不合法：{pos!r}")
            mp = L.material_position(pos)["ok"]
            if "start" not in mp:
                raise CaseStateError(f"{where}.position 必须为带 起~止 的片段素材位置：{pos!r}")
            try:
                self._validate_material_in_exec(eid, pos)
            except M.Bad as b:
                raise CaseStateError(f"{where}.position 在本执行素材中无效 ({b.code})：{pos!r}")

            st = ru["status"]
            if not isinstance(st, str) or st not in UNASSIGNED_STATUSES:
                raise CaseStateError(f"{where}.status 取值不合法：{st!r}")
            if len(UNASSIGNED_DB_CODE_MAP[st]) > _unassigned_col_width("status"):
                raise CaseStateError(f"{where}.status 超出列宽上限")

            elim_inst_id = None
            elim_field = None
            rep_prob_id = None

            if st == "待汇总":
                if any(k in ru for k in ("eliminated_by_instance_id", "eliminated_by_field", "reported_problem_id")):
                    raise CaseStateError(f"{where} 待汇总状态不能携带消去或上报关联键")
                eliminated = False
            elif st == "已消去":
                if ("reported_problem_id" in ru
                        or "eliminated_by_instance_id" not in ru
                        or "eliminated_by_field" not in ru):
                    raise CaseStateError(f"{where} 已消去状态必须恰好携带 eliminated_by_instance_id 与 eliminated_by_field")
                elim_inst_id = ru["eliminated_by_instance_id"]
                elim_field = ru["eliminated_by_field"]
                elim_inst = self._find_composite_instance(elim_inst_id) if isinstance(elim_inst_id, str) else None
                if elim_inst is None or elim_inst["execution_id"] != eid:
                    raise CaseStateError(f"{where}.eliminated_by_instance_id 必须是同执行中的复合实例")
                dispatch_fid = self._find_strict_ancestor_dispatch_field(inst_row, elim_inst_id)
                if dispatch_fid is None:
                    raise CaseStateError(f"{where}.eliminated_by_instance_id 必须是 {iid} 的严格祖先复合实例")
                if (not isinstance(elim_field, str)
                        or len(elim_field) > _unassigned_col_width("eliminated_by_field_ident")
                        or elim_field not in elim_inst["fields"]
                        or elim_inst["fields"][elim_field]["status"] != "已确认"
                        or elim_field == dispatch_fid):
                    raise CaseStateError(
                        f"{where}.eliminated_by_field 必须是祖先 {elim_inst_id} 上除派发字段 {dispatch_fid!r} 外的已确认声明字段：{elim_field!r}"
                    )
                eliminated = True
            else:
                if ("eliminated_by_instance_id" in ru
                        or "eliminated_by_field" in ru
                        or "reported_problem_id" not in ru):
                    raise CaseStateError(f"{where} 已上报状态必须恰好携带 reported_problem_id")
                rep_prob_id = ru["reported_problem_id"]
                prob = self._find_problem_in_exec(eid, rep_prob_id) if isinstance(rep_prob_id, str) else None
                if (prob is None
                        or prob["kind"] != "未归属"
                        or prob["hand_to"] != "设计"
                        or prob["outcome"] != "已交给设计"):
                    raise CaseStateError(f"{where}.reported_problem_id 必须指向本执行已交给设计的 '未归属' 问题")
                prob_uk = (eid, rep_prob_id)
                if prob_uk in seen_reported_probs:
                    raise CaseStateError(f"{where}.reported_problem_id 违反 uk_run_unassigned_problem 唯一性：{rep_prob_id!r}")
                seen_reported_probs.add(prob_uk)
                eliminated = False

            self.unassigned_rows.append({
                "id": len(self.unassigned_rows) + 1,
                "execution_id": eid,
                "instance_id": iid,
                "seq": exp_seq,
                "doc_no": mp["doc"],
                "start_pos": mp["start"],
                "end_pos": mp["end"],
                "position": pos,
                "status": st,
                "eliminated": eliminated,
                "eliminated_by_instance_id": elim_inst_id,
                "eliminated_by_field": elim_field,
                "reported_problem_id": rep_prob_id,
                "reason_memo": None,
            })

    @staticmethod
    def _snapshot_unassigned_row(u):
        out = OrderedDict([
            ("instance_id", u["instance_id"]),
            ("seq", u["seq"]),
            ("position", u["position"]),
            ("status", u["status"]),
            ("eliminated", bool(u["eliminated"])),
        ])
        if u["eliminated_by_instance_id"] is not None:
            out["eliminated_by_instance_id"] = u["eliminated_by_instance_id"]
        if u["eliminated_by_field"] is not None:
            out["eliminated_by_field"] = u["eliminated_by_field"]
        if u["reported_problem_id"] is not None:
            out["reported_problem_id"] = u["reported_problem_id"]
        return out

    def _export_unassigned_for_exec(self, eid):
        return [
            self._snapshot_unassigned_row(u)
            for u in self.unassigned_rows
            if u["execution_id"] == eid
        ]

    def export_state(self):
        prob_base = PROB.ProbRuntime.export_state(self)
        ai_snap = self._ai_rt.export_state()
        return OrderedDict([
            ("library", prob_base["library"]),
            ("allocated_ids", prob_base["allocated_ids"]),
            ("executions", prob_base["executions"]),
            ("material_docs", prob_base["material_docs"]),
            ("instances", prob_base["instances"]),
            ("problems", prob_base["problems"]),
            ("unassigned", [self._snapshot_unassigned_row(u) for u in self.unassigned_rows]),
            ("model_instances", ai_snap["model_instances"]),
            ("ai_cache", ai_snap["ai_cache"]),
            ("ai_call_logs", ai_snap["ai_call_logs"]),
        ])

    # =====================================================================
    # 5.8 终态还原检查判定、区间提取、双向消去、根守卫上报与四项充要条件完结
    # =====================================================================

    def _active_strict_composite_descendants(self, inst):
        """收集活跃实例 inst 的全部活跃严格下层业务 COMPOSITE 子孙实例列表。"""
        children_map = {}
        for row in self.instance_rows:
            if (row["node_kind"] == "COMPOSITE"
                    and not row["voided"]
                    and row["type"] not in INST.R6_BUILTIN_COMPOSITES
                    and row["parent_instance_id"] is not None):
                children_map.setdefault(row["parent_instance_id"], []).append(row)
        out = []
        seen = {inst["ident"]}
        stack = list(children_map.get(inst["ident"], ()))
        while stack:
            cur = stack.pop()
            cid = cur["ident"]
            if cid in seen:
                continue
            seen.add(cid)
            out.append(cur)
            stack.extend(children_map.get(cid, ()))
        return out

    def has_completed_terminal_reconstruct(self, inst):
        """判断活跃实例 inst 是否满足 '已完成终态还原检查'（含下层子实例重生成后上层旧还原检查失效判定，规范五、15 第 3 条）。"""
        if inst["voided"]:
            return False
        if any(f_rec["status"] == "待处理" for f_rec in inst["fields"].values()):
            return False
        if inst["status"] == "已完成" or inst["ident"] in self._session_reconstructed:
            return True
        if inst["ident"] in self._reconstruct_invalidated:
            return False
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        last_idx = None
        for idx in range(len(self.ai_call_logs) - 1, -1, -1):
            lg = self.ai_call_logs[idx]
            if (lg.get("execution_id") == eid
                    and lg.get("instance_position") == inst_pos
                    and lg.get("call_kind") == "还原检查"
                    and lg.get("status") == "SUCCESS"):
                last_idx = idx
                break
        if last_idx is None:
            return False

        desc_insts = self._active_strict_composite_descendants(inst)
        desc_positions = {self._derive_instance_position(d) for d in desc_insts}
        gen_call_kinds = ("抽取", "选择", "定位出处", "列项", "推断")
        for lg in self.ai_call_logs[last_idx + 1:]:
            if lg.get("execution_id") != eid or lg.get("status") != "SUCCESS":
                continue
            ck = lg.get("call_kind")
            lpos = lg.get("instance_position", "")
            if ck == "还原检查":
                if lpos in desc_positions:
                    return False
            elif ck in gen_call_kinds and "/" in lpos:
                owner_pos = lpos.rsplit("/", 1)[0]
                if owner_pos == inst_pos or owner_pos in desc_positions:
                    return False

        for d_inst in desc_insts:
            if not self.has_completed_terminal_reconstruct(d_inst):
                return False
        return True

    def _get_terminal_covered_intervals_by_field(self, inst):
        """获取已完成终态还原检查的实例 inst 归入各字段的 covered 素材区间 {fid: [(doc_no, s, e), ...]}。"""
        iid = inst["ident"]
        if not self.has_completed_terminal_reconstruct(inst):
            self._terminal_covered_cache.pop(iid, None)
            return {}
        if iid in self._terminal_covered_cache:
            return self._terminal_covered_cache[iid]
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        scope = self._instance_material_positions(inst)
        for lg in reversed(self.ai_call_logs):
            if (lg.get("execution_id") == eid
                    and lg.get("instance_position") == inst_pos
                    and lg.get("call_kind") == "还原检查"
                    and lg.get("status") == "SUCCESS"
                    and "reply" in lg):
                try:
                    r_obj = AI._strict_json_loads(lg["reply"], "AI_OUTPUT_INVALID")
                except M.Bad:
                    continue
                cov_map = {}
                for c_it in r_obj.get("covered", ()):
                    if "quote" in c_it:
                        loc = self.locate_quote({"execution_id": eid, "scope": scope, "quote": c_it["quote"]})
                        if "ok" in loc:
                            ok_loc = loc["ok"]
                            cov_map.setdefault(c_it["field"], []).append(
                                (int(ok_loc["doc"][5:]), ok_loc["start"], ok_loc["end"])
                            )
                self._terminal_covered_cache[iid] = cov_map
                return cov_map
        return {}

    def _collect_confirmed_field_intervals_on_doc(self, inst, fid, doc_no):
        """收集实例 inst 上已确认字段 fid 在文档 doc_no 上的全部闭区间 (start_pos, end_pos)（run_value_source ∪ 终态 covered）。"""
        eid = inst["execution_id"]
        f_rec = inst["fields"][fid]
        if f_rec["status"] != "已确认":
            return []
        intervals = []

        def _add_mat_pos(mp_str):
            mp = L.material_position(mp_str)["ok"]
            if mp["doc"] != doc_no:
                return
            if "start" in mp:
                intervals.append((mp["start"], mp["end"]))
            else:
                doc = self._find_material_doc(eid, doc_no)
                if doc is not None:
                    intervals.append((1, doc["char_count"]))

        if f_rec["quantity"] != "列表":
            er = f_rec.get("result")
            if er is not None and er["status"] == "已确认":
                for mp_str in er["source"]["materials"]:
                    _add_mat_pos(mp_str)
        else:
            for it in f_rec["items"]:
                if it["status"] == "已确认":
                    for mp_str in it["source"]["materials"]:
                        _add_mat_pos(mp_str)

        cov_map = self._get_terminal_covered_intervals_by_field(inst)
        for c_doc, c_s, c_e in cov_map.get(fid, ()):
            if c_doc == doc_no:
                intervals.append((c_s, c_e))

        return intervals

    def _try_eliminate_record_with_ancestor(self, u_rec, origin_inst, anc_inst, anc_type_plan):
        """判断严格祖先 anc_inst 上除派发字段外的已确认字段区间并集是否覆盖 u_rec，若覆盖则原地更新为已消去并返回 True。"""
        dispatch_fid = self._find_strict_ancestor_dispatch_field(origin_inst, anc_inst["ident"])
        if dispatch_fid is None:
            return False

        doc_no = u_rec["doc_no"]
        t_s, t_e = u_rec["start_pos"], u_rec["end_pos"]
        per_field_ivs = OrderedDict()
        all_ivs = []

        for fid in anc_type_plan["field_order"]:
            if fid == dispatch_fid:
                continue
            if anc_inst["fields"][fid]["status"] != "已确认":
                continue
            ivs = self._collect_confirmed_field_intervals_on_doc(anc_inst, fid, doc_no)
            if ivs:
                per_field_ivs[fid] = ivs
                all_ivs.extend(ivs)

        if not _intervals_cover_closed_range(all_ivs, t_s, t_e):
            return False

        # 按 S4 顺序优先选独立覆盖 [t_s, t_e] 的字段，否则选首个与 [t_s, t_e] 相交的字段
        chosen_fid = None
        for fid, ivs in per_field_ivs.items():
            if _intervals_cover_closed_range(ivs, t_s, t_e):
                chosen_fid = fid
                break
        if chosen_fid is None:
            for fid, ivs in per_field_ivs.items():
                if any(not (iv_e < t_s or iv_s > t_e) for iv_s, iv_e in ivs):
                    chosen_fid = fid
                    break

        assert chosen_fid is not None
        if len(chosen_fid) > _unassigned_col_width("eliminated_by_field_ident"):
            raise M.Bad("STORAGE_CONFLICT")

        u_rec["status"] = "已消去"
        u_rec["eliminated"] = True
        u_rec["eliminated_by_instance_id"] = anc_inst["ident"]
        u_rec["eliminated_by_field"] = chosen_fid
        return True

    def _lookup_unassigned_reason(self, u_rec, origin_inst):
        if u_rec.get("reason_memo"):
            return u_rec["reason_memo"]
        eid = origin_inst["execution_id"]
        origin_pos = self._derive_instance_position(origin_inst)
        seq_idx = u_rec["seq"] - 1
        for lg in reversed(self.ai_call_logs):
            if (lg.get("execution_id") == eid
                    and lg.get("instance_position") == origin_pos
                    and lg.get("call_kind") == "还原检查"
                    and lg.get("status") == "SUCCESS"
                    and "reply" in lg):
                try:
                    r_obj = AI._strict_json_loads(lg["reply"], "AI_OUTPUT_INVALID")
                except M.Bad:
                    continue
                una = r_obj.get("unassigned", ())
                if 0 <= seq_idx < len(una) and una[seq_idx].get("reason"):
                    return una[seq_idx]["reason"]
        return "素材片段汇总至根实例仍未归属任何字段"

    def bubble_and_report_unassigned(self, eid, plan, tp_map, current_inst):
        """对 current_inst 执行双向消去（先向下消去下层残留 PENDING，再沿活跃祖先链向上消去）与根终态守卫上报。"""
        subtree_ids = self._subtree_idents(current_inst["ident"])
        anc_tp = tp_map[current_inst["type"]]

        # 1. 向下消去 current_inst 活跃下层子树中尚处 '待汇总' 的记录
        for u_rec in self.unassigned_rows:
            if u_rec["execution_id"] != eid or u_rec["status"] != "待汇总":
                continue
            if u_rec["instance_id"] == current_inst["ident"] or u_rec["instance_id"] not in subtree_ids:
                continue
            origin_inst = self._find_composite_instance(u_rec["instance_id"])
            if origin_inst is None or origin_inst["voided"]:
                continue
            self._try_eliminate_record_with_ancestor(u_rec, origin_inst, current_inst, anc_tp)

        # 2. 对 current_inst 活跃子树（含自身）仍处 '待汇总' 的记录沿活跃祖先链逐层向上尝试消去
        for u_rec in self.unassigned_rows:
            if u_rec["execution_id"] != eid or u_rec["status"] != "待汇总":
                continue
            if u_rec["instance_id"] not in subtree_ids:
                continue
            origin_inst = self._find_composite_instance(u_rec["instance_id"])
            if origin_inst is None or origin_inst["voided"]:
                continue
            cur_anc_id = origin_inst["parent_instance_id"]
            while cur_anc_id is not None:
                anc = self._find_composite_instance(cur_anc_id)
                if anc is None or anc["voided"]:
                    break
                if self._try_eliminate_record_with_ancestor(u_rec, origin_inst, anc, tp_map[anc["type"]]):
                    break
                cur_anc_id = anc["parent_instance_id"]

        # 3. 根实例终态守卫上报（按 run_unassigned.id ASC）
        for u_rec in self.unassigned_rows:
            if u_rec["execution_id"] != eid or u_rec["status"] != "待汇总":
                continue
            origin_inst = self._find_composite_instance(u_rec["instance_id"])
            if origin_inst is None or origin_inst["voided"]:
                continue
            # 检查从 origin_inst 直至活跃根实例的整条活跃祖先链全部已完成终态还原检查
            chain_all_reconstructed = True
            cur = origin_inst
            seen_root = False
            while cur is not None:
                if cur["voided"] or not self.has_completed_terminal_reconstruct(cur):
                    chain_all_reconstructed = False
                    break
                if cur["parent_instance_id"] is None:
                    seen_root = True
                    break
                cur = self._find_composite_instance(cur["parent_instance_id"])
            if not (chain_all_reconstructed and seen_root):
                continue

            origin_pos = self._derive_instance_position(origin_inst)
            rsn = self._lookup_unassigned_reason(u_rec, origin_inst)
            prob = self._record_problem_internal(
                eid,
                "未归属",
                origin_pos,
                OrderedDict([("kind", "核验"), ("name", "还原检查")]),
                OrderedDict([
                    ("kind", "判断"),
                    ("conclusion", "未归属信息"),
                    ("evidence", [u_rec["position"]]),
                    ("reason", rsn),
                ]),
            )
            self._hand_problem_directly(
                eid, prob, "交给设计", "汇总至根实例仍未归属，作为定义反馈交给设计"
            )
            u_rec["status"] = "已上报"
            u_rec["eliminated"] = False
            u_rec["reported_problem_id"] = prob["problem_id"]

    def has_any_deferred_checks_on_instance(self, inst, type_entry, type_plan, bound_params):
        """检查全字段已确认的活跃实例 inst 上是否仍挂有任何因外部字段/复合子树或按引用列表参数未完结而暂缓的 field_check 或 type_check。"""
        for f_def in type_entry["fields"]:
            fid = f_def["identifier"]
            fq = f_def["quantity"]
            f_rec = inst["fields"][fid]
            if f_rec["status"] != "已确认":
                return True
            if fq == "可选" and f_rec.get("result") is None:
                continue
            self_rdy = is_field_value_ready(self, inst, fid)
            f_cdefs = f_def.get("field_checks", ())
            f_cplans = [c for c in type_plan["checks"] if c["kind"] == "字段校验" and c["field"] == fid]
            for cd, cp in zip(f_cdefs, f_cplans):
                if fq == "列表" and len(f_rec["items"]) == 0 and cp["scope"] == "每项":
                    continue
                if cp["form"] == "表达式":
                    _, f_heads, p_heads = _extract_expr_referenced_heads(cd["content"])
                    if (fid in f_heads or f_def.get("type") not in RL.SIX_VALUE_BUILTINS) and not self_rdy:
                        return True
                    if any(not is_field_value_ready(self, inst, uf) for uf in cp["used_fields"] if uf != fid):
                        return True
                    if any(not is_param_value_ready(self, bound_params[pid]) for pid in p_heads):
                        return True
                else:
                    bps = _extract_nl_brace_paths(cd["content"])
                    uses_self_sub = any(s[0] == fid and len(s) >= 2 for _, s in bps)
                    is_comp_f = ("ref_target" not in f_def and f_def["type"] not in RL.SIX_VALUE_BUILTINS)
                    if (not is_comp_f or uses_self_sub) and not self_rdy:
                        return True
                    for _, segs in bps:
                        h = segs[0]
                        if h == fid:
                            continue
                        if h.startswith("$"):
                            if not is_param_value_ready(self, bound_params[h[1:]]):
                                return True
                        elif not is_field_value_ready(self, inst, h):
                            return True

        tc_defs = type_entry.get("type_checks", ())
        tc_plans = [c for c in type_plan["checks"] if c["kind"] == "类型校验"]
        for tcd, tcp in zip(tc_defs, tc_plans):
            if not self.is_type_check_ready(inst, type_entry, type_plan, bound_params, tcd, tcp):
                return True
        return False

    def try_complete_instance_58(self, inst, type_entry, type_plan, bound_params, has_unsolved_omission=False):
        """按 5.8 四项充要条件判断并流转活跃复合实例 inst 至 '已完成'。"""
        if inst["voided"] or inst["status"] == "已完成":
            return inst["status"] == "已完成"
        # ① 自身全部声明字段均为 '已确认'
        if any(f_rec["status"] != "已确认" for f_rec in inst["fields"].values()):
            return False
        # ② 本实例无任何尚未判定的暂缓 field_check 与暂缓 type_check
        if self.has_any_deferred_checks_on_instance(inst, type_entry, type_plan, bound_params):
            return False
        # ③ 已完成终态还原检查且无未决遗漏
        if has_unsolved_omission or not self.has_completed_terminal_reconstruct(inst):
            return False
        # ④ 全部活跃直接下层 COMPOSITE 子实例均为 '已完成'
        for row in self.instance_rows:
            if (row["node_kind"] == "COMPOSITE"
                    and not row["voided"]
                    and row["parent_instance_id"] == inst["ident"]
                    and row["status"] != "已完成"):
                return False
        inst["status"] = "已完成"
        return True

    def _run_single_reconstruct_call(
        self,
        inst,
        type_entry,
        type_plan,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """对无 '待处理' 字段的 inst 执行一次 '还原检查' AI 调用并格式化 covered / omitted / unassigned 定位结果。"""
        rendered = RENDER.render_instance(self, inst["ident"])
        flds_in = []
        f_def_map = {f["identifier"]: f for f in type_entry["fields"]}
        for fid in type_plan["field_order"]:
            st = inst["fields"][fid]["status"]
            if st in ("待引导", "受阻", "暂缺"):
                continue
            fd = f_def_map[fid]
            fm = OrderedDict([("identifier", fid), ("name", fd["name"])])
            if "description" in fd:
                fm["description"] = fd["description"]
            flds_in.append(fm)

        ai_inp = OrderedDict([
            ("rendered_sentence", rendered),
            ("materials", self._instance_material_texts(inst)),
            ("fields", flds_in),
        ])
        ai_out, loc_info, _ = self._invoke_unit_ai(
            inst, "还原检查", None, ai_inp,
            self._instance_material_positions(inst),
            model_instance, prompt_version, provider_info, script_slots,
        )

        covered_out = []
        cov_intervals_map = {}
        for c_it, c_pos in zip(ai_out["covered"], loc_info["covered_positions"]):
            item = OrderedDict([("field", c_it["field"])])
            if "quote" in c_it:
                item["quote"] = c_it["quote"]
                item["position"] = c_pos
                mp = L.material_position(c_pos)["ok"]
                cov_intervals_map.setdefault(c_it["field"], []).append((mp["doc"], mp["start"], mp["end"]))
            covered_out.append(item)

        omitted_out = []
        for o_it, o_pos in zip(ai_out["omitted"], loc_info["omitted_positions"]):
            omitted_out.append(OrderedDict([
                ("field", o_it["field"]),
                ("quote", o_it["quote"]),
                ("position", o_pos),
                ("reason", o_it["reason"]),
            ]))

        unassigned_raw = []
        for u_it, u_pos in zip(ai_out["unassigned"], loc_info["unassigned_positions"]):
            unassigned_raw.append({
                "quote": u_it["quote"],
                "position": u_pos,
                "reason": u_it["reason"],
            })

        return rendered, covered_out, omitted_out, unassigned_raw, cov_intervals_map

    def _persist_terminal_unassigned_rows(self, inst, unassigned_raw, cov_intervals_map):
        iid = inst["ident"]
        eid = inst["execution_id"]
        self._reconstruct_invalidated.discard(iid)
        self._session_reconstructed.add(iid)
        self._terminal_covered_cache[iid] = cov_intervals_map

        existing_by_range = {}
        next_seq = 1
        for u in self.unassigned_rows:
            if u["instance_id"] == iid:
                existing_by_range[(u["doc_no"], u["start_pos"], u["end_pos"])] = u
                if u["seq"] >= next_seq:
                    next_seq = u["seq"] + 1

        for u_item in unassigned_raw:
            mp = L.material_position(u_item["position"])["ok"]
            r_key = (mp["doc"], mp["start"], mp["end"])
            if r_key in existing_by_range:
                if existing_by_range[r_key].get("reason_memo") is None:
                    existing_by_range[r_key]["reason_memo"] = u_item["reason"]
                continue
            new_row = {
                "id": len(self.unassigned_rows) + 1,
                "execution_id": eid,
                "instance_id": iid,
                "seq": next_seq,
                "doc_no": mp["doc"],
                "start_pos": mp["start"],
                "end_pos": mp["end"],
                "position": u_item["position"],
                "status": "待汇总",
                "eliminated": False,
                "eliminated_by_instance_id": None,
                "eliminated_by_field": None,
                "reported_problem_id": None,
                "reason_memo": u_item["reason"],
            }
            self.unassigned_rows.append(new_row)
            existing_by_range[r_key] = new_row
            next_seq += 1

    def _record_omission_problem(self, inst, type_entry, type_plan, omitted_out, cause_problem_id=None):
        eid = inst["execution_id"]
        inst_pos = self._derive_instance_position(inst)
        f_def_map = {f["identifier"]: f for f in type_entry["fields"]}
        ev_list = [o["position"] for o in omitted_out]
        if len(omitted_out) == 1:
            rsn = omitted_out[0]["reason"]
        else:
            rsn = "；".join(f"{f_def_map[o['field']]['name']}：{o['reason']}" for o in omitted_out)
        if len(rsn) > PROB._prob_col_width("run_problem", "reason"):
            raise M.Bad("STORAGE_CONFLICT")
        raw_fids = {o["field"] for o in omitted_out}
        inv_s4 = [fid for fid in type_plan["field_order"] if fid in raw_fids]
        prob = self._record_problem_internal(
            eid,
            "遗漏",
            inst_pos,
            OrderedDict([("kind", "核验"), ("name", "还原检查")]),
            OrderedDict([
                ("kind", "判断"),
                ("conclusion", "存在遗漏"),
                ("evidence", ev_list),
                ("reason", rsn),
            ]),
            cause_problem_id=cause_problem_id,
        )
        return prob, inv_s4

    def _reconstruct_descendants_bottom_up_after_regen(
        self,
        plan,
        tp_map,
        root_sub_inst,
        root_sub_bound_params,
        bubble_unassigned,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """当 5.8 因遗漏重建了 X' 时，自底向上完成 X' 活跃严格子孙实例的终态还原检查与完结判定。"""
        eid = root_sub_inst["execution_id"]

        def _walk_children(p_inst, p_bound):
            p_entry = self._get_composite_type_entry(p_inst["type"])
            for f_def in p_entry["fields"]:
                fid = f_def["identifier"]
                f_rec = p_inst["fields"][fid]
                child_ids = []
                if f_rec["quantity"] != "列表":
                    er = f_rec.get("result")
                    if er is not None and er["value_kind"] == "下层实例":
                        child_ids.append(er["child_instance_id"])
                else:
                    for it in f_rec["items"]:
                        if it["value_kind"] == "下层实例":
                            child_ids.append(it["child_instance_id"])
                for cid in child_ids:
                    c_inst = self._find_composite_instance(cid)
                    if c_inst is None or c_inst["voided"]:
                        continue
                    c_tp = tp_map[c_inst["type"]]
                    c_bound, _ = self.compute_child_arguments(p_inst, p_entry, p_bound, f_def, c_tp)
                    _walk_children(c_inst, c_bound)
                    # 重新获取可能已更新的 c_inst
                    c_inst = self._find_composite_instance(cid)
                    if c_inst is None or c_inst["voided"]:
                        continue
                    if any(fr["status"] == "待处理" for fr in c_inst["fields"].values()):
                        continue
                    c_entry = self._get_composite_type_entry(c_inst["type"])
                    _, _, omi_c, una_c, cov_map_c = self._run_single_reconstruct_call(
                        c_inst, c_entry, c_tp, model_instance, prompt_version, provider_info, script_slots
                    )
                    if not omi_c:
                        self._persist_terminal_unassigned_rows(c_inst, una_c, cov_map_c)
                        if bubble_unassigned:
                            self.bubble_and_report_unassigned(eid, plan, tp_map, c_inst)
                        self.try_complete_instance_58(c_inst, c_entry, c_tp, c_bound, has_unsolved_omission=False)
                    else:
                        p_om, inv_om = self._record_omission_problem(c_inst, c_entry, c_tp, omi_c)
                        c_pos = self._derive_instance_position(c_inst)
                        self._hand_problem_directly(
                            eid, p_om, "交给用户",
                            "子实例在父实例重生成期间出现遗漏，转交用户引导",
                            [f"{c_pos}/{f}" for f in inv_om],
                        )

        _walk_children(root_sub_inst, root_sub_bound_params)

    def reconstruct(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "fake_ai"),
            optional=("bubble_unassigned", "root_params", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② bubble_unassigned -> ③ root_params -> ④ model/prompt -> ⑤ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        bubble = True
        if "bubble_unassigned" in body:
            if not isinstance(body["bubble_unassigned"], bool):
                return {"error": "FORMAT_VALUE_INVALID"}
            bubble = body["bubble_unassigned"]
        if "root_params" in body:
            validate_params_layer2(body["root_params"])
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        params_by_inst = self.derive_bound_params_along_ancestors(inst, plan, body.get("root_params"))
        t_entry = self._get_composite_type_entry(inst["type"])
        t_plan = tp_map[inst["type"]]

        if not inst["materials"]:
            return {"error": "INSTANCE_MATERIAL_EMPTY"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)
        prev_prob_count = len(self._problems_by_exec.get(eid, ()))

        # 1. 存在 '待处理' 字段 -> 暂缓还原检查（零 AI 调用）
        if any(f_rec["status"] == "待处理" for f_rec in inst["fields"].values()):
            return {"ok": OrderedDict([
                ("instance", self._snapshot_instance(inst)),
                ("status", "暂缓"),
                ("unassigned", self._export_unassigned_for_exec(eid)),
                ("problems", []),
            ])}

        # 2. 首轮还原检查
        rendered1, cov1, omi1, una1, cov_map1 = self._run_single_reconstruct_call(
            inst, t_entry, t_plan, mi, pv, provider_info, script_slots
        )

        if not omi1:
            # 首轮即通过（终态轮次）：落表 unassigned、双向消去/上报、按四项充要条件尝试置 '已完成'
            self._persist_terminal_unassigned_rows(inst, una1, cov_map1)
            if bubble:
                self.bubble_and_report_unassigned(eid, plan, tp_map, inst)
            self.try_complete_instance_58(
                inst, t_entry, t_plan, params_by_inst[inst["ident"]], has_unsolved_omission=False
            )
            return {"ok": OrderedDict([
                ("instance", self._snapshot_instance(inst)),
                ("status", "通过"),
                ("rendered_sentence", rendered1),
                ("covered", cov1),
                ("omitted", []),
                ("unassigned", self._export_unassigned_for_exec(eid)),
                ("problems", self._new_problems_slice(eid, prev_prob_count)),
            ])}

        # 3. 首轮发现非空 omitted -> 记 1 条实例级 '遗漏' 问题 p1（首轮 unassigned 绝不写入 run_unassigned），触发 1 次本实例重生成
        p1, inv_fields_1 = self._record_omission_problem(inst, t_entry, t_plan, omi1)
        start_void_reason = f"因问题 {p1['problem_id']} 重新生成"
        new_inst, _, _ = self.execute_regenerate_core(
            plan, tp_map, inst, params_by_inst,
            start_void_reason=start_void_reason,
            inject_fields=inv_fields_1,
            inject_prob_snap=p1,
            contradiction_p1_for_outcome=None,
            child_recurse_mode="56_with_type_check",
            model_instance=mi, prompt_version=pv,
            provider_info=provider_info, script_slots=script_slots,
        )
        new_bound = params_by_inst[new_inst["ident"]]
        self._reconstruct_descendants_bottom_up_after_regen(
            plan, tp_map, new_inst, new_bound, bubble, mi, pv, provider_info, script_slots
        )

        # 若新实例 X' 因存在 '待处理' 字段而暂缓第 2 轮还原检查
        if any(f_rec["status"] == "待处理" for f_rec in new_inst["fields"].values()):
            self._append_step_internal(
                eid, p1["problem_id"], "重新生成实例",
                "已触发本实例重新生成，新实例存在待处理字段暂缓复核",
            )
            return {"ok": OrderedDict([
                ("instance", self._snapshot_instance(new_inst)),
                ("status", "暂缓"),
                ("unassigned", self._export_unassigned_for_exec(eid)),
                ("problems", self._new_problems_slice(eid, prev_prob_count)),
            ])}

        # 4. 第 2 轮（终态轮次）还原检查
        rendered2, cov2, omi2, una2, cov_map2 = self._run_single_reconstruct_call(
            new_inst, t_entry, t_plan, mi, pv, provider_info, script_slots
        )
        if not omi2:
            self._append_step_internal(eid, p1["problem_id"], "重新生成实例", "自动重试通过")
            self._resolve_problem_internal(eid, p1["problem_id"], "自动解决")
            recon_status = "重试后通过"
            unsolved_omission = False
        else:
            p2, inv_fields_2 = self._record_omission_problem(
                new_inst, t_entry, t_plan, omi2, cause_problem_id=p1["problem_id"]
            )
            new_pos = self._derive_instance_position(new_inst)
            self._finalize_retry_failure_chain(
                eid, p1["problem_id"], "重新生成实例", p2,
                [f"{new_pos}/{f}" for f in inv_fields_2],
            )
            recon_status = "未通过（待引导）"
            unsolved_omission = True

        self._persist_terminal_unassigned_rows(new_inst, una2, cov_map2)
        if bubble:
            self.bubble_and_report_unassigned(eid, plan, tp_map, new_inst)
        self.try_complete_instance_58(
            new_inst, t_entry, t_plan, new_bound, has_unsolved_omission=unsolved_omission
        )
        return {"ok": OrderedDict([
            ("instance", self._snapshot_instance(new_inst)),
            ("status", recon_status),
            ("rendered_sentence", rendered2),
            ("covered", cov2),
            ("omitted", omi2),
            ("unassigned", self._export_unassigned_for_exec(eid)),
            ("problems", self._new_problems_slice(eid, prev_prob_count)),
        ])}


# =====================================================================
# 第 D 级运行态：GuideRuntime（计划 6.2–6.4 人工注解、引导提问与影响范围判定）
# =====================================================================

ANNOTATION_IMPACT_STATUSES = ("DEFAULT_LOCAL", "NO_PROPAGATE", "PROPAGATED")


class GuideRuntime(ReconRuntime):
    """阶段 6 第 D 级运行态（V5–V14）：在 ReconRuntime 之上管理 run_annotation 与 run_annotation_evidence 表、
    字段交织前序未结待引导问题选择、cause_problem_id 谱系轮询续问、unit.guide_question 与 unit.impact_scope。
    """

    def _allowed_state_keys(self):
        return super()._allowed_state_keys() | {"annotations"}

    def _load_state(self, state, capability=None, state_present=False):
        self.annotation_rows = []
        self._annotations_by_exec = {}

        if state is None:
            if state_present:
                raise CaseStateError("state 给出时必须是对象，不能为 null")
            super()._load_state(None, capability=capability, state_present=False)
            return
        if not isinstance(state, dict):
            raise CaseStateError(f"state 必须是对象：{state!r}")

        allowed = self._allowed_state_keys()
        if not set(state.keys()) <= allowed:
            raise CaseStateError(f"state 含未知键：{sorted(set(state.keys()) - allowed)}")

        c_keys = ReconRuntime._allowed_state_keys(self)
        c_state = {k: v for k, v in state.items() if k in c_keys}
        super()._load_state(c_state, capability=capability, state_present=True)
        for ex in self.executions:
            self._annotations_by_exec[ex["execution_id"]] = []
        self._load_annotations_state(state.get("annotations", []))

    def _is_strict_composite_ancestor(self, anc_ident, child_inst):
        cur_pid = child_inst["parent_instance_id"]
        while cur_pid is not None:
            if cur_pid == anc_ident:
                return True
            p_row = self._find_composite_instance(cur_pid)
            if p_row is None:
                return False
            cur_pid = p_row["parent_instance_id"]
        return False

    def _load_annotations_state(self, raw_annotations):
        if not isinstance(raw_annotations, list):
            raise CaseStateError("state.annotations 必须是数组")

        a_allowed = {
            "annotation_id", "annotation_no", "execution_id",
            "asking_instance_id", "asking_position", "asking_field",
            "problem_id", "material_doc", "question_text",
            "impact_status", "target_instance_id", "target_position",
            "evidence_positions", "impact_reason",
            "regen_start_instance_id", "new_start_instance_id",
        }
        a_required = {
            "execution_id", "asking_instance_id", "asking_field",
            "problem_id", "material_doc", "question_text", "impact_status",
        }
        non_running_execs = {
            ex["execution_id"]: ex["status"]
            for ex in self.executions
            if ex["status"] in ("已创建", "已就绪")
        }
        seen_exec_docs = set()

        for idx, ra in enumerate(raw_annotations):
            where = f"state.annotations[{idx}]"
            if not isinstance(ra, dict) or not ra:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in ra.items():
                if v is None or v == {} or v == []:
                    raise CaseStateError(f"{where}.{k} 不能为 null 或空容器")
            if not set(ra.keys()) <= a_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(ra.keys()) - a_allowed)}")
            if not a_required <= set(ra.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(a_required - set(ra.keys()))}")

            eid = ra["execution_id"]
            if not isinstance(eid, str) or self._find_execution(eid) is None:
                raise CaseStateError(f"{where}.execution_id 在 state.executions 中不存在：{eid!r}")
            if eid in non_running_execs:
                raise CaseStateError(
                    f"执行 {eid} 状态为 {non_running_execs[eid]!r}，不能预置人工注解记录（{where}）"
                )

            anns_of_exec = self._annotations_by_exec.setdefault(eid, [])
            exp_no = len(anns_of_exec) + 1
            if "annotation_no" in ra:
                ano = ra["annotation_no"]
                if not (isinstance(ano, int) and not isinstance(ano, bool) and ano == exp_no):
                    raise CaseStateError(f"{where}.annotation_no 必须从 1 连续递增，期望 {exp_no}，实际 {ano!r}")
            exp_aid = f"a{exp_no}"
            if "annotation_id" in ra and ra["annotation_id"] != exp_aid:
                raise CaseStateError(f"{where}.annotation_id 期望为 {exp_aid!r}，实际为 {ra['annotation_id']!r}")

            ask_iid = ra["asking_instance_id"]
            ask_inst = self._find_composite_instance(ask_iid) if isinstance(ask_iid, str) else None
            if (ask_inst is None
                    or ask_inst["execution_id"] != eid
                    or ask_inst["type"] in INST.R6_BUILTIN_COMPOSITES):
                raise CaseStateError(f"{where}.asking_instance_id 必须是同执行业务 COMPOSITE 实例：{ask_iid!r}")
            ask_pos = self._derive_instance_position(ask_inst)
            if "asking_position" in ra and ra["asking_position"] != ask_pos:
                raise CaseStateError(f"{where}.asking_position 与实例派生位置 {ask_pos!r} 不一致")

            af = ra["asking_field"]
            ask_entry = self._get_composite_type_entry(ask_inst["type"])
            if (not isinstance(af, str)
                    or len(af) > _annotation_col_width("asking_field_ident")
                    or not any(f["identifier"] == af for f in ask_entry["fields"])):
                raise CaseStateError(f"{where}.asking_field 非法或未在 {ask_inst['type']} 中声明：{af!r}")

            pid = ra["problem_id"]
            if not isinstance(pid, str) or self._find_problem_in_exec(eid, pid) is None:
                raise CaseStateError(f"{where}.problem_id 在同执行中不存在：{pid!r}")

            mdoc = ra["material_doc"]
            if not isinstance(mdoc, str) or "error" in L.material_position(mdoc):
                raise CaseStateError(f"{where}.material_doc 词法不合法：{mdoc!r}")
            mdoc_mp = L.material_position(mdoc)["ok"]
            if "start" in mdoc_mp:
                raise CaseStateError(f"{where}.material_doc 必须是整份文档位置：{mdoc!r}")
            doc_rec = self._find_material_doc(eid, mdoc_mp["doc"])
            if doc_rec is None or doc_rec["source"] != "用户补充":
                raise CaseStateError(f"{where}.material_doc 必须指向同执行的 '用户补充' 文档：{mdoc!r}")
            if (eid, mdoc) in seen_exec_docs:
                raise CaseStateError(f"{where}.material_doc 违反 uk_run_annotation_exec_doc 唯一性：{mdoc!r}")
            seen_exec_docs.add((eid, mdoc))

            qtxt = ra["question_text"]
            if not AI._non_blank_no_control(qtxt):
                raise CaseStateError(f"{where}.question_text 不合法")

            ist = ra["impact_status"]
            if (not isinstance(ist, str)
                    or ist not in ANNOTATION_IMPACT_STATUSES
                    or len(ist) > _annotation_col_width("impact_status")):
                raise CaseStateError(f"{where}.impact_status 不合法：{ist!r}")

            tgt_iid = None
            tgt_pos = None
            ev_pos_list = None
            imp_rsn = None

            if ist == "DEFAULT_LOCAL":
                if any(k in ra for k in ("target_instance_id", "target_position", "evidence_positions", "impact_reason")):
                    raise CaseStateError(f"{where} DEFAULT_LOCAL 不能携带 target_* / evidence_positions / impact_reason")
            elif ist == "NO_PROPAGATE":
                if any(k in ra for k in ("target_instance_id", "target_position", "evidence_positions")):
                    raise CaseStateError(f"{where} NO_PROPAGATE 不能携带 target_* / evidence_positions")
                if "impact_reason" not in ra or not INST._plain_text_ok(ra["impact_reason"], quotes=False):
                    raise CaseStateError(f"{where} NO_PROPAGATE 必须携带合法无双引号普通文本 impact_reason")
                imp_rsn = ra["impact_reason"]
            else:
                for req_p in ("target_instance_id", "evidence_positions", "impact_reason"):
                    if req_p not in ra:
                        raise CaseStateError(f"{where} PROPAGATED 缺少必填键 {req_p}")
                tgt_iid = ra["target_instance_id"]
                tgt_inst = self._find_composite_instance(tgt_iid) if isinstance(tgt_iid, str) else None
                if (tgt_inst is None
                        or tgt_inst["execution_id"] != eid
                        or tgt_inst["type"] in INST.R6_BUILTIN_COMPOSITES
                        or not self._is_strict_composite_ancestor(tgt_iid, ask_inst)):
                    raise CaseStateError(
                        f"{where}.target_instance_id 必须是提问实例 {ask_iid} 的同执行严格上层业务复合祖先：{tgt_iid!r}"
                    )
                tgt_pos = self._derive_instance_position(tgt_inst)
                if "target_position" in ra and ra["target_position"] != tgt_pos:
                    raise CaseStateError(f"{where}.target_position 与祖先派生位置 {tgt_pos!r} 不一致")
                if not INST._plain_text_ok(ra["impact_reason"], quotes=False):
                    raise CaseStateError(f"{where}.impact_reason 必须是合法无双引号普通文本")
                imp_rsn = ra["impact_reason"]
                evs = ra["evidence_positions"]
                if not isinstance(evs, list) or not evs:
                    raise CaseStateError(f"{where}.evidence_positions 必须是非空数组")
                ev_pos_list = []
                for evp in evs:
                    if not isinstance(evp, str) or "error" in L.material_position(evp):
                        raise CaseStateError(f"{where}.evidence_positions 元素词法非法：{evp!r}")
                    ev_mp = L.material_position(evp)["ok"]
                    if "start" not in ev_mp or ev_mp["doc"] != mdoc_mp["doc"]:
                        raise CaseStateError(f"{where}.evidence_positions 元素必须属于 {mdoc} 且带起~止：{evp!r}")
                    if ev_mp["end"] > doc_rec["char_count"]:
                        raise CaseStateError(f"{where}.evidence_positions 元素超出文档字符数上限：{evp!r}")
                    ev_pos_list.append(evp)

            has_rstart = "regen_start_instance_id" in ra
            has_nstart = "new_start_instance_id" in ra
            if has_rstart != has_nstart:
                raise CaseStateError(f"{where} regen_start_instance_id 与 new_start_instance_id 必须成对出现或同时省略")
            rstart_id = None
            nstart_id = None
            if has_rstart:
                rstart_id = ra["regen_start_instance_id"]
                nstart_id = ra["new_start_instance_id"]
                exp_rstart = tgt_iid if ist == "PROPAGATED" else ask_iid
                if rstart_id != exp_rstart or rstart_id == nstart_id:
                    raise CaseStateError(f"{where} regen_start_instance_id / new_start_instance_id 配对关系不合法")
                rs_inst = self._find_composite_instance(rstart_id)
                ns_inst = self._find_composite_instance(nstart_id) if isinstance(nstart_id, str) else None
                if rs_inst is None or not rs_inst["voided"]:
                    raise CaseStateError(f"{where}.regen_start_instance_id 必须指向已作废原起点实例：{rstart_id!r}")
                if ns_inst is None or ns_inst["execution_id"] != eid or ns_inst["type"] in INST.R6_BUILTIN_COMPOSITES:
                    raise CaseStateError(f"{where}.new_start_instance_id 必须指向同执行业务复合实例：{nstart_id!r}")

            row = {
                "id": len(self.annotation_rows) + 1,
                "execution_id": eid,
                "annotation_no": exp_no,
                "annotation_id": exp_aid,
                "asking_instance_id": ask_iid,
                "asking_position": ask_pos,
                "asking_field": af,
                "problem_id": pid,
                "material_doc": mdoc,
                "question_text": qtxt,
                "impact_status": ist,
                "target_instance_id": tgt_iid,
                "target_position": tgt_pos,
                "evidence_positions": ev_pos_list,
                "impact_reason": imp_rsn,
                "regen_start_instance_id": rstart_id,
                "new_start_instance_id": nstart_id,
            }
            self.annotation_rows.append(row)
            anns_of_exec.append(row)

    def _record_annotation_internal(
        self,
        eid,
        asking_inst,
        asking_field,
        problem_id,
        material_doc,
        question_text,
        impact_status,
        target_inst=None,
        evidence_positions=None,
        impact_reason=None,
        regen_start_id=None,
        new_start_id=None,
    ):
        if len(asking_field) > _annotation_col_width("asking_field_ident"):
            raise M.Bad("STORAGE_CONFLICT")
        if len(impact_status) > _annotation_col_width("impact_status"):
            raise M.Bad("STORAGE_CONFLICT")
        anns_of_exec = self._annotations_by_exec.setdefault(eid, [])
        if any(a["material_doc"] == material_doc for a in anns_of_exec):
            raise M.Bad("STORAGE_CONFLICT")
        ano = len(anns_of_exec) + 1
        aid = f"a{ano}"
        row = {
            "id": len(self.annotation_rows) + 1,
            "execution_id": eid,
            "annotation_no": ano,
            "annotation_id": aid,
            "asking_instance_id": asking_inst["ident"],
            "asking_position": self._derive_instance_position(asking_inst),
            "asking_field": asking_field,
            "problem_id": problem_id,
            "material_doc": material_doc,
            "question_text": question_text,
            "impact_status": impact_status,
            "target_instance_id": target_inst["ident"] if target_inst is not None else None,
            "target_position": self._derive_instance_position(target_inst) if target_inst is not None else None,
            "evidence_positions": list(evidence_positions) if evidence_positions is not None else None,
            "impact_reason": impact_reason,
            "regen_start_instance_id": regen_start_id,
            "new_start_instance_id": new_start_id,
        }
        self.annotation_rows.append(row)
        anns_of_exec.append(row)
        return self._snapshot_annotation_row(row)

    @staticmethod
    def _snapshot_annotation_row(a):
        out = OrderedDict([
            ("annotation_id", a["annotation_id"]),
            ("annotation_no", a["annotation_no"]),
            ("execution_id", a["execution_id"]),
            ("asking_instance_id", a["asking_instance_id"]),
            ("asking_position", a["asking_position"]),
            ("asking_field", a["asking_field"]),
            ("problem_id", a["problem_id"]),
            ("material_doc", a["material_doc"]),
            ("question_text", a["question_text"]),
            ("impact_status", a["impact_status"]),
        ])
        if a["impact_status"] == "PROPAGATED":
            out["target_instance_id"] = a["target_instance_id"]
            out["target_position"] = a["target_position"]
            out["evidence_positions"] = list(a["evidence_positions"])
        if a["impact_status"] in ("NO_PROPAGATE", "PROPAGATED"):
            out["impact_reason"] = a["impact_reason"]
        if a["regen_start_instance_id"] is not None:
            out["regen_start_instance_id"] = a["regen_start_instance_id"]
            out["new_start_instance_id"] = a["new_start_instance_id"]
        return out

    def _export_annotations_for_exec(self, eid):
        return [
            self._snapshot_annotation_row(a)
            for a in self._annotations_by_exec.get(eid, ())
        ]

    def export_state(self):
        prob_base = PROB.ProbRuntime.export_state(self)
        ai_snap = self._ai_rt.export_state()
        anns_out = []
        for ex in self.executions:
            for a in self._annotations_by_exec.get(ex["execution_id"], ()):
                anns_out.append(self._snapshot_annotation_row(a))
        return OrderedDict([
            ("library", prob_base["library"]),
            ("allocated_ids", prob_base["allocated_ids"]),
            ("executions", prob_base["executions"]),
            ("material_docs", prob_base["material_docs"]),
            ("instances", prob_base["instances"]),
            ("problems", prob_base["problems"]),
            ("unassigned", [self._snapshot_unassigned_row(u) for u in self.unassigned_rows]),
            ("annotations", anns_out),
            ("model_instances", ai_snap["model_instances"]),
            ("ai_cache", ai_snap["ai_cache"]),
            ("ai_call_logs", ai_snap["ai_call_logs"]),
        ])

    # =====================================================================
    # 6.2 / 6.3 活跃树字段交织前序选择器与谱系轮询器
    # =====================================================================

    def _find_active_root_in_exec(self, eid):
        return next(
            (
                r for r in self.instance_rows
                if r["execution_id"] == eid
                and r["node_kind"] == "COMPOSITE"
                and r["parent_instance_id"] is None
                and not r["voided"]
            ),
            None,
        )

    def iter_active_field_interleaved_preorder(self, eid, tp_map):
        """按实例 S4 字段交织深入子实例的前序遍历（访问 inst/fid 后立即按 1..k 递归深入 fid 绑定的活跃复合子实例，再进入下一 S4 字段）。"""
        active_root = self._find_active_root_in_exec(eid)
        if active_root is None:
            return

        def _walk(inst):
            if inst is None or inst["voided"] or inst["type"] in INST.R6_BUILTIN_COMPOSITES:
                return
            t_plan = tp_map[inst["type"]]
            for fid in t_plan["field_order"]:
                yield (inst, fid)
                f_rec = inst["fields"][fid]
                if f_rec["quantity"] != "列表":
                    er = f_rec.get("result")
                    if er is not None and er["value_kind"] == "下层实例":
                        c_inst = self._find_composite_instance(er["child_instance_id"])
                        if c_inst is not None and not c_inst["voided"]:
                            yield from _walk(c_inst)
                else:
                    for it in f_rec["items"]:
                        if it["value_kind"] == "下层实例":
                            c_inst = self._find_composite_instance(it["child_instance_id"])
                            if c_inst is not None and not c_inst["voided"]:
                                yield from _walk(c_inst)

        yield from _walk(active_root)

    def _resolve_instance_level_problem_fields(self, host_inst, t_entry, t_plan, prob_rec, field_level_claimed_fids):
        """解析宿主复合实例上实例级未结待引导问题（矛盾 / 遗漏）当前关联的 '待引导' 字段列表（按 S4 顺序）。"""
        prob_snap = self._snapshot_problem(prob_rec)
        raw_fids = None
        if prob_rec["kind"] == "矛盾":
            try:
                inv_list, _ = self._lookup_contradiction_involved_fields_from_problem(
                    host_inst, t_entry, t_plan, prob_snap
                )
                raw_fids = inv_list if inv_list else list(t_plan["field_order"])
            except (M.Bad, CaseStateError):
                raw_fids = None
        elif prob_rec["kind"] == "遗漏":
            try:
                raw_fids = self._lookup_omission_involved_fields_from_logs(host_inst, t_plan)
            except CaseStateError:
                raw_fids = None

        if raw_fids is not None:
            return [
                fid for fid in t_plan["field_order"]
                if fid in raw_fids and host_inst["fields"][fid]["status"] == "待引导"
            ]

        all_guide = [
            fid for fid in t_plan["field_order"]
            if host_inst["fields"][fid]["status"] == "待引导"
        ]
        unclaimed = [fid for fid in all_guide if fid not in field_level_claimed_fids]
        return unclaimed if unclaimed else all_guide

    def list_active_awaiting_guide_problems(self, eid, plan, tp_map):
        """列出执行 eid 当前活跃树上全部活跃未结 '待引导' 问题元数据列表。"""
        active_root = self._find_active_root_in_exec(eid)
        if active_root is None:
            return []
        active_tree_ids = {
            inst["ident"] for inst, _ in self.iter_active_field_interleaved_preorder(eid, tp_map)
        }
        all_probs = self._problems_by_exec.get(eid, ())
        superseded_ids = {
            p["cause_problem_id"] for p in all_probs if p.get("cause_problem_id") is not None
        }

        raw_candidates = []
        field_claimed_by_inst = {}
        for p in all_probs:
            if p.get("outcome") is not None or p.get("hand_to") != "用户":
                continue
            if p["problem_id"] in superseded_ids or p["position_kind"] != "实例位置":
                continue
            row = p.get("instance_row")
            if row is None:
                continue
            fid = p.get("field_ident")
            if row["node_kind"] == "LIST_ITEM_LEAF":
                host_inst = self._find_composite_instance(row["parent_instance_id"])
                prob_fid = row["parent_field"]
            else:
                host_inst = row
                prob_fid = fid
            if (host_inst is None
                    or host_inst["voided"]
                    or host_inst["status"] != "处理中"
                    or host_inst["ident"] not in active_tree_ids):
                continue
            raw_candidates.append((p, host_inst, prob_fid))
            if prob_fid is not None and host_inst["fields"][prob_fid]["status"] == "待引导":
                field_claimed_by_inst.setdefault(host_inst["ident"], set()).add(prob_fid)

        results = []
        for p, host_inst, prob_fid in raw_candidates:
            t_entry = self._get_composite_type_entry(host_inst["type"])
            t_plan = tp_map[host_inst["type"]]
            if prob_fid is not None:
                if host_inst["fields"][prob_fid]["status"] != "待引导":
                    continue
                f_list = [prob_fid]
                tier = 0
                anchor_fid = prob_fid
            else:
                f_list = self._resolve_instance_level_problem_fields(
                    host_inst,
                    t_entry,
                    t_plan,
                    p,
                    field_claimed_by_inst.get(host_inst["ident"], set()),
                )
                if not f_list:
                    continue
                tier = 1
                anchor_fid = f_list[0]

            results.append({
                "problem": p,
                "host_inst": host_inst,
                "is_field_level": (prob_fid is not None),
                "tier": tier,
                "anchor_fid": anchor_fid,
                "fields": f_list,
            })
        return results

    def resolve_awaiting_guide_problem_info(self, eid, plan, tp_map, prob_rec):
        for info in self.list_active_awaiting_guide_problems(eid, plan, tp_map):
            if info["problem"]["problem_id"] == prob_rec["problem_id"]:
                return info
        return None

    def select_next_awaiting_guide_target(self, eid, plan, tp_map):
        """按实例 S4 字段交织深入子实例的前序遍历选取首个未结待引导问题及本轮提问字段与历史问题清单。"""
        candidates = self.list_active_awaiting_guide_problems(eid, plan, tp_map)
        if not candidates:
            return None
        by_anchor = {}
        for info in candidates:
            key = (info["host_inst"]["ident"], info["anchor_fid"])
            by_anchor.setdefault(key, []).append(info)

        chosen_info = None
        for inst, fid in self.iter_active_field_interleaved_preorder(eid, tp_map):
            anc_list = by_anchor.get((inst["ident"], fid))
            if anc_list:
                chosen_info = min(anc_list, key=lambda it: (it["tier"], it["problem"]["problem_no"]))
                break
        assert chosen_info is not None
        asking_field, asked_questions = self._select_field_and_history_for_problem(
            eid, chosen_info["problem"], chosen_info["fields"]
        )
        return {
            "info": chosen_info,
            "problem": chosen_info["problem"],
            "host_inst": chosen_info["host_inst"],
            "fields": chosen_info["fields"],
            "asking_field": asking_field,
            "asked_questions": asked_questions,
        }

    def _select_field_and_history_for_problem(self, eid, prob_rec, f_list):
        """沿 cause_problem_id 反向追溯完整谱系，收集历史 question_text 并对 f_list 循环轮询选取当次提问字段。"""
        lineage_pids = set()
        cur_p = prob_rec
        while cur_p is not None and cur_p["problem_id"] not in lineage_pids:
            lineage_pids.add(cur_p["problem_id"])
            cpid = cur_p.get("cause_problem_id")
            cur_p = self._find_problem_in_exec(eid, cpid) if cpid is not None else None

        lineage_anns = [
            ann for ann in self._annotations_by_exec.get(eid, ())
            if ann["problem_id"] in lineage_pids
        ]
        asked_questions = [ann["question_text"] for ann in lineage_anns]

        f_set = set(f_list)
        asked_in_round = set()
        for ann in lineage_anns:
            af = ann["asking_field"]
            if af in f_set:
                asked_in_round.add(af)
                if len(asked_in_round) == len(f_list):
                    asked_in_round.clear()

        chosen_field = next(f for f in f_list if f not in asked_in_round)
        return chosen_field, asked_questions

    def invoke_impact_scope_ai_for_answer(
        self,
        asking_inst,
        answer_doc_pos,
        answer_text,
        question_text,
        model_instance,
        prompt_version,
        provider_info,
        script_slots,
    ):
        """构造自 asking_inst 向上的活跃业务复合祖先链并调用 '影响范围判定' AI（含 [answer_doc_pos] 内依据定位）。
        返回 (impact_out, evidence_positions, target_inst_or_None)。
        """
        chain = []
        cur = asking_inst
        while cur is not None:
            if cur["voided"] or cur["type"] in INST.R6_BUILTIN_COMPOSITES:
                break
            chain.append(cur)
            pid = cur["parent_instance_id"]
            cur = self._find_composite_instance(pid) if pid is not None else None

        inst_items = []
        inst_by_pos = {}
        for c_inst in chain:
            c_entry = self._get_composite_type_entry(c_inst["type"])
            c_pos = self._derive_instance_position(c_inst)
            inst_by_pos[c_pos] = c_inst
            item = OrderedDict([
                ("position", c_pos),
                ("type_name", c_entry["name"]),
            ])
            if "description" in c_entry:
                item["type_description"] = c_entry["description"]
            item["rendered_sentence"] = RENDER.render_instance(self, c_inst["ident"])
            inst_items.append(item)

        ai_inp = OrderedDict([
            ("annotation_text", answer_text),
            ("question_text", question_text),
            ("instances", inst_items),
        ])
        imp_out, imp_loc, _ = self._invoke_unit_ai(
            asking_inst,
            "影响范围判定",
            None,
            ai_inp,
            [answer_doc_pos],
            model_instance,
            prompt_version,
            provider_info,
            script_slots,
        )
        if imp_out["propagate"] is False:
            return imp_out, None, None
        target_inst = inst_by_pos[imp_out["target_position"]]
        return imp_out, imp_loc["evidence_positions"], target_inst

    # =====================================================================
    # 公开第 7 层 Level D 能力：unit.guide_question（6.2）与 unit.impact_scope（6.3）
    # =====================================================================

    def guide_question(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id", "fake_ai"),
            optional=("root_params", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② root_params -> ③ model_instance/prompt_version -> ④ fake_ai
        eid = self._require_exec_id_lex(body["execution_id"])
        if "root_params" in body:
            validate_params_layer2(body["root_params"])
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层：① EXECUTION_NOT_FOUND -> ② EXECUTION_STATE_INVALID -> ③ ROOT_INSTANCE_NOT_FOUND
        #        -> ④ root_params 语义核对 -> ⑤ NO_GUIDANCE_PENDING -> ⑥ MODEL_INSTANCE_*
        ex = self._find_execution(eid)
        if ex is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        if ex["status"] != "执行中":
            return {"error": "EXECUTION_STATE_INVALID"}
        active_root = self._find_active_root_in_exec(eid)
        if active_root is None:
            return {"error": "ROOT_INSTANCE_NOT_FOUND"}

        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        root_entry = self._get_composite_type_entry(active_root["type"])
        root_tp = tp_map[active_root["type"]]
        self.validate_and_bind_params_layer3(eid, root_entry, root_tp, body.get("root_params"))

        selected = self.select_next_awaiting_guide_target(eid, plan, tp_map)
        if selected is None:
            return {"error": "NO_GUIDANCE_PENDING"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)

        asking_inst = selected["host_inst"]
        asking_field = selected["asking_field"]
        asked_questions = selected["asked_questions"]
        prob_rec = selected["problem"]
        prob_snap = self._snapshot_problem(prob_rec)
        asking_pos = self._derive_instance_position(asking_inst)

        params_by_inst = self.derive_bound_params_along_ancestors(
            asking_inst, plan, body.get("root_params")
        )
        asking_bound = params_by_inst[asking_inst["ident"]]
        ask_entry = self._get_composite_type_entry(asking_inst["type"])
        ask_tp = tp_map[asking_inst["type"]]
        f_def = next(f for f in ask_entry["fields"] if f["identifier"] == asking_field)
        f_plan = next(f for f in ask_tp["fields"] if f["identifier"] == asking_field)

        fq = f_def["quantity"]
        vk = f_plan["value_kind"]
        eff_fill_mode = "抽取"
        eff_options = None
        eff_base_type = None

        if fq != "列表":
            if vk == "引用":
                cands = self._get_ref_target_candidates(asking_inst, ask_entry, f_def, asking_bound)
                if len(cands) >= 1:
                    eff_fill_mode = "选择"
                    eff_options = [
                        OrderedDict([("key", str(idx)), ("label", lbl)])
                        for idx, (_, lbl) in enumerate(cands, 1)
                    ]
            elif vk == "内置值类型":
                if f_plan["fill_mode"] == "选择":
                    eff_fill_mode = "选择"
                    eff_options = self._get_value_select_options(f_def)
                else:
                    eff_fill_mode = "抽取"
                    eff_base_type = f_def["type"]

        fld_obj = OrderedDict([("name", f_def["name"])])
        if "description" in f_def:
            fld_obj["description"] = f_def["description"]
        fld_obj["fill_mode"] = eff_fill_mode
        if eff_fill_mode == "抽取":
            if eff_base_type is not None:
                fld_obj["type"] = OrderedDict([("base", eff_base_type)])
        else:
            fld_obj["options"] = eff_options

        ai_inp = OrderedDict([
            ("problem", self.project_previous_problem(prob_snap, include_candidate_sources=True)),
            ("field", fld_obj),
            ("asked_questions", asked_questions),
        ])
        ai_out, _, _ = self._invoke_unit_ai(
            asking_inst,
            "生成引导问题",
            asking_field,
            ai_inp,
            self._instance_material_positions(asking_inst),
            mi,
            pv,
            provider_info,
            script_slots,
        )

        out = OrderedDict([
            ("execution_id", eid),
            ("problem_id", prob_rec["problem_id"]),
            ("asking_instance_id", asking_inst["ident"]),
            ("asking_position", asking_pos),
            ("asking_field", asking_field),
            ("fill_mode", eff_fill_mode),
            ("asked_questions", asked_questions),
            ("question", ai_out["question"]),
        ])
        if eff_fill_mode == "选择":
            out["options"] = ai_out["options"]
        return {"ok": out}

    def impact_scope(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("instance_id", "problem_id", "answer_doc", "question_text", "fake_ai"),
            optional=("asking_field", "model_instance", "prompt_version"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② problem_id -> ③ asking_field -> ④ answer_doc -> ⑤ question_text -> ⑥ model/prompt -> ⑦ fake_ai
        iid = self._require_inst_id_lex(body["instance_id"])
        pid, _ = self._require_prob_id_lex(body["problem_id"])
        explicit_af = None
        if "asking_field" in body:
            explicit_af = self._require_ident_lex(body["asking_field"])
        ans_doc_pos = body["answer_doc"]
        if not isinstance(ans_doc_pos, str) or "error" in L.material_position(ans_doc_pos):
            return {"error": "MATERIAL_POSITION_INVALID"}
        ans_mp = L.material_position(ans_doc_pos)["ok"]
        if "start" in ans_mp:
            return {"error": "FORMAT_VALUE_INVALID"}
        q_txt = body["question_text"]
        if not AI._non_blank_no_control(q_txt):
            return {"error": "FORMAT_VALUE_INVALID"}
        mi, pv = self._validate_model_and_prompt_layer2(body)
        canon_script = self._validate_fake_ai_layer2(body)

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_IMMUTABLE -> ③ R6 内置拦截
        #        -> ④ PROBLEM_NOT_FOUND -> ⑤ PROBLEM_NOT_AWAITING_GUIDE
        #        -> ⑥ asking_field -> ⑦ answer_doc -> ⑧ MODEL_INSTANCE_*
        asking_inst = self._find_composite_instance(iid)
        if asking_inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if asking_inst["status"] == "已完成" or asking_inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        if asking_inst["type"] in INST.R6_BUILTIN_COMPOSITES:
            return {"error": "FORMAT_VALUE_INVALID"}

        eid = asking_inst["execution_id"]
        plan = self._get_or_derive_plan(eid)
        tp_map = self._type_plan_map(plan)
        prob_rec = self._find_problem_in_exec(eid, pid)
        if prob_rec is None:
            return {"error": "PROBLEM_NOT_FOUND"}
        p_info = self.resolve_awaiting_guide_problem_info(eid, plan, tp_map, prob_rec)
        if p_info is None or p_info["host_inst"]["ident"] != iid:
            return {"error": "PROBLEM_NOT_AWAITING_GUIDE"}

        ask_tp = tp_map[asking_inst["type"]]
        if explicit_af is not None:
            if explicit_af not in ask_tp["field_order"]:
                return {"error": "FIELD_NOT_DECLARED"}
            if explicit_af not in p_info["fields"]:
                return {"error": "FORMAT_VALUE_INVALID"}
            chosen_af = explicit_af
        else:
            chosen_af, _ = self._select_field_and_history_for_problem(eid, prob_rec, p_info["fields"])

        doc_rec = self._find_material_doc(eid, ans_mp["doc"])
        if doc_rec is None:
            return {"error": "MATERIAL_DOC_NOT_FOUND"}
        if doc_rec["source"] != "用户补充":
            return {"error": "FORMAT_VALUE_INVALID"}
        if any(a["material_doc"] == ans_doc_pos for a in self._annotations_by_exec.get(eid, ())):
            return {"error": "STORAGE_CONFLICT"}
        if len(chosen_af) > _annotation_col_width("asking_field_ident"):
            return {"error": "STORAGE_CONFLICT"}

        provider_info = self._check_model_enabled_layer3(mi)
        script_slots = AI.AiRuntime._prepare_runtime_script_slots(canon_script)

        imp_out, ev_positions, target_inst = self.invoke_impact_scope_ai_for_answer(
            asking_inst,
            ans_doc_pos,
            doc_rec["content"],
            q_txt,
            mi,
            pv,
            provider_info,
            script_slots,
        )
        if imp_out["propagate"] is False:
            ann_snap = self._record_annotation_internal(
                eid=eid,
                asking_inst=asking_inst,
                asking_field=chosen_af,
                problem_id=pid,
                material_doc=ans_doc_pos,
                question_text=q_txt,
                impact_status="NO_PROPAGATE",
                impact_reason=imp_out["reason"],
            )
            regen_inst = asking_inst
        else:
            ann_snap = self._record_annotation_internal(
                eid=eid,
                asking_inst=asking_inst,
                asking_field=chosen_af,
                problem_id=pid,
                material_doc=ans_doc_pos,
                question_text=q_txt,
                impact_status="PROPAGATED",
                target_inst=target_inst,
                evidence_positions=ev_positions,
                impact_reason=imp_out["reason"],
            )
            regen_inst = target_inst

        return {"ok": OrderedDict([
            ("annotation", ann_snap),
            ("propagate", imp_out["propagate"]),
            ("regen_start_instance_id", regen_inst["ident"]),
            ("regen_start_position", self._derive_instance_position(regen_inst)),
        ])}


# =====================================================================
# 统一事务执行包装与十一项强不变量后状态核对（verify_post_state）
# =====================================================================

LEVEL_B_METHODS = {
    "unit.value_field": "value_field",
    "unit.composite_field": "composite_field",
    "unit.list_field": "list_field",
    "unit.ref_field": "ref_field",
    "unit.type_check": "type_check",
    "unit.regenerate": "regenerate",
    "unit.lookup": "lookup",
}
LEVEL_C_METHODS = {
    "unit.reconstruct": "reconstruct",
}
LEVEL_D_METHODS = {
    "unit.guide_question": "guide_question",
    "unit.impact_scope": "impact_scope",
}
ALL_UNIT_CAPABILITIES = (
    set(LEVEL_B_METHODS.keys())
    | set(LEVEL_C_METHODS.keys())
    | set(LEVEL_D_METHODS.keys())
    | {"unit.render"}
)


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability == "unit.render":
        return RENDER.execute_with_state(capability, inp)
    if (capability not in LEVEL_B_METHODS
            and capability not in LEVEL_C_METHODS
            and capability not in LEVEL_D_METHODS):
        raise ValueError(f"未知能力：{capability}")

    if capability in LEVEL_D_METHODS:
        rt_cls = GuideRuntime
        method_name = LEVEL_D_METHODS[capability]
    elif capability in LEVEL_C_METHODS:
        rt_cls = ReconRuntime
        method_name = LEVEL_C_METHODS[capability]
    else:
        rt_cls = UnitAiRuntime
        method_name = LEVEL_B_METHODS[capability]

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
        res = getattr(rt, method_name)(body)
    except _AiInvocationAbort as ab:
        res = {"error": ab.code}
    except M.Bad as b:
        res = {"error": b.code}

    # 非调用期 AI 三类错误（如前置参数/状态错误、STORAGE_CONFLICT 等）严格整单回滚零副作用
    if "error" in res and res["error"] not in INVOCATION_AI_ERRORS:
        return res, before, copy.deepcopy(before)

    after = rt.export_state()
    return res, before, after


def verify_stage5_invariants(capability, inp, res, before, after, is_layer8=False):
    """完整核对 README 第三节第 9 小节（三）规定的十项强不变量。返回 None 表示通过，否则返回具体不一致原因。"""
    # 1. 只读配置守恒
    if after["library"] != before["library"]:
        return "不变量 1 违反：能力修改了 library 类型库状态"
    if "model_instances" in before and after.get("model_instances") != before["model_instances"]:
        return "不变量 1 违反：能力修改了 model_instances 模型配置状态"

    # 2. 只读能力与前置/脚本报错零副作用
    if capability in ("run.get_state", "unit.render"):
        return None if after == before else f"不变量 2 违反：只读能力 {capability} 执行后状态发生了变化"
    if "error" in res and res["error"] not in INVOCATION_AI_ERRORS:
        return None if after == before else f"不变量 2 违反：非 AI 调用期报错 ({res['error']}) 后状态未回滚至 before"
    if capability == "unit.guide_question":
        for ro_key in ("allocated_ids", "executions", "material_docs", "instances", "problems", "unassigned", "annotations"):
            if ro_key in before and after.get(ro_key) != before[ro_key]:
                return f"不变量 1/2 违反：unit.guide_question 修改了业务运行表 {ro_key}"

    # 3. 单调追加与不可篡改守恒（R1, R4, R7, G3）
    b_alloc = before["allocated_ids"]
    a_alloc = after["allocated_ids"]
    if a_alloc[:len(b_alloc)] != b_alloc:
        return "不变量 3 违反：allocated_ids 原有前缀被修改或删除"
    if len(a_alloc) != len(set(a_alloc)):
        return "不变量 3 违反：allocated_ids 存在重复标识（违反 G3）"

    if not is_layer8:
        if after["executions"] != before["executions"]:
            return f"不变量 3 违反：第 7 层能力 {capability} 修改了 executions"
        if after["material_docs"] != before["material_docs"]:
            return f"不变量 3 违反：第 7 层能力 {capability} 修改了 material_docs"
    else:
        b_docs_map = {(d["execution_id"], d["doc_no"]): d for d in before["material_docs"]}
        a_docs_map = {(d["execution_id"], d["doc_no"]): d for d in after["material_docs"]}
        for dk, bd in b_docs_map.items():
            if dk not in a_docs_map or a_docs_map[dk] != bd:
                return f"不变量 3 违反：既有 material_docs {dk} 被篡改或删除（违反 R4/R7）"

    b_probs_map = {(p["execution_id"], p["problem_id"]): p for p in before["problems"]}
    a_probs_map = {(p["execution_id"], p["problem_id"]): p for p in after["problems"]}
    immutable_prob_keys = (
        "problem_id", "problem_no", "execution_id", "kind",
        "position_kind", "position", "candidate_sources",
        "found_at", "judgment", "cause_problem_id",
    )
    for pk, bp in b_probs_map.items():
        ap = a_probs_map.get(pk)
        if ap is None:
            return f"不变量 3 违反：既有问题记录 {pk} 被删除（违反 R7）"
        for ik in immutable_prob_keys:
            if ap.get(ik) != bp.get(ik):
                return f"不变量 3 违反：既有问题 {pk} 的固定属性 {ik} 被篡改"
        if ap["steps"][:len(bp["steps"])] != bp["steps"]:
            return f"不变量 3 违反：既有问题 {pk} 的已有 steps 前缀被篡改"

    if "ai_cache" in before:
        b_cache = before["ai_cache"]
        a_cache = after["ai_cache"]
        if a_cache[:len(b_cache)] != b_cache:
            return "不变量 3 违反：既有 ai_cache 前缀被修改或删除"
        b_logs = before["ai_call_logs"]
        a_logs = after["ai_call_logs"]
        if a_logs[:len(b_logs)] != b_logs:
            return "不变量 3 违反：既有 ai_call_logs 前缀被修改或删除"

        cache_by_fp = {c["fingerprint"]: c for c in a_cache}
        known_fps = {c["fingerprint"] for c in b_cache}
        for lg in a_logs[len(b_logs):]:
            fp = lg.get("fingerprint")
            ch = lg.get("cache_hit")
            st = lg.get("status")
            if ch is False and st == "SUCCESS":
                if fp not in cache_by_fp:
                    return f"不变量 3 违反：新增 cache_hit=false & SUCCESS 日志指纹 {fp} 未写入 ai_cache"
                known_fps.add(fp)
            elif ch is False and st == "FAILED":
                if fp in known_fps:
                    return f"不变量 3 违反：已知缓存指纹 {fp} 却产生了 cache_hit=false 的 FAILED 日志"
            elif ch is True:
                if fp not in known_fps:
                    return f"不变量 3 违反：cache_hit=true 日志指纹 {fp} 在调用时刻尚不在 ai_cache 中"
        if known_fps != set(cache_by_fp.keys()):
            return "不变量 3 违反：after.ai_cache 中出现了无对应 SUCCESS 日志的孤儿缓存条目"

    if "annotations" in before:
        b_anns = before["annotations"]
        a_anns = after["annotations"]
        if "error" in res:
            if a_anns != b_anns:
                return f"不变量 2/3 违反：报错返回 ({res['error']}) 时 annotations 未回滚"
        else:
            b_ann_map = {(a["execution_id"], a["annotation_no"]): a for a in b_anns}
            a_ann_map = {(a["execution_id"], a["annotation_no"]): a for a in a_anns}
            for ak, ba in b_ann_map.items():
                if ak not in a_ann_map or a_ann_map[ak] != ba:
                    return f"不变量 3 违反：既有人工注解 {ak} 被修改或删除（违反 R7）"
            if capability in ("unit.guide_question", "run.mark_missing_temp", "run.confirm_missing_temp"):
                if a_anns != b_anns:
                    return f"不变量 3 违反：{capability} 不应新增或修改 annotations"
            elif capability in ("unit.impact_scope", "run.answer_local", "run.answer_with_impact"):
                if len(a_anns) != len(b_anns) + 1:
                    return f"不变量 3 违反：{capability} 成功返回应恰好新增 1 条人工注解"

    # 4. G4 不可变与作废留痕守恒
    b_insts = before["instances"]
    a_insts = after["instances"]
    if len(a_insts) < len(b_insts):
        return "不变量 4 违反：instances 发生了物理删除（违反 R2/R7）"
    a_inst_by_id = {x["instance_id"]: x for x in a_insts}
    for idx, bi in enumerate(b_insts):
        if a_insts[idx]["instance_id"] != bi["instance_id"]:
            return "不变量 4 违反：既有 instances 的物理顺序发生了改变"
        if bi["voided"] is True and a_insts[idx] != bi:
            return f"不变量 4 违反：已作废实例 {bi['instance_id']} 在执行后被篡改"

    # 找出本次新置作废的 COMPOSITE 实例及其活跃上层祖先链集合
    newly_voided_comps = [
        ai for bi, ai in zip(b_insts, a_insts[:len(b_insts)])
        if not bi["voided"] and ai["voided"]
    ]
    regen_ancestor_ids = set()
    for nv in newly_voided_comps:
        v_rsn = nv.get("void_reason")
        v_by = nv.get("voided_by")
        if not INST._plain_text_ok(v_rsn, quotes=False):
            return f"不变量 4 违反：新置作废实例 {nv['instance_id']} 的 void_reason 非无双引号普通文本：{v_rsn!r}"
        if not v_by or v_by not in a_inst_by_id:
            return f"不变量 4 违反：新置作废实例 {nv['instance_id']} 缺少有效 voided_by：{v_by!r}"
        cur_pid = nv.get("parent_instance_id")
        while cur_pid is not None and cur_pid in a_inst_by_id:
            regen_ancestor_ids.add(cur_pid)
            cur_pid = a_inst_by_id[cur_pid].get("parent_instance_id")

    for bi, ai in zip(b_insts, a_insts[:len(b_insts)]):
        if bi["status"] == "已完成" and not bi["voided"] and not ai["voided"]:
            if bi["instance_id"] not in regen_ancestor_ids and ai != bi:
                return f"不变量 4 违反：不在重新生成祖先链上的已完成实例 {bi['instance_id']} 被修改（违反 G4）"

    if capability == "unit.regenerate" and "ok" in res and res["ok"]["regenerated"] is True:
        exp_vby = res["ok"]["new_target_instance_id"]
        for nv in newly_voided_comps:
            if nv.get("voided_by") != exp_vby:
                return f"不变量 4 违反：unit.regenerate 新置作废实例 {nv['instance_id']} 的 voided_by ({nv.get('voided_by')}) 未统一指向 {exp_vby}"

    # 5. G1 未落地列表零脏项
    active_comps = [x for x in a_insts if not x["voided"]]
    active_comp_map = {x["instance_id"]: x for x in active_comps}
    active_leaf_map = {}
    for x in active_comps:
        for f_snap in x["fields"]:
            if f_snap["quantity"] == "列表":
                if f_snap["status"] in ("待处理", "受阻", "暂缺") and f_snap["items"] != []:
                    return f"不变量 5 违反：实例 {x['instance_id']} 未落地/暂缺列表字段 {f_snap['field']} (status={f_snap['status']}) 残留非空 items（违反 G1）"
                for it in f_snap["items"]:
                    if it["value_kind"] in ("字面量", "引用"):
                        active_leaf_map[it["item_id"]] = (x["execution_id"], it)

    # 核对不存在未绑入父字段的孤儿活跃 COMPOSITE 子实例
    for x in active_comps:
        if "parent_instance_id" in x:
            p = active_comp_map.get(x["parent_instance_id"])
            if p is None:
                return f"不变量 5/6 违反：活跃子实例 {x['instance_id']} 的父实例不存在或已作废"
            pf_snap = next((f for f in p["fields"] if f["field"] == x["parent_field"]), None)
            if pf_snap is None:
                return f"不变量 5 违反：活跃子实例 {x['instance_id']} 的 parent_field 未找到"
            if pf_snap["quantity"] == "列表":
                bound_cids = {it.get("child_instance_id") for it in pf_snap["items"]}
                if x["instance_id"] not in bound_cids:
                    return f"不变量 5 违反：活跃列表子实例 {x['instance_id']} 未绑定在父列表 items 中（违反 G1）"
            else:
                if pf_snap.get("result", {}).get("child_instance_id") != x["instance_id"]:
                    return f"不变量 5 违反：活跃子实例 {x['instance_id']} 未绑定在父单值字段 result 中"

    # 6. G2 零作废引用与零作废子绑定
    def _verify_active_ref_chain(eid, ref_tid, seen=None):
        if seen is None:
            seen = set()
        if ref_tid in seen:
            return False
        seen.add(ref_tid)
        if ref_tid in active_comp_map:
            c = active_comp_map[ref_tid]
            return c["execution_id"] == eid and "item_seq" in c
        if ref_tid in active_leaf_map:
            l_eid, l_it = active_leaf_map[ref_tid]
            if l_eid != eid:
                return False
            if l_it["value_kind"] == "引用":
                return _verify_active_ref_chain(eid, l_it["ref_target_id"], seen)
            return True
        return False

    for x in active_comps:
        x_eid = x["execution_id"]
        for f_snap in x["fields"]:
            ers = f_snap["items"] if f_snap["quantity"] == "列表" else ([f_snap["result"]] if "result" in f_snap else [])
            for er in ers:
                vk = er["value_kind"]
                if vk in ("下层实例", "定义数据"):
                    cid = er["child_instance_id"]
                    if cid not in active_comp_map or active_comp_map[cid]["execution_id"] != x_eid:
                        return f"不变量 6 违反：活跃实例 {x['instance_id']} 字段 {f_snap['field']} 指向不存在或已作废子实例 {cid}"
                elif vk == "引用":
                    rid = er["ref_target_id"]
                    if not _verify_active_ref_chain(x_eid, rid):
                        return f"不变量 6 违反：活跃实例 {x['instance_id']} 字段 {f_snap['field']} 持有作废或断裂引用 {rid}（违反 G2）"

    # 7. 实例完成与祖先联动守恒（规范五、16，含 6.4 暂缺人工确认封板扩展）
    b_inst_by_id = {x["instance_id"]: x for x in b_insts}
    if capability in LEVEL_B_METHODS or capability == "unit.impact_scope":
        for x in active_comps:
            b_prev = b_inst_by_id.get(x["instance_id"])
            was_completed = (b_prev is not None and b_prev["status"] == "已完成")
            if x["status"] == "已完成" and not was_completed:
                return f"不变量 7 违反：第 7 层非还原检查单元 {capability} 将实例 {x['instance_id']} 新置为 '已完成'"
            if capability == "unit.regenerate" and x["instance_id"] in regen_ancestor_ids and x["status"] != "处理中":
                return f"不变量 7 违反：unit.regenerate 重建祖先链上的实例 {x['instance_id']} 未保持 '处理中'"

    active_children_by_parent = {}
    for x in active_comps:
        if "parent_instance_id" in x:
            active_children_by_parent.setdefault(x["parent_instance_id"], []).append(x)

    is_confirm_complete = (
        capability == "run.confirm_missing_temp"
        and "ok" in res
        and res["ok"].get("decision") == "确认完成"
    )
    if capability == "run.confirm_missing_temp" and "ok" in res and res["ok"].get("decision") == "放弃":
        if after["instances"] != before["instances"]:
            return "不变量 7 违反：run.confirm_missing_temp(decision='放弃') 不应修改 instances"

    for x in active_comps:
        if x["status"] == "已完成":
            b_prev = b_inst_by_id.get(x["instance_id"])
            newly_completed = (b_prev is None or b_prev["status"] != "已完成")
            if newly_completed:
                allowed_f_st = {"已确认", "暂缺"} if is_confirm_complete else {"已确认"}
                if any(f["status"] not in allowed_f_st for f in x["fields"]):
                    return f"不变量 7 违反：新变为 '已完成' 的实例 {x['instance_id']} 含非法字段状态"
                for ch in active_children_by_parent.get(x["instance_id"], ()):
                    if ch["status"] != "已完成":
                        return f"不变量 7 违反：新变为 '已完成' 的实例 {x['instance_id']} 存在未完成活跃子实例 {ch['instance_id']}"
        else:
            # x 处于 '处理中'，其各级活跃祖先亦必处于 '处理中'
            cur_pid = x.get("parent_instance_id")
            while cur_pid is not None and cur_pid in active_comp_map:
                anc = active_comp_map[cur_pid]
                b_anc = b_inst_by_id.get(cur_pid)
                anc_newly_completed = (b_anc is None or b_anc["status"] != "已完成")
                if anc["status"] == "已完成" and anc_newly_completed:
                    return f"不变量 7 违反：子实例 {x['instance_id']} 尚处 '处理中'，其祖先 {cur_pid} 却被置为 '已完成'"
                cur_pid = anc.get("parent_instance_id")

    if is_confirm_complete:
        c_eid = inp["execution_id"]
        c_active = [
            x for x in active_comps
            if x["execution_id"] == c_eid and x["type"] not in INST.R6_BUILTIN_COMPOSITES
        ]
        if any(x["status"] != "已完成" for x in c_active):
            return "不变量 7 违反：确认完成后仍存在未封板为 '已完成' 的活跃业务复合实例"
        missing_count = 0
        for x in c_active:
            bx = b_inst_by_id[x["instance_id"]]
            bf_map = {f["field"]: f for f in bx["fields"]}
            for f in x["fields"]:
                if f["status"] == "暂缺":
                    missing_count += 1
                    bf = bf_map[f["field"]]
                    if (bf["status"] != "暂缺"
                            or f.get("provided_by") != bf.get("provided_by")
                            or f.get("provide_when") != bf.get("provide_when")):
                        return f"不变量 7 违反：确认完成篡改了实例 {x['instance_id']} 暂缺字段 {f['field']} 的说明"
        if missing_count == 0:
            return "不变量 7 违反：全树无暂缺字段却通过了 run.confirm_missing_temp"

    # 11（前半）. 活跃树上任意 '暂缺' 字段结构守恒
    for x in active_comps:
        for f_snap in x["fields"]:
            if f_snap["status"] == "暂缺":
                if f_snap["quantity"] == "列表" and f_snap.get("items") != []:
                    return f"不变量 11 违反：实例 {x['instance_id']} 暂缺列表字段 {f_snap['field']} 携带非空 items"
                if f_snap["quantity"] != "列表" and "result" in f_snap:
                    return f"不变量 11 违反：实例 {x['instance_id']} 暂缺单值字段 {f_snap['field']} 携带非空 result"
                if (not INST._plain_text_ok(f_snap.get("provided_by"), quotes=False)
                        or not INST._plain_text_ok(f_snap.get("provide_when"), quotes=False)):
                    return f"不变量 11 违反：实例 {x['instance_id']} 暂缺字段 {f_snap['field']} 缺少合法说明文本"

    if "error" in res:
        return None

    ok = res["ok"]

    # 8. 执行状态机对齐（第 8 层能力，覆盖 5.1 骨架口径与 6.4 三分支口径）
    if is_layer8:
        eid = inp["execution_id"]
        after_ex = next((e for e in after["executions"] if e["execution_id"] == eid), None)
        if after_ex is None:
            return f"不变量 8 违反：after.executions 中未找到 {eid}"
        expected_ex_summary = OrderedDict((k, v) for k, v in after_ex.items() if k != "plan")
        if ok["execution"] != expected_ex_summary:
            return "不变量 8 违反：ok.execution 与 after.executions 摘要不一致"
        if capability != "run.get_state":
            exec_active_biz = [
                x for x in active_comps
                if x["execution_id"] == eid and x["type"] not in INST.R6_BUILTIN_COMPOSITES
            ]
            active_root = next(
                (x for x in active_comps if x["execution_id"] == eid and "parent_instance_id" not in x),
                None,
            )
            exec_probs = [p for p in after["problems"] if p["execution_id"] == eid]
            superseded_pids = {p["cause_problem_id"] for p in exec_probs if "cause_problem_id" in p}
            has_unresolved_prob = any(
                "outcome" not in p and p["problem_id"] not in superseded_pids
                for p in exec_probs
            )

            if capability in ("run.answer_local", "run.answer_with_impact"):
                active_positions = {x["position"] for x in exec_active_biz}
                for p in exec_probs:
                    if "outcome" not in p and p["problem_id"] not in superseded_pids and p.get("hand_to") == "用户":
                        p_pos = p["position"]
                        on_active = any(
                            p_pos == ap or p_pos.startswith(ap + "/")
                            for ap in active_positions
                        )
                        if not on_active:
                            return f"不变量 8 违反：{capability} 后残留宿主已作废的悬空未结用户问题 {p['problem_id']} ({p_pos})"

            if capability in ("run.start_skeleton", "run.resume_skeleton"):
                has_unconfirmed_field = any(
                    f["status"] != "已确认"
                    for x in active_comps
                    if x["execution_id"] == eid
                    for f in x["fields"]
                )
                should_end_complete = (
                    active_root is not None
                    and active_root["status"] == "已完成"
                    and not has_unresolved_prob
                    and not has_unconfirmed_field
                )
                is_end_complete = (
                    ok["execution"]["status"] == "已结束" and ok["execution"].get("outcome") == "完成"
                )
                if is_end_complete != should_end_complete:
                    return (
                        f"不变量 8 违反：骨架执行结束状态 ({ok['execution']}) 与完成条件 "
                        f"(should_end_complete={should_end_complete}) 不一致"
                    )
            elif capability == "run.confirm_missing_temp":
                exp_outcome = "完成" if ok["decision"] == "确认完成" else "未完成"
                if ok["execution"]["status"] != "已结束" or ok["execution"].get("outcome") != exp_outcome:
                    return f"不变量 8 违反：run.confirm_missing_temp 执行终态不符合预期 ({ok['execution']})"
            else:
                # 6.4 正式第 8 层推进能力三分支结束判定
                all_f_statuses = [f["status"] for x in exec_active_biz for f in x["fields"]]
                has_pending = ("待处理" in all_f_statuses)
                has_guide = ("待引导" in all_f_statuses)
                has_blocked = ("受阻" in all_f_statuses)
                has_missing = ("暂缺" in all_f_statuses)

                if not has_pending and not has_guide and not has_blocked and not has_missing:
                    if (active_root is None
                            or active_root["status"] != "已完成"
                            or has_unresolved_prob
                            or ok["execution"]["status"] != "已结束"
                            or ok["execution"].get("outcome") != "完成"):
                        return f"不变量 8 违反：全树已确认无异常，执行应为 已结束/完成，实际为 {ok['execution']}"
                elif not has_pending and not has_guide and has_blocked:
                    if ok["execution"]["status"] != "已结束" or ok["execution"].get("outcome") != "未完成":
                        return f"不变量 8 违反：全树无待处理/待引导且含受阻字段，执行应为 已结束/未完成，实际为 {ok['execution']}"
                else:
                    if ok["execution"]["status"] != "执行中" or "outcome" in ok["execution"]:
                        return f"不变量 8 违反：活跃树仍含待引导或待确认暂缺，执行应保持 执行中，实际为 {ok['execution']}"

    # 9. 输出与库表同源一致
    if "instance" in ok:
        iid = ok["instance"]["instance_id"]
        if a_inst_by_id.get(iid) != ok["instance"]:
            return "不变量 9 违反：ok.instance 与 after.instances 对应记录不一致"
    if "child_instance" in ok:
        cid = ok["child_instance"]["instance_id"]
        if a_inst_by_id.get(cid) != ok["child_instance"]:
            return "不变量 9 违反：ok.child_instance 与 after.instances 对应记录不一致"
    if "child_instances" in ok:
        for ci in ok["child_instances"]:
            if a_inst_by_id.get(ci["instance_id"]) != ci:
                return "不变量 9 违反：ok.child_instances 元素与 after.instances 对应记录不一致"

    if capability == "unit.impact_scope":
        target_eid = ok["annotation"]["execution_id"]
        exp_anns = [a for a in after["annotations"] if a["execution_id"] == target_eid]
        if not exp_anns or ok["annotation"] != exp_anns[-1]:
            return "不变量 9 违反：unit.impact_scope 的 ok.annotation 与目标执行末尾新增注解不一致"

    if is_layer8 or capability == "unit.regenerate":
        if is_layer8:
            target_eid = inp["execution_id"]
        else:
            t_inst = a_inst_by_id[inp["target_instance_id"]]
            target_eid = t_inst["execution_id"]
        exp_insts = [x for x in after["instances"] if x["execution_id"] == target_eid]
        exp_probs = [p for p in after["problems"] if p["execution_id"] == target_eid]
        if ok["instances"] != exp_insts:
            return f"不变量 9 违反：{capability} 的 ok.instances 与 after.instances 过滤列表不一致"
        if ok["problems"] != exp_probs:
            return f"不变量 9 违反：{capability} 的 ok.problems 与 after.problems 过滤列表不一致"
        if capability == "unit.regenerate":
            new_logs = after["ai_call_logs"][len(before["ai_call_logs"]):]
            exp_hits = sum(1 for lg in new_logs if lg.get("cache_hit") is True and lg.get("status") == "SUCCESS")
            if ok["cache_hit_count"] != exp_hits:
                return f"不变量 9 违反：unit.regenerate 的 cache_hit_count ({ok['cache_hit_count']}) 与新增日志统计 ({exp_hits}) 不一致"
        if capability in ("run.answer_local", "run.mark_missing_temp", "run.answer_with_impact", "run.confirm_missing_temp"):
            exp_anns = [a for a in after["annotations"] if a["execution_id"] == target_eid]
            if ok["annotations"] != exp_anns:
                return f"不变量 9 违反：{capability} 的 ok.annotations 与 after.annotations 过滤列表不一致"
            if capability in ("run.answer_local", "run.answer_with_impact"):
                if not exp_anns or ok["annotation"] != exp_anns[-1]:
                    return f"不变量 9 违反：{capability} 的 ok.annotation 与末尾新增注解不一致"
            if capability == "run.mark_missing_temp":
                matched_p = next((p for p in exp_probs if p["problem_id"] == ok["problem"]["problem_id"]), None)
                if matched_p != ok["problem"]:
                    return "不变量 9 违反：run.mark_missing_temp 的 ok.problem 与 after.problems 对应记录不一致"
    elif capability in (
        "unit.value_field", "unit.composite_field", "unit.list_field",
        "unit.ref_field", "unit.type_check", "unit.reconstruct", "unit.lookup",
    ):
        target_eid = ok["instance"]["execution_id"]
        b_p_ids = {p["problem_id"] for p in before["problems"] if p["execution_id"] == target_eid}
        exp_new_probs = [
            p for p in after["problems"]
            if p["execution_id"] == target_eid and p["problem_id"] not in b_p_ids
        ]
        if ok["problems"] != exp_new_probs:
            return f"不变量 9 违反：{capability} 的 ok.problems 与本次新增问题切片不一致"

    if capability in (
        "unit.reconstruct", "run.execute", "run.resume",
        "run.answer_local", "run.mark_missing_temp", "run.answer_with_impact", "run.confirm_missing_temp",
    ):
        target_eid = inp["execution_id"] if is_layer8 else ok["instance"]["execution_id"]
        a_inst_eid_map = {x["instance_id"]: x["execution_id"] for x in after["instances"]}
        exp_una = [u for u in after["unassigned"] if a_inst_eid_map.get(u["instance_id"]) == target_eid]
        if ok["unassigned"] != exp_una:
            return f"不变量 9 违反：{capability} 的 ok.unassigned 与 after.unassigned 过滤列表不一致"

    # 10. 未归属收敛完整（5.8–6.4 第 8 层推进能力）
    if capability in (
        "run.execute", "run.resume",
        "run.answer_local", "run.mark_missing_temp", "run.answer_with_impact", "run.confirm_missing_temp",
    ):
        target_eid = inp["execution_id"]
        exec_active_comps = [x for x in active_comps if x["execution_id"] == target_eid]
        has_pending_field = any(
            f["status"] == "待处理"
            for x in exec_active_comps
            for f in x["fields"]
        )
        if not has_pending_field:
            active_ids_in_exec = {x["instance_id"] for x in exec_active_comps}
            for u in after["unassigned"]:
                if u["instance_id"] in active_ids_in_exec and u["status"] == "待汇总":
                    return f"不变量 10 违反：{capability} 正常返回且无待处理字段，但活跃实例 {u['instance_id']} 仍残留 '待汇总' 未归属记录"

        # 11（后半）. 第 8 层推进返回后活跃树不存在漏级联的下游字段
        after_ex_rec = next((e for e in after["executions"] if e["execution_id"] == target_eid), None)
        if after_ex_rec is not None and after_ex_rec.get("plan") is not None:
            tp_map_chk = UnitAiRuntime._type_plan_map(after_ex_rec["plan"])
            for x in exec_active_comps:
                if x["type"] in INST.R6_BUILTIN_COMPOSITES:
                    continue
                x_tp = tp_map_chk.get(x["type"])
                if x_tp is None:
                    continue
                f_snap_map = {f["field"]: f for f in x["fields"]}
                for fid_chk, f_snap in f_snap_map.items():
                    if f_snap["status"] not in ("待处理", "已确认"):
                        continue
                    in_deps = [
                        d for d in x_tp["dependencies"]
                        if d["to_field"] == fid_chk and d["from_kind"] == "字段"
                    ]
                    if not in_deps:
                        continue
                    any_tri = False
                    any_direct_missing = False
                    for d in in_deps:
                        fp_s = d["from_path"]
                        cur_s = x
                        seg_state = "ready"
                        for s_i, seg_n in enumerate(fp_s):
                            fs_cur = next((fs for fs in cur_s["fields"] if fs["field"] == seg_n), None)
                            if fs_cur is None or fs_cur["status"] in ("待处理", "待引导", "受阻"):
                                seg_state = "tri"
                                break
                            if fs_cur["status"] == "暂缺":
                                seg_state = "missing"
                                break
                            if s_i < len(fp_s) - 1:
                                er_c = fs_cur.get("result")
                                if er_c is None:
                                    seg_state = "ready"
                                    break
                                if er_c["value_kind"] in ("下层实例", "定义数据"):
                                    cur_s = active_comp_map.get(er_c["child_instance_id"])
                                    if cur_s is None:
                                        seg_state = "tri"
                                        break
                                else:
                                    seg_state = "ready"
                                    break
                        if seg_state == "tri":
                            any_tri = True
                            break
                        if seg_state == "missing":
                            any_direct_missing = True
                    if not any_tri and any_direct_missing:
                        return (
                            f"不变量 11 违反：实例 {x['instance_id']} 字段 {fid_chk} "
                            f"前置依赖全部脱离三态且存在暂缺入边，但状态仍为 {f_snap['status']!r}"
                        )

    return None


def verify_post_state(capability, inp, res, before, after):
    if capability == "unit.render":
        return RENDER.verify_post_state(capability, inp, res, before, after)
    if capability not in ALL_UNIT_CAPABILITIES:
        return f"后状态核对尚未支持：{capability}"
    return verify_stage5_invariants(capability, inp, res, before, after, is_layer8=False)


def run(capability, inp):
    res, _, _ = execute_with_state(capability, inp)
    return res
