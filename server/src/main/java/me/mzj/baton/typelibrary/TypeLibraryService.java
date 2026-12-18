package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.check.StaticChecker.DynamicFieldResolution;
import me.mzj.baton.lang.check.StaticChecker.DynamicSourceKind;
import me.mzj.baton.lang.check.TypeDependencies;
import me.mzj.baton.lang.check.TypeDependencies.TypeUsage;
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
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypeCatalog;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageWriter;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.TemplateParser;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.DesignDetail;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.DesignSummary;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.DraftVerifyView;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.PreviewConceptView;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.PreviewDynamicField;
import me.mzj.baton.typelibrary.TypeLibraryJsonFormatter.PreviewReferencedType;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser.AbandonDesignRequest;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser.DeleteDraftRequest;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser.ExpectedFinalizeConcept;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser.FinalizeDesignRequest;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser.PreviewDesignRequest;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser.SaveDraftRequest;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser.VerifyDraftRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
    private final TypeLibraryLock sharedLock;
    private final DesignLibrary designLibrary;
    private final JdbcTypeCatalog typeCatalog;

    @Autowired
    public TypeLibraryService(DataSource dataSource, TypeLibraryLock sharedLock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.sharedLock = Objects.requireNonNull(sharedLock, "sharedLock");
        this.designLibrary = new DesignLibrary(dataSource);
        this.typeCatalog = new JdbcTypeCatalog(dataSource);
    }

    public TypeLibraryService(DataSource dataSource) {
        this(dataSource, new TypeLibraryLock());
    }

    public TypeLibraryLock sharedLock() {
        return sharedLock;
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
        AbandonDesignRequest in = translateBusinessErrors(() ->
                TypeLibraryRequestParser.readAbandonDesignRequest(rawBody));
        return withLibraryLockAndTranslate(() -> {
            AbandonResult result;
            if (in.expectedDrafts() == null) {
                result = designLibrary.abandonDesign(in.design());
            } else {
                result = JdbcTransactions.write(dataSource, conn -> {
                    DraftTableOps.DesignRecord rec = requireOpenDesignRow(conn, in.design());
                    List<String> currentDrafts = DraftTableOps.listDrafts(conn, rec.id())
                            .stream()
                            .map(DraftTableOps.DraftRecord::fullName)
                            .toList();
                    if (!currentDrafts.equals(in.expectedDrafts())) {
                        throw TypeLibraryErrorMapper.apiError(
                                TypeLibraryApiErrorCode.DESIGN_CHANGED,
                                "该设计内的草稿清单已变化，与确认时的内容不一致: " + rec.name()
                        );
                    }
                    return DesignLibrary.abandonDesign(conn, in.design());
                });
            }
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

    public ObjectNode verifyDraft(byte[] rawBody) {
        VerifyDraftRequest in = translateBusinessErrors(() ->
                TypeLibraryRequestParser.readVerifyDraftRequest(rawBody));
        return withLibraryLockAndTranslate(() -> {
            DraftVerifyView view = JdbcTransactions.executeAndRollback(dataSource, conn -> {
                if (TypeLibraryRequestParser.VERIFY_MODE_SAVE.equals(in.mode())) {
                    DraftTableOps.DesignRecord rec = requireOpenDesignRow(conn, in.design());
                    DraftTableOps.DraftRecord existing = requireDraftRow(
                            conn, rec, in.entry().identifier().format());
                    String savedCanonical = TypePackageWriter.writeTypeEntry(
                            DraftTableOps.readDraft(conn, existing.versionId(), existing.fullName()));
                    DraftView savedView = DesignLibrary.saveDraft(conn, in.design(), in.entry());
                    TypeLibraryInspector.TypeDetailView detail = TypeLibraryInspector.inspectTypeDetail(
                            conn, TypeRef.parse(savedView.entry().identifier().format()), true);
                    return new DraftVerifyView(
                            in.mode(),
                            savedView.design(),
                            savedView.entry(),
                            TypePackageWriter.writeTypeEntry(savedView.entry()),
                            savedCanonical,
                            detail.sentenceDisplay(),
                            detail.sentenceDisplayError(),
                            detail.checkResult()
                    );
                }
                DraftView createdView = in.identifier() != null
                        ? DesignLibrary.createDraftFromLatest(conn, in.design(), in.identifier())
                        : DesignLibrary.createDraftFromEntry(conn, in.design(), in.entry());
                TypeLibraryInspector.TypeDetailView detail = TypeLibraryInspector.inspectTypeDetail(
                        conn, TypeRef.parse(createdView.entry().identifier().format()), true);
                return new DraftVerifyView(
                        in.mode(),
                        createdView.design(),
                        createdView.entry(),
                        TypePackageWriter.writeTypeEntry(createdView.entry()),
                        null,
                        detail.sentenceDisplay(),
                        detail.sentenceDisplayError(),
                        detail.checkResult()
                );
            });
            return TypeLibraryJsonFormatter.formatDraftVerify(view);
        });
    }

    public ObjectNode saveDraft(byte[] rawBody) {
        SaveDraftRequest in = translateBusinessErrors(() ->
                TypeLibraryRequestParser.readSaveDraftRequest(rawBody));
        return withLibraryLockAndTranslate(() -> {
            DraftView view;
            if (in.expectedText() == null) {
                view = designLibrary.saveDraft(in.design(), in.entry());
            } else {
                view = JdbcTransactions.write(dataSource, conn -> {
                    DraftTableOps.DesignRecord rec = requireOpenDesignRow(conn, in.design());
                    DraftTableOps.DraftRecord draft = requireDraftRow(
                            conn, rec, in.entry().identifier().format());
                    String currentText = TypePackageWriter.writeTypeEntry(
                            DraftTableOps.readDraft(conn, draft.versionId(), draft.fullName()));
                    if (!currentText.equals(in.expectedText())) {
                        throw TypeLibraryErrorMapper.apiError(
                                TypeLibraryApiErrorCode.DRAFT_CHANGED,
                                "该草稿已被修改，与加载时的已保存内容不一致: " + draft.fullName()
                        );
                    }
                    return DesignLibrary.saveDraft(conn, in.design(), in.entry());
                });
            }
            return TypeLibraryJsonFormatter.formatDraftResult(view);
        });
    }

    public ObjectNode deleteDraft(byte[] rawBody) {
        DeleteDraftRequest in = translateBusinessErrors(() ->
                TypeLibraryRequestParser.readDeleteDraftRequest(rawBody));
        return withLibraryLockAndTranslate(() -> {
            String deleted;
            if (in.expectedText() == null) {
                deleted = designLibrary.deleteDraft(in.design(), in.identifier());
            } else {
                deleted = JdbcTransactions.write(dataSource, conn -> {
                    DraftTableOps.DesignRecord rec = requireOpenDesignRow(conn, in.design());
                    DraftTableOps.DraftRecord draft = requireDraftRow(
                            conn, rec, in.identifier().name());
                    String currentText = TypePackageWriter.writeTypeEntry(
                            DraftTableOps.readDraft(conn, draft.versionId(), draft.fullName()));
                    if (!currentText.equals(in.expectedText())) {
                        throw TypeLibraryErrorMapper.apiError(
                                TypeLibraryApiErrorCode.DRAFT_CHANGED,
                                "该草稿已被修改，与确认删除时的内容不一致: " + draft.fullName()
                        );
                    }
                    return DesignLibrary.deleteDraft(conn, in.design(), in.identifier());
                });
            }
            return TypeLibraryJsonFormatter.formatDeleteDraft(in.design(), deleted);
        });
    }

    public ObjectNode finalizeDesign(byte[] rawBody) {
        FinalizeDesignRequest in = translateBusinessErrors(() ->
                TypeLibraryRequestParser.readFinalizeDesignRequest(rawBody));
        return withLibraryLockAndTranslate(() -> {
            FinalizeResult result;
            if (in.expected() == null) {
                result = designLibrary.finalizeDesign(in.design());
            } else {
                result = JdbcTransactions.write(dataSource, conn -> {
                    DraftTableOps.DesignRecord rec = requireOpenDesignRow(conn, in.design());
                    List<DraftTableOps.DraftRecord> currentDrafts = DraftTableOps.listDrafts(conn, rec.id());
                    if (currentDrafts.size() != in.expected().size()) {
                        throw TypeLibraryErrorMapper.apiError(
                                TypeLibraryApiErrorCode.FINALIZE_PREVIEW_STALE,
                                "设计内草稿数量与预演时的依据不一致: " + rec.name()
                        );
                    }
                    for (int i = 0; i < currentDrafts.size(); i++) {
                        DraftTableOps.DraftRecord dr = currentDrafts.get(i);
                        ExpectedFinalizeConcept exp = in.expected().get(i);
                        if (!exp.checkPassed()) {
                            throw TypeLibraryErrorMapper.apiError(
                                    TypeLibraryApiErrorCode.FINALIZE_PREVIEW_STALE,
                                    "预演结论未通过，不能据此确认定稿: " + exp.identifier()
                            );
                        }
                        if (!dr.fullName().equals(exp.identifier())) {
                            throw TypeLibraryErrorMapper.apiError(
                                    TypeLibraryApiErrorCode.FINALIZE_PREVIEW_STALE,
                                    "设计内草稿清单顺序已变化，与预演时的依据不一致: " + exp.identifier()
                            );
                        }
                        String currentText = TypePackageWriter.writeTypeEntry(
                                DraftTableOps.readDraft(conn, dr.versionId(), dr.fullName()));
                        if (!currentText.equals(exp.canonicalText())) {
                            throw TypeLibraryErrorMapper.apiError(
                                    TypeLibraryApiErrorCode.FINALIZE_PREVIEW_STALE,
                                    "草稿内容已变化，与预演时的依据不一致: " + exp.identifier()
                            );
                        }
                    }

                    FinalizeResult finalized = DesignLibrary.finalizeDesign(conn, rec.name());
                    if (!finalized.finalized()) {
                        throw TypeLibraryErrorMapper.apiError(
                                TypeLibraryApiErrorCode.FINALIZE_PREVIEW_STALE,
                                "定稿静态检查未通过，与预演结论不一致: " + rec.name()
                        );
                    }
                    Map<String, Integer> actualVersions = new HashMap<>(finalized.versions().size());
                    for (FinalizedEntrySpec spec : finalized.versions()) {
                        actualVersions.put(spec.entry().fullName(), spec.entry().version());
                    }
                    if (actualVersions.size() != in.expected().size()) {
                        throw TypeLibraryErrorMapper.apiError(
                                TypeLibraryApiErrorCode.FINALIZE_PREVIEW_STALE,
                                "定稿产生的版本数量与预演依据不一致: " + rec.name()
                        );
                    }
                    for (ExpectedFinalizeConcept exp : in.expected()) {
                        Integer actualVer = actualVersions.get(exp.identifier());
                        if (actualVer == null || actualVer != exp.version()) {
                            throw TypeLibraryErrorMapper.apiError(
                                    TypeLibraryApiErrorCode.FINALIZE_PREVIEW_STALE,
                                    "实际定稿版本号与预演不一致: " + exp.identifier()
                            );
                        }
                    }
                    return finalized;
                });
            }
            return TypeLibraryJsonFormatter.formatFinalizeResult(result);
        });
    }

    public ObjectNode previewDesign(byte[] rawBody) {
        PreviewDesignRequest in = translateBusinessErrors(() ->
                TypeLibraryRequestParser.readPreviewDesignRequest(rawBody));
        return withLibraryLockAndTranslate(() -> {
            if (!in.includeConcepts()) {
                FinalizeResult result = designLibrary.previewDesign(in.design());
                return TypeLibraryJsonFormatter.formatFinalizeResult(result);
            }
            return JdbcTransactions.executeAndRollback(dataSource, conn -> {
                DraftTableOps.DesignRecord rec = requireOpenDesignRow(conn, in.design());
                List<DraftTableOps.DraftRecord> draftRecords = DraftTableOps.listDrafts(conn, rec.id());
                if (draftRecords.isEmpty()) {
                    throw new LibraryException(LibraryErrorCode.DESIGN_EMPTY, "设计内没有草稿: " + rec.name());
                }
                TypePackage pkg = DraftTableOps.readDesignPackageAsCurrentVersion(conn, rec);

                JdbcTypeCatalog catalogNoDrafts = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
                Map<String, String> canonicalByName = new LinkedHashMap<>();
                Map<String, CompositeTypeDef> draftByName = new LinkedHashMap<>();
                Map<String, Integer> targetVersionByName = new LinkedHashMap<>();
                for (CompositeTypeDef draft : pkg.types()) {
                    String ident = draft.identifier().format();
                    canonicalByName.put(ident, TypePackageWriter.writeTypeEntry(draft));
                    draftByName.put(ident, draft);
                    int nextVer = catalogNoDrafts.findLatestFinalized(ident)
                            .map(e -> e.version() + 1)
                            .orElse(1);
                    targetVersionByName.put(ident, nextVer);
                }

                Map<String, List<DynamicFieldResolution>> dynamicByOwner = new LinkedHashMap<>();
                for (DynamicFieldResolution res : StaticChecker.inspectDesignDynamicFields(pkg, catalogNoDrafts)) {
                    dynamicByOwner.computeIfAbsent(res.ownerIdentifier(), k -> new ArrayList<>()).add(res);
                }

                FinalizeResult result = DesignLibrary.finalizeDesign(conn, rec.name());
                Map<String, FinalizedEntrySpec> finalizedByName = new LinkedHashMap<>();
                if (result.finalized()) {
                    for (FinalizedEntrySpec spec : result.versions()) {
                        String ident = spec.entry().fullName();
                        finalizedByName.put(ident, spec);
                        targetVersionByName.put(ident, spec.entry().version());
                    }
                }
                Map<String, List<CheckError>> errorsByType = new LinkedHashMap<>();
                if (!result.finalized()) {
                    for (CheckError err : result.errors()) {
                        errorsByType.computeIfAbsent(err.at().type().format(), k -> new ArrayList<>()).add(err);
                    }
                }

                List<PreviewConceptView> conceptViews = new ArrayList<>(pkg.types().size());
                for (CompositeTypeDef draft : pkg.types()) {
                    String ident = draft.identifier().format();
                    FinalizedEntrySpec finSpec = finalizedByName.get(ident);
                    CompositeTypeDef displayDef = finSpec != null ? finSpec.entry().definition() : draft;
                    int targetVer = targetVersionByName.get(ident);
                    List<CheckError> ownErrors = finSpec != null
                            ? List.of()
                            : List.copyOf(errorsByType.getOrDefault(ident, List.of()));
                    boolean passed = result.finalized();
                    int otherDraftErrorCount = result.finalized()
                            ? 0
                            : (result.errors().size() - ownErrors.size());

                    SentenceRender rendered = tryRenderSentence(displayDef);
                    List<PreviewReferencedType> refs = collectPreviewReferencedTypes(
                            displayDef, catalogNoDrafts, draftByName, targetVersionByName);
                    List<PreviewDynamicField> dynFields = buildPreviewDynamicFields(
                            dynamicByOwner.getOrDefault(ident, List.of()), targetVersionByName);

                    conceptViews.add(new PreviewConceptView(
                            ident,
                            displayDef.name(),
                            targetVer,
                            canonicalByName.get(ident),
                            passed,
                            ownErrors,
                            otherDraftErrorCount,
                            displayDef,
                            rendered.text(),
                            rendered.errorCode(),
                            refs,
                            dynFields
                    ));
                }

                return TypeLibraryJsonFormatter.formatFinalizePreviewWithConcepts(
                        rec.name(), result, conceptViews);
            });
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
        return translateBusinessErrors(() -> sharedLock.withLock(action));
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

    private static DraftTableOps.DesignRecord requireOpenDesignRow(Connection conn, String design)
            throws SQLException {
        if (design == null || design.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NOT_FOUND, "未找到指定的设计");
        }
        Optional<DraftTableOps.DesignRecord> found = DraftTableOps.findDesign(conn, design);
        if (found.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NOT_FOUND, "未找到设计: " + design);
        }
        DraftTableOps.DesignRecord rec = found.get();
        if (!DbCodes.DESIGN_OPEN.equals(rec.status())) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NOT_OPEN, "目标设计不是进行中状态: " + design);
        }
        return rec;
    }

    private static DraftTableOps.DraftRecord requireDraftRow(
            Connection conn,
            DraftTableOps.DesignRecord design,
            String fullName
    ) throws SQLException {
        Optional<DraftTableOps.DraftRecord> draft = DraftTableOps.findDraft(conn, design.id(), fullName);
        if (draft.isEmpty()) {
            throw new LibraryException(
                    LibraryErrorCode.DRAFT_NOT_FOUND,
                    "设计“" + design.name() + "”中没有该类型的草稿: " + fullName
            );
        }
        return draft.get();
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

    private record SentenceRender(String text, String errorCode) {
    }

    private static SentenceRender tryRenderSentence(CompositeTypeDef def) {
        Map<String, String> fieldNames = new LinkedHashMap<>();
        for (FieldDef field : def.fields()) {
            fieldNames.putIfAbsent(field.identifier().value(), field.name());
        }
        try {
            return new SentenceRender(TemplateParser.display(def.sentence(), fieldNames), null);
        } catch (SyntaxException ex) {
            return new SentenceRender(null, ex.code().name());
        }
    }

    private static List<PreviewReferencedType> collectPreviewReferencedTypes(
            CompositeTypeDef def,
            TypeCatalog catalogNoDrafts,
            Map<String, CompositeTypeDef> draftByName,
            Map<String, Integer> targetVersionByName
    ) {
        record RefKey(String identifier, Integer version) {
        }
        Map<RefKey, PreviewReferencedType> byKey = new LinkedHashMap<>();
        for (TypeUsage usage : TypeDependencies.extractReferencedTypes(def, "")) {
            if (!(usage.typeRef() instanceof StaticTypeRef st)) {
                continue;
            }
            String fullName = st.name();
            boolean inDesign = draftByName.containsKey(fullName);
            Integer ver = st.version() != null
                    ? st.version()
                    : (inDesign ? targetVersionByName.get(fullName) : null);
            RefKey key = new RefKey(fullName, ver);
            if (byKey.containsKey(key)) {
                continue;
            }
            String target = ver != null ? fullName + "@" + ver : fullName;
            String displayName = null;
            if (inDesign) {
                displayName = draftByName.get(fullName).name();
            } else if (ver != null) {
                displayName = catalogNoDrafts.findFinalized(fullName, ver)
                        .map(CatalogEntry.FinalizedEntry::name)
                        .orElse(null);
            } else {
                displayName = catalogNoDrafts.findLatestFinalized(fullName)
                        .map(CatalogEntry.FinalizedEntry::name)
                        .orElse(null);
            }
            byKey.put(key, new PreviewReferencedType(target, fullName, ver, displayName, inDesign));
        }
        return List.copyOf(byKey.values());
    }

    private static List<PreviewDynamicField> buildPreviewDynamicFields(
            List<DynamicFieldResolution> resolutions,
            Map<String, Integer> targetVersionByName
    ) {
        List<PreviewDynamicField> out = new ArrayList<>(resolutions.size());
        for (DynamicFieldResolution res : resolutions) {
            boolean runtimeCheck = res.kind() == DynamicSourceKind.VALUE_DEF
                    || res.kind() == DynamicSourceKind.COMPOSITE_DEF;
            String kindLabel = switch (res.kind()) {
                case VALUE_DEF -> "值类型定义";
                case COMPOSITE_DEF -> "复合类型定义";
                case INVALID, INDETERMINATE -> null;
            };
            Integer ownerVersion = res.sourceOwnerVersion();
            if (runtimeCheck && ownerVersion == null && res.sourceOwner() != null) {
                ownerVersion = targetVersionByName.get(res.sourceOwner());
            }
            out.add(new PreviewDynamicField(
                    res.fieldIdentifier(),
                    res.fieldRawIndex(),
                    String.join(".", res.pathSegments()),
                    res.pathSegments(),
                    res.kind(),
                    runtimeCheck,
                    kindLabel,
                    res.sourceOwner(),
                    ownerVersion,
                    res.sourceField()
            ));
        }
        return List.copyOf(out);
    }
}
