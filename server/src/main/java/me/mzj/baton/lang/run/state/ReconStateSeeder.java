package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallContractRegistry;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot.UnassignedStatus;
import me.mzj.baton.lang.unit.UnitException;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.8 第 C 级运行态（{@code V5}–{@code V13}）11 键前置 {@code state} 单事务联合预置器
 * （{@code docs/tests/README.md} 三、9（三），逐分支对齐 {@code reference_unit.py#ReconRuntime._load_state} 与
 * {@code _load_unassigned_state}）：
 * <ul>
 *   <li>{@code !stateKeyPresent} 时校验沙盒库为空状态并返回 {@link ReconStateExporter#emptyState()}；</li>
 *   <li>{@code stateKeyPresent} 时仅允许 11 个顶层键（第 B 级 10 键 {@code + "unassigned"}）；</li>
 *   <li>在单个 {@link JdbcTransactions#write} 写事务同一 {@link Connection} 内先委托
 *       {@link UnitStateSeeder#seedLevelBOnConnection} 完成前 10 键落库与第 B 级跨表一致性核验，
 *       再完成 {@code state.unassigned[*]} 7 键/3 必填键白名单、业务复合实例归属、{@code "已创建"}/{@code "已就绪"} 执行禁含记录、
 *       同实例从 {@code 1} 连续递增 {@code seq}、带 {@code 起~止} 片段位置与 {@code char_count} 边界、三态关联键互斥及
 *       严格祖先非直接派发已确认字段/同执行不重复 {@code "未归属"} 问题关联校验，按输入顺序插入；</li>
 *   <li>提交后与 {@link ReconStateExporter#read(DataSource)} 执行逐字节规范 JSON 往返一致性自检；任何违规统一抛
 *       {@link StateRejectedException}。</li>
 * </ul>
 */
public final class ReconStateSeeder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> ALLOWED_STATE_KEYS = Set.of(
            "finalized",
            "designs",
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

    private static final Set<String> ALLOWED_UNASSIGNED_KEYS = Set.of(
            "instance_id",
            "seq",
            "position",
            "status",
            "eliminated_by_instance_id",
            "eliminated_by_field",
            "reported_problem_id"
    );

    private static final List<String> REQUIRED_UNASSIGNED_KEYS = List.of(
            "instance_id",
            "position",
            "status"
    );

    private record SeededExecMeta(long rowId, String ident, ExecutionStatus status) {
    }

    private record ExecDocKey(long executionRowId, int docNo) {
    }

    private record SeededDocMeta(long rowId, long executionRowId, int docNo, int charCount) {
    }

    private record SeededCompositeMeta(
            long rowId,
            long executionRowId,
            InstanceSnapshot snapshot,
            Map<String, FieldStateSnapshot> fieldsByIdent
    ) {
    }

    private record ExecProbKey(long executionRowId, String problemIdent) {
    }

    private record SeededProblemMeta(
            long rowId,
            long executionRowId,
            String problemIdent,
            String kindCode,
            String handToCode,
            String outcomeCode
    ) {
    }

    private ReconStateSeeder() {
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) {
        return seed(dataSource, state, stateKeyPresent, capability, AiCallContractRegistry.withDefaultContracts());
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability,
            AiCallContractRegistry contractRegistry
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(contractRegistry, "contractRegistry");
        if (!stateKeyPresent) {
            ObjectNode expected = ReconStateExporter.emptyState();
            ObjectNode actual = ReconStateExporter.read(dataSource);
            if (!expected.equals(actual)
                    || !CanonicalJsonPrinter.printJsonNode(expected)
                            .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
                throw new IllegalStateException(
                        "第 C 级运行态未携带前置 state 时数据库存在未清理残留数据：期望 " + expected + "，实际 " + actual
                );
            }
            return actual;
        }

        validateTopLevelState(state);

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedInTransaction(catalog, conn, state, true, capability, contractRegistry);
        });

        ObjectNode actual = ReconStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "第 C 级运行态预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
            );
        }
        return actual;
    }

    public static ObjectNode seedInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability,
            AiCallContractRegistry contractRegistry
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(contractRegistry, "contractRegistry");
        if (!stateKeyPresent) {
            return ReconStateExporter.emptyState();
        }
        validateTopLevelState(state);
        return seedLevelCOnConnection(catalog, conn, state, capability, contractRegistry);
    }

    public static ObjectNode seedLevelCOnConnection(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            String capability,
            AiCallContractRegistry contractRegistry
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(contractRegistry, "contractRegistry");
        try {
            ObjectNode levelBExpected = UnitStateSeeder.seedLevelBOnConnection(
                    catalog,
                    conn,
                    state,
                    capability,
                    contractRegistry
            );
            ArrayNode unassignedExpected = seedUnassignedOnConnection(conn, state.get("unassigned"));
            return assembleTenKeyExpectedState(levelBExpected, unassignedExpected);
        } catch (UnitException ex) {
            throw new StateRejectedException("state.unassigned 违反存储约束（" + ex.errorCode() + "）: " + ex.getMessage(), ex);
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
            throw new StateRejectedException("state 给出时必须是 JSON 对象，不能为 null 或其他类型");
        }
        for (Iterator<String> it = state.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ALLOWED_STATE_KEYS.contains(key)) {
                throw new StateRejectedException("state 含未知或不允许的键: " + key);
            }
        }
        for (String arrKey : List.of("unassigned", "model_instances", "ai_cache", "ai_call_logs")) {
            if (state.has(arrKey)) {
                JsonNode node = state.get(arrKey);
                if (node == null || node.isNull() || !node.isArray()) {
                    throw new StateRejectedException("state." + arrKey + " 必须是数组");
                }
            }
        }
    }

    private static ArrayNode seedUnassignedOnConnection(
            Connection conn,
            JsonNode rawUnassigned
    ) throws SQLException {
        ArrayNode expectedArr = NF.arrayNode();
        if (rawUnassigned == null) {
            return expectedArr;
        }
        if (rawUnassigned.isNull() || !rawUnassigned.isArray()) {
            throw new StateRejectedException("state.unassigned 必须是数组");
        }
        if (rawUnassigned.isEmpty()) {
            return expectedArr;
        }

        Map<Long, SeededExecMeta> execByRowId = loadExecutionsMeta(conn);
        Map<ExecDocKey, SeededDocMeta> docByExecAndNo = loadMaterialDocsMeta(conn);
        Map<String, SeededCompositeMeta> compositeByIdent = loadCompositeInstancesMeta(conn);
        Map<ExecProbKey, SeededProblemMeta> problemByExecAndIdent = loadProblemsMeta(conn);

        Map<String, Integer> seqByInst = new HashMap<>();
        Set<Long> seenReportedProblemRowIds = new HashSet<>();

        for (int idx = 0; idx < rawUnassigned.size(); idx++) {
            JsonNode ru = rawUnassigned.get(idx);
            String where = "state.unassigned[" + idx + "]";
            if (ru == null || !ru.isObject() || ru.isEmpty()) {
                throw new StateRejectedException(where + " 必须是非空对象");
            }
            for (Iterator<String> it = ru.fieldNames(); it.hasNext(); ) {
                String k = it.next();
                JsonNode v = ru.get(k);
                if (v == null || v.isNull()
                        || (v.isObject() && v.isEmpty())
                        || (v.isArray() && v.isEmpty())) {
                    throw new StateRejectedException(where + "." + k + " 不能为 null 或空容器");
                }
                if (!ALLOWED_UNASSIGNED_KEYS.contains(k)) {
                    throw new StateRejectedException(where + " 含未知键: " + k);
                }
            }
            for (String req : REQUIRED_UNASSIGNED_KEYS) {
                if (!ru.has(req)) {
                    throw new StateRejectedException(where + " 缺少必填键: " + req);
                }
            }

            // 1. instance_id：必须命中已预置的业务复合实例（node_kind == COMPOSITE 且非 R6 内置复合实例）
            JsonNode iidNode = ru.get("instance_id");
            if (!iidNode.isTextual()) {
                throw new StateRejectedException(where + ".instance_id 必须是字符串");
            }
            String iid = iidNode.textValue();
            SeededCompositeMeta instMeta = compositeByIdent.get(iid);
            if (instMeta == null) {
                throw new StateRejectedException(
                        where + ".instance_id 在 state.instances 中不存在或非复合实例: " + iid
                );
            }
            if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(instMeta.snapshot().type())) {
                throw new StateRejectedException(
                        where + ".instance_id 不能指向 R6 内置定义数据复合实例: " + iid
                );
            }
            SeededExecMeta execMeta = execByRowId.get(instMeta.executionRowId());
            if (execMeta == null) {
                throw new StateRejectedException(where + " 所属执行不存在");
            }
            if (execMeta.status() == ExecutionStatus.CREATED || execMeta.status() == ExecutionStatus.PLANNED) {
                throw new StateRejectedException(
                        "执行 " + execMeta.ident() + " 状态为 '" + execMeta.status().label()
                                + "'，不能预置归属该执行的未归属记录（" + where + "）"
                );
            }

            // 2. seq：同一 instance_id 下按数组出现顺序从 1 连续递增
            int expSeq = seqByInst.getOrDefault(iid, 0) + 1;
            if (ru.has("seq")) {
                JsonNode seqNode = ru.get("seq");
                if (!seqNode.isIntegralNumber() || !seqNode.canConvertToInt() || seqNode.intValue() != expSeq) {
                    throw new StateRejectedException(
                            where + ".seq 同一实例 (" + iid + ") 下必须从 1 连续递增，期望 "
                                    + expSeq + "，实际 " + seqNode
                    );
                }
            }
            seqByInst.put(iid, expSeq);

            // 3. position：必须是带 起~止 区间片段的素材位置，且同执行存在并不越界
            JsonNode posNode = ru.get("position");
            if (!posNode.isTextual()) {
                throw new StateRejectedException(where + ".position 必须是字符串");
            }
            String posText = posNode.textValue();
            final MaterialPosition mp;
            try {
                mp = MaterialPosition.parse(posText);
            } catch (LexException ex) {
                throw new StateRejectedException(where + ".position 词法不合法: " + posText, ex);
            }
            if (!mp.hasRange()) {
                throw new StateRejectedException(
                        where + ".position 必须为带 起~止 的片段素材位置: " + posText
                );
            }
            SeededDocMeta docMeta = docByExecAndNo.get(new ExecDocKey(execMeta.rowId(), mp.doc()));
            if (docMeta == null) {
                throw new StateRejectedException(
                        where + ".position 指向的素材文档在执行 " + execMeta.ident() + " 中不存在: " + posText
                );
            }
            if (mp.end() > docMeta.charCount()) {
                throw new StateRejectedException(
                        where + ".position 片段结束位置越出素材文档码点边界 ("
                                + mp.end() + " > " + docMeta.charCount() + "): " + posText
                );
            }

            // 4. status 与三态关联键互斥校验
            JsonNode stNode = ru.get("status");
            if (!stNode.isTextual()) {
                throw new StateRejectedException(where + ".status 必须是字符串");
            }
            UnassignedStatus status = UnassignedStatus.tryFromLabel(stNode.textValue())
                    .orElseThrow(() -> new StateRejectedException(
                            where + ".status 取值不合法: " + stNode.textValue()
                    ));
            if (status.code().length() > RunUnassignedRepository.MAX_STATUS_LENGTH) {
                throw new StateRejectedException(where + ".status 超出列宽上限");
            }

            Long elimInstRowId = null;
            String elimInstIdent = null;
            String elimFieldIdent = null;
            Long repProbRowId = null;
            String repProbIdent = null;

            switch (status) {
                case PENDING -> {
                    if (ru.has("eliminated_by_instance_id")
                            || ru.has("eliminated_by_field")
                            || ru.has("reported_problem_id")) {
                        throw new StateRejectedException(where + " 待汇总状态不能携带消去或上报关联键");
                    }
                }
                case ELIMINATED -> {
                    if (ru.has("reported_problem_id")
                            || !ru.has("eliminated_by_instance_id")
                            || !ru.has("eliminated_by_field")) {
                        throw new StateRejectedException(
                                where + " 已消去状态必须恰好携带 eliminated_by_instance_id 与 eliminated_by_field"
                        );
                    }
                    JsonNode elimInstNode = ru.get("eliminated_by_instance_id");
                    JsonNode elimFieldNode = ru.get("eliminated_by_field");
                    if (!elimInstNode.isTextual() || !elimFieldNode.isTextual()) {
                        throw new StateRejectedException(
                                where + " 的 eliminated_by_instance_id 与 eliminated_by_field 必须是字符串"
                        );
                    }
                    elimInstIdent = elimInstNode.textValue();
                    elimFieldIdent = elimFieldNode.textValue();
                    SeededCompositeMeta elimInstMeta = compositeByIdent.get(elimInstIdent);
                    if (elimInstMeta == null
                            || elimInstMeta.executionRowId() != execMeta.rowId()
                            || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(elimInstMeta.snapshot().type())) {
                        throw new StateRejectedException(
                                where + ".eliminated_by_instance_id 必须是同执行中的业务复合实例: " + elimInstIdent
                        );
                    }
                    String dispatchFid = findStrictAncestorDispatchField(
                            instMeta.snapshot(),
                            elimInstIdent,
                            compositeByIdent
                    );
                    if (dispatchFid == null) {
                        throw new StateRejectedException(
                                where + ".eliminated_by_instance_id 必须是 " + iid + " 的严格祖先复合实例: " + elimInstIdent
                        );
                    }
                    FieldStateSnapshot elimFieldSnap = elimInstMeta.fieldsByIdent().get(elimFieldIdent);
                    if (elimFieldIdent.isBlank()
                            || elimFieldIdent.length() > RunUnassignedRepository.MAX_ELIMINATED_BY_FIELD_IDENT_LENGTH
                            || elimFieldSnap == null
                            || elimFieldSnap.status() != FieldStatus.CONFIRMED
                            || elimFieldIdent.equals(dispatchFid)) {
                        throw new StateRejectedException(
                                where + ".eliminated_by_field 必须是祖先 " + elimInstIdent + " 上除直接派发字段 "
                                        + dispatchFid + " 外的已确认声明字段（且长度 <= 64）: " + elimFieldIdent
                        );
                    }
                    elimInstRowId = elimInstMeta.rowId();
                }
                case REPORTED -> {
                    if (ru.has("eliminated_by_instance_id")
                            || ru.has("eliminated_by_field")
                            || !ru.has("reported_problem_id")) {
                        throw new StateRejectedException(
                                where + " 已上报状态必须恰好携带 reported_problem_id"
                        );
                    }
                    JsonNode repNode = ru.get("reported_problem_id");
                    if (!repNode.isTextual()) {
                        throw new StateRejectedException(where + ".reported_problem_id 必须是字符串");
                    }
                    repProbIdent = repNode.textValue();
                    SeededProblemMeta probMeta = problemByExecAndIdent.get(
                            new ExecProbKey(execMeta.rowId(), repProbIdent)
                    );
                    if (probMeta == null
                            || !"UNASSIGNED".equals(probMeta.kindCode())
                            || !"DESIGN".equals(probMeta.handToCode())
                            || !"HANDED_TO_DESIGN".equals(probMeta.outcomeCode())) {
                        throw new StateRejectedException(
                                where + ".reported_problem_id 必须指向同执行已交给设计的 '未归属' 问题: " + repProbIdent
                        );
                    }
                    if (!seenReportedProblemRowIds.add(probMeta.rowId())) {
                        throw new StateRejectedException(
                                where + ".reported_problem_id 违反 uk_run_unassigned_problem 唯一性: " + repProbIdent
                        );
                    }
                    repProbRowId = probMeta.rowId();
                }
            }

            RunUnassignedRepository.insertRow(
                    conn,
                    execMeta.rowId(),
                    instMeta.rowId(),
                    expSeq,
                    docMeta.rowId(),
                    mp.start(),
                    mp.end(),
                    status,
                    elimInstRowId,
                    elimFieldIdent,
                    repProbRowId
            );

            UnassignedRowSnapshot insertedSnap = new UnassignedRowSnapshot(
                    execMeta.ident(),
                    iid,
                    expSeq,
                    mp.doc(),
                    mp.start(),
                    mp.end(),
                    posText,
                    status,
                    status.eliminatedFlag(),
                    elimInstIdent,
                    elimFieldIdent,
                    repProbIdent
            );
            expectedArr.add(ReconStateExporter.toUnassignedJson(insertedSnap));
        }

        return expectedArr;
    }

    private static String findStrictAncestorDispatchField(
            InstanceSnapshot childInst,
            String ancestorIdent,
            Map<String, SeededCompositeMeta> compositeByIdent
    ) {
        InstanceSnapshot cur = childInst;
        Set<String> visited = new HashSet<>();
        while (cur != null && cur.parentInstanceId() != null && visited.add(cur.instanceId())) {
            String pid = cur.parentInstanceId();
            String pf = cur.parentField();
            if (ancestorIdent.equals(pid)) {
                return pf;
            }
            SeededCompositeMeta parentMeta = compositeByIdent.get(pid);
            cur = parentMeta != null ? parentMeta.snapshot() : null;
        }
        return null;
    }

    private static ObjectNode assembleTenKeyExpectedState(
            ObjectNode levelBExpected,
            ArrayNode unassignedExpected
    ) {
        ObjectNode out = NF.objectNode();
        out.set("library", levelBExpected.get("library"));
        out.set("allocated_ids", levelBExpected.get("allocated_ids"));
        out.set("executions", levelBExpected.get("executions"));
        out.set("material_docs", levelBExpected.get("material_docs"));
        out.set("instances", levelBExpected.get("instances"));
        out.set("problems", levelBExpected.get("problems"));
        out.set("unassigned", unassignedExpected);
        out.set("model_instances", levelBExpected.get("model_instances"));
        out.set("ai_cache", levelBExpected.get("ai_cache"));
        out.set("ai_call_logs", levelBExpected.get("ai_call_logs"));
        return out;
    }

    private static Map<Long, SeededExecMeta> loadExecutionsMeta(Connection conn) throws SQLException {
        Map<Long, SeededExecMeta> map = new HashMap<>();
        String sql = "SELECT id, ident, status FROM run_execution ORDER BY id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong("id");
                map.put(id, new SeededExecMeta(
                        id,
                        rs.getString("ident"),
                        ExecutionStatus.fromCode(rs.getString("status"))
                ));
            }
        }
        return map;
    }

    private static Map<ExecDocKey, SeededDocMeta> loadMaterialDocsMeta(Connection conn) throws SQLException {
        Map<ExecDocKey, SeededDocMeta> map = new HashMap<>();
        String sql = "SELECT id, execution_id, doc_no, char_count FROM run_material_doc ORDER BY id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong("id");
                long execRowId = rs.getLong("execution_id");
                int docNo = rs.getInt("doc_no");
                int charCount = rs.getInt("char_count");
                map.put(new ExecDocKey(execRowId, docNo), new SeededDocMeta(id, execRowId, docNo, charCount));
            }
        }
        return map;
    }

    private static Map<String, SeededCompositeMeta> loadCompositeInstancesMeta(Connection conn) throws SQLException {
        Map<String, long[]> rowIdsByIdent = new HashMap<>();
        String sql = "SELECT id, ident, execution_id, node_kind FROM run_instance ORDER BY id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                InstanceNodeKind nk = InstanceNodeKind.fromCode(rs.getString("node_kind"));
                if (nk == InstanceNodeKind.COMPOSITE) {
                    rowIdsByIdent.put(
                            rs.getString("ident"),
                            new long[]{rs.getLong("id"), rs.getLong("execution_id")}
                    );
                }
            }
        }

        List<InstanceSnapshot> snapshots = InstRuntimeService.queryAllCompositeSnapshotsOrdered(conn);
        Map<String, SeededCompositeMeta> result = new LinkedHashMap<>(snapshots.size());
        for (InstanceSnapshot snap : snapshots) {
            long[] ids = rowIdsByIdent.get(snap.instanceId());
            if (ids == null) {
                throw new IllegalStateException("未找到复合实例物理行: " + snap.instanceId());
            }
            Map<String, FieldStateSnapshot> fieldsByIdent = new LinkedHashMap<>(snap.fields().size());
            for (FieldStateSnapshot f : snap.fields()) {
                fieldsByIdent.put(f.field(), f);
            }
            result.put(
                    snap.instanceId(),
                    new SeededCompositeMeta(ids[0], ids[1], snap, Map.copyOf(fieldsByIdent))
            );
        }
        return result;
    }

    private static Map<ExecProbKey, SeededProblemMeta> loadProblemsMeta(Connection conn) throws SQLException {
        Map<ExecProbKey, SeededProblemMeta> map = new HashMap<>();
        String sql = "SELECT id, execution_id, problem_no, kind, hand_to, outcome FROM run_problem ORDER BY id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong("id");
                long execRowId = rs.getLong("execution_id");
                String pIdent = "p" + rs.getInt("problem_no");
                map.put(
                        new ExecProbKey(execRowId, pIdent),
                        new SeededProblemMeta(
                                id,
                                execRowId,
                                pIdent,
                                rs.getString("kind"),
                                rs.getString("hand_to"),
                                rs.getString("outcome")
                        )
                );
            }
        }
        return map;
    }
}
