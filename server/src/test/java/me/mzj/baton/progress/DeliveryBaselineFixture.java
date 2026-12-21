package me.mzj.baton.progress;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 方案第 9 章最小基线装置生成器：仅向 JUnit @TempDir 临时目录写入，与真实仓库彻底物理隔离。
 */
public final class DeliveryBaselineFixture {

    public static final Set<String> BASELINE_CAPABILITIES = Set.of(
            "stub.alpha", "stub.shared", "stub.beta"
    );

    public static final List<Class<?>> BASELINE_CONTROLLERS = List.of(
            DeliveryCheckStubs.ApiRoutesStub.class
    );

    private static final String GUIDE_MD = "# 基线指南\n";

    private static final String PLAN_V1_MD = """
            # 基线实施计划（v1）

            ## 三、阶段总览

            基线总览说明。

            ## 四、各阶段步骤

            每一步写明做什么、怎么验收、对应规范哪一节。

            ### 阶段 1：内核（语言基础）

            | 步骤 | 做什么 | 验收 | 规范 |
            |---|---|---|---|
            | 1.0 | 内核用例设计：设计词法与补充用例文件及说明文档 | 覆盖完整 | 一 |
            | 1.1 | 核心能力：实现 alpha 与 shared 两项核心能力 | TC-ALPHA 通过 | 一、1 |
            | 1.2 | 补充能力：实现 beta 能力 | TC-BETA 通过 | 一、2 |
            | 1.3 | 辅助能力并入（已并入 1.1） | 随 1.1 通过 | 一、3 |
            | 1.4 | 扩展能力并入（已并入 1.2） | 随 1.2 通过 | 一、4 |

            ### 阶段 2：界面与接口（后台视图）

            | 步骤 | 做什么 | 验收 | 规范 |
            |---|---|---|---|
            | 2.0 | 阶段 2 用例设计：先行设计尚未实现的 future 用例组 | 覆盖完整 | 二 |
            | 2.1 | 控制台与接口：提供管理页签与查询写入接口 | 冒烟与接口测试通过 | — |
            | 2.2 | 后续待办：尚未开始的后续步骤 | 待实现 | — |

            ## 五、测试设计

            测试说明。
            """;

    private static final String DELIVERY_1_0_JSON = """
            {
              "format": "baton-delivery/1",
              "step": "1.0",
              "summary": "交付基线指南文档、说明目录以及第一阶段的基础用例文件",
              "case_groups": [],
              "features": [
                {
                  "id": "F1",
                  "kind": "document",
                  "title": "指南文档与基础用例文件",
                  "description": "提供基线设计指南、分类说明目录以及供核心能力步骤实现认领的基础用例组文件。",
                  "files": [
                    "docs/guide.md",
                    "docs/notes/",
                    "server/src/test/resources/lang/TC-ALPHA.json"
                  ]
                }
              ],
              "not_included": [
                "不注册核心能力（1.1）"
              ]
            }
            """;

    private static final String DELIVERY_1_1_JSON = """
            {
              "format": "baton-delivery/1",
              "step": "1.1",
              "summary": "实现 alpha 与 shared 两项核心能力并通过 TC-ALPHA 用例组验证",
              "case_groups": ["TC-ALPHA"],
              "features": [
                {
                  "id": "F1",
                  "kind": "capability",
                  "title": "核心解析能力",
                  "description": "对输入文本执行 alpha 解析与 shared 共享校验，输出规范化结构。",
                  "capabilities": ["stub.alpha", "stub.shared"],
                  "tryouts": [
                    {
                      "case": "TC-ALPHA-001",
                      "look_for": "返回 ok 为 true，alpha 字段为规范化标识符"
                    },
                    {
                      "case": "TC-ALPHA-002",
                      "look_for": "shared 能力返回 ok 为 true"
                    }
                  ]
                }
              ],
              "not_included": [
                "不含 beta 补充能力（1.2）"
              ]
            }
            """;

    private static final String DELIVERY_1_2_JSON = """
            {
              "format": "baton-delivery/1",
              "step": "1.2",
              "summary": "实现 beta 补充能力并通过 TC-BETA 用例组验证",
              "case_groups": ["TC-BETA"],
              "features": [
                {
                  "id": "F1",
                  "kind": "capability",
                  "title": "补充校验能力",
                  "description": "对输入执行 beta 补充规则检查。",
                  "capabilities": ["stub.beta"],
                  "tryouts": [
                    {
                      "case": "TC-BETA-001",
                      "look_for": "返回 ok 为 true"
                    }
                  ]
                }
              ],
              "not_included": []
            }
            """;

    private static final String DELIVERY_1_3_JSON = """
            {
              "format": "baton-delivery/1",
              "step": "1.3",
              "summary": "辅助能力已随步骤 1.1 一并实现交付",
              "merged_into": "1.1",
              "case_groups": [],
              "features": [],
              "not_included": []
            }
            """;

    private static final String DELIVERY_1_4_JSON = """
            {
              "format": "baton-delivery/1",
              "step": "1.4",
              "summary": "扩展能力已随步骤 1.2 一并实现交付",
              "merged_into": "1.2",
              "case_groups": [],
              "features": [],
              "not_included": []
            }
            """;

    private static final String DELIVERY_2_0_JSON = """
            {
              "format": "baton-delivery/1",
              "step": "2.0",
              "summary": "先行设计第二阶段尚未实现的 TC-FUTURE 用例文件",
              "case_groups": [],
              "features": [
                {
                  "id": "F1",
                  "kind": "document",
                  "title": "第二阶段先行用例文件",
                  "description": "定义后续步骤待实现的 TC-FUTURE 用例组。",
                  "files": [
                    "server/src/test/resources/lang/TC-FUTURE.json"
                  ]
                }
              ],
              "not_included": [
                "本步不实现 future 能力（2.2）"
              ]
            }
            """;

    private static final String DELIVERY_2_1_JSON = """
            {
              "format": "baton-delivery/1",
              "step": "2.1",
              "summary": "提供后台管理页签与条目读写 HTTP 接口",
              "case_groups": [],
              "features": [
                {
                  "id": "F1",
                  "kind": "page",
                  "title": "条目管理页签",
                  "description": "在顶栏 alpha 页签浏览与筛选条目列表。",
                  "page": {
                    "tab": "alpha-tab",
                    "location": "主面板左侧列表区"
                  },
                  "tryouts": [
                    {
                      "steps": ["切换到 alpha 页签", "查看左侧列表"],
                      "look_for": "列表显示预置条目且无报错提示",
                      "test": "me.mzj.baton.progress.DeliveryCheckStubs$ClassTaggedSmokeStub#smokeOnClass"
                    },
                    {
                      "steps": ["点击筛选框输入关键字"],
                      "look_for": "列表按关键字实时过滤",
                      "test": "me.mzj.baton.progress.DeliveryCheckStubs$InheritedSmokeChildStub#smokeFromParent"
                    },
                    {
                      "steps": ["点击重置按钮"],
                      "look_for": "恢复显示全部条目",
                      "test": "me.mzj.baton.progress.DeliveryCheckStubs$MethodTaggedSmokeStub#smokeOnMethod"
                    }
                  ]
                },
                {
                  "id": "F2",
                  "kind": "api",
                  "title": "条目查询与更新接口",
                  "description": "提供条目列表查询与按标识更新的 REST 接口。",
                  "endpoints": [
                    "GET /api/stub/items",
                    "POST /api/stub/items/{id}"
                  ],
                  "tryouts": [
                    {
                      "test": "me.mzj.baton.progress.DeliveryCheckStubs$ApiPlainStub#verifyItemsEndpoint",
                      "look_for": "GET 返回 200 与条目数组，POST 按路径占位符更新成功"
                    }
                  ]
                }
              ],
              "not_included": [
                "不含步骤 2.2 的待办能力"
              ]
            }
            """;

    private static final String TC_ALPHA_JSON = """
            {
              "format": "baton-cases/1",
              "group": "TC-ALPHA",
              "title": "基线核心用例组",
              "spec_version": "1.0",
              "matrix": [],
              "cases": [
                {
                  "id": "TC-ALPHA-001",
                  "capability": "stub.alpha",
                  "covers": [],
                  "title": "alpha 正例",
                  "input": "ok",
                  "expect": { "ok": true }
                },
                {
                  "id": "TC-ALPHA-002",
                  "capability": "stub.shared",
                  "covers": [],
                  "title": "shared 在 TC-ALPHA 中的正例",
                  "input": "shared-a",
                  "expect": { "ok": true }
                },
                {
                  "id": "TC-ALPHA-003",
                  "capability": "stub.beta",
                  "covers": [],
                  "title": "同组内另一能力 stub.beta 的用例",
                  "input": "beta-in-alpha",
                  "expect": { "ok": true }
                }
              ]
            }
            """;

    private static final String TC_BETA_JSON = """
            {
              "format": "baton-cases/1",
              "group": "TC-BETA",
              "title": "基线补充用例组",
              "spec_version": "1.0",
              "matrix": [],
              "cases": [
                {
                  "id": "TC-BETA-001",
                  "capability": "stub.beta",
                  "covers": [],
                  "title": "beta 正例",
                  "input": "beta-1",
                  "expect": { "ok": true }
                },
                {
                  "id": "TC-BETA-002",
                  "capability": "stub.shared",
                  "covers": [],
                  "title": "另一用例组中同一能力 stub.shared 的用例",
                  "input": "shared-b",
                  "expect": { "ok": true }
                }
              ]
            }
            """;

    private static final String TC_FUTURE_JSON = """
            {
              "format": "baton-cases/1",
              "group": "TC-FUTURE",
              "title": "先行设计尚未实现的用例组",
              "spec_version": "1.0",
              "matrix": [],
              "cases": [
                {
                  "id": "TC-FUTURE-001",
                  "capability": "stub.future",
                  "covers": [],
                  "title": "future 预留正例",
                  "input": "future-1",
                  "expect": { "ok": true }
                }
              ]
            }
            """;

    private static final String INDEX_HTML = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8" />
              <title>Baton 基线测试页</title>
            </head>
            <body>
              <header class="topbar">
                <div class="topbar-left">
                  <h1>Baton 控制台</h1>
                  <nav class="tab-nav">
                    <button type="button" class="tab-btn active" data-tab="alpha-tab">Alpha模块</button>
                    <button type="button" class="tab-btn" data-tab="beta-tab">Beta模块</button>
                  </nav>
                </div>
                <div class="topbar-actions">
                  <button id="btn-refresh" class="btn">刷新</button>
                </div>
              </header>
              <main class="container">
                <nav class="subtab-nav">
                  <button type="button" class="subtab-btn active" data-subtab="sub-only-tab">子页签</button>
                  <button type="button" class="subtab-btn" data-tl-subtab="tl-sub-only">类型子页签</button>
                </nav>
              </main>
            </body>
            </html>
            """;

    private DeliveryBaselineFixture() {
    }

    public static void create(Path tempRepoRoot) throws IOException {
        Objects.requireNonNull(tempRepoRoot, "tempRepoRoot");

        Files.createDirectories(tempRepoRoot.resolve("docs/notes"));
        Files.createDirectories(tempRepoRoot.resolve("docs/delivery"));
        Files.createDirectories(tempRepoRoot.resolve("server/src/test/resources/lang"));
        Files.createDirectories(tempRepoRoot.resolve("web"));

        writeUtf8(tempRepoRoot.resolve("docs/guide.md"), GUIDE_MD);
        writeUtf8(tempRepoRoot.resolve("docs/implementation-plan-v1.md"), PLAN_V1_MD);

        writeUtf8(tempRepoRoot.resolve("docs/delivery/1.0.json"), DELIVERY_1_0_JSON);
        writeUtf8(tempRepoRoot.resolve("docs/delivery/1.1.json"), DELIVERY_1_1_JSON);
        writeUtf8(tempRepoRoot.resolve("docs/delivery/1.2.json"), DELIVERY_1_2_JSON);
        writeUtf8(tempRepoRoot.resolve("docs/delivery/1.3.json"), DELIVERY_1_3_JSON);
        writeUtf8(tempRepoRoot.resolve("docs/delivery/1.4.json"), DELIVERY_1_4_JSON);
        writeUtf8(tempRepoRoot.resolve("docs/delivery/2.0.json"), DELIVERY_2_0_JSON);
        writeUtf8(tempRepoRoot.resolve("docs/delivery/2.1.json"), DELIVERY_2_1_JSON);

        writeUtf8(tempRepoRoot.resolve("server/src/test/resources/lang/TC-ALPHA.json"), TC_ALPHA_JSON);
        writeUtf8(tempRepoRoot.resolve("server/src/test/resources/lang/TC-BETA.json"), TC_BETA_JSON);
        writeUtf8(tempRepoRoot.resolve("server/src/test/resources/lang/TC-FUTURE.json"), TC_FUTURE_JSON);

        writeUtf8(tempRepoRoot.resolve("web/index.html"), INDEX_HTML);
    }

    public static List<ProgressIssue> verifyBaseline(Path tempRepoRoot) {
        return verifyBaseline(tempRepoRoot, BASELINE_CAPABILITIES);
    }

    public static List<ProgressIssue> verifyBaseline(Path tempRepoRoot, Set<String> registeredCapabilities) {
        return DeliveryRepositoryVerifier.verifyWithExplicitControllers(
                tempRepoRoot,
                registeredCapabilities,
                BASELINE_CONTROLLERS,
                DeliveryBaselineFixture.class.getClassLoader()
        );
    }

    private static void writeUtf8(Path target, String content) throws IOException {
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }
}
