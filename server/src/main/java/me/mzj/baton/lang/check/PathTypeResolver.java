package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 统一的路径类型推导、引用链追底与动态类型来源核对器：
 * 承载 {@link ResolvedType}（含 {@link ResolvedType.Indeterminate}）沿引用链和字段路径的统一传递。
 */
final class PathTypeResolver {

    enum DynamicSourceOutcome {
        VALUE_DEF,
        COMPOSITE_DEF,
        INVALID,
        INDETERMINATE
    }

    record DynamicSourceResolution(
            DynamicSourceOutcome outcome,
            String sourceOwner,
            Integer sourceOwnerVersion,
            String sourceField,
            boolean viaReference
    ) {
    }

    sealed interface ArgSource
            permits ArgSource.Valid, ArgSource.Invalid, ArgSource.PathIndeterminate {

        record Valid(ResolvedType valueType, Quantity quantity) implements ArgSource {
        }

        enum Invalid implements ArgSource {
            INSTANCE
        }

        enum PathIndeterminate implements ArgSource {
            INSTANCE
        }
    }

    private sealed interface StepOutcome
            permits StepOutcome.Composite, StepOutcome.CannotStep, StepOutcome.Indeterminate {

        record Composite(CompositeTypeDef definition, String ownerFullName, Integer finalizedVersion)
                implements StepOutcome {
        }

        enum CannotStep implements StepOutcome {
            INSTANCE
        }

        enum Indeterminate implements StepOutcome {
            INSTANCE
        }
    }

    private PathTypeResolver() {
    }

    /**
     * 核对动态类型 {@code {path}} 的来源路径（服务 S16、S7、S12）：
     * <ul>
     *   <li>首段必须是当前字段之前已声明的存活字段；</li>
     *   <li>沿途每一段及终点自身都必须是 {@link Quantity#REQUIRED}（不能穿过列表，也不能经过可选字段）；</li>
     *   <li>定义字段本身指它定义的类型，不能再往下取子字段；</li>
     *   <li>遇到类型无法确定的成员（且自身数量为必填）时返回 {@link DynamicSourceOutcome#INDETERMINATE}。</li>
     * </ul>
     */
    static DynamicSourceOutcome resolveDynamicSource(
            CheckContext ctx,
            CompositeTypeDef owner,
            int currentFieldRawIndex,
            List<String> pathSegments
    ) {
        return resolveDynamicSourceDetail(ctx, owner, currentFieldRawIndex, pathSegments).outcome();
    }

    static DynamicSourceResolution resolveDynamicSourceDetail(
            CheckContext ctx,
            CompositeTypeDef owner,
            int currentFieldRawIndex,
            List<String> pathSegments
    ) {
        Integer initialVersion = owner.identifier() instanceof StaticTypeRef st ? st.version() : null;
        return resolveDynamicSourceDetail(ctx, owner, initialVersion, currentFieldRawIndex, pathSegments);
    }

    static DynamicSourceResolution resolveDynamicSourceDetail(
            CheckContext ctx,
            CompositeTypeDef owner,
            Integer ownerVersion,
            int currentFieldRawIndex,
            List<String> pathSegments
    ) {
        if (pathSegments.isEmpty()) {
            return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
        }
        MemberIndex ownerIndex = MemberIndex.buildReadOnly(owner);
        MemberIndex.IndexedField head = ownerIndex.findField(pathSegments.get(0));
        if (head == null || head.rawIndex() >= currentFieldRawIndex) {
            return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
        }

        FieldDef cur = head.field();
        CompositeTypeDef curOwner = owner;
        String curOwnerName = owner.identifier() != null
                ? (owner.identifier() instanceof StaticTypeRef st ? st.name() : owner.identifier().format())
                : null;
        Integer curOwnerVersion = ownerVersion;
        boolean viaReference = false;

        for (int idx = 1; idx < pathSegments.size(); idx++) {
            if (cur.quantity() != Quantity.REQUIRED) {
                return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
            }
            if (cur.refTarget() != null) {
                viaReference = true;
            }
            ResolvedType curResolved = resolveFieldValueType(ctx, curOwner, cur, List.of());
            if (curResolved instanceof ResolvedType.DefDataComposite) {
                // 定义字段指它定义的类型，在 S16 路径中不能继续往下取
                return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
            }
            StepOutcome step = toStepOutcome(curResolved);
            if (step instanceof StepOutcome.Indeterminate) {
                return new DynamicSourceResolution(DynamicSourceOutcome.INDETERMINATE, null, null, null, false);
            }
            if (!(step instanceof StepOutcome.Composite comp)) {
                return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
            }
            MemberIndex subIndex = MemberIndex.buildReadOnly(comp.definition());
            MemberIndex.IndexedField nxt = subIndex.findField(pathSegments.get(idx));
            if (nxt == null) {
                return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
            }
            cur = nxt.field();
            curOwner = comp.definition();
            curOwnerName = comp.ownerFullName();
            curOwnerVersion = comp.finalizedVersion();
        }

        if (cur.quantity() != Quantity.REQUIRED || cur.type() == null) {
            return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
        }
        if (cur.type() instanceof BuiltinTypeRef b) {
            if ("def/core/value_type_def".equals(b.name())) {
                return new DynamicSourceResolution(
                        DynamicSourceOutcome.VALUE_DEF,
                        curOwnerName,
                        curOwnerVersion,
                        cur.identifier().value(),
                        viaReference
                );
            }
            if ("def/core/composite_type_def".equals(b.name())) {
                return new DynamicSourceResolution(
                        DynamicSourceOutcome.COMPOSITE_DEF,
                        curOwnerName,
                        curOwnerVersion,
                        cur.identifier().value(),
                        viaReference
                );
            }
        }
        return new DynamicSourceResolution(DynamicSourceOutcome.INVALID, null, null, null, false);
    }

    /**
     * 解析并推导传参值（服务 S8 与 S7）。
     */
    static ArgSource resolveArgSource(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex ownerIndex,
            int currentFieldRawIndex,
            String rawValueText
    ) {
        ValueNode ast;
        try {
            ast = ValueParser.parseArgValue(rawValueText);
        } catch (SyntaxException ex) {
            return ArgSource.Invalid.INSTANCE;
        }

        if (ast instanceof ValueNode.TypeValue) {
            return ArgSource.Invalid.INSTANCE;
        }

        if (ast instanceof ValueNode.LiteralNode litNode) {
            if (litNode.kind() == LiteralKind.SET) {
                LiteralValue.SetLiteral setLit = (LiteralValue.SetLiteral) litNode.value();
                ResolvedType elemType = literalKindToResolvedType(setLit.elementKind());
                return elemType == null
                        ? ArgSource.Invalid.INSTANCE
                        : new ArgSource.Valid(elemType, Quantity.LIST);
            }
            ResolvedType valType = literalKindToResolvedType(litNode.kind());
            return valType == null
                    ? ArgSource.Invalid.INSTANCE
                    : new ArgSource.Valid(valType, Quantity.REQUIRED);
        }

        List<String> segments = ((ValueNode.NameValue) ast).segments();
        String head = segments.get(0);

        CompositeTypeDef curOwner = owner;
        FieldDef curField = null;
        ParamDef curParam = null;
        Quantity curQuantity;

        if (head.startsWith("$")) {
            MemberIndex.IndexedParam ip = ownerIndex.findParam(head.substring(1));
            if (ip == null) {
                return ArgSource.Invalid.INSTANCE;
            }
            curParam = ip.param();
            curQuantity = curParam.quantity();
        } else {
            MemberIndex.IndexedField ifld = ownerIndex.findField(head);
            if (ifld == null || ifld.rawIndex() >= currentFieldRawIndex) {
                return ArgSource.Invalid.INSTANCE;
            }
            curField = ifld.field();
            curQuantity = curField.quantity();
        }

        boolean passedOptional = (curQuantity == Quantity.OPTIONAL);
        List<String> prefix = new ArrayList<>();
        prefix.add(head);

        for (int idx = 1; idx < segments.size(); idx++) {
            if (curQuantity == Quantity.LIST) {
                return ArgSource.Invalid.INSTANCE;
            }
            ResolvedType curType = (curParam != null)
                    ? ctx.resolveTypeRef(curParam.type(), ctx.isDraftInstance(curOwner))
                    : resolveFieldValueType(ctx, curOwner, curField, prefix.subList(0, prefix.size() - 1));
            StepOutcome step = toStepOutcome(curType);
            if (step instanceof StepOutcome.Indeterminate) {
                return ArgSource.PathIndeterminate.INSTANCE;
            }
            if (!(step instanceof StepOutcome.Composite comp)) {
                return ArgSource.Invalid.INSTANCE;
            }
            MemberIndex subIndex = MemberIndex.buildReadOnly(comp.definition());
            MemberIndex.IndexedField nxt = subIndex.findField(segments.get(idx));
            if (nxt == null) {
                return ArgSource.Invalid.INSTANCE;
            }
            curParam = null;
            curField = nxt.field();
            curOwner = comp.definition();
            curQuantity = curField.quantity();
            passedOptional = passedOptional || (curQuantity == Quantity.OPTIONAL);
            prefix.add(segments.get(idx));
        }

        ResolvedType endType = (curParam != null)
                ? ctx.resolveTypeRef(curParam.type(), ctx.isDraftInstance(curOwner))
                : resolveFieldValueType(ctx, curOwner, curField, prefix.subList(0, prefix.size() - 1));

        if (endType instanceof ResolvedType.DynamicComposite
                || endType instanceof ResolvedType.PendingDynamicValue
                || endType instanceof ResolvedType.UnresolvedDynamic
                || endType instanceof ResolvedType.DefDataComposite
                || endType instanceof ResolvedType.TypeMeta) {
            return ArgSource.Invalid.INSTANCE;
        }

        Quantity effectiveQuantity = (curQuantity == Quantity.LIST)
                ? Quantity.LIST
                : (passedOptional ? Quantity.OPTIONAL : Quantity.REQUIRED);
        return new ArgSource.Valid(endType, effectiveQuantity);
    }

    /**
     * 解析校验（表达式与自然语言）中的名字路径（服务 S11 与 S12）：
     * 名字不可见、路径非法穿过列表或深入非复合/动态类型时返回 {@link Optional#empty()}（调用方报 S11）；
     * 路径中途或终点落在类型无法确定成员上时返回 {@link OperandType.IndeterminateOperand#INSTANCE}（抑制 S11、S12）。
     */
    static Optional<OperandType> resolveExprName(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex ownerIndex,
            List<String> segments,
            Set<String> visibleFieldIds,
            String selfFieldId,
            boolean perItemScope
    ) {
        if (segments.isEmpty()) {
            return Optional.empty();
        }
        String head = segments.get(0);

        CompositeTypeDef curOwner = owner;
        FieldDef curField = null;
        ParamDef curParam = null;
        boolean passedOptional;
        boolean isList;

        if (head.startsWith("$")) {
            MemberIndex.IndexedParam ip = ownerIndex.findParam(head.substring(1));
            if (ip == null) {
                return Optional.empty();
            }
            curParam = ip.param();
            passedOptional = (curParam.quantity() == Quantity.OPTIONAL);
            isList = (curParam.quantity() == Quantity.LIST);
        } else {
            if (!visibleFieldIds.contains(head)) {
                return Optional.empty();
            }
            MemberIndex.IndexedField ifld = ownerIndex.findField(head);
            if (ifld == null) {
                return Optional.empty();
            }
            curField = ifld.field();
            boolean isSelfItem = perItemScope && head.equals(selfFieldId);
            passedOptional = (curField.quantity() == Quantity.OPTIONAL);
            isList = (curField.quantity() == Quantity.LIST) && !isSelfItem;
        }

        List<String> prefix = new ArrayList<>();
        prefix.add(head);

        for (int idx = 1; idx < segments.size(); idx++) {
            // 第一步：先按当前成员声明的数量判断，是列表（“每项”校验的本字段首段除外）照报 S11
            if (isList) {
                return Optional.empty();
            }
            ResolvedType curType = (curParam != null)
                    ? ctx.resolveTypeRef(curParam.type(), ctx.isDraftInstance(curOwner))
                    : resolveFieldValueType(ctx, curOwner, curField, prefix.subList(0, prefix.size() - 1));
            StepOutcome step = toStepOutcome(curType);
            if (step instanceof StepOutcome.Indeterminate) {
                return Optional.of(OperandType.IndeterminateOperand.INSTANCE);
            }
            if (!(step instanceof StepOutcome.Composite comp)) {
                return Optional.empty();
            }
            MemberIndex subIndex = MemberIndex.buildReadOnly(comp.definition());
            MemberIndex.IndexedField nxt = subIndex.findField(segments.get(idx));
            if (nxt == null) {
                return Optional.empty();
            }
            curParam = null;
            curField = nxt.field();
            curOwner = comp.definition();
            prefix.add(segments.get(idx));
            passedOptional = passedOptional || (curField.quantity() == Quantity.OPTIONAL);
            isList = (curField.quantity() == Quantity.LIST);
        }

        ResolvedType endType = (curParam != null)
                ? ctx.resolveTypeRef(curParam.type(), ctx.isDraftInstance(curOwner))
                : resolveFieldValueType(ctx, curOwner, curField, prefix.subList(0, prefix.size() - 1));

        boolean canBeEmpty = passedOptional || isList;
        OperandType operand = switch (endType) {
            case ResolvedType.BuiltinValue bv ->
                    new OperandType.BuiltinValueOperand(bv.ref().name(), isList, canBeEmpty);
            case ResolvedType.TypeMeta ignored ->
                    new OperandType.TypeMetaOperand(isList, canBeEmpty);
            case ResolvedType.DefDataComposite ignored ->
                    // 路径以定义字段为终点时，名字指它定义的那个动态类型本身
                    new OperandType.TypeMetaOperand(isList, canBeEmpty);
            case ResolvedType.StaticComposite sc ->
                    new OperandType.StaticCompositeOperand(sc.key(), isList, canBeEmpty);
            case ResolvedType.DynamicComposite dc ->
                    new OperandType.DynamicCompositeOperand(dc.canonicalKey(), isList, canBeEmpty);
            case ResolvedType.PendingDynamicValue ignored ->
                    new OperandType.PendingValueOperand(isList, canBeEmpty);
            case ResolvedType.UnresolvedDynamic ignored ->
                    OperandType.IndeterminateOperand.INSTANCE;
            case ResolvedType.Indeterminate ignored ->
                    OperandType.IndeterminateOperand.INSTANCE;
        };
        return Optional.of(operand);
    }

    /**
     * 解析某个字段自身的值类型（若为引用字段则沿引用链追到底）。
     */
    static ResolvedType resolveFieldValueType(
            CheckContext ctx,
            CompositeTypeDef owner,
            FieldDef field,
            List<String> ownerPrefix
    ) {
        if (field.refTarget() != null) {
            return resolveRefElementType(ctx, owner, field, ownerPrefix, 0);
        }
        TypeRef ty = field.type();
        if (ty instanceof DynamicFieldTypeRef dynRef) {
            List<String> key = new ArrayList<>(ownerPrefix.size() + dynRef.path().size());
            key.addAll(ownerPrefix);
            key.addAll(dynRef.path());
            if (ctx.isBuiltinComposite(owner)) {
                return new ResolvedType.PendingDynamicValue(key);
            }
            int fieldIndex = findRawFieldIndexByIdentity(owner, field);
            DynamicSourceOutcome outcome = resolveDynamicSource(ctx, owner, fieldIndex, dynRef.path());
            return switch (outcome) {
                case COMPOSITE_DEF -> new ResolvedType.DynamicComposite(key);
                case VALUE_DEF -> new ResolvedType.PendingDynamicValue(key);
                case INVALID, INDETERMINATE -> ResolvedType.UnresolvedDynamic.INSTANCE;
            };
        }
        return ctx.resolveTypeRef(ty, ctx.isDraftInstance(owner));
    }

    /**
     * 沿引用链追到底，取得引用字段所指项的元素类型。
     */
    static ResolvedType resolveRefElementType(
            CheckContext ctx,
            CompositeTypeDef owner,
            FieldDef refField,
            List<String> ownerPrefix,
            int depth
    ) {
        if (depth > owner.fields().size()) {
            return ResolvedType.Indeterminate.INSTANCE;
        }
        MemberIndex ownerIndex = MemberIndex.buildReadOnly(owner);
        RefTarget rt = refField.refTarget();
        if (rt == null) {
            return resolveFieldValueType(ctx, owner, refField, ownerPrefix);
        }

        if (rt.param()) {
            MemberIndex.IndexedParam targetParam = ownerIndex.findParam(rt.identifier().value());
            if (targetParam == null || targetParam.param().quantity() != Quantity.LIST) {
                return ResolvedType.Indeterminate.INSTANCE;
            }
            return ctx.resolveTypeRef(targetParam.param().type(), ctx.isDraftInstance(owner));
        }

        int selfIdx = findRawFieldIndexByIdentity(owner, refField);
        MemberIndex.IndexedField targetField = ownerIndex.findField(rt.identifier().value());
        if (selfIdx < 0
                || targetField == null
                || targetField.rawIndex() >= selfIdx
                || targetField.field().quantity() != Quantity.LIST) {
            return ResolvedType.Indeterminate.INSTANCE;
        }

        FieldDef g = targetField.field();
        if (g.refTarget() != null) {
            return resolveRefElementType(ctx, owner, g, ownerPrefix, depth + 1);
        }
        return resolveFieldValueType(ctx, owner, g, ownerPrefix);
    }

    static StepOutcome toStepOutcome(ResolvedType resolvedType) {
        return switch (resolvedType) {
            case ResolvedType.Indeterminate ignored -> StepOutcome.Indeterminate.INSTANCE;
            case ResolvedType.StaticComposite sc ->
                    new StepOutcome.Composite(sc.definition(), sc.key().fullName(), sc.key().version());
            case ResolvedType.DefDataComposite ddc ->
                    new StepOutcome.Composite(ddc.builtinDef(), ddc.ref().name(), null);
            case ResolvedType.BuiltinValue ignored -> StepOutcome.CannotStep.INSTANCE;
            case ResolvedType.TypeMeta ignored -> StepOutcome.CannotStep.INSTANCE;
            case ResolvedType.DynamicComposite ignored -> StepOutcome.CannotStep.INSTANCE;
            case ResolvedType.PendingDynamicValue ignored -> StepOutcome.CannotStep.INSTANCE;
            case ResolvedType.UnresolvedDynamic ignored -> StepOutcome.CannotStep.INSTANCE;
        };
    }

    static int findRawFieldIndexByIdentity(CompositeTypeDef owner, FieldDef target) {
        List<FieldDef> fields = owner.fields();
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i) == target) {
                return i;
            }
        }
        return fields.size();
    }

    static ResolvedType.BuiltinValue literalKindToResolvedType(LiteralKind kind) {
        String builtinName = switch (kind) {
            case TEXT -> "def/core/text";
            case NUMBER -> "def/core/number";
            case TIME_POINT -> "def/core/time_point";
            case TIME_SPAN -> "def/core/time_span";
            case RELATIVE_TIME -> "def/core/relative_time";
            case BOOLEAN -> "def/core/boolean";
            case SET -> null;
        };
        return builtinName == null ? null : new ResolvedType.BuiltinValue(new BuiltinTypeRef(builtinName));
    }
}
