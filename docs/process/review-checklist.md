# Baton 自动推进独立审查规程（`review-checklist.md`）

> 依据：`AGENTS.md`、当前实施计划（`docs/implementation-plan-v*.md`）、`AGENTS.md` 第 5 节指定的规范文件（`docs/meta-logic-v*.md`）、`docs/design/auto-pipeline.md`、`docs/design/build-progress.md`、`docs/milestones/stage-2.md`、`docs/process/decisions.md`
> 适用角色：自动推进框架中的独立审查者（`claude-opus-5-5-high`），以及人工/外部复核

---

## 第一章：独立核验总则、操作纪律与判定口径

1. **物理隔离与不采信自述原则**：
   - 方案审查在 `.worktrees/review-ro`（检出 `base_main_sha` 的分离头只读工作树）进行；实现核验在 `.worktrees/review-verify`（检出远端真实推送头 `origin/step-<slug>` 的分离头只读工作树）进行。
   - 审查者绝不读取实施工作树 `.worktrees/step-<slug>` 中的本地未推送状态，绝不采信实施者回报中的自述结论；所有关键结论必须以当次真实命令输出与代码全文核查为准。
2. **只读红线与环境守恒**：
   - 严禁修改、新建或删除任何仓库工作树内的文件；严禁执行改变本地分支/标签或远端引用的 Git 命令；编写一次性核对脚本只能在 `/tmp/baton-review-*/` 下进行。
   - 严禁调用 `scripts/req-cli.py`（需求单由调度脚本统一建单与回写）；严禁执行 `./bin/restart.sh`、`./bin/start.sh`、`./bin/stop.sh`（`8080` 服务只由调度脚本启停，审查者只能用 `lsof -nP -iTCP:8080 -sTCP:LISTEN` 只读查看）；严禁向 `8080` 正式服务的任何写接口发请求或对正式库 `baton` 执行写 SQL；严禁调用浏览器或 MCP 工具操作正式服务；禁止使用 `rm -rf`。
   - MySQL 实测一律使用 `baton_check_` 开头的独立临时库，验证结束后必须执行 `DROP DATABASE` 并用 `SHOW DATABASES LIKE 'baton_check_%'` 确认输出为空；若核验中临时启动过非 `8080` 端口的测试实例，退出前必须停止，不得遗留任何 Java 监听进程。
3. **配合 `VERIFY_SUITE` 聚焦深度核查**：
   - 进入 `VERIFY_IMPL` 前，调度脚本已在 `.worktrees/suite-<slug>` 亲自跑通 `./bin/check.sh`、临时库 `@Tag("mysql")` 测试与 casecheck 全量核对（`python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types`）。
   - 审查者须先审阅 `05b-suite-r<r>` 的三份完整日志与 Surefire 汇总行，确认测试覆盖无跳过或异常警告，再将主要精力投入脚本无法替代的深度核查：逐提交/逐行逻辑与边界审查、与 Python 参考实现或 `/tmp` 下独立双算脚本交叉验证、反例证明力核查；必要时可自行重跑任何测试命令。
   - 若本步在 `server/src/main/resources/db/migration/` 下新增了 Flyway 迁移文件，审查者必须在 `baton_check_` 临时库实测迁移并输出准确的 `declared_db_delta`（供调度脚本在合入第 ③ 段核对）。
4. **判定口径（不粉饰太平，R9、R12）**：
   - 结构化输出中的每条发现必须标注 `severity`：
     - `BLOCKING`：任何需要修改代码、测试、文档、配置或提交记录的问题；
     - `NON_BLOCKING`：本步实现完全合格、无需在本步修改，但值得记录供阶段里程碑复盘参考的观察（调度脚本自动汇总至 `<run_dir>/observations.md`）。
   - **只要存在任何需要修改之处，必须列为 `BLOCKING` 并判 `verdict = "REVISE"`；严禁“判 `PASS` 但附修改建议”**。
   - 自洽性红线：`verdict == "PASS"` 时 `BLOCKING` 条数必须为 `0`（且 `needs_spec_change == false`、`needs_product_decision == false`）；`verdict == "REVISE"` 时 `BLOCKING` 条数必须 `>= 1`（且在 `VERIFY_IMPL` 中给出明确的原子修正子目标 `fix_subgoals`；硬性红线由实施模板统一注入，子目标提示词只写本子目标要修改的事，不必重复禁止事项）。违反自洽性会被调度脚本直接判停。
   - **升级用户裁决的硬阻断边界与价值观驱动自主裁决（`verdict = "ESCALATE_USER"`，`DEC-20261229-02`）**：
     - **仅限真硬阻断允许判 `ESCALATE_USER`**：仅当 ① `8080` 正式服务未在线；② `AGENTS.md` 第 5 节指定的规范文件存在自相矛盾或真语义缺漏，**不修改规范文件就无法合法实现**（置 `needs_spec_change = true`）；③ 本步 `allow_paths` 未放行的**既有受保护测试用例（`TC-*.json`）存在与当前规范硬冲突的错误期望**，不改该受保护用例必然导致 `VERIFY_SUITE` 死锁失败（置 `needs_product_decision = true`）时，才判 `ESCALATE_USER`。
     - **非硬阻断设计/产品取舍一律按价值观自主裁决，严禁停机等拍板**：凡不触犯上述硬阻断的设计、接口契约、库表列细节、跨步过渡衔接、错误码命名、页面布局与交互细节等“两种或多种做法都说得通”的取舍，**严禁置 `needs_product_decision = true` 或判 `ESCALATE_USER`**。审查者在 `GEN_PLAN_PROMPT` 阶段必须复核**项目价值观**（规范零章设计原则 1–12 条与第六章 AI 调用原则）与**五项工程核心价值观**（① 可靠：有界终止防活锁/死锁；② 可信：三值认识论保真防静默污染与全子树广播串味；③ 显式状态门卫：非法状态不可表达、共用模块公平锁、禁传测试键、必带确认依据防 `409` 并发覆盖、未实现特性前置整单回滚；④ 确定与正交：机械确定性优先、只传参不共享/最小必要/`ai_cache` 局部性、只重新生成不原地涂改、正交复用既有单一机制；⑤ 可维护：单一真源与同构架构延续），自主选定唯一最优方案直接写入 `plan_prompt_markdown` 并判 `READY`；在 `REVIEW_PLAN`、`GEN_IMPL_PROMPT` 与 `VERIFY_IMPL` 中，方案或实现合规且符合上述价值观即放行，违背规范、`decisions.md` 或上述价值观导致缺陷则直接标 `BLOCKING` 判 `REVISE`。
   - **方案审查全章一次性穷尽核查与复审改动清单阻塞边界（`DEC-20261228-01`）**：
     - 首轮 `REVIEW_PLAN` 必须从第一章范围复述直至最后一章子目标拆分与每步验证命令**一次性审透并报齐全部阻塞项**（含参考实现 `reference_*.py` 逐函数一致性、既有符号/属性 `grep` 实测、交付说明草案 `R1`–`R8` 脚本核对、各子目标中间态测试命令在 `server/pom.xml` 下的真实可运行性），避免前面轮次漏审未改动章节、到后几轮才挤牙膏式暴露；
     - 第 2 轮起用 `diff -u` 对照上一版与本版时：把上一版原本正确的技术内容改错/删掉，或本版有实质性正文技术改动未列入“本版改动清单”的，判 `BLOCKING`；若当前版方案正文技术内容完全正确，仅改动清单自身在追述更早历史版次时的旧文字引述或措辞有细微出入，列为 `NON_BLOCKING`，不为此单独判 `REVISE` 空耗修订轮次。

---

## 第二章：用例设计步骤（`x.0`）专项把关规程

依据用户 2026-12-16 决定，合入前（含 `x.0` 测试用例设计与评审步骤）不再逐步等用户确认。**本章与 `VERIFY_SUITE` 中的 casecheck 全量核对共同构成 `x.0` 步合入前的最后一道防线，以下 6 项必须逐条核实并在审查报告中给出实测证据，缺一不可**：

1. **覆盖矩阵完整性核对（防“漏行假 0 空格”）**：
   - 运行或核验完整命令：
     `python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types`
     确认覆盖矩阵 `0` 空格且末行为“全部通过”。
   - **人工逐行核对矩阵行集合**：casecheck 全量核对通过仅证明“已列出的矩阵行没有空格”；审查者必须打开当前实施计划第五节第 3 条以及 `AGENTS.md` 第 5 节指定的规范文件中本阶段对应的全部章节，逐条核对本阶段每一条产生式、每一种构件、每一类字面量/运算、每一条静态/链接/执行规则、每一种错误码是否都已作为独立行写入 `docs/tests/coverage.md`（若漏列某条规则，矩阵虽显示 `0` 空格，实际仍是漏测，必须判 `REVISE`）。
2. **规范与用例双向可追溯及 `/tmp` 机械差集核对**：
   - 每个用例必须标明所覆盖的规范条目/矩阵格，每条规范规则都能反查到覆盖它的正向与反向用例。
   - **必做机械差集检查**：审查者必须在 `/tmp/baton-review-*/` 下编写一次性 Python 脚本，从规范对应章节机械提取本阶段全部规则编号（如 `L1`–`L3`、`D1`–`D2`、`E1`–`E3`、`G1`–`G4` 等）与 `docs/tests/README.md` 对应小节声明的全部能力名/错误码，同本步新增 `TC-*.json` 用例中的 `covers`、规则编号与期望错误码求双向差集，并将脚本代码与完整运行输出贴入审查报告。任何未解释的非空差集一律判 `REVISE`。
3. **报错类期望的精确度核对**：
   - 报错类用例的 `expect` 必须按照 `docs/tests/README.md` 对应层的报告约定，精确到规则编号（或错误码）以及定义位置（`at` / 目标路径 / 冲突节点）；逐条抽检确认**不多报、不少报、不错位**（尤其防止前置格式错误掩盖真正要测的语义/链接规则错误）。
4. **参考实现先行与逐条一致性核对**：
   - 核查提交历史与 `docs/tests/tools/reference_*.py`：Python 参考实现必须先于用例实现（或同批先行验证），不得在没有参考实现核对的情况下手写期望；
   - 对照规范原文逐行审查新增/修改的 `reference_*.py` 逻辑，确认参考实现本身严格忠于规范而非迁就某种偷懒写法，且 casecheck 全量核对确认全部用例期望与参考实现输出 100% 一致；同时确认对共享 `reference_*.py` 的扩展未破坏任何既有已注册 `TC-*.json` 用例与 Java `mvn test` 的回归兼容性。
5. **每条机械规则的四维覆盖核对**：
   - 逐条检查本阶段每条机械规则是否同时具备四类用例：
     1. **通过样例**（合法输入完整走通，含往返或后状态核对）；
     2. **每种违反方式各一个独立反例**（单点变异，确保只有目标规则触发报错，不被其他规则抢先拦截）；
     3. **边界情形**（空列表、单元素、最大整数/深度边界、同名异域、版本落后态等规范边界）；
     4. **同时违反多条规则的组合情形**（验证多错并存时的收集顺序或检查先后优先级与 `docs/tests/README.md` 约定完全一致）。
6. **用例组与计划步骤的一一归属核对**：
   - 核查新增 `TC-*.json` 的拆分是否遵守当前实施计划第八节第 4 条“一个用例组只属于一步”——同一份 `TC-*.json` 文件内的全部 `capability` 必须在同一步实现注册，严禁把跨多个后续步骤才注册的能力混在同一用例组文件中（否则前一步登记该组后，未注册能力的用例在验证台上会全部算失败）。

---

## 第三章：受保护路径白名单与用例不可篡改纪律（R5）

1. **机械核对受保护路径**：
   - 调度脚本在机械护栏中统一用 `git -c core.quotePath=false diff --name-status -M -z <base_main_sha>..HEAD` 按 NUL 解析（防止非 ASCII 带引号转义路径绕过）；审查者在 `VERIFY_IMPL` 第一步同样必须运行 `git -c core.quotePath=false diff --name-status -M <base_main_sha>..HEAD`（含重命名检查），逐行核对变更文件：
     - **永久不可放行路径**（任何步骤均严禁新增、修改、删除或重命名）：
       - 规范文件：`docs/meta-logic-*.md`
       - 实施计划：`docs/implementation-plan-*.md`
       - 协作约定：`AGENTS.md`
       - 自动推进框架自身：`scripts/auto-pipeline.py`、`scripts/auto_pipeline/**`、`docs/process/**`、`docs/design/auto-pipeline.md`、`.agents/**`
     - **默认受保护路径**（仅当该步骤在 `docs/process/pipeline-queue.json` 中的 `allow_paths` 显式列出时才允许改动）：
       - 用例、回放与语料清单：`server/src/test/resources/lang/TC-*.json`、`server/src/test/resources/lang/*.jsonl`、`server/src/test/resources/lang/*.tsv`
       - 测试核对工具与参考实现：`docs/tests/tools/**`
2. **发现既有用例有误时的唯一合法路径**：
   - 在非 `x.0` 的实施步骤中，实现以已入库用例为唯一验收标准，**严禁为了测试通过而修改任何既有 `TC-*.json` 的输入或期望，也严禁顺手修改 `reference_*.py`**。
   - 若实施者或审查者在实现过程中确有证据表明某个既有受保护用例与规范原文冲突，审查者必须详细列出规范条款与用例编号证据，将结论判为 **`verdict = "ESCALATE_USER"`**，交由用户拍板后再按用例修订与重审流程处理。

---

## 第四章：分层边界与单一真源（同源）核查

1. **`lang.*` 内核纯净性与独立编译验证**：
   - `me.mzj.baton.lang.*` 只允许依赖 JDK 标准库与 Jackson（数据库子包 `lang.db` / `lang.library` 仅可用 JDK `javax.sql.DataSource` / `java.sql.*`，严禁引入 Spring、Spring JDBC、H2 驱动类或 Web 层类型）。
   - 涉及 `lang.*` 改动时，审查者必须确认（或亲自用 `javac` 仅挂载 Jackson 类路径实测）纯内核包无任何越层依赖，且产品代码中不混入整表删除等仅测试可用的危险方法。
2. **唯一能力注册表与同源用例**：
   - 全工程只允许存在一个能力注册表组装入口（`DefaultCapabilities.registry()`）；`mvn test`（`LangCaseTest`）与验证台服务（`WorkbenchService`）必须共用同一注册表与同一批 `server/src/test/resources/lang/TC-*.json` 文件，严禁另建平行注册表或测试专用副本。
3. **单一权威规则实现（严禁平行重写）**：
   - 词法、句法、静态语义（如 S3 依赖图与环检测、S16 动态来源路径解析）、输入格式检查（`LibraryInputReader`）、库表行映射（`TypeLibraryRowMapper`）全局只保留一份实现；新模块或接口/页面辅助逻辑必须复用既有公开只读入口，严禁复制粘贴或另写第二套平行判断逻辑。

---

## 第五章：HTTP 接口、并发串行与错误码字面表核查

1. **模块级公平锁全程串行**：
   - 同一业务模块下的全部查询与写操作接口（如类型库的全部读写接口共用同一把公平锁 `libraryLock`）必须在锁内获取连接、执行全部 SQL、关闭连接后才释放锁，防止多语句组合读取在并发写提交瞬间读到撕裂的半新半旧状态。必须配有高并发交替读写一致性测试。
2. **统一错误体与多余键严格拒绝**：
   - 新模块接口错误响应体固定为 `{"error": "<ERROR_CODE>", "message": "<说明>"}`（仅此两键）；
   - 请求体不是 JSON 对象时统一报 `400 FORMAT_STRUCTURE_INVALID`；含有该接口未声明的多余键（包括测试专用的 `"state"` 键）时统一报 `400 FORMAT_KEY_UNKNOWN`，并有测试逐个写接口断言带 `"state"` 键被拒绝且库状态不变。
3. **错误码到 HTTP 状态码字面表全覆盖**：
   - 控制器对业务错误码的 HTTP 状态码映射必须显式枚举，不得用通配 `default` 吞没未知错误码；测试中必须维护一份与接口设计文档逐项一致的字面状态码映射表，断言“字面表键集合 == 该层可能抛出的全部错误码枚举并集”。

---

## 第六章：破坏性操作“确认依据”防覆盖原则

1. **请求必带确认依据快照**：
   - 凡页面上“用户看清当前内容或预演结果后点击确认才执行”的写操作或破坏性操作（如保存草稿 `expected_text`、删除草稿 `expected_text`、放弃设计 `expected_drafts`、导入确认 `preview`、预演后定稿 `expected` 等），前端每次请求都必须携带用户确认那一刻在屏幕上看到的依据快照。
2. **锁与写事务内重算严格比对**：
   - 服务端必须在模块公平锁与同一写事务内读取当前最新状态（或按同一路径重算预演结果）并与请求携带的依据严格比对；一旦不一致，立即无条件回滚并返回对应的 `409` 错误码（如 `DRAFT_CHANGED`、`DESIGN_CHANGED`、`IMPORT_PREVIEW_STALE`、`FINALIZE_PREVIEW_STALE`），确保数据库状态丝毫不变。
3. **三件套测试核查**：
   - 每个确认类操作必须同时具备：① 依据字段缺键/类型非法/空白等格式校验测试；② 模拟确认后被他人先行修改返回 `409` 且库状态不变的防覆盖测试；③ `ConsoleSmokeTest` 中页面真实发起操作时确实传了非空依据字段的断言。

---

## 第七章：预演与定稿/导入的职责边界及语义核查

1. **预演走真实写库回滚路径（`executeAndRollback`）**：
   - 定稿预演、保存前核验、导入预览必须与正式操作走同一套检查与写库路径并在事务末尾无条件回滚，既能捕获静态规则错误，也能捕获写库阶段才暴露的 `STORAGE_CONFLICT`（如 V2 版本锁定补 `@版本号` 或级联升版后超过列宽），且回滚后业务表数据与行数零变化。
2. **职责分层（每一层只解决本层问题）**：
   - 本设计定稿预演与确认只核对**本设计内各概念**的规范文本、检查通过态与定稿后版本号；下层子结构在各自定义时已核验，不重复展开预演；上层级联由系统按规则自行处理（级联检查不通过的进入级联设计并在定稿结果报告“级联记录”中展示），不属于本设计定稿的 `409` 阻塞比对范围。不预演直接定稿必须走独立二次危险确认。

---

## 第八章：日常页面类步骤核查（按目标与区块核对，不用截图）

1. **三层链路逐项核对（不用截图）**：
   - 日常页面步骤（含新增页面与 `2.11` 页面体验修正步骤）不使用截图验收，按以下三件事逐项核对：
     1. 页面设计文档（如 `docs/design/type-library-pages.md` 或新模块页面设计文档）中的用户目标 `G*` 是否正确合理；
     2. 每个区块 `B*` 服务哪个目标、展示哪些状态与交互、数据来自哪个接口的哪个字段，是否与目标一致且无遗漏；
     3. 前端实现与 `ConsoleSmokeTest` 是否按文档逐个区块、逐条交互状态做了真实 DOM/状态断言，证明实现与方案完全一致。
2. **可测试性与体验细节核查**：
   - 所有新增可点击元素必须是 `button`、`a`、`select` 或带 `data-clickable` 属性，危险操作必带 `data-danger`（`AGENTS.md` 第 4 节）；
   - 页面提示措辞准确无误导（如草稿静态检查注明不含定稿时才发现的列宽等存储问题）；静态资源更新时同步刷新 `web/index.html` 中的 `?v=` 版本串。

---

## 第九章：里程碑页面走查做法（阶段里程碑专用）

根据阶段 2 里程碑复盘（`docs/milestones/stage-2.md` 第 4.4 节第 8 条）定下的结论，当推进停在 `MILESTONE_GATE` 由交互会话执行真实浏览器页面走查时，必须严格遵守以下四条硬规矩：

1. **临时库演示实例物理隔离**：
   - 页面走查**只能在连接 `baton_check_` 临时库的独立演示实例**（非 `8080` 端口）上进行，绝不打开、访问或操作 `8080` 正式服务（正式库定稿版本永久保留不可删除）。
   - 浏览器驱动固定使用 `baton-demo-browser` MCP 服务器：Playwright 视觉模式，固定视口 `1440×900`，网络层只放行演示实例端口。
2. **工具白名单（纯视觉交互，禁读内部结构）**：
   - 全程只允许使用：截图（`browser_take_screenshot`）、坐标点击（`browser_mouse_click_xy`）、滚轮滚动（`browser_mouse_wheel`）、按键与文本输入（`browser_press_key`、`browser_type`）、页面导航与文件上传（`browser_navigate`、`browser_file_upload`），以及下方第 4 条规定的原生下拉框唯一例外工具 `browser_select_option`。
   - **全程严禁**：脚本求值（`browser_evaluate` / `evaluate_script`）、读取控制台日志、读取网络请求面板、按无障碍引用点击普通按钮或链接（`browser_click`）。“看见什么”只能以当次截图为准。
3. **写入前顶栏标识与屏幕预期双核对**：
   - 每个写入步骤开始前，必须先看截图顶栏副标题，确认显示为目标临时库演示实例标识（不符立即停下）；
   - 点击任何确认写入/破坏性按钮（创建设计、确认建立底稿、确认保存、确认导入、确认定稿、放弃设计、标为不再推荐等）之前，必须先凭截图逐项核对该步操作单列出的全部屏幕预期，有任何不符立即停下回报，不得先点下去。
4. **原生下拉框（`<select>`）唯一例外规程**：
   - 原生下拉框展开后的菜单由操作系统绘制，页面键盘事件无法送入，允许按固定四步例外操作：① 先凭当前截图在走查记录中写明“根据截图，要选择的下拉框是：`<标签文字>`，要选的值是：`<目标值>`”；② 调用一次 `browser_snapshot` 仅用于获取该下拉框引用（不得借机读取页面其他隐藏信息或用于点击其他控件）；③ 调用 `browser_select_option` 选择该值；④ 立即调用 `browser_take_screenshot` 截图确认下拉框已显示所选值。

---

## 第十章：测试有效性、证明力与反例测试核查

1. **测试必须真正证明声明的命题**：
   - 逐个阅读新增测试的断言：不能只测“返回 200”或“不抛异常”，必须断言写后读回的内容、失败回滚后的整库前后状态一致、H2 与真实临时 MySQL 两侧对数据库约束错误的识别一致、主数据源缺失时启动直接失败而不回退到嵌入式 H2。
2. **反例测试（Negative / Mutation Proof）必查**：
   - 对每一项校验规则、后状态比对器、防覆盖锁、页面区块核对器，审查者必须确认存在对应的**反例测试**（喂入篡改后的脏数据、越界值、未知枚举、未授权路径或并发冲突，断言防线确实拦截并报出精确错误码，杜绝永真空断言）。审查者宜在 `/tmp/baton-review-*/` 构造额外刁钻反例验证实现无漏网边界。

---

## 第十一章：既有回放资产、casecheck 全量核对与验证台同源回归

1. **历史回放资产零退化**：
   - `server/src/test/resources/lang/` 下的既有随机回放文件（`library-ops-replay.jsonl`、`library-ops-replay-cascade-failed.jsonl`、`library-io-replay.jsonl`）与存储语料预期清单（`db-corpus-expected.tsv`）在未获 `allow_paths` 授权的步骤中必须逐字节零改动，且 `LibraryReplayTest` 全量通过。
2. **casecheck 全量核对与验证台一致**：
   - 完整命令 `python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types` 必须退出码 `0` 且输出“全部通过”；
   - 本步新增能力必须注册到验证台对应层级，关联对应 `TC-*.json` 用例组，在验证台上运行全部通过且计数与 `mvn test` 完全一致。

---

## 第十二章：提交粒度、分支卫生、范围纯粹性与回报真实性核查

1. **原子提交粒度与分支卫生**：
   - 逐个核查 `git log -p <base_main_sha>..HEAD`：每个提交必须且只能对应一个原子子目标（如文档/用例与 Java 产品实现分属独立提交，每轮审查修正作为新提交追加），提交说明清晰并带当前步骤号；
   - 无合并无关子目标、无改写已推送历史、无计划外延伸功能或未授权界面渲染、无残留临时文件/`__pycache__`/日志/凭据。
2. **回报真实性与固定章节核查**：
   - 实施者回报中的所有文件名、提交哈希、进程号、测试总数、覆盖格数、表行数必须与审查者实测输出逐字吻合（发现凭记忆编造文件名或数字，直接列为 `BLOCKING` 判 `REVISE`）；
   - 进程存活判断必须依据当次 `ps` 或 `lsof` 输出，不得读取 `.pid` 文件；
   - 回报末尾必须包含“与方案不一致之处”（第一阶段方案为“与提示不一致之处”）专节；若实际代码与获批方案存在任何差异却隐瞒写“无”，直接列为 `BLOCKING` 判 `REVISE`。

---

## 第十三章：交付说明核查（`docs/delivery/<步骤>.json`）

1. **存在与机械核对**：
   - 本步交付说明已提交；`VERIFY_SUITE` 第 4 项（文件存在且 `format`、`step` 相符）通过；P.1a 合入之后，`mvn test` 中 T5 的反例测试全部通过；P.1b 合入之后，`mvn test` 中的 T1–T5（见 `docs/design/build-progress.md` 第三节，T1 即对真实仓库跑 R1–R8）全部通过。
   - **跨子目标 `R6` 中间态标准验证口径（`DEC-20261228-01`）**：按规定交付说明排在最后一个子目标；若前面子目标已向 `DefaultCapabilities` 注册新能力，在最后一个子目标提交 `docs/delivery/<步骤>.json` 前，真实仓库 `R6` 尚未闭环，默认 `mvn -f server/pom.xml test` 中的 `RealRepositoryDeliveryTest` **与** `ProgressControllerTests` 都会暂时失败。方案与实施在中间子目标显式采用 `mvn -f server/pom.xml test -Dtest='!RealRepositoryDeliveryTest,!ProgressControllerTests'` 验证其余测试全绿（或将 `DefaultCapabilities` 注册挂载与交付说明同放最后子目标）、并在最后子目标跑完整无过滤 `mvn -f server/pom.xml test`，即为标准合规做法。
2. **文字与实际一致**：
   - 逐条核对 `summary`、每个功能的 `description` 与每条试验的 `look_for`：能力类对照所指用例的输入与期望；页面类按操作步骤对照页面实现与冒烟测试断言；接口类对照接口实现与所指测试。凡有不符、夸大，或写了本步没有实现的内容，一律列为 `BLOCKING`。
3. **覆盖完整**：
   - 本步新增的每个能力、页面区块和接口，都出现在交付说明的功能中；本步实现的用例组都写在 `case_groups` 中；能力类试验尽量各有一条典型通过、典型报错与边界情况。
4. **不做的事与计划行一致**：
   - `not_included` 与计划行对应：没有把本步实际做了的写成不做，也没有遗漏容易被误以为属于本步的事。
5. **受影响的旧说明已同步**：
   - 本步若改变了已有功能的试法（能力、用例或测试方法改名，页面位置变动），受影响步骤的交付说明已在本步一并更新。
