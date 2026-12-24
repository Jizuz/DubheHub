#!/bin/sh
# =============================================================================
# DubheHub 全栈一次性引导（compose bootstrap job 容器内执行，镜像 curl）：
#
# 顺序（前两步已由 compose depends_on 保证，此处仅做缓冲）：
#  ① 凭证托管（/internal/credential/register，信封加密落库）
#     - cred-mcp-tools-001   secret = MCP_GATEWAY_TOKEN（mcp-servers 鉴权同值）
#     - cred-rag-engine-001  secret = MCP_GATEWAY_TOKEN（HolaRAG gateway-auth 同值）
#     - cred-dashscope / cred-zhipu（API key 留空则跳过）
#  ② register_yibot_resources.sh：六工具元数据 + RBAC + agent-token 签发
#  ③ register_llm_task_models.sh：intent-lite / med-reasoning 任务路由（可选）
#  ④ register_prod_routes.sh PHASE=all：五组生产路由（容器名上游）
#  ⑤ agent-token → /shared/agent-token（yibot entrypoint 自动读取）
#
# 幂等性：可 docker compose run --rm bootstrap 重跑（凭证重置为当前 .env 值、
# token 新签发）；未提供 API key 时步骤③整体跳过，llm-proxy 代理但无模型候选。
# 三个注册脚本均为单一真源（../deploy 只读挂载），本容器不复制脚本。
# =============================================================================
set -e

# export：即便 compose 少传某项、此处默认也能一致传导给 deploy/ 子脚本
#（否则子脚本会退回自己的 host.docker.internal / 127.0.0.1 默认，容器内不可达）
export CP_URL="${CP_URL:-http://agent-gateway:6090}"
export JWT_SECRET="${JWT_SECRET:?JWT_SECRET 必填（AGENT_GW_JWT_SECRET，网关根密钥 K）}"
INTERNAL_TOKEN="${INTERNAL_TOKEN:?INTERNAL_TOKEN 必填（AGENT_GW_INTERNAL_TOKEN）}"
MCP_GATEWAY_TOKEN="${MCP_GATEWAY_TOKEN:?MCP_GATEWAY_TOKEN 必填}"
SHARED_DIR="${SHARED_DIR:-/shared}"
DEPLOY_DIR="${DEPLOY_DIR:-/dubhe-deploy}"

echo "[bootstrap] === DubheHub 全栈引导开始 ==="

# ---- 控制面就绪缓冲（depends_on 已 healthy；留 etcd watch/GatewayConfigSync 窗口）
i=0
until curl -s -o /dev/null --connect-timeout 3 "${CP_URL}/"; do
  i=$((i + 1))
  [ "$i" -ge 20 ] && { echo "[bootstrap][FATAL] 控制面 ${CP_URL} 不可达"; exit 1; }
  sleep 2
done
sleep 10

reg_cred() { # reg_cred <credId> <mcpId> <secret>
  code=$(curl -s -o /tmp/cred.out -w '%{http_code}' -X POST \
    "${CP_URL}/internal/credential/register" \
    -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
    -H "Content-Type: application/json" \
    -d "{\"credId\": \"$1\", \"mcpId\": \"$2\", \"secret\": \"$3\"}")
  if [ "$code" = "200" ]; then
    echo "[bootstrap] 凭证 $1 注册成功"
  else
    echo "[bootstrap][WARN] 凭证 $1 注册返回 HTTP $code：$(cat /tmp/cred.out)（重跑幂等可忽略）"
  fi
}

echo "[bootstrap] ---- ① 凭证托管 ----"
reg_cred "cred-mcp-tools-001" "mcp-yibot-tools" "${MCP_GATEWAY_TOKEN}"
reg_cred "cred-rag-engine-001" "hola-rag-engine" "${MCP_GATEWAY_TOKEN}"
if [ -n "${DASHSCOPE_API_KEY:-}" ]; then
  reg_cred "cred-dashscope" "llm-dashscope" "${DASHSCOPE_API_KEY}"
else
  echo "[bootstrap][WARN] DASHSCOPE_API_KEY 未配置：跳过（主 LLM/embedding 通道降级）"
fi
if [ -n "${ZHIPU_API_KEY:-}" ]; then
  reg_cred "cred-zhipu" "llm-zhipu" "${ZHIPU_API_KEY}"
else
  echo "[bootstrap][WARN] ZHIPU_API_KEY 未配置：跳过（容灾候选缺失）"
fi

echo "[bootstrap] ---- ② 六工具 / RBAC / agent-token ----"
sh "${DEPLOY_DIR}/register_yibot_resources.sh" 2>&1 | tee /tmp/yibot_resources.log

AGENT_TOKEN=$(grep -o '"token"[[:space:]]*:[[:space:]]*"[^"]*"' /tmp/yibot_resources.log \
  | head -1 | sed 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/')
if [ -z "${AGENT_TOKEN}" ]; then
  echo "[bootstrap][FATAL] 未能从响应提取 agent-token（见 /tmp/yibot_resources.log）"
  exit 1
fi

echo "[bootstrap] ---- ③ LLM 任务模型路由 ----"
if [ -n "${DASHSCOPE_API_KEY:-}" ] || [ -n "${ZHIPU_API_KEY:-}" ]; then
  sh "${DEPLOY_DIR}/register_llm_task_models.sh"
else
  echo "[bootstrap][WARN] 无任何 LLM 凭证：跳过模型路由注册"
fi

echo "[bootstrap] ---- ④ 生产路由（PHASE=${PHASE:-all}）----"
sh "${DEPLOY_DIR}/register_prod_routes.sh"

echo "[bootstrap] ---- ⑤ agent-token 写共享卷 ----"
printf '%s' "${AGENT_TOKEN}" > "${SHARED_DIR}/agent-token"
chmod 600 "${SHARED_DIR}/agent-token"
echo "[bootstrap] token 已写入 ${SHARED_DIR}/agent-token（TTL=${AGENT_TOKEN_TTL_MINUTES:-1440}min，过期重跑 bootstrap）"

echo "[bootstrap] === 引导完成 ==="
echo "[bootstrap] 验证："
echo "  curl http://localhost:6080/ -i                    # 网关入口"
echo "  docker compose exec etcd etcdctl get /apisix/agent_gateway/policy/mcp-yibot-tools"
echo "  docker compose logs yibot | grep agent-token     # YiBot 已自动加载"
