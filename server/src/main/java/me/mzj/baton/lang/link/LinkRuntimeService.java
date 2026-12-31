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
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 阶段 3.1–3.4 单环节执行记录、全局标识、依赖树链接校验与执行计划随执行保存核心服务（纯 JDBC，零 Spring 依赖）：
 * <ul>
 *   <li>{@link #allocateIds(int)}：独立分配全局标识；</li>
 *   <li>{@link #createExecution(String, String)}：核对已定稿入口版本，在同一写事务内分配执行标识（直接用作根实例标识）并落表；</li>
 *   <li>{@link #getExecution(String)}、{@link #queryExecutionMetadataList}、{@link #queryExecutionMetadataByIdent}、
 *       {@link #queryExecutionMetadataByIdentForUpdate}：读取执行记录与元数据；</li>
 *   <li>{@link #voidExecution(String, String)} 与 {@link #voidExecutionOnConnection}：原位作废未结束执行并可选记录取代执行标识，
 *       永久保留记录、标识与已保存计划（V9、R5、R7、G3）；</li>
 *   <li>{@link #checkLink(String)} 与 {@link #checkLinkOnConnection(Connection, StaticTypeRef)}：解析已定稿入口版本的 V2 依赖树并检查 L1、L2；</li>
 *   <li>{@link #prepareExecution(String, String)}、{@link #prepareExecutionOnConnection} 与
 *       {@link #insertPlannedExecutionOnConnection}：运行 L1/L2 校验（不通过直接返回执行未开始，不写库、零标识消耗），
 *       通过后推导执行计划并在同一写事务内写入 {@code run_ident}、{@code run_execution(status='PLANNED')}、{@code run_plan}；</li>
 *   <li>{@link #getPlan(String)} 与 {@link #queryStoredPlanSnapshotByIdent}：直接从 {@code run_plan.plan_json}
 *       原样读取并反序列化返回快照，绝不在读时按当前类型库重算（V9、R5）。</li>
 * </ul>
 */
public final class LinkRuntimeService {

    public static final int MAX_STAGE_LENGTH = 64;

    private static final DateTimeFormatter STORED_DATETIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static final ObjectMapper STRICT_PLAN_MAPPER = JsonMapper.builder(
            JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build()
    ).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private static final String SELECT_EXECUTIONS_METADATA_BASE = """
            SELECT e.ident,
                   e.stage_ident,
                   d.full_name,
                   v.version_no,
                   e.status,
                   e.outcome,
                   s.ident AS superseded_by_ident,
                   v.name AS entry_type_name,
                   p.id AS plan_row_id,
                   e.created_at,
                   e.updated_at,
                   e.ended_at
            FROM run_execution e
            JOIN type_version v ON v.id = e.entry_version_id
            JOIN type_def d ON d.id = v.type_id
            LEFT JOIN run_execution s ON s.id = e.superseded_by_id
            LEFT JOIN run_plan p ON p.execution_id = e.id
            """;

    private static final String SELECT_EXECUTIONS_METADATA_WITH_PLAN_BASE = """
            SELECT e.ident,
                   e.stage_ident,
                   d.full_name,
                   v.version_no,
                   e.status,
                   e.outcome,
                   s.ident AS superseded_by_ident,
                   v.name AS entry_type_name,
                   p.id AS plan_row_id,
                   e.created_at,
                   e.updated_at,
                   e.ended_at,
                   p.format_version,
                   p.plan_json,
                   p.created_at AS plan_created_at
            FROM run_execution e
            JOIN type_version v ON v.id = e.entry_version_id
            JOIN type_def d ON d.id = v.type_id
            LEFT JOIN run_execution s ON s.id = e.superseded_by_id
            LEFT JOIN run_plan p ON p.execution_id = e.id
            """;

    /**
     * 执行记录及列表/详情接口所需元数据行（纯 JDK record；时间字段按库中 {@code DATETIME} 字面值截断到秒原样格式化）。
     */
    public record ExecutionMetadataRow(
            ExecutionRecord record,
            String entryTypeName,
            boolean hasPlan,
            String createdAt,
            String updatedAt,
            String endedAt
    ) {
        public ExecutionMetadataRow {
            Objects.requireNonNull(record, "record");
            Objects.requireNonNull(entryTypeName, "entryTypeName");
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(updatedAt, "updatedAt");
            if (record.status() == ExecutionStatus.ENDED) {
                if (endedAt == null) {
                    throw new IllegalArgumentException("ENDED 状态必须包含非空 endedAt");
                }
            } else if (endedAt != null) {
                throw new IllegalArgumentException("非 ENDED 状态 endedAt 必须为 null: " + endedAt);
            }
        }
    }

    /**
     * 从 {@code run_plan} 原样读取的计划快照及所属执行元数据（纯 JDK record，严格落实 V9、R5）。
     */
    public record StoredPlanSnapshotRow(
            ExecutionMetadataRow executionMeta,
            String formatVersion,
            String planCreatedAt,
            ObjectNode plan,
            String rawPlanJson
    ) {
        public StoredPlanSnapshotRow {
            Objects.requireNonNull(executionMeta, "executionMeta");
            Objects.requireNonNull(formatVersion, "formatVersion");
            Objects.requireNonNull(planCreatedAt, "planCreatedAt");
            Objects.requireNonNull(plan, "plan");
            Objects.requireNonNull(rawPlanJson, "rawPlanJson");
            plan = plan.deepCopy();
        }

        @Override
        public ObjectNode plan() {
            return plan.deepCopy();
        }
    }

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
            insertExecutionRow(conn, execId, stage, entryVersionId, ExecutionStatus.CREATED);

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
        validateExecutionIdLexical(executionId, "执行标识词法不合法: " + executionId);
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
        validateVoidArgumentsLexical(executionId, supersededBy);
        return JdbcTransactions.write(
                dataSource,
                conn -> voidExecutionOnConnection(conn, executionId, supersededBy)
        );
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
        return JdbcTransactions.write(
                dataSource,
                conn -> prepareExecutionOnConnection(conn, stage, targetRef)
        );
    }

    public ExecutionWithPlan getPlan(String executionId) {
        validateExecutionIdLexical(executionId, "执行标识词法不合法: " + executionId);
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return JdbcTransactions.read(dataSource, conn -> {
            StoredPlanSnapshotRow snapshot = queryStoredPlanSnapshotByIdent(conn, executionId);
            return new ExecutionWithPlan(snapshot.executionMeta().record(), snapshot.plan());
        });
    }

    // ==================== 连接级同源查询与写操作 ====================

    public static LinkCheckResult checkLinkOnConnection(Connection conn, StaticTypeRef entryRef) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(entryRef, "entryRef");
        return DependencyTreeResolver.resolveAndCheck(
                JdbcTypeCatalog.onConnection(conn).withoutDrafts(),
                entryRef
        );
    }

    public static PrepareExecutionResult prepareExecutionOnConnection(
            Connection conn,
            String stage,
            StaticTypeRef targetRef
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(targetRef, "targetRef");
        if (stage == null || !LexChars.isIdentifier(stage)) {
            throw new LinkException(LinkErrorCode.IDENTIFIER_INVALID, "环节标识词法不合法: " + stage);
        }
        if (targetRef.version() == null) {
            throw new LinkException(LinkErrorCode.NOT_FINALIZED, "入口类型必须写明定稿版本号: " + targetRef.format());
        }

        LinkCheckResult checkResult = checkLinkOnConnection(conn, targetRef);
        if (!checkResult.linked()) {
            return PrepareExecutionResult.notStarted(checkResult);
        }

        ObjectNode plan = ExecutionPlanBuilder.build(checkResult);
        String planJson = CanonicalJsonPrinter.printJsonNode(plan);
        ExecutionMetadataRow meta = insertPlannedExecutionOnConnection(conn, stage, targetRef, plan, planJson);
        return PrepareExecutionResult.planned(meta.record(), plan);
    }

    /**
     * 在同一写事务连接上将已通过链接校验与确认依据比对的计划原子写入 {@code run_ident}、
     * {@code run_execution(status='PLANNED')} 与 {@code run_plan}，并返回落库后的执行元数据行。
     */
    public static ExecutionMetadataRow insertPlannedExecutionOnConnection(
            Connection conn,
            String stage,
            StaticTypeRef targetRef,
            ObjectNode plan,
            String planJson
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(targetRef, "targetRef");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(planJson, "planJson");
        if (stage == null || !LexChars.isIdentifier(stage)) {
            throw new LinkException(LinkErrorCode.IDENTIFIER_INVALID, "环节标识词法不合法: " + stage);
        }
        if (targetRef.version() == null) {
            throw new LinkException(LinkErrorCode.NOT_FINALIZED, "入口类型必须写明定稿版本号: " + targetRef.format());
        }

        Long entryVersionId = findFinalizedVersionId(conn, targetRef.name(), targetRef.version());
        if (entryVersionId == null) {
            throw new IllegalStateException("链接已通过但未查到入口版本行: " + targetRef.format());
        }

        String execId = RunIdentAllocator.allocateOneInTransaction(conn, IdentUsage.EXECUTION);
        long executionRowId = insertExecutionRow(conn, execId, stage, entryVersionId, ExecutionStatus.PLANNED);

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

        return queryExecutionMetadataByIdent(conn, execId)
                .orElseThrow(() -> new IllegalStateException("写入后读取执行记录元数据失败: " + execId));
    }

    public static ExecutionRecord voidExecutionOnConnection(
            Connection conn,
            String executionId,
            String supersededBy
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        validateVoidArgumentsLexical(executionId, supersededBy);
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

        String updateSql = """
                UPDATE run_execution
                SET status = ?, outcome = ?, ended_at = CURRENT_TIMESTAMP, superseded_by_id = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setString(1, ExecutionStatus.ENDED.code());
            ps.setString(2, ExecutionOutcome.VOIDED.code());
            if (supersededByRowId != null) {
                ps.setLong(3, supersededByRowId);
            } else {
                ps.setNull(3, Types.BIGINT);
            }
            ps.setLong(4, targetMeta.id());
            ps.executeUpdate();
        }

        return queryExecutionByIdent(conn, executionId)
                .orElseThrow(() -> new IllegalStateException("更新后读取执行记录失败: " + executionId));
    }

    /**
     * 按执行标识查询 {@code run_execution} 不可变自增主键（未找到或长度越界时返回 {@code null}）。
     */
    public static Long findExecutionRowIdByIdent(Connection conn, String executionId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (executionId == null || executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_execution WHERE ident = ?")) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    /**
     * 在写事务内直接按主键 {@code WHERE id = ? FOR UPDATE} 排他锁定 {@code run_execution} 目标行，
     * 随后在同一连接上读取完整执行元数据。
     */
    public static Optional<ExecutionMetadataRow> lockExecutionMetadataById(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ExecutionRowIdIdentMeta locked = findExecutionRowMetaByIdForUpdate(conn, executionRowId);
        if (locked == null) {
            return Optional.empty();
        }
        return queryExecutionMetadataById(conn, executionRowId);
    }

    /**
     * 在已按主键加锁的同一写事务连接上，将处于 {@code PLANNED}（已就绪）的执行状态原子流转为 {@code RUNNING}（执行中）。
     */
    public static ExecutionRecord markExecutionRunningOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        validateExecutionIdLexical(executionId, "执行标识词法不合法: " + executionId);
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
        }

        ExecutionRowIdIdentMeta targetMeta = findExecutionRowMetaByIdForUpdate(conn, lockedExecutionRowId);
        if (targetMeta == null || !targetMeta.ident().equals(executionId)) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
        }
        if (targetMeta.status() != ExecutionStatus.PLANNED) {
            throw new IllegalStateException(
                    "仅已就绪（PLANNED）的执行记录允许流转为执行中（RUNNING），当前状态为 "
                            + targetMeta.status() + ": " + executionId
            );
        }

        String updateSql = """
                UPDATE run_execution
                SET status = ?, outcome = NULL, ended_at = NULL, superseded_by_id = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setString(1, ExecutionStatus.RUNNING.code());
            ps.setLong(2, lockedExecutionRowId);
            ps.executeUpdate();
        }

        return queryExecutionByIdent(conn, executionId)
                .orElseThrow(() -> new IllegalStateException("更新后读取执行记录失败: " + executionId));
    }

    /**
     * 在已按主键加锁的同一写事务连接上，将处于 {@code RUNNING}（执行中）的执行状态原子收口为
     * {@code ENDED / COMPLETED}（已结束 / 完成），同时写入 {@code ended_at = CURRENT_TIMESTAMP}、{@code superseded_by_id = NULL}。
     */
    public static ExecutionRecord completeExecutionOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        validateExecutionIdLexical(executionId, "执行标识词法不合法: " + executionId);
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
        }

        ExecutionRowIdIdentMeta targetMeta = findExecutionRowMetaByIdForUpdate(conn, lockedExecutionRowId);
        if (targetMeta == null || !targetMeta.ident().equals(executionId)) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
        }
        if (targetMeta.status() == ExecutionStatus.ENDED) {
            throw new LinkException(
                    LinkErrorCode.EXECUTION_ALREADY_ENDED,
                    "执行记录已处于已结束状态，不能再次标记完成: " + executionId
            );
        }
        if (targetMeta.status() != ExecutionStatus.RUNNING) {
            throw new IllegalStateException(
                    "仅执行中（RUNNING）的执行记录允许流转为已结束/完成，当前状态为 "
                            + targetMeta.status() + ": " + executionId
            );
        }

        String updateSql = """
                UPDATE run_execution
                SET status = ?, outcome = ?, ended_at = CURRENT_TIMESTAMP, superseded_by_id = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setString(1, ExecutionStatus.ENDED.code());
            ps.setString(2, ExecutionOutcome.COMPLETED.code());
            ps.setLong(3, lockedExecutionRowId);
            ps.executeUpdate();
        }

        return queryExecutionByIdent(conn, executionId)
                .orElseThrow(() -> new IllegalStateException("更新后读取执行记录失败: " + executionId));
    }

    /**
     * 在已按主键加锁的同一写事务连接上，将处于 {@code RUNNING}（执行中）的执行状态原子收口为
     * {@code ENDED / INCOMPLETE}（已结束 / 未完成），同时写入 {@code ended_at = CURRENT_TIMESTAMP}、{@code superseded_by_id = NULL}。
     */
    public static ExecutionRecord markExecutionIncompleteOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        validateExecutionIdLexical(executionId, "执行标识词法不合法: " + executionId);
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
        }

        ExecutionRowIdIdentMeta targetMeta = findExecutionRowMetaByIdForUpdate(conn, lockedExecutionRowId);
        if (targetMeta == null || !targetMeta.ident().equals(executionId)) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到目标执行记录: " + executionId);
        }
        if (targetMeta.status() == ExecutionStatus.ENDED) {
            throw new LinkException(
                    LinkErrorCode.EXECUTION_ALREADY_ENDED,
                    "执行记录已处于已结束状态，不能再次标记未完成: " + executionId
            );
        }
        if (targetMeta.status() != ExecutionStatus.RUNNING) {
            throw new IllegalStateException(
                    "仅执行中（RUNNING）的执行记录允许流转为已结束/未完成，当前状态为 "
                            + targetMeta.status() + ": " + executionId
            );
        }

        String updateSql = """
                UPDATE run_execution
                SET status = ?, outcome = ?, ended_at = CURRENT_TIMESTAMP, superseded_by_id = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND status = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setString(1, ExecutionStatus.ENDED.code());
            ps.setString(2, ExecutionOutcome.INCOMPLETE.code());
            ps.setLong(3, lockedExecutionRowId);
            ps.setString(4, ExecutionStatus.RUNNING.code());
            ps.executeUpdate();
        }

        return queryExecutionByIdent(conn, executionId)
                .orElseThrow(() -> new IllegalStateException("更新后读取执行记录失败: " + executionId));
    }

    public static List<ExecutionMetadataRow> queryExecutionMetadataList(
            Connection conn,
            ExecutionStatus statusFilter,
            boolean descendingById
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        StringBuilder sql = new StringBuilder(SELECT_EXECUTIONS_METADATA_BASE);
        if (statusFilter != null) {
            sql.append("WHERE e.status = ? ");
        }
        sql.append(descendingById ? "ORDER BY e.id DESC" : "ORDER BY e.id ASC");

        List<ExecutionMetadataRow> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            if (statusFilter != null) {
                ps.setString(1, statusFilter.code());
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapExecutionMetadataRow(rs));
                }
            }
        }
        return List.copyOf(list);
    }

    public static Optional<ExecutionMetadataRow> queryExecutionMetadataByIdent(
            Connection conn,
            String ident
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (ident == null || ident.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            return Optional.empty();
        }
        String sql = SELECT_EXECUTIONS_METADATA_BASE + "WHERE e.ident = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapExecutionMetadataRow(rs));
            }
        }
    }

    /**
     * 在写事务内先对 {@code run_execution} 目标行加 {@code FOR UPDATE} 排他行锁，再读取完整执行元数据。
     */
    public static Optional<ExecutionMetadataRow> queryExecutionMetadataByIdentForUpdate(
            Connection conn,
            String ident
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (ident == null || ident.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            return Optional.empty();
        }
        ExecutionRowMeta locked = findExecutionRowMetaForUpdate(conn, ident);
        if (locked == null) {
            return Optional.empty();
        }
        return queryExecutionMetadataByIdent(conn, ident);
    }

    public static StoredPlanSnapshotRow queryStoredPlanSnapshotByIdent(
            Connection conn,
            String ident
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        validateExecutionIdLexical(ident, "执行标识词法不合法: " + ident);
        if (ident.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + ident);
        }
        String sql = SELECT_EXECUTIONS_METADATA_WITH_PLAN_BASE + "WHERE e.ident = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + ident);
                }
                ExecutionMetadataRow meta = mapExecutionMetadataRow(rs);
                String formatVersion = rs.getString(13);
                String planJson = rs.getString(14);
                if (planJson == null) {
                    throw new LinkException(LinkErrorCode.PLAN_NOT_FOUND, "该执行尚未保存执行计划快照: " + ident);
                }
                String planCreatedAt = formatRequiredStoredDateTime(rs, 15, "run_plan.created_at");
                ObjectNode plan = parseStoredPlanJson(formatVersion, planJson, ident);
                return new StoredPlanSnapshotRow(meta, formatVersion, planCreatedAt, plan, planJson);
            }
        }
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
        return queryExecutionMetadataByIdent(conn, ident).map(ExecutionMetadataRow::record);
    }

    public static List<ExecutionRecord> queryAllExecutionsOrdered(Connection conn) throws SQLException {
        List<ExecutionMetadataRow> rows = queryExecutionMetadataList(conn, null, false);
        List<ExecutionRecord> out = new ArrayList<>(rows.size());
        for (ExecutionMetadataRow row : rows) {
            out.add(row.record());
        }
        return List.copyOf(out);
    }

    public static List<ExecutionWithPlan> queryAllExecutionsWithPlanOrdered(Connection conn) throws SQLException {
        String sql = SELECT_EXECUTIONS_METADATA_WITH_PLAN_BASE + "ORDER BY e.id ASC";
        List<ExecutionWithPlan> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ExecutionRecord record = mapExecutionRow(rs);
                String formatVersion = rs.getString(13);
                String planJson = rs.getString(14);
                ObjectNode plan = planJson == null
                        ? null
                        : parseStoredPlanJson(formatVersion, planJson, record.executionId());
                list.add(new ExecutionWithPlan(record, plan));
            }
        }
        return List.copyOf(list);
    }

    // ==================== 内部唯一 SQL / 解析 / 映射辅助 ====================

    private static long insertExecutionRow(
            Connection conn,
            String execId,
            String stage,
            long entryVersionId,
            ExecutionStatus status
    ) throws SQLException {
        String insertExecSql = """
                INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                VALUES (?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(insertExecSql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, execId);
            ps.setString(2, stage);
            ps.setLong(3, entryVersionId);
            ps.setString(4, status.code());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("插入 run_execution 未返回自增主键: " + execId);
                }
                return keys.getLong(1);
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
    }

    private static void validateExecutionIdLexical(String executionId, String message) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new LinkException(LinkErrorCode.EXECUTION_ID_INVALID, message);
        }
    }

    private static void validateVoidArgumentsLexical(String executionId, String supersededBy) {
        validateExecutionIdLexical(executionId, "执行标识词法不合法: " + executionId);
        if (supersededBy != null) {
            validateExecutionIdLexical(supersededBy, "superseded_by 执行标识词法不合法: " + supersededBy);
            if (supersededBy.equals(executionId)) {
                throw new LinkException(
                        LinkErrorCode.FORMAT_VALUE_INVALID,
                        "superseded_by 不能指向自身: " + executionId
                );
            }
        }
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
            ExecutionPlanValidator.validate(parsed, true);
            return (ObjectNode) parsed;
        } catch (JsonProcessingException | PlanValidationException ex) {
            throw new IllegalStateException("解析或校验已存储的 run_plan.plan_json 失败: " + executionId, ex);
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

    private static ExecutionMetadataRow mapExecutionMetadataRow(ResultSet rs) throws SQLException {
        ExecutionRecord record = mapExecutionRow(rs);
        String entryTypeName = rs.getString(8);
        rs.getLong(9);
        boolean hasPlan = !rs.wasNull();
        String createdAt = formatRequiredStoredDateTime(rs, 10, "run_execution.created_at");
        String updatedAt = formatRequiredStoredDateTime(rs, 11, "run_execution.updated_at");
        String endedAt = formatOptionalStoredDateTime(rs, 12);
        return new ExecutionMetadataRow(
                record,
                entryTypeName,
                hasPlan,
                createdAt,
                updatedAt,
                endedAt
        );
    }

    private static String formatRequiredStoredDateTime(ResultSet rs, int columnIndex, String colName)
            throws SQLException {
        String formatted = formatOptionalStoredDateTime(rs, columnIndex);
        if (formatted == null) {
            throw new IllegalStateException(colName + " 不能为空");
        }
        return formatted;
    }

    private static String formatOptionalStoredDateTime(ResultSet rs, int columnIndex) throws SQLException {
        LocalDateTime ldt = rs.getObject(columnIndex, LocalDateTime.class);
        if (ldt == null) {
            return null;
        }
        return ldt.truncatedTo(ChronoUnit.SECONDS).format(STORED_DATETIME_FMT);
    }

    private static Optional<ExecutionMetadataRow> queryExecutionMetadataById(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        String sql = SELECT_EXECUTIONS_METADATA_BASE + "WHERE e.id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapExecutionMetadataRow(rs));
            }
        }
    }

    private static ExecutionRowIdIdentMeta findExecutionRowMetaByIdForUpdate(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, status FROM run_execution WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionRowIdIdentMeta(
                        rs.getLong(1),
                        rs.getString(2),
                        ExecutionStatus.fromCode(rs.getString(3))
                );
            }
        }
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

    private record ExecutionRowIdIdentMeta(long id, String ident, ExecutionStatus status) {
    }
}
