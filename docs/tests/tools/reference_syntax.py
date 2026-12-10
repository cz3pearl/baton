#!/usr/bin/env python3
"""句法层的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》三、1 实现表达式、定义句、传参的值的解析与生成，以及字段校验简写的展开。
结果的结构见 docs/tests/README.md。每个能力返回 {"ok": 结果} 或 {"error": 错误码}。
"""
import re

import reference_lex as L

IDENT = L.IDENT
OPS = ["不属于", "不等于", "不低于", "不高于", "属于", "等于"]
KEYWORDS = ["不为空", "为空"] + OPS + ["非", "且", "或"]
NAME_RE = re.compile(rf"\{{(\$?{IDENT}(?:\.{IDENT})*)\}}")
TYPE_RE = re.compile(r"def(?:/[a-z][a-z0-9_]*)+(?:@[0-9]+)?")


class Bad(Exception):
    pass


# ---------- 值 ----------

def _set_extent(s, i):
    """从 s[i] == '{' 起，按集合元素的写法向后扫描，返回集合结束后的位置。"""
    j = i + 1
    while True:
        for _, pat in L.ELEMENT_PATTERNS:
            m = re.compile(pat).match(s, j)
            if m:
                break
        else:
            raise Bad("集合元素")
        j = m.end()
        if s.startswith(", ", j):
            j += 2
            continue
        if s.startswith("}", j):
            return j + 1
        raise Bad("集合分隔")


def _literal_at(s, i):
    """在 s[i] 处识别一个字面量（集合除外），返回 (种类, 结束位置)，或 None。"""
    for kind, pat in L.ELEMENT_PATTERNS:
        m = re.compile(pat).match(s, i)
        if m:
            return kind, m.end()
    return None


def _boundary(s, j):
    return j == len(s) or s[j] in " )"


def read_value(s, i):
    """在 s[i] 处读一个值，返回 (值结点, 结束位置)。"""
    if s.startswith("{", i):
        m = NAME_RE.match(s, i)
        if m:
            return {"name": m.group(1).split(".")}, m.end()
        j = _set_extent(s, i)
        r = L._set(s[i:j])
        if r is None:
            raise Bad("集合")
        return {"literal": "set", "value": r}, j
    m = TYPE_RE.match(s, i)
    if m and _boundary(s, m.end()):
        r = L.type_ref(m.group(0))
        if "error" in r or r["ok"]["kind"] == "dynamic":
            raise Bad("类型字面量")
        return {"type": r["ok"]}, m.end()
    found = _literal_at(s, i)
    if found:
        kind, j = found
        # 时间段、相对时间更长，先匹配；时点之后紧跟“ ~ ”的按时间段处理已在顺序中保证
        r = L.SINGLE[kind](s[i:j])
        if r is None or not _boundary(s, j):
            raise Bad("字面量")
        return {"literal": kind, "value": r}, j
    raise Bad("值")


def gen_literal(kind, v):
    if kind == "time_point":
        return v["date"] + (" " + v["time"] if "time" in v else "")
    if kind == "time_span":
        return gen_literal("time_point", v["start"]) + " ~ " + gen_literal("time_point", v["end"])
    if kind == "relative_time":
        return f'"{v["event"]}" {v["direction"]} {v["amount"]} {v["unit"]}'
    if kind == "number":
        return v["value"]
    if kind == "boolean":
        return "是" if v["value"] else "否"
    if kind == "text":
        return f'"{v["value"]}"'
    if kind == "set":
        return "{" + ", ".join(gen_literal(v["element_kind"], e) for e in v["elements"]) + "}"
    raise ValueError(kind)


def gen_value(v):
    if "name" in v:
        return "{" + ".".join(v["name"]) + "}"
    if "type" in v:
        t = v["type"]
        return t["name"] + (f"@{t['version']}" if "version" in t else "")
    return gen_literal(v["literal"], v["value"])


# ---------- 表达式 ----------

def tokenize(s):
    """切成词。返回 [(种类, 内容, 起, 止)]，并检查词与词之间的空格。"""
    toks, i = [], 0
    while i < len(s):
        c = s[i]
        if c == " ":
            raise Bad("空格")  # 正确的空格在下面按词间关系逐个消耗，这里遇到说明多了空格
        if c in "()":
            toks.append(("(" if c == "(" else ")", c, i, i + 1))
            i += 1
        else:
            for kw in KEYWORDS:
                if s.startswith(kw, i) and _boundary(s, i + len(kw)):
                    toks.append(("kw", kw, i, i + len(kw)))
                    i += len(kw)
                    break
            else:
                v, j = read_value(s, i)
                toks.append(("val", v, i, j))
                i = j
        # 词后面的空格：下一个是右括号或到结尾时不留，左括号之后不留，其余恰好一个
        if i < len(s):
            prev = toks[-1][0]
            if prev == "(":
                continue
            if s[i] == ")":
                continue
            if s[i] != " ":
                raise Bad("缺空格")
            i += 1
            if i == len(s) or s[i] in " )":
                raise Bad("空格")
    return toks


class Parser:
    def __init__(self, toks):
        self.t, self.i = toks, 0

    def peek(self, kind=None, val=None):
        if self.i >= len(self.t):
            return False
        k, v = self.t[self.i][0], self.t[self.i][1]
        return (kind is None or k == kind) and (val is None or v == val)

    def take(self):
        tok = self.t[self.i]
        self.i += 1
        return tok

    def parse(self):
        e = self.or_expr()
        if self.i != len(self.t):
            raise Bad("多余")
        return e

    def or_expr(self):
        items = [self.and_expr()]
        while self.peek("kw", "或"):
            self.take()
            items.append(self.and_expr())
        return items[0] if len(items) == 1 else {"or": items}

    def and_expr(self):
        items = [self.not_expr()]
        while self.peek("kw", "且"):
            self.take()
            items.append(self.not_expr())
        return items[0] if len(items) == 1 else {"and": items}

    def not_expr(self):
        if self.peek("kw", "非"):
            self.take()
            return {"not": self.not_expr()}
        if self.peek("("):
            self.take()
            e = self.or_expr()
            if not self.peek(")"):
                raise Bad("括号")
            self.take()
            return {"group": e}
        return self.condition()

    def condition(self):
        if not self.peek("val"):
            raise Bad("缺值")
        left = self.take()[1]
        if self.peek("kw") and self.t[self.i][1] in ("为空", "不为空"):
            op = self.take()[1]
            if "name" not in left:
                raise Bad("为空只用于名字")
            return {"op": op, "operand": left}
        if self.peek("kw") and self.t[self.i][1] in OPS:
            op = self.take()[1]
            if not self.peek("val"):
                raise Bad("缺右值")
            return {"op": op, "left": left, "right": self.take()[1]}
        raise Bad("缺运算")


def gen_expr(e):
    if "or" in e:
        return " 或 ".join(gen_expr(x) for x in e["or"])
    if "and" in e:
        return " 且 ".join(gen_expr(x) for x in e["and"])
    if "not" in e:
        return "非 " + gen_expr(e["not"])
    if "group" in e:
        return "(" + gen_expr(e["group"]) + ")"
    if "operand" in e:
        return gen_value(e["operand"]) + " " + e["op"]
    return gen_value(e["left"]) + " " + e["op"] + " " + gen_value(e["right"])


def expression(s):
    try:
        if not s:
            raise Bad("空")
        return {"ok": Parser(tokenize(s)).parse()}
    except Bad:
        return {"error": "EXPRESSION_INVALID"}


# ---------- 传参的值、简写 ----------

def arg_value(s):
    try:
        if not s or s != s.strip():
            raise Bad("空")
        v, j = read_value(s, 0)
        if j != len(s):
            raise Bad("多余")
        return {"ok": v}
    except Bad:
        return {"error": "ARG_VALUE_INVALID"}


def expand_shorthand(inp):
    field, text = inp["field"], inp["text"]
    if not re.fullmatch(IDENT, field):
        return {"error": "SHORTHAND_INVALID"}
    for op in OPS:
        if text.startswith(op + " "):
            v = arg_value(text[len(op) + 1:])
            if "ok" in v:
                return {"ok": {"text": "{" + field + "} " + text}}
            break
    return {"error": "SHORTHAND_INVALID"}


# ---------- 定义句 ----------

SPECIAL = set("{}[]|")


def _parts(s, allow_fragment):
    parts, buf, i = [], "", 0

    def flush():
        nonlocal buf
        if buf:
            parts.append({"text": buf})
            buf = ""

    while i < len(s):
        c = s[i]
        if c == "{":
            m = re.compile(rf"\{{({IDENT})\}}").match(s, i)
            if not m:
                raise Bad("槽位")
            flush()
            parts.append({"slot": m.group(1)})
            i = m.end()
        elif c == "[":
            if not allow_fragment:
                raise Bad("片段嵌套")
            j = s.find("]", i)
            if j < 0:
                raise Bad("缺右方括号")
            inner = s[i + 1:j]
            if inner.count("|") != 1:
                raise Bad("竖线")
            k = inner.index("|")
            if not (inner[k - 1:k] == " " and inner[k + 1:k + 2] == " "):
                raise Bad("竖线两边的空格")
            frag, empty = inner[:k - 1], inner[k + 2:]
            if frag != frag.strip() or empty != empty.strip():
                raise Bad("片段、为空时的写法首尾不留空白")  # v9.8 三、1 写法
            fparts = _parts(frag, False)
            if not any("slot" in p for p in fparts):
                raise Bad("片段没有槽位")
            if not empty or SPECIAL & set(empty):
                raise Bad("为空时的写法")
            flush()
            parts.append({"fragment": fparts, "empty": empty})
            i = j + 1
        elif c in SPECIAL:
            raise Bad("符号")
        else:
            buf += c
            i += 1
    flush()
    return parts


def gen_parts(parts):
    out = ""
    for p in parts:
        if "text" in p:
            out += p["text"]
        elif "slot" in p:
            out += "{" + p["slot"] + "}"
        else:
            out += "[" + gen_parts(p["fragment"]) + " | " + p["empty"] + "]"
    return out


def template(s):
    try:
        if not s or s != s.strip() or L.has_control(s):
            raise Bad("空、首尾空白或控制字符")  # v9.8 三、1 写法
        return {"ok": {"parts": _parts(s, True)}}
    except Bad:
        return {"error": "TEMPLATE_INVALID"}


def template_display(inp):
    r = template(inp["sentence"])
    if "error" in r:
        return r
    names = inp["names"]

    def show(parts):
        out = ""
        for p in parts:
            if "text" in p:
                out += p["text"]
            elif "slot" in p:
                if p["slot"] not in names:
                    raise KeyError(p["slot"])
                out += "{" + names[p["slot"]] + "}"
            else:
                out += "[" + show(p["fragment"]) + " | " + p["empty"] + "]"
        return out

    try:
        return {"ok": {"text": show(r["ok"]["parts"])}}
    except KeyError:
        return {"error": "SLOT_UNKNOWN"}


CAPABILITIES = {
    "syntax.expression": expression,
    "syntax.template": template,
    "syntax.template_display": template_display,
    "syntax.arg_value": arg_value,
    "syntax.expand_shorthand": expand_shorthand,
}

GENERATORS = {
    "syntax.expression": gen_expr,
    "syntax.template": lambda r: gen_parts(r["parts"]),
    "syntax.arg_value": gen_value,
}


def run(capability, inp):
    return CAPABILITIES[capability](inp)
