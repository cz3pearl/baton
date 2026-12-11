package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.model.CompositeTypeDef;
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
