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

CURRENT_VERSION = (9, 7)  # 当前的语言版本：读入接受同一主版本、不高于当前的版本；写出沿用包里的版本
QUANTITY = {"必填", "可选", "列表"}
SCOPE = {"本身", "每项", "整体"}
FORM = {"自然语言", "表达式"}
SAMPLES_DIR = None  # 由调用方设置：docs/design/types


class Bad(Exception):
    def __init__(self, code):
        self.code = code


def need(cond, code):
    if not cond:
        raise Bad(code)


def keys_ok(d, required, optional):
    need(isinstance(d, dict), "FORMAT_STRUCTURE_INVALID")
    for k in required:
        need(k in d, "FORMAT_KEY_MISSING")
    for k in d:
        need(k in required or k in optional, "FORMAT_KEY_UNKNOWN")
    for k, v in d.items():
        need(v is not None and v != [] and v != {}, "FORMAT_STRUCTURE_INVALID")  # 没有值就不写


def text_ok(v):
    need(isinstance(v, str), "FORMAT_VALUE_INVALID")
    need(v != "", "FORMAT_VALUE_INVALID")


def ident_ok(v):
    text_ok(v)
    need("ok" in L.identifier(v), "FORMAT_VALUE_INVALID")


def list_ok(v):
    need(isinstance(v, list), "FORMAT_STRUCTURE_INVALID")


def check_check(c, builtin, type_level):
    keys_ok(c, ["scope", "form", "content"], [])
    need(c["scope"] in SCOPE, "FORMAT_VALUE_INVALID")
    need(c["form"] in FORM or (builtin and c["form"] == "内置"), "FORMAT_VALUE_INVALID")
    if type_level:
        need(c["scope"] == "本身", "FORMAT_VALUE_INVALID")
    text_ok(c["content"])


def check_type_entry(t, builtin):
    keys_ok(t, ["identifier", "name", "sentence", "fields"], ["description", "params", "type_checks"])
    r = L.type_ref(t["identifier"]) if isinstance(t["identifier"], str) else {"error": 1}
    need("ok" in r, "FORMAT_VALUE_INVALID")
    k = r["ok"]
    need(k["kind"] == ("builtin" if builtin else "static") and "version" not in k, "FORMAT_VALUE_INVALID")
    text_ok(t["name"])
    text_ok(t["sentence"])
    if "description" in t:
        text_ok(t["description"])
    for p in t.get("params", []) if list_ok(t.get("params", [])) is None else []:
        keys_ok(p, ["identifier", "name", "quantity", "type"], [])
        ident_ok(p["identifier"])
        text_ok(p["name"])
        need(p["quantity"] in QUANTITY, "FORMAT_VALUE_INVALID")
        tr = L.type_ref(p["type"]) if isinstance(p["type"], str) else {"error": 1}
        need("ok" in tr and tr["ok"]["kind"] != "dynamic", "FORMAT_VALUE_INVALID")
    list_ok(t["fields"])
    for f in t["fields"]:
        keys_ok(f, ["identifier", "name", "quantity"],
                ["list_spec", "type", "ref_target", "arguments", "description", "field_checks"])
        ident_ok(f["identifier"])
        text_ok(f["name"])
        need(f["quantity"] in QUANTITY, "FORMAT_VALUE_INVALID")
        need((f["quantity"] == "列表") == ("list_spec" in f), "FORMAT_STRUCTURE_INVALID")
        if "list_spec" in f:
            ls = f["list_spec"]
            keys_ok(ls, ["min_items"], ["max_items"])
            for k2 in ls:
                need(isinstance(ls[k2], int) and not isinstance(ls[k2], bool) and ls[k2] >= 0,
                     "FORMAT_VALUE_INVALID")
        need(("type" in f) != ("ref_target" in f), "FORMAT_STRUCTURE_INVALID")
        if "type" in f:
            tr = L.type_ref(f["type"]) if isinstance(f["type"], str) else {"error": 1}
            need("ok" in tr, "FORMAT_VALUE_INVALID")
        else:
            rt = f["ref_target"]
            need(isinstance(rt, str) and re.fullmatch(rf"\$?{L.IDENT}", rt), "FORMAT_VALUE_INVALID")
        for a in f.get("arguments", []) if list_ok(f.get("arguments", [])) is None else []:
            keys_ok(a, ["param", "value"], [])
            ident_ok(a["param"])
            text_ok(a["value"])
        if "description" in f:
            text_ok(f["description"])
        for c in f.get("field_checks", []) if list_ok(f.get("field_checks", [])) is None else []:
            check_check(c, builtin, False)
    for c in t.get("type_checks", []) if list_ok(t.get("type_checks", [])) is None else []:
        check_check(c, builtin, True)


def read(pkg):
    """校验一个包；不合格时抛出 Bad(错误码)。"""
    need(isinstance(pkg, dict), "FORMAT_STRUCTURE_INVALID")
    need(pkg.get("format") == "baton-types/2", "FORMAT_UNSUPPORTED")
    lv = pkg.get("language_version")
    need(isinstance(lv, str) and re.fullmatch(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", lv), "FORMAT_VALUE_INVALID")
    major, minor = (int(x) for x in lv.split("."))
    need(major == CURRENT_VERSION[0] and minor <= CURRENT_VERSION[1], "FORMAT_UNSUPPORTED")
    need(pkg.get("package") in ("设计", "内置"), "FORMAT_VALUE_INVALID")
    builtin = pkg["package"] == "内置"
    if builtin:
        keys_ok(pkg, ["format", "language_version", "package", "value_types", "types"], [])
        list_ok(pkg["value_types"])
        for v in pkg["value_types"]:
            keys_ok(v, ["identifier", "name"], ["description"])
            r = L.type_ref(v["identifier"]) if isinstance(v["identifier"], str) else {"error": 1}
            need("ok" in r and r["ok"]["kind"] == "builtin", "FORMAT_VALUE_INVALID")
            text_ok(v["name"])
    else:
        keys_ok(pkg, ["format", "language_version", "package", "design", "types"], [])
        keys_ok(pkg["design"], ["name"], ["description"])
        text_ok(pkg["design"]["name"])
    list_ok(pkg["types"])
    for t in pkg["types"]:
        check_type_entry(t, builtin)
    return pkg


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
    """用例输入对应的原文：样例文件的内容，或把用例中的包按给定的键顺序打印。"""
    if "sample" in inp:
        with open(os.path.join(SAMPLES_DIR, inp["sample"]), encoding="utf-8") as fh:
            return fh.read()
    return json.dumps(inp["package"], ensure_ascii=False, indent=2) + "\n"


def roundtrip(inp):
    """读入再写出。ok 的结果是写出的文本，由核对工具按 text_of 比较。"""
    try:
        pkg = json.loads(input_text(inp))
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
