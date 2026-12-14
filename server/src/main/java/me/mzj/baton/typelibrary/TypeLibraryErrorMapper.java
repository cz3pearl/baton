package me.mzj.baton.typelibrary;

import me.mzj.baton.lang.db.DbStorageErrorCode;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.library.LibraryErrorCode;
import me.mzj.baton.lang.library.LibraryException;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * 类型库业务错误码到 HTTP 状态码（400 / 404 / 409）与中文说明的统一映射（见 docs/design/type-library-api.md 第二节）。
 */
public final class TypeLibraryErrorMapper {

    private TypeLibraryErrorMapper() {
    }

    public static TypeLibraryApiException fromModelFormat(ModelFormatException ex) {
        Objects.requireNonNull(ex, "ex");
        ModelErrorCode code = ex.code();
        return new TypeLibraryApiException(
                code.name(),
                statusOf(code),
                resolveMessage(ex.getMessage(), defaultMessage(code)),
                ex
        );
    }

    public static TypeLibraryApiException fromLibrary(LibraryException ex) {
        Objects.requireNonNull(ex, "ex");
        LibraryErrorCode code = ex.code();
        return new TypeLibraryApiException(
                code.name(),
                statusOf(code),
                resolveMessage(ex.getMessage(), defaultMessage(code)),
                ex
        );
    }

    public static TypeLibraryApiException fromDbStorage(DbStorageException ex) {
        Objects.requireNonNull(ex, "ex");
        DbStorageErrorCode code = ex.code();
        return new TypeLibraryApiException(
                code.name(),
                statusOf(code),
                resolveMessage(ex.getMessage(), defaultMessage(code)),
                ex
        );
    }

    public static TypeLibraryApiException modelError(ModelErrorCode code, String message) {
        Objects.requireNonNull(code, "code");
        return new TypeLibraryApiException(code.name(), statusOf(code), resolveMessage(message, defaultMessage(code)));
    }

    public static TypeLibraryApiException libraryError(LibraryErrorCode code, String message) {
        Objects.requireNonNull(code, "code");
        return new TypeLibraryApiException(code.name(), statusOf(code), resolveMessage(message, defaultMessage(code)));
    }

    public static TypeLibraryApiException apiError(TypeLibraryApiErrorCode code, String message) {
        Objects.requireNonNull(code, "code");
        return new TypeLibraryApiException(code.name(), statusOf(code), resolveMessage(message, defaultMessage(code)));
    }

    public static HttpStatus statusOf(ModelErrorCode code) {
        return switch (code) {
            case FORMAT_UNSUPPORTED,
                 FORMAT_KEY_MISSING,
                 FORMAT_KEY_UNKNOWN,
                 FORMAT_STRUCTURE_INVALID,
                 FORMAT_VALUE_INVALID,
                 TYPE_INVALID,
                 TYPE_BUILTIN -> HttpStatus.BAD_REQUEST;
            case TYPE_NOT_FOUND -> HttpStatus.NOT_FOUND;
        };
    }

    public static HttpStatus statusOf(LibraryErrorCode code) {
        return switch (code) {
            case DESIGN_NAME_RESERVED,
                 NOT_FINALIZED -> HttpStatus.BAD_REQUEST;
            case DESIGN_NOT_FOUND,
                 DRAFT_NOT_FOUND,
                 TYPE_NOT_FOUND,
                 VERSION_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case DESIGN_NAME_EXISTS,
                 DESIGN_NOT_OPEN,
                 DESIGN_EMPTY,
                 DRAFT_ALREADY_EXISTS,
                 TYPE_ALREADY_EXISTS,
                 VERSION_CANNOT_DELETE,
                 IMPORT_PREVIEW_STALE -> HttpStatus.CONFLICT;
        };
    }

    public static HttpStatus statusOf(DbStorageErrorCode code) {
        return switch (code) {
            case REFERENCE_UNRESOLVED,
                 STORAGE_CONFLICT -> HttpStatus.CONFLICT;
        };
    }

    public static HttpStatus statusOf(TypeLibraryApiErrorCode code) {
        return switch (code) {
            case DRAFT_CHANGED,
                 DESIGN_CHANGED,
                 FINALIZE_PREVIEW_STALE -> HttpStatus.CONFLICT;
        };
    }

    /**
     * 按字符串错误码反查期望的 HTTP 状态码（供接口测试核对所有业务报错的状态码）。
     */
    public static HttpStatus statusOfCode(String errorCode) {
        Objects.requireNonNull(errorCode, "errorCode");
        for (ModelErrorCode c : ModelErrorCode.values()) {
            if (c.name().equals(errorCode)) {
                return statusOf(c);
            }
        }
        for (LibraryErrorCode c : LibraryErrorCode.values()) {
            if (c.name().equals(errorCode)) {
                return statusOf(c);
            }
        }
        for (DbStorageErrorCode c : DbStorageErrorCode.values()) {
            if (c.name().equals(errorCode)) {
                return statusOf(c);
            }
        }
        for (TypeLibraryApiErrorCode c : TypeLibraryApiErrorCode.values()) {
            if (c.name().equals(errorCode)) {
                return statusOf(c);
            }
        }
        throw new IllegalArgumentException("未知的类型库错误码: " + errorCode);
    }

    private static String resolveMessage(String raw, String fallback) {
        return (raw != null && !raw.isBlank()) ? raw : fallback;
    }

    private static String defaultMessage(ModelErrorCode code) {
        return switch (code) {
            case FORMAT_UNSUPPORTED -> "不支持的格式或语言版本";
            case FORMAT_KEY_MISSING -> "请求缺少必填字段";
            case FORMAT_KEY_UNKNOWN -> "请求包含未知字段";
            case FORMAT_STRUCTURE_INVALID -> "请求 JSON 结构不合规范";
            case FORMAT_VALUE_INVALID -> "请求字段取值不合规范";
            case TYPE_INVALID -> "类型名称写法不合法";
            case TYPE_NOT_FOUND -> "未找到指定的类型";
            case TYPE_BUILTIN -> "内置类型不允许执行该操作";
        };
    }

    private static String defaultMessage(LibraryErrorCode code) {
        return switch (code) {
            case DESIGN_NAME_RESERVED -> "设计名称使用了系统保留前缀";
            case DESIGN_NAME_EXISTS -> "设计名称已存在";
            case DESIGN_NOT_FOUND -> "未找到指定的设计";
            case DESIGN_NOT_OPEN -> "目标设计不是进行中状态";
            case DESIGN_EMPTY -> "目标设计内没有草稿";
            case DRAFT_ALREADY_EXISTS -> "该类型已存在进行中的草稿";
            case DRAFT_NOT_FOUND -> "指定设计内未找到该类型的草稿";
            case TYPE_NOT_FOUND -> "未找到该类型的已定稿版本";
            case TYPE_ALREADY_EXISTS -> "该类型已有已定稿版本，须以最新版为底稿新建草稿";
            case NOT_FINALIZED -> "目标类型名须带上已定稿版本号";
            case VERSION_NOT_FOUND -> "未找到指定的已定稿版本";
            case VERSION_CANNOT_DELETE -> "已定稿版本永久保留，不可删除（V9）";
            case IMPORT_PREVIEW_STALE -> "导入预览结果已过期或不匹配，请重新执行导入预览";
        };
    }

    private static String defaultMessage(DbStorageErrorCode code) {
        return switch (code) {
            case REFERENCE_UNRESOLVED -> "定义中存在无法解析的引用";
            case STORAGE_CONFLICT -> "违反类型库约束或文字列宽限制";
        };
    }

    private static String defaultMessage(TypeLibraryApiErrorCode code) {
        return switch (code) {
            case DRAFT_CHANGED -> "该草稿已被修改，与确认时的内容不一致";
            case DESIGN_CHANGED -> "该设计内的草稿清单已变化，与确认时的内容不一致";
            case FINALIZE_PREVIEW_STALE -> "定稿依据已过期或实际结果与预演不一致，请重新预演后再确认定稿";
        };
    }
}
