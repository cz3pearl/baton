package me.mzj.baton.lang.run;

import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstException;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.RecordProblemInput;
import me.mzj.baton.lang.prob.ResolveProblemInput;
import me.mzj.baton.lang.prob.ResolveProblemResult;
import me.mzj.baton.lang.src.SrcRuntimeService;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 单次写事务内的执行期连接上下文：统一持有已按主键加锁的 {@link Connection}、{@code executionRowId}、
 * {@link ExecutionRecord}、{@link PlanSnapshotIndex}、连接级无草稿 {@link JdbcTypeCatalog} 与下层服务引用，
 * 并在同连接上维护写后即失效刷新的活跃实例树、列表项引用链与问题列表快照。
 */
public final class ExecutionScheduleContext implements InstanceRenderContext {

    private final Connection connection;
    private final long executionRowId;
    private ExecutionRecord execution;
    private final PlanSnapshotIndex planIndex;
    private final JdbcTypeCatalog typeCatalog;
    private final SrcRuntimeService srcService;
    private final InstRuntimeService instService;
    private final ProbRuntimeService probService;

    private final Map<String, CompositeTypeDef> typeDefCache = new HashMap<>();
    private final List<AdvancedFieldRecord> advancedFields = new ArrayList<>();

    private boolean instancesDirty = true;
    private List<InstanceSnapshot> allCompositesOrdered = List.of();
    private Map<String, InstanceSnapshot> compositeById = Map.of();
    private Map<String, List<InstanceSnapshot>> activeChildrenByParentId = Map.of();
    private Map<String, LandedListItem> activeListItemById = Map.of();

    private boolean problemsDirty = true;
    private List<ProblemSnapshot> problemsOrdered = List.of();

    public ExecutionScheduleContext(
            Connection connection,
            long executionRowId,
            ExecutionRecord execution,
            PlanSnapshotIndex planIndex,
            SrcRuntimeService srcService,
            InstRuntimeService instService,
            ProbRuntimeService probService
    ) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.executionRowId = executionRowId;
        this.execution = Objects.requireNonNull(execution, "execution");
        this.planIndex = Objects.requireNonNull(planIndex, "planIndex");
        this.typeCatalog = JdbcTypeCatalog.onConnection(connection).withoutDrafts();
        this.srcService = Objects.requireNonNull(srcService, "srcService");
        this.instService = Objects.requireNonNull(instService, "instService");
        this.probService = Objects.requireNonNull(probService, "probService");
    }

    public Connection connection() {
        return connection;
    }

    public long executionRowId() {
        return executionRowId;
    }

    public ExecutionRecord execution() {
        return execution;
    }

    public String executionId() {
        return execution.executionId();
    }

    public PlanSnapshotIndex planIndex() {
        return planIndex;
    }

    public JdbcTypeCatalog typeCatalog() {
        return typeCatalog;
    }

    public SrcRuntimeService srcService() {
        return srcService;
    }

    public InstRuntimeService instService() {
        return instService;
    }

    public ProbRuntimeService probService() {
        return probService;
    }

    public List<AdvancedFieldRecord> advancedFields() {
        return List.copyOf(advancedFields);
    }

    public void recordAdvancedField(AdvancedFieldRecord record) {
        advancedFields.add(Objects.requireNonNull(record, "record"));
    }

    public void invalidateInstancesCache() {
        this.instancesDirty = true;
    }

    public void invalidateProblemsCache() {
        this.problemsDirty = true;
    }

    /**
     * 按类型全名（带版本静态复合类型或 7 个 R6 内置复合类型）读取复合类型定义（单事务内缓存）。
     */
    @Override
    public CompositeTypeDef getCompositeTypeDef(String typeName) {
        return lookupCompositeTypeDef(typeCatalog, typeDefCache, typeName);
    }

    @Override
    public CompositeTypeDef requireCompositeTypeDef(String typeName) {
        return InstanceRenderContext.super.requireCompositeTypeDef(typeName);
    }

    @Override
    public List<InstanceSnapshot> queryAllCompositesOrdered() {
        ensureInstancesLoaded();
        return allCompositesOrdered;
    }

    @Override
    public InstanceSnapshot findComposite(String instanceId) {
        if (instanceId == null) {
            return null;
        }
        ensureInstancesLoaded();
        return compositeById.get(instanceId);
    }

    @Override
    public InstanceSnapshot findActiveComposite(String instanceId) {
        return InstanceRenderContext.super.findActiveComposite(instanceId);
    }

    public List<InstanceSnapshot> findActiveRootInstances() {
        ensureInstancesLoaded();
        List<InstanceSnapshot> roots = new ArrayList<>(1);
        for (InstanceSnapshot snap : allCompositesOrdered) {
            if (snap.nodeKind() == InstanceNodeKind.COMPOSITE
                    && snap.parentInstanceId() == null
                    && !snap.voided()) {
                roots.add(snap);
            }
        }
        return List.copyOf(roots);
    }

    public InstanceSnapshot findActiveRootInstance() {
        List<InstanceSnapshot> roots = findActiveRootInstances();
        if (roots.isEmpty()) {
            return null;
        }
        if (roots.size() > 1) {
            throw new StateRejectedException("执行 " + executionId() + " 存在多个未作废根实例");
        }
        return roots.get(0);
    }

    public List<InstanceSnapshot> findActiveChildrenOf(String parentInstanceId) {
        ensureInstancesLoaded();
        return activeChildrenByParentId.getOrDefault(parentInstanceId, List.of());
    }

    public LandedListItem findActiveListItem(String itemId) {
        if (itemId == null) {
            return null;
        }
        ensureInstancesLoaded();
        return activeListItemById.get(itemId);
    }

    /**
     * 沿活跃引用链追查列表项直至最终非引用列表项（含防环与未作废核验）。
     */
    @Override
    public ChasedActiveItem chaseActiveListItem(String itemId) {
        if (itemId == null) {
            return null;
        }
        ensureInstancesLoaded();
        return chaseActiveListItemInIndex(activeListItemById, itemId);
    }

    /**
     * 解析活跃列表项（沿引用链追到底）的最终元素类型名（委托 {@link InstRuntimeService} 唯一权威实现）。
     */
    public String resolveUltimateActiveListItemType(String itemId) {
        if (itemId == null) {
            return null;
        }
        try {
            return InstRuntimeService.resolveUltimateListItemElementTypeOnConnection(
                    connection,
                    executionRowId,
                    itemId,
                    true
            );
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public List<ProblemSnapshot> queryProblems() {
        ensureProblemsLoaded();
        return problemsOrdered;
    }

    // ==================== 连接级写操作委托（写后自动使缓存失效） ====================

    public InstanceSnapshot createChildOnConnection(
            String parentInstanceId,
            String field,
            Integer itemSeq,
            String type,
            List<String> materials
    ) {
        try {
            InstanceSnapshot created = instService.createChildOnConnection(
                    connection,
                    executionRowId,
                    parentInstanceId,
                    field,
                    itemSeq,
                    type,
                    materials
            );
            invalidateInstancesCache();
            return created;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public InstanceSnapshot putFieldOnConnection(PutFieldInput input) {
        try {
            InstanceSnapshot updated = instService.putFieldOnConnection(connection, executionRowId, input);
            invalidateInstancesCache();
            return updated;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public InstanceSnapshot appendMaterialOnConnection(String instanceId, String position, String sourceLabel) {
        try {
            InstanceSnapshot updated = instService.appendMaterialOnConnection(
                    connection,
                    executionRowId,
                    instanceId,
                    position,
                    sourceLabel
            );
            invalidateInstancesCache();
            return updated;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public InstanceSnapshot completeInstanceOnConnection(String instanceId) {
        try {
            InstanceSnapshot completed = instService.completeOnConnection(connection, executionRowId, instanceId);
            invalidateInstancesCache();
            return completed;
        } catch (InstException ex) {
            if (ex.code() == InstErrorCode.STORAGE_CONFLICT) {
                throw new RunException(RunErrorCode.STORAGE_CONFLICT, ex.getMessage(), ex);
            }
            throw new IllegalStateException(
                    "不动点后自底向上标记实例完成时出现未放行的内部 InstErrorCode: " + ex.code(),
                    ex
            );
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    /**
     * 将同一执行下未作废且处于 {@code COMPLETED} 的复合实例回退为 {@code PROCESSING}，并自动失效实例快照缓存
     *（供下层子树局部重抽或重新生成导致上层需重跑校验与终态还原检查时调用；已处于 {@code PROCESSING} 时幂等无副作用）。
     */
    public void reopenCompletedInstanceToProcessingOnConnection(String instanceId) {
        try {
            instService.reopenCompletedInstanceToProcessingOnConnection(connection, executionRowId, instanceId);
            invalidateInstancesCache();
        } catch (InstException ex) {
            if (ex.code() == InstErrorCode.STORAGE_CONFLICT) {
                throw new RunException(RunErrorCode.STORAGE_CONFLICT, ex.getMessage(), ex);
            }
            throw new IllegalStateException(
                    "将已完成复合实例回退为处理中时出现未放行的内部 InstErrorCode: " + ex.code(),
                    ex
            );
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public ProblemSnapshot recordProblemOnConnection(RecordProblemInput input) {
        try {
            ProblemSnapshot recorded = probService.recordOnConnection(connection, executionRowId, input);
            invalidateProblemsCache();
            return recorded;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public ProblemSnapshot appendProblemStepOnConnection(String problemId, String action, String result) {
        try {
            ProblemSnapshot updated = probService.appendStepOnConnection(
                    connection,
                    executionRowId,
                    executionId(),
                    problemId,
                    action,
                    result
            );
            invalidateProblemsCache();
            return updated;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public ResolveProblemResult resolveProblemOnConnection(ResolveProblemInput input) {
        try {
            ResolveProblemResult resolved = probService.resolveOnConnection(connection, executionRowId, input);
            invalidateProblemsCache();
            invalidateInstancesCache();
            return resolved;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public ProblemSnapshot linkCauseProblemOnConnection(String problemId, String causeProblemId) {
        try {
            ProblemSnapshot linked = probService.linkCauseProblemOnConnection(
                    connection,
                    executionRowId,
                    executionId(),
                    problemId,
                    causeProblemId
            );
            invalidateProblemsCache();
            return linked;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public ExecutionRecord completeExecutionOnConnection() {
        try {
            ExecutionRecord completed = LinkRuntimeService.completeExecutionOnConnection(
                    connection,
                    executionRowId,
                    executionId()
            );
            this.execution = completed;
            return completed;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public ExecutionRecord markExecutionIncompleteOnConnection() {
        try {
            ExecutionRecord incomplete = LinkRuntimeService.markExecutionIncompleteOnConnection(
                    connection,
                    executionRowId,
                    executionId()
            );
            this.execution = incomplete;
            return incomplete;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    public static RuntimeException translateSqlException(SQLException ex) {
        if (DbConstraintClassifier.isValueTooLong(ex)
                || DbConstraintClassifier.extractConstraintName(ex)
                        .filter("uk_run_instance_active_list_item"::equals)
                        .isPresent()) {
            return new RunException(
                    RunErrorCode.STORAGE_CONFLICT,
                    "数据库存储列宽或活跃列表槽位唯一约束冲突: " + ex.getMessage(),
                    ex
            );
        }
        return new DbAccessException("运行期执行调度访问数据库失败: " + ex.getMessage(), ex);
    }

    static CompositeTypeDef lookupCompositeTypeDef(
            JdbcTypeCatalog typeCatalog,
            Map<String, CompositeTypeDef> cache,
            String typeName
    ) {
        if (typeName == null) {
            return null;
        }
        if (cache.containsKey(typeName)) {
            return cache.get(typeName);
        }
        final CatalogEntry entry;
        try {
            entry = typeCatalog.findByName(typeName, null).orElse(null);
        } catch (ModelFormatException ex) {
            cache.put(typeName, null);
            return null;
        }
        CompositeTypeDef def = null;
        if (entry instanceof CatalogEntry.BuiltinComposite bc) {
            def = bc.definition();
        } else if (entry instanceof CatalogEntry.FinalizedEntry fe) {
            def = fe.definition();
        }
        cache.put(typeName, def);
        return def;
    }

    static Map<String, InstanceSnapshot> indexCompositesById(List<InstanceSnapshot> loaded) {
        Map<String, InstanceSnapshot> byId = new LinkedHashMap<>(loaded.size());
        for (InstanceSnapshot snap : loaded) {
            byId.put(snap.instanceId(), snap);
        }
        return Collections.unmodifiableMap(byId);
    }

    static Map<String, LandedListItem> buildActiveListItemIndex(
            List<InstanceSnapshot> loaded,
            Map<String, InstanceSnapshot> byId
    ) {
        Map<String, LandedListItem> listItems = new LinkedHashMap<>();
        for (InstanceSnapshot host : loaded) {
            if (host.voided()) {
                continue;
            }
            for (FieldStateSnapshot fState : host.fields()) {
                if (fState.quantity() != Quantity.LIST) {
                    continue;
                }
                for (ExtractionResultSnapshot item : fState.items()) {
                    if (item.valueKind() == ValueKind.COMPOSITE) {
                        InstanceSnapshot child = byId.get(item.childInstanceId());
                        if (child != null && !child.voided()) {
                            listItems.put(
                                    item.itemId(),
                                    new LandedListItem(host, fState.field(), item, child)
                            );
                        }
                    } else {
                        listItems.put(
                                item.itemId(),
                                new LandedListItem(host, fState.field(), item, null)
                        );
                    }
                }
            }
        }
        return Collections.unmodifiableMap(listItems);
    }

    static ChasedActiveItem chaseActiveListItemInIndex(
            Map<String, LandedListItem> activeListItemById,
            String itemId
    ) {
        if (itemId == null) {
            return null;
        }
        Set<String> seen = new HashSet<>();
        String curId = itemId;
        while (curId != null) {
            if (!seen.add(curId)) {
                return null;
            }
            LandedListItem landed = activeListItemById.get(curId);
            if (landed == null) {
                return null;
            }
            if (landed.extraction().valueKind() == ValueKind.REF) {
                curId = landed.extraction().refTargetId();
                continue;
            }
            return new ChasedActiveItem(landed);
        }
        return null;
    }

    // ==================== 内部快照重建 ====================

    private void ensureInstancesLoaded() {
        if (!instancesDirty) {
            return;
        }
        try {
            List<InstanceSnapshot> loaded = InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(
                    connection,
                    executionRowId
            );
            Map<String, InstanceSnapshot> byId = indexCompositesById(loaded);
            Map<String, List<InstanceSnapshot>> activeChildren = new LinkedHashMap<>();
            for (InstanceSnapshot snap : loaded) {
                if (!snap.voided() && snap.parentInstanceId() != null) {
                    activeChildren.computeIfAbsent(snap.parentInstanceId(), k -> new ArrayList<>()).add(snap);
                }
            }
            Map<String, List<InstanceSnapshot>> immChildren = new LinkedHashMap<>(activeChildren.size());
            for (Map.Entry<String, List<InstanceSnapshot>> e : activeChildren.entrySet()) {
                immChildren.put(e.getKey(), List.copyOf(e.getValue()));
            }

            Map<String, LandedListItem> listItems = buildActiveListItemIndex(loaded, byId);

            this.allCompositesOrdered = loaded;
            this.compositeById = byId;
            this.activeChildrenByParentId = Map.copyOf(immChildren);
            this.activeListItemById = listItems;
            this.instancesDirty = false;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    private void ensureProblemsLoaded() {
        if (!problemsDirty) {
            return;
        }
        try {
            this.problemsOrdered = ProbRuntimeService.queryProblemSnapshotsOfExecutionOrdered(
                    connection,
                    executionRowId
            );
            this.problemsDirty = false;
        } catch (SQLException ex) {
            throw translateSqlException(ex);
        }
    }

    /**
     * 未作废宿主复合实例列表字段下已落地的单条活跃列表项视图。
     */
    public record LandedListItem(
            InstanceSnapshot hostComposite,
            String hostField,
            ExtractionResultSnapshot extraction,
            InstanceSnapshot compositeChild
    ) {
    }

    /**
     * 沿引用链追到底后的最终非引用活跃列表项视图。
     */
    public record ChasedActiveItem(LandedListItem ultimateItem) {
        public ExtractionResultSnapshot extraction() {
            return ultimateItem.extraction();
        }

        public boolean isComposite() {
            return ultimateItem.compositeChild() != null;
        }

        public InstanceSnapshot compositeChild() {
            return ultimateItem.compositeChild();
        }
    }
}
