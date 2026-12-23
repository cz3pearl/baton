package me.mzj.baton.lang.inst.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceMaterialSource;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.Quantity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 步骤 4.2 实例与字段提取结果操作的后状态及响应精确键序核对器（{@code docs/tests/README.md} 三、8（三）（四）（六））：
 * <ul>
 *   <li>核对 {@code before} 与 {@code after} 顶层固定键序
 *       {@code ["library", "allocated_ids", "executions", "material_docs", "instances"]}，且
 *       {@code library}、{@code executions}、{@code material_docs} 三项在全部 {@code inst.*} 调用前后逐字节守恒；</li>
 *   <li>只读能力 {@code inst.get} 及一切返回 {@code {"error": ...}} 的调用核对响应键序及 {@code after == before}；</li>
 *   <li>6 个写能力返回 {@code {"ok": ...}} 时递归校验响应各层对象（{@code InstanceSnapshot}、{@code materials}、{@code fields}、
 *       {@code ExtractionResult}、{@code source}、{@code void_subtree}）的精确固定键序，并与 {@code reference_inst.verify_post_state}
 *       完全同构地由 {@code before} + {@code input} + {@code ok} 机械构造唯一期望后状态，同时执行严格值比较与规范 JSON 键序逐字节比较。</li>
 * </ul>
 */
public final class InstStateExpectation {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int MAX_DIFFS = 5;

    private static final List<String> TOP_STATE_KEYS = List.of(
            "library",
            "allocated_ids",
            "executions",
            "material_docs",
            "instances"
    );

    private static final List<String> INSTANCE_OK_TOP_KEYS = List.of("instance");
    private static final List<String> VOID_SUBTREE_OK_TOP_KEYS = List.of("voided_ids", "root_voided");

    private static final List<String> INSTANCE_SNAP_ORDER = List.of(
            "instance_id",
            "execution_id",
            "position",
            "node_kind",
            "type_kind",
            "type",
            "parent_instance_id",
            "parent_field",
            "item_seq",
            "status",
            "voided",
            "void_reason",
            "voided_by",
            "materials",
            "fields"
    );

    private static final Set<String> INSTANCE_SNAP_REQUIRED = Set.of(
            "instance_id",
            "execution_id",
            "position",
            "node_kind",
            "type_kind",
            "type",
            "status",
            "voided",
            "materials",
            "fields"
    );

    private static final List<String> MATERIAL_ENTRY_KEYS = List.of("position", "source");

    private static final List<String> FIELD_SNAP_ORDER = List.of(
            "field",
            "quantity",
            "status",
            "blocked_by_problem",
            "provided_by",
            "provide_when",
            "result",
            "items"
    );

    private static final Set<String> FIELD_SNAP_REQUIRED = Set.of(
            "field",
            "quantity",
            "status"
    );

    private static final List<String> SINGLE_ER_ORDER = List.of(
            "value_kind",
            "value",
            "child_instance_id",
            "ref_position",
            "ref_target_id",
            "source",
            "status",
            "blocked_by_problem",
            "provided_by",
            "provide_when"
    );

    private static final Set<String> SINGLE_ER_REQUIRED = Set.of(
            "value_kind",
            "source",
            "status"
    );

    private static final List<String> LIST_ER_ORDER = List.of(
            "item_seq",
            "item_id",
            "item_position",
            "value_kind",
            "value",
            "child_instance_id",
            "ref_position",
            "ref_target_id",
            "source",
            "status",
            "blocked_by_problem",
            "provided_by",
            "provide_when"
    );

    private static final Set<String> LIST_ER_REQUIRED = Set.of(
            "item_seq",
            "item_id",
            "item_position",
            "value_kind",
            "source",
            "status"
    );

    private static final List<String> SOURCE_SNAP_ORDER = List.of(
            "kind",
            "basis_positions",
            "materials"
    );

    private static final Set<String> SOURCE_SNAP_REQUIRED = Set.of(
            "kind",
            "materials"
    );

    private static final List<String> REBUILD_PRE_VOID_KEYS = List.of(
            "instance_id",
            "execution_id",
            "position",
            "node_kind",
            "type_kind",
            "type",
            "parent_instance_id",
            "parent_field",
            "item_seq",
            "status"
    );

    public record Mismatch(String summary, JsonNode expectedState, JsonNode actualState) {
    }

    private InstStateExpectation() {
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
                || !before.get("instances").isArray()
                || !after.get("allocated_ids").isArray()
                || !after.get("executions").isArray()
                || !after.get("material_docs").isArray()
                || !after.get("instances").isArray()) {
            return Optional.of(new Mismatch(
                    "状态快照中的 allocated_ids、executions、material_docs、instances 必须是数组",
                    before,
                    after
            ));
        }

        if (!equalsValueAndKeyOrder(before.get("library"), after.get("library"))) {
            return compare("实例能力修改了类型库状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("executions"), after.get("executions"))) {
            return compare("实例能力修改了执行主表状态", before, after);
        }
        if (!equalsValueAndKeyOrder(before.get("material_docs"), after.get("material_docs"))) {
            return compare("实例能力修改了素材文档状态", before, after);
        }

        if (response == null || !response.isObject()) {
            return Optional.of(new Mismatch("能力响应缺失或非对象", before, after));
        }
        if (response.has("error")) {
            if (!List.of("error").equals(actualFieldNames(response)) || !response.get("error").isTextual()) {
                return Optional.of(new Mismatch("错误响应顶层结构或键不合规范", before, after));
            }
            return compare("只读或报错后运行状态发生了变化", before, after);
        }

        if (!List.of("ok").equals(actualFieldNames(response))) {
            return Optional.of(new Mismatch("成功响应顶层键须仅为 [\"ok\"]", before, after));
        }
        JsonNode ok = response.get("ok");
        if (ok == null || !ok.isObject()) {
            return Optional.of(new Mismatch("成功响应缺少 ok 对象", before, after));
        }

        for (int i = 0; i < after.get("instances").size(); i++) {
            Optional<String> afterInstErr = verifyInstanceSnapshotStructureAndOrder(
                    after.get("instances").get(i),
                    "after.instances[" + i + "]"
            );
            if (afterInstErr.isPresent()) {
                return Optional.of(new Mismatch(afterInstErr.get(), before, after));
            }
        }

        return switch (capability) {
            case "inst.get" -> verifyGet(ok, before, after);
            case "inst.create_root" -> verifyCreateRoot(ok, before, after);
            case "inst.create_child" -> verifyCreateChild(ok, before, after);
            case "inst.append_material" -> verifyAppendMaterial(ok, before, after);
            case "inst.put_field" -> verifyPutField(input, ok, before, after);
            case "inst.complete" -> verifyComplete(ok, before, after);
            case "inst.void_subtree" -> verifyVoidSubtree(input, ok, before, after);
            default -> Optional.of(new Mismatch("后状态核对尚未支持: " + capability, before, after));
        };
    }

    private static Optional<Mismatch> verifyGet(JsonNode ok, JsonNode before, JsonNode after) {
        Optional<String> okErr = verifySingleInstanceOkPayload(ok, "inst.get ok");
        if (okErr.isPresent()) {
            return Optional.of(new Mismatch(okErr.get(), before, after));
        }
        return compare("只读或报错后运行状态发生了变化", before, after);
    }

    private static Optional<Mismatch> verifyCreateRoot(JsonNode ok, JsonNode before, JsonNode after) {
        Optional<String> okErr = verifySingleInstanceOkPayload(ok, "inst.create_root ok");
        if (okErr.isPresent()) {
            return Optional.of(new Mismatch(okErr.get(), before, after));
        }
        JsonNode inst = ok.get("instance");
        String iid = textOrNull(inst, "instance_id");

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedAlloc = (ArrayNode) expected.get("allocated_ids");
        Set<String> beforeAllocSet = collectStringSet(before.get("allocated_ids"));
        if (!beforeAllocSet.contains(iid)) {
            expectedAlloc.add(iid);
        }
        ((ArrayNode) expected.get("instances")).add(inst.deepCopy());

        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<Mismatch> verifyCreateChild(JsonNode ok, JsonNode before, JsonNode after) {
        Optional<String> okErr = verifySingleInstanceOkPayload(ok, "inst.create_child ok");
        if (okErr.isPresent()) {
            return Optional.of(new Mismatch(okErr.get(), before, after));
        }
        JsonNode inst = ok.get("instance");
        String iid = textOrNull(inst, "instance_id");
        Set<String> beforeAllocSet = collectStringSet(before.get("allocated_ids"));
        if (beforeAllocSet.contains(iid)) {
            return Optional.of(new Mismatch("create_child 复用了已分配标识（违反 G3）: " + iid, before, after));
        }

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ((ArrayNode) expected.get("allocated_ids")).add(iid);
        ((ArrayNode) expected.get("instances")).add(inst.deepCopy());

        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<Mismatch> verifyAppendMaterial(JsonNode ok, JsonNode before, JsonNode after) {
        Optional<String> okErr = verifySingleInstanceOkPayload(ok, "inst.append_material ok");
        if (okErr.isPresent()) {
            return Optional.of(new Mismatch(okErr.get(), before, after));
        }
        JsonNode inst = ok.get("instance");
        String iid = textOrNull(inst, "instance_id");

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedInsts = (ArrayNode) expected.get("instances");
        int idx = findInstanceIndex(expectedInsts, iid);
        if (idx < 0) {
            return Optional.of(new Mismatch("append_material 目标实例在原状态中不存在: " + iid, expected, after));
        }
        JsonNode oldInst = expectedInsts.get(idx);
        JsonNode oldMats = oldInst.get("materials");
        JsonNode newMats = inst.get("materials");
        if (newMats.size() != oldMats.size() + 1) {
            return Optional.of(new Mismatch("append_material 未恰好追加 1 条素材", expected, after));
        }
        for (int i = 0; i < oldMats.size(); i++) {
            if (!equalsValueAndKeyOrder(oldMats.get(i), newMats.get(i))) {
                return Optional.of(new Mismatch("append_material 改动了原有素材列表前缀", expected, after));
            }
        }
        Optional<String> nonMatDiff = verifyAllPropertiesEqualExcept(oldInst, inst, "materials", "append_material");
        if (nonMatDiff.isPresent()) {
            return Optional.of(new Mismatch(nonMatDiff.get(), expected, after));
        }

        expectedInsts.set(idx, inst.deepCopy());
        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<Mismatch> verifyPutField(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after
    ) {
        Optional<String> okErr = verifySingleInstanceOkPayload(ok, "inst.put_field ok");
        if (okErr.isPresent()) {
            return Optional.of(new Mismatch(okErr.get(), before, after));
        }
        if (input == null || !input.isObject() || textOrNull(input, "field") == null) {
            return Optional.of(new Mismatch("put_field 成功时输入缺少合法 field 字符串", before, after));
        }
        String fld = textOrNull(input, "field");
        JsonNode inst = ok.get("instance");
        String iid = textOrNull(inst, "instance_id");

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedInsts = (ArrayNode) expected.get("instances");
        int idx = findInstanceIndex(expectedInsts, iid);
        if (idx < 0) {
            return Optional.of(new Mismatch("put_field 目标实例在原状态中不存在: " + iid, expected, after));
        }
        JsonNode oldInst = expectedInsts.get(idx);

        Optional<String> nonFieldDiff = verifyAllPropertiesEqualExcept(oldInst, inst, "fields", "put_field");
        if (nonFieldDiff.isPresent()) {
            return Optional.of(new Mismatch(nonFieldDiff.get(), expected, after));
        }

        JsonNode oldFields = oldInst.get("fields");
        JsonNode newFields = inst.get("fields");
        if (newFields.size() != oldFields.size()) {
            return Optional.of(new Mismatch("put_field 改变了实例字段列表或 S4 顺序", expected, after));
        }
        JsonNode targetF = null;
        for (int i = 0; i < oldFields.size(); i++) {
            JsonNode fOld = oldFields.get(i);
            JsonNode fNew = newFields.get(i);
            String oldName = textOrNull(fOld, "field");
            String newName = textOrNull(fNew, "field");
            if (oldName == null || !oldName.equals(newName)) {
                return Optional.of(new Mismatch("put_field 改变了实例字段列表或 S4 顺序", expected, after));
            }
            if (fld.equals(newName)) {
                targetF = fNew;
            } else if (!equalsValueAndKeyOrder(fOld, fNew)) {
                return Optional.of(new Mismatch("put_field 意外修改了其他字段: " + newName, expected, after));
            }
        }
        if (targetF == null) {
            return Optional.of(new Mismatch("put_field 返回快照中未找到目标字段: " + fld, expected, after));
        }

        if (targetF.has("items") && targetF.get("items").size() > 0) {
            JsonNode items = targetF.get("items");
            if (!"下层实例".equals(textOrNull(items.get(0), "value_kind"))) {
                Set<String> beforeAllocSet = collectStringSet(before.get("allocated_ids"));
                Set<String> seenLeafIds = new HashSet<>();
                ArrayNode expectedAlloc = (ArrayNode) expected.get("allocated_ids");
                for (int i = 0; i < items.size(); i++) {
                    String lid = textOrNull(items.get(i), "item_id");
                    if (lid == null || !seenLeafIds.add(lid)) {
                        return Optional.of(new Mismatch("put_field 分配的列表项标识存在重复", expected, after));
                    }
                    if (beforeAllocSet.contains(lid)) {
                        return Optional.of(new Mismatch("put_field 复用了已分配标识（违反 G3）: " + lid, expected, after));
                    }
                    expectedAlloc.add(lid);
                }
            }
        }

        expectedInsts.set(idx, inst.deepCopy());
        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<Mismatch> verifyComplete(JsonNode ok, JsonNode before, JsonNode after) {
        Optional<String> okErr = verifySingleInstanceOkPayload(ok, "inst.complete ok");
        if (okErr.isPresent()) {
            return Optional.of(new Mismatch(okErr.get(), before, after));
        }
        JsonNode inst = ok.get("instance");
        String iid = textOrNull(inst, "instance_id");

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedInsts = (ArrayNode) expected.get("instances");
        int idx = findInstanceIndex(expectedInsts, iid);
        if (idx < 0) {
            return Optional.of(new Mismatch("complete 目标实例在原状态中不存在: " + iid, expected, after));
        }
        ObjectNode oldCopy = ((ObjectNode) expectedInsts.get(idx)).deepCopy();
        if (!"处理中".equals(textOrNull(oldCopy, "status")) || !"已完成".equals(textOrNull(inst, "status"))) {
            return Optional.of(new Mismatch("complete 前后状态切换不合规范", expected, after));
        }
        oldCopy.put("status", "已完成");
        if (!equalsValueAndKeyOrder(oldCopy, inst)) {
            return Optional.of(new Mismatch("complete 修改了 status 之外的属性", expected, after));
        }
        expectedInsts.set(idx, oldCopy);

        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static Optional<Mismatch> verifyVoidSubtree(
            JsonNode input,
            JsonNode ok,
            JsonNode before,
            JsonNode after
    ) {
        if (!VOID_SUBTREE_OK_TOP_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(new Mismatch(
                    "inst.void_subtree 返回顶层 ok 固定键序须为 " + VOID_SUBTREE_OK_TOP_KEYS + "，实际为 " + actualFieldNames(ok),
                    before,
                    after
            ));
        }
        JsonNode voidedIdsNode = ok.get("voided_ids");
        JsonNode rootVoidedNode = ok.get("root_voided");
        if (voidedIdsNode == null || !voidedIdsNode.isArray() || voidedIdsNode.isEmpty()) {
            return Optional.of(new Mismatch("void_subtree 返回的 voided_ids 为空或非数组", before, after));
        }
        Optional<String> rootSnapErr = verifyInstanceSnapshotStructureAndOrder(
                rootVoidedNode,
                "inst.void_subtree ok.root_voided"
        );
        if (rootSnapErr.isPresent()) {
            return Optional.of(new Mismatch(rootSnapErr.get(), before, after));
        }

        if (input == null || !input.isObject()
                || textOrNull(input, "instance_id") == null
                || textOrNull(input, "reason") == null) {
            return Optional.of(new Mismatch("void_subtree 成功时输入缺少合法 instance_id 或 reason", before, after));
        }
        String targetId = textOrNull(input, "instance_id");
        String reason = textOrNull(input, "reason");
        String vby = input.has("voided_by") ? textOrNull(input, "voided_by") : null;

        List<String> voidedIds = new ArrayList<>(voidedIdsNode.size());
        Set<String> voidedIdsUnique = new LinkedHashSet<>();
        for (int i = 0; i < voidedIdsNode.size(); i++) {
            JsonNode item = voidedIdsNode.get(i);
            if (item == null || !item.isTextual()) {
                return Optional.of(new Mismatch("void_subtree 返回的 voided_ids 元素必须是字符串", before, after));
            }
            String idText = item.textValue();
            if (!voidedIdsUnique.add(idText)) {
                return Optional.of(new Mismatch("void_subtree 返回的 voided_ids 含重复项: " + idText, before, after));
            }
            voidedIds.add(idText);
        }

        JsonNode beforeInsts = before.get("instances");
        Map<String, List<String>> childrenByParent = new HashMap<>();
        for (int i = 0; i < beforeInsts.size(); i++) {
            JsonNode comp = beforeInsts.get(i);
            String pid = textOrNull(comp, "parent_instance_id");
            String cid = textOrNull(comp, "instance_id");
            if (pid != null && cid != null) {
                childrenByParent.computeIfAbsent(pid, k -> new ArrayList<>()).add(cid);
            }
        }
        Set<String> subtreeComps = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push(targetId);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            if (!subtreeComps.add(cur)) {
                continue;
            }
            for (String ch : childrenByParent.getOrDefault(cur, List.of())) {
                if (!subtreeComps.contains(ch)) {
                    stack.push(ch);
                }
            }
        }

        List<String> newlyVoidedComps = new ArrayList<>();
        List<String> newlyVoidedLeaves = new ArrayList<>();
        for (int i = 0; i < beforeInsts.size(); i++) {
            JsonNode comp = beforeInsts.get(i);
            String cid = textOrNull(comp, "instance_id");
            boolean wasVoided = comp.path("voided").asBoolean(false);
            if (cid != null && subtreeComps.contains(cid) && !wasVoided) {
                newlyVoidedComps.add(cid);
                JsonNode fields = comp.get("fields");
                if (fields != null && fields.isArray()) {
                    for (int fi = 0; fi < fields.size(); fi++) {
                        JsonNode fSnap = fields.get(fi);
                        JsonNode items = fSnap.get("items");
                        if (items != null && items.isArray()) {
                            for (int ii = 0; ii < items.size(); ii++) {
                                JsonNode it = items.get(ii);
                                String vk = textOrNull(it, "value_kind");
                                if ("字面量".equals(vk) || "引用".equals(vk)) {
                                    String lid = textOrNull(it, "item_id");
                                    if (lid != null) {
                                        newlyVoidedLeaves.add(lid);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Set<String> expectedVoidedSet = new HashSet<>(newlyVoidedComps);
        expectedVoidedSet.addAll(newlyVoidedLeaves);
        if (!voidedIdsUnique.equals(expectedVoidedSet)) {
            return Optional.of(new Mismatch(
                    "void_subtree 的 voided_ids 集合 " + voidedIds + " 与预期 " + new TreeSet<>(expectedVoidedSet) + " 不一致",
                    before,
                    after
            ));
        }

        Set<String> newlyCompSet = new HashSet<>(newlyVoidedComps);
        List<String> compSubseq = new ArrayList<>();
        for (String x : voidedIds) {
            if (newlyCompSet.contains(x)) {
                compSubseq.add(x);
            }
        }
        if (!compSubseq.equals(newlyVoidedComps)) {
            return Optional.of(new Mismatch(
                    "void_subtree 的 voided_ids 中 COMPOSITE 顺序与 run_instance.id 升序不一致",
                    before,
                    after
            ));
        }

        ObjectNode expected = ((ObjectNode) before).deepCopy();
        ArrayNode expectedInsts = (ArrayNode) expected.get("instances");
        ObjectNode expectedRootSnap = null;
        for (int idx = 0; idx < expectedInsts.size(); idx++) {
            JsonNode comp = expectedInsts.get(idx);
            String cid = textOrNull(comp, "instance_id");
            if (newlyCompSet.contains(cid)) {
                ObjectNode rebuilt = rebuildVoidedCompSnapshot(comp, reason, vby);
                expectedInsts.set(idx, rebuilt);
                if (targetId.equals(cid)) {
                    expectedRootSnap = rebuilt;
                }
            }
        }

        if (expectedRootSnap == null || !equalsValueAndKeyOrder(expectedRootSnap, rootVoidedNode)) {
            return Optional.of(new Mismatch("void_subtree 返回的 root_voided 与期望快照不一致", expected, after));
        }

        return compare("执行后从数据库读出的完整状态与机械构造的期望后状态不一致", expected, after);
    }

    private static ObjectNode rebuildVoidedCompSnapshot(JsonNode compSnap, String reason, String voidedBy) {
        ObjectNode out = NF.objectNode();
        for (String key : REBUILD_PRE_VOID_KEYS) {
            if (compSnap.has(key)) {
                out.set(key, compSnap.get(key).deepCopy());
            }
        }
        out.put("voided", true);
        out.put("void_reason", reason);
        if (voidedBy != null) {
            out.put("voided_by", voidedBy);
        }
        out.set("materials", compSnap.get("materials").deepCopy());
        out.set("fields", compSnap.get("fields").deepCopy());
        return out;
    }

    // =========================================================================
    // 响应各层对象固定键序与结构递归核对
    // =========================================================================

    private static Optional<String> verifySingleInstanceOkPayload(JsonNode ok, String label) {
        if (!INSTANCE_OK_TOP_KEYS.equals(actualFieldNames(ok))) {
            return Optional.of(label + " 顶层固定键序须为 " + INSTANCE_OK_TOP_KEYS + "，实际为 " + actualFieldNames(ok));
        }
        return verifyInstanceSnapshotStructureAndOrder(ok.get("instance"), label + ".instance");
    }

    private static Optional<String> verifyInstanceSnapshotStructureAndOrder(JsonNode inst, String label) {
        if (inst == null || !inst.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> orderErr = verifyOrderedKeys(inst, INSTANCE_SNAP_ORDER, INSTANCE_SNAP_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        if (textOrNull(inst, "instance_id") == null
                || textOrNull(inst, "execution_id") == null
                || textOrNull(inst, "position") == null
                || !"COMPOSITE".equals(textOrNull(inst, "node_kind"))
                || textOrNull(inst, "type_kind") == null
                || textOrNull(inst, "type") == null
                || InstanceStatus.tryFromLabel(textOrNull(inst, "status")).isEmpty()
                || !inst.get("voided").isBoolean()) {
            return Optional.of(label + " 基础元数据字段类型或枚举不合规范");
        }
        if (inst.has("parent_instance_id") != inst.has("parent_field")) {
            return Optional.of(label + " parent_instance_id 与 parent_field 必须同时出现或同时省略");
        }
        if (inst.has("parent_instance_id")
                && (textOrNull(inst, "parent_instance_id") == null || textOrNull(inst, "parent_field") == null)) {
            return Optional.of(label + " parent_instance_id 与 parent_field 必须是字符串");
        }
        if (inst.has("item_seq") && (!inst.has("parent_instance_id") || positiveIntOrNull(inst, "item_seq") == null)) {
            return Optional.of(label + " item_seq 取值或出现位置不合规范");
        }
        boolean voided = inst.get("voided").booleanValue();
        if (voided) {
            if (textOrNull(inst, "void_reason") == null
                    || (inst.has("voided_by") && textOrNull(inst, "voided_by") == null)) {
                return Optional.of(label + " 已作废实例必须携带合法 void_reason 字符串");
            }
        } else if (inst.has("void_reason") || inst.has("voided_by")) {
            return Optional.of(label + " 未作废实例不得包含 void_reason 或 voided_by");
        }

        JsonNode mats = inst.get("materials");
        if (!mats.isArray()) {
            return Optional.of(label + ".materials 必须是数组");
        }
        for (int i = 0; i < mats.size(); i++) {
            JsonNode m = mats.get(i);
            String mLabel = label + ".materials[" + i + "]";
            if (m == null || !m.isObject() || !MATERIAL_ENTRY_KEYS.equals(actualFieldNames(m))) {
                return Optional.of(mLabel + " 固定键序须为 " + MATERIAL_ENTRY_KEYS);
            }
            if (textOrNull(m, "position") == null
                    || InstanceMaterialSource.tryFromLabel(textOrNull(m, "source")).isEmpty()) {
                return Optional.of(mLabel + " 字段取值不合规范");
            }
        }

        JsonNode fields = inst.get("fields");
        if (!fields.isArray()) {
            return Optional.of(label + ".fields 必须是数组");
        }
        for (int i = 0; i < fields.size(); i++) {
            Optional<String> fErr = verifyFieldSnapshotOrder(fields.get(i), label + ".fields[" + i + "]");
            if (fErr.isPresent()) {
                return fErr;
            }
        }
        return Optional.empty();
    }

    private static Optional<String> verifyFieldSnapshotOrder(JsonNode fNode, String label) {
        if (fNode == null || !fNode.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> orderErr = verifyOrderedKeys(fNode, FIELD_SNAP_ORDER, FIELD_SNAP_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        Optional<Quantity> qOpt = Quantity.fromLabel(textOrNull(fNode, "quantity"));
        Optional<FieldStatus> stOpt = FieldStatus.tryFromLabel(textOrNull(fNode, "status"));
        if (textOrNull(fNode, "field") == null || qOpt.isEmpty() || stOpt.isEmpty()) {
            return Optional.of(label + " 字段名、数量或状态不合规范");
        }
        Optional<String> metaErr = verifyStatusMetaKeys(fNode, stOpt.get(), label);
        if (metaErr.isPresent()) {
            return metaErr;
        }
        if (qOpt.get() == Quantity.LIST) {
            if (fNode.has("result") || !fNode.has("items") || !fNode.get("items").isArray()) {
                return Optional.of(label + " 列表字段必须且仅能携带 items 数组");
            }
            JsonNode items = fNode.get("items");
            for (int i = 0; i < items.size(); i++) {
                Optional<String> erErr = verifyExtractionSnapshotOrder(
                        items.get(i),
                        true,
                        i + 1,
                        label + ".items[" + i + "]"
                );
                if (erErr.isPresent()) {
                    return erErr;
                }
            }
        } else {
            if (fNode.has("items")) {
                return Optional.of(label + " 非列表字段不得携带 items");
            }
            if (fNode.has("result")) {
                return verifyExtractionSnapshotOrder(fNode.get("result"), false, 1, label + ".result");
            }
        }
        return Optional.empty();
    }

    private static Optional<String> verifyExtractionSnapshotOrder(
            JsonNode er,
            boolean isList,
            int expectedSeq,
            String label
    ) {
        if (er == null || !er.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> orderErr = isList
                ? verifyOrderedKeys(er, LIST_ER_ORDER, LIST_ER_REQUIRED, label)
                : verifyOrderedKeys(er, SINGLE_ER_ORDER, SINGLE_ER_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        if (isList) {
            Integer seq = positiveIntOrNull(er, "item_seq");
            if (seq == null || seq != expectedSeq
                    || textOrNull(er, "item_id") == null
                    || textOrNull(er, "item_position") == null) {
                return Optional.of(label + " 列表项序号、标识或位置不合规范");
            }
        }
        Optional<ValueKind> vkOpt = ValueKind.tryFromLabel(textOrNull(er, "value_kind"));
        Optional<FieldStatus> stOpt = FieldStatus.tryFromLabel(textOrNull(er, "status"));
        if (vkOpt.isEmpty() || stOpt.isEmpty()) {
            return Optional.of(label + " value_kind 或 status 不合规范");
        }
        ValueKind vk = vkOpt.get();
        if (vk == ValueKind.LITERAL) {
            if (textOrNull(er, "value") == null
                    || er.has("child_instance_id")
                    || er.has("ref_position")
                    || er.has("ref_target_id")) {
                return Optional.of(label + " 字面量载荷键不合规范");
            }
        } else if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
            if (textOrNull(er, "child_instance_id") == null
                    || er.has("value")
                    || er.has("ref_position")
                    || er.has("ref_target_id")) {
                return Optional.of(label + " 下层实例/定义数据载荷键不合规范");
            }
        } else {
            if (textOrNull(er, "ref_position") == null
                    || textOrNull(er, "ref_target_id") == null
                    || er.has("value")
                    || er.has("child_instance_id")) {
                return Optional.of(label + " 引用载荷键不合规范");
            }
        }
        Optional<String> metaErr = verifyStatusMetaKeys(er, stOpt.get(), label);
        if (metaErr.isPresent()) {
            return metaErr;
        }
        return verifySourceSnapshotOrder(er.get("source"), label + ".source");
    }

    private static Optional<String> verifySourceSnapshotOrder(JsonNode src, String label) {
        if (src == null || !src.isObject()) {
            return Optional.of(label + " 必须是对象");
        }
        Optional<String> orderErr = verifyOrderedKeys(src, SOURCE_SNAP_ORDER, SOURCE_SNAP_REQUIRED, label);
        if (orderErr.isPresent()) {
            return orderErr;
        }
        Optional<ValueSourceKind> kindOpt = ValueSourceKind.tryFromLabel(textOrNull(src, "kind"));
        if (kindOpt.isEmpty()) {
            return Optional.of(label + ".kind 不合规范");
        }
        if (kindOpt.get() == ValueSourceKind.INFERENCE) {
            if (!src.has("basis_positions") || !src.get("basis_positions").isArray()) {
                return Optional.of(label + " 推断出处必须写出 basis_positions 数组");
            }
        } else if (src.has("basis_positions")) {
            return Optional.of(label + " 非推断出处不得包含 basis_positions");
        }
        if (!src.get("materials").isArray() || src.get("materials").isEmpty()) {
            return Optional.of(label + ".materials 必须是非空数组");
        }
        return Optional.empty();
    }

    private static Optional<String> verifyStatusMetaKeys(JsonNode obj, FieldStatus status, String label) {
        if (status == FieldStatus.BLOCKED) {
            if (textOrNull(obj, "blocked_by_problem") == null
                    || obj.has("provided_by")
                    || obj.has("provide_when")) {
                return Optional.of(label + " 受阻状态元数据不合规范");
            }
            return Optional.empty();
        }
        if (obj.has("blocked_by_problem")) {
            return Optional.of(label + " 非受阻状态不得包含 blocked_by_problem");
        }
        if (status == FieldStatus.MISSING_TEMP) {
            if (textOrNull(obj, "provided_by") == null || textOrNull(obj, "provide_when") == null) {
                return Optional.of(label + " 暂缺状态必须同时包含 provided_by 与 provide_when");
            }
            return Optional.empty();
        }
        if (obj.has("provided_by") || obj.has("provide_when")) {
            return Optional.of(label + " 非暂缺状态不得包含 provided_by 或 provide_when");
        }
        return Optional.empty();
    }

    private static Optional<String> verifyAllPropertiesEqualExcept(
            JsonNode oldInst,
            JsonNode newInst,
            String excludedKey,
            String opName
    ) {
        Set<String> allKeys = new LinkedHashSet<>();
        oldInst.fieldNames().forEachRemaining(allKeys::add);
        newInst.fieldNames().forEachRemaining(allKeys::add);
        for (String key : allKeys) {
            if (excludedKey.equals(key)) {
                continue;
            }
            if (!oldInst.has(key) || !newInst.has(key)
                    || !equalsValueAndKeyOrder(oldInst.get(key), newInst.get(key))) {
                return Optional.of(opName + " 意外修改了属性: " + key);
            }
        }
        return Optional.empty();
    }

    private static int findInstanceIndex(ArrayNode instances, String instanceId) {
        if (instanceId == null) {
            return -1;
        }
        for (int i = 0; i < instances.size(); i++) {
            if (instanceId.equals(textOrNull(instances.get(i), "instance_id"))) {
                return i;
            }
        }
        return -1;
    }

    private static Set<String> collectStringSet(JsonNode arr) {
        Set<String> out = new HashSet<>();
        if (arr != null && arr.isArray()) {
            for (int i = 0; i < arr.size(); i++) {
                JsonNode el = arr.get(i);
                if (el != null && el.isTextual()) {
                    out.add(el.textValue());
                }
            }
        }
        return out;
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
