#!/usr/bin/env python3
"""存储层的参考实现（设计阶段的核对工具，不是产品代码）。

复用 docs/design/db/tools/roundtrip.py 的 SQLite 建库、存入与按外键还原逻辑，
核对 TC-DB 的存储往返（db.roundtrip）与类型目录查找（db.lookup）。
结果结构与错误码见 docs/tests/README.md 第三节第 5 小节。
"""
from collections import OrderedDict
import json
import os
import re
import sqlite3
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "design", "types", "tools"))
sys.path.insert(0, os.path.join(HERE, "..", "..", "design", "db", "tools"))
import convert  # noqa: E402
import roundtrip as RT  # noqa: E402
import reference_lex as L  # noqa: E402
import reference_model as M  # noqa: E402

DDL_PATH = os.path.join(HERE, "..", "..", "design", "db", "type-library.sql")
FINALIZED_META_KEYS = ("version", "upgrade_reason", "causes", "deprecated")
UPGRADE_REASONS = {"自身修改": "SELF", "级联": "CASCADE"}
UPGRADE_REASONS_BACK = {"SELF": "自身修改", "CASCADE": "级联"}


def _load_column_widths(ddl_path):
    """从 type-library.sql 机械读取各表的 VARCHAR(N) 列宽，不在 Python 中另写数字。"""
    with open(ddl_path, encoding="utf-8") as fh:
        ddl = fh.read()
    widths = {}
    for m in re.finditer(r"CREATE TABLE (\w+)\s*\((.*?)\)\s*ENGINE=", ddl, re.S):
        tname, body = m.group(1), m.group(2)
        cols = {
            cm.group(1): int(cm.group(2))
            for cm in re.finditer(r"^\s*(\w+)\s+VARCHAR\((\d+)\)", body, re.M)
        }
        if cols:
            widths[tname] = cols
    assert len(widths) == 9, f"未能从 {ddl_path} 完整解析 9 张含文字列的表：{list(widths)}"
    return widths


COLUMN_WIDTHS = _load_column_widths(DDL_PATH)


def _check_col_width(table, col, val):
    if val is not None and len(val) > COLUMN_WIDTHS[table][col]:
        raise M.Bad("STORAGE_CONFLICT")


def check_design_storage_constraints(name, description=None):
    """核对 type_design 的文字列宽度（超长报 STORAGE_CONFLICT）。"""
    _check_col_width("type_design", "name", name)
    _check_col_width("type_design", "description", description)


def check_value_type_storage_constraints(vt):
    """核对内置值类型条目写入 type_def、type_version 时的文字列宽度。"""
    _check_col_width("type_def", "full_name", vt["identifier"])
    _check_col_width("type_version", "name", vt["name"])
    _check_col_width("type_version", "description", vt.get("description"))


def _check_type_ref_widths(text):
    if text.startswith("{"):
        _check_col_width("type_field", "type_path", text[1:-1])
        return
    r = L.type_ref(text)
    if "ok" in r:
        _check_col_width("type_def", "full_name", r["ok"]["name"])


def _check_literal_widths(text, is_expr):
    for lit in RT.extract_type_literals(text, is_expr):
        _check_col_width("type_literal_ref", "literal_text", lit)
        _check_col_width("type_def", "full_name", lit.split("@")[0])


def canon_finalized_entry(entry):
    """按 README 三、5 的规范键顺序排列已定稿版本条目。"""
    base = convert.canon_type({k: v for k, v in entry.items() if k not in FINALIZED_META_KEYS})
    out = OrderedDict()
    out["identifier"] = base["identifier"]
    out["version"] = entry["version"]
    out["upgrade_reason"] = entry.get("upgrade_reason", "自身修改")
    if out["upgrade_reason"] == "级联":
        out["causes"] = list(entry["causes"])
    if entry.get("deprecated"):
        out["deprecated"] = True
    for k, v in base.items():
        if k != "identifier":
            out[k] = v
    return out


def load_builtin_names():
    with open(os.path.join(M.SAMPLES_DIR, "builtin.json"), encoding="utf-8") as fh:
        pkg = json.load(fh)
    names = {v["identifier"] for v in pkg["value_types"]}
    names |= {t["identifier"] for t in pkg["types"]}
    return names


def check_type_ref_resolvable(text, builtin_names, finalized_keys, allow_unversioned_static=True):
    if text.startswith("{"):
        return
    r = L.type_ref(text)
    if "error" in r:
        raise M.Bad("FORMAT_VALUE_INVALID")
    t = r["ok"]
    if t["kind"] == "builtin":
        if t["name"] not in builtin_names:
            raise M.Bad("REFERENCE_UNRESOLVED")
    elif "version" in t:
        if (t["name"], t["version"]) not in finalized_keys:
            raise M.Bad("REFERENCE_UNRESOLVED")
    elif not allow_unversioned_static:
        raise M.Bad("REFERENCE_UNRESOLVED")


def check_entry_refs(entry, builtin_names, finalized_keys, allow_unversioned_static=True):
    """检查条目中库表外键存不下的引用（REFERENCE_UNRESOLVED）；ref_target 只要求目标在本类型内存在。"""
    all_param_ids = {p["identifier"] for p in entry.get("params", [])}
    all_field_ids = {f["identifier"] for f in entry["fields"]}
    for p in entry.get("params", []):
        check_type_ref_resolvable(p["type"], builtin_names, finalized_keys, allow_unversioned_static)
    for f in entry["fields"]:
        if "ref_target" in f:
            rt = f["ref_target"]
            if rt.startswith("$"):
                if rt[1:] not in all_param_ids:
                    raise M.Bad("REFERENCE_UNRESOLVED")
            else:
                if rt not in all_field_ids:
                    raise M.Bad("REFERENCE_UNRESOLVED")
        else:
            check_type_ref_resolvable(f["type"], builtin_names, finalized_keys, allow_unversioned_static)
        for a in f.get("arguments", []):
            for lit in RT.extract_type_literals(a["value"], False):
                check_type_ref_resolvable(lit, builtin_names, finalized_keys, allow_unversioned_static)
        for c in f.get("field_checks", []):
            if c["form"] == "表达式":
                for lit in RT.extract_type_literals(c["content"], True):
                    check_type_ref_resolvable(lit, builtin_names, finalized_keys, allow_unversioned_static)
    for c in entry.get("type_checks", []):
        if c["form"] == "表达式":
            for lit in RT.extract_type_literals(c["content"], True):
                check_type_ref_resolvable(lit, builtin_names, finalized_keys, allow_unversioned_static)


def check_entry_storage_constraints(entry):
    """检查 type-library.sql 在单条目上的唯一键、CHECK 约束与各文字列宽度（违反时报 STORAGE_CONFLICT）。"""
    _check_col_width("type_def", "full_name", entry["identifier"])
    _check_col_width("type_version", "name", entry["name"])
    _check_col_width("type_version", "description", entry.get("description"))
    _check_col_width("type_version", "sentence", entry["sentence"])
    seen_pid, seen_pname = set(), set()
    for p in entry.get("params", []):
        if p["identifier"] in seen_pid or p["name"] in seen_pname:
            raise M.Bad("STORAGE_CONFLICT")
        seen_pid.add(p["identifier"])
        seen_pname.add(p["name"])
        _check_col_width("type_param", "identifier", p["identifier"])
        _check_col_width("type_param", "name", p["name"])
        _check_type_ref_widths(p["type"])
    seen_fid, seen_fname = set(), set()
    for f in entry["fields"]:
        if f["identifier"] in seen_fid or f["name"] in seen_fname:
            raise M.Bad("STORAGE_CONFLICT")
        seen_fid.add(f["identifier"])
        seen_fname.add(f["name"])
        _check_col_width("type_field", "identifier", f["identifier"])
        _check_col_width("type_field", "name", f["name"])
        _check_col_width("type_field", "description", f.get("description"))
        if "type" in f:
            _check_type_ref_widths(f["type"])
        ls = f.get("list_spec")
        if ls and "max_items" in ls and (ls["max_items"] < ls["min_items"] or ls["max_items"] < 1):
            raise M.Bad("STORAGE_CONFLICT")
        seen_arg = set()
        for a in f.get("arguments", []):
            if a["param"] in seen_arg:
                raise M.Bad("STORAGE_CONFLICT")
            seen_arg.add(a["param"])
            _check_col_width("type_field_arg", "param_identifier", a["param"])
            _check_col_width("type_field_arg", "value_text", a["value"])
            _check_literal_widths(a["value"], False)
        for c in f.get("field_checks", []):
            _check_col_width("type_field_check", "content", c["content"])
            if c["form"] == "表达式":
                _check_literal_widths(c["content"], True)
    for c in entry.get("type_checks", []):
        _check_col_width("type_check", "content", c["content"])
        if c["form"] == "表达式":
            _check_literal_widths(c["content"], True)


def validate_finalized_entry(d, require_upgrade_reason):
    """按四步顺序检查已定稿版本条目的格式；通过后返回补齐默认 upgrade_reason 的字典。"""
    req = ["identifier", "version", "name", "sentence", "fields"]
    opt = ["description", "params", "type_checks", "deprecated"]
    cond = ["causes"]
    if require_upgrade_reason:
        req.append("upgrade_reason")
    else:
        opt.append("upgrade_reason")
    M.obj(d, req, opt, cond,
          containers={"params": list, "fields": list, "type_checks": list, "causes": list})
    reason = d.get("upgrade_reason", "自身修改")
    M.one_of(reason, {"自身修改", "级联"})
    M.need((reason == "级联") == ("causes" in d), "FORMAT_STRUCTURE_INVALID")
    k = M.type_name(d["identifier"])
    M.need(k["kind"] == "static" and "version" not in k, "FORMAT_VALUE_INVALID")
    ver = d["version"]
    M.need(isinstance(ver, int) and not isinstance(ver, bool) and 1 <= ver <= L.MAX_INT, "FORMAT_VALUE_INVALID")
    if "causes" in d:
        seen_cause_types = set()
        for c in d["causes"]:
            r = L.type_ref(c) if isinstance(c, str) else {"error": 1}
            M.need("ok" in r and r["ok"]["kind"] == "static" and "version" in r["ok"], "FORMAT_VALUE_INVALID")
            cname, cver = r["ok"]["name"], r["ok"]["version"]
            M.need(cname not in seen_cause_types and not (cname == d["identifier"] and cver == ver),
                   "FORMAT_VALUE_INVALID")
            seen_cause_types.add(cname)
    if "deprecated" in d:
        M.need(d["deprecated"] is True, "FORMAT_VALUE_INVALID")
    # 复用模型层对类型条目其余字段的检查
    pure = {k: v for k, v in d.items() if k not in FINALIZED_META_KEYS}
    M.check_type_entry(pure, False)
    res = dict(d)
    res["upgrade_reason"] = reason
    return res


def _open_with_builtin():
    conn = RT.open_db(DDL_PATH)
    with open(os.path.join(M.SAMPLES_DIR, "builtin.json"), encoding="utf-8") as fh:
        builtin_pkg = json.load(fh, object_pairs_hook=OrderedDict)
    RT.store_builtin(conn, builtin_pkg)
    return conn


def _resolve_type_db(conn, text, allow_unversioned_static=True):
    """解析类型引用为四列；内置或带版本不存在时报 REFERENCE_UNRESOLVED；不带版本静态类型仅草稿放行。"""
    if text.startswith("{"):
        return "DYNAMIC", None, None, text[1:-1]
    r = L.type_ref(text)
    if "error" in r:
        raise M.Bad("FORMAT_VALUE_INVALID")
    t = r["ok"]
    name = t["name"]
    row = conn.execute("SELECT id, kind FROM type_def WHERE full_name = ?", (name,)).fetchone()
    if t["kind"] == "builtin":
        if row is None or row[1] != "BUILTIN":
            raise M.Bad("REFERENCE_UNRESOLVED")
        vrow = conn.execute("SELECT id FROM type_version WHERE type_id = ? AND status = 'BUILTIN'",
                            (row[0],)).fetchone()
        if vrow is None:
            raise M.Bad("REFERENCE_UNRESOLVED")
        return "VERSION", vrow[0], None, None
    if "version" in t:
        if row is None or row[1] != "STATIC":
            raise M.Bad("REFERENCE_UNRESOLVED")
        vrow = conn.execute("SELECT id FROM type_version WHERE type_id = ? AND status = 'FINAL' AND version_no = ?",
                            (row[0], t["version"])).fetchone()
        if vrow is None:
            raise M.Bad("REFERENCE_UNRESOLVED")
        return "VERSION", vrow[0], None, None
    if not allow_unversioned_static:
        raise M.Bad("REFERENCE_UNRESOLVED")
    tid = row[0] if row else RT.ins(conn, "type_def", full_name=name, kind="STATIC")
    return "DRAFT", None, tid, None


def _store_literals_db(conn, text, is_expr, allow_unversioned_static=True, **owner):
    for lit in RT.extract_type_literals(text, is_expr):
        kind, vid, tid, _ = _resolve_type_db(conn, lit, allow_unversioned_static=allow_unversioned_static)
        RT.ins(conn, "type_literal_ref", literal_text=lit, ref_kind=kind,
               type_version_ref_id=vid, type_def_ref_id=tid, **owner)


def _store_children_db(conn, vid, version_type_id, t, allow_unversioned_static=True):
    params = {}
    for i, p in enumerate(t.get("params", []), 1):
        kind, tv, td, _ = _resolve_type_db(conn, p["type"], allow_unversioned_static=allow_unversioned_static)
        params[p["identifier"]] = RT.ins(
            conn, "type_param", version_id=vid, seq=i, identifier=p["identifier"],
            name=p["name"], quantity=RT.QUANTITY[p["quantity"]], type_ref_kind=kind,
            type_version_ref_id=tv, type_def_ref_id=td)
    all_field_ids = {g["identifier"] for g in t["fields"]}
    fields = {}
    field_row_ids = []
    deferred_field_refs = []
    # 第一遍：先按 seq 存入全部字段行；若 ref_target 指向排在后面的字段或自身，先以占位外键落表，紧接着第二遍补 ref_field_id
    for i, f in enumerate(t["fields"], 1):
        cols = dict(version_id=vid, seq=i, identifier=f["identifier"], name=f["name"],
                    quantity=RT.QUANTITY[f["quantity"]], description=f.get("description"))
        ls = f.get("list_spec")
        if ls:
            cols.update(min_items=ls["min_items"], max_items=ls.get("max_items"))
        if "ref_target" in f:
            rt = f["ref_target"]
            if rt.startswith("$"):
                if rt[1:] not in params:
                    raise M.Bad("REFERENCE_UNRESOLVED")
                cols.update(value_mode="REF", ref_param_id=params[rt[1:]])
                fid = RT.ins(conn, "type_field", **cols)
            else:
                if rt not in all_field_ids:
                    raise M.Bad("REFERENCE_UNRESOLVED")
                if rt in fields:
                    cols.update(value_mode="REF", ref_field_id=fields[rt])
                    fid = RT.ins(conn, "type_field", **cols)
                else:
                    cols.update(value_mode="TYPE", type_ref_kind="DRAFT", type_def_ref_id=version_type_id)
                    fid = RT.ins(conn, "type_field", **cols)
                    deferred_field_refs.append((fid, rt))
        else:
            kind, tv, td, path = _resolve_type_db(conn, f["type"], allow_unversioned_static=allow_unversioned_static)
            cols.update(value_mode="TYPE", type_ref_kind=kind, type_version_ref_id=tv,
                        type_def_ref_id=td, type_path=path)
            fid = RT.ins(conn, "type_field", **cols)
        fields[f["identifier"]] = fid
        field_row_ids.append((fid, f))
    for fid, rt in deferred_field_refs:
        conn.execute(
            "UPDATE type_field SET value_mode = 'REF', type_ref_kind = NULL, type_def_ref_id = NULL, "
            "ref_field_id = ? WHERE id = ?",
            (fields[rt], fid),
        )
    for fid, f in field_row_ids:
        for j, a in enumerate(f.get("arguments", []), 1):
            aid = RT.ins(conn, "type_field_arg", field_id=fid, seq=j, param_identifier=a["param"],
                         value_text=a["value"])
            _store_literals_db(conn, a["value"], False, allow_unversioned_static=allow_unversioned_static, arg_id=aid)
        for j, c in enumerate(f.get("field_checks", []), 1):
            cid = RT.ins(conn, "type_field_check", field_id=fid, seq=j, scope=RT.SCOPE[c["scope"]],
                         form=RT.FORM[c["form"]], content=c["content"])
            if c["form"] == "表达式":
                _store_literals_db(conn, c["content"], True, allow_unversioned_static=allow_unversioned_static,
                                   field_check_id=cid)
    for j, c in enumerate(t.get("type_checks", []), 1):
        cid = RT.ins(conn, "type_check", version_id=vid, seq=j, form=RT.FORM[c["form"]], content=c["content"])
        if c["form"] == "表达式":
            _store_literals_db(conn, c["content"], True, allow_unversioned_static=allow_unversioned_static,
                               check_id=cid)


def store_finalized_db(conn, entry):
    ident = entry["identifier"]
    ver = entry["version"]
    row = conn.execute("SELECT id, kind FROM type_def WHERE full_name = ?", (ident,)).fetchone()
    if row and row[1] != "STATIC":
        raise M.Bad("FORMAT_VALUE_INVALID")
    tid = row[0] if row else RT.ins(conn, "type_def", full_name=ident, kind="STATIC")
    dup = conn.execute("SELECT id FROM type_version WHERE type_id = ? AND version_no = ?", (tid, ver)).fetchone()
    if dup is not None:
        raise M.Bad("STORAGE_CONFLICT")
    reason_code = UPGRADE_REASONS[entry["upgrade_reason"]]
    vid = RT.ins(
        conn, "type_version", type_id=tid, status="FINAL", version_no=ver, unversioned_marker=None,
        category="COMPOSITE", design_id=None, package_seq=None, name=entry["name"],
        description=entry.get("description"), sentence=entry["sentence"], language_version="9.15",
        upgrade_reason=reason_code, deprecated=1 if entry.get("deprecated") else 0,
        finalized_at="2026-12-11 00:00:00")
    if reason_code == "CASCADE":
        for seq, cause_text in enumerate(entry["causes"], 1):
            _, cvid, _, _ = _resolve_type_db(conn, cause_text, allow_unversioned_static=False)
            RT.ins(conn, "type_version_cause", version_id=vid, seq=seq, cause_version_id=cvid)
    _store_children_db(conn, vid, tid, entry, allow_unversioned_static=False)
    return vid


def store_design_db(conn, pkg):
    d = pkg["design"]
    try:
        did = RT.ins(conn, "type_design", name=d["name"], description=d.get("description"), status="OPEN")
    except sqlite3.IntegrityError:
        raise M.Bad("STORAGE_CONFLICT")
    vids = []
    for i, t in enumerate(pkg["types"], 1):
        row = conn.execute("SELECT id FROM type_def WHERE full_name = ?", (t["identifier"],)).fetchone()
        tid = row[0] if row else RT.ins(conn, "type_def", full_name=t["identifier"], kind="STATIC")
        try:
            vid = RT.ins(
                conn, "type_version", type_id=tid, status="DRAFT", unversioned_marker=1,
                category="COMPOSITE", design_id=did, package_seq=i, name=t["name"],
                description=t.get("description"), sentence=t["sentence"],
                language_version=pkg["language_version"])
        except sqlite3.IntegrityError:
            raise M.Bad("STORAGE_CONFLICT")
        vids.append((vid, tid))
    for (vid, tid), t in zip(vids, pkg["types"]):
        _store_children_db(conn, vid, tid, t)
    return did


def load_finalized_db(conn, vid):
    full_name, ver_no, reason_code, dep = RT.one(
        conn,
        "SELECT d.full_name, v.version_no, v.upgrade_reason, v.deprecated "
        "FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE v.id = ?",
        vid)
    base = RT.load_type(conn, vid)
    entry = dict(base)
    entry["identifier"] = full_name
    entry["version"] = ver_no
    entry["upgrade_reason"] = UPGRADE_REASONS_BACK[reason_code]
    if reason_code == "CASCADE":
        causes = [
            f"{r[0]}@{r[1]}"
            for r in conn.execute(
                "SELECT cd.full_name, cv.version_no FROM type_version_cause c "
                "JOIN type_version cv ON cv.id = c.cause_version_id "
                "JOIN type_def cd ON cd.id = cv.type_id "
                "WHERE c.version_id = ? ORDER BY c.seq",
                (vid,)).fetchall()
        ]
        entry["causes"] = causes
    if dep:
        entry["deprecated"] = True
    return canon_finalized_entry(entry)


def input_text(inp):
    """db.roundtrip 输入对应的规范文本：包原文或已定稿版本数组原文。"""
    if "sample" in inp or "package" in inp or "text" in inp:
        return M.input_text(inp)
    return json.dumps(inp["finalized"], ensure_ascii=False, indent=2) + "\n"


def _precheck_finalized_and_pkg(validated_fin, pkg_types, builtin_names, design_header=None):
    """严格按“引用（REFERENCE_UNRESOLVED）→ 库表约束与列宽（STORAGE_CONFLICT）”顺序预检。"""
    fin_keys = set()
    for ve in validated_fin:
        if ve["upgrade_reason"] == "级联":
            for c in ve["causes"]:
                cname, cver = c.split("@")[0], int(c.split("@")[1])
                if (cname, cver) not in fin_keys:
                    raise M.Bad("REFERENCE_UNRESOLVED")
        check_entry_refs(ve, builtin_names, fin_keys, allow_unversioned_static=False)
        fin_keys.add((ve["identifier"], ve["version"]))
    for t in pkg_types:
        check_entry_refs(t, builtin_names, fin_keys, allow_unversioned_static=True)

    seen_fin = set()
    for ve in validated_fin:
        key = (ve["identifier"], ve["version"])
        if key in seen_fin:
            raise M.Bad("STORAGE_CONFLICT")
        seen_fin.add(key)
        check_entry_storage_constraints(ve)
    if design_header is not None:
        check_design_storage_constraints(design_header["name"], design_header.get("description"))
    for t in pkg_types:
        check_entry_storage_constraints(t)


def db_roundtrip(inp):
    try:
        M.need(isinstance(inp, dict) and inp, "FORMAT_STRUCTURE_INVALID")
        for v in inp.values():
            M.need(v is not None and v != [] and v != {}, "FORMAT_STRUCTURE_INVALID")
        if "package" in inp:
            M.need(isinstance(inp["package"], dict), "FORMAT_STRUCTURE_INVALID")
        if "finalized" in inp:
            M.need(isinstance(inp["finalized"], list), "FORMAT_STRUCTURE_INVALID")
        for k in inp:
            M.need(k in ("sample", "package", "text", "finalized"), "FORMAT_KEY_UNKNOWN")
        pkg_keys = [k for k in ("sample", "package", "text") if k in inp]
        M.need(len(pkg_keys) <= 1, "FORMAT_STRUCTURE_INVALID")
        if pkg_keys:
            if "sample" in inp:
                M.need(isinstance(inp["sample"], str), "FORMAT_VALUE_INVALID")
            if "text" in inp:
                M.need(isinstance(inp["text"], str), "FORMAT_VALUE_INVALID")
            pkg = M.parse(M.input_text(inp))
            M.read(pkg)
            if pkg["package"] == "内置":
                M.need("finalized" not in inp, "FORMAT_STRUCTURE_INVALID")
                b_names = {v["identifier"] for v in pkg["value_types"]} | {t["identifier"] for t in pkg["types"]}
                for t in pkg["types"]:
                    check_entry_refs(t, b_names, set(), allow_unversioned_static=False)
                for v in pkg["value_types"]:
                    check_value_type_storage_constraints(v)
                for t in pkg["types"]:
                    check_entry_storage_constraints(t)
                conn = RT.open_db(DDL_PATH)
                RT.store_builtin(conn, pkg)
                out_pkg = RT.load_builtin(conn)
                return {"ok": {"text": RT.text(out_pkg)}}
            validated_fin = []
            if "finalized" in inp:
                validated_fin = [validate_finalized_entry(e, require_upgrade_reason=False) for e in inp["finalized"]]
            _precheck_finalized_and_pkg(validated_fin, pkg["types"], load_builtin_names(), design_header=pkg["design"])
            conn = _open_with_builtin()
            for ve in validated_fin:
                store_finalized_db(conn, ve)
            did = store_design_db(conn, pkg)
            out_pkg = RT.load_design(conn, did)
            return {"ok": {"text": RT.text(out_pkg)}}
        fin = inp["finalized"]
        validated = [validate_finalized_entry(e, require_upgrade_reason=True) for e in fin]
        _precheck_finalized_and_pkg(validated, [], load_builtin_names())
        conn = _open_with_builtin()
        vids = [store_finalized_db(conn, e) for e in validated]
        restored = [load_finalized_db(conn, vid) for vid in vids]
        return {"ok": {"text": json.dumps(restored, ensure_ascii=False, indent=2) + "\n"}}
    except M.Bad as b:
        return {"error": b.code}
    except sqlite3.IntegrityError:
        return {"error": "STORAGE_CONFLICT"}


def db_lookup(inp):
    conn = _open_with_builtin()
    for e in inp.get("finalized", []):
        ve = validate_finalized_entry(e, require_upgrade_reason=False)
        check_entry_storage_constraints(ve)
        store_finalized_db(conn, ve)
    for dpkg in inp.get("designs", []):
        M.read(dpkg)
        check_design_storage_constraints(dpkg["design"]["name"], dpkg["design"].get("description"))
        for t in dpkg["types"]:
            check_entry_storage_constraints(t)
        store_design_db(conn, dpkg)
    name_text = inp.get("name")
    if not isinstance(name_text, str):
        return {"error": "TYPE_INVALID"}
    r = L.type_ref(name_text)
    if "error" in r or r["ok"]["kind"] == "dynamic":
        return {"error": "TYPE_INVALID"}
    t = r["ok"]
    if t["kind"] == "builtin":
        row = conn.execute(
            "SELECT v.name FROM type_version v JOIN type_def d ON d.id = v.type_id "
            "WHERE d.full_name = ? AND v.status = 'BUILTIN'",
            (t["name"],)).fetchone()
        if row is None:
            return {"error": "TYPE_NOT_FOUND"}
        return {"ok": {"status": "内置", "name": row[0]}}
    if "version" in t:
        row = conn.execute(
            "SELECT v.version_no, v.name, v.deprecated FROM type_version v "
            "JOIN type_def d ON d.id = v.type_id "
            "WHERE d.full_name = ? AND v.status = 'FINAL' AND v.version_no = ?",
            (t["name"], t["version"])).fetchone()
        if row is None:
            return {"error": "TYPE_NOT_FOUND"}
        return {"ok": {"status": "已定稿", "version": row[0], "name": row[1], "deprecated": bool(row[2])}}
    design_name = inp.get("design")
    if not isinstance(design_name, str) or not design_name:
        return {"error": "TYPE_NOT_FOUND"}
    row = conn.execute(
        "SELECT g.name, v.name FROM type_version v "
        "JOIN type_def d ON d.id = v.type_id "
        "JOIN type_design g ON g.id = v.design_id "
        "WHERE d.full_name = ? AND v.status = 'DRAFT' AND g.status = 'OPEN' AND g.name = ?",
        (t["name"], design_name)).fetchone()
    if row is None:
        return {"error": "TYPE_NOT_FOUND"}
    return {"ok": {"status": "草稿", "design": row[0], "name": row[1]}}


CAPABILITIES = {"db.roundtrip": db_roundtrip, "db.lookup": db_lookup}


def run(capability, inp):
    return CAPABILITIES[capability](inp)
