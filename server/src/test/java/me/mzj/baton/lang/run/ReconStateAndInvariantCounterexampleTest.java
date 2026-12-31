package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCacheFingerprints;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.PostStateVerifier.PostStateMismatch;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.state.ReconStateExpectation;
import me.mzj.baton.lang.run.state.ReconStateExporter;
import me.mzj.baton.lang.run.state.ReconStateSeeder;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExpectation.Mismatch;
import me.mzj.baton.lang.unit.ReconstructResult;
import me.mzj.baton.lang.unit.ReconstructResult.CoveredEntry;
import me.mzj.baton.lang.unit.ReconstructResult.OmittedEntry;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.RunUnassignedRepository.InstanceRangeIndex;
import me.mzj.baton.lang.unit.RunUnassignedRepository.StoredUnassignedRow;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot.UnassignedStatus;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitException;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.8（子目标 2/6）第 7/8 层错误码白名单、{@link RunUnassignedRepository}、第 C 级运行态预置器
 * {@link ReconStateSeeder}、导出器 {@link ReconStateExporter} 与十项后状态强不变量核验器
 * {@link ReconStateExpectation} 单点反例测试矩阵（获批方案第六章 6.2 节第 2 条）。
 */
class ReconStateAndInvariantCounterexampleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    /**
     * 模拟能力适配层将 {@link StateRejectedException} 转换为 {@link CapabilityInputException} 的内部桩类
     * （类名严格不以 {@code Test} 结尾，符合 {@code DEC-20261220-02} / {@code DEC-20261221-01}）。
     */
    private static final class ReconCapabilityStateAdapterStub {
        private ReconCapabilityStateAdapterStub() {
        }

        static ObjectNode seedThroughCapabilityBoundary(
                DataSource dataSource,
                JsonNode state,
                boolean hasState,
                String capability
        ) {
            try {
                return ReconStateSeeder.seed(dataSource, state, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合法: " + ex.getMessage(), ex);
            }
        }
    }

    // =========================================================================
    // 1. UnitErrorCode / RunErrorCode 白名单扩展与既有契约零漂移核对
    // =========================================================================

    @Test
    void unitAndRunErrorCodeWhitelistsMatchApprovedPlanAndPreserveExistingContracts() {
        // UnitErrorCode 扩展步骤 6.3 后共 33 项枚举常量，保持 unit.reconstruct 精确 16 项白名单不变
        assertThat(UnitErrorCode.values()).hasSize(33);
        Set<UnitErrorCode> expectedReconAllowed = EnumSet.of(
                UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                UnitErrorCode.FORMAT_KEY_UNKNOWN,
                UnitErrorCode.FORMAT_KEY_MISSING,
                UnitErrorCode.FORMAT_VALUE_INVALID,
                UnitErrorCode.INSTANCE_ID_INVALID,
                UnitErrorCode.PARAM_BINDING_INVALID,
                UnitErrorCode.FAKE_AI_SCRIPT_INVALID,
                UnitErrorCode.INSTANCE_NOT_FOUND,
                UnitErrorCode.INSTANCE_IMMUTABLE,
                UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                UnitErrorCode.MODEL_INSTANCE_DISABLED,
                UnitErrorCode.FAKE_AI_NO_MATCH,
                UnitErrorCode.AI_INVOCATION_FAILED,
                UnitErrorCode.AI_OUTPUT_INVALID,
                UnitErrorCode.STORAGE_CONFLICT
        );
        assertThat(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_RECONSTRUCT))
                .hasSize(16)
                .isEqualTo(expectedReconAllowed);
        for (UnitErrorCode code : UnitErrorCode.values()) {
            if (expectedReconAllowed.contains(code)) {
                assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RECONSTRUCT, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RECONSTRUCT, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }

        // RunErrorCode 保留 5.1 三个骨架能力 16/11/5 项白名单不变，新增 run.execute 20 项与 run.resume 16 项
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_START_SKELETON)).hasSize(16);
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_RESUME_SKELETON)).hasSize(11);
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_GET_STATE)).hasSize(5);

        Set<RunErrorCode> expectedExecuteAllowed = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.MATERIAL_POSITION_INVALID,
                RunErrorCode.MATERIAL_CONTENT_EMPTY,
                RunErrorCode.FAKE_AI_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ENTRY_PARAMS_UNBOUND,
                RunErrorCode.MATERIAL_DOC_NOT_FOUND,
                RunErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_DISABLED,
                RunErrorCode.FAKE_AI_NO_MATCH,
                RunErrorCode.AI_INVOCATION_FAILED,
                RunErrorCode.AI_OUTPUT_INVALID,
                RunErrorCode.STORAGE_CONFLICT
        );
        Set<RunErrorCode> expectedResumeAllowed = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.FAKE_AI_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_DISABLED,
                RunErrorCode.FAKE_AI_NO_MATCH,
                RunErrorCode.AI_INVOCATION_FAILED,
                RunErrorCode.AI_OUTPUT_INVALID,
                RunErrorCode.STORAGE_CONFLICT
        );
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_EXECUTE))
                .hasSize(20)
                .isEqualTo(expectedExecuteAllowed);
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_RESUME))
                .hasSize(16)
                .isEqualTo(expectedResumeAllowed);

        assertThatThrownBy(() -> RunErrorCode.allowedForCapability(null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RunErrorCode.allowedForCapability("run.unknown"))
                .isInstanceOf(IllegalStateException.class);
    }

    // =========================================================================
    // 2. RunUnassignedRepository、ReconstructResult、RunExecuteResult 与导出序列化核对
    // =========================================================================

    @Test
    void runUnassignedRepositoryAndResultSerializersEnforceDeduplicationColumnWidthAndExactKeyOrders()
            throws Exception {
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode baseState = buildValidThreeLayerReconState();
            baseState.remove("unassigned");
            ReconStateSeeder.seed(ds, baseState, true, UnitErrorCode.CAP_RECONSTRUCT);

            JdbcTransactions.write(ds, conn -> {
                long execRowId = querySingleLong(conn, "SELECT id FROM run_execution WHERE ident = 'r01'");
                long r01Id = querySingleLong(conn, "SELECT id FROM run_instance WHERE ident = 'r01'");
                long r02Id = querySingleLong(conn, "SELECT id FROM run_instance WHERE ident = 'r02'");
                long r03Id = querySingleLong(conn, "SELECT id FROM run_instance WHERE ident = 'r03'");
                long d1Id = querySingleLong(
                        conn,
                        "SELECT id FROM run_material_doc WHERE execution_id = " + execRowId + " AND doc_no = 1"
                );
                long p1Id = querySingleLong(
                        conn,
                        "SELECT id FROM run_problem WHERE execution_id = " + execRowId + " AND problem_no = 1"
                );

                // 初始无记录时 maxSeq == 0
                InstanceRangeIndex emptyIdx = RunUnassignedRepository.queryInstanceRangeIndex(conn, r03Id);
                assertThat(emptyIdx.maxSeq()).isZero();
                assertThat(emptyIdx.existingRanges()).isEmpty();

                // 插入两条不同区间，并对相同区间幂等去重跳过
                long u1 = RunUnassignedRepository.insertPendingIfAbsent(conn, execRowId, r03Id, d1Id, 1, 4);
                long u1Dup = RunUnassignedRepository.insertPendingIfAbsent(conn, execRowId, r03Id, d1Id, 1, 4);
                long u2 = RunUnassignedRepository.insertPendingIfAbsent(conn, execRowId, r03Id, d1Id, 5, 8);
                long u3OnMid = RunUnassignedRepository.insertPendingIfAbsent(conn, execRowId, r02Id, d1Id, 9, 12);
                assertThat(u1).isPositive();
                assertThat(u1Dup).isEqualTo(-1L);
                assertThat(u2).isGreaterThan(u1);
                assertThat(u3OnMid).isGreaterThan(u2);

                InstanceRangeIndex afterIdx = RunUnassignedRepository.queryInstanceRangeIndex(conn, r03Id);
                assertThat(afterIdx.maxSeq()).isEqualTo(2);
                assertThat(afterIdx.existingRanges()).hasSize(2);

                // eliminated_by_field_ident 列宽 > 64 时抛 STORAGE_CONFLICT
                String over64 = "f".repeat(65);
                assertThatThrownBy(() -> RunUnassignedRepository.markEliminated(conn, u1, r02Id, over64))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.STORAGE_CONFLICT));

                // 合法更新为 ELIMINATED（长度恰好 64 也允许，此处用 mnote）与 REPORTED
                RunUnassignedRepository.markEliminated(conn, u1, r02Id, "mnote");
                RunUnassignedRepository.markReported(conn, u2, p1Id);

                List<StoredUnassignedRow> subtreeRows = RunUnassignedRepository.queryStoredRowsInSubtreeOrdered(
                        conn, execRowId, List.of(r03Id)
                );
                assertThat(subtreeRows).hasSize(2);
                assertThat(subtreeRows.get(0).snapshot().status()).isEqualTo(UnassignedStatus.ELIMINATED);
                assertThat(subtreeRows.get(1).snapshot().status()).isEqualTo(UnassignedStatus.REPORTED);

                List<StoredUnassignedRow> subtreeByIdent =
                        RunUnassignedRepository.queryStoredRowsInSubtreeByIdentsOrdered(
                                conn, execRowId, List.of("r02", "r03")
                        );
                assertThat(subtreeByIdent).extracting(StoredUnassignedRow::rowId)
                        .containsExactly(u1, u2, u3OnMid);

                List<InstanceSnapshot> comps =
                        InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(conn, execRowId);
                List<ProblemSnapshot> probs =
                        ProbRuntimeService.queryProblemSnapshotsOfExecutionOrdered(conn, execRowId);
                List<UnassignedRowSnapshot> una =
                        RunUnassignedRepository.querySnapshotsOfExecutionOrdered(conn, execRowId);

                // ReconstructResult "暂缓" 4 键 vs "通过" 7 键（unassigned 在 problems 前）
                ReconstructResult deferredRes = ReconstructResult.deferred(comps.get(0), una, List.of());
                ObjectNode deferredJson = ReconStateExporter.toReconstructResultJson(deferredRes);
                assertThat(RunStateExpectation.actualFieldNames(deferredJson))
                        .containsExactly("instance", "status", "unassigned", "problems");

                ReconstructResult passedRes = ReconstructResult.completedRound(
                        comps.get(0),
                        ReconstructResult.STATUS_PASSED,
                        "根标题甲。",
                        List.of(
                                CoveredEntry.withLocatedQuote("gtitle", "标题甲", "src/d1/1~3"),
                                CoveredEntry.emptyFieldCovered("gopt")
                        ),
                        List.of(),
                        una,
                        List.of(probs.get(0))
                );
                ObjectNode passedJson = ReconStateExporter.toReconstructResultJson(passedRes);
                assertThat(RunStateExpectation.actualFieldNames(passedJson))
                        .containsExactly(
                                "instance",
                                "status",
                                "rendered_sentence",
                                "covered",
                                "omitted",
                                "unassigned",
                                "problems"
                        );
                assertThat(RunStateExpectation.actualFieldNames(passedJson.get("covered").get(0)))
                        .containsExactly("field", "quote", "position");
                assertThat(RunStateExpectation.actualFieldNames(passedJson.get("covered").get(1)))
                        .containsExactly("field");

                ReconstructResult failedRes = ReconstructResult.completedRound(
                        comps.get(0),
                        ReconstructResult.STATUS_FAILED_AWAITING_GUIDE,
                        "根标题甲。",
                        List.of(),
                        List.of(new OmittedEntry("gopt", "遗漏句", "src/d1/5~7", "遗漏了可选项")),
                        una,
                        List.of(probs.get(0))
                );
                ObjectNode failedJson = ReconStateExporter.toReconstructResultJson(failedRes);
                assertThat(RunStateExpectation.actualFieldNames(failedJson.get("omitted").get(0)))
                        .containsExactly("field", "quote", "position", "reason");

                // RunExecuteResult 固定 6 键（problems 在 unassigned 前）
                ExecutionRecord execRec = new ExecutionRecord(
                        "r01", "r01", "s1", "def/recon/root@1", ExecutionStatus.RUNNING, null, null
                );
                RunExecuteResult runExecRes = new RunExecuteResult(
                        execRec, "r01", "根标题甲。", comps, probs, una
                );
                ObjectNode runExecJson = ReconStateExporter.toRunExecuteResultJson(runExecRes);
                assertThat(RunStateExpectation.actualFieldNames(runExecJson))
                        .containsExactly(
                                "execution",
                                "root_instance_id",
                                "rendered_root",
                                "instances",
                                "problems",
                                "unassigned"
                        );
                return null;
            });

            ObjectNode exported = ReconStateExporter.read(ds);
            assertThat(RunStateExpectation.actualFieldNames(exported))
                    .isEqualTo(ReconStateExpectation.TOP_STATE_KEYS);
            assertThat(exported.get("unassigned")).hasSize(3);
        }
    }

    // =========================================================================
    // 3. TC-RUN-RECON.json 全量真实预置 state 在第 C 级预置器与导出器下的往返核对
    // =========================================================================

    @Test
    void allSealedTcRunReconPreStatesRoundTripCleanlyThroughReconStateSeederAndExporter() throws Exception {
        CaseGroupFile group;
        try (InputStream in = ReconStateAndInvariantCounterexampleTest.class
                .getResourceAsStream("/lang/TC-RUN-RECON.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(86);

        int seededCount = 0;
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            for (CaseGroupFile.CaseItem item : group.cases()) {
                resetSandbox(ds);
                JsonNode inp = item.input();
                if (inp != null && inp.isObject() && inp.has("state")) {
                    ObjectNode seeded = ReconStateSeeder.seed(ds, inp.get("state"), true, item.capability());
                    ObjectNode exported = ReconStateExporter.read(ds);
                    assertThat(RunStateExpectation.actualFieldNames(exported))
                            .as("用例 " + item.id() + " 导出 10 键顺序")
                            .isEqualTo(ReconStateExpectation.TOP_STATE_KEYS);
                    assertThat(CanonicalJsonPrinter.printJsonNode(exported))
                            .as("用例 " + item.id() + " 预置与导出规范 JSON 往返一致")
                            .isEqualTo(CanonicalJsonPrinter.printJsonNode(seeded));
                    seededCount++;
                } else {
                    ObjectNode empty = ReconStateSeeder.seed(ds, null, false, item.capability());
                    assertThat(CanonicalJsonPrinter.printJsonNode(empty))
                            .isEqualTo(CanonicalJsonPrinter.printJsonNode(ReconStateExporter.emptyState()));
                }
            }
        }
        assertThat(seededCount).isGreaterThan(70);
    }

    // =========================================================================
    // 4. ReconStateSeeder 单点前置违规反例矩阵（含第 B 级 UnitStateSeeder 继续拒绝 unassigned）
    // =========================================================================

    @Test
    void reconStateSeederRejectsEverySinglePointViolationAndUnitStateSeederContinuesRejectingUnassigned()
            throws Exception {
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();

            // 基线正例先完整通过（含 PENDING、ELIMINATED、REPORTED 三态记录）
            ObjectNode validBaseline = buildValidThreeLayerReconState();
            ObjectNode seeded = ReconStateSeeder.seed(
                    ds, validBaseline, true, UnitErrorCode.CAP_RECONSTRUCT
            );
            assertThat(seeded.get("unassigned")).hasSize(3);
            assertThat(RunStateExpectation.actualFieldNames(seeded))
                    .isEqualTo(ReconStateExpectation.TOP_STATE_KEYS);

            // 第 B 级 UnitStateSeeder 传入 "unassigned" 键仍照常抛 StateRejectedException（保持 10 键白名单不变）
            resetSandbox(ds);
            assertThatThrownBy(() -> UnitStateSeeder.seed(
                    ds, validBaseline.deepCopy(), true, UnitErrorCode.CAP_VALUE_FIELD
            ))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("unassigned");
            assertThat(UnitStateExporter.read(ds)).isEqualTo(UnitStateExporter.emptyState());

            // 1) 顶层 state 为 null 或数组，或含未知第 12 键
            resetSandbox(ds);
            assertThatThrownBy(() -> ReconStateSeeder.seed(ds, NF.nullNode(), true, UnitErrorCode.CAP_RECONSTRUCT))
                    .isInstanceOf(StateRejectedException.class);
            assertThatThrownBy(() -> ReconStateSeeder.seed(ds, NF.arrayNode(), true, UnitErrorCode.CAP_RECONSTRUCT))
                    .isInstanceOf(StateRejectedException.class);
            assertSeedRejectedSinglePoint(ds, st -> st.putArray("unknown_12th_key"), "unknown_12th_key");

            // 2) state.unassigned 非数组
            assertSeedRejectedSinglePoint(ds, st -> st.putObject("unassigned"), "state.unassigned 必须是数组");
            assertSeedRejectedSinglePoint(ds, st -> st.put("unassigned", "bad"), "state.unassigned 必须是数组");

            // 3) 元素为空对象 {}、属性值含 null/{}/[]、含未知键（含导出态才有的 eliminated）、缺必填键
            assertSeedRejectedSinglePoint(ds, st -> ((ArrayNode) st.get("unassigned")).addObject(), "必须是非空对象");
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).putNull("seq"),
                    "不能为 null 或空容器"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("eliminated", false),
                    "含未知键: eliminated"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).remove("instance_id"),
                    "缺少必填键: instance_id"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).remove("position"),
                    "缺少必填键: position"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).remove("status"),
                    "缺少必填键: status"
            );

            // 4) instance_id 不存在、指向 LIST_ITEM_LEAF 列表项节点 r05、或指向 R6 内置定义数据实例 r06
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("instance_id", "r99"),
                    "instance_id"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("instance_id", "r05"),
                    "instance_id"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("instance_id", "r06"),
                    "R6"
            );

            // 5) 归属 "已就绪" 执行
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("executions").get(0)).put("status", "已就绪"),
                    "已就绪"
            );

            // 6) seq 从 2 开始，或同实例跳号 [1, 3]，或布尔类型
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("seq", 2),
                    "从 1 连续递增"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(1)).put("seq", 3),
                    "从 1 连续递增"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("seq", true),
                    "从 1 连续递增"
            );

            // 7) position 为整份文档 src/d1（无 起~止），或 end_pos > char_count，或文档不存在
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("position", "src/d1"),
                    "带 起~止"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("position", "src/d1/1~999"),
                    "越出素材文档码点边界"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("position", "src/d9/1~2"),
                    "不存在"
            );

            // 8) PENDING 携带关联键
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(0)).put("reported_problem_id", "p2"),
                    "待汇总状态不能携带"
            );

            // 9) ELIMINATED 指向自身、指向子实例（非严格祖先）、指向直接父或跨层祖父派发复合字段（leaf / mid）、指向非 "已确认" 字段、超 64 字符
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(1)).put("eliminated_by_instance_id", "r03"),
                    "严格祖先"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> {
                        ObjectNode uLast = (ObjectNode) st.get("unassigned").get(2);
                        uLast.remove("reported_problem_id");
                        uLast.put("instance_id", "r02");
                        uLast.put("seq", 1);
                        uLast.put("status", "已消去");
                        uLast.put("eliminated_by_instance_id", "r03");
                        uLast.put("eliminated_by_field", "ltitle");
                    },
                    "严格祖先"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(1)).put("eliminated_by_field", "leaf"),
                    "除直接派发字段 leaf 外"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> {
                        ObjectNode u1 = (ObjectNode) st.get("unassigned").get(1);
                        u1.put("eliminated_by_instance_id", "r01");
                        u1.put("eliminated_by_field", "mid");
                    },
                    "除直接派发字段 mid 外"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(1)).put("eliminated_by_field", "mpending_guide"),
                    "已确认声明字段"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(1)).put("eliminated_by_field", "f".repeat(65)),
                    "长度 <= 64"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(1)).remove("eliminated_by_field"),
                    "必须恰好携带"
            );

            // 10) REPORTED 指向非 "未归属" 问题（p3 为 "重复"）、指向未交设计问题（p4 交用户未结）、或两条记录重复关联同一问题 p1
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(2)).put("reported_problem_id", "p3"),
                    "已交给设计的 '未归属' 问题"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> ((ObjectNode) st.get("unassigned").get(2)).put("reported_problem_id", "p4"),
                    "已交给设计的 '未归属' 问题"
            );
            assertSeedRejectedSinglePoint(
                    ds,
                    st -> {
                        ObjectNode u0 = (ObjectNode) st.get("unassigned").get(0);
                        u0.put("status", "已上报");
                        u0.put("reported_problem_id", "p1");
                    },
                    "uk_run_unassigned_problem"
            );

            // 验证能力适配边界将 StateRejectedException 转为 CapabilityInputException
            ObjectNode broken = validBaseline.deepCopy();
            ((ObjectNode) broken.get("unassigned").get(0)).put("position", "src/d1");
            assertThatThrownBy(() -> ReconCapabilityStateAdapterStub.seedThroughCapabilityBoundary(
                    ds, broken, true, UnitErrorCode.CAP_RECONSTRUCT
            ))
                    .isInstanceOf(CapabilityInputException.class)
                    .hasCauseInstanceOf(StateRejectedException.class);
        }
    }

    // =========================================================================
    // 5. ReconStateExpectation 十项后状态强不变量（1–10）逐条单点篡改反例矩阵
    // =========================================================================

    @Test
    void reconStateExpectationDetectsEverySinglePointTamperingAcrossAllTenInvariants() throws Exception {
        // 先验证第 7 层（unit.reconstruct）与第 8 层（run.execute）基线正例均 100% 通过核验
        SyntheticCase l7Base = buildValidLayer7ReconstructFixture();
        assertThat(ReconStateExpectation.verify(
                UnitErrorCode.CAP_RECONSTRUCT, l7Base.input, l7Base.response, l7Base.before, l7Base.after
        )).isEmpty();
        assertThat(ReconStateExpectation.forCapability(UnitErrorCode.CAP_RECONSTRUCT).verify(
                l7Base.input,
                l7Base.response,
                Map.of(UnitStateExpectation.STATE_ATTACHMENT, wrapBeforeAfter(l7Base.before, l7Base.after))
        )).isEmpty();

        SyntheticCase l8Base = buildValidLayer8ExecuteFixture();
        assertThat(ReconStateExpectation.verify(
                RunErrorCode.CAP_EXECUTE, l8Base.input, l8Base.response, l8Base.before, l8Base.after
        )).isEmpty();
        assertThat(ReconStateExpectation.forCapability(RunErrorCode.CAP_EXECUTE).verify(
                l8Base.input,
                l8Base.response,
                Map.of(RunStateExpectation.STATE_ATTACHMENT, wrapBeforeAfter(l8Base.before, l8Base.after))
        )).isEmpty();

        // 缺失状态快照附件时直接检出失败
        Optional<PostStateMismatch> missingAttachment =
                ReconStateExpectation.forCapability(RunErrorCode.CAP_EXECUTE)
                        .verify(l8Base.input, l8Base.response, Map.of());
        assertThat(missingAttachment).isPresent();

        // -------------------- 不变量 1：只读配置守恒 --------------------
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 1", c ->
                ((ObjectNode) c.after.get("library").get("finalized").get(0)).put("deprecated", true)
        );
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 1", c ->
                ((ArrayNode) c.after.get("model_instances")).addObject().put("instance_key", "tampered")
        );

        // -------------------- 不变量 2：错误码白名单、非 AI 报错零副作用、调用期 AI 失败留痕 --------------------
        // 2a) 返回能力白名单外错误码
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 2", c -> {
            c.after = c.before.deepCopy();
            c.response = errorResp("FIELD_NOT_DECLARED");
        });
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 2", c -> {
            c.after = c.before.deepCopy();
            c.response = errorResp("STEP_SCRIPT_INVALID");
        });
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_RESUME, "不变量 2", c -> {
            c.after = c.before.deepCopy();
            c.response = errorResp("ENTRY_PARAMS_UNBOUND");
        });
        // 2b) 非调用期 AI 错误（STORAGE_CONFLICT）下篡改 after（未回滚至 before）
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 2", c -> {
            c.after = c.before.deepCopy();
            ((ArrayNode) c.after.get("allocated_ids")).add("r99");
            c.response = errorResp("STORAGE_CONFLICT");
        });
        // 2c) 调用期 AI 错误（AI_OUTPUT_INVALID）合法末尾 FAILED 留痕先通过，随后单点篡改缺 FAILED 日志或错 error_message 被检出
        SyntheticCase aiErrValid = l7Base.deepCopy();
        aiErrValid.after = aiErrValid.before.deepCopy();
        appendSyntheticReconFailedLog(aiErrValid.after, "r01", "inst/s1[r01]", "AI_OUTPUT_INVALID");
        aiErrValid.response = errorResp("AI_OUTPUT_INVALID");
        assertThat(ReconStateExpectation.verify(
                UnitErrorCode.CAP_RECONSTRUCT,
                aiErrValid.input,
                aiErrValid.response,
                aiErrValid.before,
                aiErrValid.after
        )).isEmpty();

        assertMismatchOnTamper(aiErrValid, UnitErrorCode.CAP_RECONSTRUCT, "不变量 2", c ->
                ((ArrayNode) c.after.get("ai_call_logs")).remove(c.after.get("ai_call_logs").size() - 1)
        );
        assertMismatchOnTamper(aiErrValid, UnitErrorCode.CAP_RECONSTRUCT, "不变量 2", c ->
                ((ObjectNode) c.after.get("ai_call_logs")
                        .get(c.after.get("ai_call_logs").size() - 1))
                        .put("error_message", "FAKE_AI_NO_MATCH")
        );

        // -------------------- 不变量 3：单调追加与不可篡改守恒 --------------------
        // 3a) 篡改历史 unassigned "已消去" 行
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 3", c ->
                ((ObjectNode) c.after.get("unassigned").get(0)).put("eliminated_by_field", "gopt")
        );
        // 3b) 新增无对应 SUCCESS 日志的孤儿 ai_cache 条目
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 3", c -> {
            ObjectNode orphanCache = c.after.get("ai_cache").get(0).deepCopy();
            orphanCache.put("fingerprint", "f".repeat(64));
            ((ArrayNode) c.after.get("ai_cache")).add(orphanCache);
        });

        // -------------------- 不变量 4：G4 不可变与作废留痕守恒 --------------------
        // 4a) 篡改 before 中已作废（voided == true）的历史实例 r04
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 4", c ->
                ((ObjectNode) c.after.get("instances").get(1)).put("void_reason", "被事后非法篡改原因")
        );
        // 4b) 篡改不在重新生成祖先链上的已完成实例 r08
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 4", c -> {
            ObjectNode completedOther = (ObjectNode) c.after.get("instances").get(0);
            ((ArrayNode) completedOther.get("materials")).remove(0);
        });

        // -------------------- 不变量 5：G1 未落地列表零脏项、双活跃根实例、交用户未结问题字段联动 --------------------
        // 5a) "待处理" 列表字段残留非空 items
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 5", c -> {
            ObjectNode rootAfter = findInstance(c.after.get("instances"), "r01");
            ObjectNode tagsField = findField(rootAfter, "gtags");
            tagsField.put("status", "待处理");
            ObjectNode rootOk = (ObjectNode) c.response.get("ok").get("instance");
            findField(rootOk, "gtags").put("status", "待处理");
            rootAfter.put("status", "处理中");
            rootOk.put("status", "处理中");
        });
        // 5b) 同一执行出现双活跃根实例
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 5", c -> {
            ObjectNode dupRoot = findInstance(c.after.get("instances"), "r01").deepCopy();
            dupRoot.put("instance_id", "r88");
            ((ArrayNode) c.after.get("allocated_ids")).add("r88");
            ((ArrayNode) c.after.get("instances")).add(dupRoot);
        });
        // 5c) 本次新增交用户未结问题对应活跃字段未处于 "待引导"
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 5", c -> {
            ObjectNode rootAfter = findInstance(c.after.get("instances"), "r01");
            rootAfter.put("status", "处理中");
            ((ObjectNode) c.response.get("ok").get("instance")).put("status", "处理中");
            ObjectNode openUserProb = buildOpenUserFieldProblem("p3", "r01", "inst/s1[r01]/gtitle");
            ((ArrayNode) c.after.get("problems")).add(openUserProb);
            ((ArrayNode) c.response.get("ok").get("problems")).add(openUserProb.deepCopy());
        });

        // -------------------- 不变量 6：G2 零作废引用与零作废子绑定 --------------------
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 6", c -> {
            ObjectNode rootAfter = findInstance(c.after.get("instances"), "r01");
            ObjectNode refField = findField(rootAfter, "gpick");
            ((ObjectNode) refField.get("result")).put("ref_target_id", "r04");
        });

        // -------------------- 不变量 7：实例完成与祖先联动守恒（含 5.8 终态还原检查日志要求） --------------------
        // 7a) 子实例尚处 "处理中" 而活跃祖先却置为 "已完成"
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 7", c -> {
            findInstance(c.after.get("instances"), "r02").put("status", "处理中");
            findInstance(c.response.get("ok").get("instances"), "r02").put("status", "处理中");
        });
        // 7b) 新变为 "已完成" 的业务复合实例缺少 status=SUCCESS 的 "还原检查" 调用日志
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 7", c -> {
            ((ArrayNode) c.after.get("ai_call_logs")).remove(c.after.get("ai_call_logs").size() - 1);
            ((ArrayNode) c.after.get("ai_cache")).remove(c.after.get("ai_cache").size() - 1);
        });

        // -------------------- 不变量 8：执行状态机对齐 --------------------
        // 8a) 第 7 层 unit.reconstruct 越权修改执行状态
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 8", c -> {
            ObjectNode ex0 = (ObjectNode) c.after.get("executions").get(0);
            ex0.put("status", "已结束");
            ex0.put("outcome", "完成");
        });
        // 8b) 第 8 层 run.execute 存在未结问题或篡改非目标执行 r08 时被不变量 8 检出
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 8", c -> {
            ObjectNode r02After = findInstance(c.after.get("instances"), "r02");
            ObjectNode r01After = findInstance(c.after.get("instances"), "r01");
            r02After.put("status", "处理中");
            r01After.put("status", "处理中");
            ObjectNode openProb = buildOpenUserFieldProblem("p2", "r01", "inst/s1[r01]/child[r02]/ltitle");
            findField(r02After, "ltitle").put("status", "待引导");
            ((ArrayNode) c.after.get("problems")).add(openProb);
            findInstance(c.response.get("ok").get("instances"), "r02").put("status", "处理中");
            findInstance(c.response.get("ok").get("instances"), "r01").put("status", "处理中");
            findField(findInstance(c.response.get("ok").get("instances"), "r02"), "ltitle")
                    .put("status", "待引导");
            ((ArrayNode) c.response.get("ok").get("problems")).add(openProb.deepCopy());
        });
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 8", c ->
                ((ObjectNode) c.after.get("executions").get(0)).put("stage", "s_tampered")
        );

        // 8c) 步骤 6.4 三分支结束判定单点反例：无待处理/待引导且含受阻字段时必须结束为 已结束/未完成（保持 执行中 或误置 完成 均被检出）
        SyntheticCase blockedEndValid = l8Base.deepCopy();
        ObjectNode r02BlockedAfter = findInstance(blockedEndValid.after.get("instances"), "r02");
        ObjectNode r01BlockedAfter = findInstance(blockedEndValid.after.get("instances"), "r01");
        r02BlockedAfter.put("status", "处理中");
        r01BlockedAfter.put("status", "处理中");
        ObjectNode blockedFieldAfter = findField(r02BlockedAfter, "ltitle");
        blockedFieldAfter.put("status", "受阻");
        blockedFieldAfter.put("blocked_by_problem", "p2");
        blockedFieldAfter.remove("result");
        ObjectNode blockedProb = NF.objectNode();
        blockedProb.put("problem_id", "p2");
        blockedProb.put("problem_no", 2);
        blockedProb.put("execution_id", "r01");
        blockedProb.put("kind", "重复");
        blockedProb.put("position_kind", "实例位置");
        blockedProb.put("position", "inst/s1[r01]/child[r02]/ltitle");
        blockedProb.set("found_at", NF.objectNode().put("kind", "核验").put("name", "列全核验"));
        blockedProb.set("judgment", NF.objectNode()
                .put("kind", "判断")
                .put("conclusion", "重复")
                .put("reason", "列表项重复交设计受阻"));
        blockedProb.set("steps", NF.arrayNode().add(NF.objectNode()
                .put("step_no", 1)
                .put("action", "交给设计")
                .put("result", "转交设计处理")));
        blockedProb.put("hand_to", "设计");
        blockedProb.put("outcome", "已交给设计");
        ((ArrayNode) blockedEndValid.after.get("problems")).add(blockedProb);
        ObjectNode targetExecAfter = (ObjectNode) blockedEndValid.after.get("executions").get(1);
        targetExecAfter.put("status", "已结束");
        targetExecAfter.put("outcome", "未完成");
        ObjectNode okBlocked = (ObjectNode) blockedEndValid.response.get("ok");
        ((ObjectNode) okBlocked.get("execution")).put("status", "已结束").put("outcome", "未完成");
        okBlocked.put("rendered_root", "根：根甲，含叶：（待补：叶名）。");
        okBlocked.set("instances", NF.arrayNode()
                .add(r01BlockedAfter.deepCopy())
                .add(r02BlockedAfter.deepCopy()));
        ((ArrayNode) okBlocked.get("problems")).add(blockedProb.deepCopy());
        assertThat(ReconStateExpectation.verify(
                RunErrorCode.CAP_EXECUTE,
                blockedEndValid.input,
                blockedEndValid.response,
                blockedEndValid.before,
                blockedEndValid.after
        )).isEmpty();

        assertMismatchOnTamper(blockedEndValid, RunErrorCode.CAP_EXECUTE, "不变量 8", c -> {
            ((ObjectNode) c.after.get("executions").get(1)).put("status", "执行中").remove("outcome");
            ((ObjectNode) c.response.get("ok").get("execution")).put("status", "执行中").remove("outcome");
        });
        assertMismatchOnTamper(blockedEndValid, RunErrorCode.CAP_EXECUTE, "不变量 8", c -> {
            ((ObjectNode) c.after.get("executions").get(1)).put("outcome", "完成");
            ((ObjectNode) c.response.get("ok").get("execution")).put("outcome", "完成");
        });

        // 8d) 步骤 6.4 三分支结束判定单点反例：无受阻/待引导但含暂缺字段时必须保持 执行中（提前置 已结束/完成 或 已结束/未完成 均被检出）
        SyntheticCase missingPauseValid = l8Base.deepCopy();
        ObjectNode r02MissingAfter = findInstance(missingPauseValid.after.get("instances"), "r02");
        ObjectNode r01MissingAfter = findInstance(missingPauseValid.after.get("instances"), "r01");
        r02MissingAfter.put("status", "处理中");
        r01MissingAfter.put("status", "处理中");
        ObjectNode missingFieldAfter = findField(r02MissingAfter, "ltitle");
        missingFieldAfter.put("status", "暂缺");
        missingFieldAfter.put("provided_by", "业务负责人");
        missingFieldAfter.put("provide_when", "下周一");
        missingFieldAfter.remove("result");
        ((ObjectNode) missingPauseValid.after.get("executions").get(1)).put("status", "执行中").remove("outcome");
        ObjectNode okMissingPause = (ObjectNode) missingPauseValid.response.get("ok");
        ((ObjectNode) okMissingPause.get("execution")).put("status", "执行中").remove("outcome");
        okMissingPause.put("rendered_root", "根：根甲，含叶：（待补：叶名）。");
        okMissingPause.set("instances", NF.arrayNode()
                .add(r01MissingAfter.deepCopy())
                .add(r02MissingAfter.deepCopy()));
        assertThat(ReconStateExpectation.verify(
                RunErrorCode.CAP_RESUME,
                missingPauseValid.input,
                missingPauseValid.response,
                missingPauseValid.before,
                missingPauseValid.after
        )).isEmpty();

        assertMismatchOnTamper(missingPauseValid, RunErrorCode.CAP_RESUME, "不变量 8", c -> {
            ((ObjectNode) c.after.get("executions").get(1)).put("status", "已结束").put("outcome", "完成");
            ((ObjectNode) c.response.get("ok").get("execution")).put("status", "已结束").put("outcome", "完成");
        });
        assertMismatchOnTamper(missingPauseValid, RunErrorCode.CAP_RESUME, "不变量 8", c -> {
            ((ObjectNode) c.after.get("executions").get(1)).put("status", "已结束").put("outcome", "未完成");
            ((ObjectNode) c.response.get("ok").get("execution")).put("status", "已结束").put("outcome", "未完成");
        });

        // -------------------- 不变量 9：输出与库表同源一致及递归固定键序 --------------------
        // 9a) 篡改 unit.reconstruct 的 ok.problems 新增问题切片
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 9", c ->
                ((ArrayNode) c.response.get("ok").get("problems")).removeAll()
        );
        // 9b) 打乱 run.execute 的 ok 顶层固定 6 键顺序（将 unassigned 放到 problems 之前）
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 9", c -> {
            ObjectNode oldOk = (ObjectNode) c.response.get("ok");
            ObjectNode reordered = NF.objectNode();
            reordered.set("execution", oldOk.get("execution"));
            reordered.put("root_instance_id", oldOk.get("root_instance_id").textValue());
            reordered.put("rendered_root", oldOk.get("rendered_root").textValue());
            reordered.set("instances", oldOk.get("instances"));
            reordered.set("unassigned", oldOk.get("unassigned"));
            reordered.set("problems", oldOk.get("problems"));
            ((ObjectNode) c.response).set("ok", reordered);
        });
        // 9c) 篡改 run.execute 的 ok.rendered_root
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 9", c ->
                ((ObjectNode) c.response.get("ok")).put("rendered_root", "被篡改的错误渲染句。")
        );

        // -------------------- 不变量 10：未归属自洽与活跃树终态收敛完整 --------------------
        // 注：l7Base 与 l8Base 中已包含已作废实例 r04 的历史 "待汇总" 记录并通过基线核验（证明 R7 作废记录豁免）；
        // 此处单点将活跃实例 r02 新增一条残留 "待汇总" 记录，断言不变量 10 立即检出违规。
        assertMismatchOnTamper(l8Base, RunErrorCode.CAP_EXECUTE, "不变量 10", c -> {
            ObjectNode dangling = NF.objectNode();
            dangling.put("instance_id", "r02");
            dangling.put("seq", 2);
            dangling.put("position", "src/d1/10~12");
            dangling.put("status", "待汇总");
            dangling.put("eliminated", false);
            ((ArrayNode) c.after.get("unassigned")).add(dangling);
            ((ArrayNode) c.response.get("ok").get("unassigned")).add(dangling.deepCopy());
        });
        assertMismatchOnTamper(l7Base, UnitErrorCode.CAP_RECONSTRUCT, "不变量 10", c -> {
            ObjectNode dangling = NF.objectNode();
            dangling.put("instance_id", "r01");
            dangling.put("seq", 2);
            dangling.put("position", "src/d1/10~12");
            dangling.put("status", "待汇总");
            dangling.put("eliminated", false);
            ((ArrayNode) c.after.get("unassigned")).add(dangling);
            ((ArrayNode) c.response.get("ok").get("unassigned")).add(dangling.deepCopy());
        });
    }

    // =========================================================================
    // 测试夹具与单点篡改辅助器
    // =========================================================================

    private static final class SyntheticCase {
        JsonNode input;
        JsonNode response;
        ObjectNode before;
        ObjectNode after;

        SyntheticCase(JsonNode input, JsonNode response, ObjectNode before, ObjectNode after) {
            this.input = input;
            this.response = response;
            this.before = before;
            this.after = after;
        }

        SyntheticCase deepCopy() {
            return new SyntheticCase(
                    input.deepCopy(),
                    response.deepCopy(),
                    before.deepCopy(),
                    after.deepCopy()
            );
        }
    }

    private static void assertMismatchOnTamper(
            SyntheticCase baseline,
            String capability,
            String expectedInvariantKeyword,
            Consumer<SyntheticCase> singlePointMutator
    ) {
        SyntheticCase copy = baseline.deepCopy();
        singlePointMutator.accept(copy);
        Optional<Mismatch> mismatch = ReconStateExpectation.verify(
                capability,
                copy.input,
                copy.response,
                copy.before,
                copy.after
        );
        assertThat(mismatch)
                .as("能力 " + capability + " 单点篡改后必须触发 " + expectedInvariantKeyword)
                .isPresent();
        assertThat(mismatch.get().summary()).contains(expectedInvariantKeyword);
    }

    private void assertSeedRejectedSinglePoint(
            DataSource ds,
            Consumer<ObjectNode> singlePointMutator,
            String expectedMessagePart
    ) throws Exception {
        resetSandbox(ds);
        ObjectNode copy = buildValidThreeLayerReconState();
        singlePointMutator.accept(copy);
        assertThatThrownBy(() -> ReconStateSeeder.seed(ds, copy, true, UnitErrorCode.CAP_RECONSTRUCT))
                .isInstanceOf(StateRejectedException.class)
                .hasMessageContaining(expectedMessagePart);
        assertThat(ReconStateExporter.read(ds)).isEqualTo(ReconStateExporter.emptyState());
    }

    private static void resetSandbox(DataSource ds) throws Exception {
        try (Connection conn = ds.getConnection()) {
            TypeLibraryTestCleaner.clearRunTablesIfPresent(conn);
            try (java.sql.Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("DELETE FROM ai_model_instance");
                stmt.executeUpdate("DELETE FROM ai_provider_config");
            }
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(ds).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    private static long querySingleLong(Connection conn, String sql) throws java.sql.SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static ObjectNode wrapBeforeAfter(JsonNode before, JsonNode after) {
        ObjectNode out = NF.objectNode();
        out.set("before", before);
        out.set("after", after);
        return out;
    }

    private static ObjectNode errorResp(String code) {
        ObjectNode out = NF.objectNode();
        out.put("error", code);
        return out;
    }

    private static ObjectNode findInstance(JsonNode instancesArr, String instanceId) {
        for (JsonNode n : instancesArr) {
            if (instanceId.equals(n.path("instance_id").asText())) {
                return (ObjectNode) n;
            }
        }
        throw new IllegalArgumentException("未找到实例: " + instanceId);
    }

    private static ObjectNode findField(JsonNode instNode, String fieldName) {
        for (JsonNode f : instNode.get("fields")) {
            if (fieldName.equals(f.path("field").asText())) {
                return (ObjectNode) f;
            }
        }
        throw new IllegalArgumentException("未找到字段: " + fieldName);
    }

    private static ObjectNode buildOpenUserFieldProblem(String pid, String eid, String pos) {
        int pno = Integer.parseInt(pid.substring(1));
        ObjectNode p = NF.objectNode();
        p.put("problem_id", pid);
        p.put("problem_no", pno);
        p.put("execution_id", eid);
        p.put("kind", "不清楚");
        p.put("position_kind", "实例位置");
        p.put("position", pos);
        ObjectNode fa = NF.objectNode();
        fa.put("kind", "核验");
        fa.put("name", "类型检查");
        p.set("found_at", fa);
        ObjectNode jg = NF.objectNode();
        jg.put("kind", "判断");
        jg.put("conclusion", "类型不符");
        jg.put("reason", "测试单点交用户未结问题");
        p.set("judgment", jg);
        ArrayNode steps = NF.arrayNode();
        ObjectNode st1 = NF.objectNode();
        st1.put("step_no", 1);
        st1.put("action", "交给用户");
        st1.put("result", "转交用户引导");
        steps.add(st1);
        p.set("steps", steps);
        p.put("hand_to", "用户");
        return p;
    }

    /**
     * 构造覆盖三层业务复合树（{@code r01 -> r02 -> r03}）、已作废分支（{@code r04}）、值列表叶子节点（{@code r05}）、
     * {@code R6} 内置定义数据子实例（{@code r06}）及四类问题（{@code p1..p4}）的合法第 C 级前置 {@code state} 基线。
     */
    private static ObjectNode buildValidThreeLayerReconState() throws Exception {
        String json = """
                {
                  "finalized": [
                    {
                      "identifier": "def/recon/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "底层项",
                      "sentence": "底层：{ltitle}。",
                      "fields": [
                        { "identifier": "ltitle", "name": "底层名", "quantity": "必填", "type": "def/core/text", "description": "底层标题" }
                      ]
                    },
                    {
                      "identifier": "def/recon/mid",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "中层项",
                      "sentence": "中层：{mnote}[（待补：{mpending_guide}） | 无补充]，下辖{leaf}。",
                      "fields": [
                        { "identifier": "mnote", "name": "中层备注", "quantity": "必填", "type": "def/core/text", "description": "中层备注" },
                        { "identifier": "mpending_guide", "name": "中层补充", "quantity": "可选", "type": "def/core/text", "description": "可选补充" },
                        { "identifier": "leaf", "name": "底层节点", "quantity": "必填", "type": "def/recon/leaf@1" }
                      ]
                    },
                    {
                      "identifier": "def/recon/root",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "根项",
                      "sentence": "根：{gtitle}[，可选：{gopt} | ，无可选]，标签：{gtags}，形式：{gform}，下辖{mid}。",
                      "fields": [
                        { "identifier": "gtitle", "name": "根标题", "quantity": "必填", "type": "def/core/text", "description": "根标题" },
                        { "identifier": "gopt", "name": "根可选", "quantity": "可选", "type": "def/core/text", "description": "可选项" },
                        {
                          "identifier": "gtags",
                          "name": "根标签",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "type": "def/core/text",
                          "description": "标签列表"
                        },
                        { "identifier": "gform", "name": "取值形式", "quantity": "必填", "type": "def/core/value_type_def", "description": "形式定义" },
                        { "identifier": "mid", "name": "中层节点", "quantity": "必填", "type": "def/recon/mid@1" }
                      ]
                    }
                  ],
                  "designs": [],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06", "r90"],
                  "executions": [
                    {
                      "execution_id": "r01",
                      "root_instance_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/recon/root@1",
                      "status": "执行中"
                    },
                    {
                      "execution_id": "r90",
                      "root_instance_id": "r90",
                      "stage": "s2",
                      "entry_type": "def/recon/leaf@1",
                      "status": "已就绪"
                    }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "doc_no": 1,
                      "source": "原始数据",
                      "content": "标题甲，中层注乙，底层名丙，未归属片段丁与未归属片段戊及历史片段己。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/recon/root@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "gtitle",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "标题甲",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        },
                        { "field": "gopt", "quantity": "可选", "status": "已确认" },
                        {
                          "field": "gtags",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r05",
                              "item_position": "inst/s1[r01]/gtags[r05]",
                              "value_kind": "字面量",
                              "value": "标签A",
                              "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "gform",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "定义数据",
                            "child_instance_id": "r06",
                            "source": { "kind": "定义", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "mid",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r02",
                            "source": { "kind": "原文", "materials": ["src/d1/5~30"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/recon/mid@1",
                      "parent_instance_id": "r01",
                      "parent_field": "mid",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1/5~30", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "mnote",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "中层注乙",
                            "source": { "kind": "原文", "materials": ["src/d1/5~8"] },
                            "status": "已确认"
                          }
                        },
                        { "field": "mpending_guide", "quantity": "可选", "status": "待引导" },
                        {
                          "field": "leaf",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r03",
                            "source": { "kind": "原文", "materials": ["src/d1/10~30"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/recon/leaf@1",
                      "parent_instance_id": "r02",
                      "parent_field": "leaf",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "因问题 p4 重新生成",
                      "voided_by": "r03",
                      "materials": [{ "position": "src/d1/10~30", "source": "上层传下" }],
                      "fields": [
                        { "field": "ltitle", "quantity": "必填", "status": "待处理" }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/recon/leaf@1",
                      "parent_instance_id": "r02",
                      "parent_field": "leaf",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1/10~30", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "ltitle",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "底层名丙",
                            "source": { "kind": "原文", "materials": ["src/d1/10~13"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r01",
                      "type": "def/core/value_type_def",
                      "parent_instance_id": "r01",
                      "parent_field": "gform",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1/1~3", "source": "上层传下" }],
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        {
                          "field": "base",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "def/core/number",
                            "source": { "kind": "定义", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        {
                          "field": "options_ordered",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "否",
                            "source": { "kind": "定义", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "problem_no": 1,
                      "execution_id": "r01",
                      "kind": "未归属",
                      "position": "inst/s1[r01]/mid[r02]/leaf[r03]",
                      "found_at": { "kind": "核验", "name": "还原检查" },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "未归属信息",
                        "evidence": ["src/d1/22~27"],
                        "reason": "不属于任何字段"
                      },
                      "steps": [{ "step_no": 1, "action": "交给设计", "result": "汇总至根实例仍未归属，作为定义反馈交给设计" }],
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    },
                    {
                      "problem_id": "p2",
                      "problem_no": 2,
                      "execution_id": "r01",
                      "kind": "未归属",
                      "position": "inst/s1[r01]",
                      "found_at": { "kind": "核验", "name": "还原检查" },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "未归属信息",
                        "evidence": ["src/d1/15~20"],
                        "reason": "另一条未归属"
                      },
                      "steps": [{ "step_no": 1, "action": "交给设计", "result": "汇总至根实例仍未归属，作为定义反馈交给设计" }],
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    },
                    {
                      "problem_id": "p3",
                      "problem_no": 3,
                      "execution_id": "r01",
                      "kind": "重复",
                      "position": "inst/s1[r01]/gtags",
                      "found_at": { "kind": "核验", "name": "列全核验" },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "存在重复项",
                        "evidence": ["src/d1/1~3"],
                        "reason": "历史已处理列表问题示例"
                      },
                      "steps": [{ "step_no": 1, "action": "重新列项", "result": "自动解决" }],
                      "outcome": "已解决（自动）"
                    },
                    {
                      "problem_id": "p4",
                      "problem_no": 4,
                      "execution_id": "r01",
                      "kind": "不清楚",
                      "position": "inst/s1[r01]/mid[r02]/mpending_guide",
                      "found_at": { "kind": "核验", "name": "类型检查" },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "类型不符",
                        "reason": "待用户引导"
                      },
                      "steps": [{ "step_no": 1, "action": "交给用户", "result": "转交用户引导" }],
                      "hand_to": "用户"
                    }
                  ],
                  "unassigned": [
                    {
                      "instance_id": "r03",
                      "seq": 1,
                      "position": "src/d1/15~20",
                      "status": "待汇总"
                    },
                    {
                      "instance_id": "r03",
                      "seq": 2,
                      "position": "src/d1/5~8",
                      "status": "已消去",
                      "eliminated_by_instance_id": "r02",
                      "eliminated_by_field": "mnote"
                    },
                    {
                      "instance_id": "r03",
                      "seq": 3,
                      "position": "src/d1/22~27",
                      "status": "已上报",
                      "reported_problem_id": "p1"
                    }
                  ],
                  "model_instances": [],
                  "ai_cache": [],
                  "ai_call_logs": []
                }
                """;
        return (ObjectNode) MAPPER.readTree(json);
    }

    /**
     * 构造通过真实 {@link ReconStateSeeder} + {@link ReconStateExporter} 导出的第 7 层 {@code unit.reconstruct}
     * 合成正例基线（含活跃根 {@code r01}、已作废历史节点 {@code r04}、列表叶子引用字段 {@code gpick}、历史已消去未归属记录、
     * 本次新增上报问题 {@code p2} 与新增 {@code ai_cache}/{@code ai_call_logs}）。
     */
    private static SyntheticCase buildValidLayer7ReconstructFixture() throws Exception {
        String preStateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/l7/item",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "子项",
                      "sentence": "子：{ctext}。",
                      "fields": [
                        { "identifier": "ctext", "name": "子文", "quantity": "必填", "type": "def/core/text", "description": "子文本" }
                      ]
                    },
                    {
                      "identifier": "def/l7/root",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "根单",
                      "sentence": "标题：{gtitle}[，备注：{gopt} | ，无备注]，标签：{gtags}，首签：{gpick}，子：{child}。",
                      "fields": [
                        { "identifier": "gtitle", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" },
                        { "identifier": "gopt", "name": "备注", "quantity": "可选", "type": "def/core/text", "description": "备注" },
                        {
                          "identifier": "gtags",
                          "name": "标签",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "type": "def/core/text",
                          "description": "标签"
                        },
                        { "identifier": "gpick", "name": "首签", "quantity": "必填", "ref_target": "gtags", "description": "选中标签" },
                        { "identifier": "child", "name": "子块", "quantity": "必填", "type": "def/l7/item@1" }
                      ]
                    }
                  ],
                  "designs": [],
                  "allocated_ids": ["r01", "r02", "r03", "r04"],
                  "executions": [
                    {
                      "execution_id": "r01",
                      "root_instance_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/l7/root@1",
                      "status": "执行中"
                    }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "doc_no": 1,
                      "source": "原始数据",
                      "content": "标题甲，签一，子文乙，闲话丙，旧话丁。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/l7/root@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "gtitle",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "标题甲",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        },
                        { "field": "gopt", "quantity": "可选", "status": "已确认" },
                        {
                          "field": "gtags",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r03",
                              "item_position": "inst/s1[r01]/gtags[r03]",
                              "value_kind": "字面量",
                              "value": "签一",
                              "source": { "kind": "原文", "materials": ["src/d1/5~6"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "gpick",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "引用",
                            "ref_position": "inst/s1[r01]/gtags[r03]",
                            "ref_target_id": "r03",
                            "source": { "kind": "原文", "materials": ["src/d1/5~6"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "child",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r02",
                            "source": { "kind": "原文", "materials": ["src/d1/8~14"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/l7/item@1",
                      "parent_instance_id": "r01",
                      "parent_field": "child",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "因问题 p1 重新生成",
                      "voided_by": "r02",
                      "materials": [{ "position": "src/d1/8~19", "source": "上层传下" }],
                      "fields": [
                        { "field": "ctext", "quantity": "必填", "status": "待处理" }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/l7/item@1",
                      "parent_instance_id": "r01",
                      "parent_field": "child",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1/8~14", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "ctext",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "子文乙",
                            "source": { "kind": "原文", "materials": ["src/d1/8~10"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "problem_no": 1,
                      "execution_id": "r01",
                      "kind": "遗漏",
                      "position": "inst/s1[r01]/child[r04]",
                      "found_at": { "kind": "核验", "name": "还原检查" },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "存在遗漏",
                        "evidence": ["src/d1/8~10"],
                        "reason": "历史已解决遗漏"
                      },
                      "steps": [{ "step_no": 1, "action": "重新生成实例", "result": "自动重试通过" }],
                      "outcome": "已解决（自动）"
                    }
                  ],
                  "unassigned": [
                    {
                      "instance_id": "r02",
                      "seq": 1,
                      "position": "src/d1/1~3",
                      "status": "已消去",
                      "eliminated_by_instance_id": "r01",
                      "eliminated_by_field": "gtitle"
                    },
                    {
                      "instance_id": "r04",
                      "seq": 1,
                      "position": "src/d1/16~18",
                      "status": "待汇总"
                    }
                  ],
                  "model_instances": [],
                  "ai_cache": [],
                  "ai_call_logs": []
                }
                """;

        ObjectNode before;
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            before = ReconStateSeeder.seed(
                    session.dataSource(),
                    MAPPER.readTree(preStateJson),
                    true,
                    UnitErrorCode.CAP_RECONSTRUCT
            );
        }

        ObjectNode after = before.deepCopy();
        // r01 完成终态还原检查：新上报 1 条未归属问题 p2，并置为 "已完成"
        ObjectNode r01After = findInstance(after.get("instances"), "r01");
        r01After.put("status", "已完成");

        ObjectNode newProbP2 = NF.objectNode();
        newProbP2.put("problem_id", "p2");
        newProbP2.put("problem_no", 2);
        newProbP2.put("execution_id", "r01");
        newProbP2.put("kind", "未归属");
        newProbP2.put("position_kind", "实例位置");
        newProbP2.put("position", "inst/s1[r01]");
        ObjectNode fa = NF.objectNode();
        fa.put("kind", "核验");
        fa.put("name", "还原检查");
        newProbP2.set("found_at", fa);
        ObjectNode jg = NF.objectNode();
        jg.put("kind", "判断");
        jg.put("conclusion", "未归属信息");
        ArrayNode ev = NF.arrayNode();
        ev.add("src/d1/12~14");
        jg.set("evidence", ev);
        jg.put("reason", "闲话丙不属于任何字段");
        newProbP2.set("judgment", jg);
        ArrayNode steps = NF.arrayNode();
        ObjectNode st1 = NF.objectNode();
        st1.put("step_no", 1);
        st1.put("action", "交给设计");
        st1.put("result", "汇总至根实例仍未归属，作为定义反馈交给设计");
        steps.add(st1);
        newProbP2.set("steps", steps);
        newProbP2.put("hand_to", "设计");
        newProbP2.put("outcome", "已交给设计");
        ((ArrayNode) after.get("problems")).add(newProbP2);

        ObjectNode newUna = NF.objectNode();
        newUna.put("instance_id", "r01");
        newUna.put("seq", 1);
        newUna.put("position", "src/d1/12~14");
        newUna.put("status", "已上报");
        newUna.put("eliminated", false);
        newUna.put("reported_problem_id", "p2");
        ((ArrayNode) after.get("unassigned")).add(newUna);

        appendSyntheticReconSuccessCacheAndLog(
                after,
                "r01",
                "inst/s1[r01]",
                "标题：标题甲，无备注，标签：签一，首签：签一，子：子：子文乙。"
        );

        ObjectNode input = NF.objectNode();
        input.put("instance_id", "r01");
        ObjectNode fakeAi = NF.objectNode();
        fakeAi.put("format", "baton-fake-ai/1");
        fakeAi.putArray("steps");
        input.set("fake_ai", fakeAi);

        ObjectNode ok = NF.objectNode();
        ok.set("instance", r01After.deepCopy());
        ok.put("status", "通过");
        ok.put("rendered_sentence", "标题：标题甲，无备注，标签：签一，首签：签一，子：子：子文乙。");
        ArrayNode cov = NF.arrayNode();
        ObjectNode c0 = NF.objectNode();
        c0.put("field", "gtitle");
        c0.put("quote", "标题甲");
        c0.put("position", "src/d1/1~3");
        cov.add(c0);
        ok.set("covered", cov);
        ok.putArray("omitted");
        ok.set("unassigned", after.get("unassigned").deepCopy());
        ArrayNode okProbs = NF.arrayNode();
        okProbs.add(newProbP2.deepCopy());
        ok.set("problems", okProbs);

        ObjectNode resp = NF.objectNode();
        resp.set("ok", ok);
        return new SyntheticCase(input, resp, before, after);
    }

    /**
     * 构造第 8 层 {@code run.execute} 合成正例基线：包含非目标已完成执行 {@code r08}（带已完成实例 {@code r08}）
     * 与本次从 {@code "已就绪"} 启动完结至 {@code "已结束 / 完成"} 的目标执行 {@code r01}（{@code r01 -> r02}）。
     */
    private static SyntheticCase buildValidLayer8ExecuteFixture() throws Exception {
        String preStateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/l8/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "叶项",
                      "sentence": "叶：{ltitle}。",
                      "fields": [
                        { "identifier": "ltitle", "name": "叶名", "quantity": "必填", "type": "def/core/text", "description": "叶标题" }
                      ]
                    },
                    {
                      "identifier": "def/l8/root",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "根项",
                      "sentence": "根：{gtitle}，含{child}。",
                      "fields": [
                        { "identifier": "gtitle", "name": "根名", "quantity": "必填", "type": "def/core/text", "description": "根标题" },
                        { "identifier": "child", "name": "子项", "quantity": "必填", "type": "def/l8/leaf@1" }
                      ]
                    }
                  ],
                  "designs": [],
                  "allocated_ids": ["r01", "r08"],
                  "executions": [
                    {
                      "execution_id": "r08",
                      "root_instance_id": "r08",
                      "stage": "s_other",
                      "entry_type": "def/l8/leaf@1",
                      "status": "已结束",
                      "outcome": "完成"
                    },
                    {
                      "execution_id": "r01",
                      "root_instance_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/l8/root@1",
                      "status": "已就绪"
                    }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r08",
                      "doc": "src/d1",
                      "doc_no": 1,
                      "source": "原始数据",
                      "content": "其他执行原文。"
                    },
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "doc_no": 1,
                      "source": "原始数据",
                      "content": "根甲，叶乙，多余丙。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r08",
                      "execution_id": "r08",
                      "type": "def/l8/leaf@1",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "ltitle",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "其他叶",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    }
                  ],
                  "problems": [],
                  "unassigned": [],
                  "model_instances": [],
                  "ai_cache": [],
                  "ai_call_logs": []
                }
                """;

        String afterStateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/l8/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "叶项",
                      "sentence": "叶：{ltitle}。",
                      "fields": [
                        { "identifier": "ltitle", "name": "叶名", "quantity": "必填", "type": "def/core/text", "description": "叶标题" }
                      ]
                    },
                    {
                      "identifier": "def/l8/root",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "根项",
                      "sentence": "根：{gtitle}，含{child}。",
                      "fields": [
                        { "identifier": "gtitle", "name": "根名", "quantity": "必填", "type": "def/core/text", "description": "根标题" },
                        { "identifier": "child", "name": "子项", "quantity": "必填", "type": "def/l8/leaf@1" }
                      ]
                    }
                  ],
                  "designs": [],
                  "allocated_ids": ["r01", "r08", "r02"],
                  "executions": [
                    {
                      "execution_id": "r08",
                      "root_instance_id": "r08",
                      "stage": "s_other",
                      "entry_type": "def/l8/leaf@1",
                      "status": "已结束",
                      "outcome": "完成"
                    },
                    {
                      "execution_id": "r01",
                      "root_instance_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/l8/root@1",
                      "status": "已结束",
                      "outcome": "完成"
                    }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r08",
                      "doc": "src/d1",
                      "doc_no": 1,
                      "source": "原始数据",
                      "content": "其他执行原文。"
                    },
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "doc_no": 1,
                      "source": "原始数据",
                      "content": "根甲，叶乙，多余丙。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r08",
                      "execution_id": "r08",
                      "type": "def/l8/leaf@1",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "ltitle",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "其他叶",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/l8/root@1",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "gtitle",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "根甲",
                            "source": { "kind": "原文", "materials": ["src/d1/1~2"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "child",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r02",
                            "source": { "kind": "原文", "materials": ["src/d1/4~10"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/l8/leaf@1",
                      "parent_instance_id": "r01",
                      "parent_field": "child",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1/4~10", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "ltitle",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "叶乙",
                            "source": { "kind": "原文", "materials": ["src/d1/4~5"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "problem_no": 1,
                      "execution_id": "r01",
                      "kind": "未归属",
                      "position": "inst/s1[r01]/child[r02]",
                      "found_at": { "kind": "核验", "name": "还原检查" },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "未归属信息",
                        "evidence": ["src/d1/7~9"],
                        "reason": "多余丙未归属"
                      },
                      "steps": [{ "step_no": 1, "action": "交给设计", "result": "汇总至根实例仍未归属，作为定义反馈交给设计" }],
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    }
                  ],
                  "unassigned": [
                    {
                      "instance_id": "r02",
                      "seq": 1,
                      "position": "src/d1/7~9",
                      "status": "已上报",
                      "reported_problem_id": "p1"
                    }
                  ],
                  "model_instances": [],
                  "ai_cache": [],
                  "ai_call_logs": []
                }
                """;

        ObjectNode before;
        ObjectNode after;
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            before = ReconStateSeeder.seed(ds, MAPPER.readTree(preStateJson), true, RunErrorCode.CAP_EXECUTE);
            resetSandbox(ds);
            after = ReconStateSeeder.seed(ds, MAPPER.readTree(afterStateJson), true, RunErrorCode.CAP_EXECUTE);
        }

        appendSyntheticReconSuccessCacheAndLog(after, "r01", "inst/s1[r01]/child[r02]", "叶：叶乙。");
        appendSyntheticReconSuccessCacheAndLog(after, "r01", "inst/s1[r01]", "根：根甲，含叶：叶乙。");

        ObjectNode input = NF.objectNode();
        input.put("execution_id", "r01");
        ArrayNode mats = NF.arrayNode();
        mats.add("src/d1");
        input.set("materials", mats);
        ObjectNode fakeAi = NF.objectNode();
        fakeAi.put("format", "baton-fake-ai/1");
        fakeAi.putArray("steps");
        input.set("fake_ai", fakeAi);

        ObjectNode ok = NF.objectNode();
        ok.set("execution", after.get("executions").get(1).deepCopy());
        ok.put("root_instance_id", "r01");
        ok.put("rendered_root", "根：根甲，含叶：叶乙。");
        ArrayNode execInsts = NF.arrayNode();
        execInsts.add(after.get("instances").get(1).deepCopy());
        execInsts.add(after.get("instances").get(2).deepCopy());
        ok.set("instances", execInsts);
        ok.set("problems", after.get("problems").deepCopy());
        ok.set("unassigned", after.get("unassigned").deepCopy());

        ObjectNode resp = NF.objectNode();
        resp.set("ok", ok);
        return new SyntheticCase(input, resp, before, after);
    }

    private static void appendSyntheticReconSuccessCacheAndLog(
            ObjectNode stateNode,
            String executionId,
            String instancePosition,
            String renderedSentence
    ) {
        ObjectNode canonInp = NF.objectNode();
        canonInp.put("rendered_sentence", renderedSentence);
        ArrayNode mats = NF.arrayNode();
        mats.add("原文");
        canonInp.set("materials", mats);
        canonInp.putArray("fields");

        ObjectNode canonOut = NF.objectNode();
        canonOut.putArray("covered");
        canonOut.putArray("omitted");
        canonOut.putArray("unassigned");

        String fp = AiCacheFingerprints.computeFingerprint(
                AiCallKind.VERIFY_RECONSTRUCTION,
                "v1",
                "fake-default",
                canonInp
        );
        String prompt = PromptTemplateLoader.formatDeterministicTracePrompt(
                AiCallKind.VERIFY_RECONSTRUCTION,
                "v1",
                CanonicalJsonPrinter.printCompactJsonNode(canonInp)
        );
        String reply = CanonicalJsonPrinter.printCompactJsonNode(canonOut);

        ObjectNode cacheItem = NF.objectNode();
        cacheItem.put("fingerprint", fp);
        cacheItem.put("call_kind", "还原检查");
        cacheItem.put("prompt_version", "v1");
        cacheItem.put("model_instance", "fake-default");
        cacheItem.set("canonical_input", canonInp);
        cacheItem.set("output", canonOut);
        ((ArrayNode) stateNode.get("ai_cache")).add(cacheItem);

        ObjectNode logItem = NF.objectNode();
        logItem.put("instance_key", "fake-default");
        logItem.put("provider_type", "FAKE");
        logItem.put("model_id", "fake-script");
        logItem.put("call_kind", "还原检查");
        logItem.put("prompt_version", "v1");
        logItem.put("fingerprint", fp);
        logItem.put("cache_hit", false);
        logItem.put("execution_id", executionId);
        logItem.put("instance_position", instancePosition);
        logItem.put("status", "SUCCESS");
        logItem.put("prompt", prompt);
        logItem.put("reply", reply);
        ((ArrayNode) stateNode.get("ai_call_logs")).add(logItem);
    }

    private static void appendSyntheticReconFailedLog(
            ObjectNode stateNode,
            String executionId,
            String instancePosition,
            String errorMessage
    ) {
        ObjectNode canonInp = NF.objectNode();
        canonInp.put("rendered_sentence", "句子。");
        ArrayNode mats = NF.arrayNode();
        mats.add("原文");
        canonInp.set("materials", mats);
        canonInp.putArray("fields");

        String fp = AiCacheFingerprints.computeFingerprint(
                AiCallKind.VERIFY_RECONSTRUCTION,
                "v1",
                "fake-default",
                canonInp
        );
        String prompt = PromptTemplateLoader.formatDeterministicTracePrompt(
                AiCallKind.VERIFY_RECONSTRUCTION,
                "v1",
                CanonicalJsonPrinter.printCompactJsonNode(canonInp)
        );

        ObjectNode logItem = NF.objectNode();
        logItem.put("instance_key", "fake-default");
        logItem.put("provider_type", "FAKE");
        logItem.put("model_id", "fake-script");
        logItem.put("call_kind", "还原检查");
        logItem.put("prompt_version", "v1");
        logItem.put("fingerprint", fp);
        logItem.put("cache_hit", false);
        logItem.put("execution_id", executionId);
        logItem.put("instance_position", instancePosition);
        logItem.put("status", "FAILED");
        logItem.put("prompt", prompt);
        logItem.put("reply", "{bad}");
        logItem.put("error_message", errorMessage);
        ((ArrayNode) stateNode.get("ai_call_logs")).add(logItem);
    }
}
