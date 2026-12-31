package me.mzj.baton.execution;

import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import org.springframework.http.HttpStatus;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 链接、执行计划与阶段 5/6 执行运行业务错误码（{@link LinkErrorCode} 14 项 + {@link ExecutionPlanApiErrorCode} 4 项
 * + 业务可达 {@link RunErrorCode} 28 项，去重后共 37 项：400 14 项、404 7 项、409 14 项、502 2 项）
 * 到 HTTP 状态码与默认中文说明的无 {@code default} 分支穷尽映射（见 {@code docs/design/execution-plan-api.md} 第二节）。
 */
public final class ExecutionPlanErrorMapper {

    private static final Set<String> ALL_REACHABLE_CODES = buildAllReachableCodes();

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

    public static ExecutionPlanApiException fromRun(RunException ex) {
        Objects.requireNonNull(ex, "ex");
        RunErrorCode code = ex.errorCode();
        HttpStatus status = statusOf(code);
        return new ExecutionPlanApiException(
                code.name(),
                status,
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

    public static ExecutionPlanApiException runError(RunErrorCode code, String message) {
        Objects.requireNonNull(code, "code");
        HttpStatus status = statusOf(code);
        return new ExecutionPlanApiException(
                code.name(),
                status,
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
                 EXECUTION_STATE_CHANGED,
                 DYNAMIC_TYPE_NOT_SUPPORTED,
                 DEFAULT_MODEL_NOT_CONFIGURED -> HttpStatus.CONFLICT;
        };
    }

    public static HttpStatus statusOf(RunErrorCode code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case FORMAT_STRUCTURE_INVALID,
                 FORMAT_KEY_UNKNOWN,
                 FORMAT_KEY_MISSING,
                 FORMAT_VALUE_INVALID,
                 EXECUTION_ID_INVALID,
                 PROBLEM_ID_INVALID,
                 IDENTIFIER_INVALID,
                 INSTANCE_POSITION_INVALID,
                 DEF_POSITION_INVALID,
                 MATERIAL_POSITION_INVALID,
                 MATERIAL_CONTENT_EMPTY -> HttpStatus.BAD_REQUEST;
            case EXECUTION_NOT_FOUND,
                 PLAN_NOT_FOUND,
                 PROBLEM_NOT_FOUND,
                 FIELD_NOT_DECLARED,
                 MATERIAL_DOC_NOT_FOUND,
                 MODEL_INSTANCE_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case EXECUTION_STATE_INVALID,
                 ENTRY_PARAMS_UNBOUND,
                 ROOT_INSTANCE_NOT_FOUND,
                 NO_GUIDANCE_PENDING,
                 PROBLEM_NOT_AWAITING_GUIDE,
                 MISSING_CONFIRMATION_STALE,
                 MATERIAL_RANGE_OUT_OF_BOUNDS,
                 STORAGE_CONFLICT,
                 MODEL_INSTANCE_DISABLED -> HttpStatus.CONFLICT;
            case AI_INVOCATION_FAILED,
                 AI_OUTPUT_INVALID -> HttpStatus.BAD_GATEWAY;
            case STEP_SCRIPT_INVALID,
                 STEP_SCRIPT_NO_MATCH,
                 FAKE_AI_SCRIPT_INVALID,
                 FAKE_AI_NO_MATCH -> throw new IllegalStateException(
                    "验证台测试专用错误码严禁泄漏至业务 HTTP 接口: " + code
            );
        };
    }

    public static boolean isTestOnlyRunCode(RunErrorCode code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case STEP_SCRIPT_INVALID,
                 STEP_SCRIPT_NO_MATCH,
                 FAKE_AI_SCRIPT_INVALID,
                 FAKE_AI_NO_MATCH -> true;
            case FORMAT_STRUCTURE_INVALID,
                 FORMAT_KEY_UNKNOWN,
                 FORMAT_KEY_MISSING,
                 FORMAT_VALUE_INVALID,
                 EXECUTION_ID_INVALID,
                 PROBLEM_ID_INVALID,
                 IDENTIFIER_INVALID,
                 INSTANCE_POSITION_INVALID,
                 DEF_POSITION_INVALID,
                 MATERIAL_POSITION_INVALID,
                 MATERIAL_CONTENT_EMPTY,
                 EXECUTION_NOT_FOUND,
                 PLAN_NOT_FOUND,
                 EXECUTION_STATE_INVALID,
                 ENTRY_PARAMS_UNBOUND,
                 ROOT_INSTANCE_NOT_FOUND,
                 NO_GUIDANCE_PENDING,
                 PROBLEM_NOT_FOUND,
                 PROBLEM_NOT_AWAITING_GUIDE,
                 FIELD_NOT_DECLARED,
                 MISSING_CONFIRMATION_STALE,
                 MATERIAL_DOC_NOT_FOUND,
                 MATERIAL_RANGE_OUT_OF_BOUNDS,
                 STORAGE_CONFLICT,
                 MODEL_INSTANCE_NOT_FOUND,
                 MODEL_INSTANCE_DISABLED,
                 AI_INVOCATION_FAILED,
                 AI_OUTPUT_INVALID -> false;
        };
    }

    /**
     * 返回 `/api/executions/*` 全部 37 项业务可达错误码名称不可变有序集合。
     */
    public static Set<String> allReachableCodes() {
        return ALL_REACHABLE_CODES;
    }

    /**
     * 按字符串错误码反查期望的 HTTP 状态码（供接口测试交叉核对 37 项业务可达错误码映射；
     * 传入 4 项测试专用错误码时显式抛 {@link IllegalStateException}，未知字符串抛 {@link IllegalArgumentException}）。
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
        for (RunErrorCode c : RunErrorCode.values()) {
            if (c.name().equals(errorCode)) {
                return statusOf(c);
            }
        }
        throw new IllegalArgumentException("未知的链接与执行错误码: " + errorCode);
    }

    private static Set<String> buildAllReachableCodes() {
        Set<String> codes = new LinkedHashSet<>();
        for (LinkErrorCode c : LinkErrorCode.values()) {
            codes.add(c.name());
        }
        for (ExecutionPlanApiErrorCode c : ExecutionPlanApiErrorCode.values()) {
            codes.add(c.name());
        }
        for (RunErrorCode c : RunErrorCode.values()) {
            if (!isTestOnlyRunCode(c)) {
                codes.add(c.name());
            }
        }
        return Collections.unmodifiableSet(codes);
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
            case DYNAMIC_TYPE_NOT_SUPPORTED -> "当前阶段暂不支持执行含动态类型槽位或动态字段的执行计划";
            case DEFAULT_MODEL_NOT_CONFIGURED -> "尚未配置系统默认模型调用实例";
        };
    }

    private static String defaultMessage(RunErrorCode code) {
        return switch (code) {
            case FORMAT_STRUCTURE_INVALID -> "请求 JSON 结构不合规范";
            case FORMAT_KEY_UNKNOWN -> "请求包含未知字段";
            case FORMAT_KEY_MISSING -> "请求缺少必填字段";
            case FORMAT_VALUE_INVALID -> "请求字段取值不合规范";
            case EXECUTION_ID_INVALID -> "执行标识写法不合实例标识规范";
            case PROBLEM_ID_INVALID -> "问题标识写法不合规范";
            case IDENTIFIER_INVALID -> "字段标识符写法不合标识符规范";
            case INSTANCE_POSITION_INVALID -> "实例位置写法不合规范";
            case DEF_POSITION_INVALID -> "定义位置写法不合规范";
            case MATERIAL_POSITION_INVALID -> "素材位置写法不合规范";
            case MATERIAL_CONTENT_EMPTY -> "原始素材正文不能为空、纯空白或包含空字符";
            case EXECUTION_NOT_FOUND -> "未找到指定的执行记录";
            case PLAN_NOT_FOUND -> "该执行记录未保存执行计划快照";
            case EXECUTION_STATE_INVALID -> "目标执行当前所处状态不允许执行该操作";
            case ENTRY_PARAMS_UNBOUND -> "单环节执行暂不支持携带未绑定的入口依据参数";
            case ROOT_INSTANCE_NOT_FOUND -> "目标执行不存在未作废的存活根复合实例";
            case NO_GUIDANCE_PENDING -> "当前执行活跃实例树不存在待引导问题";
            case PROBLEM_NOT_FOUND -> "本执行中未找到指定的问题记录";
            case PROBLEM_NOT_AWAITING_GUIDE -> "指定的问题当前不处于活跃待引导状态";
            case FIELD_NOT_DECLARED -> "提问实例类型未声明指定的字段";
            case MISSING_CONFIRMATION_STALE -> "待确认的暂缺字段或暂缓校验清单已变化，请刷新最新运行状态后重新确认";
            case MATERIAL_DOC_NOT_FOUND -> "本执行中未找到所引用的素材文档";
            case MATERIAL_RANGE_OUT_OF_BOUNDS -> "素材字符区间超出对应文档总字符数";
            case STORAGE_CONFLICT -> "违反运行表约束或字段列宽上限";
            case MODEL_INSTANCE_NOT_FOUND -> "未找到指定的模型调用实例";
            case MODEL_INSTANCE_DISABLED -> "模型调用实例或关联通道当前未启用或不可用";
            case AI_INVOCATION_FAILED -> "底层大模型调用失败";
            case AI_OUTPUT_INVALID -> "大模型回复未通过输出契约或原文引文定位校验";
            case STEP_SCRIPT_INVALID,
                 STEP_SCRIPT_NO_MATCH,
                 FAKE_AI_SCRIPT_INVALID,
                 FAKE_AI_NO_MATCH -> throw new IllegalStateException(
                    "验证台测试专用错误码严禁泄漏至业务 HTTP 接口: " + code
            );
        };
    }
}
