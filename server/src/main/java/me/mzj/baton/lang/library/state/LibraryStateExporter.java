package me.mzj.baton.lang.library.state;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.LibrarySnapshotReader;
import me.mzj.baton.lang.db.LibrarySnapshotReader.DesignSnapshot;
import me.mzj.baton.lang.db.LibrarySnapshotReader.DraftSnapshot;
import me.mzj.baton.lang.db.LibrarySnapshotReader.LibrarySnapshot;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.AiPackBuilder;
import me.mzj.baton.lang.library.DesignView;
import me.mzj.baton.lang.library.ExportResult.ReferencedTypeVersion;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.FinalizedEntryWriter;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageWriter;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 把库表读出的快照写成 docs/tests/README.md 三、6 的“类型库状态”JSON：
 * {@code {"finalized": [...], "designs": [{name, description?, status, types?, cascade_causes?}]}}。
 * 已定稿版本按（类型全名，版本号）排序；设计按库中先后；设计内草稿按顺序号；级联原因值按原因行顺序。
 */
public final class LibraryStateExporter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private LibraryStateExporter() {
    }

    /** 从库中读出完整状态（不含内置类型），只读。 */
    public static ObjectNode read(DataSource dataSource) {
        return JdbcTransactions.read(dataSource, conn -> export(LibrarySnapshotReader.read(conn)));
    }

    public static ObjectNode export(LibrarySnapshot snapshot) {
        ObjectNode root = NF.objectNode();
        List<FinalizedEntrySpec> specs = new ArrayList<>(snapshot.finalized());
        specs.sort(Comparator.comparing((FinalizedEntrySpec s) -> s.entry().fullName())
                .thenComparingInt(s -> s.entry().version()));
        ArrayNode finalized = root.putArray("finalized");
        for (FinalizedEntrySpec spec : specs) {
            finalized.add(finalizedEntryJson(spec));
        }
        ArrayNode designs = root.putArray("designs");
        for (DesignSnapshot design : snapshot.designs()) {
            designs.add(exportDesign(design));
        }
        return root;
    }

    /** 设计状态码（OPEN / FINALIZED / ABANDONED）对应的中文写法。 */
    public static String statusLabel(String code) {
        return switch (code) {
            case DbCodes.DESIGN_OPEN -> DesignView.STATUS_OPEN;
            case DbCodes.DESIGN_FINALIZED -> DesignView.STATUS_FINALIZED;
            case DbCodes.DESIGN_ABANDONED -> DesignView.STATUS_ABANDONED;
            default -> throw new IllegalStateException("未知的设计状态码: " + code);
        };
    }

    /** 单份草稿或类型条目的规范 JSON。 */
    public static JsonNode entryJson(CompositeTypeDef def) {
        return parse(TypePackageWriter.writeTypeEntry(def));
    }

    /** 单条已定稿版本条目的规范 JSON（供状态导出与定稿结果写出共用）。 */
    public static JsonNode finalizedEntryJson(FinalizedEntrySpec spec) {
        return parse(FinalizedEntryWriter.writeEntry(spec));
    }

    /** 完整设计包的规范 JSON（供导出能力与 HTTP 接口响应共用）。 */
    public static JsonNode packageJson(TypePackage pkg) {
        return parse(TypePackageWriter.write(pkg));
    }

    /** 导出结果中外部类型最新定稿版本数组的规范 JSON（不含审计字段）。 */
    public static ArrayNode referencedTypesJson(List<ReferencedTypeVersion> refs) {
        return (ArrayNode) parse(AiPackBuilder.writeReferencesJson(refs));
    }

    private static ObjectNode exportDesign(DesignSnapshot design) {
        ObjectNode node = NF.objectNode();
        node.put("name", design.name());
        if (design.description() != null) {
            node.put("description", design.description());
        }
        node.put("status", statusLabel(design.status()));
        // 不论设计状态，只要库里还有草稿行就导出：已放弃、已定稿的设计不应留下草稿，留下了要让比对抓到
        if (!design.drafts().isEmpty()) {
            ArrayNode types = node.putArray("types");
            ObjectNode causes = NF.objectNode();
            for (DraftSnapshot draft : design.drafts()) {
                types.add(entryJson(draft.definition()));
                if (!draft.causes().isEmpty()) {
                    ArrayNode list = causes.putArray(draft.fullName());
                    for (StaticTypeRef cause : draft.causes()) {
                        list.add(cause.format());
                    }
                }
            }
            if (!causes.isEmpty()) {
                node.set("cascade_causes", causes);
            }
        }
        return node;
    }

    private static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("规范写出的 JSON 无法解析: " + ex.getMessage(), ex);
        }
    }
}
