package me.mzj.baton.lang.src.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.src.MaterialDocRecord;
import me.mzj.baton.lang.src.MaterialDocSummary;
import me.mzj.baton.lang.src.MaterialReadResult;
import me.mzj.baton.lang.src.QuoteLocationResult;
import me.mzj.baton.lang.src.SrcRuntimeService;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 步骤 4.1 素材文档与步骤 4.6 原文引文机械定位的统一规范状态导出器与响应 JSON 序列化器（{@code docs/tests/README.md} 三、8（三）（四））：
 * <ul>
 *   <li>顶层固定规范键序 {@code ["library", "allocated_ids", "executions", "material_docs"]}；</li>
 *   <li>{@code material_docs} 按 {@code (run_execution.id ASC, run_material_doc.doc_no ASC)} 排列，每项固定键序为
 *       {@code ["execution_id", "doc", "doc_no", "source", "char_count", "replaces_doc"?, "replaced_by"?, "content"]}；</li>
 *   <li>集中维护 {@code src.register_doc}、{@code src.read_doc}、{@code src.list_docs}、{@code src.locate_quote} 的固定字段插入顺序。</li>
 * </ul>
 */
public final class SrcStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private SrcStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = LinkStateExporter.emptyState();
        root.putArray("material_docs");
        return root;
    }

    public static ObjectNode read(DataSource dataSource) {
        return JdbcTransactions.read(dataSource, SrcStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = LinkStateExporter.export(conn);
        ArrayNode docs = NF.arrayNode();
        List<MaterialDocRecord> records = SrcRuntimeService.queryAllMaterialDocsOrdered(conn);
        for (MaterialDocRecord doc : records) {
            docs.add(toExportedDocJson(doc));
        }
        root.set("material_docs", docs);
        return root;
    }

    public static ObjectNode toExportedDocJson(MaterialDocRecord doc) {
        Objects.requireNonNull(doc, "doc");
        ObjectNode out = NF.objectNode();
        out.put("execution_id", doc.executionId());
        out.put("doc", doc.doc());
        out.put("doc_no", doc.docNo());
        out.put("source", doc.source().label());
        out.put("char_count", doc.charCount());
        if (doc.replacesDoc() != null) {
            out.put("replaces_doc", doc.replacesDoc());
        }
        if (doc.replacedBy() != null) {
            out.put("replaced_by", doc.replacedBy());
        }
        out.put("content", doc.content());
        return out;
    }

    public static ObjectNode toRegisteredDocJson(MaterialDocRecord doc) {
        Objects.requireNonNull(doc, "doc");
        ObjectNode out = NF.objectNode();
        out.put("doc", doc.doc());
        out.put("doc_no", doc.docNo());
        out.put("execution_id", doc.executionId());
        out.put("source", doc.source().label());
        out.put("char_count", doc.charCount());
        if (doc.replacesDoc() != null) {
            out.put("replaces_doc", doc.replacesDoc());
        }
        out.put("content", doc.content());
        return out;
    }

    public static ObjectNode toListedDocJson(MaterialDocSummary doc) {
        Objects.requireNonNull(doc, "doc");
        ObjectNode out = NF.objectNode();
        out.put("doc", doc.doc());
        out.put("doc_no", doc.docNo());
        out.put("source", doc.source().label());
        out.put("char_count", doc.charCount());
        if (doc.replacesDoc() != null) {
            out.put("replaces_doc", doc.replacesDoc());
        }
        if (doc.replacedBy() != null) {
            out.put("replaced_by", doc.replacedBy());
        }
        return out;
    }

    public static ObjectNode toReadDocJson(MaterialReadResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.put("doc", result.doc());
        out.put("position", result.position());
        out.put("source", result.source().label());
        out.put("char_count", result.charCount());
        if (result.isSlice()) {
            out.put("start", result.start());
            out.put("end", result.end());
            out.put("slice_length", result.sliceLength());
        }
        if (result.replacesDoc() != null) {
            out.put("replaces_doc", result.replacesDoc());
        }
        if (result.replacedBy() != null) {
            out.put("replaced_by", result.replacedBy());
        }
        out.put("text", result.text());
        return out;
    }

    public static ObjectNode toLocatedQuoteJson(QuoteLocationResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.put("position", result.position());
        out.put("doc", result.doc());
        out.put("start", result.start());
        out.put("end", result.end());
        out.put("quote", result.quote());
        return out;
    }
}
