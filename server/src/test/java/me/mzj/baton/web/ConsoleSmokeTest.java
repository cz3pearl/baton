package me.mzj.baton.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Dialog;
import com.microsoft.playwright.Download;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.progress.BatonProgressProperties;
import me.mzj.baton.progress.DeliveryChecker;
import me.mzj.baton.progress.DeliveryNote;
import me.mzj.baton.progress.ImplementationPlan;
import me.mzj.baton.progress.PlanReader;
import me.mzj.baton.progress.ProgressService;
import me.mzj.baton.workbench.BatonWorkbenchProperties;
import me.mzj.baton.workbench.WorkbenchService;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@Tag("ui-smoke")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:baton_ui_smoke;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        }
)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConsoleSmokeTest {

    private static final Logger log = LoggerFactory.getLogger(ConsoleSmokeTest.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final String ISOLATED_SMOKE_DB = "baton_ui_smoke";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static Playwright playwright;
    private static Browser browser;
    private static String browserSourceLabel;

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private WorkbenchService workbenchService;

    @Autowired
    private ProgressService progressService;

    @Autowired
    private BatonProgressProperties progressProperties;

    @Autowired
    private BatonWorkbenchProperties workbenchProperties;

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
        try (BrowserContext context = browser.newContext(
                new Browser.NewContextOptions().setAcceptDownloads(true));
             Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);

            try {
                tracker.setContext("初始加载", "页面根节点");
                page.navigate(baseUrl + "/index.html");
                tracker.waitForSettled();
                tracker.assertHealthy();

                // 1. B21 & P.3 顶栏 7 页签顺序与独立“类型库”页签移除核对
                List<TabMeta> topTabs = discoverTopTabs(page);
                assertThat(topTabs).extracting(TabMeta::key)
                        .containsExactly(
                                "requirements",
                                "concepts",
                                "executions",
                                "ai-models",
                                "progress",
                                "workbench",
                                "legacy-concepts"
                        );
                assertThat(topTabs).extracting(TabMeta::label)
                        .containsExactly(
                                "需求管理",
                                "概念定义",
                                "执行",
                                "AI模型",
                                "构建进度",
                                "验证台",
                                "旧概念（只读）"
                        );
                assertThat(page.locator("header .tab-nav button[data-tab='type-library']").count()).isZero();
                assertThat(page.locator("#tab-type-library").count()).isZero();
                assertThat(page.locator("header .tab-nav").innerText()).doesNotContain("类型库");

                // 2. B21 点击顶栏「概念定义」打开新类型库，子页签切换写回 #concepts / #concepts/designs
                tracker.setContext("顶部导航", "button.tab-btn[data-tab=\"concepts\"] (概念定义)");
                clickAndRequireReaction(page, tracker, page.locator("header .tab-nav button[data-tab='concepts']"));
                assertThat(page.locator("#tab-concepts").isVisible())
                        .as("点击「概念定义」后应打开新类型库面板 #tab-concepts")
                        .isTrue();
                assertThat(page.locator("#tl-subtab-types").isVisible()).isTrue();
                assertThat(page.locator("#tab-legacy-concepts").isVisible()).isFalse();
                assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#concepts");

                clickAndRequireReaction(page, tracker,
                        page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='designs']"));
                assertThat(page.locator("#tl-subtab-designs").isVisible()).isTrue();
                assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#concepts/designs");

                clickAndRequireReaction(page, tracker,
                        page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='types']"));
                assertThat(page.locator("#tl-subtab-types").isVisible()).isTrue();
                assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#concepts");

                // 3. B21 & B22 切到顶栏末尾「旧概念（只读）」，核对只读横幅与写操作/AI 提示包入口彻底移除
                tracker.setContext("顶部导航", "button.tab-btn[data-tab=\"legacy-concepts\"] (旧概念（只读）)");
                clickAndRequireReaction(page, tracker,
                        page.locator("header .tab-nav button[data-tab='legacy-concepts']"));
                assertThat(page.locator("#tab-legacy-concepts").isVisible())
                        .as("点击「旧概念（只读）」后 #tab-legacy-concepts 面板应可见")
                        .isTrue();
                assertThat(page.locator("#concept-list-panel").isVisible())
                        .as("概念列表面板 #concept-list-panel 应可见")
                        .isTrue();
                assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#legacy-concepts/list");

                Locator readonlyBanner = page.locator("#legacy-concepts-readonly-banner");
                assertThat(readonlyBanner.isVisible()).isTrue();
                assertThat(readonlyBanner.innerText().trim()).isEqualTo("旧模块只读，新定义请在“概念定义”中进行。");

                assertThat(page.locator("#btn-concept-import").count()).isZero();
                assertThat(page.locator("#btn-concept-copy-ai-all").count()).isZero();
                assertThat(page.locator("#btn-concept-copy-ai-one").count()).isZero();
                assertThat(page.locator("#concept-list-copy-tip").count()).isZero();
                assertThat(page.locator("#concept-detail-copy-tip").count()).isZero();
                assertThat(page.locator("#concept-import-modal").count()).isZero();
                assertThat(page.locator("#tab-legacy-concepts button")
                        .filter(new Locator.FilterOptions().setHasText("导入")).count()).isZero();
                assertThat(page.locator("#tab-legacy-concepts button")
                        .filter(new Locator.FilterOptions().setHasText("复制给 AI")).count()).isZero();

                // 4. B22 核对“导出全部”正常下载且包含 goal 与 effect
                tracker.setContext("旧概念（只读） / 概念列表", "button#btn-concept-export-all (导出全部)");
                Download exportAllDl = page.waitForDownload(
                        () -> page.locator("#btn-concept-export-all").click());
                tracker.waitForSettled();
                tracker.assertHealthy();
                assertThat(exportAllDl.suggestedFilename())
                        .startsWith("baton-concepts-")
                        .endsWith(".json");
                JsonNode exportedAllJson = JSON.readTree(
                        Files.readString(exportAllDl.path(), StandardCharsets.UTF_8));
                assertThat(exportedAllJson.path("format").asText()).isEqualTo("baton-concepts/1");
                assertThat(exportedAllJson.path("concepts")).hasSize(2);

                // 5. B22 点击「目标」行打开详情，核对版本历史、单个导出与横幅保持可见
                tracker.setContext("旧概念（只读） / 概念列表", "tr.clickable-row[data-concept-key=\"goal\"] (目标)");
                Locator goalRow = page.locator("#concepts-tbody tr.clickable-row")
                        .filter(new Locator.FilterOptions().setHasText("目标"))
                        .first();
                assertThat(goalRow.isVisible()).as("概念列表中应显示「目标」行").isTrue();
                clickAndRequireReaction(page, tracker, goalRow);

                assertThat(page.locator("#concept-detail-panel").isVisible())
                        .as("点击「目标」后应打开概念详情面板")
                        .isTrue();
                assertThat(readonlyBanner.isVisible()).isTrue();
                assertThat(page.locator("#concept-detail-name").innerText().trim()).isEqualTo("目标");
                assertThat(page.locator("#concept-detail-key").innerText().trim()).isEqualTo("goal");
                assertThat(page.locator("#concept-detail-versions-tbody").innerText()).contains("v1");

                tracker.setContext("旧概念（只读） / 概念详情(目标)", "button#btn-concept-export-one (导出)");
                Download exportOneDl = page.waitForDownload(
                        () -> page.locator("#btn-concept-export-one").click());
                tracker.waitForSettled();
                tracker.assertHealthy();
                assertThat(exportOneDl.suggestedFilename())
                        .startsWith("baton-concepts-goal-")
                        .endsWith(".json");

                // 6. B22 在详情里点击 "作用 v1"，跳到「作用」的详情
                tracker.setContext("旧概念（只读） / 概念详情(目标)", "button.link-jump-btn (作用 v1)");
                Locator effectJumpBtn = page.locator("#concept-detail-elements-tbody button")
                        .filter(new Locator.FilterOptions().setHasText("作用 v1"))
                        .first();
                assertThat(effectJumpBtn.isVisible()).as("目标 v1 要素表中应显示可点击的「作用 v1」").isTrue();
                clickAndRequireReaction(page, tracker, effectJumpBtn);

                assertThat(page.locator("#concept-detail-name").innerText().trim()).isEqualTo("作用");
                assertThat(page.locator("#concept-detail-key").innerText().trim()).isEqualTo("effect");
                assertThat(page.locator("#concept-detail-referenced-by").innerText()).contains("目标 v1");

                // 7. B21 & B22 切到拆解树，看到 目标 -> 作用 -> 现状、期望，且横幅保持可见、地址写回 #legacy-concepts/tree
                tracker.setContext("旧概念（只读）", "button[data-concept-subtab=\"tree\"] (拆解树)");
                Locator treeSubtabBtn = page.locator("#tab-legacy-concepts button[data-concept-subtab='tree']");
                clickAndRequireReaction(page, tracker, treeSubtabBtn);

                assertThat(page.locator("#concept-subtab-tree").isVisible())
                        .as("点击「拆解树」后 #concept-subtab-tree 面板应可见")
                        .isTrue();
                assertThat(readonlyBanner.isVisible()).isTrue();
                assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#legacy-concepts/tree");
                String treeText = page.locator("#concept-tree-container").innerText();
                int idxGoal = treeText.indexOf("目标");
                int idxEffect = treeText.indexOf("作用", idxGoal + 1);
                int idxCurrent = treeText.indexOf("现状", idxEffect + 1);
                int idxExpected = treeText.indexOf("期望", idxCurrent + 1);
                assertThat(idxGoal).as("拆解树应包含根节点「目标」: " + treeText).isGreaterThanOrEqualTo(0);
                assertThat(idxEffect).as("拆解树应在「目标」下包含「作用」: " + treeText).isGreaterThan(idxGoal);
                assertThat(idxCurrent).as("拆解树应在「作用」下包含「现状」: " + treeText).isGreaterThan(idxEffect);
                assertThat(idxExpected).as("拆解树应在「作用」下包含「期望」: " + treeText).isGreaterThan(idxCurrent);

                clickAndRequireReaction(page, tracker,
                        page.locator("#tab-legacy-concepts button[data-concept-subtab='list']"));
                assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#legacy-concepts/list");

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
    void entrySwitchInitialHashRoutesAndLegacyWriteEndpointsReturn410WithoutMutatingConceptTables() throws Exception {
        verifyIsolatedH2SmokeGuard();
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newHttpClient();

        try (BrowserContext context = browser.newContext()) {
            // 1. B21 初次加载地址路由表核对（每个地址以全新 Page 初次加载）
            for (String hash : List.of(
                    "#concepts",
                    "#concepts/types",
                    "#concepts/list",
                    "#concepts/tree",
                    "#type-library",
                    "#type-library/types")) {
                assertInitialHashOpensNewTypeLibrarySubtab(context, baseUrl, hash, "types");
            }
            for (String hash : List.of("#concepts/designs", "#type-library/designs")) {
                assertInitialHashOpensNewTypeLibrarySubtab(context, baseUrl, hash, "designs");
            }
            for (String hash : List.of("#executions", "#executions/detail")) {
                assertInitialHashOpensExecutionsTab(context, baseUrl, hash);
            }
            ImplementationPlan currentPlan = readCurrentImplementationPlan();
            for (String hash : List.of("#progress", "#progress/")) {
                assertInitialHashOpensProgressOverview(context, baseUrl, hash);
            }
            for (String stepId : List.of("0.5.1", "2.9a", "P.1a")) {
                ImplementationPlan.PlanStep expectedStep = currentPlan.stepsById().get(stepId);
                assertThat(expectedStep).as("计划中应存在步骤 " + stepId).isNotNull();
                assertInitialHashOpensProgressStepDetail(
                        context,
                        baseUrl,
                        "#progress/" + stepId,
                        stepId + " · " + expectedStep.shortTitle()
                );
            }
            for (String hash : List.of("#legacy-concepts", "#legacy-concepts/list")) {
                assertInitialHashOpensLegacyConceptsSubtab(context, baseUrl, hash, "list");
            }
            assertInitialHashOpensLegacyConceptsSubtab(context, baseUrl, "#legacy-concepts/tree", "tree");

            // 2. B21 地址只在初次加载时解析（无 hashchange 监听）
            try (Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    tracker.setContext("初次加载 #concepts", "window.location.hash");
                    page.navigate(baseUrl + "/index.html#concepts");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#tab-concepts").isVisible()).isTrue();
                    assertThat(page.locator("#tab-executions").isVisible()).isFalse();
                    assertThat(page.locator("#tab-progress").isVisible()).isFalse();
                    assertThat(page.locator("#tab-legacy-concepts").isVisible()).isFalse();

                    page.evaluate("() => { window.location.hash = '#legacy-concepts/tree'; }");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#tab-concepts").isVisible())
                            .as("页面已加载后直接改 hash 不应触发跨页签跳转（不监听 hashchange）")
                            .isTrue();
                    assertThat(page.locator("#tab-legacy-concepts").isVisible()).isFalse();

                    page.evaluate("() => { window.location.hash = '#executions'; }");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#tab-concepts").isVisible())
                            .as("页面已加载后将 hash 改为 #executions 不应触发跨页签跳转（不监听 hashchange）")
                            .isTrue();
                    assertThat(page.locator("#tab-executions").isVisible()).isFalse();

                    page.evaluate("() => { window.location.hash = '#progress'; }");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#tab-concepts").isVisible())
                            .as("页面已加载后将 hash 改为 #progress 不应触发跨页签跳转（不监听 hashchange）")
                            .isTrue();
                    assertThat(page.locator("#tab-progress").isVisible()).isFalse();

                    page.evaluate("() => { window.location.hash = '#progress/3.2'; }");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#tab-concepts").isVisible())
                            .as("页面已加载后将 hash 改为 #progress/3.2 不应触发跨页签跳转（不监听 hashchange）")
                            .isTrue();
                    assertThat(page.locator("#tab-progress").isVisible()).isFalse();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "initial-hash-only", t);
                }
            }
        }

        // 3. B22 服务端三个关闭接口一律返回 410 Gone (LEGACY_CONCEPT_READ_ONLY)，且 concept_* 三表行数零变化
        long defBefore = countTableRows("concept_definition");
        long verBefore = countTableRows("concept_version");
        long elemBefore = countTableRows("concept_element");
        assertThat(defBefore).isEqualTo(2L);
        assertThat(verBefore).isEqualTo(2L);
        assertThat(elemBefore).isEqualTo(9L);

        String attemptImportBody = """
                {
                  "text": "{\"format\":\"baton-concepts/1\",\"concepts\":[{\"key\":\"effect\",\"name\":\"作用\",\"baseVersion\":1,\"changeNote\":\"尝试写入已只读旧概念\",\"template\":\"从{current_state}到{expected_state}的可观察变化。\",\"elements\":[{\"key\":\"current_state\",\"name\":\"现状\",\"kind\":\"DESCRIBED\",\"description\":\"变化的起点\",\"criterion\":\"篡改判据\",\"termination\":\"UNDECIDED\"},{\"key\":\"expected_state\",\"name\":\"期望\",\"kind\":\"DESCRIBED\",\"description\":\"变化的终点\",\"criterion\":\"能度量\",\"termination\":\"UNDECIDED\"}]}]}"
                }
                """;

        assertLegacyEndpointReturns410Gone(http,
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/concept-io/ai-pack")).GET().build(),
                "/api/concept-io/ai-pack");
        assertLegacyEndpointReturns410Gone(http,
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/concept-io/ai-pack?concept=effect")).GET().build(),
                "/api/concept-io/ai-pack");
        assertLegacyEndpointReturns410Gone(http,
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/concept-io/import/preview"))
                        .header("Content-Type", "application/json;charset=UTF-8")
                        .POST(HttpRequest.BodyPublishers.ofString(attemptImportBody, StandardCharsets.UTF_8))
                        .build(),
                "/api/concept-io/import/preview");
        assertLegacyEndpointReturns410Gone(http,
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/concept-io/import"))
                        .header("Content-Type", "application/json;charset=UTF-8")
                        .POST(HttpRequest.BodyPublishers.ofString(attemptImportBody, StandardCharsets.UTF_8))
                        .build(),
                "/api/concept-io/import");

        assertThat(countTableRows("concept_definition")).isEqualTo(defBefore);
        assertThat(countTableRows("concept_version")).isEqualTo(verBefore);
        assertThat(countTableRows("concept_element")).isEqualTo(elemBefore);
    }

    private static void assertInitialHashOpensNewTypeLibrarySubtab(
            BrowserContext context,
            String baseUrl,
            String hash,
            String expectedSubtab) {
        try (Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);
            try {
                tracker.setContext("初次加载路由 " + hash, "document");
                page.navigate(baseUrl + "/index.html" + hash);
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(isElementActive(page, "header .tab-nav button[data-tab='concepts']"))
                        .as("初次加载 " + hash + " 应激活顶栏「概念定义」").isTrue();
                assertThat(page.locator("#tab-concepts").isVisible())
                        .as("初次加载 " + hash + " 应打开新类型库 #tab-concepts").isTrue();
                assertThat(page.locator("#tab-legacy-concepts").isVisible())
                        .as("初次加载 " + hash + " 不应显示旧概念面板").isFalse();
                if ("designs".equals(expectedSubtab)) {
                    assertThat(page.locator("#tl-subtab-designs").isVisible())
                            .as("初次加载 " + hash + " 应显示设计与草稿子页签").isTrue();
                    assertThat(page.locator("#tl-subtab-types").isVisible()).isFalse();
                } else {
                    assertThat(page.locator("#tl-subtab-types").isVisible())
                            .as("初次加载 " + hash + " 应显示类型浏览子页签").isTrue();
                    assertThat(page.locator("#tl-subtab-designs").isVisible()).isFalse();
                }
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "initial-route-tl", t);
            }
        }
    }

    private static void assertInitialHashOpensExecutionsTab(
            BrowserContext context,
            String baseUrl,
            String hash) {
        try (Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);
            try {
                tracker.setContext("初次加载路由 " + hash, "document");
                page.navigate(baseUrl + "/index.html" + hash);
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(isElementActive(page, "header .tab-nav button[data-tab='executions']"))
                        .as("初次加载 " + hash + " 应激活顶栏「执行」").isTrue();
                assertThat(page.locator("#tab-executions").isVisible())
                        .as("初次加载 " + hash + " 应打开执行面板 #tab-executions").isTrue();
                assertThat(page.locator("#exec-main-view").isVisible())
                        .as("初次加载 " + hash + " 默认应展示执行主视图 #exec-main-view").isTrue();
                assertThat(page.locator("#tab-concepts").isVisible()).isFalse();
                assertThat(page.locator("#tab-requirements").isVisible()).isFalse();
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "initial-route-executions", t);
            }
        }
    }

    private static void assertInitialHashOpensProgressOverview(
            BrowserContext context,
            String baseUrl,
            String hash) {
        try (Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);
            try {
                tracker.setContext("初次加载路由 " + hash, "document");
                page.navigate(baseUrl + "/index.html" + hash);
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(isElementActive(page, "header .tab-nav button[data-tab='progress']"))
                        .as("初次加载 " + hash + " 应激活顶栏「构建进度」").isTrue();
                assertThat(page.locator("#tab-progress").isVisible())
                        .as("初次加载 " + hash + " 应打开构建进度面板 #tab-progress").isTrue();
                assertThat(page.locator("#prog-overview-view").isVisible())
                        .as("初次加载 " + hash + " 应显示总览视图 #prog-overview-view").isTrue();
                assertThat(page.locator("#prog-detail-view").isVisible()).isFalse();
                assertThat(page.locator("#prog-milestone-view").isVisible()).isFalse();
                assertThat(page.locator("#prog-step-not-found-panel").isVisible()).isFalse();
                assertThat(page.locator("#prog-milestone-not-found-panel").isVisible()).isFalse();
                assertThat(page.locator("#prog-source-error-panel").isVisible()).isFalse();
                assertThat(page.locator("#tab-requirements").isVisible()).isFalse();
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "initial-route-progress-overview", t);
            }
        }
    }

    private static void assertInitialHashOpensProgressStepDetail(
            BrowserContext context,
            String baseUrl,
            String hash,
            String expectedDetailTitle) {
        try (Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);
            try {
                tracker.setContext("初次加载路由 " + hash, "document");
                page.navigate(baseUrl + "/index.html" + hash);
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(isElementActive(page, "header .tab-nav button[data-tab='progress']"))
                        .as("初次加载 " + hash + " 应激活顶栏「构建进度」").isTrue();
                assertThat(page.locator("#tab-progress").isVisible())
                        .as("初次加载 " + hash + " 应打开构建进度面板 #tab-progress").isTrue();
                assertThat(page.locator("#prog-detail-view").isVisible())
                        .as("初次加载 " + hash + " 应直接打开步骤详情视图 #prog-detail-view 且不被 loadAll() 重置回总览").isTrue();
                assertThat(page.locator("#prog-overview-view").isVisible()).isFalse();
                assertThat(page.locator("#prog-milestone-view").isVisible()).isFalse();
                assertThat(page.locator("#prog-step-not-found-panel").isVisible()).isFalse();
                assertThat(page.locator("#prog-milestone-not-found-panel").isVisible()).isFalse();
                assertThat(page.locator("#prog-source-error-panel").isVisible()).isFalse();
                assertThat(page.locator("#prog-detail-title").innerText().trim())
                        .isEqualTo(expectedDetailTitle);
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "initial-route-progress-detail", t);
            }
        }
    }

    private static void assertInitialHashOpensLegacyConceptsSubtab(
            BrowserContext context,
            String baseUrl,
            String hash,
            String expectedSubtab) {
        try (Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);
            try {
                tracker.setContext("初次加载路由 " + hash, "document");
                page.navigate(baseUrl + "/index.html" + hash);
                tracker.waitForSettled();
                tracker.assertHealthy();

                assertThat(isElementActive(page, "header .tab-nav button[data-tab='legacy-concepts']"))
                        .as("初次加载 " + hash + " 应激活顶栏「旧概念（只读）」").isTrue();
                assertThat(page.locator("#tab-legacy-concepts").isVisible())
                        .as("初次加载 " + hash + " 应打开旧概念面板 #tab-legacy-concepts").isTrue();
                assertThat(page.locator("#tab-concepts").isVisible())
                        .as("初次加载 " + hash + " 不应显示新类型库面板").isFalse();
                assertThat(page.locator("#legacy-concepts-readonly-banner").isVisible()).isTrue();
                assertThat(page.locator("#legacy-concepts-readonly-banner").innerText().trim())
                        .isEqualTo("旧模块只读，新定义请在“概念定义”中进行。");
                if ("tree".equals(expectedSubtab)) {
                    assertThat(page.locator("#concept-subtab-tree").isVisible())
                            .as("初次加载 " + hash + " 应显示拆解树子页签").isTrue();
                    assertThat(page.locator("#concept-subtab-list").isVisible()).isFalse();
                    assertThat(page.locator("#concept-tree-container").innerText()).contains("目标");
                } else {
                    assertThat(page.locator("#concept-subtab-list").isVisible())
                            .as("初次加载 " + hash + " 应显示概念列表子页签").isTrue();
                    assertThat(page.locator("#concept-subtab-tree").isVisible()).isFalse();
                }
            } catch (Throwable t) {
                throw failWithScreenshot(page, tracker, "initial-route-legacy", t);
            }
        }
    }

    private static void assertLegacyEndpointReturns410Gone(
            HttpClient http,
            HttpRequest request,
            String expectedPath) throws Exception {
        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).as(request.method() + " " + request.uri() + " 应返回 410 Gone").isEqualTo(410);
        assertThat(resp.headers().firstValue("Content-Type").orElse(""))
                .containsIgnoringCase("application/json")
                .containsIgnoringCase("UTF-8");
        JsonNode body = JSON.readTree(resp.body());
        List<String> keys = new ArrayList<>();
        body.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactly("code", "error", "status", "path", "requestId");
        assertThat(body.get("code").asText()).isEqualTo(ConceptIoController.READ_ONLY_ERROR_CODE);
        assertThat(body.get("error").asText()).isEqualTo(ConceptIoController.READ_ONLY_ERROR_MESSAGE);
        assertThat(body.get("status").asInt()).isEqualTo(410);
        assertThat(body.get("path").asText()).isEqualTo(expectedPath);
        assertThat(body.get("requestId").asText()).isNotBlank();
    }

    private long countTableRows(String tableName) throws Exception {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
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

    @Test
    @Order(6)
    void typeLibraryReadOnlyTabCoversAllDocumentedBlocksG1ToG5() throws Exception {
        verifyIsolatedH2SmokeGuard();
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newHttpClient();

        try {
            // 1. 经 HTTP 接口导入并定稿两份样例文件（samples.json、goal.json）
            Path samplesDir = findRepoRoot().resolve("docs/design/types");
            importAndFinalizeDesignFileViaHttp(http, baseUrl, samplesDir.resolve("samples.json"));
            importAndFinalizeDesignFileViaHttp(http, baseUrl, samplesDir.resolve("goal.json"));

            // 2. 构造级联升版（def/sample/basic/person -> @2，触发 def/sample/list/team 自动级联到 @2）
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"人升二版\"}");
            JsonNode personDraftRes = httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"人升二版\",\"identifier\":\"def/sample/basic/person\"}");
            ObjectNode personEntry = ((ObjectNode) personDraftRes.get("entry")).deepCopy();
            personEntry.put("description", "一个人的基本信息（第二版扩展）。");
            ObjectNode savePersonReq = NF.objectNode();
            savePersonReq.put("design", "人升二版");
            savePersonReq.set("entry", personEntry);
            httpPutJson200(http, baseUrl, "/api/type-library/drafts", JSON.writeValueAsString(savePersonReq));
            JsonNode personFinRes = httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                    "{\"design\":\"人升二版\"}");
            assertThat(personFinRes.path("finalized").asBoolean()).isTrue();

            // 3. 构造落后态与不再推荐：先用暂挂草稿挡住 def/goal/effect，升版 def/goal/indicator 到 @2 并标不再推荐，再放弃暂挂设计
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"暂挂挡级联\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"暂挂挡级联\",\"identifier\":\"def/goal/effect\"}");

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"指标升二版\"}");
            JsonNode indDraftRes = httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"指标升二版\",\"identifier\":\"def/goal/indicator\"}");
            ObjectNode indEntry = ((ObjectNode) indDraftRes.get("entry")).deepCopy();
            indEntry.put("description", "指标第二版描述");
            ObjectNode saveIndReq = NF.objectNode();
            saveIndReq.put("design", "指标升二版");
            saveIndReq.set("entry", indEntry);
            httpPutJson200(http, baseUrl, "/api/type-library/drafts", JSON.writeValueAsString(saveIndReq));
            JsonNode indFinRes = httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                    "{\"design\":\"指标升二版\"}");
            assertThat(indFinRes.path("finalized").asBoolean()).isTrue();

            httpPostJson200(http, baseUrl, "/api/type-library/versions/deprecate",
                    "{\"name\":\"def/goal/indicator@2\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/designs/abandon",
                    "{\"design\":\"暂挂挡级联\"}");

            // 固定 def/goal/indicator@1 的库内定稿时间以便核对 B2/B9 原样显示不做时区换算
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE type_version SET finalized_at = '2026-05-06 07:08:09' "
                        + "WHERE version_no = 1 AND type_id = ("
                        + "SELECT id FROM type_def WHERE full_name = 'def/goal/indicator')");
            }

            // 4. 构造含检查问题的进行中设计“二期草稿验证”（effect 草稿 1 处 V3 + draft_probe 纯草稿 2 处问题，共 3 处）
            //    以及一个 0 问题的进行中设计“通过草稿设计”
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"二期草稿验证\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"二期草稿验证\",\"identifier\":\"def/goal/effect\"}");
            String probeDraftReq = """
                    {
                      "design": "二期草稿验证",
                      "entry": {
                        "identifier": "def/goal/draft_probe",
                        "name": "草稿探针",
                        "description": "专属探针检索词",
                        "sentence": "{eff}。",
                        "fields": [
                          {
                            "identifier": "eff",
                            "name": "关联作用",
                            "quantity": "必填",
                            "type": "def/goal/effect"
                          },
                          {
                            "identifier": "num_err",
                            "name": "漏写槽位且类型不匹配",
                            "quantity": "必填",
                            "type": "def/core/number",
                            "description": "数值字段",
                            "field_checks": [
                              { "scope": "本身", "form": "表达式", "content": "{num_err} 等于 \\"文本\\"" }
                            ]
                          }
                        ]
                      }
                    }
                    """;
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", probeDraftReq);

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"通过草稿设计\"}");
            String cleanDraftReq = """
                    {
                      "design": "通过草稿设计",
                      "entry": {
                        "identifier": "def/goal/clean_note",
                        "name": "无错草稿便签",
                        "description": "静态检查通过的草稿",
                        "sentence": "便签：{body}。",
                        "fields": [
                          {
                            "identifier": "body",
                            "name": "正文",
                            "quantity": "必填",
                            "type": "def/core/text",
                            "description": "便签正文"
                          }
                        ]
                      }
                    }
                    """;
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", cleanDraftReq);

            // 先直接取接口原始 JSON，后面逐区块核对页面显示内容严格来自 type-library-pages.md 写明的接口字段
            JsonNode apiTypes = httpGetJson200(http, baseUrl, "/api/type-library/types");
            JsonNode apiEffectV1 = httpGetJson200(http, baseUrl,
                    "/api/type-library/types/detail?name=" + urlEnc("def/goal/effect@1"));
            JsonNode apiEffectDraft = httpGetJson200(http, baseUrl,
                    "/api/type-library/types/detail?name=" + urlEnc("def/goal/effect") + "&view=draft");
            JsonNode apiCleanDraft = httpGetJson200(http, baseUrl,
                    "/api/type-library/types/detail?name=" + urlEnc("def/goal/clean_note"));
            JsonNode apiIndicatorVersions = httpGetJson200(http, baseUrl,
                    "/api/type-library/versions?identifier=" + urlEnc("def/goal/indicator"));
            JsonNode apiTeamVersions = httpGetJson200(http, baseUrl,
                    "/api/type-library/versions?identifier=" + urlEnc("def/sample/list/team"));

            try (BrowserContext context = browser.newContext();
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    tracker.setContext("初始加载", "document");
                    page.navigate(baseUrl + "/index.html");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // ==================== B1 类型总表与筛选栏（G1） ====================
                    tracker.setContext("顶部导航", "button.tab-btn[data-tab='concepts'] (概念定义)");
                    clickAndRequireReaction(page, tracker, page.locator("header .tab-nav button[data-tab='concepts']"));
                    assertThat(page.locator("#tab-concepts").isVisible()).isTrue();
                    assertThat(page.locator("#tl-list-panel").isVisible()).isTrue();

                    int totalTypesCount = apiTypes.path("types").size();
                    assertThat(page.locator("#tl-list-count").innerText())
                            .contains("显示 " + totalTypesCount + " / " + totalTypesCount + " 个类型");

                    // 核对 B1 行字段：def/goal/effect（已定稿 @1、草稿 二期草稿验证、落后）、def/goal/indicator（@2、不再推荐）、def/goal/draft_probe（只有草稿）
                    String effectRowText = page.locator("#tl-types-tbody tr[data-key='def/goal/effect']").innerText();
                    assertThat(effectRowText)
                            .contains("def/goal/effect")
                            .contains("作用")
                            .contains("已定稿")
                            .contains("@1")
                            .contains("草稿")
                            .contains("二期草稿验证")
                            .contains("落后");

                    String indicatorRowText = page.locator("#tl-types-tbody tr[data-key='def/goal/indicator']").innerText();
                    assertThat(indicatorRowText)
                            .contains("def/goal/indicator")
                            .contains("指标")
                            .contains("@2")
                            .contains("不再推荐")
                            .contains("最新");

                    String probeRowText = page.locator("#tl-types-tbody tr[data-key='def/goal/draft_probe']").innerText();
                    assertThat(probeRowText)
                            .contains("def/goal/draft_probe")
                            .contains("草稿探针")
                            .contains("只有草稿")
                            .contains("二期草稿验证");

                    // 核对 B1 前端筛选：按类别“只有草稿”筛选 + 按描述关键词筛选 + 重置筛选
                    page.locator("#tl-filter-category").selectOption("只有草稿");
                    assertThat(page.locator("#tl-types-tbody tr").count()).isEqualTo(2);
                    page.locator("#tl-filter-keyword").fill("专属探针检索词");
                    assertThat(page.locator("#tl-types-tbody tr").count()).isEqualTo(1);
                    assertThat(page.locator("#tl-types-tbody").innerText()).contains("def/goal/draft_probe");
                    assertThat(page.locator("#btn-tl-filter-reset").isDisabled()).isFalse();
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-filter-reset"));
                    assertThat(page.locator("#tl-list-count").innerText())
                            .contains("显示 " + totalTypesCount + " / " + totalTypesCount + " 个类型");

                    // ==================== B2 详情顶栏与版本/草稿切换器 + B4/B5/B6/B7/B8（G1、G2、G3、G5） ====================
                    tracker.setContext("类型库 / 总表", "tr[data-key='def/goal/effect']");
                    clickAndRequireReaction(page, tracker, page.locator("#tl-types-tbody tr[data-key='def/goal/effect']"));
                    assertThat(page.locator("#tl-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-detail-name").innerText().trim())
                            .isEqualTo(apiEffectV1.path("definition").path("name").asText());
                    assertThat(page.locator("#tl-detail-id").innerText().trim())
                            .isEqualTo(apiEffectV1.path("identifier").asText());
                    assertThat(page.locator("#tl-detail-meta").innerText())
                            .contains("已定稿")
                            .contains("当前查看 @1")
                            .contains("升级原因：" + apiEffectV1.path("selected").path("upgrade_reason").asText())
                            .contains("落后");
                    // 已定稿视图下 B3 检查结果必须隐藏
                    assertThat(page.locator("#tl-section-check").isVisible()).isFalse();

                    // B4 定义句：按字段名显示 + 原文
                    assertThat(page.locator("#tl-section-sentence").isVisible()).isTrue();
                    assertThat(page.locator("#tl-sentence-display").innerText().trim())
                            .isEqualTo(apiEffectV1.path("sentence_display").asText());
                    assertThat(page.locator("#tl-sentence-raw").innerText().trim())
                            .isEqualTo(apiEffectV1.path("definition").path("sentence").asText());

                    // B5 依据参数：$beneficiaries、$observables
                    assertThat(page.locator("#tl-section-params").isVisible()).isTrue();
                    String paramsText = page.locator("#tl-params-tbody").innerText();
                    assertThat(paramsText)
                            .contains("受益者")
                            .contains("$beneficiaries")
                            .contains("观察项")
                            .contains("$observables")
                            .contains("def/core/text");

                    // B6 字段：列表规格、引用目标、传参、动态类型、描述、字段校验
                    assertThat(page.locator("#tl-section-fields").isVisible()).isTrue();
                    String fieldsText = page.locator("#tl-fields-tbody").innerText();
                    assertThat(fieldsText)
                            .contains("列表（至少 1 项，不限最多）")
                            .contains("引用 {$beneficiaries}")
                            .contains("def/goal/indicator@1")
                            .contains("observables = {$observables}")
                            .contains("{indicator.value_form}")
                            .contains("观察对象现在的取值，只写事实")
                            .contains("字段校验1 · 本身 · 表达式")
                            .contains("{expected.base} 等于 {indicator.value_form.base}");

                    // B7 类型校验：类型校验1、表达式、{current} 不属于 {expected}
                    assertThat(page.locator("#tl-section-type-checks").isVisible()).isTrue();
                    String typeChecksText = page.locator("#tl-type-checks-tbody").innerText();
                    assertThat(typeChecksText)
                            .contains("类型校验1")
                            .contains("表达式")
                            .contains(apiEffectV1.path("definition").path("type_checks").get(0).path("content").asText());

                    // B8 依赖与被依赖：左栏依赖 def/goal/indicator@1 标落后（最新 @2）；右栏已定稿被依赖 def/goal/scenario_effect@1 + 草稿被依赖 def/goal/draft_probe
                    assertThat(page.locator("#tl-section-relations").isVisible()).isTrue();
                    assertThat(page.locator("#tl-dependencies-box").innerText())
                            .contains("def/goal/indicator@1")
                            .contains("指标")
                            .contains("落后（最新 @2）");
                    assertThat(page.locator("#tl-dependents-finalized-box").innerText())
                            .contains("def/goal/scenario_effect@1")
                            .contains("场景作用")
                            .contains("引用本类型 @1");
                    assertThat(page.locator("#tl-dependents-drafts-box").innerText())
                            .contains("def/goal/draft_probe")
                            .contains("草稿探针")
                            .contains("所在设计：二期草稿验证");

                    // ==================== B3 草稿静态检查结果（切换下拉框到草稿，G4） ====================
                    page.locator("#tl-detail-target-select").selectOption("draft");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    assertThat(page.locator("#tl-section-check").isVisible()).isTrue();
                    int expectedOwnErrs = apiEffectDraft.path("check_result").path("errors").size();
                    int expectedOtherErrs = apiEffectDraft.path("check_result").path("other_draft_error_count").asInt();
                    assertThat(expectedOwnErrs).isEqualTo(1);
                    assertThat(expectedOtherErrs).isEqualTo(4);
                    assertThat(page.locator("#tl-check-headline").innerText().trim())
                            .isEqualTo("静态检查：有 " + (expectedOwnErrs + expectedOtherErrs) + " 处问题");
                    assertThat(page.locator("#tl-check-storage-note").innerText().trim())
                            .isEqualTo("不含定稿时才会发现的存储问题（如文字超过列宽）");
                    assertThat(page.locator("#tl-check-breakdown").innerText())
                            .contains("本草稿 " + expectedOwnErrs + " 处问题")
                            .contains("同一设计内其他草稿 " + expectedOtherErrs + " 处问题");
                    assertThat(page.locator("#tl-check-errors-list").innerText())
                            .contains(apiEffectDraft.path("check_result").path("errors").get(0).path("rule").asText())
                            .contains(apiEffectDraft.path("check_result").path("errors").get(0).path("at").asText());

                    // ==================== B8 点击跳转 & B9 版本历史（G3、G5） ====================
                    // 1) 从被依赖（草稿）点击 def/goal/draft_probe 跳到纯草稿详情，验证 B9 显示“尚无已定稿版本”
                    Locator probeJumpBtn = page.locator("#tl-dependents-drafts-box button[data-tl-name='def/goal/draft_probe']");
                    clickAndRequireReaction(page, tracker, probeJumpBtn);
                    assertThat(page.locator("#tl-detail-id").innerText().trim()).isEqualTo("def/goal/draft_probe");
                    assertThat(page.locator("#tl-versions-container").innerText()).contains("尚无已定稿版本");

                    // 2) 从直接依赖点击 def/goal/effect 回到 effect 草稿，再点依赖 def/goal/indicator@1 跳到 indicator@1
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-dependencies-box button[data-tl-name='def/goal/effect']"));
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-dependencies-box button[data-tl-name='def/goal/indicator@1']"));
                    assertThat(page.locator("#tl-detail-id").innerText().trim()).isEqualTo("def/goal/indicator");
                    assertThat(page.locator("#tl-detail-meta").innerText()).contains("当前查看 @1");

                    // 核对 indicator 的 B9 版本历史：@2（不再推荐）与 @1（原样定稿时间 2026-05-06 07:08:09），并点击“查看 @2”切换版本
                    String indVerTableText = page.locator("#tl-versions-tbody").innerText();
                    String expectedV1Time = apiIndicatorVersions.path("versions").get(0).path("finalized_at").asText()
                            .replace("T", " ");
                    assertThat(expectedV1Time).isEqualTo("2026-05-06 07:08:09");
                    assertThat(indVerTableText)
                            .contains("@2")
                            .contains("不再推荐")
                            .contains("@1")
                            .contains(expectedV1Time);
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-versions-tbody button[data-tl-name='def/goal/indicator@2']"));
                    assertThat(page.locator("#tl-detail-meta").innerText())
                            .contains("当前查看 @2")
                            .contains("不再推荐");

                    // 3) 返回总表，打开级联升版过的 def/sample/list/team 验证 B9 级联原因列，以及无错草稿 def/goal/clean_note 验证“静态检查：通过”，以及内置值类型 def/core/text
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-back"));
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-types-tbody tr[data-key='def/sample/list/team']"));
                    String teamVerText = page.locator("#tl-versions-tbody").innerText();
                    assertThat(teamVerText)
                            .contains("级联")
                            .contains(apiTeamVersions.path("versions").get(1).path("causes").get(0).asText());

                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-back"));
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-types-tbody tr[data-key='def/goal/clean_note']"));
                    assertThat(apiCleanDraft.path("check_result").path("passed").asBoolean()).isTrue();
                    assertThat(page.locator("#tl-check-headline").innerText().trim())
                            .isEqualTo("静态检查：通过");
                    assertThat(page.locator("#tl-check-storage-note").innerText().trim())
                            .isEqualTo("不含定稿时才会发现的存储问题（如文字超过列宽）");

                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-back"));
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-types-tbody tr[data-key='def/core/text']"));
                    assertThat(page.locator("#tl-builtin-value-note").isVisible()).isTrue();
                    assertThat(page.locator("#tl-section-sentence").isVisible()).isFalse();
                    assertThat(page.locator("#tl-section-versions").isVisible()).isFalse();

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "type-library-readonly-flow", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(7)
    @SuppressWarnings("unchecked")
    void typeFormModelRoundtripsAllSampleAndTestCaseEntriesInBrowser() throws Exception {
        Path repoRoot = findRepoRoot();
        Path samplesDir = repoRoot.resolve("docs/design/types");
        Path langCasesDir = repoRoot.resolve("server/src/test/resources/lang");

        List<ObjectNode> sampleEntries = new ArrayList<>();
        int samplesJsonCount = 0;
        int goalJsonCount = 0;
        for (String fn : List.of("samples.json", "goal.json")) {
            JsonNode pkg = JSON.readTree(Files.readString(samplesDir.resolve(fn), StandardCharsets.UTF_8));
            for (JsonNode t : pkg.get("types")) {
                assertThat(isFormatValidDesignTypeEntry(t)).as(fn + " 条目应格式合法").isTrue();
                sampleEntries.add((ObjectNode) t);
                if ("samples.json".equals(fn)) {
                    samplesJsonCount++;
                } else {
                    goalJsonCount++;
                }
            }
        }

        List<ObjectNode> caseDesignPkgEntries = new ArrayList<>();
        List<ObjectNode> caseDraftOpEntries = new ArrayList<>();
        List<Path> caseFiles;
        try (Stream<Path> s = Files.list(langCasesDir)) {
            caseFiles = s.filter(p -> p.getFileName().toString().startsWith("TC-")
                            && p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
        }
        for (Path caseFile : caseFiles) {
            String groupName = caseFile.getFileName().toString().replace(".json", "");
            JsonNode root = JSON.readTree(Files.readString(caseFile, StandardCharsets.UTF_8));
            for (JsonNode caseNode : root.get("cases")) {
                JsonNode inp = caseNode.get("input");
                collectValidDesignPackageEntries(inp, caseDesignPkgEntries);
                if (groupName.startsWith("TC-V-") && inp != null && inp.isObject()) {
                    JsonNode state = inp.get("state");
                    if (state != null && state.isObject() && state.has("designs") && state.get("designs").isArray()) {
                        for (JsonNode des : state.get("designs")) {
                            if (des.isObject() && des.has("types") && des.get("types").isArray()) {
                                for (JsonNode t : des.get("types")) {
                                    if (isFormatValidDesignTypeEntry(t)) {
                                        caseDraftOpEntries.add((ObjectNode) t);
                                    }
                                }
                            }
                        }
                    }
                    if (inp.has("entry") && isFormatValidDesignTypeEntry(inp.get("entry"))) {
                        caseDraftOpEntries.add((ObjectNode) inp.get("entry"));
                    }
                }
            }
        }

        List<ObjectNode> allCorpus = new ArrayList<>(
                sampleEntries.size() + caseDesignPkgEntries.size() + caseDraftOpEntries.size());
        allCorpus.addAll(sampleEntries);
        allCorpus.addAll(caseDesignPkgEntries);
        allCorpus.addAll(caseDraftOpEntries);

        String baseUrl = "http://127.0.0.1:" + port;
        try (BrowserContext context = browser.newContext();
             Page page = context.newPage()) {
            SmokeTracker tracker = new SmokeTracker(page, baseUrl);
            page.navigate(baseUrl + "/index.html");
            tracker.waitForSettled();
            tracker.assertHealthy();

            String corpusJson = JSON.writeValueAsString(allCorpus);
            Map<String, Object> report = (Map<String, Object>) page.evaluate("""
                    (rawJson) => {
                      const M = window.BatonTypeFormModel;
                      if (!M) throw new Error('未加载 BatonTypeFormModel');
                      const items = JSON.parse(rawJson);
                      const failures = [];
                      for (let i = 0; i < items.length; i++) {
                        const orig = items[i];
                        const st = M.entryToFormState(orig);
                        const rt = M.formStateToEntry(st);
                        if (!M.jsonEqualsStrict(orig, rt)) {
                          failures.push('idx=' + i + ' (' + orig.identifier + ') JSON 值不一致');
                          if (failures.length >= 5) break;
                        }
                      }
                      // 额外核对非标准枚举值原样保留，以及未知键/条件键冲突被 analyzeCompatibility 拦截
                      const nonStdEnum = {
                        identifier: 'def/t/a',
                        name: 'a',
                        sentence: '{x}。',
                        fields: [{ identifier: 'x', name: '甲', quantity: '必填', type: 'def/core/text' }],
                        type_checks: [{ scope: '本身', form: '内置', content: 'static_rules' }]
                      };
                      const nonStdRt = M.formStateToEntry(M.entryToFormState(nonStdEnum));
                      const enumPreserved = M.jsonEqualsStrict(nonStdEnum, nonStdRt);
                      const unknownKeyRejected = !M.analyzeCompatibility({ ...nonStdEnum, extra_key: 1 }).compatible;
                      const badListSpecRejected = !M.analyzeCompatibility({
                        identifier: 'def/t/b',
                        name: 'b',
                        sentence: '{x}。',
                        fields: [{
                          identifier: 'x',
                          name: '甲',
                          quantity: '必填',
                          list_spec: { min_items: 1 },
                          type: 'def/core/text'
                        }]
                      }).compatible;
                      return {
                        total: items.length,
                        failures,
                        enumPreserved,
                        unknownKeyRejected,
                        badListSpecRejected
                      };
                    }
                    """, corpusJson);

            log.info("[2.9a 表单往返核对] 样例文件条目={} (samples.json={}, goal.json={}), 用例设计包条目={}, TC-V-*草稿条目={}, 合计={}, 失败={}",
                    sampleEntries.size(),
                    samplesJsonCount,
                    goalJsonCount,
                    caseDesignPkgEntries.size(),
                    caseDraftOpEntries.size(),
                    report.get("total"),
                    ((List<?>) report.get("failures")).size());

            assertThat(sampleEntries).hasSize(18);
            assertThat(caseDesignPkgEntries).isNotEmpty();
            assertThat(caseDraftOpEntries).isNotEmpty();
            assertThat((List<String>) report.get("failures")).isEmpty();
            assertThat(report.get("enumPreserved")).isEqualTo(true);
            assertThat(report.get("unknownKeyRejected")).isEqualTo(true);
            assertThat(report.get("badListSpecRejected")).isEqualTo(true);
            tracker.assertHealthy();
        }
    }

    @Test
    @Order(8)
    void typeLibraryDesignAndDraftEditorCoversBlocksB10ToB15AndConfirmationBasis() throws Exception {
        verifyIsolatedH2SmokeGuard();
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newHttpClient();

        try {
            // 1. 预置三态设计：
            //    (a) 已定稿设计“语言样例集·构件样例”（samples.json）
            //    (b) 已放弃设计“早期放弃演示设计”
            //    (c) 进行中的系统级联设计“级联：底层改文本”（同时提供一个单参数已定稿类型 def/smoke_ed/tagged@1 供传参编辑测试）
            Path samplesDir = findRepoRoot().resolve("docs/design/types");
            importAndFinalizeDesignFileViaHttp(http, baseUrl, samplesDir.resolve("samples.json"));

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"早期放弃演示设计\",\"description\":\"将被放弃\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/designs/abandon", "{\"design\":\"早期放弃演示设计\"}");

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"级联底座初始化\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "级联底座初始化",
                      "entry": {
                        "identifier": "def/smoke_ed/low",
                        "name": "底层项",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/number", "description": "数" }
                        ]
                      }
                    }
                    """);
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "级联底座初始化",
                      "entry": {
                        "identifier": "def/smoke_ed/up",
                        "name": "上层项",
                        "sentence": "{sub}。",
                        "fields": [
                          {
                            "identifier": "sub",
                            "name": "底层引用",
                            "quantity": "必填",
                            "type": "def/smoke_ed/low",
                            "field_checks": [
                              { "scope": "本身", "form": "表达式", "content": "{sub.v} 等于 1" }
                            ]
                          }
                        ]
                      }
                    }
                    """);
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "级联底座初始化",
                      "entry": {
                        "identifier": "def/smoke_ed/tagged",
                        "name": "带单位数值",
                        "params": [
                          { "identifier": "unit", "name": "计量单位", "quantity": "必填", "type": "def/core/text" }
                        ],
                        "sentence": "{val}。",
                        "fields": [
                          {
                            "identifier": "val",
                            "name": "数值",
                            "quantity": "必填",
                            "type": "def/core/number",
                            "description": "数值项",
                            "field_checks": [
                              { "scope": "本身", "form": "自然语言", "content": "{val} 按 {$unit} 计量" }
                            ]
                          }
                        ]
                      }
                    }
                    """);
            JsonNode baseFin = httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                    "{\"design\":\"级联底座初始化\"}");
            assertThat(baseFin.path("finalized").asBoolean()).isTrue();

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"底层改文本\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"底层改文本\",\"identifier\":\"def/smoke_ed/low\"}");
            httpPutJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "底层改文本",
                      "entry": {
                        "identifier": "def/smoke_ed/low",
                        "name": "底层项",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "改为文本" }
                        ]
                      }
                    }
                    """);
            JsonNode triggerFin = httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                    "{\"design\":\"底层改文本\"}");
            assertThat(triggerFin.path("finalized").asBoolean()).isTrue();
            assertThat(triggerFin.path("cascade_design").asText()).isEqualTo("级联：底层改文本");

            JsonNode apiDesignsBefore = httpGetJson200(http, baseUrl, "/api/type-library/designs");

            try (BrowserContext context = browser.newContext();
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);

                // 拦截页面发出的三类破坏性写请求（保存草稿、删除草稿、放弃设计），核对依据字段
                AtomicReference<JsonNode> lastSaveDraftReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastDeleteDraftReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastAbandonDesignReq = new AtomicReference<>();
                page.onRequest(req -> {
                    try {
                        String url = req.url();
                        String method = req.method();
                        if ("PUT".equalsIgnoreCase(method) && url.endsWith("/api/type-library/drafts")) {
                            lastSaveDraftReq.set(JSON.readTree(req.postData()));
                        } else if ("POST".equalsIgnoreCase(method) && url.endsWith("/api/type-library/drafts/delete")) {
                            lastDeleteDraftReq.set(JSON.readTree(req.postData()));
                        } else if ("POST".equalsIgnoreCase(method) && url.endsWith("/api/type-library/designs/abandon")) {
                            lastAbandonDesignReq.set(JSON.readTree(req.postData()));
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("解析页面发出的请求体失败", ex);
                    }
                });

                try {
                    tracker.setContext("初始加载", "document");
                    page.navigate(baseUrl + "/index.html");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // ==================== B10 设计列表与新建设计（G6） ====================
                    tracker.setContext("概念定义 / 子页签切换", "设计与草稿");
                    clickAndRequireReaction(page, tracker, page.locator("header .tab-nav button[data-tab='concepts']"));
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='designs']"));
                    assertThat(page.locator("#tl-subtab-designs").isVisible()).isTrue();
                    assertThat(page.locator("#tl-designs-list-panel").isVisible()).isTrue();

                    int expectedDesignCount = apiDesignsBefore.path("designs").size();
                    assertThat(page.locator("#tl-designs-count").innerText())
                            .contains("共 " + expectedDesignCount + " 个设计");

                    // 三种状态（已定稿、已放弃、进行中）及“级联设计”单独标记
                    assertThat(page.locator("#tl-designs-tbody tr[data-design-row='语言样例集·构件样例']").innerText())
                            .contains("已定稿").contains("0");
                    assertThat(page.locator("#tl-designs-tbody tr[data-design-row='早期放弃演示设计']").innerText())
                            .contains("已放弃").contains("0");
                    String cascadeRowText = page.locator("#tl-designs-tbody tr[data-design-row='级联：底层改文本']").innerText();
                    assertThat(cascadeRowText)
                            .contains("级联：底层改文本")
                            .contains("级联设计")
                            .contains("进行中")
                            .contains("1");

                    // 状态筛选核对
                    page.locator("#tl-design-status-filter").selectOption("进行中");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#tl-designs-tbody tr").count()).isEqualTo(1);
                    page.locator("#tl-design-status-filter").selectOption("");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#tl-designs-tbody tr").count()).isEqualTo(expectedDesignCount);

                    // 打开级联设计工作台核对 B11 的级联标记与级联原因，再返回列表
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-designs-tbody tr[data-design-row='级联：底层改文本'] button[data-action='open-design-row']"));
                    assertThat(page.locator("#tl-ws-design-meta").innerText()).contains("级联设计");
                    assertThat(page.locator("#tl-design-drafts-list").innerText())
                            .contains("def/smoke_ed/up")
                            .contains("级联草稿")
                            .contains("def/smoke_ed/low@2");
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-back-to-designs"));

                    // 新建设计 -> 自动进入单设计工作台（B10 -> B11）
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-design"));
                    assertThat(page.locator("#tl-create-design-modal").isVisible()).isTrue();
                    page.locator("#tl-new-design-name").fill("编辑全流程设计");
                    page.locator("#tl-new-design-desc").fill("2.9a 端到端冒烟设计");
                    clickAndSettle(tracker, page.locator("#btn-tl-submit-create-design"));
                    assertThat(page.locator("#tl-design-workspace-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-ws-design-name").innerText().trim()).isEqualTo("编辑全流程设计");
                    assertThat(page.locator("#tl-ws-design-desc").innerText()).contains("2.9a 端到端冒烟设计");

                    // ==================== B12 方式二：以已定稿类型最新版为底稿新建草稿（G7） ====================
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));
                    assertThat(page.locator("#tl-create-draft-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#btn-tl-create-kind-base"));
                    page.locator("#tl-base-type-select").selectOption("def/sample/basic/person");
                    assertThat(page.locator("#btn-tl-confirm-create-base-draft").isDisabled()).isTrue();

                    clickAndSettle(tracker, page.locator("#btn-tl-verify-base-draft"));
                    assertThat(page.locator("#tl-base-verify-result").isVisible()).isTrue();
                    assertThat(page.locator("#tl-base-verify-check-box").innerText())
                            .contains("静态检查：通过")
                            .contains("不含定稿时才会发现的存储问题（如文字超过列宽）");
                    assertThat(page.locator("#tl-base-verify-structured-box").innerText()).contains("人");
                    assertThat(page.locator("#tl-base-verify-canonical-pre").textContent())
                            .contains("\"identifier\": \"def/sample/basic/person\"");
                    assertThat(page.locator("#btn-tl-confirm-create-base-draft").isDisabled()).isFalse();

                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-create-base-draft"));
                    assertThat(page.locator("#tl-editor-save-toast").innerText())
                            .contains("已以最新定稿版本建立底稿，并经服务端读回逐字核对一致");
                    assertThat(page.locator("#tl-form-identifier").inputValue()).isEqualTo("def/sample/basic/person");
                    assertThat((Boolean) page.locator("#tl-form-identifier").evaluate("el => el.readOnly")).isTrue();

                    // ==================== B12 方式一：新建全新类型草稿（G7） ====================
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));
                    assertThat(page.locator("#tl-create-draft-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#btn-tl-start-blank-draft"));
                    assertThat((Boolean) page.locator("#tl-form-identifier").evaluate("el => el.readOnly")).isFalse();
                    assertThat(page.locator("#btn-tl-delete-draft").isVisible()).isFalse();

                    page.locator("#tl-form-identifier").fill("def/sample/edit/team_card");
                    page.locator("#tl-form-name").fill("小组卡片");
                    page.locator("#tl-form-sentence").fill("负责人{lead}。");
                    page.locator("input[data-field-prop='identifier'][data-field-idx='0']").fill("lead");
                    page.locator("input[data-field-prop='name'][data-field-idx='0']").fill("负责人");
                    page.locator("input[data-field-prop='type'][data-field-idx='0']").fill("def/sample/basic/person");

                    // 未核验时确认按钮不可用
                    assertThat(page.locator("#btn-tl-confirm-save-draft").isDisabled()).isTrue();
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-verify-draft"));
                    assertThat(page.locator("#tl-draft-verify-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-verify-diff-box .tl-diff-add").count()).isGreaterThan(5);
                    assertThat(page.locator("#tl-verify-check-box").innerText())
                            .contains("静态检查：通过")
                            .contains("不含定稿时才会发现的存储问题（如文字超过列宽）");
                    assertThat(page.locator("#btn-tl-confirm-save-draft").isDisabled()).isFalse();
                    assertThat(page.locator("#btn-tl-confirm-save-draft").innerText()).contains("确认新建草稿");

                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-confirm-save-draft"));
                    assertThat(page.locator("#tl-editor-save-toast").innerText())
                            .contains("已保存并经服务端读回逐字核对一致");
                    assertThat(page.locator("#tl-design-drafts-list button[data-draft-id]").count()).isEqualTo(2);

                    // ==================== B13 & B14 典型结构化修改 + 未核验禁用/重核验启用 + 保存 expected_text 核对 ====================
                    // 1) 添加参数 $dept
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-add-param"));
                    page.locator("input[data-param-prop='identifier'][data-param-idx='0']").fill("dept");
                    page.locator("input[data-param-prop='name'][data-param-idx='0']").fill("所属部门");
                    page.locator("input[data-param-prop='type'][data-param-idx='0']").fill("def/core/text");

                    // 2) 添加列表字段 tags（验证非列表时隐藏 list_spec，切为列表后显示 list_spec）及字段校验
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-add-field"));
                    assertThat(page.locator("[data-list-spec-for='1']").isVisible()).isFalse();
                    page.locator("input[data-field-prop='identifier'][data-field-idx='1']").fill("tags");
                    page.locator("input[data-field-prop='name'][data-field-idx='1']").fill("标签");
                    page.locator("select[data-field-prop='quantity'][data-field-idx='1']").selectOption("列表");
                    assertThat(page.locator("[data-list-spec-for='1']").isVisible()).isTrue();
                    page.locator("input[data-field-prop='minItemsText'][data-field-idx='1']").fill("1");
                    page.locator("input[data-field-prop='maxItemsText'][data-field-idx='1']").fill("3");
                    page.locator("input[data-field-prop='type'][data-field-idx='1']").fill("def/core/text");
                    page.locator("textarea[data-field-prop='description'][data-field-idx='1']").fill("小组标签清单");
                    clickAndRequireReaction(page, tracker,
                            page.locator("button[data-form-action='add-field-check'][data-field-idx='1']"));
                    page.locator("select[data-fcheck-prop='scope'][data-field-idx='1'][data-check-idx='0']").selectOption("每项");
                    page.locator("select[data-fcheck-prop='form'][data-field-idx='1'][data-check-idx='0']").selectOption("表达式");
                    page.locator("textarea[data-fcheck-prop='content'][data-field-idx='1'][data-check-idx='0']")
                            .fill("{tags} 不等于 \"空\"");

                    // 3) 添加带传参的可选字段 workload，并再增删一个临时字段检验增删字段
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-add-field"));
                    page.locator("input[data-field-prop='identifier'][data-field-idx='2']").fill("workload");
                    page.locator("input[data-field-prop='name'][data-field-idx='2']").fill("工作量");
                    page.locator("select[data-field-prop='quantity'][data-field-idx='2']").selectOption("可选");
                    page.locator("input[data-field-prop='type'][data-field-idx='2']").fill("def/smoke_ed/tagged@1");
                    clickAndRequireReaction(page, tracker,
                            page.locator("button[data-form-action='add-arg'][data-field-idx='2']"));
                    page.locator("input[data-arg-prop='param'][data-field-idx='2'][data-arg-idx='0']").fill("unit");
                    page.locator("input[data-arg-prop='value'][data-field-idx='2'][data-arg-idx='0']").fill("{$dept}");

                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-add-field"));
                    assertThat(page.locator(".tl-field-card").count()).isEqualTo(4);
                    clickAndRequireReaction(page, tracker,
                            page.locator("button[data-form-action='remove-field'][data-field-idx='3']"));
                    assertThat(page.locator(".tl-field-card").count()).isEqualTo(3);

                    // 4) 添加类型校验并更新定义句
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-add-type-check"));
                    page.locator("select[data-tcheck-prop='form'][data-check-idx='0']").selectOption("自然语言");
                    page.locator("textarea[data-tcheck-prop='content'][data-check-idx='0']")
                            .fill("{lead}归属于{$dept}并管理{tags}");
                    page.locator("#tl-form-sentence").fill("负责人{lead}，标签{tags}[，工作量{workload} | ，工作量待定]。");

                    // 第一节第 3(b) 项断言：未核验改动时确认保存按钮不可用
                    assertThat(page.locator("#btn-tl-confirm-save-draft").isDisabled()).isTrue();
                    assertThat(page.locator("#tl-canonical-status").innerText()).contains("表单有未核验修改");

                    // 点击核验 -> 确认保存按钮可用，B14 四项完整呈现
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-verify-draft"));
                    assertThat(page.locator("#btn-tl-confirm-save-draft").isDisabled()).isFalse();
                    assertThat(page.locator("#tl-verify-diff-box .tl-diff-del").count()).isGreaterThan(0);
                    assertThat(page.locator("#tl-verify-diff-box .tl-diff-add").count()).isGreaterThan(0);
                    assertThat(page.locator("#tl-verify-check-box").innerText())
                            .contains("静态检查：通过")
                            .contains("不含定稿时才会发现的存储问题（如文字超过列宽）");
                    assertThat(page.locator("#tl-verify-structured-box").innerText())
                            .contains("负责人{负责人}，标签{标签}[，工作量{工作量} | ，工作量待定]。")
                            .contains("$dept")
                            .contains("列表（至少 1 项，最多 3 项）")
                            .contains("unit = {$dept}")
                            .contains("类型校验1");

                    // 第一节第 3(b) 项二次断言：核验后再做一次修改 -> 确认保存立即变回不可用；重新核验后恢复可用
                    page.locator("#tl-form-description").fill("小组卡片完整修订描述");
                    assertThat(page.locator("#btn-tl-confirm-save-draft").isDisabled()).isTrue();
                    assertThat(page.locator("#tl-verify-stale-banner").isVisible()).isTrue();

                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-verify-draft"));
                    assertThat(page.locator("#btn-tl-confirm-save-draft").isDisabled()).isFalse();
                    assertThat(page.locator("#tl-verify-stale-banner").isVisible()).isFalse();

                    String displayedLoadedBaseForSave = page.locator("#tl-loaded-base-canonical-pre").textContent();
                    String verifiedCanonicalBeforeSave = page.locator("#tl-verify-canonical-pre").textContent();
                    assertThat(displayedLoadedBaseForSave).isNotBlank();
                    assertThat(verifiedCanonicalBeforeSave).contains("\"description\": \"小组卡片完整修订描述\"");

                    lastSaveDraftReq.set(null);
                    clickAndRequireReaction(page, tracker, page.locator("#btn-tl-confirm-save-draft"));

                    // 第一节第 3(a) 项断言（保存草稿）：拦截到的请求携带 expected_text 且等于页面当时展示的加载基线
                    assertThat(lastSaveDraftReq.get()).as("PUT /drafts 请求必须被拦截到").isNotNull();
                    assertThat(lastSaveDraftReq.get().has("expected_text")).isTrue();
                    assertThat(lastSaveDraftReq.get().get("expected_text").textValue())
                            .isEqualTo(displayedLoadedBaseForSave);

                    // 核对保存后的服务端规范文本与预期一致
                    JsonNode savedCardDetail = httpGetJson200(http, baseUrl,
                            "/api/type-library/types/detail?name=" + urlEnc("def/sample/edit/team_card") + "&view=draft");
                    assertThat(savedCardDetail.get("canonical_text").textValue()).isEqualTo(verifiedCanonicalBeforeSave);

                    // ==================== B15 未保存修改离开提醒（切换草稿 & 切换顶层页签） ====================
                    page.locator("#tl-form-name").fill("未保存临时名称");
                    clickAndSettle(tracker,
                            page.locator("#tl-design-drafts-list button[data-draft-id='def/sample/basic/person']"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-stay"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isFalse();
                    assertThat(page.locator("#tl-form-name").inputValue()).isEqualTo("未保存临时名称");

                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='requirements']"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-stay"));
                    assertThat(page.locator("#tab-concepts").isVisible()).isTrue();

                    clickAndSettle(tracker,
                            page.locator("#tl-design-drafts-list button[data-draft-id='def/sample/basic/person']"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-discard"));
                    assertThat(page.locator("#tl-form-identifier").inputValue()).isEqualTo("def/sample/basic/person");

                    // ==================== B15 删除草稿影响展示 + 第一节第 3(a) 项（删除携带 expected_text） ====================
                    clickAndSettle(tracker, page.locator("#btn-tl-delete-draft"));
                    assertThat(page.locator("#tl-delete-draft-modal").isVisible()).isTrue();
                    assertThat(page.locator("#tl-delete-draft-dependents-box").innerText())
                            .contains("def/sample/edit/team_card")
                            .contains("编辑全流程设计");
                    String displayedDeleteExpectedText = page.locator("#tl-delete-draft-expected-pre").textContent();
                    assertThat(displayedDeleteExpectedText).contains("\"identifier\": \"def/sample/basic/person\"");

                    lastDeleteDraftReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-delete-draft"));
                    assertThat(lastDeleteDraftReq.get()).as("POST /drafts/delete 请求必须被拦截到").isNotNull();
                    assertThat(lastDeleteDraftReq.get().has("expected_text")).isTrue();
                    assertThat(lastDeleteDraftReq.get().get("expected_text").textValue())
                            .isEqualTo(displayedDeleteExpectedText);
                    assertThat(page.locator("#tl-design-drafts-list button[data-draft-id]").count()).isEqualTo(1);

                    // ==================== B15 放弃设计影响展示 + 第一节第 3(a) 项（放弃携带 expected_drafts） ====================
                    clickAndSettle(tracker, page.locator("#btn-tl-abandon-current-design"));
                    assertThat(page.locator("#tl-abandon-design-modal").isVisible()).isTrue();
                    List<String> displayedAbandonDrafts = page.locator("#tl-abandon-drafts-list .tl-abandon-draft-id")
                            .allInnerTexts();
                    assertThat(displayedAbandonDrafts).containsExactly("def/sample/edit/team_card");

                    lastAbandonDesignReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-abandon-design"));
                    assertThat(lastAbandonDesignReq.get()).as("POST /designs/abandon 请求必须被拦截到").isNotNull();
                    assertThat(lastAbandonDesignReq.get().has("expected_drafts")).isTrue();
                    List<String> sentExpectedDrafts = new ArrayList<>();
                    for (JsonNode n : lastAbandonDesignReq.get().get("expected_drafts")) {
                        sentExpectedDrafts.add(n.textValue());
                    }
                    assertThat(sentExpectedDrafts).isEqualTo(displayedAbandonDrafts);

                    assertThat(page.locator("#tl-designs-list-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-designs-tbody tr[data-design-row='编辑全流程设计']").innerText())
                            .contains("已放弃")
                            .contains("0");

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "type-library-design-editor-flow", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(9)
    void typeLibraryFinalizeCollaborationAndDeprecateFlow() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();

            // 预置基础已定稿类型与依赖图（测试级联记录与不再推荐前被依赖展示）
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"冒烟29b底座\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "冒烟29b底座",
                      "entry": {
                        "identifier": "def/sm9b/base",
                        "name": "底座",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "一版" }
                        ]
                      }
                    }
                    """);
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "冒烟29b底座",
                      "entry": {
                        "identifier": "def/sm9b/up_cascade",
                        "name": "上层自动级联",
                        "sentence": "{b}。",
                        "fields": [
                          { "identifier": "b", "name": "底", "quantity": "必填", "type": "def/sm9b/base" }
                        ]
                      }
                    }
                    """);
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "冒烟29b底座",
                      "entry": {
                        "identifier": "def/sm9b/dep_target",
                        "name": "待不再推荐目标",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "目标" }
                        ]
                      }
                    }
                    """);
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "冒烟29b底座",
                      "entry": {
                        "identifier": "def/sm9b/dep_upper",
                        "name": "上层已定稿引用者",
                        "sentence": "{d}。",
                        "fields": [
                          { "identifier": "d", "name": "引用", "quantity": "必填", "type": "def/sm9b/dep_target" }
                        ]
                      }
                    }
                    """);
            JsonNode baseFin = httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                    "{\"design\":\"冒烟29b底座\"}");
            assertThat(baseFin.path("finalized").asBoolean()).isTrue();

            // 让 dep_upper 保持最新定稿版本 @1 引用 dep_target@1，同时升级 dep_target 到 @2 并新增引用 @2 的 dep_upper_v2@1
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"暂挂挡上层\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"暂挂挡上层\",\"identifier\":\"def/sm9b/dep_upper\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"目标升二版\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"目标升二版\",\"identifier\":\"def/sm9b/dep_target\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "目标升二版",
                      "entry": {
                        "identifier": "def/sm9b/dep_upper_v2",
                        "name": "二版上层已定稿引用者",
                        "sentence": "{d}。",
                        "fields": [
                          { "identifier": "d", "name": "引用", "quantity": "必填", "type": "def/sm9b/dep_target" }
                        ]
                      }
                    }
                    """);
            JsonNode v2Fin = httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                    "{\"design\":\"目标升二版\"}");
            assertThat(v2Fin.path("finalized").asBoolean()).isTrue();
            httpPostJson200(http, baseUrl, "/api/type-library/designs/abandon",
                    "{\"design\":\"暂挂挡上层\"}");

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"被依赖引用草稿设计\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "被依赖引用草稿设计",
                      "entry": {
                        "identifier": "def/sm9b/dep_draft",
                        "name": "草稿引用者",
                        "sentence": "{d}。",
                        "fields": [
                          { "identifier": "d", "name": "目标", "quantity": "必填", "type": "def/sm9b/dep_target@1" }
                        ]
                      }
                    }
                    """);

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"直接定稿试验\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "直接定稿试验",
                      "entry": {
                        "identifier": "def/sm9b/direct_one",
                        "name": "直接定稿概念",
                        "sentence": "{x}。",
                        "fields": [
                          { "identifier": "x", "name": "项", "quantity": "必填", "type": "def/core/text", "description": "项说明" }
                        ]
                      }
                    }
                    """);

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setAcceptDownloads(true));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                AtomicReference<JsonNode> lastImportPreviewReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastImportConfirmReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastFinalizeReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastRichPreviewResp = new AtomicReference<>();
                AtomicReference<String> lastAiPackRespText = new AtomicReference<>();
                AtomicReference<Integer> lastImportPreviewStatus = new AtomicReference<>();
                AtomicReference<Integer> lastExportStatus = new AtomicReference<>();

                page.onRequest(req -> {
                    try {
                        String url = req.url();
                        String method = req.method();
                        if ("POST".equalsIgnoreCase(method) && url.endsWith("/api/type-library/designs/import/preview")) {
                            lastImportPreviewReq.set(JSON.readTree(req.postData()));
                        } else if ("POST".equalsIgnoreCase(method) && url.endsWith("/api/type-library/designs/import")) {
                            lastImportConfirmReq.set(JSON.readTree(req.postData()));
                        } else if ("POST".equalsIgnoreCase(method) && url.endsWith("/api/type-library/designs/finalize")) {
                            lastFinalizeReq.set(JSON.readTree(req.postData()));
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("拦截请求体解析失败", ex);
                    }
                });
                page.onResponse(resp -> {
                    try {
                        String url = resp.url();
                        if (url.endsWith("/api/type-library/designs/import/preview")) {
                            lastImportPreviewStatus.set(resp.status());
                        } else if (url.endsWith("/api/type-library/designs/preview")) {
                            JsonNode body = JSON.readTree(resp.text());
                            if (body.has("concepts")) {
                                lastRichPreviewResp.set(body);
                            }
                        } else if (url.contains("/api/type-library/designs/ai-pack")) {
                            lastAiPackRespText.set(resp.text());
                        } else if (url.contains("/api/type-library/designs/export")) {
                            lastExportStatus.set(resp.status());
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("读取响应体失败", ex);
                    }
                });

                try {
                    page.navigate(baseUrl + "/index.html");
                    tracker.waitForSettled();
                    clickAndRequireReaction(page, tracker, page.locator("header .tab-nav button[data-tab='concepts']"));
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='designs']"));

                    // ==================== B19 导入代码块提取（0 个 / 多个 / 恰好 1 个）与问题清单 ====================
                    clickAndSettle(tracker, page.locator("#btn-tl-open-import"));
                    assertThat(page.locator("#tl-import-design-modal").isVisible()).isTrue();

                    // 1) 0 个代码块 → 原样提交，400，生成格式问题清单
                    String zeroBlockRaw = "不是 JSON 也没有代码块";
                    page.locator("#tl-import-textarea").fill(zeroBlockRaw);
                    lastImportPreviewReq.set(null);
                    lastImportPreviewStatus.set(null);
                    tracker.setSuppressNon2xxRecording(true);
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    tracker.setSuppressNon2xxRecording(false);
                    assertThat(lastImportPreviewStatus.get()).isEqualTo(400);
                    assertThat(lastImportPreviewReq.get().get("text").textValue()).isEqualTo(zeroBlockRaw);
                    assertThat(page.locator("#tl-import-extract-notice").isVisible()).isFalse();
                    assertThat(page.locator("#tl-import-problems-box").isVisible()).isTrue();
                    assertThat(page.locator("#tl-import-problem-text").textContent())
                            .startsWith("导入检查发现以下问题，请修正后重新输出完整的设计包：\n- [FORMAT_");

                    // 2) 多个 ```json 代码块 → 原样提交，不改写文本框
                    String multiBlockRaw = """
                            说明段落一
                            ```json
                            {"a": 1}
                            ```
                            说明段落二
                            ```json
                            {"b": 2}
                            ```
                            """;
                    page.locator("#tl-import-textarea").fill(multiBlockRaw);
                    lastImportPreviewReq.set(null);
                    lastImportPreviewStatus.set(null);
                    tracker.setSuppressNon2xxRecording(true);
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    tracker.setSuppressNon2xxRecording(false);
                    assertThat(lastImportPreviewStatus.get()).isEqualTo(400);
                    assertThat(page.locator("#tl-import-textarea").inputValue()).isEqualTo(multiBlockRaw);
                    assertThat(lastImportPreviewReq.get().get("text").textValue()).isEqualTo(multiBlockRaw);
                    assertThat(page.locator("#tl-import-extract-notice").isVisible()).isFalse();

                    // 3) 恰好 1 个 ```json 代码块，带 S16 错误 → 替换文本框、显示提取提示、生成规则问题清单
                    String singleBadJsonBody = """
                            {
                              "format": "baton-types/2",
                              "language_version": "9.15",
                              "package": "设计",
                              "design": { "name": "外部协作导入" },
                              "types": [
                                {
                                  "identifier": "def/sm9b/bad_dyn",
                                  "name": "错误动态",
                                  "sentence": "{d}。",
                                  "fields": [
                                    { "identifier": "d", "name": "动", "quantity": "必填", "type": "{missing}" }
                                  ]
                                }
                              ]
                            }
                            """;
                    page.locator("#tl-import-textarea").fill("请查收设计包：\n```json\n" + singleBadJsonBody + "```\n谢谢");
                    lastImportPreviewReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    assertThat(page.locator("#tl-import-extract-notice").isVisible()).isTrue();
                    assertThat(page.locator("#tl-import-extract-notice").innerText().trim())
                            .isEqualTo("已从回复中提取 JSON 代码块");
                    assertThat(page.locator("#tl-import-textarea").inputValue()).isEqualTo(singleBadJsonBody);
                    assertThat(lastImportPreviewReq.get().get("text").textValue()).isEqualTo(singleBadJsonBody);
                    assertThat(page.locator("#tl-import-problems-box").isVisible()).isTrue();
                    assertThat(page.locator("#tl-import-problem-text").textContent())
                            .startsWith("导入检查发现以下问题，请修正后重新输出完整的设计包：\n")
                            .contains("- [S16] 位置：def/sm9b/bad_dyn#d");
                    assertThat(page.locator("#btn-tl-confirm-import").isDisabled()).isTrue();

                    // 4) 恰好 1 个合法 ```json 代码块（含动态字段、内部引用及更新底座以触发级联） → 预览通过并确认导入
                    String singleValidJsonBody = """
                            {
                              "format": "baton-types/2",
                              "language_version": "9.15",
                              "package": "设计",
                              "design": { "name": "外部协作导入", "description": "导入演示" },
                              "types": [
                                {
                                  "identifier": "def/sm9b/spec_holder",
                                  "name": "定义载体",
                                  "sentence": "{vdef}。",
                                  "fields": [
                                    { "identifier": "vdef", "name": "值定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "定义值" }
                                  ]
                                },
                                {
                                  "identifier": "def/sm9b/base",
                                  "name": "底座新版",
                                  "sentence": "{v}。",
                                  "fields": [
                                    { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二版" }
                                  ]
                                },
                                {
                                  "identifier": "def/sm9b/dyn_consumer",
                                  "name": "动态复合概念",
                                  "sentence": "{spec} {dyn} {b}。",
                                  "fields": [
                                    { "identifier": "spec", "name": "载体", "quantity": "必填", "type": "def/sm9b/spec_holder" },
                                    { "identifier": "dyn", "name": "动态项", "quantity": "必填", "type": "{spec.vdef}", "description": "动态项说明" },
                                    { "identifier": "b", "name": "底座项", "quantity": "必填", "type": "def/sm9b/base" }
                                  ]
                                }
                              ]
                            }
                            """;
                    page.locator("#tl-import-textarea").fill("修正后的回复：\n```json\n" + singleValidJsonBody + "```");
                    lastImportPreviewReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    assertThat(page.locator("#tl-import-extract-notice").innerText().trim())
                            .isEqualTo("已从回复中提取 JSON 代码块");
                    assertThat(page.locator("#tl-import-textarea").inputValue()).isEqualTo(singleValidJsonBody);
                    assertThat(page.locator("#tl-import-preview-changes").isVisible()).isTrue();
                    assertThat(page.locator("#tl-import-preview-changes").innerText())
                            .contains("def/sm9b/spec_holder")
                            .contains("def/sm9b/dyn_consumer");
                    assertThat(page.locator("#btn-tl-confirm-import").isEnabled()).isTrue();

                    // 4b) 预览后本地库状态变化（同名空设计已建，使 design_action 由“新建”变为“替换”触发 409 IMPORT_PREVIEW_STALE）：
                    //     不生成“贴回模型”的问题清单，提示“预览已过期，请重新预览”，“确认导入”保持不可用
                    httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"外部协作导入\"}");
                    lastImportConfirmReq.set(null);
                    tracker.setSuppressNon2xxRecording(true);
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-import"));
                    tracker.setSuppressNon2xxRecording(false);
                    assertThat(lastImportConfirmReq.get()).isNotNull();
                    assertThat(page.locator("#tl-import-design-modal").isVisible()).isTrue();
                    assertThat(page.locator("#tl-import-error").isVisible()).isTrue();
                    assertThat(page.locator("#tl-import-error").innerText().trim()).isEqualTo("预览已过期，请重新预览");
                    assertThat(page.locator("#tl-import-problems-box").isVisible()).isFalse();
                    assertThat(page.locator("#tl-import-problem-text").textContent())
                            .doesNotContain("请修正后重新输出完整的设计包");
                    assertThat(page.locator("#btn-tl-confirm-import").isDisabled()).isTrue();

                    // 重新点击预览导入刷新后再次确认导入 → 成功进入该设计工作台
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    assertThat(page.locator("#btn-tl-confirm-import").isEnabled()).isTrue();
                    lastImportConfirmReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-import"));
                    assertThat(lastImportConfirmReq.get()).isNotNull();
                    assertThat(lastImportConfirmReq.get().get("text").textValue()).isEqualTo(singleValidJsonBody);
                    assertThat(page.locator("#tl-import-design-modal").isVisible()).isFalse();
                    assertThat(page.locator("#tl-ws-design-name").innerText().trim()).isEqualTo("外部协作导入");

                    // ==================== B19 复制 ai-pack 与导出设计包 ====================
                    clickAndSettle(tracker, page.locator("#btn-tl-copy-aipack"));
                    assertThat(lastAiPackRespText.get()).isNotBlank();
                    Object lastCopiedVal = page.evaluate("() => window.__batonLastAiPackText");
                    assertThat(String.valueOf(lastCopiedVal)).isEqualTo(lastAiPackRespText.get());
                    if (page.locator("#ai-pack-modal").isVisible()) {
                        assertThat(page.locator("#ai-pack-modal-textarea").inputValue()).isEqualTo(lastAiPackRespText.get());
                        clickAndSettle(tracker, page.locator("#ai-pack-modal [data-close='ai-pack-modal']"));
                    }

                    Download dl = page.waitForDownload(() -> page.locator("#btn-tl-export-package").click());
                    tracker.waitForSettled();
                    assertThat(lastExportStatus.get()).isEqualTo(200);
                    assertThat(dl.suggestedFilename()).endsWith(".baton-types.json");

                    // ==================== B16 预演并定稿（按概念审阅）+ B18 定稿报告 ====================
                    lastFinalizeReq.set(null);
                    lastRichPreviewResp.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    assertThat(lastFinalizeReq.get()).as("仅打开预演时不能触发定稿").isNull();
                    assertThat(page.locator("#tl-finalize-preview-modal").isVisible()).isTrue();
                    assertThat(lastRichPreviewResp.get()).isNotNull();

                    String previewModalText = page.locator("#tl-finalize-preview-modal").innerText();
                    assertThat(previewModalText)
                            .contains("静态检查：通过")
                            .contains("不含定稿时才会发现的存储问题（如文字超过列宽）")
                            .contains("def/sm9b/spec_holder")
                            .contains("def/sm9b/base")
                            .contains("def/sm9b/dyn_consumer")
                            .contains("运行时核验")
                            .contains("值类型定义")
                            .contains("def/sm9b/spec_holder@1#vdef");
                    // 预演面板绝不渲染级联结果
                    assertThat(previewModalText)
                            .doesNotContain("级联记录")
                            .doesNotContain("up_cascade")
                            .doesNotContain("仅作记录");
                    assertThat(page.locator("#tl-finalize-concepts-list").innerText())
                            .doesNotContain("级联记录")
                            .doesNotContain("up_cascade")
                            .doesNotContain("由上层按规则自行处理");

                    // 展开某概念自身结构（B4–B7）
                    Locator detailsSummary = page.locator(
                            "#tl-finalize-concepts-list .tl-preview-concept-card[data-preview-concept='def/sm9b/dyn_consumer'] .tl-preview-structure-details summary");
                    clickAndSettle(tracker, detailsSummary);
                    assertThat(page.locator(
                            "#tl-finalize-concepts-list .tl-preview-concept-card[data-preview-concept='def/sm9b/dyn_consumer'] .tl-reused-structured-view")
                            .isVisible()).isTrue();

                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-finalize-expected"));
                    assertThat(lastFinalizeReq.get()).isNotNull();
                    assertThat(lastFinalizeReq.get().has("expected")).isTrue();
                    JsonNode expectedSent = lastFinalizeReq.get().get("expected");
                    assertThat(expectedSent).hasSize(3);
                    for (int i = 0; i < 3; i++) {
                        JsonNode c = lastRichPreviewResp.get().get("concepts").get(i);
                        JsonNode e = expectedSent.get(i);
                        assertThat(e.get("identifier").asText()).isEqualTo(c.get("identifier").asText());
                        assertThat(e.get("canonical_text").asText()).isEqualTo(c.get("canonical_text").asText());
                        assertThat(e.get("version").asInt()).isEqualTo(c.get("target_version").asInt());
                        assertThat(e.get("check_passed").asBoolean())
                                .isEqualTo(c.get("check_result").get("passed").asBoolean());
                    }

                    // B18 定稿报告展示新版本与级联记录
                    assertThat(page.locator("#tl-finalize-preview-modal").isVisible()).isFalse();
                    assertThat(page.locator("#tl-finalize-report-panel").isVisible()).isTrue();
                    String reportText = page.locator("#tl-finalize-report-panel").innerText();
                    assertThat(reportText)
                            .contains("def/sm9b/base@2")
                            .contains("级联记录")
                            .contains("由上层按规则自行处理，仅作记录")
                            .contains("def/sm9b/up_cascade@2");

                    // ==================== B17 不预演直接定稿（额外确认弹窗） ====================
                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='直接定稿试验']"));

                    lastFinalizeReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-direct-finalize"));
                    assertThat(page.locator("#tl-direct-finalize-modal").isVisible()).isTrue();
                    assertThat(page.locator("#tl-direct-finalize-modal").innerText())
                            .contains("未预演，结果以实际定稿为准");
                    assertThat(lastFinalizeReq.get()).as("点直接定稿但未二次确认时不能发请求").isNull();

                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-direct-finalize"));
                    assertThat(lastFinalizeReq.get()).isNotNull();
                    assertThat(lastFinalizeReq.get().has("expected")).isFalse();
                    assertThat(page.locator("#tl-finalize-report-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-finalize-report-panel").innerText()).contains("def/sm9b/direct_one@1");

                    // ==================== B20 单类型详情标为不再推荐与被依赖弹窗 ====================
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='types']"));
                    clickAndRequireReaction(page, tracker,
                            page.locator("#tl-types-tbody tr.clickable-row[data-key='def/sm9b/dep_target']"));
                    // 切换到 @1：此时最新定稿版本引用 @1 的上层为 dep_upper@1，另有 1 个上层 dep_upper_v2@1 最新版本引用其他版本 @2
                    page.locator("#tl-detail-target-select").selectOption("v:1");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#btn-tl-deprecate-version").isVisible()).isTrue();

                    clickAndSettle(tracker, page.locator("#btn-tl-deprecate-version"));
                    assertThat(page.locator("#tl-deprecate-modal").isVisible()).isTrue();
                    String depModalText = page.locator("#tl-deprecate-modal").innerText();
                    assertThat(depModalText)
                            .contains("最新定稿版本引用该版本的已定稿上层类型")
                            .contains("def/sm9b/dep_upper@1")
                            .contains("另有 1 个已定稿上层类型的最新版本引用该类型的其他版本")
                            .contains("引用该类型（不论哪个版本）的进行中草稿")
                            .contains("def/sm9b/dep_draft")
                            .contains("被依赖引用草稿设计");

                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-deprecate"));
                    assertThat(page.locator("#tl-deprecate-modal").isVisible()).isFalse();
                    assertThat(page.locator("#tl-detail-meta").innerText()).contains("不再推荐");
                    assertThat(page.locator("#btn-tl-deprecate-version").isVisible()).isFalse();

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "type-library-29b-collab-flow", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(10)
    void ux211Item01AllWriteOperationsShowVisibleCompletionToast() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            Path repoRoot = findRepoRoot();
            String samplesJson = Files.readString(repoRoot.resolve("docs/design/types/samples.json"), StandardCharsets.UTF_8);

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // 1) 写操作 9a：确认导入（新建设计）
                    clickAndSettle(tracker, page.locator("#btn-tl-open-import"));
                    page.locator("#tl-import-textarea").fill(samplesJson);
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-import"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "确认导入（新建设计）", "已导入设计包“语言样例集·构件样例”（新建设计）。");

                    // 2) 写操作 9b：确认导入（替换设计）
                    clickAndSettle(tracker, page.locator("#btn-tl-ws-open-import"));
                    page.locator("#tl-import-textarea").fill(samplesJson);
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-import"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "确认导入（替换设计）", "已导入设计包“语言样例集·构件样例”（替换设计）。");

                    // 3) 写操作 7：预演后定稿
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-finalize-expected"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "预演后定稿", "已将设计“语言样例集·构件样例”定稿。");

                    // 4) 写操作 1：新建设计
                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-design"));
                    page.locator("#tl-new-design-name").fill("写操作提示全测设计");
                    clickAndSettle(tracker, page.locator("#btn-tl-submit-create-design"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "新建设计", "已创建设计“写操作提示全测设计”。");

                    // 5) 写操作 3：以最新定稿版本建立底稿（7 字段长表单 person）
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-create-kind-base"));
                    page.locator("#tl-base-type-input").fill("def/sample/basic/person");
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-base-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-create-base-draft"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "以最新定稿版本建立底稿", "已以最新定稿版本建立底稿，并经服务端读回逐字核对一致。");

                    // 6) 写操作 4：7 字段长表单底部保存草稿（点击保存后不手动滚屏）
                    page.locator("#tl-form-description").fill("一个人的基本信息（已更新描述）。");
                    page.evaluate("() => document.getElementById('btn-tl-verify-draft').scrollIntoView({ behavior: 'instant', block: 'center' })");
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-save-draft"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "保存草稿（7字段长表单底部）", "已保存并经服务端读回逐字核对一致。");

                    // 7) 写操作 2：新建全新类型草稿
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-start-blank-draft"));
                    page.locator("#tl-form-identifier").fill("def/sample/ux211/new_item");
                    page.locator("#tl-form-name").fill("新建提示验证项");
                    page.locator("#tl-form-sentence").fill("{v}。");
                    page.locator("input[data-field-prop='identifier'][data-field-idx='0']").fill("v");
                    page.locator("input[data-field-prop='name'][data-field-idx='0']").fill("值");
                    page.locator("input[data-field-prop='type'][data-field-idx='0']").fill("def/core/text");
                    page.locator("textarea[data-field-prop='description'][data-field-idx='0']").fill("值描述");
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-save-draft"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "新建全新类型草稿", "已保存并经服务端读回逐字核对一致。");

                    // 8) 写操作 5：删除草稿
                    clickAndSettle(tracker, page.locator("#btn-tl-delete-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-delete-draft"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "删除草稿", "已删除草稿“def/sample/ux211/new_item”。");

                    // 9) 写操作 6：放弃设计
                    clickAndSettle(tracker, page.locator("#btn-tl-abandon-current-design"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-abandon-design"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "放弃设计", "已放弃设计“写操作提示全测设计”。");

                    // 10) 写操作 8：直接定稿（含未通过时不弹成功提示条边界 + 通过时弹成功提示条）
                    httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"直接定稿失败边界\"}");
                    httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                            {
                              "design": "直接定稿失败边界",
                              "entry": {
                                "identifier": "def/sample/ux211/bad_v3",
                                "name": "引用缺失类型",
                                "sentence": "{x}。",
                                "fields": [
                                  { "identifier": "x", "name": "项", "quantity": "必填", "type": "def/sample/ux211/missing_target" }
                                ]
                              }
                            }
                            """);
                    httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"直接定稿成功提示\"}");
                    httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                            {
                              "design": "直接定稿成功提示",
                              "entry": {
                                "identifier": "def/sample/ux211/direct_ok",
                                "name": "直接定稿成功项",
                                "sentence": "{x}。",
                                "fields": [
                                  { "identifier": "x", "name": "项", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                                ]
                              }
                            }
                            """);
                    clickAndSettle(tracker, page.locator("#btn-refresh"));
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='直接定稿失败边界']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-direct-finalize"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-direct-finalize"));
                    int visibleToastsOnFailedDirectFinalize = countVisibleConceptToasts(page);
                    soft.assertThat(visibleToastsOnFailedDirectFinalize)
                            .as("直接定稿返回 finalized=false 时不得展示 .tl-toast-ok 成功提示条")
                            .isZero();

                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='直接定稿成功提示']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-direct-finalize"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-direct-finalize"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "直接定稿", "已将设计“直接定稿成功提示”定稿。");

                    // 11) 写操作 10：标为不再推荐（及常规返回列表再进详情时清空 #tl-detail-toast）
                    clickAndSettle(tracker, page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='types']"));
                    clickAndSettle(tracker,
                            page.locator("#tl-types-tbody tr.clickable-row[data-key='def/sample/basic/person']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-deprecate-version"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-deprecate"));
                    softAssertSingleVisibleConceptToastInViewport(
                            page, soft, "标为不再推荐", "已将版本 def/sample/basic/person@1 标为不再推荐。");

                    clickAndSettle(tracker, page.locator("#btn-tl-back"));
                    clickAndSettle(tracker,
                            page.locator("#tl-types-tbody tr.clickable-row[data-key='def/sample/basic/person']"));
                    soft.assertThat(countVisibleConceptToasts(page))
                            .as("常规从列表重新进入类型详情时应清空 #tl-detail-toast")
                            .isZero();

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item01-write-toasts", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(11)
    @SuppressWarnings("unchecked")
    void ux211Item02FinalizePreviewModalResetsScrollTopOnReopen() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            Path repoRoot = findRepoRoot();
            importDesignFileWithoutFinalizeViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/samples.json"));
            importDesignFileWithoutFinalizeViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/goal.json"));

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // 先打开 samples.json（12 个概念）的预演弹窗并滚到底部
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='语言样例集·构件样例']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    assertThat(page.locator("#tl-finalize-preview-modal").isVisible()).isTrue();

                    Map<String, Object> scrolled = (Map<String, Object>) page.evaluate("""
                            () => {
                              const body = document.getElementById('tl-finalize-preview-body');
                              const dialog = document.querySelector('#tl-finalize-preview-modal .tl-finalize-preview-dialog');
                              const target = (body && body.scrollHeight > body.clientHeight) ? body : dialog;
                              target.scrollTop = target.scrollHeight;
                              return {
                                id: target.id || '',
                                scrollTop: target.scrollTop,
                                scrollHeight: target.scrollHeight,
                                clientHeight: target.clientHeight
                              };
                            }
                            """);
                    assertThat(((Number) scrolled.get("scrollTop")).doubleValue())
                            .as("首次打开 12 个概念预演弹窗滚到底后 scrollTop 必须 > 200")
                            .isGreaterThan(200.0);

                    // 取消关闭预演弹窗，切到 goal.json（6 个概念）再次打开预演弹窗
                    clickAndSettle(tracker,
                            page.locator("#tl-finalize-preview-modal [data-close='tl-finalize-preview-modal']"));
                    assertThat(page.locator("#tl-finalize-preview-modal").isVisible()).isFalse();

                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='语言样例集·目标拆解']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    assertThat(page.locator("#tl-finalize-preview-modal").isVisible()).isTrue();

                    Map<String, Object> reopened = (Map<String, Object>) page.evaluate("""
                            () => {
                              const body = document.getElementById('tl-finalize-preview-body');
                              const dialog = document.querySelector('#tl-finalize-preview-modal .tl-finalize-preview-dialog');
                              const target = body || dialog;
                              return {
                                hasBody: Boolean(body),
                                id: target ? (target.id || '') : '',
                                scrollTop: target ? target.scrollTop : -1,
                                dialogScrollTop: dialog ? dialog.scrollTop : -1
                              };
                            }
                            """);
                    assertThat(((Number) reopened.get("scrollTop")).doubleValue())
                            .as("再次打开预演弹窗时可滚动容器 scrollTop 必须复位为 0 (实测: " + reopened + ")")
                            .isZero();
                    assertThat(((Number) reopened.get("dialogScrollTop")).doubleValue()).isZero();
                    assertThat(reopened.get("id"))
                            .as("预演弹窗独立滚动容器 ID 应为 tl-finalize-preview-body")
                            .isEqualTo("tl-finalize-preview-body");

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item02-preview-scroll-reset", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(12)
    void ux211Item03ConceptModalsTrapKeyboardFocusAndNeverEscapeBehindBackdrop() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();

            // 预置 1 个已定稿类型（供方式二底稿与标为不再推荐弹窗）、1 个正常进行中设计与 1 个静态检查失败设计
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"焦点基准已定稿设计\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "焦点基准已定稿设计",
                      "entry": {
                        "identifier": "def/ux211/focus_base",
                        "name": "焦点基准类型",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值说明" }
                        ]
                      }
                    }
                    """);
            httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize", "{\"design\":\"焦点基准已定稿设计\"}");

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"焦点正常进行中设计\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "焦点正常进行中设计",
                      "entry": {
                        "identifier": "def/ux211/focus_draft",
                        "name": "焦点草稿类型",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "草稿说明" }
                        ]
                      }
                    }
                    """);

            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"焦点预演失败设计\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                    {
                      "design": "焦点预演失败设计",
                      "entry": {
                        "identifier": "def/ux211/focus_fail_draft",
                        "name": "预演失败草稿",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/ux211/missing_ref" }
                        ]
                      }
                    }
                    """);

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // 1. #tl-create-design-modal
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-design"));
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-create-design-modal");
                    clickAndSettle(tracker, page.locator("#tl-create-design-modal [data-close='tl-create-design-modal']"));

                    // 2. #tl-import-design-modal + 专项反例 1a（未预览时末尾 #btn-tl-confirm-import 为 disabled）
                    clickAndSettle(tracker, page.locator("#btn-tl-open-import"));
                    soft.assertThat(page.locator("#btn-tl-confirm-import").isDisabled()).isTrue();
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-import-design-modal");
                    page.evaluate("() => document.getElementById('btn-tl-import-preview').focus()");
                    page.keyboard().press("Tab");
                    Map<String, Object> importAfterTab = inspectConceptModalFocus(page, "tl-import-design-modal");
                    soft.assertThat(importAfterTab.get("insideDialog"))
                            .as("导入弹窗末尾确认按钮 disabled 时，在 #btn-tl-import-preview 按 Tab 不得逃出弹窗")
                            .isEqualTo(true);
                    soft.assertThat(importAfterTab.get("activeId"))
                            .as("导入弹窗在 #btn-tl-import-preview 按 Tab 应跳过 disabled 按钮回到首项 #btn-tl-import-upload")
                            .isEqualTo("btn-tl-import-upload");
                    page.keyboard().press("Shift+Tab");
                    Map<String, Object> importAfterShiftTab = inspectConceptModalFocus(page, "tl-import-design-modal");
                    soft.assertThat(importAfterShiftTab.get("activeId"))
                            .as("导入弹窗在首项按 Shift+Tab 应跳过 disabled 按钮跳到 #btn-tl-import-preview")
                            .isEqualTo("btn-tl-import-preview");
                    clickAndSettle(tracker, page.locator("#tl-import-design-modal [data-close='tl-import-design-modal']"));

                    // 进入“焦点正常进行中设计”工作台
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='焦点正常进行中设计']"));

                    // 3. #tl-create-draft-modal（方式一 + 专项反例 1b：方式二未核验时末尾确认按钮 disabled）
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-create-draft-modal");
                    clickAndSettle(tracker, page.locator("#btn-tl-create-kind-base"));
                    soft.assertThat(page.locator("#btn-tl-confirm-create-base-draft").isDisabled()).isTrue();
                    page.evaluate("() => document.querySelector(\"#tl-create-base-box [data-close='tl-create-draft-modal']\").focus()");
                    page.keyboard().press("Tab");
                    Map<String, Object> baseAfterTab = inspectConceptModalFocus(page, "tl-create-draft-modal");
                    soft.assertThat(baseAfterTab.get("insideDialog"))
                            .as("新建草稿方式二未核验底稿时，在取消按钮按 Tab 不得逃出弹窗")
                            .isEqualTo(true);
                    soft.assertThat(baseAfterTab.get("activeId"))
                            .as("新建草稿方式二未核验底稿时，在取消按钮按 Tab 应回到 #btn-tl-create-kind-new")
                            .isEqualTo("btn-tl-create-kind-new");
                    clickAndSettle(tracker,
                            page.locator("#tl-create-base-box [data-close='tl-create-draft-modal']"));

                    // 4. #tl-unsaved-confirm-modal
                    page.locator("#tl-form-name").fill("焦点草稿类型_未保存");
                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isTrue();
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-unsaved-confirm-modal");
                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-stay"));
                    clickAndSettle(tracker, page.locator("#btn-tl-reset-draft"));

                    // 5. #tl-delete-draft-modal
                    clickAndSettle(tracker, page.locator("#btn-tl-delete-draft"));
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-delete-draft-modal");
                    clickAndSettle(tracker, page.locator("#tl-delete-draft-modal [data-close='tl-delete-draft-modal']"));

                    // 6. #tl-abandon-design-modal
                    clickAndSettle(tracker, page.locator("#btn-tl-abandon-current-design"));
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-abandon-design-modal");
                    clickAndSettle(tracker, page.locator("#tl-abandon-design-modal [data-close='tl-abandon-design-modal']"));

                    // 7. #ai-pack-modal（模拟剪贴板拒绝触发手动复制弹窗）
                    page.evaluate("""
                            () => {
                              const orig = navigator.clipboard && navigator.clipboard.writeText
                                ? navigator.clipboard.writeText.bind(navigator.clipboard)
                                : null;
                              window.__origWriteText211 = orig;
                              Object.defineProperty(navigator, 'clipboard', {
                                configurable: true,
                                value: { writeText: () => Promise.reject(new Error('clipboard blocked')) }
                              });
                            }
                            """);
                    clickAndSettle(tracker, page.locator("#btn-tl-copy-aipack"));
                    assertThat(page.locator("#ai-pack-modal").isVisible()).isTrue();
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "ai-pack-modal");
                    clickAndSettle(tracker, page.locator("#ai-pack-modal [data-close='ai-pack-modal']"));

                    // 8. #tl-finalize-preview-modal（通过态 + 专项反例 2：点击弹窗 h3 标题与点击遮罩 (10,10) 后按 Tab / Shift+Tab）
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-finalize-preview-modal");

                    page.locator("#tl-finalize-preview-modal h3").click();
                    page.keyboard().press("Shift+Tab");
                    Map<String, Object> h3ShiftTab = inspectConceptModalFocus(page, "tl-finalize-preview-modal");
                    soft.assertThat(h3ShiftTab.get("insideDialog"))
                            .as("点击预演弹窗 h3 标题后按 Shift+Tab 焦点必须留在弹窗内 (实际: " + h3ShiftTab.get("activeDesc") + ")")
                            .isEqualTo(true);
                    soft.assertThat(h3ShiftTab.get("matchesLast"))
                            .as("点击预演弹窗 h3 标题后按 Shift+Tab 应聚焦末项")
                            .isEqualTo(true);

                    page.locator("#tl-finalize-preview-modal h3").click();
                    page.keyboard().press("Tab");
                    Map<String, Object> h3Tab = inspectConceptModalFocus(page, "tl-finalize-preview-modal");
                    soft.assertThat(h3Tab.get("insideDialog"))
                            .as("点击预演弹窗 h3 标题后按 Tab 焦点必须留在弹窗内")
                            .isEqualTo(true);
                    soft.assertThat(h3Tab.get("matchesFirst"))
                            .as("点击预演弹窗 h3 标题后按 Tab 应聚焦首项")
                            .isEqualTo(true);

                    page.mouse().click(10, 10);
                    assertThat(page.locator("#tl-finalize-preview-modal").isVisible()).isTrue();
                    page.keyboard().press("Shift+Tab");
                    Map<String, Object> backdropShiftTab = inspectConceptModalFocus(page, "tl-finalize-preview-modal");
                    soft.assertThat(backdropShiftTab.get("insideDialog"))
                            .as("点击遮罩 (10,10) 后按 Shift+Tab 焦点不得逃到背后元素")
                            .isEqualTo(true);
                    soft.assertThat(backdropShiftTab.get("matchesLast"))
                            .as("点击遮罩 (10,10) 后按 Shift+Tab 应聚焦末项")
                            .isEqualTo(true);

                    page.mouse().click(10, 10);
                    page.keyboard().press("Tab");
                    Map<String, Object> backdropTab = inspectConceptModalFocus(page, "tl-finalize-preview-modal");
                    soft.assertThat(backdropTab.get("insideDialog"))
                            .as("点击遮罩 (10,10) 后按 Tab 焦点不得逃到背后元素")
                            .isEqualTo(true);
                    soft.assertThat(backdropTab.get("matchesFirst"))
                            .as("点击遮罩 (10,10) 后按 Tab 应聚焦首项")
                            .isEqualTo(true);

                    clickAndSettle(tracker,
                            page.locator("#tl-finalize-preview-modal [data-close='tl-finalize-preview-modal']"));

                    // 9. #tl-direct-finalize-modal
                    clickAndSettle(tracker, page.locator("#btn-tl-direct-finalize"));
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-direct-finalize-modal");
                    clickAndSettle(tracker, page.locator("#tl-direct-finalize-modal [data-close='tl-direct-finalize-modal']"));

                    // 专项反例 1c：预演检查未通过时 #btn-tl-confirm-finalize-expected 为 disabled，按 Tab 绝不落到背后 #btn-tl-direct-finalize
                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='焦点预演失败设计']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    soft.assertThat(page.locator("#btn-tl-confirm-finalize-expected").isDisabled()).isTrue();
                    page.evaluate("() => document.querySelector(\"#tl-finalize-preview-modal [data-close='tl-finalize-preview-modal']\").focus()");
                    page.keyboard().press("Tab");
                    Map<String, Object> failPreviewTab = inspectConceptModalFocus(page, "tl-finalize-preview-modal");
                    soft.assertThat(failPreviewTab.get("insideDialog"))
                            .as("预演检查未通过（确认定稿按钮 disabled）时，在取消按钮按 Tab 绝不能落到遮罩后的 #btn-tl-direct-finalize (实际: "
                                    + failPreviewTab.get("activeDesc") + ")")
                            .isEqualTo(true);
                    soft.assertThat(failPreviewTab.get("matchesFirst")).isEqualTo(true);
                    soft.assertThat(failPreviewTab.get("activeId")).isNotEqualTo("btn-tl-direct-finalize");
                    clickAndSettle(tracker,
                            page.locator("#tl-finalize-preview-modal [data-close='tl-finalize-preview-modal']"));

                    // 10. #tl-deprecate-modal
                    clickAndSettle(tracker, page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='types']"));
                    clickAndSettle(tracker,
                            page.locator("#tl-types-tbody tr.clickable-row[data-key='def/ux211/focus_base']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-deprecate-version"));
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "tl-deprecate-modal");
                    clickAndSettle(tracker, page.locator("#tl-deprecate-modal [data-close='tl-deprecate-modal']"));

                    // 非白名单边界：需求管理页 #requirement-modal 打开关闭不受影响
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='requirements']"));
                    clickAndSettle(tracker, page.locator("#btn-new-req"));
                    assertThat(page.locator("#requirement-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#requirement-modal [data-close='requirement-modal']"));
                    assertThat(page.locator("#requirement-modal").isVisible()).isFalse();

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item03-modal-focus-trap", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(13)
    @SuppressWarnings("unchecked")
    void ux211Item04LongModalContentScrollsIndependentlyWithStickyBottomActions() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            Path repoRoot = findRepoRoot();
            Path samplesPath = repoRoot.resolve("docs/design/types/samples.json");
            String samplesJson = Files.readString(samplesPath, StandardCharsets.UTF_8);

            importDesignFileWithoutFinalizeViaHttp(http, baseUrl, samplesPath);

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='语言样例集·构件样例']"));

                    // 1) #tl-finalize-preview-modal（samples.json 12 概念长列表溢出）
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    softAssertStickyModalLayoutAndScroll(
                            page, soft, "tl-finalize-preview-modal", "tl-finalize-preview-body",
                            "#tl-finalize-preview-modal .modal-actions", true, 250);
                    clickAndSettle(tracker,
                            page.locator("#tl-finalize-preview-modal [data-close='tl-finalize-preview-modal']"));

                    // 2) #tl-import-design-modal（粘贴 samples.json 预览 12 行变更表溢出）
                    clickAndSettle(tracker, page.locator("#btn-tl-ws-open-import"));
                    page.locator("#tl-import-textarea").fill(samplesJson);
                    clickAndSettle(tracker, page.locator("#btn-tl-import-preview"));
                    softAssertStickyModalLayoutAndScroll(
                            page, soft, "tl-import-design-modal", "tl-import-modal-body",
                            "#tl-import-design-modal .modal-actions", true, 180);
                    clickAndSettle(tracker,
                            page.locator("#tl-import-design-modal [data-close='tl-import-design-modal']"));

                    // 3) #tl-abandon-design-modal（12 草稿非溢出态底栏可见性核对，不断言 scrollHeight > clientHeight）
                    clickAndSettle(tracker, page.locator("#btn-tl-abandon-current-design"));
                    softAssertStickyModalLayoutAndScroll(
                            page, soft, "tl-abandon-design-modal", "tl-abandon-design-modal-body",
                            "#tl-abandon-design-modal .modal-actions", false, 0);
                    clickAndSettle(tracker,
                            page.locator("#tl-abandon-design-modal [data-close='tl-abandon-design-modal']"));

                    // 4) 定稿 samples.json 后进入新设计，验证 #tl-create-draft-modal 方式一短内容 + 方式二 person 底稿单层滚动溢出
                    httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                            "{\"design\":\"语言样例集·构件样例\"}");
                    httpPostJson200(http, baseUrl, "/api/type-library/designs",
                            "{\"name\":\"新建草稿底栏滚动测试\"}");
                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='新建草稿底栏滚动测试']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));

                    // 方式一：短内容首屏可见，且方式二 .modal-actions 隐藏
                    softAssertStickyModalLayoutAndScroll(
                            page, soft, "tl-create-draft-modal", "tl-create-new-scroll-body",
                            "#tl-create-new-box .modal-actions", false, 0);
                    soft.assertThat(page.locator("#tl-create-base-box .modal-actions").isVisible())
                            .as("方式一激活时方式二的 .modal-actions 应隐藏")
                            .isFalse();

                    // 方式二：核验 def/sample/basic/person 底稿，解除内层 400px 嵌套滚动上限，由 #tl-create-base-scroll-body 单层滚动溢出
                    clickAndSettle(tracker, page.locator("#btn-tl-create-kind-base"));
                    page.locator("#tl-base-type-input").fill("def/sample/basic/person");
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-base-draft"));
                    soft.assertThat(page.locator("#tl-create-new-box .modal-actions").isVisible())
                            .as("方式二激活时方式一的 .modal-actions 应隐藏")
                            .isFalse();
                    softAssertStickyModalLayoutAndScroll(
                            page, soft, "tl-create-draft-modal", "tl-create-base-scroll-body",
                            "#tl-create-base-box .modal-actions", true, 200);
                    String innerMaxHeight = (String) page.evaluate(
                            "() => window.getComputedStyle(document.getElementById('tl-base-verify-result')).maxHeight");
                    soft.assertThat(innerMaxHeight)
                            .as(".tl-modal-sticky-shell 内应解除 .tl-base-verify-result 的 400px 嵌套滚动上限")
                            .isEqualTo("none");
                    clickAndSettle(tracker,
                            page.locator("#tl-create-base-box [data-close='tl-create-draft-modal']"));

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item04-modal-sticky-actions", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(14)
    void ux211Item05VerifyAndSaveDraftKeepConfirmBarAndSuccessToastInViewport() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            importAndFinalizeDesignFileViaHttp(http, baseUrl, findRepoRoot().resolve("docs/design/types/samples.json"));
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"保存免折返测试设计\"}");

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='保存免折返测试设计']"));

                    // 以 def/sample/basic/person（7 字段长表单）建立底稿
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-create-kind-base"));
                    page.locator("#tl-base-type-input").fill("def/sample/basic/person");
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-base-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-create-base-draft"));

                    // 修改描述，滚到表单底部点击 #btn-tl-verify-draft
                    page.locator("#tl-form-description").fill("一个人的基本信息（免来回滚动核验与保存）。");
                    page.evaluate("() => document.getElementById('btn-tl-verify-draft').scrollIntoView({ behavior: 'instant', block: 'center' })");
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-draft"));

                    // 不手动滚屏：断言 #tl-verify-check-box 与 #btn-tl-confirm-save-draft 整块均在 [0, 900] 视口内（不依赖第 6 条新增 DOM）
                    Map<String, Object> checkBoxGeo = measureElementViewportGeometry(page, "#tl-verify-check-box");
                    Map<String, Object> confirmBtnGeo = measureElementViewportGeometry(page, "#btn-tl-confirm-save-draft");
                    soft.assertThat(checkBoxGeo.get("inViewport"))
                            .as("点击核验修改后不手动滚屏，#tl-verify-check-box 应整块落在 1440×900 视口内: " + checkBoxGeo)
                            .isEqualTo(true);
                    soft.assertThat(confirmBtnGeo.get("inViewport"))
                            .as("点击核验修改后不手动滚屏，#btn-tl-confirm-save-draft 应通过吸底整块落在 1440×900 视口内: " + confirmBtnGeo)
                            .isEqualTo(true);

                    // 点击 #btn-tl-confirm-save-draft，不手动滚屏：断言 #tl-editor-save-toast 文案及整块在 [0, 900] 视口内
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-save-draft"));
                    Map<String, Object> toastGeo = measureElementViewportGeometry(page, "#tl-editor-save-toast");
                    soft.assertThat(toastGeo.get("text"))
                            .as("保存后 #tl-editor-save-toast 文案应精确匹配")
                            .isEqualTo("已保存并经服务端读回逐字核对一致。");
                    soft.assertThat(toastGeo.get("inViewport"))
                            .as("从长表单底部点击确认保存后不手动滚屏，#tl-editor-save-toast 应整块落在 1440×900 视口内: " + toastGeo)
                            .isEqualTo(true);

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item05-verify-save-viewport", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(15)
    @SuppressWarnings("unchecked")
    void ux211Item06LineDiffSummaryMatchesRenderedDiffRowsAndCanonicalLineRule() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            importAndFinalizeDesignFileViaHttp(http, baseUrl, findRepoRoot().resolve("docs/design/types/samples.json"));
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"逐行差异三场景核验\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"逐行差异三场景核验\",\"identifier\":\"def/sample/basic/person\"}");

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                AtomicReference<String> lastVerifyCanonicalText = new AtomicReference<>();
                page.onResponse(resp -> {
                    try {
                        if (resp.url().endsWith("/api/type-library/drafts/verify") && resp.status() == 200) {
                            JsonNode body = JSON.readTree(resp.text());
                            if (body.has("canonical_text")) {
                                lastVerifyCanonicalText.set(body.get("canonical_text").asText());
                            }
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("解析 /drafts/verify 响应失败", ex);
                    }
                });

                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='逐行差异三场景核验']"));

                    // 场景 A：无改动直接核验 -> (0, 0, 106)
                    lastVerifyCanonicalText.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-draft"));
                    assertDiffSummaryMatchesDomAndExpected(page, "场景A(无改动)", lastVerifyCanonicalText.get(), 0, 0, 106);

                    // 场景 B：新增可选参数 default_region + 第 2 条类型校验 -> (13, 0, 119)
                    clickAndSettle(tracker, page.locator("#btn-tl-add-param"));
                    page.locator("input[data-param-prop='identifier'][data-param-idx='0']").fill("default_region");
                    page.locator("input[data-param-prop='name'][data-param-idx='0']").fill("默认地区");
                    page.locator("select[data-param-prop='quantity'][data-param-idx='0']").selectOption("可选");
                    page.locator("input[data-param-prop='type'][data-param-idx='0']").fill("def/core/text");

                    clickAndSettle(tracker, page.locator("#btn-tl-add-type-check"));
                    page.locator("select[data-tcheck-prop='form'][data-check-idx='1']").selectOption("自然语言");
                    page.locator("textarea[data-tcheck-prop='content'][data-check-idx='1']")
                            .fill("{$default_region} 有值时，口径按该地区习惯核对");

                    lastVerifyCanonicalText.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-draft"));
                    assertDiffSummaryMatchesDomAndExpected(
                            page, "场景B(新增参数与类型校验)", lastVerifyCanonicalText.get(), 13, 0, 119);

                    // 场景 C：重置后修改描述并删除原有类型校验 -> (1, 8, 99)
                    clickAndSettle(tracker, page.locator("#btn-tl-reset-draft"));
                    page.locator("#tl-form-description").fill("一个人的基本信息（已移除原类型校验）。");
                    clickAndSettle(tracker,
                            page.locator("button[data-form-action='remove-type-check'][data-check-idx='0']"));

                    lastVerifyCanonicalText.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-verify-draft"));
                    assertDiffSummaryMatchesDomAndExpected(
                            page, "场景C(改描述并删原类型校验)", lastVerifyCanonicalText.get(), 1, 8, 99);

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item06-diff-summary", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(16)
    @SuppressWarnings("unchecked")
    void ux211Item07CheckContentTextareasFitTwoLinesWithoutClipping() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            importAndFinalizeDesignFileViaHttp(http, baseUrl, findRepoRoot().resolve("docs/design/types/samples.json"));
            httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"校验输入框高度核验\"}");
            httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                    "{\"design\":\"校验输入框高度核验\",\"identifier\":\"def/sample/basic/person\"}");

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='校验输入框高度核验']"));

                    String explicitTwoLines = "第一行校验条件：{age} 不低于 0\n第二行校验条件：{age} 不高于 150";
                    String wrappedTwoLines = "当年龄、生日与默认地区同时填写时，须核对周岁换算口径与出生日期年份在当地习惯口径下保持一致且无任何矛盾。";

                    for (Map.Entry<String, String> sample : List.of(
                            Map.entry("显式换行两行", explicitTwoLines),
                            Map.entry("自动折两行", wrappedTwoLines))) {
                        Locator fCheckTa = page.locator("textarea[data-fcheck-prop='content']").first();
                        Locator tCheckTa = page.locator("textarea[data-tcheck-prop='content']").first();
                        fCheckTa.fill(sample.getValue());
                        tCheckTa.fill(sample.getValue());

                        Map<String, Object> fMetrics = (Map<String, Object>) page.evaluate("""
                                () => {
                                  const el = document.querySelector("textarea[data-fcheck-prop='content']");
                                  return {
                                    rows: el.rows,
                                    clientHeight: el.clientHeight,
                                    scrollHeight: el.scrollHeight
                                  };
                                }
                                """);
                        Map<String, Object> tMetrics = (Map<String, Object>) page.evaluate("""
                                () => {
                                  const el = document.querySelector("textarea[data-tcheck-prop='content']");
                                  return {
                                    rows: el.rows,
                                    clientHeight: el.clientHeight,
                                    scrollHeight: el.scrollHeight
                                  };
                                }
                                """);

                        soft.assertThat(((Number) fMetrics.get("rows")).intValue())
                                .as("字段校验 textarea (" + sample.getKey() + ") rows 应为 3")
                                .isEqualTo(3);
                        soft.assertThat(((Number) fMetrics.get("clientHeight")).intValue())
                                .as("字段校验 textarea (" + sample.getKey() + ") clientHeight 应 >= 56")
                                .isGreaterThanOrEqualTo(56);
                        soft.assertThat(((Number) fMetrics.get("scrollHeight")).intValue())
                                .as("字段校验 textarea (" + sample.getKey() + ") 两行文字不应发生纵向溢出裁切: " + fMetrics)
                                .isLessThanOrEqualTo(((Number) fMetrics.get("clientHeight")).intValue());

                        soft.assertThat(((Number) tMetrics.get("rows")).intValue())
                                .as("类型校验 textarea (" + sample.getKey() + ") rows 应为 3")
                                .isEqualTo(3);
                        soft.assertThat(((Number) tMetrics.get("clientHeight")).intValue())
                                .as("类型校验 textarea (" + sample.getKey() + ") clientHeight 应 >= 56")
                                .isGreaterThanOrEqualTo(56);
                        soft.assertThat(((Number) tMetrics.get("scrollHeight")).intValue())
                                .as("类型校验 textarea (" + sample.getKey() + ") 两行文字不应发生纵向溢出裁切: " + tMetrics)
                                .isLessThanOrEqualTo(((Number) tMetrics.get("clientHeight")).intValue());
                    }

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item07-check-textarea-height", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(17)
    @SuppressWarnings("unchecked")
    void ux211Item08WrappedWorkspaceActionButtonsMatchEmptyStatePrompt() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            String longDesc92 = "本设计用于验证当设计说明达到九十个汉字以上导致工作台顶栏右侧的七个操作按钮整排自然折行到标题组下方第二行时，左侧草稿栏与右侧编辑区两处空态提示文字均与顶栏按钮真实位置完全一致无偏差。";
            assertThat(longDesc92.length()).isGreaterThanOrEqualTo(90);

            ObjectNode createReq = NF.objectNode();
            createReq.put("name", "长说明按钮折行空态一致性测试");
            createReq.put("description", longDesc92);
            httpPostJson200(http, baseUrl, "/api/type-library/designs", JSON.writeValueAsString(createReq));

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='长说明按钮折行空态一致性测试']"));

                    Map<String, Object> geo = (Map<String, Object>) page.evaluate("""
                            () => {
                              const header = document.getElementById('tl-design-ws-header').getBoundingClientRect();
                              const titleGroup = document.querySelector('#tl-design-ws-header .concept-detail-title-group').getBoundingClientRect();
                              const actions = document.getElementById('tl-design-ws-collab-actions').getBoundingClientRect();
                              const createBtn = document.getElementById('btn-tl-open-create-draft').getBoundingClientRect();
                              return {
                                wrappedBelowTitle: actions.top >= titleGroup.bottom - 2,
                                btnInsideHeader:
                                  createBtn.top >= header.top - 1 &&
                                  createBtn.bottom <= header.bottom + 1 &&
                                  createBtn.left >= header.left - 1 &&
                                  createBtn.right <= header.right + 1,
                                titleBottom: titleGroup.bottom,
                                actionsTop: actions.top
                              };
                            }
                            """);
                    assertThat(geo.get("wrappedBelowTitle"))
                            .as("90 字长说明下 #tl-design-ws-collab-actions 应折行至标题组下方: " + geo)
                            .isEqualTo(true);
                    assertThat(geo.get("btnInsideHeader"))
                            .as("#btn-tl-open-create-draft 折行后仍位于 #tl-design-ws-header 顶栏内: " + geo)
                            .isEqualTo(true);

                    String sidebarEmptyText = page.locator("#tl-design-drafts-list").innerText().trim();
                    String editorEmptyText = page.locator("#tl-editor-empty-placeholder").innerText().trim();
                    assertThat(sidebarEmptyText)
                            .contains("顶栏“+ 新建草稿”")
                            .doesNotContain("右上角");
                    assertThat(editorEmptyText)
                            .contains("顶栏“+ 新建草稿”")
                            .doesNotContain("右上角");

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item08-wrapped-header-prompt", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(18)
    void ux211Item09DesignsEmptyStateMentionsBothCreateAndImport() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    String emptyText = page.locator("#tl-designs-tbody").innerText().trim();
                    assertThat(emptyText).isEqualTo(
                            "当前没有匹配的设计，可点击右上角“+ 新建设计”创建，或点击“导入设计包”导入。");

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item09-designs-empty-state", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(19)
    void ux211Item10FinalizeReportHeadingsDisplayExactVersionAndCascadeCounts() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            importDesignFileWithoutFinalizeViaHttp(http, baseUrl, findRepoRoot().resolve("docs/design/types/samples.json"));

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                AtomicReference<JsonNode> lastFinalizeResp = new AtomicReference<>();
                page.onResponse(resp -> {
                    try {
                        if (resp.url().endsWith("/api/type-library/designs/finalize") && resp.status() == 200) {
                            lastFinalizeResp.set(JSON.readTree(resp.text()));
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("解析 /designs/finalize 响应失败", ex);
                    }
                });

                try {
                    page.navigate(baseUrl + "/index.html#concepts/designs");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // 1) 定稿 samples.json -> versions=12, cascade=0
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='语言样例集·构件样例']"));
                    lastFinalizeResp.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-finalize-expected"));

                    JsonNode res1 = lastFinalizeResp.get();
                    assertThat(res1).isNotNull();
                    int vCount1 = res1.path("versions").size();
                    int cCount1 = res1.path("cascade").size();
                    assertThat(vCount1).isEqualTo(12);
                    assertThat(cCount1).isZero();

                    List<String> headings1 = page.locator("#tl-finalize-report-ok h4").allInnerTexts();
                    assertThat(headings1).containsExactly(
                            "本设计新定稿版本（共 " + vCount1 + " 项）",
                            "级联记录（共 " + cCount1 + " 项）");

                    // 2) 为 person 增加可选参数 default_region 并定稿 -> versions=1, cascade=7
                    httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"人员补充参数项数核验\"}");
                    httpPostJson200(http, baseUrl, "/api/type-library/drafts",
                            "{\"design\":\"人员补充参数项数核验\",\"identifier\":\"def/sample/basic/person\"}");
                    clickAndSettle(tracker, page.locator("#btn-tl-back-to-designs"));
                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='人员补充参数项数核验']"));

                    clickAndSettle(tracker, page.locator("#btn-tl-add-param"));
                    page.locator("input[data-param-prop='identifier'][data-param-idx='0']").fill("default_region");
                    page.locator("input[data-param-prop='name'][data-param-idx='0']").fill("默认地区");
                    page.locator("select[data-param-prop='quantity'][data-param-idx='0']").selectOption("可选");
                    page.locator("input[data-param-prop='type'][data-param-idx='0']").fill("def/core/text");

                    clickAndSettle(tracker, page.locator("#btn-tl-add-type-check"));
                    page.locator("select[data-tcheck-prop='form'][data-check-idx='1']").selectOption("自然语言");
                    page.locator("textarea[data-tcheck-prop='content'][data-check-idx='1']")
                            .fill("{$default_region} 有值时，口径按该地区习惯核对");

                    clickAndSettle(tracker, page.locator("#btn-tl-verify-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-save-draft"));

                    lastFinalizeResp.set(null);
                    clickAndSettle(tracker, page.locator("#btn-tl-preview-finalize"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-finalize-expected"));

                    JsonNode res2 = lastFinalizeResp.get();
                    assertThat(res2).isNotNull();
                    int vCount2 = res2.path("versions").size();
                    int cCount2 = res2.path("cascade").size();
                    assertThat(vCount2).isEqualTo(1);
                    assertThat(cCount2).isEqualTo(7);

                    List<String> headings2 = page.locator("#tl-finalize-report-ok h4").allInnerTexts();
                    assertThat(headings2).containsExactly(
                            "本设计新定稿版本（共 " + vCount2 + " 项）",
                            "级联记录（共 " + cCount2 + " 项）");
                    assertThat(page.locator("#tl-finalize-report-versions-title").count()).isEqualTo(1);
                    assertThat(page.locator("#tl-finalize-report-cascade-title").count()).isEqualTo(1);

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item10-finalize-report-counts", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(20)
    @SuppressWarnings("unchecked")
    void ux211Item11TypeListRowDescriptionExposesFullTextViaTitleAndInlineExpand() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            JsonNode typesResp = httpGetJson200(http, baseUrl, "/api/type-library/types");
            String typeRefDesc = null;
            String numberDesc = null;
            for (JsonNode t : typesResp.path("types")) {
                String id = t.path("identifier").asText();
                if ("def/core/type_ref".equals(id)) {
                    typeRefDesc = t.path("description").asText();
                } else if ("def/core/number".equals(id)) {
                    numberDesc = t.path("description").asText();
                }
            }
            assertThat(typeRefDesc).isNotNull().hasSize(129);
            assertThat(numberDesc).isEqualTo("有序");

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    page.navigate(baseUrl + "/index.html#concepts");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // 1) 默认状态：def/core/type_ref 单行截断（scrollWidth > clientWidth）、title 等于全文、展开按钮可见；短描述行展开按钮隐藏
                    Map<String, Object> defaultState = (Map<String, Object>) page.evaluate("""
                            () => {
                              const longRow = document.querySelector("#tl-types-tbody tr[data-key='def/core/type_ref']");
                              const longDesc = longRow.querySelector('.tl-row-desc');
                              const longBtn = longRow.querySelector("button[data-action='toggle-type-desc']");
                              const shortRow = document.querySelector("#tl-types-tbody tr[data-key='def/core/number']");
                              const shortDesc = shortRow.querySelector('.tl-row-desc');
                              const shortBtn = shortRow.querySelector("button[data-action='toggle-type-desc']");
                              return {
                                longTruncated: longDesc.scrollWidth > longDesc.clientWidth,
                                longTitle: longDesc.getAttribute('title'),
                                longBtnVisible: Boolean(longBtn && !longBtn.classList.contains('hidden') && longBtn.offsetWidth > 0),
                                longBtnText: longBtn ? longBtn.innerText.trim() : null,
                                shortTruncated: shortDesc.scrollWidth > shortDesc.clientWidth,
                                shortTitle: shortDesc.getAttribute('title'),
                                shortBtnVisible: Boolean(shortBtn && !shortBtn.classList.contains('hidden') && shortBtn.offsetWidth > 0)
                              };
                            }
                            """);
                    assertThat(defaultState.get("longTruncated")).isEqualTo(true);
                    assertThat(defaultState.get("longTitle"))
                            .as("B1 总表 .tl-row-desc 的 title 属性应包含完整描述全文")
                            .isEqualTo(typeRefDesc);
                    assertThat(defaultState.get("longBtnVisible"))
                            .as("发生单行截断的长描述行应展示 button[data-action='toggle-type-desc']")
                            .isEqualTo(true);
                    assertThat(defaultState.get("longBtnText")).isEqualTo("展开全文");
                    assertThat(defaultState.get("shortTruncated")).isEqualTo(false);
                    assertThat(defaultState.get("shortTitle")).isEqualTo(numberDesc);
                    assertThat(defaultState.get("shortBtnVisible"))
                            .as("未截断的短描述行（def/core/number）展开按钮应隐藏")
                            .isEqualTo(false);

                    // 2) 点击“展开全文”：留在列表页不跳详情，原地完整展示全文无截断
                    Locator toggleBtn = page.locator(
                            "#tl-types-tbody tr[data-key='def/core/type_ref'] button[data-action='toggle-type-desc']");
                    clickAndSettle(tracker, toggleBtn);
                    assertThat(page.locator("#tl-list-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-detail-panel").isVisible()).isFalse();

                    Map<String, Object> expandedState = (Map<String, Object>) page.evaluate("""
                            () => {
                              const longRow = document.querySelector("#tl-types-tbody tr[data-key='def/core/type_ref']");
                              const longDesc = longRow.querySelector('.tl-row-desc');
                              const longBtn = longRow.querySelector("button[data-action='toggle-type-desc']");
                              return {
                                text: longDesc.innerText.trim(),
                                btnText: longBtn.innerText.trim(),
                                noHorizontalClip: longDesc.scrollWidth <= longDesc.clientWidth,
                                noVerticalClip: longDesc.scrollHeight <= longDesc.clientHeight
                              };
                            }
                            """);
                    assertThat(expandedState.get("text")).isEqualTo(typeRefDesc);
                    assertThat(expandedState.get("btnText")).isEqualTo("收起全文");
                    assertThat(expandedState.get("noHorizontalClip")).isEqualTo(true);
                    assertThat(expandedState.get("noVerticalClip")).isEqualTo(true);

                    // 3) 点击“收起全文”：恢复单行截断
                    clickAndSettle(tracker, toggleBtn);
                    assertThat(page.locator("#tl-list-panel").isVisible()).isTrue();
                    assertThat(toggleBtn.innerText().trim()).isEqualTo("展开全文");
                    Boolean collapsedAgain = (Boolean) page.evaluate("""
                            () => {
                              const d = document.querySelector("#tl-types-tbody tr[data-key='def/core/type_ref'] .tl-row-desc");
                              return d.scrollWidth > d.clientWidth;
                            }
                            """);
                    assertThat(collapsedAgain).isTrue();

                    // 4) 点击该行全名单元格：正常打开单类型详情
                    clickAndSettle(tracker,
                            page.locator("#tl-types-tbody tr[data-key='def/core/type_ref'] td.mono"));
                    assertThat(page.locator("#tl-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-detail-id").innerText().trim()).isEqualTo("def/core/type_ref");

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "ux211-item11-type-list-desc-expand", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(21)
    @SuppressWarnings("unchecked")
    void step34ExecutionPlanPageCoversAllGoalsBlocksBidirectionalJumpsFocusTrapAndV9() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            Path repoRoot = findRepoRoot();

            // ==================== 第一部分：L1 / L2 未通过、无计划空态（has_plan:false）、400 错误及经引用/空 used_fields 分支 ====================
            String l1L2SeedJson = """
                    {
                      "finalized": [
                        {
                          "identifier": "def/lchk/leaf",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "叶子",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "初版" }
                          ]
                        },
                        {
                          "identifier": "def/lchk/leaf",
                          "version": 2,
                          "upgrade_reason": "自身修改",
                          "name": "叶子",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二版" }
                          ]
                        },
                        {
                          "identifier": "def/lchk/left",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "左支",
                          "sentence": "{a}。",
                          "fields": [
                            { "identifier": "a", "name": "左叶", "quantity": "必填", "type": "def/lchk/leaf@1" }
                          ]
                        },
                        {
                          "identifier": "def/lchk/right",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "右支",
                          "sentence": "{b}。",
                          "fields": [
                            { "identifier": "b", "name": "右叶", "quantity": "必填", "type": "def/lchk/leaf@2" }
                          ]
                        },
                        {
                          "identifier": "def/lchk/diamond",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "菱形冲突入口",
                          "sentence": "{l}，{r}。",
                          "fields": [
                            { "identifier": "l", "name": "左", "quantity": "必填", "type": "def/lchk/left@1" },
                            { "identifier": "r", "name": "右", "quantity": "必填", "type": "def/lchk/right@1" }
                          ]
                        },
                        {
                          "identifier": "def/lchk/defholder",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "定义容器",
                          "sentence": "{vdef}。",
                          "fields": [
                            { "identifier": "vdef", "name": "口径定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "定义值口径" }
                          ]
                        },
                        {
                          "identifier": "def/lchk/viaref",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "经引用与无字段校验样例",
                          "params": [
                            { "identifier": "flag", "name": "开关", "quantity": "必填", "type": "def/core/boolean" }
                          ],
                          "sentence": "{defs}，{picked}，{val}。",
                          "fields": [
                            { "identifier": "defs", "name": "容器列表", "quantity": "列表", "list_spec": { "min_items": 1 }, "type": "def/lchk/defholder@1" },
                            { "identifier": "picked", "name": "所选容器", "quantity": "必填", "ref_target": "defs", "description": "选一项" },
                            { "identifier": "val", "name": "动态值", "quantity": "必填", "type": "{picked.vdef}", "description": "按所选口径取值" }
                          ],
                          "type_checks": [
                            { "scope": "本身", "form": "表达式", "content": "{$flag} 等于 是" }
                          ]
                        }
                      ],
                      "corrupted_finalized": [
                        {
                          "identifier": "def/lchk/broken",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "锁定损坏入口",
                          "sentence": "{d}。",
                          "fields": [
                            { "identifier": "d", "name": "未锁定字段", "quantity": "必填", "type": "def/lchk/unfinalized_draft" }
                          ]
                        }
                      ],
                      "executions": [
                        {
                          "execution_id": "r99",
                          "stage": "init_only",
                          "entry_type": "def/lchk/leaf@1",
                          "status": "已创建"
                        }
                      ]
                    }
                    """;
            LinkStateSeeder.seed(dataSource, JSON.readTree(l1L2SeedJson), true, "link.check");

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                AtomicReference<JsonNode> lastPrepareReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastVoidReq = new AtomicReference<>();

                page.onRequest(req -> {
                    if (!"POST".equalsIgnoreCase(req.method())) {
                        return;
                    }
                    String url = req.url();
                    String postData = req.postData();
                    if (postData == null || postData.isBlank()) {
                        return;
                    }
                    try {
                        if (url.endsWith("/api/executions/prepare")) {
                            lastPrepareReq.set(JSON.readTree(postData));
                        } else if (url.endsWith("/api/executions/void")) {
                            lastVoidReq.set(JSON.readTree(postData));
                        }
                    } catch (Exception ignored) {
                        // 请求体解析异常由具体断言捕获
                    }
                });

                try {
                    page.navigate(baseUrl + "/index.html#executions");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // 1) B1 多版本候选加载 + B3/B4 无计划（has_plan: false）空态核对
                    String selectOptionsText = page.locator("#exec-entry-select").innerText();
                    assertThat(selectOptionsText)
                            .contains("def/lchk/leaf@2 · 叶子（最新）")
                            .contains("def/lchk/leaf@1 · 叶子");

                    Locator r99Row = page.locator("#exec-list-tbody tr[data-exec-id='r99']");
                    assertThat(r99Row.isVisible()).isTrue();
                    assertThat(r99Row.innerText()).contains("已创建").contains("无计划").contains("查看记录");

                    clickAndSettle(tracker, r99Row.locator("button[data-action='open-exec-btn']"));
                    assertThat(page.locator("#exec-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#exec-detail-no-plan-note").isVisible()).isTrue();
                    assertThat(page.locator("#exec-detail-no-plan-note").innerText().trim())
                            .isEqualTo("该执行处于“已创建”状态，未保存执行计划快照。");
                    assertThat(page.locator("#exec-detail-plan-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-detail-raw-json-details").isVisible()).isFalse();
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    assertThat(page.locator("#exec-main-view").isVisible()).isTrue();

                    // 2) B1 400 错误展示与清空预览
                    page.locator("#exec-entry-input").fill("def/core/text");
                    assertThat(page.locator("#btn-exec-preview").isDisabled()).isFalse();
                    tracker.setSuppressNon2xxRecording(true);
                    try {
                        page.locator("#btn-exec-preview").click();
                        tracker.waitForSettled();
                    } finally {
                        tracker.setSuppressNon2xxRecording(false);
                    }
                    assertThat(page.locator("#exec-preview-api-error").isVisible()).isTrue();
                    assertThat(page.locator("#exec-preview-api-error").innerText()).contains("TYPE_BUILTIN");
                    assertThat(page.locator("#exec-preview-result-box").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-clear-preview").isVisible()).isTrue();

                    clickAndSettle(tracker, page.locator("#btn-exec-clear-preview"));
                    assertThat(page.locator("#exec-preview-api-error").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-clear-preview").isVisible()).isFalse();

                    // 3) G1 / B2 L1（不存在版本 & 引用未锁定草稿）与 L2（菱形多版本冲突）问题表及准备按钮禁用
                    page.locator("#exec-entry-input").fill("def/lchk/leaf@99");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#exec-link-banner").innerText().trim())
                            .isEqualTo("链接校验未通过（结局：执行未开始，共 1 处问题）");
                    assertThat(page.locator("#exec-link-problems-wrap").isVisible()).isTrue();
                    assertThat(page.locator("#exec-link-problems-tbody").innerText())
                            .contains("L1")
                            .contains("版本不可用")
                            .contains("def/lchk/leaf@99")
                            .contains("设计")
                            .contains("执行未开始");
                    assertThat(page.locator("#exec-prepare-bar").isVisible()).isFalse();
                    assertThat(page.locator("#exec-preview-plan-box").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isTrue();

                    page.locator("#exec-entry-input").fill("def/lchk/broken@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#exec-link-problems-tbody").innerText())
                            .contains("L1")
                            .contains("def/lchk/broken@1")
                            .contains("#d")
                            .contains("不可用目标：def/lchk/unfinalized_draft");
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isTrue();

                    page.locator("#exec-entry-select").selectOption("def/lchk/diamond@1");
                    assertThat(page.locator("#exec-entry-input").inputValue()).isEqualTo("def/lchk/diamond@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#exec-link-banner").innerText().trim())
                            .isEqualTo("链接校验未通过（结局：执行未开始，共 1 处问题）");
                    assertThat(page.locator("#exec-link-problems-tbody").innerText())
                            .contains("L2")
                            .contains("版本冲突")
                            .contains("def/lchk/diamond@1")
                            .contains("冲突类型：def/lchk/leaf")
                            .contains("[1, 2]")
                            .contains("设计")
                            .contains("执行未开始");
                    assertThat(page.locator("#exec-link-problems-tbody button[data-exec-jump-type='def/lchk/leaf@1']").count())
                            .isEqualTo(1);
                    assertThat(page.locator("#exec-link-problems-tbody button[data-exec-jump-type='def/lchk/leaf@2']").count())
                            .isEqualTo(1);
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isTrue();

                    // 4) B5 经由引用（via_reference: true）与空 used_fields: [] / 无 after_field 判定时机分支核对
                    page.locator("#exec-entry-select").selectOption("def/lchk/viaref@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    String viarefPlanText = page.locator("#exec-preview-plan-box").innerText();
                    assertThat(viarefPlanText)
                            .contains("经由引用")
                            .contains("{picked.vdef}")
                            .contains("无本类型字段（[]）")
                            .contains("实例开始时立即判定")
                            .doesNotContain("锚定字段：");

                    // ==================== 第二部分：导入定稿样例集，验证未保存保护、双向互跳、3 入口全构件、确认依据、焦点陷阱与 V9 ====================
                    resetTypeTablesToBuiltinsOnly();
                    importAndFinalizeDesignFileViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/samples.json"));
                    importAndFinalizeDesignFileViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/goal.json"));
                    httpPostJson200(http, baseUrl, "/api/type-library/designs", "{\"name\":\"执行页离开保护测试设计\"}");
                    httpPostJson200(http, baseUrl, "/api/type-library/drafts", """
                            {
                              "design": "执行页离开保护测试设计",
                              "entry": {
                                "identifier": "def/exec_guard/draft_only",
                                "name": "仅草稿类型",
                                "sentence": "{v}。",
                                "fields": [
                                  { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "草稿字段" }
                                ]
                              }
                            }
                            """);

                    LinkRuntimeService kernelLinkService = new LinkRuntimeService(dataSource);
                    LinkCheckResult goalCheck = kernelLinkService.checkLink("def/goal/goal@1");
                    String expectedGoalPlanJson = CanonicalJsonPrinter.printJsonNode(ExecutionPlanBuilder.build(goalCheck));
                    LinkCheckResult eventCheck = kernelLinkService.checkLink("def/sample/dyn/event@1");
                    String expectedEventPlanJson = CanonicalJsonPrinter.printJsonNode(ExecutionPlanBuilder.build(eventCheck));
                    LinkCheckResult appraisalCheck = kernelLinkService.checkLink("def/sample/chain/appraisal@1");
                    String expectedAppraisalPlanJson = CanonicalJsonPrinter.printJsonNode(ExecutionPlanBuilder.build(appraisalCheck));

                    // 1) 未保存草稿点击顶栏「执行」页签触发 #tl-unsaved-confirm-modal 保护
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='concepts']"));
                    clickAndSettle(tracker, page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='designs']"));

                    clickAndSettle(tracker,
                            page.locator("#tl-designs-tbody button[data-action='open-design-row'][data-design='执行页离开保护测试设计']"));
                    page.locator("#tl-form-name").fill("仅草稿类型_未保存修改");

                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='executions']"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible())
                            .as("草稿有未保存修改时点击顶栏「执行」应弹出离开确认弹窗")
                            .isTrue();
                    assertThat(page.locator("#tab-concepts").isVisible()).isTrue();
                    assertThat(page.locator("#tab-executions").isVisible()).isFalse();

                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-stay"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isFalse();
                    assertThat(page.locator("#tl-form-name").inputValue()).isEqualTo("仅草稿类型_未保存修改");

                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='executions']"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-discard"));
                    assertThat(page.locator("#tab-executions").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#executions");

                    // 2) B2 #btn-tl-jump-exec-preview 显隐边界（内置隐藏、草稿隐藏、已定稿静态可见）与正向跳转预览
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='concepts']"));
                    clickAndSettle(tracker, page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='types']"));

                    clickAndSettle(tracker, page.locator("#tl-types-tbody tr[data-key='def/core/text']"));
                    assertThat(page.locator("#tl-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#btn-tl-jump-exec-preview").isVisible())
                            .as("内置类型详情顶栏不应显示 #btn-tl-jump-exec-preview")
                            .isFalse();
                    clickAndSettle(tracker, page.locator("#btn-tl-back"));

                    clickAndSettle(tracker, page.locator("#tl-types-tbody tr[data-key='def/exec_guard/draft_only']"));
                    assertThat(page.locator("#tl-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#btn-tl-jump-exec-preview").isVisible())
                            .as("草稿详情顶栏不应显示 #btn-tl-jump-exec-preview")
                            .isFalse();
                    clickAndSettle(tracker, page.locator("#btn-tl-back"));

                    clickAndSettle(tracker, page.locator("#tl-types-tbody tr[data-key='def/goal/goal']"));
                    assertThat(page.locator("#tl-detail-panel").isVisible()).isTrue();
                    Locator jumpPreviewBtn = page.locator("#btn-tl-jump-exec-preview");
                    assertThat(jumpPreviewBtn.isVisible())
                            .as("已定稿静态类型详情顶栏应显示 #btn-tl-jump-exec-preview")
                            .isTrue();
                    assertThat(jumpPreviewBtn.innerText().trim()).isEqualTo("预览执行计划");

                    clickAndSettle(tracker, jumpPreviewBtn);
                    assertThat(page.locator("#tab-executions").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#executions");
                    assertThat(page.locator("#exec-entry-input").inputValue()).isEqualTo("def/goal/goal@1");
                    assertThat(page.locator("#exec-entry-select").inputValue()).isEqualTo("def/goal/goal@1");

                    // 3) G2 / B5 & B6 对 def/goal/goal@1、def/sample/dyn/event@1、def/sample/chain/appraisal@1 全覆盖核对
                    // 3a. def/goal/goal@1
                    assertThat(page.locator("#exec-link-banner").innerText().trim())
                            .isEqualTo("链接校验通过（入口 def/goal/goal@1，依赖树共 6 个已定稿静态类型）");
                    assertThat(page.locator("#exec-preview-raw-json-pre").textContent())
                            .isEqualTo(expectedGoalPlanJson);
                    clickAndSettle(tracker, page.locator("#exec-preview-raw-json-details > summary"));
                    assertThat(page.locator("#exec-preview-raw-json-pre").isVisible()).isTrue();

                    Locator goalPreviewPlan = page.locator("#exec-preview-plan-box");
                    assertThat(goalPreviewPlan.locator(".exec-plan-static-types tbody tr").count()).isEqualTo(6);
                    assertThat(goalPreviewPlan.locator(".exec-plan-static-types tr[data-static-type='def/goal/goal@1']").innerText())
                            .contains("入口类型")
                            .contains("正常");
                    assertThat(goalPreviewPlan.locator(".exec-slot-card").count()).isEqualTo(3);
                    assertThat(goalPreviewPlan.locator(".exec-slot-card[data-defined-at='def/goal/effect@1#expected']").innerText())
                            .contains("值类型定义")
                            .contains("无静态字段直接使用该动态类型槽位（usages: []）");
                    assertThat(goalPreviewPlan.locator(".exec-slot-card[data-defined-at='def/goal/indicator@1#value_form']").innerText())
                            .contains("def/goal/effect@1#current")
                            .contains("{indicator.value_form}")
                            .contains("直接路径")
                            .contains("无传参（[]）");
                    assertThat(goalPreviewPlan.locator(".exec-slot-card[data-defined-at='def/goal/scenario_effect@1#scene_structure']").innerText())
                            .contains("复合类型定义")
                            .contains("def/goal/scenario_effect@1#scene");

                    Locator goalCard = goalPreviewPlan.locator(".exec-type-plan-card[data-type-plan='def/goal/goal@1']");
                    assertThat(goalCard.innerText())
                            .contains("无依据参数（params: []）")
                            .contains("1. beneficiaries")
                            .contains("2. scenario_effects")
                            .contains("3. restrictions")
                            .contains("4. resources")
                            .contains("无字段校验与类型校验（checks: []）")
                            .contains("静态类型重入")
                            .contains("def/goal/scenario_effect@1")
                            .contains("该静态类型上一次出现的实例");

                    Locator effectCard = goalPreviewPlan.locator(".exec-type-plan-card[data-type-plan='def/goal/effect@1']");
                    assertThat(effectCard.innerText())
                            .contains("$beneficiaries")
                            .contains("按引用")
                            .contains("动态值类型")
                            .contains("运行时确定")
                            .contains("def/goal/indicator@1#value_form")
                            .contains("值类型定义")
                            .contains("选择")
                            .contains("抽取")
                            .contains("系统")
                            .contains("锚定字段：expected")
                            .contains("前置条件：")
                            .contains("无可能递归点（recursion_points: []）");
                    assertThat(effectCard.locator(".exec-subblock-dependencies").innerText())
                            .contains("引用")
                            .contains("传参")
                            .contains("动态类型");

                    Locator restrictionCard = goalPreviewPlan.locator(".exec-type-plan-card[data-type-plan='def/goal/restriction@1']");
                    assertThat(restrictionCard.innerText())
                            .contains("自然语言")
                            .contains("AI")
                            .contains("内容通过类型检查之后")
                            .contains("无同实例重新生成依赖边（dependencies: []）");

                    Locator sceneCard = goalPreviewPlan.locator(".exec-type-plan-card[data-type-plan='def/goal/scenario_effect@1']");
                    assertThat(sceneCard.innerText())
                            .contains("动态复合类型")
                            .contains("路径上最近的动态复合类型实例");

                    // 3b. def/sample/dyn/event@1（D2 预解析传参非空 + 自然语言类型校验）
                    page.locator("#exec-entry-select").selectOption("def/sample/dyn/event@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#exec-preview-raw-json-pre").textContent())
                            .isEqualTo(expectedEventPlanJson);
                    Locator eventSlot = page.locator("#exec-preview-plan-box .exec-slot-card[data-defined-at='def/sample/dyn/event@1#detail_structure']");
                    assertThat(eventSlot.innerText())
                            .contains("复合类型定义")
                            .contains("共 2 处使用")
                            .contains("people = {witnesses}")
                            .contains("def/sample/basic/person@1")
                            .contains("列表");
                    assertThat(page.locator("#exec-preview-plan-box .exec-type-plan-card[data-type-plan='def/sample/basic/person@1']").innerText())
                            .contains("全部字段处理完后、还原检查之前")
                            .contains("AI");

                    // 3c. def/sample/chain/appraisal@1（空 dynamic_slots: [] + 按值/按引用并存 + 复合字段自然语言校验）
                    page.locator("#exec-entry-select").selectOption("def/sample/chain/appraisal@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#exec-preview-raw-json-pre").textContent())
                            .isEqualTo(expectedAppraisalPlanJson);
                    assertThat(page.locator("#exec-preview-plan-box .exec-empty-dynamic-slots").innerText().trim())
                            .isEqualTo("本依赖树无动态类型定义槽位（dynamic_slots: []）");
                    assertThat(page.locator("#exec-preview-plan-box .exec-type-plan-card[data-type-plan='def/sample/param/milestone@1'] .exec-subblock-params").innerText())
                            .contains("$people")
                            .contains("按引用")
                            .contains("$deadline")
                            .contains("按值")
                            .contains("$budget_cap");
                    assertThat(page.locator("#exec-preview-plan-box .exec-type-plan-card[data-type-plan='def/sample/list/team@1']").innerText())
                            .contains("列项通过列全核验之后、进入下层实例之前")
                            .contains("AI");

                    // 4) G3 / B2 准备执行：改动入口禁用按钮、拦截核对 expected_preview（确认依据三件套第 ③ 项）、视野内提示条及 409 PLAN_PREVIEW_STALE
                    page.locator("#exec-entry-select").selectOption("def/goal/goal@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#btn-exec-prepare").isDisabled())
                            .as("未填 stage 时准备执行按钮应禁用")
                            .isTrue();

                    page.locator("#exec-stage-input").fill("goal");
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isFalse();

                    page.locator("#exec-entry-input").fill("def/goal/effect@1");
                    assertThat(page.locator("#btn-exec-prepare").isDisabled())
                            .as("预览后修改入口类型但未重新预览时，准备执行按钮必须立即禁用")
                            .isTrue();
                    assertThat(page.locator("#exec-preview-stale-hint").isVisible()).isTrue();
                    assertThat(page.locator("#exec-preview-stale-hint").innerText().trim())
                            .isEqualTo("入口类型已改动，请重新点击“预览执行计划”后再保存");

                    page.locator("#exec-entry-input").fill("def/goal/goal@1");
                    assertThat(page.locator("#exec-preview-stale-hint").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isFalse();

                    lastPrepareReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));

                    JsonNode capturedPrepare = lastPrepareReq.get();
                    assertThat(capturedPrepare).as("POST /api/executions/prepare 请求必须被拦截到").isNotNull();
                    assertThat(capturedPrepare.path("stage").asText()).isEqualTo("goal");
                    assertThat(capturedPrepare.path("entry_type").asText()).isEqualTo("def/goal/goal@1");
                    assertThat(capturedPrepare.has("expected_preview")).isTrue();
                    assertThat(capturedPrepare.path("expected_preview").path("entry_type").asText())
                            .isEqualTo("def/goal/goal@1");
                    assertThat(capturedPrepare.path("expected_preview").path("plan_json").asText())
                            .isNotBlank()
                            .isEqualTo(expectedGoalPlanJson);

                    assertThat(page.locator("#exec-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#exec-detail-title").innerText().trim()).isEqualTo("执行 r01");
                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "准备执行 r01",
                            "已生成并保存执行 r01（环节 goal，入口 def/goal/goal@1）的执行计划。"
                    );
                    assertThat(page.locator("#exec-detail-meta-grid").innerText())
                            .contains("inst/goal[r01]")
                            .contains("快照来源：原样读取自 run_plan.plan_json（V9 固化保留，不随当前类型库重算）");
                    assertThat(page.locator("#exec-detail-raw-json-pre").textContent())
                            .isEqualTo(expectedGoalPlanJson);

                    // 返回主视图，验证 409 PLAN_PREVIEW_STALE 提示与重新预览生成 r02
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/dyn/event@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("event_stage");
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isFalse();

                    // 后台将 event@1 标为不再推荐，使当前预览过期
                    httpPostJson200(http, baseUrl, "/api/type-library/versions/deprecate",
                            "{\"name\":\"def/sample/dyn/event@1\"}");
                    tracker.setSuppressNon2xxRecording(true);
                    try {
                        page.locator("#btn-exec-prepare").click();
                        tracker.waitForSettled();
                    } finally {
                        tracker.setSuppressNon2xxRecording(false);
                    }
                    assertThat(page.locator("#exec-prepare-error").isVisible()).isTrue();
                    assertThat(page.locator("#exec-prepare-error").innerText())
                            .contains("预览结果已过期，请重新点击“预览执行计划”刷新后再保存")
                            .contains("PLAN_PREVIEW_STALE");
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isTrue();

                    // 重新点击预览后保存生成 r02
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#btn-exec-prepare").isDisabled()).isFalse();
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    assertThat(page.locator("#exec-detail-title").innerText().trim()).isEqualTo("执行 r02");
                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "准备执行 r02",
                            "已生成并保存执行 r02（环节 event_stage，入口 def/sample/dyn/event@1）的执行计划。"
                    );

                    // 5) G4 / B3 执行列表倒序（r02 在前、r01 在后）、筛选与重置联动
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    List<String> rowIdsDesc = (List<String>) page.evaluate("""
                            () => Array.from(document.querySelectorAll('#exec-list-tbody tr[data-exec-id]'))
                              .map(tr => tr.getAttribute('data-exec-id'))
                            """);
                    assertThat(rowIdsDesc).containsExactly("r02", "r01");
                    assertThat(page.locator("#btn-exec-filter-reset").isDisabled()).isTrue();

                    page.locator("#exec-filter-keyword").fill("event_stage");
                    assertThat(page.locator("#btn-exec-filter-reset").isDisabled()).isFalse();
                    assertThat(page.locator("#exec-list-tbody tr[data-exec-id]").count()).isEqualTo(1);
                    assertThat(page.locator("#exec-list-tbody tr[data-exec-id]").first().getAttribute("data-exec-id"))
                            .isEqualTo("r02");

                    page.locator("#exec-filter-status").selectOption("已结束");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#exec-list-tbody").innerText())
                            .contains("当前没有匹配的执行记录；可在上方选择已定稿静态类型预览并生成执行计划。");

                    clickAndSettle(tracker, page.locator("#btn-exec-filter-reset"));
                    assertThat(page.locator("#btn-exec-filter-reset").isDisabled()).isTrue();
                    assertThat(page.locator("#exec-list-tbody tr[data-exec-id]").count()).isEqualTo(2);

                    // 6) 从 r01 的 B5 计划快照反向跳回概念定义 def/goal/effect@1 详情，并将其标为不再推荐
                    clickAndSettle(tracker,
                            page.locator("#exec-list-tbody tr[data-exec-id='r01'] button[data-action='open-exec-btn']"));
                    assertThat(page.locator("#exec-detail-title").innerText().trim()).isEqualTo("执行 r01");
                    assertThat(page.locator("#exec-detail-plan-box .exec-plan-static-types tr[data-static-type='def/goal/effect@1']").innerText())
                            .contains("正常")
                            .doesNotContain("不再推荐");

                    clickAndSettle(tracker,
                            page.locator("#exec-detail-plan-box .exec-plan-static-types button[data-exec-jump-type='def/goal/effect@1']"));
                    assertThat(page.locator("#tab-concepts").isVisible()).isTrue();
                    assertThat(page.locator("#tl-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#tl-detail-id").innerText().trim()).isEqualTo("def/goal/effect");
                    assertThat(page.locator("#tl-detail-meta").innerText()).contains("当前查看 @1");

                    clickAndSettle(tracker, page.locator("#btn-tl-deprecate-version"));
                    clickAndSettle(tracker, page.locator("#btn-tl-confirm-deprecate"));
                    assertThat(page.locator("#tl-detail-meta").innerText()).contains("不再推荐");
                    assertThat(page.locator("#btn-tl-jump-exec-preview").isVisible())
                            .as("标为不再推荐的已定稿版本仍应显示 #btn-tl-jump-exec-preview")
                            .isTrue();

                    // 7) G5 / B7 #exec-void-modal 固定底栏、滚动复位、焦点循环陷阱（含标题/遮罩点击）、expected_current 拦截与 V9 页面闭环
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='executions']"));
                    if (!page.locator("#exec-detail-panel").isVisible()) {
                        clickAndSettle(tracker,
                                page.locator("#exec-list-tbody tr[data-exec-id='r01'] button[data-action='open-exec-btn']"));
                    }
                    assertThat(page.locator("#exec-detail-title").innerText().trim()).isEqualTo("执行 r01");

                    Locator detailVoidBtn = page.locator("#btn-exec-detail-void");
                    assertThat(detailVoidBtn.isVisible()).isTrue();
                    assertThat(detailVoidBtn.getAttribute("data-danger")).isEqualTo("true");

                    clickAndSettle(tracker, detailVoidBtn);
                    assertThat(page.locator("#exec-void-modal").isVisible()).isTrue();
                    assertThat(page.locator("#btn-exec-confirm-void").getAttribute("data-danger")).isEqualTo("true");

                    // 7a. 1440×900 首屏固定底栏可见 + 自动聚焦 + Tab/Shift+Tab 循环陷阱 + 点击标题与遮罩拉回
                    softAssertStickyModalLayoutAndScroll(
                            page, soft, "exec-void-modal", "exec-void-modal-body",
                            "#exec-void-modal .modal-actions", false, 0);
                    softVerifyModalAutoFocusAndTabCycle(page, soft, "exec-void-modal");

                    page.locator("#exec-void-modal h3").click();
                    page.keyboard().press("Shift+Tab");
                    Map<String, Object> voidH3ShiftTab = inspectConceptModalFocus(page, "exec-void-modal");
                    soft.assertThat(voidH3ShiftTab.get("insideDialog"))
                            .as("点击作废弹窗 h3 标题后按 Shift+Tab 焦点必须留在弹窗内")
                            .isEqualTo(true);
                    soft.assertThat(voidH3ShiftTab.get("matchesLast")).isEqualTo(true);

                    page.locator("#exec-void-modal h3").click();
                    page.keyboard().press("Tab");
                    Map<String, Object> voidH3Tab = inspectConceptModalFocus(page, "exec-void-modal");
                    soft.assertThat(voidH3Tab.get("insideDialog"))
                            .as("点击作废弹窗 h3 标题后按 Tab 焦点必须留在弹窗内")
                            .isEqualTo(true);
                    soft.assertThat(voidH3Tab.get("matchesFirst")).isEqualTo(true);

                    page.mouse().click(10, 10);
                    assertThat(page.locator("#exec-void-modal").isVisible()).isTrue();
                    page.keyboard().press("Shift+Tab");
                    Map<String, Object> voidBackdropShiftTab = inspectConceptModalFocus(page, "exec-void-modal");
                    soft.assertThat(voidBackdropShiftTab.get("insideDialog"))
                            .as("点击遮罩 (10,10) 后按 Shift+Tab 焦点不得逃出作废弹窗")
                            .isEqualTo(true);
                    soft.assertThat(voidBackdropShiftTab.get("matchesLast")).isEqualTo(true);

                    page.mouse().click(10, 10);
                    page.keyboard().press("Tab");
                    Map<String, Object> voidBackdropTab = inspectConceptModalFocus(page, "exec-void-modal");
                    soft.assertThat(voidBackdropTab.get("insideDialog"))
                            .as("点击遮罩 (10,10) 后按 Tab 焦点不得逃出作废弹窗")
                            .isEqualTo(true);
                    soft.assertThat(voidBackdropTab.get("matchesFirst")).isEqualTo(true);

                    // 7b. 独立滚动溢出与关闭重开 scrollTop === 0 复位核对
                    page.setViewportSize(1440, 350);
                    softAssertStickyModalLayoutAndScroll(
                            page, soft, "exec-void-modal", "exec-void-modal-body",
                            "#exec-void-modal .modal-actions", true, 80);
                    clickAndSettle(tracker, page.locator("#exec-void-modal [data-close='exec-void-modal']"));
                    assertThat(page.locator("#exec-void-modal").isVisible()).isFalse();

                    clickAndSettle(tracker, detailVoidBtn);
                    assertThat(page.locator("#exec-void-modal").isVisible()).isTrue();
                    Number reopenedScrollTop = (Number) page.evaluate(
                            "() => document.getElementById('exec-void-modal-body').scrollTop");
                    assertThat(reopenedScrollTop.doubleValue())
                            .as("再次打开 #exec-void-modal 时 #exec-void-modal-body.scrollTop 必须复位为 0")
                            .isZero();
                    page.setViewportSize(1440, 900);

                    // 7c. 拦截核对 POST /api/executions/void 携带 expected_current（确认依据三件套第 ③ 项）与可选 superseded_by
                    assertThat(page.locator("#exec-void-current-card").innerText())
                            .contains("r01")
                            .contains("goal")
                            .contains("def/goal/goal@1")
                            .contains("已就绪");
                    page.locator("#exec-void-superseded-by").fill("r02");
                    lastVoidReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-confirm-void"));

                    JsonNode capturedVoid = lastVoidReq.get();
                    assertThat(capturedVoid).as("POST /api/executions/void 请求必须被拦截到").isNotNull();
                    assertThat(capturedVoid.path("execution_id").asText()).isEqualTo("r01");
                    assertThat(capturedVoid.path("superseded_by").asText()).isEqualTo("r02");
                    assertThat(capturedVoid.has("expected_current")).isTrue();
                    assertThat(capturedVoid.path("expected_current").path("stage").asText()).isEqualTo("goal");
                    assertThat(capturedVoid.path("expected_current").path("entry_type").asText())
                            .isEqualTo("def/goal/goal@1");
                    assertThat(capturedVoid.path("expected_current").path("status").asText()).isEqualTo("已就绪");

                    assertThat(page.locator("#exec-void-modal").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-detail-void").isVisible()).isFalse();
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("已作废");
                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "详情作废执行 r01",
                            "已将执行 r01 作废（由 r02 取代）。"
                    );

                    // 7d. 页面级 V9 闭环验证：effect@1 已标不再推荐且 r01 已作废，但 r01 已存计划快照与原始规范 JSON 原样不变
                    assertThat(page.locator("#exec-detail-plan-box .exec-plan-static-types tr[data-static-type='def/goal/effect@1']").innerText())
                            .as("V9：r01 保存时尚未标不再推荐，事后标为不再推荐且作废 r01 后，已存计划快照仍保持“正常”")
                            .contains("正常")
                            .doesNotContain("不再推荐");
                    assertThat(page.locator("#exec-detail-raw-json-pre").textContent())
                            .as("V9：r01 的原始规范 JSON 必须与保存那一刻逐字节完全一致")
                            .isEqualTo(expectedGoalPlanJson);

                    // 点击被取代执行 r02 跳转按钮进入 r02，再切回 r01 点击“以此入口重新预览”对比当前类型库实时预览
                    clickAndSettle(tracker,
                            page.locator("#exec-detail-meta-grid button[data-action='open-superseded-exec'][data-exec-id='r02']"));
                    assertThat(page.locator("#exec-detail-title").innerText().trim()).isEqualTo("执行 r02");

                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    clickAndSettle(tracker,
                            page.locator("#exec-list-tbody tr[data-exec-id='r01'] button[data-action='open-exec-btn']"));
                    assertThat(page.locator("#exec-detail-title").innerText().trim()).isEqualTo("执行 r01");

                    clickAndSettle(tracker, page.locator("#btn-exec-repreview-entry"));
                    assertThat(page.locator("#exec-main-view").isVisible()).isTrue();
                    assertThat(page.locator("#exec-preview-plan-box .exec-plan-static-types tr[data-static-type='def/goal/effect@1']").innerText())
                            .as("以此入口重新预览读取当前最新类型库状态，effect@1 应显示“不再推荐”（与 r01 固化快照形成对照）")
                            .contains("不再推荐");

                    // 7e. B3 列表行内“作废执行”（无取代标识）与 #exec-main-toast 视野内完成提示条
                    Locator r02RowVoidBtn = page.locator(
                            "#exec-list-tbody tr[data-exec-id='r02'] button[data-action='void-exec-row']");
                    assertThat(r02RowVoidBtn.isVisible()).isTrue();
                    assertThat(r02RowVoidBtn.getAttribute("data-danger")).isEqualTo("true");
                    clickAndSettle(tracker, r02RowVoidBtn);
                    assertThat(page.locator("#exec-void-modal").isVisible()).isTrue();
                    lastVoidReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-confirm-void"));
                    assertThat(lastVoidReq.get()).isNotNull();
                    assertThat(lastVoidReq.get().has("superseded_by")).isFalse();
                    assertThat(lastVoidReq.get().path("expected_current").path("stage").asText())
                            .isEqualTo("event_stage");
                    assertThat(lastVoidReq.get().path("expected_current").path("status").asText())
                            .isEqualTo("已就绪");
                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "主列表作废执行 r02",
                            "已将执行 r02 作废。"
                    );

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step34-execution-plan-page-flow", t);
                }
            }
        } finally {
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(22)
    void stepP3BuildProgressOverviewStepDetailAndBatchGroupRunCoverG1AndG2() throws Exception {
        String origRepoRoot = progressProperties.getRepoRoot();
        String origCasesDir = workbenchProperties.getCasesDir();
        workbenchService.clearRunResults();
        try {
            Path repoRoot = progressService.resolveRepoRoot();
            CapabilityRegistry registry = DefaultCapabilities.registry();
            Set<String> registeredCapNames = DeliveryChecker.capabilityNamesOf(registry);

            ImplementationPlan plan = readCurrentImplementationPlan();
            DeliveryChecker.DetailedCheckReport report =
                    DeliveryChecker.checkDetailed(repoRoot, registeredCapNames);
            assertThat(report.isValid())
                    .withFailMessage(() -> "真实仓库 R1–R8 核对必须通过：" + report.issues())
                    .isTrue();

            int expectedTotalSteps = plan.stepsInOrder().size();
            int expectedCompletedSteps = report.validNotesByStep().size();
            ImplementationPlan.PlanStep expectedNextStep = plan.stepsInOrder().stream()
                    .filter(s -> !report.validNotesByStep().containsKey(s.step()))
                    .findFirst()
                    .orElse(null);

            Map<String, ImplementationPlan.PlanStage> stageByKey = new LinkedHashMap<>();
            for (ImplementationPlan.PlanStage st : plan.stages()) {
                stageByKey.put(st.key(), st);
            }

            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            JsonNode wbTreeBefore = httpGetJson200(http, baseUrl, "/api/workbench/tree");
            Map<String, JsonNode> wbLayerByKey = new LinkedHashMap<>();
            for (JsonNode wbLayer : wbTreeBefore.path("root").path("layers")) {
                wbLayerByKey.put(wbLayer.path("layerKey").asText(), wbLayer);
            }

            try (BrowserContext context = browser.newContext();
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                List<String> capturedRunNodeIds = new CopyOnWriteArrayList<>();
                page.onRequest(req -> {
                    if ("POST".equalsIgnoreCase(req.method()) && req.url().endsWith("/api/workbench/run")) {
                        try {
                            JsonNode body = JSON.readTree(req.postData());
                            capturedRunNodeIds.add(body.path("nodeId").asText());
                        } catch (Exception ex) {
                            throw new RuntimeException("解析 POST /api/workbench/run 请求体失败", ex);
                        }
                    }
                });

                try {
                    tracker.setContext("初始加载", "document");
                    page.navigate(baseUrl + "/index.html");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // ==================== 1. B1 总览与未开始步骤详情（G1） ====================
                    tracker.setContext("构建进度 / 顶栏导航", "button.tab-btn[data-tab='progress']");
                    clickAndRequireReaction(page, tracker, page.locator("header .tab-nav button[data-tab='progress']"));
                    assertThat(page.locator("#tab-progress").isVisible()).isTrue();
                    assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();
                    assertThat(page.locator("#prog-detail-view").isVisible()).isFalse();
                    assertThat(page.locator("#prog-milestone-view").isVisible()).isFalse();
                    assertThat(page.locator("#prog-step-not-found-panel").isVisible()).isFalse();
                    assertThat(page.locator("#prog-milestone-not-found-panel").isVisible()).isFalse();
                    assertThat(page.locator("#prog-source-error-panel").isVisible()).isFalse();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress");

                    assertThat(page.locator("#prog-plan-file").innerText().trim()).isEqualTo(plan.planFile());
                    assertThat(page.locator("#prog-overall-steps").innerText().trim())
                            .isEqualTo("已完成 " + expectedCompletedSteps + " / " + expectedTotalSteps + " 步");

                    assertThat(plan.stages()).hasSize(11);
                    assertThat(page.locator("#prog-stages-tbody tr").count()).isEqualTo(plan.stages().size());

                    for (ImplementationPlan.PlanStage stage : plan.stages()) {
                        int stTotal = stage.steps().size();
                        int stCompleted = (int) stage.steps().stream()
                                .filter(s -> report.validNotesByStep().containsKey(s.step()))
                                .count();
                        String expectedStageStatus = stCompleted == 0
                                ? "未开始"
                                : (stCompleted == stTotal ? "已完成" : "进行中");
                        Path milestonePath = repoRoot.resolve("docs/milestones/stage-" + stage.key() + ".md");
                        boolean expectMilestone = Files.isRegularFile(milestonePath, LinkOption.NOFOLLOW_LINKS)
                                && !Files.isSymbolicLink(milestonePath);
                        if (Set.of("2", "3", "4", "5", "6").contains(stage.key())) {
                            assertThat(expectMilestone).isTrue();
                        }
                        String expectedMilestoneStatus = ProgressService.deriveMilestoneStatus(
                                stage.key(), stCompleted, stTotal, stage.milestoneTarget(), expectMilestone
                        );

                        Locator stageRow = page.locator("#prog-stages-tbody tr[data-stage-key='" + stage.key() + "']");
                        assertThat(stageRow.locator(
                                "button[data-action='open-milestone'][data-key='milestone:" + stage.key() + "']")
                                .isVisible()).isTrue();
                        String rowText = stageRow.innerText();
                        assertThat(rowText)
                                .contains("阶段 " + stage.key() + "：" + stage.name())
                                .contains(expectedStageStatus)
                                .contains(stCompleted + " / " + stTotal)
                                .contains(expectedMilestoneStatus)
                                .contains("查看里程碑");
                        if (!stage.milestoneTarget().isBlank()) {
                            assertThat(rowText).contains("目标：" + stage.milestoneTarget());
                        }
                        if (expectMilestone) {
                            assertThat(rowText)
                                    .contains("已过里程碑")
                                    .contains("docs/milestones/stage-" + stage.key() + ".md");
                        }
                    }

                    // 明确核对已封板阶段 0–3 完成步数
                    assertThat(page.locator("#prog-stages-tbody tr[data-stage-key='0']").innerText()).contains("9 / 9");
                    assertThat(page.locator("#prog-stages-tbody tr[data-stage-key='1']").innerText()).contains("9 / 9");
                    assertThat(page.locator("#prog-stages-tbody tr[data-stage-key='2']").innerText()).contains("12 / 12");
                    assertThat(page.locator("#prog-stages-tbody tr[data-stage-key='3']").innerText()).contains("5 / 5");

                    assertThat(expectedNextStep).as("当前真实仓库应存在未开始步骤").isNotNull();
                    String nextStageName = stageByKey.get(expectedNextStep.stageKey()).name();
                    String nextCardText = page.locator("#prog-next-step-card").innerText();
                    assertThat(nextCardText)
                            .contains("下一步")
                            .contains(expectedNextStep.step())
                            .contains(expectedNextStep.shortTitle())
                            .contains("阶段 " + expectedNextStep.stageKey() + "：" + nextStageName)
                            .contains(expectedNextStep.whatToDo());

                    // 点击“查看步骤详情”进入未开始步骤 B4 详情，核对全部空态与禁用运行按钮
                    tracker.setContext("构建进度 / 下一步卡片", "#btn-prog-next-step");
                    clickAndSettle(tracker, page.locator("#btn-prog-next-step"));
                    assertThat(page.locator("#prog-detail-view").isVisible()).isTrue();
                    assertThat(page.locator("#prog-overview-view").isVisible()).isFalse();
                    assertThat(page.evaluate("() => window.location.hash"))
                            .isEqualTo("#progress/" + expectedNextStep.step());
                    assertThat(page.locator("#prog-detail-title").innerText().trim())
                            .isEqualTo(expectedNextStep.step() + " · " + expectedNextStep.shortTitle());
                    assertThat(page.locator("#prog-detail-badges").innerText())
                            .contains("阶段 " + expectedNextStep.stageKey() + "：" + nextStageName)
                            .contains("未开始")
                            .contains("所属层：无");
                    assertThat(page.locator("#btn-prog-run-step-cases").isDisabled()).isTrue();
                    assertThat(page.locator("#prog-detail-summary-box").innerText().trim())
                            .isEqualTo("该步骤尚未开始（仓库中尚无交付说明）。");
                    assertThat(page.locator("#prog-plan-what").innerText().trim())
                            .isEqualTo(expectedNextStep.whatToDo());
                    assertThat(page.locator("#prog-plan-acceptance").innerText().trim())
                            .isEqualTo(expectedNextStep.acceptance());
                    assertThat(page.locator("#prog-plan-spec").innerText().trim())
                            .isEqualTo(expectedNextStep.spec());
                    assertThat(page.locator("#prog-detail-case-groups-box").innerText().trim())
                            .isEqualTo("本步无关联实现用例组。");
                    assertThat(page.locator("#prog-b5-features-list").innerText().trim())
                            .isEqualTo("该步骤尚未开始，暂无已交付功能。");
                    assertThat(page.locator("#prog-detail-not-included-box").innerText().trim())
                            .isEqualTo("无单独列出的排除事项。");

                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress");

                    // ==================== 2. B2 9 层能力汇总与验证台同源及层跳转（G1、G3） ====================
                    CapabilityLayer[] allLayers = CapabilityLayer.values();
                    assertThat(allLayers).hasSize(9);
                    assertThat(page.locator("#prog-layers-tbody tr").count()).isEqualTo(9);

                    for (CapabilityLayer layer : allLayers) {
                        Locator layerRow = page.locator(
                                "#prog-layers-tbody tr[data-layer-number='" + layer.number() + "']");
                        assertThat(layerRow.getAttribute("data-layer-key")).isEqualTo(layer.key());
                        List<RegisteredCapability> layerCaps = registry.byLayer(layer);
                        String rowText = layerRow.innerText();

                        if (!layerCaps.isEmpty()) {
                            int expectedLayerTotalCases = wbLayerByKey.get(layer.key()).path("totalCases").asInt();
                            Locator jumpBtn = layerRow.locator(
                                    "button[data-action='jump-wb-layer'][data-key='layer:" + layer.key() + "']");
                            assertThat(jumpBtn.isVisible()).isTrue();
                            assertThat(jumpBtn.innerText().trim()).isEqualTo(layer.displayLabel());
                            assertThat(rowText)
                                    .contains(layerCaps.size() + " 个能力")
                                    .contains("未运行 · 0/" + expectedLayerTotalCases);

                            Set<String> layerCapNameSet = layerCaps.stream()
                                    .map(RegisteredCapability::name)
                                    .collect(Collectors.toCollection(LinkedHashSet::new));
                            List<String> expectedSourceSteps = plan.stepsInOrder().stream()
                                    .map(ImplementationPlan.PlanStep::step)
                                    .filter(stId -> {
                                        DeliveryNote note = report.validNotesByStep().get(stId);
                                        return note != null && note.mergedInto() == null
                                                && note.features().stream().anyMatch(f ->
                                                        f.kind() == DeliveryNote.FeatureKind.CAPABILITY
                                                                && f.capabilities().stream().anyMatch(layerCapNameSet::contains));
                                    })
                                    .toList();
                            List<String> actualSourceSteps = layerRow
                                    .locator("button[data-action='open-step-from-layer']")
                                    .allInnerTexts()
                                    .stream()
                                    .map(String::trim)
                                    .toList();
                            assertThat(actualSourceSteps).containsExactlyElementsOf(expectedSourceSteps);
                        } else {
                            assertThat(layerRow.locator("button[data-action='jump-wb-layer']").count()).isZero();
                            assertThat(rowText)
                                    .contains(layer.displayLabel())
                                    .contains("尚无能力")
                                    .contains("-")
                                    .contains("—");
                        }
                    }

                    // 点击第 1 层来源步骤 1.1 进入详情，再返回总览
                    clickAndSettle(tracker, page.locator(
                            "#prog-layers-tbody tr[data-layer-number='1'] button[data-action='open-step-from-layer'][data-step='1.1']"));
                    assertThat(page.locator("#prog-detail-view").isVisible()).isTrue();
                    assertThat(page.locator("#prog-detail-title").innerText()).startsWith("1.1 · ");
                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();

                    // 点击第 5 层名称按钮跳往验证台，断言选中 layer:link
                    clickAndSettle(tracker, page.locator(
                            "#prog-layers-tbody button[data-action='jump-wb-layer'][data-key='layer:link']"));
                    assertThat(page.locator("#tab-workbench").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#workbench");
                    assertThat(isElementActive(page, "#wb-tree-container button[data-key='layer:link']")).isTrue();
                    assertThat(page.locator("#wb-node-badge-id").innerText().trim()).isEqualTo("layer:link");

                    // ==================== 3. B3 阶段步骤折叠联动与三态步骤行（G1、G2） ====================
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='progress']"));
                    assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();

                    if (!page.locator("#btn-prog-collapse-all-stages").isDisabled()) {
                        clickAndSettle(tracker, page.locator("#btn-prog-collapse-all-stages"));
                    }
                    assertThat(page.locator("#btn-prog-collapse-all-stages").isDisabled()).isTrue();
                    assertThat(page.locator("#btn-prog-expand-all-stages").isDisabled()).isFalse();
                    assertThat((Boolean) page.evaluate(
                            "() => Array.from(document.querySelectorAll('#prog-b3-stages-container details.prog-stage-details')).every(d => !d.open)"
                    )).isTrue();
                    assertThat(page.locator("#prog-stages-tbody button[data-action='toggle-stage']")
                            .allInnerTexts().stream().map(String::trim).toList())
                            .allMatch("展开步骤"::equals);

                    // 通过 B1 阶段 1 行“展开步骤”联动展开 B3 阶段 1
                    Locator toggleStage1Btn = page.locator(
                            "#prog-stages-tbody button[data-action='toggle-stage'][data-key='stage:1']");
                    clickAndSettle(tracker, toggleStage1Btn);
                    assertThat(toggleStage1Btn.innerText().trim()).isEqualTo("收起步骤");
                    Locator stage1Details = page.locator(
                            "#prog-b3-stages-container details.prog-stage-details[data-stage-key='1']");
                    assertThat((Boolean) stage1Details.evaluate("el => el.open")).isTrue();

                    assertThat(stage1Details.locator("tr[data-step='1.1']").innerText())
                            .contains("1.1")
                            .contains("已完成")
                            .contains("1 词法")
                            .contains("未运行 · 0/323");
                    assertThat(stage1Details.locator("tr[data-step='1.2']").innerText())
                            .contains("1.2")
                            .contains("已完成")
                            .contains("—")
                            .contains("无用例组");
                    assertThat(stage1Details.locator("tr[data-step='1.9']").innerText())
                            .contains("1.9")
                            .contains("已并入 1.4")
                            .contains("—")
                            .contains("无用例组");

                    // 全部展开后核对未开始步骤行
                    clickAndSettle(tracker, page.locator("#btn-prog-expand-all-stages"));
                    assertThat(page.locator("#btn-prog-expand-all-stages").isDisabled()).isTrue();
                    assertThat(page.locator("#btn-prog-collapse-all-stages").isDisabled()).isFalse();
                    assertThat((Boolean) page.evaluate(
                            "() => Array.from(document.querySelectorAll('#prog-b3-stages-container details.prog-stage-details')).every(d => d.open)"
                    )).isTrue();
                    assertThat(page.locator(
                            "#prog-b3-stages-container tr[data-step='" + expectedNextStep.step() + "']").innerText())
                            .contains(expectedNextStep.step())
                            .contains("未开始")
                            .contains("—")
                            .contains("无用例组");

                    // ==================== 4. B4 三态与 B5 四类功能详情（G2、G3） ====================
                    // 4a. 已并入步骤 1.9（not_included 为空数组）及“查看并入目标 1.4 →”跳转
                    clickAndSettle(tracker, page.locator(
                            "#prog-b3-stages-container tr[data-step='1.9'] button[data-action='open-step']"));
                    assertThat(page.locator("#prog-detail-view").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/1.9");
                    assertThat(page.locator("#prog-detail-badges").innerText()).contains("已并入 1.4");
                    assertThat(page.locator("#btn-prog-run-step-cases").isDisabled()).isTrue();
                    assertThat(page.locator("#prog-detail-summary-box").innerText())
                            .contains("本步骤已并入步骤 1.4 一并交付");
                    assertThat(page.locator("#prog-b5-features-list").innerText().trim())
                            .isEqualTo("本步已并入步骤 1.4，无独立功能条目。");
                    assertThat(page.locator("#prog-detail-not-included-box").innerText().trim())
                            .isEqualTo("无单独列出的排除事项。");

                    Locator openMergedBtn = page.locator(
                            "#prog-detail-badges button[data-action='open-merged-step'][data-key='1.4']");
                    assertThat(openMergedBtn.innerText().trim()).isEqualTo("查看并入目标 1.4 →");
                    clickAndSettle(tracker, openMergedBtn);
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/1.4");
                    assertThat(page.locator("#prog-detail-title").innerText()).startsWith("1.4 · ");
                    assertThat(page.locator("#prog-detail-badges").innerText())
                            .contains("已完成")
                            .contains("所属层：2 句法");

                    // 4b. 纯 document 步骤 0.1
                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    clickAndSettle(tracker, page.locator(
                            "#prog-b3-stages-container tr[data-step='0.1'] button[data-action='open-step']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/0.1");
                    Locator step01F1 = page.locator(
                            "#prog-b5-features-list .prog-feature-card[data-feature-id='F1'][data-feature-kind='document']");
                    assertThat(step01F1.isVisible()).isTrue();
                    assertThat(step01F1.innerText()).contains("文档").contains("AGENTS.md");
                    assertThat(step01F1.locator("button").count()).isZero();
                    DeliveryNote note01 = report.validNotesByStep().get("0.1");
                    for (String excl : note01.notIncluded()) {
                        assertThat(page.locator("#prog-detail-not-included-box").innerText()).contains(excl);
                    }

                    // 4c. 含 page + api + document 三类功能的步骤 2.9a
                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    clickAndSettle(tracker, page.locator(
                            "#prog-b3-stages-container tr[data-step='2.9a'] button[data-action='open-step']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/2.9a");
                    Locator step29aF1 = page.locator(
                            "#prog-b5-features-list .prog-feature-card[data-feature-id='F1'][data-feature-kind='page']");
                    Locator step29aF2 = page.locator(
                            "#prog-b5-features-list .prog-feature-card[data-feature-id='F2'][data-feature-kind='api']");
                    Locator step29aF3 = page.locator(
                            "#prog-b5-features-list .prog-feature-card[data-feature-id='F3'][data-feature-kind='document']");
                    assertThat(step29aF1.isVisible()).isTrue();
                    assertThat(step29aF1.innerText()).contains("页面").contains("概念定义（concepts）");
                    assertThat(step29aF1.locator("button[data-action='try-page'][data-target-tab='concepts']").count())
                            .isEqualTo(2);
                    assertThat(step29aF2.isVisible()).isTrue();
                    assertThat(step29aF2.innerText())
                            .contains("接口")
                            .contains("POST /api/type-library/drafts/verify")
                            .contains("PUT /api/type-library/drafts");
                    assertThat(step29aF2.locator("button").count()).isZero();
                    assertThat(step29aF3.isVisible()).isTrue();
                    assertThat(step29aF3.innerText())
                            .contains("文档")
                            .contains("docs/design/type-library-pages.md")
                            .contains("docs/design/type-library-api.md");
                    assertThat(step29aF3.locator("button").count()).isZero();

                    // ==================== 5. B4“运行这一步的全部用例”单组（3.2）与多组串行（1.1）同源同步 ====================
                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    clickAndSettle(tracker, page.locator(
                            "#prog-b3-stages-container tr[data-step='3.2'] button[data-action='open-step']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/3.2");
                    assertThat(page.locator("#prog-detail-case-summary").innerText().trim())
                            .isEqualTo("未运行 · 0/38");
                    assertThat(page.locator("#btn-prog-run-step-cases").isDisabled()).isFalse();
                    for (String cid : List.of("TC-LINK-002", "TC-LINK-009", "TC-LINK-018")) {
                        assertThat(page.locator("#prog-b5-features-list .prog-tryout-item[data-tryout-case='" + cid + "']")
                                .innerText()).contains("未运行");
                    }

                    capturedRunNodeIds.clear();
                    clickAndSettle(tracker, page.locator("#btn-prog-run-step-cases"));
                    assertThat(capturedRunNodeIds).containsExactly("group:TC-LINK");
                    assertThat(page.locator("#prog-run-banner").isVisible()).isTrue();
                    assertThat(page.locator("#prog-run-banner").innerText().trim())
                            .isEqualTo("已完成本步全部用例运行（共 1 个用例组，38 个用例：38 个通过，0 个失败）。");
                    assertThat(page.locator("#prog-detail-case-summary").innerText().trim())
                            .isEqualTo("通过 38/38");
                    assertThat(page.locator("#prog-detail-case-groups-box tr[data-case-group='TC-LINK']").innerText())
                            .contains("TC-LINK")
                            .contains("group:TC-LINK")
                            .contains("通过 38/38");
                    for (String cid : List.of("TC-LINK-002", "TC-LINK-009", "TC-LINK-018")) {
                        assertThat(page.locator("#prog-b5-features-list .prog-tryout-item[data-tryout-case='" + cid + "']")
                                .innerText()).contains("通过");
                    }

                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    int layer5Total = wbLayerByKey.get("link").path("totalCases").asInt();
                    String expectedLayer5Badge = layer5Total == 38
                            ? "通过 38/38"
                            : ("通过 38/" + layer5Total + " · 未运行 " + (layer5Total - 38));
                    assertThat(page.locator("#prog-layers-tbody tr[data-layer-number='5']").innerText())
                            .contains(expectedLayer5Badge);
                    assertThat(page.locator("#prog-b3-stages-container tr[data-step='3.2']").innerText())
                            .contains("通过 38/38");

                    // 含 2 个用例组（TC-NAME 167 + TC-LIT 156 = 323）的步骤 1.1 串行运行核对
                    clickAndSettle(tracker, page.locator(
                            "#prog-b3-stages-container tr[data-step='1.1'] button[data-action='open-step']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/1.1");
                    assertThat(page.locator("#prog-detail-case-summary").innerText().trim())
                            .isEqualTo("未运行 · 0/323");

                    capturedRunNodeIds.clear();
                    clickAndSettle(tracker, page.locator("#btn-prog-run-step-cases"));
                    assertThat(capturedRunNodeIds).containsExactly("group:TC-NAME", "group:TC-LIT");
                    assertThat(page.locator("#prog-run-banner").isVisible()).isTrue();
                    assertThat(page.locator("#prog-run-banner").innerText().trim())
                            .isEqualTo("已完成本步全部用例运行（共 2 个用例组，323 个用例：323 个通过，0 个失败）。");
                    assertThat(page.locator("#prog-detail-case-summary").innerText().trim())
                            .isEqualTo("通过 323/323");
                    assertThat(page.locator("#prog-detail-case-groups-box tr[data-case-group='TC-NAME']").innerText())
                            .contains("通过 167/167");
                    assertThat(page.locator("#prog-detail-case-groups-box tr[data-case-group='TC-LIT']").innerText())
                            .contains("通过 156/156");

                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    int layer1Total = wbLayerByKey.get("lex").path("totalCases").asInt();
                    String expectedLayer1Badge = layer1Total == 323
                            ? "通过 323/323"
                            : ("通过 323/" + layer1Total + " · 未运行 " + (layer1Total - 323));
                    assertThat(page.locator("#prog-layers-tbody tr[data-layer-number='1']").innerText())
                            .contains(expectedLayer1Badge);
                    assertThat(page.locator("#prog-b3-stages-container tr[data-step='1.1']").innerText())
                            .contains("通过 323/323");

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step-p3-overview-detail-g1-g2", t);
                }
            }
        } finally {
            progressProperties.setRepoRoot(origRepoRoot);
            workbenchProperties.setCasesDir(origCasesDir);
            workbenchService.clearRunResults();
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(23)
    void stepP3BuildProgressTryoutJumpsCoverMultiCapabilityCrossPageFilterResetAndLeaveGuardG3(
            @TempDir Path tempDir) throws Exception {
        String origRepoRoot = progressProperties.getRepoRoot();
        String origCasesDir = workbenchProperties.getCasesDir();
        workbenchService.clearRunResults();
        resetTypeTablesToBuiltinsOnly();
        try {
            Path realRepoRoot = progressService.resolveRepoRoot();
            CaseGroupFile tcXGroup = CaseFileReader.read(
                    realRepoRoot.resolve("server/src/test/resources/lang/TC-X.json"));
            CaseGroupFile.CaseItem tcX016 = tcXGroup.cases().stream()
                    .filter(c -> "TC-X-016".equals(c.id()))
                    .findFirst()
                    .orElseThrow();
            String expectedTcX016Json = CanonicalJsonPrinter.printJsonNode(tcX016.input()).stripTrailing();

            String baseUrl = "http://127.0.0.1:" + port;
            try (BrowserContext context = browser.newContext();
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                AtomicInteger workbenchExecPostCount = new AtomicInteger();

                page.onRequest(req -> {
                    String url = req.url();
                    String method = req.method();
                    if ("POST".equalsIgnoreCase(method)
                            && (url.endsWith("/api/workbench/try")
                            || url.endsWith("/api/workbench/run")
                            || url.contains("/api/workbench/cases/"))) {
                        workbenchExecPostCount.incrementAndGet();
                    }
                });

                try {
                    // 1. 前置在验证台 cap:check.design 产生残留试验结果，并将筛选设为 FAILED
                    page.navigate(baseUrl + "/index.html#workbench");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    clickAndSettle(tracker, page.locator("#wb-tree-container button[data-key='cap:check.design']"));
                    page.locator("#wb-trial-json-input").fill("""
                            {
                              "package": {
                                "format": "baton-types/2",
                                "language_version": "9.15",
                                "package": "设计",
                                "design": { "name": "前置残留试验" },
                                "types": [
                                  {
                                    "identifier": "def/smoke_p3/t",
                                    "name": "项",
                                    "sentence": "{v}。",
                                    "fields": [
                                      { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                                    ]
                                  }
                                ]
                              }
                            }
                            """);
                    clickAndSettle(tracker, page.locator("#btn-wb-trial-run"));
                    assertThat(page.locator("#wb-trial-result-box").isVisible()).isTrue();

                    page.locator("#wb-case-filter").selectOption("FAILED");
                    tracker.waitForSettled();
                    tracker.assertHealthy();
                    assertThat(page.locator("#wb-cases-tbody").innerText()).contains("当前筛选条件下没有匹配的用例");

                    // 2. 从步骤 1.8 点击后页用例 TC-X-016“去试”：跨分页（15/16）、复位筛选 ALL、带入输入、清空旧试验结果、高亮行且零自动运行
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='progress']"));
                    clickAndSettle(tracker, page.locator(
                            "#prog-layers-tbody tr[data-layer-number='3'] button[data-action='open-step-from-layer'][data-step='1.8']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/1.8");

                    workbenchExecPostCount.set(0);
                    clickAndSettle(tracker, page.locator(
                            "#prog-b5-features-list button[data-action='try-capability'][data-key='TC-X-016']"));

                    assertThat(page.locator("#tab-workbench").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#workbench");
                    assertThat(isElementActive(page, "#wb-tree-container button[data-key='cap:check.design']")).isTrue();
                    assertThat(page.locator("#wb-node-badge-id").innerText().trim()).isEqualTo("check.design");
                    assertThat(page.locator("#wb-case-filter").inputValue()).isEqualTo("ALL");
                    assertThat(page.locator("#wb-cases-page-info").innerText().trim())
                            .isEqualTo("显示第 351-375 条，共 385 条（第 15/16 页）");
                    assertThat(page.locator("#wb-trial-json-input").inputValue()).isEqualTo(expectedTcX016Json);
                    assertThat(page.locator("#wb-trial-source-note").innerText().trim())
                            .isEqualTo("已带入用例 TC-X-016 的输入");
                    assertThat(page.locator("#wb-trial-result-box").isVisible()).isFalse();
                    assertThat((String) page.locator("#wb-trial-result-box").evaluate("el => el.innerHTML"))
                            .isEmpty();

                    Locator tcX016Row = page.locator("#wb-cases-tbody tr[data-case-id='TC-X-016']");
                    assertThat(tcX016Row.isVisible()).isTrue();
                    assertThat(tcX016Row.getAttribute("data-highlighted")).isEqualTo("true");
                    assertThat((Boolean) tcX016Row.evaluate("el => el.classList.contains('wb-case-row-highlight')"))
                            .isTrue();
                    assertThat(tcX016Row.innerText()).contains("未运行");
                    assertThat(workbenchExecPostCount.get())
                            .as("能力类“去试”只定位并带入输入，严禁自动发起 /try 或 /run 请求")
                            .isZero();

                    // 3. 同一多能力功能（1.1 F1 含 lex.identifier 与 lex.type）按每条试验精确落位
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='progress']"));
                    clickAndSettle(tracker, page.locator(
                            "#prog-layers-tbody tr[data-layer-number='1'] button[data-action='open-step-from-layer'][data-step='1.1']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/1.1");

                    workbenchExecPostCount.set(0);
                    clickAndSettle(tracker, page.locator(
                            "#prog-b5-features-list button[data-action='try-capability'][data-key='TC-NAME-002']"));
                    assertThat(page.locator("#tab-workbench").isVisible()).isTrue();
                    assertThat(isElementActive(page, "#wb-tree-container button[data-key='cap:lex.identifier']")).isTrue();
                    assertThat(page.locator("#wb-node-badge-id").innerText().trim()).isEqualTo("lex.identifier");
                    assertThat(page.locator("#wb-cases-page-info").innerText().trim())
                            .isEqualTo("显示第 1-11 条，共 11 条（第 1/1 页）");
                    assertThat(page.locator("#wb-trial-text-wrap").isVisible()).isTrue();
                    assertThat(page.locator("#wb-trial-json-wrap").isVisible()).isFalse();
                    assertThat(page.locator("#wb-trial-text-input").inputValue()).isEqualTo("value_form_2");
                    assertThat(page.locator("#wb-trial-source-note").innerText().trim())
                            .isEqualTo("已带入用例 TC-NAME-002 的输入");
                    assertThat(page.locator("#wb-cases-tbody tr[data-case-id='TC-NAME-002']")
                            .getAttribute("data-highlighted")).isEqualTo("true");
                    assertThat(workbenchExecPostCount.get()).isZero();

                    clickAndSettle(tracker, page.locator(
                            "#wb-cap-origins button[data-action='jump-progress-step'][data-step='1.1']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/1.1");

                    workbenchExecPostCount.set(0);
                    clickAndSettle(tracker, page.locator(
                            "#prog-b5-features-list button[data-action='try-capability'][data-key='TC-NAME-156']"));
                    assertThat(page.locator("#tab-workbench").isVisible()).isTrue();
                    assertThat(isElementActive(page, "#wb-tree-container button[data-key='cap:lex.type']")).isTrue();
                    assertThat(page.locator("#wb-node-badge-id").innerText().trim()).isEqualTo("lex.type");
                    assertThat(page.locator("#wb-cases-page-info").innerText().trim())
                            .isEqualTo("显示第 26-42 条，共 42 条（第 2/2 页）");
                    assertThat(page.locator("#wb-trial-text-wrap").isVisible()).isTrue();
                    assertThat(page.locator("#wb-trial-text-input").inputValue())
                            .isEqualTo("def/goal/effect@2147483647");
                    assertThat(page.locator("#wb-trial-source-note").innerText().trim())
                            .isEqualTo("已带入用例 TC-NAME-156 的输入");
                    assertThat(page.locator("#wb-cases-tbody tr[data-case-id='TC-NAME-156']")
                            .getAttribute("data-highlighted")).isEqualTo("true");
                    assertThat(workbenchExecPostCount.get()).isZero();

                    // 4. 页面类“去试”：跨页签（3.4 F1 -> #tab-executions）与自反页签（page.tab === "progress" -> 回总览并请求 GET /api/progress）
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='progress']"));
                    if (!page.locator("#btn-prog-expand-all-stages").isDisabled()) {
                        clickAndSettle(tracker, page.locator("#btn-prog-expand-all-stages"));
                    }
                    clickAndSettle(tracker, page.locator(
                            "#prog-b3-stages-container tr[data-step='3.4'] button[data-action='open-step']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/3.4");
                    clickAndSettle(tracker, page.locator(
                            "#prog-b5-features-list .prog-feature-card[data-feature-id='F1'] button[data-action='try-page'][data-target-tab='executions']")
                            .first());
                    assertThat(page.locator("#tab-executions").isVisible()).isTrue();
                    assertThat(page.locator("#tab-progress").isVisible()).isFalse();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#executions");

                    boolean realRepoHasP3Note = Files.isRegularFile(
                            realRepoRoot.resolve("docs/delivery/P.3.json"), LinkOption.NOFOLLOW_LINKS);
                    if (!realRepoHasP3Note) {
                        Set<String> registeredCapNames =
                                DeliveryChecker.capabilityNamesOf(DefaultCapabilities.registry());
                        Path p3SelfSnap = tempDir.resolve("p3-self-jump-snap");
                        copyProgressRepositorySnapshotForSmoke(realRepoRoot, p3SelfSnap, registeredCapNames);
                        writeMinimalProgressPageDeliveryNoteForSmoke(
                                p3SelfSnap.resolve("docs/delivery/P.3.json"));
                        progressProperties.setRepoRoot(p3SelfSnap.toString());
                    }
                    try (Page p3Page = context.newPage()) {
                        SmokeTracker p3Tracker = new SmokeTracker(p3Page, baseUrl);
                        AtomicInteger p3OverviewGetCount = new AtomicInteger();
                        p3Page.onRequest(req -> {
                            if ("GET".equalsIgnoreCase(req.method()) && req.url().endsWith("/api/progress")) {
                                p3OverviewGetCount.incrementAndGet();
                            }
                        });
                        try {
                            p3Page.navigate(baseUrl + "/index.html#progress/P.3");
                            p3Tracker.waitForSettled();
                            p3Tracker.assertHealthy();
                            assertThat(p3Page.locator("#prog-detail-view").isVisible()).isTrue();
                            assertThat(p3Page.locator("#prog-overview-view").isVisible()).isFalse();
                            assertThat(p3Page.evaluate("() => window.location.hash")).isEqualTo("#progress/P.3");

                            p3OverviewGetCount.set(0);
                            clickAndSettle(p3Tracker, p3Page.locator(
                                    "#prog-b5-features-list button[data-action='try-page'][data-target-tab='progress']")
                                    .first());
                            assertThat(p3Page.locator("#prog-overview-view").isVisible()).isTrue();
                            assertThat(p3Page.locator("#prog-detail-view").isVisible()).isFalse();
                            assertThat(p3Page.evaluate("() => window.location.hash")).isEqualTo("#progress");
                            assertThat(p3OverviewGetCount.get())
                                    .as("page.tab === 'progress' 的“去试”应切回总览视图并发起 GET /api/progress")
                                    .isGreaterThanOrEqualTo(1);
                            p3Tracker.assertHealthy();
                        } catch (Throwable t) {
                            throw failWithScreenshot(p3Page, p3Tracker, "step-p3-self-jump", t);
                        }
                    } finally {
                        progressProperties.setRepoRoot(origRepoRoot);
                    }

                    // 5. “概念定义 → 设计与草稿”存在未保存草稿改动时，点击顶栏“构建进度”触发 #tl-unsaved-confirm-modal
                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='concepts']"));
                    clickAndSettle(tracker,
                            page.locator("#tab-concepts .subtab-nav button[data-tl-subtab='designs']"));
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-design"));
                    page.locator("#tl-new-design-name").fill("构建进度离开保护验证");
                    clickAndSettle(tracker, page.locator("#btn-tl-submit-create-design"));
                    clickAndSettle(tracker, page.locator("#btn-tl-open-create-draft"));
                    clickAndSettle(tracker, page.locator("#btn-tl-start-blank-draft"));
                    page.locator("#tl-form-name").fill("未保存临时概念名称");

                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='progress']"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isTrue();
                    assertThat(page.locator("#tab-concepts").isVisible()).isTrue();
                    assertThat(page.locator("#tab-progress").isVisible()).isFalse();

                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-stay"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isFalse();
                    assertThat(page.locator("#tab-concepts").isVisible()).isTrue();
                    assertThat(page.locator("#tl-form-name").inputValue()).isEqualTo("未保存临时概念名称");

                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='progress']"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isTrue();
                    clickAndSettle(tracker, page.locator("#btn-tl-unsaved-discard"));
                    assertThat(page.locator("#tl-unsaved-confirm-modal").isVisible()).isFalse();
                    assertThat(page.locator("#tab-progress").isVisible()).isTrue();
                    assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress");

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step-p3-tryout-jumps-g3", t);
                }
            }
        } finally {
            progressProperties.setRepoRoot(origRepoRoot);
            workbenchProperties.setCasesDir(origCasesDir);
            workbenchService.clearRunResults();
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(24)
    void stepP3WorkbenchReverseOriginsCoverSingleMultiOriginsAndJumpBackG4() throws Exception {
        String origRepoRoot = progressProperties.getRepoRoot();
        String origCasesDir = workbenchProperties.getCasesDir();
        workbenchService.clearRunResults();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            try (BrowserContext context = browser.newContext();
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    page.navigate(baseUrl + "/index.html");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    clickAndSettle(tracker, page.locator("header .tab-nav button[data-tab='workbench']"));
                    assertThat(page.locator("#tab-workbench").isVisible()).isTrue();

                    // 1. 根节点与层节点下 #wb-cap-origins 必须隐藏
                    clickAndSettle(tracker, page.locator("#wb-tree-container button[data-key='root']"));
                    assertThat(page.locator("#wb-cap-origins").isVisible()).isFalse();
                    assertThat((Boolean) page.locator("#wb-cap-origins")
                            .evaluate("el => el.classList.contains('hidden')")).isTrue();

                    clickAndSettle(tracker, page.locator("#wb-tree-container button[data-key='layer:link']"));
                    assertThat(page.locator("#wb-cap-origins").isVisible()).isFalse();
                    assertThat((Boolean) page.locator("#wb-cap-origins")
                            .evaluate("el => el.classList.contains('hidden')")).isTrue();

                    // 2. 单来源能力 cap:link.check -> 来自 3.2 · F1 链接检查
                    clickAndSettle(tracker, page.locator("#wb-tree-container button[data-key='cap:link.check']"));
                    assertThat(page.locator("#wb-cap-origins").isVisible()).isTrue();
                    Locator linkOriginBtns = page.locator(
                            "#wb-cap-origins button[data-action='jump-progress-step']");
                    assertThat(linkOriginBtns.count()).isEqualTo(1);
                    assertThat(linkOriginBtns.first().innerText().trim())
                            .isEqualTo("来自 3.2 · F1 链接检查");

                    // 3. 多来源能力 cap:check.design（1.5, 1.6, 1.7, 1.8）与 cap:library.finalize（2.4, 2.5）按计划顺序排列
                    clickAndSettle(tracker, page.locator("#wb-tree-container button[data-key='cap:check.design']"));
                    assertThat(page.locator("#wb-cap-origins").isVisible()).isTrue();
                    Locator checkOriginBtns = page.locator(
                            "#wb-cap-origins button[data-action='jump-progress-step']");
                    assertThat(checkOriginBtns.count()).isEqualTo(4);
                    List<String> checkKeys = new ArrayList<>();
                    for (int i = 0; i < 4; i++) {
                        checkKeys.add(checkOriginBtns.nth(i).getAttribute("data-key"));
                    }
                    assertThat(checkKeys).containsExactly("1.5:F1", "1.6:F1", "1.7:F1", "1.8:F1");

                    clickAndSettle(tracker, page.locator("#wb-tree-container button[data-key='cap:library.finalize']"));
                    assertThat(page.locator("#wb-cap-origins").isVisible()).isTrue();
                    Locator finalizeOriginBtns = page.locator(
                            "#wb-cap-origins button[data-action='jump-progress-step']");
                    assertThat(finalizeOriginBtns.count()).isEqualTo(2);
                    List<String> finalizeKeys = new ArrayList<>();
                    for (int i = 0; i < 2; i++) {
                        finalizeKeys.add(finalizeOriginBtns.nth(i).getAttribute("data-key"));
                    }
                    assertThat(finalizeKeys).containsExactly("2.4:F1", "2.5:F1");

                    // 4. 点击 cap:check.design 中的 1.7 · F1 跳回 #tab-progress 展示 1.7 的 B4 详情
                    clickAndSettle(tracker, page.locator("#wb-tree-container button[data-key='cap:check.design']"));
                    clickAndSettle(tracker, page.locator(
                            "#wb-cap-origins button[data-action='jump-progress-step'][data-key='1.7:F1']"));
                    assertThat(page.locator("#tab-progress").isVisible()).isTrue();
                    assertThat(page.locator("#tab-workbench").isVisible()).isFalse();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/1.7");
                    assertThat(page.locator("#prog-detail-view").isVisible()).isTrue();
                    assertThat(page.locator("#prog-overview-view").isVisible()).isFalse();
                    assertThat(page.locator("#prog-detail-title").innerText()).startsWith("1.7 · ");
                    assertThat(page.locator("#prog-b5-features-list .prog-feature-card[data-feature-id='F1']")
                            .isVisible()).isTrue();

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step-p3-workbench-origins-g4", t);
                }
            }
        } finally {
            progressProperties.setRepoRoot(origRepoRoot);
            workbenchProperties.setCasesDir(origCasesDir);
            workbenchService.clearRunResults();
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(25)
    void stepP3BuildProgressErrorStates404AllCompletedAndFailureSyncNegativeProofs(
            @TempDir Path tempDir) throws Exception {
        String origRepoRoot = progressProperties.getRepoRoot();
        String origCasesDir = workbenchProperties.getCasesDir();
        workbenchService.clearRunResults();
        try {
            Path realRepoRoot = progressService.resolveRepoRoot();
            CapabilityRegistry registry = DefaultCapabilities.registry();
            Set<String> registeredCapNames = DeliveryChecker.capabilityNamesOf(registry);
            ImplementationPlan plan = readCurrentImplementationPlan();

            String baseUrl = "http://127.0.0.1:" + port;
            HttpClient http = HttpClient.newHttpClient();
            JsonNode wbTree = httpGetJson200(http, baseUrl, "/api/workbench/tree");
            int layer5Total = 0;
            for (JsonNode l : wbTree.path("root").path("layers")) {
                if ("link".equals(l.path("layerKey").asText())) {
                    layer5Total = l.path("totalCases").asInt();
                }
            }
            assertThat(layer5Total).isGreaterThanOrEqualTo(38);

            // 构造含 R6 + R7 + R8 三处违规的损坏快照
            Path brokenSnap = tempDir.resolve("broken-r6-r7-r8");
            copyProgressRepositorySnapshotForSmoke(realRepoRoot, brokenSnap, registeredCapNames);
            Files.delete(brokenSnap.resolve("docs/delivery/3.2.json"));
            replaceDocumentFeatureFilesForSmoke(
                    brokenSnap.resolve("docs/delivery/0.2.json"),
                    "F1",
                    List.of("docs/design/non-existent-r7-target.md")
            );
            removeFileFromDocumentFeatureForSmoke(
                    brokenSnap.resolve("docs/delivery/3.0.json"),
                    "F1",
                    "server/src/test/resources/lang/TC-LINK.json"
            );

            try (BrowserContext context = browser.newContext()) {
                // ==================== 反例 1：500 PROGRESS_SOURCE_INVALID 整页错误态、零部分数据与恢复 ====================
                try (Page page = context.newPage()) {
                    SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                    try {
                        page.navigate(baseUrl + "/index.html#progress");
                        tracker.waitForSettled();
                        tracker.assertHealthy();
                        assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();
                        assertThat(page.locator("#prog-stages-tbody tr").count()).isEqualTo(11);
                        assertThat((String) page.locator("#prog-next-step-card").evaluate("el => el.innerHTML"))
                                .isNotEmpty();

                        progressProperties.setRepoRoot(brokenSnap.toString());
                        tracker.setSuppressNon2xxRecording(true);
                        try {
                            page.locator("#btn-refresh").click();
                            tracker.waitForSettled();
                        } finally {
                            tracker.setSuppressNon2xxRecording(false);
                        }
                        tracker.assertHealthy();

                        assertProgressSourceErrorThreeIssuesAndEmptyDynamicDom(page);

                        // 以新 Page 直接打开 #progress/3.2、#progress/99.9、#progress/milestone-6、#progress/milestone-99（500 优先于 404）
                        for (String hash : List.of(
                                "#progress/3.2", "#progress/99.9", "#progress/milestone-6", "#progress/milestone-99"
                        )) {
                            try (Page directPage = context.newPage()) {
                                SmokeTracker directTracker = new SmokeTracker(directPage, baseUrl);
                                directTracker.setSuppressNon2xxRecording(true);
                                try {
                                    directPage.navigate(baseUrl + "/index.html" + hash);
                                    directTracker.waitForSettled();
                                } finally {
                                    directTracker.setSuppressNon2xxRecording(false);
                                }
                                directTracker.assertHealthy();
                                assertProgressSourceErrorThreeIssuesAndEmptyDynamicDom(directPage);
                            }
                        }

                        // 恢复正常 repoRoot 后点击“重新核对”恢复正常视图
                        progressProperties.setRepoRoot(origRepoRoot);
                        clickAndSettle(tracker, page.locator("#btn-prog-error-retry"));
                        assertThat(page.locator("#prog-source-error-panel").isVisible()).isFalse();
                        assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();
                        assertThat(page.locator("#prog-stages-tbody tr").count()).isEqualTo(11);
                        tracker.assertHealthy();
                    } catch (Throwable t) {
                        throw failWithScreenshot(page, tracker, "step-p3-neg1-500-error", t);
                    }
                }

                // ==================== 反例 2：500 损坏快照下验证台故障隔离与 B6 局部错误提示 ====================
                progressProperties.setRepoRoot(brokenSnap.toString());
                try (Page wbPage = context.newPage()) {
                    SmokeTracker wbTracker = new SmokeTracker(wbPage, baseUrl);
                    try {
                        wbTracker.setSuppressNon2xxRecording(true);
                        try {
                            wbPage.navigate(baseUrl + "/index.html#workbench");
                            wbTracker.waitForSettled();
                        } finally {
                            wbTracker.setSuppressNon2xxRecording(false);
                        }
                        wbTracker.assertHealthy();

                        assertThat(wbPage.locator("#wb-repo-error").isVisible()).isFalse();
                        assertThat(wbPage.locator("#global-alert").isVisible()).isFalse();
                        assertThat(wbPage.locator("#wb-cases-tbody tr[data-case-id]").count()).isGreaterThan(0);

                        clickAndSettle(wbTracker, wbPage.locator("#wb-tree-container button[data-key='root']"));
                        assertThat(wbPage.locator("#wb-cap-origins").isVisible()).isFalse();

                        clickAndSettle(wbTracker, wbPage.locator("#wb-tree-container button[data-key='layer:lex']"));
                        assertThat(wbPage.locator("#wb-cap-origins").isVisible()).isFalse();

                        clickAndSettle(wbTracker,
                                wbPage.locator("#wb-tree-container button[data-key='cap:lex.identifier']"));
                        assertThat(wbPage.locator("#wb-cap-origins").isVisible()).isTrue();
                        assertThat(wbPage.locator("#wb-cap-origins-error").isVisible()).isTrue();
                        assertThat(wbPage.locator("#wb-cap-origins-error").innerText().trim())
                                .isEqualTo("构建进度数据有误");

                        wbPage.locator("#wb-trial-text-input").fill("valid_ident");
                        clickAndSettle(wbTracker, wbPage.locator("#btn-wb-trial-run"));
                        assertThat(wbPage.locator("#wb-trial-result-box").isVisible()).isTrue();
                        assertThat(wbPage.locator("#wb-trial-result-box").innerText()).contains("能力返回 ok");
                        wbTracker.assertHealthy();
                    } catch (Throwable t) {
                        throw failWithScreenshot(wbPage, wbTracker, "step-p3-neg2-wb-isolation", t);
                    }
                }

                // ==================== 反例 3：正常 repoRoot 下 404 STEP_NOT_FOUND 与返回总览 ====================
                progressProperties.setRepoRoot(origRepoRoot);
                try (Page nfPage = context.newPage()) {
                    SmokeTracker nfTracker = new SmokeTracker(nfPage, baseUrl);
                    try {
                        nfTracker.setSuppressNon2xxRecording(true);
                        try {
                            nfPage.navigate(baseUrl + "/index.html#progress/99.9");
                            nfTracker.waitForSettled();
                        } finally {
                            nfTracker.setSuppressNon2xxRecording(false);
                        }
                        nfTracker.assertHealthy();

                        assertThat(nfPage.locator("#global-alert").isVisible()).isFalse();
                        assertThat(nfPage.locator("#prog-step-not-found-panel").isVisible()).isTrue();
                        assertThat(nfPage.locator("#prog-step-not-found-msg").innerText().trim())
                                .isEqualTo("计划步骤不存在：99.9");
                        assertThat(nfPage.locator("#prog-source-error-panel").isVisible()).isFalse();
                        assertThat(nfPage.locator("#prog-overview-view").isVisible()).isFalse();
                        assertThat(nfPage.locator("#prog-detail-view").isVisible()).isFalse();

                        clickAndSettle(nfTracker, nfPage.locator("#btn-prog-not-found-back"));
                        assertThat(nfPage.locator("#prog-step-not-found-panel").isVisible()).isFalse();
                        assertThat(nfPage.locator("#prog-overview-view").isVisible()).isTrue();
                        assertThat(nfPage.evaluate("() => window.location.hash")).isEqualTo("#progress");
                        assertThat(nfPage.locator("#prog-stages-tbody tr").count()).isEqualTo(11);
                        nfTracker.assertHealthy();
                    } catch (Throwable t) {
                        throw failWithScreenshot(nfPage, nfTracker, "step-p3-neg3-404-step", t);
                    }
                }

                // ==================== 反例与边界 4：全部步骤已完成空态 + 用例运行失败原因同步展示 ====================
                Path allDoneSnap = tempDir.resolve("all-completed-snap");
                copyProgressRepositorySnapshotForSmoke(realRepoRoot, allDoneSnap, registeredCapNames);
                DeliveryChecker.DetailedCheckReport snapReport =
                        DeliveryChecker.checkDetailed(allDoneSnap, registeredCapNames);
                assertThat(snapReport.isValid()).isTrue();
                String sampleFilledDocStep = null;
                for (ImplementationPlan.PlanStep step : plan.stepsInOrder()) {
                    if (!snapReport.validNotesByStep().containsKey(step.step())) {
                        writeMinimalDocumentDeliveryNoteForSmoke(
                                allDoneSnap.resolve("docs/delivery/" + step.step() + ".json"),
                                step.step(),
                                "AGENTS.md"
                        );
                        sampleFilledDocStep = step.step();
                    }
                }
                progressProperties.setRepoRoot(allDoneSnap.toString());

                try (Page allDonePage = context.newPage()) {
                    SmokeTracker allDoneTracker = new SmokeTracker(allDonePage, baseUrl);
                    try {
                        allDonePage.navigate(baseUrl + "/index.html#progress");
                        allDoneTracker.waitForSettled();
                        allDoneTracker.assertHealthy();

                        int totalSteps = plan.stepsInOrder().size();
                        assertThat(allDonePage.locator("#prog-overall-steps").innerText().trim())
                                .isEqualTo("已完成 " + totalSteps + " / " + totalSteps + " 步");
                        assertThat(allDonePage.locator("#prog-next-step-card").innerText())
                                .contains("全部计划步骤均已完成")
                                .contains("共 " + totalSteps + " / " + totalSteps + " 步已完成");
                        assertThat(allDonePage.locator("#btn-prog-next-step").count()).isZero();
                        List<String> stageRowTexts = allDonePage.locator("#prog-stages-tbody tr").allInnerTexts();
                        assertThat(stageRowTexts).hasSize(11);
                        for (String rowTxt : stageRowTexts) {
                            assertThat(rowTxt).contains("已完成");
                        }

                        if (sampleFilledDocStep != null) {
                            try (Page docStepPage = context.newPage()) {
                                SmokeTracker docStepTracker = new SmokeTracker(docStepPage, baseUrl);
                                docStepPage.navigate(baseUrl + "/index.html#progress/" + sampleFilledDocStep);
                                docStepTracker.waitForSettled();
                                docStepTracker.assertHealthy();
                                assertThat(docStepPage.locator("#prog-detail-not-included-box").innerText().trim())
                                        .isEqualTo("无单独列出的排除事项。");
                            }
                        }
                    } catch (Throwable t) {
                        throw failWithScreenshot(allDonePage, allDoneTracker, "step-p3-neg4a-all-completed", t);
                    }
                }

                // 单点篡改 TC-LINK-002 期望后在 3.2 点击“运行这一步的全部用例”验证失败计数与失败原因同步
                workbenchService.clearRunResults();
                Path failSnap = tempDir.resolve("mutated-failure-snap");
                copyProgressRepositorySnapshotForSmoke(realRepoRoot, failSnap, registeredCapNames);
                Path tcLinkPath = failSnap.resolve("server/src/test/resources/lang/TC-LINK.json");
                ObjectNode tcLinkRoot = (ObjectNode) JSON.readTree(
                        Files.readString(tcLinkPath, StandardCharsets.UTF_8));
                boolean mutated = false;
                for (JsonNode caseNode : tcLinkRoot.withArray("cases")) {
                    if ("TC-LINK-002".equals(caseNode.path("id").asText())) {
                        ObjectNode expectOk = (ObjectNode) caseNode.path("expect").path("ok");
                        assertThat(expectOk.path("linked").asBoolean()).isTrue();
                        expectOk.put("linked", false);
                        mutated = true;
                        break;
                    }
                }
                assertThat(mutated).isTrue();
                Files.writeString(
                        tcLinkPath,
                        JSON.writerWithDefaultPrettyPrinter().writeValueAsString(tcLinkRoot) + "\n",
                        StandardCharsets.UTF_8
                );

                progressProperties.setRepoRoot(failSnap.toString());
                workbenchProperties.setCasesDir(failSnap.resolve("server/src/test/resources/lang").toString());

                try (Page failPage = context.newPage()) {
                    SmokeTracker failTracker = new SmokeTracker(failPage, baseUrl);
                    try {
                        failPage.navigate(baseUrl + "/index.html#progress/3.2");
                        failTracker.waitForSettled();
                        failTracker.assertHealthy();

                        clickAndSettle(failTracker, failPage.locator("#btn-prog-run-step-cases"));
                        assertThat(failPage.locator("#prog-run-banner").isVisible()).isTrue();
                        assertThat(failPage.locator("#prog-run-banner").innerText().trim())
                                .isEqualTo("已完成本步全部用例运行（共 1 个用例组，38 个用例：37 个通过，1 个失败）。");
                        assertThat(failPage.locator("#prog-detail-case-summary").innerText().trim())
                                .isEqualTo("通过 37/38 · 失败 1");
                        assertThat(failPage.locator("#prog-detail-case-groups-box tr[data-case-group='TC-LINK']")
                                .innerText()).contains("通过 37/38 · 失败 1");

                        Locator failedTryout = failPage.locator(
                                "#prog-b5-features-list .prog-tryout-item[data-tryout-case='TC-LINK-002']");
                        assertThat(failedTryout.innerText()).contains("失败");
                        assertThat(failedTryout.locator(".prog-tryout-fail-reason").innerText().trim())
                                .isEqualTo("失败原因：结果与期望不一致");
                        for (String passCid : List.of("TC-LINK-009", "TC-LINK-018")) {
                            Locator passTryout = failPage.locator(
                                    "#prog-b5-features-list .prog-tryout-item[data-tryout-case='" + passCid + "']");
                            assertThat(passTryout.innerText()).contains("通过");
                            assertThat(passTryout.locator(".prog-tryout-fail-reason").count()).isZero();
                        }

                        clickAndSettle(failTracker, failPage.locator("#btn-prog-back"));
                        assertThat(failPage.locator("#prog-overview-view").isVisible()).isTrue();
                        String expectedLayer5FailBadge = layer5Total == 38
                                ? "通过 37/38 · 失败 1"
                                : ("通过 37/" + layer5Total + " · 失败 1 · 未运行 " + (layer5Total - 38));
                        assertThat(failPage.locator("#prog-layers-tbody tr[data-layer-number='5']").innerText())
                                .contains(expectedLayer5FailBadge);

                        Locator stage3Details = failPage.locator(
                                "#prog-b3-stages-container details.prog-stage-details[data-stage-key='3']");
                        if (!Boolean.TRUE.equals(stage3Details.evaluate("el => el.open"))) {
                            clickAndSettle(failTracker, failPage.locator(
                                    "#prog-stages-tbody button[data-action='toggle-stage'][data-key='stage:3']"));
                        }
                        assertThat(failPage.locator("#prog-b3-stages-container tr[data-step='3.2']").innerText())
                                .contains("通过 37/38 · 失败 1");
                        failTracker.assertHealthy();
                    } catch (Throwable t) {
                        throw failWithScreenshot(failPage, failTracker, "step-p3-neg4b-failure-sync", t);
                    }
                }
            }
        } finally {
            progressProperties.setRepoRoot(origRepoRoot);
            workbenchProperties.setCasesDir(origCasesDir);
            workbenchService.clearRunResults();
            resetTypeTablesToBuiltinsOnly();
        }
    }

    @Test
    @Order(26)
    @SuppressWarnings("unchecked")
    void step59ExecutionRuntimeViewerCoversStartResumeTreeUnicodeHighlightProblemsAndAiLogs() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newHttpClient();

        Long origDefaultInstanceId = null;
        Long tempProviderId = null;
        Long tempInstanceId = null;

        JsonNode initialInstances = httpGetJson200(http, baseUrl, "/api/ai/instances");
        if (initialInstances.isArray()) {
            for (JsonNode inst : initialInstances) {
                if (inst.path("isDefault").asBoolean(false) && inst.hasNonNull("id")) {
                    origDefaultInstanceId = inst.get("id").asLong();
                    break;
                }
            }
        }

        try (ExecutionPlanConcurrencyTest.LocalOpenAiStub stub =
                     new ExecutionPlanConcurrencyTest.LocalOpenAiStub(ConsoleSmokeTest::handleSmoke59TeamPrompt)) {
            ObjectNode createProvReq = NF.objectNode();
            createProvReq.put("configKey", "smoke-59-openai-prov");
            createProvReq.put("name", "冒烟 5.9 本地确定性 OpenAI 桩通道");
            createProvReq.put("providerType", "openai");
            createProvReq.put("baseUrl", stub.baseUrl());
            createProvReq.put("apiKey", "smoke-59-local-api-key-123456");
            createProvReq.put("clearApiKey", false);
            createProvReq.put("timeoutSeconds", 30);
            createProvReq.put("maxTokens", 2048);
            createProvReq.put("enabled", true);
            createProvReq.put("description", "仅连接 127.0.0.1:0 回环桩，零外网调用");
            JsonNode createdProv = httpPostJsonStatus(
                    http, baseUrl, "/api/ai/providers", JSON.writeValueAsString(createProvReq), 201);
            tempProviderId = createdProv.get("id").asLong();

            ObjectNode createInstReq = NF.objectNode();
            createInstReq.put("instanceKey", "smoke-59-openai-default");
            createInstReq.put("name", "冒烟 5.9 默认可用模型");
            createInstReq.put("providerConfigId", tempProviderId);
            createInstReq.put("modelId", "gpt-4o-mini-stub");
            createInstReq.put("isDefault", true);
            createInstReq.put("enabled", true);
            createInstReq.put("description", "步骤 5.9 页面冒烟测试临时默认可用实例");
            JsonNode createdInst = httpPostJsonStatus(
                    http, baseUrl, "/api/ai/instances", JSON.writeValueAsString(createInstReq), 201);
            tempInstanceId = createdInst.get("id").asLong();
            assertThat(createdInst.path("isDefault").asBoolean()).isTrue();
            assertThat(createdInst.path("available").asBoolean()).isTrue();

            Path repoRoot = findRepoRoot();
            importAndFinalizeDesignFileViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/samples.json"));
            importAndFinalizeDesignFileViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/goal.json"));

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                AtomicReference<JsonNode> lastStartReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastResumeReq = new AtomicReference<>();

                page.onRequest(req -> {
                    if (!"POST".equalsIgnoreCase(req.method())) {
                        return;
                    }
                    String url = req.url();
                    String postData = req.postData();
                    if (postData == null || postData.isBlank()) {
                        return;
                    }
                    try {
                        if (url.endsWith("/api/executions/start")) {
                            lastStartReq.set(JSON.readTree(postData));
                        } else if (url.endsWith("/api/executions/resume")) {
                            lastResumeReq.set(JSON.readTree(postData));
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("解析 /start 或 /resume 请求体失败", ex);
                    }
                });

                try {
                    page.navigate(baseUrl + "/index.html#executions");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // ==================== 1. 阶段 3 复盘两项体验改进 + B8 阶段 7 动态类型前置禁用核对 ====================
                    page.locator("#exec-entry-select").selectOption("def/goal/goal@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    assertThat(page.locator("#exec-preview-result-box").isVisible()).isTrue();
                    page.locator("#exec-stage-input").fill("goal_stage");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));

                    assertThat(page.locator("#exec-detail-panel").isVisible()).isTrue();
                    assertThat(page.locator("#exec-action-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-start-form").isVisible()).isTrue();
                    assertThat(page.locator("#exec-start-unsupported-banner").isVisible())
                            .as("含阶段 7 动态类型槽位的 def/goal/goal@1 详情应前置展示不支持提示")
                            .isTrue();
                    assertThat(page.locator("#exec-start-unsupported-banner").innerText())
                            .contains("阶段 7")
                            .contains("DYNAMIC_TYPE_NOT_SUPPORTED");
                    assertThat(page.locator("#btn-exec-start").isDisabled())
                            .as("含动态类型槽位的计划必须禁用 #btn-exec-start")
                            .isTrue();
                    // 既有 3.4 的计划视图与原始 JSON 折叠区仍保持直显
                    assertThat(page.locator("#exec-detail-plan-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-detail-raw-json-details").isVisible()).isTrue();

                    // 点击返回执行列表：验证 #exec-preview-result-box 已自动清空收起、#exec-list-panel 直接位于首屏且表头/徽章 nowrap
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    assertThat(page.locator("#exec-main-view").isVisible()).isTrue();
                    assertThat(page.locator("#exec-preview-result-box").isVisible())
                            .as("阶段 3 复盘改进 1：prepare 成功后返回主视图时 #exec-preview-result-box 必须已自动收起隐藏")
                            .isFalse();
                    assertThat(page.locator("#btn-exec-clear-preview").isVisible()).isFalse();

                    Map<String, Object> listPanelGeo = measureElementViewportGeometry(page, "#exec-list-panel");
                    assertThat(listPanelGeo.get("hidden")).isEqualTo(false);
                    assertThat(((Number) listPanelGeo.get("top")).doubleValue())
                            .as("#exec-list-panel 应直接出现在首屏上半区: " + listPanelGeo)
                            .isBetween(0.0, 420.0);

                    List<String> thWhiteSpaces = (List<String>) page.evaluate("""
                            () => Array.from(document.querySelectorAll('#exec-list-table thead th'))
                              .map(th => window.getComputedStyle(th).whiteSpace)
                            """);
                    assertThat(thWhiteSpaces).isNotEmpty().allMatch("nowrap"::equals);

                    List<String> badgeWhiteSpaces = (List<String>) page.evaluate("""
                            () => Array.from(document.querySelectorAll('#exec-list-tbody .badge'))
                              .map(b => window.getComputedStyle(b).whiteSpace)
                            """);
                    assertThat(badgeWhiteSpaces).isNotEmpty().allMatch("nowrap"::equals);

                    // ==================== 2. B8 多份含 🚀 素材录入、expected_current 拦截与当轮完结 .tl-toast-ok ====================
                    stub.setHandler(ConsoleSmokeTest::handleSmoke59TeamPrompt);
                    page.locator("#exec-entry-select").selectOption("def/sample/list/team@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("team_stage");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));

                    String teamExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");
                    assertThat(teamExecId).isEqualTo("r02");
                    assertThat(page.locator("#exec-start-unsupported-banner").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-start").isDisabled())
                            .as("尚未录入原始素材正文时 #btn-exec-start 应禁用")
                            .isTrue();

                    // 未启动前 B9–B13 紧凑空态核对
                    assertThat(page.locator("#exec-materials-box").innerText()).contains("尚未登记任何素材文档。");
                    assertThat(page.locator("#exec-instances-box").innerText()).contains("当前尚无活跃复合实例");
                    assertThat(page.locator("#exec-voided-instances-wrap").innerText()).contains("无已作废历史实例。");
                    assertThat(page.locator("#exec-unassigned-wrap").innerText()).contains("无未归属素材片段记录。");
                    assertThat(page.locator("#exec-problems-box").innerText()).contains("当前执行无问题记录。");
                    assertThat(page.locator("#exec-ai-logs-box").innerText()).contains("尚无 AI 调用记录。");

                    // 默认选中系统默认且可用的模型选项
                    assertThat(page.locator("#exec-start-model-select").inputValue()).isEmpty();
                    assertThat(page.locator("#exec-start-model-select option:checked").innerText())
                            .contains("系统默认可用模型")
                            .contains("smoke-59-openai-default");

                    // 添加第 2 份素材文档并录入含四字节表情 🚀 的原文
                    clickAndSettle(tracker, page.locator("#btn-exec-add-raw-doc"));
                    assertThat(page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea").count()).isEqualTo(2);
                    assertThat(page.locator("#exec-raw-docs-list button[data-action='remove-raw-doc']").count())
                            .isEqualTo(2);

                    String teamDoc1 = "【档头🚀待查】🚀星火攻坚团队成立：组员一（担任负责人林晓峰🚀，30岁，正式会员）；"
                            + "组员二（陈予安，非会员），副组长陈予安协助。";
                    String teamDoc2 = "补充🚀职能标签说明：本团队标签归属研发。";

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']").fill(teamDoc1);
                    page.locator("#exec-raw-docs-list select.exec-raw-doc-source[data-doc-idx='1']")
                            .selectOption("用户补充");
                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='1']").fill(teamDoc2);

                    int expectedDoc1CodePoints = teamDoc1.codePointCount(0, teamDoc1.length());
                    assertThat(teamDoc1.length()).isGreaterThan(expectedDoc1CodePoints); // 含 3 个 🚀，UTF-16 长度比码点数多 3
                    assertThat(page.locator("#exec-raw-docs-list [data-doc-cp-count='0']").innerText())
                            .isEqualTo("Unicode 码点：" + expectedDoc1CodePoints + " 字符");
                    assertThat(page.locator("#btn-exec-start").isDisabled()).isFalse();

                    lastStartReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    JsonNode capturedStart = lastStartReq.get();
                    assertThat(capturedStart).as("POST /api/executions/start 请求体必须被拦截到").isNotNull();
                    assertThat(capturedStart.path("execution_id").asText()).isEqualTo(teamExecId);
                    assertThat(capturedStart.path("expected_current").path("stage").asText()).isEqualTo("team_stage");
                    assertThat(capturedStart.path("expected_current").path("entry_type").asText())
                            .isEqualTo("def/sample/list/team@1");
                    assertThat(capturedStart.path("expected_current").path("status").asText()).isEqualTo("已就绪");
                    assertThat(capturedStart.path("raw_docs")).hasSize(2);
                    assertThat(capturedStart.path("raw_docs").get(0).path("source").asText()).isEqualTo("原始数据");
                    assertThat(capturedStart.path("raw_docs").get(0).path("content").asText()).isEqualTo(teamDoc1);
                    assertThat(capturedStart.path("raw_docs").get(1).path("source").asText()).isEqualTo("用户补充");
                    assertThat(capturedStart.path("raw_docs").get(1).path("content").asText()).isEqualTo(teamDoc2);

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "启动执行当轮完结 r02",
                            "已启动执行 " + teamExecId + " 并完成运行（状态：已结束，结局：完成）。"
                    );
                    assertThat(page.locator("#exec-action-box").isVisible())
                            .as("已结束态应隐藏 #exec-action-box")
                            .isFalse();

                    // ==================== 3. B9–B11 & B13 五维运行态区块与 1-based Unicode 码点零偏移高亮断言 ====================
                    JsonNode teamRt = httpGetJson200(
                            http, baseUrl, "/api/executions/runtime?execution_id=" + urlEnc(teamExecId));
                    String activeRootId = teamRt.path("active_root_instance_id").asText();
                    assertThat(activeRootId).isNotBlank().isNotEqualTo(teamExecId);

                    // B10：顶层渲染句、活跃实例树层级、类型中文名、状态徽章、单源渲染句与 S4 全部字段（含 leader / deputies 引用）
                    assertThat(page.locator("#exec-rendered-root-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-rendered-root-box").innerText())
                            .contains(activeRootId)
                            .contains(teamRt.path("rendered_root").asText());

                    assertThat(page.locator("#exec-instances-box .exec-inst-node").count()).isEqualTo(3);
                    Locator activeRootNode = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + activeRootId + "']");
                    assertThat(activeRootNode.isVisible()).isTrue();
                    assertThat(activeRootNode.innerText())
                            .contains("团队")
                            .contains("已完成")
                            .contains("#team_name")
                            .contains("#members")
                            .contains("#leader")
                            .contains("#deputies")
                            .contains("#tags")
                            .contains("引用目标：");

                    for (JsonNode instJson : teamRt.path("instances")) {
                        if (!instJson.path("voided").asBoolean()) {
                            String iid = instJson.path("instance_id").asText();
                            String expectedSentence = instJson.path("rendered_sentence").asText();
                            Locator sentenceEl = page.locator(
                                    "#exec-instances-box .exec-inst-node[data-instance-id='" + iid + "'] > .exec-inst-node-body > .exec-inst-sentence");
                            assertThat(sentenceEl.innerText().trim()).isEqualTo(expectedSentence);
                        }
                    }

                    // 全部收起 / 全部展开控制验证
                    clickAndSettle(tracker, page.locator("#btn-exec-tree-collapse-all"));
                    assertThat(activeRootNode.locator(":scope > .exec-inst-node-body").isVisible()).isFalse();
                    clickAndSettle(tracker, page.locator("#btn-exec-tree-expand-all"));
                    assertThat(activeRootNode.locator(":scope > .exec-inst-node-body").isVisible()).isTrue();

                    // B11：已作废历史实例（含 void_reason 与 voided_by 跳转）及未归属片段（已消去 + 已上报）
                    assertThat(page.locator("#exec-voided-instances-wrap .exec-voided-inst-card").count()).isEqualTo(3);
                    Locator voidedOldRootCard = page.locator(
                            "#exec-voided-instances-wrap .exec-voided-inst-card[data-voided-instance-id='" + teamExecId + "']");
                    assertThat(voidedOldRootCard.innerText())
                            .contains("已作废")
                            .contains("因问题 p1 重新生成")
                            .contains(activeRootId);
                    clickAndSettle(tracker,
                            voidedOldRootCard.locator("button[data-jump-instance-id='" + activeRootId + "']"));
                    assertThat((Boolean) activeRootNode.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    assertThat(page.locator("#exec-unassigned-tbody tr").count()).isEqualTo(3);
                    assertThat(page.locator("#exec-unassigned-tbody").innerText())
                            .contains("已消去")
                            .contains("#leader")
                            .contains("已上报")
                            .contains("p2");

                    // B9：点击位于 🚀 之后的字段出处芯片、问题 judgment.evidence 芯片与未归属 position 芯片，逐字核对零偏移
                    // (a) 活跃成员 1 的 age 字段（"30岁"，位于 src/d1 中全部 3 个 🚀 之后！）
                    String activeMember1Id = null;
                    for (JsonNode instJson : teamRt.path("instances")) {
                        if (!instJson.path("voided").asBoolean()
                                && "def/sample/basic/person@1".equals(instJson.path("type").asText())
                                && instJson.path("rendered_sentence").asText().startsWith("林晓峰，")) {
                            activeMember1Id = instJson.path("instance_id").asText();
                            break;
                        }
                    }
                    assertThat(activeMember1Id).isNotBlank();
                    Locator agePosChip = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + activeMember1Id
                                    + "'] tr[data-field-ident='age'] button.exec-pos-chip[data-material-pos]")
                            .first();
                    clickAndSettle(tracker, agePosChip);
                    Locator d1Marks = page.locator(
                            "#exec-materials-box .exec-material-doc-card[data-doc='src/d1'] mark.exec-source-mark");
                    assertThat(d1Marks.count()).isEqualTo(1);
                    assertThat(d1Marks.first().textContent())
                            .as("src/d1 中 3 个 🚀 之后的字段出处按 Unicode 码点切分必须零偏移精确等于“30岁”")
                            .isEqualTo("30岁");

                    // (b) 问题 p1 的 judgment.evidence 芯片（"标签归属研发"，位于 src/d2 的 🚀 之后！）
                    Locator p1EvidenceChip = page.locator(
                            "#exec-problems-box .exec-problem-card[data-problem-id='p1'] button.exec-pos-chip[data-material-pos]")
                            .first();
                    clickAndSettle(tracker, p1EvidenceChip);
                    Locator d2Marks = page.locator(
                            "#exec-materials-box .exec-material-doc-card[data-doc='src/d2'] mark.exec-source-mark");
                    assertThat(d2Marks.count()).isEqualTo(1);
                    assertThat(d2Marks.first().textContent())
                            .as("src/d2 中 🚀 之后的问题证据出处按 Unicode 码点切分必须零偏移精确等于“标签归属研发”")
                            .isEqualTo("标签归属研发");

                    // (c) 未归属汇总表中的已消去片段（"担任负责人"，位于 src/d1 的 2 个 🚀 之后）与已上报片段（"【档头🚀待查】"，内含 🚀）
                    Locator eliminatedUnassignedChip = page.locator("#exec-unassigned-tbody tr")
                            .filter(new Locator.FilterOptions().setHasText("已消去"))
                            .first()
                            .locator("button.exec-pos-chip[data-material-pos]");
                    clickAndSettle(tracker, eliminatedUnassignedChip);
                    assertThat(d1Marks.count()).isEqualTo(1);
                    assertThat(d1Marks.first().textContent()).isEqualTo("担任负责人");

                    Locator reportedUnassignedChip = page.locator("#exec-unassigned-tbody tr")
                            .filter(new Locator.FilterOptions().setHasText("已上报"))
                            .first()
                            .locator("button.exec-pos-chip[data-material-pos]");
                    clickAndSettle(tracker, reportedUnassignedChip);
                    assertThat(d1Marks.count()).isEqualTo(1);
                    assertThat(d1Marks.first().textContent()).isEqualTo("【档头🚀待查】");

                    // (d) 点击清除高亮后 <mark> 归零且按钮禁用
                    assertThat(page.locator("#btn-exec-clear-highlight").isDisabled()).isFalse();
                    clickAndSettle(tracker, page.locator("#btn-exec-clear-highlight"));
                    assertThat(page.locator("#exec-materials-box mark.exec-source-mark").count()).isZero();
                    assertThat(page.locator("#btn-exec-clear-highlight").isDisabled()).isTrue();

                    // B13：AI 调用记录五项统计、双下拉筛选、展开查看 prompt/reply 与 instance_position 跳转实例树
                    JsonNode aiSum = teamRt.path("ai_call_summary");
                    int totalCalls = aiSum.path("total_calls").asInt();
                    int cacheHitCalls = aiSum.path("cache_hit_calls").asInt();
                    int modelInvokedCalls = aiSum.path("model_invoked_calls").asInt();
                    assertThat(cacheHitCalls).isGreaterThanOrEqualTo(5);
                    assertThat(page.locator("#exec-ai-summary-bar").innerText())
                            .contains("总调用：" + totalCalls)
                            .contains("命中缓存：" + cacheHitCalls)
                            .contains("实际调模型：" + modelInvokedCalls)
                            .contains("成功：" + aiSum.path("succeeded_calls").asInt())
                            .contains("失败：0");

                    page.locator("#exec-ai-cache-filter").selectOption("CACHE_HIT");
                    tracker.waitForSettled();
                    assertThat(page.locator("#exec-ai-logs-box .exec-ai-log-card").count()).isEqualTo(cacheHitCalls);

                    page.locator("#exec-ai-cache-filter").selectOption("MODEL_INVOKED");
                    tracker.waitForSettled();
                    assertThat(page.locator("#exec-ai-logs-box .exec-ai-log-card").count()).isEqualTo(modelInvokedCalls);

                    page.locator("#exec-ai-status-filter").selectOption("FAILED");
                    tracker.waitForSettled();
                    assertThat(page.locator("#exec-ai-logs-box .exec-ai-log-card").count()).isZero();

                    page.locator("#exec-ai-status-filter").selectOption("");
                    page.locator("#exec-ai-cache-filter").selectOption("");
                    tracker.waitForSettled();
                    assertThat(page.locator("#exec-ai-logs-box .exec-ai-log-card").count()).isEqualTo(totalCalls);

                    Locator firstLogCard = page.locator("#exec-ai-logs-box .exec-ai-log-card[data-ai-seq='1']");
                    clickAndSettle(tracker, firstLogCard.locator("details.exec-ai-log-details > summary"));
                    assertThat(firstLogCard.locator(".exec-ai-pre").first().isVisible()).isTrue();
                    assertThat(firstLogCard.locator(".exec-ai-pre").first().textContent()).isNotBlank();
                    assertThat(firstLogCard.locator(".exec-ai-pre").nth(1).textContent()).contains("星火攻坚");

                    Locator activeLogJumpBtn = page.locator(
                            "#exec-ai-logs-box .exec-ai-log-card button[data-jump-instance-pos^='inst/team_stage[" + activeRootId + "]']")
                            .first();
                    clickAndSettle(tracker, activeLogJumpBtn);
                    assertThat((Boolean) activeRootNode.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    // ==================== 4. B12 问题筛选、实例位置跳转与 p1 ↔ p2 双向因果链跳转 ====================
                    stub.setHandler(ConsoleSmokeTest::handleSmoke59TwoRoundOmissionChainPrompt);
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/basic/person@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("chain_stage");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀人员档案：苏清河，实年35岁，已登记为正式会员。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    assertThat(page.locator("#exec-problems-box .exec-problem-card").count()).isEqualTo(2);
                    Locator p1Card = page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p1']");
                    Locator p2Card = page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p2']");
                    assertThat(p1Card.innerText())
                            .contains("遗漏")
                            .contains("重新生成实例")
                            .contains("自动重试未解决，引出问题 p2")
                            .contains("衍生问题：p2");
                    assertThat(p2Card.innerText())
                            .contains("遗漏")
                            .contains("交向：用户")
                            .contains("起因问题：p1");

                    // p1 -> p2 与 p2 -> p1 双向因果链跳转（含筛选隐藏时自动复位筛选并定位）
                    clickAndSettle(tracker, p1Card.locator("button[data-jump-problem='p2']"));
                    assertThat((Boolean) page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p2']")
                            .evaluate("el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    page.locator("#exec-problem-filter").selectOption("HAND_TO_USER");
                    tracker.waitForSettled();
                    assertThat(page.locator("#exec-problems-box .exec-problem-card").count()).isEqualTo(1);
                    assertThat(page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p1']").count())
                            .isZero();

                    // 在仅显示“转人工”筛选下点击 p2 的“起因问题：p1”，自动复位为全部问题并高亮 p1
                    clickAndSettle(tracker,
                            page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p2'] button[data-jump-problem='p1']"));
                    assertThat(page.locator("#exec-problem-filter").inputValue()).isEmpty();
                    assertThat(page.locator("#exec-problems-box .exec-problem-card").count()).isEqualTo(2);
                    assertThat((Boolean) page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p1']")
                            .evaluate("el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    // 点击 p2 的实例位置跳回活跃实例树节点
                    clickAndSettle(tracker,
                            page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p2'] button[data-jump-instance-pos]"));
                    assertThat((Boolean) page.locator("#exec-instances-box .exec-inst-node").first()
                            .evaluate("el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    // ==================== 5. 中途第 2 次调用 HTTP 500 -> 502 自动刷新留痕 + /resume 续跑命中缓存完结 ====================
                    AtomicInteger midwayCallSeq = new AtomicInteger();
                    stub.setHandler(req -> {
                        if (midwayCallSeq.incrementAndGet() == 2) {
                            return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.httpError(
                                    500, "模拟第 2 次模型调用网关 HTTP 500 故障");
                        }
                        return handleSmoke59TeamPrompt(req);
                    });

                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/list/team@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("midway_stage");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String midwayExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    clickAndSettle(tracker, page.locator("#btn-exec-add-raw-doc"));
                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("【档头🚀待查】🚀苍穹先锋团队成立：组员一（担任负责人林晓峰🚀，30岁，正式会员）；"
                                    + "组员二（陈予安，非会员），副组长陈予安协助。");
                    page.locator("#exec-raw-docs-list select.exec-raw-doc-source[data-doc-idx='1']")
                            .selectOption("用户补充");
                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='1']")
                            .fill("补充🚀职能标签说明：本团队标签归属研发。");

                    tracker.setSuppressNon2xxRecording(true);
                    try {
                        page.locator("#btn-exec-start").click();
                        tracker.waitForSettled();
                    } finally {
                        tracker.setSuppressNon2xxRecording(false);
                    }
                    tracker.assertHealthy();

                    // 502 失败时 #exec-detail-toast 必须保持隐藏，#exec-action-error 展示 AI_INVOCATION_FAILED，且详情已自动刷新为“执行中”
                    assertThat(page.locator("#exec-detail-toast").isVisible())
                            .as("502 调用失败时严禁显示成功 .tl-toast-ok")
                            .isFalse();
                    assertThat(page.locator("#exec-action-error").isVisible()).isTrue();
                    assertThat(page.locator("#exec-action-error").innerText()).contains("AI_INVOCATION_FAILED");
                    assertThat(page.locator("#exec-detail-badges").innerText()).contains("执行中");
                    assertThat(page.locator("#exec-start-form").isVisible()).isFalse();
                    assertThat(page.locator("#exec-resume-form").isVisible()).isTrue();
                    assertThat(page.locator("#btn-exec-resume").isDisabled()).isFalse();

                    // 前序第 1 个字段 team_name 已确认落库，B13 末尾第 2 条为 FAILED 且默认展开 error_message
                    assertThat(page.locator("#exec-instances-box tr[data-field-ident='team_name']").innerText())
                            .contains("已确认")
                            .contains("苍穹先锋");
                    Locator failedLogCard = page.locator("#exec-ai-logs-box .exec-ai-log-card[data-ai-seq='2']");
                    assertThat(failedLogCard.isVisible()).isTrue();
                    assertThat(failedLogCard.innerText()).contains("FAILED").contains("500");
                    assertThat((Boolean) failedLogCard.locator("details.exec-ai-log-details")
                            .evaluate("el => el.open"))
                            .as("末尾 FAILED 调用记录必须默认展开显示 error_message")
                            .isTrue();

                    // 恢复本地桩正常响应后点击 #btn-exec-resume，核对携带最新 expected_current (status: "执行中") 并命中缓存完结
                    stub.setHandler(ConsoleSmokeTest::handleSmoke59TeamPrompt);
                    lastResumeReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-resume"));

                    JsonNode capturedResume = lastResumeReq.get();
                    assertThat(capturedResume).as("POST /api/executions/resume 请求体必须被拦截到").isNotNull();
                    assertThat(capturedResume.path("execution_id").asText()).isEqualTo(midwayExecId);
                    assertThat(capturedResume.path("expected_current").path("stage").asText())
                            .isEqualTo("midway_stage");
                    assertThat(capturedResume.path("expected_current").path("entry_type").asText())
                            .isEqualTo("def/sample/list/team@1");
                    assertThat(capturedResume.path("expected_current").path("status").asText()).isEqualTo("执行中");

                    assertThat(page.locator("#exec-action-error").isVisible()).isFalse();
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("完成");
                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "继续执行续跑完结 " + midwayExecId,
                            "已继续执行 " + midwayExecId + " 并完成运行（状态：已结束，结局：完成）。"
                    );
                    JsonNode resumedMidwayRt = httpGetJson200(
                            http, baseUrl, "/api/executions/runtime?execution_id=" + urlEnc(midwayExecId));
                    assertThat(resumedMidwayRt.path("ai_call_summary").path("cache_hit_calls").asInt())
                            .as("续跑期间应命中 ai_cache 缓存")
                            .isPositive();
                    assertThat(resumedMidwayRt.path("ai_call_summary").path("failed_calls").asInt()).isEqualTo(1);

                    // ==================== 6. 必填字段缺失停在“执行中”暂停态：核对暂停提示文案、字段“待引导”与关联问题 p1 ====================
                    stub.setHandler(ConsoleSmokeTest::handleSmoke59MissingRequiredNamePrompt);
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/basic/person@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("pause_stage");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String pauseExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀匿名登记卡：未填写姓名，26岁，已确认为正式会员。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "启动执行停在暂停态 " + pauseExecId,
                            "已启动执行 " + pauseExecId + "，当前停在“执行中”暂停态（问题 1 条）。"
                    );
                    assertThat(page.locator("#exec-detail-badges").innerText()).contains("执行中");
                    assertThat(page.locator("#exec-resume-form").isVisible()).isTrue();
                    assertThat(page.locator("#exec-rendered-root-box").innerText()).contains("（待补：姓名）");

                    Locator pausedNameRow = page.locator(
                            "#exec-instances-box .exec-inst-fields-table tr[data-field-ident='name']");
                    assertThat(pausedNameRow.isVisible()).isTrue();
                    assertThat(pausedNameRow.innerText()).contains("待引导").contains("p1");
                    assertThat(pausedNameRow.locator("button[data-jump-problem='p1']").isVisible()).isTrue();

                    clickAndSettle(tracker, pausedNameRow.locator("button[data-jump-problem='p1']"));
                    assertThat((Boolean) page.locator("#exec-problems-box .exec-problem-card[data-problem-id='p1']")
                            .evaluate("el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step59-execution-runtime-viewer", t);
                }
            }
        } finally {
            try {
                resetTypeTablesToBuiltinsOnly();
            } finally {
                if (origDefaultInstanceId != null) {
                    try {
                        httpPostJsonStatus(
                                http, baseUrl, "/api/ai/instances/" + origDefaultInstanceId + "/default", "{}", 200);
                    } catch (Exception ignored) {
                    }
                }
                if (tempInstanceId != null) {
                    try {
                        httpDeleteExpect204(http, baseUrl, "/api/ai/instances/" + tempInstanceId);
                    } catch (Exception ignored) {
                    }
                }
                if (tempProviderId != null) {
                    try {
                        httpDeleteExpect204(http, baseUrl, "/api/ai/providers/" + tempProviderId);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private static ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse handleSmoke59TeamPrompt(
            ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubRequest req
    ) {
        JsonNode in = req.input();
        String mat0 = in.path("materials").path(0).asText("");
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "团队名称" -> mat0.contains("苍穹先锋")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "苍穹先锋").put("quote", "🚀苍穹先锋团队成立"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "星火攻坚").put("quote", "🚀星火攻坚团队成立"));
                    case "姓名" -> mat0.contains("林晓峰")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "林晓峰").put("quote", "林晓峰🚀"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "陈予安").put("quote", "陈予安"));
                    case "年龄" -> mat0.contains("30岁")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "30").put("quote", "30岁"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", false).put("result", "没有"));
                    case "身高", "生日", "账户余额" ->
                            ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", false).put("result", "没有"));
                    default -> throw new IllegalStateException("smoke59 team 未知抽取字段: " + fname);
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "是否会员" -> mat0.contains("正式会员")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("selected", "是").put("quote", "正式会员"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("selected", "否").put("quote", "非会员"));
                    case "负责人" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode()
                                    .put("found", true)
                                    .put("selected", selectSmoke59OptionKey(in.path("options"), "林晓峰", 1))
                                    .put("quote", "担任负责人林晓峰🚀"));
                    case "副手" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode()
                                    .put("found", true)
                                    .put("selected", selectSmoke59OptionKey(in.path("options"), "陈予安", 2))
                                    .put("quote", "陈予安"));
                    case "标签" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("selected", "研发").put("quote", "研发"));
                    default -> throw new IllegalStateException("smoke59 team 未知选择字段: " + fname);
                };
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "成员" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of(
                                    "组员一（担任负责人林晓峰🚀，30岁，正式会员）",
                                    "组员二（陈予安，非会员）"
                            )));
                    case "昵称" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of()));
                    case "副手" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of("副组长陈予安协助")));
                    case "标签" -> in.has("previous_problem")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of("标签归属研发")))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of()));
                    default -> throw new IllegalStateException("smoke59 team 未知列项字段: " + fname);
                };
            }
            case "列全核验" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode()
                                .put("complete", true)
                                .put("has_duplicate", false)
                                .put("reason", "列表项已列全无重复"));
            }
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "成员均属于同一团队");
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("conclusion", "是").put("reason", "人员信息无冲突"));
            }
            case "还原检查" -> {
                String sentence = in.path("rendered_sentence").asText("");
                ObjectNode out = NF.objectNode();
                ArrayNode covered = NF.arrayNode();
                ArrayNode omitted = NF.arrayNode();
                ArrayNode unassigned = NF.arrayNode();
                if (sentence.startsWith("林晓峰，")) {
                    unassigned.add(NF.objectNode()
                            .put("quote", "担任负责人")
                            .put("reason", "负责人职务交由上层团队消去"));
                } else if (sentence.startsWith("星火攻坚团队，") || sentence.startsWith("苍穹先锋团队，")) {
                    if (sentence.contains("，无标签。")) {
                        omitted.add(NF.objectNode()
                                .put("field", "tags")
                                .put("quote", "标签归属研发")
                                .put("reason", "首轮遗漏补充文档中的研发标签"));
                    } else {
                        String teamPrefix = sentence.startsWith("苍穹先锋") ? "苍穹先锋团队成立" : "星火攻坚团队成立";
                        covered.add(NF.objectNode().put("field", "team_name").put("quote", teamPrefix));
                        covered.add(NF.objectNode().put("field", "tags").put("quote", "标签归属研发"));
                        unassigned.add(NF.objectNode()
                                .put("quote", "【档头🚀待查】")
                                .put("reason", "档头标记不属于团队任何字段"));
                    }
                }
                out.set("covered", covered);
                out.set("omitted", omitted);
                out.set("unassigned", unassigned);
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("smoke59 team 未知调用种类: " + req.callKind());
        }
    }

    private static ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse handleSmoke59TwoRoundOmissionChainPrompt(
            ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubRequest req
    ) {
        JsonNode in = req.input();
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                if ("姓名".equals(fname)) {
                    return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "苏清河").put("quote", "苏清河"));
                }
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("found", false).put("result", "没有"));
            }
            case "选择" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("found", true).put("selected", "是").put("quote", "正式会员"));
            }
            case "列项" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        smoke59ListItemsReply(List.of()));
            }
            case "列全核验" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("complete", true).put("has_duplicate", false).put("reason", "无昵称"));
            }
            case "类型校验（自然语言）" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("conclusion", "是").put("reason", "无冲突"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                ArrayNode omitted = NF.arrayNode();
                omitted.add(NF.objectNode()
                        .put("field", "age")
                        .put("quote", "实年35岁")
                        .put("reason", "遗漏素材中的实年35岁"));
                out.set("omitted", omitted);
                out.set("unassigned", NF.arrayNode());
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("smoke59 omission chain 未知调用种类: " + req.callKind());
        }
    }

    private static ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse handleSmoke59MissingRequiredNamePrompt(
            ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubRequest req
    ) {
        JsonNode in = req.input();
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                if ("年龄".equals(fname)) {
                    return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "26").put("quote", "26岁"));
                }
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("found", false).put("result", "没有"));
            }
            case "推断" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("found", false).put("result", "没有"));
            }
            case "选择" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("found", true).put("selected", "是").put("quote", "正式会员"));
            }
            case "列项" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        smoke59ListItemsReply(List.of()));
            }
            case "列全核验" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("complete", true).put("has_duplicate", false).put("reason", "无昵称"));
            }
            case "类型校验（自然语言）" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("conclusion", "是").put("reason", "无冲突"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("smoke59 missing name 未知调用种类: " + req.callKind());
        }
    }

    private static ObjectNode smoke59ListItemsReply(List<String> quotes) {
        ArrayNode items = NF.arrayNode(quotes.size());
        for (String q : quotes) {
            items.add(NF.objectNode().put("quote", q));
        }
        ObjectNode out = NF.objectNode();
        out.set("items", items);
        return out;
    }

    private static String selectSmoke59OptionKey(JsonNode options, String labelPrefix, int oneBasedFallback) {
        for (JsonNode opt : options) {
            if (opt.path("label").asText("").startsWith(labelPrefix)) {
                return opt.path("key").asText();
            }
        }
        int idx0 = oneBasedFallback - 1;
        if (options != null && options.isArray() && idx0 >= 0 && idx0 < options.size()) {
            return options.get(idx0).path("key").asText();
        }
        throw new IllegalStateException("options 中未找到候选项 [" + labelPrefix + "]: " + options);
    }

    @Test
    @Order(27)
    void step62ExecutionGuideAnswerAndMissingTempFlow() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newHttpClient();

        Long origDefaultInstanceId = null;
        Long tempProviderId = null;
        Long tempInstanceId = null;

        JsonNode initialInstances = httpGetJson200(http, baseUrl, "/api/ai/instances");
        if (initialInstances.isArray()) {
            for (JsonNode inst : initialInstances) {
                if (inst.path("isDefault").asBoolean(false) && inst.hasNonNull("id")) {
                    origDefaultInstanceId = inst.get("id").asLong();
                    break;
                }
            }
        }

        try (ExecutionPlanConcurrencyTest.LocalOpenAiStub stub =
                     new ExecutionPlanConcurrencyTest.LocalOpenAiStub(ConsoleSmokeTest::handleSmoke62GuidePrompt)) {
            ObjectNode createProvReq = NF.objectNode();
            createProvReq.put("configKey", "smoke-62-openai-prov");
            createProvReq.put("name", "冒烟 6.2 本地确定性 OpenAI 桩通道");
            createProvReq.put("providerType", "openai");
            createProvReq.put("baseUrl", stub.baseUrl());
            createProvReq.put("apiKey", "smoke-62-local-api-key-123456");
            createProvReq.put("clearApiKey", false);
            createProvReq.put("timeoutSeconds", 30);
            createProvReq.put("maxTokens", 2048);
            createProvReq.put("enabled", true);
            createProvReq.put("description", "步骤 6.2 仅连接 127.0.0.1:0 回环桩，零外网调用");
            JsonNode createdProv = httpPostJsonStatus(
                    http, baseUrl, "/api/ai/providers", JSON.writeValueAsString(createProvReq), 201);
            tempProviderId = createdProv.get("id").asLong();

            ObjectNode createInstReq = NF.objectNode();
            createInstReq.put("instanceKey", "smoke-62-openai-default");
            createInstReq.put("name", "冒烟 6.2 默认可用模型");
            createInstReq.put("providerConfigId", tempProviderId);
            createInstReq.put("modelId", "gpt-4o-mini-stub");
            createInstReq.put("isDefault", true);
            createInstReq.put("enabled", true);
            createInstReq.put("description", "步骤 6.2 页面冒烟测试临时默认可用实例");
            JsonNode createdInst = httpPostJsonStatus(
                    http, baseUrl, "/api/ai/instances", JSON.writeValueAsString(createInstReq), 201);
            tempInstanceId = createdInst.get("id").asLong();
            assertThat(createdInst.path("isDefault").asBoolean()).isTrue();
            assertThat(createdInst.path("available").asBoolean()).isTrue();

            Path repoRoot = findRepoRoot();
            importAndFinalizeDesignFileViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/samples.json"));

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                AtomicReference<JsonNode> lastGuideReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastAnswerReq = new AtomicReference<>();
                AtomicReference<JsonNode> lastMissingReq = new AtomicReference<>();

                page.onRequest(req -> {
                    if (!"POST".equalsIgnoreCase(req.method())) {
                        return;
                    }
                    String url = req.url();
                    String postData = req.postData();
                    if (postData == null || postData.isBlank()) {
                        return;
                    }
                    try {
                        if (url.endsWith("/api/executions/guide-question")) {
                            lastGuideReq.set(JSON.readTree(postData));
                        } else if (url.endsWith("/api/executions/answer")) {
                            lastAnswerReq.set(JSON.readTree(postData));
                        } else if (url.endsWith("/api/executions/mark-missing-temp")) {
                            lastMissingReq.set(JSON.readTree(postData));
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("解析 6.2 POST 请求体失败", ex);
                    }
                });

                try {
                    page.navigate(baseUrl + "/index.html#executions");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // ==================== 1. 未启动态 B14 隐藏、B15 空态核对，启动后停在暂停态 B14 与 #exec-resume-form 共存 ====================
                    page.locator("#exec-entry-select").selectOption("def/sample/basic/person@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("person_guide_s1");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));

                    String personExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");
                    assertThat(page.locator("#exec-guide-box").isVisible())
                            .as("已就绪未启动态必须隐藏 #exec-guide-box")
                            .isFalse();
                    assertThat(page.locator("#exec-annotations-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-annotations-box").innerText())
                            .contains("尚无人工注解记录。")
                            .contains("共 0 条");

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀会员核查卡：沈清澜，27岁，身高1.68米，会员身份尚未登记。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    assertThat(page.locator("#exec-detail-badges").innerText()).contains("执行中");
                    assertThat(page.locator("#exec-action-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-resume-form").isVisible())
                            .as("暂停态 #exec-resume-form 必须与 B14 #exec-guide-box 同时可见")
                            .isTrue();
                    assertThat(page.locator("#btn-exec-resume").isVisible()).isTrue();
                    assertThat(page.locator("#btn-exec-resume").isDisabled()).isFalse();
                    assertThat(page.locator("#exec-guide-box").isVisible()).isTrue();

                    JsonNode pausedPersonRt = httpGetJson200(
                            http, baseUrl, "/api/executions/runtime?execution_id=" + urlEnc(personExecId));
                    String activeProbId = pausedPersonRt.path("problems")
                            .get(pausedPersonRt.path("problems").size() - 1)
                            .path("problem_id")
                            .asText();

                    assertThat(page.locator("#exec-guide-queue-header").innerText())
                            .contains("待引导共 1 项 · 一次一小项（按位置先序）")
                            .contains(activeProbId)
                            .contains("是否会员")
                            .contains("#is_member");
                    assertThat(page.locator("#btn-exec-guide-question").innerText().trim())
                            .isEqualTo("生成引导问题");
                    assertThat(page.locator("#exec-guide-question-empty-hint").isVisible()).isTrue();
                    assertThat(page.locator("#exec-guide-question-empty-hint").innerText())
                            .contains("经影响范围判定后从判定起点重新生成")
                            .contains("默认不向上传递，需传递时从本环节传递终点向下重新生成");
                    assertThat(page.locator("#exec-guide-answer-textarea").getAttribute("placeholder"))
                            .isEqualTo("请先点击上方“生成引导问题”，再在此输入补充回答正文...");

                    // ==================== 2. 禁用防呆与引导提问 502 错误态自动回刷核对 ====================
                    assertThat(page.locator("#btn-exec-submit-answer").isDisabled())
                            .as("未生成引导问题前 #btn-exec-submit-answer 必须禁用")
                            .isTrue();
                    page.locator("#exec-guide-answer-textarea").fill("尚未生成问题时提前填入文本");
                    assertThat(page.locator("#btn-exec-submit-answer").isDisabled())
                            .as("未生成引导问题时即便输入回答文本 #btn-exec-submit-answer 仍须禁用")
                            .isTrue();
                    page.locator("#exec-guide-answer-textarea").fill("");

                    assertThat(page.locator("#btn-exec-submit-missing-temp").isDisabled())
                            .as("提供人与提供时机为空时 #btn-exec-submit-missing-temp 必须禁用")
                            .isTrue();
                    page.locator("#exec-missing-provided-by").fill("含\"英文双引号\"部门");
                    page.locator("#exec-missing-provide-when").fill("明日");
                    assertThat(page.locator("#btn-exec-submit-missing-temp").isDisabled())
                            .as("提供人含英文双引号时 #btn-exec-submit-missing-temp 必须禁用")
                            .isTrue();
                    page.locator("#exec-missing-provided-by").fill("");
                    page.locator("#exec-missing-provide-when").fill("");

                    // 注入一次 /guide-question 模型网关 HTTP 500 -> 502 回刷留痕核对
                    AtomicInteger guideFailOnce = new AtomicInteger();
                    stub.setHandler(req -> {
                        if ("生成引导问题".equals(req.callKind()) && guideFailOnce.incrementAndGet() == 1) {
                            return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.httpError(
                                    500, "模拟引导提问首次网关 HTTP 500 故障");
                        }
                        return handleSmoke62GuidePrompt(req);
                    });

                    tracker.setSuppressNon2xxRecording(true);
                    try {
                        page.locator("#btn-exec-guide-question").click();
                        tracker.waitForSettled();
                    } finally {
                        tracker.setSuppressNon2xxRecording(false);
                    }
                    tracker.assertHealthy();

                    assertThat(page.locator("#exec-detail-toast").isVisible())
                            .as("引导提问 502 失败时 #exec-detail-toast 必须保持隐藏")
                            .isFalse();
                    assertThat(page.locator("#exec-action-error").isVisible()).isTrue();
                    assertThat(page.locator("#exec-action-error").innerText()).contains("AI_INVOCATION_FAILED");
                    assertThat(page.locator("#exec-ai-logs-box").innerText())
                            .contains("生成引导问题")
                            .contains("FAILED");
                    assertThat(page.locator("#btn-exec-submit-answer").isDisabled()).isTrue();

                    // ==================== 3. 点击生成引导问题、选择项快捷填入、附加含 🚀 回答提交完结与 B15 跨区块联动 ====================
                    stub.setHandler(ConsoleSmokeTest::handleSmoke62GuidePrompt);
                    lastGuideReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-guide-question"));

                    JsonNode capturedGuide = lastGuideReq.get();
                    assertThat(capturedGuide).isNotNull();
                    assertThat(capturedGuide.path("execution_id").asText()).isEqualTo(personExecId);
                    assertThat(capturedGuide.path("expected_current").path("stage").asText())
                            .isEqualTo("person_guide_s1");
                    assertThat(capturedGuide.path("expected_current").path("entry_type").asText())
                            .isEqualTo("def/sample/basic/person@1");
                    assertThat(capturedGuide.path("expected_current").path("status").asText()).isEqualTo("执行中");

                    assertThat(page.locator("#exec-action-error").isVisible()).isFalse();
                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "生成引导问题 " + personExecId,
                            "已为问题 " + activeProbId + "（字段 #is_member）生成引导问题。"
                    );
                    assertThat(page.locator("#btn-exec-guide-question").innerText().trim())
                            .isEqualTo("重新生成引导问题");
                    assertThat(page.locator("#exec-guide-question-empty-hint").isVisible()).isFalse();
                    assertThat(page.locator("#exec-guide-answer-textarea").getAttribute("placeholder"))
                            .contains("经影响范围判定后从判定起点重新生成");
                    String expectedQuestion = "请确认沈清澜是否为正式会员（可选“是”或“否”）。";
                    assertThat(page.locator("#exec-guide-question-text").isVisible()).isTrue();
                    assertThat(page.locator("#exec-guide-question-text").innerText().trim())
                            .isEqualTo(expectedQuestion);
                    assertThat(page.locator("#exec-guide-fill-mode-badge").innerText().trim()).isEqualTo("选择");

                    // 回答为空或纯空白时提交按钮保持禁用
                    assertThat(page.locator("#btn-exec-submit-answer").isDisabled()).isTrue();
                    page.locator("#exec-guide-answer-textarea").fill("   \t  ");
                    assertThat(page.locator("#btn-exec-submit-answer").isDisabled()).isTrue();

                    // 点击选择型候选项快捷填入按钮
                    assertThat(page.locator("#exec-guide-options-bar").isVisible()).isTrue();
                    Locator optBtns = page.locator("#exec-guide-options-bar button.exec-guide-option-btn");
                    assertThat(optBtns.count()).isEqualTo(2);
                    clickAndSettle(tracker,
                            page.locator("#exec-guide-options-bar button.exec-guide-option-btn[data-option-fill='是']"));
                    assertThat(page.locator("#exec-guide-answer-textarea").inputValue()).isEqualTo("是");
                    assertThat(page.locator("#exec-guide-answer-cp-count").innerText())
                            .isEqualTo("Unicode 码点：1 字符");
                    assertThat(page.locator("#btn-exec-submit-answer").isDisabled()).isFalse();

                    // 附加含四字节表情 🚀 的补充说明并提交回答（避免重复出现 src/d1 姓名导致引文多处命中）
                    String answerWithEmoji = "是 —— 🚀人事复核补充：该申请人员已办结正式会员登记🚀。";
                    int expectedAnswerCp = answerWithEmoji.codePointCount(0, answerWithEmoji.length());
                    assertThat(answerWithEmoji.length()).isGreaterThan(expectedAnswerCp);
                    page.locator("#exec-guide-answer-textarea").fill(answerWithEmoji);
                    assertThat(page.locator("#exec-guide-answer-cp-count").innerText())
                            .isEqualTo("Unicode 码点：" + expectedAnswerCp + " 字符");

                    lastAnswerReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-submit-answer"));

                    JsonNode capturedAns = lastAnswerReq.get();
                    assertThat(capturedAns).as("POST /api/executions/answer 请求体必须被拦截到").isNotNull();
                    assertThat(capturedAns.path("execution_id").asText()).isEqualTo(personExecId);
                    assertThat(capturedAns.path("expected_current").path("stage").asText())
                            .isEqualTo("person_guide_s1");
                    assertThat(capturedAns.path("expected_current").path("entry_type").asText())
                            .isEqualTo("def/sample/basic/person@1");
                    assertThat(capturedAns.path("expected_current").path("status").asText()).isEqualTo("执行中");
                    assertThat(capturedAns.path("problem_id").asText()).isEqualTo(activeProbId);
                    assertThat(capturedAns.path("asking_field").asText()).isEqualTo("is_member");
                    assertThat(capturedAns.path("question_text").asText()).isEqualTo(expectedQuestion);
                    assertThat(capturedAns.path("answer_text").asText()).isEqualTo(answerWithEmoji);

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "提交补充回答并完结 " + personExecId,
                            "已提交补充回答（登记 src/d2、人工注解 a1）并完成运行（状态：已结束，结局：完成）。"
                    );
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("完成");
                    assertThat(page.locator("#exec-guide-box").isVisible())
                            .as("执行流转至已结束态后 B14 #exec-guide-box 必须自动隐藏")
                            .isFalse();
                    assertThat(page.locator("#exec-action-box").isVisible()).isFalse();

                    JsonNode donePersonRt = httpGetJson200(
                            http, baseUrl, "/api/executions/runtime?execution_id=" + urlEnc(personExecId));
                    String rebuiltRootId = donePersonRt.path("active_root_instance_id").asText();
                    assertThat(rebuiltRootId).isNotBlank().isNotEqualTo(personExecId);

                    // B9 新增 src/d2（用户补充）
                    Locator d2Card = page.locator("#exec-materials-box .exec-material-doc-card[data-doc='src/d2']");
                    assertThat(d2Card.isVisible()).isTrue();
                    assertThat(d2Card.innerText())
                            .contains("src/d2")
                            .contains("用户补充")
                            .contains(expectedAnswerCp + " 字符（Unicode 码点）");

                    // B15 新增 a1 卡片及跨 B9 / B11 / B10 / B12 联动
                    assertThat(page.locator("#exec-annotations-count").innerText().trim()).isEqualTo("共 1 条");
                    Locator a1Card = page.locator(
                            "#exec-annotations-box .exec-annotation-card[data-annotation-id='a1']");
                    assertThat(a1Card.isVisible()).isTrue();
                    assertThat(a1Card.innerText())
                            .contains("a1")
                            .contains("判定不向上传递（NO_PROPAGATE）")
                            .contains("单层人员实例补充会员状态无需向上传递")
                            .contains(activeProbId)
                            .contains("src/d2（用户补充）")
                            .contains("#is_member")
                            .contains(expectedQuestion)
                            .contains(personExecId)
                            .contains(rebuiltRootId);

                    // 点击 B15 a1 的 src/d2 芯片 -> B9 整篇按 Unicode 码点高亮含 🚀 原文
                    clickAndSettle(tracker, a1Card.locator("button.exec-pos-chip[data-material-pos='src/d2']"));
                    Locator d2Marks = d2Card.locator("mark.exec-source-mark");
                    assertThat(d2Marks.count()).isEqualTo(1);
                    assertThat(d2Marks.first().textContent()).isEqualTo(answerWithEmoji);

                    // 再点击 B10 重建实例 #is_member 字段提取出处芯片（位于首枚 🚀 之后、含末尾 🚀 的 "正式会员登记🚀"）
                    Locator rebuiltIsMemberChip = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + rebuiltRootId
                                    + "'] tr[data-field-ident='is_member'] button.exec-pos-chip[data-material-pos]")
                            .first();
                    clickAndSettle(tracker, rebuiltIsMemberChip);
                    assertThat(d2Marks.count()).isEqualTo(1);
                    assertThat(d2Marks.first().textContent())
                            .as("src/d2 中 🚀 之后的补充提取出处按 Unicode 码点切分必须零偏移精确等于“正式会员登记🚀”")
                            .isEqualTo("正式会员登记🚀");

                    // 点击 B15 a1 的旧起点实例 regen_start_instance_id -> 自动展开 B11 已作废卡片并高亮
                    clickAndSettle(tracker,
                            a1Card.locator("button[data-jump-instance-id='" + personExecId + "']").first());
                    Locator voidedOrigCard = page.locator(
                            "#exec-voided-instances-wrap .exec-voided-inst-card[data-voided-instance-id='" + personExecId + "']");
                    assertThat((Boolean) voidedOrigCard.evaluate("el => el.open")).isTrue();
                    assertThat((Boolean) voidedOrigCard.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    // 点击 B15 a1 的新建实例 new_start_instance_id -> 跳转高亮 B10 活跃实例节点
                    clickAndSettle(tracker,
                            a1Card.locator("button[data-jump-instance-id='" + rebuiltRootId + "']"));
                    Locator rebuiltNode = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + rebuiltRootId + "']");
                    assertThat((Boolean) rebuiltNode.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    // B12 结案为“已解决（用户补充）”及新增筛选项 + B15 关联问题跳转联动
                    page.locator("#exec-problem-filter").selectOption("已解决（用户补充）");
                    tracker.waitForSettled();
                    assertThat(page.locator("#exec-problems-box .exec-problem-card").count()).isEqualTo(1);
                    assertThat(page.locator("#exec-problems-box .exec-problem-card[data-problem-id='" + activeProbId + "']")
                            .innerText()).contains("已解决（用户补充）");

                    page.locator("#exec-problem-filter").selectOption("HAND_TO_DESIGN");
                    tracker.waitForSettled();
                    assertThat(page.locator("#exec-problems-box .exec-problem-card").count()).isZero();

                    clickAndSettle(tracker, a1Card.locator("button[data-jump-problem='" + activeProbId + "']"));
                    assertThat(page.locator("#exec-problem-filter").inputValue()).isEmpty();
                    assertThat((Boolean) page.locator(
                            "#exec-problems-box .exec-problem-card[data-problem-id='" + activeProbId + "']")
                            .evaluate("el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    // ==================== 4. 另一暂停执行记为暂缺（#btn-exec-submit-missing-temp）：下游级联置暂缺且执行保持执行中 ====================
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/list/team@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("team_miss_smoke");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String missExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀筹备团队卡：远航攻坚组，成员名单待定，标签归属研发。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    assertThat(page.locator("#exec-detail-badges").innerText()).contains("执行中");
                    assertThat(page.locator("#exec-resume-form").isVisible()).isTrue();
                    assertThat(page.locator("#exec-guide-box").isVisible()).isTrue();
                    // 切换执行后引导问题卡片与输入框已自动重置
                    assertThat(page.locator("#exec-guide-question-text").isVisible()).isFalse();
                    assertThat(page.locator("#exec-guide-answer-textarea").inputValue()).isEmpty();

                    JsonNode missPausedRt = httpGetJson200(
                            http, baseUrl, "/api/executions/runtime?execution_id=" + urlEnc(missExecId));
                    String missProbId = missPausedRt.path("problems")
                            .get(missPausedRt.path("problems").size() - 1)
                            .path("problem_id")
                            .asText();
                    assertThat(page.locator("#exec-guide-queue-header").innerText())
                            .contains(missProbId)
                            .contains("#members");

                    page.locator("#exec-missing-provided-by").fill("组织人事部");
                    page.locator("#exec-missing-provide-when").fill("2027-01-20前");
                    assertThat(page.locator("#btn-exec-submit-missing-temp").isDisabled()).isFalse();

                    lastMissingReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-submit-missing-temp"));

                    JsonNode capturedMiss = lastMissingReq.get();
                    assertThat(capturedMiss).as("POST /api/executions/mark-missing-temp 请求体必须被拦截到").isNotNull();
                    assertThat(capturedMiss.path("execution_id").asText()).isEqualTo(missExecId);
                    assertThat(capturedMiss.path("expected_current").path("stage").asText())
                            .isEqualTo("team_miss_smoke");
                    assertThat(capturedMiss.path("expected_current").path("entry_type").asText())
                            .isEqualTo("def/sample/list/team@1");
                    assertThat(capturedMiss.path("expected_current").path("status").asText()).isEqualTo("执行中");
                    assertThat(capturedMiss.path("problem_id").asText()).isEqualTo(missProbId);
                    assertThat(capturedMiss.path("provided_by").asText()).isEqualTo("组织人事部");
                    assertThat(capturedMiss.path("provide_when").asText()).isEqualTo("2027-01-20前");

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "待引导问题记为暂缺 " + missExecId,
                            "已将问题 " + missProbId + " 记为暂缺（由 组织人事部 于 2027-01-20前 提供；剩余待引导 0 项）。"
                    );
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("执行中")
                            .doesNotContain("已结束");
                    // 已无剩余活跃待引导项时 B14 自动隐藏，#exec-resume-form 保持可见
                    assertThat(page.locator("#exec-guide-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-resume-form").isVisible()).isTrue();
                    assertThat(page.locator("#exec-annotations-box").innerText()).contains("尚无人工注解记录。");

                    for (String cascadedField : List.of("members", "leader", "deputies")) {
                        Locator fRow = page.locator(
                                "#exec-instances-box .exec-inst-fields-table tr[data-field-ident='" + cascadedField + "']");
                        assertThat(fRow.innerText())
                                .contains("暂缺")
                                .contains("提供人：组织人事部")
                                .contains("时机：2027-01-20前");
                    }
                    assertThat(page.locator("#exec-rendered-root-box").innerText())
                            .contains("（待补：成员）")
                            .contains("（待补：负责人）")
                            .contains("（待补：副手）")
                            .contains("标签：研发");

                    // ==================== 5. 提交回答中途 502 错误回刷留痕、纯 502 中断无待引导时 B14 自动隐藏及续跑完结 ====================
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/basic/person@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("ans_502_smoke");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀回刷核验卡：顾怀瑾，31岁，会员身份尚未登记。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));
                    assertThat(page.locator("#exec-guide-box").isVisible()).isTrue();

                    clickAndSettle(tracker, page.locator("#btn-exec-guide-question"));
                    clickAndSettle(tracker,
                            page.locator("#exec-guide-options-bar button.exec-guide-option-btn[data-option-fill='是']"));
                    page.locator("#exec-guide-answer-textarea")
                            .fill("是 —— 🚀补充核实：该申请人员已完成正式会员登记🚀。");

                    AtomicInteger answerVerifyFailOnce = new AtomicInteger();
                    stub.setHandler(req -> {
                        if ("列全核验".equals(req.callKind()) && answerVerifyFailOnce.incrementAndGet() == 1) {
                            return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.httpError(
                                    500, "模拟提交回答重生成期间列全核验 HTTP 500 故障");
                        }
                        return handleSmoke62GuidePrompt(req);
                    });

                    tracker.setSuppressNon2xxRecording(true);
                    try {
                        page.locator("#btn-exec-submit-answer").click();
                        tracker.waitForSettled();
                    } finally {
                        tracker.setSuppressNon2xxRecording(false);
                    }
                    tracker.assertHealthy();

                    assertThat(page.locator("#exec-detail-toast").isVisible())
                            .as("提交回答 502 失败时 #exec-detail-toast 必须保持隐藏")
                            .isFalse();
                    assertThat(page.locator("#exec-action-error").isVisible()).isTrue();
                    assertThat(page.locator("#exec-action-error").innerText()).contains("AI_INVOCATION_FAILED");
                    // 自动回刷后：B9 已可见 src/d2（用户补充），B13 可见 FAILED 日志，纯 502 中断无待引导问题故 B14 隐藏而 #exec-resume-form 可见
                    assertThat(page.locator("#exec-materials-box .exec-material-doc-card[data-doc='src/d2']").isVisible())
                            .isTrue();
                    assertThat(page.locator("#exec-voided-instances-wrap .exec-voided-inst-card").count())
                            .isEqualTo(1);
                    assertThat(page.locator("#exec-annotations-box").innerText()).contains("尚无人工注解记录。");
                    assertThat(page.locator("#exec-guide-box").isVisible())
                            .as("纯 502 中断无活跃待引导项时 #exec-guide-box 必须隐藏")
                            .isFalse();
                    assertThat(page.locator("#exec-resume-form").isVisible()).isTrue();

                    stub.setHandler(ConsoleSmokeTest::handleSmoke62GuidePrompt);
                    clickAndSettle(tracker, page.locator("#btn-exec-resume"));
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("完成");

                    // ==================== 6. 步骤 6.3 PROPAGATED 向上传递重生成、多段 quotes 派发及 B15 传递终点与依据出处 Unicode 码点高亮 ====================
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/list/team@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("team_prop_smoke");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String propExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀星澜研发团队卡：组员甲（担任负责人林晓峰🚀，30岁，正式会员）；组员乙（姓名待核，29岁，非会员），标签归属研发。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    assertThat(page.locator("#exec-detail-badges").innerText()).contains("执行中");
                    assertThat(page.locator("#exec-guide-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-guide-question-empty-hint").isVisible()).isTrue();
                    assertThat(page.locator("#exec-guide-question-empty-hint").innerText())
                            .contains("经影响范围判定后从判定起点重新生成");
                    assertThat(page.locator("#exec-guide-queue-header").innerText())
                            .contains("姓名")
                            .contains("#name");

                    clickAndSettle(tracker, page.locator("#btn-exec-guide-question"));
                    assertThat(page.locator("#exec-guide-answer-textarea").getAttribute("placeholder"))
                            .contains("经影响范围判定后从判定起点重新生成");

                    String propAnswerWithEmoji =
                            "🚀团队增补回执：组员乙姓名为陈予安🚀；同时新增组员丙（周子瑜🚀，28岁，正式会员）加入星澜编组。";
                    page.locator("#exec-guide-answer-textarea").fill(propAnswerWithEmoji);
                    assertThat(page.locator("#btn-exec-submit-answer").isDisabled()).isFalse();
                    clickAndSettle(tracker, page.locator("#btn-exec-submit-answer"));

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "提交补充回答触发 PROPAGATED 完结 " + propExecId,
                            "已提交补充回答（登记 src/d2、人工注解 a1）并完成运行（状态：已结束，结局：完成）。"
                    );
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("完成");
                    assertThat(page.locator("#exec-rendered-root-box").innerText())
                            .contains("星澜研发团队")
                            .contains("林晓峰")
                            .contains("陈予安")
                            .contains("周子瑜");

                    JsonNode propDoneRt = httpGetJson200(
                            http, baseUrl, "/api/executions/runtime?execution_id=" + urlEnc(propExecId));
                    String propNewRootId = propDoneRt.path("active_root_instance_id").asText();
                    assertThat(propNewRootId).isNotBlank().isNotEqualTo(propExecId);
                    JsonNode propAnnJson = propDoneRt.path("annotations").get(0);
                    String propAskingInstId = propAnnJson.path("asking_instance_id").asText();
                    String propTargetPos = propAnnJson.path("target_position").asText();
                    String propEvidencePos = propAnnJson.path("evidence_positions").get(0).asText();
                    assertThat(propTargetPos).isEqualTo("inst/team_prop_smoke[" + propExecId + "]");
                    assertThat(propEvidencePos).startsWith("src/d2/");

                    assertThat(page.locator("#exec-annotations-count").innerText().trim()).isEqualTo("共 1 条");
                    Locator propA1Card = page.locator(
                            "#exec-annotations-box .exec-annotation-card[data-annotation-id='a1']");
                    assertThat(propA1Card.isVisible()).isTrue();
                    assertThat(propA1Card.innerText())
                            .contains("a1")
                            .contains("已向上传递重生成（PROPAGATED）")
                            .contains("传递终点位置：")
                            .contains(propTargetPos)
                            .contains("影响判定依据出处：")
                            .contains(propEvidencePos)
                            .contains("影响范围判定理由：")
                            .contains("补充回答除确认组员乙姓名外还新增团队组员丙，需向上传递至团队实例重新列项")
                            .contains("重新生成追溯：")
                            .contains(propExecId)
                            .contains(propNewRootId);

                    // 点击 B15 影响判定依据出处芯片 -> B9 含 🚀 补充文档按 1-based Unicode 码点零偏移精确高亮
                    clickAndSettle(
                            tracker,
                            propA1Card.locator("button.exec-pos-chip[data-material-pos='" + propEvidencePos + "']")
                    );
                    Locator propD2Marks = page.locator(
                            "#exec-materials-box .exec-material-doc-card[data-doc='src/d2'] mark.exec-source-mark");
                    assertThat(propD2Marks.count()).isEqualTo(1);
                    assertThat(propD2Marks.first().textContent())
                            .as("src/d2 中位于两枚 🚀 之后且内含 🚀 的依据出处切片必须零偏移精确匹配")
                            .isEqualTo("同时新增组员丙（周子瑜🚀，28岁，正式会员）");

                    // 点击 B15 传递终点位置按钮 -> 自动展开并高亮 B11 中已作废的传递终点旧根实例
                    clickAndSettle(
                            tracker,
                            propA1Card.locator("button[data-jump-instance-pos='" + propTargetPos + "']")
                    );
                    Locator voidedPropRootCard = page.locator(
                            "#exec-voided-instances-wrap .exec-voided-inst-card[data-voided-instance-id='" + propExecId + "']");
                    assertThat((Boolean) voidedPropRootCard.evaluate("el => el.open")).isTrue();
                    assertThat((Boolean) voidedPropRootCard.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')")).isTrue();
                    assertThat(voidedPropRootCard.innerText())
                            .contains("影响范围判定向上传递触发终点祖先重新生成");

                    // 点击 B15 原提问子实例按钮 -> 自动展开并高亮 B11 中已作废的原提问子实例
                    clickAndSettle(
                            tracker,
                            propA1Card.locator("button[data-jump-instance-id='" + propAskingInstId + "']")
                    );
                    Locator voidedAskingChildCard = page.locator(
                            "#exec-voided-instances-wrap .exec-voided-inst-card[data-voided-instance-id='" + propAskingInstId + "']");
                    assertThat((Boolean) voidedAskingChildCard.evaluate("el => el.open")).isTrue();
                    assertThat((Boolean) voidedAskingChildCard.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    // 点击 B15 重新生成追溯的新建起点按钮 -> 精准定位并高亮 B10 活跃实例树新根实例
                    clickAndSettle(
                            tracker,
                            propA1Card.locator("button[data-jump-instance-id='" + propNewRootId + "']")
                    );
                    Locator activePropRootNode = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + propNewRootId + "']");
                    assertThat((Boolean) activePropRootNode.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')")).isTrue();

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step62-execution-guide-answer-missing-temp", t);
                }
            }
        } finally {
            try {
                resetTypeTablesToBuiltinsOnly();
            } finally {
                if (origDefaultInstanceId != null) {
                    try {
                        httpPostJsonStatus(
                                http, baseUrl, "/api/ai/instances/" + origDefaultInstanceId + "/default", "{}", 200);
                    } catch (Exception ignored) {
                    }
                }
                if (tempInstanceId != null) {
                    try {
                        httpDeleteExpect204(http, baseUrl, "/api/ai/instances/" + tempInstanceId);
                    } catch (Exception ignored) {
                    }
                }
                if (tempProviderId != null) {
                    try {
                        httpDeleteExpect204(http, baseUrl, "/api/ai/providers/" + tempProviderId);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private static ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse handleSmoke62GuidePrompt(
            ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubRequest req
    ) {
        JsonNode in = req.input();
        StringBuilder allMatsBuilder = new StringBuilder();
        for (JsonNode m : in.path("materials")) {
            allMatsBuilder.append(m.asText("")).append('\n');
        }
        String allMats = allMatsBuilder.toString();

        switch (req.callKind()) {
            case "生成引导问题" -> {
                ObjectNode out = NF.objectNode();
                String fname = in.path("field").path("name").asText("");
                if ("是否会员".equals(fname)) {
                    out.put("question", "请确认沈清澜是否为正式会员（可选“是”或“否”）。");
                } else {
                    out.put("question", "请补充提供字段“" + fname + "”的准确信息。");
                }
                if ("选择".equals(in.path("field").path("fill_mode").asText(""))
                        && in.path("field").has("options")) {
                    out.set("options", in.path("field").get("options").deepCopy());
                }
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                String mat0 = in.path("materials").path(0).asText("");
                return switch (fname) {
                    case "团队名称" -> allMats.contains("星澜研发团队卡")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "星澜研发").put("quote", "🚀星澜研发团队卡"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "远航攻坚组").put("quote", "远航攻坚组"));
                    case "姓名" -> {
                        if (mat0.contains("周子瑜🚀") && !mat0.contains("组员乙")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("value", "周子瑜").put("quote", "周子瑜🚀"));
                        }
                        if (allMats.contains("陈予安🚀") && !mat0.contains("组员甲")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("value", "陈予安").put("quote", "陈予安🚀"));
                        }
                        if (mat0.contains("林晓峰🚀") && !mat0.contains("组员乙")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("value", "林晓峰").put("quote", "林晓峰🚀"));
                        }
                        if (mat0.contains("顾怀瑾")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("value", "顾怀瑾").put("quote", "顾怀瑾"));
                        }
                        if (mat0.contains("沈清澜")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("value", "沈清澜").put("quote", "沈清澜"));
                        }
                        yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                NF.objectNode().put("found", false).put("result", "没有"));
                    }
                    case "年龄" -> {
                        for (String age : List.of("31", "30", "29", "28", "27")) {
                            if (mat0.contains(age + "岁")) {
                                yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                        NF.objectNode().put("found", true).put("value", age).put("quote", age + "岁"));
                            }
                        }
                        yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                NF.objectNode().put("found", false).put("result", "没有"));
                    }
                    case "身高" -> allMats.contains("1.68米")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "1.68").put("quote", "1.68米"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", false).put("result", "没有"));
                    case "生日", "账户余额" ->
                            ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", false).put("result", "没有"));
                    default -> throw new IllegalStateException("smoke62 未知抽取字段: " + fname);
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                String mat0 = in.path("materials").path(0).asText("");
                return switch (fname) {
                    case "是否会员" -> {
                        if (allMats.contains("正式会员登记🚀")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("selected", "是").put("quote", "正式会员登记🚀"));
                        }
                        if (mat0.contains("正式会员") && !mat0.contains("组员乙")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("selected", "是").put("quote", "正式会员"));
                        }
                        if (allMats.contains("非会员")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("selected", "否").put("quote", "非会员"));
                        }
                        yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                NF.objectNode().put("found", false).put("result", "没有"));
                    }
                    case "负责人" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode()
                                    .put("found", true)
                                    .put("selected", selectSmoke59OptionKey(in.path("options"), "林晓峰", 1))
                                    .put("quote", "担任负责人林晓峰🚀"));
                    case "标签" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("selected", "研发").put("quote", "研发"));
                    default -> throw new IllegalStateException("smoke62 未知选择字段: " + fname);
                };
            }
            case "推断" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("found", false).put("result", "没有"));
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                String mat0 = in.path("materials").path(0).asText("");
                return switch (fname) {
                    case "成员" -> {
                        if (mat0.contains("组员甲")) {
                            ArrayNode items = NF.arrayNode();
                            items.add(NF.objectNode().put("quote", "组员甲（担任负责人林晓峰🚀，30岁，正式会员）"));
                            if (allMats.contains("同时新增组员丙")) {
                                ArrayNode m2Quotes = NF.arrayNode();
                                m2Quotes.add("组员乙（姓名待核，29岁，非会员）");
                                m2Quotes.add("组员乙姓名为陈予安🚀");
                                ObjectNode m2Item = NF.objectNode();
                                m2Item.set("quotes", m2Quotes);
                                items.add(m2Item);
                                items.add(NF.objectNode().put("quote", "新增组员丙（周子瑜🚀，28岁，正式会员）"));
                            } else {
                                items.add(NF.objectNode().put("quote", "组员乙（姓名待核，29岁，非会员）"));
                            }
                            ObjectNode out = NF.objectNode();
                            out.set("items", items);
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
                        }
                        yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                smoke59ListItemsReply(List.of()));
                    }
                    case "昵称", "副手" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of()));
                    case "标签" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of("标签归属研发")));
                    default -> throw new IllegalStateException("smoke62 未知列项字段: " + fname);
                };
            }
            case "影响范围判定" -> {
                String annText = in.path("annotation_text").asText("");
                if (annText.contains("同时新增组员丙")) {
                    ObjectNode out = NF.objectNode();
                    out.put("propagate", true);
                    out.put("target_position", in.path("instances").get(1).path("position").asText());
                    ArrayNode ev = NF.arrayNode();
                    ev.add("同时新增组员丙（周子瑜🚀，28岁，正式会员）");
                    out.set("evidence_quotes", ev);
                    out.put("reason", "补充回答除确认组员乙姓名外还新增团队组员丙，需向上传递至团队实例重新列项");
                    return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
                }
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode()
                                .put("propagate", false)
                                .put("reason", "单层人员实例补充会员状态无需向上传递"));
            }
            case "列全核验" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("complete", true).put("has_duplicate", false).put("reason", "列表项核验通过"));
            }
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "校验通过");
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("conclusion", "是").put("reason", "无冲突"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("smoke62 未知调用种类: " + req.callKind());
        }
    }

    @Test
    @Order(28)
    void step64ExecutionEndingBlockedAndMissingConfirmFlow() throws Exception {
        resetTypeTablesToBuiltinsOnly();
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newHttpClient();

        Long origDefaultInstanceId = null;
        Long tempProviderId = null;
        Long tempInstanceId = null;

        JsonNode initialInstances = httpGetJson200(http, baseUrl, "/api/ai/instances");
        if (initialInstances.isArray()) {
            for (JsonNode inst : initialInstances) {
                if (inst.path("isDefault").asBoolean(false) && inst.hasNonNull("id")) {
                    origDefaultInstanceId = inst.get("id").asLong();
                    break;
                }
            }
        }

        try (ExecutionPlanConcurrencyTest.LocalOpenAiStub stub =
                     new ExecutionPlanConcurrencyTest.LocalOpenAiStub(ConsoleSmokeTest::handleSmoke64EndingAndConfirmPrompt)) {
            ObjectNode createProvReq = NF.objectNode();
            createProvReq.put("configKey", "smoke-64-openai-prov");
            createProvReq.put("name", "冒烟 6.4 本地确定性 OpenAI 桩通道");
            createProvReq.put("providerType", "openai");
            createProvReq.put("baseUrl", stub.baseUrl());
            createProvReq.put("apiKey", "smoke-64-local-api-key-123456");
            createProvReq.put("clearApiKey", false);
            createProvReq.put("timeoutSeconds", 30);
            createProvReq.put("maxTokens", 2048);
            createProvReq.put("enabled", true);
            createProvReq.put("description", "步骤 6.4 仅连接 127.0.0.1:0 回环桩，零外网调用");
            JsonNode createdProv = httpPostJsonStatus(
                    http, baseUrl, "/api/ai/providers", JSON.writeValueAsString(createProvReq), 201);
            tempProviderId = createdProv.get("id").asLong();

            ObjectNode createInstReq = NF.objectNode();
            createInstReq.put("instanceKey", "smoke-64-openai-default");
            createInstReq.put("name", "冒烟 6.4 默认可用模型");
            createInstReq.put("providerConfigId", tempProviderId);
            createInstReq.put("modelId", "gpt-4o-mini-stub");
            createInstReq.put("isDefault", true);
            createInstReq.put("enabled", true);
            createInstReq.put("description", "步骤 6.4 页面冒烟测试临时默认可用实例");
            JsonNode createdInst = httpPostJsonStatus(
                    http, baseUrl, "/api/ai/instances", JSON.writeValueAsString(createInstReq), 201);
            tempInstanceId = createdInst.get("id").asLong();
            assertThat(createdInst.path("isDefault").asBoolean()).isTrue();
            assertThat(createdInst.path("available").asBoolean()).isTrue();

            Path repoRoot = findRepoRoot();
            importAndFinalizeDesignFileViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/samples.json"));
            importAndFinalizeDesignFileViaHttp(http, baseUrl, repoRoot.resolve("docs/design/types/goal.json"));

            try (BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setViewportSize(1440, 900));
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                SoftAssertions soft = new SoftAssertions();
                AtomicReference<JsonNode> lastConfirmReq = new AtomicReference<>();

                page.onRequest(req -> {
                    if (!"POST".equalsIgnoreCase(req.method())) {
                        return;
                    }
                    String url = req.url();
                    String postData = req.postData();
                    if (postData == null || postData.isBlank()) {
                        return;
                    }
                    try {
                        if (url.endsWith("/api/executions/confirm-missing-temp")) {
                            lastConfirmReq.set(JSON.readTree(postData));
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException("解析 6.4 POST 请求体失败", ex);
                    }
                });

                try {
                    page.navigate(baseUrl + "/index.html#executions");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    // ==================== 1. 触发列表“重复”受阻自动收口为“已结束 / 未完成”（含直接受阻与并存待引导记暂缺后直接收口） ====================
                    page.locator("#exec-entry-select").selectOption("def/sample/list/team@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("blk_start_smoke");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String blkExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    assertThat(page.locator("#exec-missing-confirm-box").isVisible())
                            .as("已就绪未启动态必须隐藏 B16 #exec-missing-confirm-box")
                            .isFalse();

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀磐石团队档：磐石攻坚组；组员一（担任负责人林晓峰🚀，30岁，正式会员）；团队标签【DUP_TAGS】含首次研发标记与二次研发标记。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "启动列表重复受阻执行自动收口 " + blkExecId,
                            "已启动执行 " + blkExecId + " 并完成运行（状态：已结束，结局：未完成）。"
                    );
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("未完成");
                    assertThat(page.locator("#btn-exec-detail-void").isVisible()).isFalse();
                    assertThat(page.locator("#exec-action-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-guide-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isFalse();

                    Locator blkRootNode = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + blkExecId + "']");
                    assertThat(blkRootNode.locator("> .exec-inst-node-head").innerText()).contains("处理中");
                    Locator blkTagsRow = blkRootNode.locator("tr[data-field-ident='tags']");
                    assertThat(blkTagsRow.innerText())
                            .contains("受阻")
                            .contains("暂无已落地列表项（0 项）");
                    assertThat(blkRootNode.locator(".exec-inst-children .exec-inst-node > .exec-inst-node-head")
                            .first().innerText()).contains("已完成");

                    // 1b. 并存“受阻 + 待引导”先停在执行中（B14 可见、B16 隐藏），记为暂缺后直接收口为“已结束 / 未完成”
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/list/team@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("blk_miss_smoke");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String blkMissExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀星陨团队档：星陨攻坚组；组员一（担任负责人但姓名待补，30岁，正式会员）；团队标签【DUP_TAGS】含首次研发标记与二次研发标记。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    assertThat(page.locator("#exec-detail-badges").innerText()).contains("执行中");
                    assertThat(page.locator("#exec-guide-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isFalse();

                    JsonNode blkMissPausedRt = httpGetJson200(
                            http, baseUrl, "/api/executions/runtime?execution_id=" + urlEnc(blkMissExecId));
                    String blkMissProbId = blkMissPausedRt.path("problems")
                            .get(blkMissPausedRt.path("problems").size() - 1)
                            .path("problem_id")
                            .asText();

                    page.locator("#exec-missing-provided-by").fill("人事档案室");
                    page.locator("#exec-missing-provide-when").fill("下周补交");
                    clickAndSettle(tracker, page.locator("#btn-exec-submit-missing-temp"));

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "并存受阻执行记暂缺后直接未完成收口 " + blkMissExecId,
                            "已将问题 " + blkMissProbId + " 记为暂缺（由 人事档案室 于 下周补交 提供）并完成运行（状态：已结束，结局：未完成）。"
                    );
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("未完成");
                    assertThat(page.locator("#exec-action-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-guide-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isFalse();

                    // ==================== 2. 团队待引导执行记为暂缺后保持执行中，B16 显现、清单核对与位置跳转高亮 B10 字段行 ====================
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    page.locator("#exec-entry-select").selectOption("def/sample/list/team@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("team_confirm_smoke");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String confirmExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀远航攻坚卡：远航攻坚组，成员花名册待定，暂不设团队标签。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    assertThat(page.locator("#exec-detail-badges").innerText()).contains("执行中");
                    assertThat(page.locator("#exec-guide-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isFalse();

                    page.locator("#exec-missing-provided-by").fill("组织人事部");
                    page.locator("#exec-missing-provide-when").fill("2027-01-20前");
                    clickAndSettle(tracker, page.locator("#btn-exec-submit-missing-temp"));

                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("执行中")
                            .doesNotContain("已结束");
                    assertThat(page.locator("#exec-guide-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-resume-form").isVisible()).isTrue();
                    assertThat(page.locator("#exec-running-pause-note").innerText())
                            .contains("当前存在待人工确认的暂缺字段")
                            .contains("待确认暂缺字段与暂缓校验");
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isTrue();

                    assertThat(page.locator("#exec-missing-confirm-badges").innerText())
                            .contains("暂缺字段 3 项")
                            .contains("暂缓校验 1 项");

                    String baseInstPos = "inst/team_confirm_smoke[" + confirmExecId + "]";
                    Locator fieldItems = page.locator("#exec-missing-confirm-fields-list .exec-missing-confirm-item");
                    assertThat(fieldItems.count()).isEqualTo(3);
                    assertThat(fieldItems.nth(0).innerText())
                            .contains(baseInstPos + "/members")
                            .contains("成员")
                            .contains("#members")
                            .contains("暂缺")
                            .contains("提供人：组织人事部")
                            .contains("提供时机：2027-01-20前");
                    assertThat(fieldItems.nth(1).innerText())
                            .contains(baseInstPos + "/leader")
                            .contains("负责人")
                            .contains("#leader")
                            .contains("暂缺")
                            .contains("提供人：组织人事部")
                            .contains("提供时机：2027-01-20前");
                    assertThat(fieldItems.nth(2).innerText())
                            .contains(baseInstPos + "/deputies")
                            .contains("副手")
                            .contains("#deputies")
                            .contains("暂缺")
                            .contains("提供人：组织人事部")
                            .contains("提供时机：2027-01-20前");

                    Locator checkItems = page.locator("#exec-missing-confirm-checks-list .exec-missing-confirm-item");
                    assertThat(checkItems.count()).isEqualTo(1);
                    assertThat(checkItems.first().innerText())
                            .contains("def/sample/list/team@1")
                            .contains("#类型校验1");
                    assertThat(checkItems.first()
                            .locator("button[data-exec-jump-type='def/sample/list/team@1']").count())
                            .isEqualTo(1);

                    // 点击 B16 字段位置跳转按钮 -> 高亮 B10 对应字段行
                    String leaderFieldPos = baseInstPos + "/leader";
                    clickAndSettle(
                            tracker,
                            page.locator("#exec-missing-confirm-fields-list button[data-jump-instance-pos='"
                                    + leaderFieldPos + "']")
                    );
                    Locator b10LeaderRow = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + confirmExecId
                                    + "'] tr[data-field-ident='leader']");
                    assertThat((Boolean) b10LeaderRow.evaluate(
                            "el => el.classList.contains('exec-jump-target-highlight')"))
                            .as("点击 B16 暂缺字段位置跳转按钮后应高亮 B10 对应字段行")
                            .isTrue();

                    // ==================== 3. 过期依据触发 409 MISSING_CONFIRMATION_STALE 时 toast 隐藏、#exec-action-error 报错并自动回刷最新 B16 清单 ====================
                    verifyIsolatedH2SmokeGuard();
                    try (Connection conn = dataSource.getConnection();
                         java.sql.PreparedStatement ps = conn.prepareStatement("""
                                 UPDATE run_field_state
                                    SET status = 'MISSING_TEMP',
                                        missing_provided_by = '产品规划组',
                                        missing_provide_when = '季度末补充'
                                  WHERE field_ident = 'tags'
                                    AND instance_id = (
                                        SELECT id FROM run_instance WHERE ident = ? AND node_kind = 'COMPOSITE'
                                    )
                                 """)) {
                        ps.setString(1, confirmExecId);
                        assertThat(ps.executeUpdate()).isEqualTo(1);
                    }

                    lastConfirmReq.set(null);
                    tracker.setSuppressNon2xxRecording(true);
                    try {
                        page.locator("#btn-exec-confirm-missing-complete").click();
                        tracker.waitForSettled();
                    } finally {
                        tracker.setSuppressNon2xxRecording(false);
                    }
                    tracker.assertHealthy();

                    JsonNode staleCaptured = lastConfirmReq.get();
                    assertThat(staleCaptured).isNotNull();
                    assertThat(staleCaptured.path("expected_missing_fields")).hasSize(3);

                    assertThat(page.locator("#exec-detail-toast").isVisible())
                            .as("409 MISSING_CONFIRMATION_STALE 失败时 #exec-detail-toast 必须保持隐藏")
                            .isFalse();
                    assertThat(page.locator("#exec-action-error").isVisible()).isTrue();
                    assertThat(page.locator("#exec-action-error").innerText())
                            .contains("MISSING_CONFIRMATION_STALE");

                    // 自动回刷后 B16 实时呈现最新 4 项暂缺字段清单
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-missing-confirm-badges").innerText())
                            .contains("暂缺字段 4 项")
                            .contains("暂缓校验 1 项");
                    assertThat(fieldItems.count()).isEqualTo(4);
                    assertThat(fieldItems.nth(3).innerText())
                            .contains(baseInstPos + "/tags")
                            .contains("标签")
                            .contains("#tags")
                            .contains("提供人：产品规划组")
                            .contains("提供时机：季度末补充");

                    // ==================== 4. 点击 #btn-exec-confirm-missing-complete（“确认完成”）封板收口 ====================
                    lastConfirmReq.set(null);
                    clickAndSettle(tracker, page.locator("#btn-exec-confirm-missing-complete"));

                    JsonNode completeReq = lastConfirmReq.get();
                    assertThat(completeReq).as("POST /api/executions/confirm-missing-temp 请求体必须被拦截到").isNotNull();
                    List<String> completeReqKeys = new ArrayList<>();
                    completeReq.fieldNames().forEachRemaining(completeReqKeys::add);
                    assertThat(completeReqKeys).containsExactly(
                            "execution_id",
                            "expected_current",
                            "decision",
                            "expected_missing_fields",
                            "expected_deferred_checks"
                    );
                    assertThat(completeReq.path("execution_id").asText()).isEqualTo(confirmExecId);
                    assertThat(completeReq.path("expected_current").path("stage").asText())
                            .isEqualTo("team_confirm_smoke");
                    assertThat(completeReq.path("expected_current").path("entry_type").asText())
                            .isEqualTo("def/sample/list/team@1");
                    assertThat(completeReq.path("expected_current").path("status").asText())
                            .isEqualTo("执行中");
                    assertThat(completeReq.path("decision").asText()).isEqualTo("确认完成");
                    assertThat(completeReq.path("expected_missing_fields")).hasSize(4);
                    assertThat(completeReq.path("expected_deferred_checks")).hasSize(1);
                    assertThat(completeReq.path("expected_deferred_checks").get(0).asText())
                            .isEqualTo("def/sample/list/team@1#类型校验1");

                    assertThat(page.locator("#exec-action-error").isVisible()).isFalse();
                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "暂缺人工确认完成 " + confirmExecId,
                            "已确认暂缺字段与暂缓校验，执行 " + confirmExecId + " 已封板完结（状态：已结束，结局：完成）。"
                    );
                    assertThat(page.locator("#exec-action-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-guide-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-detail-void").isVisible()).isFalse();
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("完成");

                    Locator sealedRootNode = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + confirmExecId + "']");
                    assertThat(sealedRootNode.locator("> .exec-inst-node-head").innerText()).contains("已完成");
                    for (String fn : List.of("members", "leader", "deputies")) {
                        assertThat(sealedRootNode.locator("tr[data-field-ident='" + fn + "']").innerText())
                                .contains("暂缺")
                                .contains("提供人：组织人事部")
                                .contains("时机：2027-01-20前");
                    }
                    assertThat(sealedRootNode.locator("tr[data-field-ident='tags']").innerText())
                            .contains("暂缺")
                            .contains("提供人：产品规划组")
                            .contains("时机：季度末补充");

                    // ==================== 5. 另一条暂缺待确认执行核对 0 项暂缓校验空态、#btn-exec-confirm-missing-abandon 带 data-danger="true" 并放弃收口 ====================
                    clickAndSettle(tracker, page.locator("#btn-exec-back"));
                    assertThat(page.locator("#exec-list-tbody tr[data-exec-id='" + confirmExecId + "']").innerText())
                            .contains("已结束")
                            .contains("完成");

                    page.locator("#exec-entry-select").selectOption("def/goal/restriction@1");
                    clickAndSettle(tracker, page.locator("#btn-exec-preview"));
                    page.locator("#exec-stage-input").fill("restrict_abandon_smoke");
                    clickAndSettle(tracker, page.locator("#btn-exec-prepare"));
                    String abandonExecId = page.locator("#exec-detail-title").innerText().trim().replace("执行 ", "");

                    page.locator("#exec-raw-docs-list textarea.exec-raw-doc-textarea[data-doc-idx='0']")
                            .fill("🚀红线限制档：严禁修改正式库业务数据，性质待法务确认。");
                    clickAndSettle(tracker, page.locator("#btn-exec-start"));

                    assertThat(page.locator("#exec-guide-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isFalse();

                    page.locator("#exec-missing-provided-by").fill("法务合规部");
                    page.locator("#exec-missing-provide-when").fill("评审会后");
                    clickAndSettle(tracker, page.locator("#btn-exec-submit-missing-temp"));

                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("执行中")
                            .doesNotContain("已结束");
                    assertThat(page.locator("#exec-guide-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-resume-form").isVisible()).isTrue();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isTrue();
                    assertThat(page.locator("#exec-missing-confirm-badges").innerText())
                            .contains("暂缺字段 1 项")
                            .contains("暂缓校验 0 项");
                    assertThat(page.locator("#exec-missing-confirm-checks-list").innerText())
                            .contains("本次暂缺未影响任何字段校验或类型校验（共 0 项暂缓校验）");

                    Locator abandonBtn = page.locator("#btn-exec-confirm-missing-abandon");
                    assertThat(abandonBtn.isVisible()).isTrue();
                    assertThat(abandonBtn.isDisabled()).isFalse();
                    assertThat(abandonBtn.getAttribute("data-danger")).isEqualTo("true");

                    lastConfirmReq.set(null);
                    clickAndSettle(tracker, abandonBtn);

                    JsonNode abandonReq = lastConfirmReq.get();
                    assertThat(abandonReq).as("放弃操作 POST /api/executions/confirm-missing-temp 请求体必须被拦截到").isNotNull();
                    List<String> abandonReqKeys = new ArrayList<>();
                    abandonReq.fieldNames().forEachRemaining(abandonReqKeys::add);
                    assertThat(abandonReqKeys).containsExactly(
                            "execution_id",
                            "expected_current",
                            "decision",
                            "expected_missing_fields",
                            "expected_deferred_checks"
                    );
                    assertThat(abandonReq.path("execution_id").asText()).isEqualTo(abandonExecId);
                    assertThat(abandonReq.path("decision").asText()).isEqualTo("放弃");
                    assertThat(abandonReq.path("expected_missing_fields")).hasSize(1);
                    assertThat(abandonReq.path("expected_missing_fields").get(0).asText())
                            .isEqualTo("inst/restrict_abandon_smoke[" + abandonExecId + "]/nature");
                    assertThat(abandonReq.path("expected_deferred_checks")).isEmpty();

                    softAssertSingleVisibleExecToastInViewport(
                            page,
                            soft,
                            "暂缺人工确认放弃 " + abandonExecId,
                            "已放弃暂缺确认，执行 " + abandonExecId + " 已结束（状态：已结束，结局：未完成）。"
                    );
                    assertThat(page.locator("#exec-action-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-guide-box").isVisible()).isFalse();
                    assertThat(page.locator("#exec-missing-confirm-box").isVisible()).isFalse();
                    assertThat(page.locator("#btn-exec-detail-void").isVisible()).isFalse();
                    assertThat(page.locator("#exec-detail-badges").innerText())
                            .contains("已结束")
                            .contains("未完成");

                    Locator abandonedRootNode = page.locator(
                            "#exec-instances-box .exec-inst-node[data-instance-id='" + abandonExecId + "']");
                    assertThat(abandonedRootNode.locator("> .exec-inst-node-head").innerText()).contains("处理中");
                    assertThat(abandonedRootNode.locator("tr[data-field-ident='nature']").innerText())
                            .contains("暂缺")
                            .contains("提供人：法务合规部")
                            .contains("时机：评审会后");

                    tracker.assertHealthy();
                    soft.assertAll();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step64-execution-ending-blocked-missing-confirm", t);
                }
            }
        } finally {
            try {
                resetTypeTablesToBuiltinsOnly();
            } finally {
                if (origDefaultInstanceId != null) {
                    try {
                        httpPostJsonStatus(
                                http, baseUrl, "/api/ai/instances/" + origDefaultInstanceId + "/default", "{}", 200);
                    } catch (Exception ignored) {
                    }
                }
                if (tempInstanceId != null) {
                    try {
                        httpDeleteExpect204(http, baseUrl, "/api/ai/instances/" + tempInstanceId);
                    } catch (Exception ignored) {
                    }
                }
                if (tempProviderId != null) {
                    try {
                        httpDeleteExpect204(http, baseUrl, "/api/ai/providers/" + tempProviderId);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private static ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse handleSmoke64EndingAndConfirmPrompt(
            ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubRequest req
    ) {
        JsonNode in = req.input();
        String mat0 = in.path("materials").path(0).asText("");
        StringBuilder allMatsBuilder = new StringBuilder();
        for (JsonNode m : in.path("materials")) {
            allMatsBuilder.append(m.asText("")).append('\n');
        }
        String allMats = allMatsBuilder.toString();

        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "团队名称" -> {
                        if (allMats.contains("磐石攻坚组")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("value", "磐石攻坚组").put("quote", "磐石攻坚组"));
                        }
                        if (allMats.contains("星陨攻坚组")) {
                            yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                    NF.objectNode().put("found", true).put("value", "星陨攻坚组").put("quote", "星陨攻坚组"));
                        }
                        yield ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                NF.objectNode().put("found", true).put("value", "远航攻坚组").put("quote", "远航攻坚组"));
                    }
                    case "姓名" -> allMats.contains("林晓峰🚀")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "林晓峰").put("quote", "林晓峰🚀"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", false).put("result", "没有"));
                    case "年龄" -> mat0.contains("30岁")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("value", "30").put("quote", "30岁"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", false).put("result", "没有"));
                    case "内容" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode()
                                    .put("found", true)
                                    .put("value", "严禁修改正式库业务数据")
                                    .put("quote", "严禁修改正式库业务数据"));
                    default -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", false).put("result", "没有"));
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "是否会员" -> mat0.contains("正式会员")
                            ? ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", true).put("selected", "是").put("quote", "正式会员"))
                            : ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", false).put("result", "没有"));
                    case "负责人" -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode()
                                    .put("found", true)
                                    .put("selected", selectSmoke59OptionKey(in.path("options"), "林晓峰", 1))
                                    .put("quote", "担任负责人"));
                    default -> ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            NF.objectNode().put("found", false).put("result", "没有"));
                };
            }
            case "推断" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("found", false).put("result", "没有"));
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                if ("成员".equals(fname)) {
                    if (mat0.contains("组员一（担任负责人林晓峰🚀，30岁，正式会员）")) {
                        return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                smoke59ListItemsReply(List.of("组员一（担任负责人林晓峰🚀，30岁，正式会员）")));
                    }
                    if (mat0.contains("组员一（担任负责人但姓名待补，30岁，正式会员）")) {
                        return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                                smoke59ListItemsReply(List.of("组员一（担任负责人但姓名待补，30岁，正式会员）")));
                    }
                    return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of()));
                }
                if ("标签".equals(fname) && mat0.contains("【DUP_TAGS】")) {
                    return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                            smoke59ListItemsReply(List.of("首次研发标记", "二次研发标记")));
                }
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        smoke59ListItemsReply(List.of()));
            }
            case "列全核验" -> {
                String fname = in.path("field").path("name").asText("");
                if ("标签".equals(fname) && in.path("items").size() == 2) {
                    ObjectNode dupOut = NF.objectNode();
                    dupOut.put("complete", true);
                    dupOut.put("has_duplicate", true);
                    ArrayNode groups = NF.arrayNode();
                    ArrayNode g1 = NF.arrayNode();
                    g1.add(1);
                    g1.add(2);
                    groups.add(g1);
                    dupOut.set("duplicate_groups", groups);
                    dupOut.put("reason", "首次与二次研发标记均指代同一研发职能，存在重复");
                    return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(dupOut);
                }
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("complete", true).put("has_duplicate", false).put("reason", "列表项核验通过"));
            }
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "校验通过");
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> {
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(
                        NF.objectNode().put("conclusion", "是").put("reason", "无冲突"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                return ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("smoke64 未知调用种类: " + req.callKind());
        }
    }

    private static JsonNode httpPostJsonStatus(
            HttpClient http,
            String baseUrl,
            String path,
            String body,
            int expectedStatus
    ) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json;charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).as("POST " + path + " -> " + resp.body()).isEqualTo(expectedStatus);
        return resp.body() == null || resp.body().isBlank() ? NF.objectNode() : JSON.readTree(resp.body());
    }

    private static void httpDeleteExpect204(HttpClient http, String baseUrl, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path)).DELETE().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).as("DELETE " + path + " -> " + resp.body()).isEqualTo(204);
    }

    private ImplementationPlan readCurrentImplementationPlan() {
        PlanReader.PlanReadResult planRes = PlanReader.read(progressService.resolveRepoRoot());
        assertThat(planRes).isInstanceOf(PlanReader.PlanReadResult.Ok.class);
        return ((PlanReader.PlanReadResult.Ok) planRes).plan();
    }

    @Test
    @Order(29)
    void stepP3BuildProgressMilestoneDetailsCoverAllStatesNavigationAnd404G5(
            @TempDir Path tempDir) throws Exception {
        String origRepoRoot = progressProperties.getRepoRoot();
        String origCasesDir = workbenchProperties.getCasesDir();
        workbenchService.clearRunResults();
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            try (BrowserContext context = browser.newContext();
                 Page page = context.newPage()) {
                SmokeTracker tracker = new SmokeTracker(page, baseUrl);
                try {
                    // 1. 初次加载直达 #progress/milestone-6（已过里程碑 + 完整归档核验报告）
                    tracker.setContext("里程碑直达 #progress/milestone-6", "document");
                    page.navigate(baseUrl + "/index.html#progress/milestone-6");
                    tracker.waitForSettled();
                    tracker.assertHealthy();

                    assertThat(isElementActive(page, "header .tab-nav button[data-tab='progress']")).isTrue();
                    assertThat(page.locator("#tab-progress").isVisible()).isTrue();
                    assertThat(page.locator("#prog-milestone-view").isVisible()).isTrue();
                    assertThat(page.locator("#prog-overview-view").isVisible()).isFalse();
                    assertThat(page.locator("#prog-detail-view").isVisible()).isFalse();
                    assertThat(page.locator("#prog-step-not-found-panel").isVisible()).isFalse();
                    assertThat(page.locator("#prog-milestone-not-found-panel").isVisible()).isFalse();
                    assertThat(page.locator("#prog-source-error-panel").isVisible()).isFalse();

                    assertThat(page.locator("#prog-milestone-title").innerText().trim())
                            .isEqualTo("阶段 6：异常修补与人工交互 · 里程碑详情");
                    assertThat(page.locator("#prog-milestone-badges").innerText())
                            .contains("已完成")
                            .contains("已过里程碑")
                            .contains("完成步数 5 / 5")
                            .contains("未运行 · 0/260");
                    assertThat(page.locator("#prog-milestone-goal-box").innerText())
                            .contains("在页面上回答问题，执行走到“完成”");
                    assertThat(page.locator("#prog-milestone-achievements-table tbody tr").count()).isEqualTo(5);
                    assertThat(page.locator("#prog-milestone-report-box").innerText())
                            .contains("已归档核验报告")
                            .contains("docs/milestones/stage-6.md")
                            .contains("REQ-20261231-004")
                            .contains("1. 环境与隔离");

                    // 2. 点击“下一阶段 →”翻页至阶段 7（后续待推进阶段）
                    clickAndSettle(tracker, page.locator("#btn-prog-next-milestone"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/milestone-7");
                    assertThat(page.locator("#prog-milestone-title").innerText().trim())
                            .isEqualTo("阶段 7：动态类型 · 里程碑详情");
                    assertThat(page.locator("#prog-milestone-goal-box").innerText())
                            .contains("样例集中的扩展点和递归样例跑通");
                    assertThat(page.locator("#prog-milestone-achievements-table tbody tr").count()).isEqualTo(6);

                    // 3. 返回总览，从阶段 P 行点击“查看里程碑”并跳往阶段 4 里程碑
                    clickAndSettle(tracker, page.locator("#btn-prog-milestone-back"));
                    assertThat(page.locator("#prog-overview-view").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress");

                    clickAndSettle(tracker, page.locator(
                            "#prog-stages-tbody button[data-action='open-milestone'][data-key='milestone:P']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/milestone-P");
                    assertThat(page.locator("#prog-milestone-badges").innerText()).contains("不设独立门禁");
                    clickAndSettle(tracker, page.locator(
                            "#prog-milestone-report-box button[data-action='open-related-milestone'][data-stage-key='4']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/milestone-4");
                    assertThat(page.locator("#prog-milestone-report-box").innerText())
                            .contains("docs/milestones/stage-4.md");

                    // 4. 从里程碑步骤底账点击 4.1 跳往步骤 B4 详情，返回总览后再看阶段 0（对话评审封板）
                    clickAndSettle(tracker, page.locator(
                            "#prog-milestone-achievements-table button[data-action='open-step-from-milestone'][data-step='4.1']"));
                    assertThat(page.locator("#prog-detail-view").isVisible()).isTrue();
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/4.1");

                    clickAndSettle(tracker, page.locator("#btn-prog-back"));
                    clickAndSettle(tracker, page.locator(
                            "#prog-stages-tbody button[data-action='open-milestone'][data-key='milestone:0']"));
                    assertThat(page.evaluate("() => window.location.hash")).isEqualTo("#progress/milestone-0");
                    assertThat(page.locator("#btn-prog-prev-milestone").isDisabled()).isTrue();
                    assertThat(page.locator("#prog-milestone-badges").innerText())
                            .contains("阶段已完成（对话评审封板）");

                    // 5. 不存在阶段 #progress/milestone-99 -> 404 MILESTONE_STAGE_NOT_FOUND 面板并返回总览
                    try (Page nfMsPage = context.newPage()) {
                        SmokeTracker nfMsTracker = new SmokeTracker(nfMsPage, baseUrl);
                        nfMsTracker.setSuppressNon2xxRecording(true);
                        try {
                            nfMsPage.navigate(baseUrl + "/index.html#progress/milestone-99");
                            nfMsTracker.waitForSettled();
                        } finally {
                            nfMsTracker.setSuppressNon2xxRecording(false);
                        }
                        nfMsTracker.assertHealthy();

                        assertThat(nfMsPage.locator("#global-alert").isVisible()).isFalse();
                        assertThat(nfMsPage.locator("#prog-milestone-not-found-panel").isVisible()).isTrue();
                        assertThat(nfMsPage.locator("#prog-milestone-not-found-msg").innerText().trim())
                                .isEqualTo("计划阶段不存在：99");
                        assertThat(nfMsPage.locator("#prog-milestone-view").isVisible()).isFalse();
                        assertThat(nfMsPage.locator("#prog-overview-view").isVisible()).isFalse();
                        assertThat(nfMsPage.locator("#prog-source-error-panel").isVisible()).isFalse();

                        clickAndSettle(nfMsTracker, nfMsPage.locator("#btn-prog-milestone-not-found-back"));
                        assertThat(nfMsPage.locator("#prog-milestone-not-found-panel").isVisible()).isFalse();
                        assertThat(nfMsPage.locator("#prog-overview-view").isVisible()).isTrue();
                        assertThat(nfMsPage.evaluate("() => window.location.hash")).isEqualTo("#progress");
                        nfMsTracker.assertHealthy();
                    }

                    tracker.assertHealthy();
                } catch (Throwable t) {
                    throw failWithScreenshot(page, tracker, "step-p3-milestone-details-g5", t);
                }
            }
        } finally {
            progressProperties.setRepoRoot(origRepoRoot);
            workbenchProperties.setCasesDir(origCasesDir);
            workbenchService.clearRunResults();
        }
    }

    private static void assertProgressSourceErrorThreeIssuesAndEmptyDynamicDom(Page page) {
        assertThat(page.locator("#global-alert").isVisible())
                .as("核对不通过错误态只渲染在 #tab-progress 内，不污染 #global-alert")
                .isFalse();
        assertThat(page.locator("#prog-source-error-panel").isVisible()).isTrue();
        assertThat(page.locator("#prog-overview-view").isVisible()).isFalse();
        assertThat(page.locator("#prog-detail-view").isVisible()).isFalse();
        assertThat(page.locator("#prog-milestone-view").isVisible()).isFalse();
        assertThat(page.locator("#prog-step-not-found-panel").isVisible()).isFalse();
        assertThat(page.locator("#prog-milestone-not-found-panel").isVisible()).isFalse();

        assertThat(page.locator("#prog-error-headline").innerText().trim())
                .isEqualTo("构建进度与交付说明核对未通过（共 3 处问题）");

        Locator rows = page.locator("#prog-issues-tbody tr");
        assertThat(rows.count()).isEqualTo(3);
        assertThat(rows.nth(0).locator("td").nth(0).innerText().trim()).isEqualTo("docs/delivery/");
        assertThat(rows.nth(0).locator("td").nth(1).innerText().trim()).isEqualTo("R6");
        assertThat(rows.nth(0).locator("td").nth(2).innerText()).contains("link.check");

        assertThat(rows.nth(1).locator("td").nth(0).innerText().trim()).isEqualTo("docs/delivery/0.2.json");
        assertThat(rows.nth(1).locator("td").nth(1).innerText().trim()).isEqualTo("R7");
        assertThat(rows.nth(1).locator("td").nth(2).innerText()).contains("docs/design/non-existent-r7-target.md");

        assertThat(rows.nth(2).locator("td").nth(0).innerText().trim())
                .isEqualTo("server/src/test/resources/lang/TC-LINK.json");
        assertThat(rows.nth(2).locator("td").nth(1).innerText().trim()).isEqualTo("R8");
        assertThat(rows.nth(2).locator("td").nth(2).innerText()).contains("TC-LINK");

        for (String dynamicId : List.of(
                "prog-plan-file",
                "prog-overall-steps",
                "prog-next-step-card",
                "prog-stages-tbody",
                "prog-layers-tbody",
                "prog-b3-stages-container",
                "prog-detail-title",
                "prog-detail-badges",
                "prog-detail-case-summary",
                "prog-run-banner",
                "prog-detail-summary-box",
                "prog-plan-what",
                "prog-plan-acceptance",
                "prog-plan-spec",
                "prog-detail-case-groups-box",
                "prog-b5-features-list",
                "prog-detail-not-included-box",
                "prog-step-not-found-msg",
                "prog-milestone-title",
                "prog-milestone-badges",
                "prog-milestone-goal-box",
                "prog-milestone-achievements-box",
                "prog-milestone-report-box",
                "prog-milestone-not-found-msg"
        )) {
            String html = (String) page.locator("#" + dynamicId).evaluate("el => el.innerHTML");
            assertThat(html)
                    .as("500 错误态下动态容器 #" + dynamicId + " 的 innerHTML 必须被彻底清空")
                    .isEmpty();
        }
    }

    private static void copyProgressRepositorySnapshotForSmoke(
            Path repoRoot,
            Path snapshotDir,
            Set<String> registeredCapabilities
    ) throws IOException {
        Files.createDirectories(snapshotDir);

        List<Path> planFiles = new ArrayList<>();
        try (Stream<Path> docsStream = Files.list(repoRoot.resolve("docs"))) {
            docsStream.forEach(entry -> {
                String name = entry.getFileName().toString();
                if (name.startsWith("implementation-plan-v")
                        && name.endsWith(".md")
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    planFiles.add(entry);
                }
            });
        }
        assertThat(planFiles).hasSize(1);
        copyRegularFileForSmoke(planFiles.get(0), snapshotDir.resolve("docs").resolve(planFiles.get(0).getFileName()));

        Path srcMilestonesDir = repoRoot.resolve("docs/milestones");
        if (Files.isDirectory(srcMilestonesDir, LinkOption.NOFOLLOW_LINKS)) {
            Path dstMilestonesDir = snapshotDir.resolve("docs/milestones");
            Files.createDirectories(dstMilestonesDir);
            try (Stream<Path> msStream = Files.list(srcMilestonesDir)) {
                for (Path entry : msStream.toList()) {
                    if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(entry)) {
                        copyRegularFileForSmoke(entry, dstMilestonesDir.resolve(entry.getFileName()));
                    }
                }
            }
        }

        Path srcDeliveryDir = repoRoot.resolve("docs/delivery");
        Path dstDeliveryDir = snapshotDir.resolve("docs/delivery");
        Files.createDirectories(dstDeliveryDir);
        try (Stream<Path> deliveryStream = Files.list(srcDeliveryDir)) {
            for (Path entry : deliveryStream.toList()) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".json") && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    copyRegularFileForSmoke(entry, dstDeliveryDir.resolve(name));
                }
            }
        }

        DeliveryChecker.CheckReport sourceReport = DeliveryChecker.check(repoRoot, registeredCapabilities);
        assertThat(sourceReport.isValid())
                .withFailMessage(() -> "源仓库 R1–R8 必须通过：" + sourceReport.issues())
                .isTrue();
        for (DeliveryNote note : sourceReport.validNotesByStep().values()) {
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() == DeliveryNote.FeatureKind.DOCUMENT) {
                    for (String relPath : feature.files()) {
                        if (relPath.endsWith("/")) {
                            String stripped = relPath.substring(0, relPath.length() - 1);
                            Files.createDirectories(snapshotDir.resolve(stripped));
                        } else {
                            copyRegularFileForSmoke(repoRoot.resolve(relPath), snapshotDir.resolve(relPath));
                        }
                    }
                }
            }
        }

        copyRegularFileForSmoke(repoRoot.resolve("AGENTS.md"), snapshotDir.resolve("AGENTS.md"));

        Path srcCaseDir = repoRoot.resolve("server/src/test/resources/lang");
        Path dstCaseDir = snapshotDir.resolve("server/src/test/resources/lang");
        Files.createDirectories(dstCaseDir);
        try (Stream<Path> caseStream = Files.list(srcCaseDir)) {
            for (Path entry : caseStream.toList()) {
                String name = entry.getFileName().toString();
                if (name.startsWith("TC-")
                        && name.endsWith(".json")
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    copyRegularFileForSmoke(entry, dstCaseDir.resolve(name));
                }
            }
        }
    }

    private static void copyRegularFileForSmoke(Path srcFile, Path dstFile) throws IOException {
        assertThat(Files.isRegularFile(srcFile, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(srcFile))
                .as("源文件应为非符号链接的普通文件: %s", srcFile)
                .isTrue();
        Files.createDirectories(dstFile.getParent());
        Files.copy(srcFile, dstFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writeMinimalDocumentDeliveryNoteForSmoke(
            Path targetNoteFile,
            String stepId,
            String docRelFile
    ) throws IOException {
        ObjectNode note = JSON.createObjectNode();
        note.put("format", "baton-delivery/1");
        note.put("step", stepId);
        note.put("summary", "受控快照补齐步骤 " + stepId + " 最小合法交付说明");
        note.putArray("case_groups");
        ArrayNode features = note.putArray("features");
        ObjectNode f1 = features.addObject();
        f1.put("id", "F1");
        f1.put("kind", "document");
        f1.put("title", "受控快照最小交付文件");
        f1.put("description", "用于受控快照测试全步骤完成态的最小文档交付项。");
        f1.putArray("files").add(docRelFile);
        note.putArray("not_included");

        Files.writeString(
                targetNoteFile,
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(note) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private static void writeMinimalProgressPageDeliveryNoteForSmoke(Path targetNoteFile) throws IOException {
        ObjectNode note = JSON.createObjectNode();
        note.put("format", "baton-delivery/1");
        note.put("step", "P.3");
        note.put("summary", "受控快照用于测试构建进度自反页面跳转的最小合法交付说明");
        note.putArray("case_groups");
        ArrayNode features = note.putArray("features");
        ObjectNode f1 = features.addObject();
        f1.put("id", "F1");
        f1.put("kind", "page");
        f1.put("title", "构建进度总览与步骤详情页面");
        f1.put("description", "在构建进度页签查看总览与步骤详情并支持回到总览。");
        ObjectNode pageObj = f1.putObject("page");
        pageObj.put("tab", "progress");
        pageObj.put("location", "“构建进度”页签总览与步骤详情");
        ArrayNode tryouts = f1.putArray("tryouts");
        ObjectNode t1 = tryouts.addObject();
        t1.putArray("steps").add("在步骤详情点击去试回到构建进度总览");
        t1.put("look_for", "页面从步骤详情切回构建进度总览视图并刷新");
        t1.put("test", "me.mzj.baton.web.ConsoleSmokeTest#stepP3BuildProgressTryoutJumpsCoverMultiCapabilityCrossPageFilterResetAndLeaveGuardG3");
        note.putArray("not_included");

        Files.writeString(
                targetNoteFile,
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(note) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private static void replaceDocumentFeatureFilesForSmoke(
            Path deliveryNotePath,
            String featureId,
            List<String> newFiles
    ) throws IOException {
        ObjectNode root = (ObjectNode) JSON.readTree(
                Files.readString(deliveryNotePath, StandardCharsets.UTF_8)
        );
        boolean updated = false;
        for (JsonNode featureNode : root.withArray("features")) {
            if (featureId.equals(featureNode.path("id").asText())) {
                ArrayNode filesNode = ((ObjectNode) featureNode).putArray("files");
                newFiles.forEach(filesNode::add);
                updated = true;
                break;
            }
        }
        assertThat(updated).isTrue();
        Files.writeString(
                deliveryNotePath,
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private static void removeFileFromDocumentFeatureForSmoke(
            Path deliveryNotePath,
            String featureId,
            String targetFilePath
    ) throws IOException {
        ObjectNode root = (ObjectNode) JSON.readTree(
                Files.readString(deliveryNotePath, StandardCharsets.UTF_8)
        );
        boolean removed = false;
        for (JsonNode featureNode : root.withArray("features")) {
            if (featureId.equals(featureNode.path("id").asText())) {
                ArrayNode files = (ArrayNode) featureNode.get("files");
                for (int i = 0; i < files.size(); i++) {
                    if (targetFilePath.equals(files.get(i).asText())) {
                        files.remove(i);
                        removed = true;
                        break;
                    }
                }
                break;
            }
        }
        assertThat(removed).isTrue();
        Files.writeString(
                deliveryNotePath,
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8
        );
    }

    @SuppressWarnings("unchecked")
    private static void softAssertSingleVisibleExecToastInViewport(
            Page page,
            SoftAssertions soft,
            String opLabel,
            String expectedText) {
        Map<String, Object> info = (Map<String, Object>) page.evaluate("""
                () => {
                  const list = document.querySelectorAll('#tab-executions .tl-toast-ok');
                  const visible = [];
                  for (const el of list) {
                    if (el.closest('.hidden')) continue;
                    const st = window.getComputedStyle(el);
                    if (st.display === 'none' || st.visibility === 'hidden') continue;
                    const r = el.getBoundingClientRect();
                    if (r.width > 0 && r.height > 0) {
                      visible.push({
                        id: el.id || '',
                        text: (el.innerText || el.textContent || '').trim(),
                        top: r.top,
                        bottom: r.bottom,
                        left: r.left,
                        right: r.right,
                        inViewport: r.top >= 0 && r.bottom <= window.innerHeight && r.left >= 0 && r.right <= window.innerWidth
                      });
                    }
                  }
                  return {
                    count: visible.length,
                    first: visible.length > 0 ? visible[0] : null
                  };
                }
                """);
        int count = ((Number) info.get("count")).intValue();
        soft.assertThat(count)
                .as("[" + opLabel + "] 完成后 #tab-executions 内可见 .tl-toast-ok 应恰有 1 个")
                .isEqualTo(1);
        if (count == 1) {
            Map<String, Object> first = (Map<String, Object>) info.get("first");
            soft.assertThat(first.get("text"))
                    .as("[" + opLabel + "] 完成提示文案应精确匹配")
                    .isEqualTo(expectedText);
            soft.assertThat(first.get("inViewport"))
                    .as("[" + opLabel + "] 完成提示条应整块落在 1440×900 视口内: " + first)
                    .isEqualTo(true);
        }
    }

    private static void importDesignFileWithoutFinalizeViaHttp(HttpClient http, String baseUrl, Path jsonFile)
            throws Exception {
        String rawText = Files.readString(jsonFile, StandardCharsets.UTF_8);
        ObjectNode prevReq = NF.objectNode();
        prevReq.put("text", rawText);
        JsonNode preview = httpPostJson200(http, baseUrl, "/api/type-library/designs/import/preview",
                JSON.writeValueAsString(prevReq));
        assertThat(preview.path("valid").asBoolean()).isTrue();

        ObjectNode confirmReq = NF.objectNode();
        confirmReq.put("text", rawText);
        confirmReq.set("preview", preview);
        httpPostJson200(http, baseUrl, "/api/type-library/designs/import",
                JSON.writeValueAsString(confirmReq));
    }

    @SuppressWarnings("unchecked")
    private static int countVisibleConceptToasts(Page page) {
        Number n = (Number) page.evaluate("""
                () => {
                  const list = document.querySelectorAll('#tab-concepts .tl-toast-ok');
                  let count = 0;
                  for (const el of list) {
                    if (el.closest('.hidden')) continue;
                    const st = window.getComputedStyle(el);
                    if (st.display === 'none' || st.visibility === 'hidden') continue;
                    const r = el.getBoundingClientRect();
                    if (r.width > 0 && r.height > 0) count++;
                  }
                  return count;
                }
                """);
        return n.intValue();
    }

    @SuppressWarnings("unchecked")
    private static void softAssertSingleVisibleConceptToastInViewport(
            Page page,
            SoftAssertions soft,
            String opLabel,
            String expectedText) {
        Map<String, Object> info = (Map<String, Object>) page.evaluate("""
                () => {
                  const list = document.querySelectorAll('#tab-concepts .tl-toast-ok');
                  const visible = [];
                  for (const el of list) {
                    if (el.closest('.hidden')) continue;
                    const st = window.getComputedStyle(el);
                    if (st.display === 'none' || st.visibility === 'hidden') continue;
                    const r = el.getBoundingClientRect();
                    if (r.width > 0 && r.height > 0) {
                      visible.push({
                        id: el.id || '',
                        text: (el.innerText || el.textContent || '').trim(),
                        top: r.top,
                        bottom: r.bottom,
                        left: r.left,
                        right: r.right,
                        inViewport: r.top >= 0 && r.bottom <= window.innerHeight && r.left >= 0 && r.right <= window.innerWidth
                      });
                    }
                  }
                  return {
                    count: visible.length,
                    first: visible.length > 0 ? visible[0] : null
                  };
                }
                """);
        int count = ((Number) info.get("count")).intValue();
        soft.assertThat(count)
                .as("[" + opLabel + "] 完成后 #tab-concepts 内可见 .tl-toast-ok 应恰有 1 个")
                .isEqualTo(1);
        if (count == 1) {
            Map<String, Object> first = (Map<String, Object>) info.get("first");
            soft.assertThat(first.get("text"))
                    .as("[" + opLabel + "] 完成提示文案应精确匹配")
                    .isEqualTo(expectedText);
            soft.assertThat(first.get("inViewport"))
                    .as("[" + opLabel + "] 完成提示条应整块落在 1440×900 视口内: " + first)
                    .isEqualTo(true);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> inspectConceptModalFocus(Page page, String modalId) {
        return (Map<String, Object>) page.evaluate("""
                (mId) => {
                  const backdrop = document.getElementById(mId);
                  const dialog = backdrop ? backdrop.querySelector('.modal') : null;
                  if (!dialog) {
                    return { insideDialog: false, matchesFirst: false, matchesLast: false, activeId: '', activeDesc: 'no-dialog' };
                  }
                  function isStrictlyTabbable(el) {
                    if (!el || el.matches(':disabled') || el.tabIndex < 0) return false;
                    if (el.closest('.hidden')) return false;
                    const closedDetails = el.closest('details:not([open])');
                    if (closedDetails) {
                      const directSummary = closedDetails.querySelector(':scope > summary');
                      if (directSummary !== el) return false;
                    }
                    let cur = el;
                    while (cur && cur !== document.body) {
                      const st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden') return false;
                      cur = cur.parentElement;
                    }
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                  }
                  const candidates = dialog.querySelectorAll(
                    'a[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]'
                  );
                  const tabbable = Array.from(candidates).filter(isStrictlyTabbable);
                  const first = tabbable.length > 0 ? tabbable[0] : null;
                  const last = tabbable.length > 0 ? tabbable[tabbable.length - 1] : null;
                  const active = document.activeElement;
                  function desc(el) {
                    if (!el) return 'null';
                    const idPart = el.id ? ('#' + el.id) : '';
                    const txt = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim().slice(0, 24);
                    return el.tagName.toLowerCase() + idPart + (txt ? '(' + txt + ')' : '');
                  }
                  return {
                    tabbableCount: tabbable.length,
                    insideDialog: Boolean(active && dialog.contains(active)),
                    matchesFirst: Boolean(first && active === first),
                    matchesLast: Boolean(last && active === last),
                    activeId: active && active.id ? active.id : '',
                    activeDesc: desc(active),
                    firstDesc: desc(first),
                    lastDesc: desc(last)
                  };
                }
                """, modalId);
    }

    private static void focusConceptModalBoundary(Page page, String modalId, boolean focusLast) {
        page.evaluate("""
                ([mId, toLast]) => {
                  const dialog = document.querySelector('#' + mId + ' .modal');
                  if (!dialog) return;
                  const candidates = dialog.querySelectorAll(
                    'a[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]'
                  );
                  const tabbable = Array.from(candidates).filter((el) => {
                    if (!el || el.matches(':disabled') || el.tabIndex < 0) return false;
                    if (el.closest('.hidden')) return false;
                    const closedDetails = el.closest('details:not([open])');
                    if (closedDetails && closedDetails.querySelector(':scope > summary') !== el) return false;
                    let cur = el;
                    while (cur && cur !== document.body) {
                      const st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden') return false;
                      cur = cur.parentElement;
                    }
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                  });
                  if (!tabbable.length) return;
                  const target = toLast ? tabbable[tabbable.length - 1] : tabbable[0];
                  target.focus({ preventScroll: true });
                }
                """, List.of(modalId, focusLast));
    }

    private static void softVerifyModalAutoFocusAndTabCycle(Page page, SoftAssertions soft, String modalId) {
        Map<String, Object> init = inspectConceptModalFocus(page, modalId);
        soft.assertThat(init.get("insideDialog"))
                .as("[" + modalId + "] 打开后焦点应自动移入弹窗内部 (实际: " + init.get("activeDesc") + ")")
                .isEqualTo(true);
        soft.assertThat(init.get("matchesFirst"))
                .as("[" + modalId + "] 打开后应聚焦首个可用控件 " + init.get("firstDesc") + " (实际: " + init.get("activeDesc") + ")")
                .isEqualTo(true);

        focusConceptModalBoundary(page, modalId, true);
        page.keyboard().press("Tab");
        Map<String, Object> afterTab = inspectConceptModalFocus(page, modalId);
        soft.assertThat(afterTab.get("insideDialog"))
                .as("[" + modalId + "] 在末项 " + init.get("lastDesc") + " 按 Tab 后焦点不得逃出弹窗 (实际: " + afterTab.get("activeDesc") + ")")
                .isEqualTo(true);
        soft.assertThat(afterTab.get("matchesFirst"))
                .as("[" + modalId + "] 在末项按 Tab 应循环回首项 " + init.get("firstDesc"))
                .isEqualTo(true);

        focusConceptModalBoundary(page, modalId, false);
        page.keyboard().press("Shift+Tab");
        Map<String, Object> afterShiftTab = inspectConceptModalFocus(page, modalId);
        soft.assertThat(afterShiftTab.get("insideDialog"))
                .as("[" + modalId + "] 在首项 " + init.get("firstDesc") + " 按 Shift+Tab 后焦点不得逃出弹窗 (实际: " + afterShiftTab.get("activeDesc") + ")")
                .isEqualTo(true);
        soft.assertThat(afterShiftTab.get("matchesLast"))
                .as("[" + modalId + "] 在首项按 Shift+Tab 应循环至末项 " + init.get("lastDesc"))
                .isEqualTo(true);
    }

    @SuppressWarnings("unchecked")
    private static void softAssertStickyModalLayoutAndScroll(
            Page page,
            SoftAssertions soft,
            String modalId,
            String scrollBodyId,
            String actionsSelector,
            boolean expectOverflow,
            int scrollDeltaPx) {
        Map<String, Object> geo = (Map<String, Object>) page.evaluate("""
                ([mId, bodyId, actSel, delta]) => {
                  const dialog = document.querySelector('#' + mId + ' .modal');
                  const body = document.getElementById(bodyId);
                  const actions = document.querySelector(actSel);
                  const dRect = dialog.getBoundingClientRect();
                  const aRectBefore = actions.getBoundingClientRect();
                  const actionsInViewport =
                    aRectBefore.width > 0 &&
                    aRectBefore.height > 0 &&
                    aRectBefore.top >= 0 &&
                    aRectBefore.bottom <= window.innerHeight &&
                    aRectBefore.top >= dRect.top &&
                    aRectBefore.bottom <= dRect.bottom + 1.5;

                  let bodyScrollHeight = body ? body.scrollHeight : -1;
                  let bodyClientHeight = body ? body.clientHeight : -1;
                  let scrollTopAfter = -1;
                  let topDiff = 0;
                  let bottomDiff = 0;
                  if (body && delta > 0) {
                    body.scrollTop = delta;
                    scrollTopAfter = body.scrollTop;
                    const aRectAfter = actions.getBoundingClientRect();
                    topDiff = Math.abs(aRectAfter.top - aRectBefore.top);
                    bottomDiff = Math.abs(aRectAfter.bottom - aRectBefore.bottom);
                  }
                  return {
                    hasStickyShell: dialog.classList.contains('tl-modal-sticky-shell'),
                    hasBody: Boolean(body),
                    actionsInViewport,
                    actionsBottom: aRectBefore.bottom,
                    dialogBottom: dRect.bottom,
                    viewportHeight: window.innerHeight,
                    bodyScrollHeight,
                    bodyClientHeight,
                    scrollTopAfter,
                    topDiff,
                    bottomDiff
                  };
                }
                """, List.of(modalId, scrollBodyId, actionsSelector, scrollDeltaPx));

        soft.assertThat(geo.get("actionsInViewport"))
                .as("[" + modalId + "] 首屏未滚动时 " + actionsSelector + " 必须固定在弹窗底部且落在 [0, 900] 视口内: " + geo)
                .isEqualTo(true);
        soft.assertThat(geo.get("hasStickyShell"))
                .as("[" + modalId + "] .modal 应挂载 .tl-modal-sticky-shell")
                .isEqualTo(true);
        soft.assertThat(geo.get("hasBody"))
                .as("[" + modalId + "] 应具备独立滚动容器 #" + scrollBodyId)
                .isEqualTo(true);
        if (expectOverflow && Boolean.TRUE.equals(geo.get("hasBody"))) {
            soft.assertThat(((Number) geo.get("bodyScrollHeight")).intValue())
                    .as("[" + modalId + "] #" + scrollBodyId + " 长内容应产生独立纵向滚动溢出: " + geo)
                    .isGreaterThan(((Number) geo.get("bodyClientHeight")).intValue());
            soft.assertThat(((Number) geo.get("scrollTopAfter")).doubleValue())
                    .as("[" + modalId + "] #" + scrollBodyId + " 滚动后 scrollTop 应生效")
                    .isGreaterThan(50.0);
            soft.assertThat(((Number) geo.get("topDiff")).doubleValue())
                    .as("[" + modalId + "] 滚动正文区后底部 .modal-actions 纵坐标必须保持固定不变")
                    .isLessThanOrEqualTo(1.0);
            soft.assertThat(((Number) geo.get("bottomDiff")).doubleValue())
                    .isLessThanOrEqualTo(1.0);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> measureElementViewportGeometry(Page page, String selector) {
        return (Map<String, Object>) page.evaluate("""
                (sel) => {
                  const el = document.querySelector(sel);
                  if (!el) return { exists: false, inViewport: false, text: '' };
                  const st = window.getComputedStyle(el);
                  const hidden = Boolean(el.closest('.hidden')) || st.display === 'none' || st.visibility === 'hidden';
                  const r = el.getBoundingClientRect();
                  const inViewport =
                    !hidden &&
                    r.width > 0 &&
                    r.height > 0 &&
                    r.top >= 0 &&
                    r.bottom <= window.innerHeight &&
                    r.left >= 0 &&
                    r.right <= window.innerWidth;
                  return {
                    exists: true,
                    hidden,
                    inViewport,
                    top: r.top,
                    bottom: r.bottom,
                    viewportHeight: window.innerHeight,
                    text: (el.innerText || el.textContent || '').trim()
                  };
                }
                """, selector);
    }

    private static int countCanonicalLinesByDocRule(String canonicalText) {
        assertThat(canonicalText).isNotNull();
        String normalized = canonicalText.replace("\r\n", "\n");
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            return 0;
        }
        return normalized.split("\n", -1).length;
    }

    @SuppressWarnings("unchecked")
    private static void assertDiffSummaryMatchesDomAndExpected(
            Page page,
            String sceneLabel,
            String verifiedCanonicalText,
            int expectedAdd,
            int expectedDel,
            int expectedNewTotal) {
        int independentCanonicalLines = countCanonicalLinesByDocRule(verifiedCanonicalText);
        assertThat(independentCanonicalLines)
                .as("[" + sceneLabel + "] Java 侧按文档计行规则对 canonical_text 独立计行数")
                .isEqualTo(expectedNewTotal);

        Map<String, Object> domInfo = (Map<String, Object>) page.evaluate("""
                () => {
                  const box = document.getElementById('tl-verify-diff-box');
                  const summaryEl = document.getElementById('tl-verify-diff-summary');
                  return {
                    hasSummary: Boolean(summaryEl),
                    summaryText: summaryEl ? (summaryEl.innerText || summaryEl.textContent || '').trim() : '',
                    boxText: box ? (box.innerText || box.textContent || '').trim() : '',
                    addRows: box ? box.querySelectorAll('.tl-diff-add').length : -1,
                    delRows: box ? box.querySelectorAll('.tl-diff-del').length : -1,
                    newRows: box ? box.querySelectorAll('.tl-diff-line:not(.tl-diff-del)').length : -1
                  };
                }
                """);
        String expectedSummary = "新增 " + expectedAdd + " 行 / 删除 " + expectedDel + " 行 / 新文本共 " + expectedNewTotal + " 行";
        assertThat(domInfo.get("hasSummary"))
                .as("[" + sceneLabel + "] #tl-verify-diff-box 顶部应渲染 #tl-verify-diff-summary (实际: " + domInfo.get("boxText") + ")")
                .isEqualTo(true);
        assertThat(domInfo.get("summaryText"))
                .as("[" + sceneLabel + "] 逐行差异统计摘要文案")
                .isEqualTo(expectedSummary);
        assertThat(((Number) domInfo.get("addRows")).intValue())
                .as("[" + sceneLabel + "] DOM 实际渲染的 .tl-diff-add 行数应与摘要新增行数一致")
                .isEqualTo(expectedAdd);
        assertThat(((Number) domInfo.get("delRows")).intValue())
                .as("[" + sceneLabel + "] DOM 实际渲染的 .tl-diff-del 行数应与摘要删除行数一致")
                .isEqualTo(expectedDel);
        assertThat(((Number) domInfo.get("newRows")).intValue())
                .as("[" + sceneLabel + "] DOM 实际渲染的非删除差异行数应与摘要新文本总行数及 canonical_text 独立计行数一致")
                .isEqualTo(expectedNewTotal)
                .isEqualTo(independentCanonicalLines);
    }

    private static boolean isFormatValidDesignTypeEntry(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        try {
            LibraryInputReader.readDraftEntry(CanonicalJsonPrinter.printJsonNode(node));
            return true;
        } catch (ModelFormatException ex) {
            return false;
        }
    }

    private static void collectValidDesignPackageEntries(JsonNode node, List<ObjectNode> sink) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            if ("设计".equals(node.path("package").asText(null))
                    && node.has("types")
                    && node.get("types").isArray()) {
                for (JsonNode t : node.get("types")) {
                    if (isFormatValidDesignTypeEntry(t)) {
                        sink.add((ObjectNode) t);
                    }
                }
            } else {
                for (Map.Entry<String, JsonNode> field : node.properties()) {
                    String k = field.getKey();
                    JsonNode v = field.getValue();
                    if (("package".equals(k) || "text".equals(k)) && v.isTextual()) {
                        try {
                            TypePackageReader.parseStrictJson(v.textValue());
                            collectValidDesignPackageEntries(JSON.readTree(v.textValue()), sink);
                        } catch (Exception ignored) {
                            // 非合法严格 JSON 的反例输入不收集
                        }
                    } else {
                        collectValidDesignPackageEntries(v, sink);
                    }
                }
            }
        } else if (node.isArray()) {
            for (JsonNode elem : node) {
                collectValidDesignPackageEntries(elem, sink);
            }
        }
    }

    private void verifyIsolatedH2SmokeGuard() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            assertThat(meta.getDatabaseProductName()).isEqualToIgnoringCase("H2");
            assertThat(meta.getURL()).startsWith("jdbc:h2:mem:").contains(ISOLATED_SMOKE_DB);
        }
    }

    private void resetTypeTablesToBuiltinsOnly() throws Exception {
        verifyIsolatedH2SmokeGuard();
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    private static void importAndFinalizeDesignFileViaHttp(HttpClient http, String baseUrl, Path jsonFile)
            throws Exception {
        String rawText = Files.readString(jsonFile, StandardCharsets.UTF_8);
        ObjectNode prevReq = NF.objectNode();
        prevReq.put("text", rawText);
        JsonNode preview = httpPostJson200(http, baseUrl, "/api/type-library/designs/import/preview",
                JSON.writeValueAsString(prevReq));
        assertThat(preview.path("valid").asBoolean()).isTrue();

        ObjectNode confirmReq = NF.objectNode();
        confirmReq.put("text", rawText);
        confirmReq.set("preview", preview);
        httpPostJson200(http, baseUrl, "/api/type-library/designs/import",
                JSON.writeValueAsString(confirmReq));

        ObjectNode finReq = NF.objectNode();
        finReq.put("design", preview.path("design").asText());
        JsonNode finRes = httpPostJson200(http, baseUrl, "/api/type-library/designs/finalize",
                JSON.writeValueAsString(finReq));
        assertThat(finRes.path("finalized").asBoolean()).isTrue();
    }

    private static JsonNode httpGetJson200(HttpClient http, String baseUrl, String pathAndQuery) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery)).GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).as("GET " + pathAndQuery).isEqualTo(200);
        return JSON.readTree(resp.body());
    }

    private static JsonNode httpPostJson200(HttpClient http, String baseUrl, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json;charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).as("POST " + path + " -> " + resp.body()).isEqualTo(200);
        return JSON.readTree(resp.body());
    }

    private static JsonNode httpPutJson200(HttpClient http, String baseUrl, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json;charset=UTF-8")
                .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).as("PUT " + path + " -> " + resp.body()).isEqualTo(200);
        return JSON.readTree(resp.body());
    }

    private static String urlEnc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("docs/design/types/samples.json"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("未找到仓库根目录");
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

    private static void clickAndSettle(SmokeTracker tracker, Locator locator) {
        locator.click();
        tracker.waitForSettled();
        tracker.assertHealthy();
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
                      'data-exec-jump-type', 'data-exec-id',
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
                      || b.getAttribute('data-tl-subtab')
                      || (b.textContent || '').trim();
                    parts.push('nav:' + key + '=' + b.classList.contains('active'));
                  });
                  document.querySelectorAll(
                    '.tab-pane, .subtab-pane, #concept-subtab-list, #concept-subtab-tree, ' +
                    '#concept-list-panel, #concept-detail-panel, #tl-list-panel, #tl-detail-panel, ' +
                    '#tl-designs-list-panel, #tl-design-workspace-panel, #tl-draft-verify-panel, ' +
                    '#tl-section-check, #exec-main-view, #exec-detail-panel, #exec-preview-result-box, ' +
                    '#exec-link-problems-wrap, #exec-prepare-bar, #exec-preview-plan-box, #exec-detail-plan-box, ' +
                    '#exec-missing-confirm-box, #exec-main-toast, #exec-detail-toast, #prog-overview-view, #prog-detail-view, ' +
                    '#prog-step-not-found-panel, #prog-source-error-panel, #prog-run-banner, #wb-cap-origins, ' +
                    '#global-alert, #call-result-box'
                  ).forEach(el => {
                    parts.push('vis:' + (el.id || el.className) + '=' + !el.classList.contains('hidden'));
                  });
                  document.querySelectorAll('details').forEach((d, idx) => {
                    parts.push('det:' + (d.getAttribute('data-log-id') || d.getAttribute('data-stage-key') || idx) + '=' + d.open);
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
        private volatile boolean suppressNon2xxRecording = false;

        SmokeTracker(Page page, String baseUrl) {
            this.page = page;
            page.onDialog(Dialog::dismiss);
            page.onPageError(err -> jsErrors.add(
                    "[" + currentSection + " | " + currentElement + "] Uncaught JS Error: " + err
            ));
            page.onConsoleMessage(msg -> {
                if ("error".equalsIgnoreCase(msg.type())) {
                    String text = msg.text();
                    if (suppressNon2xxRecording
                            && text != null
                            && (text.startsWith("Failed to load resource: the server responded with a status of 4")
                            || text.startsWith("Failed to load resource: the server responded with a status of 5"))) {
                        return;
                    }
                    jsErrors.add(
                            "[" + currentSection + " | " + currentElement + "] console.error: " + text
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
                    if ((status < 200 || status >= 300) && !suppressNon2xxRecording) {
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
            long deadline = System.currentTimeMillis() + 60_000L;
            while (System.currentTimeMillis() < deadline) {
                while (inFlightApiCount.get() > 0 && System.currentTimeMillis() < deadline) {
                    page.waitForTimeout(25);
                }
                int countSnapshot = apiRequestCount.get();
                page.waitForTimeout(40);
                if (inFlightApiCount.get() == 0 && apiRequestCount.get() == countSnapshot) {
                    break;
                }
            }
        }

        void setSuppressNon2xxRecording(boolean suppress) {
            this.suppressNon2xxRecording = suppress;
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
