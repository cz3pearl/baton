package me.mzj.baton.lang.eval;

/**
 * 无状态表达式求值能力 {@code eval.expression} 的全部 9 个错误码（计划 4.3，docs/tests/README.md 第三节第 8 小节）。
 */
public enum EvalErrorCode {
    FORMAT_STRUCTURE_INVALID,
    FORMAT_KEY_UNKNOWN,
    FORMAT_KEY_MISSING,
    FORMAT_VALUE_INVALID,
    EXPRESSION_INVALID,
    EVAL_BINDING_INVALID,
    EVAL_NAME_UNRESOLVED,
    EVAL_TYPE_INVALID,
    EVAL_PENDING_TYPE_INCOMPATIBLE
}
