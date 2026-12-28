package me.mzj.baton.lang.run;

import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.run.ExecutionScheduleContext.ChasedActiveItem;
import me.mzj.baton.lang.run.ExecutionScheduleContext.LandedListItem;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 单次执行只读按值渲染访问接口（步骤 5.7，解耦 {@link PlanSnapshotIndex} / {@code run_plan} 与写服务）：
 * <ul>
 *   <li>供纯只读 {@code unit.render} 与执行期 {@link ExecutionScheduleContext} / {@code UnitValueCodec}
 *       共享唯一权威 {@link InstanceSentenceRenderer}，不平行维护第二套定义句或定义数据渲染逻辑；</li>
 *   <li>{@link #onConnection(Connection, long)} 仅在同一连接上加载一次所属执行的 {@code COMPOSITE} 实例快照并按无草稿
 *       {@link JdbcTypeCatalog} 读取类型定义，全程不访问 {@code run_plan} 表、不构造 {@link PlanSnapshotIndex}、
 *       不执行 {@code L1}/{@code L2} 链接检查或计划即时推导。</li>
 * </ul>
 */
public interface InstanceRenderContext {

    /**
     * 按 {@code run_instance.id ASC} 返回所属执行的全部 {@code node_kind == COMPOSITE} 实例快照。
     */
    List<InstanceSnapshot> queryAllCompositesOrdered();

    /**
     * 按实例标识查找所属执行的复合实例快照（不存在返回 {@code null}）。
     */
    InstanceSnapshot findComposite(String instanceId);

    /**
     * 查找存在且未作废（{@code !voided()}）的活跃复合实例快照。
     */
    default InstanceSnapshot findActiveComposite(String instanceId) {
        InstanceSnapshot snap = findComposite(instanceId);
        return snap != null && !snap.voided() ? snap : null;
    }

    /**
     * 沿活跃引用链追查列表项直至最终非引用活跃列表项（含防环与未作废核验）。
     */
    ChasedActiveItem chaseActiveListItem(String itemId);

    /**
     * 按类型全名查找已定稿静态复合类型（{@code def/…@N}）或 7 个 {@code R6} 内置复合类型（{@code def/core/*}）；
     * 当 {@code typeName == null}、词法非法或库中不存在时统一返回 {@code null}。
     */
    CompositeTypeDef getCompositeTypeDef(String typeName);

    /**
     * 查找复合类型定义；不存在或非法时抛出 {@link StateRejectedException}。
     */
    default CompositeTypeDef requireCompositeTypeDef(String typeName) {
        CompositeTypeDef def = getCompositeTypeDef(typeName);
        if (def == null) {
            throw new StateRejectedException("类型库中未找到复合类型定义: " + typeName);
        }
        return def;
    }

    /**
     * 在给定事务连接上构建无 {@code run_plan} 依赖的单次调用内只读渲染快照上下文。
     */
    static InstanceRenderContext onConnection(Connection connection, long executionRowId) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        List<InstanceSnapshot> loaded = InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(
                connection,
                executionRowId
        );
        Map<String, InstanceSnapshot> compositeById = ExecutionScheduleContext.indexCompositesById(loaded);
        Map<String, LandedListItem> activeListItemById =
                ExecutionScheduleContext.buildActiveListItemIndex(loaded, compositeById);
        JdbcTypeCatalog typeCatalog = JdbcTypeCatalog.onConnection(connection).withoutDrafts();
        Map<String, CompositeTypeDef> typeDefCache = new HashMap<>();

        return new InstanceRenderContext() {
            @Override
            public List<InstanceSnapshot> queryAllCompositesOrdered() {
                return loaded;
            }

            @Override
            public InstanceSnapshot findComposite(String instanceId) {
                return instanceId == null ? null : compositeById.get(instanceId);
            }

            @Override
            public ChasedActiveItem chaseActiveListItem(String itemId) {
                return ExecutionScheduleContext.chaseActiveListItemInIndex(activeListItemById, itemId);
            }

            @Override
            public CompositeTypeDef getCompositeTypeDef(String typeName) {
                return ExecutionScheduleContext.lookupCompositeTypeDef(typeCatalog, typeDefCache, typeName);
            }
        };
    }
}
