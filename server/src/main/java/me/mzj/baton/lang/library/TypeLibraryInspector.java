package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.check.CheckResult;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryReadQueries;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.DependencyRow;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.DependentsRows;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.FinalizedHeader;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.OpenDraftHeader;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.StaticTypeOverview;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.TypeSummaryRow;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.VersionHistoryRow;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.TemplateParser;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 类型库只读检查与详情查询器（计划 2.8，纯 Java / JDBC，零 Spring 依赖）：
 * <ul>
 *   <li>类型总表、版本历史、直接依赖与被依赖委托 {@link TypeLibraryReadQueries} 经库表外键读取；</li>
 *   <li>定义句按字段名显示复用 1.4 的 {@link TemplateParser#display}（草稿定义句不合句法或含未知槽位时安全返回错误码）；</li>
 *   <li>草稿静态检查在同一只读连接上直接运行定稿第 1 步（{@link DraftTableOps#readDesignPackageAsCurrentVersion}
 *       + {@link StaticChecker#checkDesignPackage}，目录用 {@code withoutDrafts}），不写库、不调预演。</li>
 * </ul>
 */
public final class TypeLibraryInspector {

    public static final String BUILTIN_KIND_VALUE = "值类型";
    public static final String BUILTIN_KIND_COMPOSITE = "复合类型";

    public static final String SELECTED_KIND_BUILTIN = "内置";
    public static final String SELECTED_KIND_FINALIZED = "已定稿";
    public static final String SELECTED_KIND_DRAFT = "草稿";

    public record DraftMeta(String design, List<StaticTypeRef> cascadeCauses) {
        public DraftMeta {
            Objects.requireNonNull(design, "design");
            cascadeCauses = cascadeCauses == null ? List.of() : List.copyOf(cascadeCauses);
        }
    }

    public sealed interface SelectedTarget {
        record Builtin() implements SelectedTarget {
        }

        record Finalized(
                int version,
                String finalizedAt,
                String upgradeReason,
                List<StaticTypeRef> causes,
                boolean deprecated,
                boolean outdated
        ) implements SelectedTarget {
            public Finalized {
                Objects.requireNonNull(finalizedAt, "finalizedAt");
                Objects.requireNonNull(upgradeReason, "upgradeReason");
                causes = causes == null ? List.of() : List.copyOf(causes);
            }
        }

        record Draft(String design, List<StaticTypeRef> cascadeCauses) implements SelectedTarget {
            public Draft {
                Objects.requireNonNull(design, "design");
                cascadeCauses = cascadeCauses == null ? List.of() : List.copyOf(cascadeCauses);
            }
        }
    }

    public sealed interface DetailDefinition {
        record BuiltinValue(ValueTypeEntry valueType) implements DetailDefinition {
            public BuiltinValue {
                Objects.requireNonNull(valueType, "valueType");
            }
        }

        record Composite(CompositeTypeDef compositeType) implements DetailDefinition {
            public Composite {
                Objects.requireNonNull(compositeType, "compositeType");
            }
        }
    }

    public record DraftCheckResult(
            boolean passed,
            List<CheckError> errors,
            int otherDraftErrorCount
    ) {
        public DraftCheckResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    public record TypeDetailView(
            String identifier,
            String category,
            String builtinKind,
            Integer latestVersion,
            List<Integer> versions,
            DraftMeta draft,
            SelectedTarget selected,
            DetailDefinition definition,
            String sentenceDisplay,
            String sentenceDisplayError,
            List<DependencyRow> dependencies,
            DependentsRows dependents,
            DraftCheckResult checkResult
    ) {
    }

    private record SentenceDisplayOutcome(String text, String errorCode) {
    }

    private TypeLibraryInspector() {
    }

    public static List<TypeSummaryRow> listTypes(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return JdbcTransactions.read(dataSource, TypeLibraryReadQueries::queryTypeSummaries);
    }

    public static List<VersionHistoryRow> listVersionHistory(DataSource dataSource, String fullName) {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(fullName, "fullName");
        List<VersionHistoryRow> rows = JdbcTransactions.read(
                dataSource, conn -> TypeLibraryReadQueries.queryVersionHistory(conn, fullName));
        if (rows.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.TYPE_NOT_FOUND, "该类型没有任何已定稿版本: " + fullName);
        }
        return rows;
    }

    public static TypeDetailView inspectTypeDetail(
            DataSource dataSource,
            TypeRef targetRef,
            boolean requestDraftView
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(targetRef, "targetRef");
        return JdbcTransactions.read(dataSource, conn -> inspectTypeDetail(conn, targetRef, requestDraftView));
    }

    public static TypeDetailView inspectTypeDetail(
            Connection conn,
            TypeRef targetRef,
            boolean requestDraftView
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(targetRef, "targetRef");

        if (targetRef instanceof DynamicFieldTypeRef) {
            throw new ModelFormatException(
                    ModelErrorCode.TYPE_INVALID,
                    "类型详情不接受动态类型写法: " + targetRef.format()
            );
        }

        if (targetRef instanceof BuiltinTypeRef b) {
            if (requestDraftView) {
                throw new ModelFormatException(
                        ModelErrorCode.TYPE_BUILTIN,
                        "内置类型没有草稿: " + b.format()
                );
            }
            Optional<CatalogEntry.BuiltinEntry> found = TypeLibraryReadQueries.findBuiltin(conn, b);
            if (found.isEmpty()) {
                throw new LibraryException(LibraryErrorCode.TYPE_NOT_FOUND, "未找到内置类型: " + b.format());
            }
            DependentsRows emptyDependents = new DependentsRows(List.of(), List.of());
            return switch (found.get()) {
                case CatalogEntry.BuiltinValue bv -> new TypeDetailView(
                        b.name(),
                        TypeLibraryReadQueries.CATEGORY_BUILTIN,
                        BUILTIN_KIND_VALUE,
                        null,
                        List.of(),
                        null,
                        new SelectedTarget.Builtin(),
                        new DetailDefinition.BuiltinValue(bv.definition()),
                        null,
                        null,
                        List.of(),
                        emptyDependents,
                        null
                );
                case CatalogEntry.BuiltinComposite bc -> {
                    SentenceDisplayOutcome disp = tryRenderSentenceDisplay(bc.definition());
                    yield new TypeDetailView(
                            b.name(),
                            TypeLibraryReadQueries.CATEGORY_BUILTIN,
                            BUILTIN_KIND_COMPOSITE,
                            null,
                            List.of(),
                            null,
                            new SelectedTarget.Builtin(),
                            new DetailDefinition.Composite(bc.definition()),
                            disp.text(),
                            disp.errorCode(),
                            List.of(),
                            emptyDependents,
                            null
                    );
                }
            };
        }

        StaticTypeRef s = (StaticTypeRef) targetRef;
        if (s.version() != null && requestDraftView) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_VALUE_INVALID,
                    "指定版本号的类型名不能同时请求 view=draft: " + s.format()
            );
        }

        String fullName = s.name();
        StaticTypeOverview overview = TypeLibraryReadQueries.queryStaticTypeOverview(conn, fullName);

        boolean chooseDraft;
        FinalizedHeader chosenFinal = null;
        OpenDraftHeader chosenDraft = null;

        if (s.version() != null) {
            Optional<FinalizedHeader> verOpt = overview.findVersion(s.version());
            if (verOpt.isEmpty()) {
                throw new LibraryException(
                        LibraryErrorCode.VERSION_NOT_FOUND,
                        "已定稿版本不存在: " + s.format()
                );
            }
            chooseDraft = false;
            chosenFinal = verOpt.get();
        } else if (requestDraftView) {
            if (!overview.existsInLibrary()) {
                throw new LibraryException(LibraryErrorCode.TYPE_NOT_FOUND, "未找到类型: " + fullName);
            }
            if (overview.openDraft().isEmpty()) {
                throw new LibraryException(LibraryErrorCode.DRAFT_NOT_FOUND, "该类型当前没有进行中草稿: " + fullName);
            }
            chooseDraft = true;
            chosenDraft = overview.openDraft().get();
        } else {
            if (!overview.existsInLibrary()) {
                throw new LibraryException(LibraryErrorCode.TYPE_NOT_FOUND, "未找到类型: " + fullName);
            }
            Optional<FinalizedHeader> latestOpt = overview.latestFinalized();
            if (latestOpt.isPresent()) {
                chooseDraft = false;
                chosenFinal = latestOpt.get();
            } else {
                chooseDraft = true;
                chosenDraft = overview.openDraft().get();
            }
        }

        String category = overview.finalizedVersions().isEmpty()
                ? TypeLibraryReadQueries.CATEGORY_DRAFT_ONLY
                : TypeLibraryReadQueries.CATEGORY_FINALIZED;
        Integer latestVersion = overview.latestFinalized().map(FinalizedHeader::versionNo).orElse(null);
        List<Integer> versionNumbers = new ArrayList<>(overview.finalizedVersions().size());
        for (FinalizedHeader fh : overview.finalizedVersions()) {
            versionNumbers.add(fh.versionNo());
        }
        DraftMeta draftMeta = overview.openDraft()
                .map(d -> new DraftMeta(d.designName(), d.cascadeCauses()))
                .orElse(null);

        CompositeTypeDef selectedDef;
        SelectedTarget selectedTarget;
        long selectedVersionId;
        Long selectedOpenDesignId;
        DraftCheckResult checkResult = null;

        if (chooseDraft) {
            selectedDef = TypeLibraryReadQueries.readDraftDefinition(conn, chosenDraft.versionId(), fullName);
            selectedTarget = new SelectedTarget.Draft(chosenDraft.designName(), chosenDraft.cascadeCauses());
            selectedVersionId = chosenDraft.versionId();
            selectedOpenDesignId = chosenDraft.designId();
            checkResult = evaluateDraftStaticCheck(conn, chosenDraft, fullName);
        } else {
            selectedDef = TypeLibraryReadQueries.readFinalizedDefinition(conn, chosenFinal.versionId());
            selectedTarget = new SelectedTarget.Finalized(
                    chosenFinal.versionNo(),
                    chosenFinal.finalizedAt(),
                    chosenFinal.upgradeReason(),
                    chosenFinal.causes(),
                    chosenFinal.deprecated(),
                    chosenFinal.outdated()
            );
            selectedVersionId = chosenFinal.versionId();
            selectedOpenDesignId = null;
        }

        SentenceDisplayOutcome disp = tryRenderSentenceDisplay(selectedDef);
        List<DependencyRow> dependencies = TypeLibraryReadQueries.queryDirectStaticDependencies(
                conn, selectedVersionId, selectedOpenDesignId);
        DependentsRows dependents = TypeLibraryReadQueries.queryDirectDependents(
                conn, fullName, latestVersion);

        return new TypeDetailView(
                fullName,
                category,
                null,
                latestVersion,
                List.copyOf(versionNumbers),
                draftMeta,
                selectedTarget,
                new DetailDefinition.Composite(selectedDef),
                disp.text(),
                disp.errorCode(),
                dependencies,
                dependents,
                checkResult
        );
    }

    private static SentenceDisplayOutcome tryRenderSentenceDisplay(CompositeTypeDef def) {
        Map<String, String> fieldNames = new LinkedHashMap<>();
        for (FieldDef field : def.fields()) {
            fieldNames.putIfAbsent(field.identifier().value(), field.name());
        }
        try {
            String rendered = TemplateParser.display(def.sentence(), fieldNames);
            return new SentenceDisplayOutcome(rendered, null);
        } catch (SyntaxException ex) {
            return new SentenceDisplayOutcome(null, ex.code().name());
        }
    }

    private static DraftCheckResult evaluateDraftStaticCheck(
            Connection conn,
            OpenDraftHeader draftHeader,
            String fullName
    ) throws SQLException {
        DraftTableOps.DesignRecord designRecord = new DraftTableOps.DesignRecord(
                draftHeader.designId(),
                draftHeader.designName(),
                draftHeader.designDescription(),
                DbCodes.DESIGN_OPEN
        );
        TypePackage pkg = DraftTableOps.readDesignPackageAsCurrentVersion(conn, designRecord);
        JdbcTypeCatalog catalogNoDrafts = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        CheckResult result = StaticChecker.checkDesignPackage(pkg, catalogNoDrafts);

        List<CheckError> ownErrors = new ArrayList<>();
        for (CheckError err : result.errors()) {
            if (err.at().type().format().equals(fullName)) {
                ownErrors.add(err);
            }
        }
        int otherCount = result.errors().size() - ownErrors.size();
        return new DraftCheckResult(result.errors().isEmpty(), ownErrors, otherCount);
    }
}
