package me.mzj.baton.lang.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;

/**
 * 交换格式规范写法的手写 JSON 打印器（交换格式第八节）：
 * <ul>
 *   <li>2 个半角空格缩进，每个键和数组元素独占一行；</li>
 *   <li>LF 换行，输出以单个换行符结尾；</li>
 *   <li>字符串仅转义 {@code \"}、{@code \\}、{@code \b}、{@code \f}、{@code \n}、{@code \r}、{@code \t}
 *       及其余 {@code U+0000..U+001F}（小写 4 位十六进制转义），中文与其余字符按 UTF-8 原样输出；</li>
 *   <li>同时供 {@link TypePackageWriter} 写出模型，以及打印用例中 {@code input.package} 的原文（保持原键序）。</li>
 * </ul>
 */
public final class CanonicalJsonPrinter {

    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    private CanonicalJsonPrinter() {
    }

    public static Writer newWriter() {
        return new Writer();
    }

    /**
     * 按交换格式第八节的缩进与转义规则将任意 {@link JsonNode} 打印为文本（保留对象原有键序，末尾带 LF）。
     */
    public static String printJsonNode(JsonNode node) {
        Objects.requireNonNull(node, "node");
        Writer writer = newWriter();
        writeNode(writer, node);
        return writer.finishWithNewline();
    }

    /**
     * 按紧凑无多余空白规范格式将任意 {@link JsonNode} 打印为单行文本（保留对象原有键序，对象键值间用 {@code ":"}，
     * 元素间用 {@code ","}，无多余空白或末尾换行；字符串转义与 {@link #appendEscapedString(StringBuilder, String)} 同源，
     * 与 Python {@code json.dumps(..., ensure_ascii=False, separators=(",", ":"))} 逐字节一致）。
     */
    public static String printCompactJsonNode(JsonNode node) {
        Objects.requireNonNull(node, "node");
        StringBuilder sb = new StringBuilder(256);
        writeCompactNode(sb, node);
        return sb.toString();
    }

    private static void writeCompactNode(StringBuilder sb, JsonNode node) {
        if (node == null || node.isNull()) {
            sb.append("null");
            return;
        }
        if (node.isObject()) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendEscapedString(sb, entry.getKey());
                sb.append(':');
                writeCompactNode(sb, entry.getValue());
            }
            sb.append('}');
            return;
        }
        if (node.isArray()) {
            sb.append('[');
            boolean first = true;
            for (JsonNode item : node) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeCompactNode(sb, item);
            }
            sb.append(']');
            return;
        }
        if (node.isTextual()) {
            appendEscapedString(sb, node.textValue());
            return;
        }
        if (node.isBoolean()) {
            sb.append(node.booleanValue() ? "true" : "false");
            return;
        }
        if (node.isNumber()) {
            if ((node.isDouble() && (Double.isNaN(node.doubleValue()) || Double.isInfinite(node.doubleValue())))
                    || (node.isFloat() && (Float.isNaN(node.floatValue()) || Float.isInfinite(node.floatValue())))) {
                throw new IllegalArgumentException("JSON 标准不允许打印非有限数值: " + node);
            }
            sb.append(node.asText());
            return;
        }
        throw new IllegalArgumentException("不支持打印的 JsonNode 类型: " + node.getNodeType());
    }

    private static void writeNode(Writer writer, JsonNode node) {
        if (node == null || node.isNull()) {
            writer.rawLiteral("null");
            return;
        }
        if (node.isObject()) {
            writer.beginObject();
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                writer.key(entry.getKey());
                writeNode(writer, entry.getValue());
            }
            writer.endObject();
            return;
        }
        if (node.isArray()) {
            writer.beginArray();
            for (JsonNode item : node) {
                writeNode(writer, item);
            }
            writer.endArray();
            return;
        }
        if (node.isTextual()) {
            writer.stringValue(node.textValue());
            return;
        }
        if (node.isBoolean()) {
            writer.rawLiteral(node.booleanValue() ? "true" : "false");
            return;
        }
        if (node.isNumber()) {
            writer.rawLiteral(node.asText());
            return;
        }
        throw new IllegalArgumentException("不支持打印的 JsonNode 类型: " + node.getNodeType());
    }

    public static void appendEscapedString(StringBuilder sb, String text) {
        Objects.requireNonNull(text, "text");
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c <= 0x1F) {
                        sb.append("\\u00");
                        sb.append(HEX_LOWER[(c >>> 4) & 0x0F]);
                        sb.append(HEX_LOWER[c & 0x0F]);
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    public static final class Writer {

        private enum ScopeKind {
            OBJECT,
            ARRAY
        }

        private static final class Scope {
            private final ScopeKind kind;
            private int count;
            private boolean awaitingFieldValue;

            private Scope(ScopeKind kind) {
                this.kind = kind;
            }
        }

        private final StringBuilder sb = new StringBuilder(512);
        private final Deque<Scope> stack = new ArrayDeque<>();
        private boolean rootWritten;

        private Writer() {
        }

        public Writer beginObject() {
            beforeValue();
            sb.append('{');
            stack.push(new Scope(ScopeKind.OBJECT));
            return this;
        }

        public Writer endObject() {
            Scope top = stack.peek();
            if (top == null || top.kind != ScopeKind.OBJECT || top.awaitingFieldValue) {
                throw new IllegalStateException("JSON 对象结束状态非法");
            }
            stack.pop();
            if (top.count > 0) {
                sb.append('\n');
                appendIndent(stack.size());
            }
            sb.append('}');
            return this;
        }

        public Writer beginArray() {
            beforeValue();
            sb.append('[');
            stack.push(new Scope(ScopeKind.ARRAY));
            return this;
        }

        public Writer endArray() {
            Scope top = stack.peek();
            if (top == null || top.kind != ScopeKind.ARRAY) {
                throw new IllegalStateException("JSON 数组结束状态非法");
            }
            stack.pop();
            if (top.count > 0) {
                sb.append('\n');
                appendIndent(stack.size());
            }
            sb.append(']');
            return this;
        }

        public Writer key(String fieldName) {
            Objects.requireNonNull(fieldName, "fieldName");
            Scope top = stack.peek();
            if (top == null || top.kind != ScopeKind.OBJECT || top.awaitingFieldValue) {
                throw new IllegalStateException("当前位置不能写入对象键: " + fieldName);
            }
            if (top.count > 0) {
                sb.append(",\n");
            } else {
                sb.append('\n');
            }
            appendIndent(stack.size());
            appendEscapedString(sb, fieldName);
            sb.append(": ");
            top.count++;
            top.awaitingFieldValue = true;
            return this;
        }

        public Writer stringValue(String value) {
            Objects.requireNonNull(value, "value");
            beforeValue();
            appendEscapedString(sb, value);
            return this;
        }

        public Writer intValue(int value) {
            beforeValue();
            sb.append(value);
            return this;
        }

        public Writer rawLiteral(String literal) {
            Objects.requireNonNull(literal, "literal");
            beforeValue();
            sb.append(literal);
            return this;
        }

        public String finishWithNewline() {
            if (!stack.isEmpty() || !rootWritten) {
                throw new IllegalStateException("JSON 结构尚未闭合");
            }
            sb.append('\n');
            return sb.toString();
        }

        private void beforeValue() {
            Scope top = stack.peek();
            if (top == null) {
                if (rootWritten) {
                    throw new IllegalStateException("不能写入多个根值");
                }
                rootWritten = true;
                return;
            }
            if (top.kind == ScopeKind.OBJECT) {
                if (!top.awaitingFieldValue) {
                    throw new IllegalStateException("对象值之前缺少键名");
                }
                top.awaitingFieldValue = false;
                return;
            }
            if (top.count > 0) {
                sb.append(",\n");
            } else {
                sb.append('\n');
            }
            appendIndent(stack.size());
            top.count++;
        }

        private void appendIndent(int depth) {
            for (int i = 0; i < depth; i++) {
                sb.append("  ");
            }
        }
    }
}
