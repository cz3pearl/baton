package me.mzj.baton.lang.ai;

import java.util.Objects;
import java.util.Optional;

/**
 * 规范第六部分“AI 调用规范”全部 17 种调用种类枚举（生成类 7 种 + 判断类 10 种）。
 * <p>
 * 作为假 AI 脚本 {@code baton-fake-ai/1} 格式层、提示词资源路由与 {@code ai_call_log} 框架日志的单一名称真源。
 */
public enum AiCallKind {
    // ---- 生成类（7 种） ----
    EXTRACT("抽取", "extract", Category.GENERATION),
    SELECT("选择", "select", Category.GENERATION),
    LOCATE_SOURCE("定位出处", "locate_source", Category.GENERATION),
    LIST_ITEMS("列项", "list_items", Category.GENERATION),
    INFER("推断", "infer", Category.GENERATION),
    DYNAMIC_DEFINE("动态定义", "dynamic_define", Category.GENERATION),
    GENERATE_GUIDE_QUESTION("生成引导问题", "generate_guide_question", Category.GENERATION),

    // ---- 判断类（10 种） ----
    FIELD_CHECK_NL("字段校验（自然语言）", "field_check_nl", Category.JUDGMENT),
    TYPE_CHECK_NL("类型校验（自然语言）", "type_check_nl", Category.JUDGMENT),
    VERIFY_INFERENCE("推断核验", "verify_inference", Category.JUDGMENT),
    VERIFY_LOOKBACK_ATTRIBUTION("回查核验（归属）", "verify_lookback_attribution", Category.JUDGMENT),
    VERIFY_LIST_COMPLETENESS("列全核验", "verify_list_completeness", Category.JUDGMENT),
    VERIFY_RECONSTRUCTION("还原检查", "verify_reconstruction", Category.JUDGMENT),
    VERIFY_DYNAMIC_DEF_RECONSTRUCTION("动态定义的还原检查", "verify_dynamic_def_reconstruction", Category.JUDGMENT),
    DIAGNOSE_DEFINITION_FAILURE("定义失败的排查", "diagnose_definition_failure", Category.JUDGMENT),
    VERIFY_CONVERGENCE("收敛核验", "verify_convergence", Category.JUDGMENT),
    DETERMINE_IMPACT_SCOPE("影响范围判定", "determine_impact_scope", Category.JUDGMENT);

    public enum Category {
        GENERATION,
        JUDGMENT
    }

    private final String label;
    private final String slug;
    private final Category category;

    AiCallKind(String label, String slug, Category category) {
        this.label = Objects.requireNonNull(label, "label");
        this.slug = Objects.requireNonNull(slug, "slug");
        this.category = Objects.requireNonNull(category, "category");
    }

    public String label() {
        return label;
    }

    public String slug() {
        return slug;
    }

    public Category category() {
        return category;
    }

    public boolean isGeneration() {
        return category == Category.GENERATION;
    }

    public boolean isJudgment() {
        return category == Category.JUDGMENT;
    }

    public static Optional<AiCallKind> tryFromLabel(String label) {
        if (label == null || label.isEmpty()) {
            return Optional.empty();
        }
        for (AiCallKind item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
