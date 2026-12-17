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
    "link.allocate_id": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_VALUE_INVALID"},
    "link.create_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                              "IDENTIFIER_INVALID", "TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED",
                              "VERSION_NOT_FOUND", "STORAGE_CONFLICT"},
    "link.get_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                           "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND"},
    "link.void_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                            "FORMAT_VALUE_INVALID", "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND",
                            "EXECUTION_ALREADY_ENDED"},
    "link.check": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                   "TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED"},
    "link.prepare_execution": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                               "IDENTIFIER_INVALID", "TYPE_INVALID", "TYPE_BUILTIN", "NOT_FINALIZED",
                               "STORAGE_CONFLICT"},
    "link.get_plan": {"FORMAT_STRUCTURE_INVALID", "FORMAT_KEY_UNKNOWN", "FORMAT_KEY_MISSING",
                      "EXECUTION_ID_INVALID", "EXECUTION_NOT_FOUND", "PLAN_NOT_FOUND"},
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


def _check_link_execution_summary(cid, ex):
    full_order = [
        "execution_id", "root_instance_id", "stage", "entry_type",
        "status", "outcome", "superseded_by",
    ]
    if not isinstance(ex, dict):
        report(cid, f"execution 必须是对象：{ex}")
        return
    expected_keys = [k for k in full_order if k in ex]
    if list(ex.keys()) != expected_keys or not {"execution_id", "root_instance_id", "stage", "entry_type", "status"} <= set(ex.keys()):
        report(cid, f"execution 的键或顺序不对：{list(ex.keys())}")


def _check_link_problems(cid, probs):
    lex = __import__("reference_lex")
    if not isinstance(probs, list) or not probs:
        report(cid, f"链接未通过时 problems 必须是非空数组：{probs}")
        return
    sort_keys = []
    for p in probs:
        if not isinstance(p, dict):
            report(cid, f"链接问题必须是对象：{p}")
            return
        rule = p.get("rule")
        if rule == "L1":
            if (list(p.keys()) != ["rule", "kind", "at", "target", "hand_to", "outcome"]
                    or p["kind"] != "版本不可用" or p["hand_to"] != "设计" or p["outcome"] != "执行未开始"):
                report(cid, f"L1 链接问题键或固定值不对：{p}")
                return
            if not isinstance(p["at"], str) or "error" in lex.def_position(p["at"]):
                report(cid, f"L1 问题位置不是合法的定义位置：{p['at']}")
                return
            if not isinstance(p["target"], str) or not p["target"]:
                report(cid, f"L1 问题 target 不合法：{p['target']}")
                return
            sort_keys.append(("L1", p["at"], p["target"]))
        elif rule == "L2":
            if (list(p.keys()) != ["rule", "kind", "at", "conflict_type", "versions", "hand_to", "outcome"]
                    or p["kind"] != "版本冲突" or p["hand_to"] != "设计" or p["outcome"] != "执行未开始"):
                report(cid, f"L2 链接问题键或固定值不对：{p}")
                return
            dp = lex.def_position(p["at"]) if isinstance(p["at"], str) else {"error": 1}
            if "error" in dp or "member" in dp["ok"]:
                report(cid, f"L2 问题位置须为入口类型本身：{p['at']}")
                return
            ct = lex.type_ref(p["conflict_type"]) if isinstance(p["conflict_type"], str) else {"error": 1}
            if "error" in ct or ct["ok"]["kind"] != "static" or "version" in ct["ok"]:
                report(cid, f"L2 问题 conflict_type 须为不带版本的静态类型名：{p['conflict_type']}")
                return
            vers = p["versions"]
            if (not isinstance(vers, list) or len(vers) < 2
                    or not all(isinstance(v, int) and not isinstance(v, bool) and v >= 1 for v in vers)
                    or vers != sorted(set(vers))):
                report(cid, f"L2 问题 versions 须为至少两项的严格升序版本号数组：{vers}")
                return
            sort_keys.append(("L2", p["at"], p["conflict_type"]))
        else:
            report(cid, f"未知的链接问题规则：{p}")
            return
    if sort_keys != sorted(sort_keys) or len(sort_keys) != len(set(sort_keys)):
        report(cid, "链接问题清单须按 (rule, at, target/conflict_type) 严格升序排列且去重")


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
        elif isinstance(cap, str) and cap.startswith("link.") and "ok" in exp:
            rlink = __import__("reference_link")
            okv = exp["ok"]
            if not isinstance(okv, dict):
                report(cid, f"{cap} 的 ok 结果必须是对象：{okv}")
            elif cap == "link.allocate_id":
                if list(okv.keys()) != ["ids"] or not isinstance(okv["ids"], list) or not okv["ids"]:
                    report(cid, f"link.allocate_id 的 ok 须为非空 ids 数组：{okv}")
            elif cap in ("link.create_execution", "link.get_execution", "link.void_execution"):
                if list(okv.keys()) != ["execution"]:
                    report(cid, f"{cap} 的 ok 键须为 ['execution']：{list(okv.keys())}")
                else:
                    _check_link_execution_summary(cid, okv["execution"])
            elif cap == "link.check":
                if okv.get("linked") is False:
                    if list(okv.keys()) != ["linked", "outcome", "problems"] or okv.get("outcome") != "执行未开始":
                        report(cid, f"link.check 未通过时 ok 键序或 outcome 不对：{okv}")
                    else:
                        _check_link_problems(cid, okv["problems"])
                elif okv.get("linked") is True:
                    if list(okv.keys()) != ["linked", "entry_type", "dependencies"] or not isinstance(okv["dependencies"], list):
                        report(cid, f"link.check 通过时 ok 键序不对：{okv}")
                    else:
                        dep_ids = []
                        for d in okv["dependencies"]:
                            if not isinstance(d, dict) or list(d.keys()) != ["type", "identifier", "version", "name", "deprecated"]:
                                report(cid, f"link.check 的 dependencies 元素键序不对：{d}")
                                break
                            dep_ids.append(d["identifier"])
                        else:
                            if not dep_ids or dep_ids != sorted(dep_ids) or len(dep_ids) != len(set(dep_ids)):
                                report(cid, f"link.check 的 dependencies 须非空并按 identifier 严格升序去重：{dep_ids}")
                else:
                    report(cid, f"link.check 的 linked 必须是布尔值：{okv}")
            elif cap == "link.prepare_execution":
                if okv.get("linked") is False:
                    if list(okv.keys()) != ["linked", "outcome", "problems"] or okv.get("outcome") != "执行未开始":
                        report(cid, f"link.prepare_execution 未通过时 ok 键序或 outcome 不对：{okv}")
                    else:
                        _check_link_problems(cid, okv["problems"])
                elif okv.get("linked") is True:
                    if list(okv.keys()) != ["linked", "execution", "plan"]:
                        report(cid, f"link.prepare_execution 通过时 ok 键序须为 ['linked', 'execution', 'plan']：{list(okv.keys())}")
                    else:
                        _check_link_execution_summary(cid, okv["execution"])
                        try:
                            rlink.validate_plan_snapshot(okv["plan"], strict_key_order=True)
                        except rlink.CaseStateError as err:
                            report(cid, f"expect.ok.plan 结构或键序不合规范：{err}")
                else:
                    report(cid, f"link.prepare_execution 的 linked 必须是布尔值：{okv}")
            elif cap == "link.get_plan":
                if list(okv.keys()) != ["execution", "plan"]:
                    report(cid, f"link.get_plan 的 ok 键序须为 ['execution', 'plan']：{list(okv.keys())}")
                else:
                    _check_link_execution_summary(cid, okv["execution"])
                    try:
                        rlink.validate_plan_snapshot(okv["plan"], strict_key_order=True)
                    except rlink.CaseStateError as err:
                        report(cid, f"expect.ok.plan 结构或键序不合规范：{err}")
        if isinstance(cap, str) and cap.startswith("link.") and isinstance(case.get("input"), dict):
            st = case["input"].get("state")
            if isinstance(st, dict) and isinstance(st.get("executions"), list):
                rlink = __import__("reference_link")
                for eidx, ex in enumerate(st["executions"]):
                    if isinstance(ex, dict) and "plan" in ex:
                        try:
                            rlink.validate_plan_snapshot(ex["plan"], strict_key_order=True)
                        except rlink.CaseStateError as err:
                            report(cid, f"state.executions[{eidx}].plan 结构或键序不合规范：{err}")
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
    import reference_link
    reference_model.SAMPLES_DIR = samples_dir
    impls = {
        "lex": reference_lex,
        "syntax": reference_syntax,
        "model": reference_model,
        "check": reference_check,
        "db": reference_db,
        "library": reference_library,
        "link": reference_link,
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
            elif layer == "link":
                try:
                    got, before, after = reference_link.execute_with_state(cap, case["input"])
                except reference_link.CaseStateError as err:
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
            if same and layer == "link":
                msg = reference_link.verify_post_state(cap, case["input"], got, before, after)
                if msg is not None:
                    report(case["id"], f"执行后运行状态与返回结果不一致：{msg}")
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


def check_sample_plans(samples_dir):
    """将 samples.json（12 个类型）与 goal.json（6 个类型）依次导入定稿后，对全部 18 个 @1 类型核对链接与执行计划。"""
    import copy
    import reference_library as LIB
    import reference_link as RL
    import reference_model as M
    M.SAMPLES_DIR = samples_dir
    lib = LIB.Library()
    for name in ("samples.json", "goal.json"):
        with open(os.path.join(samples_dir, name), encoding="utf-8") as fh:
            pkg = json.load(fh, object_pairs_hook=OrderedDict)
        prev = lib.import_preview({"package": pkg})
        if "ok" not in prev or prev["ok"].get("valid") is not True:
            report(name, f"样例包导入预览失败：{prev}")
            return 0
        imp = lib.import_confirm({"package": pkg, "preview": prev["ok"]})
        if "ok" not in imp or imp["ok"].get("valid") is not True:
            report(name, f"样例包导入确认失败：{imp}")
            return 0
        fin = lib.finalize({"design": pkg["design"]["name"]})
        if "ok" not in fin or fin["ok"].get("finalized") is not True:
            report(name, f"样例包定稿失败：{fin}")
            return 0

    lib_snap = lib.export_state()
    base_state = {
        "finalized": copy.deepcopy(lib_snap["finalized"]),
        "designs": copy.deepcopy(lib_snap["designs"]),
    }
    checked = 0
    for entry in sorted(lib_snap["finalized"], key=lambda e: (e["identifier"], e["version"])):
        entry_type = f"{entry['identifier']}@{entry['version']}"
        chk_inp = {"state": copy.deepcopy(base_state), "entry_type": entry_type}
        chk_res, chk_before, chk_after = RL.execute_with_state("link.check", chk_inp)
        if "ok" not in chk_res or chk_res["ok"].get("linked") is not True:
            report(entry_type, f"样例 link.check 未通过：{chk_res}")
            continue
        chk_msg = RL.verify_post_state("link.check", chk_inp, chk_res, chk_before, chk_after)
        if chk_msg is not None:
            report(entry_type, f"样例 link.check 后状态不一致：{chk_msg}")
            continue

        prep_inp = {"state": copy.deepcopy(base_state), "stage": "sample_stage", "entry_type": entry_type}
        prep_res, prep_before, prep_after = RL.execute_with_state("link.prepare_execution", prep_inp)
        if "ok" not in prep_res or prep_res["ok"].get("linked") is not True:
            report(entry_type, f"样例 link.prepare_execution 未通过：{prep_res}")
            continue
        try:
            canon_plan = RL.validate_plan_snapshot(prep_res["ok"]["plan"], strict_key_order=True)
        except RL.CaseStateError as err:
            report(entry_type, f"样例 baton-plan/1 结构或键序校验失败：{err}")
            continue
        if canon_plan != prep_res["ok"]["plan"]:
            report(entry_type, "样例 baton-plan/1 规范化前后不一致")
            continue
        if prep_res["ok"]["plan"]["static_types"] != chk_res["ok"]["dependencies"]:
            report(entry_type, "样例 plan.static_types 与 link.check.dependencies 不一致")
            continue
        prep_msg = RL.verify_post_state("link.prepare_execution", prep_inp, prep_res, prep_before, prep_after)
        if prep_msg is not None:
            report(entry_type, f"样例 link.prepare_execution 后状态不一致：{prep_msg}")
            continue

        saved_state = {
            "finalized": prep_after["library"]["finalized"],
            "designs": prep_after["library"]["designs"],
            "allocated_ids": prep_after["allocated_ids"],
            "executions": prep_after["executions"],
        }
        get_inp = {"state": saved_state, "execution_id": prep_res["ok"]["execution"]["execution_id"]}
        get_res, get_before, get_after = RL.execute_with_state("link.get_plan", get_inp)
        if ("ok" not in get_res
                or get_res["ok"]["execution"] != prep_res["ok"]["execution"]
                or get_res["ok"]["plan"] != prep_res["ok"]["plan"]):
            report(entry_type, f"样例 link.get_plan 读回与写入快照不一致：{get_res}")
            continue
        get_msg = RL.verify_post_state("link.get_plan", get_inp, get_res, get_before, get_after)
        if get_msg is not None:
            report(entry_type, f"样例 link.get_plan 后状态不一致：{get_msg}")
            continue
        checked += 1
    if checked != 18:
        report("samples", f"已定稿样例类型数量应为 18，实际通过 {checked}")
    return checked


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
        print(f"样例链接与执行计划：{check_sample_plans(samples_dir)} 个已定稿类型全部核对")
    if problems:
        print("\n".join(problems))
        sys.exit(1)
    print("全部通过")


if __name__ == "__main__":
    main()
