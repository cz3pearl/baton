package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.ValueNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 类型定义的类型依赖提取（V2 的范围）：参数的类型、字段的类型、类型校验与字段校验表达式句法树中的类型字面量。
 * 动态类型和传参的值不算；表达式句法不合时跳过其中的字面量。
 * 供静态检查（S3、V6）、状态环检测，以及 2.4 的定稿顺序与 V2 锁定、2.5 的级联范围共用同一份。
 */
public final class TypeDependencies {

    /**
     * 定义中的一处类型引用及其出处。
     */
    public record TypeUsage(
            DefMember member,
            TypeRef typeRef,
            String sourcePath
    ) {
    }

    private TypeDependencies() {
    }

    /**
     * 提取 entry 中全部类型引用；{@code typePathPrefix} 为出处路径前缀（无前缀传空串）。
     */
    public static List<TypeUsage> extractReferencedTypes(
            CompositeTypeDef entry,
            String typePathPrefix
    ) {
        List<TypeUsage> out = new ArrayList<>();
        MemberIndex index = MemberIndex.buildReadOnly(entry);

        for (MemberIndex.IndexedParam ip : index.firstParams()) {
            out.add(new TypeUsage(
                    new DefMember.Param(ip.param().identifier().value()),
                    ip.param().type(),
                    CheckContext.joinPath(typePathPrefix, "params." + ip.rawIndex())
            ));
        }

        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            if (f.type() != null && !(f.type() instanceof DynamicFieldTypeRef)) {
                out.add(new TypeUsage(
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
            List<TypeUsage> out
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
            List<TypeUsage> out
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
                    out.add(new TypeUsage(member, tv.type(), sourcePath));
                }
                if (bin.right() instanceof ValueNode.TypeValue tv) {
                    out.add(new TypeUsage(member, tv.type(), sourcePath));
                }
            }
        }
    }
}
