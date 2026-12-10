#!/usr/bin/env python3
"""静态检查的参考实现（设计阶段的核对工具，不是产品代码）。

对一个设计包做静态检查，返回报错清单 {"errors": [{"rule", "at"}…]}；包本身不合格式时返回 {"error": 错误码}。
报错的规则编号、报在哪个定义位置，按 docs/tests/README.md 第四节的约定。

本文件随用例分步补齐：0.5.3 实现结构规则与传参规则（S1、S5、S6、S7、S8、S9、S15、S19、S20，以及 V3 的类型名解析）；
S11、S12、S16、S3、S10、V6 在 0.5.4 补上。S17、S18 由交换格式保证（读入时即被拒绝）。
"""
import json
import os
import re

import reference_lex as L
import reference_model as M
import reference_syntax as S

VALUE_BUILTINS = {"def/core/text", "def/core/number", "def/core/time_point", "def/core/time_span",
                  "def/core/relative_time", "def/core/boolean", "def/core/type_ref"}
DEF_TYPES = {"def/core/value_type_def", "def/core/composite_type_def"}
LITERAL_TYPE = {"text": "def/core/text", "number": "def/core/number", "time_point": "def/core/time_point",
                "time_span": "def/core/time_span", "relative_time": "def/core/relative_time",
                "boolean": "def/core/boolean"}


class Checker:
    def __init__(self, pkg, finalized, builtin_pkg):
        self.pkg = pkg
        self.builtin = {t["identifier"]: t for t in builtin_pkg["types"]}
        self.drafts = {t["identifier"]: t for t in pkg["types"]}
        self.finals = {(e["identifier"], e["version"]): e for e in finalized}
        self.errors = []

    # ---------- 基础 ----------

    def report(self, rule, at):
        self.errors.append({"rule": rule, "at": at})

    def entry(self, ref):
        """已解析的类型引用 → 类型条目（内置复合、草稿、定稿版本），值类型返回 None。"""
        kind, name, ver = ref
        if kind == "builtin":
            return self.builtin.get(name)
        if kind == "draft":
            return self.drafts.get(name)
        if kind == "final":
            return self.finals.get((name, ver))
        return None

    def resolve(self, text):
        """类型名原文 → (种类, 全名, 版本)；不能解析时返回 None。动态类型返回 ("dynamic", 路径, None)。"""
        r = L.type_ref(text)
        if "error" in r:
            return None
        t = r["ok"]
        if t["kind"] == "dynamic":
            return ("dynamic", t["path"], None)
        if t["kind"] == "builtin":
            if t["name"] in VALUE_BUILTINS:
                return ("value", t["name"], None)
            return ("builtin", t["name"], None) if t["name"] in self.builtin else None
        if "version" in t:
            return ("final", t["name"], t["version"]) if (t["name"], t["version"]) in self.finals else None
        return ("draft", t["name"], None) if t["name"] in self.drafts else None

    # ---------- 一个类型 ----------

    def check_type(self, t):
        P = t["identifier"]
        params = t.get("params", [])
        fields = t["fields"]
        pos_f = lambda f: f"{P}#{f}"  # noqa: E731
        # 类型名解析（V3）与 S19
        for p in params:
            if p["type"] == "def/core/type_ref":
                self.report("S19", f"{P}#${p['identifier']}")
            elif self.resolve(p["type"]) is None:
                self.report("V3", f"{P}#${p['identifier']}")
        for f in fields:
            if "type" in f and not f["type"].startswith("{"):
                if f["type"] == "def/core/type_ref":
                    self.report("S19", pos_f(f["identifier"]))
                elif self.resolve(f["type"]) is None:
                    self.report("V3", pos_f(f["identifier"]))
        # S20：标识符（参数在前，字段在后）与字段名称
        seen = set()
        for p in params:
            if p["identifier"] in seen:
                self.report("S20", f"{P}#${p['identifier']}")
            seen.add(p["identifier"])
        names = set()
        for f in fields:
            if f["identifier"] in seen:
                self.report("S20", pos_f(f["identifier"]))
            seen.add(f["identifier"])
            if f["name"] in names:
                self.report("S20", pos_f(f["identifier"]))
            names.add(f["name"])
        # S5、S6、S9
        for i, f in enumerate(fields):
            ident = f["identifier"]
            needs = ("ref_target" in f or f["type"].startswith("{") or f["type"] in VALUE_BUILTINS
                     or f["type"] in DEF_TYPES)
            if needs and "description" not in f:
                self.report("S5", pos_f(ident))
            ls = f.get("list_spec")
            if ls and "max_items" in ls and ls["max_items"] < ls["min_items"]:
                self.report("S6", pos_f(ident))
            if "ref_target" in f:
                rt = f["ref_target"]
                if rt.startswith("$"):
                    p = next((p for p in params if p["identifier"] == rt[1:]), None)
                    ok = p is not None and p["quantity"] == "列表"
                else:
                    j = next((k for k, g in enumerate(fields) if g["identifier"] == rt), None)
                    ok = j is not None and j < i and fields[j]["quantity"] == "列表"
                if not ok:
                    self.report("S9", pos_f(ident))
        self.check_sentence(t)
        self.check_params_used(t)
        for i, f in enumerate(fields):
            self.check_arguments(t, i)

    # ---------- S1 定义句 ----------

    def check_sentence(self, t):
        P = t["identifier"]
        r = S.template(t["sentence"])
        if "error" in r:
            self.report("S1", f"{P}#定义句")
            return
        slots = []  # (字段标识符, 所在片段的编号或 None)
        for k, part in enumerate(r["ok"]["parts"]):
            if "slot" in part:
                slots.append((part["slot"], None))
            elif "fragment" in part:
                slots += [(q["slot"], k) for q in part["fragment"] if "slot" in q]
        fields = {}
        for f in t["fields"]:
            fields.setdefault(f["identifier"], f)
        for sid, _ in slots:
            if sid not in fields:
                self.report("S1", f"{P}#定义句")
        empties = {}
        for ident, f in fields.items():
            occ = [frag for sid, frag in slots if sid == ident]
            if len(occ) != 1:
                self.report("S1", f"{P}#{ident}")
                continue
            can_empty = f["quantity"] == "可选" or (f["quantity"] == "列表" and f["list_spec"]["min_items"] == 0)
            if can_empty:
                if occ[0] is None:
                    self.report("S1", f"{P}#{ident}")
                else:
                    empties.setdefault(occ[0], []).append(ident)
        for frag, ids in empties.items():
            if len(ids) > 1:
                self.report("S1", f"{P}#定义句")

    # ---------- S15 参数要用到 ----------

    def check_params_used(self, t):
        P = t["identifier"]
        texts = [c["content"] for c in t.get("type_checks", []) if c["form"] != "内置"]
        for f in t["fields"]:
            texts += [c["content"] for c in f.get("field_checks", []) if c["form"] != "内置"]
            texts += [a["value"] for a in f.get("arguments", [])]
        targets = {f["ref_target"] for f in t["fields"] if "ref_target" in f}
        for p in t.get("params", []):
            pid = p["identifier"]
            used = f"${pid}" in targets or any(re.search(r"\{\$" + pid + r"[.}]", x) for x in texts)
            if not used:
                self.report("S15", f"{P}#${pid}")

    # ---------- S7、S8 传参 ----------

    def field_value_type(self, t, f):
        """字段值的类型：("value"|"static"|"defdata"|"dynamic"|"ref", 详情)，以及数量。"""
        if "ref_target" in f:
            return ("ref", f["ref_target"])
        ty = f["type"]
        if ty.startswith("{"):
            return ("dynamic", ty)
        if ty in VALUE_BUILTINS:
            return ("value", ty)
        if ty in DEF_TYPES:
            return ("defdata", ty)
        ref = self.resolve(ty)
        return ("static", ref) if ref else ("unresolved", ty)

    def element_type(self, owner, target):
        """引用目标的元素类型：列表参数或列表字段的类型原文。"""
        if target.startswith("$"):
            p = next((p for p in owner.get("params", []) if p["identifier"] == target[1:]), None)
            return p["type"] if p else None
        g = next((g for g in owner["fields"] if g["identifier"] == target), None)
        return g.get("type") if g else None

    def source(self, t, i, value):
        """传参的值 → (类型原文, 数量)；不合 S8 时返回 None。数量为 必填 / 可选 / 列表。"""
        r = S.arg_value(value)
        if "error" in r:
            return None
        v = r["ok"]
        if "type" in v:
            return None  # 不能传类型本身
        if "literal" in v:
            if v["literal"] == "set":
                return (LITERAL_TYPE.get(v["value"]["element_kind"]), "列表")
            return (LITERAL_TYPE.get(v["literal"]), "必填")
        path = v["name"]
        fields = t["fields"]
        if path[0].startswith("$"):
            p = next((p for p in t.get("params", []) if p["identifier"] == path[0][1:]), None)
            if p is None:
                return None
            cur_type, cur_q, owner = p["type"], p["quantity"], t
            cur_field = {"type": p["type"], "quantity": p["quantity"]}
        else:
            j = next((k for k, g in enumerate(fields) if g["identifier"] == path[0]), None)
            if j is None or j >= i:
                return None  # 只能传排在前面的字段
            cur_field, owner = fields[j], t
        optional = cur_field["quantity"] == "可选"
        for seg in path[1:]:
            if cur_field["quantity"] == "列表":
                return None  # 不能穿过列表
            kind, detail = self.field_value_type(owner, cur_field)
            if kind == "ref":
                el = self.element_type(owner, detail)
                ref = self.resolve(el) if el else None
                sub = self.entry(ref) if ref and ref[0] in ("draft", "final", "builtin") else None
            elif kind == "static":
                sub = self.entry(detail)
            elif kind == "defdata":
                sub = self.builtin.get(detail)
            else:
                return None  # 值类型、动态类型的值不能再往下取
            if sub is None:
                return None
            nxt = next((g for g in sub["fields"] if g["identifier"] == seg), None)
            if nxt is None:
                return None
            cur_field, owner = nxt, sub
            optional = optional or cur_field["quantity"] == "可选"
        kind, detail = self.field_value_type(owner, cur_field)
        if kind in ("dynamic", "defdata") or detail == "def/core/type_ref":
            return None  # 动态类型的值、定义字段（指它定义的类型）、类型的值，都不能传
        if kind == "ref":
            ty = self.element_type(owner, detail)
        elif kind == "static":
            ty = cur_field["type"]
        else:
            ty = detail
        q = "列表" if cur_field["quantity"] == "列表" else ("可选" if optional else "必填")
        return (ty, q)

    def check_arguments(self, t, i):
        P = t["identifier"]
        f = t["fields"][i]
        args = f.get("arguments", [])
        at = lambda pid: f"{P}#{f['identifier']}/传参${pid}"  # noqa: E731
        sources = {}
        for a in args:
            src = self.source(t, i, a["value"])
            if src is None:
                self.report("S8", at(a["param"]))
            sources.setdefault(a["param"], src)
        kind, detail = self.field_value_type(t, f)
        if kind == "unresolved":
            return
        if kind == "dynamic":
            # 动态复合类型：S7 推迟到动态链接（D2）；动态值类型没有参数
            target = self.dynamic_def_type(t, i, detail)
            if target == "def/core/composite_type_def" or target is None:
                return
            params = []
        elif kind == "static":
            entry = self.entry(detail)
            params = entry.get("params", []) if entry else []
        else:
            params = []
        declared = {p["identifier"]: p for p in params}
        passed = [a["param"] for a in args]
        for p in params:
            n = passed.count(p["identifier"])
            if n != 1:
                self.report("S7", at(p["identifier"]))
            elif sources.get(p["identifier"]) is not None:
                ty, q = sources[p["identifier"]]
                tq = p["quantity"]
                q_ok = (tq == "列表" and q == "列表") or (tq == "必填" and q == "必填") or \
                       (tq == "可选" and q in ("必填", "可选"))
                if not q_ok or not self.same_type(ty, p["type"]):
                    self.report("S7", at(p["identifier"]))
        for a in args:
            if a["param"] not in declared:
                self.report("S7", at(a["param"]))

    def same_type(self, a, b):
        ra, rb = self.resolve(a) if a else None, self.resolve(b) if b else None
        return ra is not None and ra == rb

    def dynamic_def_type(self, t, i, text):
        """{X} 指向的定义字段的类型；找不到时返回 None（S16 的事，0.5.4）。"""
        path = text[1:-1].split(".")
        fields = t["fields"]
        cur = next((g for g in fields[:i] if g["identifier"] == path[0]), None)
        owner = t
        for seg in path[1:]:
            if cur is None or cur["quantity"] == "列表":
                return None
            kind, detail = self.field_value_type(owner, cur)
            sub = self.entry(detail) if kind == "static" else None
            if sub is None:
                return None
            cur, owner = next((g for g in sub["fields"] if g["identifier"] == seg), None), sub
        return cur["type"] if cur and cur.get("type") in DEF_TYPES else None


def check(inp):
    try:
        pkg = json.loads(M.input_text(inp))
        M.read(pkg)
        if pkg["package"] != "设计":
            return {"error": "FORMAT_VALUE_INVALID"}
    except M.Bad as b:
        return {"error": b.code}
    with open(os.path.join(M.SAMPLES_DIR, "builtin.json"), encoding="utf-8") as fh:
        builtin = json.load(fh)
    c = Checker(pkg, inp.get("finalized", []), builtin)
    for t in pkg["types"]:
        c.check_type(t)
    return {"ok": {"errors": sorted(c.errors, key=lambda e: (e["rule"], e["at"]))}}


CAPABILITIES = {"check.design": check}


def run(capability, inp):
    return CAPABILITIES[capability](inp)
