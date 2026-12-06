package me.mzj.baton.ai.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import me.mzj.baton.ai.model.AiCallLogEntity;
import me.mzj.baton.ai.model.AiCallLogSummaryView;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class AiCallLogRepository {

    public static final int PROMPT_PREVIEW_CHARS = 200;

    private static final RowMapper<AiCallLogEntity> DETAIL_ROW_MAPPER = AiCallLogRepository::mapDetailRow;
    private static final RowMapper<AiCallLogSummaryView> SUMMARY_ROW_MAPPER = AiCallLogRepository::mapSummaryRow;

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

    public long count(String status, String instanceKey) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ai_call_log WHERE 1 = 1");
        Map<String, Object> params = new LinkedHashMap<>();
        appendFilterClauses(sql, params, status, instanceKey);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(Long.class).single();
    }

    public List<AiCallLogSummaryView> findSummaries(String status, String instanceKey, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, request_id, instance_key, provider_type, model_id,
                       SUBSTRING(prompt, 1, :previewLen) AS prompt_preview,
                       CHAR_LENGTH(prompt) AS prompt_length,
                       COALESCE(CHAR_LENGTH(reply), 0) AS reply_length,
                       status,
                       SUBSTRING(error_message, 1, 500) AS error_preview,
                       duration_ms, created_at
                FROM ai_call_log
                WHERE 1 = 1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("previewLen", PROMPT_PREVIEW_CHARS);
        appendFilterClauses(sql, params, status, instanceKey);

        sql.append(" ORDER BY id DESC LIMIT :limit OFFSET :offset");
        params.put("limit", limit);
        params.put("offset", offset);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(SUMMARY_ROW_MAPPER).list();
    }

    public Optional<AiCallLogEntity> findById(Long id) {
        return jdbcClient.sql("""
                SELECT id, request_id, instance_key, provider_type, model_id,
                       prompt, reply, status, error_message, duration_ms, created_at
                FROM ai_call_log
                WHERE id = :id
                """)
                .param("id", id)
                .query(DETAIL_ROW_MAPPER)
                .optional();
    }

    private static void appendFilterClauses(
            StringBuilder sql,
            Map<String, Object> params,
            String status,
            String instanceKey) {
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = :status");
            params.put("status", status.trim());
        }
        if (instanceKey != null && !instanceKey.isBlank()) {
            sql.append(" AND instance_key = :instanceKey");
            params.put("instanceKey", instanceKey.trim());
        }
    }

    private static AiCallLogSummaryView mapSummaryRow(ResultSet rs, int rowNum) throws SQLException {
        int promptLen = rs.getInt("prompt_length");
        String rawPreview = rs.getString("prompt_preview");
        String preview = (rawPreview != null && promptLen > PROMPT_PREVIEW_CHARS)
                ? rawPreview + "..."
                : rawPreview;
        return new AiCallLogSummaryView(
                rs.getLong("id"),
                rs.getString("request_id"),
                rs.getString("instance_key"),
                rs.getString("provider_type"),
                rs.getString("model_id"),
                preview,
                promptLen,
                rs.getInt("reply_length"),
                rs.getString("status"),
                rs.getString("error_preview"),
                rs.getLong("duration_ms"),
                ProviderConfigRepository.toLocalDateTime(rs.getTimestamp("created_at"))
        );
    }

    private static AiCallLogEntity mapDetailRow(ResultSet rs, int rowNum) throws SQLException {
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
