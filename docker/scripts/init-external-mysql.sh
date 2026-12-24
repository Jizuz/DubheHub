#!/bin/sh
# =============================================================================
# 外部 MySQL 初始化（宿主执行，幂等可重跑）
#
# 前置：本栈不内置 MySQL —— agent-gateway / user-center / holarag / yibot
# 四应用连接外部实例（宿主或远端，地址见 .env MYSQL_EXT_HOST/MYSQL_EXT_PORT）。
# 本脚本以 root 在该实例上建 4 库 + 4 最小权限应用账号：
#   * dubhe_hub / user / hola_rag / yibot（均 utf8mb4_unicode_ci）
#   * 账号密码取 docker/.env（与 compose 注入值单一真源）
#
# 业务表不在本脚本职责内（与原容器版 init 一致）：
#   * dubhe_hub / user：Flyway 幂等迁移（应用启动时自建）
#   * yibot：alembic upgrade head（entrypoint 幂等迁移）
#   * hola_rag：HolaRAG 应用自建元数据表
#
# 用法（在宿主，需 mysql 客户端）：
#   cd docker && sh scripts/init-external-mysql.sh
#     （自动读取同目录 .env；或用环境变量覆盖，见下）
#   MYSQL_ROOT_PASSWORD=xxx sh scripts/init-external-mysql.sh
#   MYSQL_INIT_HOST=10.1.2.3 MYSQL_INIT_PORT=3307 MYSQL_ROOT_PASSWORD=xxx \
#     ENV_FILE=/path/to/env sh scripts/init-external-mysql.sh
#
# 变量（环境变量优先级高于 .env）：
#   MYSQL_ROOT_PASSWORD  外部实例 root 密码（必填）
#   MYSQL_INIT_HOST      实例地址（默认 127.0.0.1 —— 宿主视角；
#                        注意 .env 的 MYSQL_EXT_HOST 是容器视角，两处独立）
#   MYSQL_INIT_PORT      实例端口（默认 3306）
# =============================================================================
set -e

ENV_FILE="${ENV_FILE:-$(cd "$(dirname "$0")/.." && pwd)/.env}"
if [ -f "$ENV_FILE" ]; then
  while IFS= read -r line; do
    case "$line" in
      MYSQL_ROOT_PASSWORD=*|DUBHE_MYSQL_*|USER_CENTER_MYSQL_*|HOLA_MYSQL_*|YIBOT_MYSQL_*)
        export "$line"
        ;;
    esac
  done < "$ENV_FILE"
fi

MYSQL_INIT_HOST="${MYSQL_INIT_HOST:-127.0.0.1}"
MYSQL_INIT_PORT="${MYSQL_INIT_PORT:-3306}"

if [ -z "${MYSQL_ROOT_PASSWORD:-}" ]; then
  echo "[mysql-init] 错误：MYSQL_ROOT_PASSWORD 未设置（环境变量或 $ENV_FILE）" >&2
  exit 1
fi
if ! command -v mysql >/dev/null 2>&1; then
  echo "[mysql-init] 错误：找不到 mysql 客户端（macOS: brew install mysql-client）" >&2
  exit 1
fi

DUBHE_USER="${DUBHE_MYSQL_USER:-dubhe_hub}"
DUBHE_PASS="${DUBHE_MYSQL_PASSWORD:-dubhe}"
UC_USER="${USER_CENTER_MYSQL_USER:-dubhe_user_center}"
UC_PASS="${USER_CENTER_MYSQL_PASSWORD:-test-pwd}"
HOLA_USER="${HOLA_MYSQL_USER:-hola}"
HOLA_PASS="${HOLA_MYSQL_PASSWORD:-hola}"
YIBOT_USER="${YIBOT_MYSQL_USER:-yibot}"
YIBOT_PASS="${YIBOT_MYSQL_PASSWORD:-yibot}"

# MYSQL_PWD 传密（避免密码出现在 ps/命令行）
export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"

echo "[mysql-init] 连接 ${MYSQL_INIT_HOST}:${MYSQL_INIT_PORT} ..."
VERSION="$(mysql -h "$MYSQL_INIT_HOST" -P "$MYSQL_INIT_PORT" -uroot -N -B -e 'SELECT VERSION();')"
echo "[mysql-init] 实例版本：${VERSION}"
case "$VERSION" in
  8.*) : ;;
  *) echo "[mysql-init] 警告：非 MySQL 8.x（Flyway 迁移按 8.x 编写），继续执行……" >&2 ;;
esac

echo "[mysql-init] 建库：dubhe_hub / user / hola_rag / yibot"
mysql -h "$MYSQL_INIT_HOST" -P "$MYSQL_INIT_PORT" -uroot <<SQL
CREATE DATABASE IF NOT EXISTS \`dubhe_hub\`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS \`user\`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS \`hola_rag\`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS \`yibot\`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE USER IF NOT EXISTS '${DUBHE_USER}'@'%' IDENTIFIED BY '${DUBHE_PASS}';
CREATE USER IF NOT EXISTS '${UC_USER}'@'%'      IDENTIFIED BY '${UC_PASS}';
CREATE USER IF NOT EXISTS '${HOLA_USER}'@'%'    IDENTIFIED BY '${HOLA_PASS}';
CREATE USER IF NOT EXISTS '${YIBOT_USER}'@'%'   IDENTIFIED BY '${YIBOT_PASS}';

GRANT ALL PRIVILEGES ON \`dubhe_hub\`.* TO '${DUBHE_USER}'@'%';
GRANT ALL PRIVILEGES ON \`user\`.*       TO '${UC_USER}'@'%';
GRANT ALL PRIVILEGES ON \`hola_rag\`.*   TO '${HOLA_USER}'@'%';
GRANT ALL PRIVILEGES ON \`yibot\`.*      TO '${YIBOT_USER}'@'%';

-- 与 .env 后续改密保持同步（ALTER USER 幂等重置）
ALTER USER '${DUBHE_USER}'@'%'  IDENTIFIED BY '${DUBHE_PASS}';
ALTER USER '${UC_USER}'@'%'     IDENTIFIED BY '${UC_PASS}';
ALTER USER '${HOLA_USER}'@'%'   IDENTIFIED BY '${HOLA_PASS}';
ALTER USER '${YIBOT_USER}'@'%'  IDENTIFIED BY '${YIBOT_PASS}';

FLUSH PRIVILEGES;
SQL

echo "[mysql-init] done：4 库 + 4 应用账号（最小权限：仅本人库；业务表由各应用自建）"
