package me.mzj.baton.lang.library.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.TypeDependencies;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.LibrarySnapshotReader;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.library.DesignLibrary;
import me.mzj.baton.lang.library.DesignView;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.FinalizedEntryWriter;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.ModelFormatException;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按用例或手动试验的 {@code state} 预置类型库（docs/tests/README.md 三、6“前置状态核对”）。
 * <p>
 * 已定稿版本、已放弃设计和级联原因靠五种操作造不出来，所以预置直接写库表，写法复用 2.2 的存入（同一份映射）。
 * 状态不合规时抛 {@link StateRejectedException}。预置之后从库读出完整状态，与由输入规范化得到的状态逐项比对，
 * 不一致说明表映射有缺陷，抛 {@link IllegalStateException}（不是状态不合规）。
 */
public final class LibraryStateSeeder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final Set<String> STATE_KEYS = Set.of("finalized", "designs");
    private static final Set<String> DESIGN_KEYS = Set.of("name", "description", "status", "types", "cascade_causes");

    private LibraryStateSeeder() {
    }

    /**
     * 预置并自检，返回预置后的完整状态（即操作前状态）。{@code state} 为 {@code null} 表示空库。
     */
    public static JsonNode seed(DataSource dataSource, JsonNode state) {
        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            try {
                return seedInTransaction(catalog, conn, state);
            } catch (DbStorageException ex) {
                throw new StateRejectedException("state 无法存入类型库（" + ex.code() + "）: " + ex.getMessage(), ex);
            } catch (SQLException ex) {
                if (DbConstraintClassifier.extractConstraintName(ex).isPresent()) {
                    throw new StateRejectedException("state 违反数据库约束: " + ex.getMessage(), ex);
                }
                throw ex;
            }
        });
        ObjectNode actual = JdbcTransactions.read(dataSource,
                conn -> LibraryStateExporter.export(LibrarySnapshotReader.read(conn)));
        if (!expected.equals(actual)) {
            throw new IllegalStateException("预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual);
        }
        return actual;
    }

    private static ObjectNode seedInTransaction(
            JdbcTypeCatalog catalog,
            java.sql.Connection conn,
            JsonNode state
    ) throws SQLException {
        ObjectNode expected = NF.objectNode();
        ArrayNode expectedFinalized = expected.putArray("finalized");
        ArrayNode expectedDesigns = expected.putArray("designs");
        if (state == null) {
            return expected;
        }
        if (!state.isObject()) {
            throw reject("state 必须是对象");
        }
        for (Iterator<String> it = state.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!STATE_KEYS.contains(key)) {
                throw reject("state 含未知键: " + key);
            }
        }
        JsonNode finalizedNode = state.get("finalized");
        if (finalizedNode != null && !finalizedNode.isArray()) {
            throw reject("state.finalized 必须是数组");
        }
        JsonNode designsNode = state.get("designs");
        if (designsNode != null && !designsNode.isArray()) {
            throw reject("state.designs 必须是数组");
        }

        // ---- 已定稿版本：按数组顺序逐条存入 ----
        String languageVersion = LanguageVersion.CURRENT.format();
        Map<String, Integer> nextVersion = new HashMap<>();
        Map<String, FinalizedEntrySpec> latest = new HashMap<>();
        Set<String> finalizedKeys = new HashSet<>();
        List<FinalizedEntrySpec> storedSpecs = new ArrayList<>();
        if (finalizedNode != null) {
            for (JsonNode elem : finalizedNode) {
                if (!elem.isObject()) {
                    throw reject("state.finalized 的元素必须是对象");
                }
                FinalizedEntrySpec spec;
                try {
                    spec = FinalizedEntryReader.readEntry(CanonicalJsonPrinter.printJsonNode(elem), false);
                } catch (ModelFormatException ex) {
                    throw reject("state.finalized 条目格式不合法（" + ex.code() + "）: " + ex.getMessage());
                }
                String fullName = spec.entry().fullName();
                int version = spec.entry().version();
                int expectedVersion = nextVersion.getOrDefault(fullName, 1);
                if (version != expectedVersion) {
                    throw reject("state.finalized 版本号须从 1 连续递增：" + fullName + "@" + version
                            + "（期望 @" + expectedVersion + "）");
                }
                if (FinalizedEntryReader.UPGRADE_CASCADE.equals(spec.upgradeReason())) {
                    Set<String> causeTypes = new HashSet<>();
                    for (StaticTypeRef cause : spec.causes()) {
                        if (!finalizedKeys.contains(cause.format())) {
                            throw reject("state.finalized 的 causes 版本须排在前面: " + cause.format());
                        }
                        if (!causeTypes.add(cause.name())) {
                            throw reject("state.finalized 的 causes 下层类型重复: " + cause.format());
                        }
                    }
                }
                catalog.storeFinalizedEntries(conn, List.of(spec), languageVersion);
                nextVersion.put(fullName, version + 1);
                latest.put(fullName, spec);
                finalizedKeys.add(fullName + "@" + version);
                storedSpecs.add(spec);
            }
        }
        rejectLatestVersionCycle(latest);
        storedSpecs.sort(Comparator.comparing((FinalizedEntrySpec s) -> s.entry().fullName())
                .thenComparingInt(s -> s.entry().version()));
        for (FinalizedEntrySpec spec : storedSpecs) {
            expectedFinalized.add(parseJson(FinalizedEntryWriter.writeEntry(spec)));
        }

        // ---- 设计与草稿 ----
        expected.set("designs", seedDesignsInTransaction(conn, designsNode, nextVersion, finalizedKeys,
                languageVersion));
        return expected;
    }

    /**
     * 在已落入全部 {@code state.finalized} 的同一写事务内校验并预置 {@code state.designs}，返回规范化设计数组快照。
     * 供第 4 层类型库状态预置与第 5 层链接阶段状态预置同源共用。
     */
    public static ArrayNode seedDesignsInTransaction(
            java.sql.Connection conn,
            JsonNode designsNode,
            Map<String, Integer> nextVersion,
            Set<String> finalizedKeys,
            String languageVersion
    ) throws SQLException {
        ArrayNode expectedDesigns = NF.arrayNode();
        if (designsNode == null) {
            return expectedDesigns;
        }
        if (!designsNode.isArray()) {
            throw reject("state.designs 必须是数组");
        }
        Set<String> designNames = new HashSet<>();
        Set<String> draftTypes = new HashSet<>();
        for (JsonNode design : designsNode) {
            expectedDesigns.add(seedDesign(conn, design, designNames, draftTypes, nextVersion, finalizedKeys,
                    languageVersion));
        }
        return expectedDesigns;
    }

    private static ObjectNode seedDesign(
            java.sql.Connection conn,
            JsonNode design,
            Set<String> designNames,
            Set<String> draftTypes,
            Map<String, Integer> nextVersion,
            Set<String> finalizedKeys,
            String languageVersion
    ) throws SQLException {
        if (!design.isObject() || !design.has("name")) {
            throw reject("state.designs 元素必须是带 name 的对象: " + design);
        }
        for (Iterator<String> it = design.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!DESIGN_KEYS.contains(key)) {
                throw reject("state.designs 含未知键: " + key);
            }
        }
        if (!design.get("name").isTextual() || (design.has("description") && !design.get("description").isTextual())) {
            throw reject("state.designs 的名称或说明必须是字符串");
        }
        String name = design.get("name").textValue();
        String description = design.has("description") ? design.get("description").textValue() : null;
        try {
            ObjectNode header = NF.objectNode();
            header.put("name", name);
            if (description != null) {
                header.put("description", description);
            }
            LibraryInputReader.readCreateDesign(CanonicalJsonPrinter.printJsonNode(header));
        } catch (ModelFormatException ex) {
            throw reject("state.designs 名称或说明不合文本规则: " + name);
        }
        if (!designNames.add(name)) {
            throw reject("state.designs 设计重名: " + name);
        }
        JsonNode statusNode = design.get("status");
        if (statusNode != null && !statusNode.isTextual()) {
            throw reject("state.designs 状态必须是字符串: " + name);
        }
        String statusLabel = statusNode == null ? DesignView.STATUS_OPEN : statusNode.textValue();
        String statusCode = switch (statusLabel) {
            case DesignView.STATUS_OPEN -> DbCodes.DESIGN_OPEN;
            case DesignView.STATUS_FINALIZED -> DbCodes.DESIGN_FINALIZED;
            case DesignView.STATUS_ABANDONED -> DbCodes.DESIGN_ABANDONED;
            default -> throw reject("state.designs 状态非法: " + statusLabel);
        };
        boolean open = DbCodes.DESIGN_OPEN.equals(statusCode);
        if (!open && (design.has("types") || design.has("cascade_causes"))) {
            throw reject("已定稿或已放弃的设计不能含草稿: " + name);
        }

        ObjectNode expected = NF.objectNode();
        expected.put("name", name);
        if (description != null) {
            expected.put("description", description);
        }
        expected.put("status", statusLabel);

        JsonNode typesNode = design.get("types");
        if (typesNode != null && !typesNode.isArray()) {
            throw reject("state.designs.types 必须是数组: " + name);
        }
        List<CompositeTypeDef> drafts = new ArrayList<>();
        if (typesNode != null) {
            for (JsonNode t : typesNode) {
                CompositeTypeDef def;
                try {
                    def = LibraryInputReader.readDraftEntry(CanonicalJsonPrinter.printJsonNode(t));
                } catch (ModelFormatException ex) {
                    throw reject("state.designs 草稿不合法：" + name + "（" + ex.code() + "）: " + ex.getMessage());
                }
                if (!draftTypes.add(def.identifier().format())) {
                    throw reject("state.designs 同一类型存在两份草稿: " + def.identifier().format());
                }
                drafts.add(def);
            }
        }
        Map<String, List<StaticTypeRef>> causes = readCascadeCauses(design, name, drafts, nextVersion, finalizedKeys);

        DraftTableOps.insertDesign(conn, name, description, statusCode);
        int seq = 0;
        ArrayNode expectedTypes = NF.arrayNode();
        ObjectNode expectedCauses = NF.objectNode();
        for (CompositeTypeDef def : drafts) {
            seq++;
            String fullName = def.identifier().format();
            DraftTableOps.checkDraftReferences(conn, def);
            List<StaticTypeRef> draftCauses = causes.getOrDefault(fullName, List.of());
            DraftTableOps.insertDraft(conn, name, seq, def, languageVersion, draftCauses);
            expectedTypes.add(LibraryStateExporter.entryJson(def));
            if (!draftCauses.isEmpty()) {
                ArrayNode list = expectedCauses.putArray(fullName);
                for (StaticTypeRef cause : draftCauses) {
                    list.add(cause.format());
                }
            }
        }
        if (open && !expectedTypes.isEmpty()) {
            expected.set("types", expectedTypes);
        }
        if (open && !expectedCauses.isEmpty()) {
            expected.set("cascade_causes", expectedCauses);
        }
        return expected;
    }

    /**
     * 级联原因：只有“级联：”开头的设计可带；键是本设计的草稿，且该类型已有定稿版本；
     * 值是非空数组，元素是库中存在的带版本类型，下层类型不重复；按下层类型全名排序记录。
     */
    private static Map<String, List<StaticTypeRef>> readCascadeCauses(
            JsonNode design,
            String name,
            List<CompositeTypeDef> drafts,
            Map<String, Integer> nextVersion,
            Set<String> finalizedKeys
    ) {
        Map<String, List<StaticTypeRef>> out = new LinkedHashMap<>();
        JsonNode node = design.get("cascade_causes");
        if (node == null) {
            return out;
        }
        if (!name.startsWith(DesignLibrary.RESERVED_DESIGN_PREFIX)) {
            throw reject("非级联设计不能带 cascade_causes: " + name);
        }
        if (!node.isObject() || node.isEmpty()) {
            throw reject("cascade_causes 必须是非空对象: " + name);
        }
        Set<String> draftNames = new HashSet<>();
        for (CompositeTypeDef def : drafts) {
            draftNames.add(def.identifier().format());
        }
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            String type = e.getKey();
            if (!draftNames.contains(type)) {
                throw reject("cascade_causes 的键不是该设计的草稿: " + type);
            }
            if (!nextVersion.containsKey(type)) {
                throw reject("cascade_causes 的草稿类型在库中没有已定稿版本: " + type);
            }
            JsonNode list = e.getValue();
            if (!list.isArray() || list.isEmpty()) {
                throw reject("cascade_causes[" + type + "] 必须是非空数组");
            }
            Set<String> seenTypes = new HashSet<>();
            List<StaticTypeRef> causes = new ArrayList<>();
            for (JsonNode c : list) {
                StaticTypeRef ref = parseVersionedStatic(c, type);
                if (!finalizedKeys.contains(ref.format())) {
                    throw reject("cascade_causes[" + type + "] 指向不存在的版本: " + ref.format());
                }
                if (!seenTypes.add(ref.name())) {
                    throw reject("cascade_causes[" + type + "] 原因类型重复: " + ref.format());
                }
                causes.add(ref);
            }
            causes.sort(Comparator.comparing(StaticTypeRef::name));
            out.put(type, List.copyOf(causes));
        }
        return out;
    }

    private static StaticTypeRef parseVersionedStatic(JsonNode node, String type) {
        if (!node.isTextual()) {
            throw reject("cascade_causes[" + type + "] 原因写法非法: " + node);
        }
        TypeRef ref;
        try {
            ref = TypeRef.parse(node.textValue());
        } catch (LexException ex) {
            throw reject("cascade_causes[" + type + "] 原因写法非法: " + node.textValue());
        }
        if (ref instanceof StaticTypeRef s && s.version() != null) {
            return s;
        }
        throw reject("cascade_causes[" + type + "] 原因写法非法: " + node.textValue());
    }

    /**
     * 各类型最新已定稿版本之间不能成环：沿用类型依赖提取（参数类型、字段类型、校验表达式里的类型字面量），只看名称。
     */
    public static void rejectLatestVersionCycle(Map<String, FinalizedEntrySpec> latest) {
        Map<String, Set<String>> deps = new HashMap<>();
        for (Map.Entry<String, FinalizedEntrySpec> e : latest.entrySet()) {
            Set<String> out = new HashSet<>();
            for (TypeDependencies.TypeUsage usage : TypeDependencies.extractReferencedTypes(
                    e.getValue().entry().definition(), "")) {
                if (usage.typeRef() instanceof StaticTypeRef s && latest.containsKey(s.name())) {
                    out.add(s.name());
                }
            }
            deps.put(e.getKey(), out);
        }
        Set<String> done = new HashSet<>();
        Set<String> onPath = new HashSet<>();
        for (String start : deps.keySet()) {
            visit(start, deps, done, onPath);
        }
    }

    private static void visit(String node, Map<String, Set<String>> deps, Set<String> done, Set<String> onPath) {
        if (done.contains(node)) {
            return;
        }
        if (!onPath.add(node)) {
            throw reject("state.finalized 已定稿类型之间存在循环依赖: " + node);
        }
        for (String next : deps.get(node)) {
            visit(next, deps, done, onPath);
        }
        onPath.remove(node);
        done.add(node);
    }

    private static JsonNode parseJson(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("规范写出的 JSON 无法解析: " + ex.getMessage(), ex);
        }
    }

    private static StateRejectedException reject(String message) {
        return new StateRejectedException(message);
    }
}
