package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;

import java.util.Map;

/**
 * 用例结果 JSON 比较器与格式化工具（README 第二节比较规则）：
 * 数值按值比较（IntNode 与 LongNode 等同一数值判相等），
 * 其余严格比较（对象键集合相同、缺键与 null 不等、数组顺序一致、节点类型一致）。
 */
public final class JsonResultComparator {

    private static final ObjectWriter PRETTY_WRITER = buildPrettyWriter();

    private JsonResultComparator() {
    }

    private static ObjectWriter buildPrettyWriter() {
        ObjectMapper mapper = new ObjectMapper();
        Separators separators = Separators.createDefaultInstance()
                .withObjectFieldValueSpacing(Separators.Spacing.AFTER);
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter(separators);
        DefaultPrettyPrinter.Indenter indenter = new DefaultIndenter("  ", "\n");
        printer.indentObjectsWith(indenter);
        printer.indentArraysWith(indenter);
        return mapper.writer(printer);
    }

    public static boolean equalsStrict(JsonNode expected, JsonNode actual) {
        if (expected == actual) {
            return true;
        }
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.isNumber() && actual.isNumber()) {
            if (expected.isIntegralNumber() && actual.isIntegralNumber()) {
                return expected.bigIntegerValue().equals(actual.bigIntegerValue());
            }
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        if (expected.isTextual() && actual.isTextual()) {
            return expected.textValue().equals(actual.textValue());
        }
        if (expected.isBoolean() && actual.isBoolean()) {
            return expected.booleanValue() == actual.booleanValue();
        }
        if (expected.isNull() && actual.isNull()) {
            return true;
        }
        if (expected.isArray() && actual.isArray()) {
            if (expected.size() != actual.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); i++) {
                if (!equalsStrict(expected.get(i), actual.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isObject() && actual.isObject()) {
            if (expected.size() != actual.size()) {
                return false;
            }
            for (Map.Entry<String, JsonNode> entry : expected.properties()) {
                JsonNode actualChild = actual.get(entry.getKey());
                if (actualChild == null || !equalsStrict(entry.getValue(), actualChild)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    public static String formatJson(JsonNode node) {
        if (node == null) {
            return "<null>";
        }
        try {
            return PRETTY_WRITER.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            return node.toString();
        }
    }
}
