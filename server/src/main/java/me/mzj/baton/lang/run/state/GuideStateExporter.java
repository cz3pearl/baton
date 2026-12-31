package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.run.AnswerRunResult;
import me.mzj.baton.lang.run.ConfirmMissingTempResult;
import me.mzj.baton.lang.run.MarkMissingTempResult;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot;
import me.mzj.baton.lang.unit.GuideQuestionResult;
import me.mzj.baton.lang.unit.RunAnnotationRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;
import me.mzj.baton.lang.unit.state.UnitStateExporter;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 步骤 6.2 第 D 级运行态（{@code V5}–{@code V14}）确定性 11 键状态快照导出器及
 * {@code unit.guide_question}、{@code run.answer_local}、{@code run.mark_missing_temp} 规范键序 JSON 序列化器
 * （{@code docs/tests/README.md} 三、10（三）–（七），对齐 {@code reference_unit.py#GuideRuntime.export_state}）：
 * <ul>
 *   <li>在 {@link JdbcTransactions#readConsistentSnapshot}（{@code REPEATABLE_READ} 一致性只读事务）内按固定 11 键顺序导出快照：
 *       {@code ["library", "allocated_ids", "executions", "material_docs", "instances", "problems", "unassigned", "annotations", "model_instances", "ai_cache", "ai_call_logs"]}；</li>
 *   <li>{@code annotations} 数组按 {@code run_execution.id ASC}、同执行内 {@code annotation_no ASC} 排列，每项由全局唯一真源
 *       {@link RunAnnotationRepository#toAnnotationJson(AnnotationRowSnapshot)} 序列化。</li>
 * </ul>
 */
public final class GuideStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private GuideStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = UnitStateExporter.emptyBaseSixSlices();
        root.putArray("unassigned");
        root.putArray("annotations");
        return UnitStateExporter.appendEmptyAiThreeSlices(root);
    }

    public static ObjectNode read(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return JdbcTransactions.readConsistentSnapshot(dataSource, GuideStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = UnitStateExporter.exportBaseSixSlices(conn);
        root.set("unassigned", ReconStateExporter.exportUnassignedSlice(conn));
        root.set("annotations", exportAnnotationsSlice(conn));
        return UnitStateExporter.appendAiThreeSlices(conn, root);
    }

    public static ArrayNode exportAnnotationsSlice(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<AnnotationRowSnapshot> rows = RunAnnotationRepository.queryAllSnapshotsOrdered(conn);
        ArrayNode arr = NF.arrayNode(rows.size());
        for (AnnotationRowSnapshot row : rows) {
            arr.add(RunAnnotationRepository.toAnnotationJson(row));
        }
        return arr;
    }

    public static ObjectNode toGuideQuestionResultJson(GuideQuestionResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.put("execution_id", result.executionId());
        out.put("problem_id", result.problemId());
        out.put("asking_instance_id", result.askingInstanceId());
        out.put("asking_position", result.askingPosition());
        out.put("asking_field", result.askingField());
        out.put("fill_mode", result.fillMode());

        ArrayNode askedArr = NF.arrayNode(result.askedQuestions().size());
        for (String q : result.askedQuestions()) {
            askedArr.add(q);
        }
        out.set("asked_questions", askedArr);

        out.put("question", result.question());
        if ("选择".equals(result.fillMode()) && result.options() != null) {
            out.set("options", result.options().deepCopy());
        }
        return out;
    }

    public static ObjectNode toAnswerRunResultJson(AnswerRunResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("execution", LinkStateExporter.toExecutionJson(result.execution()));
        out.set("annotation", RunAnnotationRepository.toAnnotationJson(result.annotation()));
        out.put("root_instance_id", result.rootInstanceId());
        out.put("rendered_root", result.renderedRoot());
        appendRuntimeLists(out, result.instances(), result.problems(), result.unassigned(), result.annotations());
        return out;
    }

    public static ObjectNode toMarkMissingTempResultJson(MarkMissingTempResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("execution", LinkStateExporter.toExecutionJson(result.execution()));
        out.set("problem", ProbStateExporter.toProblemJson(result.problem()));

        ArrayNode missingArr = NF.arrayNode(result.missingFields().size());
        for (String mf : result.missingFields()) {
            missingArr.add(mf);
        }
        out.set("missing_fields", missingArr);

        ArrayNode deferredArr = NF.arrayNode(result.deferredChecks().size());
        for (String dc : result.deferredChecks()) {
            deferredArr.add(dc);
        }
        out.set("deferred_checks", deferredArr);

        out.put("root_instance_id", result.rootInstanceId());
        out.put("rendered_root", result.renderedRoot());
        appendRuntimeLists(out, result.instances(), result.problems(), result.unassigned(), result.annotations());
        return out;
    }

    public static ObjectNode toConfirmMissingTempResultJson(ConfirmMissingTempResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("execution", LinkStateExporter.toExecutionJson(result.execution()));
        out.put("decision", result.decision());

        ArrayNode missingArr = NF.arrayNode(result.confirmedMissingFields().size());
        for (String mf : result.confirmedMissingFields()) {
            missingArr.add(mf);
        }
        out.set("confirmed_missing_fields", missingArr);

        ArrayNode deferredArr = NF.arrayNode(result.confirmedDeferredChecks().size());
        for (String dc : result.confirmedDeferredChecks()) {
            deferredArr.add(dc);
        }
        out.set("confirmed_deferred_checks", deferredArr);

        out.put("root_instance_id", result.rootInstanceId());
        out.put("rendered_root", result.renderedRoot());
        appendRuntimeLists(out, result.instances(), result.problems(), result.unassigned(), result.annotations());
        return out;
    }

    private static void appendRuntimeLists(
            ObjectNode out,
            List<InstanceSnapshot> instances,
            List<ProblemSnapshot> problems,
            List<UnassignedRowSnapshot> unassigned,
            List<AnnotationRowSnapshot> annotations
    ) {
        ArrayNode instArr = NF.arrayNode(instances.size());
        for (InstanceSnapshot inst : instances) {
            instArr.add(InstStateExporter.toInstanceJson(inst));
        }
        out.set("instances", instArr);

        ArrayNode probArr = NF.arrayNode(problems.size());
        for (ProblemSnapshot p : problems) {
            probArr.add(ProbStateExporter.toProblemJson(p));
        }
        out.set("problems", probArr);

        ArrayNode unaArr = NF.arrayNode(unassigned.size());
        for (UnassignedRowSnapshot u : unassigned) {
            unaArr.add(ReconStateExporter.toUnassignedJson(u));
        }
        out.set("unassigned", unaArr);

        ArrayNode annArr = NF.arrayNode(annotations.size());
        for (AnnotationRowSnapshot a : annotations) {
            annArr.add(RunAnnotationRepository.toAnnotationJson(a));
        }
        out.set("annotations", annArr);
    }
}
