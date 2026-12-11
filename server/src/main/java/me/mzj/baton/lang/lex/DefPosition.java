package me.mzj.baton.lang.lex;

import java.util.Objects;

/**
 * 定义位置：类型名 或 类型名#成员（规范一、3，能力 lex.def_position）。
 */
public record DefPosition(DefTargetType type, DefMember member) {

    public DefPosition {
        Objects.requireNonNull(type, "type");
    }

    public static DefPosition parse(String input) {
        if (input == null || input.isEmpty()) {
            throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "定义位置为空");
        }
        int hash = input.indexOf('#');
        if (hash >= 0 && input.indexOf('#', hash + 1) >= 0) {
            throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "定义位置最多只能有一个 #");
        }
        String typePart = hash < 0 ? input : input.substring(0, hash);
        DefTargetType targetType;
        if (typePart.startsWith("dyn/")) {
            targetType = DynamicIdentityTypeRef.parse(typePart, LexErrorCode.DEF_POSITION_INVALID);
        } else if (typePart.startsWith("def/")) {
            targetType = LexChars.parseDefTypeName(typePart, LexErrorCode.DEF_POSITION_INVALID);
        } else {
            throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "定义位置的类型部分须以 def/ 或 dyn/ 开头");
        }

        if (hash < 0) {
            return new DefPosition(targetType, null);
        }
        String memberPart = input.substring(hash + 1);
        return new DefPosition(targetType, parseMember(memberPart));
    }

    private static DefMember parseMember(String memberPart) {
        if (memberPart.isEmpty()) {
            throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "# 后成员为空");
        }
        if (memberPart.startsWith("$")) {
            String param = memberPart.substring(1);
            if (!LexChars.isIdentifier(param)) {
                throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "参数标识符不合法");
            }
            return new DefMember.Param(param);
        }
        if ("定义句".equals(memberPart)) {
            return DefMember.Sentence.INSTANCE;
        }
        if (memberPart.startsWith("类型校验")) {
            int ordinal = LexChars.parsePositiveInt(
                    memberPart.substring("类型校验".length()),
                    LexErrorCode.DEF_POSITION_INVALID
            );
            return new DefMember.TypeCheck(ordinal);
        }
        int slash = memberPart.indexOf('/');
        if (slash >= 0) {
            if (memberPart.indexOf('/', slash + 1) >= 0) {
                throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "成员中斜杠层级过多");
            }
            String field = memberPart.substring(0, slash);
            if (!LexChars.isIdentifier(field)) {
                throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "成员中的字段标识符不合法");
            }
            String sub = memberPart.substring(slash + 1);
            if (sub.startsWith("传参$")) {
                String arg = sub.substring("传参$".length());
                if (!LexChars.isIdentifier(arg)) {
                    throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "传参的参数标识符不合法");
                }
                return new DefMember.Argument(field, arg);
            }
            if (sub.startsWith("字段校验")) {
                int ordinal = LexChars.parsePositiveInt(
                        sub.substring("字段校验".length()),
                        LexErrorCode.DEF_POSITION_INVALID
                );
                return new DefMember.FieldCheck(field, ordinal);
            }
            throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "不支持的子成员写法");
        }
        if (!LexChars.isIdentifier(memberPart)) {
            throw new LexException(LexErrorCode.DEF_POSITION_INVALID, "字段标识符不合法");
        }
        return new DefMember.Field(memberPart);
    }

    public String format() {
        return member == null ? type.format() : type.format() + "#" + member.format();
    }
}
