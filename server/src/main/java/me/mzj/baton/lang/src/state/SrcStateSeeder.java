package me.mzj.baton.lang.src.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.src.MaterialDocRecord;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 4.1 {@code src.*} 前置状态 {@code state} 联合校验与单事务原子预置器（{@code docs/tests/README.md} 三、8（一）（四））：
 * <ul>
 *   <li>{@code !stateKeyPresent} 时免开写事务，但仍执行 {@link SrcStateExporter#read(DataSource)} 并与
 *       {@link SrcStateExporter#emptyState()} 做值相等及规范键序逐字节核对（脏数据源有残留行抛 {@link IllegalStateException}）；</li>
 *   <li>{@code stateKeyPresent} 时核对顶层键严格属于 {@code {"finalized", "designs", "allocated_ids", "executions", "material_docs"}}
 *       （拒绝 {@code corrupted_finalized} 与未知键），在单次 {@link JdbcTransactions#write} 事务内复用
 *       {@link LinkStateSeeder#seedBaseInTransaction} 并校验落库 {@code material_docs}；</li>
 *   <li>任何前置违规、存储或列宽/约束冲突统一包装为 {@link StateRejectedException} 触发整事务回滚零残留，
 *       提交后与 {@link SrcStateExporter#read(DataSource)} 做双重往返一致性自检。</li>
 * </ul>
 */
public final class SrcStateSeeder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final List<String> BASE_LINK_KEYS = List.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions"
    );

    private static final Set<String> ALLOWED_STATE_KEYS = Set.of(
            "finalized",
            "designs",
            "allocated_ids",
            "executions",
            "material_docs"
    );

    private static final Set<String> ALLOWED_DOC_KEYS = Set.of(
            "execution_id",
            "doc",
            "doc_no",
            "source",
            "content",
            "replaces_doc"
    );

    private static final List<String> REQUIRED_DOC_KEYS = List.of(
            "execution_id",
            "doc",
            "source",
            "content"
    );

    private SrcStateSeeder() {
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        if (!stateKeyPresent) {
            ObjectNode expected = SrcStateExporter.emptyState();
            ObjectNode actual = SrcStateExporter.read(dataSource);
            if (!expected.equals(actual)
                    || !CanonicalJsonPrinter.printJsonNode(expected)
                            .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
                throw new IllegalStateException(
                        "素材阶段未携带前置 state 时数据库存在未清理残留数据：期望 " + expected + "，实际 " + actual
                );
            }
            return actual;
        }

        validateTopLevelState(state);

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedBaseInTransaction(catalog, conn, state, true, capability);
        });

        ObjectNode actual = SrcStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "素材阶段预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
            );
        }
        return actual;
    }

    public static ObjectNode seedBaseInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        try {
            return seedInTransaction(catalog, conn, state, stateKeyPresent, capability);
        } catch (DbStorageException ex) {
            throw new StateRejectedException("state 无法存入数据库（" + ex.code() + "）: " + ex.getMessage(), ex);
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)
                    || DbConstraintClassifier.extractConstraintName(ex).isPresent()) {
                throw new StateRejectedException("state 违反数据库约束: " + ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    private static void validateTopLevelState(JsonNode state) {
        if (state == null || state.isNull() || !state.isObject()) {
            throw reject("state 给出时必须是 JSON 对象，不能为 null 或其他类型");
        }
        for (Iterator<String> it = state.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ALLOWED_STATE_KEYS.contains(key)) {
                throw reject("state 含未知或不允许的键: " + key);
            }
        }
        if (state.has("material_docs")) {
            JsonNode docsNode = state.get("material_docs");
            if (docsNode == null || docsNode.isNull() || !docsNode.isArray()) {
                throw reject("state.material_docs 必须是数组");
            }
        }
    }

    private static ObjectNode seedInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) throws SQLException {
        if (!stateKeyPresent) {
            return SrcStateExporter.emptyState();
        }
        validateTopLevelState(state);

        ObjectNode baseState = NF.objectNode();
        for (String key : BASE_LINK_KEYS) {
            if (state.has(key)) {
                baseState.set(key, state.get(key));
            }
        }

        ObjectNode expectedRoot = LinkStateSeeder.seedBaseInTransaction(
                catalog,
                conn,
                baseState,
                true,
                capability
        );

        Map<String, Long> execRowIdByIdent = new LinkedHashMap<>();
        Map<String, List<SeededDoc>> docsByExec = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT id, ident FROM run_execution ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long rowId = rs.getLong(1);
                String ident = rs.getString(2);
                execRowIdByIdent.put(ident, rowId);
                docsByExec.put(ident, new ArrayList<>());
            }
        }

        JsonNode rawDocs = state.get("material_docs");
        if (rawDocs != null) {
            if (!rawDocs.isArray()) {
                throw reject("state.material_docs 必须是数组");
            }
            String insertSql = """
                    INSERT INTO run_material_doc (
                        execution_id, doc_no, source_kind, content, char_count, replaces_doc_id
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """;
            try (PreparedStatement ps = conn.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
                for (int idx = 0; idx < rawDocs.size(); idx++) {
                    JsonNode rd = rawDocs.get(idx);
                    String where = "state.material_docs[" + idx + "]";
                    if (rd == null || !rd.isObject() || rd.isEmpty()) {
                        throw reject(where + " 必须是非空对象");
                    }
                    for (Map.Entry<String, JsonNode> prop : rd.properties()) {
                        if (prop.getValue() == null || prop.getValue().isNull()) {
                            throw reject(where + "." + prop.getKey() + " 不能为 null");
                        }
                    }
                    for (Iterator<String> it = rd.fieldNames(); it.hasNext(); ) {
                        String key = it.next();
                        if (!ALLOWED_DOC_KEYS.contains(key)) {
                            throw reject(where + " 含未知键: " + key);
                        }
                    }
                    for (String reqKey : REQUIRED_DOC_KEYS) {
                        if (!rd.has(reqKey)) {
                            throw reject(where + " 缺少必填键: " + reqKey);
                        }
                    }

                    JsonNode eidNode = rd.get("execution_id");
                    if (!eidNode.isTextual()) {
                        throw reject(where + ".execution_id 必须是字符串");
                    }
                    String eid = eidNode.textValue();
                    Long execRowId = execRowIdByIdent.get(eid);
                    List<SeededDoc> docsOfExec = docsByExec.get(eid);
                    if (execRowId == null || docsOfExec == null) {
                        throw reject(where + ".execution_id 在 state.executions 中不存在: " + eid);
                    }

                    JsonNode docNode = rd.get("doc");
                    if (!docNode.isTextual()) {
                        throw reject(where + ".doc 必须是字符串");
                    }
                    int docNo = parseWholeDocNoOrReject(docNode.textValue(), where + ".doc");

                    if (rd.has("doc_no")) {
                        JsonNode dnoNode = rd.get("doc_no");
                        if (!dnoNode.isNumber()
                                || !dnoNode.isIntegralNumber()
                                || dnoNode.isFloatingPointNumber()
                                || !dnoNode.canConvertToInt()
                                || dnoNode.intValue() != docNo) {
                            throw reject(where + ".doc_no 必须与 doc (src/d" + docNo + ") 的序号一致");
                        }
                    }

                    int expectedNo = docsOfExec.size() + 1;
                    if (docNo != expectedNo) {
                        throw reject(where + ".doc 同一执行 (" + eid + ") 下文档序号必须从 1 开始连续递增，期望 src/d"
                                + expectedNo + "，实际 src/d" + docNo);
                    }

                    JsonNode srcNode = rd.get("source");
                    if (!srcNode.isTextual()) {
                        throw reject(where + ".source 必须是字符串");
                    }
                    MaterialSourceKind sourceKind = MaterialSourceKind.tryFromLabel(srcNode.textValue())
                            .orElseThrow(() -> reject(where + ".source 取值不合法: " + srcNode.textValue()));

                    JsonNode contentNode = rd.get("content");
                    if (!contentNode.isTextual()) {
                        throw reject(where + ".content 必须是字符串");
                    }
                    String content = contentNode.textValue();
                    int charCount;
                    try {
                        charCount = SrcRuntimeService.validateAndCountCodePoints(content);
                    } catch (SrcException ex) {
                        throw reject(where + ".content 不合法: " + ex.getMessage());
                    }

                    String replacesDocStr = null;
                    Long replacesDocRowId = null;
                    SeededDoc targetDoc = null;
                    if (rd.has("replaces_doc")) {
                        if (sourceKind != MaterialSourceKind.RAW_DATA) {
                            throw reject(where + ".replaces_doc 仅允许 source=='原始数据' 的文档填写");
                        }
                        JsonNode repNode = rd.get("replaces_doc");
                        if (!repNode.isTextual()) {
                            throw reject(where + ".replaces_doc 必须是字符串");
                        }
                        int repNo = parseWholeDocNoOrReject(repNode.textValue(), where + ".replaces_doc");
                        if (repNo >= docNo) {
                            throw reject(where + ".replaces_doc 必须指向本执行已存在的前序整份文档: " + repNode.textValue());
                        }
                        targetDoc = docsOfExec.get(repNo - 1);
                        if (targetDoc.source != MaterialSourceKind.RAW_DATA) {
                            throw reject(where + ".replaces_doc 被替换文档必须是 '原始数据': " + repNode.textValue());
                        }
                        if (targetDoc.replacedBy != null) {
                            throw reject(where + ".replaces_doc 同一旧文档不能被替换多次: " + repNode.textValue());
                        }
                        replacesDocStr = "src/d" + repNo;
                        replacesDocRowId = targetDoc.rowId;
                    }

                    ps.setLong(1, execRowId);
                    ps.setInt(2, docNo);
                    ps.setString(3, sourceKind.code());
                    ps.setString(4, content);
                    ps.setInt(5, charCount);
                    if (replacesDocRowId != null) {
                        ps.setLong(6, replacesDocRowId);
                    } else {
                        ps.setNull(6, Types.BIGINT);
                    }
                    ps.executeUpdate();

                    long docRowId;
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("插入预置 run_material_doc 未返回主键: " + eid + " src/d" + docNo);
                        }
                        docRowId = keys.getLong(1);
                    }

                    String canonicalDoc = "src/d" + docNo;
                    if (targetDoc != null) {
                        targetDoc.replacedBy = canonicalDoc;
                    }
                    docsOfExec.add(new SeededDoc(
                            docRowId,
                            eid,
                            canonicalDoc,
                            docNo,
                            sourceKind,
                            charCount,
                            replacesDocStr,
                            content
                    ));
                }
            }
        }

        ArrayNode expectedMaterialDocs = NF.arrayNode();
        for (List<SeededDoc> list : docsByExec.values()) {
            for (SeededDoc doc : list) {
                expectedMaterialDocs.add(SrcStateExporter.toExportedDocJson(doc.toRecord()));
            }
        }
        expectedRoot.set("material_docs", expectedMaterialDocs);
        return expectedRoot;
    }

    private static int parseWholeDocNoOrReject(String text, String fieldLabel) {
        try {
            return SrcRuntimeService.parseWholeDocNo(text);
        } catch (SrcException ex) {
            throw reject(fieldLabel + " 必须是合法整份文档位置 src/dN: " + text);
        }
    }

    private static StateRejectedException reject(String message) {
        return new StateRejectedException(message);
    }

    private static final class SeededDoc {
        private final long rowId;
        private final String executionId;
        private final String doc;
        private final int docNo;
        private final MaterialSourceKind source;
        private final int charCount;
        private final String replacesDoc;
        private String replacedBy;
        private final String content;

        private SeededDoc(
                long rowId,
                String executionId,
                String doc,
                int docNo,
                MaterialSourceKind source,
                int charCount,
                String replacesDoc,
                String content
        ) {
            this.rowId = rowId;
            this.executionId = executionId;
            this.doc = doc;
            this.docNo = docNo;
            this.source = source;
            this.charCount = charCount;
            this.replacesDoc = replacesDoc;
            this.content = content;
        }

        private MaterialDocRecord toRecord() {
            return new MaterialDocRecord(
                    executionId,
                    doc,
                    docNo,
                    source,
                    charCount,
                    replacesDoc,
                    replacedBy,
                    content
            );
        }
    }
}
