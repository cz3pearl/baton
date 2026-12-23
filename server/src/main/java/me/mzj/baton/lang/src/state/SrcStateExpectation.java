package me.mzj.baton.lang.src.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.src.MaterialSourceKind;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 步骤 4.1 素材文档操作的后状态及响应固定键序核对器（{@code docs/tests/README.md} 三、8（三）（四））：
 * <ul>
 *   <li>核对 {@code before} 与 {@code after} 顶层固定键序 {@code ["library", "allocated_ids", "executions", "material_docs"]}，
 *       且 {@code library} 与 {@code executions} 前后逐字节守恒；</li>
 *   <li>只读能力（{@code src.read_doc}、{@code src.list_docs}）、恒拒绝能力（{@code src.update_doc}、{@code src.delete_doc}）
 *       以及一切返回 {@code {"error": ...}} 的调用核对响应键序及 {@code after == before}；</li>
 *   <li>{@code src.register_doc} 成功时核对 {@code ok.doc} 固定键序，并由 {@code before} 与 {@code ok} 机械构造唯一期望后状态
 *       （带 {@code replaces_doc} 时按导出固定键序重建旧文档对象确保 {@code "replaced_by"} 排在 {@code "content"} 之前），
 *       同时执行严格值比较与规范 JSON 键序逐字节比较。</li>
 * </ul>
 */
public final class SrcStateExpectation {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int MAX_DIFFS = 5;

    private static final List<String> TOP_STATE_KEYS = List.of(
            "library", "allocated_ids", "executions", "material_docs"
    );
    private static final List<String> REGISTER_OK_TOP_KEYS = List.of("doc");
    private static final List<String> REGISTER_OK_DOC_ORDER = List.of(
            "doc", "doc_no", "execution_id", "source", "char_count", "replaces_doc", "content"
    );
    private static final Set<String> REGISTER_OK_DOC_REQUIRED = Set.of(
            "doc", "doc_no", "execution_id", "source", "char_count", "content"
    );
    private static final List<String> READ_WHOLE_OK_ORDER = List.of(
            "doc", "position", "source", "char_count", "replaces_doc", "replaced_by", "text"
    );
    private static final Set<String> READ_WHOLE_OK_REQUIRED = Set.of(
            "doc", "position", "source", "char_count", "text"
    );
    private static final List<String> READ_SLICE_OK_ORDER = List.of(
            "doc", "position", "source", "char_count", "start", "end", "slice_length",
            "replaces_doc", "replaced_by", "text"
    );
    private static final Set<String> READ_SLICE_OK_REQUIRED = Set.of(
            "doc", "position", "source", "char_count", "start", "end", "slice_length", "text"
    );
    private static final List<String> LIST_OK_TOP_KEYS = List.of("execution_id", "docs");
    private static final List<String> LIST_DOC_ITEM_ORDER = List.of(
            "doc", "doc_no", "source", "char_count", "replaces_doc", "replaced_by"
    );
    private static final Set<String> LIST_DOC_ITEM_REQUIRED = Set.of(
            "doc", "doc_no", "source", "char_count"
    );

    public record Mismatch(String summary, JsonNode expectedState, JsonNode actualState) {
    }

    private SrcStateExpectation() {
    }

    public static Optional<Mismatch> verify(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        if (before == null || after == null || !before.isObject() || !after.isObject()) {
            return Optional.of(new Mismatch("操作前后状态快照缺失或非对象", before, after));
        }
        if (!TOP_STATE_KEYS.equals(actualFieldNames(before)) || !TOP_STATE_KEYS.equals(actualFieldNames(after))) {
            return Optional.of(new Mismatch(
                    "状态快照顶层规范键序须为 " + TOP_STATE_KEYS,
                    before,
                    after
            ));
        }
        if (!before.get("allocated_ids").isArray()
                || !before.get("executions").isArray()
                || !before.get("material_docs").isArray()
                || !after.get("allocated_ids").isArray()
                || !after.get("executions").isArray()
                || !after.get("material_docs").isArray()) {
            return Optional.of(new Mismatch("状态快照中的 allocated_ids、executions、material_docs 必须是数组", before, after));
        }

        if (!equalsValueAndKeyOrder(before.get("library"), after.get("library"))) {
            return compare("素材能力修改了类型库状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("executions"), after.get("executions"))) {
            return compare("素材能力修改了执行主表状态", before, after);
        }

        if (response == null || !response.isObject()) {
            return Optional.of(new Mismatch("能力响应缺失或非对象", before, after));
        }
        if (("src.update_doc".equals(capability) || "src.delete_doc".equals(capability))
                && !response.has("error")) {
            return Optional.of(new Mismatch(
                    capability + " 恒拒绝修改或删除，不得返回成功响应",
                    before,
                    after
            ));
        }
        if (response.has("error")) {
            if (!List.of("error").equals(actualFieldNames(response)) || !response.get("error").isTextual()) {
                return Optional.of(new Mismatch("错误响应顶层结构或键不合规范", before, after));
            }
            return compare("只读、恒拒绝或报错后运行状态发生了变化", before, after);
        }

        if (!List.of("ok").equals(actualFieldNames(response))) {
            return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"]", before, after));
        }
        JsonNode ok = response.get("ok");
        if (ok == null || !ok.isObject()) {
            return Optional.of(new Mismatch("成功响应缺少 ok 对象", before, after));
        }

        return switch (capability) {
            case "src.read_doc" -> verifyReadDoc(input, ok, before, after);
            case "src.list_docs" -> verifyListDocs(ok, before, after);
            case "src.register_doc" -> verifyRegisterDoc(ok, before, after);
            default -> Optional.of(new Mismatch("后状态核对尚未支持: " + capability, before, after));
        };
    }

    private static Optional<Mismatch> verifyReadDoc(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after
    ) {
        if (input == null || !input.isObject() || !input.path("position").isTextual()) {
            return Optional.of(new Mismatch("src.read_doc 成功时输入缺少合法 position 字符串", before, after));
        }
        MaterialPosition mp;
        try {
            mp = MaterialPosition.parse(input.get("position").textValue());
        } catch (LexException ex) {
            return Optional.of(new Mismatch("src.read_doc 成功时输入 position 词法不合法", before, after));
        }

        Optional<String> keyOrderErr = mp.hasRange()
                ? verifyOrderedKeys(ok, READ_SLICE_OK_ORDER, READ_SLICE_OK_REQUIRED, "src.read_doc 切片 ok")
                : verifyOrderedKeys(ok, READ_WHOLE_OK_ORDER, READ_WHOLE_OK_REQUIRED, "src.read_doc 整份 ok");
        if (keyOrderErr.isPresent()) {
            return Optional.of(new Mismatch(keyOrderErr.get(), before, after));
        }

        String doc = textOrNull(ok, "doc");
        String pos = textOrNull(ok, "position");
        String src = textOrNull(ok, "source");
        Integer charCount = positiveIntOrNull(ok, "char_count");
        String text = textOrNull(ok, "text");
        if (!("src/d" + mp.doc()).equals(doc)
                || !mp.format().equals(pos)
                || MaterialSourceKind.tryFromLabel(src).isEmpty()
                || charCount == null
                || text == null) {
            return Optional.of(new Mismatch("src.read_doc 返回元数据字段取值不合法", before, after));
        }
        if ((ok.has("replaces_doc") && textOrNull(ok, "replaces_doc") == null)
                || (ok.has("replaced_by") && textOrNull(ok, "replaced_by") == null)) {
            return Optional.of(new Mismatch("src.read_doc 返回的替换链字段必须是字符串", before, after));
        }

        int textCodePoints = text.codePointCount(0, text.length());
        if (mp.hasRange()) {
            Integer start = positiveIntOrNull(ok, "start");
            Integer end = positiveIntOrNull(ok, "end");
            Integer sliceLen = positiveIntOrNull(ok, "slice_length");
            if (start == null
                    || end == null
                    || sliceLen == null
                    || start != mp.start().intValue()
                    || end != mp.end().intValue()
                    || end > charCount
                    || sliceLen != end - start + 1
                    || textCodePoints != sliceLen) {
                return Optional.of(new Mismatch("src.read_doc 切片起止、长度或文本码点数不合规范", before, after));
            }
        } else if (textCodePoints != charCount) {
            return Optional.of(new Mismatch("src.read_doc 整份读取文本码点数与 char_count 不一致", before, after));
        }

        return compare("只读、恒拒绝或报错后运行状态发生了变化", before, after);
    }

    private static Optional<Mismatch> verifyListDocs(JsonNode ok, JsonNode before, JsonNode after) {
        if (!LIST_OK_TOP_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "src.list_docs 返回顶层 ok 固定键序须为 " + LIST_OK_TOP_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        if (textOrNull(ok, "execution_id") == null || !ok.get("docs").isArray()) {
            return Optional.of(new Mismatch("src.list_docs 返回 execution_id 或 docs 类型不合法", before, after));
        }
        JsonNode docs = ok.get("docs");
        for (int i = 0; i < docs.size(); i++) {
            JsonNode item = docs.get(i);
            if (item == null || !item.isObject()) {
                return Optional.of(new Mismatch("src.list_docs 返回 docs[" + i + "] 必须是对象", before, after));
            }
            Optional<String> itemKeyErr = verifyOrderedKeys(
                    item,
                    LIST_DOC_ITEM_ORDER,
                    LIST_DOC_ITEM_REQUIRED,
                    "src.list_docs docs[" + i + "]"
            );
            if (itemKeyErr.isPresent()) {
                return Optional.of(new Mismatch(itemKeyErr.get(), before, after));
            }
            int expectedNo = i + 1;
            Integer docNo = positiveIntOrNull(item, "doc_no");
            String doc = textOrNull(item, "doc");
            String src = textOrNull(item, "source");
            Integer charCount = positiveIntOrNull(item, "char_count");
            if (docNo == null
                    || docNo != expectedNo
                    || !("src/d" + expectedNo).equals(doc)
                    || MaterialSourceKind.tryFromLabel(src).isEmpty()
                    || charCount == null) {
                return Optional.of(new Mismatch("src.list_docs docs[" + i + "] 序号或字段取值不合规范", before, after));
            }
            if ((item.has("replaces_doc") && textOrNull(item, "replaces_doc") == null)
                    || (item.has("replaced_by") && textOrNull(item, "replaced_by") == null)) {
                return Optional.of(new Mismatch("src.list_docs docs[" + i + "] 替换链字段必须是字符串", before, after));
            }
        }
        return compare("只读、恒拒绝或报错后运行状态发生了变化", before, after);
    }

    private static Optional<Mismatch> verifyRegisterDoc(JsonNode ok, JsonNode before, JsonNode after) {
        if (!REGISTER_OK_TOP_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "src.register_doc 返回顶层 ok 固定键序须为 " + REGISTER_OK_TOP_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        JsonNode okDoc = ok.get("doc");
        if (okDoc == null || !okDoc.isObject()) {
            return Optional.of(new Mismatch("src.register_doc 返回 ok.doc 必须是对象", before, after));
        }
        Optional<String> docOrderErr = verifyOrderedKeys(
                okDoc,
                REGISTER_OK_DOC_ORDER,
                REGISTER_OK_DOC_REQUIRED,
                "src.register_doc ok.doc"
        );
        if (docOrderErr.isPresent()) {
            return Optional.of(new Mismatch(docOrderErr.get(), before, after));
        }

        String docStr = textOrNull(okDoc, "doc");
        Integer docNo = positiveIntOrNull(okDoc, "doc_no");
        String eid = textOrNull(okDoc, "execution_id");
        String src = textOrNull(okDoc, "source");
        Integer charCount = positiveIntOrNull(okDoc, "char_count");
        String content = textOrNull(okDoc, "content");
        Optional<MaterialSourceKind> srcKind = MaterialSourceKind.tryFromLabel(src);
        if (docStr == null
                || docNo == null
                || !("src/d" + docNo).equals(docStr)
                || eid == null
                || srcKind.isEmpty()
                || charCount == null
                || content == null
                || content.codePointCount(0, content.length()) != charCount) {
            return Optional.of(new Mismatch("src.register_doc 返回 ok.doc 字段取值或码点计数不合规范", before, after));
        }

        String repTarget = null;
        if (okDoc.has("replaces_doc")) {
            repTarget = textOrNull(okDoc, "replaces_doc");
            if (repTarget == null || srcKind.get() != MaterialSourceKind.RAW_DATA) {
                return Optional.of(new Mismatch("src.register_doc 返回 ok.doc.replaces_doc 不合规范", before, after));
            }
        }

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedExecs = (ArrayNode) expected.get("executions");
        ArrayNode expectedDocs = (ArrayNode) expected.get("material_docs");

        Map<String, Integer> execOrder = new LinkedHashMap<>();
        for (int i = 0; i < expectedExecs.size(); i++) {
            String curEid = textOrNull(expectedExecs.get(i), "execution_id");
            if (curEid != null) {
                execOrder.put(curEid, i);
            }
        }
        Integer targetExecRank = execOrder.get(eid);
        if (targetExecRank == null) {
            return Optional.of(new Mismatch(
                    "src.register_doc 返回的 execution_id 不在原状态 executions 中: " + eid,
                    expected,
                    after
            ));
        }

        int existingCountForExec = 0;
        for (JsonNode existing : expectedDocs) {
            if (eid.equals(textOrNull(existing, "execution_id"))) {
                existingCountForExec++;
            }
        }
        if (docNo != existingCountForExec + 1) {
            return Optional.of(new Mismatch(
                    "src.register_doc 分配的 doc_no 不连续：期望 " + (existingCountForExec + 1) + "，实际 " + docNo,
                    expected,
                    after
            ));
        }

        if (repTarget != null) {
            boolean updatedOld = false;
            for (int idx = 0; idx < expectedDocs.size(); idx++) {
                JsonNode oldDoc = expectedDocs.get(idx);
                if (eid.equals(textOrNull(oldDoc, "execution_id")) && repTarget.equals(textOrNull(oldDoc, "doc"))) {
                    if (oldDoc.has("replaced_by")
                            || !MaterialSourceKind.RAW_DATA.label().equals(textOrNull(oldDoc, "source"))) {
                        return Optional.of(new Mismatch(
                                "src.register_doc 替换了非原始数据或已被替换过的旧文档: " + repTarget,
                                expected,
                                after
                        ));
                    }
                    ObjectNode rebuilt = NF.objectNode();
                    rebuilt.put("execution_id", eid);
                    rebuilt.put("doc", repTarget);
                    rebuilt.put("doc_no", oldDoc.get("doc_no").intValue());
                    rebuilt.put("source", oldDoc.get("source").textValue());
                    rebuilt.put("char_count", oldDoc.get("char_count").intValue());
                    if (oldDoc.has("replaces_doc")) {
                        rebuilt.put("replaces_doc", oldDoc.get("replaces_doc").textValue());
                    }
                    rebuilt.put("replaced_by", docStr);
                    rebuilt.put("content", oldDoc.get("content").textValue());
                    expectedDocs.set(idx, rebuilt);
                    updatedOld = true;
                    break;
                }
            }
            if (!updatedOld) {
                return Optional.of(new Mismatch(
                        "src.register_doc 的 replaces_doc 在原状态中未找到对应文档: " + repTarget,
                        expected,
                        after
                ));
            }
        }

        ObjectNode newExported = NF.objectNode();
        newExported.put("execution_id", eid);
        newExported.put("doc", docStr);
        newExported.put("doc_no", docNo);
        newExported.put("source", src);
        newExported.put("char_count", charCount);
        if (repTarget != null) {
            newExported.put("replaces_doc", repTarget);
        }
        newExported.put("content", content);

        int insertAt = expectedDocs.size();
        for (int idx = 0; idx < expectedDocs.size(); idx++) {
            JsonNode curDoc = expectedDocs.get(idx);
            String curEid = textOrNull(curDoc, "execution_id");
            Integer curExecRank = curEid == null ? null : execOrder.get(curEid);
            if (curExecRank == null) {
                return Optional.of(new Mismatch("原状态 material_docs 含未知 execution_id: " + curEid, expected, after));
            }
            int curDocNo = curDoc.path("doc_no").asInt();
            if (curExecRank > targetExecRank || (curExecRank == targetExecRank && curDocNo > docNo)) {
                insertAt = idx;
                break;
            }
        }
        expectedDocs.insert(insertAt, newExported);

        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<String> verifyOrderedKeys(
            JsonNode obj,
            List<String> canonicalOrder,
            Set<String> requiredKeys,
            String label
    ) {
        List<String> actualKeys = actualFieldNames(obj);
        for (String req : requiredKeys) {
            if (!obj.has(req)) {
                return Optional.of(label + " 缺少必填键: " + req);
            }
        }
        for (String k : actualKeys) {
            if (!canonicalOrder.contains(k)) {
                return Optional.of(label + " 含未知键: " + k);
            }
        }
        List<String> expectedOrder = new ArrayList<>(canonicalOrder.size());
        for (String k : canonicalOrder) {
            if (obj.has(k)) {
                expectedOrder.add(k);
            }
        }
        if (!actualKeys.equals(expectedOrder)) {
            return Optional.of(label + " 键顺序不合规范，实际 " + actualKeys + "，期望 " + expectedOrder);
        }
        return Optional.empty();
    }

    private static List<String> actualFieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String textOrNull(JsonNode obj, String key) {
        if (obj == null) {
            return null;
        }
        JsonNode child = obj.get(key);
        return child != null && child.isTextual() ? child.textValue() : null;
    }

    private static Integer positiveIntOrNull(JsonNode obj, String key) {
        if (obj == null) {
            return null;
        }
        JsonNode child = obj.get(key);
        if (child == null
                || !child.isNumber()
                || !child.isIntegralNumber()
                || child.isFloatingPointNumber()
                || !child.canConvertToInt()) {
            return null;
        }
        int val = child.intValue();
        return val >= 1 ? val : null;
    }

    private static boolean equalsValueAndKeyOrder(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return a == b;
        }
        return JsonResultComparator.equalsStrict(a, b)
                && CanonicalJsonPrinter.printJsonNode(a).equals(CanonicalJsonPrinter.printJsonNode(b));
    }

    private static Optional<Mismatch> compare(String summary, JsonNode expected, JsonNode actual) {
        if (!JsonResultComparator.equalsStrict(expected, actual)) {
            List<String> diffs = new ArrayList<>();
            diff("", expected, actual, diffs);
            String detail = diffs.isEmpty() ? "" : "（差异位置：" + String.join("；", diffs) + "）";
            return Optional.of(new Mismatch(summary + detail, expected, actual));
        }
        String expectedText = CanonicalJsonPrinter.printJsonNode(expected);
        String actualText = CanonicalJsonPrinter.printJsonNode(actual);
        if (!expectedText.equals(actualText)) {
            return Optional.of(new Mismatch(summary + "（JSON 对象规范键序不一致）", expected, actual));
        }
        return Optional.empty();
    }

    private static void diff(String path, JsonNode expected, JsonNode actual, List<String> out) {
        if (out.size() >= MAX_DIFFS || JsonResultComparator.equalsStrict(expected, actual)) {
            return;
        }
        if (expected != null && actual != null && expected.isObject() && actual.isObject()) {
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
        } else if (expected != null && actual != null && expected.isArray() && actual.isArray()) {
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
}
