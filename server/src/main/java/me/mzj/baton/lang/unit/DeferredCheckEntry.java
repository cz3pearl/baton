package me.mzj.baton.lang.unit;

import java.util.Objects;

/**
 * 因外部依赖字段或按引用列表参数尚未确认完结而暂缓判定的字段校验条目（固定导出键序 {@code ["at", "scope", "form", "reason"]}）。
 */
public record DeferredCheckEntry(
        String at,
        String scope,
        String form,
        String reason
) {

    public static final String DEFAULT_REASON = "依赖字段尚未确认完结";

    public DeferredCheckEntry {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(form, "form");
        Objects.requireNonNull(reason, "reason");
    }
}
