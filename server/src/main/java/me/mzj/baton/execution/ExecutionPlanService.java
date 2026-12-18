package me.mzj.baton.execution;

import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.execution.ExecutionPlanRequestParser.ExpectedCurrent;
import me.mzj.baton.execution.ExecutionPlanRequestParser.PrepareRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.PreviewRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.VoidRequest;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;
import me.mzj.baton.lang.link.RunIdentAllocator;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.typelibrary.TypeLibraryLock;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 链接与执行计划业务服务（计划 3.4，单实例部署，见 {@code docs/design/execution-plan-api.md}）：
 * <ul>
 *   <li>与 {@code TypeLibraryService} 共用同一把公平锁单例 {@link TypeLibraryLock} 全程串行；</li>
 *   <li>锁外完成严格 UTF-8/JSON、未知键、确认依据子对象与查询参数词法校验，非法输入不占用全局锁；</li>
 *   <li>锁内通过 {@link JdbcTransactions#read} / {@link JdbcTransactions#write} 获取连接、执行全部 SQL、
 *       提交或回滚事务并关闭归还连接之后才释放锁；</li>
 *   <li>准备执行（{@link #prepare}）在同一写事务内重算链接与规范计划文本比对 {@code expected_preview}，
 *       不一致立即回滚报 {@code 409 PLAN_PREVIEW_STALE}（零 {@code run_ident} 消耗）；</li>
 *   <li>读取计划（{@link #getExecutionPlan}）直接从 {@code run_plan.plan_json} 原样读取并反序列化，绝不在读时按当前类型库重算（V9）；</li>
 *   <li>作废执行（{@link #voidExecution}）在同一写事务内 {@code FOR UPDATE} 锁定比对 {@code expected_current}，
 *       不一致回滚报 {@code 409 EXECUTION_STATE_CHANGED}，已结束报 {@code 409 EXECUTION_ALREADY_ENDED}。</li>
 * </ul>
 */
@Service
public class ExecutionPlanService {

    private final DataSource dataSource;
    private final TypeLibraryLock sharedLock;

    public ExecutionPlanService(DataSource dataSource, TypeLibraryLock sharedLock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.sharedLock = Objects.requireNonNull(sharedLock, "sharedLock");
    }

    public TypeLibraryLock sharedLock() {
        return sharedLock;
    }

    // ==================== 只读查询与预览（锁内连接生命周期） ====================

    public ObjectNode preview(byte[] rawBody) {
        PreviewRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readPreviewRequest(rawBody));
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            LinkCheckResult checkResult = LinkRuntimeService.checkLinkOnConnection(conn, req.entryType());
            if (!checkResult.linked()) {
                return ExecutionPlanJsonFormatter.formatPreviewFailed(checkResult);
            }
            ObjectNode plan = ExecutionPlanBuilder.build(checkResult);
            String planJson = CanonicalJsonPrinter.printJsonNode(plan);
            return ExecutionPlanJsonFormatter.formatPreviewPassed(checkResult, plan, planJson);
        }));
    }

    public ObjectNode listExecutions(String statusFilter) {
        ExecutionStatus parsedFilter = null;
        if (statusFilter != null && !statusFilter.isEmpty()) {
            try {
                parsedFilter = ExecutionStatus.fromLabel(statusFilter);
            } catch (IllegalArgumentException ex) {
                throw ExecutionPlanErrorMapper.linkError(
                        LinkErrorCode.FORMAT_VALUE_INVALID,
                        "status 参数只允许为“已创建”、“已就绪”、“执行中”或“已结束”: " + statusFilter
                );
            }
        }
        ExecutionStatus finalFilter = parsedFilter;
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            List<ExecutionMetadataRow> rows = LinkRuntimeService.queryExecutionMetadataList(conn, finalFilter, true);
            return ExecutionPlanJsonFormatter.formatExecutionList(rows);
        }));
    }

    public ObjectNode getExecutionDetail(String executionId) {
        validateExecutionIdQueryParam(executionId);
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            ExecutionMetadataRow row = LinkRuntimeService.queryExecutionMetadataByIdent(conn, executionId)
                    .orElseThrow(() -> new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到执行记录: " + executionId
                    ));
            return ExecutionPlanJsonFormatter.formatSingleExecution(row);
        }));
    }

    public ObjectNode getExecutionPlan(String executionId) {
        validateExecutionIdQueryParam(executionId);
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            StoredPlanSnapshotRow snapshot = LinkRuntimeService.queryStoredPlanSnapshotByIdent(conn, executionId);
            return ExecutionPlanJsonFormatter.formatStoredPlan(snapshot);
        }));
    }

    // ==================== 带确认依据的写操作（锁与同一写事务内重算核对） ====================

    public ObjectNode prepare(byte[] rawBody) {
        PrepareRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readPrepareRequest(rawBody));
        return withSharedLockAndTranslate(() -> JdbcTransactions.write(dataSource, conn -> {
            LinkCheckResult checkResult = LinkRuntimeService.checkLinkOnConnection(conn, req.entryType());
            if (!checkResult.linked()) {
                throw ExecutionPlanErrorMapper.apiError(
                        ExecutionPlanApiErrorCode.PLAN_PREVIEW_STALE,
                        "链接校验未通过，执行计划预览结果已过期，请重新预览后再确认保存"
                );
            }
            ObjectNode actualPlan = ExecutionPlanBuilder.build(checkResult);
            String actualPlanJson = CanonicalJsonPrinter.printJsonNode(actualPlan);
            if (!actualPlanJson.equals(req.expectedPreview().planJson())) {
                throw ExecutionPlanErrorMapper.apiError(
                        ExecutionPlanApiErrorCode.PLAN_PREVIEW_STALE,
                        "执行计划预览结果已过期，请重新预览后再确认保存"
                );
            }
            ExecutionMetadataRow meta = LinkRuntimeService.insertPlannedExecutionOnConnection(
                    conn,
                    req.stage(),
                    req.entryType(),
                    actualPlan,
                    actualPlanJson
            );
            return ExecutionPlanJsonFormatter.formatPreparePassed(meta, actualPlan, actualPlanJson);
        }));
    }

    public ObjectNode voidExecution(byte[] rawBody) {
        VoidRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readVoidRequest(rawBody));
        return withSharedLockAndTranslate(() -> JdbcTransactions.write(dataSource, conn -> {
            if (req.executionId().length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                throw new LinkException(
                        LinkErrorCode.EXECUTION_NOT_FOUND,
                        "未找到目标执行记录: " + req.executionId()
                );
            }
            ExecutionMetadataRow currentMeta = LinkRuntimeService
                    .queryExecutionMetadataByIdentForUpdate(conn, req.executionId())
                    .orElseThrow(() -> new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到目标执行记录: " + req.executionId()
                    ));

            if (req.supersededBy() != null) {
                if (req.supersededBy().length() > RunIdentAllocator.MAX_IDENT_LENGTH
                        || LinkRuntimeService.queryExecutionMetadataByIdent(conn, req.supersededBy()).isEmpty()) {
                    throw new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到 superseded_by 指向的执行记录: " + req.supersededBy()
                    );
                }
            }

            ExecutionRecord cur = currentMeta.record();
            ExpectedCurrent exp = req.expectedCurrent();
            if (!cur.stage().equals(exp.stage())
                    || !cur.entryType().equals(exp.entryType())
                    || cur.status() != exp.status()) {
                throw ExecutionPlanErrorMapper.apiError(
                        ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED,
                        "目标执行的当前状态已发生变化，与确认时的依据不一致: " + req.executionId()
                );
            }

            if (cur.status() == ExecutionStatus.ENDED) {
                throw new LinkException(
                        LinkErrorCode.EXECUTION_ALREADY_ENDED,
                        "执行记录已处于已结束状态，不能再次作废: " + req.executionId()
                );
            }

            LinkRuntimeService.voidExecutionOnConnection(conn, req.executionId(), req.supersededBy());
            ExecutionMetadataRow updated = LinkRuntimeService
                    .queryExecutionMetadataByIdent(conn, req.executionId())
                    .orElseThrow(() -> new IllegalStateException("作废后读取执行记录元数据失败: " + req.executionId()));
            return ExecutionPlanJsonFormatter.formatSingleExecution(updated);
        }));
    }

    // ==================== 内部辅助 ====================

    private <T> T withSharedLockAndTranslate(Supplier<T> action) {
        return translateBusinessErrors(() -> sharedLock.withLock(action));
    }

    private static <T> T translateBusinessErrors(Supplier<T> action) {
        try {
            return action.get();
        } catch (ExecutionPlanApiException ex) {
            throw ex;
        } catch (LinkException ex) {
            throw ExecutionPlanErrorMapper.fromLink(ex);
        }
    }

    private static void validateExecutionIdQueryParam(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw ExecutionPlanErrorMapper.linkError(
                    LinkErrorCode.EXECUTION_ID_INVALID,
                    "查询参数 execution_id 不符合实例标识规范: " + executionId
            );
        }
    }
}
