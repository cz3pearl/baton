package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.workbench.BatonWorkbenchProperties;
import me.mzj.baton.workbench.WorkbenchCaseRepository;
import me.mzj.baton.workbench.WorkbenchDtos.RunNodeResponse;
import me.mzj.baton.workbench.WorkbenchDtos.TryRequest;
import me.mzj.baton.workbench.WorkbenchDtos.TryResponse;
import me.mzj.baton.workbench.WorkbenchService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证台内核单元测试：能力注册表同源元数据、假能力嵌套调用链与深拷贝隔离、并发无串扰、CaseRunner 异常捕获。
 * 测试中构造的假能力只存在于局部 CapabilityRegistry，不进入产品默认注册表。
 */
class WorkbenchCoreTest {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    @Test
    void defaultRegistryContainsSixLexCapabilitiesAndDeduplicatedCaseGroups() {
        CapabilityRegistry reg = DefaultCapabilities.registry();

        assertThat(reg.activeLayers()).containsExactly(
                CapabilityLayer.LEX,
                CapabilityLayer.SYNTAX,
                CapabilityLayer.MODEL_AND_CHECK,
                CapabilityLayer.TYPE_LIBRARY,
                CapabilityLayer.LINK,
                CapabilityLayer.RUNTIME_ATOM,
                CapabilityLayer.RUNTIME_UNIT,
                CapabilityLayer.INSTANCE_AND_STAGE
        );
        assertThat(reg.registeredCaseGroups()).containsExactly(
                "TC-NAME",
                "TC-LIT",
                "TC-EXPR",
                "TC-ARG",
                "TC-TMPL",
                "TC-MODEL",
                "TC-S-STRUCT",
                "TC-S-ARG",
                "TC-S-EXPR",
                "TC-X",
                "TC-DB",
                "TC-V-DRAFT",
                "TC-V-FINAL",
                "TC-V-CASCADE",
                "TC-V-IO",
                "TC-LINK-EXEC",
                "TC-LINK",
                "TC-PLAN",
                "TC-SRC",
                "TC-SRC-LOC",
                "TC-INST",
                "TC-EVAL",
                "TC-PROB",
                "TC-AI",
                "TC-RUN-LOOKUP",
                "TC-RUN-GUIDE",
                "TC-RUN-IMPACT",
                "TC-RUN-VAL",
                "TC-RUN-COMP",
                "TC-RUN-LIST",
                "TC-RUN-CHK",
                "TC-RUN-REGEN",
                "TC-RENDER",
                "TC-RUN-RECON",
                "TC-RUN-EXEC",
                "TC-RUN-END"
        );
        assertThat(reg.registeredCaseGroups()).hasSize(36);
        assertThat(reg.all())
                .extracting(RegisteredCapability::name)
                .containsExactly(
                        "lex.identifier",
                        "lex.type",
                        "lex.def_position",
                        "lex.instance_position",
                        "lex.material_position",
                        "lex.literal",
                        "syntax.expression",
                        "syntax.arg_value",
                        "syntax.expand_shorthand",
                        "syntax.template",
                        "syntax.template_display",
                        "model.roundtrip",
                        "model.catalog_lookup",
                        "check.design",
                        "db.roundtrip",
                        "db.lookup",
                        "library.create_design",
                        "library.abandon_design",
                        "library.create_draft",
                        "library.save_draft",
                        "library.delete_draft",
                        "library.finalize",
                        "library.preview",
                        "library.deprecate",
                        "library.delete_version",
                        "library.export",
                        "library.import_preview",
                        "library.import",
                        "link.allocate_id",
                        "link.create_execution",
                        "link.get_execution",
                        "link.void_execution",
                        "link.check",
                        "link.prepare_execution",
                        "link.get_plan",
                        "src.register_doc",
                        "src.read_doc",
                        "src.list_docs",
                        "src.update_doc",
                        "src.delete_doc",
                        "src.locate_quote",
                        "inst.create_root",
                        "inst.create_child",
                        "inst.append_material",
                        "inst.put_field",
                        "inst.complete",
                        "inst.void_subtree",
                        "inst.get",
                        "eval.expression",
                        "prob.table_config",
                        "prob.record",
                        "prob.append_step",
                        "prob.resolve",
                        "prob.get",
                        "prob.list",
                        "ai.validate_script",
                        "ai.call",
                        "ai.call_sequence",
                        "unit.value_field",
                        "unit.composite_field",
                        "unit.list_field",
                        "unit.ref_field",
                        "unit.type_check",
                        "unit.regenerate",
                        "unit.render",
                        "unit.reconstruct",
                        "unit.lookup",
                        "unit.guide_question",
                        "unit.impact_scope",
                        "run.start_skeleton",
                        "run.resume_skeleton",
                        "run.get_state",
                        "run.execute",
                        "run.resume",
                        "run.answer_local",
                        "run.mark_missing_temp",
                        "run.answer_with_impact",
                        "run.confirm_missing_temp"
                );
        assertThat(reg.all()).hasSize(78);

        // 核对第 6 层（运行原子）src.locate_quote 与三个 ai.* 能力的分层归属与元数据
        RegisteredCapability srcLocCap = reg.getRequired("src.locate_quote");
        assertThat(srcLocCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_ATOM);
        assertThat(srcLocCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(srcLocCap.caseGroups()).containsExactly("TC-SRC-LOC");
        assertThat(srcLocCap.postStateVerifier()).isNotNull();

        RegisteredCapability validateScriptCap = reg.getRequired("ai.validate_script");
        assertThat(validateScriptCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_ATOM);
        assertThat(validateScriptCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(validateScriptCap.caseGroups()).containsExactly("TC-AI");
        assertThat(validateScriptCap.postStateVerifier()).isNull();

        for (String aiCapName : List.of("ai.call", "ai.call_sequence")) {
            RegisteredCapability aiCap = reg.getRequired(aiCapName);
            assertThat(aiCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_ATOM);
            assertThat(aiCap.inputFormat()).isEqualTo(InputFormat.JSON);
            assertThat(aiCap.caseGroups()).containsExactly(
                    "TC-AI", "TC-RUN-LOOKUP", "TC-RUN-GUIDE", "TC-RUN-IMPACT"
            );
            assertThat(aiCap.postStateVerifier()).isNotNull();
        }
        assertThat(reg.byLayer(CapabilityLayer.RUNTIME_ATOM))
                .extracting(RegisteredCapability::name)
                .endsWith("ai.validate_script", "ai.call", "ai.call_sequence");

        // 核对第 7 层（运行单元）11 个 unit.* 能力的分层归属与元数据
        RegisteredCapability valFieldCap = reg.getRequired("unit.value_field");
        assertThat(valFieldCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(valFieldCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(valFieldCap.caseGroups()).containsExactly("TC-RUN-VAL");
        assertThat(valFieldCap.postStateVerifier()).isNotNull();

        RegisteredCapability compFieldCap = reg.getRequired("unit.composite_field");
        assertThat(compFieldCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(compFieldCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(compFieldCap.caseGroups()).containsExactly("TC-RUN-COMP", "TC-RUN-IMPACT");
        assertThat(compFieldCap.postStateVerifier()).isNotNull();

        RegisteredCapability listFieldCap = reg.getRequired("unit.list_field");
        assertThat(listFieldCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(listFieldCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(listFieldCap.caseGroups()).containsExactly("TC-RUN-LIST", "TC-RUN-IMPACT");
        assertThat(listFieldCap.postStateVerifier()).isNotNull();

        RegisteredCapability refFieldCap = reg.getRequired("unit.ref_field");
        assertThat(refFieldCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(refFieldCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(refFieldCap.caseGroups()).containsExactly("TC-RUN-LIST");
        assertThat(refFieldCap.postStateVerifier()).isNotNull();

        RegisteredCapability typeCheckCap = reg.getRequired("unit.type_check");
        assertThat(typeCheckCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(typeCheckCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(typeCheckCap.caseGroups()).containsExactly("TC-RUN-CHK");
        assertThat(typeCheckCap.postStateVerifier()).isNotNull();

        RegisteredCapability regenerateCap = reg.getRequired("unit.regenerate");
        assertThat(regenerateCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(regenerateCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(regenerateCap.caseGroups()).containsExactly("TC-RUN-REGEN");
        assertThat(regenerateCap.postStateVerifier()).isNotNull();

        RegisteredCapability renderCap = reg.getRequired("unit.render");
        assertThat(renderCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(renderCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(renderCap.caseGroups()).containsExactly("TC-RENDER");
        assertThat(renderCap.postStateVerifier()).isNotNull();

        RegisteredCapability reconstructCap = reg.getRequired("unit.reconstruct");
        assertThat(reconstructCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(reconstructCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(reconstructCap.caseGroups()).containsExactly("TC-RUN-RECON");
        assertThat(reconstructCap.postStateVerifier()).isNotNull();

        RegisteredCapability lookupCap = reg.getRequired("unit.lookup");
        assertThat(lookupCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(lookupCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(lookupCap.caseGroups()).containsExactly("TC-RUN-LOOKUP");
        assertThat(lookupCap.postStateVerifier()).isNotNull();

        RegisteredCapability guideQuestionCap = reg.getRequired("unit.guide_question");
        assertThat(guideQuestionCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(guideQuestionCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(guideQuestionCap.caseGroups()).containsExactly("TC-RUN-GUIDE");
        assertThat(guideQuestionCap.postStateVerifier()).isNotNull();

        RegisteredCapability impactScopeCap = reg.getRequired("unit.impact_scope");
        assertThat(impactScopeCap.layer()).isEqualTo(CapabilityLayer.RUNTIME_UNIT);
        assertThat(impactScopeCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(impactScopeCap.caseGroups()).containsExactly("TC-RUN-IMPACT");
        assertThat(impactScopeCap.postStateVerifier()).isNotNull();

        assertThat(reg.byLayer(CapabilityLayer.RUNTIME_UNIT))
                .hasSize(11)
                .extracting(RegisteredCapability::name)
                .containsExactly(
                        "unit.value_field",
                        "unit.composite_field",
                        "unit.list_field",
                        "unit.ref_field",
                        "unit.type_check",
                        "unit.regenerate",
                        "unit.render",
                        "unit.reconstruct",
                        "unit.lookup",
                        "unit.guide_question",
                        "unit.impact_scope"
                );

        // 核对第 8 层（实例与环节）九个 run.* 能力的分层归属与元数据
        for (String runCapName : List.of("run.start_skeleton", "run.resume_skeleton", "run.get_state")) {
            RegisteredCapability runCap = reg.getRequired(runCapName);
            assertThat(runCap.layer()).isEqualTo(CapabilityLayer.INSTANCE_AND_STAGE);
            assertThat(runCap.inputFormat()).isEqualTo(InputFormat.JSON);
            assertThat(runCap.caseGroups()).containsExactly("TC-RUN-EXEC");
            assertThat(runCap.postStateVerifier()).isNotNull();
        }
        for (String reconRunCapName : List.of("run.execute", "run.resume")) {
            RegisteredCapability reconRunCap = reg.getRequired(reconRunCapName);
            assertThat(reconRunCap.layer()).isEqualTo(CapabilityLayer.INSTANCE_AND_STAGE);
            assertThat(reconRunCap.inputFormat()).isEqualTo(InputFormat.JSON);
            assertThat(reconRunCap.caseGroups()).containsExactly("TC-RUN-RECON", "TC-RUN-LOOKUP", "TC-RUN-END");
            assertThat(reconRunCap.postStateVerifier()).isNotNull();
        }
        for (String guideRunCapName : List.of("run.answer_local", "run.mark_missing_temp")) {
            RegisteredCapability guideRunCap = reg.getRequired(guideRunCapName);
            assertThat(guideRunCap.layer()).isEqualTo(CapabilityLayer.INSTANCE_AND_STAGE);
            assertThat(guideRunCap.inputFormat()).isEqualTo(InputFormat.JSON);
            assertThat(guideRunCap.caseGroups()).containsExactly("TC-RUN-GUIDE", "TC-RUN-END");
            assertThat(guideRunCap.postStateVerifier()).isNotNull();
        }
        RegisteredCapability answerWithImpactCap = reg.getRequired("run.answer_with_impact");
        assertThat(answerWithImpactCap.layer()).isEqualTo(CapabilityLayer.INSTANCE_AND_STAGE);
        assertThat(answerWithImpactCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(answerWithImpactCap.caseGroups()).containsExactly("TC-RUN-IMPACT", "TC-RUN-END");
        assertThat(answerWithImpactCap.postStateVerifier()).isNotNull();

        RegisteredCapability confirmMissingTempCap = reg.getRequired("run.confirm_missing_temp");
        assertThat(confirmMissingTempCap.layer()).isEqualTo(CapabilityLayer.INSTANCE_AND_STAGE);
        assertThat(confirmMissingTempCap.inputFormat()).isEqualTo(InputFormat.JSON);
        assertThat(confirmMissingTempCap.caseGroups()).containsExactly("TC-RUN-END");
        assertThat(confirmMissingTempCap.postStateVerifier()).isNotNull();

        assertThat(reg.byLayer(CapabilityLayer.INSTANCE_AND_STAGE))
                .hasSize(9)
                .extracting(RegisteredCapability::name)
                .containsExactly(
                        "run.start_skeleton",
                        "run.resume_skeleton",
                        "run.get_state",
                        "run.execute",
                        "run.resume",
                        "run.answer_local",
                        "run.mark_missing_temp",
                        "run.answer_with_impact",
                        "run.confirm_missing_temp"
                );

        // 验证台同源按组与根节点全量回归运行 0 失败断言
        WorkbenchService wbService = new WorkbenchService(
                reg,
                new WorkbenchCaseRepository(new BatonWorkbenchProperties(), reg),
                new CaseRunner(reg)
        );
        RunNodeResponse srcLocGroupRun = wbService.runNode("group:TC-SRC-LOC");
        assertThat(srcLocGroupRun.totalCases()).isEqualTo(39);
        assertThat(srcLocGroupRun.passedCases()).isEqualTo(39);
        assertThat(srcLocGroupRun.failedCases()).isZero();
        assertThat(srcLocGroupRun.failures()).isEmpty();

        RunNodeResponse aiGroupRun = wbService.runNode("group:TC-AI");
        assertThat(aiGroupRun.totalCases()).isEqualTo(80);
        assertThat(aiGroupRun.passedCases()).isEqualTo(80);
        assertThat(aiGroupRun.failedCases()).isZero();
        assertThat(aiGroupRun.failures()).isEmpty();

        RunNodeResponse runValGroupRun = wbService.runNode("group:TC-RUN-VAL");
        assertThat(runValGroupRun.totalCases()).isEqualTo(60);
        assertThat(runValGroupRun.passedCases()).isEqualTo(60);
        assertThat(runValGroupRun.failedCases()).isZero();
        assertThat(runValGroupRun.failures()).isEmpty();

        RunNodeResponse runCompGroupRun = wbService.runNode("group:TC-RUN-COMP");
        assertThat(runCompGroupRun.totalCases()).isEqualTo(46);
        assertThat(runCompGroupRun.passedCases()).isEqualTo(46);
        assertThat(runCompGroupRun.failedCases()).isZero();
        assertThat(runCompGroupRun.failures()).isEmpty();

        RunNodeResponse runListGroupRun = wbService.runNode("group:TC-RUN-LIST");
        assertThat(runListGroupRun.totalCases()).isEqualTo(93);
        assertThat(runListGroupRun.passedCases()).isEqualTo(93);
        assertThat(runListGroupRun.failedCases()).isZero();
        assertThat(runListGroupRun.failures()).isEmpty();

        RunNodeResponse runChkGroupRun = wbService.runNode("group:TC-RUN-CHK");
        assertThat(runChkGroupRun.totalCases()).isEqualTo(50);
        assertThat(runChkGroupRun.passedCases()).isEqualTo(50);
        assertThat(runChkGroupRun.failedCases()).isZero();
        assertThat(runChkGroupRun.failures()).isEmpty();

        RunNodeResponse runRegenGroupRun = wbService.runNode("group:TC-RUN-REGEN");
        assertThat(runRegenGroupRun.totalCases()).isEqualTo(49);
        assertThat(runRegenGroupRun.passedCases()).isEqualTo(49);
        assertThat(runRegenGroupRun.failedCases()).isZero();
        assertThat(runRegenGroupRun.failures()).isEmpty();

        RunNodeResponse renderGroupRun = wbService.runNode("group:TC-RENDER");
        assertThat(renderGroupRun.totalCases()).isEqualTo(37);
        assertThat(renderGroupRun.passedCases()).isEqualTo(37);
        assertThat(renderGroupRun.failedCases()).isZero();
        assertThat(renderGroupRun.failures()).isEmpty();

        RunNodeResponse runReconGroupRun = wbService.runNode("group:TC-RUN-RECON");
        assertThat(runReconGroupRun.totalCases()).isEqualTo(86);
        assertThat(runReconGroupRun.passedCases()).isEqualTo(86);
        assertThat(runReconGroupRun.failedCases()).isZero();
        assertThat(runReconGroupRun.failures()).isEmpty();

        RunNodeResponse runExecGroupRun = wbService.runNode("group:TC-RUN-EXEC");
        assertThat(runExecGroupRun.totalCases()).isEqualTo(61);
        assertThat(runExecGroupRun.passedCases()).isEqualTo(61);
        assertThat(runExecGroupRun.failedCases()).isZero();
        assertThat(runExecGroupRun.failures()).isEmpty();

        RunNodeResponse runLookupGroupRun = wbService.runNode("group:TC-RUN-LOOKUP");
        assertThat(runLookupGroupRun.totalCases()).isEqualTo(58);
        assertThat(runLookupGroupRun.passedCases()).isEqualTo(58);
        assertThat(runLookupGroupRun.failedCases()).isZero();
        assertThat(runLookupGroupRun.failures()).isEmpty();

        RunNodeResponse runGuideGroupRun = wbService.runNode("group:TC-RUN-GUIDE");
        assertThat(runGuideGroupRun.totalCases()).isEqualTo(93);
        assertThat(runGuideGroupRun.passedCases()).isEqualTo(93);
        assertThat(runGuideGroupRun.failedCases()).isZero();
        assertThat(runGuideGroupRun.failures()).isEmpty();

        RunNodeResponse runImpactGroupRun = wbService.runNode("group:TC-RUN-IMPACT");
        assertThat(runImpactGroupRun.totalCases()).isEqualTo(77);
        assertThat(runImpactGroupRun.passedCases()).isEqualTo(77);
        assertThat(runImpactGroupRun.failedCases()).isZero();
        assertThat(runImpactGroupRun.failures()).isEmpty();

        RunNodeResponse runEndGroupRun = wbService.runNode("group:TC-RUN-END");
        assertThat(runEndGroupRun.totalCases()).isEqualTo(32);
        assertThat(runEndGroupRun.passedCases()).isEqualTo(32);
        assertThat(runEndGroupRun.failedCases()).isZero();
        assertThat(runEndGroupRun.failures()).isEmpty();

        RunNodeResponse rootRun = wbService.runNode("root");
        assertThat(rootRun.totalCases()).isEqualTo(2892);
        assertThat(rootRun.passedCases()).isEqualTo(2892);
        assertThat(rootRun.failedCases()).isZero();
        assertThat(rootRun.failures()).isEmpty();

        // 确认产品默认注册表中不含任何测试假能力
        assertThat(reg.all()).noneMatch(c -> c.name().startsWith("fake."));
        assertThatThrownBy(() -> reg.getRequired("fake.nonexistent"))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void builderRejectsDuplicateCapabilityName() {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        RegisteredCapability cap = new RegisteredCapability(
                CapabilityLayer.LEX,
                "fake.dup",
                "假能力",
                InputFormat.TEXT,
                "测试输出说明",
                List.of("TC-FAKE"),
                (in, ctx) -> in,
                null
        );
        builder.register(cap);
        assertThatThrownBy(() -> builder.register(cap))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fake.dup");
    }

    @Test
    void callContextRecordsNestedHierarchySiblingOrderAndDeepCopiesInputAndOutput() {
        ObjectNode leakedLeafOut = NF.objectNode();
        leakedLeafOut.put("ok", "leaf-v1");

        CapabilityRegistry fakeRegistry = CapabilityRegistry.builder()
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.leaf",
                        "叶子假能力",
                        InputFormat.JSON,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            // 故意在能力内部原地修改传入的 ObjectNode，检验进入前快照是否深拷贝
                            if (in instanceof ObjectNode obj) {
                                obj.put("mutatedInsideCallee", true);
                            }
                            return leakedLeafOut;
                        },
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.SYNTAX,
                        "fake.mid_a",
                        "中层甲",
                        InputFormat.JSON,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            ObjectNode subIn = NF.objectNode();
                            subIn.put("step", "from-mid-a");
                            JsonNode leafRes = ctx.call("fake.leaf", subIn);
                            // 调用返回后故意篡改 subIn 与返回对象，检验已记录的快照不被破坏
                            subIn.put("step", "tampered-after-call");
                            if (leafRes instanceof ObjectNode obj) {
                                obj.put("ok", "tampered-by-parent");
                            }
                            ObjectNode out = NF.objectNode();
                            out.put("midA", true);
                            return out;
                        },
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.SYNTAX,
                        "fake.mid_b",
                        "中层乙",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            ObjectNode out = NF.objectNode();
                            out.put("echo", in.asText());
                            return out;
                        },
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.MODEL_AND_CHECK,
                        "fake.top",
                        "顶层假能力",
                        InputFormat.JSON,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            JsonNode a = ctx.call("fake.mid_a", in);
                            JsonNode b = ctx.call("fake.mid_b", NF.textNode("second-call"));
                            ObjectNode combined = NF.objectNode();
                            combined.set("first", a);
                            combined.set("second", b);
                            return combined;
                        },
                        null
                ))
                .build();

        ObjectNode callerInput = NF.objectNode();
        callerInput.put("seed", 42);

        CallContext ctx = fakeRegistry.newCallContext();
        JsonNode result = ctx.call("fake.top", callerInput);
        // 调用结束后继续原地修改外部输入与输出引用
        callerInput.put("seed", 999);
        ((ObjectNode) result).put("postTamper", true);

        CallTraceNode root = ctx.rootTrace();
        assertThat(root).isNotNull();
        assertThat(root.capability()).isEqualTo("fake.top");
        assertThat(root.exception()).isNull();
        assertThat(root.input().get("seed").asInt()).isEqualTo(42);
        assertThat(root.output().has("postTamper")).isFalse();

        // 兄弟节点严格保持实际调用顺序：fake.mid_a 在前，fake.mid_b 在后
        assertThat(root.children())
                .extracting(CallTraceNode::capability)
                .containsExactly("fake.mid_a", "fake.mid_b");

        CallTraceNode midA = root.children().get(0);
        assertThat(midA.children()).hasSize(1);
        CallTraceNode leaf = midA.children().get(0);
        assertThat(leaf.capability()).isEqualTo("fake.leaf");
        assertThat(leaf.input().get("step").asText()).isEqualTo("from-mid-a");
        assertThat(leaf.input().has("mutatedInsideCallee")).isFalse();
        assertThat(leaf.output().get("ok").asText()).isEqualTo("leaf-v1");
    }

    @Test
    void callContextRecordsExceptionOnPropagatedAndCaughtLowerFailures() {
        CapabilityRegistry fakeRegistry = CapabilityRegistry.builder()
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.ok_sibling",
                        "正常兄弟",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> NF.objectNode().put("ok", in.asText()),
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.boom",
                        "抛异常底层",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            throw new IllegalStateException("底层模拟故障");
                        },
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.SYNTAX,
                        "fake.propagate",
                        "不捕获直抛",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            ctx.call("fake.ok_sibling", NF.textNode("before-boom"));
                            return ctx.call("fake.boom", in);
                        },
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.SYNTAX,
                        "fake.recover",
                        "捕获并降级",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            try {
                                return ctx.call("fake.boom", in);
                            } catch (IllegalStateException ex) {
                                return NF.objectNode().put("ok", "fallback");
                            }
                        },
                        null
                ))
                .build();

        // 1. 未捕获直抛：整条已发生调用链保留，抛异常路径各层均记录异常
        CallContext ctx1 = fakeRegistry.newCallContext();
        assertThatThrownBy(() -> ctx1.call("fake.propagate", NF.textNode("trigger")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("底层模拟故障");

        CallTraceNode root1 = ctx1.rootTrace();
        assertThat(root1.capability()).isEqualTo("fake.propagate");
        assertThat(root1.output()).isNull();
        assertThat(root1.exception()).isEqualTo("IllegalStateException: 底层模拟故障");
        assertThat(root1.children()).hasSize(2);
        assertThat(root1.children().get(0).capability()).isEqualTo("fake.ok_sibling");
        assertThat(root1.children().get(0).exception()).isNull();
        assertThat(root1.children().get(0).output().get("ok").asText()).isEqualTo("before-boom");
        assertThat(root1.children().get(1).capability()).isEqualTo("fake.boom");
        assertThat(root1.children().get(1).output()).isNull();
        assertThat(root1.children().get(1).exception()).isEqualTo("IllegalStateException: 底层模拟故障");

        // 2. 上层捕获降级：子节点记异常，父节点记正常输出
        CallContext ctx2 = fakeRegistry.newCallContext();
        JsonNode out2 = ctx2.call("fake.recover", NF.textNode("trigger-2"));
        assertThat(out2.get("ok").asText()).isEqualTo("fallback");
        CallTraceNode root2 = ctx2.rootTrace();
        assertThat(root2.exception()).isNull();
        assertThat(root2.output().get("ok").asText()).isEqualTo("fallback");
        assertThat(root2.children()).hasSize(1);
        assertThat(root2.children().get(0).exception()).isEqualTo("IllegalStateException: 底层模拟故障");
    }

    @Test
    void concurrentCallContextsDoNotInterfere() throws Exception {
        CapabilityRegistry fakeRegistry = CapabilityRegistry.builder()
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.child",
                        "并发子能力",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> NF.objectNode().put("val", "child:" + in.asText()),
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.SYNTAX,
                        "fake.parent",
                        "并发父能力",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            JsonNode c1 = ctx.call("fake.child", NF.textNode(in.asText() + "#1"));
                            JsonNode c2 = ctx.call("fake.child", NF.textNode(in.asText() + "#2"));
                            ObjectNode res = NF.objectNode();
                            res.put("p", c1.get("val").asText() + "|" + c2.get("val").asText());
                            return res;
                        },
                        null
                ))
                .build();

        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 240; i++) {
                final String tag = "run-" + i;
                tasks.add(() -> {
                    CallContext ctx = fakeRegistry.newCallContext();
                    JsonNode out = ctx.call("fake.parent", NF.textNode(tag));
                    assertThat(out.get("p").asText())
                            .isEqualTo("child:" + tag + "#1|child:" + tag + "#2");
                    CallTraceNode trace = ctx.rootTrace();
                    assertThat(trace.input().asText()).isEqualTo(tag);
                    assertThat(trace.children()).hasSize(2);
                    assertThat(trace.children().get(0).input().asText()).isEqualTo(tag + "#1");
                    assertThat(trace.children().get(1).input().asText()).isEqualTo(tag + "#2");
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void caseRunnerCatchesCapabilityAndRoundtripExceptionsAndContinuesBatch() {
        CapabilityRegistry reg = CapabilityRegistry.builder()
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.handler_crash",
                        "运行崩溃",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            throw new IllegalStateException("执行炸了");
                        },
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.roundtrip_crash",
                        "往返崩溃",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> NF.objectNode().set("ok", NF.objectNode().put("v", in.asText())),
                        new RoundtripCheck(
                                JsonNode::asText,
                                (in, ok) -> {
                                    throw new ArithmeticException("重生成器炸了");
                                }
                        )
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.good",
                        "正常能力",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> NF.objectNode().set("ok", NF.objectNode().put("v", in.asText())),
                        new RoundtripCheck(JsonNode::asText, (in, ok) -> ok.get("v").asText())
                ))
                .build();

        CaseRunner runner = new CaseRunner(reg);
        ObjectNode expectAbc = NF.objectNode();
        expectAbc.set("ok", NF.objectNode().put("v", "abc"));

        List<CaseGroupFile.CaseItem> batch = List.of(
                new CaseGroupFile.CaseItem("TC-FAKE-001", "fake.handler_crash", List.of("R/c1"), "能力抛异常", NF.textNode("abc"), expectAbc),
                new CaseGroupFile.CaseItem("TC-FAKE-002", "fake.roundtrip_crash", List.of("R/c2"), "往返抛异常", NF.textNode("abc"), expectAbc),
                new CaseGroupFile.CaseItem("TC-FAKE-003", "fake.unregistered", List.of("R/c3"), "未注册能力", NF.textNode("abc"), expectAbc),
                new CaseGroupFile.CaseItem("TC-FAKE-004", "fake.good", List.of("R/c4"), "后续正常用例", NF.textNode("abc"), expectAbc)
        );

        List<CaseRunner.CaseRunResult> results = batch.stream().map(runner::runCase).toList();

        assertThat(results.get(0).passed()).isFalse();
        assertThat(results.get(0).failureReason()).isEqualTo("运行异常：IllegalStateException: 执行炸了");
        assertThat(results.get(0).trace()).isNotNull();
        assertThat(results.get(0).trace().exception()).isEqualTo("IllegalStateException: 执行炸了");

        assertThat(results.get(1).passed()).isFalse();
        assertThat(results.get(1).failureReason()).isEqualTo("运行异常：ArithmeticException: 重生成器炸了");

        assertThat(results.get(2).passed()).isFalse();
        assertThat(results.get(2).failureReason()).isEqualTo("未实现的能力: fake.unregistered");

        assertThat(results.get(3).passed()).isTrue();
        assertThat(results.get(3).regeneratedText()).isEqualTo("abc");
        assertThat(results.get(3).roundtripMatched()).isTrue();
    }

    @Test
    void nestedCapabilityInputExceptionIsWrappedAsRuntimeBugWhileRootInputExceptionStaysUnwrapped() {
        CapabilityRegistry fakeRegistry = CapabilityRegistry.builder()
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "fake.low",
                        "底层文本能力",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            if (in == null || !in.isTextual()) {
                                throw new CapabilityInputException("fake.low 的输入必须是文本字符串");
                            }
                            return NF.objectNode().put("ok", in.asText());
                        },
                        null
                ))
                .register(new RegisteredCapability(
                        CapabilityLayer.SYNTAX,
                        "fake.top",
                        "上层有缺陷能力",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-FAKE"),
                        (in, ctx) -> {
                            if (in == null || !in.isTextual()) {
                                throw new CapabilityInputException("fake.top 的输入必须是文本字符串");
                            }
                            // 用户给 fake.top 传了合法文本，但 fake.top 错误地给 fake.low 传了数字 42
                            return ctx.call("fake.low", NF.numberNode(42));
                        },
                        null
                ))
                .build();

        // 1. 嵌套调用时：逃出根调用的不是 CapabilityInputException，而是包装后的 IllegalStateException（保留原 cause）
        CallContext nestedCtx = fakeRegistry.newCallContext();
        assertThatThrownBy(() -> nestedCtx.call("fake.top", NF.textNode("valid-user-text")))
                .isNotInstanceOf(CapabilityInputException.class)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("调用下层能力 fake.low 时传入的输入不合法：fake.low 的输入必须是文本字符串")
                .hasCauseInstanceOf(CapabilityInputException.class);

        // 2. 调用树中：fake.low 记录原 CapabilityInputException，fake.top 记录包装后的 IllegalStateException
        CallTraceNode rootTrace = nestedCtx.rootTrace();
        assertThat(rootTrace).isNotNull();
        assertThat(rootTrace.capability()).isEqualTo("fake.top");
        assertThat(rootTrace.exception())
                .isEqualTo("IllegalStateException: 调用下层能力 fake.low 时传入的输入不合法：fake.low 的输入必须是文本字符串");
        assertThat(rootTrace.children()).hasSize(1);
        CallTraceNode lowTrace = rootTrace.children().get(0);
        assertThat(lowTrace.capability()).isEqualTo("fake.low");
        assertThat(lowTrace.input().asInt()).isEqualTo(42);
        assertThat(lowTrace.exception())
                .isEqualTo("CapabilityInputException: fake.low 的输入必须是文本字符串");

        // 3. 根调用自己抛出的 CapabilityInputException 不包装
        CallContext rootBadInputCtx = fakeRegistry.newCallContext();
        assertThatThrownBy(() -> rootBadInputCtx.call("fake.low", NF.numberNode(42)))
                .isInstanceOf(CapabilityInputException.class)
                .hasMessage("fake.low 的输入必须是文本字符串");

        // 4. 经 WorkbenchService.tryCapability：outcome 为 RUNTIME_ERROR，绝不误判为 INVALID_INPUT
        WorkbenchService service = new WorkbenchService(
                fakeRegistry,
                new WorkbenchCaseRepository(new BatonWorkbenchProperties(), fakeRegistry),
                new CaseRunner(fakeRegistry)
        );
        TryResponse tryRes = service.tryCapability(new TryRequest("fake.top", "valid-user-text"));
        assertThat(tryRes.outcome())
                .isNotEqualTo(WorkbenchService.OUTCOME_INVALID_INPUT)
                .isEqualTo(WorkbenchService.OUTCOME_RUNTIME_ERROR);
        assertThat(tryRes.inputError()).isNull();
        assertThat(tryRes.runtimeError())
                .isEqualTo("运行异常：IllegalStateException: 调用下层能力 fake.low 时传入的输入不合法：fake.low 的输入必须是文本字符串");
        assertThat(tryRes.trace()).isNotNull();
        assertThat(tryRes.trace().exception())
                .isEqualTo("IllegalStateException: 调用下层能力 fake.low 时传入的输入不合法：fake.low 的输入必须是文本字符串");
        assertThat(tryRes.trace().children()).hasSize(1);
        assertThat(tryRes.trace().children().get(0).exception())
                .isEqualTo("CapabilityInputException: fake.low 的输入必须是文本字符串");
    }
}
