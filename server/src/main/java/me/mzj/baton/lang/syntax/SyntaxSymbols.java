package me.mzj.baton.lang.syntax;

import java.util.List;
import java.util.Optional;

/**
 * 句法层唯一写法的符号、关键字与空格分隔符常量（解析与生成共用，对应规范三、1）。
 */
public final class SyntaxSymbols {

    public static final char SPACE = ' ';
    public static final String SPACE_STR = " ";

    public static final char LPAREN = '(';
    public static final char RPAREN = ')';
    public static final char LBRACE = '{';
    public static final char RBRACE = '}';
    public static final char LBRACKET = '[';
    public static final char RBRACKET = ']';
    public static final char PIPE = '|';

    public static final char DOT = '.';
    public static final String DOT_STR = ".";
    public static final char DOLLAR = '$';
    public static final String DOLLAR_STR = "$";
    public static final char QUOTE = '"';
    public static final char COMMA = ',';
    public static final char COLON = ':';
    public static final char TILDE = '~';
    public static final char MINUS = '-';
    public static final char SLASH = '/';

    public static final String TYPE_PREFIX = "def/";
    public static final char BOOL_TRUE_CHAR = '是';
    public static final char BOOL_FALSE_CHAR = '否';
    public static final String REL_BEFORE_SEP = " 前 ";
    public static final String REL_AFTER_SEP = " 后 ";
    public static final String TIME_SPAN_SEP = " ~ ";

    public static final String NOT = "非";
    public static final String AND = "且";
    public static final String OR = "或";
    public static final String NOT_PREFIX = "非 ";
    public static final String AND_SEP = " 且 ";
    public static final String OR_SEP = " 或 ";

    public static final String TEMPLATE_FRAGMENT_SEP = " | ";

    /**
     * 表达式分词关键字列表（较长前缀在先，匹配时同时核对词尾边界）。
     */
    public static final List<String> EXPRESSION_KEYWORDS = List.of(
            EmptyOp.IS_NOT_EMPTY.symbol(),
            EmptyOp.IS_EMPTY.symbol(),
            BinaryOp.NOT_IN.symbol(),
            BinaryOp.NE.symbol(),
            BinaryOp.GTE.symbol(),
            BinaryOp.LTE.symbol(),
            BinaryOp.IN.symbol(),
            BinaryOp.EQ.symbol(),
            NOT,
            AND,
            OR
    );

    private SyntaxSymbols() {
    }

    public static boolean isTemplateReservedChar(char c) {
        return c == LBRACE || c == RBRACE || c == LBRACKET || c == RBRACKET || c == PIPE;
    }

    public static boolean isValueBoundary(String s, int index) {
        return index == s.length() || s.charAt(index) == SPACE || s.charAt(index) == RPAREN;
    }

    /**
     * 六种二元比较与集合运算（规范三、1，均可作为字段校验简写的前缀运算词）。
     */
    public enum BinaryOp {
        NOT_IN("不属于"),
        NE("不等于"),
        GTE("不低于"),
        LTE("不高于"),
        IN("属于"),
        EQ("等于");

        private final String symbol;

        BinaryOp(String symbol) {
            this.symbol = symbol;
        }

        public String symbol() {
            return symbol;
        }

        public static Optional<BinaryOp> fromSymbol(String symbol) {
            if (symbol == null) {
                return Optional.empty();
            }
            for (BinaryOp op : values()) {
                if (op.symbol.equals(symbol)) {
                    return Optional.of(op);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * 为空与不为空单目运算（规范三、1，只用于名字，无简写）。
     */
    public enum EmptyOp {
        IS_NOT_EMPTY("不为空"),
        IS_EMPTY("为空");

        private final String symbol;

        EmptyOp(String symbol) {
            this.symbol = symbol;
        }

        public String symbol() {
            return symbol;
        }

        public static Optional<EmptyOp> fromSymbol(String symbol) {
            if (symbol == null) {
                return Optional.empty();
            }
            for (EmptyOp op : values()) {
                if (op.symbol.equals(symbol)) {
                    return Optional.of(op);
                }
            }
            return Optional.empty();
        }
    }
}
