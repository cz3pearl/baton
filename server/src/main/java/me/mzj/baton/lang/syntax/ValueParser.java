package me.mzj.baton.lang.syntax;

import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.TypeRef;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 值的边界扫描、种类识别与解析（规范一、2，一、5，三、1）。
 * <p>
 * 句法层仅根据首字符与结构边界确定值的种类和在原文中的起止区间，随后对下层词法委托发起单次解析调用，不做试探性回溯调用。
 */
public final class ValueParser {

    record ValueSpan(ValueNode node, int nextIndex) {
    }

    private ValueParser() {
    }

    public static ValueNode parseArgValue(String text) {
        return parseArgValue(text, LexDelegate.DIRECT);
    }

    public static ValueNode parseArgValue(String text, LexDelegate lex) {
        Objects.requireNonNull(lex, "lex");
        if (text == null || text.isEmpty() || hasLeadingOrTrailingUnicodeWhiteSpace(text)) {
            throw new SyntaxException(SyntaxErrorCode.ARG_VALUE_INVALID, "传参的值为空或首尾存在空白");
        }
        ValueSpan span = readValueAt(text, 0, lex, SyntaxErrorCode.ARG_VALUE_INVALID);
        if (span.nextIndex() != text.length()) {
            throw new SyntaxException(SyntaxErrorCode.ARG_VALUE_INVALID, "传参的值末尾存在多余内容");
        }
        return span.node();
    }

    static boolean hasLeadingOrTrailingUnicodeWhiteSpace(String s) {
        if (s.isEmpty()) {
            return false;
        }
        int firstCp = s.codePointAt(0);
        int lastCp = s.codePointBefore(s.length());
        return LexChars.isUnicodeWhiteSpace(firstCp) || LexChars.isUnicodeWhiteSpace(lastCp);
    }

    static ValueSpan readValueAt(String s, int start, LexDelegate lex, SyntaxErrorCode errorCode) {
        if (start >= s.length()) {
            throw new SyntaxException(errorCode, "缺少值");
        }
        char c = s.charAt(start);

        if (c == SyntaxSymbols.LBRACE) {
            return readBraceValue(s, start, lex, errorCode);
        }
        if (c == SyntaxSymbols.QUOTE) {
            return readQuotedValue(s, start, lex, errorCode);
        }
        if (s.startsWith(SyntaxSymbols.TYPE_PREFIX, start)) {
            return readTypeLiteral(s, start, lex, errorCode);
        }
        if (c == SyntaxSymbols.BOOL_TRUE_CHAR || c == SyntaxSymbols.BOOL_FALSE_CHAR) {
            return readBooleanLiteral(s, start, lex, errorCode);
        }
        if (c == SyntaxSymbols.MINUS || isAsciiDigit(c)) {
            return readNumericOrTemporalLiteral(s, start, lex, errorCode);
        }

        throw new SyntaxException(errorCode, "无法识别的值起始字符: " + c);
    }

    private static ValueSpan readBraceValue(String s, int start, LexDelegate lex, SyntaxErrorCode errorCode) {
        boolean inQuotes = false;
        int endBrace = -1;
        for (int j = start + 1; j < s.length(); j++) {
            char ch = s.charAt(j);
            if (ch == SyntaxSymbols.QUOTE) {
                inQuotes = !inQuotes;
            } else if (!inQuotes) {
                if (ch == SyntaxSymbols.LBRACE) {
                    throw new SyntaxException(errorCode, "花括号内不允许出现未加引号的嵌套 '{'");
                }
                if (ch == SyntaxSymbols.RBRACE) {
                    endBrace = j;
                    break;
                }
            }
        }
        if (endBrace < 0) {
            throw new SyntaxException(errorCode, "花括号或内部双引号未闭合");
        }
        int end = endBrace + 1;
        if (!SyntaxSymbols.isValueBoundary(s, end)) {
            throw new SyntaxException(errorCode, "右花括号后必须接空格、右括号或输入末尾");
        }
        String inner = s.substring(start + 1, endBrace);
        if (inner.isEmpty()) {
            throw new SyntaxException(errorCode, "花括号内容不能为空");
        }

        if (isSetCandidate(inner)) {
            String raw = s.substring(start, end);
            LiteralValue val = parseLiteralOrThrow(lex, LiteralKind.SET, raw, errorCode);
            return new ValueSpan(new ValueNode.LiteralNode(LiteralKind.SET, val), end);
        }

        // 名字路径：{field(.sub)*} 或 {$param(.sub)*}；含 '/'（如 {def/core/text}）既不是合法名字也不是合法集合
        if (inner.indexOf(SyntaxSymbols.SLASH) >= 0) {
            throw new SyntaxException(errorCode, "花括号内不能写类型字面量或斜杠");
        }
        String[] rawSegments = inner.split("\\.", -1);
        List<String> segments = new ArrayList<>(rawSegments.length);
        for (int idx = 0; idx < rawSegments.length; idx++) {
            String seg = rawSegments[idx];
            if (seg.isEmpty()) {
                throw new SyntaxException(errorCode, "名字路径段不能为空");
            }
            if (idx == 0 && seg.charAt(0) == SyntaxSymbols.DOLLAR) {
                String paramIdent = seg.substring(1);
                if (paramIdent.isEmpty()) {
                    throw new SyntaxException(errorCode, "参数名缺少标识符");
                }
                Identifier id = parseIdentifierOrThrow(lex, paramIdent, errorCode);
                segments.add(SyntaxSymbols.DOLLAR_STR + id.value());
            } else {
                Identifier id = parseIdentifierOrThrow(lex, seg, errorCode);
                segments.add(id.value());
            }
        }
        return new ValueSpan(new ValueNode.NameValue(segments), end);
    }

    private static boolean isSetCandidate(String inner) {
        char first = inner.charAt(0);
        return inner.indexOf(SyntaxSymbols.COMMA) >= 0
                || inner.indexOf(SyntaxSymbols.QUOTE) >= 0
                || isAsciiDigit(first)
                || first == SyntaxSymbols.MINUS
                || first == SyntaxSymbols.BOOL_TRUE_CHAR
                || first == SyntaxSymbols.BOOL_FALSE_CHAR;
    }

    private static ValueSpan readQuotedValue(String s, int start, LexDelegate lex, SyntaxErrorCode errorCode) {
        int closeQuote = s.indexOf(SyntaxSymbols.QUOTE, start + 1);
        if (closeQuote < 0) {
            throw new SyntaxException(errorCode, "文本或相对时间事件缺少闭合双引号");
        }
        int afterQuote = closeQuote + 1;
        if (s.startsWith(SyntaxSymbols.REL_BEFORE_SEP, afterQuote)
                || s.startsWith(SyntaxSymbols.REL_AFTER_SEP, afterQuote)) {
            int amountStart = afterQuote + 3;
            if (amountStart >= s.length() || isDelimiter(s.charAt(amountStart))) {
                throw new SyntaxException(errorCode, "相对时间缺少数量");
            }
            int amountEnd = scanToDelimiter(s, amountStart);
            if (amountEnd >= s.length() || s.charAt(amountEnd) != SyntaxSymbols.SPACE) {
                throw new SyntaxException(errorCode, "相对时间缺少单位");
            }
            int unitStart = amountEnd + 1;
            if (unitStart >= s.length() || isDelimiter(s.charAt(unitStart))) {
                throw new SyntaxException(errorCode, "相对时间单位前存在多余空格或缺少单位");
            }
            int unitEnd = scanToDelimiter(s, unitStart);
            String slice = s.substring(start, unitEnd);
            LiteralValue val = parseLiteralOrThrow(lex, LiteralKind.RELATIVE_TIME, slice, errorCode);
            return new ValueSpan(new ValueNode.LiteralNode(LiteralKind.RELATIVE_TIME, val), unitEnd);
        }

        if (!SyntaxSymbols.isValueBoundary(s, afterQuote)) {
            throw new SyntaxException(errorCode, "文本字面量闭合引号后必须接空格、右括号或输入末尾");
        }
        String slice = s.substring(start, afterQuote);
        LiteralValue val = parseLiteralOrThrow(lex, LiteralKind.TEXT, slice, errorCode);
        return new ValueSpan(new ValueNode.LiteralNode(LiteralKind.TEXT, val), afterQuote);
    }

    private static ValueSpan readTypeLiteral(String s, int start, LexDelegate lex, SyntaxErrorCode errorCode) {
        int end = scanToDelimiter(s, start);
        String slice = s.substring(start, end);
        TypeRef ref;
        try {
            ref = lex.parseTypeRef(slice);
        } catch (LexException ex) {
            throw new SyntaxException(errorCode, "类型字面量不合法: " + slice, ex);
        }
        if (ref instanceof DynamicFieldTypeRef) {
            throw new SyntaxException(errorCode, "类型字面量不能是动态类型路径: " + slice);
        }
        return new ValueSpan(new ValueNode.TypeValue(ref), end);
    }

    private static ValueSpan readBooleanLiteral(String s, int start, LexDelegate lex, SyntaxErrorCode errorCode) {
        int end = scanToDelimiter(s, start);
        String slice = s.substring(start, end);
        LiteralValue val = parseLiteralOrThrow(lex, LiteralKind.BOOLEAN, slice, errorCode);
        return new ValueSpan(new ValueNode.LiteralNode(LiteralKind.BOOLEAN, val), end);
    }

    private static ValueSpan readNumericOrTemporalLiteral(
            String s,
            int start,
            LexDelegate lex,
            SyntaxErrorCode errorCode
    ) {
        char first = s.charAt(start);
        int t1End = scanToDelimiter(s, start);
        String tok1 = s.substring(start, t1End);

        // 日期起头（首字符为半角数字且首字符之后含 '-'）：时点或时间段
        if (first != SyntaxSymbols.MINUS && tok1.indexOf(SyntaxSymbols.MINUS, 1) > 0) {
            if (tok1.indexOf(SyntaxSymbols.TILDE) >= 0) {
                throw new SyntaxException(errorCode, "时间段 '~' 两侧必须各留一个空格");
            }
            int cur = consumeOptionalTimeToken(s, t1End);
            if (s.startsWith(SyntaxSymbols.TIME_SPAN_SEP, cur)) {
                int rhsStart = cur + SyntaxSymbols.TIME_SPAN_SEP.length();
                if (rhsStart >= s.length() || isDelimiter(s.charAt(rhsStart))) {
                    throw new SyntaxException(errorCode, "时间段 '~' 后缺少结束时点或存在多余空格");
                }
                int rhsDateEnd = scanToDelimiter(s, rhsStart);
                cur = consumeOptionalTimeToken(s, rhsDateEnd);
                String slice = s.substring(start, cur);
                LiteralValue val = parseLiteralOrThrow(lex, LiteralKind.TIME_SPAN, slice, errorCode);
                return new ValueSpan(new ValueNode.LiteralNode(LiteralKind.TIME_SPAN, val), cur);
            }
            String slice = s.substring(start, cur);
            LiteralValue val = parseLiteralOrThrow(lex, LiteralKind.TIME_POINT, slice, errorCode);
            return new ValueSpan(new ValueNode.LiteralNode(LiteralKind.TIME_POINT, val), cur);
        }

        LiteralValue val = parseLiteralOrThrow(lex, LiteralKind.NUMBER, tok1, errorCode);
        return new ValueSpan(new ValueNode.LiteralNode(LiteralKind.NUMBER, val), t1End);
    }

    private static int consumeOptionalTimeToken(String s, int afterDate) {
        if (afterDate < s.length()
                && s.charAt(afterDate) == SyntaxSymbols.SPACE
                && afterDate + 1 < s.length()
                && !isDelimiter(s.charAt(afterDate + 1))) {
            int nextEnd = scanToDelimiter(s, afterDate + 1);
            String candidate = s.substring(afterDate + 1, nextEnd);
            if (candidate.indexOf(SyntaxSymbols.COLON) >= 0) {
                return nextEnd;
            }
        }
        return afterDate;
    }

    private static Identifier parseIdentifierOrThrow(LexDelegate lex, String raw, SyntaxErrorCode errorCode) {
        try {
            return lex.parseIdentifier(raw);
        } catch (LexException ex) {
            throw new SyntaxException(errorCode, "标识符不合法: " + raw, ex);
        }
    }

    private static LiteralValue parseLiteralOrThrow(
            LexDelegate lex,
            LiteralKind kind,
            String slice,
            SyntaxErrorCode errorCode
    ) {
        try {
            return lex.parseLiteral(kind, slice);
        } catch (LexException ex) {
            throw new SyntaxException(errorCode, "字面量不合法 (" + kind.wireName() + "): " + slice, ex);
        }
    }

    private static int scanToDelimiter(String s, int from) {
        int j = from;
        while (j < s.length() && !isDelimiter(s.charAt(j))) {
            j++;
        }
        return j;
    }

    private static boolean isDelimiter(char c) {
        return c == SyntaxSymbols.SPACE || c == SyntaxSymbols.RPAREN;
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
