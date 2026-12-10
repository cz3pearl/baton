#!/usr/bin/env python3
"""核对用例文件，并生成覆盖矩阵（设计阶段的核对工具，不是产品代码）。

用法：
  python3 casecheck.py <用例目录> --coverage <coverage.md> [--write] [--reference]

检查：
  1. 格式：外层的键、编号连续不重复、能力已登记、期望只有 ok 或 error 之一、错误码属于该能力；
  2. 覆盖矩阵：每个用例覆盖的格子都在矩阵里；矩阵的每个格子至少有一个用例（没有空格）；
  3. coverage.md 与用例文件一致（加 --write 时重新生成）；
  4. 加 --reference 时，用参考实现运行全部用例，结果必须与期望完全一致。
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
CAPABILITIES = {
    "lex.identifier": {"IDENTIFIER_INVALID"},
    "lex.type": {"TYPE_INVALID"},
    "lex.def_position": {"DEF_POSITION_INVALID"},
    "lex.instance_position": {"INSTANCE_POSITION_INVALID"},
    "lex.material_position": {"MATERIAL_POSITION_INVALID"},
    "lex.literal": {"TIME_POINT_INVALID", "TIME_SPAN_INVALID", "RELATIVE_TIME_INVALID", "NUMBER_INVALID",
                    "BOOLEAN_INVALID", "TEXT_INVALID", "SET_INVALID"},
}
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


def run_reference(groups):
    import reference_lex
    failed = 0
    for g in groups:
        for case in g["cases"]:
            if not case["capability"].startswith("lex."):
                continue
            got = reference_lex.run(case["capability"], case["input"])
            if got != case["expect"]:
                failed += 1
                report(case["id"], f"参考实现结果与期望不一致：期望 {json.dumps(case['expect'], ensure_ascii=False)}，"
                                   f"参考实现 {json.dumps(got, ensure_ascii=False)}")
    return failed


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
        failed = run_reference(groups)
        print(f"参考实现：{n_cases - failed} 个与期望一致，{failed} 个不一致")
    if problems:
        print("\n".join(problems))
        sys.exit(1)
    print("全部通过")


if __name__ == "__main__":
    main()
