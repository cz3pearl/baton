#!/usr/bin/env python3
"""核对用例文件，并生成覆盖矩阵（设计阶段的核对工具，不是产品代码）。

用法：
  python3 casecheck.py <用例目录> --coverage <coverage.md> [--write] [--reference --samples <docs/design/types>]

检查：
  1. 格式：外层的键、编号连续不重复、能力已登记、期望只有 ok 或 error 之一、错误码属于该能力；
  2. 覆盖矩阵：每个用例覆盖的格子都在矩阵里；矩阵的每个格子至少有一个用例（没有空格）；
  3. coverage.md 与用例文件一致（加 --write 时重新生成）；
  4. 加 --reference 时，用参考实现运行全部用例，结果必须与期望完全一致；
     句法能力的正例还要往返：由结果重新生成的文本与输入逐字相同；
     另外，交换格式样例中的全部表达式、定义句、传参的值，都必须能被参考实现解析。
"""
import glob
import json
import os
import sys
from collections import OrderedDict

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

# 能力及其错误码（docs/tests/README.md 第三节）
FORMAT_ERRORS = {"FORMAT_UNSUPPORTED", "FORMAT_KEY_MISSING", "FORMAT_KEY_UNKNOWN", "FORMAT_VALUE_INVALID",
                 "FORMAT_STRUCTURE_INVALID"}
CAPABILITIES = {
    "lex.identifier": {"IDENTIFIER_INVALID"},
    "lex.type": {"TYPE_INVALID"},
    "lex.def_position": {"DEF_POSITION_INVALID"},
    "lex.instance_position": {"INSTANCE_POSITION_INVALID"},
    "lex.material_position": {"MATERIAL_POSITION_INVALID"},
    "lex.literal": {"TIME_POINT_INVALID", "TIME_SPAN_INVALID", "RELATIVE_TIME_INVALID", "NUMBER_INVALID",
                    "BOOLEAN_INVALID", "TEXT_INVALID", "SET_INVALID"},
    "syntax.expression": {"EXPRESSION_INVALID"},
    "syntax.template": {"TEMPLATE_INVALID"},
    "syntax.template_display": {"TEMPLATE_INVALID", "SLOT_UNKNOWN"},
    "syntax.arg_value": {"ARG_VALUE_INVALID"},
    "syntax.expand_shorthand": {"SHORTHAND_INVALID"},
    "model.roundtrip": FORMAT_ERRORS,
    "model.catalog_lookup": {"TYPE_INVALID", "TYPE_NOT_FOUND"},
    "check.design": FORMAT_ERRORS,
    "db.roundtrip": FORMAT_ERRORS | {"REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "db.lookup": {"TYPE_INVALID", "TYPE_NOT_FOUND"},
    "library.create_design": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                              "FORMAT_VALUE_INVALID", "DESIGN_NAME_RESERVED", "DESIGN_NAME_EXISTS",
                              "STORAGE_CONFLICT"},
    "library.abandon_design": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN"},
    "library.create_draft": FORMAT_ERRORS | {"TYPE_INVALID", "TYPE_BUILTIN", "DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN",
                                             "DRAFT_ALREADY_EXISTS", "TYPE_NOT_FOUND", "TYPE_ALREADY_EXISTS",
                                             "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "library.save_draft": FORMAT_ERRORS | {"TYPE_BUILTIN", "DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DRAFT_NOT_FOUND",
                                           "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "library.delete_draft": {"TYPE_INVALID", "TYPE_BUILTIN", "DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DRAFT_NOT_FOUND"},
    "library.finalize": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DESIGN_EMPTY", "STORAGE_CONFLICT"},
    "library.preview": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DESIGN_EMPTY", "STORAGE_CONFLICT"},
    "library.deprecate": {"TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED", "VERSION_NOT_FOUND"},
    "library.delete_version": {"TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED", "VERSION_NOT_FOUND",
                               "VERSION_CANNOT_DELETE"},
    "library.export": {"DESIGN_NOT_FOUND", "DESIGN_NOT_OPEN", "DESIGN_EMPTY"},
    "library.import_preview": FORMAT_ERRORS | {"DESIGN_NAME_RESERVED", "DESIGN_NOT_OPEN", "DRAFT_ALREADY_EXISTS",
                                               "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"},
    "library.import": FORMAT_ERRORS | {"DESIGN_NAME_RESERVED", "DESIGN_NOT_OPEN", "DRAFT_ALREADY_EXISTS",
                                       "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT", "IMPORT_PREVIEW_STALE"},
}
RULES = {"S1", "S3", "S5", "S6", "S7", "S8", "S9", "S10", "S11", "S12", "S15", "S16", "S19", "S20", "V3", "V6"}
TOP_KEYS = ["format", "group", "title", "spec_version", "matrix", "cases"]
CASE_KEYS = ["id", "capability", "covers", "title", "input", "expect"]

problems = []


def report(where, msg):
    problems.append(f"{where}\t{msg}")


def load_groups(case_dir):
    groups = []
    for path in sorted(glob.glob(os.path.join(case_dir, "TC-*.json"))):
        with open(path, encoding="utf-8") as fh:
            raw = fh.read()
        data = json.loads(raw, object_pairs_hook=OrderedDict)
        if json.dumps(data, ensure_ascii=False, indent=2) + "\n" != raw:
            report(os.path.basename(path), "不是规范写法（2 空格缩进、中文不转义、结尾换行）")
        groups.append(data)
    return groups


def _check_error_list(cid, errs):
    if not isinstance(errs, list):
        report(cid, f"errors 必须是数组：{errs}")
        return
    for e in errs:
        if list(e.keys()) != ["rule", "at"] or e["rule"] not in RULES:
            report(cid, f"报错写法不对：{e}")
        elif "error" in __import__("reference_lex").def_position(e["at"]):
            report(cid, f"报错位置不是合法的定义位置：{e['at']}")
    if errs != sorted(errs, key=lambda e: (e["rule"], e["at"])):
        report(cid, "报错清单要按（规则，位置）排序")


def check_group(g):
    name = g.get("group", "?")
    if list(g.keys()) != TOP_KEYS:
        report(name, f"外层的键或顺序不对：{list(g.keys())}")
    if g.get("format") != "baton-cases/1":
        report(name, "format 必须是 baton-cases/1")
    cells = OrderedDict()
    for row in g["matrix"]:
        for c in row["cells"]:
            key = f"{row['row']}/{c}"
            if key in cells:
                report(name, f"矩阵格子重复：{key}")
            cells[key] = []
    for i, case in enumerate(g["cases"], 1):
        cid = case.get("id")
        if cid != f"{name}-{i:03d}":
            report(name, f"第 {i} 个用例的编号应为 {name}-{i:03d}，实际为 {cid}")
        if list(case.keys()) != CASE_KEYS:
            report(cid, f"用例的键或顺序不对：{list(case.keys())}")
        cap = case.get("capability")
        if cap not in CAPABILITIES:
            report(cid, f"未登记的能力：{cap}")
        exp = case.get("expect", {})
        if list(exp.keys()) not in (["ok"], ["error"]):
            report(cid, "expect 只能有 ok 或 error 之一")
        elif "error" in exp and cap in CAPABILITIES and exp["error"] not in CAPABILITIES[cap]:
            report(cid, f"错误码 {exp['error']} 不属于能力 {cap}")
        elif cap == "check.design" and "ok" in exp:
            errs = exp["ok"].get("errors")
            if list(exp["ok"].keys()) != ["errors"] or not isinstance(errs, list):
                report(cid, "静态检查的 ok 只有 errors 一项")
            else:
                _check_error_list(cid, errs)
        elif cap in ("library.finalize", "library.preview") and "ok" in exp:
            okv = exp["ok"]
            if okv.get("finalized") is False:
                _check_error_list(cid, okv.get("errors"))
            elif okv.get("finalized") is True:
                for item in okv.get("cascade", []):
                    if item.get("result") == "检查不通过":
                        _check_error_list(cid, item.get("errors"))
        elif cap == "library.import_preview" and "ok" in exp:
            okv = exp["ok"]
            if okv.get("valid") is False:
                if list(okv.keys()) != ["valid", "errors"]:
                    report(cid, f"import_preview 未通过时 ok 的键须为 ['valid', 'errors']：{list(okv.keys())}")
                else:
                    _check_error_list(cid, okv.get("errors"))
            elif okv.get("valid") is not True:
                report(cid, f"import_preview 的 valid 必须是布尔值：{okv}")
        elif cap == "library.import" and "ok" in exp:
            if exp["ok"].get("valid") is not True:
                report(cid, f"library.import 的 ok 结果 valid 必须为 true：{exp['ok']}")
        if not case.get("covers"):
            report(cid, "没有写覆盖哪个格子")
        for cov in case.get("covers", []):
            if cov not in cells:
                report(cid, f"覆盖的格子不在矩阵里：{cov}")
            else:
                cells[cov].append(cid)
    for key, ids in cells.items():
        if not ids:
            report(name, f"矩阵空格：{key}")
    return cells


def render_coverage(groups, all_cells):
    lines = ["# 覆盖矩阵", "",
             "> 由 `docs/tests/tools/casecheck.py --write` 根据用例文件生成，不要手改。",
             "> 行是规范条目，格子是第五节要求的各种情况；每个格子列出覆盖它的用例编号。", ""]
    total_cells = total_cases = 0
    for g in groups:
        cells = all_cells[g["group"]]
        total_cells += len(cells)
        total_cases += len(g["cases"])
        lines += [f"## {g['group']} {g['title']}", "",
                  f"用例 {len(g['cases'])} 个，格子 {len(cells)} 个，空格 {sum(1 for v in cells.values() if not v)} 个。", ""]
        for row in g["matrix"]:
            lines += [f"### {row['row']} {row['title']}（{row['spec']}）", "", "| 情况 | 用例 |", "|---|---|"]
            for c in row["cells"]:
                ids = cells[f"{row['row']}/{c}"]
                short = "、".join(i.rsplit("-", 1)[1] for i in ids) or "**空**"
                lines.append(f"| {c} | {short} |")
            lines.append("")
    lines.insert(4, f"共 {len(groups)} 组、{total_cases} 个用例、{total_cells} 个格子。")
    lines.insert(5, "")
    return "\n".join(lines)


def run_reference(groups, samples_dir):
    import reference_lex
    import reference_syntax
    import reference_model
    import reference_check
    import reference_db
    import reference_library
    reference_model.SAMPLES_DIR = samples_dir
    impls = {
        "lex": reference_lex,
        "syntax": reference_syntax,
        "model": reference_model,
        "check": reference_check,
        "db": reference_db,
        "library": reference_library,
    }
    by_id = {c["id"]: c for g in groups for c in g["cases"]}
    failed = 0
    for g in groups:
        for case in g["cases"]:
            cap = case["capability"]
            layer = cap.split(".")[0]
            before = after = None
            if layer == "library":
                try:
                    got, before, after = reference_library.execute_with_state(cap, case["input"])
                except reference_library.CaseStateError as err:
                    report(case["id"], f"用例写法错误：{err}")
                    failed += 1
                    continue
            else:
                got = impls[layer].run(cap, case["input"])
            exp = case["expect"]
            if cap in ("model.roundtrip", "db.roundtrip") and "ok" in exp and "ok" in got:
                src = case if exp["ok"]["text_of"] == "input" else by_id[exp["ok"]["text_of"]]
                input_fn = reference_model.input_text if cap == "model.roundtrip" else reference_db.input_text
                same = got["ok"]["text"] == input_fn(src["input"])
            else:
                same = got == exp
            if same and "ok" in exp and cap in reference_syntax.GENERATORS:
                same = reference_syntax.GENERATORS[cap](got["ok"]) == case["input"]
                if not same:
                    report(case["id"], "往返不成立：由结果重新生成的文本与输入不同")
                    failed += 1
                    continue
            if same and layer == "library":
                msg = reference_library.verify_post_state(cap, case["input"], got, before, after)
                if msg is not None:
                    report(case["id"], f"执行后类型库状态与返回结果不一致：{msg}")
                    failed += 1
                    continue
            if not same:
                failed += 1
                shown = (got if cap not in ("model.roundtrip", "db.roundtrip") or "error" in got
                         else {"ok": "（写出的文本与期望不同）"})
                report(case["id"], f"参考实现结果与期望不一致：期望 {json.dumps(exp, ensure_ascii=False)}，"
                                   f"参考实现 {json.dumps(shown, ensure_ascii=False)}")
    return failed


def check_samples(samples_dir):
    """交换格式样例中的全部表达式、定义句、传参的值，都必须能解析，并且往返不变。"""
    import reference_syntax as S
    n = 0
    for name in ("builtin.json", "samples.json", "goal.json"):
        with open(os.path.join(samples_dir, name), encoding="utf-8") as fh:
            pkg = json.load(fh)
        for t in pkg["types"]:
            items = [("syntax.template", t["sentence"])]
            items += [("syntax.expression", c["content"]) for c in t.get("type_checks", []) if c["form"] == "表达式"]
            for f in t["fields"]:
                items += [("syntax.expression", c["content"]) for c in f.get("field_checks", [])
                          if c["form"] == "表达式"]
                items += [("syntax.arg_value", a["value"]) for a in f.get("arguments", [])]
            for cap, text in items:
                n += 1
                r = S.run(cap, text)
                if "error" in r or S.GENERATORS[cap](r["ok"]) != text:
                    report(f"{name}:{t['identifier']}", f"{cap} 解析或往返失败：{text}")
    return n


def main():
    args = sys.argv[1:]
    case_dir = args[0]
    cov_path = args[args.index("--coverage") + 1]
    groups = load_groups(case_dir)
    all_cells = {g["group"]: check_group(g) for g in groups}
    text = render_coverage(groups, all_cells) + "\n"
    if "--write" in args:
        with open(cov_path, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(text)
    elif not os.path.exists(cov_path) or open(cov_path, encoding="utf-8").read() != text:
        report("coverage.md", "与用例文件不一致，请用 --write 重新生成")
    n_cases = sum(len(g["cases"]) for g in groups)
    n_cells = sum(len(c) for c in all_cells.values())
    print(f"用例组 {len(groups)} 个，用例 {n_cases} 个，矩阵格子 {n_cells} 个")
    if "--reference" in args:
        samples_dir = args[args.index("--samples") + 1]
        failed = run_reference(groups, samples_dir)
        print(f"参考实现：{n_cases - failed} 个与期望一致，{failed} 个不一致")
        print(f"交换格式样例：{check_samples(samples_dir)} 处表达式、定义句、传参的值全部核对")
    if problems:
        print("\n".join(problems))
        sys.exit(1)
    print("全部通过")


if __name__ == "__main__":
    main()
