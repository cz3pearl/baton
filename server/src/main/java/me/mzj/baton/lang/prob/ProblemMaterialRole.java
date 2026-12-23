package me.mzj.baton.lang.prob;

/**
 * {@code run_problem_material.role} 问题素材用途枚举（规范一、3，五、11）。
 */
public enum ProblemMaterialRole {
    CANDIDATE_SOURCE("CANDIDATE_SOURCE"),
    JUDGMENT_EVIDENCE("JUDGMENT_EVIDENCE");

    private final String code;

    ProblemMaterialRole(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static ProblemMaterialRole fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题素材用途码不能为空");
        }
        for (ProblemMaterialRole item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题素材用途码: " + code);
    }
}
