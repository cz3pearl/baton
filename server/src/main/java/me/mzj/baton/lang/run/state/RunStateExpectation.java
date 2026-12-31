package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.state.InstStateExpectation;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.state.ProbStateExpectation;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.StepScript.StepAction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 步骤 5.1 第 8 层执行器骨架三能力（{@code run.start_skeleton}、{@code run.resume_skeleton}、{@code run.get_state}）
 * 的后状态强不变量与响应规范键序核验器（严格按 {@code docs/tests/README.md} 第三节第 9 小节（三）1–10 项真实编号实现，
 * 对齐 {@code reference_unit.py#verify_stage5_invariants(..., is_layer8=True)} 与 {@code reference_run.py#verify_post_state}）：
 * <ul>
 *   <li>不变量 1：只读配置守恒（{@code after.library == before.library}）；</li>
 *   <li>不变量 2：只读能力 {@code run.get_state} 与一切 {@code {"error": ...}} 返回零副作用（{@code after == before}）；</li>
 *   <li>不变量 3：单调追加与不可篡改守恒（{@code allocated_ids} 前缀无重复 {@code G3}，既有 {@code material_docs} 与既有 {@code problems}
 *       固定属性及 {@code steps} 前缀只增不删不改 {@code R1/R4/R7}）；</li>
 *   <li>不变量 4：{@code G4} 不可变与作废留痕守恒（实例无物理删除，既有作废实例与非重生成祖先链已完成实例逐字节不变，新置作废实例元数据合规）；</li>
 *   <li>不变量 5：{@code G1} 未落地列表零脏项（{@code 待处理}/{@code 受阻} 列表字段 {@code items} 必为 {@code []}，无孤儿活跃子实例）；</li>
 *   <li>不变量 6：{@code G2} 零作废引用与零作废子绑定（活跃实例引用链全链路与 {@code child_instance_id} 均同执行存在且未作废）；</li>
 *   <li>不变量 7：实例完成与祖先联动守恒（规范五、16、{@code DEC-20261226-01}）；</li>
 *   <li>不变量 8：执行状态机对齐（{@code ok.execution} 与 {@code after.executions} 摘要一致，流转为 {@code 已结束 / 完成} 与活跃根树完成无未结问题充要等价）；</li>
 *   <li>不变量 9：输出与库表同源一致及递归固定键序核对（含 {@code root_instance_id}、{@code advanced_fields}、{@code instances}、{@code problems}）；</li>
 *   <li>不变量 10：未归属收敛完整（{@code run_unassigned} 表在步骤 5.8 第 C 级引入，第 A 级不涉及）。</li>
 * </ul>
 */
public final class RunStateExpectation {

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = "run.state";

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

    private static final List<String> SKELETON_OK_KEYS = List.of(
            "execution",
            "root_instance_id",
            "advanced_fields",
            "instances",
            "problems"
    );

    private static final List<String> GET_STATE_WITH_ROOT_OK_KEYS = List.of(
            "execution",
            "root_instance_id",
            "instances",
            "problems"
    );

    private static final List<String> GET_STATE_NO_ROOT_OK_KEYS = List.of(
            "execution",
            "instances",
            "problems"
    );

    private static final List<String> EXECUTION_SUMMARY_ORDER = List.of(
            "execution_id",
            "root_instance_id",
            "stage",
            "entry_type",
            "status",
            "outcome",
            "superseded_by"
    );

    private static final Set<String> EXECUTION_SUMMARY_REQUIRED = Set.of(
            "execution_id",
            "root_instance_id",
            "stage",
            "entry_type",
            "status"
    );

    private static final List<String> ADVANCED_FIELD_KEYS = List.of(
            "instance_id",
            "field",
            "position",
            "action",
            "after_status"
    );

    private static final List<String> IMMUTABLE_PROBLEM_KEYS = List.of(
            "problem_id",
            "problem_no",
            "execution_id",
            "kind",
            "position_kind",
            "position",
            "candidate_sources",
            "found_at",
            "judgment",
            "cause_problem_id"
    );

    public record Mismatch(String summary, JsonNode expectedState, JsonNode actualState) {
    }

    private record ExecDocKey(String executionId, int docNo) {
    }

    private record ExecProblemKey(String executionId, String problemId) {
    }

    private record InstFieldKey(String instanceId, String field) {
    }

    private record ActiveLeafEntry(String executionId, JsonNode itemNode) {
    }

    private RunStateExpectation() {
    }

    public static Optional<Mismatch> verify(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        if (!RunErrorCode.CAP_START_SKELETON.equals(capability)
                && !RunErrorCode.CAP_RESUME_SKELETON.equals(capability)
                && !RunErrorCode.CAP_GET_STATE.equals(capability)) {
            return Optional.of(new Mismatch("后状态核对尚未支持: " + capability, before, after));
        }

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
        if (!before.get("library").isObject()
                || !after.get("library").isObject()
                || !before.get("allocated_ids").isArray()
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
                    "状态快照中的 library 须为对象，allocated_ids、executions、material_docs、instances、problems 须为数组",
                    before,
                    after
            ));
        }

        // ==================== 不变量 1：只读配置守恒 ====================
        if (!equalsValueAndKeyOrder(before.get("library"), after.get("library"))) {
            return compare("不变量 1 违反：能力修改了 library 类型库状态", before, after);
        }

        if (response == null || !response.isObject()) {
            return Optional.of(new Mismatch("能力响应缺失或非对象", before, after));
        }

        // ==================== 不变量 2：只读能力与前置/脚本报错零副作用 ====================
        if (response.has("error")) {
            if (!List.of("error").equals(actualFieldNames(response)) || !response.get("error").isTextual()) {
                return Optional.of(new Mismatch("错误响应顶层结构或键不合规范", before, after));
            }
            String errText = response.get("error").textValue();
            RunErrorCode parsedCode;
            try {
                parsedCode = RunErrorCode.valueOf(errText);
            } catch (IllegalArgumentException ex) {
                return Optional.of(new Mismatch("错误响应返回了未知错误码: " + errText, before, after));
            }
            if (!RunErrorCode.allowedForCapability(capability).contains(parsedCode)) {
                return Optional.of(new Mismatch(
                        "错误码 " + errText + " 不在能力 " + capability + " 的允许白名单内",
                        before,
                        after
                ));
            }
            return compare("不变量 2 违反：报错 (" + errText + ") 后状态未回滚至 before", before, after);
        }

        if (!List.of("ok").equals(actualFieldNames(response))
                || response.get("ok") == null
                || !response.get("ok").isObject()) {
            return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"] 且取值为对象", before, after));
        }
        JsonNode ok = response.get("ok");

        // 核对 after.instances 与 after.problems 每项结构与固定键序（复用阶段 4 既有校验器）
        Optional<Mismatch> structErr = verifyAfterInstancesAndProblemsStructure(before, after);
        if (structErr.isPresent()) {
            return structErr;
        }
        JsonNode afterInsts = after.get("instances");
        JsonNode afterProbs = after.get("problems");

        // ==================== 不变量 3：单调追加与不可篡改守恒（R1、R4、R7、G3） ====================
        Optional<Mismatch> allocErr = verifyAllocatedIdsMonotonicAndUnique(before, after);
        if (allocErr.isPresent()) {
            return allocErr;
        }

        Map<ExecDocKey, JsonNode> beforeDocsMap = new LinkedHashMap<>();
        for (JsonNode d : before.get("material_docs")) {
            Integer docNo = positiveIntOrNull(d, "doc_no");
            String dEid = textOrNull(d, "execution_id");
            if (dEid != null && docNo != null) {
                beforeDocsMap.put(new ExecDocKey(dEid, docNo), d);
            }
        }
        Map<ExecDocKey, JsonNode> afterDocsMap = new HashMap<>();
        for (JsonNode d : after.get("material_docs")) {
            Integer docNo = positiveIntOrNull(d, "doc_no");
            String dEid = textOrNull(d, "execution_id");
            if (dEid != null && docNo != null) {
                afterDocsMap.put(new ExecDocKey(dEid, docNo), d);
            }
        }
        for (Map.Entry<ExecDocKey, JsonNode> entry : beforeDocsMap.entrySet()) {
            JsonNode afterDoc = afterDocsMap.get(entry.getKey());
            if (afterDoc == null || !equalsValueAndKeyOrder(entry.getValue(), afterDoc)) {
                return Optional.of(new Mismatch(
                        "不变量 3 违反：既有 material_docs (" + entry.getKey().executionId()
                                + ", doc_no=" + entry.getKey().docNo() + ") 被篡改或删除（违反 R4/R7）",
                        before,
                        after
                ));
            }
        }

        Optional<Mismatch> probImmErr = verifyExistingProblemsImmutableAndStepsMonotonic(before, after);
        if (probImmErr.isPresent()) {
            return probImmErr;
        }

        // ==================== 不变量 4–7：G4、G1、G2 与实例完成/祖先联动守恒 ====================
        Set<String> regenAncestorIds = new HashSet<>();
        Optional<Mismatch> g4Err = verifyG4AndCollectRegenAncestors(before, after, regenAncestorIds);
        if (g4Err.isPresent()) {
            return g4Err;
        }
        List<JsonNode> activeComps = new ArrayList<>();
        Optional<Mismatch> g1g2Err = verifyG1AndG2ActiveInstanceGraph(before, after, activeComps);
        if (g1g2Err.isPresent()) {
            return g1g2Err;
        }
        Optional<Mismatch> compErr = verifyInstanceCompletionAndAncestors(
                before, after, false, false, regenAncestorIds, capability
        );
        if (compErr.isPresent()) {
            return compErr;
        }
        JsonNode beforeInsts = before.get("instances");

        // ==================== 不变量 8：执行状态机对齐 ====================
        if (input == null || !input.isObject() || textOrNull(input, "execution_id") == null) {
            return Optional.of(new Mismatch("成功调用时输入缺少合法 execution_id 字符串", before, after));
        }
        String targetEid = textOrNull(input, "execution_id");

        // 核对 after.executions 中所有 已创建 / 已就绪 执行无归属实例
        Set<String> nonRunningExecIds = new HashSet<>();
        JsonNode afterEx = null;
        for (JsonNode exNode : after.get("executions")) {
            String exId = textOrNull(exNode, "execution_id");
            String exSt = textOrNull(exNode, "status");
            if (ExecutionStatus.CREATED.label().equals(exSt) || ExecutionStatus.PLANNED.label().equals(exSt)) {
                if (exId != null) {
                    nonRunningExecIds.add(exId);
                }
            }
            if (targetEid.equals(exId)) {
                afterEx = exNode;
            }
        }
        for (JsonNode instNode : afterInsts) {
            String instEid = textOrNull(instNode, "execution_id");
            if (nonRunningExecIds.contains(instEid)) {
                return Optional.of(new Mismatch(
                        "不变量 8 违反：状态为已创建/已就绪的执行 " + instEid + " 在 after.instances 中存在归属实例",
                        before,
                        after
                ));
            }
        }
        if (afterEx == null) {
            return Optional.of(new Mismatch("不变量 8 违反：after.executions 中未找到 " + targetEid, before, after));
        }

        JsonNode activeRoot = null;
        for (JsonNode x : activeComps) {
            if (targetEid.equals(textOrNull(x, "execution_id")) && !x.has("parent_instance_id")) {
                if (activeRoot != null) {
                    return Optional.of(new Mismatch(
                            "不变量 8 违反：执行 " + targetEid + " 存在多个未作废存活根实例",
                            before,
                            after
                    ));
                }
                activeRoot = x;
            }
        }

        // ==================== 不变量 9（①）：ok 顶层键序与 execution 摘要核对 ====================
        List<String> expectedOkKeys;
        if (RunErrorCode.CAP_GET_STATE.equals(capability)) {
            expectedOkKeys = activeRoot != null ? GET_STATE_WITH_ROOT_OK_KEYS : GET_STATE_NO_ROOT_OK_KEYS;
        } else {
            expectedOkKeys = SKELETON_OK_KEYS;
        }
        if (!expectedOkKeys.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 " + expectedOkKeys
                            + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }

        JsonNode okEx = ok.get("execution");
        Optional<String> exKeyErr = verifyExecutionSummaryStructureAndOrder(okEx, capability + " ok.execution");
        if (exKeyErr.isPresent()) {
            return Optional.of(new Mismatch("不变量 8/9 违反：" + exKeyErr.get(), before, after));
        }
        ObjectNode expectedExSummary = ((ObjectNode) afterEx).deepCopy();
        expectedExSummary.remove("plan");
        if (!equalsValueAndKeyOrder(expectedExSummary, okEx)) {
            return Optional.of(new Mismatch("不变量 8 违反：ok.execution 与 after.executions 摘要或键序不一致", before, after));
        }

        if (!RunErrorCode.CAP_GET_STATE.equals(capability)) {
            List<JsonNode> execProbs = new ArrayList<>();
            Set<String> supersededPids = new HashSet<>();
            for (JsonNode p : afterProbs) {
                if (targetEid.equals(textOrNull(p, "execution_id"))) {
                    execProbs.add(p);
                    String causePid = textOrNull(p, "cause_problem_id");
                    if (causePid != null) {
                        supersededPids.add(causePid);
                    }
                }
            }
            boolean hasUnresolvedProb = false;
            for (JsonNode p : execProbs) {
                if (!p.has("outcome") && !supersededPids.contains(textOrNull(p, "problem_id"))) {
                    hasUnresolvedProb = true;
                    break;
                }
            }
            boolean hasUnconfirmedField = false;
            for (JsonNode x : activeComps) {
                if (targetEid.equals(textOrNull(x, "execution_id"))) {
                    for (JsonNode f : x.get("fields")) {
                        if (!"已确认".equals(textOrNull(f, "status"))) {
                            hasUnconfirmedField = true;
                            break;
                        }
                    }
                }
                if (hasUnconfirmedField) {
                    break;
                }
            }

            boolean shouldEndComplete = activeRoot != null
                    && "已完成".equals(textOrNull(activeRoot, "status"))
                    && !hasUnresolvedProb
                    && !hasUnconfirmedField;
            String okExStatus = textOrNull(okEx, "status");
            String okExOutcome = textOrNull(okEx, "outcome");
            if (shouldEndComplete) {
                if (!ExecutionStatus.ENDED.label().equals(okExStatus)
                        || !ExecutionOutcome.COMPLETED.label().equals(okExOutcome)) {
                    return Optional.of(new Mismatch(
                            "不变量 8 违反：活跃根树已完成且无未结问题，但执行状态未流转为 已结束/完成（实际 status="
                                    + okExStatus + ", outcome=" + okExOutcome + "）",
                            before,
                            after
                    ));
                }
            } else {
                if (!ExecutionStatus.RUNNING.label().equals(okExStatus) || okEx.has("outcome")) {
                    return Optional.of(new Mismatch(
                            "不变量 8 违反：活跃根树尚未完成或存在未结问题，但执行未保持在 执行中（实际 status="
                                    + okExStatus + ", outcome=" + okExOutcome + "）",
                            before,
                            after
                    ));
                }
            }
        }

        // ==================== 不变量 9（③④⑤）：输出与库表同源一致 ====================
        ArrayNode expInsts = NF.arrayNode();
        Map<String, JsonNode> targetAfterInstById = new HashMap<>();
        for (JsonNode x : afterInsts) {
            if (targetEid.equals(textOrNull(x, "execution_id"))) {
                expInsts.add(x);
                targetAfterInstById.put(textOrNull(x, "instance_id"), x);
            }
        }
        ArrayNode expProbs = NF.arrayNode();
        for (JsonNode p : afterProbs) {
            if (targetEid.equals(textOrNull(p, "execution_id"))) {
                expProbs.add(p);
            }
        }

        if (!equalsValueAndKeyOrder(expInsts, ok.get("instances"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.instances 与 after.instances 按 execution_id 过滤列表不一致",
                    before,
                    after
            ));
        }
        if (!equalsValueAndKeyOrder(expProbs, ok.get("problems"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.problems 与 after.problems 按 execution_id 过滤列表不一致",
                    before,
                    after
            ));
        }

        if (RunErrorCode.CAP_GET_STATE.equals(capability)) {
            if (activeRoot != null) {
                String activeRootId = textOrNull(activeRoot, "instance_id");
                if (!Objects.equals(activeRootId, textOrNull(ok, "root_instance_id"))) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：run.get_state 的顶层 root_instance_id 与存活根实例不一致",
                            before,
                            after
                    ));
                }
            }
            return compare("不变量 2 违反：只读能力 run.get_state 执行后状态发生了变化", before, after);
        }

        if (activeRoot == null
                || !Objects.equals(textOrNull(activeRoot, "instance_id"), textOrNull(ok, "root_instance_id"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的顶层 root_instance_id 与存活根实例不一致",
                    before,
                    after
            ));
        }

        JsonNode advFields = ok.get("advanced_fields");
        if (advFields == null || !advFields.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.advanced_fields 必须是数组", before, after));
        }
        Set<InstFieldKey> beforeConfirmedFields = new HashSet<>();
        for (JsonNode bi : beforeInsts) {
            String biId = textOrNull(bi, "instance_id");
            if (biId != null) {
                for (JsonNode bf : bi.get("fields")) {
                    if ("已确认".equals(textOrNull(bf, "status"))) {
                        beforeConfirmedFields.add(new InstFieldKey(biId, textOrNull(bf, "field")));
                    }
                }
            }
        }

        for (int i = 0; i < advFields.size(); i++) {
            JsonNode adv = advFields.get(i);
            String label = "ok.advanced_fields[" + i + "]";
            if (adv == null || !adv.isObject() || !ADVANCED_FIELD_KEYS.equals(actualFieldNames(adv))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 固定键序须为 " + ADVANCED_FIELD_KEYS,
                        before,
                        after
                ));
            }
            String advInstId = textOrNull(adv, "instance_id");
            String advField = textOrNull(adv, "field");
            String advPos = textOrNull(adv, "position");
            String advAction = textOrNull(adv, "action");
            String advAfterStatus = textOrNull(adv, "after_status");
            if (advInstId == null || advField == null || advPos == null || advAction == null || advAfterStatus == null) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + " 属性必须是字符串", before, after));
            }
            if (StepAction.tryFromWireName(advAction).isEmpty()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 动作名不在五种白名单内: " + advAction,
                        before,
                        after
                ));
            }
            JsonNode targetInst = targetAfterInstById.get(advInstId);
            if (targetInst == null) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 引用的实例 " + advInstId + " 在本执行 after.instances 中不存在",
                        before,
                        after
                ));
            }
            JsonNode targetField = findFieldByName(targetInst.get("fields"), advField);
            if (targetField == null) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 引用的字段 " + advField + " 在实例 " + advInstId + " 中不存在",
                        before,
                        after
                ));
            }
            String expectedPos = textOrNull(targetInst, "position") + "/" + advField;
            if (!expectedPos.equals(advPos)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 的 position (" + advPos + ") 与实例推导位置 (" + expectedPos + ") 不一致",
                        before,
                        after
                ));
            }
            if (!advAfterStatus.equals(textOrNull(targetField, "status"))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 的 after_status (" + advAfterStatus
                                + ") 与 after 中该字段状态 (" + textOrNull(targetField, "status") + ") 不一致",
                        before,
                        after
                ));
            }
            if (beforeConfirmedFields.contains(new InstFieldKey(advInstId, advField))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 重复推进了 before 中已为 '已确认' 的字段 ("
                                + advInstId + "#" + advField + ")",
                        before,
                        after
                ));
            }
        }

        return Optional.empty();
    }

    // ==================== 阶段 5（第 7 层与第 8 层）同源共享强不变量核验方法 ====================

    public static Optional<Mismatch> verifyAfterInstancesAndProblemsStructure(JsonNode before, JsonNode after) {
        JsonNode afterInsts = after.get("instances");
        for (int i = 0; i < afterInsts.size(); i++) {
            Optional<String> instErr = InstStateExpectation.verifyInstanceSnapshotStructureAndOrder(
                    afterInsts.get(i),
                    "after.instances[" + i + "]"
            );
            if (instErr.isPresent()) {
                return Optional.of(new Mismatch(instErr.get(), before, after));
            }
        }
        JsonNode afterProbs = after.get("problems");
        for (int i = 0; i < afterProbs.size(); i++) {
            Optional<String> probErr = ProbStateExpectation.verifyProblemSnapshotStructureAndOrder(
                    afterProbs.get(i),
                    "after.problems[" + i + "]"
            );
            if (probErr.isPresent()) {
                return Optional.of(new Mismatch(probErr.get(), before, after));
            }
        }
        return Optional.empty();
    }

    public static Optional<Mismatch> verifyAllocatedIdsMonotonicAndUnique(JsonNode before, JsonNode after) {
        JsonNode beforeAlloc = before.get("allocated_ids");
        JsonNode afterAlloc = after.get("allocated_ids");
        if (afterAlloc.size() < beforeAlloc.size()) {
            return Optional.of(new Mismatch("不变量 3 违反：allocated_ids 原有前缀被删除", before, after));
        }
        for (int i = 0; i < beforeAlloc.size(); i++) {
            if (!Objects.equals(beforeAlloc.get(i).textValue(), afterAlloc.get(i).textValue())) {
                return Optional.of(new Mismatch("不变量 3 违反：allocated_ids 原有前缀被修改", before, after));
            }
        }
        Set<String> seenAllocIds = new HashSet<>();
        for (int i = 0; i < afterAlloc.size(); i++) {
            JsonNode idNode = afterAlloc.get(i);
            if (idNode == null || !idNode.isTextual() || !seenAllocIds.add(idNode.textValue())) {
                return Optional.of(new Mismatch("不变量 3 违反：allocated_ids 存在非字符串或重复标识（违反 G3）", before, after));
            }
        }
        return Optional.empty();
    }

    public static Optional<Mismatch> verifyExistingProblemsImmutableAndStepsMonotonic(
            JsonNode before,
            JsonNode after
    ) {
        Map<ExecProblemKey, JsonNode> beforeProbsMap = new LinkedHashMap<>();
        for (JsonNode p : before.get("problems")) {
            String pEid = textOrNull(p, "execution_id");
            String pid = textOrNull(p, "problem_id");
            if (pEid != null && pid != null) {
                beforeProbsMap.put(new ExecProblemKey(pEid, pid), p);
            }
        }
        Map<ExecProblemKey, JsonNode> afterProbsMap = new HashMap<>();
        for (JsonNode p : after.get("problems")) {
            String pEid = textOrNull(p, "execution_id");
            String pid = textOrNull(p, "problem_id");
            if (pEid != null && pid != null) {
                afterProbsMap.put(new ExecProblemKey(pEid, pid), p);
            }
        }
        for (Map.Entry<ExecProblemKey, JsonNode> entry : beforeProbsMap.entrySet()) {
            JsonNode bp = entry.getValue();
            JsonNode ap = afterProbsMap.get(entry.getKey());
            if (ap == null) {
                return Optional.of(new Mismatch(
                        "不变量 3 违反：既有问题记录 (" + entry.getKey().executionId() + ", "
                                + entry.getKey().problemId() + ") 被删除（违反 R7）",
                        before,
                        after
                ));
            }
            for (String ik : IMMUTABLE_PROBLEM_KEYS) {
                if (bp.has(ik) != ap.has(ik) || (bp.has(ik) && !equalsValueAndKeyOrder(bp.get(ik), ap.get(ik)))) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：既有问题 (" + entry.getKey().executionId() + ", "
                                    + entry.getKey().problemId() + ") 的固定属性 " + ik + " 被篡改",
                            before,
                            after
                    ));
                }
            }
            JsonNode bSteps = bp.get("steps");
            JsonNode aSteps = ap.get("steps");
            if (aSteps == null || bSteps == null || aSteps.size() < bSteps.size()) {
                return Optional.of(new Mismatch(
                        "不变量 3 违反：既有问题 (" + entry.getKey().executionId() + ", "
                                + entry.getKey().problemId() + ") 的已有 steps 前缀被删除",
                        before,
                        after
                ));
            }
            for (int i = 0; i < bSteps.size(); i++) {
                if (!equalsValueAndKeyOrder(bSteps.get(i), aSteps.get(i))) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：既有问题 (" + entry.getKey().executionId() + ", "
                                    + entry.getKey().problemId() + ") 的已有 steps 前缀被篡改",
                            before,
                            after
                    ));
                }
            }
        }
        return Optional.empty();
    }

    public static Optional<Mismatch> verifyG4AndCollectRegenAncestors(
            JsonNode before,
            JsonNode after,
            Set<String> regenAncestorIdsOut
    ) {
        JsonNode beforeInsts = before.get("instances");
        JsonNode afterInsts = after.get("instances");
        if (afterInsts.size() < beforeInsts.size()) {
            return Optional.of(new Mismatch("不变量 4 违反：instances 发生了物理删除（违反 R2/R7）", before, after));
        }
        Map<String, JsonNode> afterInstById = new LinkedHashMap<>();
        for (JsonNode ai : afterInsts) {
            String iid = textOrNull(ai, "instance_id");
            if (iid == null || afterInstById.put(iid, ai) != null) {
                return Optional.of(new Mismatch("不变量 4 违反：after.instances 含空或重复 instance_id", before, after));
            }
        }
        for (int idx = 0; idx < beforeInsts.size(); idx++) {
            JsonNode bi = beforeInsts.get(idx);
            JsonNode ai = afterInsts.get(idx);
            String biId = textOrNull(bi, "instance_id");
            String aiId = textOrNull(ai, "instance_id");
            if (!Objects.equals(biId, aiId)) {
                return Optional.of(new Mismatch("不变量 4 违反：既有 instances 的物理顺序发生了改变", before, after));
            }
            if (bi.path("voided").asBoolean(false) && !equalsValueAndKeyOrder(bi, ai)) {
                return Optional.of(new Mismatch("不变量 4 违反：已作废实例 " + biId + " 在执行后被篡改", before, after));
            }
        }

        for (int idx = 0; idx < beforeInsts.size(); idx++) {
            JsonNode bi = beforeInsts.get(idx);
            JsonNode ai = afterInsts.get(idx);
            if (!bi.path("voided").asBoolean(false) && ai.path("voided").asBoolean(false)) {
                String nvId = textOrNull(ai, "instance_id");
                String vReason = textOrNull(ai, "void_reason");
                String vBy = textOrNull(ai, "voided_by");
                if (!InstRuntimeService.isPlainTextValid(vReason, false)) {
                    return Optional.of(new Mismatch(
                            "不变量 4 违反：新置作废实例 " + nvId + " 的 void_reason 非无双引号普通文本",
                            before,
                            after
                    ));
                }
                if (vBy == null || !afterInstById.containsKey(vBy)) {
                    return Optional.of(new Mismatch(
                            "不变量 4 违反：新置作废实例 " + nvId + " 缺少有效 voided_by",
                            before,
                            after
                    ));
                }
                String curPid = textOrNull(ai, "parent_instance_id");
                Set<String> visitedAnc = new HashSet<>();
                while (curPid != null && afterInstById.containsKey(curPid) && visitedAnc.add(curPid)) {
                    if (regenAncestorIdsOut != null) {
                        regenAncestorIdsOut.add(curPid);
                    }
                    curPid = textOrNull(afterInstById.get(curPid), "parent_instance_id");
                }
            }
        }
        Set<String> effectiveRegenAncestors = regenAncestorIdsOut != null ? regenAncestorIdsOut : Set.of();
        for (int idx = 0; idx < beforeInsts.size(); idx++) {
            JsonNode bi = beforeInsts.get(idx);
            JsonNode ai = afterInsts.get(idx);
            String iid = textOrNull(bi, "instance_id");
            if ("已完成".equals(textOrNull(bi, "status"))
                    && !bi.path("voided").asBoolean(false)
                    && !ai.path("voided").asBoolean(false)
                    && !effectiveRegenAncestors.contains(iid)
                    && !equalsValueAndKeyOrder(bi, ai)) {
                return Optional.of(new Mismatch(
                        "不变量 4 违反：不在重新生成祖先链上的已完成实例 " + iid + " 被修改（违反 G4）",
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    public static Optional<Mismatch> verifyG1AndG2ActiveInstanceGraph(
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeCompsOut
    ) {
        JsonNode afterInsts = after.get("instances");
        List<JsonNode> activeComps = new ArrayList<>();
        Map<String, JsonNode> activeCompMap = new LinkedHashMap<>();
        Map<String, ActiveLeafEntry> activeLeafMap = new HashMap<>();
        for (JsonNode x : afterInsts) {
            if (!x.path("voided").asBoolean(false)) {
                activeComps.add(x);
                activeCompMap.put(textOrNull(x, "instance_id"), x);
                String xEid = textOrNull(x, "execution_id");
                for (JsonNode fSnap : x.get("fields")) {
                    if ("列表".equals(textOrNull(fSnap, "quantity"))) {
                        String fStatus = textOrNull(fSnap, "status");
                        JsonNode items = fSnap.get("items");
                        if (("待处理".equals(fStatus) || "受阻".equals(fStatus) || "暂缺".equals(fStatus))
                                && items.size() > 0) {
                            return Optional.of(new Mismatch(
                                    "不变量 5 违反：实例 " + textOrNull(x, "instance_id") + " 未落地/暂缺列表字段 "
                                            + textOrNull(fSnap, "field") + " (status=" + fStatus
                                            + ") 残留非空 items（违反 G1）",
                                    before,
                                    after
                            ));
                        }
                        for (JsonNode it : items) {
                            String vk = textOrNull(it, "value_kind");
                            if ("字面量".equals(vk) || "引用".equals(vk)) {
                                activeLeafMap.put(textOrNull(it, "item_id"), new ActiveLeafEntry(xEid, it));
                            }
                        }
                    }
                }
            }
        }
        if (activeCompsOut != null) {
            activeCompsOut.addAll(activeComps);
        }

        for (JsonNode x : activeComps) {
            if (x.has("parent_instance_id")) {
                String xId = textOrNull(x, "instance_id");
                String pid = textOrNull(x, "parent_instance_id");
                String pField = textOrNull(x, "parent_field");
                JsonNode p = activeCompMap.get(pid);
                if (p == null || !Objects.equals(textOrNull(x, "execution_id"), textOrNull(p, "execution_id"))) {
                    return Optional.of(new Mismatch(
                            "不变量 5/6 违反：活跃子实例 " + xId + " 的父实例不存在、跨执行或已作废",
                            before,
                            after
                    ));
                }
                JsonNode pfSnap = findFieldByName(p.get("fields"), pField);
                if (pfSnap == null) {
                    return Optional.of(new Mismatch(
                            "不变量 5 违反：活跃子实例 " + xId + " 的 parent_field 在父实例中未找到: " + pField,
                            before,
                            after
                    ));
                }
                if ("列表".equals(textOrNull(pfSnap, "quantity"))) {
                    boolean bound = false;
                    for (JsonNode it : pfSnap.get("items")) {
                        if (xId.equals(textOrNull(it, "child_instance_id"))) {
                            bound = true;
                            break;
                        }
                    }
                    if (!bound) {
                        return Optional.of(new Mismatch(
                                "不变量 5 违反：活跃列表子实例 " + xId + " 未绑定在父列表 items 中（违反 G1）",
                                before,
                                after
                        ));
                    }
                } else {
                    JsonNode resNode = pfSnap.get("result");
                    if (resNode == null || !xId.equals(textOrNull(resNode, "child_instance_id"))) {
                        return Optional.of(new Mismatch(
                                "不变量 5 违反：活跃子实例 " + xId + " 未绑定在父单值字段 result 中",
                                before,
                                after
                        ));
                    }
                }
            }
        }

        // 不变量 6：G2 零作废引用与零作废子绑定
        for (JsonNode x : activeComps) {
            String xId = textOrNull(x, "instance_id");
            String xEid = textOrNull(x, "execution_id");
            for (JsonNode fSnap : x.get("fields")) {
                String fname = textOrNull(fSnap, "field");
                if ("列表".equals(textOrNull(fSnap, "quantity"))) {
                    for (JsonNode er : fSnap.get("items")) {
                        Optional<Mismatch> erErr = verifyActiveExtractionTarget(
                                xId, xEid, fname, er, activeCompMap, activeLeafMap, before, after
                        );
                        if (erErr.isPresent()) {
                            return erErr;
                        }
                    }
                } else if (fSnap.has("result")) {
                    Optional<Mismatch> erErr = verifyActiveExtractionTarget(
                            xId, xEid, fname, fSnap.get("result"), activeCompMap, activeLeafMap, before, after
                    );
                    if (erErr.isPresent()) {
                        return erErr;
                    }
                }
            }
        }
        return Optional.empty();
    }

    public static Optional<Mismatch> verifyInstanceCompletionAndAncestors(
            JsonNode before,
            JsonNode after,
            boolean forbidNewlyCompleted,
            boolean requireRegenAncestorsInProgress,
            Set<String> regenAncestorIds,
            String capability
    ) {
        return verifyInstanceCompletionAndAncestors(
                before,
                after,
                forbidNewlyCompleted,
                requireRegenAncestorsInProgress,
                regenAncestorIds,
                capability,
                false
        );
    }

    public static Optional<Mismatch> verifyInstanceCompletionAndAncestors(
            JsonNode before,
            JsonNode after,
            boolean forbidNewlyCompleted,
            boolean requireRegenAncestorsInProgress,
            Set<String> regenAncestorIds,
            String capability,
            boolean allowMissingTempInNewlyCompleted
    ) {
        Map<String, JsonNode> beforeInstById = new LinkedHashMap<>();
        for (JsonNode bi : before.get("instances")) {
            String biId = textOrNull(bi, "instance_id");
            if (biId != null) {
                beforeInstById.put(biId, bi);
            }
        }

        List<JsonNode> activeComps = new ArrayList<>();
        Map<String, JsonNode> activeCompMap = new LinkedHashMap<>();
        for (JsonNode x : after.get("instances")) {
            if (!x.path("voided").asBoolean(false)) {
                activeComps.add(x);
                activeCompMap.put(textOrNull(x, "instance_id"), x);
            }
        }

        Set<String> effectiveRegenAncestors = regenAncestorIds != null ? regenAncestorIds : Set.of();
        if (forbidNewlyCompleted) {
            for (JsonNode x : activeComps) {
                String xId = textOrNull(x, "instance_id");
                JsonNode bPrev = beforeInstById.get(xId);
                boolean wasCompleted = (bPrev != null && "已完成".equals(textOrNull(bPrev, "status")));
                if ("已完成".equals(textOrNull(x, "status")) && !wasCompleted) {
                    return Optional.of(new Mismatch(
                            "不变量 7 违反：第 7 层非还原检查单元 " + capability + " 将实例 " + xId + " 新置为 '已完成'",
                            before,
                            after
                    ));
                }
                if (requireRegenAncestorsInProgress
                        && effectiveRegenAncestors.contains(xId)
                        && !"处理中".equals(textOrNull(x, "status"))) {
                    return Optional.of(new Mismatch(
                            "不变量 7 违反：" + capability + " 重建祖先链上的实例 " + xId + " 未保持 '处理中'",
                            before,
                            after
                    ));
                }
            }
        }

        Map<String, List<JsonNode>> activeChildrenByParent = new HashMap<>();
        for (JsonNode x : activeComps) {
            if (x.has("parent_instance_id")) {
                activeChildrenByParent
                        .computeIfAbsent(textOrNull(x, "parent_instance_id"), k -> new ArrayList<>())
                        .add(x);
            }
        }
        for (JsonNode x : activeComps) {
            String xId = textOrNull(x, "instance_id");
            if ("已完成".equals(textOrNull(x, "status"))) {
                JsonNode bPrev = beforeInstById.get(xId);
                boolean newlyCompleted = (bPrev == null || !"已完成".equals(textOrNull(bPrev, "status")));
                if (newlyCompleted) {
                    for (JsonNode f : x.get("fields")) {
                        String fSt = textOrNull(f, "status");
                        boolean fieldAllowed = allowMissingTempInNewlyCompleted
                                ? ("已确认".equals(fSt) || "暂缺".equals(fSt))
                                : "已确认".equals(fSt);
                        if (!fieldAllowed) {
                            return Optional.of(new Mismatch(
                                    "不变量 7 违反：新变为 '已完成' 的实例 " + xId + " 含非法字段状态 ("
                                            + textOrNull(f, "field") + "=" + fSt + ")",
                                    before,
                                    after
                            ));
                        }
                    }
                    for (JsonNode ch : activeChildrenByParent.getOrDefault(xId, List.of())) {
                        if (!"已完成".equals(textOrNull(ch, "status"))) {
                            return Optional.of(new Mismatch(
                                    "不变量 7 违反：新变为 '已完成' 的实例 " + xId + " 存在未完成活跃子实例 "
                                            + textOrNull(ch, "instance_id"),
                                    before,
                                    after
                            ));
                        }
                    }
                }
            } else {
                String curPid = textOrNull(x, "parent_instance_id");
                Set<String> visitedAnc = new HashSet<>();
                while (curPid != null && activeCompMap.containsKey(curPid) && visitedAnc.add(curPid)) {
                    JsonNode anc = activeCompMap.get(curPid);
                    JsonNode bAnc = beforeInstById.get(curPid);
                    boolean ancNewlyCompleted = (bAnc == null || !"已完成".equals(textOrNull(bAnc, "status")));
                    if ("已完成".equals(textOrNull(anc, "status")) && ancNewlyCompleted) {
                        return Optional.of(new Mismatch(
                                "不变量 7 违反：子实例 " + xId + " 尚处 '处理中'，其祖先 " + curPid + " 却被置为 '已完成'",
                                before,
                                after
                        ));
                    }
                    curPid = textOrNull(anc, "parent_instance_id");
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Mismatch> verifyActiveExtractionTarget(
            String hostInstId,
            String hostExecId,
            String fieldName,
            JsonNode er,
            Map<String, JsonNode> activeCompMap,
            Map<String, ActiveLeafEntry> activeLeafMap,
            JsonNode before,
            JsonNode after
    ) {
        String vk = textOrNull(er, "value_kind");
        if ("下层实例".equals(vk) || "定义数据".equals(vk)) {
            String cid = textOrNull(er, "child_instance_id");
            JsonNode child = activeCompMap.get(cid);
            if (child == null || !hostExecId.equals(textOrNull(child, "execution_id"))) {
                return Optional.of(new Mismatch(
                        "不变量 6 违反：活跃实例 " + hostInstId + " 字段 " + fieldName
                                + " 指向不存在、跨执行或已作废子实例 " + cid,
                        before,
                        after
                ));
            }
        } else if ("引用".equals(vk)) {
            String rid = textOrNull(er, "ref_target_id");
            if (!verifyActiveRefChain(hostExecId, rid, activeCompMap, activeLeafMap, new HashSet<>())) {
                return Optional.of(new Mismatch(
                        "不变量 6 违反：活跃实例 " + hostInstId + " 字段 " + fieldName
                                + " 持有作废或断裂引用 " + rid + "（违反 G2）",
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    private static boolean verifyActiveRefChain(
            String executionId,
            String refTargetId,
            Map<String, JsonNode> activeCompMap,
            Map<String, ActiveLeafEntry> activeLeafMap,
            Set<String> seen
    ) {
        if (refTargetId == null || !seen.add(refTargetId)) {
            return false;
        }
        JsonNode comp = activeCompMap.get(refTargetId);
        if (comp != null) {
            return executionId.equals(textOrNull(comp, "execution_id")) && comp.has("item_seq");
        }
        ActiveLeafEntry leaf = activeLeafMap.get(refTargetId);
        if (leaf != null) {
            if (!executionId.equals(leaf.executionId())) {
                return false;
            }
            if ("引用".equals(textOrNull(leaf.itemNode(), "value_kind"))) {
                return verifyActiveRefChain(
                        executionId,
                        textOrNull(leaf.itemNode(), "ref_target_id"),
                        activeCompMap,
                        activeLeafMap,
                        seen
                );
            }
            return true;
        }
        return false;
    }

    private static Optional<String> verifyExecutionSummaryStructureAndOrder(JsonNode ex, String label) {
        if (ex == null || !ex.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        List<String> actual = actualFieldNames(ex);
        for (String req : EXECUTION_SUMMARY_REQUIRED) {
            if (!ex.has(req)) {
                return Optional.of(label + " 缺少必填键: " + req);
            }
        }
        int lastIdx = -1;
        for (String k : actual) {
            int orderIdx = EXECUTION_SUMMARY_ORDER.indexOf(k);
            if (orderIdx < 0) {
                return Optional.of(label + " 含未允许的键: " + k);
            }
            if (orderIdx <= lastIdx) {
                return Optional.of(label + " 键序不合规范: " + actual);
            }
            lastIdx = orderIdx;
        }
        String eid = textOrNull(ex, "execution_id");
        String rid = textOrNull(ex, "root_instance_id");
        String stage = textOrNull(ex, "stage");
        String entryType = textOrNull(ex, "entry_type");
        String statusText = textOrNull(ex, "status");
        if (eid == null || rid == null || stage == null || entryType == null || statusText == null) {
            return Optional.of(label + " 基础字段必须是字符串");
        }
        ExecutionStatus st;
        try {
            st = ExecutionStatus.fromLabel(statusText);
        } catch (IllegalArgumentException e) {
            return Optional.of(label + " status 取值不合法: " + statusText);
        }
        if (st == ExecutionStatus.ENDED) {
            String outcomeText = textOrNull(ex, "outcome");
            if (outcomeText == null) {
                return Optional.of(label + " status 为已结束时必须携带 outcome");
            }
            try {
                ExecutionOutcome.fromLabel(outcomeText);
            } catch (IllegalArgumentException e) {
                return Optional.of(label + " outcome 取值不合法: " + outcomeText);
            }
        } else if (ex.has("outcome")) {
            return Optional.of(label + " status 非已结束时不得携带 outcome");
        }
        if (ex.has("superseded_by") && textOrNull(ex, "superseded_by") == null) {
            return Optional.of(label + " superseded_by 必须是字符串");
        }
        return Optional.empty();
    }

    private static JsonNode findFieldByName(JsonNode fieldsArr, String fieldName) {
        if (fieldsArr == null || !fieldsArr.isArray() || fieldName == null) {
            return null;
        }
        for (JsonNode f : fieldsArr) {
            if (fieldName.equals(textOrNull(f, "field"))) {
                return f;
            }
        }
        return null;
    }

    public static List<String> actualFieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    public static String textOrNull(JsonNode obj, String key) {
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
        if (child != null && child.isIntegralNumber() && child.canConvertToInt() && child.intValue() >= 1) {
            return child.intValue();
        }
        return null;
    }

    public static boolean equalsValueAndKeyOrder(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return a == b;
        }
        return JsonResultComparator.equalsStrict(a, b)
                && CanonicalJsonPrinter.printJsonNode(a).equals(CanonicalJsonPrinter.printJsonNode(b));
    }

    public static Optional<Mismatch> compare(String summary, JsonNode expected, JsonNode actual) {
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
}
