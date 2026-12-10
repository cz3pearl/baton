#!/usr/bin/env python3
"""把《元逻辑 v9.3》附录 A 和《语言样例集 v3》机械地转换成 baton-types/2 JSON。

用法：python3 convert.py <规范.md> <样例集.md> <输出目录>
"""
import json
import os
import re
import sys
from collections import OrderedDict

LANG_VERSION = "9.10"
OPS = ("不属于", "不等于", "不低于", "不高于", "属于", "等于")

# ---------- 规范序列化 ----------

TYPE_KEYS = ["identifier", "name", "description", "params", "sentence", "fields", "type_checks"]
FIELD_KEYS = ["identifier", "name", "quantity", "list_spec", "type", "ref_target", "arguments", "description", "field_checks"]
PARAM_KEYS = ["identifier", "name", "quantity", "type"]
VALUE_TYPE_KEYS = ["identifier", "name", "description"]


def ordered(d, keys):
    extra = set(d) - set(keys)
    assert not extra, ("未知的键", extra)
    out = OrderedDict()
    for k in keys:
        v = d.get(k)
        if v is None or v == []:
            continue  # 没有值就不写
        out[k] = v
    return out


def canon_type(t):
    t = dict(t)
    if "params" in t:
        t["params"] = [ordered(p, PARAM_KEYS) for p in t["params"]]
    t["fields"] = [canon_field(f) for f in t["fields"]]
    if "type_checks" in t:
        t["type_checks"] = [canon_check(c) for c in t["type_checks"]]
    return ordered(t, TYPE_KEYS)


def canon_field(f):
    f = dict(f)
    if f.get("list_spec"):
        f["list_spec"] = ordered(f["list_spec"], ["min_items", "max_items"])
    if f.get("arguments"):
        f["arguments"] = [ordered(a, ["param", "value"]) for a in f["arguments"]]
    if f.get("field_checks"):
        f["field_checks"] = [canon_check(c) for c in f["field_checks"]]
    return ordered(f, FIELD_KEYS)


def canon_check(c):
    return ordered(c, ["scope", "form", "content"])


def dump(obj, path):
    with open(path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(json.dumps(obj, ensure_ascii=False, indent=2))
        fh.write("\n")


# ---------- 公共解析 ----------

def parse_quantity(q):
    q = q.strip()
    if q in ("必填", "可选"):
        return q, None
    m = re.fullmatch(r"列表（至少 (\d+) 项(?:，最多 (\d+) 项)?）", q)
    assert m, ("数量写法不认识", q)
    spec = {"min_items": int(m.group(1))}
    if m.group(2):
        spec["max_items"] = int(m.group(2))
    return "列表", spec


def expand_shorthand(field_id, expr):
    expr = expr.strip()
    if expr.startswith(OPS):
        return "{%s} %s" % (field_id, expr)
    return expr


def strip_ticks(s):
    return s.replace("`", "").strip()


def nl_text(s):
    s = strip_ticks(s)
    return s[:-1] if s.endswith("。") else s


# ---------- 附录 A ----------

def parse_appendix(spec_text):
    a0 = spec_text.index("## 附录 A：内置定义格式")
    b0 = spec_text.index("## 附录 B")
    blocks = re.findall(r"```\n(.*?)```", spec_text[a0:b0], re.S)
    types = []
    for b in blocks:
        types.append(parse_builtin_block(b))
    return types


def parse_builtin_check(field_id, text, scope="本身"):
    text = text.strip()
    m = re.fullmatch(r"内置 ([a-z][a-z0-9_]*)：.+", text)
    if m:
        return {"scope": scope, "form": "内置", "content": m.group(1)}
    if text.startswith("表达式："):
        return {"scope": scope, "form": "表达式", "content": text[len("表达式："):].strip()}
    # 字段校验的简写
    return {"scope": scope, "form": "表达式", "content": expand_shorthand(field_id, text)}


def parse_builtin_block(block):
    lines = block.rstrip("\n").split("\n")
    m = re.fullmatch(r"类型 (def/core/[a-z_]+)（(.+)）", lines[0])
    assert m, lines[0]
    t = {"identifier": m.group(1), "name": m.group(2), "fields": [], "type_checks": []}
    i = 1
    mode = None
    while i < len(lines):
        ln = lines[i]
        if ln.startswith("  定义句："):
            sent = ln[len("  定义句："):]
            while i + 1 < len(lines) and lines[i + 1].startswith("          "):
                i += 1
                sent += lines[i].strip()
            t["sentence"] = sent
        elif ln == "  字段：":
            mode = "fields"
        elif ln == "  类型校验：":
            mode = "checks"
        elif mode == "fields":
            cols = re.split(r"\s{2,}", ln.strip())
            fm = re.fullmatch(r"(.+)（([a-z][a-z0-9_]*)）", cols[0])
            assert fm, ln
            quantity, spec = parse_quantity(cols[1])
            f = {"identifier": fm.group(2), "name": fm.group(1), "quantity": quantity,
                 "list_spec": spec, "type": cols[2]}
            checks = []
            for c in cols[3:]:
                if c.startswith("描述："):
                    f["description"] = strip_ticks(c[len("描述："):])  # 反引号只是 md 排版
                elif c.startswith("字段校验："):
                    checks.append(parse_builtin_check(f["identifier"], c[len("字段校验："):]))
                elif c.startswith("字段校验（每项）："):
                    checks.append(parse_builtin_check(f["identifier"], c[len("字段校验（每项）："):], "每项"))
                else:
                    raise AssertionError(("字段列不认识", c))
            f["field_checks"] = checks
            t["fields"].append(f)
        elif mode == "checks":
            t["type_checks"].append(parse_builtin_check(None, ln.strip()))
        else:
            raise AssertionError(("行不认识", ln))
        i += 1
    return t


def parse_builtin_values(spec_text):
    s0 = spec_text.index("### 2. 内置类型")
    s1 = spec_text.index("### 3. 动态类型")
    out = []
    for row in spec_text[s0:s1].split("\n"):
        m = re.match(r"\| `(def/core/[a-z_]+)` \| (.+?) \| (.+?) \|$", row)
        if not m or m.group(1) in ("def/core/value_type_def", "def/core/composite_type_def"):
            continue
        desc = m.group(3).replace("**", "").replace("`", "")
        out.append({"identifier": m.group(1), "name": m.group(2), "description": desc})
    return out


# ---------- 样例集 ----------

def split_cells(row):
    cells = [c.strip() for c in row.strip().strip("|").split("|")]
    return cells


def parse_args(text):
    args = re.findall(r"`\$([a-z][a-z0-9_]*) = ([^`]+)`", text)
    assert args, ("传参写法不认识", text)
    return [{"param": p, "value": v.strip()} for p, v in args]


def parse_field_checks(field_id, is_list, text):
    m = re.match(r"字段校验(?:（([^）]*)）)?：(.*)$", text)
    assert m, ("字段校验写法不认识", text)
    qual = [q for q in (m.group(1) or "").split("，") if q]
    scope = "本身"
    form = None
    for q in qual:
        if q in ("每项", "整体"):
            scope = q
        elif q in ("自然语言", "表达式"):
            form = q
        else:
            raise AssertionError(("限定词不认识", q))
    if is_list:
        assert scope in ("每项", "整体"), ("列表字段的校验要写明每项或整体", field_id)
    body = m.group(2).strip()
    if body.startswith("<br>"):
        items = [re.sub(r"^\d+\. ", "", x) for x in body.split("<br>") if x]
    else:
        items = [x for x in body.split("；") if x]
    checks = []
    for it in items:
        it = it.strip()
        f = form
        if it.startswith("（自然语言）"):
            f = "自然语言"
            it = it[len("（自然语言）"):]
        if f is None:
            f = "表达式" if re.fullmatch(r"`[^`]+`", it) else "自然语言"
        if f == "表达式":
            mm = re.fullmatch(r"`([^`]+)`", it)
            assert mm, ("表达式要写在反引号里", it)
            content = expand_shorthand(field_id, mm.group(1))
        else:
            content = nl_text(it)
        checks.append({"scope": scope, "form": f, "content": content})
    return checks


def parse_type_checks(lines):
    """lines：从“类型校验”开始的若干行。"""
    head = lines[0]
    m = re.match(r"类型校验（(自然语言|表达式)）：(.*)$", head)
    assert m, ("类型校验写法不认识", head)
    form, rest = m.group(1), m.group(2).strip()
    items = [rest] if rest else [re.sub(r"^\d+\. ", "", ln) for ln in lines[1:]]
    out = []
    for it in items:
        if form == "表达式":
            mm = re.match(r"`([^`]+)`", it)
            assert mm, ("类型校验的表达式要写在反引号里", it)
            content = mm.group(1)
        else:
            content = nl_text(it)
        out.append({"scope": "本身", "form": form, "content": content})
    return out


def parse_params(lines):
    text = " ".join(lines)
    ps = re.findall(r"`\$([a-z][a-z0-9_]*)` ([^：`；]+)：(必填|可选|列表)，`([^`]+)`", text)
    assert ps, ("参数写法不认识", text)
    return [{"identifier": i, "name": n.strip(), "quantity": q, "type": t} for i, n, q, t in ps]


def parse_sample_section(title, body):
    m = re.fullmatch(r"\d+\. (\S+) `(def/[a-z0-9_/]+)`(?:（.*）)?", title)
    assert m, ("小节标题不认识", title)
    t = {"identifier": m.group(2), "name": m.group(1)}
    lines = body.split("\n")
    i = 0
    header = None
    fields = []
    while i < len(lines):
        ln = lines[i]
        if ln.startswith("描述："):
            t["description"] = ln[len("描述："):]
        elif ln.startswith("参数："):
            plines = [ln[len("参数："):]]
            while i + 1 < len(lines) and lines[i + 1].startswith("- "):
                i += 1
                plines.append(lines[i][2:])
            t["params"] = parse_params(plines)
        elif ln.startswith("定义句："):
            mm = re.fullmatch(r"定义句：`(.+)`", ln)
            assert mm, ln
            t["sentence"] = mm.group(1)
        elif ln.startswith("| 字段 |"):
            header = split_cells(ln)
            i += 1  # 跳过分隔行
        elif ln.startswith("| ") and header:
            cells = split_cells(ln)
            assert len(cells) == len(header), ("列数不对", ln)
            row = dict(zip(header, cells))
            fm = re.fullmatch(r"(.+)（([a-z][a-z0-9_]*)）", row["字段"])
            assert fm, row["字段"]
            fid = fm.group(2)
            quantity, spec = parse_quantity(row["数量"])
            f = {"identifier": fid, "name": fm.group(1), "quantity": quantity, "list_spec": spec}
            tr = row["类型或引用"]
            rm = re.fullmatch(r"引用 `\{(\$?[a-z][a-z0-9_]*)\}`", tr)
            if rm:
                f["ref_target"] = rm.group(1)
            else:
                tm = re.fullmatch(r"`([^`]+)`", tr)
                assert tm, ("类型写法不认识", tr)
                f["type"] = tm.group(1)
            if row["描述"] != "—":
                f["description"] = strip_ticks(row["描述"])  # 反引号只是 md 排版
            for col in ("校验", "校验与传参", "传参"):
                cell = row.get(col)
                if cell is None or cell == "—":
                    continue
                if col == "传参" or cell.startswith("传参："):
                    f["arguments"] = parse_args(cell)
                else:
                    f["field_checks"] = parse_field_checks(fid, quantity == "列表", cell)
            fields.append(f)
        elif ln.startswith("类型校验"):
            j = i + 1
            while j < len(lines) and re.match(r"\d+\. ", lines[j]):
                j += 1
            t["type_checks"] = parse_type_checks(lines[i:j])
            i = j - 1
        elif ln.startswith("参数：") or ln.strip() == "" or not header:
            pass
        else:
            pass  # 表格之后的说明文字，不属于定义
        i += 1
    t["fields"] = fields
    return t


def parse_samples(text, part_title):
    p0 = text.index(part_title)
    p1 = text.index("\n## ", p0 + 1)
    part = text[p0:p1]
    secs = re.split(r"\n### ", part)[1:]
    out = []
    for s in secs:
        title, _, body = s.partition("\n")
        if "执行链" in title:
            continue
        out.append(parse_sample_section(title.strip(), body))
    return out


def main():
    spec_path, samples_path, out_dir = sys.argv[1:4]
    spec = open(spec_path, encoding="utf-8").read()
    samples = open(samples_path, encoding="utf-8").read()
    os.makedirs(out_dir, exist_ok=True)

    builtin = OrderedDict()
    builtin["format"] = "baton-types/2"
    builtin["language_version"] = LANG_VERSION
    builtin["package"] = "内置"
    builtin["value_types"] = [ordered(v, VALUE_TYPE_KEYS) for v in parse_builtin_values(spec)]
    builtin["types"] = [canon_type(t) for t in parse_appendix(spec)]
    dump(builtin, f"{out_dir}/builtin.json")

    for fname, part, dname, ddesc in [
        ("samples.json", "## 二、构件样例", "语言样例集·构件样例",
         "覆盖全部语言构件的样例，对应《语言样例集》第二部分"),
        ("goal.json", "## 三、试验样例：目标拆解", "语言样例集·目标拆解",
         "以目标拆解检验语言能否表达真实需要，不求严谨，对应《语言样例集》第三部分"),
    ]:
        pkg = OrderedDict()
        pkg["format"] = "baton-types/2"
        pkg["language_version"] = LANG_VERSION
        pkg["package"] = "设计"
        pkg["design"] = OrderedDict([("name", dname), ("description", ddesc)])
        pkg["types"] = [canon_type(t) for t in parse_samples(samples, part)]
        dump(pkg, f"{out_dir}/{fname}")
    print("ok")


if __name__ == "__main__":
    main()
