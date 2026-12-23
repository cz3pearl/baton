package me.mzj.baton.lang.inst.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.inst.ValueSourceSnapshot;
import me.mzj.baton.lang.inst.VoidSubtreeResult;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.src.state.SrcStateExporter;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 步骤 4.2 实例与字段提取结果阶段的统一规范状态导出器与响应 JSON 序列化器（{@code docs/tests/README.md} 三、8（三）（四）（六））：
 * <ul>
 *   <li>顶层固定规范键序 {@code ["library", "allocated_ids", "executions", "material_docs", "instances"]}；</li>
 *   <li>{@code instances} 按 {@code run_instance.id ASC} 导出全部 {@code node_kind = 'COMPOSITE'} 的实例（不导出时间戳列）；</li>
 *   <li>集中维护 {@code InstanceSnapshot}、{@code FieldStateSnapshot}、{@code ExtractionResultSnapshot}、{@code ValueSourceSnapshot}
 *       以及 {@code VoidSubtreeResult} 的精确固定字段插入顺序。</li>
 * </ul>
 */
public final class InstStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private InstStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = SrcStateExporter.emptyState();
        root.putArray("instances");
        return root;
    }

    public static ObjectNode read(DataSource dataSource) {
        return JdbcTransactions.read(dataSource, InstStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = SrcStateExporter.export(conn);
        ArrayNode instances = NF.arrayNode();
        List<InstanceSnapshot> snapshots = InstRuntimeService.queryAllCompositeSnapshotsOrdered(conn);
        for (InstanceSnapshot snap : snapshots) {
            instances.add(toInstanceJson(snap));
        }
        root.set("instances", instances);
        return root;
    }

    public static ObjectNode toInstanceJson(InstanceSnapshot snap) {
        Objects.requireNonNull(snap, "snap");
        ObjectNode out = NF.objectNode();
        out.put("instance_id", snap.instanceId());
        out.put("execution_id", snap.executionId());
        out.put("position", snap.position());
        out.put("node_kind", snap.nodeKind().code());
        out.put("type_kind", snap.typeKind().code());
        out.put("type", snap.type());
        if (snap.parentInstanceId() != null) {
            out.put("parent_instance_id", snap.parentInstanceId());
            out.put("parent_field", snap.parentField());
        }
        if (snap.itemSeq() != null) {
            out.put("item_seq", snap.itemSeq());
        }
        out.put("status", snap.status().label());
        out.put("voided", snap.voided());
        if (snap.voided()) {
            out.put("void_reason", snap.voidReason());
            if (snap.voidedBy() != null) {
                out.put("voided_by", snap.voidedBy());
            }
        }

        ArrayNode matsArr = NF.arrayNode();
        for (InstanceMaterialEntry mat : snap.materials()) {
            ObjectNode mNode = NF.objectNode();
            mNode.put("position", mat.position());
            mNode.put("source", mat.source().label());
            matsArr.add(mNode);
        }
        out.set("materials", matsArr);

        ArrayNode fieldsArr = NF.arrayNode();
        for (FieldStateSnapshot fSnap : snap.fields()) {
            fieldsArr.add(toFieldJson(fSnap));
        }
        out.set("fields", fieldsArr);
        return out;
    }

    public static ObjectNode toVoidSubtreeJson(VoidSubtreeResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        ArrayNode idsArr = NF.arrayNode();
        for (String id : result.voidedIds()) {
            idsArr.add(id);
        }
        out.set("voided_ids", idsArr);
        out.set("root_voided", toInstanceJson(result.rootVoided()));
        return out;
    }

    private static ObjectNode toFieldJson(FieldStateSnapshot fSnap) {
        ObjectNode fo = NF.objectNode();
        fo.put("field", fSnap.field());
        fo.put("quantity", fSnap.quantity().label());
        fo.put("status", fSnap.status().label());
        if (fSnap.blockedByProblem() != null) {
            fo.put("blocked_by_problem", fSnap.blockedByProblem());
        }
        if (fSnap.providedBy() != null) {
            fo.put("provided_by", fSnap.providedBy());
        }
        if (fSnap.provideWhen() != null) {
            fo.put("provide_when", fSnap.provideWhen());
        }
        if (fSnap.quantity() == Quantity.LIST) {
            ArrayNode itemsArr = NF.arrayNode();
            for (ExtractionResultSnapshot item : fSnap.items()) {
                itemsArr.add(toExtractionJson(item, true));
            }
            fo.set("items", itemsArr);
        } else if (fSnap.result() != null) {
            fo.set("result", toExtractionJson(fSnap.result(), false));
        }
        return fo;
    }

    private static ObjectNode toExtractionJson(ExtractionResultSnapshot er, boolean isList) {
        ObjectNode out = NF.objectNode();
        if (isList) {
            out.put("item_seq", er.itemSeq());
            out.put("item_id", er.itemId());
            out.put("item_position", er.itemPosition());
        }
        ValueKind vk = er.valueKind();
        out.put("value_kind", vk.label());
        if (vk == ValueKind.LITERAL) {
            out.put("value", er.literalValue());
        } else if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
            out.put("child_instance_id", er.childInstanceId());
        } else if (vk == ValueKind.REF) {
            out.put("ref_position", er.refPosition());
            out.put("ref_target_id", er.refTargetId());
        }
        out.set("source", toSourceJson(er.source()));
        out.put("status", er.status().label());
        if (er.blockedByProblem() != null) {
            out.put("blocked_by_problem", er.blockedByProblem());
        }
        if (er.providedBy() != null) {
            out.put("provided_by", er.providedBy());
        }
        if (er.provideWhen() != null) {
            out.put("provide_when", er.provideWhen());
        }
        return out;
    }

    private static ObjectNode toSourceJson(ValueSourceSnapshot src) {
        ObjectNode out = NF.objectNode();
        out.put("kind", src.kind().label());
        if (src.kind() == ValueSourceKind.INFERENCE) {
            ArrayNode bpsArr = NF.arrayNode();
            for (String bp : src.basisPositions()) {
                bpsArr.add(bp);
            }
            out.set("basis_positions", bpsArr);
        }
        ArrayNode matsArr = NF.arrayNode();
        for (String mp : src.materials()) {
            matsArr.add(mp);
        }
        out.set("materials", matsArr);
        return out;
    }
}
