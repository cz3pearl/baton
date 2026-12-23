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
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstException;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceMaterialSource;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.inst.VoidSubtreeResult;
import me.mzj.baton.lang.inst.state.InstStateExpectation;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.inst.state.InstStateSeeder;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.library.state.StateRejectedException;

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
 * 验证台第 6 层（运行原子）步骤 4.2 实例与字段提取结果能力的 JSON 适配（{@code docs/tests/README.md} 三、8）：
 * {@code inst.create_root}、{@code inst.create_child}、{@code inst.append_material}、{@code inst.put_field}、
 * {@code inst.complete}、{@code inst.void_subtree}、{@code inst.get}。
 * <p>
 * 严格按第 0–3 层及同层参数检查优先级运行，每次调用在独立沙盒库中经 {@link InstStateSeeder} 预置或读回核对
 * {@code before} 状态、执行能力、导出 {@code after} 状态并触发 {@link InstStateExpectation} 后状态与输出固定键序核对；
 * {@code mvn test}、验证台与 {@code @Tag("mysql")} 真实临时库共用同一路径。
 */
public final class InstCapabilities {

    public static final String CREATE_ROOT = "inst.create_root";
    public static final String CREATE_CHILD = "inst.create_child";
    public static final String APPEND_MATERIAL = "inst.append_material";
    public static final String PUT_FIELD = "inst.put_field";
    public static final String COMPLETE = "inst.complete";
    public static final String VOID_SUBTREE = "inst.void_subtree";
    public static final String GET = "inst.get";

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = "inst.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final String INST_GROUP = "TC-INST";

    private static final Set<String> PUT_ER_ALLOWED_KEYS = Set.of(
            "value_kind",
            "value",
            "child_instance_id",
            "ref_target_id",
            "source",
            "status",
            "provided_by",
            "provide_when"
    );

    private static final List<String> PUT_ER_REQUIRED_KEYS = List.of(
            "value_kind",
            "source",
            "status"
    );

    private static final Set<String> PUT_SOURCE_ALLOWED_KEYS = Set.of(
            "kind",
            "basis_positions",
            "materials"
    );

    private static final List<String> PUT_SOURCE_REQUIRED_KEYS = List.of(
            "kind",
            "materials"
    );

    private InstCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");

        register(builder, provider, CREATE_ROOT, "创建根实例", List.of(INST_GROUP),
                "见 docs/tests/README.md 三、8（{\"instance\": <InstanceSnapshot>}，或 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / EXECUTION_NOT_FOUND / ROOT_INSTANCE_ALREADY_EXISTS / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS）");
        register(builder, provider, CREATE_CHILD, "创建下层子实例", List.of(INST_GROUP),
                "见 docs/tests/README.md 三、8（{\"instance\": <InstanceSnapshot>}，或 FORMAT_* / INSTANCE_ID_INVALID / IDENTIFIER_INVALID / TYPE_INVALID / MATERIAL_POSITION_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / VERSION_NOT_FOUND / FIELD_KIND_MISMATCH / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS / STORAGE_CONFLICT）");
        register(builder, provider, APPEND_MATERIAL, "追加实例素材", List.of(INST_GROUP),
                "见 docs/tests/README.md 三、8（{\"instance\": <InstanceSnapshot>}，或 FORMAT_* / INSTANCE_ID_INVALID / MATERIAL_POSITION_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS）");
        register(builder, provider, PUT_FIELD, "写入字段状态与提取结果", List.of(INST_GROUP),
                "见 docs/tests/README.md 三、8（{\"instance\": <InstanceSnapshot>}，或 FORMAT_* / INSTANCE_ID_INVALID / IDENTIFIER_INVALID / MATERIAL_POSITION_INVALID / INSTANCE_POSITION_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / FIELD_VALUE_INVALID / REFERENCE_TARGET_INVALID / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS / STORAGE_CONFLICT）");
        register(builder, provider, COMPLETE, "标记实例处理完成", List.of(INST_GROUP),
                "见 docs/tests/README.md 三、8（{\"instance\": <InstanceSnapshot>}，或 FORMAT_* / INSTANCE_ID_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE）");
        register(builder, provider, VOID_SUBTREE, "作废实例子树", List.of(INST_GROUP),
                "见 docs/tests/README.md 三、8（{\"voided_ids\": [...], \"root_voided\": <InstanceSnapshot>}，或 FORMAT_* / INSTANCE_ID_INVALID / INSTANCE_NOT_FOUND / INSTANCE_ALREADY_VOIDED / STORAGE_CONFLICT）");
        register(builder, provider, GET, "读取实例快照", List.of(INST_GROUP),
                "见 docs/tests/README.md 三、8（{\"instance\": <InstanceSnapshot>}，或 FORMAT_* / INSTANCE_ID_INVALID / INSTANCE_NOT_FOUND）");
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
            ObjectNode empty = InstStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(InstErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：无论是否携带 "state" 键，统一经 InstStateSeeder.seed 校验预置（或空库读回核对）并取得 before 快照
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = InstStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response = execute(capability, body, hasState, new InstRuntimeService(ds));
            ObjectNode after = InstStateExporter.read(ds);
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
            InstRuntimeService service
    ) {
        try {
            return switch (capability) {
                case CREATE_ROOT -> executeCreateRoot(body, hasState, service);
                case CREATE_CHILD -> executeCreateChild(body, hasState, service);
                case APPEND_MATERIAL -> executeAppendMaterial(body, hasState, service);
                case PUT_FIELD -> executePutField(body, hasState, service);
                case COMPLETE -> executeComplete(body, hasState, service);
                case VOID_SUBTREE -> executeVoidSubtree(body, hasState, service);
                case GET -> executeGet(body, hasState, service);
                default -> throw new IllegalArgumentException("未知的第 6 层实例能力: " + capability);
            };
        } catch (InstException ex) {
            return error(ex.code());
        }
    }

    private static JsonNode executeCreateRoot(ObjectNode body, boolean hasState, InstRuntimeService service) {
        checkBodyLayer1(body, List.of("execution_id", "materials"), Set.of(), Set.of(), hasState);
        // 第 2 层：① execution_id -> ② materials
        String eid = requireExecutionId(body.get("execution_id"));
        List<String> materials = parseMaterialsArrayLayer2(body.get("materials"));

        InstanceSnapshot snap = service.createRoot(eid, materials);
        return ok("instance", InstStateExporter.toInstanceJson(snap));
    }

    private static JsonNode executeCreateChild(ObjectNode body, boolean hasState, InstRuntimeService service) {
        checkBodyLayer1(
                body,
                List.of("parent_instance_id", "field", "type"),
                Set.of("item_seq", "materials"),
                Set.of(),
                hasState
        );
        // 第 2 层：① parent_instance_id -> ② field -> ③ item_seq -> ④ type -> ⑤ materials
        String parentId = requireInstanceId(body.get("parent_instance_id"));
        String field = requireIdentifier(body.get("field"));
        Integer itemSeq = null;
        if (body.has("item_seq")) {
            itemSeq = requirePositiveInt(body.get("item_seq"));
        }
        JsonNode typeNode = body.get("type");
        if (!typeNode.isTextual()) {
            return error(InstErrorCode.TYPE_INVALID);
        }
        String type = typeNode.textValue();
        InstRuntimeService.parseStaticOrBuiltinTypeForCreateChild(type);

        List<String> materials = List.of();
        if (body.has("materials")) {
            materials = parseMaterialsArrayLayer2(body.get("materials"));
        }

        InstanceSnapshot snap = service.createChild(parentId, field, itemSeq, type, materials);
        return ok("instance", InstStateExporter.toInstanceJson(snap));
    }

    private static JsonNode executeAppendMaterial(ObjectNode body, boolean hasState, InstRuntimeService service) {
        checkBodyLayer1(body, List.of("instance_id", "position", "source"), Set.of(), Set.of(), hasState);
        // 第 2 层：① instance_id -> ② position -> ③ source
        String instanceId = requireInstanceId(body.get("instance_id"));
        JsonNode posNode = body.get("position");
        if (!posNode.isTextual()) {
            return error(InstErrorCode.MATERIAL_POSITION_INVALID);
        }
        InstRuntimeService.parseSingleMaterialPosition(posNode.textValue());

        JsonNode srcNode = body.get("source");
        if (!srcNode.isTextual()
                || InstanceMaterialSource.tryFromLabel(srcNode.textValue())
                        .filter(InstanceMaterialSource::isAppendAllowed)
                        .isEmpty()) {
            return error(InstErrorCode.FORMAT_VALUE_INVALID);
        }

        InstanceSnapshot snap = service.appendMaterial(instanceId, posNode.textValue(), srcNode.textValue());
        return ok("instance", InstStateExporter.toInstanceJson(snap));
    }

    private static JsonNode executePutField(ObjectNode body, boolean hasState, InstRuntimeService service) {
        checkBodyLayer1(
                body,
                List.of("instance_id", "field", "status"),
                Set.of("provided_by", "provide_when", "result", "items"),
                Set.of("items"),
                hasState
        );
        // 第 2 层：① instance_id -> ② field -> ③ 字段级 status、暂缺配对、result/items 互斥、待处理无提取结果
        String instanceId = requireInstanceId(body.get("instance_id"));
        String field = requireIdentifier(body.get("field"));

        JsonNode statusNode = body.get("status");
        if (!statusNode.isTextual()) {
            return error(InstErrorCode.FORMAT_VALUE_INVALID);
        }
        FieldStatus fieldStatus = FieldStatus.tryFromLabel(statusNode.textValue())
                .filter(FieldStatus::isAllowedInStep42Field)
                .orElseThrow(() -> new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "步骤 4.2 不允许的字段状态: " + statusNode.textValue()
                ));

        String providedBy = null;
        String provideWhen = null;
        if (fieldStatus == FieldStatus.MISSING_TEMP) {
            JsonNode pbyNode = body.get("provided_by");
            JsonNode pwhenNode = body.get("provide_when");
            if (pbyNode == null
                    || !pbyNode.isTextual()
                    || pwhenNode == null
                    || !pwhenNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(pbyNode.textValue(), false)
                    || !InstRuntimeService.isPlainTextValid(pwhenNode.textValue(), false)) {
                return error(InstErrorCode.FORMAT_VALUE_INVALID);
            }
            providedBy = pbyNode.textValue();
            provideWhen = pwhenNode.textValue();
        } else if (body.has("provided_by") || body.has("provide_when")) {
            return error(InstErrorCode.FORMAT_VALUE_INVALID);
        }

        boolean hasResult = body.has("result");
        boolean hasItems = body.has("items");
        if (hasResult && hasItems) {
            return error(InstErrorCode.FORMAT_VALUE_INVALID);
        }
        if (fieldStatus == FieldStatus.PENDING
                && (hasResult || (hasItems && body.get("items").isArray() && !body.get("items").isEmpty()))) {
            return error(InstErrorCode.FORMAT_VALUE_INVALID);
        }

        // ④ result / items[*] 子结构、允许键白名单、词法及状态聚合一致性
        if (hasItems && !body.get("items").isArray()) {
            return error(InstErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        ExtractionInput parsedResult = null;
        List<ExtractionInput> parsedItems = null;
        if (hasResult) {
            parsedResult = parsePutExtractionItemLayer2(body.get("result"));
            if (fieldStatus != parsedResult.status()) {
                return error(InstErrorCode.FORMAT_VALUE_INVALID);
            }
            if (fieldStatus == FieldStatus.MISSING_TEMP
                    && (!providedBy.equals(parsedResult.providedBy())
                            || !provideWhen.equals(parsedResult.provideWhen()))) {
                return error(InstErrorCode.FORMAT_VALUE_INVALID);
            }
        } else if (hasItems) {
            JsonNode itemsNode = body.get("items");
            parsedItems = new ArrayList<>(itemsNode.size());
            for (int i = 0; i < itemsNode.size(); i++) {
                parsedItems.add(parsePutExtractionItemLayer2(itemsNode.get(i)));
            }
            if (!parsedItems.isEmpty()) {
                ExtractionInput aggItem = null;
                for (ExtractionInput item : parsedItems) {
                    if (aggItem == null || item.status().aggregationRank() > aggItem.status().aggregationRank()) {
                        aggItem = item;
                    }
                }
                if (fieldStatus != aggItem.status()) {
                    return error(InstErrorCode.FORMAT_VALUE_INVALID);
                }
                if (aggItem.status() == FieldStatus.MISSING_TEMP
                        && (!providedBy.equals(aggItem.providedBy())
                                || !provideWhen.equals(aggItem.provideWhen()))) {
                    return error(InstErrorCode.FORMAT_VALUE_INVALID);
                }
            }
        }

        PutFieldInput input = new PutFieldInput(
                instanceId,
                field,
                fieldStatus,
                providedBy,
                provideWhen,
                hasResult,
                parsedResult,
                hasItems,
                parsedItems
        );
        InstanceSnapshot snap = service.putField(input);
        return ok("instance", InstStateExporter.toInstanceJson(snap));
    }

    private static JsonNode executeComplete(ObjectNode body, boolean hasState, InstRuntimeService service) {
        checkBodyLayer1(body, List.of("instance_id"), Set.of(), Set.of(), hasState);
        // 第 2 层：instance_id
        String instanceId = requireInstanceId(body.get("instance_id"));

        InstanceSnapshot snap = service.complete(instanceId);
        return ok("instance", InstStateExporter.toInstanceJson(snap));
    }

    private static JsonNode executeVoidSubtree(ObjectNode body, boolean hasState, InstRuntimeService service) {
        checkBodyLayer1(body, List.of("instance_id", "reason"), Set.of("voided_by"), Set.of(), hasState);
        // 第 2 层：① instance_id -> ② reason -> ③ voided_by
        String instanceId = requireInstanceId(body.get("instance_id"));
        JsonNode reasonNode = body.get("reason");
        if (!reasonNode.isTextual() || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
            return error(InstErrorCode.FORMAT_VALUE_INVALID);
        }
        String voidedBy = null;
        if (body.has("voided_by")) {
            voidedBy = requireInstanceId(body.get("voided_by"));
            if (voidedBy.equals(instanceId)) {
                return error(InstErrorCode.FORMAT_VALUE_INVALID);
            }
        }

        VoidSubtreeResult result = service.voidSubtree(instanceId, reasonNode.textValue(), voidedBy);
        ObjectNode root = NF.objectNode();
        root.set("ok", InstStateExporter.toVoidSubtreeJson(result));
        return root;
    }

    private static JsonNode executeGet(ObjectNode body, boolean hasState, InstRuntimeService service) {
        checkBodyLayer1(body, List.of("instance_id"), Set.of(), Set.of(), hasState);
        // 第 2 层：instance_id
        String instanceId = requireInstanceId(body.get("instance_id"));

        InstanceSnapshot snap = service.get(instanceId);
        return ok("instance", InstStateExporter.toInstanceJson(snap));
    }

    private static ExtractionInput parsePutExtractionItemLayer2(JsonNode erNode) {
        if (erNode == null || !erNode.isObject() || erNode.isEmpty()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "提取结果必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> entry : erNode.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw new InstException(
                        InstErrorCode.FORMAT_STRUCTURE_INVALID,
                        "提取结果属性不能为 null、空对象或空数组: " + entry.getKey()
                );
            }
        }
        if (erNode.has("source") && !erNode.get("source").isObject()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "提取结果 source 必须是对象");
        }

        for (Iterator<String> it = erNode.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!PUT_ER_ALLOWED_KEYS.contains(key)) {
                throw new InstException(InstErrorCode.FORMAT_KEY_UNKNOWN, "提取结果含未声明或只读键: " + key);
            }
        }
        for (String req : PUT_ER_REQUIRED_KEYS) {
            if (!erNode.has(req)) {
                throw new InstException(InstErrorCode.FORMAT_KEY_MISSING, "提取结果缺少必填键: " + req);
            }
        }

        JsonNode vkNode = erNode.get("value_kind");
        if (!vkNode.isTextual()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "value_kind 必须是字符串");
        }
        ValueKind vk = ValueKind.tryFromLabel(vkNode.textValue())
                .orElseThrow(() -> new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "未知的 value_kind: " + vkNode.textValue()
                ));

        String literalValue = null;
        String childInstanceId = null;
        String refTargetId = null;
        if (vk == ValueKind.LITERAL) {
            if (!erNode.has("value") || erNode.has("child_instance_id") || erNode.has("ref_target_id")) {
                throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "字面量提取结果载荷键不匹配");
            }
            if (!erNode.get("value").isTextual()) {
                throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "字面量 value 必须是字符串");
            }
            literalValue = erNode.get("value").textValue();
        } else if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
            if (!erNode.has("child_instance_id") || erNode.has("value") || erNode.has("ref_target_id")) {
                throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "下层实例/定义数据载荷键不匹配");
            }
            childInstanceId = requireInstanceId(erNode.get("child_instance_id"));
        } else {
            if (!erNode.has("ref_target_id") || erNode.has("value") || erNode.has("child_instance_id")) {
                throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "引用提取结果载荷键不匹配");
            }
            refTargetId = requireInstanceId(erNode.get("ref_target_id"));
        }

        SourceInput sourceInput = parsePutSourceLayer2(erNode.get("source"));

        JsonNode istNode = erNode.get("status");
        if (!istNode.isTextual()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "提取结果 status 必须是字符串");
        }
        FieldStatus itemStatus = FieldStatus.tryFromLabel(istNode.textValue())
                .filter(FieldStatus::isAllowedInStep42Item)
                .orElseThrow(() -> new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "步骤 4.2 不允许的提取结果状态: " + istNode.textValue()
                ));

        String itemProvidedBy = null;
        String itemProvideWhen = null;
        if (itemStatus == FieldStatus.MISSING_TEMP) {
            JsonNode pbyNode = erNode.get("provided_by");
            JsonNode pwhenNode = erNode.get("provide_when");
            if (pbyNode == null
                    || !pbyNode.isTextual()
                    || pwhenNode == null
                    || !pwhenNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(pbyNode.textValue(), false)
                    || !InstRuntimeService.isPlainTextValid(pwhenNode.textValue(), false)) {
                throw new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "暂缺提取结果必须同时提供合法普通文本 provided_by 与 provide_when"
                );
            }
            itemProvidedBy = pbyNode.textValue();
            itemProvideWhen = pwhenNode.textValue();
        } else if (erNode.has("provided_by") || erNode.has("provide_when")) {
            throw new InstException(
                    InstErrorCode.FORMAT_VALUE_INVALID,
                    "非暂缺提取结果不能携带 provided_by 或 provide_when"
            );
        }

        return new ExtractionInput(
                vk,
                literalValue,
                childInstanceId,
                refTargetId,
                sourceInput,
                itemStatus,
                itemProvidedBy,
                itemProvideWhen
        );
    }

    private static SourceInput parsePutSourceLayer2(JsonNode srcNode) {
        if (srcNode == null || !srcNode.isObject() || srcNode.isEmpty()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "source 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> entry : srcNode.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (!"basis_positions".equals(key) && val.isArray() && val.isEmpty())) {
                throw new InstException(
                        InstErrorCode.FORMAT_STRUCTURE_INVALID,
                        "source 属性不能为 null 或不允许的空容器: " + key
                );
            }
        }
        if (srcNode.has("basis_positions") && !srcNode.get("basis_positions").isArray()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "source.basis_positions 必须是数组");
        }
        if (srcNode.has("materials") && !srcNode.get("materials").isArray()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "source.materials 必须是数组");
        }

        for (Iterator<String> it = srcNode.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!PUT_SOURCE_ALLOWED_KEYS.contains(key)) {
                throw new InstException(InstErrorCode.FORMAT_KEY_UNKNOWN, "source 含未知键: " + key);
            }
        }
        for (String req : PUT_SOURCE_REQUIRED_KEYS) {
            if (!srcNode.has(req)) {
                throw new InstException(InstErrorCode.FORMAT_KEY_MISSING, "source 缺少必填键: " + req);
            }
        }

        JsonNode skindNode = srcNode.get("kind");
        if (!skindNode.isTextual()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "source.kind 必须是字符串");
        }
        ValueSourceKind skind = ValueSourceKind.tryFromLabel(skindNode.textValue())
                .orElseThrow(() -> new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "未知的 source.kind: " + skindNode.textValue()
                ));

        if (skind != ValueSourceKind.INFERENCE && srcNode.has("basis_positions")) {
            throw new InstException(
                    InstErrorCode.FORMAT_STRUCTURE_INVALID,
                    "仅 source.kind=='推断' 时允许携带 basis_positions"
            );
        }

        List<String> basisPositions = null;
        if (skind == ValueSourceKind.INFERENCE) {
            basisPositions = new ArrayList<>();
            if (srcNode.has("basis_positions")) {
                JsonNode bpsNode = srcNode.get("basis_positions");
                for (int i = 0; i < bpsNode.size(); i++) {
                    JsonNode bpItem = bpsNode.get(i);
                    if (bpItem == null || !bpItem.isTextual()) {
                        throw new InstException(
                                InstErrorCode.INSTANCE_POSITION_INVALID,
                                "basis_positions 元素必须是字符串"
                        );
                    }
                    String bpText = bpItem.textValue();
                    try {
                        InstancePosition.parse(bpText);
                    } catch (LexException ex) {
                        throw new InstException(
                                InstErrorCode.INSTANCE_POSITION_INVALID,
                                "推断依据实例位置词法不合法: " + bpText,
                                ex
                        );
                    }
                    basisPositions.add(bpText);
                }
            }
        }

        JsonNode matsNode = srcNode.get("materials");
        List<String> materials = new ArrayList<>(matsNode.size());
        for (int i = 0; i < matsNode.size(); i++) {
            JsonNode mpItem = matsNode.get(i);
            if (mpItem == null || !mpItem.isTextual()) {
                throw new InstException(InstErrorCode.MATERIAL_POSITION_INVALID, "source.materials 元素必须是字符串");
            }
            String mpText = mpItem.textValue();
            InstRuntimeService.parseSingleMaterialPosition(mpText);
            materials.add(mpText);
        }

        return new SourceInput(skind, basisPositions, materials);
    }

    private static List<String> parseMaterialsArrayLayer2(JsonNode matsNode) {
        if (matsNode == null || !matsNode.isArray()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "materials 必须是数组");
        }
        List<String> materials = new ArrayList<>(matsNode.size());
        for (int i = 0; i < matsNode.size(); i++) {
            JsonNode item = matsNode.get(i);
            if (item == null || !item.isTextual()) {
                throw new InstException(InstErrorCode.MATERIAL_POSITION_INVALID, "素材位置必须是字符串");
            }
            String pos = item.textValue();
            InstRuntimeService.parseSingleMaterialPosition(pos);
            materials.add(pos);
        }
        return materials;
    }

    private static String requireExecutionId(JsonNode node) {
        if (node == null || !node.isTextual() || !LexChars.isInstanceId(node.textValue())) {
            throw new InstException(InstErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + node);
        }
        return node.textValue();
    }

    private static String requireInstanceId(JsonNode node) {
        if (node == null || !node.isTextual() || !LexChars.isInstanceId(node.textValue())) {
            throw new InstException(InstErrorCode.INSTANCE_ID_INVALID, "实例标识词法不合法: " + node);
        }
        return node.textValue();
    }

    private static String requireIdentifier(JsonNode node) {
        if (node == null || !node.isTextual() || !LexChars.isIdentifier(node.textValue())) {
            throw new InstException(InstErrorCode.IDENTIFIER_INVALID, "标识符词法不合法: " + node);
        }
        return node.textValue();
    }

    private static int requirePositiveInt(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "必须是 1..2147483647 的正整数: " + node);
        }
        int val = node.intValue();
        if (val < 1) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "必须是 >= 1 的正整数: " + val);
        }
        return val;
    }

    private static void checkBodyLayer1(
            ObjectNode body,
            List<String> required,
            Set<String> optional,
            Set<String> allowedEmptyListKeys,
            boolean hasState
    ) {
        if (!hasState && body.isEmpty()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "顶层请求对象不能为空");
        }
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty() && !allowedEmptyListKeys.contains(key))) {
                throw new InstException(
                        InstErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null、空对象或不允许为空的空数组: " + key
                );
            }
        }
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!required.contains(key) && !optional.contains(key)) {
                throw new InstException(InstErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : required) {
            if (!body.has(req)) {
                throw new InstException(InstErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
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
                    "能力没有挂上操作前后的实例运行状态", "<无>", "<无>"));
        }
        return InstStateExpectation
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

    private static ObjectNode error(InstErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }
}
