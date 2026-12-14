package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 双线程同时定稿并级联升级同一外部类型的并发核对器（供 H2 接口并发测试与真实临时 MySQL 测试共用）：
 * <ul>
 *   <li>前置已定稿 {@code def/c/a@1}、{@code def/c/b@1} 及同时依赖二者的外部类型 {@code def/c/top@1}；</li>
 *   <li>设计“改A”含 {@code def/c/a} 草稿，设计“改B”含 {@code def/c/b} 草稿；</li>
 *   <li>双线程经 {@link CyclicBarrier} 同步同时发起定稿，断言无约束冲突，且两次返回结果与最终库状态均与按实际先后顺序串行执行完全一致。</li>
 * </ul>
 */
public final class ConcurrentFinalizeCascadeVerifier {

    @FunctionalInterface
    public interface FinalizeCaller {
        JsonNode finalizeDesign(String designName) throws Exception;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String PRE_STATE_JSON = """
            {
              "finalized": [
                {
                  "identifier": "def/c/a",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "下层A",
                  "sentence": "{v}。",
                  "fields": [
                    { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "A初版" }
                  ]
                },
                {
                  "identifier": "def/c/b",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "下层B",
                  "sentence": "{v}。",
                  "fields": [
                    { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "B初版" }
                  ]
                },
                {
                  "identifier": "def/c/top",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "共用外部上层",
                  "sentence": "{fa}，{fb}。",
                  "fields": [
                    { "identifier": "fa", "name": "A项", "quantity": "必填", "type": "def/c/a@1" },
                    { "identifier": "fb", "name": "B项", "quantity": "必填", "type": "def/c/b@1" }
                  ]
                }
              ],
              "designs": [
                {
                  "name": "改A",
                  "types": [
                    {
                      "identifier": "def/c/a",
                      "name": "下层A",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "A二版" }
                      ]
                    }
                  ]
                },
                {
                  "name": "改B",
                  "types": [
                    {
                      "identifier": "def/c/b",
                      "name": "下层B",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "B二版" }
                      ]
                    }
                  ]
                }
              ]
            }
            """;

    private ConcurrentFinalizeCascadeVerifier() {
    }

    public static String verifyRounds(
            DataSource dataSource,
            FinalizeCaller caller,
            int rounds,
            String engineLabel
    ) throws Exception {
        JsonNode preState = MAPPER.readTree(PRE_STATE_JSON);
        int aFirstCount = 0;
        int bFirstCount = 0;
        List<String> roundFailures = new ArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 1; round <= rounds; round++) {
                resetAndSeed(dataSource, preState);

                CyclicBarrier startGate = new CyclicBarrier(2);
                Callable<JsonNode> taskA = () -> {
                    startGate.await(10, TimeUnit.SECONDS);
                    return caller.finalizeDesign("改A");
                };
                Callable<JsonNode> taskB = () -> {
                    startGate.await(10, TimeUnit.SECONDS);
                    return caller.finalizeDesign("改B");
                };

                Future<JsonNode> futureA = (round % 2 == 1) ? pool.submit(taskA) : null;
                Future<JsonNode> futureB = pool.submit(taskB);
                if (futureA == null) {
                    futureA = pool.submit(taskA);
                }

                JsonNode resA = null;
                JsonNode resB = null;
                List<String> threadErrors = new ArrayList<>(2);
                try {
                    resA = futureA.get(30, TimeUnit.SECONDS);
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    threadErrors.add("改A线程抛异常: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
                } catch (Exception ex) {
                    threadErrors.add("改A线程等待异常: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                }
                try {
                    resB = futureB.get(30, TimeUnit.SECONDS);
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    threadErrors.add("改B线程抛异常: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
                } catch (Exception ex) {
                    threadErrors.add("改B线程等待异常: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                }
                if (!threadErrors.isEmpty()) {
                    roundFailures.add("第 " + round + " 轮抛异常: " + String.join("；", threadErrors));
                    continue;
                }
                ObjectNode concurrentState = LibraryStateExporter.read(dataSource);

                if (!resA.path("finalized").asBoolean() || !resB.path("finalized").asBoolean()) {
                    roundFailures.add("第 " + round + " 轮未全部定稿成功: resA=" + resA + ", resB=" + resB);
                    continue;
                }
                if (resA.path("cascade").size() != 1 || resB.path("cascade").size() != 1) {
                    roundFailures.add("第 " + round + " 轮 cascade 条数异常: resA=" + resA + ", resB=" + resB);
                    continue;
                }

                int topVerA = resA.path("cascade").get(0).path("version").asInt();
                int topVerB = resB.path("cascade").get(0).path("version").asInt();
                if (topVerA == topVerB || !Set.of(topVerA, topVerB).equals(Set.of(2, 3))) {
                    roundFailures.add("第 " + round + " 轮 def/c/top 版本号冲突或异常: topVerA="
                            + topVerA + ", topVerB=" + topVerB);
                    continue;
                }

                boolean aFirst = (topVerA == 2);
                if (aFirst) {
                    aFirstCount++;
                } else {
                    bFirstCount++;
                }

                // 在干净库上按实际发生的先后顺序串行执行，核对两次返回结果与最终库状态逐项一致
                resetAndSeed(dataSource, preState);
                String firstDesign = aFirst ? "改A" : "改B";
                String secondDesign = aFirst ? "改B" : "改A";
                JsonNode expectedFirst = caller.finalizeDesign(firstDesign);
                JsonNode expectedSecond = caller.finalizeDesign(secondDesign);
                ObjectNode sequentialState = LibraryStateExporter.read(dataSource);

                JsonNode actualFirst = aFirst ? resA : resB;
                JsonNode actualSecond = aFirst ? resB : resA;

                if (!JsonResultComparator.equalsStrict(expectedFirst, actualFirst)) {
                    roundFailures.add("第 " + round + " 轮 先执行方(" + firstDesign + ")返回与顺序执行不一致");
                    continue;
                }
                if (!JsonResultComparator.equalsStrict(expectedSecond, actualSecond)) {
                    roundFailures.add("第 " + round + " 轮 后执行方(" + secondDesign + ")返回与顺序执行不一致: 期望 "
                            + expectedSecond + "，实际 " + actualSecond);
                    continue;
                }
                if (!concurrentState.equals(sequentialState)) {
                    roundFailures.add("第 " + round + " 轮 并发定稿后库状态与顺序执行不一致");
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(roundFailures)
                .as(engineLabel + " 双线程并发定稿级联测试失败 " + roundFailures.size() + "/" + rounds + " 轮: "
                        + roundFailures)
                .isEmpty();

        return String.format(
                "%s 双线程并发定稿级联测试 %d 轮全部通过（改A先执行 %d 次，改B先执行 %d 次），零约束冲突且与顺序执行结果完全一致",
                engineLabel, rounds, aFirstCount, bFirstCount
        );
    }

    private static void resetAndSeed(DataSource dataSource, JsonNode preState) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        LibraryStateSeeder.seed(dataSource, preState);
    }
}
