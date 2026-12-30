package me.mzj.baton.lang.unit.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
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
 * 阶段 5 第 7 层第 B 级运行态（步骤 5.2 {@code unit.value_field}、步骤 5.3 {@code unit.composite_field}、
 * 步骤 5.4 {@code unit.list_field} 与 {@code unit.ref_field}）
 * 后状态强不变量与响应规范键序核验器（实现 {@link PostStateVerifier}，对齐 {@code docs/tests/README.md}
 * 三、9（三）1–10 项与 {@code reference_unit.py#verify_stage5_invariants(..., is_layer8=False)}）：
 * <ul>
 *   <li>不变量 1：{@code after.library == before.library} 且 {@code after.model_instances == before.model_instances}；</li>
 *   <li>不变量 2：错误码归属能力允许白名单，且非调用期三类 AI 错误强制 {@code after == before}（含全部键序）；</li>
 *   <li>不变量 3：第 7 层下 {@code executions} 与 {@code material_docs} 前后逐字节不变；{@code allocated_ids} 前缀无重复（{@code G3}）；
 *       既有 {@code problems} 不删除、固定属性与既有 {@code steps} 前缀不篡改（{@code R7}）；既有 {@code ai_cache} 与
 *       {@code ai_call_logs} 前缀不变且新增调用日志与缓存指纹严格双向耦合守恒；</li>
 *   <li>不变量 4–7：同源复用 {@link RunStateExpectation} 核验 {@code G4}、{@code G1}、{@code G2} 及第 7 层严禁新置实例为 {@code "已完成"}；</li>
 *   <li>不变量 9：核验 {@code ok} 顶层规范键序、{@code ok.instance}（及 {@code ok.child_instance} / {@code ok.child_instances[*]}）与
 *       {@code after.instances} 逐字节一致、各单元专属子实例/列表项双向绑定与 {@code G1} 零废标识守恒、{@code ok.deferred_checks[*]}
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

    public static final List<String> LEVEL_A_TOP_STATE_KEYS = List.of(
            "library",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems"
    );

    private static final List<String> RENDER_OK_KEYS = List.of(
            "instance_id",
            "position",
            "type",
            "rendered"
    );

    private static final List<String> VALUE_FIELD_OK_KEYS = List.of(
            "instance",
            "deferred_checks",
            "problems"
    );

    private static final List<String> LOOKUP_OK_KEYS = List.of(
            "instance",
            "resolution",
            "deferred_checks",
            "problems"
    );

    private static final Set<String> LOOKUP_RESOLUTIONS = Set.of(
            "原文",
            "用户补充",
            "原文（回查）",
            "推断",
            "待引导"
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

    private static final List<String> LIST_FIELD_NO_CHILDREN_OK_KEYS = List.of(
            "instance",
            "deferred_checks",
            "problems"
    );

    private static final List<String> LIST_FIELD_WITH_CHILDREN_OK_KEYS = List.of(
            "instance",
            "child_instances",
            "deferred_checks",
            "problems"
    );

    private static final List<String> TYPE_CHECK_OK_KEYS = List.of(
            "instance",
            "check_results",
            "problems"
    );

    private static final List<String> REGENERATE_TRUE_OK_KEYS = List.of(
            "regenerated",
            "new_target_instance_id",
            "voided_ids",
            "regenerated_fields",
            "cache_hit_count",
            "instances",
            "problems"
    );

    private static final List<String> REGENERATE_FALSE_OK_KEYS = List.of(
            "regenerated",
            "voided_ids",
            "regenerated_fields",
            "cache_hit_count",
            "instances",
            "problems"
    );

    private static final List<String> REGENERATED_FIELD_KEYS = List.of(
            "instance_id",
            "field",
            "position",
            "reason",
            "after_status"
    );

    private static final Set<String> REGENERATED_FIELD_REASONS = Set.of(
            "起点换绑",
            "依赖传播"
    );

    private static final List<String> CHECK_RESULT_ORDER = List.of(
            "check_index",
            "at",
            "form",
            "status",
            "eval_result",
            "problem_id",
            "retried_fields",
            "retry_resolved"
    );

    private static final Set<String> CHECK_RESULT_REQUIRED = Set.of(
            "check_index",
            "at",
            "form",
            "status"
    );

    private static final Set<String> CHECK_FORMS = Set.of(
            "表达式",
            "自然语言"
    );

    private static final Set<String> TYPE_CHECK_STATUSES = Set.of(
            "暂缓",
            "通过",
            "重试后通过",
            "未通过（待引导）"
    );

    private static final Set<String> FAILED_EXPR_EVAL_RESULTS = Set.of(
            "不成立",
            "因空不成立",
            "不清楚"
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

    private static Optional<Mismatch> verifyRender(
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        if (before == null || after == null || !before.isObject() || !after.isObject()) {
            return Optional.of(new Mismatch("操作前后状态快照缺失或非对象", before, after));
        }
        if (!LEVEL_A_TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(before))
                || !LEVEL_A_TOP_STATE_KEYS.equals(RunStateExpectation.actualFieldNames(after))) {
            return Optional.of(new Mismatch(
                    "第 A 级状态快照顶层规范键序须为 " + LEVEL_A_TOP_STATE_KEYS,
                    before,
                    after
            ));
        }
        for (String key : LEVEL_A_TOP_STATE_KEYS) {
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

        Optional<Mismatch> structErr = RunStateExpectation.verifyAfterInstancesAndProblemsStructure(before, after);
        if (structErr.isPresent()) {
            return structErr;
        }

        // 不变量 1 & 不变量 2：纯只读能力无论 ok 或 error 均必须满足 after 与 before 值严格相等且全层键序逐字一致
        if (!JsonResultComparator.equalsStrict(before, after)
                || !CanonicalJsonPrinter.printJsonNode(before)
                        .equals(CanonicalJsonPrinter.printJsonNode(after))) {
            return RunStateExpectation.compare(
                    "不变量 2 违反：纯只读能力 unit.render 执行后状态发生了变化",
                    before,
                    after
            );
        }

        if (response == null || !response.isObject()) {
            return Optional.of(new Mismatch("能力响应缺失或非对象", before, after));
        }

        if (response.has("error")) {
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
            if (!UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_RENDER).contains(parsedCode)) {
                return Optional.of(new Mismatch(
                        "错误码 " + errText + " 不在能力 " + UnitErrorCode.CAP_RENDER + " 的允许白名单内",
                        before,
                        after
                ));
            }
            return Optional.empty();
        }

        if (!List.of("ok").equals(RunStateExpectation.actualFieldNames(response))
                || response.get("ok") == null
                || !response.get("ok").isObject()) {
            return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"] 且取值为对象", before, after));
        }

        // 不变量 9：ok 固定 4 键顺序、类型、词法与 after.instances 目标 COMPOSITE 记录一致性
        JsonNode ok = response.get("ok");
        List<String> okKeys = RunStateExpectation.actualFieldNames(ok);
        if (!RENDER_OK_KEYS.equals(okKeys)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.render 的 ok 顶层固定键序须为 " + RENDER_OK_KEYS
                            + "，实际为 " + okKeys,
                    before,
                    after
            ));
        }
        for (String key : RENDER_OK_KEYS) {
            JsonNode val = ok.get(key);
            if (val == null || !val.isTextual()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.render 的 ok." + key + " 必须是字符串",
                        before,
                        after
                ));
            }
        }

        String okInstId = ok.get("instance_id").textValue();
        if (!LexChars.isInstanceId(okInstId)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.instance_id 词法不合法: " + okInstId,
                    before,
                    after
            ));
        }
        String inputInstId = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "instance_id")
                : null;
        if (!Objects.equals(inputInstId, okInstId)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.instance_id (" + okInstId
                            + ") 与 input.instance_id (" + inputInstId + ") 不一致",
                    before,
                    after
            ));
        }

        JsonNode targetInst = null;
        int matchCount = 0;
        for (JsonNode x : after.get("instances")) {
            if (okInstId.equals(RunStateExpectation.textOrNull(x, "instance_id"))) {
                targetInst = x;
                matchCount++;
            }
        }
        if (matchCount != 1 || targetInst == null) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：after.instances 中未唯一找到目标实例记录: " + okInstId,
                    before,
                    after
            ));
        }
        if (!"COMPOSITE".equals(RunStateExpectation.textOrNull(targetInst, "node_kind"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：after.instances 目标记录 node_kind 须为 COMPOSITE",
                    before,
                    after
            ));
        }
        String targetPos = RunStateExpectation.textOrNull(targetInst, "position");
        if (!Objects.equals(ok.get("position").textValue(), targetPos)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.position (" + ok.get("position").textValue()
                            + ") 与 after.instances 目标记录 position (" + targetPos + ") 不一致",
                    before,
                    after
            ));
        }
        String targetType = RunStateExpectation.textOrNull(targetInst, "type");
        if (!Objects.equals(ok.get("type").textValue(), targetType)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.type (" + ok.get("type").textValue()
                            + ") 与 after.instances 目标记录 type (" + targetType + ") 不一致",
                    before,
                    after
            ));
        }

        return Optional.empty();
    }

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
        if (UnitErrorCode.CAP_RENDER.equals(capability)) {
            return verifyRender(input, response, before, after);
        }
        if (!UnitErrorCode.CAP_VALUE_FIELD.equals(capability)
                && !UnitErrorCode.CAP_COMPOSITE_FIELD.equals(capability)
                && !UnitErrorCode.CAP_LIST_FIELD.equals(capability)
                && !UnitErrorCode.CAP_REF_FIELD.equals(capability)
                && !UnitErrorCode.CAP_TYPE_CHECK.equals(capability)
                && !UnitErrorCode.CAP_REGENERATE.equals(capability)
                && !UnitErrorCode.CAP_LOOKUP.equals(capability)) {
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
        boolean isRegenerateCap = UnitErrorCode.CAP_REGENERATE.equals(capability);
        Optional<Mismatch> compErr = RunStateExpectation.verifyInstanceCompletionAndAncestors(
                before,
                after,
                true,
                isRegenerateCap,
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
        if (isRegenerateCap) {
            Map<String, JsonNode> afterInstByIdForRegen = new LinkedHashMap<>();
            for (JsonNode x : after.get("instances")) {
                String xId = RunStateExpectation.textOrNull(x, "instance_id");
                if (xId != null) {
                    afterInstByIdForRegen.put(xId, x);
                }
            }
            return verifyRegenerateOkResponse(
                    input,
                    ok,
                    before,
                    after,
                    afterInstByIdForRegen,
                    activeComps
            );
        }

        List<String> okKeys = RunStateExpectation.actualFieldNames(ok);
        if (UnitErrorCode.CAP_VALUE_FIELD.equals(capability)
                || UnitErrorCode.CAP_REF_FIELD.equals(capability)) {
            if (!VALUE_FIELD_OK_KEYS.equals(okKeys)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 " + VALUE_FIELD_OK_KEYS
                                + "，实际为 " + okKeys,
                        before,
                        after
                ));
            }
        } else if (UnitErrorCode.CAP_COMPOSITE_FIELD.equals(capability)) {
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
        } else if (UnitErrorCode.CAP_TYPE_CHECK.equals(capability)) {
            if (!TYPE_CHECK_OK_KEYS.equals(okKeys)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 "
                                + TYPE_CHECK_OK_KEYS + "，实际为 " + okKeys,
                        before,
                        after
                ));
            }
        } else if (UnitErrorCode.CAP_LOOKUP.equals(capability)) {
            if (!LOOKUP_OK_KEYS.equals(okKeys)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 "
                                + LOOKUP_OK_KEYS + "，实际为 " + okKeys,
                        before,
                        after
                ));
            }
        } else {
            if (!LIST_FIELD_NO_CHILDREN_OK_KEYS.equals(okKeys)
                    && !LIST_FIELD_WITH_CHILDREN_OK_KEYS.equals(okKeys)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + capability + " 的 ok 顶层固定键序须为 "
                                + LIST_FIELD_NO_CHILDREN_OK_KEYS + " 或 " + LIST_FIELD_WITH_CHILDREN_OK_KEYS
                                + "，实际为 " + okKeys,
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
        } else if (UnitErrorCode.CAP_REF_FIELD.equals(capability)) {
            Optional<Mismatch> refSpecificErr = verifyRefFieldSpecificInvariant9(
                    input,
                    okInst,
                    before,
                    after
            );
            if (refSpecificErr.isPresent()) {
                return refSpecificErr;
            }
        } else if (UnitErrorCode.CAP_LIST_FIELD.equals(capability)) {
            Optional<Mismatch> listSpecificErr = verifyListFieldSpecificInvariant9(
                    input,
                    ok,
                    okInst,
                    okInstId,
                    before,
                    after,
                    afterInstById
            );
            if (listSpecificErr.isPresent()) {
                return listSpecificErr;
            }
        } else if (UnitErrorCode.CAP_TYPE_CHECK.equals(capability)) {
            Optional<Mismatch> tcSpecificErr = verifyTypeCheckSpecificInvariant9(
                    input,
                    ok,
                    before,
                    after
            );
            if (tcSpecificErr.isPresent()) {
                return tcSpecificErr;
            }
        } else if (UnitErrorCode.CAP_LOOKUP.equals(capability)) {
            Optional<Mismatch> lkSpecificErr = verifyLookupSpecificInvariant9(
                    input,
                    ok,
                    okInst,
                    okInstId,
                    before,
                    after
            );
            if (lkSpecificErr.isPresent()) {
                return lkSpecificErr;
            }
        }

        if (!UnitErrorCode.CAP_TYPE_CHECK.equals(capability)) {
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

    private static Optional<Mismatch> verifyRegenerateOkResponse(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after,
            Map<String, JsonNode> afterInstById,
            List<JsonNode> activeComps
    ) {
        JsonNode regenNode = ok.get("regenerated");
        if (regenNode == null || !regenNode.isBoolean()) {
            return Optional.of(new Mismatch("不变量 9 违反：unit.regenerate 的 ok.regenerated 必须是布尔值", before, after));
        }
        boolean regenerated = regenNode.booleanValue();
        List<String> expectedOkKeys = regenerated ? REGENERATE_TRUE_OK_KEYS : REGENERATE_FALSE_OK_KEYS;
        List<String> okKeys = RunStateExpectation.actualFieldNames(ok);
        if (!expectedOkKeys.equals(okKeys)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.regenerate (regenerated=" + regenerated + ") 的 ok 顶层固定键序须为 "
                            + expectedOkKeys + "，实际为 " + okKeys,
                    before,
                    after
            ));
        }

        String inputTargetId = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "target_instance_id")
                : null;
        JsonNode afterOldTarget = inputTargetId != null ? afterInstById.get(inputTargetId) : null;
        if (afterOldTarget == null) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：after.instances 中未找到 input.target_instance_id=" + inputTargetId,
                    before,
                    after
            ));
        }
        String targetEid = RunStateExpectation.textOrNull(afterOldTarget, "execution_id");

        Map<String, JsonNode> beforeInstById = new LinkedHashMap<>();
        for (JsonNode bi : before.get("instances")) {
            String bid = RunStateExpectation.textOrNull(bi, "instance_id");
            if (bid != null) {
                beforeInstById.put(bid, bi);
            }
        }

        List<String> newlyVoidedCompIds = new ArrayList<>();
        for (JsonNode ai : after.get("instances")) {
            String aid = RunStateExpectation.textOrNull(ai, "instance_id");
            if (aid != null && ai.path("voided").asBoolean()) {
                JsonNode bi = beforeInstById.get(aid);
                if (bi == null || !bi.path("voided").asBoolean()) {
                    newlyVoidedCompIds.add(aid);
                }
            }
        }

        JsonNode voidedIdsNode = ok.get("voided_ids");
        if (voidedIdsNode == null || !voidedIdsNode.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.voided_ids 必须是数组", before, after));
        }
        Set<String> afterAllocatedSet = new HashSet<>();
        for (JsonNode alloc : after.get("allocated_ids")) {
            if (alloc != null && alloc.isTextual()) {
                afterAllocatedSet.add(alloc.textValue());
            }
        }
        Set<String> okVoidedSet = new LinkedHashSet<>();
        List<String> okVoidedCompOrder = new ArrayList<>();
        for (int i = 0; i < voidedIdsNode.size(); i++) {
            JsonNode vidNode = voidedIdsNode.get(i);
            if (vidNode == null || !vidNode.isTextual() || !LexChars.isInstanceId(vidNode.textValue())) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok.voided_ids[" + i + "] 必须是合法实例标识",
                        before,
                        after
                ));
            }
            String vid = vidNode.textValue();
            if (!okVoidedSet.add(vid)) {
                return Optional.of(new Mismatch("不变量 9 违反：ok.voided_ids 存在重复标识: " + vid, before, after));
            }
            if (!afterAllocatedSet.contains(vid)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok.voided_ids 包含未在 after.allocated_ids 登记的标识: " + vid,
                        before,
                        after
                ));
            }
            JsonNode afterComp = afterInstById.get(vid);
            if (afterComp != null) {
                if (!afterComp.path("voided").asBoolean()) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：ok.voided_ids 包含未作废的活跃复合实例: " + vid,
                            before,
                            after
                    ));
                }
                okVoidedCompOrder.add(vid);
            }
        }

        if (regenerated) {
            String newTargetId = RunStateExpectation.textOrNull(ok, "new_target_instance_id");
            if (newTargetId == null || !LexChars.isInstanceId(newTargetId) || beforeInstById.containsKey(newTargetId)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok.new_target_instance_id 必须是本次新分配的合法实例标识: " + newTargetId,
                        before,
                        after
                ));
            }
            JsonNode afterNewTarget = afterInstById.get(newTargetId);
            if (afterNewTarget == null
                    || !Objects.equals(targetEid, RunStateExpectation.textOrNull(afterNewTarget, "execution_id"))
                    || afterNewTarget.path("voided").asBoolean()
                    || !"处理中".equals(RunStateExpectation.textOrNull(afterNewTarget, "status"))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok.new_target_instance_id 在 after.instances 中不存在或未处于同执行未作废处理中状态: "
                                + newTargetId,
                        before,
                        after
                ));
            }
            if (!afterOldTarget.path("voided").asBoolean()
                    || !Objects.equals(newTargetId, RunStateExpectation.textOrNull(afterOldTarget, "voided_by"))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：旧目标实例 " + inputTargetId + " 未被作废或其 voided_by 未指向 " + newTargetId,
                        before,
                        after
                ));
            }
            for (String nvId : newlyVoidedCompIds) {
                JsonNode nvInst = afterInstById.get(nvId);
                String actualVby = RunStateExpectation.textOrNull(nvInst, "voided_by");
                if (!Objects.equals(newTargetId, actualVby)) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：本次新置作废复合实例 " + nvId + " 的 voided_by (" + actualVby
                                    + ") 未统一指向 new_target_instance_id (" + newTargetId + ")",
                            before,
                            after
                    ));
                }
            }
            if (okVoidedSet.isEmpty() || !okVoidedCompOrder.equals(newlyVoidedCompIds)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok.voided_ids 中的复合实例序列 (" + okVoidedCompOrder
                                + ") 与本次新增作废复合实例序列 (" + newlyVoidedCompIds + ") 不一致",
                        before,
                        after
                ));
            }
        } else {
            if (!voidedIdsNode.isEmpty() || !newlyVoidedCompIds.isEmpty() || afterOldTarget.path("voided").asBoolean()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：regenerated=false 时不得作废旧目标实例或产生新增作废实例，且 voided_ids 须为空数组",
                        before,
                        after
                ));
            }
        }

        JsonNode rfArr = ok.get("regenerated_fields");
        if (rfArr == null || !rfArr.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.regenerated_fields 必须是数组", before, after));
        }
        if (!regenerated && !rfArr.isEmpty()) {
            return Optional.of(new Mismatch("不变量 9 违反：regenerated=false 时 regenerated_fields 须为空数组", before, after));
        }
        Set<String> activeCompIds = new HashSet<>();
        for (JsonNode ac : activeComps) {
            String acid = RunStateExpectation.textOrNull(ac, "instance_id");
            if (acid != null) {
                activeCompIds.add(acid);
            }
        }
        for (int i = 0; i < rfArr.size(); i++) {
            JsonNode rf = rfArr.get(i);
            String label = "ok.regenerated_fields[" + i + "]";
            if (rf == null || !rf.isObject() || !REGENERATED_FIELD_KEYS.equals(RunStateExpectation.actualFieldNames(rf))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 固定键序须为 " + REGENERATED_FIELD_KEYS,
                        before,
                        after
                ));
            }
            String rfInstId = RunStateExpectation.textOrNull(rf, "instance_id");
            String rfField = RunStateExpectation.textOrNull(rf, "field");
            String rfPos = RunStateExpectation.textOrNull(rf, "position");
            String rfReason = RunStateExpectation.textOrNull(rf, "reason");
            String rfStatus = RunStateExpectation.textOrNull(rf, "after_status");
            if (rfInstId == null || rfField == null || rfPos == null || rfReason == null || rfStatus == null) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + " 各属性均须为字符串", before, after));
            }
            if (!REGENERATED_FIELD_REASONS.contains(rfReason)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".reason 不合法: " + rfReason,
                        before,
                        after
                ));
            }
            JsonNode hostInst = afterInstById.get(rfInstId);
            if (hostInst == null
                    || !activeCompIds.contains(rfInstId)
                    || !Objects.equals(targetEid, RunStateExpectation.textOrNull(hostInst, "execution_id"))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 指向不存在、非同执行或已作废的实例: " + rfInstId,
                        before,
                        after
                ));
            }
            String expectedPos = RunStateExpectation.textOrNull(hostInst, "position") + "/" + rfField;
            if (!Objects.equals(expectedPos, rfPos)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".position (" + rfPos + ") 与宿主字段位置 (" + expectedPos + ") 不一致",
                        before,
                        after
                ));
            }
            JsonNode matchedField = null;
            for (JsonNode fNode : hostInst.path("fields")) {
                if (Objects.equals(rfField, RunStateExpectation.textOrNull(fNode, "field"))) {
                    matchedField = fNode;
                    break;
                }
            }
            if (matchedField == null
                    || !Objects.equals(rfStatus, RunStateExpectation.textOrNull(matchedField, "status"))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".after_status (" + rfStatus + ") 与 after.instances 字段终态不一致",
                        before,
                        after
                ));
            }
        }

        JsonNode chcNode = ok.get("cache_hit_count");
        if (chcNode == null
                || chcNode.isBoolean()
                || !chcNode.isIntegralNumber()
                || !chcNode.canConvertToInt()
                || chcNode.intValue() < 0) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.cache_hit_count 必须是非负整数", before, after));
        }
        int expectedHits = 0;
        JsonNode afterLogs = after.get("ai_call_logs");
        for (int i = before.get("ai_call_logs").size(); i < afterLogs.size(); i++) {
            JsonNode lg = afterLogs.get(i);
            if (lg.path("cache_hit").asBoolean() && "SUCCESS".equals(RunStateExpectation.textOrNull(lg, "status"))) {
                expectedHits++;
            }
        }
        if (chcNode.intValue() != expectedHits) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.regenerate 的 cache_hit_count (" + chcNode.intValue()
                            + ") 与新增成功缓存命中日志数 (" + expectedHits + ") 不一致",
                    before,
                    after
            ));
        }

        ArrayNode expectedExecInstances = NF.arrayNode();
        for (JsonNode ai : after.get("instances")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(ai, "execution_id"))) {
                expectedExecInstances.add(ai);
            }
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expectedExecInstances, ok.get("instances"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.regenerate 的 ok.instances 与 after.instances 同执行过滤列表取值或键序不一致",
                    before,
                    after
            ));
        }

        ArrayNode expectedExecProblems = NF.arrayNode();
        for (JsonNode ap : after.get("problems")) {
            if (Objects.equals(targetEid, RunStateExpectation.textOrNull(ap, "execution_id"))) {
                expectedExecProblems.add(ap);
            }
        }
        if (!RunStateExpectation.equalsValueAndKeyOrder(expectedExecProblems, ok.get("problems"))) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.regenerate 的 ok.problems 与 after.problems 同执行过滤列表取值或键序不一致",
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

    private static Optional<Mismatch> verifyRefFieldSpecificInvariant9(
            JsonNode input,
            JsonNode okInst,
            JsonNode before,
            JsonNode after
    ) {
        if (after.get("instances").size() != before.get("instances").size()
                || after.get("allocated_ids").size() != before.get("allocated_ids").size()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.ref_field 单值引用单元绝不创建新实例且绝不分配 run_ident",
                    before,
                    after
            ));
        }

        String inputField = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "field")
                : null;
        if (inputField != null) {
            JsonNode targetFieldSnap = findFieldSnapshot(okInst, inputField);
            if (targetFieldSnap == null) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok.instance.fields 中未找到目标引用字段: " + inputField,
                        before,
                        after
                ));
            }
            if (targetFieldSnap.has("result")) {
                JsonNode resNode = targetFieldSnap.get("result");
                if (resNode == null
                        || !resNode.isObject()
                        || !"引用".equals(RunStateExpectation.textOrNull(resNode, "value_kind"))) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：unit.ref_field 目标字段 result.value_kind 必须为 \"引用\"",
                            before,
                            after
                    ));
                }
            }
        }

        return Optional.empty();
    }

    private static Optional<Mismatch> verifyListFieldSpecificInvariant9(
            JsonNode input,
            JsonNode ok,
            JsonNode okInst,
            String okInstId,
            JsonNode before,
            JsonNode after,
            Map<String, JsonNode> afterInstById
    ) {
        String targetField = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "field")
                : null;
        if (targetField == null) {
            return Optional.of(new Mismatch("不变量 9 违反：unit.list_field 请求缺少合法 field", before, after));
        }

        String hostType = RunStateExpectation.textOrNull(okInst, "type");
        JsonNode fieldDefJson = findFinalizedFieldDefJson(before, hostType, targetField);
        if (fieldDefJson == null) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：未在 before.library.finalized 中找到宿主类型与列表字段定义: "
                            + hostType + "#" + targetField,
                    before,
                    after
            ));
        }

        String rawTypeText = RunStateExpectation.textOrNull(fieldDefJson, "type");
        boolean isStaticCompositeList = !fieldDefJson.has("ref_target")
                && rawTypeText != null
                && !rawTypeText.startsWith("{")
                && !InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(rawTypeText);

        JsonNode targetFieldSnap = findFieldSnapshot(okInst, targetField);
        if (targetFieldSnap == null
                || !"列表".equals(RunStateExpectation.textOrNull(targetFieldSnap, "quantity"))
                || !targetFieldSnap.has("items")
                || !targetFieldSnap.get("items").isArray()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.instance.fields 中目标列表字段快照缺失或结构非法: " + targetField,
                    before,
                    after
            ));
        }

        String fStatus = RunStateExpectation.textOrNull(targetFieldSnap, "status");
        JsonNode itemsArr = targetFieldSnap.get("items");

        JsonNode bAlloc = before.get("allocated_ids");
        JsonNode aAlloc = after.get("allocated_ids");
        List<String> newAllocatedIds = new ArrayList<>();
        for (int i = bAlloc.size(); i < aAlloc.size(); i++) {
            newAllocatedIds.add(aAlloc.get(i).asText());
        }

        if (!isStaticCompositeList) {
            if (ok.has("child_instances")) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：非静态复合列表（内置值列表或引用列表）严禁输出 ok.child_instances",
                        before,
                        after
                ));
            }
            if (after.get("instances").size() != before.get("instances").size()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：内置值列表或引用列表严禁创建新 COMPOSITE 实例",
                        before,
                        after
                ));
            }
            if (!"已确认".equals(fStatus)) {
                if (!itemsArr.isEmpty() || !newAllocatedIds.isEmpty()) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：未确认落地的列表字段必须保持 items: [] 且零 allocated_ids 消耗 (G1)",
                            before,
                            after
                    ));
                }
                return Optional.empty();
            }

            String expectedVk = fieldDefJson.has("ref_target") ? "引用" : "字面量";
            List<String> itemIds = new ArrayList<>(itemsArr.size());
            for (int i = 0; i < itemsArr.size(); i++) {
                JsonNode it = itemsArr.get(i);
                if (!expectedVk.equals(RunStateExpectation.textOrNull(it, "value_kind"))
                        || it.path("item_seq").asInt(-1) != i + 1) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：已落地列表项 items[" + i + "] 的 value_kind 或 item_seq 不匹配",
                            before,
                            after
                    ));
                }
                itemIds.add(RunStateExpectation.textOrNull(it, "item_id"));
            }
            if (!newAllocatedIds.equals(itemIds)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：已落地值/引用列表新增 allocated_ids (" + newAllocatedIds
                                + ") 与 items[*].item_id (" + itemIds + ") 不一致",
                        before,
                        after
                ));
            }
            return Optional.empty();
        }

        // 静态复合列表分支
        if (!ok.has("child_instances")) {
            if ("已确认".equals(fStatus)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：已确认落地的静态复合列表必须输出 ok.child_instances（含 0 项 []）",
                        before,
                        after
                ));
            }
            if (!itemsArr.isEmpty()
                    || after.get("instances").size() != before.get("instances").size()
                    || !newAllocatedIds.isEmpty()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：落地前失败的静态复合列表必须零新实例创建、items: [] 且零 allocated_ids 消耗 (G1)",
                        before,
                        after
                ));
            }
            return Optional.empty();
        }

        // 已落地静态复合列表（输出了 ok.child_instances）
        boolean validLandedStatus = "已确认".equals(fStatus);
        if (!validLandedStatus && "待引导".equals(fStatus)) {
            String expectedFieldPos = RunStateExpectation.textOrNull(okInst, "position") + "/" + targetField;
            JsonNode probsNode = ok.get("problems");
            if (probsNode != null && probsNode.isArray()) {
                for (JsonNode p : probsNode) {
                    if (Objects.equals(expectedFieldPos, RunStateExpectation.textOrNull(p, "position"))
                            && !p.has("candidate_sources")
                            && !p.has("cause_problem_id")) {
                        validLandedStatus = true;
                        break;
                    }
                }
            }
        }
        if (!validLandedStatus) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：输出了 ok.child_instances 但父列表字段不处于合法已落地状态 (status=" + fStatus + ")",
                    before,
                    after
            ));
        }

        JsonNode okChildren = ok.get("child_instances");
        if (okChildren == null || !okChildren.isArray() || okChildren.size() != itemsArr.size()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.child_instances 必须是长度与目标列表 items 相等的数组",
                    before,
                    after
            ));
        }

        if (okChildren.isEmpty()) {
            if (after.get("instances").size() != before.get("instances").size() || !newAllocatedIds.isEmpty()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：0 项静态复合列表落地时必须零新实例创建且零 allocated_ids 消耗",
                        before,
                        after
                ));
            }
            return Optional.empty();
        }

        Set<String> beforeInstIds = new HashSet<>();
        for (JsonNode bi : before.get("instances")) {
            String bid = RunStateExpectation.textOrNull(bi, "instance_id");
            if (bid != null) {
                beforeInstIds.add(bid);
            }
        }

        for (int i = 0; i < okChildren.size(); i++) {
            JsonNode childSnap = okChildren.get(i);
            String label = "ok.child_instances[" + i + "]";
            if (childSnap == null || !childSnap.isObject()) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + " 必须是对象", before, after));
            }
            String cid = RunStateExpectation.textOrNull(childSnap, "instance_id");
            if (cid == null || beforeInstIds.contains(cid) || childSnap.path("voided").asBoolean(true)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 必须是本次新建的未作废 COMPOSITE 子实例: " + cid,
                        before,
                        after
                ));
            }
            JsonNode afterChild = afterInstById.get(cid);
            if (afterChild == null || !RunStateExpectation.equalsValueAndKeyOrder(afterChild, childSnap)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 与 after.instances 对应记录取值或规范键序不一致",
                        before,
                        after
                ));
            }
            if (!Objects.equals(okInstId, RunStateExpectation.textOrNull(childSnap, "parent_instance_id"))
                    || !Objects.equals(targetField, RunStateExpectation.textOrNull(childSnap, "parent_field"))
                    || !childSnap.has("item_seq")
                    || !childSnap.get("item_seq").isInt()
                    || childSnap.get("item_seq").intValue() != i + 1) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + " 的 parent_instance_id / parent_field / item_seq 与列表槽位不匹配",
                        before,
                        after
                ));
            }

            JsonNode parentItem = itemsArr.get(i);
            if (!"下层实例".equals(RunStateExpectation.textOrNull(parentItem, "value_kind"))
                    || parentItem.path("item_seq").asInt(-1) != i + 1
                    || !Objects.equals(cid, RunStateExpectation.textOrNull(parentItem, "item_id"))
                    || !Objects.equals(cid, RunStateExpectation.textOrNull(parentItem, "child_instance_id"))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：父列表字段 items[" + i + "] 与 " + label + " (" + cid + ") 双向绑定不一致",
                        before,
                        after
                ));
            }
        }

        return Optional.empty();
    }

    private static Optional<Mismatch> verifyTypeCheckSpecificInvariant9(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after
    ) {
        if (after.get("instances").size() != before.get("instances").size()
                || after.get("allocated_ids").size() != before.get("allocated_ids").size()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.type_check 类型校验单元严禁创建新实例且严禁消耗 allocated_ids",
                    before,
                    after
            ));
        }

        Set<String> okProblemIds = new HashSet<>();
        JsonNode okProbs = ok.get("problems");
        if (okProbs != null && okProbs.isArray()) {
            for (JsonNode p : okProbs) {
                String pid = RunStateExpectation.textOrNull(p, "problem_id");
                if (pid != null) {
                    okProblemIds.add(pid);
                }
            }
        }

        JsonNode checkResults = ok.get("check_results");
        if (checkResults == null || !checkResults.isArray()) {
            return Optional.of(new Mismatch("不变量 9 违反：ok.check_results 必须是数组", before, after));
        }

        Integer inputCheckIndex = null;
        if (input != null && input.isObject() && input.has("check_index")) {
            JsonNode ciNode = input.get("check_index");
            if (ciNode != null && ciNode.isIntegralNumber() && ciNode.canConvertToInt() && ciNode.intValue() >= 1) {
                inputCheckIndex = ciNode.intValue();
            }
        }
        if (inputCheckIndex != null && checkResults.size() != 1) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：传入 check_index (" + inputCheckIndex
                            + ") 时 ok.check_results 长度须为 1，实际为 " + checkResults.size(),
                    before,
                    after
            ));
        }

        for (int i = 0; i < checkResults.size(); i++) {
            JsonNode cr = checkResults.get(i);
            String label = "ok.check_results[" + i + "]";
            if (cr == null || !cr.isObject()) {
                return Optional.of(new Mismatch("不变量 9 违反：" + label + " 必须是对象", before, after));
            }
            Optional<String> orderErr = verifyOrderedKeys(cr, CHECK_RESULT_ORDER, CHECK_RESULT_REQUIRED, label);
            if (orderErr.isPresent()) {
                return Optional.of(new Mismatch("不变量 9 违反：" + orderErr.get(), before, after));
            }

            JsonNode ciField = cr.get("check_index");
            int expectedCi = (inputCheckIndex != null) ? inputCheckIndex : (i + 1);
            if (ciField == null
                    || !ciField.isIntegralNumber()
                    || !ciField.canConvertToInt()
                    || ciField.intValue() != expectedCi) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".check_index 期望为 " + expectedCi + "，实际为 " + ciField,
                        before,
                        after
                ));
            }

            String at = RunStateExpectation.textOrNull(cr, "at");
            if (at == null || at.isEmpty() || !at.endsWith("#类型校验" + expectedCi)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".at 必须以 #类型校验" + expectedCi + " 结尾，实际为 " + at,
                        before,
                        after
                ));
            }

            String form = RunStateExpectation.textOrNull(cr, "form");
            if (form == null || !CHECK_FORMS.contains(form)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".form 必须属于 " + CHECK_FORMS + "，实际为 " + form,
                        before,
                        after
                ));
            }

            String status = RunStateExpectation.textOrNull(cr, "status");
            if (status == null || !TYPE_CHECK_STATUSES.contains(status)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".status 必须属于 " + TYPE_CHECK_STATUSES + "，实际为 " + status,
                        before,
                        after
                ));
            }

            if ("暂缓".equals(status)) {
                if (cr.has("eval_result")
                        || cr.has("problem_id")
                        || cr.has("retried_fields")
                        || cr.has("retry_resolved")) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " status=暂缓 时禁止携带 eval_result / problem_id / retried_fields / retry_resolved",
                            before,
                            after
                    ));
                }
            } else if ("通过".equals(status)) {
                if (cr.has("problem_id") || cr.has("retried_fields") || cr.has("retry_resolved")) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " status=通过 时禁止携带 problem_id / retried_fields / retry_resolved",
                            before,
                            after
                    ));
                }
                if ("表达式".equals(form)) {
                    if (!"成立".equals(RunStateExpectation.textOrNull(cr, "eval_result"))) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + " 表达式 status=通过 时 eval_result 必须为 \"成立\"",
                                before,
                                after
                        ));
                    }
                } else if (cr.has("eval_result")) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " 自然语言类型校验禁止携带 eval_result",
                            before,
                            after
                    ));
                }
            } else if ("重试后通过".equals(status)) {
                String pid = RunStateExpectation.textOrNull(cr, "problem_id");
                if (pid == null || pid.isEmpty() || !okProblemIds.contains(pid)) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " status=重试后通过 时 problem_id 必须存在于 ok.problems 中: " + pid,
                            before,
                            after
                    ));
                }
                if ("表达式".equals(form)) {
                    if (!"成立".equals(RunStateExpectation.textOrNull(cr, "eval_result"))) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + " 表达式 status=重试后通过 时 eval_result 必须为 \"成立\"",
                                before,
                                after
                        ));
                    }
                } else if (cr.has("eval_result")) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " 自然语言类型校验禁止携带 eval_result",
                            before,
                            after
                    ));
                }
                Optional<Mismatch> rfErr = validateRetriedFieldsArray(cr.get("retried_fields"), label, before, after);
                if (rfErr.isPresent()) {
                    return rfErr;
                }
                JsonNode rrNode = cr.get("retry_resolved");
                if (rrNode == null || !rrNode.isBoolean() || !rrNode.booleanValue()) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " status=重试后通过 时 retry_resolved 必须为 true",
                            before,
                            after
                    ));
                }
            } else {
                // "未通过（待引导）"
                String pid = RunStateExpectation.textOrNull(cr, "problem_id");
                if (pid == null || pid.isEmpty() || !okProblemIds.contains(pid)) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " status=未通过（待引导） 时 problem_id 必须存在于 ok.problems 中: " + pid,
                            before,
                            after
                    ));
                }
                if ("表达式".equals(form)) {
                    String er = RunStateExpectation.textOrNull(cr, "eval_result");
                    if (er == null || !FAILED_EXPR_EVAL_RESULTS.contains(er)) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + " 表达式 status=未通过（待引导） 时 eval_result 必须属于 "
                                        + FAILED_EXPR_EVAL_RESULTS + "，实际为 " + er,
                                before,
                                after
                        ));
                    }
                } else if (cr.has("eval_result")) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " 自然语言类型校验禁止携带 eval_result",
                            before,
                            after
                    ));
                }
                boolean hasRf = cr.has("retried_fields");
                boolean hasRr = cr.has("retry_resolved");
                if (hasRf != hasRr) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：" + label + " 的 retried_fields 与 retry_resolved 必须同现或同省",
                            before,
                            after
                    ));
                }
                if (hasRf) {
                    Optional<Mismatch> rfErr = validateRetriedFieldsArray(cr.get("retried_fields"), label, before, after);
                    if (rfErr.isPresent()) {
                        return rfErr;
                    }
                    JsonNode rrNode = cr.get("retry_resolved");
                    if (rrNode == null || !rrNode.isBoolean() || rrNode.booleanValue()) {
                        return Optional.of(new Mismatch(
                                "不变量 9 违反：" + label + " status=未通过（待引导） 带重抽记录时 retry_resolved 必须为 false",
                                before,
                                after
                        ));
                    }
                }
            }
        }

        return Optional.empty();
    }

    private static Optional<Mismatch> verifyLookupSpecificInvariant9(
            JsonNode input,
            JsonNode ok,
            JsonNode okInst,
            String okInstId,
            JsonNode before,
            JsonNode after
    ) {
        if (after.get("instances").size() != before.get("instances").size()
                || after.get("allocated_ids").size() != before.get("allocated_ids").size()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.lookup 查找链单元严禁创建新实例且严禁消耗 allocated_ids",
                    before,
                    after
            ));
        }

        String resolution = RunStateExpectation.textOrNull(ok, "resolution");
        if (resolution == null || !LOOKUP_RESOLUTIONS.contains(resolution)) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.lookup 的 ok.resolution 必须属于 " + LOOKUP_RESOLUTIONS
                            + "，实际为 " + ok.get("resolution"),
                    before,
                    after
            ));
        }

        JsonNode beforeInstances = before.get("instances");
        JsonNode afterInstances = after.get("instances");
        JsonNode beforeTargetInst = null;
        for (int i = 0; i < beforeInstances.size(); i++) {
            JsonNode bInst = beforeInstances.get(i);
            JsonNode aInst = afterInstances.get(i);
            String bId = RunStateExpectation.textOrNull(bInst, "instance_id");
            if (Objects.equals(okInstId, bId)) {
                beforeTargetInst = bInst;
            } else if (!RunStateExpectation.equalsValueAndKeyOrder(bInst, aInst)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.lookup 意外修改了非目标实例: " + bId,
                        before,
                        after
                ));
            }
        }
        if (beforeTargetInst == null) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：before.instances 中未找到目标实例: " + okInstId,
                    before,
                    after
            ));
        }

        JsonNode bMats = beforeTargetInst.get("materials");
        JsonNode aMats = okInst.get("materials");
        if (bMats == null || aMats == null || !bMats.isArray() || !aMats.isArray() || aMats.size() < bMats.size()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：unit.lookup 目标实例 materials 前缀丢失",
                    before,
                    after
            ));
        }
        for (int i = 0; i < bMats.size(); i++) {
            if (!RunStateExpectation.equalsValueAndKeyOrder(bMats.get(i), aMats.get(i))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.lookup 篡改了目标实例既有 materials[" + i + "]",
                        before,
                        after
                ));
            }
        }
        if (!"原文（回查）".equals(resolution) && aMats.size() != bMats.size()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：非 '原文（回查）' 结案时目标实例 materials 不得新增条目",
                    before,
                    after
            ));
        }
        if (aMats.size() > bMats.size() + 1) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：单次 unit.lookup 最多只能向目标实例追加 1 条 '回查并入' 素材",
                    before,
                    after
            ));
        }
        for (int i = bMats.size(); i < aMats.size(); i++) {
            JsonNode appended = aMats.get(i);
            if (!"回查并入".equals(RunStateExpectation.textOrNull(appended, "source"))) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.lookup 追加的实例素材来源须为 '回查并入'，实际为 " + appended,
                        before,
                        after
                ));
            }
        }

        String inputField = (input != null && input.isObject())
                ? RunStateExpectation.textOrNull(input, "field")
                : null;
        if (inputField == null) {
            return Optional.of(new Mismatch("不变量 9 违反：unit.lookup 请求缺少合法 field", before, after));
        }

        JsonNode bFields = beforeTargetInst.get("fields");
        JsonNode aFields = okInst.get("fields");
        if (bFields == null || aFields == null || bFields.size() != aFields.size()) {
            return Optional.of(new Mismatch("不变量 9 违反：目标实例 fields 数组长度异常", before, after));
        }
        JsonNode targetFieldSnap = null;
        for (int i = 0; i < aFields.size(); i++) {
            JsonNode bf = bFields.get(i);
            JsonNode af = aFields.get(i);
            String fName = RunStateExpectation.textOrNull(af, "field");
            if (Objects.equals(inputField, fName)) {
                targetFieldSnap = af;
            } else if (!RunStateExpectation.equalsValueAndKeyOrder(bf, af)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：unit.lookup 意外修改了非目标字段: " + fName,
                        before,
                        after
                ));
            }
        }
        if (targetFieldSnap == null) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：ok.instance.fields 中未找到目标字段: " + inputField,
                    before,
                    after
            ));
        }

        String fStatus = RunStateExpectation.textOrNull(targetFieldSnap, "status");
        if ("待引导".equals(resolution)) {
            if (!"待引导".equals(fStatus) || targetFieldSnap.has("result")) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：resolution='待引导' 时目标字段须处于 '待引导' 且不含 result",
                        before,
                        after
                ));
            }
            JsonNode defChecks = ok.get("deferred_checks");
            if (defChecks != null && defChecks.isArray() && !defChecks.isEmpty()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：resolution='待引导' 时 ok.deferred_checks 必须为空数组",
                        before,
                        after
                ));
            }
        } else {
            if (!"已确认".equals(fStatus)
                    || !targetFieldSnap.has("result")
                    || !targetFieldSnap.get("result").isObject()) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：resolution='" + resolution + "' 时目标字段须处于 '已确认' 且携带 result",
                        before,
                        after
                ));
            }
            JsonNode src = targetFieldSnap.get("result").get("source");
            String srcKind = src != null ? RunStateExpectation.textOrNull(src, "kind") : null;
            if (!Objects.equals(resolution, srcKind)) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：ok.resolution (" + resolution
                                + ") 与目标字段 result.source.kind (" + srcKind + ") 不一致",
                        before,
                        after
                ));
            }
            if ("推断".equals(resolution)) {
                if (!src.has("basis_positions") || !src.get("basis_positions").isArray()) {
                    return Optional.of(new Mismatch(
                            "不变量 9 违反：resolution='推断' 时 result.source 必须包含 basis_positions 数组",
                            before,
                            after
                    ));
                }
            } else if (src.has("basis_positions")) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：resolution='" + resolution + "' 时 result.source 不得包含 basis_positions",
                        before,
                        after
                ));
            }
        }

        return Optional.empty();
    }

    private static Optional<Mismatch> validateRetriedFieldsArray(
            JsonNode rfNode,
            String label,
            JsonNode before,
            JsonNode after
    ) {
        if (rfNode == null || !rfNode.isArray() || rfNode.isEmpty()) {
            return Optional.of(new Mismatch(
                    "不变量 9 违反：" + label + ".retried_fields 必须是非空标识符数组",
                    before,
                    after
            ));
        }
        Set<String> seen = new HashSet<>();
        for (int j = 0; j < rfNode.size(); j++) {
            JsonNode el = rfNode.get(j);
            if (el == null
                    || !el.isTextual()
                    || !LexChars.isIdentifier(el.textValue())
                    || !seen.add(el.textValue())) {
                return Optional.of(new Mismatch(
                        "不变量 9 违反：" + label + ".retried_fields 含非法或重复字段标识符: " + el,
                        before,
                        after
                ));
            }
        }
        return Optional.empty();
    }

    private static JsonNode findFieldSnapshot(JsonNode instSnap, String fieldIdent) {
        JsonNode fieldsArr = instSnap.get("fields");
        if (fieldsArr != null && fieldsArr.isArray()) {
            for (JsonNode fNode : fieldsArr) {
                if (Objects.equals(fieldIdent, RunStateExpectation.textOrNull(fNode, "field"))) {
                    return fNode;
                }
            }
        }
        return null;
    }

    private static JsonNode findFinalizedFieldDefJson(JsonNode stateNode, String versionedType, String fieldIdent) {
        if (versionedType == null || fieldIdent == null) {
            return null;
        }
        JsonNode finalizedArr = stateNode.path("library").path("finalized");
        if (!finalizedArr.isArray()) {
            return null;
        }
        for (JsonNode entry : finalizedArr) {
            String ident = RunStateExpectation.textOrNull(entry, "identifier");
            JsonNode verNode = entry.get("version");
            if (ident != null && verNode != null && verNode.isInt()) {
                String fullVerType = ident + "@" + verNode.intValue();
                if (versionedType.equals(fullVerType)) {
                    JsonNode fields = entry.get("fields");
                    if (fields != null && fields.isArray()) {
                        for (JsonNode fDef : fields) {
                            if (fieldIdent.equals(RunStateExpectation.textOrNull(fDef, "identifier"))) {
                                return fDef;
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    public static Optional<Mismatch> verifyAiCacheAndLogsMonotonicAndCoupled(JsonNode before, JsonNode after) {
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

    public static Optional<String> verifyOrderedKeys(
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
