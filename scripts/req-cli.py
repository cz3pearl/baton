#!/usr/bin/env python3
"""Baton 需求登记与状态更新命令行工具

优先调用本地 Baton Web 服务 HTTP 接口 (http://127.0.0.1:8080/api/requirements)；
当本地 Web 服务未启动时，自动退化通过本机 mysql 客户端直写 baton.requirement 表，确保需求不漏记。
"""

import argparse
import datetime
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_API_BASE = os.environ.get("BATON_API_BASE", "http://127.0.0.1:8080")
API_TOKEN = os.environ.get("BATON_API_TOKEN", "").strip()
DB_HOST = os.environ.get("BATON_DB_HOST", "127.0.0.1")
DB_PORT = os.environ.get("BATON_DB_PORT", "3306")
DB_USER = os.environ.get("BATON_DB_USERNAME", "root")
DB_PASS = os.environ.get("BATON_DB_PASSWORD", "")
DB_NAME = os.environ.get("BATON_DB_NAME", "baton")

VALID_STATUSES = {"CAPTURED", "IN_PROGRESS", "COMPLETED", "CANCELED"}
VALID_SOURCES = {"AI_CHAT", "WEB_UI", "API"}
REQ_CODE_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{1,31}$")


def derive_title(raw_desc: str) -> str:
    for line in raw_desc.splitlines():
        s = line.strip()
        if s:
            return s if len(s) <= 60 else s[:60] + "..."
    return "未命名需求"


def sql_utf8_literal(val):
    if val is None:
        return "NULL"
    hex_str = val.encode("utf-8").hex()
    return f"CONVERT(X'{hex_str}' USING utf8mb4)"


def find_mysql_bin() -> str:
    found = shutil.which("mysql")
    if found:
        return found
    for candidate in ("/opt/homebrew/bin/mysql", "/usr/local/bin/mysql"):
        if os.path.isfile(candidate) and os.access(candidate, os.X_OK):
            return candidate
    raise RuntimeError("未找到本机 mysql 客户端命令，且 Baton HTTP 服务未启动")


def run_mysql(sql: str) -> str:
    mysql_bin = find_mysql_bin()
    cmd = [
        mysql_bin,
        "-h", DB_HOST,
        "-P", str(DB_PORT),
        "-u", DB_USER,
        "--default-character-set=utf8mb4",
        "--batch",
        "--skip-column-names",
        DB_NAME,
    ]
    env = os.environ.copy()
    if DB_PASS:
        env["MYSQL_PWD"] = DB_PASS
    proc = subprocess.run(
        cmd,
        input=sql.encode("utf-8"),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        env=env,
        timeout=10,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"MySQL 执行失败: {err}")
    return proc.stdout.decode("utf-8", errors="replace").strip()


def try_http(method: str, path: str, payload=None):
    url = DEFAULT_API_BASE.rstrip("/") + path
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    headers = {"Content-Type": "application/json"}
    if API_TOKEN:
        headers["Authorization"] = f"Bearer {API_TOKEN}"
    req = urllib.request.Request(
        url,
        data=data,
        headers=headers,
        method=method,
    )
    try:
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            body = resp.read().decode("utf-8")
            return json.loads(body) if body else None
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        if e.code == 404 and "Requirement not found" not in err_body:
            return None
        raise RuntimeError(f"HTTP {e.code}: {err_body}") from e
    except urllib.error.URLError:
        return None


def cmd_create(args):
    raw_desc = (args.raw or "").strip()
    if not raw_desc:
        raise ValueError("--raw 原始需求描述不能为空")

    status = (args.status or "CAPTURED").upper()
    if status not in VALID_STATUSES:
        raise ValueError(f"不支持的状态: {status}")

    source = (args.source or "AI_CHAT").upper()
    if source not in VALID_SOURCES:
        raise ValueError(f"不支持的来源: {source}")

    title = (args.title or "").strip() or derive_title(raw_desc)
    title = title[:200]
    spec = args.spec.strip() if args.spec and args.spec.strip() else None
    conv_id = args.conversation_id.strip() if args.conversation_id and args.conversation_id.strip() else None
    delivery = args.delivery.strip() if args.delivery and args.delivery.strip() else None

    payload = {
        "title": title,
        "rawDescription": raw_desc,
        "clarifiedSpec": spec,
        "status": status,
        "source": source,
        "conversationId": conv_id,
        "deliveryNote": delivery,
    }
    if args.code:
        if not REQ_CODE_RE.match(args.code):
            raise ValueError(f"非法的 req_code: {args.code}")
        payload["reqCode"] = args.code

    http_res = try_http("POST", "/api/requirements", payload)
    if http_res is not None:
        print(json.dumps({"via": "http", "requirement": http_res}, ensure_ascii=False))
        return

    if args.code:
        req_code = args.code
    else:
        prefix = f"REQ-{datetime.date.today().strftime('%Y%m%d')}-"
        latest = run_mysql(
            f"SELECT req_code FROM requirement WHERE req_code LIKE '{prefix}%' ORDER BY req_code DESC LIMIT 1;"
        )
        seq = 1
        if latest and latest.startswith(prefix):
            try:
                seq = int(latest[len(prefix):]) + 1
            except ValueError:
                seq = 1
        req_code = f"{prefix}{seq:03d}"

    insert_sql = f"""
    INSERT INTO requirement
        (req_code, title, raw_description, clarified_spec, status, source, conversation_id, delivery_note)
    VALUES (
        {sql_utf8_literal(req_code)},
        {sql_utf8_literal(title)},
        {sql_utf8_literal(raw_desc)},
        {sql_utf8_literal(spec)},
        {sql_utf8_literal(status)},
        {sql_utf8_literal(source)},
        {sql_utf8_literal(conv_id)},
        {sql_utf8_literal(delivery)}
    );
    """
    run_mysql(insert_sql)
    print(json.dumps({"via": "mysql", "reqCode": req_code, "status": status, "title": title}, ensure_ascii=False))


def cmd_update(args):
    code = (args.code or "").strip()
    if not code or not REQ_CODE_RE.match(code):
        raise ValueError("必须提供合法的 --code (如 REQ-20261205-002)")

    payload = {}
    if args.title is not None:
        payload["title"] = args.title.strip()
    if args.raw is not None:
        payload["rawDescription"] = args.raw.strip()
    if args.spec is not None:
        payload["clarifiedSpec"] = args.spec.strip()
    if args.status is not None:
        st = args.status.strip().upper()
        if st not in VALID_STATUSES:
            raise ValueError(f"不支持的状态: {st}")
        payload["status"] = st
    if args.delivery is not None:
        payload["deliveryNote"] = args.delivery.strip()
    if args.conversation_id is not None:
        payload["conversationId"] = args.conversation_id.strip()

    if not payload:
        raise ValueError("未指定任何需要更新的字段")

    encoded_code = urllib.parse.quote(code, safe="")
    http_res = try_http("PUT", f"/api/requirements/by-code/{encoded_code}", payload)
    if http_res is not None:
        print(json.dumps({"via": "http", "requirement": http_res}, ensure_ascii=False))
        return

    sets = []
    col_map = {
        "title": "title",
        "rawDescription": "raw_description",
        "clarifiedSpec": "clarified_spec",
        "status": "status",
        "deliveryNote": "delivery_note",
        "conversationId": "conversation_id",
    }
    for k, v in payload.items():
        col = col_map[k]
        val_or_null = v if v != "" or k in ("title", "rawDescription", "status") else None
        sets.append(f"{col} = {sql_utf8_literal(val_or_null)}")
    sets.append("updated_at = CURRENT_TIMESTAMP")

    update_sql = f"""
    UPDATE requirement
    SET {', '.join(sets)}
    WHERE req_code = {sql_utf8_literal(code)};
    SELECT ROW_COUNT();
    """
    out = run_mysql(update_sql)
    print(json.dumps({"via": "mysql", "reqCode": code, "updated": out, "fields": list(payload.keys())}, ensure_ascii=False))


def cmd_list(args):
    params = {}
    if args.status:
        params["status"] = args.status.strip().upper()
    if args.keyword:
        params["keyword"] = args.keyword.strip()
    qs = ("?" + urllib.parse.urlencode(params)) if params else ""
    http_res = try_http("GET", f"/api/requirements{qs}")
    if http_res is not None:
        print(json.dumps({"via": "http", "count": len(http_res), "items": http_res}, ensure_ascii=False, indent=2))
        return

    where = ["1 = 1"]
    if "status" in params:
        where.append(f"status = {sql_utf8_literal(params['status'])}")
    if "keyword" in params:
        kw = f"%{params['keyword']}%"
        lit = sql_utf8_literal(kw)
        where.append(f"(req_code LIKE {lit} OR title LIKE {lit} OR raw_description LIKE {lit})")
    sql = f"""
    SELECT req_code, status, title, COALESCE(delivery_note, ''), created_at
    FROM requirement
    WHERE {' AND '.join(where)}
    ORDER BY id DESC;
    """
    out = run_mysql(sql)
    rows = []
    for line in out.splitlines():
        parts = line.split("\t")
        if len(parts) >= 5:
            rows.append({
                "reqCode": parts[0],
                "status": parts[1],
                "title": parts[2],
                "deliveryNote": parts[3] or None,
                "createdAt": parts[4],
            })
    print(json.dumps({"via": "mysql", "count": len(rows), "items": rows}, ensure_ascii=False, indent=2))


def main():
    parser = argparse.ArgumentParser(description="Baton Requirement CLI")
    sub = parser.add_subparsers(dest="subcmd", required=True)

    p_create = sub.add_parser("create", help="新增需求记录")
    p_create.add_argument("--code", help="可选指定需求编号")
    p_create.add_argument("--title", help="需求标题（省略则取首行摘要）")
    p_create.add_argument("--raw", required=True, help="用户原始需求描述全文")
    p_create.add_argument("--spec", help="澄清确认后的实施口径")
    p_create.add_argument("--status", default="CAPTURED", help="CAPTURED | IN_PROGRESS | COMPLETED | CANCELED")
    p_create.add_argument("--source", default="AI_CHAT", help="AI_CHAT | WEB_UI | API")
    p_create.add_argument("--conversation-id", help="关联会话ID")
    p_create.add_argument("--delivery", help="交付摘要 / Commit")
    p_create.set_defaults(func=cmd_create)

    p_update = sub.add_parser("update", help="按编号更新需求记录")
    p_update.add_argument("--code", required=True, help="需求编号 (如 REQ-20261205-002)")
    p_update.add_argument("--title", help="更新标题")
    p_update.add_argument("--raw", help="更新原始描述")
    p_update.add_argument("--spec", help="更新澄清确认口径")
    p_update.add_argument("--status", help="更新状态")
    p_update.add_argument("--conversation-id", help="更新关联会话ID")
    p_update.add_argument("--delivery", help="更新交付摘要 / Commit")
    p_update.set_defaults(func=cmd_update)

    p_list = sub.add_parser("list", help="查询需求记录")
    p_list.add_argument("--status", help="按状态筛选")
    p_list.add_argument("--keyword", help="按关键字搜索")
    p_list.set_defaults(func=cmd_list)

    args = parser.parse_args()
    try:
        args.func(args)
    except Exception as e:
        print(json.dumps({"error": str(e)}, ensure_ascii=False), file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
