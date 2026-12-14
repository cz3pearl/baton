package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.check.StaticChecker.DynamicSourceKind;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.DependencyRow;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.DraftDependentRow;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.FinalizedDependentRow;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.TypeSummaryRow;
import me.mzj.baton.lang.db.TypeLibraryReadQueries.VersionHistoryRow;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.AbandonResult;
import me.mzj.baton.lang.library.CascadeItem;
import me.mzj.baton.lang.library.DesignView;
import me.mzj.baton.lang.library.DraftView;
import me.mzj.baton.lang.library.ExportResult;
import me.mzj.baton.lang.library.FinalizeResult;
import me.mzj.baton.lang.library.ImportPreviewResult;
import me.mzj.baton.lang.library.ImportPreviewResult.ImportedTypeChange;
import me.mzj.baton.lang.library.TypeLibraryInspector;
import me.mzj.baton.lang.library.TypeLibraryInspector.DetailDefinition;
import me.mzj.baton.lang.library.TypeLibraryInspector.DraftCheckResult;
import me.mzj.baton.lang.library.TypeLibraryInspector.DraftMeta;
import me.mzj.baton.lang.library.TypeLibraryInspector.SelectedTarget;
import me.mzj.baton.lang.library.TypeLibraryInspector.TypeDetailView;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.TypePackageWriter;
import me.mzj.baton.lang.model.ValueTypeEntry;

import java.util.List;
import java.util.Map;

/**
 * 类型库接口响应 JSON 组装器：输出与 docs/tests/README.md 第三节第 5、6 小节及
 * docs/design/type-library-api.md 完全同形的 JSON 对象。
 */
final class TypeLibraryJsonFormatter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    record DesignSummary(String name, String description, String statusLabel, int draftCount) {
    }

    record DesignDetail(
            String name,
            String description,
            String statusLabel,
            List<CompositeTypeDef> drafts,
            Map<String, List<StaticTypeRef>> cascadeCauses
    ) {
    }

    record DraftVerifyView(
            String mode,
            String design,
            CompositeTypeDef entry,
            String canonicalText,
            String savedCanonicalText,
            String sentenceDisplay,
            String sentenceDisplayError,
            DraftCheckResult checkResult
    ) {
    }

    record PreviewReferencedType(
            String target,
            String identifier,
            Integer version,
            String name,
            boolean inDesign
    ) {
    }

    record PreviewDynamicField(
            String fieldIdentifier,
            int fieldRawIndex,
            String path,
            List<String> pathSegments,
            DynamicSourceKind kind,
            boolean runtimeCheck,
            String kindLabel,
            String sourceOwner,
            Integer sourceOwnerVersion,
            String sourceField
    ) {
    }

    record PreviewConceptView(
            String identifier,
            String name,
            int targetVersion,
            String canonicalText,
            boolean passed,
            List<CheckError> errors,
            int otherDraftErrorCount,
            CompositeTypeDef definition,
            String sentenceDisplay,
            String sentenceDisplayError,
            List<PreviewReferencedType> referencedTypes,
            List<PreviewDynamicField> dynamicFields
    ) {
    }

    private TypeLibraryJsonFormatter() {
    }

    static ObjectNode formatLookup(CatalogEntry entry) {
        ObjectNode out = NF.objectNode();
        switch (entry) {
            case CatalogEntry.BuiltinEntry b -> {
                out.put("status", b.status().label());
                out.put("name", b.name());
            }
            case CatalogEntry.DraftEntry d -> {
                out.put("status", d.status().label());
                out.put("design", d.designName());
                out.put("name", d.name());
            }
            case CatalogEntry.FinalizedEntry f -> {
                out.put("status", f.status().label());
                out.put("version", f.version());
                out.put("name", f.name());
                out.put("deprecated", f.deprecated());
            }
        }
        return out;
    }

    static ObjectNode formatVersionHistory(String identifier, List<VersionHistoryRow> rows) {
        ObjectNode out = NF.objectNode();
        out.put("identifier", identifier);
        ArrayNode versions = out.putArray("versions");
        for (VersionHistoryRow row : rows) {
            ObjectNode raw = (ObjectNode) LibraryStateExporter.finalizedEntryJson(row.spec());
            ObjectNode ordered = NF.objectNode();
            for (Map.Entry<String, JsonNode> field : raw.properties()) {
                ordered.set(field.getKey(), field.getValue());
                if ("version".equals(field.getKey())) {
                    ordered.put("finalized_at", row.finalizedAt());
                }
            }
            versions.add(ordered);
        }
        return out;
    }

    static ObjectNode formatTypeList(List<TypeSummaryRow> rows) {
        ObjectNode out = NF.objectNode();
        ArrayNode types = out.putArray("types");
        for (TypeSummaryRow row : rows) {
            ObjectNode item = NF.objectNode();
            item.put("identifier", row.identifier());
            item.put("name", row.name());
            if (row.description() != null) {
                item.put("description", row.description());
            }
            item.put("category", row.category());
            if (row.latestVersion() != null) {
                item.put("latest_version", row.latestVersion());
            }
            item.put("has_draft", row.hasDraft());
            if (row.draftDesign() != null) {
                item.put("draft_design", row.draftDesign());
            }
            item.put("deprecated", row.deprecated());
            item.put("outdated", row.outdated());
            types.add(item);
        }
        return out;
    }

    static ObjectNode formatTypeDetail(TypeDetailView view) {
        ObjectNode out = NF.objectNode();
        out.put("identifier", view.identifier());
        out.put("category", view.category());
        if (view.builtinKind() != null) {
            out.put("builtin_kind", view.builtinKind());
        }
        if (view.latestVersion() != null) {
            out.put("latest_version", view.latestVersion());
        }
        ArrayNode versions = out.putArray("versions");
        for (Integer ver : view.versions()) {
            versions.add(ver);
        }
        if (view.draft() != null) {
            DraftMeta dm = view.draft();
            ObjectNode draftObj = NF.objectNode();
            draftObj.put("design", dm.design());
            if (!dm.cascadeCauses().isEmpty()) {
                draftObj.set("cascade_causes", causesArray(dm.cascadeCauses()));
            }
            out.set("draft", draftObj);
        }

        ObjectNode selectedObj = NF.objectNode();
        switch (view.selected()) {
            case SelectedTarget.Builtin ignored -> selectedObj.put("kind", TypeLibraryInspector.SELECTED_KIND_BUILTIN);
            case SelectedTarget.Finalized fin -> {
                selectedObj.put("kind", TypeLibraryInspector.SELECTED_KIND_FINALIZED);
                selectedObj.put("version", fin.version());
                selectedObj.put("finalized_at", fin.finalizedAt());
                selectedObj.put("upgrade_reason", fin.upgradeReason());
                if (!fin.causes().isEmpty()) {
                    selectedObj.set("causes", causesArray(fin.causes()));
                }
                selectedObj.put("deprecated", fin.deprecated());
                selectedObj.put("outdated", fin.outdated());
            }
            case SelectedTarget.Draft dr -> {
                selectedObj.put("kind", TypeLibraryInspector.SELECTED_KIND_DRAFT);
                selectedObj.put("design", dr.design());
                if (!dr.cascadeCauses().isEmpty()) {
                    selectedObj.set("cascade_causes", causesArray(dr.cascadeCauses()));
                }
            }
        }
        out.set("selected", selectedObj);

        switch (view.definition()) {
            case DetailDefinition.BuiltinValue bv -> {
                ValueTypeEntry vt = bv.valueType();
                ObjectNode defNode = NF.objectNode();
                defNode.put("identifier", vt.identifier().format());
                defNode.put("name", vt.name());
                if (vt.description() != null) {
                    defNode.put("description", vt.description());
                }
                out.set("definition", defNode);
            }
            case DetailDefinition.Composite comp -> {
                out.set("definition", LibraryStateExporter.entryJson(comp.compositeType()));
                if (view.selected() instanceof SelectedTarget.Draft) {
                    out.put("canonical_text", TypePackageWriter.writeTypeEntry(comp.compositeType()));
                }
            }
        }

        if (view.sentenceDisplay() != null) {
            out.put("sentence_display", view.sentenceDisplay());
        }
        if (view.sentenceDisplayError() != null) {
            out.put("sentence_display_error", view.sentenceDisplayError());
        }

        ArrayNode depsArr = out.putArray("dependencies");
        for (DependencyRow dep : view.dependencies()) {
            ObjectNode depNode = NF.objectNode();
            depNode.put("target", dep.target());
            depNode.put("identifier", dep.identifier());
            if (dep.version() != null) {
                depNode.put("version", dep.version());
            }
            if (dep.name() != null) {
                depNode.put("name", dep.name());
            }
            if (dep.latestVersion() != null) {
                depNode.put("latest_version", dep.latestVersion());
            }
            depNode.put("outdated", dep.outdated());
            depNode.put("exists", dep.exists());
            depNode.put("has_draft", dep.hasDraft());
            depsArr.add(depNode);
        }

        ObjectNode dependentsObj = NF.objectNode();
        ArrayNode finDepsArr = dependentsObj.putArray("finalized");
        for (FinalizedDependentRow fdep : view.dependents().finalized()) {
            ObjectNode n = NF.objectNode();
            n.put("identifier", fdep.identifier());
            n.put("name", fdep.name());
            n.put("latest_version", fdep.latestVersion());
            n.put("referenced_version", fdep.referencedVersion());
            n.put("outdated", fdep.outdated());
            finDepsArr.add(n);
        }
        ArrayNode draftDepsArr = dependentsObj.putArray("drafts");
        for (DraftDependentRow ddep : view.dependents().drafts()) {
            ObjectNode n = NF.objectNode();
            n.put("identifier", ddep.identifier());
            n.put("name", ddep.name());
            n.put("design", ddep.design());
            draftDepsArr.add(n);
        }
        out.set("dependents", dependentsObj);

        if (view.checkResult() != null) {
            DraftCheckResult cr = view.checkResult();
            ObjectNode crNode = NF.objectNode();
            crNode.put("passed", cr.passed());
            crNode.set("errors", errorsArray(cr.errors()));
            crNode.put("other_draft_error_count", cr.otherDraftErrorCount());
            out.set("check_result", crNode);
        }
        return out;
    }

    static ObjectNode formatDesignList(List<DesignSummary> items) {
        ObjectNode out = NF.objectNode();
        ArrayNode designs = out.putArray("designs");
        for (DesignSummary item : items) {
            ObjectNode node = NF.objectNode();
            node.put("name", item.name());
            if (item.description() != null) {
                node.put("description", item.description());
            }
            node.put("status", item.statusLabel());
            node.put("draft_count", item.draftCount());
            designs.add(node);
        }
        return out;
    }

    static ObjectNode formatDesignDetail(DesignDetail detail) {
        ObjectNode design = NF.objectNode();
        design.put("name", detail.name());
        if (detail.description() != null) {
            design.put("description", detail.description());
        }
        design.put("status", detail.statusLabel());
        ArrayNode types = design.putArray("types");
        for (CompositeTypeDef draft : detail.drafts()) {
            types.add(LibraryStateExporter.entryJson(draft));
        }
        if (!detail.cascadeCauses().isEmpty()) {
            ObjectNode causes = NF.objectNode();
            for (Map.Entry<String, List<StaticTypeRef>> e : detail.cascadeCauses().entrySet()) {
                ArrayNode list = causes.putArray(e.getKey());
                for (StaticTypeRef ref : e.getValue()) {
                    list.add(ref.format());
                }
            }
            design.set("cascade_causes", causes);
        }
        ObjectNode out = NF.objectNode();
        out.set("design", design);
        return out;
    }

    static ObjectNode formatCreateDesign(DesignView view) {
        ObjectNode design = NF.objectNode();
        design.put("name", view.name());
        if (view.description() != null) {
            design.put("description", view.description());
        }
        design.put("status", view.status());
        ObjectNode out = NF.objectNode();
        out.set("design", design);
        return out;
    }

    static ObjectNode formatAbandonDesign(AbandonResult result) {
        ObjectNode out = NF.objectNode();
        out.put("design", result.design());
        out.put("status", DesignView.STATUS_ABANDONED);
        ArrayNode deleted = out.putArray("deleted_drafts");
        result.deletedDrafts().forEach(deleted::add);
        return out;
    }

    static ObjectNode formatDraftResult(DraftView view) {
        ObjectNode out = NF.objectNode();
        out.put("design", view.design());
        out.set("entry", LibraryStateExporter.entryJson(view.entry()));
        return out;
    }

    static ObjectNode formatDraftVerify(DraftVerifyView view) {
        ObjectNode out = NF.objectNode();
        out.put("mode", view.mode());
        out.put("design", view.design());
        out.set("entry", LibraryStateExporter.entryJson(view.entry()));
        out.put("canonical_text", view.canonicalText());
        if (view.savedCanonicalText() != null) {
            out.put("saved_canonical_text", view.savedCanonicalText());
        }
        if (view.sentenceDisplay() != null) {
            out.put("sentence_display", view.sentenceDisplay());
        }
        if (view.sentenceDisplayError() != null) {
            out.put("sentence_display_error", view.sentenceDisplayError());
        }
        DraftCheckResult cr = view.checkResult();
        ObjectNode crNode = NF.objectNode();
        crNode.put("passed", cr.passed());
        crNode.set("errors", errorsArray(cr.errors()));
        crNode.put("other_draft_error_count", cr.otherDraftErrorCount());
        out.set("check_result", crNode);
        return out;
    }

    static ObjectNode formatDeleteDraft(String design, String deleted) {
        ObjectNode out = NF.objectNode();
        out.put("design", design);
        out.put("deleted", deleted);
        return out;
    }

    static ObjectNode formatFinalizeResult(FinalizeResult result) {
        ObjectNode out = NF.objectNode();
        out.put("finalized", result.finalized());
        if (result.finalized()) {
            ArrayNode versions = out.putArray("versions");
            for (FinalizedEntrySpec spec : result.versions()) {
                versions.add(LibraryStateExporter.finalizedEntryJson(spec));
            }
            ArrayNode cascade = out.putArray("cascade");
            for (CascadeItem item : result.cascade()) {
                cascade.add(cascadeItemJson(item));
            }
            if (result.cascadeDesign() != null) {
                out.put("cascade_design", result.cascadeDesign());
            }
        } else {
            out.set("errors", errorsArray(result.errors()));
        }
        return out;
    }

    static ObjectNode formatFinalizePreviewWithConcepts(
            String designName,
            FinalizeResult result,
            List<PreviewConceptView> concepts
    ) {
        ObjectNode out = formatFinalizeResult(result);
        out.put("design", designName);
        ArrayNode conceptsArr = out.putArray("concepts");
        for (PreviewConceptView c : concepts) {
            ObjectNode item = NF.objectNode();
            item.put("identifier", c.identifier());
            item.put("name", c.name());
            item.put("target_version", c.targetVersion());
            item.put("canonical_text", c.canonicalText());

            ObjectNode checkObj = NF.objectNode();
            checkObj.put("passed", c.passed());
            checkObj.set("errors", errorsArray(c.errors()));
            checkObj.put("other_draft_error_count", c.otherDraftErrorCount());
            item.set("check_result", checkObj);

            item.set("definition", LibraryStateExporter.entryJson(c.definition()));
            if (c.sentenceDisplay() != null) {
                item.put("sentence_display", c.sentenceDisplay());
            }
            if (c.sentenceDisplayError() != null) {
                item.put("sentence_display_error", c.sentenceDisplayError());
            }

            ArrayNode refsArr = item.putArray("referenced_types");
            for (PreviewReferencedType ref : c.referencedTypes()) {
                ObjectNode r = NF.objectNode();
                r.put("target", ref.target());
                r.put("identifier", ref.identifier());
                if (ref.version() != null) {
                    r.put("version", ref.version());
                }
                if (ref.name() != null) {
                    r.put("name", ref.name());
                }
                r.put("in_design", ref.inDesign());
                refsArr.add(r);
            }

            ArrayNode dynArr = item.putArray("dynamic_fields");
            for (PreviewDynamicField df : c.dynamicFields()) {
                ObjectNode d = NF.objectNode();
                d.put("field_identifier", df.fieldIdentifier());
                d.put("field_raw_index", df.fieldRawIndex());
                d.put("path", df.path());
                ArrayNode segs = d.putArray("path_segments");
                df.pathSegments().forEach(segs::add);
                d.put("kind", df.kind().name());
                d.put("runtime_check", df.runtimeCheck());
                if (df.kindLabel() != null) {
                    d.put("kind_label", df.kindLabel());
                }
                if (df.sourceOwner() != null) {
                    d.put("source_owner", df.sourceOwner());
                }
                if (df.sourceOwnerVersion() != null) {
                    d.put("source_owner_version", df.sourceOwnerVersion());
                }
                if (df.sourceField() != null) {
                    d.put("source_field", df.sourceField());
                }
                dynArr.add(d);
            }
            conceptsArr.add(item);
        }
        return out;
    }

    static ObjectNode formatDeprecate(String rawName) {
        ObjectNode out = NF.objectNode();
        out.put("name", rawName);
        out.put("deprecated", true);
        return out;
    }

    static ObjectNode formatExportWithReferences(ExportResult result) {
        ObjectNode out = NF.objectNode();
        out.set("package", LibraryStateExporter.packageJson(result.designPackage()));
        out.set("references", LibraryStateExporter.referencedTypesJson(result.references()));
        return out;
    }

    static ObjectNode formatImportPreviewResult(ImportPreviewResult result) {
        ObjectNode out = NF.objectNode();
        switch (result) {
            case ImportPreviewResult.Valid valid -> {
                out.put("valid", true);
                out.put("design", valid.design());
                out.put("design_action", valid.designAction());
                if (valid.description() != null) {
                    out.put("description", valid.description());
                }
                out.put("description_action", valid.descriptionAction());
                ArrayNode types = out.putArray("types");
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
                out.put("valid", false);
                out.set("errors", errorsArray(invalid.errors()));
            }
        }
        return out;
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
}
