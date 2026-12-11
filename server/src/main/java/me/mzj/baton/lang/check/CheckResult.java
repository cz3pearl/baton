package me.mzj.baton.lang.check;

import java.util.List;
import java.util.Objects;

/**
 * 静态检查结果：按（规则编号，定义位置）排好序的报错清单。
 */
public record CheckResult(List<CheckError> errors) {

    public CheckResult {
        Objects.requireNonNull(errors, "errors");
        errors = List.copyOf(errors);
    }

    public boolean isClean() {
        return errors.isEmpty();
    }
}
