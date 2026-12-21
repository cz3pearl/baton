#!/usr/bin/env python3
"""问题表配置、问题记录与字段状态联动的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》一、3，五、2，五、11，五、12（G1、G4），五、13，五、16 及库表设计原则 R3、R7：
继承扩展 reference_inst.InstRuntime，复用 reference_lex、reference_syntax.expression、reference_model，
从 docs/tests/README.md 第三节第 8 小节步骤 4.4 的 SQL 代码块机械解析全部 VARCHAR(N) 列宽，
完整实现步骤 4.4 的无状态能力 prob.table_config 与 5 个有状态能力 prob.record、prob.append_step、
prob.resolve（含字段级与已落地列表项级两种粒度的 run_field_state / run_field_value 原子同步及 G4 回滚）、
prob.get、prob.list，以及前置 state.problems 联合校验、快照导出与后状态机械核对。
"""
from collections import OrderedDict
import copy
import os
import re

import reference_inst as INST
import reference_lex as L
import reference_model as M
import reference_syntax as S

CaseStateError = INST.CaseStateError

HERE = os.path.dirname(os.path.abspath(__file__))
README_PATH = os.path.normpath(os.path.join(HERE, "..", "README.md"))


def _make_problem_config(kind, phase, default_action, default_treatment, hand_to, blocks_field, target_field_status=None):
    cfg = OrderedDict([
        ("kind", kind),
        ("phase", phase),
        ("default_action", default_action),
        ("default_treatment", default_treatment),
        ("hand_to", hand_to),
        ("blocks_field", blocks_field),
    ])
    if target_field_status is not None:
        cfg["target_field_status"] = target_field_status
    cfg["handler_registered"] = False
    return cfg


PROBLEM_CONFIGS = [
    _make_problem_config(
        "缺失", "填写", "LOOKUP_OR_RELIST",
        "值：按查找顺序接着找（回查、推断）。列表：重新列项",
        "用户", True, "待引导",
    ),
    _make_problem_config(
        "来源不成立", "填写", "REVOKE_AND_NEXT_LOOKUP",
        "撤销这个值，按查找顺序从下一步接着找",
        "用户", True, "待引导",
    ),
    _make_problem_config(
        "不清楚", "填写", "REEXTRACT_OR_ASK_REL_TIME",
        "重新抽取（列表重新列项；相对时间无法比较的，不重试，直接请用户确认两者的先后）",
        "用户", True, "待引导",
    ),
    _make_problem_config(
        "矛盾", "填写", "REEXTRACT_UNUSED_OR_REGENERATE",
        "涉及的字段还没有被后面的字段用到的，只重新抽取这些字段；否则本实例重新生成",
        "用户", True, "待引导",
    ),
    _make_problem_config(
        "遗漏", "填写", "REGENERATE_INSTANCE",
        "本实例重新生成",
        "用户", True, "待引导",
    ),
    _make_problem_config(
        "未列全", "填写", "RELIST",
        "重新列项",
        "用户", True, "待引导",
    ),
    _make_problem_config(
        "定义失败", "填写", "REDEFINE_AND_DIAGNOSE",
        "带着失败原因重新定义；仍不通过就排查原因：素材原因转为缺失或矛盾直接交给用户，定义原因交给设计",
        "设计", True, "受阻",
    ),
    _make_problem_config(
        "重复", "填写", "RELIST_NO_MERGE",
        "不合并，重新列项",
        "设计", True, "受阻",
    ),
    _make_problem_config(
        "不收敛", "填写", "RELOCATE_OR_REDEFINE",
        "重新定位出处或重新定义（超过上限的不重试）",
        "设计", True, "受阻",
    ),
    _make_problem_config(
        "未归属", "填写", "BUBBLE_TO_PARENT",
        "逐层交给上层，上层已经覆盖的就消去",
        "设计", False, None,
    ),
    _make_problem_config(
        "派发不足", "填写", "ADOPT_AND_REPORT",
        "回查核验通过后照常采用",
        "设计", False, None,
    ),
    _make_problem_config(
        "版本不可用", "链接", "NONE",
        "无自动处理",
        "设计", False, None,
    ),
    _make_problem_config(
        "版本冲突", "链接", "NONE",
        "无自动处理",
        "设计", False, None,
    ),
    _make_problem_config(
        "输入不匹配", "链接", "NONE",
        "无自动处理",
        "前一环节", False, None,
    ),
]

CONFIG_BY_KIND = OrderedDict((c["kind"], c) for c in PROBLEM_CONFIGS)

VERIFICATION_NAMES = {
    "抽取查找",
    "类型检查",
    "列表项数检查",
    "推断核验",
    "回查核验",
    "列全核验",
    "还原检查",
    "动态定义静态检查",
    "动态定义链接检查",
    "动态定义还原检查",
    "求值类型检查",
    "收敛核验",
    "递归深度检查",
    "链接校验",
}

EXPR_RESULTS = ("不成立", "不清楚", "因空不成立", "类型不相容")
RESOLVE_ACTIONS = ("交给用户", "交给设计", "自动解决", "用户补充解决", "记为暂缺", "转为其他问题")
HAND_TO_VALUES = ("用户", "设计", "前一环节")
OUTCOME_VALUES = (
    "已解决（自动）",
    "已解决（用户补充）",
    "暂缺",
    "已转为其他问题",
    "已交给设计",
    "执行未开始",
)


def _load_stage44_column_widths(readme_path):
    """从 docs/tests/README.md 第三节第 8 小节步骤 4.4 的 SQL 代码块机械读取 VARCHAR(N) 列宽。"""
    with open(readme_path, encoding="utf-8") as fh:
        readme = fh.read()
    section_pos = readme.find("### 8. 运行底座（计划 4.1–4.6）")
    assert section_pos >= 0, f"未能在 {readme_path} 找到第三节第 8 小节标题"
    anchor = "3. **步骤 `4.4` 建表与补加外键："
    pos = readme.find(anchor, section_pos)
    assert pos >= 0, f"未能在 {readme_path} 找到步骤 4.4 建表锚点"
    fence_start = "```sql\n"
    s = readme.find(fence_start, pos)
    assert s > pos, f"未能在 {readme_path} 步骤 4.4 锚点后找到 SQL 代码块"
    s += len(fence_start)
    e = readme.find("\n```", s)
    assert e > s, f"未能在 {readme_path} 完整提取步骤 4.4 SQL 代码块"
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

    expected_tables = {"run_problem", "run_problem_material", "run_problem_step"}
    assert set(widths.keys()) == expected_tables, (
        f"未能从 {readme_path} 完整解析 4.4 三张表的文字列宽：{set(widths.keys())}"
    )
    return widths


STAGE44_COLUMN_WIDTHS = _load_stage44_column_widths(README_PATH)


def _prob_col_width(table, col):
    return STAGE44_COLUMN_WIDTHS[table][col]


def _parse_problem_id(val):
    """解析问题标识 pN（N 为 1..2147483647 正整数，无前导零）；失败返回 None，成功返回整数 N。"""
    if not isinstance(val, str):
        return None
    m = re.fullmatch(rf"p({L.POS_INT})", val)
    if not m:
        return None
    n = int(m.group(1))
    return n if 1 <= n <= L.MAX_INT else None


# =====================================================================
# 无状态能力：prob.table_config
# =====================================================================

def table_config(inp):
    if not isinstance(inp, dict):
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    for v in inp.values():
        if v is None or v == {} or v == []:
            return {"error": "FORMAT_STRUCTURE_INVALID"}
    for k in inp:
        if k != "kind":
            return {"error": "FORMAT_KEY_UNKNOWN"}
    if "kind" not in inp:
        return {"ok": OrderedDict([("entries", copy.deepcopy(PROBLEM_CONFIGS))])}
    kind = inp["kind"]
    if not isinstance(kind, str) or kind not in CONFIG_BY_KIND:
        return {"error": "PROBLEM_KIND_UNKNOWN"}
    return {"ok": OrderedDict([("entry", copy.deepcopy(CONFIG_BY_KIND[kind]))])}


# =====================================================================
# 有状态运行态：ProbRuntime（继承 InstRuntime）
# =====================================================================

class ProbRuntime(INST.InstRuntime):
    """步骤 4.4 运行态：在 InstRuntime 基础上管理 run_problem、run_problem_material、run_problem_step 及字段受阻外键。"""

    def _allowed_state_keys(self):
        return super()._allowed_state_keys() | {"problems"}

    def _allow_blocked_in_state(self):
        return True

    def _load_state(self, state, capability=None, state_present=False):
        self._problems_by_exec = OrderedDict()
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

        inst_keys = super()._allowed_state_keys()
        inst_state = {k: v for k, v in state.items() if k in inst_keys}
        super()._load_state(inst_state, capability=capability, state_present=True)

        for ex in self.executions:
            self._problems_by_exec[ex["execution_id"]] = []

        self._load_problems_state(state.get("problems", []))
        self._verify_blocked_field_foreign_keys()

    def _find_problem_in_exec(self, eid, problem_id):
        pno = _parse_problem_id(problem_id)
        probs = self._problems_by_exec.get(eid)
        if pno is None or not probs or pno > len(probs):
            return None
        return probs[pno - 1]

    def _verify_blocked_field_foreign_keys(self):
        """核对 state.instances 中所有 '受阻' 字段与结果引用的 blocked_by_problem 外键合法且为阻塞类已交设计问题。"""
        for row in self.instance_rows:
            if row["node_kind"] != "COMPOSITE":
                continue
            eid = row["execution_id"]
            for fid, f_rec in row["fields"].items():
                refs_to_check = []
                if f_rec["status"] == "受阻":
                    refs_to_check.append((f"instance({row['ident']}).field({fid})", f_rec["blocked_by_problem"]))
                if f_rec["quantity"] != "列表":
                    er = f_rec.get("result")
                    if er is not None and er["status"] == "受阻":
                        refs_to_check.append((f"instance({row['ident']}).field({fid}).result", er["blocked_by_problem"]))
                else:
                    for it in f_rec["items"]:
                        if it["status"] == "受阻":
                            refs_to_check.append(
                                (f"instance({row['ident']}).field({fid}).item({it['item_id']})", it["blocked_by_problem"])
                            )
                for where, pid in refs_to_check:
                    prob = self._find_problem_in_exec(eid, pid)
                    if prob is None:
                        raise CaseStateError(f"{where} 引用的 blocked_by_problem ({pid!r}) 在执行 {eid} 中不存在")
                    cfg = CONFIG_BY_KIND[prob["kind"]]
                    if prob["hand_to"] != "设计" or prob["outcome"] != "已交给设计" or not cfg["blocks_field"]:
                        raise CaseStateError(
                            f"{where} 引用的 blocked_by_problem ({pid!r}) 必须是 blocks_field==true 且已交给设计的问题"
                        )

    def _validate_found_at_layer2(self, fa):
        """第 2 层第 ⑤ 步：校验 found_at 子对象结构、键集合、定义位置词法与成员/版本/check_text/核验名规则。"""
        if not isinstance(fa, dict) or not fa:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for v in fa.values():
            if v is None or v == {} or v == []:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for k in fa:
            if k not in ("kind", "position", "check_text", "name"):
                raise M.Bad("FORMAT_KEY_UNKNOWN")
        if "kind" not in fa:
            raise M.Bad("FORMAT_KEY_MISSING")
        fkind = fa["kind"]
        if not isinstance(fkind, str) or fkind not in ("校验", "核验"):
            raise M.Bad("FORMAT_VALUE_INVALID")

        if fkind == "校验":
            if "name" in fa or "position" not in fa:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            pos = fa["position"]
            if not isinstance(pos, str) or "error" in L.def_position(pos):
                raise M.Bad("DEF_POSITION_INVALID")
            dp = L.def_position(pos)["ok"]
            tp = dp["type"]
            mem = dp.get("member")
            if mem is None or ("type_check" not in mem and "field_check" not in mem):
                raise M.Bad("FORMAT_VALUE_INVALID")
            if tp["kind"] == "builtin":
                if "check_text" in fa:
                    raise M.Bad("FORMAT_VALUE_INVALID")
            elif tp["kind"] == "static":
                if "version" not in tp or "check_text" in fa:
                    raise M.Bad("FORMAT_VALUE_INVALID")
            else:
                # dynamic (dyn/...)
                if "check_text" not in fa or not INST._plain_text_ok(fa["check_text"], quotes=True):
                    raise M.Bad("FORMAT_VALUE_INVALID")
            return {
                "kind": "校验",
                "position": pos,
                "check_text": fa.get("check_text"),
            }

        # fkind == "核验"
        if "position" in fa or "check_text" in fa or "name" not in fa:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        vname = fa["name"]
        if not isinstance(vname, str) or vname not in VERIFICATION_NAMES:
            raise M.Bad("FORMAT_VALUE_INVALID")
        return {
            "kind": "核验",
            "name": vname,
        }

    def _validate_judgment_layer2(self, jg):
        """第 2 层第 ⑥ 步：校验 judgment 子对象结构、键集合、系统计算表达式句法或判断文本/依据素材位置词法。"""
        if not isinstance(jg, dict) or not jg:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for v in jg.values():
            if v is None or v == {} or v == []:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for k in jg:
            if k not in ("kind", "expression", "result", "conclusion", "evidence", "reason"):
                raise M.Bad("FORMAT_KEY_UNKNOWN")
        if "kind" not in jg:
            raise M.Bad("FORMAT_KEY_MISSING")
        jkind = jg["kind"]
        if not isinstance(jkind, str) or jkind not in ("系统计算", "判断"):
            raise M.Bad("FORMAT_VALUE_INVALID")

        if jkind == "系统计算":
            if set(jg.keys()) != {"kind", "expression", "result"}:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            expr = jg["expression"]
            if not isinstance(expr, str):
                raise M.Bad("FORMAT_VALUE_INVALID")
            if "error" in S.expression(expr):
                raise M.Bad("EXPRESSION_INVALID")
            res = jg["result"]
            if not isinstance(res, str) or res not in EXPR_RESULTS:
                raise M.Bad("FORMAT_VALUE_INVALID")
            return {
                "kind": "系统计算",
                "expression": expr,
                "result": res,
            }

        # jkind == "判断"
        if "expression" in jg or "result" in jg or "conclusion" not in jg or "reason" not in jg:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if "evidence" in jg and not isinstance(jg["evidence"], list):
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        conc = jg["conclusion"]
        rsn = jg["reason"]
        if not INST._plain_text_ok(conc) or not INST._plain_text_ok(rsn):
            raise M.Bad("FORMAT_VALUE_INVALID")
        ev_list = []
        for ev in jg.get("evidence", ()):
            if not isinstance(ev, str) or "error" in L.material_position(ev):
                raise M.Bad("MATERIAL_POSITION_INVALID")
            ev_list.append(ev)
        return {
            "kind": "判断",
            "conclusion": conc,
            "evidence": ev_list,
            "reason": rsn,
        }

    def _resolve_filling_problem_position(self, eid, pos_text):
        """在本执行内解析填写期问题实例位置，返回 (target_inst_row, field_ident_or_None, field_def_or_None)。
        实例/列表项不存在或 stage 不符抛 M.Bad('INSTANCE_NOT_FOUND')；字段未声明抛 M.Bad('FIELD_NOT_DECLARED')。
        """
        ex = self._find_execution(eid)
        p = L.instance_position(pos_text)["ok"]
        if p["stage"] != ex["stage"]:
            raise M.Bad("INSTANCE_NOT_FOUND")
        cur = self._find_composite_instance(p["root"])
        if cur is None or cur["execution_id"] != eid or cur["parent_instance_id"] is not None:
            raise M.Bad("INSTANCE_NOT_FOUND")
        path = p["path"]
        if not path:
            return cur, None, None

        for seg in path[:-1]:
            if cur["node_kind"] != "COMPOSITE":
                raise M.Bad("INSTANCE_NOT_FOUND")
            nxt = self._find_any_instance(seg["id"])
            if (nxt is None or nxt["execution_id"] != eid
                    or nxt["parent_instance_id"] != cur["ident"]
                    or nxt["parent_field"] != seg["field"]):
                raise M.Bad("INSTANCE_NOT_FOUND")
            cur = nxt

        last = path[-1]
        if cur["node_kind"] != "COMPOSITE":
            raise M.Bad("INSTANCE_NOT_FOUND")
        if "id" in last:
            nxt = self._find_any_instance(last["id"])
            if (nxt is None or nxt["execution_id"] != eid
                    or nxt["parent_instance_id"] != cur["ident"]
                    or nxt["parent_field"] != last["field"]):
                raise M.Bad("INSTANCE_NOT_FOUND")
            return nxt, None, None

        t_entry = self._get_composite_type_entry(cur["type"])
        f_def = next((f for f in t_entry["fields"] if f["identifier"] == last["field"]), None)
        if f_def is None:
            raise M.Bad("FIELD_NOT_DECLARED")
        return cur, last["field"], f_def

    def _check_problem_storage_widths(self, is_link_kind, pos_text, field_ident, fa_parsed, jg_parsed):
        if is_link_kind:
            if len(pos_text) > _prob_col_width("run_problem", "def_position_text"):
                raise M.Bad("STORAGE_CONFLICT")
        else:
            if field_ident is not None and len(field_ident) > _prob_col_width("run_problem", "field_ident"):
                raise M.Bad("STORAGE_CONFLICT")

        fa_text = fa_parsed["position"] if fa_parsed["kind"] == "校验" else fa_parsed["name"]
        if len(fa_text) > _prob_col_width("run_problem", "found_at_text"):
            raise M.Bad("STORAGE_CONFLICT")
        if fa_parsed.get("check_text") is not None:
            if len(fa_parsed["check_text"]) > _prob_col_width("run_problem", "found_check_text"):
                raise M.Bad("STORAGE_CONFLICT")

        if jg_parsed["kind"] == "系统计算":
            if len(jg_parsed["expression"]) > _prob_col_width("run_problem", "expr_text"):
                raise M.Bad("STORAGE_CONFLICT")
        else:
            if (len(jg_parsed["conclusion"]) > _prob_col_width("run_problem", "conclusion")
                    or len(jg_parsed["reason"]) > _prob_col_width("run_problem", "reason")):
                raise M.Bad("STORAGE_CONFLICT")

    def _valid_state_lifecycle(self, kind, hand_to, outcome):
        """核对前置 state.problems 中 (kind, hand_to, outcome) 组合满足 chk_run_problem_lifecycle 与问题表配置。"""
        cfg = CONFIG_BY_KIND[kind]
        if cfg["phase"] == "链接":
            return hand_to == cfg["hand_to"] and outcome == "执行未开始"
        if kind == "派发不足":
            return hand_to == "设计" and outcome == "已交给设计"
        if cfg["hand_to"] == "用户":
            return (hand_to, outcome) in (
                (None, None),
                ("用户", None),
                (None, "已解决（自动）"),
                ("用户", "已解决（用户补充）"),
                ("用户", "暂缺"),
            )
        # 填写期交给设计的问题（定义失败、重复、不收敛、未归属）
        valid_pairs = {
            (None, None),
            (None, "已解决（自动）"),
            ("设计", "已交给设计"),
        }
        if kind == "定义失败":
            valid_pairs.add((None, "已转为其他问题"))
        return (hand_to, outcome) in valid_pairs

    def _load_problems_state(self, raw_probs):
        if not isinstance(raw_probs, list):
            raise CaseStateError("state.problems 必须是数组")

        prob_allowed = {
            "problem_id", "problem_no", "execution_id", "kind", "position",
            "candidate_sources", "found_at", "judgment", "cause_problem_id",
            "steps", "hand_to", "outcome",
        }
        prob_required = {"problem_id", "execution_id", "kind", "position", "found_at", "judgment"}

        for idx, rp in enumerate(raw_probs):
            where = f"state.problems[{idx}]"
            if not isinstance(rp, dict) or not rp:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in rp.items():
                if v is None or v == {} or (k != "steps" and v == []):
                    raise CaseStateError(f"{where}.{k} 不能为 null 或非法空容器")
            if not set(rp.keys()) <= prob_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(rp.keys()) - prob_allowed)}")
            if not prob_required <= set(rp.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(prob_required - set(rp.keys()))}")

            eid = rp["execution_id"]
            if not isinstance(eid, str) or eid not in self._problems_by_exec:
                raise CaseStateError(f"{where}.execution_id 在 state.executions 中不存在：{eid!r}")

            pno = _parse_problem_id(rp["problem_id"])
            if pno is None:
                raise CaseStateError(f"{where}.problem_id 必须是合法 pN：{rp['problem_id']!r}")
            if "problem_no" in rp:
                pno_val = rp["problem_no"]
                if not (isinstance(pno_val, int) and not isinstance(pno_val, bool) and pno_val == pno):
                    raise CaseStateError(f"{where}.problem_no 必须等于 {pno}：{pno_val!r}")

            probs_of_exec = self._problems_by_exec[eid]
            expected_no = len(probs_of_exec) + 1
            if pno != expected_no:
                raise CaseStateError(
                    f"{where}.problem_id 同一执行 ({eid}) 下必须从 p1 连续递增，期望 p{expected_no}，实际 {rp['problem_id']!r}"
                )

            kind = rp["kind"]
            if not isinstance(kind, str) or kind not in CONFIG_BY_KIND:
                raise CaseStateError(f"{where}.kind 不在 14 种问题中：{kind!r}")
            cfg = CONFIG_BY_KIND[kind]
            is_link_kind = (cfg["phase"] == "链接")

            pos = rp["position"]
            if not isinstance(pos, str):
                raise CaseStateError(f"{where}.position 必须是字符串")
            inst_row = None
            f_ident = None
            f_def = None
            if is_link_kind:
                if "error" in L.def_position(pos):
                    raise CaseStateError(f"{where}.position 链接期问题必须是合法定义位置：{pos!r}")
            else:
                if "error" in L.instance_position(pos):
                    raise CaseStateError(f"{where}.position 填写期问题必须是合法实例位置：{pos!r}")
                try:
                    inst_row, f_ident, f_def = self._resolve_filling_problem_position(eid, pos)
                except M.Bad as b:
                    raise CaseStateError(f"{where}.position 在本执行中无效 ({b.code})：{pos!r}")

            cand_srcs = []
            if "candidate_sources" in rp:
                cs_raw = rp["candidate_sources"]
                if is_link_kind or not isinstance(cs_raw, list) or not cs_raw:
                    raise CaseStateError(f"{where}.candidate_sources 不合法")
                if f_def is None or f_def["quantity"] != "列表":
                    raise CaseStateError(f"{where}.candidate_sources 仅允许未带项标识的声明列表字段问题携带")
                for m_i, mp_str in enumerate(cs_raw):
                    if not isinstance(mp_str, str) or "error" in L.material_position(mp_str):
                        raise CaseStateError(f"{where}.candidate_sources[{m_i}] 词法不合法：{mp_str!r}")
                    try:
                        self._validate_material_in_exec(eid, mp_str)
                    except M.Bad as b:
                        raise CaseStateError(f"{where}.candidate_sources[{m_i}] 在本执行无效 ({b.code})：{mp_str!r}")
                    cand_srcs.append(mp_str)

            try:
                fa_parsed = self._validate_found_at_layer2(rp["found_at"])
                jg_parsed = self._validate_judgment_layer2(rp["judgment"])
                for ev in jg_parsed.get("evidence", ()):
                    self._validate_material_in_exec(eid, ev)
                self._check_problem_storage_widths(is_link_kind, pos, f_ident, fa_parsed, jg_parsed)
            except M.Bad as b:
                raise CaseStateError(f"{where} 内部字段不合法 ({b.code})")

            cause_pid = None
            if "cause_problem_id" in rp:
                cp_no = _parse_problem_id(rp["cause_problem_id"])
                if cp_no is None or cp_no >= pno:
                    raise CaseStateError(
                        f"{where}.cause_problem_id 必须指向同一执行中 problem_no < {pno} 的问题：{rp['cause_problem_id']!r}"
                    )
                cause_pid = f"p{cp_no}"

            raw_steps = rp.get("steps", [])
            if not isinstance(raw_steps, list):
                raise CaseStateError(f"{where}.steps 必须是数组")
            if is_link_kind and raw_steps:
                raise CaseStateError(f"{where}.steps 链接期问题不能包含处理步骤")
            steps_list = []
            for s_i, rs in enumerate(raw_steps, 1):
                swhere = f"{where}.steps[{s_i - 1}]"
                if not isinstance(rs, dict) or not rs:
                    raise CaseStateError(f"{swhere} 必须是非空对象")
                for sk, sv in rs.items():
                    if sv is None:
                        raise CaseStateError(f"{swhere}.{sk} 不能为 null")
                if not set(rs.keys()) <= {"step_no", "action", "result"}:
                    raise CaseStateError(f"{swhere} 含未知键")
                if "action" not in rs or "result" not in rs:
                    raise CaseStateError(f"{swhere} 缺少 action 或 result")
                if "step_no" in rs:
                    sno = rs["step_no"]
                    if not (isinstance(sno, int) and not isinstance(sno, bool) and sno == s_i):
                        raise CaseStateError(f"{swhere}.step_no 必须从 1 连续递增（期望 {s_i}）")
                act, res_txt = rs["action"], rs["result"]
                if not INST._plain_text_ok(act) or not INST._plain_text_ok(res_txt):
                    raise CaseStateError(f"{swhere} action 与 result 必须为合法普通文本")
                if (len(act) > _prob_col_width("run_problem_step", "action")
                        or len(res_txt) > _prob_col_width("run_problem_step", "result")):
                    raise CaseStateError(f"{swhere} action 或 result 超过列宽上限")
                steps_list.append({
                    "step_no": s_i,
                    "action": act,
                    "result": res_txt,
                })

            hand_to = rp.get("hand_to")
            outcome = rp.get("outcome")
            if hand_to is not None and (not isinstance(hand_to, str) or hand_to not in HAND_TO_VALUES):
                raise CaseStateError(f"{where}.hand_to 取值不合法：{hand_to!r}")
            if outcome is not None and (not isinstance(outcome, str) or outcome not in OUTCOME_VALUES):
                raise CaseStateError(f"{where}.outcome 取值不合法：{outcome!r}")
            if not self._valid_state_lifecycle(kind, hand_to, outcome):
                raise CaseStateError(
                    f"{where} 生命周期组合 (kind={kind!r}, hand_to={hand_to!r}, outcome={outcome!r}) 不合规范"
                )

            probs_of_exec.append({
                "problem_id": f"p{pno}",
                "problem_no": pno,
                "execution_id": eid,
                "kind": kind,
                "position_kind": "定义位置" if is_link_kind else "实例位置",
                "instance_row": inst_row,
                "field_ident": f_ident,
                "def_position_text": pos if is_link_kind else None,
                "candidate_sources": cand_srcs,
                "found_at": fa_parsed,
                "judgment": jg_parsed,
                "cause_problem_id": cause_pid,
                "steps": steps_list,
                "hand_to": hand_to,
                "outcome": outcome,
            })

    # =====================================================================
    # ProblemSnapshot 序列化与统一状态导出
    # =====================================================================

    def _snapshot_problem(self, prob):
        if prob["position_kind"] == "定义位置":
            pos_str = prob["def_position_text"]
        else:
            pos_str = self._derive_instance_position(prob["instance_row"])
            if prob["field_ident"] is not None:
                pos_str = f"{pos_str}/{prob['field_ident']}"

        fa = prob["found_at"]
        if fa["kind"] == "校验":
            fa_out = OrderedDict([
                ("kind", "校验"),
                ("position", fa["position"]),
            ])
            if fa.get("check_text") is not None:
                fa_out["check_text"] = fa["check_text"]
        else:
            fa_out = OrderedDict([
                ("kind", "核验"),
                ("name", fa["name"]),
            ])

        jg = prob["judgment"]
        if jg["kind"] == "系统计算":
            jg_out = OrderedDict([
                ("kind", "系统计算"),
                ("expression", jg["expression"]),
                ("result", jg["result"]),
            ])
        else:
            jg_out = OrderedDict([
                ("kind", "判断"),
                ("conclusion", jg["conclusion"]),
            ])
            if jg.get("evidence"):
                jg_out["evidence"] = list(jg["evidence"])
            jg_out["reason"] = jg["reason"]

        out = OrderedDict([
            ("problem_id", prob["problem_id"]),
            ("problem_no", prob["problem_no"]),
            ("execution_id", prob["execution_id"]),
            ("kind", prob["kind"]),
            ("position_kind", prob["position_kind"]),
            ("position", pos_str),
        ])
        if prob["candidate_sources"]:
            out["candidate_sources"] = list(prob["candidate_sources"])
        out["found_at"] = fa_out
        out["judgment"] = jg_out
        if prob["cause_problem_id"] is not None:
            out["cause_problem_id"] = prob["cause_problem_id"]
        out["steps"] = [
            OrderedDict([
                ("step_no", s["step_no"]),
                ("action", s["action"]),
                ("result", s["result"]),
            ])
            for s in prob["steps"]
        ]
        if prob["hand_to"] is not None:
            out["hand_to"] = prob["hand_to"]
        if prob["outcome"] is not None:
            out["outcome"] = prob["outcome"]
        return out

    def export_state(self):
        base = super().export_state()
        probs_out = []
        for ex in self.executions:
            for prob in self._problems_by_exec.get(ex["execution_id"], ()):
                probs_out.append(self._snapshot_problem(prob))
        base["problems"] = probs_out
        return base

    # =====================================================================
    # 5 个有状态 prob.* 能力
    # =====================================================================

    def _require_prob_id_lex(self, val):
        pno = _parse_problem_id(val)
        if pno is None:
            raise M.Bad("PROBLEM_ID_INVALID")
        return f"p{pno}", pno

    def record(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id", "kind", "position", "found_at", "judgment"),
            optional=("candidate_sources", "cause_problem_id"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② kind -> ③ position -> ④ candidate_sources -> ⑤ found_at -> ⑥ judgment -> ⑦ cause_problem_id
        eid = self._require_exec_id_lex(body["execution_id"])
        kind = body["kind"]
        if not isinstance(kind, str) or kind not in CONFIG_BY_KIND:
            return {"error": "PROBLEM_KIND_UNKNOWN"}
        cfg = CONFIG_BY_KIND[kind]
        is_link_kind = (cfg["phase"] == "链接")

        pos = body["position"]
        if is_link_kind:
            if not isinstance(pos, str) or "error" in L.def_position(pos):
                return {"error": "DEF_POSITION_INVALID"}
        else:
            if not isinstance(pos, str) or "error" in L.instance_position(pos):
                return {"error": "INSTANCE_POSITION_INVALID"}

        cand_srcs = []
        if "candidate_sources" in body:
            cs_raw = body["candidate_sources"]
            if is_link_kind or not isinstance(cs_raw, list):
                return {"error": "FORMAT_VALUE_INVALID"}
            for mp_str in cs_raw:
                if not isinstance(mp_str, str) or "error" in L.material_position(mp_str):
                    return {"error": "MATERIAL_POSITION_INVALID"}
                cand_srcs.append(mp_str)

        fa_parsed = self._validate_found_at_layer2(body["found_at"])
        jg_parsed = self._validate_judgment_layer2(body["judgment"])

        cause_pid = None
        if "cause_problem_id" in body:
            cause_pid, _ = self._require_prob_id_lex(body["cause_problem_id"])

        # 第 3 层：① EXECUTION_NOT_FOUND -> ② 填写期实例/字段与 candidate_sources 适用性
        #        -> ③ 素材存在与范围 -> ④ cause_problem_id 存在 -> ⑤ STORAGE_CONFLICT
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}

        inst_row = None
        f_ident = None
        f_def = None
        if not is_link_kind:
            inst_row, f_ident, f_def = self._resolve_filling_problem_position(eid, pos)
            if cand_srcs and (f_def is None or f_def["quantity"] != "列表"):
                return {"error": "FORMAT_VALUE_INVALID"}

        for mp_str in cand_srcs:
            self._validate_material_in_exec(eid, mp_str)
        for ev_str in jg_parsed.get("evidence", ()):
            self._validate_material_in_exec(eid, ev_str)

        if cause_pid is not None:
            if self._find_problem_in_exec(eid, cause_pid) is None:
                return {"error": "PROBLEM_NOT_FOUND"}

        self._check_problem_storage_widths(is_link_kind, pos, f_ident, fa_parsed, jg_parsed)

        if is_link_kind:
            hand_to = cfg["hand_to"]
            outcome = "执行未开始"
        elif kind == "派发不足":
            hand_to = "设计"
            outcome = "已交给设计"
        else:
            hand_to = None
            outcome = None

        probs_of_exec = self._problems_by_exec.setdefault(eid, [])
        pno = len(probs_of_exec) + 1
        prob = {
            "problem_id": f"p{pno}",
            "problem_no": pno,
            "execution_id": eid,
            "kind": kind,
            "position_kind": "定义位置" if is_link_kind else "实例位置",
            "instance_row": inst_row,
            "field_ident": f_ident,
            "def_position_text": pos if is_link_kind else None,
            "candidate_sources": cand_srcs,
            "found_at": fa_parsed,
            "judgment": jg_parsed,
            "cause_problem_id": cause_pid,
            "steps": [],
            "hand_to": hand_to,
            "outcome": outcome,
        }
        probs_of_exec.append(prob)
        return {"ok": OrderedDict([("problem", self._snapshot_problem(prob))])}

    def append_step(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id", "problem_id", "action", "result"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② problem_id -> ③ action、result
        eid = self._require_exec_id_lex(body["execution_id"])
        pid, _ = self._require_prob_id_lex(body["problem_id"])
        action = body["action"]
        result = body["result"]
        if not INST._plain_text_ok(action) or not INST._plain_text_ok(result):
            return {"error": "FORMAT_VALUE_INVALID"}

        # 第 3 层：① EXECUTION_NOT_FOUND -> ② PROBLEM_NOT_FOUND -> ③ PROBLEM_ALREADY_RESOLVED -> ④ STORAGE_CONFLICT
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        prob = self._find_problem_in_exec(eid, pid)
        if prob is None:
            return {"error": "PROBLEM_NOT_FOUND"}
        if prob["outcome"] is not None:
            return {"error": "PROBLEM_ALREADY_RESOLVED"}
        if (len(action) > _prob_col_width("run_problem_step", "action")
                or len(result) > _prob_col_width("run_problem_step", "result")):
            return {"error": "STORAGE_CONFLICT"}

        prob["steps"].append({
            "step_no": len(prob["steps"]) + 1,
            "action": action,
            "result": result,
        })
        return {"ok": OrderedDict([("problem", self._snapshot_problem(prob))])}

    def _resolve_involved_target_in_exec(self, eid, pos_text, seen_field_modes):
        """按第 3 层第 ⑤ 步顺序核对单条 involved_fields 目标：
        INSTANCE_NOT_FOUND -> INSTANCE_IMMUTABLE -> FIELD_NOT_DECLARED -> FORMAT_VALUE_INVALID。
        返回 ('field', host_inst, f_idx, fid) 或 ('item', host_inst, f_idx, fid, item_id)。
        """
        ex = self._find_execution(eid)
        p = L.instance_position(pos_text)["ok"]
        if p["stage"] != ex["stage"]:
            raise M.Bad("INSTANCE_NOT_FOUND")
        cur = self._find_composite_instance(p["root"])
        if cur is None or cur["execution_id"] != eid or cur["parent_instance_id"] is not None:
            raise M.Bad("INSTANCE_NOT_FOUND")

        path = p["path"]
        for seg in path[:-1]:
            if cur["node_kind"] != "COMPOSITE":
                raise M.Bad("INSTANCE_NOT_FOUND")
            nxt = self._find_any_instance(seg["id"])
            if (nxt is None or nxt["execution_id"] != eid
                    or nxt["parent_instance_id"] != cur["ident"]
                    or nxt["parent_field"] != seg["field"]):
                raise M.Bad("INSTANCE_NOT_FOUND")
            cur = nxt

        if cur["node_kind"] != "COMPOSITE":
            raise M.Bad("INSTANCE_NOT_FOUND")
        host_inst = cur
        last = path[-1]
        fid = last["field"]
        t_entry = self._get_composite_type_entry(host_inst["type"])
        f_idx = next((i for i, f in enumerate(t_entry["fields"]) if f["identifier"] == fid), None)

        if "id" not in last:
            if host_inst["status"] == "已完成" or host_inst["voided"]:
                raise M.Bad("INSTANCE_IMMUTABLE")
            if f_idx is None:
                raise M.Bad("FIELD_NOT_DECLARED")
            f_key = (host_inst["ident"], fid)
            if seen_field_modes.get(f_key) == "item":
                raise M.Bad("FORMAT_VALUE_INVALID")
            seen_field_modes[f_key] = "field"
            return ("field", host_inst, f_idx, fid)

        # 末段带 [id]：列表字段先核对列表项存在性（INSTANCE_NOT_FOUND）-> 宿主 G4（INSTANCE_IMMUTABLE）
        #            -> 字段未声明（FIELD_NOT_DECLARED）-> 非列表字段带 [id] 或整字段/子项混传（FORMAT_VALUE_INVALID）
        item_id = last["id"]
        if f_idx is not None and t_entry["fields"][f_idx]["quantity"] == "列表":
            item_row = self._find_any_instance(item_id)
            if (item_row is None or item_row["execution_id"] != eid
                    or item_row["parent_instance_id"] != host_inst["ident"]
                    or item_row["parent_field"] != fid
                    or item_row["voided"]
                    or not any(it["item_id"] == item_id for it in host_inst["fields"][fid]["items"])):
                raise M.Bad("INSTANCE_NOT_FOUND")
        if host_inst["status"] == "已完成" or host_inst["voided"]:
            raise M.Bad("INSTANCE_IMMUTABLE")
        if f_idx is None:
            raise M.Bad("FIELD_NOT_DECLARED")
        f_def = t_entry["fields"][f_idx]
        if f_def["quantity"] != "列表":
            raise M.Bad("FORMAT_VALUE_INVALID")
        f_key = (host_inst["ident"], fid)
        if seen_field_modes.get(f_key) == "field":
            raise M.Bad("FORMAT_VALUE_INVALID")
        seen_field_modes[f_key] = "item"
        return ("item", host_inst, f_idx, fid, item_id)

    def resolve(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id", "problem_id", "action"),
            optional=("involved_fields", "provided_by", "provide_when"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② problem_id -> ③ action -> ④ involved_fields -> ⑤ provided_by/provide_when -> ⑥ 静态动作配对
        eid = self._require_exec_id_lex(body["execution_id"])
        pid, _ = self._require_prob_id_lex(body["problem_id"])
        action = body["action"]
        if not isinstance(action, str) or action not in RESOLVE_ACTIONS:
            return {"error": "FORMAT_VALUE_INVALID"}

        has_inv = "involved_fields" in body
        inv_list = []
        if has_inv:
            inv_raw = body["involved_fields"]
            if not isinstance(inv_raw, list):
                return {"error": "FORMAT_STRUCTURE_INVALID"}
            for p_str in inv_raw:
                if not isinstance(p_str, str) or "error" in L.instance_position(p_str):
                    return {"error": "INSTANCE_POSITION_INVALID"}
                inv_list.append(p_str)
            if len(set(inv_list)) != len(inv_list):
                return {"error": "FORMAT_VALUE_INVALID"}
            for p_str in inv_list:
                if not L.instance_position(p_str)["ok"]["path"]:
                    return {"error": "FORMAT_VALUE_INVALID"}

        if "provided_by" in body and not INST._plain_text_ok(body["provided_by"]):
            return {"error": "FORMAT_VALUE_INVALID"}
        if "provide_when" in body and not INST._plain_text_ok(body["provide_when"]):
            return {"error": "FORMAT_VALUE_INVALID"}

        # ⑥ 静态动作配对检查
        if action != "记为暂缺" and ("provided_by" in body or "provide_when" in body):
            return {"error": "FORMAT_VALUE_INVALID"}
        if action == "记为暂缺" and not ("provided_by" in body and "provide_when" in body):
            return {"error": "FORMAT_VALUE_INVALID"}
        if action in ("自动解决", "转为其他问题", "用户补充解决") and has_inv:
            return {"error": "FORMAT_VALUE_INVALID"}
        if action in ("交给用户", "记为暂缺") and not has_inv:
            return {"error": "FORMAT_VALUE_INVALID"}

        # 第 3 层：① EXECUTION_NOT_FOUND -> ② PROBLEM_NOT_FOUND -> ③ PROBLEM_ALREADY_RESOLVED
        #        -> ④ PROBLEM_TRANSITION_INVALID -> ⑤ involved_fields 目标核对 -> ⑥ STORAGE_CONFLICT
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        prob = self._find_problem_in_exec(eid, pid)
        if prob is None:
            return {"error": "PROBLEM_NOT_FOUND"}
        if prob["outcome"] is not None:
            return {"error": "PROBLEM_ALREADY_RESOLVED"}

        cfg = CONFIG_BY_KIND[prob["kind"]]
        cur_hand = prob["hand_to"]
        target_f_status = None

        if action == "自动解决":
            if cur_hand is not None:
                return {"error": "PROBLEM_TRANSITION_INVALID"}
            new_hand = None
            new_outcome = "已解决（自动）"
        elif action == "转为其他问题":
            if prob["kind"] != "定义失败" or cur_hand is not None:
                return {"error": "PROBLEM_TRANSITION_INVALID"}
            new_hand = None
            new_outcome = "已转为其他问题"
        elif action == "交给用户":
            if cfg["hand_to"] != "用户" or cur_hand is not None:
                return {"error": "PROBLEM_TRANSITION_INVALID"}
            new_hand = "用户"
            new_outcome = None
            target_f_status = "待引导"
        elif action == "用户补充解决":
            if cur_hand != "用户":
                return {"error": "PROBLEM_TRANSITION_INVALID"}
            new_hand = "用户"
            new_outcome = "已解决（用户补充）"
        elif action == "记为暂缺":
            if cur_hand != "用户":
                return {"error": "PROBLEM_TRANSITION_INVALID"}
            new_hand = "用户"
            new_outcome = "暂缺"
            target_f_status = "暂缺"
        else:
            # action == "交给设计"
            if cfg["hand_to"] != "设计" or cur_hand is not None:
                return {"error": "PROBLEM_TRANSITION_INVALID"}
            if cfg["blocks_field"]:
                if not has_inv:
                    return {"error": "PROBLEM_TRANSITION_INVALID"}
                target_f_status = "受阻"
            else:
                if has_inv:
                    return {"error": "PROBLEM_TRANSITION_INVALID"}
            new_hand = "设计"
            new_outcome = "已交给设计"

        seen_field_modes = {}
        resolved_targets = []
        for p_str in inv_list:
            resolved_targets.append(self._resolve_involved_target_in_exec(eid, p_str, seen_field_modes))

        if action == "记为暂缺":
            if (len(body["provided_by"]) > self._col_width("run_field_state", "missing_provided_by")
                    or len(body["provide_when"]) > self._col_width("run_field_state", "missing_provide_when")):
                return {"error": "STORAGE_CONFLICT"}

        # 全部校验通过：原子提交问题状态与 run_field_state / run_field_value 同步联动
        prob["hand_to"] = new_hand
        prob["outcome"] = new_outcome

        affected_fields_map = {}  # (host_inst.id, f_idx) -> (host_inst, fid)
        if target_f_status is not None:
            new_prob_ref = prob["problem_id"] if target_f_status == "受阻" else None
            new_pby = body.get("provided_by") if target_f_status == "暂缺" else None
            new_pwhen = body.get("provide_when") if target_f_status == "暂缺" else None

            for tgt in resolved_targets:
                mode = tgt[0]
                if mode == "field":
                    _, host_inst, f_idx, fid = tgt
                    f_rec = host_inst["fields"][fid]
                    f_rec["status"] = target_f_status
                    f_rec["blocked_by_problem"] = new_prob_ref
                    f_rec["provided_by"] = new_pby
                    f_rec["provide_when"] = new_pwhen
                    if f_rec["quantity"] != "列表":
                        er = f_rec.get("result")
                        if er is not None:
                            er["status"] = target_f_status
                            er["blocked_by_problem"] = new_prob_ref
                            er["provided_by"] = new_pby
                            er["provide_when"] = new_pwhen
                    else:
                        for er in f_rec["items"]:
                            er["status"] = target_f_status
                            er["blocked_by_problem"] = new_prob_ref
                            er["provided_by"] = new_pby
                            er["provide_when"] = new_pwhen
                    affected_fields_map[(host_inst["id"], f_idx)] = (host_inst, fid)
                else:
                    _, host_inst, f_idx, fid, item_id = tgt
                    f_rec = host_inst["fields"][fid]
                    for er in f_rec["items"]:
                        if er["item_id"] == item_id:
                            er["status"] = target_f_status
                            er["blocked_by_problem"] = new_prob_ref
                            er["provided_by"] = new_pby
                            er["provide_when"] = new_pwhen
                            break
                    agg_item = max(f_rec["items"], key=lambda x: INST.STATUS_AGG_RANK[x["status"]])
                    agg_st = agg_item["status"]
                    f_rec["status"] = agg_st
                    f_rec["blocked_by_problem"] = agg_item["blocked_by_problem"] if agg_st == "受阻" else None
                    f_rec["provided_by"] = agg_item["provided_by"] if agg_st == "暂缺" else None
                    f_rec["provide_when"] = agg_item["provide_when"] if agg_st == "暂缺" else None
                    affected_fields_map[(host_inst["id"], f_idx)] = (host_inst, fid)

        updated_fields_out = []
        for (inst_db_id, f_idx) in sorted(affected_fields_map.keys()):
            host_inst, fid = affected_fields_map[(inst_db_id, f_idx)]
            f_rec = host_inst["fields"][fid]
            summary = OrderedDict([
                ("instance_id", host_inst["ident"]),
                ("field", fid),
                ("position", f"{self._derive_instance_position(host_inst)}/{fid}"),
                ("status", f_rec["status"]),
            ])
            if f_rec.get("blocked_by_problem") is not None:
                summary["blocked_by_problem"] = f_rec["blocked_by_problem"]
            if f_rec.get("provided_by") is not None:
                summary["provided_by"] = f_rec["provided_by"]
            if f_rec.get("provide_when") is not None:
                summary["provide_when"] = f_rec["provide_when"]
            updated_fields_out.append(summary)

        return {"ok": OrderedDict([
            ("problem", self._snapshot_problem(prob)),
            ("updated_fields", updated_fields_out),
        ])}

    def get_problem(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id", "problem_id"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        eid = self._require_exec_id_lex(body["execution_id"])
        pid, _ = self._require_prob_id_lex(body["problem_id"])
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        prob = self._find_problem_in_exec(eid, pid)
        if prob is None:
            return {"error": "PROBLEM_NOT_FOUND"}
        return {"ok": OrderedDict([("problem", self._snapshot_problem(prob))])}

    def list_problems(self, body):
        INST._check_body_layer1_inst(
            body,
            required=("execution_id",),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        eid = self._require_exec_id_lex(body["execution_id"])
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        probs_out = [self._snapshot_problem(p) for p in self._problems_by_exec.get(eid, ())]
        return {"ok": OrderedDict([
            ("execution_id", eid),
            ("problems", probs_out),
        ])}


STATEFUL_METHODS = {
    "prob.record": "record",
    "prob.append_step": "append_step",
    "prob.resolve": "resolve",
    "prob.get": "get_problem",
    "prob.list": "list_problems",
}


def _rebuild_er_snapshot_status(er_snap, new_status, prob_id=None, pby=None, pwhen=None):
    out = OrderedDict()
    for k in (
        "item_seq", "item_id", "item_position",
        "value_kind", "value", "child_instance_id", "ref_position", "ref_target_id",
        "source",
    ):
        if k in er_snap:
            out[k] = copy.deepcopy(er_snap[k])
    out["status"] = new_status
    if new_status == "受阻" and prob_id is not None:
        out["blocked_by_problem"] = prob_id
    if new_status == "暂缺":
        out["provided_by"] = pby
        out["provide_when"] = pwhen
    return out


def _rebuild_field_snapshot(f_snap, new_status, prob_id=None, pby=None, pwhen=None, new_result=None, new_items=None):
    out = OrderedDict([
        ("field", f_snap["field"]),
        ("quantity", f_snap["quantity"]),
        ("status", new_status),
    ])
    if new_status == "受阻" and prob_id is not None:
        out["blocked_by_problem"] = prob_id
    if new_status == "暂缺":
        out["provided_by"] = pby
        out["provide_when"] = pwhen
    if "items" in f_snap:
        out["items"] = new_items if new_items is not None else copy.deepcopy(f_snap["items"])
    elif new_result is not None:
        out["result"] = new_result
    elif "result" in f_snap:
        out["result"] = copy.deepcopy(f_snap["result"])
    return out


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability not in STATEFUL_METHODS:
        raise ValueError(f"未知或无状态能力：{capability}")
    if not isinstance(inp, dict):
        rt = ProbRuntime(state=None, capability=capability)
        empty_snap = rt.export_state()
        return {"error": "FORMAT_STRUCTURE_INVALID"}, copy.deepcopy(empty_snap), empty_snap
    rt = ProbRuntime(
        state=inp.get("state"),
        capability=capability,
        state_present=("state" in inp),
    )
    before = copy.deepcopy(rt.export_state())
    body = {k: v for k, v in inp.items() if k != "state"}
    try:
        res = getattr(rt, STATEFUL_METHODS[capability])(body)
    except M.Bad as b:
        res = {"error": b.code}
    after = rt.export_state()
    return res, before, after


def verify_post_state(capability, inp, res, before, after):
    """由执行前状态和返回结果机械构造完整期望后状态，与执行后导出状态做严格相等比较（README 三、8）。"""
    if after["library"] != before["library"]:
        return "问题能力修改了类型库状态"
    if after["executions"] != before["executions"]:
        return "问题能力修改了执行主表状态"
    if after["material_docs"] != before["material_docs"]:
        return "问题能力修改了素材文档状态"
    if after["allocated_ids"] != before["allocated_ids"]:
        return "问题能力修改了全局已分配标识列表"

    if capability in ("prob.get", "prob.list") or "error" in res:
        return None if after == before else "只读或报错后运行状态发生了变化"

    ok = res["ok"]
    expected = copy.deepcopy(before)

    if capability == "prob.record":
        if after["instances"] != before["instances"]:
            return "prob.record 意外修改了实例状态"
        ok_prob = copy.deepcopy(ok["problem"])
        eid = ok_prob["execution_id"]
        exec_order = {ex["execution_id"]: i for i, ex in enumerate(expected["executions"])}
        if eid not in exec_order:
            return "prob.record 返回的 execution_id 不在原状态 executions 中"
        target_rank = (exec_order[eid], ok_prob["problem_no"])
        insert_at = len(expected["problems"])
        for idx, cur_p in enumerate(expected["problems"]):
            cur_rank = (exec_order[cur_p["execution_id"]], cur_p["problem_no"])
            if cur_rank > target_rank:
                insert_at = idx
                break
        expected["problems"].insert(insert_at, ok_prob)

    elif capability == "prob.append_step":
        if after["instances"] != before["instances"]:
            return "prob.append_step 意外修改了实例状态"
        ok_prob = copy.deepcopy(ok["problem"])
        eid = ok_prob["execution_id"]
        pid = ok_prob["problem_id"]
        idx = next(
            (i for i, p in enumerate(expected["problems"]) if p["execution_id"] == eid and p["problem_id"] == pid),
            None,
        )
        if idx is None:
            return "prob.append_step 目标问题在原状态中不存在"
        old_p = expected["problems"][idx]
        if len(ok_prob["steps"]) != len(old_p["steps"]) + 1 or ok_prob["steps"][:-1] != old_p["steps"]:
            return "prob.append_step 未在原 steps 末尾恰好追加 1 步"
        for k in old_p:
            if k != "steps" and ok_prob.get(k) != old_p[k]:
                return f"prob.append_step 意外修改了属性 {k}"
        expected["problems"][idx] = ok_prob

    elif capability == "prob.resolve":
        ok_prob = copy.deepcopy(ok["problem"])
        eid = ok_prob["execution_id"]
        pid = ok_prob["problem_id"]
        p_idx = next(
            (i for i, p in enumerate(expected["problems"]) if p["execution_id"] == eid and p["problem_id"] == pid),
            None,
        )
        if p_idx is None:
            return "prob.resolve 目标问题在原状态中不存在"
        expected["problems"][p_idx] = ok_prob

        action = inp.get("action")
        inv_fields = inp.get("involved_fields", [])
        target_st = {"交给用户": "待引导", "记为暂缺": "暂缺", "交给设计": "受阻"}.get(action)
        prob_ref = pid if target_st == "受阻" else None
        pby = inp.get("provided_by") if target_st == "暂缺" else None
        pwhen = inp.get("provide_when") if target_st == "暂缺" else None

        comp_by_pos = {c["position"]: (c_i, c) for c_i, c in enumerate(expected["instances"])}
        expected_summaries_map = {}

        if inv_fields and target_st is not None:
            for pos_str in inv_fields:
                parent_pos, last_seg = pos_str.rsplit("/", 1)
                if parent_pos not in comp_by_pos:
                    return f"prob.resolve 的 involved_fields 宿主位置 {parent_pos} 在实例快照中未找到"
                c_i, comp = comp_by_pos[parent_pos]
                if "[" not in last_seg:
                    fid = last_seg
                    f_i = next((i for i, f in enumerate(comp["fields"]) if f["field"] == fid), None)
                    if f_i is None:
                        return f"prob.resolve 目标字段 {fid} 未找到"
                    f_snap = comp["fields"][f_i]
                    new_res = None
                    new_items = None
                    if "items" in f_snap:
                        new_items = [
                            _rebuild_er_snapshot_status(it, target_st, prob_ref, pby, pwhen)
                            for it in f_snap["items"]
                        ]
                    elif "result" in f_snap:
                        new_res = _rebuild_er_snapshot_status(f_snap["result"], target_st, prob_ref, pby, pwhen)
                    comp["fields"][f_i] = _rebuild_field_snapshot(
                        f_snap, target_st, prob_ref, pby, pwhen, new_result=new_res, new_items=new_items
                    )
                    expected_summaries_map[(c_i, f_i)] = (comp, f_i)
                else:
                    fid, rest = last_seg.split("[", 1)
                    item_id = rest[:-1]
                    f_i = next((i for i, f in enumerate(comp["fields"]) if f["field"] == fid), None)
                    if f_i is None:
                        return f"prob.resolve 目标列表字段 {fid} 未找到"
                    f_snap = comp["fields"][f_i]
                    new_items = []
                    for it in f_snap["items"]:
                        if it["item_id"] == item_id:
                            new_items.append(_rebuild_er_snapshot_status(it, target_st, prob_ref, pby, pwhen))
                        else:
                            new_items.append(copy.deepcopy(it))
                    agg_it = max(new_items, key=lambda x: INST.STATUS_AGG_RANK[x["status"]])
                    agg_st = agg_it["status"]
                    comp["fields"][f_i] = _rebuild_field_snapshot(
                        f_snap,
                        agg_st,
                        prob_id=agg_it.get("blocked_by_problem") if agg_st == "受阻" else None,
                        pby=agg_it.get("provided_by") if agg_st == "暂缺" else None,
                        pwhen=agg_it.get("provide_when") if agg_st == "暂缺" else None,
                        new_items=new_items,
                    )
                    expected_summaries_map[(c_i, f_i)] = (comp, f_i)

        exp_updated_fields = []
        for (c_i, f_i) in sorted(expected_summaries_map.keys()):
            comp, f_idx = expected_summaries_map[(c_i, f_i)]
            fs = comp["fields"][f_idx]
            sm = OrderedDict([
                ("instance_id", comp["instance_id"]),
                ("field", fs["field"]),
                ("position", f"{comp['position']}/{fs['field']}"),
                ("status", fs["status"]),
            ])
            if "blocked_by_problem" in fs:
                sm["blocked_by_problem"] = fs["blocked_by_problem"]
            if "provided_by" in fs:
                sm["provided_by"] = fs["provided_by"]
            if "provide_when" in fs:
                sm["provide_when"] = fs["provide_when"]
            exp_updated_fields.append(sm)

        if ok.get("updated_fields") != exp_updated_fields:
            return "prob.resolve 返回的 updated_fields 与期望摘要或排序不一致"

    else:
        return f"后状态核对尚未支持：{capability}"

    if after != expected:
        return "执行后导出的完整状态与机械构造的期望后状态不一致"
    return None


def run(capability, inp):
    if capability == "prob.table_config":
        return table_config(inp)
    res, _, _ = execute_with_state(capability, inp)
    return res
