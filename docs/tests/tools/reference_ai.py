#!/usr/bin/env python3
"""AI 调用框架、假 AI 脚本格式 baton-fake-ai/1 与留痕缓存的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》一、3，一、5，五、11，第六部分（原则 1–6 及全部 17 种调用清单）及库表设计原则 R7，
以及 docs/tests/README.md 第三节第 8 小节（二）4、（三）、（四）、（九）：
直接复用 reference_lex、reference_model、reference_check、reference_link、reference_eval、reference_prob，
实现带重复键拒绝的严格 JSON 解析器、无状态能力 ai.validate_script，以及有状态能力 ai.call、ai.call_sequence
（示例调用 "抽取" 的固定输入/固定 JSON 输出校验、去实例标识 SHA-256 缓存指纹、ai_cache 命中复用与不合格拒绝、
ai_call_log 五分支确定性留痕、前置 state 联合校验与后状态机械核对）。
"""
from collections import OrderedDict
import copy
import hashlib
import json
import os
import re

import reference_check as C
import reference_eval as EVAL
import reference_lex as L
import reference_link as RL
import reference_model as M
import reference_prob as PROB
import reference_src as SRC
import reference_syntax as S

CaseStateError = RL.CaseStateError

HERE = os.path.dirname(os.path.abspath(__file__))
README_PATH = os.path.normpath(os.path.join(HERE, "..", "README.md"))
V1_MIGRATION_PATH = os.path.normpath(
    os.path.join(HERE, "..", "..", "..", "server", "src", "main", "resources", "db", "migration", "V1__baseline_schema.sql")
)

GENERATION_CALL_KINDS = (
    "抽取",
    "选择",
    "定位出处",
    "列项",
    "推断",
    "动态定义",
    "生成引导问题",
)

JUDGMENT_CALL_KINDS = (
    "字段校验（自然语言）",
    "类型校验（自然语言）",
    "推断核验",
    "回查核验（归属）",
    "列全核验",
    "还原检查",
    "动态定义的还原检查",
    "定义失败的排查",
    "收敛核验",
    "影响范围判定",
)

ALL_17_CALL_KINDS = set(GENERATION_CALL_KINDS) | set(JUDGMENT_CALL_KINDS)
assert len(ALL_17_CALL_KINDS) == 17

IMPLEMENTED_CALL_KINDS = {
    "抽取",
    "选择",
    "定位出处",
    "列项",
    "列全核验",
    "字段校验（自然语言）",
    "类型校验（自然语言）",
    "还原检查",
    "回查核验（归属）",
    "推断",
    "推断核验",
    "生成引导问题",
    "影响范围判定",
}

KEY_IDENT_64_RE = re.compile(r"^[a-zA-Z0-9._-]{1,64}$")
PROMPT_VER_32_RE = re.compile(r"^[a-zA-Z0-9._-]{1,32}$")
HEX_64_RE = re.compile(r"^[0-9a-f]{64}$")
NAME_OK_RE = re.compile(rf"^\$?{L.IDENT}(?:\.{L.IDENT})*$")


def _load_ai_schema_metadata(v1_path, readme_path):
    """从 V1 基线迁移与 README 第三节第 8 小节步骤 4.5 的 SQL 代码块机械读取列宽与通道协议类型。"""
    with open(v1_path, encoding="utf-8") as fh:
        v1_sql = fh.read()

    widths = {}
    for m in re.finditer(r"CREATE TABLE IF NOT EXISTS (\w+)\s*\((.*?)\)\s*ENGINE=", v1_sql, re.S):
        tname, body = m.group(1), m.group(2)
        if tname in ("ai_provider_config", "ai_model_instance", "ai_call_log"):
            widths[tname] = {
                cm.group(1): int(cm.group(2))
                for cm in re.finditer(r"^\s*(\w+)\s+(?:VARCHAR|CHAR)\((\d+)\)", body, re.M)
            }

    m_prov = re.search(r"provider_type\s+VARCHAR\(\d+\)\s+NOT NULL\s+COMMENT\s+'协议类型:\s*([^']+)'", v1_sql)
    assert m_prov is not None, f"未能在 {v1_path} 解析 ai_provider_config.provider_type 注释"
    v1_provider_types = {p.strip() for p in m_prov.group(1).split("|") if p.strip()}
    assert len(v1_provider_types) == 6, f"V1 协议类型数量应为 6，实际为 {v1_provider_types}"

    with open(readme_path, encoding="utf-8") as fh:
        readme = fh.read()
    section_pos = readme.find("### 8. 运行底座（计划 4.1–4.6）")
    assert section_pos >= 0, f"未能在 {readme_path} 找到第三节第 8 小节标题"
    anchor = "4. **步骤 `4.5` 建表与扩展："
    pos = readme.find(anchor, section_pos)
    assert pos >= 0, f"未能在 {readme_path} 找到步骤 4.5 建表锚点"
    fence_start = "```sql\n"
    s = readme.find(fence_start, pos)
    assert s > pos
    s += len(fence_start)
    e = readme.find("\n```", s)
    assert e > s
    ddl_45 = readme[s:e]

    for m in re.finditer(r"CREATE TABLE (\w+)\s*\((.*?)\)\s*ENGINE=", ddl_45, re.S):
        tname, body = m.group(1), m.group(2)
        widths[tname] = {
            cm.group(1): int(cm.group(2))
            for cm in re.finditer(r"^\s*(\w+)\s+(?:VARCHAR|CHAR)\((\d+)\)", body, re.M)
        }
    for cm in re.finditer(r"ALTER TABLE (\w+)\s+ADD COLUMN\s+(\w+)\s+(?:VARCHAR|CHAR)\((\d+)\)", ddl_45):
        widths.setdefault(cm.group(1), {})[cm.group(2)] = int(cm.group(3))

    assert {"ai_provider_config", "ai_model_instance", "ai_call_log", "ai_cache"} <= set(widths.keys())
    return widths, v1_provider_types


AI_COLUMN_WIDTHS, V1_PROVIDER_TYPES = _load_ai_schema_metadata(V1_MIGRATION_PATH, README_PATH)
ALLOWED_STATE_PROVIDER_TYPES = V1_PROVIDER_TYPES


# =====================================================================
# 带重复键拒绝的严格 JSON 解析器与紧凑规范序列化
# =====================================================================

def _strict_json_loads(text, err_code):
    """严格解析 JSON 文本：拒绝同一对象内重复键、拒绝 NaN/Infinity、拒绝尾随多余字符。失败抛 M.Bad(err_code)。"""
    if not isinstance(text, str):
        raise M.Bad(err_code)

    def _no_dup_pairs(pairs):
        keys = [k for k, _ in pairs]
        if len(keys) != len(set(keys)):
            raise M.Bad(err_code)
        return OrderedDict(pairs)

    def _no_constant(_name):
        raise M.Bad(err_code)

    try:
        return json.loads(text, object_pairs_hook=_no_dup_pairs, parse_constant=_no_constant)
    except json.JSONDecodeError:
        raise M.Bad(err_code)


def _compact_json(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def _plain_text_ok(val, quotes=False):
    try:
        M.text_ok(val, quotes=quotes)
        return True
    except M.Bad:
        return False


def _non_blank_no_control(val):
    return isinstance(val, str) and val.strip() != "" and not L.has_control(val)


def _ensure_json_value(val, err_code):
    """确认 Python 内存中传入的 reply_json 是合法 JSON 值类型（不含自定义对象、NaN/Infinity）。"""
    if val is None or isinstance(val, (bool, int, str)):
        return
    if isinstance(val, float):
        if val != val or val in (float("inf"), float("-inf")):
            raise M.Bad(err_code)
        return
    if isinstance(val, list):
        for item in val:
            _ensure_json_value(item, err_code)
        return
    if isinstance(val, dict):
        for k, v in val.items():
            if not isinstance(k, str):
                raise M.Bad(err_code)
            _ensure_json_value(v, err_code)
        return
    raise M.Bad(err_code)


# =====================================================================
# 假 AI 脚本格式 baton-fake-ai/1 白名单校验与规范化（ai.validate_script）
# =====================================================================

def validate_fake_ai_script_obj(script_obj):
    """按第 1–2 层白名单校验 baton-fake-ai/1 脚本对象，返回规范化 OrderedDict；失败抛 M.Bad(错误码)。"""
    if not isinstance(script_obj, dict) or not script_obj:
        raise M.Bad("FORMAT_STRUCTURE_INVALID")
    for k, v in script_obj.items():
        if v is None or v == {}:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if k != "steps" and v == []:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")

    for k in script_obj:
        if k not in ("format", "steps"):
            raise M.Bad("FORMAT_KEY_UNKNOWN")
    for k in ("format", "steps"):
        if k not in script_obj:
            raise M.Bad("FORMAT_KEY_MISSING")

    fmt = script_obj["format"]
    if not isinstance(fmt, str):
        raise M.Bad("FORMAT_VALUE_INVALID")
    if fmt != "baton-fake-ai/1":
        raise M.Bad("FORMAT_UNSUPPORTED")

    steps_raw = script_obj["steps"]
    if not isinstance(steps_raw, list):
        raise M.Bad("FORMAT_STRUCTURE_INVALID")

    canon_steps = []
    total_slots = 0
    step_allowed = {"call_kind", "match", "times", "reply_json", "reply_raw", "throw_error"}
    action_names = ("reply_json", "reply_raw", "throw_error")

    for step in steps_raw:
        if not isinstance(step, dict) or not step:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        for sk, sv in step.items():
            if sv is None:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            if sk != "reply_json" and (sv == {} or sv == []):
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
        if "match" in step and not isinstance(step["match"], dict):
            raise M.Bad("FORMAT_STRUCTURE_INVALID")

        for sk in step:
            if sk not in step_allowed:
                raise M.Bad("FORMAT_KEY_UNKNOWN")
        if "call_kind" not in step:
            raise M.Bad("FORMAT_KEY_MISSING")

        present_actions = [ak for ak in action_names if ak in step]
        if len(present_actions) != 1:
            raise M.Bad("FORMAT_STRUCTURE_INVALID")
        act_key = present_actions[0]

        ck = step["call_kind"]
        if not isinstance(ck, str) or ck not in ALL_17_CALL_KINDS:
            raise M.Bad("FORMAT_VALUE_INVALID")

        canon_match = None
        if "match" in step:
            m_raw = step["match"]
            if not m_raw:
                raise M.Bad("FORMAT_STRUCTURE_INVALID")
            for mv in m_raw.values():
                if mv is None or mv == {} or mv == []:
                    raise M.Bad("FORMAT_STRUCTURE_INVALID")
            for mk in m_raw:
                if mk not in ("field_name", "is_retry", "input_contains"):
                    raise M.Bad("FORMAT_KEY_UNKNOWN")
            canon_match = OrderedDict()
            if "field_name" in m_raw:
                if not _plain_text_ok(m_raw["field_name"], quotes=False):
                    raise M.Bad("FORMAT_VALUE_INVALID")
                canon_match["field_name"] = m_raw["field_name"]
            if "is_retry" in m_raw:
                if not isinstance(m_raw["is_retry"], bool):
                    raise M.Bad("FORMAT_VALUE_INVALID")
                canon_match["is_retry"] = m_raw["is_retry"]
            if "input_contains" in m_raw:
                ic = m_raw["input_contains"]
                if not isinstance(ic, str) or len(ic) < 1 or L.has_control(ic):
                    raise M.Bad("FORMAT_VALUE_INVALID")
                canon_match["input_contains"] = ic

        times_val = 1
        if "times" in step:
            tv = step["times"]
            if not (isinstance(tv, int) and not isinstance(tv, bool) and 1 <= tv <= 1000):
                raise M.Bad("FORMAT_VALUE_INVALID")
            times_val = tv

        if act_key == "reply_json":
            _ensure_json_value(step["reply_json"], "FORMAT_VALUE_INVALID")
            act_val = copy.deepcopy(step["reply_json"])
        elif act_key == "reply_raw":
            rr = step["reply_raw"]
            if not isinstance(rr, str) or len(rr) < 1:
                raise M.Bad("FORMAT_VALUE_INVALID")
            act_val = rr
        else:
            te = step["throw_error"]
            if not _plain_text_ok(te, quotes=False):
                raise M.Bad("FORMAT_VALUE_INVALID")
            act_val = te

        c_step = OrderedDict([("call_kind", ck)])
        if canon_match is not None:
            c_step["match"] = canon_match
        c_step["times"] = times_val
        c_step[act_key] = act_val
        canon_steps.append(c_step)
        total_slots += times_val

    return OrderedDict([
        ("format", "baton-fake-ai/1"),
        ("step_count", len(canon_steps)),
        ("total_slots", total_slots),
        ("steps", canon_steps),
    ])


def validate_script(inp):
    """无状态能力 ai.validate_script（传入 'state' 报 FORMAT_KEY_UNKNOWN）。"""
    if not isinstance(inp, dict) or not inp:
        return {"error": "FORMAT_STRUCTURE_INVALID"}
    for v in inp.values():
        if v is None or v == {} or v == []:
            return {"error": "FORMAT_STRUCTURE_INVALID"}
    for k in inp:
        if k not in ("script", "text"):
            return {"error": "FORMAT_KEY_UNKNOWN"}
    has_script = "script" in inp
    has_text = "text" in inp
    if not has_script and not has_text:
        return {"error": "FORMAT_KEY_MISSING"}
    if has_script and has_text:
        return {"error": "FORMAT_STRUCTURE_INVALID"}

    try:
        if has_text:
            if not isinstance(inp["text"], str):
                return {"error": "FORMAT_VALUE_INVALID"}
            script_obj = _strict_json_loads(inp["text"], "FORMAT_STRUCTURE_INVALID")
        else:
            script_obj = inp["script"]
        return {"ok": validate_fake_ai_script_obj(script_obj)}
    except M.Bad as b:
        return {"error": b.code}


# =====================================================================
# 8 种 AI 调用（"抽取" + 阶段 5 新增 7 种）固定输入 / 固定 JSON 输出契约与去实例标识 SHA-256 指纹
# =====================================================================

def _valid_extract_literal(base_type, val):
    if not isinstance(val, str):
        return False
    if base_type == "def/core/text":
        return _plain_text_ok(val, quotes=False)
    if base_type in RL.SIX_VALUE_BUILTINS:
        lit_kind = base_type.split("/")[-1]
        return "ok" in L.literal({"kind": lit_kind, "text": val})
    return False


def _valid_quote_str(qt):
    return isinstance(qt, str) and len(qt) >= 1 and "\x00" not in qt


def _validate_quotes_list(qts, err_code="FORMAT_VALUE_INVALID"):
    if not isinstance(qts, list) or not qts:
        raise M.Bad(err_code)
    for q in qts:
        if not _valid_quote_str(q):
            raise M.Bad(err_code)
    return list(qts)


def _check_dict_keys(obj, allowed, required, allowed_empty_list_keys=(), err_code="FORMAT_VALUE_INVALID"):
    if not isinstance(obj, dict) or not obj:
        raise M.Bad(err_code)
    for k, v in obj.items():
        if v is None or v == {}:
            raise M.Bad(err_code)
        if v == [] and k not in allowed_empty_list_keys:
            raise M.Bad(err_code)
    if not set(obj.keys()) <= allowed or not required <= set(obj.keys()):
        raise M.Bad(err_code)


def _validate_materials_list(mats):
    if not isinstance(mats, list) or not mats:
        raise M.Bad("FORMAT_VALUE_INVALID")
    for m in mats:
        if not SRC._is_valid_doc_content(m):
            raise M.Bad("FORMAT_VALUE_INVALID")
    return list(mats)


def _validate_field_meta(fld, require_description=False):
    allowed = {"name", "description"}
    required = {"name", "description"} if require_description else {"name"}
    _check_dict_keys(fld, allowed, required)
    if not _plain_text_ok(fld["name"], quotes=False):
        raise M.Bad("FORMAT_VALUE_INVALID")
    out = OrderedDict([("name", fld["name"])])
    if "description" in fld:
        if not _plain_text_ok(fld["description"], quotes=False):
            raise M.Bad("FORMAT_VALUE_INVALID")
        out["description"] = fld["description"]
    return out


def _extract_and_validate_sentence_slots(sentence_val, require_non_empty_slots=False):
    if not _plain_text_ok(sentence_val, quotes=True):
        raise M.Bad("FORMAT_VALUE_INVALID")
    tmpl_res = S.template(sentence_val)
    if "error" in tmpl_res:
        raise M.Bad("FORMAT_VALUE_INVALID")
    slots = []

    def _collect(parts):
        for p in parts:
            if "slot" in p:
                slots.append(p["slot"])
            elif "fragment" in p:
                _collect(p["fragment"])

    _collect(tmpl_res["ok"]["parts"])
    if len(slots) != len(set(slots)):
        raise M.Bad("FORMAT_VALUE_INVALID")
    if require_non_empty_slots and not slots:
        raise M.Bad("FORMAT_VALUE_INVALID")
    return set(slots)


def _validate_previous_problem(pp, allow_candidate_sources=False):
    allowed = {"kind", "position", "found_at", "reason"}
    if allow_candidate_sources:
        allowed = allowed | {"candidate_sources"}
    _check_dict_keys(pp, allowed, {"kind", "position", "found_at", "reason"})
    if not isinstance(pp["kind"], str) or pp["kind"] not in PROB.CONFIG_BY_KIND:
        raise M.Bad("FORMAT_VALUE_INVALID")
    if not isinstance(pp["position"], str) or "error" in L.instance_position(pp["position"]):
        raise M.Bad("FORMAT_VALUE_INVALID")
    if not _non_blank_no_control(pp["found_at"]) or not _non_blank_no_control(pp["reason"]):
        raise M.Bad("FORMAT_VALUE_INVALID")
    out = OrderedDict([
        ("kind", pp["kind"]),
        ("position", pp["position"]),
    ])
    if allow_candidate_sources and "candidate_sources" in pp:
        cs = pp["candidate_sources"]
        if not isinstance(cs, list) or not cs:
            raise M.Bad("FORMAT_VALUE_INVALID")
        for mp in cs:
            if not isinstance(mp, str) or "error" in L.material_position(mp):
                raise M.Bad("FORMAT_VALUE_INVALID")
        out["candidate_sources"] = list(cs)
    out["found_at"] = pp["found_at"]
    out["reason"] = pp["reason"]
    return out


def _validate_binding_value(v, allow_multiline_quote=False):
    str_ok = SRC._is_valid_doc_content if allow_multiline_quote else _non_blank_no_control
    if isinstance(v, str):
        if not str_ok(v):
            raise M.Bad("FORMAT_VALUE_INVALID")
        return v
    if isinstance(v, list):
        for el in v:
            if not str_ok(el):
                raise M.Bad("FORMAT_VALUE_INVALID")
        return list(v)
    raise M.Bad("FORMAT_VALUE_INVALID")


def _validate_nl_bindings(arr, allow_empty, allow_multiline_quote=False):
    if not isinstance(arr, list) or (not allow_empty and not arr):
        raise M.Bad("FORMAT_VALUE_INVALID")
    out = []
    seen_refs = set()
    for item in arr:
        _check_dict_keys(
            item,
            {"ref", "name", "value"},
            {"ref", "name", "value"},
            allowed_empty_list_keys=("value",),
        )
        ref = item["ref"]
        if not isinstance(ref, str) or not NAME_OK_RE.fullmatch(ref) or ref in seen_refs:
            raise M.Bad("FORMAT_VALUE_INVALID")
        seen_refs.add(ref)
        if not _plain_text_ok(item["name"], quotes=False):
            raise M.Bad("FORMAT_VALUE_INVALID")
        cv = _validate_binding_value(item["value"], allow_multiline_quote=allow_multiline_quote)
        out.append(OrderedDict([
            ("ref", ref),
            ("name", item["name"]),
            ("value", cv),
        ]))
    return out


# ---------- 1. "抽取" ----------

def _validate_input_extract(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"materials", "field", "params", "prior_fields", "previous_problem"},
        {"materials", "field", "params", "prior_fields"},
        allowed_empty_list_keys=("params", "prior_fields"),
    )
    mats = _validate_materials_list(raw_inp["materials"])

    fld = raw_inp["field"]
    _check_dict_keys(fld, {"name", "description", "type"}, {"name", "description", "type"})
    if not _plain_text_ok(fld["name"], quotes=False) or not _plain_text_ok(fld["description"], quotes=False):
        raise M.Bad("FORMAT_VALUE_INVALID")

    ft = fld["type"]
    _check_dict_keys(ft, {"base", "options", "options_ordered", "min_value", "max_value"}, {"base"})
    base_ty = ft["base"]
    if not isinstance(base_ty, str) or base_ty not in RL.SIX_VALUE_BUILTINS:
        raise M.Bad("FORMAT_VALUE_INVALID")

    canon_ft = OrderedDict([("base", base_ty)])
    opts_list = None
    if "options" in ft:
        opts = ft["options"]
        if not isinstance(opts, list) or not opts:
            raise M.Bad("FORMAT_VALUE_INVALID")
        for opt in opts:
            if not _valid_extract_literal(base_ty, opt):
                raise M.Bad("FORMAT_VALUE_INVALID")
        opts_list = list(opts)
        canon_ft["options"] = opts_list

    if "options_ordered" in ft:
        oo = ft["options_ordered"]
        if not isinstance(oo, bool):
            raise M.Bad("FORMAT_VALUE_INVALID")
        if oo:
            if base_ty in C.ORDERED or not opts_list or len(set(opts_list)) != len(opts_list):
                raise M.Bad("FORMAT_VALUE_INVALID")
        canon_ft["options_ordered"] = oo

    min_v = None
    if "min_value" in ft:
        min_v = ft["min_value"]
        if base_ty not in C.ORDERED or not _valid_extract_literal(base_ty, min_v):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_ft["min_value"] = min_v

    max_v = None
    if "max_value" in ft:
        max_v = ft["max_value"]
        if base_ty not in C.ORDERED or not _valid_extract_literal(base_ty, max_v):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_ft["max_value"] = max_v

    if min_v is not None and max_v is not None:
        if EVAL._compare_order_values("不高于", base_ty, min_v, max_v, None) != "成立":
            raise M.Bad("FORMAT_VALUE_INVALID")

    canon_field = OrderedDict([
        ("name", fld["name"]),
        ("description", fld["description"]),
        ("type", canon_ft),
    ])

    def _validate_named_values(arr):
        if not isinstance(arr, list):
            raise M.Bad("FORMAT_VALUE_INVALID")
        out = []
        for item in arr:
            _check_dict_keys(
                item,
                {"name", "value"},
                {"name", "value"},
                allowed_empty_list_keys=("value",),
            )
            if not _plain_text_ok(item["name"], quotes=False):
                raise M.Bad("FORMAT_VALUE_INVALID")
            cv = _validate_binding_value(item["value"])
            out.append(OrderedDict([("name", item["name"]), ("value", cv)]))
        return out

    canon_params = _validate_named_values(raw_inp["params"])
    canon_priors = _validate_named_values(raw_inp["prior_fields"])

    out_inp = OrderedDict([
        ("materials", mats),
        ("field", canon_field),
        ("params", canon_params),
        ("prior_fields", canon_priors),
    ])
    if "previous_problem" in raw_inp:
        out_inp["previous_problem"] = _validate_previous_problem(raw_inp["previous_problem"])
    return out_inp


def _validate_output_extract(obj, _canonical_input=None):
    if not isinstance(obj, dict) or "found" not in obj:
        raise M.Bad("AI_OUTPUT_INVALID")
    found = obj["found"]
    if not isinstance(found, bool):
        raise M.Bad("AI_OUTPUT_INVALID")
    if found is True:
        if set(obj.keys()) != {"found", "value", "quote"}:
            raise M.Bad("AI_OUTPUT_INVALID")
        val = obj["value"]
        qt = obj["quote"]
        if not _non_blank_no_control(val) or not _valid_quote_str(qt):
            raise M.Bad("AI_OUTPUT_INVALID")
        return OrderedDict([
            ("found", True),
            ("value", val),
            ("quote", qt),
        ])
    if set(obj.keys()) != {"found", "result"} or obj["result"] != "没有":
        raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([
        ("found", False),
        ("result", "没有"),
    ])


def _strip_ids_extract(copied):
    for item in copied.get("params", ()):
        item["value"] = _strip_named_value_field(item["value"])
    for item in copied.get("prior_fields", ()):
        item["value"] = _strip_named_value_field(item["value"])
    _strip_ids_previous_problem(copied)
    return copied


# ---------- 2. "选择" ----------

def _validate_input_select(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"materials", "field", "options", "previous_problem"},
        {"materials", "field", "options"},
    )
    mats = _validate_materials_list(raw_inp["materials"])
    canon_field = _validate_field_meta(raw_inp["field"], require_description=True)

    opts = raw_inp["options"]
    if not isinstance(opts, list) or not opts:
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_opts = []
    if isinstance(opts[0], str):
        seen_opts = set()
        for opt in opts:
            if not isinstance(opt, str) or not _non_blank_no_control(opt) or opt in seen_opts:
                raise M.Bad("FORMAT_VALUE_INVALID")
            seen_opts.add(opt)
            canon_opts.append(opt)
    elif isinstance(opts[0], dict):
        seen_keys = set()
        for opt in opts:
            _check_dict_keys(opt, {"key", "label"}, {"key", "label"})
            k = opt["key"]
            lbl = opt["label"]
            if not _non_blank_no_control(k) or not _non_blank_no_control(lbl) or k in seen_keys:
                raise M.Bad("FORMAT_VALUE_INVALID")
            seen_keys.add(k)
            canon_opts.append(OrderedDict([("key", k), ("label", lbl)]))
    else:
        raise M.Bad("FORMAT_VALUE_INVALID")

    out_inp = OrderedDict([
        ("materials", mats),
        ("field", canon_field),
        ("options", canon_opts),
    ])
    if "previous_problem" in raw_inp:
        out_inp["previous_problem"] = _validate_previous_problem(raw_inp["previous_problem"])
    return out_inp


def _validate_output_select(obj, canonical_input=None):
    if not isinstance(obj, dict) or "found" not in obj:
        raise M.Bad("AI_OUTPUT_INVALID")
    found = obj["found"]
    if not isinstance(found, bool):
        raise M.Bad("AI_OUTPUT_INVALID")
    if found is True:
        if set(obj.keys()) != {"found", "selected", "quote"}:
            raise M.Bad("AI_OUTPUT_INVALID")
        sel = obj["selected"]
        qt = obj["quote"]
        if not _non_blank_no_control(sel) or not _valid_quote_str(qt):
            raise M.Bad("AI_OUTPUT_INVALID")
        if canonical_input is not None:
            opts = canonical_input["options"]
            allowed_sel = set(opts) if isinstance(opts[0], str) else {o["key"] for o in opts}
            if sel not in allowed_sel:
                raise M.Bad("AI_OUTPUT_INVALID")
        return OrderedDict([
            ("found", True),
            ("selected", sel),
            ("quote", qt),
        ])
    if set(obj.keys()) != {"found", "result"} or obj["result"] != "没有":
        raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([
        ("found", False),
        ("result", "没有"),
    ])


# ---------- 3. "定位出处" ----------

def _validate_input_locate(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"materials", "field", "target_type", "previous_problem"},
        {"materials", "field", "target_type"},
    )
    mats = _validate_materials_list(raw_inp["materials"])
    canon_field = _validate_field_meta(raw_inp["field"], require_description=False)

    tt = raw_inp["target_type"]
    _check_dict_keys(tt, {"name", "description", "sentence"}, {"name", "sentence"})
    if not _plain_text_ok(tt["name"], quotes=False):
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_tt = OrderedDict([("name", tt["name"])])
    if "description" in tt:
        if not _plain_text_ok(tt["description"], quotes=False):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_tt["description"] = tt["description"]
    _extract_and_validate_sentence_slots(tt["sentence"], require_non_empty_slots=False)
    canon_tt["sentence"] = tt["sentence"]

    out_inp = OrderedDict([
        ("materials", mats),
        ("field", canon_field),
        ("target_type", canon_tt),
    ])
    if "previous_problem" in raw_inp:
        out_inp["previous_problem"] = _validate_previous_problem(raw_inp["previous_problem"])
    return out_inp


def _validate_output_locate(obj, _canonical_input=None):
    if not isinstance(obj, dict) or "found" not in obj:
        raise M.Bad("AI_OUTPUT_INVALID")
    found = obj["found"]
    if not isinstance(found, bool):
        raise M.Bad("AI_OUTPUT_INVALID")
    if found is True:
        keys = set(obj.keys())
        if keys == {"found", "quote"}:
            if not _valid_quote_str(obj["quote"]):
                raise M.Bad("AI_OUTPUT_INVALID")
            return OrderedDict([
                ("found", True),
                ("quote", obj["quote"]),
            ])
        if keys == {"found", "quotes"}:
            canon_qts = _validate_quotes_list(obj["quotes"], "AI_OUTPUT_INVALID")
            return OrderedDict([
                ("found", True),
                ("quotes", canon_qts),
            ])
        raise M.Bad("AI_OUTPUT_INVALID")
    if set(obj.keys()) != {"found", "result"} or obj["result"] != "没有":
        raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([
        ("found", False),
        ("result", "没有"),
    ])


# ---------- 4. "列项" ----------

def _validate_input_list_items(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"materials", "field", "element_type", "previous_problem"},
        {"materials", "field", "element_type"},
    )
    mats = _validate_materials_list(raw_inp["materials"])
    canon_field = _validate_field_meta(raw_inp["field"], require_description=False)

    et = raw_inp["element_type"]
    _check_dict_keys(et, {"name", "description", "sentence"}, {"name"})
    if not _plain_text_ok(et["name"], quotes=False):
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_et = OrderedDict([("name", et["name"])])
    if "description" in et:
        if not _plain_text_ok(et["description"], quotes=False):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_et["description"] = et["description"]
    if "sentence" in et:
        _extract_and_validate_sentence_slots(et["sentence"], require_non_empty_slots=False)
        canon_et["sentence"] = et["sentence"]

    out_inp = OrderedDict([
        ("materials", mats),
        ("field", canon_field),
        ("element_type", canon_et),
    ])
    if "previous_problem" in raw_inp:
        out_inp["previous_problem"] = _validate_previous_problem(
            raw_inp["previous_problem"], allow_candidate_sources=True
        )
    return out_inp


def _validate_output_list_items(obj, _canonical_input=None):
    if not isinstance(obj, dict) or set(obj.keys()) != {"items"}:
        raise M.Bad("AI_OUTPUT_INVALID")
    items = obj["items"]
    if not isinstance(items, list):
        raise M.Bad("AI_OUTPUT_INVALID")
    canon_items = []
    for it in items:
        if not isinstance(it, dict):
            raise M.Bad("AI_OUTPUT_INVALID")
        keys = set(it.keys())
        if keys == {"quote"}:
            if not _valid_quote_str(it["quote"]):
                raise M.Bad("AI_OUTPUT_INVALID")
            canon_items.append(OrderedDict([("quote", it["quote"])]))
        elif keys == {"quotes"}:
            canon_qts = _validate_quotes_list(it["quotes"], "AI_OUTPUT_INVALID")
            canon_items.append(OrderedDict([("quotes", canon_qts)]))
        else:
            raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([("items", canon_items)])


# ---------- 5. "列全核验" ----------

def _validate_input_completeness(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"materials", "field", "items"},
        {"materials", "field", "items"},
        allowed_empty_list_keys=("items",),
    )
    mats = _validate_materials_list(raw_inp["materials"])
    canon_field = _validate_field_meta(raw_inp["field"], require_description=False)

    items = raw_inp["items"]
    if not isinstance(items, list):
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_items = []
    for idx, it in enumerate(items, 1):
        if not isinstance(it, dict) or not it:
            raise M.Bad("FORMAT_VALUE_INVALID")
        keys = set(it.keys())
        if keys == {"index", "quote"}:
            _check_dict_keys(it, {"index", "quote"}, {"index", "quote"})
            ind = it["index"]
            if not (isinstance(ind, int) and not isinstance(ind, bool) and ind == idx):
                raise M.Bad("FORMAT_VALUE_INVALID")
            if not _valid_quote_str(it["quote"]):
                raise M.Bad("FORMAT_VALUE_INVALID")
            canon_items.append(OrderedDict([("index", idx), ("quote", it["quote"])]))
        elif keys == {"index", "quotes"}:
            _check_dict_keys(it, {"index", "quotes"}, {"index", "quotes"})
            ind = it["index"]
            if not (isinstance(ind, int) and not isinstance(ind, bool) and ind == idx):
                raise M.Bad("FORMAT_VALUE_INVALID")
            canon_qts = _validate_quotes_list(it["quotes"], "FORMAT_VALUE_INVALID")
            canon_items.append(OrderedDict([("index", idx), ("quotes", canon_qts)]))
        else:
            raise M.Bad("FORMAT_VALUE_INVALID")

    return OrderedDict([
        ("materials", mats),
        ("field", canon_field),
        ("items", canon_items),
    ])


def _validate_output_completeness(obj, canonical_input=None):
    _check_dict_keys(
        obj,
        {"complete", "missing_items", "explicit_more_quote", "has_duplicate", "duplicate_groups", "reason"},
        {"complete", "has_duplicate", "reason"},
        err_code="AI_OUTPUT_INVALID",
    )
    comp = obj["complete"]
    has_dup = obj["has_duplicate"]
    rsn = obj["reason"]
    if not isinstance(comp, bool) or not isinstance(has_dup, bool) or not _plain_text_ok(rsn, quotes=False):
        raise M.Bad("AI_OUTPUT_INVALID")

    canon_missing = None
    canon_more_quote = None
    if comp is True:
        if "missing_items" in obj or "explicit_more_quote" in obj:
            raise M.Bad("AI_OUTPUT_INVALID")
    else:
        if "missing_items" not in obj and "explicit_more_quote" not in obj:
            raise M.Bad("AI_OUTPUT_INVALID")
        if "missing_items" in obj:
            mi_raw = obj["missing_items"]
            if not isinstance(mi_raw, list) or not mi_raw:
                raise M.Bad("AI_OUTPUT_INVALID")
            canon_missing = []
            for m_it in mi_raw:
                _check_dict_keys(m_it, {"description", "quote"}, {"description", "quote"}, err_code="AI_OUTPUT_INVALID")
                if not _plain_text_ok(m_it["description"], quotes=False) or not _valid_quote_str(m_it["quote"]):
                    raise M.Bad("AI_OUTPUT_INVALID")
                canon_missing.append(OrderedDict([
                    ("description", m_it["description"]),
                    ("quote", m_it["quote"]),
                ]))
        if "explicit_more_quote" in obj:
            emq = obj["explicit_more_quote"]
            if not _valid_quote_str(emq):
                raise M.Bad("AI_OUTPUT_INVALID")
            canon_more_quote = emq

    canon_dgs = None
    if has_dup is False:
        if "duplicate_groups" in obj:
            raise M.Bad("AI_OUTPUT_INVALID")
    else:
        if "duplicate_groups" not in obj:
            raise M.Bad("AI_OUTPUT_INVALID")
        dgs = obj["duplicate_groups"]
        if not isinstance(dgs, list) or not dgs:
            raise M.Bad("AI_OUTPUT_INVALID")
        max_idx = len(canonical_input["items"]) if canonical_input is not None else L.MAX_INT
        seen_dup_indices = set()
        canon_dgs = []
        for grp in dgs:
            if not isinstance(grp, list) or len(grp) < 2:
                raise M.Bad("AI_OUTPUT_INVALID")
            prev = 0
            canon_grp = []
            for x in grp:
                if not (isinstance(x, int) and not isinstance(x, bool) and 1 <= x <= max_idx):
                    raise M.Bad("AI_OUTPUT_INVALID")
                if x <= prev or x in seen_dup_indices:
                    raise M.Bad("AI_OUTPUT_INVALID")
                prev = x
                seen_dup_indices.add(x)
                canon_grp.append(x)
            canon_dgs.append(canon_grp)

    out = OrderedDict([("complete", comp)])
    if canon_missing is not None:
        out["missing_items"] = canon_missing
    if canon_more_quote is not None:
        out["explicit_more_quote"] = canon_more_quote
    out["has_duplicate"] = has_dup
    if canon_dgs is not None:
        out["duplicate_groups"] = canon_dgs
    out["reason"] = rsn
    return out


# ---------- 6. "字段校验（自然语言）" ----------

def _validate_current_single(cur):
    if not isinstance(cur, dict) or not cur:
        raise M.Bad("FORMAT_VALUE_INVALID")
    keys = set(cur.keys())
    if "value" in keys:
        _check_dict_keys(cur, {"value", "quote"}, {"value", "quote"})
        if not _non_blank_no_control(cur["value"]):
            raise M.Bad("FORMAT_VALUE_INVALID")
        if not _valid_quote_str(cur["quote"]):
            raise M.Bad("FORMAT_VALUE_INVALID")
        return OrderedDict([
            ("value", cur["value"]),
            ("quote", cur["quote"]),
        ])
    if keys == {"quote"}:
        _check_dict_keys(cur, {"quote"}, {"quote"})
        if not _valid_quote_str(cur["quote"]):
            raise M.Bad("FORMAT_VALUE_INVALID")
        return OrderedDict([("quote", cur["quote"])])
    if keys == {"quotes"}:
        _check_dict_keys(cur, {"quotes"}, {"quotes"})
        canon_qts = _validate_quotes_list(cur["quotes"], "FORMAT_VALUE_INVALID")
        return OrderedDict([("quotes", canon_qts)])
    raise M.Bad("FORMAT_VALUE_INVALID")


def _validate_input_nl_field_check(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"field", "scope", "check_text", "current", "bindings"},
        {"field", "scope", "check_text", "current", "bindings"},
        allowed_empty_list_keys=("bindings",),
    )
    canon_field = _validate_field_meta(raw_inp["field"], require_description=False)
    scope = raw_inp["scope"]
    if not isinstance(scope, str) or scope not in ("本身", "每项", "整体"):
        raise M.Bad("FORMAT_VALUE_INVALID")
    ct = raw_inp["check_text"]
    if not _plain_text_ok(ct, quotes=True):
        raise M.Bad("FORMAT_VALUE_INVALID")

    cur = raw_inp["current"]
    if scope in ("本身", "每项"):
        canon_cur = _validate_current_single(cur)
        is_pre_child_comp = ("value" not in canon_cur)
    else:
        _check_dict_keys(cur, {"items"}, {"items"}, allowed_empty_list_keys=("items",))
        raw_cur_items = cur["items"]
        if not isinstance(raw_cur_items, list):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_cur_items = [_validate_current_single(ci) for ci in raw_cur_items]
        if len({("value" in ci) for ci in canon_cur_items}) > 1:
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_cur = OrderedDict([("items", canon_cur_items)])
        is_pre_child_comp = (len(canon_cur_items) == 0 or "value" not in canon_cur_items[0])

    canon_bindings = _validate_nl_bindings(
        raw_inp["bindings"], allow_empty=True, allow_multiline_quote=is_pre_child_comp
    )
    return OrderedDict([
        ("field", canon_field),
        ("scope", scope),
        ("check_text", ct),
        ("current", canon_cur),
        ("bindings", canon_bindings),
    ])


def _validate_output_nl_field_check(obj, _canonical_input=None):
    _check_dict_keys(
        obj,
        {"conclusion", "evidence_quotes", "reason"},
        {"conclusion", "evidence_quotes", "reason"},
        allowed_empty_list_keys=("evidence_quotes",),
        err_code="AI_OUTPUT_INVALID",
    )
    conc = obj["conclusion"]
    eqs = obj["evidence_quotes"]
    rsn = obj["reason"]
    if not isinstance(conc, str) or conc not in ("是", "否"):
        raise M.Bad("AI_OUTPUT_INVALID")
    if not isinstance(eqs, list) or any(not _valid_quote_str(q) for q in eqs):
        raise M.Bad("AI_OUTPUT_INVALID")
    if not _plain_text_ok(rsn, quotes=False):
        raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([
        ("conclusion", conc),
        ("evidence_quotes", list(eqs)),
        ("reason", rsn),
    ])


def _strip_ids_nl_field_check(copied):
    cur = copied.get("current", {})
    if "value" in cur:
        cur["value"] = _strip_ids_if_position_str(cur["value"])
    if "items" in cur:
        for ci in cur["items"]:
            if "value" in ci:
                ci["value"] = _strip_ids_if_position_str(ci["value"])
    _strip_ids_nl_bindings(copied)
    return copied


# ---------- 7. "类型校验（自然语言）" ----------

def _validate_input_nl_type_check(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"sentence", "check_text", "bindings"},
        {"sentence", "check_text", "bindings"},
    )
    sentence = raw_inp["sentence"]
    _extract_and_validate_sentence_slots(sentence, require_non_empty_slots=True)
    ct = raw_inp["check_text"]
    if not _plain_text_ok(ct, quotes=True):
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_bindings = _validate_nl_bindings(raw_inp["bindings"], allow_empty=False)
    return OrderedDict([
        ("sentence", sentence),
        ("check_text", ct),
        ("bindings", canon_bindings),
    ])


def _validate_output_nl_type_check(obj, canonical_input=None):
    if not isinstance(obj, dict) or "conclusion" not in obj:
        raise M.Bad("AI_OUTPUT_INVALID")
    conc = obj["conclusion"]
    if not isinstance(conc, str) or conc not in ("是", "否"):
        raise M.Bad("AI_OUTPUT_INVALID")
    if conc == "是":
        _check_dict_keys(obj, {"conclusion", "reason"}, {"conclusion", "reason"}, err_code="AI_OUTPUT_INVALID")
        if not _plain_text_ok(obj["reason"], quotes=False):
            raise M.Bad("AI_OUTPUT_INVALID")
        return OrderedDict([
            ("conclusion", "是"),
            ("reason", obj["reason"]),
        ])

    _check_dict_keys(
        obj,
        {"conclusion", "involved_fields", "evidence_quotes", "reason"},
        {"conclusion", "involved_fields", "reason"},
        err_code="AI_OUTPUT_INVALID",
    )
    inv = obj["involved_fields"]
    if not isinstance(inv, list) or not inv:
        raise M.Bad("AI_OUTPUT_INVALID")
    allowed_slots = None
    if canonical_input is not None:
        allowed_slots = _extract_and_validate_sentence_slots(
            canonical_input["sentence"], require_non_empty_slots=True
        )
    seen_f = set()
    canon_inv = []
    for f in inv:
        if not isinstance(f, str) or "error" in L.identifier(f) or f in seen_f:
            raise M.Bad("AI_OUTPUT_INVALID")
        if allowed_slots is not None and f not in allowed_slots:
            raise M.Bad("AI_OUTPUT_INVALID")
        seen_f.add(f)
        canon_inv.append(f)

    canon_eqs = None
    if "evidence_quotes" in obj:
        eqs = obj["evidence_quotes"]
        if not isinstance(eqs, list) or not eqs or any(not _valid_quote_str(q) for q in eqs):
            raise M.Bad("AI_OUTPUT_INVALID")
        canon_eqs = list(eqs)

    rsn = obj["reason"]
    if not _plain_text_ok(rsn, quotes=False):
        raise M.Bad("AI_OUTPUT_INVALID")

    out = OrderedDict([
        ("conclusion", "否"),
        ("involved_fields", canon_inv),
    ])
    if canon_eqs is not None:
        out["evidence_quotes"] = canon_eqs
    out["reason"] = rsn
    return out


# ---------- 8. "还原检查" ----------

def _validate_input_reconstruct(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"rendered_sentence", "materials", "fields"},
        {"rendered_sentence", "materials", "fields"},
        allowed_empty_list_keys=("fields",),
    )
    rs = raw_inp["rendered_sentence"]
    if not _non_blank_no_control(rs):
        raise M.Bad("FORMAT_VALUE_INVALID")
    mats = _validate_materials_list(raw_inp["materials"])

    flds = raw_inp["fields"]
    if not isinstance(flds, list):
        raise M.Bad("FORMAT_VALUE_INVALID")
    seen_fids = set()
    canon_flds = []
    for f in flds:
        _check_dict_keys(f, {"identifier", "name", "description"}, {"identifier", "name"})
        fid = f["identifier"]
        if not isinstance(fid, str) or "error" in L.identifier(fid) or fid in seen_fids:
            raise M.Bad("FORMAT_VALUE_INVALID")
        seen_fids.add(fid)
        if not _plain_text_ok(f["name"], quotes=False):
            raise M.Bad("FORMAT_VALUE_INVALID")
        cf = OrderedDict([
            ("identifier", fid),
            ("name", f["name"]),
        ])
        if "description" in f:
            if not _plain_text_ok(f["description"], quotes=False):
                raise M.Bad("FORMAT_VALUE_INVALID")
            cf["description"] = f["description"]
        canon_flds.append(cf)

    return OrderedDict([
        ("rendered_sentence", rs),
        ("materials", mats),
        ("fields", canon_flds),
    ])


def _validate_output_reconstruct(obj, canonical_input=None):
    _check_dict_keys(
        obj,
        {"covered", "omitted", "unassigned"},
        {"covered", "omitted", "unassigned"},
        allowed_empty_list_keys=("covered", "omitted", "unassigned"),
        err_code="AI_OUTPUT_INVALID",
    )
    cov = obj["covered"]
    omi = obj["omitted"]
    una = obj["unassigned"]
    if not isinstance(cov, list) or not isinstance(omi, list) or not isinstance(una, list):
        raise M.Bad("AI_OUTPUT_INVALID")

    allowed_fids = None
    if canonical_input is not None:
        allowed_fids = {f["identifier"] for f in canonical_input["fields"]}

    canon_cov = []
    for c_it in cov:
        _check_dict_keys(c_it, {"field", "quote"}, {"field"}, err_code="AI_OUTPUT_INVALID")
        cf = c_it["field"]
        if not isinstance(cf, str) or "error" in L.identifier(cf):
            raise M.Bad("AI_OUTPUT_INVALID")
        if allowed_fids is not None and cf not in allowed_fids:
            raise M.Bad("AI_OUTPUT_INVALID")
        cc = OrderedDict([("field", cf)])
        if "quote" in c_it:
            if not _valid_quote_str(c_it["quote"]):
                raise M.Bad("AI_OUTPUT_INVALID")
            cc["quote"] = c_it["quote"]
        canon_cov.append(cc)

    canon_omi = []
    for o_it in omi:
        _check_dict_keys(o_it, {"field", "quote", "reason"}, {"field", "quote", "reason"}, err_code="AI_OUTPUT_INVALID")
        of = o_it["field"]
        if not isinstance(of, str) or "error" in L.identifier(of):
            raise M.Bad("AI_OUTPUT_INVALID")
        if allowed_fids is not None and of not in allowed_fids:
            raise M.Bad("AI_OUTPUT_INVALID")
        if not _valid_quote_str(o_it["quote"]) or not _plain_text_ok(o_it["reason"], quotes=False):
            raise M.Bad("AI_OUTPUT_INVALID")
        canon_omi.append(OrderedDict([
            ("field", of),
            ("quote", o_it["quote"]),
            ("reason", o_it["reason"]),
        ]))

    canon_una = []
    for u_it in una:
        _check_dict_keys(u_it, {"quote", "reason"}, {"quote", "reason"}, err_code="AI_OUTPUT_INVALID")
        if not _valid_quote_str(u_it["quote"]) or not _plain_text_ok(u_it["reason"], quotes=False):
            raise M.Bad("AI_OUTPUT_INVALID")
        canon_una.append(OrderedDict([
            ("quote", u_it["quote"]),
            ("reason", u_it["reason"]),
        ]))

    return OrderedDict([
        ("covered", canon_cov),
        ("omitted", canon_omi),
        ("unassigned", canon_una),
    ])


# ---------- 阶段 6 新增 5 种 AI 调用契约（6.1–6.3） ----------

def _validate_dedup_named_values(arr, seen_names=None, err_code="FORMAT_VALUE_INVALID"):
    if not isinstance(arr, list):
        raise M.Bad(err_code)
    seen = set() if seen_names is None else seen_names
    out = []
    for item in arr:
        _check_dict_keys(
            item,
            {"name", "value"},
            {"name", "value"},
            allowed_empty_list_keys=("value",),
            err_code=err_code,
        )
        nm = item["name"]
        if not _plain_text_ok(nm, quotes=False) or nm in seen:
            raise M.Bad(err_code)
        seen.add(nm)
        cv = _validate_binding_value(item["value"])
        out.append(OrderedDict([("name", nm), ("value", cv)]))
    return out


def _validate_select_options_list(opts, err_code="FORMAT_VALUE_INVALID"):
    if not isinstance(opts, list) or not opts:
        raise M.Bad(err_code)
    canon_opts = []
    if isinstance(opts[0], str):
        seen_opts = set()
        for opt in opts:
            if not isinstance(opt, str) or not _non_blank_no_control(opt) or opt in seen_opts:
                raise M.Bad(err_code)
            seen_opts.add(opt)
            canon_opts.append(opt)
    elif isinstance(opts[0], dict):
        seen_keys = set()
        for opt in opts:
            _check_dict_keys(opt, {"key", "label"}, {"key", "label"}, err_code=err_code)
            k = opt["key"]
            lbl = opt["label"]
            if not _non_blank_no_control(k) or not _non_blank_no_control(lbl) or k in seen_keys:
                raise M.Bad(err_code)
            seen_keys.add(k)
            canon_opts.append(OrderedDict([("key", k), ("label", lbl)]))
    else:
        raise M.Bad(err_code)
    return canon_opts


def _validate_extract_like_field(fld):
    _check_dict_keys(fld, {"name", "description", "type"}, {"name", "description", "type"})
    if not _plain_text_ok(fld["name"], quotes=False) or not _plain_text_ok(fld["description"], quotes=False):
        raise M.Bad("FORMAT_VALUE_INVALID")
    ft = fld["type"]
    _check_dict_keys(ft, {"base", "options", "options_ordered", "min_value", "max_value"}, {"base"})
    base_ty = ft["base"]
    if not isinstance(base_ty, str) or base_ty not in RL.SIX_VALUE_BUILTINS:
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_ft = OrderedDict([("base", base_ty)])
    opts_list = None
    if "options" in ft:
        opts = ft["options"]
        if not isinstance(opts, list) or not opts:
            raise M.Bad("FORMAT_VALUE_INVALID")
        for opt in opts:
            if not _valid_extract_literal(base_ty, opt):
                raise M.Bad("FORMAT_VALUE_INVALID")
        opts_list = list(opts)
        canon_ft["options"] = opts_list
    if "options_ordered" in ft:
        oo = ft["options_ordered"]
        if not isinstance(oo, bool):
            raise M.Bad("FORMAT_VALUE_INVALID")
        if oo:
            if base_ty in C.ORDERED or not opts_list or len(set(opts_list)) != len(opts_list):
                raise M.Bad("FORMAT_VALUE_INVALID")
        canon_ft["options_ordered"] = oo
    min_v = None
    if "min_value" in ft:
        min_v = ft["min_value"]
        if base_ty not in C.ORDERED or not _valid_extract_literal(base_ty, min_v):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_ft["min_value"] = min_v
    max_v = None
    if "max_value" in ft:
        max_v = ft["max_value"]
        if base_ty not in C.ORDERED or not _valid_extract_literal(base_ty, max_v):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_ft["max_value"] = max_v
    if min_v is not None and max_v is not None:
        if EVAL._compare_order_values("不高于", base_ty, min_v, max_v, None) != "成立":
            raise M.Bad("FORMAT_VALUE_INVALID")
    return OrderedDict([
        ("name", fld["name"]),
        ("description", fld["description"]),
        ("type", canon_ft),
    ])


# ---------- 9. "回查核验（归属）" ----------

def _validate_input_verify_lookback(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"filled_fields", "candidate_quote", "sibling_items"},
        {"filled_fields", "candidate_quote", "sibling_items"},
        allowed_empty_list_keys=("filled_fields", "sibling_items"),
    )
    canon_filled = _validate_dedup_named_values(raw_inp["filled_fields"])
    cq = raw_inp["candidate_quote"]
    if not _valid_quote_str(cq):
        raise M.Bad("FORMAT_VALUE_INVALID")
    sibs_raw = raw_inp["sibling_items"]
    if not isinstance(sibs_raw, list):
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_sibs = []
    for sib in sibs_raw:
        _check_dict_keys(sib, {"fields"}, {"fields"}, allowed_empty_list_keys=("fields",))
        canon_sib_fields = _validate_dedup_named_values(sib["fields"])
        canon_sibs.append(OrderedDict([("fields", canon_sib_fields)]))
    return OrderedDict([
        ("filled_fields", canon_filled),
        ("candidate_quote", cq),
        ("sibling_items", canon_sibs),
    ])


def _validate_output_verify_lookback(obj, _canonical_input=None):
    _check_dict_keys(
        obj,
        {"conclusion", "reason"},
        {"conclusion", "reason"},
        err_code="AI_OUTPUT_INVALID",
    )
    conc = obj["conclusion"]
    rsn = obj["reason"]
    if not isinstance(conc, str) or conc not in ("是", "否") or not _plain_text_ok(rsn, quotes=False):
        raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([
        ("conclusion", conc),
        ("reason", rsn),
    ])


def _strip_ids_verify_lookback(copied):
    for item in copied.get("filled_fields", ()):
        item["value"] = _strip_named_value_field(item["value"])
    for sib in copied.get("sibling_items", ()):
        for item in sib.get("fields", ()):
            item["value"] = _strip_named_value_field(item["value"])
    return copied


# ---------- 10. "推断" ----------

def _validate_input_infer(raw_inp):
    if not isinstance(raw_inp, dict) or not raw_inp:
        raise M.Bad("FORMAT_VALUE_INVALID")
    if "options" in raw_inp:
        _check_dict_keys(
            raw_inp,
            {"materials", "field", "options", "params", "prior_fields"},
            {"materials", "field", "options", "params", "prior_fields"},
            allowed_empty_list_keys=("params", "prior_fields"),
        )
        mats = _validate_materials_list(raw_inp["materials"])
        canon_field = _validate_field_meta(raw_inp["field"], require_description=True)
        canon_opts = _validate_select_options_list(raw_inp["options"], err_code="FORMAT_VALUE_INVALID")
        shared_names = set()
        canon_params = _validate_dedup_named_values(raw_inp["params"], seen_names=shared_names)
        canon_priors = _validate_dedup_named_values(raw_inp["prior_fields"], seen_names=shared_names)
        return OrderedDict([
            ("materials", mats),
            ("field", canon_field),
            ("options", canon_opts),
            ("params", canon_params),
            ("prior_fields", canon_priors),
        ])

    _check_dict_keys(
        raw_inp,
        {"materials", "field", "params", "prior_fields"},
        {"materials", "field", "params", "prior_fields"},
        allowed_empty_list_keys=("params", "prior_fields"),
    )
    mats = _validate_materials_list(raw_inp["materials"])
    canon_field = _validate_extract_like_field(raw_inp["field"])
    shared_names = set()
    canon_params = _validate_dedup_named_values(raw_inp["params"], seen_names=shared_names)
    canon_priors = _validate_dedup_named_values(raw_inp["prior_fields"], seen_names=shared_names)
    return OrderedDict([
        ("materials", mats),
        ("field", canon_field),
        ("params", canon_params),
        ("prior_fields", canon_priors),
    ])


def _validate_output_infer(obj, canonical_input=None):
    if not isinstance(obj, dict) or "found" not in obj:
        raise M.Bad("AI_OUTPUT_INVALID")
    found = obj["found"]
    if not isinstance(found, bool):
        raise M.Bad("AI_OUTPUT_INVALID")
    if found is False:
        if set(obj.keys()) != {"found", "result"} or obj["result"] != "没有":
            raise M.Bad("AI_OUTPUT_INVALID")
        return OrderedDict([
            ("found", False),
            ("result", "没有"),
        ])

    if canonical_input is not None:
        is_select = ("options" in canonical_input)
    else:
        is_select = ("selected" in obj and "value" not in obj)

    val_key = "selected" if is_select else "value"
    req_keys = {"found", val_key, "basis_fields", "evidence_quotes", "reasoning"}
    _check_dict_keys(
        obj,
        req_keys,
        req_keys,
        allowed_empty_list_keys=("basis_fields",),
        err_code="AI_OUTPUT_INVALID",
    )
    v_str = obj[val_key]
    if not _non_blank_no_control(v_str):
        raise M.Bad("AI_OUTPUT_INVALID")
    if is_select and canonical_input is not None:
        opts = canonical_input["options"]
        allowed_sel = set(opts) if isinstance(opts[0], str) else {o["key"] for o in opts}
        if v_str not in allowed_sel:
            raise M.Bad("AI_OUTPUT_INVALID")

    bfs_raw = obj["basis_fields"]
    if not isinstance(bfs_raw, list):
        raise M.Bad("AI_OUTPUT_INVALID")
    allowed_bf_names = None
    if canonical_input is not None:
        allowed_bf_names = (
            {p["name"] for p in canonical_input["params"]}
            | {p["name"] for p in canonical_input["prior_fields"]}
        )
    seen_bf = set()
    canon_bfs = []
    for bf in bfs_raw:
        if not _plain_text_ok(bf, quotes=False) or bf in seen_bf:
            raise M.Bad("AI_OUTPUT_INVALID")
        if allowed_bf_names is not None and bf not in allowed_bf_names:
            raise M.Bad("AI_OUTPUT_INVALID")
        seen_bf.add(bf)
        canon_bfs.append(bf)

    canon_eqs = _validate_quotes_list(obj["evidence_quotes"], "AI_OUTPUT_INVALID")
    rsn = obj["reasoning"]
    if not _non_blank_no_control(rsn):
        raise M.Bad("AI_OUTPUT_INVALID")

    return OrderedDict([
        ("found", True),
        (val_key, v_str),
        ("basis_fields", canon_bfs),
        ("evidence_quotes", canon_eqs),
        ("reasoning", rsn),
    ])


def _strip_ids_infer(copied):
    for item in copied.get("params", ()):
        item["value"] = _strip_named_value_field(item["value"])
    for item in copied.get("prior_fields", ()):
        item["value"] = _strip_named_value_field(item["value"])
    for opt in copied.get("options", ()):
        if isinstance(opt, dict) and "label" in opt:
            opt["label"] = _strip_ids_if_position_str(opt["label"])
    return copied


# ---------- 11. "推断核验" ----------

def _validate_input_verify_infer(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"field", "inferred_value", "basis_fields", "evidence_quotes", "reasoning"},
        {"field", "inferred_value", "basis_fields", "evidence_quotes", "reasoning"},
        allowed_empty_list_keys=("basis_fields",),
    )
    canon_field = _validate_field_meta(raw_inp["field"], require_description=True)
    iv = raw_inp["inferred_value"]
    if not _non_blank_no_control(iv):
        raise M.Bad("FORMAT_VALUE_INVALID")
    canon_bfs = _validate_dedup_named_values(raw_inp["basis_fields"])
    canon_eqs = _validate_quotes_list(raw_inp["evidence_quotes"], "FORMAT_VALUE_INVALID")
    rsn = raw_inp["reasoning"]
    if not _non_blank_no_control(rsn):
        raise M.Bad("FORMAT_VALUE_INVALID")
    return OrderedDict([
        ("field", canon_field),
        ("inferred_value", iv),
        ("basis_fields", canon_bfs),
        ("evidence_quotes", canon_eqs),
        ("reasoning", rsn),
    ])


def _validate_output_verify_infer(obj, _canonical_input=None):
    return _validate_output_verify_lookback(obj, _canonical_input)


def _strip_ids_verify_infer(copied):
    copied["inferred_value"] = _strip_ids_if_position_str(copied["inferred_value"])
    for item in copied.get("basis_fields", ()):
        item["value"] = _strip_named_value_field(item["value"])
    return copied


# ---------- 12. "生成引导问题" ----------

def _validate_input_guide_question(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"problem", "field", "asked_questions"},
        {"problem", "field", "asked_questions"},
        allowed_empty_list_keys=("asked_questions",),
    )
    canon_prob = _validate_previous_problem(raw_inp["problem"], allow_candidate_sources=True)
    prob_cfg = PROB.CONFIG_BY_KIND.get(canon_prob["kind"])
    if prob_cfg is None or prob_cfg["phase"] != "填写" or prob_cfg["hand_to"] != "用户":
        raise M.Bad("FORMAT_VALUE_INVALID")

    fld = raw_inp["field"]
    _check_dict_keys(
        fld,
        {"name", "description", "fill_mode", "type", "options"},
        {"name", "fill_mode"},
    )
    if not _plain_text_ok(fld["name"], quotes=False):
        raise M.Bad("FORMAT_VALUE_INVALID")
    fm = fld["fill_mode"]
    if fm == "抽取":
        if "options" in fld:
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_field = OrderedDict([("name", fld["name"])])
        if "description" in fld:
            if not _plain_text_ok(fld["description"], quotes=False):
                raise M.Bad("FORMAT_VALUE_INVALID")
            canon_field["description"] = fld["description"]
        canon_field["fill_mode"] = "抽取"
        if "type" in fld:
            if "description" not in fld:
                raise M.Bad("FORMAT_VALUE_INVALID")
            ft = fld["type"]
            _check_dict_keys(ft, {"base"}, {"base"})
            if not isinstance(ft["base"], str) or ft["base"] not in RL.SIX_VALUE_BUILTINS:
                raise M.Bad("FORMAT_VALUE_INVALID")
            canon_field["type"] = OrderedDict([("base", ft["base"])])
    elif fm == "选择":
        _check_dict_keys(
            fld,
            {"name", "description", "fill_mode", "options"},
            {"name", "description", "fill_mode", "options"},
        )
        if not _plain_text_ok(fld["description"], quotes=False):
            raise M.Bad("FORMAT_VALUE_INVALID")
        canon_opts = _validate_select_options_list(fld["options"], err_code="FORMAT_VALUE_INVALID")
        canon_field = OrderedDict([
            ("name", fld["name"]),
            ("description", fld["description"]),
            ("fill_mode", "选择"),
            ("options", canon_opts),
        ])
    else:
        raise M.Bad("FORMAT_VALUE_INVALID")

    aqs = raw_inp["asked_questions"]
    if not isinstance(aqs, list) or any(not _non_blank_no_control(q) for q in aqs):
        raise M.Bad("FORMAT_VALUE_INVALID")

    return OrderedDict([
        ("problem", canon_prob),
        ("field", canon_field),
        ("asked_questions", list(aqs)),
    ])


def _validate_output_guide_question(obj, canonical_input=None):
    if not isinstance(obj, dict) or "question" not in obj:
        raise M.Bad("AI_OUTPUT_INVALID")
    if canonical_input is not None:
        fm = canonical_input["field"]["fill_mode"]
    else:
        fm = "选择" if "options" in obj else "抽取"

    if fm == "抽取":
        _check_dict_keys(obj, {"question"}, {"question"}, err_code="AI_OUTPUT_INVALID")
        q = obj["question"]
        if not _non_blank_no_control(q):
            raise M.Bad("AI_OUTPUT_INVALID")
        return OrderedDict([("question", q)])

    _check_dict_keys(obj, {"question", "options"}, {"question", "options"}, err_code="AI_OUTPUT_INVALID")
    q = obj["question"]
    if not _non_blank_no_control(q):
        raise M.Bad("AI_OUTPUT_INVALID")
    canon_out_opts = _validate_select_options_list(obj["options"], err_code="AI_OUTPUT_INVALID")
    if canonical_input is not None and canon_out_opts != canonical_input["field"]["options"]:
        raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([
        ("question", q),
        ("options", canon_out_opts),
    ])


def _strip_ids_guide_question(copied):
    prob = copied.get("problem", {})
    if "position" in prob:
        prob["position"] = _strip_ids_if_position_str(prob["position"])
    if "found_at" in prob:
        prob["found_at"] = _strip_ids_if_position_str(prob["found_at"])
    fld = copied.get("field", {})
    for opt in fld.get("options", ()):
        if isinstance(opt, dict) and "label" in opt:
            opt["label"] = _strip_ids_if_position_str(opt["label"])
    return copied


# ---------- 13. "影响范围判定" ----------

def _parse_composite_instance_position(pos_str, err_code):
    if not isinstance(pos_str, str):
        raise M.Bad(err_code)
    pr = L.instance_position(pos_str)
    if "error" in pr:
        raise M.Bad(err_code)
    p_ok = pr["ok"]
    if p_ok["path"] and "id" not in p_ok["path"][-1]:
        raise M.Bad(err_code)
    return p_ok


def _is_strict_ancestor_parsed_pos(anc_parsed, child_parsed):
    return (
        anc_parsed["stage"] == child_parsed["stage"]
        and anc_parsed["root"] == child_parsed["root"]
        and len(anc_parsed["path"]) < len(child_parsed["path"])
        and child_parsed["path"][:len(anc_parsed["path"])] == anc_parsed["path"]
    )


def _validate_input_impact_scope(raw_inp):
    _check_dict_keys(
        raw_inp,
        {"annotation_text", "question_text", "instances"},
        {"annotation_text", "question_text", "instances"},
    )
    ann_txt = raw_inp["annotation_text"]
    if not SRC._is_valid_doc_content(ann_txt):
        raise M.Bad("FORMAT_VALUE_INVALID")
    q_txt = raw_inp["question_text"]
    if not _non_blank_no_control(q_txt):
        raise M.Bad("FORMAT_VALUE_INVALID")

    insts_raw = raw_inp["instances"]
    if not isinstance(insts_raw, list) or not insts_raw:
        raise M.Bad("FORMAT_VALUE_INVALID")

    canon_insts = []
    prev_parsed = None
    for item in insts_raw:
        _check_dict_keys(
            item,
            {"position", "type_name", "type_description", "rendered_sentence"},
            {"position", "type_name", "rendered_sentence"},
        )
        pos_str = item["position"]
        cur_parsed = _parse_composite_instance_position(pos_str, "FORMAT_VALUE_INVALID")
        if prev_parsed is not None and not _is_strict_ancestor_parsed_pos(cur_parsed, prev_parsed):
            raise M.Bad("FORMAT_VALUE_INVALID")
        prev_parsed = cur_parsed

        tname = item["type_name"]
        if not _plain_text_ok(tname, quotes=False):
            raise M.Bad("FORMAT_VALUE_INVALID")
        ci = OrderedDict([
            ("position", pos_str),
            ("type_name", tname),
        ])
        if "type_description" in item:
            tdesc = item["type_description"]
            if not _plain_text_ok(tdesc, quotes=False):
                raise M.Bad("FORMAT_VALUE_INVALID")
            ci["type_description"] = tdesc
        rs = item["rendered_sentence"]
        if not _non_blank_no_control(rs):
            raise M.Bad("FORMAT_VALUE_INVALID")
        ci["rendered_sentence"] = rs
        canon_insts.append(ci)

    return OrderedDict([
        ("annotation_text", ann_txt),
        ("question_text", q_txt),
        ("instances", canon_insts),
    ])


def _validate_output_impact_scope(obj, canonical_input=None):
    if not isinstance(obj, dict) or "propagate" not in obj:
        raise M.Bad("AI_OUTPUT_INVALID")
    prop = obj["propagate"]
    if not isinstance(prop, bool):
        raise M.Bad("AI_OUTPUT_INVALID")

    if prop is False:
        _check_dict_keys(obj, {"propagate", "reason"}, {"propagate", "reason"}, err_code="AI_OUTPUT_INVALID")
        rsn = obj["reason"]
        if not _plain_text_ok(rsn, quotes=False):
            raise M.Bad("AI_OUTPUT_INVALID")
        return OrderedDict([
            ("propagate", False),
            ("reason", rsn),
        ])

    _check_dict_keys(
        obj,
        {"propagate", "target_position", "evidence_quotes", "reason"},
        {"propagate", "target_position", "evidence_quotes", "reason"},
        err_code="AI_OUTPUT_INVALID",
    )
    tpos = obj["target_position"]
    _parse_composite_instance_position(tpos, "AI_OUTPUT_INVALID")
    if canonical_input is not None:
        inst_chain = canonical_input["instances"]
        if len(inst_chain) < 2:
            raise M.Bad("AI_OUTPUT_INVALID")
        allowed_targets = {it["position"] for it in inst_chain[1:]}
        if tpos not in allowed_targets:
            raise M.Bad("AI_OUTPUT_INVALID")

    canon_eqs = _validate_quotes_list(obj["evidence_quotes"], "AI_OUTPUT_INVALID")
    rsn = obj["reason"]
    if not _plain_text_ok(rsn, quotes=False):
        raise M.Bad("AI_OUTPUT_INVALID")

    return OrderedDict([
        ("propagate", True),
        ("target_position", tpos),
        ("evidence_quotes", canon_eqs),
        ("reason", rsn),
    ])


def _strip_ids_impact_scope(copied):
    for item in copied.get("instances", ()):
        item["position"] = _strip_ids_if_position_str(item["position"])
    return copied


def _rebind_cached_output_for_call(call_kind, cached_output, real_canon_input):
    """跨执行命中 ai_cache 时的输出重绑定纯函数（ai_cache 原缓存条目保持只读不变）。"""
    rebound = copy.deepcopy(cached_output)
    if call_kind == "影响范围判定" and rebound.get("propagate") is True:
        stripped_target = _strip_ids_if_position_str(rebound["target_position"])
        for anc_item in real_canon_input.get("instances", ())[1:]:
            if _strip_ids_if_position_str(anc_item["position"]) == stripped_target:
                rebound["target_position"] = anc_item["position"]
                break
    return rebound


# ---------- 去实例标识归一化与契约注册表 ----------

def _strip_ids_if_position_str(val):
    if not isinstance(val, str):
        return val
    is_inst_pos = ("ok" in L.instance_position(val))
    is_dyn_def_pos = False
    if not is_inst_pos and val.startswith("dyn/"):
        dp = L.def_position(val)
        is_dyn_def_pos = ("ok" in dp and dp["ok"]["type"]["kind"] == "dynamic")
    if is_inst_pos or is_dyn_def_pos:
        return re.sub(rf"\[{L.INST_ID}\]", "[*]", val)
    return val


def _strip_named_value_field(v):
    if isinstance(v, str):
        return _strip_ids_if_position_str(v)
    if isinstance(v, list):
        return [_strip_ids_if_position_str(el) for el in v]
    return v


def _strip_ids_previous_problem(copied):
    if "previous_problem" in copied:
        pp = copied["previous_problem"]
        pp["position"] = _strip_ids_if_position_str(pp["position"])
        pp["found_at"] = _strip_ids_if_position_str(pp["found_at"])
    return copied


def _strip_ids_nl_bindings(copied):
    for b in copied.get("bindings", ()):
        b["ref"] = _strip_ids_if_position_str(b["ref"])
        b["value"] = _strip_named_value_field(b["value"])
    return copied


def _strip_ids_noop(copied):
    return copied


CALL_CONTRACTS = OrderedDict([
    ("抽取", {
        "validate_input": _validate_input_extract,
        "validate_output": _validate_output_extract,
        "strip_ids": _strip_ids_extract,
    }),
    ("选择", {
        "validate_input": _validate_input_select,
        "validate_output": _validate_output_select,
        "strip_ids": _strip_ids_previous_problem,
    }),
    ("定位出处", {
        "validate_input": _validate_input_locate,
        "validate_output": _validate_output_locate,
        "strip_ids": _strip_ids_previous_problem,
    }),
    ("列项", {
        "validate_input": _validate_input_list_items,
        "validate_output": _validate_output_list_items,
        "strip_ids": _strip_ids_previous_problem,
    }),
    ("列全核验", {
        "validate_input": _validate_input_completeness,
        "validate_output": _validate_output_completeness,
        "strip_ids": _strip_ids_noop,
    }),
    ("字段校验（自然语言）", {
        "validate_input": _validate_input_nl_field_check,
        "validate_output": _validate_output_nl_field_check,
        "strip_ids": _strip_ids_nl_field_check,
    }),
    ("类型校验（自然语言）", {
        "validate_input": _validate_input_nl_type_check,
        "validate_output": _validate_output_nl_type_check,
        "strip_ids": _strip_ids_nl_bindings,
    }),
    ("还原检查", {
        "validate_input": _validate_input_reconstruct,
        "validate_output": _validate_output_reconstruct,
        "strip_ids": _strip_ids_noop,
    }),
    ("回查核验（归属）", {
        "validate_input": _validate_input_verify_lookback,
        "validate_output": _validate_output_verify_lookback,
        "strip_ids": _strip_ids_verify_lookback,
    }),
    ("推断", {
        "validate_input": _validate_input_infer,
        "validate_output": _validate_output_infer,
        "strip_ids": _strip_ids_infer,
    }),
    ("推断核验", {
        "validate_input": _validate_input_verify_infer,
        "validate_output": _validate_output_verify_infer,
        "strip_ids": _strip_ids_verify_infer,
    }),
    ("生成引导问题", {
        "validate_input": _validate_input_guide_question,
        "validate_output": _validate_output_guide_question,
        "strip_ids": _strip_ids_guide_question,
    }),
    ("影响范围判定", {
        "validate_input": _validate_input_impact_scope,
        "validate_output": _validate_output_impact_scope,
        "strip_ids": _strip_ids_impact_scope,
    }),
])
assert set(CALL_CONTRACTS.keys()) == IMPLEMENTED_CALL_KINDS


def validate_and_canonicalize_call_input(call_kind, raw_inp):
    """校验并按规范固定键序构造调用输入；未支持调用抛 AI_CALL_KIND_UNSUPPORTED，输入不合契约抛 FORMAT_VALUE_INVALID。"""
    contract = CALL_CONTRACTS.get(call_kind)
    if contract is None:
        raise M.Bad("AI_CALL_KIND_UNSUPPORTED")
    return contract["validate_input"](raw_inp)


def validate_and_canonicalize_call_output(call_kind, raw_reply_text, canonical_input=None):
    """严格解析并校验模型回复文本是否满足该 call_kind 的固定 JSON 输出白名单（含跨输入输出校验）；不合格抛 AI_OUTPUT_INVALID。"""
    contract = CALL_CONTRACTS.get(call_kind)
    if contract is None:
        raise M.Bad("AI_CALL_KIND_UNSUPPORTED")
    obj = _strict_json_loads(raw_reply_text, "AI_OUTPUT_INVALID")
    return contract["validate_output"](obj, canonical_input)


def strip_instance_ids_for_fingerprint(canonical_input, call_kind=None):
    """复制规范化键序后的固定输入，按该调用契约规则抹除实例位置与 dyn/ 定义位置中的 [id] 为 [*]。"""
    copied = copy.deepcopy(canonical_input)
    if call_kind is not None:
        contract = CALL_CONTRACTS.get(call_kind)
        if contract is None:
            raise M.Bad("AI_CALL_KIND_UNSUPPORTED")
        return contract["strip_ids"](copied)
    _strip_ids_extract(copied)
    if isinstance(copied.get("current"), dict):
        _strip_ids_nl_field_check(copied)
    elif "bindings" in copied:
        _strip_ids_nl_bindings(copied)
    return copied


def compute_cache_fingerprint(call_kind, prompt_version, model_instance, stripped_canonical_input):
    payload = OrderedDict([
        ("call_kind", call_kind),
        ("prompt_version", prompt_version),
        ("model_instance", model_instance),
        ("input", stripped_canonical_input),
    ])
    raw_bytes = _compact_json(payload).encode("utf-8")
    return hashlib.sha256(raw_bytes).hexdigest()


# =====================================================================
# 有状态运行态：AiRuntime（继承 LinkRuntime，解耦不依赖 run_instance / run_problem）
# =====================================================================

class AiRuntime(RL.LinkRuntime):
    """步骤 4.5 运行态：管理 ai_provider_config、ai_model_instance、ai_cache 与 ai_call_log。"""

    def _allowed_state_keys(self):
        return SRC.BASE_LINK_STATE_KEYS | {"model_instances", "ai_cache", "ai_call_logs"}

    def _load_state(self, state, capability=None, state_present=False):
        self.model_instances = []
        self._model_instances_by_key = {}
        self.ai_cache = []
        self._cache_by_fp = {}
        self.ai_call_logs = []

        if state is None:
            if state_present:
                raise CaseStateError("state 给出时必须是对象，不能为 null")
            return
        if not isinstance(state, dict):
            raise CaseStateError(f"state 必须是对象：{state!r}")

        allowed = self._allowed_state_keys()
        if not set(state.keys()) <= allowed:
            raise CaseStateError(f"state 含未知键：{sorted(set(state.keys()) - allowed)}")

        base_state = {k: v for k, v in state.items() if k in SRC.BASE_LINK_STATE_KEYS}
        super()._load_state(base_state, capability=capability, state_present=True)

        self._load_model_instances_state(state.get("model_instances", []))
        self._load_ai_cache_state(state.get("ai_cache", []))
        self._load_ai_call_logs_state(state.get("ai_call_logs", []))

    def _load_model_instances_state(self, raw_mis):
        if not isinstance(raw_mis, list):
            raise CaseStateError("state.model_instances 必须是数组")

        mi_allowed = {
            "instance_key", "name", "provider_key", "provider_type",
            "provider_enabled", "model_id", "enabled", "is_default",
        }
        mi_required = {"instance_key", "model_id"}
        providers_seen = {}  # provider_key -> (provider_type, provider_enabled)

        for idx, rm in enumerate(raw_mis):
            where = f"state.model_instances[{idx}]"
            if not isinstance(rm, dict) or not rm:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in rm.items():
                if v is None:
                    raise CaseStateError(f"{where}.{k} 不能为 null")
            if not set(rm.keys()) <= mi_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(rm.keys()) - mi_allowed)}")
            if not mi_required <= set(rm.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(mi_required - set(rm.keys()))}")

            ikey = rm["instance_key"]
            if (not isinstance(ikey, str)
                    or not KEY_IDENT_64_RE.fullmatch(ikey)
                    or ikey == "fake-default"
                    or len(ikey) > AI_COLUMN_WIDTHS["ai_model_instance"]["instance_key"]):
                raise CaseStateError(f"{where}.instance_key 不合法或使用了保留名 fake-default：{ikey!r}")
            if ikey in self._model_instances_by_key:
                raise CaseStateError(f"{where}.instance_key 重复：{ikey!r}")

            name = rm.get("name", ikey)
            if not _plain_text_ok(name, quotes=False) or len(name) > AI_COLUMN_WIDTHS["ai_model_instance"]["name"]:
                raise CaseStateError(f"{where}.name 不合法或超长：{name!r}")

            pkey = rm.get("provider_key", f"prov-{ikey}")
            if (not isinstance(pkey, str)
                    or not KEY_IDENT_64_RE.fullmatch(pkey)
                    or len(pkey) > AI_COLUMN_WIDTHS["ai_provider_config"]["config_key"]):
                raise CaseStateError(f"{where}.provider_key 不合法或超长：{pkey!r}")

            ptype = rm.get("provider_type", "openai")
            if (not isinstance(ptype, str)
                    or ptype not in ALLOWED_STATE_PROVIDER_TYPES
                    or len(ptype) > AI_COLUMN_WIDTHS["ai_provider_config"]["provider_type"]):
                raise CaseStateError(f"{where}.provider_type 不在协议白名单中：{ptype!r}")

            penabled = rm.get("provider_enabled", True)
            if not isinstance(penabled, bool):
                raise CaseStateError(f"{where}.provider_enabled 必须是布尔值")

            if pkey in providers_seen:
                if providers_seen[pkey] != (ptype, penabled):
                    raise CaseStateError(f"{where}.provider_key ({pkey!r}) 与前序同通道记录的 provider_type/provider_enabled 不一致")
            else:
                providers_seen[pkey] = (ptype, penabled)

            mid = rm["model_id"]
            if not _non_blank_no_control(mid) or len(mid) > AI_COLUMN_WIDTHS["ai_model_instance"]["model_id"]:
                raise CaseStateError(f"{where}.model_id 不合法或超长：{mid!r}")

            enabled = rm.get("enabled", True)
            is_def = rm.get("is_default", False)
            if not isinstance(enabled, bool) or not isinstance(is_def, bool):
                raise CaseStateError(f"{where} enabled 与 is_default 必须是布尔值")

            rec = OrderedDict([
                ("instance_key", ikey),
                ("name", name),
                ("provider_key", pkey),
                ("provider_type", ptype),
                ("provider_enabled", penabled),
                ("model_id", mid),
                ("enabled", enabled),
                ("is_default", is_def),
            ])
            self.model_instances.append(rec)
            self._model_instances_by_key[ikey] = rec

    def _load_ai_cache_state(self, raw_caches):
        if not isinstance(raw_caches, list):
            raise CaseStateError("state.ai_cache 必须是数组")

        c_allowed = {"call_kind", "prompt_version", "model_instance", "input", "output", "fingerprint"}
        c_required = {"call_kind", "input", "output"}

        for idx, rc in enumerate(raw_caches):
            where = f"state.ai_cache[{idx}]"
            if not isinstance(rc, dict) or not rc:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in rc.items():
                if v is None:
                    raise CaseStateError(f"{where}.{k} 不能为 null")
            if not set(rc.keys()) <= c_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(rc.keys()) - c_allowed)}")
            if not c_required <= set(rc.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(c_required - set(rc.keys()))}")

            ck = rc["call_kind"]
            if not isinstance(ck, str) or ck not in IMPLEMENTED_CALL_KINDS:
                raise CaseStateError(f"{where}.call_kind 不合法：{ck!r}")

            pv = rc.get("prompt_version", "v1")
            if not isinstance(pv, str) or not PROMPT_VER_32_RE.fullmatch(pv):
                raise CaseStateError(f"{where}.prompt_version 不合法：{pv!r}")

            mi = rc.get("model_instance", "fake-default")
            if not isinstance(mi, str) or not KEY_IDENT_64_RE.fullmatch(mi):
                raise CaseStateError(f"{where}.model_instance 不合法：{mi!r}")

            try:
                canon_in = validate_and_canonicalize_call_input(ck, rc["input"])
            except M.Bad as b:
                raise CaseStateError(f"{where}.input 不符合 {ck} 固定输入格式 ({b.code})")

            raw_out = rc["output"]
            if not isinstance(raw_out, dict):
                raise CaseStateError(f"{where}.output 必须是对象")
            try:
                _ensure_json_value(raw_out, "AI_OUTPUT_INVALID")
                canon_out = validate_and_canonicalize_call_output(
                    ck, _compact_json(raw_out), canonical_input=canon_in
                )
            except M.Bad as b:
                raise CaseStateError(f"{where}.output 不符合 {ck} 固定输出格式 ({b.code})")

            stripped_in = strip_instance_ids_for_fingerprint(canon_in, call_kind=ck)
            fp = compute_cache_fingerprint(ck, pv, mi, stripped_in)
            if "fingerprint" in rc:
                if not isinstance(rc["fingerprint"], str) or rc["fingerprint"] != fp:
                    raise CaseStateError(
                        f"{where}.fingerprint ({rc['fingerprint']!r}) 与计算的 SHA-256 指纹 ({fp!r}) 不一致"
                    )
            if fp in self._cache_by_fp:
                raise CaseStateError(f"{where} 存在重复缓存指纹：{fp}")

            entry = {
                "fingerprint": fp,
                "call_kind": ck,
                "prompt_version": pv,
                "model_instance": mi,
                "canonical_input": stripped_in,
                "output": canon_out,
                "response_json": _compact_json(canon_out),
            }
            self.ai_cache.append(entry)
            self._cache_by_fp[fp] = entry

    def _load_ai_call_logs_state(self, raw_logs):
        if not isinstance(raw_logs, list):
            raise CaseStateError("state.ai_call_logs 必须是数组")

        l_allowed = {
            "instance_key", "provider_type", "model_id",
            "call_kind", "prompt_version", "fingerprint", "cache_hit",
            "execution_id", "instance_position",
            "status", "prompt", "reply", "error_message",
        }
        l_required = {"status", "prompt"}
        fw_keys = {"call_kind", "prompt_version", "fingerprint", "execution_id", "instance_position"}

        for idx, rl_item in enumerate(raw_logs):
            where = f"state.ai_call_logs[{idx}]"
            if not isinstance(rl_item, dict) or not rl_item:
                raise CaseStateError(f"{where} 必须是非空对象")
            for k, v in rl_item.items():
                if v is None:
                    raise CaseStateError(f"{where}.{k} 不能为 null")
            if not set(rl_item.keys()) <= l_allowed:
                raise CaseStateError(f"{where} 含未知键：{sorted(set(rl_item.keys()) - l_allowed)}")
            if not l_required <= set(rl_item.keys()):
                raise CaseStateError(f"{where} 缺少必填键：{sorted(l_required - set(rl_item.keys()))}")

            st = rl_item["status"]
            if not isinstance(st, str) or st not in ("SUCCESS", "FAILED"):
                raise CaseStateError(f"{where}.status 取值不合法：{st!r}")
            pmt = rl_item["prompt"]
            if not isinstance(pmt, str) or len(pmt) < 1:
                raise CaseStateError(f"{where}.prompt 必须是长度 >= 1 的字符串")

            if "instance_key" in rl_item:
                ik = rl_item["instance_key"]
                if not isinstance(ik, str) or not KEY_IDENT_64_RE.fullmatch(ik):
                    raise CaseStateError(f"{where}.instance_key 不合法：{ik!r}")
            if "provider_type" in rl_item:
                pt = rl_item["provider_type"]
                if not _non_blank_no_control(pt) or len(pt) > AI_COLUMN_WIDTHS["ai_call_log"]["provider_type"]:
                    raise CaseStateError(f"{where}.provider_type 不合法：{pt!r}")
            if "model_id" in rl_item:
                mid = rl_item["model_id"]
                if not _non_blank_no_control(mid) or len(mid) > AI_COLUMN_WIDTHS["ai_call_log"]["model_id"]:
                    raise CaseStateError(f"{where}.model_id 不合法：{mid!r}")
            if "reply" in rl_item and (not isinstance(rl_item["reply"], str) or len(rl_item["reply"]) < 1):
                raise CaseStateError(f"{where}.reply 必须是长度 >= 1 的字符串")
            if "error_message" in rl_item and (not isinstance(rl_item["error_message"], str) or len(rl_item["error_message"]) < 1):
                raise CaseStateError(f"{where}.error_message 必须是长度 >= 1 的字符串")

            is_framework = any(k in rl_item for k in fw_keys) or rl_item.get("cache_hit") is True
            if not is_framework:
                # 直调调试日志分支
                if "cache_hit" in rl_item and rl_item["cache_hit"] is not False:
                    raise CaseStateError(f"{where}.cache_hit 直调日志必须为 false")
                cache_hit_val = False
            else:
                # 框架调用日志分支（chk_ai_call_log_framework）
                for req_fw in ("call_kind", "prompt_version", "fingerprint", "cache_hit"):
                    if req_fw not in rl_item:
                        raise CaseStateError(f"{where} 框架日志缺少必填键 {req_fw}")
                ck = rl_item["call_kind"]
                if not isinstance(ck, str) or ck not in ALL_17_CALL_KINDS or len(ck) > AI_COLUMN_WIDTHS["ai_call_log"]["call_kind"]:
                    raise CaseStateError(f"{where}.call_kind 不合法：{ck!r}")
                pv = rl_item["prompt_version"]
                if not isinstance(pv, str) or not PROMPT_VER_32_RE.fullmatch(pv):
                    raise CaseStateError(f"{where}.prompt_version 不合法：{pv!r}")
                fp = rl_item["fingerprint"]
                if not isinstance(fp, str) or not HEX_64_RE.fullmatch(fp):
                    raise CaseStateError(f"{where}.fingerprint 必须是 64 位小写 hex：{fp!r}")
                ch = rl_item["cache_hit"]
                if not isinstance(ch, bool):
                    raise CaseStateError(f"{where}.cache_hit 必须是布尔值")
                cache_hit_val = ch

                ex_rec = None
                if "execution_id" in rl_item:
                    eid = rl_item["execution_id"]
                    ex_rec = self._find_execution(eid) if isinstance(eid, str) else None
                    if ex_rec is None:
                        raise CaseStateError(f"{where}.execution_id 在 state.executions 中不存在：{eid!r}")
                if "instance_position" in rl_item:
                    if ex_rec is None:
                        raise CaseStateError(f"{where}.instance_position 给出时必须同时给出 execution_id")
                    ipos = rl_item["instance_position"]
                    if (not isinstance(ipos, str)
                            or "error" in L.instance_position(ipos)
                            or L.instance_position(ipos)["ok"]["stage"] != ex_rec["stage"]
                            or len(ipos) > AI_COLUMN_WIDTHS["ai_call_log"]["instance_position"]):
                        raise CaseStateError(f"{where}.instance_position 不合法或 stage 不匹配：{ipos!r}")

            self.ai_call_logs.append(self._build_exported_log_dict(
                instance_key=rl_item.get("instance_key"),
                provider_type=rl_item.get("provider_type"),
                model_id=rl_item.get("model_id"),
                call_kind=rl_item.get("call_kind"),
                prompt_version=rl_item.get("prompt_version"),
                fingerprint=rl_item.get("fingerprint"),
                cache_hit=cache_hit_val,
                execution_id=rl_item.get("execution_id"),
                instance_position=rl_item.get("instance_position"),
                status=st,
                prompt=pmt,
                reply=rl_item.get("reply"),
                error_message=rl_item.get("error_message"),
            ))

    @staticmethod
    def _build_exported_log_dict(
        instance_key,
        provider_type,
        model_id,
        call_kind,
        prompt_version,
        fingerprint,
        cache_hit,
        execution_id,
        instance_position,
        status,
        prompt,
        reply,
        error_message,
    ):
        out = OrderedDict()
        if instance_key is not None:
            out["instance_key"] = instance_key
        if provider_type is not None:
            out["provider_type"] = provider_type
        if model_id is not None:
            out["model_id"] = model_id
        if call_kind is not None:
            out["call_kind"] = call_kind
        if prompt_version is not None:
            out["prompt_version"] = prompt_version
        if fingerprint is not None:
            out["fingerprint"] = fingerprint
        out["cache_hit"] = bool(cache_hit)
        if execution_id is not None:
            out["execution_id"] = execution_id
        if instance_position is not None:
            out["instance_position"] = instance_position
        out["status"] = status
        out["prompt"] = prompt
        if reply is not None:
            out["reply"] = reply
        if error_message is not None:
            out["error_message"] = error_message
        return out

    def export_state(self):
        base = super().export_state()
        base["model_instances"] = [copy.deepcopy(m) for m in self.model_instances]
        base["ai_cache"] = [
            OrderedDict([
                ("fingerprint", c["fingerprint"]),
                ("call_kind", c["call_kind"]),
                ("prompt_version", c["prompt_version"]),
                ("model_instance", c["model_instance"]),
                ("canonical_input", copy.deepcopy(c["canonical_input"])),
                ("output", copy.deepcopy(c["output"])),
            ])
            for c in self.ai_cache
        ]
        base["ai_call_logs"] = [copy.deepcopy(lg) for lg in self.ai_call_logs]
        return base

    # =====================================================================
    # 单笔调用参数校验、前置库表核对与脚本消费执行
    # =====================================================================

    def _validate_single_call_spec_layer2(self, spec_dict):
        """校验单笔调用的 ① call_kind -> ② model_instance/prompt_version -> ③ execution_id -> ④ instance_position -> ⑤ input。"""
        ck = spec_dict["call_kind"]
        if not isinstance(ck, str) or ck not in IMPLEMENTED_CALL_KINDS:
            raise M.Bad("AI_CALL_KIND_UNSUPPORTED")

        mi = "fake-default"
        if "model_instance" in spec_dict:
            mi = spec_dict["model_instance"]
            if not isinstance(mi, str) or not KEY_IDENT_64_RE.fullmatch(mi):
                raise M.Bad("FORMAT_VALUE_INVALID")

        pv = "v1"
        if "prompt_version" in spec_dict:
            pv = spec_dict["prompt_version"]
            if not isinstance(pv, str) or not PROMPT_VER_32_RE.fullmatch(pv):
                raise M.Bad("FORMAT_VALUE_INVALID")

        eid = None
        if "execution_id" in spec_dict:
            eid = spec_dict["execution_id"]
            if not isinstance(eid, str) or not re.fullmatch(L.INST_ID, eid):
                raise M.Bad("EXECUTION_ID_INVALID")

        ipos = None
        if "instance_position" in spec_dict:
            ipos = spec_dict["instance_position"]
            if not isinstance(ipos, str) or "error" in L.instance_position(ipos):
                raise M.Bad("INSTANCE_POSITION_INVALID")
            if eid is None or len(ipos) > AI_COLUMN_WIDTHS["ai_call_log"]["instance_position"]:
                raise M.Bad("FORMAT_VALUE_INVALID")

        real_canon_input = validate_and_canonicalize_call_input(ck, spec_dict["input"])
        return {
            "call_kind": ck,
            "model_instance": mi,
            "prompt_version": pv,
            "execution_id": eid,
            "instance_position": ipos,
            "real_canon_input": real_canon_input,
        }

    def _validate_single_call_precheck_layer3(self, parsed_call):
        """第 3 层前置查表检查（不消费脚本、不写日志）：① execution_id / stage -> ② model_instance 存在与启用。"""
        eid = parsed_call["execution_id"]
        ipos = parsed_call["instance_position"]
        if eid is not None:
            ex = self._find_execution(eid)
            if ex is None:
                raise M.Bad("EXECUTION_NOT_FOUND")
            if ipos is not None:
                if L.instance_position(ipos)["ok"]["stage"] != ex["stage"]:
                    raise M.Bad("FORMAT_VALUE_INVALID")

        mi = parsed_call["model_instance"]
        if mi == "fake-default":
            return ("fake-ai", "fake-script")

        mi_rec = self._model_instances_by_key.get(mi)
        if mi_rec is None:
            raise M.Bad("MODEL_INSTANCE_NOT_FOUND")
        if not mi_rec["enabled"] or not mi_rec["provider_enabled"]:
            raise M.Bad("MODEL_INSTANCE_DISABLED")
        return (mi_rec["provider_type"], mi_rec["model_id"])

    @staticmethod
    def _prepare_runtime_script_slots(canon_script):
        slots = []
        for s in canon_script["steps"]:
            entry = copy.deepcopy(s)
            entry["remaining"] = s["times"]
            slots.append(entry)
        return slots

    @staticmethod
    def _step_matches_call(step, call_kind, real_canon_input, real_compact_json):
        if step["remaining"] <= 0 or step["call_kind"] != call_kind:
            return False
        m = step.get("match")
        if m is None:
            return True
        if "field_name" in m:
            if real_canon_input.get("field", {}).get("name") != m["field_name"]:
                return False
        if "is_retry" in m:
            has_prev = ("previous_problem" in real_canon_input)
            if has_prev != m["is_retry"]:
                return False
        if "input_contains" in m:
            if m["input_contains"] not in real_compact_json:
                return False
        return True

    def _execute_invocation_step3(self, parsed_call, provider_info, script_slots, post_output_validator=None):
        """执行第 3 层调用期核心逻辑（五分支确定性落表与缓存读写；支持第 7/8 层注入引文唯一定位后置校验钩子）。"""
        ck = parsed_call["call_kind"]
        mi = parsed_call["model_instance"]
        pv = parsed_call["prompt_version"]
        eid = parsed_call["execution_id"]
        ipos = parsed_call["instance_position"]
        real_in = parsed_call["real_canon_input"]
        ptype, mid = provider_info

        real_in_compact = _compact_json(real_in)
        stripped_in = strip_instance_ids_for_fingerprint(real_in, call_kind=ck)
        fp = compute_cache_fingerprint(ck, pv, mi, stripped_in)
        prompt_text = f"[baton-prompt/{pv}] {ck}\n{real_in_compact}"

        # 分支 ②：命中 ai_cache 复用（不消费假 AI 脚本；支持跨执行重绑定与引文唯一定位后置校验钩子）
        cached = self._cache_by_fp.get(fp)
        if cached is not None:
            rebound_out = _rebind_cached_output_for_call(ck, cached["output"], real_in)
            rebound_reply = _compact_json(rebound_out)
            if post_output_validator is not None:
                try:
                    post_output_validator(rebound_out)
                except M.Bad:
                    self.ai_call_logs.append(self._build_exported_log_dict(
                        instance_key=mi,
                        provider_type=ptype,
                        model_id=mid,
                        call_kind=ck,
                        prompt_version=pv,
                        fingerprint=fp,
                        cache_hit=True,
                        execution_id=eid,
                        instance_position=ipos,
                        status="FAILED",
                        prompt=prompt_text,
                        reply=rebound_reply,
                        error_message="AI_OUTPUT_INVALID",
                    ))
                    return {"error": "AI_OUTPUT_INVALID"}
            self.ai_call_logs.append(self._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=True,
                execution_id=eid,
                instance_position=ipos,
                status="SUCCESS",
                prompt=prompt_text,
                reply=rebound_reply,
                error_message=None,
            ))
            return {"ok": OrderedDict([
                ("call_kind", ck),
                ("model_instance", mi),
                ("prompt_version", pv),
                ("fingerprint", fp),
                ("cache_hit", True),
                ("output", rebound_out),
            ])}

        # 未命中缓存：按序匹配首个剩余次数 > 0 的假 AI 脚本步骤
        matched_step = None
        for slot in script_slots:
            if self._step_matches_call(slot, ck, real_in, real_in_compact):
                matched_step = slot
                break

        # 分支 ④：假 AI 脚本无匹配（FAKE_AI_NO_MATCH）
        if matched_step is None:
            self.ai_call_logs.append(self._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=False,
                execution_id=eid,
                instance_position=ipos,
                status="FAILED",
                prompt=prompt_text,
                reply=None,
                error_message="FAKE_AI_NO_MATCH",
            ))
            return {"error": "FAKE_AI_NO_MATCH"}

        matched_step["remaining"] -= 1

        # 分支 ⑤：假 AI 脚本抛错（AI_INVOCATION_FAILED）
        if "throw_error" in matched_step:
            self.ai_call_logs.append(self._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=False,
                execution_id=eid,
                instance_position=ipos,
                status="FAILED",
                prompt=prompt_text,
                reply=None,
                error_message=matched_step["throw_error"],
            ))
            return {"error": "AI_INVOCATION_FAILED"}

        raw_reply_text = (
            matched_step["reply_raw"]
            if "reply_raw" in matched_step
            else _compact_json(matched_step["reply_json"])
        )

        # 分支 ③（AI_OUTPUT_INVALID，含跨输入校验与引文唯一定位预校验，均在入 ai_cache 前拦截）与分支 ①（写入 ai_cache + SUCCESS 日志）
        try:
            canon_out = validate_and_canonicalize_call_output(
                ck, raw_reply_text, canonical_input=real_in
            )
            if post_output_validator is not None:
                post_output_validator(canon_out)
        except M.Bad:
            self.ai_call_logs.append(self._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=False,
                execution_id=eid,
                instance_position=ipos,
                status="FAILED",
                prompt=prompt_text,
                reply=raw_reply_text,
                error_message="AI_OUTPUT_INVALID",
            ))
            return {"error": "AI_OUTPUT_INVALID"}

        resp_json = _compact_json(canon_out)
        cache_rec = {
            "fingerprint": fp,
            "call_kind": ck,
            "prompt_version": pv,
            "model_instance": mi,
            "canonical_input": stripped_in,
            "output": canon_out,
            "response_json": resp_json,
        }
        self.ai_cache.append(cache_rec)
        self._cache_by_fp[fp] = cache_rec

        self.ai_call_logs.append(self._build_exported_log_dict(
            instance_key=mi,
            provider_type=ptype,
            model_id=mid,
            call_kind=ck,
            prompt_version=pv,
            fingerprint=fp,
            cache_hit=False,
            execution_id=eid,
            instance_position=ipos,
            status="SUCCESS",
            prompt=prompt_text,
            reply=resp_json,
            error_message=None,
        ))
        return {"ok": OrderedDict([
            ("call_kind", ck),
            ("model_instance", mi),
            ("prompt_version", pv),
            ("fingerprint", fp),
            ("cache_hit", False),
            ("output", copy.deepcopy(canon_out)),
        ])}

    # =====================================================================
    # 两个有状态能力：ai.call 与 ai.call_sequence
    # =====================================================================

    def call(self, body):
        RL._check_body_layer1(
            body,
            required=("call_kind", "input", "fake_ai"),
            optional=("model_instance", "prompt_version", "execution_id", "instance_position"),
            allow_empty=False,
            has_state=self._has_state,
        )
        # 第 2 层：①–⑤ 调用参数 -> ⑥ fake_ai（内部错误统一映射为 FAKE_AI_SCRIPT_INVALID）
        parsed_call = self._validate_single_call_spec_layer2(body)
        try:
            canon_script = validate_fake_ai_script_obj(body["fake_ai"])
        except M.Bad:
            return {"error": "FAKE_AI_SCRIPT_INVALID"}

        # 第 3 层：①–② 前置查表 -> ③ 调用期执行与留痕
        provider_info = self._validate_single_call_precheck_layer3(parsed_call)
        script_slots = self._prepare_runtime_script_slots(canon_script)
        return self._execute_invocation_step3(parsed_call, provider_info, script_slots)

    def call_sequence(self, body):
        RL._check_body_layer1(
            body,
            required=("fake_ai", "calls"),
            optional=(),
            allow_empty=False,
            has_state=self._has_state,
        )
        calls_raw = body["calls"]
        if not isinstance(calls_raw, list):
            return {"error": "FORMAT_STRUCTURE_INVALID"}

        parsed_calls = []
        call_item_req = ("call_kind", "input")
        call_item_opt = ("model_instance", "prompt_version", "execution_id", "instance_position")
        for c_item in calls_raw:
            RL._check_body_layer1(
                c_item,
                required=call_item_req,
                optional=call_item_opt,
                allow_empty=False,
                has_state=False,
            )
            parsed_calls.append(self._validate_single_call_spec_layer2(c_item))

        try:
            canon_script = validate_fake_ai_script_obj(body["fake_ai"])
        except M.Bad:
            return {"error": "FAKE_AI_SCRIPT_INVALID"}

        # 前置核对全部调用项的执行存在性、stage 一致性与模型实例启用状态（前置错误零状态变动）
        provider_infos = [self._validate_single_call_precheck_layer3(pc) for pc in parsed_calls]

        script_slots = self._prepare_runtime_script_slots(canon_script)
        results_out = []
        for pc, p_info in zip(parsed_calls, provider_infos):
            step_res = self._execute_invocation_step3(pc, p_info, script_slots)
            if "error" in step_res:
                return step_res
            results_out.append(step_res["ok"])

        return {"ok": OrderedDict([("results", results_out)])}


STATEFUL_METHODS = {
    "ai.call": "call",
    "ai.call_sequence": "call_sequence",
}


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if capability not in STATEFUL_METHODS:
        raise ValueError(f"未知或无状态能力：{capability}")
    if not isinstance(inp, dict):
        rt = AiRuntime(state=None, capability=capability)
        empty_snap = rt.export_state()
        return {"error": "FORMAT_STRUCTURE_INVALID"}, copy.deepcopy(empty_snap), empty_snap
    rt = AiRuntime(
        state=inp.get("state"),
        capability=capability,
        state_present=("state" in inp),
    )
    before = copy.deepcopy(rt.export_state())
    body = {k: v for k, v in inp.items() if k != "state"}
    try:
        res = getattr(rt, STATEFUL_METHODS[capability])(body)
    except M.Bad as b:
        res = {"error": b.code}
    after = rt.export_state()
    return res, before, after


def verify_post_state(capability, inp, res, before, after):
    """由执行前状态和输入/脚本机械推导唯一期望后状态（含调用期命中缓存及失败留痕），与执行后导出状态做严格相等比较。"""
    if after["library"] != before["library"]:
        return "AI 能力修改了类型库状态"
    if after["allocated_ids"] != before["allocated_ids"]:
        return "AI 能力修改了全局已分配标识列表"
    if after["executions"] != before["executions"]:
        return "AI 能力修改了执行主表状态"
    if after["model_instances"] != before["model_instances"]:
        return "AI 能力修改了模型实例配置状态"

    invocation_errors = {"FAKE_AI_NO_MATCH", "AI_INVOCATION_FAILED", "AI_OUTPUT_INVALID"}
    if "error" in res and res["error"] not in invocation_errors:
        return None if after == before else f"前置报错 ({res['error']}) 后 AI 缓存或调用日志发生了变化"

    expected = copy.deepcopy(before)
    cache_by_fp = {c["fingerprint"]: c for c in expected["ai_cache"]}
    mi_by_key = {m["instance_key"]: m for m in expected["model_instances"]}

    canon_script = validate_fake_ai_script_obj(inp["fake_ai"])
    slots = AiRuntime._prepare_runtime_script_slots(canon_script)
    raw_calls = [inp] if capability == "ai.call" else inp["calls"]

    sim_results = []
    sim_err = None

    for c_item in raw_calls:
        ck = c_item["call_kind"]
        mi = c_item.get("model_instance", "fake-default")
        pv = c_item.get("prompt_version", "v1")
        eid = c_item.get("execution_id")
        ipos = c_item.get("instance_position")
        if mi == "fake-default":
            ptype, mid = ("fake-ai", "fake-script")
        else:
            mrec = mi_by_key[mi]
            ptype, mid = (mrec["provider_type"], mrec["model_id"])

        real_in = validate_and_canonicalize_call_input(ck, c_item["input"])
        real_compact = _compact_json(real_in)
        stripped_in = strip_instance_ids_for_fingerprint(real_in, call_kind=ck)
        fp = compute_cache_fingerprint(ck, pv, mi, stripped_in)
        prompt_text = f"[baton-prompt/{pv}] {ck}\n{real_compact}"

        if fp in cache_by_fp:
            c_hit = cache_by_fp[fp]
            rebound_out = _rebind_cached_output_for_call(ck, c_hit["output"], real_in)
            expected["ai_call_logs"].append(AiRuntime._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=True,
                execution_id=eid,
                instance_position=ipos,
                status="SUCCESS",
                prompt=prompt_text,
                reply=_compact_json(rebound_out),
                error_message=None,
            ))
            sim_results.append(OrderedDict([
                ("call_kind", ck),
                ("model_instance", mi),
                ("prompt_version", pv),
                ("fingerprint", fp),
                ("cache_hit", True),
                ("output", copy.deepcopy(rebound_out)),
            ]))
            continue

        matched = next(
            (sl for sl in slots if AiRuntime._step_matches_call(sl, ck, real_in, real_compact)),
            None,
        )
        if matched is None:
            expected["ai_call_logs"].append(AiRuntime._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=False,
                execution_id=eid,
                instance_position=ipos,
                status="FAILED",
                prompt=prompt_text,
                reply=None,
                error_message="FAKE_AI_NO_MATCH",
            ))
            sim_err = "FAKE_AI_NO_MATCH"
            break

        matched["remaining"] -= 1
        if "throw_error" in matched:
            expected["ai_call_logs"].append(AiRuntime._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=False,
                execution_id=eid,
                instance_position=ipos,
                status="FAILED",
                prompt=prompt_text,
                reply=None,
                error_message=matched["throw_error"],
            ))
            sim_err = "AI_INVOCATION_FAILED"
            break

        raw_reply = (
            matched["reply_raw"]
            if "reply_raw" in matched
            else _compact_json(matched["reply_json"])
        )
        try:
            canon_out = validate_and_canonicalize_call_output(
                ck, raw_reply, canonical_input=real_in
            )
        except M.Bad:
            expected["ai_call_logs"].append(AiRuntime._build_exported_log_dict(
                instance_key=mi,
                provider_type=ptype,
                model_id=mid,
                call_kind=ck,
                prompt_version=pv,
                fingerprint=fp,
                cache_hit=False,
                execution_id=eid,
                instance_position=ipos,
                status="FAILED",
                prompt=prompt_text,
                reply=raw_reply,
                error_message="AI_OUTPUT_INVALID",
            ))
            sim_err = "AI_OUTPUT_INVALID"
            break

        new_cache_entry = OrderedDict([
            ("fingerprint", fp),
            ("call_kind", ck),
            ("prompt_version", pv),
            ("model_instance", mi),
            ("canonical_input", stripped_in),
            ("output", canon_out),
        ])
        expected["ai_cache"].append(new_cache_entry)
        cache_by_fp[fp] = new_cache_entry
        expected["ai_call_logs"].append(AiRuntime._build_exported_log_dict(
            instance_key=mi,
            provider_type=ptype,
            model_id=mid,
            call_kind=ck,
            prompt_version=pv,
            fingerprint=fp,
            cache_hit=False,
            execution_id=eid,
            instance_position=ipos,
            status="SUCCESS",
            prompt=prompt_text,
            reply=_compact_json(canon_out),
            error_message=None,
        ))
        sim_results.append(OrderedDict([
            ("call_kind", ck),
            ("model_instance", mi),
            ("prompt_version", pv),
            ("fingerprint", fp),
            ("cache_hit", False),
            ("output", copy.deepcopy(canon_out)),
        ]))

    if sim_err is not None:
        if res != {"error": sim_err}:
            return f"推导调用期错误 {sim_err} 与实际返回 {res} 不一致"
    else:
        exp_ok = sim_results[0] if capability == "ai.call" else OrderedDict([("results", sim_results)])
        if res != {"ok": exp_ok}:
            return "推导调用成功输出与实际返回不一致"

    if after != expected:
        return "执行后导出的完整状态与机械构造的期望后状态不一致"
    return None


def run(capability, inp):
    if capability == "ai.validate_script":
        return validate_script(inp)
    res, _, _ = execute_with_state(capability, inp)
    return res
