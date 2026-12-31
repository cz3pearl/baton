package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceMaterialSource;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.InstanceTypeKind;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.inst.ValueSourceSnapshot;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.run.ExecutionScheduleContext.ChasedActiveItem;
import me.mzj.baton.lang.run.ExecutionScheduleContext.LandedListItem;
import me.mzj.baton.lang.run.InstanceRenderContext;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.state.RunStateExpectation.Mismatch;
import me.mzj.baton.lang.unit.ReconstructResult;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot.UnassignedStatus;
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
 * 步骤 5.8 第 C 级运行态（{@code unit.reconstruct}、{@code run.execute}、{@code run.resume}）
 * 后状态十项强不变量与响应规范键序核验器（实现 {@link PostStateVerifier}，严格按 {@code docs/tests/README.md}
 * 第三节第 9 小节（三）1–10 项真实编号实现，对齐 {@code reference_unit.py#verify_stage5_invariants} 与
 * {@code reference_run.py#verify_post_state}）。
 */
public final class ReconStateExpectation implements PostStateVerifier {

    /** 第 C 级通用状态快照附件名（同时兼容第 7 层 {@code unit.state} 与第 8 层 {@code run.state}）。 */
    public static final String STATE_ATTACHMENT = "recon.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    public static final List<String> TOP_STATE_KEYS = List.of(
            "library",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems",
            "unassigned",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private static final List<String> RECONSTRUCT_DEFERRED_OK_KEYS = List.of(
            "instance",
            "status",
            "unassigned",
            "problems"
    );

    private static final List<String> RECONSTRUCT_ACTIVE_OK_KEYS = List.of(
            "instance",
            "status",
            "rendered_sentence",
            "covered",
            "omitted",
            "unassigned",
            "problems"
    );

    private static final List<String> RUN_EXECUTE_OK_KEYS = List.of(
            "execution",
            "root_instance_id",
            "rendered_root",
            "instances",
            "problems",
            "unassigned"
    );

    private static final List<String> COVERED_ENTRY_ORDER = List.of(
            "field",
            "quote",
            "position"
    );

    private static final Set<String> COVERED_ENTRY_REQUIRED = Set.of("field");

    private static final List<String> OMITTED_ENTRY_KEYS = List.of(
            "field",
            "quote",
            "position",
            "reason"
    );

    private static final List<String> UNASSIGNED_EXPORT_ORDER = List.of(
            "instance_id",
            "seq",
            "position",
            "status",
            "eliminated",
            "eliminated_by_instance_id",
            "eliminated_by_field",
            "reported_problem_id"
    );

    private static final Set<String> UNASSIGNED_EXPORT_REQUIRED = Set.of(
            "instance_id",
            "seq",
            "position",
            "status",
            "eliminated"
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

    private static final List<String> MATERIAL_DOC_EXPORT_ORDER = List.of(
            "execution_id",
            "doc",
            "doc_no",
            "source",
            "char_count",
            "replaces_doc",
            "replaced_by",
            "content"
    );

    private static final Set<String> MATERIAL_DOC_EXPORT_REQUIRED = Set.of(
            "execution_id",
            "doc",
            "doc_no",
            "source",
            "char_count",
            "content"
    );

    private static final Set<String> GENERATION_CALL_KINDS = Set.of(
            "抽取",
            "选择",
            "定位出处",
            "列项",
            "推断"
    );

    private record ExecDocKey(String executionId, int docNo) {
    }

    private record ExecProbKey(String executionId, String problemId) {
    }

    private record ExecPosKey(String executionId, String position) {
    }

    private final String capability;

    public ReconStateExpectation(String capability) {
        this.capability = Objects.requireNonNull(capability, "capability");
    }

    public static ReconStateExpectation forCapability(String capability) {
        return new ReconStateExpectation(capability);
    }

    public String expectedAttachmentKey() {
        return UnitErrorCode.CAP_RECONSTRUCT.equals(capability)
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
                    "能力没有挂上操作前后的第 C 级运行态状态快照 (" + primaryKey + ")",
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
        if (UnitErrorCode.CAP_RECONSTRUCT.equals(capability)) {
            isLayer8 = false;
        } else if (RunErrorCode.CAP_EXECUTE.equals(capability)
                || RunErrorCode.CAP_RESUME.equals(capability)) {
            isLayer8 = true;
        } else {
            return Optional.of(new Mismatch("后状态核对尚未支持: " + capability, before, after));
        }

        if (before == null || after == null || !before.isObject() || !after.isObject()) {
            return Optional.of(new Mismatch("操作前后状态快照缺失或非对象", before, after));
        }
        if (!TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(before))
                || !TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(after))) {
            return Optional.of(new Mismatch(
                    "第 C 级状态快照顶层规范键序须为 " + TOP_STATE_KEYS,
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
        String errText = null;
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
        } else {
            if (!List.of("ok").equals(RunStateExpectation.actualFieldNames(response))
                    || response.get("ok") == null
                    || !response.get("ok").isObject()) {
                return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"] 且取值为对象", before, after));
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
                        "不变量 8（及不变量 3）违反：第 7 层能力 " + capability + " 越权修改了 executions",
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
            Optional<Mismatch> docErr = verifyLayer8MaterialDocsMonotonic(before, after);
            if (docErr.isPresent()) {
                return docErr;
            }
        }

        Optional<Mismatch> structErr = RunStateExpectation.verifyAfterInstancesAndProblemsStructure(before, after);
        if (structErr.isPresent()) {
            return structErr;
        }

        Optional<Mismatch> probImmErr = verifyProblemsMonotonicAndResolvedOutcomesImmutable(before, after);
        if (probImmErr.isPresent()) {
            return probImmErr;
        }

        Optional<Mismatch> unaMonoErr = verifyUnassignedPrefixMonotonic(before, after);
        if (unaMonoErr.isPresent()) {
            return unaMonoErr;
        }

        Optional<Mismatch> aiLedgerErr = UnitStateExpectation.verifyAiCacheAndLogsMonotonicAndCoupled(before, after);
        if (aiLedgerErr.isPresent()) {
            return aiLedgerErr;
        }

        // ==================== 不变量 4：G4 不可变与作废留痕守恒 ====================
        Set<String> regenAncestorIds = new HashSet<>();
        Optional<Mismatch> g4Err = RunStateExpectation.verifyG4AndCollectRegenAncestors(
                before,
                after,
                regenAncestorIds
        );
        if (g4Err.isPresent()) {
            return g4Err;
        }

        // ==================== 不变量 5 & 6：G1 未落地列表零脏项、活跃树结构联动与 G2 零作废引用 ====================
        List<JsonNode> activeComps = new ArrayList<>();
        Optional<Mismatch> g1g2Err = RunStateExpectation.verifyG1AndG2ActiveInstanceGraph(before, after, activeComps);
        if (g1g2Err.isPresent()) {
            return g1g2Err;
        }
        Optional<Mismatch> inv5ExtraErr = verifyActiveGraphAndProblemFieldLinkage(before, after, activeComps);
        if (inv5ExtraErr.isPresent()) {
            return inv5ExtraErr;
        }

        // ==================== 不变量 7：实例完成与祖先联动守恒（5.8 四条件口径） ====================
        Optional<Mismatch> inv7Err = verifyInstanceCompletion58(before, after, activeComps, regenAncestorIds, capability);
        if (inv7Err.isPresent()) {
            return inv7Err;
        }

        // ==================== 不变量 10（前半段）：after.unassigned 全记录跨表自洽核验 ====================
        Optional<Mismatch> unaSelfErr = verifyAfterUnassignedSelfConsistency(before, after);
        if (unaSelfErr.isPresent()) {
            return unaSelfErr;
        }

        if (isErrorResponse) {
            if (isLayer8 && input != null && input.isObject()) {
                String targetEidOnErr = RunStateExpectation.textOrNull(input, "execution_id");
                if (targetEidOnErr != null) {
                    Optional<Mismatch> nonTargetErr = verifyNonTargetExecutionsUnchanged(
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

        // ==================== 不变量 8 & 9 & 10（后半段：ok 响应与收敛完整核验） ====================
        if (!isLayer8) {
            return verifyLayer7ReconstructOkAndConvergence(input, ok, before, after, activeComps);
        }
        return verifyLayer8ExecuteOrResumeOkAndConvergence(capability, input, ok, before, after, activeComps);
    }

    // =========================================================================
    // 不变量 3 辅助方法
    // =========================================================================

    static Optional<Mismatch> verifyLayer8MaterialDocsMonotonic(JsonNode before, JsonNode after) {
        JsonNode afterDocs = after.get("material_docs");
        for (int i = 0; i < afterDocs.size(); i++) {
            JsonNode d = afterDocs.get(i);
            if (d == null || !d.isObject()) {
                return Optional.of(new Mismatch("after.material_docs[" + i + "] 必须是对象", before, after));
            }
            Optional<String> orderErr = UnitStateExpectation.verifyOrderedKeys(
                    d,
                    MATERIAL_DOC_EXPORT_ORDER,
                    MATERIAL_DOC_EXPORT_REQUIRED,
                    "after.material_docs[" + i + "]"
            );
            if (orderErr.isPresent()) {
                return Optional.of(new Mismatch("不变量 3 违反：" + orderErr.get(), before, after));
            }
        }

        Map<ExecDocKey, JsonNode> beforeDocsMap = new LinkedHashMap<>();
        for (JsonNode d : before.get("material_docs")) {
            Integer docNo = positiveIntOrNull(d, "doc_no");
            String dEid = RunStateExpectation.textOrNull(d, "execution_id");
            if (dEid != null && docNo != null) {
                beforeDocsMap.put(new ExecDocKey(dEid, docNo), d);
            }
        }
        Map<ExecDocKey, JsonNode> afterDocsMap = new HashMap<>();
        for (JsonNode d : afterDocs) {
            Integer docNo = positiveIntOrNull(d, "doc_no");
            String dEid = RunStateExpectation.textOrNull(d, "execution_id");
            if (dEid != null && docNo != null) {
                afterDocsMap.put(new ExecDocKey(dEid, docNo), d);
            }
        }
        for (Map.Entry<ExecDocKey, JsonNode> entry : beforeDocsMap.entrySet()) {
            JsonNode afterDoc = afterDocsMap.get(entry.getKey());
            if (afterDoc == null || !RunStateExpectation.equalsValueAndKeyOrder(entry.getValue(), afterDoc)) {
                return Optional.of(new Mismatch(
                        "不变量 3 违反：既有 material_docs (" + entry.getKey().executionId()
                                + ", doc_no=" + entry.getKey().docNo() + ") 被篡改或删除（违反 R4/R7）",
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    static Optional<Mismatch> verifyProblemsMonotonicAndResolvedOutcomesImmutable(
            JsonNode before,
            JsonNode after
    ) {
        Optional<Mismatch> baseErr = RunStateExpectation.verifyExistingProblemsImmutableAndStepsMonotonic(
                before,
                after
        );
        if (baseErr.isPresent()) {
            return baseErr;
        }
        Map<ExecProbKey, JsonNode> afterProbsMap = new HashMap<>();
        for (JsonNode p : after.get("problems")) {
            String pEid = RunStateExpectation.textOrNull(p, "execution_id");
            String pid = RunStateExpectation.textOrNull(p, "problem_id");
            if (pEid != null && pid != null) {
                afterProbsMap.put(new ExecProbKey(pEid, pid), p);
            }
        }
        for (JsonNode bp : before.get("problems")) {
            if (bp.has("outcome")) {
                String pEid = RunStateExpectation.textOrNull(bp, "execution_id");
                String pid = RunStateExpectation.textOrNull(bp, "problem_id");
                JsonNode ap = afterProbsMap.get(new ExecProbKey(pEid, pid));
                if (ap == null || !RunStateExpectation.equalsValueAndKeyOrder(bp, ap)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：已有终局 outcome 的既有问题 (" + pEid + ", " + pid + ") 被覆盖或修改",
                            before,
                            after
                    ));
                }
            }
        }
        return Optional.empty();
    }

    static Optional<Mismatch> verifyUnassignedPrefixMonotonic(JsonNode before, JsonNode after) {
        JsonNode bUna = before.get("unassigned");
        JsonNode aUna = after.get("unassigned");
        if (aUna.size() < bUna.size()) {
            return Optional.of(new Mismatch(
                    "不变量 3 违反：既有 unassigned 记录被物理删除（违反 R7）",
                    before,
                    after
            ));
        }
        for (int i = 0; i < bUna.size(); i++) {
            JsonNode bu = bUna.get(i);
            JsonNode au = aUna.get(i);
            String bIid = RunStateExpectation.textOrNull(bu, "instance_id");
            String aIid = RunStateExpectation.textOrNull(au, "instance_id");
            Integer bSeq = positiveIntOrNull(bu, "seq");
            Integer aSeq = positiveIntOrNull(au, "seq");
            String bPos = RunStateExpectation.textOrNull(bu, "position");
            String aPos = RunStateExpectation.textOrNull(au, "position");
            if (!Objects.equals(bIid, aIid) || !Objects.equals(bSeq, aSeq) || !Objects.equals(bPos, aPos)) {
                return Optional.of(new Mismatch(
                        "不变量 3 违反：既有 unassigned[" + i + "] 的 (instance_id, seq, position) 发生篡改或乱序",
                        before,
                        after
                ));
            }
            String bStatus = RunStateExpectation.textOrNull(bu, "status");
            String aStatus = RunStateExpectation.textOrNull(au, "status");
            if ("已消去".equals(bStatus) || "已上报".equals(bStatus)) {
                if (!RunStateExpectation.equalsValueAndKeyOrder(bu, au)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：既有 unassigned[" + i + "] 处于终态 '" + bStatus + "' 后被篡改",
                            before,
                            after
                    ));
                }
            } else if ("待汇总".equals(bStatus)) {
                if (!"待汇总".equals(aStatus) && !"已消去".equals(aStatus) && !"已上报".equals(aStatus)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：既有 unassigned[" + i + "] 流转为非法状态: " + aStatus,
                            before,
                            after
                    ));
                }
            }
        }
        return Optional.empty();
    }

    // =========================================================================
    // 不变量 5 补充：活跃树根数、非运行态执行零记录、列表项序号/聚合状态与问题字段联动
    // =========================================================================

    static Optional<Mismatch> verifyActiveGraphAndProblemFieldLinkage(
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps
    ) {
        Set<String> nonRunningExecIds = new HashSet<>();
        for (JsonNode exNode : after.get("executions")) {
            String exId = RunStateExpectation.textOrNull(exNode, "execution_id");
            String exSt = RunStateExpectation.textOrNull(exNode, "status");
            if (ExecutionStatus.CREATED.label().equals(exSt) || ExecutionStatus.PLANNED.label().equals(exSt)) {
                if (exId != null) {
                    nonRunningExecIds.add(exId);
                }
            }
        }

        Map<String, String> instEidById = new HashMap<>();
        for (JsonNode instNode : after.get("instances")) {
            String iid = RunStateExpectation.textOrNull(instNode, "instance_id");
            String ieid = RunStateExpectation.textOrNull(instNode, "execution_id");
            if (iid != null && ieid != null) {
                instEidById.put(iid, ieid);
            }
            if (nonRunningExecIds.contains(ieid)) {
                return Optional.of(new Mismatch(
                        "不变量 5 违反：状态为已创建/已就绪的执行 " + ieid + " 存在实例记录 " + iid,
                        before,
                        after
                ));
            }
        }
        for (JsonNode uNode : after.get("unassigned")) {
            String uIid = RunStateExpectation.textOrNull(uNode, "instance_id");
            String uEid = instEidById.get(uIid);
            if (uEid != null && nonRunningExecIds.contains(uEid)) {
                return Optional.of(new Mismatch(
                        "不变量 5 违反：状态为已创建/已就绪的执行 " + uEid + " 存在未归属记录",
                        before,
                        after
                ));
            }
        }

        Map<String, Integer> activeRootCountByExec = new HashMap<>();
        Map<ExecPosKey, JsonNode> activeCompByExecPos = new HashMap<>();
        Map<String, JsonNode> activeCompById = new HashMap<>();
        for (JsonNode x : activeComps) {
            String xId = RunStateExpectation.textOrNull(x, "instance_id");
            String xEid = RunStateExpectation.textOrNull(x, "execution_id");
            String xPos = RunStateExpectation.textOrNull(x, "position");
            activeCompById.put(xId, x);
            if (xEid != null && xPos != null) {
                activeCompByExecPos.put(new ExecPosKey(xEid, xPos), x);
            }
            if (!x.has("parent_instance_id")) {
                int count = activeRootCountByExec.merge(xEid, 1, Integer::sum);
                if (count > 1) {
                    return Optional.of(new Mismatch(
                            "不变量 5 违反：执行 " + xEid + " 存在多个未作废存活顶层根实例",
                            before,
                            after
                    ));
                }
            }
        }

        // 父字段 -> 子实例反向绑定核对、列表落地项序号连续递增与聚合状态一致性
        for (JsonNode x : activeComps) {
            String xId = RunStateExpectation.textOrNull(x, "instance_id");
            for (JsonNode fSnap : x.get("fields")) {
                String fname = RunStateExpectation.textOrNull(fSnap, "field");
                String fStatusText = RunStateExpectation.textOrNull(fSnap, "status");
                if ("列表".equals(RunStateExpectation.textOrNull(fSnap, "quantity"))) {
                    JsonNode items = fSnap.get("items");
                    if (items.size() > 0) {
                        int maxRank = -1;
                        for (int idx = 0; idx < items.size(); idx++) {
                            JsonNode it = items.get(idx);
                            Integer iseq = positiveIntOrNull(it, "item_seq");
                            if (iseq == null || iseq != idx + 1) {
                                return Optional.of(new Mismatch(
                                        "不变量 5 违反：实例 " + xId + " 列表字段 " + fname
                                                + " 的 item_seq 未从 1 连续递增",
                                        before,
                                        after
                                ));
                            }
                            FieldStatus itemSt = FieldStatus.tryFromLabel(
                                    RunStateExpectation.textOrNull(it, "status")
                            ).orElse(null);
                            if (itemSt == null) {
                                return Optional.of(new Mismatch(
                                        "不变量 5 违反：列表项状态不合法",
                                        before,
                                        after
                                ));
                            }
                            if (itemSt.aggregationRank() > maxRank) {
                                maxRank = itemSt.aggregationRank();
                            }
                            if ("下层实例".equals(RunStateExpectation.textOrNull(it, "value_kind"))) {
                                String cid = RunStateExpectation.textOrNull(it, "child_instance_id");
                                JsonNode child = activeCompById.get(cid);
                                if (child == null
                                        || !Objects.equals(xId, RunStateExpectation.textOrNull(child, "parent_instance_id"))
                                        || !Objects.equals(fname, RunStateExpectation.textOrNull(child, "parent_field"))
                                        || !Objects.equals(iseq, positiveIntOrNull(child, "item_seq"))) {
                                    return Optional.of(new Mismatch(
                                            "不变量 5 违反：实例 " + xId + " 列表字段 " + fname
                                                    + " 与子实例 " + cid + " 父子绑定不一致",
                                            before,
                                            after
                                    ));
                                }
                            }
                        }
                        FieldStatus listFieldSt = FieldStatus.tryFromLabel(fStatusText).orElse(null);
                        if (listFieldSt == null || listFieldSt.aggregationRank() != maxRank) {
                            return Optional.of(new Mismatch(
                                    "不变量 5 违反：实例 " + xId + " 列表字段 " + fname + " 聚合状态 ("
                                            + fStatusText + ") 与各项状态不一致",
                                    before,
                                    after
                            ));
                        }
                    }
                } else if (fSnap.has("result")) {
                    JsonNode res = fSnap.get("result");
                    String vk = RunStateExpectation.textOrNull(res, "value_kind");
                    if ("下层实例".equals(vk) || "定义数据".equals(vk)) {
                        String cid = RunStateExpectation.textOrNull(res, "child_instance_id");
                        JsonNode child = activeCompById.get(cid);
                        if (child == null
                                || !Objects.equals(xId, RunStateExpectation.textOrNull(child, "parent_instance_id"))
                                || !Objects.equals(fname, RunStateExpectation.textOrNull(child, "parent_field"))
                                || child.has("item_seq")) {
                            return Optional.of(new Mismatch(
                                    "不变量 5 违反：实例 " + xId + " 单值字段 " + fname
                                            + " 与子实例 " + cid + " 父子绑定不一致",
                                    before,
                                    after
                            ));
                        }
                    }
                }
            }
        }

        // 问题交出与字段状态联动
        Map<ExecProbKey, JsonNode> beforeProbsByKey = new HashMap<>();
        for (JsonNode bp : before.get("problems")) {
            String peid = RunStateExpectation.textOrNull(bp, "execution_id");
            String pid = RunStateExpectation.textOrNull(bp, "problem_id");
            if (peid != null && pid != null) {
                beforeProbsByKey.put(new ExecProbKey(peid, pid), bp);
            }
        }
        Map<String, Set<String>> supersededByExec = collectSupersededProblemIdsByExec(after.get("problems"));

        for (JsonNode ap : after.get("problems")) {
            String peid = RunStateExpectation.textOrNull(ap, "execution_id");
            String pid = RunStateExpectation.textOrNull(ap, "problem_id");
            String kind = RunStateExpectation.textOrNull(ap, "kind");
            String ppos = RunStateExpectation.textOrNull(ap, "position");
            String handTo = RunStateExpectation.textOrNull(ap, "hand_to");
            String outcome = RunStateExpectation.textOrNull(ap, "outcome");
            if (peid == null || pid == null || ppos == null) {
                continue;
            }

            if (("未归属".equals(kind) || "派发不足".equals(kind)) && "已交给设计".equals(outcome)) {
                for (JsonNode x : activeComps) {
                    if (peid.equals(RunStateExpectation.textOrNull(x, "execution_id"))) {
                        for (JsonNode f : x.get("fields")) {
                            if (pid.equals(RunStateExpectation.textOrNull(f, "blocked_by_problem"))) {
                                return Optional.of(new Mismatch(
                                        "不变量 5 违反：已交给设计的 '" + kind + "' 问题 " + pid + " 不得阻塞任何字段",
                                        before,
                                        after
                                ));
                            }
                            if ("列表".equals(RunStateExpectation.textOrNull(f, "quantity")) && f.has("items")) {
                                for (JsonNode it : f.get("items")) {
                                    if (pid.equals(RunStateExpectation.textOrNull(it, "blocked_by_problem"))) {
                                        return Optional.of(new Mismatch(
                                                "不变量 5 违反：已交给设计的 '" + kind + "' 问题 " + pid + " 不得阻塞任何列表项",
                                                before,
                                                after
                                        ));
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if ("重复".equals(kind) && "已交给设计".equals(outcome)) {
                int slash = ppos.lastIndexOf('/');
                if (slash > 0) {
                    String hostPos = ppos.substring(0, slash);
                    String fid = ppos.substring(slash + 1);
                    JsonNode host = activeCompByExecPos.get(new ExecPosKey(peid, hostPos));
                    if (host != null) {
                        JsonNode fSnap = findFieldNode(host, fid);
                        if (fSnap != null
                                && (!"受阻".equals(RunStateExpectation.textOrNull(fSnap, "status"))
                                        || !pid.equals(RunStateExpectation.textOrNull(fSnap, "blocked_by_problem")))) {
                            return Optional.of(new Mismatch(
                                    "不变量 5 违反：活跃列表 '重复' 交设计问题 " + pid + " 目标字段 "
                                            + fid + " 未处于 '受阻' 并绑定 blocked_by_problem",
                                    before,
                                    after
                            ));
                        }
                    }
                }
            }

            JsonNode bp = beforeProbsByKey.get(new ExecProbKey(peid, pid));
            boolean wasOpenUser = bp != null
                    && "用户".equals(RunStateExpectation.textOrNull(bp, "hand_to"))
                    && !bp.has("outcome");
            boolean isOpenUser = "用户".equals(handTo)
                    && outcome == null
                    && !supersededByExec.getOrDefault(peid, Set.of()).contains(pid);
            if (isOpenUser && !wasOpenUser) {
                JsonNode directInst = activeCompByExecPos.get(new ExecPosKey(peid, ppos));
                if (directInst != null) {
                    boolean hasAwaiting = false;
                    for (JsonNode f : directInst.get("fields")) {
                        String fst = RunStateExpectation.textOrNull(f, "status");
                        if ("待引导".equals(fst) || "受阻".equals(fst)) {
                            hasAwaiting = true;
                            break;
                        }
                    }
                    if (!hasAwaiting) {
                        return Optional.of(new Mismatch(
                                "不变量 5 违反：交用户未结实例级问题 " + pid + " 所属活跃实例 "
                                        + RunStateExpectation.textOrNull(directInst, "instance_id")
                                        + " 无字段处于 '待引导'",
                                before,
                                after
                        ));
                    }
                } else {
                    int slash = ppos.lastIndexOf('/');
                    if (slash > 0) {
                        String hostPos = ppos.substring(0, slash);
                        String fid = ppos.substring(slash + 1);
                        JsonNode host = activeCompByExecPos.get(new ExecPosKey(peid, hostPos));
                        if (host != null) {
                            JsonNode fSnap = findFieldNode(host, fid);
                            if (fSnap != null && !"待引导".equals(RunStateExpectation.textOrNull(fSnap, "status"))) {
                                return Optional.of(new Mismatch(
                                        "不变量 5 违反：交用户未结问题 " + pid + " 涉及活跃字段 "
                                                + RunStateExpectation.textOrNull(host, "instance_id") + "#" + fid
                                                + " 未处于 '待引导'",
                                        before,
                                        after
                                ));
                            }
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    // =========================================================================
    // 不变量 7：5.8 四项充要条件实例完成与活跃祖先联动守恒
    // =========================================================================

    static Optional<Mismatch> verifyInstanceCompletion58(
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps,
            Set<String> regenAncestorIds,
            String capability
    ) {
        return verifyInstanceCompletion58(before, after, activeComps, regenAncestorIds, capability, false);
    }

    static Optional<Mismatch> verifyInstanceCompletion58(
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps,
            Set<String> regenAncestorIds,
            String capability,
            boolean allowMissingTempInNewlyCompleted
    ) {
        Optional<Mismatch> baseErr = RunStateExpectation.verifyInstanceCompletionAndAncestors(
                before,
                after,
                false,
                false,
                regenAncestorIds,
                capability,
                allowMissingTempInNewlyCompleted
        );
        if (baseErr.isPresent()) {
            return baseErr;
        }

        Map<String, JsonNode> beforeInstById = new HashMap<>();
        for (JsonNode bi : before.get("instances")) {
            String iid = RunStateExpectation.textOrNull(bi, "instance_id");
            if (iid != null) {
                beforeInstById.put(iid, bi);
            }
        }
        Map<String, JsonNode> activeCompMap = new LinkedHashMap<>();
        for (JsonNode x : activeComps) {
            activeCompMap.put(RunStateExpectation.textOrNull(x, "instance_id"), x);
        }

        Map<String, Set<String>> supersededByExec = collectSupersededProblemIdsByExec(after.get("problems"));
        JsonNode afterLogs = after.get("ai_call_logs");
        JsonNode afterProbs = after.get("problems");

        for (JsonNode x : activeComps) {
            String xId = RunStateExpectation.textOrNull(x, "instance_id");
            String xStatus = RunStateExpectation.textOrNull(x, "status");
            if (!"已完成".equals(xStatus)) {
                // 凡处于 "处理中" 的活跃实例，其各级活跃上层祖先均不得为 "已完成"（含 before 已完成未切回处理中的违规情形）
                String curPid = RunStateExpectation.textOrNull(x, "parent_instance_id");
                Set<String> visited = new HashSet<>();
                while (curPid != null && activeCompMap.containsKey(curPid) && visited.add(curPid)) {
                    JsonNode anc = activeCompMap.get(curPid);
                    if ("已完成".equals(RunStateExpectation.textOrNull(anc, "status"))) {
                        return Optional.of(new Mismatch(
                                "不变量 7 违反：活跃子实例 " + xId + " 尚处 '处理中'，其活跃祖先 "
                                        + curPid + " 不得处于 '已完成'",
                                before,
                                after
                        ));
                    }
                    curPid = RunStateExpectation.textOrNull(anc, "parent_instance_id");
                }
            } else {
                JsonNode bPrev = beforeInstById.get(xId);
                boolean newlyCompleted = (bPrev == null || !"已完成".equals(RunStateExpectation.textOrNull(bPrev, "status")));
                String xType = RunStateExpectation.textOrNull(x, "type");
                if (newlyCompleted && xType != null && !InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(xType)) {
                    String xEid = RunStateExpectation.textOrNull(x, "execution_id");
                    String xPos = RunStateExpectation.textOrNull(x, "position");
                    // 条件 ③：after.ai_call_logs 中存在对应该实例 position 的 status == "SUCCESS" "还原检查" 调用日志
                    boolean hasSuccessReconLog = false;
                    for (JsonNode lg : afterLogs) {
                        if (Objects.equals(xEid, RunStateExpectation.textOrNull(lg, "execution_id"))
                                && Objects.equals(xPos, RunStateExpectation.textOrNull(lg, "instance_position"))
                                && "还原检查".equals(RunStateExpectation.textOrNull(lg, "call_kind"))
                                && "SUCCESS".equals(RunStateExpectation.textOrNull(lg, "status"))) {
                            hasSuccessReconLog = true;
                            break;
                        }
                    }
                    if (!hasSuccessReconLog) {
                        return Optional.of(new Mismatch(
                                "不变量 7 违反：新变为 '已完成' 的业务复合实例 " + xId
                                        + " 在 after.ai_call_logs 中缺少 status=SUCCESS 的 '还原检查' 调用日志",
                                before,
                                after
                        ));
                    }
                    // 条件 ④：本执行无挂载在该实例或其字段上的未结有效问题
                    Set<String> supPids = supersededByExec.getOrDefault(xEid, Set.of());
                    for (JsonNode p : afterProbs) {
                        if (!Objects.equals(xEid, RunStateExpectation.textOrNull(p, "execution_id"))) {
                            continue;
                        }
                        String pid = RunStateExpectation.textOrNull(p, "problem_id");
                        if (!p.has("outcome") && !supPids.contains(pid)) {
                            String ppos = RunStateExpectation.textOrNull(p, "position");
                            if (ppos != null && (ppos.equals(xPos) || ppos.startsWith(xPos + "/"))) {
                                return Optional.of(new Mismatch(
                                        "不变量 7 违反：新变为 '已完成' 的实例 " + xId
                                                + " 仍挂载未结有效问题 " + pid,
                                        before,
                                        after
                                ));
                            }
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    // =========================================================================
    // 不变量 8 & 9 & 10：第 7 层 unit.reconstruct 与第 8 层 run.execute / run.resume
    // =========================================================================

    private static Optional<Mismatch> verifyLayer7ReconstructOkAndConvergence(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after,
            List<JsonNode> activeComps
    ) {
        String reconStatus = RunStateExpectation.textOrNull(ok, "status");
        if (reconStatus == null || !ReconstructResult.ALLOWED_STATUSES.contains(reconStatus)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.reconstruct 的 ok.status 取值不合法: " + reconStatus,
                    before,
                    after
            ));
        }
        boolean isDeferred = ReconstructResult.STATUS_DEFERRED.equals(reconStatus);
        List<String> expectedOkKeys = isDeferred ? RECONSTRUCT_DEFERRED_OK_KEYS : RECONSTRUCT_ACTIVE_OK_KEYS;
        List<String> actualOkKeys = RunStateExpectation.actualFieldNames(ok);
        if (!expectedOkKeys.equals(actualOkKeys)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.reconstruct 的 ok 顶层固定键序须为 " + expectedOkKeys
                            + "，实际为 " + actualOkKeys,
                    before,
                    after
            ));
        }

        JsonNode okInst = ok.get("instance");
        if (okInst == null || !okInst.isObject()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.instance 必须是对象", before, after));
        }
        Map<String, JsonNode> afterInstById = new LinkedHashMap<>();
        for (JsonNode x : after.get("instances")) {
            String iid = RunStateExpectation.textOrNull(x, "instance_id");
            if (iid != null) {
                afterInstById.put(iid, x);
            }
        }
        String okInstId = RunStateExpectation.textOrNull(okInst, "instance_id");
        JsonNode afterTargetInst = afterInstById.get(okInstId);
        if (afterTargetInst == null || !RunStateExpectation.equalsValueAndKeyOrder(afterTargetInst, okInst)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.instance 与 after.instances 对应记录不一致",
                    before,
                    after
            ));
        }

        String inputInstId = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "instance_id")
                : null;
        if (inputInstId != null && !Objects.equals(inputInstId, okInstId)) {
            JsonNode origAfterInst = afterInstById.get(inputInstId);
            if (origAfterInst == null
                    || !origAfterInst.path("voided").asBoolean(false)
                    || okInst.path("voided").asBoolean(false)
                    || !Objects.equals(
                            RunStateExpectation.textOrNull(origAfterInst, "execution_id"),
                            RunStateExpectation.textOrNull(okInst, "execution_id")
                    )) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：未发生合法作废重建时 ok.instance.instance_id (" + okInstId
                                + ") 必须等于 input.instance_id (" + inputInstId + ")",
                        before,
                        after
                ));
            }
        }

        String targetEid = RunStateExpectation.textOrNull(okInst, "execution_id");
        if (!isDeferred) {
            Optional<Mismatch> detailErr = verifyReconstructActivePayloadArrays(
                    reconStatus,
                    ok,
                    targetEid,
                    before,
                    after
            );
            if (detailErr.isPresent()) {
                return detailErr;
            }
        }

        Optional<Mismatch> unaSliceErr = verifyOkUnassignedSliceAndOrder(
                UnitErrorCode.CAP_RECONSTRUCT,
                ok.get("unassigned"),
                targetEid,
                afterInstById,
                before,
                after
        );
        if (unaSliceErr.isPresent()) {
            return unaSliceErr;
        }

        // unit.reconstruct 的 ok.problems 等于本次调用新增问题切片
        Set<String> beforeProbIdsInExec = new HashSet<>();
        for (JsonNode bp : before.get("problems")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(bp, "execution_id"))) {
                String pid = RunStateExpectation.textOrNull(bp, "problem_id");
                if (pid != null) {
                    beforeProbIdsInExec.add(pid);
                }
            }
        }
        ArrayNode expectedNewProbs = NF.arrayNode();
        for (JsonNode ap : after.get("problems")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(ap, "execution_id"))) {
                String pid = RunStateExpectation.textOrNull(ap, "problem_id");
                if (!beforeProbIdsInExec.contains(pid)) {
                    expectedNewProbs.add(ap);
                }
            }
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expectedNewProbs, ok.get("problems"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.reconstruct 的 ok.problems 与本次调用新增问题切片或键序不一致",
                    before,
                    after
            ));
        }

        // 不变量 10：bubble_unassigned 生效且在活跃根实例调用并返回非 "暂缓" ok 响应时的未归属收敛完整检查
        boolean bubble = true;
        if (input != null && input.isObject() && input.has("bubble_unassigned")) {
            JsonNode bNode = input.get("bubble_unassigned");
            if (bNode != null && bNode.isBoolean()) {
                bubble = bNode.booleanValue();
            }
        }
        if (bubble
                && !isDeferred
                && !okInst.has("parent_instance_id")
                && !okInst.path("voided").asBoolean(false)) {
            List<JsonNode> execActiveComps = filterActiveCompsOfExecution(activeComps, targetEid);
            if (!hasAnyPendingField(execActiveComps)
                    && allBusinessCompositesCompletedTerminalRecon(
                            execActiveComps, targetEid, after.get("ai_call_logs")
                    )) {
                Optional<Mismatch> convErr = verifyNoActivePendingUnassigned(
                        UnitErrorCode.CAP_RECONSTRUCT,
                        execActiveComps,
                        before,
                        after
                );
                if (convErr.isPresent()) {
                    return convErr;
                }
            }
        }

        return Optional.empty();
    }

    private static Optional<Mismatch> verifyLayer8ExecuteOrResumeOkAndConvergence(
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

        // 不变量 8：非目标执行的记录完全不变
        Optional<Mismatch> nonTargetErr = verifyNonTargetExecutionsUnchanged(before, after, targetEid);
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

        // 不变量 9：顶层固定 6 键顺序
        List<String> actualOkKeys = RunStateExpectation.actualFieldNames(ok);
        if (!RUN_EXECUTE_OK_KEYS.equals(actualOkKeys)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 " + RUN_EXECUTE_OK_KEYS
                            + "，实际为 " + actualOkKeys,
                    before,
                    after
            ));
        }

        // 不变量 8 & 9：ok.execution 摘要与状态机充要条件
        JsonNode okEx = ok.get("execution");
        Optional<String> exKeyErr = verifyExecutionSummaryStructureAndOrder(okEx, capability + " ok.execution");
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

        List<JsonNode> execActiveComps = filterActiveCompsOfExecution(activeComps, targetEid);
        JsonNode activeRoot = null;
        for (JsonNode x : execActiveComps) {
            if (!x.has("parent_instance_id")) {
                activeRoot = x;
                break;
            }
        }
        if (activeRoot == null) {
            return Optional.of(new Mismatch(
                    "不变量 8/9 违反：执行 " + targetEid + " 缺少未作废存活根实例",
                    before,
                    after
            ));
        }

        Map<String, Set<String>> supersededByExec = collectSupersededProblemIdsByExec(after.get("problems"));
        Set<String> supPids = supersededByExec.getOrDefault(targetEid, Set.of());
        boolean hasUnresolvedProb = false;
        for (JsonNode p : after.get("problems")) {
            if (targetEid.equals(RunStateExpectation.textOrNull(p, "execution_id"))) {
                String pid = RunStateExpectation.textOrNull(p, "problem_id");
                if (!p.has("outcome") && !supPids.contains(pid)) {
                    hasUnresolvedProb = true;
                    break;
                }
            }
        }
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

        String okExStatus = RunStateExpectation.textOrNull(okEx, "status");
        String okExOutcome = RunStateExpectation.textOrNull(okEx, "outcome");
        if (!hasPending && !hasGuide && !hasBlocked && !hasMissing) {
            if (!"已完成".equals(RunStateExpectation.textOrNull(activeRoot, "status"))
                    || hasUnresolvedProb
                    || !ExecutionStatus.ENDED.label().equals(okExStatus)
                    || !ExecutionOutcome.COMPLETED.label().equals(okExOutcome)) {
                return Optional.of(new Mismatch(
                        "不变量 8 违反：全树已确认无异常，执行应为 已结束/完成（实际 rootStatus="
                                + RunStateExpectation.textOrNull(activeRoot, "status")
                                + ", hasUnresolvedProb=" + hasUnresolvedProb
                                + ", status=" + okExStatus + ", outcome=" + okExOutcome + "）",
                        before,
                        after
                ));
            }
        } else if (!hasPending && !hasGuide && hasBlocked) {
            if (!ExecutionStatus.ENDED.label().equals(okExStatus)
                    || !ExecutionOutcome.INCOMPLETE.label().equals(okExOutcome)) {
                return Optional.of(new Mismatch(
                        "不变量 8 违反：全树无待处理/待引导且含受阻字段，执行应为 已结束/未完成（实际 status="
                                + okExStatus + ", outcome=" + okExOutcome + "）",
                        before,
                        after
                ));
            }
        } else {
            if (!ExecutionStatus.RUNNING.label().equals(okExStatus) || okEx.has("outcome")) {
                return Optional.of(new Mismatch(
                        "不变量 8 违反：活跃树仍含待引导或待确认暂缺，执行应保持 执行中（实际 status="
                                + okExStatus + ", outcome=" + okExOutcome + "）",
                        before,
                        after
                ));
            }
        }

        // 不变量 9：root_instance_id、rendered_root、instances、problems、unassigned 同源核对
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
            InstanceRenderContext renderCtx = buildRenderContextFromAfterSnapshot(after, targetEid);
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
        if (!RunStateExpectation.equalsValueAndKeyOrder(expInsts, ok.get("instances"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.instances 与 after.instances 按 execution_id 过滤列表不一致",
                    before,
                    after
            ));
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expProbs, ok.get("problems"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.problems 与 after.problems 按 execution_id 过滤列表不一致",
                    before,
                    after
            ));
        }

        Optional<Mismatch> unaSliceErr = verifyOkUnassignedSliceAndOrder(
                capability,
                ok.get("unassigned"),
                targetEid,
                afterInstById,
                before,
                after
        );
        if (unaSliceErr.isPresent()) {
            return unaSliceErr;
        }

        // 不变量 10：无 "待处理" 字段时活跃树必须全部完成终态还原检查且无活跃实例残留 "待汇总"
        if (!hasAnyPendingField(execActiveComps)) {
            if (!allBusinessCompositesCompletedTerminalRecon(
                    execActiveComps, targetEid, after.get("ai_call_logs")
            )) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + capability + " 正常返回且无待处理字段，但存在活跃实例尚未完成终态还原检查",
                        before,
                        after
                ));
            }
            Optional<Mismatch> convErr = verifyNoActivePendingUnassigned(
                    capability,
                    execActiveComps,
                    before,
                    after
            );
            if (convErr.isPresent()) {
                return convErr;
            }
        }

        return Optional.empty();
    }

    // =========================================================================
    // 不变量 9 & 10 明细结构与自洽校验辅助方法
    // =========================================================================

    static Optional<Mismatch> verifyNonTargetExecutionsUnchanged(
            JsonNode before,
            JsonNode after,
            String targetEid
    ) {
        JsonNode bExecs = before.get("executions");
        JsonNode aExecs = after.get("executions");
        if (aExecs.size() != bExecs.size()) {
            return Optional.of(new Mismatch(
                    "不变量 8 违反：第 8 层执行调用不得增删 executions 行",
                    before,
                    after
            ));
        }
        for (int i = 0; i < bExecs.size(); i++) {
            JsonNode be = bExecs.get(i);
            JsonNode ae = aExecs.get(i);
            String bEid = RunStateExpectation.textOrNull(be, "execution_id");
            String aEid = RunStateExpectation.textOrNull(ae, "execution_id");
            if (!Objects.equals(bEid, aEid)) {
                return Optional.of(new Mismatch(
                        "不变量 8 违反：executions 记录顺序或标识发生改变",
                        before,
                        after
                ));
            }
            if (!Objects.equals(targetEid, bEid)) {
                if (!RunStateExpectation.equalsValueAndKeyOrder(be, ae)) {
                    return Optional.of(new Mismatch(
                            "不变量 8 违反：非目标执行 " + bEid + " 的记录被篡改",
                            before,
                            after
                    ));
                }
            } else {
                for (String immKey : List.of("execution_id", "root_instance_id", "stage", "entry_type", "plan")) {
                    if (be.has(immKey) != ae.has(immKey)
                            || (be.has(immKey)
                                    && !RunStateExpectation.equalsValueAndKeyOrder(be.get(immKey), ae.get(immKey)))) {
                        return Optional.of(new Mismatch(
                                "不变量 8 违反：目标执行 " + targetEid + " 的不可变属性 " + immKey + " 被篡改",
                                before,
                                after
                        ));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Mismatch> verifyReconstructActivePayloadArrays(
            String reconStatus,
            JsonNode ok,
            String targetEid,
            JsonNode before,
            JsonNode after
    ) {
        String rendered = RunStateExpectation.textOrNull(ok, "rendered_sentence");
        if (!InstRuntimeService.isPlainTextValid(rendered, true)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.rendered_sentence 必须是非空白无控制字符文本",
                    before,
                    after
            ));
        }

        Map<Integer, Integer> docCharCounts = collectDocCharCountsOfExecution(after.get("material_docs"), targetEid);

        JsonNode covArr = ok.get("covered");
        if (covArr == null || !covArr.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.covered 必须是数组", before, after));
        }
        for (int i = 0; i < covArr.size(); i++) {
            JsonNode c = covArr.get(i);
            String label = "ok.covered[" + i + "]";
            if (c == null || !c.isObject()) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + " 必须是对象", before, after));
            }
            Optional<String> ordErr = UnitStateExpectation.verifyOrderedKeys(
                    c, COVERED_ENTRY_ORDER, COVERED_ENTRY_REQUIRED, label
            );
            if (ordErr.isPresent()) {
                return Optional.of(new Mismatch("不变量 9 违反：" + ordErr.get(), before, after));
            }
            String fid = RunStateExpectation.textOrNull(c, "field");
            if (fid == null || !LexChars.isIdentifier(fid)) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + ".field 词法不合法", before, after));
            }
            boolean hasQuote = c.has("quote");
            boolean hasPos = c.has("position");
            if (hasQuote != hasPos) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 的 quote 与 position 必须同现或同省",
                        before,
                        after
                ));
            }
            if (hasQuote) {
                String quote = RunStateExpectation.textOrNull(c, "quote");
                String pos = RunStateExpectation.textOrNull(c, "position");
                if (quote == null || quote.isEmpty() || quote.indexOf('\0') >= 0
                        || !isValidMaterialRangeInDocs(pos, docCharCounts)) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " 的 quote 或片段 position 不合法",
                            before,
                            after
                    ));
                }
            }
        }

        JsonNode omiArr = ok.get("omitted");
        if (omiArr == null || !omiArr.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.omitted 必须是数组", before, after));
        }
        if ((ReconstructResult.STATUS_PASSED.equals(reconStatus)
                || ReconstructResult.STATUS_PASSED_AFTER_RETRY.equals(reconStatus))
                && !omiArr.isEmpty()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：status=" + reconStatus + " 时 ok.omitted 必须为空数组",
                    before,
                    after
            ));
        }
        if (ReconstructResult.STATUS_FAILED_AWAITING_GUIDE.equals(reconStatus) && omiArr.isEmpty()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：status=未通过（待引导） 时 ok.omitted 必须非空",
                    before,
                    after
            ));
        }
        for (int i = 0; i < omiArr.size(); i++) {
            JsonNode o = omiArr.get(i);
            String label = "ok.omitted[" + i + "]";
            if (o == null || !o.isObject()
                    || !OMITTED_ENTRY_KEYS.equals(RunStateExpectation.actualFieldNames(o))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 固定键序须为 " + OMITTED_ENTRY_KEYS,
                        before,
                        after
                ));
            }
            String fid = RunStateExpectation.textOrNull(o, "field");
            String quote = RunStateExpectation.textOrNull(o, "quote");
            String pos = RunStateExpectation.textOrNull(o, "position");
            String reason = RunStateExpectation.textOrNull(o, "reason");
            if (fid == null || !LexChars.isIdentifier(fid)
                    || quote == null || quote.isEmpty() || quote.indexOf('\0') >= 0
                    || !isValidMaterialRangeInDocs(pos, docCharCounts)
                    || !InstRuntimeService.isPlainTextValid(reason, false)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 字段取值不合法",
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    static Optional<Mismatch> verifyOkUnassignedSliceAndOrder(
            String capability,
            JsonNode okUna,
            String targetEid,
            Map<String, JsonNode> afterInstById,
            JsonNode before,
            JsonNode after
    ) {
        if (okUna == null || !okUna.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.unassigned 必须是数组", before, after));
        }
        for (int i = 0; i < okUna.size(); i++) {
            JsonNode u = okUna.get(i);
            if (u == null || !u.isObject()) {
                return Optional.of(new Mismatch("不变量 9 违反：ok.unassigned[" + i + "] 必须是对象", before, after));
            }
            Optional<String> ordErr = UnitStateExpectation.verifyOrderedKeys(
                    u,
                    UNASSIGNED_EXPORT_ORDER,
                    UNASSIGNED_EXPORT_REQUIRED,
                    "ok.unassigned[" + i + "]"
            );
            if (ordErr.isPresent()) {
                return Optional.of(new Mismatch("不变量 9 违反：" + ordErr.get(), before, after));
            }
        }

        ArrayNode expUna = NF.arrayNode();
        for (JsonNode u : after.get("unassigned")) {
            String uIid = RunStateExpectation.textOrNull(u, "instance_id");
            JsonNode uInst = afterInstById.get(uIid);
            if (uInst != null && Objects.equals(targetEid, RunStateExpectation.textOrNull(uInst, "execution_id"))) {
                expUna.add(u);
            }
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expUna, okUna)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.unassigned 与 after.unassigned 目标执行切片或键序不一致",
                    before,
                    after
            ));
        }
        return Optional.empty();
    }

    static Optional<Mismatch> verifyAfterUnassignedSelfConsistency(
            JsonNode before,
            JsonNode after
    ) {
        Map<String, String> execStatusById = new HashMap<>();
        for (JsonNode ex : after.get("executions")) {
            String eid = RunStateExpectation.textOrNull(ex, "execution_id");
            String st = RunStateExpectation.textOrNull(ex, "status");
            if (eid != null && st != null) {
                execStatusById.put(eid, st);
            }
        }

        Map<ExecDocKey, Integer> docCharCountMap = new HashMap<>();
        for (JsonNode d : after.get("material_docs")) {
            String deid = RunStateExpectation.textOrNull(d, "execution_id");
            Integer dno = positiveIntOrNull(d, "doc_no");
            Integer cc = positiveIntOrNull(d, "char_count");
            if (deid != null && dno != null && cc != null) {
                docCharCountMap.put(new ExecDocKey(deid, dno), cc);
            }
        }

        Map<String, JsonNode> compInstById = new LinkedHashMap<>();
        for (JsonNode inst : after.get("instances")) {
            String iid = RunStateExpectation.textOrNull(inst, "instance_id");
            if (iid != null && "COMPOSITE".equals(RunStateExpectation.textOrNull(inst, "node_kind"))) {
                compInstById.put(iid, inst);
            }
        }

        Map<ExecProbKey, JsonNode> probByKey = new HashMap<>();
        for (JsonNode p : after.get("problems")) {
            String peid = RunStateExpectation.textOrNull(p, "execution_id");
            String pid = RunStateExpectation.textOrNull(p, "problem_id");
            if (peid != null && pid != null) {
                probByKey.put(new ExecProbKey(peid, pid), p);
            }
        }

        Map<String, Integer> seqByInst = new HashMap<>();
        Set<ExecProbKey> seenReportedProbs = new HashSet<>();
        JsonNode afterUna = after.get("unassigned");

        for (int i = 0; i < afterUna.size(); i++) {
            JsonNode u = afterUna.get(i);
            String label = "after.unassigned[" + i + "]";
            if (u == null || !u.isObject()) {
                return Optional.of(new Mismatch("不变量 10 违反：" + label + " 必须是对象", before, after));
            }
            Optional<String> ordErr = UnitStateExpectation.verifyOrderedKeys(
                    u,
                    UNASSIGNED_EXPORT_ORDER,
                    UNASSIGNED_EXPORT_REQUIRED,
                    label
            );
            if (ordErr.isPresent()) {
                return Optional.of(new Mismatch("不变量 9/10 违反：" + ordErr.get(), before, after));
            }

            String iid = RunStateExpectation.textOrNull(u, "instance_id");
            JsonNode inst = compInstById.get(iid);
            String instType = inst != null ? RunStateExpectation.textOrNull(inst, "type") : null;
            if (inst == null
                    || instType == null
                    || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(instType)) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + label + ".instance_id 未命中业务复合实例: " + iid,
                        before,
                        after
                ));
            }
            String eid = RunStateExpectation.textOrNull(inst, "execution_id");
            String exStatus = execStatusById.get(eid);
            if (ExecutionStatus.CREATED.label().equals(exStatus)
                    || ExecutionStatus.PLANNED.label().equals(exStatus)) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + label + " 归属未启动执行 " + eid + " (" + exStatus + ")",
                        before,
                        after
                ));
            }

            int expSeq = seqByInst.getOrDefault(iid, 0) + 1;
            Integer actualSeq = positiveIntOrNull(u, "seq");
            if (actualSeq == null || actualSeq != expSeq) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + label + ".seq 未从 1 连续递增（期望 " + expSeq + "，实际 " + u.get("seq") + "）",
                        before,
                        after
                ));
            }
            seqByInst.put(iid, expSeq);

            String posText = RunStateExpectation.textOrNull(u, "position");
            MaterialPosition mp;
            try {
                mp = MaterialPosition.parse(posText);
            } catch (LexException ex) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + label + ".position 词法不合法: " + posText,
                        before,
                        after
                ));
            }
            if (!mp.hasRange()) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + label + ".position 必须带 起~止 区间: " + posText,
                        before,
                        after
                ));
            }
            Integer docCharCount = docCharCountMap.get(new ExecDocKey(eid, mp.doc()));
            if (docCharCount == null || mp.end() > docCharCount) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + label + ".position 在所属执行素材中不存在或越界: " + posText,
                        before,
                        after
                ));
            }

            String stLabel = RunStateExpectation.textOrNull(u, "status");
            UnassignedStatus st = UnassignedStatus.tryFromLabel(stLabel).orElse(null);
            JsonNode elimBoolNode = u.get("eliminated");
            if (st == null
                    || elimBoolNode == null
                    || !elimBoolNode.isBoolean()
                    || elimBoolNode.booleanValue() != st.eliminatedFlag()) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + label + " 的 status 与 eliminated 布尔标志不一致",
                        before,
                        after
                ));
            }

            switch (st) {
                case PENDING -> {
                    if (u.has("eliminated_by_instance_id")
                            || u.has("eliminated_by_field")
                            || u.has("reported_problem_id")) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + " 待汇总状态携带了多余关联键",
                                before,
                                after
                        ));
                    }
                }
                case ELIMINATED -> {
                    if (u.has("reported_problem_id")
                            || !u.has("eliminated_by_instance_id")
                            || !u.has("eliminated_by_field")) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + " 已消去状态缺少消去关联键或混有 reported_problem_id",
                                before,
                                after
                        ));
                    }
                    String elimIid = RunStateExpectation.textOrNull(u, "eliminated_by_instance_id");
                    String elimFid = RunStateExpectation.textOrNull(u, "eliminated_by_field");
                    JsonNode elimInst = compInstById.get(elimIid);
                    String elimType = elimInst != null ? RunStateExpectation.textOrNull(elimInst, "type") : null;
                    if (elimInst == null
                            || !Objects.equals(eid, RunStateExpectation.textOrNull(elimInst, "execution_id"))
                            || elimType == null
                            || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(elimType)) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + ".eliminated_by_instance_id 非同执行业务复合实例",
                                before,
                                after
                        ));
                    }
                    String dispatchFid = findStrictAncestorDispatchFieldInJson(inst, elimIid, compInstById);
                    if (dispatchFid == null) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + ".eliminated_by_instance_id (" + elimIid
                                        + ") 不是 " + iid + " 的严格祖先",
                                before,
                                after
                        ));
                    }
                    JsonNode elimFieldNode = findFieldNode(elimInst, elimFid);
                    if (elimFid == null
                            || elimFid.isBlank()
                            || elimFid.length() > RunUnassignedRepository.MAX_ELIMINATED_BY_FIELD_IDENT_LENGTH
                            || elimFieldNode == null
                            || !"已确认".equals(RunStateExpectation.textOrNull(elimFieldNode, "status"))
                            || elimFid.equals(dispatchFid)) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + ".eliminated_by_field 非严格祖先上非直接派发的已确认字段: "
                                        + elimFid,
                                before,
                                after
                        ));
                    }
                }
                case REPORTED -> {
                    if (u.has("eliminated_by_instance_id")
                            || u.has("eliminated_by_field")
                            || !u.has("reported_problem_id")) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + " 已上报状态缺少 reported_problem_id 或混有消去关联键",
                                before,
                                after
                        ));
                    }
                    String repPid = RunStateExpectation.textOrNull(u, "reported_problem_id");
                    ExecProbKey pk = new ExecProbKey(eid, repPid);
                    JsonNode prob = probByKey.get(pk);
                    if (prob == null
                            || !"未归属".equals(RunStateExpectation.textOrNull(prob, "kind"))
                            || !"设计".equals(RunStateExpectation.textOrNull(prob, "hand_to"))
                            || !"已交给设计".equals(RunStateExpectation.textOrNull(prob, "outcome"))) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + ".reported_problem_id 未指向同执行已交给设计的 '未归属' 问题",
                                before,
                                after
                        ));
                    }
                    if (!seenReportedProbs.add(pk)) {
                        return Optional.of(new Mismatch(
                                "不变量 10 违反：" + label + ".reported_problem_id 重复关联同一问题: " + repPid,
                                before,
                                after
                        ));
                    }
                }
            }
        }
        return Optional.empty();
    }

    static Optional<Mismatch> verifyNoActivePendingUnassigned(
            String capability,
            List<JsonNode> execActiveComps,
            JsonNode before,
            JsonNode after
    ) {
        Set<String> activeIds = new HashSet<>(execActiveComps.size());
        for (JsonNode x : execActiveComps) {
            String iid = RunStateExpectation.textOrNull(x, "instance_id");
            if (iid != null) {
                activeIds.add(iid);
            }
        }
        for (JsonNode u : after.get("unassigned")) {
            String uIid = RunStateExpectation.textOrNull(u, "instance_id");
            if (activeIds.contains(uIid) && "待汇总".equals(RunStateExpectation.textOrNull(u, "status"))) {
                return Optional.of(new Mismatch(
                        "不变量 10 违反：" + capability + " 活跃实例树已完成终态还原检查且无待处理字段，但活跃实例 "
                                + uIid + " 仍残留 '待汇总' 未归属记录",
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    static boolean allBusinessCompositesCompletedTerminalRecon(
            List<JsonNode> execActiveComps,
            String targetEid,
            JsonNode afterLogs
    ) {
        Map<String, List<JsonNode>> activeBizChildrenByParent = new HashMap<>();
        List<JsonNode> activeBizComps = new ArrayList<>();
        for (JsonNode x : execActiveComps) {
            String ty = RunStateExpectation.textOrNull(x, "type");
            if (ty == null || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(ty)) {
                continue;
            }
            activeBizComps.add(x);
            if (x.has("parent_instance_id")) {
                activeBizChildrenByParent
                        .computeIfAbsent(RunStateExpectation.textOrNull(x, "parent_instance_id"), k -> new ArrayList<>())
                        .add(x);
            }
        }
        for (JsonNode x : activeBizComps) {
            if (!hasCompletedTerminalReconstructInSnapshot(
                    x,
                    targetEid,
                    activeBizChildrenByParent,
                    afterLogs
            )) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasCompletedTerminalReconstructInSnapshot(
            JsonNode inst,
            String targetEid,
            Map<String, List<JsonNode>> activeBizChildrenByParent,
            JsonNode afterLogs
    ) {
        if (inst == null || inst.path("voided").asBoolean(false)) {
            return false;
        }
        for (JsonNode f : inst.get("fields")) {
            if ("待处理".equals(RunStateExpectation.textOrNull(f, "status"))) {
                return false;
            }
        }
        if ("已完成".equals(RunStateExpectation.textOrNull(inst, "status"))) {
            return true;
        }

        String instPos = RunStateExpectation.textOrNull(inst, "position");
        int lastIdx = -1;
        for (int i = afterLogs.size() - 1; i >= 0; i--) {
            JsonNode lg = afterLogs.get(i);
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(lg, "execution_id"))
                    && Objects.equals(instPos, RunStateExpectation.textOrNull(lg, "instance_position"))
                    && "还原检查".equals(RunStateExpectation.textOrNull(lg, "call_kind"))
                    && "SUCCESS".equals(RunStateExpectation.textOrNull(lg, "status"))) {
                lastIdx = i;
                break;
            }
        }
        if (lastIdx < 0) {
            return false;
        }

        Set<String> descPositions = new HashSet<>();
        List<JsonNode> stack = new ArrayList<>(activeBizChildrenByParent.getOrDefault(
                RunStateExpectation.textOrNull(inst, "instance_id"),
                List.of()
        ));
        Set<String> seenIds = new HashSet<>();
        while (!stack.isEmpty()) {
            JsonNode cur = stack.remove(stack.size() - 1);
            String cid = RunStateExpectation.textOrNull(cur, "instance_id");
            if (cid == null || !seenIds.add(cid)) {
                continue;
            }
            String cPos = RunStateExpectation.textOrNull(cur, "position");
            if (cPos != null) {
                descPositions.add(cPos);
            }
            stack.addAll(activeBizChildrenByParent.getOrDefault(cid, List.of()));
        }

        for (int i = lastIdx + 1; i < afterLogs.size(); i++) {
            JsonNode lg = afterLogs.get(i);
            if (!Objects.equals(targetEid, RunStateExpectation.textOrNull(lg, "execution_id"))
                    || !"SUCCESS".equals(RunStateExpectation.textOrNull(lg, "status"))) {
                continue;
            }
            String ck = RunStateExpectation.textOrNull(lg, "call_kind");
            String lpos = RunStateExpectation.textOrNull(lg, "instance_position");
            if ("还原检查".equals(ck) && descPositions.contains(lpos)) {
                return false;
            }
            if (ck != null && GENERATION_CALL_KINDS.contains(ck) && lpos != null) {
                int slash = lpos.lastIndexOf('/');
                String hostPos = slash > 0 ? lpos.substring(0, slash) : lpos;
                if (Objects.equals(instPos, hostPos) || descPositions.contains(hostPos)) {
                    return false;
                }
            }
        }

        for (JsonNode child : activeBizChildrenByParent.getOrDefault(
                RunStateExpectation.textOrNull(inst, "instance_id"),
                List.of()
        )) {
            if (!hasCompletedTerminalReconstructInSnapshot(
                    child,
                    targetEid,
                    activeBizChildrenByParent,
                    afterLogs
            )) {
                return false;
            }
        }
        return true;
    }

    // =========================================================================
    // 基于 after 快照直接构建纯内存 InstanceRenderContext（同源核对 rendered_root）
    // =========================================================================

    static InstanceRenderContext buildRenderContextFromAfterSnapshot(
            JsonNode after,
            String targetEid
    ) {
        Map<String, CompositeTypeDef> typeDefsByName = new HashMap<>();
        for (CompositeTypeDef builtinComp : BuiltinTypes.packageDef().types()) {
            typeDefsByName.put(builtinComp.identifier().format(), builtinComp);
        }
        JsonNode finalizedArr = after.path("library").path("finalized");
        if (finalizedArr.isArray()) {
            for (JsonNode entryJson : finalizedArr) {
                FinalizedEntryReader.FinalizedEntrySpec parsed = FinalizedEntryReader.readEntry(
                        CanonicalJsonPrinter.printJsonNode(entryJson),
                        false
                );
                CompositeTypeDef def = parsed.entry().definition();
                typeDefsByName.put(def.identifier().format() + "@" + parsed.entry().version(), def);
            }
        }

        List<InstanceSnapshot> composites = new ArrayList<>();
        Map<String, InstanceSnapshot> compositeById = new LinkedHashMap<>();
        for (JsonNode instNode : after.get("instances")) {
            if (!Objects.equals(targetEid, RunStateExpectation.textOrNull(instNode, "execution_id"))) {
                continue;
            }
            InstanceSnapshot snap = parseInstanceSnapshotFromJson(instNode);
            composites.add(snap);
            compositeById.put(snap.instanceId(), snap);
        }
        List<InstanceSnapshot> orderedComposites = List.copyOf(composites);

        Map<String, LandedListItem> activeListItemById = new LinkedHashMap<>();
        for (InstanceSnapshot host : orderedComposites) {
            if (host.voided()) {
                continue;
            }
            for (FieldStateSnapshot fState : host.fields()) {
                if (fState.quantity() != Quantity.LIST) {
                    continue;
                }
                for (ExtractionResultSnapshot item : fState.items()) {
                    if (item.valueKind() == ValueKind.COMPOSITE) {
                        InstanceSnapshot child = compositeById.get(item.childInstanceId());
                        if (child != null && !child.voided()) {
                            activeListItemById.put(
                                    item.itemId(),
                                    new LandedListItem(host, fState.field(), item, child)
                            );
                        }
                    } else {
                        activeListItemById.put(
                                item.itemId(),
                                new LandedListItem(host, fState.field(), item, null)
                        );
                    }
                }
            }
        }

        return new InstanceRenderContext() {
            @Override
            public List<InstanceSnapshot> queryAllCompositesOrdered() {
                return orderedComposites;
            }

            @Override
            public InstanceSnapshot findComposite(String instanceId) {
                return instanceId == null ? null : compositeById.get(instanceId);
            }

            @Override
            public ChasedActiveItem chaseActiveListItem(String itemId) {
                if (itemId == null) {
                    return null;
                }
                Set<String> seen = new HashSet<>();
                String curId = itemId;
                while (curId != null) {
                    if (!seen.add(curId)) {
                        return null;
                    }
                    LandedListItem landed = activeListItemById.get(curId);
                    if (landed == null) {
                        return null;
                    }
                    if (landed.extraction().valueKind() == ValueKind.REF) {
                        curId = landed.extraction().refTargetId();
                        continue;
                    }
                    return new ChasedActiveItem(landed);
                }
                return null;
            }

            @Override
            public CompositeTypeDef getCompositeTypeDef(String typeName) {
                return typeName == null ? null : typeDefsByName.get(typeName);
            }
        };
    }

    private static InstanceSnapshot parseInstanceSnapshotFromJson(JsonNode node) {
        List<InstanceMaterialEntry> materials = new ArrayList<>();
        for (JsonNode m : node.get("materials")) {
            materials.add(new InstanceMaterialEntry(
                    m.get("position").textValue(),
                    InstanceMaterialSource.tryFromLabel(m.get("source").textValue()).orElseThrow()
            ));
        }
        List<FieldStateSnapshot> fields = new ArrayList<>();
        for (JsonNode f : node.get("fields")) {
            Quantity qty = Quantity.fromLabel(f.get("quantity").textValue()).orElseThrow();
            FieldStatus st = FieldStatus.tryFromLabel(f.get("status").textValue()).orElseThrow();
            String blocked = RunStateExpectation.textOrNull(f, "blocked_by_problem");
            String provBy = RunStateExpectation.textOrNull(f, "provided_by");
            String provWhen = RunStateExpectation.textOrNull(f, "provide_when");
            if (qty == Quantity.LIST) {
                List<ExtractionResultSnapshot> items = new ArrayList<>();
                for (JsonNode it : f.get("items")) {
                    items.add(parseExtractionFromJson(it, true));
                }
                fields.add(new FieldStateSnapshot(
                        f.get("field").textValue(), qty, st, blocked, provBy, provWhen, null, items
                ));
            } else {
                ExtractionResultSnapshot res = f.has("result")
                        ? parseExtractionFromJson(f.get("result"), false)
                        : null;
                fields.add(new FieldStateSnapshot(
                        f.get("field").textValue(), qty, st, blocked, provBy, provWhen, res, null
                ));
            }
        }
        return new InstanceSnapshot(
                node.get("instance_id").textValue(),
                node.get("execution_id").textValue(),
                node.get("position").textValue(),
                InstanceNodeKind.fromCode(node.get("node_kind").textValue()),
                InstanceTypeKind.fromCode(node.get("type_kind").textValue()),
                node.get("type").textValue(),
                RunStateExpectation.textOrNull(node, "parent_instance_id"),
                RunStateExpectation.textOrNull(node, "parent_field"),
                positiveIntOrNull(node, "item_seq"),
                InstanceStatus.tryFromLabel(node.get("status").textValue()).orElseThrow(),
                node.get("voided").booleanValue(),
                RunStateExpectation.textOrNull(node, "void_reason"),
                RunStateExpectation.textOrNull(node, "voided_by"),
                materials,
                fields
        );
    }

    private static ExtractionResultSnapshot parseExtractionFromJson(JsonNode er, boolean isList) {
        JsonNode srcNode = er.get("source");
        ValueSourceKind srcKind = ValueSourceKind.tryFromLabel(srcNode.get("kind").textValue()).orElseThrow();
        List<String> basisPositions = null;
        if (srcKind == ValueSourceKind.INFERENCE) {
            basisPositions = new ArrayList<>();
            for (JsonNode bp : srcNode.get("basis_positions")) {
                basisPositions.add(bp.textValue());
            }
        }
        List<String> mats = new ArrayList<>();
        for (JsonNode mp : srcNode.get("materials")) {
            mats.add(mp.textValue());
        }
        ValueSourceSnapshot srcSnap = new ValueSourceSnapshot(srcKind, basisPositions, mats);

        return new ExtractionResultSnapshot(
                isList ? er.get("item_seq").intValue() : null,
                isList ? er.get("item_id").textValue() : null,
                isList ? er.get("item_position").textValue() : null,
                ValueKind.tryFromLabel(er.get("value_kind").textValue()).orElseThrow(),
                RunStateExpectation.textOrNull(er, "value"),
                RunStateExpectation.textOrNull(er, "child_instance_id"),
                RunStateExpectation.textOrNull(er, "ref_position"),
                RunStateExpectation.textOrNull(er, "ref_target_id"),
                srcSnap,
                FieldStatus.tryFromLabel(er.get("status").textValue()).orElseThrow(),
                RunStateExpectation.textOrNull(er, "blocked_by_problem"),
                RunStateExpectation.textOrNull(er, "provided_by"),
                RunStateExpectation.textOrNull(er, "provide_when")
        );
    }

    // =========================================================================
    // 通用小工具
    // =========================================================================

    static Optional<String> verifyExecutionSummaryStructureAndOrder(JsonNode ex, String label) {
        if (ex == null || !ex.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> ordErr = UnitStateExpectation.verifyOrderedKeys(
                ex,
                EXECUTION_SUMMARY_ORDER,
                EXECUTION_SUMMARY_REQUIRED,
                label
        );
        if (ordErr.isPresent()) {
            return ordErr;
        }
        for (String req : EXECUTION_SUMMARY_REQUIRED) {
            if (RunStateExpectation.textOrNull(ex, req) == null) {
                return Optional.of(label + "." + req + " 必须是字符串");
            }
        }
        String statusText = ex.get("status").textValue();
        ExecutionStatus st;
        try {
            st = ExecutionStatus.fromLabel(statusText);
        } catch (IllegalArgumentException e) {
            return Optional.of(label + ".status 取值不合法: " + statusText);
        }
        if (st == ExecutionStatus.ENDED) {
            String outcomeText = RunStateExpectation.textOrNull(ex, "outcome");
            if (outcomeText == null) {
                return Optional.of(label + " status=已结束 时必须携带 outcome");
            }
            try {
                ExecutionOutcome.fromLabel(outcomeText);
            } catch (IllegalArgumentException e) {
                return Optional.of(label + ".outcome 取值不合法: " + outcomeText);
            }
        } else if (ex.has("outcome")) {
            return Optional.of(label + " status 非已结束时不得携带 outcome");
        }
        if (ex.has("superseded_by") && RunStateExpectation.textOrNull(ex, "superseded_by") == null) {
            return Optional.of(label + ".superseded_by 必须是字符串");
        }
        return Optional.empty();
    }

    static String findStrictAncestorDispatchFieldInJson(
            JsonNode childInst,
            String ancestorIdent,
            Map<String, JsonNode> compInstById
    ) {
        JsonNode cur = childInst;
        Set<String> visited = new HashSet<>();
        while (cur != null && cur.has("parent_instance_id")) {
            String curId = RunStateExpectation.textOrNull(cur, "instance_id");
            if (curId == null || !visited.add(curId)) {
                break;
            }
            String pid = RunStateExpectation.textOrNull(cur, "parent_instance_id");
            String pf = RunStateExpectation.textOrNull(cur, "parent_field");
            if (Objects.equals(ancestorIdent, pid)) {
                return pf;
            }
            cur = compInstById.get(pid);
        }
        return null;
    }

    static Map<String, Set<String>> collectSupersededProblemIdsByExec(JsonNode probsArr) {
        Map<String, Set<String>> map = new HashMap<>();
        for (JsonNode p : probsArr) {
            String peid = RunStateExpectation.textOrNull(p, "execution_id");
            String causePid = RunStateExpectation.textOrNull(p, "cause_problem_id");
            if (peid != null && causePid != null) {
                map.computeIfAbsent(peid, k -> new HashSet<>()).add(causePid);
            }
        }
        return map;
    }

    static List<JsonNode> filterActiveCompsOfExecution(List<JsonNode> activeComps, String targetEid) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode x : activeComps) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(x, "execution_id"))) {
                out.add(x);
            }
        }
        return out;
    }

    static boolean hasAnyPendingField(List<JsonNode> comps) {
        for (JsonNode x : comps) {
            for (JsonNode f : x.get("fields")) {
                if ("待处理".equals(RunStateExpectation.textOrNull(f, "status"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<Integer, Integer> collectDocCharCountsOfExecution(JsonNode docsArr, String targetEid) {
        Map<Integer, Integer> map = new HashMap<>();
        for (JsonNode d : docsArr) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(d, "execution_id"))) {
                Integer dno = positiveIntOrNull(d, "doc_no");
                Integer cc = positiveIntOrNull(d, "char_count");
                if (dno != null && cc != null) {
                    map.put(dno, cc);
                }
            }
        }
        return map;
    }

    private static boolean isValidMaterialRangeInDocs(String posText, Map<Integer, Integer> docCharCounts) {
        if (posText == null) {
            return false;
        }
        final MaterialPosition mp;
        try {
            mp = MaterialPosition.parse(posText);
        } catch (LexException ex) {
            return false;
        }
        if (!mp.hasRange()) {
            return false;
        }
        Integer cc = docCharCounts.get(mp.doc());
        return cc != null && mp.end() <= cc;
    }

    static JsonNode findFieldNode(JsonNode instNode, String fieldName) {
        if (instNode == null || fieldName == null) {
            return null;
        }
        JsonNode fields = instNode.get("fields");
        if (fields != null && fields.isArray()) {
            for (JsonNode f : fields) {
                if (fieldName.equals(RunStateExpectation.textOrNull(f, "field"))) {
                    return f;
                }
            }
        }
        return null;
    }

    static Integer positiveIntOrNull(JsonNode obj, String key) {
        if (obj == null) {
            return null;
        }
        JsonNode child = obj.get(key);
        if (child != null && child.isIntegralNumber() && child.canConvertToInt() && child.intValue() >= 1) {
            return child.intValue();
        }
        return null;
    }
}
