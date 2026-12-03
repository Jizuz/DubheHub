#!/bin/sh
# unify-gateway 生产路由注册（unify-gateway 任务 11）：
# 五组路由 = MCP 工具通道（Nacos discovery）+ SSE 对话 + 取消 + 免鉴权登录/续期直通 + 业务 auth 透传。
# 前置：deploy/docker-compose.yml 环境已启动（apisix:19080/19180, etcd）；
#       控制面已部署且完成一次性注册（6 工具 / 凭证 / agent-token）。
# 环境变量（默认值为本地联调值，生产必须覆盖）：
#   CP_URL          控制面地址（默认 http://host.docker.internal:18081）
#   INTERNAL_TOKEN  控制面内部令牌（/internal/* X-Internal-Token）
#   JWT_SECRET      网关根密钥 K（与 YiBot JWT_SECRET、控制面 AGENT_GW_JWT_SECRET 同源）
#   CRED_ID         MCP 凭证标识（控制面凭证托管 credId，如 cred-mcp-tools-001）
#   RAG_ENGINE_HOST/PORT      RAG 引擎（HolaRAG）地址，默认 host.docker.internal:8080
#   RAG_ENGINE_CRED_ID        RAG 引擎共享凭证标识（控制面凭证托管，如 cred-rag-engine-001）
#   REDIS_HOST/PORT/PASSWORD  限流共享计数 Redis（YiBot 既有 Redis）
set -e
ADMIN=http://127.0.0.1:19180/apisix/admin
KEY=edd1c9f034335f136f87ad84b625c8f1
CP_URL="${CP_URL:-http://host.docker.internal:18081}"
INTERNAL_TOKEN="${INTERNAL_TOKEN:?INTERNAL_TOKEN 必须提供}"
JWT_SECRET="${JWT_SECRET:?JWT_SECRET(根密钥 K) 必须提供}"
CRED_ID="${CRED_ID:-cred-mcp-tools-001}"
# RAG 引擎（HolaRAG）管理面：/rag/api/* 直达引擎，不经 YiBot 中转
# （少一跳 = 少一处身份头丢失的地方；引擎侧鉴权要求共享凭证 + 用户身份头）
RAG_ENGINE_HOST="${RAG_ENGINE_HOST:-host.docker.internal}"
RAG_ENGINE_PORT="${RAG_ENGINE_PORT:-8080}"
RAG_ENGINE_CRED_ID="${RAG_ENGINE_CRED_ID:-cred-rag-engine-001}"
REDIS_HOST="${REDIS_HOST:-host.docker.internal}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_PASSWORD="${REDIS_PASSWORD:-}"
# unify-gateway：CORS 收敛至网关（YiBot 中间件已删除）——预检 OPTIONS 由 cors 插件直接应答
CORS_ALLOW_ORIGINS="${CORS_ALLOW_ORIGINS:-http://localhost:5173,http://127.0.0.1:5173}"
# 浏览器路由（SSE/登录直通/业务 auth）统一挂 cors 插件；MCP 路由为服务间调用不挂
CORS_PLUGIN='"cors": {
      "allow_origins": "'"$CORS_ALLOW_ORIGINS"'",
      "allow_methods": "GET,POST,PUT,DELETE,OPTIONS",
      "allow_headers": "Authorization,Content-Type,X-Request-Id,X-Stream-Id",
      "expose_headers": "X-Trace-Id",
      "max_age": 3600
    },'
YIBOT_UPSTREAM='{"type":"roundrobin","nodes":[{"host":"host.docker.internal","port":8000,"weight":1}],"timeout":{"connect":3,"send":60,"read":300}}'
RAG_ENGINE_UPSTREAM='{"type":"roundrobin","nodes":[{"host":"'"$RAG_ENGINE_HOST"'","port":'"$RAG_ENGINE_PORT"',"weight":1}],"timeout":{"connect":3,"send":60,"read":300}}'
MCP_UPSTREAM='{"type":"roundrobin","discovery_type":"nacos","service_name":"mcp-tool-server","discovery_args":{"namespace_name":"public","group_name":"DEFAULT_GROUP"},"checks":{"active":{"type":"http","http_path":"/actuator/health","healthy":{"interval":5,"successes":2},"unhealthy":{"interval":3,"failures":2}},"passive":{"unhealthy":{"http_failures":3,"tcp_failures":3}}},"timeout":{"connect":3,"send":10,"read":10}}'
REDIS_PART="${REDIS_PASSWORD:+\"password\":\"${REDIS_PASSWORD}\",}"

echo "== R20 MCP 工具通道：mode=mcp + Nacos discovery + 控制面真实链路 =="
curl -s -X PUT "$ADMIN/routes/20" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/mcp/yibot-tools*",
  "plugins": {
    "proxy-rewrite": { "uri": "/gateway/mcp" },
    "agent-gateway": {
      "mode": "mcp",
      "jwt_secret": "'"$JWT_SECRET"'",
      "mcp_id": "mcp-yibot-tools",
      "policy_from_etcd": true,
      "policy_ttl": 30,
      "control_plane_url": "'"$CP_URL"'",
      "internal_token": "'"$INTERNAL_TOKEN"'",
      "cred_id": "'"$CRED_ID"'",
      "backend": "redis",
      "redis_host": "'"$REDIS_HOST"'",
      "redis_port": $REDIS_PORT,
      '"$REDIS_PART"'
      "rate": 60, "burst": 100,
      "default_timeout": 10
    }
  },
  "upstream": '"$MCP_UPSTREAM"'
}'
echo

echo "== R21 SSE 对话：mode=sse → YiBot OpenAI 兼容端点 =="
curl -s -X PUT "$ADMIN/routes/21" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/chat/completions",
  "plugins": {
    '"$CORS_PLUGIN"'
    "agent-gateway": {
      "mode": "sse",
      "jwt_secret": "'"$JWT_SECRET"'",
      "mcp_id": "mcp-sse-yibot",
      "sse_per_user": 2,
      "sse_heartbeat_interval": 15,
      "sse_idle_timeout": 60,
      "sse_total_timeout": 300
    }
  },
  "upstream": '"$YIBOT_UPSTREAM"'
}'
echo

echo "== R22 SSE 取消：mode=sse_cancel =="
curl -s -X PUT "$ADMIN/routes/22" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/chat/cancel*",
  "plugins": {
    '"$CORS_PLUGIN"'
    "agent-gateway": {
      "mode": "sse_cancel",
      "jwt_secret": "'"$JWT_SECRET"'",
      "mcp_id": "mcp-sse-cancel-yibot"
    }
  },
  "upstream": '"$YIBOT_UPSTREAM"'
}'
echo

echo "== R23 登录/续期直通：免鉴权（无 agent-gateway）+ IP 限流 =="
for PAIR in "23:/user/login" "24:/user/token/refresh"; do
  ID="${PAIR%%:*}"; URI="${PAIR#*:}"
  curl -s -X PUT "$ADMIN/routes/$ID" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "'"$URI"'",
  "plugins": {
    '"$CORS_PLUGIN"'
    "limit-count": { "count": 20, "time_window": 60, "key": "remote_addr", "rejected_code": 429 }
  },
  "upstream": '"$YIBOT_UPSTREAM"'
}'
  echo
done

echo "== R25 业务 auth 透传：/user/* /chat/* =="
# 注意：/rag/* 已从本路由移除——YiBot 没有 /rag 处理器，留着只会把知识库请求
# 引到没有该路由的上游（404/502）；知识库管理面一律走 R26（/rag/api/* → RAG 引擎）。
# 若把 /rag/* 留在 R25，它会与 R26 同时命中 /rag/api/*，且先注册者胜出，
# 结果是请求永远到不了引擎（已实测 502：上游 192.168.65.254:8000 连接被拒）。
curl -s -X PUT "$ADMIN/routes/25" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uris": ["/user/*", "/chat/*"],
  "plugins": {
    '"$CORS_PLUGIN"'
    "agent-gateway": {
      "mode": "auth",
      "jwt_secret": "'"$JWT_SECRET"'",
      "mcp_id": "mcp-auth-yibot",
      "backend": "redis",
      "redis_host": "'"$REDIS_HOST"'",
      "redis_port": $REDIS_PORT,
      '"$REDIS_PART"'
      "rate": 120, "burst": 40
    }
  },
  "upstream": '"$YIBOT_UPSTREAM"'
}'
echo
echo "== R26 RAG 引擎管理面：/rag/api/* → HolaRAG（auth 模式 + 共享凭证）=="
# 注意（实测踩坑，勿改回）：
# 1. 匹配用通配写法 "/rag/api/*"——APISIX 的 uri 是「前缀匹配」，
#    写成正则字面量 "/rag/api/(.*)" 永远匹配不上（404 Route Not Found）；
# 2. 改写用 proxy-rewrite.regex_uri（正则替换），不要用 uri: "/api/$1"：
#    通配匹配不会填充 $1（实测改写成 "/api/"，路径被吃掉）；
#    regex_uri 才能把 "/rag/api/v1/x" 正确改成 "/api/v1/x"。
# 共享凭证由控制面金库托管（cred_id → /internal/credential/get 热路径取明文），
# 网关注入 X-MCP-Token 后即焚；引擎侧 GatewayAuthFilter 据此拒绝外部伪造的身份头。
# 前置：金库中已登记 cred_id 对应的凭证（channel=header, name=X-MCP-Token）。
curl -s -X PUT "$ADMIN/routes/26" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/rag/api/*",
  "priority": 10,
  "plugins": {
    '"$CORS_PLUGIN"'
    "proxy-rewrite": { "regex_uri": ["^/rag/api/(.*)$", "/api/$1"] },
    "agent-gateway": {
      "mode": "auth",
      "jwt_secret": "'"$JWT_SECRET"'",
      "mcp_id": "mcp-rag-engine",
      "control_plane_url": "'"$CP_URL"'",
      "internal_token": "'"$INTERNAL_TOKEN"'",
      "cred_id": "'"$RAG_ENGINE_CRED_ID"'",
      "backend": "redis",
      "redis_host": "'"$REDIS_HOST"'",
      "redis_port": $REDIS_PORT,
      '"$REDIS_PART"'
      "rate": 120, "burst": 40
    }
  },
  "upstream": '"$RAG_ENGINE_UPSTREAM"'
}'
echo
echo "== 生产路由注册完成（R20-R26）=="
