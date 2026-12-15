# Baton

> **一句话**：Baton 是一个“边设计、边运行”的 AI 协作流程编排与调试平台——让 AI 在**预先定义、可见的流程**里逐个环节干活，在真实运行中核验并打磨流程，从而保证结果质量。

## 目标与能力拆解（问题 → 方案 递归树）

```text
[P0 问题] 直接给 AI 粗略大目标，过程不确定，结果质量无法保证
 └─ [S0 方案] 让 AI 在预先定义、可见的受控流程内，按“自上而下拆解、自下而上构建核验”逐环节完成工作
     │
     ├─ [P1 子问题 · 构造与验证] 这套高质量流程很难一次凭空设计对：设计需 AI 协助，对错需实跑检验
     │   └─ [S1 方案 · Baton 定位] 构建“边设计、边运行”的流程编排面板（流程设计调试平台）
     │       │
     │       ├─ [P1.1 结构与标准] 环节太粗或靠隐式约定仍会失控，跑完也难判断对错
     │       │   └─ [S1.1 方案] 子流程拆解 + 环节显式定义（输入/产出/核验标准），满足“易于处理、易于核验”
     │       │
     │       ├─ [P1.2 执行与动力] 拆解和底层干活需思考能力，但不能绑死单一模型或工具
     │       │   └─ [S1.2 方案] 抽象 AI 交互层：Baton 管流程控制，底层 AI 为可替换的抽象思考引擎
     │       │
     │       ├─ [P1.3 过程与纠偏] 调试时某步不过若每次从头全量重跑，成本太高
     │       │   └─ [S1.3 方案] 精细调试控制：支持单步推进、断点暂停、指定环节局部重跑
     │       │
     │       └─ [P1.4 演化与复用] 流程成熟后若仍需人工步步点、换新目标又要重搭，无法积累复利
     │           └─ [S1.4 方案] 支持从交互调试演进为连续自动流转；分离流程定义与运行实例以沉淀复用
     │
     └─ [P2 子问题 · 目标落地] 有了平台后，如何真正落地并验证最初的 S0 协作理念
         └─ [S2 方案 · 第一条目标流程] 在 Baton 上编排并调试成熟第一条标准工作流：
                                     「问题拆解 → 执行 → 核验 → 迭代更新」（综合运用 S1.1 ~ S1.4）
```

各节点的详细说明与交互式层级浏览见 **[overview.html](./overview.html)**。

## 工程目录结构

```text
baton/
├── bin/                 # 服务运维与自检脚本：start.sh / stop.sh / restart.sh / status.sh / check.sh
├── scripts/             # 协作辅助工具：req-cli.py（需求登记与状态更新 CLI）
├── server/              # Spring Boot 3.5 + JDK 21 后端服务（Maven 工程）
│   └── src/main/resources/db/migration/   # Flyway 版本化建表与初始数据迁移脚本 (V1, V2, V3...)
├── web/                 # 独立前端静态控制台（index.html / styles.css / app.js / type-library*.js / workbench.js / concepts.js）
├── logs/                # 运行态 PID 与日志文件（baton.log / console.log）
├── AGENTS.md            # 人机协作工作原则与交付闭环约定
└── overview.html        # 目标与能力拆解交互式导览页
```

## 环境要求与快速启动

### 1. 前置依赖
- **JDK 21 LTS**（如 Temurin 21）
- **Maven 3.9+**
- **MySQL 8.0+**（本地默认连接 `127.0.0.1:3306/baton`，请提前创建空库 `CREATE DATABASE IF NOT EXISTS baton DEFAULT CHARACTER SET utf8mb4;`；表结构与初始种子数据由 Flyway 在服务启动时按版本迁移脚本自动执行，已执行过的版本不会重复运行）

### 2. 运维脚本（`bin/`）

```bash
# 编译打包并后台启动服务（自动等待 /api/health 就绪）
./bin/start.sh

# 只读查看当前运行状态（PID、监听端口、健康探测、日志文件位置，无副作用）
./bin/status.sh

# 优雅停止服务
./bin/stop.sh

# 一键重启服务（stop + start）
./bin/restart.sh
```

启动成功后访问控制台：**`http://127.0.0.1:8080`**（含「需求管理」、「概念定义（新类型库：类型浏览 / 设计与草稿）」、「AI模型：模型配置 / 模型实例 / 在线试调 / 调用日志」、「验证台」与「旧概念（只读）」）。

### 3. 常用环境变量

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `SERVER_PORT` | `8080` | HTTP 监听端口 |
| `BATON_SERVER_ADDRESS` | `127.0.0.1` | 绑定网卡地址（默认仅本机回环） |
| `BATON_DB_URL` | `jdbc:mysql://127.0.0.1:3306/baton?...` | MySQL JDBC 连接串 |
| `BATON_DB_USERNAME` | `root` | 数据库用户名 |
| `BATON_DB_PASSWORD` | 空 | 数据库密码 |
| `BATON_API_TOKEN` | 空（不启用鉴权） | 可选 `/api/**` 访问令牌（通过 `Authorization: Bearer` 或 `X-Baton-Token` 传递） |
| `BATON_ENCRYPTION_KEY` | 自动管理 `~/.baton/master.key` | 用于通道 API Key 落库加密的主密钥材料 |

### 4. 开发与测试

```bash
# 运行日常后端全量单元与集成测试（使用内存 H2 模拟 MySQL，不污染本地库；默认不跑页面冒烟测试）
mvn -f server/pom.xml test

# 一键串联运行后端全部测试 + Playwright 无头浏览器页面自动冒烟测试（改动 web/ 或接口后提交前必跑）
./bin/check.sh

# 命令行查看或维护需求单
python3 scripts/req-cli.py list
```
