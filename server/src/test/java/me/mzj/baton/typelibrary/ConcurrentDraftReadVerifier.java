package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.LibraryInputReader;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 并发交替保存草稿与连续读取设计详情的一致性核对器（供 H2 接口测试与真实临时 MySQL 服务层测试共用）：
 * <ul>
 *   <li>预置设计“并发读写设计”，内含草稿 {@code def/cr/item}（初始为 P 版）；</li>
 *   <li>线程甲调用 {@code save_draft} 在 P、Q 两版之间交替保存，各 200 次（共 400 次；P 与 Q 的名称、说明、定义句、字段个数与字段名均不同）；</li>
 *   <li>线程乙同时不停查询该设计的详情，断言每次读到的草稿必须严格等于 P 或 Q，绝不出现半旧半新的拼合态或异常。</li>
 * </ul>
 */
public final class ConcurrentDraftReadVerifier {

    @FunctionalInterface
    public interface SaveDraftCaller {
        void saveDraft(String requestBodyJson) throws Exception;
    }

    @FunctionalInterface
    public interface DesignDetailCaller {
        JsonNode getDesignDetail(String designName) throws Exception;
    }

    public static final String DESIGN_NAME = "并发读写设计";

    public static final String ENTRY_P_JSON = """
            {
              "identifier": "def/cr/item",
              "name": "版本P名称",
              "description": "版本P的说明文字",
              "sentence": "{p_one}。",
              "fields": [
                {
                  "identifier": "p_one",
                  "name": "字段P一",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "P版单字段"
                }
              ]
            }
            """;

    public static final String ENTRY_Q_JSON = """
            {
              "identifier": "def/cr/item",
              "name": "版本Q名称",
              "description": "版本Q的说明文字",
              "sentence": "{q_first}，{q_second}，{q_third}。",
              "fields": [
                {
                  "identifier": "q_first",
                  "name": "字段Q一",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "Q版字段1"
                },
                {
                  "identifier": "q_second",
                  "name": "字段Q二",
                  "quantity": "可选",
                  "type": "def/core/number",
                  "description": "Q版字段2"
                },
                {
                  "identifier": "q_third",
                  "name": "字段Q三",
                  "quantity": "必填",
                  "type": "def/core/boolean",
                  "description": "Q版字段3"
                }
              ]
            }
            """;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ConcurrentDraftReadVerifier() {
    }

    public record ReadStats(
            int totalReads,
            int seenP,
            int seenQ,
            int failedReads,
            List<String> failureSamples
    ) {
        public String summary(String engineLabel, int eachSaveCount) {
            return String.format(
                    "%s 并发交替保存(P/Q 各 %d 次)与连续读设计详情完成：共读取 %d 次（P=%d，Q=%d，失败/撕裂=%d）",
                    engineLabel, eachSaveCount, totalReads, seenP, seenQ, failedReads
            );
        }
    }

    public static ReadStats verify(
            DataSource dataSource,
            SaveDraftCaller saveCaller,
            DesignDetailCaller detailCaller,
            int eachSaveCount,
            String engineLabel
    ) throws Exception {
        JsonNode expectedP = LibraryStateExporter.entryJson(LibraryInputReader.readDraftEntry(ENTRY_P_JSON));
        JsonNode expectedQ = LibraryStateExporter.entryJson(LibraryInputReader.readDraftEntry(ENTRY_Q_JSON));

        String seedStateJson = """
                {
                  "designs": [
                    {
                      "name": "%s",
                      "types": [ %s ]
                    }
                  ]
                }
                """.formatted(DESIGN_NAME, ENTRY_P_JSON);
        resetAndSeed(dataSource, MAPPER.readTree(seedStateJson));

        String saveBodyQ = "{\"design\":\"" + DESIGN_NAME + "\",\"entry\":" + ENTRY_Q_JSON + "}";
        String saveBodyP = "{\"design\":\"" + DESIGN_NAME + "\",\"entry\":" + ENTRY_P_JSON + "}";

        CyclicBarrier startGate = new CyclicBarrier(2);
        AtomicBoolean writerFinished = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> writerFuture = pool.submit(() -> {
                startGate.await(10, TimeUnit.SECONDS);
                try {
                    for (int i = 0; i < eachSaveCount; i++) {
                        saveCaller.saveDraft(saveBodyQ);
                        saveCaller.saveDraft(saveBodyP);
                    }
                    return null;
                } finally {
                    writerFinished.set(true);
                }
            });

            Callable<ReadStats> readerTask = () -> {
                startGate.await(10, TimeUnit.SECONDS);
                int total = 0;
                int countP = 0;
                int countQ = 0;
                int failed = 0;
                List<String> samples = new ArrayList<>();

                boolean lastCheckAfterWriterDone = false;
                while (!lastCheckAfterWriterDone) {
                    if (writerFinished.get()) {
                        lastCheckAfterWriterDone = true;
                    }
                    total++;
                    try {
                        JsonNode detailResp = detailCaller.getDesignDetail(DESIGN_NAME);
                        JsonNode types = detailResp.path("design").path("types");
                        if (!types.isArray() || types.size() != 1) {
                            failed++;
                            if (samples.size() < 5) {
                                samples.add("第 " + total + " 次读取 types 数量异常: " + detailResp);
                            }
                            continue;
                        }
                        JsonNode draft = types.get(0);
                        if (JsonResultComparator.equalsStrict(expectedP, draft)) {
                            countP++;
                        } else if (JsonResultComparator.equalsStrict(expectedQ, draft)) {
                            countQ++;
                        } else {
                            failed++;
                            if (samples.size() < 5) {
                                samples.add("第 " + total + " 次读到撕裂草稿(既非P亦非Q): name="
                                        + draft.path("name").asText()
                                        + ", description=" + draft.path("description").asText()
                                        + ", sentence=" + draft.path("sentence").asText()
                                        + ", fieldCount=" + draft.path("fields").size()
                                        + ", firstField=" + (draft.path("fields").size() > 0
                                        ? draft.path("fields").get(0).path("identifier").asText() : "<none>"));
                            }
                        }
                    } catch (Throwable ex) {
                        failed++;
                        if (samples.size() < 5) {
                            samples.add("第 " + total + " 次读取抛异常: " + ex.getClass().getSimpleName()
                                    + ": " + ex.getMessage());
                        }
                    }
                }
                return new ReadStats(total, countP, countQ, failed, List.copyOf(samples));
            };

            Future<ReadStats> readerFuture = pool.submit(readerTask);
            writerFuture.get(60, TimeUnit.SECONDS);
            ReadStats stats = readerFuture.get(60, TimeUnit.SECONDS);

            assertThat(stats.failedReads())
                    .as(stats.summary(engineLabel, eachSaveCount) + " 失败样例: " + stats.failureSamples())
                    .isZero();
            assertThat(stats.totalReads()).isGreaterThan(0);
            assertThat(stats.seenP()).as(engineLabel + " 应至少读到过一次版本 P").isGreaterThan(0);
            assertThat(stats.seenQ()).as(engineLabel + " 应至少读到过一次版本 Q").isGreaterThan(0);
            assertThat(stats.seenP() + stats.seenQ()).isEqualTo(stats.totalReads());
            return stats;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void resetAndSeed(DataSource dataSource, JsonNode preState) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        LibraryStateSeeder.seed(dataSource, preState);
    }
}
