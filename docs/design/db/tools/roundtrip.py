#!/usr/bin/env python3
"""验证类型库表结构：定义能无损存入、原样还原；约束能拒绝不合法的数据。

用法：
  1. 完整表结构、定稿模拟与约束反例验证：
     python3 roundtrip.py <type-library.sql> <types 目录>
  2. 种子迁移读出核对（在 SQLite 中依次执行建表迁移与种子迁移，还原内置包与 builtin.json 逐字比较）：
     python3 roundtrip.py --verify-seed <V5 建表迁移.sql> <V6 种子迁移.sql> <builtin.json>

做法：把 MySQL 的 DDL 机械地转成 SQLite（打开外键和 CHECK 约束）建库，然后
  1. 存入内置包 builtin.json 和两个设计包 samples.json、goal.json，再从表中还原成 JSON，与原文件逐字节比较；
  2. 模拟一次定稿：样例设计的草稿全部定稿为版本 1，设计内的引用锁定为版本，再还原核对；
     定稿后能为同一类型新开草稿，但同一时间只能有一份；
  3. 逐条注入违反约束的数据，确认每一条都被数据库拒绝。
MySQL、H2 特有的语法，在计划第 2.1 步建迁移时由真实数据库验证。
"""
import json
import os
import re
import sqlite3
import sys
from collections import OrderedDict

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "types", "tools"))
sys.path.insert(0, os.path.join(HERE, "..", "..", "..", "tests", "tools"))
import convert  # noqa: E402  复用交换格式的规范序列化
import reference_syntax as S  # noqa: E402  按句法树提取与锁定类型字面量（v9.12 V2）

QUANTITY = {"必填": "REQUIRED", "可选": "OPTIONAL", "列表": "LIST"}
SCOPE = {"本身": "SELF", "每项": "EACH", "整体": "WHOLE"}
FORM = {"自然语言": "NATURAL", "表达式": "EXPRESSION", "内置": "BUILTIN"}
BACK = {d: {v: k for k, v in m.items()} for d, m in (("q", QUANTITY), ("s", SCOPE), ("f", FORM))}


def extract_type_literals(text, is_expr):
    """从表达式或传参的值中按句法树提取类型字面量原文列表（文本字面量引号内与自然语言校验不算）。"""
    r = S.expression(text) if is_expr else S.arg_value(text)
    if "error" in r:
        return []
    out = []

    def walk(node):
        if isinstance(node, dict):
            if "type" in node and isinstance(node["type"], dict) and "kind" in node["type"]:
                t = node["type"]
                out.append(t["name"] + (f"@{t['version']}" if "version" in t else ""))
            for v in node.values():
                walk(v)
        elif isinstance(node, list):
            for v in node:
                walk(v)

    walk(r["ok"])
    return out


def rewrite_type_literals(text, is_expr, version_map):
    """按句法树替换类型字面量的版本号（version_map: 原写法 -> 新版本号），返回重新生成的规范文本。"""
    cap = "syntax.expression" if is_expr else "syntax.arg_value"
    r = S.expression(text) if is_expr else S.arg_value(text)
    if "error" in r:
        return text
    changed = False

    def walk(node):
        nonlocal changed
        if isinstance(node, dict):
            if "type" in node and isinstance(node["type"], dict) and "kind" in node["type"]:
                t = node["type"]
                raw = t["name"] + (f"@{t['version']}" if "version" in t else "")
                if raw in version_map:
                    t["version"] = version_map[raw]
                    changed = True
            for v in node.values():
                walk(v)
        elif isinstance(node, list):
            for v in node:
                walk(v)

    walk(r["ok"])
    return S.GENERATORS[cap](r["ok"]) if changed else text


# ---------- 建库 ----------

def mysql_to_sqlite(ddl):
    s = re.sub(r"--[^\n]*", "", ddl)
    s = re.sub(r"\s+COMMENT\s+'[^']*'", "", s)
    s = re.sub(r"\)\s*ENGINE=InnoDB[^;]*;", ");", s)
    s = s.replace("BIGINT NOT NULL AUTO_INCREMENT", "INTEGER PRIMARY KEY AUTOINCREMENT")
    s = re.sub(r"\n\s*PRIMARY KEY \(id\),", "", s)
    s = s.replace(" ON UPDATE CURRENT_TIMESTAMP", "")
    return s


def open_db(ddl_path):
    conn = sqlite3.connect(":memory:")
    conn.execute("PRAGMA foreign_keys = ON")
    conn.executescript(mysql_to_sqlite(open(ddl_path, encoding="utf-8").read()))
    return conn


def ins(conn, table, **cols):
    keys = list(cols)
    cur = conn.execute(f"INSERT INTO {table} ({', '.join(keys)}) VALUES ({', '.join('?' * len(keys))})",
                       [cols[k] for k in keys])
    return cur.lastrowid


def one(conn, sql, *args):
    rows = conn.execute(sql, args).fetchall()
    assert len(rows) == 1, (sql, args, rows)
    return rows[0]


# ---------- 存入 ----------

def resolve_type(conn, text, design_id=None):
    """类型名原文 → (type_ref_kind, type_version_ref_id, type_def_ref_id, type_path)"""
    if text.startswith("{"):
        assert text.endswith("}"), text
        return "DYNAMIC", None, None, text[1:-1]
    m = re.fullmatch(r"(def/[a-z0-9_/]+?)(?:@([1-9][0-9]*))?", text)
    assert m and (m.group(2) is None or int(m.group(2)) <= 2147483647), ("类型名写法不对", text)
    name, ver = m.group(1), m.group(2)
    row = conn.execute("SELECT id, kind FROM type_def WHERE full_name = ?", (name,)).fetchone()
    if name.startswith("def/core/"):
        assert row is not None and row[1] == "BUILTIN" and ver is None, text
        (vid,) = one(conn, "SELECT id FROM type_version WHERE type_id = ? AND status = 'BUILTIN'", row[0])
        return "VERSION", vid, None, None
    if ver is not None:
        assert row is not None and row[1] == "STATIC", text
        (vid,) = one(conn, "SELECT id FROM type_version WHERE type_id = ? AND status = 'FINAL' AND version_no = ?",
                     row[0], int(ver))
        return "VERSION", vid, None, None
    # 不带版本的静态类型：还没有 type_def 就登记一个；它是不是本设计的草稿在定稿时由 V3 检查
    tid = row[0] if row else ins(conn, "type_def", full_name=name, kind="STATIC")
    return "DRAFT", None, tid, None


def store_literals(conn, text, is_expr, design_id, **owner):
    for lit in extract_type_literals(text, is_expr):
        kind, vid, tid, _ = resolve_type(conn, lit, design_id)
        ins(conn, "type_literal_ref", literal_text=lit, ref_kind=kind,
            type_version_ref_id=vid, type_def_ref_id=tid, **owner)


def store_children(conn, vid, t, design_id):
    params = {}
    for i, p in enumerate(t.get("params", []), 1):
        kind, tv, td, _ = resolve_type(conn, p["type"], design_id)
        params[p["identifier"]] = ins(conn, "type_param", version_id=vid, seq=i, identifier=p["identifier"],
                                      name=p["name"], quantity=QUANTITY[p["quantity"]], type_ref_kind=kind,
                                      type_version_ref_id=tv, type_def_ref_id=td)
    fields = {}
    field_row_ids = []
    deferred_field_refs = []
    for i, f in enumerate(t["fields"], 1):
        cols = dict(version_id=vid, seq=i, identifier=f["identifier"], name=f["name"],
                    quantity=QUANTITY[f["quantity"]], description=f.get("description"))
        ls = f.get("list_spec")
        if ls:
            cols.update(min_items=ls["min_items"], max_items=ls.get("max_items"))
        if "ref_target" in f:
            rt = f["ref_target"]
            if rt.startswith("$"):
                cols.update(value_mode="REF", ref_param_id=params[rt[1:]])
                fid = ins(conn, "type_field", **cols)
            elif rt in fields:
                cols.update(value_mode="REF", ref_field_id=fields[rt])
                fid = ins(conn, "type_field", **cols)
            else:
                cols.update(value_mode="TYPE", type_ref_kind="DYNAMIC", type_path="_")
                fid = ins(conn, "type_field", **cols)
                deferred_field_refs.append((fid, rt))
        else:
            kind, tv, td, path = resolve_type(conn, f["type"], design_id)
            cols.update(value_mode="TYPE", type_ref_kind=kind, type_version_ref_id=tv,
                        type_def_ref_id=td, type_path=path)
            fid = ins(conn, "type_field", **cols)
        fields[f["identifier"]] = fid
        field_row_ids.append((fid, f))
    for fid, rt in deferred_field_refs:
        conn.execute(
            "UPDATE type_field SET value_mode = 'REF', type_ref_kind = NULL, type_path = NULL, "
            "ref_field_id = ? WHERE id = ?",
            (fields[rt], fid),
        )
    for fid, f in field_row_ids:
        for j, a in enumerate(f.get("arguments", []), 1):
            aid = ins(conn, "type_field_arg", field_id=fid, seq=j, param_identifier=a["param"],
                      value_text=a["value"])
            store_literals(conn, a["value"], False, design_id, arg_id=aid)
        for j, c in enumerate(f.get("field_checks", []), 1):
            cid = ins(conn, "type_field_check", field_id=fid, seq=j, scope=SCOPE[c["scope"]],
                      form=FORM[c["form"]], content=c["content"])
            if c["form"] == "表达式":
                store_literals(conn, c["content"], True, design_id, field_check_id=cid)
    for j, c in enumerate(t.get("type_checks", []), 1):
        assert c["scope"] == "本身"
        cid = ins(conn, "type_check", version_id=vid, seq=j, form=FORM[c["form"]], content=c["content"])
        if c["form"] == "表达式":
            store_literals(conn, c["content"], True, design_id, check_id=cid)


def store_builtin(conn, pkg):
    seq = 0
    for v in pkg["value_types"]:
        seq += 1
        tid = ins(conn, "type_def", full_name=v["identifier"], kind="BUILTIN")
        ins(conn, "type_version", type_id=tid, status="BUILTIN", unversioned_marker=1, category="VALUE",
            package_seq=seq, name=v["name"], description=v.get("description"),
            language_version=pkg["language_version"])
    vids = []
    for t in pkg["types"]:
        seq += 1
        tid = ins(conn, "type_def", full_name=t["identifier"], kind="BUILTIN")
        vids.append(ins(conn, "type_version", type_id=tid, status="BUILTIN", unversioned_marker=1,
                        category="COMPOSITE", package_seq=seq, name=t["name"], description=t.get("description"),
                        sentence=t["sentence"], language_version=pkg["language_version"]))
    for vid, t in zip(vids, pkg["types"]):
        store_children(conn, vid, t, None)


def store_design(conn, pkg):
    d = pkg["design"]
    did = ins(conn, "type_design", name=d["name"], description=d.get("description"), status="OPEN")
    vids = []
    for i, t in enumerate(pkg["types"], 1):
        row = conn.execute("SELECT id FROM type_def WHERE full_name = ?", (t["identifier"],)).fetchone()
        tid = row[0] if row else ins(conn, "type_def", full_name=t["identifier"], kind="STATIC")
        vids.append(ins(conn, "type_version", type_id=tid, status="DRAFT", unversioned_marker=1,
                        category="COMPOSITE", design_id=did, package_seq=i, name=t["name"],
                        description=t.get("description"), sentence=t["sentence"],
                        language_version=pkg["language_version"]))
    for vid, t in zip(vids, pkg["types"]):
        store_children(conn, vid, t, did)
    return did


# ---------- 还原 ----------

def render_type(conn, kind, tv, td, path):
    if kind == "DYNAMIC":
        return "{" + path + "}"
    if kind == "DRAFT":
        return one(conn, "SELECT full_name FROM type_def WHERE id = ?", td)[0]
    name, status, ver = one(conn, "SELECT d.full_name, v.status, v.version_no FROM type_version v "
                                  "JOIN type_def d ON d.id = v.type_id WHERE v.id = ?", tv)
    return name if status == "BUILTIN" else f"{name}@{ver}"


def load_type(conn, vid):
    name, tname, desc, sentence = one(conn, "SELECT d.full_name, v.name, v.description, v.sentence "
                                            "FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE v.id = ?", vid)
    t = {"identifier": name, "name": tname, "description": desc, "sentence": sentence}
    t["params"] = [{"identifier": r[0], "name": r[1], "quantity": BACK["q"][r[2]], "type": render_type(conn, *r[3:])}
                   for r in conn.execute("SELECT identifier, name, quantity, type_ref_kind, type_version_ref_id, "
                                         "type_def_ref_id, NULL FROM type_param WHERE version_id = ? ORDER BY seq",
                                         (vid,))]
    fields = []
    for r in conn.execute("SELECT id, identifier, name, quantity, min_items, max_items, value_mode, type_ref_kind, "
                          "type_version_ref_id, type_def_ref_id, type_path, ref_field_id, ref_param_id, description "
                          "FROM type_field WHERE version_id = ? ORDER BY seq", (vid,)).fetchall():
        (fid, ident, fname, q, mn, mx, mode, kind, tv, td, path, rf, rp, fdesc) = r
        f = {"identifier": ident, "name": fname, "quantity": BACK["q"][q], "description": fdesc}
        if q == "LIST":
            f["list_spec"] = {"min_items": mn, "max_items": mx}
        if mode == "REF":
            if rf is not None:
                f["ref_target"] = one(conn, "SELECT identifier FROM type_field WHERE id = ?", rf)[0]
            else:
                f["ref_target"] = "$" + one(conn, "SELECT identifier FROM type_param WHERE id = ?", rp)[0]
        else:
            f["type"] = render_type(conn, kind, tv, td, path)
        f["arguments"] = [{"param": a, "value": b} for a, b in conn.execute(
            "SELECT param_identifier, value_text FROM type_field_arg WHERE field_id = ? ORDER BY seq", (fid,))]
        f["field_checks"] = [{"scope": BACK["s"][s], "form": BACK["f"][fm], "content": c} for s, fm, c in conn.execute(
            "SELECT scope, form, content FROM type_field_check WHERE field_id = ? ORDER BY seq", (fid,))]
        if f.get("list_spec") and f["list_spec"]["max_items"] is None:
            del f["list_spec"]["max_items"]
        fields.append(f)
    t["fields"] = fields
    t["type_checks"] = [{"scope": "本身", "form": BACK["f"][fm], "content": c} for fm, c in conn.execute(
        "SELECT form, content FROM type_check WHERE version_id = ? ORDER BY seq", (vid,))]
    return convert.canon_type(t)


def language_version(conn, where, *args):
    vs = {r[0] for r in conn.execute(f"SELECT DISTINCT language_version FROM type_version v WHERE {where}", args)}
    assert len(vs) == 1, vs
    return vs.pop()


def load_builtin(conn):
    pkg = OrderedDict()
    pkg["format"] = "baton-types/2"
    pkg["language_version"] = language_version(conn, "status = 'BUILTIN'")
    pkg["package"] = "内置"
    rows = conn.execute("SELECT v.id, v.category, d.full_name, v.name, v.description FROM type_version v "
                        "JOIN type_def d ON d.id = v.type_id WHERE v.status = 'BUILTIN' ORDER BY v.package_seq").fetchall()
    pkg["value_types"] = [convert.ordered({"identifier": r[2], "name": r[3], "description": r[4]},
                                          convert.VALUE_TYPE_KEYS) for r in rows if r[1] == "VALUE"]
    pkg["types"] = [load_type(conn, r[0]) for r in rows if r[1] == "COMPOSITE"]
    return pkg


def load_design(conn, did):
    pkg = OrderedDict()
    pkg["format"] = "baton-types/2"
    pkg["language_version"] = language_version(conn, "design_id = ?", did)
    pkg["package"] = "设计"
    name, desc = one(conn, "SELECT name, description FROM type_design WHERE id = ?", did)
    pkg["design"] = OrderedDict([("name", name)] + ([("description", desc)] if desc else []))
    pkg["types"] = [load_type(conn, r[0]) for r in conn.execute(
        "SELECT id FROM type_version WHERE design_id = ? ORDER BY package_seq", (did,))]
    return pkg


def text(pkg):
    return json.dumps(pkg, ensure_ascii=False, indent=2) + "\n"


# ---------- 定稿模拟 ----------

def finalize_design(conn, did):
    """把设计内的草稿全部定稿为下一个版本号，并把设计内不带版本的引用锁定为刚定稿的版本（V2）。"""
    drafts = conn.execute("SELECT v.id, v.type_id, d.full_name FROM type_version v JOIN type_def d ON d.id = v.type_id "
                          "WHERE v.design_id = ? AND v.status = 'DRAFT'", (did,)).fetchall()
    for vid, tid, _ in drafts:
        (n,) = one(conn, "SELECT COALESCE(MAX(version_no), 0) + 1 FROM type_version WHERE type_id = ?", tid)
        conn.execute("UPDATE type_version SET status = 'FINAL', version_no = ?, unversioned_marker = NULL, "
                     "finalized_at = CURRENT_TIMESTAMP, upgrade_reason = 'SELF' WHERE id = ?", (n, vid))
    new_version = {tid: vid for vid, tid, _ in drafts}
    names = {tid: name for _, tid, name in drafts}
    for table in ("type_param", "type_field", "type_literal_ref"):
        kind_col = "ref_kind" if table == "type_literal_ref" else "type_ref_kind"
        for rid, td in conn.execute(f"SELECT id, type_def_ref_id FROM {table} WHERE {kind_col} = 'DRAFT'").fetchall():
            if td not in new_version:
                continue  # 别的设计里的草稿引用
            conn.execute(f"UPDATE {table} SET {kind_col} = 'VERSION', type_version_ref_id = ?, type_def_ref_id = NULL "
                         f"WHERE id = ?", (new_version[td], rid))
    # 原文中的类型字面量也按句法树锁定版本（不改动文本字面量引号内与自然语言校验中的文字）
    ver_map = {name: 1 for name in names.values()}
    for rid, lit in conn.execute("SELECT id, literal_text FROM type_literal_ref").fetchall():
        if lit in ver_map:
            conn.execute("UPDATE type_literal_ref SET literal_text = ? WHERE id = ?", (f"{lit}@1", rid))
    for table in ("type_check", "type_field_check"):
        for rid, val in conn.execute(f"SELECT id, content FROM {table} WHERE form = 'EXPRESSION'").fetchall():
            new = rewrite_type_literals(val, True, ver_map)
            if new != val:
                conn.execute(f"UPDATE {table} SET content = ? WHERE id = ?", (new, rid))
    for rid, val in conn.execute("SELECT id, value_text FROM type_field_arg").fetchall():
        new = rewrite_type_literals(val, False, ver_map)
        if new != val:
            conn.execute("UPDATE type_field_arg SET value_text = ? WHERE id = ?", (new, rid))
    conn.execute("UPDATE type_design SET status = 'FINALIZED', finalized_at = CURRENT_TIMESTAMP WHERE id = ?", (did,))
    return names


# ---------- 约束反例 ----------

def negative_cases(conn, ids):
    """每一条都应被数据库拒绝，且报错信息必须命中预期的约束或列名。ids：已有数据中可用作外键的行号。"""
    person_def, draft_vid, field_id, design_id, text_vid = (
        ids["person_def"], ids["draft_vid"], ids["field_id"], ids["design_id"], ids["text_vid"])
    base_field = dict(version_id=draft_vid, name="新字段", identifier="new_field", seq=99, quantity="REQUIRED",
                      value_mode="TYPE", type_ref_kind="VERSION", type_version_ref_id=text_vid)
    cases = [
        ("一个类型同时两份草稿", "type_version", dict(type_id=person_def, status="DRAFT", unversioned_marker=1,
            category="COMPOSITE", design_id=design_id, package_seq=98, name="人", sentence="{x}", language_version="9.3"),
            "type_version.type_id, type_version.unversioned_marker"),
        ("草稿没有所属设计", "type_version", dict(type_id=ids["new_def"], status="DRAFT", unversioned_marker=1,
            category="COMPOSITE", package_seq=1, name="新", sentence="{x}", language_version="9.3"),
            "chk_type_version_status"),
        ("定稿版本没有版本号", "type_version", dict(type_id=ids["new_def"], status="FINAL", category="COMPOSITE",
            name="新", sentence="{x}", language_version="9.3", finalized_at="2026-12-10", upgrade_reason="SELF"),
            "chk_type_version_status"),
        ("定稿版本重复版本号", "type_version", dict(type_id=ids["final_def"], status="FINAL", version_no=1,
            category="COMPOSITE", name="新", sentence="{x}", language_version="9.3", finalized_at="2026-12-10",
            upgrade_reason="SELF"),
            "type_version.type_id, type_version.version_no"),
        ("升级原因取值不对", "type_version", dict(type_id=ids["final_def"], status="FINAL", version_no=7,
            category="COMPOSITE", name="新", sentence="{x}", language_version="9.3", finalized_at="2026-12-10",
            upgrade_reason="MANUAL"),
            "chk_type_version_upgrade"),
        ("原因顺序小于 1", "type_version_cause", dict(version_id=ids["cascade_vid"], seq=0,
            cause_version_id=ids["team_vid"]),
            "chk_type_version_cause_seq"),
        ("同一版本原因顺序重复", "type_version_cause", dict(version_id=ids["cascade_vid"], seq=1,
            cause_version_id=ids["team_vid"]),
            "type_version_cause.version_id, type_version_cause.seq"),
        ("同一版本同一原因重复", "type_version_cause", dict(version_id=ids["cascade_vid"], seq=3,
            cause_version_id=ids["cause1_vid"]),
            "type_version_cause.version_id, type_version_cause.cause_version_id"),
        ("原因版本指向自身", "type_version_cause", dict(version_id=ids["cascade_vid"], seq=3,
            cause_version_id=ids["cascade_vid"]),
            "chk_type_version_cause_not_self"),
        ("原因版本指向不存在的版本（外键）", "type_version_cause", dict(version_id=ids["cascade_vid"], seq=3,
            cause_version_id=999999),
            "FOREIGN KEY"),
        ("草稿升级原因写成自身修改", "type_version", dict(type_id=ids["new_def"], status="DRAFT", unversioned_marker=1,
            category="COMPOSITE", design_id=design_id, package_seq=94, name="新", sentence="{x}",
            language_version="9.3", upgrade_reason="SELF"),
            "chk_type_version_status"),
        ("草稿标为不再推荐", "type_version", dict(type_id=ids["new_def"], status="DRAFT", unversioned_marker=1,
            category="COMPOSITE", design_id=design_id, package_seq=97, name="新", sentence="{x}",
            language_version="9.3", deprecated=1),
            "chk_type_version_status"),
        ("静态类型做成值类型", "type_version", dict(type_id=ids["new_def"], status="DRAFT", unversioned_marker=1,
            category="VALUE", design_id=design_id, package_seq=96, name="新", language_version="9.3"),
            "chk_type_version_category"),
        ("复合类型没有定义句", "type_version", dict(type_id=ids["new_def"], status="DRAFT", unversioned_marker=1,
            category="COMPOSITE", design_id=design_id, package_seq=95, name="新", language_version="9.3"),
            "chk_type_version_category"),
        ("同一内置类型两行", "type_version", dict(type_id=ids["text_def"], status="BUILTIN", unversioned_marker=1,
            category="VALUE", package_seq=99, name="文本", language_version="9.3"),
            "type_version.type_id, type_version.unversioned_marker"),
        ("自定义类型放在 def/core/ 下（S17）", "type_def", dict(full_name="def/core/my_type", kind="STATIC"),
            "chk_type_def_kind"),
        ("内置类型不在 def/core/ 下", "type_def", dict(full_name="def/sample/x", kind="BUILTIN"),
            "chk_type_def_kind"),
        ("类型全名重复", "type_def", dict(full_name="def/sample/basic/person", kind="STATIC"),
            "type_def.full_name"),
        ("设计名称重复", "type_design", dict(name="第二个设计", status="OPEN"),
            "type_design.name"),
        ("已定稿的设计没有定稿时间", "type_design", dict(name="x", status="FINALIZED"),
            "chk_type_design_status"),
        ("设计状态取值不对", "type_design", dict(name="x", status="DONE"),
            "chk_type_design_status"),
        ("列表字段没写至少几项（S6）", "type_field", dict(base_field, quantity="LIST"),
            "chk_type_field_quantity"),
        ("非列表字段写了至少几项", "type_field", dict(base_field, min_items=1),
            "chk_type_field_quantity"),
        ("最多几项小于至少几项（S6）", "type_field", dict(base_field, quantity="LIST", min_items=3, max_items=2),
            "chk_type_field_quantity"),
        ("至少几项为负数", "type_field", dict(base_field, quantity="LIST", min_items=-1),
            "chk_type_field_quantity"),
        ("最多几项为 0（S6）", "type_field", dict(base_field, quantity="LIST", min_items=0, max_items=0),
            "chk_type_field_quantity"),
        ("数量取值不对", "type_field", dict(base_field, quantity="MANY"),
            "chk_type_field_quantity"),
        ("自己存值的字段又写了引用目标", "type_field", dict(base_field, ref_field_id=field_id),
            "chk_type_field_value_mode"),
        ("引用字段同时引用字段和参数", "type_field", dict(base_field, value_mode="REF", type_ref_kind=None,
            type_version_ref_id=None, ref_field_id=field_id, ref_param_id=ids["param_id"]),
            "chk_type_field_value_mode"),
        ("引用字段又写了类型", "type_field", dict(base_field, value_mode="REF", ref_field_id=field_id),
            "chk_type_field_value_mode"),
        ("动态类型没有路径", "type_field", dict(base_field, type_ref_kind="DYNAMIC", type_version_ref_id=None),
            "chk_type_field_value_mode"),
        ("类型引用指向不存在的版本（外键）", "type_field", dict(base_field, type_version_ref_id=999999),
            "FOREIGN KEY"),
        ("字段标识符重复（S20 的一半）", "type_field", dict(base_field, identifier="name"),
            "type_field.version_id, type_field.identifier"),
        ("字段名称重复", "type_field", dict(base_field, name="姓名"),
            "type_field.version_id, type_field.name"),
        ("字段顺序号重复", "type_field", dict(base_field, seq=1),
            "type_field.version_id, type_field.seq"),
        ("参数用动态类型", "type_param", dict(version_id=draft_vid, seq=9, identifier="p", name="p",
            quantity="REQUIRED", type_ref_kind="DYNAMIC"),
            "chk_type_param_type_ref"),
        ("参数标识符重复", "type_param", dict(version_id=ids["task_vid"], seq=9, identifier="candidates", name="p",
            quantity="REQUIRED", type_ref_kind="VERSION", type_version_ref_id=text_vid),
            "type_param.version_id, type_param.identifier"),
        ("参数名称重复（S20）", "type_param", dict(version_id=ids["task_vid"], seq=9, identifier="other", name="候选人",
            quantity="REQUIRED", type_ref_kind="VERSION", type_version_ref_id=text_vid),
            "type_param.version_id, type_param.name"),
        ("同一参数传了两次（S7 的一半）", "type_field_arg", dict(field_id=ids["arg_field_id"], seq=9,
            param_identifier="candidates", value_text="{$people}"),
            "type_field_arg.field_id, type_field_arg.param_identifier"),
        ("字段校验作用对象取值不对", "type_field_check", dict(field_id=field_id, seq=9, scope="ALL",
            form="EXPRESSION", content="{x} 为空"),
            "chk_type_field_check_scope"),
        ("校验写法取值不对", "type_check", dict(version_id=draft_vid, seq=9, form="SQL", content="x"),
            "chk_type_check_form"),
        ("类型字面量同时属于两处", "type_literal_ref", dict(check_id=ids["check_id"], arg_id=ids["arg_id"],
            literal_text="def/core/text", ref_kind="VERSION", type_version_ref_id=text_vid),
            "chk_type_literal_ref_owner"),
        ("类型字面量不属于任何一处", "type_literal_ref", dict(literal_text="def/core/text", ref_kind="VERSION",
            type_version_ref_id=text_vid),
            "chk_type_literal_ref_owner"),
    ]
    missed = []
    for title, table, cols, expected_err in cases:
        cols = {k: v for k, v in cols.items() if v is not None}
        try:
            conn.execute("SAVEPOINT s")
            ins(conn, table, **cols)
            missed.append(title)
        except sqlite3.IntegrityError as exc:
            if expected_err not in str(exc):
                missed.append(f"{title}（拦在 {exc}，预期含 {expected_err}）")
        finally:
            conn.execute("ROLLBACK TO s")
            conn.execute("RELEASE s")
    # 删除被引用的版本（外键不设级联，应被拒绝）
    try:
        conn.execute("DELETE FROM type_version WHERE id = ?", (text_vid,))
        missed.append("删除被引用的内置类型")
    except sqlite3.IntegrityError as exc:
        if "FOREIGN KEY" not in str(exc):
            missed.append(f"删除被引用的内置类型（拦在 {exc}，预期含 FOREIGN KEY）")
    return len(cases) + 1, missed


def verify_seed_migrations(ddl_path, seed_sql_path, builtin_json_path):
    """在 SQLite 中依次执行建表迁移与种子迁移，按外键还原内置包并与 builtin.json 逐字比较。"""
    conn = open_db(ddl_path)
    seed_sql = open(seed_sql_path, encoding="utf-8").read()
    conn.executescript(seed_sql)
    conn.commit()
    fk_errors = conn.execute("PRAGMA foreign_key_check").fetchall()
    if fk_errors:
        print(f"外键检查失败：{fk_errors}")
        sys.exit(1)

    counts = {t: conn.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] for t in (
        "type_def", "type_version", "type_param", "type_field", "type_field_arg", "type_check",
        "type_field_check", "type_literal_ref")}
    print("种子迁移行数：" + "，".join(f"{k} {v}" for k, v in counts.items()))

    expected_text = open(builtin_json_path, encoding="utf-8").read()
    restored_text = text(load_builtin(conn))
    same = restored_text == expected_text
    print(f"种子迁移还原 builtin.json：{'逐字节一致' if same else '不一致'}")
    print("全部通过" if same else "有问题")
    sys.exit(0 if same else 1)


def main():
    if len(sys.argv) >= 2 and sys.argv[1] == "--verify-seed":
        if len(sys.argv) != 5:
            print("用法：python3 roundtrip.py --verify-seed <V5 建表迁移.sql> <V6 种子迁移.sql> <builtin.json>",
                  file=sys.stderr)
            sys.exit(2)
        verify_seed_migrations(sys.argv[2], sys.argv[3], sys.argv[4])
        return
    ddl, types_dir = sys.argv[1], sys.argv[2]
    conn = open_db(ddl)
    ok = True
    files = {n: open(os.path.join(types_dir, n + ".json"), encoding="utf-8").read() for n in ("builtin", "samples", "goal")}
    pkgs = {n: json.loads(s, object_pairs_hook=OrderedDict) for n, s in files.items()}

    store_builtin(conn, pkgs["builtin"])
    dids = {n: store_design(conn, pkgs[n]) for n in ("samples", "goal")}
    conn.commit()
    assert conn.execute("PRAGMA foreign_key_check").fetchall() == []

    # 1. 往返
    results = [("builtin", text(load_builtin(conn)))] + [(n, text(load_design(conn, dids[n]))) for n in ("samples", "goal")]
    for n, out in results:
        same = out == files[n]
        ok &= same
        print(f"往返 {n}.json：{'逐字节一致' if same else '不一致'}")
    counts = {t: conn.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] for t in (
        "type_def", "type_version", "type_param", "type_field", "type_field_arg", "type_check",
        "type_field_check", "type_literal_ref")}
    print("行数：" + "，".join(f"{k} {v}" for k, v in counts.items()))

    # 2. 定稿模拟
    names = finalize_design(conn, dids["samples"])
    expect = files["samples"]
    for name in sorted(names.values(), key=len, reverse=True):
        # 引用处加上 @1；类型自己的 identifier 是全名，不带版本
        expect = re.sub(r'(?<!"identifier": )"' + re.escape(name) + '"', '"' + name + '@1"', expect)
    got = text(load_design(conn, dids["samples"]))
    same = got == expect
    ok &= same
    print(f"定稿：样例设计 {len(names)} 份草稿定稿为版本 1，设计内引用全部锁定为 @1：{'一致' if same else '不一致'}")
    left = conn.execute("SELECT COUNT(*) FROM type_field WHERE type_ref_kind = 'DRAFT' AND version_id IN "
                        "(SELECT id FROM type_version WHERE status = 'FINAL')").fetchone()[0]
    ok &= left == 0
    assert conn.execute("PRAGMA foreign_key_check").fetchall() == []
    design2 = ins(conn, "type_design", name="第二个设计", status="OPEN")
    person_def = one(conn, "SELECT id FROM type_def WHERE full_name = 'def/sample/basic/person'")[0]
    person_v1 = one(conn, "SELECT id FROM type_version WHERE type_id = ? AND version_no = 1", person_def)[0]
    task_def = one(conn, "SELECT id FROM type_def WHERE full_name = 'def/sample/param/task'")[0]
    task_v1 = one(conn, "SELECT id FROM type_version WHERE type_id = ? AND version_no = 1", task_def)[0]
    ms_def = one(conn, "SELECT id FROM type_def WHERE full_name = 'def/sample/param/milestone'")[0]
    cascade_vid = ins(conn, "type_version", type_id=ms_def, status="FINAL", version_no=2, category="COMPOSITE",
                      name="里程碑", sentence="{milestone_name}", language_version="9.3", finalized_at="2026-12-10",
                      upgrade_reason="CASCADE")
    ins(conn, "type_version_cause", version_id=cascade_vid, seq=1, cause_version_id=person_v1)
    ins(conn, "type_version_cause", version_id=cascade_vid, seq=2, cause_version_id=task_v1)
    draft2 = ins(conn, "type_version", type_id=person_def, status="DRAFT", unversioned_marker=1, category="COMPOSITE",
                 design_id=design2, package_seq=1, name="人", sentence="{name}", language_version="9.3")
    cascade_design = ins(conn, "type_design", name="级联：第二个设计", status="OPEN")
    team_def = one(conn, "SELECT id FROM type_def WHERE full_name = 'def/sample/list/team'")[0]
    team_v1 = one(conn, "SELECT id FROM type_version WHERE type_id = ? AND version_no = 1", team_def)[0]
    cascade_draft = ins(conn, "type_version", type_id=team_def, status="DRAFT", unversioned_marker=1,
                        category="COMPOSITE", design_id=cascade_design, package_seq=1, name="团队",
                        sentence="{team_name}", language_version="9.3", upgrade_reason="CASCADE")
    ins(conn, "type_version_cause", version_id=cascade_draft, seq=1, cause_version_id=person_v1)
    assert conn.execute("PRAGMA foreign_key_check").fetchall() == []
    print("定稿后为同一类型新开草稿、级联版本记录多个原因、级联草稿预记 CASCADE 并挂原因：可以")

    # 3. 约束反例
    ids = {
        "person_def": person_def,
        "draft_vid": draft2,
        "design_id": design2,
        "new_def": ins(conn, "type_def", full_name="def/sample/new_type", kind="STATIC"),
        "final_def": person_def,
        "cascade_vid": cascade_vid,
        "cause1_vid": person_v1,
        "team_vid": team_v1,
        "text_def": one(conn, "SELECT id FROM type_def WHERE full_name = 'def/core/text'")[0],
        "text_vid": one(conn, "SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id "
                              "WHERE d.full_name = 'def/core/text'")[0],
        "task_vid": one(conn, "SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id "
                              "WHERE d.full_name = 'def/sample/param/task'")[0],
    }
    ins(conn, "type_field", version_id=draft2, seq=1, identifier="name", name="姓名", quantity="REQUIRED",
        value_mode="TYPE", type_ref_kind="VERSION", type_version_ref_id=ids["text_vid"])
    ids["field_id"] = one(conn, "SELECT id FROM type_field WHERE version_id = ? AND identifier = 'name'", draft2)[0]
    ids["param_id"] = one(conn, "SELECT id FROM type_param WHERE identifier = 'candidates'")[0]
    ids["arg_field_id"], ids["arg_id"] = one(conn, "SELECT field_id, id FROM type_field_arg WHERE param_identifier = "
                                                   "'candidates'")
    ids["check_id"] = one(conn, "SELECT MIN(id) FROM type_check")[0]
    total, missed = negative_cases(conn, ids)
    ok &= not missed
    print(f"约束反例：{total} 条，被拒绝 {total - len(missed)} 条" + ("" if not missed else "；没拦住：" + "、".join(missed)))

    print("全部通过" if ok else "有问题")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
