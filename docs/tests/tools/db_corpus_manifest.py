#!/usr/bin/env python3
"""生成或核对计划 2.2 全仓库合法格式类型包存储往返预期清单（设计核对脚本，非产品代码）。

收集范围（与 Java 侧 JdbcTypeCatalogCorpusRoundtripTest 完全同源）：
  1. docs/design/types/ 下三份样例：sample:builtin.json、sample:samples.json、sample:goal.json
  2. TC-MODEL.json 中 model.roundtrip 格式合法的全部用例
  3. TC-S-STRUCT.json、TC-S-ARG.json、TC-S-EXPR.json、TC-X.json 中格式合法的全部设计包（连同其 finalized）

用法：
  生成清单：
    python3 docs/tests/tools/db_corpus_manifest.py server/src/test/resources/lang docs/design/types \
      --write server/src/test/resources/lang/db-corpus-expected.tsv
  核对清单最新：
    python3 docs/tests/tools/db_corpus_manifest.py server/src/test/resources/lang docs/design/types \
      --check server/src/test/resources/lang/db-corpus-expected.tsv
"""
from collections import OrderedDict
import json
import os
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import reference_db as DB  # noqa: E402
import reference_model as M  # noqa: E402

SAMPLE_FILES = ("builtin.json", "samples.json", "goal.json")
CHECK_GROUPS = ("TC-S-STRUCT", "TC-S-ARG", "TC-S-EXPR", "TC-X")
ALLOWED_OUTCOMES = ("OK", "REFERENCE_UNRESOLVED", "STORAGE_CONFLICT")


def _is_format_valid_input(inp):
    """判断输入包（及可选 finalized）是否通过第 1 步格式检查。"""
    try:
        pkg = M.parse(M.input_text(inp))
        M.read(pkg)
        if pkg["package"] == "内置" and "finalized" in inp:
            return False
        if "finalized" in inp:
            fin = inp["finalized"]
            if not isinstance(fin, list) or len(fin) == 0:
                return False
            for entry in fin:
                DB.validate_finalized_entry(entry, require_upgrade_reason=False)
        return True
    except M.Bad:
        return False


def _verify_ok_roundtrip(source_id, inp):
    """对参考实现返回 ok 的条目，核对包写出文本及（若有）finalized 还原文本均逐字一致。"""
    pkg = M.parse(M.input_text(inp))
    M.read(pkg)
    expected_pkg_text = M.write(pkg)

    res = DB.db_roundtrip(inp)
    if "ok" not in res:
        raise AssertionError(f"{source_id}: 预期 ok，实际 {res}")
    if res["ok"]["text"] != expected_pkg_text:
        raise AssertionError(f"{source_id}: 包往返写出文本与存入前规范文本不一致")

    has_fin = "finalized" in inp
    if has_fin:
        validated_fin = [DB.validate_finalized_entry(e, require_upgrade_reason=False) for e in inp["finalized"]]
        expected_fin_objs = [DB.canon_finalized_entry(ve) for ve in validated_fin]
        expected_fin_text = json.dumps(expected_fin_objs, ensure_ascii=False, indent=2) + "\n"

        conn = DB._open_with_builtin()
        vids = [DB.store_finalized_db(conn, ve) for ve in validated_fin]
        DB.store_design_db(conn, pkg)
        restored_fin_objs = [DB.load_finalized_db(conn, vid) for vid in vids]
        restored_fin_text = json.dumps(restored_fin_objs, ensure_ascii=False, indent=2) + "\n"
        if restored_fin_text != expected_fin_text:
            raise AssertionError(f"{source_id}: finalized 还原写出文本与存入前规范文本不一致")
    return has_fin


def collect_expected(case_dir, samples_dir):
    M.SAMPLES_DIR = samples_dir
    rows = []
    counts = {k: 0 for k in ALLOWED_OUTCOMES}
    ok_with_finalized = 0

    def evaluate(source_id, inp):
        nonlocal ok_with_finalized
        res = DB.db_roundtrip(inp)
        if "ok" in res:
            if _verify_ok_roundtrip(source_id, inp):
                ok_with_finalized += 1
            outcome = "OK"
        else:
            err = res.get("error", "")
            if err not in ("REFERENCE_UNRESOLVED", "STORAGE_CONFLICT"):
                raise AssertionError(f"{source_id}: 格式合法输入得到了预期外的错误码: {res}")
            outcome = err
        counts[outcome] += 1
        rows.append((source_id, outcome))

    # 1. 三份样例文件
    for sample_name in SAMPLE_FILES:
        inp = OrderedDict([("sample", sample_name)])
        if not _is_format_valid_input(inp):
            raise AssertionError(f"样例文件格式不合法: {sample_name}")
        evaluate(f"sample:{sample_name}", inp)

    # 2. TC-MODEL 中格式合法的包
    tc_model_path = os.path.join(case_dir, "TC-MODEL.json")
    with open(tc_model_path, encoding="utf-8") as fh:
        tc_model = json.load(fh, object_pairs_hook=OrderedDict)
    for case in tc_model["cases"]:
        if case["capability"] != "model.roundtrip":
            continue
        inp = case["input"]
        if isinstance(inp, dict) and _is_format_valid_input(inp):
            evaluate(case["id"], inp)

    # 3. 四个静态检查用例组中格式合法的设计包（连同其 finalized）
    for group_name in CHECK_GROUPS:
        group_path = os.path.join(case_dir, f"{group_name}.json")
        with open(group_path, encoding="utf-8") as fh:
            group_data = json.load(fh, object_pairs_hook=OrderedDict)
        for case in group_data["cases"]:
            raw_inp = case["input"]
            if not isinstance(raw_inp, dict):
                continue
            inp = OrderedDict()
            for k in ("sample", "package", "text", "finalized"):
                if k in raw_inp:
                    inp[k] = raw_inp[k]
            if _is_format_valid_input(inp):
                evaluate(case["id"], inp)

    lines = ["# source_id\toutcome"] + [f"{sid}\t{out}" for sid, out in rows]
    content = "\n".join(lines) + "\n"
    return content, len(rows), counts, ok_with_finalized


def main():
    args = sys.argv[1:]
    if len(args) != 4 or args[2] not in ("--write", "--check"):
        sys.stderr.write(
            "用法: python3 db_corpus_manifest.py <用例目录> <样例目录> (--write | --check) <清单文件>\n"
        )
        sys.exit(2)

    case_dir, samples_dir, mode, manifest_path = args
    content, total, counts, ok_with_fin = collect_expected(case_dir, samples_dir)
    summary = (
        f"语料合计 {total} 份：OK={counts['OK']}（其中带 finalized={ok_with_fin}），"
        f"REFERENCE_UNRESOLVED={counts['REFERENCE_UNRESOLVED']}，"
        f"STORAGE_CONFLICT={counts['STORAGE_CONFLICT']}"
    )

    if mode == "--write":
        with open(manifest_path, "w", encoding="utf-8") as fh:
            fh.write(content)
        print(summary)
        print(f"已写入 {manifest_path}")
        return

    if not os.path.isfile(manifest_path):
        sys.stderr.write(f"找不到预期清单文件: {manifest_path}\n")
        sys.exit(1)
    with open(manifest_path, encoding="utf-8") as fh:
        existing = fh.read()
    if existing != content:
        sys.stderr.write(f"预期清单与参考实现当前输出不一致，请用 --write 重新生成: {manifest_path}\n")
        sys.exit(1)
    print(summary)
    print("预期清单核对通过")


if __name__ == "__main__":
    main()
