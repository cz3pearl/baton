package me.mzj.baton.lang.ai.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCacheFingerprints;
import me.mzj.baton.lang.ai.AiCallContract;
import me.mzj.baton.lang.ai.AiCallContractRegistry;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiErrorCode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.AiModelRoutingConfig;
import me.mzj.baton.lang.ai.AiRuntimeService;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import me.mzj.baton.lang.ai.StrictJsonParser;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 步骤 4.5 {@code ai.call} / {@code ai.call_sequence} 前置状态 {@code state} 联合校验与单事务原子预置器
 * （{@code docs/tests/README.md} 三、8（四））：
 * <ul>
 *   <li>{@code !stateKeyPresent} 时免开写事务，直接执行 {@link AiStateExporter#read(DataSource)} 并与
 *       {@link AiStateExporter#emptyState()} 做值相等及规范键序逐字节核对；</li>
 *   <li>{@code stateKeyPresent} 时仅允许 7 个顶层键 {@code {"finalized", "designs", "allocated_ids", "executions", "model_instances", "ai_cache", "ai_call_logs"}}；</li>
 *   <li>在单个 {@link JdbcTransactions#write} 写事务内调用 {@link LinkStateSeeder#seedBaseInTransaction} 并在同一 {@link Connection} 上
 *       按序校验写入 {@code ai_provider_config}（同 {@code provider_key} 共享 1 行且显式写入必填列 {@code name = provider_key}）、
 *       {@code ai_model_instance}、{@code ai_cache} 与 {@code ai_call_log}（严格区分直调分支与 17 种 {@link AiCallKind} 框架分支）；</li>
 *   <li>任何违规或约束冲突均转抛 {@link StateRejectedException} 触发整单原子回滚（零脏行残留且保留沙盒预置 {@code builtin.json} 内置类型），
 *       提交后与 {@link AiStateExporter#read(DataSource)} 做往返一致性自检。</li>
 * </ul>
 */
public final class AiStateSeeder {

    /**
     * {@code V1__baseline_schema.sql} 定义的 6 种通道协议类型白名单。
     */
    public static final Set<String> ALLOWED_PROVIDER_TYPES = Set.of(
            "agy-cli",
            "openai",
            "anthropic",
            "gemini",
            "claude-cli",
            "codex-cli"
    );

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final int MAX_INSTANCE_NAME_LEN = 128;
    private static final int MAX_MODEL_ID_LEN = 128;
    private static final int MAX_PROVIDER_TYPE_LEN = 32;
    private static final int MAX_CALL_KIND_LEN = 32;
    private static final Pattern HEX_64_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    private static final List<String> BASE_LINK_KEYS = List.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions"
    );

    private static final Set<String> ALLOWED_STATE_KEYS = Set.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "model_instances",
            "ai_cache",
            "ai_call_logs"
    );

    private static final Set<String> MI_ALLOWED_KEYS = Set.of(
            "instance_key",
            "name",
            "provider_key",
            "provider_type",
            "provider_enabled",
            "model_id",
            "enabled",
            "is_default"
    );
    private static final List<String> MI_REQUIRED_KEYS = List.of("instance_key", "model_id");

    private static final Set<String> CACHE_ALLOWED_KEYS = Set.of(
            "call_kind",
            "prompt_version",
            "model_instance",
            "input",
            "output",
            "fingerprint"
    );
    private static final List<String> CACHE_REQUIRED_KEYS = List.of("call_kind", "input", "output");

    private static final Set<String> LOG_ALLOWED_KEYS = Set.of(
            "instance_key",
            "provider_type",
            "model_id",
            "call_kind",
            "prompt_version",
            "fingerprint",
            "cache_hit",
            "execution_id",
            "instance_position",
            "status",
            "prompt",
            "reply",
            "error_message"
    );
    private static final List<String> LOG_REQUIRED_KEYS = List.of("status", "prompt");
    private static final List<String> LOG_FRAMEWORK_TRIGGER_KEYS = List.of(
            "call_kind",
            "prompt_version",
            "fingerprint",
            "execution_id",
            "instance_position"
    );
    private static final List<String> LOG_FRAMEWORK_REQUIRED_KEYS = List.of(
            "call_kind",
            "prompt_version",
            "fingerprint",
            "cache_hit"
    );

    private AiStateSeeder() {
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) {
        return seed(dataSource, state, stateKeyPresent, capability, AiCallContractRegistry.withDefaultContracts());
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability,
            AiCallContractRegistry contractRegistry
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(contractRegistry, "contractRegistry");
        if (!stateKeyPresent) {
            ObjectNode expected = AiStateExporter.emptyState();
            ObjectNode actual = AiStateExporter.read(dataSource);
            if (!expected.equals(actual)
                    || !CanonicalJsonPrinter.printJsonNode(expected)
                            .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
                throw new IllegalStateException(
                        "AI 调用阶段未携带前置 state 时数据库存在未清理残留数据：期望 " + expected + "，实际 " + actual
                );
            }
            return actual;
        }

        validateTopLevelState(state);

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedBaseInTransaction(catalog, conn, state, true, capability, contractRegistry);
        });

        ObjectNode actual = AiStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "AI 调用阶段预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
            );
        }
        return actual;
    }

    public static ObjectNode seedBaseInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) throws SQLException {
        return seedBaseInTransaction(
                catalog,
                conn,
                state,
                stateKeyPresent,
                capability,
                AiCallContractRegistry.withDefaultContracts()
        );
    }

    public static ObjectNode seedBaseInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability,
            AiCallContractRegistry contractRegistry
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(contractRegistry, "contractRegistry");
        try {
            return seedInTransaction(catalog, conn, state, stateKeyPresent, capability, contractRegistry);
        } catch (DbStorageException ex) {
            throw new StateRejectedException("state 无法存入数据库（" + ex.code() + "）: " + ex.getMessage(), ex);
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)
                    || DbConstraintClassifier.extractConstraintName(ex).isPresent()) {
                throw new StateRejectedException("state 违反数据库约束: " + ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    /**
     * 在既有写事务连接上将 {@code state} 中的 {@code model_instances}、{@code ai_cache}、{@code ai_call_logs}
     * 三类 AI 账本切片装入数据库，并将规范化导出节点挂载至 {@code targetRoot}（供第 B/C 级运行态同连接复用）。
     */
    public static ObjectNode seedAiLedgersOnConnection(
            Connection conn,
            JsonNode state,
            AiCallContractRegistry registry,
            ObjectNode targetRoot
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(targetRoot, "targetRoot");
        if (state.isNull() || !state.isObject()) {
            throw reject("state 给出时必须是 JSON 对象，不能为 null 或其他类型");
        }
        for (String arrKey : List.of("model_instances", "ai_cache", "ai_call_logs")) {
            if (state.has(arrKey)) {
                JsonNode node = state.get(arrKey);
                if (node == null || node.isNull() || !node.isArray()) {
                    throw reject("state." + arrKey + " 必须是数组");
                }
            }
        }

        try {
            Map<String, SeededExecutionInfo> execByIdent = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, ident, stage_ident FROM run_execution ORDER BY id ASC");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long rowId = rs.getLong(1);
                    String ident = rs.getString(2);
                    String stage = rs.getString(3);
                    execByIdent.put(ident, new SeededExecutionInfo(rowId, ident, stage));
                }
            }

            ArrayNode expectedModelInstances = seedModelInstances(conn, state.get("model_instances"));
            ArrayNode expectedAiCache = seedAiCache(conn, state.get("ai_cache"), registry);
            ArrayNode expectedAiCallLogs = seedAiCallLogs(conn, state.get("ai_call_logs"), execByIdent);

            targetRoot.set("model_instances", expectedModelInstances);
            targetRoot.set("ai_cache", expectedAiCache);
            targetRoot.set("ai_call_logs", expectedAiCallLogs);
            return targetRoot;
        } catch (DbStorageException ex) {
            throw new StateRejectedException("state 无法存入数据库（" + ex.code() + "）: " + ex.getMessage(), ex);
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)
                    || DbConstraintClassifier.extractConstraintName(ex).isPresent()) {
                throw new StateRejectedException("state 违反数据库约束: " + ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    private static void validateTopLevelState(JsonNode state) {
        if (state == null || state.isNull() || !state.isObject()) {
            throw reject("state 给出时必须是 JSON 对象，不能为 null 或其他类型");
        }
        for (Iterator<String> it = state.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ALLOWED_STATE_KEYS.contains(key)) {
                throw reject("state 含未知或不允许的键: " + key);
            }
        }
        for (String arrKey : List.of("model_instances", "ai_cache", "ai_call_logs")) {
            if (state.has(arrKey)) {
                JsonNode node = state.get(arrKey);
                if (node == null || node.isNull() || !node.isArray()) {
                    throw reject("state." + arrKey + " 必须是数组");
                }
            }
        }
    }

    private static ObjectNode seedInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability,
            AiCallContractRegistry contractRegistry
    ) throws SQLException {
        if (!stateKeyPresent) {
            return AiStateExporter.emptyState();
        }
        validateTopLevelState(state);

        ObjectNode baseState = NF.objectNode();
        for (String key : BASE_LINK_KEYS) {
            if (state.has(key)) {
                baseState.set(key, state.get(key));
            }
        }

        ObjectNode expectedRoot = LinkStateSeeder.seedBaseInTransaction(
                catalog,
                conn,
                baseState,
                true,
                capability
        );

        return seedAiLedgersOnConnection(conn, state, contractRegistry, expectedRoot);
    }

    private static ArrayNode seedModelInstances(Connection conn, JsonNode rawMis) throws SQLException {
        ArrayNode expected = NF.arrayNode();
        if (rawMis == null) {
            return expected;
        }
        if (!rawMis.isArray()) {
            throw reject("state.model_instances 必须是数组");
        }

        Set<String> seenInstanceKeys = new HashSet<>();
        Map<String, SeededProvider> providersSeen = new LinkedHashMap<>();

        String insertProviderSql = """
                INSERT INTO ai_provider_config (config_key, name, provider_type, enabled)
                VALUES (?, ?, ?, ?)
                """;
        String insertInstanceSql = """
                INSERT INTO ai_model_instance (instance_key, name, provider_config_id, model_id, is_default, enabled)
                VALUES (?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement psProv = conn.prepareStatement(insertProviderSql, Statement.RETURN_GENERATED_KEYS);
             PreparedStatement psInst = conn.prepareStatement(insertInstanceSql)) {
            for (int idx = 0; idx < rawMis.size(); idx++) {
                JsonNode rm = rawMis.get(idx);
                String where = "state.model_instances[" + idx + "]";
                validateSeedItemObject(rm, MI_ALLOWED_KEYS, MI_REQUIRED_KEYS, where);

                String ikey = requireString(rm, "instance_key", where);
                if (!AiModelRoutingConfig.isValidKeyIdent64(ikey)
                        || AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE.equals(ikey)) {
                    throw reject(where + ".instance_key 不合法或使用了保留名 fake-default: " + ikey);
                }
                if (!seenInstanceKeys.add(ikey)) {
                    throw reject(where + ".instance_key 重复: " + ikey);
                }

                String name = rm.has("name") ? requireString(rm, "name", where) : ikey;
                if (!InstRuntimeService.isPlainTextValid(name, false) || name.length() > MAX_INSTANCE_NAME_LEN) {
                    throw reject(where + ".name 不合法或超过 128 字符列宽: " + name);
                }

                String pkey = rm.has("provider_key") ? requireString(rm, "provider_key", where) : ("prov-" + ikey);
                if (!AiModelRoutingConfig.isValidKeyIdent64(pkey)) {
                    throw reject(where + ".provider_key 不合法或超过 64 字符列宽: " + pkey);
                }

                String ptype = rm.has("provider_type") ? requireString(rm, "provider_type", where) : "openai";
                if (!ALLOWED_PROVIDER_TYPES.contains(ptype) || ptype.length() > MAX_PROVIDER_TYPE_LEN) {
                    throw reject(where + ".provider_type 不在 V1 协议白名单中: " + ptype);
                }

                boolean penabled = !rm.has("provider_enabled") || requireBoolean(rm, "provider_enabled", where);

                SeededProvider provider = providersSeen.get(pkey);
                if (provider != null) {
                    if (!provider.providerType().equals(ptype) || provider.providerEnabled() != penabled) {
                        throw reject(where + ".provider_key (" + pkey
                                + ") 与前序同通道记录的 provider_type 或 provider_enabled 不一致");
                    }
                } else {
                    psProv.setString(1, pkey);
                    psProv.setString(2, pkey);
                    psProv.setString(3, ptype);
                    psProv.setInt(4, penabled ? 1 : 0);
                    psProv.executeUpdate();
                    long provId;
                    try (ResultSet keys = psProv.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("插入预置 ai_provider_config 未返回主键: " + pkey);
                        }
                        provId = keys.getLong(1);
                    }
                    provider = new SeededProvider(provId, ptype, penabled);
                    providersSeen.put(pkey, provider);
                }

                String mid = requireString(rm, "model_id", where);
                if (!InstRuntimeService.isPlainTextValid(mid, true) || mid.length() > MAX_MODEL_ID_LEN) {
                    throw reject(where + ".model_id 不合法或超过 128 字符列宽: " + mid);
                }

                boolean enabled = !rm.has("enabled") || requireBoolean(rm, "enabled", where);
                boolean isDef = rm.has("is_default") && requireBoolean(rm, "is_default", where);

                psInst.setString(1, ikey);
                psInst.setString(2, name);
                psInst.setLong(3, provider.rowId());
                psInst.setString(4, mid);
                psInst.setInt(5, isDef ? 1 : 0);
                psInst.setInt(6, enabled ? 1 : 0);
                psInst.executeUpdate();

                expected.add(AiStateExporter.buildExportedModelInstanceJson(
                        ikey, name, pkey, ptype, penabled, mid, enabled, isDef
                ));
            }
        }
        return expected;
    }

    private static ArrayNode seedAiCache(
            Connection conn,
            JsonNode rawCaches,
            AiCallContractRegistry contractRegistry
    ) throws SQLException {
        ArrayNode expected = NF.arrayNode();
        if (rawCaches == null) {
            return expected;
        }
        if (!rawCaches.isArray()) {
            throw reject("state.ai_cache 必须是数组");
        }

        Set<String> seenFingerprints = new HashSet<>();
        String insertSql = """
                INSERT INTO ai_cache (
                    fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                ) VALUES (?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            for (int idx = 0; idx < rawCaches.size(); idx++) {
                JsonNode rc = rawCaches.get(idx);
                String where = "state.ai_cache[" + idx + "]";
                validateSeedItemObject(rc, CACHE_ALLOWED_KEYS, CACHE_REQUIRED_KEYS, where);

                String ck = requireString(rc, "call_kind", where);
                AiCallContract contract = contractRegistry.findByLabel(ck)
                        .orElseThrow(() -> reject(where + ".call_kind 未实现或未注册: " + ck));

                String pv = rc.has("prompt_version")
                        ? requireString(rc, "prompt_version", where)
                        : contract.defaultPromptVersion();
                if (!PromptTemplateLoader.isValidPromptVersion(pv)) {
                    throw reject(where + ".prompt_version 不合法: " + pv);
                }

                String mi = rc.has("model_instance")
                        ? requireString(rc, "model_instance", where)
                        : AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE;
                if (!AiModelRoutingConfig.isValidKeyIdent64(mi)) {
                    throw reject(where + ".model_instance 不合法: " + mi);
                }

                final JsonNode canonIn;
                try {
                    canonIn = contract.validateAndCanonicalizeInput(rc.get("input"));
                } catch (AiException ex) {
                    throw reject(where + ".input 不符合 " + ck + " 固定输入契约 (" + ex.code() + "): " + ex.getMessage());
                }

                JsonNode rawOut = rc.get("output");
                if (rawOut == null || !rawOut.isObject()) {
                    throw reject(where + ".output 必须是 JSON 对象");
                }
                final JsonNode canonOut;
                try {
                    StrictJsonParser.ensureStandardJsonValue(rawOut, AiErrorCode.AI_OUTPUT_INVALID);
                    canonOut = contract.validateAndCanonicalizeOutput(
                            CanonicalJsonPrinter.printCompactJsonNode(rawOut),
                            canonIn
                    );
                } catch (AiException ex) {
                    throw reject(where + ".output 不符合 " + ck + " 固定输出契约 (" + ex.code() + "): " + ex.getMessage());
                }

                JsonNode strippedIn = contract.stripInstanceIdsForFingerprint(canonIn);
                String fp = AiCacheFingerprints.computeFingerprint(ck, pv, mi, strippedIn);
                if (rc.has("fingerprint")) {
                    String givenFp = requireString(rc, "fingerprint", where);
                    if (!fp.equals(givenFp)) {
                        throw reject(where + ".fingerprint (" + givenFp + ") 与计算的 SHA-256 指纹 (" + fp + ") 不一致");
                    }
                }
                if (!seenFingerprints.add(fp)) {
                    throw reject(where + " 存在重复缓存指纹: " + fp);
                }

                String canonicalInputJson = CanonicalJsonPrinter.printCompactJsonNode(strippedIn);
                String responseJson = CanonicalJsonPrinter.printCompactJsonNode(canonOut);

                ps.setString(1, fp);
                ps.setString(2, ck);
                ps.setString(3, pv);
                ps.setString(4, mi);
                ps.setString(5, canonicalInputJson);
                ps.setString(6, responseJson);
                ps.executeUpdate();

                expected.add(AiStateExporter.buildExportedCacheJson(
                        fp, ck, pv, mi, strippedIn, canonOut
                ));
            }
        }
        return expected;
    }

    private static ArrayNode seedAiCallLogs(
            Connection conn,
            JsonNode rawLogs,
            Map<String, SeededExecutionInfo> execByIdent
    ) throws SQLException {
        ArrayNode expected = NF.arrayNode();
        if (rawLogs == null) {
            return expected;
        }
        if (!rawLogs.isArray()) {
            throw reject("state.ai_call_logs 必须是数组");
        }

        String insertSql = """
                INSERT INTO ai_call_log (
                    instance_key, provider_type, model_id, prompt, reply, status, error_message,
                    call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            for (int idx = 0; idx < rawLogs.size(); idx++) {
                JsonNode rl = rawLogs.get(idx);
                String where = "state.ai_call_logs[" + idx + "]";
                validateSeedItemObject(rl, LOG_ALLOWED_KEYS, LOG_REQUIRED_KEYS, where);

                String status = requireString(rl, "status", where);
                if (!"SUCCESS".equals(status) && !"FAILED".equals(status)) {
                    throw reject(where + ".status 取值不合法: " + status);
                }

                String prompt = requireString(rl, "prompt", where);
                if (prompt.isEmpty()) {
                    throw reject(where + ".prompt 必须是长度 >= 1 的字符串");
                }

                String instanceKey = null;
                if (rl.has("instance_key")) {
                    instanceKey = requireString(rl, "instance_key", where);
                    if (!AiModelRoutingConfig.isValidKeyIdent64(instanceKey)) {
                        throw reject(where + ".instance_key 不合法: " + instanceKey);
                    }
                }

                String providerType = null;
                if (rl.has("provider_type")) {
                    providerType = requireString(rl, "provider_type", where);
                    if (!InstRuntimeService.isPlainTextValid(providerType, true)
                            || providerType.length() > MAX_PROVIDER_TYPE_LEN) {
                        throw reject(where + ".provider_type 不合法或超长: " + providerType);
                    }
                }

                String modelId = null;
                if (rl.has("model_id")) {
                    modelId = requireString(rl, "model_id", where);
                    if (!InstRuntimeService.isPlainTextValid(modelId, true)
                            || modelId.length() > MAX_MODEL_ID_LEN) {
                        throw reject(where + ".model_id 不合法或超长: " + modelId);
                    }
                }

                String reply = null;
                if (rl.has("reply")) {
                    reply = requireString(rl, "reply", where);
                    if (reply.isEmpty()) {
                        throw reject(where + ".reply 必须是长度 >= 1 的字符串");
                    }
                }

                String errorMessage = null;
                if (rl.has("error_message")) {
                    errorMessage = requireString(rl, "error_message", where);
                    if (errorMessage.isEmpty()) {
                        throw reject(where + ".error_message 必须是长度 >= 1 的字符串");
                    }
                }

                Boolean explicitCacheHit = rl.has("cache_hit")
                        ? requireBoolean(rl, "cache_hit", where)
                        : null;

                boolean hasFwKey = false;
                for (String fwKey : LOG_FRAMEWORK_TRIGGER_KEYS) {
                    if (rl.has(fwKey)) {
                        hasFwKey = true;
                        break;
                    }
                }
                boolean isFramework = hasFwKey || Boolean.TRUE.equals(explicitCacheHit);

                String callKind = null;
                String promptVersion = null;
                String fingerprint = null;
                boolean cacheHitVal;
                String executionIdent = null;
                Long executionRowId = null;
                String instancePosition = null;

                if (!isFramework) {
                    // 直调调试日志分支：cache_hit 若显式给出必须为 false
                    cacheHitVal = false;
                } else {
                    // 框架调用日志分支（chk_ai_call_log_framework）
                    for (String reqFw : LOG_FRAMEWORK_REQUIRED_KEYS) {
                        if (!rl.has(reqFw)) {
                            throw reject(where + " 框架日志缺少必填键: " + reqFw);
                        }
                    }
                    callKind = requireString(rl, "call_kind", where);
                    if (AiCallKind.tryFromLabel(callKind).isEmpty() || callKind.length() > MAX_CALL_KIND_LEN) {
                        throw reject(where + ".call_kind 不属于规范 17 种调用或超过列宽: " + callKind);
                    }
                    promptVersion = requireString(rl, "prompt_version", where);
                    if (!PromptTemplateLoader.isValidPromptVersion(promptVersion)) {
                        throw reject(where + ".prompt_version 不合法: " + promptVersion);
                    }
                    fingerprint = requireString(rl, "fingerprint", where);
                    if (!HEX_64_PATTERN.matcher(fingerprint).matches()) {
                        throw reject(where + ".fingerprint 必须是 64 位小写十六进制字符串: " + fingerprint);
                    }
                    cacheHitVal = explicitCacheHit;

                    SeededExecutionInfo execInfo = null;
                    if (rl.has("execution_id")) {
                        executionIdent = requireString(rl, "execution_id", where);
                        execInfo = execByIdent.get(executionIdent);
                        if (execInfo == null) {
                            throw reject(where + ".execution_id 在 state.executions 中不存在: " + executionIdent);
                        }
                        executionRowId = execInfo.rowId();
                    }

                    if (rl.has("instance_position")) {
                        if (execInfo == null) {
                            throw reject(where + ".instance_position 给出时必须同时给出 execution_id");
                        }
                        instancePosition = requireString(rl, "instance_position", where);
                        InstancePosition parsedPos;
                        try {
                            parsedPos = InstancePosition.parse(instancePosition);
                        } catch (LexException | IllegalArgumentException ex) {
                            throw reject(where + ".instance_position 词法不合法: " + instancePosition);
                        }
                        if (!parsedPos.stage().equals(execInfo.stage())
                                || instancePosition.length() > AiRuntimeService.MAX_INSTANCE_POSITION_LENGTH) {
                            throw reject(where + ".instance_position 的环节与执行 stage 不一致或超过 512 列宽: "
                                    + instancePosition);
                        }
                    }
                }

                setNullableVarchar(ps, 1, instanceKey);
                setNullableVarchar(ps, 2, providerType);
                setNullableVarchar(ps, 3, modelId);
                ps.setString(4, prompt);
                setNullableLongText(ps, 5, reply);
                ps.setString(6, status);
                setNullableLongText(ps, 7, errorMessage);
                setNullableVarchar(ps, 8, callKind);
                setNullableVarchar(ps, 9, promptVersion);
                setNullableVarchar(ps, 10, fingerprint);
                ps.setInt(11, cacheHitVal ? 1 : 0);
                if (executionRowId != null) {
                    ps.setLong(12, executionRowId);
                } else {
                    ps.setNull(12, Types.BIGINT);
                }
                setNullableVarchar(ps, 13, instancePosition);
                ps.executeUpdate();

                expected.add(AiStateExporter.buildExportedLogJson(
                        instanceKey,
                        providerType,
                        modelId,
                        callKind,
                        promptVersion,
                        fingerprint,
                        cacheHitVal,
                        executionIdent,
                        instancePosition,
                        status,
                        prompt,
                        reply,
                        errorMessage
                ));
            }
        }
        return expected;
    }

    private static void validateSeedItemObject(
            JsonNode obj,
            Set<String> allowedKeys,
            List<String> requiredKeys,
            String where
    ) {
        if (obj == null || !obj.isObject() || obj.isEmpty()) {
            throw reject(where + " 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> prop : obj.properties()) {
            if (prop.getValue() == null || prop.getValue().isNull()) {
                throw reject(where + "." + prop.getKey() + " 不能为 null");
            }
        }
        for (Iterator<String> it = obj.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!allowedKeys.contains(key)) {
                throw reject(where + " 含未知键: " + key);
            }
        }
        for (String req : requiredKeys) {
            if (!obj.has(req)) {
                throw reject(where + " 缺少必填键: " + req);
            }
        }
    }

    private static String requireString(JsonNode obj, String key, String where) {
        JsonNode child = obj.get(key);
        if (child == null || !child.isTextual()) {
            throw reject(where + "." + key + " 必须是字符串");
        }
        return child.textValue();
    }

    private static boolean requireBoolean(JsonNode obj, String key, String where) {
        JsonNode child = obj.get(key);
        if (child == null || !child.isBoolean()) {
            throw reject(where + "." + key + " 必须是布尔值");
        }
        return child.booleanValue();
    }

    private static void setNullableVarchar(PreparedStatement ps, int index, String value) throws SQLException {
        if (value != null) {
            ps.setString(index, value);
        } else {
            ps.setNull(index, Types.VARCHAR);
        }
    }

    private static void setNullableLongText(PreparedStatement ps, int index, String value) throws SQLException {
        if (value != null) {
            ps.setString(index, value);
        } else {
            ps.setNull(index, Types.LONGVARCHAR);
        }
    }

    private static StateRejectedException reject(String message) {
        return new StateRejectedException(message);
    }

    private record SeededExecutionInfo(long rowId, String ident, String stage) {
    }

    private record SeededProvider(long rowId, String providerType, boolean providerEnabled) {
    }
}
