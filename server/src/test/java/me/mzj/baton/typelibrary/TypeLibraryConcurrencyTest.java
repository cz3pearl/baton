package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 类型库公平锁（{@code libraryLock}）的 HTTP 并发测试（计划 2.6）：
 * <ol>
 *   <li>双线程同时定稿两个设计，级联升级同一外部类型 {@code def/c/top}，结果与先后串行执行完全一致；</li>
 *   <li>线程甲在 P/Q 两版间交替 {@code save_draft} 各 200 次，线程乙同时连续 {@code GET /designs/detail}，每次读到的草稿严格等于 P 或 Q。</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:baton_api_concurrency_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
class TypeLibraryConcurrencyTest {

    private static final String ISOLATED_DB_NAME = "baton_api_concurrency_test";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void verifyIsolatedH2Guard() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            assertThat(meta.getDatabaseProductName()).isEqualToIgnoringCase("H2");
            assertThat(meta.getURL()).startsWith("jdbc:h2:mem:").contains(ISOLATED_DB_NAME);
        }
    }

    @Test
    void twoThreadsConcurrentlyFinalizingDesignsCascadingSameExternalTypeMatchSequentialExecution() throws Exception {
        String summary = ConcurrentFinalizeCascadeVerifier.verifyRounds(
                dataSource,
                designName -> {
                    String payload = "{\"design\":\"" + designName + "\"}";
                    MvcResult res = mockMvc.perform(post("/api/type-library/designs/finalize")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(payload.getBytes(StandardCharsets.UTF_8)))
                            .andReturn();
                    int status = res.getResponse().getStatus();
                    String body = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
                    if (status != HttpStatus.OK.value()) {
                        throw new IllegalStateException("HTTP " + status + ": " + body);
                    }
                    return MAPPER.readTree(body);
                },
                10,
                "H2(MockMvc)"
        );
        System.out.println("[TypeLibraryConcurrencyTest] " + summary);
        assertThat(summary).contains("零约束冲突且与顺序执行结果完全一致");
    }

    @Test
    void concurrentSaveDraftAndGetDesignDetailNeverObservesTornDraft() throws Exception {
        ConcurrentDraftReadVerifier.ReadStats stats = ConcurrentDraftReadVerifier.verify(
                dataSource,
                bodyJson -> {
                    MvcResult res = mockMvc.perform(put("/api/type-library/drafts")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(bodyJson.getBytes(StandardCharsets.UTF_8)))
                            .andReturn();
                    int status = res.getResponse().getStatus();
                    if (status != HttpStatus.OK.value()) {
                        throw new IllegalStateException("save_draft HTTP " + status + ": "
                                + res.getResponse().getContentAsString(StandardCharsets.UTF_8));
                    }
                },
                designName -> {
                    MvcResult res = mockMvc.perform(get("/api/type-library/designs/detail")
                                    .param("name", designName))
                            .andReturn();
                    int status = res.getResponse().getStatus();
                    String body = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
                    if (status != HttpStatus.OK.value()) {
                        throw new IllegalStateException("getDesignDetail HTTP " + status + ": " + body);
                    }
                    return MAPPER.readTree(body);
                },
                200,
                "H2(MockMvc)"
        );
        System.out.println("[TypeLibraryConcurrencyTest] " + stats.summary("H2(MockMvc)", 200));
        assertThat(stats.failedReads()).isZero();
    }
}
