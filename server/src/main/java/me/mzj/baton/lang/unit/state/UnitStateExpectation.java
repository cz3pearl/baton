package me.mzj.baton.lang.unit.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExpectation.Mismatch;
import me.mzj.baton.lang.unit.UnitErrorCode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 阶段 5 第 7 层第 B 级运行态（步骤 5.2 {@code unit.value_field}、步骤 5.3 {@code unit.composite_field}）
 * 后状态强不变量与响应规范键序核验器（实现 {@link PostStateVerifier}，对齐 {@code docs/tests/README.md}
 * 三、9（三）1–10 项与 {@code reference_unit.py#verify_stage5_invariants(..., is_layer8=False)}）：
 * <ul>
 *   <li>不变量 1：{@code after.library == before.library} 且 {@code after.model_instances == before.model_instances}；</li>
 *   <li>不变量 2：错误码归属能力允许白名单，且非调用期三类 AI 错误强制 {@code after == before}（含全部键序）；</li>
 *   <li>不变量 3：第 7 层下 {@code executions} 与 {@code material_docs} 前后逐字节不变；{@code allocated_ids} 前缀无重复（{@code G3}）；
 *       既有 {@code problems} 不删除、固定属性与既有 {@code steps} 前缀不篡改（{@code R7}）；既有 {@code ai_cache} 与
 *       {@code ai_call_logs} 前缀不变且新增调用日志与缓存指纹严格双向耦合守恒；</li>
 *   <li>不变量 4–7：同源复用 {@link RunStateExpectation} 核验 {@code G4}、{@code G1}、{@code G2} 及第 7 层严禁新置实例为 {@code "已完成"}；</li>
 *   <li>不变量 9：核验 {@code ok} 顶层规范键序、{@code ok.instance}（及 {@code ok.child_instance}）与 {@code after.instances}
 *       逐字节一致、{@code child_instance} 与 {@code child_args} 同现/同省及父字段绑定一致性、{@code ok.deferred_checks[*]}
 *       四键顺序与 {@code ok.problems} 新增问题切片一致性。</li>
 * </ul>
 */
public final class UnitStateExpectation implements PostStateVerifier {

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = "unit.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    public static final List<String> TOP_STATE_KEYS = List.of(
            "library",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private static final List<String> VALUE_FIELD_OK_KEYS = List.of(
            "instance",
            "deferred_checks",
            "problems"
    );

    private static final List<String> COMPOSITE_FIELD_NO_CHILD_OK_KEYS = List.of(
            "instance",
            "deferred_checks",
            "problems"
    );

    private static final List<String> COMPOSITE_FIELD_WITH_CHILD_OK_KEYS = List.of(
            "instance",
            "child_instance",
            "child_args",
            "deferred_checks",
            "problems"
    );

    private static final List<String> CHILD_ARG_KEYS = List.of(
            "param",
            "passing_mode",
            "value"
    );

    private static final Set<String> PASSING_MODES = Set.of(
            "按值",
            "按引用"
    );

    private static final List<String> DEFERRED_CHECK_KEYS = List.of(
            "at",
            "scope",
            "form",
            "reason"
    );

    private static final List<String> CACHE_EXPORT_KEYS = List.of(
            "fingerprint",
            "call_kind",
            "prompt_version",
            "model_instance",
            "canonical_input",
            "output"
    );

    private static final List<String> LOG_EXPORT_ORDER = List.of(
            "instance_key",
            "provider_type",
            "model_id",
            "call_kind",
            "prompt_version",
            "fingerprint",
            "cache_hit",
            "execution_id",
            "instance_position",
            "status",
            "prompt",
            "reply",
            "error_message"
    );

    private static final Set<String> LOG_EXPORT_REQUIRED = Set.of(
            "cache_hit",
            "status",
            "prompt"
    );

    private final String capability;

    public UnitStateExpectation(String capability) {
        this.capability = Objects.requireNonNull(capability, "capability");
    }

    public static UnitStateExpectation forCapability(String capability) {
        return new UnitStateExpectation(capability);
    }

    @Override
    public Optional<PostStateMismatch> verify(
            JsonNode input,
            JsonNode actualResponse,
            Map<String, JsonNode> attachments
    ) {
        JsonNode states = attachments != null ? attachments.get(STATE_ATTACHMENT) : null;
        if (states == null) {
            return Optional.of(new PostStateMismatch(
                    "能力没有挂上操作前后的第 7 层运行单元状态快照 (" + STATE_ATTACHMENT + ")",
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
        if (!UnitErrorCode.CAP_VALUE_FIELD.equals(capability)
                && !UnitErrorCode.CAP_COMPOSITE_FIELD.equals(capability)) {
            return Optional.of(new Mismatch("后状态核对尚未支持: " + capability, before, after));
        }

        if (before == null || after == null || !before.isObject() || !after.isObject()) {
            return Optional.of(new Mismatch("操作前后状态快照缺失或非对象", before, after));
        }
        if (!TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(before))
                || !TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(after))) {
            return Optional.of(new Mismatch(
                    "第 B 级状态快照顶层规范键序须为 " + TOP_STATE_KEYS,
                    before,
                    after
            ));
        }
        for (String arrKey : TOP_STATE_KEYS) {
            if ("library".equals(arrKey)) {
                if (!before.get(arrKey).isObject() || !after.get(arrKey).isObject()) {
                    return Optional.of(new Mismatch("状态快照中的 library 须为对象", before, after));
                }
            } else {
                if (!before.get(arrKey).isArray() || !after.get(arrKey).isArray()) {
                    return Optional.of(new Mismatch("状态快照中的 " + arrKey + " 须为数组", before, after));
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

        // ==================== 不变量 2：错误码白名单与非调用期 AI 错误零副作用 ====================
        boolean isErrorResponse = response.has("error");
        if (isErrorResponse) {
            if (!List.of("error").equals(RunStateExpectation.actualFieldNames(response))
                    || !response.get("error").isTextual()) {
                return Optional.of(new Mismatch("错误响应顶层结构或键不合规范", before, after));
            }
            String errText = response.get("error").textValue();
            UnitErrorCode parsedCode;
            try {
                parsedCode = UnitErrorCode.valueOf(errText);
            } catch (IllegalArgumentException ex) {
                return Optional.of(new Mismatch("错误响应返回了未知错误码: " + errText, before, after));
            }
            if (!UnitErrorCode.allowedForCapability(capability).contains(parsedCode)) {
                return Optional.of(new Mismatch(
                        "错误码 " + errText + " 不在能力 " + capability + " 的允许白名单内",
                        before,
                        after
                ));
            }
            if (!parsedCode.isInvocationAiError()) {
                return RunStateExpectation.compare(
                        "不变量 2 违反：非 AI 调用期报错 (" + errText + ") 后状态未回滚至 before",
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

        // ==================== 不变量 3：单调追加与不可篡改守恒（R1、R4、R7、G3） ====================
        Optional<Mismatch> allocErr = RunStateExpectation.verifyAllocatedIdsMonotonicAndUnique(before, after);
        if (allocErr.isPresent()) {
            return allocErr;
        }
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

        Optional<Mismatch> structErr = RunStateExpectation.verifyAfterInstancesAndProblemsStructure(before, after);
        if (structErr.isPresent()) {
            return structErr;
        }

        Optional<Mismatch> probImmErr =
                RunStateExpectation.verifyExistingProblemsImmutableAndStepsMonotonic(before, after);
        if (probImmErr.isPresent()) {
            return probImmErr;
        }

        Optional<Mismatch> aiLedgerErr = verifyAiCacheAndLogsMonotonicAndCoupled(before, after);
        if (aiLedgerErr.isPresent()) {
            return aiLedgerErr;
        }

        // ==================== 不变量 4–7：G4、G1、G2 与第 7 层实例完成守恒 ====================
        Set<String> regenAncestorIds = new HashSet<>();
        Optional<Mismatch> g4Err = RunStateExpectation.verifyG4AndCollectRegenAncestors(before, after, regenAncestorIds);
        if (g4Err.isPresent()) {
            return g4Err;
        }
        List<JsonNode> activeComps = new ArrayList<>();
        Optional<Mismatch> g1g2Err = RunStateExpectation.verifyG1AndG2ActiveInstanceGraph(before, after, activeComps);
        if (g1g2Err.isPresent()) {
            return g1g2Err;
        }
        Optional<Mismatch> compErr = RunStateExpectation.verifyInstanceCompletionAndAncestors(
                before,
                after,
                true,
                false,
                regenAncestorIds,
                capability
        );
        if (compErr.isPresent()) {
            return compErr;
        }

        if (isErrorResponse) {
            return Optional.empty();
        }

        // ==================== 不变量 9：输出与库表同源一致及递归固定键序 ====================
        JsonNode ok = response.get("ok");
        List<String> okKeys = RunStateExpectation.actualFieldNames(ok);
        if (UnitErrorCode.CAP_VALUE_FIELD.equals(capability)) {
            if (!VALUE_FIELD_OK_KEYS.equals(okKeys)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 " + VALUE_FIELD_OK_KEYS
                                + "，实际为 " + okKeys,
                        before,
                        after
                ));
            }
        } else {
            if (!COMPOSITE_FIELD_NO_CHILD_OK_KEYS.equals(okKeys)
                    && !COMPOSITE_FIELD_WITH_CHILD_OK_KEYS.equals(okKeys)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 "
                                + COMPOSITE_FIELD_NO_CHILD_OK_KEYS + " 或 " + COMPOSITE_FIELD_WITH_CHILD_OK_KEYS
                                + "（child_instance 与 child_args 必须同现或同省），实际为 " + okKeys,
                        before,
                        after
                ));
            }
        }

        JsonNode okInst = ok.get("instance");
        if (okInst == null || !okInst.isObject()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.instance 必须是对象", before, after));
        }
        String okInstId = RunStateExpectation.textOrNull(okInst, "instance_id");
        String inputInstId = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "instance_id")
                : null;
        if (inputInstId != null && !Objects.equals(inputInstId, okInstId)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.instance.instance_id (" + okInstId
                            + ") 与 input.instance_id (" + inputInstId + ") 不一致",
                    before,
                    after
            ));
        }

        Map<String, JsonNode> afterInstById = new LinkedHashMap<>();
        for (JsonNode x : after.get("instances")) {
            String xId = RunStateExpectation.textOrNull(x, "instance_id");
            if (xId != null) {
                afterInstById.put(xId, x);
            }
        }
        JsonNode afterTargetInst = afterInstById.get(okInstId);
        if (afterTargetInst == null || !RunStateExpectation.equalsValueAndKeyOrder(afterTargetInst, okInst)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.instance 与 after.instances 对应记录取值或规范键序不一致",
                    before,
                    after
            ));
        }

        if (UnitErrorCode.CAP_COMPOSITE_FIELD.equals(capability)) {
            Optional<Mismatch> compSpecificErr = verifyCompositeFieldSpecificInvariant9(
                    input,
                    ok,
                    okInst,
                    okInstId,
                    before,
                    after,
                    afterInstById
            );
            if (compSpecificErr.isPresent()) {
                return compSpecificErr;
            }
        }

        JsonNode defChecks = ok.get("deferred_checks");
        if (defChecks == null || !defChecks.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.deferred_checks 必须是数组", before, after));
        }
        for (int i = 0; i < defChecks.size(); i++) {
            JsonNode dc = defChecks.get(i);
            String label = "ok.deferred_checks[" + i + "]";
            if (dc == null || !dc.isObject() || !DEFERRED_CHECK_KEYS.equals(RunStateExpectation.actualFieldNames(dc))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 固定键序须为 " + DEFERRED_CHECK_KEYS,
                        before,
                        after
                ));
            }
            for (String k : DEFERRED_CHECK_KEYS) {
                if (RunStateExpectation.textOrNull(dc, k) == null) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + "." + k + " 必须是字符串",
                            before,
                            after
                    ));
                }
            }
        }

        String targetEid = RunStateExpectation.textOrNull(okInst, "execution_id");
        Set<String> beforeProblemIdsInExec = new HashSet<>();
        for (JsonNode bp : before.get("problems")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(bp, "execution_id"))) {
                String pid = RunStateExpectation.textOrNull(bp, "problem_id");
                if (pid != null) {
                    beforeProblemIdsInExec.add(pid);
                }
            }
        }
        ArrayNode expectedNewProbs = NF.arrayNode();
        for (JsonNode ap : after.get("problems")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(ap, "execution_id"))) {
                String pid = RunStateExpectation.textOrNull(ap, "problem_id");
                if (!beforeProblemIdsInExec.contains(pid)) {
                    expectedNewProbs.add(ap);
                }
            }
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expectedNewProbs, ok.get("problems"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + capability + " 的 ok.problems 与本次新增问题切片或键序不一致",
                    before,
                    after
            ));
        }

        return Optional.empty();
    }

    private static Optional<Mismatch> verifyCompositeFieldSpecificInvariant9(
            JsonNode input,
            JsonNode ok,
            JsonNode okInst,
            String okInstId,
            JsonNode before,
            JsonNode after,
            Map<String, JsonNode> afterInstById
    ) {
        String inputField = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "field")
                : null;

        if (!ok.has("child_instance")) {
            if (after.get("instances").size() != before.get("instances").size()
                    || after.get("allocated_ids").size() != before.get("allocated_ids").size()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.composite_field 未返回 child_instance 时必须零子实例创建且零标识消耗",
                        before,
                        after
                ));
            }
            return Optional.empty();
        }

        JsonNode okChild = ok.get("child_instance");
        if (okChild == null || !okChild.isObject()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.child_instance 必须是对象", before, after));
        }
        String okChildId = RunStateExpectation.textOrNull(okChild, "instance_id");
        Set<String> beforeInstIds = new HashSet<>();
        for (JsonNode bi : before.get("instances")) {
            String bid = RunStateExpectation.textOrNull(bi, "instance_id");
            if (bid != null) {
                beforeInstIds.add(bid);
            }
        }
        if (okChildId == null || beforeInstIds.contains(okChildId)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.child_instance 必须是本次新创建的子实例: " + okChildId,
                    before,
                    after
            ));
        }

        JsonNode afterChild = afterInstById.get(okChildId);
        if (afterChild == null || !RunStateExpectation.equalsValueAndKeyOrder(afterChild, okChild)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.child_instance 与 after.instances 对应记录取值或规范键序不一致",
                    before,
                    after
            ));
        }
        if (okChild.path("voided").asBoolean(true)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.child_instance 必须是未作废活跃子实例: " + okChildId,
                    before,
                    after
            ));
        }

        String childParentId = RunStateExpectation.textOrNull(okChild, "parent_instance_id");
        String childParentField = RunStateExpectation.textOrNull(okChild, "parent_field");
        if (!Objects.equals(okInstId, childParentId)
                || (inputField != null && !Objects.equals(inputField, childParentField))
                || okChild.has("item_seq")) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.child_instance 的 parent_instance_id / parent_field / item_seq 与目标单值复合字段不匹配",
                    before,
                    after
            ));
        }

        String targetField = inputField != null ? inputField : childParentField;
        JsonNode parentFieldSnap = null;
        JsonNode fieldsArr = okInst.get("fields");
        if (fieldsArr != null && fieldsArr.isArray()) {
            for (JsonNode fNode : fieldsArr) {
                if (Objects.equals(targetField, RunStateExpectation.textOrNull(fNode, "field"))) {
                    parentFieldSnap = fNode;
                    break;
                }
            }
        }
        if (parentFieldSnap == null || !parentFieldSnap.has("result") || !parentFieldSnap.get("result").isObject()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：父实例目标字段 " + targetField + " 未包含已绑定子实例的 result 对象",
                    before,
                    after
            ));
        }
        JsonNode parentRes = parentFieldSnap.get("result");
        if (!"下层实例".equals(RunStateExpectation.textOrNull(parentRes, "value_kind"))
                || !Objects.equals(okChildId, RunStateExpectation.textOrNull(parentRes, "child_instance_id"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：父实例字段 " + targetField + " 的 result 未指向 ok.child_instance (" + okChildId + ")",
                    before,
                    after
            ));
        }

        JsonNode childArgs = ok.get("child_args");
        if (childArgs == null || !childArgs.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.child_args 必须是数组", before, after));
        }
        for (int i = 0; i < childArgs.size(); i++) {
            JsonNode ca = childArgs.get(i);
            String label = "ok.child_args[" + i + "]";
            if (ca == null || !ca.isObject() || !CHILD_ARG_KEYS.equals(RunStateExpectation.actualFieldNames(ca))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 固定键序须为 " + CHILD_ARG_KEYS,
                        before,
                        after
                ));
            }
            String paramName = RunStateExpectation.textOrNull(ca, "param");
            String pmode = RunStateExpectation.textOrNull(ca, "passing_mode");
            JsonNode valNode = ca.get("value");
            if (paramName == null || paramName.isEmpty() || pmode == null || !PASSING_MODES.contains(pmode)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 的 param 或 passing_mode 取值不合法",
                        before,
                        after
                ));
            }
            if (valNode == null || !valNode.isObject() || valNode.isEmpty()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".value 必须是非空结构化绑定对象",
                        before,
                        after
                ));
            }
            String bindKind = RunStateExpectation.textOrNull(valNode, "kind");
            if (!"value".equals(bindKind) && !"ref_list".equals(bindKind)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".value.kind 取值不合法: " + bindKind,
                        before,
                        after
                ));
            }
        }

        return Optional.empty();
    }

    private static Optional<Mismatch> verifyAiCacheAndLogsMonotonicAndCoupled(JsonNode before, JsonNode after) {
        JsonNode bCache = before.get("ai_cache");
        JsonNode aCache = after.get("ai_cache");
        for (int i = 0; i < aCache.size(); i++) {
            JsonNode item = aCache.get(i);
            if (item == null
                    || !item.isObject()
                    || !CACHE_EXPORT_KEYS.equals(RunStateExpectation.actualFieldNames(item))) {
                return Optional.of(new Mismatch(
                        "after.ai_cache[" + i + "] 固定键序须为 " + CACHE_EXPORT_KEYS,
                        before,
                        after
                ));
            }
        }
        if (aCache.size() < bCache.size()) {
            return Optional.of(new Mismatch("不变量 3 违反：既有 ai_cache 前缀被删除", before, after));
        }
        for (int i = 0; i < bCache.size(); i++) {
            if (!RunStateExpectation.equalsValueAndKeyOrder(bCache.get(i), aCache.get(i))) {
                return Optional.of(new Mismatch("不变量 3 违反：既有 ai_cache 前缀被修改", before, after));
            }
        }

        JsonNode bLogs = before.get("ai_call_logs");
        JsonNode aLogs = after.get("ai_call_logs");
        for (int i = 0; i < aLogs.size(); i++) {
            JsonNode item = aLogs.get(i);
            if (item == null || !item.isObject()) {
                return Optional.of(new Mismatch("after.ai_call_logs[" + i + "] 必须是对象", before, after));
            }
            Optional<String> logOrderErr = verifyOrderedKeys(
                    item,
                    LOG_EXPORT_ORDER,
                    LOG_EXPORT_REQUIRED,
                    "after.ai_call_logs[" + i + "]"
            );
            if (logOrderErr.isPresent()) {
                return Optional.of(new Mismatch(logOrderErr.get(), before, after));
            }
        }
        if (aLogs.size() < bLogs.size()) {
            return Optional.of(new Mismatch("不变量 3 违反：既有 ai_call_logs 前缀被删除", before, after));
        }
        for (int i = 0; i < bLogs.size(); i++) {
            if (!RunStateExpectation.equalsValueAndKeyOrder(bLogs.get(i), aLogs.get(i))) {
                return Optional.of(new Mismatch("不变量 3 违反：既有 ai_call_logs 前缀被修改", before, after));
            }
        }

        Map<String, JsonNode> cacheByFp = new LinkedHashMap<>();
        for (JsonNode c : aCache) {
            String fp = RunStateExpectation.textOrNull(c, "fingerprint");
            if (fp != null) {
                cacheByFp.put(fp, c);
            }
        }
        Set<String> knownFps = new LinkedHashSet<>();
        for (JsonNode c : bCache) {
            String fp = RunStateExpectation.textOrNull(c, "fingerprint");
            if (fp != null) {
                knownFps.add(fp);
            }
        }

        for (int i = bLogs.size(); i < aLogs.size(); i++) {
            JsonNode lg = aLogs.get(i);
            String fp = RunStateExpectation.textOrNull(lg, "fingerprint");
            String callKind = RunStateExpectation.textOrNull(lg, "call_kind");
            JsonNode chNode = lg.get("cache_hit");
            String st = RunStateExpectation.textOrNull(lg, "status");
            if (fp == null || callKind == null || chNode == null || !chNode.isBoolean()) {
                return Optional.of(new Mismatch(
                        "不变量 3 违反：运行单元新增 ai_call_logs[" + i + "] 缺少框架调用元数据 (call_kind/fingerprint/cache_hit)",
                        before,
                        after
                ));
            }
            boolean ch = chNode.booleanValue();
            if (!ch && "SUCCESS".equals(st)) {
                if (!cacheByFp.containsKey(fp)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：新增 cache_hit=false & SUCCESS 日志指纹 " + fp + " 未写入 ai_cache",
                            before,
                            after
                    ));
                }
                knownFps.add(fp);
            } else if (!ch && "FAILED".equals(st)) {
                if (knownFps.contains(fp)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：已知缓存指纹 " + fp + " 却产生了 cache_hit=false 的 FAILED 日志",
                            before,
                            after
                    ));
                }
            } else if (ch) {
                if (!knownFps.contains(fp)) {
                    return Optional.of(new Mismatch(
                            "不变量 3 违反：cache_hit=true 日志指纹 " + fp + " 在调用时刻尚不在 ai_cache 中",
                            before,
                            after
                    ));
                }
            }
        }
        if (!knownFps.equals(cacheByFp.keySet())) {
            return Optional.of(new Mismatch(
                    "不变量 3 违反：after.ai_cache 中出现了无对应 SUCCESS 日志的孤儿缓存条目",
                    before,
                    after
            ));
        }

        return Optional.empty();
    }

    private static Optional<String> verifyOrderedKeys(
            JsonNode obj,
            List<String> expectedOrder,
            Set<String> requiredKeys,
            String label
    ) {
        List<String> actual = RunStateExpectation.actualFieldNames(obj);
        for (String req : requiredKeys) {
            if (!obj.has(req)) {
                return Optional.of(label + " 缺少必填键: " + req);
            }
        }
        int lastIdx = -1;
        for (String k : actual) {
            int orderIdx = expectedOrder.indexOf(k);
            if (orderIdx < 0) {
                return Optional.of(label + " 含未允许的键: " + k);
            }
            if (orderIdx <= lastIdx) {
                return Optional.of(label + " 规范键序错误: " + actual);
            }
            lastIdx = orderIdx;
        }
        return Optional.empty();
    }
}
