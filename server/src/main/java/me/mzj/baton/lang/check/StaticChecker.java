package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.TypeCatalog;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.syntax.SyntaxSymbols;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Baton 语言静态检查器入口（仅依赖 {@code lang.lex}、{@code lang.syntax}、{@code lang.model}）。
 */
public final class StaticChecker {

    public enum DynamicSourceKind {
        VALUE_DEF,
        COMPOSITE_DEF,
        INVALID,
        INDETERMINATE
    }

    public record DynamicFieldResolution(
            String ownerIdentifier,
            int fieldRawIndex,
            String fieldIdentifier,
            List<String> pathSegments,
            DynamicSourceKind kind,
            String sourceOwner,
            Integer sourceOwnerVersion,
            String sourceField
    ) {
        public DynamicFieldResolution {
            pathSegments = pathSegments == null ? List.of() : List.copyOf(pathSegments);
            Objects.requireNonNull(kind, "kind");
        }
    }

    public record FinalizedDynamicFieldSource(
            DynamicSourceKind kind,
            String definedOwnerType,
            String definedField,
            String definedAt,
            List<String> sourcePath,
            boolean viaReference
    ) {
        public FinalizedDynamicFieldSource {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(definedOwnerType, "definedOwnerType");
            Objects.requireNonNull(definedField, "definedField");
            Objects.requireNonNull(definedAt, "definedAt");
            sourcePath = List.copyOf(Objects.requireNonNull(sourcePath, "sourcePath"));
        }
    }

    public record ResolvedArgumentValue(
            String param,
            String value,
            String valueType,
            Quantity valueQuantity
    ) {
        public ResolvedArgumentValue {
            Objects.requireNonNull(param, "param");
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(valueType, "valueType");
            Objects.requireNonNull(valueQuantity, "valueQuantity");
        }
    }

    /**
     * 供表达式求值器（{@code lang.eval}）只读复用静态 S12 二元条件类型相容矩阵的公开操作数描述。
     */
    public sealed interface S12Operand
            permits S12Operand.BuiltinValue,
                    S12Operand.PendingValue,
                    S12Operand.StaticComposite,
                    S12Operand.DynamicComposite,
                    S12Operand.TypeMeta,
                    S12Operand.SetLiteral {

        boolean isList();

        boolean canBeEmpty();

        record BuiltinValue(String builtinName, boolean isList, boolean canBeEmpty) implements S12Operand {
            public BuiltinValue {
                Objects.requireNonNull(builtinName, "builtinName");
            }
        }

        record PendingValue(boolean isList, boolean canBeEmpty) implements S12Operand {
        }

        record StaticComposite(String typeIdentity, boolean isList, boolean canBeEmpty) implements S12Operand {
            public StaticComposite {
                Objects.requireNonNull(typeIdentity, "typeIdentity");
            }
        }

        record DynamicComposite(List<String> identityKey, boolean isList, boolean canBeEmpty) implements S12Operand {
            public DynamicComposite {
                Objects.requireNonNull(identityKey, "identityKey");
                identityKey = List.copyOf(identityKey);
            }
        }

        record TypeMeta(boolean isList, boolean canBeEmpty) implements S12Operand {
        }

        record SetLiteral(String elementBuiltinName) implements S12Operand {
            public SetLiteral {
                Objects.requireNonNull(elementBuiltinName, "elementBuiltinName");
            }

            @Override
            public boolean isList() {
                return false;
            }

            @Override
            public boolean canBeEmpty() {
                return false;
            }
        }
    }

    private StaticChecker() {
    }

    /**
     * 只读复用静态 S12 二元条件类型相容判定矩阵（单一真源委托 {@link ExpressionRuleChecker#isBinaryConditionCompatible}）。
     */
    public static boolean isBinaryConditionCompatible(
            SyntaxSymbols.BinaryOp op,
            S12Operand left,
            S12Operand right
    ) {
        Objects.requireNonNull(op, "op");
        Objects.requireNonNull(left, "left");
        Objects.requireNonNull(right, "right");
        return ExpressionRuleChecker.isBinaryConditionCompatible(
                op,
                toOperandType(left),
                toOperandType(right)
        );
    }

    private static OperandType toOperandType(S12Operand operand) {
        return switch (operand) {
            case S12Operand.BuiltinValue bv ->
                    new OperandType.BuiltinValueOperand(bv.builtinName(), bv.isList(), bv.canBeEmpty());
            case S12Operand.PendingValue pv ->
                    new OperandType.PendingValueOperand(pv.isList(), pv.canBeEmpty());
            case S12Operand.StaticComposite sc ->
                    new OperandType.StaticCompositeOperand(
                            new ResolvedType.TypeKey("static", sc.typeIdentity(), null),
                            sc.isList(),
                            sc.canBeEmpty()
                    );
            case S12Operand.DynamicComposite dc ->
                    new OperandType.DynamicCompositeOperand(dc.identityKey(), dc.isList(), dc.canBeEmpty());
            case S12Operand.TypeMeta tm ->
                    new OperandType.TypeMetaOperand(tm.isList(), tm.canBeEmpty());
            case S12Operand.SetLiteral sl ->
                    new OperandType.SetLiteralOperand(sl.elementBuiltinName());
        };
    }

    /**
     * 判断给定类型名是否为 6 种内置基础值类型（不含 {@code def/core/type_ref}）。
     */
    public static boolean isBuiltinValueType(String typeName) {
        return typeName != null && CheckContext.BUILTIN_VALUE_TYPES.contains(typeName);
    }

    /**
     * 判断给定类型名是否为 3 种有序内置基础值类型（{@code number}、{@code time_point}、{@code relative_time}）。
     */
    public static boolean isOrderedBuiltinValueType(String typeName) {
        return typeName != null && CheckContext.ORDERED_VALUE_TYPES.contains(typeName);
    }

    /**
     * 判断给定类型名是否为 2 种内置定义类型（{@code value_type_def}、{@code composite_type_def}）。
     */
    public static boolean isDefinitionType(String typeName) {
        return typeName != null && CheckContext.DEF_DATA_TYPES.contains(typeName);
    }

    /**
     * 判断给定类型名是否为 5 种内置定义部件复合类型（{@code field}、{@code list_spec}、{@code param}、{@code argument}、{@code check}）。
     */
    public static boolean isComponentBuiltinType(String typeName) {
        return typeName != null && CheckContext.COMPONENT_TYPES.contains(typeName);
    }

    /**
     * 将字面量种类映射为对应的内置值类型全名（{@link LiteralKind#SET} 返回 {@code null}）。
     */
    public static String literalKindToBuiltinName(LiteralKind kind) {
        Objects.requireNonNull(kind, "kind");
        ResolvedType.BuiltinValue bv = PathTypeResolver.literalKindToResolvedType(kind);
        return bv == null ? null : bv.ref().name();
    }

    /**
     * 在已定稿模式下核对引用字段满足 S9 且沿引用链追到底的元素类型可解析。
     */
    public static boolean isFinalizedRefFieldValid(
            CompositeTypeDef ownerDef,
            FieldDef refField,
            TypeCatalog catalog
    ) {
        Objects.requireNonNull(ownerDef, "ownerDef");
        Objects.requireNonNull(refField, "refField");
        Objects.requireNonNull(catalog, "catalog");
        if (refField.refTarget() == null) {
            return false;
        }
        CheckContext ctx = new CheckContext(catalog, null, List.of(), true);
        ResolvedType resolved = PathTypeResolver.resolveRefElementType(ctx, ownerDef, refField, List.of(), 0);
        return resolved != ResolvedType.Indeterminate.INSTANCE
                && resolved != ResolvedType.UnresolvedDynamic.INSTANCE;
    }

    /**
     * 在已定稿模式下沿 S16 路径核对动态类型字段 {@code {path}} 的来源定义类型种类。
     */
    public static DynamicSourceKind resolveFinalizedDynamicSourceKind(
            CompositeTypeDef ownerDef,
            Integer ownerVersion,
            int fieldRawIndex,
            List<String> pathSegments,
            TypeCatalog catalog
    ) {
        Objects.requireNonNull(ownerDef, "ownerDef");
        Objects.requireNonNull(pathSegments, "pathSegments");
        Objects.requireNonNull(catalog, "catalog");
        CheckContext ctx = new CheckContext(catalog, null, List.of(), true);
        PathTypeResolver.DynamicSourceResolution detail = PathTypeResolver.resolveDynamicSourceDetail(
                ctx,
                ownerDef,
                ownerVersion,
                fieldRawIndex,
                pathSegments
        );
        return switch (detail.outcome()) {
            case VALUE_DEF -> DynamicSourceKind.VALUE_DEF;
            case COMPOSITE_DEF -> DynamicSourceKind.COMPOSITE_DEF;
            case INVALID -> DynamicSourceKind.INVALID;
            case INDETERMINATE -> DynamicSourceKind.INDETERMINATE;
        };
    }

    /**
     * 检查一个设计包中的全部草稿，不在第一处报错停下，返回按（规则编号，定义位置）排好序的报错清单。
     */
    public static CheckResult checkDesignPackage(TypePackage pkg, TypeCatalog catalog) {
        Objects.requireNonNull(pkg, "pkg");
        Objects.requireNonNull(catalog, "catalog");
        if (pkg.packageKind() != PackageKind.DESIGN || pkg.design() == null) {
            throw new IllegalArgumentException("静态检查只接受设计包");
        }

        List<CompositeTypeDef> drafts = pkg.types();
        CheckContext ctx = new CheckContext(catalog, pkg.design().name(), drafts);
        List<CrossTypeRuleChecker.TargetEntry> targets = new ArrayList<>(drafts.size());
        for (int ti = 0; ti < drafts.size(); ti++) {
            CompositeTypeDef draft = drafts.get(ti);
            String prefix = "types." + ti;
            checkSingleType(ctx, draft, draft.identifier(), prefix);
            targets.add(new CrossTypeRuleChecker.TargetEntry(draft, draft.identifier(), prefix));
        }

        CrossTypeRuleChecker.checkCycles(ctx, drafts);
        CrossTypeRuleChecker.checkByRefArguments(ctx, targets);
        CrossTypeRuleChecker.checkVersionConflicts(ctx, targets);
        return ctx.buildSortedResult();
    }

    /**
     * 只读解析设计包中全部存活动态类型字段的 S16 来源路径及终点定义字段信息（供界面展示“运行时核验”使用）。
     */
    public static List<DynamicFieldResolution> inspectDesignDynamicFields(TypePackage pkg, TypeCatalog catalog) {
        Objects.requireNonNull(pkg, "pkg");
        Objects.requireNonNull(catalog, "catalog");
        if (pkg.packageKind() != PackageKind.DESIGN || pkg.design() == null) {
            throw new IllegalArgumentException("静态检查只接受设计包");
        }

        List<CompositeTypeDef> drafts = pkg.types();
        CheckContext ctx = new CheckContext(catalog, pkg.design().name(), drafts);
        List<DynamicFieldResolution> resolutions = new ArrayList<>();
        for (CompositeTypeDef draft : drafts) {
            String ownerId = draft.identifier() != null ? draft.identifier().format() : null;
            MemberIndex index = MemberIndex.buildReadOnly(draft);
            for (MemberIndex.IndexedField ifld : index.firstFields()) {
                FieldDef field = ifld.field();
                if (field.type() instanceof DynamicFieldTypeRef dynRef) {
                    PathTypeResolver.DynamicSourceResolution detail = PathTypeResolver.resolveDynamicSourceDetail(
                            ctx,
                            draft,
                            ifld.rawIndex(),
                            dynRef.path()
                    );
                    DynamicSourceKind kind = switch (detail.outcome()) {
                        case VALUE_DEF -> DynamicSourceKind.VALUE_DEF;
                        case COMPOSITE_DEF -> DynamicSourceKind.COMPOSITE_DEF;
                        case INVALID -> DynamicSourceKind.INVALID;
                        case INDETERMINATE -> DynamicSourceKind.INDETERMINATE;
                    };
                    resolutions.add(new DynamicFieldResolution(
                            ownerId,
                            ifld.rawIndex(),
                            field.identifier().value(),
                            dynRef.path(),
                            kind,
                            detail.sourceOwner(),
                            detail.sourceOwnerVersion(),
                            detail.sourceField()
                    ));
                }
            }
        }
        return List.copyOf(resolutions);
    }

    /**
     * 阶段 7 预留入口：检查一份没有自身标识符和版本（{@code definitionData.identifier() == null}）的动态复合类型定义数据。
     */
    public static CheckResult checkDefinitionData(
            CompositeTypeDef definitionData,
            DefTargetType hostPositionTarget,
            TypeCatalog catalog
    ) {
        return checkDefinitionData(definitionData, hostPositionTarget, null, catalog);
    }

    /**
     * 阶段 7 预留入口（带可选设计上下文）：执行除 S3 静态类型环之外的全部单类型规则、S10 与 V6。
     */
    public static CheckResult checkDefinitionData(
            CompositeTypeDef definitionData,
            DefTargetType hostPositionTarget,
            String designName,
            TypeCatalog catalog
    ) {
        Objects.requireNonNull(definitionData, "definitionData");
        Objects.requireNonNull(hostPositionTarget, "hostPositionTarget");
        Objects.requireNonNull(catalog, "catalog");

        CheckContext ctx = new CheckContext(catalog, designName, List.of(definitionData));
        checkSingleType(ctx, definitionData, hostPositionTarget, "");
        List<CrossTypeRuleChecker.TargetEntry> targets = List.of(
                new CrossTypeRuleChecker.TargetEntry(definitionData, hostPositionTarget, "")
        );
        CrossTypeRuleChecker.checkByRefArguments(ctx, targets);
        CrossTypeRuleChecker.checkVersionConflicts(ctx, targets);
        return ctx.buildSortedResult();
    }

    /**
     * 阶段 3 前置状态校验入口：按已定稿条目自身锁定的 {@code @版本} 在给定目录中核对单类型 S 组规则（含 S10），
     * 不启用草稿级 V3“必须引用最新版本/同设计草稿不带版本”限制与整树 V6，以保留落后版本和 L2 冲突树的合法性。
     */
    public static CheckResult checkFinalizedEntry(
            CompositeTypeDef finalizedDef,
            StaticTypeRef versionedTarget,
            TypeCatalog catalog
    ) {
        Objects.requireNonNull(finalizedDef, "finalizedDef");
        Objects.requireNonNull(versionedTarget, "versionedTarget");
        Objects.requireNonNull(catalog, "catalog");
        if (versionedTarget.version() == null) {
            throw new IllegalArgumentException(
                    "checkFinalizedEntry 的目标类型必须携带定稿版本号: " + versionedTarget.format()
            );
        }

        CheckContext ctx = new CheckContext(catalog, null, List.of(), true);
        checkSingleType(ctx, finalizedDef, versionedTarget, "");
        List<CrossTypeRuleChecker.TargetEntry> targets = List.of(
                new CrossTypeRuleChecker.TargetEntry(finalizedDef, versionedTarget, "")
        );
        CrossTypeRuleChecker.checkByRefArguments(ctx, targets);
        return ctx.buildSortedResult();
    }

    /**
     * 阶段 3.3 执行计划只读入口：在已定稿依赖树全部静态类型上按 S10 自下而上不动点求值按引用传递参数集合，
     * 返回 {@code "<fullName>@<version>" -> Set<按引用参数标识符>}。
     */
    public static Map<String, Set<String>> computeFinalizedTreeByRefParams(
            List<CatalogEntry.FinalizedEntry> resolvedEntries,
            TypeCatalog catalog
    ) {
        Objects.requireNonNull(resolvedEntries, "resolvedEntries");
        Objects.requireNonNull(catalog, "catalog");
        CheckContext ctx = new CheckContext(catalog, null, List.of(), true);
        Map<ResolvedType.TypeKey, CompositeTypeDef> entries = new LinkedHashMap<>(resolvedEntries.size());
        for (CatalogEntry.FinalizedEntry fin : resolvedEntries) {
            Objects.requireNonNull(fin, "finalizedEntry");
            entries.put(
                    new ResolvedType.TypeKey("final", fin.fullName(), fin.version()),
                    fin.definition()
            );
        }
        Map<ResolvedType.TypeKey, Set<String>> byRef = CrossTypeRuleChecker.computeByRefParams(ctx, entries);
        Map<String, Set<String>> out = new LinkedHashMap<>(byRef.size());
        for (Map.Entry<ResolvedType.TypeKey, Set<String>> item : byRef.entrySet()) {
            ResolvedType.TypeKey key = item.getKey();
            out.put(key.fullName() + "@" + key.version(), Set.copyOf(item.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * 阶段 3.3 执行计划只读入口：沿 S16 路径解析已定稿类型中动态字段 {@code {seg_1...seg_m}} 指向的定义字段槽位及是否经过引用字段。
     */
    public static FinalizedDynamicFieldSource resolveFinalizedDynamicField(
            CatalogEntry.FinalizedEntry ownerEntry,
            int fieldRawIndex,
            List<String> pathSegments,
            TypeCatalog catalog
    ) {
        Objects.requireNonNull(ownerEntry, "ownerEntry");
        Objects.requireNonNull(pathSegments, "pathSegments");
        Objects.requireNonNull(catalog, "catalog");

        CheckContext ctx = new CheckContext(catalog, null, List.of(), true);
        PathTypeResolver.DynamicSourceResolution detail = PathTypeResolver.resolveDynamicSourceDetail(
                ctx,
                ownerEntry.definition(),
                ownerEntry.version(),
                fieldRawIndex,
                pathSegments
        );
        DynamicSourceKind kind = switch (detail.outcome()) {
            case VALUE_DEF -> DynamicSourceKind.VALUE_DEF;
            case COMPOSITE_DEF -> DynamicSourceKind.COMPOSITE_DEF;
            case INVALID -> DynamicSourceKind.INVALID;
            case INDETERMINATE -> DynamicSourceKind.INDETERMINATE;
        };
        if ((kind != DynamicSourceKind.VALUE_DEF && kind != DynamicSourceKind.COMPOSITE_DEF)
                || detail.sourceOwner() == null
                || detail.sourceOwnerVersion() == null
                || detail.sourceField() == null) {
            throw new IllegalStateException(
                    "已定稿类型动态字段 S16 来源路径解析失败: "
                            + ownerEntry.fullName() + "@" + ownerEntry.version()
                            + " -> " + pathSegments + " (" + kind + ")"
            );
        }
        String definedOwnerType = detail.sourceOwner() + "@" + detail.sourceOwnerVersion();
        String definedAt = definedOwnerType + "#" + detail.sourceField();
        return new FinalizedDynamicFieldSource(
                kind,
                definedOwnerType,
                detail.sourceField(),
                definedAt,
                pathSegments,
                detail.viaReference()
        );
    }

    /**
     * 阶段 3.3 执行计划只读入口：静态预解析已定稿类型动态字段使用处传参的值类型与有效数量（供运行时 D2 核对）。
     */
    public static ResolvedArgumentValue resolveFinalizedArgumentValue(
            CatalogEntry.FinalizedEntry ownerEntry,
            int fieldRawIndex,
            ArgumentDef argument,
            TypeCatalog catalog
    ) {
        Objects.requireNonNull(ownerEntry, "ownerEntry");
        Objects.requireNonNull(argument, "argument");
        Objects.requireNonNull(catalog, "catalog");

        CheckContext ctx = new CheckContext(catalog, null, List.of(), true);
        MemberIndex ownerIndex = MemberIndex.buildReadOnly(ownerEntry.definition());
        PathTypeResolver.ArgSource argSource = PathTypeResolver.resolveArgSource(
                ctx,
                ownerEntry.definition(),
                ownerIndex,
                fieldRawIndex,
                argument.value()
        );
        if (!(argSource instanceof PathTypeResolver.ArgSource.Valid valid)) {
            throw new IllegalStateException(
                    "已定稿类型传参值静态解析失败: "
                            + ownerEntry.fullName() + "@" + ownerEntry.version()
                            + " arg $" + argument.param().value() + " = " + argument.value()
            );
        }
        String valueType = formatResolvedArgumentType(valid.valueType(), ownerEntry, argument);
        return new ResolvedArgumentValue(
                argument.param().value(),
                argument.value(),
                valueType,
                valid.quantity()
        );
    }

    private static String formatResolvedArgumentType(
            ResolvedType resolvedType,
            CatalogEntry.FinalizedEntry ownerEntry,
            ArgumentDef argument
    ) {
        if (resolvedType instanceof ResolvedType.BuiltinValue bv
                && CheckContext.BUILTIN_VALUE_TYPES.contains(bv.ref().name())) {
            return bv.ref().name();
        }
        if (resolvedType instanceof ResolvedType.StaticComposite sc) {
            ResolvedType.TypeKey key = sc.key();
            if ("builtin".equals(key.kind()) && CheckContext.COMPONENT_TYPES.contains(key.fullName())) {
                return key.fullName();
            }
            if ("final".equals(key.kind()) && key.version() != null) {
                return key.fullName() + "@" + key.version();
            }
        }
        throw new IllegalStateException(
                "意外的已定稿传参值类型解析结果: " + resolvedType
                        + " (" + ownerEntry.fullName() + "@" + ownerEntry.version()
                        + " $" + argument.param().value() + ")"
        );
    }

    private static void checkSingleType(
            CheckContext ctx,
            CompositeTypeDef typeDef,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        MemberIndex index = MemberIndex.buildAndCheckS20(ctx, typeDef, targetType, typePathPrefix);
        StructureRuleChecker.checkMemberTypes(ctx, index, targetType, typePathPrefix);
        StructureRuleChecker.checkFieldBasics(ctx, index, targetType, typePathPrefix);
        StructureRuleChecker.checkSentence(ctx, typeDef, index, targetType, typePathPrefix);
        StructureRuleChecker.checkParamsUsed(ctx, typeDef, index, targetType, typePathPrefix);
        ArgumentRuleChecker.checkArguments(ctx, typeDef, index, targetType, typePathPrefix);
        ExpressionRuleChecker.checkDynamicSources(ctx, typeDef, index, targetType, typePathPrefix);
        ExpressionRuleChecker.checkAllChecks(ctx, typeDef, index, targetType, typePathPrefix);
    }
}
