package me.mzj.baton.execution;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiRuntimeService.ExecutionAiCallLogSnapshot;
import me.mzj.baton.lang.cases.LinkCapabilities;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.run.RunRuntimeService;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.ReconStateExporter;
import me.mzj.baton.lang.src.SrcRuntimeService.ExecutionMaterialDocSnapshot;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot;
import me.mzj.baton.lang.unit.GuideQuestionResult;
import me.mzj.baton.lang.unit.RunAnnotationRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 链接、执行计划与阶段 5/6 执行运行态 HTTP 接口响应 JSON 构造器（计划 3.4、5.9、6.2 & 6.4，严格按 {@code docs/design/execution-plan-api.md} 固定键序构造，
 * 可选无值字段直接省略，绝不写 {@code null}）。
 */
public final class ExecutionPlanJsonFormatter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    /**
     * 附带单一真源按值渲染句子的复合实例运行态条目。
     */
    public record RenderedCompositeInstance(
            InstanceSnapshot snapshot,
            String renderedSentence
    ) {
        public RenderedCompositeInstance {
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(renderedSentence, "renderedSentence");
        }
    }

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

    /**
     * 按顶层固定键序 {@code ["guide", "runtime"]} 构造 {@code POST /api/executions/guide-question} 响应对象
     * （{@code guide} 与 {@code unit.guide_question} 的 {@code ok} 字段与键序完全同源一致）。
     */
    public static ObjectNode formatGuideQuestionResponse(
            GuideQuestionResult guideResult,
            ObjectNode runtime
    ) {
        Objects.requireNonNull(guideResult, "guideResult");
        Objects.requireNonNull(runtime, "runtime");
        ObjectNode out = NF.objectNode();
        out.set("guide", GuideStateExporter.toGuideQuestionResultJson(guideResult));
        out.set("runtime", runtime);
        return out;
    }

    /**
     * 按顶层固定键序 {@code ["execution", "active_root_instance_id"?, "rendered_root"?,
     * "pending_missing_confirmation"?, "type_metadata", "material_docs", "instances", "problems",
     * "unassigned", "annotations", "ai_call_summary", "ai_call_logs"]}
     * 构造执行运行态响应对象（未启动态固定 9 键，常规已启动及已结束态固定 11 键，待人工确认暂缺收敛态固定 12 键；无值条件键一律省略，绝不输出 {@code null}）。
     */
    public static ObjectNode formatExecutionRuntime(
            ExecutionMetadataRow executionMeta,
            String activeRootInstanceId,
            String renderedRoot,
            Map<String, CompositeTypeDef> typeMetadataByType,
            List<ExecutionMaterialDocSnapshot> materialDocs,
            List<RenderedCompositeInstance> renderedInstances,
            List<ProblemSnapshot> problems,
            List<UnassignedRowSnapshot> unassigned,
            List<AnnotationRowSnapshot> annotations,
            List<ExecutionAiCallLogSnapshot> aiCallLogs
    ) {
        return formatExecutionRuntime(
                executionMeta,
                activeRootInstanceId,
                renderedRoot,
                typeMetadataByType,
                materialDocs,
                renderedInstances,
                problems,
                unassigned,
                annotations,
                aiCallLogs,
                null
        );
    }

    /**
     * 带可选待确认暂缺切片 {@code pendingMissingConfirmation} 的执行运行态响应构造重载（步骤 6.4）。
     */
    public static ObjectNode formatExecutionRuntime(
            ExecutionMetadataRow executionMeta,
            String activeRootInstanceId,
            String renderedRoot,
            Map<String, CompositeTypeDef> typeMetadataByType,
            List<ExecutionMaterialDocSnapshot> materialDocs,
            List<RenderedCompositeInstance> renderedInstances,
            List<ProblemSnapshot> problems,
            List<UnassignedRowSnapshot> unassigned,
            List<AnnotationRowSnapshot> annotations,
            List<ExecutionAiCallLogSnapshot> aiCallLogs,
            RunRuntimeService.PendingMissingConfirmation pendingMissingConfirmation
    ) {
        Objects.requireNonNull(executionMeta, "executionMeta");
        Objects.requireNonNull(typeMetadataByType, "typeMetadataByType");
        Objects.requireNonNull(materialDocs, "materialDocs");
        Objects.requireNonNull(renderedInstances, "renderedInstances");
        Objects.requireNonNull(problems, "problems");
        Objects.requireNonNull(unassigned, "unassigned");
        Objects.requireNonNull(annotations, "annotations");
        Objects.requireNonNull(aiCallLogs, "aiCallLogs");
        if ((activeRootInstanceId == null) != (renderedRoot == null)) {
            throw new IllegalArgumentException("activeRootInstanceId 与 renderedRoot 必须成对同时出现或同时省略");
        }

        ObjectNode out = NF.objectNode();
        out.set("execution", formatExecutionMetadata(executionMeta));
        if (activeRootInstanceId != null) {
            out.put("active_root_instance_id", activeRootInstanceId);
            out.put("rendered_root", renderedRoot);
            if (pendingMissingConfirmation != null
                    && executionMeta.record().status() == ExecutionStatus.RUNNING) {
                out.set(
                        "pending_missing_confirmation",
                        formatPendingMissingConfirmation(pendingMissingConfirmation)
                );
            }
        }

        ObjectNode typeMetaObj = NF.objectNode();
        for (Map.Entry<String, CompositeTypeDef> entry : typeMetadataByType.entrySet()) {
            typeMetaObj.set(entry.getKey(), formatTypeMetadataEntry(entry.getKey(), entry.getValue()));
        }
        out.set("type_metadata", typeMetaObj);

        ArrayNode docsArr = NF.arrayNode(materialDocs.size());
        for (ExecutionMaterialDocSnapshot doc : materialDocs) {
            docsArr.add(formatMaterialDocSnapshot(doc));
        }
        out.set("material_docs", docsArr);

        ArrayNode instArr = NF.arrayNode(renderedInstances.size());
        for (RenderedCompositeInstance item : renderedInstances) {
            ObjectNode instJson = InstStateExporter.toInstanceJson(item.snapshot());
            instJson.put("rendered_sentence", item.renderedSentence());
            instArr.add(instJson);
        }
        out.set("instances", instArr);

        ArrayNode probArr = NF.arrayNode(problems.size());
        for (ProblemSnapshot prob : problems) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);

        ArrayNode unassignedArr = NF.arrayNode(unassigned.size());
        for (UnassignedRowSnapshot row : unassigned) {
            unassignedArr.add(ReconStateExporter.toUnassignedJson(row));
        }
        out.set("unassigned", unassignedArr);

        ArrayNode annotationsArr = NF.arrayNode(annotations.size());
        for (AnnotationRowSnapshot row : annotations) {
            annotationsArr.add(RunAnnotationRepository.toAnnotationJson(row));
        }
        out.set("annotations", annotationsArr);

        int totalCalls = aiCallLogs.size();
        int cacheHitCalls = 0;
        int succeededCalls = 0;
        int failedCalls = 0;
        ArrayNode logsArr = NF.arrayNode(totalCalls);
        for (int i = 0; i < totalCalls; i++) {
            ExecutionAiCallLogSnapshot log = aiCallLogs.get(i);
            if (log.cacheHit()) {
                cacheHitCalls++;
            }
            if ("SUCCESS".equals(log.status())) {
                succeededCalls++;
            } else if ("FAILED".equals(log.status())) {
                failedCalls++;
            } else {
                throw new IllegalStateException("未知的 ai_call_log.status 取值: " + log.status());
            }
            logsArr.add(formatAiCallLogSnapshot(i + 1, log));
        }

        ObjectNode summaryNode = NF.objectNode();
        summaryNode.put("total_calls", totalCalls);
        summaryNode.put("cache_hit_calls", cacheHitCalls);
        summaryNode.put("model_invoked_calls", totalCalls - cacheHitCalls);
        summaryNode.put("succeeded_calls", succeededCalls);
        summaryNode.put("failed_calls", failedCalls);
        out.set("ai_call_summary", summaryNode);
        out.set("ai_call_logs", logsArr);

        return out;
    }

    private static ObjectNode formatPendingMissingConfirmation(
            RunRuntimeService.PendingMissingConfirmation pending
    ) {
        ObjectNode out = NF.objectNode();
        ArrayNode missingArr = NF.arrayNode(pending.missingFields().size());
        for (String mf : pending.missingFields()) {
            missingArr.add(mf);
        }
        out.set("missing_fields", missingArr);

        ArrayNode deferredArr = NF.arrayNode(pending.deferredChecks().size());
        for (String dc : pending.deferredChecks()) {
            deferredArr.add(dc);
        }
        out.set("deferred_checks", deferredArr);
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

    private static ObjectNode formatTypeMetadataEntry(String typeName, CompositeTypeDef def) {
        ObjectNode out = NF.objectNode();
        out.put("type", typeName);
        out.put("name", def.name());
        out.put("sentence", def.sentence());

        ObjectNode fieldsObj = NF.objectNode();
        for (FieldDef f : def.fields()) {
            ObjectNode fNode = NF.objectNode();
            fNode.put("name", f.name());
            fNode.put("quantity", f.quantity().label());
            if (f.type() != null) {
                fNode.put("type", f.type().format());
            } else {
                fNode.put("ref_target", f.refTarget().format());
            }
            fieldsObj.set(f.identifier().format(), fNode);
        }
        out.set("fields", fieldsObj);
        return out;
    }

    private static ObjectNode formatMaterialDocSnapshot(ExecutionMaterialDocSnapshot doc) {
        ObjectNode out = NF.objectNode();
        out.put("doc", doc.doc());
        out.put("doc_no", doc.docNo());
        out.put("source", doc.source().label());
        out.put("char_count", doc.charCount());
        if (doc.replacesDoc() != null) {
            out.put("replaces_doc", doc.replacesDoc());
        }
        if (doc.replacedBy() != null) {
            out.put("replaced_by", doc.replacedBy());
        }
        out.put("created_at", doc.createdAt());
        out.put("content", doc.content());
        return out;
    }

    private static ObjectNode formatAiCallLogSnapshot(int seq, ExecutionAiCallLogSnapshot log) {
        ObjectNode out = NF.objectNode();
        out.put("seq", seq);
        out.put("log_id", log.id());
        if (log.callKind() != null) {
            out.put("call_kind", log.callKind());
        }
        if (log.promptVersion() != null) {
            out.put("prompt_version", log.promptVersion());
        }
        if (log.instanceKey() != null) {
            out.put("instance_key", log.instanceKey());
        }
        if (log.providerType() != null) {
            out.put("provider_type", log.providerType());
        }
        if (log.modelId() != null) {
            out.put("model_id", log.modelId());
        }
        out.put("cache_hit", log.cacheHit());
        if (log.fingerprint() != null) {
            out.put("fingerprint", log.fingerprint());
        }
        if (log.instancePosition() != null) {
            out.put("instance_position", log.instancePosition());
        }
        out.put("status", log.status());
        out.put("duration_ms", log.durationMs());
        out.put("created_at", log.createdAt());
        out.put("prompt", log.prompt());
        if (log.reply() != null) {
            out.put("reply", log.reply());
        }
        if (log.errorMessage() != null) {
            out.put("error_message", log.errorMessage());
        }
        return out;
    }
}
