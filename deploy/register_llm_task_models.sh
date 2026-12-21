#!/bin/sh
# 任务分级模型路由——种子任务语义别名注册（add-llm-task-model-routing）：
# 两个 model_code 经控制面注册（模型 + 候选链），注册即触发 LlmPolicySyncService
# 发布 /dubhehub/llm_gateway/policy/{modelCode}，llm-proxy watch 热生效：
#   intent-lite    轻决策任务（意图识别 / 工具选择）→ 小模型档（flash 级），
#                  跨厂商候选链（dashscope → zhipu，SWITCHABLE 404 即切）；
#   med-reasoning  深度推理 / 临床结论 → 大模型档（max 级），fallback_allowed=0
#                  防静默降级（与 med-compose 同规则）。
# 机制：业务代码 model 字段填任务别名；llm-proxy 转发前把顶层 model 改写为
# 当前候选 upstream_model（契约 llm-policy v2 第三透传例外），同值时字节零接触。
#
# 价目说明：pricing 为契约可选段，当前注册 API 无价目字段（builder 不下发）；
# 用量账本按 model_code + upstream_model 双维度落账，成本核算可后置——
# 价目下发待后续迭代单独跟踪。
# 种子 SKU（qwen3.8-flash / glm-4-flash / qwen3.8-max）为示例，注册前按运营
# 决策替换；cred-dashscope / cred-zhipu 须先经 /internal/credential/register 托管。
#
# 前置：控制面已启动（含 MySQL Flyway 迁移与 etcd 可达）。
# 用法：
#   CP_URL=http://127.0.0.1:6090 \
#   INTERNAL_TOKEN=<AGENT_GW_INTERNAL_TOKEN 同值> \
#   sh register_llm_task_models.sh
set -e
CP_URL="${CP_URL:-http://127.0.0.1:6090}"
INTERNAL_TOKEN="${INTERNAL_TOKEN:?INTERNAL_TOKEN 必填（控制面 internal.access.token 同值）}"
H="X-Internal-Token: ${INTERNAL_TOKEN}"
CT="Content-Type: application/json"

post() { # post <path> <json>
    echo "--> POST $1"
    curl -s -X POST "${CP_URL}${1}" -H "$H" -H "$CT" -d "$2"
    echo
}

echo "==== ① intent-lite（轻决策档：意图识别 / 工具选择，flash 级跨厂商容灾）===="
post /internal/llm/models "{
  \"modelCode\": \"intent-lite\",
  \"provider\": \"dashscope\",
  \"upstreamModel\": \"qwen3.8-flash\",
  \"baseUrl\": \"https://dashscope.aliyuncs.com/compatible-mode/v1\",
  \"credentialId\": \"cred-dashscope\",
  \"capabilities\": \"[\\\"function_calling\\\",\\\"streaming\\\"]\",
  \"fallbackAllowed\": 1,
  \"status\": 1}"

post /internal/llm/candidates "{
  \"modelCode\": \"intent-lite\",
  \"seq\": 1,
  \"provider\": \"dashscope\",
  \"upstreamModel\": \"qwen3.8-flash\",
  \"baseUrl\": \"https://dashscope.aliyuncs.com/compatible-mode/v1\",
  \"credentialId\": \"cred-dashscope\",
  \"timeoutMs\": 30000,
  \"weight\": 100,
  \"status\": 1}"

post /internal/llm/candidates "{
  \"modelCode\": \"intent-lite\",
  \"seq\": 2,
  \"provider\": \"zhipu\",
  \"upstreamModel\": \"glm-4-flash\",
  \"baseUrl\": \"https://open.bigmodel.cn/api/paas/v4/\",
  \"credentialId\": \"cred-zhipu\",
  \"timeoutMs\": 30000,
  \"weight\": 100,
  \"status\": 1}"

echo "==== ② med-reasoning（大模型档：深度推理 / 临床结论，fallback_allowed=0 防静默降级）===="
post /internal/llm/models "{
  \"modelCode\": \"med-reasoning\",
  \"provider\": \"dashscope\",
  \"upstreamModel\": \"qwen3.8-max\",
  \"baseUrl\": \"https://dashscope.aliyuncs.com/compatible-mode/v1\",
  \"credentialId\": \"cred-dashscope\",
  \"capabilities\": \"[\\\"function_calling\\\",\\\"streaming\\\",\\\"json_schema\\\"]\",
  \"fallbackAllowed\": 0,
  \"status\": 1}"

post /internal/llm/candidates "{
  \"modelCode\": \"med-reasoning\",
  \"seq\": 1,
  \"provider\": \"dashscope\",
  \"upstreamModel\": \"qwen3.8-max\",
  \"baseUrl\": \"https://dashscope.aliyuncs.com/compatible-mode/v1\",
  \"credentialId\": \"cred-dashscope\",
  \"timeoutMs\": 30000,
  \"weight\": 100,
  \"status\": 1}"

cat <<'EOF'

==== 注册完成 ====
验证策略热生效：
  etcdctl get /dubhehub/llm_gateway/policy/intent-lite
  etcdctl get /dubhehub/llm_gateway/policy/med-reasoning

调用方接入（YiBot 侧，另一仓库）：OpenAI 客户端 model 字段填任务别名
（不再填厂商模型名）——
  轻决策（意图识别 / 工具选择）  → intent-lite
  深度推理 / 临床结论            → med-reasoning
换供应商 / 换档位 = 控制面改候选链，业务代码零改动。
EOF
