#!/usr/bin/env python3
"""素材文档登记、字符位置读取与原文引文机械定位的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》一、1，一、3，五、3，五、13，五、15 及库表设计原则 R4、R7，
直接复用 reference_lex、reference_model、reference_db、reference_library、reference_link，
在 LinkRuntime 之上扩展 material_docs 前置状态校验、统一状态快照导出与后状态比对，
实现步骤 4.1 全部 5 个能力与步骤 4.6 的 src.locate_quote 能力。
契约、错误码与快照格式见 docs/tests/README.md 第三节第 8 小节。
"""
from collections import OrderedDict
import copy
import re

import reference_db as DB
import reference_lex as L
import reference_library as LIB
import reference_link as RL
import reference_model as M

CaseStateError = RL.CaseStateError

DOC_SOURCES = ("原始数据", "用户补充")
BASE_LINK_STATE_KEYS = {"finalized", "designs", "allocated_ids", "executions"}


def _is_valid_doc_content(val):
    """文档正文校验：非空字符串、至少含 1 个非空白字符、不含 \\u0000、Unicode 码点数 <= 2147483647。"""
    if not isinstance(val, str) or val == "":
        return False
    if "\x00" in val or len(val) > L.MAX_INT:
        return False
    return any(not ch.isspace() for ch in val)


def _parse_whole_doc_position(text):
    """解析整份文档位置 src/dN（不允许带 起~止 片段）；失败返回 None，成功返回整数 doc_no。"""
    if not isinstance(text, str):
        return None
    r = L.material_position(text)
    if "error" in r or "start" in r["ok"]:
        return None
    return r["ok"]["doc"]


def _format_exported_doc(doc):
    out = OrderedDict([
        ("execution_id", doc["execution_id"]),
        ("doc", doc["doc"]),
        ("doc_no", doc["doc_no"]),
        ("source", doc["source"]),
        ("char_count", doc["char_count"]),
    ])
    if doc.get("replaces_doc") is not None:
        out["replaces_doc"] = doc["replaces_doc"]
    if doc.get("replaced_by") is not None:
        out["replaced_by"] = doc["replaced_by"]
    out["content"] = doc["content"]
    return out


def _format_registered_doc(doc):
    out = OrderedDict([
        ("doc", doc["doc"]),
        ("doc_no", doc["doc_no"]),
        ("execution_id", doc["execution_id"]),
        ("source", doc["source"]),
        ("char_count", doc["char_count"]),
    ])
    if doc.get("replaces_doc") is not None:
        out["replaces_doc"] = doc["replaces_doc"]
    out["content"] = doc["content"]
    return out


def _format_listed_doc(doc):
    out = OrderedDict([
        ("doc", doc["doc"]),
        ("doc_no", doc["doc_no"]),
        ("source", doc["source"]),
        ("char_count", doc["char_count"]),
    ])
    if doc.get("replaces_doc") is not None:
        out["replaces_doc"] = doc["replaces_doc"]
    if doc.get("replaced_by") is not None:
        out["replaced_by"] = doc["replaced_by"]
    return out


class SrcRuntime(RL.LinkRuntime):
    """步骤 4.1 / 4.6 运行态：在 LinkRuntime 基础上管理 run_material_doc。"""

    def _allowed_state_keys(self):
        return BASE_LINK_STATE_KEYS | {"material_docs"}

    def _load_state(self, state, capability=None, state_present=False):
        self._docs_by_exec = OrderedDict()
        if state is None:
            if state_present:
                raise CaseStateError("state 给出时必须是对象，不能为 null")
            return
        if not isinstance(state, dict):
            raise CaseStateError(f"state 必须是对象：{state!r}")

        allowed = self._allowed_state_keys()
        if not set(state.keys()) <= allowed:
            raise CaseStateError(f"state 含未知键：{sorted(set(state.keys()) - allowed)}")

        base_state = {k: v for k, v in state.items() if k in BASE_LINK_STATE_KEYS}
        super()._load_state(base_state, capability=capability, state_present=True)

        for ex in self.executions:
            self._docs_by_exec[ex["execution_id"]] = []

        self._load_material_docs_state(state.get("material_docs", []))

    def _load_material_docs_state(self, raw_docs):
        if not isinstance(raw_docs, list):
            raise CaseStateError("state.material_docs 必须是数组")

        doc_allowed = {"execution_id", "doc", "doc_no", "source", "content", "replaces_doc"}
        doc_required = {"execution_id", "doc", "source", "content"}

        for idx, rd in enumerate(raw_docs):
            where = f"state.material_docs[{idx}]"
            if not isinstance(rd, dict) or not rd:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in rd.items():
                if v is None:
                    raise CaseStateError(f"{where}.{k} 不能为 null")
            if not set(rd.keys()) <= doc_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(rd.keys()) - doc_allowed)}")
            if not doc_required <= set(rd.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(doc_required - set(rd.keys()))}")

            eid = rd["execution_id"]
            if not isinstance(eid, str) or eid not in self._docs_by_exec:
                raise CaseStateError(f"{where}.execution_id 在 state.executions 中不存在：{eid!r}")

            doc_no = _parse_whole_doc_position(rd["doc"])
            if doc_no is None:
                raise CaseStateError(f"{where}.doc 必须是合法整份文档位置 src/dN：{rd['doc']!r}")
            if "doc_no" in rd:
                dno_val = rd["doc_no"]
                if not (isinstance(dno_val, int) and not isinstance(dno_val, bool) and dno_val == doc_no):
                    raise CaseStateError(f"{where}.doc_no 必须与 doc ({rd['doc']!r}) 的序号一致：{dno_val!r}")

            docs_of_exec = self._docs_by_exec[eid]
            expected_no = len(docs_of_exec) + 1
            if doc_no != expected_no:
                raise CaseStateError(
                    f"{where}.doc 同一执行 ({eid}) 下文档序号必须从 1 开始连续递增，期望 src/d{expected_no}，实际 {rd['doc']!r}"
                )

            src = rd["source"]
            if not isinstance(src, str) or src not in DOC_SOURCES:
                raise CaseStateError(f"{where}.source 取值不合法：{src!r}")

            content = rd["content"]
            if not _is_valid_doc_content(content):
                raise CaseStateError(f"{where}.content 必须是非空非纯空白且不含 \\u0000 的字符串")

            rep_doc_str = None
            if "replaces_doc" in rd:
                if src != "原始数据":
                    raise CaseStateError(f"{where}.replaces_doc 仅允许 source=='原始数据' 的文档填写")
                rep_no = _parse_whole_doc_position(rd["replaces_doc"])
                if rep_no is None or rep_no >= doc_no:
                    raise CaseStateError(
                        f"{where}.replaces_doc 必须指向本执行已存在的前序整份文档：{rd['replaces_doc']!r}"
                    )
                target_doc = docs_of_exec[rep_no - 1]
                if target_doc["source"] != "原始数据":
                    raise CaseStateError(f"{where}.replaces_doc 被替换文档必须是 '原始数据'：{rd['replaces_doc']!r}")
                if target_doc.get("replaced_by") is not None:
                    raise CaseStateError(f"{where}.replaces_doc 同一旧文档不能被替换多次：{rd['replaces_doc']!r}")
                rep_doc_str = f"src/d{rep_no}"
                target_doc["replaced_by"] = f"src/d{doc_no}"

            docs_of_exec.append({
                "execution_id": eid,
                "doc": f"src/d{doc_no}",
                "doc_no": doc_no,
                "source": src,
                "char_count": len(content),
                "replaces_doc": rep_doc_str,
                "replaced_by": None,
                "content": content,
            })

    def export_state(self):
        base = super().export_state()
        docs_out = []
        for ex in self.executions:
            for doc in self._docs_by_exec.get(ex["execution_id"], ()):
                docs_out.append(_format_exported_doc(doc))
        base["material_docs"] = docs_out
        return base

    def _find_material_doc(self, eid, doc_no):
        docs = self._docs_by_exec.get(eid)
        if not docs or doc_no < 1 or doc_no > len(docs):
            return None
        return docs[doc_no - 1]

    def _validate_material_in_exec(self, eid, pos_text):
        """对已通过第 2 层 lex.material_position 的素材位置核对本执行存在性与码点上界。"""
        mp = L.material_position(pos_text)["ok"]
        doc = self._find_material_doc(eid, mp["doc"])
        if doc is None:
            raise M.Bad("MATERIAL_DOC_NOT_FOUND")
        if "start" in mp and mp["end"] > doc["char_count"]:
            raise M.Bad("MATERIAL_RANGE_OUT_OF_BOUNDS")
        return doc, mp

    def _require_exec_id_lex(self, val):
        if not isinstance(val, str) or not re.fullmatch(L.INST_ID, val):
            raise M.Bad("EXECUTION_ID_INVALID")
        return val

    # ---------- 4.1 全部 5 个能力与 4.6 src.locate_quote ----------

    def register_doc(self, body):
        RL._check_body_layer1(
            body,
            required=("execution_id", "source", "content"),
            optional=("replaces_doc",),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② source -> ③ replaces_doc -> ④ content
        eid = self._require_exec_id_lex(body["execution_id"])
        src = body["source"]
        if not isinstance(src, str) or src not in DOC_SOURCES:
            return {"error": "FORMAT_VALUE_INVALID"}
        rep_no = None
        if "replaces_doc" in body:
            rep_no = _parse_whole_doc_position(body["replaces_doc"])
            if rep_no is None:
                return {"error": "MATERIAL_POSITION_INVALID"}
        content = body["content"]
        if not _is_valid_doc_content(content):
            return {"error": "MATERIAL_CONTENT_EMPTY"}

        # 第 3 层：① 执行存在 -> ② replaces_doc 替换规则
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        target_doc = None
        rep_doc_str = None
        if rep_no is not None:
            if src == "用户补充":
                return {"error": "MATERIAL_REPLACE_INVALID"}
            target_doc = self._find_material_doc(eid, rep_no)
            if target_doc is None:
                return {"error": "MATERIAL_DOC_NOT_FOUND"}
            if target_doc["source"] != "原始数据" or target_doc.get("replaced_by") is not None:
                return {"error": "MATERIAL_REPLACE_INVALID"}
            rep_doc_str = f"src/d{rep_no}"

        docs_of_exec = self._docs_by_exec.setdefault(eid, [])
        doc_no = len(docs_of_exec) + 1
        doc_str = f"src/d{doc_no}"
        if target_doc is not None:
            target_doc["replaced_by"] = doc_str

        new_doc = {
            "execution_id": eid,
            "doc": doc_str,
            "doc_no": doc_no,
            "source": src,
            "char_count": len(content),
            "replaces_doc": rep_doc_str,
            "replaced_by": None,
            "content": content,
        }
        docs_of_exec.append(new_doc)
        return {"ok": OrderedDict([("doc", _format_registered_doc(new_doc))])}

    def read_doc(self, body):
        RL._check_body_layer1(
            body,
            required=("execution_id", "position"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        eid = self._require_exec_id_lex(body["execution_id"])
        pos = body["position"]
        if not isinstance(pos, str) or "error" in L.material_position(pos):
            return {"error": "MATERIAL_POSITION_INVALID"}

        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        doc, mp = self._validate_material_in_exec(eid, pos)

        out = OrderedDict([
            ("doc", doc["doc"]),
            ("position", pos),
            ("source", doc["source"]),
            ("char_count", doc["char_count"]),
        ])
        if "start" in mp:
            s_pos, e_pos = mp["start"], mp["end"]
            out["start"] = s_pos
            out["end"] = e_pos
            out["slice_length"] = e_pos - s_pos + 1
            text_val = doc["content"][s_pos - 1 : e_pos]
        else:
            text_val = doc["content"]

        if doc.get("replaces_doc") is not None:
            out["replaces_doc"] = doc["replaces_doc"]
        if doc.get("replaced_by") is not None:
            out["replaced_by"] = doc["replaced_by"]
        out["text"] = text_val
        return {"ok": out}

    def list_docs(self, body):
        RL._check_body_layer1(
            body,
            required=("execution_id",),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        eid = self._require_exec_id_lex(body["execution_id"])
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        docs_out = [_format_listed_doc(d) for d in self._docs_by_exec.get(eid, ())]
        return {"ok": OrderedDict([
            ("execution_id", eid),
            ("docs", docs_out),
        ])}

    def update_doc(self, body):
        RL._check_body_layer1(
            body,
            required=("execution_id", "doc", "content"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        eid = self._require_exec_id_lex(body["execution_id"])
        doc_no = _parse_whole_doc_position(body["doc"])
        if doc_no is None:
            return {"error": "MATERIAL_POSITION_INVALID"}
        if not _is_valid_doc_content(body["content"]):
            return {"error": "MATERIAL_CONTENT_EMPTY"}

        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        if self._find_material_doc(eid, doc_no) is None:
            return {"error": "MATERIAL_DOC_NOT_FOUND"}
        return {"error": "MATERIAL_DOC_IMMUTABLE"}

    def delete_doc(self, body):
        RL._check_body_layer1(
            body,
            required=("execution_id", "doc"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        eid = self._require_exec_id_lex(body["execution_id"])
        doc_no = _parse_whole_doc_position(body["doc"])
        if doc_no is None:
            return {"error": "MATERIAL_POSITION_INVALID"}

        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        if self._find_material_doc(eid, doc_no) is None:
            return {"error": "MATERIAL_DOC_NOT_FOUND"}
        return {"error": "MATERIAL_DOC_IMMUTABLE"}

    def locate_quote(self, body):
        RL._check_body_layer1(
            body,
            required=("execution_id", "scope", "quote"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：① execution_id -> ② scope -> ③ quote
        eid = self._require_exec_id_lex(body["execution_id"])
        scope = body["scope"]
        if not isinstance(scope, list):
            return {"error": "FORMAT_STRUCTURE_INVALID"}
        for item in scope:
            if not isinstance(item, str) or "error" in L.material_position(item):
                return {"error": "MATERIAL_POSITION_INVALID"}
        quote = body["quote"]
        if not isinstance(quote, str) or quote == "" or "\x00" in quote:
            return {"error": "QUOTE_INVALID"}

        # 第 3 层：① 执行存在 -> ② 全量 scope 存在性与范围边界 -> ③ 步长 1 重叠扫描并按绝对位置去重
        if self._find_execution(eid) is None:
            return {"error": "EXECUTION_NOT_FOUND"}
        resolved_segments = []
        for item in scope:
            doc, mp = self._validate_material_in_exec(eid, item)
            seg_start = mp.get("start", 1)
            seg_end = mp.get("end", doc["char_count"])
            resolved_segments.append((doc, seg_start, seg_end))

        hits = set()
        qlen = len(quote)
        for doc, seg_start, seg_end in resolved_segments:
            slice_text = doc["content"][seg_start - 1 : seg_end]
            pos = 0
            while True:
                idx = slice_text.find(quote, pos)
                if idx == -1:
                    break
                abs_start = seg_start + idx
                abs_end = abs_start + qlen - 1
                hits.add((doc["doc_no"], abs_start, abs_end))
                pos = idx + 1

        if len(hits) == 0:
            return {"error": "QUOTE_NOT_FOUND"}
        if len(hits) >= 2:
            return {"error": "QUOTE_AMBIGUOUS"}

        doc_no, abs_start, abs_end = next(iter(hits))
        return {"ok": OrderedDict([
            ("position", f"src/d{doc_no}/{abs_start}~{abs_end}"),
            ("doc", f"src/d{doc_no}"),
            ("start", abs_start),
            ("end", abs_end),
            ("quote", quote),
        ])}


METHODS = {
    "src.register_doc": "register_doc",
    "src.read_doc": "read_doc",
    "src.list_docs": "list_docs",
    "src.update_doc": "update_doc",
    "src.delete_doc": "delete_doc",
    "src.locate_quote": "locate_quote",
}


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability not in METHODS:
        raise ValueError(f"未知能力：{capability}")
    if not isinstance(inp, dict):
        rt = SrcRuntime(state=None, capability=capability)
        empty_snap = rt.export_state()
        return {"error": "FORMAT_STRUCTURE_INVALID"}, copy.deepcopy(empty_snap), empty_snap
    rt = SrcRuntime(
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
        return "素材能力修改了类型库状态"
    if after["executions"] != before["executions"]:
        return "素材能力修改了执行主表状态"
    if capability in ("src.read_doc", "src.list_docs", "src.locate_quote", "src.update_doc", "src.delete_doc") or "error" in res:
        return None if after == before else "只读、恒拒绝或报错后运行状态发生了变化"

    if capability != "src.register_doc":
        return f"后状态核对尚未支持：{capability}"

    ok_doc = res["ok"].get("doc", {})
    eid = ok_doc.get("execution_id")
    expected = copy.deepcopy(before)

    if "replaces_doc" in ok_doc:
        rep_target = ok_doc["replaces_doc"]
        updated_old = False
        for idx, old_doc in enumerate(expected["material_docs"]):
            if old_doc["execution_id"] == eid and old_doc["doc"] == rep_target:
                rebuilt = OrderedDict([
                    ("execution_id", old_doc["execution_id"]),
                    ("doc", old_doc["doc"]),
                    ("doc_no", old_doc["doc_no"]),
                    ("source", old_doc["source"]),
                    ("char_count", old_doc["char_count"]),
                ])
                if "replaces_doc" in old_doc:
                    rebuilt["replaces_doc"] = old_doc["replaces_doc"]
                rebuilt["replaced_by"] = ok_doc["doc"]
                rebuilt["content"] = old_doc["content"]
                expected["material_docs"][idx] = rebuilt
                updated_old = True
                break
        if not updated_old:
            return "register_doc 的 replaces_doc 在原状态中未找到对应文档"

    new_exported = OrderedDict([
        ("execution_id", eid),
        ("doc", ok_doc["doc"]),
        ("doc_no", ok_doc["doc_no"]),
        ("source", ok_doc["source"]),
        ("char_count", ok_doc["char_count"]),
    ])
    if "replaces_doc" in ok_doc:
        new_exported["replaces_doc"] = ok_doc["replaces_doc"]
    new_exported["content"] = ok_doc["content"]

    exec_order = {ex["execution_id"]: i for i, ex in enumerate(expected["executions"])}
    if eid not in exec_order:
        return "register_doc 返回的 execution_id 不在原状态 executions 中"
    target_rank = (exec_order[eid], new_exported["doc_no"])
    insert_at = len(expected["material_docs"])
    for idx, cur_doc in enumerate(expected["material_docs"]):
        cur_rank = (exec_order[cur_doc["execution_id"]], cur_doc["doc_no"])
        if cur_rank > target_rank:
            insert_at = idx
            break
    expected["material_docs"].insert(insert_at, new_exported)

    if after != expected:
        return "执行后导出的完整状态与机械构造的期望后状态不一致"
    return None


def run(capability, inp):
    res, _, _ = execute_with_state(capability, inp)
    return res
