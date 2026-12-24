#!/bin/sh
# unify-gateway 生产路由注册（unify-gateway 任务 11）：
# 五组路由 = MCP 工具通道（Nacos discovery）+ SSE 对话 + 取消 + 免鉴权登录/续期直通 + 业务 auth 透传。
# 前置：deploy/docker-compose.yml 环境已启动（apisix:6080/6082, etcd）；
#       控制面已部署且完成一次性注册（6 工具 / 凭证 / agent-token）。
# 环境变量（默认值为本地联调值，生产必须覆盖）：
#   CP_URL          控制面地址（默认 http://host.docker.internal:6090）
#   INTERNAL_TOKEN  控制面内部令牌（/internal/* X-Internal-Token）
#   JWT_SECRET      网关根密钥 K（**仅服务/Agent 令牌**用；用户令牌已改 RS256/JWKS）
#   USER_CENTER_JWKS_URL  用户中心 JWKS 地址（用户令牌验签公钥来源）
#   CRED_ID         MCP 凭证标识（控制面凭证托管 credId，如 cred-mcp-tools-001）
#   RAG_ENGINE_HOST/PORT      RAG 引擎（HolaRAG）地址，默认 host.docker.internal:6300
#   RAG_ENGINE_CRED_ID        RAG 引擎共享凭证标识（控制面凭证托管，如 cred-rag-engine-001）
#   LLM_PROXY_HOST/PORT      LLM 网关数据面（dubhe-llm-proxy）地址，默认 host.docker.internal:6091
#   REDIS_HOST/PORT/PASSWORD  限流共享计数 Redis（YiBot 既有 Redis）
#   CORS_ALLOW_ORIGINS  允许的浏览器来源（默认放行 Chatte:6173 与 Station:6174；生产按实际域名覆盖）
set -e
# 切换阶段（design §上线步骤「先加后删」）：
#   add    —— 只加新路由（/oauth/* /.well-known/* /portal/* /admin/*），旧登录路由保留；
#   switch —— 用户路由切 RS256/JWKS 并删旧登录路由（/user/login /user/token/refresh）；
#   all    —— add + switch。
PHASE="${PHASE:-add}"

ADMIN="${ADMIN_URL:-http://127.0.0.1:6082/apisix/admin}"
KEY="${ADMIN_KEY:-edd1c9f034335f136f87ad84b625c8f1}"
CP_URL="${CP_URL:-http://host.docker.internal:6090}"
INTERNAL_TOKEN="${INTERNAL_TOKEN:?INTERNAL_TOKEN 必须提供}"
JWT_SECRET="${JWT_SECRET:?JWT_SECRET(根密钥 K) 必须提供}"
CRED_ID="${CRED_ID:-cred-mcp-tools-001}"
# RAG 引擎（HolaRAG）管理面：/rag/api/* 直达引擎，不经 YiBot 中转
# （少一跳 = 少一处身份头丢失的地方；引擎侧鉴权要求共享凭证 + 用户身份头）
RAG_ENGINE_HOST="${RAG_ENGINE_HOST:-host.docker.internal}"
RAG_ENGINE_PORT="${RAG_ENGINE_PORT:-6300}"
RAG_ENGINE_CRED_ID="${RAG_ENGINE_CRED_ID:-cred-rag-engine-001}"
REDIS_HOST="${REDIS_HOST:-host.docker.internal}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_PASSWORD="${REDIS_PASSWORD:-}"
# unify-gateway：CORS 收敛至网关（YiBot 中间件已删除）——预检 OPTIONS 由 cors 插件直接应答
CORS_ALLOW_ORIGINS="${CORS_ALLOW_ORIGINS:-http://localhost:6173,http://127.0.0.1:6173,http://localhost:6174,http://127.0.0.1:6174}"
# 浏览器路由（SSE/登录直通/业务 auth）统一挂 cors 插件；MCP 路由为服务间调用不挂
CORS_PLUGIN='"cors": {
      "allow_origins": "'"$CORS_ALLOW_ORIGINS"'",
      "allow_methods": "GET,POST,PUT,DELETE,OPTIONS",
      "allow_headers": "Authorization,Content-Type,X-Request-Id,X-Stream-Id",
      "expose_headers": "X-Trace-Id",
      "max_age": 3600
    },'
YIBOT_HOST="${YIBOT_HOST:-host.docker.internal}"
YIBOT_PORT="${YIBOT_PORT:-6500}"
YIBOT_UPSTREAM='{"type":"roundrobin","nodes":[{"host":"'"$YIBOT_HOST"'","port":'"$YIBOT_PORT"',"weight":1}],"timeout":{"connect":3,"send":60,"read":300}}'
# 用户中心：Nacos discovery 多实例分流（design D10——用户中心多实例，网关按服务名发现）
# 默认走 Nacos discovery（多实例分流与摘除）；本地联调（无 Nacos）可用
# USER_CENTER_UPSTREAM 环境变量覆盖为静态节点。
if [ -z "${USER_CENTER_UPSTREAM:-}" ]; then
  USER_CENTER_UPSTREAM='{"type":"roundrobin","discovery_type":"nacos","service_name":"dubhe-user-center","discovery_args":{"namespace_name":"public","group_name":"DEFAULT_GROUP"},"checks":{"active":{"type":"http","http_path":"/actuator/health","healthy":{"interval":5,"successes":2},"unhealthy":{"interval":3,"failures":2},"passive":{"http_failures":3,"tcp_failures":3}},"timeout":{"connect":3,"send":60,"read":300}}}'
fi
# 用户令牌验签公钥（JWKS）——用户中心签发 RS256，网关只持公钥
USER_CENTER_JWKS_URL="${USER_CENTER_JWKS_URL:-http://host.docker.internal:6200/.well-known/jwks.json}"
# 免鉴权直通路由（用户中心协议端点）：IP 限流
DIRECT_LIMIT='"limit-count": { "count": 60, "time_window": 60, "key": "remote_addr", "rejected_code": 429 }'
# 用户令牌验签：RS256 + JWKS（APISIX 内置 jwt-auth 完成验签，agent-gateway 只消费已验签载荷）
# 用户令牌验签：网关插件自验签（RS256 + JWKS 公钥）——
# 公钥来自用户中心 JWKS 端点，网关只持公钥；验签实现在 src/rsa_verify.lua。
JWT_AUTH_PLUGIN=''
RAG_ENGINE_UPSTREAM='{"type":"roundrobin","nodes":[{"host":"'"$RAG_ENGINE_HOST"'","port":'"$RAG_ENGINE_PORT"',"weight":1}],"timeout":{"connect":3,"send":60,"read":300}}'
# LLM 网关数据面（dubhe-llm-proxy）：模型调用入口
LLM_PROXY_HOST="${LLM_PROXY_HOST:-host.docker.internal}"
LLM_PROXY_PORT="${LLM_PROXY_PORT:-6091}"
LLM_PROXY_UPSTREAM='{"type":"roundrobin","nodes":[{"host":"'"$LLM_PROXY_HOST"'","port":'"$LLM_PROXY_PORT"',"weight":1}],"timeout":{"connect":3,"send":60,"read":300}}'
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
      "redis_port": '"$REDIS_PORT"',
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

if [ "$PHASE" = "add" ]; then
  echo "== R23/R24 登录/续期直通：保留（PHASE=add：先加新路由，不删旧路由）=="
  # 切换序第 3 步只加新路由——旧登录路由仍在，保证「登录不可用」与「业务不可用」不同时发生。
  echo "== R23/R24 登录/续期直通：**已下线**（身份域迁至用户中心，见 R27/R28/R29）=="
  # 原 R23:/user/login、R24:/user/token/refresh 随身份域剥离一并下线：
  # 登录/续期/登出改由用户中心的 /oauth/* 与 /portal/* 承载。
  echo
else
  echo "== R23/R24 登录/续期直通：下线（PHASE=switch）=="
  for ID in 23 24; do
    curl -s -X DELETE "$ADMIN/routes/$ID" -H "X-API-KEY: $KEY" > /dev/null && echo "deleted route $ID"
  done
  echo
fi

echo "== R27/R28/R29 用户中心协议端点直通：/oauth/* /.well-known/* /portal/* =="
# 免鉴权（协议端点自带客户端认证/登录校验）+ IP 限流 → user-center
for PAIR in "27:/oauth/*" "28:/.well-known/*" "29:/portal/*"; do
  ID="${PAIR%%:*}"; URI="${PAIR#*:}"
  curl -s -X PUT "$ADMIN/routes/$ID" -H "X-API-KEY: $KEY" -H "Content-Type: application/json" -d '{
  "uri": "'"$URI"'",
  "plugins": {
    '"$CORS_PLUGIN"'
    '"$DIRECT_LIMIT"'
  },
  "upstream": '"$USER_CENTER_UPSTREAM"'
}'
  echo
done

if [ "$PHASE" = "add" ]; then
  echo "== R25 业务 auth 透传：保持现状（PHASE=add：仍为 HS256 用户令牌验签）=="
  echo
else
echo "== R25 业务 auth 透传：/user/* /chat/*（切 RS256/JWKS 用户令牌验签）=="
# 注意：/rag/* 已从本路由移除——YiBot 没有 /rag 处理器，留着只会把知识库请求
# 引到没有该路由的上游（404/502）；知识库管理面一律走 R26（/rag/api/* → RAG 引擎）。
# 若把 /rag/* 留在 R25，它会与 R26 同时命中 /rag/api/*，且先注册者胜出，
# 结果是请求永远到不了引擎（已实测 502：上游 192.168.65.254:6500 连接被拒）。
curl -s -X PUT "$ADMIN/routes/25" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uris": ["/user/*", "/chat/*"],
  "plugins": {
    '"$CORS_PLUGIN"'
    '"$JWT_AUTH_PLUGIN"'
    "agent-gateway": {
      "mode": "auth",
      "jwt_identity_from": "rs256",
      "jwks_url": "'"$USER_CENTER_JWKS_URL"'",
      "mcp_id": "mcp-auth-yibot",
      "backend": "redis",
      "redis_host": "'"$REDIS_HOST"'",
      "redis_port": '"$REDIS_PORT"',
      '"$REDIS_PART"'
      "rate": 120, "burst": 40
    }
  },
  "upstream": '"$YIBOT_UPSTREAM"'
}'
echo
fi
echo "== R30 管理面：/admin/* → user-center（jwt-auth RS256 + admin scope）=="
# 管理面与业务路由同源验签（RS256/JWKS），但下游换成用户中心；
# admin scope 判定在用户中心侧（方法级 @PreAuthorize）——网关只做验签与转发。
curl -s -X PUT "$ADMIN/routes/30" -H "X-API-KEY: $KEY" -H "Content-Type: application/json" -d '{
  "uri": "/admin/*",
  "plugins": {
    '"$CORS_PLUGIN"'
    '"$JWT_AUTH_PLUGIN"'
    "agent-gateway": {
      "mode": "auth",
      "jwt_identity_from": "rs256",
      "jwks_url": "'"$USER_CENTER_JWKS_URL"'",
      "mcp_id": "mcp-admin-user-center",
      "backend": "redis",
      "redis_host": "'"$REDIS_HOST"'",
      "redis_port": '"$REDIS_PORT"',
      '"$REDIS_PART"'
      "rate": 60, "burst": 20
    }
  },
  "upstream": '"$USER_CENTER_UPSTREAM"'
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
      "jwt_identity_from": "rs256",
      "jwks_url": "'"$USER_CENTER_JWKS_URL"'",
      "jwt_secret": "'"$JWT_SECRET"'",
      "mcp_id": "mcp-rag-engine",
      "control_plane_url": "'"$CP_URL"'",
      "internal_token": "'"$INTERNAL_TOKEN"'",
      "cred_id": "'"$RAG_ENGINE_CRED_ID"'",
      "backend": "redis",
      "redis_host": "'"$REDIS_HOST"'",
      "redis_port": '"$REDIS_PORT"',
      '"$REDIS_PART"'
      "rate": 120, "burst": 40
    }
  },
  "upstream": '"$RAG_ENGINE_UPSTREAM"'
}'
echo
echo "== R31 模型调用：/llm/v1/chat/completions → dubhe-llm-proxy（auth 模式注入身份头）=="
# 模型调用收口到 DubheHub 的 LLM 网关（dubhe-llm-proxy）：
#   1) jwt-auth 验签用户令牌（RS256/JWKS，与 R25/R30 同源）；
#   2) agent-gateway auth 模式从「已验签载荷」取身份 → 注入 X-User-Id（先剥后注，
#      业务侧无法伪造计量主体）；
#   3) proxy-rewrite 去掉 /llm 前缀（dubhe-llm-proxy 的端点是 /v1/chat/completions），
#      并注入 X-Internal-Token——dubhe-llm-proxy 据此判定 X-User-Id 可信。
# 注意：模型维度限流/熔断在 dubhe-llm-proxy 侧（按 model_code），此处网关侧只做
# 用户维度限流——两者维度不同，互不替代。
curl -s -X PUT "$ADMIN/routes/31" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/llm/v1/chat/completions",
  "plugins": {
    "proxy-rewrite": {
      "regex_uri": ["^/llm/v1/(.*)$", "/v1/$1"],
      "headers": { "X-Internal-Token": ["'"$INTERNAL_TOKEN"'"] }
    },
    '"$JWT_AUTH_PLUGIN"'
    "agent-gateway": {
      "mode": "auth",
      "jwt_identity_from": "rs256",
      "jwks_url": "'"$USER_CENTER_JWKS_URL"'",
      "mcp_id": "mcp-llm-proxy",
      "backend": "redis",
      "redis_host": "'"$REDIS_HOST"'",
      "redis_port": '"$REDIS_PORT"',
      '"$REDIS_PART"'
      "rate": 120, "burst": 40
    }
  },
  "upstream": '"$LLM_PROXY_UPSTREAM"'
}'
echo
echo "== 生产路由注册完成（PHASE=$PHASE；R20-R31）=="
