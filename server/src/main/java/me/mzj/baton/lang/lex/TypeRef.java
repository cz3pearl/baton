package me.mzj.baton.lang.lex;

import java.util.Arrays;
import java.util.List;

/**
 * 类型位置上的写法（规范一、2，二、3，三、1，能力 lex.type）：
 * 内置类型、静态类型（带版本或不带版本的草稿）、动态类型定义字段路径 {path}。
 */
public sealed interface TypeRef permits BuiltinTypeRef, StaticTypeRef, DynamicFieldTypeRef {

    String format();

    static TypeRef parse(String input) {
        if (input == null || input.isEmpty()) {
            throw new LexException(LexErrorCode.TYPE_INVALID, "类型名为空");
        }
        if (input.startsWith("{")) {
            if (!input.endsWith("}") || input.length() <= 2) {
                throw new LexException(LexErrorCode.TYPE_INVALID, "动态类型花括号写法不合法");
            }
            String inner = input.substring(1, input.length() - 1);
            String[] parts = inner.split("\\.", -1);
            for (String part : parts) {
                if (!LexChars.isIdentifier(part)) {
                    throw new LexException(LexErrorCode.TYPE_INVALID, "动态类型路径段不合法");
                }
            }
            return new DynamicFieldTypeRef(List.copyOf(Arrays.asList(parts)));
        }
        if (input.startsWith("def/")) {
            DefTargetType target = LexChars.parseDefTypeName(input, LexErrorCode.TYPE_INVALID);
            return (TypeRef) target;
        }
        throw new LexException(LexErrorCode.TYPE_INVALID, "不支持的类型位置写法");
    }
}
