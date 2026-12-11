#!/usr/bin/env python3
"""自检 baton-types/2 JSON：格式、可机械检查的静态规则、与 md 原文的数量一致。

用法：python3 selfcheck.py <builtin.json> <设计包.json>... --md <样例集.md>
输出：每条问题一行（规则 位置 说明）；没有问题时输出“全部通过”。
"""
import json
import os
import re
import sys
from collections import OrderedDict

sys.dont_write_bytecode = True  # 不在仓库里留下 __pycache__
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import convert  # noqa: E402  复用规范序列化，核对文件是否为规范写法

IDENT = re.compile(r"[a-z][a-z0-9_]*")
VALUE_BUILTINS = {"def/core/" + n for n in
                  ("text", "time_point", "time_span", "relative_time", "number", "boolean", "type_ref")}
DEF_TYPES = {"def/core/value_type_def", "def/core/composite_type_def"}
QUANTITIES = {"必填", "可选", "列表"}
SCOPES = {"本身", "每项", "整体"}
BUILTIN_ONLY = {"def/core/type_ref", "def/core/field", "def/core/list_spec", "def/core/param", "def/core/argument",
                "def/core/check"}  # 只用在内置定义格式里（v9.9 S19）

problems = []


def report(rule, where, msg):
    problems.append(f"{rule}\t{where}\t{msg}")


# ---------- 读入 ----------

def load(path):
    with open(path, encoding="utf-8") as fh:
        raw = fh.read()
    data = json.loads(raw, object_pairs_hook=OrderedDict)
    return raw, data


# ---------- 一、格式 ----------

ENVELOPE = {"内置": ["format", "language_version", "package", "value_types", "types"],
            "设计": ["format", "language_version", "package", "design", "types"]}


def check_format(path, raw, pkg):
    where = path.rsplit("/", 1)[-1]
    kind = pkg.get("package")
    if kind not in ENVELOPE:
        report("格式", where, f"package 取值不对：{kind}")
        return
    if list(pkg.keys()) != ENVELOPE[kind]:
        report("格式", where, f"外层的键或顺序不对：{list(pkg.keys())}")
    if pkg.get("format") != "baton-types/2":
        report("格式", where, "format 必须是 baton-types/2")
    if pkg.get("language_version") != convert.LANG_VERSION:
        report("格式", where, "language_version 不对")
    if kind == "设计" and list(pkg["design"].keys()) not in (["name"], ["name", "description"]):
        report("格式", where, "design 只能有 name、description")
    # 规范写法：按规范顺序重新序列化，必须与文件逐字节相同
    canon = OrderedDict(pkg)
    if kind == "内置":
        canon["value_types"] = [convert.ordered(dict(v), convert.VALUE_TYPE_KEYS) for v in pkg["value_types"]]
    canon["types"] = [convert.canon_type(dict(t)) for t in pkg["types"]]
    if json.dumps(canon, ensure_ascii=False, indent=2) + "\n" != raw:
        report("格式", where, "不是规范写法（键的顺序、空值、缩进或结尾换行）")
    for t in pkg["types"]:
        tw = f"{where}:{t.get('identifier')}"
        for k in ("identifier", "name", "sentence", "fields"):
            if k not in t:
                report("格式", tw, f"缺少 {k}")
        for f in t.get("fields", []):
            fw = f"{tw}#{f.get('identifier')}"
            for k in ("identifier", "name", "quantity"):
                if k not in f:
                    report("格式", fw, f"缺少 {k}")
            if f.get("quantity") not in QUANTITIES:
                report("格式", fw, f"数量取值不对：{f.get('quantity')}")
            if (f.get("quantity") == "列表") != ("list_spec" in f):
                report("S6", fw, "列表字段才有、也必须有列表规格")
            ls = f.get("list_spec")
            if ls is not None:
                if (not isinstance(ls.get("min_items"), int) or isinstance(ls.get("min_items"), bool)
                        or not (0 <= ls["min_items"] <= 2147483647)):
                    report("S6", fw, "必须写至少几项（非负整数，不超过 2147483647）")
                elif "max_items" in ls and (
                    not isinstance(ls["max_items"], int) or isinstance(ls["max_items"], bool)
                    or ls["max_items"] < ls["min_items"] or ls["max_items"] < 1 or ls["max_items"] > 2147483647
                ):
                    report("S6", fw, "最多几项不能小于至少几项，并且至少为 1")
            if ("type" in f) == ("ref_target" in f):
                report("格式", fw, "type 和 ref_target 必须恰好写一个")
            for c in f.get("field_checks", []):
                check_check(fw, c, kind, f.get("quantity") == "列表")
            for a in f.get("arguments", []):
                if not IDENT.fullmatch(a.get("param", "")):
                    report("格式", fw, f"传参的 param 要写参数标识符、不带 $：{a.get('param')}")
        for p in t.get("params", []):
            if p.get("quantity") not in QUANTITIES:
                report("格式", f"{tw}#${p.get('identifier')}", "数量取值不对")
        for c in t.get("type_checks", []):
            check_check(f"{tw}#类型校验", c, kind, None)


def check_check(where, c, kind, is_list):
    forms = {"自然语言", "表达式"} | ({"内置"} if kind == "内置" else set())
    if c.get("scope") not in SCOPES:
        report("格式", where, f"作用对象取值不对：{c.get('scope')}")
    if c.get("form") not in forms:
        report("S18" if c.get("form") == "内置" else "格式", where, f"写法取值不对：{c.get('form')}")
    if is_list is None and c.get("scope") != "本身":
        report("格式", where, "类型校验的作用对象一律为“本身”")
    if is_list is True and c.get("scope") == "本身":
        report("格式", where, "列表字段的校验要写明每项或整体")
    if is_list is False and c.get("scope") != "本身":
        report("格式", where, "非列表字段的校验作用对象为“本身”")
    if c.get("form") == "内置" and not IDENT.fullmatch(c.get("content", "")):
        report("格式", where, "内置校验的内容要写代码名")
    if c.get("form") == "表达式" and not re.search(r"属于|等于|不低于|不高于|为空", c.get("content", "")):
        report("格式", where, "表达式里没有运算")


# ---------- 二、静态规则 ----------

class Library:
    def __init__(self, builtin_pkg):
        self.types = {t["identifier"]: t for t in builtin_pkg["types"]}
        self.values = {v["identifier"] for v in builtin_pkg["value_types"]}

    def add_design(self, pkg):
        self.design = {t["identifier"]: t for t in pkg["types"]}

    def composite(self, name):
        return self.design.get(name) if hasattr(self, "design") and name in self.design else self.types.get(name)


def fields_of(t):
    return OrderedDict((f["identifier"], f) for f in t["fields"])


def params_of(t):
    return OrderedDict((p["identifier"], p) for p in t.get("params", []))


def field_kind(lib, f):
    """返回 (种类, 详情)：value 值类型 / vtdef、ctdef 定义字段 / static 复合 / dyn 动态 / ref 引用。"""
    if "ref_target" in f:
        return "ref", f["ref_target"]
    ty = f["type"]
    if ty.startswith("{"):
        return "dyn", ty
    if ty == "def/core/value_type_def":
        return "vtdef", ty
    if ty == "def/core/composite_type_def":
        return "ctdef", ty
    if ty in lib.values:
        return "value", ty
    return "static", ty


def resolve_path(lib, t, segs, visible, where, rule, item_field=None):
    """沿路径取值。visible：第一段可以用的字段标识符集合。返回终点字段，或 None。
    item_field：“每项”校验所在的字段；路径从它开始时，第一段指当前这一项（v9.7 S11），不算穿过列表。"""
    flds = fields_of(t)
    head = segs[0]
    if head not in visible or head not in flds:
        report(rule, where, f"名字不可见或不存在：{head}")
        return None
    cur = flds[head]
    for i, seg in enumerate(segs[1:]):
        if rule == "S16" and cur["quantity"] == "可选":
            report(rule, where, f"路径经过了可选字段：{'.'.join(segs)}")  # v9.10 S16
            return None
        if cur["quantity"] == "列表" and not (i == 0 and head == item_field):
            report(rule, where, f"路径穿过了列表：{'.'.join(segs)}")
            return None
        kind, ty = field_kind(lib, cur)
        if kind in ("value", "dyn", "ref"):
            report(rule, where, f"路径不能深入 {kind}：{'.'.join(segs)}")
            return None
        sub = lib.composite(ty)
        if sub is None:
            report(rule, where, f"找不到类型 {ty}")
            return None
        sf = fields_of(sub)
        if seg not in sf:
            report(rule, where, f"{ty} 没有字段 {seg}")
            return None
        cur = sf[seg]
    if rule == "S16" and cur["quantity"] != "必填":
        report(rule, where, f"定义字段不是必填：{'.'.join(segs)}")
        return None
    return cur


NAME_RE = re.compile(r"\{(\$?[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)*)\}")
BAD_BRACE = re.compile(r"\{(?!\"|\$?[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)*\})")


def names_in(text):
    return NAME_RE.findall(text)


def check_names(lib, t, text, visible_fields, where, rule="S11", item_field=None):
    params = params_of(t)
    if BAD_BRACE.search(text):
        report(rule, where, f"花括号里不是合法的名字：{text}")
    used = set()
    for n in names_in(text):
        if n.startswith("$"):
            if n[1:] not in params:
                report(rule, where, f"没有参数 {n}")
            used.add(n[1:])
        else:
            resolve_path(lib, t, n.split("."), visible_fields, where, rule, item_field)
    return used


def sentence_slots(sentence):
    """返回 [(标识符, 所在片段编号或 None)]，片段编号从 0 起。"""
    out = []
    frag = None
    count = -1
    i = 0
    while i < len(sentence):
        ch = sentence[i]
        if ch == "[":
            count += 1
            frag = count
        elif ch == "]":
            frag = None
        elif ch == "{":
            j = sentence.index("}", i)
            out.append((sentence[i + 1:j], frag))
            i = j
        i += 1
    return out


def arg_source(lib, t, value, before, where):
    """解析传参的值，返回 (数量, 类型, 是否列表字段路径, 是否参数)。"""
    v = value.strip()
    params = params_of(t)
    if re.fullmatch(r"\{\".*\"\}", v):
        return "列表", "def/core/text", False, None
    if re.fullmatch(r"\".*\"", v):
        return "单值", "def/core/text", False, None
    if re.fullmatch(r"-?\d+(\.\d+)?", v):
        return "单值", "def/core/number", False, None
    m = re.fullmatch(r"\{\$([a-z][a-z0-9_]*)\}", v)
    if m:
        p = params.get(m.group(1))
        if p is None:
            report("S8", where, f"没有参数 ${m.group(1)}")
            return None
        return p["quantity"], p["type"], False, m.group(1)
    m = re.fullmatch(r"\{([a-z][a-z0-9_.]*)\}", v)
    if m:
        f = resolve_path(lib, t, m.group(1).split("."), before, where, "S8")
        if f is None:
            return None
        kind, ty = field_kind(lib, f)
        if kind == "dyn":
            report("S8", where, "不能传类型为动态类型的值")
            return None
        return f["quantity"], ty, f["quantity"] == "列表", None
    report("S8", where, f"传参的值写法不认识：{v}")
    return None


def by_ref_params(lib, design):
    """S10：在下游任何一环被用作引用目标的参数（不动点）。"""
    byref = {name: set() for name in design}
    changed = True
    while changed:
        changed = False
        for name, t in design.items():
            for f in t["fields"]:
                rt = f.get("ref_target", "")
                if rt.startswith("$") and rt[1:] not in byref[name]:
                    byref[name].add(rt[1:])
                    changed = True
                sub = f.get("type")
                for a in f.get("arguments", []):
                    m = re.fullmatch(r"\{\$([a-z][a-z0-9_]*)\}", a["value"])
                    if m and sub in byref and a["param"] in byref[sub] and m.group(1) not in byref[name]:
                        byref[name].add(m.group(1))
                        changed = True
    return byref


def check_type(lib, t, kind, byref, where):
    flds = fields_of(t)
    params = params_of(t)
    is_builtin = kind == "内置"
    # 命名
    tid = t["identifier"]
    segs = tid.split("/")
    if segs[0] != "def" or not all(IDENT.fullmatch(s) for s in segs[1:]):
        report("命名", where, "类型全名的每一段都要符合标识符规则")
    if is_builtin != tid.startswith("def/core/"):
        report("S17", where, "自定义类型不能放在 def/core/ 下")
    # S20 标识符
    ids = [f["identifier"] for f in t["fields"]] + [p["identifier"] for p in t.get("params", [])]
    for i in ids:
        if not IDENT.fullmatch(i):
            report("命名", where, f"标识符不合规则：{i}")
    dup = {i for i in ids if ids.count(i) > 1}
    if dup:
        report("S20", where, f"标识符重复：{dup}")
    for group, what in ((t["fields"], "字段"), (t.get("params", []), "参数")):
        nm = [m["name"] for m in group]
        if len(nm) != len(set(nm)):
            report("S20", where, f"{what}的名称重复")
    # S1 定义句
    slots = sentence_slots(t["sentence"])
    slot_ids = [s for s, _ in slots]
    for fid in flds:
        if slot_ids.count(fid) != 1:
            report("S1", where, f"字段 {fid} 在定义句中出现 {slot_ids.count(fid)} 次")
    for s in slot_ids:
        if s not in flds:
            report("S1", where, f"定义句里有不存在的标识符 {{{s}}}")
    frag_optional = {frag: [] for _, frag in slots if frag is not None}
    for s, frag in slots:
        f = flds.get(s)
        if f is None:
            continue
        can_be_empty = f["quantity"] == "可选" or (f["quantity"] == "列表" and f["list_spec"]["min_items"] == 0)
        if can_be_empty:
            if frag is None:
                report("S1", where, f"可以为空的字段 {s} 要放在带“为空时写法”的片段里")
            else:
                frag_optional[frag].append(s)
    for frag, ss in frag_optional.items():
        if len(ss) != 1:
            report("S1", where, f"每个片段恰好一个可以为空的槽位：{ss}")
    if t["sentence"].count("[") != t["sentence"].count(" | "):
        report("S1", where, "片段要写“为空时的写法”")
    # 参数类型
    for p in t.get("params", []):
        pw = f"{where}#${p['identifier']}"
        if p["type"] in BUILTIN_ONLY | {"def/core/value_type_def", "def/core/composite_type_def"} and not is_builtin:
            report("S19", pw, f"自定义类型的参数不能是 {p['type']}")
        if p["type"] not in lib.values and lib.composite(p["type"]) is None:
            report("类型引用", pw, f"找不到类型 {p['type']}")
    used_params = set()
    before = []
    for f in t["fields"]:
        fw = f"{where}#{f['identifier']}"
        k, ty = field_kind(lib, f)
        # 类型引用、S16、S19
        if k == "dyn":
            m = re.fullmatch(r"\{([a-z][a-z0-9_.]*)\}", ty)
            if not m:
                report("S16", fw, f"动态类型写法不对：{ty}")
            else:
                target = resolve_path(lib, t, m.group(1).split("."), set(before), fw, "S16")
                if target is not None:
                    tk, tty = field_kind(lib, target)
                    ok = tk in ("vtdef", "ctdef") or (is_builtin and target.get("type") == "def/core/type_ref")
                    if not ok:
                        report("S16", fw, f"{{{m.group(1)}}} 不是定义字段")
                    if not is_builtin and "." not in m.group(1) and False:
                        pass
        elif k == "ref":
            # S9
            rt = ty
            if rt.startswith("$"):
                p = params.get(rt[1:])
                if p is None or p["quantity"] != "列表":
                    report("S9", fw, f"引用目标 {rt} 必须是列表参数")
                used_params.add(rt[1:])
            else:
                tf = flds.get(rt)
                if rt not in before or tf is None or tf["quantity"] != "列表":
                    report("S9", fw, f"引用目标 {rt} 必须是排在前面的列表字段")
        else:
            if ty in BUILTIN_ONLY and not is_builtin:
                report("S19", fw, f"自定义类型的字段不能是 {ty}")
            if ty in ("def/core/value_type_def", "def/core/composite_type_def") and f["quantity"] != "必填" and not is_builtin:
                report("S19", fw, "定义字段只能是必填")  # v9.10
            if ty not in lib.values and lib.composite(ty) is None:
                report("类型引用", fw, f"找不到类型 {ty}")
        # S5
        needs = k in ("value", "dyn", "ref")
        if needs and "description" not in f:
            report("S5", fw, "要写描述")
        # 字段校验 S11
        vis = set(before) | {f["identifier"]}
        for c in f.get("field_checks", []):
            if c["form"] != "内置":
                item = f["identifier"] if c["scope"] == "每项" else None
                used_params |= check_names(lib, t, c["content"], vis, fw, item_field=item)
        # 传参 S7、S8、S10
        args = f.get("arguments", [])
        sub = lib.composite(ty) if k == "static" else None
        if k == "static" and sub is not None:
            sp = params_of(sub)
            passed = [a["param"] for a in args]
            for pname in sp:
                if passed.count(pname) != 1:
                    report("S7", fw, f"参数 {pname} 传了 {passed.count(pname)} 次")
            for pname in passed:
                if pname not in sp:
                    report("S7", fw, f"{ty} 没有参数 {pname}")
        elif k != "dyn" and args:
            report("S7", fw, "这个字段的类型没有参数，不能传参")
        for a in args:
            aw = f"{fw}（传参 {a['param']}）"
            used_params |= {n[1:] for n in names_in(a["value"]) if n.startswith("$")}
            src = arg_source(lib, t, a["value"], set(before), aw)
            if src is None or k != "static" or sub is None:
                continue
            target = params_of(sub).get(a["param"])
            if target is None:
                continue
            q, sty, is_list_path, from_param = src
            tq = target["quantity"]
            okq = (tq == "列表" and q == "列表") or (tq == "必填" and q in ("必填", "单值")) or \
                  (tq == "可选" and q in ("必填", "可选", "单值"))
            if not okq:
                report("S7", aw, f"数量不相容：{q} → {tq}")
            if sty != target["type"]:
                report("S7", aw, f"类型不一致：{sty} → {target['type']}")
            if a["param"] in byref.get(ty, set()):
                ok_ref = is_list_path or (from_param is not None and from_param in byref.get(t["identifier"], set()))
                if not ok_ref:
                    report("S10", aw, "按引用传递的参数只能由列表字段或按引用传入的列表参数传入")
        before.append(f["identifier"])
    # 类型校验
    for c in t.get("type_checks", []):
        if c["form"] != "内置":
            used_params |= check_names(lib, t, c["content"], set(flds), f"{where}#类型校验")
    # S15
    for pname in params:
        if pname not in used_params:
            report("S15", f"{where}#${pname}", "参数没有被用到")


def check_cycles(lib, design, where):
    deps = {}
    for name, t in design.items():
        d = set()
        for f in t["fields"]:
            if f.get("type") in design:
                d.add(f["type"])
        for p in t.get("params", []):
            if p["type"] in design:
                d.add(p["type"])
        deps[name] = d
    state = {}

    def visit(n, stack):
        if state.get(n) == 1:
            report("S3", where, "出现循环：" + " → ".join(stack + [n]))
            return
        if state.get(n) == 2:
            return
        state[n] = 1
        for m in deps[n]:
            visit(m, stack + [n])
        state[n] = 2

    for n in design:
        visit(n, [])


# ---------- 三、与 md 原文的数量一致 ----------

def md_counts(md_text):
    out = {}
    for sec in re.split(r"\n### ", md_text):
        title, _, body = sec.partition("\n")
        m = re.search(r"`(def/(?:sample|goal)/[a-z0-9_/]+)`", title)
        if not m:
            continue
        body = body.split("\n## ")[0]
        rows = [ln for ln in body.split("\n") if re.match(r"\| \S+（[a-z][a-z0-9_]*）", ln)]
        param_text = "\n".join(ln for ln in body.split("\n") if ln.startswith(("参数：", "- `$")))
        tc = 0
        lines = body.split("\n")
        for i, ln in enumerate(lines):
            if ln.startswith("类型校验"):
                rest = ln.split("：", 1)[1].strip()
                if rest:
                    tc += 1
                else:
                    j = i + 1
                    while j < len(lines) and re.match(r"\d+\. ", lines[j]):
                        tc += 1
                        j += 1
        out[m.group(1)] = {
            "fields": len(rows),
            "params": len(re.findall(r"`\$[a-z_]+`", param_text)),
            "arguments": sum(len(re.findall(r"`\$[a-z_]+ = ", r)) for r in rows),
            "type_checks": tc,
        }
    return out


def json_counts(t):
    return {
        "fields": len(t["fields"]),
        "params": len(t.get("params", [])),
        "arguments": sum(len(f.get("arguments", [])) for f in t["fields"]),
        "type_checks": len(t.get("type_checks", [])),
    }


def main():
    args = sys.argv[1:]
    md_path = args[args.index("--md") + 1]
    files = [a for a in args if a.endswith(".json")]
    builtin_raw, builtin = load(files[0])
    check_format(files[0], builtin_raw, builtin)
    lib = Library(builtin)
    lib.add_design(builtin and {"types": builtin["types"]})
    for t in builtin["types"]:
        check_type(lib, t, "内置", {}, f"builtin.json:{t['identifier']}")
    md = md_counts(open(md_path, encoding="utf-8").read())
    seen = set()
    total = 0
    for path in files[1:]:
        raw, pkg = load(path)
        check_format(path, raw, pkg)
        lib.add_design(pkg)
        design = lib.design
        byref = by_ref_params(lib, design)
        name = path.rsplit("/", 1)[-1]
        for t in pkg["types"]:
            check_type(lib, t, "设计", byref, f"{name}:{t['identifier']}")
            if "@" in json.dumps(t, ensure_ascii=False):
                report("二、5", name, "设计内的引用不带版本")
            c = md.get(t["identifier"])
            if c is None:
                report("原文", name, f"md 里没有 {t['identifier']}")
            elif c != json_counts(t):
                report("原文", f"{name}:{t['identifier']}", f"数量不一致：md {c}，JSON {json_counts(t)}")
            seen.add(t["identifier"])
            total += 1
        check_cycles(lib, design, name)
    for ident in md:
        if ident not in seen:
            report("原文", ident, "md 里有，JSON 里没有")
    print(f"内置：{len(builtin['value_types'])} 个值类型、{len(builtin['types'])} 个定义格式；设计包：{total} 个类型")
    if problems:
        print("\n".join(problems))
        sys.exit(1)
    print("全部通过")


if __name__ == "__main__":
    main()
