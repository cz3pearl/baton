package me.mzj.baton.lang.library;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.TypePackageWriter;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 计划 2.4、2.5 定稿、级联升级与预演底座单元测试：
 * <ul>
 *   <li>{@link VersionLocker} 纯函数的 V2 改写与其余文字逐字保留；</li>
 *   <li>{@link CascadeScopeCalculator} 的拓扑排序；</li>
 *   <li>{@link JdbcTypeCatalog#onConnection} 与 {@link JdbcTypeCatalog#withoutDrafts()} 在未提交事务内的可见性与草稿隐藏；</li>
 *   <li>预演与正式定稿结果完全一致且无条件回滚、手工预置同名“级联：&lt;设计名&gt;”触发唯一键冲突时整事务回滚；</li>
 *   <li>{@code finalize}、{@code preview}、{@code deprecate}、{@code delete_version} 的输入边界约定。</li>
 * </ul>
 */
class VersionLockerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void pureFunctionLocksParamsFieldsAndExpressionTypeLiteralsWhilePreservingQuotesAndNaturalChecks() {
        String draftJson = """
                {
                  "identifier": "def/a/upper",
                  "name": "上层",
                  "params": [
                    {"identifier": "p_unver", "name": "参数一", "quantity": "可选", "type": "def/a/low"},
                    {"identifier": "p_ver", "name": "参数二", "quantity": "必填", "type": "def/a/ext@1"},
                    {"identifier": "p_core", "name": "参数三", "quantity": "必填", "type": "def/core/text"}
                  ],
                  "sentence": "{f_low}，{f_dyn}，{f_txt}。",
                  "fields": [
                    {
                      "identifier": "f_low",
                      "name": "下层字段",
                      "quantity": "必填",
                      "type": "def/a/low",
                      "arguments": [{"param": "k", "value": "\\"def/a/low\\""}],
                      "field_checks": [
                        {"scope": "本身", "form": "表达式", "content": "{f_low} 属于 def/a/low 且 ({f_txt} 不等于 \\"def/a/low\\" 或 非 {f_low} 不属于 def/a/mid)"},
                        {"scope": "本身", "form": "自然语言", "content": "必须与 def/a/low 的含义一致"}
                      ]
                    },
                    {
                      "identifier": "f_dyn",
                      "name": "动态字段",
                      "quantity": "可选",
                      "type": "{f_txt}"
                    },
                    {
                      "identifier": "f_txt",
                      "name": "文本字段",
                      "quantity": "必填",
                      "type": "def/core/text"
                    }
                  ],
                  "type_checks": [
                    {"scope": "本身", "form": "表达式", "content": "def/a/mid 不等于 def/a/low 且 {f_txt} 不等于 \\"def/a/mid\\""},
                    {"scope": "本身", "form": "自然语言", "content": "def/a/mid 与 def/a/low 满足业务关系"}
                  ]
                }
                """;
        CompositeTypeDef draft = LibraryInputReader.readDraftEntry(draftJson);
        Map<String, Integer> versionMap = Map.of(
                "def/a/low", 3,
                "def/a/mid", 1
        );

        CompositeTypeDef locked = VersionLocker.lockVersions(draft, versionMap);

        assertThat(locked.params().get(0).type()).isEqualTo(new StaticTypeRef("def/a/low", 3));
        assertThat(locked.params().get(1).type()).isEqualTo(new StaticTypeRef("def/a/ext", 1));
        assertThat(locked.fields().get(0).type()).isEqualTo(new StaticTypeRef("def/a/low", 3));
        assertThat(locked.fields().get(0).arguments().get(0).value()).isEqualTo("\"def/a/low\"");
        assertThat(locked.fields().get(0).fieldChecks().get(0).content())
                .isEqualTo("{f_low} 属于 def/a/low@3 且 ({f_txt} 不等于 \"def/a/low\" 或 非 {f_low} 不属于 def/a/mid@1)");
        assertThat(locked.fields().get(0).fieldChecks().get(1).content())
                .isEqualTo("必须与 def/a/low 的含义一致");
        assertThat(locked.typeChecks().get(0).content())
                .isEqualTo("def/a/mid@1 不等于 def/a/low@3 且 {f_txt} 不等于 \"def/a/mid\"");
        assertThat(locked.typeChecks().get(1).content())
                .isEqualTo("def/a/mid 与 def/a/low 满足业务关系");

        // 2.5 级联替换：带旧版本号的键同样可按同一纯函数替换，未命中时原样保持
        CompositeTypeDef cascaded = VersionLocker.lockVersions(locked, Map.of("def/a/ext@1", 4));
        assertThat(cascaded.params().get(1).type()).isEqualTo(new StaticTypeRef("def/a/ext", 4));
        assertThat(TypePackageWriter.writeTypeEntry(VersionLocker.lockVersions(cascaded, Map.of("def/z/none", 9))))
                .isEqualTo(TypePackageWriter.writeTypeEntry(cascaded));
    }

    @Test
    void topoSortPicksSmallestReadyIdentifierAtEachStep() {
        // def/a/a 与 def/a/c 初始就绪；def/a/a 完成后解锁 def/a/b，def/a/b 字典序小于 def/a/c，应排在 def/a/c 之前
        Map<String, Set<String>> deps = Map.of(
                "def/a/a", Set.of(),
                "def/a/b", Set.of("def/a/a"),
                "def/a/c", Set.of()
        );
        List<String> order = CascadeScopeCalculator.topoSort(List.of("def/a/c", "def/a/b", "def/a/a"), deps);
        assertThat(order).containsExactly("def/a/a", "def/a/b", "def/a/c");
    }

    @Test
    void previewMatchesFinalizeResultWithoutMutatingDatabaseState() throws Exception {
        String lowV1 = """
                {"identifier":"def/a/low","version":1,"upgrade_reason":"自身修改","name":"低","sentence":"{x}。",
                 "fields":[{"identifier":"x","name":"x名","quantity":"必填","type":"def/core/number","description":"初"}]}""";
        String upV1 = """
                {"identifier":"def/a/up","version":1,"upgrade_reason":"自身修改","name":"上","sentence":"{l}。",
                 "fields":[{"identifier":"l","name":"l名","quantity":"必填","type":"def/a/low@1"}],
                 "type_checks":[{"scope":"本身","form":"表达式","content":"{l.x} 不高于 100"}]}""";
        String lowDraftV2 = """
                {"identifier":"def/a/low","name":"低改","sentence":"{x}。",
                 "fields":[{"identifier":"x","name":"x名","quantity":"必填","type":"def/core/text","description":"改为文本"}]}""";

        try (var session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            String stateText = "{\"finalized\":[" + lowV1.replace("\n", "") + "," + upV1.replace("\n", "") + "],"
                    + "\"designs\":[{\"name\":\"升底层\",\"types\":[" + lowDraftV2.replace("\n", "") + "]}]}";
            JsonNode before = LibraryStateSeeder.seed(ds, json(stateText));

            DesignLibrary library = new DesignLibrary(ds);
            FinalizeResult previewRes = library.previewDesign("升底层");
            assertThat(previewRes.finalized()).isTrue();
            assertThat(previewRes.cascadeDesign()).isEqualTo("级联：升底层");
            // 预演无条件回滚：库状态与操作前完全相同
            assertThat(LibraryStateExporter.read(ds)).isEqualTo(before);

            FinalizeResult finalizeRes = library.finalizeDesign("升底层");
            assertThat(finalizeRes).isEqualTo(previewRes);
            JsonNode after = LibraryStateExporter.read(ds);
            assertThat(after.get("designs")).hasSize(2);
            assertThat(after.get("designs").get(1).get("name").textValue()).isEqualTo("级联：升底层");
        }
    }

    @Test
    void duplicateCascadeDesignNameInPresetStateThrowsDbAccessExceptionAndRollsBackEntireTransaction() throws Exception {
        String lowV1 = """
                {"identifier":"def/a/low","version":1,"upgrade_reason":"自身修改","name":"低","sentence":"{x}。",
                 "fields":[{"identifier":"x","name":"x名","quantity":"必填","type":"def/core/number","description":"初"}]}""";
        String upV1 = """
                {"identifier":"def/a/up","version":1,"upgrade_reason":"自身修改","name":"上","sentence":"{l}。",
                 "fields":[{"identifier":"l","name":"l名","quantity":"必填","type":"def/a/low@1"}],
                 "type_checks":[{"scope":"本身","form":"表达式","content":"{l.x} 不高于 100"}]}""";
        String lowDraftV2 = """
                {"identifier":"def/a/low","name":"低改","sentence":"{x}。",
                 "fields":[{"identifier":"x","name":"x名","quantity":"必填","type":"def/core/text","description":"改为文本"}]}""";

        try (var session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            String stateText = "{\"finalized\":[" + lowV1.replace("\n", "") + "," + upV1.replace("\n", "") + "],"
                    + "\"designs\":["
                    + "{\"name\":\"级联：升底层\",\"status\":\"已放弃\"},"
                    + "{\"name\":\"升底层\",\"types\":[" + lowDraftV2.replace("\n", "") + "]}"
                    + "]}";
            JsonNode before = LibraryStateSeeder.seed(ds, json(stateText));

            DesignLibrary library = new DesignLibrary(ds);
            assertThatThrownBy(() -> library.finalizeDesign("升底层"))
                    .isInstanceOf(DbAccessException.class);

            // uk_type_design_name 冲突使整个定稿与级联事务回滚，不翻译成业务错误码，库状态保持原样
            assertThat(LibraryStateExporter.read(ds)).isEqualTo(before);
        }
    }

    @Test
    void jdbcTypeCatalogBindsToTransactionConnectionHidesDraftsAndIsolatesOtherDesigns() throws Exception {
        String draftLow = """
                {"identifier":"def/a/low","name":"低","sentence":"{x}。",
                 "fields":[{"identifier":"x","name":"x名","quantity":"必填","type":"def/core/text","description":"说明"}]}""";
        String otherDesignDraftRefLow = """
                {"identifier":"def/a/other","name":"他","sentence":"{l}。",
                 "fields":[{"identifier":"l","name":"l名","quantity":"必填","type":"def/a/low"}]}""";

        try (var session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            LibraryStateSeeder.seed(ds, json("{\"designs\":["
                    + "{\"name\":\"甲\",\"types\":[" + draftLow.replace("\n", "") + "]},"
                    + "{\"name\":\"乙\",\"types\":[" + otherDesignDraftRefLow.replace("\n", "") + "]}"
                    + "]}"));

            // 1. 验证绑定事务连接与 withoutDrafts：同一连接可见草稿，withoutDrafts 隐藏草稿
            JdbcTransactions.read(ds, conn -> {
                JdbcTypeCatalog withDrafts = JdbcTypeCatalog.onConnection(conn);
                JdbcTypeCatalog hiddenDrafts = withDrafts.withoutDrafts();
                assertThat(withDrafts.findDraft("def/a/low", "甲")).isPresent();
                assertThat(hiddenDrafts.findDraft("def/a/low", "甲")).isEmpty();
                assertThat(hiddenDrafts.findByName("def/a/low", "甲")).isEmpty();
                return null;
            });

            // 2. 定稿设计“甲”后，另一进行中设计“乙”里对 def/a/low 的不带版本 DRAFT 引用不得被偷改成 def/a/low@1
            FinalizeResult res = new DesignLibrary(ds).finalizeDesign("甲");
            assertThat(res.finalized()).isTrue();
            JsonNode after = LibraryStateExporter.read(ds);
            String otherFieldType = after.get("designs").get(1).get("types").get(0)
                    .get("fields").get(0).get("type").textValue();
            assertThat(otherFieldType).isEqualTo("def/a/low");
        }
    }

    @Test
    void finalizePreviewDeprecateAndDeleteVersionFollowInputRules() {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder);
        CapabilityRegistry reg = builder.build();

        for (String cap : List.of(LibraryCapabilities.FINALIZE, LibraryCapabilities.PREVIEW)) {
            for (String raw : List.of("{}", "{\"design\":null}", "{\"design\":123}")) {
                assertThat(reg.newCallContext().call(cap, json(raw)))
                        .isEqualTo(json("{\"error\":\"DESIGN_NOT_FOUND\"}"));
            }
            assertThatThrownBy(() -> reg.newCallContext().call(
                    cap, json("{\"design\":\"甲\",\"extra\":1}")))
                    .isInstanceOf(CapabilityInputException.class);
        }

        for (String cap : List.of(LibraryCapabilities.DEPRECATE, LibraryCapabilities.DELETE_VERSION)) {
            for (String raw : List.of("{}", "{\"name\":null}", "{\"name\":123}")) {
                assertThat(reg.newCallContext().call(cap, json(raw)))
                        .isEqualTo(json("{\"error\":\"TYPE_INVALID\"}"));
            }
            assertThatThrownBy(() -> reg.newCallContext().call(
                    cap, json("{\"name\":\"def/a/x@1\",\"extra\":1}")))
                    .isInstanceOf(CapabilityInputException.class);
        }
    }
}
