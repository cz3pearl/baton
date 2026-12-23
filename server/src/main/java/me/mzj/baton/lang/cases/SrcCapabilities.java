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
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.src.MaterialDocRecord;
import me.mzj.baton.lang.src.MaterialDocSummary;
import me.mzj.baton.lang.src.MaterialReadResult;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.src.QuoteLocationResult;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.src.state.SrcStateExpectation;
import me.mzj.baton.lang.src.state.SrcStateExporter;
import me.mzj.baton.lang.src.state.SrcStateSeeder;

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
 * 验证台第 6 层（运行原子）步骤 4.1 素材文档与步骤 4.6 原文引文机械定位能力的 JSON 适配（{@code docs/tests/README.md} 三、8）：
 * {@code src.register_doc}、{@code src.read_doc}、{@code src.list_docs}、{@code src.update_doc}、{@code src.delete_doc}、{@code src.locate_quote}。
 * <p>
 * 严格按第 0–3 层检查顺序运行，每次调用在独立沙盒库中经 {@link SrcStateSeeder} 预置或读回核对 {@code before} 状态、
 * 执行能力、导出 {@code after} 状态并触发 {@link SrcStateExpectation} 后状态与输出固定键序核对；
 * {@code mvn test}、验证台与 {@code @Tag("mysql")} 真实临时库共用同一路径。
 */
public final class SrcCapabilities {

    public static final String REGISTER_DOC = "src.register_doc";
    public static final String READ_DOC = "src.read_doc";
    public static final String LIST_DOCS = "src.list_docs";
    public static final String UPDATE_DOC = "src.update_doc";
    public static final String DELETE_DOC = "src.delete_doc";
    public static final String LOCATE_QUOTE = "src.locate_quote";

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = "src.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final String SRC_GROUP = "TC-SRC";
    private static final String SRC_LOC_GROUP = "TC-SRC-LOC";

    private SrcCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");

        register(builder, provider, REGISTER_DOC, "登记素材文档", List.of(SRC_GROUP),
                "见 docs/tests/README.md 三、8（{\"doc\": {doc, doc_no, execution_id, source, char_count, replaces_doc?, content}}，或 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / MATERIAL_CONTENT_EMPTY / EXECUTION_NOT_FOUND / MATERIAL_DOC_NOT_FOUND / MATERIAL_REPLACE_INVALID）");
        register(builder, provider, READ_DOC, "读取素材文档或字符切片", List.of(SRC_GROUP),
                "见 docs/tests/README.md 三、8（整份或 1-based Unicode 码点闭区间切片结果，或 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / EXECUTION_NOT_FOUND / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS）");
        register(builder, provider, LIST_DOCS, "查询执行素材文档清单", List.of(SRC_GROUP),
                "见 docs/tests/README.md 三、8（{\"execution_id\": ..., \"docs\": [...]}，或 FORMAT_* / EXECUTION_ID_INVALID / EXECUTION_NOT_FOUND）");
        register(builder, provider, UPDATE_DOC, "修改素材文档（不可变拦截）", List.of(SRC_GROUP),
                "见 docs/tests/README.md 三、8（已登记文档恒拒绝修改返回 MATERIAL_DOC_IMMUTABLE，或前置 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / MATERIAL_CONTENT_EMPTY / EXECUTION_NOT_FOUND / MATERIAL_DOC_NOT_FOUND）");
        register(builder, provider, DELETE_DOC, "删除素材文档（不可变拦截）", List.of(SRC_GROUP),
                "见 docs/tests/README.md 三、8（已登记文档恒拒绝删除返回 MATERIAL_DOC_IMMUTABLE，或前置 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / EXECUTION_NOT_FOUND / MATERIAL_DOC_NOT_FOUND）");
        register(builder, provider, LOCATE_QUOTE, "原文引文机械定位", List.of(SRC_LOC_GROUP),
                "见 docs/tests/README.md 三、8（{\"position\", \"doc\", \"start\", \"end\", \"quote\"}，或 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / QUOTE_INVALID / EXECUTION_NOT_FOUND / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS / QUOTE_NOT_FOUND / QUOTE_AMBIGUOUS）");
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

    private static JsonNode run(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层 input 不是 JSON 对象 -> 不抛 CapabilityInputException，挂空前后状态并返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = SrcStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(SrcErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：无论是否携带 "state" 键，统一经 SrcStateSeeder.seed 校验预置（或空库读回核对）并取得 before 快照
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = SrcStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response = execute(capability, body, hasState, new SrcRuntimeService(ds));
            ObjectNode after = SrcStateExporter.read(ds);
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
            SrcRuntimeService service
    ) {
        try {
            return switch (capability) {
                case REGISTER_DOC -> executeRegisterDoc(body, hasState, service);
                case READ_DOC -> executeReadDoc(body, hasState, service);
                case LIST_DOCS -> executeListDocs(body, hasState, service);
                case UPDATE_DOC -> executeUpdateDoc(body, hasState, service);
                case DELETE_DOC -> executeDeleteDoc(body, hasState, service);
                case LOCATE_QUOTE -> executeLocateQuote(body, hasState, service);
                default -> throw new IllegalArgumentException("未知的第 6 层素材能力: " + capability);
            };
        } catch (SrcException ex) {
            return error(ex.code());
        }
    }

    private static JsonNode executeRegisterDoc(ObjectNode body, boolean hasState, SrcRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id", "source", "content"), Set.of("replaces_doc"), hasState);
        // 第 2 层：① execution_id -> ② source -> ③ replaces_doc -> ④ content
        String eid = requireExecutionId(body.get("execution_id"));
        JsonNode srcNode = body.get("source");
        if (!srcNode.isTextual() || MaterialSourceKind.tryFromLabel(srcNode.textValue()).isEmpty()) {
            return error(SrcErrorCode.FORMAT_VALUE_INVALID);
        }
        String replacesDoc = null;
        if (body.has("replaces_doc")) {
            JsonNode repNode = body.get("replaces_doc");
            if (!repNode.isTextual()) {
                return error(SrcErrorCode.MATERIAL_POSITION_INVALID);
            }
            replacesDoc = repNode.textValue();
            SrcRuntimeService.parseWholeDocNo(replacesDoc);
        }
        JsonNode contentNode = body.get("content");
        if (!contentNode.isTextual()) {
            return error(SrcErrorCode.MATERIAL_CONTENT_EMPTY);
        }

        MaterialDocRecord record = service.registerDoc(
                eid,
                srcNode.textValue(),
                contentNode.textValue(),
                replacesDoc
        );
        return ok("doc", SrcStateExporter.toRegisteredDocJson(record));
    }

    private static JsonNode executeReadDoc(ObjectNode body, boolean hasState, SrcRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id", "position"), Set.of(), hasState);
        // 第 2 层：① execution_id -> ② position
        String eid = requireExecutionId(body.get("execution_id"));
        JsonNode posNode = body.get("position");
        if (!posNode.isTextual()) {
            return error(SrcErrorCode.MATERIAL_POSITION_INVALID);
        }

        MaterialReadResult result = service.readDoc(eid, posNode.textValue());
        ObjectNode root = NF.objectNode();
        root.set("ok", SrcStateExporter.toReadDocJson(result));
        return root;
    }

    private static JsonNode executeListDocs(ObjectNode body, boolean hasState, SrcRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id"), Set.of(), hasState);
        // 第 2 层：execution_id
        String eid = requireExecutionId(body.get("execution_id"));

        List<MaterialDocSummary> docs = service.listDocs(eid);
        ObjectNode payload = NF.objectNode();
        payload.put("execution_id", eid);
        ArrayNode docsArr = NF.arrayNode();
        for (MaterialDocSummary doc : docs) {
            docsArr.add(SrcStateExporter.toListedDocJson(doc));
        }
        payload.set("docs", docsArr);
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static JsonNode executeUpdateDoc(ObjectNode body, boolean hasState, SrcRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id", "doc", "content"), Set.of(), hasState);
        // 第 2 层：① execution_id -> ② doc -> ③ content
        String eid = requireExecutionId(body.get("execution_id"));
        JsonNode docNode = body.get("doc");
        if (!docNode.isTextual()) {
            return error(SrcErrorCode.MATERIAL_POSITION_INVALID);
        }
        SrcRuntimeService.parseWholeDocNo(docNode.textValue());
        JsonNode contentNode = body.get("content");
        if (!contentNode.isTextual()) {
            return error(SrcErrorCode.MATERIAL_CONTENT_EMPTY);
        }

        service.updateDoc(eid, docNode.textValue(), contentNode.textValue());
        return error(SrcErrorCode.MATERIAL_DOC_IMMUTABLE);
    }

    private static JsonNode executeDeleteDoc(ObjectNode body, boolean hasState, SrcRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id", "doc"), Set.of(), hasState);
        // 第 2 层：① execution_id -> ② doc
        String eid = requireExecutionId(body.get("execution_id"));
        JsonNode docNode = body.get("doc");
        if (!docNode.isTextual()) {
            return error(SrcErrorCode.MATERIAL_POSITION_INVALID);
        }

        service.deleteDoc(eid, docNode.textValue());
        return error(SrcErrorCode.MATERIAL_DOC_IMMUTABLE);
    }

    private static JsonNode executeLocateQuote(ObjectNode body, boolean hasState, SrcRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id", "scope", "quote"), Set.of(), hasState);
        // 第 2 层：① execution_id -> ② scope -> ③ quote
        String eid = requireExecutionId(body.get("execution_id"));
        JsonNode scopeNode = body.get("scope");
        if (!scopeNode.isArray()) {
            return error(SrcErrorCode.FORMAT_STRUCTURE_INVALID);
        }
        List<String> scopeList = new ArrayList<>(scopeNode.size());
        for (int i = 0; i < scopeNode.size(); i++) {
            JsonNode item = scopeNode.get(i);
            if (item == null || !item.isTextual()) {
                return error(SrcErrorCode.MATERIAL_POSITION_INVALID);
            }
            try {
                MaterialPosition.parse(item.textValue());
            } catch (LexException ex) {
                return error(SrcErrorCode.MATERIAL_POSITION_INVALID);
            }
            scopeList.add(item.textValue());
        }
        JsonNode quoteNode = body.get("quote");
        if (quoteNode == null
                || !quoteNode.isTextual()
                || quoteNode.textValue().isEmpty()
                || quoteNode.textValue().indexOf('\0') >= 0) {
            return error(SrcErrorCode.QUOTE_INVALID);
        }

        QuoteLocationResult result = service.locateQuote(eid, scopeList, quoteNode.textValue());
        ObjectNode root = NF.objectNode();
        root.set("ok", SrcStateExporter.toLocatedQuoteJson(result));
        return root;
    }

    private static String requireExecutionId(JsonNode eidNode) {
        if (eidNode == null || !eidNode.isTextual() || !LexChars.isInstanceId(eidNode.textValue())) {
            throw new SrcException(SrcErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + eidNode);
        }
        return eidNode.textValue();
    }

    private static void checkBodyLayer1(
            ObjectNode body,
            List<String> required,
            Set<String> optional,
            boolean hasState
    ) {
        if (!hasState && body.isEmpty()) {
            throw new SrcException(SrcErrorCode.FORMAT_STRUCTURE_INVALID, "顶层请求对象不能为空");
        }
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isArray() && val.isEmpty())
                    || (val.isObject() && val.isEmpty())) {
                throw new SrcException(
                        SrcErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null、空数组或空对象: " + entry.getKey()
                );
            }
        }
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!required.contains(key) && !optional.contains(key)) {
                throw new SrcException(SrcErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : required) {
            if (!body.has(req)) {
                throw new SrcException(SrcErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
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
                    "能力没有挂上操作前后的素材运行状态", "<无>", "<无>"));
        }
        return SrcStateExpectation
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

    private static ObjectNode error(SrcErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }
}
