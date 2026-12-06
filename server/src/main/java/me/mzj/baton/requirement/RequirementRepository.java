package me.mzj.baton.requirement;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class RequirementRepository {

    private static final RowMapper<RequirementEntity> ROW_MAPPER = RequirementRepository::mapRow;

    private final JdbcClient jdbcClient;

    public RequirementRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public long count(RequirementStatus status, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM requirement WHERE 1 = 1");
        Map<String, Object> params = new LinkedHashMap<>();
        appendFilterClauses(sql, params, status, keyword);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(Long.class).single();
    }

    public List<RequirementEntity> findPage(RequirementStatus status, String keyword, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, req_code, title, raw_description, clarified_spec, status, source,
                       conversation_id, delivery_note, created_at, updated_at
                FROM requirement
                WHERE 1 = 1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        appendFilterClauses(sql, params, status, keyword);

        sql.append(" ORDER BY id DESC LIMIT :limit OFFSET :offset");
        params.put("limit", limit);
        params.put("offset", offset);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(ROW_MAPPER).list();
    }

    public Optional<RequirementEntity> findById(Long id) {
        return jdbcClient.sql("""
                SELECT id, req_code, title, raw_description, clarified_spec, status, source,
                       conversation_id, delivery_note, created_at, updated_at
                FROM requirement
                WHERE id = :id
                """)
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<RequirementEntity> findByReqCode(String reqCode) {
        return jdbcClient.sql("""
                SELECT id, req_code, title, raw_description, clarified_spec, status, source,
                       conversation_id, delivery_note, created_at, updated_at
                FROM requirement
                WHERE req_code = :reqCode
                """)
                .param("reqCode", reqCode)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<String> findLatestReqCodeByPrefix(String prefix) {
        return jdbcClient.sql("""
                SELECT req_code
                FROM requirement
                WHERE req_code LIKE :prefix
                ORDER BY req_code DESC
                LIMIT 1
                """)
                .param("prefix", prefix + "%")
                .query(String.class)
                .optional();
    }

    public Long insert(RequirementEntity entity) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO requirement
                    (req_code, title, raw_description, clarified_spec, status, source, conversation_id, delivery_note)
                VALUES
                    (:reqCode, :title, :rawDescription, :clarifiedSpec, :status, :source, :conversationId, :deliveryNote)
                """)
                .param("reqCode", entity.reqCode())
                .param("title", entity.title())
                .param("rawDescription", entity.rawDescription())
                .param("clarifiedSpec", entity.clarifiedSpec())
                .param("status", entity.status().name())
                .param("source", entity.source().name())
                .param("conversationId", entity.conversationId())
                .param("deliveryNote", entity.deliveryNote())
                .update(keyHolder, "id");
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to retrieve generated id for requirement");
        }
        return key.longValue();
    }

    public int update(RequirementEntity entity) {
        return jdbcClient.sql("""
                UPDATE requirement
                SET title = :title,
                    raw_description = :rawDescription,
                    clarified_spec = :clarifiedSpec,
                    status = :status,
                    source = :source,
                    conversation_id = :conversationId,
                    delivery_note = :deliveryNote,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = :id
                """)
                .param("id", entity.id())
                .param("title", entity.title())
                .param("rawDescription", entity.rawDescription())
                .param("clarifiedSpec", entity.clarifiedSpec())
                .param("status", entity.status().name())
                .param("source", entity.source().name())
                .param("conversationId", entity.conversationId())
                .param("deliveryNote", entity.deliveryNote())
                .update();
    }

    public int deleteById(Long id) {
        return jdbcClient.sql("DELETE FROM requirement WHERE id = :id")
                .param("id", id)
                .update();
    }

    private static void appendFilterClauses(
            StringBuilder sql,
            Map<String, Object> params,
            RequirementStatus status,
            String keyword) {
        if (status != null) {
            sql.append(" AND status = :status");
            params.put("status", status.name());
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append("""
                     AND (LOWER(req_code) LIKE :kw
                          OR LOWER(title) LIKE :kw
                          OR LOWER(raw_description) LIKE :kw
                          OR LOWER(COALESCE(clarified_spec, '')) LIKE :kw)
                    """);
            params.put("kw", "%" + keyword.trim().toLowerCase(Locale.ROOT) + "%");
        }
    }

    private static RequirementEntity mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new RequirementEntity(
                rs.getLong("id"),
                rs.getString("req_code"),
                rs.getString("title"),
                rs.getString("raw_description"),
                rs.getString("clarified_spec"),
                RequirementStatus.fromValue(rs.getString("status")),
                RequirementSource.fromValue(rs.getString("source")),
                rs.getString("conversation_id"),
                rs.getString("delivery_note"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        );
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts != null ? ts.toLocalDateTime() : null;
    }
}
