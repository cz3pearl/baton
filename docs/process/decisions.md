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
