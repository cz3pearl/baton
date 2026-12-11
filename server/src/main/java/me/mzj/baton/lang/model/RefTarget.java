package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.LexErrorCode;
import me.mzj.baton.lang.lex.LexException;

import java.util.Objects;

/**
 * 引用字段的引用目标（交换格式第五节：列表字段写标识符，列表参数写 $参数标识符）。
 */
public record RefTarget(boolean param, Identifier identifier) {

    public RefTarget {
        Objects.requireNonNull(identifier, "identifier");
    }

    public static RefTarget parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new LexException(LexErrorCode.IDENTIFIER_INVALID, "引用目标不能为空");
        }
        if (raw.charAt(0) == '$') {
            return new RefTarget(true, Identifier.parse(raw.substring(1)));
        }
        return new RefTarget(false, Identifier.parse(raw));
    }

    public String format() {
        return param ? "$" + identifier.format() : identifier.format();
    }
}
