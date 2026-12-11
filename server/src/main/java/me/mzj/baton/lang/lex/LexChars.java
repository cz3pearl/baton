package me.mzj.baton.lang.lex;

import java.util.ArrayList;
import java.util.List;

/**
 * 词法层底层字符判定与公共基元解析工具（元逻辑规范第一部分 1–5）。
 */
public final class LexChars {

    private LexChars() {
    }

    public static boolean isAsciiLower(char c) {
        return c >= 'a' && c <= 'z';
    }

    public static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /**
     * 规范一、1：标识符每一段只用小写字母、数字、下划线，以小写字母开头。
     */
    public static boolean isIdentifier(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        if (!isAsciiLower(s.charAt(0))) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!isAsciiLower(c) && !isAsciiDigit(c) && c != '_') {
                return false;
            }
        }
        return true;
    }

    /**
     * 规范一、1：实例标识以小写字母开头，只用小写字母和数字（不含下划线）。
     */
    public static boolean isInstanceId(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        if (!isAsciiLower(s.charAt(0))) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!isAsciiLower(c) && !isAsciiDigit(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 正整数，从 1 开始，不写前导零，范围 1 .. Integer.MAX_VALUE。
     */
    public static int parsePositiveInt(String s, LexErrorCode errorCode) {
        if (s == null || s.isEmpty()) {
            throw new LexException(errorCode, "正整数不能为空");
        }
        char first = s.charAt(0);
        if (first < '1' || first > '9') {
            throw new LexException(errorCode, "正整数必须从 1 开始且不写前导零");
        }
        for (int i = 1; i < s.length(); i++) {
            if (!isAsciiDigit(s.charAt(i))) {
                throw new LexException(errorCode, "正整数含非数字字符");
            }
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            throw new LexException(errorCode, "正整数超出 32 位上限");
        }
    }

    /**
     * 规范一、5：空白指 Unicode White_Space 属性字符（含 U+00A0 不换行空格、U+3000 全角空格等）。
     * JDK 的 Character.isWhitespace 排除了 U+00A0/U+2007/U+202F，此处使用 Character.isSpaceChar
     * （覆盖 Zs/Zl/Zp）并补齐 0009..000D 与 0085，精确对应 Unicode White_Space。
     */
    public static boolean isUnicodeWhiteSpace(int codePoint) {
        return Character.isSpaceChar(codePoint)
                || (codePoint >= 0x0009 && codePoint <= 0x000D)
                || codePoint == 0x0085;
    }

    public static boolean hasNonWhiteSpace(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        return s.codePoints().anyMatch(cp -> !isUnicodeWhiteSpace(cp));
    }

    /**
     * 规范一、5：控制字符指 Unicode 类别 Cc 的字符，以及行分隔符 U+2028、段分隔符 U+2029。
     */
    public static boolean isControlChar(int codePoint) {
        return Character.getType(codePoint) == Character.CONTROL
                || codePoint == 0x2028
                || codePoint == 0x2029;
    }

    public static boolean hasControlChar(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        return s.codePoints().anyMatch(LexChars::isControlChar);
    }

    /**
     * 解析 def/... 静态或内置类型名（用于类型位置或定义位置）。
     */
    static DefTargetType parseDefTypeName(String input, LexErrorCode errorCode) {
        if (input == null || !input.startsWith("def/")) {
            throw new LexException(errorCode, "类型名须以 def/ 开头");
        }
        int at = input.indexOf('@');
        String namePart;
        Integer version;
        if (at >= 0) {
            namePart = input.substring(0, at);
            version = parsePositiveInt(input.substring(at + 1), errorCode);
        } else {
            namePart = input;
            version = null;
        }
        if (namePart.length() <= 4) {
            throw new LexException(errorCode, "def/ 后缺少命名空间和类型名");
        }
        String[] segs = namePart.substring(4).split("/", -1);
        if (segs.length < 2) {
            throw new LexException(errorCode, "静态类型至少有一级命名空间");
        }
        for (String seg : segs) {
            if (!isIdentifier(seg)) {
                throw new LexException(errorCode, "类型名段不合标识符规则");
            }
        }
        if ("core".equals(segs[0])) {
            if (version != null || segs.length != 2) {
                throw new LexException(errorCode, "内置类型全名为 def/core/ 加一段标识符且不带版本");
            }
            return new BuiltinTypeRef(namePart);
        }
        return new StaticTypeRef(namePart, version);
    }

    record InstLikeParts(String stage, String root, List<PathSegment> path) {
    }

    /**
     * 解析形如 <prefix>/<stage>[<root>][/<seg>...] 的位置骨架（供 inst/ 与 dyn/ 共用）。
     */
    static InstLikeParts parseInstLike(String input, String prefix, LexErrorCode errorCode) {
        String head = prefix + "/";
        if (input == null || !input.startsWith(head)) {
            throw new LexException(errorCode, "位置须以 " + head + " 开头");
        }
        String body = input.substring(head.length());
        int open = body.indexOf('[');
        if (open <= 0) {
            throw new LexException(errorCode, "缺少根实例标识左方括号");
        }
        int close = body.indexOf(']', open + 1);
        if (close < 0) {
            throw new LexException(errorCode, "缺少根实例标识右方括号");
        }
        String stage = body.substring(0, open);
        String root = body.substring(open + 1, close);
        if (!isIdentifier(stage) || !isInstanceId(root)) {
            throw new LexException(errorCode, "环节标识或根实例标识不合法");
        }
        String rest = body.substring(close + 1);
        if (rest.isEmpty()) {
            return new InstLikeParts(stage, root, List.of());
        }
        if (rest.charAt(0) != '/' || rest.length() == 1) {
            throw new LexException(errorCode, "根实例标识后路径分隔不合法");
        }
        String[] rawSegs = rest.substring(1).split("/", -1);
        List<PathSegment> segments = new ArrayList<>(rawSegs.length);
        for (String raw : rawSegs) {
            segments.add(PathSegment.parse(raw, errorCode));
        }
        for (int i = 0; i < segments.size() - 1; i++) {
            if (!segments.get(i).hasId()) {
                throw new LexException(errorCode, "路径经过的实例或列表项必须带标识");
            }
        }
        return new InstLikeParts(stage, root, List.copyOf(segments));
    }
}
