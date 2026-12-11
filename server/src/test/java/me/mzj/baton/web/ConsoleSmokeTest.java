package me.mzj.baton.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Dialog;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@Tag("ui-smoke")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConsoleSmokeTest {

    private static final Logger log = LoggerFactory.getLogger(ConsoleSmokeTest.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private static Playwright playwright;
    private static Browser browser;
    private static String browserSourceLabel;

    @LocalServerPort
    private int port;

    @BeforeAll
    static void startPlaywrightBrowser() throws Exception {
        playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));

        String customChrome = System.getenv("BATON_CHROME_PATH");
        if (customChrome != null && !customChrome.isBlank() && Files.isExecutable(Path.of(customChrome))) {
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setExecutablePath(Path.of(customChrome)));
            browserSourceLabel = "本机指定 Chrome (" + customChrome + ")";
            log.info("[UI-Smoke] Launched browser: {}", browserSourceLabel);
            return;
        }

        try {
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setChannel("chrome")
                    .setTimeout(15_000));
            browserSourceLabel = "本机已安装的 Google Chrome (channel=chrome, 免下载)";
            log.info("[UI-Smoke] Launched browser: {}", browserSourceLabel);
            return;
        } catch (PlaywrightException chromeErr) {
            log.info("[UI-Smoke] Local Google Chrome channel unavailable ({}), trying Playwright Chromium...",
                    firstLine(chromeErr.getMessage()));
        }

        try {
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setTimeout(15_000));
            browserSourceLabel = "Playwright Headless Chromium";
            log.info("[UI-Smoke] Launched browser: {}", browserSourceLabel);
        } catch (PlaywrightException chromiumErr) {
            log.info("[UI-Smoke] Installing Playwright chromium via child JVM...");
            installPlaywrightBrowserInSubprocess("chromium");
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setTimeout(15_000));
            browserSourceLabel = "Playwright Headless Chromium (按需安装)";
            log.info("[UI-Smoke] Launched browser: {}", browserSourceLabel);
        }
    }

    @AfterAll
    static void closePlaywrightBrowser() {
        if (browser != null) {
            browser.close();
            browser = null;
        }
        if (playwright != null) {
            playwright.close();
            playwright = null;
        }
    }

    @Test
    @Order(1)
    void criticalConceptFlowNavigatesDetailAndDecompositionTree() {
        String baseUrl = "http://127.0.0.1:" + port;
        try (BrowserContext context = browser.newContext();
             Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);

            try {
                tracker.setContext("初始加载", "页面根节点");
                page.navigate(baseUrl + "/index.html");
                tracker.waitForSettled();
                tracker.assertHealthy();

                // 1. 切到「概念定义」页签
                tracker.setContext("顶部导航", "button.tab-btn[data-tab=\"concepts\"] (概念定义)");
                Locator conceptsTabBtn = page.locator("header .tab-nav button[data-tab='concepts']");
                clickAndRequireReaction(page, tracker, conceptsTabBtn);
                assertThat(page.locator("#tab-concepts").isVisible())
                        .as("点击「概念定义」后 #tab-concepts 面板应变为可见")
                        .isTrue();
                assertThat(page.locator("#concept-list-panel").isVisible())
                        .as("概念列表面板 #concept-list-panel 应可见")
                        .isTrue();

                // 2. 点击「目标」行打开详情
                tracker.setContext("概念定义 / 概念列表", "tr.clickable-row[data-concept-key=\"goal\"] (目标)");
                Locator goalRow = page.locator("#concepts-tbody tr.clickable-row")
                        .filter(new Locator.FilterOptions().setHasText("目标"))
                        .first();
                assertThat(goalRow.isVisible()).as("概念列表中应显示「目标」行").isTrue();
                clickAndRequireReaction(page, tracker, goalRow);

                assertThat(page.locator("#concept-detail-panel").isVisible())
                        .as("点击「目标」后应打开概念详情面板")
                        .isTrue();
                assertThat(page.locator("#concept-detail-name").innerText().trim()).isEqualTo("目标");
                assertThat(page.locator("#concept-detail-key").innerText().trim()).isEqualTo("goal");

                // 3. 在详情里点击 "作用 v1"，跳到「作用」的详情
                tracker.setContext("概念定义 / 概念详情(目标)", "button.link-jump-btn (作用 v1)");
                Locator effectJumpBtn = page.locator("#concept-detail-elements-tbody button")
                        .filter(new Locator.FilterOptions().setHasText("作用 v1"))
                        .first();
                assertThat(effectJumpBtn.isVisible()).as("目标 v1 要素表中应显示可点击的「作用 v1」").isTrue();
                clickAndRequireReaction(page, tracker, effectJumpBtn);

                assertThat(page.locator("#concept-detail-name").innerText().trim()).isEqualTo("作用");
                assertThat(page.locator("#concept-detail-key").innerText().trim()).isEqualTo("effect");
                assertThat(page.locator("#concept-detail-referenced-by").innerText()).contains("目标 v1");

                // 4. 切到拆解树，看到 目标 -> 作用 -> 现状、期望
                tracker.setContext("概念定义", "button[data-concept-subtab=\"tree\"] (拆解树)");
                Locator treeSubtabBtn = page.locator("#tab-concepts button[data-concept-subtab='tree']");
                clickAndRequireReaction(page, tracker, treeSubtabBtn);

                assertThat(page.locator("#concept-subtab-tree").isVisible())
                        .as("点击「拆解树」后 #concept-subtab-tree 面板应可见")
                        .isTrue();
                String treeText = page.locator("#concept-tree-container").innerText();
                int idxGoal = treeText.indexOf("目标");
                int idxEffect = treeText.indexOf("作用", idxGoal + 1);
                int idxCurrent = treeText.indexOf("现状", idxEffect + 1);
                int idxExpected = treeText.indexOf("期望", idxCurrent + 1);
                assertThat(idxGoal).as("拆解树应包含根节点「目标」: " + treeText).isGreaterThanOrEqualTo(0);
                assertThat(idxEffect).as("拆解树应在「目标」下包含「作用」: " + treeText).isGreaterThan(idxGoal);
                assertThat(idxCurrent).as("拆解树应在「作用」下包含「现状」: " + treeText).isGreaterThan(idxEffect);
                assertThat(idxExpected).as("拆解树应在「作用」下包含「期望」: " + treeText).isGreaterThan(idxCurrent);

                tracker.assertHealthy();
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "critical-flow", t);
            }
        }
    }

    @Test
    @Order(2)
    void allConsoleTabsAndClickableElementsRespondWithoutErrors() {
        String baseUrl = "http://127.0.0.1:" + port;
        Map<String, Integer> clickedCountBySection = new LinkedHashMap<>();

        try (BrowserContext context = browser.newContext();
             Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);

            try {
                // 检查 1：加载（无 JS 报错、无失败请求、全部接口 2xx）
                tracker.setContext("初始加载", "document");
                page.navigate(baseUrl + "/index.html");
                tracker.waitForSettled();
                tracker.assertHealthy();

                // 顶部工具栏按钮（如“刷新数据”）
                int topbarClicks = crawlPanelElements(
                        page, tracker, "顶部工具栏", "header .topbar-actions", () -> {}
                );
                clickedCountBySection.put("顶部工具栏", topbarClicks);

                // 检查 2 & 3：自动发现全部顶部页签与子页签，逐个导航并点击面板内全部可见可点击元素
                List<TabMeta> topTabs = discoverTopTabs(page);
                assertThat(topTabs).as("顶部导航应至少包含一个页签").isNotEmpty();

                for (TabMeta topTab : orderNonActiveFirst(topTabs)) {
                    String topTabSelector = "header .tab-nav button[data-tab='" + topTab.key() + "']";
                    String topPaneSelector = "#tab-" + topTab.key();

                    tracker.setContext("顶部导航 -> " + topTab.label(),
                            "button.tab-btn[data-tab=\"" + topTab.key() + "\"] (" + topTab.label() + ")");
                    clickAndRequireReaction(page, tracker, page.locator(topTabSelector));
                    clickedCountBySection.merge("顶部页签导航", 1, Integer::sum);

                    if (!page.locator(topPaneSelector).isVisible()) {
                        fail("点击顶部页签「" + topTab.label() + "」后面板 " + topPaneSelector + " 未变为可见");
                    }

                    List<SubtabMeta> subtabs = discoverSubtabs(page, topPaneSelector);
                    if (subtabs.isEmpty()) {
                        String sectionName = topTab.label();
                        int count = crawlPanelElements(
                                page,
                                tracker,
                                sectionName,
                                topPaneSelector,
                                () -> ensurePanelVisible(page, tracker, topTabSelector, topPaneSelector, null, null)
                        );
                        clickedCountBySection.merge(sectionName, count, Integer::sum);
                    } else {
                        for (SubtabMeta subtab : orderNonActiveSubtabsFirst(subtabs)) {
                            String sectionName = topTab.label() + " / " + subtab.label();
                            ensureTopTabActive(page, tracker, topTabSelector, topPaneSelector);

                            tracker.setContext(
                                    sectionName + " (子页签导航)",
                                    subtab.buttonDescription()
                            );
                            if (!isElementActive(page, subtab.buttonSelector())) {
                                clickAndRequireReaction(page, tracker, page.locator(subtab.buttonSelector()));
                                clickedCountBySection.merge(topTab.label() + " (子页签切换)", 1, Integer::sum);
                            }

                            if (!page.locator(subtab.paneSelector()).isVisible()) {
                                fail("点击子页签「" + subtab.label() + "」后面板 " + subtab.paneSelector() + " 未变为可见");
                            }

                            int count = crawlPanelElements(
                                    page,
                                    tracker,
                                    sectionName,
                                    subtab.paneSelector(),
                                    () -> ensurePanelVisible(
                                            page,
                                            tracker,
                                            topTabSelector,
                                            topPaneSelector,
                                            subtab.buttonSelector(),
                                            subtab.paneSelector()
                                    )
                            );
                            clickedCountBySection.merge(sectionName, count, Integer::sum);
                        }
                    }
                }

                tracker.assertHealthy();

                int totalClicked = clickedCountBySection.values().stream().mapToInt(Integer::intValue).sum();
                String reportText = formatSmokeSummaryReport(
                        browserSourceLabel,
                        tracker.totalApiRequests(),
                        totalClicked,
                        clickedCountBySection
                );
                log.info("\n{}", reportText);
                writeSmokeReport(reportText);
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "mechanical-smoke", t);
            }
        }
    }

    @Test
    @Order(3)
    void conceptImportModalEnforcesPreviewBeforeConfirmAndUpdatesConceptList() {
        String baseUrl = "http://127.0.0.1:" + port;
        try (BrowserContext context = browser.newContext();
             Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);

            try {
                tracker.setContext("初始加载", "document");
                page.navigate(baseUrl + "/index.html");
                tracker.waitForSettled();
                tracker.assertHealthy();

                // 1. 切换到「概念定义」并点击「导入」打开弹窗
                page.locator("header .tab-nav button[data-tab='concepts']").click();
                tracker.waitForSettled();
                page.locator("#btn-concept-import").click();
                tracker.waitForSettled();

                Locator modal = page.locator("#concept-import-modal");
                Locator textarea = page.locator("#concept-import-textarea");
                Locator previewBtn = page.locator("#btn-concept-import-preview");
                Locator confirmBtn = page.locator("#btn-concept-import-confirm");

                assertThat(modal.isVisible()).as("点击「导入」后导入弹窗应打开").isTrue();
                assertThat(confirmBtn.isDisabled()).as("尚未预览时「确认导入」按钮必须禁用").isTrue();

                // 2. 填入带错误的内容预览 -> 列出问题 + 复制问题按钮，确认导入仍禁用
                textarea.fill("{\"format\": \"wrong-format\", \"concepts\": []}");
                previewBtn.click();
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(page.locator("#concept-import-issues-box").isVisible())
                        .as("校验失败时应展示问题列表")
                        .isTrue();
                assertThat(page.locator("#btn-concept-copy-issues").isVisible())
                        .as("存在问题时应展示「复制问题」按钮")
                        .isTrue();
                assertThat(confirmBtn.isDisabled()).as("预览未通过时「确认导入」必须禁用").isTrue();

                // 3. 填入模拟外部 AI 代码块回复（修改 effect 现状判据 + changeNote）并预览
                String aiReplyPayload = """
                        我已为你细化了「作用」概念中现状要素的判据：

                        ```json
                        {
                          "format": "baton-concepts/1",
                          "concepts": [
                            {
                              "key": "effect",
                              "name": "作用",
                              "baseVersion": 1,
                              "changeNote": "页面冒烟测试细化现状判据",
                              "template": "从{current_state}到{expected_state}的可观察变化。",
                              "elements": [
                                {
                                  "key": "current_state",
                                  "name": "现状",
                                  "kind": "DESCRIBED",
                                  "description": "变化的起点",
                                  "criterion": "只写可核查事实记录，不带评价词",
                                  "termination": "UNDECIDED"
                                },
                                {
                                  "key": "expected_state",
                                  "name": "期望",
                                  "kind": "DESCRIBED",
                                  "description": "变化的终点",
                                  "criterion": "能度量，衡量方式与现状一致",
                                  "termination": "UNDECIDED"
                                }
                              ]
                            }
                          ]
                        }
                        ```

                        如有其他修改需求请继续告诉我。
                        """;
                textarea.fill(aiReplyPayload);
                previewBtn.click();
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(page.locator("#concept-import-preview-box").isVisible())
                        .as("预览通过后应展示预览结果表")
                        .isTrue();
                String previewTableText = page.locator("#concept-import-preview-tbody").innerText();
                assertThat(previewTableText)
                        .contains("作用")
                        .contains("生成 v2")
                        .contains("只写事实，不带评价词")
                        .contains("只写可核查事实记录，不带评价词");
                assertThat(confirmBtn.isDisabled()).as("预览通过且未改动文本时「确认导入」应可点击").isFalse();

                // 4. 预览后改动文本 -> 「确认导入」立即禁用并出现改动提示
                textarea.fill(aiReplyPayload + "\n ");
                assertThat(confirmBtn.isDisabled())
                        .as("预览之后文本发生改动时「确认导入」必须立即禁用")
                        .isTrue();
                assertThat(page.locator("#concept-import-dirty-hint").isVisible())
                        .as("预览后改动文本应显示需重新预览提示")
                        .isTrue();

                // 5. 重新预览并确认导入 -> 关闭弹窗、刷新列表为 v2 并显示导入成功提示
                previewBtn.click();
                tracker.waitForSettled();
                tracker.assertHealthy();
                assertThat(confirmBtn.isDisabled()).isFalse();

                confirmBtn.click();
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(modal.isVisible()).as("导入成功后应自动关闭弹窗").isFalse();
                Locator effectRow = page.locator("#concepts-tbody tr.clickable-row[data-concept-key='effect']");
                assertThat(effectRow.innerText()).contains("v2");
                assertThat(page.locator("#concept-list-copy-tip").innerText())
                        .contains("导入成功")
                        .contains("作用 生成 v2");

                tracker.assertHealthy();
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "concept-import-flow", t);
            }
        }
    }

    @Test
    @Order(4)
    void workbenchRootRegressionRunsAllCasesFromFilesWithZeroFailures() throws Exception {
        int expectedTotal = countRegisteredCasesFromFiles();
        assertThat(expectedTotal).as("已注册用例组的总用例数应大于 0").isGreaterThan(0);

        String baseUrl = "http://127.0.0.1:" + port;
        try (BrowserContext context = browser.newContext();
             Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);

            try {
                tracker.setContext("初始加载", "document");
                page.navigate(baseUrl + "/index.html");
                tracker.waitForSettled();
                tracker.assertHealthy();

                // 1. 切换到「验证台」页签
                tracker.setContext("顶部导航", "button.tab-btn[data-tab=\"workbench\"] (验证台)");
                Locator wbTabBtn = page.locator("header .tab-nav button[data-tab='workbench']");
                clickAndRequireReaction(page, tracker, wbTabBtn);
                assertThat(page.locator("#tab-workbench").isVisible())
                        .as("点击「验证台」后 #tab-workbench 面板应可见")
                        .isTrue();

                // 2. 在能力树根节点点击「全部运行」
                tracker.setContext("验证台 / 能力树根节点", "button#btn-wb-run-root (全部运行)");
                Locator runRootBtn = page.locator("#btn-wb-run-root");
                assertThat(runRootBtn.isVisible()).isTrue();
                clickAndRequireReaction(page, tracker, runRootBtn);

                // 3. 断言汇总显示通过数等于文件读出的总用例数、失败为 0
                String statsText = page.locator("#wb-node-stats").innerText();
                assertThat(statsText)
                        .contains("共 " + expectedTotal + " 个用例")
                        .contains(expectedTotal + " 个通过")
                        .contains("0 个失败");

                String bannerText = page.locator("#wb-batch-banner").innerText();
                assertThat(bannerText)
                        .contains(expectedTotal + " 个通过")
                        .contains("0 个失败");

                String rootBadgeText = page.locator("#wb-tree-container button[data-key='root']").innerText();
                assertThat(rootBadgeText)
                        .contains("通过 " + expectedTotal + "/" + expectedTotal);

                tracker.assertHealthy();
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "workbench-root-regression", t);
            }
        }
    }

    @Test
    @Order(5)
    void workbenchManualTrialDisplaysErrorListAndHighlightsTargetNodeInInputJsonTree() {
        String baseUrl = "http://127.0.0.1:" + port;
        try (BrowserContext context = browser.newContext();
             Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);

            try {
                tracker.setContext("初始加载", "document");
                page.navigate(baseUrl + "/index.html");
                tracker.waitForSettled();
                tracker.assertHealthy();

                // 1. 切换到「验证台」页签并选中第 3 层的 check.design 能力节点
                tracker.setContext("顶部导航", "button.tab-btn[data-tab=\"workbench\"] (验证台)");
                clickAndRequireReaction(page, tracker, page.locator("header .tab-nav button[data-tab='workbench']"));

                tracker.setContext("验证台 / 能力树", "button[data-key=\"cap:check.design\"]");
                Locator checkCapBtn = page.locator("#wb-tree-container button[data-key='cap:check.design']");
                assertThat(checkCapBtn.isVisible()).as("能力树中应显示 check.design 节点").isTrue();
                clickAndRequireReaction(page, tracker, checkCapBtn);

                // 2. 在手动试验区填入包含多条静态报错的设计包 JSON 并运行试验
                String trialJson = """
                        {
                          "package": {
                            "format": "baton-types/2",
                            "language_version": "9.15",
                            "package": "设计",
                            "design": { "name": "页面定位冒烟" },
                            "types": [
                              {
                                "identifier": "def/smoke_diag/t",
                                "name": "测试项",
                                "sentence": "{x}，{sub}",
                                "fields": [
                                  {
                                    "identifier": "x",
                                    "name": "甲",
                                    "quantity": "必填",
                                    "type": "def/core/text",
                                    "description": "甲一",
                                    "field_checks": [
                                      { "scope": "本身", "form": "表达式", "content": "{x} 等于 1" }
                                    ]
                                  },
                                  {
                                    "identifier": "x",
                                    "name": "甲",
                                    "quantity": "必填",
                                    "type": "def/core/text",
                                    "description": "重名字段"
                                  },
                                  {
                                    "identifier": "sub",
                                    "name": "子项",
                                    "quantity": "必填",
                                    "type": "def/smoke_diag/child"
                                  }
                                ]
                              },
                              {
                                "identifier": "def/smoke_diag/child",
                                "name": "子类型",
                                "params": [
                                  { "identifier": "req", "name": "必传", "quantity": "必填", "type": "def/core/text" }
                                ],
                                "sentence": "{v}",
                                "fields": [
                                  {
                                    "identifier": "v",
                                    "name": "值",
                                    "quantity": "必填",
                                    "type": "def/core/text",
                                    "description": "值说明",
                                    "field_checks": [
                                      { "scope": "本身", "form": "表达式", "content": "{v} 等于 {$req}" }
                                    ]
                                  }
                                ]
                              }
                            ]
                          }
                        }
                        """;
                page.locator("#wb-trial-json-input").fill(trialJson);
                tracker.setContext("验证台 / 手动试验", "button#btn-wb-trial-run");
                clickAndRequireReaction(page, tracker, page.locator("#btn-wb-trial-run"));

                // 3. 断言报错清单展示规则编号与定义位置，且支持一键全部折叠后逐条展开定位
                Locator diagButtons = page.locator("#wb-diag-error-list .wb-diag-error-btn");
                assertThat(diagButtons.count()).isEqualTo(4);

                clickAndRequireReaction(page, tracker, page.locator("#btn-wb-input-tree-collapse-all"));
                Boolean allCollapsed = (Boolean) page.evaluate(
                        "() => Array.from(document.querySelectorAll('#wb-input-json-tree-root details.wb-json-tree-node')).every(d => !d.open)"
                );
                assertThat(allCollapsed).isTrue();

                // 4. 点击第 1 条报错（S12 -> package.types.0.fields.0.field_checks.0）：对应校验结点展开并高亮
                tracker.setContext("验证台 / 报错清单", "button[data-id=\"diag-0\"] (S12)");
                clickAndRequireReaction(page, tracker, page.locator("#wb-diag-error-list button[data-id='diag-0']"));
                Boolean s12Located = (Boolean) page.evaluate("""
                        () => {
                          const target = document.querySelector("#wb-input-json-tree-root [data-json-path='package.types.0.fields.0.field_checks.0']");
                          if (!target || !target.classList.contains('wb-json-node-highlight')) return false;
                          let cur = target;
                          const root = document.getElementById('wb-input-json-tree-root');
                          while (cur && cur !== root) {
                            if (cur.tagName === 'DETAILS' && !cur.open) return false;
                            cur = cur.parentElement;
                          }
                          return true;
                        }
                        """);
                assertThat(s12Located).as("点击 S12 报错后应展开并高亮 package.types.0.fields.0.field_checks.0").isTrue();

                // 5. 点击第 4 条报错（S7 -> package.types.0.fields.2）：高亮切换到缺少必传参数的字段结点
                tracker.setContext("验证台 / 报错清单", "button[data-id=\"diag-3\"] (S7)");
                clickAndRequireReaction(page, tracker, page.locator("#wb-diag-error-list button[data-id='diag-3']"));
                Boolean s7Located = (Boolean) page.evaluate("""
                        () => {
                          const prev = document.querySelector("#wb-input-json-tree-root [data-json-path='package.types.0.fields.0.field_checks.0']");
                          const target = document.querySelector("#wb-input-json-tree-root [data-json-path='package.types.0.fields.2']");
                          if (!target || !target.classList.contains('wb-json-node-highlight')) return false;
                          if (prev && prev.classList.contains('wb-json-node-highlight')) return false;
                          return target.tagName === 'DETAILS' && target.open;
                        }
                        """);
                assertThat(s7Located).as("点击 S7 报错后应切换到并展开高亮 package.types.0.fields.2").isTrue();

                tracker.assertHealthy();
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "workbench-diag-locate", t);
            }
        }
    }

    private static int countRegisteredCasesFromFiles() throws IOException {
        int total = 0;
        for (String group : DefaultCapabilities.registry().registeredCaseGroups()) {
            String resourcePath = "/lang/" + group + ".json";
            try (InputStream in = ConsoleSmokeTest.class.getResourceAsStream(resourcePath)) {
                assertThat(in).as("应能找到已注册用例组资源: " + resourcePath).isNotNull();
                CaseGroupFile file = CaseFileReader.read(in);
                total += file.cases().size();
            }
        }
        return total;
    }

    private static int crawlPanelElements(
            Page page,
            SmokeTracker tracker,
            String sectionName,
            String panelSelector,
            Runnable restorePanelVisibility) {
        Set<String> visitedSignatures = new LinkedHashSet<>();
        int interactedCount = 0;
        int safetyCap = 200;

        while (interactedCount < safetyCap) {
            restorePanelVisibility.run();
            tracker.waitForSettled();
            tracker.assertHealthy();

            CandidateElement next = findNextUntestedCandidate(page, panelSelector, visitedSignatures);
            if (next == null) {
                break;
            }
            visitedSignatures.add(next.signature());
            if (next.skip()) {
                continue;
            }

            tracker.setContext(sectionName, next.description());
            Locator target = page.locator("[data-smoke-target='1']").first();

            String domBefore = captureDomFingerprint(page);
            int apiBefore = tracker.totalApiRequests();

            if ("SELECT".equalsIgnoreCase(next.tagName())) {
                target.selectOption(next.alternateOptionValue());
            } else {
                target.click();
            }
            clearSmokeTargetMarker(page);

            tracker.waitForSettled();
            tracker.assertHealthy();

            boolean modalOpened = isAnyModalVisible(page);
            int apiAfter = tracker.totalApiRequests();
            boolean apiIssued = apiAfter > apiBefore;
            String domAfter = captureDomFingerprint(page);
            boolean domChanged = !domBefore.equals(domAfter);

            if (!modalOpened && !apiIssued && !domChanged) {
                fail("点击后无反应（页面内容未变化、未发出接口请求、未打开弹窗）");
            }
            interactedCount++;

            if (modalOpened) {
                closeVisibleModalViaCancel(page, tracker);
            }
            resetGlobalAlertIfVisible(page);

            // 若是筛选/切换类下拉框且仍在当前面板可见，恢复原选项以保留种子列表供后续按钮测试
            if ("SELECT".equalsIgnoreCase(next.tagName()) && next.originalValue() != null) {
                restoreSelectValueIfPresent(page, tracker, panelSelector, next.signature(), next.originalValue());
            }
        }

        clearSmokeTargetMarker(page);
        return interactedCount;
    }

    private static void clickAndRequireReaction(Page page, SmokeTracker tracker, Locator locator) {
        String domBefore = captureDomFingerprint(page);
        int apiBefore = tracker.totalApiRequests();

        locator.click();
        tracker.waitForSettled();
        tracker.assertHealthy();

        boolean modalOpened = isAnyModalVisible(page);
        boolean apiIssued = tracker.totalApiRequests() > apiBefore;
        boolean domChanged = !domBefore.equals(captureDomFingerprint(page));

        if (!modalOpened && !apiIssued && !domChanged) {
            fail("点击后无反应（页面内容未变化、未发出接口请求、未打开弹窗）");
        }
        if (modalOpened) {
            closeVisibleModalViaCancel(page, tracker);
        }
    }

    private static void ensureTopTabActive(
            Page page,
            SmokeTracker tracker,
            String topTabSelector,
            String topPaneSelector) {
        if (!page.locator(topPaneSelector).isVisible()) {
            page.locator(topTabSelector).click();
            tracker.waitForSettled();
            tracker.assertHealthy();
        }
    }

    private static void ensurePanelVisible(
            Page page,
            SmokeTracker tracker,
            String topTabSelector,
            String topPaneSelector,
            String subtabBtnSelector,
            String subtabPaneSelector) {
        ensureTopTabActive(page, tracker, topTabSelector, topPaneSelector);
        if (subtabBtnSelector != null && subtabPaneSelector != null
                && !page.locator(subtabPaneSelector).isVisible()) {
            page.locator(subtabBtnSelector).click();
            tracker.waitForSettled();
            tracker.assertHealthy();
        }
    }

    private static boolean isElementActive(Page page, String selector) {
        Object res = page.evaluate(
                "sel => { const el = document.querySelector(sel); return !!(el && el.classList.contains('active')); }",
                selector
        );
        return Boolean.TRUE.equals(res);
    }

    private static boolean isAnyModalVisible(Page page) {
        Object res = page.evaluate("""
                () => {
                  const modals = document.querySelectorAll('.modal-backdrop');
                  for (const m of modals) {
                    if (!m.classList.contains('hidden') && m.offsetWidth > 0 && m.offsetHeight > 0) {
                      return true;
                    }
                  }
                  return false;
                }
                """);
        return Boolean.TRUE.equals(res);
    }

    private static void closeVisibleModalViaCancel(Page page, SmokeTracker tracker) {
        Locator cancelBtn = page.locator(
                ".modal-backdrop:not(.hidden) button:has-text('取消'), .modal-backdrop:not(.hidden) [data-close]"
        ).first();
        assertThat(cancelBtn.isVisible()).as("打开的弹窗中应包含可用的「取消」关闭按钮").isTrue();
        cancelBtn.click();
        tracker.waitForSettled();
        assertThat(isAnyModalVisible(page)).as("点击「取消」后弹窗应关闭").isFalse();
    }

    private static void resetGlobalAlertIfVisible(Page page) {
        page.evaluate("""
                () => {
                  const alertEl = document.getElementById('global-alert');
                  if (alertEl && !alertEl.classList.contains('hidden')) {
                    alertEl.classList.add('hidden');
                    alertEl.textContent = '';
                  }
                }
                """);
    }

    private static void clearSmokeTargetMarker(Page page) {
        page.evaluate("""
                () => {
                  document.querySelectorAll('[data-smoke-target]').forEach(el => el.removeAttribute('data-smoke-target'));
                }
                """);
    }

    private static void restoreSelectValueIfPresent(
            Page page,
            SmokeTracker tracker,
            String panelSelector,
            String signature,
            String originalValue) {
        Boolean marked = (Boolean) page.evaluate("""
                ([panelSel, targetSig]) => {
                  document.querySelectorAll('[data-smoke-restore]').forEach(e => e.removeAttribute('data-smoke-restore'));
                  const root = document.querySelector(panelSel);
                  if (!root) return false;
                  const selects = root.querySelectorAll('select');
                  for (const s of selects) {
                    const sig = s.id ? ('#' + s.id) : ('select:' + s.name);
                    if (sig === targetSig && s.offsetWidth > 0 && s.offsetHeight > 0 && !s.disabled) {
                      s.setAttribute('data-smoke-restore', '1');
                      return true;
                    }
                  }
                  return false;
                }
                """, List.of(panelSelector, signature));
        if (Boolean.TRUE.equals(marked)) {
            page.locator("[data-smoke-restore='1']").first().selectOption(originalValue);
            page.evaluate("() => document.querySelectorAll('[data-smoke-restore]').forEach(e => e.removeAttribute('data-smoke-restore'))");
            tracker.waitForSettled();
            tracker.assertHealthy();
        }
    }

    @SuppressWarnings("unchecked")
    private static CandidateElement findNextUntestedCandidate(
            Page page,
            String panelSelector,
            Set<String> visitedSignatures) {
        Map<String, Object> raw = (Map<String, Object>) page.evaluate("""
                ([panelSel, visitedList]) => {
                  const visited = new Set(visitedList);
                  document.querySelectorAll('[data-smoke-target]').forEach(e => e.removeAttribute('data-smoke-target'));
                  const panel = document.querySelector(panelSel);
                  if (!panel) return null;

                  function isVisible(el) {
                    if (!el || el.disabled) return false;
                    if (el.closest('.hidden') || el.closest('.modal-backdrop') || el.closest('.subtab-nav')) {
                      return false;
                    }
                    let cur = el;
                    while (cur && cur !== document.body) {
                      const st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden') return false;
                      cur = cur.parentElement;
                    }
                    const rect = el.getBoundingClientRect();
                    return rect.width > 0 && rect.height > 0;
                  }

                  function buildSignature(el, root) {
                    if (el.id) return '#' + el.id;
                    const tag = el.tagName.toLowerCase();
                    const attrKeys = [
                      'data-tab', 'data-subtab', 'data-concept-subtab',
                      'data-req-action', 'data-action', 'data-id', 'data-key',
                      'data-concept-key', 'data-jump-concept', 'data-jump-version',
                      'data-clickable', 'href', 'name'
                    ];
                    const attrs = [];
                    for (const k of attrKeys) {
                      if (el.hasAttribute(k)) {
                        attrs.push(k + '=' + el.getAttribute(k));
                      }
                    }
                    if (attrs.length > 0) {
                      return tag + '[' + attrs.join('][') + ']';
                    }
                    const pathParts = [];
                    let node = el;
                    while (node && node !== root) {
                      const parent = node.parentElement;
                      let idx = 0;
                      if (parent) {
                        const siblings = Array.from(parent.children).filter(c => c.tagName === node.tagName);
                        idx = siblings.indexOf(node);
                      }
                      pathParts.unshift(node.tagName.toLowerCase() + ':' + idx);
                      node = parent;
                    }
                    return pathParts.join('>') + '|' + (el.innerText || '').trim().slice(0, 24);
                  }

                  function describeElement(el, sig) {
                    const tag = el.tagName.toLowerCase();
                    const text = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim().slice(0, 40);
                    return tag + ' (' + sig + (text ? ', text="' + text + '"' : '') + ')';
                  }

                  const nodes = panel.querySelectorAll('button, a, select, .clickable-row, [data-clickable]');
                  for (const el of nodes) {
                    if (!isVisible(el)) continue;
                    const sig = buildSignature(el, panel);
                    if (visited.has(sig)) continue;

                    const text = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
                    if (el.hasAttribute('data-danger') || el.closest('[data-danger]')) {
                      return { signature: sig, skip: true };
                    }
                    if (text.includes('删除')) {
                      return { signature: sig, skip: true };
                    }

                    if (el.tagName === 'SELECT') {
                      if (el.closest('form')) {
                        return { signature: sig, skip: true };
                      }
                      const enabledOptions = Array.from(el.options).filter(o => !o.disabled);
                      const alt = enabledOptions.find(o => o.value !== el.value);
                      if (!alt) {
                        return { signature: sig, skip: true };
                      }
                      el.setAttribute('data-smoke-target', '1');
                      return {
                        signature: sig,
                        skip: false,
                        tagName: 'SELECT',
                        description: describeElement(el, sig),
                        originalValue: el.value,
                        alternateOptionValue: alt.value
                      };
                    }

                    el.setAttribute('data-smoke-target', '1');
                    return {
                      signature: sig,
                      skip: false,
                      tagName: el.tagName,
                      description: describeElement(el, sig),
                      originalValue: null,
                      alternateOptionValue: null
                    };
                  }
                  return null;
                }
                """, List.of(panelSelector, new ArrayList<>(visitedSignatures)));

        if (raw == null) {
            return null;
        }
        boolean skip = Boolean.TRUE.equals(raw.get("skip"));
        return new CandidateElement(
                (String) raw.get("signature"),
                skip,
                (String) raw.get("tagName"),
                (String) raw.get("description"),
                (String) raw.get("originalValue"),
                (String) raw.get("alternateOptionValue")
        );
    }

    @SuppressWarnings("unchecked")
    private static List<TabMeta> discoverTopTabs(Page page) {
        List<Map<String, Object>> rawList = (List<Map<String, Object>>) page.evaluate("""
                () => Array.from(document.querySelectorAll('header .tab-nav [data-tab]')).map(btn => ({
                  key: btn.getAttribute('data-tab'),
                  label: (btn.innerText || btn.textContent || '').trim(),
                  active: btn.classList.contains('active')
                }))
                """);
        List<TabMeta> result = new ArrayList<>(rawList.size());
        for (Map<String, Object> item : rawList) {
            result.add(new TabMeta(
                    (String) item.get("key"),
                    (String) item.get("label"),
                    Boolean.TRUE.equals(item.get("active"))
            ));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<SubtabMeta> discoverSubtabs(Page page, String topPaneSelector) {
        List<Map<String, Object>> rawList = (List<Map<String, Object>>) page.evaluate("""
                (topSel) => {
                  const topPane = document.querySelector(topSel);
                  if (!topPane) return [];
                  const buttons = topPane.querySelectorAll('.subtab-nav button');
                  const out = [];
                  for (const btn of buttons) {
                    const label = (btn.innerText || btn.textContent || '').trim();
                    const active = btn.classList.contains('active');
                    let btnSel = null;
                    let paneSel = null;
                    if (btn.hasAttribute('data-subtab')) {
                      const val = btn.getAttribute('data-subtab');
                      btnSel = topSel + " .subtab-nav button[data-subtab='" + val + "']";
                      paneSel = '#subtab-' + val;
                    } else if (btn.hasAttribute('data-concept-subtab')) {
                      const val = btn.getAttribute('data-concept-subtab');
                      btnSel = topSel + " .subtab-nav button[data-concept-subtab='" + val + "']";
                      paneSel = '#concept-subtab-' + val;
                    } else {
                      for (const attr of btn.attributes) {
                        if (attr.name.startsWith('data-') && attr.name.endsWith('-subtab')) {
                          const prefix = attr.name.slice('data-'.length, -'-subtab'.length);
                          btnSel = topSel + " .subtab-nav button[" + attr.name + "='" + attr.value + "']";
                          paneSel = '#' + prefix + '-subtab-' + attr.value;
                          break;
                        }
                      }
                    }
                    if (btnSel && paneSel) {
                      out.push({
                        label,
                        active,
                        buttonSelector: btnSel,
                        paneSelector: paneSel,
                        buttonDescription: 'button (' + btnSel + ', text="' + label + '")'
                      });
                    }
                  }
                  return out;
                }
                """, topPaneSelector);

        List<SubtabMeta> result = new ArrayList<>(rawList.size());
        for (Map<String, Object> item : rawList) {
            result.add(new SubtabMeta(
                    (String) item.get("label"),
                    Boolean.TRUE.equals(item.get("active")),
                    (String) item.get("buttonSelector"),
                    (String) item.get("paneSelector"),
                    (String) item.get("buttonDescription")
            ));
        }
        return result;
    }

    private static List<TabMeta> orderNonActiveFirst(List<TabMeta> tabs) {
        List<TabMeta> ordered = new ArrayList<>(tabs.size());
        for (TabMeta t : tabs) {
            if (!t.active()) {
                ordered.add(t);
            }
        }
        for (TabMeta t : tabs) {
            if (t.active()) {
                ordered.add(t);
            }
        }
        return ordered;
    }

    private static List<SubtabMeta> orderNonActiveSubtabsFirst(List<SubtabMeta> subtabs) {
        List<SubtabMeta> ordered = new ArrayList<>(subtabs.size());
        for (SubtabMeta s : subtabs) {
            if (!s.active()) {
                ordered.add(s);
            }
        }
        for (SubtabMeta s : subtabs) {
            if (s.active()) {
                ordered.add(s);
            }
        }
        return ordered;
    }

    private static String captureDomFingerprint(Page page) {
        return (String) page.evaluate("""
                () => {
                  const parts = [];
                  parts.push('hash:' + window.location.hash);
                  document.querySelectorAll('.tab-btn, .subtab-btn').forEach(b => {
                    const key = b.getAttribute('data-tab')
                      || b.getAttribute('data-subtab')
                      || b.getAttribute('data-concept-subtab')
                      || (b.textContent || '').trim();
                    parts.push('nav:' + key + '=' + b.classList.contains('active'));
                  });
                  document.querySelectorAll(
                    '.tab-pane, .subtab-pane, #concept-subtab-list, #concept-subtab-tree, ' +
                    '#concept-list-panel, #concept-detail-panel, #global-alert, #call-result-box'
                  ).forEach(el => {
                    parts.push('vis:' + (el.id || el.className) + '=' + !el.classList.contains('hidden'));
                  });
                  document.querySelectorAll('details').forEach((d, idx) => {
                    parts.push('det:' + (d.getAttribute('data-log-id') || idx) + '=' + d.open);
                  });
                  const main = document.querySelector('main');
                  if (main) {
                    parts.push('text:' + main.innerText);
                  }
                  return parts.join('|');
                }
                """);
    }

    private static AssertionError failWithScreenshot(
            Page page,
            SmokeTracker tracker,
            String scenario,
            Throwable cause) {
        Path screenshotPath = saveFailureScreenshot(page, scenario);
        String detail = String.format(
                "%n[页面自动冒烟测试失败]%n"
                        + "  所在页签 : %s%n"
                        + "  目标元素 : %s%n"
                        + "  问题原因 : %s%n"
                        + "  现场截图 : %s%n",
                tracker.currentSection(),
                tracker.currentElement(),
                cause.getMessage(),
                screenshotPath != null ? screenshotPath.toAbsolutePath() : "(截图保存失败)"
        );
        log.error("{}", detail);
        AssertionError err = new AssertionError(detail, cause);
        return err;
    }

    private static Path saveFailureScreenshot(Page page, String scenario) {
        try {
            Path targetDir = resolveServerTargetDir();
            Files.createDirectories(targetDir);
            String filename = "ui-smoke-failure-" + scenario + "-" + LocalDateTime.now().format(TS_FMT) + ".png";
            Path out = targetDir.resolve(filename);
            page.screenshot(new Page.ScreenshotOptions().setPath(out).setFullPage(true));
            return out;
        } catch (Exception ex) {
            log.warn("Failed to capture failure screenshot: {}", ex.getMessage());
            return null;
        }
    }

    private static String formatSmokeSummaryReport(
            String browserLabel,
            int api2xxCount,
            int totalInteractions,
            Map<String, Integer> countBySection) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== 页面自动冒烟测试统计报告 ===\n");
        sb.append("浏览器引擎 : ").append(browserLabel).append('\n');
        sb.append("接口 2xx 数: ").append(api2xxCount).append('\n');
        sb.append("总交互次数 : ").append(totalInteractions).append('\n');
        sb.append("各页签点击统计:\n");
        for (Map.Entry<String, Integer> entry : countBySection.entrySet()) {
            sb.append("  - ").append(entry.getKey()).append(" : ").append(entry.getValue()).append(" 个元素\n");
        }
        return sb.toString();
    }

    private static void writeSmokeReport(String content) {
        try {
            Path targetDir = resolveServerTargetDir();
            Files.createDirectories(targetDir);
            Files.writeString(targetDir.resolve("ui-smoke-report.txt"), content);
        } catch (IOException ex) {
            log.warn("Failed to write ui-smoke-report.txt: {}", ex.getMessage());
        }
    }

    private static Path resolveServerTargetDir() {
        Path cwd = Path.of("").toAbsolutePath();
        if (Files.isDirectory(cwd.resolve("server"))) {
            return cwd.resolve("server").resolve("target");
        }
        return cwd.resolve("target");
    }

    private static void installPlaywrightBrowserInSubprocess(String browserName)
            throws IOException, InterruptedException {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-cp",
                System.getProperty("java.class.path"),
                "com.microsoft.playwright.CLI",
                "install",
                browserName
        ).inheritIO();
        pb.environment().putIfAbsent("PLAYWRIGHT_DOWNLOAD_HOST", "https://npmmirror.com/mirrors/playwright");
        Process process = pb.start();
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("Playwright " + browserName + " install exited with code " + exit);
        }
    }

    private static String firstLine(String msg) {
        if (msg == null) {
            return "";
        }
        int idx = msg.indexOf('\n');
        return idx >= 0 ? msg.substring(0, idx) : msg;
    }

    private record TabMeta(String key, String label, boolean active) {
    }

    private record SubtabMeta(
            String label,
            boolean active,
            String buttonSelector,
            String paneSelector,
            String buttonDescription
    ) {
    }

    private record CandidateElement(
            String signature,
            boolean skip,
            String tagName,
            String description,
            String originalValue,
            String alternateOptionValue
    ) {
    }

    private static final class SmokeTracker {

        private final Page page;
        private final List<String> jsErrors = new CopyOnWriteArrayList<>();
        private final List<String> failedRequests = new CopyOnWriteArrayList<>();
        private final List<String> non2xxApiResponses = new CopyOnWriteArrayList<>();
        private final AtomicInteger apiRequestCount = new AtomicInteger();
        private final AtomicInteger inFlightApiCount = new AtomicInteger();

        private volatile String currentSection = "初始化";
        private volatile String currentElement = "-";

        SmokeTracker(Page page, String baseUrl) {
            this.page = page;
            page.onDialog(Dialog::dismiss);
            page.onPageError(err -> jsErrors.add(
                    "[" + currentSection + " | " + currentElement + "] Uncaught JS Error: " + err
            ));
            page.onConsoleMessage(msg -> {
                if ("error".equalsIgnoreCase(msg.type())) {
                    jsErrors.add(
                            "[" + currentSection + " | " + currentElement + "] console.error: " + msg.text()
                    );
                }
            });
            page.onRequest(req -> {
                if (req.url().contains("/api/")) {
                    apiRequestCount.incrementAndGet();
                    inFlightApiCount.incrementAndGet();
                }
            });
            page.onRequestFinished(req -> {
                if (req.url().contains("/api/")) {
                    inFlightApiCount.updateAndGet(v -> Math.max(0, v - 1));
                }
            });
            page.onRequestFailed(req -> {
                if (req.url().contains("/api/")) {
                    inFlightApiCount.updateAndGet(v -> Math.max(0, v - 1));
                }
                failedRequests.add(
                        "[" + currentSection + " | " + currentElement + "] "
                                + req.method() + " " + req.url() + " -> " + req.failure()
                );
            });
            page.onResponse(resp -> {
                String url = resp.url();
                int status = resp.status();
                if (url.contains("/api/")) {
                    if (status < 200 || status >= 300) {
                        non2xxApiResponses.add(
                                "[" + currentSection + " | " + currentElement + "] "
                                        + resp.request().method() + " " + url + " -> HTTP " + status
                        );
                    }
                } else if (url.startsWith(baseUrl) && status >= 400) {
                    failedRequests.add(
                            "[" + currentSection + " | " + currentElement + "] Static asset "
                                    + url + " -> HTTP " + status
                    );
                }
            });
        }

        void setContext(String section, String element) {
            this.currentSection = section;
            this.currentElement = element;
        }

        String currentSection() {
            return currentSection;
        }

        String currentElement() {
            return currentElement;
        }

        int totalApiRequests() {
            return apiRequestCount.get();
        }

        void waitForSettled() {
            page.waitForTimeout(60);
            long deadline = System.currentTimeMillis() + 5_000L;
            while (inFlightApiCount.get() > 0 && System.currentTimeMillis() < deadline) {
                page.waitForTimeout(25);
            }
            page.waitForTimeout(40);
        }

        void assertHealthy() {
            if (!jsErrors.isEmpty()) {
                fail("检测到前端 JS 报错: " + String.join(" ; ", jsErrors));
            }
            if (!failedRequests.isEmpty()) {
                fail("检测到失败的网络请求: " + String.join(" ; ", failedRequests));
            }
            if (!non2xxApiResponses.isEmpty()) {
                fail("检测到非 2xx 接口响应: " + String.join(" ; ", non2xxApiResponses));
            }
        }
    }
}
