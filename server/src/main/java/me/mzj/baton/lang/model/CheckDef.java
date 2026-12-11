package me.mzj.baton.lang.model;

import java.util.Objects;

/**
 * 类型校验与字段校验定义（content 存表达式原文、自然语言原文或内置校验代码名）。
 */
public record CheckDef(CheckScope scope, CheckForm form, String content) {

    public CheckDef {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(form, "form");
        Objects.requireNonNull(content, "content");
    }
}
