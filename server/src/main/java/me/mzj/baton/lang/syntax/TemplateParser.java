package me.mzj.baton.lang.syntax;

import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 定义句解析器与按字段名显示（规范三、1，三、2，能力 {@code syntax.template}、{@code syntax.template_display}）。
 */
public final class TemplateParser {

    private TemplateParser() {
    }

    public static Template parse(String sentence) {
        return parse(sentence, LexDelegate.DIRECT);
    }

    public static Template parse(String sentence, LexDelegate lex) {
        Objects.requireNonNull(lex, "lex");
        if (sentence == null
                || sentence.isEmpty()
                || ValueParser.hasLeadingOrTrailingUnicodeWhiteSpace(sentence)
                || LexChars.hasControlChar(sentence)) {
            throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "定义句为空、首尾含空白或含控制字符");
        }
        List<TemplatePart> parts = parseParts(sentence, true, lex);
        return new Template(parts);
    }

    public static String display(String sentence, Map<String, String> names) {
        return display(sentence, names, LexDelegate.DIRECT);
    }

    public static String display(String sentence, Map<String, String> names, LexDelegate lex) {
        Objects.requireNonNull(names, "names");
        Objects.requireNonNull(lex, "lex");
        Template parsed = lex.parseTemplate(sentence);
        return renderWithFieldNames(parsed.parts(), names);
    }

    private static List<TemplatePart> parseParts(String s, boolean allowFragment, LexDelegate lex) {
        List<TemplatePart> parts = new ArrayList<>();
        StringBuilder textBuf = new StringBuilder();
        int i = 0;

        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == SyntaxSymbols.LBRACE) {
                int close = s.indexOf(SyntaxSymbols.RBRACE, i + 1);
                if (close < 0 || close == i + 1) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "定义句槽位花括号未闭合或为空");
                }
                String rawSlot = s.substring(i + 1, close);
                Identifier slotId;
                try {
                    slotId = lex.parseIdentifier(rawSlot);
                } catch (LexException ex) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "定义句槽位不是合法字段标识符: " + rawSlot, ex);
                }
                flushText(textBuf, parts);
                parts.add(new TemplatePart.SlotPart(slotId.value()));
                i = close + 1;
            } else if (c == SyntaxSymbols.LBRACKET) {
                if (!allowFragment) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "定义句可选片段不能嵌套");
                }
                int close = s.indexOf(SyntaxSymbols.RBRACKET, i + 1);
                if (close < 0) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "定义句可选片段缺少右方括号");
                }
                String inner = s.substring(i + 1, close);
                int bar = inner.indexOf(SyntaxSymbols.PIPE);
                if (bar < 0 || inner.indexOf(SyntaxSymbols.PIPE, bar + 1) >= 0) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "可选片段内必须且只能包含一个竖线 '|'");
                }
                if (bar < 1
                        || bar + 1 >= inner.length()
                        || inner.charAt(bar - 1) != SyntaxSymbols.SPACE
                        || inner.charAt(bar + 1) != SyntaxSymbols.SPACE) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "可选片段竖线 '|' 两侧必须各留一个空格");
                }
                String fragRaw = inner.substring(0, bar - 1);
                String emptyRaw = inner.substring(bar + 2);
                if (fragRaw.isEmpty()
                        || emptyRaw.isEmpty()
                        || ValueParser.hasLeadingOrTrailingUnicodeWhiteSpace(fragRaw)
                        || ValueParser.hasLeadingOrTrailingUnicodeWhiteSpace(emptyRaw)) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "可选片段与为空时的写法不能为空且首尾不能留空白");
                }
                List<TemplatePart> fragParts = parseParts(fragRaw, false, lex);
                boolean hasSlot = false;
                for (TemplatePart fp : fragParts) {
                    if (fp instanceof TemplatePart.SlotPart) {
                        hasSlot = true;
                        break;
                    }
                }
                if (!hasSlot) {
                    throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "可选片段内至少需要包含一个槽位");
                }
                for (int k = 0; k < emptyRaw.length(); k++) {
                    if (SyntaxSymbols.isTemplateReservedChar(emptyRaw.charAt(k))) {
                        throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "为空时的写法中不能包含保留符号");
                    }
                }
                flushText(textBuf, parts);
                parts.add(new TemplatePart.FragmentPart(fragParts, emptyRaw));
                i = close + 1;
            } else if (SyntaxSymbols.isTemplateReservedChar(c)) {
                throw new SyntaxException(SyntaxErrorCode.TEMPLATE_INVALID, "定义句普通文字中不能包含未配对的保留符号: " + c);
            } else {
                textBuf.append(c);
                i++;
            }
        }
        flushText(textBuf, parts);
        return parts;
    }

    private static void flushText(StringBuilder textBuf, List<TemplatePart> parts) {
        if (!textBuf.isEmpty()) {
            parts.add(new TemplatePart.TextPart(textBuf.toString()));
            textBuf.setLength(0);
        }
    }

    private static String renderWithFieldNames(List<TemplatePart> parts, Map<String, String> names) {
        StringBuilder sb = new StringBuilder();
        for (TemplatePart part : parts) {
            switch (part) {
                case TemplatePart.TextPart tp -> sb.append(tp.text());
                case TemplatePart.SlotPart sp -> {
                    String displayName = names.get(sp.field());
                    if (displayName == null) {
                        throw new SyntaxException(
                                SyntaxErrorCode.SLOT_UNKNOWN,
                                "定义句槽位在字段名称表中不存在: " + sp.field()
                        );
                    }
                    sb.append(SyntaxSymbols.LBRACE).append(displayName).append(SyntaxSymbols.RBRACE);
                }
                case TemplatePart.FragmentPart fp -> sb.append(SyntaxSymbols.LBRACKET)
                        .append(renderWithFieldNames(fp.fragment(), names))
                        .append(SyntaxSymbols.TEMPLATE_FRAGMENT_SEP)
                        .append(fp.empty())
                        .append(SyntaxSymbols.RBRACKET);
            }
        }
        return sb.toString();
    }
}
