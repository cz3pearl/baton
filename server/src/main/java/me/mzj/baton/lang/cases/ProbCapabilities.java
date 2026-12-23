package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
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
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.prob.ProbErrorCode;
import me.mzj.baton.lang.prob.ProbException;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemConfigEntry;
import me.mzj.baton.lang.prob.ProblemHandlerRegistry;
import me.mzj.baton.lang.prob.ProblemJudgmentKind;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemResolveAction;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.RecordProblemInput;
import me.mzj.baton.lang.prob.RecordProblemInput.FoundAtInput;
import me.mzj.baton.lang.prob.RecordProblemInput.JudgmentInput;
import me.mzj.baton.lang.prob.ResolveProblemInput;
import me.mzj.baton.lang.prob.ResolveProblemResult;
import me.mzj.baton.lang.prob.state.ProbStateExpectation;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.prob.state.ProbStateSeeder;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 验证台第 6 层（运行原子）步骤 4.4 问题表配置、问题记录与字段状态联动能力的 JSON 适配（{@code docs/tests/README.md} 三、8）：
 * {@code prob.table_config}、{@code prob.record}、{@code prob.append_step}、{@code prob.resolve}、
 * {@code prob.get}、{@code prob.list}。
 * <p>
 * {@code prob.table_config} 为无状态能力，固定绑定 {@link ProblemHandlerRegistry#empty()}（保证 {@code TC-PROB} 全部
 * 14 项 {@code handler_registered} 恒为 {@code false}，顶层允许 {@code {}}，传 {@code "state"} 报 {@code FORMAT_KEY_UNKNOWN}）；
 * 其余 5 个有状态能力严格按第 0–3 层及同层参数检查优先级运行，每次调用在独立沙盒库中经 {@link ProbStateSeeder}
 * 预置或读回核对 {@code before} 状态、执行能力、导出 {@code after} 状态并触发 {@link ProbStateExpectation} 后状态与输出固定键序核对；
 * {@code mvn test}、验证台与 {@code @Tag("mysql")} 真实临时库共用同一路径。
 */
public final class ProbCapabilities {

    public static final String TABLE_CONFIG = "prob.table_config";
    public static final String RECORD = "prob.record";
    public static final String APPEND_STEP = "prob.append_step";
    public static final String RESOLVE = "prob.resolve";
    public static final String GET = "prob.get";
    public static final String LIST = "prob.list";

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = "prob.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final String PROB_GROUP = "TC-PROB";

    private static final Set<String> FOUND_AT_ALLOWED_KEYS = Set.of(
            "kind",
            "position",
            "check_text",
            "name"
    );

    private static final Set<String> JUDGMENT_ALLOWED_KEYS = Set.of(
            "kind",
            "expression",
            "result",
            "conclusion",
            "evidence",
            "reason"
    );

    private ProbCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");

        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_ATOM,
                TABLE_CONFIG,
                "问题表静态配置查询",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、8（{\"entries\": [<ProblemConfig>×14]} 或 {\"entry\": <ProblemConfig>}，或 FORMAT_STRUCTURE_INVALID / FORMAT_KEY_UNKNOWN / PROBLEM_KIND_UNKNOWN）",
                List.of(PROB_GROUP),
                ProbCapabilities::runTableConfig,
                null,
                null,
                null,
                null
        ));

        registerStateful(builder, provider, RECORD, "记录执行问题", List.of(PROB_GROUP),
                "见 docs/tests/README.md 三、8（{\"problem\": <ProblemSnapshot>}，或 FORMAT_* / EXECUTION_ID_INVALID / PROBLEM_KIND_UNKNOWN / INSTANCE_POSITION_INVALID / DEF_POSITION_INVALID / MATERIAL_POSITION_INVALID / EXPRESSION_INVALID / PROBLEM_ID_INVALID / EXECUTION_NOT_FOUND / INSTANCE_NOT_FOUND / FIELD_NOT_DECLARED / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS / PROBLEM_NOT_FOUND / STORAGE_CONFLICT）");
        registerStateful(builder, provider, APPEND_STEP, "追加问题处理经过", List.of(PROB_GROUP),
                "见 docs/tests/README.md 三、8（{\"problem\": <ProblemSnapshot>}，或 FORMAT_* / EXECUTION_ID_INVALID / PROBLEM_ID_INVALID / EXECUTION_NOT_FOUND / PROBLEM_NOT_FOUND / PROBLEM_ALREADY_RESOLVED / STORAGE_CONFLICT）");
        registerStateful(builder, provider, RESOLVE, "问题完结流转与字段状态联动", List.of(PROB_GROUP),
                "见 docs/tests/README.md 三、8（{\"problem\": <ProblemSnapshot>, \"updated_fields\": [<FieldStateSummary>…]}，或 FORMAT_* / EXECUTION_ID_INVALID / PROBLEM_ID_INVALID / INSTANCE_POSITION_INVALID / EXECUTION_NOT_FOUND / PROBLEM_NOT_FOUND / PROBLEM_ALREADY_RESOLVED / PROBLEM_TRANSITION_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / STORAGE_CONFLICT）");
        registerStateful(builder, provider, GET, "读取单条问题快照", List.of(PROB_GROUP),
                "见 docs/tests/README.md 三、8（{\"problem\": <ProblemSnapshot>}，或 FORMAT_* / EXECUTION_ID_INVALID / PROBLEM_ID_INVALID / EXECUTION_NOT_FOUND / PROBLEM_NOT_FOUND）");
        registerStateful(builder, provider, LIST, "查询执行内问题清单", List.of(PROB_GROUP),
                "见 docs/tests/README.md 三、8（{\"execution_id\": \"r01\", \"problems\": [<ProblemSnapshot>…]}，或 FORMAT_* / EXECUTION_ID_INVALID / EXECUTION_NOT_FOUND）");
    }

    private static void registerStateful(
            CapabilityRegistry.Builder builder,
            SandboxDatabaseProvider provider,
            String name,
            String title,
            List<String> groups,
            String outputDescription
    ) {
        CapabilityHandler handler = (input, ctx) -> runStateful(name, input, ctx, provider);
        PostStateVerifier verifier = (input, response, attachments) -> verifyPostState(name, input, response, attachments);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_ATOM,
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

    private static JsonNode runTableConfig(JsonNode input, CallContext ctx) {
        // 第 0 层：顶层非 JSON 对象直接返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            return error(ProbErrorCode.FORMAT_STRUCTURE_INVALID);
        }
        // 第 1 层：允许顶层 {}；任一直接属性值为 null、{}、[] 报 FORMAT_STRUCTURE_INVALID；含 "kind" 以外的键（含 "state"）报 FORMAT_KEY_UNKNOWN
        for (Map.Entry<String, JsonNode> entry : input.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                return error(ProbErrorCode.FORMAT_STRUCTURE_INVALID);
            }
        }
        for (Iterator<String> it = input.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!"kind".equals(key)) {
                return error(ProbErrorCode.FORMAT_KEY_UNKNOWN);
            }
        }

        if (!input.has("kind")) {
            List<ProblemConfigEntry> entries = ProbRuntimeService.tableConfigAll(ProblemHandlerRegistry.empty());
            return okPayload(ProbStateExporter.toConfigEntriesJson(entries));
        }

        // 第 2 层：kind 必须为字符串且属于 14 种问题名之一
        JsonNode kindNode = input.get("kind");
        if (!kindNode.isTextual()) {
            return error(ProbErrorCode.PROBLEM_KIND_UNKNOWN);
        }
        try {
            ProblemConfigEntry entry = ProbRuntimeService.tableConfigByKind(
                    ProblemHandlerRegistry.empty(),
                    kindNode.textValue()
            );
            return okPayload(ProbStateExporter.toSingleConfigEntryJson(entry));
        } catch (ProbException ex) {
            return error(ex.code());
        }
    }

    private static JsonNode runStateful(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层 input 不是 JSON 对象 -> 不抛 CapabilityInputException，挂空前后状态并返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = ProbStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(ProbErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：无论是否携带 "state" 键，统一经 ProbStateSeeder.seed 校验预置（或空库读回核对）并取得 before 快照
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = ProbStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response = executeStateful(capability, body, hasState, new ProbRuntimeService(ds));
            ObjectNode after = ProbStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode executeStateful(
            String capability,
            ObjectNode body,
            boolean hasState,
            ProbRuntimeService service
    ) {
        try {
            return switch (capability) {
                case RECORD -> executeRecord(body, hasState, service);
                case APPEND_STEP -> executeAppendStep(body, hasState, service);
                case RESOLVE -> executeResolve(body, hasState, service);
                case GET -> executeGet(body, hasState, service);
                case LIST -> executeList(body, hasState, service);
                default -> throw new IllegalArgumentException("未知的第 6 层有状态问题能力: " + capability);
            };
        } catch (ProbException ex) {
            return error(ex.code());
        }
    }

    private static JsonNode executeRecord(ObjectNode body, boolean hasState, ProbRuntimeService service) {
        checkBodyLayer1(
                body,
                List.of("execution_id", "kind", "position", "found_at", "judgment"),
                Set.of("candidate_sources", "cause_problem_id"),
                hasState
        );
        // 第 2 层：① execution_id -> ② kind -> ③ position -> ④ candidate_sources -> ⑤ found_at -> ⑥ judgment -> ⑦ cause_problem_id
        String eid = requireExecutionId(body.get("execution_id"));

        JsonNode kindNode = body.get("kind");
        if (!kindNode.isTextual()) {
            return error(ProbErrorCode.PROBLEM_KIND_UNKNOWN);
        }
        ProblemKind kind = ProblemKind.tryFromLabel(kindNode.textValue())
                .orElseThrow(() -> new ProbException(
                        ProbErrorCode.PROBLEM_KIND_UNKNOWN,
                        "未知的问题种类: " + kindNode.textValue()
                ));

        JsonNode posNode = body.get("position");
        if (kind.isLinkPhase()) {
            if (!posNode.isTextual()) {
                return error(ProbErrorCode.DEF_POSITION_INVALID);
            }
            try {
                DefPosition.parse(posNode.textValue());
            } catch (LexException ex) {
                return error(ProbErrorCode.DEF_POSITION_INVALID);
            }
        } else {
            if (!posNode.isTextual()) {
                return error(ProbErrorCode.INSTANCE_POSITION_INVALID);
            }
            try {
                InstancePosition.parse(posNode.textValue());
            } catch (LexException ex) {
                return error(ProbErrorCode.INSTANCE_POSITION_INVALID);
            }
        }

        boolean hasCand = body.has("candidate_sources");
        List<String> candList = null;
        if (hasCand) {
            JsonNode csNode = body.get("candidate_sources");
            if (kind.isLinkPhase() || !csNode.isArray()) {
                return error(ProbErrorCode.FORMAT_VALUE_INVALID);
            }
            candList = new ArrayList<>(csNode.size());
            for (int i = 0; i < csNode.size(); i++) {
                JsonNode item = csNode.get(i);
                if (item == null || !item.isTextual()) {
                    return error(ProbErrorCode.MATERIAL_POSITION_INVALID);
                }
                ProbRuntimeService.parseSingleMaterialPosition(item.textValue());
                candList.add(item.textValue());
            }
        }

        FoundAtInput faInput = parseFoundAtLayer2(body.get("found_at"));
        ProbRuntimeService.validateFoundAtLayer2(faInput);

        JudgmentInput jgInput = parseJudgmentLayer2(body.get("judgment"));
        ProbRuntimeService.validateJudgmentLayer2(jgInput);

        boolean hasCause = body.has("cause_problem_id");
        String causeId = null;
        if (hasCause) {
            causeId = requireProblemId(body.get("cause_problem_id"));
        }

        RecordProblemInput recordInput = new RecordProblemInput(
                eid,
                kind.label(),
                posNode.textValue(),
                hasCand,
                candList,
                faInput,
                jgInput,
                hasCause,
                causeId
        );
        ProblemSnapshot snap = service.record(recordInput);
        return ok("problem", ProbStateExporter.toProblemJson(snap));
    }

    private static JsonNode executeAppendStep(ObjectNode body, boolean hasState, ProbRuntimeService service) {
        checkBodyLayer1(
                body,
                List.of("execution_id", "problem_id", "action", "result"),
                Set.of(),
                hasState
        );
        // 第 2 层：① execution_id -> ② problem_id -> ③ action、result
        String eid = requireExecutionId(body.get("execution_id"));
        String pid = requireProblemId(body.get("problem_id"));

        JsonNode actionNode = body.get("action");
        JsonNode resultNode = body.get("result");
        if (!actionNode.isTextual()
                || !resultNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(actionNode.textValue(), false)
                || !InstRuntimeService.isPlainTextValid(resultNode.textValue(), false)) {
            return error(ProbErrorCode.FORMAT_VALUE_INVALID);
        }

        ProblemSnapshot snap = service.appendStep(eid, pid, actionNode.textValue(), resultNode.textValue());
        return ok("problem", ProbStateExporter.toProblemJson(snap));
    }

    private static JsonNode executeResolve(ObjectNode body, boolean hasState, ProbRuntimeService service) {
        checkBodyLayer1(
                body,
                List.of("execution_id", "problem_id", "action"),
                Set.of("involved_fields", "provided_by", "provide_when"),
                hasState
        );
        // 第 2 层：① execution_id -> ② problem_id -> ③ action -> ④ involved_fields -> ⑤ provided_by/provide_when -> ⑥ 静态动作配对
        String eid = requireExecutionId(body.get("execution_id"));
        String pid = requireProblemId(body.get("problem_id"));

        JsonNode actNode = body.get("action");
        if (!actNode.isTextual() || ProblemResolveAction.tryFromLabel(actNode.textValue()).isEmpty()) {
            return error(ProbErrorCode.FORMAT_VALUE_INVALID);
        }

        boolean hasInv = body.has("involved_fields");
        List<String> invList = null;
        if (hasInv) {
            JsonNode invNode = body.get("involved_fields");
            if (!invNode.isArray()) {
                return error(ProbErrorCode.FORMAT_STRUCTURE_INVALID);
            }
            invList = new ArrayList<>(invNode.size());
            for (int i = 0; i < invNode.size(); i++) {
                JsonNode el = invNode.get(i);
                if (el == null || !el.isTextual()) {
                    return error(ProbErrorCode.INSTANCE_POSITION_INVALID);
                }
                try {
                    InstancePosition.parse(el.textValue());
                } catch (LexException ex) {
                    return error(ProbErrorCode.INSTANCE_POSITION_INVALID);
                }
                invList.add(el.textValue());
            }
        }

        boolean hasPby = body.has("provided_by");
        String pby = null;
        if (hasPby) {
            JsonNode pbyNode = body.get("provided_by");
            if (!pbyNode.isTextual() || !InstRuntimeService.isPlainTextValid(pbyNode.textValue(), false)) {
                return error(ProbErrorCode.FORMAT_VALUE_INVALID);
            }
            pby = pbyNode.textValue();
        }

        boolean hasPwhen = body.has("provide_when");
        String pwhen = null;
        if (hasPwhen) {
            JsonNode pwhenNode = body.get("provide_when");
            if (!pwhenNode.isTextual() || !InstRuntimeService.isPlainTextValid(pwhenNode.textValue(), false)) {
                return error(ProbErrorCode.FORMAT_VALUE_INVALID);
            }
            pwhen = pwhenNode.textValue();
        }

        ResolveProblemInput resolveInput = new ResolveProblemInput(
                eid,
                pid,
                actNode.textValue(),
                hasInv,
                invList,
                hasPby,
                pby,
                hasPwhen,
                pwhen
        );
        ResolveProblemResult res = service.resolve(resolveInput);
        return okPayload(ProbStateExporter.toResolveResultJson(res));
    }

    private static JsonNode executeGet(ObjectNode body, boolean hasState, ProbRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id", "problem_id"), Set.of(), hasState);
        // 第 2 层：① execution_id -> ② problem_id
        String eid = requireExecutionId(body.get("execution_id"));
        String pid = requireProblemId(body.get("problem_id"));

        ProblemSnapshot snap = service.get(eid, pid);
        return ok("problem", ProbStateExporter.toProblemJson(snap));
    }

    private static JsonNode executeList(ObjectNode body, boolean hasState, ProbRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id"), Set.of(), hasState);
        // 第 2 层：execution_id
        String eid = requireExecutionId(body.get("execution_id"));

        List<ProblemSnapshot> probs = service.list(eid);
        return okPayload(ProbStateExporter.toProblemListJson(eid, probs));
    }

    private static FoundAtInput parseFoundAtLayer2(JsonNode faNode) {
        if (faNode == null || !faNode.isObject() || faNode.isEmpty()) {
            throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "found_at 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> entry : faNode.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                        "found_at 属性不能为 null、空对象或空数组: " + entry.getKey()
                );
            }
        }
        for (Iterator<String> it = faNode.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!FOUND_AT_ALLOWED_KEYS.contains(key)) {
                throw new ProbException(ProbErrorCode.FORMAT_KEY_UNKNOWN, "found_at 含未声明的键: " + key);
            }
        }
        if (!faNode.has("kind")) {
            throw new ProbException(ProbErrorCode.FORMAT_KEY_MISSING, "found_at 缺少必填键: kind");
        }
        JsonNode kindNode = faNode.get("kind");
        if (!kindNode.isTextual()) {
            throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "found_at.kind 必须是字符串");
        }
        return new FoundAtInput(
                kindNode.textValue(),
                faNode.has("position"),
                textOrNull(faNode, "position"),
                faNode.has("check_text"),
                textOrNull(faNode, "check_text"),
                faNode.has("name"),
                textOrNull(faNode, "name")
        );
    }

    private static JudgmentInput parseJudgmentLayer2(JsonNode jgNode) {
        if (jgNode == null || !jgNode.isObject() || jgNode.isEmpty()) {
            throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "judgment 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> entry : jgNode.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                        "judgment 属性不能为 null、空对象或空数组: " + entry.getKey()
                );
            }
        }
        for (Iterator<String> it = jgNode.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!JUDGMENT_ALLOWED_KEYS.contains(key)) {
                throw new ProbException(ProbErrorCode.FORMAT_KEY_UNKNOWN, "judgment 含未声明的键: " + key);
            }
        }
        if (!jgNode.has("kind")) {
            throw new ProbException(ProbErrorCode.FORMAT_KEY_MISSING, "judgment 缺少必填键: kind");
        }
        JsonNode kindNode = jgNode.get("kind");
        if (!kindNode.isTextual()) {
            throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "judgment.kind 必须是字符串");
        }
        ProblemJudgmentKind jKind = ProblemJudgmentKind.tryFromLabel(kindNode.textValue())
                .orElseThrow(() -> new ProbException(
                        ProbErrorCode.FORMAT_VALUE_INVALID,
                        "judgment.kind 取值不合法: " + kindNode.textValue()
                ));

        if (jKind == ProblemJudgmentKind.SYSTEM_EXPR) {
            if (!jgNode.has("expression")
                    || !jgNode.has("result")
                    || jgNode.has("conclusion")
                    || jgNode.has("evidence")
                    || jgNode.has("reason")) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                        "judgment 系统计算分支键集合必须精确为 {kind, expression, result}"
                );
            }
            return new JudgmentInput(
                    kindNode.textValue(),
                    true,
                    textOrNull(jgNode, "expression"),
                    true,
                    textOrNull(jgNode, "result"),
                    false,
                    null,
                    false,
                    null,
                    false,
                    null
            );
        }

        // jKind == AI_OR_MECHANICAL
        if (jgNode.has("expression")
                || jgNode.has("result")
                || !jgNode.has("conclusion")
                || !jgNode.has("reason")) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                    "judgment 判断分支必须包含 conclusion、reason 且不能包含 expression 或 result"
            );
        }
        boolean hasEv = jgNode.has("evidence");
        if (hasEv && !jgNode.get("evidence").isArray()) {
            throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "judgment.evidence 必须是数组");
        }
        String conc = textOrNull(jgNode, "conclusion");
        String rsn = textOrNull(jgNode, "reason");
        if (!InstRuntimeService.isPlainTextValid(conc, false)
                || !InstRuntimeService.isPlainTextValid(rsn, false)) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "judgment.conclusion 与 reason 必须为合法普通文本"
            );
        }
        List<String> evList = null;
        if (hasEv) {
            JsonNode evArr = jgNode.get("evidence");
            evList = new ArrayList<>(evArr.size());
            for (int i = 0; i < evArr.size(); i++) {
                JsonNode el = evArr.get(i);
                if (el == null || !el.isTextual()) {
                    throw new ProbException(
                            ProbErrorCode.MATERIAL_POSITION_INVALID,
                            "judgment.evidence 元素必须是素材位置字符串"
                    );
                }
                ProbRuntimeService.parseSingleMaterialPosition(el.textValue());
                evList.add(el.textValue());
            }
        }
        return new JudgmentInput(
                kindNode.textValue(),
                false,
                null,
                false,
                null,
                true,
                conc,
                hasEv,
                evList,
                true,
                rsn
        );
    }

    private static String requireExecutionId(JsonNode node) {
        if (node == null || !node.isTextual() || !LexChars.isInstanceId(node.textValue())) {
            throw new ProbException(ProbErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + node);
        }
        return node.textValue();
    }

    private static String requireProblemId(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw new ProbException(ProbErrorCode.PROBLEM_ID_INVALID, "问题标识必须是字符串: " + node);
        }
        int pno = ProbRuntimeService.requireProblemIdLexical(node.textValue());
        return "p" + pno;
    }

    private static String textOrNull(JsonNode obj, String key) {
        JsonNode child = obj.get(key);
        return child != null && child.isTextual() ? child.textValue() : null;
    }

    private static void checkBodyLayer1(
            ObjectNode body,
            List<String> required,
            Set<String> optional,
            boolean hasState
    ) {
        if (!hasState && body.isEmpty()) {
            throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "顶层请求对象不能为空");
        }
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null、空对象或空数组: " + key
                );
            }
        }
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!required.contains(key) && !optional.contains(key)) {
                throw new ProbException(ProbErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : required) {
            if (!body.has(req)) {
                throw new ProbException(ProbErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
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
                    "能力没有挂上操作前后的问题与实例运行状态", "<无>", "<无>"));
        }
        return ProbStateExpectation
                .verify(capability, input, response, states.get("before"), states.get("after"))
                .map(m -> new PostStateVerifier.PostStateMismatch(
                        m.summary(),
                        JsonResultComparator.formatJson(m.expectedState()),
                        JsonResultComparator.formatJson(m.actualState())));
    }

    private static ObjectNode ok(String key, JsonNode value) {
        ObjectNode payload = NF.objectNode();
        payload.set(key, value);
        return okPayload(payload);
    }

    private static ObjectNode okPayload(ObjectNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode error(ProbErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }
}
