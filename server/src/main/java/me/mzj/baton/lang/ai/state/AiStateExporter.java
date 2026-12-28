package me.mzj.baton.lang.ai.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallResult;
import me.mzj.baton.lang.ai.StrictJsonParser;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.link.state.LinkStateExporter;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 步骤 4.5 AI 调用框架阶段的统一规范状态导出器与响应 JSON 序列化器（{@code docs/tests/README.md} 三、8（三）（四））：
 * <ul>
 *   <li>顶层固定 6 切片键序 {@code ["library", "allocated_ids", "executions", "model_instances", "ai_cache", "ai_call_logs"]}；</li>
 *   <li>在单次只读事务同一 {@link Connection} 内先调用 {@link LinkStateExporter#export(Connection)} 导出基础三切片，
 *       再依次读取 {@code model_instances}、{@code ai_cache}、{@code ai_call_logs}（排除自增主键、追踪号、耗时与时间戳等非确定性物理列）。</li>
 * </ul>
 */
public final class AiStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SELECT_MODEL_INSTANCES_SQL = """
            SELECT m.instance_key,
                   m.name,
                   p.config_key,
                   p.provider_type,
                   p.enabled AS provider_enabled,
                   m.model_id,
                   m.enabled AS instance_enabled,
                   m.is_default
            FROM ai_model_instance m
            JOIN ai_provider_config p ON p.id = m.provider_config_id
            ORDER BY m.id ASC
            """;

    private static final String SELECT_AI_CACHE_SQL = """
            SELECT fingerprint,
                   call_kind,
                   prompt_version,
                   model_instance,
                   canonical_input_json,
                   response_json
            FROM ai_cache
            ORDER BY id ASC
            """;

    private static final String SELECT_AI_CALL_LOGS_SQL = """
            SELECT l.instance_key,
                   l.provider_type,
                   l.model_id,
                   l.call_kind,
                   l.prompt_version,
                   l.fingerprint,
                   l.cache_hit,
                   e.ident AS execution_ident,
                   l.instance_position,
                   l.status,
                   l.prompt,
                   l.reply,
                   l.error_message
            FROM ai_call_log l
            LEFT JOIN run_execution e ON e.id = l.execution_id
            ORDER BY l.id ASC
            """;

    private AiStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = LinkStateExporter.emptyState();
        root.putArray("model_instances");
        root.putArray("ai_cache");
        root.putArray("ai_call_logs");
        return root;
    }

    public static ObjectNode read(DataSource dataSource) {
        return JdbcTransactions.read(dataSource, AiStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = LinkStateExporter.export(conn);
        return appendAiSlices(conn, root);
    }

    /**
     * 在同一只读事务连接上将 {@code model_instances}、{@code ai_cache}、{@code ai_call_logs} 三切片追加至 {@code targetRoot}。
     */
    public static ObjectNode appendAiSlices(Connection conn, ObjectNode targetRoot) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(targetRoot, "targetRoot");
        targetRoot.set("model_instances", readModelInstances(conn));
        targetRoot.set("ai_cache", readAiCache(conn));
        targetRoot.set("ai_call_logs", readAiCallLogs(conn));
        return targetRoot;
    }

    public static ObjectNode buildExportedModelInstanceJson(
            String instanceKey,
            String name,
            String providerKey,
            String providerType,
            boolean providerEnabled,
            String modelId,
            boolean enabled,
            boolean isDefault
    ) {
        ObjectNode out = NF.objectNode();
        out.put("instance_key", instanceKey);
        out.put("name", name);
        out.put("provider_key", providerKey);
        out.put("provider_type", providerType);
        out.put("provider_enabled", providerEnabled);
        out.put("model_id", modelId);
        out.put("enabled", enabled);
        out.put("is_default", isDefault);
        return out;
    }

    public static ObjectNode buildExportedCacheJson(
            String fingerprint,
            String callKind,
            String promptVersion,
            String modelInstance,
            JsonNode canonicalInput,
            JsonNode output
    ) {
        ObjectNode out = NF.objectNode();
        out.put("fingerprint", fingerprint);
        out.put("call_kind", callKind);
        out.put("prompt_version", promptVersion);
        out.put("model_instance", modelInstance);
        out.set("canonical_input", canonicalInput);
        out.set("output", output);
        return out;
    }

    public static ObjectNode buildExportedLogJson(
            String instanceKey,
            String providerType,
            String modelId,
            String callKind,
            String promptVersion,
            String fingerprint,
            boolean cacheHit,
            String executionId,
            String instancePosition,
            String status,
            String prompt,
            String reply,
            String errorMessage
    ) {
        ObjectNode out = NF.objectNode();
        if (instanceKey != null) {
            out.put("instance_key", instanceKey);
        }
        if (providerType != null) {
            out.put("provider_type", providerType);
        }
        if (modelId != null) {
            out.put("model_id", modelId);
        }
        if (callKind != null) {
            out.put("call_kind", callKind);
        }
        if (promptVersion != null) {
            out.put("prompt_version", promptVersion);
        }
        if (fingerprint != null) {
            out.put("fingerprint", fingerprint);
        }
        out.put("cache_hit", cacheHit);
        if (executionId != null) {
            out.put("execution_id", executionId);
        }
        if (instancePosition != null) {
            out.put("instance_position", instancePosition);
        }
        out.put("status", status);
        out.put("prompt", prompt);
        if (reply != null) {
            out.put("reply", reply);
        }
        if (errorMessage != null) {
            out.put("error_message", errorMessage);
        }
        return out;
    }

    public static ObjectNode toCallSequenceResultJson(List<AiCallResult> results) {
        Objects.requireNonNull(results, "results");
        ObjectNode payload = NF.objectNode();
        ArrayNode arr = NF.arrayNode(results.size());
        for (AiCallResult item : results) {
            arr.add(item.toJson());
        }
        payload.set("results", arr);
        return payload;
    }

    private static ArrayNode readModelInstances(Connection conn) throws SQLException {
        ArrayNode arr = NF.arrayNode();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_MODEL_INSTANCES_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                arr.add(buildExportedModelInstanceJson(
                        rs.getString("instance_key"),
                        rs.getString("name"),
                        rs.getString("config_key"),
                        rs.getString("provider_type"),
                        rs.getInt("provider_enabled") != 0,
                        rs.getString("model_id"),
                        rs.getInt("instance_enabled") != 0,
                        rs.getInt("is_default") != 0
                ));
            }
        }
        return arr;
    }

    private static ArrayNode readAiCache(Connection conn) throws SQLException {
        ArrayNode arr = NF.arrayNode();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_AI_CACHE_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                JsonNode canonInput = StrictJsonParser.parseStrict(rs.getString("canonical_input_json"));
                JsonNode output = StrictJsonParser.parseStrict(rs.getString("response_json"));
                arr.add(buildExportedCacheJson(
                        rs.getString("fingerprint"),
                        rs.getString("call_kind"),
                        rs.getString("prompt_version"),
                        rs.getString("model_instance"),
                        canonInput,
                        output
                ));
            }
        }
        return arr;
    }

    private static ArrayNode readAiCallLogs(Connection conn) throws SQLException {
        ArrayNode arr = NF.arrayNode();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_AI_CALL_LOGS_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                arr.add(buildExportedLogJson(
                        rs.getString("instance_key"),
                        rs.getString("provider_type"),
                        rs.getString("model_id"),
                        rs.getString("call_kind"),
                        rs.getString("prompt_version"),
                        rs.getString("fingerprint"),
                        rs.getInt("cache_hit") != 0,
                        rs.getString("execution_ident"),
                        rs.getString("instance_position"),
                        rs.getString("status"),
                        rs.getString("prompt"),
                        rs.getString("reply"),
                        rs.getString("error_message")
                ));
            }
        }
        return arr;
    }
}
