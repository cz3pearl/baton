package me.mzj.baton.lang.inst.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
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
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexErrorCode;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.PathSegment;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.IdentUsage;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.src.state.SrcStateSeeder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 步骤 4.2 {@code inst.*} 前置状态 {@code state} 联合校验与单事务三遍原子预置器（{@code docs/tests/README.md} 三、8（一）（四）（六））：
 * <ul>
 *   <li>{@code !stateKeyPresent} 时免开写事务，直接调用 {@link InstStateExporter#read(DataSource)} 并与
 *       {@link InstStateExporter#emptyState()} 做值相等及规范键序逐字节核对（存在残留行抛 {@link IllegalStateException}）；</li>
 *   <li>{@code stateKeyPresent} 时校验顶层 {@code state} 为非 {@code null} 的 JSON 对象（允许空对象 {@code {}}）且顶层键严格属于
 *       {@code {"finalized", "designs", "allocated_ids", "executions", "material_docs", "instances"}}（拒绝
 *       {@code corrupted_finalized}、{@code problems} 与未知键）；</li>
 *   <li>在单个 {@link JdbcTransactions#write} 事务内复用 {@link SrcStateSeeder#seedBaseInTransaction} 并经三遍流程
 *       （Pass 1 节点与列表叶子项落库及 {@code voided_by} 回填 → Pass 2a 字段状态与提取结果及出处落库 → Pass 2b 跨实例引用链与动态值字面量核对）
 *       完成全不变量校验，任何违规或约束冲突统一转抛 {@link StateRejectedException} 触发整事务回滚零残留，提交后与
 *       {@link InstStateExporter#read(DataSource)} 做双重往返自检。</li>
 * </ul>
 */
public final class InstStateSeeder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final List<String> BASE_SRC_KEYS = List.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "material_docs"
    );

    private static final Set<String> ALLOWED_STATE_KEYS = Set.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances"
    );

    private static final Set<String> ALLOWED_INSTANCE_KEYS = Set.of(
            "instance_id",
            "execution_id",
            "type",
            "parent_instance_id",
            "parent_field",
            "item_seq",
            "status",
            "voided",
            "void_reason",
            "voided_by",
            "materials",
            "fields"
    );

    private static final List<String> REQUIRED_INSTANCE_KEYS = List.of(
            "instance_id",
            "execution_id",
            "type"
    );

    private static final Set<String> ALLOWED_FIELD_KEYS = Set.of(
            "field",
            "quantity",
            "status",
            "blocked_by_problem",
            "provided_by",
            "provide_when",
            "result",
            "items"
    );

    private static final Set<String> BASE_ALLOWED_ER_KEYS = Set.of(
            "value_kind",
            "value",
            "child_instance_id",
            "ref_target_id",
            "ref_position",
            "source",
            "status",
            "blocked_by_problem",
            "provided_by",
            "provide_when"
    );

    private static final Set<String> LIST_ALLOWED_ER_KEYS = Set.of(
            "item_id",
            "item_seq",
            "item_position",
            "value_kind",
            "value",
            "child_instance_id",
            "ref_target_id",
            "ref_position",
            "source",
            "status",
            "blocked_by_problem",
            "provided_by",
            "provide_when"
    );

    private static final Set<String> ALLOWED_SOURCE_KEYS = Set.of(
            "kind",
            "basis_positions",
            "materials"
    );

    public record DeferredBlockedFieldState(
            long fieldStateRowId,
            String executionIdent,
            String problemId,
            String where
    ) {
    }

    public record DeferredBlockedFieldValue(
            long fieldValueRowId,
            String executionIdent,
            String problemId,
            String where
    ) {
    }

    public record ProblemBaseSeedResult(
            ObjectNode expectedFiveKeyState,
            List<DeferredBlockedFieldState> deferredBlockedFieldStates,
            List<DeferredBlockedFieldValue> deferredBlockedFieldValues
    ) {
    }

    private InstStateSeeder() {
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        if (!stateKeyPresent) {
            ObjectNode expected = InstStateExporter.emptyState();
            ObjectNode actual = InstStateExporter.read(dataSource);
            if (!expected.equals(actual)
                    || !CanonicalJsonPrinter.printJsonNode(expected)
                            .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
                throw new IllegalStateException(
                        "实例阶段未携带前置 state 时数据库存在未清理残留数据：期望 " + expected + "，实际 " + actual
                );
            }
            return actual;
        }

        validateTopLevelState(state);

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedBaseInTransaction(catalog, conn, state, true, capability, false);
        });

        ObjectNode actual = InstStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "实例阶段预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
            );
        }
        return actual;
    }

    public static ObjectNode seedBaseInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability,
            boolean allowBlocked
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        if (allowBlocked) {
            throw new UnsupportedOperationException("步骤 4.2 独立实例预置入口不允许直接写入受阻外键，请使用 seedInstancesForProblemStateInTransaction");
        }
        try {
            return seedInTransaction(catalog, conn, state, stateKeyPresent, capability, false, null, null);
        } catch (DbStorageException ex) {
            throw new StateRejectedException("state 无法存入数据库（" + ex.code() + "）: " + ex.getMessage(), ex);
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)
                    || DbConstraintClassifier.extractConstraintName(ex).isPresent()) {
                throw new StateRejectedException("state 违反数据库约束: " + ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    /**
     * 供步骤 4.4 {@code ProbStateSeeder} 在同一写事务内调用的实例预置桥接方法：
     * 放行字段级与结果项级 {@code "status": "受阻"} 及词法合法的 {@code "blocked_by_problem": "pK"}，
     * 核对单值一致性与列表状态优先级聚合一致性，并以合法过渡态 {@code PENDING + NULL} 先行落库，
     * 返回待在 {@code run_problem} 落库后联合校验回填的受阻条目清单。
     */
    public static ProblemBaseSeedResult seedInstancesForProblemStateInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            String capability
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        List<DeferredBlockedFieldState> deferredStates = new ArrayList<>();
        List<DeferredBlockedFieldValue> deferredValues = new ArrayList<>();
        try {
            ObjectNode expectedRoot = seedInTransaction(
                    catalog,
                    conn,
                    state,
                    true,
                    capability,
                    true,
                    deferredStates,
                    deferredValues
            );
            return new ProblemBaseSeedResult(
                    expectedRoot,
                    List.copyOf(deferredStates),
                    List.copyOf(deferredValues)
            );
        } catch (DbStorageException ex) {
            throw new StateRejectedException("state 无法存入数据库（" + ex.code() + "）: " + ex.getMessage(), ex);
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)
                    || DbConstraintClassifier.extractConstraintName(ex).isPresent()) {
                throw new StateRejectedException("state 违反数据库约束: " + ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    private static void validateTopLevelState(JsonNode state) {
        if (state == null || state.isNull() || !state.isObject()) {
            throw reject("state 给出时必须是 JSON 对象，不能为 null 或其他类型");
        }
        for (Iterator<String> it = state.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ALLOWED_STATE_KEYS.contains(key)) {
                throw reject("state 含未知或不允许的键: " + key);
            }
        }
        if (state.has("instances")) {
            JsonNode instNode = state.get("instances");
            if (instNode == null || instNode.isNull() || !instNode.isArray()) {
                throw reject("state.instances 必须是数组");
            }
        }
    }

    private static ObjectNode seedInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability,
            boolean allowBlocked,
            List<DeferredBlockedFieldState> deferredBlockedStates,
            List<DeferredBlockedFieldValue> deferredBlockedValues
    ) throws SQLException {
        if (!stateKeyPresent) {
            return InstStateExporter.emptyState();
        }
        validateTopLevelState(state);

        ObjectNode srcState = NF.objectNode();
        for (String key : BASE_SRC_KEYS) {
            if (state.has(key)) {
                srcState.set(key, state.get(key));
            }
        }

        ObjectNode expectedRoot = SrcStateSeeder.seedBaseInTransaction(
                catalog,
                conn,
                srcState,
                true,
                capability
        );

        JdbcTypeCatalog txCatalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        SeedContext ctx = loadBaseContext(conn, txCatalog, expectedRoot.withArray("allocated_ids"));

        JsonNode rawInsts = state.get("instances");
        if (rawInsts != null) {
            if (!rawInsts.isArray()) {
                throw reject("state.instances 必须是数组");
            }
            seedInstancesThreePass(
                    conn,
                    txCatalog,
                    ctx,
                    rawInsts,
                    allowBlocked,
                    deferredBlockedStates,
                    deferredBlockedValues
            );
        }

        ArrayNode expectedInstances = NF.arrayNode();
        for (SeededInstance row : ctx.orderedInstances) {
            if (row.nodeKind == InstanceNodeKind.COMPOSITE) {
                expectedInstances.add(InstStateExporter.toInstanceJson(buildSeededSnapshot(ctx, row)));
            }
        }
        expectedRoot.set("instances", expectedInstances);
        return expectedRoot;
    }

    private static SeedContext loadBaseContext(
            Connection conn,
            JdbcTypeCatalog txCatalog,
            ArrayNode expectedAllocatedIds
    ) throws SQLException {
        long maxSeq = 0L;
        Set<String> existingRunIdents = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT seq, ident FROM run_ident ORDER BY seq ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long seq = rs.getLong(1);
                String ident = rs.getString(2);
                if (seq > maxSeq) {
                    maxSeq = seq;
                }
                existingRunIdents.add(ident);
            }
        }

        Map<String, SeededTypeInfo> compositeTypesByName = new HashMap<>();
        String verSql = """
                SELECT v.id, d.full_name, v.status, v.version_no
                FROM type_version v
                JOIN type_def d ON d.id = v.type_id
                WHERE v.category = 'COMPOSITE' AND v.status IN ('FINAL', 'BUILTIN')
                """;
        try (PreparedStatement ps = conn.prepareStatement(verSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long verId = rs.getLong(1);
                String fullName = rs.getString(2);
                String status = rs.getString(3);
                if ("FINAL".equals(status)) {
                    int verNo = rs.getInt(4);
                    FinalizedEntrySpec spec = txCatalog.readFinalizedEntrySpec(verId);
                    CatalogEntry.FinalizedEntry fin = spec.entry();
                    String typeKey = fullName + "@" + verNo;
                    compositeTypesByName.put(typeKey, new SeededTypeInfo(verId, typeKey, fin.definition(), fin));
                } else {
                    Optional<CatalogEntry.BuiltinEntry> bOpt = txCatalog.findBuiltin(new BuiltinTypeRef(fullName));
                    if (bOpt.isPresent() && bOpt.get() instanceof CatalogEntry.BuiltinComposite bc) {
                        compositeTypesByName.put(fullName, new SeededTypeInfo(verId, fullName, bc.definition(), null));
                    }
                }
            }
        }

        Map<String, SeededExec> execByIdent = new LinkedHashMap<>();
        String execSql = """
                SELECT e.id, e.ident, e.stage_ident, d.full_name, v.version_no
                FROM run_execution e
                JOIN type_version v ON v.id = e.entry_version_id
                JOIN type_def d ON d.id = v.type_id
                ORDER BY e.id ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(execSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long rowId = rs.getLong(1);
                String ident = rs.getString(2);
                String stage = rs.getString(3);
                String entryType = rs.getString(4) + "@" + rs.getInt(5);
                execByIdent.put(ident, new SeededExec(rowId, ident, stage, entryType, new HashMap<>()));
            }
        }

        String docSql = """
                SELECT d.id, e.ident, d.doc_no, d.char_count
                FROM run_material_doc d
                JOIN run_execution e ON e.id = d.execution_id
                ORDER BY d.id ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(docSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long docRowId = rs.getLong(1);
                String eid = rs.getString(2);
                int docNo = rs.getInt(3);
                int charCount = rs.getInt(4);
                SeededExec se = execByIdent.get(eid);
                if (se != null) {
                    se.docsByNo.put(docNo, new SeededMaterialDoc(docRowId, docNo, charCount));
                }
            }
        }

        return new SeedContext(
                maxSeq,
                existingRunIdents,
                expectedAllocatedIds,
                compositeTypesByName,
                execByIdent
        );
    }

    private static void seedInstancesThreePass(
            Connection conn,
            JdbcTypeCatalog txCatalog,
            SeedContext ctx,
            JsonNode rawInsts,
            boolean allowBlocked,
            List<DeferredBlockedFieldState> deferredBlockedStates,
            List<DeferredBlockedFieldValue> deferredBlockedValues
    ) throws SQLException {
        Timestamp now = Timestamp.from(Instant.now());
        Set<String> seenInstIdents = new HashSet<>();
        Set<String> activeRootByExec = new HashSet<>();
        Set<ChildSlotKey> activeChildSlots = new HashSet<>();
        List<PendingVoidedBy> pendingVoidedBy = new ArrayList<>();
        List<PendingFieldsTask> pendingFieldsTasks = new ArrayList<>();

        String insertIdentSql = "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (?, ?, ?)";
        String insertInstSql = """
                INSERT INTO run_instance (
                    ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                    node_kind, type_kind, type_version_id, dynamic_type_id,
                    status, voided, active_marker, void_reason, voided_by_instance_id,
                    completed_at, voided_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, NULL, ?, ?)
                """;
        String insertInstMatSql = """
                INSERT INTO run_instance_material (
                    instance_id, seq, material_doc_id, start_pos, end_pos, source_kind
                ) VALUES (?, ?, ?, ?, ?, ?)
                """;
        String insertFieldStateSql = """
                INSERT INTO run_field_state (
                    instance_id, field_seq, field_ident, status,
                    blocked_by_problem_id, missing_provided_by, missing_provide_when
                ) VALUES (?, ?, ?, ?, NULL, NULL, NULL)
                """;

        // ==================== Pass 1：插入全部 COMPOSITE 及紧随其后的 S4 LIST_ITEM_LEAF 节点 ====================
        try (PreparedStatement psIdent = conn.prepareStatement(insertIdentSql);
             PreparedStatement psInst = conn.prepareStatement(insertInstSql, Statement.RETURN_GENERATED_KEYS);
             PreparedStatement psInstMat = conn.prepareStatement(insertInstMatSql);
             PreparedStatement psFieldState = conn.prepareStatement(insertFieldStateSql, Statement.RETURN_GENERATED_KEYS)) {

            for (int idx = 0; idx < rawInsts.size(); idx++) {
                JsonNode ri = rawInsts.get(idx);
                String where = "state.instances[" + idx + "]";
                if (ri == null || !ri.isObject() || ri.isEmpty()) {
                    throw reject(where + " 必须是非空对象");
                }
                for (Map.Entry<String, JsonNode> prop : ri.properties()) {
                    if (prop.getValue() == null || prop.getValue().isNull()) {
                        throw reject(where + "." + prop.getKey() + " 不能为 null");
                    }
                }
                for (Iterator<String> it = ri.fieldNames(); it.hasNext(); ) {
                    String key = it.next();
                    if (!ALLOWED_INSTANCE_KEYS.contains(key)) {
                        throw reject(where + " 含未知键: " + key);
                    }
                }
                for (String reqKey : REQUIRED_INSTANCE_KEYS) {
                    if (!ri.has(reqKey)) {
                        throw reject(where + " 缺少必填键: " + reqKey);
                    }
                }

                String iid = requireText(ri, "instance_id", where + ".instance_id");
                registerStateIdent(psIdent, ctx, iid, seenInstIdents, where + ".instance_id");

                String eid = requireText(ri, "execution_id", where + ".execution_id");
                SeededExec exec = ctx.execByIdent.get(eid);
                if (exec == null) {
                    throw reject(where + ".execution_id 在 state.executions 中不存在: " + eid);
                }

                String ty = requireText(ri, "type", where + ".type");
                SeededTypeInfo typeInfo = validateAndLookupCompositeType(ctx, ty, where + ".type");

                InstanceStatus st = InstanceStatus.PROCESSING;
                if (ri.has("status")) {
                    String stLabel = requireText(ri, "status", where + ".status");
                    st = InstanceStatus.tryFromLabel(stLabel)
                            .orElseThrow(() -> reject(where + ".status 取值不合法: " + stLabel));
                }

                boolean voided = false;
                if (ri.has("voided")) {
                    JsonNode vNode = ri.get("voided");
                    if (!vNode.isBoolean()) {
                        throw reject(where + ".voided 必须是布尔值");
                    }
                    voided = vNode.booleanValue();
                }

                String voidReason = null;
                String voidedByIdent = null;
                if (voided) {
                    if (!ri.has("void_reason") || !ri.get("void_reason").isTextual()) {
                        throw reject(where + ".void_reason 作废时必须提供合法普通文本");
                    }
                    voidReason = ri.get("void_reason").textValue();
                    if (!InstRuntimeService.isPlainTextValid(voidReason, false)) {
                        throw reject(where + ".void_reason 作废时必须提供合法普通文本");
                    }
                    if (voidReason.length() > InstRuntimeService.MAX_VOID_REASON_LENGTH) {
                        throw reject(where + ".void_reason 超过 255 列宽上限");
                    }
                    if (ri.has("voided_by")) {
                        voidedByIdent = requireText(ri, "voided_by", where + ".voided_by");
                        if (!LexChars.isInstanceId(voidedByIdent)
                                || voidedByIdent.length() > InstRuntimeService.MAX_IDENT_LENGTH
                                || voidedByIdent.equals(iid)) {
                            throw reject(where + ".voided_by 不合法: " + voidedByIdent);
                        }
                    }
                } else if (ri.has("void_reason") || ri.has("voided_by")) {
                    throw reject(where + " 未作废实例不能填写 void_reason 或 voided_by");
                }

                SeededInstance parentInst = null;
                String parentField = null;
                Integer itemSeq = null;
                if (!ri.has("parent_instance_id")) {
                    if (ri.has("parent_field") || ri.has("item_seq")) {
                        throw reject(where + " 根实例不能写 parent_field 或 item_seq");
                    }
                    if (!ty.equals(exec.entryType)) {
                        throw reject(where + ".type 根实例类型必须等于 execution.entry_type (" + exec.entryType + ")");
                    }
                    if (!voided && !activeRootByExec.add(eid)) {
                        throw reject(where + " 同一执行 (" + eid + ") 不能有两个未作废根实例");
                    }
                } else {
                    String pid = requireText(ri, "parent_instance_id", where + ".parent_instance_id");
                    parentInst = ctx.findCompositeByIdent(pid);
                    if (parentInst == null || !parentInst.executionIdent.equals(eid)) {
                        throw reject(where + ".parent_instance_id 必须指向同执行中已声明的前置复合实例: " + pid);
                    }
                    if (parentInst.voided && !voided) {
                        throw reject(where + " 父实例已作废时子实例也必须为已作废");
                    }
                    if (!ri.has("parent_field")) {
                        throw reject(where + " 子实例必须提供 parent_field");
                    }
                    parentField = requireText(ri, "parent_field", where + ".parent_field");
                    if (!LexChars.isIdentifier(parentField)
                            || parentField.length() > InstRuntimeService.MAX_FIELD_IDENT_LENGTH) {
                        throw reject(where + ".parent_field 不合法: " + parentField);
                    }
                    FieldDef pfDef = findFieldDef(parentInst.typeInfo.typeDef, parentField);
                    if (pfDef == null) {
                        throw reject(where + ".parent_field 未在父类型 " + parentInst.typeInfo.typeName + " 中声明: " + parentField);
                    }
                    if (pfDef.refTarget() != null || !pfDef.type().format().equals(ty)) {
                        throw reject(where + ".type (" + ty + ") 与父字段 " + parentInst.typeInfo.typeName + "#" + parentField + " 声明不一致");
                    }
                    if (pfDef.quantity() == Quantity.LIST) {
                        if (!ri.has("item_seq")) {
                            throw reject(where + " 复合列表子实例必须提供 item_seq");
                        }
                        itemSeq = requirePositiveInt(ri.get("item_seq"), where + ".item_seq");
                    } else if (ri.has("item_seq")) {
                        throw reject(where + " 非列表子实例不能写 item_seq");
                    }
                    if (!voided && !activeChildSlots.add(new ChildSlotKey(pid, parentField, itemSeq))) {
                        throw reject(where + " 同一父字段/列表槽位存在重复的未作废子实例");
                    }
                }

                // materials 校验
                List<SeededMaterialRef> parsedMats = new ArrayList<>();
                List<InstanceMaterialEntry> matEntries = new ArrayList<>();
                if (ri.has("materials")) {
                    JsonNode rawMats = ri.get("materials");
                    if (!rawMats.isArray()) {
                        throw reject(where + ".materials 必须是数组");
                    }
                    for (int midx = 0; midx < rawMats.size(); midx++) {
                        JsonNode rm = rawMats.get(midx);
                        String mwhere = where + ".materials[" + midx + "]";
                        if (rm == null || !rm.isObject() || rm.size() != 2 || !rm.has("position") || !rm.has("source")) {
                            throw reject(mwhere + " 必须恰好包含 position 与 source");
                        }
                        String mpos = requireText(rm, "position", mwhere + ".position");
                        String msrcLabel = requireText(rm, "source", mwhere + ".source");
                        MaterialPosition mp = parseMaterialPosOrReject(mpos, mwhere + ".position");
                        InstanceMaterialSource msrc = InstanceMaterialSource.tryFromLabel(msrcLabel)
                                .orElseThrow(() -> reject(mwhere + ".source 来源不合法: " + msrcLabel));
                        SeededMaterialDoc docMeta = validateMaterialInExecOrReject(exec, mp, mwhere + ".position");
                        parsedMats.add(new SeededMaterialRef(docMeta.rowId, mp.start(), mp.end(), msrc));
                        matEntries.add(new InstanceMaterialEntry(mp.format(), msrc));
                    }
                }

                // 插入 COMPOSITE run_instance 行
                long compRowId = executeInsertInstanceRow(
                        psInst,
                        iid,
                        exec.rowId,
                        parentInst == null ? null : parentInst.rowId,
                        parentField,
                        itemSeq,
                        InstanceNodeKind.COMPOSITE,
                        InstanceTypeKind.STATIC_OR_BUILTIN,
                        typeInfo.versionRowId,
                        st,
                        voided,
                        voidReason,
                        now
                );

                // 插入 run_instance_material 行
                for (int mSeq = 0; mSeq < parsedMats.size(); mSeq++) {
                    SeededMaterialRef mr = parsedMats.get(mSeq);
                    psInstMat.setLong(1, compRowId);
                    psInstMat.setInt(2, mSeq + 1);
                    psInstMat.setLong(3, mr.docRowId);
                    if (mr.start != null) {
                        psInstMat.setInt(4, mr.start);
                        psInstMat.setInt(5, mr.end);
                    } else {
                        psInstMat.setNull(4, Types.INTEGER);
                        psInstMat.setNull(5, Types.INTEGER);
                    }
                    psInstMat.setString(6, mr.source.code());
                    psInstMat.executeUpdate();
                }

                SeededInstance compRow = new SeededInstance(
                        compRowId,
                        iid,
                        eid,
                        exec,
                        parentInst,
                        parentField,
                        itemSeq,
                        InstanceNodeKind.COMPOSITE,
                        typeInfo,
                        st,
                        voided,
                        voidReason,
                        voidedByIdent,
                        matEntries
                );

                // 按 S4 字段顺序初始化全部 run_field_state（PENDING）
                List<FieldDef> declaredFields = typeInfo.typeDef.fields();
                Map<String, Integer> declaredIndexByIdent = new LinkedHashMap<>(declaredFields.size());
                for (int fIdx = 0; fIdx < declaredFields.size(); fIdx++) {
                    FieldDef fDef = declaredFields.get(fIdx);
                    String fid = fDef.identifier().value();
                    declaredIndexByIdent.put(fid, fIdx);

                    psFieldState.setLong(1, compRowId);
                    psFieldState.setInt(2, fIdx + 1);
                    psFieldState.setString(3, fid);
                    psFieldState.setString(4, FieldStatus.PENDING.code());
                    psFieldState.executeUpdate();
                    long fsRowId;
                    try (ResultSet keys = psFieldState.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("插入预置 run_field_state 未返回主键");
                        }
                        fsRowId = keys.getLong(1);
                    }
                    SeededField sf = new SeededField(fsRowId, fIdx, fDef);
                    compRow.orderedFields.add(sf);
                    compRow.fieldsByIdent.put(fid, sf);
                }

                ctx.orderedInstances.add(compRow);
                ctx.instancesByIdent.put(iid, compRow);

                // 预解析 fields 并按 S4 字段顺序紧接插入该实例下值/引用列表的 LIST_ITEM_LEAF 行
                Map<String, RawFieldSpec> rawFieldsByIdent = new LinkedHashMap<>();
                if (ri.has("fields")) {
                    JsonNode rawFields = ri.get("fields");
                    if (!rawFields.isArray()) {
                        throw reject(where + ".fields 必须是数组");
                    }
                    for (int fidx = 0; fidx < rawFields.size(); fidx++) {
                        JsonNode rf = rawFields.get(fidx);
                        String fwhere = where + ".fields[" + fidx + "]";
                        if (rf == null || !rf.isObject() || rf.isEmpty()) {
                            throw reject(fwhere + " 必须是非空对象");
                        }
                        for (Map.Entry<String, JsonNode> prop : rf.properties()) {
                            if (prop.getValue() == null || prop.getValue().isNull()) {
                                throw reject(fwhere + "." + prop.getKey() + " 不能为 null");
                            }
                        }
                        for (Iterator<String> it = rf.fieldNames(); it.hasNext(); ) {
                            String key = it.next();
                            if (!ALLOWED_FIELD_KEYS.contains(key)) {
                                throw reject(fwhere + " 含未知键: " + key);
                            }
                        }
                        if (!rf.has("field") || !rf.has("status")) {
                            throw reject(fwhere + " 缺少必填键 field 或 status");
                        }
                        String fid = requireText(rf, "field", fwhere + ".field");
                        Integer declIdx = declaredIndexByIdent.get(fid);
                        if (declIdx == null) {
                            throw reject(fwhere + ".field 未在类型 " + ty + " 中声明: " + fid);
                        }
                        if (rawFieldsByIdent.containsKey(fid)) {
                            throw reject(fwhere + ".field 重复出现: " + fid);
                        }
                        FieldDef fDef = declaredFields.get(declIdx);
                        if (rf.has("quantity")) {
                            String qLabel = requireText(rf, "quantity", fwhere + ".quantity");
                            if (!fDef.quantity().label().equals(qLabel)) {
                                throw reject(fwhere + ".quantity 与类型声明不一致");
                            }
                        }
                        rawFieldsByIdent.put(fid, new RawFieldSpec(fwhere, rf));
                    }
                }

                List<Long> inheritedVoidedByRowIds = new ArrayList<>();
                inheritedVoidedByRowIds.add(compRowId);

                for (FieldDef fDef : declaredFields) {
                    String fid = fDef.identifier().value();
                    RawFieldSpec spec = rawFieldsByIdent.get(fid);
                    if (spec == null || fDef.quantity() != Quantity.LIST || !spec.node.has("items")) {
                        continue;
                    }
                    JsonNode itemsRaw = spec.node.get("items");
                    if (!itemsRaw.isArray()) {
                        throw reject(spec.where + ".items 必须是数组");
                    }
                    boolean isCompList = fDef.refTarget() == null
                            && !(fDef.type() instanceof DynamicFieldTypeRef)
                            && !InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(fDef.type().format());

                    for (int k = 0; k < itemsRaw.size(); k++) {
                        int kSeq = k + 1;
                        String iwhere = spec.where + ".items[" + k + "]";
                        JsonNode it = itemsRaw.get(k);
                        if (it == null || !it.isObject() || !it.has("item_id") || !it.has("value_kind")) {
                            throw reject(iwhere + " 必须是包含 item_id 与 value_kind 的对象");
                        }
                        String itemId = requireText(it, "item_id", iwhere + ".item_id");
                        if (it.has("item_seq")) {
                            int givenSeq = requirePositiveInt(it.get("item_seq"), iwhere + ".item_seq");
                            if (givenSeq != kSeq) {
                                throw reject(iwhere + ".item_seq 必须等于 " + kSeq);
                            }
                        }
                        String vkText = requireText(it, "value_kind", iwhere + ".value_kind");
                        if ("下层实例".equals(vkText)) {
                            if (!isCompList) {
                                throw reject(iwhere + ".value_kind 非复合列表不能写 '下层实例'");
                            }
                            if (!it.has("child_instance_id")
                                    || !it.get("child_instance_id").isTextual()
                                    || !itemId.equals(it.get("child_instance_id").textValue())) {
                                throw reject(iwhere + ".item_id 必须等于 child_instance_id");
                            }
                        } else if ("字面量".equals(vkText) || "引用".equals(vkText)) {
                            if (isCompList) {
                                throw reject(iwhere + ".value_kind 复合列表必须写 '下层实例'");
                            }
                            registerStateIdent(psIdent, ctx, itemId, seenInstIdents, iwhere + ".item_id");
                            long leafRowId = executeInsertInstanceRow(
                                    psInst,
                                    itemId,
                                    exec.rowId,
                                    compRowId,
                                    fid,
                                    kSeq,
                                    InstanceNodeKind.LIST_ITEM_LEAF,
                                    null,
                                    null,
                                    InstanceStatus.PROCESSING,
                                    voided,
                                    voidReason,
                                    now
                            );
                            SeededInstance leafRow = new SeededInstance(
                                    leafRowId,
                                    itemId,
                                    eid,
                                    exec,
                                    compRow,
                                    fid,
                                    kSeq,
                                    InstanceNodeKind.LIST_ITEM_LEAF,
                                    null,
                                    InstanceStatus.PROCESSING,
                                    voided,
                                    voidReason,
                                    voidedByIdent,
                                    List.of()
                            );
                            ctx.orderedInstances.add(leafRow);
                            ctx.instancesByIdent.put(itemId, leafRow);
                            inheritedVoidedByRowIds.add(leafRowId);
                        } else {
                            throw reject(iwhere + ".value_kind 列表项取值不合法: " + vkText);
                        }
                    }
                }

                if (voided && voidedByIdent != null) {
                    pendingVoidedBy.add(new PendingVoidedBy(
                            where,
                            compRow,
                            inheritedVoidedByRowIds,
                            eid,
                            voidedByIdent
                    ));
                }
                pendingFieldsTasks.add(new PendingFieldsTask(compRow, rawFieldsByIdent));
            }
        }

        // 回填核对 voided_by_instance_id（必须指向同执行 COMPOSITE 实例，且不在被作废子树内部）
        if (!pendingVoidedBy.isEmpty()) {
            try (PreparedStatement psUpdateVby = conn.prepareStatement(
                    "UPDATE run_instance SET voided_by_instance_id = ? WHERE id = ?")) {
                for (PendingVoidedBy pv : pendingVoidedBy) {
                    SeededInstance vbyRow = ctx.findCompositeByIdent(pv.voidedByIdent);
                    if (vbyRow == null || !vbyRow.executionIdent.equals(pv.executionIdent)) {
                        throw reject(pv.where + ".voided_by 必须指向同一执行中的复合实例: " + pv.voidedByIdent);
                    }
                    if (computeSubtreeIdents(ctx, pv.compRow.ident).contains(pv.voidedByIdent)) {
                        throw reject(pv.where + ".voided_by 不能指向被作废子树内部: " + pv.voidedByIdent);
                    }
                    for (Long targetRowId : pv.targetRowIds) {
                        psUpdateVby.setLong(1, vbyRow.rowId);
                        psUpdateVby.setLong(2, targetRowId);
                        psUpdateVby.executeUpdate();
                    }
                }
            }
        }

        // ==================== Pass 2a：写入字段状态、提取结果与出处，收集跨实例延迟核对项 ====================
        Set<String> seenBoundChildren = new HashSet<>();
        List<Runnable> deferredCrossChecks = new ArrayList<>();

        String updateFieldStateSql = """
                UPDATE run_field_state
                SET status = ?,
                    blocked_by_problem_id = NULL,
                    missing_provided_by = ?,
                    missing_provide_when = ?
                WHERE id = ?
                """;
        String insertFieldValSql = """
                INSERT INTO run_field_value (
                    field_state_id, item_seq, list_item_instance_id, value_kind,
                    literal_value, child_instance_id, ref_instance_id,
                    source_kind, item_status, blocked_by_problem_id,
                    missing_provided_by, missing_provide_when
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                """;
        String insertValSrcSql = """
                INSERT INTO run_value_source (
                    field_value_id, seq, entry_kind,
                    material_doc_id, start_pos, end_pos,
                    basis_instance_id, basis_field_ident
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement psUpdFs = conn.prepareStatement(updateFieldStateSql);
             PreparedStatement psInsFv = conn.prepareStatement(insertFieldValSql, Statement.RETURN_GENERATED_KEYS);
             PreparedStatement psInsVs = conn.prepareStatement(insertValSrcSql)) {

            for (PendingFieldsTask task : pendingFieldsTasks) {
                SeededInstance compRow = task.compRow;
                for (SeededField sf : compRow.orderedFields) {
                    String fid = sf.fieldDef.identifier().value();
                    RawFieldSpec spec = task.rawFieldsByIdent.get(fid);
                    if (spec == null) {
                        continue;
                    }
                    populateStateField(
                            psUpdFs,
                            psInsFv,
                            psInsVs,
                            ctx,
                            txCatalog,
                            compRow,
                            sf,
                            spec.where,
                            spec.node,
                            allowBlocked,
                            deferredBlockedStates,
                            deferredBlockedValues,
                            seenBoundChildren,
                            deferredCrossChecks
                    );
                }
            }
        }

        // ==================== Pass 2b：跨实例引用链与动态值字面量核对 ====================
        for (Runnable check : deferredCrossChecks) {
            check.run();
        }
    }

    private static void populateStateField(
            PreparedStatement psUpdFs,
            PreparedStatement psInsFv,
            PreparedStatement psInsVs,
            SeedContext ctx,
            JdbcTypeCatalog txCatalog,
            SeededInstance compRow,
            SeededField sf,
            String fwhere,
            JsonNode rf,
            boolean allowBlocked,
            List<DeferredBlockedFieldState> deferredBlockedStates,
            List<DeferredBlockedFieldValue> deferredBlockedValues,
            Set<String> seenBoundChildren,
            List<Runnable> deferredCrossChecks
    ) throws SQLException {
        FieldDef fDef = sf.fieldDef;
        Quantity fq = fDef.quantity();
        ValidatedStatusMeta fMeta = validateStateStatusMeta(fwhere, rf, true, allowBlocked);

        if (rf.has("result") && rf.has("items")) {
            throw reject(fwhere + " 不能同时包含 result 与 items");
        }
        if (fq == Quantity.LIST && rf.has("result")) {
            throw reject(fwhere + " 列表字段不能包含 result");
        }
        if (fq != Quantity.LIST && rf.has("items")) {
            throw reject(fwhere + " 非列表字段不能包含 items");
        }
        if (fMeta.status == FieldStatus.PENDING
                && (rf.has("result") || (rf.has("items") && rf.get("items").isArray() && !rf.get("items").isEmpty()))) {
            throw reject(fwhere + " 待处理字段不能包含已落地提取结果");
        }
        if (fq == Quantity.REQUIRED && !rf.has("result") && fMeta.status == FieldStatus.CONFIRMED) {
            throw reject(fwhere + " 必填字段无 result 时不能为 '已确认'");
        }

        sf.status = fMeta.status;
        sf.blockedByProblem = fMeta.blockedByProblem;
        sf.providedBy = fMeta.providedBy;
        sf.provideWhen = fMeta.provideWhen;

        if (fMeta.status == FieldStatus.BLOCKED) {
            // 先保持合法过渡态 PENDING + NULL，待阶段 B 插入 run_problem 后由阶段 C 联合校验并原子回填
            deferredBlockedStates.add(new DeferredBlockedFieldState(
                    sf.fieldStateRowId,
                    compRow.executionIdent,
                    fMeta.blockedByProblem,
                    fwhere
            ));
        } else {
            psUpdFs.setString(1, fMeta.status.code());
            if (fMeta.providedBy != null) {
                psUpdFs.setString(2, fMeta.providedBy);
                psUpdFs.setString(3, fMeta.provideWhen);
            } else {
                psUpdFs.setNull(2, Types.VARCHAR);
                psUpdFs.setNull(3, Types.VARCHAR);
            }
            psUpdFs.setLong(4, sf.fieldStateRowId);
            psUpdFs.executeUpdate();
        }

        if (fq != Quantity.LIST) {
            if (!rf.has("result")) {
                return;
            }
            SeededValue er = parseAndPersistStateExtraction(
                    psInsFv,
                    psInsVs,
                    ctx,
                    txCatalog,
                    fwhere + ".result",
                    compRow,
                    sf,
                    rf.get("result"),
                    false,
                    1,
                    allowBlocked,
                    deferredBlockedValues,
                    seenBoundChildren,
                    deferredCrossChecks
            );
            if (fMeta.status != er.status
                    || !Objects.equals(fMeta.blockedByProblem, er.blockedByProblem)
                    || !Objects.equals(fMeta.providedBy, er.providedBy)
                    || !Objects.equals(fMeta.provideWhen, er.provideWhen)) {
                throw reject(fwhere + " 字段级状态元数据与 result.status 不一致");
            }
            sf.values.add(er);
            return;
        }

        JsonNode rawItems = rf.get("items");
        if (rawItems == null || rawItems.isEmpty()) {
            return;
        }

        List<SeededValue> parsedItems = new ArrayList<>(rawItems.size());
        for (int k = 0; k < rawItems.size(); k++) {
            SeededValue er = parseAndPersistStateExtraction(
                    psInsFv,
                    psInsVs,
                    ctx,
                    txCatalog,
                    fwhere + ".items[" + k + "]",
                    compRow,
                    sf,
                    rawItems.get(k),
                    true,
                    k + 1,
                    allowBlocked,
                    deferredBlockedValues,
                    seenBoundChildren,
                    deferredCrossChecks
            );
            parsedItems.add(er);
        }

        SeededValue aggItem = null;
        for (SeededValue item : parsedItems) {
            if (aggItem == null || item.status.aggregationRank() > aggItem.status.aggregationRank()) {
                aggItem = item;
            }
        }
        if (fMeta.status != aggItem.status) {
            throw reject(fwhere + ".status (" + fMeta.status.label() + ") 与 items 聚合状态 (" + aggItem.status.label() + ") 不一致");
        }
        if (aggItem.status == FieldStatus.BLOCKED
                && !Objects.equals(fMeta.blockedByProblem, aggItem.blockedByProblem)) {
            throw reject(fwhere + ".blocked_by_problem 与首个受阻项不一致");
        }
        if (aggItem.status == FieldStatus.MISSING_TEMP
                && (!Objects.equals(fMeta.providedBy, aggItem.providedBy)
                        || !Objects.equals(fMeta.provideWhen, aggItem.provideWhen))) {
            throw reject(fwhere + " 暂缺提供人与时间须与首个暂缺项一致");
        }
        sf.values.addAll(parsedItems);
    }

    private static SeededValue parseAndPersistStateExtraction(
            PreparedStatement psInsFv,
            PreparedStatement psInsVs,
            SeedContext ctx,
            JdbcTypeCatalog txCatalog,
            String ewhere,
            SeededInstance compRow,
            SeededField sf,
            JsonNode rawEr,
            boolean isList,
            int itemSeq,
            boolean allowBlocked,
            List<DeferredBlockedFieldValue> deferredBlockedValues,
            Set<String> seenBoundChildren,
            List<Runnable> deferredCrossChecks
    ) throws SQLException {
        if (rawEr == null || !rawEr.isObject() || rawEr.isEmpty()) {
            throw reject(ewhere + " 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> prop : rawEr.properties()) {
            JsonNode v = prop.getValue();
            if (v == null || v.isNull() || (v.isObject() && v.isEmpty()) || (v.isArray() && v.isEmpty())) {
                throw reject(ewhere + "." + prop.getKey() + " 不能为 null 或空容器");
            }
        }
        Set<String> allowedKeys = isList ? LIST_ALLOWED_ER_KEYS : BASE_ALLOWED_ER_KEYS;
        for (Iterator<String> it = rawEr.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!allowedKeys.contains(key)) {
                throw reject(ewhere + " 含未知键: " + key);
            }
        }
        if (!rawEr.has("value_kind") || !rawEr.has("source") || !rawEr.has("status")
                || (isList && !rawEr.has("item_id"))) {
            throw reject(ewhere + " 缺少必填键");
        }

        String vkLabel = requireText(rawEr, "value_kind", ewhere + ".value_kind");
        ValueKind vk = ValueKind.tryFromLabel(vkLabel)
                .orElseThrow(() -> reject(ewhere + ".value_kind 不合法: " + vkLabel));

        if (vk == ValueKind.LITERAL) {
            if (!rawEr.has("value")
                    || rawEr.has("child_instance_id")
                    || rawEr.has("ref_target_id")
                    || rawEr.has("ref_position")) {
                throw reject(ewhere + " 字面量载荷键不匹配");
            }
        } else if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
            if (!rawEr.has("child_instance_id")
                    || rawEr.has("value")
                    || rawEr.has("ref_target_id")
                    || rawEr.has("ref_position")) {
                throw reject(ewhere + " 子实例载荷键不匹配");
            }
        } else {
            if (!rawEr.has("ref_target_id") || rawEr.has("value") || rawEr.has("child_instance_id")) {
                throw reject(ewhere + " 引用载荷键不匹配");
            }
        }

        ValidatedStatusMeta iMeta = validateStateStatusMeta(ewhere, rawEr, false, allowBlocked);

        // source 校验
        JsonNode srcRaw = rawEr.get("source");
        if (srcRaw == null || !srcRaw.isObject() || srcRaw.isEmpty()) {
            throw reject(ewhere + ".source 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> prop : srcRaw.properties()) {
            String skName = prop.getKey();
            JsonNode sv = prop.getValue();
            if (sv == null
                    || sv.isNull()
                    || (sv.isObject() && sv.isEmpty())
                    || (!"basis_positions".equals(skName) && sv.isArray() && sv.isEmpty())) {
                throw reject(ewhere + ".source." + skName + " 不能为 null 或非法空容器");
            }
        }
        for (Iterator<String> it = srcRaw.fieldNames(); it.hasNext(); ) {
            String sk = it.next();
            if (!ALLOWED_SOURCE_KEYS.contains(sk)) {
                throw reject(ewhere + ".source 含未知键: " + sk);
            }
        }
        if (!srcRaw.has("kind") || !srcRaw.has("materials")) {
            throw reject(ewhere + ".source 缺少 kind 或 materials");
        }
        String skindLabel = requireText(srcRaw, "kind", ewhere + ".source.kind");
        ValueSourceKind skind = ValueSourceKind.tryFromLabel(skindLabel)
                .orElseThrow(() -> reject(ewhere + ".source.kind 不合法: " + skindLabel));
        if (skind != ValueSourceKind.INFERENCE && srcRaw.has("basis_positions")) {
            throw reject(ewhere + ".source.basis_positions 仅在 kind=='推断' 时允许");
        }

        FieldDef fDef = sf.fieldDef;
        String hostType = compRow.typeInfo.typeName;
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(hostType)) {
            if (skind != ValueSourceKind.DEFINITION) {
                throw reject(ewhere + ".source.kind R6 内置定义/部件实例字段出处必须为 '定义'");
            }
        } else {
            boolean isDefField = fDef.type() != null && InstRuntimeService.DEF_TYPES.contains(fDef.type().format());
            if (isDefField && skind != ValueSourceKind.DEFINITION) {
                throw reject(ewhere + ".source.kind 定义字段出处必须为 '定义'");
            }
            if (!isDefField && skind == ValueSourceKind.DEFINITION) {
                throw reject(ewhere + ".source.kind 普通业务字段出处不能为 '定义'");
            }
        }

        List<SeededBasisRef> basisRefs = new ArrayList<>();
        if (skind == ValueSourceKind.INFERENCE && srcRaw.has("basis_positions")) {
            JsonNode bpsRaw = srcRaw.get("basis_positions");
            if (!bpsRaw.isArray()) {
                throw reject(ewhere + ".source.basis_positions 必须是数组");
            }
            for (int bi = 0; bi < bpsRaw.size(); bi++) {
                JsonNode bpNode = bpsRaw.get(bi);
                if (!bpNode.isTextual()) {
                    throw reject(ewhere + ".source.basis_positions[" + bi + "] 位置词法不合法");
                }
                String bpText = bpNode.textValue();
                SeededBasisRef resolved = resolveBasisPositionInExec(ctx, compRow.exec, bpText);
                if (resolved == null) {
                    throw reject(ewhere + ".source.basis_positions[" + bi + "] 词法不合法或在本执行中不存在: " + bpText);
                }
                if (resolved.fieldIdent != null && resolved.fieldIdent.length() > InstRuntimeService.MAX_FIELD_IDENT_LENGTH) {
                    throw reject(ewhere + ".source.basis_positions[" + bi + "] 字段名超过 64 列宽上限");
                }
                basisRefs.add(resolved);
            }
        }

        JsonNode matsRaw = srcRaw.get("materials");
        if (!matsRaw.isArray() || matsRaw.isEmpty()) {
            throw reject(ewhere + ".source.materials 必须是非空数组");
        }
        List<SeededMaterialDocSlice> matDocs = new ArrayList<>(matsRaw.size());
        List<String> matPosStrings = new ArrayList<>(matsRaw.size());
        for (int mi = 0; mi < matsRaw.size(); mi++) {
            JsonNode mpNode = matsRaw.get(mi);
            if (!mpNode.isTextual()) {
                throw reject(ewhere + ".source.materials[" + mi + "] 词法不合法");
            }
            MaterialPosition mp = parseMaterialPosOrReject(mpNode.textValue(), ewhere + ".source.materials[" + mi + "]");
            SeededMaterialDoc docMeta = validateMaterialInExecOrReject(
                    compRow.exec,
                    mp,
                    ewhere + ".source.materials[" + mi + "]"
            );
            matDocs.add(new SeededMaterialDocSlice(docMeta.rowId, mp.start(), mp.end()));
            matPosStrings.add(mp.format());
        }

        SeededInstance listItemRow = null;
        if (isList) {
            String itemId = requireText(rawEr, "item_id", ewhere + ".item_id");
            listItemRow = ctx.instancesByIdent.get(itemId);
            if (listItemRow == null) {
                throw reject(ewhere + ".item_id 对应的列表项节点不存在: " + itemId);
            }
            if (rawEr.has("item_position")) {
                String givenIpos = requireText(rawEr, "item_position", ewhere + ".item_position");
                String expectedIpos = deriveSeededPosition(listItemRow);
                if (!expectedIpos.equals(givenIpos)) {
                    throw reject(ewhere + ".item_position (" + givenIpos + ") 与外键推导位置 (" + expectedIpos + ") 不一致");
                }
            }
        }

        String literalVal = null;
        SeededInstance childRow = null;
        SeededInstance refRow = null;

        if (fDef.refTarget() != null) {
            if (vk != ValueKind.REF) {
                throw reject(ewhere + ".value_kind 引用字段必须为 '引用'");
            }
            String rid = requireText(rawEr, "ref_target_id", ewhere + ".ref_target_id");
            if (!LexChars.isInstanceId(rid) || rid.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                throw reject(ewhere + ".ref_target_id 词法不合法或超长: " + rid);
            }
            if (isList && rid.equals(listItemRow.ident)) {
                throw reject(ewhere + ".ref_target_id 不能指向该列表项自身: " + rid);
            }
            refRow = ctx.instancesByIdent.get(rid);
            if (refRow == null) {
                throw reject(ewhere + ".ref_target_id 在 state.instances 中不存在: " + rid);
            }
            String rawRefPos = rawEr.has("ref_position")
                    ? requireText(rawEr, "ref_position", ewhere + ".ref_position")
                    : null;
            SeededInstance finalRefRow = refRow;
            deferredCrossChecks.add(() -> {
                if (!validateSeededReferenceTarget(ctx, txCatalog, compRow, fDef, finalRefRow.ident)) {
                    throw reject(ewhere + ".ref_target_id 引用目标无效或违反 G2: " + finalRefRow.ident);
                }
                if (!compRow.voided) {
                    String crRoot = rootAncestorIdent(compRow);
                    if (!refChainWithinRoot(ctx, finalRefRow, crRoot)) {
                        throw reject(ewhere + ".ref_target_id 活跃实例不能持有跨旧作废根树的引用: " + finalRefRow.ident);
                    }
                }
                if (rawRefPos != null) {
                    String expectedRpos = deriveSeededPosition(finalRefRow);
                    if (!expectedRpos.equals(rawRefPos)) {
                        throw reject(ewhere + ".ref_position (" + rawRefPos + ") 与外键推导位置 (" + expectedRpos + ") 不一致");
                    }
                }
            });
        } else {
            TypeRef fTypeRef = fDef.type();
            String ft = fTypeRef.format();
            if (InstRuntimeService.DEF_TYPES.contains(ft)) {
                if (vk != ValueKind.DEF_DATA) {
                    throw reject(ewhere + ".value_kind 定义字段必须为 '定义数据'");
                }
                String cid = requireText(rawEr, "child_instance_id", ewhere + ".child_instance_id");
                childRow = ctx.findCompositeByIdent(cid);
                if (childRow == null
                        || !childRow.executionIdent.equals(compRow.executionIdent)
                        || childRow.parent != compRow
                        || !fDef.identifier().value().equals(childRow.parentField)
                        || childRow.itemSeq != null
                        || !ft.equals(childRow.typeInfo.typeName)
                        || !seenBoundChildren.add(cid)) {
                    throw reject(ewhere + ".child_instance_id 归属或状态不合法: " + cid);
                }
            } else if (!(fTypeRef instanceof DynamicFieldTypeRef)
                    && !InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(ft)) {
                if (vk != ValueKind.COMPOSITE) {
                    throw reject(ewhere + ".value_kind 复合字段必须为 '下层实例'");
                }
                String cid = requireText(rawEr, "child_instance_id", ewhere + ".child_instance_id");
                childRow = ctx.findCompositeByIdent(cid);
                Integer expectedSeq = isList ? itemSeq : null;
                if (childRow == null
                        || !childRow.executionIdent.equals(compRow.executionIdent)
                        || childRow.parent != compRow
                        || !fDef.identifier().value().equals(childRow.parentField)
                        || !Objects.equals(childRow.itemSeq, expectedSeq)
                        || !ft.equals(childRow.typeInfo.typeName)
                        || !seenBoundChildren.add(cid)) {
                    throw reject(ewhere + ".child_instance_id 归属或状态不合法: " + cid);
                }
            } else {
                if (vk != ValueKind.LITERAL) {
                    throw reject(ewhere + ".value_kind 值字段必须为 '字面量'");
                }
                literalVal = requireText(rawEr, "value", ewhere + ".value");
                if (literalVal.length() > InstRuntimeService.MAX_LITERAL_VALUE_LENGTH) {
                    throw reject(ewhere + ".value 超过 4000 列宽上限");
                }
                if (InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(ft)) {
                    boolean allowQuotes = InstRuntimeService.isLanguageRawTextField(
                            hostType,
                            fDef.identifier().value()
                    );
                    if (!InstRuntimeService.isBuiltinLiteralValueValid(ft, literalVal, allowQuotes)) {
                        throw reject(ewhere + ".value 不符合 " + ft + " 规范写法: " + literalVal);
                    }
                } else if ("def/core/value_type_def".equals(hostType) && "{base}".equals(ft)) {
                    String baseVal = extractSeededSingleLiteral(compRow, "base");
                    if (baseVal == null || !InstRuntimeService.SIX_VALUE_BUILTINS.contains(baseVal)) {
                        throw reject(ewhere + ".value 写入 {base} 字段前 base 尚未设为 6 种内置值类型");
                    }
                    if (!InstRuntimeService.isBuiltinLiteralValueValid(baseVal, literalVal, false)) {
                        throw reject(ewhere + ".value 不符合 base (" + baseVal + ") 规范写法: " + literalVal);
                    }
                } else {
                    DynamicFieldTypeRef dynRef = (DynamicFieldTypeRef) fTypeRef;
                    String finalLit = literalVal;
                    int fieldIdx = sf.fieldIndex;
                    deferredCrossChecks.add(() -> {
                        String dynBase = resolveSeededDynamicValueBase(
                                ctx,
                                txCatalog,
                                compRow,
                                fieldIdx,
                                dynRef.path()
                        );
                        if (dynBase == null
                                || !InstRuntimeService.isBuiltinLiteralValueValid(dynBase, finalLit, false)) {
                            throw reject(ewhere + ".value 动态类型前序定义未就绪或字面量不合规范: " + finalLit);
                        }
                    });
                }
            }
        }

        // 持久化 run_field_value 与 run_value_source
        psInsFv.setLong(1, sf.fieldStateRowId);
        psInsFv.setInt(2, itemSeq);
        if (isList) {
            psInsFv.setLong(3, listItemRow.rowId);
        } else {
            psInsFv.setNull(3, Types.BIGINT);
        }
        psInsFv.setString(4, vk.code());
        if (literalVal != null) {
            psInsFv.setString(5, literalVal);
        } else {
            psInsFv.setNull(5, Types.VARCHAR);
        }
        if (childRow != null) {
            psInsFv.setLong(6, childRow.rowId);
        } else {
            psInsFv.setNull(6, Types.BIGINT);
        }
        if (refRow != null) {
            psInsFv.setLong(7, refRow.rowId);
        } else {
            psInsFv.setNull(7, Types.BIGINT);
        }
        psInsFv.setString(8, skind.code());
        if (iMeta.status == FieldStatus.BLOCKED) {
            // 先以合法过渡态 PENDING + NULL 插入 run_field_value，待阶段 C 联合校验后回填
            psInsFv.setString(9, FieldStatus.PENDING.code());
            psInsFv.setNull(10, Types.VARCHAR);
            psInsFv.setNull(11, Types.VARCHAR);
        } else {
            psInsFv.setString(9, iMeta.status.code());
            if (iMeta.providedBy != null) {
                psInsFv.setString(10, iMeta.providedBy);
                psInsFv.setString(11, iMeta.provideWhen);
            } else {
                psInsFv.setNull(10, Types.VARCHAR);
                psInsFv.setNull(11, Types.VARCHAR);
            }
        }
        psInsFv.executeUpdate();

        long fvRowId;
        try (ResultSet keys = psInsFv.getGeneratedKeys()) {
            if (!keys.next()) {
                throw new IllegalStateException("插入预置 run_field_value 未返回主键");
            }
            fvRowId = keys.getLong(1);
        }
        if (iMeta.status == FieldStatus.BLOCKED) {
            deferredBlockedValues.add(new DeferredBlockedFieldValue(
                    fvRowId,
                    compRow.executionIdent,
                    iMeta.blockedByProblem,
                    ewhere
            ));
        }

        int srcSeq = 0;
        for (SeededBasisRef bRef : basisRefs) {
            srcSeq++;
            psInsVs.setLong(1, fvRowId);
            psInsVs.setInt(2, srcSeq);
            psInsVs.setString(3, "BASIS_POSITION");
            psInsVs.setNull(4, Types.BIGINT);
            psInsVs.setNull(5, Types.INTEGER);
            psInsVs.setNull(6, Types.INTEGER);
            psInsVs.setLong(7, bRef.targetRow.rowId);
            if (bRef.fieldIdent != null) {
                psInsVs.setString(8, bRef.fieldIdent);
            } else {
                psInsVs.setNull(8, Types.VARCHAR);
            }
            psInsVs.executeUpdate();
        }
        for (SeededMaterialDocSlice ms : matDocs) {
            srcSeq++;
            psInsVs.setLong(1, fvRowId);
            psInsVs.setInt(2, srcSeq);
            psInsVs.setString(3, "MATERIAL");
            psInsVs.setLong(4, ms.docRowId);
            if (ms.start != null) {
                psInsVs.setInt(5, ms.start);
                psInsVs.setInt(6, ms.end);
            } else {
                psInsVs.setNull(5, Types.INTEGER);
                psInsVs.setNull(6, Types.INTEGER);
            }
            psInsVs.setNull(7, Types.BIGINT);
            psInsVs.setNull(8, Types.VARCHAR);
            psInsVs.executeUpdate();
        }

        return new SeededValue(
                isList ? itemSeq : null,
                listItemRow,
                vk,
                literalVal,
                childRow,
                refRow,
                skind,
                basisRefs,
                matPosStrings,
                iMeta.status,
                iMeta.blockedByProblem,
                iMeta.providedBy,
                iMeta.provideWhen
        );
    }

    // =========================================================================
    // 跨实例引用与动态值类型辅助核对（Pass 2b）
    // =========================================================================

    private static String deriveSeededPosition(SeededInstance row) {
        List<String> segs = new ArrayList<>();
        SeededInstance cur = row;
        Set<String> seen = new HashSet<>();
        while (cur.parent != null) {
            if (!seen.add(cur.ident)) {
                throw reject("预置实例父链存在环: " + cur.ident);
            }
            segs.add(cur.parentField + "[" + cur.ident + "]");
            cur = cur.parent;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("inst/").append(cur.exec.stage).append('[').append(cur.ident).append(']');
        for (int i = segs.size() - 1; i >= 0; i--) {
            sb.append('/').append(segs.get(i));
        }
        return sb.toString();
    }

    private static Set<String> computeSubtreeIdents(SeedContext ctx, String rootIdent) {
        Map<String, List<String>> childrenByParent = new HashMap<>();
        for (SeededInstance row : ctx.orderedInstances) {
            if (row.parent != null) {
                childrenByParent.computeIfAbsent(row.parent.ident, k -> new ArrayList<>()).add(row.ident);
            }
        }
        Set<String> seen = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push(rootIdent);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            if (!seen.add(cur)) {
                continue;
            }
            for (String ch : childrenByParent.getOrDefault(cur, List.of())) {
                if (!seen.contains(ch)) {
                    stack.push(ch);
                }
            }
        }
        return seen;
    }

    private static SeededBasisRef resolveBasisPositionInExec(SeedContext ctx, SeededExec exec, String posText) {
        InstancePosition parsed;
        try {
            parsed = InstancePosition.parse(posText);
        } catch (LexException ex) {
            return null;
        }
        if (!parsed.stage().equals(exec.stage)) {
            return null;
        }
        SeededInstance cur = ctx.findCompositeByIdent(parsed.root());
        if (cur == null || !cur.executionIdent.equals(exec.ident) || cur.parent != null) {
            return null;
        }
        List<PathSegment> path = parsed.path();
        if (path.isEmpty()) {
            return new SeededBasisRef(cur, null);
        }
        for (int i = 0; i < path.size() - 1; i++) {
            PathSegment seg = path.get(i);
            if (cur.nodeKind != InstanceNodeKind.COMPOSITE || !seg.hasId()) {
                return null;
            }
            SeededInstance nxt = ctx.instancesByIdent.get(seg.id());
            if (nxt == null
                    || !nxt.executionIdent.equals(exec.ident)
                    || nxt.parent != cur
                    || !seg.field().equals(nxt.parentField)) {
                return null;
            }
            cur = nxt;
        }
        PathSegment last = path.get(path.size() - 1);
        if (cur.nodeKind != InstanceNodeKind.COMPOSITE) {
            return null;
        }
        if (last.hasId()) {
            SeededInstance nxt = ctx.instancesByIdent.get(last.id());
            if (nxt == null
                    || !nxt.executionIdent.equals(exec.ident)
                    || nxt.parent != cur
                    || !last.field().equals(nxt.parentField)) {
                return null;
            }
            return new SeededBasisRef(nxt, null);
        }
        if (findFieldDef(cur.typeInfo.typeDef, last.field()) == null) {
            return null;
        }
        return new SeededBasisRef(cur, last.field());
    }

    private static String rootAncestorIdent(SeededInstance row) {
        SeededInstance cur = row;
        Set<String> seen = new HashSet<>();
        while (cur != null && cur.parent != null) {
            if (!seen.add(cur.ident)) {
                return null;
            }
            cur = cur.parent;
        }
        return cur == null ? null : cur.ident;
    }

    private static boolean refChainWithinRoot(SeedContext ctx, SeededInstance targetRow, String rootIdent) {
        if (rootIdent == null || targetRow == null) {
            return false;
        }
        SeededInstance cur = targetRow;
        Set<String> seen = new HashSet<>();
        while (true) {
            if (!seen.add(cur.ident)) {
                return false;
            }
            if (!rootIdent.equals(rootAncestorIdent(cur))) {
                return false;
            }
            SeededInstance parent = cur.parent;
            if (parent == null || parent.nodeKind != InstanceNodeKind.COMPOSITE) {
                return false;
            }
            SeededField pField = parent.fieldsByIdent.get(cur.parentField);
            if (pField == null || pField.fieldDef.quantity() != Quantity.LIST) {
                return false;
            }
            SeededValue landed = null;
            for (SeededValue it : pField.values) {
                if (it.listItemRow != null && it.listItemRow.ident.equals(cur.ident)) {
                    landed = it;
                    break;
                }
            }
            if (landed == null) {
                return false;
            }
            if (landed.valueKind == ValueKind.REF) {
                if (landed.refRow == null) {
                    return false;
                }
                cur = landed.refRow;
                continue;
            }
            return true;
        }
    }

    private static SeededInstance chaseSeededRefToUltimateRow(
            SeedContext ctx,
            SeededInstance itemRow,
            Set<String> seen
    ) {
        if (itemRow == null || !seen.add(itemRow.ident)) {
            return null;
        }
        if (itemRow.parent == null || itemRow.itemSeq == null) {
            return null;
        }
        SeededInstance parent = itemRow.parent;
        if (parent.nodeKind != InstanceNodeKind.COMPOSITE
                || !parent.executionIdent.equals(itemRow.executionIdent)) {
            return null;
        }
        SeededField pField = parent.fieldsByIdent.get(itemRow.parentField);
        if (pField == null || pField.fieldDef.quantity() != Quantity.LIST) {
            return null;
        }
        SeededValue landed = null;
        for (SeededValue it : pField.values) {
            if (it.listItemRow != null && it.listItemRow.ident.equals(itemRow.ident)) {
                landed = it;
                break;
            }
        }
        if (landed == null) {
            return null;
        }
        if (landed.valueKind == ValueKind.REF) {
            if (landed.refRow == null || !landed.refRow.executionIdent.equals(itemRow.executionIdent)) {
                return null;
            }
            return chaseSeededRefToUltimateRow(ctx, landed.refRow, seen);
        }
        return itemRow;
    }

    private static String resolveSeededUltimateElementType(
            SeedContext ctx,
            JdbcTypeCatalog txCatalog,
            SeededInstance targetRow
    ) {
        SeededInstance ultRow = chaseSeededRefToUltimateRow(ctx, targetRow, new HashSet<>());
        if (ultRow == null) {
            return null;
        }
        if (ultRow.nodeKind == InstanceNodeKind.COMPOSITE) {
            return ultRow.typeInfo.typeName;
        }
        SeededInstance parent = ultRow.parent;
        if (parent == null || parent.nodeKind != InstanceNodeKind.COMPOSITE) {
            return null;
        }
        SeededField sf = parent.fieldsByIdent.get(ultRow.parentField);
        if (sf == null || sf.fieldDef.type() == null) {
            return null;
        }
        TypeRef fType = sf.fieldDef.type();
        String ft = fType.format();
        if (InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(ft)) {
            return ft;
        }
        if ("def/core/value_type_def".equals(parent.typeInfo.typeName) && "{base}".equals(ft)) {
            return extractSeededSingleLiteral(parent, "base");
        }
        if (fType instanceof DynamicFieldTypeRef dynRef) {
            return resolveSeededDynamicValueBase(ctx, txCatalog, parent, sf.fieldIndex, dynRef.path());
        }
        return null;
    }

    private static String resolveSeededDynamicValueBase(
            SeedContext ctx,
            JdbcTypeCatalog txCatalog,
            SeededInstance hostInst,
            int fieldIdx,
            List<String> pathSegments
    ) {
        if (hostInst.typeInfo.finalizedEntry == null) {
            return null;
        }
        StaticChecker.FinalizedDynamicFieldSource resolved;
        try {
            resolved = StaticChecker.resolveFinalizedDynamicField(
                    hostInst.typeInfo.finalizedEntry,
                    fieldIdx,
                    pathSegments,
                    txCatalog
            );
        } catch (RuntimeException ex) {
            return null;
        }
        if (resolved.kind() != StaticChecker.DynamicSourceKind.VALUE_DEF) {
            return null;
        }

        SeededInstance curInst = hostInst;
        for (int i = 0; i < pathSegments.size() - 1; i++) {
            String seg = pathSegments.get(i);
            SeededField sf = curInst.fieldsByIdent.get(seg);
            if (sf == null || sf.fieldDef.quantity() == Quantity.LIST || sf.values.isEmpty()) {
                return null;
            }
            SeededValue fv = sf.values.get(0);
            if (fv.valueKind == ValueKind.COMPOSITE) {
                if (fv.childRow == null || fv.childRow.nodeKind != InstanceNodeKind.COMPOSITE) {
                    return null;
                }
                curInst = fv.childRow;
            } else if (fv.valueKind == ValueKind.REF) {
                if (fv.refRow == null) {
                    return null;
                }
                SeededInstance ult = chaseSeededRefToUltimateRow(ctx, fv.refRow, new HashSet<>());
                if (ult == null || ult.nodeKind != InstanceNodeKind.COMPOSITE) {
                    return null;
                }
                curInst = ult;
            } else {
                return null;
            }
        }

        String defSeg = pathSegments.get(pathSegments.size() - 1);
        SeededField defField = curInst.fieldsByIdent.get(defSeg);
        if (defField == null || defField.fieldDef.quantity() == Quantity.LIST || defField.values.isEmpty()) {
            return null;
        }
        SeededValue defVal = defField.values.get(0);
        if (defVal.valueKind != ValueKind.DEF_DATA
                || defVal.childRow == null
                || defVal.childRow.nodeKind != InstanceNodeKind.COMPOSITE
                || !"def/core/value_type_def".equals(defVal.childRow.typeInfo.typeName)) {
            return null;
        }
        String baseVal = extractSeededSingleLiteral(defVal.childRow, "base");
        return baseVal != null && InstRuntimeService.SIX_VALUE_BUILTINS.contains(baseVal) ? baseVal : null;
    }

    private static boolean validateSeededReferenceTarget(
            SeedContext ctx,
            JdbcTypeCatalog txCatalog,
            SeededInstance hostInst,
            FieldDef fieldDef,
            String refTargetId
    ) {
        SeededInstance targetRow = ctx.instancesByIdent.get(refTargetId);
        if (targetRow == null) {
            return false;
        }
        if (!targetRow.executionIdent.equals(hostInst.executionIdent)) {
            return false;
        }
        if (targetRow == hostInst) {
            return false;
        }
        if (targetRow.parent == null || targetRow.itemSeq == null) {
            return false;
        }
        SeededInstance tParent = targetRow.parent;
        if (tParent.nodeKind != InstanceNodeKind.COMPOSITE) {
            return false;
        }
        SeededField tpField = tParent.fieldsByIdent.get(targetRow.parentField);
        if (tpField == null || tpField.fieldDef.quantity() != Quantity.LIST) {
            return false;
        }
        boolean landed = false;
        for (SeededValue it : tpField.values) {
            if (it.listItemRow == targetRow) {
                landed = true;
                break;
            }
        }
        if (!landed) {
            return false;
        }
        SeededInstance ultRow = chaseSeededRefToUltimateRow(ctx, targetRow, new HashSet<>());
        if (ultRow == null) {
            return false;
        }

        RefTarget rt = fieldDef.refTarget();
        if (rt == null) {
            return false;
        }
        if (!rt.param()) {
            return targetRow.parent == hostInst && rt.identifier().value().equals(targetRow.parentField);
        }
        String paramName = rt.identifier().value();
        ParamDef paramDef = null;
        for (ParamDef p : hostInst.typeInfo.typeDef.params()) {
            if (p.identifier().value().equals(paramName)) {
                paramDef = p;
                break;
            }
        }
        if (paramDef == null || paramDef.quantity() != Quantity.LIST) {
            return false;
        }
        String elemType = resolveSeededUltimateElementType(ctx, txCatalog, targetRow);
        return elemType != null && elemType.equals(paramDef.type().format());
    }

    private static String extractSeededSingleLiteral(SeededInstance inst, String fieldIdent) {
        SeededField sf = inst.fieldsByIdent.get(fieldIdent);
        if (sf == null || sf.fieldDef.quantity() == Quantity.LIST || sf.values.isEmpty()) {
            return null;
        }
        SeededValue fv = sf.values.get(0);
        return fv.valueKind == ValueKind.LITERAL ? fv.literalValue : null;
    }

    private static InstanceSnapshot buildSeededSnapshot(SeedContext ctx, SeededInstance row) {
        String pos = deriveSeededPosition(row);
        String parentIdent = row.parent == null ? null : row.parent.ident;
        List<FieldStateSnapshot> fieldSnaps = new ArrayList<>(row.orderedFields.size());
        for (SeededField sf : row.orderedFields) {
            Quantity fq = sf.fieldDef.quantity();
            if (fq == Quantity.LIST) {
                List<ExtractionResultSnapshot> items = new ArrayList<>(sf.values.size());
                for (SeededValue fv : sf.values) {
                    items.add(buildSeededExtractionSnapshot(fv, true));
                }
                fieldSnaps.add(new FieldStateSnapshot(
                        sf.fieldDef.identifier().value(),
                        fq,
                        sf.status,
                        sf.blockedByProblem,
                        sf.providedBy,
                        sf.provideWhen,
                        null,
                        items
                ));
            } else {
                ExtractionResultSnapshot single = sf.values.isEmpty()
                        ? null
                        : buildSeededExtractionSnapshot(sf.values.get(0), false);
                fieldSnaps.add(new FieldStateSnapshot(
                        sf.fieldDef.identifier().value(),
                        fq,
                        sf.status,
                        sf.blockedByProblem,
                        sf.providedBy,
                        sf.provideWhen,
                        single,
                        null
                ));
            }
        }
        return new InstanceSnapshot(
                row.ident,
                row.executionIdent,
                pos,
                InstanceNodeKind.COMPOSITE,
                InstanceTypeKind.STATIC_OR_BUILTIN,
                row.typeInfo.typeName,
                parentIdent,
                row.parentField,
                row.itemSeq,
                row.status,
                row.voided,
                row.voided ? row.voidReason : null,
                row.voided ? row.voidedByIdent : null,
                row.materials,
                fieldSnaps
        );
    }

    private static ExtractionResultSnapshot buildSeededExtractionSnapshot(SeededValue fv, boolean isList) {
        Integer itemSeq = null;
        String itemId = null;
        String itemPos = null;
        if (isList) {
            itemSeq = fv.itemSeq;
            itemId = fv.listItemRow.ident;
            itemPos = deriveSeededPosition(fv.listItemRow);
        }
        List<String> basisPositions = null;
        if (fv.sourceKind == ValueSourceKind.INFERENCE) {
            basisPositions = new ArrayList<>(fv.basisRefs.size());
            for (SeededBasisRef bRef : fv.basisRefs) {
                String bPos = deriveSeededPosition(bRef.targetRow);
                if (bRef.fieldIdent != null) {
                    bPos = bPos + "/" + bRef.fieldIdent;
                }
                basisPositions.add(bPos);
            }
        }
        ValueSourceSnapshot srcSnap = new ValueSourceSnapshot(fv.sourceKind, basisPositions, fv.materialPositions);
        return new ExtractionResultSnapshot(
                itemSeq,
                itemId,
                itemPos,
                fv.valueKind,
                fv.valueKind == ValueKind.LITERAL ? fv.literalValue : null,
                fv.childRow == null ? null : fv.childRow.ident,
                fv.refRow == null ? null : deriveSeededPosition(fv.refRow),
                fv.refRow == null ? null : fv.refRow.ident,
                srcSnap,
                fv.status,
                fv.blockedByProblem,
                fv.providedBy,
                fv.provideWhen
        );
    }

    // =========================================================================
    // 校验与 SQL 辅助方法
    // =========================================================================

    private static void registerStateIdent(
            PreparedStatement psIdent,
            SeedContext ctx,
            String ident,
            Set<String> seenInstIdents,
            String where
    ) throws SQLException {
        if (!LexChars.isInstanceId(ident) || ident.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
            throw reject(where + " 标识不合法或超过 32 列宽上限: " + ident);
        }
        if (!seenInstIdents.add(ident)) {
            throw reject(where + " 实例或列表项标识重复: " + ident);
        }
        if (ctx.existingRunIdents.add(ident)) {
            ctx.nextSeq++;
            psIdent.setLong(1, ctx.nextSeq);
            psIdent.setString(2, ident);
            psIdent.setString(3, IdentUsage.INSTANCE.code());
            psIdent.executeUpdate();
            ctx.expectedAllocatedIds.add(ident);
        }
    }

    private static SeededTypeInfo validateAndLookupCompositeType(SeedContext ctx, String ty, String where) {
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(ty)) {
            SeededTypeInfo info = ctx.compositeTypesByName.get(ty);
            if (info == null) {
                throw new IllegalStateException("内置复合类型种子缺失: " + ty);
            }
            return info;
        }
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(ty);
        } catch (LexException ex) {
            throw reject(where + " 必须是 state.finalized 中的静态类型或 7 个 R6 内置复合类型: " + ty);
        }
        if (parsed instanceof StaticTypeRef sr && sr.version() != null) {
            SeededTypeInfo info = ctx.compositeTypesByName.get(sr.format());
            if (info != null) {
                return info;
            }
        }
        throw reject(where + " 必须是 state.finalized 中的静态类型或 7 个 R6 内置复合类型: " + ty);
    }

    private static ValidatedStatusMeta validateStateStatusMeta(
            String where,
            JsonNode obj,
            boolean isFieldLevel,
            boolean allowBlocked
    ) {
        String stLabel = requireText(obj, "status", where + ".status");
        FieldStatus st = FieldStatus.tryFromLabel(stLabel)
                .orElseThrow(() -> reject(where + ".status 状态不合法: " + stLabel));
        boolean allowed;
        if (allowBlocked) {
            allowed = isFieldLevel || st != FieldStatus.PENDING;
        } else {
            allowed = isFieldLevel ? st.isAllowedInStep42Field() : st.isAllowedInStep42Item();
        }
        if (!allowed) {
            throw reject(where + ".status 在当前步骤不允许: " + stLabel);
        }
        if (st == FieldStatus.BLOCKED) {
            if (!obj.has("blocked_by_problem")) {
                throw reject(where + ".blocked_by_problem 受阻时必须提供合法问题标识 pN");
            }
            String probId = requireText(obj, "blocked_by_problem", where + ".blocked_by_problem");
            if (ProbRuntimeService.tryParseProblemId(probId) == null) {
                throw reject(where + ".blocked_by_problem 受阻时必须为合法问题标识 pN: " + probId);
            }
            if (obj.has("provided_by") || obj.has("provide_when")) {
                throw reject(where + " 受阻状态不能携带 provided_by 或 provide_when");
            }
            return new ValidatedStatusMeta(st, probId, null, null);
        }
        if (obj.has("blocked_by_problem")) {
            throw reject(where + " 非受阻状态不能携带 blocked_by_problem");
        }
        if (st == FieldStatus.MISSING_TEMP) {
            if (!obj.has("provided_by") || !obj.has("provide_when")) {
                throw reject(where + " 暂缺状态必须同时提供 provided_by 与 provide_when");
            }
            String pby = requireText(obj, "provided_by", where + ".provided_by");
            String pwhen = requireText(obj, "provide_when", where + ".provide_when");
            if (!InstRuntimeService.isPlainTextValid(pby, false)
                    || !InstRuntimeService.isPlainTextValid(pwhen, false)) {
                throw reject(where + " 暂缺状态必须同时提供合法普通文本 provided_by 与 provide_when");
            }
            if (pby.length() > InstRuntimeService.MAX_MISSING_META_LENGTH
                    || pwhen.length() > InstRuntimeService.MAX_MISSING_META_LENGTH) {
                throw reject(where + " provided_by 或 provide_when 超过 255 列宽上限");
            }
            return new ValidatedStatusMeta(st, null, pby, pwhen);
        }
        if (obj.has("provided_by") || obj.has("provide_when")) {
            throw reject(where + " 非暂缺状态不能携带 provided_by 或 provide_when");
        }
        return new ValidatedStatusMeta(st, null, null, null);
    }

    private static long executeInsertInstanceRow(
            PreparedStatement psInst,
            String ident,
            long executionRowId,
            Long parentRowId,
            String parentField,
            Integer itemSeq,
            InstanceNodeKind nodeKind,
            InstanceTypeKind typeKind,
            Long typeVersionId,
            InstanceStatus status,
            boolean voided,
            String voidReason,
            Timestamp now
    ) throws SQLException {
        psInst.setString(1, ident);
        psInst.setLong(2, executionRowId);
        if (parentRowId != null) {
            psInst.setLong(3, parentRowId);
            psInst.setString(4, parentField);
        } else {
            psInst.setNull(3, Types.BIGINT);
            psInst.setNull(4, Types.VARCHAR);
        }
        if (itemSeq != null) {
            psInst.setInt(5, itemSeq);
        } else {
            psInst.setNull(5, Types.INTEGER);
        }
        psInst.setString(6, nodeKind.code());
        if (typeKind != null) {
            psInst.setString(7, typeKind.code());
            psInst.setLong(8, typeVersionId);
        } else {
            psInst.setNull(7, Types.VARCHAR);
            psInst.setNull(8, Types.BIGINT);
        }
        psInst.setString(9, status.code());
        psInst.setInt(10, voided ? 1 : 0);
        if (voided) {
            psInst.setNull(11, Types.TINYINT);
            psInst.setString(12, voidReason);
        } else {
            psInst.setInt(11, 1);
            psInst.setNull(12, Types.VARCHAR);
        }
        if (status == InstanceStatus.COMPLETED) {
            psInst.setTimestamp(13, now);
        } else {
            psInst.setNull(13, Types.TIMESTAMP);
        }
        if (voided) {
            psInst.setTimestamp(14, now);
        } else {
            psInst.setNull(14, Types.TIMESTAMP);
        }
        psInst.executeUpdate();
        try (ResultSet keys = psInst.getGeneratedKeys()) {
            if (!keys.next()) {
                throw new IllegalStateException("插入预置 run_instance 未返回主键: " + ident);
            }
            return keys.getLong(1);
        }
    }

    private static FieldDef findFieldDef(CompositeTypeDef typeDef, String fieldIdent) {
        for (FieldDef f : typeDef.fields()) {
            if (f.identifier().value().equals(fieldIdent)) {
                return f;
            }
        }
        return null;
    }

    private static String requireText(JsonNode obj, String key, String where) {
        JsonNode child = obj.get(key);
        if (child == null || !child.isTextual()) {
            throw reject(where + " 必须是字符串");
        }
        return child.textValue();
    }

    private static int requirePositiveInt(JsonNode node, String where) {
        if (node == null
                || !node.isNumber()
                || !node.isIntegralNumber()
                || node.isFloatingPointNumber()
                || !node.canConvertToInt()) {
            throw reject(where + " 必须是正整数");
        }
        int val = node.intValue();
        if (val < 1) {
            throw reject(where + " 必须是正整数");
        }
        return val;
    }

    private static MaterialPosition parseMaterialPosOrReject(String text, String where) {
        try {
            return MaterialPosition.parse(text);
        } catch (LexException ex) {
            throw reject(where + " 素材位置词法不合法: " + text);
        }
    }

    private static SeededMaterialDoc validateMaterialInExecOrReject(
            SeededExec exec,
            MaterialPosition mp,
            String where
    ) {
        SeededMaterialDoc doc = exec.docsByNo.get(mp.doc());
        if (doc == null) {
            throw reject(where + " 在本执行素材中不存在: src/d" + mp.doc());
        }
        if (mp.hasRange() && mp.end() > doc.charCount) {
            throw reject(where + " 超出文档字符长度: " + mp.format());
        }
        return doc;
    }

    private static StateRejectedException reject(String message) {
        return new StateRejectedException(message);
    }

    // =========================================================================
    // 内部内存预置模型
    // =========================================================================

    private static final class SeedContext {
        private long nextSeq;
        private final Set<String> existingRunIdents;
        private final ArrayNode expectedAllocatedIds;
        private final Map<String, SeededTypeInfo> compositeTypesByName;
        private final Map<String, SeededExec> execByIdent;
        private final List<SeededInstance> orderedInstances = new ArrayList<>();
        private final Map<String, SeededInstance> instancesByIdent = new HashMap<>();

        private SeedContext(
                long nextSeq,
                Set<String> existingRunIdents,
                ArrayNode expectedAllocatedIds,
                Map<String, SeededTypeInfo> compositeTypesByName,
                Map<String, SeededExec> execByIdent
        ) {
            this.nextSeq = nextSeq;
            this.existingRunIdents = existingRunIdents;
            this.expectedAllocatedIds = expectedAllocatedIds;
            this.compositeTypesByName = compositeTypesByName;
            this.execByIdent = execByIdent;
        }

        private SeededInstance findCompositeByIdent(String ident) {
            SeededInstance row = instancesByIdent.get(ident);
            return row != null && row.nodeKind == InstanceNodeKind.COMPOSITE ? row : null;
        }
    }

    private record SeededTypeInfo(
            long versionRowId,
            String typeName,
            CompositeTypeDef typeDef,
            CatalogEntry.FinalizedEntry finalizedEntry
    ) {
    }

    private record SeededExec(
            long rowId,
            String ident,
            String stage,
            String entryType,
            Map<Integer, SeededMaterialDoc> docsByNo
    ) {
    }

    private record SeededMaterialDoc(long rowId, int docNo, int charCount) {
    }

    private record SeededMaterialRef(long docRowId, Integer start, Integer end, InstanceMaterialSource source) {
    }

    private record SeededMaterialDocSlice(long docRowId, Integer start, Integer end) {
    }

    private record ChildSlotKey(String parentIdent, String parentField, Integer itemSeq) {
    }

    private record RawFieldSpec(String where, JsonNode node) {
    }

    private record PendingVoidedBy(
            String where,
            SeededInstance compRow,
            List<Long> targetRowIds,
            String executionIdent,
            String voidedByIdent
    ) {
    }

    private record PendingFieldsTask(
            SeededInstance compRow,
            Map<String, RawFieldSpec> rawFieldsByIdent
    ) {
    }

    private record ValidatedStatusMeta(
            FieldStatus status,
            String blockedByProblem,
            String providedBy,
            String provideWhen
    ) {
    }

    private record SeededBasisRef(SeededInstance targetRow, String fieldIdent) {
    }

    private static final class SeededInstance {
        private final long rowId;
        private final String ident;
        private final String executionIdent;
        private final SeededExec exec;
        private final SeededInstance parent;
        private final String parentField;
        private final Integer itemSeq;
        private final InstanceNodeKind nodeKind;
        private final SeededTypeInfo typeInfo;
        private final InstanceStatus status;
        private final boolean voided;
        private final String voidReason;
        private final String voidedByIdent;
        private final List<InstanceMaterialEntry> materials;
        private final List<SeededField> orderedFields = new ArrayList<>();
        private final Map<String, SeededField> fieldsByIdent = new LinkedHashMap<>();

        private SeededInstance(
                long rowId,
                String ident,
                String executionIdent,
                SeededExec exec,
                SeededInstance parent,
                String parentField,
                Integer itemSeq,
                InstanceNodeKind nodeKind,
                SeededTypeInfo typeInfo,
                InstanceStatus status,
                boolean voided,
                String voidReason,
                String voidedByIdent,
                List<InstanceMaterialEntry> materials
        ) {
            this.rowId = rowId;
            this.ident = ident;
            this.executionIdent = executionIdent;
            this.exec = exec;
            this.parent = parent;
            this.parentField = parentField;
            this.itemSeq = itemSeq;
            this.nodeKind = nodeKind;
            this.typeInfo = typeInfo;
            this.status = status;
            this.voided = voided;
            this.voidReason = voidReason;
            this.voidedByIdent = voidedByIdent;
            this.materials = materials;
        }
    }

    private static final class SeededField {
        private final long fieldStateRowId;
        private final int fieldIndex;
        private final FieldDef fieldDef;
        private FieldStatus status = FieldStatus.PENDING;
        private String blockedByProblem;
        private String providedBy;
        private String provideWhen;
        private final List<SeededValue> values = new ArrayList<>();

        private SeededField(long fieldStateRowId, int fieldIndex, FieldDef fieldDef) {
            this.fieldStateRowId = fieldStateRowId;
            this.fieldIndex = fieldIndex;
            this.fieldDef = fieldDef;
        }
    }

    private record SeededValue(
            Integer itemSeq,
            SeededInstance listItemRow,
            ValueKind valueKind,
            String literalValue,
            SeededInstance childRow,
            SeededInstance refRow,
            ValueSourceKind sourceKind,
            List<SeededBasisRef> basisRefs,
            List<String> materialPositions,
            FieldStatus status,
            String blockedByProblem,
            String providedBy,
            String provideWhen
    ) {
    }
}
