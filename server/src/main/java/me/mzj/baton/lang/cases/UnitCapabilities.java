package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityHandler;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxDatabaseProvider;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.run.state.GuideStateExpectation;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.GuideStateSeeder;
import me.mzj.baton.lang.run.state.ReconStateExpectation;
import me.mzj.baton.lang.run.state.ReconStateExporter;
import me.mzj.baton.lang.run.state.ReconStateSeeder;
import me.mzj.baton.lang.run.state.RunStateExporter;
import me.mzj.baton.lang.run.state.RunStateSeeder;
import me.mzj.baton.lang.unit.CompositeFieldResult;
import me.mzj.baton.lang.unit.GuideQuestionResult;
import me.mzj.baton.lang.unit.ImpactScopeResult;
import me.mzj.baton.lang.unit.ListFieldResult;
import me.mzj.baton.lang.unit.LookupResult;
import me.mzj.baton.lang.unit.ReconstructResult;
import me.mzj.baton.lang.unit.RefFieldResult;
import me.mzj.baton.lang.unit.RegenerateResult;
import me.mzj.baton.lang.unit.RenderResult;
import me.mzj.baton.lang.unit.TypeCheckResult;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitException;
import me.mzj.baton.lang.unit.UnitRuntimeService;
import me.mzj.baton.lang.unit.ValueFieldResult;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 验证台第 7 层（{@code 7 运行单元}，{@link CapabilityLayer#RUNTIME_UNIT}）能力 JSON 适配（步骤 5.2–5.8）：
 * <ul>
 *   <li>{@code unit.value_field}（关联用例组 {@code TC-RUN-VAL}）；</li>
 *   <li>{@code unit.composite_field}（关联用例组 {@code TC-RUN-COMP}）；</li>
 *   <li>{@code unit.list_field} 与 {@code unit.ref_field}（关联用例组 {@code TC-RUN-LIST}）；</li>
 *   <li>{@code unit.type_check}（关联用例组 {@code TC-RUN-CHK}）；</li>
 *   <li>{@code unit.regenerate}（关联用例组 {@code TC-RUN-REGEN}）；</li>
 *   <li>{@code unit.render}（关联用例组 {@code TC-RENDER}，第 A 级纯只读运行态）；</li>
 *   <li>{@code unit.reconstruct}（关联用例组 {@code TC-RUN-RECON}，第 C 级运行态）。</li>
 * </ul>
 */
public final class UnitCapabilities {

    public static final String VALUE_FIELD = UnitErrorCode.CAP_VALUE_FIELD;
    public static final String COMPOSITE_FIELD = UnitErrorCode.CAP_COMPOSITE_FIELD;
    public static final String LIST_FIELD = UnitErrorCode.CAP_LIST_FIELD;
    public static final String REF_FIELD = UnitErrorCode.CAP_REF_FIELD;
    public static final String TYPE_CHECK = UnitErrorCode.CAP_TYPE_CHECK;
    public static final String REGENERATE = UnitErrorCode.CAP_REGENERATE;
    public static final String RENDER = UnitErrorCode.CAP_RENDER;
    public static final String RECONSTRUCT = UnitErrorCode.CAP_RECONSTRUCT;
    public static final String LOOKUP = UnitErrorCode.CAP_LOOKUP;
    public static final String GUIDE_QUESTION = UnitErrorCode.CAP_GUIDE_QUESTION;
    public static final String IMPACT_SCOPE = UnitErrorCode.CAP_IMPACT_SCOPE;

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = UnitStateExpectation.STATE_ATTACHMENT;

    public static final String RUN_VAL_GROUP = "TC-RUN-VAL";
    public static final String RUN_COMP_GROUP = "TC-RUN-COMP";
    public static final String RUN_LIST_GROUP = "TC-RUN-LIST";
    public static final String RUN_CHK_GROUP = "TC-RUN-CHK";
    public static final String RUN_REGEN_GROUP = "TC-RUN-REGEN";
    public static final String RENDER_GROUP = "TC-RENDER";
    public static final String RUN_RECON_GROUP = "TC-RUN-RECON";
    public static final String RUN_LOOKUP_GROUP = "TC-RUN-LOOKUP";
    public static final String RUN_GUIDE_GROUP = "TC-RUN-GUIDE";
    public static final String RUN_IMPACT_GROUP = "TC-RUN-IMPACT";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private UnitCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");

        CapabilityHandler valueFieldHandler = (input, ctx) -> runStateful(VALUE_FIELD, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                VALUE_FIELD,
                "单值（必填/可选）内置值字段抽取、选择、校验与自动重试运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"instance\": …, \"deferred_checks\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / IDENTIFIER_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / FIELD_KIND_MISMATCH / FIELD_NOT_PENDING / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_VAL_GROUP),
                valueFieldHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(VALUE_FIELD)
        ));

        CapabilityHandler compositeFieldHandler = (input, ctx) -> runStateful(COMPOSITE_FIELD, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                COMPOSITE_FIELD,
                "单值（必填/可选）静态复合字段定位出处、传参与下层递归推进运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"instance\": …, \"child_instance\"?: …, \"child_args\"?: […], \"deferred_checks\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / IDENTIFIER_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / FIELD_KIND_MISMATCH / FIELD_NOT_PENDING / DEPENDENCY_NOT_READY / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_COMP_GROUP, RUN_IMPACT_GROUP),
                compositeFieldHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(COMPOSITE_FIELD)
        ));

        CapabilityHandler listFieldHandler = (input, ctx) -> runStateful(LIST_FIELD, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                LIST_FIELD,
                "列表字段（值列表、引用列表、静态复合列表）列项、列全核验、重新列项与一次性落地运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"instance\": …, \"child_instances\"?: […], \"deferred_checks\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / IDENTIFIER_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / FIELD_KIND_MISMATCH / FIELD_NOT_PENDING / DEPENDENCY_NOT_READY / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_LIST_GROUP, RUN_IMPACT_GROUP),
                listFieldHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(LIST_FIELD)
        ));

        CapabilityHandler refFieldHandler = (input, ctx) -> runStateful(REF_FIELD, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                REF_FIELD,
                "单值（必填/可选）引用字段候选序号选择、校验暂缓与自动重新选择运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"instance\": …, \"deferred_checks\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / IDENTIFIER_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / FIELD_KIND_MISMATCH / FIELD_NOT_PENDING / DEPENDENCY_NOT_READY / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_LIST_GROUP),
                refFieldHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(REF_FIELD)
        ));

        CapabilityHandler typeCheckHandler = (input, ctx) -> runStateful(TYPE_CHECK, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                TYPE_CHECK,
                "复合实例类型校验判定时机、无消费者单值字段局部重抽复核与问题交出运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"instance\": …, \"check_results\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / CHECK_NOT_DECLARED / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_CHK_GROUP),
                typeCheckHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(TYPE_CHECK)
        ));

        CapabilityHandler regenerateHandler = (input, ctx) -> runStateful(REGENERATE, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                REGENERATE,
                "重新生成与依赖传播",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"regenerated\": …, \"new_target_instance_id\"?: …, \"voided_ids\": […], \"regenerated_fields\": […], \"cache_hit_count\": …, \"instances\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / PROBLEM_ID_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_ALREADY_VOIDED / PROBLEM_NOT_FOUND / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_REGEN_GROUP),
                regenerateHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(REGENERATE)
        ));

        CapabilityHandler renderHandler = (input, ctx) -> runRenderStateful(input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                RENDER,
                "复合实例与定义数据按值自然语言只读渲染运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"instance_id\": …, \"position\": …, \"type\": …, \"rendered\": …}，或 FORMAT_STRUCTURE_INVALID / FORMAT_KEY_UNKNOWN / FORMAT_KEY_MISSING / INSTANCE_ID_INVALID / INSTANCE_NOT_FOUND）",
                List.of(RENDER_GROUP),
                renderHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(RENDER)
        ));

        CapabilityHandler reconstructHandler = (input, ctx) -> runReconstructStateful(input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                RECONSTRUCT,
                "复合实例还原检查、遗漏重新生成与未归属逐层汇总运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、9（{\"instance\": …, \"status\": …, \"rendered_sentence\"?: …, \"covered\"?: […], \"omitted\"?: […], \"unassigned\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_RECON_GROUP),
                reconstructHandler,
                null,
                null,
                null,
                ReconStateExpectation.forCapability(RECONSTRUCT)
        ));

        CapabilityHandler lookupHandler = (input, ctx) -> runStateful(LOOKUP, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                LOOKUP,
                "单值必填内置值字段与单值必填引用字段三步查找链（本实例查找、逐层祖先回查与单次推断）运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、10（{\"instance\": …, \"resolution\": …, \"deferred_checks\": […], \"problems\": […]}，或 FORMAT_* / INSTANCE_ID_INVALID / IDENTIFIER_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / FIELD_NOT_DECLARED / FIELD_KIND_MISMATCH / FIELD_NOT_PENDING / DEPENDENCY_NOT_READY / INSTANCE_MATERIAL_EMPTY / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_LOOKUP_GROUP),
                lookupHandler,
                null,
                null,
                null,
                UnitStateExpectation.forCapability(LOOKUP)
        ));

        CapabilityHandler guideQuestionHandler = (input, ctx) -> runGuideStateful(GUIDE_QUESTION, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                GUIDE_QUESTION,
                "按活跃树字段交错先序选取待引导项并生成引导问题运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、10（{\"execution_id\": …, \"problem_id\": …, \"asking_instance_id\": …, \"asking_position\": …, \"asking_field\": …, \"fill_mode\": …, \"asked_questions\": […], \"question\": …, \"options\"?: […]}，或 FORMAT_* / EXECUTION_ID_INVALID / PARAM_BINDING_INVALID / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / EXECUTION_STATE_INVALID / ROOT_INSTANCE_NOT_FOUND / NO_GUIDANCE_PENDING / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_GUIDE_GROUP),
                guideQuestionHandler,
                null,
                null,
                null,
                GuideStateExpectation.forCapability(GUIDE_QUESTION)
        ));

        CapabilityHandler impactScopeHandler = (input, ctx) -> runGuideStateful(IMPACT_SCOPE, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                IMPACT_SCOPE,
                "人工补充回答影响范围判定与注解落表运行单元",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、10（{\"annotation\": …, \"propagate\": …, \"regen_start_instance_id\": …, \"regen_start_position\": …}，或 FORMAT_* / INSTANCE_ID_INVALID / PROBLEM_ID_INVALID / IDENTIFIER_INVALID / MATERIAL_POSITION_INVALID / FAKE_AI_SCRIPT_INVALID / INSTANCE_NOT_FOUND / INSTANCE_IMMUTABLE / PROBLEM_NOT_FOUND / PROBLEM_NOT_AWAITING_GUIDE / FIELD_NOT_DECLARED / MATERIAL_DOC_NOT_FOUND / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）",
                List.of(RUN_IMPACT_GROUP),
                impactScopeHandler,
                null,
                null,
                null,
                GuideStateExpectation.forCapability(IMPACT_SCOPE)
        ));
    }

    private static JsonNode runGuideStateful(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        if (input == null || !input.isObject()) {
            ObjectNode empty = GuideStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(capability, UnitErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = GuideStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response;
            try {
                response = executeStateful(capability, body, hasState, new UnitRuntimeService(ds));
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
            }

            ObjectNode after = GuideStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode runReconstructStateful(
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层输入非 JSON 对象 -> 不装入 state，挂第 C 级 10 键空前后状态快照，返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = ReconStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(RECONSTRUCT, UnitErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：装入第 C 级 11 键白名单前置 state 并执行跨表一致性约束
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = ReconStateSeeder.seed(ds, stateNode, hasState, RECONSTRUCT);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response;
            try {
                response = executeStateful(RECONSTRUCT, body, hasState, new UnitRuntimeService(ds));
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
            }

            ObjectNode after = ReconStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode runRenderStateful(
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层输入非 JSON 对象 -> 不装入 state，挂第 A 级 6 键空前后状态快照，返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = RunStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(RENDER, UnitErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：装入第 A 级 7 键白名单前置 state 并执行阶段 5 跨表一致性约束
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = RunStateSeeder.seed(ds, stateNode, hasState, RENDER);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response;
            try {
                response = executeStateful(RENDER, body, hasState, new UnitRuntimeService(ds));
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
            }

            ObjectNode after = RunStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode runStateful(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层输入非 JSON 对象 -> 不装入 state，挂空前后状态快照，返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = UnitStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(capability, UnitErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：装入第 B 级 10 键前置 state（或空库核对）
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = UnitStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response;
            try {
                response = executeStateful(capability, body, hasState, new UnitRuntimeService(ds));
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
            }

            ObjectNode after = UnitStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode executeStateful(
            String capability,
            ObjectNode body,
            boolean hasState,
            UnitRuntimeService service
    ) {
        try {
            if (VALUE_FIELD.equals(capability)) {
                ValueFieldResult result = service.valueFieldFromJson(body, hasState);
                return ok(UnitStateExporter.toValueFieldResultJson(result));
            }
            if (COMPOSITE_FIELD.equals(capability)) {
                CompositeFieldResult result = service.compositeFieldFromJson(body, hasState);
                return ok(UnitStateExporter.toCompositeFieldResultJson(result));
            }
            if (LIST_FIELD.equals(capability)) {
                ListFieldResult result = service.listFieldFromJson(body, hasState);
                return ok(UnitStateExporter.toListFieldResultJson(result));
            }
            if (REF_FIELD.equals(capability)) {
                RefFieldResult result = service.refFieldFromJson(body, hasState);
                return ok(UnitStateExporter.toRefFieldResultJson(result));
            }
            if (TYPE_CHECK.equals(capability)) {
                TypeCheckResult result = service.typeCheckFromJson(body, hasState);
                return ok(UnitStateExporter.toTypeCheckResultJson(result));
            }
            if (REGENERATE.equals(capability)) {
                RegenerateResult result = service.regenerateFromJson(body, hasState);
                return ok(UnitStateExporter.toRegenerateResultJson(result));
            }
            if (RENDER.equals(capability)) {
                RenderResult result = service.renderFromJson(body, hasState);
                return ok(UnitStateExporter.toRenderResultJson(result));
            }
            if (RECONSTRUCT.equals(capability)) {
                ReconstructResult result = service.reconstructFromJson(body, hasState);
                return ok(ReconStateExporter.toReconstructResultJson(result));
            }
            if (LOOKUP.equals(capability)) {
                LookupResult result = service.lookupFromJson(body, hasState);
                return ok(UnitStateExporter.toLookupResultJson(result));
            }
            if (GUIDE_QUESTION.equals(capability)) {
                GuideQuestionResult result = service.guideQuestionFromJson(body, hasState);
                return ok(GuideStateExporter.toGuideQuestionResultJson(result));
            }
            if (IMPACT_SCOPE.equals(capability)) {
                ImpactScopeResult result = service.impactScopeFromJson(body, hasState);
                return ok(result.toJson());
            }
            throw new IllegalStateException("未知的第 7 层运行单元能力: " + capability);
        } catch (UnitException ex) {
            return error(capability, ex.errorCode());
        }
    }

    private static ObjectNode ok(JsonNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode error(String capability, UnitErrorCode code) {
        UnitErrorCode.requireAllowed(capability, code);
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }

    private static void attachStates(CallContext ctx, ObjectNode before, ObjectNode after) {
        ObjectNode attachment = NF.objectNode();
        attachment.set("before", before);
        attachment.set("after", after);
        ctx.attach(STATE_ATTACHMENT, attachment);
    }
}
