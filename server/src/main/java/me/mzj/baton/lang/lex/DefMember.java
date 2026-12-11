package me.mzj.baton.lang.lex;

/**
 * 定义位置中的成员部分（规范一、3）：字段、参数、类型校验n、字段校验n、定义句、传参。
 */
public sealed interface DefMember
        permits DefMember.Field,
                DefMember.Param,
                DefMember.TypeCheck,
                DefMember.FieldCheck,
                DefMember.Sentence,
                DefMember.Argument {

    String format();

    record Field(String field) implements DefMember {
        public Field {
            if (!LexChars.isIdentifier(field)) {
                throw new IllegalArgumentException("非法的字段标识符: " + field);
            }
        }

        @Override
        public String format() {
            return field;
        }
    }

    record Param(String param) implements DefMember {
        public Param {
            if (!LexChars.isIdentifier(param)) {
                throw new IllegalArgumentException("非法的参数标识符: " + param);
            }
        }

        @Override
        public String format() {
            return "$" + param;
        }
    }

    record TypeCheck(int ordinal) implements DefMember {
        public TypeCheck {
            if (ordinal < 1) {
                throw new IllegalArgumentException("类型校验序号必须 >= 1: " + ordinal);
            }
        }

        @Override
        public String format() {
            return "类型校验" + ordinal;
        }
    }

    record FieldCheck(String field, int ordinal) implements DefMember {
        public FieldCheck {
            if (!LexChars.isIdentifier(field)) {
                throw new IllegalArgumentException("非法的字段标识符: " + field);
            }
            if (ordinal < 1) {
                throw new IllegalArgumentException("字段校验序号必须 >= 1: " + ordinal);
            }
        }

        @Override
        public String format() {
            return field + "/字段校验" + ordinal;
        }
    }

    record Sentence() implements DefMember {
        public static final Sentence INSTANCE = new Sentence();

        @Override
        public String format() {
            return "定义句";
        }
    }

    record Argument(String field, String argument) implements DefMember {
        public Argument {
            if (!LexChars.isIdentifier(field)) {
                throw new IllegalArgumentException("非法的字段标识符: " + field);
            }
            if (!LexChars.isIdentifier(argument)) {
                throw new IllegalArgumentException("非法的传参参数标识符: " + argument);
            }
        }

        @Override
        public String format() {
            return field + "/传参$" + argument;
        }
    }
}
