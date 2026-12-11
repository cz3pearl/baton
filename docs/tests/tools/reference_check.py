#!/usr/bin/env python3
"""静态检查的参考实现（设计阶段的核对工具，不是产品代码）。

对一个设计包做静态检查，返回报错清单 {"errors": [{"rule", "at"}…]}；包本身不合格式时返回 {"error": 错误码}。
报错的规则编号、报在哪个定义位置，按 docs/tests/README.md 第四节的约定。

本文件随用例分步补齐：0.5.3 实现结构规则与传参规则（S1、S5、S6、S7、S8、S9、S15、S19、S20，以及 V3 的类型名解析）；
0.5.4 补上表达式与可见性规则（S11、S12、S16）和跨类型规则（S3、S10、V6）。S17、S18 由交换格式保证（读入时即被拒绝）。
0.5.4 审查后按 v9.10 修订：取值待定只与内置值类型相容；引用动态类型列表的项分清值类型、复合类型；S16 路径不经过可选字段；
定义字段只能是必填（S19）；S10 只报集合；自然语言校验的花括号；类型字面量按句法树收集；重名成员按对象身份区分。
0.5.3 修订的复核后：重复传参在任何情况下都报一条 S7；参数名称对全部参数判重；引用目标违反 S9、类型无法解析时，
类型视为无法确定，路径经过它时后面的段不再核对（README 三、4“类型无法确定”）。
v9.10 修订的复核后（v9.11）：表达式里的内置类型字面量也要能解析（V3）；S10 只追列表参数，不追重复传参；
引用的项是类型的值时按类型处理；“属于”的右边是单个取值待定的值时，它只可能是时间段。
0.5.3 审查后按 v9.9 修订：S1 片段恰好一个可为空的槽位、S6、S19、S20 的参数名称；引用沿引用追到底；S15 按句法找名字；
重复传参、重名成员、类型无法解析时的报告约定（README 三、4）。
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
COMPONENTS = {"def/core/field", "def/core/list_spec", "def/core/param", "def/core/argument", "def/core/check"}
ORDERED = {"def/core/number", "def/core/time_point", "def/core/relative_time"}
NAME_IN_TEXT = re.compile(r"\{([^{}]*)\}")
NAME_OK = re.compile(rf"\$?{L.IDENT}(?:\.{L.IDENT})*")
LITERAL_TYPE = {"text": "def/core/text", "number": "def/core/number", "time_point": "def/core/time_point",
                "time_span": "def/core/time_span", "relative_time": "def/core/relative_time",
                "boolean": "def/core/boolean"}


class _Unknown:
    """路径经过类型无法确定的成员（类型违反 V3，或引用目标违反 S9）：后面的段无从核对。"""


UNKNOWN = _Unknown()


def live_ids(members):
    """同类重名只留第一个，按对象身份记（内容完全相同的两个重名成员也能区分）。"""
    return {id(m) for m in firsts(members)}


def firsts(members):
    """同一标识符只留第一个（README 三、4：同类重名的后一个只报 S20）。"""
    seen, out = set(), []
    for m in members:
        if m["identifier"] not in seen:
            seen.add(m["identifier"])
            out.append(m)
    return out


def type_literals(text):
    """表达式里的类型字面量（按句法树找；文本字面量里的 def/… 不算；不合句法时没有）。"""
    r = S.expression(text)
    out = []

    def walk(x):
        if isinstance(x, dict):
            if "type" in x and isinstance(x["type"], dict) and "kind" in x["type"]:
                t = x["type"]
                out.append(t["name"] + (f"@{t['version']}" if "version" in t else ""))
            for v in x.values():
                walk(v)
        elif isinstance(x, list):
            for v in x:
                walk(v)
    if "ok" in r:
        walk(r["ok"])
    return out


def names_used(text, parse):
    """表达式或传参的值里写到的名字（只取第一段，如 {"$x", "a"}）；不合句法时按其中写到的 {名字} 算。"""
    r = parse(text)
    if "error" in r:
        return {n.split(".")[0] for n in NAME_IN_TEXT.findall(text) if NAME_OK.fullmatch(n)}
    out = set()

    def walk(x):
        if isinstance(x, dict):
            if "name" in x and isinstance(x["name"], list):
                out.add(x["name"][0])
            for v in x.values():
                walk(v)
        elif isinstance(x, list):
            for v in x:
                walk(v)
    walk(r["ok"])
    return out


class Checker:
    def __init__(self, pkg, finalized, builtin_pkg):
        self.pkg = pkg
        self.builtin = {t["identifier"]: t for t in builtin_pkg["types"]}
        self.drafts = {t["identifier"]: t for t in pkg["types"]}
        self.draft_obj_ids = {id(t) for t in pkg["types"]}
        self.finals = {(e["identifier"], e["version"]): e for e in finalized}
        self.latest_final_ver = {}
        for e in finalized:
            ident, ver = e["identifier"], e["version"]
            if ident not in self.latest_final_ver or ver > self.latest_final_ver[ident]:
                self.latest_final_ver[ident] = ver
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

    def resolve(self, text, from_draft=True):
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
            if from_draft:
                if t["name"] in self.drafts or self.latest_final_ver.get(t["name"]) != t["version"]:
                    return None  # 草稿只能用不带版本引本设计草稿，带版本必须引本设计无草稿的类型的最新定稿版本（v9.14 二、5、V3）
            return ("final", t["name"], t["version"]) if (t["name"], t["version"]) in self.finals else None
        return ("draft", t["name"], None) if t["name"] in self.drafts else None

    # ---------- 一个类型 ----------

    def check_type(self, t):
        P = t["identifier"]
        params = firsts(t.get("params", []))
        fields = t["fields"]
        live = live_ids(fields)  # 与前面的字段同标识符的字段只报 S20，其余规则不再检查它（README 三、4）
        pos_f = lambda f: f"{P}#{f}"  # noqa: E731
        # 类型名解析（V3）与 S19；类型有问题的字段不再查 S5，它的传参不再查 S7
        self.bad_type = set()
        for p in params:
            if p["type"] in {"def/core/type_ref"} | COMPONENTS | DEF_TYPES:
                self.report("S19", f"{P}#${p['identifier']}")
            elif self.resolve(p["type"]) is None:
                self.report("V3", f"{P}#${p['identifier']}")
        for f in firsts(fields):
            if f.get("type") in DEF_TYPES and f["quantity"] != "必填":
                self.report("S19", pos_f(f["identifier"]))  # 定义字段只能是必填（v9.10）
            if "type" in f and not f["type"].startswith("{"):
                if f["type"] in {"def/core/type_ref"} | COMPONENTS:
                    self.report("S19", pos_f(f["identifier"]))
                    self.bad_type.add(id(f))
                elif self.resolve(f["type"]) is None:
                    self.report("V3", pos_f(f["identifier"]))
                    self.bad_type.add(id(f))
        # S20：标识符（参数在前，字段在后）与字段名称
        seen = set()
        for p in t.get("params", []):
            if p["identifier"] in seen:
                self.report("S20", f"{P}#${p['identifier']}")
            seen.add(p["identifier"])
        pnames = set()
        for p in t.get("params", []):
            if p["name"] in pnames:
                self.report("S20", f"{P}#${p['identifier']}")
            pnames.add(p["name"])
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
            if id(f) not in live:
                continue
            ident = f["identifier"]
            needs = ("ref_target" in f or f["type"].startswith("{") or f["type"] in VALUE_BUILTINS
                     or f["type"] in DEF_TYPES)
            if needs and "description" not in f and id(f) not in self.bad_type:
                self.report("S5", pos_f(ident))
            ls = f.get("list_spec")
            if ls and "max_items" in ls and (ls["max_items"] < ls["min_items"] or ls["max_items"] < 1):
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
            if id(f) in live:
                self.check_arguments(t, i)
        self.check_dynamic_sources(t)
        self.check_checks(t)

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
        can_empty = lambda f: f["quantity"] == "可选" or (  # noqa: E731
            f["quantity"] == "列表" and f["list_spec"]["min_items"] == 0)
        for ident, f in fields.items():
            occ = [frag for sid, frag in slots if sid == ident]
            if len(occ) != 1:
                self.report("S1", f"{P}#{ident}")  # 出现次数不对时，不再检查它在不在片段里
            elif can_empty(f) and occ[0] is None:
                self.report("S1", f"{P}#{ident}")
        # 每个片段恰好一个可为空的槽位：按片段里实际写出的槽位计；有不存在的标识符的片段不再检查
        for part in r["ok"]["parts"]:
            if "fragment" in part:
                ids = [q["slot"] for q in part["fragment"] if "slot" in q]
                if all(i in fields for i in ids) and sum(1 for i in ids if can_empty(fields[i])) != 1:
                    self.report("S1", f"{P}#定义句")

    # ---------- S15 参数要用到 ----------

    def check_params_used(self, t):
        """S15。名字按句法找：文本字面量里的 {$x} 不算；表达式、传参的值不合句法时，按其中写到的 {名字} 算。"""
        P = t["identifier"]
        used = {f["ref_target"] for f in t["fields"] if "ref_target" in f}
        checks = list(t.get("type_checks", []))
        for f in t["fields"]:
            checks += f.get("field_checks", [])
            for a in f.get("arguments", []):
                used |= names_used(a["value"], S.arg_value)
        for c in checks:
            if c["form"] == "表达式":
                used |= names_used(c["content"], S.expression)
            elif c["form"] == "自然语言":
                used |= {"$" + n[1:].split(".")[0] for n in NAME_IN_TEXT.findall(c["content"]) if n.startswith("$")}
        for p in firsts(t.get("params", [])):
            if "$" + p["identifier"] not in used:
                self.report("S15", f"{P}#${p['identifier']}")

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
        ref = self.resolve(ty, from_draft=(id(t) in self.draft_obj_ids))
        return ("static", ref) if ref else ("unresolved", ty)

    def ref_ok(self, owner, f):
        """引用字段的目标合 S9：排在前面的列表字段或列表参数（目标本身是引用时，由 element_type 沿引用逐个查）。"""
        rt = f["ref_target"]
        if rt.startswith("$"):
            p = next((p for p in firsts(owner.get("params", [])) if p["identifier"] == rt[1:]), None)
            return p is not None and p["quantity"] == "列表"
        fields = owner["fields"]
        i = next((k for k, g in enumerate(fields) if g is f), None)
        j = next((k for k, g in enumerate(fields) if g["identifier"] == rt), None)
        if i is None or j is None or j >= i or fields[j]["quantity"] != "列表":
            return False
        return True

    def element_type(self, owner, f):
        """引用字段所指项的类型原文；目标不合 S9 时返回 None（类型无法确定）。"""
        if not self.ref_ok(owner, f):
            return None
        rt = f["ref_target"]
        if rt.startswith("$"):
            return next(p for p in firsts(owner.get("params", [])) if p["identifier"] == rt[1:])["type"]
        g = next(g for g in owner["fields"] if g["identifier"] == rt)
        return self.element_type(owner, g) if "ref_target" in g else g["type"]  # 引用的列表本身是引用：取它的元素类型

    def sub_entry(self, owner, cur):
        """路径往下走一段：当前字段的类型条目；类型无法确定时返回 UNKNOWN；不能往下走时返回 None。"""
        kind, detail = self.field_value_type(owner, cur)
        if kind == "unresolved":
            return UNKNOWN
        if kind == "ref":
            el = self.element_type(owner, cur)
            if el is None:
                return UNKNOWN
            if el.startswith("{"):
                return None  # 不能深入动态类型的值
            ref = self.resolve(el, from_draft=(id(owner) in self.draft_obj_ids))
            if ref is None:
                return UNKNOWN
            return self.entry(ref) if ref[0] in ("draft", "final", "builtin") else None
        if kind == "static":
            return self.entry(detail)
        if kind == "defdata":
            return self.builtin.get(detail)
        return None  # 值类型没有子字段；不能深入动态复合类型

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
                lt = LITERAL_TYPE.get(v["value"]["element_kind"])
                return (("value", lt, None) if lt else None, "列表")
            lt = LITERAL_TYPE.get(v["literal"])
            return (("value", lt, None) if lt else None, "必填")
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
            sub = self.sub_entry(owner, cur_field)
            if sub is None or sub is UNKNOWN:
                return sub  # 值类型、动态类型的值不能再往下取；类型无法确定时无从核对
            nxt = next((g for g in sub["fields"] if g["identifier"] == seg), None)
            if nxt is None:
                return None
            cur_field, owner = nxt, sub
            optional = optional or cur_field["quantity"] == "可选"
        owner_is_draft = id(owner) in self.draft_obj_ids
        kind, detail = self.field_value_type(owner, cur_field)
        if kind in ("dynamic", "defdata") or detail == "def/core/type_ref":
            return None  # 动态类型的值、定义字段（指它定义的类型）、类型的值，都不能传
        if kind == "ref":
            ty = self.element_type(owner, cur_field)  # 目标不合 S9 时为 None：类型无法确定，不比较
            if ty and (ty.startswith("{") or ty in DEF_TYPES or ty == "def/core/type_ref"):
                return None  # 引用的项是动态类型的值、定义字段或类型的值，同样不能传
            resolved = self.resolve(ty, from_draft=owner_is_draft) if ty else None
        elif kind == "static":
            resolved = detail
        elif kind == "value":
            resolved = ("value", detail, None)
        else:
            resolved = None
        q = "列表" if cur_field["quantity"] == "列表" else ("可选" if optional else "必填")
        return (resolved, q)

    def check_arguments(self, t, i):
        P = t["identifier"]
        f = t["fields"][i]
        args = f.get("arguments", [])
        at = lambda pid: f"{P}#{f['identifier']}/传参${pid}"  # noqa: E731
        counts = {}
        for a in args:
            counts[a["param"]] = counts.get(a["param"], 0) + 1
        for pid, n in counts.items():
            if n > 1:
                self.report("S7", at(pid))  # 同一参数传了多次：报一条 S7（字段类型有问题时也报），这些传参不再做其他检查
        sources = {}
        for a in args:
            if counts[a["param"]] > 1:
                continue
            src = self.source(t, i, a["value"])
            if src is UNKNOWN:
                pass  # 路径经过类型无法确定的字段：不查 S8，也不比较类型和数量
            elif src is None:
                self.report("S8", at(a["param"]))  # 违反 S8 的传参，不再检查它的类型和数量
            sources[a["param"]] = src
        kind, detail = self.field_value_type(t, f)
        if kind == "unresolved" or id(f) in getattr(self, "bad_type", ()):
            return
        callee_is_draft = False
        if kind == "dynamic":
            # 动态复合类型：S7 推迟到动态链接（D2）；动态值类型没有参数
            target = self.dynamic_def_type(t, i, detail)
            if target == "def/core/composite_type_def" or target is None or target is UNKNOWN:
                return
            params = []
        elif kind == "static":
            entry = self.entry(detail)
            callee_is_draft = entry is not None and id(entry) in self.draft_obj_ids
            params = entry.get("params", []) if entry else []
        else:
            params = []
        params = firsts(params)
        declared = {p["identifier"]: p for p in params}
        for p in params:
            n = counts.get(p["identifier"], 0)
            if n == 0:
                self.report("S7", at(p["identifier"]))
            elif n == 1 and sources.get(p["identifier"]) not in (None, UNKNOWN):
                ra, q = sources[p["identifier"]]
                tq = p["quantity"]
                q_ok = (tq == "列表" and q == "列表") or (tq == "必填" and q == "必填") or \
                       (tq == "可选" and q in ("必填", "可选"))
                rb = self.resolve(p["type"], from_draft=callee_is_draft) if p.get("type") else None
                if not q_ok or not self.same_type(ra, rb):
                    self.report("S7", at(p["identifier"]))
        for pid, n in counts.items():
            if pid not in declared and n == 1:
                self.report("S7", at(pid))

    def same_type(self, ra, rb):
        if ra is None or rb is None:
            return True  # 类型无法解析（已按 V3 或 S9 报告）时不比较
        return ra == rb

    def dynamic_def_type(self, t, i, text):
        """{X} 指向的定义字段的类型；不合 S16 时返回 None；路径经过类型无法确定的字段时返回 UNKNOWN。"""
        path = text[1:-1].split(".")
        fields = t["fields"]
        cur = next((g for g in fields[:i] if g["identifier"] == path[0]), None)
        owner = t
        for seg in path[1:]:
            if cur is None or cur["quantity"] != "必填":
                return None  # 不穿过列表，不经过可选字段（v9.10 S16）
            sub = self.sub_entry(owner, cur)
            if sub is UNKNOWN:
                return UNKNOWN
            if sub is None or self.field_value_type(owner, cur)[0] == "defdata":
                return None  # 定义字段指它定义的类型，不能往下取
            cur, owner = next((g for g in sub["fields"] if g["identifier"] == seg), None), sub
        if cur is None or cur["quantity"] != "必填":
            return None
        return cur["type"] if cur.get("type") in DEF_TYPES else None


# =====================================================================
# 0.5.4：S16、S11、S12（单个类型内），S3、S10、V6（跨类型）
# =====================================================================

def _first_fields(t):
    d = {}
    for g in t["fields"]:
        d.setdefault(g["identifier"], g)
    return d


def _s16(self, t):
    P = t["identifier"]
    fields = t["fields"]
    live = live_ids(fields)
    for i, f in enumerate(fields):
        ty = f.get("type", "")
        if id(f) not in live or not ty.startswith("{"):
            continue
        if self.dynamic_def_type(t, i, ty) is None:  # 路径经过类型无法确定的字段时不报
            self.report("S16", f"{P}#{f['identifier']}")


def _describe(self, owner, cur, prefix):
    """路径终点的字段 → 操作数的描述（不含 list、empty）。"""
    kind, detail = self.field_value_type(owner, cur)
    if kind == "value":
        return {"cat": "type"} if detail == "def/core/type_ref" else {"cat": "value", "kind": detail}
    if kind == "defdata":
        return {"cat": "type"}  # 指向定义字段的名字，指它定义的动态类型
    if kind == "dynamic":
        path = detail[1:-1].split(".")
        key = tuple(prefix + path)
        if owner["identifier"] in self.builtin:
            return {"cat": "pending", "kind": key}  # 定义数据中写作 {base} 的子字段：取值待定
        i = next((k for k, g in enumerate(owner["fields"]) if g is cur), len(owner["fields"]))
        dt = self.dynamic_def_type(owner, i, detail)
        if dt == "def/core/composite_type_def":
            return {"cat": "comp", "kind": ("dyn", key)}
        if dt is None or dt is UNKNOWN:
            return {"cat": "unknown"}  # 来源不合 S16（已另行报告），或经过类型无法确定的字段
        return {"cat": "pending", "kind": key}
    if kind == "static":
        return {"cat": "comp", "kind": ("static", detail)}
    if kind == "ref":
        el = self.element_type(owner, cur)
        if el is None:
            return {"cat": "unknown"}  # 引用目标不合 S9，已另行报告
        if el.startswith("{"):
            base = _base_list(owner, detail)
            i = next((k for k, g in enumerate(owner["fields"]) if g is base), len(owner["fields"]))
            dt = self.dynamic_def_type(owner, i, el)
            if dt == "def/core/composite_type_def":
                return {"cat": "comp", "kind": ("dyn", tuple(prefix + el[1:-1].split(".")))}
            return {"cat": "pending", "kind": None} if dt and dt is not UNKNOWN else {"cat": "unknown"}
        if el in DEF_TYPES or el == "def/core/type_ref":
            return {"cat": "type"}  # 引用的项是定义字段（指它定义的类型）或类型的值
        if el in VALUE_BUILTINS:
            return {"cat": "value", "kind": el}
        r = self.resolve(el, from_draft=(id(owner) in self.draft_obj_ids))
        return {"cat": "comp", "kind": ("static", r)} if r else {"cat": "unknown"}
    return {"cat": "unknown"}  # 类型名无法解析时已按 V3 报告


def _resolve_name(self, t, segs, visible, self_id=None, per_item=False):
    """名字 → 操作数描述；看不到或路径不合 S11 时返回 None。"""
    params = {p["identifier"]: p for p in firsts(t.get("params", []))}
    fields = _first_fields(t)
    head = segs[0]
    if head.startswith("$"):
        p = params.get(head[1:])
        if p is None:
            return None
        cur = {"type": p["type"], "quantity": p["quantity"], "identifier": head}
    else:
        if head not in visible or head not in fields:
            return None
        cur = fields[head]
    owner = t
    item = per_item and head == self_id
    can_empty = cur["quantity"] == "可选"
    is_list = cur["quantity"] == "列表" and not item
    prefix = [head]
    for seg in segs[1:]:
        if is_list:
            return None  # 不能穿过列表
        sub = self.sub_entry(owner, cur)
        if sub is UNKNOWN:
            return {"cat": "unknown", "list": False, "empty": True}  # 后面的段无从核对：不报 S11、S12
        if sub is None:
            return None  # 值类型没有子字段；不能深入动态复合类型
        nxt = next((g for g in sub["fields"] if g["identifier"] == seg), None)
        if nxt is None:
            return None
        cur, owner = nxt, sub
        prefix.append(seg)
        can_empty = can_empty or cur["quantity"] == "可选"
        is_list = cur["quantity"] == "列表"
    d = _describe(self, owner, cur, prefix[:-1])
    d["list"] = is_list
    d["empty"] = can_empty or is_list
    return d


def _base_list(owner, target, depth=0):
    """引用目标沿引用追到底，得到真正存值的那个列表字段（列表参数返回 None）。"""
    g = next((g for g in owner["fields"] if g["identifier"] == target), None)
    if g is not None and "ref_target" in g and depth < len(owner["fields"]):
        return _base_list(owner, g["ref_target"], depth + 1)
    return g


def _single(d):
    return d["cat"] in ("value", "pending", "comp") and not d["list"]


def _builtinish(d):
    return d["cat"] in ("value", "pending")


def _same(a, b):
    """两个值（或列表元素）的类型是否相同。取值待定是某种内置值类型（v9.10 S12）。"""
    if a["cat"] == "pending" or b["cat"] == "pending":
        return _builtinish(a) and _builtinish(b)
    return a["cat"] == b["cat"] and a["kind"] == b["kind"]


def _operand(self, t, v, ctx):
    visible, self_id, per_item, pos = ctx
    if "name" in v:
        d = _resolve_name(self, t, v["name"], visible, self_id, per_item)
        if d is None:
            self.report("S11", pos)
        return d
    if "type" in v:
        ty = v["type"]
        text = ty["name"] + (f"@{ty['version']}" if "version" in ty else "")
        if self.resolve(text) is None:  # 静态、内置都要能解析（如不存在的 def/core/money）
            self.report("V3", pos)
        return {"cat": "type", "list": False, "empty": False}
    if v["literal"] == "set":
        return {"cat": "set", "kind": LITERAL_TYPE.get(v["value"]["element_kind"]), "list": False, "empty": False}
    return {"cat": "value", "kind": LITERAL_TYPE.get(v["literal"]), "list": False, "empty": False}


def _condition_ok(op, l, r):
    if "unknown" in (l["cat"], r["cat"]):
        return True  # 类型无法确定，已按 V3、S9 或 S16 报告
    if op in ("属于", "不属于"):
        if not _single(l):
            return False
        if r["cat"] == "set":
            return l["cat"] == "pending" or (l["cat"] == "value" and l["kind"] == r["kind"])
        if r["cat"] == "type":
            return not r["list"]
        if r["list"]:
            return _same(l, dict(r, list=False))
        if (r["cat"] == "value" and r["kind"] == "def/core/time_span") or r["cat"] == "pending":
            # 右边是单个取值待定的值时，它只可能是时间段（v9.11 S12）
            return l["cat"] == "pending" or (l["cat"] == "value" and l["kind"] == "def/core/time_point")
        return False
    if op in ("等于", "不等于"):
        if l["cat"] == "type" and r["cat"] == "type":
            return not l["list"] and not r["list"]
        if "type" in (l["cat"], r["cat"]) or "set" in (l["cat"], r["cat"]):
            return False
        if l["list"] != r["list"]:
            return False
        return _same(l, r)
    # 不低于、不高于
    if not (_single(l) and _single(r)):
        return False
    if l["cat"] == "pending" or r["cat"] == "pending":
        return all(d["cat"] == "pending" or (d["cat"] == "value" and d["kind"] in ORDERED) for d in (l, r))
    return l["cat"] == r["cat"] == "value" and l["kind"] == r["kind"] and l["kind"] in ORDERED


def _walk_expr(self, t, e, ctx):
    pos = ctx[3]
    if "or" in e or "and" in e:
        for x in e.get("or", e.get("and")):
            _walk_expr(self, t, x, ctx)
        return
    if "not" in e:
        return _walk_expr(self, t, e["not"], ctx)
    if "group" in e:
        return _walk_expr(self, t, e["group"], ctx)
    if "operand" in e:
        d = _operand(self, t, e["operand"], ctx)
        if d is not None and d["cat"] != "unknown" and not d["empty"]:
            self.report("S12", pos)
        return
    l = _operand(self, t, e["left"], ctx)
    r = _operand(self, t, e["right"], ctx)
    if l is not None and r is not None and not _condition_ok(e["op"], l, r):
        self.report("S12", pos)


def _check_one(self, t, c, ctx):
    pos = ctx[3]
    if c["form"] == "表达式":
        r = S.expression(c["content"])
        if "error" in r:
            self.report("S12", pos)
            return
        _walk_expr(self, t, r["ok"], ctx)
    elif c["form"] == "自然语言":
        for name in NAME_IN_TEXT.findall(c["content"]):
            if not NAME_OK.fullmatch(name) or _resolve_name(self, t, name.split("."), *ctx[:3]) is None:
                self.report("S11", pos)
        rest = NAME_IN_TEXT.sub("", c["content"])
        if "{" in rest or "}" in rest:
            self.report("S11", pos)  # 花括号不成对或嵌套：这条校验报一条（v9.10 S11）


def _checks(self, t):
    P = t["identifier"]
    fields = t["fields"]
    all_ids = {g["identifier"] for g in fields}
    for n, c in enumerate(t.get("type_checks", []), 1):
        _check_one(self, t, c, (all_ids, None, False, f"{P}#类型校验{n}"))
    live = live_ids(fields)
    for i, f in enumerate(fields):
        if id(f) not in live:
            continue
        visible = {g["identifier"] for g in fields[:i + 1]}
        for n, c in enumerate(f.get("field_checks", []), 1):
            _check_one(self, t, c, (visible, f["identifier"], c["scope"] == "每项",
                                    f"{P}#{f['identifier']}/字段校验{n}"))


Checker.check_dynamic_sources = _s16
Checker.check_checks = _checks


def _member_types(self, entry):
    """一个类型条目中用到的类型：[(定义位置的成员, 类型原文)]，包括字段类型、参数类型、表达式中的类型字面量。"""
    out = [(f"${p['identifier']}", p["type"]) for p in firsts(entry.get("params", []))]
    out += [(f["identifier"], f["type"]) for f in firsts(entry["fields"]) if "type" in f and not f["type"].startswith("{")]
    for n, c in enumerate(entry.get("type_checks", []), 1):
        if c["form"] == "表达式":
            for ty in type_literals(c["content"]):
                out.append((f"类型校验{n}", ty))
    live = live_ids(entry["fields"])
    for f in entry["fields"]:
        if id(f) not in live:
            continue
        for n, c in enumerate(f.get("field_checks", []), 1):
            if c["form"] == "表达式":
                for ty in type_literals(c["content"]):
                    out.append((f"{f['identifier']}/字段校验{n}", ty))
    return out


def _cycles(self):
    """S3：在类型的依赖关系图（本设计草稿 + 其他已定稿类型的最新定稿版本，只看类型不看版本号）上，
    经过本设计草稿的环（含自环）中，草稿上落在环上的每一处出边（字段、参数、校验表达式中的每处类型字面量）各报一条；已定稿类型内部的边不报。
    """
    latest_finals = {}
    for (ident, ver), e in self.finals.items():
        if ident not in self.drafts:
            if ident not in latest_finals or ver > latest_finals[ident][0]:
                latest_finals[ident] = (ver, e)
    draft_edges = []
    adj = {}
    for t in self.pkg["types"]:
        a = t["identifier"]
        for member, ty in _member_types(self, t):
            r = L.type_ref(ty)
            if "ok" in r and r["ok"]["kind"] == "static":
                b = r["ok"]["name"]
                draft_edges.append((a, member, b))
                adj.setdefault(a, set()).add(b)
    for ident, (_, e) in latest_finals.items():
        for _, ty in _member_types(self, e):
            r = L.type_ref(ty)
            if "ok" in r and r["ok"]["kind"] == "static":
                adj.setdefault(ident, set()).add(r["ok"]["name"])
        for f in firsts(e["fields"]):
            for arg in f.get("arguments", []):
                ar = S.arg_value(arg["value"])
                if "ok" in ar and isinstance(ar["ok"].get("type"), dict) and ar["ok"]["type"].get("kind") == "static":
                    adj.setdefault(ident, set()).add(ar["ok"]["type"]["name"])

    def reaches(x, goal):
        seen, stack = set(), [x]
        while stack:
            n = stack.pop()
            if n == goal:
                return True
            if n in seen:
                continue
            seen.add(n)
            stack += list(adj.get(n, ()))
        return False

    for a, member, b in draft_edges:
        if reaches(b, a):
            self.report("S3", f"{a}#{member}")


def _byref(self):
    """S10：被用作引用目标（直接或经转交）的参数，只能由列表字段（可带路径）或按引用的列表参数传入，不能传字面量。"""
    entries = {("draft", t["identifier"], None): t for t in self.pkg["types"]}
    entries.update({("final", k[0], k[1]): e for k, e in self.finals.items()})
    byref = {k: set() for k in entries}
    changed = True
    while changed:
        changed = False
        for k, e in entries.items():
            list_params = {p["identifier"] for p in firsts(e.get("params", [])) if p["quantity"] == "列表"}
            for f in firsts(e["fields"]):
                rt = f.get("ref_target", "")
                if rt.startswith("$") and rt[1:] in list_params and rt[1:] not in byref[k]:
                    byref[k].add(rt[1:])  # 只有列表参数能被引用（S9）；引用非列表参数已按 S9 报告
                    changed = True
                tgt = self.resolve(f["type"], from_draft=(k[0] == "draft")) \
                    if "type" in f and not f["type"].startswith("{") else None
                passed = [a["param"] for a in f.get("arguments", [])]
                for a in f.get("arguments", []):
                    if passed.count(a["param"]) > 1:
                        continue  # 同一参数传了多次：只报 S7，不参与追溯
                    m = re.fullmatch(r"\{\$([a-z][a-z0-9_]*)\}", a["value"])
                    if m and m.group(1) in list_params and tgt in byref and a["param"] in byref[tgt] \
                            and m.group(1) not in byref[k]:
                        byref[k].add(m.group(1))
                        changed = True
    for t in self.pkg["types"]:
        for f in firsts(t["fields"]):
            tgt = self.resolve(f["type"], from_draft=True) \
                if "type" in f and not f["type"].startswith("{") else None
            if tgt not in byref:
                continue
            passed = [a["param"] for a in f.get("arguments", [])]
            for a in f.get("arguments", []):
                if a["param"] not in byref[tgt] or passed.count(a["param"]) > 1:
                    continue
                v = S.arg_value(a["value"])
                if "ok" in v and v["ok"].get("literal") == "set":  # 单个值的数量不对，由 S7 报告
                    self.report("S10", f"{t['identifier']}#{f['identifier']}/传参${a['param']}")


def _versions(self):
    """V6：每个草稿的整棵依赖树里，同一个类型只能有一个版本（草稿也算一个版本）。"""
    def deps(key, seen):
        if key in seen:
            return
        seen.add(key)
        entry = self.drafts.get(key[1]) if key[0] == "draft" else self.finals.get((key[1], key[2]))
        if entry is None:
            return
        for _, ty in _member_types(self, entry):
            r = self.resolve(ty, from_draft=(key[0] == "draft"))
            if r and r[0] in ("draft", "final"):
                deps(r, seen)

    for t in self.pkg["types"]:
        seen = set()
        deps(("draft", t["identifier"], None), seen)
        by_name = {}
        for kind, name, ver in seen:
            by_name.setdefault(name, set()).add(ver if kind == "final" else "草稿")
        for name in sorted(n for n, vs in by_name.items() if len(vs) > 1):
            self.report("V6", t["identifier"])


def check(inp):
    try:
        pkg = M.parse(M.input_text(inp))
        M.read(pkg)
        if pkg["package"] != "设计":  # 只检查设计包（README 三、4）
            return {"error": "FORMAT_VALUE_INVALID"}
    except M.Bad as b:
        return {"error": b.code}
    with open(os.path.join(M.SAMPLES_DIR, "builtin.json"), encoding="utf-8") as fh:
        builtin = json.load(fh)
    c = Checker(pkg, inp.get("finalized", []), builtin)
    for t in pkg["types"]:
        c.check_type(t)
    _cycles(c)
    _byref(c)
    _versions(c)
    return {"ok": {"errors": sorted(c.errors, key=lambda e: (e["rule"], e["at"]))}}


CAPABILITIES = {"check.design": check}


def run(capability, inp):
    return CAPABILITIES[capability](inp)
