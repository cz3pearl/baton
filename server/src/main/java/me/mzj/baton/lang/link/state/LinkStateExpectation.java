package me.mzj.baton.lang.link.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkProblem;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 链接与执行记录操作的后状态及输出固定键序核对器（{@code docs/tests/README.md} 三、7（四）（五））：
 * <ul>
 *   <li>核对 {@code after.library} 与 {@code before.library} 严格一致；</li>
 *   <li>只读能力（{@code link.get_execution}、{@code link.check}）与一切返回 {@code {"error": ...}} 的调用核对 {@code after == before}，
 *       并对 {@code link.check} 成功返回的 {@code ok} 载荷严格核对全部 5 组固定 JSON 键序与数组排序去重不变量；</li>
 *   <li>成功写操作核对返回结果自身不变量（G3 不复用历史标识、{@code root_instance_id == execution_id}、V9 原位作废保留），
 *       并由 {@code before} 与 {@code ok} 机械构造唯一期望后状态，同时做严格值比较与规范键序比较。</li>
 * </ul>
 */
public final class LinkStateExpectation {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int MAX_DIFFS = 5;
    private static final List<String> LINK_CHECK_OK_PASS_KEYS = List.of("linked", "entry_type", "dependencies");
    private static final List<String> LINK_CHECK_DEPENDENCY_KEYS =
            List.of("type", "identifier", "version", "name", "deprecated");
    private static final List<String> LINK_CHECK_OK_FAIL_KEYS = List.of("linked", "outcome", "problems");
    private static final List<String> LINK_PROBLEM_L1_KEYS =
            List.of("rule", "kind", "at", "target", "hand_to", "outcome");
    private static final List<String> LINK_PROBLEM_L2_KEYS =
            List.of("rule", "kind", "at", "conflict_type", "versions", "hand_to", "outcome");

    public record Mismatch(String summary, JsonNode expectedState, JsonNode actualState) {
    }

    private LinkStateExpectation() {
    }

    public static Optional<Mismatch> verify(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        if (before == null || after == null || !before.isObject() || !after.isObject()) {
            return Optional.of(new Mismatch("操作前后状态快照缺失或非对象", before, after));
        }
        if (!equalsValueAndKeyOrder(before.get("library"), after.get("library"))) {
            return compare("链接阶段能力修改了类型库状态", before, after);
        }
        if ("link.get_execution".equals(capability) || response == null || response.has("error")) {
            return compare("只读或报错后运行状态发生了变化", before, after);
        }

        JsonNode ok = response.get("ok");
        if (ok == null || !ok.isObject()) {
            return Optional.of(new Mismatch("成功响应缺少 ok 对象", before, after));
        }
        if ("link.check".equals(capability)) {
            Optional<String> okOrderErr = verifyLinkCheckOkPayloadKeyOrder(ok);
            if (okOrderErr.isPresent()) {
                return Optional.of(new Mismatch(
                        "link.check 返回 ok 结构或固定键序不合规范：" + okOrderErr.get(),
                        before,
                        after
                ));
            }
            return compare("只读或报错后运行状态发生了变化", before, after);
        }

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedAlloc = (ArrayNode) expected.get("allocated_ids");
        ArrayNode expectedExecs = (ArrayNode) expected.get("executions");
        if (expectedAlloc == null || expectedExecs == null) {
            return Optional.of(new Mismatch("before 状态缺少 allocated_ids 或 executions 数组", before, after));
        }

        Set<String> beforeAllocSet = new HashSet<>();
        for (JsonNode item : expectedAlloc) {
            beforeAllocSet.add(item.asText());
        }

        switch (capability) {
            case "link.allocate_id" -> {
                JsonNode idsNode = ok.get("ids");
                if (idsNode == null || !idsNode.isArray() || idsNode.isEmpty()) {
                    return Optional.of(new Mismatch("allocate_id 返回的 ids 必须是非空数组", expected, after));
                }
                Set<String> batchIds = new HashSet<>();
                for (JsonNode idNode : idsNode) {
                    if (!idNode.isTextual()) {
                        return Optional.of(new Mismatch("allocate_id 返回的标识必须是字符串", expected, after));
                    }
                    String id = idNode.textValue();
                    if (!batchIds.add(id)) {
                        return Optional.of(new Mismatch("allocate_id 返回的 ids 存在重复: " + id, expected, after));
                    }
                    if (beforeAllocSet.contains(id)) {
                        return Optional.of(new Mismatch(
                                "allocate_id 复用了已分配标识（违反 G3）: " + id,
                                expected,
                                after
                        ));
                    }
                    expectedAlloc.add(id);
                }
            }
            case "link.create_execution" -> {
                JsonNode ex = ok.get("execution");
                if (ex == null || !ex.isObject()) {
                    return Optional.of(new Mismatch("create_execution 返回缺少 execution 对象", expected, after));
                }
                String eid = textOrNull(ex, "execution_id");
                String rootId = textOrNull(ex, "root_instance_id");
                String stage = textOrNull(ex, "stage");
                String entryType = textOrNull(ex, "entry_type");
                String status = textOrNull(ex, "status");
                if (eid == null || rootId == null || !eid.equals(rootId)) {
                    return Optional.of(new Mismatch(
                            "create_execution 返回的 root_instance_id 与 execution_id 不一致",
                            expected,
                            after
                    ));
                }
                if (beforeAllocSet.contains(eid)) {
                    return Optional.of(new Mismatch(
                            "create_execution 复用了已分配标识（违反 G3）: " + eid,
                            expected,
                            after
                    ));
                }
                if (stage == null
                        || entryType == null
                        || !ExecutionStatus.CREATED.label().equals(status)
                        || ex.has("outcome")
                        || ex.has("superseded_by")
                        || ex.has("plan")) {
                    return Optional.of(new Mismatch(
                            "create_execution 返回的状态或键不合规范",
                            expected,
                            after
                    ));
                }
                ObjectNode canonEx = NF.objectNode();
                canonEx.put("execution_id", eid);
                canonEx.put("root_instance_id", eid);
                canonEx.put("stage", stage);
                canonEx.put("entry_type", entryType);
                canonEx.put("status", ExecutionStatus.CREATED.label());
                expectedAlloc.add(eid);
                expectedExecs.add(canonEx);
            }
            case "link.void_execution" -> {
                JsonNode ex = ok.get("execution");
                if (ex == null || !ex.isObject()) {
                    return Optional.of(new Mismatch("void_execution 返回缺少 execution 对象", expected, after));
                }
                String eid = textOrNull(ex, "execution_id");
                String rootId = textOrNull(ex, "root_instance_id");
                String status = textOrNull(ex, "status");
                String outcome = textOrNull(ex, "outcome");
                if (eid == null || !eid.equals(rootId)) {
                    return Optional.of(new Mismatch(
                            "void_execution 返回的 root_instance_id 与 execution_id 不一致",
                            expected,
                            after
                    ));
                }
                if (!ExecutionStatus.ENDED.label().equals(status)
                        || !ExecutionOutcome.VOIDED.label().equals(outcome)) {
                    return Optional.of(new Mismatch(
                            "void_execution 返回的状态或结局不合规范",
                            expected,
                            after
                    ));
                }

                int targetIdx = -1;
                for (int i = 0; i < expectedExecs.size(); i++) {
                    if (eid.equals(expectedExecs.get(i).path("execution_id").asText())) {
                        targetIdx = i;
                        break;
                    }
                }
                if (targetIdx < 0) {
                    return Optional.of(new Mismatch("void_execution 目标执行在原状态中不存在", expected, after));
                }

                JsonNode oldEx = expectedExecs.get(targetIdx);
                String oldStage = oldEx.path("stage").asText();
                String oldEntryType = oldEx.path("entry_type").asText();
                if (!oldStage.equals(ex.path("stage").asText())
                        || !oldEntryType.equals(ex.path("entry_type").asText())) {
                    return Optional.of(new Mismatch(
                            "void_execution 返回篡改了原执行记录的 stage 或 entry_type",
                            expected,
                            after
                    ));
                }

                ObjectNode merged = NF.objectNode();
                merged.put("execution_id", eid);
                merged.put("root_instance_id", eid);
                merged.put("stage", oldStage);
                merged.put("entry_type", oldEntryType);
                merged.put("status", ExecutionStatus.ENDED.label());
                merged.put("outcome", ExecutionOutcome.VOIDED.label());
                if (ex.has("superseded_by")) {
                    String sb = textOrNull(ex, "superseded_by");
                    if (sb == null) {
                        return Optional.of(new Mismatch("void_execution 返回的 superseded_by 必须是字符串", expected, after));
                    }
                    merged.put("superseded_by", sb);
                }
                if (oldEx.has("plan")) {
                    merged.set("plan", oldEx.get("plan").deepCopy());
                }
                expectedExecs.set(targetIdx, merged);
            }
            default -> {
                return Optional.of(new Mismatch("后状态核对尚未支持: " + capability, expected, after));
            }
        }

        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<String> verifyLinkCheckOkPayloadKeyOrder(JsonNode ok) {
        JsonNode linkedNode = ok.get("linked");
        if (linkedNode == null || !linkedNode.isBoolean()) {
            return Optional.of("ok.linked 必须是布尔值");
        }
        List<String> topKeys = actualFieldNames(ok);
        if (linkedNode.booleanValue()) {
            if (!LINK_CHECK_OK_PASS_KEYS.equals(topKeys)) {
                return Optional.of("通过态顶层 ok 固定键序须为 " + LINK_CHECK_OK_PASS_KEYS + "，实际为 " + topKeys);
            }
            String entryType = textOrNull(ok, "entry_type");
            if (!isVersionedStaticTypeText(entryType)) {
                return Optional.of("通过态 ok.entry_type 必须是带版本静态类型名: " + entryType);
            }
            JsonNode deps = ok.get("dependencies");
            if (deps == null || !deps.isArray() || deps.isEmpty()) {
                return Optional.of("通过态 ok.dependencies 必须是非空数组");
            }
            String prevIdent = null;
            for (int i = 0; i < deps.size(); i++) {
                JsonNode d = deps.get(i);
                if (d == null || !d.isObject()) {
                    return Optional.of("dependencies[" + i + "] 必须是对象");
                }
                List<String> depKeys = actualFieldNames(d);
                if (!LINK_CHECK_DEPENDENCY_KEYS.equals(depKeys)) {
                    return Optional.of("dependencies[" + i + "] 固定键序须为 "
                            + LINK_CHECK_DEPENDENCY_KEYS + "，实际为 " + depKeys);
                }
                String ident = textOrNull(d, "identifier");
                if (!isUnversionedStaticTypeText(ident)) {
                    return Optional.of("dependencies[" + i + "].identifier 必须是不带版本的静态类型名: " + ident);
                }
                JsonNode verNode = d.get("version");
                if (verNode == null || !verNode.isIntegralNumber() || !verNode.canConvertToInt() || verNode.intValue() < 1) {
                    return Optional.of("dependencies[" + i + "].version 必须是正整数");
                }
                int ver = verNode.intValue();
                if (!(ident + "@" + ver).equals(textOrNull(d, "type"))) {
                    return Optional.of("dependencies[" + i + "].type 与 identifier@version 不一致");
                }
                String name = textOrNull(d, "name");
                if (name == null || name.isEmpty() || !d.get("deprecated").isBoolean()) {
                    return Optional.of("dependencies[" + i + "] 的 name 或 deprecated 取值不合法");
                }
                if (prevIdent != null && ident.compareTo(prevIdent) <= 0) {
                    return Optional.of("dependencies 必须按 identifier 严格升序排列且去重");
                }
                prevIdent = ident;
            }
            return Optional.empty();
        }

        if (!LINK_CHECK_OK_FAIL_KEYS.equals(topKeys)) {
            return Optional.of("不通过态顶层 ok 固定键序须为 " + LINK_CHECK_OK_FAIL_KEYS + "，实际为 " + topKeys);
        }
        if (!LinkProblem.OUTCOME_NOT_STARTED.equals(textOrNull(ok, "outcome"))) {
            return Optional.of("不通过态 ok.outcome 必须为 '执行未开始'");
        }
        JsonNode probs = ok.get("problems");
        if (probs == null || !probs.isArray() || probs.isEmpty()) {
            return Optional.of("不通过态 ok.problems 必须是非空数组");
        }

        ProblemSortKey prevSortKey = null;
        for (int i = 0; i < probs.size(); i++) {
            JsonNode p = probs.get(i);
            if (p == null || !p.isObject()) {
                return Optional.of("problems[" + i + "] 必须是对象");
            }
            String rule = textOrNull(p, "rule");
            List<String> pKeys = actualFieldNames(p);
            ProblemSortKey sortKey;
            if (LinkProblem.RULE_L1.equals(rule)) {
                if (!LINK_PROBLEM_L1_KEYS.equals(pKeys)) {
                    return Optional.of("problems[" + i + "] (L1) 固定键序须为 "
                            + LINK_PROBLEM_L1_KEYS + "，实际为 " + pKeys);
                }
                if (!LinkProblem.KIND_UNAVAILABLE.equals(textOrNull(p, "kind"))
                        || !LinkProblem.HAND_TO_DESIGN.equals(textOrNull(p, "hand_to"))
                        || !LinkProblem.OUTCOME_NOT_STARTED.equals(textOrNull(p, "outcome"))) {
                    return Optional.of("problems[" + i + "] (L1) 固定枚举字段取值不对");
                }
                String at = textOrNull(p, "at");
                if (at == null || parseDefPositionOrNull(at) == null) {
                    return Optional.of("problems[" + i + "] (L1) 的 at 不是合法定义位置: " + at);
                }
                String target = textOrNull(p, "target");
                if (target == null || target.isEmpty()) {
                    return Optional.of("problems[" + i + "] (L1) 的 target 不能为空");
                }
                sortKey = new ProblemSortKey(LinkProblem.RULE_L1, at, target);
            } else if (LinkProblem.RULE_L2.equals(rule)) {
                if (!LINK_PROBLEM_L2_KEYS.equals(pKeys)) {
                    return Optional.of("problems[" + i + "] (L2) 固定键序须为 "
                            + LINK_PROBLEM_L2_KEYS + "，实际为 " + pKeys);
                }
                if (!LinkProblem.KIND_CONFLICT.equals(textOrNull(p, "kind"))
                        || !LinkProblem.HAND_TO_DESIGN.equals(textOrNull(p, "hand_to"))
                        || !LinkProblem.OUTCOME_NOT_STARTED.equals(textOrNull(p, "outcome"))) {
                    return Optional.of("problems[" + i + "] (L2) 固定枚举字段取值不对");
                }
                String at = textOrNull(p, "at");
                DefPosition dp = at == null ? null : parseDefPositionOrNull(at);
                if (dp == null || dp.member() != null) {
                    return Optional.of("problems[" + i + "] (L2) 的 at 须为入口类型本身: " + at);
                }
                String conflictType = textOrNull(p, "conflict_type");
                if (!isUnversionedStaticTypeText(conflictType)) {
                    return Optional.of("problems[" + i + "] (L2) 的 conflict_type 须为不带版本的静态类型名: " + conflictType);
                }
                JsonNode vers = p.get("versions");
                if (vers == null || !vers.isArray() || vers.size() < 2) {
                    return Optional.of("problems[" + i + "] (L2) 的 versions 须为至少两项的数组");
                }
                int prevVer = 0;
                for (JsonNode vNode : vers) {
                    if (vNode == null || !vNode.isIntegralNumber() || !vNode.canConvertToInt() || vNode.intValue() < 1) {
                        return Optional.of("problems[" + i + "] (L2) 的 versions 元素必须是正整数");
                    }
                    int v = vNode.intValue();
                    if (v <= prevVer) {
                        return Optional.of("problems[" + i + "] (L2) 的 versions 必须严格升序无重复");
                    }
                    prevVer = v;
                }
                sortKey = new ProblemSortKey(LinkProblem.RULE_L2, at, conflictType);
            } else {
                return Optional.of("problems[" + i + "] 含未知链接问题规则: " + rule);
            }

            if (prevSortKey != null && sortKey.compareTo(prevSortKey) <= 0) {
                return Optional.of("problems 必须按 (rule, at, target/conflict_type) 严格升序排列且去重");
            }
            prevSortKey = sortKey;
        }
        return Optional.empty();
    }

    private static List<String> actualFieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static DefPosition parseDefPositionOrNull(String text) {
        try {
            return DefPosition.parse(text);
        } catch (LexException ex) {
            return null;
        }
    }

    private static boolean isVersionedStaticTypeText(String text) {
        if (text == null) {
            return false;
        }
        try {
            return TypeRef.parse(text) instanceof StaticTypeRef s && s.version() != null;
        } catch (LexException ex) {
            return false;
        }
    }

    private static boolean isUnversionedStaticTypeText(String text) {
        if (text == null) {
            return false;
        }
        try {
            return TypeRef.parse(text) instanceof StaticTypeRef s && s.version() == null;
        } catch (LexException ex) {
            return false;
        }
    }

    private record ProblemSortKey(String rule, String at, String target) implements Comparable<ProblemSortKey> {

        private static final Comparator<ProblemSortKey> COMPARATOR = Comparator
                .comparing(ProblemSortKey::rule)
                .thenComparing(ProblemSortKey::at)
                .thenComparing(ProblemSortKey::target);

        @Override
        public int compareTo(ProblemSortKey other) {
            return COMPARATOR.compare(this, other);
        }
    }

    private static Optional<Mismatch> compare(String summary, JsonNode expected, JsonNode actual) {
        if (!JsonResultComparator.equalsStrict(expected, actual)) {
            List<String> diffs = new ArrayList<>();
            diff("", expected, actual, diffs);
            String detail = diffs.isEmpty() ? "" : "（差异位置：" + String.join("；", diffs) + "）";
            return Optional.of(new Mismatch(summary + detail, expected, actual));
        }
        String expectedText = CanonicalJsonPrinter.printJsonNode(expected);
        String actualText = CanonicalJsonPrinter.printJsonNode(actual);
        if (!expectedText.equals(actualText)) {
            return Optional.of(new Mismatch(summary + "（JSON 对象规范键序不一致）", expected, actual));
        }
        return Optional.empty();
    }

    private static boolean equalsValueAndKeyOrder(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return a == b;
        }
        return JsonResultComparator.equalsStrict(a, b)
                && CanonicalJsonPrinter.printJsonNode(a).equals(CanonicalJsonPrinter.printJsonNode(b));
    }

    private static String textOrNull(JsonNode obj, String key) {
        JsonNode child = obj.get(key);
        return child != null && child.isTextual() ? child.textValue() : null;
    }

    private static void diff(String path, JsonNode expected, JsonNode actual, List<String> out) {
        if (out.size() >= MAX_DIFFS || JsonResultComparator.equalsStrict(expected, actual)) {
            return;
        }
        if (expected != null && actual != null && expected.isObject() && actual.isObject()) {
            TreeSet<String> keys = new TreeSet<>();
            expected.fieldNames().forEachRemaining(keys::add);
            actual.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) {
                String child = path.isEmpty() ? key : path + "." + key;
                if (!expected.has(key)) {
                    add(out, child + "（实际多出）");
                } else if (!actual.has(key)) {
                    add(out, child + "（实际缺少）");
                } else {
                    diff(child, expected.get(key), actual.get(key), out);
                }
            }
        } else if (expected != null && actual != null && expected.isArray() && actual.isArray()) {
            int n = Math.max(expected.size(), actual.size());
            for (int i = 0; i < n; i++) {
                String child = path + "[" + i + "]";
                if (i >= expected.size()) {
                    add(out, child + "（实际多出）");
                } else if (i >= actual.size()) {
                    add(out, child + "（实际缺少）");
                } else {
                    diff(child, expected.get(i), actual.get(i), out);
                }
            }
        } else {
            add(out, path.isEmpty() ? "整体" : path);
        }
    }

    private static void add(List<String> out, String path) {
        if (out.size() < MAX_DIFFS) {
            out.add(path);
        }
    }
}
