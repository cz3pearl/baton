package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.AbandonResult;
import me.mzj.baton.lang.library.CascadeItem;
import me.mzj.baton.lang.library.DesignView;
import me.mzj.baton.lang.library.DraftView;
import me.mzj.baton.lang.library.ExportResult;
import me.mzj.baton.lang.library.FinalizeResult;
import me.mzj.baton.lang.library.ImportPreviewResult;
import me.mzj.baton.lang.library.ImportPreviewResult.ImportedTypeChange;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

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

    static ObjectNode formatVersionHistory(String identifier, List<FinalizedEntrySpec> specs) {
        ObjectNode out = NF.objectNode();
        out.put("identifier", identifier);
        ArrayNode versions = out.putArray("versions");
        for (FinalizedEntrySpec spec : specs) {
            versions.add(LibraryStateExporter.finalizedEntryJson(spec));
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
