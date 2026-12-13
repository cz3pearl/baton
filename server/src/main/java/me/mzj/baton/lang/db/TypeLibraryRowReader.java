package me.mzj.baton.lang.db;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckScope;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.DesignInfo;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.ListSpec;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * {@link TypeLibraryRowMapper} 的严格逆映射（10 张表行 → 领域定义模型）：
 * 所有类型引用、字段/参数引用目标及级联升级原因均严格通过数据库外键关联还原，绝不缓存或直回原输入。
 */
final class TypeLibraryRowReader {

    private TypeLibraryRowReader() {
    }

    static TypePackage readBuiltinPackage(Connection conn) throws SQLException {
        String sql = "SELECT v.id, v.category, d.full_name, v.name, v.description, v.language_version "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.status = ? "
                + "ORDER BY v.package_seq ASC";
        List<ValueTypeEntry> valueTypes = new ArrayList<>();
        List<CompositeTypeDef> compositeTypes = new ArrayList<>();
        String langVerText = null;

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_BUILTIN);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long versionId = rs.getLong(1);
                    String category = rs.getString(2);
                    String fullName = rs.getString(3);
                    String name = rs.getString(4);
                    String description = rs.getString(5);
                    String rowLangVer = rs.getString(6);
                    if (langVerText == null) {
                        langVerText = rowLangVer;
                    } else if (!langVerText.equals(rowLangVer)) {
                        throw new IllegalStateException(
                                "内置包存在不一致的 language_version: " + langVerText + " vs " + rowLangVer
                        );
                    }
                    BuiltinTypeRef builtinId = expectBuiltinRef(fullName);
                    if (DbCodes.CATEGORY_VALUE.equals(category)) {
                        valueTypes.add(new ValueTypeEntry(builtinId, name, description));
                    } else if (DbCodes.CATEGORY_COMPOSITE.equals(category)) {
                        compositeTypes.add(readCompositeTypeDef(conn, versionId, builtinId));
                    } else {
                        throw new IllegalStateException("未知的内置类型 category: " + category);
                    }
                }
            }
        }

        if (langVerText == null) {
            throw new IllegalStateException("数据库中未找到任何 status='BUILTIN' 的内置类型记录");
        }
        return new TypePackage(
                parseLanguageVersion(langVerText),
                PackageKind.BUILTIN,
                null,
                valueTypes,
                compositeTypes
        );
    }

    static TypePackage readDesignPackage(Connection conn, long designId) throws SQLException {
        DesignInfo designInfo;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT name, description FROM type_design WHERE id = ?")) {
            ps.setLong(1, designId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("未找到 design_id=" + designId + " 的设计记录");
                }
                designInfo = new DesignInfo(rs.getString(1), rs.getString(2));
            }
        }

        String sql = "SELECT v.id, d.full_name, v.language_version "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.design_id = ? AND v.status = ? "
                + "ORDER BY v.package_seq ASC";
        List<CompositeTypeDef> types = new ArrayList<>();
        String langVerText = null;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, designId);
            ps.setString(2, DbCodes.STATUS_DRAFT);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long versionId = rs.getLong(1);
                    String fullName = rs.getString(2);
                    String rowLangVer = rs.getString(3);
                    if (langVerText == null) {
                        langVerText = rowLangVer;
                    } else if (!langVerText.equals(rowLangVer)) {
                        throw new IllegalStateException(
                                "设计包存在不一致的 language_version: " + langVerText + " vs " + rowLangVer
                        );
                    }
                    types.add(readCompositeTypeDef(conn, versionId, expectUnversionedStaticRef(fullName)));
                }
            }
        }
        if (langVerText == null) {
            throw new IllegalStateException("设计 " + designInfo.name() + " 中没有草稿类型记录");
        }
        return new TypePackage(
                parseLanguageVersion(langVerText),
                PackageKind.DESIGN,
                designInfo,
                List.of(),
                types
        );
    }

    static TypePackage readDesignPackageByName(Connection conn, String designName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM type_design WHERE name = ?")) {
            ps.setString(1, designName);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("未找到名称为 " + designName + " 的设计记录");
                }
                return readDesignPackage(conn, rs.getLong(1));
            }
        }
    }

    static FinalizedEntrySpec readFinalizedEntrySpec(Connection conn, long versionId) throws SQLException {
        String sql = "SELECT d.full_name, v.version_no, v.upgrade_reason, v.deprecated "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.id = ? AND v.status = ?";
        String fullName;
        int versionNo;
        String upgradeReasonCode;
        boolean deprecated;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionId);
            ps.setString(2, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("未找到 version_id=" + versionId + " 的已定稿版本记录");
                }
                fullName = rs.getString(1);
                versionNo = rs.getInt(2);
                upgradeReasonCode = rs.getString(3);
                deprecated = rs.getInt(4) != 0;
            }
        }

        CompositeTypeDef def = readCompositeTypeDef(conn, versionId, expectUnversionedStaticRef(fullName));
        String upgradeReason = DbCodes.fromUpgradeReasonCode(upgradeReasonCode);
        List<StaticTypeRef> causes = List.of();
        if (DbCodes.UPGRADE_CASCADE.equals(upgradeReasonCode)) {
            causes = readVersionCauses(conn, versionId);
        }
        CatalogEntry.FinalizedEntry entry = new CatalogEntry.FinalizedEntry(versionNo, deprecated, def);
        return new FinalizedEntrySpec(entry, upgradeReason, causes);
    }

    static Optional<CatalogEntry.BuiltinEntry> findBuiltin(Connection conn, BuiltinTypeRef ref) throws SQLException {
        String sql = "SELECT v.id, v.category, v.name, v.description "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE d.full_name = ? AND v.status = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ref.name());
            ps.setString(2, DbCodes.STATUS_BUILTIN);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                long versionId = rs.getLong(1);
                String category = rs.getString(2);
                String name = rs.getString(3);
                String description = rs.getString(4);
                if (DbCodes.CATEGORY_VALUE.equals(category)) {
                    return Optional.of(new CatalogEntry.BuiltinValue(
                            new ValueTypeEntry(ref, name, description)
                    ));
                }
                CompositeTypeDef def = readCompositeTypeDef(conn, versionId, ref);
                return Optional.of(new CatalogEntry.BuiltinComposite(def));
            }
        }
    }

    static Optional<CatalogEntry.DraftEntry> findDraft(
            Connection conn,
            String fullName,
            String designName
    ) throws SQLException {
        if (fullName == null || designName == null || designName.isEmpty()) {
            return Optional.empty();
        }
        String sql = "SELECT v.id, g.name "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "JOIN type_design g ON g.id = v.design_id "
                + "WHERE d.full_name = ? AND v.status = ? AND g.status = ? AND g.name = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_DRAFT);
            ps.setString(3, DbCodes.DESIGN_OPEN);
            ps.setString(4, designName);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                long versionId = rs.getLong(1);
                String actualDesignName = rs.getString(2);
                CompositeTypeDef def = readCompositeTypeDef(
                        conn,
                        versionId,
                        expectUnversionedStaticRef(fullName)
                );
                return Optional.of(new CatalogEntry.DraftEntry(actualDesignName, def));
            }
        }
    }

    static Optional<CatalogEntry.FinalizedEntry> findFinalized(
            Connection conn,
            String fullName,
            int version
    ) throws SQLException {
        if (fullName == null || version < 1) {
            return Optional.empty();
        }
        String sql = "SELECT v.id, v.version_no, v.deprecated "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE d.full_name = ? AND v.status = ? AND v.version_no = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            ps.setInt(3, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                long versionId = rs.getLong(1);
                int versionNo = rs.getInt(2);
                boolean deprecated = rs.getInt(3) != 0;
                CompositeTypeDef def = readCompositeTypeDef(
                        conn,
                        versionId,
                        expectUnversionedStaticRef(fullName)
                );
                return Optional.of(new CatalogEntry.FinalizedEntry(versionNo, deprecated, def));
            }
        }
    }

    static Optional<CatalogEntry.FinalizedEntry> findLatestFinalized(
            Connection conn,
            String fullName
    ) throws SQLException {
        if (fullName == null) {
            return Optional.empty();
        }
        String sql = "SELECT v.id, v.version_no, v.deprecated "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE d.full_name = ? AND v.status = ? "
                + "ORDER BY v.version_no DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                long versionId = rs.getLong(1);
                int versionNo = rs.getInt(2);
                boolean deprecated = rs.getInt(3) != 0;
                CompositeTypeDef def = readCompositeTypeDef(
                        conn,
                        versionId,
                        expectUnversionedStaticRef(fullName)
                );
                return Optional.of(new CatalogEntry.FinalizedEntry(versionNo, deprecated, def));
            }
        }
    }

    static List<CatalogEntry.FinalizedEntry> listFinalizedEntries(Connection conn) throws SQLException {
        String sql = "SELECT v.id, d.full_name, v.version_no, v.deprecated "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.status = ? "
                + "ORDER BY v.id ASC";
        List<CatalogEntry.FinalizedEntry> entries = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long versionId = rs.getLong(1);
                    String fullName = rs.getString(2);
                    int versionNo = rs.getInt(3);
                    boolean deprecated = rs.getInt(4) != 0;
                    CompositeTypeDef def = readCompositeTypeDef(
                            conn,
                            versionId,
                            expectUnversionedStaticRef(fullName)
                    );
                    entries.add(new CatalogEntry.FinalizedEntry(versionNo, deprecated, def));
                }
            }
        }
        return List.copyOf(entries);
    }

    private static CompositeTypeDef readCompositeTypeDef(
            Connection conn,
            long versionId,
            DefTargetType targetId
    ) throws SQLException {
        String name;
        String description;
        String sentence;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT name, description, sentence FROM type_version WHERE id = ?")) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到 type_version.id=" + versionId);
                }
                name = rs.getString(1);
                description = rs.getString(2);
                sentence = rs.getString(3);
            }
        }

        List<ParamDef> params = readParams(conn, versionId);
        List<FieldDef> fields = readFields(conn, versionId);
        List<CheckDef> typeChecks = readTypeChecks(conn, versionId);
        return new CompositeTypeDef(targetId, name, description, params, sentence, fields, typeChecks);
    }

    private static List<ParamDef> readParams(Connection conn, long versionId) throws SQLException {
        String sql = "SELECT p.identifier, p.name, p.quantity, p.type_ref_kind, "
                + "rv_def.full_name, rv.status, rv.version_no, td.full_name "
                + "FROM type_param p "
                + "LEFT JOIN type_version rv ON rv.id = p.type_version_ref_id "
                + "LEFT JOIN type_def rv_def ON rv_def.id = rv.type_id "
                + "LEFT JOIN type_def td ON td.id = p.type_def_ref_id "
                + "WHERE p.version_id = ? "
                + "ORDER BY p.seq ASC";
        List<ParamDef> params = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Identifier ident = Identifier.parse(rs.getString(1));
                    String paramName = rs.getString(2);
                    Quantity qty = DbCodes.fromQuantityCode(rs.getString(3));
                    String refKind = rs.getString(4);
                    String verFullName = rs.getString(5);
                    String verStatus = rs.getString(6);
                    int verNoRaw = rs.getInt(7);
                    Integer verNo = rs.wasNull() ? null : verNoRaw;
                    String draftFullName = rs.getString(8);
                    TypeRef typeRef = reconstructTypeRef(refKind, verFullName, verStatus, verNo, draftFullName, null);
                    params.add(new ParamDef(ident, paramName, qty, typeRef));
                }
            }
        }
        return List.copyOf(params);
    }

    private static List<FieldDef> readFields(Connection conn, long versionId) throws SQLException {
        String sql = "SELECT f.id, f.identifier, f.name, f.quantity, f.min_items, f.max_items, "
                + "f.value_mode, f.type_ref_kind, "
                + "rv_def.full_name, rv.status, rv.version_no, td.full_name, f.type_path, "
                + "rf.identifier, rp.identifier, f.description "
                + "FROM type_field f "
                + "LEFT JOIN type_version rv ON rv.id = f.type_version_ref_id "
                + "LEFT JOIN type_def rv_def ON rv_def.id = rv.type_id "
                + "LEFT JOIN type_def td ON td.id = f.type_def_ref_id "
                + "LEFT JOIN type_field rf ON rf.id = f.ref_field_id "
                + "LEFT JOIN type_param rp ON rp.id = f.ref_param_id "
                + "WHERE f.version_id = ? "
                + "ORDER BY f.seq ASC";
        List<FieldDef> fields = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long fieldId = rs.getLong(1);
                    Identifier ident = Identifier.parse(rs.getString(2));
                    String fieldName = rs.getString(3);
                    Quantity qty = DbCodes.fromQuantityCode(rs.getString(4));

                    int minRaw = rs.getInt(5);
                    Integer minItems = rs.wasNull() ? null : minRaw;
                    int maxRaw = rs.getInt(6);
                    Integer maxItems = rs.wasNull() ? null : maxRaw;
                    ListSpec listSpec = qty == Quantity.LIST ? new ListSpec(minItems, maxItems) : null;

                    String valueMode = rs.getString(7);
                    TypeRef typeRef = null;
                    RefTarget refTarget = null;
                    if (DbCodes.VALUE_MODE_TYPE.equals(valueMode)) {
                        String refKind = rs.getString(8);
                        String verFullName = rs.getString(9);
                        String verStatus = rs.getString(10);
                        int verNoRaw = rs.getInt(11);
                        Integer verNo = rs.wasNull() ? null : verNoRaw;
                        String draftFullName = rs.getString(12);
                        String typePath = rs.getString(13);
                        typeRef = reconstructTypeRef(
                                refKind,
                                verFullName,
                                verStatus,
                                verNo,
                                draftFullName,
                                typePath
                        );
                    } else if (DbCodes.VALUE_MODE_REF.equals(valueMode)) {
                        String refFieldIdent = rs.getString(14);
                        String refParamIdent = rs.getString(15);
                        if (refFieldIdent != null) {
                            refTarget = new RefTarget(false, Identifier.parse(refFieldIdent));
                        } else if (refParamIdent != null) {
                            refTarget = new RefTarget(true, Identifier.parse(refParamIdent));
                        } else {
                            throw new IllegalStateException("value_mode='REF' 但未关联 ref_field_id 或 ref_param_id");
                        }
                    } else {
                        throw new IllegalStateException("未知的 value_mode: " + valueMode);
                    }

                    String description = rs.getString(16);
                    List<ArgumentDef> args = readFieldArgs(conn, fieldId);
                    List<CheckDef> fieldChecks = readFieldChecks(conn, fieldId);
                    fields.add(new FieldDef(
                            ident,
                            fieldName,
                            qty,
                            listSpec,
                            typeRef,
                            refTarget,
                            args,
                            description,
                            fieldChecks
                    ));
                }
            }
        }
        return List.copyOf(fields);
    }

    private static List<ArgumentDef> readFieldArgs(Connection conn, long fieldId) throws SQLException {
        String sql = "SELECT param_identifier, value_text FROM type_field_arg "
                + "WHERE field_id = ? ORDER BY seq ASC";
        List<ArgumentDef> args = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, fieldId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    args.add(new ArgumentDef(Identifier.parse(rs.getString(1)), rs.getString(2)));
                }
            }
        }
        return List.copyOf(args);
    }

    private static List<CheckDef> readFieldChecks(Connection conn, long fieldId) throws SQLException {
        String sql = "SELECT scope, form, content FROM type_field_check "
                + "WHERE field_id = ? ORDER BY seq ASC";
        List<CheckDef> checks = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, fieldId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    checks.add(new CheckDef(
                            DbCodes.fromScopeCode(rs.getString(1)),
                            DbCodes.fromFormCode(rs.getString(2)),
                            rs.getString(3)
                    ));
                }
            }
        }
        return List.copyOf(checks);
    }

    private static List<CheckDef> readTypeChecks(Connection conn, long versionId) throws SQLException {
        String sql = "SELECT form, content FROM type_check WHERE version_id = ? ORDER BY seq ASC";
        List<CheckDef> checks = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    checks.add(new CheckDef(
                            CheckScope.SELF,
                            DbCodes.fromFormCode(rs.getString(1)),
                            rs.getString(2)
                    ));
                }
            }
        }
        return List.copyOf(checks);
    }

    /**
     * 按版本主键读出一份草稿的定义（2.3：保存、创建草稿后读回，以及状态快照）。
     */
    static CompositeTypeDef readDraftDefinition(Connection conn, long versionId, String fullName) throws SQLException {
        return readCompositeTypeDef(conn, versionId, expectUnversionedStaticRef(fullName));
    }

    static List<StaticTypeRef> readVersionCauses(Connection conn, long versionId) throws SQLException {
        String sql = "SELECT cd.full_name, cv.version_no "
                + "FROM type_version_cause c "
                + "JOIN type_version cv ON cv.id = c.cause_version_id "
                + "JOIN type_def cd ON cd.id = cv.type_id "
                + "WHERE c.version_id = ? "
                + "ORDER BY c.seq ASC";
        List<StaticTypeRef> causes = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String text = rs.getString(1) + "@" + rs.getInt(2);
                    TypeRef parsed = TypeRef.parse(text);
                    if (!(parsed instanceof StaticTypeRef s) || s.version() == null) {
                        throw new IllegalStateException("非法的级联原因版本记录: " + text);
                    }
                    causes.add(s);
                }
            }
        }
        return List.copyOf(causes);
    }

    private static TypeRef reconstructTypeRef(
            String refKind,
            String versionFullName,
            String versionStatus,
            Integer versionNo,
            String draftFullName,
            String typePath
    ) {
        if (DbCodes.REF_KIND_DYNAMIC.equals(refKind)) {
            return TypeRef.parse("{" + typePath + "}");
        }
        if (DbCodes.REF_KIND_DRAFT.equals(refKind)) {
            return TypeRef.parse(draftFullName);
        }
        if (DbCodes.REF_KIND_VERSION.equals(refKind)) {
            if (DbCodes.STATUS_BUILTIN.equals(versionStatus)) {
                return TypeRef.parse(versionFullName);
            }
            if (DbCodes.STATUS_FINAL.equals(versionStatus)) {
                return TypeRef.parse(versionFullName + "@" + versionNo);
            }
            throw new IllegalStateException("VERSION 外键指向了非法状态的版本行: " + versionStatus);
        }
        throw new IllegalStateException("未知的 type_ref_kind: " + refKind);
    }

    private static BuiltinTypeRef expectBuiltinRef(String fullName) {
        TypeRef ref = TypeRef.parse(fullName);
        if (!(ref instanceof BuiltinTypeRef b)) {
            throw new IllegalStateException("期望内置类型名，实际为: " + fullName);
        }
        return b;
    }

    private static StaticTypeRef expectUnversionedStaticRef(String fullName) {
        TypeRef ref = TypeRef.parse(fullName);
        if (!(ref instanceof StaticTypeRef s) || s.version() != null) {
            throw new IllegalStateException("期望不带版本的静态类型名，实际为: " + fullName);
        }
        return s;
    }

    private static LanguageVersion parseLanguageVersion(String text) {
        int dot = text.indexOf('.');
        if (dot <= 0 || dot == text.length() - 1) {
            throw new IllegalStateException("非法的 language_version 记录: " + text);
        }
        int major = Integer.parseInt(text.substring(0, dot));
        int minor = Integer.parseInt(text.substring(dot + 1));
        return new LanguageVersion(major, minor);
    }
}
