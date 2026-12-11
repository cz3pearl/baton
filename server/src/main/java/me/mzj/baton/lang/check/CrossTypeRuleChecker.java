package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 跨类型规则检查器（计划 1.8）：
 * 负责类型依赖关系图环检测（S3）、按引用传递参数禁传集合字面量（S10）与草稿依赖树版本冲突检测（V6）。
 */
final class CrossTypeRuleChecker {

    record TargetEntry(
            CompositeTypeDef definition,
            DefTargetType targetType,
            String typePathPrefix
    ) {
    }

    private record MemberTypeUsage(
            DefMember member,
            TypeRef typeRef,
            String sourcePath
    ) {
    }

    private record DraftEdge(
            DefTargetType sourceTarget,
            String sourceName,
            DefMember member,
            String targetName,
            String sourcePath
    ) {
    }

    private CrossTypeRuleChecker() {
    }

    /**
     * S3：在类型的依赖关系图（节点是类型全名，不看版本号；本设计有草稿的类型取草稿，其他已定稿类型取最新定稿版本；
     * 动态类型嵌套不算边）上，经过本设计草稿的环中，草稿上落在环上的每处出边各报一条。
     */
    static void checkCycles(CheckContext ctx, List<CompositeTypeDef> drafts) {
        Set<String> draftNames = new HashSet<>();
        for (CompositeTypeDef draft : drafts) {
            if (draft.identifier() != null) {
                draftNames.add(draft.identifier().format());
            }
        }

        List<DraftEdge> draftEdges = new ArrayList<>();
        Map<String, Set<String>> adj = new LinkedHashMap<>();

        for (int ti = 0; ti < drafts.size(); ti++) {
            CompositeTypeDef draft = drafts.get(ti);
            if (draft.identifier() == null) {
                continue;
            }
            String a = draft.identifier().format();
            List<MemberTypeUsage> usages = extractReferencedTypes(draft, "types." + ti);
            for (MemberTypeUsage usage : usages) {
                if (usage.typeRef() instanceof StaticTypeRef s) {
                    String b = s.name();
                    draftEdges.add(new DraftEdge(draft.identifier(), a, usage.member(), b, usage.sourcePath()));
                    adj.computeIfAbsent(a, k -> new LinkedHashSet<>()).add(b);
                }
            }
        }

        Set<String> externalFinalizedNames = new LinkedHashSet<>();
        for (CatalogEntry.FinalizedEntry fin : ctx.catalog().listFinalizedEntries()) {
            if (!draftNames.contains(fin.fullName())) {
                externalFinalizedNames.add(fin.fullName());
            }
        }
        for (String extName : externalFinalizedNames) {
            Optional<CatalogEntry.FinalizedEntry> latest = ctx.catalog().findLatestFinalized(extName);
            if (latest.isPresent()) {
                for (MemberTypeUsage usage : extractReferencedTypes(latest.get().definition(), "")) {
                    if (usage.typeRef() instanceof StaticTypeRef s) {
                        adj.computeIfAbsent(extName, k -> new LinkedHashSet<>()).add(s.name());
                    }
                }
            }
        }

        for (DraftEdge edge : draftEdges) {
            if (reaches(adj, edge.targetName(), edge.sourceName())) {
                ctx.report("S3", edge.sourceTarget(), edge.member(), edge.sourcePath());
            }
        }
    }

    private static boolean reaches(Map<String, Set<String>> adj, String start, String goal) {
        Set<String> visited = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push(start);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            if (cur.equals(goal)) {
                return true;
            }
            if (!visited.add(cur)) {
                continue;
            }
            Set<String> nexts = adj.get(cur);
            if (nexts != null) {
                for (String nxt : nexts) {
                    if (!visited.contains(nxt)) {
                        stack.push(nxt);
                    }
                }
            }
        }
        return false;
    }

    /**
     * S10：按引用传递的参数（直接用作引用目标，或经非重复传参转交成为引用目标；已定稿类型的参数也算）接收了集合字面量，报在该传参。
     */
    static void checkByRefArguments(CheckContext ctx, List<TargetEntry> targets) {
        Map<ResolvedType.TypeKey, CompositeTypeDef> entries = new LinkedHashMap<>();
        int anonSeq = 0;
        for (TargetEntry target : targets) {
            CompositeTypeDef def = target.definition();
            ResolvedType.TypeKey key = (def.identifier() != null)
                    ? new ResolvedType.TypeKey("draft", def.identifier().format(), null)
                    : new ResolvedType.TypeKey("defdata", "<anon-" + (anonSeq++) + ">", null);
            entries.put(key, def);
        }
        for (CatalogEntry.FinalizedEntry fin : ctx.catalog().listFinalizedEntries()) {
            entries.put(
                    new ResolvedType.TypeKey("final", fin.fullName(), fin.version()),
                    fin.definition()
            );
        }

        // 将从 targets 出发经字段类型可达的目录内其他同设计草稿也纳入候选集（供 checkDefinitionData 场景使用）
        Deque<Map.Entry<ResolvedType.TypeKey, CompositeTypeDef>> discoverQueue =
                new ArrayDeque<>(entries.entrySet());
        while (!discoverQueue.isEmpty()) {
            Map.Entry<ResolvedType.TypeKey, CompositeTypeDef> cur = discoverQueue.poll();
            boolean fromDraft = !"final".equals(cur.getKey().kind());
            MemberIndex idx = MemberIndex.buildReadOnly(cur.getValue());
            for (MemberIndex.IndexedField ifld : idx.firstFields()) {
                FieldDef f = ifld.field();
                if (f.type() != null && !(f.type() instanceof DynamicFieldTypeRef)) {
                    ResolvedType rt = ctx.resolveTypeRef(f.type(), fromDraft);
                    if (rt instanceof ResolvedType.StaticComposite sc
                            && ("draft".equals(sc.key().kind()) || "final".equals(sc.key().kind()))
                            && !entries.containsKey(sc.key())) {
                        entries.put(sc.key(), sc.definition());
                        discoverQueue.add(Map.entry(sc.key(), sc.definition()));
                    }
                }
            }
        }

        Map<ResolvedType.TypeKey, Set<String>> byRef = new LinkedHashMap<>();
        for (ResolvedType.TypeKey key : entries.keySet()) {
            byRef.put(key, new HashSet<>());
        }

        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<ResolvedType.TypeKey, CompositeTypeDef> item : entries.entrySet()) {
                ResolvedType.TypeKey key = item.getKey();
                CompositeTypeDef def = item.getValue();
                boolean fromDraft = !"final".equals(key.kind());
                MemberIndex idx = MemberIndex.buildReadOnly(def);

                Set<String> listParams = new HashSet<>();
                for (MemberIndex.IndexedParam ip : idx.firstParams()) {
                    if (ip.param().quantity() == Quantity.LIST) {
                        listParams.add(ip.param().identifier().value());
                    }
                }

                for (MemberIndex.IndexedField ifld : idx.firstFields()) {
                    FieldDef f = ifld.field();
                    RefTarget rt = f.refTarget();
                    if (rt != null && rt.param()) {
                        String pid = rt.identifier().value();
                        if (listParams.contains(pid) && byRef.get(key).add(pid)) {
                            changed = true;
                        }
                    }

                    if (f.type() != null && !(f.type() instanceof DynamicFieldTypeRef)) {
                        ResolvedType resolvedCallee = ctx.resolveTypeRef(f.type(), fromDraft);
                        if (resolvedCallee instanceof ResolvedType.StaticComposite sc
                                && byRef.containsKey(sc.key())) {
                            Set<String> calleeByRef = byRef.get(sc.key());
                            Map<String, Integer> argCounts = countArgOccurrences(f.arguments());
                            for (ArgumentDef arg : f.arguments()) {
                                String calleeParam = arg.param().value();
                                if (argCounts.getOrDefault(calleeParam, 0) > 1
                                        || !calleeByRef.contains(calleeParam)) {
                                    continue;
                                }
                                String forwardedListParam = extractSingleParamReference(arg.value());
                                if (forwardedListParam != null
                                        && listParams.contains(forwardedListParam)
                                        && byRef.get(key).add(forwardedListParam)) {
                                    changed = true;
                                }
                            }
                        }
                    }
                }
            }
        }

        for (TargetEntry target : targets) {
            MemberIndex idx = MemberIndex.buildReadOnly(target.definition());
            for (MemberIndex.IndexedField ifld : idx.firstFields()) {
                FieldDef f = ifld.field();
                if (f.type() == null || f.type() instanceof DynamicFieldTypeRef) {
                    continue;
                }
                ResolvedType resolvedCallee = ctx.resolveTypeRef(f.type(), true);
                if (!(resolvedCallee instanceof ResolvedType.StaticComposite sc)) {
                    continue;
                }
                Set<String> calleeByRef = byRef.get(sc.key());
                if (calleeByRef == null || calleeByRef.isEmpty()) {
                    continue;
                }
                Map<String, Integer> argCounts = countArgOccurrences(f.arguments());
                List<ArgumentDef> args = f.arguments();
                for (int ai = 0; ai < args.size(); ai++) {
                    ArgumentDef arg = args.get(ai);
                    String pid = arg.param().value();
                    if (argCounts.getOrDefault(pid, 0) > 1 || !calleeByRef.contains(pid)) {
                        continue;
                    }
                    if (isSetLiteralArgValue(arg.value())) {
                        ctx.report(
                                "S10",
                                target.targetType(),
                                new DefMember.Argument(f.identifier().value(), pid),
                                CheckContext.joinPath(
                                        target.typePathPrefix(),
                                        "fields." + ifld.rawIndex() + ".arguments." + ai
                                )
                        );
                    }
                }
            }
        }
    }

    private static Map<String, Integer> countArgOccurrences(List<ArgumentDef> args) {
        Map<String, Integer> counts = new HashMap<>();
        for (ArgumentDef arg : args) {
            counts.merge(arg.param().value(), 1, Integer::sum);
        }
        return counts;
    }

    private static String extractSingleParamReference(String rawArgValue) {
        try {
            ValueNode ast = ValueParser.parseArgValue(rawArgValue);
            if (ast instanceof ValueNode.NameValue nv
                    && nv.segments().size() == 1
                    && nv.segments().get(0).startsWith("$")) {
                return nv.segments().get(0).substring(1);
            }
        } catch (SyntaxException ignored) {
        }
        return null;
    }

    private static boolean isSetLiteralArgValue(String rawArgValue) {
        try {
            ValueNode ast = ValueParser.parseArgValue(rawArgValue);
            return ast instanceof ValueNode.LiteralNode lit && lit.kind() == LiteralKind.SET;
        } catch (SyntaxException ex) {
            return false;
        }
    }

    /**
     * V6：每份草稿（或定义数据）的整棵依赖树里，同一个静态类型出现了不止一个版本（本设计草稿也算一个版本），
     * 每个冲突类型名报一条在目标类型根位置。草稿中违反 V3 的类型引用不进入依赖树；已定稿版本中 V2 记下的旧版本照常进入依赖树。
     */
    static void checkVersionConflicts(CheckContext ctx, List<TargetEntry> targets) {
        for (TargetEntry target : targets) {
            Set<ResolvedType.TypeKey> visited = new LinkedHashSet<>();
            if (target.definition().identifier() instanceof StaticTypeRef s) {
                visited.add(new ResolvedType.TypeKey("draft", s.name(), null));
            }
            collectDependencyTree(ctx, target.definition(), true, visited);

            Map<String, Set<String>> versionsByType = new HashMap<>();
            for (ResolvedType.TypeKey key : visited) {
                String tag = "draft".equals(key.kind()) ? "DRAFT" : "@" + key.version();
                versionsByType.computeIfAbsent(key.fullName(), k -> new HashSet<>()).add(tag);
            }

            Set<String> conflictingNames = new TreeSet<>();
            for (Map.Entry<String, Set<String>> e : versionsByType.entrySet()) {
                if (e.getValue().size() > 1) {
                    conflictingNames.add(e.getKey());
                }
            }
            for (String ignoredName : conflictingNames) {
                ctx.report("V6", target.targetType(), null, target.typePathPrefix());
            }
        }
    }

    private static void collectDependencyTree(
            CheckContext ctx,
            CompositeTypeDef entry,
            boolean fromDraft,
            Set<ResolvedType.TypeKey> visited
    ) {
        for (MemberTypeUsage usage : extractReferencedTypes(entry, "")) {
            ResolvedType resolved = ctx.resolveTypeRef(usage.typeRef(), fromDraft);
            if (resolved instanceof ResolvedType.StaticComposite sc
                    && ("draft".equals(sc.key().kind()) || "final".equals(sc.key().kind()))) {
                if (visited.add(sc.key())) {
                    collectDependencyTree(ctx, sc.definition(), sc.isDraft(), visited);
                }
            }
        }
    }

    private static List<MemberTypeUsage> extractReferencedTypes(
            CompositeTypeDef entry,
            String typePathPrefix
    ) {
        List<MemberTypeUsage> out = new ArrayList<>();
        MemberIndex index = MemberIndex.buildReadOnly(entry);

        for (MemberIndex.IndexedParam ip : index.firstParams()) {
            out.add(new MemberTypeUsage(
                    new DefMember.Param(ip.param().identifier().value()),
                    ip.param().type(),
                    CheckContext.joinPath(typePathPrefix, "params." + ip.rawIndex())
            ));
        }

        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            if (f.type() != null && !(f.type() instanceof DynamicFieldTypeRef)) {
                out.add(new MemberTypeUsage(
                        new DefMember.Field(f.identifier().value()),
                        f.type(),
                        CheckContext.joinPath(typePathPrefix, "fields." + ifld.rawIndex())
                ));
            }
        }

        List<CheckDef> typeChecks = entry.typeChecks();
        for (int ci = 0; ci < typeChecks.size(); ci++) {
            CheckDef chk = typeChecks.get(ci);
            if (chk.form() == CheckForm.EXPRESSION) {
                DefMember member = new DefMember.TypeCheck(ci + 1);
                String path = CheckContext.joinPath(typePathPrefix, "type_checks." + ci);
                collectTypeLiteralsFromExprText(chk.content(), member, path, out);
            }
        }

        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            String fid = f.identifier().value();
            int fi = ifld.rawIndex();
            List<CheckDef> fieldChecks = f.fieldChecks();
            for (int ci = 0; ci < fieldChecks.size(); ci++) {
                CheckDef chk = fieldChecks.get(ci);
                if (chk.form() == CheckForm.EXPRESSION) {
                    DefMember member = new DefMember.FieldCheck(fid, ci + 1);
                    String path = CheckContext.joinPath(
                            typePathPrefix,
                            "fields." + fi + ".field_checks." + ci
                    );
                    collectTypeLiteralsFromExprText(chk.content(), member, path, out);
                }
            }
        }

        return out;
    }

    private static void collectTypeLiteralsFromExprText(
            String exprText,
            DefMember member,
            String sourcePath,
            List<MemberTypeUsage> out
    ) {
        ExprNode ast;
        try {
            ast = ExpressionParser.parse(exprText);
        } catch (SyntaxException ex) {
            return;
        }
        walkExprForTypeLiterals(ast, member, sourcePath, out);
    }

    private static void walkExprForTypeLiterals(
            ExprNode node,
            DefMember member,
            String sourcePath,
            List<MemberTypeUsage> out
    ) {
        switch (node) {
            case ExprNode.OrExpr orExpr -> {
                for (ExprNode sub : orExpr.operands()) {
                    walkExprForTypeLiterals(sub, member, sourcePath, out);
                }
            }
            case ExprNode.AndExpr andExpr -> {
                for (ExprNode sub : andExpr.operands()) {
                    walkExprForTypeLiterals(sub, member, sourcePath, out);
                }
            }
            case ExprNode.NotExpr notExpr ->
                    walkExprForTypeLiterals(notExpr.operand(), member, sourcePath, out);
            case ExprNode.GroupExpr groupExpr ->
                    walkExprForTypeLiterals(groupExpr.inner(), member, sourcePath, out);
            case ExprNode.EmptyCondition ignored -> {
            }
            case ExprNode.BinaryCondition bin -> {
                if (bin.left() instanceof ValueNode.TypeValue tv) {
                    out.add(new MemberTypeUsage(member, tv.type(), sourcePath));
                }
                if (bin.right() instanceof ValueNode.TypeValue tv) {
                    out.add(new MemberTypeUsage(member, tv.type(), sourcePath));
                }
            }
        }
    }
}
