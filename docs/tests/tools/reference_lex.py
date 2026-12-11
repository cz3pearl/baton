#!/usr/bin/env python3
"""词法层的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》第一部分实现名字、位置、字面量的解析，用来交叉核对用例的期望：
用例的期望是对照规范手写的，参考实现是另外写的；两者不一致，说明其中之一有错。

每个能力返回 {"ok": 结果} 或 {"error": 错误码}，结果的结构见 docs/tests/README.md。
"""
import re
import unicodedata

IDENT = r"[a-z][a-z0-9_]*"
INST_ID = r"[a-z][a-z0-9]*"
POS_INT = r"[1-9][0-9]*"
MAX_INT = 2147483647


def _pos_int(s):
    if not re.fullmatch(POS_INT, s):
        return None
    v = int(s)
    return v if v <= MAX_INT else None


def has_control(s):
    """含控制字符（Unicode 类别 Cc，以及行分隔符、段分隔符）。v9.8 一、5"""
    return any(unicodedata.category(c) == "Cc" or c in "\u2028\u2029" for c in s)


def ok(v):
    return {"ok": v}


def err(code):
    return {"error": code}


# ---------- 名字 ----------

def identifier(s):
    return ok({"identifier": s}) if re.fullmatch(IDENT, s) else err("IDENTIFIER_INVALID")


def _def_name(s, allow_version):
    """def/… 类型名 → 结果字典，或 None。"""
    m = re.fullmatch(rf"def((?:/{IDENT})+?)(?:@({POS_INT}))?", s)
    if not m:
        return None
    segs = m.group(1).split("/")[1:]
    if len(segs) < 2:
        return None  # 至少一级命名空间
    name = "def/" + "/".join(segs)
    version = m.group(2)
    if segs[0] == "core":
        if version is not None or len(segs) != 2:
            return None  # 内置类型没有版本；全名是 def/core/ 加一段标识符（v9.8 一、2）
        return {"kind": "builtin", "name": name}
    if version is not None and not allow_version:
        return None
    r = {"kind": "static", "name": name}
    if version is not None:
        v = _pos_int(version)
        if v is None:
            return None
        r["version"] = v
    return r


def type_ref(s):
    """类型位置上的写法：内置类型、静态类型名（带或不带版本）、{字段路径}。"""
    m = re.fullmatch(rf"\{{({IDENT}(?:\.{IDENT})*)\}}", s)
    if m:
        return ok({"kind": "dynamic", "path": m.group(1).split(".")})
    r = _def_name(s, True)
    return ok(r) if r else err("TYPE_INVALID")


def _segments(rest):
    """/段/段… → [{"field", "id"?}]，或 None。"""
    if rest == "":
        return []
    if not rest.startswith("/"):
        return None
    out = []
    for seg in rest[1:].split("/"):
        m = re.fullmatch(rf"({IDENT})(?:\[({INST_ID})\])?", seg)
        if not m:
            return None
        d = {"field": m.group(1)}
        if m.group(2):
            d["id"] = m.group(2)
        out.append(d)
    return out


def _inst_like(s, root):
    m = re.fullmatch(rf"{root}/({IDENT})\[({INST_ID})\](.*)", s)
    if not m:
        return None
    path = _segments(m.group(3))
    if path is None:
        return None
    if any("id" not in seg for seg in path[:-1]):
        return None  # 路径经过的实例、列表项都要写出标识
    return {"stage": m.group(1), "root": m.group(2), "path": path}


def instance_position(s):
    r = _inst_like(s, "inst")
    return ok(r) if r else err("INSTANCE_POSITION_INVALID")


def def_position(s):
    if s.count("#") > 1:
        return err("DEF_POSITION_INVALID")
    type_part, _, member = s.partition("#")
    has_member = "#" in s
    if type_part.startswith("dyn/"):
        r = _inst_like(type_part, "dyn")
        # 动态类型的身份是定义字段的位置：至少到一个字段，末段是字段，不带标识
        if not r or not r["path"] or "id" in r["path"][-1]:
            return err("DEF_POSITION_INVALID")
        t = dict(kind="dynamic", **r)
    else:
        t = _def_name(type_part, True)
        if t is None:
            return err("DEF_POSITION_INVALID")
    out = {"type": t}
    if has_member:
        if re.fullmatch(rf"\${IDENT}", member):
            out["member"] = {"param": member[1:]}
        elif re.fullmatch(rf"类型校验({POS_INT})", member):
            n = _pos_int(member[4:])
            if n is None:
                return err("DEF_POSITION_INVALID")
            out["member"] = {"type_check": n}
        elif member == "定义句":
            out["member"] = {"sentence": True}
        elif re.fullmatch(rf"{IDENT}/传参\${IDENT}", member):
            f, _, p = member.partition("/传参$")
            out["member"] = {"field": f, "argument": p}
        elif re.fullmatch(rf"{IDENT}/字段校验{POS_INT}", member):
            f, _, n = member.partition("/字段校验")
            nv = _pos_int(n)
            if nv is None:
                return err("DEF_POSITION_INVALID")
            out["member"] = {"field": f, "field_check": nv}
        elif re.fullmatch(IDENT, member):
            out["member"] = {"field": member}
        else:
            return err("DEF_POSITION_INVALID")
    return ok(out)


def material_position(s):
    m = re.fullmatch(rf"src/d({POS_INT})(?:/({POS_INT})~({POS_INT}))?", s)
    if not m:
        return err("MATERIAL_POSITION_INVALID")
    doc = _pos_int(m.group(1))
    if doc is None:
        return err("MATERIAL_POSITION_INVALID")
    r = {"doc": doc}
    if m.group(2):
        a, b = _pos_int(m.group(2)), _pos_int(m.group(3))
        if a is None or b is None or a > b:
            return err("MATERIAL_POSITION_INVALID")
        r.update(start=a, end=b)
    return ok(r)


# ---------- 字面量 ----------

TP_RE = r"([0-9]{4})-([0-9]{2})-([0-9]{2})(?: ([0-9]{2}):([0-9]{2}))?"
TEXT_RE = r'"([^"]*)"'
REL_RE = r'"([^"]*)" (前|后) ([1-9][0-9]*) (天|周|月)'
NUM_RE = r"-?(?:0|[1-9][0-9]*)(?:\.[0-9]*[1-9])?"


def _leap(y):
    return y % 4 == 0 and (y % 100 != 0 or y % 400 == 0)


def _time_point(s):
    m = re.fullmatch(TP_RE, s)
    if not m:
        return None
    y, mo, d = int(m.group(1)), int(m.group(2)), int(m.group(3))
    if not 1 <= mo <= 12:
        return None
    days = [31, 29 if _leap(y) else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31][mo - 1]
    if not 1 <= d <= days or y < 1:
        return None
    r = {"date": s[:10]}
    if m.group(4) is not None:
        h, mi = int(m.group(4)), int(m.group(5))
        if h > 23 or mi > 59 or (h == 0 and mi == 0):
            return None  # 00:00 不写
        r["time"] = s[11:]
    return r


def _instant(tp, end):
    """比较用的时刻：只写日期的，起按当天 00:00，止按当天全天（次日 00:00 之前）。"""
    if "time" in tp:
        return (tp["date"], tp["time"])
    return (tp["date"], "24:00" if end else "00:00")


def _time_span(s):
    parts = s.split(" ~ ")
    if len(parts) != 2:
        return None
    a, b = _time_point(parts[0]), _time_point(parts[1])
    if not a or not b or _instant(a, False) > _instant(b, True):
        return None
    if b.get("time") == "23:59":
        return None  # 止为 23:59 与只写日期包含的时刻相同，只写日期（v9.8 一、5）
    return {"start": a, "end": b}


def _text(s):
    m = re.fullmatch(TEXT_RE, s)
    if not m or not m.group(1).strip() or has_control(m.group(1)):
        return None
    return {"value": m.group(1)}


def _relative(s):
    m = re.fullmatch(REL_RE, s)
    if not m or not m.group(1).strip() or has_control(m.group(1)):
        return None
    amt = _pos_int(m.group(3))
    if amt is None:
        return None
    return {"event": m.group(1), "direction": m.group(2), "amount": amt, "unit": m.group(4)}


def _number(s):
    if not re.fullmatch(NUM_RE, s) or s == "-0":
        return None
    return {"value": s}


def _boolean(s):
    return {"value": s == "是"} if s in ("是", "否") else None


SINGLE = {
    "time_point": _time_point,
    "time_span": _time_span,
    "relative_time": _relative,
    "number": _number,
    "boolean": _boolean,
    "text": _text,
}

# 集合元素的扫描顺序：长的写法在前（相对时间以文本开头，时间段以时点开头）
ELEMENT_PATTERNS = [
    ("relative_time", REL_RE),
    ("text", TEXT_RE),
    ("time_span", rf"{TP_RE} ~ {TP_RE}"),
    ("time_point", TP_RE),
    ("number", NUM_RE),
    ("boolean", r"是|否"),
]


def _set(s):
    if not (s.startswith("{") and s.endswith("}")) or len(s) < 3:
        return None
    body, i, elems, kind = s[1:-1], 0, [], None
    while True:
        for k, pat in ELEMENT_PATTERNS:
            m = re.compile(pat).match(body, i)
            if m and (m.end() == len(body) or body.startswith(", ", m.end())):
                break
        else:
            return None
        v = SINGLE[k](m.group(0))
        if v is None:
            return None
        if kind is None:
            kind = k
        elif k != kind:
            return None  # 元素类型不同
        if v in elems:
            return None  # 元素重复
        elems.append(v)
        i = m.end()
        if i == len(body):
            break
        i += 2
    return {"element_kind": kind, "elements": elems}


CODES = {"time_point": "TIME_POINT_INVALID", "time_span": "TIME_SPAN_INVALID",
         "relative_time": "RELATIVE_TIME_INVALID", "number": "NUMBER_INVALID", "boolean": "BOOLEAN_INVALID",
         "text": "TEXT_INVALID", "set": "SET_INVALID"}


def literal(inp):
    kind, text = inp["kind"], inp["text"]
    fn = _set if kind == "set" else SINGLE[kind]
    r = fn(text)
    return ok(r) if r is not None else err(CODES[kind])


CAPABILITIES = {
    "lex.identifier": identifier,
    "lex.type": type_ref,
    "lex.def_position": def_position,
    "lex.instance_position": instance_position,
    "lex.material_position": material_position,
    "lex.literal": literal,
}


def run(capability, inp):
    return CAPABILITIES[capability](inp)
