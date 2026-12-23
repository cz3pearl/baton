package me.mzj.baton.lang.prob.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.state.InstStateSeeder;
import me.mzj.baton.lang.inst.state.InstStateSeeder.DeferredBlockedFieldState;
import me.mzj.baton.lang.inst.state.InstStateSeeder.DeferredBlockedFieldValue;
import me.mzj.baton.lang.inst.state.InstStateSeeder.ProblemBaseSeedResult;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProbException;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProbRuntimeService.ExecutionLookupContext;
import me.mzj.baton.lang.prob.ProbRuntimeService.ResolvedFillingPosition;
import me.mzj.baton.lang.prob.ProbRuntimeService.ResolvedMaterialSlice;
import me.mzj.baton.lang.prob.ProblemFoundAtKind;
import me.mzj.baton.lang.prob.ProblemHandTo;
import me.mzj.baton.lang.prob.ProblemJudgmentKind;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemMaterialRole;
import me.mzj.baton.lang.prob.ProblemOutcome;
import me.mzj.baton.lang.prob.ProblemPositionKind;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.FoundAtSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.JudgmentSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.ProblemStepEntry;
import me.mzj.baton.lang.prob.RecordProblemInput.FoundAtInput;
import me.mzj.baton.lang.prob.RecordProblemInput.JudgmentInput;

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
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 4.4 {@code prob.*} 前置状态 {@code state}（含受阻字段外键与 {@code state.problems}）单事务联合校验与原子预置器
 * （{@code docs/tests/README.md} 三、8（一）（四）（六））：
 * <ul>
 *   <li>{@code !stateKeyPresent} 时免开写事务，直接调用 {@link ProbStateExporter#read(DataSource)} 并与
 *       {@link ProbStateExporter#emptyState()} 做值相等及规范键序逐字节比对（存在未清理残留行抛 {@link IllegalStateException}）；</li>
 *   <li>全程保持数据库外键与 {@code CHECK} 约束开启，在单个 {@link JdbcTransactions#write} 事务内依次完成：
 *       阶段 A（实例落库与受阻外键暂缓登记） -> 阶段 B（{@code state.problems} 全不变量校验与落库） ->
 *       阶段 C（{@code blocked_by_problem} 同执行存在性、{@code hand_to == "设计"}、{@code outcome == "已交给设计"}、
 *       {@code blocks_field == true} 联合核对与原子 {@code UPDATE} 回填），任何违规或约束冲突统一转抛
 *       {@link StateRejectedException} 触发整事务回滚零残留；</li>
 *   <li>阶段 D：提交后与 {@link ProbStateExporter#read(DataSource)} 执行值相等及 {@link CanonicalJsonPrinter} 逐字节往返自检。</li>
 * </ul>
 */
public final class ProbStateSeeder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final List<String> BASE_INST_KEYS = List.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances"
    );

    private static final Set<String> ALLOWED_STATE_KEYS = Set.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems"
    );

    private static final Set<String> ALLOWED_PROBLEM_KEYS = Set.of(
            "problem_id",
            "problem_no",
            "execution_id",
            "kind",
            "position",
            "candidate_sources",
            "found_at",
            "judgment",
            "cause_problem_id",
            "steps",
            "hand_to",
            "outcome"
    );

    private static final List<String> REQUIRED_PROBLEM_KEYS = List.of(
            "problem_id",
            "execution_id",
            "kind",
            "position",
            "found_at",
            "judgment"
    );

    private static final Set<String> ALLOWED_FOUND_AT_KEYS = Set.of(
            "kind",
            "position",
            "check_text",
            "name"
    );

    private static final Set<String> ALLOWED_JUDGMENT_KEYS = Set.of(
            "kind",
            "expression",
            "result",
            "conclusion",
            "evidence",
            "reason"
    );

    private static final Set<String> ALLOWED_STEP_KEYS = Set.of(
            "step_no",
            "action",
            "result"
    );

    private ProbStateSeeder() {
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        if (!stateKeyPresent) {
            ObjectNode expected = ProbStateExporter.emptyState();
            ObjectNode actual = ProbStateExporter.read(dataSource);
            if (!expected.equals(actual)
                    || !CanonicalJsonPrinter.printJsonNode(expected)
                            .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
                throw new IllegalStateException(
                        "问题阶段未携带前置 state 时数据库存在未清理残留数据：期望 " + expected + "，实际 " + actual
                );
            }
            return actual;
        }

        validateTopLevelState(state);

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedBaseInTransaction(catalog, conn, state, true, capability);
        });

        // 阶段 D：提交后与 ProbStateExporter.read 往返自检
        ObjectNode actual = ProbStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "问题阶段预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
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
        if (!stateKeyPresent) {
            return ProbStateExporter.emptyState();
        }
        validateTopLevelState(state);

        try {
            // 阶段 A：实例落库与受阻外键暂缓登记
            ObjectNode instState = NF.objectNode();
            for (String key : BASE_INST_KEYS) {
                if (state.has(key)) {
                    instState.set(key, state.get(key));
                }
            }
            ProblemBaseSeedResult baseResult = InstStateSeeder.seedInstancesForProblemStateInTransaction(
                    catalog,
                    conn,
                    instState,
                    capability
            );
            ObjectNode expectedRoot = baseResult.expectedFiveKeyState();

            // 阶段 B：state.problems 全不变量核对与落库
            Map<String, SeededExecMeta> execByIdent = loadSeededExecutionsOrdered(conn);
            Map<String, List<SeededProblemMeta>> problemsByExec = new LinkedHashMap<>(execByIdent.size());
            for (String eid : execByIdent.keySet()) {
                problemsByExec.put(eid, new ArrayList<>());
            }

            JsonNode rawProbs = state.get("problems");
            if (rawProbs != null && !rawProbs.isEmpty()) {
                seedProblems(conn, rawProbs, execByIdent, problemsByExec);
            }

            // 阶段 C：blocked_by_problem 同执行存在性、生命周期与 blocks_field 联合核对及原子 UPDATE 回填
            backfillDeferredBlockedForeignKeys(
                    conn,
                    baseResult.deferredBlockedFieldStates(),
                    baseResult.deferredBlockedFieldValues(),
                    problemsByExec
            );

            ArrayNode expectedProblems = NF.arrayNode();
            for (List<SeededProblemMeta> execProbs : problemsByExec.values()) {
                for (SeededProblemMeta pm : execProbs) {
                    expectedProblems.add(ProbStateExporter.toProblemJson(pm.snapshot()));
                }
            }
            expectedRoot.set("problems", expectedProblems);
            return expectedRoot;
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
        if (state.has("problems")) {
            JsonNode probsNode = state.get("problems");
            if (probsNode == null || probsNode.isNull() || !probsNode.isArray()) {
                throw reject("state.problems 必须是数组");
            }
        }
    }

    private static Map<String, SeededExecMeta> loadSeededExecutionsOrdered(Connection conn) throws SQLException {
        Map<String, SeededExecMeta> out = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                SeededExecMeta meta = new SeededExecMeta(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getLong(4)
                );
                out.put(meta.ident(), meta);
            }
        }
        return out;
    }

    private static void seedProblems(
            Connection conn,
            JsonNode rawProbs,
            Map<String, SeededExecMeta> execByIdent,
            Map<String, List<SeededProblemMeta>> problemsByExec
    ) throws SQLException {
        JdbcTypeCatalog txCatalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        Map<String, ExecutionLookupContext> lookupCtxByExec = new HashMap<>();
        Timestamp now = Timestamp.from(Instant.now());

        String insertProbSql = """
                INSERT INTO run_problem (
                    execution_id, problem_no, kind, position_kind,
                    instance_id, field_ident, def_position_text,
                    found_at_kind, found_at_text, found_check_text,
                    judgment_kind, expr_text, expr_result, conclusion, reason,
                    cause_problem_id, hand_to, outcome, resolved_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String insertProbMatSql = """
                INSERT INTO run_problem_material (
                    problem_id, role, seq, material_doc_id, start_pos, end_pos
                ) VALUES (?, ?, ?, ?, ?, ?)
                """;
        String insertProbStepSql = """
                INSERT INTO run_problem_step (
                    problem_id, step_no, action, result
                ) VALUES (?, ?, ?, ?)
                """;

        try (PreparedStatement psProb = conn.prepareStatement(insertProbSql, Statement.RETURN_GENERATED_KEYS);
             PreparedStatement psMat = conn.prepareStatement(insertProbMatSql);
             PreparedStatement psStep = conn.prepareStatement(insertProbStepSql)) {

            for (int idx = 0; idx < rawProbs.size(); idx++) {
                JsonNode rp = rawProbs.get(idx);
                String where = "state.problems[" + idx + "]";
                if (rp == null || !rp.isObject() || rp.isEmpty()) {
                    throw reject(where + " 必须是非空对象");
                }
                for (Map.Entry<String, JsonNode> prop : rp.properties()) {
                    String k = prop.getKey();
                    JsonNode v = prop.getValue();
                    if (v == null
                            || v.isNull()
                            || (v.isObject() && v.isEmpty())
                            || (!"steps".equals(k) && v.isArray() && v.isEmpty())) {
                        throw reject(where + "." + k + " 不能为 null 或非法空容器");
                    }
                }
                for (Iterator<String> it = rp.fieldNames(); it.hasNext(); ) {
                    String key = it.next();
                    if (!ALLOWED_PROBLEM_KEYS.contains(key)) {
                        throw reject(where + " 含未知键: " + key);
                    }
                }
                for (String reqKey : REQUIRED_PROBLEM_KEYS) {
                    if (!rp.has(reqKey)) {
                        throw reject(where + " 缺少必填键: " + reqKey);
                    }
                }

                String eid = requireText(rp, "execution_id", where + ".execution_id");
                SeededExecMeta execMeta = execByIdent.get(eid);
                if (execMeta == null) {
                    throw reject(where + ".execution_id 在 state.executions 中不存在: " + eid);
                }

                String pidText = requireText(rp, "problem_id", where + ".problem_id");
                Integer pnoObj = ProbRuntimeService.tryParseProblemId(pidText);
                if (pnoObj == null) {
                    throw reject(where + ".problem_id 必须是合法 pN: " + pidText);
                }
                int pno = pnoObj;
                if (rp.has("problem_no")) {
                    int givenNo = requirePositiveInt(rp.get("problem_no"), where + ".problem_no");
                    if (givenNo != pno) {
                        throw reject(where + ".problem_no 必须等于 " + pno + "，实际为 " + givenNo);
                    }
                }

                List<SeededProblemMeta> probsOfExec = problemsByExec.get(eid);
                int expectedNo = probsOfExec.size() + 1;
                if (pno != expectedNo) {
                    throw reject(where + ".problem_id 同一执行 (" + eid + ") 下必须从 p1 连续递增，期望 p"
                            + expectedNo + "，实际 " + pidText);
                }

                String kindLabel = requireText(rp, "kind", where + ".kind");
                ProblemKind kind = ProblemKind.tryFromLabel(kindLabel)
                        .orElseThrow(() -> reject(where + ".kind 不在 14 种问题中: " + kindLabel));
                boolean isLinkKind = kind.isLinkPhase();

                ExecutionLookupContext lookupCtx = lookupCtxByExec.get(eid);
                if (lookupCtx == null) {
                    lookupCtx = ProbRuntimeService.loadExecutionLookupContext(
                            conn,
                            txCatalog,
                            execMeta.rowId(),
                            execMeta.ident(),
                            execMeta.stageIdent(),
                            execMeta.entryVersionId()
                    );
                    lookupCtxByExec.put(eid, lookupCtx);
                }

                String posText = requireText(rp, "position", where + ".position");
                Long targetInstRowId = null;
                String fieldIdent = null;
                FieldDef fieldDef = null;
                String canonicalPosition;
                if (isLinkKind) {
                    try {
                        DefPosition.parse(posText);
                    } catch (LexException ex) {
                        throw reject(where + ".position 链接期问题必须是合法定义位置: " + posText);
                    }
                    canonicalPosition = posText;
                } else {
                    InstancePosition parsedInstPos;
                    try {
                        parsedInstPos = InstancePosition.parse(posText);
                    } catch (LexException ex) {
                        throw reject(where + ".position 填写期问题必须是合法实例位置: " + posText);
                    }
                    try {
                        ResolvedFillingPosition resolved = lookupCtx.resolveFillingPosition(parsedInstPos);
                        targetInstRowId = resolved.targetInstanceRowId();
                        fieldIdent = resolved.fieldIdent();
                        fieldDef = resolved.fieldDef();
                        canonicalPosition = resolved.canonicalPosition();
                    } catch (ProbException ex) {
                        throw reject(where + ".position 在本执行中无效 (" + ex.code() + "): " + posText);
                    }
                }

                List<ResolvedMaterialSlice> candSlices = new ArrayList<>();
                List<String> candStrings = new ArrayList<>();
                if (rp.has("candidate_sources")) {
                    JsonNode csRaw = rp.get("candidate_sources");
                    if (isLinkKind || !csRaw.isArray() || csRaw.isEmpty()) {
                        throw reject(where + ".candidate_sources 不合法");
                    }
                    if (fieldDef == null || fieldDef.quantity() != Quantity.LIST) {
                        throw reject(where + ".candidate_sources 仅允许未带项标识的声明列表字段问题携带");
                    }
                    for (int mIdx = 0; mIdx < csRaw.size(); mIdx++) {
                        JsonNode mpNode = csRaw.get(mIdx);
                        if (mpNode == null || !mpNode.isTextual()) {
                            throw reject(where + ".candidate_sources[" + mIdx + "] 词法不合法");
                        }
                        MaterialPosition mp;
                        try {
                            mp = MaterialPosition.parse(mpNode.textValue());
                        } catch (LexException ex) {
                            throw reject(where + ".candidate_sources[" + mIdx + "] 词法不合法: " + mpNode.textValue());
                        }
                        try {
                            ResolvedMaterialSlice slice = lookupCtx.resolveMaterial(mp);
                            candSlices.add(slice);
                            candStrings.add(slice.canonicalPosition());
                        } catch (ProbException ex) {
                            throw reject(where + ".candidate_sources[" + mIdx + "] 在本执行无效 (" + ex.code() + ")");
                        }
                    }
                }

                FoundAtSnapshot faSnap = parseStateFoundAt(rp.get("found_at"), where + ".found_at");
                JudgmentSnapshot jgSnap = parseStateJudgment(rp.get("judgment"), where + ".judgment");
                List<ResolvedMaterialSlice> evidenceSlices = new ArrayList<>(jgSnap.evidence().size());
                for (int eIdx = 0; eIdx < jgSnap.evidence().size(); eIdx++) {
                    String evStr = jgSnap.evidence().get(eIdx);
                    try {
                        MaterialPosition mp = MaterialPosition.parse(evStr);
                        evidenceSlices.add(lookupCtx.resolveMaterial(mp));
                    } catch (LexException | ProbException ex) {
                        throw reject(where + ".judgment.evidence[" + eIdx + "] 在本执行无效: " + evStr);
                    }
                }

                try {
                    ProbRuntimeService.checkProblemStorageWidths(isLinkKind, posText, fieldIdent, faSnap, jgSnap);
                } catch (ProbException ex) {
                    throw reject(where + " 字段超过列宽上限 (" + ex.code() + "): " + ex.getMessage());
                }

                Long causeProblemRowId = null;
                String causeProblemId = null;
                if (rp.has("cause_problem_id")) {
                    String rawCause = requireText(rp, "cause_problem_id", where + ".cause_problem_id");
                    Integer causeNo = ProbRuntimeService.tryParseProblemId(rawCause);
                    if (causeNo == null || causeNo >= pno) {
                        throw reject(where + ".cause_problem_id 必须指向同一执行中 problem_no < " + pno + " 的问题: " + rawCause);
                    }
                    causeProblemRowId = probsOfExec.get(causeNo - 1).rowId();
                    causeProblemId = "p" + causeNo;
                }

                List<ProblemStepEntry> steps = new ArrayList<>();
                if (rp.has("steps")) {
                    JsonNode rawSteps = rp.get("steps");
                    if (!rawSteps.isArray()) {
                        throw reject(where + ".steps 必须是数组");
                    }
                    if (isLinkKind && !rawSteps.isEmpty()) {
                        throw reject(where + ".steps 链接期问题不能包含处理步骤");
                    }
                    for (int sIdx = 0; sIdx < rawSteps.size(); sIdx++) {
                        int stepNo = sIdx + 1;
                        String swhere = where + ".steps[" + sIdx + "]";
                        JsonNode rsNode = rawSteps.get(sIdx);
                        if (rsNode == null || !rsNode.isObject() || rsNode.isEmpty()) {
                            throw reject(swhere + " 必须是非空对象");
                        }
                        for (Map.Entry<String, JsonNode> sp : rsNode.properties()) {
                            JsonNode sv = sp.getValue();
                            if (sv == null || sv.isNull() || (sv.isObject() && sv.isEmpty()) || (sv.isArray() && sv.isEmpty())) {
                                throw reject(swhere + "." + sp.getKey() + " 不能为 null 或空容器");
                            }
                        }
                        for (Iterator<String> it = rsNode.fieldNames(); it.hasNext(); ) {
                            String sk = it.next();
                            if (!ALLOWED_STEP_KEYS.contains(sk)) {
                                throw reject(swhere + " 含未知键: " + sk);
                            }
                        }
                        if (!rsNode.has("action") || !rsNode.has("result")) {
                            throw reject(swhere + " 缺少 action 或 result");
                        }
                        if (rsNode.has("step_no")) {
                            int givenStepNo = requirePositiveInt(rsNode.get("step_no"), swhere + ".step_no");
                            if (givenStepNo != stepNo) {
                                throw reject(swhere + ".step_no 必须从 1 连续递增（期望 " + stepNo + "）");
                            }
                        }
                        String act = requireText(rsNode, "action", swhere + ".action");
                        String resTxt = requireText(rsNode, "result", swhere + ".result");
                        if (!InstRuntimeService.isPlainTextValid(act, false)
                                || !InstRuntimeService.isPlainTextValid(resTxt, false)) {
                            throw reject(swhere + " action 与 result 必须为合法普通文本");
                        }
                        if (act.length() > ProbRuntimeService.MAX_STEP_ACTION_LENGTH
                                || resTxt.length() > ProbRuntimeService.MAX_STEP_RESULT_LENGTH) {
                            throw reject(swhere + " action 或 result 超过列宽上限");
                        }
                        steps.add(new ProblemStepEntry(stepNo, act, resTxt));
                    }
                }

                ProblemHandTo handTo = null;
                if (rp.has("hand_to")) {
                    String htLabel = requireText(rp, "hand_to", where + ".hand_to");
                    handTo = ProblemHandTo.tryFromLabel(htLabel)
                            .orElseThrow(() -> reject(where + ".hand_to 取值不合法: " + htLabel));
                }
                ProblemOutcome outcome = null;
                if (rp.has("outcome")) {
                    String ocLabel = requireText(rp, "outcome", where + ".outcome");
                    outcome = ProblemOutcome.tryFromLabel(ocLabel)
                            .orElseThrow(() -> reject(where + ".outcome 取值不合法: " + ocLabel));
                }
                if (!isValidStateLifecycle(kind, handTo, outcome)) {
                    throw reject(where + " 生命周期组合 (kind=" + kind.label()
                            + ", hand_to=" + (handTo == null ? null : handTo.label())
                            + ", outcome=" + (outcome == null ? null : outcome.label()) + ") 不合规范");
                }

                // 插入 run_problem
                psProb.setLong(1, execMeta.rowId());
                psProb.setInt(2, pno);
                psProb.setString(3, kind.code());
                psProb.setString(4, (isLinkKind ? ProblemPositionKind.DEF : ProblemPositionKind.INSTANCE).code());
                if (targetInstRowId != null) {
                    psProb.setLong(5, targetInstRowId);
                } else {
                    psProb.setNull(5, Types.BIGINT);
                }
                if (fieldIdent != null) {
                    psProb.setString(6, fieldIdent);
                } else {
                    psProb.setNull(6, Types.VARCHAR);
                }
                if (isLinkKind) {
                    psProb.setString(7, posText);
                } else {
                    psProb.setNull(7, Types.VARCHAR);
                }
                psProb.setString(8, faSnap.kind().code());
                psProb.setString(9, faSnap.kind() == ProblemFoundAtKind.CHECK ? faSnap.position() : faSnap.name());
                if (faSnap.checkText() != null) {
                    psProb.setString(10, faSnap.checkText());
                } else {
                    psProb.setNull(10, Types.VARCHAR);
                }
                psProb.setString(11, jgSnap.kind().code());
                if (jgSnap.kind() == ProblemJudgmentKind.SYSTEM_EXPR) {
                    psProb.setString(12, jgSnap.expression());
                    psProb.setString(13, jgSnap.result().label());
                    psProb.setNull(14, Types.VARCHAR);
                    psProb.setNull(15, Types.VARCHAR);
                } else {
                    psProb.setNull(12, Types.VARCHAR);
                    psProb.setNull(13, Types.VARCHAR);
                    psProb.setString(14, jgSnap.conclusion());
                    psProb.setString(15, jgSnap.reason());
                }
                if (causeProblemRowId != null) {
                    psProb.setLong(16, causeProblemRowId);
                } else {
                    psProb.setNull(16, Types.BIGINT);
                }
                if (handTo != null) {
                    psProb.setString(17, handTo.code());
                } else {
                    psProb.setNull(17, Types.VARCHAR);
                }
                if (outcome != null) {
                    psProb.setString(18, outcome.code());
                    psProb.setTimestamp(19, now);
                } else {
                    psProb.setNull(18, Types.VARCHAR);
                    psProb.setNull(19, Types.TIMESTAMP);
                }
                psProb.executeUpdate();
                long probRowId;
                try (ResultSet keys = psProb.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("插入预置 run_problem 未返回主键");
                    }
                    probRowId = keys.getLong(1);
                }

                insertSeededMaterials(psMat, probRowId, ProblemMaterialRole.CANDIDATE_SOURCE, candSlices);
                insertSeededMaterials(psMat, probRowId, ProblemMaterialRole.JUDGMENT_EVIDENCE, evidenceSlices);

                for (ProblemStepEntry step : steps) {
                    psStep.setLong(1, probRowId);
                    psStep.setInt(2, step.stepNo());
                    psStep.setString(3, step.action());
                    psStep.setString(4, step.result());
                    psStep.executeUpdate();
                }

                ProblemSnapshot snap = new ProblemSnapshot(
                        "p" + pno,
                        pno,
                        eid,
                        kind,
                        isLinkKind ? ProblemPositionKind.DEF : ProblemPositionKind.INSTANCE,
                        canonicalPosition,
                        candStrings,
                        faSnap,
                        jgSnap,
                        causeProblemId,
                        steps,
                        handTo,
                        outcome
                );
                probsOfExec.add(new SeededProblemMeta(probRowId, pno, kind, handTo, outcome, snap));
            }
        }
    }

    private static void backfillDeferredBlockedForeignKeys(
            Connection conn,
            List<DeferredBlockedFieldState> deferredStates,
            List<DeferredBlockedFieldValue> deferredValues,
            Map<String, List<SeededProblemMeta>> problemsByExec
    ) throws SQLException {
        if (!deferredStates.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE run_field_state SET status = ?, blocked_by_problem_id = ? WHERE id = ?")) {
                for (DeferredBlockedFieldState item : deferredStates) {
                    SeededProblemMeta prob = requireValidBlockingProblem(
                            problemsByExec,
                            item.executionIdent(),
                            item.problemId(),
                            item.where()
                    );
                    ps.setString(1, FieldStatus.BLOCKED.code());
                    ps.setLong(2, prob.rowId());
                    ps.setLong(3, item.fieldStateRowId());
                    ps.executeUpdate();
                }
            }
        }
        if (!deferredValues.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE run_field_value SET item_status = ?, blocked_by_problem_id = ? WHERE id = ?")) {
                for (DeferredBlockedFieldValue item : deferredValues) {
                    SeededProblemMeta prob = requireValidBlockingProblem(
                            problemsByExec,
                            item.executionIdent(),
                            item.problemId(),
                            item.where()
                    );
                    ps.setString(1, FieldStatus.BLOCKED.code());
                    ps.setLong(2, prob.rowId());
                    ps.setLong(3, item.fieldValueRowId());
                    ps.executeUpdate();
                }
            }
        }
    }

    private static SeededProblemMeta requireValidBlockingProblem(
            Map<String, List<SeededProblemMeta>> problemsByExec,
            String executionIdent,
            String problemId,
            String where
    ) {
        Integer pno = ProbRuntimeService.tryParseProblemId(problemId);
        List<SeededProblemMeta> probs = problemsByExec.get(executionIdent);
        if (pno == null || probs == null || pno > probs.size()) {
            throw reject(where + " 引用的 blocked_by_problem (" + problemId + ") 在执行 " + executionIdent + " 中不存在");
        }
        SeededProblemMeta prob = probs.get(pno - 1);
        if (prob.handTo() != ProblemHandTo.DESIGN
                || prob.outcome() != ProblemOutcome.HANDED_TO_DESIGN
                || !prob.kind().blocksField()) {
            throw reject(where + " 引用的 blocked_by_problem (" + problemId
                    + ") 必须是 blocks_field==true 且已交给设计的问题");
        }
        return prob;
    }

    private static FoundAtSnapshot parseStateFoundAt(JsonNode faNode, String where) {
        if (faNode == null || !faNode.isObject() || faNode.isEmpty()) {
            throw reject(where + " 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> prop : faNode.properties()) {
            JsonNode v = prop.getValue();
            if (v == null || v.isNull() || (v.isObject() && v.isEmpty()) || (v.isArray() && v.isEmpty())) {
                throw reject(where + "." + prop.getKey() + " 不能为 null 或空容器");
            }
        }
        for (Iterator<String> it = faNode.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ALLOWED_FOUND_AT_KEYS.contains(key)) {
                throw reject(where + " 含未知键: " + key);
            }
        }
        if (!faNode.has("kind")) {
            throw reject(where + " 缺少 kind");
        }
        String kind = requireText(faNode, "kind", where + ".kind");
        FoundAtInput input = new FoundAtInput(
                kind,
                faNode.has("position"),
                textOrNull(faNode, "position"),
                faNode.has("check_text"),
                textOrNull(faNode, "check_text"),
                faNode.has("name"),
                textOrNull(faNode, "name")
        );
        try {
            return ProbRuntimeService.validateFoundAtLayer2(input);
        } catch (ProbException ex) {
            throw reject(where + " 不合规范 (" + ex.code() + "): " + ex.getMessage());
        }
    }

    private static JudgmentSnapshot parseStateJudgment(JsonNode jgNode, String where) {
        if (jgNode == null || !jgNode.isObject() || jgNode.isEmpty()) {
            throw reject(where + " 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> prop : jgNode.properties()) {
            JsonNode v = prop.getValue();
            if (v == null || v.isNull() || (v.isObject() && v.isEmpty()) || (v.isArray() && v.isEmpty())) {
                throw reject(where + "." + prop.getKey() + " 不能为 null 或空容器");
            }
        }
        for (Iterator<String> it = jgNode.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ALLOWED_JUDGMENT_KEYS.contains(key)) {
                throw reject(where + " 含未知键: " + key);
            }
        }
        if (!jgNode.has("kind")) {
            throw reject(where + " 缺少 kind");
        }
        String kind = requireText(jgNode, "kind", where + ".kind");
        boolean hasEv = jgNode.has("evidence");
        List<String> evList = null;
        if (hasEv) {
            JsonNode evNode = jgNode.get("evidence");
            if (!evNode.isArray() || evNode.isEmpty()) {
                throw reject(where + ".evidence 必须是非空数组");
            }
            evList = new ArrayList<>(evNode.size());
            for (int i = 0; i < evNode.size(); i++) {
                JsonNode item = evNode.get(i);
                if (item == null || !item.isTextual()) {
                    throw reject(where + ".evidence[" + i + "] 必须是素材位置字符串");
                }
                evList.add(item.textValue());
            }
        }
        JudgmentInput input = new JudgmentInput(
                kind,
                jgNode.has("expression"),
                textOrNull(jgNode, "expression"),
                jgNode.has("result"),
                textOrNull(jgNode, "result"),
                jgNode.has("conclusion"),
                textOrNull(jgNode, "conclusion"),
                hasEv,
                evList,
                jgNode.has("reason"),
                textOrNull(jgNode, "reason")
        );
        try {
            return ProbRuntimeService.validateJudgmentLayer2(input);
        } catch (ProbException ex) {
            throw reject(where + " 不合规范 (" + ex.code() + "): " + ex.getMessage());
        }
    }

    private static boolean isValidStateLifecycle(ProblemKind kind, ProblemHandTo handTo, ProblemOutcome outcome) {
        if (kind.isLinkPhase()) {
            return handTo == kind.defaultHandTo() && outcome == ProblemOutcome.EXECUTION_NOT_STARTED;
        }
        if (kind == ProblemKind.UNDER_DISPATCHED) {
            return handTo == ProblemHandTo.DESIGN && outcome == ProblemOutcome.HANDED_TO_DESIGN;
        }
        if (kind.defaultHandTo() == ProblemHandTo.USER) {
            return (handTo == null && outcome == null)
                    || (handTo == ProblemHandTo.USER && outcome == null)
                    || (handTo == null && outcome == ProblemOutcome.RESOLVED_AUTO)
                    || (handTo == ProblemHandTo.USER && outcome == ProblemOutcome.RESOLVED_USER)
                    || (handTo == ProblemHandTo.USER && outcome == ProblemOutcome.MISSING_TEMP);
        }
        // 填写期交给设计的问题（定义失败、重复、不收敛、未归属）
        if ((handTo == null && outcome == null)
                || (handTo == null && outcome == ProblemOutcome.RESOLVED_AUTO)
                || (handTo == ProblemHandTo.DESIGN && outcome == ProblemOutcome.HANDED_TO_DESIGN)) {
            return true;
        }
        return kind == ProblemKind.DEFINITION_FAILED
                && handTo == null
                && outcome == ProblemOutcome.CONVERTED;
    }

    private static void insertSeededMaterials(
            PreparedStatement psMat,
            long problemRowId,
            ProblemMaterialRole role,
            List<ResolvedMaterialSlice> slices
    ) throws SQLException {
        for (int i = 0; i < slices.size(); i++) {
            ResolvedMaterialSlice slice = slices.get(i);
            psMat.setLong(1, problemRowId);
            psMat.setString(2, role.code());
            psMat.setInt(3, i + 1);
            psMat.setLong(4, slice.docRowId());
            if (slice.start() != null) {
                psMat.setInt(5, slice.start());
                psMat.setInt(6, slice.end());
            } else {
                psMat.setNull(5, Types.INTEGER);
                psMat.setNull(6, Types.INTEGER);
            }
            psMat.executeUpdate();
        }
    }

    private static String requireText(JsonNode obj, String key, String where) {
        JsonNode child = obj.get(key);
        if (child == null || !child.isTextual()) {
            throw reject(where + " 必须是字符串");
        }
        return child.textValue();
    }

    private static String textOrNull(JsonNode obj, String key) {
        JsonNode child = obj.get(key);
        return child != null && child.isTextual() ? child.textValue() : null;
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

    private static StateRejectedException reject(String message) {
        return new StateRejectedException(message);
    }

    private record SeededExecMeta(long rowId, String ident, String stageIdent, long entryVersionId) {
    }

    private record SeededProblemMeta(
            long rowId,
            int problemNo,
            ProblemKind kind,
            ProblemHandTo handTo,
            ProblemOutcome outcome,
            ProblemSnapshot snapshot
    ) {
    }
}
