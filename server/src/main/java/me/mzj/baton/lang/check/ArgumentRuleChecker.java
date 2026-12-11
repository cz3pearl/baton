package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 传参规则检查器（计划 1.6）：负责 S7（重复传参、缺参、多余参、类型与数量相容）与 S8（传参句法与值来源规则）。
 */
final class ArgumentRuleChecker {

    private ArgumentRuleChecker() {
    }

    static void checkArguments(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex index,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            checkFieldArguments(ctx, owner, index, ifld, targetType, typePathPrefix);
        }
    }

    private static void checkFieldArguments(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex index,
            MemberIndex.IndexedField ifld,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        FieldDef field = ifld.field();
        int fi = ifld.rawIndex();
        String fid = field.identifier().value();
        String fieldPath = CheckContext.joinPath(typePathPrefix, "fields." + fi);
        List<ArgumentDef> args = field.arguments();

        // 1. 同一参数传了多次（不论参数是否存在、字段类型是否有问题或是否为动态复合类型）：报 1 条 S7，不再做其他检查
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> firstDupArgIndex = new HashMap<>();
        Map<String, Integer> singleArgIndex = new HashMap<>();
        for (int ai = 0; ai < args.size(); ai++) {
            String pid = args.get(ai).param().value();
            int prev = counts.getOrDefault(pid, 0);
            counts.put(pid, prev + 1);
            if (prev == 0) {
                singleArgIndex.put(pid, ai);
            } else if (prev == 1) {
                firstDupArgIndex.put(pid, ai);
            }
        }

        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > 1) {
                String pid = entry.getKey();
                int dupAi = firstDupArgIndex.get(pid);
                ctx.report(
                        "S7",
                        targetType,
                        new DefMember.Argument(fid, pid),
                        CheckContext.joinPath(fieldPath, "arguments." + dupAi)
                );
            }
        }

        // 2. 单次传参核对 S8（传参句法与允许传入的值来源）
        Map<String, PathTypeResolver.ArgSource> sources = new HashMap<>();
        for (int ai = 0; ai < args.size(); ai++) {
            ArgumentDef arg = args.get(ai);
            String pid = arg.param().value();
            if (counts.getOrDefault(pid, 0) > 1) {
                continue;
            }
            PathTypeResolver.ArgSource src = PathTypeResolver.resolveArgSource(
                    ctx,
                    owner,
                    index,
                    fi,
                    arg.value()
            );
            if (src instanceof PathTypeResolver.ArgSource.Invalid) {
                ctx.report(
                        "S8",
                        targetType,
                        new DefMember.Argument(fid, pid),
                        CheckContext.joinPath(fieldPath, "arguments." + ai)
                );
            }
            sources.put(pid, src);
        }

        // 3. 判断当前字段自身的类型是否抑制其余 S7 检查
        if (index.isBadTypeField(field)) {
            return;
        }

        List<MemberIndex.IndexedParam> calleeParams;
        boolean calleeIsDraft = false;

        if (field.refTarget() != null) {
            calleeParams = List.of();
        } else if (field.type() instanceof DynamicFieldTypeRef dynRef) {
            PathTypeResolver.DynamicSourceOutcome dynOutcome =
                    PathTypeResolver.resolveDynamicSource(ctx, owner, fi, dynRef.path());
            if (dynOutcome == PathTypeResolver.DynamicSourceOutcome.COMPOSITE_DEF
                    || dynOutcome == PathTypeResolver.DynamicSourceOutcome.INVALID
                    || dynOutcome == PathTypeResolver.DynamicSourceOutcome.INDETERMINATE) {
                // 动态复合类型推迟到 D2；来源违反 S16 或无从核对时不再查 S7
                return;
            }
            // 动态值类型没有参数
            calleeParams = List.of();
        } else {
            ResolvedType selfType = ctx.resolveTypeRef(field.type(), true);
            if (selfType == ResolvedType.Indeterminate.INSTANCE) {
                return;
            }
            if (selfType instanceof ResolvedType.StaticComposite sc) {
                calleeParams = MemberIndex.buildReadOnly(sc.definition()).firstParams();
                calleeIsDraft = sc.isDraft();
            } else {
                calleeParams = List.of();
            }
        }

        // 4. 核对被调类型声明的每个参数（缺参指向字段本身；类型与数量比对）
        Set<String> declaredIds = new HashSet<>();
        for (MemberIndex.IndexedParam cp : calleeParams) {
            String cpid = cp.param().identifier().value();
            declaredIds.add(cpid);
            int cnt = counts.getOrDefault(cpid, 0);
            if (cnt == 0) {
                ctx.report("S7", targetType, new DefMember.Argument(fid, cpid), fieldPath);
            } else if (cnt == 1) {
                PathTypeResolver.ArgSource src = sources.get(cpid);
                if (src instanceof PathTypeResolver.ArgSource.Valid validSrc) {
                    boolean quantityOk = isQuantityCompatible(cp.param().quantity(), validSrc.quantity());
                    ResolvedType expectedType = ctx.resolveTypeRef(cp.param().type(), calleeIsDraft);
                    boolean typeOk = isSameArgumentType(validSrc.valueType(), expectedType);
                    if (!quantityOk || !typeOk) {
                        int ai = singleArgIndex.get(cpid);
                        ctx.report(
                                "S7",
                                targetType,
                                new DefMember.Argument(fid, cpid),
                                CheckContext.joinPath(fieldPath, "arguments." + ai)
                        );
                    }
                }
            }
        }

        // 5. 核对未声明的多余参数
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String pid = entry.getKey();
            if (entry.getValue() == 1 && !declaredIds.contains(pid)) {
                int ai = singleArgIndex.get(pid);
                ctx.report(
                        "S7",
                        targetType,
                        new DefMember.Argument(fid, pid),
                        CheckContext.joinPath(fieldPath, "arguments." + ai)
                );
            }
        }
    }

    private static boolean isQuantityCompatible(Quantity targetQuantity, Quantity actualQuantity) {
        return switch (targetQuantity) {
            case LIST -> actualQuantity == Quantity.LIST;
            case REQUIRED -> actualQuantity == Quantity.REQUIRED;
            case OPTIONAL -> actualQuantity == Quantity.REQUIRED || actualQuantity == Quantity.OPTIONAL;
        };
    }

    private static boolean isSameArgumentType(ResolvedType actual, ResolvedType expected) {
        if (actual == ResolvedType.Indeterminate.INSTANCE || expected == ResolvedType.Indeterminate.INSTANCE) {
            return true;
        }
        if (actual instanceof ResolvedType.BuiltinValue a && expected instanceof ResolvedType.BuiltinValue b) {
            return a.ref().name().equals(b.ref().name());
        }
        if (actual instanceof ResolvedType.StaticComposite a && expected instanceof ResolvedType.StaticComposite b) {
            return a.key().equals(b.key());
        }
        return false;
    }
}
