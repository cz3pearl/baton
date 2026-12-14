package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityHandler;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxDatabaseProvider;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.AbandonResult;
import me.mzj.baton.lang.library.CascadeItem;
import me.mzj.baton.lang.library.DesignLibrary;
import me.mzj.baton.lang.library.DesignView;
import me.mzj.baton.lang.library.DraftView;
import me.mzj.baton.lang.library.ExportResult;
import me.mzj.baton.lang.library.FinalizeResult;
import me.mzj.baton.lang.library.ImportPreviewResult;
import me.mzj.baton.lang.library.ImportPreviewResult.ImportedTypeChange;
import me.mzj.baton.lang.library.LibraryException;
import me.mzj.baton.lang.library.state.LibraryStateExpectation;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.ModelFormatException;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 类型库第 4 层设计与版本操作的 JSON 适配（计划 2.3–2.5，docs/tests/README.md 三、6）：
 * {@code library.create_design}、{@code abandon_design}、{@code create_draft}、{@code save_draft}、{@code delete_draft}、
 * {@code finalize}、{@code preview}、{@code deprecate}、{@code delete_version}。
 * <p>
 * 每次运行在新建的沙盒库里：按输入的 {@code state} 预置 → 读出操作前状态 → 执行操作 → 读出操作后状态；
 * 前后状态作为附件交给运行器的后状态核对（{@link LibraryStateExpectation}），mvn test 与验证台共用。绝不碰正式库。
 */
public final class LibraryCapabilities {

    public static final String CREATE_DESIGN = "library.create_design";
    public static final String ABANDON_DESIGN = "library.abandon_design";
    public static final String CREATE_DRAFT = "library.create_draft";
    public static final String SAVE_DRAFT = "library.save_draft";
    public static final String DELETE_DRAFT = "library.delete_draft";
    public static final String FINALIZE = "library.finalize";
    public static final String PREVIEW = "library.preview";
    public static final String DEPRECATE = "library.deprecate";
    public static final String DELETE_VERSION = "library.delete_version";
    public static final String EXPORT = "library.export";
    public static final String IMPORT_PREVIEW = "library.import_preview";
    public static final String IMPORT = "library.import";

    /** 附件名：{@code {"before": 状态, "after": 状态}}。 */
    public static final String STATE_ATTACHMENT = "library.state";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final String DRAFT_GROUP = "TC-V-DRAFT";
    private static final String FINAL_GROUP = "TC-V-FINAL";
    private static final String CASCADE_GROUP = "TC-V-CASCADE";
    private static final String IO_GROUP = "TC-V-IO";

    private static final Set<String> DESIGN_TARGET_KEYS = Set.of("state", "design");
    private static final Set<String> DELETE_DRAFT_KEYS = Set.of("state", "design", "identifier");
    private static final Set<String> VERSION_NAME_KEYS = Set.of("state", "name");

    private LibraryCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");
        register(builder, provider, CREATE_DESIGN, "新建设计", List.of(DRAFT_GROUP),
                "见 docs/tests/README.md 三、6（{\"design\": {name, description?, status}}，或 FORMAT_* / DESIGN_NAME_RESERVED / DESIGN_NAME_EXISTS / STORAGE_CONFLICT）");
        register(builder, provider, ABANDON_DESIGN, "放弃设计", List.of(DRAFT_GROUP),
                "见 docs/tests/README.md 三、6（{design, status, deleted_drafts}，或 DESIGN_NOT_FOUND / DESIGN_NOT_OPEN）");
        register(builder, provider, CREATE_DRAFT, "新建草稿", List.of(DRAFT_GROUP),
                "见 docs/tests/README.md 三、6（{design, entry}，或 FORMAT_* / TYPE_* / DESIGN_* / DRAFT_ALREADY_EXISTS / REFERENCE_UNRESOLVED / STORAGE_CONFLICT）");
        register(builder, provider, SAVE_DRAFT, "保存草稿", List.of(DRAFT_GROUP),
                "见 docs/tests/README.md 三、6（{design, entry}，或 FORMAT_* / DESIGN_* / DRAFT_NOT_FOUND / REFERENCE_UNRESOLVED / STORAGE_CONFLICT）");
        register(builder, provider, DELETE_DRAFT, "删除草稿", List.of(DRAFT_GROUP),
                "见 docs/tests/README.md 三、6（{design, deleted}，或 TYPE_INVALID / TYPE_BUILTIN / DESIGN_* / DRAFT_NOT_FOUND）");
        register(builder, provider, FINALIZE, "定稿", List.of(FINAL_GROUP, CASCADE_GROUP),
                "见 docs/tests/README.md 三、6（{finalized, versions, cascade, cascade_design?} 或 {finalized: false, errors}，或 DESIGN_NOT_FOUND / DESIGN_NOT_OPEN / DESIGN_EMPTY / STORAGE_CONFLICT）");
        register(builder, provider, PREVIEW, "预演", List.of(CASCADE_GROUP),
                "见 docs/tests/README.md 三、6（与 library.finalize 相同，但不修改类型库状态）");
        register(builder, provider, DEPRECATE, "标为不再推荐", List.of(FINAL_GROUP),
                "见 docs/tests/README.md 三、6（{name, deprecated}，或 TYPE_INVALID / TYPE_BUILTIN / NOT_FINALIZED / VERSION_NOT_FOUND）");
        register(builder, provider, DELETE_VERSION, "删除版本", List.of(FINAL_GROUP),
                "见 docs/tests/README.md 三、6（TYPE_INVALID / TYPE_BUILTIN / NOT_FINALIZED / VERSION_NOT_FOUND / VERSION_CANNOT_DELETE）");
        register(builder, provider, EXPORT, "导出设计包", List.of(IO_GROUP),
                "见 docs/tests/README.md 三、6（{package, references}，或 DESIGN_NOT_FOUND / DESIGN_NOT_OPEN / DESIGN_EMPTY）");
        register(builder, provider, IMPORT_PREVIEW, "导入预览", List.of(IO_GROUP),
                "见 docs/tests/README.md 三、6（{valid: true, design, design_action, description?, description_action, types} 或 {valid: false, errors}，或 FORMAT_* / DESIGN_* / DRAFT_ALREADY_EXISTS / REFERENCE_UNRESOLVED / STORAGE_CONFLICT）");
        register(builder, provider, IMPORT, "导入确认", List.of(IO_GROUP),
                "见 docs/tests/README.md 三、6（与通过态导入预览相同并落库，或 FORMAT_* / DESIGN_* / DRAFT_ALREADY_EXISTS / REFERENCE_UNRESOLVED / STORAGE_CONFLICT / IMPORT_PREVIEW_STALE）");
    }

    private static void register(
            CapabilityRegistry.Builder builder,
            SandboxDatabaseProvider provider,
            String name,
            String title,
            List<String> groups,
            String outputDescription
    ) {
        CapabilityHandler handler = (input, ctx) -> run(name, input, ctx, provider);
        PostStateVerifier verifier = (input, response, attachments) -> verifyPostState(name, input, response, attachments);
        builder.register(new RegisteredCapability(
                CapabilityLayer.TYPE_LIBRARY,
                name,
                title,
                InputFormat.JSON,
                outputDescription,
                groups,
                handler,
                null,
                null,
                null,
                verifier
        ));
    }

    // ==================== 运行 ====================

    private static JsonNode run(String capability, JsonNode input, CallContext ctx, SandboxDatabaseProvider provider) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException(capability + " 的输入必须是 JSON 对象");
        }
        checkExtraKeys(capability, input);
        JsonNode state = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");
        String bodyText = CanonicalJsonPrinter.printJsonNode(body);

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            JsonNode before;
            try {
                before = LibraryStateSeeder.seed(ds, state);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }
            JsonNode response = execute(capability, bodyText, new DesignLibrary(ds));
            JsonNode after = LibraryStateExporter.read(ds);
            ObjectNode states = NF.objectNode();
            states.set("before", before);
            states.set("after", after);
            ctx.attach(STATE_ATTACHMENT, states);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static void checkExtraKeys(String capability, JsonNode input) {
        Set<String> allowed = switch (capability) {
            case ABANDON_DESIGN, FINALIZE, PREVIEW, EXPORT -> DESIGN_TARGET_KEYS;
            case DELETE_DRAFT -> DELETE_DRAFT_KEYS;
            case DEPRECATE, DELETE_VERSION -> VERSION_NAME_KEYS;
            default -> null;
        };
        if (allowed == null) {
            return;
        }
        for (Iterator<String> it = input.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!allowed.contains(key)) {
                throw new CapabilityInputException(capability + " 的输入包含未知字段: " + key
                        + "（仅允许 " + String.join("、", allowed.stream().sorted().toList()) + "）");
            }
        }
    }

    private static JsonNode execute(String capability, String bodyText, DesignLibrary library) {
        try {
            return switch (capability) {
                case CREATE_DESIGN -> {
                    LibraryInputReader.CreateDesign in = LibraryInputReader.readCreateDesign(bodyText);
                    DesignView view = library.createDesign(in.name(), in.description());
                    ObjectNode design = NF.objectNode();
                    design.put("name", view.name());
                    if (view.description() != null) {
                        design.put("description", view.description());
                    }
                    design.put("status", view.status());
                    yield ok("design", design);
                }
                case ABANDON_DESIGN -> {
                    LibraryInputReader.AbandonDesign in = LibraryInputReader.readAbandonDesign(bodyText);
                    AbandonResult result = library.abandonDesign(in.design());
                    ObjectNode payload = NF.objectNode();
                    payload.put("design", result.design());
                    payload.put("status", DesignView.STATUS_ABANDONED);
                    ArrayNode deleted = payload.putArray("deleted_drafts");
                    result.deletedDrafts().forEach(deleted::add);
                    yield okObject(payload);
                }
                case CREATE_DRAFT -> {
                    LibraryInputReader.CreateDraft in = LibraryInputReader.readCreateDraft(bodyText);
                    DraftView view = in.identifier() != null
                            ? library.createDraftFromLatest(in.design(), in.identifier())
                            : library.createDraftFromEntry(in.design(), in.entry());
                    yield draftResult(view);
                }
                case SAVE_DRAFT -> {
                    LibraryInputReader.SaveDraft in = LibraryInputReader.readSaveDraft(bodyText);
                    yield draftResult(library.saveDraft(in.design(), in.entry()));
                }
                case DELETE_DRAFT -> {
                    LibraryInputReader.DeleteDraft in = LibraryInputReader.readDeleteDraft(bodyText);
                    String deleted = library.deleteDraft(in.design(), in.identifier());
                    ObjectNode payload = NF.objectNode();
                    payload.put("design", in.design());
                    payload.put("deleted", deleted);
                    yield okObject(payload);
                }
                case FINALIZE -> {
                    LibraryInputReader.FinalizeDesign in = LibraryInputReader.readFinalizeDesign(bodyText);
                    FinalizeResult result = library.finalizeDesign(in.design());
                    yield finalizeResult(result);
                }
                case PREVIEW -> {
                    LibraryInputReader.FinalizeDesign in = LibraryInputReader.readFinalizeDesign(bodyText);
                    FinalizeResult result = library.previewDesign(in.design());
                    yield finalizeResult(result);
                }
                case DEPRECATE -> {
                    LibraryInputReader.VersionTarget in = LibraryInputReader.readVersionTarget(bodyText);
                    library.deprecate(in.target());
                    ObjectNode payload = NF.objectNode();
                    payload.put("name", in.rawName());
                    payload.put("deprecated", true);
                    yield okObject(payload);
                }
                case DELETE_VERSION -> {
                    LibraryInputReader.VersionTarget in = LibraryInputReader.readVersionTarget(bodyText);
                    library.deleteVersion(in.target());
                    throw new IllegalStateException("deleteVersion 按 V9 必须拒绝");
                }
                case EXPORT -> {
                    LibraryInputReader.ExportDesign in = LibraryInputReader.readExportDesign(bodyText);
                    ExportResult result = library.exportDesign(in.design());
                    ObjectNode payload = NF.objectNode();
                    payload.set("package", LibraryStateExporter.packageJson(result.designPackage()));
                    payload.set("references", LibraryStateExporter.referencedTypesJson(result.references()));
                    yield okObject(payload);
                }
                case IMPORT_PREVIEW -> {
                    LibraryInputReader.ImportPreview in = LibraryInputReader.readImportPreview(bodyText);
                    yield importPreviewResult(library.previewImport(in.designPackage()));
                }
                case IMPORT -> {
                    LibraryInputReader.ImportConfirm in = LibraryInputReader.readImportConfirm(bodyText);
                    yield importPreviewResult(library.confirmImport(in.designPackage(), in.preview()));
                }
                default -> throw new IllegalArgumentException("未知的类型库能力: " + capability);
            };
        } catch (ModelFormatException ex) {
            return error(ex.code().name());
        } catch (LibraryException ex) {
            return error(ex.code().name());
        } catch (DbStorageException ex) {
            return error(ex.code().name());
        }
    }

    private static JsonNode draftResult(DraftView view) {
        ObjectNode payload = NF.objectNode();
        payload.put("design", view.design());
        payload.set("entry", LibraryStateExporter.entryJson(view.entry()));
        return okObject(payload);
    }

    private static JsonNode importPreviewResult(ImportPreviewResult result) {
        ObjectNode payload = NF.objectNode();
        switch (result) {
            case ImportPreviewResult.Valid valid -> {
                payload.put("valid", true);
                payload.put("design", valid.design());
                payload.put("design_action", valid.designAction());
                if (valid.description() != null) {
                    payload.put("description", valid.description());
                }
                payload.put("description_action", valid.descriptionAction());
                ArrayNode types = payload.putArray("types");
                for (ImportedTypeChange item : valid.types()) {
                    ObjectNode node = NF.objectNode();
                    node.put("identifier", item.identifier());
                    node.put("action", item.action());
                    if (item.baseVersion() != null) {
                        node.put("base_version", item.baseVersion());
                    }
                    types.add(node);
                }
            }
            case ImportPreviewResult.Invalid invalid -> {
                payload.put("valid", false);
                payload.set("errors", errorsArray(invalid.errors()));
            }
        }
        return okObject(payload);
    }

    private static JsonNode finalizeResult(FinalizeResult result) {
        ObjectNode payload = NF.objectNode();
        payload.put("finalized", result.finalized());
        if (result.finalized()) {
            ArrayNode versions = payload.putArray("versions");
            for (FinalizedEntrySpec spec : result.versions()) {
                versions.add(LibraryStateExporter.finalizedEntryJson(spec));
            }
            ArrayNode cascade = payload.putArray("cascade");
            for (CascadeItem item : result.cascade()) {
                cascade.add(cascadeItemJson(item));
            }
            if (result.cascadeDesign() != null) {
                payload.put("cascade_design", result.cascadeDesign());
            }
        } else {
            payload.set("errors", errorsArray(result.errors()));
        }
        return okObject(payload);
    }

    private static ObjectNode cascadeItemJson(CascadeItem item) {
        ObjectNode node = NF.objectNode();
        switch (item) {
            case CascadeItem.Upgraded u -> {
                FinalizedEntrySpec spec = u.spec();
                node.put("identifier", spec.entry().fullName());
                node.put("result", CascadeItem.RESULT_UPGRADED);
                node.put("version", spec.entry().version());
                node.put("upgrade_reason", spec.upgradeReason());
                node.set("causes", causesArray(spec.causes()));
                if (spec.entry().deprecated()) {
                    node.put("deprecated", true);
                }
                node.set("entry", LibraryStateExporter.entryJson(spec.entry().definition()));
            }
            case CascadeItem.CheckFailed cf -> {
                node.put("identifier", cf.identifier());
                node.put("result", CascadeItem.RESULT_CHECK_FAILED);
                node.set("causes", causesArray(cf.causes()));
                node.set("errors", errorsArray(cf.errors()));
                node.set("entry", LibraryStateExporter.entryJson(cf.entry()));
            }
            case CascadeItem.HasDraft hd -> {
                node.put("identifier", hd.identifier());
                node.put("result", CascadeItem.RESULT_HAS_DRAFT);
            }
            case CascadeItem.Waiting w -> {
                node.put("identifier", w.identifier());
                node.put("result", CascadeItem.RESULT_WAITING);
            }
        }
        return node;
    }

    private static ArrayNode causesArray(List<StaticTypeRef> causes) {
        ArrayNode arr = NF.arrayNode();
        for (StaticTypeRef c : causes) {
            arr.add(c.format());
        }
        return arr;
    }

    private static ArrayNode errorsArray(List<CheckError> errors) {
        ArrayNode arr = NF.arrayNode();
        for (CheckError err : errors) {
            ObjectNode item = NF.objectNode();
            item.put("rule", err.rule());
            item.put("at", err.atText());
            arr.add(item);
        }
        return arr;
    }

    // ==================== 后状态核对 ====================

    private static Optional<PostStateVerifier.PostStateMismatch> verifyPostState(
            String capability,
            JsonNode input,
            JsonNode response,
            java.util.Map<String, JsonNode> attachments
    ) {
        JsonNode states = attachments.get(STATE_ATTACHMENT);
        if (states == null) {
            return Optional.of(new PostStateVerifier.PostStateMismatch(
                    "能力没有挂上操作前后的类型库状态", "<无>", "<无>"));
        }
        return LibraryStateExpectation
                .verify(capability, input, response, states.get("before"), states.get("after"))
                .map(m -> new PostStateVerifier.PostStateMismatch(
                        m.summary(),
                        JsonResultComparator.formatJson(m.expectedState()),
                        JsonResultComparator.formatJson(m.actualState())));
    }

    // ==================== 结果信封 ====================

    private static ObjectNode ok(String key, JsonNode value) {
        ObjectNode payload = NF.objectNode();
        payload.set(key, value);
        return okObject(payload);
    }

    private static ObjectNode okObject(ObjectNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode error(String code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code);
        return root;
    }
}
