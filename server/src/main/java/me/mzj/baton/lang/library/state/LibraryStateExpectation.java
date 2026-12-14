package me.mzj.baton.lang.library.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.library.CascadeItem;
import me.mzj.baton.lang.library.DesignView;
import me.mzj.baton.lang.library.ImportPreviewResult;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 类型库操作的后状态核对（docs/tests/README.md 三、6）：由操作前状态和返回结果机械构造完整的期望后状态，
 * 再与实际后状态整体比较。预演、报错或定稿未通过时，期望后状态就是操作前状态（全有或全无）。
 * <p>
 * 比较时，两边的 {@code finalized} 都先按（类型全名，版本号）排序；{@code designs} 与设计内草稿按原顺序比较。
 * 完整覆盖全部九种类型库操作（设计与草稿五种操作、定稿及级联升级、预演、标为不再推荐、删除版本）。
 */
public final class LibraryStateExpectation {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int MAX_DIFFS = 5;

    private static final List<String> FINALIZED_ENTRY_KEY_ORDER = List.of(
            "identifier",
            "version",
            "upgrade_reason",
            "causes",
            "deprecated",
            "name",
            "description",
            "params",
            "sentence",
            "fields",
            "type_checks"
    );

    private static final List<String> PURE_ENTRY_BODY_KEYS = List.of(
            "name",
            "description",
            "params",
            "sentence",
            "fields",
            "type_checks"
    );

    /** 核对不一致的结果。 */
    public record Mismatch(String summary, JsonNode expectedState, JsonNode actualState) {
    }

    private LibraryStateExpectation() {
    }

    public static Optional<Mismatch> verify(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        if ("library.preview".equals(capability)
                || "library.export".equals(capability)
                || "library.import_preview".equals(capability)) {
            return compare("只读或预演后类型库状态发生了变化", before, after);
        }
        if (response == null || response.has("error")) {
            return compare("报错后类型库状态发生了变化（违反全有或全无）", before, after);
        }
        JsonNode ok = response.get("ok");
        if ("library.finalize".equals(capability) && !ok.path("finalized").asBoolean()) {
            return compare("定稿未通过时类型库状态发生了变化（违反全有或全无）", before, after);
        }

        ObjectNode expected = before.deepCopy();
        ArrayNode finalized = (ArrayNode) expected.get("finalized");
        ArrayNode designs = (ArrayNode) expected.get("designs");
        switch (capability) {
            case "library.create_design" -> designs.add(designNode(
                    ok.get("design").get("name").textValue(),
                    text(ok.get("design"), "description"),
                    ok.get("design").get("status").textValue(),
                    null,
                    null));
            case "library.abandon_design" -> {
                int idx = indexOfDesign(designs, ok.get("design").textValue());
                if (idx < 0) {
                    return Optional.of(missing("放弃的设计在原状态中不存在", expected, after));
                }
                JsonNode d = designs.get(idx);
                designs.set(idx, designNode(d.get("name").textValue(), text(d, "description"),
                        DesignView.STATUS_ABANDONED, null, null));
            }
            case "library.create_draft" -> {
                int idx = indexOfDesign(designs, ok.get("design").textValue());
                if (idx < 0) {
                    return Optional.of(missing("新建草稿的目标设计不存在", expected, after));
                }
                JsonNode d = designs.get(idx);
                ArrayNode types = copyArray(d.get("types"));
                types.add(ok.get("entry").deepCopy());
                designs.set(idx, rebuild(d, types, d.get("cascade_causes")));
            }
            case "library.save_draft" -> {
                int idx = indexOfDesign(designs, ok.get("design").textValue());
                if (idx < 0) {
                    return Optional.of(missing("保存草稿的目标设计不存在", expected, after));
                }
                JsonNode d = designs.get(idx);
                String identifier = ok.get("entry").get("identifier").textValue();
                ArrayNode types = NF.arrayNode();
                if (d.has("types")) {
                    for (JsonNode t : d.get("types")) {
                        types.add(identifier.equals(t.get("identifier").textValue())
                                ? ok.get("entry").deepCopy() : t.deepCopy());
                    }
                }
                designs.set(idx, rebuild(d, types, d.get("cascade_causes")));
            }
            case "library.delete_draft" -> {
                int idx = indexOfDesign(designs, ok.get("design").textValue());
                if (idx < 0) {
                    return Optional.of(missing("删除草稿的目标设计不存在", expected, after));
                }
                JsonNode d = designs.get(idx);
                String deleted = ok.get("deleted").textValue();
                ArrayNode types = NF.arrayNode();
                if (d.has("types")) {
                    for (JsonNode t : d.get("types")) {
                        if (!deleted.equals(t.get("identifier").textValue())) {
                            types.add(t.deepCopy());
                        }
                    }
                }
                ObjectNode causes = NF.objectNode();
                if (d.has("cascade_causes")) {
                    for (Map.Entry<String, JsonNode> e : d.get("cascade_causes").properties()) {
                        if (!e.getKey().equals(deleted)) {
                            causes.set(e.getKey(), e.getValue().deepCopy());
                        }
                    }
                }
                designs.set(idx, rebuild(d, types, causes));
            }
            case "library.finalize" -> {
                String designName = input != null && input.has("design") ? input.get("design").textValue() : null;
                int idx = designName == null ? -1 : indexOfDesign(designs, designName);
                if (idx < 0) {
                    return Optional.of(missing("定稿的目标设计在原状态中不存在", expected, after));
                }
                JsonNode d = designs.get(idx);
                designs.set(idx, designNode(d.get("name").textValue(), text(d, "description"),
                        DesignView.STATUS_FINALIZED, null, null));
                JsonNode versions = ok.get("versions");
                if (versions != null) {
                    for (JsonNode v : versions) {
                        finalized.add(v.deepCopy());
                    }
                }
                ArrayNode failedTypes = NF.arrayNode();
                ObjectNode failedCauses = NF.objectNode();
                JsonNode cascade = ok.get("cascade");
                if (cascade != null) {
                    for (JsonNode c : cascade) {
                        String resultKind = c.path("result").asText();
                        if (CascadeItem.RESULT_UPGRADED.equals(resultKind)) {
                            finalized.add(upgradedCascadeFinalizedNode(c));
                        } else if (CascadeItem.RESULT_CHECK_FAILED.equals(resultKind)) {
                            failedTypes.add(c.get("entry").deepCopy());
                            failedCauses.set(c.get("identifier").textValue(), c.get("causes").deepCopy());
                        }
                    }
                }
                if (!failedTypes.isEmpty()) {
                    if (!ok.has("cascade_design") || !ok.get("cascade_design").isTextual()) {
                        return Optional.of(missing("存在检查不通过的上层但返回结果缺少 cascade_design", expected, after));
                    }
                    designs.add(designNode(ok.get("cascade_design").textValue(), null,
                            DesignView.STATUS_OPEN, failedTypes, failedCauses));
                } else if (ok.has("cascade_design")) {
                    return Optional.of(missing("没有检查不通过的上层但返回结果多出了 cascade_design", expected, after));
                }
            }
            case "library.deprecate" -> {
                StaticTypeRef target = (StaticTypeRef) TypeRef.parse(ok.get("name").textValue());
                int idx = indexOfFinalized(finalized, target.name(), target.version());
                if (idx < 0) {
                    return Optional.of(missing("标为不再推荐的版本在原状态中不存在", expected, after));
                }
                finalized.set(idx, withDeprecatedTrue(finalized.get(idx)));
            }
            case "library.delete_version" ->
                    throw new IllegalStateException("library.delete_version 按 V9 必须返回 error");
            case "library.import" -> {
                if (!ok.path("valid").asBoolean()) {
                    return Optional.of(missing("确认导入成功结果中 valid 必须为 true", expected, after));
                }
                TypePackage pkg = parseInputDesignPackage(input);
                Map<String, JsonNode> pkgById = new LinkedHashMap<>(pkg.types().size());
                for (CompositeTypeDef t : pkg.types()) {
                    pkgById.put(t.identifier().format(), LibraryStateExporter.entryJson(t));
                }
                List<String> nonDeleted = new ArrayList<>();
                Set<String> retainedIds = new HashSet<>();
                for (JsonNode item : ok.path("types")) {
                    String ident = item.get("identifier").textValue();
                    String action = item.get("action").textValue();
                    if (!ImportPreviewResult.TYPE_ACTION_DELETED.equals(action)) {
                        nonDeleted.add(ident);
                    }
                    if (ImportPreviewResult.TYPE_ACTION_UNCHANGED.equals(action)
                            || ImportPreviewResult.TYPE_ACTION_MODIFIED.equals(action)) {
                        retainedIds.add(ident);
                    }
                }
                if (nonDeleted.size() != pkgById.size() || !new HashSet<>(nonDeleted).equals(pkgById.keySet())) {
                    return Optional.of(missing("确认导入结果的保留与新增类型集合与输入设计包不一致", expected, after));
                }
                String newDesc = text(ok, "description");
                if (!Objects.equals(newDesc, pkg.design().description())) {
                    return Optional.of(missing("确认导入结果的 description 与输入设计包不一致", expected, after));
                }
                ArrayNode newTypes = NF.arrayNode();
                for (String ident : nonDeleted) {
                    newTypes.add(pkgById.get(ident));
                }
                String designName = ok.get("design").textValue();
                String designAction = ok.get("design_action").textValue();
                if (ImportPreviewResult.DESIGN_ACTION_CREATE.equals(designAction)) {
                    if (indexOfDesign(designs, designName) >= 0) {
                        return Optional.of(missing("design_action 为新建但原状态中已有同名设计", expected, after));
                    }
                    designs.add(designNode(designName, newDesc, DesignView.STATUS_OPEN, newTypes, null));
                } else if (ImportPreviewResult.DESIGN_ACTION_REPLACE.equals(designAction)) {
                    int idx = indexOfDesign(designs, designName);
                    if (idx < 0) {
                        return Optional.of(missing("design_action 为替换但原状态中没有同名设计", expected, after));
                    }
                    JsonNode oldDesign = designs.get(idx);
                    ObjectNode causes = NF.objectNode();
                    if (oldDesign.has("cascade_causes")) {
                        for (Map.Entry<String, JsonNode> e : oldDesign.get("cascade_causes").properties()) {
                            if (retainedIds.contains(e.getKey())) {
                                causes.set(e.getKey(), e.getValue().deepCopy());
                            }
                        }
                    }
                    designs.set(idx, designNode(designName, newDesc, DesignView.STATUS_OPEN, newTypes, causes));
                } else {
                    return Optional.of(missing("未知的 design_action: " + designAction, expected, after));
                }
            }
            default -> throw new UnsupportedOperationException("后状态核对尚未支持: " + capability);
        }
        return compare("执行后从类型库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static TypePackage parseInputDesignPackage(JsonNode input) {
        if (input != null && input.has("text") && input.get("text").isTextual()) {
            return TypePackageReader.read(input.get("text").textValue());
        }
        if (input != null && input.has("package") && input.get("package").isObject()) {
            return TypePackageReader.read(CanonicalJsonPrinter.printJsonNode(input.get("package")));
        }
        throw new IllegalStateException("library.import 输入缺少合法的 package 或 text");
    }

    private static ObjectNode upgradedCascadeFinalizedNode(JsonNode cascadeItem) {
        ObjectNode out = NF.objectNode();
        out.put("identifier", cascadeItem.get("identifier").textValue());
        out.put("version", cascadeItem.get("version").intValue());
        out.put("upgrade_reason", cascadeItem.get("upgrade_reason").textValue());
        out.set("causes", cascadeItem.get("causes").deepCopy());
        if (cascadeItem.path("deprecated").asBoolean()) {
            out.put("deprecated", true);
        }
        JsonNode entry = cascadeItem.get("entry");
        for (String key : PURE_ENTRY_BODY_KEYS) {
            if (entry.has(key)) {
                out.set(key, entry.get(key).deepCopy());
            }
        }
        return out;
    }

    private static Optional<Mismatch> compare(String summary, JsonNode expected, JsonNode actual) {
        JsonNode normExpected = sortFinalized(expected);
        JsonNode normActual = sortFinalized(actual);
        if (normExpected.equals(normActual)) {
            return Optional.empty();
        }
        List<String> diffs = new ArrayList<>();
        diff("", normExpected, normActual, diffs);
        String detail = diffs.isEmpty() ? "" : "（差异位置：" + String.join("；", diffs) + "）";
        return Optional.of(new Mismatch(summary + detail, normExpected, normActual));
    }

    private static JsonNode sortFinalized(JsonNode state) {
        if (state == null || !state.isObject() || !state.has("finalized") || !state.get("finalized").isArray()) {
            return state;
        }
        ObjectNode copy = ((ObjectNode) state).deepCopy();
        List<JsonNode> items = new ArrayList<>(copy.get("finalized").size());
        copy.get("finalized").forEach(items::add);
        items.sort(Comparator.comparing((JsonNode n) -> n.path("identifier").asText())
                .thenComparingInt(n -> n.path("version").asInt()));
        ArrayNode sorted = copy.putArray("finalized");
        items.forEach(sorted::add);
        return copy;
    }

    private static Mismatch missing(String summary, JsonNode expected, JsonNode actual) {
        return new Mismatch(summary, expected, actual);
    }

    private static void diff(String path, JsonNode expected, JsonNode actual, List<String> out) {
        if (out.size() >= MAX_DIFFS || expected.equals(actual)) {
            return;
        }
        if (expected.isObject() && actual.isObject()) {
            TreeSet<String> keys = new TreeSet<>();
            expected.fieldNames().forEachRemaining(keys::add);
            actual.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) {
                String child = path.isEmpty() ? key : path + "." + key;
                if (!expected.has(key)) {
                    add(out, child + "（实际多出）");
                } else if (!actual.has(key)) {
                    add(out, child + "（实际缺少）");
                } else {
                    diff(child, expected.get(key), actual.get(key), out);
                }
            }
        } else if (expected.isArray() && actual.isArray()) {
            int n = Math.max(expected.size(), actual.size());
            for (int i = 0; i < n; i++) {
                String child = path + "[" + i + "]";
                if (i >= expected.size()) {
                    add(out, child + "（实际多出）");
                } else if (i >= actual.size()) {
                    add(out, child + "（实际缺少）");
                } else {
                    diff(child, expected.get(i), actual.get(i), out);
                }
            }
        } else {
            add(out, path.isEmpty() ? "整体" : path);
        }
    }

    private static void add(List<String> out, String path) {
        if (out.size() < MAX_DIFFS) {
            out.add(path);
        }
    }

    private static int indexOfDesign(ArrayNode designs, String name) {
        for (int i = 0; i < designs.size(); i++) {
            if (name.equals(designs.get(i).get("name").textValue())) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfFinalized(ArrayNode finalized, String identifier, int version) {
        for (int i = 0; i < finalized.size(); i++) {
            JsonNode e = finalized.get(i);
            if (identifier.equals(e.path("identifier").asText()) && e.path("version").asInt() == version) {
                return i;
            }
        }
        return -1;
    }

    private static ObjectNode withDeprecatedTrue(JsonNode entry) {
        ObjectNode out = NF.objectNode();
        for (String key : FINALIZED_ENTRY_KEY_ORDER) {
            if ("deprecated".equals(key)) {
                out.put("deprecated", true);
            } else if (entry.has(key)) {
                out.set(key, entry.get(key).deepCopy());
            }
        }
        return out;
    }

    private static String text(JsonNode node, String key) {
        return node.has(key) ? node.get(key).textValue() : null;
    }

    private static ArrayNode copyArray(JsonNode node) {
        ArrayNode out = NF.arrayNode();
        if (node != null) {
            for (JsonNode e : node) {
                out.add(e.deepCopy());
            }
        }
        return out;
    }

    /** 保持设计的名称、说明、状态，换上新的草稿列表与级联原因。 */
    private static ObjectNode rebuild(JsonNode design, ArrayNode types, JsonNode causes) {
        return designNode(design.get("name").textValue(), text(design, "description"),
                design.get("status").textValue(), types, causes);
    }

    /** 按状态快照的规范：只有进行中的设计才有 types；types、cascade_causes 为空时不写。 */
    private static ObjectNode designNode(String name, String description, String status, JsonNode types,
                                         JsonNode causes) {
        ObjectNode node = NF.objectNode();
        node.put("name", name);
        if (description != null) {
            node.put("description", description);
        }
        node.put("status", status);
        boolean open = DesignView.STATUS_OPEN.equals(status);
        if (open && types != null && !types.isEmpty()) {
            node.set("types", types);
        }
        if (open && causes != null && !causes.isEmpty()) {
            node.set("cascade_causes", causes);
        }
        return node;
    }
}
