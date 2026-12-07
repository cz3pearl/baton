-- 1. 初始化 AI 调用通道配置（幂等插入，不覆盖用户后续修改）
INSERT IGNORE INTO ai_provider_config
    (config_key, name, provider_type, base_url, api_key, command_path, timeout_seconds, max_tokens, enabled, description)
VALUES
    ('local-agy', '本机 Antigravity CLI', 'agy-cli', NULL, NULL, 'agy', 180, NULL, 1,
     '复用本机 Antigravity 登录态（自动定位 ~/.gemini/bin/agy），无需配置 API Key，实测直接可用'),
    ('local-gemini-cli', '本机 Google Gemini CLI', 'gemini-cli', NULL, NULL, 'gemini', 180, NULL, 1,
     '直接调用本机 Google 官方 gemini 命令行无头模式（不经过 Antigravity；需本机安装 @google/gemini-cli 并完成登录鉴权）'),
    ('local-claude-cli', '本机 Claude Code CLI', 'claude-cli', NULL, NULL, 'claude', 180, NULL, 1,
     '调用本机已安装的 claude 命令行无头单轮模式（需本机已完成 claude 登录鉴权）'),
    ('gemini-http', 'Google Gemini 4 HTTP 接口', 'gemini', 'https://generativelanguage.googleapis.com', NULL, NULL, 120, NULL, 0,
     '对接新版 /v1beta/interactions 接口；填入 Gemini API Key 并启用通道后即可调用'),
    ('openai-http', 'OpenAI ChatGPT HTTP 接口', 'openai', 'https://api.openai.com', NULL, NULL, 120, NULL, 0,
     '对接标准 /v1/chat/completions 协议（支持官方或兼容网关地址）；填入 API Key 并启用通道后即可调用'),
    ('anthropic-http', 'Anthropic Claude HTTP 接口', 'anthropic', 'https://api.anthropic.com', NULL, NULL, 120, 4096, 0,
     '对接标准 /v1/messages 协议；填入 Anthropic API Key 并启用通道后即可调用'),
    ('local-codex-cli', '本机 OpenAI Codex CLI', 'codex-cli', NULL, NULL, 'codex', 180, NULL, 0,
     '调用本机 codex exec 无头只读模式；本机安装 codex 命令并启用通道后即可调用');

-- 2. 初始化模型调用实例（幂等插入）
INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'agy-gemini-4-carbon-high', 'Gemini 4 Carbon (High · 本机 AGY)', p.id, 'gemini-4-carbon-high', 1, 1,
       '深度长程推理旗舰模型（高推理档位，系统默认实例，本机实测直接可用）'
FROM ai_provider_config p WHERE p.config_key = 'local-agy';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'agy-gemini-4-carbon-medium', 'Gemini 4 Carbon (Medium · 本机 AGY)', p.id, 'gemini-4-carbon-medium', 0, 1,
       '兼顾推理深度与响应速度的均衡档位（本机直接可用）'
FROM ai_provider_config p WHERE p.config_key = 'local-agy';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'agy-gemini-4-neon-high', 'Gemini 4 Neon (High · 本机 AGY)', p.id, 'gemini-4-neon-high', 0, 1,
       '面向复杂编码与工程分析的高性能模型（本机直接可用）'
FROM ai_provider_config p WHERE p.config_key = 'local-agy';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'agy-gemini-4-hydrogen-high', 'Gemini 4 Hydrogen (High · 本机 AGY)', p.id, 'gemini-4-hydrogen-high', 0, 1,
       '面向快速执行与高频交互的极速模型（本机直接可用）'
FROM ai_provider_config p WHERE p.config_key = 'local-agy';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'agy-claude-sonnet-5-5-high', 'Claude Sonnet 5.5 (High · 本机 AGY)', p.id, 'claude-sonnet-5-5-high', 0, 1,
       '通过本机 AGY 通道调用的 Claude Sonnet 5.5 高推理档位实例（本机直接可用）'
FROM ai_provider_config p WHERE p.config_key = 'local-agy';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'agy-claude-opus-5-5-high', 'Claude Opus 5.5 (High · 本机 AGY)', p.id, 'claude-opus-5-5-high', 0, 1,
       '通过本机 AGY 通道调用的 Claude Opus 5.5 旗舰推理实例（本机直接可用）'
FROM ai_provider_config p WHERE p.config_key = 'local-agy';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'claude-cli-sonnet', 'Claude Sonnet (本机 Claude CLI)', p.id, 'sonnet', 0, 1,
       '通过本机 claude -p 无头模式调用最新 Sonnet 模型'
FROM ai_provider_config p WHERE p.config_key = 'local-claude-cli';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'gemini-cli-pro', 'Gemini Pro (本机 Gemini CLI)', p.id, 'pro', 0, 1,
       '通过本机官方 gemini CLI 无头模式直接调用旗舰 Pro 模型（不经过 Antigravity）'
FROM ai_provider_config p WHERE p.config_key = 'local-gemini-cli';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'gemini-cli-flash', 'Gemini Flash (本机 Gemini CLI)', p.id, 'flash', 0, 1,
       '通过本机官方 gemini CLI 无头模式直接调用高速 Flash 模型（不经过 Antigravity）'
FROM ai_provider_config p WHERE p.config_key = 'local-gemini-cli';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'gemini-http-carbon', 'Gemini 4 Carbon (HTTP API)', p.id, 'gemini-4-carbon', 0, 1,
       '通过 Google Gemini Interactions API 直连调用（需先在通道配置中填入 API Key 并启用）'
FROM ai_provider_config p WHERE p.config_key = 'gemini-http';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'openai-http-gpt-4o', 'ChatGPT GPT-4o (HTTP API)', p.id, 'gpt-4o', 0, 1,
       '通过 OpenAI HTTP 接口直连调用（需先在通道配置中填入 API Key 并启用）'
FROM ai_provider_config p WHERE p.config_key = 'openai-http';

INSERT IGNORE INTO ai_model_instance
    (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
SELECT 'anthropic-http-sonnet', 'Claude Sonnet 4 (HTTP API)', p.id, 'claude-sonnet-4-20250514', 0, 1,
       '通过 Anthropic Messages API 直连调用（需先在通道配置中填入 API Key 并启用）'
FROM ai_provider_config p WHERE p.config_key = 'anthropic-http';

-- 3. 初始化项目历史真实需求记录（幂等插入，不覆盖后续变更）
INSERT IGNORE INTO requirement
    (req_code, title, raw_description, clarified_spec, status, source, conversation_id, delivery_note, created_at)
VALUES
    ('REQ-20261204-001',
     '构建基于 JDK 21 与 Spring Boot 的空 Java Web 服务项目',
     '先帮我构建一个空的java项目，目的是提供web服务，用户通过网页端与系统进行交互，AI通过http接口和系统进行交互。 java使用jdk 21 LTS，技术栈可以考虑springboot',
     '建在独立后端子目录 server/（前后端目录分离），采用 Maven 构建，基础包名 me.mzj.baton，附带极简静态首页占位与 /api/health 健康检查接口，并配置项目级 .mvn 公网镜像源。',
     'COMPLETED', 'AI_CHAT', '5179aa1c-0ff7-40fb-a8f6-ea44ee00031c',
     '已完成 server/ Spring Boot 3.5.3 + JDK 21 Web 骨架与通路验证（Commit: 92f2a10）',
     '2026-12-04 22:02:50'),

    ('REQ-20261204-002',
     '封装主流大模型及本机 Gemini 4 Carbon 调用能力',
     '接下来 帮我封装AI调用，支持目前主流的大模型，包含Claude, Gemini, ChatGPT, 很重要一点，要能够本地调用你 也就是Gemini 4 Carbon模型',
     '基于 JDK HttpClient 与虚拟线程轻量自研单轮调用（单个 prompt 字符串 -> 文本结果），同时支持 OpenAI / Anthropic / Gemini 原生 HTTP 协议与 agy / claude / codex 本机 CLI 无头调用，附带调试验证 HTTP 接口。',
     'COMPLETED', 'AI_CHAT', '5179aa1c-0ff7-40fb-a8f6-ea44ee00031c',
     '已完成 6 种通道单轮调用封装与单元/集成测试（Commit: b79581c）',
     '2026-12-04 22:21:29'),

    ('REQ-20261204-003',
     '升级适配本机当前版本 AGY 与最新一代 Gemini 4 接口',
     '请修改 并支持 当前版本的Gemini',
     '两处一并更新：1) 本机 agy-cli 自动定位 ~/.gemini/bin/agy 并适配 gemini-4-carbon-high 等真实档位模型 ID；2) Gemini HTTP 客户端升级至 Gemini 4 与新版 /v1beta/interactions 接口。',
     'COMPLETED', 'AI_CHAT', '5179aa1c-0ff7-40fb-a8f6-ea44ee00031c',
     '已完成 ~/.gemini/bin/agy 自动发现及 Gemini 4 Interactions API 适配（Commit: 7e98d9e）',
     '2026-12-04 22:52:28'),

    ('REQ-20261205-001',
     '在本地 MySQL 建立 baton 库固化模型调用配置与可用实例管理',
     '在本地mysql中， 增加baton库，将当前的这些模型调用需要的配置 放在里面，一并增加可用的调用实例，需要清晰准确。帮助配置模型调用，并管理配置的可用的模型调用实例。',
     '在本地 MySQL 127.0.0.1:3306 创建 baton 库，采用 ai_provider_config + ai_model_instance 两表解耦结构，基于 Spring JdbcClient 提供管理接口，并在独立 web/ 目录构建轻量配置管理与在线试调网页。',
     'COMPLETED', 'AI_CHAT', '5179aa1c-0ff7-40fb-a8f6-ea44ee00031c',
     '已完成 MySQL baton 库表初始化、管理接口及 web/ 管理页面（Commit: 12c8663）',
     '2026-12-05 08:15:13'),

    ('REQ-20261205-002',
     '构建需求管理能力并将每次需求描述固化至数据库',
     '为我构建一个需求管理能力，每次都将我对你的需求描述记录进去，并固化在数据库中，你先为我设计方案，确认之后再实施',
     '采用 PreInvocation Hook 提醒 + AGENTS.md 语义化登记闭环 + 服务未启动时直写 MySQL 兜底；采用 requirement 单表结构与 /api/requirements 接口；在现有 web/ 顶部增加「需求管理 / 模型调用管理」页签切换；回填本次会话全部 5 条真实需求。',
     'COMPLETED', 'AI_CHAT', '5179aa1c-0ff7-40fb-a8f6-ea44ee00031c',
     '已完成 requirement 库表、REST 接口、web/ 双页签面板及 Hook/CLI 登记闭环',
     '2026-12-05 17:13:12');

-- 4. 初始化概念定义拆解内容（幂等插入，先插概念再插要素）
INSERT IGNORE INTO concept_definition
    (concept_key, name, template)
VALUES
    ('goal', '目标', '{beneficiary}在某{scenario}下产生某种{effect}；在{restriction}和{resource}之内，通过某个{solution}实现，并且能{verdict}是否达成。'),
    ('effect', '作用', '从{current_state}到{expected_state}的可观察变化。');

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 1, 'beneficiary', '受益者', 'DESCRIBED',
       '作用落在其身上的角色', '能指出具体是哪个角色', 'LEAF', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 2, 'scenario', '场景', 'DESCRIBED',
       '作用发生的情境：在什么情况下、做什么事', '能重现', 'SPLIT', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 3, 'effect', '作用', 'LINKED',
       NULL, NULL, NULL,
       (SELECT child.id FROM concept_definition child WHERE child.concept_key = 'effect')
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 4, 'restriction', '限制', 'DESCRIBED',
       '达成过程中不能违反的条件', '每一条都能判断有没有被违反', 'LEAF', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 5, 'resource', '资源', 'DESCRIBED',
       '达成目标可以动用的东西', '还要获取的写明从哪里来', 'LEAF', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 6, 'solution', '方案', 'DESCRIBED',
       '实现作用的做法', '挂在它服务的作用下面', 'DEFERRED', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 7, 'verdict', '判定', 'DESCRIBED',
       '判断某条作用有没有发生的标准', '拿到结果能回答是或否；需要时间才显现的，写明观察时点', 'UNDECIDED', NULL
FROM concept_definition c WHERE c.concept_key = 'goal';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 1, 'current_state', '现状', 'DESCRIBED',
       '变化的起点', '只写事实，不带评价词', 'UNDECIDED', NULL
FROM concept_definition c WHERE c.concept_key = 'effect';

INSERT IGNORE INTO concept_element
    (concept_id, sort_order, element_key, name, kind, description, criterion, termination, child_concept_id)
SELECT c.id, 2, 'expected_state', '期望', 'DESCRIBED',
       '变化的终点', '能度量，衡量方式与现状一致', 'UNDECIDED', NULL
FROM concept_definition c WHERE c.concept_key = 'effect';
