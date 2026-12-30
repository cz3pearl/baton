package me.mzj.baton.lang.unit.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.state.AiStateExporter;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.run.DependencyPredicates;
import me.mzj.baton.lang.unit.CompositeFieldResult;
import me.mzj.baton.lang.unit.DeferredCheckEntry;
import me.mzj.baton.lang.unit.ListFieldResult;
import me.mzj.baton.lang.unit.LookupResult;
import me.mzj.baton.lang.unit.RefFieldResult;
import me.mzj.baton.lang.unit.RegenerateResult;
import me.mzj.baton.lang.unit.RenderResult;
import me.mzj.baton.lang.unit.TypeCheckResult;
import me.mzj.baton.lang.unit.ValueFieldResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 阶段 5 第 B 级运行态（9 切片）确定性导出器及 {@code unit.value_field}、{@code unit.composite_field}、
 * {@code unit.list_field}、{@code unit.ref_field} 规范键序 {@code ok} JSON 构造器：
 * <ul>
 *   <li>状态快照固定 9 键顺序：
 *       {@code ["library", "allocated_ids", "executions", "material_docs", "instances", "problems", "model_instances", "ai_cache", "ai_call_logs"]}；</li>
 *   <li>{@code unit.value_field} 与 {@code unit.ref_field} 的 {@code ok} 固定 3 键顺序：
 *       {@code ["instance", "deferred_checks", "problems"]}；</li>
 *   <li>{@code unit.composite_field} 的 {@code ok} 在无子实例时固定 3 键顺序 {@code ["instance", "deferred_checks", "problems"]}，
 *       在有子实例时固定 5 键顺序 {@code ["instance", "child_instance", "child_args", "deferred_checks", "problems"]}
 *       （其中 {@code child_args[*]} 固定 3 键顺序 {@code ["param", "passing_mode", "value"]}，
 *       {@code deferred_checks[*]} 固定 4 键顺序 {@code ["at", "scope", "form", "reason"]}）；</li>
 *   <li>{@code unit.list_field} 的 {@code ok} 在 {@code childInstances == null} 时固定 3 键顺序
 *       {@code ["instance", "deferred_checks", "problems"]}，在 {@code childInstances != null} 时固定 4 键顺序
 *       {@code ["instance", "child_instances", "deferred_checks", "problems"]}。</li>
 * </ul>
 */
public final class UnitStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private UnitStateExporter() {
    }

    public static ObjectNode emptyState() {
        return appendEmptyAiThreeSlices(emptyBaseSixSlices());
    }

    public static ObjectNode read(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return JdbcTransactions.read(dataSource, UnitStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = exportBaseSixSlices(conn);
        return appendAiThreeSlices(conn, root);
    }

    /**
     * 构造前 6 键（{@code library}、{@code allocated_ids}、{@code executions}、{@code material_docs}、
     * {@code instances}、{@code problems}）的空快照切片（供第 B/C 级导出器同源复用）。
     */
    public static ObjectNode emptyBaseSixSlices() {
        return ProbStateExporter.emptyState();
    }

    /**
     * 在同一连接上读取前 6 键切片（供第 B/C 级导出器在同一一致性只读事务内拼装快照）。
     */
    public static ObjectNode exportBaseSixSlices(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        return ProbStateExporter.export(conn);
    }

    /**
     * 在目标快照对象末尾依次追加空的 {@code model_instances}、{@code ai_cache}、{@code ai_call_logs} 三切片。
     */
    public static ObjectNode appendEmptyAiThreeSlices(ObjectNode targetRoot) {
        Objects.requireNonNull(targetRoot, "targetRoot");
        targetRoot.putArray("model_instances");
        targetRoot.putArray("ai_cache");
        targetRoot.putArray("ai_call_logs");
        return targetRoot;
    }

    /**
     * 在同一连接上读取并依次追加 {@code model_instances}、{@code ai_cache}、{@code ai_call_logs} 三切片。
     */
    public static ObjectNode appendAiThreeSlices(Connection conn, ObjectNode targetRoot) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(targetRoot, "targetRoot");
        return AiStateExporter.appendAiSlices(conn, targetRoot);
    }

    public static ObjectNode toDeferredCheckJson(DeferredCheckEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode out = NF.objectNode();
        out.put("at", entry.at());
        out.put("scope", entry.scope());
        out.put("form", entry.form());
        out.put("reason", entry.reason());
        return out;
    }

    public static ObjectNode toChildArgumentBindingJson(DependencyPredicates.ChildArgumentBinding binding) {
        Objects.requireNonNull(binding, "binding");
        ObjectNode out = NF.objectNode();
        out.put("param", binding.param());
        out.put("passing_mode", binding.passingMode());
        out.set("value", binding.value());
        return out;
    }

    public static ObjectNode toValueFieldResultJson(ValueFieldResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));

        ArrayNode defArr = NF.arrayNode(result.deferredChecks().size());
        for (DeferredCheckEntry entry : result.deferredChecks()) {
            defArr.add(toDeferredCheckJson(entry));
        }
        out.set("deferred_checks", defArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toCompositeFieldResultJson(CompositeFieldResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));

        if (result.childInstance() != null) {
            out.set("child_instance", InstStateExporter.toInstanceJson(result.childInstance()));
            ArrayNode childArgsArr = NF.arrayNode(result.childArgs().size());
            for (DependencyPredicates.ChildArgumentBinding arg : result.childArgs()) {
                childArgsArr.add(toChildArgumentBindingJson(arg));
            }
            out.set("child_args", childArgsArr);
        }

        ArrayNode defArr = NF.arrayNode(result.deferredChecks().size());
        for (DeferredCheckEntry entry : result.deferredChecks()) {
            defArr.add(toDeferredCheckJson(entry));
        }
        out.set("deferred_checks", defArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toRefFieldResultJson(RefFieldResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));

        ArrayNode defArr = NF.arrayNode(result.deferredChecks().size());
        for (DeferredCheckEntry entry : result.deferredChecks()) {
            defArr.add(toDeferredCheckJson(entry));
        }
        out.set("deferred_checks", defArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toLookupResultJson(LookupResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));
        out.put("resolution", result.resolution());

        ArrayNode defArr = NF.arrayNode(result.deferredChecks().size());
        for (DeferredCheckEntry entry : result.deferredChecks()) {
            defArr.add(toDeferredCheckJson(entry));
        }
        out.set("deferred_checks", defArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toListFieldResultJson(ListFieldResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));

        if (result.childInstances() != null) {
            ArrayNode childrenArr = NF.arrayNode(result.childInstances().size());
            for (InstanceSnapshot child : result.childInstances()) {
                childrenArr.add(InstStateExporter.toInstanceJson(child));
            }
            out.set("child_instances", childrenArr);
        }

        ArrayNode defArr = NF.arrayNode(result.deferredChecks().size());
        for (DeferredCheckEntry entry : result.deferredChecks()) {
            defArr.add(toDeferredCheckJson(entry));
        }
        out.set("deferred_checks", defArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toCheckItemResultJson(TypeCheckResult.CheckItemResult item) {
        Objects.requireNonNull(item, "item");
        ObjectNode out = NF.objectNode();
        out.put("check_index", item.checkIndex());
        out.put("at", item.at());
        out.put("form", item.form());
        out.put("status", item.status());
        if (item.evalResult() != null) {
            out.put("eval_result", item.evalResult());
        }
        if (item.problemId() != null) {
            out.put("problem_id", item.problemId());
        }
        if (item.retriedFields() != null) {
            ArrayNode retriedArr = NF.arrayNode(item.retriedFields().size());
            for (String f : item.retriedFields()) {
                retriedArr.add(f);
            }
            out.set("retried_fields", retriedArr);
            out.put("retry_resolved", item.retryResolved());
        }
        return out;
    }

    public static ObjectNode toTypeCheckResultJson(TypeCheckResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));

        ArrayNode crArr = NF.arrayNode(result.checkResults().size());
        for (TypeCheckResult.CheckItemResult item : result.checkResults()) {
            crArr.add(toCheckItemResultJson(item));
        }
        out.set("check_results", crArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toRegeneratedFieldEntryJson(RegenerateResult.RegeneratedFieldEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode out = NF.objectNode();
        out.put("instance_id", entry.instanceId());
        out.put("field", entry.field());
        out.put("position", entry.position());
        out.put("reason", entry.reason());
        out.put("after_status", entry.afterStatus());
        return out;
    }

    public static ObjectNode toRegenerateResultJson(RegenerateResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.put("regenerated", result.regenerated());
        if (result.regenerated()) {
            out.put("new_target_instance_id", result.newTargetInstanceId());
        }

        ArrayNode voidedArr = NF.arrayNode(result.voidedIds().size());
        for (String vid : result.voidedIds()) {
            voidedArr.add(vid);
        }
        out.set("voided_ids", voidedArr);

        ArrayNode regenFieldsArr = NF.arrayNode(result.regeneratedFields().size());
        for (RegenerateResult.RegeneratedFieldEntry rf : result.regeneratedFields()) {
            regenFieldsArr.add(toRegeneratedFieldEntryJson(rf));
        }
        out.set("regenerated_fields", regenFieldsArr);

        out.put("cache_hit_count", result.cacheHitCount());

        ArrayNode instArr = NF.arrayNode(result.instances().size());
        for (InstanceSnapshot inst : result.instances()) {
            instArr.add(InstStateExporter.toInstanceJson(inst));
        }
        out.set("instances", instArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toRenderResultJson(RenderResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.put("instance_id", result.instanceId());
        out.put("position", result.position());
        out.put("type", result.type());
        out.put("rendered", result.rendered());
        return out;
    }
}
