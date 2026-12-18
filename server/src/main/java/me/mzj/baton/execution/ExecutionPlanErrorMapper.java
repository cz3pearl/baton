package me.mzj.baton.execution;

import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * 链接与执行计划业务错误码（{@link LinkErrorCode} 14 项 + {@link ExecutionPlanApiErrorCode} 2 项，共 16 项）
 * 到 HTTP 状态码（400 / 404 / 409）与默认中文说明的无 {@code default} 分支穷尽映射（见 {@code docs/design/execution-plan-api.md} 第二节）。
 */
public final class ExecutionPlanErrorMapper {

    private ExecutionPlanErrorMapper() {
    }

    public static ExecutionPlanApiException fromLink(LinkException ex) {
        Objects.requireNonNull(ex, "ex");
        LinkErrorCode code = ex.code();
        return new ExecutionPlanApiException(
                code.name(),
                statusOf(code),
                resolveMessage(ex.getMessage(), defaultMessage(code)),
                ex
        );
    }

    public static ExecutionPlanApiException linkError(LinkErrorCode code, String message) {
        Objects.requireNonNull(code, "code");
        return new ExecutionPlanApiException(
                code.name(),
                statusOf(code),
                resolveMessage(message, defaultMessage(code))
        );
    }

    public static ExecutionPlanApiException apiError(ExecutionPlanApiErrorCode code, String message) {
        Objects.requireNonNull(code, "code");
        return new ExecutionPlanApiException(
                code.name(),
                statusOf(code),
                resolveMessage(message, defaultMessage(code))
        );
    }

    public static HttpStatus statusOf(LinkErrorCode code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case FORMAT_STRUCTURE_INVALID,
                 FORMAT_KEY_UNKNOWN,
                 FORMAT_KEY_MISSING,
                 FORMAT_VALUE_INVALID,
                 IDENTIFIER_INVALID,
                 TYPE_INVALID,
                 TYPE_BUILTIN,
                 NOT_FINALIZED,
                 EXECUTION_ID_INVALID -> HttpStatus.BAD_REQUEST;
            case VERSION_NOT_FOUND,
                 EXECUTION_NOT_FOUND,
                 PLAN_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case STORAGE_CONFLICT,
                 EXECUTION_ALREADY_ENDED -> HttpStatus.CONFLICT;
        };
    }

    public static HttpStatus statusOf(ExecutionPlanApiErrorCode code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case PLAN_PREVIEW_STALE,
                 EXECUTION_STATE_CHANGED -> HttpStatus.CONFLICT;
        };
    }

    /**
     * 按字符串错误码反查期望的 HTTP 状态码（供接口测试交叉核对 16 项错误码映射）。
     */
    public static HttpStatus statusOfCode(String errorCode) {
        Objects.requireNonNull(errorCode, "errorCode");
        for (LinkErrorCode c : LinkErrorCode.values()) {
            if (c.name().equals(errorCode)) {
                return statusOf(c);
            }
        }
        for (ExecutionPlanApiErrorCode c : ExecutionPlanApiErrorCode.values()) {
            if (c.name().equals(errorCode)) {
                return statusOf(c);
            }
        }
        throw new IllegalArgumentException("未知的链接与执行计划错误码: " + errorCode);
    }

    private static String resolveMessage(String raw, String fallback) {
        return (raw != null && !raw.isBlank()) ? raw : fallback;
    }

    private static String defaultMessage(LinkErrorCode code) {
        return switch (code) {
            case FORMAT_STRUCTURE_INVALID -> "请求 JSON 结构不合规范";
            case FORMAT_KEY_UNKNOWN -> "请求包含未知字段";
            case FORMAT_KEY_MISSING -> "请求缺少必填字段";
            case FORMAT_VALUE_INVALID -> "请求字段取值不合规范";
            case IDENTIFIER_INVALID -> "环节标识写法不合标识符规范";
            case TYPE_INVALID -> "入口类型名称写法不合法";
            case TYPE_BUILTIN -> "内置类型不允许作为执行入口";
            case NOT_FINALIZED -> "入口类型须带上已定稿版本号";
            case EXECUTION_ID_INVALID -> "执行标识写法不合实例标识规范";
            case VERSION_NOT_FOUND -> "未找到指定的已定稿入口类型版本";
            case EXECUTION_NOT_FOUND -> "未找到指定的执行记录";
            case PLAN_NOT_FOUND -> "该执行记录未保存执行计划快照";
            case STORAGE_CONFLICT -> "违反运行表约束或字段列宽上限";
            case EXECUTION_ALREADY_ENDED -> "该执行已处于已结束状态，不能再次作废";
        };
    }

    private static String defaultMessage(ExecutionPlanApiErrorCode code) {
        return switch (code) {
            case PLAN_PREVIEW_STALE -> "执行计划预览结果已过期，请重新预览后再确认保存";
            case EXECUTION_STATE_CHANGED -> "目标执行的当前状态已发生变化，与确认时的依据不一致";
        };
    }
}
