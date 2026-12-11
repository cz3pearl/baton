#!/usr/bin/env python3
"""定义模型与交换格式的参考实现（设计阶段的核对工具，不是产品代码）。

按 docs/design/exchange-format.md 读入一个包（只做格式层面的检查，不做静态语义检查），
再按规范写法写出；以及按全名在已读入的包中查找类型。结果的结构见 docs/tests/README.md。
"""
import json
import os
import re
import sys

import reference_lex as L

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "design", "types", "tools"))
import convert  # noqa: E402  规范写法的键顺序

CURRENT_VERSION = (9, 15)  # 当前的语言版本：读入接受同一主版本、不高于当前的版本；写出沿用包里的版本
QUANTITY = {"必填", "可选", "列表"}
SCOPE = {"本身", "每项", "整体"}
FORM = {"自然语言", "表达式"}
SAMPLES_DIR = None  # 由调用方设置：docs/design/types

# 检查的顺序（README 三、3），每个对象按四步，一处毛病只报最先查到的那一步：
#   1. 结构 FORMAT_STRUCTURE_INVALID：对象为空；值为 null、空数组、空对象；该是对象或数组的键不是
#   2. 键   FORMAT_KEY_UNKNOWN，再 FORMAT_KEY_MISSING：不论别的键取什么值，都不该有、都必须有的键
#   3. 决定条件键的键的取值（外层 format、language_version、package；字段 quantity），
#      通过后查条件键该不该有（design、value_types；list_spec；type 与 ref_target 恰好一个）→ 结构
#   4. 本对象其余的值（FORMAT_VALUE_INVALID），再按规范写法的键序、数组的先后逐个进入下层对象
#   同一个包里全名重复，在全部条目都检查完之后最后查。
#   原文不是合法的 JSON、同一对象里键重复，在读入时就报结构错误。


class Bad(Exception):
    def __init__(self, code):
        self.code = code


def need(cond, code):
    if not cond:
        raise Bad(code)


def obj(d, required, optional, conditional=(), containers=None):
    """第 1 步（结构）和第 2 步（无条件键）。containers：该是对象或数组的键 → dict 或 list。"""
    need(isinstance(d, dict) and d, "FORMAT_STRUCTURE_INVALID")
    for v in d.values():
        need(v is not None and v != [] and v != {}, "FORMAT_STRUCTURE_INVALID")  # 没有值就不写
    for k, kind in (containers or {}).items():
        if k in d:
            need(isinstance(d[k], kind), "FORMAT_STRUCTURE_INVALID")
    for k in d:
        need(k in required or k in optional or k in conditional, "FORMAT_KEY_UNKNOWN")
    for k in required:
        need(k in d, "FORMAT_KEY_MISSING")


def arr(v):
    need(isinstance(v, list), "FORMAT_STRUCTURE_INVALID")
    return v


def text_ok(v, quotes=False):
    """文本（v9.8 一、5）：至少一个非空白字符，不含控制字符；除语言原文外不含英文双引号。"""
    need(isinstance(v, str), "FORMAT_VALUE_INVALID")
    need(v.strip() != "" and not L.has_control(v), "FORMAT_VALUE_INVALID")
    need(quotes or '"' not in v, "FORMAT_VALUE_INVALID")


def one_of(v, allowed):
    """取值在规定范围内；不是字符串（如写成数组、对象）也是取值不对。"""
    need(isinstance(v, str) and v in allowed, "FORMAT_VALUE_INVALID")


def ident_ok(v):
    need(isinstance(v, str) and "ok" in L.identifier(v), "FORMAT_VALUE_INVALID")


def type_name(v):
    r = L.type_ref(v) if isinstance(v, str) else {"error": 1}
    need("ok" in r, "FORMAT_VALUE_INVALID")
    return r["ok"]


def check_check(c, builtin, type_level, quantity=None):
    obj(c, ["scope", "form", "content"], [])
    one_of(c["scope"], SCOPE)
    one_of(c["form"], FORM | ({"内置"} if builtin else set()))
    if type_level:
        need(c["scope"] == "本身", "FORMAT_VALUE_INVALID")
    else:  # 非列表字段为本身，列表字段为每项或整体（附录 A def/core/field）
        need((c["scope"] == "本身") == (quantity != "列表"), "FORMAT_VALUE_INVALID")
    if c["form"] == "内置":
        ident_ok(c["content"])  # 内置校验的原文是校验的代码名，写法同标识符
    else:
        text_ok(c["content"], quotes=True)


def check_type_entry(t, builtin):
    obj(t, ["identifier", "name", "sentence", "fields"], ["description", "params", "type_checks"],
        containers={"params": list, "fields": list, "type_checks": list})
    k = type_name(t["identifier"])
    need(k["kind"] == ("builtin" if builtin else "static") and "version" not in k, "FORMAT_VALUE_INVALID")
    text_ok(t["name"])
    text_ok(t["sentence"], quotes=True)
    if "description" in t:
        text_ok(t["description"])
    for p in arr(t.get("params", [])):
        obj(p, ["identifier", "name", "quantity", "type"], [])
        ident_ok(p["identifier"])
        text_ok(p["name"])
        one_of(p["quantity"], QUANTITY)
        need(type_name(p["type"])["kind"] != "dynamic", "FORMAT_VALUE_INVALID")
    for f in arr(t["fields"]):
        obj(f, ["identifier", "name", "quantity"], ["arguments", "description", "field_checks"],
            ["list_spec", "type", "ref_target"],
            containers={"list_spec": dict, "arguments": list, "field_checks": list})
        # 第 3 步：quantity 决定 list_spec 该不该有；type 与 ref_target 恰好写一个
        one_of(f["quantity"], QUANTITY)
        need((f["quantity"] == "列表") == ("list_spec" in f), "FORMAT_STRUCTURE_INVALID")
        need(("type" in f) != ("ref_target" in f), "FORMAT_STRUCTURE_INVALID")
        # 第 4 步：先查字段自身的值，再按规范写法的键序进入下层对象（list_spec、arguments、field_checks）
        ident_ok(f["identifier"])
        text_ok(f["name"])
        if "type" in f:
            type_name(f["type"])
        else:
            rt = f["ref_target"]
            need(isinstance(rt, str) and re.fullmatch(rf"\$?{L.IDENT}", rt), "FORMAT_VALUE_INVALID")
        if "description" in f:
            text_ok(f["description"])
        if "list_spec" in f:
            ls = f["list_spec"]
            obj(ls, ["min_items"], ["max_items"])
            for v in ls.values():
                need(isinstance(v, int) and not isinstance(v, bool) and 0 <= v <= L.MAX_INT, "FORMAT_VALUE_INVALID")
        for a in arr(f.get("arguments", [])):
            obj(a, ["param", "value"], [])
            ident_ok(a["param"])
            text_ok(a["value"], quotes=True)
        for c in arr(f.get("field_checks", [])):
            check_check(c, builtin, False, f["quantity"])
    for c in arr(t.get("type_checks", [])):
        check_check(c, builtin, True)


def read(pkg):
    """校验一个包；不合格时抛出 Bad(错误码)。"""
    obj(pkg, ["format", "language_version", "package", "types"], [], ["design", "value_types"],
        containers={"design": dict, "value_types": list, "types": list})
    need(pkg["format"] == "baton-types/2", "FORMAT_UNSUPPORTED")
    lv = pkg["language_version"]
    need(isinstance(lv, str) and re.fullmatch(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", lv), "FORMAT_VALUE_INVALID")
    major, minor = (int(x) for x in lv.split("."))
    need(major <= L.MAX_INT and minor <= L.MAX_INT, "FORMAT_VALUE_INVALID")
    need(major == CURRENT_VERSION[0] and minor <= CURRENT_VERSION[1], "FORMAT_UNSUPPORTED")
    one_of(pkg["package"], {"设计", "内置"})
    builtin = pkg["package"] == "内置"
    # design 只在设计包里、value_types 只在内置包里：取决于 package 的条件键
    need(("design" in pkg) != builtin and ("value_types" in pkg) == builtin, "FORMAT_STRUCTURE_INVALID")
    names = []
    if builtin:
        for v in arr(pkg["value_types"]):
            obj(v, ["identifier", "name"], ["description"])
            need(type_name(v["identifier"])["kind"] == "builtin", "FORMAT_VALUE_INVALID")
            text_ok(v["name"])
            if "description" in v:
                text_ok(v["description"])
            names.append(v["identifier"])
    else:
        obj(pkg["design"], ["name"], ["description"])
        text_ok(pkg["design"]["name"])
        if "description" in pkg["design"]:
            text_ok(pkg["design"]["description"])
    for t in arr(pkg["types"]):
        check_type_entry(t, builtin)
        names.append(t["identifier"])
    need(len(names) == len(set(names)), "FORMAT_VALUE_INVALID")  # 同一个包里全名不重复
    return pkg


def _no_dup(pairs):
    keys = [k for k, _ in pairs]
    need(len(keys) == len(set(keys)), "FORMAT_STRUCTURE_INVALID")
    return dict(pairs)


class _NegZero:
    pass


def _parse_int(s):
    return _NegZero() if s == "-0" else int(s)


def _no_constant(name):
    raise Bad("FORMAT_STRUCTURE_INVALID")  # NaN、Infinity 不是 JSON


def parse(text):
    try:
        return json.loads(text, object_pairs_hook=_no_dup, parse_constant=_no_constant, parse_int=_parse_int)
    except json.JSONDecodeError:
        raise Bad("FORMAT_STRUCTURE_INVALID")


def write(pkg):
    out = {}
    for k in ("format", "language_version", "package", "design", "value_types", "types"):
        if k in pkg:
            out[k] = pkg[k]
    if "design" in out:
        out["design"] = convert.ordered(dict(out["design"]), ["name", "description"])
    if "value_types" in out:
        out["value_types"] = [convert.ordered(dict(v), convert.VALUE_TYPE_KEYS) for v in out["value_types"]]
    out["types"] = [convert.canon_type(dict(t)) for t in out["types"]]
    return json.dumps(out, ensure_ascii=False, indent=2) + "\n"


def input_text(inp):
    """用例输入对应的原文：样例文件的内容、直接给出的原文，或把用例中的包按给定的键顺序打印。"""
    if "text" in inp:
        return inp["text"]
    if "sample" in inp:
        with open(os.path.join(SAMPLES_DIR, inp["sample"]), encoding="utf-8") as fh:
            return fh.read()
    return json.dumps(inp["package"], ensure_ascii=False, indent=2) + "\n"


def roundtrip(inp):
    """读入再写出。ok 的结果是写出的文本，由核对工具按 text_of 比较。"""
    try:
        pkg = parse(input_text(inp))
        read(pkg)
    except Bad as b:
        return {"error": b.code}
    return {"ok": {"text": write(pkg)}}


def catalog_lookup(inp):
    catalog = {}
    for name in inp["load"]:
        pkg = json.loads(input_text({"sample": name}))
        read(pkg)
        status = "内置" if pkg["package"] == "内置" else "草稿"
        for v in pkg.get("value_types", []):
            catalog[v["identifier"]] = status
        for t in pkg["types"]:
            catalog[t["identifier"]] = status
    r = L.type_ref(inp["name"])
    if "error" in r or r["ok"]["kind"] == "dynamic":
        return {"error": "TYPE_INVALID"}
    t = r["ok"]
    if "version" in t or t["name"] not in catalog:
        return {"error": "TYPE_NOT_FOUND"}  # 内存目录里只有内置类型和草稿，没有已定稿的版本
    return {"ok": {"status": catalog[t["name"]]}}


CAPABILITIES = {"model.roundtrip": roundtrip, "model.catalog_lookup": catalog_lookup}


def run(capability, inp):
    return CAPABILITIES[capability](inp)
