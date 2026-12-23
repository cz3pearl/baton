package me.mzj.baton.lang.prob.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.prob.FieldStateSummary;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemConfigEntry;
import me.mzj.baton.lang.prob.ProblemFoundAtKind;
import me.mzj.baton.lang.prob.ProblemJudgmentKind;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.FoundAtSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.JudgmentSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.ProblemStepEntry;
import me.mzj.baton.lang.prob.ResolveProblemResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 步骤 4.4 问题记录与字段状态联动阶段的统一规范状态导出器与响应 JSON 序列化器（{@code docs/tests/README.md} 三、8）：
 * <ul>
 *   <li>顶层固定 6 键规范键序 {@code ["library", "allocated_ids", "executions", "material_docs", "instances", "problems"]}
 *       （保持 {@code SrcStateExporter} 4 键、{@code InstStateExporter} 5 键隔离不变）；</li>
 *   <li>{@code problems} 严格按 {@code (run_execution.id ASC, run_problem.problem_no ASC)} 升序导出（不导出时间戳列）；</li>
 *   <li>集中维护 {@link ProblemConfigEntry}、{@link ProblemSnapshot}、{@link FieldStateSummary} 与 {@link ResolveProblemResult} 的精确固定键序。</li>
 * </ul>
 */
public final class ProbStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private ProbStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = InstStateExporter.emptyState();
        root.putArray("problems");
        return root;
    }

    public static ObjectNode read(DataSource dataSource) {
        return JdbcTransactions.read(dataSource, ProbStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = InstStateExporter.export(conn);
        ArrayNode problemsArr = NF.arrayNode();
        List<ProblemSnapshot> problems = ProbRuntimeService.queryAllProblemSnapshotsOrdered(conn);
        for (ProblemSnapshot snap : problems) {
            problemsArr.add(toProblemJson(snap));
        }
        root.set("problems", problemsArr);
        return root;
    }

    public static ObjectNode toConfigEntryJson(ProblemConfigEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode out = NF.objectNode();
        out.put("kind", entry.kind().label());
        out.put("phase", entry.phase().label());
        out.put("default_action", entry.defaultAction().code());
        out.put("default_treatment", entry.defaultTreatment());
        out.put("hand_to", entry.handTo().label());
        out.put("blocks_field", entry.blocksField());
        if (entry.blocksField() && entry.targetFieldStatus() != null) {
            out.put("target_field_status", entry.targetFieldStatus().label());
        }
        out.put("handler_registered", entry.handlerRegistered());
        return out;
    }

    public static ObjectNode toConfigEntriesJson(List<ProblemConfigEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        ObjectNode out = NF.objectNode();
        ArrayNode arr = NF.arrayNode();
        for (ProblemConfigEntry entry : entries) {
            arr.add(toConfigEntryJson(entry));
        }
        out.set("entries", arr);
        return out;
    }

    public static ObjectNode toSingleConfigEntryJson(ProblemConfigEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode out = NF.objectNode();
        out.set("entry", toConfigEntryJson(entry));
        return out;
    }

    public static ObjectNode toProblemJson(ProblemSnapshot snap) {
        Objects.requireNonNull(snap, "snap");
        ObjectNode out = NF.objectNode();
        out.put("problem_id", snap.problemId());
        out.put("problem_no", snap.problemNo());
        out.put("execution_id", snap.executionId());
        out.put("kind", snap.kind().label());
        out.put("position_kind", snap.positionKind().label());
        out.put("position", snap.position());
        if (!snap.candidateSources().isEmpty()) {
            ArrayNode candArr = NF.arrayNode();
            for (String mp : snap.candidateSources()) {
                candArr.add(mp);
            }
            out.set("candidate_sources", candArr);
        }
        out.set("found_at", toFoundAtJson(snap.foundAt()));
        out.set("judgment", toJudgmentJson(snap.judgment()));
        if (snap.causeProblemId() != null) {
            out.put("cause_problem_id", snap.causeProblemId());
        }

        ArrayNode stepsArr = NF.arrayNode();
        for (ProblemStepEntry step : snap.steps()) {
            ObjectNode stepNode = NF.objectNode();
            stepNode.put("step_no", step.stepNo());
            stepNode.put("action", step.action());
            stepNode.put("result", step.result());
            stepsArr.add(stepNode);
        }
        out.set("steps", stepsArr);

        if (snap.handTo() != null) {
            out.put("hand_to", snap.handTo().label());
        }
        if (snap.outcome() != null) {
            out.put("outcome", snap.outcome().label());
        }
        return out;
    }

    public static ObjectNode toFieldStateSummaryJson(FieldStateSummary summary) {
        Objects.requireNonNull(summary, "summary");
        ObjectNode out = NF.objectNode();
        out.put("instance_id", summary.instanceId());
        out.put("field", summary.field());
        out.put("position", summary.position());
        out.put("status", summary.status().label());
        if (summary.blockedByProblem() != null) {
            out.put("blocked_by_problem", summary.blockedByProblem());
        }
        if (summary.providedBy() != null) {
            out.put("provided_by", summary.providedBy());
        }
        if (summary.provideWhen() != null) {
            out.put("provide_when", summary.provideWhen());
        }
        return out;
    }

    public static ObjectNode toResolveResultJson(ResolveProblemResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("problem", toProblemJson(result.problem()));
        ArrayNode updatedArr = NF.arrayNode();
        for (FieldStateSummary summary : result.updatedFields()) {
            updatedArr.add(toFieldStateSummaryJson(summary));
        }
        out.set("updated_fields", updatedArr);
        return out;
    }

    public static ObjectNode toProblemListJson(String executionId, List<ProblemSnapshot> problems) {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(problems, "problems");
        ObjectNode out = NF.objectNode();
        out.put("execution_id", executionId);
        ArrayNode probsArr = NF.arrayNode();
        for (ProblemSnapshot snap : problems) {
            probsArr.add(toProblemJson(snap));
        }
        out.set("problems", probsArr);
        return out;
    }

    private static ObjectNode toFoundAtJson(FoundAtSnapshot fa) {
        ObjectNode out = NF.objectNode();
        out.put("kind", fa.kind().label());
        if (fa.kind() == ProblemFoundAtKind.CHECK) {
            out.put("position", fa.position());
            if (fa.checkText() != null) {
                out.put("check_text", fa.checkText());
            }
        } else {
            out.put("name", fa.name());
        }
        return out;
    }

    private static ObjectNode toJudgmentJson(JudgmentSnapshot jg) {
        ObjectNode out = NF.objectNode();
        out.put("kind", jg.kind().label());
        if (jg.kind() == ProblemJudgmentKind.SYSTEM_EXPR) {
            out.put("expression", jg.expression());
            out.put("result", jg.result().label());
        } else {
            out.put("conclusion", jg.conclusion());
            if (!jg.evidence().isEmpty()) {
                ArrayNode evArr = NF.arrayNode();
                for (String ev : jg.evidence()) {
                    evArr.add(ev);
                }
                out.set("evidence", evArr);
            }
            out.put("reason", jg.reason());
        }
        return out;
    }
}
