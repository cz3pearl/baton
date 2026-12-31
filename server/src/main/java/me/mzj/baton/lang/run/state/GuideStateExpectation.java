package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.run.InstanceRenderContext;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.state.RunStateExpectation.Mismatch;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
import me.mzj.baton.lang.unit.RunAnnotationRepository;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 步骤 6.2–6.3 第 D 级运行态（{@code unit.guide_question}、{@code unit.impact_scope}、
 * {@code run.answer_local}、{@code run.mark_missing_temp}、{@code run.answer_with_impact}）
 * 后状态 11 项强不变量与响应规范键序核验器
 * （实现 {@link PostStateVerifier}，严格对齐 {@code docs/tests/README.md} 第三节第 9/10 小节及
 * {@code reference_unit.py#verify_stage5_invariants}、{@code reference_run.py#verify_post_state}）。
 */
public final class GuideStateExpectation implements PostStateVerifier {

    /** 第 D 级通用状态快照附件名（同时兼容第 7 层 {@code unit.state} 与第 8 层 {@code run.state}）。 */
    public static final String STATE_ATTACHMENT = "guide.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    public static final List<String> TOP_STATE_KEYS = List.of(
            "library",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems",
            "unassigned",
            "annotations",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private static final List<String> GUIDE_QUESTION_EXTRACT_OK_KEYS = List.of(
            "execution_id",
            "problem_id",
            "asking_instance_id",
            "asking_position",
            "asking_field",
            "fill_mode",
            "asked_questions",
            "question"
    );

    private static final List<String> GUIDE_QUESTION_SELECT_OK_KEYS = List.of(
            "execution_id",
            "problem_id",
            "asking_instance_id",
            "asking_position",
            "asking_field",
            "fill_mode",
            "asked_questions",
            "question",
            "options"
    );

    private static final List<String> IMPACT_SCOPE_OK_KEYS = List.of(
            "annotation",
            "propagate",
            "regen_start_instance_id",
            "regen_start_position"
    );

    private static final List<String> RUN_ANSWER_LOCAL_OK_KEYS = List.of(
            "execution",
            "annotation",
            "root_instance_id",
            "rendered_root",
            "instances",
            "problems",
            "unassigned",
            "annotations"
    );

    private static final List<String> RUN_MARK_MISSING_TEMP_OK_KEYS = List.of(
            "execution",
            "problem",
            "missing_fields",
            "deferred_checks",
            "root_instance_id",
            "rendered_root",
            "instances",
            "problems",
            "unassigned",
            "annotations"
    );

    private static final List<String> RUN_CONFIRM_MISSING_TEMP_OK_KEYS = List.of(
            "execution",
            "decision",
            "confirmed_missing_fields",
            "confirmed_deferred_checks",
            "root_instance_id",
            "rendered_root",
            "instances",
            "problems",
            "unassigned",
            "annotations"
    );

    private static final List<String> ANNOTATION_EXPORT_ORDER = List.of(
            "annotation_id",
            "annotation_no",
            "execution_id",
            "asking_instance_id",
            "asking_position",
            "asking_field",
            "problem_id",
            "material_doc",
            "question_text",
            "impact_status",
            "target_instance_id",
            "target_position",
            "evidence_positions",
            "impact_reason",
            "regen_start_instance_id",
            "new_start_instance_id"
    );

    private static final Set<String> ANNOTATION_EXPORT_REQUIRED = Set.of(
            "annotation_id",
            "annotation_no",
            "execution_id",
            "asking_instance_id",
            "asking_position",
            "asking_field",
            "problem_id",
            "material_doc",
            "question_text",
            "impact_status"
    );

    private static final List<String> GUIDE_QUESTION_READ_ONLY_SLICES = List.of(
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems",
            "unassigned",
            "annotations"
    );

    private static final List<String> IMPACT_SCOPE_READ_ONLY_SLICES = List.of(
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems",
            "unassigned"
    );

    private static final List<String> CONFIRM_MISSING_TEMP_READ_ONLY_SLICES = List.of(
            "allocated_ids",
            "material_docs",
            "problems",
            "unassigned",
            "annotations",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private record ExecAnnKey(String executionId, int annotationNo) {
    }

    private record ExecDocKey(String executionId, int docNo) {
    }

    private record ExecProbKey(String executionId, String problemId) {
    }

    private final String capability;

    public GuideStateExpectation(String capability) {
        this.capability = Objects.requireNonNull(capability, "capability");
    }

    public static GuideStateExpectation forCapability(String capability) {
        return new GuideStateExpectation(capability);
    }

    public String expectedAttachmentKey() {
        return UnitErrorCode.CAP_GUIDE_QUESTION.equals(capability)
                || UnitErrorCode.CAP_IMPACT_SCOPE.equals(capability)
                ? UnitStateExpectation.STATE_ATTACHMENT
                : RunStateExpectation.STATE_ATTACHMENT;
    }

    @Override
    public Optional<PostStateMismatch> verify(
            JsonNode input,
            JsonNode actualResponse,
            Map<String, JsonNode> attachments
    ) {
        String primaryKey = expectedAttachmentKey();
        JsonNode states = null;
        if (attachments != null) {
            states = attachments.get(primaryKey);
            if (states == null) {
                states = attachments.get(STATE_ATTACHMENT);
            }
        }
        if (states == null) {
            return Optional.of(new PostStateMismatch(
                    "能力没有挂上操作前后的第 D 级运行态状态快照 (" + primaryKey + ")",
                    "<无>",
                    "<无>"
            ));
        }
        return verify(capability, input, actualResponse, states.get("before"), states.get("after"))
                .map(m -> new PostStateMismatch(
                        m.summary(),
                        JsonResultComparator.formatJson(m.expectedState()),
                        JsonResultComparator.formatJson(m.actualState())
                ));
    }

    public static Optional<Mismatch> verify(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        boolean isLayer8;
        if (UnitErrorCode.CAP_GUIDE_QUESTION.equals(capability)
                || UnitErrorCode.CAP_IMPACT_SCOPE.equals(capability)) {
            isLayer8 = false;
        } else if (RunErrorCode.CAP_ANSWER_LOCAL.equals(capability)
                || RunErrorCode.CAP_ANSWER_WITH_IMPACT.equals(capability)
                || RunErrorCode.CAP_MARK_MISSING_TEMP.equals(capability)
                || RunErrorCode.CAP_CONFIRM_MISSING_TEMP.equals(capability)) {
            isLayer8 = true;
        } else {
            return Optional.of(new Mismatch("第 D 级后状态核对尚未支持: " + capability, before, after));
        }

        if (before == null || after == null || !before.isObject() || !after.isObject()) {
            return Optional.of(new Mismatch("操作前后状态快照缺失或非对象", before, after));
        }
        if (!TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(before))
                || !TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(after))) {
            return Optional.of(new Mismatch(
                    "第 D 级状态快照顶层规范键序须为 " + TOP_STATE_KEYS,
                    before,
                    after
            ));
        }
        for (String key : TOP_STATE_KEYS) {
            if ("library".equals(key)) {
                if (!before.get(key).isObject() || !after.get(key).isObject()) {
                    return Optional.of(new Mismatch("状态快照中的 library 须为对象", before, after));
                }
            } else {
                if (!before.get(key).isArray() || !after.get(key).isArray()) {
                    return Optional.of(new Mismatch("状态快照中的 " + key + " 须为数组", before, after));
                }
            }
        }

        // ==================== 不变量 1：只读配置守恒 ====================
        if (!RunStateExpectation.equalsValueAndKeyOrder(before.get("library"), after.get("library"))) {
            return RunStateExpectation.compare("不变量 1 违反：能力修改了 library 类型库状态", before, after);
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(before.get("model_instances"), after.get("model_instances"))) {
            return RunStateExpectation.compare("不变量 1 违反：能力修改了 model_instances 模型配置状态", before, after);
        }

        if (response == null || !response.isObject()) {
            return Optional.of(new Mismatch("能力响应缺失或非对象", before, after));
        }

        // ==================== 不变量 2：错误码白名单、非调用期错误零副作用与调用期 AI 失败留痕 ====================
        boolean isErrorResponse = response.has("error");
        boolean isInvocationAiError = false;
        String errText;
        if (isErrorResponse) {
            if (!List.of("error").equals(RunStateExpectation.actualFieldNames(response))
                    || !response.get("error").isTextual()) {
                return Optional.of(new Mismatch("错误响应顶层结构或键不合规范", before, after));
            }
            errText = response.get("error").textValue();
            if (!isLayer8) {
                UnitErrorCode parsed;
                try {
                    parsed = UnitErrorCode.valueOf(errText);
                } catch (IllegalArgumentException ex) {
                    return Optional.of(new Mismatch("不变量 2 违反：错误响应返回了未知错误码: " + errText, before, after));
                }
                if (!UnitErrorCode.allowedForCapability(capability).contains(parsed)) {
                    return Optional.of(new Mismatch(
                            "不变量 2 违反：错误码 " + errText + " 不在能力 " + capability + " 的允许白名单内",
                            before,
                            after
                    ));
                }
                isInvocationAiError = parsed.isInvocationAiError();
            } else {
                RunErrorCode parsed;
                try {
                    parsed = RunErrorCode.valueOf(errText);
                } catch (IllegalArgumentException ex) {
                    return Optional.of(new Mismatch("不变量 2 违反：错误响应返回了未知错误码: " + errText, before, after));
                }
                if (!RunErrorCode.allowedForCapability(capability).contains(parsed)) {
                    return Optional.of(new Mismatch(
                            "不变量 2 违反：错误码 " + errText + " 不在能力 " + capability + " 的允许白名单内",
                            before,
                            after
                    ));
                }
                isInvocationAiError = parsed.isInvocationAiError();
            }

            if (!isInvocationAiError) {
                return RunStateExpectation.compare(
                        "不变量 2 违反：非 AI 调用期报错 (" + errText + ") 后状态未回滚至 before",
                        before,
                        after
                );
            }

            JsonNode bLogs = before.get("ai_call_logs");
            JsonNode aLogs = after.get("ai_call_logs");
            if (aLogs.size() <= bLogs.size()) {
                return Optional.of(new Mismatch(
                        "不变量 2 违反：调用期 AI 报错 (" + errText + ") 未在 after.ai_call_logs 末尾追加 FAILED 留痕",
                        before,
                        after
                ));
            }
            JsonNode lastLog = aLogs.get(aLogs.size() - 1);
            if (!"FAILED".equals(RunStateExpectation.textOrNull(lastLog, "status"))) {
                return Optional.of(new Mismatch(
                        "不变量 2 违反：调用期 AI 报错 (" + errText + ") 的末尾 ai_call_log 状态须为 FAILED",
                        before,
                        after
                ));
            }
            String lastErrMsg = RunStateExpectation.textOrNull(lastLog, "error_message");
            if ("AI_OUTPUT_INVALID".equals(errText) && !"AI_OUTPUT_INVALID".equals(lastErrMsg)) {
                return Optional.of(new Mismatch(
                        "不变量 2 违反：AI_OUTPUT_INVALID 末尾日志 error_message 须为 \"AI_OUTPUT_INVALID\"，实际为 "
                                + lastErrMsg,
                        before,
                        after
                ));
            }
            if ("FAKE_AI_NO_MATCH".equals(errText) && !"FAKE_AI_NO_MATCH".equals(lastErrMsg)) {
                return Optional.of(new Mismatch(
                        "不变量 2 违反：FAKE_AI_NO_MATCH 末尾日志 error_message 须为 \"FAKE_AI_NO_MATCH\"，实际为 "
                                + lastErrMsg,
                        before,
                        after
                ));
            }
            if ("AI_INVOCATION_FAILED".equals(errText) && (lastErrMsg == null || lastErrMsg.isBlank())) {
                return Optional.of(new Mismatch(
                        "不变量 2 违反：AI_INVOCATION_FAILED 末尾日志 error_message 必须非空",
                        before,
                        after
                ));
            }

            // 调用期 AI 错误时 annotations 亦必须保持不变（注解在第一/二阶段收敛后才写入）
            if (!RunStateExpectation.equalsValueAndKeyOrder(before.get("annotations"), after.get("annotations"))) {
                return RunStateExpectation.compare(
                        "不变量 2/3 违反：报错返回 (" + errText + ") 时 annotations 未回滚",
                        before,
                        after
                );
            }
        } else {
            if (!List.of("ok").equals(RunStateExpectation.actualFieldNames(response))
                    || response.get("ok") == null
                    || !response.get("ok").isObject()) {
                return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"] 且取值为对象", before, after));
            }
        }

        // unit.guide_question 只写 AI 账本，七类业务表完全只读守恒
        if (UnitErrorCode.CAP_GUIDE_QUESTION.equals(capability)) {
            for (String roKey : GUIDE_QUESTION_READ_ONLY_SLICES) {
                if (!RunStateExpectation.equalsValueAndKeyOrder(before.get(roKey), after.get(roKey))) {
                    return RunStateExpectation.compare(
                            "不变量 1/2 违反：unit.guide_question 修改了业务运行表 " + roKey,
                            before,
                            after
                    );
                }
            }
        }

        // unit.impact_scope 除 annotations 与 AI 账本外，其余六类业务表完全只读守恒
        if (UnitErrorCode.CAP_IMPACT_SCOPE.equals(capability)) {
            for (String roKey : IMPACT_SCOPE_READ_ONLY_SLICES) {
                if (!RunStateExpectation.equalsValueAndKeyOrder(before.get(roKey), after.get(roKey))) {
                    return RunStateExpectation.compare(
                            "不变量 3 违反：第 7 层能力 unit.impact_scope 修改了只读运行表 " + roKey,
                            before,
                            after
                    );
                }
            }
        }

        // run.confirm_missing_temp 正常返回 ok 时，除 executions 与（确认完成时的）instances 外，其余 8 类切片完全只读守恒
        if (!isErrorResponse && RunErrorCode.CAP_CONFIRM_MISSING_TEMP.equals(capability)) {
            for (String roKey : CONFIRM_MISSING_TEMP_READ_ONLY_SLICES) {
                if (!RunStateExpectation.equalsValueAndKeyOrder(before.get(roKey), after.get(roKey))) {
                    return RunStateExpectation.compare(
                            "不变量 3 违反：run.confirm_missing_temp 修改了只读运行表 " + roKey,
                            before,
                            after
                    );
                }
            }
        }

        // ==================== 不变量 3：单调追加与不可篡改守恒（R1、R4、R7、G3） ====================
        Optional<Mismatch> allocErr = RunStateExpectation.verifyAllocatedIdsMonotonicAndUnique(before, after);
        if (allocErr.isPresent()) {
            return allocErr;
        }

        if (!isLayer8) {
            if (!RunStateExpectation.equalsValueAndKeyOrder(before.get("executions"), after.get("executions"))) {
                return RunStateExpectation.compare(
                        "不变量 3 违反：第 7 层能力 " + capability + " 修改了 executions",
                        before,
                        after
                );
            }
            if (!RunStateExpectation.equalsValueAndKeyOrder(before.get("material_docs"), after.get("material_docs"))) {
                return RunStateExpectation.compare(
                        "不变量 3 违反：第 7 层能力 " + capability + " 修改了 material_docs",
                        before,
                        after
                );
            }
        } else {
            Optional<Mismatch> docErr = ReconStateExpectation.verifyLayer8MaterialDocsMonotonic(before, after);
            if (docErr.isPresent()) {
                return docErr;
            }
        }

        Optional<Mismatch> structErr = RunStateExpectation.verifyAfterInstancesAndProblemsStructure(before, after);
        if (structErr.isPresent()) {
            return structErr;
        }

        Optional<Mismatch> probImmErr = ReconStateExpectation.verifyProblemsMonotonicAndResolvedOutcomesImmutable(
                before, after
        );
        if (probImmErr.isPresent()) {
            return probImmErr;
        }

        Optional<Mismatch> unaMonoErr = ReconStateExpectation.verifyUnassignedPrefixMonotonic(before, after);
        if (unaMonoErr.isPresent()) {
            return unaMonoErr;
        }

        Optional<Mismatch> aiLedgerErr = UnitStateExpectation.verifyAiCacheAndLogsMonotonicAndCoupled(before, after);
        if (aiLedgerErr.isPresent()) {
            return aiLedgerErr;
        }

        Optional<Mismatch> annMonoErr = verifyAnnotationsMonotonicAndSelfConsistent(
                capability, isErrorResponse, before, after
        );
        if (annMonoErr.isPresent()) {
            return annMonoErr;
        }

        // ==================== 不变量 4：G4 不可变与作废留痕守恒 ====================
        Set<String> regenAncestorIds = new HashSet<>();
        Optional<Mismatch> g4Err = RunStateExpectation.verifyG4AndCollectRegenAncestors(
                before, after, regenAncestorIds
        );
        if (g4Err.isPresent()) {
            return g4Err;
        }

        // ==================== 不变量 5 & 6：G1 未落地/暂缺列表零脏项、活跃树结构联动与 G2 零作废引用 ====================
        List<JsonNode> activeComps = new ArrayList<>();
        Optional<Mismatch> g1g2Err = RunStateExpectation.verifyG1AndG2ActiveInstanceGraph(before, after, activeComps);
        if (g1g2Err.isPresent()) {
            return g1g2Err;
        }
        Optional<Mismatch> inv5ExtraErr = ReconStateExpectation.verifyActiveGraphAndProblemFieldLinkage(
                before, after, activeComps
        );
        if (inv5ExtraErr.isPresent()) {
            return inv5ExtraErr;
        }

        // ==================== 不变量 7：实例完成与祖先联动守恒 ====================
        boolean isConfirmMissingComplete = !isErrorResponse
                && RunErrorCode.CAP_CONFIRM_MISSING_TEMP.equals(capability)
                && "确认完成".equals(RunStateExpectation.textOrNull(response.get("ok"), "decision"));
        Optional<Mismatch> inv7Err = ReconStateExpectation.verifyInstanceCompletion58(
                before, after, activeComps, regenAncestorIds, capability, isConfirmMissingComplete
        );
        if (inv7Err.isPresent()) {
            return inv7Err;
        }
        if (!isErrorResponse && RunErrorCode.CAP_CONFIRM_MISSING_TEMP.equals(capability)) {
            Optional<Mismatch> confirmInv7Err = verifyConfirmMissingTempInvariant7(
                    input, response.get("ok"), before, after, activeComps
            );
            if (confirmInv7Err.isPresent()) {
                return confirmInv7Err;
            }
        }

        // ==================== 不变量 10（前半段）：after.unassigned 跨表自洽核验 ====================
        Optional<Mismatch> unaSelfErr = ReconStateExpectation.verifyAfterUnassignedSelfConsistency(before, after);
        if (unaSelfErr.isPresent()) {
            return unaSelfErr;
        }

        // ==================== 不变量 11（前半段）：活跃树上任意 '暂缺' 字段结构守恒 ====================
        Optional<Mismatch> inv11StructErr = verifyActiveMissingTempFieldStructure(before, after, activeComps);
        if (inv11StructErr.isPresent()) {
            return inv11StructErr;
        }

        if (isErrorResponse) {
            if (isLayer8 && input != null && input.isObject()) {
                String targetEidOnErr = RunStateExpectation.textOrNull(input, "execution_id");
                if (targetEidOnErr != null) {
                    Optional<Mismatch> nonTargetErr = ReconStateExpectation.verifyNonTargetExecutionsUnchanged(
                            before, after, targetEidOnErr
                    );
                    if (nonTargetErr.isPresent()) {
                        return nonTargetErr;
                    }
                }
            }
            return Optional.empty();
        }

        JsonNode ok = response.get("ok");
        if (UnitErrorCode.CAP_GUIDE_QUESTION.equals(capability)) {
            return verifyGuideQuestionOk(input, ok, before, after, activeComps);
        }
        if (UnitErrorCode.CAP_IMPACT_SCOPE.equals(capability)) {
            return verifyImpactScopeOk(input, ok, before, after);
        }
        return verifyLayer8GuideRunOkAndConvergence(capability, input, ok, before, after, activeComps);
    }

    // =========================================================================
    // 不变量 3 & 9：after.annotations 单调性、跨表自洽性与规范键序核对
    // =========================================================================

    private static Optional<Mismatch> verifyAnnotationsMonotonicAndSelfConsistent(
            String capability,
            boolean isErrorResponse,
            JsonNode before,
            JsonNode after
    ) {
        JsonNode bAnns = before.get("annotations");
        JsonNode aAnns = after.get("annotations");

        if (!isErrorResponse) {
            Map<ExecAnnKey, JsonNode> bAnnMap = new LinkedHashMap<>();
            for (JsonNode ba : bAnns) {
                String eid = RunStateExpectation.textOrNull(ba, "execution_id");
                Integer no = ReconStateExpectation.positiveIntOrNull(ba, "annotation_no");
                if (eid != null && no != null) {
                    bAnnMap.put(new ExecAnnKey(eid, no), ba);
                }
            }
            Map<ExecAnnKey, JsonNode> aAnnMap = new HashMap<>();
            for (JsonNode aa : aAnns) {
                String eid = RunStateExpectation.textOrNull(aa, "execution_id");
                Integer no = ReconStateExpectation.positiveIntOrNull(aa, "annotation_no");
                if (eid != null && no != null) {
                    aAnnMap.put(new ExecAnnKey(eid, no), aa);
                }
            }
            for (Map.Entry<ExecAnnKey, JsonNode> entry : bAnnMap.entrySet()) {
                JsonNode afterAnn = aAnnMap.get(entry.getKey());
                if (afterAnn == null || !RunStateExpectation.equalsValueAndKeyOrder(entry.getValue(), afterAnn)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：既有人工注解 (" + entry.getKey().executionId()
                                    + ", annotation_no=" + entry.getKey().annotationNo() + ") 被修改或删除（违反 R7）",
                            before,
                            after
                    ));
                }
            }
            if (UnitErrorCode.CAP_GUIDE_QUESTION.equals(capability)
                    || RunErrorCode.CAP_MARK_MISSING_TEMP.equals(capability)
                    || RunErrorCode.CAP_CONFIRM_MISSING_TEMP.equals(capability)) {
                if (!RunStateExpectation.equalsValueAndKeyOrder(bAnns, aAnns)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：" + capability + " 不应新增或修改 annotations",
                            before,
                            after
                    ));
                }
            } else if (UnitErrorCode.CAP_IMPACT_SCOPE.equals(capability)
                    || RunErrorCode.CAP_ANSWER_LOCAL.equals(capability)
                    || RunErrorCode.CAP_ANSWER_WITH_IMPACT.equals(capability)) {
                if (aAnns.size() != bAnns.size() + 1) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：" + capability + " 成功返回应恰好新增 1 条人工注解（before="
                                    + bAnns.size() + ", after=" + aAnns.size() + "）",
                            before,
                            after
                    ));
                }
            }
        }

        // after.annotations 全记录跨表自洽与规范键序核对
        Map<String, String> execStatusById = new HashMap<>();
        for (JsonNode ex : after.get("executions")) {
            String eid = RunStateExpectation.textOrNull(ex, "execution_id");
            String st = RunStateExpectation.textOrNull(ex, "status");
            if (eid != null && st != null) {
                execStatusById.put(eid, st);
            }
        }

        Map<ExecDocKey, JsonNode> docByKey = new HashMap<>();
        for (JsonNode d : after.get("material_docs")) {
            String deid = RunStateExpectation.textOrNull(d, "execution_id");
            Integer dno = ReconStateExpectation.positiveIntOrNull(d, "doc_no");
            if (deid != null && dno != null) {
                docByKey.put(new ExecDocKey(deid, dno), d);
            }
        }

        Map<String, JsonNode> compInstById = new LinkedHashMap<>();
        for (JsonNode inst : after.get("instances")) {
            String iid = RunStateExpectation.textOrNull(inst, "instance_id");
            if (iid != null && "COMPOSITE".equals(RunStateExpectation.textOrNull(inst, "node_kind"))) {
                compInstById.put(iid, inst);
            }
        }

        Set<ExecProbKey> probKeys = new HashSet<>();
        for (JsonNode p : after.get("problems")) {
            String peid = RunStateExpectation.textOrNull(p, "execution_id");
            String pid = RunStateExpectation.textOrNull(p, "problem_id");
            if (peid != null && pid != null) {
                probKeys.add(new ExecProbKey(peid, pid));
            }
        }

        Map<String, Integer> noByExec = new HashMap<>();
        Set<ExecDocKey> seenExecDocs = new HashSet<>();

        for (int i = 0; i < aAnns.size(); i++) {
            JsonNode a = aAnns.get(i);
            String label = "after.annotations[" + i + "]";
            if (a == null || !a.isObject()) {
                return Optional.of(new Mismatch("不变量 3/9 违反：" + label + " 必须是对象", before, after));
            }
            Optional<String> ordErr = UnitStateExpectation.verifyOrderedKeys(
                    a, ANNOTATION_EXPORT_ORDER, ANNOTATION_EXPORT_REQUIRED, label
            );
            if (ordErr.isPresent()) {
                return Optional.of(new Mismatch("不变量 3/9 违反：" + ordErr.get(), before, after));
            }

            String eid = RunStateExpectation.textOrNull(a, "execution_id");
            String exStatus = execStatusById.get(eid);
            if (exStatus == null
                    || ExecutionStatus.CREATED.label().equals(exStatus)
                    || ExecutionStatus.PLANNED.label().equals(exStatus)) {
                return Optional.of(new Mismatch(
                        "不变量 5 违反：" + label + " 归属不存在或未启动执行: " + eid,
                        before,
                        after
                ));
            }

            int expNo = noByExec.getOrDefault(eid, 0) + 1;
            Integer actualNo = ReconStateExpectation.positiveIntOrNull(a, "annotation_no");
            String actualAid = RunStateExpectation.textOrNull(a, "annotation_id");
            if (actualNo == null || actualNo != expNo || !("a" + expNo).equals(actualAid)) {
                return Optional.of(new Mismatch(
                        "不变量 3/9 违反：" + label + " 的 annotation_no / annotation_id 未从 1 连续递增",
                        before,
                        after
                ));
            }
            noByExec.put(eid, expNo);

            String askIid = RunStateExpectation.textOrNull(a, "asking_instance_id");
            JsonNode askInst = compInstById.get(askIid);
            String askType = askInst != null ? RunStateExpectation.textOrNull(askInst, "type") : null;
            if (askInst == null
                    || !Objects.equals(eid, RunStateExpectation.textOrNull(askInst, "execution_id"))
                    || askType == null
                    || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(askType)
                    || !Objects.equals(
                            RunStateExpectation.textOrNull(askInst, "position"),
                            RunStateExpectation.textOrNull(a, "asking_position")
                    )) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 的 asking_instance_id 或 asking_position 不合法",
                        before,
                        after
                ));
            }

            String af = RunStateExpectation.textOrNull(a, "asking_field");
            if (af == null
                    || af.length() > RunAnnotationRepository.MAX_ASKING_FIELD_IDENT_LENGTH
                    || ReconStateExpectation.findFieldNode(askInst, af) == null) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".asking_field 非提问实例声明字段: " + af,
                        before,
                        after
                ));
            }

            String pid = RunStateExpectation.textOrNull(a, "problem_id");
            if (!probKeys.contains(new ExecProbKey(eid, pid))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".problem_id 在同执行中不存在: " + pid,
                        before,
                        after
                ));
            }

            String mdocText = RunStateExpectation.textOrNull(a, "material_doc");
            MaterialPosition mdocMp;
            try {
                mdocMp = MaterialPosition.parse(mdocText);
            } catch (LexException ex) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + ".material_doc 词法不合法", before, after));
            }
            if (mdocMp.hasRange()) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + ".material_doc 必须是整份文档位置", before, after));
            }
            ExecDocKey docKey = new ExecDocKey(eid, mdocMp.doc());
            JsonNode docNode = docByKey.get(docKey);
            if (docNode == null
                    || !"用户补充".equals(RunStateExpectation.textOrNull(docNode, "source"))
                    || !seenExecDocs.add(docKey)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".material_doc 非同执行唯一的 '用户补充' 文档: " + mdocText,
                        before,
                        after
                ));
            }
            Integer docCharCount = ReconStateExpectation.positiveIntOrNull(docNode, "char_count");

            String qText = RunStateExpectation.textOrNull(a, "question_text");
            if (!InstRuntimeService.isPlainTextValid(qText, true)) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + ".question_text 不合法", before, after));
            }

            AnnotationImpactStatus ist = AnnotationImpactStatus.tryFromCode(
                    RunStateExpectation.textOrNull(a, "impact_status")
            ).orElse(null);
            if (ist == null) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + ".impact_status 不合法", before, after));
            }

            String tgtIid = null;
            switch (ist) {
                case DEFAULT_LOCAL -> {
                    if (a.has("target_instance_id")
                            || a.has("target_position")
                            || a.has("evidence_positions")
                            || a.has("impact_reason")) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + " DEFAULT_LOCAL 携带了多余影响范围属性",
                                before,
                                after
                        ));
                    }
                }
                case NO_PROPAGATE -> {
                    if (a.has("target_instance_id")
                            || a.has("target_position")
                            || a.has("evidence_positions")
                            || !InstRuntimeService.isPlainTextValid(
                                    RunStateExpectation.textOrNull(a, "impact_reason"), false
                            )) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + " NO_PROPAGATE 属性不合法",
                                before,
                                after
                        ));
                    }
                }
                case PROPAGATED -> {
                    tgtIid = RunStateExpectation.textOrNull(a, "target_instance_id");
                    JsonNode tgtInst = compInstById.get(tgtIid);
                    String tgtType = tgtInst != null ? RunStateExpectation.textOrNull(tgtInst, "type") : null;
                    if (tgtInst == null
                            || !Objects.equals(eid, RunStateExpectation.textOrNull(tgtInst, "execution_id"))
                            || tgtType == null
                            || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(tgtType)
                            || ReconStateExpectation.findStrictAncestorDispatchFieldInJson(
                                    askInst, tgtIid, compInstById
                            ) == null
                            || !Objects.equals(
                                    RunStateExpectation.textOrNull(tgtInst, "position"),
                                    RunStateExpectation.textOrNull(a, "target_position")
                            )
                            || !InstRuntimeService.isPlainTextValid(
                                    RunStateExpectation.textOrNull(a, "impact_reason"), false
                            )) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + " PROPAGATED 传递终点祖先或理由不合法",
                                before,
                                after
                        ));
                    }
                    JsonNode evArr = a.get("evidence_positions");
                    if (evArr == null || !evArr.isArray() || evArr.isEmpty()) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + ".evidence_positions 必须是非空数组",
                                before,
                                after
                        ));
                    }
                    for (JsonNode evNode : evArr) {
                        if (evNode == null || !evNode.isTextual()) {
                            return Optional.of(new Mismatch(
                                    "不变量 9 违反：" + label + ".evidence_positions 元素必须是字符串",
                                    before,
                                    after
                            ));
                        }
                        try {
                            MaterialPosition evMp = MaterialPosition.parse(evNode.textValue());
                            if (!evMp.hasRange()
                                    || evMp.doc() != mdocMp.doc()
                                    || docCharCount == null
                                    || evMp.end() > docCharCount) {
                                return Optional.of(new Mismatch(
                                        "不变量 9 违反：" + label + ".evidence_positions 片段位置越界或跨文档",
                                        before,
                                        after
                                ));
                            }
                        } catch (LexException ex) {
                            return Optional.of(new Mismatch(
                                    "不变量 9 违反：" + label + ".evidence_positions 词法非法",
                                    before,
                                    after
                            ));
                        }
                    }
                }
            }

            boolean hasRs = a.has("regen_start_instance_id");
            boolean hasNs = a.has("new_start_instance_id");
            if (hasRs != hasNs) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 的 regen_start_instance_id 与 new_start_instance_id 须成对出现",
                        before,
                        after
                ));
            }
            if (hasRs) {
                String rsId = RunStateExpectation.textOrNull(a, "regen_start_instance_id");
                String nsId = RunStateExpectation.textOrNull(a, "new_start_instance_id");
                String expRs = ist == AnnotationImpactStatus.PROPAGATED ? tgtIid : askIid;
                JsonNode rsInst = compInstById.get(rsId);
                JsonNode nsInst = compInstById.get(nsId);
                if (!Objects.equals(rsId, expRs)
                        || Objects.equals(rsId, nsId)
                        || rsInst == null
                        || !rsInst.path("voided").asBoolean(false)
                        || nsInst == null
                        || !Objects.equals(eid, RunStateExpectation.textOrNull(nsInst, "execution_id"))) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " 的重生成起点实例配对或作废状态不合法",
                            before,
                            after
                    ));
                }
            }
        }
        return Optional.empty();
    }

    // =========================================================================
    // 不变量 11：活跃树 '暂缺' 字段结构守恒与无漏级联核对
    // =========================================================================

    private static Optional<Mismatch> verifyActiveMissingTempFieldStructure(
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps
    ) {
        for (JsonNode x : activeComps) {
            String xId = RunStateExpectation.textOrNull(x, "instance_id");
            for (JsonNode fSnap : x.get("fields")) {
                String fname = RunStateExpectation.textOrNull(fSnap, "field");
                if ("暂缺".equals(RunStateExpectation.textOrNull(fSnap, "status"))) {
                    if ("列表".equals(RunStateExpectation.textOrNull(fSnap, "quantity"))) {
                        JsonNode items = fSnap.get("items");
                        if (items == null || !items.isArray() || !items.isEmpty()) {
                            return Optional.of(new Mismatch(
                                    "不变量 11 违反：实例 " + xId + " 暂缺列表字段 " + fname + " 携带非空 items",
                                    before,
                                    after
                            ));
                        }
                    } else if (fSnap.has("result")) {
                        return Optional.of(new Mismatch(
                                "不变量 11 违反：实例 " + xId + " 暂缺单值字段 " + fname + " 携带非空 result",
                                before,
                                after
                        ));
                    }
                    String provBy = RunStateExpectation.textOrNull(fSnap, "provided_by");
                    String provWhen = RunStateExpectation.textOrNull(fSnap, "provide_when");
                    if (!InstRuntimeService.isPlainTextValid(provBy, false)
                            || !InstRuntimeService.isPlainTextValid(provWhen, false)) {
                        return Optional.of(new Mismatch(
                                "不变量 11 违反：实例 " + xId + " 暂缺字段 " + fname + " 缺少合法说明文本",
                                before,
                                after
                        ));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Mismatch> verifyNoUncascadedMissingDownstreamFields(
            String targetEid,
            List<JsonNode> execActiveComps,
            Map<String, JsonNode> activeCompMap,
            JsonNode afterEx,
            JsonNode before,
            JsonNode after
    ) {
        JsonNode planNode = afterEx.get("plan");
        if (planNode == null || !planNode.isObject()) {
            return Optional.empty();
        }
        Map<String, JsonNode> tpByType = new HashMap<>();
        JsonNode typePlans = planNode.get("type_plans");
        if (typePlans != null && typePlans.isArray()) {
            for (JsonNode tp : typePlans) {
                String tName = RunStateExpectation.textOrNull(tp, "type");
                if (tName != null) {
                    tpByType.put(tName, tp);
                }
            }
        }

        for (JsonNode x : execActiveComps) {
            if (!Objects.equals(targetEid, RunStateExpectation.textOrNull(x, "execution_id"))) {
                continue;
            }
            String xType = RunStateExpectation.textOrNull(x, "type");
            if (xType == null || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(xType)) {
                continue;
            }
            JsonNode xTp = tpByType.get(xType);
            if (xTp == null) {
                continue;
            }
            JsonNode depsArr = xTp.get("dependencies");
            if (depsArr == null || !depsArr.isArray()) {
                continue;
            }
            for (JsonNode fSnap : x.get("fields")) {
                String fidChk = RunStateExpectation.textOrNull(fSnap, "field");
                String fStatus = RunStateExpectation.textOrNull(fSnap, "status");
                if (!"待处理".equals(fStatus) && !"已确认".equals(fStatus)) {
                    continue;
                }
                List<JsonNode> inDeps = new ArrayList<>();
                for (JsonNode d : depsArr) {
                    if (Objects.equals(fidChk, RunStateExpectation.textOrNull(d, "to_field"))
                            && "字段".equals(RunStateExpectation.textOrNull(d, "from_kind"))) {
                        inDeps.add(d);
                    }
                }
                if (inDeps.isEmpty()) {
                    continue;
                }
                boolean anyTri = false;
                boolean anyDirectMissing = false;
                for (JsonNode d : inDeps) {
                    JsonNode fpArr = d.get("from_path");
                    if (fpArr == null || !fpArr.isArray() || fpArr.isEmpty()) {
                        continue;
                    }
                    JsonNode curS = x;
                    String segState = "ready";
                    for (int si = 0; si < fpArr.size(); si++) {
                        String segName = fpArr.get(si).asText(null);
                        JsonNode fsCur = ReconStateExpectation.findFieldNode(curS, segName);
                        String curSt = fsCur != null ? RunStateExpectation.textOrNull(fsCur, "status") : null;
                        if (fsCur == null
                                || "待处理".equals(curSt)
                                || "待引导".equals(curSt)
                                || "受阻".equals(curSt)) {
                            segState = "tri";
                            break;
                        }
                        if ("暂缺".equals(curSt)) {
                            segState = "missing";
                            break;
                        }
                        if (si < fpArr.size() - 1) {
                            JsonNode erC = fsCur.get("result");
                            if (erC == null) {
                                segState = "ready";
                                break;
                            }
                            String vk = RunStateExpectation.textOrNull(erC, "value_kind");
                            if ("下层实例".equals(vk) || "定义数据".equals(vk)) {
                                curS = activeCompMap.get(RunStateExpectation.textOrNull(erC, "child_instance_id"));
                                if (curS == null) {
                                    segState = "tri";
                                    break;
                                }
                            } else {
                                segState = "ready";
                                break;
                            }
                        }
                    }
                    if ("tri".equals(segState)) {
                        anyTri = true;
                        break;
                    }
                    if ("missing".equals(segState)) {
                        anyDirectMissing = true;
                    }
                }
                if (!anyTri && anyDirectMissing) {
                    return Optional.of(new Mismatch(
                            "不变量 11 违反：实例 " + RunStateExpectation.textOrNull(x, "instance_id")
                                    + " 字段 " + fidChk + " 前置依赖全部脱离三态且存在暂缺入边，但状态仍为 " + fStatus,
                            before,
                            after
                    ));
                }
            }
        }
        return Optional.empty();
    }

    // =========================================================================
    // 第 7 层 unit.guide_question 与第 8 层 run.answer_local / run.mark_missing_temp 响应校验
    // =========================================================================

    private static Optional<Mismatch> verifyGuideQuestionOk(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps
    ) {
        String fillMode = RunStateExpectation.textOrNull(ok, "fill_mode");
        List<String> expectedKeys;
        if ("抽取".equals(fillMode)) {
            expectedKeys = GUIDE_QUESTION_EXTRACT_OK_KEYS;
        } else if ("选择".equals(fillMode)) {
            expectedKeys = GUIDE_QUESTION_SELECT_OK_KEYS;
        } else {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.guide_question 的 ok.fill_mode 必须为 '抽取' 或 '选择': " + fillMode,
                    before,
                    after
            ));
        }

        List<String> actualKeys = RunStateExpectation.actualFieldNames(ok);
        if (!expectedKeys.equals(actualKeys)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.guide_question 的 ok 顶层固定键序须为 " + expectedKeys
                            + "，实际为 " + actualKeys,
                    before,
                    after
            ));
        }

        String inputEid = input != null && input.isObject()
                ? RunStateExpectation.textOrNull(input, "execution_id")
                : null;
        String okEid = RunStateExpectation.textOrNull(ok, "execution_id");
        if (okEid == null || (inputEid != null && !Objects.equals(inputEid, okEid))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.execution_id 与输入 execution_id 不一致",
                    before,
                    after
            ));
        }

        String askIid = RunStateExpectation.textOrNull(ok, "asking_instance_id");
        JsonNode askInst = null;
        for (JsonNode x : activeComps) {
            if (Objects.equals(askIid, RunStateExpectation.textOrNull(x, "instance_id"))
                    && Objects.equals(okEid, RunStateExpectation.textOrNull(x, "execution_id"))) {
                askInst = x;
                break;
            }
        }
        if (askInst == null
                || !Objects.equals(
                        RunStateExpectation.textOrNull(askInst, "position"),
                        RunStateExpectation.textOrNull(ok, "asking_position")
                )) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.asking_instance_id / asking_position 未命中活跃复合实例",
                    before,
                    after
            ));
        }

        String askFid = RunStateExpectation.textOrNull(ok, "asking_field");
        JsonNode fSnap = ReconStateExpectation.findFieldNode(askInst, askFid);
        if (fSnap == null || !"待引导".equals(RunStateExpectation.textOrNull(fSnap, "status"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.asking_field 在提问实例中未处于 '待引导' 状态",
                    before,
                    after
            ));
        }

        String probId = RunStateExpectation.textOrNull(ok, "problem_id");
        Map<String, Set<String>> supersededByExec = ReconStateExpectation.collectSupersededProblemIdsByExec(
                after.get("problems")
        );
        JsonNode matchedProb = null;
        for (JsonNode p : after.get("problems")) {
            if (Objects.equals(okEid, RunStateExpectation.textOrNull(p, "execution_id"))
                    && Objects.equals(probId, RunStateExpectation.textOrNull(p, "problem_id"))) {
                matchedProb = p;
                break;
            }
        }
        if (matchedProb == null
                || matchedProb.has("outcome")
                || !"用户".equals(RunStateExpectation.textOrNull(matchedProb, "hand_to"))
                || supersededByExec.getOrDefault(okEid, Set.of()).contains(probId)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.problem_id 未指向活跃未结交用户问题: " + probId,
                    before,
                    after
            ));
        }

        JsonNode askedArr = ok.get("asked_questions");
        if (askedArr == null || !askedArr.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.asked_questions 必须是数组", before, after));
        }
        for (JsonNode q : askedArr) {
            if (q == null || !q.isTextual() || !InstRuntimeService.isPlainTextValid(q.textValue(), true)) {
                return Optional.of(new Mismatch("不变量 9 违反：ok.asked_questions 含非法文本", before, after));
            }
        }

        String question = RunStateExpectation.textOrNull(ok, "question");
        if (!InstRuntimeService.isPlainTextValid(question, true)) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.question 必须是非空白无控制字符文本", before, after));
        }

        if ("选择".equals(fillMode)) {
            JsonNode opts = ok.get("options");
            if (opts == null || !opts.isArray() || opts.isEmpty()) {
                return Optional.of(new Mismatch("不变量 9 违反：选择模式 ok.options 必须是非空数组", before, after));
            }
        }
        return Optional.empty();
    }

    private static Optional<Mismatch> verifyImpactScopeOk(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after
    ) {
        List<String> actualKeys = RunStateExpectation.actualFieldNames(ok);
        if (!IMPACT_SCOPE_OK_KEYS.equals(actualKeys)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.impact_scope 的 ok 顶层固定键序须为 " + IMPACT_SCOPE_OK_KEYS
                            + "，实际为 " + actualKeys,
                    before,
                    after
            ));
        }

        JsonNode okAnn = ok.get("annotation");
        if (okAnn == null || !okAnn.isObject()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.impact_scope 的 ok.annotation 必须是对象",
                    before,
                    after
            ));
        }
        JsonNode propNode = ok.get("propagate");
        if (propNode == null || !propNode.isBoolean()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.impact_scope 的 ok.propagate 必须是布尔值",
                    before,
                    after
            ));
        }
        boolean propagate = propNode.booleanValue();

        String targetEid = RunStateExpectation.textOrNull(okAnn, "execution_id");
        List<JsonNode> beforeExecAnns = new ArrayList<>();
        for (JsonNode ba : before.get("annotations")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(ba, "execution_id"))) {
                beforeExecAnns.add(ba);
            }
        }
        List<JsonNode> afterExecAnns = new ArrayList<>();
        for (JsonNode aa : after.get("annotations")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(aa, "execution_id"))) {
                afterExecAnns.add(aa);
            }
        }
        if (afterExecAnns.size() != beforeExecAnns.size() + 1) {
            return Optional.of(new Mismatch(
                    "不变量 3/9 违反：unit.impact_scope 须在目标执行 " + targetEid + " 末尾恰好新增 1 条注解",
                    before,
                    after
            ));
        }

        JsonNode lastAnn = afterExecAnns.get(afterExecAnns.size() - 1);
        if (!RunStateExpectation.equalsValueAndKeyOrder(lastAnn, okAnn)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.impact_scope 的 ok.annotation 与目标执行末尾新增注解不一致",
                    before,
                    after
            ));
        }
        if (lastAnn.has("regen_start_instance_id") || lastAnn.has("new_start_instance_id")) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.impact_scope 仅做范围判定不触发重生成，注解不得携带 regen_start_instance_id / new_start_instance_id",
                    before,
                    after
            ));
        }

        if (input != null && input.isObject()) {
            String inputInstId = RunStateExpectation.textOrNull(input, "instance_id");
            String inputProbId = RunStateExpectation.textOrNull(input, "problem_id");
            String inputAnsDoc = RunStateExpectation.textOrNull(input, "answer_doc");
            String inputQText = RunStateExpectation.textOrNull(input, "question_text");
            if ((inputInstId != null && !Objects.equals(inputInstId, RunStateExpectation.textOrNull(lastAnn, "asking_instance_id")))
                    || (inputProbId != null && !Objects.equals(inputProbId, RunStateExpectation.textOrNull(lastAnn, "problem_id")))
                    || (inputAnsDoc != null && !Objects.equals(inputAnsDoc, RunStateExpectation.textOrNull(lastAnn, "material_doc")))
                    || (inputQText != null && !Objects.equals(inputQText, RunStateExpectation.textOrNull(lastAnn, "question_text")))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.impact_scope 新增注解与请求入参 (instance_id/problem_id/answer_doc/question_text) 不一致",
                        before,
                        after
                ));
            }
        }

        String actualImpactStatus = RunStateExpectation.textOrNull(lastAnn, "impact_status");
        String okRegenId = RunStateExpectation.textOrNull(ok, "regen_start_instance_id");
        String okRegenPos = RunStateExpectation.textOrNull(ok, "regen_start_position");
        if (propagate) {
            if (!AnnotationImpactStatus.PROPAGATED.code().equals(actualImpactStatus)
                    || !Objects.equals(RunStateExpectation.textOrNull(lastAnn, "target_instance_id"), okRegenId)
                    || !Objects.equals(RunStateExpectation.textOrNull(lastAnn, "target_position"), okRegenPos)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.impact_scope propagate=true 时须写入 PROPAGATED 且 regen_start_* 精确指向传递终点",
                        before,
                        after
                ));
            }
        } else {
            if (!AnnotationImpactStatus.NO_PROPAGATE.code().equals(actualImpactStatus)
                    || !Objects.equals(RunStateExpectation.textOrNull(lastAnn, "asking_instance_id"), okRegenId)
                    || !Objects.equals(RunStateExpectation.textOrNull(lastAnn, "asking_position"), okRegenPos)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.impact_scope propagate=false 时须写入 NO_PROPAGATE 且 regen_start_* 精确指向提问实例",
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    private static Optional<Mismatch> verifyLayer8GuideRunOkAndConvergence(
            String capability,
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps
    ) {
        if (input == null || !input.isObject() || RunStateExpectation.textOrNull(input, "execution_id") == null) {
            return Optional.of(new Mismatch("成功调用时输入缺少合法 execution_id 字符串", before, after));
        }
        String targetEid = RunStateExpectation.textOrNull(input, "execution_id");

        // 不变量 8：非目标执行不变
        Optional<Mismatch> nonTargetErr = ReconStateExpectation.verifyNonTargetExecutionsUnchanged(
                before, after, targetEid
        );
        if (nonTargetErr.isPresent()) {
            return nonTargetErr;
        }

        JsonNode afterEx = null;
        for (JsonNode exNode : after.get("executions")) {
            if (targetEid.equals(RunStateExpectation.textOrNull(exNode, "execution_id"))) {
                afterEx = exNode;
                break;
            }
        }
        if (afterEx == null) {
            return Optional.of(new Mismatch(
                    "不变量 8 违反：after.executions 中未找到目标执行 " + targetEid,
                    before,
                    after
            ));
        }

        boolean isAnswerCapability = RunErrorCode.CAP_ANSWER_LOCAL.equals(capability)
                || RunErrorCode.CAP_ANSWER_WITH_IMPACT.equals(capability);
        boolean isConfirmMissingCapability = RunErrorCode.CAP_CONFIRM_MISSING_TEMP.equals(capability);

        // 不变量 9：顶层固定键序
        List<String> expectedOkKeys;
        if (isAnswerCapability) {
            expectedOkKeys = RUN_ANSWER_LOCAL_OK_KEYS;
        } else if (isConfirmMissingCapability) {
            expectedOkKeys = RUN_CONFIRM_MISSING_TEMP_OK_KEYS;
        } else {
            expectedOkKeys = RUN_MARK_MISSING_TEMP_OK_KEYS;
        }
        List<String> actualOkKeys = RunStateExpectation.actualFieldNames(ok);
        if (!expectedOkKeys.equals(actualOkKeys)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 " + expectedOkKeys
                            + "，实际为 " + actualOkKeys,
                    before,
                    after
            ));
        }

        // 不变量 8 & 9：ok.execution 摘要与状态机充要条件
        JsonNode okEx = ok.get("execution");
        Optional<String> exKeyErr = ReconStateExpectation.verifyExecutionSummaryStructureAndOrder(
                okEx, capability + " ok.execution"
        );
        if (exKeyErr.isPresent()) {
            return Optional.of(new Mismatch("不变量 8/9 违反：" + exKeyErr.get(), before, after));
        }
        ObjectNode expectedExSummary = ((ObjectNode) afterEx).deepCopy();
        expectedExSummary.remove("plan");
        if (!RunStateExpectation.equalsValueAndKeyOrder(expectedExSummary, okEx)) {
            return Optional.of(new Mismatch(
                    "不变量 8 违反：ok.execution 与 after.executions 目标摘要或键序不一致",
                    before,
                    after
            ));
        }

        List<JsonNode> execActiveComps = ReconStateExpectation.filterActiveCompsOfExecution(activeComps, targetEid);
        Map<String, JsonNode> activeCompMap = new LinkedHashMap<>();
        for (JsonNode x : activeComps) {
            activeCompMap.put(RunStateExpectation.textOrNull(x, "instance_id"), x);
        }

        JsonNode activeRoot = null;
        Set<String> activeBizPositions = new HashSet<>();
        for (JsonNode x : execActiveComps) {
            if (!x.has("parent_instance_id")) {
                activeRoot = x;
            }
            String xType = RunStateExpectation.textOrNull(x, "type");
            if (xType != null && !InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(xType)) {
                String xPos = RunStateExpectation.textOrNull(x, "position");
                if (xPos != null) {
                    activeBizPositions.add(xPos);
                }
            }
        }
        if (activeRoot == null) {
            return Optional.of(new Mismatch(
                    "不变量 8/9 违反：执行 " + targetEid + " 缺少未作废存活根实例",
                    before,
                    after
            ));
        }

        Map<String, Set<String>> supersededByExec = ReconStateExpectation.collectSupersededProblemIdsByExec(
                after.get("problems")
        );
        Set<String> supPids = supersededByExec.getOrDefault(targetEid, Set.of());
        boolean hasUnresolvedProb = false;
        for (JsonNode p : after.get("problems")) {
            if (!targetEid.equals(RunStateExpectation.textOrNull(p, "execution_id"))) {
                continue;
            }
            String pid = RunStateExpectation.textOrNull(p, "problem_id");
            if (!p.has("outcome") && !supPids.contains(pid)) {
                hasUnresolvedProb = true;
                if (isAnswerCapability
                        && "用户".equals(RunStateExpectation.textOrNull(p, "hand_to"))) {
                    String pPos = RunStateExpectation.textOrNull(p, "position");
                    boolean onActive = false;
                    if (pPos != null) {
                        for (String ap : activeBizPositions) {
                            if (pPos.equals(ap) || pPos.startsWith(ap + "/")) {
                                onActive = true;
                                break;
                            }
                        }
                    }
                    if (!onActive) {
                        return Optional.of(new Mismatch(
                                "不变量 8 违反：" + capability + " 后残留宿主已作废的悬空未结用户问题 "
                                        + pid + " (" + pPos + ")",
                                before,
                                after
                        ));
                    }
                }
            }
        }

        String okExStatus = RunStateExpectation.textOrNull(okEx, "status");
        String okExOutcome = RunStateExpectation.textOrNull(okEx, "outcome");
        if (isConfirmMissingCapability) {
            String okDecision = RunStateExpectation.textOrNull(ok, "decision");
            String inputDecision = RunStateExpectation.textOrNull(input, "decision");
            if ((!"确认完成".equals(okDecision) && !"放弃".equals(okDecision))
                    || !Objects.equals(inputDecision, okDecision)) {
                return Optional.of(new Mismatch(
                        "不变量 8/9 违反：run.confirm_missing_temp 的 ok.decision (" + okDecision
                                + ") 不合法或与 input.decision (" + inputDecision + ") 不一致",
                        before,
                        after
                ));
            }
            if (hasUnresolvedProb) {
                return Optional.of(new Mismatch(
                        "不变量 8 违反：run.confirm_missing_temp 执行时存在未结有效问题",
                        before,
                        after
                ));
            }
            String expectedOutcome = "确认完成".equals(okDecision)
                    ? ExecutionOutcome.COMPLETED.label()
                    : ExecutionOutcome.INCOMPLETE.label();
            if (!ExecutionStatus.ENDED.label().equals(okExStatus) || !expectedOutcome.equals(okExOutcome)) {
                return Optional.of(new Mismatch(
                        "不变量 8 违反：run.confirm_missing_temp(decision=" + okDecision
                                + ") 执行终态应为 已结束/" + expectedOutcome + "，实际 status="
                                + okExStatus + ", outcome=" + okExOutcome,
                        before,
                        after
                ));
            }
        } else {
            boolean hasPending = false;
            boolean hasGuide = false;
            boolean hasBlocked = false;
            boolean hasMissing = false;
            for (JsonNode x : execActiveComps) {
                String xType = RunStateExpectation.textOrNull(x, "type");
                if (xType == null || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(xType)) {
                    continue;
                }
                for (JsonNode f : x.get("fields")) {
                    String fSt = RunStateExpectation.textOrNull(f, "status");
                    if ("待处理".equals(fSt)) {
                        hasPending = true;
                    } else if ("待引导".equals(fSt)) {
                        hasGuide = true;
                    } else if ("受阻".equals(fSt)) {
                        hasBlocked = true;
                    } else if ("暂缺".equals(fSt)) {
                        hasMissing = true;
                    }
                }
            }

            if (!hasPending && !hasGuide && !hasBlocked && !hasMissing) {
                if (!"已完成".equals(RunStateExpectation.textOrNull(activeRoot, "status"))
                        || hasUnresolvedProb
                        || !ExecutionStatus.ENDED.label().equals(okExStatus)
                        || !ExecutionOutcome.COMPLETED.label().equals(okExOutcome)) {
                    return Optional.of(new Mismatch(
                            "不变量 8 违反：全树已确认无未结问题，执行应为 已结束/完成，实际 status="
                                    + okExStatus + ", outcome=" + okExOutcome,
                            before,
                            after
                    ));
                }
            } else if (!hasPending && !hasGuide && hasBlocked) {
                if (!ExecutionStatus.ENDED.label().equals(okExStatus)
                        || !ExecutionOutcome.INCOMPLETE.label().equals(okExOutcome)) {
                    return Optional.of(new Mismatch(
                            "不变量 8 违反：全树无待处理/待引导且含受阻字段，执行应为 已结束/未完成，实际 status="
                                    + okExStatus + ", outcome=" + okExOutcome,
                            before,
                            after
                    ));
                }
            } else {
                if (!ExecutionStatus.RUNNING.label().equals(okExStatus) || okEx.has("outcome")) {
                    return Optional.of(new Mismatch(
                            "不变量 8 违反：活跃树仍含待引导或待确认暂缺，执行应保持 执行中，实际 status="
                                    + okExStatus + ", outcome=" + okExOutcome,
                            before,
                            after
                    ));
                }
            }
        }

        // 不变量 9：root_instance_id、rendered_root、instances、problems、unassigned、annotations 同源核对
        String activeRootId = RunStateExpectation.textOrNull(activeRoot, "instance_id");
        if (!Objects.equals(activeRootId, RunStateExpectation.textOrNull(ok, "root_instance_id"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.root_instance_id 与活跃根实例标识不一致",
                    before,
                    after
            ));
        }

        JsonNode renderedRootNode = ok.get("rendered_root");
        if (renderedRootNode == null || !renderedRootNode.isTextual()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.rendered_root 必须是字符串",
                    before,
                    after
            ));
        }
        final String expectedRenderedRoot;
        try {
            InstanceRenderContext renderCtx = ReconStateExpectation.buildRenderContextFromAfterSnapshot(
                    after, targetEid
            );
            expectedRenderedRoot = InstanceSentenceRenderer.renderCompositeInstance(renderCtx, activeRootId);
        } catch (RuntimeException ex) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：基于 after 快照按值渲染活跃根实例失败: " + ex.getMessage(),
                    before,
                    after
            ));
        }
        if (!expectedRenderedRoot.equals(renderedRootNode.textValue())) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.rendered_root (" + renderedRootNode.textValue()
                            + ") 与按值渲染活跃根实例结果 (" + expectedRenderedRoot + ") 不一致",
                    before,
                    after
            ));
        }

        Map<String, JsonNode> afterInstById = new LinkedHashMap<>();
        ArrayNode expInsts = NF.arrayNode();
        for (JsonNode x : after.get("instances")) {
            String iid = RunStateExpectation.textOrNull(x, "instance_id");
            if (iid != null) {
                afterInstById.put(iid, x);
            }
            if (targetEid.equals(RunStateExpectation.textOrNull(x, "execution_id"))) {
                expInsts.add(x);
            }
        }
        ArrayNode expProbs = NF.arrayNode();
        for (JsonNode p : after.get("problems")) {
            if (targetEid.equals(RunStateExpectation.textOrNull(p, "execution_id"))) {
                expProbs.add(p);
            }
        }
        ArrayNode expAnns = NF.arrayNode();
        for (JsonNode a : after.get("annotations")) {
            if (targetEid.equals(RunStateExpectation.textOrNull(a, "execution_id"))) {
                expAnns.add(a);
            }
        }

        if (!RunStateExpectation.equalsValueAndKeyOrder(expInsts, ok.get("instances"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.instances 与 after.instances 过滤列表不一致",
                    before,
                    after
            ));
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expProbs, ok.get("problems"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.problems 与 after.problems 过滤列表不一致",
                    before,
                    after
            ));
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expAnns, ok.get("annotations"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.annotations 与 after.annotations 过滤列表不一致",
                    before,
                    after
            ));
        }

        Optional<Mismatch> unaSliceErr = ReconStateExpectation.verifyOkUnassignedSliceAndOrder(
                capability, ok.get("unassigned"), targetEid, afterInstById, before, after
        );
        if (unaSliceErr.isPresent()) {
            return unaSliceErr;
        }

        if (isAnswerCapability) {
            if (expAnns.isEmpty()
                    || !RunStateExpectation.equalsValueAndKeyOrder(
                            expAnns.get(expAnns.size() - 1), ok.get("annotation")
                    )) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 的 ok.annotation 与末尾新增注解不一致",
                        before,
                        after
                ));
            }
            JsonNode lastAnn = expAnns.get(expAnns.size() - 1);
            if (!lastAnn.has("regen_start_instance_id") || !lastAnn.has("new_start_instance_id")) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 新增注解必须同时携带 regen_start_instance_id 与 new_start_instance_id",
                        before,
                        after
                ));
            }
            String lastImpactStatus = RunStateExpectation.textOrNull(lastAnn, "impact_status");
            if (RunErrorCode.CAP_ANSWER_LOCAL.equals(capability)) {
                if (!AnnotationImpactStatus.DEFAULT_LOCAL.code().equals(lastImpactStatus)) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：run.answer_local 新增注解 impact_status 须为 DEFAULT_LOCAL，实际为 "
                                    + lastImpactStatus,
                            before,
                            after
                    ));
                }
            } else {
                if (!AnnotationImpactStatus.NO_PROPAGATE.code().equals(lastImpactStatus)
                        && !AnnotationImpactStatus.PROPAGATED.code().equals(lastImpactStatus)) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：run.answer_with_impact 新增注解 impact_status 须为 NO_PROPAGATE 或 PROPAGATED，实际为 "
                                    + lastImpactStatus,
                            before,
                            after
                    ));
                }
            }
        } else if (isConfirmMissingCapability) {
            Optional<Mismatch> mfDcErr = verifyMissingFieldsAndDeferredChecksPayload(
                    capability,
                    ok,
                    "confirmed_missing_fields",
                    "confirmed_deferred_checks",
                    activeRoot,
                    activeCompMap,
                    before,
                    after
            );
            if (mfDcErr.isPresent()) {
                return mfDcErr;
            }
        } else {
            JsonNode okProb = ok.get("problem");
            String okPid = RunStateExpectation.textOrNull(okProb, "problem_id");
            JsonNode matchedProb = null;
            for (JsonNode p : expProbs) {
                if (Objects.equals(okPid, RunStateExpectation.textOrNull(p, "problem_id"))) {
                    matchedProb = p;
                    break;
                }
            }
            if (matchedProb == null || !RunStateExpectation.equalsValueAndKeyOrder(matchedProb, okProb)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：run.mark_missing_temp 的 ok.problem 与 after.problems 对应记录不一致",
                        before,
                        after
                ));
            }
            Optional<Mismatch> mfDcErr = verifyMissingFieldsAndDeferredChecksPayload(
                    capability,
                    ok,
                    "missing_fields",
                    "deferred_checks",
                    activeRoot,
                    activeCompMap,
                    before,
                    after
            );
            if (mfDcErr.isPresent()) {
                return mfDcErr;
            }
        }

        // 不变量 10：无 "待处理" 字段时活跃树必须完成终态还原检查且无残留 "待汇总"
        if (!ReconStateExpectation.hasAnyPendingField(execActiveComps)) {
            if (!ReconStateExpectation.allBusinessCompositesCompletedTerminalRecon(
                    execActiveComps, targetEid, after.get("ai_call_logs")
            )) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + capability + " 正常返回且无待处理字段，但存在活跃实例尚未完成终态还原检查",
                        before,
                        after
                ));
            }
            Optional<Mismatch> convErr = ReconStateExpectation.verifyNoActivePendingUnassigned(
                    capability, execActiveComps, before, after
            );
            if (convErr.isPresent()) {
                return convErr;
            }
        }

        // 不变量 11（后半段）：活跃树不存在漏级联的下游字段
        return verifyNoUncascadedMissingDownstreamFields(
                targetEid, execActiveComps, activeCompMap, afterEx, before, after
        );
    }

    private static Optional<Mismatch> verifyConfirmMissingTempInvariant7(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps
    ) {
        String decision = RunStateExpectation.textOrNull(ok, "decision");
        if ("放弃".equals(decision)) {
            if (!RunStateExpectation.equalsValueAndKeyOrder(before.get("instances"), after.get("instances"))) {
                return Optional.of(new Mismatch(
                        "不变量 7 违反：run.confirm_missing_temp(decision='放弃') 不应修改 instances",
                        before,
                        after
                ));
            }
            return Optional.empty();
        }
        if (!"确认完成".equals(decision)) {
            return Optional.empty();
        }

        String targetEid = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "execution_id")
                : null;
        if (targetEid == null) {
            return Optional.empty();
        }

        Map<String, JsonNode> beforeInstById = new HashMap<>();
        for (JsonNode bi : before.get("instances")) {
            String biId = RunStateExpectation.textOrNull(bi, "instance_id");
            if (biId != null) {
                beforeInstById.put(biId, bi);
            }
        }

        List<JsonNode> cActive = new ArrayList<>();
        for (JsonNode x : activeComps) {
            String xType = RunStateExpectation.textOrNull(x, "type");
            if (targetEid.equals(RunStateExpectation.textOrNull(x, "execution_id"))
                    && xType != null
                    && !InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(xType)) {
                cActive.add(x);
            }
        }

        for (JsonNode x : cActive) {
            if (!"已完成".equals(RunStateExpectation.textOrNull(x, "status"))) {
                return Optional.of(new Mismatch(
                        "不变量 7 违反：确认完成后仍存在未封板为 '已完成' 的活跃业务复合实例 "
                                + RunStateExpectation.textOrNull(x, "instance_id"),
                        before,
                        after
                ));
            }
        }

        int missingCount = 0;
        for (JsonNode x : cActive) {
            String xId = RunStateExpectation.textOrNull(x, "instance_id");
            JsonNode bx = beforeInstById.get(xId);
            if (bx == null) {
                return Optional.of(new Mismatch(
                        "不变量 7 违反：确认完成出现了 before 中不存在的新活跃实例 " + xId,
                        before,
                        after
                ));
            }
            for (JsonNode f : x.get("fields")) {
                if ("暂缺".equals(RunStateExpectation.textOrNull(f, "status"))) {
                    missingCount++;
                    String fname = RunStateExpectation.textOrNull(f, "field");
                    JsonNode bf = ReconStateExpectation.findFieldNode(bx, fname);
                    if (bf == null
                            || !"暂缺".equals(RunStateExpectation.textOrNull(bf, "status"))
                            || !Objects.equals(
                                    RunStateExpectation.textOrNull(f, "provided_by"),
                                    RunStateExpectation.textOrNull(bf, "provided_by")
                            )
                            || !Objects.equals(
                                    RunStateExpectation.textOrNull(f, "provide_when"),
                                    RunStateExpectation.textOrNull(bf, "provide_when")
                            )) {
                        return Optional.of(new Mismatch(
                                "不变量 7 违反：确认完成篡改了实例 " + xId + " 暂缺字段 " + fname + " 的说明",
                                before,
                                after
                        ));
                    }
                }
            }
        }
        if (missingCount == 0) {
            return Optional.of(new Mismatch(
                    "不变量 7 违反：全树无暂缺字段却通过了 run.confirm_missing_temp",
                    before,
                    after
            ));
        }
        return Optional.empty();
    }

    private static Optional<Mismatch> verifyMissingFieldsAndDeferredChecksPayload(
            String capability,
            JsonNode ok,
            String missingKey,
            String deferredKey,
            JsonNode activeRoot,
            Map<String, JsonNode> activeCompMap,
            JsonNode before,
            JsonNode after
    ) {
        JsonNode mfArr = ok.get(missingKey);
        if (mfArr == null || !mfArr.isArray() || mfArr.isEmpty()) {
            return Optional.of(new Mismatch(
                    "不变量 9/11 违反：" + capability + " 的 ok." + missingKey + " 必须是非空数组",
                    before,
                    after
            ));
        }
        List<String> actualMfList = new ArrayList<>(mfArr.size());
        Set<String> seenMf = new HashSet<>();
        for (JsonNode mf : mfArr) {
            if (mf == null || !mf.isTextual() || !seenMf.add(mf.textValue())) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok." + missingKey + " 含非字符串或重复项",
                        before,
                        after
                ));
            }
            actualMfList.add(mf.textValue());
            try {
                InstancePosition parsed = InstancePosition.parse(mf.textValue());
                if (parsed.path().isEmpty() || parsed.path().get(parsed.path().size() - 1).hasId()) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：ok." + missingKey + " 必须是字段实例位置: " + mf.textValue(),
                            before,
                            after
                    ));
                }
            } catch (LexException | IllegalArgumentException ex) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok." + missingKey + " 词法不合法: " + mf.textValue(),
                        before,
                        after
                ));
            }
        }

        List<String> expectedMfList = new ArrayList<>();
        collectActiveMissingFieldsPreorderFromJson(activeRoot, activeCompMap, expectedMfList);
        if (!expectedMfList.equals(actualMfList)) {
            return Optional.of(new Mismatch(
                    "不变量 11 违反：" + capability + " 的 ok." + missingKey + " (" + actualMfList
                            + ") 与活跃树字段交错先序暂缺字段 (" + expectedMfList + ") 不一致",
                    before,
                    after
            ));
        }

        JsonNode dcArr = ok.get(deferredKey);
        if (dcArr == null || !dcArr.isArray()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok." + deferredKey + " 必须是数组",
                    before,
                    after
            ));
        }
        Set<String> seenDc = new HashSet<>();
        for (JsonNode dc : dcArr) {
            if (dc == null || !dc.isTextual() || !seenDc.add(dc.textValue())) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok." + deferredKey + " 含非字符串或重复项",
                        before,
                        after
                ));
            }
            try {
                DefPosition parsedDc = DefPosition.parse(dc.textValue());
                DefMember mem = parsedDc.member();
                if (!(mem instanceof DefMember.TypeCheck) && !(mem instanceof DefMember.FieldCheck)) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：ok." + deferredKey + " 必须是类型校验或字段校验定义位置: " + dc.textValue(),
                            before,
                            after
                    ));
                }
            } catch (LexException ex) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok." + deferredKey + " 定义位置词法非法: " + dc.textValue(),
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    private static void collectActiveMissingFieldsPreorderFromJson(
            JsonNode node,
            Map<String, JsonNode> activeCompMap,
            List<String> out
    ) {
        if (node == null || node.path("voided").asBoolean(false)) {
            return;
        }
        String typeName = RunStateExpectation.textOrNull(node, "type");
        if (typeName == null || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(typeName)) {
            return;
        }
        String instPos = RunStateExpectation.textOrNull(node, "position");
        JsonNode fieldsNode = node.get("fields");
        if (fieldsNode == null || !fieldsNode.isArray()) {
            return;
        }
        for (JsonNode f : fieldsNode) {
            String fid = RunStateExpectation.textOrNull(f, "field");
            if (fid != null && instPos != null && "暂缺".equals(RunStateExpectation.textOrNull(f, "status"))) {
                out.add(instPos + "/" + fid);
            }
            JsonNode res = f.get("result");
            if (res != null && res.isObject()
                    && "下层实例".equals(RunStateExpectation.textOrNull(res, "value_kind"))) {
                String cid = RunStateExpectation.textOrNull(res, "child_instance_id");
                if (cid != null) {
                    collectActiveMissingFieldsPreorderFromJson(activeCompMap.get(cid), activeCompMap, out);
                }
            }
            JsonNode items = f.get("items");
            if (items != null && items.isArray()) {
                for (JsonNode it : items) {
                    if (it != null && it.isObject()
                            && "下层实例".equals(RunStateExpectation.textOrNull(it, "value_kind"))) {
                        String cid = RunStateExpectation.textOrNull(it, "child_instance_id");
                        if (cid != null) {
                            collectActiveMissingFieldsPreorderFromJson(activeCompMap.get(cid), activeCompMap, out);
                        }
                    }
                }
            }
        }
    }
}
