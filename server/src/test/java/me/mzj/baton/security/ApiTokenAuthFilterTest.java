package me.mzj.baton.security;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import me.mzj.baton.web.ApiRequestLoggingFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "baton.security.api-token=baton-test-token-secret")
@AutoConfigureMockMvc
class ApiTokenAuthFilterTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void healthAndCorsPreflightRemainAccessibleWithoutToken() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.database").value("up"));

        mockMvc.perform(options("/api/requirements")
                        .header(HttpHeaders.ORIGIN, "http://localhost:8080")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                .andExpect(status().isOk());
    }

    @Test
    void protectedApiEndpointsRequireValidBearerOrCustomHeaderToken() throws Exception {
        mockMvc.perform(get("/api/requirements")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-unauth-01"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"baton\""))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.requestId").value("req-unauth-01"));

        mockMvc.perform(get("/api/requirements")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-token"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/requirements")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer baton-test-token-secret"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/ai/providers")
                        .header(ApiTokenAuthFilter.BATON_TOKEN_HEADER, "baton-test-token-secret"))
                .andExpect(status().isOk());
    }
}
