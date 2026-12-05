package me.mzj.baton.web;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final JdbcClient jdbcClient;

    public HealthController(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @GetMapping("/api/health")
    public ResponseEntity<Map<String, String>> health() {
        Map<String, String> payload = new LinkedHashMap<>();
        try {
            Integer probe = jdbcClient.sql("SELECT 1").query(Integer.class).single();
            if (probe != null && probe == 1) {
                payload.put("status", "ok");
                payload.put("database", "up");
                return ResponseEntity.ok(payload);
            }
            payload.put("status", "degraded");
            payload.put("database", "down");
            payload.put("error", "Unexpected database probe response");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(payload);
        } catch (Exception ex) {
            log.error("Database health check failed: {}", ex.getMessage());
            payload.put("status", "degraded");
            payload.put("database", "down");
            payload.put("error", "Database connectivity check failed");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(payload);
        }
    }
}
