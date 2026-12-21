package me.mzj.baton.progress;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 方案第 10.1 节基线零问题测试与第 10.2 节 T5 全量 82 个单点反例测试。
 */
class DeliveryCounterexampleTest {

    @Test
    @DisplayName("Baseline: 最小基线装置全量核对 R1–R8 与 T2–T4 零问题")
    void baselineFixtureProducesZeroIssues(@TempDir Path tempRepo) throws IOException {
        DeliveryBaselineFixture.create(tempRepo);
        List<ProgressIssue> issues = DeliveryBaselineFixture.verifyBaseline(tempRepo);
        assertThat(issues).isEmpty();
    }

    // ==================== N01 – N14 (R1) ====================

    @Test
    @DisplayName("N01 [R1] 删除目录 docs/delivery/")
    void N01_deleteDeliveryDir(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> deleteDirectoryTree(root.resolve("docs/delivery")),
                "docs/delivery/", "R1", "交付说明目录 docs/delivery/ 不存在或不是目录");
    }

    @Test
    @DisplayName("N02 [R1] 将 docs/delivery 替换为同名普通文件")
    void N02_replaceDeliveryDirWithRegularFile(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> {
            Path delivery = root.resolve("docs/delivery");
            deleteDirectoryTree(delivery);
            Files.writeString(delivery, "regular-file", StandardCharsets.UTF_8);
        }, "docs/delivery/", "R1", "交付说明目录 docs/delivery/ 不存在或不是目录");
    }

    @Test
    @DisplayName("N03 [R1] 在 docs/delivery/ 下新建空子目录 extra")
    void N03_subDirectoryInsideDeliveryDir(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> Files.createDirectory(root.resolve("docs/delivery/extra")),
                "docs/delivery/extra/", "R1", "docs/delivery/ 下不允许有子目录");
    }

    @Test
    @DisplayName("N04 [R1] 在 docs/delivery/ 下新建普通文件 notes.txt")
    void N04_nonJsonFileInsideDeliveryDir(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo,
                root -> Files.writeString(root.resolve("docs/delivery/notes.txt"), "note", StandardCharsets.UTF_8),
                "docs/delivery/notes.txt", "R1", "docs/delivery/ 下只能有 *.json 普通文件");
    }

    @Test
    @DisplayName("N05 [R1] 1.1.json 末尾补半角空格至 262145 字节超上限")
    void N05_deliveryNoteExceeds256KiBByOneByte(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> {
            Path note = root.resolve("docs/delivery/1.1.json");
            byte[] orig = Files.readAllBytes(note);
            int targetLen = DeliveryNoteReader.MAX_BYTES + 1;
            byte[] oversized = Arrays.copyOf(orig, targetLen);
            Arrays.fill(oversized, orig.length, targetLen, (byte) 0x20);
            Files.write(note, oversized);
        }, "docs/delivery/1.1.json", "R1", "262145", "超过上限 262144 字节");
    }

    @Test
    @DisplayName("N06 [R1] 1.1.json 开头冠以 3 字节 UTF-8 BOM")
    void N06_deliveryNoteHasUtf8Bom(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> {
            Path note = root.resolve("docs/delivery/1.1.json");
            byte[] orig = Files.readAllBytes(note);
            byte[] withBom = new byte[orig.length + 3];
            withBom[0] = (byte) 0xEF;
            withBom[1] = (byte) 0xBB;
            withBom[2] = (byte) 0xBF;
            System.arraycopy(orig, 0, withBom, 3, orig.length);
            Files.write(note, withBom);
        }, "docs/delivery/1.1.json", "R1", "不得包含 BOM");
    }

    @Test
    @DisplayName("N07 [R1] 1.1.json 覆写为非法 UTF-8 字节序列 [0x7B, 0x22, 0xC3, 0x28]")
    void N07_deliveryNoteInvalidUtf8(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo,
                root -> Files.write(root.resolve("docs/delivery/1.1.json"),
                        new byte[]{0x7B, 0x22, (byte) 0xC3, 0x28}),
                "docs/delivery/1.1.json", "R1", "不是合法的 UTF-8 文本");
    }

    @Test
    @DisplayName("N08 [R1] 1.1.json 覆写为残缺 JSON")
    void N08_deliveryNoteTruncatedJson(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo,
                root -> Files.writeString(root.resolve("docs/delivery/1.1.json"),
                        "{\"format\": \"baton-delivery/1\"", StandardCharsets.UTF_8),
                "docs/delivery/1.1.json", "R1", "不是合法的严格 JSON");
    }

    @Test
    @DisplayName("N09 [R1] 2.1.json 的 features[0].page 含重复键 tab")
    void N09_deliveryNoteDuplicateNestedKey(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "      \"page\": {\n        \"tab\": \"alpha-tab\",\n        \"location\": \"主面板左侧列表区\"\n      },",
                "      \"page\": {\n        \"tab\": \"alpha-tab\",\n        \"tab\": \"beta-tab\",\n        \"location\": \"主面板左侧列表区\"\n      },"
        ), "docs/delivery/2.1.json", "R1", "不是合法的严格 JSON", "tab");
    }

    @Test
    @DisplayName("N10 [R1] 1.1.json 的 format 改为 baton-delivery/2")
    void N10_deliveryNoteWrongFormatValue(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.1.json"),
                "\"format\": \"baton-delivery/1\"",
                "\"format\": \"baton-delivery/2\""
        ), "docs/delivery/1.1.json", "R1", "format 必须为 \"baton-delivery/1\"，实际为 \"baton-delivery/2\"");
    }

    @Test
    @DisplayName("N11 [R1] 删除 1.1.json 顶层的 step 键")
    void N11_deliveryNoteMissingStepKey(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.1.json"),
                "  \"step\": \"1.1\",\n",
                ""
        ), "docs/delivery/1.1.json", "R1", "缺少必填字段：step");
    }

    @Test
    @DisplayName("N12 [R1] 1.4.json 的 step 值改为 2.2 与文件名不一致")
    void N12_deliveryNoteStepMismatchFileName(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.4.json"),
                "\"step\": \"1.4\"",
                "\"step\": \"2.2\""
        ), "docs/delivery/1.4.json", "R1", "文件名 1.4.json 与 step 字段 \"2.2\" 不一致");
    }

    @Test
    @DisplayName("N13 [R1] 1.1.json 的 summary 改为整数 123")
    void N13_deliveryNoteSummaryWrongType(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.1.json"),
                "\"summary\": \"实现 alpha 与 shared 两项核心能力并通过 TC-ALPHA 用例组验证\"",
                "\"summary\": 123"
        ), "docs/delivery/1.1.json", "R1", "summary 类型错误");
    }

    @Test
    @DisplayName("N14 [R1] 1.1.json 的 features[0].kind 改为 widget")
    void N14_deliveryNoteUnknownFeatureKind(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.1.json"),
                "\"kind\": \"capability\"",
                "\"kind\": \"widget\""
        ), "docs/delivery/1.1.json", "R1", "features[0].kind 取值不合法", "widget");
    }

    // ==================== N15 – N22 (R2) ====================

    @Test
    @DisplayName("N15 [R2] 删除计划文件 docs/implementation-plan-v1.md")
    void N15_missingPlanFile(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> Files.delete(root.resolve("docs/implementation-plan-v1.md")),
                "docs/", "R2", "计划读不出：docs/ 下找不到 implementation-plan-v*.md");
    }

    @Test
    @DisplayName("N16 [R2] docs/ 下新增第二份计划文件 implementation-plan-v2.md")
    void N16_multiplePlanFiles(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> Files.copy(
                root.resolve("docs/implementation-plan-v1.md"),
                root.resolve("docs/implementation-plan-v2.md")
        ), "docs/", "R2", "计划读不出：docs/ 下存在多个 implementation-plan-v*.md");
    }

    @Test
    @DisplayName("N17 [R2] 计划文件缺少第四节标题")
    void N17_planMissingSectionFour(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/implementation-plan-v1.md"),
                "## 四、各阶段步骤",
                "## 肆、各阶段步骤"
        ), "docs/implementation-plan-v1.md", "R2", "计划读不出：缺少第四节（## 四、）");
    }

    @Test
    @DisplayName("N18 [R2] 计划第四节阶段 2 表格追加不合法步骤行")
    void N18_planUnrecognizedStepRow(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/implementation-plan-v1.md"),
                "| 2.2 | 后续待办：尚未开始的后续步骤 | 待实现 | — |",
                "| 2.2 | 后续待办：尚未开始的后续步骤 | 待实现 | — |\n| bad_id | 坏步骤 | 验收 | — |"
        ), "docs/implementation-plan-v1.md", "R2", "计划读不出：", "bad_id");
    }

    @Test
    @DisplayName("N19 [R2] 从计划第四节删去步骤 1.4 行")
    void N19_stepNotInPlan(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/implementation-plan-v1.md"),
                "| 1.4 | 扩展能力并入（已并入 1.2） | 随 1.2 通过 | 一、4 |\n",
                ""
        ), "docs/delivery/1.4.json", "R2", "step \"1.4\" 不在当前计划第四节表格中");
    }

    @Test
    @DisplayName("N20 [R2] 1.3.json 的 merged_into 指向计划中不存在的 9.9")
    void N20_mergedIntoTargetNotInPlan(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.3.json"),
                "\"merged_into\": \"1.1\"",
                "\"merged_into\": \"9.9\""
        ), "docs/delivery/1.3.json", "R2", "merged_into 指向的步骤 \"9.9\" 在计划中不存在");
    }

    @Test
    @DisplayName("N21 [R2] 1.3.json 的 merged_into 指向无交付说明的 2.2")
    void N21_mergedIntoTargetMissingDeliveryNote(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.3.json"),
                "\"merged_into\": \"1.1\"",
                "\"merged_into\": \"2.2\""
        ), "docs/delivery/1.3.json", "R2", "merged_into 指向的步骤 \"2.2\" 没有交付说明");
    }

    @Test
    @DisplayName("N22 [R2] 1.3.json 的 merged_into 指向自身也带 merged_into 的 1.4")
    void N22_mergedIntoChainedTarget(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.3.json"),
                "\"merged_into\": \"1.1\"",
                "\"merged_into\": \"1.4\""
        ), "docs/delivery/1.3.json", "R2", "merged_into 指向的步骤 \"1.4\" 自身也带有 merged_into");
    }

    // ==================== N23 – N37 (R3 – R8, 含 N31b, N34b) ====================

    @Test
    @DisplayName("N23 [R3] 1.2.json 的 capabilities 追加未注册能力 stub.unregistered")
    void N23_unregisteredCapability(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"capabilities\": [\"stub.beta\"]",
                "\"capabilities\": [\"stub.beta\", \"stub.unregistered\"]"
        ), "docs/delivery/1.2.json", "R3", "功能 F1 引用了未注册的能力：stub.unregistered");
    }

    @Test
    @DisplayName("N24 [R4] 1.2.json 能力试验引用不存在的用例 TC-BETA-999")
    void N24_capabilityTryoutCaseDoesNotExist(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"case\": \"TC-BETA-001\"",
                "\"case\": \"TC-BETA-999\""
        ), "docs/delivery/1.2.json", "R4", "功能 F1 试验引用的用例不存在：TC-BETA-999");
    }

    @Test
    @DisplayName("N25 [R4] 1.1.json 能力试验引用同组但能力不属于本功能的 TC-ALPHA-003")
    void N25_capabilityTryoutCaseCapabilityNotInFeature(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.1.json"),
                "\"case\": \"TC-ALPHA-001\"",
                "\"case\": \"TC-ALPHA-003\""
        ), "docs/delivery/1.1.json", "R4",
                "试验用例 TC-ALPHA-003 的能力 \"stub.beta\" 不属于本功能的 capabilities");
    }

    @Test
    @DisplayName("N26 [R4] 1.1.json 能力试验引用同能力但所属用例组不在本说明 case_groups 的 TC-BETA-002")
    void N26_capabilityTryoutCaseGroupNotInNoteCaseGroups(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.1.json"),
                "\"case\": \"TC-ALPHA-002\"",
                "\"case\": \"TC-BETA-002\""
        ), "docs/delivery/1.1.json", "R4",
                "试验用例 TC-BETA-002 所属用例组 \"TC-BETA\" 不属于本说明的 case_groups");
    }

    @Test
    @DisplayName("N27 [R5] 1.2.json 的 case_groups 追加不存在的组 TC-MISSING")
    void N27_caseGroupNotFoundInCaseDir(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"case_groups\": [\"TC-BETA\"]",
                "\"case_groups\": [\"TC-BETA\", \"TC-MISSING\"]"
        ), "docs/delivery/1.2.json", "R5", "case_groups 中的用例组 \"TC-MISSING\" 在用例目录中不存在");
    }

    @Test
    @DisplayName("N28 [R5] 2.1.json 与 1.2.json 重复认领 TC-BETA")
    void N28_caseGroupClaimedByMultipleNotes(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"case_groups\": []",
                "\"case_groups\": [\"TC-BETA\"]"
        ), "docs/delivery/", "R5", "用例组 \"TC-BETA\" 被多份交付说明重复认领：1.2、2.1");
    }

    @Test
    @DisplayName("N29 [R6] 已注册能力集合多出无归属的 stub.orphan")
    void N29_registeredCapabilityMissingFromAllNotes(@TempDir Path tempRepo) throws IOException {
        DeliveryBaselineFixture.create(tempRepo);
        Set<String> capsWithOrphan = new LinkedHashSet<>(DeliveryBaselineFixture.BASELINE_CAPABILITIES);
        capsWithOrphan.add("stub.orphan");
        List<ProgressIssue> issues = DeliveryBaselineFixture.verifyBaseline(tempRepo, capsWithOrphan);
        assertExactOneIssue(issues, "docs/delivery/", "R6",
                "已注册能力 \"stub.orphan\" 未出现在任何交付说明的能力类功能中");
    }

    @Test
    @DisplayName("N30 [R7] 删除文档类引用的 docs/guide.md")
    void N30_documentFileMissing(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> Files.delete(root.resolve("docs/guide.md")),
                "docs/delivery/1.0.json", "R7", "功能 F1 的文件路径不存在：docs/guide.md");
    }

    @Test
    @DisplayName("N31 [R7] 1.0.json 中普通文件写为带末尾斜杠的 docs/guide.md/")
    void N31_documentPathWithTrailingSlashIsRegularFile(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.0.json"),
                "\"docs/guide.md\"",
                "\"docs/guide.md/\""
        ), "docs/delivery/1.0.json", "R7", "路径 \"docs/guide.md/\" 以 / 结尾，但实际不是目录");
    }

    @Test
    @DisplayName("N31b [R7] 1.0.json 中目录写为不带末尾斜杠的 docs/notes")
    void N31b_documentPathWithoutTrailingSlashIsDirectory(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.0.json"),
                "\"docs/notes/\"",
                "\"docs/notes\""
        ), "docs/delivery/1.0.json", "R7", "路径 \"docs/notes\" 未以 / 结尾，但实际是目录");
    }

    @Test
    @DisplayName("N32 [R5] 删除整个 server/src/test/resources/lang/ 用例目录")
    void N32_deleteCaseDirectory(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo,
                root -> deleteDirectoryTree(root.resolve("server/src/test/resources/lang")),
                "server/src/test/resources/lang/", "R5",
                "用例目录 server/src/test/resources/lang/ 不存在或不是目录");
    }

    @Test
    @DisplayName("N33 [R5] 将 server/src/test/resources/lang 替换为普通文件")
    void N33_replaceCaseDirectoryWithRegularFile(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> {
            Path caseDir = root.resolve("server/src/test/resources/lang");
            deleteDirectoryTree(caseDir);
            Files.writeString(caseDir, "not-a-dir", StandardCharsets.UTF_8);
        }, "server/src/test/resources/lang/", "R5",
                "用例目录 server/src/test/resources/lang/ 不存在或不是目录");
    }

    @Test
    @DisplayName("N34 [R5] TC-BETA.json 覆写为 7 字节残缺 JSON {broken")
    void N34_brokenCaseFileJson(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo,
                root -> Files.write(
                        root.resolve("server/src/test/resources/lang/TC-BETA.json"),
                        "{broken".getBytes(StandardCharsets.UTF_8)
                ),
                "server/src/test/resources/lang/TC-BETA.json", "R5", "用例文件读取失败或格式不合法");
    }

    @Test
    @DisplayName("N34b [R5] TC-BETA.json 的 format 改为 baton-cases/2")
    void N34b_invalidCaseFileFormatVersion(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("server/src/test/resources/lang/TC-BETA.json"),
                "\"format\": \"baton-cases/1\"",
                "\"format\": \"baton-cases/2\""
        ), "server/src/test/resources/lang/TC-BETA.json", "R5", "用例文件读取失败或格式不合法");
    }

    @Test
    @DisplayName("N35 [R5] TC-BETA.json 的 group 改为 TC-OTHER 与文件名不一致")
    void N35_caseFileGroupMismatchFileName(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("server/src/test/resources/lang/TC-BETA.json"),
                "\"group\": \"TC-BETA\"",
                "\"group\": \"TC-OTHER\""
        ), "server/src/test/resources/lang/TC-BETA.json", "R5",
                "用例文件的 group 字段 \"TC-OTHER\" 与文件名 TC-BETA.json 不一致");
    }

    @Test
    @DisplayName("N36 [R4] TC-FUTURE.json 内用例 id 与 TC-ALPHA.json 的 TC-ALPHA-001 重复")
    void N36_duplicateCaseIdAcrossFiles(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("server/src/test/resources/lang/TC-FUTURE.json"),
                "\"id\": \"TC-FUTURE-001\"",
                "\"id\": \"TC-ALPHA-001\""
        ), "server/src/test/resources/lang/TC-FUTURE.json", "R4",
                "用例编号 TC-ALPHA-001 重复（已在 server/src/test/resources/lang/TC-ALPHA.json 中出现）");
    }

    @Test
    @DisplayName("N37 [R8] TC-FUTURE.json 既未被认领也未在文档类 files 中列出")
    void N37_unclaimedAndUndocumentedCaseGroup(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.0.json"),
                "\"server/src/test/resources/lang/TC-FUTURE.json\"",
                "\"docs/guide.md\""
        ), "server/src/test/resources/lang/TC-FUTURE.json", "R8",
                "用例组 \"TC-FUTURE\" 既未被任何交付说明的 case_groups 认领，其用例文件也未出现在任何文档类功能的 files 中");
    }

    // ==================== N38 – N47 (T2 – T4) ====================

    @Test
    @DisplayName("N38 [T2] web/index.html 顶栏 nav.tab-nav 改为 nav.other-nav 导致结构认不出")
    void N38_unrecognizableTopbarHtmlStructure(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("web/index.html"),
                "<nav class=\"tab-nav\">",
                "<nav class=\"other-nav\">"
        ), "web/index.html", "T2", "web/index.html 顶栏页签结构无法识别");
    }

    @Test
    @DisplayName("N39 [T2] 2.1.json 的 page.tab 改为仅存在于子页签的 sub-only-tab")
    void N39_pageTabNotInTopbarDataTabs(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"tab\": \"alpha-tab\"",
                "\"tab\": \"sub-only-tab\""
        ), "docs/delivery/2.1.json", "T2", "page.tab \"sub-only-tab\" 不在 web/index.html 顶栏 data-tab 中");
    }

    @Test
    @DisplayName("N40 [T3] 2.1.json 接口试验的测试类不存在")
    void N40_testClassDoesNotExist(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#verifyItemsEndpoint",
                "me.mzj.baton.progress.NoSuchClass#verifyItemsEndpoint"
        ), "docs/delivery/2.1.json", "T3", "测试类不存在：me.mzj.baton.progress.NoSuchClass");
    }

    @Test
    @DisplayName("N41 [T3] 2.1.json 接口试验的测试方法不存在")
    void N41_testMethodDoesNotExist(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#verifyItemsEndpoint",
                "me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#noSuchMethod"
        ), "docs/delivery/2.1.json", "T3", "测试方法不存在");
    }

    @Test
    @DisplayName("N42 [T3] 2.1.json 接口试验指向无 @Test 的普通辅助方法")
    void N42_methodExistsButNotAnnotatedWithTest(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#verifyItemsEndpoint",
                "me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#helperNotATest"
        ), "docs/delivery/2.1.json", "T3", "指向的方法不是合法的 @Test 测试方法");
    }

    @Test
    @DisplayName("N43 [T3] 2.1.json 页面试验指向无 ui-smoke 标签的 @Test 方法")
    void N43_pageTestMethodMissingUiSmokeTag(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "me.mzj.baton.progress.DeliveryCheckStubs$ClassTaggedSmokeStub#smokeOnClass",
                "me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#verifyItemsEndpoint"
        ), "docs/delivery/2.1.json", "T3", "页面试验的测试方法未带 ui-smoke 标签");
    }

    @Test
    @DisplayName("N44 [T3] 2.1.json 页面试验指向标签仅在外围类上的内部类 @Test 方法")
    void N44_pageTestMethodUiSmokeTagOnlyOnEnclosingClass(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "me.mzj.baton.progress.DeliveryCheckStubs$ClassTaggedSmokeStub#smokeOnClass",
                "me.mzj.baton.progress.DeliveryCheckStubs$OuterTaggedHolder$InnerUntaggedStub#smokeOnlyOnEnclosing"
        ), "docs/delivery/2.1.json", "T3", "页面试验的测试方法未带 ui-smoke 标签");
    }

    @Test
    @DisplayName("N45 [T4] 2.1.json 接口路径在服务端请求映射中不存在")
    void N45_endpointPathNotFound(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"GET /api/stub/items\"",
                "\"GET /api/stub/missing\""
        ), "docs/delivery/2.1.json", "T4", "声明的接口在服务端请求映射中未找到：GET /api/stub/missing");
    }

    @Test
    @DisplayName("N46 [T4] 2.1.json 接口路径存在但 HTTP 方法不匹配")
    void N46_endpointMethodMismatch(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"GET /api/stub/items\"",
                "\"DELETE /api/stub/items\""
        ), "docs/delivery/2.1.json", "T4", "声明的接口在服务端请求映射中未找到：DELETE /api/stub/items");
    }

    @Test
    @DisplayName("N47 [T4] 2.1.json 接口仅末尾斜杠与服务端映射不同")
    void N47_endpointTrailingSlashMismatch(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"GET /api/stub/items\"",
                "\"GET /api/stub/items/\""
        ), "docs/delivery/2.1.json", "T4", "声明的接口在服务端请求映射中未找到：GET /api/stub/items/");
    }

    // ==================== N48 – N80 (R1 字段白名单、长度、条数、联动、格式与去重) ====================

    @Test
    @DisplayName("N48 [R1] 删除 1.2.json 顶层必填的 not_included 键")
    void N48_missingTopLevelNotIncluded(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                ",\n  \"not_included\": []",
                ""
        ), "docs/delivery/1.2.json", "R1", "顶层 缺少必填字段：not_included");
    }

    @Test
    @DisplayName("N49 [R1] 1.2.json 顶层包含未知字段 extra_top")
    void N49_unknownTopLevelField(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"not_included\": []",
                "\"not_included\": [],\n  \"extra_top\": \"x\""
        ), "docs/delivery/1.2.json", "R1", "顶层 包含不允许的字段：extra_top");
    }

    @Test
    @DisplayName("N50 [R1] 1.2.json 的 features[0] 包含未知字段 extra_feat")
    void N50_unknownFeatureField(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"id\": \"F1\",",
                "\"id\": \"F1\",\n      \"extra_feat\": \"x\","
        ), "docs/delivery/1.2.json", "R1", "features[0] 包含不允许的字段：extra_feat");
    }

    @Test
    @DisplayName("N51 [R1] 2.1.json 的 features[0].page 包含未知字段 extra_page")
    void N51_unknownPageField(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"location\": \"主面板左侧列表区\"",
                "\"location\": \"主面板左侧列表区\",\n        \"extra_page\": \"x\""
        ), "docs/delivery/2.1.json", "R1", "features[0].page 包含不允许的字段：extra_page");
    }

    @Test
    @DisplayName("N52 [R1] 1.2.json 的 features[0].tryouts[0] 包含未知字段 extra_tryout")
    void N52_unknownTryoutField(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"look_for\": \"返回 ok 为 true\"",
                "\"look_for\": \"返回 ok 为 true\",\n          \"extra_tryout\": \"x\""
        ), "docs/delivery/1.2.json", "R1", "features[0].tryouts[0] 包含不允许的字段：extra_tryout");
    }

    @Test
    @DisplayName("N53 [R1] capability 类功能携带跨类别专属字段 files")
    void N53_capabilityFeatureCarriesDocumentFilesField(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"capabilities\": [\"stub.beta\"],",
                "\"capabilities\": [\"stub.beta\"],\n      \"files\": [\"docs/guide.md\"],"
        ), "docs/delivery/1.2.json", "R1", "features[0] 包含不允许的字段：files");
    }

    @Test
    @DisplayName("N54 [R1] document 类功能携带禁止出现的 tryouts 字段")
    void N54_documentFeatureCarriesForbiddenTryoutsField(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.0.json"),
                "      \"files\": [\n        \"server/src/test/resources/lang/TC-FUTURE.json\"\n      ]",
                "      \"files\": [\n        \"server/src/test/resources/lang/TC-FUTURE.json\"\n      ],\n      \"tryouts\": [{\"case\": \"TC-FUTURE-001\", \"look_for\": \"返回 ok\"}]"
        ), "docs/delivery/2.0.json", "R1", "features[0] 包含不允许的字段：tryouts");
    }

    @Test
    @DisplayName("N55 [R1] 2.1.json 第二个功能 id 为 F3 未从 F1 连续编号")
    void N55_featureIdNotSequential(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"id\": \"F2\"",
                "\"id\": \"F3\""
        ), "docs/delivery/2.1.json", "R1", "features[1].id 必须为 \"F2\"，实际为 \"F3\"");
    }

    @Test
    @DisplayName("N56 [R1] 1.2.json 的 features[0].tryouts 为空数组（0 条）")
    void N56_tryoutsEmptyArray(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "      \"tryouts\": [\n        {\n          \"case\": \"TC-BETA-001\",\n          \"look_for\": \"返回 ok 为 true\"\n        }\n      ]",
                "      \"tryouts\": []"
        ), "docs/delivery/1.2.json", "R1", "features[0].tryouts 条数必须在 1–5 之间");
    }

    @Test
    @DisplayName("N57 [R1] 1.2.json 的 features[0].tryouts 为 6 条超上限")
    void N57_tryoutsSixItemsExceedsMaxFive(@TempDir Path tempRepo) throws IOException {
        String sixTryouts = IntStream.range(0, 6)
                .mapToObj(i -> "{\"case\": \"TC-BETA-001\", \"look_for\": \"返回 ok 为 true\"}")
                .collect(Collectors.joining(", "));
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "      \"tryouts\": [\n        {\n          \"case\": \"TC-BETA-001\",\n          \"look_for\": \"返回 ok 为 true\"\n        }\n      ]",
                "      \"tryouts\": [" + sixTryouts + "]"
        ), "docs/delivery/1.2.json", "R1", "features[0].tryouts 条数必须在 1–5 之间");
    }

    @Test
    @DisplayName("N58 [R1] 2.1.json 的页面试验 steps 为空数组（0 条）")
    void N58_pageTryoutStepsEmptyArray(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"steps\": [\"切换到 alpha 页签\", \"查看左侧列表\"]",
                "\"steps\": []"
        ), "docs/delivery/2.1.json", "R1", "features[0].tryouts[0].steps 条数必须在 1–8 之间");
    }

    @Test
    @DisplayName("N59 [R1] 2.1.json 的页面试验 steps 为 9 条超上限")
    void N59_pageTryoutStepsNineItemsExceedsMaxEight(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"steps\": [\"切换到 alpha 页签\", \"查看左侧列表\"]",
                "\"steps\": [\"步1\", \"步2\", \"步3\", \"步4\", \"步5\", \"步6\", \"步7\", \"步8\", \"步9\"]"
        ), "docs/delivery/2.1.json", "R1", "features[0].tryouts[0].steps 条数必须在 1–8 之间");
    }

    @Test
    @DisplayName("N60 [R1] 1.2.json 的 summary 为纯空白字符串")
    void N60_blankSummary(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"summary\": \"实现 beta 补充能力并通过 TC-BETA 用例组验证\"",
                "\"summary\": \"   \""
        ), "docs/delivery/1.2.json", "R1", "summary 不能为空白字符串");
    }

    @Test
    @DisplayName("N61 [R1] 1.2.json 的 summary 为 101 字超 100 字上限")
    void N61_summaryExceeds100CodePoints(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"summary\": \"实现 beta 补充能力并通过 TC-BETA 用例组验证\"",
                "\"summary\": \"" + "字".repeat(101) + "\""
        ), "docs/delivery/1.2.json", "R1", "summary 超过 100 字上限");
    }

    @Test
    @DisplayName("N62 [R1] 1.0.json 的 not_included[0] 为 101 字超 100 字上限")
    void N62_notIncludedItemExceeds100CodePoints(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.0.json"),
                "\"不注册核心能力（1.1）\"",
                "\"" + "字".repeat(101) + "\""
        ), "docs/delivery/1.0.json", "R1", "not_included[0] 超过 100 字上限");
    }

    @Test
    @DisplayName("N63 [R1] 1.2.json 的 features[0].title 为 31 字超 30 字上限")
    void N63_featureTitleExceeds30CodePoints(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"title\": \"补充校验能力\"",
                "\"title\": \"" + "字".repeat(31) + "\""
        ), "docs/delivery/1.2.json", "R1", "features[0].title 超过 30 字上限");
    }

    @Test
    @DisplayName("N64 [R1] 1.2.json 的 features[0].description 为 301 字超 300 字上限")
    void N64_featureDescriptionExceeds300CodePoints(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"description\": \"对输入执行 beta 补充规则检查。\"",
                "\"description\": \"" + "字".repeat(301) + "\""
        ), "docs/delivery/1.2.json", "R1", "features[0].description 超过 300 字上限");
    }

    @Test
    @DisplayName("N65 [R1] 2.1.json 的 features[0].page.location 为 61 字超 60 字上限")
    void N65_pageLocationExceeds60CodePoints(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"location\": \"主面板左侧列表区\"",
                "\"location\": \"" + "字".repeat(61) + "\""
        ), "docs/delivery/2.1.json", "R1", "features[0].page.location 超过 60 字上限");
    }

    @Test
    @DisplayName("N66 [R1] 2.1.json 的 features[0].tryouts[0].steps[0] 为 81 字超 80 字上限")
    void N66_pageStepExceeds80CodePoints(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"切换到 alpha 页签\"",
                "\"" + "字".repeat(81) + "\""
        ), "docs/delivery/2.1.json", "R1", "features[0].tryouts[0].steps[0] 超过 80 字上限");
    }

    @Test
    @DisplayName("N67 [R1] 1.2.json 的 features[0].tryouts[0].look_for 为 201 字超 200 字上限")
    void N67_lookForExceeds200CodePoints(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "\"look_for\": \"返回 ok 为 true\"",
                "\"look_for\": \"" + "字".repeat(201) + "\""
        ), "docs/delivery/1.2.json", "R1", "features[0].tryouts[0].look_for 超过 200 字上限");
    }

    @Test
    @DisplayName("N68 [R1] 带 merged_into 的 1.3.json 中 case_groups 非空")
    void N68_mergedIntoWithNonEmptyCaseGroups(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.3.json"),
                "\"case_groups\": []",
                "\"case_groups\": [\"TC-ALPHA\"]"
        ), "docs/delivery/1.3.json", "R1", "带 merged_into 时 case_groups 必须为空数组");
    }

    @Test
    @DisplayName("N69 [R1] 带 merged_into 的 1.3.json 中 features 非空")
    void N69_mergedIntoWithNonEmptyFeatures(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.3.json"),
                "\"features\": []",
                "\"features\": [{\"id\": \"F1\", \"kind\": \"document\", \"title\": \"冗余功能\", \"description\": \"并入说明不应有功能\", \"files\": [\"docs/guide.md\"]}]"
        ), "docs/delivery/1.3.json", "R1", "带 merged_into 时 features 必须为空数组");
    }

    @Test
    @DisplayName("N70 [R1] 未带 merged_into 的 1.2.json 中 features 为空数组")
    void N70_withoutMergedIntoFeaturesEmpty(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.2.json"),
                "  \"features\": [\n"
                        + "    {\n"
                        + "      \"id\": \"F1\",\n"
                        + "      \"kind\": \"capability\",\n"
                        + "      \"title\": \"补充校验能力\",\n"
                        + "      \"description\": \"对输入执行 beta 补充规则检查。\",\n"
                        + "      \"capabilities\": [\"stub.beta\"],\n"
                        + "      \"tryouts\": [\n"
                        + "        {\n"
                        + "          \"case\": \"TC-BETA-001\",\n"
                        + "          \"look_for\": \"返回 ok 为 true\"\n"
                        + "        }\n"
                        + "      ]\n"
                        + "    }\n"
                        + "  ],",
                "  \"features\": [],"
        ), "docs/delivery/1.2.json", "R1", "未带 merged_into 时 features 至少包含 1 项");
    }

    @Test
    @DisplayName("N71 [R1] 2.1.json 的 endpoints 方法 OPTIONS 不在白名单")
    void N71_endpointMethodNotInWhitelist(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"GET /api/stub/items\"",
                "\"OPTIONS /api/stub/items\""
        ), "docs/delivery/2.1.json", "R1", "features[1].endpoints[0] 方法不在白名单");
    }

    @Test
    @DisplayName("N72 [R1] 2.1.json 的 endpoints 路径未以 / 开头")
    void N72_endpointPathMissingLeadingSlash(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"GET /api/stub/items\"",
                "\"GET api/stub/items\""
        ), "docs/delivery/2.1.json", "R1", "features[1].endpoints[0] 路径未以 / 开头");
    }

    @Test
    @DisplayName("N73 [R1] 2.1.json 的 test 字段缺少 # 分隔符")
    void N73_testReferenceMissingHashSeparator(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#verifyItemsEndpoint\"",
                "\"me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub.verifyItemsEndpoint\""
        ), "docs/delivery/2.1.json", "R1", "features[1].tryouts[0].test 格式必须为 全限定类名#方法名");
    }

    @Test
    @DisplayName("N74 [R1] 2.1.json 的 test 字段类名缺少包名")
    void N74_testReferenceMissingPackageName(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.1.json"),
                "\"me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#verifyItemsEndpoint\"",
                "\"ApiPlainStub#verifyItemsEndpoint\""
        ), "docs/delivery/2.1.json", "R1", "features[1].tryouts[0].test 类名缺少包名");
    }

    @Test
    @DisplayName("N75 [R1] 2.0.json 的 files[0] 以 / 开头")
    void N75_filesPathStartsWithLeadingSlash(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.0.json"),
                "\"server/src/test/resources/lang/TC-FUTURE.json\"",
                "\"/server/src/test/resources/lang/TC-FUTURE.json\""
        ), "docs/delivery/2.0.json", "R1", "features[0].files[0] 仓库相对路径不得以 / 开头");
    }

    @Test
    @DisplayName("N76 [R1] 2.0.json 的 files[0] 含 .. 段")
    void N76_filesPathContainsDotDotSegment(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.0.json"),
                "\"server/src/test/resources/lang/TC-FUTURE.json\"",
                "\"docs/../docs/guide.md\""
        ), "docs/delivery/2.0.json", "R1", "features[0].files[0] 仓库相对路径不得含 .. 段");
    }

    @Test
    @DisplayName("N77 [R1] 2.0.json 的 files[0] 含 . 段")
    void N77_filesPathContainsSingleDotSegment(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.0.json"),
                "\"server/src/test/resources/lang/TC-FUTURE.json\"",
                "\"./docs/guide.md\""
        ), "docs/delivery/2.0.json", "R1", "features[0].files[0] 仓库相对路径不得含 . 段");
    }

    @Test
    @DisplayName("N78 [R1] 2.0.json 的 files[0] 含空路径段 //")
    void N78_filesPathContainsEmptySegment(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.0.json"),
                "\"server/src/test/resources/lang/TC-FUTURE.json\"",
                "\"docs//guide.md\""
        ), "docs/delivery/2.0.json", "R1", "features[0].files[0] 仓库相对路径不得含空路径段");
    }

    @Test
    @DisplayName("N79 [R1] 2.0.json 的 files[0] 含反斜杠")
    void N79_filesPathContainsBackslash(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/2.0.json"),
                "\"server/src/test/resources/lang/TC-FUTURE.json\"",
                "\"docs\\\\guide.md\""
        ), "docs/delivery/2.0.json", "R1", "features[0].files[0] 仓库相对路径不得含反斜杠");
    }

    @Test
    @DisplayName("N80 [R1] 1.1.json 的 features[0].capabilities 含重复项 stub.alpha")
    void N80_capabilitiesArrayContainsDuplicate(@TempDir Path tempRepo) throws IOException {
        assertSingleIssue(tempRepo, root -> replaceExactOnce(
                root.resolve("docs/delivery/1.1.json"),
                "\"capabilities\": [\"stub.alpha\", \"stub.shared\"]",
                "\"capabilities\": [\"stub.alpha\", \"stub.shared\", \"stub.alpha\"]"
        ), "docs/delivery/1.1.json", "R1", "features[0].capabilities 包含重复项 \"stub.alpha\"");
    }

    // ==================== 单点变异与精确断言辅助方法 ====================

    @FunctionalInterface
    private interface RepoMutator {
        void mutate(Path tempRepoRoot) throws IOException;
    }

    private static void assertSingleIssue(
            Path tempRepo,
            RepoMutator mutator,
            String expectedFile,
            String expectedRule,
            String... expectedMessageFragments
    ) throws IOException {
        DeliveryBaselineFixture.create(tempRepo);
        mutator.mutate(tempRepo);
        List<ProgressIssue> issues = DeliveryBaselineFixture.verifyBaseline(tempRepo);
        assertExactOneIssue(issues, expectedFile, expectedRule, expectedMessageFragments);
    }

    private static void assertExactOneIssue(
            List<ProgressIssue> issues,
            String expectedFile,
            String expectedRule,
            String... expectedMessageFragments
    ) {
        assertThat(issues)
                .withFailMessage("期望恰好 1 条问题 (%s, %s)，实际得到 %d 条：%s",
                        expectedFile, expectedRule, issues.size(), issues)
                .hasSize(1);
        ProgressIssue issue = issues.get(0);
        assertThat(issue.file()).isEqualTo(expectedFile);
        assertThat(issue.rule()).isEqualTo(expectedRule);
        for (String fragment : expectedMessageFragments) {
            assertThat(issue.message()).contains(fragment);
        }
    }

    private static void replaceExactOnce(Path file, String target, String replacement) throws IOException {
        String original = Files.readString(file, StandardCharsets.UTF_8);
        int first = original.indexOf(target);
        assertThat(first)
                .withFailMessage("在 %s 中未找到待替换目标片段：\n%s", file, target)
                .isGreaterThanOrEqualTo(0);
        int second = original.indexOf(target, first + target.length());
        assertThat(second)
                .withFailMessage("在 %s 中待替换目标片段出现超过 1 次：\n%s", file, target)
                .isEqualTo(-1);
        String updated = original.substring(0, first) + replacement + original.substring(first + target.length());
        Files.writeString(file, updated, StandardCharsets.UTF_8);
    }

    private static void deleteDirectoryTree(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
