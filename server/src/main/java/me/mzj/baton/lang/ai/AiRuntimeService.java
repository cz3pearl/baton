package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiInvocationBackend.AiInvocationContext;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.link.RunIdentAllocator;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 步骤 4.5 AI 调用核心有状态运行服务（纯 JDBC，零 Spring / 业务层 / 厂商驱动依赖，只增不删 R7）：
 * <ul>
 *   <li>严格按第 1–3 层优先级核对 {@code ai.call} 与 {@code ai.call_sequence}（{@code call_sequence} 先全量完成
 *       {@code calls[0..m-1]} 第 1 层子对象结构/键检查与第 2 层 ①–⑤ 参数契约检查，再执行第 ⑥ 步外层 {@code fake_ai} 检查并统一映射为
 *       {@link AiErrorCode#FAKE_AI_SCRIPT_INVALID}，再统一完成全部调用项的第 3 层 {@code run_execution} / {@code ai_model_instance}
 *       前置查表，保证任何前置报错零缓存、零日志副作用）；</li>
 *   <li>调用期每笔在独立的 {@link JdbcTransactions#write} 事务中提交：命中 {@code ai_cache} 直接复用不调用后端并写
 *       {@code cache_hit = 1, SUCCESS} 日志；未命中按输出合格（设 JDBC {@link Savepoint} 写 {@code ai_cache}，并发同指纹命中
 *       {@code uk_ai_cache_fingerprint} 时回滚到保存点安全降级，同事务写 {@code cache_hit = 0, SUCCESS} 日志）、输出不合格
 *       （写 {@code FAILED, reply = rawReply, error_message = 'AI_OUTPUT_INVALID'}）、假 AI 无匹配（写
 *       {@code FAILED, reply = NULL, error_message = 'FAKE_AI_NO_MATCH'}）、后端抛错（写
 *       {@code FAILED, reply = NULL, error_message = throwError}）五分支确定性落表，确保序列中途调用期失败时前序缓存/日志与本笔失败日志完整保留。</li>
 * </ul>
 */
public final class AiRuntimeService {

    public static final int MAX_INSTANCE_POSITION_LENGTH = 512;

    static final int MAX_STANDALONE_DEADLOCK_RETRIES = 5;

    /**
     * 独立事务入口（{@link #executeSingleInvocation} 分支 ①）并发写入 {@code ai_cache} 唯一索引
     * {@code uk_ai_cache_fingerprint} 的静态公平互斥锁：
     * <ul>
     *   <li>仅包裹模型调用与输出契约校验完成之后的极短 {@code ai_cache + ai_call_log} 落表事务，不在 {@code backend.invoke}
     *       期间持有，不影响多线程并发调用模型；</li>
     *   <li>消除 MySQL InnoDB {@code REPEATABLE READ} 下同一指纹存在尚未异步 purge 的 delete-marked 二级唯一索引记录时，
     *       多连接同时持有 {@code LOCK_S} 间隙锁再请求 {@code LOCK_X | LOCK_INSERT_INTENTION} 引发的 {@code 1213 (40001)} 死锁；
     *       后续未命中线程串行进入落表事务后仍真实命中已提交记录的 {@code uk_ai_cache_fingerprint} 唯一键冲突并经
     *       {@link Savepoint} 安全回退；</li>
     *   <li>单连接入口 {@link #callOnConnection} 由外层调用方持有 {@code run_execution FOR UPDATE}（及第 7/8 层共享账本锁）
     *       管理事务生命周期，不获取本锁，避免跨锁序环路。</li>
     * </ul>
     */
    private static final ReentrantLock STANDALONE_CACHE_WRITE_LOCK = new ReentrantLock(true);

    private static final DateTimeFormatter STORED_DATETIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static final List<String> CALL_REQUIRED_KEYS = List.of("call_kind", "input", "fake_ai");
    private static final List<String> SEQ_REQUIRED_KEYS = List.of("fake_ai", "calls");
    private static final List<String> SEQ_ITEM_REQUIRED_KEYS = List.of("call_kind", "input");
    private static final Set<String> CALL_OPTIONAL_KEYS = Set.of(
            "model_instance",
            "prompt_version",
            "execution_id",
            "instance_position"
    );

    private static final String SELECT_EXECUTION_SQL =
            "SELECT id, stage_ident FROM run_execution WHERE ident = ?";

    private static final String SELECT_MODEL_INSTANCE_SQL = """
            SELECT p.provider_type,
                   p.enabled AS provider_enabled,
                   m.model_id,
                   m.enabled AS instance_enabled
            FROM ai_model_instance m
            JOIN ai_provider_config p ON p.id = m.provider_config_id
            WHERE m.instance_key = ?
            """;

    private static final String SELECT_CACHE_BY_FP_SQL =
            "SELECT response_json FROM ai_cache WHERE fingerprint = ?";

    private static final String INSERT_CACHE_SQL = """
            INSERT INTO ai_cache (
                fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
            ) VALUES (?, ?, ?, ?, ?, ?)
            """;

    private static final String INSERT_CALL_LOG_SQL = """
            INSERT INTO ai_call_log (
                instance_key, provider_type, model_id, prompt, reply, status, error_message,
                duration_ms, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_EXECUTION_CALL_LOGS_ORDERED_SQL = """
            SELECT id,
                   call_kind,
                   prompt_version,
                   instance_key,
                   provider_type,
                   model_id,
                   cache_hit,
                   fingerprint,
                   instance_position,
                   status,
                   duration_ms,
                   created_at,
                   prompt,
                   reply,
                   error_message
            FROM ai_call_log
            WHERE execution_id = ?
            ORDER BY id ASC
            """;

    /**
     * 单次执行内关联 {@code ai_call_log} 的同连接只读快照（包含 {@code id}、实测 {@code duration_ms} 与字面 {@code created_at}，
     * 供运行态视图同连接聚合查询，保持既有 {@code AiStateExporter} 不变）。
     */
    public record ExecutionAiCallLogSnapshot(
            long id,
            String callKind,
            String promptVersion,
            String instanceKey,
            String providerType,
            String modelId,
            boolean cacheHit,
            String fingerprint,
            String instancePosition,
            String status,
            long durationMs,
            String createdAt,
            String prompt,
            String reply,
            String errorMessage
    ) {
        public ExecutionAiCallLogSnapshot {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(prompt, "prompt");
        }
    }

    private final DataSource dataSource;
    private final AiCallContractRegistry contractRegistry;
    private final AiModelRoutingConfig routingConfig;

    public AiRuntimeService(DataSource dataSource) {
        this(dataSource, AiCallContractRegistry.withDefaultContracts(), AiModelRoutingConfig.fakeDefault());
    }

    public AiRuntimeService(DataSource dataSource, AiCallContractRegistry contractRegistry) {
        this(dataSource, contractRegistry, AiModelRoutingConfig.fakeDefault());
    }

    public AiRuntimeService(
            DataSource dataSource,
            AiCallContractRegistry contractRegistry,
            AiModelRoutingConfig routingConfig
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.contractRegistry = Objects.requireNonNull(contractRegistry, "contractRegistry");
        this.routingConfig = Objects.requireNonNull(routingConfig, "routingConfig");
    }

    public AiCallContractRegistry contractRegistry() {
        return contractRegistry;
    }

    public AiModelRoutingConfig routingConfig() {
        return routingConfig;
    }

    /**
     * 执行 {@code ai.call}（从剥离顶层 {@code state} 后的请求 {@code body} 对象完成第 1–3 层校验与执行）。
     */
    public AiCallResult callFromJson(ObjectNode body, boolean hasState) {
        Objects.requireNonNull(body, "body");
        checkBodyLayer1(body, CALL_REQUIRED_KEYS, CALL_OPTIONAL_KEYS, hasState);

        // 第 2 层：①–⑤ 单笔调用规格 -> ⑥ fake_ai 统一映射为 FAKE_AI_SCRIPT_INVALID
        ValidatedCall validated = validateCallObjectLayer2(body);
        FakeAiScript script = validateEmbeddedFakeAi(body.get("fake_ai"));

        // 第 3 层：①–② 前置查表 -> ③ 调用期执行与五分支留痕
        PrecheckedTarget target = JdbcTransactions.read(
                dataSource,
                conn -> precheckSingleCallLayer3(conn, validated)
        );
        return executeSingleInvocation(validated, target, new FakeAiScriptEngine(script));
    }

    /**
     * 执行 {@code ai.call_sequence}（从剥离顶层 {@code state} 后的请求 {@code body} 对象完成第 1–3 层校验与逐笔执行）。
     */
    public List<AiCallResult> callSequenceFromJson(ObjectNode body, boolean hasState) {
        Objects.requireNonNull(body, "body");
        checkBodyLayer1(body, SEQ_REQUIRED_KEYS, Set.of(), hasState);

        JsonNode callsRaw = body.get("calls");
        if (!callsRaw.isArray()) {
            throw new AiException(AiErrorCode.FORMAT_STRUCTURE_INVALID, "calls 必须是 JSON 数组");
        }

        // 第 2 层：先按序对全部 calls[0..m-1] 做子对象第 1 层检查与第 2 层 ①–⑤ 检查
        List<ValidatedCall> validatedCalls = new ArrayList<>(callsRaw.size());
        for (int i = 0; i < callsRaw.size(); i++) {
            JsonNode cItem = callsRaw.get(i);
            if (cItem == null || !cItem.isObject()) {
                throw new AiException(AiErrorCode.FORMAT_STRUCTURE_INVALID, "calls[" + i + "] 必须是非空 JSON 对象");
            }
            checkBodyLayer1((ObjectNode) cItem, SEQ_ITEM_REQUIRED_KEYS, CALL_OPTIONAL_KEYS, false);
            validatedCalls.add(validateCallObjectLayer2((ObjectNode) cItem));
        }

        // 第 2 层第 ⑥ 步：统一核对外层 fake_ai
        FakeAiScript script = validateEmbeddedFakeAi(body.get("fake_ai"));

        // 第 3 层前置查表：统一核对全部调用项（任一前置错误时整批零缓存、零日志写入）
        List<PrecheckedTarget> targets = JdbcTransactions.read(dataSource, conn -> {
            List<PrecheckedTarget> list = new ArrayList<>(validatedCalls.size());
            for (ValidatedCall vc : validatedCalls) {
                list.add(precheckSingleCallLayer3(conn, vc));
            }
            return list;
        });

        // 第 3 层调用期：共享同一假 AI 脚本引擎按序逐笔独立事务落库
        FakeAiScriptEngine engine = new FakeAiScriptEngine(script);
        List<AiCallResult> results = new ArrayList<>(validatedCalls.size());
        for (int i = 0; i < validatedCalls.size(); i++) {
            results.add(executeSingleInvocation(validatedCalls.get(i), targets.get(i), engine));
        }
        return List.copyOf(results);
    }

    /**
     * 编程式单笔调用入口（支持绑定假 AI 脚本）。
     */
    public AiCallResult call(AiCallSpec spec, FakeAiScript fakeAiScript) {
        Objects.requireNonNull(fakeAiScript, "fakeAiScript");
        return call(spec, new FakeAiScriptEngine(fakeAiScript));
    }

    /**
     * 编程式单笔调用入口（支持注入任意 {@link AiInvocationBackend} 后端实现）。
     */
    public AiCallResult call(AiCallSpec spec, AiInvocationBackend backend) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(backend, "backend");
        ValidatedCall validated = validateSpecLayer2(spec);
        PrecheckedTarget target = JdbcTransactions.read(
                dataSource,
                conn -> precheckSingleCallLayer3(conn, validated)
        );
        return executeSingleInvocation(validated, target, backend);
    }

    /**
     * 编程式序列调用入口（支持绑定假 AI 脚本）。
     */
    public List<AiCallResult> callSequence(List<AiCallSpec> specs, FakeAiScript fakeAiScript) {
        Objects.requireNonNull(fakeAiScript, "fakeAiScript");
        return callSequence(specs, new FakeAiScriptEngine(fakeAiScript));
    }

    /**
     * 编程式序列调用入口（支持注入任意 {@link AiInvocationBackend} 后端实现）。
     */
    public List<AiCallResult> callSequence(List<AiCallSpec> specs, AiInvocationBackend backend) {
        Objects.requireNonNull(backend, "backend");
        if (specs == null || specs.isEmpty()) {
            throw new AiException(AiErrorCode.FORMAT_STRUCTURE_INVALID, "calls 必须是非空调用列表");
        }
        List<ValidatedCall> validatedCalls = new ArrayList<>(specs.size());
        for (AiCallSpec spec : specs) {
            if (spec == null) {
                throw new AiException(AiErrorCode.FORMAT_STRUCTURE_INVALID, "calls 元素不能为 null");
            }
            validatedCalls.add(validateSpecLayer2(spec));
        }
        List<PrecheckedTarget> targets = JdbcTransactions.read(dataSource, conn -> {
            List<PrecheckedTarget> list = new ArrayList<>(validatedCalls.size());
            for (ValidatedCall vc : validatedCalls) {
                list.add(precheckSingleCallLayer3(conn, vc));
            }
            return list;
        });
        List<AiCallResult> results = new ArrayList<>(validatedCalls.size());
        for (int i = 0; i < validatedCalls.size(); i++) {
            results.add(executeSingleInvocation(validatedCalls.get(i), targets.get(i), backend));
        }
        return List.copyOf(results);
    }

    /**
     * 已通过存在性与启用状态核对的模型实例及其通道协议信息。
     */
    public record ResolvedModelProvider(
            String instanceKey,
            String providerType,
            String modelId
    ) {
        public ResolvedModelProvider {
            Objects.requireNonNull(instanceKey, "instanceKey");
            Objects.requireNonNull(providerType, "providerType");
            Objects.requireNonNull(modelId, "modelId");
        }
    }

    /**
     * 在既有数据库连接上核对目标模型实例是否存在且自身与所属通道均已启用（{@code "fake-default"} 直接通过并返回假 AI 元信息）。
     */
    public static ResolvedModelProvider checkModelEnabledOnConnection(
            Connection conn,
            String modelInstance
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (modelInstance == null || !AiModelRoutingConfig.isValidKeyIdent64(modelInstance)) {
            throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "model_instance 格式不合法: " + modelInstance);
        }
        if (AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE.equals(modelInstance)) {
            return new ResolvedModelProvider(
                    AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE,
                    AiModelRoutingConfig.FAKE_PROVIDER_TYPE,
                    AiModelRoutingConfig.FAKE_MODEL_ID
            );
        }

        try (PreparedStatement ps = conn.prepareStatement(SELECT_MODEL_INSTANCE_SQL)) {
            ps.setString(1, modelInstance);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AiException(AiErrorCode.MODEL_INSTANCE_NOT_FOUND, "未找到模型实例: " + modelInstance);
                }
                String providerType = rs.getString("provider_type");
                boolean providerEnabled = rs.getInt("provider_enabled") != 0;
                String modelId = rs.getString("model_id");
                boolean instanceEnabled = rs.getInt("instance_enabled") != 0;
                if (!instanceEnabled || !providerEnabled) {
                    throw new AiException(
                            AiErrorCode.MODEL_INSTANCE_DISABLED,
                            "模型实例或关联通道已停用: " + modelInstance
                    );
                }
                return new ResolvedModelProvider(modelInstance, providerType, modelId);
            }
        }
    }

    /**
     * 在外层已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上执行单笔 AI 调用：
     * <ul>
     *   <li>全程复用外层 {@code conn}（不另开新连接，避免 {@code fk_ai_call_log_execution} 外键自死锁，并支持外层后续异常整单回滚）；</li>
     *   <li>{@code cache_hit == false} 时在写入 {@code ai_cache} 之前依次执行双参输出契约校验与 {@code postValidator}，
     *       任一失败均不写 {@code ai_cache}、在同一 {@code conn} 上写 {@code cache_hit = 0, FAILED, reply = rawReply, error_message = 'AI_OUTPUT_INVALID'} 日志并抛 {@link AiErrorCode#AI_OUTPUT_INVALID}，
     *       全部通过后以 JDBC {@link Savepoint} 唯一键安全写入 {@code ai_cache} 并追加 {@code SUCCESS} 日志；</li>
     *   <li>{@code cache_hit == true} 时先调用 {@link AiCallContract#rebindCachedOutput} 得到重绑输出 {@code reboundOutput}
     *       与紧凑规范 JSON {@code reboundReplyJson}，在当前范围对 {@code reboundOutput} 执行 {@code postValidator} 复核；
     *       复核失败不改动既有 {@code ai_cache}、写 {@code cache_hit = 1, FAILED, reply = reboundReplyJson, error_message = 'AI_OUTPUT_INVALID'}
     *       日志并抛 {@link AiErrorCode#AI_OUTPUT_INVALID}，复核通过写 {@code cache_hit = 1, SUCCESS, reply = reboundReplyJson}
     *       日志并返回 {@code reboundOutput}。</li>
     * </ul>
     */
    public AiCallResult callOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionStage,
            AiCallSpec spec,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            AiOutputPostValidator postValidator
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(executionStage, "executionStage");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(backend, "backend");

        ValidatedCall call = validateSpecLayer2(spec);
        if (call.executionId() == null) {
            throw new AiException(AiErrorCode.EXECUTION_ID_INVALID, "连接级调用必须提供合法 execution_id");
        }
        if (call.parsedInstancePosition() != null
                && !call.parsedInstancePosition().stage().equals(executionStage)) {
            throw new AiException(
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    "instance_position 环节 (" + call.parsedInstancePosition().stage()
                            + ") 与执行环节 (" + executionStage + ") 不一致"
            );
        }

        ResolvedModelProvider effectiveProvider =
                (provider != null && provider.instanceKey().equals(call.modelInstance()))
                        ? provider
                        : checkModelEnabledOnConnection(conn, call.modelInstance());

        AiCallContract contract = call.contract();
        AiCallKind kind = contract.kind();
        String callKindLabel = kind.label();
        String mi = call.modelInstance();
        String pv = call.promptVersion();

        String realCompactJson = CanonicalJsonPrinter.printCompactJsonNode(call.realCanonInput());
        JsonNode strippedInput = contract.stripInstanceIdsForFingerprint(call.realCanonInput());
        String fp = AiCacheFingerprints.computeFingerprint(kind, pv, mi, strippedInput);
        String promptText = PromptTemplateLoader.formatDeterministicTracePrompt(kind, pv, realCompactJson);

        // 路径 B：命中 ai_cache，不调用后端；先按当次真实输入重绑定缓存输出，再在当前实例素材范围执行 postValidator 复核
        String cachedResponseJson = findCachedResponseJson(conn, fp);
        if (cachedResponseJson != null) {
            JsonNode cachedOutput = StrictJsonParser.parse(cachedResponseJson, AiErrorCode.AI_OUTPUT_INVALID);
            JsonNode reboundOutput = contract.rebindCachedOutput(cachedOutput, call.realCanonInput());
            String reboundReplyJson = CanonicalJsonPrinter.printCompactJsonNode(reboundOutput);
            if (postValidator != null) {
                try {
                    postValidator.validate(reboundOutput);
                } catch (AiException ex) {
                    insertCallLogRow(
                            conn,
                            mi,
                            effectiveProvider.providerType(),
                            effectiveProvider.modelId(),
                            callKindLabel,
                            pv,
                            fp,
                            true,
                            lockedExecutionRowId,
                            call.instancePosition(),
                            "FAILED",
                            0L,
                            promptText,
                            reboundReplyJson,
                            AiErrorCode.AI_OUTPUT_INVALID.name()
                    );
                    throw ex.code() == AiErrorCode.AI_OUTPUT_INVALID
                            ? ex
                            : new AiException(AiErrorCode.AI_OUTPUT_INVALID, ex.getMessage(), ex);
                }
            }
            insertCallLogRow(
                    conn,
                    mi,
                    effectiveProvider.providerType(),
                    effectiveProvider.modelId(),
                    callKindLabel,
                    pv,
                    fp,
                    true,
                    lockedExecutionRowId,
                    call.instancePosition(),
                    "SUCCESS",
                    0L,
                    promptText,
                    reboundReplyJson,
                    null
            );
            return new AiCallResult(callKindLabel, mi, pv, fp, true, reboundOutput);
        }

        // 路径 A：未命中缓存，调用后端并计量真实毫秒耗时
        AiInvocationContext ctx = new AiInvocationContext(
                kind,
                mi,
                effectiveProvider.providerType(),
                effectiveProvider.modelId(),
                pv,
                call.executionId(),
                call.instancePosition(),
                call.realCanonInput(),
                realCompactJson,
                fp,
                promptText
        );
        long invokeStartNs = System.nanoTime();
        BackendReply reply = Objects.requireNonNull(backend.invoke(ctx), "backend.invoke 返回了 null");
        long durationMs = Math.max(0L, (System.nanoTime() - invokeStartNs) / 1_000_000L);

        if (reply instanceof BackendReply.NoMatch) {
            insertCallLogRow(
                    conn,
                    mi,
                    effectiveProvider.providerType(),
                    effectiveProvider.modelId(),
                    callKindLabel,
                    pv,
                    fp,
                    false,
                    lockedExecutionRowId,
                    call.instancePosition(),
                    "FAILED",
                    durationMs,
                    promptText,
                    null,
                    AiErrorCode.FAKE_AI_NO_MATCH.name()
            );
            throw new AiException(AiErrorCode.FAKE_AI_NO_MATCH, "假 AI 脚本无匹配步骤: " + callKindLabel);
        }

        if (reply instanceof BackendReply.InvocationFailure failure) {
            insertCallLogRow(
                    conn,
                    mi,
                    effectiveProvider.providerType(),
                    effectiveProvider.modelId(),
                    callKindLabel,
                    pv,
                    fp,
                    false,
                    lockedExecutionRowId,
                    call.instancePosition(),
                    "FAILED",
                    durationMs,
                    promptText,
                    null,
                    failure.errorMessage()
            );
            throw new AiException(AiErrorCode.AI_INVOCATION_FAILED, failure.errorMessage());
        }

        String rawReplyText = ((BackendReply.ReplyText) reply).rawText();
        final JsonNode canonOutput;
        try {
            canonOutput = contract.validateAndCanonicalizeOutput(rawReplyText, call.realCanonInput());
            if (postValidator != null) {
                postValidator.validate(canonOutput);
            }
        } catch (AiException ex) {
            insertCallLogRow(
                    conn,
                    mi,
                    effectiveProvider.providerType(),
                    effectiveProvider.modelId(),
                    callKindLabel,
                    pv,
                    fp,
                    false,
                    lockedExecutionRowId,
                    call.instancePosition(),
                    "FAILED",
                    durationMs,
                    promptText,
                    rawReplyText,
                    AiErrorCode.AI_OUTPUT_INVALID.name()
            );
            throw ex.code() == AiErrorCode.AI_OUTPUT_INVALID
                    ? ex
                    : new AiException(AiErrorCode.AI_OUTPUT_INVALID, ex.getMessage(), ex);
        }

        String strippedInputJson = CanonicalJsonPrinter.printCompactJsonNode(strippedInput);
        String respJson = CanonicalJsonPrinter.printCompactJsonNode(canonOutput);

        Savepoint savepoint = conn.setSavepoint("sp_ai_cache_insert");
        try {
            insertCacheRow(conn, fp, callKindLabel, pv, mi, strippedInputJson, respJson);
        } catch (SQLException sqlEx) {
            if (Optional.of("uk_ai_cache_fingerprint")
                    .equals(DbConstraintClassifier.extractConstraintName(sqlEx))) {
                conn.rollback(savepoint);
            } else {
                throw sqlEx;
            }
        }
        insertCallLogRow(
                conn,
                mi,
                effectiveProvider.providerType(),
                effectiveProvider.modelId(),
                callKindLabel,
                pv,
                fp,
                false,
                lockedExecutionRowId,
                call.instancePosition(),
                "SUCCESS",
                durationMs,
                promptText,
                respJson,
                null
        );

        return new AiCallResult(callKindLabel, mi, pv, fp, false, canonOutput);
    }

    public static void checkBodyLayer1(
            ObjectNode body,
            List<String> required,
            Set<String> optional,
            boolean hasState
    ) {
        if (!hasState && body.isEmpty()) {
            throw new AiException(AiErrorCode.FORMAT_STRUCTURE_INVALID, "请求对象不能为空");
        }
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw new AiException(
                        AiErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null、空对象或空数组: " + key
                );
            }
        }
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!required.contains(key) && !optional.contains(key)) {
                throw new AiException(AiErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : required) {
            if (!body.has(req)) {
                throw new AiException(AiErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
            }
        }
    }

    private ValidatedCall validateCallObjectLayer2(ObjectNode obj) {
        // ① call_kind
        JsonNode ckNode = obj.get("call_kind");
        if (ckNode == null || !ckNode.isTextual()) {
            throw new AiException(AiErrorCode.AI_CALL_KIND_UNSUPPORTED, "call_kind 必须是已注册调用种类字符串");
        }
        AiCallContract contract = contractRegistry.requireSupported(ckNode.textValue());

        // ② model_instance & prompt_version
        String explicitMi = null;
        if (obj.has("model_instance")) {
            JsonNode miNode = obj.get("model_instance");
            if (!miNode.isTextual() || !AiModelRoutingConfig.isValidKeyIdent64(miNode.textValue())) {
                throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "model_instance 格式不合法");
            }
            explicitMi = miNode.textValue();
        }
        String effectiveMi = routingConfig.resolveModelInstance(contract.kind(), explicitMi);

        String effectivePv = contract.defaultPromptVersion();
        if (obj.has("prompt_version")) {
            JsonNode pvNode = obj.get("prompt_version");
            if (!pvNode.isTextual() || !PromptTemplateLoader.isValidPromptVersion(pvNode.textValue())) {
                throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "prompt_version 格式不合法");
            }
            effectivePv = pvNode.textValue();
        }

        // ③ execution_id
        String eid = null;
        if (obj.has("execution_id")) {
            JsonNode eidNode = obj.get("execution_id");
            if (!eidNode.isTextual() || !LexChars.isInstanceId(eidNode.textValue())) {
                throw new AiException(AiErrorCode.EXECUTION_ID_INVALID, "execution_id 词法不合法");
            }
            eid = eidNode.textValue();
        }

        // ④ instance_position
        String ipos = null;
        InstancePosition parsedIpos = null;
        if (obj.has("instance_position")) {
            JsonNode iposNode = obj.get("instance_position");
            if (!iposNode.isTextual()) {
                throw new AiException(AiErrorCode.INSTANCE_POSITION_INVALID, "instance_position 必须是字符串");
            }
            try {
                parsedIpos = InstancePosition.parse(iposNode.textValue());
            } catch (LexException | IllegalArgumentException ex) {
                throw new AiException(
                        AiErrorCode.INSTANCE_POSITION_INVALID,
                        "instance_position 词法不合法: " + iposNode.textValue(),
                        ex
                );
            }
            ipos = iposNode.textValue();
            if (eid == null || ipos.length() > MAX_INSTANCE_POSITION_LENGTH) {
                throw new AiException(
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "传入 instance_position 时必须同时提供 execution_id 且长度不超过 " + MAX_INSTANCE_POSITION_LENGTH
                );
            }
        }

        // ⑤ input
        JsonNode realCanonInput = contract.validateAndCanonicalizeInput(obj.get("input"));

        return new ValidatedCall(
                contract,
                effectiveMi,
                effectivePv,
                eid,
                ipos,
                parsedIpos,
                realCanonInput
        );
    }

    private ValidatedCall validateSpecLayer2(AiCallSpec spec) {
        AiCallContract contract = contractRegistry.requireSupported(spec.callKind());

        String explicitMi = null;
        if (spec.modelInstance() != null) {
            if (!AiModelRoutingConfig.isValidKeyIdent64(spec.modelInstance())) {
                throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "model_instance 格式不合法");
            }
            explicitMi = spec.modelInstance();
        }
        String effectiveMi = routingConfig.resolveModelInstance(contract.kind(), explicitMi);

        String effectivePv = contract.defaultPromptVersion();
        if (spec.promptVersion() != null) {
            if (!PromptTemplateLoader.isValidPromptVersion(spec.promptVersion())) {
                throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "prompt_version 格式不合法");
            }
            effectivePv = spec.promptVersion();
        }

        String eid = spec.executionId();
        if (eid != null && !LexChars.isInstanceId(eid)) {
            throw new AiException(AiErrorCode.EXECUTION_ID_INVALID, "execution_id 词法不合法: " + eid);
        }

        String ipos = spec.instancePosition();
        InstancePosition parsedIpos = null;
        if (ipos != null) {
            try {
                parsedIpos = InstancePosition.parse(ipos);
            } catch (LexException | IllegalArgumentException ex) {
                throw new AiException(AiErrorCode.INSTANCE_POSITION_INVALID, "instance_position 词法不合法: " + ipos, ex);
            }
            if (eid == null || ipos.length() > MAX_INSTANCE_POSITION_LENGTH) {
                throw new AiException(
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "传入 instance_position 时必须同时提供 execution_id 且长度不超过 " + MAX_INSTANCE_POSITION_LENGTH
                );
            }
        }

        JsonNode realCanonInput = contract.validateAndCanonicalizeInput(spec.input());
        return new ValidatedCall(
                contract,
                effectiveMi,
                effectivePv,
                eid,
                ipos,
                parsedIpos,
                realCanonInput
        );
    }

    private static FakeAiScript validateEmbeddedFakeAi(JsonNode fakeAiNode) {
        try {
            return FakeAiScriptValidator.validate(fakeAiNode);
        } catch (AiException ex) {
            throw new AiException(AiErrorCode.FAKE_AI_SCRIPT_INVALID, "内嵌 fake_ai 脚本不合法: " + ex.getMessage(), ex);
        }
    }

    private static PrecheckedTarget precheckSingleCallLayer3(Connection conn, ValidatedCall call)
            throws SQLException {
        Long executionRowId = null;
        if (call.executionId() != null) {
            if (call.executionId().length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                throw new AiException(AiErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + call.executionId());
            }
            String execStage;
            try (PreparedStatement ps = conn.prepareStatement(SELECT_EXECUTION_SQL)) {
                ps.setString(1, call.executionId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new AiException(AiErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + call.executionId());
                    }
                    executionRowId = rs.getLong(1);
                    execStage = rs.getString(2);
                }
            }
            if (call.parsedInstancePosition() != null
                    && !call.parsedInstancePosition().stage().equals(execStage)) {
                throw new AiException(
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "instance_position 环节 (" + call.parsedInstancePosition().stage()
                                + ") 与执行环节 (" + execStage + ") 不一致"
                );
            }
        }

        ResolvedModelProvider resolved = checkModelEnabledOnConnection(conn, call.modelInstance());
        return new PrecheckedTarget(executionRowId, resolved.providerType(), resolved.modelId());
    }

    private AiCallResult executeSingleInvocation(
            ValidatedCall call,
            PrecheckedTarget target,
            AiInvocationBackend backend
    ) {
        AiCallContract contract = call.contract();
        AiCallKind kind = contract.kind();
        String callKindLabel = kind.label();
        String mi = call.modelInstance();
        String pv = call.promptVersion();

        String realCompactJson = CanonicalJsonPrinter.printCompactJsonNode(call.realCanonInput());
        JsonNode strippedInput = contract.stripInstanceIdsForFingerprint(call.realCanonInput());
        String fp = AiCacheFingerprints.computeFingerprint(kind, pv, mi, strippedInput);
        String promptText = PromptTemplateLoader.formatDeterministicTracePrompt(kind, pv, realCompactJson);

        // 先查 ai_cache
        String cachedResponseJson = JdbcTransactions.read(dataSource, conn -> findCachedResponseJson(conn, fp));
        if (cachedResponseJson != null) {
            // 分支 ②：命中 ai_cache，不调用后端，按当次真实输入重绑定缓存输出后独立写事务追加 1 条 cache_hit = 1, SUCCESS 日志
            JsonNode cachedOutput = StrictJsonParser.parse(cachedResponseJson, AiErrorCode.AI_OUTPUT_INVALID);
            JsonNode reboundOutput = contract.rebindCachedOutput(cachedOutput, call.realCanonInput());
            String reboundReplyJson = CanonicalJsonPrinter.printCompactJsonNode(reboundOutput);
            writeStandaloneLedger(false, conn -> {
                insertCallLogRow(
                        conn,
                        mi,
                        target.providerType(),
                        target.modelId(),
                        callKindLabel,
                        pv,
                        fp,
                        true,
                        target.executionRowId(),
                        call.instancePosition(),
                        "SUCCESS",
                        0L,
                        promptText,
                        reboundReplyJson,
                        null
                );
                return null;
            });
            return new AiCallResult(callKindLabel, mi, pv, fp, true, reboundOutput);
        }

        // 未命中缓存：调用后端并计量真实毫秒耗时
        AiInvocationContext ctx = new AiInvocationContext(
                kind,
                mi,
                target.providerType(),
                target.modelId(),
                pv,
                call.executionId(),
                call.instancePosition(),
                call.realCanonInput(),
                realCompactJson,
                fp,
                promptText
        );
        long invokeStartNs = System.nanoTime();
        BackendReply reply = Objects.requireNonNull(backend.invoke(ctx), "backend.invoke 返回了 null");
        long durationMs = Math.max(0L, (System.nanoTime() - invokeStartNs) / 1_000_000L);

        if (reply instanceof BackendReply.NoMatch) {
            // 分支 ④：假 AI 脚本无匹配 -> 独立写事务记 FAILED 日志
            writeStandaloneLedger(false, conn -> {
                insertCallLogRow(
                        conn,
                        mi,
                        target.providerType(),
                        target.modelId(),
                        callKindLabel,
                        pv,
                        fp,
                        false,
                        target.executionRowId(),
                        call.instancePosition(),
                        "FAILED",
                        durationMs,
                        promptText,
                        null,
                        AiErrorCode.FAKE_AI_NO_MATCH.name()
                );
                return null;
            });
            throw new AiException(AiErrorCode.FAKE_AI_NO_MATCH, "假 AI 脚本无匹配步骤: " + callKindLabel);
        }

        if (reply instanceof BackendReply.InvocationFailure failure) {
            // 分支 ⑤：后端/脚本抛错 -> 独立写事务记 FAILED 日志（error_message 存异常消息）
            writeStandaloneLedger(false, conn -> {
                insertCallLogRow(
                        conn,
                        mi,
                        target.providerType(),
                        target.modelId(),
                        callKindLabel,
                        pv,
                        fp,
                        false,
                        target.executionRowId(),
                        call.instancePosition(),
                        "FAILED",
                        durationMs,
                        promptText,
                        null,
                        failure.errorMessage()
                );
                return null;
            });
            throw new AiException(AiErrorCode.AI_INVOCATION_FAILED, failure.errorMessage());
        }

        String rawReplyText = ((BackendReply.ReplyText) reply).rawText();
        final JsonNode canonOutput;
        try {
            canonOutput = contract.validateAndCanonicalizeOutput(rawReplyText, call.realCanonInput());
        } catch (AiException ex) {
            // 分支 ③：输出格式不合格 -> 不写 ai_cache，独立写事务记 FAILED 日志（reply 存原始回复）
            writeStandaloneLedger(false, conn -> {
                insertCallLogRow(
                        conn,
                        mi,
                        target.providerType(),
                        target.modelId(),
                        callKindLabel,
                        pv,
                        fp,
                        false,
                        target.executionRowId(),
                        call.instancePosition(),
                        "FAILED",
                        durationMs,
                        promptText,
                        rawReplyText,
                        AiErrorCode.AI_OUTPUT_INVALID.name()
                );
                return null;
            });
            throw ex.code() == AiErrorCode.AI_OUTPUT_INVALID
                    ? ex
                    : new AiException(AiErrorCode.AI_OUTPUT_INVALID, ex.getMessage(), ex);
        }

        // 分支 ①：输出格式合格 -> 单笔独立写事务内设 Savepoint 写 ai_cache（并发唯一键冲突安全回退）+ 写 SUCCESS 日志
        String strippedInputJson = CanonicalJsonPrinter.printCompactJsonNode(strippedInput);
        String respJson = CanonicalJsonPrinter.printCompactJsonNode(canonOutput);

        writeStandaloneLedger(true, conn -> {
            Savepoint savepoint = conn.setSavepoint("sp_ai_cache_insert");
            try {
                insertCacheRow(conn, fp, callKindLabel, pv, mi, strippedInputJson, respJson);
            } catch (SQLException sqlEx) {
                if (Optional.of("uk_ai_cache_fingerprint")
                        .equals(DbConstraintClassifier.extractConstraintName(sqlEx))) {
                    conn.rollback(savepoint);
                } else {
                    throw sqlEx;
                }
            }
            insertCallLogRow(
                    conn,
                    mi,
                    target.providerType(),
                    target.modelId(),
                    callKindLabel,
                    pv,
                    fp,
                    false,
                    target.executionRowId(),
                    call.instancePosition(),
                    "SUCCESS",
                    durationMs,
                    promptText,
                    respJson,
                    null
            );
            return null;
        });

        return new AiCallResult(callKindLabel, mi, pv, fp, false, canonOutput);
    }

    private void writeStandaloneLedger(
            boolean touchesAiCache,
            JdbcTransactions.SqlFunction<Void> action
    ) {
        int attempt = 0;
        while (true) {
            if (touchesAiCache) {
                STANDALONE_CACHE_WRITE_LOCK.lock();
            }
            try {
                JdbcTransactions.write(dataSource, action);
                return;
            } catch (DbAccessException ex) {
                if (attempt >= MAX_STANDALONE_DEADLOCK_RETRIES || !isSerializationDeadlock(ex)) {
                    throw ex;
                }
                attempt++;
            } finally {
                if (touchesAiCache) {
                    STANDALONE_CACHE_WRITE_LOCK.unlock();
                }
            }
        }
    }

    /**
     * 仅按严格白名单识别数据库事务序列化/死锁回滚异常（MySQL InnoDB {@code SQLState=40001, errorCode=1213}、
     * H2 {@code SQLState=40001, errorCode=40001}）；其他任何异常（唯一键、外键、检查约束、锁等待超时、连接错误等）一律返回 {@code false}。
     */
    static boolean isSerializationDeadlock(Throwable throwable) {
        Throwable cur = throwable;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                SQLException next = sqlEx;
                while (next != null) {
                     String sqlState = next.getSQLState();
                     int errorCode = next.getErrorCode();
                     if ("40001".equals(sqlState) && (errorCode == 1213 || errorCode == 40001)) {
                         return true;
                     }
                     next = next.getNextException();
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * 在同一数据库连接上按 {@code id ASC} 查询指定执行关联的全部 {@code ai_call_log} 记录快照
     * （{@code created_at} 以 {@link LocalDateTime} 原样截断到秒格式化为 {@code "yyyy-MM-dd'T'HH:mm:ss"}）。
     */
    public static List<ExecutionAiCallLogSnapshot> queryCallLogsOfExecutionOrdered(
            Connection conn,
            long execRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<ExecutionAiCallLogSnapshot> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXECUTION_CALL_LOGS_ORDERED_SQL)) {
            ps.setLong(1, execRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    String callKind = rs.getString("call_kind");
                    String promptVersion = rs.getString("prompt_version");
                    String instanceKey = rs.getString("instance_key");
                    String providerType = rs.getString("provider_type");
                    String modelId = rs.getString("model_id");
                    boolean cacheHit = rs.getInt("cache_hit") != 0;
                    String fingerprint = rs.getString("fingerprint");
                    String instancePosition = rs.getString("instance_position");
                    String status = rs.getString("status");
                    long durationMs = rs.getLong("duration_ms");
                    LocalDateTime rawCreatedAt = rs.getObject("created_at", LocalDateTime.class);
                    if (rawCreatedAt == null) {
                        throw new IllegalStateException("ai_call_log.created_at 不能为空: id=" + id);
                    }
                    String createdAt = rawCreatedAt.truncatedTo(ChronoUnit.SECONDS).format(STORED_DATETIME_FMT);
                    String prompt = rs.getString("prompt");
                    String reply = rs.getString("reply");
                    String errorMessage = rs.getString("error_message");
                    list.add(new ExecutionAiCallLogSnapshot(
                            id,
                            callKind,
                            promptVersion,
                            instanceKey,
                            providerType,
                            modelId,
                            cacheHit,
                            fingerprint,
                            instancePosition,
                            status,
                            durationMs,
                            createdAt,
                            prompt,
                            reply,
                            errorMessage
                    ));
                }
            }
        }
        return List.copyOf(list);
    }

    private static String findCachedResponseJson(Connection conn, String fingerprint) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_CACHE_BY_FP_SQL)) {
            ps.setString(1, fingerprint);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static void insertCacheRow(
            Connection conn,
            String fingerprint,
            String callKind,
            String promptVersion,
            String modelInstance,
            String canonicalInputJson,
            String responseJson
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_CACHE_SQL)) {
            ps.setString(1, fingerprint);
            ps.setString(2, callKind);
            ps.setString(3, promptVersion);
            ps.setString(4, modelInstance);
            ps.setString(5, canonicalInputJson);
            ps.setString(6, responseJson);
            ps.executeUpdate();
        }
    }

    private static void insertCallLogRow(
            Connection conn,
            String instanceKey,
            String providerType,
            String modelId,
            String callKind,
            String promptVersion,
            String fingerprint,
            boolean cacheHit,
            Long executionRowId,
            String instancePosition,
            String status,
            long durationMs,
            String prompt,
            String reply,
            String errorMessage
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_CALL_LOG_SQL)) {
            ps.setString(1, instanceKey);
            ps.setString(2, providerType);
            ps.setString(3, modelId);
            ps.setString(4, prompt);
            if (reply != null) {
                ps.setString(5, reply);
            } else {
                ps.setNull(5, Types.LONGVARCHAR);
            }
            ps.setString(6, status);
            if (errorMessage != null) {
                ps.setString(7, errorMessage);
            } else {
                ps.setNull(7, Types.LONGVARCHAR);
            }
            ps.setLong(8, Math.max(0L, durationMs));
            ps.setString(9, callKind);
            ps.setString(10, promptVersion);
            ps.setString(11, fingerprint);
            ps.setInt(12, cacheHit ? 1 : 0);
            if (executionRowId != null) {
                ps.setLong(13, executionRowId);
            } else {
                ps.setNull(13, Types.BIGINT);
            }
            if (instancePosition != null) {
                ps.setString(14, instancePosition);
            } else {
                ps.setNull(14, Types.VARCHAR);
            }
            ps.executeUpdate();
        }
    }

    private record ValidatedCall(
            AiCallContract contract,
            String modelInstance,
            String promptVersion,
            String executionId,
            String instancePosition,
            InstancePosition parsedInstancePosition,
            JsonNode realCanonInput
    ) {
    }

    private record PrecheckedTarget(
            Long executionRowId,
            String providerType,
            String modelId
    ) {
    }
}
