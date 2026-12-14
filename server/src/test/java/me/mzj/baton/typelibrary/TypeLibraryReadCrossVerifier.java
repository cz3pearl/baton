package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageWriter;
import me.mzj.baton.lang.model.ValueTypeEntry;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.TemplateParser;
import me.mzj.baton.lang.syntax.ValueNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 独立于服务端 SQL 查询与 {@code TypeDependencies}/{@code CascadeScopeCalculator} 的只读接口交叉核对器（计划 2.8）：
 * <ul>
 *   <li>仅从 {@code LibraryStateExporter} 导出的 {@code after} JSON 树与内置包 {@link BuiltinTypes#packageDef()} 出发，
 *       直接遍历 JSON 的 {@code params}、{@code fields} 与表达式校验句法树推导期望的总表、详情、依赖与被依赖；</li>
 *   <li>将进行中设计各草稿详情返回的 {@code check_result.errors} 取多集并集，与 {@code POST /designs/preview} 的问题清单比对；</li>
 *   <li>同时供 H2 HTTP MockMvc 测试（{@code TypeLibraryControllerCaseTest}）与真实 MySQL 测试（{@code MySqlTypeCatalogTest}）复用。</li>
 * </ul>
 */
public final class TypeLibraryReadCrossVerifier {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final Pattern STORED_DATETIME_REGEX =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}$");

    public record HttpLikeResponse(int status, JsonNode body) {
    }

    public interface ReadClient {
        JsonNode getTypes() throws Exception;

        JsonNode getTypeDetail(String name, String view) throws Exception;

        HttpLikeResponse previewDesign(String designName) throws Exception;
    }

    public record VerificationCounts(
            int getTypesCalls,
            int staticTypesChecked,
            int getTypeDetailCalls,
            int openDesignsPreviewCompared,
            int emptyOpenDesignsSkipped,
            int storageConflictPreviewsVerified
    ) {
        public static VerificationCounts zero() {
            return new VerificationCounts(0, 0, 0, 0, 0, 0);
        }

        public VerificationCounts plus(VerificationCounts other) {
            return new VerificationCounts(
                    this.getTypesCalls + other.getTypesCalls,
                    this.staticTypesChecked + other.staticTypesChecked,
                    this.getTypeDetailCalls + other.getTypeDetailCalls,
                    this.openDesignsPreviewCompared + other.openDesignsPreviewCompared,
                    this.emptyOpenDesignsSkipped + other.emptyOpenDesignsSkipped,
                    this.storageConflictPreviewsVerified + other.storageConflictPreviewsVerified
            );
        }
    }

    private record WrittenStaticRef(String identifier, Integer version) implements Comparable<WrittenStaticRef> {
        String format() {
            return version == null ? identifier : identifier + "@" + version;
        }

        @Override
        public int compareTo(WrittenStaticRef o) {
            int c = this.identifier.compareTo(o.identifier);
            if (c != 0) {
                return c;
            }
            if (this.version == null && o.version == null) {
                return 0;
            }
            if (this.version == null) {
                return -1;
            }
            if (o.version == null) {
                return 1;
            }
            return Integer.compare(this.version, o.version);
        }
    }

    private record DraftInAfter(String designName, ObjectNode entry, List<String> cascadeCauses) {
    }

    private TypeLibraryReadCrossVerifier() {
    }

    public static boolean isValidStoredDateTimeText(String text) {
        return text != null && STORED_DATETIME_REGEX.matcher(text).matches();
    }

    public static VerificationCounts verifyAfterState(
            String caseId,
            JsonNode after,
            ReadClient client,
            List<String> failures
    ) throws Exception {
        int typesCalls = 0;
        int detailCalls = 0;
        int previewCompared = 0;
        int emptyOpenSkipped = 0;
        int storageConflictVerified = 0;

        // 从 after JSON 构建纯内存索引
        Map<String, TreeMap<Integer, ObjectNode>> finalizedByType = new TreeMap<>();
        for (JsonNode finNode : after.get("finalized")) {
            ObjectNode obj = (ObjectNode) finNode;
            String ident = obj.get("identifier").textValue();
            int ver = obj.get("version").intValue();
            finalizedByType.computeIfAbsent(ident, k -> new TreeMap<>()).put(ver, obj);
        }

        Map<String, Integer> latestVerByType = new TreeMap<>();
        for (Map.Entry<String, TreeMap<Integer, ObjectNode>> e : finalizedByType.entrySet()) {
            latestVerByType.put(e.getKey(), e.getValue().lastKey());
        }

        Map<String, DraftInAfter> openDraftByType = new TreeMap<>();
        List<ObjectNode> openDesigns = new ArrayList<>();
        for (JsonNode desNode : after.get("designs")) {
            ObjectNode des = (ObjectNode) desNode;
            if ("进行中".equals(des.get("status").textValue())) {
                openDesigns.add(des);
                JsonNode causesObj = des.get("cascade_causes");
                if (des.has("types")) {
                    String designName = des.get("name").textValue();
                    for (JsonNode tNode : des.get("types")) {
                        ObjectNode tObj = (ObjectNode) tNode;
                        String ident = tObj.get("identifier").textValue();
                        List<String> causes = new ArrayList<>();
                        if (causesObj != null && causesObj.has(ident)) {
                            for (JsonNode c : causesObj.get(ident)) {
                                causes.add(c.textValue());
                            }
                        }
                        openDraftByType.put(ident, new DraftInAfter(designName, tObj, List.copyOf(causes)));
                    }
                }
            }
        }

        TreeSet<String> allStaticTypes = new TreeSet<>();
        allStaticTypes.addAll(finalizedByType.keySet());
        allStaticTypes.addAll(openDraftByType.keySet());

        // ==================== 1) 核对 GET /types ====================
        ObjectNode expectedTypesRoot = buildExpectedTypesList(finalizedByType, latestVerByType, openDraftByType);
        JsonNode actualTypesRoot = client.getTypes();
        typesCalls++;
        if (!JsonResultComparator.equalsStrict(expectedTypesRoot, actualTypesRoot)) {
            failures.add(caseId + " GET /types 与从 after 独立推导的期望不一致:\n期望: "
                    + JsonResultComparator.formatJson(expectedTypesRoot)
                    + "\n实际: " + JsonResultComparator.formatJson(actualTypesRoot));
        }

        // ==================== 2) 核对 after 中每个静态类型的 GET /types/detail ====================
        Map<String, JsonNode> draftCheckResultsByType = new LinkedHashMap<>();

        for (String ident : allStaticTypes) {
            TreeMap<Integer, ObjectNode> verMap = finalizedByType.get(ident);
            DraftInAfter draftInfo = openDraftByType.get(ident);
            ArrayNode expectedDependentsFin = computeExpectedFinalizedDependents(ident, finalizedByType, latestVerByType);
            ArrayNode expectedDependentsDrafts = computeExpectedDraftDependents(ident, openDraftByType);

            // (a) 各个已定稿版本详情
            if (verMap != null) {
                for (Map.Entry<Integer, ObjectNode> ve : verMap.entrySet()) {
                    int ver = ve.getKey();
                    JsonNode actualDetail = client.getTypeDetail(ident + "@" + ver, null);
                    detailCalls++;
                    verifySingleTypeDetail(
                            caseId,
                            ident,
                            verMap,
                            draftInfo,
                            false,
                            ver,
                            ve.getValue(),
                            finalizedByType,
                            latestVerByType,
                            openDraftByType,
                            expectedDependentsFin,
                            expectedDependentsDrafts,
                            actualDetail,
                            failures
                    );
                }
            }

            // (b) 进行中草稿详情（若有）
            if (draftInfo != null) {
                JsonNode actualDraftDetail = client.getTypeDetail(ident, "draft");
                detailCalls++;
                verifySingleTypeDetail(
                        caseId,
                        ident,
                        verMap,
                        draftInfo,
                        true,
                        null,
                        draftInfo.entry(),
                        finalizedByType,
                        latestVerByType,
                        openDraftByType,
                        expectedDependentsFin,
                        expectedDependentsDrafts,
                        actualDraftDetail,
                        failures
                );
                if (actualDraftDetail.has("check_result")) {
                    draftCheckResultsByType.put(ident, actualDraftDetail.get("check_result"));
                }
            }

            // (c) 默认不带版本、不带 view 的详情（有定稿版本应默认最新定稿，否则默认草稿）
            JsonNode defaultDetail = client.getTypeDetail(ident, null);
            detailCalls++;
            if (verMap != null) {
                int latestVer = verMap.lastKey();
                verifySingleTypeDetail(
                        caseId + "(default)",
                        ident,
                        verMap,
                        draftInfo,
                        false,
                        latestVer,
                        verMap.get(latestVer),
                        finalizedByType,
                        latestVerByType,
                        openDraftByType,
                        expectedDependentsFin,
                        expectedDependentsDrafts,
                        defaultDetail,
                        failures
                );
            } else if (draftInfo != null) {
                verifySingleTypeDetail(
                        caseId + "(default)",
                        ident,
                        null,
                        draftInfo,
                        true,
                        null,
                        draftInfo.entry(),
                        finalizedByType,
                        latestVerByType,
                        openDraftByType,
                        expectedDependentsFin,
                        expectedDependentsDrafts,
                        defaultDetail,
                        failures
                );
            }
        }

        // ==================== 3) 核对进行中设计各草稿检查结果并集 vs POST /designs/preview ====================
        for (ObjectNode openDesign : openDesigns) {
            String designName = openDesign.get("name").textValue();
            if (!openDesign.has("types") || openDesign.get("types").isEmpty()) {
                emptyOpenSkipped++;
                continue;
            }

            List<String> draftIdsInDesign = new ArrayList<>();
            for (JsonNode t : openDesign.get("types")) {
                draftIdsInDesign.add(t.get("identifier").textValue());
            }

            List<ObjectNode> unionErrorsList = new ArrayList<>();
            Map<String, Integer> ownErrorCountByDraft = new LinkedHashMap<>();
            for (String draftId : draftIdsInDesign) {
                JsonNode cr = draftCheckResultsByType.get(draftId);
                if (cr == null) {
                    failures.add(caseId + " 草稿 " + draftId + " 的详情缺少 check_result");
                    continue;
                }
                JsonNode errs = cr.get("errors");
                ownErrorCountByDraft.put(draftId, errs.size());
                for (JsonNode errNode : errs) {
                    String atText = errNode.path("at").asText("");
                    if (!atText.equals(draftId) && !atText.startsWith(draftId + "#")) {
                        failures.add(caseId + " 草稿 " + draftId + " 的 check_result.errors 混入了其他位置报错: " + errNode);
                    }
                    unionErrorsList.add((ObjectNode) errNode.deepCopy());
                }
            }

            unionErrorsList.sort(Comparator
                    .comparing((ObjectNode n) -> n.get("rule").textValue())
                    .thenComparing(n -> n.get("at").textValue()));
            ArrayNode sortedUnionErrors = NF.arrayNode();
            unionErrorsList.forEach(sortedUnionErrors::add);

            int totalDesignErrors = unionErrorsList.size();
            for (String draftId : draftIdsInDesign) {
                JsonNode cr = draftCheckResultsByType.get(draftId);
                if (cr == null) {
                    continue;
                }
                int expectedOther = totalDesignErrors - ownErrorCountByDraft.getOrDefault(draftId, 0);
                int actualOther = cr.get("other_draft_error_count").intValue();
                boolean actualPassed = cr.get("passed").booleanValue();
                boolean expectedPassed = totalDesignErrors == 0;
                if (actualOther != expectedOther || actualPassed != expectedPassed) {
                    failures.add(caseId + " 草稿 " + draftId + " check_result 汇总不符: 期望 passed="
                            + expectedPassed + ", other=" + expectedOther
                            + "；实际=" + cr);
                }
            }

            HttpLikeResponse previewResp = client.previewDesign(designName);
            previewCompared++;
            if (previewResp.status() == 200) {
                JsonNode previewBody = previewResp.body();
                boolean previewFinalized = previewBody.get("finalized").booleanValue();
                if (previewFinalized) {
                    if (totalDesignErrors != 0) {
                        failures.add(caseId + " 设计 " + designName + " 预演通过，但草稿静态检查存在报错: "
                                + sortedUnionErrors);
                    }
                } else {
                    JsonNode previewErrors = previewBody.get("errors");
                    if (!JsonResultComparator.equalsStrict(previewErrors, sortedUnionErrors)) {
                        failures.add(caseId + " 设计 " + designName + " 各草稿检查结果并集与预演 errors 不一致:\n预演: "
                                + JsonResultComparator.formatJson(previewErrors)
                                + "\n草稿并集: " + JsonResultComparator.formatJson(sortedUnionErrors));
                    }
                }
            } else if (previewResp.status() == 409
                    && "STORAGE_CONFLICT".equals(previewResp.body().path("error").asText())) {
                // 定稿第 1 步静态检查已全部通过，第 4 步 V2 补版本号或第 6 步级联设计名超列宽导致预演报 STORAGE_CONFLICT
                storageConflictVerified++;
                if (totalDesignErrors != 0) {
                    failures.add(caseId + " 设计 " + designName
                            + " 预演报 STORAGE_CONFLICT（应仅在第 1 步静态检查通过后发生），但草稿检查非空: "
                            + sortedUnionErrors);
                }
            } else {
                failures.add(caseId + " 设计 " + designName + " 调用 POST /designs/preview 返回意外状态 "
                        + previewResp.status() + ": " + previewResp.body());
            }
        }

        return new VerificationCounts(
                typesCalls,
                allStaticTypes.size(),
                detailCalls,
                previewCompared,
                emptyOpenSkipped,
                storageConflictVerified
        );
    }

    // ==================== 独立 JSON 扫描与期望构造 ====================

    private static ObjectNode buildExpectedTypesList(
            Map<String, TreeMap<Integer, ObjectNode>> finalizedByType,
            Map<String, Integer> latestVerByType,
            Map<String, DraftInAfter> openDraftByType
    ) {
        ObjectNode root = NF.objectNode();
        ArrayNode arr = root.putArray("types");

        TreeSet<String> staticIds = new TreeSet<>();
        staticIds.addAll(finalizedByType.keySet());
        staticIds.addAll(openDraftByType.keySet());

        for (String ident : staticIds) {
            TreeMap<Integer, ObjectNode> vers = finalizedByType.get(ident);
            DraftInAfter draft = openDraftByType.get(ident);
            ObjectNode row = NF.objectNode();
            row.put("identifier", ident);

            if (vers != null) {
                int latestVer = vers.lastKey();
                ObjectNode latestObj = vers.get(latestVer);
                row.put("name", latestObj.get("name").textValue());
                if (latestObj.has("description")) {
                    row.put("description", latestObj.get("description").textValue());
                }
                row.put("category", "已定稿");
                row.put("latest_version", latestVer);
                row.put("has_draft", draft != null);
                if (draft != null) {
                    row.put("draft_design", draft.designName());
                }
                row.put("deprecated", latestObj.path("deprecated").asBoolean(false));
                row.put("outdated", hasOutdatedRefInJsonEntry(latestObj, latestVerByType));
            } else {
                ObjectNode dEntry = draft.entry();
                row.put("name", dEntry.get("name").textValue());
                if (dEntry.has("description")) {
                    row.put("description", dEntry.get("description").textValue());
                }
                row.put("category", "只有草稿");
                row.put("has_draft", true);
                row.put("draft_design", draft.designName());
                row.put("deprecated", false);
                row.put("outdated", false);
            }
            arr.add(row);
        }

        TypePackage builtinPkg = BuiltinTypes.packageDef();
        for (ValueTypeEntry vt : builtinPkg.valueTypes()) {
            ObjectNode row = NF.objectNode();
            row.put("identifier", vt.identifier().format());
            row.put("name", vt.name());
            if (vt.description() != null) {
                row.put("description", vt.description());
            }
            row.put("category", "内置");
            row.put("has_draft", false);
            row.put("deprecated", false);
            row.put("outdated", false);
            arr.add(row);
        }
        for (CompositeTypeDef ct : builtinPkg.types()) {
            ObjectNode row = NF.objectNode();
            row.put("identifier", ct.identifier().format());
            row.put("name", ct.name());
            if (ct.description() != null) {
                row.put("description", ct.description());
            }
            row.put("category", "内置");
            row.put("has_draft", false);
            row.put("deprecated", false);
            row.put("outdated", false);
            arr.add(row);
        }
        return root;
    }

    private static void verifySingleTypeDetail(
            String caseId,
            String ident,
            TreeMap<Integer, ObjectNode> verMap,
            DraftInAfter draftInfo,
            boolean expectDraftSelected,
            Integer expectVersionSelected,
            ObjectNode rawAfterEntry,
            Map<String, TreeMap<Integer, ObjectNode>> finalizedByType,
            Map<String, Integer> latestVerByType,
            Map<String, DraftInAfter> openDraftByType,
            ArrayNode expectedDependentsFin,
            ArrayNode expectedDependentsDrafts,
            JsonNode actual,
            List<String> failures
    ) throws Exception {
        if (!actual.isObject()) {
            failures.add(caseId + " GET /types/detail(" + ident + ") 返回不是对象: " + actual);
            return;
        }
        ObjectNode actualCopy = ((ObjectNode) actual).deepCopy();

        // 核对已定稿版本 selected.finalized_at 格式并归一化以便确定性全量比较
        if (!expectDraftSelected) {
            JsonNode selNode = actualCopy.path("selected");
            String finAt = selNode.path("finalized_at").asText(null);
            if (!isValidStoredDateTimeText(finAt)) {
                failures.add(caseId + " GET /types/detail(" + ident + "@" + expectVersionSelected
                        + ") selected.finalized_at 格式非法: " + finAt);
            }
            if (selNode.isObject()) {
                ((ObjectNode) selNode).put("finalized_at", "<CHECKED_DATETIME>");
            }
            if (actualCopy.has("check_result")) {
                failures.add(caseId + " 已定稿版本详情不应包含 check_result: " + actual);
            }
        } else {
            if (!actualCopy.has("check_result")) {
                failures.add(caseId + " 草稿详情缺少 check_result: " + actual);
            }
            // check_result 在第 3 步做跨草稿与预演的专门核对，此处剥离后对其余全部字段做严格同构比较
            actualCopy.remove("check_result");
        }

        ObjectNode expected = NF.objectNode();
        expected.put("identifier", ident);
        expected.put("category", verMap != null ? "已定稿" : "只有草稿");
        if (verMap != null) {
            expected.put("latest_version", verMap.lastKey());
        }
        ArrayNode verNums = expected.putArray("versions");
        if (verMap != null) {
            for (Integer v : verMap.keySet()) {
                verNums.add(v);
            }
        }
        if (draftInfo != null) {
            ObjectNode dMeta = NF.objectNode();
            dMeta.put("design", draftInfo.designName());
            if (!draftInfo.cascadeCauses().isEmpty()) {
                ArrayNode cArr = dMeta.putArray("cascade_causes");
                draftInfo.cascadeCauses().forEach(cArr::add);
            }
            expected.set("draft", dMeta);
        }

        ObjectNode expectedSelected = NF.objectNode();
        if (expectDraftSelected) {
            expectedSelected.put("kind", "草稿");
            expectedSelected.put("design", draftInfo.designName());
            if (!draftInfo.cascadeCauses().isEmpty()) {
                ArrayNode cArr = expectedSelected.putArray("cascade_causes");
                draftInfo.cascadeCauses().forEach(cArr::add);
            }
        } else {
            expectedSelected.put("kind", "已定稿");
            expectedSelected.put("version", expectVersionSelected);
            expectedSelected.put("finalized_at", "<CHECKED_DATETIME>");
            expectedSelected.put("upgrade_reason", rawAfterEntry.get("upgrade_reason").textValue());
            if (rawAfterEntry.has("causes")) {
                expectedSelected.set("causes", rawAfterEntry.get("causes").deepCopy());
            }
            expectedSelected.put("deprecated", rawAfterEntry.path("deprecated").asBoolean(false));
            expectedSelected.put("outdated", hasOutdatedRefInJsonEntry(rawAfterEntry, latestVerByType));
        }
        expected.set("selected", expectedSelected);

        ObjectNode expectedDef = stripFinalizedAuditFields(rawAfterEntry);
        expected.set("definition", expectedDef);
        if (expectDraftSelected) {
            expected.put("canonical_text", CanonicalJsonPrinter.printJsonNode(expectedDef));
        }

        Map<String, String> fieldNames = new LinkedHashMap<>();
        for (JsonNode f : expectedDef.get("fields")) {
            fieldNames.putIfAbsent(f.get("identifier").textValue(), f.get("name").textValue());
        }
        try {
            String disp = TemplateParser.display(expectedDef.get("sentence").textValue(), fieldNames);
            expected.put("sentence_display", disp);
        } catch (SyntaxException ex) {
            expected.put("sentence_display_error", ex.code().name());
        }

        String currentOpenDesignName = expectDraftSelected ? draftInfo.designName() : null;
        expected.set("dependencies", computeExpectedDependencies(
                expectedDef,
                currentOpenDesignName,
                finalizedByType,
                latestVerByType,
                openDraftByType
        ));

        ObjectNode expectedDependents = NF.objectNode();
        expectedDependents.set("finalized", expectedDependentsFin.deepCopy());
        expectedDependents.set("drafts", expectedDependentsDrafts.deepCopy());
        expected.set("dependents", expectedDependents);

        if (!JsonResultComparator.equalsStrict(expected, actualCopy)) {
            String targetLabel = expectDraftSelected ? (ident + "#draft") : (ident + "@" + expectVersionSelected);
            failures.add(caseId + " GET /types/detail(" + targetLabel + ") 与从 after 独立扫描结果不一致:\n期望: "
                    + JsonResultComparator.formatJson(expected)
                    + "\n实际: " + JsonResultComparator.formatJson(actualCopy));
        }
    }

    private static ObjectNode stripFinalizedAuditFields(ObjectNode raw) {
        ObjectNode copy = raw.deepCopy();
        copy.remove("version");
        copy.remove("upgrade_reason");
        copy.remove("causes");
        copy.remove("deprecated");
        return copy;
    }

    private static ArrayNode computeExpectedDependencies(
            ObjectNode defJson,
            String sourceOpenDesignName,
            Map<String, TreeMap<Integer, ObjectNode>> finalizedByType,
            Map<String, Integer> latestVerByType,
            Map<String, DraftInAfter> openDraftByType
    ) {
        TreeSet<WrittenStaticRef> refs = new TreeSet<>(scanStaticRefsFromEntryJson(defJson));
        ArrayNode arr = NF.arrayNode();
        for (WrittenStaticRef ref : refs) {
            ObjectNode item = NF.objectNode();
            item.put("target", ref.format());
            item.put("identifier", ref.identifier());

            Integer latestVer = latestVerByType.get(ref.identifier());
            DraftInAfter targetDraft = openDraftByType.get(ref.identifier());

            if (ref.version() != null) {
                item.put("version", ref.version());
                ObjectNode targetVerObj = finalizedByType.get(ref.identifier()).get(ref.version());
                item.put("name", targetVerObj.get("name").textValue());
                item.put("latest_version", latestVer);
                item.put("outdated", ref.version() < latestVer);
                item.put("exists", true);
                item.put("has_draft", targetDraft != null);
            } else {
                boolean exists = latestVer != null || targetDraft != null;
                String displayName = null;
                if (targetDraft != null && Objects.equals(targetDraft.designName(), sourceOpenDesignName)) {
                    displayName = targetDraft.entry().get("name").textValue();
                } else if (latestVer != null) {
                    displayName = finalizedByType.get(ref.identifier()).get(latestVer).get("name").textValue();
                } else if (targetDraft != null) {
                    displayName = targetDraft.entry().get("name").textValue();
                }
                if (displayName != null) {
                    item.put("name", displayName);
                }
                if (latestVer != null) {
                    item.put("latest_version", latestVer);
                }
                item.put("outdated", false);
                item.put("exists", exists);
                item.put("has_draft", targetDraft != null);
            }
            arr.add(item);
        }
        return arr;
    }

    private static ArrayNode computeExpectedFinalizedDependents(
            String targetIdent,
            Map<String, TreeMap<Integer, ObjectNode>> finalizedByType,
            Map<String, Integer> latestVerByType
    ) {
        ArrayNode arr = NF.arrayNode();
        Integer targetLatest = latestVerByType.get(targetIdent);
        if (targetLatest == null) {
            return arr;
        }
        for (Map.Entry<String, TreeMap<Integer, ObjectNode>> e : finalizedByType.entrySet()) {
            String upperIdent = e.getKey();
            int upperLatestVer = e.getValue().lastKey();
            ObjectNode upperLatestObj = e.getValue().get(upperLatestVer);
            Integer minRefVer = null;
            for (WrittenStaticRef ref : scanStaticRefsFromEntryJson(upperLatestObj)) {
                if (targetIdent.equals(ref.identifier()) && ref.version() != null) {
                    minRefVer = minRefVer == null ? ref.version() : Math.min(minRefVer, ref.version());
                }
            }
            if (minRefVer != null) {
                ObjectNode item = NF.objectNode();
                item.put("identifier", upperIdent);
                item.put("name", upperLatestObj.get("name").textValue());
                item.put("latest_version", upperLatestVer);
                item.put("referenced_version", minRefVer);
                item.put("outdated", minRefVer < targetLatest);
                arr.add(item);
            }
        }
        return arr;
    }

    private static ArrayNode computeExpectedDraftDependents(
            String targetIdent,
            Map<String, DraftInAfter> openDraftByType
    ) {
        ArrayNode arr = NF.arrayNode();
        for (Map.Entry<String, DraftInAfter> e : openDraftByType.entrySet()) {
            String draftIdent = e.getKey();
            DraftInAfter draft = e.getValue();
            boolean referencesTarget = false;
            for (WrittenStaticRef ref : scanStaticRefsFromEntryJson(draft.entry())) {
                if (targetIdent.equals(ref.identifier())) {
                    referencesTarget = true;
                    break;
                }
            }
            if (referencesTarget) {
                ObjectNode item = NF.objectNode();
                item.put("identifier", draftIdent);
                item.put("name", draft.entry().get("name").textValue());
                item.put("design", draft.designName());
                arr.add(item);
            }
        }
        return arr;
    }

    private static boolean hasOutdatedRefInJsonEntry(ObjectNode entryJson, Map<String, Integer> latestVerByType) {
        for (WrittenStaticRef ref : scanStaticRefsFromEntryJson(entryJson)) {
            if (ref.version() != null) {
                Integer latest = latestVerByType.get(ref.identifier());
                if (latest != null && ref.version() < latest) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 直接扫描单条定义 JSON（{@code params[*].type}、{@code fields[*].type}、表达式形式的
     * {@code type_checks}/{@code field_checks}），不调用任何产品依赖提取器或数据库查询。
     */
    private static Set<WrittenStaticRef> scanStaticRefsFromEntryJson(ObjectNode entry) {
        Set<WrittenStaticRef> out = new LinkedHashSet<>();
        if (entry.has("params")) {
            for (JsonNode p : entry.get("params")) {
                parseStaticTypeStringIfStatic(p.get("type").textValue(), out);
            }
        }
        if (entry.has("fields")) {
            for (JsonNode f : entry.get("fields")) {
                if (f.has("type")) {
                    parseStaticTypeStringIfStatic(f.get("type").textValue(), out);
                }
                if (f.has("field_checks")) {
                    for (JsonNode fc : f.get("field_checks")) {
                        if ("表达式".equals(fc.get("form").textValue())) {
                            scanExprAstForStaticTypeLiterals(fc.get("content").textValue(), out);
                        }
                    }
                }
            }
        }
        if (entry.has("type_checks")) {
            for (JsonNode tc : entry.get("type_checks")) {
                if ("表达式".equals(tc.get("form").textValue())) {
                    scanExprAstForStaticTypeLiterals(tc.get("content").textValue(), out);
                }
            }
        }
        return out;
    }

    private static void parseStaticTypeStringIfStatic(String raw, Set<WrittenStaticRef> sink) {
        if (raw == null || !raw.startsWith("def/") || raw.startsWith("def/core/")) {
            return;
        }
        int at = raw.indexOf('@');
        if (at < 0) {
            sink.add(new WrittenStaticRef(raw, null));
        } else {
            sink.add(new WrittenStaticRef(raw.substring(0, at), Integer.parseInt(raw.substring(at + 1))));
        }
    }

    private static void scanExprAstForStaticTypeLiterals(String exprText, Set<WrittenStaticRef> sink) {
        ExprNode ast;
        try {
            ast = ExpressionParser.parse(exprText);
        } catch (SyntaxException ex) {
            return;
        }
        walkAst(ast, sink);
    }

    private static void walkAst(ExprNode node, Set<WrittenStaticRef> sink) {
        switch (node) {
            case ExprNode.BinaryCondition bc -> {
                collectValueNode(bc.left(), sink);
                collectValueNode(bc.right(), sink);
            }
            case ExprNode.EmptyCondition ignored -> {
            }
            case ExprNode.NotExpr ne -> walkAst(ne.operand(), sink);
            case ExprNode.GroupExpr ge -> walkAst(ge.inner(), sink);
            case ExprNode.AndExpr ae -> ae.operands().forEach(sub -> walkAst(sub, sink));
            case ExprNode.OrExpr oe -> oe.operands().forEach(sub -> walkAst(sub, sink));
        }
    }

    private static void collectValueNode(ValueNode v, Set<WrittenStaticRef> sink) {
        if (v instanceof ValueNode.TypeValue tv && tv.type() instanceof StaticTypeRef s) {
            sink.add(new WrittenStaticRef(s.name(), s.version()));
        }
    }

    /** 辅助：把内置复合类型模型转为规范 JSON 供专项断言使用。 */
    public static String builtinCompositeToJson(CompositeTypeDef def) {
        return TypePackageWriter.writeTypeEntry(def);
    }
}
