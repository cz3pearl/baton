-- 1. 初始化 AI 调用通道配置（幂等插入，不覆盖用户后续修改）
INSERT IGNORE INTO ai_provider_config
    (config_key, name, provider_type, base_url, api_key, command_path, timeout_seconds, max_tokens, enabled, description)
VALUES
    ('local-agy', '本机 Antigravity CLI', 'agy-cli', NULL, NULL, 'agy', 180, NULL, 1,
     '复用本机 Antigravity 登录态（自动定位 ~/.gemini/bin/agy），无需配置 API Key，实测直接可用'),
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
