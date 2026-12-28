package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstException;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ListSpec;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.prob.ProbErrorCode;
import me.mzj.baton.lang.prob.ProbException;
import me.mzj.baton.lang.prob.ProblemResolveAction;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.ProblemVerificationName;
import me.mzj.baton.lang.prob.RecordProblemInput;
import me.mzj.baton.lang.prob.RecordProblemInput.FoundAtInput;
import me.mzj.baton.lang.prob.RecordProblemInput.JudgmentInput;
import me.mzj.baton.lang.prob.ResolveProblemInput;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.run.StepScript.StepMatch;
import me.mzj.baton.lang.run.StepScript.StepProblemKind;
import me.mzj.baton.lang.run.StepScript.StepSlot;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * {@link FieldAdvanceDriver} 的步骤 5.1 确定性骨架步骤脚本驱动实现
 *（严格对齐 {@code reference_run.py#SkeletonRuntime._execute_skeleton_step_on_field}）。
 */
public final class StepScriptDriver implements FieldAdvanceDriver {

    private static final String SKELETON_HANDOFF_STEP_RESULT = "骨架步骤脚本标记未解决并交出";

    /**
     * 步骤脚本 {@code confirm_*} 动作调用 {@link InstRuntimeService} 时允许归并为 {@link RunErrorCode#STEP_SCRIPT_INVALID}
     * 的 16 个显式输入/类型/字面量/引用/素材失配错误码白名单。
     */
    public static final Set<InstErrorCode> STEP_ACTION_INVALID_INST_CODES = Collections.unmodifiableSet(EnumSet.of(
            InstErrorCode.FORMAT_STRUCTURE_INVALID,
            InstErrorCode.FORMAT_KEY_UNKNOWN,
            InstErrorCode.FORMAT_KEY_MISSING,
            InstErrorCode.FORMAT_VALUE_INVALID,
            InstErrorCode.IDENTIFIER_INVALID,
            InstErrorCode.TYPE_INVALID,
            InstErrorCode.INSTANCE_ID_INVALID,
            InstErrorCode.MATERIAL_POSITION_INVALID,
            InstErrorCode.INSTANCE_POSITION_INVALID,
            InstErrorCode.VERSION_NOT_FOUND,
            InstErrorCode.FIELD_NOT_DECLARED,
            InstErrorCode.FIELD_KIND_MISMATCH,
            InstErrorCode.FIELD_VALUE_INVALID,
            InstErrorCode.REFERENCE_TARGET_INVALID,
            InstErrorCode.MATERIAL_DOC_NOT_FOUND,
            InstErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS
    ));

    private final List<StepSlot> slots;
    private final int[] remaining;

    public StepScriptDriver(StepScript script) {
        Objects.requireNonNull(script, "script");
        this.slots = script.steps();
        this.remaining = new int[this.slots.size()];
        for (int i = 0; i < this.slots.size(); i++) {
            this.remaining[i] = this.slots.get(i).times();
        }
    }

    @Override
    public FieldAdvanceOutcome advanceField(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            CompositeTypeDef typeDef,
            int fieldIndex,
            FieldDef fieldDef,
            TypePlanEntry typePlan,
            FieldPlanEntry fieldPlan,
            Map<String, BoundParam> boundParams
    ) {
        String fid = fieldDef.identifier().value();
        StepSlot slot = matchAndConsumeSlot(instance, fid);

        if (instance.materials().isEmpty()) {
            throw scriptInvalid("宿主实例素材列表为空，无法执行步骤脚本动作: " + instance.instanceId());
        }

        boolean isR6Host = InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(instance.type());
        boolean isDefField = !isR6Host
                && fieldDef.type() != null
                && InstRuntimeService.DEF_TYPES.contains(fieldDef.type().format());
        ValueSourceKind defaultSrcKind = (isR6Host || isDefField)
                ? ValueSourceKind.DEFINITION
                : ValueSourceKind.ORIGINAL;
        List<String> defaultFirstMat = List.of(instance.materials().get(0).position());

        return switch (slot.action()) {
            case CONFIRM_EMPTY -> executeConfirmEmpty(ctx, instance, fieldDef, fid);
            case CONFIRM_LITERAL -> executeConfirmLiteral(
                    ctx, instance, fieldDef, fieldPlan, fid, isR6Host, defaultSrcKind, defaultFirstMat, slot
            );
            case CONFIRM_REF -> executeConfirmRef(
                    ctx, instance, fieldDef, fid, boundParams, defaultFirstMat, slot
            );
            case CONFIRM_COMPOSITE -> executeConfirmComposite(
                    ctx, instance, fieldDef, fid, isDefField, defaultSrcKind, slot
            );
            case FAIL_PROBLEM -> executeFailProblem(ctx, instance, fieldDef, fid, slot);
        };
    }

    private StepSlot matchAndConsumeSlot(InstanceSnapshot instance, String fieldIdent) {
        String instPos = instance.position();
        String instType = instance.type();
        for (int i = 0; i < slots.size(); i++) {
            if (remaining[i] <= 0) {
                continue;
            }
            StepSlot slot = slots.get(i);
            StepMatch m = slot.match();
            if (!m.field().equals(fieldIdent)) {
                continue;
            }
            if (m.type() != null && !m.type().equals(instType)) {
                continue;
            }
            if (m.instancePosition() != null && !m.instancePosition().equals(instPos)) {
                continue;
            }
            remaining[i]--;
            return slot;
        }
        throw new RunException(
                RunErrorCode.STEP_SCRIPT_NO_MATCH,
                "未找到匹配的剩余步骤脚本槽位: " + instPos + "/" + fieldIdent + " (" + instType + ")"
        );
    }

    private static FieldAdvanceOutcome executeConfirmEmpty(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            FieldDef fieldDef,
            String fid
    ) {
        Quantity fq = fieldDef.quantity();
        ListSpec ls = fieldDef.listSpec();
        PutFieldInput putInput;
        if (fq == Quantity.OPTIONAL) {
            putInput = new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    false,
                    null
            );
        } else if (fq == Quantity.LIST && (ls == null || ls.minItems() == 0)) {
            putInput = new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    true,
                    List.of()
            );
        } else {
            throw scriptInvalid("confirm_empty 仅适用于可选单值或 min_items==0 的列表字段: " + fid);
        }
        invokePutFieldForStep(ctx, putInput);
        return new FieldAdvanceOutcome(StepScript.StepAction.CONFIRM_EMPTY.wireName(), FieldStatus.CONFIRMED, List.of());
    }

    private static FieldAdvanceOutcome executeConfirmLiteral(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            FieldDef fieldDef,
            FieldPlanEntry fieldPlan,
            String fid,
            boolean isR6Host,
            ValueSourceKind defaultSrcKind,
            List<String> defaultFirstMat,
            StepSlot slot
    ) {
        if (fieldDef.refTarget() != null) {
            throw scriptInvalid("confirm_literal 不能用于引用字段: " + fid);
        }
        String ft = fieldDef.type().format();
        boolean isValType = InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(ft)
                || ("def/core/value_type_def".equals(instance.type()) && "{base}".equals(ft))
                || (!isR6Host && fieldPlan != null && "动态值类型".equals(fieldPlan.valueKind()));
        if (!isValType) {
            throw scriptInvalid("confirm_literal 目标字段不是值类型: " + instance.type() + "#" + fid);
        }

        List<String> mats = slot.materials() != null ? slot.materials() : defaultFirstMat;
        validateScriptMaterialsInExec(ctx, mats);

        boolean isList = fieldDef.quantity() == Quantity.LIST;
        if (!isList) {
            if (slot.literalList()) {
                throw scriptInvalid("非列表值字段 confirm_literal 的 value 必须为单个字符串: " + fid);
            }
            ExtractionInput er = new ExtractionInput(
                    ValueKind.LITERAL,
                    slot.scalarValue(),
                    null,
                    null,
                    new SourceInput(defaultSrcKind, null, mats),
                    FieldStatus.CONFIRMED,
                    null,
                    null
            );
            invokePutFieldForStep(ctx, new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    true,
                    er,
                    false,
                    null
            ));
        } else {
            if (!slot.literalList()) {
                throw scriptInvalid("列表值字段 confirm_literal 的 value 必须为字符串数组: " + fid);
            }
            List<String> vals = slot.listValues();
            checkScriptListBounds(fieldDef.listSpec(), vals.size(), fid);
            if (slot.materials() != null && mats.size() != 1 && mats.size() != vals.size()) {
                throw scriptInvalid("列表 confirm_literal 显式 materials 长度必须为 1 或等于 value 项数: " + fid);
            }
            List<ExtractionInput> erItems = new ArrayList<>(vals.size());
            for (int i = 0; i < vals.size(); i++) {
                List<String> itemMats = (slot.materials() != null && mats.size() == vals.size())
                        ? List.of(mats.get(i))
                        : mats;
                erItems.add(new ExtractionInput(
                        ValueKind.LITERAL,
                        vals.get(i),
                        null,
                        null,
                        new SourceInput(defaultSrcKind, null, itemMats),
                        FieldStatus.CONFIRMED,
                        null,
                        null
                ));
            }
            invokePutFieldForStep(ctx, new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    true,
                    erItems
            ));
        }
        return new FieldAdvanceOutcome(
                StepScript.StepAction.CONFIRM_LITERAL.wireName(),
                FieldStatus.CONFIRMED,
                List.of()
        );
    }

    private static FieldAdvanceOutcome executeConfirmRef(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            FieldDef fieldDef,
            String fid,
            Map<String, BoundParam> boundParams,
            List<String> defaultFirstMat,
            StepSlot slot
    ) {
        RefTarget rt = fieldDef.refTarget();
        if (rt == null) {
            throw scriptInvalid("confirm_ref 仅适用于带 ref_target 的引用字段: " + fid);
        }
        List<String> candIds;
        if (rt.param()) {
            BoundParam bp = boundParams != null ? boundParams.get(rt.identifier().value()) : null;
            if (bp == null || !BoundParam.PASSING_BY_REF.equals(bp.passingMode())) {
                throw scriptInvalid("引用目标列表参数未按引用绑定: $" + rt.identifier().value());
            }
            candIds = bp.itemIds();
        } else {
            FieldStateSnapshot targetField = DependencyPredicates.findFieldState(instance, rt.identifier().value());
            if (targetField == null || targetField.quantity() != Quantity.LIST) {
                throw scriptInvalid("引用目标列表字段不存在: " + rt.identifier().value());
            }
            candIds = targetField.items().stream().map(ExtractionResultSnapshot::itemId).toList();
        }

        List<String> mats = slot.materials() != null ? slot.materials() : defaultFirstMat;
        validateScriptMaterialsInExec(ctx, mats);

        boolean isList = fieldDef.quantity() == Quantity.LIST;
        if (!isList) {
            Integer tIdx = slot.targetIndex();
            if (tIdx == null || tIdx < 1 || tIdx > candIds.size()) {
                throw scriptInvalid("单值 confirm_ref 的 target_index 缺失或超出候选列表范围: " + fid);
            }
            ExtractionInput er = new ExtractionInput(
                    ValueKind.REF,
                    null,
                    null,
                    candIds.get(tIdx - 1),
                    new SourceInput(ValueSourceKind.ORIGINAL, null, mats),
                    FieldStatus.CONFIRMED,
                    null,
                    null
            );
            invokePutFieldForStep(ctx, new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    true,
                    er,
                    false,
                    null
            ));
        } else {
            List<Integer> tIndices = slot.targetIndices();
            if (tIndices == null) {
                throw scriptInvalid("列表 confirm_ref 必须提供 target_indices: " + fid);
            }
            checkScriptListBounds(fieldDef.listSpec(), tIndices.size(), fid);
            for (int ti : tIndices) {
                if (ti < 1 || ti > candIds.size()) {
                    throw scriptInvalid("列表 confirm_ref 的 target_indices 元素超出候选列表范围: " + ti);
                }
            }
            if (slot.materials() != null && mats.size() != 1 && mats.size() != tIndices.size()) {
                throw scriptInvalid("列表 confirm_ref 显式 materials 长度必须为 1 或等于 target_indices 项数: " + fid);
            }
            List<ExtractionInput> erItems = new ArrayList<>(tIndices.size());
            for (int i = 0; i < tIndices.size(); i++) {
                List<String> itemMats = (slot.materials() != null && mats.size() == tIndices.size())
                        ? List.of(mats.get(i))
                        : mats;
                erItems.add(new ExtractionInput(
                        ValueKind.REF,
                        null,
                        null,
                        candIds.get(tIndices.get(i) - 1),
                        new SourceInput(ValueSourceKind.ORIGINAL, null, itemMats),
                        FieldStatus.CONFIRMED,
                        null,
                        null
                ));
            }
            invokePutFieldForStep(ctx, new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    true,
                    erItems
            ));
        }
        return new FieldAdvanceOutcome(
                StepScript.StepAction.CONFIRM_REF.wireName(),
                FieldStatus.CONFIRMED,
                List.of()
        );
    }

    private static FieldAdvanceOutcome executeConfirmComposite(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            FieldDef fieldDef,
            String fid,
            boolean isDefField,
            ValueSourceKind defaultSrcKind,
            StepSlot slot
    ) {
        if (fieldDef.refTarget() != null) {
            throw scriptInvalid("confirm_composite 不能用于引用字段: " + fid);
        }
        String ft = fieldDef.type().format();
        if (InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(ft) || ft.startsWith("{")) {
            throw scriptInvalid("confirm_composite 目标字段不是静态复合或定义类型: " + ft);
        }

        ValueKind erVk = isDefField ? ValueKind.DEF_DATA : ValueKind.COMPOSITE;
        boolean isList = fieldDef.quantity() == Quantity.LIST;
        List<String> createdChildren = new ArrayList<>();

        if (!isList) {
            if (slot.itemMaterials() != null) {
                throw scriptInvalid("非列表复合字段 confirm_composite 不允许携带 item_materials: " + fid);
            }
            List<String> cMats = slot.materials() != null
                    ? slot.materials()
                    : instance.materials().stream().map(InstanceMaterialEntry::position).toList();
            validateScriptMaterialsInExec(ctx, cMats);

            InstanceSnapshot child = invokeCreateChildForStep(
                    ctx, instance.instanceId(), fid, null, ft, cMats
            );
            String cid = child.instanceId();
            createdChildren.add(cid);

            ExtractionInput er = new ExtractionInput(
                    erVk,
                    null,
                    cid,
                    null,
                    new SourceInput(defaultSrcKind, null, cMats),
                    FieldStatus.CONFIRMED,
                    null,
                    null
            );
            invokePutFieldForStep(ctx, new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    true,
                    er,
                    false,
                    null
            ));
        } else {
            List<List<String>> itemMats2d = slot.itemMaterials();
            if (itemMats2d == null || isDefField) {
                throw scriptInvalid("列表复合字段 confirm_composite 必须提供 item_materials 且不能为定义字段: " + fid);
            }
            checkScriptListBounds(fieldDef.listSpec(), itemMats2d.size(), fid);
            for (List<String> subMats : itemMats2d) {
                validateScriptMaterialsInExec(ctx, subMats);
            }

            List<ExtractionInput> erItems = new ArrayList<>(itemMats2d.size());
            for (int i = 0; i < itemMats2d.size(); i++) {
                int seqI = i + 1;
                List<String> subMats = itemMats2d.get(i);
                InstanceSnapshot child = invokeCreateChildForStep(
                        ctx, instance.instanceId(), fid, seqI, ft, subMats
                );
                String cid = child.instanceId();
                createdChildren.add(cid);
                erItems.add(new ExtractionInput(
                        ValueKind.COMPOSITE,
                        null,
                        cid,
                        null,
                        new SourceInput(defaultSrcKind, null, subMats),
                        FieldStatus.CONFIRMED,
                        null,
                        null
                ));
            }
            invokePutFieldForStep(ctx, new PutFieldInput(
                    instance.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    true,
                    erItems
            ));
        }
        return new FieldAdvanceOutcome(
                StepScript.StepAction.CONFIRM_COMPOSITE.wireName(),
                FieldStatus.CONFIRMED,
                createdChildren
        );
    }

    private static FieldAdvanceOutcome executeFailProblem(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            FieldDef fieldDef,
            String fid,
            StepSlot slot
    ) {
        StepProblemKind pkind = slot.problemKind();
        boolean isList = fieldDef.quantity() == Quantity.LIST;
        if ((pkind == StepProblemKind.DUPLICATE || pkind == StepProblemKind.INCOMPLETE_LIST) && !isList) {
            throw scriptInvalid("仅列表字段允许触发 '重复' 或 '未列全' 问题: " + fid);
        }

        String faName = (isList && (pkind == StepProblemKind.DUPLICATE || pkind == StepProblemKind.INCOMPLETE_LIST))
                ? ProblemVerificationName.COMPLETENESS_VERIFICATION.label()
                : ProblemVerificationName.EXTRACTION_LOOKUP.label();
        String fieldPos = instance.position() + "/" + fid;
        String handAct = (pkind == StepProblemKind.DUPLICATE)
                ? ProblemResolveAction.HAND_TO_DESIGN.label()
                : ProblemResolveAction.HAND_TO_USER.label();

        try {
            ProblemSnapshot recorded = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    pkind.label(),
                    fieldPos,
                    null,
                    FoundAtInput.ofVerification(faName),
                    JudgmentInput.ofJudgment("不通过", null, slot.reason()),
                    null
            ));
            String pid = recorded.problemId();
            ctx.appendProblemStepOnConnection(pid, handAct, SKELETON_HANDOFF_STEP_RESULT);
            ctx.resolveProblemOnConnection(new ResolveProblemInput(
                    ctx.executionId(),
                    pid,
                    handAct,
                    List.of(fieldPos),
                    null,
                    null
            ));
        } catch (ProbException ex) {
            RunErrorCode mapped = mapFailProblemProbError(ex.code());
            throw new RunException(mapped, ex.getMessage(), ex);
        }

        InstanceSnapshot refreshed = ctx.findComposite(instance.instanceId());
        FieldStateSnapshot updatedField = refreshed != null
                ? DependencyPredicates.findFieldState(refreshed, fid)
                : null;
        if (updatedField == null) {
            throw new IllegalStateException("fail_problem 流转后未能读取目标字段状态: " + fieldPos);
        }
        return new FieldAdvanceOutcome(
                StepScript.StepAction.FAIL_PROBLEM.wireName(),
                updatedField.status(),
                List.of()
        );
    }

    private static void validateScriptMaterialsInExec(ExecutionScheduleContext ctx, List<String> rawPositions) {
        List<MaterialPosition> parsed = new ArrayList<>(rawPositions.size());
        for (String pos : rawPositions) {
            try {
                parsed.add(MaterialPosition.parse(pos));
            } catch (LexException ex) {
                throw scriptInvalid("脚本素材位置词法不合法: " + pos);
            }
        }
        try {
            InstRuntimeService.validateMaterialPositionsOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    parsed
            );
        } catch (InstException ex) {
            if (ex.code() == InstErrorCode.MATERIAL_DOC_NOT_FOUND
                    || ex.code() == InstErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS) {
                throw new RunException(RunErrorCode.STEP_SCRIPT_INVALID, ex.getMessage(), ex);
            }
            RunErrorCode mapped = mapStepActionInstError(ex.code());
            throw new RunException(mapped, ex.getMessage(), ex);
        } catch (SQLException ex) {
            throw ExecutionScheduleContext.translateSqlException(ex);
        }
    }

    private static InstanceSnapshot invokeCreateChildForStep(
            ExecutionScheduleContext ctx,
            String parentInstanceId,
            String field,
            Integer itemSeq,
            String type,
            List<String> materials
    ) {
        try {
            return ctx.createChildOnConnection(parentInstanceId, field, itemSeq, type, materials);
        } catch (InstException ex) {
            RunErrorCode mapped = mapStepActionInstError(ex.code());
            throw new RunException(mapped, ex.getMessage(), ex);
        }
    }

    private static InstanceSnapshot invokePutFieldForStep(ExecutionScheduleContext ctx, PutFieldInput input) {
        try {
            return ctx.putFieldOnConnection(input);
        } catch (InstException ex) {
            RunErrorCode mapped = mapStepActionInstError(ex.code());
            throw new RunException(mapped, ex.getMessage(), ex);
        }
    }

    private static void checkScriptListBounds(ListSpec ls, int size, String fid) {
        if (ls == null) {
            return;
        }
        if (size < ls.minItems() || (ls.maxItems() != null && size > ls.maxItems())) {
            throw scriptInvalid("列表脚本动作项数 (" + size + ") 不满足 list_spec 约束: " + fid);
        }
    }

    /**
     * 按白名单将步骤脚本 {@code confirm_*} 动作期间捕获的 {@link InstErrorCode} 映射为 {@link RunErrorCode}；
     * 未列入白名单的内部状态错误一律抛出 {@link IllegalStateException}。
     */
    public static RunErrorCode mapStepActionInstError(InstErrorCode code) {
        Objects.requireNonNull(code, "code");
        if (code == InstErrorCode.STORAGE_CONFLICT) {
            return RunErrorCode.STORAGE_CONFLICT;
        }
        if (STEP_ACTION_INVALID_INST_CODES.contains(code)) {
            return RunErrorCode.STEP_SCRIPT_INVALID;
        }
        throw new IllegalStateException("步骤脚本动作期间出现未列入白名单的内部 InstErrorCode: " + code);
    }

    /**
     * 按白名单将步骤脚本 {@code fail_problem} 动作期间捕获的 {@link ProbErrorCode} 映射为 {@link RunErrorCode}；
     * 除列宽超限 {@link ProbErrorCode#STORAGE_CONFLICT} 外一律抛出 {@link IllegalStateException}。
     */
    public static RunErrorCode mapFailProblemProbError(ProbErrorCode code) {
        Objects.requireNonNull(code, "code");
        if (code == ProbErrorCode.STORAGE_CONFLICT) {
            return RunErrorCode.STORAGE_CONFLICT;
        }
        throw new IllegalStateException("步骤脚本 fail_problem 期间出现未列入白名单的内部 ProbErrorCode: " + code);
    }

    private static RunException scriptInvalid(String message) {
        return new RunException(RunErrorCode.STEP_SCRIPT_INVALID, message);
    }
}
