package me.mzj.baton.lang.lex;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 七类字面量的手写解析器（规范一、5，能力 lex.literal）。
 */
public final class Literals {

    private Literals() {
    }

    public static LiteralValue parse(String kindWireName, String text) {
        LiteralKind kind = LiteralKind.fromWireName(kindWireName);
        return parse(kind, text);
    }

    public static LiteralValue parse(LiteralKind kind, String text) {
        if (kind == null) {
            throw new IllegalArgumentException("字面量种类不能为 null");
        }
        if (text == null) {
            throw new LexException(kind.errorCode(), "字面量原文为 null");
        }
        return switch (kind) {
            case TIME_POINT -> parseTimePoint(text, LexErrorCode.TIME_POINT_INVALID);
            case TIME_SPAN -> parseTimeSpan(text);
            case RELATIVE_TIME -> parseRelativeTime(text);
            case NUMBER -> parseNumber(text);
            case BOOLEAN -> parseBoolean(text);
            case TEXT -> parseText(text);
            case SET -> parseSet(text);
        };
    }

    public static LiteralValue.TimePointLiteral parseTimePoint(String text) {
        return parseTimePoint(text, LexErrorCode.TIME_POINT_INVALID);
    }

    private static LiteralValue.TimePointLiteral parseTimePoint(String text, LexErrorCode errorCode) {
        if (text == null || (text.length() != 10 && text.length() != 16)) {
            throw new LexException(errorCode, "时点长度不合法");
        }
        if (text.charAt(4) != '-' || text.charAt(7) != '-') {
            throw new LexException(errorCode, "时点日期分隔符须为连字符");
        }
        int year = parseFixedDigits(text, 0, 4, errorCode);
        int month = parseFixedDigits(text, 5, 7, errorCode);
        int day = parseFixedDigits(text, 8, 10, errorCode);
        if (year < 1 || month < 1 || month > 12) {
            throw new LexException(errorCode, "时点年份或月份超出范围");
        }
        int maxDay = daysInMonth(year, month);
        if (day < 1 || day > maxDay) {
            throw new LexException(errorCode, "时点日期在当月不存在");
        }
        String datePart = text.substring(0, 10);
        if (text.length() == 10) {
            return new LiteralValue.TimePointLiteral(datePart, null);
        }
        if (text.charAt(10) != ' ' || text.charAt(13) != ':') {
            throw new LexException(errorCode, "时点日期与时间分隔符不合法");
        }
        int hour = parseFixedDigits(text, 11, 13, errorCode);
        int minute = parseFixedDigits(text, 14, 16, errorCode);
        if (hour > 23 || minute > 59 || (hour == 0 && minute == 0)) {
            throw new LexException(errorCode, "时点时间超出范围或出现了应省略的 00:00");
        }
        return new LiteralValue.TimePointLiteral(datePart, text.substring(11, 16));
    }

    private static int parseFixedDigits(String s, int start, int end, LexErrorCode errorCode) {
        int val = 0;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (!LexChars.isAsciiDigit(c)) {
                throw new LexException(errorCode, "非数字字符");
            }
            val = val * 10 + (c - '0');
        }
        return val;
    }

    private static boolean isLeapYear(int year) {
        return (year % 4 == 0) && (year % 100 != 0 || year % 400 == 0);
    }

    private static int daysInMonth(int year, int month) {
        return switch (month) {
            case 1, 3, 5, 7, 8, 10, 12 -> 31;
            case 4, 6, 9, 11 -> 30;
            case 2 -> isLeapYear(year) ? 29 : 28;
            default -> 0;
        };
    }

    public static LiteralValue.TimeSpanLiteral parseTimeSpan(String text) {
        if (text == null) {
            throw new LexException(LexErrorCode.TIME_SPAN_INVALID, "时间段为 null");
        }
        int sep = text.indexOf(" ~ ");
        if (sep <= 0 || text.indexOf(" ~ ", sep + 3) >= 0) {
            throw new LexException(LexErrorCode.TIME_SPAN_INVALID, "时间段须以单个 ' ~ ' 连接起止时点");
        }
        LiteralValue.TimePointLiteral start = parseTimePoint(
                text.substring(0, sep), LexErrorCode.TIME_SPAN_INVALID
        );
        LiteralValue.TimePointLiteral end = parseTimePoint(
                text.substring(sep + 3), LexErrorCode.TIME_SPAN_INVALID
        );
        if ("23:59".equals(end.time())) {
            throw new LexException(LexErrorCode.TIME_SPAN_INVALID, "时间段的止为 23:59 时应只写日期");
        }
        int cmpDate = start.date().compareTo(end.date());
        if (cmpDate > 0) {
            throw new LexException(LexErrorCode.TIME_SPAN_INVALID, "时间段起晚于止");
        }
        if (cmpDate == 0) {
            String startTime = start.time() != null ? start.time() : "00:00";
            String endTime = end.time() != null ? end.time() : "24:00";
            if (startTime.compareTo(endTime) > 0) {
                throw new LexException(LexErrorCode.TIME_SPAN_INVALID, "同一天内时间段起晚于止");
            }
        }
        return new LiteralValue.TimeSpanLiteral(start, end);
    }

    public static LiteralValue.TextLiteral parseText(String text) {
        if (text == null || text.length() < 3
                || text.charAt(0) != '"' || text.charAt(text.length() - 1) != '"') {
            throw new LexException(LexErrorCode.TEXT_INVALID, "文本须以英文双引号包裹且非空");
        }
        String inner = text.substring(1, text.length() - 1);
        validateInnerText(inner, LexErrorCode.TEXT_INVALID);
        return new LiteralValue.TextLiteral(inner);
    }

    private static void validateInnerText(String inner, LexErrorCode errorCode) {
        if (inner.indexOf('"') >= 0) {
            throw new LexException(errorCode, "文本内容不能包含英文双引号");
        }
        if (LexChars.hasControlChar(inner)) {
            throw new LexException(errorCode, "文本内容不能包含控制字符");
        }
        if (!LexChars.hasNonWhiteSpace(inner)) {
            throw new LexException(errorCode, "文本内容至少包含一个非空白字符");
        }
    }

    public static LiteralValue.RelativeTimeLiteral parseRelativeTime(String text) {
        if (text == null || text.length() < 8 || text.charAt(0) != '"') {
            throw new LexException(LexErrorCode.RELATIVE_TIME_INVALID, "相对时间事件名须以英文双引号开头");
        }
        int closeQuote = text.indexOf('"', 1);
        if (closeQuote < 0) {
            throw new LexException(LexErrorCode.RELATIVE_TIME_INVALID, "相对时间事件名缺少右引号");
        }
        String event = text.substring(1, closeQuote);
        validateInnerText(event, LexErrorCode.RELATIVE_TIME_INVALID);

        String tail = text.substring(closeQuote + 1);
        if (tail.isEmpty() || tail.charAt(0) != ' ') {
            throw new LexException(LexErrorCode.RELATIVE_TIME_INVALID, "事件名后须跟单个空格");
        }
        String[] parts = tail.substring(1).split(" ", -1);
        if (parts.length != 3) {
            throw new LexException(LexErrorCode.RELATIVE_TIME_INVALID, "相对时间各部分之间须以单个空格分隔");
        }
        String direction = parts[0];
        if (!"前".equals(direction) && !"后".equals(direction)) {
            throw new LexException(LexErrorCode.RELATIVE_TIME_INVALID, "相对时间方向只能是前或后");
        }
        int amount = LexChars.parsePositiveInt(parts[1], LexErrorCode.RELATIVE_TIME_INVALID);
        String unit = parts[2];
        if (!"天".equals(unit) && !"周".equals(unit) && !"月".equals(unit)) {
            throw new LexException(LexErrorCode.RELATIVE_TIME_INVALID, "相对时间单位只能是天、周或月");
        }
        return new LiteralValue.RelativeTimeLiteral(event, direction, amount, unit);
    }

    public static LiteralValue.NumberLiteral parseNumber(String text) {
        if (text == null || text.isEmpty()) {
            throw new LexException(LexErrorCode.NUMBER_INVALID, "数值为空");
        }
        int n = text.length();
        int i = 0;
        boolean negative = false;
        if (text.charAt(0) == '-') {
            negative = true;
            i = 1;
            if (i == n) {
                throw new LexException(LexErrorCode.NUMBER_INVALID, "只有负号");
            }
        }
        int intStart = i;
        char firstDigit = text.charAt(i);
        if (firstDigit == '0') {
            i++;
            if (i < n && text.charAt(i) != '.') {
                throw new LexException(LexErrorCode.NUMBER_INVALID, "整数部分不能有多余前导零");
            }
        } else if (firstDigit >= '1' && firstDigit <= '9') {
            i++;
            while (i < n && LexChars.isAsciiDigit(text.charAt(i))) {
                i++;
            }
        } else {
            throw new LexException(LexErrorCode.NUMBER_INVALID, "数值整数部分不合法");
        }
        boolean intIsZero = (i - intStart == 1 && text.charAt(intStart) == '0');

        boolean hasFraction = false;
        if (i < n) {
            if (text.charAt(i) != '.') {
                throw new LexException(LexErrorCode.NUMBER_INVALID, "数值含非法字符");
            }
            hasFraction = true;
            i++;
            if (i == n) {
                throw new LexException(LexErrorCode.NUMBER_INVALID, "小数点后不能为空");
            }
            while (i < n) {
                if (!LexChars.isAsciiDigit(text.charAt(i))) {
                    throw new LexException(LexErrorCode.NUMBER_INVALID, "小数部分含非数字字符");
                }
                i++;
            }
            if (text.charAt(n - 1) == '0') {
                throw new LexException(LexErrorCode.NUMBER_INVALID, "小数部分末尾不能为 0");
            }
        }
        if (negative && intIsZero && !hasFraction) {
            throw new LexException(LexErrorCode.NUMBER_INVALID, "不允许 -0");
        }
        return new LiteralValue.NumberLiteral(text);
    }

    public static LiteralValue.BooleanLiteral parseBoolean(String text) {
        if ("是".equals(text)) {
            return new LiteralValue.BooleanLiteral(true);
        }
        if ("否".equals(text)) {
            return new LiteralValue.BooleanLiteral(false);
        }
        throw new LexException(LexErrorCode.BOOLEAN_INVALID, "布尔字面量只能是“是”或“否”");
    }

    public static LiteralValue.SetLiteral parseSet(String text) {
        if (text == null || text.length() < 3
                || text.charAt(0) != '{' || text.charAt(text.length() - 1) != '}') {
            throw new LexException(LexErrorCode.SET_INVALID, "集合须以花括号包裹且至少含一个元素");
        }
        int limit = text.length() - 1;
        int i = 1;
        LiteralKind elementKind = null;
        List<LiteralValue> elements = new ArrayList<>();
        Set<LiteralValue> seen = new HashSet<>();

        while (true) {
            LiteralKind candidateKind;
            int elemEnd;

            if (text.charAt(i) == '"') {
                int closeQuote = text.indexOf('"', i + 1);
                if (closeQuote < 0 || closeQuote >= limit) {
                    throw new LexException(LexErrorCode.SET_INVALID, "集合元素引号未闭合");
                }
                int afterQuote = closeQuote + 1;
                if (afterQuote == limit
                        || (afterQuote + 1 < limit && text.charAt(afterQuote) == ',' && text.charAt(afterQuote + 1) == ' ')) {
                    candidateKind = LiteralKind.TEXT;
                    elemEnd = afterQuote;
                } else if (afterQuote < limit && text.charAt(afterQuote) == ' ') {
                    candidateKind = LiteralKind.RELATIVE_TIME;
                    int j = afterQuote;
                    while (j < limit && text.charAt(j) != ',' && text.charAt(j) != '}') {
                        j++;
                    }
                    if (j < limit && text.charAt(j) == '}') {
                        throw new LexException(LexErrorCode.SET_INVALID, "集合元素含多余右花括号");
                    }
                    elemEnd = j;
                } else {
                    throw new LexException(LexErrorCode.SET_INVALID, "集合引号元素后分隔符不合法");
                }
            } else {
                if (text.charAt(i) == '{') {
                    throw new LexException(LexErrorCode.SET_INVALID, "集合不能嵌套");
                }
                int j = i;
                while (j < limit && text.charAt(j) != ',' && text.charAt(j) != '}') {
                    j++;
                }
                if (j < limit && text.charAt(j) == '}') {
                    throw new LexException(LexErrorCode.SET_INVALID, "集合元素含多余右花括号");
                }
                elemEnd = j;
                String slice = text.substring(i, elemEnd);
                if (slice.isEmpty()) {
                    throw new LexException(LexErrorCode.SET_INVALID, "集合存在空元素");
                }
                if ("是".equals(slice) || "否".equals(slice)) {
                    candidateKind = LiteralKind.BOOLEAN;
                } else if (slice.indexOf('~') >= 0) {
                    candidateKind = LiteralKind.TIME_SPAN;
                } else if (slice.length() >= 10 && slice.charAt(4) == '-' && slice.charAt(7) == '-') {
                    candidateKind = LiteralKind.TIME_POINT;
                } else {
                    candidateKind = LiteralKind.NUMBER;
                }
            }

            LiteralValue val;
            try {
                val = parse(candidateKind, text.substring(i, elemEnd));
            } catch (LexException ex) {
                throw new LexException(LexErrorCode.SET_INVALID, "集合元素不合法: " + ex.getMessage());
            }

            if (elementKind == null) {
                elementKind = candidateKind;
            } else if (elementKind != candidateKind) {
                throw new LexException(LexErrorCode.SET_INVALID, "集合元素必须为同一种类型");
            }
            if (!seen.add(val)) {
                throw new LexException(LexErrorCode.SET_INVALID, "集合元素不能重复");
            }
            elements.add(val);

            if (elemEnd == limit) {
                break;
            }
            if (elemEnd + 2 >= limit || text.charAt(elemEnd) != ',' || text.charAt(elemEnd + 1) != ' ') {
                throw new LexException(LexErrorCode.SET_INVALID, "集合元素之间须用逗号加一个空格分隔");
            }
            i = elemEnd + 2;
        }

        return new LiteralValue.SetLiteral(elementKind, elements);
    }
}
