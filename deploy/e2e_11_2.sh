#!/bin/sh
# 组 11.2 SSE 端到端断言（spec-sse-chat-proxy）：
#   S1 建流鉴权放行 + 业务 chunk 透传
#   S2 无凭证 401 JWT_MISSING
#   S4 取消 API：幂等 + 标准化终止事件
#   S6 idle 断连：上游停发 → 网关 read-timeout 快速断开
#   S7 并发上限：同 agent 第二条 429 CONN_LIMIT
# 依赖：docker compose up（apisix + etcd + sse-mock）+ register_routes.sh
set -u
BASE="http://127.0.0.1:19080"
SECRET="e2e-integration-secret"
PLUGINS="${PLUGINS:-../gateway-plugins}"   # 可由环境变量覆盖（拆仓后指向独立仓路径）
PASS=0; FAIL=0

sign() { # sign <json-claims>
    (cd "$PLUGINS" && lua -e "local j=require(\"src.jwt_scope_auth\") \
        print(j.sign_for_test($1, \"$SECRET\"))")
}

TOKEN=$(sign '{sub="agent-sse-e2e",exp=1999999999,scopes={"ehr:*:read"}}')
[ -n "$TOKEN" ] || { echo "FATAL: 无法签发测试 JWT"; exit 1; }

ok()   { PASS=$((PASS+1)); echo "PASS: $1"; }
bad()  { FAIL=$((FAIL+1)); echo "FAIL: $1"; }

# ── S1 建流：4 个业务 chunk 透传（-m 4 截断收取）──
OUT=$(curl -s -N -m 4 "$BASE/agent/v1/sse/chat" \
  -H "Authorization: Bearer $TOKEN" 2>/dev/null || true)
echo "$OUT" | grep -q 'data: chat-0' \
  && ok "S1 合法建流且业务 chunk 透传" \
  || bad "S1 期望 data: chat-0, 实际: $(echo "$OUT" | head -3)"

# ── S2 无凭证：401 JWT_MISSING（非流式 JSON）──
CODE=$(curl -s -o /tmp/s2.json -w '%{http_code}' -m 5 "$BASE/agent/v1/sse/chat")
grep -q 'JWT_MISSING' /tmp/s2.json && [ "$CODE" = "401" ] \
  && ok "S2 无凭证 401 JWT_MISSING" \
  || bad "S2 期望 401/JWT_MISSING, 实际 $CODE: $(cat /tmp/s2.json)"

# ── S4 取消 API：幂等 + 终止事件标准化 ──
curl -s -N -m 5 "$BASE/agent/v1/sse/chat" \
  -H "Authorization: Bearer $TOKEN" -H "X-Stream-Id: stream-e2e-c1" \
  >/dev/null 2>&1 &
CURL_PID=$!
sleep 1
R1=$(curl -s -m 5 -X DELETE "$BASE/agent/v1/sse/cancel/stream-e2e-c1" \
  -H "Authorization: Bearer $TOKEN")
R2=$(curl -s -m 5 -X DELETE "$BASE/agent/v1/sse/cancel/stream-e2e-c1" \
  -H "Authorization: Bearer $TOKEN")
wait $CURL_PID 2>/dev/null
echo "$R1" | grep -q '"already":false' \
  && echo "$R1" | grep -q 'client_cancelled' \
  && echo "$R2" | grep -q '"already":true' \
  && ok "S4 取消幂等 + 终止事件 reason=client_cancelled" \
  || bad "S4 首次: $R1 / 重复: $R2"

# ── S6 idle 断连：1 chunk 后上游停发，网关 2s 断开 ──
T0=$(python3 -c 'import time; print(time.time())')
OUT6=$(curl -s -N -m 8 "$BASE/agent/v1/sse/idle" \
  -H "Authorization: Bearer $TOKEN" 2>/dev/null || true)
T1=$(python3 -c 'import time; print(time.time())')
ELAPSED=$(python3 -c "print(round($T1-$T0, 2))")
echo "$OUT6" | grep -q 'data: idle-only' \
  && python3 -c "exit(0 if $ELAPSED < 6 else 1)" \
  && ok "S6 idle 断连（收到 chunk 后 ${ELAPSED}s 内断开）" \
  || bad "S6 期望 chunk 后 <6s 断开, 实际 ${ELAPSED}s: $(echo "$OUT6" | head -2)"

# ── S7 并发上限：同 agent 第二条 429 CONN_LIMIT ──
curl -s -N -m 4 "$BASE/agent/v1/sse/chat" \
  -H "Authorization: Bearer $TOKEN" -H "X-Stream-Id: stream-e2e-7a" \
  >/dev/null 2>&1 &
P7=$!
sleep 1
CODE7=$(curl -s -o /tmp/s7.json -w '%{http_code}' -m 5 "$BASE/agent/v1/sse/chat" \
  -H "Authorization: Bearer $TOKEN" -H "X-Stream-Id: stream-e2e-7b")
wait $P7 2>/dev/null
grep -q 'CONN_LIMIT' /tmp/s7.json && [ "$CODE7" = "429" ] \
  && ok "S7 并发上限 429 CONN_LIMIT" \
  || bad "S7 期望 429/CONN_LIMIT, 实际 $CODE7: $(cat /tmp/s7.json)"

echo
echo "==== e2e 11.2 结果: $PASS passed, $FAIL failed ===="
[ "$FAIL" = "0" ]
