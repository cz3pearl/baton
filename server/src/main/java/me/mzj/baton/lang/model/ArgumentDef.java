package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.Identifier;

import java.util.Objects;

/**
 * 字段上的传参定义（交换格式第四、五节：param 不带 $，value 先存原文字符串）。
 */
public record ArgumentDef(Identifier param, String value) {

    public ArgumentDef {
        Objects.requireNonNull(param, "param");
        Objects.requireNonNull(value, "value");
    }
}
