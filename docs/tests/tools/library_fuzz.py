#!/usr/bin/env python3
"""版本与级联规则的小规模随机推演核对工具（设计阶段的核对脚本，不是产品代码）。

用法：
  python3 docs/tests/tools/library_fuzz.py [--seed 20261211] [--scenarios 3000]
  python3 docs/tests/tools/library_fuzz.py --scenarios 35 --export-ops server/src/test/resources/lang/library-ops-replay.jsonl
  python3 docs/tests/tools/library_fuzz.py --export-cascade-failed server/src/test/resources/lang/library-ops-replay-cascade-failed.jsonl
  python3 docs/tests/tools/library_fuzz.py --check server/src/test/resources/lang/library-ops-replay.jsonl

导出模式：
  - --export-ops：在同一随机推演里，把全部九种类型库操作中
    返回 ok 的每一次调用，连同完整的前置 state 和参考实现的结果，写成紧凑的 JSON Lines（每行 {id, capability, input, expect}），
    供 Java 实现逐条回放（结果与操作后的库状态都要一致）。导出小场景子集时不检查关键路径是否都走到。
  - --export-cascade-failed：从默认 3000 个场景中挑出结果含“检查不通过”的全部定稿（library.finalize）与预演（library.preview）调用，
    按 REPLAY-CF-0001 起编号单独导出为紧凑 JSON Lines；同时照常检查全部不变式与 8 条关键路径覆盖。
  默认无导出参数时的输出与行为不变。
核对模式（--check）：用参考实现重算回放文件里的每一条，结果与 expect 一致、后状态核对通过。

固定随机种子，生成 3–8 个类型的小规模类型库（覆盖菱形依赖、跨层设计、直接写旧版本的草稿、
写成后下层又出新版本的草稿、其他设计持有草稿、级联设计及修复/删除/放弃、以落后类型最新版本为底稿新建草稿、
参数类型、表达式类型字面量、不再推荐标记等情形），在每一步操作上核对不变式：
  a. 定稿、预演（及所有操作）不抛异常（生成器只生成合规前置状态）；
  b. 每次定稿成功后，已定稿类型的依赖关系图（节点为类型、取各类型最新定稿版本 V2 引用）无环（含自环）；
  c. 级联结果中“已升级”“检查不通过”的 causes 都非空，且其直接或间接下层均无本次级联受阻项；
  d1. 本次调用中出了新版本的每个类型，若不在本次级联结果的“已有草稿”“检查不通过”“等待”之列，
      它的最新版本只引用各下层类型的最新版本；
  d2. 每次操作（任何操作，不只是定稿）之后，
      落后的类型集合 ⊆ 操作前落后的类型 ∪ 本次级联结果中“已有草稿”“检查不通过”“等待”的类型；
  e. 每个已定稿类型的最新版本满足 V6；
  f. 预演的结果与定稿相同，预演前后状态不变，且每次操作的 verify_post_state 通过；
  g1. 级联结果为“已升级”或“检查不通过”的项，causes 恰好等于底稿中被替换掉版本号的下层的新版本
      （底稿 = 该类型处理前的最新定稿版本，本设计刚定稿的取 versions 中的那条）；
  g2. 级联“检查不通过”的报错中没有 V3（3.4 已把版本号都换成最新，不可能违反 V3）；
  g3. “已升级”的项沿用底稿的“不再推荐”标记；“自身修改”的版本不带该标记；级联设计中的草稿定稿时沿用底稿的标记；
  g4. 级联设计中的级联草稿定稿时，upgrade_reason 为“级联”，causes 等于定稿前该设计记下的 cascade_causes；
  g5. 本次新出的、且不在受阻之列的每个版本，用 check.design 对照定稿后的状态重新检查，结果没有报错。

判断“落后”及提取类型依赖时不调用参考实现的依赖提取函数，由本脚本独立扫描字段类型、参数类型与校验表达式（跳过双引号内的文本）。
同时统计并强制要求全部 8 条关键路径（含 V3 拒绝的两类细分）均被走到（任一项为 0 则报错退出）。
"""
from collections import OrderedDict
import argparse
import copy
import json
import os
import random
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import reference_check as C  # noqa: E402
import reference_db as DB  # noqa: E402
import reference_library as LIB  # noqa: E402
import reference_model as M  # noqa: E402

REPO_ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
M.SAMPLES_DIR = os.path.join(REPO_ROOT, "docs", "design", "types")
_BUILTIN_NAMES = DB.load_builtin_names()
DB.load_builtin_names = lambda: set(_BUILTIN_NAMES)
with open(os.path.join(M.SAMPLES_DIR, "builtin.json"), encoding="utf-8") as _bfh:
    _BUILTIN_PKG = json.load(_bfh)

# 加速参考实现中每次 check() 重复读盘 builtin.json（语义与原函数逐字等价）
def _cached_check(inp):
    try:
        pkg = M.parse(M.input_text(inp))
        M.read(pkg)
        if pkg["package"] != "设计":
            return {"error": "FORMAT_VALUE_INVALID"}
    except M.Bad as b:
        return {"error": b.code}
    c = C.Checker(pkg, inp.get("finalized", []), _BUILTIN_PKG)
    for t in pkg["types"]:
        c.check_type(t)
    C._cycles(c)
    C._byref(c)
    C._versions(c)
    return {"ok": {"errors": sorted(c.errors, key=lambda e: (e["rule"], e["at"]))}}


C.check = _cached_check
C.CAPABILITIES["check.design"] = _cached_check

BLOCKED_RESULTS = ("已有草稿", "检查不通过", "等待")


def _parse_static_type_token(tok):
    """若 tok 是静态类型名 def/ns/name 或 def/ns/name@ver（非 def/core/），返回 (name, ver_or_None)，否则返回 None。"""
    if not tok.startswith("def/") or tok.startswith("def/core/"):
        return None
    if "@" in tok:
        base, ver_s = tok.split("@", 1)
        if not ver_s or not ver_s.isascii() or not ver_s.isdigit() or ver_s.startswith("0"):
            return None
        ver = int(ver_s)
    else:
        base, ver = tok, None
    segs = base.split("/")
    if len(segs) < 3 or segs[0] != "def":
        return None
    for seg in segs[1:]:
        if not seg or not ("a" <= seg[0] <= "z"):
            return None
        if not all(("a" <= ch <= "z") or ("0" <= ch <= "9") or ch == "_" for ch in seg):
            return None
    return (base, ver)


def scan_expr_static_refs(expr_text):
    """独立扫描表达式中的静态类型字面量，跳过双引号内的文本字面量。"""
    out = []
    in_quote = False
    i = 0
    n = len(expr_text)
    while i < n:
        ch = expr_text[i]
        if ch == '"':
            in_quote = not in_quote
            i += 1
            continue
        if not in_quote and expr_text.startswith("def/", i) and (i == 0 or expr_text[i - 1] in " ("):
            j = i
            while j < n and expr_text[j] not in ' )"':
                j += 1
            parsed = _parse_static_type_token(expr_text[i:j])
            if parsed is not None:
                out.append(parsed)
            i = j
            continue
        i += 1
    return out


def extract_deps_independent(entry):
    """独立从字段类型、参数类型与表达式校验中提取静态类型引用 [(name, ver_or_None)]，不调用参考实现。"""
    deps = []
    for p in entry.get("params", []):
        parsed = _parse_static_type_token(p.get("type", ""))
        if parsed is not None:
            deps.append(parsed)
    for f in entry.get("fields", []):
        ty = f.get("type", "")
        if ty and not ty.startswith("{"):
            parsed = _parse_static_type_token(ty)
            if parsed is not None:
                deps.append(parsed)
        for fc in f.get("field_checks", []):
            if fc.get("form") == "表达式":
                deps.extend(scan_expr_static_refs(fc.get("content", "")))
    for tc in entry.get("type_checks", []):
        if tc.get("form") == "表达式":
            deps.extend(scan_expr_static_refs(tc.get("content", "")))
    return deps


def latest_finalized_map(state):
    latest = {}
    for e in state.get("finalized", []):
        ident = e["identifier"]
        if ident not in latest or e["version"] > latest[ident]["version"]:
            latest[ident] = e
    return latest


def lagging_types(state):
    """落后的定义：某类型最新版本中 V2 记下的某个版本号，低于该下层类型的最新定稿版本（独立扫描提取）。"""
    latest = latest_finalized_map(state)
    lag = set()
    for ident, e in latest.items():
        for dep_name, dep_ver in extract_deps_independent(e):
            if dep_name in latest and dep_ver is not None and dep_ver < latest[dep_name]["version"]:
                lag.add(ident)
                break
    return lag


def check_invariant_b_acyclic(state):
    """不变式 b：已定稿类型的依赖关系图（各类型取最新定稿版本中 V2 记下的引用，不看版本号）无环（含自环）。"""
    latest = latest_finalized_map(state)
    adj = {
        ident: {name for name, _ in extract_deps_independent(e) if name in latest}
        for ident, e in latest.items()
    }
    WHITE, GRAY, BLACK = 0, 1, 2
    color = {u: WHITE for u in adj}
    for start in sorted(adj):
        if color[start] != WHITE:
            continue
        stack = [(start, iter(sorted(adj[start])))]
        color[start] = GRAY
        while stack:
            u, it = stack[-1]
            try:
                v = next(it)
                if color[v] == GRAY:
                    return f"已定稿类型依赖关系图存在环：{u} -> {v}"
                if color[v] == WHITE:
                    color[v] = GRAY
                    stack.append((v, iter(sorted(adj[v]))))
            except StopIteration:
                color[u] = BLACK
                stack.pop()
    return None


def check_invariant_c_cascade(state_after, cascade):
    """不变式 c：级联结果中“已升级”“检查不通过”的 causes 都非空，且不会跨越受阻下层向上升级。"""
    for item in cascade:
        if item["result"] in ("已升级", "检查不通过"):
            if not item.get("causes"):
                return f"级联结果 causes 为空：{item}"
    blocked = {item["identifier"] for item in cascade if item["result"] in BLOCKED_RESULTS}
    if blocked:
        latest = latest_finalized_map(state_after)
        adj = {
            ident: {name for name, _ in extract_deps_independent(e) if name in latest}
            for ident, e in latest.items()
        }

        def reaches_blocked(u):
            seen, stack = set(), list(adj.get(u, ()))
            while stack:
                n = stack.pop()
                if n in blocked:
                    return n
                if n in seen:
                    continue
                seen.add(n)
                stack.extend(adj.get(n, ()))
            return None

        for item in cascade:
            if item["result"] in ("已升级", "检查不通过"):
                b = reaches_blocked(item["identifier"])
                if b is not None:
                    return f"级联中 {item['identifier']} 依赖受阻下层 {b} 却未记等待，实际为 {item['result']}"
    return None


def check_invariant_e_v6(state):
    """不变式 e：每个已定稿类型的最新版本整棵依赖树满足 V6。"""
    finals = {(e["identifier"], e["version"]): e for e in state.get("finalized", [])}
    latest = latest_finalized_map(state)

    def walk(ident, ver, seen):
        if (ident, ver) in seen:
            return
        seen.add((ident, ver))
        e = finals[(ident, ver)]
        for dep_name, dep_ver in extract_deps_independent(e):
            if dep_ver is None or (dep_name, dep_ver) not in finals:
                raise AssertionError(f"已定稿版本含非法下层引用：{ident}@{ver} -> {dep_name}@{dep_ver}")
            walk(dep_name, dep_ver, seen)

    for ident in sorted(latest):
        ver = latest[ident]["version"]
        seen = set()
        walk(ident, ver, seen)
        by_type = {}
        for n, v in seen:
            by_type.setdefault(n, set()).add(v)
        bad = {n: sorted(vs) for n, vs in by_type.items() if len(vs) > 1}
        if bad:
            return f"{ident}@{ver} 违反 V6：{bad}"
    return None


def check_invariants_g(fin_before, design_snapshot, fin_res, fin_after, newly_ids, blocked_ids):
    """核对新增不变式 g1–g5；违反时返回 (不变式编号, 说明)，全部满足返回 None。"""
    latest_before = latest_finalized_map(fin_before)
    latest_after = latest_finalized_map(fin_after)
    fin_after_by_key = {(e["identifier"], e["version"]): e for e in fin_after.get("finalized", [])}
    versions_out = fin_res["ok"]["versions"]
    cascade = fin_res["ok"]["cascade"]
    cc_before = design_snapshot.get("cascade_causes", {})

    # g4 与 g3（本设计定稿版本部分）
    for v in versions_out:
        ident, ver = v["identifier"], v["version"]
        fin_v = fin_after_by_key.get((ident, ver))
        if fin_v is None:
            return ("g4", f"新定稿版本未写入状态：{ident}@{ver}")
        if ident in cc_before:
            exp_cc = list(cc_before[ident])
            if v.get("upgrade_reason") != "级联" or v.get("causes") != exp_cc:
                return ("g4", f"级联草稿 {ident}@{ver} 定稿结果的 upgrade_reason 或 causes 与 cascade_causes 不一致")
            if fin_v.get("upgrade_reason") != "级联" or fin_v.get("causes") != exp_cc:
                return ("g4", f"级联草稿 {ident}@{ver} 写入状态的 upgrade_reason 或 causes 与 cascade_causes 不一致")
            base_dep = bool(latest_before.get(ident, {}).get("deprecated"))
            if bool(v.get("deprecated")) != base_dep or bool(fin_v.get("deprecated")) != base_dep:
                return ("g3", f"级联设计中的草稿 {ident}@{ver} 定稿未沿用底稿不再推荐标记（底稿={base_dep}）")
        else:
            if v.get("upgrade_reason") != "自身修改" or "causes" in v:
                return ("g4", f"非级联草稿 {ident}@{ver} 的 upgrade_reason 应为自身修改且不带 causes")
            if v.get("deprecated") or fin_v.get("deprecated"):
                return ("g3", f"自身修改的版本 {ident}@{ver} 不应带不再推荐标记")

    # g1、g2、g3（级联部分）
    running_latest = dict(latest_before)
    for v in versions_out:
        running_latest[v["identifier"]] = fin_after_by_key[(v["identifier"], v["version"])]

    for item in cascade:
        u = item["identifier"]
        r_kind = item["result"]
        if r_kind in ("已升级", "检查不通过"):
            base = running_latest.get(u)
            if base is None:
                return ("g1", f"级联项 {u} 缺少处理前的最新定稿底稿")
            exp_causes = sorted(
                {
                    f"{dep_name}@{running_latest[dep_name]['version']}"
                    for dep_name, dep_ver in extract_deps_independent(base)
                    if dep_ver is not None and dep_name in running_latest and dep_ver < running_latest[dep_name]["version"]
                },
                key=lambda s: s.split("@")[0],
            )
            if item.get("causes") != exp_causes:
                return (
                    "g1",
                    f"级联项 {u}（{r_kind}）的 causes 与底稿实际替换的下层新版本不符："
                    f"期望 {exp_causes}，实际 {item.get('causes')}",
                )
            if r_kind == "检查不通过":
                if any(e.get("rule") == "V3" for e in item.get("errors", [])):
                    return ("g2", f"级联检查不通过项 {u} 的报错中含有 V3：{item.get('errors')}")
            else:
                fin_u = fin_after_by_key.get((u, item["version"]))
                if fin_u is None or fin_u.get("causes") != exp_causes:
                    return ("g1", f"级联已升级项 {u}@{item['version']} 写入状态的 causes 不符")
                base_dep = bool(base.get("deprecated"))
                if bool(item.get("deprecated")) != base_dep or bool(fin_u.get("deprecated")) != base_dep:
                    return ("g3", f"级联已升级项 {u}@{item['version']} 未沿用底稿不再推荐标记（底稿={base_dep}）")
                running_latest[u] = fin_u

    # g5：本次新出的、且不在受阻之列的每个版本，用 check.design 对照定稿后的状态重新检查，结果无报错
    produced_ids = newly_ids | {c["identifier"] for c in cascade if c["result"] == "已升级"}
    for ident in sorted(produced_ids - blocked_ids):
        ver_entry = latest_after[ident]
        pure_e = {k: copy.deepcopy(val) for k, val in ver_entry.items() if k not in DB.FINALIZED_META_KEYS}
        chk_pkg = {
            "format": "baton-types/2",
            "language_version": "9.15",
            "package": "设计",
            "design": {"name": "推演复核"},
            "types": [pure_e],
        }
        chk_res = C.check({"package": chk_pkg, "finalized": copy.deepcopy(fin_after["finalized"])})
        if "ok" not in chk_res or chk_res["ok"]["errors"]:
            return ("g5", f"新出未受阻版本 {ident}@{ver_entry['version']} 对照定稿后状态重新检查报错：{chk_res}")
    return None


def upgrade_entry_refs_to_latest(entry, latest):
    """把草稿条目中所有指向外部已定稿类型的过时版本号改为当前最新版本号。"""
    replace_map = {}
    for dep_name, dep_ver in extract_deps_independent(entry):
        if dep_ver is not None and dep_name in latest and dep_ver < latest[dep_name]["version"]:
            replace_map[f"{dep_name}@{dep_ver}"] = latest[dep_name]["version"]
    return LIB._rewrite_entry_versions(entry, replace_map) if replace_map else copy.deepcopy(entry)


def classify_non_latest_external_refs(design_obj, state, draft_write_latest):
    """检查设计草稿中是否含有非最新外部版本引用，并按各草稿写出那一刻是否已经过时区分来源。
    返回 (had_non_latest, already_outdated_at_write)。
    """
    latest = latest_finalized_map(state)
    fin_keys = {(e["identifier"], e["version"]) for e in state.get("finalized", [])}
    draft_ids = {t["identifier"] for t in design_obj.get("types", [])}
    outdated_flags = []
    for t in design_obj.get("types", []):
        w_lat = draft_write_latest.get((design_obj["name"], t["identifier"]), {})
        for dep_name, dep_ver in extract_deps_independent(t):
            if dep_ver is not None and dep_name not in draft_ids and (dep_name, dep_ver) in fin_keys:
                if dep_ver < latest[dep_name]["version"]:
                    outdated_flags.append(dep_ver < w_lat.get(dep_name, 0))
    return (bool(outdated_flags), any(outdated_flags))


def count_self_skipped_in_cascade(newly_finalized_ids, state_after, cascade):
    """统计本设计刚定稿的类型中，进入级联范围（直接或间接用到本次新定稿类型）但在第 3 步因无过时引用被跳过的个数。"""
    latest = latest_finalized_map(state_after)
    direct_deps = {
        ident: {name for name, _ in extract_deps_independent(entry)}
        for ident, entry in latest.items()
    }

    def uses_new(u, visiting=None):
        if visiting is None:
            visiting = set()
        if u in visiting:
            return False
        visiting.add(u)
        for dep in direct_deps.get(u, ()):
            if dep in newly_finalized_ids:
                return True
            if dep in latest and uses_new(dep, visiting):
                return True
        return False

    in_cascade = {item["identifier"] for item in cascade}
    return sum(1 for u in newly_finalized_ids if u in latest and uses_new(u) and u not in in_cascade)


def build_type_entry(ident, tag, val_type, field_deps, param_dep=None, expr_lit=None, num_check_field=None):
    """构造语法与库表约束均合规的类型草稿条目（覆盖字段类型、参数类型、表达式类型字面量、数值比较校验）。"""
    entry = {
        "identifier": ident,
        "name": f"名_{ident.split('/')[-1]}_{tag}",
    }
    if param_dep is not None:
        entry["params"] = [
            {
                "identifier": "p1",
                "name": "依据一",
                "quantity": "可选",
                "type": param_dep,
            }
        ]
    fields = [
        {
            "identifier": "val",
            "name": "本值",
            "quantity": "必填",
            "type": val_type,
            "description": f"说明_{tag}",
        }
    ]
    slots = ["{val}"]
    for i, dep_ref in enumerate(field_deps, 1):
        fid = f"d{i}"
        fields.append({
            "identifier": fid,
            "name": f"下层{i}",
            "quantity": "必填",
            "type": dep_ref,
        })
        slots.append(f"{{{fid}}}")
    entry["sentence"] = "，".join(slots) + "。"
    entry["fields"] = fields

    tchecks = []
    if param_dep is not None:
        tchecks.append({
            "scope": "本身",
            "form": "表达式",
            "content": "{$p1} 为空 或 {$p1} 不为空",
        })
    if num_check_field is not None:
        tchecks.append({
            "scope": "本身",
            "form": "表达式",
            "content": f"{{{num_check_field}.val}} 不高于 100",
        })
    if expr_lit is not None:
        tchecks.append({
            "scope": "本身",
            "form": "表达式",
            "content": f"{{val}} 不属于 {expr_lit}",
        })
    if tchecks:
        entry["type_checks"] = tchecks
    return entry


REPLAY_CAPABILITIES = (
    "library.create_design",
    "library.abandon_design",
    "library.create_draft",
    "library.save_draft",
    "library.delete_draft",
    "library.finalize",
    "library.preview",
    "library.deprecate",
    "library.delete_version",
)


def run_fuzz(seed=20261211, num_scenarios=3000, export_ops=None, export_cascade_failed=None):
    rng = random.Random(seed)
    stats = {
        "scenarios": num_scenarios,
        "ops": 0,
        "finalize_calls": 0,
        "finalized_true": 0,
        "finalized_false": 0,
    }
    path_counts = OrderedDict([
        ("因写了非最新版本被V3拒绝", 0),
        ("已有草稿", 0),
        ("等待", 0),
        ("检查不通过", 0),
        ("本设计刚定稿而跳过", 0),
        ("已升级且causes不止一条", 0),
        ("草稿删除或设计放弃时该类型正处于落后", 0),
        ("以落后类型的最新版本为底稿新建草稿", 0),
    ])
    v3_sub_counts = {"直接写旧版本": 0, "写成后下层又出新版本": 0}
    violations = []
    draft_write_latest = {}

    def exec_op(sc, rd, cap, inp):
        """执行任意库操作并立即核对不变式 a、f（verify_post_state）与 d2（不悄悄丢失升级）。"""
        stats["ops"] += 1
        lag_before = lagging_types(inp.get("state", {}))
        try:
            res, before, after = LIB.execute_with_state(cap, copy.deepcopy(inp))
        except Exception as exc:
            violations.append(("a", sc, rd, f"{cap} 抛异常：{exc!r}", inp, None))
            return None, None, None
        post_err = LIB.verify_post_state(cap, inp, res, before, after)
        if post_err:
            violations.append(("f", sc, rd, f"{cap} verify_post_state 失败：{post_err}", inp, res))
            return None, None, None
        if export_ops is not None and cap in REPLAY_CAPABILITIES and "ok" in res:
            export_ops.append(OrderedDict([
                ("id", f"REPLAY-{len(export_ops) + 1:04d}"),
                ("capability", cap),
                ("input", copy.deepcopy(inp)),
                ("expect", copy.deepcopy(res)),
            ]))
        if (export_cascade_failed is not None
                and cap in ("library.preview", "library.finalize")
                and "ok" in res
                and res["ok"].get("finalized") is True
                and any(item.get("result") == "检查不通过" for item in res["ok"].get("cascade", []))):
            export_cascade_failed.append(OrderedDict([
                ("id", f"REPLAY-CF-{len(export_cascade_failed) + 1:04d}"),
                ("capability", cap),
                ("input", copy.deepcopy(inp)),
                ("expect", copy.deepcopy(res)),
            ]))
        lag_after = lagging_types(after)
        blocked = set()
        if cap == "library.finalize" and "ok" in res and res["ok"]["finalized"]:
            blocked = {c["identifier"] for c in res["ok"]["cascade"] if c["result"] in BLOCKED_RESULTS}
        if not (lag_after <= (lag_before | blocked)):
            leaked = sorted(lag_after - (lag_before | blocked))
            violations.append(("d2", sc, rd, f"{cap} 后出现未受阻的新增落后类型：{leaked}", inp, res))
            return None, None, None
        if "ok" in res and cap != "library.preview":
            lat_vers = {k: e["version"] for k, e in latest_finalized_map(after).items()}
            if cap == "library.create_draft":
                ident = inp["identifier"] if "identifier" in inp else inp["entry"]["identifier"]
                draft_write_latest[(inp["design"], ident)] = lat_vers
            elif cap == "library.save_draft":
                draft_write_latest[(inp["design"], inp["entry"]["identifier"])] = lat_vers
            elif cap == "library.delete_draft":
                draft_write_latest.pop((inp["design"], inp["identifier"]), None)
            elif cap == "library.abandon_design":
                for k in [k for k in draft_write_latest if k[0] == inp["design"]]:
                    draft_write_latest.pop(k, None)
            elif cap == "library.finalize" and res["ok"]["finalized"]:
                for k in [k for k in draft_write_latest if k[0] == inp["design"]]:
                    draft_write_latest.pop(k, None)
                cd_name = res["ok"].get("cascade_design")
                if cd_name:
                    cd_obj = next(d for d in after["designs"] if d["name"] == cd_name)
                    for t in cd_obj.get("types", []):
                        draft_write_latest[(cd_name, t["identifier"])] = lat_vers
        return res, before, after

    for sc in range(num_scenarios):
        if violations:
            break
        n_types = rng.randint(3, 8)
        type_names = [f"def/fz/t{i}" for i in range(n_types)]
        state = {"finalized": [], "designs": []}
        draft_write_latest.clear()

        # 1. 初始化分层 DAG（含菱形依赖、参数类型、表达式类型字面量、数值上层校验）
        n_init = rng.randint(3, n_types)
        init_types = []
        val_kind = {}
        has_param = {}
        for i in range(n_init):
            tname = type_names[i]
            vk = "def/core/number" if (i == 0 or rng.random() < 0.55) else "def/core/text"
            val_kind[tname] = vk
            lower = type_names[:i]
            # 鼓励菱形与多下层依赖（便于覆盖多 causes、等待与检查不通过）
            k_pick = min(len(lower), rng.choice([1, 2, 2, 3])) if lower else 0
            chosen = rng.sample(lower, k_pick) if k_pick else []
            p_dep = rng.choice(lower) if (lower and rng.random() < 0.15) else None
            has_param[tname] = p_dep is not None
            field_chosen = [d for d in chosen if not has_param.get(d, False)]
            num_chk = None
            num_cands = [idx + 1 for idx, d in enumerate(field_chosen) if val_kind[d] == "def/core/number"]
            if num_cands and rng.random() < 0.45:
                num_chk = f"d{rng.choice(num_cands)}"
            expr_lit = rng.choice(lower) if (lower and rng.random() < 0.25) else None
            init_types.append(
                build_type_entry(tname, "v1", vk, field_chosen, param_dep=p_dep,
                                 expr_lit=expr_lit, num_check_field=num_chk)
            )

        res0, _, state = exec_op(sc, -1, "library.create_design", {"state": state, "name": "初始化"})
        if violations:
            break
        for entry in init_types:
            _, _, state = exec_op(
                sc, -1, "library.create_draft", {"state": state, "design": "初始化", "entry": entry}
            )
            if violations:
                break
        if violations:
            break
        res_init, _, state = exec_op(sc, -1, "library.finalize", {"state": state, "design": "初始化"})
        if violations:
            break
        assert "ok" in res_init and res_init["ok"]["finalized"], res_init

        # 2. 多轮演化（3–6 轮）
        n_rounds = rng.randint(3, 6)
        for rd in range(n_rounds):
            if violations:
                break
            latest = latest_finalized_map(state)
            open_owners = {}
            for d in state["designs"]:
                if d["status"] == "进行中":
                    for t in d.get("types", []):
                        open_owners[t["identifier"]] = d["name"]

            # (A) 随机标为不再推荐
            if state["finalized"] and rng.random() < 0.25:
                fe = rng.choice(state["finalized"])
                _, _, state = exec_op(
                    sc, rd, "library.deprecate",
                    {"state": state, "name": f"{fe['identifier']}@{fe['version']}"},
                )
                if violations:
                    break

            # (B) 随机在另一设计里提前建好草稿（以当时最新版本为底稿；之后下层升版会使它变成落后且草稿过期）
            free_fin = [t for t in latest if t not in open_owners]
            lag_now = lagging_types(state)
            free_lagging = [t for t in free_fin if t in lag_now]
            if free_fin and rng.random() < 0.4:
                # 优先有一定概率挑选已处于落后的类型建草稿，覆盖“以落后类型的最新版本为底稿新建草稿”
                if free_lagging and rng.random() < 0.65:
                    hold_t = rng.choice(free_lagging)
                else:
                    hold_t = rng.choice(free_fin)
                hname = f"挂起_{sc}_{rd}"
                _, _, state = exec_op(sc, rd, "library.create_design", {"state": state, "name": hname})
                if violations:
                    break
                lag_before_cd = lagging_types(state)
                res_cd, _, state = exec_op(
                    sc, rd, "library.create_draft",
                    {"state": state, "design": hname, "identifier": hold_t},
                )
                if violations:
                    break
                if "ok" in res_cd and hold_t in lag_before_cd:
                    path_counts["以落后类型的最新版本为底稿新建草稿"] += 1
                open_owners[hold_t] = hname

            # (C) 随机删除草稿或放弃进行中的设计（覆盖“草稿删除或设计放弃时该类型正处于落后”）
            open_ds = [d for d in state["designs"] if d["status"] == "进行中" and d.get("types")]
            if open_ds and rng.random() < 0.22:
                lag_before_drop = lagging_types(state)
                lagging_ds = [
                    d for d in open_ds
                    if any(t["identifier"] in lag_before_drop for t in d.get("types", []))
                ]
                od = rng.choice(lagging_ds) if (lagging_ds and rng.random() < 0.7) else rng.choice(open_ds)
                if len(od["types"]) >= 1 and rng.random() < 0.45:
                    lag_ts = [t["identifier"] for t in od["types"] if t["identifier"] in lag_before_drop]
                    del_id = rng.choice(lag_ts) if lag_ts else rng.choice(od["types"])["identifier"]
                    res_del, _, state = exec_op(
                        sc, rd, "library.delete_draft",
                        {"state": state, "design": od["name"], "identifier": del_id},
                    )
                    if violations:
                        break
                    if "ok" in res_del and del_id in lag_before_drop:
                        path_counts["草稿删除或设计放弃时该类型正处于落后"] += 1
                else:
                    res_ab, _, state = exec_op(
                        sc, rd, "library.abandon_design",
                        {"state": state, "design": od["name"]},
                    )
                    if violations:
                        break
                    if "ok" in res_ab and any(x in lag_before_drop for x in res_ab["ok"]["deleted_drafts"]):
                        path_counts["草稿删除或设计放弃时该类型正处于落后"] += 1
                latest = latest_finalized_map(state)
                open_owners = {
                    t["identifier"]: d["name"]
                    for d in state["designs"] if d["status"] == "进行中"
                    for t in d.get("types", [])
                }

            # (D) 选择本轮要预演与定稿的设计：已有进行中非空设计（含挂起设计与级联设计），或新建演进设计
            nonempty_open = [d for d in state["designs"] if d["status"] == "进行中" and d.get("types")]
            target_design = None
            if nonempty_open and rng.random() < 0.45:
                td = rng.choice(nonempty_open)
                target_design = td["name"]
                # 一半概率不改引用直接定稿（若期间下层已升版，则触发“写成后下层又出新版本”的 V3 拒绝！）；
                # 另一半概率将过时引用同步为最新（若是级联设计同时移除失败校验），使定稿通过
                if rng.random() < 0.5:
                    latest_now = latest_finalized_map(state)
                    for dt in list(td["types"]):
                        fixed = upgrade_entry_refs_to_latest(dt, latest_now)
                        if target_design.startswith("级联："):
                            fixed.pop("type_checks", None)
                        _, _, state = exec_op(
                            sc, rd, "library.save_draft",
                            {"state": state, "design": target_design, "entry": fixed},
                        )
                        if violations:
                            break
                    if violations:
                        break
            else:
                avail = [t for t in type_names if t not in open_owners]
                if not avail:
                    continue
                target_design = f"演进_{sc}_{rd}"
                _, _, state = exec_op(sc, rd, "library.create_design", {"state": state, "name": target_design})
                if violations:
                    break
                k_drafts = rng.randint(1, min(3, len(avail)))
                chosen_drafts = rng.sample(avail, k_drafts)
                draft_set = set(chosen_drafts)

                vers_by_type = {}
                paramless_vers = set()
                for fe in state["finalized"]:
                    vers_by_type.setdefault(fe["identifier"], []).append(fe["version"])
                    if not fe.get("params"):
                        paramless_vers.add((fe["identifier"], fe["version"]))

                lag_before_create = lagging_types(state)
                for dt in chosen_drafts:
                    # 一定概率直接做微调（只改描述/值类型，保留原下层引用结构，从而经常触发下层同时升级、多 causes 和级联 S12 检查不通过）
                    if dt in latest and rng.random() < 0.45:
                        res_cd, _, state = exec_op(
                            sc, rd, "library.create_draft",
                            {"state": state, "design": target_design, "identifier": dt},
                        )
                        if violations:
                            break
                        if "ok" in res_cd and dt in lag_before_create:
                            path_counts["以落后类型的最新版本为底稿新建草稿"] += 1
                        cur_d = next(d for d in state["designs"] if d["name"] == target_design)
                        cur_entry = copy.deepcopy(next(x for x in cur_d["types"] if x["identifier"] == dt))
                        # 若引用了同设计的兄弟草稿，换成不带版本写法；其余外部引用偶发保留旧版或升到最新版
                        rep = {}
                        for dep_name, dep_ver in extract_deps_independent(cur_entry):
                            if dep_name in draft_set and dep_ver is not None:
                                # 大概率改成不带版本以定稿，小概率故意保留带版本测 V3
                                if rng.random() < 0.9:
                                    cur_entry = json.loads(
                                        json.dumps(cur_entry, ensure_ascii=False).replace(
                                            f'"{dep_name}@{dep_ver}"', f'"{dep_name}"'
                                        )
                                    )
                            elif dep_ver is not None and dep_name in latest and dep_ver < latest[dep_name]["version"]:
                                if rng.random() < 0.6:
                                    rep[f"{dep_name}@{dep_ver}"] = latest[dep_name]["version"]
                        if rep:
                            cur_entry = LIB._rewrite_entry_versions(cur_entry, rep)
                        # 随机切换底层 val 的内置类型（number <-> text），诱发上层 `{d.val} 不高于 100` 在级联时 S12 检查不通过
                        if cur_entry["fields"][0]["identifier"] == "val" and not cur_entry.get("type_checks"):
                            if rng.random() < 0.45:
                                cur_entry["fields"][0]["type"] = (
                                    "def/core/text"
                                    if cur_entry["fields"][0]["type"] == "def/core/number"
                                    else "def/core/number"
                                )
                            cur_entry["fields"][0]["description"] = f"改_{sc}_{rd}"
                        _, _, state = exec_op(
                            sc, rd, "library.save_draft",
                            {"state": state, "design": target_design, "entry": cur_entry},
                        )
                        if violations:
                            break
                        continue

                    vk = rng.choice(["def/core/number", "def/core/text"])
                    cand_field_refs = []
                    cand_any_refs = []
                    for ot in type_names:
                        if ot in draft_set:
                            if ot == dt and rng.random() < 0.92:
                                continue
                            cand_any_refs.append(ot)
                            if not latest.get(ot, {}).get("params"):
                                cand_field_refs.append(ot)
                        elif ot in vers_by_type:
                            vs = vers_by_type[ot]
                            if len(vs) > 1 and rng.random() < 0.22:
                                v_pick = rng.choice(vs[:-1])  # 故意直接写旧版本
                            else:
                                v_pick = max(vs)
                            ref_str = f"{ot}@{v_pick}"
                            cand_any_refs.append(ref_str)
                            if (ot, v_pick) in paramless_vers:
                                cand_field_refs.append(ref_str)

                    f_picks = rng.sample(cand_field_refs, rng.randint(0, min(2, len(cand_field_refs))))
                    p_dep = rng.choice(cand_any_refs) if (cand_any_refs and rng.random() < 0.15) else None
                    e_lit = rng.choice(cand_any_refs) if (cand_any_refs and rng.random() < 0.25) else None
                    entry = build_type_entry(dt, f"r{rd}", vk, f_picks, param_dep=p_dep, expr_lit=e_lit)
                    if dt in latest:
                        res_cd, _, state = exec_op(
                            sc, rd, "library.create_draft",
                            {"state": state, "design": target_design, "identifier": dt},
                        )
                        if violations:
                            break
                        if "ok" in res_cd and dt in lag_before_create:
                            path_counts["以落后类型的最新版本为底稿新建草稿"] += 1
                        _, _, state = exec_op(
                            sc, rd, "library.save_draft",
                            {"state": state, "design": target_design, "entry": entry},
                        )
                    else:
                        _, _, state = exec_op(
                            sc, rd, "library.create_draft",
                            {"state": state, "design": target_design, "entry": entry},
                        )
                    if violations:
                        break
                if violations:
                    break

            # (E) 对 target_design 执行 preview 与 finalize，核对不变式 a、b、c、d1、d2、e、f、g1–g5
            fin_inp = {"state": copy.deepcopy(state), "design": target_design}
            design_snapshot = copy.deepcopy(next(d for d in state["designs"] if d["name"] == target_design))
            had_non_latest, outdated_at_write = classify_non_latest_external_refs(
                design_snapshot, state, draft_write_latest
            )

            stats["finalize_calls"] += 1
            prev_res, prev_before, prev_after = exec_op(sc, rd, "library.preview", fin_inp)
            if violations:
                break
            fin_res, fin_before, fin_after = exec_op(sc, rd, "library.finalize", fin_inp)
            if violations:
                break

            # 不变式 f：预演与定稿结果一致，预演前后状态不变
            if prev_res != fin_res:
                violations.append(("f", sc, rd, "预演结果与定稿结果不一致", fin_inp, (prev_res, fin_res)))
                break
            if prev_before != prev_after:
                violations.append(("f", sc, rd, "预演修改了类型库状态", fin_inp, None))
                break

            if "ok" in fin_res and fin_res["ok"]["finalized"]:
                stats["finalized_true"] += 1
                versions_out = fin_res["ok"]["versions"]
                cascade = fin_res["ok"]["cascade"]
                newly_ids = {v["identifier"] for v in versions_out}

                # 统计路径计数
                path_counts["本设计刚定稿而跳过"] += count_self_skipped_in_cascade(newly_ids, fin_after, cascade)
                for item in cascade:
                    r_kind = item["result"]
                    if r_kind in ("已有草稿", "等待", "检查不通过"):
                        path_counts[r_kind] += 1
                    elif r_kind == "已升级" and len(item["causes"]) >= 2:
                        path_counts["已升级且causes不止一条"] += 1

                # 不变式 b：已定稿类型的依赖关系图无环
                err_b = check_invariant_b_acyclic(fin_after)
                if err_b:
                    violations.append(("b", sc, rd, err_b, fin_inp, fin_res))
                    break

                # 不变式 c：已升级与检查不通过的 causes 非空，且不越过受阻下层升级
                err_c = check_invariant_c_cascade(fin_after, cascade)
                if err_c:
                    violations.append(("c", sc, rd, err_c, fin_inp, fin_res))
                    break

                # 不变式 d1：本次调用中出了新版本的每个类型，若不在本次级联受阻之列，其最新版本只引用各下层最新版本
                produced_ids = newly_ids | {c["identifier"] for c in cascade if c["result"] == "已升级"}
                blocked_ids = {c["identifier"] for c in cascade if c["result"] in BLOCKED_RESULTS}
                lag_after = lagging_types(fin_after)
                bad_d1 = sorted((produced_ids - blocked_ids) & lag_after)
                if bad_d1:
                    violations.append(("d1", sc, rd, f"新出版本且未受阻的类型存在落后引用：{bad_d1}", fin_inp, fin_res))
                    break

                # 不变式 e：每个已定稿类型的最新版本满足 V6
                err_e = check_invariant_e_v6(fin_after)
                if err_e:
                    violations.append(("e", sc, rd, err_e, fin_inp, fin_res))
                    break

                # 不变式 g1–g5：升级原因精确性、无 V3 级联报错、不再推荐标记沿用与不沿用、级联草稿原因恢复、新版本静态重检
                err_g = check_invariants_g(fin_before, design_snapshot, fin_res, fin_after, newly_ids, blocked_ids)
                if err_g:
                    g_code, g_msg = err_g
                    violations.append((g_code, sc, rd, g_msg, fin_inp, fin_res))
                    break

                state = fin_after
            else:
                stats["finalized_false"] += 1
                errs = fin_res.get("ok", {}).get("errors", [])
                if had_non_latest and any(e["rule"] == "V3" for e in errs):
                    path_counts["因写了非最新版本被V3拒绝"] += 1
                    if outdated_at_write:
                        v3_sub_counts["直接写旧版本"] += 1
                    else:
                        v3_sub_counts["写成后下层又出新版本"] += 1

    return stats, path_counts, v3_sub_counts, violations


def check_replay_file(path):
    """用参考实现重算回放文件的每一条：结果与 expect 一致，且后状态核对通过。返回 (条数, 不一致说明列表)。"""
    total = 0
    problems = []
    with open(path, encoding="utf-8") as fh:
        for line_no, line in enumerate(fh, 1):
            if not line.strip():
                continue
            total += 1
            rec = json.loads(line)
            res, before, after = LIB.execute_with_state(rec["capability"], copy.deepcopy(rec["input"]))
            if res != rec["expect"]:
                problems.append(f"第 {line_no} 行 {rec['id']}：结果与 expect 不一致")
                continue
            post_err = LIB.verify_post_state(rec["capability"], rec["input"], res, before, after)
            if post_err:
                problems.append(f"第 {line_no} 行 {rec['id']}：后状态核对失败：{post_err}")
    return total, problems


def main():
    ap = argparse.ArgumentParser(description="类型库定稿与级联随机推演核对工具")
    ap.add_argument("--seed", type=int, default=20261211)
    ap.add_argument("--scenarios", type=int, default=3000)
    ap.add_argument("--export-ops", metavar="FILE", help="导出全部九种类型库操作成功调用的回放文件（JSON Lines）")
    ap.add_argument("--export-cascade-failed", metavar="FILE",
                    help="导出结果含“检查不通过”的全部定稿与预演调用（JSON Lines）")
    ap.add_argument("--check", metavar="FILE", help="用参考实现核对回放文件")
    args = ap.parse_args()

    if args.check:
        total, problems = check_replay_file(args.check)
        if problems:
            for p in problems[:10]:
                print(p, file=sys.stderr)
            print(f"回放核对：{total} 条，不一致 {len(problems)} 条", file=sys.stderr)
            sys.exit(1)
        print(f"回放核对：{total} 条，与参考实现全部一致")
        return

    export_ops = [] if args.export_ops else None
    export_cf = [] if args.export_cascade_failed else None
    stats, path_counts, v3_sub_counts, violations = run_fuzz(
        seed=args.seed, num_scenarios=args.scenarios, export_ops=export_ops, export_cascade_failed=export_cf)
    print(
        f"随机推演：种子 {args.seed}，场景 {stats['scenarios']} 个，操作 {stats['ops']} 次，"
        f"定稿与预演 {stats['finalize_calls']} 组（定稿通过 {stats['finalized_true']}，未通过 {stats['finalized_false']}）"
    )
    parts = []
    for k, v in path_counts.items():
        if k == "因写了非最新版本被V3拒绝":
            parts.append(
                f"{k} {v}（其中直接写旧版本 {v3_sub_counts['直接写旧版本']}，"
                f"写成后下层又出新版本 {v3_sub_counts['写成后下层又出新版本']}）"
            )
        else:
            parts.append(f"{k} {v}")
    print("路径覆盖：" + "，".join(parts))

    if violations:
        inv, sc, rd, msg, inp, res = violations[0]
        print(f"违反不变式 {inv}（场景 #{sc} 第 {rd} 轮）：{msg}", file=sys.stderr)
        print("复现输入：", json.dumps(inp, ensure_ascii=False, indent=2), file=sys.stderr)
        if res is not None:
            print("执行结果：", json.dumps(res, ensure_ascii=False, indent=2), file=sys.stderr)
        sys.exit(1)

    if export_ops is not None:
        with open(args.export_ops, "w", encoding="utf-8", newline="\n") as fh:
            for rec in export_ops:
                fh.write(json.dumps(rec, ensure_ascii=False, separators=(",", ":")) + "\n")
        size = os.path.getsize(args.export_ops)
        counts = OrderedDict((c, 0) for c in REPLAY_CAPABILITIES)
        for rec in export_ops:
            counts[rec["capability"]] += 1
        print(f"导出回放：{len(export_ops)} 条，{size} 字节 -> {args.export_ops}；"
              + "，".join(f"{c} {n}" for c, n in counts.items()))
        return

    zero_paths = [k for k, v in path_counts.items() if v == 0]
    zero_sub = [k for k, v in v3_sub_counts.items() if v == 0]
    if zero_paths or zero_sub:
        print(f"存在未走到的路径：{zero_paths + zero_sub}", file=sys.stderr)
        sys.exit(1)

    if export_cf is not None:
        with open(args.export_cascade_failed, "w", encoding="utf-8", newline="\n") as fh:
            for rec in export_cf:
                fh.write(json.dumps(rec, ensure_ascii=False, separators=(",", ":")) + "\n")
        size = os.path.getsize(args.export_cascade_failed)
        cf_counts = OrderedDict((c, 0) for c in ("library.preview", "library.finalize"))
        for rec in export_cf:
            cf_counts[rec["capability"]] += 1
        print(f"导出检查不通过回放：{len(export_cf)} 条，{size} 字节 -> {args.export_cascade_failed}；"
              + "，".join(f"{c} {n}" for c, n in cf_counts.items()))
        return

    print("全部场景通过")


if __name__ == "__main__":
    main()
