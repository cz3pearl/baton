package me.mzj.baton.lang.link.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.check.CheckResult;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryRowMapper;
import me.mzj.baton.lang.db.VersionTableOps;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionPlanValidator;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.IdentUsage;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.PlanValidationException;
import me.mzj.baton.lang.link.RunIdentAllocator;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.InMemoryTypeCatalog;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 阶段 3.1/3.2 前置状态 {@code state} 联合校验与数据库预置器（{@code docs/tests/README.md} 三、7（二）及 {@code DEC-20261217-02}）：
 * <ul>
 *   <li>拒绝非对象 {@code state}（含 {@code "state": null}）、未知顶层键、非白名单能力携带的 {@code corrupted_finalized}
 *       以及步骤 3.1/3.2 禁止携带的 {@code state.executions[*].plan}；</li>
 *   <li>对并集 {@code U = finalized ∪ corrupted_finalized} 核对格式、列宽约束、单列表同类型升序、全局无重号、
 *       {@code 1..m} 连续性、{@code causes}、两类 {@code L1} 损坏计数与外键可存性、版本级外键拓扑无环、
 *       最新定稿版本类型级无环（复用 {@link LibraryStateSeeder#rejectLatestVersionCycle}）及单类型 S 组静态规则
 *       （复用 {@link StaticChecker#checkFinalizedEntry}），按版本级拓扑序混合落库；</li>
 *   <li>复用 {@link LibraryStateSeeder#seedDesignsInTransaction} 落库 {@code state.designs}；</li>
 *   <li>按序预置 {@code allocated_ids} 与两遍落库 {@code executions}（{@code entry_type} 须严格属于 {@code state.finalized}），
 *       提交后与 {@link LinkStateExporter#read} 做完整往返一致性自检。</li>
 * </ul>
 */
public final class LinkStateSeeder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int MAX_TYPE_LITERAL_LENGTH = 255;
    private static final Set<String> BUILTIN_NAMES = loadBuiltinNames();
    private static final Set<String> BASE_ALLOWED_STATE_KEYS = Set.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions"
    );
    private static final Set<String> CORRUPTED_ALLOWED_CAPABILITIES = Set.of(
            "link.check",
            "link.prepare_execution"
    );
    private static final Set<String> STEP_3_3_CAPABILITIES = Set.of(
            "link.prepare_execution",
            "link.get_plan"
    );
    private static final Set<String> ALLOWED_EXECUTION_KEYS = Set.of(
            "execution_id",
            "root_instance_id",
            "stage",
            "entry_type",
            "status",
            "outcome",
            "superseded_by",
            "plan"
    );

    private LinkStateSeeder() {
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedBaseInTransaction(catalog, conn, state, stateKeyPresent, capability);
        });

        ObjectNode actual = LinkStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "链接阶段预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
            );
        }
        return actual;
    }

    public static ObjectNode seedBaseInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        try {
            return seedInTransaction(catalog, conn, state, stateKeyPresent, capability);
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

    private static ObjectNode seedInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) throws SQLException {
        if (!stateKeyPresent) {
            return LinkStateExporter.emptyState();
        }
        if (state == null || state.isNull() || !state.isObject()) {
            throw reject("state 给出时必须是 JSON 对象，不能为 null 或其他类型");
        }

        for (Iterator<String> it = state.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if ("corrupted_finalized".equals(key)) {
                if (capability == null || !CORRUPTED_ALLOWED_CAPABILITIES.contains(capability)) {
                    throw reject("能力 " + capability + " 不允许携带 state.corrupted_finalized");
                }
                continue;
            }
            if (!BASE_ALLOWED_STATE_KEYS.contains(key)) {
                throw reject("state 含未知键: " + key);
            }
        }

        JsonNode finalizedNode = state.get("finalized");
        if (finalizedNode != null && !finalizedNode.isArray()) {
            throw reject("state.finalized 必须是数组");
        }
        JsonNode corruptedNode = state.get("corrupted_finalized");
        if (corruptedNode != null && !corruptedNode.isArray()) {
            throw reject("state.corrupted_finalized 必须是数组");
        }
        JsonNode designsNode = state.get("designs");
        if (designsNode != null && !designsNode.isArray()) {
            throw reject("state.designs 必须是数组");
        }
        JsonNode allocatedNode = state.get("allocated_ids");
        if (allocatedNode != null && !allocatedNode.isArray()) {
            throw reject("state.allocated_ids 必须是数组");
        }
        JsonNode executionsNode = state.get("executions");
        if (executionsNode != null && !executionsNode.isArray()) {
            throw reject("state.executions 必须是数组");
        }

        // ---- 1. 并集 U = finalized ∪ corrupted_finalized 解析、连续性、损坏核对、拓扑无环、S 组静态规则检查与混合落库 ----
        Map<VersionKey, FinalizedEntrySpec> specByKey = new LinkedHashMap<>();
        Set<VersionKey> finKeys = new LinkedHashSet<>();
        Set<String> finKeyStrings = new HashSet<>();
        Set<VersionKey> corruptKeys = new LinkedHashSet<>();
        Map<String, NavigableSet<Integer>> versionsByType = new LinkedHashMap<>();

        parseFinalizedList(
                finalizedNode,
                "state.finalized",
                false,
                specByKey,
                finKeys,
                finKeyStrings,
                corruptKeys,
                versionsByType
        );
        parseFinalizedList(
                corruptedNode,
                "state.corrupted_finalized",
                true,
                specByKey,
                finKeys,
                finKeyStrings,
                corruptKeys,
                versionsByType
        );

        Map<String, Integer> nextVersion = new HashMap<>();
        Map<String, FinalizedEntrySpec> latestByType = new HashMap<>();
        for (Map.Entry<String, NavigableSet<Integer>> e : versionsByType.entrySet()) {
            String fullName = e.getKey();
            NavigableSet<Integer> vset = e.getValue();
            int maxVer = vset.last();
            if (vset.first() != 1 || maxVer != vset.size()) {
                throw reject("state 并集 U 中 " + fullName + " 的版本号必须从 1 连续递增，实际为 " + vset);
            }
            nextVersion.put(fullName, maxVer + 1);
            latestByType.put(fullName, specByKey.get(new VersionKey(fullName, maxVer)));
        }

        Set<VersionKey> uKeys = specByKey.keySet();
        Set<String> uKeyStrings = new HashSet<>(uKeys.size());
        for (VersionKey k : uKeys) {
            uKeyStrings.add(k.format());
        }

        for (Map.Entry<VersionKey, FinalizedEntrySpec> item : specByKey.entrySet()) {
            VersionKey key = item.getKey();
            FinalizedEntrySpec spec = item.getValue();
            if (FinalizedEntryReader.UPGRADE_CASCADE.equals(spec.upgradeReason())) {
                Set<String> seenCauseTypes = new HashSet<>();
                for (StaticTypeRef cause : spec.causes()) {
                    if (!uKeyStrings.contains(cause.format())
                            || cause.name().equals(key.fullName())
                            || !seenCauseTypes.add(cause.name())) {
                        throw reject("state 中 " + key.format() + " 的 causes 不合法: " + cause.format());
                    }
                }
            }
            if (finKeys.contains(key)) {
                validateNormalFinalizedEntryRefs(spec.entry().definition(), BUILTIN_NAMES, uKeyStrings, key);
            } else {
                int defects = countAndValidateCorruptedL1Defects(
                        spec.entry().definition(),
                        BUILTIN_NAMES,
                        uKeyStrings,
                        key
                );
                if (defects < 1) {
                    throw reject("state.corrupted_finalized 条目未包含任何 L1 损坏: " + key.format());
                }
            }
        }

        Map<VersionKey, Set<VersionKey>> fkDeps = new LinkedHashMap<>();
        for (Map.Entry<VersionKey, FinalizedEntrySpec> item : specByKey.entrySet()) {
            fkDeps.put(item.getKey(), extractVersionedFkDeps(item.getValue(), uKeys));
        }
        List<VersionKey> topoKeys = topoSortVersions(uKeys, fkDeps);
        LibraryStateSeeder.rejectLatestVersionCycle(latestByType);

        List<FinalizedEntrySpec> topoSpecs = new ArrayList<>(topoKeys.size());
        InMemoryTypeCatalog memCatalog = InMemoryTypeCatalog.withBuiltins();
        for (VersionKey k : topoKeys) {
            FinalizedEntrySpec spec = specByKey.get(k);
            topoSpecs.add(spec);
            memCatalog.addFinalized(spec.entry());
        }
        for (VersionKey k : topoKeys) {
            FinalizedEntrySpec spec = specByKey.get(k);
            StaticTypeRef versionedTarget = new StaticTypeRef(k.fullName(), k.version());
            CheckResult checkResult = StaticChecker.checkFinalizedEntry(
                    spec.entry().definition(),
                    versionedTarget,
                    memCatalog
            );
            if (finKeys.contains(k)) {
                if (!checkResult.isClean()) {
                    throw reject("state.finalized 条目 " + versionedTarget.format()
                            + " 违反静态语义规则: " + checkResult.errors());
                }
            } else {
                int v3Count = 0;
                for (CheckError err : checkResult.errors()) {
                    if ("V3".equals(err.rule())) {
                        v3Count++;
                    } else {
                        throw reject("state.corrupted_finalized 条目 " + versionedTarget.format()
                                + " 违反 S 组静态规则: " + checkResult.errors());
                    }
                }
                if (v3Count < 1) {
                    throw reject("state.corrupted_finalized 条目 " + versionedTarget.format()
                            + " 未触发任何 L1/V3 损坏");
                }
            }
        }

        String languageVersion = LanguageVersion.CURRENT.format();
        Set<String> insertedFinalKeys = new HashSet<>();
        for (VersionKey k : topoKeys) {
            FinalizedEntrySpec spec = specByKey.get(k);
            if (finKeys.contains(k)) {
                catalog.storeFinalizedEntries(conn, List.of(spec), languageVersion);
            } else {
                VersionTableOps.insertCorruptedFinalizedVersionForSeed(
                        conn,
                        spec,
                        languageVersion,
                        BUILTIN_NAMES,
                        insertedFinalKeys
                );
            }
            insertedFinalKeys.add(k.format());
        }

        List<FinalizedEntrySpec> sortedSpecs = new ArrayList<>(topoSpecs);
        sortedSpecs.sort(Comparator.comparing((FinalizedEntrySpec s) -> s.entry().fullName())
                .thenComparingInt(s -> s.entry().version()));
        ArrayNode expectedFinalized = NF.arrayNode();
        for (FinalizedEntrySpec spec : sortedSpecs) {
            expectedFinalized.add(LibraryStateExporter.finalizedEntryJson(spec));
        }

        // ---- 2. state.designs 落库（复用 LibraryStateSeeder） ----
        ArrayNode expectedDesigns = LibraryStateSeeder.seedDesignsInTransaction(
                conn,
                designsNode,
                nextVersion,
                uKeyStrings,
                languageVersion
        );

        // ---- 3. state.allocated_ids 落库 ----
        ArrayNode expectedAllocatedIds = NF.arrayNode();
        Set<String> seenAlloc = new HashSet<>();
        long nextSeq = 0L;
        String insertIdentSql = "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (?, ?, ?)";
        if (allocatedNode != null) {
            try (PreparedStatement ps = conn.prepareStatement(insertIdentSql)) {
                for (JsonNode item : allocatedNode) {
                    if (!item.isTextual()) {
                        throw reject("state.allocated_ids 元素必须是字符串: " + item);
                    }
                    String aid = item.textValue();
                    if (!LexChars.isInstanceId(aid) || aid.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                        throw reject("state.allocated_ids 标识不合法: " + aid);
                    }
                    if (!seenAlloc.add(aid)) {
                        throw reject("state.allocated_ids 标识重复: " + aid);
                    }
                    nextSeq++;
                    ps.setLong(1, nextSeq);
                    ps.setString(2, aid);
                    ps.setString(3, IdentUsage.GENERAL.code());
                    ps.executeUpdate();
                    expectedAllocatedIds.add(aid);
                }
            }
        }

        // ---- 4. state.executions 校验与两遍落库（支持前向 superseded_by 引用） ----
        ArrayNode expectedExecutions = NF.arrayNode();
        if (executionsNode != null && !executionsNode.isEmpty()) {
            Set<String> seenExecIds = new HashSet<>();
            Map<String, Long> execRowIdByIdent = new HashMap<>();
            List<PendingSuperseded> pendingSuperseded = new ArrayList<>();
            Timestamp now = Timestamp.from(Instant.now());

            String insertExecSql = """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """;
            String insertPlanSql = """
                    INSERT INTO run_plan (execution_id, format_version, plan_json)
                    VALUES (?, ?, ?)
                    """;
            try (PreparedStatement psIdent = conn.prepareStatement(insertIdentSql);
                 PreparedStatement psExec = conn.prepareStatement(insertExecSql, Statement.RETURN_GENERATED_KEYS);
                 PreparedStatement psPlan = conn.prepareStatement(insertPlanSql)) {
                for (int idx = 0; idx < executionsNode.size(); idx++) {
                    JsonNode rx = executionsNode.get(idx);
                    if (!rx.isObject()) {
                        throw reject("state.executions[" + idx + "] 必须是对象");
                    }
                    for (Iterator<String> it = rx.fieldNames(); it.hasNext(); ) {
                        String key = it.next();
                        if (!ALLOWED_EXECUTION_KEYS.contains(key)) {
                            throw reject("state.executions[" + idx + "] 含未知键: " + key);
                        }
                    }
                    for (String reqKey : List.of("execution_id", "stage", "entry_type")) {
                        if (!rx.has(reqKey)) {
                            throw reject("state.executions[" + idx + "] 缺少必填键: " + reqKey);
                        }
                    }

                    JsonNode eidNode = rx.get("execution_id");
                    if (!eidNode.isTextual()) {
                        throw reject("state.executions[" + idx + "].execution_id 必须是字符串");
                    }
                    String eid = eidNode.textValue();
                    if (!LexChars.isInstanceId(eid) || eid.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                        throw reject("state.executions[" + idx + "].execution_id 不合法: " + eid);
                    }
                    if (!seenExecIds.add(eid)) {
                        throw reject("state.executions 存在重复 execution_id: " + eid);
                    }

                    if (rx.has("root_instance_id")) {
                        JsonNode rootNode = rx.get("root_instance_id");
                        if (!rootNode.isTextual() || !eid.equals(rootNode.textValue())) {
                            throw reject("state.executions[" + idx + "].root_instance_id 必须等于 execution_id: " + eid);
                        }
                    }

                    JsonNode stageNode = rx.get("stage");
                    if (!stageNode.isTextual()) {
                        throw reject("state.executions[" + idx + "].stage 必须是字符串");
                    }
                    String stage = stageNode.textValue();
                    if (!LexChars.isIdentifier(stage) || stage.length() > LinkRuntimeService.MAX_STAGE_LENGTH) {
                        throw reject("state.executions[" + idx + "].stage 不合法: " + stage);
                    }

                    JsonNode etNode = rx.get("entry_type");
                    if (!etNode.isTextual()) {
                        throw reject("state.executions[" + idx + "].entry_type 必须是字符串");
                    }
                    StaticTypeRef entryRef = parseVersionedStaticType(etNode.textValue(), idx);
                    if (!finKeyStrings.contains(entryRef.format())) {
                        throw reject("state.executions[" + idx + "].entry_type 在 state.finalized 中不存在: "
                                + entryRef.format());
                    }

                    ExecutionStatus status = ExecutionStatus.CREATED;
                    if (rx.has("status")) {
                        JsonNode stNode = rx.get("status");
                        if (!stNode.isTextual()) {
                            throw reject("state.executions[" + idx + "].status 必须是字符串");
                        }
                        try {
                            status = ExecutionStatus.fromLabel(stNode.textValue());
                        } catch (IllegalArgumentException ex) {
                            throw reject("state.executions[" + idx + "].status 取值不合法: " + stNode.textValue());
                        }
                    }

                    ExecutionOutcome outcome = null;
                    if (status == ExecutionStatus.ENDED) {
                        if (!rx.has("outcome") || !rx.get("outcome").isTextual()) {
                            throw reject("state.executions[" + idx + "]: 已结束状态必须给出合法 outcome");
                        }
                        try {
                            outcome = ExecutionOutcome.fromLabel(rx.get("outcome").textValue());
                        } catch (IllegalArgumentException ex) {
                            throw reject("state.executions[" + idx + "].outcome 取值不合法: "
                                    + rx.get("outcome").textValue());
                        }
                    } else if (rx.has("outcome")) {
                        throw reject("state.executions[" + idx + "]: 非已结束状态不能写 outcome");
                    }

                    String supersededBy = null;
                    if (rx.has("superseded_by")) {
                        if (status != ExecutionStatus.ENDED || outcome != ExecutionOutcome.VOIDED) {
                            throw reject("state.executions[" + idx + "]: 仅 outcome=='已作废' 时允许写 superseded_by");
                        }
                        JsonNode sbNode = rx.get("superseded_by");
                        if (!sbNode.isTextual()) {
                            throw reject("state.executions[" + idx + "].superseded_by 必须是字符串");
                        }
                        supersededBy = sbNode.textValue();
                        if (!LexChars.isInstanceId(supersededBy)
                                || supersededBy.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                            throw reject("state.executions[" + idx + "].superseded_by 标识不合法: " + supersededBy);
                        }
                        if (supersededBy.equals(eid)) {
                            throw reject("state.executions[" + idx + "].superseded_by 不能指向自身: " + eid);
                        }
                        pendingSuperseded.add(new PendingSuperseded(idx, eid, supersededBy));
                    }

                    ObjectNode canonPlan = null;
                    if (status == ExecutionStatus.CREATED) {
                        if (rx.has("plan")) {
                            throw reject("state.executions[" + idx + "]: 状态为 '已创建' 时不能携带 plan");
                        }
                    } else if (capability != null
                            && STEP_3_3_CAPABILITIES.contains(capability)
                            && (status == ExecutionStatus.PLANNED || status == ExecutionStatus.RUNNING)) {
                        if (!rx.has("plan")) {
                            throw reject("state.executions[" + idx + "]: 能力 " + capability
                                    + " 下状态为 '" + status.label() + "' 时必须提供 plan");
                        }
                    }
                    if (rx.has("plan")) {
                        try {
                            canonPlan = ExecutionPlanValidator.validate(rx.get("plan"), true);
                        } catch (PlanValidationException ex) {
                            throw reject("state.executions[" + idx + "].plan 校验不通过: " + ex.getMessage());
                        }
                        String planEntryType = canonPlan.get("entry_type").textValue();
                        if (!planEntryType.equals(entryRef.format())) {
                            throw reject("state.executions[" + idx + "].plan.entry_type ("
                                    + planEntryType + ") 与 entry_type (" + entryRef.format() + ") 不一致");
                        }
                    }

                    if (seenAlloc.add(eid)) {
                        nextSeq++;
                        psIdent.setLong(1, nextSeq);
                        psIdent.setString(2, eid);
                        psIdent.setString(3, IdentUsage.EXECUTION.code());
                        psIdent.executeUpdate();
                        expectedAllocatedIds.add(eid);
                    }

                    Long entryVersionId = LinkRuntimeService.findFinalizedVersionId(
                            conn,
                            entryRef.name(),
                            entryRef.version()
                    );
                    if (entryVersionId == null) {
                        throw new IllegalStateException("预置 entry_type 版本未落库: " + entryRef.format());
                    }

                    psExec.setString(1, eid);
                    psExec.setString(2, stage);
                    psExec.setLong(3, entryVersionId);
                    psExec.setString(4, status.code());
                    if (outcome != null) {
                        psExec.setString(5, outcome.code());
                        psExec.setTimestamp(6, now);
                    } else {
                        psExec.setNull(5, Types.VARCHAR);
                        psExec.setNull(6, Types.TIMESTAMP);
                    }
                    psExec.executeUpdate();
                    long executionRowId;
                    try (ResultSet keys = psExec.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("插入预置 run_execution 未返回主键: " + eid);
                        }
                        executionRowId = keys.getLong(1);
                        execRowIdByIdent.put(eid, executionRowId);
                    }

                    if (canonPlan != null) {
                        psPlan.setLong(1, executionRowId);
                        psPlan.setString(2, ExecutionPlanValidator.FORMAT_VERSION);
                        psPlan.setString(3, CanonicalJsonPrinter.printJsonNode(canonPlan));
                        psPlan.executeUpdate();
                    }

                    ExecutionRecord record = new ExecutionRecord(
                            eid,
                            eid,
                            stage,
                            entryRef.format(),
                            status,
                            outcome,
                            supersededBy
                    );
                    expectedExecutions.add(LinkStateExporter.toExecutionJsonWithPlan(record, canonPlan));
                }
            }

            if (!pendingSuperseded.isEmpty()) {
                try (PreparedStatement psUpdate = conn.prepareStatement(
                        "UPDATE run_execution SET superseded_by_id = ? WHERE id = ?")) {
                    for (PendingSuperseded pending : pendingSuperseded) {
                        Long supRowId = execRowIdByIdent.get(pending.supersededBy());
                        if (supRowId == null) {
                            throw reject("state.executions[" + pending.index()
                                    + "].superseded_by 指向不存在的执行: " + pending.supersededBy());
                        }
                        Long selfRowId = execRowIdByIdent.get(pending.executionId());
                        psUpdate.setLong(1, supRowId);
                        psUpdate.setLong(2, selfRowId);
                        psUpdate.executeUpdate();
                    }
                }
            }
        }

        ObjectNode expectedLibrary = NF.objectNode();
        expectedLibrary.set("finalized", expectedFinalized);
        expectedLibrary.set("designs", expectedDesigns);

        ObjectNode expectedRoot = NF.objectNode();
        expectedRoot.set("library", expectedLibrary);
        expectedRoot.set("allocated_ids", expectedAllocatedIds);
        expectedRoot.set("executions", expectedExecutions);
        return expectedRoot;
    }

    private static Set<String> loadBuiltinNames() {
        TypePackage pkg = BuiltinTypes.packageDef();
        Set<String> names = new HashSet<>();
        for (ValueTypeEntry vt : pkg.valueTypes()) {
            names.add(vt.identifier().name());
        }
        for (CompositeTypeDef ct : pkg.types()) {
            names.add(ct.identifier().format());
        }
        return Set.copyOf(names);
    }

    private static void parseFinalizedList(
            JsonNode listNode,
            String label,
            boolean isCorrupt,
            Map<VersionKey, FinalizedEntrySpec> specByKey,
            Set<VersionKey> finKeys,
            Set<String> finKeyStrings,
            Set<VersionKey> corruptKeys,
            Map<String, NavigableSet<Integer>> versionsByType
    ) {
        if (listNode == null) {
            return;
        }
        Map<String, Integer> lastVerInList = new HashMap<>();
        for (JsonNode elem : listNode) {
            if (!elem.isObject()) {
                throw reject(label + " 的元素必须是对象");
            }
            FinalizedEntrySpec spec;
            try {
                spec = FinalizedEntryReader.readEntry(CanonicalJsonPrinter.printJsonNode(elem), false);
                FinalizedEntryReader.validateStorageConstraints(spec.entry().definition());
            } catch (ModelFormatException ex) {
                throw reject(label + " 条目格式或约束不合法（" + ex.code() + "）: " + ex.getMessage());
            }
            String fullName = spec.entry().fullName();
            int version = spec.entry().version();
            Integer prevVer = lastVerInList.put(fullName, version);
            if (prevVer != null && version <= prevVer) {
                throw reject(label + " 同类型版本须按升序排列且不重复: " + fullName + "@" + version);
            }
            VersionKey key = new VersionKey(fullName, version);
            if (specByKey.put(key, spec) != null) {
                throw reject("state 已定稿版本重号: " + key.format());
            }
            versionsByType.computeIfAbsent(fullName, k -> new TreeSet<>()).add(version);
            if (isCorrupt) {
                corruptKeys.add(key);
            } else {
                finKeys.add(key);
                finKeyStrings.add(key.format());
            }
        }
    }

    private static void validateNormalFinalizedEntryRefs(
            CompositeTypeDef def,
            Set<String> builtinNames,
            Set<String> uKeyStrings,
            VersionKey ownerKey
    ) {
        Set<String> allParamIds = new HashSet<>(def.params().size());
        for (ParamDef p : def.params()) {
            allParamIds.add(p.identifier().value());
        }
        Set<String> allFieldIds = new HashSet<>(def.fields().size());
        for (FieldDef f : def.fields()) {
            allFieldIds.add(f.identifier().value());
        }

        for (ParamDef p : def.params()) {
            checkTypeRefResolvable(p.type(), builtinNames, uKeyStrings, false, ownerKey);
        }
        for (FieldDef f : def.fields()) {
            validateFieldRefTargetIfPresent(f, allParamIds, allFieldIds, ownerKey);
            if (f.refTarget() == null) {
                checkTypeRefResolvable(f.type(), builtinNames, uKeyStrings, false, ownerKey);
            }
            for (ArgumentDef arg : f.arguments()) {
                for (TypeRef lit : TypeLibraryRowMapper.extractArgValueTypeLiterals(arg.value())) {
                    checkTypeLiteralWidths(lit, ownerKey);
                    checkTypeRefResolvable(lit, builtinNames, uKeyStrings, false, ownerKey);
                }
            }
            for (CheckDef fc : f.fieldChecks()) {
                if (fc.form() == CheckForm.EXPRESSION) {
                    for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(fc.content())) {
                        checkTypeLiteralWidths(lit, ownerKey);
                        checkTypeRefResolvable(lit, builtinNames, uKeyStrings, false, ownerKey);
                    }
                }
            }
        }
        for (CheckDef tc : def.typeChecks()) {
            if (tc.form() == CheckForm.EXPRESSION) {
                for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(tc.content())) {
                    checkTypeLiteralWidths(lit, ownerKey);
                    checkTypeRefResolvable(lit, builtinNames, uKeyStrings, false, ownerKey);
                }
            }
        }
    }

    private static int countAndValidateCorruptedL1Defects(
            CompositeTypeDef def,
            Set<String> builtinNames,
            Set<String> uKeyStrings,
            VersionKey ownerKey
    ) {
        Set<String> allParamIds = new HashSet<>(def.params().size());
        for (ParamDef p : def.params()) {
            allParamIds.add(p.identifier().value());
        }
        Set<String> allFieldIds = new HashSet<>(def.fields().size());
        for (FieldDef f : def.fields()) {
            allFieldIds.add(f.identifier().value());
        }

        int defects = 0;
        for (ParamDef p : def.params()) {
            checkTypeRefResolvable(p.type(), builtinNames, uKeyStrings, true, ownerKey);
            if (p.type() instanceof StaticTypeRef s && s.version() == null) {
                defects++;
            }
        }

        for (FieldDef f : def.fields()) {
            validateFieldRefTargetIfPresent(f, allParamIds, allFieldIds, ownerKey);
            if (f.refTarget() == null) {
                checkTypeRefResolvable(f.type(), builtinNames, uKeyStrings, true, ownerKey);
                if (f.type() instanceof StaticTypeRef s && s.version() == null) {
                    defects++;
                }
            }
            for (ArgumentDef arg : f.arguments()) {
                for (TypeRef lit : TypeLibraryRowMapper.extractArgValueTypeLiterals(arg.value())) {
                    checkTypeLiteralWidths(lit, ownerKey);
                    checkTypeRefResolvable(lit, builtinNames, uKeyStrings, false, ownerKey);
                }
            }
            for (CheckDef fc : f.fieldChecks()) {
                if (fc.form() == CheckForm.EXPRESSION) {
                    for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(fc.content())) {
                        checkTypeLiteralWidths(lit, ownerKey);
                        if (!isResolvableVersionTypeRef(lit, builtinNames, uKeyStrings)) {
                            defects++;
                        }
                    }
                }
            }
        }

        for (CheckDef tc : def.typeChecks()) {
            if (tc.form() == CheckForm.EXPRESSION) {
                for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(tc.content())) {
                    checkTypeLiteralWidths(lit, ownerKey);
                    if (!isResolvableVersionTypeRef(lit, builtinNames, uKeyStrings)) {
                        defects++;
                    }
                }
            }
        }
        return defects;
    }

    private static void validateFieldRefTargetIfPresent(
            FieldDef field,
            Set<String> allParamIds,
            Set<String> allFieldIds,
            VersionKey ownerKey
    ) {
        RefTarget rt = field.refTarget();
        if (rt == null) {
            return;
        }
        if (rt.param()) {
            if (!allParamIds.contains(rt.identifier().value())) {
                throw reject("state 条目 " + ownerKey.format() + " 字段 "
                        + field.identifier().format() + " 引用不存在的参数: " + rt.format());
            }
        } else if (!allFieldIds.contains(rt.identifier().value())) {
            throw reject("state 条目 " + ownerKey.format() + " 字段 "
                    + field.identifier().format() + " 引用不存在的目标字段: " + rt.format());
        }
    }

    private static void checkTypeRefResolvable(
            TypeRef ref,
            Set<String> builtinNames,
            Set<String> uKeyStrings,
            boolean allowUnversionedStatic,
            VersionKey ownerKey
    ) {
        switch (ref) {
            case DynamicFieldTypeRef ignored -> {
            }
            case BuiltinTypeRef b -> {
                if (!builtinNames.contains(b.name())) {
                    throw reject("state 条目 " + ownerKey.format() + " 引用的内置类型不存在: " + b.format());
                }
            }
            case StaticTypeRef s -> {
                if (s.version() != null) {
                    if (!uKeyStrings.contains(s.format())) {
                        throw reject("state 条目 " + ownerKey.format() + " 引用的已定稿版本不存在: " + s.format());
                    }
                } else if (!allowUnversionedStatic) {
                    throw reject("state 条目 " + ownerKey.format() + " 不允许出现不带版本的静态类型引用: " + s.format());
                }
            }
        }
    }

    private static boolean isResolvableVersionTypeRef(
            TypeRef ref,
            Set<String> builtinNames,
            Set<String> uKeyStrings
    ) {
        return switch (ref) {
            case BuiltinTypeRef b -> builtinNames.contains(b.name());
            case StaticTypeRef s -> s.version() != null && uKeyStrings.contains(s.format());
            default -> false;
        };
    }

    private static void checkTypeLiteralWidths(TypeRef lit, VersionKey ownerKey) {
        String formatted = lit.format();
        if (formatted.length() > MAX_TYPE_LITERAL_LENGTH) {
            throw reject("state 条目 " + ownerKey.format() + " 的类型字面量超过 255 字符列宽: " + formatted);
        }
        String baseName = switch (lit) {
            case BuiltinTypeRef b -> b.name();
            case StaticTypeRef s -> s.name();
            default -> formatted;
        };
        if (baseName.length() > MAX_TYPE_LITERAL_LENGTH) {
            throw reject("state 条目 " + ownerKey.format() + " 的类型全名超过 255 字符列宽: " + baseName);
        }
    }

    private static StaticTypeRef parseVersionedStaticType(String rawText, int idx) {
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(rawText);
        } catch (LexException ex) {
            throw reject("state.executions[" + idx + "].entry_type 必须是带版本静态类型名: " + rawText);
        }
        if (parsed instanceof StaticTypeRef s && s.version() != null) {
            return s;
        }
        throw reject("state.executions[" + idx + "].entry_type 必须是带版本静态类型名: " + rawText);
    }

    private static Set<VersionKey> extractVersionedFkDeps(FinalizedEntrySpec spec, Set<VersionKey> uKeys) {
        Set<VersionKey> deps = new HashSet<>();
        CompositeTypeDef def = spec.entry().definition();

        for (ParamDef p : def.params()) {
            addIfInU(p.type(), uKeys, deps);
        }
        for (FieldDef f : def.fields()) {
            if (f.type() != null) {
                addIfInU(f.type(), uKeys, deps);
            }
            for (ArgumentDef arg : f.arguments()) {
                for (TypeRef lit : TypeLibraryRowMapper.extractArgValueTypeLiterals(arg.value())) {
                    addIfInU(lit, uKeys, deps);
                }
            }
            for (CheckDef fc : f.fieldChecks()) {
                if (fc.form() == CheckForm.EXPRESSION) {
                    for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(fc.content())) {
                        addIfInU(lit, uKeys, deps);
                    }
                }
            }
        }
        for (CheckDef tc : def.typeChecks()) {
            if (tc.form() == CheckForm.EXPRESSION) {
                for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(tc.content())) {
                    addIfInU(lit, uKeys, deps);
                }
            }
        }
        if (FinalizedEntryReader.UPGRADE_CASCADE.equals(spec.upgradeReason())) {
            for (StaticTypeRef cause : spec.causes()) {
                addIfInU(cause, uKeys, deps);
            }
        }
        return deps;
    }

    private static void addIfInU(TypeRef ref, Set<VersionKey> uKeys, Set<VersionKey> out) {
        if (ref instanceof StaticTypeRef s && s.version() != null) {
            VersionKey key = new VersionKey(s.name(), s.version());
            if (uKeys.contains(key)) {
                out.add(key);
            }
        }
    }

    private static List<VersionKey> topoSortVersions(
            Set<VersionKey> nodes,
            Map<VersionKey, Set<VersionKey>> depMap
    ) {
        TreeSet<VersionKey> remaining = new TreeSet<>(nodes);
        Set<VersionKey> done = new HashSet<>(nodes.size());
        List<VersionKey> order = new ArrayList<>(nodes.size());

        while (!remaining.isEmpty()) {
            VersionKey ready = null;
            for (VersionKey candidate : remaining) {
                Set<VersionKey> deps = depMap.getOrDefault(candidate, Set.of());
                if (done.containsAll(deps)) {
                    ready = candidate;
                    break;
                }
            }
            if (ready == null) {
                throw reject("state 已定稿版本之间存在版本级外键循环依赖: " + remaining);
            }
            remaining.remove(ready);
            done.add(ready);
            order.add(ready);
        }
        return List.copyOf(order);
    }

    private static StateRejectedException reject(String message) {
        return new StateRejectedException(message);
    }

    private record VersionKey(String fullName, int version) implements Comparable<VersionKey> {

        private static final Comparator<VersionKey> COMPARATOR =
                Comparator.comparing(VersionKey::fullName).thenComparingInt(VersionKey::version);

        String format() {
            return fullName + "@" + version;
        }

        @Override
        public int compareTo(VersionKey other) {
            return COMPARATOR.compare(this, other);
        }

        @Override
        public String toString() {
            return format();
        }
    }

    private record PendingSuperseded(int index, String executionId, String supersededBy) {
    }
}
