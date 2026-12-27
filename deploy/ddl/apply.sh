#!/bin/sh
# =============================================================================
# apply.sh —— 万能医疗生态 DDL 一键执行（幂等，可重复运行）
# =============================================================================
# 用法：
#   MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_USER=root \
#   MYSQL_PASSWORD='***' sh apply.sh              # 离线全量路径
#   MODE=auto sh apply.sh                         # 只建库建号，表交给应用自建
#
# MODE：
#   auto  （默认，推荐）—— 只执行 00_bootstrap_databases.sql，
#                          其余表结构由 DubheHub/user-center/HolaRAG 的 Flyway
#                          与 YiBot 的 alembic 在应用启动时自建（版本化、可回溯）。
#   full  —— 执行 00_ + 10_ + 20_ + 30_ + 40_ + 90_（手工灌表 + Flyway 历史对齐）
#            适用于「应用起不来 / 离线预置」的场景。
#
# 注意：
#   * full 模式必须带 90_flyway_history_alignment.sql，否则 Flyway 启动即报错；
#   * 00_bootstrap_databases.sql 需要建库/建号权限（root 或有 CREATE 权限的账号）；
#   * 其余脚本用各应用账号即可（最小权限）。
# =============================================================================
set -e

DIR="$(cd "$(dirname "$0")" && pwd)"
MODE="${MODE:-auto}"

MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-}"
MYSQL="${MYSQL:-mysql}"

# 口令走 MYSQL_PWD，避免出现在命令行 / ps 输出里
export MYSQL_PWD="$MYSQL_PASSWORD"

run() { # run <脚本> <连接账号> [可选密码]
  _script="$1"; _user="${2:-$MYSQL_USER}"; _pwd="${3-$MYSQL_PASSWORD}"
  if [ -n "$_pwd" ]; then
    MYSQL_PWD="$_pwd" "$MYSQL" -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$_user" < "$DIR/$_script"
  else
    MYSQL_PWD="" "$MYSQL" -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$_user" < "$DIR/$_script"
  fi
  echo "[ok] $_script (as $_user)"
}

echo "[apply] MySQL=${MYSQL_HOST}:${MYSQL_PORT} mode=${MODE}"

# ---- 1. 建库 + 建号 + 授权（需要高权限）-------------------------------------
run 00_bootstrap_databases.sql "$MYSQL_USER" "$MYSQL_PASSWORD"

if [ "$MODE" = "full" ]; then
  # ---- 2. 手工灌表结构 ------------------------------------------------------
  run 10_dubhe_hub.sql "$MYSQL_USER" "$MYSQL_PASSWORD"
  run 20_user.sql       "$MYSQL_USER" "$MYSQL_PASSWORD"
  run 30_hola_rag.sql   "$MYSQL_USER" "$MYSQL_PASSWORD"
  run 40_yibot.sql      "$MYSQL_USER" "$MYSQL_PASSWORD"
  # ---- 3. Flyway 历史对齐（否则应用启动报 non-empty schema）-----------------
  run 90_flyway_history_alignment.sql "$MYSQL_USER" "$MYSQL_PASSWORD"
  # ---- 4. 种子数据（可选；应用启动时 SeedService 也会幂等写）----------------
  # run 50_seed_user_center_optional.sql "$MYSQL_USER" "$MYSQL_PASSWORD"
  # ---- 5. 可选：剥离方遗留库（仅存量迁移需要）------------------------------
  # run 55_chatte_legacy_optional.sql "$MYSQL_USER" "$MYSQL_PASSWORD"
  # ---- 6. 行级校验（要求表已建好）----------------------------------------
  run 98_verify_deep.sql "$MYSQL_USER" "$MYSQL_PASSWORD"
fi

# ---- 6. 校验 ---------------------------------------------------------------
run 99_verify.sql "$MYSQL_USER" "$MYSQL_PASSWORD"

echo "[apply] done"
