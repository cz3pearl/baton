#!/usr/bin/env python3
"""运行期实例、字段状态与提取结果存储的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》一、1，一、3，一、5，二、4（E1），五、2，五、3，五、4，五、5，五、7，五、12（G1–G4），
五、13，五、15，五、16 及附录 A，并遵循库表设计原则 R1–R3、R6、R7：
继承扩展 reference_src.SrcRuntime，复用 reference_lex、reference_syntax、reference_model、reference_check、reference_link，
从 docs/tests/README.md 第三节第 8 小节的步骤 4.2 SQL 代码块机械解析全部 VARCHAR(N) 列宽，
完整实现步骤 4.2 全部 7 个 inst.* 能力、前置 state.instances 联合校验、快照导出与后状态机械核对。
"""
from collections import OrderedDict
import copy
import os
import re

import reference_check as C
import reference_lex as L
import reference_link as RL
import reference_model as M
import reference_src as SRC

CaseStateError = SRC.CaseStateError

HERE = os.path.dirname(os.path.abspath(__file__))
README_PATH = os.path.normpath(os.path.join(HERE, "..", "README.md"))

R6_BUILTIN_COMPOSITES = C.DEF_TYPES | C.COMPONENTS
LANGUAGE_RAW_TEXT_FIELDS = {
    ("def/core/composite_type_def", "sentence"),
    ("def/core/check", "content"),
    ("def/core/argument", "value"),
}

INST_STATUSES = ("处理中", "已完成")
MATERIAL_SOURCES_ALL = ("上层传下", "回查并入", "用户补充")
MATERIAL_SOURCES_APPEND = ("回查并入", "用户补充")

FIELD_STATUSES_42 = ("待处理", "已确认", "待引导", "暂缺")
FIELD_STATUSES_44 = ("待处理", "已确认", "待引导", "受阻", "暂缺")
ITEM_STATUSES_PUT_42 = ("已确认", "待引导", "暂缺")
ITEM_STATUSES_STATE_42 = ("已确认", "待引导", "暂缺")
ITEM_STATUSES_STATE_44 = ("已确认", "待引导", "受阻", "暂缺")

STATUS_AGG_RANK = {
    "受阻": 4,
    "待引导": 3,
    "暂缺": 2,
    "已确认": 1,
    "待处理": 0,
}

VALUE_KINDS = ("字面量", "下层实例", "引用", "定义数据")
SOURCE_KINDS = ("原文", "原文（回查）", "推断", "定义", "用户补充")


def _load_stage42_column_widths(readme_path):
    """从 docs/tests/README.md 第三节第 8 小节步骤 4.2 的 SQL 代码块机械读取 VARCHAR(N) 列宽。"""
    with open(readme_path, encoding="utf-8") as fh:
        readme = fh.read()
    section_pos = readme.find("### 8. 运行底座（计划 4.1–4.6）")
    assert section_pos >= 0, f"未能在 {readme_path} 找到第三节第 8 小节标题"
    anchor = "2. **步骤 `4.2` 建表："
    pos = readme.find(anchor, section_pos)
    assert pos >= 0, f"未能在 {readme_path} 找到步骤 4.2 建表锚点"
    fence_start = "```sql\n"
    s = readme.find(fence_start, pos)
    assert s > pos, f"未能在 {readme_path} 步骤 4.2 锚点后找到 SQL 代码块"
    s += len(fence_start)
    e = readme.find("\n```", s)
    assert e > s, f"未能在 {readme_path} 完整提取步骤 4.2 SQL 代码块"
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

    expected_tables = {
        "run_instance",
        "run_instance_material",
        "run_field_state",
        "run_field_value",
        "run_value_source",
    }
    assert set(widths.keys()) == expected_tables, (
        f"未能从 {readme_path} 完整解析 4.2 五张表的文字列宽：{set(widths.keys())}"
    )
    return widths


STAGE42_COLUMN_WIDTHS = _load_stage42_column_widths(README_PATH)


def _check_body_layer1_inst(body, required, optional, allowed_empty_list_keys=(), allow_empty=False, has_state=False):
    if not isinstance(body, dict) or (not allow_empty and not has_state and not body):
        raise M.Bad("FORMAT_STRUCTURE_INVALID")
    for k, v in body.items():
        if v is None or v == {}:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if v == [] and k not in allowed_empty_list_keys:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
    for k in body:
        if k not in required and k not in optional:
            raise M.Bad("FORMAT_KEY_UNKNOWN")
    for k in required:
        if k not in body:
            raise M.Bad("FORMAT_KEY_MISSING")


def _plain_text_ok(val, quotes=False):
    try:
        M.text_ok(val, quotes=quotes)
        return True
    except M.Bad:
        return False


def _valid_type_ref_value_42(val):
    """4.2 def/core/type_ref 字面量校验：通过 lex.type(s) 或为无 # 成员的 dyn/… 动态类型身份。"""
    if not isinstance(val, str):
        return False
    if "ok" in L.type_ref(val):
        return True
    if val.startswith("dyn/"):
        dp = L.def_position(val)
        return "ok" in dp and "member" not in dp["ok"]
    return False


def _valid_builtin_literal_value(type_name, val, allow_quotes=False):
    """按统一表示法校验内置值类型或 def/core/type_ref 的字符串值。"""
    if not isinstance(val, str):
        return False
    if type_name == "def/core/text":
        return _plain_text_ok(val, quotes=allow_quotes)
    if type_name == "def/core/type_ref":
        return _valid_type_ref_value_42(val)
    if type_name in RL.SIX_VALUE_BUILTINS:
        lit_kind = type_name.split("/")[-1]
        return "ok" in L.literal({"kind": lit_kind, "text": val})
    return False


class InstRuntime(SRC.SrcRuntime):
    """步骤 4.2 运行态：在 SrcRuntime 基础上管理 run_instance 及关联素材、字段状态、提取结果与出处表。"""

    def _allowed_state_keys(self):
        return super()._allowed_state_keys() | {"instances"}

    def _allow_blocked_in_state(self):
        """4.2 尚未创建 run_problem 表，前置 state.instances 禁止出现 '受阻'；4.4 ProbRuntime 覆写为 True。"""
        return False

    @staticmethod
    def _col_width(table, col):
        return STAGE42_COLUMN_WIDTHS[table][col]

    def _load_state(self, state, capability=None, state_present=False):
        self.instance_rows = []          # 按 run_instance.id ASC 排列（含 COMPOSITE 与 LIST_ITEM_LEAF）
        self._inst_by_ident = {}         # ident -> row
        self._builtin_composite_map = {}
        self._finalized_map = {}

        if state is None:
            if state_present:
                raise CaseStateError("state 给出时必须是对象，不能为 null")
            self._init_type_maps()
            return
        if not isinstance(state, dict):
            raise CaseStateError(f"state 必须是对象：{state!r}")

        allowed = self._allowed_state_keys()
        if not set(state.keys()) <= allowed:
            raise CaseStateError(f"state 含未知键：{sorted(set(state.keys()) - allowed)}")

        src_keys = SRC.BASE_LINK_STATE_KEYS | {"material_docs"}
        src_state = {k: v for k, v in state.items() if k in src_keys}
        super()._load_state(src_state, capability=capability, state_present=True)
        self._init_type_maps()
        self._load_instances_state(state.get("instances", []))

    def _init_type_maps(self):
        builtin_pkg = RL._load_builtin_pkg()
        self._builtin_composite_map = {t["identifier"]: t for t in builtin_pkg["types"]}
        self._finalized_map = {(e["identifier"], e["version"]): e for e in self.finalized}

    def _get_composite_type_entry(self, type_text):
        """根据带版本静态类型名或 7 个 R6 内置定义/部件复合类型名取类型条目；不存在返回 None。"""
        if type_text in self._builtin_composite_map:
            return self._builtin_composite_map[type_text]
        r = L.type_ref(type_text)
        if "ok" in r and r["ok"]["kind"] == "static" and "version" in r["ok"]:
            return self._finalized_map.get((r["ok"]["name"], r["ok"]["version"]))
        return None

    def _make_empty_fields_map(self, type_entry):
        fields_map = OrderedDict()
        for f in type_entry["fields"]:
            fid = f["identifier"]
            fq = f["quantity"]
            rec = {
                "field": fid,
                "quantity": fq,
                "status": "待处理",
                "blocked_by_problem": None,
                "provided_by": None,
                "provide_when": None,
            }
            if fq == "列表":
                rec["items"] = []
            else:
                rec["result"] = None
            fields_map[fid] = rec
        return fields_map

    # =====================================================================
    # 外键位置推导（R3）与实例路径解析
    # =====================================================================

    def _derive_instance_position(self, row):
        """沿 parent_instance_id 外键链机械推导 COMPOSITE 实例或 LIST_ITEM_LEAF 节点的规范实例位置。"""
        chain = []
        cur = row
        while cur["parent_instance_id"] is not None:
            chain.append((cur["parent_field"], cur["ident"]))
            cur = self._inst_by_ident[cur["parent_instance_id"]]
        ex = self._find_execution(cur["execution_id"])
        pos = f"inst/{ex['stage']}[{cur['ident']}]"
        for pf, ident in reversed(chain):
            pos += f"/{pf}[{ident}]"
        return pos

    def _find_any_instance(self, ident):
        if not isinstance(ident, str) or len(ident) > self._col_width("run_instance", "ident"):
            return None
        return self._inst_by_ident.get(ident)

    def _find_composite_instance(self, ident):
        row = self._find_any_instance(ident)
        if row is None or row["node_kind"] != "COMPOSITE":
            return None
        return row

    def _subtree_idents(self, root_ident):
        children_map = {}
        for row in self.instance_rows:
            pid = row["parent_instance_id"]
            if pid is not None:
                children_map.setdefault(pid, []).append(row["ident"])
        seen = set()
        stack = [root_ident]
        while stack:
            cur = stack.pop()
            if cur in seen:
                continue
            seen.add(cur)
            for ch in children_map.get(cur, ()):
                if ch not in seen:
                    stack.append(ch)
        return seen

    def _resolve_basis_position_in_exec(self, eid, pos_text):
        """在本执行内解析推断依据实例位置（指向实例、列表项或复合实例已声明字段）；失败返回 None。"""
        ex = self._find_execution(eid)
        parsed = L.instance_position(pos_text)
        if ex is None or "error" in parsed:
            return None
        p = parsed["ok"]
        if p["stage"] != ex["stage"]:
            return None
        cur = self._find_composite_instance(p["root"])
        if cur is None or cur["execution_id"] != eid or cur["parent_instance_id"] is not None:
            return None
        path = p["path"]
        if not path:
            return (cur, None)

        for seg in path[:-1]:
            if cur["node_kind"] != "COMPOSITE":
                return None
            nxt = self._find_any_instance(seg["id"])
            if (nxt is None or nxt["execution_id"] != eid
                    or nxt["parent_instance_id"] != cur["ident"]
                    or nxt["parent_field"] != seg["field"]):
                return None
            cur = nxt

        last = path[-1]
        if cur["node_kind"] != "COMPOSITE":
            return None
        if "id" in last:
            nxt = self._find_any_instance(last["id"])
            if (nxt is None or nxt["execution_id"] != eid
                    or nxt["parent_instance_id"] != cur["ident"]
                    or nxt["parent_field"] != last["field"]):
                return None
            return (nxt, None)

        t_entry = self._get_composite_type_entry(cur["type"])
        if t_entry is None or not any(f["identifier"] == last["field"] for f in t_entry["fields"]):
            return None
        return (cur, last["field"])

    # =====================================================================
    # 动态字段（S16）与列表项底层类型解析
    # =====================================================================

    def _static_dynamic_def_kind(self, owner_entry, field_idx, dyn_type_text):
        """对静态复合类型上的 {path} 字段，按 S16 解析目标定义字段类型（value_type_def 或 composite_type_def）。"""
        builtin_pkg = RL._load_builtin_pkg()
        helper = RL._FinalizedEntryChecker([], self.finalized, builtin_pkg)
        dt = helper.dynamic_def_type(owner_entry, field_idx, dyn_type_text)
        if dt in C.DEF_TYPES:
            return dt
        return None

    def _root_ancestor_ident(self, row):
        """沿 parent_instance_id 向上求所属根复合实例的 ident。"""
        cur = row
        seen = set()
        while cur is not None and cur["parent_instance_id"] is not None:
            if cur["ident"] in seen:
                return None
            seen.add(cur["ident"])
            cur = self._find_composite_instance(cur["parent_instance_id"])
        return cur["ident"] if cur is not None else None

    def _ref_chain_within_root(self, target_row, root_ident):
        """核对引用链上每一跳节点均归属于同一根实例树 root_ident（可由同树先 put_field 再局部 void_subtree 到达）。"""
        if root_ident is None or target_row is None:
            return False
        cur = target_row
        seen = set()
        while True:
            if cur["ident"] in seen:
                return False
            seen.add(cur["ident"])
            if self._root_ancestor_ident(cur) != root_ident:
                return False
            parent = self._find_composite_instance(cur["parent_instance_id"])
            if parent is None:
                return False
            p_field_rec = parent["fields"].get(cur["parent_field"])
            if p_field_rec is None or "items" not in p_field_rec:
                return False
            landed = next((it for it in p_field_rec["items"] if it["item_id"] == cur["ident"]), None)
            if landed is None:
                return False
            if landed["value_kind"] == "引用":
                nxt = self._find_any_instance(landed["ref_target_id"])
                if nxt is None:
                    return False
                cur = nxt
                continue
            return True

    def _chase_ref_to_ultimate_row(self, item_row, seen=None, require_active=True):
        """沿链式引用追到最终非引用列表项的 (run_instance 行, 其在父字段 items 中的条目或 None)。

        当 require_active=True 时，引用链上的每一跳节点（含直接目标、中间 LIST_ITEM_LEAF 引用节点及最终目标）
        及其宿主父实例均必须满足 not row["voided"]；任一跳已作废、引用链断裂、跨执行或成环均返回 (None, None)。
        """
        if item_row is None:
            return None, None
        if seen is None:
            seen = set()
        if item_row["ident"] in seen:
            return None, None
        seen.add(item_row["ident"])
        if require_active and item_row["voided"]:
            return None, None
        if item_row["parent_instance_id"] is None or item_row["item_seq"] is None:
            return None, None
        parent = self._find_composite_instance(item_row["parent_instance_id"])
        if parent is None or parent["execution_id"] != item_row["execution_id"]:
            return None, None
        if require_active and parent["voided"]:
            return None, None
        p_field_rec = parent["fields"].get(item_row["parent_field"])
        if p_field_rec is None or "items" not in p_field_rec:
            return None, None
        landed = next((it for it in p_field_rec["items"] if it["item_id"] == item_row["ident"]), None)
        if landed is None:
            return None, None
        if landed["value_kind"] == "引用":
            nxt_row = self._find_any_instance(landed["ref_target_id"])
            if nxt_row is None or nxt_row["execution_id"] != item_row["execution_id"]:
                return None, None
            return self._chase_ref_to_ultimate_row(nxt_row, seen=seen, require_active=require_active)
        return item_row, landed

    def _ultimate_list_item_element_type(self, target_row, require_active=True):
        """求已落地列表项节点（追到底层非引用项）的元素类型全名；不合法或未落地返回 None。"""
        ult_row, landed = self._chase_ref_to_ultimate_row(target_row, require_active=require_active)
        if ult_row is None or landed is None:
            return None
        if ult_row["node_kind"] == "COMPOSITE":
            return ult_row["type"]
        parent = self._find_composite_instance(ult_row["parent_instance_id"])
        p_entry = self._get_composite_type_entry(parent["type"])
        f_idx = next((i for i, f in enumerate(p_entry["fields"]) if f["identifier"] == ult_row["parent_field"]), None)
        if f_idx is None:
            return None
        f_def = p_entry["fields"][f_idx]
        ft = f_def.get("type", "")
        if ft in C.VALUE_BUILTINS:
            return ft
        if parent["type"] == "def/core/value_type_def" and ft == "{base}":
            base_res = parent["fields"]["base"].get("result")
            return base_res["value"] if base_res and base_res["value_kind"] == "字面量" else None
        if ft.startswith("{"):
            return self._resolve_runtime_dynamic_value_base(
                parent, p_entry, f_idx, ft, require_active=require_active
            )
        return None

    def _resolve_runtime_dynamic_value_base(self, host_inst, host_entry, field_idx, dyn_type_text, require_active=True):
        """沿 S16 路径在运行态实例树上找到已绑定的 value_type_def 实例并读取其 6 种内置值类型 base。"""
        def_kind = self._static_dynamic_def_kind(host_entry, field_idx, dyn_type_text)
        if def_kind != "def/core/value_type_def":
            return None
        segs = dyn_type_text[1:-1].split(".")
        cur_inst = host_inst
        for seg in segs[:-1]:
            f_rec = cur_inst["fields"].get(seg)
            if f_rec is None or f_rec.get("result") is None:
                return None
            res = f_rec["result"]
            if res["value_kind"] == "下层实例":
                nxt_inst = self._find_composite_instance(res["child_instance_id"])
                if nxt_inst is None or (require_active and nxt_inst["voided"]):
                    return None
                cur_inst = nxt_inst
            elif res["value_kind"] == "引用":
                ref_row = self._find_any_instance(res["ref_target_id"])
                if ref_row is None or (require_active and ref_row["voided"]):
                    return None
                ult_row, _ = self._chase_ref_to_ultimate_row(ref_row, require_active=require_active)
                if ult_row is None or ult_row["node_kind"] != "COMPOSITE" or (require_active and ult_row["voided"]):
                    return None
                cur_inst = ult_row
            else:
                return None

        def_seg = segs[-1]
        def_rec = cur_inst["fields"].get(def_seg)
        if def_rec is None or def_rec.get("result") is None:
            return None
        def_res = def_rec["result"]
        if def_res["value_kind"] != "定义数据":
            return None
        vtd_inst = self._find_composite_instance(def_res["child_instance_id"])
        if vtd_inst is None or (require_active and vtd_inst["voided"]) or vtd_inst["type"] != "def/core/value_type_def":
            return None
        base_res = vtd_inst["fields"]["base"].get("result")
        if base_res is None or base_res["value_kind"] != "字面量":
            return None
        base_val = base_res["value"]
        return base_val if base_val in RL.SIX_VALUE_BUILTINS else None

    def _validate_reference_target(self, host_inst, host_entry, field_def, ref_target_id, require_active=True):
        """核对引用目标满足 R3 与 G2（同一执行、引用链各跳及最终目标未作废、对应列表字段或列表参数元素类型已落地项）。"""
        target_row = self._find_any_instance(ref_target_id)
        if target_row is None:
            return False
        if target_row["execution_id"] != host_inst["execution_id"]:
            return False
        if target_row["ident"] == host_inst["ident"]:
            return False
        if require_active and target_row["voided"]:
            return False
        if target_row["parent_instance_id"] is None or target_row["item_seq"] is None:
            return False

        # 目标必须作为列表项已落地于其父实例的对应列表字段 items 中，且沿引用链追到最终非引用项全程合法
        t_parent = self._find_composite_instance(target_row["parent_instance_id"])
        if t_parent is None:
            return False
        tp_field = t_parent["fields"].get(target_row["parent_field"])
        if tp_field is None or "items" not in tp_field:
            return False
        if not any(it["item_id"] == target_row["ident"] for it in tp_field["items"]):
            return False

        ult_row, _ = self._chase_ref_to_ultimate_row(target_row, require_active=require_active)
        if ult_row is None or (require_active and ult_row["voided"]):
            return False

        rt = field_def["ref_target"]
        if not rt.startswith("$"):
            return (
                target_row["parent_instance_id"] == host_inst["ident"]
                and target_row["parent_field"] == rt
            )

        param_name = rt[1:]
        param_def = next((p for p in host_entry.get("params", []) if p["identifier"] == param_name), None)
        if param_def is None or param_def["quantity"] != "列表":
            return False
        elem_type = self._ultimate_list_item_element_type(target_row, require_active=require_active)
        return elem_type == param_def["type"]

    # =====================================================================
    # 快照序列化（InstanceSnapshot 与 ExtractionResult 固定键序）
    # =====================================================================

    def _format_source_snapshot(self, src):
        out = OrderedDict([("kind", src["kind"])])
        if src["kind"] == "推断":
            bps = []
            for b_row, b_field in src["basis_refs"]:
                b_pos = self._derive_instance_position(b_row)
                if b_field is not None:
                    b_pos = f"{b_pos}/{b_field}"
                bps.append(b_pos)
            out["basis_positions"] = bps
        out["materials"] = list(src["materials"])
        return out

    def _format_extraction_snapshot(self, er, is_list=False):
        out = OrderedDict()
        if is_list:
            item_row = self._inst_by_ident[er["item_id"]]
            out["item_seq"] = er["item_seq"]
            out["item_id"] = er["item_id"]
            out["item_position"] = self._derive_instance_position(item_row)
        vk = er["value_kind"]
        out["value_kind"] = vk
        if vk == "字面量":
            out["value"] = er["value"]
        elif vk in ("下层实例", "定义数据"):
            out["child_instance_id"] = er["child_instance_id"]
        elif vk == "引用":
            ref_row = self._inst_by_ident[er["ref_target_id"]]
            out["ref_position"] = self._derive_instance_position(ref_row)
            out["ref_target_id"] = er["ref_target_id"]
        out["source"] = self._format_source_snapshot(er["source"])
        out["status"] = er["status"]
        if er.get("blocked_by_problem") is not None:
            out["blocked_by_problem"] = er["blocked_by_problem"]
        if er.get("provided_by") is not None:
            out["provided_by"] = er["provided_by"]
        if er.get("provide_when") is not None:
            out["provide_when"] = er["provide_when"]
        return out

    def _snapshot_instance(self, row):
        out = OrderedDict([
            ("instance_id", row["ident"]),
            ("execution_id", row["execution_id"]),
            ("position", self._derive_instance_position(row)),
            ("node_kind", "COMPOSITE"),
            ("type_kind", row["type_kind"]),
            ("type", row["type"]),
        ])
        if row["parent_instance_id"] is not None:
            out["parent_instance_id"] = row["parent_instance_id"]
            out["parent_field"] = row["parent_field"]
        if row["item_seq"] is not None:
            out["item_seq"] = row["item_seq"]
        out["status"] = row["status"]
        out["voided"] = row["voided"]
        if row["voided"]:
            out["void_reason"] = row["void_reason"]
            if row["voided_by"] is not None:
                out["voided_by"] = row["voided_by"]
        out["materials"] = [
            OrderedDict([("position", m["position"]), ("source", m["source"])])
            for m in row["materials"]
        ]
        fields_out = []
        for f_rec in row["fields"].values():
            fo = OrderedDict([
                ("field", f_rec["field"]),
                ("quantity", f_rec["quantity"]),
                ("status", f_rec["status"]),
            ])
            if f_rec.get("blocked_by_problem") is not None:
                fo["blocked_by_problem"] = f_rec["blocked_by_problem"]
            if f_rec.get("provided_by") is not None:
                fo["provided_by"] = f_rec["provided_by"]
            if f_rec.get("provide_when") is not None:
                fo["provide_when"] = f_rec["provide_when"]
            if f_rec["quantity"] == "列表":
                fo["items"] = [self._format_extraction_snapshot(it, is_list=True) for it in f_rec["items"]]
            elif f_rec.get("result") is not None:
                fo["result"] = self._format_extraction_snapshot(f_rec["result"], is_list=False)
            fields_out.append(fo)
        out["fields"] = fields_out
        return out

    def export_state(self):
        base = super().export_state()
        base["instances"] = [
            self._snapshot_instance(row)
            for row in self.instance_rows
            if row["node_kind"] == "COMPOSITE"
        ]
        return base

    # =====================================================================
    # 前置 state.instances 两遍装入与全不变量核对
    # =====================================================================

    def _register_state_ident(self, ident, seen_inst_idents, where):
        max_id_len = self._col_width("run_instance", "ident")
        if not isinstance(ident, str) or not re.fullmatch(L.INST_ID, ident) or len(ident) > max_id_len:
            raise CaseStateError(f"{where} 标识不合法或超长：{ident!r}")
        if ident in seen_inst_idents:
            raise CaseStateError(f"{where} 实例或列表项标识重复：{ident!r}")
        seen_inst_idents.add(ident)
        if ident not in self.allocated_ids:
            self._append_preallocated_ident(ident)

    def _load_instances_state(self, raw_insts):
        if not isinstance(raw_insts, list):
            raise CaseStateError("state.instances 必须是数组")

        allow_blocked = self._allow_blocked_in_state()
        allowed_f_statuses = set(FIELD_STATUSES_44 if allow_blocked else FIELD_STATUSES_42)
        allowed_i_statuses = set(ITEM_STATUSES_STATE_44 if allow_blocked else ITEM_STATUSES_STATE_42)

        inst_allowed = {
            "instance_id", "execution_id", "type",
            "parent_instance_id", "parent_field", "item_seq",
            "status", "voided", "void_reason", "voided_by",
            "materials", "fields",
        }
        inst_required = {"instance_id", "execution_id", "type"}

        seen_inst_idents = set()
        active_root_by_exec = set()
        active_child_slots = set()
        pending_voided_by = []
        pending_fields_pass2 = []

        # 第一遍：按数组顺序插入 COMPOSITE 行及紧随其后的 S4 字段序 LIST_ITEM_LEAF 行
        for idx, ri in enumerate(raw_insts):
            where = f"state.instances[{idx}]"
            if not isinstance(ri, dict) or not ri:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in ri.items():
                if v is None:
                    raise CaseStateError(f"{where}.{k} 不能为 null")
            if not set(ri.keys()) <= inst_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(ri.keys()) - inst_allowed)}")
            if not inst_required <= set(ri.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(inst_required - set(ri.keys()))}")

            iid = ri["instance_id"]
            self._register_state_ident(iid, seen_inst_idents, f"{where}.instance_id")

            eid = ri["execution_id"]
            ex = self._find_execution(eid) if isinstance(eid, str) else None
            if ex is None:
                raise CaseStateError(f"{where}.execution_id 在 state.executions 中不存在：{eid!r}")

            ty = ri["type"]
            if not isinstance(ty, str):
                raise CaseStateError(f"{where}.type 必须是字符串")
            t_entry = self._get_composite_type_entry(ty)
            if t_entry is None:
                raise CaseStateError(f"{where}.type 必须是 state.finalized 中的静态类型或 7 个 R6 内置复合类型：{ty!r}")

            st = ri.get("status", "处理中")
            if not isinstance(st, str) or st not in INST_STATUSES:
                raise CaseStateError(f"{where}.status 取值不合法：{st!r}")

            voided = ri.get("voided", False)
            if not isinstance(voided, bool):
                raise CaseStateError(f"{where}.voided 必须是布尔值")

            void_reason = None
            voided_by = None
            if voided:
                if "void_reason" not in ri or not _plain_text_ok(ri["void_reason"]):
                    raise CaseStateError(f"{where}.void_reason 作废时必须提供合法普通文本")
                if len(ri["void_reason"]) > self._col_width("run_instance", "void_reason"):
                    raise CaseStateError(f"{where}.void_reason 超过列宽上限")
                void_reason = ri["void_reason"]
                if "voided_by" in ri:
                    vby = ri["voided_by"]
                    if (not isinstance(vby, str) or not re.fullmatch(L.INST_ID, vby)
                            or len(vby) > self._col_width("run_instance", "ident") or vby == iid):
                        raise CaseStateError(f"{where}.voided_by 不合法：{vby!r}")
                    voided_by = vby
                    pending_voided_by.append((where, iid, eid, vby))
            else:
                if "void_reason" in ri or "voided_by" in ri:
                    raise CaseStateError(f"{where} 未作废实例不能填写 void_reason 或 voided_by")

            if "parent_instance_id" not in ri:
                if "parent_field" in ri or "item_seq" in ri:
                    raise CaseStateError(f"{where} 根实例不能写 parent_field 或 item_seq")
                if ty != ex["entry_type"]:
                    raise CaseStateError(f"{where}.type 根实例类型必须等于 execution.entry_type ({ex['entry_type']!r})")
                if not voided:
                    if eid in active_root_by_exec:
                        raise CaseStateError(f"{where} 同一执行 ({eid}) 不能有两个未作废根实例")
                    active_root_by_exec.add(eid)
                pid = None
                pfield = None
                iseq = None
            else:
                pid = ri["parent_instance_id"]
                parent = self._find_composite_instance(pid) if isinstance(pid, str) else None
                if parent is None or parent["execution_id"] != eid:
                    raise CaseStateError(f"{where}.parent_instance_id 必须指向同执行中已声明的前置复合实例：{pid!r}")
                if parent["voided"] and not voided:
                    raise CaseStateError(f"{where} 父实例已作废时子实例也必须为已作废")
                if "parent_field" not in ri:
                    raise CaseStateError(f"{where} 子实例必须提供 parent_field")
                pfield = ri["parent_field"]
                if (not isinstance(pfield, str) or "error" in L.identifier(pfield)
                        or len(pfield) > self._col_width("run_instance", "parent_field_ident")):
                    raise CaseStateError(f"{where}.parent_field 不合法：{pfield!r}")
                p_entry = self._get_composite_type_entry(parent["type"])
                pf_def = next((f for f in p_entry["fields"] if f["identifier"] == pfield), None)
                if pf_def is None:
                    raise CaseStateError(f"{where}.parent_field {pfield!r} 未在父类型 {parent['type']} 中声明")
                if "ref_target" in pf_def or pf_def.get("type") != ty:
                    raise CaseStateError(f"{where}.type ({ty!r}) 与父字段 {parent['type']}#{pfield} 声明不一致")
                if pf_def["quantity"] == "列表":
                    if "item_seq" not in ri:
                        raise CaseStateError(f"{where} 复合列表子实例必须提供 item_seq")
                    iseq = ri["item_seq"]
                    if not (isinstance(iseq, int) and not isinstance(iseq, bool) and 1 <= iseq <= L.MAX_INT):
                        raise CaseStateError(f"{where}.item_seq 必须是正整数：{iseq!r}")
                else:
                    if "item_seq" in ri:
                        raise CaseStateError(f"{where} 非列表子实例不能写 item_seq")
                    iseq = None
                if not voided:
                    slot_key = (pid, pfield, iseq)
                    if slot_key in active_child_slots:
                        raise CaseStateError(f"{where} 同一父字段/列表槽位存在重复的未作废子实例：{slot_key!r}")
                    active_child_slots.add(slot_key)

            # materials 核对
            raw_mats = ri.get("materials", [])
            if not isinstance(raw_mats, list):
                raise CaseStateError(f"{where}.materials 必须是数组")
            mats_list = []
            for midx, rm in enumerate(raw_mats):
                mwhere = f"{where}.materials[{midx}]"
                if not isinstance(rm, dict) or set(rm.keys()) != {"position", "source"}:
                    raise CaseStateError(f"{mwhere} 必须恰好包含 position 与 source")
                mpos, msrc = rm["position"], rm["source"]
                if not isinstance(mpos, str) or "error" in L.material_position(mpos):
                    raise CaseStateError(f"{mwhere}.position 素材位置不合法：{mpos!r}")
                if not isinstance(msrc, str) or msrc not in MATERIAL_SOURCES_ALL:
                    raise CaseStateError(f"{mwhere}.source 来源不合法：{msrc!r}")
                try:
                    self._validate_material_in_exec(eid, mpos)
                except M.Bad as b:
                    raise CaseStateError(f"{mwhere}.position 在本执行素材中无效 ({b.code})：{mpos!r}")
                mats_list.append(OrderedDict([("position", mpos), ("source", msrc)]))

            comp_row = {
                "id": len(self.instance_rows) + 1,
                "ident": iid,
                "execution_id": eid,
                "parent_instance_id": pid,
                "parent_field": pfield,
                "item_seq": iseq,
                "node_kind": "COMPOSITE",
                "type_kind": "STATIC_OR_BUILTIN",
                "type": ty,
                "status": st,
                "voided": voided,
                "void_reason": void_reason,
                "voided_by": voided_by,
                "materials": mats_list,
                "fields": self._make_empty_fields_map(t_entry),
            }
            self.instance_rows.append(comp_row)
            self._inst_by_ident[iid] = comp_row

            # 预解析 fields 结构，并按 S4 字段序紧接插入该实例下值/引用列表的 LIST_ITEM_LEAF 行
            raw_fields = ri.get("fields", [])
            if not isinstance(raw_fields, list):
                raise CaseStateError(f"{where}.fields 必须是数组")
            declared_fmap = {f["identifier"]: (f_i, f) for f_i, f in enumerate(t_entry["fields"])}
            raw_f_by_id = {}
            for fidx, rf in enumerate(raw_fields):
                fwhere = f"{where}.fields[{fidx}]"
                if not isinstance(rf, dict) or not rf:
                    raise CaseStateError(f"{fwhere} 必须是非空对象")
                for k, v in rf.items():
                    if v is None:
                        raise CaseStateError(f"{fwhere}.{k} 不能为 null")
                f_allowed = {
                    "field", "quantity", "status", "blocked_by_problem",
                    "provided_by", "provide_when", "result", "items",
                }
                if not set(rf.keys()) <= f_allowed:
                    raise CaseStateError(f"{fwhere} 含未知键：{sorted(set(rf.keys()) - f_allowed)}")
                if "field" not in rf or "status" not in rf:
                    raise CaseStateError(f"{fwhere} 缺少必填键 field 或 status")
                fid = rf["field"]
                if not isinstance(fid, str) or fid not in declared_fmap:
                    raise CaseStateError(f"{fwhere}.field 未在类型 {ty} 中声明：{fid!r}")
                if fid in raw_f_by_id:
                    raise CaseStateError(f"{fwhere}.field 重复出现：{fid!r}")
                _, f_def = declared_fmap[fid]
                if "quantity" in rf and rf["quantity"] != f_def["quantity"]:
                    raise CaseStateError(f"{fwhere}.quantity 与类型声明不一致")
                raw_f_by_id[fid] = (fwhere, rf)

            for f_i, f_def in enumerate(t_entry["fields"]):
                fid = f_def["identifier"]
                if fid not in raw_f_by_id:
                    continue
                fwhere, rf = raw_f_by_id[fid]
                if f_def["quantity"] == "列表" and "items" in rf:
                    items_raw = rf["items"]
                    if not isinstance(items_raw, list):
                        raise CaseStateError(f"{fwhere}.items 必须是数组")
                    is_comp_list = (
                        "ref_target" not in f_def
                        and not f_def["type"].startswith("{")
                        and f_def["type"] not in C.VALUE_BUILTINS
                    )
                    for k_idx, it in enumerate(items_raw, 1):
                        iwhere = f"{fwhere}.items[{k_idx - 1}]"
                        if not isinstance(it, dict) or "item_id" not in it or "value_kind" not in it:
                            raise CaseStateError(f"{iwhere} 必须是包含 item_id 与 value_kind 的对象")
                        item_id = it["item_id"]
                        if "item_seq" in it and (
                            not isinstance(it["item_seq"], int)
                            or isinstance(it["item_seq"], bool)
                            or it["item_seq"] != k_idx
                        ):
                            raise CaseStateError(f"{iwhere}.item_seq 必须等于 {k_idx}")
                        if it["value_kind"] == "下层实例":
                            if not is_comp_list:
                                raise CaseStateError(f"{iwhere}.value_kind 非复合列表不能写 '下层实例'")
                            if it.get("child_instance_id") != item_id:
                                raise CaseStateError(f"{iwhere}.item_id 必须等于 child_instance_id")
                        elif it["value_kind"] in ("字面量", "引用"):
                            if is_comp_list:
                                raise CaseStateError(f"{iwhere}.value_kind 复合列表必须写 '下层实例'")
                            self._register_state_ident(item_id, seen_inst_idents, f"{iwhere}.item_id")
                            leaf_row = {
                                "id": len(self.instance_rows) + 1,
                                "ident": item_id,
                                "execution_id": eid,
                                "parent_instance_id": iid,
                                "parent_field": fid,
                                "item_seq": k_idx,
                                "node_kind": "LIST_ITEM_LEAF",
                                "type_kind": None,
                                "type": None,
                                "status": "处理中",
                                "voided": voided,
                                "void_reason": void_reason,
                                "voided_by": voided_by,
                                "materials": [],
                                "fields": OrderedDict(),
                            }
                            self.instance_rows.append(leaf_row)
                            self._inst_by_ident[item_id] = leaf_row
                        else:
                            raise CaseStateError(f"{iwhere}.value_kind 列表项取值不合法：{it['value_kind']!r}")

            pending_fields_pass2.append((where, comp_row, t_entry, raw_f_by_id))

        # 回填核对 voided_by 外键、同执行与不在被作废子树内
        for where, iid, eid, vby in pending_voided_by:
            vby_row = self._find_composite_instance(vby)
            if vby_row is None or vby_row["execution_id"] != eid:
                raise CaseStateError(f"{where}.voided_by 必须指向同一执行中的复合实例：{vby!r}")
            if vby in self._subtree_idents(iid):
                raise CaseStateError(f"{where}.voided_by 不能指向被作废子树内部：{vby!r}")

        # 第二遍（Pass 2a）：按实例与 S4 字段序装入全部实例的字段状态与提取结果，收集跨实例语义核对项
        seen_bound_children = set()
        deferred_cross_checks = []
        for where, comp_row, t_entry, raw_f_by_id in pending_fields_pass2:
            for f_i, f_def in enumerate(t_entry["fields"]):
                fid = f_def["identifier"]
                if fid not in raw_f_by_id:
                    continue
                fwhere, rf = raw_f_by_id[fid]
                self._populate_state_field(
                    fwhere,
                    comp_row,
                    t_entry,
                    f_i,
                    f_def,
                    rf,
                    allowed_f_statuses,
                    allowed_i_statuses,
                    seen_bound_children,
                    deferred_cross_checks,
                )

        # 第三遍（Pass 2b）：全部实例 fields 均已就位后，核对跨实例 basis_positions、引用 G2 及 {path} 动态值类型字面量
        for check_fn in deferred_cross_checks:
            check_fn()

    def _validate_state_status_meta(self, where, obj, status_key, allowed_statuses):
        st = obj[status_key]
        if not isinstance(st, str) or st not in allowed_statuses:
            raise CaseStateError(f"{where}.{status_key} 状态不合法：{st!r}")
        if st == "受阻":
            prob_id = obj.get("blocked_by_problem")
            if (not isinstance(prob_id, str)
                    or not re.fullmatch(rf"p({L.POS_INT})", prob_id)
                    or int(prob_id[1:]) > L.MAX_INT):
                raise CaseStateError(f"{where}.blocked_by_problem 受阻时必须为合法问题标识 pN：{prob_id!r}")
            if "provided_by" in obj or "provide_when" in obj:
                raise CaseStateError(f"{where} 受阻状态不能携带 provided_by 或 provide_when")
            return st, prob_id, None, None
        if "blocked_by_problem" in obj:
            raise CaseStateError(f"{where} 非受阻状态不能携带 blocked_by_problem")
        if st == "暂缺":
            pby = obj.get("provided_by")
            pwhen = obj.get("provide_when")
            if not (_plain_text_ok(pby) and _plain_text_ok(pwhen)):
                raise CaseStateError(f"{where} 暂缺状态必须同时提供合法普通文本 provided_by 与 provide_when")
            if (len(pby) > self._col_width("run_field_state", "missing_provided_by")
                    or len(pwhen) > self._col_width("run_field_state", "missing_provide_when")):
                raise CaseStateError(f"{where} provided_by 或 provide_when 超过列宽上限")
            return st, None, pby, pwhen
        if "provided_by" in obj or "provide_when" in obj:
            raise CaseStateError(f"{where} 非暂缺状态不能携带 provided_by 或 provide_when")
        return st, None, None, None

    def _populate_state_field(
        self,
        fwhere,
        comp_row,
        t_entry,
        f_idx,
        f_def,
        rf,
        allowed_f_statuses,
        allowed_i_statuses,
        seen_bound_children,
        deferred_cross_checks,
    ):
        fid = f_def["identifier"]
        fq = f_def["quantity"]
        fst, f_prob, f_pby, f_pwhen = self._validate_state_status_meta(fwhere, rf, "status", allowed_f_statuses)

        if "result" in rf and "items" in rf:
            raise CaseStateError(f"{fwhere} 不能同时包含 result 与 items")
        if fq == "列表" and "result" in rf:
            raise CaseStateError(f"{fwhere} 列表字段不能包含 result")
        if fq != "列表" and "items" in rf:
            raise CaseStateError(f"{fwhere} 非列表字段不能包含 items")
        if fst == "待处理" and ("result" in rf or (isinstance(rf.get("items"), list) and len(rf["items"]) > 0)):
            raise CaseStateError(f"{fwhere} 待处理字段不能包含已落地提取结果")
        if fq == "必填" and "result" not in rf and fst == "已确认":
            raise CaseStateError(f"{fwhere} 必填字段无 result 时不能为 '已确认'")

        f_rec = {
            "field": fid,
            "quantity": fq,
            "status": fst,
            "blocked_by_problem": f_prob,
            "provided_by": f_pby,
            "provide_when": f_pwhen,
        }

        if fq != "列表":
            if "result" not in rf:
                f_rec["result"] = None
                comp_row["fields"][fid] = f_rec
                return
            er = self._parse_and_validate_state_er(
                f"{fwhere}.result",
                comp_row,
                t_entry,
                f_idx,
                f_def,
                rf["result"],
                is_list=False,
                item_seq=None,
                allowed_i_statuses=allowed_i_statuses,
                seen_bound_children=seen_bound_children,
                deferred_cross_checks=deferred_cross_checks,
            )
            if (fst != er["status"]
                    or f_prob != er["blocked_by_problem"]
                    or f_pby != er["provided_by"]
                    or f_pwhen != er["provide_when"]):
                raise CaseStateError(f"{fwhere} 字段级状态元数据与 result.status 不一致")
            f_rec["result"] = er
            comp_row["fields"][fid] = f_rec
            return

        raw_items = rf.get("items", [])
        if not raw_items:
            f_rec["items"] = []
            comp_row["fields"][fid] = f_rec
            return

        parsed_items = []
        for k_idx, raw_it in enumerate(raw_items, 1):
            er = self._parse_and_validate_state_er(
                f"{fwhere}.items[{k_idx - 1}]",
                comp_row,
                t_entry,
                f_idx,
                f_def,
                raw_it,
                is_list=True,
                item_seq=k_idx,
                allowed_i_statuses=allowed_i_statuses,
                seen_bound_children=seen_bound_children,
                deferred_cross_checks=deferred_cross_checks,
            )
            parsed_items.append(er)

        agg_item = max(parsed_items, key=lambda x: STATUS_AGG_RANK[x["status"]])
        agg_st = agg_item["status"]
        if fst != agg_st:
            raise CaseStateError(f"{fwhere}.status ({fst!r}) 与 items 聚合状态 ({agg_st!r}) 不一致")
        if agg_st == "受阻" and f_prob != agg_item["blocked_by_problem"]:
            raise CaseStateError(f"{fwhere}.blocked_by_problem 与首个受阻项不一致")
        if agg_st == "暂缺" and (f_pby != agg_item["provided_by"] or f_pwhen != agg_item["provide_when"]):
            raise CaseStateError(f"{fwhere} 暂缺提供人与时间须与首个暂缺项一致")

        f_rec["items"] = parsed_items
        comp_row["fields"][fid] = f_rec

    def _parse_and_validate_state_er(
        self,
        ewhere,
        comp_row,
        t_entry,
        f_idx,
        f_def,
        raw_er,
        is_list,
        item_seq,
        allowed_i_statuses,
        seen_bound_children,
        deferred_cross_checks,
    ):
        if not isinstance(raw_er, dict) or not raw_er:
            raise CaseStateError(f"{ewhere} 必须是非空对象")
        for k, v in raw_er.items():
            if v is None or v == {} or v == []:
                raise CaseStateError(f"{ewhere}.{k} 不能为 null 或空容器")
        base_allowed = {
            "value_kind", "value", "child_instance_id", "ref_target_id", "ref_position",
            "source", "status", "blocked_by_problem", "provided_by", "provide_when",
        }
        if is_list:
            base_allowed |= {"item_id", "item_seq", "item_position"}
        if not set(raw_er.keys()) <= base_allowed:
            raise CaseStateError(f"{ewhere} 含未知键：{sorted(set(raw_er.keys()) - base_allowed)}")
        req = {"value_kind", "source", "status"} | ({"item_id"} if is_list else set())
        if not req <= set(raw_er.keys()):
            raise CaseStateError(f"{ewhere} 缺少必填键：{sorted(req - set(raw_er.keys()))}")

        vk = raw_er["value_kind"]
        if vk not in VALUE_KINDS:
            raise CaseStateError(f"{ewhere}.value_kind 不合法：{vk!r}")

        if vk == "字面量":
            if "value" not in raw_er or any(k in raw_er for k in ("child_instance_id", "ref_target_id", "ref_position")):
                raise CaseStateError(f"{ewhere} 字面量载荷键不匹配")
        elif vk in ("下层实例", "定义数据"):
            if "child_instance_id" not in raw_er or any(k in raw_er for k in ("value", "ref_target_id", "ref_position")):
                raise CaseStateError(f"{ewhere} 子实例载荷键不匹配")
        else:
            if "ref_target_id" not in raw_er or any(k in raw_er for k in ("value", "child_instance_id")):
                raise CaseStateError(f"{ewhere} 引用载荷键不匹配")

        ist, i_prob, i_pby, i_pwhen = self._validate_state_status_meta(ewhere, raw_er, "status", allowed_i_statuses)

        # source 核对
        src_raw = raw_er["source"]
        if not isinstance(src_raw, dict) or not src_raw:
            raise CaseStateError(f"{ewhere}.source 必须是非空对象")
        for sk_name, sv in src_raw.items():
            if sv is None or sv == {} or (sk_name != "basis_positions" and sv == []):
                raise CaseStateError(f"{ewhere}.source.{sk_name} 不能为 null 或非法空容器")
        if not set(src_raw.keys()) <= {"kind", "basis_positions", "materials"}:
            raise CaseStateError(f"{ewhere}.source 含未知键")
        if "kind" not in src_raw or "materials" not in src_raw:
            raise CaseStateError(f"{ewhere}.source 缺少 kind 或 materials")
        skind = src_raw["kind"]
        if not isinstance(skind, str) or skind not in SOURCE_KINDS:
            raise CaseStateError(f"{ewhere}.source.kind 不合法：{skind!r}")
        if skind != "推断" and "basis_positions" in src_raw:
            raise CaseStateError(f"{ewhere}.source.basis_positions 仅在 kind=='推断' 时允许")

        # 宿主类型与出处种类配对
        if comp_row["type"] in R6_BUILTIN_COMPOSITES:
            if skind != "定义":
                raise CaseStateError(f"{ewhere}.source.kind R6 内置定义/部件实例字段出处必须为 '定义'")
        else:
            is_def_field = f_def.get("type") in C.DEF_TYPES
            if is_def_field and skind != "定义":
                raise CaseStateError(f"{ewhere}.source.kind 定义字段出处必须为 '定义'")
            if not is_def_field and skind == "定义":
                raise CaseStateError(f"{ewhere}.source.kind 普通业务字段出处不能为 '定义'")

        basis_refs = []
        if skind == "推断":
            bps_raw = src_raw.get("basis_positions", [])
            if not isinstance(bps_raw, list):
                raise CaseStateError(f"{ewhere}.source.basis_positions 必须是数组")
            for b_i, bp in enumerate(bps_raw):
                if not isinstance(bp, str) or "error" in L.instance_position(bp):
                    raise CaseStateError(f"{ewhere}.source.basis_positions[{b_i}] 位置词法不合法：{bp!r}")
                resolved_bp = self._resolve_basis_position_in_exec(comp_row["execution_id"], bp)
                if resolved_bp is None:
                    raise CaseStateError(f"{ewhere}.source.basis_positions[{b_i}] 在本执行中不存在：{bp!r}")
                if (resolved_bp[1] is not None
                        and len(resolved_bp[1]) > self._col_width("run_value_source", "basis_field_ident")):
                    raise CaseStateError(f"{ewhere}.source.basis_positions[{b_i}] 字段名超长")
                basis_refs.append(resolved_bp)

        mats_raw = src_raw["materials"]
        if not isinstance(mats_raw, list) or not mats_raw:
            raise CaseStateError(f"{ewhere}.source.materials 必须是非空数组")
        for m_i, mp_str in enumerate(mats_raw):
            if not isinstance(mp_str, str) or "error" in L.material_position(mp_str):
                raise CaseStateError(f"{ewhere}.source.materials[{m_i}] 词法不合法：{mp_str!r}")
            try:
                self._validate_material_in_exec(comp_row["execution_id"], mp_str)
            except M.Bad as b:
                raise CaseStateError(f"{ewhere}.source.materials[{m_i}] 在本执行无效 ({b.code})：{mp_str!r}")

        if is_list and "item_position" in raw_er:
            expected_ipos = self._derive_instance_position(self._inst_by_ident[raw_er["item_id"]])
            if raw_er["item_position"] != expected_ipos:
                raise CaseStateError(
                    f"{ewhere}.item_position ({raw_er['item_position']!r}) 与外键推导位置 ({expected_ipos!r}) 不一致"
                )

        # 值与字段声明核对
        er_rec = {
            "value_kind": vk,
            "source": {
                "kind": skind,
                "basis_refs": basis_refs,
                "materials": list(mats_raw),
            },
            "status": ist,
            "blocked_by_problem": i_prob,
            "provided_by": i_pby,
            "provide_when": i_pwhen,
        }
        if is_list:
            er_rec["item_seq"] = item_seq
            er_rec["item_id"] = raw_er["item_id"]

        if "ref_target" in f_def:
            if vk != "引用":
                raise CaseStateError(f"{ewhere}.value_kind 引用字段必须为 '引用'")
            rid = raw_er["ref_target_id"]
            if not isinstance(rid, str) or not re.fullmatch(L.INST_ID, rid):
                raise CaseStateError(f"{ewhere}.ref_target_id 词法不合法：{rid!r}")
            if is_list and rid == raw_er["item_id"]:
                raise CaseStateError(f"{ewhere}.ref_target_id 不能指向该列表项自身")
            raw_ref_pos = raw_er.get("ref_position")

            def _check_ref(ew=ewhere, cr=comp_row, te=t_entry, fd=f_def, r_id=rid, r_pos=raw_ref_pos):
                if not self._validate_reference_target(cr, te, fd, r_id, require_active=False):
                    raise CaseStateError(f"{ew}.ref_target_id 引用目标无效或违反 G2：{r_id!r}")
                if not cr["voided"]:
                    cr_root = self._root_ancestor_ident(cr)
                    if not self._ref_chain_within_root(self._inst_by_ident[r_id], cr_root):
                        raise CaseStateError(f"{ew}.ref_target_id 活跃实例不能持有跨旧作废根树的引用：{r_id!r}")
                if r_pos is not None:
                    expected_rpos = self._derive_instance_position(self._inst_by_ident[r_id])
                    if r_pos != expected_rpos:
                        raise CaseStateError(
                            f"{ew}.ref_position ({r_pos!r}) 与外键推导位置 ({expected_rpos!r}) 不一致"
                        )

            deferred_cross_checks.append(_check_ref)
            er_rec["ref_target_id"] = rid
            return er_rec

        ft = f_def["type"]
        if ft in C.DEF_TYPES:
            if vk != "定义数据":
                raise CaseStateError(f"{ewhere}.value_kind 定义字段必须为 '定义数据'")
            cid = raw_er["child_instance_id"]
            child = self._find_composite_instance(cid)
            if (child is None or child["execution_id"] != comp_row["execution_id"]
                    or child["parent_instance_id"] != comp_row["ident"]
                    or child["parent_field"] != f_def["identifier"]
                    or child["item_seq"] is not None
                    or child["type"] != ft
                    or cid in seen_bound_children):
                raise CaseStateError(f"{ewhere}.child_instance_id 归属或状态不合法：{cid!r}")
            seen_bound_children.add(cid)
            er_rec["child_instance_id"] = cid
            return er_rec

        if not ft.startswith("{") and ft not in C.VALUE_BUILTINS:
            if vk != "下层实例":
                raise CaseStateError(f"{ewhere}.value_kind 复合字段必须为 '下层实例'")
            cid = raw_er["child_instance_id"]
            child = self._find_composite_instance(cid)
            expected_seq = item_seq if is_list else None
            if (child is None or child["execution_id"] != comp_row["execution_id"]
                    or child["parent_instance_id"] != comp_row["ident"]
                    or child["parent_field"] != f_def["identifier"]
                    or child["item_seq"] != expected_seq
                    or child["type"] != ft
                    or cid in seen_bound_children):
                raise CaseStateError(f"{ewhere}.child_instance_id 归属或状态不合法：{cid!r}")
            seen_bound_children.add(cid)
            er_rec["child_instance_id"] = cid
            return er_rec

        # 字面量分支（内置值类型、def/core/type_ref、{base} 或 {path} 动态值类型）
        if vk != "字面量":
            raise CaseStateError(f"{ewhere}.value_kind 值字段必须为 '字面量'")
        val = raw_er["value"]
        if not isinstance(val, str) or len(val) > self._col_width("run_field_value", "literal_value"):
            raise CaseStateError(f"{ewhere}.value 不是字符串或超过列宽上限")

        if ft in C.VALUE_BUILTINS:
            allow_q = (comp_row["type"], f_def["identifier"]) in LANGUAGE_RAW_TEXT_FIELDS
            if not _valid_builtin_literal_value(ft, val, allow_quotes=allow_q):
                raise CaseStateError(f"{ewhere}.value 不符合 {ft} 规范写法：{val!r}")
        elif comp_row["type"] == "def/core/value_type_def" and ft == "{base}":
            base_res = comp_row["fields"]["base"].get("result")
            if base_res is None or base_res["value"] not in RL.SIX_VALUE_BUILTINS:
                raise CaseStateError(f"{ewhere}.value 写入 {{base}} 字段前 base 尚未设为 6 种内置值类型")
            if not _valid_builtin_literal_value(base_res["value"], val, allow_quotes=False):
                raise CaseStateError(f"{ewhere}.value 不符合 base ({base_res['value']}) 规范写法：{val!r}")
        else:
            def _check_dyn_val(ew=ewhere, cr=comp_row, te=t_entry, fi=f_idx, f_ty=ft, v=val):
                dyn_base = self._resolve_runtime_dynamic_value_base(
                    cr, te, fi, f_ty, require_active=False
                )
                if dyn_base is None or not _valid_builtin_literal_value(dyn_base, v, allow_quotes=False):
                    raise CaseStateError(f"{ew}.value 动态类型前序定义未就绪或字面量不合规范：{v!r}")

            deferred_cross_checks.append(_check_dyn_val)

        er_rec["value"] = val
        return er_rec

    # =====================================================================
    # 4.2 全部 7 个 inst.* 能力
    # =====================================================================

    def _require_inst_id_lex(self, val):
        if not isinstance(val, str) or not re.fullmatch(L.INST_ID, val):
            raise M.Bad("INSTANCE_ID_INVALID")
        return val

    def _require_ident_lex(self, val):
        if not isinstance(val, str) or "error" in L.identifier(val):
            raise M.Bad("IDENTIFIER_INVALID")
        return val

    def create_root(self, body):
        _check_body_layer1_inst(
            body,
            required=("execution_id", "materials"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② materials
        eid = self._require_exec_id_lex(body["execution_id"])
        mats = body["materials"]
        if not isinstance(mats, list):
            return {"error": "FORMAT_VALUE_INVALID"}
        for m in mats:
            if not isinstance(m, str) or "error" in L.material_position(m):
                return {"error": "MATERIAL_POSITION_INVALID"}

        # 第 3 层：① EXECUTION_NOT_FOUND -> ② ROOT_INSTANCE_ALREADY_EXISTS -> ③ 素材核对
        ex = self._find_execution(eid)
        if ex is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        if any(
            r["execution_id"] == eid and r["parent_instance_id"] is None and not r["voided"]
            for r in self.instance_rows
        ):
            return {"error": "ROOT_INSTANCE_ALREADY_EXISTS"}
        for m in mats:
            self._validate_material_in_exec(eid, m)

        # 首次根实例复用 execution_id；若已建过根实例（或该 ident 已被实例节点占用）则从 run_ident 分配新递增标识（G3）
        has_prior_root = any(
            r["execution_id"] == eid and r["parent_instance_id"] is None
            for r in self.instance_rows
        )
        if not has_prior_root and eid not in self._inst_by_ident:
            root_ident = eid
        else:
            pairs = self._peek_next_ident(1)
            root_ident = self._commit_allocated(pairs)[0]

        entry_type = ex["entry_type"]
        t_entry = self._get_composite_type_entry(entry_type)
        row = {
            "id": len(self.instance_rows) + 1,
            "ident": root_ident,
            "execution_id": eid,
            "parent_instance_id": None,
            "parent_field": None,
            "item_seq": None,
            "node_kind": "COMPOSITE",
            "type_kind": "STATIC_OR_BUILTIN",
            "type": entry_type,
            "status": "处理中",
            "voided": False,
            "void_reason": None,
            "voided_by": None,
            "materials": [OrderedDict([("position", m), ("source", "上层传下")]) for m in mats],
            "fields": self._make_empty_fields_map(t_entry),
        }
        self.instance_rows.append(row)
        self._inst_by_ident[root_ident] = row
        return {"ok": OrderedDict([("instance", self._snapshot_instance(row))])}

    def create_child(self, body):
        _check_body_layer1_inst(
            body,
            required=("parent_instance_id", "field", "type"),
            optional=("item_seq", "materials"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① parent_instance_id -> ② field -> ③ item_seq -> ④ type -> ⑤ materials
        pid = self._require_inst_id_lex(body["parent_instance_id"])
        fld = self._require_ident_lex(body["field"])
        iseq = None
        if "item_seq" in body:
            iseq = body["item_seq"]
            if not (isinstance(iseq, int) and not isinstance(iseq, bool) and 1 <= iseq <= L.MAX_INT):
                return {"error": "FORMAT_VALUE_INVALID"}
        ty = body["type"]
        if not isinstance(ty, str):
            return {"error": "TYPE_INVALID"}
        rt = L.type_ref(ty)
        if "error" in rt or rt["ok"]["kind"] == "dynamic" or (
            rt["ok"]["kind"] == "static" and "version" not in rt["ok"]
        ):
            return {"error": "TYPE_INVALID"}
        mats = body.get("materials", [])
        if "materials" in body:
            if not isinstance(mats, list):
                return {"error": "FORMAT_VALUE_INVALID"}
            for m in mats:
                if not isinstance(m, str) or "error" in L.material_position(m):
                    return {"error": "MATERIAL_POSITION_INVALID"}

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_IMMUTABLE -> ③ FIELD_NOT_DECLARED
        #        -> ④ VERSION_NOT_FOUND -> ⑤ FIELD_KIND_MISMATCH -> ⑥ 素材 -> ⑦ STORAGE_CONFLICT
        parent = self._find_composite_instance(pid)
        if parent is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if parent["status"] == "已完成" or parent["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}

        p_entry = self._get_composite_type_entry(parent["type"])
        f_def = next((f for f in p_entry["fields"] if f["identifier"] == fld), None)
        if f_def is None:
            return {"error": "FIELD_NOT_DECLARED"}

        # ④ 先核对传入 type 在类型库中是否存在
        tok = rt["ok"]
        if tok["kind"] == "static":
            if (tok["name"], tok["version"]) not in self._finalized_map:
                return {"error": "VERSION_NOT_FOUND"}
        else:
            if tok["name"] not in self.builtin_names:
                return {"error": "VERSION_NOT_FOUND"}

        # ⑤ 再核对字段类别、列表/非列表 item_seq 与子类型匹配
        child_type_entry = self._get_composite_type_entry(ty)
        if child_type_entry is None:
            return {"error": "FIELD_KIND_MISMATCH"}
        if "ref_target" in f_def or f_def.get("type") != ty:
            return {"error": "FIELD_KIND_MISMATCH"}
        if f_def["quantity"] == "列表":
            if iseq is None:
                return {"error": "FIELD_KIND_MISMATCH"}
        else:
            if iseq is not None:
                return {"error": "FIELD_KIND_MISMATCH"}

        # ⑥ 素材存在性与边界
        eid = parent["execution_id"]
        for m in mats:
            self._validate_material_in_exec(eid, m)

        # ⑦ 活跃子实例槽位冲突与列宽
        if iseq is None:
            conflict = any(
                r["parent_instance_id"] == pid and r["parent_field"] == fld and not r["voided"]
                for r in self.instance_rows
            )
        else:
            conflict = any(
                r["parent_instance_id"] == pid
                and r["parent_field"] == fld
                and r["item_seq"] == iseq
                and not r["voided"]
                for r in self.instance_rows
            )
        if conflict:
            return {"error": "STORAGE_CONFLICT"}

        pairs = self._peek_next_ident(1)
        cand_id = pairs[0][1]
        if (len(cand_id) > self._col_width("run_instance", "ident")
                or len(fld) > self._col_width("run_instance", "parent_field_ident")):
            return {"error": "STORAGE_CONFLICT"}

        child_id = self._commit_allocated(pairs)[0]
        row = {
            "id": len(self.instance_rows) + 1,
            "ident": child_id,
            "execution_id": eid,
            "parent_instance_id": pid,
            "parent_field": fld,
            "item_seq": iseq,
            "node_kind": "COMPOSITE",
            "type_kind": "STATIC_OR_BUILTIN",
            "type": ty,
            "status": "处理中",
            "voided": False,
            "void_reason": None,
            "voided_by": None,
            "materials": [OrderedDict([("position", m), ("source", "上层传下")]) for m in mats],
            "fields": self._make_empty_fields_map(child_type_entry),
        }
        self.instance_rows.append(row)
        self._inst_by_ident[child_id] = row
        return {"ok": OrderedDict([("instance", self._snapshot_instance(row))])}

    def append_material(self, body):
        _check_body_layer1_inst(
            body,
            required=("instance_id", "position", "source"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        iid = self._require_inst_id_lex(body["instance_id"])
        pos = body["position"]
        if not isinstance(pos, str) or "error" in L.material_position(pos):
            return {"error": "MATERIAL_POSITION_INVALID"}
        src = body["source"]
        if not isinstance(src, str) or src not in MATERIAL_SOURCES_APPEND:
            return {"error": "FORMAT_VALUE_INVALID"}

        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}

        self._validate_material_in_exec(inst["execution_id"], pos)
        inst["materials"].append(OrderedDict([("position", pos), ("source", src)]))
        return {"ok": OrderedDict([("instance", self._snapshot_instance(inst))])}

    def _validate_put_er_layer2(self, er):
        """第 2 层第 ④ 步：核对单条输入 result 或 items[*] 的结构、键白名单、内嵌标识/位置词法与结果级状态。"""
        if not isinstance(er, dict) or not er:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for v in er.values():
            if v is None or v == {} or v == []:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if "source" in er and not isinstance(er["source"], dict):
            raise M.Bad("FORMAT_STRUCTURE_INVALID")

        er_allowed = {
            "value_kind", "value", "child_instance_id", "ref_target_id",
            "source", "status", "provided_by", "provide_when",
        }
        er_required = ("value_kind", "source", "status")
        for k in er:
            if k not in er_allowed:
                raise M.Bad("FORMAT_KEY_UNKNOWN")
        for k in er_required:
            if k not in er:
                raise M.Bad("FORMAT_KEY_MISSING")

        vk = er["value_kind"]
        if not isinstance(vk, str) or vk not in VALUE_KINDS:
            raise M.Bad("FORMAT_VALUE_INVALID")

        if vk == "字面量":
            if "value" not in er or "child_instance_id" in er or "ref_target_id" in er:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            if not isinstance(er["value"], str):
                raise M.Bad("FORMAT_VALUE_INVALID")
        elif vk in ("下层实例", "定义数据"):
            if "child_instance_id" not in er or "value" in er or "ref_target_id" in er:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            self._require_inst_id_lex(er["child_instance_id"])
        else:
            if "ref_target_id" not in er or "value" in er or "child_instance_id" in er:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            self._require_inst_id_lex(er["ref_target_id"])

        src = er["source"]
        if not src:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for sk_name, sv in src.items():
            if sv is None or sv == {} or (sk_name != "basis_positions" and sv == []):
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if "basis_positions" in src and not isinstance(src["basis_positions"], list):
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if "materials" in src and not isinstance(src["materials"], list):
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for k in src:
            if k not in ("kind", "basis_positions", "materials"):
                raise M.Bad("FORMAT_KEY_UNKNOWN")
        for k in ("kind", "materials"):
            if k not in src:
                raise M.Bad("FORMAT_KEY_MISSING")

        skind = src["kind"]
        if not isinstance(skind, str) or skind not in SOURCE_KINDS:
            raise M.Bad("FORMAT_VALUE_INVALID")
        if skind != "推断" and "basis_positions" in src:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if skind == "推断":
            for bp in src.get("basis_positions", []):
                if not isinstance(bp, str) or "error" in L.instance_position(bp):
                    raise M.Bad("INSTANCE_POSITION_INVALID")
        for mp_str in src["materials"]:
            if not isinstance(mp_str, str) or "error" in L.material_position(mp_str):
                raise M.Bad("MATERIAL_POSITION_INVALID")

        ist = er["status"]
        if not isinstance(ist, str) or ist not in ITEM_STATUSES_PUT_42:
            raise M.Bad("FORMAT_VALUE_INVALID")
        if ist == "暂缺":
            if not (_plain_text_ok(er.get("provided_by")) and _plain_text_ok(er.get("provide_when"))):
                raise M.Bad("FORMAT_VALUE_INVALID")
        else:
            if "provided_by" in er or "provide_when" in er:
                raise M.Bad("FORMAT_VALUE_INVALID")

    def put_field(self, body):
        _check_body_layer1_inst(
            body,
            required=("instance_id", "field", "status"),
            optional=("provided_by", "provide_when", "result", "items"),
            allowed_empty_list_keys=("items",),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② field -> ③ status 与暂缺配对及 result/items 顶层互斥
        iid = self._require_inst_id_lex(body["instance_id"])
        fld = self._require_ident_lex(body["field"])
        fst = body["status"]
        if not isinstance(fst, str) or fst not in FIELD_STATUSES_42:
            return {"error": "FORMAT_VALUE_INVALID"}
        if fst == "暂缺":
            if not (_plain_text_ok(body.get("provided_by")) and _plain_text_ok(body.get("provide_when"))):
                return {"error": "FORMAT_VALUE_INVALID"}
        else:
            if "provided_by" in body or "provide_when" in body:
                return {"error": "FORMAT_VALUE_INVALID"}
        if "result" in body and "items" in body:
            return {"error": "FORMAT_VALUE_INVALID"}
        if fst == "待处理" and (
            "result" in body or (isinstance(body.get("items"), list) and len(body["items"]) > 0)
        ):
            return {"error": "FORMAT_VALUE_INVALID"}

        # ④ result / items[*] 子对象结构、键白名单、词法及聚合状态一致性
        has_result = "result" in body
        has_items = "items" in body
        if has_items and not isinstance(body["items"], list):
            return {"error": "FORMAT_STRUCTURE_INVALID"}

        if has_result:
            er = body["result"]
            self._validate_put_er_layer2(er)
            if fst != er["status"]:
                return {"error": "FORMAT_VALUE_INVALID"}
            if fst == "暂缺" and (
                body["provided_by"] != er["provided_by"] or body["provide_when"] != er["provide_when"]
            ):
                return {"error": "FORMAT_VALUE_INVALID"}
        elif has_items and len(body["items"]) > 0:
            for er in body["items"]:
                self._validate_put_er_layer2(er)
            agg_item = max(body["items"], key=lambda x: STATUS_AGG_RANK[x["status"]])
            agg_st = agg_item["status"]
            if fst != agg_st:
                return {"error": "FORMAT_VALUE_INVALID"}
            if agg_st == "暂缺" and (
                body["provided_by"] != agg_item["provided_by"]
                or body["provide_when"] != agg_item["provide_when"]
            ):
                return {"error": "FORMAT_VALUE_INVALID"}

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_IMMUTABLE -> ③ FIELD_NOT_DECLARED
        inst = self._find_composite_instance(iid)
        if inst is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}

        t_entry = self._get_composite_type_entry(inst["type"])
        f_idx = next((i for i, f in enumerate(t_entry["fields"]) if f["identifier"] == fld), None)
        if f_idx is None:
            return {"error": "FIELD_NOT_DECLARED"}
        f_def = t_entry["fields"][f_idx]
        fq = f_def["quantity"]
        cur_f = inst["fields"][fld]

        # ④ 已落地关联 run_instance 节点的字段禁重写、数量与 result/items 形态、值种类/字面量/{base}/{path}/子实例/出处配对
        if fq == "列表":
            if len(cur_f["items"]) > 0:
                return {"error": "FIELD_VALUE_INVALID"}
            if has_result:
                return {"error": "FIELD_VALUE_INVALID"}
        else:
            if cur_f.get("result") is not None and cur_f["result"]["value_kind"] in ("下层实例", "定义数据"):
                return {"error": "FIELD_VALUE_INVALID"}
            if has_items:
                return {"error": "FIELD_VALUE_INVALID"}
            if fq == "必填" and not has_result and fst == "已确认":
                return {"error": "FIELD_VALUE_INVALID"}

        # value_type_def 上重写或清空 base 时，须核对已存的 {base} 子字段字面量仍相容
        if inst["type"] == "def/core/value_type_def" and fld == "base":
            existing_base_lits = []
            for dep_f in ("options", "min_value", "max_value"):
                dep_rec = inst["fields"][dep_f]
                if dep_rec["quantity"] == "列表":
                    existing_base_lits.extend(it["value"] for it in dep_rec["items"])
                elif dep_rec.get("result") is not None:
                    existing_base_lits.append(dep_rec["result"]["value"])
            if existing_base_lits:
                if not has_result or body["result"]["value_kind"] != "字面量":
                    return {"error": "FIELD_VALUE_INVALID"}
                new_base = body["result"]["value"]
                if new_base not in RL.SIX_VALUE_BUILTINS:
                    return {"error": "FIELD_VALUE_INVALID"}
                if any(not _valid_builtin_literal_value(new_base, lit, allow_quotes=False) for lit in existing_base_lits):
                    return {"error": "FIELD_VALUE_INVALID"}

        is_list = fq == "列表"
        er_inputs = [body["result"]] if has_result else (body.get("items", []) if is_list else [])

        for seq_i, er in enumerate(er_inputs, 1):
            vk = er["value_kind"]
            skind = er["source"]["kind"]
            # 出处种类与宿主类型配对
            if inst["type"] in R6_BUILTIN_COMPOSITES:
                if skind != "定义":
                    return {"error": "FIELD_VALUE_INVALID"}
            else:
                is_def_field = f_def.get("type") in C.DEF_TYPES
                if is_def_field and skind != "定义":
                    return {"error": "FIELD_VALUE_INVALID"}
                if not is_def_field and skind == "定义":
                    return {"error": "FIELD_VALUE_INVALID"}

            if "ref_target" in f_def:
                if vk != "引用":
                    return {"error": "FIELD_VALUE_INVALID"}
            else:
                ft = f_def["type"]
                if ft in C.DEF_TYPES:
                    if vk != "定义数据":
                        return {"error": "FIELD_VALUE_INVALID"}
                    child = self._find_composite_instance(er["child_instance_id"])
                    if (child is None or child["execution_id"] != inst["execution_id"]
                            or child["voided"]
                            or child["parent_instance_id"] != inst["ident"]
                            or child["parent_field"] != fld
                            or child["item_seq"] is not None
                            or child["type"] != ft):
                        return {"error": "FIELD_VALUE_INVALID"}
                elif not ft.startswith("{") and ft not in C.VALUE_BUILTINS:
                    if vk != "下层实例":
                        return {"error": "FIELD_VALUE_INVALID"}
                    child = self._find_composite_instance(er["child_instance_id"])
                    expected_seq = seq_i if is_list else None
                    if (child is None or child["execution_id"] != inst["execution_id"]
                            or child["voided"]
                            or child["parent_instance_id"] != inst["ident"]
                            or child["parent_field"] != fld
                            or child["item_seq"] != expected_seq
                            or child["type"] != ft):
                        return {"error": "FIELD_VALUE_INVALID"}
                elif ft in C.VALUE_BUILTINS:
                    if vk != "字面量":
                        return {"error": "FIELD_VALUE_INVALID"}
                    allow_q = (inst["type"], fld) in LANGUAGE_RAW_TEXT_FIELDS
                    if not _valid_builtin_literal_value(ft, er["value"], allow_quotes=allow_q):
                        return {"error": "FIELD_VALUE_INVALID"}
                elif inst["type"] == "def/core/value_type_def" and ft == "{base}":
                    if vk != "字面量":
                        return {"error": "FIELD_VALUE_INVALID"}
                    base_res = inst["fields"]["base"].get("result")
                    if base_res is None or base_res["value"] not in RL.SIX_VALUE_BUILTINS:
                        return {"error": "FIELD_VALUE_INVALID"}
                    if not _valid_builtin_literal_value(base_res["value"], er["value"], allow_quotes=False):
                        return {"error": "FIELD_VALUE_INVALID"}
                else:
                    # 静态业务类型上的 {path} 动态字段
                    def_kind = self._static_dynamic_def_kind(t_entry, f_idx, ft)
                    if def_kind != "def/core/value_type_def" or vk != "字面量":
                        return {"error": "FIELD_VALUE_INVALID"}
                    dyn_base = self._resolve_runtime_dynamic_value_base(inst, t_entry, f_idx, ft)
                    if dyn_base is None or not _valid_builtin_literal_value(dyn_base, er["value"], allow_quotes=False):
                        return {"error": "FIELD_VALUE_INVALID"}

        # ⑤ REFERENCE_TARGET_INVALID（G2 与引用目标匹配）
        for er in er_inputs:
            if er["value_kind"] == "引用":
                if not self._validate_reference_target(inst, t_entry, f_def, er["ref_target_id"], require_active=True):
                    return {"error": "REFERENCE_TARGET_INVALID"}

        # ⑥ 出处推断依据位置与素材位置存在性/边界
        eid = inst["execution_id"]
        resolved_basis_list = []
        for er in er_inputs:
            src = er["source"]
            b_refs = []
            if src["kind"] == "推断":
                for bp in src.get("basis_positions", []):
                    rb = self._resolve_basis_position_in_exec(eid, bp)
                    if rb is None:
                        return {"error": "FIELD_VALUE_INVALID"}
                    b_refs.append(rb)
            for mp_str in src["materials"]:
                self._validate_material_in_exec(eid, mp_str)
            resolved_basis_list.append(b_refs)

        # ⑦ STORAGE_CONFLICT（列宽检查与预探测列表项 ident 长度，超长整单回滚零标识消耗）
        if fst == "暂缺":
            if (len(body["provided_by"]) > self._col_width("run_field_state", "missing_provided_by")
                    or len(body["provide_when"]) > self._col_width("run_field_state", "missing_provide_when")):
                return {"error": "STORAGE_CONFLICT"}
        for er, b_refs in zip(er_inputs, resolved_basis_list):
            if er["status"] == "暂缺":
                if (len(er["provided_by"]) > self._col_width("run_field_value", "missing_provided_by")
                        or len(er["provide_when"]) > self._col_width("run_field_value", "missing_provide_when")):
                    return {"error": "STORAGE_CONFLICT"}
            if er["value_kind"] == "字面量":
                if len(er["value"]) > self._col_width("run_field_value", "literal_value"):
                    return {"error": "STORAGE_CONFLICT"}
            for _, b_field in b_refs:
                if b_field is not None and len(b_field) > self._col_width("run_value_source", "basis_field_ident"):
                    return {"error": "STORAGE_CONFLICT"}

        need_leaf_alloc = is_list and len(er_inputs) > 0 and er_inputs[0]["value_kind"] in ("字面量", "引用")
        leaf_pairs = []
        if need_leaf_alloc:
            leaf_pairs = self._peek_next_ident(len(er_inputs))
            max_id_len = self._col_width("run_instance", "ident")
            max_pf_len = self._col_width("run_instance", "parent_field_ident")
            if len(fld) > max_pf_len or any(len(cand) > max_id_len for _, cand in leaf_pairs):
                return {"error": "STORAGE_CONFLICT"}

        # 全部校验通过：提交标识分配并更新实例字段与 LIST_ITEM_LEAF 行
        allocated_leaf_ids = self._commit_allocated(leaf_pairs) if need_leaf_alloc else []

        built_ers = []
        for seq_i, (er, b_refs) in enumerate(zip(er_inputs, resolved_basis_list), 1):
            vk = er["value_kind"]
            rec = {
                "value_kind": vk,
                "source": {
                    "kind": er["source"]["kind"],
                    "basis_refs": b_refs,
                    "materials": list(er["source"]["materials"]),
                },
                "status": er["status"],
                "blocked_by_problem": None,
                "provided_by": er.get("provided_by"),
                "provide_when": er.get("provide_when"),
            }
            if vk == "字面量":
                rec["value"] = er["value"]
            elif vk in ("下层实例", "定义数据"):
                rec["child_instance_id"] = er["child_instance_id"]
            else:
                rec["ref_target_id"] = er["ref_target_id"]

            if is_list:
                rec["item_seq"] = seq_i
                if vk == "下层实例":
                    rec["item_id"] = er["child_instance_id"]
                else:
                    leaf_id = allocated_leaf_ids[seq_i - 1]
                    rec["item_id"] = leaf_id
                    leaf_row = {
                        "id": len(self.instance_rows) + 1,
                        "ident": leaf_id,
                        "execution_id": eid,
                        "parent_instance_id": iid,
                        "parent_field": fld,
                        "item_seq": seq_i,
                        "node_kind": "LIST_ITEM_LEAF",
                        "type_kind": None,
                        "type": None,
                        "status": "处理中",
                        "voided": False,
                        "void_reason": None,
                        "voided_by": None,
                        "materials": [],
                        "fields": OrderedDict(),
                    }
                    self.instance_rows.append(leaf_row)
                    self._inst_by_ident[leaf_id] = leaf_row
            built_ers.append(rec)

        new_f_rec = {
            "field": fld,
            "quantity": fq,
            "status": fst,
            "blocked_by_problem": None,
            "provided_by": body.get("provided_by"),
            "provide_when": body.get("provide_when"),
        }
        if is_list:
            new_f_rec["items"] = built_ers
        else:
            new_f_rec["result"] = built_ers[0] if built_ers else None
        inst["fields"][fld] = new_f_rec
        return {"ok": OrderedDict([("instance", self._snapshot_instance(inst))])}

    def complete(self, body):
        _check_body_layer1_inst(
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
        if inst["status"] == "已完成" or inst["voided"]:
            return {"error": "INSTANCE_IMMUTABLE"}
        inst["status"] = "已完成"
        return {"ok": OrderedDict([("instance", self._snapshot_instance(inst))])}

    def void_subtree(self, body):
        _check_body_layer1_inst(
            body,
            required=("instance_id", "reason"),
            optional=("voided_by",),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① instance_id -> ② reason -> ③ voided_by
        iid = self._require_inst_id_lex(body["instance_id"])
        reason = body["reason"]
        if not _plain_text_ok(reason):
            return {"error": "FORMAT_VALUE_INVALID"}
        vby = None
        if "voided_by" in body:
            vby = self._require_inst_id_lex(body["voided_by"])
            if vby == iid:
                return {"error": "FORMAT_VALUE_INVALID"}

        # 第 3 层：① INSTANCE_NOT_FOUND -> ② INSTANCE_ALREADY_VOIDED -> ③ voided_by -> ④ STORAGE_CONFLICT
        target = self._find_composite_instance(iid)
        if target is None:
            return {"error": "INSTANCE_NOT_FOUND"}
        if target["voided"]:
            return {"error": "INSTANCE_ALREADY_VOIDED"}

        subtree = self._subtree_idents(iid)
        if vby is not None:
            vby_inst = self._find_composite_instance(vby)
            if vby_inst is None:
                return {"error": "INSTANCE_NOT_FOUND"}
            if vby_inst["execution_id"] != target["execution_id"] or vby_inst["voided"] or vby in subtree:
                return {"error": "FORMAT_VALUE_INVALID"}

        if len(reason) > self._col_width("run_instance", "void_reason"):
            return {"error": "STORAGE_CONFLICT"}

        voided_ids = []
        for row in self.instance_rows:
            if row["ident"] in subtree and not row["voided"]:
                row["voided"] = True
                row["void_reason"] = reason
                row["voided_by"] = vby
                voided_ids.append(row["ident"])

        return {"ok": OrderedDict([
            ("voided_ids", voided_ids),
            ("root_voided", self._snapshot_instance(target)),
        ])}

    def get(self, body):
        _check_body_layer1_inst(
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
        return {"ok": OrderedDict([("instance", self._snapshot_instance(inst))])}


METHODS = {
    "inst.create_root": "create_root",
    "inst.create_child": "create_child",
    "inst.append_material": "append_material",
    "inst.put_field": "put_field",
    "inst.complete": "complete",
    "inst.void_subtree": "void_subtree",
    "inst.get": "get",
}


def _rebuild_voided_comp_snapshot(comp_snap, reason, voided_by=None):
    out = OrderedDict()
    for k in (
        "instance_id", "execution_id", "position", "node_kind", "type_kind", "type",
        "parent_instance_id", "parent_field", "item_seq", "status",
    ):
        if k in comp_snap:
            out[k] = copy.deepcopy(comp_snap[k])
    out["voided"] = True
    out["void_reason"] = reason
    if voided_by is not None:
        out["voided_by"] = voided_by
    out["materials"] = copy.deepcopy(comp_snap["materials"])
    out["fields"] = copy.deepcopy(comp_snap["fields"])
    return out


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability not in METHODS:
        raise ValueError(f"未知能力：{capability}")
    if not isinstance(inp, dict):
        rt = InstRuntime(state=None, capability=capability)
        empty_snap = rt.export_state()
        return {"error": "FORMAT_STRUCTURE_INVALID"}, copy.deepcopy(empty_snap), empty_snap
    rt = InstRuntime(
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
    """由执行前状态和返回结果机械构造完整期望后状态，与执行后导出状态做严格相等比较（README 三、8）。"""
    if after["library"] != before["library"]:
        return "实例能力修改了类型库状态"
    if after["executions"] != before["executions"]:
        return "实例能力修改了执行主表状态"
    if after["material_docs"] != before["material_docs"]:
        return "实例能力修改了素材文档状态"
    if capability == "inst.get" or "error" in res:
        return None if after == before else "只读或报错后运行状态发生了变化"

    ok = res["ok"]
    expected = copy.deepcopy(before)

    if capability == "inst.create_root":
        inst = ok.get("instance", {})
        iid = inst.get("instance_id")
        if iid not in before["allocated_ids"]:
            expected["allocated_ids"].append(iid)
        expected["instances"].append(copy.deepcopy(inst))

    elif capability == "inst.create_child":
        inst = ok.get("instance", {})
        iid = inst.get("instance_id")
        if iid in before["allocated_ids"]:
            return "create_child 复用了已分配标识（违反 G3）"
        expected["allocated_ids"].append(iid)
        expected["instances"].append(copy.deepcopy(inst))

    elif capability == "inst.append_material":
        inst = ok.get("instance", {})
        iid = inst.get("instance_id")
        idx = next((i for i, x in enumerate(expected["instances"]) if x["instance_id"] == iid), None)
        if idx is None:
            return "append_material 目标实例在原状态中不存在"
        old_inst = expected["instances"][idx]
        if len(inst.get("materials", ())) != len(old_inst["materials"]) + 1:
            return "append_material 未恰好追加 1 条素材"
        if inst["materials"][:-1] != old_inst["materials"]:
            return "append_material 改动了原有素材列表前缀"
        for k in old_inst:
            if k != "materials" and inst.get(k) != old_inst[k]:
                return f"append_material 意外修改了属性 {k}"
        expected["instances"][idx] = copy.deepcopy(inst)

    elif capability == "inst.put_field":
        inst = ok.get("instance", {})
        iid = inst.get("instance_id")
        fld = inp.get("field")
        idx = next((i for i, x in enumerate(expected["instances"]) if x["instance_id"] == iid), None)
        if idx is None:
            return "put_field 目标实例在原状态中不存在"
        old_inst = expected["instances"][idx]
        for k in old_inst:
            if k != "fields" and inst.get(k) != old_inst[k]:
                return f"put_field 意外修改了非字段属性 {k}"
        if [f["field"] for f in inst.get("fields", ())] != [f["field"] for f in old_inst["fields"]]:
            return "put_field 改变了实例字段列表或 S4 顺序"
        for f_new, f_old in zip(inst["fields"], old_inst["fields"]):
            if f_new["field"] != fld and f_new != f_old:
                return f"put_field 意外修改了其他字段 {f_new['field']}"
        target_f = next((f for f in inst["fields"] if f["field"] == fld), None)
        if target_f is None:
            return "put_field 返回快照中未找到目标字段"
        if "items" in target_f and len(target_f["items"]) > 0 and target_f["items"][0]["value_kind"] != "下层实例":
            new_leaf_ids = [it["item_id"] for it in target_f["items"]]
            if len(set(new_leaf_ids)) != len(new_leaf_ids):
                return "put_field 分配的列表项标识存在重复"
            if any(lid in before["allocated_ids"] for lid in new_leaf_ids):
                return "put_field 复用了已分配标识（违反 G3）"
            expected["allocated_ids"].extend(new_leaf_ids)
        expected["instances"][idx] = copy.deepcopy(inst)

    elif capability == "inst.complete":
        inst = ok.get("instance", {})
        iid = inst.get("instance_id")
        idx = next((i for i, x in enumerate(expected["instances"]) if x["instance_id"] == iid), None)
        if idx is None:
            return "complete 目标实例在原状态中不存在"
        old_inst = copy.deepcopy(expected["instances"][idx])
        if old_inst["status"] != "处理中" or inst.get("status") != "已完成":
            return "complete 前后状态切换不合规范"
        old_inst["status"] = "已完成"
        if inst != old_inst:
            return "complete 修改了 status 之外的属性"
        expected["instances"][idx] = old_inst

    elif capability == "inst.void_subtree":
        voided_ids = ok.get("voided_ids")
        root_voided = ok.get("root_voided")
        target_id = inp.get("instance_id")
        reason = inp.get("reason")
        vby = inp.get("voided_by")
        if not isinstance(voided_ids, list) or len(voided_ids) != len(set(voided_ids)):
            return "void_subtree 返回的 voided_ids 为空或含重复项"

        children_by_parent = {}
        for comp in before["instances"]:
            if "parent_instance_id" in comp:
                children_by_parent.setdefault(comp["parent_instance_id"], []).append(comp["instance_id"])
        subtree_comps = set()
        stack = [target_id]
        while stack:
            cur = stack.pop()
            if cur in subtree_comps:
                continue
            subtree_comps.add(cur)
            for ch in children_by_parent.get(cur, ()):
                if ch not in subtree_comps:
                    stack.append(ch)

        newly_voided_comps = []
        newly_voided_leaves = []
        for comp in before["instances"]:
            if comp["instance_id"] in subtree_comps and not comp["voided"]:
                newly_voided_comps.append(comp["instance_id"])
                for f_snap in comp["fields"]:
                    for it in f_snap.get("items", ()):
                        if it["value_kind"] in ("字面量", "引用"):
                            newly_voided_leaves.append(it["item_id"])

        expected_voided_set = set(newly_voided_comps) | set(newly_voided_leaves)
        if set(voided_ids) != expected_voided_set:
            return f"void_subtree 的 voided_ids 集合 ({voided_ids}) 与预期 ({sorted(expected_voided_set)}) 不一致"
        comp_subseq = [x for x in voided_ids if x in set(newly_voided_comps)]
        if comp_subseq != newly_voided_comps:
            return "void_subtree 的 voided_ids 中 COMPOSITE 顺序与 run_instance.id 升序不一致"

        newly_comp_set = set(newly_voided_comps)
        for idx, comp in enumerate(expected["instances"]):
            if comp["instance_id"] in newly_comp_set:
                expected["instances"][idx] = _rebuild_voided_comp_snapshot(comp, reason, vby)

        exp_root = next((c for c in expected["instances"] if c["instance_id"] == target_id), None)
        if root_voided != exp_root:
            return "void_subtree 返回的 root_voided 与期望快照不一致"

    else:
        return f"后状态核对尚未支持：{capability}"

    if after != expected:
        return "执行后导出的完整状态与机械构造的期望后状态不一致"
    return None


def run(capability, inp):
    res, _, _ = execute_with_state(capability, inp)
    return res
