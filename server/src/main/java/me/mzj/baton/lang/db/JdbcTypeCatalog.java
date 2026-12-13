package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryKeys.DbTypeRef;
import me.mzj.baton.lang.db.TypeLibraryKeys.DesignKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldArgKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldCheckKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.LiteralOwner;
import me.mzj.baton.lang.db.TypeLibraryKeys.ParamKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeCheckKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeVersionKey;
import me.mzj.baton.lang.db.TypeLibraryRows.DeferredFieldRefUpdate;
import me.mzj.baton.lang.db.TypeLibraryRows.DesignRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldArgRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldCheckRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldRow;
import me.mzj.baton.lang.db.TypeLibraryRows.LiteralRefRow;
import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.db.TypeLibraryRows.ParamRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeCheckRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeDefRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeVersionRow;
import me.mzj.baton.lang.db.TypeLibraryRows.VersionCauseRow;
import me.mzj.baton.lang.db.TypeLibraryRows.VersionChildrenRows;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.TypeCatalog;
import me.mzj.baton.lang.model.TypePackage;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 数据库版类型目录（计划 2.2，2.4 扩展事务连接绑定与草稿隐藏视图）：
 * <ul>
 *   <li>只依赖纯 JDBC（{@link Connection} / {@link DataSource}）与语言内核，零 Spring 依赖；</li>
 *   <li>存入复用 2.1 的 {@link TypeLibraryRowMapper}，读出由同包 {@link TypeLibraryRowReader} 按外键还原；</li>
 *   <li>支持通过 {@link #onConnection(Connection)} 绑定在调用方事务连接上运行，并通过 {@link #withoutDrafts()}
 *       隐藏全部草稿（供定稿静态检查、版本号计算、级联范围计算与结果读回共用同一套 SQL 与读出逻辑）；</li>
 *   <li>严格执行“格式 → 引用（{@code REFERENCE_UNRESOLVED}）→ 真实数据库约束（{@code STORAGE_CONFLICT}）”顺序，
 *       事务要么全部提交，要么全部回滚。</li>
 * </ul>
 */
public final class JdbcTypeCatalog implements TypeCatalog {

    private final DataSource dataSource;
    private final Connection boundConnection;
    private final boolean hideDrafts;

    public JdbcTypeCatalog(DataSource dataSource) {
        this(Objects.requireNonNull(dataSource, "dataSource"), null, false);
    }

    private JdbcTypeCatalog(DataSource dataSource, Connection boundConnection, boolean hideDrafts) {
        this.dataSource = dataSource;
        this.boundConnection = boundConnection;
        this.hideDrafts = hideDrafts;
    }

    /**
     * 将目录绑定在调用方给定的事务 {@link Connection} 上运行：所有读操作直接复用该连接，不另开或关闭连接。
     */
    public static JdbcTypeCatalog onConnection(Connection conn) {
        return new JdbcTypeCatalog(null, Objects.requireNonNull(conn, "conn"), false);
    }

    /**
     * 返回隐藏全部草稿（{@link #findDraft} 恒返回 {@link Optional#empty()}）的目录视图，保留原有的连接或数据源绑定。
     */
    public JdbcTypeCatalog withoutDrafts() {
        return hideDrafts ? this : new JdbcTypeCatalog(dataSource, boundConnection, true);
    }

    public DataSource dataSource() {
        if (dataSource == null) {
            throw new IllegalStateException("当前 JdbcTypeCatalog 绑定在外部事务连接上，未持有 DataSource");
        }
        return dataSource;
    }

    // ==================== TypeCatalog 查找接口 ====================

    @Override
    public Optional<CatalogEntry> findByName(String typeName, String designName) {
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(typeName);
        } catch (LexException ex) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "非法的类型全名: " + typeName, ex);
        }
        if (parsed instanceof DynamicFieldTypeRef) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "按全名查找不接受动态类型写法: " + typeName);
        }
        if (parsed instanceof BuiltinTypeRef b) {
            return findBuiltin(b).map(e -> e);
        }
        StaticTypeRef s = (StaticTypeRef) parsed;
        if (s.version() != null) {
            return findFinalized(s.name(), s.version()).map(e -> e);
        }
        return findDraft(s.name(), designName).map(e -> e);
    }

    @Override
    public Optional<CatalogEntry.BuiltinEntry> findBuiltin(BuiltinTypeRef ref) {
        if (ref == null) {
            return Optional.empty();
        }
        return withReadConnection(conn -> TypeLibraryRowReader.findBuiltin(conn, ref));
    }

    @Override
    public Optional<CatalogEntry.DraftEntry> findDraft(String fullName, String designName) {
        if (hideDrafts || fullName == null || designName == null || designName.isEmpty()) {
            return Optional.empty();
        }
        return withReadConnection(conn -> TypeLibraryRowReader.findDraft(conn, fullName, designName));
    }

    @Override
    public Optional<CatalogEntry.FinalizedEntry> findFinalized(String fullName, int version) {
        if (fullName == null || version < 1) {
            return Optional.empty();
        }
        return withReadConnection(conn -> TypeLibraryRowReader.findFinalized(conn, fullName, version));
    }

    @Override
    public Optional<CatalogEntry.FinalizedEntry> findLatestFinalized(String fullName) {
        if (fullName == null) {
            return Optional.empty();
        }
        return withReadConnection(conn -> TypeLibraryRowReader.findLatestFinalized(conn, fullName));
    }

    @Override
    public List<CatalogEntry.FinalizedEntry> listFinalizedEntries() {
        return withReadConnection(TypeLibraryRowReader::listFinalizedEntries);
    }

    // ==================== 完整包与条目读出 ====================

    public TypePackage readBuiltinPackage() {
        return withReadConnection(TypeLibraryRowReader::readBuiltinPackage);
    }

    public TypePackage readDesignPackage(long designId) {
        return withReadConnection(conn -> TypeLibraryRowReader.readDesignPackage(conn, designId));
    }

    public TypePackage readDesignPackage(String designName) {
        Objects.requireNonNull(designName, "designName");
        return withReadConnection(conn -> TypeLibraryRowReader.readDesignPackageByName(conn, designName));
    }

    public FinalizedEntrySpec readFinalizedEntrySpec(long versionId) {
        return withReadConnection(conn -> TypeLibraryRowReader.readFinalizedEntrySpec(conn, versionId));
    }

    public List<FinalizedEntrySpec> readFinalizedEntrySpecs(List<Long> versionIds) {
        Objects.requireNonNull(versionIds, "versionIds");
        return withReadConnection(conn -> {
            List<FinalizedEntrySpec> out = new ArrayList<>(versionIds.size());
            for (Long id : versionIds) {
                out.add(TypeLibraryRowReader.readFinalizedEntrySpec(conn, id));
            }
            return List.copyOf(out);
        });
    }

    // ==================== 存入接口（DataSource 事务包装 & Connection 调用方事务控制） ====================

    public void storeBuiltinPackage(TypePackage builtinPkg) {
        withWriteTransaction(conn -> {
            storeBuiltinPackage(conn, builtinPkg);
            return null;
        });
    }

    public void storeBuiltinPackage(Connection conn, TypePackage builtinPkg) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(builtinPkg, "builtinPkg");
        if (builtinPkg.packageKind() != PackageKind.BUILTIN) {
            throw new IllegalArgumentException("storeBuiltinPackage 仅接受内置包");
        }
        DbReferenceChecker.checkBuiltinPackage(builtinPkg);
        IdIndex idx = loadExistingIds(conn);
        MappedRowBatch batch = TypeLibraryRowMapper.mapBuiltinPackage(builtinPkg);
        insertBatch(conn, batch, idx);
    }

    public long storeDesignPackage(TypePackage designPkg) {
        return withWriteTransaction(conn -> storeDesignPackage(conn, designPkg));
    }

    public long storeDesignPackage(Connection conn, TypePackage designPkg) throws SQLException {
        return storeFinalizedAndDesignPackage(conn, List.of(), designPkg);
    }

    public List<Long> storeFinalizedEntries(List<FinalizedEntrySpec> entries, String languageVersion) {
        return withWriteTransaction(conn -> storeFinalizedEntries(conn, entries, languageVersion));
    }

    public List<Long> storeFinalizedEntries(
            Connection conn,
            List<FinalizedEntrySpec> entries,
            String languageVersion
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(languageVersion, "languageVersion");
        DbReferenceChecker.checkFinalizedAndDesign(conn, entries, null);
        IdIndex idx = loadExistingIds(conn);
        return insertFinalizedEntriesChecked(conn, entries, languageVersion, idx);
    }

    public long storeFinalizedAndDesignPackage(
            List<FinalizedEntrySpec> finalizedEntries,
            TypePackage designPkg
    ) {
        return withWriteTransaction(conn -> storeFinalizedAndDesignPackage(conn, finalizedEntries, designPkg));
    }

    public long storeFinalizedAndDesignPackage(
            Connection conn,
            List<FinalizedEntrySpec> finalizedEntries,
            TypePackage designPkg
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(finalizedEntries, "finalizedEntries");
        Objects.requireNonNull(designPkg, "designPkg");
        if (designPkg.packageKind() != PackageKind.DESIGN) {
            throw new IllegalArgumentException("storeFinalizedAndDesignPackage 仅接受设计包");
        }
        // 第 2 步：对整个输入（finalized + designPkg）一次性查完外键引用，无任何写入
        DbReferenceChecker.checkFinalizedAndDesign(conn, finalizedEntries, designPkg);

        // 第 3 步：在调用方事务内依次落库，由数据库真实唯一键与 CHECK 约束拦截冲突
        IdIndex idx = loadExistingIds(conn);
        insertFinalizedEntriesChecked(conn, finalizedEntries, designPkg.languageVersion().format(), idx);

        for (var ct : designPkg.types()) {
            assertNotBuiltinKind(idx, ct.identifier().format());
        }
        MappedRowBatch designBatch = TypeLibraryRowMapper.mapDesignPackage(designPkg, idx.typeDefIds.keySet());
        return insertBatch(conn, designBatch, idx).firstDesignId();
    }

    // ==================== 内部 JDBC 落库与事务辅助 ====================

    private List<Long> insertFinalizedEntriesChecked(
            Connection conn,
            List<FinalizedEntrySpec> entries,
            String languageVersion,
            IdIndex idx
    ) throws SQLException {
        List<Long> versionIds = new ArrayList<>(entries.size());
        for (FinalizedEntrySpec spec : entries) {
            assertNotBuiltinKind(idx, spec.entry().fullName());
            MappedRowBatch batch = TypeLibraryRowMapper.mapFinalizedEntry(
                    spec,
                    languageVersion,
                    Set.copyOf(idx.typeDefIds.keySet())
            );
            BatchInsertResult res = insertBatch(conn, batch, idx);
            versionIds.add(res.firstVersionId());
        }
        return List.copyOf(versionIds);
    }

    private static void assertNotBuiltinKind(IdIndex idx, String fullName) {
        String existingKind = idx.typeDefKinds.get(fullName);
        if (existingKind != null && !DbCodes.KIND_STATIC.equals(existingKind)) {
            throw new IllegalStateException("静态类型全名与已存在的非静态 type_def 冲突: " + fullName);
        }
    }

    /**
     * 2.3 草稿写入用：按库中现状重新加载主键索引，再插入一批行；返回第一条版本行的主键（无版本行时为 {@code null}）。
     * 约束冲突翻译与整库存入同一份实现。
     */
    static Long insertWithFreshIndex(Connection conn, MappedRowBatch batch) throws SQLException {
        IdIndex idx = loadExistingIds(conn);
        return insertBatch(conn, batch, idx).firstVersionId();
    }

    /**
     * 库中已登记的 {@code type_def} 全名（草稿映射时补登缺失的静态类型用）。
     */
    static Set<String> loadTypeDefNames(Connection conn) throws SQLException {
        return Set.copyOf(loadExistingIds(conn).typeDefIds.keySet());
    }

    private static BatchInsertResult insertBatch(Connection conn, MappedRowBatch batch, IdIndex idx) throws SQLException {
        try {
            return doInsertBatch(conn, batch, idx);
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isStorageConflict(ex)) {
                throw new DbStorageException(
                        DbStorageErrorCode.STORAGE_CONFLICT,
                        "违反类型库内容唯一键或列表数量约束: " + ex.getMessage(),
                        ex
                );
            }
            throw ex;
        }
    }

    private static BatchInsertResult doInsertBatch(
            Connection conn,
            MappedRowBatch batch,
            IdIndex idx
    ) throws SQLException {
        Map<DesignKey, Long> designIds = new HashMap<>(idx.designIds);
        Long firstDesignId = null;
        Timestamp finalizedAtNow = Timestamp.from(Instant.now());

        // 1. type_design
        if (!batch.designs().isEmpty()) {
            String sql = "INSERT INTO type_design (name, description, status, finalized_at) VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (DesignRow d : batch.designs()) {
                    ps.setString(1, d.name());
                    setNullableString(ps, 2, d.description());
                    ps.setString(3, d.status());
                    if (d.hasFinalizedAt()) {
                        ps.setTimestamp(4, finalizedAtNow);
                    } else {
                        ps.setNull(4, Types.TIMESTAMP);
                    }
                    long id = executeInsertReturningId(ps);
                    designIds.put(new DesignKey(d.name()), id);
                    if (firstDesignId == null) {
                        firstDesignId = id;
                    }
                }
            }
        }

        // 2. type_def
        if (!batch.typeDefs().isEmpty()) {
            String sql = "INSERT INTO type_def (full_name, kind) VALUES (?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (TypeDefRow td : batch.typeDefs()) {
                    if (idx.typeDefIds.containsKey(td.fullName())) {
                        continue;
                    }
                    ps.setString(1, td.fullName());
                    ps.setString(2, td.kind());
                    long id = executeInsertReturningId(ps);
                    idx.typeDefIds.put(td.fullName(), id);
                    idx.typeDefKinds.put(td.fullName(), td.kind());
                }
            }
        }

        // 3. type_version
        Long firstVersionId = null;
        if (!batch.typeVersions().isEmpty()) {
            String sql = "INSERT INTO type_version ("
                    + "type_id, status, version_no, unversioned_marker, category, design_id, package_seq, "
                    + "name, description, sentence, language_version, change_note, upgrade_reason, "
                    + "deprecated, finalized_at"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (TypeVersionRow v : batch.typeVersions()) {
                    long typeId = requireMappedId(idx.typeDefIds, v.type().fullName(), "type_def");
                    Long designId = v.design() == null ? null : requireMappedId(designIds, v.design(), "type_design");

                    ps.setLong(1, typeId);
                    ps.setString(2, v.status());
                    setNullableInt(ps, 3, v.versionNo());
                    setNullableInt(ps, 4, v.unversionedMarker());
                    ps.setString(5, v.category());
                    setNullableLong(ps, 6, designId);
                    setNullableInt(ps, 7, v.packageSeq());
                    ps.setString(8, v.name());
                    setNullableString(ps, 9, v.description());
                    setNullableString(ps, 10, v.sentence());
                    ps.setString(11, v.languageVersion());
                    setNullableString(ps, 12, v.changeNote());
                    setNullableString(ps, 13, v.upgradeReason());
                    ps.setInt(14, v.deprecated());
                    if (v.hasFinalizedAt()) {
                        ps.setTimestamp(15, finalizedAtNow);
                    } else {
                        ps.setNull(15, Types.TIMESTAMP);
                    }

                    // 先执行 SQL INSERT 触发数据库真实 uk_type_version_no / uk_type_version_unversioned 约束，成功后再记录主键
                    long versionId = executeInsertReturningId(ps);
                    idx.versionIds.put(v.key(), versionId);
                    if (firstVersionId == null) {
                        firstVersionId = versionId;
                    }
                }
            }
        }

        // 4. type_version_cause
        if (!batch.versionCauses().isEmpty()) {
            String sql = "INSERT INTO type_version_cause (version_id, seq, cause_version_id) VALUES (?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (VersionCauseRow c : batch.versionCauses()) {
                    long versionId = requireMappedId(idx.versionIds, c.version(), "type_version");
                    long causeId = requireMappedId(idx.versionIds, c.causeVersion(), "cause type_version");
                    ps.setLong(1, versionId);
                    ps.setInt(2, c.seq());
                    ps.setLong(3, causeId);
                    ps.executeUpdate();
                }
            }
        }

        // 5. 各复合类型版本的下属表（参数 -> 第一遍字段 -> 第二遍回填引用 -> 传参 -> 字段校验 -> 类型校验 -> 类型字面量）
        for (VersionChildrenRows children : batch.childrenByVersion()) {
            insertVersionChildren(conn, children, idx);
        }

        return new BatchInsertResult(firstDesignId, firstVersionId);
    }

    private static void insertVersionChildren(
            Connection conn,
            VersionChildrenRows children,
            IdIndex idx
    ) throws SQLException {
        long versionId = requireMappedId(idx.versionIds, children.version(), "type_version");

        Map<ParamKey, Long> paramIds = new HashMap<>();
        if (!children.params().isEmpty()) {
            String sql = "INSERT INTO type_param ("
                    + "version_id, seq, identifier, name, quantity, type_ref_kind, type_version_ref_id, type_def_ref_id"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (ParamRow p : children.params()) {
                    ps.setLong(1, versionId);
                    ps.setInt(2, p.seq());
                    ps.setString(3, p.identifier());
                    ps.setString(4, p.name());
                    ps.setString(5, p.quantity());
                    bindTwoColumnTypeRef(ps, 6, p.typeRef(), idx);

                    // 先执行 SQL INSERT 触发数据库真实 uk_type_param_identifier / uk_type_param_name
                    long paramId = executeInsertReturningId(ps);
                    paramIds.put(new ParamKey(p.version(), p.identifier()), paramId);
                }
            }
        }

        Map<FieldKey, Long> fieldIds = new HashMap<>();
        if (!children.fields().isEmpty()) {
            String sql = "INSERT INTO type_field ("
                    + "version_id, seq, identifier, name, quantity, min_items, max_items, "
                    + "value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, "
                    + "ref_field_id, ref_param_id, description"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (FieldRow f : children.fields()) {
                    ps.setLong(1, versionId);
                    ps.setInt(2, f.seq());
                    ps.setString(3, f.identifier());
                    ps.setString(4, f.name());
                    ps.setString(5, f.quantity());
                    setNullableInt(ps, 6, f.minItems());
                    setNullableInt(ps, 7, f.maxItems());
                    ps.setString(8, f.valueMode());

                    if (DbCodes.VALUE_MODE_TYPE.equals(f.valueMode())) {
                        bindFourColumnTypeRef(ps, 9, f.typeRef(), idx);
                        ps.setNull(13, Types.BIGINT);
                        ps.setNull(14, Types.BIGINT);
                    } else {
                        ps.setNull(9, Types.VARCHAR);
                        ps.setNull(10, Types.BIGINT);
                        ps.setNull(11, Types.BIGINT);
                        ps.setNull(12, Types.VARCHAR);
                        Long rfId = f.refField() == null ? null : requireMappedId(fieldIds, f.refField(), "ref_field");
                        Long rpId = f.refParam() == null ? null : requireMappedId(paramIds, f.refParam(), "ref_param");
                        setNullableLong(ps, 13, rfId);
                        setNullableLong(ps, 14, rpId);
                    }
                    setNullableString(ps, 15, f.description());

                    // 先执行 SQL INSERT 触发数据库真实 uk_type_field_identifier / uk_type_field_name / chk_type_field_quantity
                    long fieldId = executeInsertReturningId(ps);
                    fieldIds.put(new FieldKey(f.version(), f.identifier()), fieldId);
                }
            }
        }

        if (!children.deferredFieldRefUpdates().isEmpty()) {
            String sql = "UPDATE type_field SET value_mode = ?, type_ref_kind = NULL, "
                    + "type_version_ref_id = NULL, type_def_ref_id = NULL, type_path = NULL, "
                    + "ref_field_id = ? WHERE id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (DeferredFieldRefUpdate upd : children.deferredFieldRefUpdates()) {
                    long sourceFieldId = requireMappedId(fieldIds, upd.field(), "source type_field");
                    long targetFieldId = requireMappedId(fieldIds, upd.targetField(), "target type_field");
                    ps.setString(1, DbCodes.VALUE_MODE_REF);
                    ps.setLong(2, targetFieldId);
                    ps.setLong(3, sourceFieldId);
                    ps.executeUpdate();
                }
            }
        }

        Map<FieldArgKey, Long> argIds = new HashMap<>();
        if (!children.fieldArgs().isEmpty()) {
            String sql = "INSERT INTO type_field_arg (field_id, seq, param_identifier, value_text) "
                    + "VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (FieldArgRow a : children.fieldArgs()) {
                    long fieldId = requireMappedId(fieldIds, a.field(), "type_field");
                    ps.setLong(1, fieldId);
                    ps.setInt(2, a.seq());
                    ps.setString(3, a.paramIdentifier());
                    ps.setString(4, a.valueText());

                    // 先执行 SQL INSERT 触发数据库真实 uk_type_field_arg_param
                    long argId = executeInsertReturningId(ps);
                    argIds.put(new FieldArgKey(a.field(), a.paramIdentifier()), argId);
                }
            }
        }

        Map<FieldCheckKey, Long> fieldCheckIds = new HashMap<>();
        if (!children.fieldChecks().isEmpty()) {
            String sql = "INSERT INTO type_field_check (field_id, seq, scope, form, content) "
                    + "VALUES (?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (FieldCheckRow fc : children.fieldChecks()) {
                    long fieldId = requireMappedId(fieldIds, fc.field(), "type_field");
                    ps.setLong(1, fieldId);
                    ps.setInt(2, fc.seq());
                    ps.setString(3, fc.scope());
                    ps.setString(4, fc.form());
                    ps.setString(5, fc.content());
                    long fcId = executeInsertReturningId(ps);
                    fieldCheckIds.put(new FieldCheckKey(fc.field(), fc.seq()), fcId);
                }
            }
        }

        Map<TypeCheckKey, Long> typeCheckIds = new HashMap<>();
        if (!children.typeChecks().isEmpty()) {
            String sql = "INSERT INTO type_check (version_id, seq, form, content) VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (TypeCheckRow tc : children.typeChecks()) {
                    ps.setLong(1, versionId);
                    ps.setInt(2, tc.seq());
                    ps.setString(3, tc.form());
                    ps.setString(4, tc.content());
                    long tcId = executeInsertReturningId(ps);
                    typeCheckIds.put(new TypeCheckKey(tc.version(), tc.seq()), tcId);
                }
            }
        }

        if (!children.literalRefs().isEmpty()) {
            String sql = "INSERT INTO type_literal_ref ("
                    + "check_id, field_check_id, arg_id, literal_text, ref_kind, type_version_ref_id, type_def_ref_id"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (LiteralRefRow lr : children.literalRefs()) {
                    Long checkId = null;
                    Long fieldCheckId = null;
                    Long argId = null;
                    switch (lr.owner()) {
                        case LiteralOwner.OfTypeCheck otc ->
                                checkId = requireMappedId(typeCheckIds, otc.check(), "type_check");
                        case LiteralOwner.OfFieldCheck ofc ->
                                fieldCheckId = requireMappedId(fieldCheckIds, ofc.fieldCheck(), "type_field_check");
                        case LiteralOwner.OfFieldArg ofa ->
                                argId = requireMappedId(argIds, ofa.arg(), "type_field_arg");
                    }
                    setNullableLong(ps, 1, checkId);
                    setNullableLong(ps, 2, fieldCheckId);
                    setNullableLong(ps, 3, argId);
                    ps.setString(4, lr.literalText());
                    bindTwoColumnTypeRef(ps, 5, lr.ref(), idx);
                    ps.executeUpdate();
                }
            }
        }
    }

    private static void bindTwoColumnTypeRef(
            PreparedStatement ps,
            int startCol,
            DbTypeRef ref,
            IdIndex idx
    ) throws SQLException {
        ps.setString(startCol, ref.kind());
        if (DbCodes.REF_KIND_VERSION.equals(ref.kind())) {
            ps.setLong(startCol + 1, requireMappedId(idx.versionIds, ref.typeVersionRef(), "ref type_version"));
            ps.setNull(startCol + 2, Types.BIGINT);
        } else if (DbCodes.REF_KIND_DRAFT.equals(ref.kind())) {
            ps.setNull(startCol + 1, Types.BIGINT);
            ps.setLong(startCol + 2, requireMappedId(idx.typeDefIds, ref.typeDefRef().fullName(), "ref type_def"));
        } else {
            throw new IllegalArgumentException("不支持二外键列绑定的 type_ref_kind: " + ref.kind());
        }
    }

    private static void bindFourColumnTypeRef(
            PreparedStatement ps,
            int startCol,
            DbTypeRef ref,
            IdIndex idx
    ) throws SQLException {
        ps.setString(startCol, ref.kind());
        switch (ref.kind()) {
            case DbCodes.REF_KIND_VERSION -> {
                ps.setLong(startCol + 1, requireMappedId(idx.versionIds, ref.typeVersionRef(), "ref type_version"));
                ps.setNull(startCol + 2, Types.BIGINT);
                ps.setNull(startCol + 3, Types.VARCHAR);
            }
            case DbCodes.REF_KIND_DRAFT -> {
                ps.setNull(startCol + 1, Types.BIGINT);
                ps.setLong(startCol + 2, requireMappedId(idx.typeDefIds, ref.typeDefRef().fullName(), "ref type_def"));
                ps.setNull(startCol + 3, Types.VARCHAR);
            }
            case DbCodes.REF_KIND_DYNAMIC -> {
                ps.setNull(startCol + 1, Types.BIGINT);
                ps.setNull(startCol + 2, Types.BIGINT);
                ps.setString(startCol + 3, ref.typePath());
            }
            default -> throw new IllegalArgumentException("未知的 type_ref_kind: " + ref.kind());
        }
    }

    private static IdIndex loadExistingIds(Connection conn) throws SQLException {
        IdIndex idx = new IdIndex();
        try (PreparedStatement ps = conn.prepareStatement("SELECT id, full_name, kind FROM type_def");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                String fullName = rs.getString(2);
                String kind = rs.getString(3);
                idx.typeDefIds.put(fullName, id);
                idx.typeDefKinds.put(fullName, kind);
            }
        }

        try (PreparedStatement ps = conn.prepareStatement("SELECT id, name FROM type_design");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                idx.designIds.put(new DesignKey(rs.getString(2)), rs.getLong(1));
            }
        }

        String vSql = "SELECT v.id, d.full_name, v.status, v.version_no "
                + "FROM type_version v JOIN type_def d ON d.id = v.type_id";
        try (PreparedStatement ps = conn.prepareStatement(vSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                String fullName = rs.getString(2);
                String status = rs.getString(3);
                int verNoRaw = rs.getInt(4);
                Integer verNo = rs.wasNull() ? null : verNoRaw;
                TypeVersionKey key = DbCodes.STATUS_FINAL.equals(status)
                        ? TypeVersionKey.finalized(fullName, verNo)
                        : new TypeVersionKey(fullName, status, null);
                idx.versionIds.put(key, id);
            }
        }
        return idx;
    }

    private static long executeInsertReturningId(PreparedStatement ps) throws SQLException {
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (!keys.next()) {
                throw new SQLException("INSERT 未返回自增主键");
            }
            return keys.getLong(1);
        }
    }

    private static <K> long requireMappedId(Map<K, Long> map, K key, String label) {
        Long id = map.get(key);
        if (id == null) {
            throw new IllegalStateException("内部外键映射缺失 (" + label + "): " + key);
        }
        return id;
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        TableSqlSupport.setNullableString(ps, idx, val);
    }

    private static void setNullableInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.INTEGER);
        } else {
            ps.setInt(idx, val);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private <T> T withReadConnection(JdbcTransactions.SqlFunction<T> action) {
        if (boundConnection != null) {
            try {
                return action.apply(boundConnection);
            } catch (SQLException ex) {
                throw new DbAccessException("读取类型库失败: " + ex.getMessage(), ex);
            }
        }
        return JdbcTransactions.read(dataSource, action);
    }

    private <T> T withWriteTransaction(JdbcTransactions.SqlFunction<T> action) {
        if (dataSource == null) {
            throw new IllegalStateException("绑定在外部事务连接上的 JdbcTypeCatalog 不支持自行开启写事务，请调用接受 Connection 的重载");
        }
        return JdbcTransactions.write(dataSource, action);
    }

    private static final class IdIndex {
        final Map<DesignKey, Long> designIds = new HashMap<>();
        final Map<String, Long> typeDefIds = new HashMap<>();
        final Map<String, String> typeDefKinds = new HashMap<>();
        final Map<TypeVersionKey, Long> versionIds = new HashMap<>();
    }

    private record BatchInsertResult(Long firstDesignId, Long firstVersionId) {
    }
}
