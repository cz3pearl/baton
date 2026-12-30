package me.mzj.baton.lang.prob;

import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicIdentityTypeRef;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexErrorCode;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.PathSegment;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProblemSnapshot.FoundAtSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.JudgmentSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.ProblemStepEntry;
import me.mzj.baton.lang.prob.RecordProblemInput.FoundAtInput;
import me.mzj.baton.lang.prob.RecordProblemInput.JudgmentInput;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 步骤 4.4 问题表配置、问题记录持久化、处理经过追加与字段状态联动核心服务（纯 JDBC，零 Spring / 厂商驱动 / Web 层依赖）：
 * <ul>
 *   <li>配置查询读取 {@link ProblemHandlerRegistry} 快照，14 种问题固定按规范五、11 顺序返回；</li>
 *   <li>填写期问题仅存储 {@code instance_id + field_ident} 外键，导出与读回时沿 {@code run_instance} 父链实时机械推导位置（原则 R3）；</li>
 *   <li>{@code prob.resolve} 支持整字段与已落地列表项双粒度原子状态联动、列表字段按 {@link FieldStatus#aggregationRank()} 严格 {@code >} 保首项聚合，
 *       并在命中 {@code G4} 已完成或已作废实例时整事务回滚；</li>
 *   <li>全部写操作均先在写事务外经只读连接预查不可变 {@code run_execution.id}，进入写事务首条 SQL 直接执行
 *       {@code SELECT id, ident, stage_ident, entry_version_id FROM run_execution WHERE id = ? FOR UPDATE}，
 *       随后按 {@code run_problem -> run_instance -> run_field_state -> run_field_value} 主键升序加行锁，与 {@link InstRuntimeService} 严格同向。</li>
 * </ul>
 */
public final class ProbRuntimeService {

    public static final int MAX_EXECUTION_IDENT_LENGTH = InstRuntimeService.MAX_IDENT_LENGTH;
    public static final int MAX_FIELD_IDENT_LENGTH = 64;
    public static final int MAX_DEF_POSITION_LENGTH = 512;
    public static final int MAX_FOUND_AT_TEXT_LENGTH = 512;
    public static final int MAX_FOUND_CHECK_TEXT_LENGTH = 2000;
    public static final int MAX_EXPR_TEXT_LENGTH = 2000;
    public static final int MAX_CONCLUSION_LENGTH = 128;
    public static final int MAX_REASON_LENGTH = 2000;
    public static final int MAX_STEP_ACTION_LENGTH = 64;
    public static final int MAX_STEP_RESULT_LENGTH = 2000;
    public static final int MAX_MISSING_META_LENGTH = InstRuntimeService.MAX_MISSING_META_LENGTH;

    private static final int IN_CLAUSE_CHUNK_SIZE = 400;

    private final DataSource dataSource;
    private final ProblemHandlerRegistry<?, ?> handlerRegistry;

    public ProbRuntimeService(DataSource dataSource) {
        this(dataSource, ProblemHandlerRegistry.empty());
    }

    public ProbRuntimeService(DataSource dataSource, ProblemHandlerRegistry<?, ?> handlerRegistry) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.handlerRegistry = Objects.requireNonNull(handlerRegistry, "handlerRegistry");
    }

    public ProblemHandlerRegistry<?, ?> handlerRegistry() {
        return handlerRegistry;
    }

    // =========================================================================
    // 1. prob.table_config（无状态配置读取）
    // =========================================================================

    public List<ProblemConfigEntry> tableConfig() {
        return tableConfigAll(handlerRegistry);
    }

    public ProblemConfigEntry tableConfig(String kindLabel) {
        return tableConfigByKind(handlerRegistry, kindLabel);
    }

    public static List<ProblemConfigEntry> tableConfigAll(ProblemHandlerRegistry<?, ?> registry) {
        Objects.requireNonNull(registry, "registry");
        return registry.entries();
    }

    public static ProblemConfigEntry tableConfigByKind(ProblemHandlerRegistry<?, ?> registry, String kindLabel) {
        Objects.requireNonNull(registry, "registry");
        ProblemKind kind = ProblemKind.tryFromLabel(kindLabel)
                .orElseThrow(() -> new ProbException(
                        ProbErrorCode.PROBLEM_KIND_UNKNOWN,
                        "未知的问题种类: " + kindLabel
                ));
        return registry.entryFor(kind);
    }

    // =========================================================================
    // 2. prob.record
    // =========================================================================

    public ProblemSnapshot record(RecordProblemInput input) {
        ValidatedRecordInput parsed = validateRecordLayer2(input);

        if (input.executionId().length() > MAX_EXECUTION_IDENT_LENGTH) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + input.executionId());
        }
        Long precheckedExecRowId = precheckExecutionRowIdReadOnly(input.executionId());
        if (precheckedExecRowId == null) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + input.executionId());
        }

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接按主键排他锁定所属 run_execution
            ExecutionHeader exec = lockExecutionByIdOrNull(conn, precheckedExecRowId);
            if (exec == null) {
                throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + input.executionId());
            }
            return executeRecordLocked(conn, exec, parsed);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上登记问题记录
     *（直接在当前连接上定位实例、字段与素材，可见同事务刚新建尚未提交的实例与问题）。
     */
    public ProblemSnapshot recordOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            RecordProblemInput input
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ValidatedRecordInput parsed = validateRecordLayer2(input);
        ExecutionHeader exec = resolveLockedExecutionOnConnection(conn, lockedExecutionRowId, input.executionId());
        return executeRecordLocked(conn, exec, parsed);
    }

    private record ValidatedRecordInput(
            ProblemKind kind,
            boolean isLinkKind,
            String posText,
            InstancePosition parsedInstPos,
            List<MaterialPosition> parsedCandSources,
            FoundAtSnapshot validatedFoundAt,
            JudgmentSnapshot validatedJudgment,
            List<MaterialPosition> parsedEvidence,
            Integer causeProblemNo
    ) {
    }

    private static ValidatedRecordInput validateRecordLayer2(RecordProblemInput input) {
        Objects.requireNonNull(input, "input");

        // 第 2 层：① execution_id -> ② kind -> ③ position -> ④ candidate_sources -> ⑤ found_at -> ⑥ judgment -> ⑦ cause_problem_id
        requireExecutionIdLexical(input.executionId());
        ProblemKind kind = ProblemKind.tryFromLabel(input.kind())
                .orElseThrow(() -> new ProbException(
                        ProbErrorCode.PROBLEM_KIND_UNKNOWN,
                        "未知的问题种类: " + input.kind()
                ));
        boolean isLinkKind = kind.isLinkPhase();

        String posText = input.position();
        InstancePosition parsedInstPos = null;
        if (isLinkKind) {
            if (posText == null) {
                throw new ProbException(ProbErrorCode.DEF_POSITION_INVALID, "链接期问题定义位置不能为空");
            }
            try {
                DefPosition.parse(posText);
            } catch (LexException ex) {
                throw new ProbException(ProbErrorCode.DEF_POSITION_INVALID, "定义位置词法不合法: " + posText, ex);
            }
        } else {
            if (posText == null) {
                throw new ProbException(ProbErrorCode.INSTANCE_POSITION_INVALID, "填写期问题实例位置不能为空");
            }
            try {
                parsedInstPos = InstancePosition.parse(posText);
            } catch (LexException ex) {
                throw new ProbException(ProbErrorCode.INSTANCE_POSITION_INVALID, "实例位置词法不合法: " + posText, ex);
            }
        }

        List<MaterialPosition> parsedCandSources = List.of();
        if (input.hasCandidateSources()) {
            List<String> rawCand = input.candidateSources();
            if (rawCand == null) {
                throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "candidate_sources 必须是数组");
            }
            if (rawCand.isEmpty()) {
                throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "candidate_sources 不能为空数组");
            }
            if (isLinkKind) {
                throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "链接期问题不允许携带 candidate_sources");
            }
            parsedCandSources = parseMaterialPositions(rawCand);
        }

        FoundAtSnapshot validatedFoundAt = validateFoundAtLayer2(input.foundAt());
        JudgmentSnapshot validatedJudgment = validateJudgmentLayer2(input.judgment());
        List<MaterialPosition> parsedEvidence = validatedJudgment.evidence().isEmpty()
                ? List.of()
                : parseMaterialPositions(validatedJudgment.evidence());

        Integer causeProblemNo = null;
        if (input.hasCauseProblemId()) {
            causeProblemNo = requireProblemIdLexical(input.causeProblemId());
        }

        return new ValidatedRecordInput(
                kind,
                isLinkKind,
                posText,
                parsedInstPos,
                parsedCandSources,
                validatedFoundAt,
                validatedJudgment,
                parsedEvidence,
                causeProblemNo
        );
    }

    private static ProblemSnapshot executeRecordLocked(
            Connection conn,
            ExecutionHeader exec,
            ValidatedRecordInput parsed
    ) throws SQLException {
        ProblemKind kind = parsed.kind();
        boolean isLinkKind = parsed.isLinkKind();
        String posText = parsed.posText();
        FoundAtSnapshot validatedFoundAt = parsed.validatedFoundAt();
        JudgmentSnapshot validatedJudgment = parsed.validatedJudgment();

        // 锁定本执行最新一条 run_problem（若存在）以顺序计算下一 problem_no
        int nextProblemNo = queryMaxProblemNoLockingByPk(conn, exec.rowId()) + 1;

        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        ExecutionLookupContext lookupCtx = loadExecutionLookupContext(conn, catalog, exec);

        // 第 3 层 ②：填写期实例位置解析与 candidate_sources 适用性
        Long targetInstanceRowId = null;
        String fieldIdent = null;
        FieldDef fieldDef = null;
        if (!isLinkKind) {
            ResolvedFillingPosition resolvedPos = lookupCtx.resolveFillingPosition(parsed.parsedInstPos());
            targetInstanceRowId = resolvedPos.targetInstanceRowId();
            fieldIdent = resolvedPos.fieldIdent();
            fieldDef = resolvedPos.fieldDef();
            if (!parsed.parsedCandSources().isEmpty() && (fieldDef == null || fieldDef.quantity() != Quantity.LIST)) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_VALUE_INVALID,
                        "candidate_sources 仅允许未带项标识的声明列表字段问题携带"
                );
            }
        }

        // 第 3 层 ③：素材文档存在性与片段边界（先 candidate_sources，后 judgment.evidence）
        List<ResolvedMaterialSlice> resolvedCandSlices = new ArrayList<>(parsed.parsedCandSources().size());
        for (MaterialPosition mp : parsed.parsedCandSources()) {
            resolvedCandSlices.add(lookupCtx.resolveMaterial(mp));
        }
        List<ResolvedMaterialSlice> resolvedEvidenceSlices = new ArrayList<>(parsed.parsedEvidence().size());
        for (MaterialPosition mp : parsed.parsedEvidence()) {
            resolvedEvidenceSlices.add(lookupCtx.resolveMaterial(mp));
        }

        // 第 3 层 ④：cause_problem_id 在本执行内存在性
        Long causeProblemRowId = null;
        if (parsed.causeProblemNo() != null) {
            causeProblemRowId = findProblemRowIdInExecution(conn, exec.rowId(), parsed.causeProblemNo());
            if (causeProblemRowId == null) {
                throw new ProbException(
                        ProbErrorCode.PROBLEM_NOT_FOUND,
                        "未找到起因问题记录: p" + parsed.causeProblemNo()
                );
            }
        }

        // 第 3 层 ⑤：全部 VARCHAR 列宽检查
        checkProblemStorageWidths(isLinkKind, posText, fieldIdent, validatedFoundAt, validatedJudgment);

        // 初始生命周期字段赋值
        ProblemHandTo initialHandTo = null;
        ProblemOutcome initialOutcome = null;
        if (isLinkKind) {
            initialHandTo = kind.defaultHandTo();
            initialOutcome = ProblemOutcome.EXECUTION_NOT_STARTED;
        } else if (kind == ProblemKind.UNDER_DISPATCHED) {
            initialHandTo = ProblemHandTo.DESIGN;
            initialOutcome = ProblemOutcome.HANDED_TO_DESIGN;
        }

        long problemRowId = insertProblemRow(
                conn,
                exec.rowId(),
                nextProblemNo,
                kind,
                isLinkKind ? ProblemPositionKind.DEF : ProblemPositionKind.INSTANCE,
                targetInstanceRowId,
                fieldIdent,
                isLinkKind ? posText : null,
                validatedFoundAt,
                validatedJudgment,
                causeProblemRowId,
                initialHandTo,
                initialOutcome
        );
        insertProblemMaterials(conn, problemRowId, ProblemMaterialRole.CANDIDATE_SOURCE, resolvedCandSlices);
        insertProblemMaterials(conn, problemRowId, ProblemMaterialRole.JUDGMENT_EVIDENCE, resolvedEvidenceSlices);

        return loadSingleProblemSnapshot(conn, exec, lookupCtx.instancesById, problemRowId);
    }

    // =========================================================================
    // 3. prob.append_step
    // =========================================================================

    public ProblemSnapshot appendStep(String executionId, String problemId, String action, String result) {
        int problemNo = validateAppendStepLayer2(executionId, problemId, action, result);

        if (executionId.length() > MAX_EXECUTION_IDENT_LENGTH) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        Long precheckedExecRowId = precheckExecutionRowIdReadOnly(executionId);
        if (precheckedExecRowId == null) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接按主键排他锁定所属 run_execution
            ExecutionHeader exec = lockExecutionByIdOrNull(conn, precheckedExecRowId);
            if (exec == null) {
                throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            return executeAppendStepLocked(conn, exec, problemNo, action, result);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上为未结问题追加一条处理步骤。
     */
    public ProblemSnapshot appendStepOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId,
            String problemId,
            String action,
            String result
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        int problemNo = validateAppendStepLayer2(executionId, problemId, action, result);
        ExecutionHeader exec = resolveLockedExecutionOnConnection(conn, lockedExecutionRowId, executionId);
        return executeAppendStepLocked(conn, exec, problemNo, action, result);
    }

    private static int validateAppendStepLayer2(
            String executionId,
            String problemId,
            String action,
            String result
    ) {
        // 第 2 层：① execution_id -> ② problem_id -> ③ action、result
        requireExecutionIdLexical(executionId);
        int problemNo = requireProblemIdLexical(problemId);
        if (!InstRuntimeService.isPlainTextValid(action, false)
                || !InstRuntimeService.isPlainTextValid(result, false)) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "append_step 的 action 与 result 必须为合法普通文本"
            );
        }
        return problemNo;
    }

    private static ProblemSnapshot executeAppendStepLocked(
            Connection conn,
            ExecutionHeader exec,
            int problemNo,
            String action,
            String result
    ) throws SQLException {
        Long problemRowId = findProblemRowIdInExecution(conn, exec.rowId(), problemNo);
        if (problemRowId == null) {
            throw new ProbException(ProbErrorCode.PROBLEM_NOT_FOUND, "本执行中未找到问题记录: p" + problemNo);
        }

        LockedProblemHeader prob = lockProblemById(conn, problemRowId);
        if (prob.outcome() != null) {
            throw new ProbException(
                    ProbErrorCode.PROBLEM_ALREADY_RESOLVED,
                    "已得出终局结局的问题不能继续追加处理步骤: p" + problemNo
            );
        }

        if (action.length() > MAX_STEP_ACTION_LENGTH || result.length() > MAX_STEP_RESULT_LENGTH) {
            throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "处理步骤 action 或 result 超过列宽上限");
        }

        int nextStepNo = queryMaxStepNoLockingByPk(conn, problemRowId) + 1;
        insertProblemStepRow(conn, problemRowId, nextStepNo, action, result);

        Map<Long, LookupInstanceRow> instancesById = loadLookupInstancesMap(conn, exec.rowId());
        return loadSingleProblemSnapshot(conn, exec, instancesById, problemRowId);
    }

    // =========================================================================
    // 4. prob.resolve
    // =========================================================================

    public ResolveProblemResult resolve(ResolveProblemInput input) {
        ValidatedResolveInput parsed = validateResolveLayer2(input);

        if (input.executionId().length() > MAX_EXECUTION_IDENT_LENGTH) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + input.executionId());
        }
        Long precheckedExecRowId = precheckExecutionRowIdReadOnly(input.executionId());
        if (precheckedExecRowId == null) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + input.executionId());
        }

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接按主键排他锁定所属 run_execution
            ExecutionHeader exec = lockExecutionByIdOrNull(conn, precheckedExecRowId);
            if (exec == null) {
                throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + input.executionId());
            }
            return executeResolveLocked(conn, exec, input, parsed);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上流转/交出问题并原子联动目标字段状态。
     */
    public ResolveProblemResult resolveOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            ResolveProblemInput input
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ValidatedResolveInput parsed = validateResolveLayer2(input);
        ExecutionHeader exec = resolveLockedExecutionOnConnection(conn, lockedExecutionRowId, input.executionId());
        return executeResolveLocked(conn, exec, input, parsed);
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上，为本轮新生成的根问题回填 {@code cause_problem_id}
     *（步骤 6.2/6.3 回答触发子树重新生成后结构槽位一对一问题结算因果串联，严格同向按 {@code run_problem.id} 升序加锁）。
     */
    public ProblemSnapshot linkCauseProblemOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId,
            String problemId,
            String causeProblemId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        requireExecutionIdLexical(executionId);
        int problemNo = requireProblemIdLexical(problemId);
        int causeProblemNo = requireProblemIdLexical(causeProblemId);
        if (problemNo == causeProblemNo) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "cause_problem_id 不能指向问题自身: " + problemId
            );
        }

        ExecutionHeader exec = resolveLockedExecutionOnConnection(conn, lockedExecutionRowId, executionId);
        Long problemRowId = findProblemRowIdInExecution(conn, exec.rowId(), problemNo);
        if (problemRowId == null) {
            throw new ProbException(ProbErrorCode.PROBLEM_NOT_FOUND, "本执行中未找到问题记录: " + problemId);
        }
        Long causeRowId = findProblemRowIdInExecution(conn, exec.rowId(), causeProblemNo);
        if (causeRowId == null) {
            throw new ProbException(ProbErrorCode.PROBLEM_NOT_FOUND, "本执行中未找到原因问题记录: " + causeProblemId);
        }

        long firstLockId = Math.min(problemRowId, causeRowId);
        long secondLockId = Math.max(problemRowId, causeRowId);
        lockProblemById(conn, firstLockId);
        lockProblemById(conn, secondLockId);

        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE run_problem SET cause_problem_id = ? WHERE id = ? AND execution_id = ?"
        )) {
            ps.setLong(1, causeRowId);
            ps.setLong(2, problemRowId);
            ps.setLong(3, exec.rowId());
            int updated = ps.executeUpdate();
            if (updated != 1) {
                throw new IllegalStateException("更新 run_problem.cause_problem_id 未命中目标行: " + problemId);
            }
        }

        Map<Long, LookupInstanceRow> instancesById = loadLookupInstancesMap(conn, exec.rowId());
        return loadSingleProblemSnapshot(conn, exec, instancesById, problemRowId);
    }

    private record ValidatedResolveInput(
            int problemNo,
            ProblemResolveAction action,
            boolean hasInv,
            List<InstancePosition> parsedInvolved
    ) {
    }

    private static ValidatedResolveInput validateResolveLayer2(ResolveProblemInput input) {
        Objects.requireNonNull(input, "input");

        // 第 2 层：① execution_id -> ② problem_id -> ③ action -> ④ involved_fields -> ⑤ provided_by/provide_when -> ⑥ 静态动作配对
        requireExecutionIdLexical(input.executionId());
        int problemNo = requireProblemIdLexical(input.problemId());
        ProblemResolveAction action = ProblemResolveAction.tryFromLabel(input.action())
                .orElseThrow(() -> new ProbException(
                        ProbErrorCode.FORMAT_VALUE_INVALID,
                        "不支持的流转动作: " + input.action()
                ));

        boolean hasInv = input.hasInvolvedFields();
        List<InstancePosition> parsedInvolved = List.of();
        if (hasInv) {
            List<String> rawInv = input.involvedFields();
            if (rawInv == null || rawInv.isEmpty()) {
                throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "involved_fields 必须是非空数组");
            }
            List<InstancePosition> parsed = new ArrayList<>(rawInv.size());
            for (String pStr : rawInv) {
                if (pStr == null) {
                    throw new ProbException(ProbErrorCode.INSTANCE_POSITION_INVALID, "involved_fields 元素不能为空");
                }
                try {
                    parsed.add(InstancePosition.parse(pStr));
                } catch (LexException ex) {
                    throw new ProbException(
                            ProbErrorCode.INSTANCE_POSITION_INVALID,
                            "involved_fields 实例位置词法不合法: " + pStr,
                            ex
                    );
                }
            }
            Set<String> uniqueCheck = new HashSet<>(rawInv);
            if (uniqueCheck.size() != rawInv.size()) {
                throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "involved_fields 存在重复位置");
            }
            for (InstancePosition ip : parsed) {
                if (ip.path().isEmpty()) {
                    throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "involved_fields 不能指向根实例本身");
                }
            }
            parsedInvolved = List.copyOf(parsed);
        }

        if (input.hasProvidedBy() && !InstRuntimeService.isPlainTextValid(input.providedBy(), false)) {
            throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "provided_by 必须为合法普通文本");
        }
        if (input.hasProvideWhen() && !InstRuntimeService.isPlainTextValid(input.provideWhen(), false)) {
            throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "provide_when 必须为合法普通文本");
        }

        // 第 2 层 ⑥：静态动作配对检查
        if (action != ProblemResolveAction.MARK_MISSING_TEMP
                && (input.hasProvidedBy() || input.hasProvideWhen())) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "非 '记为暂缺' 动作不能携带 provided_by 或 provide_when"
            );
        }
        if (action == ProblemResolveAction.MARK_MISSING_TEMP
                && !(input.hasProvidedBy() && input.hasProvideWhen())) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "'记为暂缺' 动作必须同时提供 provided_by 与 provide_when"
            );
        }
        if ((action == ProblemResolveAction.RESOLVE_AUTO
                || action == ProblemResolveAction.CONVERT_TO_OTHER
                || action == ProblemResolveAction.RESOLVE_USER)
                && hasInv) {
            throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, action.label() + " 动作不能携带 involved_fields");
        }
        if ((action == ProblemResolveAction.HAND_TO_USER || action == ProblemResolveAction.MARK_MISSING_TEMP)
                && !hasInv) {
            throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, action.label() + " 动作必须提供 involved_fields");
        }

        return new ValidatedResolveInput(problemNo, action, hasInv, parsedInvolved);
    }

    private static ResolveProblemResult executeResolveLocked(
            Connection conn,
            ExecutionHeader exec,
            ResolveProblemInput input,
            ValidatedResolveInput parsed
    ) throws SQLException {
        int problemNo = parsed.problemNo();
        ProblemResolveAction action = parsed.action();
        boolean hasInv = parsed.hasInv();
        List<InstancePosition> finalParsedInvolved = parsed.parsedInvolved();

        Long problemRowId = findProblemRowIdInExecution(conn, exec.rowId(), problemNo);
        if (problemRowId == null) {
            throw new ProbException(ProbErrorCode.PROBLEM_NOT_FOUND, "本执行中未找到问题记录: p" + problemNo);
        }

        // 锁序 ①：锁定目标 run_problem 行
        LockedProblemHeader prob = lockProblemById(conn, problemRowId);
        if (prob.outcome() != null) {
            throw new ProbException(
                    ProbErrorCode.PROBLEM_ALREADY_RESOLVED,
                    "问题已得出终局结局，不能再次完结或流转: p" + problemNo
            );
        }

        // 第 3 层 ④：生命周期与阻塞属性流转校验（PROBLEM_TRANSITION_INVALID）
        ProblemKind probKind = prob.kind();
        ProblemHandTo curHandTo = prob.handTo();
        ProblemHandTo newHandTo;
        ProblemOutcome newOutcome;
        FieldStatus targetFieldStatus = null;

        switch (action) {
            case RESOLVE_AUTO -> {
                if (curHandTo != null) {
                    throw new ProbException(ProbErrorCode.PROBLEM_TRANSITION_INVALID, "已交出的问题不能自动解决");
                }
                newHandTo = null;
                newOutcome = ProblemOutcome.RESOLVED_AUTO;
            }
            case CONVERT_TO_OTHER -> {
                if (probKind != ProblemKind.DEFINITION_FAILED || curHandTo != null) {
                    throw new ProbException(
                            ProbErrorCode.PROBLEM_TRANSITION_INVALID,
                            "仅未交出的 '定义失败' 问题允许转为其他问题"
                    );
                }
                newHandTo = null;
                newOutcome = ProblemOutcome.CONVERTED;
            }
            case HAND_TO_USER -> {
                if (probKind.defaultHandTo() != ProblemHandTo.USER || curHandTo != null) {
                    throw new ProbException(
                            ProbErrorCode.PROBLEM_TRANSITION_INVALID,
                            "当前问题配置去向或状态不允许交给用户"
                    );
                }
                newHandTo = ProblemHandTo.USER;
                newOutcome = null;
                targetFieldStatus = FieldStatus.AWAITING_GUIDE;
            }
            case RESOLVE_USER -> {
                if (curHandTo != ProblemHandTo.USER) {
                    throw new ProbException(
                            ProbErrorCode.PROBLEM_TRANSITION_INVALID,
                            "仅已交给用户且未结的问题允许用户补充解决"
                    );
                }
                newHandTo = ProblemHandTo.USER;
                newOutcome = ProblemOutcome.RESOLVED_USER;
            }
            case MARK_MISSING_TEMP -> {
                if (curHandTo != ProblemHandTo.USER) {
                    throw new ProbException(
                            ProbErrorCode.PROBLEM_TRANSITION_INVALID,
                            "仅已交给用户且未结的问题允许记为暂缺"
                    );
                }
                newHandTo = ProblemHandTo.USER;
                newOutcome = ProblemOutcome.MISSING_TEMP;
                targetFieldStatus = FieldStatus.MISSING_TEMP;
            }
            case HAND_TO_DESIGN -> {
                if (probKind.defaultHandTo() != ProblemHandTo.DESIGN || curHandTo != null) {
                    throw new ProbException(
                            ProbErrorCode.PROBLEM_TRANSITION_INVALID,
                            "当前问题配置去向或状态不允许交给设计"
                    );
                }
                if (probKind.blocksField()) {
                    if (!hasInv) {
                        throw new ProbException(
                                ProbErrorCode.PROBLEM_TRANSITION_INVALID,
                                "阻塞字段的交给设计问题必须提供 involved_fields"
                        );
                    }
                    targetFieldStatus = FieldStatus.BLOCKED;
                } else if (hasInv) {
                    throw new ProbException(
                            ProbErrorCode.PROBLEM_TRANSITION_INVALID,
                            "不阻塞字段的问题交给设计时不能携带 involved_fields"
                    );
                }
                newHandTo = ProblemHandTo.DESIGN;
                newOutcome = ProblemOutcome.HANDED_TO_DESIGN;
            }
            default -> throw new IllegalStateException("未处理的流转动作: " + action);
        }

        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        ResolveFieldContext fieldCtx = null;
        List<ResolvedInvolvedTarget> resolvedTargets = List.of();

        if (!finalParsedInvolved.isEmpty()) {
            fieldCtx = loadResolveFieldContext(conn, catalog, exec);
            // 按 run_instance -> run_field_state -> run_field_value 主键升序加锁（锁序 ② -> ③ -> ④）
            lockCandidateFieldTargetsInPkOrder(conn, fieldCtx, finalParsedInvolved);

            Map<HostFieldKey, TargetMode> seenFieldModes = new HashMap<>();
            resolvedTargets = new ArrayList<>(finalParsedInvolved.size());
            for (InstancePosition ip : finalParsedInvolved) {
                resolvedTargets.add(resolveInvolvedTargetInExec(fieldCtx, ip, seenFieldModes));
            }
        }

        // 第 3 层 ⑥：列宽校验
        if (action == ProblemResolveAction.MARK_MISSING_TEMP) {
            if (input.providedBy().length() > MAX_MISSING_META_LENGTH
                    || input.provideWhen().length() > MAX_MISSING_META_LENGTH) {
                throw new ProbException(
                        ProbErrorCode.STORAGE_CONFLICT,
                        "暂缺提供人或提供时间超过 255 列宽上限"
                );
            }
        }

        // 原子更新 run_problem
        updateProblemLifecycle(conn, problemRowId, newHandTo, newOutcome);

        // 原子联动更新 run_field_state 与 run_field_value，并按 (hostInst.rowId ASC, fieldSeq ASC) 汇总
        List<FieldStateSummary> updatedFields = new ArrayList<>();
        if (targetFieldStatus != null && fieldCtx != null) {
            String problemIdent = "p" + problemNo;
            Long blockedProbRowId = targetFieldStatus == FieldStatus.BLOCKED ? problemRowId : null;
            String blockedProbIdent = targetFieldStatus == FieldStatus.BLOCKED ? problemIdent : null;
            String pby = targetFieldStatus == FieldStatus.MISSING_TEMP ? input.providedBy() : null;
            String pwhen = targetFieldStatus == FieldStatus.MISSING_TEMP ? input.provideWhen() : null;

            TreeMap<HostFieldOrderKey, MutableFieldState> touchedFields = new TreeMap<>();
            for (ResolvedInvolvedTarget tgt : resolvedTargets) {
                LookupInstanceRow hostInst = tgt.hostInst();
                MutableFieldState fState = hostInst.fieldsByIdent.get(tgt.fieldIdent());
                if (tgt.mode() == TargetMode.FIELD) {
                    fState.status = targetFieldStatus;
                    fState.blockedByProblemRowId = blockedProbRowId;
                    fState.blockedByProblemIdent = blockedProbIdent;
                    fState.providedBy = pby;
                    fState.provideWhen = pwhen;
                    for (MutableFieldValue fv : fState.values) {
                        fv.itemStatus = targetFieldStatus;
                        fv.blockedByProblemRowId = blockedProbRowId;
                        fv.blockedByProblemIdent = blockedProbIdent;
                        fv.providedBy = pby;
                        fv.provideWhen = pwhen;
                    }
                    updateFieldStateLinkage(conn, fState.rowId, targetFieldStatus, blockedProbRowId, pby, pwhen);
                    if (!fState.values.isEmpty()) {
                        updateAllFieldValuesLinkage(
                                conn,
                                fState.rowId,
                                targetFieldStatus,
                                blockedProbRowId,
                                pby,
                                pwhen
                        );
                    }
                } else {
                    for (MutableFieldValue fv : fState.values) {
                        if (Objects.equals(fv.listItemRowId, tgt.itemRowId())) {
                            fv.itemStatus = targetFieldStatus;
                            fv.blockedByProblemRowId = blockedProbRowId;
                            fv.blockedByProblemIdent = blockedProbIdent;
                            fv.providedBy = pby;
                            fv.provideWhen = pwhen;
                            updateSingleFieldValueLinkage(
                                    conn,
                                    fv.rowId,
                                    targetFieldStatus,
                                    blockedProbRowId,
                                    pby,
                                    pwhen
                            );
                            break;
                        }
                    }
                    MutableFieldValue aggItem = null;
                    for (MutableFieldValue fv : fState.values) {
                        if (aggItem == null
                                || fv.itemStatus.aggregationRank() > aggItem.itemStatus.aggregationRank()) {
                            aggItem = fv;
                        }
                    }
                    FieldStatus aggStatus = aggItem.itemStatus;
                    Long aggBlockedRowId = aggStatus == FieldStatus.BLOCKED ? aggItem.blockedByProblemRowId : null;
                    String aggBlockedIdent = aggStatus == FieldStatus.BLOCKED ? aggItem.blockedByProblemIdent : null;
                    String aggPby = aggStatus == FieldStatus.MISSING_TEMP ? aggItem.providedBy : null;
                    String aggPwhen = aggStatus == FieldStatus.MISSING_TEMP ? aggItem.provideWhen : null;

                    fState.status = aggStatus;
                    fState.blockedByProblemRowId = aggBlockedRowId;
                    fState.blockedByProblemIdent = aggBlockedIdent;
                    fState.providedBy = aggPby;
                    fState.provideWhen = aggPwhen;
                    updateFieldStateLinkage(conn, fState.rowId, aggStatus, aggBlockedRowId, aggPby, aggPwhen);
                }
                touchedFields.put(new HostFieldOrderKey(hostInst.rowId, fState.fieldSeq), fState);
            }

            for (MutableFieldState fs : touchedFields.values()) {
                LookupInstanceRow host = fieldCtx.instancesById.get(fs.instanceRowId);
                String hostPos = deriveLookupInstancePosition(host, fieldCtx.instancesById, exec.stageIdent());
                updatedFields.add(new FieldStateSummary(
                        host.ident,
                        fs.fieldIdent,
                        hostPos + "/" + fs.fieldIdent,
                        fs.status,
                        fs.blockedByProblemIdent,
                        fs.providedBy,
                        fs.provideWhen
                ));
            }
        }

        Map<Long, LookupInstanceRow> instancesById = fieldCtx != null
                ? fieldCtx.instancesById
                : loadLookupInstancesMap(conn, exec.rowId());
        ProblemSnapshot updatedProblem = loadSingleProblemSnapshot(conn, exec, instancesById, problemRowId);
        return new ResolveProblemResult(updatedProblem, updatedFields);
    }

    // =========================================================================
    // 5. prob.get、prob.list 与全库有序问题快照导出
    // =========================================================================

    public ProblemSnapshot get(String executionId, String problemId) {
        // 第 2 层：① execution_id -> ② problem_id
        requireExecutionIdLexical(executionId);
        int problemNo = requireProblemIdLexical(problemId);

        if (executionId.length() > MAX_EXECUTION_IDENT_LENGTH) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.read(dataSource, conn -> {
            ExecutionHeader exec = findExecutionByIdent(conn, executionId);
            if (exec == null) {
                throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            Long problemRowId = findProblemRowIdInExecution(conn, exec.rowId(), problemNo);
            if (problemRowId == null) {
                throw new ProbException(ProbErrorCode.PROBLEM_NOT_FOUND, "本执行中未找到问题记录: p" + problemNo);
            }
            Map<Long, LookupInstanceRow> instancesById = loadLookupInstancesMap(conn, exec.rowId());
            return loadSingleProblemSnapshot(conn, exec, instancesById, problemRowId);
        });
    }

    public List<ProblemSnapshot> list(String executionId) {
        // 第 2 层：execution_id
        requireExecutionIdLexical(executionId);

        if (executionId.length() > MAX_EXECUTION_IDENT_LENGTH) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.read(dataSource, conn -> {
            ExecutionHeader exec = findExecutionByIdent(conn, executionId);
            if (exec == null) {
                throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            Map<Long, LookupInstanceRow> instancesById = loadLookupInstancesMap(conn, exec.rowId());
            return loadProblemsOfExecutionOrdered(conn, exec, instancesById);
        });
    }

    /**
     * 按 {@code run_problem.problem_no ASC} 顺序读取指定执行下的全部问题快照。
     */
    public static List<ProblemSnapshot> queryProblemSnapshotsOfExecutionOrdered(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ExecutionHeader exec = findExecutionHeaderById(conn, executionRowId);
        if (exec == null) {
            return List.of();
        }
        Map<Long, LookupInstanceRow> instancesById = loadLookupInstancesMap(conn, exec.rowId());
        return loadProblemsOfExecutionOrdered(conn, exec, instancesById);
    }

    /**
     * 按 {@code (run_execution.id ASC, run_problem.problem_no ASC)} 顺序读取全库问题快照（供状态导出器复用）。
     */
    public static List<ProblemSnapshot> queryAllProblemSnapshotsOrdered(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Map<Long, ExecutionHeader> execById = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ExecutionHeader eh = new ExecutionHeader(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getLong(4)
                );
                execById.put(eh.rowId(), eh);
            }
        }
        if (execById.isEmpty()) {
            return List.of();
        }

        List<RawProblemRow> rawProblems = queryRawProblems(
                conn,
                """
                SELECT p.id, p.execution_id, p.problem_no, p.kind, p.position_kind,
                       p.instance_id, p.field_ident, p.def_position_text,
                       p.found_at_kind, p.found_at_text, p.found_check_text,
                       p.judgment_kind, p.expr_text, p.expr_result, p.conclusion, p.reason,
                       p.cause_problem_id, cp.execution_id AS cause_exec_id, cp.problem_no AS cause_no,
                       p.hand_to, p.outcome
                FROM run_problem p
                LEFT JOIN run_problem cp ON cp.id = p.cause_problem_id
                ORDER BY p.execution_id ASC, p.problem_no ASC
                """,
                null
        );
        if (rawProblems.isEmpty()) {
            return List.of();
        }

        Set<Long> execIdsNeedingInstances = new LinkedHashSet<>();
        for (RawProblemRow rp : rawProblems) {
            if (rp.positionKind == ProblemPositionKind.INSTANCE) {
                execIdsNeedingInstances.add(rp.executionRowId);
            }
        }
        Map<Long, Map<Long, LookupInstanceRow>> instancesByExec = new HashMap<>();
        for (Long execId : execIdsNeedingInstances) {
            instancesByExec.put(execId, loadLookupInstancesMap(conn, execId));
        }

        return assembleProblemSnapshots(conn, rawProblems, execById, instancesByExec);
    }

    // =========================================================================
    // 6. 公共词法/句法/列宽/执行内位置解析工具（供状态预置器与能力适配器共用）
    // =========================================================================

    public static void requireExecutionIdLexical(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new ProbException(ProbErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + executionId);
        }
    }

    public static Integer tryParseProblemId(String problemId) {
        if (problemId == null || problemId.length() < 2 || problemId.charAt(0) != 'p') {
            return null;
        }
        try {
            return LexChars.parsePositiveInt(problemId.substring(1), LexErrorCode.IDENTIFIER_INVALID);
        } catch (LexException ex) {
            return null;
        }
    }

    public static int requireProblemIdLexical(String problemId) {
        Integer parsed = tryParseProblemId(problemId);
        if (parsed == null) {
            throw new ProbException(ProbErrorCode.PROBLEM_ID_INVALID, "问题标识词法不合法: " + problemId);
        }
        return parsed;
    }

    public static MaterialPosition parseSingleMaterialPosition(String pos) {
        if (pos == null) {
            throw new ProbException(ProbErrorCode.MATERIAL_POSITION_INVALID, "素材位置不能为空");
        }
        try {
            return MaterialPosition.parse(pos);
        } catch (LexException ex) {
            throw new ProbException(ProbErrorCode.MATERIAL_POSITION_INVALID, "素材位置词法不合法: " + pos, ex);
        }
    }

    public static List<MaterialPosition> parseMaterialPositions(List<String> positions) {
        List<MaterialPosition> out = new ArrayList<>(positions.size());
        for (String pos : positions) {
            out.add(parseSingleMaterialPosition(pos));
        }
        return out;
    }

    public static FoundAtSnapshot validateFoundAtLayer2(FoundAtInput fa) {
        if (fa == null) {
            throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "found_at 必须是非空对象");
        }
        if (fa.kind() == null) {
            throw new ProbException(ProbErrorCode.FORMAT_KEY_MISSING, "found_at 缺少 kind");
        }
        ProblemFoundAtKind fKind = ProblemFoundAtKind.tryFromLabel(fa.kind())
                .orElseThrow(() -> new ProbException(
                        ProbErrorCode.FORMAT_VALUE_INVALID,
                        "found_at.kind 取值不合法: " + fa.kind()
                ));

        if (fKind == ProblemFoundAtKind.CHECK) {
            if (fa.hasName() || !fa.hasPosition()) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                        "found_at 校验分支必须包含 position 且不能包含 name"
                );
            }
            if (fa.position() == null) {
                throw new ProbException(ProbErrorCode.DEF_POSITION_INVALID, "found_at.position 必须是字符串");
            }
            DefPosition dp;
            try {
                dp = DefPosition.parse(fa.position());
            } catch (LexException ex) {
                throw new ProbException(
                        ProbErrorCode.DEF_POSITION_INVALID,
                        "found_at.position 定义位置词法不合法: " + fa.position(),
                        ex
                );
            }
            DefMember member = dp.member();
            if (member == null
                    || (!(member instanceof DefMember.TypeCheck) && !(member instanceof DefMember.FieldCheck))) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_VALUE_INVALID,
                        "found_at.position 必须指向 #类型校验n 或 #字段/字段校验n: " + fa.position()
                );
            }
            DefTargetType targetType = dp.type();
            if (targetType instanceof BuiltinTypeRef) {
                if (fa.hasCheckText()) {
                    throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "内置类型校验不能携带 check_text");
                }
            } else if (targetType instanceof StaticTypeRef sr) {
                if (sr.version() == null || fa.hasCheckText()) {
                    throw new ProbException(
                            ProbErrorCode.FORMAT_VALUE_INVALID,
                            "静态类型校验必须携带 @版本 且不能携带 check_text"
                    );
                }
            } else if (targetType instanceof DynamicIdentityTypeRef) {
                if (!fa.hasCheckText() || !InstRuntimeService.isPlainTextValid(fa.checkText(), true)) {
                    throw new ProbException(
                            ProbErrorCode.FORMAT_VALUE_INVALID,
                            "动态类型 dyn/ 校验必须携带合法的 check_text"
                    );
                }
            }
            return FoundAtSnapshot.check(fa.position(), fa.hasCheckText() ? fa.checkText() : null);
        }

        // fKind == VERIFICATION
        if (fa.hasPosition() || fa.hasCheckText() || !fa.hasName()) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                    "found_at 核验分支必须仅包含 kind 与 name"
            );
        }
        if (fa.name() == null || !ProblemVerificationName.isValidLabel(fa.name())) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "found_at.name 不在 14 项核验白名单中: " + fa.name()
            );
        }
        return FoundAtSnapshot.verification(fa.name());
    }

    public static JudgmentSnapshot validateJudgmentLayer2(JudgmentInput jg) {
        if (jg == null) {
            throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "judgment 必须是非空对象");
        }
        if (jg.hasEvidence() && (jg.evidence() == null || jg.evidence().isEmpty())) {
            throw new ProbException(ProbErrorCode.FORMAT_STRUCTURE_INVALID, "judgment.evidence 必须是非空数组");
        }
        if (jg.kind() == null) {
            throw new ProbException(ProbErrorCode.FORMAT_KEY_MISSING, "judgment 缺少 kind");
        }
        ProblemJudgmentKind jKind = ProblemJudgmentKind.tryFromLabel(jg.kind())
                .orElseThrow(() -> new ProbException(
                        ProbErrorCode.FORMAT_VALUE_INVALID,
                        "judgment.kind 取值不合法: " + jg.kind()
                ));

        if (jKind == ProblemJudgmentKind.SYSTEM_EXPR) {
            if (!jg.hasExpression()
                    || !jg.hasResult()
                    || jg.hasConclusion()
                    || jg.hasEvidence()
                    || jg.hasReason()) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                        "judgment 系统计算分支键集合必须精确为 {kind, expression, result}"
                );
            }
            if (jg.expression() == null) {
                throw new ProbException(ProbErrorCode.FORMAT_VALUE_INVALID, "judgment.expression 必须是字符串");
            }
            try {
                ExpressionParser.parse(jg.expression());
            } catch (SyntaxException ex) {
                throw new ProbException(
                        ProbErrorCode.EXPRESSION_INVALID,
                        "judgment.expression 表达式句法不合法: " + jg.expression(),
                        ex
                );
            }
            ProblemExprResult exprResult = ProblemExprResult.tryFromLabel(jg.result())
                    .orElseThrow(() -> new ProbException(
                            ProbErrorCode.FORMAT_VALUE_INVALID,
                            "judgment.result 取值不合法: " + jg.result()
                    ));
            return JudgmentSnapshot.systemExpr(jg.expression(), exprResult);
        }

        // jKind == AI_OR_MECHANICAL
        if (jg.hasExpression() || jg.hasResult() || !jg.hasConclusion() || !jg.hasReason()) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_STRUCTURE_INVALID,
                    "judgment 判断分支必须包含 conclusion、reason 且不能包含 expression 或 result"
            );
        }
        if (!InstRuntimeService.isPlainTextValid(jg.conclusion(), false)
                || !InstRuntimeService.isPlainTextValid(jg.reason(), false)) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "judgment.conclusion 与 reason 必须为合法普通文本"
            );
        }
        List<String> normalizedEvidence = new ArrayList<>();
        if (jg.hasEvidence()) {
            for (String ev : jg.evidence()) {
                MaterialPosition mp = parseSingleMaterialPosition(ev);
                normalizedEvidence.add(mp.format());
            }
        }
        return JudgmentSnapshot.aiOrMechanical(jg.conclusion(), normalizedEvidence, jg.reason());
    }

    public static void checkProblemStorageWidths(
            boolean isLinkKind,
            String posText,
            String fieldIdent,
            FoundAtSnapshot fa,
            JudgmentSnapshot jg
    ) {
        if (isLinkKind) {
            if (posText.length() > MAX_DEF_POSITION_LENGTH) {
                throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "def_position_text 超过 512 列宽上限");
            }
        } else if (fieldIdent != null && fieldIdent.length() > MAX_FIELD_IDENT_LENGTH) {
            throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "field_ident 超过 64 列宽上限");
        }

        String faText = fa.kind() == ProblemFoundAtKind.CHECK ? fa.position() : fa.name();
        if (faText.length() > MAX_FOUND_AT_TEXT_LENGTH) {
            throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "found_at_text 超过 512 列宽上限");
        }
        if (fa.checkText() != null && fa.checkText().length() > MAX_FOUND_CHECK_TEXT_LENGTH) {
            throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "found_check_text 超过 2000 列宽上限");
        }

        if (jg.kind() == ProblemJudgmentKind.SYSTEM_EXPR) {
            if (jg.expression().length() > MAX_EXPR_TEXT_LENGTH) {
                throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "expr_text 超过 2000 列宽上限");
            }
        } else {
            if (jg.conclusion().length() > MAX_CONCLUSION_LENGTH
                    || jg.reason().length() > MAX_REASON_LENGTH) {
                throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "conclusion 或 reason 超过列宽上限");
            }
        }
    }

    public record ResolvedFillingPosition(
            long targetInstanceRowId,
            String canonicalPosition,
            String fieldIdent,
            FieldDef fieldDef
    ) {
    }

    public record ResolvedMaterialSlice(
            long docRowId,
            Integer start,
            Integer end,
            String canonicalPosition
    ) {
    }

    public static final class ExecutionLookupContext {
        private final ExecutionHeader exec;
        private final Map<Long, LookupInstanceRow> instancesById;
        private final Map<String, LookupInstanceRow> instancesByIdent;
        private final Map<Long, CompositeTypeDef> typeDefByVersionId;
        private final Map<Integer, MaterialDocMeta> docByNo;

        private ExecutionLookupContext(
                ExecutionHeader exec,
                Map<Long, LookupInstanceRow> instancesById,
                Map<String, LookupInstanceRow> instancesByIdent,
                Map<Long, CompositeTypeDef> typeDefByVersionId,
                Map<Integer, MaterialDocMeta> docByNo
        ) {
            this.exec = exec;
            this.instancesById = instancesById;
            this.instancesByIdent = instancesByIdent;
            this.typeDefByVersionId = typeDefByVersionId;
            this.docByNo = docByNo;
        }

        public ResolvedFillingPosition resolveFillingPosition(InstancePosition parsed) {
            if (!parsed.stage().equals(exec.stageIdent())) {
                throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "实例位置环节标识与执行不一致");
            }
            LookupInstanceRow cur = findCompositeByIdent(parsed.root());
            if (cur == null || cur.parentRowId != null) {
                throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "未找到根实例: " + parsed.root());
            }
            List<PathSegment> path = parsed.path();
            if (path.isEmpty()) {
                return new ResolvedFillingPosition(
                        cur.rowId,
                        deriveLookupInstancePosition(cur, instancesById, exec.stageIdent()),
                        null,
                        null
                );
            }
            for (int i = 0; i < path.size() - 1; i++) {
                PathSegment seg = path.get(i);
                if (cur.nodeKind != InstanceNodeKind.COMPOSITE) {
                    throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "中间节点不是复合实例");
                }
                LookupInstanceRow nxt = findAnyByIdent(seg.id());
                if (nxt == null
                        || !Objects.equals(nxt.parentRowId, cur.rowId)
                        || !seg.field().equals(nxt.parentFieldIdent)) {
                    throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "路径实例节点不存在或父链不匹配");
                }
                cur = nxt;
            }
            PathSegment last = path.get(path.size() - 1);
            if (cur.nodeKind != InstanceNodeKind.COMPOSITE) {
                throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "宿主节点不是复合实例");
            }
            if (last.hasId()) {
                LookupInstanceRow nxt = findAnyByIdent(last.id());
                if (nxt == null
                        || !Objects.equals(nxt.parentRowId, cur.rowId)
                        || !last.field().equals(nxt.parentFieldIdent)) {
                    throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "末段实例或列表项不存在");
                }
                return new ResolvedFillingPosition(
                        nxt.rowId,
                        deriveLookupInstancePosition(nxt, instancesById, exec.stageIdent()),
                        null,
                        null
                );
            }
            CompositeTypeDef hostTypeDef = typeDefByVersionId.get(cur.typeVersionId);
            FieldDef fDef = findDeclaredField(hostTypeDef, last.field());
            if (fDef == null) {
                throw new ProbException(ProbErrorCode.FIELD_NOT_DECLARED, "字段未在宿主类型中声明: " + last.field());
            }
            String hostPos = deriveLookupInstancePosition(cur, instancesById, exec.stageIdent());
            return new ResolvedFillingPosition(
                    cur.rowId,
                    hostPos + "/" + last.field(),
                    last.field(),
                    fDef
            );
        }

        public ResolvedMaterialSlice resolveMaterial(MaterialPosition mp) {
            MaterialDocMeta doc = docByNo.get(mp.doc());
            if (doc == null) {
                throw new ProbException(
                        ProbErrorCode.MATERIAL_DOC_NOT_FOUND,
                        "本执行中未找到素材文档: src/d" + mp.doc()
                );
            }
            if (mp.hasRange() && mp.end() > doc.charCount()) {
                throw new ProbException(
                        ProbErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                        "素材位置范围超出文档字符长度: " + mp.format()
                );
            }
            return new ResolvedMaterialSlice(doc.rowId(), mp.start(), mp.end(), mp.format());
        }

        private LookupInstanceRow findAnyByIdent(String ident) {
            if (ident == null || ident.length() > MAX_EXECUTION_IDENT_LENGTH) {
                return null;
            }
            return instancesByIdent.get(ident);
        }

        private LookupInstanceRow findCompositeByIdent(String ident) {
            LookupInstanceRow row = findAnyByIdent(ident);
            return row != null && row.nodeKind == InstanceNodeKind.COMPOSITE ? row : null;
        }
    }

    public static ExecutionLookupContext loadExecutionLookupContext(
            Connection conn,
            JdbcTypeCatalog catalog,
            long executionRowId,
            String executionIdent,
            String stageIdent,
            long entryVersionId
    ) throws SQLException {
        return loadExecutionLookupContext(
                conn,
                catalog,
                new ExecutionHeader(executionRowId, executionIdent, stageIdent, entryVersionId)
        );
    }

    private static ExecutionLookupContext loadExecutionLookupContext(
            Connection conn,
            JdbcTypeCatalog catalog,
            ExecutionHeader exec
    ) throws SQLException {
        Map<Long, LookupInstanceRow> instancesById = loadLookupInstancesMap(conn, exec.rowId());
        Map<String, LookupInstanceRow> instancesByIdent = new HashMap<>(instancesById.size());
        Set<Long> versionIds = new LinkedHashSet<>();
        for (LookupInstanceRow row : instancesById.values()) {
            instancesByIdent.put(row.ident, row);
            if (row.nodeKind == InstanceNodeKind.COMPOSITE && row.typeVersionId != null) {
                versionIds.add(row.typeVersionId);
            }
        }
        Map<Long, CompositeTypeDef> typeDefByVersionId = new HashMap<>(versionIds.size());
        for (Long verId : versionIds) {
            typeDefByVersionId.put(verId, loadCompositeTypeDef(conn, catalog, verId));
        }
        Map<Integer, MaterialDocMeta> docByNo = loadMaterialDocsOfExecution(conn, exec.rowId());
        return new ExecutionLookupContext(exec, instancesById, instancesByIdent, typeDefByVersionId, docByNo);
    }

    // =========================================================================
    // 7. prob.resolve 内部加锁与目标核对
    // =========================================================================

    private static ResolveFieldContext loadResolveFieldContext(
            Connection conn,
            JdbcTypeCatalog catalog,
            ExecutionHeader exec
    ) throws SQLException {
        Map<Long, LookupInstanceRow> instancesById = loadLookupInstancesMap(conn, exec.rowId());
        Map<String, LookupInstanceRow> instancesByIdent = new HashMap<>(instancesById.size());
        List<Long> compositeIds = new ArrayList<>();
        Set<Long> versionIds = new LinkedHashSet<>();
        for (LookupInstanceRow row : instancesById.values()) {
            instancesByIdent.put(row.ident, row);
            if (row.nodeKind == InstanceNodeKind.COMPOSITE) {
                compositeIds.add(row.rowId);
                if (row.typeVersionId != null) {
                    versionIds.add(row.typeVersionId);
                }
            }
        }

        Map<Long, CompositeTypeDef> typeDefByVersionId = new HashMap<>(versionIds.size());
        for (Long verId : versionIds) {
            typeDefByVersionId.put(verId, loadCompositeTypeDef(conn, catalog, verId));
        }

        // 先加载本执行已有问题的 problem_no 映射（供非空 blocked_by_problem_id 聚合保留）
        Map<Long, String> problemIdentById = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, problem_no FROM run_problem WHERE execution_id = ?")) {
            ps.setLong(1, exec.rowId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    problemIdentById.put(rs.getLong(1), "p" + rs.getInt(2));
                }
            }
        }

        if (!compositeIds.isEmpty()) {
            Map<Long, MutableFieldState> fieldStateById = new LinkedHashMap<>();
            for (List<Long> chunk : chunkIds(compositeIds)) {
                String sql = "SELECT id, instance_id, field_seq, field_ident, status, "
                        + "blocked_by_problem_id, missing_provided_by, missing_provide_when "
                        + "FROM run_field_state WHERE instance_id IN (" + placeholders(chunk.size()) + ") "
                        + "ORDER BY instance_id ASC, field_seq ASC";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    bindLongList(ps, chunk);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long fsId = rs.getLong(1);
                            long instRowId = rs.getLong(2);
                            int fSeq = rs.getInt(3);
                            String fIdent = rs.getString(4);
                            FieldStatus st = FieldStatus.fromCode(rs.getString(5));
                            long rawBpId = rs.getLong(6);
                            Long bpRowId = rs.wasNull() ? null : rawBpId;
                            String bpIdent = bpRowId == null ? null : problemIdentById.get(bpRowId);
                            String pby = rs.getString(7);
                            String pwhen = rs.getString(8);

                            MutableFieldState mfs = new MutableFieldState(
                                    fsId,
                                    instRowId,
                                    fSeq,
                                    fIdent,
                                    st,
                                    bpRowId,
                                    bpIdent,
                                    pby,
                                    pwhen
                            );
                            instancesById.get(instRowId).fieldsByIdent.put(fIdent, mfs);
                            fieldStateById.put(fsId, mfs);
                        }
                    }
                }
            }

            if (!fieldStateById.isEmpty()) {
                List<Long> fsIds = new ArrayList<>(fieldStateById.keySet());
                for (List<Long> chunk : chunkIds(fsIds)) {
                    String sql = "SELECT id, field_state_id, item_seq, list_item_instance_id, item_status, "
                            + "blocked_by_problem_id, missing_provided_by, missing_provide_when "
                            + "FROM run_field_value WHERE field_state_id IN (" + placeholders(chunk.size()) + ") "
                            + "ORDER BY field_state_id ASC, item_seq ASC";
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        bindLongList(ps, chunk);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                long fvId = rs.getLong(1);
                                long fsId = rs.getLong(2);
                                int itemSeq = rs.getInt(3);
                                long rawLiId = rs.getLong(4);
                                Long listItemRowId = rs.wasNull() ? null : rawLiId;
                                FieldStatus itemSt = FieldStatus.fromCode(rs.getString(5));
                                long rawBpId = rs.getLong(6);
                                Long bpRowId = rs.wasNull() ? null : rawBpId;
                                String bpIdent = bpRowId == null ? null : problemIdentById.get(bpRowId);
                                String pby = rs.getString(7);
                                String pwhen = rs.getString(8);

                                fieldStateById.get(fsId).values.add(new MutableFieldValue(
                                        fvId,
                                        itemSeq,
                                        listItemRowId,
                                        itemSt,
                                        bpRowId,
                                        bpIdent,
                                        pby,
                                        pwhen
                                ));
                            }
                        }
                    }
                }
            }
        }

        return new ResolveFieldContext(exec, instancesById, instancesByIdent, typeDefByVersionId);
    }

    private static void lockCandidateFieldTargetsInPkOrder(
            Connection conn,
            ResolveFieldContext ctx,
            List<InstancePosition> positions
    ) throws SQLException {
        TreeSet<Long> instanceIdsToLock = new TreeSet<>();
        TreeSet<Long> fieldStateIdsToLock = new TreeSet<>();
        TreeSet<Long> fieldValueIdsToLock = new TreeSet<>();

        for (InstancePosition ip : positions) {
            if (!ip.stage().equals(ctx.exec.stageIdent())) {
                continue;
            }
            LookupInstanceRow cur = ctx.findCompositeByIdent(ip.root());
            if (cur == null || cur.parentRowId != null) {
                continue;
            }
            instanceIdsToLock.add(cur.rowId);
            List<PathSegment> path = ip.path();
            boolean reachable = true;
            for (int i = 0; i < path.size() - 1; i++) {
                PathSegment seg = path.get(i);
                if (cur.nodeKind != InstanceNodeKind.COMPOSITE) {
                    reachable = false;
                    break;
                }
                LookupInstanceRow nxt = ctx.findAnyByIdent(seg.id());
                if (nxt == null
                        || !Objects.equals(nxt.parentRowId, cur.rowId)
                        || !seg.field().equals(nxt.parentFieldIdent)) {
                    reachable = false;
                    break;
                }
                cur = nxt;
                instanceIdsToLock.add(cur.rowId);
            }
            if (!reachable || cur.nodeKind != InstanceNodeKind.COMPOSITE) {
                continue;
            }
            PathSegment last = path.get(path.size() - 1);
            if (last.hasId()) {
                LookupInstanceRow itemRow = ctx.findAnyByIdent(last.id());
                if (itemRow != null) {
                    instanceIdsToLock.add(itemRow.rowId);
                }
            }
            MutableFieldState mfs = cur.fieldsByIdent.get(last.field());
            if (mfs != null) {
                fieldStateIdsToLock.add(mfs.rowId);
                for (MutableFieldValue fv : mfs.values) {
                    fieldValueIdsToLock.add(fv.rowId);
                }
            }
        }

        // 锁序 ②：按主键升序锁定 run_instance 并刷新最新 status 与 voided
        if (!instanceIdsToLock.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status, voided FROM run_instance WHERE id = ? FOR UPDATE")) {
                for (Long instId : instanceIdsToLock) {
                    ps.setLong(1, instId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            LookupInstanceRow row = ctx.instancesById.get(instId);
                            row.status = InstanceStatus.fromCode(rs.getString(1));
                            row.voided = rs.getInt(2) != 0;
                        }
                    }
                }
            }
        }

        // 锁序 ③：按主键升序锁定 run_field_state
        for (Long fsId : fieldStateIdsToLock) {
            lockRowByPkForUpdate(conn, "run_field_state", fsId);
        }

        // 锁序 ④：按主键升序锁定 run_field_value
        for (Long fvId : fieldValueIdsToLock) {
            lockRowByPkForUpdate(conn, "run_field_value", fvId);
        }
    }

    private static ResolvedInvolvedTarget resolveInvolvedTargetInExec(
            ResolveFieldContext ctx,
            InstancePosition p,
            Map<HostFieldKey, TargetMode> seenFieldModes
    ) {
        if (!p.stage().equals(ctx.exec.stageIdent())) {
            throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "involved_fields 环节标识与执行不一致");
        }
        LookupInstanceRow cur = ctx.findCompositeByIdent(p.root());
        if (cur == null || cur.parentRowId != null) {
            throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "未找到根实例: " + p.root());
        }

        List<PathSegment> path = p.path();
        for (int i = 0; i < path.size() - 1; i++) {
            PathSegment seg = path.get(i);
            if (cur.nodeKind != InstanceNodeKind.COMPOSITE) {
                throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "路径中间节点不是复合实例");
            }
            LookupInstanceRow nxt = ctx.findAnyByIdent(seg.id());
            if (nxt == null
                    || !Objects.equals(nxt.parentRowId, cur.rowId)
                    || !seg.field().equals(nxt.parentFieldIdent)) {
                throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "路径中间实例不存在或父链不匹配");
            }
            cur = nxt;
        }

        if (cur.nodeKind != InstanceNodeKind.COMPOSITE) {
            throw new ProbException(ProbErrorCode.INSTANCE_NOT_FOUND, "宿主节点不是复合实例");
        }
        LookupInstanceRow hostInst = cur;
        PathSegment last = path.get(path.size() - 1);
        String fid = last.field();
        CompositeTypeDef hostTypeDef = ctx.typeDefByVersionId.get(hostInst.typeVersionId);
        int fIdx = findDeclaredFieldIndex(hostTypeDef, fid);

        if (!last.hasId()) {
            // 分支 A（整字段粒度）：INSTANCE_IMMUTABLE -> FIELD_NOT_DECLARED -> FORMAT_VALUE_INVALID
            if (hostInst.status == InstanceStatus.COMPLETED || hostInst.voided) {
                throw new ProbException(
                        ProbErrorCode.INSTANCE_IMMUTABLE,
                        "已完成或已作废的实例不能联动修改字段状态（G4）: " + hostInst.ident
                );
            }
            if (fIdx < 0) {
                throw new ProbException(ProbErrorCode.FIELD_NOT_DECLARED, "字段未在宿主类型中声明: " + fid);
            }
            HostFieldKey fKey = new HostFieldKey(hostInst.rowId, fid);
            if (seenFieldModes.get(fKey) == TargetMode.ITEM) {
                throw new ProbException(
                        ProbErrorCode.FORMAT_VALUE_INVALID,
                        "同一列表字段禁止在同一次 resolve 中混传整字段与单列表项位置: " + fid
                );
            }
            seenFieldModes.put(fKey, TargetMode.FIELD);
            return new ResolvedInvolvedTarget(TargetMode.FIELD, hostInst, fid, null);
        }

        // 分支 B（列表项粒度）：列表项存在性（INSTANCE_NOT_FOUND） -> 宿主 G4（INSTANCE_IMMUTABLE）
        //                      -> 字段未声明（FIELD_NOT_DECLARED） -> 非列表字段带 [id] 或混传（FORMAT_VALUE_INVALID）
        String itemId = last.id();
        LookupInstanceRow itemRow = null;
        if (fIdx >= 0 && hostTypeDef.fields().get(fIdx).quantity() == Quantity.LIST) {
            itemRow = ctx.findAnyByIdent(itemId);
            MutableFieldState fState = hostInst.fieldsByIdent.get(fid);
            boolean landed = false;
            if (itemRow != null && fState != null) {
                for (MutableFieldValue fv : fState.values) {
                    if (Objects.equals(fv.listItemRowId, itemRow.rowId)) {
                        landed = true;
                        break;
                    }
                }
            }
            if (itemRow == null
                    || !Objects.equals(itemRow.parentRowId, hostInst.rowId)
                    || !fid.equals(itemRow.parentFieldIdent)
                    || itemRow.voided
                    || !landed) {
                throw new ProbException(
                        ProbErrorCode.INSTANCE_NOT_FOUND,
                        "未找到已落地未作废的列表项: " + itemId
                );
            }
        }
        if (hostInst.status == InstanceStatus.COMPLETED || hostInst.voided) {
            throw new ProbException(
                    ProbErrorCode.INSTANCE_IMMUTABLE,
                    "已完成或已作废的实例不能联动修改列表项状态（G4）: " + hostInst.ident
            );
        }
        if (fIdx < 0) {
            throw new ProbException(ProbErrorCode.FIELD_NOT_DECLARED, "字段未在宿主类型中声明: " + fid);
        }
        if (hostTypeDef.fields().get(fIdx).quantity() != Quantity.LIST) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "非列表字段位置不能携带项标识: " + fid + "[" + itemId + "]"
            );
        }
        HostFieldKey fKey = new HostFieldKey(hostInst.rowId, fid);
        if (seenFieldModes.get(fKey) == TargetMode.FIELD) {
            throw new ProbException(
                    ProbErrorCode.FORMAT_VALUE_INVALID,
                    "同一列表字段禁止在同一次 resolve 中混传整字段与单列表项位置: " + fid
            );
        }
        seenFieldModes.put(fKey, TargetMode.ITEM);
        return new ResolvedInvolvedTarget(TargetMode.ITEM, hostInst, fid, itemRow.rowId);
    }

    // =========================================================================
    // 8. 底层 SQL 读写、加锁与快照组装辅助方法
    // =========================================================================

    private Long precheckExecutionRowIdReadOnly(String executionIdent) {
        return JdbcTransactions.read(dataSource, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_execution WHERE ident = ?")) {
                ps.setString(1, executionIdent);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : null;
                }
            }
        });
    }

    private static ExecutionHeader resolveLockedExecutionOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId
    ) throws SQLException {
        if (executionId.length() > MAX_EXECUTION_IDENT_LENGTH) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        ExecutionHeader exec = findExecutionHeaderById(conn, lockedExecutionRowId);
        if (exec == null || !exec.ident().equals(executionId)) {
            throw new ProbException(ProbErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return exec;
    }

    private static ExecutionHeader findExecutionHeaderById(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution WHERE id = ?")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionHeader(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4));
            }
        }
    }

    private static ExecutionHeader lockExecutionByIdOrNull(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionHeader(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4));
            }
        }
    }

    private static ExecutionHeader findExecutionByIdent(Connection conn, String executionIdent) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution WHERE ident = ?")) {
            ps.setString(1, executionIdent);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionHeader(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4));
            }
        }
    }

    private static Long findProblemRowIdInExecution(Connection conn, long executionRowId, int problemNo)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_problem WHERE execution_id = ? AND problem_no = ?")) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, problemNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static LockedProblemHeader lockProblemById(Connection conn, long problemRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, problem_no, kind, hand_to, outcome FROM run_problem WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, problemRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到 run_problem.id=" + problemRowId);
                }
                ProblemKind kind = ProblemKind.fromCode(rs.getString(3));
                String rawHandTo = rs.getString(4);
                ProblemHandTo handTo = rawHandTo == null ? null : ProblemHandTo.fromCode(rawHandTo);
                String rawOutcome = rs.getString(5);
                ProblemOutcome outcome = rawOutcome == null ? null : ProblemOutcome.fromCode(rawOutcome);
                return new LockedProblemHeader(rs.getLong(1), rs.getInt(2), kind, handTo, outcome);
            }
        }
    }

    private static int queryMaxProblemNoLockingByPk(Connection conn, long executionRowId) throws SQLException {
        long latestRowId;
        int latestNo;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, problem_no FROM run_problem WHERE execution_id = ? ORDER BY problem_no DESC LIMIT 1")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return 0;
                }
                latestRowId = rs.getLong(1);
                latestNo = rs.getInt(2);
            }
        }
        lockRowByPkForUpdate(conn, "run_problem", latestRowId);
        return latestNo;
    }

    private static int queryMaxStepNoLockingByPk(Connection conn, long problemRowId) throws SQLException {
        long latestRowId;
        int latestStepNo;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, step_no FROM run_problem_step WHERE problem_id = ? ORDER BY step_no DESC LIMIT 1")) {
            ps.setLong(1, problemRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return 0;
                }
                latestRowId = rs.getLong(1);
                latestStepNo = rs.getInt(2);
            }
        }
        lockRowByPkForUpdate(conn, "run_problem_step", latestRowId);
        return latestStepNo;
    }

    private static void lockRowByPkForUpdate(Connection conn, String tableName, long rowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM " + tableName + " WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, rowId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }

    private static long insertProblemRow(
            Connection conn,
            long executionRowId,
            int problemNo,
            ProblemKind kind,
            ProblemPositionKind positionKind,
            Long instanceRowId,
            String fieldIdent,
            String defPositionText,
            FoundAtSnapshot fa,
            JudgmentSnapshot jg,
            Long causeProblemRowId,
            ProblemHandTo handTo,
            ProblemOutcome outcome
    ) throws SQLException {
        String sql = outcome != null
                ? """
                  INSERT INTO run_problem (
                      execution_id, problem_no, kind, position_kind,
                      instance_id, field_ident, def_position_text,
                      found_at_kind, found_at_text, found_check_text,
                      judgment_kind, expr_text, expr_result, conclusion, reason,
                      cause_problem_id, hand_to, outcome, resolved_at
                  ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                  """
                : """
                  INSERT INTO run_problem (
                      execution_id, problem_no, kind, position_kind,
                      instance_id, field_ident, def_position_text,
                      found_at_kind, found_at_text, found_check_text,
                      judgment_kind, expr_text, expr_result, conclusion, reason,
                      cause_problem_id, hand_to, outcome, resolved_at
                  ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL)
                  """;
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, problemNo);
            ps.setString(3, kind.code());
            ps.setString(4, positionKind.code());
            if (instanceRowId != null) {
                ps.setLong(5, instanceRowId);
            } else {
                ps.setNull(5, Types.BIGINT);
            }
            if (fieldIdent != null) {
                ps.setString(6, fieldIdent);
            } else {
                ps.setNull(6, Types.VARCHAR);
            }
            if (defPositionText != null) {
                ps.setString(7, defPositionText);
            } else {
                ps.setNull(7, Types.VARCHAR);
            }
            ps.setString(8, fa.kind().code());
            ps.setString(9, fa.kind() == ProblemFoundAtKind.CHECK ? fa.position() : fa.name());
            if (fa.checkText() != null) {
                ps.setString(10, fa.checkText());
            } else {
                ps.setNull(10, Types.VARCHAR);
            }
            ps.setString(11, jg.kind().code());
            if (jg.kind() == ProblemJudgmentKind.SYSTEM_EXPR) {
                ps.setString(12, jg.expression());
                ps.setString(13, jg.result().label());
                ps.setNull(14, Types.VARCHAR);
                ps.setNull(15, Types.VARCHAR);
            } else {
                ps.setNull(12, Types.VARCHAR);
                ps.setNull(13, Types.VARCHAR);
                ps.setString(14, jg.conclusion());
                ps.setString(15, jg.reason());
            }
            if (causeProblemRowId != null) {
                ps.setLong(16, causeProblemRowId);
            } else {
                ps.setNull(16, Types.BIGINT);
            }
            if (handTo != null) {
                ps.setString(17, handTo.code());
            } else {
                ps.setNull(17, Types.VARCHAR);
            }
            if (outcome != null) {
                ps.setString(18, outcome.code());
            }
            executeUpdateTranslatingStorageConflict(ps);
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("插入 run_problem 未返回主键");
                }
                return keys.getLong(1);
            }
        }
    }

    private static void insertProblemMaterials(
            Connection conn,
            long problemRowId,
            ProblemMaterialRole role,
            List<ResolvedMaterialSlice> slices
    ) throws SQLException {
        if (slices.isEmpty()) {
            return;
        }
        String sql = """
                INSERT INTO run_problem_material (
                    problem_id, role, seq, material_doc_id, start_pos, end_pos
                ) VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < slices.size(); i++) {
                ResolvedMaterialSlice slice = slices.get(i);
                ps.setLong(1, problemRowId);
                ps.setString(2, role.code());
                ps.setInt(3, i + 1);
                ps.setLong(4, slice.docRowId());
                if (slice.start() != null) {
                    ps.setInt(5, slice.start());
                    ps.setInt(6, slice.end());
                } else {
                    ps.setNull(5, Types.INTEGER);
                    ps.setNull(6, Types.INTEGER);
                }
                executeUpdateTranslatingStorageConflict(ps);
            }
        }
    }

    private static void insertProblemStepRow(
            Connection conn,
            long problemRowId,
            int stepNo,
            String action,
            String result
    ) throws SQLException {
        String sql = """
                INSERT INTO run_problem_step (
                    problem_id, step_no, action, result
                ) VALUES (?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, problemRowId);
            ps.setInt(2, stepNo);
            ps.setString(3, action);
            ps.setString(4, result);
            executeUpdateTranslatingStorageConflict(ps);
        }
    }

    private static void updateProblemLifecycle(
            Connection conn,
            long problemRowId,
            ProblemHandTo handTo,
            ProblemOutcome outcome
    ) throws SQLException {
        if (outcome != null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE run_problem SET hand_to = ?, outcome = ?, resolved_at = CURRENT_TIMESTAMP WHERE id = ?")) {
                if (handTo != null) {
                    ps.setString(1, handTo.code());
                } else {
                    ps.setNull(1, Types.VARCHAR);
                }
                ps.setString(2, outcome.code());
                ps.setLong(3, problemRowId);
                executeUpdateTranslatingStorageConflict(ps);
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE run_problem SET hand_to = ?, outcome = NULL, resolved_at = NULL WHERE id = ?")) {
                if (handTo != null) {
                    ps.setString(1, handTo.code());
                } else {
                    ps.setNull(1, Types.VARCHAR);
                }
                ps.setLong(2, problemRowId);
                executeUpdateTranslatingStorageConflict(ps);
            }
        }
    }

    private static void updateFieldStateLinkage(
            Connection conn,
            long fieldStateRowId,
            FieldStatus status,
            Long blockedByProblemRowId,
            String providedBy,
            String provideWhen
    ) throws SQLException {
        String sql = """
                UPDATE run_field_state
                SET status = ?,
                    blocked_by_problem_id = ?,
                    missing_provided_by = ?,
                    missing_provide_when = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.code());
            if (blockedByProblemRowId != null) {
                ps.setLong(2, blockedByProblemRowId);
            } else {
                ps.setNull(2, Types.BIGINT);
            }
            if (providedBy != null) {
                ps.setString(3, providedBy);
                ps.setString(4, provideWhen);
            } else {
                ps.setNull(3, Types.VARCHAR);
                ps.setNull(4, Types.VARCHAR);
            }
            ps.setLong(5, fieldStateRowId);
            executeUpdateTranslatingStorageConflict(ps);
        }
    }

    private static void updateAllFieldValuesLinkage(
            Connection conn,
            long fieldStateRowId,
            FieldStatus itemStatus,
            Long blockedByProblemRowId,
            String providedBy,
            String provideWhen
    ) throws SQLException {
        String sql = """
                UPDATE run_field_value
                SET item_status = ?,
                    blocked_by_problem_id = ?,
                    missing_provided_by = ?,
                    missing_provide_when = ?
                WHERE field_state_id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, itemStatus.code());
            if (blockedByProblemRowId != null) {
                ps.setLong(2, blockedByProblemRowId);
            } else {
                ps.setNull(2, Types.BIGINT);
            }
            if (providedBy != null) {
                ps.setString(3, providedBy);
                ps.setString(4, provideWhen);
            } else {
                ps.setNull(3, Types.VARCHAR);
                ps.setNull(4, Types.VARCHAR);
            }
            ps.setLong(5, fieldStateRowId);
            executeUpdateTranslatingStorageConflict(ps);
        }
    }

    private static void updateSingleFieldValueLinkage(
            Connection conn,
            long fieldValueRowId,
            FieldStatus itemStatus,
            Long blockedByProblemRowId,
            String providedBy,
            String provideWhen
    ) throws SQLException {
        String sql = """
                UPDATE run_field_value
                SET item_status = ?,
                    blocked_by_problem_id = ?,
                    missing_provided_by = ?,
                    missing_provide_when = ?
                WHERE id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, itemStatus.code());
            if (blockedByProblemRowId != null) {
                ps.setLong(2, blockedByProblemRowId);
            } else {
                ps.setNull(2, Types.BIGINT);
            }
            if (providedBy != null) {
                ps.setString(3, providedBy);
                ps.setString(4, provideWhen);
            } else {
                ps.setNull(3, Types.VARCHAR);
                ps.setNull(4, Types.VARCHAR);
            }
            ps.setLong(5, fieldValueRowId);
            executeUpdateTranslatingStorageConflict(ps);
        }
    }

    private static void executeUpdateTranslatingStorageConflict(PreparedStatement ps) throws SQLException {
        try {
            ps.executeUpdate();
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)) {
                throw new ProbException(ProbErrorCode.STORAGE_CONFLICT, "数据库写入违反文字列宽上限", ex);
            }
            throw ex;
        }
    }

    private static ProblemSnapshot loadSingleProblemSnapshot(
            Connection conn,
            ExecutionHeader exec,
            Map<Long, LookupInstanceRow> instancesById,
            long problemRowId
    ) throws SQLException {
        List<RawProblemRow> raw = queryRawProblems(
                conn,
                """
                SELECT p.id, p.execution_id, p.problem_no, p.kind, p.position_kind,
                       p.instance_id, p.field_ident, p.def_position_text,
                       p.found_at_kind, p.found_at_text, p.found_check_text,
                       p.judgment_kind, p.expr_text, p.expr_result, p.conclusion, p.reason,
                       p.cause_problem_id, cp.execution_id AS cause_exec_id, cp.problem_no AS cause_no,
                       p.hand_to, p.outcome
                FROM run_problem p
                LEFT JOIN run_problem cp ON cp.id = p.cause_problem_id
                WHERE p.id = ?
                """,
                problemRowId
        );
        if (raw.isEmpty()) {
            throw new IllegalStateException("未能读回 run_problem.id=" + problemRowId);
        }
        List<ProblemSnapshot> list = assembleProblemSnapshots(
                conn,
                raw,
                Map.of(exec.rowId(), exec),
                Map.of(exec.rowId(), instancesById)
        );
        return list.get(0);
    }

    private static List<ProblemSnapshot> loadProblemsOfExecutionOrdered(
            Connection conn,
            ExecutionHeader exec,
            Map<Long, LookupInstanceRow> instancesById
    ) throws SQLException {
        List<RawProblemRow> raw = queryRawProblems(
                conn,
                """
                SELECT p.id, p.execution_id, p.problem_no, p.kind, p.position_kind,
                       p.instance_id, p.field_ident, p.def_position_text,
                       p.found_at_kind, p.found_at_text, p.found_check_text,
                       p.judgment_kind, p.expr_text, p.expr_result, p.conclusion, p.reason,
                       p.cause_problem_id, cp.execution_id AS cause_exec_id, cp.problem_no AS cause_no,
                       p.hand_to, p.outcome
                FROM run_problem p
                LEFT JOIN run_problem cp ON cp.id = p.cause_problem_id
                WHERE p.execution_id = ?
                ORDER BY p.problem_no ASC
                """,
                exec.rowId()
        );
        if (raw.isEmpty()) {
            return List.of();
        }
        return assembleProblemSnapshots(
                conn,
                raw,
                Map.of(exec.rowId(), exec),
                Map.of(exec.rowId(), instancesById)
        );
    }

    private static List<RawProblemRow> queryRawProblems(
            Connection conn,
            String sql,
            Long singleLongParam
    ) throws SQLException {
        List<RawProblemRow> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (singleLongParam != null) {
                ps.setLong(1, singleLongParam);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    long execRowId = rs.getLong(2);
                    int problemNo = rs.getInt(3);
                    ProblemKind kind = ProblemKind.fromCode(rs.getString(4));
                    ProblemPositionKind posKind = ProblemPositionKind.fromCode(rs.getString(5));
                    long rawInstId = rs.getLong(6);
                    Long instanceRowId = rs.wasNull() ? null : rawInstId;
                    String fieldIdent = rs.getString(7);
                    String defPosText = rs.getString(8);
                    ProblemFoundAtKind faKind = ProblemFoundAtKind.fromCode(rs.getString(9));
                    String faText = rs.getString(10);
                    String faCheckText = rs.getString(11);
                    ProblemJudgmentKind jgKind = ProblemJudgmentKind.fromCode(rs.getString(12));
                    String exprText = rs.getString(13);
                    String exprResult = rs.getString(14);
                    String conclusion = rs.getString(15);
                    String reason = rs.getString(16);
                    long rawCauseId = rs.getLong(17);
                    Long causeRowId = rs.wasNull() ? null : rawCauseId;
                    long rawCauseExecId = rs.getLong(18);
                    Long causeExecRowId = rs.wasNull() ? null : rawCauseExecId;
                    int rawCauseNo = rs.getInt(19);
                    Integer causeNo = rs.wasNull() ? null : rawCauseNo;
                    String rawHandTo = rs.getString(20);
                    ProblemHandTo handTo = rawHandTo == null ? null : ProblemHandTo.fromCode(rawHandTo);
                    String rawOutcome = rs.getString(21);
                    ProblemOutcome outcome = rawOutcome == null ? null : ProblemOutcome.fromCode(rawOutcome);

                    if (causeRowId != null && (causeNo == null || !Objects.equals(causeExecRowId, execRowId))) {
                        throw new IllegalStateException(
                                "cause_problem_id 缺失或跨执行引用: problemId=" + id + ", causeId=" + causeRowId
                        );
                    }

                    list.add(new RawProblemRow(
                            id,
                            execRowId,
                            problemNo,
                            kind,
                            posKind,
                            instanceRowId,
                            fieldIdent,
                            defPosText,
                            faKind,
                            faText,
                            faCheckText,
                            jgKind,
                            exprText,
                            exprResult,
                            conclusion,
                            reason,
                            causeNo,
                            handTo,
                            outcome
                    ));
                }
            }
        }
        return list;
    }

    private static List<ProblemSnapshot> assembleProblemSnapshots(
            Connection conn,
            List<RawProblemRow> rawProblems,
            Map<Long, ExecutionHeader> execById,
            Map<Long, Map<Long, LookupInstanceRow>> instancesByExec
    ) throws SQLException {
        List<Long> probIds = new ArrayList<>(rawProblems.size());
        Map<Long, List<String>> candSourcesByProb = new HashMap<>(rawProblems.size());
        Map<Long, List<String>> evidenceByProb = new HashMap<>(rawProblems.size());
        Map<Long, List<ProblemStepEntry>> stepsByProb = new HashMap<>(rawProblems.size());
        for (RawProblemRow rp : rawProblems) {
            probIds.add(rp.rowId);
        }

        // 加载 run_problem_material
        for (List<Long> chunk : chunkIds(probIds)) {
            String sql = """
                    SELECT pm.problem_id, pm.role, pm.seq, pm.start_pos, pm.end_pos,
                           d.execution_id, d.doc_no
                    FROM run_problem_material pm
                    JOIN run_material_doc d ON d.id = pm.material_doc_id
                    WHERE pm.problem_id IN (""" + placeholders(chunk.size()) + ") "
                    + "ORDER BY pm.problem_id ASC, pm.role ASC, pm.seq ASC";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindLongList(ps, chunk);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long pid = rs.getLong(1);
                        ProblemMaterialRole role = ProblemMaterialRole.fromCode(rs.getString(2));
                        int sPos = rs.getInt(4);
                        Integer startPos = rs.wasNull() ? null : sPos;
                        int ePos = rs.getInt(5);
                        Integer endPos = rs.wasNull() ? null : ePos;
                        int docNo = rs.getInt(7);
                        String formatted = startPos == null
                                ? "src/d" + docNo
                                : "src/d" + docNo + "/" + startPos + "~" + endPos;
                        if (role == ProblemMaterialRole.CANDIDATE_SOURCE) {
                            candSourcesByProb.computeIfAbsent(pid, k -> new ArrayList<>()).add(formatted);
                        } else {
                            evidenceByProb.computeIfAbsent(pid, k -> new ArrayList<>()).add(formatted);
                        }
                    }
                }
            }
        }

        // 加载 run_problem_step
        for (List<Long> chunk : chunkIds(probIds)) {
            String sql = "SELECT problem_id, step_no, action, result "
                    + "FROM run_problem_step WHERE problem_id IN (" + placeholders(chunk.size()) + ") "
                    + "ORDER BY problem_id ASC, step_no ASC";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindLongList(ps, chunk);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long pid = rs.getLong(1);
                        int stepNo = rs.getInt(2);
                        String act = rs.getString(3);
                        String res = rs.getString(4);
                        stepsByProb.computeIfAbsent(pid, k -> new ArrayList<>())
                                .add(new ProblemStepEntry(stepNo, act, res));
                    }
                }
            }
        }

        List<ProblemSnapshot> out = new ArrayList<>(rawProblems.size());
        for (RawProblemRow rp : rawProblems) {
            ExecutionHeader exec = execById.get(rp.executionRowId);
            if (exec == null) {
                throw new IllegalStateException("run_problem 引用了不存在的 run_execution.id=" + rp.executionRowId);
            }
            String posStr;
            if (rp.positionKind == ProblemPositionKind.DEF) {
                posStr = rp.defPositionText;
            } else {
                Map<Long, LookupInstanceRow> instMap = instancesByExec.get(rp.executionRowId);
                LookupInstanceRow instRow = instMap == null ? null : instMap.get(rp.instanceRowId);
                if (instRow == null) {
                    throw new IllegalStateException("run_problem 引用了不存在的 run_instance.id=" + rp.instanceRowId);
                }
                posStr = deriveLookupInstancePosition(instRow, instMap, exec.stageIdent());
                if (rp.fieldIdent != null) {
                    posStr = posStr + "/" + rp.fieldIdent;
                }
            }

            FoundAtSnapshot faSnap = rp.foundAtKind == ProblemFoundAtKind.CHECK
                    ? FoundAtSnapshot.check(rp.foundAtText, rp.foundCheckText)
                    : FoundAtSnapshot.verification(rp.foundAtText);

            JudgmentSnapshot jgSnap = rp.judgmentKind == ProblemJudgmentKind.SYSTEM_EXPR
                    ? JudgmentSnapshot.systemExpr(rp.exprText, ProblemExprResult.fromLabel(rp.exprResult))
                    : JudgmentSnapshot.aiOrMechanical(
                            rp.conclusion,
                            evidenceByProb.getOrDefault(rp.rowId, List.of()),
                            rp.reason
                    );

            out.add(new ProblemSnapshot(
                    "p" + rp.problemNo,
                    rp.problemNo,
                    exec.ident(),
                    rp.kind,
                    rp.positionKind,
                    posStr,
                    candSourcesByProb.getOrDefault(rp.rowId, List.of()),
                    faSnap,
                    jgSnap,
                    rp.causeProblemNo == null ? null : ("p" + rp.causeProblemNo),
                    stepsByProb.getOrDefault(rp.rowId, List.of()),
                    rp.handTo,
                    rp.outcome
            ));
        }
        return List.copyOf(out);
    }

    private static Map<Long, LookupInstanceRow> loadLookupInstancesMap(Connection conn, long executionRowId)
            throws SQLException {
        String sql = """
                SELECT id, ident, parent_instance_id, parent_field_ident, item_seq,
                       node_kind, type_version_id, status, voided
                FROM run_instance
                WHERE execution_id = ?
                ORDER BY id ASC
                """;
        Map<Long, LookupInstanceRow> byId = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long rowId = rs.getLong(1);
                    String ident = rs.getString(2);
                    long rawPid = rs.getLong(3);
                    Long parentRowId = rs.wasNull() ? null : rawPid;
                    String parentField = rs.getString(4);
                    int rawSeq = rs.getInt(5);
                    Integer itemSeq = rs.wasNull() ? null : rawSeq;
                    InstanceNodeKind nk = InstanceNodeKind.fromCode(rs.getString(6));
                    long rawTvId = rs.getLong(7);
                    Long typeVerId = rs.wasNull() ? null : rawTvId;
                    InstanceStatus st = InstanceStatus.fromCode(rs.getString(8));
                    boolean voided = rs.getInt(9) != 0;
                    byId.put(rowId, new LookupInstanceRow(
                            rowId,
                            ident,
                            parentRowId,
                            parentField,
                            itemSeq,
                            nk,
                            typeVerId,
                            st,
                            voided
                    ));
                }
            }
        }
        return byId;
    }

    private static String deriveLookupInstancePosition(
            LookupInstanceRow row,
            Map<Long, LookupInstanceRow> instancesById,
            String stageIdent
    ) {
        List<String> segments = new ArrayList<>();
        LookupInstanceRow cur = row;
        Set<Long> visited = new HashSet<>();
        while (cur.parentRowId != null) {
            if (!visited.add(cur.rowId)) {
                throw new IllegalStateException("run_instance 父链存在环: " + cur.ident);
            }
            segments.add(cur.parentFieldIdent + "[" + cur.ident + "]");
            LookupInstanceRow parent = instancesById.get(cur.parentRowId);
            if (parent == null) {
                throw new IllegalStateException("未找到父实例节点: id=" + cur.parentRowId);
            }
            cur = parent;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("inst/").append(stageIdent).append('[').append(cur.ident).append(']');
        for (int i = segments.size() - 1; i >= 0; i--) {
            sb.append('/').append(segments.get(i));
        }
        return sb.toString();
    }

    private static Map<Integer, MaterialDocMeta> loadMaterialDocsOfExecution(Connection conn, long executionRowId)
            throws SQLException {
        Map<Integer, MaterialDocMeta> byDocNo = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, doc_no, char_count FROM run_material_doc WHERE execution_id = ?")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    MaterialDocMeta meta = new MaterialDocMeta(rs.getLong(1), rs.getInt(2), rs.getInt(3));
                    byDocNo.put(meta.docNo(), meta);
                }
            }
        }
        return byDocNo;
    }

    private static CompositeTypeDef loadCompositeTypeDef(
            Connection conn,
            JdbcTypeCatalog catalog,
            long versionRowId
    ) throws SQLException {
        String sql = """
                SELECT d.full_name, v.status, v.category
                FROM type_version v
                JOIN type_def d ON d.id = v.type_id
                WHERE v.id = ?
                """;
        String fullName;
        String status;
        String category;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到 type_version.id=" + versionRowId);
                }
                fullName = rs.getString(1);
                status = rs.getString(2);
                category = rs.getString(3);
            }
        }
        if (!"COMPOSITE".equals(category)) {
            throw new IllegalStateException("实例关联的 type_version 不是复合类型: " + fullName);
        }
        if ("FINAL".equals(status)) {
            FinalizedEntrySpec spec = catalog.readFinalizedEntrySpec(versionRowId);
            return spec.entry().definition();
        }
        if ("BUILTIN".equals(status)) {
            Optional<CatalogEntry.BuiltinEntry> bOpt = catalog.findBuiltin(new BuiltinTypeRef(fullName));
            if (bOpt.isEmpty() || !(bOpt.get() instanceof CatalogEntry.BuiltinComposite bc)) {
                throw new IllegalStateException("未找到内置复合类型定义: " + fullName);
            }
            return bc.definition();
        }
        throw new IllegalStateException("实例关联了非 FINAL/BUILTIN 的 type_version 状态: " + status);
    }

    private static FieldDef findDeclaredField(CompositeTypeDef typeDef, String fieldIdent) {
        if (typeDef == null) {
            return null;
        }
        for (FieldDef f : typeDef.fields()) {
            if (f.identifier().value().equals(fieldIdent)) {
                return f;
            }
        }
        return null;
    }

    private static int findDeclaredFieldIndex(CompositeTypeDef typeDef, String fieldIdent) {
        if (typeDef == null) {
            return -1;
        }
        List<FieldDef> fields = typeDef.fields();
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).identifier().value().equals(fieldIdent)) {
                return i;
            }
        }
        return -1;
    }

    private static List<List<Long>> chunkIds(List<Long> ids) {
        if (ids.size() <= IN_CLAUSE_CHUNK_SIZE) {
            return List.of(ids);
        }
        List<List<Long>> chunks = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            chunks.add(ids.subList(i, Math.min(ids.size(), i + IN_CLAUSE_CHUNK_SIZE)));
        }
        return chunks;
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static void bindLongList(PreparedStatement ps, List<Long> ids) throws SQLException {
        for (int i = 0; i < ids.size(); i++) {
            ps.setLong(i + 1, ids.get(i));
        }
    }

    // =========================================================================
    // 9. 内部运行态数据承载结构
    // =========================================================================

    private enum TargetMode {
        FIELD,
        ITEM
    }

    private record ExecutionHeader(long rowId, String ident, String stageIdent, long entryVersionId) {
    }

    private record LockedProblemHeader(
            long rowId,
            int problemNo,
            ProblemKind kind,
            ProblemHandTo handTo,
            ProblemOutcome outcome
    ) {
    }

    private record MaterialDocMeta(long rowId, int docNo, int charCount) {
    }

    private record HostFieldKey(long hostRowId, String fieldIdent) {
    }

    private record HostFieldOrderKey(long hostRowId, int fieldSeq) implements Comparable<HostFieldOrderKey> {
        @Override
        public int compareTo(HostFieldOrderKey other) {
            int cmp = Long.compare(this.hostRowId, other.hostRowId);
            return cmp != 0 ? cmp : Integer.compare(this.fieldSeq, other.fieldSeq);
        }
    }

    private record ResolvedInvolvedTarget(
            TargetMode mode,
            LookupInstanceRow hostInst,
            String fieldIdent,
            Long itemRowId
    ) {
    }

    private record RawProblemRow(
            long rowId,
            long executionRowId,
            int problemNo,
            ProblemKind kind,
            ProblemPositionKind positionKind,
            Long instanceRowId,
            String fieldIdent,
            String defPositionText,
            ProblemFoundAtKind foundAtKind,
            String foundAtText,
            String foundCheckText,
            ProblemJudgmentKind judgmentKind,
            String exprText,
            String exprResult,
            String conclusion,
            String reason,
            Integer causeProblemNo,
            ProblemHandTo handTo,
            ProblemOutcome outcome
    ) {
    }

    private static final class LookupInstanceRow {
        private final long rowId;
        private final String ident;
        private final Long parentRowId;
        private final String parentFieldIdent;
        private final Integer itemSeq;
        private final InstanceNodeKind nodeKind;
        private final Long typeVersionId;
        private InstanceStatus status;
        private boolean voided;
        private final Map<String, MutableFieldState> fieldsByIdent = new LinkedHashMap<>();

        private LookupInstanceRow(
                long rowId,
                String ident,
                Long parentRowId,
                String parentFieldIdent,
                Integer itemSeq,
                InstanceNodeKind nodeKind,
                Long typeVersionId,
                InstanceStatus status,
                boolean voided
        ) {
            this.rowId = rowId;
            this.ident = ident;
            this.parentRowId = parentRowId;
            this.parentFieldIdent = parentFieldIdent;
            this.itemSeq = itemSeq;
            this.nodeKind = nodeKind;
            this.typeVersionId = typeVersionId;
            this.status = status;
            this.voided = voided;
        }
    }

    private static final class MutableFieldState {
        private final long rowId;
        private final long instanceRowId;
        private final int fieldSeq;
        private final String fieldIdent;
        private FieldStatus status;
        private Long blockedByProblemRowId;
        private String blockedByProblemIdent;
        private String providedBy;
        private String provideWhen;
        private final List<MutableFieldValue> values = new ArrayList<>();

        private MutableFieldState(
                long rowId,
                long instanceRowId,
                int fieldSeq,
                String fieldIdent,
                FieldStatus status,
                Long blockedByProblemRowId,
                String blockedByProblemIdent,
                String providedBy,
                String provideWhen
        ) {
            this.rowId = rowId;
            this.instanceRowId = instanceRowId;
            this.fieldSeq = fieldSeq;
            this.fieldIdent = fieldIdent;
            this.status = status;
            this.blockedByProblemRowId = blockedByProblemRowId;
            this.blockedByProblemIdent = blockedByProblemIdent;
            this.providedBy = providedBy;
            this.provideWhen = provideWhen;
        }
    }

    private static final class MutableFieldValue {
        private final long rowId;
        private final int itemSeq;
        private final Long listItemRowId;
        private FieldStatus itemStatus;
        private Long blockedByProblemRowId;
        private String blockedByProblemIdent;
        private String providedBy;
        private String provideWhen;

        private MutableFieldValue(
                long rowId,
                int itemSeq,
                Long listItemRowId,
                FieldStatus itemStatus,
                Long blockedByProblemRowId,
                String blockedByProblemIdent,
                String providedBy,
                String provideWhen
        ) {
            this.rowId = rowId;
            this.itemSeq = itemSeq;
            this.listItemRowId = listItemRowId;
            this.itemStatus = itemStatus;
            this.blockedByProblemRowId = blockedByProblemRowId;
            this.blockedByProblemIdent = blockedByProblemIdent;
            this.providedBy = providedBy;
            this.provideWhen = provideWhen;
        }
    }

    private record ResolveFieldContext(
            ExecutionHeader exec,
            Map<Long, LookupInstanceRow> instancesById,
            Map<String, LookupInstanceRow> instancesByIdent,
            Map<Long, CompositeTypeDef> typeDefByVersionId
    ) {
        private LookupInstanceRow findAnyByIdent(String ident) {
            if (ident == null || ident.length() > MAX_EXECUTION_IDENT_LENGTH) {
                return null;
            }
            return instancesByIdent.get(ident);
        }

        private LookupInstanceRow findCompositeByIdent(String ident) {
            LookupInstanceRow row = findAnyByIdent(ident);
            return row != null && row.nodeKind == InstanceNodeKind.COMPOSITE ? row : null;
        }
    }
}
