#!/usr/bin/env python3
"""存储层的参考实现（设计阶段的核对工具，不是产品代码）。

复用 docs/design/db/tools/roundtrip.py 的 SQLite 建库、存入与按外键还原逻辑，
核对 TC-DB 的存储往返（db.roundtrip）与类型目录查找（db.lookup）。
结果结构与错误码见 docs/tests/README.md 第三节第 5 小节。
"""
from collections import OrderedDict
import json
import os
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
    ver = d["version"]
    M.need(isinstance(ver, int) and not isinstance(ver, bool) and ver >= 1, "FORMAT_VALUE_INVALID")
    if "deprecated" in d:
        M.need(d["deprecated"] is True, "FORMAT_VALUE_INVALID")
    if "causes" in d:
        for c in d["causes"]:
            r = L.type_ref(c) if isinstance(c, str) else {"error": 1}
            M.need("ok" in r and r["ok"]["kind"] == "static" and "version" in r["ok"], "FORMAT_VALUE_INVALID")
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


def _resolve_type_db(conn, text):
    """解析类型引用为四列；内置或带版本不存在时报 REFERENCE_UNRESOLVED；不带版本静态类型一律放行。"""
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
    tid = row[0] if row else RT.ins(conn, "type_def", full_name=name, kind="STATIC")
    return "DRAFT", None, tid, None


def _store_literals_db(conn, text, is_expr, **owner):
    for lit in RT.extract_type_literals(text, is_expr):
        kind, vid, tid, _ = _resolve_type_db(conn, lit)
        RT.ins(conn, "type_literal_ref", literal_text=lit, ref_kind=kind,
               type_version_ref_id=vid, type_def_ref_id=tid, **owner)


def _store_children_db(conn, vid, t):
    params = {}
    for i, p in enumerate(t.get("params", []), 1):
        kind, tv, td, _ = _resolve_type_db(conn, p["type"])
        params[p["identifier"]] = RT.ins(
            conn, "type_param", version_id=vid, seq=i, identifier=p["identifier"],
            name=p["name"], quantity=RT.QUANTITY[p["quantity"]], type_ref_kind=kind,
            type_version_ref_id=tv, type_def_ref_id=td)
    fields = {}
    for i, f in enumerate(t["fields"], 1):
        cols = dict(version_id=vid, seq=i, identifier=f["identifier"], name=f["name"],
                    quantity=RT.QUANTITY[f["quantity"]], description=f.get("description"))
        ls = f.get("list_spec")
        if ls:
            cols.update(min_items=ls["min_items"], max_items=ls.get("max_items"))
        if "ref_target" in f:
            rt = f["ref_target"]
            cols.update(value_mode="REF")
            if rt.startswith("$"):
                if rt[1:] not in params:
                    raise M.Bad("REFERENCE_UNRESOLVED")
                cols.update(ref_param_id=params[rt[1:]])
            else:
                if rt not in fields:
                    raise M.Bad("REFERENCE_UNRESOLVED")
                cols.update(ref_field_id=fields[rt])
        else:
            kind, tv, td, path = _resolve_type_db(conn, f["type"])
            cols.update(value_mode="TYPE", type_ref_kind=kind, type_version_ref_id=tv,
                        type_def_ref_id=td, type_path=path)
        fid = RT.ins(conn, "type_field", **cols)
        fields[f["identifier"]] = fid
        for j, a in enumerate(f.get("arguments", []), 1):
            aid = RT.ins(conn, "type_field_arg", field_id=fid, seq=j, param_identifier=a["param"],
                         value_text=a["value"])
            _store_literals_db(conn, a["value"], False, arg_id=aid)
        for j, c in enumerate(f.get("field_checks", []), 1):
            cid = RT.ins(conn, "type_field_check", field_id=fid, seq=j, scope=RT.SCOPE[c["scope"]],
                         form=RT.FORM[c["form"]], content=c["content"])
            if c["form"] == "表达式":
                _store_literals_db(conn, c["content"], True, field_check_id=cid)
    for j, c in enumerate(t.get("type_checks", []), 1):
        cid = RT.ins(conn, "type_check", version_id=vid, seq=j, form=RT.FORM[c["form"]], content=c["content"])
        if c["form"] == "表达式":
            _store_literals_db(conn, c["content"], True, check_id=cid)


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
        description=entry.get("description"), sentence=entry["sentence"], language_version="9.12",
        upgrade_reason=reason_code, deprecated=1 if entry.get("deprecated") else 0,
        finalized_at="2026-12-10 00:00:00")
    if reason_code == "CASCADE":
        seen_causes = set()
        for seq, cause_text in enumerate(entry["causes"], 1):
            _, cvid, _, _ = _resolve_type_db(conn, cause_text)
            if cvid == vid or cvid in seen_causes:
                raise M.Bad("FORMAT_VALUE_INVALID")
            seen_causes.add(cvid)
            RT.ins(conn, "type_version_cause", version_id=vid, seq=seq, cause_version_id=cvid)
    _store_children_db(conn, vid, entry)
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
        vids.append(vid)
    for vid, t in zip(vids, pkg["types"]):
        _store_children_db(conn, vid, t)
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


def db_roundtrip(inp):
    try:
        has_pkg = any(k in inp for k in ("sample", "package", "text"))
        if has_pkg:
            pkg = M.parse(M.input_text(inp))
            M.read(pkg)
            if pkg["package"] == "内置":
                conn = RT.open_db(DDL_PATH)
                RT.store_builtin(conn, pkg)
                out_pkg = RT.load_builtin(conn)
                return {"ok": {"text": RT.text(out_pkg)}}
            conn = _open_with_builtin()
            if "finalized" in inp:
                M.need(isinstance(inp["finalized"], list) and len(inp["finalized"]) > 0, "FORMAT_STRUCTURE_INVALID")
                for e in inp["finalized"]:
                    ve = validate_finalized_entry(e, require_upgrade_reason=False)
                    store_finalized_db(conn, ve)
            did = store_design_db(conn, pkg)
            out_pkg = RT.load_design(conn, did)
            return {"ok": {"text": RT.text(out_pkg)}}
        M.need(isinstance(inp, dict) and "finalized" in inp, "FORMAT_KEY_MISSING")
        fin = inp["finalized"]
        M.need(isinstance(fin, list) and len(fin) > 0, "FORMAT_STRUCTURE_INVALID")
        validated = [validate_finalized_entry(e, require_upgrade_reason=True) for e in fin]
        conn = _open_with_builtin()
        vids = [store_finalized_db(conn, e) for e in validated]
        restored = [load_finalized_db(conn, vid) for vid in vids]
        return {"ok": {"text": json.dumps(restored, ensure_ascii=False, indent=2) + "\n"}}
    except M.Bad as b:
        return {"error": b.code}


def db_lookup(inp):
    conn = _open_with_builtin()
    for e in inp.get("finalized", []):
        ve = validate_finalized_entry(e, require_upgrade_reason=False)
        store_finalized_db(conn, ve)
    for dpkg in inp.get("designs", []):
        M.read(dpkg)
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
