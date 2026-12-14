#!/bin/sh
# 组 11.1 端到端验收：真实 APISIX 容器 + agent-gateway 插件全场景断言。
# 前置：docker compose up + register_routes.sh 已执行。
# 用法：sh deploy/e2e_11_1.sh
set -u
GW=http://127.0.0.1:19080
PLUGINS="${PLUGINS:-../gateway-plugins}"   # 可由环境变量覆盖（拆仓后指向独立仓路径）
SECRET=e2e-integration-secret

sign() { # sign <json-claims>
    (cd "$PLUGINS" && lua -e "local j=require(\"src.jwt_scope_auth\") \
        print(j.sign_for_test($1, \"$SECRET\"))")
}

PASS=0
FAIL=0
ok()  { PASS=$((PASS+1)); echo "PASS: $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL: $1"; }

# ── S1 合法调用：JWT 有效 + L1 通过 + 凭证注入（mock 上游回显凭证）──
T1=$(sign '{sub="agent-e2e",exp=1999999999,scopes={"ehr:*:read"}}')
R=$(curl -s -m 8 -w '\n%{http_code}' "$GW/agent/v1/mcp" \
    -H "Authorization: Bearer $T1" -H 'Content-Type: application/json' \
    -d '{"jsonrpc":"2.0","id":1,"method":"query_record","params":{"recordId":"R001234"}}')
CODE=$(echo "$R" | tail -1)
BODY=$(echo "$R" | head -1)
[ "$CODE" = "200" ] && echo "$BODY" | grep -q 'mcp-tok-e2e-7c1d' \
    && ok "S1 合法调用 200 且上游收到注入凭证" \
    || bad "S1 期望 200+echo_token, 实际 $CODE: $BODY"

# ── S2 报文非法：非 JSON-RPC 结构 → 400 MCP_PAYLOAD_INVALID ──
R=$(curl -s -m 8 -w '\n%{http_code}' "$GW/agent/v1/mcp" \
    -H "Authorization: Bearer $T1" -H 'Content-Type: application/json' \
    -d '{"foo":"bar"}')
CODE=$(echo "$R" | tail -1)
BODY=$(echo "$R" | head -1)
[ "$CODE" = "400" ] && echo "$BODY" | grep -q 'MCP_PAYLOAD_INVALID' \
    && ok "S2 非法报文 400 MCP_PAYLOAD_INVALID" \
    || bad "S2 期望 400+MCP_PAYLOAD_INVALID, 实际 $CODE: $BODY"

# ── S3 缺失凭证：无 Authorization → 401 JWT_MISSING ──
R=$(curl -s -m 8 -w '\n%{http_code}' "$GW/agent/v1/mcp" \
    -H 'Content-Type: application/json' \
    -d '{"jsonrpc":"2.0","id":1,"method":"query_record","params":{"recordId":"R001234"}}')
CODE=$(echo "$R" | tail -1)
BODY=$(echo "$R" | head -1)
[ "$CODE" = "401" ] && echo "$BODY" | grep -q 'JWT_MISSING' \
    && ok "S3 缺失凭证 401 JWT_MISSING" \
    || bad "S3 期望 401+JWT_MISSING, 实际 $CODE: $BODY"

# ── S4 scope 不命中：billing token 调 ehr 工具 → 403 AUTHZ_SCOPE_MISS ──
T4=$(sign '{sub="agent-billing",exp=1999999999,scopes={"billing:*:read"}}')
R=$(curl -s -m 8 -w '\n%{http_code}' "$GW/agent/v1/mcp" \
    -H "Authorization: Bearer $T4" -H 'Content-Type: application/json' \
    -d '{"jsonrpc":"2.0","id":1,"method":"query_record","params":{"recordId":"R001234"}}')
CODE=$(echo "$R" | tail -1)
BODY=$(echo "$R" | head -1)
[ "$CODE" = "403" ] && echo "$BODY" | grep -q 'AUTHZ_SCOPE_MISS' \
    && ok "S4 scope 不命中 403 AUTHZ_SCOPE_MISS" \
    || bad "S4 期望 403+AUTHZ_SCOPE_MISS, 实际 $CODE: $BODY"

# ── S6a 独立超时：slow 上游 10s vs 工具级 1s → 504 且 <5s 返回 ──
T6=$(sign '{sub="agent-e2e",exp=1999999999,scopes={"ehr:*:read"}}')
R=$(curl -s -m 8 -w '\n%{http_code} %{time_total}' "$GW/agent/v1/mcp/slow" \
    -H "Authorization: Bearer $T6" -H 'Content-Type: application/json' \
    -d '{"jsonrpc":"2.0","id":1,"method":"slow_tool","params":{"recordId":"R001234"}}')
META=$(echo "$R" | tail -1)
CODE=$(echo "$META" | cut -d' ' -f1)
ELAPSED=$(echo "$META" | cut -d' ' -f2)
FAST=$(awk -v t="$ELAPSED" 'BEGIN{print (t<5)?1:0}')
[ "$CODE" = "504" ] && [ "$FAST" = "1" ] \
    && ok "S6a 独立超时 504 且 ${ELAPSED}s < 5s 快速失败" \
    || bad "S6a 期望 504/<5s, 实际 $CODE/${ELAPSED}s"

# ── S6b 熔断：连续 5x5xx → OPEN → 第 6 次快速失败 503 CIRCUIT_OPEN ──
T7=$(sign '{sub="agent-e2e",exp=1999999999,scopes={"ehr:*:read"}}')
i=1
while [ $i -le 5 ]; do
    curl -s -o /dev/null -m 8 "$GW/agent/v1/mcp/err" \
        -H "Authorization: Bearer $T7" -H 'Content-Type: application/json' \
        -d '{"jsonrpc":"2.0","id":1,"method":"failing_tool","params":{"recordId":"R001234"}}'
    i=$((i+1))
done
R=$(curl -s -m 8 -w '\n%{http_code}' "$GW/agent/v1/mcp/err" \
    -H "Authorization: Bearer $T7" -H 'Content-Type: application/json' \
    -d '{"jsonrpc":"2.0","id":1,"method":"failing_tool","params":{"recordId":"R001234"}}')
CODE=$(echo "$R" | tail -1)
BODY=$(echo "$R" | head -1)
[ "$CODE" = "503" ] && echo "$BODY" | grep -q 'CIRCUIT_OPEN' \
    && ok "S6b 熔断打开 503 CIRCUIT_OPEN" \
    || bad "S6b 期望 503+CIRCUIT_OPEN, 实际 $CODE: $BODY"

echo
echo "==== e2e 结果: $PASS passed, $FAIL failed ===="
[ "$FAIL" = "0" ]
