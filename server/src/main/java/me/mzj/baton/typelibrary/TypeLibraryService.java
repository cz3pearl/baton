package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.library.AbandonResult;
import me.mzj.baton.lang.library.AiPackBuilder;
import me.mzj.baton.lang.library.DesignLibrary;
import me.mzj.baton.lang.library.DesignView;
import me.mzj.baton.lang.library.DraftView;
import me.mzj.baton.lang.library.ExportResult;
import me.mzj.baton.lang.library.FinalizeResult;
import me.mzj.baton.lang.library.LibraryErrorCode;
import me.mzj.baton.lang.library.LibraryException;
import me.mzj.baton.lang.library.TypeLibraryInspector;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypePackageWriter;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.DesignDetail;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.DesignSummary;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 类型库服务层（计划 2.6，单实例部署）：
 * <ul>
 *   <li>直接绑定服务主 {@link DataSource}，复用 {@link DesignLibrary}、{@link JdbcTypeCatalog} 与 {@link LibraryInputReader}；</li>
 *   <li>4 个只读查询与全部写操作、预演共用同一把公平 {@link ReentrantLock}（{@code libraryLock}）：
 *       写操作与预演先在锁外做严格 UTF-8/JSON 与未知键检查，拿到锁之后才获取连接开启数据库事务，事务提交或回滚并关闭连接之后才释放锁；
 *       只读查询同样在锁内获取连接读取，全部语句读完并关闭连接之后才释放锁，避免跨语句读取遇到并发草稿改写或删除的中间态。</li>
 * </ul>
 */
@Service
public class TypeLibraryService {

    public record ExportDownload(String designName, String packageJson) {
    }

    private final DataSource dataSource;
    private final DesignLibrary designLibrary;
    private final JdbcTypeCatalog typeCatalog;
    private final ReentrantLock libraryLock = new ReentrantLock(true);

    public TypeLibraryService(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.designLibrary = new DesignLibrary(dataSource);
        this.typeCatalog = new JdbcTypeCatalog(dataSource);
    }

    // ==================== 只读查询（与写操作共用 libraryLock） ====================

    public ObjectNode lookup(String name, String design) {
        if (name == null) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_INVALID, "查询参数 name 不能为空");
        }
        return withLibraryLockAndTranslate(() -> {
            Optional<CatalogEntry> found = typeCatalog.findByName(name, design);
            if (found.isEmpty()) {
                throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_NOT_FOUND, "未找到类型: " + name);
            }
            return TypeLibraryJsonFormatter.formatLookup(found.get());
        });
    }

    public ObjectNode listTypes() {
        return withLibraryLockAndTranslate(() ->
                TypeLibraryJsonFormatter.formatTypeList(TypeLibraryInspector.listTypes(dataSource)));
    }

    public ObjectNode getTypeDetail(String name, String view) {
        if (name == null || name.isEmpty()) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_INVALID, "查询参数 name 不能为空");
        }
        TypeRef parsedRef;
        try {
            parsedRef = TypeRef.parse(name);
        } catch (LexException ex) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_INVALID, "非法的类型名: " + name);
        }
        if (parsedRef instanceof DynamicFieldTypeRef) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_INVALID, "类型详情不接受动态类型写法: " + name);
        }

        boolean requestDraftView = false;
        if (view != null && !view.isEmpty()) {
            if ("draft".equals(view)) {
                requestDraftView = true;
            } else {
                throw TypeLibraryErrorMapper.modelError(
                        ModelErrorCode.FORMAT_VALUE_INVALID,
                        "view 参数只允许为 draft 或省略: " + view
                );
            }
        }
        boolean finalDraftView = requestDraftView;
        return withLibraryLockAndTranslate(() ->
                TypeLibraryJsonFormatter.formatTypeDetail(
                        TypeLibraryInspector.inspectTypeDetail(dataSource, parsedRef, finalDraftView)));
    }

    public ObjectNode listVersions(String identifier) {
        StaticTypeRef unversioned = parseUnversionedStaticIdentifier(identifier);
        String fullName = unversioned.name();
        return withLibraryLockAndTranslate(() ->
                TypeLibraryJsonFormatter.formatVersionHistory(
                        fullName,
                        TypeLibraryInspector.listVersionHistory(dataSource, fullName)
                ));
    }

    public ObjectNode listDesigns(String statusFilter) {
        String dbStatusFilter = null;
        if (statusFilter != null && !statusFilter.isEmpty()) {
            dbStatusFilter = switch (statusFilter) {
                case DesignView.STATUS_OPEN -> DbCodes.DESIGN_OPEN;
                case DesignView.STATUS_FINALIZED -> DbCodes.DESIGN_FINALIZED;
                case DesignView.STATUS_ABANDONED -> DbCodes.DESIGN_ABANDONED;
                default -> throw TypeLibraryErrorMapper.modelError(
                        ModelErrorCode.FORMAT_VALUE_INVALID,
                        "status 参数只允许为“进行中”、“已定稿”或“已放弃”: " + statusFilter
                );
            };
        }
        String finalStatus = dbStatusFilter;
        return withLibraryLockAndTranslate(() -> {
            List<DesignSummary> items = JdbcTransactions.read(dataSource, conn -> {
                String sql = "SELECT g.name, g.description, g.status, "
                        + "(SELECT COUNT(*) FROM type_version v WHERE v.design_id = g.id AND v.status = ?) AS draft_count "
                        + "FROM type_design g"
                        + (finalStatus != null ? " WHERE g.status = ?" : "")
                        + " ORDER BY g.id ASC";
                List<DesignSummary> out = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, DbCodes.STATUS_DRAFT);
                    if (finalStatus != null) {
                        ps.setString(2, finalStatus);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(new DesignSummary(
                                    rs.getString(1),
                                    rs.getString(2),
                                    LibraryStateExporter.statusLabel(rs.getString(3)),
                                    rs.getInt(4)
                            ));
                        }
                    }
                }
                return List.copyOf(out);
            });
            return TypeLibraryJsonFormatter.formatDesignList(items);
        });
    }

    public ObjectNode getDesignDetail(String name) {
        if (name == null || name.isEmpty()) {
            throw TypeLibraryErrorMapper.libraryError(LibraryErrorCode.DESIGN_NOT_FOUND, "未找到指定的设计");
        }
        return withLibraryLockAndTranslate(() -> {
            Optional<DesignDetail> detail = JdbcTransactions.read(dataSource, conn -> {
                Optional<DraftTableOps.DesignRecord> recOpt = DraftTableOps.findDesign(conn, name);
                if (recOpt.isEmpty()) {
                    return Optional.empty();
                }
                DraftTableOps.DesignRecord rec = recOpt.get();
                List<DraftTableOps.DraftRecord> draftRecords = DraftTableOps.listDrafts(conn, rec.id());
                List<CompositeTypeDef> drafts = new ArrayList<>(draftRecords.size());
                Map<String, List<StaticTypeRef>> cascadeCauses = new LinkedHashMap<>();
                for (DraftTableOps.DraftRecord dr : draftRecords) {
                    drafts.add(DraftTableOps.readDraft(conn, dr.versionId(), dr.fullName()));
                    List<StaticTypeRef> causes = readVersionCauses(conn, dr.versionId());
                    if (!causes.isEmpty()) {
                        cascadeCauses.put(dr.fullName(), causes);
                    }
                }
                return Optional.of(new DesignDetail(
                        rec.name(),
                        rec.description(),
                        LibraryStateExporter.statusLabel(rec.status()),
                        List.copyOf(drafts),
                        Map.copyOf(cascadeCauses)
                ));
            });
            if (detail.isEmpty()) {
                throw TypeLibraryErrorMapper.libraryError(LibraryErrorCode.DESIGN_NOT_FOUND, "未找到设计: " + name);
            }
            return TypeLibraryJsonFormatter.formatDesignDetail(detail.get());
        });
    }

    public ExportDownload exportDesignDownload(String name) {
        if (name == null || name.isEmpty()) {
            throw TypeLibraryErrorMapper.libraryError(LibraryErrorCode.DESIGN_NOT_FOUND, "未找到指定的设计");
        }
        return withLibraryLockAndTranslate(() -> {
            ExportResult result = designLibrary.exportDesign(name);
            return new ExportDownload(
                    result.designPackage().design().name(),
                    TypePackageWriter.write(result.designPackage())
            );
        });
    }

    public ObjectNode exportDesignWithReferences(String name) {
        if (name == null || name.isEmpty()) {
            throw TypeLibraryErrorMapper.libraryError(LibraryErrorCode.DESIGN_NOT_FOUND, "未找到指定的设计");
        }
        return withLibraryLockAndTranslate(() ->
                TypeLibraryJsonFormatter.formatExportWithReferences(designLibrary.exportDesign(name)));
    }

    public String exportAiPack(String name) {
        if (name == null || name.isEmpty()) {
            throw TypeLibraryErrorMapper.libraryError(LibraryErrorCode.DESIGN_NOT_FOUND, "未找到指定的设计");
        }
        return withLibraryLockAndTranslate(() -> AiPackBuilder.build(designLibrary.exportDesign(name)));
    }

    // ==================== 写操作与预演（与查询共用 libraryLock） ====================

    public ObjectNode createDesign(byte[] rawBody) {
        LibraryInputReader.CreateDesign in = translateBusinessErrors(() ->
                LibraryInputReader.readCreateDesign(TypeLibraryRequestParser.decodeStrictUtf8(rawBody)));
        return withLibraryLockAndTranslate(() -> {
            DesignView view = designLibrary.createDesign(in.name(), in.description());
            return TypeLibraryJsonFormatter.formatCreateDesign(view);
        });
    }

    public ObjectNode abandonDesign(byte[] rawBody) {
        LibraryInputReader.AbandonDesign in = translateBusinessErrors(() -> {
            String json = TypeLibraryRequestParser.decodeStrictUtf8(rawBody);
            TypeLibraryRequestParser.ensureObjectWithAllowedKeys(json, TypeLibraryRequestParser.DESIGN_ONLY_KEYS);
            return LibraryInputReader.readAbandonDesign(json);
        });
        return withLibraryLockAndTranslate(() -> {
            AbandonResult result = designLibrary.abandonDesign(in.design());
            return TypeLibraryJsonFormatter.formatAbandonDesign(result);
        });
    }

    public ObjectNode createDraft(byte[] rawBody) {
        LibraryInputReader.CreateDraft in = translateBusinessErrors(() ->
                LibraryInputReader.readCreateDraft(TypeLibraryRequestParser.decodeStrictUtf8(rawBody)));
        return withLibraryLockAndTranslate(() -> {
            DraftView view = in.identifier() != null
                    ? designLibrary.createDraftFromLatest(in.design(), in.identifier())
                    : designLibrary.createDraftFromEntry(in.design(), in.entry());
            return TypeLibraryJsonFormatter.formatDraftResult(view);
        });
    }

    public ObjectNode saveDraft(byte[] rawBody) {
        LibraryInputReader.SaveDraft in = translateBusinessErrors(() ->
                LibraryInputReader.readSaveDraft(TypeLibraryRequestParser.decodeStrictUtf8(rawBody)));
        return withLibraryLockAndTranslate(() ->
                TypeLibraryJsonFormatter.formatDraftResult(designLibrary.saveDraft(in.design(), in.entry())));
    }

    public ObjectNode deleteDraft(byte[] rawBody) {
        LibraryInputReader.DeleteDraft in = translateBusinessErrors(() -> {
            String json = TypeLibraryRequestParser.decodeStrictUtf8(rawBody);
            TypeLibraryRequestParser.ensureObjectWithAllowedKeys(json, TypeLibraryRequestParser.DELETE_DRAFT_KEYS);
            return LibraryInputReader.readDeleteDraft(json);
        });
        return withLibraryLockAndTranslate(() -> {
            String deleted = designLibrary.deleteDraft(in.design(), in.identifier());
            return TypeLibraryJsonFormatter.formatDeleteDraft(in.design(), deleted);
        });
    }

    public ObjectNode finalizeDesign(byte[] rawBody) {
        LibraryInputReader.FinalizeDesign in = translateBusinessErrors(() -> {
            String json = TypeLibraryRequestParser.decodeStrictUtf8(rawBody);
            TypeLibraryRequestParser.ensureObjectWithAllowedKeys(json, TypeLibraryRequestParser.DESIGN_ONLY_KEYS);
            return LibraryInputReader.readFinalizeDesign(json);
        });
        return withLibraryLockAndTranslate(() -> {
            FinalizeResult result = designLibrary.finalizeDesign(in.design());
            return TypeLibraryJsonFormatter.formatFinalizeResult(result);
        });
    }

    public ObjectNode previewDesign(byte[] rawBody) {
        LibraryInputReader.FinalizeDesign in = translateBusinessErrors(() -> {
            String json = TypeLibraryRequestParser.decodeStrictUtf8(rawBody);
            TypeLibraryRequestParser.ensureObjectWithAllowedKeys(json, TypeLibraryRequestParser.DESIGN_ONLY_KEYS);
            return LibraryInputReader.readFinalizeDesign(json);
        });
        return withLibraryLockAndTranslate(() -> {
            FinalizeResult result = designLibrary.previewDesign(in.design());
            return TypeLibraryJsonFormatter.formatFinalizeResult(result);
        });
    }

    public ObjectNode deprecateVersion(byte[] rawBody) {
        LibraryInputReader.VersionTarget in = translateBusinessErrors(() -> {
            String json = TypeLibraryRequestParser.decodeStrictUtf8(rawBody);
            TypeLibraryRequestParser.ensureObjectWithAllowedKeys(json, TypeLibraryRequestParser.VERSION_NAME_KEYS);
            return LibraryInputReader.readVersionTarget(json);
        });
        return withLibraryLockAndTranslate(() -> {
            designLibrary.deprecate(in.target());
            return TypeLibraryJsonFormatter.formatDeprecate(in.rawName());
        });
    }

    public ObjectNode deleteVersion(byte[] rawBody) {
        LibraryInputReader.VersionTarget in = translateBusinessErrors(() -> {
            String json = TypeLibraryRequestParser.decodeStrictUtf8(rawBody);
            TypeLibraryRequestParser.ensureObjectWithAllowedKeys(json, TypeLibraryRequestParser.VERSION_NAME_KEYS);
            return LibraryInputReader.readVersionTarget(json);
        });
        return withLibraryLockAndTranslate(() -> {
            designLibrary.deleteVersion(in.target());
            throw new IllegalStateException("deleteVersion 按 V9 必须拒绝");
        });
    }

    public ObjectNode previewImport(byte[] rawBody) {
        LibraryInputReader.ImportPreview in = translateBusinessErrors(() ->
                LibraryInputReader.readImportPreview(TypeLibraryRequestParser.decodeStrictUtf8(rawBody)));
        return withLibraryLockAndTranslate(() ->
                TypeLibraryJsonFormatter.formatImportPreviewResult(designLibrary.previewImport(in.designPackage())));
    }

    public ObjectNode confirmImport(byte[] rawBody) {
        LibraryInputReader.ImportConfirm in = translateBusinessErrors(() ->
                LibraryInputReader.readImportConfirm(TypeLibraryRequestParser.decodeStrictUtf8(rawBody)));
        return withLibraryLockAndTranslate(() ->
                TypeLibraryJsonFormatter.formatImportPreviewResult(
                        designLibrary.confirmImport(in.designPackage(), in.preview())));
    }

    // ==================== 内部辅助 ====================

    private <T> T withLibraryLockAndTranslate(Supplier<T> action) {
        return translateBusinessErrors(() -> {
            libraryLock.lock();
            try {
                return action.get();
            } finally {
                libraryLock.unlock();
            }
        });
    }

    private static <T> T translateBusinessErrors(Supplier<T> action) {
        try {
            return action.get();
        } catch (TypeLibraryApiException ex) {
            throw ex;
        } catch (ModelFormatException ex) {
            throw TypeLibraryErrorMapper.fromModelFormat(ex);
        } catch (LibraryException ex) {
            throw TypeLibraryErrorMapper.fromLibrary(ex);
        } catch (DbStorageException ex) {
            throw TypeLibraryErrorMapper.fromDbStorage(ex);
        }
    }

    private static StaticTypeRef parseUnversionedStaticIdentifier(String identifier) {
        if (identifier == null) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_INVALID, "查询参数 identifier 不能为空");
        }
        TypeRef ref;
        try {
            ref = TypeRef.parse(identifier);
        } catch (LexException ex) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_INVALID, "非法的类型全名: " + identifier);
        }
        if (ref instanceof DynamicFieldTypeRef) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_INVALID, "不接受动态类型写法: " + identifier);
        }
        if (ref instanceof BuiltinTypeRef) {
            throw TypeLibraryErrorMapper.modelError(ModelErrorCode.TYPE_BUILTIN, "内置类型没有版本列表: " + identifier);
        }
        StaticTypeRef st = (StaticTypeRef) ref;
        if (st.version() != null) {
            throw TypeLibraryErrorMapper.modelError(
                    ModelErrorCode.TYPE_INVALID,
                    "查询版本列表只接受不带版本号的静态类型全名: " + identifier
            );
        }
        return st;
    }

    private static List<StaticTypeRef> readVersionCauses(Connection conn, long versionId) throws SQLException {
        String sql = "SELECT d.full_name, cv.version_no "
                + "FROM type_version_cause c "
                + "JOIN type_version cv ON cv.id = c.cause_version_id "
                + "JOIN type_def d ON d.id = cv.type_id "
                + "WHERE c.version_id = ? "
                + "ORDER BY c.seq ASC";
        List<StaticTypeRef> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String fullName = rs.getString(1);
                    int verNo = rs.getInt(2);
                    out.add((StaticTypeRef) TypeRef.parse(fullName + "@" + verNo));
                }
            }
        }
        return List.copyOf(out);
    }
}
