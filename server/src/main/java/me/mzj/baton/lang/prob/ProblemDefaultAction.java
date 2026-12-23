package me.mzj.baton.lang.prob;

/**
 * 问题表默认处理动作码枚举（规范五、11，{@code docs/tests/README.md} 三、8）。
 */
public enum ProblemDefaultAction {
    LOOKUP_OR_RELIST,
    REVOKE_AND_NEXT_LOOKUP,
    REEXTRACT_OR_ASK_REL_TIME,
    REEXTRACT_UNUSED_OR_REGENERATE,
    REGENERATE_INSTANCE,
    RELIST,
    REDEFINE_AND_DIAGNOSE,
    RELIST_NO_MERGE,
    RELOCATE_OR_REDEFINE,
    BUBBLE_TO_PARENT,
    ADOPT_AND_REPORT,
    NONE;

    public String code() {
        return name();
    }

    public static ProblemDefaultAction fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("默认处理动作码不能为空");
        }
        for (ProblemDefaultAction item : values()) {
            if (item.name().equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的默认处理动作码: " + code);
    }
}
