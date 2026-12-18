package me.mzj.baton.execution;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.LinkCapabilities;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;

import java.util.List;
import java.util.Objects;

/**
 * 链接与执行计划 HTTP 接口响应 JSON 构造器（计划 3.4，严格按 {@code docs/design/execution-plan-api.md} 固定键序构造，
 * 可选无值字段直接省略，绝不写 {@code null}）。
 */
public final class ExecutionPlanJsonFormatter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private ExecutionPlanJsonFormatter() {
    }

    public static ObjectNode formatPreviewFailed(LinkCheckResult failedResult) {
        Objects.requireNonNull(failedResult, "failedResult");
        if (failedResult.linked()) {
            throw new IllegalArgumentException("formatPreviewFailed 仅接受未通过的链接校验结果");
        }
        return LinkCapabilities.toLinkCheckOkJson(failedResult);
    }

    public static ObjectNode formatPreviewPassed(LinkCheckResult passedResult, ObjectNode plan, String planJson) {
        Objects.requireNonNull(passedResult, "passedResult");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(planJson, "planJson");
        if (!passedResult.linked()) {
            throw new IllegalArgumentException("formatPreviewPassed 仅接受通过的链接校验结果");
        }
        ObjectNode out = LinkCapabilities.toLinkCheckOkJson(passedResult);
        out.set("plan", plan);
        out.put("plan_json", planJson);
        return out;
    }

    public static ObjectNode formatPreparePassed(ExecutionMetadataRow meta, ObjectNode plan, String planJson) {
        Objects.requireNonNull(meta, "meta");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(planJson, "planJson");
        ObjectNode out = NF.objectNode();
        out.put("linked", true);
        out.set("execution", formatExecutionMetadata(meta));
        out.set("plan", plan);
        out.put("plan_json", planJson);
        return out;
    }

    public static ObjectNode formatExecutionList(List<ExecutionMetadataRow> rows) {
        Objects.requireNonNull(rows, "rows");
        ObjectNode out = NF.objectNode();
        ArrayNode arr = NF.arrayNode();
        for (ExecutionMetadataRow row : rows) {
            arr.add(formatExecutionMetadata(row));
        }
        out.set("executions", arr);
        return out;
    }

    public static ObjectNode formatSingleExecution(ExecutionMetadataRow row) {
        Objects.requireNonNull(row, "row");
        ObjectNode out = NF.objectNode();
        out.set("execution", formatExecutionMetadata(row));
        return out;
    }

    public static ObjectNode formatStoredPlan(StoredPlanSnapshotRow snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        ObjectNode out = NF.objectNode();
        out.set("execution", formatExecutionMetadata(snapshot.executionMeta()));
        out.put("format_version", snapshot.formatVersion());
        out.put("plan_created_at", snapshot.planCreatedAt());
        out.set("plan", snapshot.plan());
        out.put("plan_json", snapshot.rawPlanJson());
        return out;
    }

    public static ObjectNode formatExecutionMetadata(ExecutionMetadataRow row) {
        Objects.requireNonNull(row, "row");
        ExecutionRecord rec = row.record();
        ObjectNode node = NF.objectNode();
        node.put("execution_id", rec.executionId());
        node.put("root_instance_id", rec.rootInstanceId());
        node.put("stage", rec.stage());
        node.put("entry_type", rec.entryType());
        node.put("entry_type_name", row.entryTypeName());
        node.put("status", rec.status().label());
        if (rec.outcome() != null) {
            node.put("outcome", rec.outcome().label());
        }
        if (rec.supersededBy() != null) {
            node.put("superseded_by", rec.supersededBy());
        }
        node.put("has_plan", row.hasPlan());
        node.put("created_at", row.createdAt());
        node.put("updated_at", row.updatedAt());
        if (row.endedAt() != null) {
            node.put("ended_at", row.endedAt());
        }
        return node;
    }
}
