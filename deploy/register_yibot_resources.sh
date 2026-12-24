#!/bin/sh
# unify-gateway 一次性资源注册（任务 20 物料 / D2+D3）：
# 6 工具元数据 → 触发 GatewayConfigSync 自动推 etcd（网关策略热生效）
# + 网关凭证托管（信封加密）+ L2 高危写 RBAC 策略 + agent-token 签发。
#
# 前置：控制面已启动（含 MySQL Flyway 迁移）。
# 用法：
#   CP_URL=http://127.0.0.1:6090 \
#   INTERNAL_TOKEN=<AGENT_GW_INTERNAL_TOKEN 同值> \
#   MCP_GATEWAY_TOKEN=<与 mcp-servers MCP_GATEWAY_TOKEN 同值的强随机> \
#   sh register_yibot_resources.sh
#
# 输出：末尾回显 agent-token —— 填入 YiBot .env 的 DUBHEHUB_AGENT_TOKEN。
set -e
CP_URL="${CP_URL:-http://127.0.0.1:6090}"
INTERNAL_TOKEN="${INTERNAL_TOKEN:?INTERNAL_TOKEN 必填（控制面 internal.access.token 同值）}"
MCP_GATEWAY_TOKEN="${MCP_GATEWAY_TOKEN:?MCP_GATEWAY_TOKEN 必填（与 mcp-servers 同值）}"
MCP_ID="mcp-yibot-tools"
AGENT_ID="agent-yibot"
H="X-Internal-Token: ${INTERNAL_TOKEN}"
CT="Content-Type: application/json"

post() { # post <path> <json>
    echo "--> POST $1"
    curl -s -X POST "${CP_URL}${1}" -H "$H" -H "$CT" -d "$2"
    echo
}

tool() { # tool <name> <schema> <scopes> <ownerParam> <rw> <risk>
    post /internal/tool/register "{
      \"mcpId\": \"${MCP_ID}\",
      \"toolName\": \"$1\",
      \"inputSchema\": \"$2\",
      \"outputSchema\": \"\",
      \"requiredScopes\": \"$3\",
      \"ownerParam\": \"$4\",
      \"readWriteTag\": $5,
      \"riskLevel\": $6,
      \"sensitiveFields\": \"\",
      \"status\": 1}"
}

echo "==== ① 六工具元数据注册（risk_level: 1=L1 本地 / 2=L2 在线裁决）===="
tool queryWeather \
  '{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\",\"description\":\"城市中文名\"}},\"required\":[\"city\"]}' \
  'weather:*:read' '' 1 1
tool get_right_list \
  '{\"type\":\"object\",\"properties\":{\"userId\":{\"type\":\"integer\",\"description\":\"用户ID\"}},\"required\":[\"userId\"]}' \
  'rights:{owner}:read' 'userId' 1 1
tool valid_right \
  '{\"type\":\"object\",\"properties\":{\"rightId\":{\"type\":\"integer\",\"description\":\"权益ID\"}},\"required\":[\"rightId\"]}' \
  'rights:{owner}:write' 'rightId' 2 1
# 高危写：ownerId 嵌套于 req 对象（网关 owner_param 仅顶层取值）→ 通配 scope + L2 在线裁决细化
tool appoint_service \
  '{\"type\":\"object\",\"properties\":{\"req\":{\"type\":\"object\",\"description\":\"预约请求\"}},\"required\":[\"req\"]}' \
  'rights:*:write' '' 2 2
tool get_nearby_stores \
  '{\"type\":\"object\",\"properties\":{\"location\":{\"type\":\"string\",\"description\":\"位置\"}},\"required\":[\"location\"]}' \
  'store:*:read' '' 1 1
tool search_knowledge_base \
  '{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"},\"topK\":{\"type\":\"integer\"},\"docGroup\":{\"type\":\"string\"}},\"required\":[\"query\"]}' \
  'kb:*:read' '' 1 1

echo "==== ② 网关凭证托管（信封加密；secret 与 mcp-servers MCP_GATEWAY_TOKEN 同值）===="
post /internal/credential/register "{
  \"credId\": \"cred-mcp-tools-001\",
  \"mcpId\": \"${MCP_ID}\",
  \"secret\": \"${MCP_GATEWAY_TOKEN}\"}"

echo "==== ③ L2 高危写 RBAC 策略（D3：appoint_service 在线裁决的授权前提）===="
post /internal/authz/policy "{
  \"subjectType\": \"agent\",
  \"subjectId\": \"${AGENT_ID}\",
  \"mcpId\": \"${MCP_ID}\",
  \"toolName\": \"appoint_service\",
  \"scopePattern\": \"rights:*:write\",
  \"status\": 1}"

echo "==== ④ agent-token 签发（服务身份，scopes 为服务模式通配过渡态）===="
post /internal/agent/token "{
  \"agentId\": \"${AGENT_ID}\",
  \"scopes\": [\"weather:*:read\", \"rights:*:read\", \"rights:*:write\", \"store:*:read\", \"kb:*:read\"],
  \"ttlMinutes\": ${AGENT_TOKEN_TTL_MINUTES:-1440}}"

cat <<'EOF'

==== 注册完成 ====
下一步：
  1) 将上方响应中的 token 填入 YiBot .env 的 DUBHEHUB_AGENT_TOKEN
  2) 执行 register_prod_routes.sh（credId=cred-mcp-tools-001）
  3) 验证网关策略热生效：etcdctl get /apisix/agent_gateway/policy/mcp-yibot-tools
EOF
