package me.mzj.baton.lang.prob.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.state.InstStateExpectation;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemDefaultAction;
import me.mzj.baton.lang.prob.ProblemExprResult;
import me.mzj.baton.lang.prob.ProblemFoundAtKind;
import me.mzj.baton.lang.prob.ProblemHandTo;
import me.mzj.baton.lang.prob.ProblemJudgmentKind;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemOutcome;
import me.mzj.baton.lang.prob.ProblemPhase;
import me.mzj.baton.lang.prob.ProblemPositionKind;
import me.mzj.baton.lang.prob.ProblemVerificationName;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 步骤 4.4 问题表配置、问题记录与字段状态联动操作的后状态及响应精确键序核对器
 * （{@code docs/tests/README.md} 三、8（三）（四）（六））：
 * <ul>
 *   <li>核对 {@code before} 与 {@code after} 顶层固定 6 键顺序
 *       {@code ["library", "allocated_ids", "executions", "material_docs", "instances", "problems"]}，且
 *       {@code library}、{@code allocated_ids}、{@code executions}、{@code material_docs} 四项在全部 5 个有状态
 *       {@code prob.*} 调用前后逐字节守恒；</li>
 *   <li>只读能力 {@code prob.get}、{@code prob.list} 及一切返回 {@code {"error": ...}} 的调用核对响应键序及 {@code after == before}；</li>
 *   <li>3 个写能力（{@code prob.record}、{@code prob.append_step}、{@code prob.resolve}）返回 {@code {"ok": ...}} 时递归核对响应各层对象固定键序，
 *       并与 {@code reference_prob.verify_post_state} 完全同构地由 {@code before} + {@code input} + {@code ok} 机械构造唯一期望后状态，
 *       同时执行严格值比较与 {@link CanonicalJsonPrinter#printJsonNode(JsonNode)} 规范 JSON 键序逐字节比较。</li>
 * </ul>
 */
public final class ProbStateExpectation {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int MAX_DIFFS = 5;

    private static final List<String> TOP_STATE_KEYS = List.of(
            "library",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems"
    );

    private static final List<String> SINGLE_PROBLEM_OK_KEYS = List.of("problem");
    private static final List<String> RESOLVE_OK_KEYS = List.of("problem", "updated_fields");
    private static final List<String> LIST_OK_KEYS = List.of("execution_id", "problems");
    private static final List<String> TABLE_CONFIG_ALL_OK_KEYS = List.of("entries");
    private static final List<String> TABLE_CONFIG_ONE_OK_KEYS = List.of("entry");

    private static final List<String> CONFIG_ENTRY_ORDER = List.of(
            "kind",
            "phase",
            "default_action",
            "default_treatment",
            "hand_to",
            "blocks_field",
            "target_field_status",
            "handler_registered"
    );

    private static final Set<String> CONFIG_ENTRY_REQUIRED = Set.of(
            "kind",
            "phase",
            "default_action",
            "default_treatment",
            "hand_to",
            "blocks_field",
            "handler_registered"
    );

    private static final List<String> PROBLEM_SNAP_ORDER = List.of(
            "problem_id",
            "problem_no",
            "execution_id",
            "kind",
            "position_kind",
            "position",
            "candidate_sources",
            "found_at",
            "judgment",
            "cause_problem_id",
            "steps",
            "hand_to",
            "outcome"
    );

    private static final Set<String> PROBLEM_SNAP_REQUIRED = Set.of(
            "problem_id",
            "problem_no",
            "execution_id",
            "kind",
            "position_kind",
            "position",
            "found_at",
            "judgment",
            "steps"
    );

    private static final List<String> FOUND_AT_CHECK_ORDER = List.of(
            "kind",
            "position",
            "check_text"
    );

    private static final Set<String> FOUND_AT_CHECK_REQUIRED = Set.of(
            "kind",
            "position"
    );

    private static final List<String> FOUND_AT_VERIFY_ORDER = List.of(
            "kind",
            "name"
    );

    private static final Set<String> FOUND_AT_VERIFY_REQUIRED = Set.of(
            "kind",
            "name"
    );

    private static final List<String> JUDGMENT_EXPR_ORDER = List.of(
            "kind",
            "expression",
            "result"
    );

    private static final Set<String> JUDGMENT_EXPR_REQUIRED = Set.of(
            "kind",
            "expression",
            "result"
    );

    private static final List<String> JUDGMENT_AI_ORDER = List.of(
            "kind",
            "conclusion",
            "evidence",
            "reason"
    );

    private static final Set<String> JUDGMENT_AI_REQUIRED = Set.of(
            "kind",
            "conclusion",
            "reason"
    );

    private static final List<String> STEP_ENTRY_KEYS = List.of(
            "step_no",
            "action",
            "result"
    );

    private static final List<String> FIELD_SUMMARY_ORDER = List.of(
            "instance_id",
            "field",
            "position",
            "status",
            "blocked_by_problem",
            "provided_by",
            "provide_when"
    );

    private static final Set<String> FIELD_SUMMARY_REQUIRED = Set.of(
            "instance_id",
            "field",
            "position",
            "status"
    );

    private static final List<String> ER_PAYLOAD_PREFIX_KEYS = List.of(
            "item_seq",
            "item_id",
            "item_position",
            "value_kind",
            "value",
            "child_instance_id",
            "ref_position",
            "ref_target_id",
            "source"
    );

    public record Mismatch(String summary, JsonNode expectedState, JsonNode actualState) {
    }

    private ProbStateExpectation() {
    }

    /**
     * 校验无状态能力 {@code prob.table_config} 响应的精确结构与固定键序。
     */
    public static Optional<String> verifyTableConfigResponse(JsonNode input, JsonNode response) {
        if (response == null || !response.isObject()) {
            return Optional.of("prob.table_config 响应缺失或非对象");
        }
        if (response.has("error")) {
            if (!List.of("error").equals(actualFieldNames(response)) || !response.get("error").isTextual()) {
                return Optional.of("prob.table_config 错误响应顶层结构或键不合规范");
            }
            return Optional.empty();
        }
        if (!List.of("ok").equals(actualFieldNames(response))
                || response.get("ok") == null
                || !response.get("ok").isObject()) {
            return Optional.of("prob.table_config 成功响应顶层键须仅为 [\"ok\"]");
        }
        JsonNode ok = response.get("ok");
        boolean singleKind = input != null && input.isObject() && input.has("kind");
        if (singleKind) {
            if (!TABLE_CONFIG_ONE_OK_KEYS.equals(actualFieldNames(ok))) {
                return Optional.of("prob.table_config 单项查询 ok 键序须为 [\"entry\"]");
            }
            return verifyConfigEntryStructureAndOrder(ok.get("entry"), "prob.table_config ok.entry");
        }
        if (!TABLE_CONFIG_ALL_OK_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of("prob.table_config 全表查询 ok 键序须为 [\"entries\"]");
        }
        JsonNode entries = ok.get("entries");
        if (entries == null || !entries.isArray() || entries.size() != ProblemKind.values().length) {
            return Optional.of("prob.table_config 全表查询 entries 必须包含全部 14 种问题");
        }
        ProblemKind[] expectedOrder = ProblemKind.values();
        for (int i = 0; i < entries.size(); i++) {
            Optional<String> itemErr = verifyConfigEntryStructureAndOrder(
                    entries.get(i),
                    "prob.table_config ok.entries[" + i + "]"
            );
            if (itemErr.isPresent()) {
                return itemErr;
            }
            if (!expectedOrder[i].label().equals(textOrNull(entries.get(i), "kind"))) {
                return Optional.of("prob.table_config ok.entries[" + i + "] 顺序与规范五、11 问题表不一致");
            }
        }
        return Optional.empty();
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
        if (!TOP_STATE_KEYS.equals(actualFieldNames(before)) || !TOP_STATE_KEYS.equals(actualFieldNames(after))) {
            return Optional.of(new Mismatch(
                    "状态快照顶层规范键序须为 " + TOP_STATE_KEYS,
                    before,
                    after
            ));
        }
        if (!before.get("allocated_ids").isArray()
                || !before.get("executions").isArray()
                || !before.get("material_docs").isArray()
                || !before.get("instances").isArray()
                || !before.get("problems").isArray()
                || !after.get("allocated_ids").isArray()
                || !after.get("executions").isArray()
                || !after.get("material_docs").isArray()
                || !after.get("instances").isArray()
                || !after.get("problems").isArray()) {
            return Optional.of(new Mismatch(
                    "状态快照中的 allocated_ids、executions、material_docs、instances、problems 必须是数组",
                    before,
                    after
            ));
        }

        if (!equalsValueAndKeyOrder(before.get("library"), after.get("library"))) {
            return compare("问题能力修改了类型库状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("executions"), after.get("executions"))) {
            return compare("问题能力修改了执行主表状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("material_docs"), after.get("material_docs"))) {
            return compare("问题能力修改了素材文档状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("allocated_ids"), after.get("allocated_ids"))) {
            return compare("问题能力修改了全局已分配标识列表", before, after);
        }

        if (response == null || !response.isObject()) {
            return Optional.of(new Mismatch("能力响应缺失或非对象", before, after));
        }
        if (response.has("error")) {
            if (!List.of("error").equals(actualFieldNames(response)) || !response.get("error").isTextual()) {
                return Optional.of(new Mismatch("错误响应顶层结构或键不合规范", before, after));
            }
            return compare("只读或报错后运行状态发生了变化", before, after);
        }

        if (!List.of("ok").equals(actualFieldNames(response))) {
            return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"]", before, after));
        }
        JsonNode ok = response.get("ok");
        if (ok == null || !ok.isObject()) {
            return Optional.of(new Mismatch("成功响应缺少 ok 对象", before, after));
        }

        for (int i = 0; i < after.get("instances").size(); i++) {
            Optional<String> instErr = InstStateExpectation.verifyInstanceSnapshotStructureAndOrder(
                    after.get("instances").get(i),
                    "after.instances[" + i + "]"
            );
            if (instErr.isPresent()) {
                return Optional.of(new Mismatch(instErr.get(), before, after));
            }
        }
        for (int i = 0; i < after.get("problems").size(); i++) {
            Optional<String> probErr = verifyProblemSnapshotStructureAndOrder(
                    after.get("problems").get(i),
                    "after.problems[" + i + "]"
            );
            if (probErr.isPresent()) {
                return Optional.of(new Mismatch(probErr.get(), before, after));
            }
        }

        return switch (capability) {
            case "prob.get" -> verifyGet(ok, before, after);
            case "prob.list" -> verifyList(ok, before, after);
            case "prob.record" -> verifyRecord(ok, before, after);
            case "prob.append_step" -> verifyAppendStep(ok, before, after);
            case "prob.resolve" -> verifyResolve(input, ok, before, after);
            default -> Optional.of(new Mismatch("后状态核对尚未支持: " + capability, before, after));
        };
    }

    private static Optional<Mismatch> verifyGet(JsonNode ok, JsonNode before, JsonNode after) {
        if (!SINGLE_PROBLEM_OK_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "prob.get ok 固定键序须为 " + SINGLE_PROBLEM_OK_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        Optional<String> probErr = verifyProblemSnapshotStructureAndOrder(ok.get("problem"), "prob.get ok.problem");
        if (probErr.isPresent()) {
            return Optional.of(new Mismatch(probErr.get(), before, after));
        }
        return compare("只读或报错后运行状态发生了变化", before, after);
    }

    private static Optional<Mismatch> verifyList(JsonNode ok, JsonNode before, JsonNode after) {
        if (!LIST_OK_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "prob.list ok 固定键序须为 " + LIST_OK_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        String eid = textOrNull(ok, "execution_id");
        JsonNode probs = ok.get("problems");
        if (eid == null || probs == null || !probs.isArray()) {
            return Optional.of(new Mismatch("prob.list ok 字段类型不合规范", before, after));
        }
        for (int i = 0; i < probs.size(); i++) {
            JsonNode item = probs.get(i);
            Optional<String> itemErr = verifyProblemSnapshotStructureAndOrder(
                    item,
                    "prob.list ok.problems[" + i + "]"
            );
            if (itemErr.isPresent()) {
                return Optional.of(new Mismatch(itemErr.get(), before, after));
            }
            if (!eid.equals(textOrNull(item, "execution_id"))
                    || !Objects.equals(positiveIntOrNull(item, "problem_no"), i + 1)) {
                return Optional.of(new Mismatch(
                        "prob.list ok.problems[" + i + "] 执行归属或 problem_no 升序不合规范",
                        before,
                        after
                ));
            }
        }
        return compare("只读或报错后运行状态发生了变化", before, after);
    }

    private static Optional<Mismatch> verifyRecord(JsonNode ok, JsonNode before, JsonNode after) {
        if (!SINGLE_PROBLEM_OK_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "prob.record ok 固定键序须为 " + SINGLE_PROBLEM_OK_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        JsonNode okProb = ok.get("problem");
        Optional<String> probErr = verifyProblemSnapshotStructureAndOrder(okProb, "prob.record ok.problem");
        if (probErr.isPresent()) {
            return Optional.of(new Mismatch(probErr.get(), before, after));
        }
        if (!equalsValueAndKeyOrder(before.get("instances"), after.get("instances"))) {
            return compare("prob.record 意外修改了实例状态", before, after);
        }

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        Map<String, Integer> execOrder = new HashMap<>();
        JsonNode execs = expected.get("executions");
        for (int i = 0; i < execs.size(); i++) {
            String exId = textOrNull(execs.get(i), "execution_id");
            if (exId != null) {
                execOrder.put(exId, i);
            }
        }
        String eid = textOrNull(okProb, "execution_id");
        Integer targetExecRank = execOrder.get(eid);
        if (targetExecRank == null) {
            return Optional.of(new Mismatch("prob.record 返回的 execution_id 不在原状态 executions 中", expected, after));
        }
        int targetProbNo = okProb.get("problem_no").intValue();

        ArrayNode expectedProbs = (ArrayNode) expected.get("problems");
        int insertAt = expectedProbs.size();
        for (int idx = 0; idx < expectedProbs.size(); idx++) {
            JsonNode curP = expectedProbs.get(idx);
            Integer curExecRank = execOrder.get(textOrNull(curP, "execution_id"));
            int curProbNo = curP.get("problem_no").intValue();
            if (curExecRank != null
                    && (curExecRank > targetExecRank
                            || (curExecRank.equals(targetExecRank) && curProbNo > targetProbNo))) {
                insertAt = idx;
                break;
            }
        }
        expectedProbs.insert(insertAt, okProb.deepCopy());

        return compare("执行后导出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<Mismatch> verifyAppendStep(JsonNode ok, JsonNode before, JsonNode after) {
        if (!SINGLE_PROBLEM_OK_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "prob.append_step ok 固定键序须为 " + SINGLE_PROBLEM_OK_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        JsonNode okProb = ok.get("problem");
        Optional<String> probErr = verifyProblemSnapshotStructureAndOrder(okProb, "prob.append_step ok.problem");
        if (probErr.isPresent()) {
            return Optional.of(new Mismatch(probErr.get(), before, after));
        }
        if (!equalsValueAndKeyOrder(before.get("instances"), after.get("instances"))) {
            return compare("prob.append_step 意外修改了实例状态", before, after);
        }

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedProbs = (ArrayNode) expected.get("problems");
        String eid = textOrNull(okProb, "execution_id");
        String pid = textOrNull(okProb, "problem_id");
        int idx = findProblemIndex(expectedProbs, eid, pid);
        if (idx < 0) {
            return Optional.of(new Mismatch("prob.append_step 目标问题在原状态中不存在", expected, after));
        }
        JsonNode oldP = expectedProbs.get(idx);
        JsonNode oldSteps = oldP.get("steps");
        JsonNode newSteps = okProb.get("steps");
        if (newSteps.size() != oldSteps.size() + 1) {
            return Optional.of(new Mismatch("prob.append_step 未在原 steps 末尾恰好追加 1 步", expected, after));
        }
        for (int i = 0; i < oldSteps.size(); i++) {
            if (!equalsValueAndKeyOrder(oldSteps.get(i), newSteps.get(i))) {
                return Optional.of(new Mismatch("prob.append_step 改动了原有 steps 前缀", expected, after));
            }
        }
        Optional<String> otherPropDiff = verifyAllPropertiesEqualExcept(
                oldP,
                okProb,
                Set.of("steps"),
                "prob.append_step"
        );
        if (otherPropDiff.isPresent()) {
            return Optional.of(new Mismatch(otherPropDiff.get(), expected, after));
        }

        expectedProbs.set(idx, okProb.deepCopy());
        return compare("执行后导出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<Mismatch> verifyResolve(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after
    ) {
        if (!RESOLVE_OK_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "prob.resolve ok 固定键序须为 " + RESOLVE_OK_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        JsonNode okProb = ok.get("problem");
        Optional<String> probErr = verifyProblemSnapshotStructureAndOrder(okProb, "prob.resolve ok.problem");
        if (probErr.isPresent()) {
            return Optional.of(new Mismatch(probErr.get(), before, after));
        }
        JsonNode updatedFieldsNode = ok.get("updated_fields");
        if (updatedFieldsNode == null || !updatedFieldsNode.isArray()) {
            return Optional.of(new Mismatch("prob.resolve ok.updated_fields 必须是数组", before, after));
        }
        for (int i = 0; i < updatedFieldsNode.size(); i++) {
            Optional<String> sumErr = verifyFieldStateSummaryStructureAndOrder(
                    updatedFieldsNode.get(i),
                    "prob.resolve ok.updated_fields[" + i + "]"
            );
            if (sumErr.isPresent()) {
                return Optional.of(new Mismatch(sumErr.get(), before, after));
            }
        }

        if (input == null || !input.isObject() || textOrNull(input, "action") == null) {
            return Optional.of(new Mismatch("prob.resolve 成功时输入缺少合法 action 字符串", before, after));
        }

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedProbs = (ArrayNode) expected.get("problems");
        String eid = textOrNull(okProb, "execution_id");
        String pid = textOrNull(okProb, "problem_id");
        int pIdx = findProblemIndex(expectedProbs, eid, pid);
        if (pIdx < 0) {
            return Optional.of(new Mismatch("prob.resolve 目标问题在原状态中不存在", expected, after));
        }
        JsonNode oldProb = expectedProbs.get(pIdx);
        Optional<String> nonLifecycleDiff = verifyAllPropertiesEqualExcept(
                oldProb,
                okProb,
                Set.of("hand_to", "outcome"),
                "prob.resolve"
        );
        if (nonLifecycleDiff.isPresent()) {
            return Optional.of(new Mismatch(nonLifecycleDiff.get(), expected, after));
        }
        expectedProbs.set(pIdx, okProb.deepCopy());

        String action = textOrNull(input, "action");
        String targetSt = switch (action) {
            case "交给用户" -> "待引导";
            case "记为暂缺" -> "暂缺";
            case "交给设计" -> "受阻";
            default -> null;
        };
        String probRef = "受阻".equals(targetSt) ? pid : null;
        String pby = "暂缺".equals(targetSt) ? textOrNull(input, "provided_by") : null;
        String pwhen = "暂缺".equals(targetSt) ? textOrNull(input, "provide_when") : null;

        ArrayNode expectedInsts = (ArrayNode) expected.get("instances");
        Map<String, Integer> compIndexByPos = new HashMap<>();
        for (int i = 0; i < expectedInsts.size(); i++) {
            String pos = textOrNull(expectedInsts.get(i), "position");
            if (pos != null) {
                compIndexByPos.put(pos, i);
            }
        }

        TreeMap<InstFieldIndexKey, Void> touchedKeys = new TreeMap<>();
        JsonNode invFieldsNode = input.get("involved_fields");
        if (invFieldsNode != null && invFieldsNode.isArray() && !invFieldsNode.isEmpty() && targetSt != null) {
            for (int k = 0; k < invFieldsNode.size(); k++) {
                String posStr = invFieldsNode.get(k).textValue();
                int lastSlash = posStr.lastIndexOf('/');
                if (lastSlash <= 0) {
                    return Optional.of(new Mismatch("prob.resolve involved_fields 位置缺少字段段: " + posStr, expected, after));
                }
                String parentPos = posStr.substring(0, lastSlash);
                String lastSeg = posStr.substring(lastSlash + 1);
                Integer cIdx = compIndexByPos.get(parentPos);
                if (cIdx == null) {
                    return Optional.of(new Mismatch(
                            "prob.resolve 的 involved_fields 宿主位置 " + parentPos + " 在实例快照中未找到",
                            expected,
                            after
                    ));
                }
                ObjectNode comp = (ObjectNode) expectedInsts.get(cIdx);
                ArrayNode fieldsArr = (ArrayNode) comp.get("fields");
                int openBracket = lastSeg.indexOf('[');
                if (openBracket < 0) {
                    int fIdx = findFieldIndex(fieldsArr, lastSeg);
                    if (fIdx < 0) {
                        return Optional.of(new Mismatch("prob.resolve 目标字段 " + lastSeg + " 未找到", expected, after));
                    }
                    ObjectNode fSnap = (ObjectNode) fieldsArr.get(fIdx);
                    ObjectNode newRes = null;
                    ArrayNode newItems = null;
                    if (fSnap.has("items")) {
                        ArrayNode oldItems = (ArrayNode) fSnap.get("items");
                        newItems = NF.arrayNode();
                        for (int i = 0; i < oldItems.size(); i++) {
                            newItems.add(rebuildErSnapshotStatus(oldItems.get(i), targetSt, probRef, pby, pwhen));
                        }
                    } else if (fSnap.has("result")) {
                        newRes = rebuildErSnapshotStatus(fSnap.get("result"), targetSt, probRef, pby, pwhen);
                    }
                    fieldsArr.set(fIdx, rebuildFieldSnapshot(fSnap, targetSt, probRef, pby, pwhen, newRes, newItems));
                    touchedKeys.put(new InstFieldIndexKey(cIdx, fIdx), null);
                } else {
                    String fid = lastSeg.substring(0, openBracket);
                    String itemId = lastSeg.substring(openBracket + 1, lastSeg.length() - 1);
                    int fIdx = findFieldIndex(fieldsArr, fid);
                    if (fIdx < 0) {
                        return Optional.of(new Mismatch("prob.resolve 目标列表字段 " + fid + " 未找到", expected, after));
                    }
                    ObjectNode fSnap = (ObjectNode) fieldsArr.get(fIdx);
                    ArrayNode oldItems = (ArrayNode) fSnap.get("items");
                    ArrayNode newItems = NF.arrayNode();
                    for (int i = 0; i < oldItems.size(); i++) {
                        JsonNode it = oldItems.get(i);
                        if (itemId.equals(textOrNull(it, "item_id"))) {
                            newItems.add(rebuildErSnapshotStatus(it, targetSt, probRef, pby, pwhen));
                        } else {
                            newItems.add(it.deepCopy());
                        }
                    }
                    JsonNode aggIt = null;
                    int bestRank = -1;
                    for (int i = 0; i < newItems.size(); i++) {
                        JsonNode it = newItems.get(i);
                        FieldStatus st = FieldStatus.tryFromLabel(textOrNull(it, "status"))
                                .orElseThrow(() -> new IllegalStateException("快照项状态不合法"));
                        if (aggIt == null || st.aggregationRank() > bestRank) {
                            aggIt = it;
                            bestRank = st.aggregationRank();
                        }
                    }
                    String aggSt = textOrNull(aggIt, "status");
                    fieldsArr.set(fIdx, rebuildFieldSnapshot(
                            fSnap,
                            aggSt,
                            "受阻".equals(aggSt) ? textOrNull(aggIt, "blocked_by_problem") : null,
                            "暂缺".equals(aggSt) ? textOrNull(aggIt, "provided_by") : null,
                            "暂缺".equals(aggSt) ? textOrNull(aggIt, "provide_when") : null,
                            null,
                            newItems
                    ));
                    touchedKeys.put(new InstFieldIndexKey(cIdx, fIdx), null);
                }
            }
        }

        ArrayNode expUpdatedFields = NF.arrayNode();
        for (InstFieldIndexKey key : touchedKeys.keySet()) {
            JsonNode comp = expectedInsts.get(key.instIdx());
            JsonNode fs = comp.get("fields").get(key.fieldIdx());
            ObjectNode sm = NF.objectNode();
            sm.put("instance_id", textOrNull(comp, "instance_id"));
            sm.put("field", textOrNull(fs, "field"));
            sm.put("position", textOrNull(comp, "position") + "/" + textOrNull(fs, "field"));
            sm.put("status", textOrNull(fs, "status"));
            if (fs.has("blocked_by_problem")) {
                sm.put("blocked_by_problem", textOrNull(fs, "blocked_by_problem"));
            }
            if (fs.has("provided_by")) {
                sm.put("provided_by", textOrNull(fs, "provided_by"));
            }
            if (fs.has("provide_when")) {
                sm.put("provide_when", textOrNull(fs, "provide_when"));
            }
            expUpdatedFields.add(sm);
        }

        if (!equalsValueAndKeyOrder(expUpdatedFields, updatedFieldsNode)) {
            return Optional.of(new Mismatch(
                    "prob.resolve 返回的 updated_fields 与期望摘要或排序不一致",
                    expected,
                    after
            ));
        }

        return compare("执行后导出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    // =========================================================================
    // 响应各层对象固定键序与结构递归核对
    // =========================================================================

    public static Optional<String> verifyConfigEntryStructureAndOrder(JsonNode entry, String label) {
        if (entry == null || !entry.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> orderErr = verifyOrderedKeys(entry, CONFIG_ENTRY_ORDER, CONFIG_ENTRY_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        Optional<ProblemKind> kindOpt = ProblemKind.tryFromLabel(textOrNull(entry, "kind"));
        Optional<ProblemPhase> phaseOpt = ProblemPhase.tryFromLabel(textOrNull(entry, "phase"));
        Optional<ProblemHandTo> handToOpt = ProblemHandTo.tryFromLabel(textOrNull(entry, "hand_to"));
        if (kindOpt.isEmpty()
                || phaseOpt.isEmpty()
                || handToOpt.isEmpty()
                || textOrNull(entry, "default_action") == null
                || textOrNull(entry, "default_treatment") == null
                || !entry.get("blocks_field").isBoolean()
                || !entry.get("handler_registered").isBoolean()) {
            return Optional.of(label + " 配置字段类型或枚举取值不合规范");
        }
        try {
            ProblemDefaultAction.fromCode(textOrNull(entry, "default_action"));
        } catch (IllegalArgumentException ex) {
            return Optional.of(label + " default_action 不合规范");
        }
        boolean blocks = entry.get("blocks_field").booleanValue();
        if (blocks) {
            if (!entry.has("target_field_status")
                    || FieldStatus.tryFromLabel(textOrNull(entry, "target_field_status")).isEmpty()) {
                return Optional.of(label + " blocks_field==true 时必须携带合法 target_field_status");
            }
        } else if (entry.has("target_field_status")) {
            return Optional.of(label + " blocks_field==false 时必须省略 target_field_status");
        }
        return Optional.empty();
    }

    public static Optional<String> verifyProblemSnapshotStructureAndOrder(JsonNode prob, String label) {
        if (prob == null || !prob.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> orderErr = verifyOrderedKeys(prob, PROBLEM_SNAP_ORDER, PROBLEM_SNAP_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        Integer pno = positiveIntOrNull(prob, "problem_no");
        String pid = textOrNull(prob, "problem_id");
        String eid = textOrNull(prob, "execution_id");
        Optional<ProblemKind> kindOpt = ProblemKind.tryFromLabel(textOrNull(prob, "kind"));
        Optional<ProblemPositionKind> posKindOpt = ProblemPositionKind.tryFromLabel(textOrNull(prob, "position_kind"));
        String pos = textOrNull(prob, "position");
        if (pno == null
                || pid == null
                || !pid.equals("p" + pno)
                || eid == null
                || kindOpt.isEmpty()
                || posKindOpt.isEmpty()
                || pos == null) {
            return Optional.of(label + " 问题基础标识、种类或位置字段不合规范");
        }
        ProblemKind kind = kindOpt.get();
        ProblemPositionKind expectedPosKind = kind.isLinkPhase() ? ProblemPositionKind.DEF : ProblemPositionKind.INSTANCE;
        if (posKindOpt.get() != expectedPosKind) {
            return Optional.of(label + " position_kind 与问题阶段不匹配");
        }

        if (prob.has("candidate_sources")) {
            JsonNode cs = prob.get("candidate_sources");
            if (kind.isLinkPhase() || !cs.isArray() || cs.isEmpty()) {
                return Optional.of(label + ".candidate_sources 必须是非空字符串数组且仅用于填写期列表字段");
            }
            for (int i = 0; i < cs.size(); i++) {
                if (cs.get(i) == null || !cs.get(i).isTextual()) {
                    return Optional.of(label + ".candidate_sources[" + i + "] 必须是字符串");
                }
            }
        }

        Optional<String> faErr = verifyFoundAtSnapshotOrder(prob.get("found_at"), label + ".found_at");
        if (faErr.isPresent()) {
            return faErr;
        }
        Optional<String> jgErr = verifyJudgmentSnapshotOrder(prob.get("judgment"), label + ".judgment");
        if (jgErr.isPresent()) {
            return jgErr;
        }

        if (prob.has("cause_problem_id")) {
            String causePid = textOrNull(prob, "cause_problem_id");
            if (causePid == null || ProbRuntimeService.tryParseProblemId(causePid) == null) {
                return Optional.of(label + ".cause_problem_id 必须是合法 pN");
            }
        }

        JsonNode steps = prob.get("steps");
        if (steps == null || !steps.isArray()) {
            return Optional.of(label + ".steps 必须是数组");
        }
        for (int i = 0; i < steps.size(); i++) {
            JsonNode st = steps.get(i);
            String sLabel = label + ".steps[" + i + "]";
            if (st == null || !st.isObject() || !STEP_ENTRY_KEYS.equals(actualFieldNames(st))) {
                return Optional.of(sLabel + " 固定键序须为 " + STEP_ENTRY_KEYS);
            }
            Integer stepNo = positiveIntOrNull(st, "step_no");
            if (stepNo == null
                    || stepNo != i + 1
                    || textOrNull(st, "action") == null
                    || textOrNull(st, "result") == null) {
                return Optional.of(sLabel + " 字段取值或序号不合规范");
            }
        }

        if (prob.has("hand_to") && ProblemHandTo.tryFromLabel(textOrNull(prob, "hand_to")).isEmpty()) {
            return Optional.of(label + ".hand_to 取值不合规范");
        }
        if (prob.has("outcome") && ProblemOutcome.tryFromLabel(textOrNull(prob, "outcome")).isEmpty()) {
            return Optional.of(label + ".outcome 取值不合规范");
        }
        return Optional.empty();
    }

    public static Optional<String> verifyFieldStateSummaryStructureAndOrder(JsonNode sum, String label) {
        if (sum == null || !sum.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> orderErr = verifyOrderedKeys(sum, FIELD_SUMMARY_ORDER, FIELD_SUMMARY_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        Optional<FieldStatus> stOpt = FieldStatus.tryFromLabel(textOrNull(sum, "status"));
        if (textOrNull(sum, "instance_id") == null
                || textOrNull(sum, "field") == null
                || textOrNull(sum, "position") == null
                || stOpt.isEmpty()) {
            return Optional.of(label + " 字段状态摘要基础属性不合规范");
        }
        FieldStatus status = stOpt.get();
        if (status == FieldStatus.BLOCKED) {
            if (textOrNull(sum, "blocked_by_problem") == null
                    || sum.has("provided_by")
                    || sum.has("provide_when")) {
                return Optional.of(label + " 受阻状态摘要元数据不合规范");
            }
            return Optional.empty();
        }
        if (sum.has("blocked_by_problem")) {
            return Optional.of(label + " 非受阻状态不得包含 blocked_by_problem");
        }
        if (status == FieldStatus.MISSING_TEMP) {
            if (textOrNull(sum, "provided_by") == null || textOrNull(sum, "provide_when") == null) {
                return Optional.of(label + " 暂缺状态摘要必须包含 provided_by 与 provide_when");
            }
            return Optional.empty();
        }
        if (sum.has("provided_by") || sum.has("provide_when")) {
            return Optional.of(label + " 非暂缺状态不得包含 provided_by 或 provide_when");
        }
        return Optional.empty();
    }

    private static Optional<String> verifyFoundAtSnapshotOrder(JsonNode fa, String label) {
        if (fa == null || !fa.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<ProblemFoundAtKind> kindOpt = ProblemFoundAtKind.tryFromLabel(textOrNull(fa, "kind"));
        if (kindOpt.isEmpty()) {
            return Optional.of(label + ".kind 不合规范");
        }
        if (kindOpt.get() == ProblemFoundAtKind.CHECK) {
            Optional<String> orderErr = verifyOrderedKeys(fa, FOUND_AT_CHECK_ORDER, FOUND_AT_CHECK_REQUIRED, label);
            if (orderErr.isPresent()) {
                return orderErr;
            }
            if (textOrNull(fa, "position") == null
                    || (fa.has("check_text") && textOrNull(fa, "check_text") == null)) {
                return Optional.of(label + " 校验分支字段类型不合规范");
            }
            return Optional.empty();
        }
        Optional<String> orderErr = verifyOrderedKeys(fa, FOUND_AT_VERIFY_ORDER, FOUND_AT_VERIFY_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        if (!ProblemVerificationName.isValidLabel(textOrNull(fa, "name"))) {
            return Optional.of(label + ".name 不在核验白名单中");
        }
        return Optional.empty();
    }

    private static Optional<String> verifyJudgmentSnapshotOrder(JsonNode jg, String label) {
        if (jg == null || !jg.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<ProblemJudgmentKind> kindOpt = ProblemJudgmentKind.tryFromLabel(textOrNull(jg, "kind"));
        if (kindOpt.isEmpty()) {
            return Optional.of(label + ".kind 不合规范");
        }
        if (kindOpt.get() == ProblemJudgmentKind.SYSTEM_EXPR) {
            Optional<String> orderErr = verifyOrderedKeys(jg, JUDGMENT_EXPR_ORDER, JUDGMENT_EXPR_REQUIRED, label);
            if (orderErr.isPresent()) {
                return orderErr;
            }
            if (textOrNull(jg, "expression") == null
                    || ProblemExprResult.tryFromLabel(textOrNull(jg, "result")).isEmpty()) {
                return Optional.of(label + " 系统计算分支字段取值不合规范");
            }
            return Optional.empty();
        }
        Optional<String> orderErr = verifyOrderedKeys(jg, JUDGMENT_AI_ORDER, JUDGMENT_AI_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        if (textOrNull(jg, "conclusion") == null || textOrNull(jg, "reason") == null) {
            return Optional.of(label + " 判断分支 conclusion 或 reason 不合规范");
        }
        if (jg.has("evidence")) {
            JsonNode ev = jg.get("evidence");
            if (!ev.isArray() || ev.isEmpty()) {
                return Optional.of(label + ".evidence 必须是非空数组（无依据时应省略）");
            }
            for (int i = 0; i < ev.size(); i++) {
                if (ev.get(i) == null || !ev.get(i).isTextual()) {
                    return Optional.of(label + ".evidence[" + i + "] 必须是字符串");
                }
            }
        }
        return Optional.empty();
    }

    // =========================================================================
    // 快照重建与比对辅助方法
    // =========================================================================

    private static ObjectNode rebuildErSnapshotStatus(
            JsonNode erSnap,
            String newStatus,
            String probId,
            String pby,
            String pwhen
    ) {
        ObjectNode out = NF.objectNode();
        for (String key : ER_PAYLOAD_PREFIX_KEYS) {
            if (erSnap.has(key)) {
                out.set(key, erSnap.get(key).deepCopy());
            }
        }
        out.put("status", newStatus);
        if ("受阻".equals(newStatus) && probId != null) {
            out.put("blocked_by_problem", probId);
        }
        if ("暂缺".equals(newStatus)) {
            out.put("provided_by", pby);
            out.put("provide_when", pwhen);
        }
        return out;
    }

    private static ObjectNode rebuildFieldSnapshot(
            JsonNode fSnap,
            String newStatus,
            String probId,
            String pby,
            String pwhen,
            ObjectNode newResult,
            ArrayNode newItems
    ) {
        ObjectNode out = NF.objectNode();
        out.put("field", textOrNull(fSnap, "field"));
        out.put("quantity", textOrNull(fSnap, "quantity"));
        out.put("status", newStatus);
        if ("受阻".equals(newStatus) && probId != null) {
            out.put("blocked_by_problem", probId);
        }
        if ("暂缺".equals(newStatus)) {
            out.put("provided_by", pby);
            out.put("provide_when", pwhen);
        }
        if (fSnap.has("items")) {
            out.set("items", newItems != null ? newItems : fSnap.get("items").deepCopy());
        } else if (newResult != null) {
            out.set("result", newResult);
        } else if (fSnap.has("result")) {
            out.set("result", fSnap.get("result").deepCopy());
        }
        return out;
    }

    private static int findProblemIndex(ArrayNode probs, String executionId, String problemId) {
        if (executionId == null || problemId == null) {
            return -1;
        }
        for (int i = 0; i < probs.size(); i++) {
            JsonNode p = probs.get(i);
            if (executionId.equals(textOrNull(p, "execution_id"))
                    && problemId.equals(textOrNull(p, "problem_id"))) {
                return i;
            }
        }
        return -1;
    }

    private static int findFieldIndex(ArrayNode fields, String fieldName) {
        if (fieldName == null) {
            return -1;
        }
        for (int i = 0; i < fields.size(); i++) {
            if (fieldName.equals(textOrNull(fields.get(i), "field"))) {
                return i;
            }
        }
        return -1;
    }

    private static Optional<String> verifyAllPropertiesEqualExcept(
            JsonNode oldObj,
            JsonNode newObj,
            Set<String> excludedKeys,
            String opName
    ) {
        Set<String> allKeys = new LinkedHashSet<>();
        oldObj.fieldNames().forEachRemaining(allKeys::add);
        newObj.fieldNames().forEachRemaining(allKeys::add);
        for (String key : allKeys) {
            if (excludedKeys.contains(key)) {
                continue;
            }
            if (!oldObj.has(key) || !newObj.has(key)
                    || !equalsValueAndKeyOrder(oldObj.get(key), newObj.get(key))) {
                return Optional.of(opName + " 意外修改了属性: " + key);
            }
        }
        return Optional.empty();
    }

    private static Optional<String> verifyOrderedKeys(
            JsonNode obj,
            List<String> canonicalOrder,
            Set<String> requiredKeys,
            String label
    ) {
        List<String> actualKeys = actualFieldNames(obj);
        for (String req : requiredKeys) {
            if (!obj.has(req)) {
                return Optional.of(label + " 缺少必填键: " + req);
            }
        }
        for (String k : actualKeys) {
            if (!canonicalOrder.contains(k)) {
                return Optional.of(label + " 含未知键: " + k);
            }
        }
        List<String> expectedOrder = new ArrayList<>(canonicalOrder.size());
        for (String k : canonicalOrder) {
            if (obj.has(k)) {
                expectedOrder.add(k);
            }
        }
        if (!actualKeys.equals(expectedOrder)) {
            return Optional.of(label + " 键顺序不合规范，实际 " + actualKeys + "，期望 " + expectedOrder);
        }
        return Optional.empty();
    }

    private static List<String> actualFieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String textOrNull(JsonNode obj, String key) {
        if (obj == null) {
            return null;
        }
        JsonNode child = obj.get(key);
        return child != null && child.isTextual() ? child.textValue() : null;
    }

    private static Integer positiveIntOrNull(JsonNode obj, String key) {
        if (obj == null) {
            return null;
        }
        JsonNode child = obj.get(key);
        if (child == null
                || !child.isNumber()
                || !child.isIntegralNumber()
                || child.isFloatingPointNumber()
                || !child.canConvertToInt()) {
            return null;
        }
        int val = child.intValue();
        return val >= 1 ? val : null;
    }

    private static boolean equalsValueAndKeyOrder(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return a == b;
        }
        return JsonResultComparator.equalsStrict(a, b)
                && CanonicalJsonPrinter.printJsonNode(a).equals(CanonicalJsonPrinter.printJsonNode(b));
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

    private record InstFieldIndexKey(int instIdx, int fieldIdx) implements Comparable<InstFieldIndexKey> {
        @Override
        public int compareTo(InstFieldIndexKey other) {
            int cmp = Integer.compare(this.instIdx, other.instIdx);
            return cmp != 0 ? cmp : Integer.compare(this.fieldIdx, other.fieldIdx);
        }
    }
}
