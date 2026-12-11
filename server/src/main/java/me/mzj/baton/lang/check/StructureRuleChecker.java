package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ListSpec;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.Template;
import me.mzj.baton.lang.syntax.TemplateParser;
import me.mzj.baton.lang.syntax.TemplatePart;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构规则与类型名解析检查器（计划 1.5）：
 * 负责 S1、S5、S6、S9、S15、S19 与成员类型的 V3。
 */
final class StructureRuleChecker {

    static final Pattern BRACED_NAME_IN_TEXT = Pattern.compile("\\{([^{}]*)\\}");
    static final Pattern VALID_NAME_PATH = Pattern.compile("\\$?[a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*)*");

    private record SlotOccurrence(String slotId, Integer fragmentIndex) {
    }

    private StructureRuleChecker() {
    }

    /**
     * 检查参数与字段类型的 S19 和 V3，并将类型不合法的字段/参数标记进 {@link MemberIndex}。
     */
    static void checkMemberTypes(
            CheckContext ctx,
            MemberIndex index,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        for (MemberIndex.IndexedParam ip : index.firstParams()) {
            ParamDef p = ip.param();
            String pid = p.identifier().value();
            String paramPath = CheckContext.joinPath(typePathPrefix, "params." + ip.rawIndex());
            TypeRef ty = p.type();
            if (ty instanceof BuiltinTypeRef b && CheckContext.isParamForbiddenBuiltin(b.name())) {
                ctx.report("S19", targetType, new DefMember.Param(pid), paramPath);
                index.markBadTypeParam(p);
            } else if (ctx.resolveTypeRef(ty, true) == ResolvedType.Indeterminate.INSTANCE) {
                ctx.report("V3", targetType, new DefMember.Param(pid), paramPath);
                index.markBadTypeParam(p);
            }
        }

        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            String fid = f.identifier().value();
            String fieldPath = CheckContext.joinPath(typePathPrefix, "fields." + ifld.rawIndex());
            TypeRef ty = f.type();

            if (ty instanceof BuiltinTypeRef b
                    && CheckContext.isDefDataType(b.name())
                    && f.quantity() != Quantity.REQUIRED) {
                ctx.report("S19", targetType, new DefMember.Field(fid), fieldPath);
            }

            if (ty != null && !(ty instanceof DynamicFieldTypeRef)) {
                if (ty instanceof BuiltinTypeRef b && CheckContext.isFieldForbiddenBuiltin(b.name())) {
                    ctx.report("S19", targetType, new DefMember.Field(fid), fieldPath);
                    index.markBadTypeField(f);
                } else if (ctx.resolveTypeRef(ty, true) == ResolvedType.Indeterminate.INSTANCE) {
                    ctx.report("V3", targetType, new DefMember.Field(fid), fieldPath);
                    index.markBadTypeField(f);
                }
            }
        }
    }

    /**
     * 检查存活字段的描述（S5）、列表规格（S6）与引用目标（S9）。
     */
    static void checkFieldBasics(
            CheckContext ctx,
            MemberIndex index,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            int fi = ifld.rawIndex();
            String fid = f.identifier().value();
            DefMember fieldMember = new DefMember.Field(fid);
            String fieldPath = CheckContext.joinPath(typePathPrefix, "fields." + fi);

            boolean needsDescription = f.refTarget() != null
                    || f.type() instanceof DynamicFieldTypeRef
                    || (f.type() instanceof BuiltinTypeRef b
                        && (CheckContext.isBuiltinValueOrTypeRef(b.name()) || CheckContext.isDefDataType(b.name())));
            if (needsDescription && f.description() == null && !index.isBadTypeField(f)) {
                ctx.report("S5", targetType, fieldMember, fieldPath);
            }

            ListSpec ls = f.listSpec();
            if (ls != null && ls.maxItems() != null
                    && (ls.maxItems() < ls.minItems() || ls.maxItems() < 1)) {
                ctx.report("S6", targetType, fieldMember, fieldPath);
            }

            RefTarget rt = f.refTarget();
            if (rt != null) {
                boolean ok;
                if (rt.param()) {
                    MemberIndex.IndexedParam targetParam = index.findParam(rt.identifier().value());
                    ok = targetParam != null && targetParam.param().quantity() == Quantity.LIST;
                } else {
                    MemberIndex.IndexedField targetField = index.findField(rt.identifier().value());
                    ok = targetField != null
                            && targetField.rawIndex() < fi
                            && targetField.field().quantity() == Quantity.LIST;
                }
                if (!ok) {
                    ctx.report("S9", targetType, fieldMember, fieldPath);
                }
            }
        }
    }

    /**
     * 检查定义句（S1）。
     */
    static void checkSentence(
            CheckContext ctx,
            CompositeTypeDef typeDef,
            MemberIndex index,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        String sentencePath = CheckContext.joinPath(typePathPrefix, "sentence");
        Template parsed;
        try {
            parsed = TemplateParser.parse(typeDef.sentence());
        } catch (SyntaxException ex) {
            ctx.report("S1", targetType, DefMember.Sentence.INSTANCE, sentencePath);
            return;
        }

        List<SlotOccurrence> slots = new ArrayList<>();
        List<TemplatePart> parts = parsed.parts();
        for (int k = 0; k < parts.size(); k++) {
            TemplatePart part = parts.get(k);
            if (part instanceof TemplatePart.SlotPart sp) {
                slots.add(new SlotOccurrence(sp.field(), null));
            } else if (part instanceof TemplatePart.FragmentPart fp) {
                for (TemplatePart sub : fp.fragment()) {
                    if (sub instanceof TemplatePart.SlotPart sp) {
                        slots.add(new SlotOccurrence(sp.field(), k));
                    }
                }
            }
        }

        for (SlotOccurrence occ : slots) {
            if (index.findField(occ.slotId()) == null) {
                ctx.report("S1", targetType, DefMember.Sentence.INSTANCE, sentencePath);
            }
        }

        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            String fid = f.identifier().value();
            List<Integer> occFragments = new ArrayList<>();
            for (SlotOccurrence occ : slots) {
                if (fid.equals(occ.slotId())) {
                    occFragments.add(occ.fragmentIndex());
                }
            }
            String fieldPath = CheckContext.joinPath(typePathPrefix, "fields." + ifld.rawIndex());
            if (occFragments.size() != 1) {
                ctx.report("S1", targetType, new DefMember.Field(fid), fieldPath);
            } else if (canBeEmptyInSentence(f) && occFragments.get(0) == null) {
                ctx.report("S1", targetType, new DefMember.Field(fid), fieldPath);
            }
        }

        for (TemplatePart part : parts) {
            if (part instanceof TemplatePart.FragmentPart fp) {
                List<String> fragSlots = new ArrayList<>();
                boolean allKnown = true;
                for (TemplatePart sub : fp.fragment()) {
                    if (sub instanceof TemplatePart.SlotPart sp) {
                        fragSlots.add(sp.field());
                        if (index.findField(sp.field()) == null) {
                            allKnown = false;
                        }
                    }
                }
                if (allKnown) {
                    int emptyableCount = 0;
                    for (String sid : fragSlots) {
                        if (canBeEmptyInSentence(index.findField(sid).field())) {
                            emptyableCount++;
                        }
                    }
                    if (emptyableCount != 1) {
                        ctx.report("S1", targetType, DefMember.Sentence.INSTANCE, sentencePath);
                    }
                }
            }
        }
    }

    private static boolean canBeEmptyInSentence(FieldDef f) {
        return f.quantity() == Quantity.OPTIONAL
                || (f.quantity() == Quantity.LIST && f.listSpec() != null && f.listSpec().minItems() == 0);
    }

    /**
     * 检查依据参数是否均被用到（S15）。
     */
    static void checkParamsUsed(
            CheckContext ctx,
            CompositeTypeDef typeDef,
            MemberIndex index,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        Set<String> usedRoots = new HashSet<>();
        for (FieldDef f : typeDef.fields()) {
            if (f.refTarget() != null) {
                usedRoots.add(f.refTarget().format());
            }
            for (ArgumentDef arg : f.arguments()) {
                collectUsedRootsFromArgValue(arg.value(), usedRoots);
            }
            for (CheckDef chk : f.fieldChecks()) {
                collectUsedRootsFromCheck(chk, usedRoots);
            }
        }
        for (CheckDef chk : typeDef.typeChecks()) {
            collectUsedRootsFromCheck(chk, usedRoots);
        }

        for (MemberIndex.IndexedParam ip : index.firstParams()) {
            String pid = ip.param().identifier().value();
            if (!usedRoots.contains("$" + pid)) {
                ctx.report(
                        "S15",
                        targetType,
                        new DefMember.Param(pid),
                        CheckContext.joinPath(typePathPrefix, "params." + ip.rawIndex())
                );
            }
        }
    }

    private static void collectUsedRootsFromArgValue(String rawValue, Set<String> out) {
        try {
            ValueNode ast = ValueParser.parseArgValue(rawValue);
            if (ast instanceof ValueNode.NameValue nv) {
                out.add(nv.segments().get(0));
            }
        } catch (SyntaxException ex) {
            collectFallbackBracedNames(rawValue, out);
        }
    }

    private static void collectUsedRootsFromCheck(CheckDef chk, Set<String> out) {
        if (chk.form() == CheckForm.EXPRESSION) {
            try {
                ExprNode ast = ExpressionParser.parse(chk.content());
                collectNamesFromExprAst(ast, out);
            } catch (SyntaxException ex) {
                collectFallbackBracedNames(chk.content(), out);
            }
        } else if (chk.form() == CheckForm.NATURAL) {
            Matcher m = BRACED_NAME_IN_TEXT.matcher(chk.content());
            while (m.find()) {
                String inner = m.group(1);
                if (inner.startsWith("$")) {
                    int dot = inner.indexOf('.');
                    String head = dot >= 0 ? inner.substring(1, dot) : inner.substring(1);
                    out.add("$" + head);
                }
            }
        }
    }

    private static void collectNamesFromExprAst(ExprNode node, Set<String> out) {
        switch (node) {
            case ExprNode.OrExpr orExpr -> {
                for (ExprNode sub : orExpr.operands()) {
                    collectNamesFromExprAst(sub, out);
                }
            }
            case ExprNode.AndExpr andExpr -> {
                for (ExprNode sub : andExpr.operands()) {
                    collectNamesFromExprAst(sub, out);
                }
            }
            case ExprNode.NotExpr notExpr -> collectNamesFromExprAst(notExpr.operand(), out);
            case ExprNode.GroupExpr groupExpr -> collectNamesFromExprAst(groupExpr.inner(), out);
            case ExprNode.EmptyCondition emptyCond -> out.add(emptyCond.operand().segments().get(0));
            case ExprNode.BinaryCondition bin -> {
                if (bin.left() instanceof ValueNode.NameValue nv) {
                    out.add(nv.segments().get(0));
                }
                if (bin.right() instanceof ValueNode.NameValue nv) {
                    out.add(nv.segments().get(0));
                }
            }
        }
    }

    private static void collectFallbackBracedNames(String rawText, Set<String> out) {
        Matcher m = BRACED_NAME_IN_TEXT.matcher(rawText);
        while (m.find()) {
            String inner = m.group(1);
            if (VALID_NAME_PATH.matcher(inner).matches()) {
                int dot = inner.indexOf('.');
                out.add(dot >= 0 ? inner.substring(0, dot) : inner);
            }
        }
    }
}
