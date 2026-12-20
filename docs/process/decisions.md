# Baton 用户拍板决定记录（`decisions.md`）

本文件持久化记录项目推进过程中由用户作出的流程治理、产品取舍与架构边界决定，作为跨会话与自动推进调用的受控依据。

## 记录格式规范

每条记录必须完整包含以下五项：
- **日期**：`YYYY-MM-DD`
- **事项**：简要概括待拍板事项
- **用户原话**：一字不改引用用户的原始消息全文
- **结论**：逐条写明定下的执行规则
- **影响的文件**：列出受该决定约束或随该决定修订的仓库文件路径（不写死带版本号的规范或计划文件名）

## 阶段里程碑复盘结论索引（单一真源）

- 阶段 2 里程碑复盘 C 部分（共 29 条）的结论以 `docs/milestones/stage-2.md` 第 4 节为唯一真源，不在本文件重复。

---

## DEC-20261216-01：`ops-auto` 自动推进框架外部审查意见的七项拍板决定

- **日期**：`2026-12-16`
- **事项**：对 `ops-auto` 自动推进框架第一阶段外部审查意见中不属于阶段 2 复盘 C 部分的七项治理与实现原则作出决定
- **用户原话**：
  > 合入之前 我认为不需要等我确认，当前系统的构建对我而言 已经无法管控了，我打算将管理防线退到后期产品验收环节；应该添加 规程审查；判定口径写死：只要需要改就判返工 这个没问题；运行方式：我认为在antigravity内置终端跑没问题，因为当前首先需要使得antigravity更可控的完成这项任务；不改全局 agy 设置 这个没问题；agents-hooks（5a2f5a2）：不建议按现状合入 “认不出时一律放行” 这个确实不应该，可能白名单模式是合适的； S7：可选参数是否也必须传参 这个可以维持现状，以后需要再调整；页面体验 11 条，是否单独插一步修正：可以增加2.11页面体验修正；分支落后 main 时怎么办：使用你的建议；agents-hooks 怎么处理：可以按A “不合入，删除分支” 处理；V3 措辞：按你建议的来。
- **结论**：
  1. **合入前不等用户逐步确认（含 `x.0` 步，R8）**：任何计划步骤（包括 `x.0` 测试用例设计步骤）经全套验证与独立审查通过后直接进入合入，不设逐步确认门禁，也不提供 `--approve`；用户的管理把关退到阶段里程碑（`MILESTONE_GATE`）与后期产品验收。
  2. **审查规程增加“用例设计步骤（`x.0`）”专章**：在 `docs/process/review-checklist.md` 中设立“用例设计步骤（`x.0`）”一章，逐项核对覆盖矩阵完整性（`0` 空格且行无遗漏）、`/tmp` 脚本双向规范规则差集、报错期望精确度、参考实现先行与一致性、每条机械规则四维覆盖以及一个用例组只属于一步，与 `VERIFY_SUITE` 中的 casecheck 全量核对共同承担 `x.0` 步把关。
  3. **判定口径：只要需要改就判返工（R12）**：独立审查发现中凡有任何需要修改之处，一律列为 `BLOCKING` 并判 `REVISE`，严禁“判 `PASS` 但附修改建议”；不阻塞本步的非修改类观察列为 `NON_BLOCKING`，由调度脚本汇总到 `<run_dir>/observations.md` 作为里程碑复盘材料。
  4. **自动推进可在 Antigravity 内置终端运行（R11）**：正式运行允许在 Antigravity 内置终端以 `caffeinate -i python3 scripts/auto-pipeline.py --run` 启动；针对客户端重启导致子进程中断的风险，依靠 `start_new_session=True` 启动 `8080` 服务、单实例锁当次 `ps` 核验与残留锁接管、以及中断后先执行 `--status` 再执行 `--resume latest` 的锚点核对机制应对。
  5. **不改全局 `agy` 设置（R10）**：不创建、也不修改全局 `~/.gemini/antigravity-cli/settings.json`；每次无头调用统一通过 `--settings` 传入仓库内的会话权限模板 `scripts/auto_pipeline/settings/agy-autonomous-settings.json`。
  6. **分支落后 `main` 的处理规则（R14）**：不变基、不强推；从最新 `main` 新建分支，按原顺序逐个 `git cherry-pick`，用 `git show <提交> | git patch-id --stable` 逐个核对补丁一致，推送新分支后删除原分支，补丁不同或有冲突即停下；自动推进步骤进行期间若检测到 `origin/main` 前进，框架一律停下交交互会话按此规则处理，不自动重建。
  7. **护栏一律白名单（R17）**：钩子与自动推进框架中的所有判断（护栏、结构化结论解析、状态机转移、队列校验、断点续跑核对）只放行明确认得的合法情况；认不出的、缺字段的、未列出的，一律判停拦下，绝不设默认放行分支（原 `agents-hooks` 分支按不合入并删除分支处理）。
- **影响的文件**：
  - `docs/design/auto-pipeline.md`
  - `docs/process/review-checklist.md`
  - `docs/process/pipeline-queue.json`
  - `docs/process/decisions.md`
  - `scripts/auto-pipeline.py` 及 `scripts/auto_pipeline/**`
  - `.agents/hooks/remind_requirement.py`
  - `AGENTS.md`

---

## DEC-20261216-02：3.0 试运行审查上报的两项规范取舍（Q1、Q2）

- **日期**：`2026-12-16`
- **事项**：3.0 只读试运行中，审查者上报两处规范原文推不出唯一答案的地方（运行目录 `20261216-172237-dryrun-3.0`，`03-review-plan-r1.md` 第四节 Q1、Q2），并问是否写进规范
- **用户原话**（对三个问题的选择，原样引用）：
  - Q1 填写方式（多写括号、用“且”连接时算不算“选择”）：「括号算，且不算（推荐）」
  - Q2 复合字段上自然语言字段校验的判定时机：「进入下层之前判」
  - 是否写进规范：「写进规范（推荐）」
- **结论**：
  1. 五、8“形如 `{本字段} 属于 {集合}` 的字段校验”：整条字段校验就是这一个条件；只多写了括号的也算，与其他条件用“且”“或”“非”组合的不算。
  2. 五、7 用自然语言写的字段校验：值类型或引用的字段，在内容通过类型检查之后判定；复合类型的字段，在定位出处之后（列表在列项通过列全核验之后）、进入下层实例之前，按出处的素材判定。
  3. 以上两条写进规范，规范升为 v9.17。
- **影响的文件**：
  - `AGENTS.md` 第 5 节指定的规范文件（五、7、五、8 及版本说明）
  - `docs/process/decisions.md`

---

## DEC-20261217-01：`x.0` 未注册用例过渡期验证台与自动推进合入双口径核对决定

- **日期**：`2026-12-17`
- **事项**：`3.0`（及后续各阶段 `x.0` 用例设计步）仅新增用例文件而不注册 Java 能力，导致全仓 `casecheck` 用例总数大于验证台已注册用例总数（运行目录 `20261217-112424`，`3.0` `GEN_PLAN_PROMPT` 类别 2 上报），拍板产品验证台行为与自动推进框架 `MERGE_STAGE_3`、`--selftest` 的核对口径
- **用户原话**：
  > 我看 停机了 “停机原因 : [类别 2 · ESCALATE_TO_USER] GEN_PLAN_PROMPT 上报需用户裁决: x.0未注册用例合入死锁阻断(需拍板并先改永久受保护框架)：3.0仅新增TC-LINK*/TC-PLAN*(N例)不注册Java能力，合入推送origin/main后MERGE_STAGE_3(merger.py:703,728,746)用casecheck全文件数(1410+N)校验验证台已注册数(1410)必崩MERGE_TREE_CASES_MISMATCH(3.1/3.2及selftest:2212同崩)，且合入后停在MERGE_STAGE_3会因520与975行既禁abandon又禁改main后resume。现于实施前停下，修main后可直接--resume latest。” 请告诉我恢复方案
  >
  > 请按方案A推进
- **结论**：
  1. **产品代码保持不动**：`WorkbenchCaseRepository` 与 `LangCaseTest` 仍严格按 `DefaultCapabilities.registry().registeredCaseGroups()` 加载并运行已实现且已注册的能力用例组，不为尚未实现的 `x.0` 能力引入 `SKIPPED` 状态或虚增界面未实现节点。
  2. **自动推进框架校准为“全仓 `casecheck` 总数 + Java 已注册总数”双口径推导核对**：在 `MERGE_STAGE_3` 与 `--selftest` 第 `[7/10]` 项中，由脚本同时机械推导两个预期值：
     - `derived_casecheck_total`：运行 `casecheck` 全量核对完整命令通过并解析出的全仓 `TC-*.json` 用例总数（负责把关含 `x.0` 新增未注册用例在内的全量用例格式、参考实现一致性与覆盖矩阵 `0` 空格）；
     - `derived_registered_total`：通过 Java 调用 `DefaultCapabilities.registry().registeredCaseGroups()` 取得当前已注册用例组列表，并累加对应 `server/src/test/resources/lang/<group>.json` 中的 `cases` 条数（按白名单校验组名、文件存在性、`group` 字段一致性及跨已注册组用例 `id` 无重复）。
  3. **双口径不变量断言**：强制要求 `0 < derived_registered_total <= derived_casecheck_total`；`GET /api/workbench/tree` 根节点 `totalCases` 必须精确等于 `derived_registered_total`；`POST /api/workbench/run {"nodeId":"root"}` 必须满足 `failedCases == 0` 且 `passedCases == totalCases == derived_registered_total`（当某阶段能力全部注册完毕后，两项数值自然收敛相等）。
- **影响的文件**：
  - `docs/process/decisions.md`
  - `docs/design/auto-pipeline.md`
  - `scripts/auto-pipeline.py`
  - `scripts/auto_pipeline/guards.py`
  - `scripts/auto_pipeline/merger.py`
  - `scripts/auto_pipeline/tests/**`

---

## DEC-20261217-02：步骤 `3.1` 与 `3.3` 跨步建表边界与前置 `state.executions.plan` 契约解耦决定

- **日期**：`2026-12-17`
- **事项**：`3.1` 审查者（运行目录 `20261217-112424`，`GEN_PLAN_PROMPT` 类别 2 上报）指出：`docs/design/db-schema.md` 与 `docs/tests/README.md` 规定 `3.1` 只建 `run_ident` + `run_execution`、`3.3` 才建 `run_plan`，但 `3.0` 中的 `TC-LINK-EXEC-021` 与 `TC-LINK-EXEC-026` 在前置 `state.executions` 中提前携带了 `plan`，且原契约无条件要求 `"已就绪"` / `"执行中"` 态必须带 `plan` 并过 `baton-plan/1` 校验落入 `run_plan`；拍板按步骤建表边界解耦契约与用例
- **用户原话**：
  > 请解决这个问题，然后继续推进【2. 当前步骤与阶段】 (运行目录: /Users/miao/baton-runs/20261217-112424)
  >   • 当前步骤 : 3.1 — 执行记录：单环节的执行与全局标识生成器  (需求单: REQ-20261217-006, 模式: run)
  >   • 运行状态 : HALTED_FOR_USER  |  当前阶段: GEN_PLAN_PROMPT (阶段 1（第一阶段）：审查者生成方案调研提示词)
  >   • 轮次计数 : 方案修订 0/2 轮  |  代码修正 0/2 轮  |  基线 main: 3857971f21fa
  >   • 停机原因 : [类别 2 · ESCALATE_TO_USER] GEN_PLAN_PROMPT 上报需用户裁决: 3.1与3.3跨步库表/用例契约冲突(需拍板)：README三、7(一)与db-schema规定3.1只建run_ident+run_execution、3.3才建run_plan，但受保护TC-LINK-EXEC-021/026预置了state.executions[*].plan，且README第381/444/451行要求过baton-plan/1全层校验并读写run_plan(026测保留计划V9)。请拍板：A)3.1不建run_plan，过渡期不落表/导出plan、3.3接通；B)在main微调3.0用例/README拆开；C)授权3.1提前建run_plan。
  >
  > 对澄清选项的选择（原样引用）：「(Recommended) 方案 B：按步骤边界微调 3.0（将 state.executions.plan 改为已就绪/执行中态下可选，移除 TC-LINK-EXEC-021/026 中的预置 plan；3.1 严守只建 run_ident+run_execution，run_plan 与计划保留 V9 统一归 3.3 的 TC-PLAN-024 真表验证）」
- **结论**：
  1. **严守步骤建表边界**：`3.1` 只建 `run_ident` 与 `run_execution` 表，不提前创建 `run_plan` 表，也不提前实现 `3.3` 的 `baton-plan/1` 结构校验器；`run_plan` 表、`baton-plan/1` 计划生成与结构校验统一在 `3.3` 实现。
  2. **按步骤能力解耦前置 `state.executions[*].plan` 契约**：
     - `status == "已创建"` 时一律禁止携带 `plan`；
     - 在 `3.3` 能力（`link.prepare_execution`、`link.get_plan`）下，当 `status` 为 `"已就绪"` 或 `"执行中"` 时 `plan` 仍为必填（`"已结束"` 时可选）；
     - 在 `3.1`、`3.2` 能力（`link.allocate_id`、`link.create_execution`、`link.get_execution`、`link.void_execution`、`link.check`）下，当 `status` 为 `"已就绪"`、`"执行中"`、`"已结束"` 时 `plan` 均为可选。`3.1`、`3.2` 尚未创建 `run_plan` 表，`TC-LINK-EXEC` 与 `TC-LINK` 全部用例不携带 `plan`，Java 状态预置器在 `3.1`、`3.2` 直接拒绝携带 `plan` 的预置状态；`3.3` 建出 `run_plan` 表后，凡给出 `plan` 的预置记录须通过 `baton-plan/1` 全层结构校验并存入 `run_plan.plan_json`，未给出 `plan` 的预置记录不写 `run_plan` 行，`export_state()` 严格仅在 `run_plan` 存在对应行时输出 `plan` 键。
  3. **用例职责归位**：移除 `TC-LINK-EXEC-021` 与 `TC-LINK-EXEC-026` 中提前预置的 `plan` 字段（`TC-LINK-EXEC-021` 纯粹验证读取 `"已就绪"` / `"执行中"` 执行摘要，`TC-LINK-EXEC-026` 纯粹验证作废执行并记录 `superseded_by`）；作废执行后原计划快照保留不变（`V9`）统一归属 `3.3`，由 `TC-PLAN-024` 及 `3.3` 的 `prepare_execution -> void_execution -> get_plan` 串联测试在真实 `run_plan` 表上验证。
- **影响的文件**：
  - `docs/process/decisions.md`
  - `docs/tests/README.md`
  - `docs/tests/tools/reference_link.py`
  - `server/src/test/resources/lang/TC-LINK-EXEC.json`

---

## DEC-20261218-01：步骤 `3.4`「页面：查看执行计划」导航入口与业务功能接口范围决定

- **日期**：`2026-12-18`
- **事项**：`3.4` 审查者（运行目录 `20261217-112424`，`GEN_PLAN_PROMPT` 类别 2 上报）就步骤 `3.4`「页面：查看执行计划」上报两项产品取舍——Q1 页面导航入口位置与验证台展示边界、Q2 页面操作与配套业务 HTTP 接口范围（用于支撑阶段 3 里程碑页面生成执行计划并逐项核对，以及 `V9` 作废保留验证）
- **用户原话**：
  > 处理这个问题 然后继续推进工作  • 当前步骤 : 3.4 — 页面：查看执行计划  (需求单: REQ-20261217-010, 模式: run)
  >   • 运行状态 : HALTED_FOR_USER  |  当前阶段: GEN_PLAN_PROMPT (阶段 1（第一阶段）：审查者生成方案调研提示词)
  >   • 轮次计数 : 方案修订 0/2 轮  |  代码修正 0/2 轮  |  基线 main: b68f1a23ff4f
  >   • 停机原因 : [类别 2 · ESCALATE_TO_USER] GEN_PLAN_PROMPT 上报需用户裁决: 3.4「页面：查看执行计划」需拍板两项产品取舍（答复写入 decisions.md 合入 main 后可直接 --resume latest）：【Q1 入口与验证台】A(推荐)新增顶栏「执行」页签(#executions，5.9/6.2/8.1同页演进)+类型详情跳转，验证台保持通用JSON树；B放「概念定义」第3子页签；C在A或B之外验证台第5层也嵌结构化计划视图。【Q2 操作与HTTP接口范围(3.1-3.3尚无业务接口，里程碑需页面生成核对)】A(推荐)只读预览+带依据确认生成保存(run_execution/run_plan)+列表/原样快照详情+作废执行(验V9)；B同A不含作废；C
  >
  > 对两项澄清选项的选择（原样引用）：
  > - Q1 页面导航入口位置与验证台展示边界：「(Recommended) Q1-A：顶栏新增独立一级「执行」页签（#executions，后续 5.9/6.2/8.1 同页演进）并与类型版本详情双向互跳；验证台保持通用 JSON 结果树」
  > - Q2 页面功能与配套业务 HTTP 接口范围：「(Recommended) Q2-A：只读链接/计划预览 + 带确认依据（防并发 409）生成并保存执行计划 + 执行列表与原样快照 7 项结构化详情 + 作废执行（带 data-danger，便于页面闭环验证 V9）」
- **结论**：
  1. **页面入口与验证台边界（Q1-A）**：
     - 在顶栏新增独立一级业务页签 **`执行`**（位于 `概念定义` 之后、`AI模型` 之前，`button[data-tab="executions"]` → `#tab-executions`，地址 `#executions`），`3.4` 先承载单环节链接预览、执行计划生成保存及已保存执行计划快照查看，后续 `5.9` 执行查看页、`6.2` 引导回答、`8.1` 多环节执行链直接在此页签演进；
     - 在 `概念定义 -> 类型浏览` 的已定稿静态类型版本详情顶栏提供快捷跳转按钮（一键带入该 `def/…@版本` 跳至 `执行` 页签预览执行计划），执行计划快照内的静态类型版本也可点击跳回对应类型版本详情；
     - 验证台（`#tab-workbench`）第 5 层保持现有通用可折叠 JSON 结果树与格式化 JSON，不重复维护第二套执行计划面板。
  2. **业务 HTTP 接口与页面功能范围（Q2-A）**：
     - 服务端新增连接主库的链接与执行计划业务接口，**与 `TypeLibraryService` 共用同一把模块级公平锁全程串行**（防止并发定稿/级联升版导致多语句读取撕裂），同步补齐 `3.4` 对应的接口与页面设计文档（`docs/design/` 下明确用户目标 `G*` 与区块 `B*`，遵守 `docs/process/review-checklist.md` 第六章、第八章、`AGENTS.md` 第 4 节及 `2.11` 已落地的弹窗/提示体验约定）：
       1. **只读链接校验与计划预览**（不写库、不消耗 `run_ident`）：选定已定稿静态类型版本 `def/…@版本` 后，实时执行 `L1`/`L2` 校验并预览推导出的 `baton-plan/1` 执行计划（链接不通过时展示 `L1`/`L2` 问题清单）；
       2. **带预览确认依据生成并保存执行计划（准备执行）**：输入环节标识 `stage`，请求携带预览确认依据快照，在公平锁与同一写事务内重算比对（不一致无条件回滚并返回 `409`），一致则调用 `prepareExecution` 原子写入 `run_ident`、`run_execution`（状态 `"已就绪"`）与 `run_plan`；
       3. **执行记录列表与已保存计划快照详情**：列出库中执行记录（`execution_id` / `root_instance_id`、`stage`、`entry_type`、`status`、`outcome`、`superseded_by`、是否有计划快照、时间），点击记录**从 `run_plan.plan_json` 原样读取**（绝不读时按当前类型库重算，严格落实 `V9`），按规范 `五、3` 全部 7 项内容结构化展示 `baton-plan/1`（静态依赖树、动态类型槽位与 `D2` 预解析传参、按类型展开的依据参数传递方式、`S4` 字段顺序与填写方式、校验判定人与时机、可能递归点、重新生成依赖边）并支持查看原始规范 JSON；
       4. **作废执行（`voidExecution`）**：对未结束的执行提供带 `data-danger` 与当前状态确认依据（并发状态变化回滚报 `409`）的“作废执行”确认弹窗（可选填取代执行标识 `superseded_by`），支持在页面及阶段 3 里程碑走查中闭环验证“执行作废后已保存的执行计划快照仍完整保留可读（`V9`）”；
       5. **明确排除**：业务接口与页面不暴露 `3.1` 内部无计划空 `createExecution` 与独立 `allocateIds`。
- **影响的文件**：
  - `docs/process/decisions.md`
  - `docs/design/`（`3.4` 新增或更新的链接与执行计划接口及页面设计文档）
  - `server/src/main/java/me/mzj/baton/**` 及 `server/src/test/java/me/mzj/baton/**`
  - `web/**`

---

## DEC-20261218-02：构建进度视图（阶段 P）与审查者额度回退的决定

- **日期**：`2026-12-18`
- **事项**：用户要求在构建过程中，能从项目后台看到构建进度、每一步交付的功能，并能逐层、逐单元地人工测试。外部审查（对话）给出方案“每步一份交付说明 + 后台‘构建进度’页签”，并就三处取舍与一项框架现状征求决定
- **用户原话**：
  > 请你重新拉取最新的项目代码，我希望构建过程中，项目的后台也能看到构建的进度，比如 哪个模块构建完成了，这些模块 支持了什么功能，这些功能在后台可以逐层、逐单元 人工测试。请你先为我设计方案，经我确认方案没有问题之后，再为我生成让AI运行的prompt

  对方案的确认：
  > 按推荐，不要改成“额度用完就停下等”

  “按推荐”所指的三处推荐（原样引用）：
  - 页面是否显示流水线的实时状态：「推荐：不显示。只显示已合入、已核对的结果，产品不去读构建工具的运行文件。实时状态还是看 `--status` 和桌面通知。」
  - 什么时候做：「推荐：现在做，插在阶段 4 之前。」
  - P 做完要不要停下等你看：「推荐：不停，自动接着跑 4.0。你随时打开页面看，有问题再提。」

  “额度用完就停下等”所指的问题（原样引用）：「12-17 合入的一项改动规定，审查者 Opus 的额度用完时，自动换成 Gemini Carbon 接着审。这时实施和核验用的是同一个模型，核验就不再独立；决定记录里也没找到对应的决定。要不要改成“额度用完就停下等”，可以和这次一起定。」
- **结论**：
  1. **新增阶段 P（构建进度）**：插在阶段 3 与阶段 4 之间，实施计划随之升版。P.1 定交付说明的格式与核对，并补写 0.1–3.4 的交付说明；P.2 做只读接口；P.3 做“构建进度”页签与验证台反向标注。设计以 `docs/design/build-progress.md` 为准；其第二、三节（格式与核对规则、进度推导）如需改动，按上报流程交用户决定。
  2. **只显示已合入的结果**：页面只显示已合入 `main`、经过核对的结果；不读 `~/baton-runs/` 和推进队列，不显示流水线的实时状态（正在做哪一步、第几轮）。实时状态看 `--status` 和桌面通知。
  3. **现在做**：P.1–P.3 排在 4.0 之前。
  4. **不设门禁**：阶段 P 不设里程碑门禁，P.3 合入后自动继续 4.0；用户随时在页面上验收。
  5. **每一步写交付说明**：
     - 依据：计划第八节第 8 条、`AGENTS.md` 第 5 节与第 6 节第 12 条、审查规程第十三章；
     - 框架核对：自动推进框架在 `VERIFY_SUITE` 机械核对 `docs/delivery/<步骤>.json` 存在，且 `format`、`step` 相符；缺失或不符计为失败项，进入修正轮；
     - 角色分工：拆分实施子目标时，交付说明排在最后一个子目标；核验时逐项核对文字与实际一致。
  6. **审查者额度回退维持现状**：保留 2026-12-17 合入的机制（审查者 Opus 额度耗尽时自动回退 Gemini Carbon），不改为额度耗尽即停下等待。用户是在知悉“回退期间实施与核验由同一模型承担”之后作出的这一决定。
- **影响的文件**：
  - `docs/process/decisions.md`
  - `docs/design/build-progress.md`
  - 实施计划（第四节阶段 P、第六节第 4 小节、第八节第 8 条）
  - `AGENTS.md`
  - `docs/process/review-checklist.md`
  - `docs/process/pipeline-queue.json`
  - `scripts/auto_pipeline/config.py`、`scripts/auto_pipeline/merger.py`、`scripts/auto_pipeline/prompts.py`、`scripts/auto_pipeline/tests/test_pipeline_and_merger.py`
  - `docs/design/auto-pipeline.md`
  - `docs/delivery/**`（P.1 起）
