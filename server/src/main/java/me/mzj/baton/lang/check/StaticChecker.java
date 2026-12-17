package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.TypeCatalog;
import me.mzj.baton.lang.model.TypePackage;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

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

    private StaticChecker() {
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
