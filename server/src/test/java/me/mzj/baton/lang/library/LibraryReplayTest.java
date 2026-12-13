package me.mzj.baton.lang.library;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseGroupFile.CaseItem;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.CaseRunner.CaseRunResult;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import org.junit.jupiter.api.Test;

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
 * 随机回放：把参考实现随机推演里全部九种类型库操作（设计与草稿五种操作、定稿及级联升级、预演、标为不再推荐；删除版本按 V9 恒返 error 不产 ok）的成功调用
 * （连同完整前置 state 和参考实现的结果）逐条交给 Java 实现，结果与操作后的库状态都要一致（经运行器的后状态核对）。
 * 回放文件由 {@code docs/tests/tools/library_fuzz.py --export-ops} 生成，用 {@code --check} 核对；条数不写死。
 */
class LibraryReplayTest {

    private static final String REPLAY_RESOURCE = "/lang/library-ops-replay.jsonl";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void everyRecordedOperationGivesSameResultAndPostState() throws IOException {
        List<CaseItem> records = readRecords();
        assertThat(records).as("回放文件不应为空").isNotEmpty();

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
            sb.append("随机回放 ").append(failures.size()).append('/').append(records.size()).append(" 条未通过：\n");
            failures.stream().limit(10).forEach(f -> sb.append("  - [").append(f.caseId()).append("] ")
                    .append(f.capability()).append(" => ").append(f.failureReason()).append('\n'));
            fail(sb.toString());
        }
        System.out.printf("[LibraryReplayTest] 随机回放 %d 条全部通过%n", records.size());
    }

    private static List<CaseItem> readRecords() throws IOException {
        List<CaseItem> out = new ArrayList<>();
        try (InputStream in = LibraryReplayTest.class.getResourceAsStream(REPLAY_RESOURCE)) {
            assertThat(in).as("缺少回放文件 " + REPLAY_RESOURCE).isNotNull();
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
