#!/bin/sh
# 组 11.3 e2e（spec-authz-S7 + spec-registry-S4）：
#   N1 etcd 动态下发：policy/credentials 走 etcd（路由零内嵌）
#   N2 策略变更热生效（authz-S6）：etcd v4 收紧 scope → TTL 过后 403
#   N3 etcd 故障 + 缓存有效（authz-S7/registry-S4）：继续放行
#   N4 etcd 故障 + 缓存过期（authz-S7）：503 POLICY_UNAVAILABLE fail-safe
#   N5 恢复追平（registry-S4）：etcd 恢复后自动拉新继续服务
# 前置：docker compose up + register_routes.sh + sse_mock（无关）
set -u
GW="http://127.0.0.1:19080"
SECRET="e2e-integration-secret"
PLUGINS="${PLUGINS:-../gateway-plugins}"   # 可由环境变量覆盖（拆仓后指向独立仓路径）
PASS=0; FAIL=0
ETCD="docker compose exec -T etcd etcdctl --command-timeout=5s"

sign() {
    (cd "$PLUGINS" && lua -e "local j=require(\"src.jwt_scope_auth\") \
        print(j.sign_for_test($1, \"$SECRET\"))")
}
ok()  { PASS=$((PASS+1)); echo "PASS: $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL: $1"; }

# policy v3：query_record L1 读；v4：required_scopes 收紧为 admin（必拒）
POLICY_V3='{"version":3,"timeouts":{"query_record":3},"tools":{"query_record":{"level":"L1","required_scopes":["ehr:{owner}:read"],"owner_param":"recordId"}}}'
POLICY_V4='{"version":4,"timeouts":{"query_record":3},"tools":{"query_record":{"level":"L1","required_scopes":["ehr:{owner}:admin"],"owner_param":"recordId"}}}'
POLICY_V5='{"version":5,"timeouts":{"query_record":3},"tools":{"query_record":{"level":"L1","required_scopes":["ehr:{owner}:read"],"owner_param":"recordId"}}}'
POLICY_V6='{"version":6,"timeouts":{"query_record":3},"tools":{"query_record":{"level":"L1","required_scopes":["ehr:{owner}:read"],"owner_param":"recordId"}}}'
CREDS='[{"channel":"header","name":"X-MCP-Token","value":"mcp-tok-etcd-d1"}]'

call_dyn() { # call_dyn <claims-json> → "body\nstatus"
    local T; T=$(sign "$1")
    curl -s -m 8 -w '\n%{http_code}' "$GW/agent/v1/mcp/dynamic" \
        -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
        -d '{"jsonrpc":"2.0","id":1,"method":"query_record","params":{"recordId":"R001234"}}'
}
CLAIMS_OK='{sub="agent-dyn",exp=1999999999,scopes={"ehr:*:read"}}'

etcd_put() { $ETCD put "$1" "$2" >/dev/null 2>&1; }

# ── N1 etcd 动态下发生效（策略 + 凭证均来自 etcd）──
cd "$(dirname "$0")"
etcd_put /apisix/agent_gateway/policy/mcp-dynamic "$POLICY_V3"
etcd_put /apisix/agent_gateway/credentials/mcp-dynamic "$CREDS"
sleep 1
R=$(call_dyn "$CLAIMS_OK")
CODE=$(echo "$R" | tail -1); BODY=$(echo "$R" | head -1)
echo "$BODY" | grep -q 'mcp-tok-etcd-d1' && [ "$CODE" = "200" ] \
  && ok "N1 etcd 动态下发（策略放行 + 凭证注入 etcd 值）" \
  || bad "N1 期望 200+etcd 凭证, 实际 $CODE: $BODY"

# ── N2 策略变更热生效（TTL 8s 过后按 v4 收紧判定）──
etcd_put /apisix/agent_gateway/policy/mcp-dynamic "$POLICY_V4"
sleep 9.5
R=$(call_dyn "$CLAIMS_OK")
CODE=$(echo "$R" | tail -1); BODY=$(echo "$R" | head -1)
echo "$BODY" | grep -q 'AUTHZ_SCOPE_MISS' && [ "$CODE" = "403" ] \
  && ok "N2 etcd 策略变更热生效（收紧后 403）" \
  || bad "N2 期望 403/AUTHZ_SCOPE_MISS, 实际 $CODE: $BODY"

# ── N3 etcd 故障 + 缓存有效：放宽推 v5 → 缓存过期回源刷新 → 停 etcd ──
etcd_put /apisix/agent_gateway/policy/mcp-dynamic "$POLICY_V5"
sleep 9.5                        # 让 v4 缓存过期
call_dyn "$CLAIMS_OK" >/dev/null 2>&1   # 回源 v5（loaded_at=now）
docker compose stop -t 1 etcd >/dev/null 2>&1
R=$(call_dyn "$CLAIMS_OK")
CODE=$(echo "$R" | tail -1)
[ "$CODE" = "200" ] \
  && ok "N3 etcd 故障时缓存窗口内继续放行" \
  || bad "N3 期望 200（缓存兜底）, 实际 $CODE"

# ── N4 etcd 故障 + 缓存过期：fail-safe 拦截 ──
sleep 9.5   # 越过 TTL 8s
R=$(call_dyn "$CLAIMS_OK")
CODE=$(echo "$R" | tail -1); BODY=$(echo "$R" | head -1)
echo "$BODY" | grep -q 'POLICY_UNAVAILABLE' && [ "$CODE" = "503" ] \
  && ok "N4 缓存过期 fail-safe 拦截 503 POLICY_UNAVAILABLE" \
  || bad "N4 期望 503/POLICY_UNAVAILABLE, 实际 $CODE: $BODY"

# ── N5 恢复追平：etcd 起回 → put v5 → 缓存过期后按 v5 放行 ──
docker compose start etcd >/dev/null 2>&1
sleep 6      # APISIX etcd 重连（health backoff 需要缓冲）
etcd_put /apisix/agent_gateway/policy/mcp-dynamic "$POLICY_V6"
N5=bad
i=0
while [ $i -lt 5 ]; do
    sleep 9.5   # 越过 TTL 触发回源
    R=$(call_dyn "$CLAIMS_OK")
    CODE=$(echo "$R" | tail -1)
    if [ "$CODE" = "200" ]; then N5=ok; break; fi
    i=$((i+1))
done
if [ "$N5" = "ok" ]; then
  ok "N5 etcd 恢复后自动追平继续服务"
else
  bad "N5 期望 200（追平 v5）, 实际 $CODE"
fi

echo
echo "==== e2e 11.3 结果: $PASS passed, $FAIL failed ===="
[ "$FAIL" = "0" ]
