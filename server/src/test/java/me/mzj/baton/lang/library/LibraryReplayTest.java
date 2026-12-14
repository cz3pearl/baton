package me.mzj.baton.lang.library;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseGroupFile.CaseItem;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.CaseRunner.CaseRunResult;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 随机回放：把参考实现随机推演导出的两份回放文件——
 * <ol>
 *   <li>{@code /lang/library-ops-replay.jsonl}（全部九种类型库操作的成功调用样本）；</li>
 *   <li>{@code /lang/library-ops-replay-cascade-failed.jsonl}（默认 3000 个场景中结果含“检查不通过”的全部定稿与预演调用）</li>
 * </ol>
 * 逐条交给 Java 实现，结果与操作后的库状态都要一致（经运行器的后状态核对）。条数以文件为准，不写死。
 */
class LibraryReplayTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {
            "/lang/library-ops-replay.jsonl",
            "/lang/library-ops-replay-cascade-failed.jsonl",
            "/lang/library-io-replay.jsonl"
    })
    void everyRecordedOperationGivesSameResultAndPostState(String replayResource) throws IOException {
        List<CaseItem> records = readRecords(replayResource);
        assertThat(records).as("回放文件不应为空: " + replayResource).isNotEmpty();

        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder);
        CaseRunner runner = new CaseRunner(builder.build());

        List<CaseRunResult> failures = new ArrayList<>();
        for (CaseItem record : records) {
            CaseRunResult result = runner.runCase(record);
            if (!result.passed()) {
                failures.add(result);
            }
        }
        if (!failures.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("随机回放 (").append(replayResource).append(") ")
                    .append(failures.size()).append('/').append(records.size()).append(" 条未通过：\n");
            failures.stream().limit(10).forEach(f -> sb.append("  - [").append(f.caseId()).append("] ")
                    .append(f.capability()).append(" => ").append(f.failureReason()).append('\n'));
            fail(sb.toString());
        }
        System.out.printf("[LibraryReplayTest] 随机回放 %s：%d 条全部通过%n", replayResource, records.size());
    }

    private static List<CaseItem> readRecords(String replayResource) throws IOException {
        List<CaseItem> out = new ArrayList<>();
        try (InputStream in = LibraryReplayTest.class.getResourceAsStream(replayResource)) {
            assertThat(in).as("缺少回放文件 " + replayResource).isNotNull();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode rec = MAPPER.readTree(line);
                out.add(new CaseItem(
                        rec.get("id").textValue(),
                        rec.get("capability").textValue(),
                        List.of(),
                        "随机回放 " + rec.get("capability").textValue(),
                        rec.get("input"),
                        rec.get("expect")));
            }
        }
        return out;
    }
}
