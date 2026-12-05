package me.mzj.baton.ai.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import me.mzj.baton.ai.model.ModelInstanceEntity;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class ModelInstanceRepository {

    private static final RowMapper<ModelInstanceEntity> ROW_MAPPER = ModelInstanceRepository::mapRow;

    private final JdbcClient jdbcClient;

    public ModelInstanceRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<ModelInstanceEntity> findAll() {
        return jdbcClient.sql("""
                SELECT id, instance_key, name, provider_config_id, model_id,
                       is_default, enabled, description, created_at, updated_at
                FROM ai_model_instance
                ORDER BY is_default DESC, enabled DESC, id ASC
                """)
                .query(ROW_MAPPER)
                .list();
    }

    public Optional<ModelInstanceEntity> findById(Long id) {
        return jdbcClient.sql("""
                SELECT id, instance_key, name, provider_config_id, model_id,
                       is_default, enabled, description, created_at, updated_at
                FROM ai_model_instance
                WHERE id = :id
                """)
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<ModelInstanceEntity> findByInstanceKey(String instanceKey) {
        return jdbcClient.sql("""
                SELECT id, instance_key, name, provider_config_id, model_id,
                       is_default, enabled, description, created_at, updated_at
                FROM ai_model_instance
                WHERE instance_key = :instanceKey
                """)
                .param("instanceKey", instanceKey)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<ModelInstanceEntity> findDefaultInstance() {
        return jdbcClient.sql("""
                SELECT id, instance_key, name, provider_config_id, model_id,
                       is_default, enabled, description, created_at, updated_at
                FROM ai_model_instance
                WHERE is_default = 1
                ORDER BY id ASC
                LIMIT 1
                """)
                .query(ROW_MAPPER)
                .optional();
    }

    public long countByProviderConfigId(Long providerConfigId) {
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM ai_model_instance WHERE provider_config_id = :providerConfigId
                """)
                .param("providerConfigId", providerConfigId)
                .query(Long.class)
                .single();
    }

    public void clearAllDefaults() {
        jdbcClient.sql("UPDATE ai_model_instance SET is_default = 0 WHERE is_default = 1")
                .update();
    }

    public void setDefaultById(Long id) {
        jdbcClient.sql("UPDATE ai_model_instance SET is_default = 1, updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("id", id)
                .update();
    }

    public Long insert(ModelInstanceEntity entity) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO ai_model_instance
                    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
                VALUES
                    (:instanceKey, :name, :providerConfigId, :modelId, :isDefault, :enabled, :description)
                """)
                .param("instanceKey", entity.instanceKey())
                .param("name", entity.name())
                .param("providerConfigId", entity.providerConfigId())
                .param("modelId", entity.modelId())
                .param("isDefault", entity.isDefault() ? 1 : 0)
                .param("enabled", entity.enabled() ? 1 : 0)
                .param("description", entity.description())
                .update(keyHolder, "id");
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to retrieve generated id for ai_model_instance");
        }
        return key.longValue();
    }

    public int update(ModelInstanceEntity entity) {
        return jdbcClient.sql("""
                UPDATE ai_model_instance
                SET instance_key = :instanceKey,
                    name = :name,
                    provider_config_id = :providerConfigId,
                    model_id = :modelId,
                    is_default = :isDefault,
                    enabled = :enabled,
                    description = :description,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = :id
                """)
                .param("id", entity.id())
                .param("instanceKey", entity.instanceKey())
                .param("name", entity.name())
                .param("providerConfigId", entity.providerConfigId())
                .param("modelId", entity.modelId())
                .param("isDefault", entity.isDefault() ? 1 : 0)
                .param("enabled", entity.enabled() ? 1 : 0)
                .param("description", entity.description())
                .update();
    }

    public int deleteById(Long id) {
        return jdbcClient.sql("DELETE FROM ai_model_instance WHERE id = :id")
                .param("id", id)
                .update();
    }

    private static ModelInstanceEntity mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ModelInstanceEntity(
                rs.getLong("id"),
                rs.getString("instance_key"),
                rs.getString("name"),
                rs.getLong("provider_config_id"),
                rs.getString("model_id"),
                rs.getBoolean("is_default"),
                rs.getBoolean("enabled"),
                rs.getString("description"),
                ProviderConfigRepository.toLocalDateTime(rs.getTimestamp("created_at")),
                ProviderConfigRepository.toLocalDateTime(rs.getTimestamp("updated_at"))
        );
    }
}
