#!/usr/bin/env python3
"""版本与设计管理的参考实现（设计阶段的核对工具，不是产品代码）。

按《元逻辑》二、5 与第七部分（V1–V10），在内存中实现设计、草稿、定稿、级联升级、预演与不再推荐，
定稿与级联的静态检查直接调用 reference_check.py。结果结构与错误码见 docs/tests/README.md 第三节第 6 小节。
"""
from collections import OrderedDict
import copy
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "design", "types", "tools"))
sys.path.insert(0, os.path.join(HERE, "..", "..", "design", "db", "tools"))
import convert  # noqa: E402
import roundtrip as RT  # noqa: E402
import reference_check as C  # noqa: E402
import reference_db as DB  # noqa: E402
import reference_lex as L  # noqa: E402
import reference_model as M  # noqa: E402

RESERVED_PREFIX = "级联："
DESIGN_STATUSES = {"进行中", "已定稿", "已放弃"}


class CaseStateError(Exception):
    """用例给的前置状态本身不合规（不是被测操作的错误码）。"""


def _check_draft_entry_format(entry):
    """草稿 entry 先过四步格式检查的第 1–3 步；第 4 步查 identifier 取值时若为内置类型报 TYPE_BUILTIN（V10）。"""
    M.obj(entry, ["identifier", "name", "sentence", "fields"], ["description", "params", "type_checks"],
          containers={"params": list, "fields": list, "type_checks": list})
    k = M.type_name(entry["identifier"])
    M.need("version" not in k and k["kind"] != "dynamic", "FORMAT_VALUE_INVALID")
    if k["kind"] == "builtin":
        raise M.Bad("TYPE_BUILTIN")
    M.check_type_entry(entry, False)


def _static_deps_of_entry(entry):
    """提取条目中 V2 范围的全部静态类型引用：[(不带版本全名, 版本号或None), ...]。"""
    out = []

    def add(text):
        if text.startswith("{"):
            return
        r = L.type_ref(text)
        if "ok" in r and r["ok"]["kind"] == "static":
            out.append((r["ok"]["name"], r["ok"].get("version")))

    for p in entry.get("params", []):
        add(p["type"])
    for f in entry["fields"]:
        if "type" in f:
            add(f["type"])
        for c in f.get("field_checks", []):
            if c["form"] == "表达式":
                for lit in RT.extract_type_literals(c["content"], True):
                    add(lit)
    for c in entry.get("type_checks", []):
        if c["form"] == "表达式":
            for lit in RT.extract_type_literals(c["content"], True):
                add(lit)
    return out


def _rewrite_entry_versions(entry, version_map):
    """将条目中的类型引用按 version_map（原写法 -> 新版本号）替换，返回规范类型条目。"""
    t = copy.deepcopy(entry)

    def repl_type(text):
        if text in version_map:
            base = text.split("@")[0]
            return f"{base}@{version_map[text]}"
        return text

    for p in t.get("params", []):
        p["type"] = repl_type(p["type"])
    for f in t["fields"]:
        if "type" in f:
            f["type"] = repl_type(f["type"])
        for a in f.get("arguments", []):
            a["value"] = RT.rewrite_type_literals(a["value"], False, version_map)
        for c in f.get("field_checks", []):
            if c["form"] == "表达式":
                c["content"] = RT.rewrite_type_literals(c["content"], True, version_map)
    for c in t.get("type_checks", []):
        if c["form"] == "表达式":
            c["content"] = RT.rewrite_type_literals(c["content"], True, version_map)
    return convert.canon_type(t)


def _topo_sort(nodes, dep_map):
    """自下而上拓扑排序；同一批依赖已就绪的结点按全名字典序排列。定稿前已由 S3 保证无环（含自环）。"""
    node_set = set(nodes)
    deps = {u: {v for v in dep_map.get(u, set()) if v in node_set} for u in node_set}
    done = set()
    order = []
    while len(order) < len(node_set):
        ready = sorted(u for u in node_set - done if deps[u] <= done)
        if not ready:
            raise RuntimeError(f"拓扑排序遇到环（应由 S3 拒绝）：{sorted(node_set - done)}")
        nxt = ready[0]
        order.append(nxt)
        done.add(nxt)
    return order


def _json_strict_equal(a, b):
    """严格 JSON 值比较（对象忽略键顺序、数组比较顺序、布尔与整数不相等、缺键与 None 不等）。"""
    if isinstance(a, bool) or isinstance(b, bool):
        return isinstance(a, bool) and isinstance(b, bool) and a is b
    if a is None or b is None:
        return a is None and b is None
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return a == b
    if isinstance(a, str) and isinstance(b, str):
        return a == b
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(_json_strict_equal(x, y) for x, y in zip(a, b))
    if isinstance(a, dict) and isinstance(b, dict):
        return set(a.keys()) == set(b.keys()) and all(_json_strict_equal(a[k], b[k]) for k in a)
    return False


def _parse_import_input(inp, require_preview):
    """解析并校验 import_preview / import 的外层输入与 baton-types/2 设计包格式。"""
    body = {k: v for k, v in inp.items() if k != "state"}
    M.need(isinstance(body, dict) and bool(body), "FORMAT_STRUCTURE_INVALID")
    for k, v in body.items():
        if k == "preview" and require_preview:
            M.need(isinstance(v, dict), "FORMAT_STRUCTURE_INVALID")
        else:
            M.need(v is not None and v != [] and v != {}, "FORMAT_STRUCTURE_INVALID")
    if "package" in body:
        M.need(isinstance(body["package"], dict), "FORMAT_STRUCTURE_INVALID")
    allowed = {"package", "text", "preview"} if require_preview else {"package", "text"}
    for k in body:
        M.need(k in allowed, "FORMAT_KEY_UNKNOWN")
    if require_preview:
        M.need("preview" in body, "FORMAT_KEY_MISSING")
    M.need(("package" in body) != ("text" in body), "FORMAT_STRUCTURE_INVALID")
    if "text" in body:
        M.need(isinstance(body["text"], str), "FORMAT_VALUE_INVALID")
        raw_text = body["text"]
    else:
        raw_text = json.dumps(body["package"], ensure_ascii=False, indent=2) + "\n"
    pkg = M.parse(raw_text)
    M.read(pkg)
    if pkg["package"] != "设计":
        raise M.Bad("FORMAT_UNSUPPORTED")
    return pkg, body.get("preview")


class Library:
    def __init__(self, state=None):
        self.builtin_names = DB.load_builtin_names()
        self.finalized = []  # [canon_finalized_entry, ...]
        self.designs = []    # [OrderedDict(name, description?, status, types, cascade_causes), ...]
        self.registered_type_defs = set(self.builtin_names)  # 模拟库表 type_def（不带版本引用自动登记后保留）
        self._load_state(state)

    def _register_entry_type_defs(self, entry):
        self.registered_type_defs.add(entry["identifier"])
        for name, ver in _static_deps_of_entry(entry):
            if ver is None:
                self.registered_type_defs.add(name)
        for f in entry["fields"]:
            for a in f.get("arguments", []):
                for lit in RT.extract_type_literals(a["value"], False):
                    r = L.type_ref(lit)
                    if "ok" in r and r["ok"]["kind"] == "static" and "version" not in r["ok"]:
                        self.registered_type_defs.add(r["ok"]["name"])

    def _finalized_keys(self):
        return {(e["identifier"], e["version"]) for e in self.finalized}

    def _latest_map(self):
        latest = {}
        for e in self.finalized:
            ident = e["identifier"]
            if ident not in latest or e["version"] > latest[ident]["version"]:
                latest[ident] = e
        return latest

    def _find_design(self, name):
        return next((d for d in self.designs if d["name"] == name), None)

    def _all_open_draft_owners(self):
        owners = {}
        for d in self.designs:
            if d["status"] == "进行中":
                for t in d["types"]:
                    owners[t["identifier"]] = d["name"]
        return owners

    def _load_state(self, state):
        if state is None:
            return
        if not isinstance(state, dict) or not set(state.keys()) <= {"finalized", "designs"}:
            raise CaseStateError(f"state 结构不合法：{state}")
        raw_fin = state.get("finalized", [])
        if not isinstance(raw_fin, list):
            raise CaseStateError("state.finalized 必须是数组")
        next_ver_by_type = {}
        fin_keys = set()
        validated_fin = []
        for raw in raw_fin:
            try:
                ve = DB.validate_finalized_entry(raw, require_upgrade_reason=False)
            except M.Bad as b:
                raise CaseStateError(f"state.finalized 条目格式不合法：{b.code}")
            ident, ver = ve["identifier"], ve["version"]
            exp_ver = next_ver_by_type.get(ident, 1)
            if ver != exp_ver:
                raise CaseStateError(f"state.finalized 版本号须从 1 连续递增：{ident}@{ver}（期望 @{exp_ver}）")
            e = DB.canon_finalized_entry(ve)
            pure = {k: v for k, v in e.items() if k not in DB.FINALIZED_META_KEYS}
            try:
                DB.check_entry_refs(pure, self.builtin_names, fin_keys, allow_unversioned_static=False)
                DB.check_entry_storage_constraints(pure)
            except M.Bad as b:
                raise CaseStateError(f"state.finalized 条目引用或约束不合法：{ident}@{ver} ({b.code})")
            if e["upgrade_reason"] == "级联":
                seen_cause_types = set()
                for c in e["causes"]:
                    cname, cver = c.split("@")[0], int(c.split("@")[1])
                    if (cname, cver) not in fin_keys:
                        raise CaseStateError(f"state.finalized 的 causes 版本须排在前面：{c}")
                    if cname in seen_cause_types:
                        raise CaseStateError(f"state.finalized 的 causes 下层类型重复：{c}")
                    seen_cause_types.add(cname)
            self._register_entry_type_defs(pure)
            fin_keys.add((ident, ver))
            next_ver_by_type[ident] = ver + 1
            validated_fin.append(e)
        by_type = next_ver_by_type
        self.finalized = validated_fin
        latest_fin = self._latest_map()
        fin_deps = {
            ident: {name for name, _ in _static_deps_of_entry(entry) if name in latest_fin}
            for ident, entry in latest_fin.items()
        }
        try:
            _topo_sort(latest_fin.keys(), fin_deps)
        except RuntimeError:
            raise CaseStateError("state.finalized 已定稿类型之间存在循环依赖")

        raw_designs = state.get("designs", [])
        if not isinstance(raw_designs, list):
            raise CaseStateError("state.designs 必须是数组")
        seen_design_names = set()
        seen_draft_types = set()
        for rd in raw_designs:
            if not isinstance(rd, dict) or "name" not in rd:
                raise CaseStateError(f"state.designs 元素不合法：{rd}")
            allowed = {"name", "description", "status", "types", "cascade_causes"}
            if not set(rd.keys()) <= allowed:
                raise CaseStateError(f"state.designs 含未知键：{set(rd.keys()) - allowed}")
            try:
                M.text_ok(rd["name"])
                if "description" in rd:
                    M.text_ok(rd["description"])
                DB.check_design_storage_constraints(rd["name"], rd.get("description"))
            except M.Bad as b:
                raise CaseStateError(f"state.designs 名称或说明不合法：{rd['name']} ({b.code})")
            if rd["name"] in seen_design_names:
                raise CaseStateError(f"state.designs 设计重名：{rd['name']}")
            seen_design_names.add(rd["name"])
            status = rd.get("status", "进行中")
            if status not in DESIGN_STATUSES:
                raise CaseStateError(f"state.designs 状态非法：{status}")
            if status != "进行中" and ("types" in rd or "cascade_causes" in rd):
                raise CaseStateError(f"已定稿或已放弃的设计不能含草稿：{rd['name']}")
            types_list = []
            for t in rd.get("types", []):
                try:
                    M.check_type_entry(t, False)
                    DB.check_entry_refs(t, self.builtin_names, fin_keys)
                    DB.check_entry_storage_constraints(t)
                except M.Bad as b:
                    raise CaseStateError(f"state.designs 草稿不合法：{rd['name']} ({b.code})")
                if t["identifier"] in seen_draft_types:
                    raise CaseStateError(f"state.designs 同一类型存在两份草稿：{t['identifier']}")
                seen_draft_types.add(t["identifier"])
                canon_t = convert.canon_type(copy.deepcopy(t))
                types_list.append(canon_t)
                self._register_entry_type_defs(canon_t)
            draft_ids_in_d = {t["identifier"] for t in types_list}
            cc_out = OrderedDict()
            if "cascade_causes" in rd:
                if not rd["name"].startswith(RESERVED_PREFIX):
                    raise CaseStateError(f"非级联设计不能带 cascade_causes：{rd['name']}")
                cc = rd["cascade_causes"]
                if not isinstance(cc, dict) or not cc:
                    raise CaseStateError(f"cascade_causes 必须是非空对象：{rd['name']}")
                for k, v in cc.items():
                    if k not in draft_ids_in_d:
                        raise CaseStateError(f"cascade_causes 的键不是该设计的草稿：{k}")
                    if k not in by_type:
                        raise CaseStateError(f"cascade_causes 的草稿类型在库中没有已定稿版本：{k}")
                    if not isinstance(v, list) or not v:
                        raise CaseStateError(f"cascade_causes[{k}] 必须是非空数组")
                    seen_ct = set()
                    norm_c = []
                    for c in v:
                        r = L.type_ref(c) if isinstance(c, str) else {"error": 1}
                        if "error" in r or r["ok"]["kind"] != "static" or "version" not in r["ok"]:
                            raise CaseStateError(f"cascade_causes[{k}] 原因写法非法：{c}")
                        cname, cver = r["ok"]["name"], r["ok"]["version"]
                        if (cname, cver) not in fin_keys:
                            raise CaseStateError(f"cascade_causes[{k}] 指向不存在的版本：{c}")
                        if cname in seen_ct:
                            raise CaseStateError(f"cascade_causes[{k}] 原因类型重复：{c}")
                        seen_ct.add(cname)
                        norm_c.append(c)
                    cc_out[k] = sorted(norm_c, key=lambda s: s.split("@")[0])
            self.designs.append({
                "name": rd["name"],
                "description": rd.get("description"),
                "status": status,
                "types": types_list,
                "cascade_causes": cc_out,
            })

    def export_state(self):
        """导出当前类型库的规范状态快照，供测试运行器精确比对。"""
        designs_out = []
        for d in self.designs:
            item = OrderedDict()
            item["name"] = d["name"]
            if d.get("description") is not None:
                item["description"] = d["description"]
            item["status"] = d["status"]
            if d["status"] == "进行中" and d["types"]:
                item["types"] = [convert.canon_type(copy.deepcopy(t)) for t in d["types"]]
            if d["status"] == "进行中" and d["cascade_causes"]:
                item["cascade_causes"] = OrderedDict(
                    (k, list(v)) for k, v in d["cascade_causes"].items()
                )
            designs_out.append(item)
        return {
            "finalized": [DB.canon_finalized_entry(copy.deepcopy(e)) for e in self.finalized],
            "designs": designs_out,
        }

    # ---------- 9 种操作 ----------

    def create_design(self, inp):
        body = {k: v for k, v in inp.items() if k != "state"}
        M.obj(body, ["name"], ["description"])
        M.text_ok(body["name"])
        if "description" in body:
            M.text_ok(body["description"])
        name = body["name"]
        if name.startswith(RESERVED_PREFIX):
            return {"error": "DESIGN_NAME_RESERVED"}
        if self._find_design(name) is not None:
            return {"error": "DESIGN_NAME_EXISTS"}
        DB.check_design_storage_constraints(name, body.get("description"))
        d = {
            "name": name,
            "description": body.get("description"),
            "status": "进行中",
            "types": [],
            "cascade_causes": OrderedDict(),
        }
        self.designs.append(d)
        out = OrderedDict([("name", name)])
        if "description" in body:
            out["description"] = body["description"]
        out["status"] = "进行中"
        return {"ok": {"design": out}}

    def abandon_design(self, inp):
        dname = inp.get("design")
        d = self._find_design(dname) if isinstance(dname, str) else None
        if d is None:
            return {"error": "DESIGN_NOT_FOUND"}
        if d["status"] != "进行中":
            return {"error": "DESIGN_NOT_OPEN"}
        deleted = sorted(t["identifier"] for t in d["types"])
        d["status"] = "已放弃"
        d["types"] = []
        d["cascade_causes"] = OrderedDict()
        return {"ok": {"design": dname, "status": "已放弃", "deleted_drafts": deleted}}

    def create_draft(self, inp):
        body = {k: v for k, v in inp.items() if k != "state"}
        M.obj(body, ["design"], [], ["identifier", "entry"], containers={"entry": dict})
        M.need(("identifier" in body) != ("entry" in body), "FORMAT_STRUCTURE_INVALID")
        M.need(isinstance(body["design"], str), "FORMAT_VALUE_INVALID")
        d = self._find_design(body["design"])
        if "identifier" in body:
            ident = body["identifier"]
            if not isinstance(ident, str):
                return {"error": "TYPE_INVALID"}
            r = L.type_ref(ident)
            if "error" in r or r["ok"]["kind"] == "dynamic" or "version" in r["ok"]:
                return {"error": "TYPE_INVALID"}
            if r["ok"]["kind"] == "builtin":
                return {"error": "TYPE_BUILTIN"}
            if d is None:
                return {"error": "DESIGN_NOT_FOUND"}
            if d["status"] != "进行中":
                return {"error": "DESIGN_NOT_OPEN"}
            if ident in self._all_open_draft_owners():
                return {"error": "DRAFT_ALREADY_EXISTS"}
            latest = self._latest_map()
            if ident not in latest:
                return {"error": "TYPE_NOT_FOUND"}
            base_pure = {k: v for k, v in latest[ident].items() if k not in DB.FINALIZED_META_KEYS}
            canon = convert.canon_type(copy.deepcopy(base_pure))
            d["types"].append(canon)
            self._register_entry_type_defs(canon)
            return {"ok": {"design": d["name"], "entry": copy.deepcopy(canon)}}
        entry = body["entry"]
        _check_draft_entry_format(entry)
        ident = entry["identifier"]
        if d is None:
            return {"error": "DESIGN_NOT_FOUND"}
        if d["status"] != "进行中":
            return {"error": "DESIGN_NOT_OPEN"}
        if ident in self._all_open_draft_owners():
            return {"error": "DRAFT_ALREADY_EXISTS"}
        # 以“有没有已定稿版本”区分已有类型和新类型；只有 type_def 而无定稿版本时直接复用（B-R3）
        if ident in self._latest_map():
            return {"error": "TYPE_ALREADY_EXISTS"}
        DB.check_entry_refs(entry, self.builtin_names, self._finalized_keys())
        DB.check_entry_storage_constraints(entry)
        canon = convert.canon_type(copy.deepcopy(entry))
        d["types"].append(canon)
        self._register_entry_type_defs(canon)
        return {"ok": {"design": d["name"], "entry": copy.deepcopy(canon)}}

    def save_draft(self, inp):
        body = {k: v for k, v in inp.items() if k != "state"}
        M.obj(body, ["design", "entry"], [], containers={"entry": dict})
        M.need(isinstance(body["design"], str), "FORMAT_VALUE_INVALID")
        entry = body["entry"]
        _check_draft_entry_format(entry)
        d = self._find_design(body["design"])
        if d is None:
            return {"error": "DESIGN_NOT_FOUND"}
        if d["status"] != "进行中":
            return {"error": "DESIGN_NOT_OPEN"}
        ident = entry["identifier"]
        idx = next((i for i, t in enumerate(d["types"]) if t["identifier"] == ident), None)
        if idx is None:
            return {"error": "DRAFT_NOT_FOUND"}
        DB.check_entry_refs(entry, self.builtin_names, self._finalized_keys())
        DB.check_entry_storage_constraints(entry)
        canon = convert.canon_type(copy.deepcopy(entry))
        d["types"][idx] = canon
        self._register_entry_type_defs(canon)
        return {"ok": {"design": d["name"], "entry": copy.deepcopy(canon)}}

    def delete_draft(self, inp):
        dname = inp.get("design")
        ident = inp.get("identifier")
        if not isinstance(ident, str):
            return {"error": "TYPE_INVALID"}
        r = L.type_ref(ident)
        if "error" in r or r["ok"]["kind"] == "dynamic" or "version" in r["ok"]:
            return {"error": "TYPE_INVALID"}
        if r["ok"]["kind"] == "builtin":
            return {"error": "TYPE_BUILTIN"}
        d = self._find_design(dname) if isinstance(dname, str) else None
        if d is None:
            return {"error": "DESIGN_NOT_FOUND"}
        if d["status"] != "进行中":
            return {"error": "DESIGN_NOT_OPEN"}
        idx = next((i for i, t in enumerate(d["types"]) if t["identifier"] == ident), None)
        if idx is None:
            return {"error": "DRAFT_NOT_FOUND"}
        d["types"].pop(idx)
        d["cascade_causes"].pop(ident, None)
        return {"ok": {"design": d["name"], "deleted": ident}}

    def finalize(self, inp):
        dname = inp.get("design")
        d = self._find_design(dname) if isinstance(dname, str) else None
        if d is None:
            return {"error": "DESIGN_NOT_FOUND"}
        if d["status"] != "进行中":
            return {"error": "DESIGN_NOT_OPEN"}
        if not d["types"]:
            return {"error": "DESIGN_EMPTY"}

        # 1. 对本设计内的全部草稿跑静态检查（含 V3、V6）
        pkg = {
            "format": "baton-types/2",
            "language_version": "9.15",
            "package": "设计",
            "design": {"name": d["name"]},
            "types": copy.deepcopy(d["types"]),
        }
        chk = C.check({"package": pkg, "finalized": copy.deepcopy(self.finalized)})
        assert "ok" in chk, chk
        if chk["ok"]["errors"]:
            return {"ok": {"finalized": False, "errors": chk["ok"]["errors"]}}

        # 2. 按自下而上依赖顺序全部定稿，锁定本设计内不带版本的引用（V2）
        # 在工作副本上推进：一旦锁定后条目或级联产物违反列宽等库表约束（STORAGE_CONFLICT），原库状态保持不变
        work = copy.deepcopy(self)
        wd = work._find_design(d["name"])
        latest_before = work._latest_map()
        draft_by_id = {t["identifier"]: t for t in wd["types"]}
        dep_map = {
            ident: {name for name, ver in _static_deps_of_entry(t) if ver is None and name in draft_by_id}
            for ident, t in draft_by_id.items()
        }
        order = _topo_sort(draft_by_id.keys(), dep_map)
        next_ver_map = {
            ident: (latest_before[ident]["version"] + 1 if ident in latest_before else 1)
            for ident in order
        }
        new_versions_out = []
        for ident in order:
            locked = _rewrite_entry_versions(draft_by_id[ident], next_ver_map)
            DB.check_entry_storage_constraints(locked)
            entry = dict(locked)
            entry["version"] = next_ver_map[ident]
            if ident in wd["cascade_causes"]:
                entry["upgrade_reason"] = "级联"
                entry["causes"] = list(wd["cascade_causes"][ident])
                if latest_before[ident].get("deprecated"):
                    entry["deprecated"] = True
            else:
                entry["upgrade_reason"] = "自身修改"
            canon_ver = DB.canon_finalized_entry(entry)
            work.finalized.append(canon_ver)
            new_versions_out.append(copy.deepcopy(canon_ver))

        saved_design_name = wd["name"]
        wd["status"] = "已定稿"
        wd["types"] = []
        wd["cascade_causes"] = OrderedDict()

        # 3. 级联升级（V4、V5、V7）
        cascade_out, cascade_design_name = work._run_cascade(set(order), saved_design_name)
        self.finalized = work.finalized
        self.designs = work.designs
        self.registered_type_defs = work.registered_type_defs
        res = OrderedDict()
        res["finalized"] = True
        res["versions"] = new_versions_out
        res["cascade"] = cascade_out
        if cascade_design_name is not None:
            res["cascade_design"] = cascade_design_name
        return {"ok": res}

    def _run_cascade(self, newly_finalized_ids, trigger_design_name):
        latest = self._latest_map()
        # 每个已定稿类型按它最新定稿版本中 V2 记下的下层类型（不按版本号回追历史版本）确定直接依赖
        direct_deps = {
            ident: {name for name, _ in _static_deps_of_entry(entry)}
            for ident, entry in latest.items()
        }

        # 范围：直接或间接用到本次新定稿类型的已定稿类型（包括本设计刚定稿的类型）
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

        scope = {ident for ident in latest if uses_new(ident)}
        if not scope:
            return [], None

        order = _topo_sort(scope, direct_deps)
        open_draft_owners = self._all_open_draft_owners()
        outcomes = {}
        cascade_results = []
        cascade_drafts = []
        cascade_causes = OrderedDict()

        for u in order:
            # 3.1 U 在任何设计里已有草稿 → 已有草稿
            if u in open_draft_owners:
                outcomes[u] = "已有草稿"
                cascade_results.append(OrderedDict([("identifier", u), ("result", "已有草稿")]))
                continue
            # 3.2 U 直接用到的下层中，有本次级联结果为“已有草稿”“检查不通过”“等待”的 → 等待
            if any(outcomes.get(dep) in ("已有草稿", "检查不通过", "等待") for dep in direct_deps.get(u, ())):
                outcomes[u] = "等待"
                cascade_results.append(OrderedDict([("identifier", u), ("result", "等待")]))
                continue
            # 3.3 本设计刚定稿的类型，若最新定稿版本中没有低于最新的版本号，不处理、不列入结果
            if u in newly_finalized_ids:
                has_outdated = any(
                    dep_ver is not None and dep_name in latest and dep_ver < latest[dep_name]["version"]
                    for dep_name, dep_ver in _static_deps_of_entry(latest[u])
                )
                if not has_outdated:
                    continue
            # 3.4 以 U 最新定稿版本为底稿，替换所有低于下层最新定稿版本的版本号（此时原因必须非空）
            base = latest[u]
            base_pure = {k: v for k, v in base.items() if k not in DB.FINALIZED_META_KEYS}
            replace_map = {}
            causes_set = set()
            for dep_name, dep_ver in _static_deps_of_entry(base_pure):
                if dep_ver is not None and dep_name in latest and dep_ver < latest[dep_name]["version"]:
                    newest_v = latest[dep_name]["version"]
                    replace_map[f"{dep_name}@{dep_ver}"] = newest_v
                    causes_set.add(f"{dep_name}@{newest_v}")
            causes_list = sorted(causes_set, key=lambda s: s.split("@")[0])
            assert causes_list, f"级联 3.4 出新版本时升级原因必须非空：{u}"
            cand = _rewrite_entry_versions(base_pure, replace_map)
            chk_pkg = {
                "format": "baton-types/2",
                "language_version": "9.15",
                "package": "设计",
                "design": {"name": "级联检查"},
                "types": [copy.deepcopy(cand)],
            }
            chk = C.check({"package": chk_pkg, "finalized": copy.deepcopy(self.finalized)})
            assert "ok" in chk, chk
            errs = chk["ok"]["errors"]
            if not errs:
                DB.check_entry_storage_constraints(cand)
                new_v = base["version"] + 1
                fin_entry = dict(cand)
                fin_entry["version"] = new_v
                fin_entry["upgrade_reason"] = "级联"
                fin_entry["causes"] = causes_list
                if base.get("deprecated"):
                    fin_entry["deprecated"] = True
                canon_ver = DB.canon_finalized_entry(fin_entry)
                self.finalized.append(canon_ver)
                latest[u] = canon_ver
                outcomes[u] = "已升级"
                item = OrderedDict()
                item["identifier"] = u
                item["result"] = "已升级"
                item["version"] = new_v
                item["upgrade_reason"] = "级联"
                item["causes"] = causes_list
                if base.get("deprecated"):
                    item["deprecated"] = True
                item["entry"] = copy.deepcopy(cand)
                cascade_results.append(item)
            else:
                outcomes[u] = "检查不通过"
                cascade_drafts.append(copy.deepcopy(cand))
                cascade_causes[u] = causes_list
                item = OrderedDict()
                item["identifier"] = u
                item["result"] = "检查不通过"
                item["causes"] = causes_list
                item["errors"] = errs
                item["entry"] = copy.deepcopy(cand)
                cascade_results.append(item)

        cascade_design_name = None
        if cascade_drafts:
            cascade_design_name = f"{RESERVED_PREFIX}{trigger_design_name}"
            DB.check_design_storage_constraints(cascade_design_name)
            for cd in cascade_drafts:
                DB.check_entry_storage_constraints(cd)
            self.designs.append({
                "name": cascade_design_name,
                "description": None,
                "status": "进行中",
                "types": cascade_drafts,
                "cascade_causes": cascade_causes,
            })
        return cascade_results, cascade_design_name

    def preview(self, inp):
        clone = copy.deepcopy(self)
        return clone.finalize(inp)

    def deprecate(self, inp):
        name_text = inp.get("name")
        if not isinstance(name_text, str):
            return {"error": "TYPE_INVALID"}
        r = L.type_ref(name_text)
        if "error" in r or r["ok"]["kind"] == "dynamic":
            return {"error": "TYPE_INVALID"}
        t = r["ok"]
        if t["kind"] == "builtin":
            return {"error": "TYPE_BUILTIN"}
        if "version" not in t:
            return {"error": "NOT_FINALIZED"}
        idx = next((i for i, e in enumerate(self.finalized)
                    if e["identifier"] == t["name"] and e["version"] == t["version"]), None)
        if idx is None:
            return {"error": "VERSION_NOT_FOUND"}
        updated = dict(self.finalized[idx])
        updated["deprecated"] = True
        self.finalized[idx] = DB.canon_finalized_entry(updated)
        return {"ok": {"name": name_text, "deprecated": True}}

    def delete_version(self, inp):
        name_text = inp.get("name")
        if not isinstance(name_text, str):
            return {"error": "TYPE_INVALID"}
        r = L.type_ref(name_text)
        if "error" in r or r["ok"]["kind"] == "dynamic":
            return {"error": "TYPE_INVALID"}
        t = r["ok"]
        if t["kind"] == "builtin":
            return {"error": "TYPE_BUILTIN"}
        if "version" not in t:
            return {"error": "NOT_FINALIZED"}
        exists = any(e["identifier"] == t["name"] and e["version"] == t["version"] for e in self.finalized)
        if not exists:
            return {"error": "VERSION_NOT_FOUND"}
        return {"error": "VERSION_CANNOT_DELETE"}

    # ---------- 导入导出操作（2.7） ----------

    def export_design(self, inp):
        if not set(inp.keys()) <= {"state", "design"}:
            raise CaseStateError(f"library.export 含未知键：{set(inp.keys()) - {'state', 'design'}}")
        dname = inp.get("design")
        d = self._find_design(dname) if isinstance(dname, str) else None
        if d is None:
            return {"error": "DESIGN_NOT_FOUND"}
        if d["status"] != "进行中":
            return {"error": "DESIGN_NOT_OPEN"}
        if not d["types"]:
            return {"error": "DESIGN_EMPTY"}

        design_obj = OrderedDict([("name", d["name"])])
        if d.get("description") is not None:
            design_obj["description"] = d["description"]
        cur_lang_ver = f"{M.CURRENT_VERSION[0]}.{M.CURRENT_VERSION[1]}"
        pkg = OrderedDict([
            ("format", "baton-types/2"),
            ("language_version", cur_lang_ver),
            ("package", "设计"),
            ("design", design_obj),
            ("types", [convert.canon_type(copy.deepcopy(t)) for t in d["types"]]),
        ])

        draft_ids = {t["identifier"] for t in d["types"]}
        latest = self._latest_map()
        ext_names = set()
        for t in d["types"]:
            for dep_name, _ in _static_deps_of_entry(t):
                if dep_name not in draft_ids and dep_name in latest:
                    ext_names.add(dep_name)

        refs_out = []
        for ident in sorted(ext_names):
            fin = latest[ident]
            pure = convert.canon_type(
                {k: copy.deepcopy(v) for k, v in fin.items() if k not in DB.FINALIZED_META_KEYS}
            )
            ref_item = OrderedDict([("identifier", pure["identifier"]), ("version", fin["version"])])
            for k, v in pure.items():
                if k != "identifier":
                    ref_item[k] = v
            refs_out.append(ref_item)

        return {"ok": OrderedDict([("package", pkg), ("references", refs_out)])}

    def _apply_and_check_import(self, pkg):
        """在当前（工作副本）库状态上套用设计包并运行定稿级静态检查。"""
        dname = pkg["design"]["name"]
        new_desc = pkg["design"].get("description")
        existing_d = self._find_design(dname)

        # 第 3 步：设计状态与跨设计草稿唯一性（V1）
        if existing_d is None:
            if dname.startswith(RESERVED_PREFIX):
                raise M.Bad("DESIGN_NAME_RESERVED")
        else:
            if existing_d["status"] != "进行中":
                raise M.Bad("DESIGN_NOT_OPEN")

        open_owners = self._all_open_draft_owners()
        for t in pkg["types"]:
            owner = open_owners.get(t["identifier"])
            if owner is not None and owner != dname:
                raise M.Bad("DRAFT_ALREADY_EXISTS")

        # 第 4a 步：整份包的外键引用预检（REFERENCE_UNRESOLVED）
        fin_keys = self._finalized_keys()
        for t in pkg["types"]:
            DB.check_entry_refs(t, self.builtin_names, fin_keys, allow_unversioned_static=True)

        # 第 4b 步：库表约束与列宽检查（STORAGE_CONFLICT），并原子套用
        DB.check_design_storage_constraints(dname, new_desc)
        for t in pkg["types"]:
            DB.check_entry_storage_constraints(t)

        latest_fin = self._latest_map()
        incoming_canon = [convert.canon_type(copy.deepcopy(t)) for t in pkg["types"]]
        incoming_by_id = OrderedDict((t["identifier"], t) for t in incoming_canon)

        if existing_d is None:
            design_action = "新建"
            old_desc = None
            work_d = {
                "name": dname,
                "description": new_desc,
                "status": "进行中",
                "types": [],
                "cascade_causes": OrderedDict(),
            }
            self.designs.append(work_d)
            old_types = []
        else:
            design_action = "替换"
            old_desc = existing_d.get("description")
            work_d = existing_d
            old_types = list(work_d["types"])
            work_d["description"] = new_desc

        if old_desc == new_desc:
            desc_action = "不变"
        elif old_desc is None and new_desc is not None:
            desc_action = "新增"
        elif old_desc is not None and new_desc is None:
            desc_action = "清除"
        else:
            desc_action = "更新"

        old_by_id = OrderedDict((t["identifier"], t) for t in old_types)
        retained_items = []
        deleted_items = []
        kept_types = []

        for old_t in old_types:
            ident = old_t["identifier"]
            if ident not in incoming_by_id:
                work_d["cascade_causes"].pop(ident, None)
                deleted_items.append(OrderedDict([("identifier", ident), ("action", "删除")]))
            else:
                new_t = incoming_by_id[ident]
                old_text = json.dumps(convert.canon_type(copy.deepcopy(old_t)), ensure_ascii=False, indent=2)
                new_text = json.dumps(new_t, ensure_ascii=False, indent=2)
                if old_text == new_text:
                    kept_types.append(copy.deepcopy(old_t))
                    retained_items.append(OrderedDict([("identifier", ident), ("action", "不变")]))
                else:
                    kept_types.append(copy.deepcopy(new_t))
                    self._register_entry_type_defs(new_t)
                    retained_items.append(OrderedDict([("identifier", ident), ("action", "修改")]))

        added_items = []
        for new_t in incoming_canon:
            ident = new_t["identifier"]
            if ident not in old_by_id:
                kept_types.append(copy.deepcopy(new_t))
                self._register_entry_type_defs(new_t)
                if ident in latest_fin:
                    added_items.append(OrderedDict([
                        ("identifier", ident),
                        ("action", "基于已定稿"),
                        ("base_version", latest_fin[ident]["version"]),
                    ]))
                else:
                    added_items.append(OrderedDict([("identifier", ident), ("action", "新增")]))

        work_d["types"] = kept_types

        # 第 5 步：对套用后的设计跑与定稿完全相同的静态检查（S 组、V3、V6）
        chk_design = OrderedDict([("name", work_d["name"])])
        if work_d.get("description") is not None:
            chk_design["description"] = work_d["description"]
        chk_pkg = {
            "format": "baton-types/2",
            "language_version": f"{M.CURRENT_VERSION[0]}.{M.CURRENT_VERSION[1]}",
            "package": "设计",
            "design": chk_design,
            "types": copy.deepcopy(work_d["types"]),
        }
        chk = C.check({"package": chk_pkg, "finalized": copy.deepcopy(self.finalized)})
        assert "ok" in chk, chk
        if chk["ok"]["errors"]:
            return OrderedDict([
                ("valid", False),
                ("errors", chk["ok"]["errors"]),
            ])

        res = OrderedDict()
        res["valid"] = True
        res["design"] = dname
        res["design_action"] = design_action
        if new_desc is not None:
            res["description"] = new_desc
        res["description_action"] = desc_action
        res["types"] = retained_items + added_items + deleted_items
        return res

    def import_preview(self, inp):
        pkg, _ = _parse_import_input(inp, require_preview=False)
        work = copy.deepcopy(self)
        return {"ok": work._apply_and_check_import(pkg)}

    def import_confirm(self, inp):
        pkg, expected_preview = _parse_import_input(inp, require_preview=True)
        work = copy.deepcopy(self)
        actual = work._apply_and_check_import(pkg)
        if actual.get("valid") is not True or not _json_strict_equal(actual, expected_preview):
            return {"error": "IMPORT_PREVIEW_STALE"}
        self.finalized = work.finalized
        self.designs = work.designs
        self.registered_type_defs = work.registered_type_defs
        return {"ok": actual}


METHODS = {
    "library.create_design": "create_design",
    "library.abandon_design": "abandon_design",
    "library.create_draft": "create_draft",
    "library.save_draft": "save_draft",
    "library.delete_draft": "delete_draft",
    "library.finalize": "finalize",
    "library.preview": "preview",
    "library.deprecate": "deprecate",
    "library.delete_version": "delete_version",
    "library.export": "export_design",
    "library.import_preview": "import_preview",
    "library.import": "import_confirm",
}


def execute_with_state(capability, inp):
    """返回 (结果, 执行前状态快照, 执行后状态快照)；前置 state 不合规时抛出 CaseStateError。"""
    if not isinstance(inp, dict):
        raise CaseStateError("输入必须是对象")
    lib = Library(inp.get("state"))
    before = copy.deepcopy(lib.export_state())
    try:
        res = getattr(lib, METHODS[capability])(inp)
    except M.Bad as b:
        res = {"error": b.code}
    after = lib.export_state()
    return res, before, after


def _canon_design_snapshot(d):
    item = OrderedDict()
    item["name"] = d["name"]
    if d.get("description") is not None:
        item["description"] = d["description"]
    item["status"] = d["status"]
    if d["status"] == "进行中" and d.get("types"):
        item["types"] = [convert.canon_type(copy.deepcopy(t)) for t in d["types"]]
    if d["status"] == "进行中" and d.get("cascade_causes"):
        item["cascade_causes"] = OrderedDict((k, list(v)) for k, v in d["cascade_causes"].items())
    return item


def verify_post_state(capability, inp, res, before, after):
    """由执行前状态和返回结果机械构造完整的期望后状态，直接与执行后状态整体比较（README 三、6）。"""
    if capability in ("library.preview", "library.export", "library.import_preview") or "error" in res:
        return None if before == after else "只读、预演或报错后类型库状态发生了变化"
    ok = res["ok"]
    if capability == "library.finalize" and not ok["finalized"]:
        return None if before == after else "定稿未通过时类型库状态发生了变化（违反全有或全无）"

    expected = copy.deepcopy(before)
    exp_fin = expected["finalized"]
    exp_designs = expected["designs"]

    if capability == "library.create_design":
        exp_designs.append(_canon_design_snapshot(ok["design"]))
    elif capability == "library.abandon_design":
        for i, d in enumerate(exp_designs):
            if d["name"] == ok["design"]:
                exp_designs[i] = _canon_design_snapshot({
                    "name": d["name"],
                    "description": d.get("description"),
                    "status": "已放弃",
                })
                break
        else:
            return "放弃的设计在原状态中不存在"
    elif capability == "library.create_draft":
        for i, d in enumerate(exp_designs):
            if d["name"] == ok["design"]:
                types = list(d.get("types", [])) + [convert.canon_type(copy.deepcopy(ok["entry"]))]
                exp_designs[i] = _canon_design_snapshot({
                    "name": d["name"],
                    "description": d.get("description"),
                    "status": d["status"],
                    "types": types,
                    "cascade_causes": d.get("cascade_causes"),
                })
                break
        else:
            return "新建草稿的目标设计不存在"
    elif capability == "library.save_draft":
        for i, d in enumerate(exp_designs):
            if d["name"] == ok["design"]:
                types = [
                    convert.canon_type(copy.deepcopy(ok["entry"]))
                    if x["identifier"] == ok["entry"]["identifier"] else x
                    for x in d.get("types", [])
                ]
                exp_designs[i] = _canon_design_snapshot({
                    "name": d["name"],
                    "description": d.get("description"),
                    "status": d["status"],
                    "types": types,
                    "cascade_causes": d.get("cascade_causes"),
                })
                break
        else:
            return "保存草稿的目标设计不存在"
    elif capability == "library.delete_draft":
        for i, d in enumerate(exp_designs):
            if d["name"] == ok["design"]:
                types = [x for x in d.get("types", []) if x["identifier"] != ok["deleted"]]
                cc = OrderedDict((k, list(v)) for k, v in d.get("cascade_causes", {}).items() if k != ok["deleted"])
                exp_designs[i] = _canon_design_snapshot({
                    "name": d["name"],
                    "description": d.get("description"),
                    "status": d["status"],
                    "types": types,
                    "cascade_causes": cc,
                })
                break
        else:
            return "删除草稿的目标设计不存在"
    elif capability == "library.deprecate":
        name, ver = ok["name"].split("@")[0], int(ok["name"].split("@")[1])
        for i, e in enumerate(exp_fin):
            if e["identifier"] == name and e["version"] == ver:
                updated = dict(e)
                updated["deprecated"] = True
                exp_fin[i] = DB.canon_finalized_entry(updated)
                break
        else:
            return "标为不再推荐的版本在原状态中不存在"
    elif capability == "library.finalize":
        for i, d in enumerate(exp_designs):
            if d["name"] == inp["design"]:
                exp_designs[i] = _canon_design_snapshot({
                    "name": d["name"],
                    "description": d.get("description"),
                    "status": "已定稿",
                })
                break
        else:
            return "定稿的目标设计在原状态中不存在"
        for v in ok["versions"]:
            exp_fin.append(DB.canon_finalized_entry(copy.deepcopy(v)))
        failed_items = []
        for c in ok["cascade"]:
            if c["result"] == "已升级":
                ver_entry = dict(c["entry"])
                ver_entry["version"] = c["version"]
                ver_entry["upgrade_reason"] = c["upgrade_reason"]
                ver_entry["causes"] = list(c["causes"])
                if c.get("deprecated"):
                    ver_entry["deprecated"] = True
                exp_fin.append(DB.canon_finalized_entry(ver_entry))
            elif c["result"] == "检查不通过":
                failed_items.append(c)
        if failed_items:
            if "cascade_design" not in ok:
                return "存在检查不通过的上层但返回结果缺少 cascade_design"
            exp_designs.append(_canon_design_snapshot({
                "name": ok["cascade_design"],
                "status": "进行中",
                "types": [x["entry"] for x in failed_items],
                "cascade_causes": OrderedDict((x["identifier"], list(x["causes"])) for x in failed_items),
            }))
        elif "cascade_design" in ok:
            return "没有检查不通过的上层但返回结果多出了 cascade_design"
    elif capability == "library.import":
        if ok.get("valid") is not True:
            return "确认导入成功结果中 valid 必须为 true"
        pkg, _ = _parse_import_input(inp, require_preview=True)
        pkg_by_id = {t["identifier"]: convert.canon_type(copy.deepcopy(t)) for t in pkg["types"]}
        non_deleted = [item["identifier"] for item in ok["types"] if item["action"] != "删除"]
        if len(non_deleted) != len(pkg_by_id) or set(non_deleted) != set(pkg_by_id.keys()):
            return "确认导入结果的保留与新增类型集合与输入设计包不一致"
        new_types = [pkg_by_id[ident] for ident in non_deleted]
        new_desc = ok.get("description")
        if new_desc != pkg["design"].get("description"):
            return "确认导入结果的 description 与输入设计包不一致"
        if ok["design_action"] == "新建":
            if any(d["name"] == ok["design"] for d in exp_designs):
                return "design_action 为新建但原状态中已有同名设计"
            exp_designs.append(_canon_design_snapshot({
                "name": ok["design"],
                "description": new_desc,
                "status": "进行中",
                "types": new_types,
            }))
        elif ok["design_action"] == "替换":
            retained_ids = {item["identifier"] for item in ok["types"] if item["action"] in ("不变", "修改")}
            for i, d in enumerate(exp_designs):
                if d["name"] == ok["design"]:
                    cc = OrderedDict(
                        (k, list(v)) for k, v in d.get("cascade_causes", {}).items() if k in retained_ids
                    )
                    exp_designs[i] = _canon_design_snapshot({
                        "name": d["name"],
                        "description": new_desc,
                        "status": "进行中",
                        "types": new_types,
                        "cascade_causes": cc,
                    })
                    break
            else:
                return "design_action 为替换但原状态中没有同名设计"
        else:
            return f"未知的 design_action：{ok.get('design_action')}"
    else:
        return f"后状态核对尚未支持：{capability}"

    exp_cmp = copy.deepcopy(expected)
    after_cmp = copy.deepcopy(after)
    exp_cmp["finalized"].sort(key=lambda e: (e["identifier"], e["version"]))
    after_cmp["finalized"].sort(key=lambda e: (e["identifier"], e["version"]))
    if after_cmp != exp_cmp:
        return "执行后从类型库读出的完整状态与机械构造的期望后状态不一致"
    return None


def run(capability, inp):
    res, _, _ = execute_with_state(capability, inp)
    return res
