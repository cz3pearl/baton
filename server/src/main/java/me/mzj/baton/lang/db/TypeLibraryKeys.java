package me.mzj.baton.lang.db;

import java.util.Objects;

/**
 * 类型库各表的自然唯一键与类型引用四列值对象（不依赖数据库自增数字主键 {@code id}）：
 * <ul>
 *   <li>2.1 的种子 SQL 生成器把这些唯一键渲染为外键标量子查询；</li>
 *   <li>2.2 的 JDBC 存取层按这些唯一键解析或缓存对应的行 {@code id}。</li>
 * </ul>
 */
public final class TypeLibraryKeys {

    private TypeLibraryKeys() {
    }

    /**
     * 对应 {@code uk_type_design_name (name)}。
     */
    public record DesignKey(String name) {
        public DesignKey {
            Objects.requireNonNull(name, "name");
        }
    }

    /**
     * 对应 {@code uk_type_def_full_name (full_name)}。
     */
    public record TypeDefKey(String fullName) {
        public TypeDefKey {
            Objects.requireNonNull(fullName, "fullName");
        }
    }

    /**
     * 对应 {@code type_version} 的唯一键：
     * <ul>
     *   <li>{@code BUILTIN} 或 {@code DRAFT}：由 {@code (fullName, unversioned_marker=1)} 唯一确定；</li>
     *   <li>{@code FINAL}：由 {@code (fullName, versionNo)} 唯一确定。</li>
     * </ul>
     */
    public record TypeVersionKey(String fullName, String status, Integer versionNo) {
        public TypeVersionKey {
            Objects.requireNonNull(fullName, "fullName");
            Objects.requireNonNull(status, "status");
            if (DbCodes.STATUS_FINAL.equals(status)) {
                if (versionNo == null || versionNo < 1) {
                    throw new IllegalArgumentException("FINAL 版本键必须指定 >= 1 的 versionNo");
                }
            } else if (DbCodes.STATUS_BUILTIN.equals(status) || DbCodes.STATUS_DRAFT.equals(status)) {
                if (versionNo != null) {
                    throw new IllegalArgumentException(status + " 版本键不能携带 versionNo");
                }
            } else {
                throw new IllegalArgumentException("非法版本状态: " + status);
            }
        }

        public static TypeVersionKey builtin(String fullName) {
            return new TypeVersionKey(fullName, DbCodes.STATUS_BUILTIN, null);
        }

        public static TypeVersionKey draft(String fullName) {
            return new TypeVersionKey(fullName, DbCodes.STATUS_DRAFT, null);
        }

        public static TypeVersionKey finalized(String fullName, int versionNo) {
            return new TypeVersionKey(fullName, DbCodes.STATUS_FINAL, versionNo);
        }
    }

    /**
     * 对应 {@code uk_type_param_identifier (version_id, identifier)}。
     */
    public record ParamKey(TypeVersionKey version, String identifier) {
        public ParamKey {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(identifier, "identifier");
        }
    }

    /**
     * 对应 {@code uk_type_field_identifier (version_id, identifier)}。
     */
    public record FieldKey(TypeVersionKey version, String identifier) {
        public FieldKey {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(identifier, "identifier");
        }
    }

    /**
     * 对应 {@code uk_type_field_arg_param (field_id, param_identifier)}。
     */
    public record FieldArgKey(FieldKey field, String paramIdentifier) {
        public FieldArgKey {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(paramIdentifier, "paramIdentifier");
        }
    }

    /**
     * 对应 {@code uk_type_check_seq (version_id, seq)}。
     */
    public record TypeCheckKey(TypeVersionKey version, int seq) {
        public TypeCheckKey {
            Objects.requireNonNull(version, "version");
            if (seq < 1) {
                throw new IllegalArgumentException("seq 必须 >= 1: " + seq);
            }
        }
    }

    /**
     * 对应 {@code uk_type_field_check_seq (field_id, seq)}。
     */
    public record FieldCheckKey(FieldKey field, int seq) {
        public FieldCheckKey {
            Objects.requireNonNull(field, "field");
            if (seq < 1) {
                throw new IllegalArgumentException("seq 必须 >= 1: " + seq);
            }
        }
    }

    /**
     * 类型引用四列统一表示：{@code type_ref_kind}、{@code type_version_ref_id}、{@code type_def_ref_id}、{@code type_path}。
     */
    public record DbTypeRef(
            String kind,
            TypeVersionKey typeVersionRef,
            TypeDefKey typeDefRef,
            String typePath
    ) {
        public DbTypeRef {
            Objects.requireNonNull(kind, "kind");
            switch (kind) {
                case DbCodes.REF_KIND_VERSION -> {
                    Objects.requireNonNull(typeVersionRef, "VERSION 引用必须有 typeVersionRef");
                    if (typeDefRef != null || typePath != null) {
                        throw new IllegalArgumentException("VERSION 引用的 typeDefRef 与 typePath 必须为空");
                    }
                }
                case DbCodes.REF_KIND_DRAFT -> {
                    Objects.requireNonNull(typeDefRef, "DRAFT 引用必须有 typeDefRef");
                    if (typeVersionRef != null || typePath != null) {
                        throw new IllegalArgumentException("DRAFT 引用的 typeVersionRef 与 typePath 必须为空");
                    }
                }
                case DbCodes.REF_KIND_DYNAMIC -> {
                    Objects.requireNonNull(typePath, "DYNAMIC 引用必须有 typePath");
                    if (typePath.isEmpty() || typeVersionRef != null || typeDefRef != null) {
                        throw new IllegalArgumentException("DYNAMIC 引用的 typePath 必须非空且外键列为空");
                    }
                }
                default -> throw new IllegalArgumentException("未知的 type_ref_kind: " + kind);
            }
        }

        public static DbTypeRef version(TypeVersionKey versionRef) {
            return new DbTypeRef(DbCodes.REF_KIND_VERSION, versionRef, null, null);
        }

        public static DbTypeRef draft(TypeDefKey typeDefRef) {
            return new DbTypeRef(DbCodes.REF_KIND_DRAFT, null, typeDefRef, null);
        }

        public static DbTypeRef dynamicPath(String path) {
            return new DbTypeRef(DbCodes.REF_KIND_DYNAMIC, null, null, path);
        }
    }

    /**
     * {@code type_literal_ref} 的三选一归属对象（类型校验、字段校验或传参）。
     */
    public sealed interface LiteralOwner
            permits LiteralOwner.OfTypeCheck, LiteralOwner.OfFieldCheck, LiteralOwner.OfFieldArg {

        record OfTypeCheck(TypeCheckKey check) implements LiteralOwner {
            public OfTypeCheck {
                Objects.requireNonNull(check, "check");
            }
        }

        record OfFieldCheck(FieldCheckKey fieldCheck) implements LiteralOwner {
            public OfFieldCheck {
                Objects.requireNonNull(fieldCheck, "fieldCheck");
            }
        }

        record OfFieldArg(FieldArgKey arg) implements LiteralOwner {
            public OfFieldArg {
                Objects.requireNonNull(arg, "arg");
            }
        }
    }
}
