package me.mzj.baton.ai.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.model.ProviderConfigEntity;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class ProviderConfigRepository {

    private static final RowMapper<ProviderConfigEntity> ROW_MAPPER = ProviderConfigRepository::mapRow;

    private final JdbcClient jdbcClient;

    public ProviderConfigRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<ProviderConfigEntity> findAll() {
        return jdbcClient.sql("""
                SELECT id, config_key, name, provider_type, base_url, api_key, command_path,
                       timeout_seconds, max_tokens, enabled, description, created_at, updated_at
                FROM ai_provider_config
                ORDER BY enabled DESC, id ASC
                """)
                .query(ROW_MAPPER)
                .list();
    }

    public Optional<ProviderConfigEntity> findById(Long id) {
        return jdbcClient.sql("""
                SELECT id, config_key, name, provider_type, base_url, api_key, command_path,
                       timeout_seconds, max_tokens, enabled, description, created_at, updated_at
                FROM ai_provider_config
                WHERE id = :id
                """)
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<ProviderConfigEntity> findByConfigKey(String configKey) {
        return jdbcClient.sql("""
                SELECT id, config_key, name, provider_type, base_url, api_key, command_path,
                       timeout_seconds, max_tokens, enabled, description, created_at, updated_at
                FROM ai_provider_config
                WHERE config_key = :configKey
                """)
                .param("configKey", configKey)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<ProviderConfigEntity> findFirstEnabledByType(AiProvider providerType) {
        return jdbcClient.sql("""
                SELECT id, config_key, name, provider_type, base_url, api_key, command_path,
                       timeout_seconds, max_tokens, enabled, description, created_at, updated_at
                FROM ai_provider_config
                WHERE provider_type = :providerType AND enabled = 1
                ORDER BY id ASC
                LIMIT 1
                """)
                .param("providerType", providerType.code())
                .query(ROW_MAPPER)
                .optional();
    }

    public Long insert(ProviderConfigEntity entity) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO ai_provider_config
                    (config_key, name, provider_type, base_url, api_key, command_path,
                     timeout_seconds, max_tokens, enabled, description)
                VALUES
                    (:configKey, :name, :providerType, :baseUrl, :apiKey, :commandPath,
                     :timeoutSeconds, :maxTokens, :enabled, :description)
                """)
                .param("configKey", entity.configKey())
                .param("name", entity.name())
                .param("providerType", entity.providerType().code())
                .param("baseUrl", entity.baseUrl())
                .param("apiKey", entity.apiKey())
                .param("commandPath", entity.commandPath())
                .param("timeoutSeconds", entity.timeoutSeconds())
                .param("maxTokens", entity.maxTokens())
                .param("enabled", entity.enabled() ? 1 : 0)
                .param("description", entity.description())
                .update(keyHolder, "id");
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to retrieve generated id for ai_provider_config");
        }
        return key.longValue();
    }

    public int update(ProviderConfigEntity entity) {
        return jdbcClient.sql("""
                UPDATE ai_provider_config
                SET config_key = :configKey,
                    name = :name,
                    provider_type = :providerType,
                    base_url = :baseUrl,
                    api_key = :apiKey,
                    command_path = :commandPath,
                    timeout_seconds = :timeoutSeconds,
                    max_tokens = :maxTokens,
                    enabled = :enabled,
                    description = :description,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = :id
                """)
                .param("id", entity.id())
                .param("configKey", entity.configKey())
                .param("name", entity.name())
                .param("providerType", entity.providerType().code())
                .param("baseUrl", entity.baseUrl())
                .param("apiKey", entity.apiKey())
                .param("commandPath", entity.commandPath())
                .param("timeoutSeconds", entity.timeoutSeconds())
                .param("maxTokens", entity.maxTokens())
                .param("enabled", entity.enabled() ? 1 : 0)
                .param("description", entity.description())
                .update();
    }

    public int deleteById(Long id) {
        return jdbcClient.sql("DELETE FROM ai_provider_config WHERE id = :id")
                .param("id", id)
                .update();
    }

    private static ProviderConfigEntity mapRow(ResultSet rs, int rowNum) throws SQLException {
        int maxTokensRaw = rs.getInt("max_tokens");
        Integer maxTokens = rs.wasNull() ? null : maxTokensRaw;
        return new ProviderConfigEntity(
                rs.getLong("id"),
                rs.getString("config_key"),
                rs.getString("name"),
                AiProvider.fromValue(rs.getString("provider_type")),
                rs.getString("base_url"),
                rs.getString("api_key"),
                rs.getString("command_path"),
                rs.getInt("timeout_seconds"),
                maxTokens,
                rs.getBoolean("enabled"),
                rs.getString("description"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        );
    }

    static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts != null ? ts.toLocalDateTime() : null;
    }
}
