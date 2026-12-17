package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityHandler;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxDatabaseProvider;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionWithPlan;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.LinkProblem;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.PrepareExecutionResult;
import me.mzj.baton.lang.link.RunIdentAllocator;
import me.mzj.baton.lang.link.state.LinkStateExpectation;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.CatalogEntry;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 验证台第 5 层（链接）执行记录、全局标识与链接校验能力的 JSON 适配（计划 3.1–3.2，{@code docs/tests/README.md} 三、7）：
 * {@code link.allocate_id}、{@code link.create_execution}、{@code link.get_execution}、{@code link.void_execution}、
 * {@code link.check}。
 * <p>
 * 严格按第 0–3 层检查顺序运行，每次调用在独立沙盒库中预置 {@code state}、执行能力、导出后状态并触发
 * {@link LinkStateExpectation} 后状态与输出键序核对；{@code mvn test}、验证台与 {@code @Tag("mysql")} 真实临时库共用同一路径。
 */
public final class LinkCapabilities {

    public static final String ALLOCATE_ID = "link.allocate_id";
    public static final String CREATE_EXECUTION = "link.create_execution";
    public static final String GET_EXECUTION = "link.get_execution";
    public static final String VOID_EXECUTION = "link.void_execution";
    public static final String CHECK = "link.check";
    public static final String PREPARE_EXECUTION = "link.prepare_execution";
    public static final String GET_PLAN = "link.get_plan";

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = "link.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final String LINK_EXEC_GROUP = "TC-LINK-EXEC";
    private static final String LINK_CHECK_GROUP = "TC-LINK";
    private static final String LINK_PLAN_GROUP = "TC-PLAN";

    private LinkCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");

        register(builder, provider, ALLOCATE_ID, "分配全局标识", List.of(LINK_EXEC_GROUP),
                "见 docs/tests/README.md 三、7（{\"ids\": [\"r01\", ...]}，或 FORMAT_STRUCTURE_INVALID / FORMAT_KEY_UNKNOWN / FORMAT_VALUE_INVALID）");
        register(builder, provider, CREATE_EXECUTION, "创建单环节执行", List.of(LINK_EXEC_GROUP),
                "见 docs/tests/README.md 三、7（{\"execution\": {execution_id, root_instance_id, stage, entry_type, status}}，或 FORMAT_* / IDENTIFIER_INVALID / TYPE_* / NOT_FINALIZED / VERSION_NOT_FOUND / STORAGE_CONFLICT）");
        register(builder, provider, GET_EXECUTION, "读取执行记录", List.of(LINK_EXEC_GROUP),
                "见 docs/tests/README.md 三、7（{\"execution\": {execution_id, root_instance_id, stage, entry_type, status, outcome?, superseded_by?}}，或 FORMAT_* / EXECUTION_ID_INVALID / EXECUTION_NOT_FOUND）");
        register(builder, provider, VOID_EXECUTION, "作废执行记录", List.of(LINK_EXEC_GROUP),
                "见 docs/tests/README.md 三、7（{\"execution\": {..., status: \"已结束\", outcome: \"已作废\", superseded_by?}}，或 FORMAT_* / EXECUTION_ID_INVALID / EXECUTION_NOT_FOUND / EXECUTION_ALREADY_ENDED）");
        register(builder, provider, CHECK, "链接解析与 L1/L2 校验", List.of(LINK_CHECK_GROUP),
                "见 docs/tests/README.md 三、7（通过：{\"linked\": true, \"entry_type\": ..., \"dependencies\": [...]}；不通过：{\"linked\": false, \"outcome\": \"执行未开始\", \"problems\": [...]}；或 FORMAT_* / TYPE_INVALID / TYPE_BUILTIN / NOT_FINALIZED）");
        register(builder, provider, PREPARE_EXECUTION, "链接并生成保存执行计划", List.of(LINK_PLAN_GROUP),
                "见 docs/tests/README.md 三、7（通过：{\"linked\": true, \"execution\": {..., status: \"已就绪\"}, \"plan\": <baton-plan/1>}；不通过：{\"linked\": false, \"outcome\": \"执行未开始\", \"problems\": [...]}；或 FORMAT_* / IDENTIFIER_INVALID / TYPE_* / NOT_FINALIZED / STORAGE_CONFLICT）");
        register(builder, provider, GET_PLAN, "读取已保存的执行计划快照", List.of(LINK_PLAN_GROUP),
                "见 docs/tests/README.md 三、7（{\"execution\": {...}, \"plan\": <baton-plan/1>}，或 FORMAT_* / EXECUTION_ID_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND）");
    }

    private static void register(
            CapabilityRegistry.Builder builder,
            SandboxDatabaseProvider provider,
            String name,
            String title,
            List<String> groups,
            String outputDescription
    ) {
        CapabilityHandler handler = (input, ctx) -> run(name, input, ctx, provider);
        PostStateVerifier verifier = (input, response, attachments) -> verifyPostState(name, input, response, attachments);
        builder.register(new RegisteredCapability(
                CapabilityLayer.LINK,
                name,
                title,
                InputFormat.JSON,
                outputDescription,
                groups,
                handler,
                null,
                null,
                null,
                verifier
        ));
    }

    private static JsonNode run(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层 input 不是 JSON 对象 -> 不抛 CapabilityInputException，挂空前后状态并返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = LinkStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(LinkErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：顶层 input 是 JSON 对象 -> 校验并装入可选前置 state
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = LinkStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response = execute(capability, body, hasState, new LinkRuntimeService(ds));
            ObjectNode after = LinkStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode execute(
            String capability,
            ObjectNode body,
            boolean hasState,
            LinkRuntimeService service
    ) {
        try {
            return switch (capability) {
                case ALLOCATE_ID -> executeAllocateId(body, hasState, service);
                case CREATE_EXECUTION -> executeCreateExecution(body, hasState, service);
                case GET_EXECUTION -> executeGetExecution(body, hasState, service);
                case VOID_EXECUTION -> executeVoidExecution(body, hasState, service);
                case CHECK -> executeCheck(body, hasState, service);
                case PREPARE_EXECUTION -> executePrepareExecution(body, hasState, service);
                case GET_PLAN -> executeGetPlan(body, hasState, service);
                default -> throw new IllegalArgumentException("未知的第 5 层链接能力: " + capability);
            };
        } catch (LinkException ex) {
            return error(ex.code());
        }
    }

    private static JsonNode executeAllocateId(ObjectNode body, boolean hasState, LinkRuntimeService service) {
        checkBodyLayer1(body, List.of(), Set.of("count"), true, hasState);
        int count = 1;
        if (body.has("count")) {
            JsonNode cNode = body.get("count");
            if (!cNode.isNumber()
                    || !cNode.isIntegralNumber()
                    || cNode.isFloatingPointNumber()
                    || !cNode.canConvertToInt()) {
                return error(LinkErrorCode.FORMAT_VALUE_INVALID);
            }
            count = cNode.intValue();
            if (count < 1 || count > RunIdentAllocator.MAX_ALLOCATE_COUNT) {
                return error(LinkErrorCode.FORMAT_VALUE_INVALID);
            }
        }
        List<String> ids = service.allocateIds(count);
        ArrayNode idsArr = NF.arrayNode();
        ids.forEach(idsArr::add);
        return ok("ids", idsArr);
    }

    private static JsonNode executeCreateExecution(ObjectNode body, boolean hasState, LinkRuntimeService service) {
        checkBodyLayer1(body, List.of("stage", "entry_type"), Set.of(), false, hasState);
        JsonNode stageNode = body.get("stage");
        if (!stageNode.isTextual() || !LexChars.isIdentifier(stageNode.textValue())) {
            return error(LinkErrorCode.IDENTIFIER_INVALID);
        }
        JsonNode entryTypeNode = body.get("entry_type");
        if (!entryTypeNode.isTextual()) {
            return error(LinkErrorCode.TYPE_INVALID);
        }
        ExecutionRecord record = service.createExecution(stageNode.textValue(), entryTypeNode.textValue());
        return ok("execution", LinkStateExporter.toExecutionJson(record));
    }

    private static JsonNode executeGetExecution(ObjectNode body, boolean hasState, LinkRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id"), Set.of(), false, hasState);
        JsonNode eidNode = body.get("execution_id");
        if (!eidNode.isTextual() || !LexChars.isInstanceId(eidNode.textValue())) {
            return error(LinkErrorCode.EXECUTION_ID_INVALID);
        }
        ExecutionRecord record = service.getExecution(eidNode.textValue());
        return ok("execution", LinkStateExporter.toExecutionJson(record));
    }

    private static JsonNode executeVoidExecution(ObjectNode body, boolean hasState, LinkRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id"), Set.of("superseded_by"), false, hasState);
        JsonNode eidNode = body.get("execution_id");
        if (!eidNode.isTextual() || !LexChars.isInstanceId(eidNode.textValue())) {
            return error(LinkErrorCode.EXECUTION_ID_INVALID);
        }
        String supersededBy = null;
        if (body.has("superseded_by")) {
            JsonNode sbNode = body.get("superseded_by");
            if (!sbNode.isTextual() || !LexChars.isInstanceId(sbNode.textValue())) {
                return error(LinkErrorCode.EXECUTION_ID_INVALID);
            }
            supersededBy = sbNode.textValue();
        }
        ExecutionRecord record = service.voidExecution(eidNode.textValue(), supersededBy);
        return ok("execution", LinkStateExporter.toExecutionJson(record));
    }

    private static JsonNode executeCheck(ObjectNode body, boolean hasState, LinkRuntimeService service) {
        checkBodyLayer1(body, List.of("entry_type"), Set.of(), false, hasState);
        JsonNode entryTypeNode = body.get("entry_type");
        if (!entryTypeNode.isTextual()) {
            return error(LinkErrorCode.TYPE_INVALID);
        }
        LinkCheckResult result = service.checkLink(entryTypeNode.textValue());
        ObjectNode root = NF.objectNode();
        root.set("ok", toLinkCheckOkJson(result));
        return root;
    }

    private static JsonNode executePrepareExecution(ObjectNode body, boolean hasState, LinkRuntimeService service) {
        checkBodyLayer1(body, List.of("stage", "entry_type"), Set.of(), false, hasState);
        JsonNode stageNode = body.get("stage");
        if (!stageNode.isTextual() || !LexChars.isIdentifier(stageNode.textValue())) {
            return error(LinkErrorCode.IDENTIFIER_INVALID);
        }
        JsonNode entryTypeNode = body.get("entry_type");
        if (!entryTypeNode.isTextual()) {
            return error(LinkErrorCode.TYPE_INVALID);
        }
        PrepareExecutionResult result = service.prepareExecution(stageNode.textValue(), entryTypeNode.textValue());
        if (!result.linked()) {
            ObjectNode root = NF.objectNode();
            root.set("ok", toLinkCheckOkJson(result.failedLinkResult()));
            return root;
        }
        ObjectNode okPayload = NF.objectNode();
        okPayload.put("linked", true);
        okPayload.set("execution", LinkStateExporter.toExecutionJson(result.execution()));
        okPayload.set("plan", result.plan());
        ObjectNode root = NF.objectNode();
        root.set("ok", okPayload);
        return root;
    }

    private static JsonNode executeGetPlan(ObjectNode body, boolean hasState, LinkRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id"), Set.of(), false, hasState);
        JsonNode eidNode = body.get("execution_id");
        if (!eidNode.isTextual() || !LexChars.isInstanceId(eidNode.textValue())) {
            return error(LinkErrorCode.EXECUTION_ID_INVALID);
        }
        ExecutionWithPlan result = service.getPlan(eidNode.textValue());
        ObjectNode okPayload = NF.objectNode();
        okPayload.set("execution", LinkStateExporter.toExecutionJson(result.execution()));
        okPayload.set("plan", result.plan());
        ObjectNode root = NF.objectNode();
        root.set("ok", okPayload);
        return root;
    }

    public static ObjectNode toLinkCheckOkJson(LinkCheckResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode ok = NF.objectNode();
        if (result.linked()) {
            ok.put("linked", true);
            ok.put("entry_type", result.entryType().format());
            ArrayNode deps = NF.arrayNode();
            for (CatalogEntry.FinalizedEntry entry : result.resolvedEntries()) {
                deps.add(toStaticTypeSummaryJson(entry));
            }
            ok.set("dependencies", deps);
            return ok;
        }
        ok.put("linked", false);
        ok.put("outcome", LinkProblem.OUTCOME_NOT_STARTED);
        ArrayNode probs = NF.arrayNode();
        for (LinkProblem problem : result.problems()) {
            probs.add(toLinkProblemJson(problem));
        }
        ok.set("problems", probs);
        return ok;
    }

    public static ObjectNode toStaticTypeSummaryJson(CatalogEntry.FinalizedEntry entry) {
        return ExecutionPlanBuilder.toStaticTypeSummaryJson(entry);
    }

    public static ObjectNode toLinkProblemJson(LinkProblem problem) {
        Objects.requireNonNull(problem, "problem");
        return switch (problem) {
            case LinkProblem.L1Unavailable l1 -> {
                ObjectNode p = NF.objectNode();
                p.put("rule", l1.rule());
                p.put("kind", l1.kind());
                p.put("at", l1.at().format());
                p.put("target", l1.target());
                p.put("hand_to", l1.handTo());
                p.put("outcome", l1.outcome());
                yield p;
            }
            case LinkProblem.L2Conflict l2 -> {
                ObjectNode p = NF.objectNode();
                p.put("rule", l2.rule());
                p.put("kind", l2.kind());
                p.put("at", l2.at().format());
                p.put("conflict_type", l2.conflictType());
                ArrayNode vers = NF.arrayNode();
                for (int v : l2.versions()) {
                    vers.add(v);
                }
                p.set("versions", vers);
                p.put("hand_to", l2.handTo());
                p.put("outcome", l2.outcome());
                yield p;
            }
        };
    }

    private static void checkBodyLayer1(
            ObjectNode body,
            List<String> required,
            Set<String> optional,
            boolean allowEmpty,
            boolean hasState
    ) {
        if (!allowEmpty && !hasState && body.isEmpty()) {
            throw new LinkException(LinkErrorCode.FORMAT_STRUCTURE_INVALID, "顶层请求对象不能为空");
        }
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isArray() && val.isEmpty())
                    || (val.isObject() && val.isEmpty())) {
                throw new LinkException(
                        LinkErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null、空数组或空对象: " + entry.getKey()
                );
            }
        }
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!required.contains(key) && !optional.contains(key)) {
                throw new LinkException(LinkErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : required) {
            if (!body.has(req)) {
                throw new LinkException(LinkErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
            }
        }
    }

    private static void attachStates(CallContext ctx, JsonNode before, JsonNode after) {
        ObjectNode states = NF.objectNode();
        states.set("before", before);
        states.set("after", after);
        ctx.attach(STATE_ATTACHMENT, states);
    }

    private static Optional<PostStateVerifier.PostStateMismatch> verifyPostState(
            String capability,
            JsonNode input,
            JsonNode response,
            Map<String, JsonNode> attachments
    ) {
        JsonNode states = attachments.get(STATE_ATTACHMENT);
        if (states == null) {
            return Optional.of(new PostStateVerifier.PostStateMismatch(
                    "能力没有挂上操作前后的链接运行状态", "<无>", "<无>"));
        }
        return LinkStateExpectation
                .verify(capability, input, response, states.get("before"), states.get("after"))
                .map(m -> new PostStateVerifier.PostStateMismatch(
                        m.summary(),
                        JsonResultComparator.formatJson(m.expectedState()),
                        JsonResultComparator.formatJson(m.actualState())));
    }

    private static ObjectNode ok(String key, JsonNode value) {
        ObjectNode payload = NF.objectNode();
        payload.set(key, value);
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode error(LinkErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }
}
