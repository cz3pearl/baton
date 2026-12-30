package me.mzj.baton.lang.ai.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCacheFingerprints;
import me.mzj.baton.lang.ai.AiCallContract;
import me.mzj.baton.lang.ai.AiCallContractRegistry;
import me.mzj.baton.lang.ai.AiCallResult;
import me.mzj.baton.lang.ai.AiErrorCode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.AiInvocationBackend.AiInvocationContext;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.ai.AiModelRoutingConfig;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptEngine;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 步骤 4.5 AI 调用操作的后状态及响应精确键序核对器（实现 {@link PostStateVerifier}，对齐 {@code reference_ai.verify_post_state}）：
 * <ul>
 *   <li>核对 {@code before} 与 {@code after} 顶层固定 6 键顺序
 *       {@code ["library", "allocated_ids", "executions", "model_instances", "ai_cache", "ai_call_logs"]}，
 *       且 {@code library}、{@code allocated_ids}、{@code executions}、{@code model_instances} 四切片前后逐字节守恒；</li>
 *   <li>非调用期错误（不属于 {@code FAKE_AI_NO_MATCH} / {@code AI_INVOCATION_FAILED} / {@code AI_OUTPUT_INVALID}）
 *       核对 {@code after == before}（含全部键序）；</li>
 *   <li>{@code ok} 与调用期三错误直接从 {@code before} 与原始 {@code input} 独立重演指纹计算、缓存命中复用、
 *       假 AI 脚本槽位消费与五分支留痕，严格比对返回值及 {@code after} 快照的取值与全部嵌套对象固定键序。</li>
 * </ul>
 */
public final class AiStateExpectation implements PostStateVerifier {

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = "ai.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int MAX_DIFFS = 5;

    private static final List<String> TOP_STATE_KEYS = List.of(
            "library",
            "allocated_ids",
            "executions",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private static final Set<String> INVOCATION_ERROR_NAMES = Set.of(
            AiErrorCode.FAKE_AI_NO_MATCH.name(),
            AiErrorCode.AI_INVOCATION_FAILED.name(),
            AiErrorCode.AI_OUTPUT_INVALID.name()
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

    private static final List<String> VALIDATE_SCRIPT_OK_KEYS = List.of(
            "format",
            "step_count",
            "total_slots",
            "steps"
    );
    private static final List<String> SCRIPT_STEP_ORDER = List.of(
            "call_kind",
            "match",
            "times",
            "reply_json",
            "reply_raw",
            "throw_error"
    );
    private static final List<String> SCRIPT_MATCH_ORDER = List.of(
            "field_name",
            "is_retry",
            "input_contains"
    );

    public record Mismatch(String summary, JsonNode expectedState, JsonNode actualState) {
    }

    private final String capability;
    private final AiCallContractRegistry contractRegistry;

    public AiStateExpectation(String capability) {
        this(capability, AiCallContractRegistry.withDefaultContracts());
    }

    public AiStateExpectation(String capability, AiCallContractRegistry contractRegistry) {
        this.capability = Objects.requireNonNull(capability, "capability");
        this.contractRegistry = Objects.requireNonNull(contractRegistry, "contractRegistry");
    }

    public static AiStateExpectation forCapability(String capability) {
        return new AiStateExpectation(capability);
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
                    "能力没有挂上操作前后的 AI 运行状态快照",
                    "<无>",
                    "<无>"
            ));
        }
        return verify(capability, input, actualResponse, states.get("before"), states.get("after"), contractRegistry)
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
        return verify(capability, input, response, before, after, AiCallContractRegistry.withDefaultContracts());
    }

    public static Optional<Mismatch> verify(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after,
            AiCallContractRegistry contractRegistry
    ) {
        Objects.requireNonNull(contractRegistry, "contractRegistry");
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
                || !before.get("model_instances").isArray()
                || !before.get("ai_cache").isArray()
                || !before.get("ai_call_logs").isArray()
                || !after.get("allocated_ids").isArray()
                || !after.get("executions").isArray()
                || !after.get("model_instances").isArray()
                || !after.get("ai_cache").isArray()
                || !after.get("ai_call_logs").isArray()) {
            return Optional.of(new Mismatch(
                    "状态快照中的 library 须为对象，其余 5 个切片须为数组",
                    before,
                    after
            ));
        }

        // 四大守恒不变量（连同全部嵌套对象键序严格逐位相等）
        if (!equalsValueAndKeyOrder(before.get("library"), after.get("library"))) {
            return compare("AI 能力修改了类型库状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("allocated_ids"), after.get("allocated_ids"))) {
            return compare("AI 能力修改了全局已分配标识列表", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("executions"), after.get("executions"))) {
            return compare("AI 能力修改了执行主表状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("model_instances"), after.get("model_instances"))) {
            return compare("AI 能力修改了模型实例配置状态", before, after);
        }

        if (response == null || !response.isObject()) {
            return Optional.of(new Mismatch("能力响应缺失或非对象", before, after));
        }
        if (response.has("error")) {
            if (!List.of("error").equals(actualFieldNames(response)) || !response.get("error").isTextual()) {
                return Optional.of(new Mismatch("错误响应顶层结构或键不合规范", before, after));
            }
            String errCode = response.get("error").textValue();
            if (!INVOCATION_ERROR_NAMES.contains(errCode)) {
                return compare("前置报错 (" + errCode + ") 后 AI 缓存或调用日志发生了变化", before, after);
            }
        } else {
            if (!List.of("ok").equals(actualFieldNames(response))
                    || response.get("ok") == null
                    || !response.get("ok").isObject()) {
                return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"] 且取值为对象", before, after));
            }
        }

        // 核对 after 中 ai_cache 与 ai_call_logs 每项键序结构
        for (int i = 0; i < after.get("ai_cache").size(); i++) {
            JsonNode item = after.get("ai_cache").get(i);
            if (item == null || !item.isObject() || !CACHE_EXPORT_KEYS.equals(actualFieldNames(item))) {
                return Optional.of(new Mismatch(
                        "after.ai_cache[" + i + "] 固定键序须为 " + CACHE_EXPORT_KEYS,
                        before,
                        after
                ));
            }
        }
        for (int i = 0; i < after.get("ai_call_logs").size(); i++) {
            JsonNode item = after.get("ai_call_logs").get(i);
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

        if (!"ai.call".equals(capability) && !"ai.call_sequence".equals(capability)) {
            return Optional.of(new Mismatch("后状态核对不支持的能力: " + capability, before, after));
        }
        if (input == null || !input.isObject() || !input.has("fake_ai")) {
            return Optional.of(new Mismatch("进入调用期核对时输入缺少合法 fake_ai 对象", before, after));
        }

        return replayAndCompare(capability, input, response, (ObjectNode) before, after, contractRegistry);
    }

    /**
     * 校验无状态能力 {@code ai.validate_script} 响应的精确结构与固定键序。
     */
    public static Optional<String> verifyValidateScriptResponse(JsonNode response) {
        if (response == null || !response.isObject()) {
            return Optional.of("ai.validate_script 响应缺失或非对象");
        }
        if (response.has("error")) {
            if (!List.of("error").equals(actualFieldNames(response)) || !response.get("error").isTextual()) {
                return Optional.of("ai.validate_script 错误响应顶层结构或键不合规范");
            }
            return Optional.empty();
        }
        if (!List.of("ok").equals(actualFieldNames(response))
                || response.get("ok") == null
                || !response.get("ok").isObject()) {
            return Optional.of("ai.validate_script 成功响应顶层键须仅为 [\"ok\"]");
        }
        JsonNode ok = response.get("ok");
        if (!VALIDATE_SCRIPT_OK_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of("ai.validate_script ok 固定键序须为 " + VALIDATE_SCRIPT_OK_KEYS
                    + "，实际为 " + actualFieldNames(ok));
        }
        JsonNode steps = ok.get("steps");
        if (steps == null || !steps.isArray()) {
            return Optional.of("ai.validate_script ok.steps 必须是数组");
        }
        for (int i = 0; i < steps.size(); i++) {
            JsonNode st = steps.get(i);
            if (st == null || !st.isObject()) {
                return Optional.of("ai.validate_script ok.steps[" + i + "] 必须是对象");
            }
            Optional<String> stErr = verifyOrderedKeys(
                    st,
                    SCRIPT_STEP_ORDER,
                    Set.of("call_kind", "times"),
                    "ai.validate_script ok.steps[" + i + "]"
            );
            if (stErr.isPresent()) {
                return stErr;
            }
            if (st.has("match")) {
                JsonNode m = st.get("match");
                if (m == null || !m.isObject() || m.isEmpty()) {
                    return Optional.of("ai.validate_script ok.steps[" + i + "].match 必须是非空对象");
                }
                Optional<String> mErr = verifyOrderedKeys(
                        m,
                        SCRIPT_MATCH_ORDER,
                        Set.of(),
                        "ai.validate_script ok.steps[" + i + "].match"
                );
                if (mErr.isPresent()) {
                    return mErr;
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Mismatch> replayAndCompare(
            String capability,
            JsonNode input,
            JsonNode actualResponse,
            ObjectNode before,
            JsonNode after,
            AiCallContractRegistry contractRegistry
    ) {
        ObjectNode expected = before.deepCopy();
        ArrayNode expectedCaches = (ArrayNode) expected.get("ai_cache");
        ArrayNode expectedLogs = (ArrayNode) expected.get("ai_call_logs");

        Map<String, JsonNode> cacheByFp = new LinkedHashMap<>();
        for (JsonNode c : expectedCaches) {
            String fp = textOrNull(c, "fingerprint");
            if (fp != null) {
                cacheByFp.put(fp, c);
            }
        }
        Map<String, JsonNode> miByKey = new LinkedHashMap<>();
        for (JsonNode m : expected.get("model_instances")) {
            String ik = textOrNull(m, "instance_key");
            if (ik != null) {
                miByKey.put(ik, m);
            }
        }

        final FakeAiScript canonScript;
        try {
            canonScript = FakeAiScriptValidator.validate(input.get("fake_ai"));
        } catch (AiException ex) {
            return Optional.of(new Mismatch("后状态重演时 fake_ai 校验未通过: " + ex.getMessage(), before, after));
        }
        FakeAiScriptEngine simEngine = new FakeAiScriptEngine(canonScript);

        List<JsonNode> rawCalls = new ArrayList<>();
        if ("ai.call".equals(capability)) {
            rawCalls.add(input);
        } else {
            JsonNode callsArr = input.get("calls");
            if (callsArr == null || !callsArr.isArray() || callsArr.isEmpty()) {
                return Optional.of(new Mismatch("ai.call_sequence 输入缺少非空 calls 数组", before, after));
            }
            for (JsonNode c : callsArr) {
                rawCalls.add(c);
            }
        }

        ArrayNode simResults = NF.arrayNode();
        String simErr = null;

        for (int idx = 0; idx < rawCalls.size(); idx++) {
            JsonNode cItem = rawCalls.get(idx);
            if (cItem == null || !cItem.isObject()) {
                return Optional.of(new Mismatch("调用项 [" + idx + "] 不是 JSON 对象", before, after));
            }
            String ck = textOrNull(cItem, "call_kind");
            final AiCallContract contract;
            final JsonNode realIn;
            try {
                contract = contractRegistry.requireSupported(ck);
                realIn = contract.validateAndCanonicalizeInput(cItem.get("input"));
            } catch (AiException ex) {
                return Optional.of(new Mismatch("后状态重演时调用项 [" + idx + "] 校验失败: " + ex.getMessage(), before, after));
            }

            String mi = cItem.has("model_instance")
                    ? textOrNull(cItem, "model_instance")
                    : AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE;
            String pv = cItem.has("prompt_version")
                    ? textOrNull(cItem, "prompt_version")
                    : contract.defaultPromptVersion();
            String eid = cItem.has("execution_id") ? textOrNull(cItem, "execution_id") : null;
            String ipos = cItem.has("instance_position") ? textOrNull(cItem, "instance_position") : null;

            if (mi == null || pv == null) {
                return Optional.of(new Mismatch("后状态重演时调用项 model_instance 或 prompt_version 非字符串", before, after));
            }

            String ptype;
            String mid;
            if (AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE.equals(mi)) {
                ptype = AiModelRoutingConfig.FAKE_PROVIDER_TYPE;
                mid = AiModelRoutingConfig.FAKE_MODEL_ID;
            } else {
                JsonNode mrec = miByKey.get(mi);
                if (mrec == null) {
                    return Optional.of(new Mismatch("后状态重演时未在 before.model_instances 找到 " + mi, before, after));
                }
                ptype = textOrNull(mrec, "provider_type");
                mid = textOrNull(mrec, "model_id");
            }

            String realCompact = CanonicalJsonPrinter.printCompactJsonNode(realIn);
            JsonNode strippedIn = contract.stripInstanceIdsForFingerprint(realIn);
            String fp = AiCacheFingerprints.computeFingerprint(ck, pv, mi, strippedIn);
            String promptText = PromptTemplateLoader.formatDeterministicTracePrompt(contract.kind(), pv, realCompact);

            JsonNode cached = cacheByFp.get(fp);
            if (cached != null) {
                JsonNode reboundOut = contract.rebindCachedOutput(cached.get("output"), realIn);
                String reboundReply = CanonicalJsonPrinter.printCompactJsonNode(reboundOut);
                expectedLogs.add(AiStateExporter.buildExportedLogJson(
                        mi, ptype, mid, ck, pv, fp, true, eid, ipos, "SUCCESS", promptText, reboundReply, null
                ));
                simResults.add(new AiCallResult(ck, mi, pv, fp, true, reboundOut.deepCopy()).toJson());
                continue;
            }

            AiInvocationContext ctx = new AiInvocationContext(
                    contract.kind(),
                    mi,
                    ptype,
                    mid,
                    pv,
                    eid,
                    ipos,
                    realIn,
                    realCompact,
                    fp,
                    promptText
            );
            BackendReply simReply = simEngine.invoke(ctx);

            if (simReply instanceof BackendReply.NoMatch) {
                expectedLogs.add(AiStateExporter.buildExportedLogJson(
                        mi, ptype, mid, ck, pv, fp, false, eid, ipos,
                        "FAILED", promptText, null, AiErrorCode.FAKE_AI_NO_MATCH.name()
                ));
                simErr = AiErrorCode.FAKE_AI_NO_MATCH.name();
                break;
            }

            if (simReply instanceof BackendReply.InvocationFailure failure) {
                expectedLogs.add(AiStateExporter.buildExportedLogJson(
                        mi, ptype, mid, ck, pv, fp, false, eid, ipos,
                        "FAILED", promptText, null, failure.errorMessage()
                ));
                simErr = AiErrorCode.AI_INVOCATION_FAILED.name();
                break;
            }

            String rawReply = ((BackendReply.ReplyText) simReply).rawText();
            JsonNode canonOut;
            try {
                canonOut = contract.validateAndCanonicalizeOutput(rawReply, realIn);
            } catch (AiException ex) {
                expectedLogs.add(AiStateExporter.buildExportedLogJson(
                        mi, ptype, mid, ck, pv, fp, false, eid, ipos,
                        "FAILED", promptText, rawReply, AiErrorCode.AI_OUTPUT_INVALID.name()
                ));
                simErr = AiErrorCode.AI_OUTPUT_INVALID.name();
                break;
            }

            ObjectNode newCacheEntry = AiStateExporter.buildExportedCacheJson(
                    fp, ck, pv, mi, strippedIn.deepCopy(), canonOut.deepCopy()
            );
            expectedCaches.add(newCacheEntry);
            cacheByFp.put(fp, newCacheEntry);
            expectedLogs.add(AiStateExporter.buildExportedLogJson(
                    mi, ptype, mid, ck, pv, fp, false, eid, ipos,
                    "SUCCESS", promptText, CanonicalJsonPrinter.printCompactJsonNode(canonOut), null
            ));
            simResults.add(new AiCallResult(ck, mi, pv, fp, false, canonOut).toJson());
        }

        if (simErr != null) {
            ObjectNode expectedErrResp = NF.objectNode();
            expectedErrResp.put("error", simErr);
            if (!equalsValueAndKeyOrder(expectedErrResp, actualResponse)) {
                return Optional.of(new Mismatch(
                        "推导调用期错误 (" + simErr + ") 与实际返回不一致: " + actualResponse,
                        expected,
                        after
                ));
            }
        } else {
            ObjectNode expectedOkPayload;
            if ("ai.call".equals(capability)) {
                expectedOkPayload = (ObjectNode) simResults.get(0);
            } else {
                expectedOkPayload = NF.objectNode();
                expectedOkPayload.set("results", simResults);
            }
            ObjectNode expectedOkResp = NF.objectNode();
            expectedOkResp.set("ok", expectedOkPayload);
            if (!JsonResultComparator.equalsStrict(expectedOkResp, actualResponse)) {
                return Optional.of(new Mismatch("推导调用成功输出与实际返回取值不一致", expected, after));
            }
            if (!CanonicalJsonPrinter.printJsonNode(expectedOkResp)
                    .equals(CanonicalJsonPrinter.printJsonNode(actualResponse))) {
                return Optional.of(new Mismatch("实际返回 ok 对象或内部嵌套对象的规范固定键序不一致", expected, after));
            }
        }

        return compare("执行后导出的完整状态与机械构造的期望后状态不一致", expected, after);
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
}
