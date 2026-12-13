package me.mzj.baton.lang.library;

import java.util.Set;

/**
 * 计划 2.4 的级联边界异常：定稿后算出的级联范围中存在需要级联处理的类型时抛出，使整个定稿事务回滚（级联升级在 2.5 实现）。
 */
public final class CascadeNotImplementedException extends UnsupportedOperationException {

    private final Set<String> pendingTypes;

    public CascadeNotImplementedException(Set<String> pendingTypes) {
        super("级联升级在 2.5 实现，本次定稿触发了需级联处理的类型: " + pendingTypes);
        this.pendingTypes = Set.copyOf(pendingTypes);
    }

    public Set<String> pendingTypes() {
        return pendingTypes;
    }
}
