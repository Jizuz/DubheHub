#!/bin/sh
# =============================================================================
# YiBot 容器入口：
#   1. agent-token 注入：DUBHEHUB_AGENT_TOKEN 环境变量优先；
#      为空则读 bootstrap 写入的共享卷 /shared/agent-token（bootstrap 签发）
#   2. 数据库结构：alembic 幂等迁移（失败不阻塞——MySQL checkpointer
#      启动时会自建其表；业务表迁移失败会在日志中留痕）
#   3. uvicorn 启动（PORT 默认 6500）
# =============================================================================
set -e

if [ -z "${DUBHEHUB_AGENT_TOKEN:-}" ] && [ -f /shared/agent-token ]; then
  DUBHEHUB_AGENT_TOKEN="$(tr -d '[:space:]' < /shared/agent-token)"
  export DUBHEHUB_AGENT_TOKEN
  echo "[yibot-entrypoint] 已从 bootstrap 共享卷加载 DUBHEHUB_AGENT_TOKEN"
fi
if [ -z "${DUBHEHUB_AGENT_TOKEN:-}" ]; then
  echo "[yibot-entrypoint][WARN] DUBHEHUB_AGENT_TOKEN 为空：调用 DubheHub MCP 工具将 401（可重跑 bootstrap 换新）"
fi

if command -v alembic >/dev/null 2>&1 && [ -n "${DATABASE_URI:-}" ]; then
  echo "[yibot-entrypoint] 执行 alembic upgrade head ..."
  alembic upgrade head \
    || echo "[yibot-entrypoint][WARN] alembic 迁移失败（继续启动）：exit=$?"
fi

echo "[yibot-entrypoint] 启动 uvicorn 0.0.0.0:${PORT:-6500}"
exec python -m uvicorn main:app --host 0.0.0.0 --port "${PORT:-6500}"
