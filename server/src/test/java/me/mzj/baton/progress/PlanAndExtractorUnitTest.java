package me.mzj.baton.progress;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class PlanAndExtractorUnitTest {

    // --- 1. 计划读取与步骤简称单元测试 ---

    @Test
    void computeShortTitleRespectsColonAndThirtyCodePointBoundaries() {
        // '：' 前文字 <= 30 码点（含普通前缀与恰好 30 码点边界）
        assertThat(PlanReader.computeShortTitle("核心能力：实现 alpha 与 shared")).isEqualTo("核心能力");
        String exact30 = "字".repeat(30);
        assertThat(PlanReader.computeShortTitle(exact30 + "：后续详细说明")).isEqualTo(exact30);

        // '：' 前文字 == 31 码点，取前 30 码点加 '…'
        String prefix31 = "字".repeat(31);
        assertThat(PlanReader.computeShortTitle(prefix31 + "：后续详细说明")).isEqualTo(exact30 + "…");

        // 无 '：' 且全文 <= 30 码点，原样返回不加 '…'
        assertThat(PlanReader.computeShortTitle("设计与草稿编辑")).isEqualTo("设计与草稿编辑");
        assertThat(PlanReader.computeShortTitle(exact30)).isEqualTo(exact30);

        // 无 '：' 且全文 == 31 码点，取前 30 码点加 '…'
        assertThat(PlanReader.computeShortTitle(prefix31)).isEqualTo(exact30 + "…");

        // 含增补平面 4 字节 Unicode 字符（U+20000 "𠀀"，UTF-16 为 2 个 char 但计为 1 个码点）
        String supp30 = "𠀀".repeat(30);
        assertThat(supp30.length()).isEqualTo(60);
        assertThat(supp30.codePointCount(0, supp30.length())).isEqualTo(30);
        assertThat(PlanReader.computeShortTitle(supp30 + "：后续说明")).isEqualTo(supp30);
        assertThat(PlanReader.computeShortTitle(supp30)).isEqualTo(supp30);
        assertThat(PlanReader.computeShortTitle("𠀀".repeat(31))).isEqualTo(supp30 + "…");
        assertThat(PlanReader.computeShortTitle("𠀀".repeat(31) + "：后续说明")).isEqualTo(supp30 + "…");
    }

    @Test
    void planReaderRejectsMalformedTableHeadersSeparatorsEmptyStagesDuplicatesAndIndentedRows(
            @TempDir Path tempDir
    ) throws IOException {
        // 1. 表头多一空格
        assertSinglePlanR2(tempDir.resolve("case1"), """
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤  | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "表头不合法");

        // 2. 表头改列名
        assertSinglePlanR2(tempDir.resolve("case2"), """
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 任务内容 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "表头不合法");

        // 3. 分隔行少一列
        assertSinglePlanR2(tempDir.resolve("case3"), """
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "缺少合法的 4 列分隔行");

        // 4. 分隔行含非法字符
        assertSinglePlanR2(tempDir.resolve("case4"), """
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---x|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "缺少合法的 4 列分隔行");

        // 5. 阶段无表格
        assertSinglePlanR2(tempDir.resolve("case5"), """
                ## 四、各阶段步骤
                ### 阶段 1：内核
                本阶段暂无表格。
                ### 阶段 2：扩展
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 2.1 | 扩展 | 通过 | 二 |
                """, "缺少步骤表格或步骤为空");

        // 6. 重复步骤号
        assertSinglePlanR2(tempDir.resolve("case6"), """
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                | 1.1 | 重复步骤 | 通过 | 一 |
                """, "步骤编号重复：1.1");

        // 7. 缩进表格行
        assertSinglePlanR2(tempDir.resolve("case7"), """
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                  | 1.1 | 缩进行 | 通过 | 一 |
                """, "带前导空白的表格行");
    }

    @Test
    void planReaderParsesSection3StageOverviewAndEnforcesR2OnMalformedSection3Tables(
            @TempDir Path tempDir
    ) throws IOException {
        Path realRepoRoot = SpringEndpointExtractor.locateProductClassesDir()
                .getParent().getParent().getParent();
        PlanReader.PlanReadResult realRes = PlanReader.read(realRepoRoot);
        assertThat(realRes).isInstanceOf(PlanReader.PlanReadResult.Ok.class);
        ImplementationPlan realPlan = ((PlanReader.PlanReadResult.Ok) realRes).plan();
        assertThat(realPlan.stages()).hasSize(11);
        for (ImplementationPlan.PlanStage st : realPlan.stages()) {
            assertThat(st.stageScope()).as("阶段 %s 内容不应为空", st.key()).isNotBlank();
            assertThat(st.milestoneTarget()).as("阶段 %s 里程碑目标不应为空", st.key()).isNotBlank();
        }
        ImplementationPlan.PlanStage stageP = realPlan.stages().stream()
                .filter(s -> "P".equals(s.key()))
                .findFirst()
                .orElseThrow();
        assertThat(stageP.milestoneTarget()).startsWith("不设里程碑门禁");
        ImplementationPlan.PlanStage stage6 = realPlan.stages().stream()
                .filter(s -> "6".equals(s.key()))
                .findFirst()
                .orElseThrow();
        assertThat(stage6.stageScope()).contains("引导与回答").contains("结束判定");
        assertThat(stage6.milestoneTarget()).isEqualTo("在页面上回答问题，执行走到“完成”");

        // 第三节纯散文无表格 -> stageScope / milestoneTarget 默认为空字符串 ""
        Path proseSec3Repo = tempDir.resolve("prose-sec3");
        Files.createDirectories(proseSec3Repo.resolve("docs"));
        Files.writeString(proseSec3Repo.resolve("docs/implementation-plan-v1.md"), """
                ## 三、阶段总览
                本最小测试计划未单列第三节表格。
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, StandardCharsets.UTF_8);
        PlanReader.PlanReadResult proseRes = PlanReader.read(proseSec3Repo);
        assertThat(proseRes).isInstanceOf(PlanReader.PlanReadResult.Ok.class);
        ImplementationPlan prosePlan = ((PlanReader.PlanReadResult.Ok) proseRes).plan();
        assertThat(prosePlan.stages().get(0).stageScope()).isEmpty();
        assertThat(prosePlan.stages().get(0).milestoneTarget()).isEmpty();

        // 第三节反例核验（均报 R2）
        assertSinglePlanR2(tempDir.resolve("sec3-bad-header"), """
                ## 三、阶段总览
                | 阶段 | 内容 | 里程碑 |
                |---|---|---|
                | 1 内核 | 核心 | 通过 |
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "第三节阶段总览表头不合法");

        assertSinglePlanR2(tempDir.resolve("sec3-bad-sep"), """
                ## 三、阶段总览
                | 阶段 | 内容 | 里程碑：怎么验证 |
                |---|---|---|---|
                | 1 内核 | 核心 | 通过 |
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "第三节缺少合法的 3 列分隔行");

        assertSinglePlanR2(tempDir.resolve("sec3-bad-key"), """
                ## 三、阶段总览
                | 阶段 | 内容 | 里程碑：怎么验证 |
                |---|---|---|
                | X 内核 | 核心 | 通过 |
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "第三节阶段列不合法");

        assertSinglePlanR2(tempDir.resolve("sec3-empty-cell"), """
                ## 三、阶段总览
                | 阶段 | 内容 | 里程碑：怎么验证 |
                |---|---|---|
                | 1 内核 | 核心 |   |
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "存在空单元格");

        assertSinglePlanR2(tempDir.resolve("sec3-indented"), """
                ## 三、阶段总览
                  | 阶段 | 内容 | 里程碑：怎么验证 |
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "第三节存在带前导空白的表格行");

        assertSinglePlanR2(tempDir.resolve("sec3-key-mismatch"), """
                ## 三、阶段总览
                | 阶段 | 内容 | 里程碑：怎么验证 |
                |---|---|---|
                | 1 内核 | 核心 | 通过 |
                | 2 扩展 | 扩展 | 通过 |
                ## 四、各阶段步骤
                ### 阶段 1：内核
                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 核心 | 通过 | 一 |
                """, "第三节阶段总览与第四节阶段键集合不一致");
    }

    @Test
    void milestoneReaderParsesArchivedReportsIgnoresCodeFenceHeadingsAndRejectsBomOrInvalidUtf8(
            @TempDir Path tempDir
    ) throws IOException {
        Path realRepoRoot = SpringEndpointExtractor.locateProductClassesDir()
                .getParent().getParent().getParent();
        for (String key : List.of("2", "3", "4", "5", "6")) {
            String rel = "docs/milestones/stage-" + key + ".md";
            MilestoneReader.MilestoneReadResult res = MilestoneReader.read(realRepoRoot.resolve(rel), rel);
            assertThat(res).as("里程碑档案 %s 解析必须成功", rel)
                    .isInstanceOf(MilestoneReader.MilestoneReadResult.Ok.class);
            ProgressDtos.MilestoneReportDetail report = ((MilestoneReader.MilestoneReadResult.Ok) res).report();
            assertThat(report.documentTitle()).contains("阶段 " + key);
            assertThat(report.metadata()).isNotEmpty();
            assertThat(report.sections()).hasSizeGreaterThanOrEqualTo(4);
            assertThat(report.rawMarkdown()).isNotBlank();
        }

        // 代码围栏内的 # / ## 标题行不应切分章节
        Path fencedMd = tempDir.resolve("fenced.md");
        Files.writeString(fencedMd, """
                # 阶段 9 测试里程碑
                - **基线提交**：`abc1234`
                - **验证日期**：`2027-01-02`

                ## 1. 第一节
                1. **核对通过**：零差异
                ```bash
                # 注释不应被当成一级标题
                ## 代码块中的双井号也不应切分小节
                ```

                ## 2. 第二节
                ### 2.1 子小节标题
                正文说明。
                """, StandardCharsets.UTF_8);
        MilestoneReader.MilestoneReadResult fencedRes =
                MilestoneReader.read(fencedMd, "docs/milestones/stage-9.md");
        assertThat(fencedRes).isInstanceOf(MilestoneReader.MilestoneReadResult.Ok.class);
        ProgressDtos.MilestoneReportDetail fencedReport =
                ((MilestoneReader.MilestoneReadResult.Ok) fencedRes).report();
        assertThat(fencedReport.documentTitle()).isEqualTo("阶段 9 测试里程碑");
        assertThat(fencedReport.metadata()).hasSize(2);
        assertThat(fencedReport.sections()).hasSize(2);
        assertThat(fencedReport.sections().get(0).heading()).isEqualTo("1. 第一节");
        assertThat(fencedReport.sections().get(0).contentMarkdown()).contains("## 代码块中的双井号也不应切分小节");
        assertThat(fencedReport.sections().get(1).heading()).isEqualTo("2. 第二节");
        assertThat(fencedReport.sections().get(1).summary()).containsExactly("2.1 子小节标题");

        // BOM、非法 UTF-8 与符号链接一律拒绝并返回 R2
        Path bomMd = tempDir.resolve("bom.md");
        Files.write(bomMd, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '#', ' ', 'A'});
        MilestoneReader.MilestoneReadResult bomRes =
                MilestoneReader.read(bomMd, "docs/milestones/stage-6.md");
        assertThat(bomRes).isInstanceOf(MilestoneReader.MilestoneReadResult.Failed.class);
        assertThat(((MilestoneReader.MilestoneReadResult.Failed) bomRes).issue().rule()).isEqualTo("R2");

        Path badUtf8Md = tempDir.resolve("bad-utf8.md");
        Files.write(badUtf8Md, new byte[]{'#', ' ', (byte) 0xC3, (byte) 0x28});
        MilestoneReader.MilestoneReadResult badUtf8Res =
                MilestoneReader.read(badUtf8Md, "docs/milestones/stage-6.md");
        assertThat(badUtf8Res).isInstanceOf(MilestoneReader.MilestoneReadResult.Failed.class);
        assertThat(((MilestoneReader.MilestoneReadResult.Failed) badUtf8Res).issue().rule()).isEqualTo("R2");

        Path linkMd = tempDir.resolve("link.md");
        Files.createSymbolicLink(linkMd, fencedMd);
        MilestoneReader.MilestoneReadResult linkRes =
                MilestoneReader.read(linkMd, "docs/milestones/stage-6.md");
        assertThat(linkRes).isInstanceOf(MilestoneReader.MilestoneReadResult.Failed.class);
        assertThat(((MilestoneReader.MilestoneReadResult.Failed) linkRes).issue().rule()).isEqualTo("R2");
    }

    // --- 2. T2 顶栏提取单元测试 ---

    @Test
    void topbarExtractorIgnoresCommentsScriptsStylesAndRejectsInvalidStructures() {
        String validWithCommentAndScript = """
                <!DOCTYPE html>
                <html>
                <head>
                  <style>.nav { content: "<header class='topbar'></header>"; }</style>
                  <script>const tpl = '<button class="tab-btn" data-tab="in-script">Fake</button>';</script>
                </head>
                <body>
                  <!-- <header class="topbar"><nav class="tab-nav"><button class="tab-btn" data-tab="commented">C</button></nav></header> -->
                  <header class="topbar">
                    <!-- <button class="tab-btn" data-tab="commented-in-header">C2</button> -->
                    <nav class="tab-nav">
                      <!-- <button class="tab-btn" data-tab="commented-in-nav">C3</button> -->
                      <button type="button" class="tab-btn active" data-tab="alpha">Alpha</button>
                      <button type='button' class='other tab-btn' data-tab='beta'>Beta</button>
                    </nav>
                  </header>
                </body>
                </html>
                """;
        TopbarTabExtractor.ExtractResult okResult =
                TopbarTabExtractor.extractFromHtml(validWithCommentAndScript, "web/index.html");
        assertThat(okResult).isInstanceOf(TopbarTabExtractor.ExtractResult.Ok.class);
        assertThat(((TopbarTabExtractor.ExtractResult.Ok) okResult).tabs())
                .containsExactly("alpha", "beta");

        // nav.tab-nav 内混入 <a>
        assertTopbarT2Failure("""
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn" data-tab="alpha">A</button>
                  <a class="tab-btn" data-tab="link">L</a>
                </nav></header></body></html>
                """);

        // 缺少 tab-btn class
        assertTopbarT2Failure("""
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="btn" data-tab="alpha">A</button>
                </nav></header></body></html>
                """);

        // 缺少 data-tab
        assertTopbarT2Failure("""
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn">A</button>
                </nav></header></body></html>
                """);

        // 空白 data-tab
        assertTopbarT2Failure("""
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn" data-tab="   ">A</button>
                </nav></header></body></html>
                """);

        // 重复 data-tab
        assertTopbarT2Failure("""
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn" data-tab="dup">A</button>
                  <button class="tab-btn" data-tab="dup">B</button>
                </nav></header></body></html>
                """);

        // 空 nav.tab-nav
        assertTopbarT2Failure("""
                <html><body><header class="topbar"><nav class="tab-nav"></nav></header></body></html>
                """);

        // button 内嵌套子标签
        assertTopbarT2Failure("""
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn" data-tab="alpha"><span>A</span></button>
                </nav></header></body></html>
                """);
    }

    @Test
    void topbarExtractorHandlesValuelessAttributesAndRejectsMalformedOpenTags(
            @TempDir Path tempRepo
    ) throws IOException {
        // 1. 顶栏外有 <input required placeholder="p">、<textarea rows="4" required placeholder="x"></textarea>
        TopbarTabExtractor.ExtractResult outsideValueless = TopbarTabExtractor.extractFromHtml("""
                <!DOCTYPE html>
                <html>
                <body>
                  <header class="topbar">
                    <nav class="tab-nav">
                      <button type="button" class="tab-btn active" data-tab="alpha">Alpha</button>
                      <button type="button" class="tab-btn" data-tab="beta">Beta</button>
                    </nav>
                  </header>
                  <main>
                    <input required placeholder="p">
                    <textarea rows="4" required placeholder="x"></textarea>
                  </main>
                </body>
                </html>
                """, "web/index.html");
        assertThat(outsideValueless).isInstanceOf(TopbarTabExtractor.ExtractResult.Ok.class);
        assertThat(((TopbarTabExtractor.ExtractResult.Ok) outsideValueless).tabs())
                .containsExactly("alpha", "beta");

        // 2. nav.tab-nav 内的 <button type="button" disabled class="tab-btn" data-tab="t">T</button> 能提取出 t
        TopbarTabExtractor.ExtractResult disabledTabBtn = TopbarTabExtractor.extractFromHtml("""
                <!DOCTYPE html>
                <html>
                <body>
                  <header class="topbar">
                    <nav class="tab-nav">
                      <button type="button" disabled class="tab-btn" data-tab="t">T</button>
                    </nav>
                  </header>
                </body>
                </html>
                """, "web/index.html");
        assertThat(disabledTabBtn).isInstanceOf(TopbarTabExtractor.ExtractResult.Ok.class);
        assertThat(((TopbarTabExtractor.ExtractResult.Ok) disabledTabBtn).tabs())
                .containsExactly("t");

        // 3. 无值属性在标签末尾、后面紧跟 > 或  /> 时都能通过
        TopbarTabExtractor.ExtractResult trailingValueless = TopbarTabExtractor.extractFromHtml("""
                <!DOCTYPE html>
                <html>
                <body>
                  <header class="topbar">
                    <nav class="tab-nav">
                      <button type="button" class="tab-btn" data-tab="trailing-gt" disabled>TrailingGt</button>
                    </nav>
                  </header>
                  <main>
                    <select id="sel" required><option value="1" selected>1</option></select>
                    <input type="checkbox" checked />
                    <textarea rows="2" readonly></textarea>
                  </main>
                </body>
                </html>
                """, "web/index.html");
        assertThat(trailingValueless).isInstanceOf(TopbarTabExtractor.ExtractResult.Ok.class);
        assertThat(((TopbarTabExtractor.ExtractResult.Ok) trailingValueless).tabs())
                .containsExactly("trailing-gt");

        // 4. <button class="tab-btn"data-tab="x">（属性之间无空白）仍精确返回 1 条归属 web/index.html 的 T2
        String noSpaceAttrHtml = """
                <!DOCTYPE html>
                <html>
                <body>
                  <header class="topbar">
                    <nav class="tab-nav">
                      <button class="tab-btn"data-tab="x">X</button>
                    </nav>
                  </header>
                </body>
                </html>
                """;
        ProgressIssue expectedOpenTagIssue = new ProgressIssue(
                "web/index.html",
                "T2",
                "web/index.html 顶栏页签结构无法识别：存在语法不合法、属性重复或未闭合的开始标签"
        );
        TopbarTabExtractor.ExtractResult noSpaceRes =
                TopbarTabExtractor.extractFromHtml(noSpaceAttrHtml, "web/index.html");
        assertThat(noSpaceRes).isEqualTo(new TopbarTabExtractor.ExtractResult.Failed(expectedOpenTagIssue));

        DeliveryBaselineFixture.create(tempRepo);
        Files.writeString(tempRepo.resolve("web/index.html"), noSpaceAttrHtml, StandardCharsets.UTF_8);
        List<ProgressIssue> verifierIssues = DeliveryRepositoryVerifier.verifyWithExplicitControllers(
                tempRepo,
                DeliveryBaselineFixture.BASELINE_CAPABILITIES,
                List.of(DeliveryCheckStubs.ApiRoutesStub.class),
                getClass().getClassLoader()
        );
        assertThat(verifierIssues).containsExactly(expectedOpenTagIssue);

        // 其余开始标签白名单拒绝口径保持不变：属性重复、未加引号的属性值、引号或标签未闭合
        for (String malformedTagHtml : List.of(
                """
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button disabled disabled class="tab-btn" data-tab="t">T</button>
                </nav></header></body></html>
                """,
                """
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn" data-tab="t">T</button>
                </nav></header><textarea rows=4 required></textarea></body></html>
                """,
                """
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn" data-tab="t">T</button>
                </nav></header><input required placeholder="unclosed></body></html>
                """,
                """
                <html><body><header class="topbar"><nav class="tab-nav">
                  <button class="tab-btn" data-tab="t">T</button>
                </nav></header><input required
                """
        )) {
            assertThat(TopbarTabExtractor.extractFromHtml(malformedTagHtml, "web/index.html"))
                    .isEqualTo(new TopbarTabExtractor.ExtractResult.Failed(expectedOpenTagIssue));
        }
    }

    // --- 3. T3 无静态初始化证明与边界测试 ---

    @Test
    void testMethodInspectorDoesNotTriggerStaticInitializerAndEnforcesSignatureAndTagRules() {
        ClassLoader loader = getClass().getClassLoader();

        // StaticInitBombStub 若被触发初始化会直接抛 ExceptionInInitializerError
        Optional<ProgressIssue> bombResult = TestMethodInspector.verifyTestReference(
                "docs/delivery/2.1.json",
                "F1",
                "me.mzj.baton.progress.DeliveryCheckStubs$StaticInitBombStub#bombSmoke",
                true,
                loader
        );
        assertThat(bombResult).isEmpty();

        // 方法只声明在超类而所写子类未声明 -> 方法不存在
        Optional<ProgressIssue> superOnly = TestMethodInspector.verifyTestReference(
                "docs/delivery/2.1.json",
                "F1",
                "me.mzj.baton.progress.DeliveryCheckStubs$InheritedSmokeChildStub#onlyOnSuperclass",
                true,
                loader
        );
        assertThat(superOnly).isPresent();
        assertThat(superOnly.get().rule()).isEqualTo("T3");
        assertThat(superOnly.get().message()).contains("测试方法不存在");

        // private / static / 非 void / 重载 @Test 均拒绝
        for (String badMethod : List.of("privateAnnotated", "staticAnnotated", "nonVoidAnnotated", "overloadedMethod")) {
            Optional<ProgressIssue> res = TestMethodInspector.verifyTestReference(
                    "docs/delivery/2.1.json",
                    "F2",
                    "me.mzj.baton.progress.DeliveryCheckStubs$SignatureEdgeCaseStub#" + badMethod,
                    false,
                    loader
            );
            assertThat(res).isPresent();
            assertThat(res.get().rule()).isEqualTo("T3");
            assertThat(res.get().message()).contains("不是合法的 @Test 测试方法");
        }

        // 自定义组合元注解不认作 ui-smoke 标签
        Optional<ProgressIssue> customMeta = TestMethodInspector.verifyTestReference(
                "docs/delivery/2.1.json",
                "F1",
                "me.mzj.baton.progress.DeliveryCheckStubs$SignatureEdgeCaseStub#onlyCustomMetaAnnotated",
                true,
                loader
        );
        assertThat(customMeta).isPresent();
        assertThat(customMeta.get().rule()).isEqualTo("T3");
        assertThat(customMeta.get().message()).contains("未带 ui-smoke 标签");
    }

    // --- 4. T4 提取规则逐项精确期望单元测试 ---

    @Test
    void springEndpointExtractorCoversAllPathAndMethodMergingRulesWithoutStaticInit() {
        // 1) 只有类级路径
        assertThat(SpringEndpointExtractor.extractFromControllerClasses(
                List.of(DeliveryCheckStubs.ClassOnlyPathStub.class)
        )).containsExactlyInAnyOrder(
                "GET /api/class-only",
                "POST /api/class-only"
        );

        // 2) 多路径 × 多方法笛卡尔积展开 + 末尾 / 原样保留（2 × 2 × 2 = 8 个端点）
        assertThat(SpringEndpointExtractor.extractFromControllerClasses(
                List.of(DeliveryCheckStubs.MultiValueCartesianStub.class)
        )).containsExactlyInAnyOrder(
                "GET /api/v1/items",
                "GET /api/v1/records/",
                "GET /api/v2/items",
                "GET /api/v2/records/",
                "POST /api/v1/items",
                "POST /api/v1/records/",
                "POST /api/v2/items",
                "POST /api/v2/records/"
        );

        // 3) 路径含占位符 {id} 与 combinePaths 5 组精确断言
        assertThat(SpringEndpointExtractor.extractFromControllerClasses(
                List.of(DeliveryCheckStubs.ApiRoutesStub.class)
        )).containsExactlyInAnyOrder(
                "GET /api/stub/items",
                "POST /api/stub/items/{id}"
        );

        assertThat(SpringEndpointExtractor.combinePaths("/api/concepts", "/{conceptKey}/versions/{versionNo}"))
                .isEqualTo("/api/concepts/{conceptKey}/versions/{versionNo}");
        assertThat(SpringEndpointExtractor.combinePaths("/api/items/", "{id}/detail/"))
                .isEqualTo("/api/items/{id}/detail/");
        assertThat(SpringEndpointExtractor.combinePaths("", "${server.error.path:${error.path:/error}}"))
                .isEqualTo("${server.error.path:${error.path:/error}}");
        assertThat(SpringEndpointExtractor.combinePaths("${custom.prefix}", "ping/{id}"))
                .isEqualTo("${custom.prefix}/ping/{id}");
        assertThat(SpringEndpointExtractor.combinePaths("", ""))
                .isEqualTo("/");

        // 4) 类级与方法级 HTTP 方法取并集
        assertThat(SpringEndpointExtractor.extractFromControllerClasses(
                List.of(DeliveryCheckStubs.MergedMethodsStub.class)
        )).containsExactlyInAnyOrder(
                "GET /api/merged-methods/submit",
                "POST /api/merged-methods/submit",
                "GET /api/merged-methods/inherit-class-method"
        );

        // 5) 不写方法的 @RequestMapping 产出 0 个端点
        assertThat(SpringEndpointExtractor.extractFromControllerClasses(
                List.of(DeliveryCheckStubs.MethodlessRequestMappingStub.class)
        )).isEmpty();

        // 6) 无静态初始化证明
        String bombClassName = "me.mzj.baton.progress.DeliveryCheckStubs$StaticInitBombStub";
        Class<?> uninitializedBomb;
        try {
            uninitializedBomb = Class.forName(bombClassName, false, getClass().getClassLoader());
        } catch (ClassNotFoundException ex) {
            throw new AssertionError(ex);
        }
        assertThat(SpringEndpointExtractor.extractFromControllerClasses(List.of(uninitializedBomb)))
                .containsExactly("GET /api/stub/bomb");
    }

    @Test
    void verifyWithProductClassesDirHandlesMissingRegularFileAndEmptyDirectoryStates(
            @TempDir Path tempRepo
    ) throws IOException {
        DeliveryBaselineFixture.create(tempRepo);
        ClassLoader loader = getClass().getClassLoader();

        // ① server/target/classes 不存在 -> 报 1 条 ("server/target/classes/", "T4") 并跳过 T4 ②
        List<ProgressIssue> missingIssues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                tempRepo, DeliveryBaselineFixture.BASELINE_CAPABILITIES, loader
        );
        assertThat(missingIssues).hasSize(1);
        assertThat(missingIssues.get(0).file()).isEqualTo("server/target/classes/");
        assertThat(missingIssues.get(0).rule()).isEqualTo("T4");
        assertThat(missingIssues.get(0).message()).contains("产品编译目录不存在或无法扫描");

        // ② server/target/classes 为普通文件 -> 同样报 1 条 ("server/target/classes/", "T4") 并跳过 T4 ②
        Path classesPath = tempRepo.resolve("server/target/classes");
        Files.createDirectories(classesPath.getParent());
        Files.writeString(classesPath, "not-a-directory", StandardCharsets.UTF_8);

        List<ProgressIssue> fileIssues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                tempRepo, DeliveryBaselineFixture.BASELINE_CAPABILITIES, loader
        );
        assertThat(fileIssues).hasSize(1);
        assertThat(fileIssues.get(0).file()).isEqualTo("server/target/classes/");
        assertThat(fileIssues.get(0).rule()).isEqualTo("T4");
        assertThat(fileIssues.get(0).message()).contains("产品编译目录不存在或无法扫描");

        // ③ 替换为真实空目录 server/target/classes/ -> T4 ① 通过（空映射集），不跳过 T4 ②，报 2.1.json 的 2 个接口未找到
        Files.delete(classesPath);
        Files.createDirectories(classesPath);

        List<ProgressIssue> emptyDirIssues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                tempRepo, DeliveryBaselineFixture.BASELINE_CAPABILITIES, loader
        );
        assertThat(emptyDirIssues).hasSize(2);
        assertThat(emptyDirIssues).allSatisfy(issue -> {
            assertThat(issue.file()).isEqualTo("docs/delivery/2.1.json");
            assertThat(issue.rule()).isEqualTo("T4");
            assertThat(issue.message()).contains("声明的接口在服务端请求映射中未找到");
        });
    }

    // --- 5. 对真实产品代码提取请求映射的证明测试 ---

    @Test
    void scanProductControllersFindsRealEndpointsAndExcludesTestClasses() {
        Path classesDir = SpringEndpointExtractor.locateProductClassesDir();
        assertThat(classesDir.endsWith(Path.of("target", "classes"))).isTrue();
        for (Path seg : classesDir) {
            assertThat(seg.toString()).isNotEqualTo("test-classes");
        }

        SpringEndpointExtractor.EndpointScanResult result = SpringEndpointExtractor.scanProductControllers();
        assertThat(result).isInstanceOf(SpringEndpointExtractor.EndpointScanResult.Ok.class);
        Set<String> endpoints = ((SpringEndpointExtractor.EndpointScanResult.Ok) result).endpoints();

        assertThat(endpoints).contains(
                "GET /api/health",
                "GET /api/progress",
                "GET /api/progress/steps/{stepId}",
                "GET /api/progress/milestones/{stageKey}",
                "GET /api/progress/capabilities",
                "GET /api/workbench/tree",
                "POST /api/workbench/run",
                "GET /api/type-library/types",
                "POST /api/executions/preview",
                "GET /api/requirements"
        );

        // 不含 ApiErrorController 无方法映射路径
        assertThat(endpoints).noneMatch(ep -> ep.contains("${server.error.path"));

        // 不含测试代码 DeliveryCheckStubs 中的任何桩路径
        assertThat(endpoints).doesNotContain(
                "GET /api/stub/items",
                "POST /api/stub/items/{id}",
                "GET /api/class-only",
                "POST /api/class-only",
                "GET /api/stub/bomb",
                "GET /api/v1/items",
                "GET /api/merged-methods/submit"
        );
    }

    // --- 6. DeliveryNoteReader 正向边界单元测试 ---

    @Test
    void deliveryNoteReaderAcceptsExactByteLimitCodePointLimitsAndMaxArrayCounts(
            @TempDir Path tempDir
    ) throws IOException {
        // 1) 恰好 262,144 字节通过 R1
        String minimalValidJson = """
                {
                  "format": "baton-delivery/1",
                  "step": "1.0",
                  "summary": "精确大小边界验证",
                  "case_groups": [],
                  "features": [
                    {
                      "id": "F1",
                      "kind": "document",
                      "title": "边界文档",
                      "description": "验证恰好 262144 字节上限通过。",
                      "files": ["docs/guide.md"]
                    }
                  ],
                  "not_included": []
                }""";
        byte[] baseBytes = minimalValidJson.getBytes(StandardCharsets.UTF_8);
        assertThat(baseBytes.length).isLessThan(DeliveryNoteReader.MAX_BYTES);
        byte[] exactLimitBytes = Arrays.copyOf(baseBytes, DeliveryNoteReader.MAX_BYTES);
        Arrays.fill(exactLimitBytes, baseBytes.length, DeliveryNoteReader.MAX_BYTES, (byte) ' ');

        Path exactSizeFile = tempDir.resolve("1.0.json");
        Files.write(exactSizeFile, exactLimitBytes);
        DeliveryNoteReader.NoteReadOutcome sizeOutcome =
                DeliveryNoteReader.read(exactSizeFile, "docs/delivery/1.0.json", "1.0");
        assertThat(sizeOutcome.issues()).isEmpty();
        assertThat(sizeOutcome.note()).isNotNull();

        // 2) 各文本字段恰好达到码点上限（含 4 字节增补平面字符 "𠀀" 计 1 码点），tryouts 恰好 5 条，steps 恰好 8 条
        String summary100 = "𠀀".repeat(50) + "字".repeat(50);
        String notIncluded100 = "𠀀".repeat(40) + "不".repeat(60);
        String title30 = "𠀀".repeat(10) + "标".repeat(20);
        String desc300 = "𠀀".repeat(100) + "述".repeat(200);
        String loc60 = "𠀀".repeat(20) + "位".repeat(40);
        String step80 = "𠀀".repeat(30) + "步".repeat(50);
        String lookFor200 = "𠀀".repeat(80) + "看".repeat(120);

        List<String> eightSteps = new ArrayList<>();
        eightSteps.add("\"" + step80 + "\"");
        for (int i = 2; i <= 8; i++) {
            eightSteps.add("\"步骤" + i + "\"");
        }
        String stepsJsonArray = "[" + String.join(", ", eightSteps) + "]";

        String singlePageTryout = """
                {
                  "steps": %s,
                  "look_for": "%s",
                  "test": "me.mzj.baton.progress.DeliveryCheckStubs$ClassTaggedSmokeStub#smokeOnClass"
                }""".formatted(stepsJsonArray, lookFor200);
        String fiveTryoutsJson = "[" + List.of(
                singlePageTryout, singlePageTryout, singlePageTryout, singlePageTryout, singlePageTryout
        ).stream().collect(Collectors.joining(", ")) + "]";

        String boundaryJson = """
                {
                  "format": "baton-delivery/1",
                  "step": "2.1",
                  "summary": "%s",
                  "case_groups": [],
                  "features": [
                    {
                      "id": "F1",
                      "kind": "page",
                      "title": "%s",
                      "description": "%s",
                      "page": {
                        "tab": "alpha-tab",
                        "location": "%s"
                      },
                      "tryouts": %s
                    }
                  ],
                  "not_included": ["%s"]
                }
                """.formatted(summary100, title30, desc300, loc60, fiveTryoutsJson, notIncluded100);

        Path boundaryFile = tempDir.resolve("2.1.json");
        Files.writeString(boundaryFile, boundaryJson, StandardCharsets.UTF_8);
        DeliveryNoteReader.NoteReadOutcome boundaryOutcome =
                DeliveryNoteReader.read(boundaryFile, "docs/delivery/2.1.json", "2.1");
        assertThat(boundaryOutcome.issues()).isEmpty();
        assertThat(boundaryOutcome.note()).isNotNull();
        assertThat(boundaryOutcome.note().features().get(0).tryouts()).hasSize(5);
        DeliveryNote.PageTryout firstTryout =
                (DeliveryNote.PageTryout) boundaryOutcome.note().features().get(0).tryouts().get(0);
        assertThat(firstTryout.steps()).hasSize(8);
    }

    private static void assertSinglePlanR2(Path repoRoot, String planMarkdown, String expectedMsgPart)
            throws IOException {
        Path docsDir = repoRoot.resolve("docs");
        Files.createDirectories(docsDir);
        Files.writeString(docsDir.resolve("implementation-plan-v1.md"), planMarkdown, StandardCharsets.UTF_8);
        PlanReader.PlanReadResult res = PlanReader.read(repoRoot);
        assertThat(res).isInstanceOf(PlanReader.PlanReadResult.Failed.class);
        ProgressIssue issue = ((PlanReader.PlanReadResult.Failed) res).issue();
        assertThat(issue.file()).isEqualTo("docs/implementation-plan-v1.md");
        assertThat(issue.rule()).isEqualTo("R2");
        assertThat(issue.message()).contains("计划读不出").contains(expectedMsgPart);
    }

    private static void assertTopbarT2Failure(String badHtml) {
        TopbarTabExtractor.ExtractResult res = TopbarTabExtractor.extractFromHtml(badHtml, "web/index.html");
        assertThat(res).isInstanceOf(TopbarTabExtractor.ExtractResult.Failed.class);
        ProgressIssue issue = ((TopbarTabExtractor.ExtractResult.Failed) res).issue();
        assertThat(issue.file()).isEqualTo("web/index.html");
        assertThat(issue.rule()).isEqualTo("T2");
        assertThat(issue.message()).startsWith("web/index.html 顶栏页签结构无法识别：");
    }
}
