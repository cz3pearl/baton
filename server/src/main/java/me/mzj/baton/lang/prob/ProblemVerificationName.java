package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * {@code found_at.kind == "核验"} 时的 14 项核验或阶段规则名称白名单枚举（规范五、11，{@code docs/tests/README.md} 三、8）。
 */
public enum ProblemVerificationName {
    EXTRACTION_LOOKUP("抽取查找"),
    TYPE_CHECK("类型检查"),
    LIST_COUNT_CHECK("列表项数检查"),
    INFERENCE_VERIFICATION("推断核验"),
    LOOKBACK_VERIFICATION("回查核验"),
    COMPLETENESS_VERIFICATION("列全核验"),
    RECONSTRUCTION_CHECK("还原检查"),
    DYNAMIC_DEF_STATIC_CHECK("动态定义静态检查"),
    DYNAMIC_DEF_LINK_CHECK("动态定义链接检查"),
    DYNAMIC_DEF_RECONSTRUCTION_CHECK("动态定义还原检查"),
    EVAL_TYPE_CHECK("求值类型检查"),
    CONVERGENCE_VERIFICATION("收敛核验"),
    RECURSION_DEPTH_CHECK("递归深度检查"),
    LINK_CHECK("链接校验");

    private final String label;

    ProblemVerificationName(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static boolean isValidLabel(String label) {
        return tryFromLabel(label).isPresent();
    }

    public static Optional<ProblemVerificationName> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemVerificationName item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
