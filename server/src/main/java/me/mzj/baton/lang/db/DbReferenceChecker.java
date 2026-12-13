package me.mzj.baton.lang.db;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 存储层第 2 步：对整个输入做外键可达性预检（{@link DbStorageErrorCode#REFERENCE_UNRESOLVED}）。
 * 在任何 {@code INSERT} 执行前查完整个输入，确保“格式 → 引用 → 库表约束”顺序严格成立。
 */
final class DbReferenceChecker {

    private DbReferenceChecker() {
    }

    static void checkBuiltinPackage(TypePackage builtinPkg) {
        if (builtinPkg.packageKind() != PackageKind.BUILTIN) {
            throw new IllegalArgumentException("checkBuiltinPackage 仅接受内置包");
        }
        Set<String> builtinNames = new HashSet<>();
        for (ValueTypeEntry vt : builtinPkg.valueTypes()) {
            builtinNames.add(vt.identifier().name());
        }
        for (CompositeTypeDef ct : builtinPkg.types()) {
            builtinNames.add(ct.identifier().format());
        }
        for (CompositeTypeDef ct : builtinPkg.types()) {
            checkCompositeTypeRefs(ct, builtinNames, Set.of(), false);
        }
    }

    static void checkFinalizedAndDesign(
            Connection conn,
            List<FinalizedEntrySpec> finalizedEntries,
            TypePackage optionalDesignPkg
    ) throws SQLException {
        Set<String> builtinNames = queryBuiltinTypeNames(conn);
        Set<String> availableFinalKeys = queryFinalizedVersionKeys(conn);

        for (FinalizedEntrySpec spec : finalizedEntries) {
            if (FinalizedEntryReader.UPGRADE_CASCADE.equals(spec.upgradeReason())) {
                for (StaticTypeRef cause : spec.causes()) {
                    if (!availableFinalKeys.contains(cause.format())) {
                        throw unresolved("级联升级原因版本在库中不存在: " + cause.format());
                    }
                }
            }
            checkCompositeTypeRefs(spec.entry().definition(), builtinNames, availableFinalKeys, false);
            availableFinalKeys.add(spec.entry().fullName() + "@" + spec.entry().version());
        }

        if (optionalDesignPkg != null) {
            if (optionalDesignPkg.packageKind() != PackageKind.DESIGN) {
                throw new IllegalArgumentException("optionalDesignPkg 必须是设计包");
            }
            for (CompositeTypeDef ct : optionalDesignPkg.types()) {
                checkCompositeTypeRefs(ct, builtinNames, availableFinalKeys, true);
            }
        }
    }

    /**
     * 单份草稿的引用检查（2.3）：不带版本的静态类型一律放行，带版本的必须是库中已定稿版本。
     */
    static void checkDraft(Connection conn, CompositeTypeDef draft) throws SQLException {
        checkCompositeTypeRefs(draft, queryBuiltinTypeNames(conn), queryFinalizedVersionKeys(conn), true);
    }

    private static void checkCompositeTypeRefs(
            CompositeTypeDef ct,
            Set<String> builtinNames,
            Set<String> finalKeys,
            boolean allowUnversionedStatic
    ) {
        Set<String> allParamIds = new HashSet<>(ct.params().size());
        for (ParamDef p : ct.params()) {
            allParamIds.add(p.identifier().value());
        }
        Set<String> allFieldIds = new HashSet<>(ct.fields().size());
        for (FieldDef f : ct.fields()) {
            allFieldIds.add(f.identifier().value());
        }

        for (ParamDef p : ct.params()) {
            checkTypeRef(p.type(), builtinNames, finalKeys, allowUnversionedStatic);
        }

        for (FieldDef f : ct.fields()) {
            if (f.refTarget() != null) {
                RefTarget rt = f.refTarget();
                if (rt.param()) {
                    if (!allParamIds.contains(rt.identifier().value())) {
                        throw unresolved("字段 " + f.identifier().format()
                                + " 引用的参数在本类型中不存在: " + rt.format());
                    }
                } else {
                    if (!allFieldIds.contains(rt.identifier().value())) {
                        throw unresolved("字段 " + f.identifier().format()
                                + " 引用的目标字段在本类型中不存在: " + rt.format());
                    }
                }
            } else {
                checkTypeRef(f.type(), builtinNames, finalKeys, allowUnversionedStatic);
            }

            for (ArgumentDef arg : f.arguments()) {
                for (TypeRef lit : TypeLibraryRowMapper.extractArgValueTypeLiterals(arg.value())) {
                    checkTypeRef(lit, builtinNames, finalKeys, allowUnversionedStatic);
                }
            }

            for (CheckDef fc : f.fieldChecks()) {
                if (fc.form() == CheckForm.EXPRESSION) {
                    for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(fc.content())) {
                        checkTypeRef(lit, builtinNames, finalKeys, allowUnversionedStatic);
                    }
                }
            }
        }

        for (CheckDef tc : ct.typeChecks()) {
            if (tc.form() == CheckForm.EXPRESSION) {
                for (TypeRef lit : TypeLibraryRowMapper.extractExpressionTypeLiterals(tc.content())) {
                    checkTypeRef(lit, builtinNames, finalKeys, allowUnversionedStatic);
                }
            }
        }
    }

    private static void checkTypeRef(
            TypeRef ref,
            Set<String> builtinNames,
            Set<String> finalKeys,
            boolean allowUnversionedStatic
    ) {
        switch (ref) {
            case DynamicFieldTypeRef ignored -> {
            }
            case BuiltinTypeRef b -> {
                if (!builtinNames.contains(b.name())) {
                    throw unresolved("引用的内置类型不存在: " + b.format());
                }
            }
            case StaticTypeRef s -> {
                if (s.version() != null) {
                    if (!finalKeys.contains(s.format())) {
                        throw unresolved("引用的已定稿版本不存在: " + s.format());
                    }
                } else if (!allowUnversionedStatic) {
                    throw unresolved("不允许出现不带版本的静态类型引用: " + s.format());
                }
            }
        }
    }

    private static Set<String> queryBuiltinTypeNames(Connection conn) throws SQLException {
        String sql = "SELECT d.full_name FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id WHERE v.status = ?";
        Set<String> out = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_BUILTIN);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    private static Set<String> queryFinalizedVersionKeys(Connection conn) throws SQLException {
        String sql = "SELECT d.full_name, v.version_no FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id WHERE v.status = ?";
        Set<String> out = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1) + "@" + rs.getInt(2));
                }
            }
        }
        return out;
    }

    private static DbStorageException unresolved(String message) {
        return new DbStorageException(DbStorageErrorCode.REFERENCE_UNRESOLVED, message);
    }
}
