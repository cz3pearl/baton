package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryKeys.DbTypeRef;
import me.mzj.baton.lang.db.TypeLibraryKeys.DesignKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.LiteralOwner;
import me.mzj.baton.lang.db.TypeLibraryKeys.ParamKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeDefKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeVersionKey;

import java.util.List;
import java.util.Objects;

/**
 * 与 {@code docs/design/db/type-library.sql} 的 10 张表一一对应的行记录模型。
 * <p>
 * 所有记录在构造时即核对库表关键列不变量（如 {@code chk_type_field_value_mode}），
 * 保证第一遍插入（含向前/自引用字段的占位行）在落表瞬间即满足全部数据库 CHECK 与外键约束。
 */
public final class TypeLibraryRows {

    private TypeLibraryRows() {
    }

    /**
     * {@code type_design} 表的一行。
     */
    public record DesignRow(
            String name,
            String description,
            String status,
            boolean hasFinalizedAt
    ) {
        public DesignRow {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(status, "status");
        }
    }

    /**
     * {@code type_def} 表的一行。
     */
    public record TypeDefRow(
            String fullName,
            String kind
    ) {
        public TypeDefRow {
            Objects.requireNonNull(fullName, "fullName");
            Objects.requireNonNull(kind, "kind");
        }
    }

    /**
     * {@code type_version} 表的一行。
     */
    public record TypeVersionRow(
            TypeDefKey type,
            String status,
            Integer versionNo,
            Integer unversionedMarker,
            String category,
            DesignKey design,
            Integer packageSeq,
            String name,
            String description,
            String sentence,
            String languageVersion,
            String changeNote,
            String upgradeReason,
            int deprecated,
            boolean hasFinalizedAt
    ) {
        public TypeVersionRow {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(languageVersion, "languageVersion");
            if (deprecated != 0 && deprecated != 1) {
                throw new IllegalArgumentException("deprecated 仅允许 0 或 1: " + deprecated);
            }
        }

        public TypeVersionKey key() {
            if (DbCodes.STATUS_FINAL.equals(status)) {
                return TypeVersionKey.finalized(type.fullName(), versionNo);
            }
            return new TypeVersionKey(type.fullName(), status, null);
        }
    }

    /**
     * {@code type_version_cause} 表的一行。
     */
    public record VersionCauseRow(
            TypeVersionKey version,
            int seq,
            TypeVersionKey causeVersion
    ) {
        public VersionCauseRow {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(causeVersion, "causeVersion");
            if (seq < 1) {
                throw new IllegalArgumentException("seq 必须 >= 1: " + seq);
            }
        }
    }

    /**
     * {@code type_param} 表的一行。
     */
    public record ParamRow(
            TypeVersionKey version,
            int seq,
            String identifier,
            String name,
            String quantity,
            DbTypeRef typeRef
    ) {
        public ParamRow {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(identifier, "identifier");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(quantity, "quantity");
            Objects.requireNonNull(typeRef, "typeRef");
            if (DbCodes.REF_KIND_DYNAMIC.equals(typeRef.kind())) {
                throw new IllegalArgumentException("依据参数不能使用 DYNAMIC 类型引用: " + identifier);
            }
        }
    }

    /**
     * {@code type_field} 表的第一遍插入行（构造时强制满足 {@code chk_type_field_value_mode}）。
     */
    public record FieldRow(
            TypeVersionKey version,
            int seq,
            String identifier,
            String name,
            String quantity,
            Integer minItems,
            Integer maxItems,
            String valueMode,
            DbTypeRef typeRef,
            FieldKey refField,
            ParamKey refParam,
            String description
    ) {
        public FieldRow {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(identifier, "identifier");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(quantity, "quantity");
            Objects.requireNonNull(valueMode, "valueMode");
            if (DbCodes.VALUE_MODE_TYPE.equals(valueMode)) {
                Objects.requireNonNull(typeRef, "value_mode='TYPE' 时必须提供合法 typeRef");
                if (refField != null || refParam != null) {
                    throw new IllegalArgumentException("value_mode='TYPE' 时 refField 与 refParam 必须为空");
                }
            } else if (DbCodes.VALUE_MODE_REF.equals(valueMode)) {
                if (typeRef != null) {
                    throw new IllegalArgumentException("value_mode='REF' 时 typeRef 必须为空");
                }
                if ((refField == null) == (refParam == null)) {
                    throw new IllegalArgumentException(
                            "value_mode='REF' 时必须且只能指定 refField 或 refParam 之一（满足 chk_type_field_value_mode）: "
                                    + identifier
                    );
                }
            } else {
                throw new IllegalArgumentException("非法 value_mode: " + valueMode);
            }
        }
    }

    /**
     * 当草稿中字段的 {@code ref_target} 指向排在后面的字段或指向自己时：
     * 第一遍已按合法 {@code value_mode='TYPE'}（{@code DRAFT} 指向所属 {@code type_def}）占位落表；
     * 同一版本的全部字段插入完毕后，执行此第二遍更新改为 {@code value_mode='REF'}、清空类型四列并回填 {@code ref_field_id}。
     */
    public record DeferredFieldRefUpdate(
            FieldKey field,
            FieldKey targetField
    ) {
        public DeferredFieldRefUpdate {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(targetField, "targetField");
        }
    }

    /**
     * {@code type_field_arg} 表的一行。
     */
    public record FieldArgRow(
            FieldKey field,
            int seq,
            String paramIdentifier,
            String valueText
    ) {
        public FieldArgRow {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(paramIdentifier, "paramIdentifier");
            Objects.requireNonNull(valueText, "valueText");
        }
    }

    /**
     * {@code type_check} 表的一行。
     */
    public record TypeCheckRow(
            TypeVersionKey version,
            int seq,
            String form,
            String content
    ) {
        public TypeCheckRow {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(form, "form");
            Objects.requireNonNull(content, "content");
        }
    }

    /**
     * {@code type_field_check} 表的一行。
     */
    public record FieldCheckRow(
            FieldKey field,
            int seq,
            String scope,
            String form,
            String content
    ) {
        public FieldCheckRow {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(form, "form");
            Objects.requireNonNull(content, "content");
        }
    }

    /**
     * {@code type_literal_ref} 表的一行。
     */
    public record LiteralRefRow(
            LiteralOwner owner,
            String literalText,
            DbTypeRef ref
    ) {
        public LiteralRefRow {
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(literalText, "literalText");
            Objects.requireNonNull(ref, "ref");
            if (DbCodes.REF_KIND_DYNAMIC.equals(ref.kind())) {
                throw new IllegalArgumentException("type_literal_ref 不能是 DYNAMIC 引用: " + literalText);
            }
        }
    }

    /**
     * 单个复合类型版本（内置复合类型、草稿或已定稿版本）的下属表行集合（固定插入与回填顺序）。
     */
    public record VersionChildrenRows(
            TypeVersionKey version,
            List<ParamRow> params,
            List<FieldRow> fields,
            List<DeferredFieldRefUpdate> deferredFieldRefUpdates,
            List<FieldArgRow> fieldArgs,
            List<FieldCheckRow> fieldChecks,
            List<TypeCheckRow> typeChecks,
            List<LiteralRefRow> literalRefs
    ) {
        public VersionChildrenRows {
            Objects.requireNonNull(version, "version");
            params = List.copyOf(params);
            fields = List.copyOf(fields);
            deferredFieldRefUpdates = List.copyOf(deferredFieldRefUpdates);
            fieldArgs = List.copyOf(fieldArgs);
            fieldChecks = List.copyOf(fieldChecks);
            typeChecks = List.copyOf(typeChecks);
            literalRefs = List.copyOf(literalRefs);
        }
    }

    /**
     * 一个包或条目的完整可落表批次（按外键依赖顺序排列）。
     */
    public record MappedRowBatch(
            List<DesignRow> designs,
            List<TypeDefRow> typeDefs,
            List<TypeVersionRow> typeVersions,
            List<VersionCauseRow> versionCauses,
            List<VersionChildrenRows> childrenByVersion
    ) {
        public MappedRowBatch {
            designs = List.copyOf(designs);
            typeDefs = List.copyOf(typeDefs);
            typeVersions = List.copyOf(typeVersions);
            versionCauses = List.copyOf(versionCauses);
            childrenByVersion = List.copyOf(childrenByVersion);
        }
    }
}
