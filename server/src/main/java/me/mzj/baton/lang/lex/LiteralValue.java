package me.mzj.baton.lang.lex;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 七类字面量的结构化值表示与规范写法生成（规范一、5）。
 */
public sealed interface LiteralValue
        permits LiteralValue.TimePointLiteral,
                LiteralValue.TimeSpanLiteral,
                LiteralValue.RelativeTimeLiteral,
                LiteralValue.NumberLiteral,
                LiteralValue.BooleanLiteral,
                LiteralValue.TextLiteral,
                LiteralValue.SetLiteral {

    LiteralKind kind();

    String format();

    record TimePointLiteral(String date, String time) implements LiteralValue {
        public TimePointLiteral {
            Objects.requireNonNull(date, "date");
        }

        @Override
        public LiteralKind kind() {
            return LiteralKind.TIME_POINT;
        }

        @Override
        public String format() {
            return time == null ? date : date + " " + time;
        }
    }

    record TimeSpanLiteral(TimePointLiteral start, TimePointLiteral end) implements LiteralValue {
        public TimeSpanLiteral {
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
        }

        @Override
        public LiteralKind kind() {
            return LiteralKind.TIME_SPAN;
        }

        @Override
        public String format() {
            return start.format() + " ~ " + end.format();
        }
    }

    record RelativeTimeLiteral(String event, String direction, int amount, String unit) implements LiteralValue {
        public RelativeTimeLiteral {
            Objects.requireNonNull(event, "event");
            Objects.requireNonNull(direction, "direction");
            Objects.requireNonNull(unit, "unit");
            if (amount < 1) {
                throw new IllegalArgumentException("相对时间数量必须 >= 1: " + amount);
            }
        }

        @Override
        public LiteralKind kind() {
            return LiteralKind.RELATIVE_TIME;
        }

        @Override
        public String format() {
            return "\"" + event + "\" " + direction + " " + amount + " " + unit;
        }
    }

    record NumberLiteral(String value) implements LiteralValue {
        public NumberLiteral {
            Objects.requireNonNull(value, "value");
        }

        @Override
        public LiteralKind kind() {
            return LiteralKind.NUMBER;
        }

        @Override
        public String format() {
            return value;
        }
    }

    record BooleanLiteral(boolean value) implements LiteralValue {
        @Override
        public LiteralKind kind() {
            return LiteralKind.BOOLEAN;
        }

        @Override
        public String format() {
            return value ? "是" : "否";
        }
    }

    record TextLiteral(String value) implements LiteralValue {
        public TextLiteral {
            Objects.requireNonNull(value, "value");
        }

        @Override
        public LiteralKind kind() {
            return LiteralKind.TEXT;
        }

        @Override
        public String format() {
            return "\"" + value + "\"";
        }
    }

    record SetLiteral(LiteralKind elementKind, List<LiteralValue> elements) implements LiteralValue {
        public SetLiteral {
            Objects.requireNonNull(elementKind, "elementKind");
            if (elementKind == LiteralKind.SET) {
                throw new IllegalArgumentException("集合不能嵌套集合");
            }
            if (elements == null || elements.isEmpty()) {
                throw new IllegalArgumentException("集合至少包含一个元素");
            }
            elements = List.copyOf(elements);
        }

        @Override
        public LiteralKind kind() {
            return LiteralKind.SET;
        }

        @Override
        public String format() {
            return "{" + elements.stream().map(LiteralValue::format).collect(Collectors.joining(", ")) + "}";
        }
    }
}
