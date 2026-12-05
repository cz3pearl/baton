package me.mzj.baton.ai.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import me.mzj.baton.ai.model.AiCallLogEntity;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class AiCallLogRepository {

    private static final RowMapper<AiCallLogEntity> ROW_MAPPER = AiCallLogRepository::mapRow;

    private final JdbcClient jdbcClient;

    public AiCallLogRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Long insert(AiCallLogEntity entity) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO ai_call_log
                    (request_id, instance_key, provider_type, model_id, prompt, reply, status, error_message, duration_ms)
                VALUES
                    (:requestId, :instanceKey, :providerType, :modelId, :prompt, :reply, :status, :errorMessage, :durationMs)
                """)
                .param("requestId", entity.requestId())
                .param("instanceKey", entity.instanceKey())
                .param("providerType", entity.providerType())
                .param("modelId", entity.modelId())
                .param("prompt", entity.prompt())
                .param("reply", entity.reply())
                .param("status", entity.status())
                .param("errorMessage", entity.errorMessage())
                .param("durationMs", entity.durationMs())
                .update(keyHolder, "id");
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to retrieve generated id for ai_call_log");
        }
        return key.longValue();
    }

    public List<AiCallLogEntity> findRecent(String status, String instanceKey, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, request_id, instance_key, provider_type, model_id,
                       prompt, reply, status, error_message, duration_ms, created_at
                FROM ai_call_log
                WHERE 1 = 1
                """);
        Map<String, Object> params = new LinkedHashMap<>();

        if (status != null && !status.isBlank()) {
            sql.append(" AND status = :status");
            params.put("status", status.trim());
        }
        if (instanceKey != null && !instanceKey.isBlank()) {
            sql.append(" AND instance_key = :instanceKey");
            params.put("instanceKey", instanceKey.trim());
        }

        sql.append(" ORDER BY id DESC LIMIT :limit");
        params.put("limit", limit);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(ROW_MAPPER).list();
    }

    public Optional<AiCallLogEntity> findById(Long id) {
        return jdbcClient.sql("""
                SELECT id, request_id, instance_key, provider_type, model_id,
                       prompt, reply, status, error_message, duration_ms, created_at
                FROM ai_call_log
                WHERE id = :id
                """)
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    private static AiCallLogEntity mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AiCallLogEntity(
                rs.getLong("id"),
                rs.getString("request_id"),
                rs.getString("instance_key"),
                rs.getString("provider_type"),
                rs.getString("model_id"),
                rs.getString("prompt"),
                rs.getString("reply"),
                rs.getString("status"),
                rs.getString("error_message"),
                rs.getLong("duration_ms"),
                ProviderConfigRepository.toLocalDateTime(rs.getTimestamp("created_at"))
        );
    }
}
