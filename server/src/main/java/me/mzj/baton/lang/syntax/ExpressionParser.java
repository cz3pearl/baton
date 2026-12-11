package me.mzj.baton.lang.syntax;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 表达式解析器（规范三、1，三、2，能力 {@code syntax.expression}）：
 * <ul>
 *   <li>唯一空格写法校验（左括号后不留空、右括号前不留空、其余相邻词间必须恰好一个半角空格）；</li>
 *   <li>优先级：先算“非”，再算“且”，最后算“或”；</li>
 *   <li>不加括号连写的同级“且”或“或”合并为单个结点；括号原样保留为 {@link ExprNode.GroupExpr}。</li>
 * </ul>
 */
public final class ExpressionParser {

    private enum TokenKind {
        LPAREN,
        RPAREN,
        KEYWORD,
        VALUE
    }

    private record Token(TokenKind kind, String keyword, ValueNode value) {
        static Token lparen() {
            return new Token(TokenKind.LPAREN, "(", null);
        }

        static Token rparen() {
            return new Token(TokenKind.RPAREN, ")", null);
        }

        static Token keyword(String kw) {
            return new Token(TokenKind.KEYWORD, kw, null);
        }

        static Token value(ValueNode val) {
            return new Token(TokenKind.VALUE, null, val);
        }
    }

    private ExpressionParser() {
    }

    public static ExprNode parse(String text) {
        return parse(text, LexDelegate.DIRECT);
    }

    public static ExprNode parse(String text, LexDelegate lex) {
        Objects.requireNonNull(lex, "lex");
        if (text == null || text.isEmpty()) {
            throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "表达式不能为空");
        }
        List<Token> tokens = tokenize(text, lex);
        Cursor cursor = new Cursor(tokens);
        ExprNode expr = cursor.parseOr();
        if (!cursor.atEnd()) {
            throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "表达式末尾存在无法解析的多余词");
        }
        return expr;
    }

    private static List<Token> tokenize(String s, LexDelegate lex) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == SyntaxSymbols.SPACE) {
                throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "表达式出现多余空格或前导空格");
            }
            if (c == SyntaxSymbols.LPAREN) {
                tokens.add(Token.lparen());
                i++;
            } else if (c == SyntaxSymbols.RPAREN) {
                tokens.add(Token.rparen());
                i++;
            } else {
                String matchedKeyword = matchKeywordAt(s, i);
                if (matchedKeyword != null) {
                    tokens.add(Token.keyword(matchedKeyword));
                    i += matchedKeyword.length();
                } else {
                    ValueParser.ValueSpan span = ValueParser.readValueAt(
                            s,
                            i,
                            lex,
                            SyntaxErrorCode.EXPRESSION_INVALID
                    );
                    tokens.add(Token.value(span.node()));
                    i = span.nextIndex();
                }
            }

            if (i < s.length()) {
                TokenKind prevKind = tokens.get(tokens.size() - 1).kind();
                if (prevKind == TokenKind.LPAREN) {
                    // 左括号之后不留空格；若原文紧跟空格，下一轮循环开头立即报错
                    continue;
                }
                if (s.charAt(i) == SyntaxSymbols.RPAREN) {
                    // 右括号之前不留空格
                    continue;
                }
                if (s.charAt(i) != SyntaxSymbols.SPACE) {
                    throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "相邻词之间缺少单个半角空格");
                }
                i++;
                if (i == s.length()
                        || s.charAt(i) == SyntaxSymbols.SPACE
                        || s.charAt(i) == SyntaxSymbols.RPAREN) {
                    throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "词后存在尾随空格、连续空格或右括号前空格");
                }
            }
        }
        return tokens;
    }

    private static String matchKeywordAt(String s, int index) {
        for (String kw : SyntaxSymbols.EXPRESSION_KEYWORDS) {
            if (s.startsWith(kw, index) && SyntaxSymbols.isValueBoundary(s, index + kw.length())) {
                return kw;
            }
        }
        return null;
    }

    private static final class Cursor {
        private final List<Token> tokens;
        private int pos = 0;

        private Cursor(List<Token> tokens) {
            this.tokens = tokens;
        }

        private boolean atEnd() {
            return pos >= tokens.size();
        }

        private boolean peekKind(TokenKind kind) {
            return pos < tokens.size() && tokens.get(pos).kind() == kind;
        }

        private boolean peekKeyword(String kw) {
            return pos < tokens.size()
                    && tokens.get(pos).kind() == TokenKind.KEYWORD
                    && kw.equals(tokens.get(pos).keyword());
        }

        private Token take() {
            return tokens.get(pos++);
        }

        private ExprNode parseOr() {
            List<ExprNode> items = new ArrayList<>();
            items.add(parseAnd());
            while (peekKeyword(SyntaxSymbols.OR)) {
                take();
                items.add(parseAnd());
            }
            return items.size() == 1 ? items.get(0) : new ExprNode.OrExpr(items);
        }

        private ExprNode parseAnd() {
            List<ExprNode> items = new ArrayList<>();
            items.add(parseNot());
            while (peekKeyword(SyntaxSymbols.AND)) {
                take();
                items.add(parseNot());
            }
            return items.size() == 1 ? items.get(0) : new ExprNode.AndExpr(items);
        }

        private ExprNode parseNot() {
            if (peekKeyword(SyntaxSymbols.NOT)) {
                take();
                return new ExprNode.NotExpr(parseNot());
            }
            if (peekKind(TokenKind.LPAREN)) {
                take();
                ExprNode inner = parseOr();
                if (!peekKind(TokenKind.RPAREN)) {
                    throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "括号未闭合");
                }
                take();
                return new ExprNode.GroupExpr(inner);
            }
            return parseCondition();
        }

        private ExprNode parseCondition() {
            if (!peekKind(TokenKind.VALUE)) {
                throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "条件缺少左值");
            }
            ValueNode left = take().value();
            if (!peekKind(TokenKind.KEYWORD)) {
                throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "条件缺少运算词");
            }
            String opText = take().keyword();

            Optional<SyntaxSymbols.EmptyOp> emptyOp = SyntaxSymbols.EmptyOp.fromSymbol(opText);
            if (emptyOp.isPresent()) {
                if (!(left instanceof ValueNode.NameValue nameValue)) {
                    throw new SyntaxException(
                            SyntaxErrorCode.EXPRESSION_INVALID,
                            opText + " 只能用于名字，不能用于字面量"
                    );
                }
                return new ExprNode.EmptyCondition(emptyOp.get(), nameValue);
            }

            Optional<SyntaxSymbols.BinaryOp> binaryOp = SyntaxSymbols.BinaryOp.fromSymbol(opText);
            if (binaryOp.isPresent()) {
                if (!peekKind(TokenKind.VALUE)) {
                    throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "二元条件缺少右值");
                }
                ValueNode right = take().value();
                return new ExprNode.BinaryCondition(binaryOp.get(), left, right);
            }

            throw new SyntaxException(SyntaxErrorCode.EXPRESSION_INVALID, "条件位置出现非法关键字: " + opText);
        }
    }
}
