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

IMPLEMENTED_CALL_KINDS = {"抽取"}

KEY_IDENT_64_RE = re.compile(r"^[a-zA-Z0-9._-]{1,64}$")
PROMPT_VER_32_RE = re.compile(r"^[a-zA-Z0-9._-]{1,32}$")
HEX_64_RE = re.compile(r"^[0-9a-f]{64}$")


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
# 同时兼容 V1__baseline_schema.sql 的 6 种协议类型与 README.md 表格列举的基线协议名
ALLOWED_STATE_PROVIDER_TYPES = V1_PROVIDER_TYPES | {"openai-compatible", "ollama", "cli"}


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
# 示例调用 "抽取" 固定输入 / 固定 JSON 输出契约与去实例标识 SHA-256 指纹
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


def validate_and_canonicalize_call_input(call_kind, raw_inp):
    """校验并按规范固定键序构造调用输入；不合要求抛 M.Bad('FORMAT_VALUE_INVALID')。"""
    if call_kind != "抽取":
        raise M.Bad("AI_CALL_KIND_UNSUPPORTED")

    if not isinstance(raw_inp, dict) or not raw_inp:
        raise M.Bad("FORMAT_VALUE_INVALID")
    for k, v in raw_inp.items():
        if v is None or v == {}:
            raise M.Bad("FORMAT_VALUE_INVALID")
        if v == [] and k not in ("params", "prior_fields"):
            raise M.Bad("FORMAT_VALUE_INVALID")

    allowed = {"materials", "field", "params", "prior_fields", "previous_problem"}
    required = {"materials", "field", "params", "prior_fields"}
    if not set(raw_inp.keys()) <= allowed or not required <= set(raw_inp.keys()):
        raise M.Bad("FORMAT_VALUE_INVALID")

    # 1. materials
    mats = raw_inp["materials"]
    if not isinstance(mats, list) or not mats:
        raise M.Bad("FORMAT_VALUE_INVALID")
    for m in mats:
        if not SRC._is_valid_doc_content(m):
            raise M.Bad("FORMAT_VALUE_INVALID")

    # 2. field
    fld = raw_inp["field"]
    if not isinstance(fld, dict) or set(fld.keys()) != {"name", "description", "type"}:
        raise M.Bad("FORMAT_VALUE_INVALID")
    if not _plain_text_ok(fld["name"], quotes=False) or not _plain_text_ok(fld["description"], quotes=False):
        raise M.Bad("FORMAT_VALUE_INVALID")

    ft = fld["type"]
    if not isinstance(ft, dict) or not ft:
        raise M.Bad("FORMAT_VALUE_INVALID")
    for tv in ft.values():
        if tv is None or tv == {} or tv == []:
            raise M.Bad("FORMAT_VALUE_INVALID")
    ft_allowed = {"base", "options", "options_ordered", "min_value", "max_value"}
    if not set(ft.keys()) <= ft_allowed or "base" not in ft:
        raise M.Bad("FORMAT_VALUE_INVALID")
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

    # 3. params & prior_fields
    def _validate_named_values(arr):
        if not isinstance(arr, list):
            raise M.Bad("FORMAT_VALUE_INVALID")
        out = []
        for item in arr:
            if not isinstance(item, dict) or set(item.keys()) != {"name", "value"}:
                raise M.Bad("FORMAT_VALUE_INVALID")
            if not _plain_text_ok(item["name"], quotes=False):
                raise M.Bad("FORMAT_VALUE_INVALID")
            v = item["value"]
            if isinstance(v, str):
                if not _non_blank_no_control(v):
                    raise M.Bad("FORMAT_VALUE_INVALID")
                cv = v
            elif isinstance(v, list):
                for el in v:
                    if not _non_blank_no_control(el):
                        raise M.Bad("FORMAT_VALUE_INVALID")
                cv = list(v)
            else:
                raise M.Bad("FORMAT_VALUE_INVALID")
            out.append(OrderedDict([("name", item["name"]), ("value", cv)]))
        return out

    canon_params = _validate_named_values(raw_inp["params"])
    canon_priors = _validate_named_values(raw_inp["prior_fields"])

    out_inp = OrderedDict([
        ("materials", list(mats)),
        ("field", canon_field),
        ("params", canon_params),
        ("prior_fields", canon_priors),
    ])

    # 4. previous_problem（可选）
    if "previous_problem" in raw_inp:
        pp = raw_inp["previous_problem"]
        if not isinstance(pp, dict) or set(pp.keys()) != {"kind", "position", "found_at", "reason"}:
            raise M.Bad("FORMAT_VALUE_INVALID")
        if not isinstance(pp["kind"], str) or pp["kind"] not in PROB.CONFIG_BY_KIND:
            raise M.Bad("FORMAT_VALUE_INVALID")
        if not isinstance(pp["position"], str) or "error" in L.instance_position(pp["position"]):
            raise M.Bad("FORMAT_VALUE_INVALID")
        if not _non_blank_no_control(pp["found_at"]) or not _non_blank_no_control(pp["reason"]):
            raise M.Bad("FORMAT_VALUE_INVALID")
        out_inp["previous_problem"] = OrderedDict([
            ("kind", pp["kind"]),
            ("position", pp["position"]),
            ("found_at", pp["found_at"]),
            ("reason", pp["reason"]),
        ])

    return out_inp


def validate_and_canonicalize_call_output(call_kind, raw_reply_text):
    """严格解析并校验模型回复文本是否满足该 call_kind 的固定 JSON 输出格式；不合格抛 M.Bad('AI_OUTPUT_INVALID')。"""
    if call_kind != "抽取":
        raise M.Bad("AI_CALL_KIND_UNSUPPORTED")

    obj = _strict_json_loads(raw_reply_text, "AI_OUTPUT_INVALID")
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
        if not _non_blank_no_control(val):
            raise M.Bad("AI_OUTPUT_INVALID")
        if not isinstance(qt, str) or len(qt) < 1 or "\x00" in qt:
            raise M.Bad("AI_OUTPUT_INVALID")
        return OrderedDict([
            ("found", True),
            ("value", val),
            ("quote", qt),
        ])

    # found is False
    if set(obj.keys()) != {"found", "result"} or obj["result"] != "没有":
        raise M.Bad("AI_OUTPUT_INVALID")
    return OrderedDict([
        ("found", False),
        ("result", "没有"),
    ])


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


def strip_instance_ids_for_fingerprint(canonical_input):
    """复制规范化键序后的固定输入，抹除 previous_problem.position / found_at 及 params / prior_fields 值中位置路径的 [id] 为 [*]。"""
    copied = copy.deepcopy(canonical_input)
    for item in copied.get("params", ()):
        item["value"] = _strip_named_value_field(item["value"])
    for item in copied.get("prior_fields", ()):
        item["value"] = _strip_named_value_field(item["value"])
    if "previous_problem" in copied:
        pp = copied["previous_problem"]
        pp["position"] = _strip_ids_if_position_str(pp["position"])
        pp["found_at"] = _strip_ids_if_position_str(pp["found_at"])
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
                canon_out = validate_and_canonicalize_call_output(ck, _compact_json(raw_out))
            except M.Bad as b:
                raise CaseStateError(f"{where}.output 不符合 {ck} 固定输出格式 ({b.code})")

            stripped_in = strip_instance_ids_for_fingerprint(canon_in)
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

    def _execute_invocation_step3(self, parsed_call, provider_info, script_slots):
        """执行第 3 层调用期核心逻辑（五分支确定性落表与缓存读写）。"""
        ck = parsed_call["call_kind"]
        mi = parsed_call["model_instance"]
        pv = parsed_call["prompt_version"]
        eid = parsed_call["execution_id"]
        ipos = parsed_call["instance_position"]
        real_in = parsed_call["real_canon_input"]
        ptype, mid = provider_info

        real_in_compact = _compact_json(real_in)
        stripped_in = strip_instance_ids_for_fingerprint(real_in)
        fp = compute_cache_fingerprint(ck, pv, mi, stripped_in)
        prompt_text = f"[baton-prompt/{pv}] {ck}\n{real_in_compact}"

        # 分支 ②：命中 ai_cache 复用（不消费假 AI 脚本）
        cached = self._cache_by_fp.get(fp)
        if cached is not None:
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
                reply=cached["response_json"],
                error_message=None,
            ))
            return {"ok": OrderedDict([
                ("call_kind", ck),
                ("model_instance", mi),
                ("prompt_version", pv),
                ("fingerprint", fp),
                ("cache_hit", True),
                ("output", copy.deepcopy(cached["output"])),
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

        # 分支 ③（AI_OUTPUT_INVALID）与分支 ①（输出合格写入 ai_cache + SUCCESS 日志）
        try:
            canon_out = validate_and_canonicalize_call_output(ck, raw_reply_text)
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
        stripped_in = strip_instance_ids_for_fingerprint(real_in)
        fp = compute_cache_fingerprint(ck, pv, mi, stripped_in)
        prompt_text = f"[baton-prompt/{pv}] {ck}\n{real_compact}"

        if fp in cache_by_fp:
            c_hit = cache_by_fp[fp]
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
                reply=_compact_json(c_hit["output"]),
                error_message=None,
            ))
            sim_results.append(OrderedDict([
                ("call_kind", ck),
                ("model_instance", mi),
                ("prompt_version", pv),
                ("fingerprint", fp),
                ("cache_hit", True),
                ("output", copy.deepcopy(c_hit["output"])),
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
            canon_out = validate_and_canonicalize_call_output(ck, raw_reply)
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
