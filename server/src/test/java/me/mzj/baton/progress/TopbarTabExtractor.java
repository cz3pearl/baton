package me.mzj.baton.progress;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * T2 顶栏页签提取器：无第三方 HTML 库，按白名单字符级扫描提取 web/index.html 顶栏 data-tab 集合。
 */
public final class TopbarTabExtractor {

    private static final String INDEX_HTML_REL = "web/index.html";

    private static final Set<String> VOID_ELEMENTS = Set.of(
            "area", "base", "br", "col", "embed", "hr", "img",
            "input", "link", "meta", "param", "source", "track", "wbr"
    );

    private TopbarTabExtractor() {
    }

    public sealed interface ExtractResult permits ExtractResult.Ok, ExtractResult.Failed {
        record Ok(Set<String> tabs) implements ExtractResult {
            public Ok {
                Objects.requireNonNull(tabs, "tabs");
                tabs = Collections.unmodifiableSet(new LinkedHashSet<>(tabs));
            }
        }

        record Failed(ProgressIssue issue) implements ExtractResult {
            public Failed {
                Objects.requireNonNull(issue, "issue");
            }
        }
    }

    public static ExtractResult extract(Path repoRoot) {
        Objects.requireNonNull(repoRoot, "repoRoot");
        if (Files.isSymbolicLink(repoRoot) || !Files.isDirectory(repoRoot, LinkOption.NOFOLLOW_LINKS)) {
            return fail(INDEX_HTML_REL, "仓库根目录不是真实目录");
        }
        Path webDir = repoRoot.resolve("web");
        if (!Files.exists(webDir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(webDir)
                || !Files.isDirectory(webDir, LinkOption.NOFOLLOW_LINKS)) {
            return fail(INDEX_HTML_REL, "web/ 目录不存在或不是目录");
        }
        Path htmlFile = webDir.resolve("index.html");
        if (!Files.exists(htmlFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(htmlFile)
                || !Files.isRegularFile(htmlFile, LinkOption.NOFOLLOW_LINKS)) {
            return fail(INDEX_HTML_REL, "文件不存在或不是普通文件");
        }

        byte[] bytes;
        try {
            bytes = Files.readAllBytes(htmlFile);
        } catch (IOException ex) {
            return fail(INDEX_HTML_REL, "文件读取失败：" + ex.getMessage());
        }
        if (hasBom(bytes)) {
            return fail(INDEX_HTML_REL, "文件不得包含 BOM");
        }

        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            return fail(INDEX_HTML_REL, "文件不是合法的 UTF-8 文本");
        }
        return extractFromHtml(decoded, INDEX_HTML_REL);
    }

    public static ExtractResult extractFromHtml(String htmlText, String relativeFile) {
        Objects.requireNonNull(htmlText, "htmlText");
        Objects.requireNonNull(relativeFile, "relativeFile");

        if (htmlText.isEmpty() || htmlText.charAt(0) == '\uFEFF') {
            return fail(relativeFile, "HTML 内容为空或包含 BOM");
        }

        Deque<OpenTagFrame> stack = new ArrayDeque<>();
        int topbarHeaderCount = 0;
        boolean inTopbarHeader = false;
        int tabNavCountInTopbar = 0;
        boolean inTabNav = false;
        boolean inTabButton = false;
        Set<String> extractedTabs = new LinkedHashSet<>();

        int len = htmlText.length();
        int pos = 0;
        while (pos < len) {
            int lt = htmlText.indexOf('<', pos);
            if (lt < 0) {
                break;
            }

            // 1. HTML 注释 <!-- ... -->
            if (htmlText.startsWith("<!--", lt)) {
                int closeComment = htmlText.indexOf("-->", lt + 4);
                if (closeComment < 0) {
                    return fail(relativeFile, "存在未闭合的 HTML 注释");
                }
                pos = closeComment + 3;
                continue;
            }

            // 2. 声明节点（如 <!DOCTYPE html>）
            if (htmlText.startsWith("<!", lt)) {
                if (inTabNav) {
                    return fail(relativeFile, "nav.tab-nav 内不允许出现声明节点");
                }
                int declEnd = scanDeclarationEnd(htmlText, lt + 2);
                if (declEnd < 0) {
                    return fail(relativeFile, "存在未闭合的声明节点");
                }
                pos = declEnd + 1;
                continue;
            }

            // 3. 闭标签 </tag>
            if (htmlText.startsWith("</", lt)) {
                ParsedCloseTag closeTag = parseCloseTag(htmlText, lt + 2);
                if (closeTag == null) {
                    return fail(relativeFile, "存在语法不合法或未闭合的结束标签");
                }
                if (stack.isEmpty() || !stack.peek().tagName().equals(closeTag.tagName())) {
                    return fail(relativeFile, "HTML 标签嵌套不匹配：结束标签 </" + closeTag.tagName() + ">");
                }
                OpenTagFrame closed = stack.pop();
                if (closed.isTabButton()) {
                    inTabButton = false;
                }
                if (closed.isTabNav()) {
                    inTabNav = false;
                    if (extractedTabs.isEmpty()) {
                        return fail(relativeFile, "nav.tab-nav 内缺少 <button> 子元素");
                    }
                }
                if (closed.isTopbarHeader()) {
                    inTopbarHeader = false;
                }
                pos = closeTag.nextIndex();
                continue;
            }

            // 4. 开标签或自闭合标签 <tag ...> / <tag .../>
            ParsedOpenTag openTag = parseOpenTag(htmlText, lt + 1);
            if (openTag == null) {
                return fail(relativeFile, "存在语法不合法、属性重复或未闭合的开始标签");
            }
            pos = openTag.nextIndex();

            String tag = openTag.tagName();
            Set<String> classes = splitClassTokens(openTag.attributes().get("class"));
            boolean isEffectivelySelfClosing = openTag.explicitSelfClosing() || VOID_ELEMENTS.contains(tag);

            // 检查 nav.tab-nav 内部结构白名单
            if (inTabButton) {
                return fail(relativeFile, "nav.tab-nav 的 <button> 内不允许嵌套子标签 <" + tag + ">");
            }

            boolean thisIsTopbarHeader = false;
            boolean thisIsTabNav = false;
            boolean thisIsTabButton = false;

            if (inTabNav) {
                if (!"button".equals(tag) || isEffectivelySelfClosing) {
                    return fail(relativeFile, "nav.tab-nav 内只允许直接闭合子元素 <button>，实际遇到 <" + tag + ">");
                }
                if (!classes.contains("tab-btn")) {
                    return fail(relativeFile, "nav.tab-nav 内的 <button> 缺少 tab-btn 类");
                }
                String dataTab = openTag.attributes().get("data-tab");
                if (dataTab == null || dataTab.isBlank()) {
                    return fail(relativeFile, "nav.tab-nav 内的 button.tab-btn 缺少非空 data-tab 属性");
                }
                if (!extractedTabs.add(dataTab)) {
                    return fail(relativeFile, "nav.tab-nav 内存在重复的 data-tab 值：" + dataTab);
                }
                thisIsTabButton = true;
                inTabButton = true;
            } else {
                if ("header".equals(tag) && classes.contains("topbar")) {
                    if (isEffectivelySelfClosing || inTopbarHeader) {
                        return fail(relativeFile, "header.topbar 结构不合法");
                    }
                    topbarHeaderCount++;
                    if (topbarHeaderCount > 1) {
                        return fail(relativeFile, "全文存在多个 header.topbar");
                    }
                    thisIsTopbarHeader = true;
                    inTopbarHeader = true;
                } else if (inTopbarHeader && "nav".equals(tag) && classes.contains("tab-nav")) {
                    if (isEffectivelySelfClosing) {
                        return fail(relativeFile, "nav.tab-nav 不能是自闭合标签");
                    }
                    tabNavCountInTopbar++;
                    if (tabNavCountInTopbar > 1) {
                        return fail(relativeFile, "header.topbar 内存在多个 nav.tab-nav");
                    }
                    thisIsTabNav = true;
                    inTabNav = true;
                }
            }

            // 处理 <script> 与 <style> 的原始文本体跳过
            if (("script".equals(tag) || "style".equals(tag)) && !openTag.explicitSelfClosing()) {
                int afterRaw = skipRawTextElement(htmlText, pos, tag);
                if (afterRaw < 0) {
                    return fail(relativeFile, "存在未闭合的 <" + tag + "> 标签");
                }
                pos = afterRaw;
                continue;
            }

            if (!isEffectivelySelfClosing) {
                stack.push(new OpenTagFrame(tag, thisIsTopbarHeader, thisIsTabNav, thisIsTabButton));
            }
        }

        if (!stack.isEmpty()) {
            return fail(relativeFile, "存在未闭合的 HTML 标签：<"+ stack.peek().tagName() + ">");
        }
        if (topbarHeaderCount != 1) {
            return fail(relativeFile, "全文未找到唯一的 header.topbar");
        }
        if (tabNavCountInTopbar != 1) {
            return fail(relativeFile, "header.topbar 内未找到唯一的 nav.tab-nav");
        }
        if (extractedTabs.isEmpty()) {
            return fail(relativeFile, "nav.tab-nav 内缺少 button.tab-btn");
        }
        return new ExtractResult.Ok(extractedTabs);
    }

    private static int scanDeclarationEnd(String s, int start) {
        int len = s.length();
        char quote = 0;
        for (int i = start; i < len; i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static int skipRawTextElement(String s, int bodyStart, String tagLower) {
        int len = s.length();
        int searchFrom = bodyStart;
        while (searchFrom < len) {
            int closeStart = s.indexOf("</", searchFrom);
            if (closeStart < 0) {
                return -1;
            }
            int nameStart = closeStart + 2;
            int nameEnd = nameStart + tagLower.length();
            if (nameEnd < len && s.regionMatches(true, nameStart, tagLower, 0, tagLower.length())) {
                int p = nameEnd;
                while (p < len && Character.isWhitespace(s.charAt(p))) {
                    p++;
                }
                if (p < len && s.charAt(p) == '>') {
                    return p + 1;
                }
            }
            searchFrom = closeStart + 2;
        }
        return -1;
    }

    private static ParsedCloseTag parseCloseTag(String s, int start) {
        int len = s.length();
        int i = start;
        if (i >= len || !isAsciiAlpha(s.charAt(i))) {
            return null;
        }
        i++;
        while (i < len && isTagNameChar(s.charAt(i))) {
            i++;
        }
        String tagName = s.substring(start, i).toLowerCase(Locale.ROOT);
        while (i < len && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        if (i >= len || s.charAt(i) != '>') {
            return null;
        }
        return new ParsedCloseTag(tagName, i + 1);
    }

    private static ParsedOpenTag parseOpenTag(String s, int start) {
        int len = s.length();
        int i = start;
        if (i >= len || !isAsciiAlpha(s.charAt(i))) {
            return null;
        }
        i++;
        while (i < len && isTagNameChar(s.charAt(i))) {
            i++;
        }
        String tagName = s.substring(start, i).toLowerCase(Locale.ROOT);
        Map<String, String> attrs = new LinkedHashMap<>();

        boolean sawWs = false;
        while (i < len) {
            while (i < len && Character.isWhitespace(s.charAt(i))) {
                i++;
                sawWs = true;
            }
            if (i >= len) {
                return null;
            }
            char c = s.charAt(i);
            if (c == '>') {
                return new ParsedOpenTag(tagName, attrs, false, i + 1);
            }
            if (c == '/') {
                if (i + 1 < len && s.charAt(i + 1) == '>') {
                    return new ParsedOpenTag(tagName, attrs, true, i + 2);
                }
                return null;
            }
            if (!sawWs) {
                return null;
            }

            int attrStart = i;
            while (i < len && isAttrNameChar(s.charAt(i))) {
                i++;
            }
            if (i == attrStart) {
                return null;
            }
            String attrName = s.substring(attrStart, i).toLowerCase(Locale.ROOT);
            if (attrs.containsKey(attrName)) {
                return null;
            }

            boolean wsAfterName = false;
            while (i < len && Character.isWhitespace(s.charAt(i))) {
                i++;
                wsAfterName = true;
            }
            if (i < len && s.charAt(i) == '=') {
                i++;
                while (i < len && Character.isWhitespace(s.charAt(i))) {
                    i++;
                }
                if (i >= len) {
                    return null;
                }
                char quote = s.charAt(i);
                if (quote != '"' && quote != '\'') {
                    return null;
                }
                i++;
                int valStart = i;
                int closeQuote = s.indexOf(quote, valStart);
                if (closeQuote < 0) {
                    return null;
                }
                String attrVal = s.substring(valStart, closeQuote);
                attrs.put(attrName, attrVal);
                i = closeQuote + 1;
                sawWs = false;
            } else {
                attrs.put(attrName, "");
                sawWs = wsAfterName;
            }
        }
        return null;
    }

    private static Set<String> splitClassTokens(String rawClass) {
        if (rawClass == null || rawClass.isBlank()) {
            return Set.of();
        }
        return new LinkedHashSet<>(Arrays.asList(rawClass.trim().split("\\s+")));
    }

    private static boolean isAsciiAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isTagNameChar(char c) {
        return isAsciiAlpha(c) || (c >= '0' && c <= '9') || c == '-';
    }

    private static boolean isAttrNameChar(char c) {
        return !Character.isWhitespace(c)
                && c != '='
                && c != '>'
                && c != '<'
                && c != '/'
                && c != '"'
                && c != '\'';
    }

    private static boolean hasBom(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            return true;
        }
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)) {
                return true;
            }
        }
        return false;
    }

    private static ExtractResult.Failed fail(String relativeFile, String detail) {
        return new ExtractResult.Failed(new ProgressIssue(
                relativeFile,
                "T2",
                relativeFile + " 顶栏页签结构无法识别：" + detail
        ));
    }

    private record OpenTagFrame(
            String tagName,
            boolean isTopbarHeader,
            boolean isTabNav,
            boolean isTabButton
    ) {
    }

    private record ParsedOpenTag(
            String tagName,
            Map<String, String> attributes,
            boolean explicitSelfClosing,
            int nextIndex
    ) {
    }

    private record ParsedCloseTag(String tagName, int nextIndex) {
    }
}
