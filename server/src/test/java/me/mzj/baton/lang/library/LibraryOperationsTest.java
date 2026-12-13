package me.mzj.baton.lang.library;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseGroupFile.CaseItem;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.CaseRunner.CaseRunResult;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.library.state.LibraryStateExpectation;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.LibraryInputReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 设计与草稿（计划 2.3）的底座单元测试：预置状态的不合规识别、后状态核对能抓到错误、
 * 已定稿版本按（类型全名，版本号）比较、数据库层兜底的回滚。用例级验收见 {@code TC-V-DRAFT}。
 */
class LibraryOperationsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String LOW_V1 = """
            {"identifier":"def/a/low","version":1,"upgrade_reason":"自身修改","name":"低","sentence":"{x}。",
             "fields":[{"identifier":"x","name":"x名","quantity":"必填","type":"def/core/text","description":"说明"}]}""";
    private static final String HIGH_V1_ON_LOW_V1 = """
            {"identifier":"def/a/high","version":1,"upgrade_reason":"自身修改","name":"高","sentence":"{l}。",
             "fields":[{"identifier":"l","name":"l名","quantity":"必填","type":"def/a/low@1","description":"说明"}]}""";
    private static final String DRAFT_A = """
            {"identifier":"def/a/draft","name":"草","sentence":"{x}。",
             "fields":[{"identifier":"x","name":"x名","quantity":"必填","type":"def/core/text","description":"说明"}]}""";

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static CapabilityRegistry registry() {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder);
        return builder.build();
    }

    // ==================== 前置 state 不合规 ====================

    static Stream<Arguments> rejectedStates() {
        String lowV1 = LOW_V1.replace("\n", "");
        String draft = DRAFT_A.replace("\n", "");
        String lowV2Cascade = lowV1.replace("\"version\":1", "\"version\":2")
                .replace("\"upgrade_reason\":\"自身修改\"", "\"upgrade_reason\":\"级联\",\"causes\":[\"def/a/low@1\"]");
        String duplicateField = draft.replace("\"fields\":[{", "\"fields\":[{\"identifier\":\"x\","
                + "\"name\":\"重\",\"quantity\":\"必填\",\"type\":\"def/core/text\",\"description\":\"d\"},{");
        return Stream.of(
                Arguments.of("{\"x\":1}", "未知键"),
                Arguments.of("{\"finalized\":{}}", "必须是数组"),
                Arguments.of("{\"designs\":{}}", "必须是数组"),
                Arguments.of("{\"finalized\":[" + lowV1.replace("\"version\":1", "\"version\":2") + "]}",
                        "版本号须从 1 连续"),
                Arguments.of("{\"finalized\":[" + lowV1 + "," + lowV1 + "]}", "版本号须从 1 连续"),
                Arguments.of("{\"finalized\":[" + HIGH_V1_ON_LOW_V1.replace("\n", "") + "]}", "REFERENCE_UNRESOLVED"),
                Arguments.of("{\"finalized\":[" + lowV1.replace("def/core/text", "def/a/other") + "]}",
                        "REFERENCE_UNRESOLVED"),
                Arguments.of("{\"finalized\":[" + lowV1.replace("def/core/text", "def/a/low@1") + "]}",
                        "REFERENCE_UNRESOLVED"),
                Arguments.of("{\"finalized\":[" + lowV1.replace("def/core/text", "def/a/low") + "]}",
                        "REFERENCE_UNRESOLVED"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\"},{\"name\":\"甲\"}]}", "设计重名"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\",\"status\":\"未知\"}]}", "状态非法"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\",\"status\":\"已放弃\",\"types\":[" + draft + "]}]}",
                        "不能含草稿"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\",\"cascade_causes\":{\"def/a/draft\":[\"def/a/low@1\"]},"
                        + "\"types\":[" + draft + "]}]}", "非级联设计"),
                Arguments.of("{\"finalized\":[" + lowV1 + "],\"designs\":[{\"name\":\"级联：甲\","
                        + "\"cascade_causes\":{\"def/a/nothere\":[\"def/a/low@1\"]}}]}", "不是该设计的草稿"),
                Arguments.of("{\"finalized\":[" + lowV1 + "," + lowV2Cascade + "],\"designs\":[{\"name\":\"级联：甲\","
                        + "\"types\":[" + draft.replace("def/a/draft", "def/a/low") + "],"
                        + "\"cascade_causes\":{\"def/a/low\":[\"def/a/low@9\"]}}]}", "指向不存在的版本"),
                Arguments.of("{\"finalized\":[" + lowV1 + "],\"designs\":[{\"name\":\"级联：甲\","
                        + "\"types\":[" + draft.replace("def/a/draft", "def/a/low") + "],"
                        + "\"cascade_causes\":{\"def/a/low\":[\"def/a/low@1\",\"def/a/low@1\"]}}]}",
                        "原因类型重复"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\",\"types\":[" + draft + "]},"
                        + "{\"name\":\"乙\",\"types\":[" + draft + "]}]}", "两份草稿"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\",\"types\":["
                        + draft.replace("def/core/text", "def/a/low@1") + "]}]}", "REFERENCE_UNRESOLVED"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\",\"types\":[" + duplicateField + "]}]}",
                        "STORAGE_CONFLICT"),
                Arguments.of("{\"designs\":[{\"name\":\"" + "设".repeat(129) + "\"}]}",
                        "STORAGE_CONFLICT"),
                Arguments.of("{\"designs\":[{\"name\":\"甲\",\"types\":["
                        + draft.replace("\"name\":\"草\"", "\"name\":\"" + "草".repeat(129) + "\"") + "]}]}",
                        "STORAGE_CONFLICT")
        );
    }

    @ParameterizedTest
    @MethodSource("rejectedStates")
    void invalidPresetStateIsRejectedAsInvalidInputNotAsCaseResult(String stateText, String reason) throws Exception {
        ObjectNode input = (ObjectNode) json("{\"name\":\"新设计\"}");
        input.set("state", json(stateText));
        CallContext ctx = registry().newCallContext();
        assertThatThrownBy(() -> ctx.call(LibraryCapabilities.CREATE_DESIGN, input))
                .as(stateText)
                .isInstanceOf(CapabilityInputException.class)
                .hasMessageContaining("前置 state 不合规")
                .hasMessageContaining(reason);
    }

    @Test
    void finalizedTypesWithCycleBetweenLatestVersionsAreRejected() throws Exception {
        String aOnB = LOW_V1.replace("\n", "").replace("def/core/text", "def/a/b@1");
        String bOnA = LOW_V1.replace("\n", "").replace("def/a/low", "def/a/b").replace("def/core/text", "def/a/low@1");
        // 历史版本先成 v1（互不引用），再各出 v2 互相引用：最新版本之间成环
        String lowV2OnB = aOnB.replace("\"version\":1", "\"version\":2");
        String bV1 = LOW_V1.replace("\n", "").replace("def/a/low", "def/a/b");
        String bV2OnLow = bOnA.replace("\"version\":1", "\"version\":2");
        String state = "{\"finalized\":[" + LOW_V1.replace("\n", "") + "," + bV1 + ","
                + lowV2OnB + "," + bV2OnLow + "]}";
        try (var session = H2SandboxDatabase.open(true)) {
            assertThatThrownBy(() -> LibraryStateSeeder.seed(session.dataSource(), json(state)))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("循环依赖");
        }
    }

    // ==================== 已定稿版本按（类型全名，版本号）比较 ====================

    @Test
    void finalizedAreComparedByNameAndVersionNotByWriteOrder() throws Exception {
        // 写入顺序：def/z/zed@1、def/a/alpha@1、def/a/alpha@2（库中 type_version.id 顺序与名称顺序相反）
        String zed = LOW_V1.replace("\n", "").replace("def/a/low", "def/z/zed");
        String alpha = LOW_V1.replace("\n", "").replace("def/a/low", "def/a/alpha");
        String alpha2 = alpha.replace("\"version\":1", "\"version\":2");
        ObjectNode input = (ObjectNode) json("{\"name\":\"新设计\"}");
        input.set("state", json("{\"finalized\":[" + zed + "," + alpha + "," + alpha2 + "]}"));

        JsonNode expectResp = json("{\"ok\":{\"design\":{\"name\":\"新设计\",\"status\":\"进行中\"}}}");
        CaseItem item = new CaseItem("T-SORT", LibraryCapabilities.CREATE_DESIGN, List.of(), "排序",
                input, expectResp);
        CaseRunner runner = new CaseRunner(registry());
        CaseRunResult result = runner.runCase(item);
        assertThat(result.passed()).as(String.valueOf(result.failureReason())).isTrue();

        CallContext ctx = registry().newCallContext();
        ctx.call(LibraryCapabilities.CREATE_DESIGN, input);
        JsonNode states = ctx.attachments().get(LibraryCapabilities.STATE_ATTACHMENT);
        JsonNode before = states.get("before");
        JsonNode after = states.get("after");
        List<String> order = new java.util.ArrayList<>();
        before.get("finalized").forEach(e -> order.add(e.get("identifier").textValue() + "@" + e.get("version").asInt()));
        assertThat(order).containsExactly("def/a/alpha@1", "def/a/alpha@2", "def/z/zed@1");

        // 直接验证比较器本身：两边 finalized 排列顺序不同（一边按写入顺序 zed@1, alpha@2, alpha@1，另一边按名称版本号顺序），仍比对一致
        ObjectNode unsortedBefore = (ObjectNode) before.deepCopy();
        unsortedBefore.set("finalized", json("[" + zed + "," + alpha2 + "," + alpha + "]"));
        assertThat(LibraryStateExpectation.verify(
                LibraryCapabilities.CREATE_DESIGN, input, expectResp, unsortedBefore, after)).isEmpty();
    }

    // ==================== abandon_design 与 delete_draft 输入约定 ====================

    @Test
    void abandonDesignAndDeleteDraftFollowReferenceInputRules() {
        CapabilityRegistry reg = registry();

        // abandon_design：缺 design 或非字符串 -> DESIGN_NOT_FOUND（不报 FORMAT_*）；多余键 -> CapabilityInputException
        for (String raw : List.of("{}", "{\"design\":null}", "{\"design\":123}", "{\"design\":[]}")) {
            JsonNode out = reg.newCallContext().call(LibraryCapabilities.ABANDON_DESIGN, json(raw));
            assertThat(out).isEqualTo(json("{\"error\":\"DESIGN_NOT_FOUND\"}"));
        }
        assertThatThrownBy(() -> reg.newCallContext().call(
                LibraryCapabilities.ABANDON_DESIGN, json("{\"design\":\"甲\",\"identifier\":\"def/a/x\"}")))
                .isInstanceOf(CapabilityInputException.class);

        // delete_draft：缺 identifier 或非字符串 -> TYPE_INVALID；identifier 合法但缺 design 或非字符串 -> DESIGN_NOT_FOUND；多余键 -> CapabilityInputException
        for (String raw : List.of("{\"design\":\"甲\"}", "{\"design\":\"甲\",\"identifier\":null}",
                "{\"design\":123,\"identifier\":456}")) {
            JsonNode out = reg.newCallContext().call(LibraryCapabilities.DELETE_DRAFT, json(raw));
            assertThat(out).isEqualTo(json("{\"error\":\"TYPE_INVALID\"}"));
        }
        for (String raw : List.of("{\"identifier\":\"def/a/x\"}", "{\"design\":null,\"identifier\":\"def/a/x\"}",
                "{\"design\":123,\"identifier\":\"def/a/x\"}")) {
            JsonNode out = reg.newCallContext().call(LibraryCapabilities.DELETE_DRAFT, json(raw));
            assertThat(out).isEqualTo(json("{\"error\":\"DESIGN_NOT_FOUND\"}"));
        }
        assertThatThrownBy(() -> reg.newCallContext().call(
                LibraryCapabilities.DELETE_DRAFT, json("{\"design\":\"甲\",\"identifier\":\"def/a/x\",\"extra\":1}")))
                .isInstanceOf(CapabilityInputException.class);
    }

    // ==================== 后状态核对抓得到错误 ====================

    @Test
    void postStateVerifierCatchesWrongAfterStates() throws Exception {
        ObjectNode input = (ObjectNode) json("{\"name\":\"新设计\"}");
        input.set("state", json("{\"designs\":[{\"name\":\"旧设计\"}]}"));
        CapabilityRegistry registry = registry();
        CallContext ctx = registry.newCallContext();
        JsonNode response = ctx.call(LibraryCapabilities.CREATE_DESIGN, input);
        JsonNode states = ctx.attachments().get(LibraryCapabilities.STATE_ATTACHMENT);
        RegisteredCapability cap = registry.getRequired(LibraryCapabilities.CREATE_DESIGN);
        PostStateVerifier verifier = cap.postStateVerifier();

        assertThat(verifier.verify(input, response, ctx.attachments())).isEmpty();

        // 少了新建的设计
        ObjectNode lost = (ObjectNode) states.deepCopy();
        ((com.fasterxml.jackson.databind.node.ArrayNode) lost.get("after").get("designs")).remove(1);
        assertMismatch(verifier, input, response, lost);

        // 多出一份草稿
        ObjectNode extra = (ObjectNode) states.deepCopy();
        ((ObjectNode) extra.get("after").get("designs").get(0)).set("types",
                MAPPER.createArrayNode().add(json(DRAFT_A)));
        assertMismatch(verifier, input, response, extra);

        // 报错后状态变化
        Optional<LibraryStateExpectation.Mismatch> errorChanged = LibraryStateExpectation.verify(
                LibraryCapabilities.CREATE_DESIGN, input, json("{\"error\":\"DESIGN_NAME_EXISTS\"}"),
                states.get("before"), states.get("after"));
        assertThat(errorChanged).isPresent();
        assertThat(errorChanged.get().summary()).contains("全有或全无");
    }

    private static void assertMismatch(PostStateVerifier verifier, JsonNode input, JsonNode response, JsonNode states) {
        Map<String, JsonNode> attachments = Map.of(LibraryCapabilities.STATE_ATTACHMENT, states);
        assertThat(verifier.verify(input, response, attachments)).isPresent();
    }

    // ==================== 数据库层兜底 ====================

    @Test
    void v1RaceFallsBackToDatabaseUniqueKeyAndRollsBack() throws Exception {
        try (var session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            LibraryStateSeeder.seed(ds, json("{\"designs\":[{\"name\":\"甲\",\"types\":[" + DRAFT_A.replace("\n", "")
                    + "]},{\"name\":\"乙\"}]}"));
            JsonNode before = LibraryStateExporter.read(ds);
            // 草稿引用了一个尚未登记的 def/a/unseen_dep（写入草稿时先插 type_def 再插 type_version）
            String draftWithNewRef = DRAFT_A.replace("\n", "").replace("def/core/text", "def/a/unseen_dep");
            CompositeTypeDef second = LibraryInputReader.readDraftEntry(draftWithNewRef);

            // 1. 绕过前置状态检查直接走 DesignLibrary.insertNewDraft（连同同一事务里的旁路设计写入）：
            //    撞上 uk_type_version_unversioned 时报 DRAFT_ALREADY_EXISTS，且同一事务内已插入的设计和 type_def 一并整体回滚
            assertThatThrownBy(() -> JdbcTransactions.write(ds, conn -> {
                DraftTableOps.insertDesign(conn, "同事务旁路设计", null, me.mzj.baton.lang.db.DbCodes.DESIGN_OPEN);
                DraftTableOps.DesignRecord yi = DraftTableOps.findDesign(conn, "乙").orElseThrow();
                DesignLibrary.insertNewDraft(conn, yi, second);
                return null;
            })).isInstanceOf(LibraryException.class)
                    .extracting(ex -> ((LibraryException) ex).code())
                    .isEqualTo(LibraryErrorCode.DRAFT_ALREADY_EXISTS);
            assertThat(LibraryStateExporter.read(ds)).isEqualTo(before);
            int unseenTypeDefCount = JdbcTransactions.read(ds, conn -> {
                try (var ps = conn.prepareStatement("SELECT COUNT(*) FROM type_def WHERE full_name = ?")) {
                    ps.setString(1, "def/a/unseen_dep");
                    try (var rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getInt(1);
                    }
                }
            });
            assertThat(unseenTypeDefCount).isZero();

            // 2. 绕过前置状态检查直接走 DesignLibrary.insertOpenDesign（连同同一事务里的旁路设计写入）：
            //    撞上 uk_type_design_name 时报 DESIGN_NAME_EXISTS，且同事务前置写入一并整体回滚
            assertThatThrownBy(() -> JdbcTransactions.write(ds, conn -> {
                DraftTableOps.insertDesign(conn, "同事务旁路设计二", null, me.mzj.baton.lang.db.DbCodes.DESIGN_OPEN);
                DesignLibrary.insertOpenDesign(conn, "甲", "并发重名设计");
                return null;
            })).isInstanceOf(LibraryException.class)
                    .extracting(ex -> ((LibraryException) ex).code())
                    .isEqualTo(LibraryErrorCode.DESIGN_NAME_EXISTS);
            assertThat(LibraryStateExporter.read(ds)).isEqualTo(before);
        }
    }

    @Test
    void operationsAreTransactionalAndLeaveStateUnchangedOnFailure() throws Exception {
        try (var session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            LibraryStateSeeder.seed(ds, json("{\"designs\":[{\"name\":\"甲\",\"types\":[" + DRAFT_A.replace("\n", "")
                    + "]}]}"));
            JsonNode before = LibraryStateExporter.read(ds);
            DesignLibrary library = new DesignLibrary(ds);
            // 保存时两个字段同标识符：库表唯一键拦住，更新版本行、删除旧下属行都要回滚
            String dup = DRAFT_A.replace("\n", "").replace("\"fields\":[{",
                    "\"fields\":[{\"identifier\":\"x\",\"name\":\"改\",\"quantity\":\"必填\",\"type\":\"def/core/text\","
                            + "\"description\":\"d\"},{");
            CompositeTypeDef conflicting = LibraryInputReader.readDraftEntry(dup);
            assertThatThrownBy(() -> library.saveDraft("甲", conflicting))
                    .isInstanceOf(me.mzj.baton.lang.db.DbStorageException.class);
            assertThat(LibraryStateExporter.read(ds)).isEqualTo(before);
        }
    }
}
