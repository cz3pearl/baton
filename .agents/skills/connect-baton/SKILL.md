---
name: connect-baton
description: 将当前本地运行的 Antigravity 会话连接参数注册到本地 Baton 编排服务（作为 Baton 的众多 AI 提供方插件之一 antigravity-ls），当用户要求“将 Antigravity 接入 Baton”时使用。
---

# 将本地 Antigravity 注册为 Baton 的 AI 提供方

Baton 采用中立的 `AiCapabilityProvider` 插件架构。若希望将当前本地 Antigravity 实例注册并切换为 Baton 的激活提供方（`antigravity-ls`），运行以下命令即可：

```bash
curl -sS -X POST "http://127.0.0.1:8088/api/runtime/config" \
  -H "Content-Type: application/json" \
  -d '{
    "activeProvider": "antigravity-ls",
    "providerId": "antigravity-ls",
    "settings": {
      "lsAddress": "'"$ANTIGRAVITY_LS_ADDRESS"'",
      "csrfToken": "'"$ANTIGRAVITY_CSRF_TOKEN"'",
      "projectId": "'"$ANTIGRAVITY_PROJECT_ID"'"
    }
  }'
```

注册成功后，可调用 `GET http://127.0.0.1:8088/api/runtime/ping?providerId=antigravity-ls` 验证连通性。
