package me.mzj.baton.lang.link;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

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
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 阶段 3.1–3.3 单环节执行记录、全局标识、依赖树链接校验与执行计划随执行保存核心服务（纯 JDBC，零 Spring 依赖）：
 * <ul>
 *   <li>{@link #allocateIds(int)}：独立分配全局标识；</li>
 *   <li>{@link #createExecution(String, String)}：核对已定稿入口版本，在同一写事务内分配执行标识（直接用作根实例标识）并落表；</li>
 *   <li>{@link #getExecution(String)}：按执行标识读取执行记录；</li>
 *   <li>{@link #voidExecution(String, String)}：原位作废未结束执行并可选记录取代执行标识，永久保留记录、标识与已保存计划（V9、R5、R7、G3）；</li>
 *   <li>{@link #checkLink(String)} 与 {@link #checkLinkOnConnection(Connection, StaticTypeRef)}：解析已定稿入口版本的 V2 依赖树并检查 L1、L2；</li>
 *   <li>{@link #prepareExecution(String, String)}：先运行 L1/L2 校验（不通过直接返回执行未开始，不写库、零标识消耗），通过后推导执行计划并在同一写事务内写入 {@code run_ident}、{@code run_execution(status='PLANNED')}、{@code run_plan}；</li>
 *   <li>{@link #getPlan(String)}：直接从 {@code run_plan.plan_json} 原样反序列化返回快照，绝不在读时按当前类型库重算（V9、R5）。</li>
 * </ul>
 */
public final class LinkRuntimeService {

    public static final int MAX_STAGE_LENGTH = 64;

    private static final ObjectMapper STRICT_PLAN_MAPPER = JsonMapper.builder(
            JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build()
    ).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private static final String SELECT_EXECUTIONS_BASE = """
            SELECT e.ident,
                   e.stage_ident,
                   d.full_name,
                   v.version_no,
                   e.status,
                   e.outcome,
                   s.ident AS superseded_by_ident
            FROM run_execution e
            JOIN type_version v ON v.id = e.entry_version_id
            JOIN type_def d ON d.id = v.type_id
            LEFT JOIN run_execution s ON s.id = e.superseded_by_id
            """;

    private static final String SELECT_EXECUTIONS_WITH_PLAN_BASE = """
            SELECT e.ident,
                   e.stage_ident,
                   d.full_name,
                   v.version_no,
                   e.status,
                   e.outcome,
                   s.ident AS superseded_by_ident,
                   p.format_version,
                   p.plan_json
            FROM run_execution e
            JOIN type_version v ON v.id = e.entry_version_id
            JOIN type_def d ON d.id = v.type_id
            LEFT JOIN run_execution s ON s.id = e.superseded_by_id
            LEFT JOIN run_plan p ON p.execution_id = e.id
            """;

    private final DataSource dataSource;

    public LinkRuntimeService(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    public List<String> allocateIds(int count) {
        if (count < 1 || count > RunIdentAllocator.MAX_ALLOCATE_COUNT) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "count 必须在 1.." + RunIdentAllocator.MAX_ALLOCATE_COUNT + " 之间: " + count
            );
        }
        return JdbcTransactions.write(
                dataSource,
                conn -> RunIdentAllocator.allocateInTransaction(conn, count, IdentUsage.GENERAL)
        );
    }

    public ExecutionRecord createExecution(String stage, String entryType) {
        if (stage == null || !LexChars.isIdentifier(stage)) {
            throw new LinkException(LinkErrorCode.IDENTIFIER_INVALID, "环节标识词法不合法: " + stage);
        }
        StaticTypeRef targetRef = parseVersionedStaticEntryType(entryType);

        return JdbcTransactions.write(dataSource, conn -> {
            Long entryVersionId = findFinalizedVersionId(conn, targetRef.name(), targetRef.version());
            if (entryVersionId == null) {
                throw new LinkException(
                        LinkErrorCode.VERSION_NOT_FOUND,
                        "未找到已定稿入口类型版本: " + targetRef.format()
                );
            }

            String execId = RunIdentAllocator.allocateOneInTransaction(conn, IdentUsage.EXECUTION);
            String insertSql = """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES (?, ?, ?, ?)
                    """;
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, execId);
                ps.setString(2, stage);
                ps.setLong(3, entryVersionId);
                ps.setString(4, ExecutionStatus.CREATED.code());
                ps.executeUpdate();
            } catch (SQLException ex) {
                if (DbConstraintClassifier.isValueTooLong(ex)) {
                    throw new LinkException(
                            LinkErrorCode.STORAGE_CONFLICT,
                            "执行记录字段超出数据库列宽上限",
                            ex
                    );
                }
                throw ex;
            }

            return new ExecutionRecord(
                    execId,
                    execId,
                    stage,
                    targetRef.format(),
                    ExecutionStatus.CREATED,
                    null,
                    null
            );
        });
    }

    public ExecutionRecord getExecution(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new LinkException(LinkErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + executionId);
        }
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return JdbcTransactions.read(
                dataSource,
                conn -> queryExecutionByIdent(conn, executionId)
                        .orElseThrow(() -> new LinkException(
                                LinkErrorCode.EXECUTION_NOT_FOUND,
                                "未找到执行记录: " + executionId
                        ))
        );
    }

    public ExecutionRecord voidExecution(String executionId, String supersededBy) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new LinkException(LinkErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + executionId);
        }
        if (supersededBy != null) {
            if (!LexChars.isInstanceId(supersededBy)) {
                throw new LinkException(
                        LinkErrorCode.EXECUTION_ID_INVALID,
                        "superseded_by 执行标识词法不合法: " + supersededBy
                );
            }
            if (supersededBy.equals(executionId)) {
                throw new LinkException(
                        LinkErrorCode.FORMAT_VALUE_INVALID,
                        "superseded_by 不能指向自身: " + executionId
                );
            }
        }

        return JdbcTransactions.write(dataSource, conn -> {
            if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
            }
            ExecutionRowMeta targetMeta = findExecutionRowMetaForUpdate(conn, executionId);
            if (targetMeta == null) {
                throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
            }

            Long supersededByRowId = null;
            if (supersededBy != null) {
                if (supersededBy.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                    throw new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到 superseded_by 指向的执行记录: " + supersededBy
                    );
                }
                ExecutionRowMeta supMeta = findExecutionRowMeta(conn, supersededBy);
                if (supMeta == null) {
                    throw new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到 superseded_by 指向的执行记录: " + supersededBy
                    );
                }
                supersededByRowId = supMeta.id();
            }

            if (targetMeta.status() == ExecutionStatus.ENDED) {
                throw new LinkException(
                        LinkErrorCode.EXECUTION_ALREADY_ENDED,
                        "执行记录已处于已结束状态，不能再次作废: " + executionId
                );
            }

            Timestamp now = Timestamp.from(Instant.now());
            String updateSql = """
                    UPDATE run_execution
                    SET status = ?, outcome = ?, ended_at = ?, superseded_by_id = ?, updated_at = ?
                    WHERE id = ?
                    """;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, ExecutionStatus.ENDED.code());
                ps.setString(2, ExecutionOutcome.VOIDED.code());
                ps.setTimestamp(3, now);
                if (supersededByRowId != null) {
                    ps.setLong(4, supersededByRowId);
                } else {
                    ps.setNull(4, Types.BIGINT);
                }
                ps.setTimestamp(5, now);
                ps.setLong(6, targetMeta.id());
                ps.executeUpdate();
            }

            return queryExecutionByIdent(conn, executionId)
                    .orElseThrow(() -> new IllegalStateException("更新后读取执行记录失败: " + executionId));
        });
    }

    public LinkCheckResult checkLink(String entryType) {
        StaticTypeRef targetRef = parseVersionedStaticEntryType(entryType);
        return JdbcTransactions.read(dataSource, conn -> checkLinkOnConnection(conn, targetRef));
    }

    public PrepareExecutionResult prepareExecution(String stage, String entryType) {
        if (stage == null || !LexChars.isIdentifier(stage)) {
            throw new LinkException(LinkErrorCode.IDENTIFIER_INVALID, "环节标识词法不合法: " + stage);
        }
        StaticTypeRef targetRef = parseVersionedStaticEntryType(entryType);

        return JdbcTransactions.write(dataSource, conn -> {
            LinkCheckResult checkResult = checkLinkOnConnection(conn, targetRef);
            if (!checkResult.linked()) {
                return PrepareExecutionResult.notStarted(checkResult);
            }

            ObjectNode plan = ExecutionPlanBuilder.build(checkResult);
            String planJson = CanonicalJsonPrinter.printJsonNode(plan);

            Long entryVersionId = findFinalizedVersionId(conn, targetRef.name(), targetRef.version());
            if (entryVersionId == null) {
                throw new IllegalStateException("链接已通过但未查到入口版本行: " + targetRef.format());
            }

            String execId = RunIdentAllocator.allocateOneInTransaction(conn, IdentUsage.EXECUTION);
            String insertExecSql = """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES (?, ?, ?, ?)
                    """;
            long executionRowId;
            try (PreparedStatement ps = conn.prepareStatement(insertExecSql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, execId);
                ps.setString(2, stage);
                ps.setLong(3, entryVersionId);
                ps.setString(4, ExecutionStatus.PLANNED.code());
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("插入 run_execution 未返回自增主键: " + execId);
                    }
                    executionRowId = keys.getLong(1);
                }
            } catch (SQLException ex) {
                if (DbConstraintClassifier.isValueTooLong(ex)) {
                    throw new LinkException(
                            LinkErrorCode.STORAGE_CONFLICT,
                            "执行记录字段超出数据库列宽上限",
                            ex
                    );
                }
                throw ex;
            }

            String insertPlanSql = """
                    INSERT INTO run_plan (execution_id, format_version, plan_json)
                    VALUES (?, ?, ?)
                    """;
            try (PreparedStatement ps = conn.prepareStatement(insertPlanSql)) {
                ps.setLong(1, executionRowId);
                ps.setString(2, ExecutionPlanValidator.FORMAT_VERSION);
                ps.setString(3, planJson);
                ps.executeUpdate();
            }

            ExecutionRecord record = new ExecutionRecord(
                    execId,
                    execId,
                    stage,
                    targetRef.format(),
                    ExecutionStatus.PLANNED,
                    null,
                    null
            );
            return PrepareExecutionResult.planned(record, plan);
        });
    }

    public ExecutionWithPlan getPlan(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new LinkException(LinkErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + executionId);
        }
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return JdbcTransactions.read(dataSource, conn -> {
            String sql = SELECT_EXECUTIONS_WITH_PLAN_BASE + "WHERE e.ident = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
                    }
                    ExecutionRecord record = mapExecutionRow(rs);
                    String formatVersion = rs.getString(8);
                    String planJson = rs.getString(9);
                    if (planJson == null) {
                        throw new LinkException(LinkErrorCode.PLAN_NOT_FOUND, "该执行尚未保存执行计划快照: " + executionId);
                    }
                    ObjectNode plan = parseStoredPlanJson(formatVersion, planJson, executionId);
                    return new ExecutionWithPlan(record, plan);
                }
            }
        });
    }

    public static LinkCheckResult checkLinkOnConnection(Connection conn, StaticTypeRef entryRef) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(entryRef, "entryRef");
        return DependencyTreeResolver.resolveAndCheck(
                JdbcTypeCatalog.onConnection(conn).withoutDrafts(),
                entryRef
        );
    }

    public static StaticTypeRef parseVersionedStaticEntryType(String entryType) {
        if (entryType == null) {
            throw new LinkException(LinkErrorCode.TYPE_INVALID, "入口类型不能为空");
        }
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(entryType);
        } catch (LexException ex) {
            throw new LinkException(LinkErrorCode.TYPE_INVALID, "入口类型词法不合法: " + entryType, ex);
        }
        if (parsed instanceof DynamicFieldTypeRef) {
            throw new LinkException(LinkErrorCode.TYPE_INVALID, "入口类型不能是动态类型路径: " + entryType);
        }
        if (parsed instanceof BuiltinTypeRef) {
            throw new LinkException(LinkErrorCode.TYPE_BUILTIN, "入口类型不能是内置类型: " + entryType);
        }
        StaticTypeRef staticRef = (StaticTypeRef) parsed;
        if (staticRef.version() == null) {
            throw new LinkException(LinkErrorCode.NOT_FINALIZED, "入口类型必须写明定稿版本号: " + entryType);
        }
        return staticRef;
    }

    public static Long findFinalizedVersionId(Connection conn, String fullName, int version) throws SQLException {
        String sql = """
                SELECT v.id
                FROM type_version v
                JOIN type_def d ON d.id = v.type_id
                WHERE d.full_name = ? AND v.status = ? AND v.version_no = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            ps.setInt(3, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    public static Optional<ExecutionRecord> queryExecutionByIdent(Connection conn, String ident) throws SQLException {
        String sql = SELECT_EXECUTIONS_BASE + "WHERE e.ident = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapExecutionRow(rs));
            }
        }
    }

    public static List<ExecutionRecord> queryAllExecutionsOrdered(Connection conn) throws SQLException {
        String sql = SELECT_EXECUTIONS_BASE + "ORDER BY e.id ASC";
        List<ExecutionRecord> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapExecutionRow(rs));
            }
        }
        return List.copyOf(list);
    }

    public static List<ExecutionWithPlan> queryAllExecutionsWithPlanOrdered(Connection conn) throws SQLException {
        String sql = SELECT_EXECUTIONS_WITH_PLAN_BASE + "ORDER BY e.id ASC";
        List<ExecutionWithPlan> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ExecutionRecord record = mapExecutionRow(rs);
                String formatVersion = rs.getString(8);
                String planJson = rs.getString(9);
                ObjectNode plan = planJson == null
                        ? null
                        : parseStoredPlanJson(formatVersion, planJson, record.executionId());
                list.add(new ExecutionWithPlan(record, plan));
            }
        }
        return List.copyOf(list);
    }

    private static ObjectNode parseStoredPlanJson(String formatVersion, String planJson, String executionId) {
        if (!ExecutionPlanValidator.FORMAT_VERSION.equals(formatVersion)) {
            throw new IllegalStateException(
                    "run_plan 格式版本不合法 (" + executionId + "): " + formatVersion
            );
        }
        try {
            JsonNode parsed = STRICT_PLAN_MAPPER.readTree(planJson);
            if (parsed == null || !parsed.isObject()) {
                throw new IllegalStateException("run_plan.plan_json 顶层不是 JSON 对象: " + executionId);
            }
            return (ObjectNode) parsed;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("解析已存储的 run_plan.plan_json 失败: " + executionId, ex);
        }
    }

    private static ExecutionRecord mapExecutionRow(ResultSet rs) throws SQLException {
        String ident = rs.getString(1);
        String stage = rs.getString(2);
        String fullName = rs.getString(3);
        int versionNo = rs.getInt(4);
        ExecutionStatus status = ExecutionStatus.fromCode(rs.getString(5));
        String outcomeCode = rs.getString(6);
        ExecutionOutcome outcome = outcomeCode == null ? null : ExecutionOutcome.fromCode(outcomeCode);
        String supersededBy = rs.getString(7);
        return new ExecutionRecord(
                ident,
                ident,
                stage,
                fullName + "@" + versionNo,
                status,
                outcome,
                supersededBy
        );
    }

    private static ExecutionRowMeta findExecutionRowMetaForUpdate(Connection conn, String ident) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, status FROM run_execution WHERE ident = ? FOR UPDATE")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionRowMeta(rs.getLong(1), ExecutionStatus.fromCode(rs.getString(2)));
            }
        }
    }

    private static ExecutionRowMeta findExecutionRowMeta(Connection conn, String ident) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, status FROM run_execution WHERE ident = ?")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionRowMeta(rs.getLong(1), ExecutionStatus.fromCode(rs.getString(2)));
            }
        }
    }

    private record ExecutionRowMeta(long id, ExecutionStatus status) {
    }
}
