package me.mzj.baton.lang.unit.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallContractRegistry;
import me.mzj.baton.lang.ai.state.AiStateSeeder;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateSeeder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 阶段 5 第 B 级运行态（步骤 5.2–5.6 {@code unit.*} 运行单元）10 键前置 {@code state} 单事务联合预置器
 *（{@code docs/tests/README.md} 三、9（三），对齐 {@code reference_unit.py#UnitAiRuntime._load_state}）：
 * <ul>
 *   <li>{@code !stateKeyPresent} 时免开写事务，直接调用 {@link UnitStateExporter#read(DataSource)} 并与
 *       {@link UnitStateExporter#emptyState()} 做值相等及规范键序逐字节核对；</li>
 *   <li>{@code stateKeyPresent} 时仅允许 10 个顶层键
 *       {@code {"finalized", "designs", "allocated_ids", "executions", "material_docs", "instances", "problems", "model_instances", "ai_cache", "ai_call_logs"}}；</li>
 *   <li>在单个 {@link JdbcTransactions#write} 写事务同一 {@link Connection} 内依次调用
 *       {@link RunStateSeeder#seedInTransaction}（装入前 7 键并强制核验阶段 5 跨表一致性约束：已创建/已就绪执行严禁存在实例）
 *       与 {@link AiStateSeeder#seedAiLedgersOnConnection}（装入 AI 模型配置、缓存与调用日志）；</li>
 *   <li>任一环节违规均抛出 {@link StateRejectedException} 触发整库原子回滚（保留沙盒预置 14 个内置类型），
 *       提交后与 {@link UnitStateExporter#read(DataSource)} 做逐字节往返一致性自检。</li>
 * </ul>
 */
public final class UnitStateSeeder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final List<String> BASE_RUN_KEYS = List.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems"
    );

    public static final List<String> LEVEL_B_STATE_KEYS = List.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances",
            "problems",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private static final Set<String> ALLOWED_STATE_KEYS = Set.copyOf(LEVEL_B_STATE_KEYS);

    private UnitStateSeeder() {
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
            ObjectNode expected = UnitStateExporter.emptyState();
            ObjectNode actual = UnitStateExporter.read(dataSource);
            if (!expected.equals(actual)
                    || !CanonicalJsonPrinter.printJsonNode(expected)
                            .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
                throw new IllegalStateException(
                        "第 7 层运行单元未携带前置 state 时数据库存在未清理残留数据：期望 " + expected + "，实际 " + actual
                );
            }
            return actual;
        }

        validateTopLevelState(state);

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedInTransaction(catalog, conn, state, true, capability, contractRegistry);
        });

        ObjectNode actual = UnitStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "第 7 层运行单元预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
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
            return UnitStateExporter.emptyState();
        }
        validateTopLevelState(state);

        try {
            ObjectNode baseState = NF.objectNode();
            for (String key : BASE_RUN_KEYS) {
                if (state.has(key)) {
                    baseState.set(key, state.get(key));
                }
            }

            ObjectNode expectedRoot = RunStateSeeder.seedInTransaction(
                    catalog,
                    conn,
                    baseState,
                    true,
                    capability
            );
            return AiStateSeeder.seedAiLedgersOnConnection(conn, state, contractRegistry, expectedRoot);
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

    /**
     * 在外层已校验顶层键集合的同一写事务连接上抽取并装入第 B 级 10 键切片（供第 C 级 {@code ReconStateSeeder} 同连接委托复用，
     * 不改变 {@link #seed} 与 {@link #seedInTransaction} 自身的 10 键白名单契约）。
     */
    public static ObjectNode seedLevelBOnConnection(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode compositeState,
            String capability,
            AiCallContractRegistry contractRegistry
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(compositeState, "compositeState");
        Objects.requireNonNull(contractRegistry, "contractRegistry");
        ObjectNode levelBState = NF.objectNode();
        for (String key : LEVEL_B_STATE_KEYS) {
            if (compositeState.has(key)) {
                levelBState.set(key, compositeState.get(key));
            }
        }
        return seedInTransaction(catalog, conn, levelBState, true, capability, contractRegistry);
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
        for (String arrKey : List.of("model_instances", "ai_cache", "ai_call_logs")) {
            if (state.has(arrKey)) {
                JsonNode node = state.get(arrKey);
                if (node == null || node.isNull() || !node.isArray()) {
                    throw new StateRejectedException("state." + arrKey + " 必须是数组");
                }
            }
        }
    }
}
