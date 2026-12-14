package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 类型库写操作串行锁的 HTTP 并发测试（计划 2.6）：
 * 使用专属独立 H2 内存库 {@code baton_api_concurrency_test}，两个线程同时经 HTTP 接口定稿两个设计，
 * 二者的级联都要给同一外部类型 {@code def/c/top} 升版本，验证无约束冲突且结果与先后串行执行完全一致。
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
                            .andExpect(status().isOk())
                            .andReturn();
                    return MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
                },
                10,
                "H2(MockMvc)"
        );
        System.out.println("[TypeLibraryConcurrencyTest] " + summary);
        assertThat(summary).contains("零约束冲突且与顺序执行结果完全一致");
    }
}
