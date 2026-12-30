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
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
import me.mzj.baton.lang.unit.RunAnnotationRepository;
import me.mzj.baton.lang.unit.UnitException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 6.2 第 D 级运行态（{@code V5}–{@code V14}）12 键前置 {@code state} 单事务联合预置器
 * （{@code docs/tests/README.md} 三、10（三），逐分支对齐 {@code reference_unit.py#GuideRuntime._load_state} 与
 * {@code _load_annotations_state}）：
 * <ul>
 *   <li>{@code !stateKeyPresent} 时校验沙盒库为空状态并返回 {@link GuideStateExporter#emptyState()}；</li>
 *   <li>{@code stateKeyPresent} 时允许 12 个顶层键（第 C 级 11 键 {@code + "annotations"}，缺省按 {@code []} 处理）；</li>
 *   <li>在同一 {@link JdbcTransactions#write} 单连接事务内先调用 {@link ReconStateSeeder#seedLevelCOnConnection}
 *       完成前 11 键落库与第 C 级跨表核验，再完成 {@code state.annotations[*]} 全部 16 键 / 7 必填键、业务复合实例归属、
 *       非 {@code "已创建"}/{@code "已就绪"} 执行、每执行从 {@code 1} 连续递增 {@code annotation_no} 与 {@code "a" + no}、
 *       {@code "用户补充"} 整份文档唯一关联、三态 {@code impact_status} 条件列及 {@code regen_start}/{@code new_start} 配对校验；</li>
 *   <li>提交后与 {@link GuideStateExporter#read(DataSource)} 执行逐字节规范 JSON 往返一致性自检；任何违规统一抛
 *       {@link StateRejectedException}。</li>
 * </ul>
 */
public final class GuideStateSeeder {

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
            "annotations",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private static final Set<String> ALLOWED_ANNOTATION_KEYS = Set.of(
            "annotation_id",
            "annotation_no",
            "execution_id",
            "asking_instance_id",
            "asking_position",
            "asking_field",
            "problem_id",
            "material_doc",
            "question_text",
            "impact_status",
            "target_instance_id",
            "target_position",
            "evidence_positions",
            "impact_reason",
            "regen_start_instance_id",
            "new_start_instance_id"
    );

    private static final List<String> REQUIRED_ANNOTATION_KEYS = List.of(
            "execution_id",
            "asking_instance_id",
            "asking_field",
            "problem_id",
            "material_doc",
            "question_text",
            "impact_status"
    );

    private record SeededExecMeta(long rowId, String ident, ExecutionStatus status) {
    }

    private record ExecDocKey(long executionRowId, int docNo) {
    }

    private record SeededDocMeta(
            long rowId,
            long executionRowId,
            int docNo,
            MaterialSourceKind sourceKind,
            int charCount
    ) {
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

    private GuideStateSeeder() {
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
            ObjectNode expected = GuideStateExporter.emptyState();
            ObjectNode actual = GuideStateExporter.read(dataSource);
            if (!expected.equals(actual)
                    || !CanonicalJsonPrinter.printJsonNode(expected)
                            .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
                throw new IllegalStateException(
                        "第 D 级运行态未携带前置 state 时数据库存在未清理残留数据：期望 " + expected + "，实际 " + actual
                );
            }
            return actual;
        }

        validateTopLevelState(state);

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedInTransaction(catalog, conn, state, true, capability, contractRegistry);
        });

        ObjectNode actual = GuideStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "第 D 级运行态预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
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
            return GuideStateExporter.emptyState();
        }
        validateTopLevelState(state);

        try {
            ObjectNode levelCExpected = ReconStateSeeder.seedLevelCOnConnection(
                    catalog,
                    conn,
                    state,
                    capability,
                    contractRegistry
            );
            ArrayNode annotationsExpected = seedAnnotationsOnConnection(conn, state.get("annotations"));
            return assembleElevenKeyExpectedState(levelCExpected, annotationsExpected);
        } catch (UnitException ex) {
            throw new StateRejectedException(
                    "state.annotations 违反存储约束（" + ex.errorCode() + "）: " + ex.getMessage(),
                    ex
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
            throw new StateRejectedException("state 给出时必须是 JSON 对象，不能为 null 或其他类型");
        }
        for (Iterator<String> it = state.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ALLOWED_STATE_KEYS.contains(key)) {
                throw new StateRejectedException("state 含未知或不允许的键: " + key);
            }
        }
        for (String arrKey : List.of("unassigned", "annotations", "model_instances", "ai_cache", "ai_call_logs")) {
            if (state.has(arrKey)) {
                JsonNode node = state.get(arrKey);
                if (node == null || node.isNull() || !node.isArray()) {
                    throw new StateRejectedException("state." + arrKey + " 必须是数组");
                }
            }
        }
    }

    private static ArrayNode seedAnnotationsOnConnection(
            Connection conn,
            JsonNode rawAnnotations
    ) throws SQLException {
        if (rawAnnotations == null) {
            return NF.arrayNode();
        }
        if (rawAnnotations.isNull() || !rawAnnotations.isArray()) {
            throw new StateRejectedException("state.annotations 必须是数组");
        }
        if (rawAnnotations.isEmpty()) {
            return NF.arrayNode();
        }

        List<SeededExecMeta> orderedExecs = loadExecutionsOrdered(conn);
        Map<String, SeededExecMeta> execByIdent = new LinkedHashMap<>(orderedExecs.size());
        Map<String, List<ObjectNode>> exportedByExecIdent = new LinkedHashMap<>(orderedExecs.size());
        for (SeededExecMeta ex : orderedExecs) {
            execByIdent.put(ex.ident(), ex);
            exportedByExecIdent.put(ex.ident(), new ArrayList<>());
        }
        Map<ExecDocKey, SeededDocMeta> docByExecAndNo = loadMaterialDocsMeta(conn);
        Map<String, SeededCompositeMeta> compositeByIdent = loadCompositeInstancesMeta(conn);
        Map<ExecProbKey, Long> problemRowIdByExecAndIdent = loadProblemsMeta(conn);

        Set<ExecDocKey> seenExecDocs = new HashSet<>();

        for (int idx = 0; idx < rawAnnotations.size(); idx++) {
            JsonNode ra = rawAnnotations.get(idx);
            String where = "state.annotations[" + idx + "]";
            if (ra == null || !ra.isObject() || ra.isEmpty()) {
                throw new StateRejectedException(where + " 必须是非空对象");
            }
            for (Iterator<String> it = ra.fieldNames(); it.hasNext(); ) {
                String k = it.next();
                JsonNode v = ra.get(k);
                if (v == null || v.isNull()
                        || (v.isObject() && v.isEmpty())
                        || (v.isArray() && v.isEmpty())) {
                    throw new StateRejectedException(where + "." + k + " 不能为 null 或空容器");
                }
                if (!ALLOWED_ANNOTATION_KEYS.contains(k)) {
                    throw new StateRejectedException(where + " 含未知键: " + k);
                }
            }
            for (String req : REQUIRED_ANNOTATION_KEYS) {
                if (!ra.has(req)) {
                    throw new StateRejectedException(where + " 缺少必填键: " + req);
                }
            }

            // 1. execution_id：必须存在于 executions 且非 "已创建" / "已就绪"
            JsonNode eidNode = ra.get("execution_id");
            if (!eidNode.isTextual()) {
                throw new StateRejectedException(where + ".execution_id 必须是字符串");
            }
            String eid = eidNode.textValue();
            SeededExecMeta execMeta = execByIdent.get(eid);
            if (execMeta == null) {
                throw new StateRejectedException(where + ".execution_id 在 state.executions 中不存在: " + eid);
            }
            if (execMeta.status() == ExecutionStatus.CREATED || execMeta.status() == ExecutionStatus.PLANNED) {
                throw new StateRejectedException(
                        "执行 " + eid + " 状态为 '" + execMeta.status().label()
                                + "'，不能预置人工注解记录（" + where + "）"
                );
            }

            // 2. annotation_no & annotation_id：每执行内从 1 连续递增
            List<ObjectNode> annsOfExec = exportedByExecIdent.get(eid);
            int expNo = annsOfExec.size() + 1;
            if (ra.has("annotation_no")) {
                JsonNode anoNode = ra.get("annotation_no");
                if (!anoNode.isIntegralNumber() || !anoNode.canConvertToInt() || anoNode.intValue() != expNo) {
                    throw new StateRejectedException(
                            where + ".annotation_no 必须从 1 连续递增，期望 " + expNo + "，实际 " + anoNode
                    );
                }
            }
            String expAid = "a" + expNo;
            if (ra.has("annotation_id")) {
                JsonNode aidNode = ra.get("annotation_id");
                if (!aidNode.isTextual() || !expAid.equals(aidNode.textValue())) {
                    throw new StateRejectedException(
                            where + ".annotation_id 期望为 " + expAid + "，实际为 " + aidNode
                    );
                }
            }

            // 3. asking_instance_id、asking_position 与 asking_field
            JsonNode askIidNode = ra.get("asking_instance_id");
            if (!askIidNode.isTextual()) {
                throw new StateRejectedException(where + ".asking_instance_id 必须是字符串");
            }
            String askIid = askIidNode.textValue();
            SeededCompositeMeta askInstMeta = compositeByIdent.get(askIid);
            if (askInstMeta == null
                    || askInstMeta.executionRowId() != execMeta.rowId()
                    || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(askInstMeta.snapshot().type())) {
                throw new StateRejectedException(
                        where + ".asking_instance_id 必须是同执行业务 COMPOSITE 实例: " + askIid
                );
            }
            String askPos = askInstMeta.snapshot().position();
            if (ra.has("asking_position")) {
                JsonNode askPosNode = ra.get("asking_position");
                if (!askPosNode.isTextual() || !askPos.equals(askPosNode.textValue())) {
                    throw new StateRejectedException(
                            where + ".asking_position 与实例派生位置 " + askPos + " 不一致"
                    );
                }
            }

            JsonNode afNode = ra.get("asking_field");
            if (!afNode.isTextual()) {
                throw new StateRejectedException(where + ".asking_field 必须是字符串");
            }
            String af = afNode.textValue();
            if (af.length() > RunAnnotationRepository.MAX_ASKING_FIELD_IDENT_LENGTH
                    || !askInstMeta.fieldsByIdent().containsKey(af)) {
                throw new StateRejectedException(
                        where + ".asking_field 非法或未在 " + askInstMeta.snapshot().type() + " 中声明: " + af
                );
            }

            // 4. problem_id：同执行存在
            JsonNode pidNode = ra.get("problem_id");
            if (!pidNode.isTextual()) {
                throw new StateRejectedException(where + ".problem_id 必须是字符串");
            }
            String pid = pidNode.textValue();
            Long problemRowId = problemRowIdByExecAndIdent.get(new ExecProbKey(execMeta.rowId(), pid));
            if (problemRowId == null) {
                throw new StateRejectedException(where + ".problem_id 在同执行中不存在: " + pid);
            }

            // 5. material_doc：整份文档位置 src/dN、source == "用户补充" 且同执行唯一
            JsonNode mdocNode = ra.get("material_doc");
            if (!mdocNode.isTextual()) {
                throw new StateRejectedException(where + ".material_doc 必须是字符串");
            }
            String mdocText = mdocNode.textValue();
            final MaterialPosition mdocMp;
            try {
                mdocMp = MaterialPosition.parse(mdocText);
            } catch (LexException ex) {
                throw new StateRejectedException(where + ".material_doc 词法不合法: " + mdocText, ex);
            }
            if (mdocMp.hasRange()) {
                throw new StateRejectedException(where + ".material_doc 必须是整份文档位置: " + mdocText);
            }
            ExecDocKey docKey = new ExecDocKey(execMeta.rowId(), mdocMp.doc());
            SeededDocMeta docMeta = docByExecAndNo.get(docKey);
            if (docMeta == null || docMeta.sourceKind() != MaterialSourceKind.USER_SUPPLEMENT) {
                throw new StateRejectedException(
                        where + ".material_doc 必须指向同执行的 '用户补充' 文档: " + mdocText
                );
            }
            if (!seenExecDocs.add(docKey)) {
                throw new StateRejectedException(
                        where + ".material_doc 违反 uk_run_annotation_exec_doc 唯一性: " + mdocText
                );
            }

            // 6. question_text：非空白且无控制字符
            JsonNode qNode = ra.get("question_text");
            if (!qNode.isTextual() || !InstRuntimeService.isPlainTextValid(qNode.textValue(), true)) {
                throw new StateRejectedException(where + ".question_text 不合法");
            }
            String questionText = qNode.textValue();

            // 7. impact_status 及三态条件列校验
            JsonNode istNode = ra.get("impact_status");
            if (!istNode.isTextual()) {
                throw new StateRejectedException(where + ".impact_status 必须是字符串");
            }
            String istCode = istNode.textValue();
            if (istCode.length() > RunAnnotationRepository.MAX_IMPACT_STATUS_LENGTH) {
                throw new StateRejectedException(where + ".impact_status 超出列宽上限");
            }
            AnnotationImpactStatus impactStatus = AnnotationImpactStatus.tryFromCode(istCode)
                    .orElseThrow(() -> new StateRejectedException(where + ".impact_status 不合法: " + istCode));

            Long targetInstRowId = null;
            String targetIid = null;
            String targetPos = null;
            List<String> evidencePositions = null;
            String impactReason = null;

            switch (impactStatus) {
                case DEFAULT_LOCAL -> {
                    if (ra.has("target_instance_id")
                            || ra.has("target_position")
                            || ra.has("evidence_positions")
                            || ra.has("impact_reason")) {
                        throw new StateRejectedException(
                                where + " DEFAULT_LOCAL 不能携带 target_* / evidence_positions / impact_reason"
                        );
                    }
                }
                case NO_PROPAGATE -> {
                    if (ra.has("target_instance_id")
                            || ra.has("target_position")
                            || ra.has("evidence_positions")) {
                        throw new StateRejectedException(
                                where + " NO_PROPAGATE 不能携带 target_* / evidence_positions"
                        );
                    }
                    JsonNode rsnNode = ra.get("impact_reason");
                    if (rsnNode == null
                            || !rsnNode.isTextual()
                            || !InstRuntimeService.isPlainTextValid(rsnNode.textValue(), false)) {
                        throw new StateRejectedException(
                                where + " NO_PROPAGATE 必须携带合法无双引号普通文本 impact_reason"
                        );
                    }
                    impactReason = rsnNode.textValue();
                }
                case PROPAGATED -> {
                    for (String reqP : List.of("target_instance_id", "evidence_positions", "impact_reason")) {
                        if (!ra.has(reqP)) {
                            throw new StateRejectedException(where + " PROPAGATED 缺少必填键 " + reqP);
                        }
                    }
                    JsonNode tgtNode = ra.get("target_instance_id");
                    if (!tgtNode.isTextual()) {
                        throw new StateRejectedException(where + ".target_instance_id 必须是字符串");
                    }
                    targetIid = tgtNode.textValue();
                    SeededCompositeMeta tgtInstMeta = compositeByIdent.get(targetIid);
                    if (tgtInstMeta == null
                            || tgtInstMeta.executionRowId() != execMeta.rowId()
                            || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(tgtInstMeta.snapshot().type())
                            || !isStrictCompositeAncestor(targetIid, askInstMeta.snapshot(), compositeByIdent)) {
                        throw new StateRejectedException(
                                where + ".target_instance_id 必须是提问实例 " + askIid
                                        + " 的同执行严格上层业务复合祖先: " + targetIid
                        );
                    }
                    targetInstRowId = tgtInstMeta.rowId();
                    targetPos = tgtInstMeta.snapshot().position();
                    if (ra.has("target_position")) {
                        JsonNode tgtPosNode = ra.get("target_position");
                        if (!tgtPosNode.isTextual() || !targetPos.equals(tgtPosNode.textValue())) {
                            throw new StateRejectedException(
                                    where + ".target_position 与祖先派生位置 " + targetPos + " 不一致"
                            );
                        }
                    }
                    JsonNode rsnNode = ra.get("impact_reason");
                    if (!rsnNode.isTextual() || !InstRuntimeService.isPlainTextValid(rsnNode.textValue(), false)) {
                        throw new StateRejectedException(where + ".impact_reason 必须是合法无双引号普通文本");
                    }
                    impactReason = rsnNode.textValue();

                    JsonNode evsNode = ra.get("evidence_positions");
                    if (!evsNode.isArray() || evsNode.isEmpty()) {
                        throw new StateRejectedException(where + ".evidence_positions 必须是非空数组");
                    }
                    evidencePositions = new ArrayList<>(evsNode.size());
                    for (int ei = 0; ei < evsNode.size(); ei++) {
                        JsonNode evNode = evsNode.get(ei);
                        if (evNode == null || !evNode.isTextual()) {
                            throw new StateRejectedException(where + ".evidence_positions[" + ei + "] 必须是字符串");
                        }
                        String evText = evNode.textValue();
                        final MaterialPosition evMp;
                        try {
                            evMp = MaterialPosition.parse(evText);
                        } catch (LexException ex) {
                            throw new StateRejectedException(
                                    where + ".evidence_positions 元素词法非法: " + evText, ex
                            );
                        }
                        if (!evMp.hasRange() || evMp.doc() != mdocMp.doc()) {
                            throw new StateRejectedException(
                                    where + ".evidence_positions 元素必须属于 " + mdocText + " 且带起~止: " + evText
                            );
                        }
                        if (evMp.end() > docMeta.charCount()) {
                            throw new StateRejectedException(
                                    where + ".evidence_positions 元素超出文档字符数上限: " + evText
                            );
                        }
                        evidencePositions.add(evText);
                    }
                }
            }

            // 8. regen_start_instance_id & new_start_instance_id 配对校验
            boolean hasRegenStart = ra.has("regen_start_instance_id");
            boolean hasNewStart = ra.has("new_start_instance_id");
            if (hasRegenStart != hasNewStart) {
                throw new StateRejectedException(
                        where + " regen_start_instance_id 与 new_start_instance_id 必须成对出现或同时省略"
                );
            }
            Long regenStartRowId = null;
            String regenStartIid = null;
            Long newStartRowId = null;
            String newStartIid = null;
            if (hasRegenStart) {
                JsonNode rsNode = ra.get("regen_start_instance_id");
                JsonNode nsNode = ra.get("new_start_instance_id");
                if (!rsNode.isTextual() || !nsNode.isTextual()) {
                    throw new StateRejectedException(
                            where + " regen_start_instance_id 与 new_start_instance_id 必须是字符串"
                    );
                }
                regenStartIid = rsNode.textValue();
                newStartIid = nsNode.textValue();
                String expRegenStart = impactStatus == AnnotationImpactStatus.PROPAGATED ? targetIid : askIid;
                if (!Objects.equals(regenStartIid, expRegenStart) || regenStartIid.equals(newStartIid)) {
                    throw new StateRejectedException(
                            where + " regen_start_instance_id / new_start_instance_id 配对关系不合法"
                    );
                }
                SeededCompositeMeta rsMeta = compositeByIdent.get(regenStartIid);
                SeededCompositeMeta nsMeta = compositeByIdent.get(newStartIid);
                if (rsMeta == null || !rsMeta.snapshot().voided()) {
                    throw new StateRejectedException(
                            where + ".regen_start_instance_id 必须指向已作废原起点实例: " + regenStartIid
                    );
                }
                if (nsMeta == null
                        || nsMeta.executionRowId() != execMeta.rowId()
                        || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(nsMeta.snapshot().type())) {
                    throw new StateRejectedException(
                            where + ".new_start_instance_id 必须指向同执行业务复合实例: " + newStartIid
                    );
                }
                regenStartRowId = rsMeta.rowId();
                newStartRowId = nsMeta.rowId();
            }

            AnnotationRowSnapshot insertedSnap = RunAnnotationRepository.insertSeededRowOnConnection(
                    conn,
                    execMeta.rowId(),
                    eid,
                    expNo,
                    askInstMeta.rowId(),
                    askIid,
                    askPos,
                    af,
                    problemRowId,
                    pid,
                    docMeta.rowId(),
                    mdocText,
                    questionText,
                    impactStatus,
                    targetInstRowId,
                    targetIid,
                    targetPos,
                    evidencePositions,
                    impactReason,
                    regenStartRowId,
                    regenStartIid,
                    newStartRowId,
                    newStartIid
            );
            annsOfExec.add(RunAnnotationRepository.toAnnotationJson(insertedSnap));
        }

        // 按 executions 顺序 + 每执行内 annotation_no ASC 顺序组装导出预期数组
        ArrayNode expectedArr = NF.arrayNode(rawAnnotations.size());
        for (SeededExecMeta ex : orderedExecs) {
            for (ObjectNode annJson : exportedByExecIdent.get(ex.ident())) {
                expectedArr.add(annJson);
            }
        }
        return expectedArr;
    }

    private static boolean isStrictCompositeAncestor(
            String ancestorIdent,
            InstanceSnapshot childInst,
            Map<String, SeededCompositeMeta> compositeByIdent
    ) {
        InstanceSnapshot cur = childInst;
        Set<String> visited = new HashSet<>();
        while (cur != null && cur.parentInstanceId() != null && visited.add(cur.instanceId())) {
            String pid = cur.parentInstanceId();
            if (ancestorIdent.equals(pid)) {
                return true;
            }
            SeededCompositeMeta parentMeta = compositeByIdent.get(pid);
            cur = parentMeta != null ? parentMeta.snapshot() : null;
        }
        return false;
    }

    private static ObjectNode assembleElevenKeyExpectedState(
            ObjectNode levelCExpected,
            ArrayNode annotationsExpected
    ) {
        ObjectNode out = NF.objectNode();
        out.set("library", levelCExpected.get("library"));
        out.set("allocated_ids", levelCExpected.get("allocated_ids"));
        out.set("executions", levelCExpected.get("executions"));
        out.set("material_docs", levelCExpected.get("material_docs"));
        out.set("instances", levelCExpected.get("instances"));
        out.set("problems", levelCExpected.get("problems"));
        out.set("unassigned", levelCExpected.get("unassigned"));
        out.set("annotations", annotationsExpected);
        out.set("model_instances", levelCExpected.get("model_instances"));
        out.set("ai_cache", levelCExpected.get("ai_cache"));
        out.set("ai_call_logs", levelCExpected.get("ai_call_logs"));
        return out;
    }

    private static List<SeededExecMeta> loadExecutionsOrdered(Connection conn) throws SQLException {
        List<SeededExecMeta> list = new ArrayList<>();
        String sql = "SELECT id, ident, status FROM run_execution ORDER BY id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new SeededExecMeta(
                        rs.getLong("id"),
                        rs.getString("ident"),
                        ExecutionStatus.fromCode(rs.getString("status"))
                ));
            }
        }
        return list;
    }

    private static Map<ExecDocKey, SeededDocMeta> loadMaterialDocsMeta(Connection conn) throws SQLException {
        Map<ExecDocKey, SeededDocMeta> map = new HashMap<>();
        String sql = "SELECT id, execution_id, doc_no, source_kind, char_count FROM run_material_doc ORDER BY id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong("id");
                long execRowId = rs.getLong("execution_id");
                int docNo = rs.getInt("doc_no");
                MaterialSourceKind sourceKind = MaterialSourceKind.fromCode(rs.getString("source_kind"));
                int charCount = rs.getInt("char_count");
                map.put(
                        new ExecDocKey(execRowId, docNo),
                        new SeededDocMeta(id, execRowId, docNo, sourceKind, charCount)
                );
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

    private static Map<ExecProbKey, Long> loadProblemsMeta(Connection conn) throws SQLException {
        Map<ExecProbKey, Long> map = new HashMap<>();
        String sql = "SELECT id, execution_id, problem_no FROM run_problem ORDER BY id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong("id");
                long execRowId = rs.getLong("execution_id");
                String pIdent = "p" + rs.getInt("problem_no");
                map.put(new ExecProbKey(execRowId, pIdent), id);
            }
        }
        return map;
    }
}
