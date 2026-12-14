#!/bin/sh
# 组 11.4 e2e（网关壳 ↔ Java 控制面真实联调）：
#   E1 L2 真实裁决通过 + credential/get 注入（authz-S4 + vault-S2）
#   E2 L2 裁决拒绝（RBAC 未授权 → 403 AUTHZ_L2_DENIED）
#   E3 审计全量留痕（成功+拒绝按 traceId 可检索，audit-S1/S2）
#   E4 审计链 verify 通过（audit-S3 链式校验）
#   E5 审计与凭证库零明文（audit-S5 + vault-S1/S3）
#   E6 内网 token 隔离（vault-S7/S8：无 token → 401）
#   E7 凭证吊销后不再注入（vault-S6）
# 前置：APISIX up + register_routes.sh + 控制面 8081（见 e2e 说明）
set -u
GW="http://127.0.0.1:19080"
CP="http://127.0.0.1:18081"
TOK="e2e-internal-token"
SECRET="e2e-integration-secret"
PLUGINS="${PLUGINS:-../gateway-plugins}"   # 可由环境变量覆盖（拆仓后指向独立仓路径）
PASS=0; FAIL=0

sign() {
    (cd "$PLUGINS" && lua -e "local j=require(\"src.jwt_scope_auth\") \
        print(j.sign_for_test($1, \"$SECRET\"))")
}
ok()  { PASS=$((PASS+1)); echo "PASS: $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL: $1"; }

call_ctrl() { # call_ctrl <claims> <tool> <trace> → "body\nstatus"
    local T; T=$(sign "$1")
    curl -s -m 8 -w '\n%{http_code}' "$GW/agent/v1/mcp/ctrl" \
        -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
        -H "X-Request-Id: $3" \
        -d '{"jsonrpc":"2.0","id":1,"method":"'"$2"'","params":{"recordId":"R001234"}}'
}
CLAIMS_OK='{sub="agent-e2e",exp=1999999999,scopes={"ehr:*:read","ehr:*:write"}}'
CLAIMS_NO_RBAC='{sub="agent-no-rbac",exp=1999999999,scopes={"ehr:*:write"}}'

cp_call() { # cp_call <path> <json> [token|""] → "body\nstatus"
    local t="${3-$TOK}"
    if [ -n "$t" ]; then
        curl -s -m 8 -w '\n%{http_code}' -X POST "$CP$1" \
            -H "Content-Type: application/json" \
            -H "X-Internal-Token: $t" -d "$2"
    else
        curl -s -m 8 -w '\n%{http_code}' -X POST "$CP$1" \
            -H "Content-Type: application/json" -d "$2"
    fi
}

cd "$(dirname "$0")"

# ── 准备：控制面注册 L2 策略（agent-e2e 授权 update_record）+ 凭证 ──
cp_call /internal/authz/policy \
    '{"subjectType":"agent","subjectId":"agent-e2e","mcpId":"mcp-ctrl","toolName":"update_record","scopePattern":"ehr:*:write","status":1}' \
    > /dev/null 2>&1
R=$(cp_call /internal/credential/register \
    '{"credId":"cred-e2e-1001","mcpId":"mcp-ctrl","secret":"sk-live-e2e-ctrl-888"}')
CODE=$(echo "$R" | tail -1)
[ "$CODE" = "200" ] && ok "准备：凭证注册（信封加密落库）" \
  || bad "准备：凭证注册失败 $CODE: $(echo "$R" | head -1)"

# ── E1 L2 真实裁决通过 + 凭证热路径注入 ──
R=$(call_ctrl "$CLAIMS_OK" update_record trace-e1-l2-$$)
CODE=$(echo "$R" | tail -1); BODY=$(echo "$R" | head -1)
echo "$BODY" | grep -q 'sk-live-e2e-ctrl-888' && [ "$CODE" = "200" ] \
  && ok "E1 L2 真实裁决通过 + credential/get 明文注入回显" \
  || bad "E1 期望 200+控制面凭证, 实际 $CODE: $BODY"

# ── E2 L2 裁决拒绝（agent-no-rbac 无策略行）──
R=$(call_ctrl "$CLAIMS_NO_RBAC" update_record trace-e2-l2-$$)
CODE=$(echo "$R" | tail -1); BODY=$(echo "$R" | head -1)
echo "$BODY" | grep -q 'AUTHZ_L2_DENIED' && [ "$CODE" = "403" ] \
  && ok "E2 L2 在线裁决拒绝（RBAC 未授权）" \
  || bad "E2 期望 403/AUTHZ_L2_DENIED, 实际 $CODE: $BODY"

# ── E3 审计全量留痕（成功 + 拒绝可按 traceId 检索）──
sleep 2   # log 阶段异步上报缓冲
TRACE_E1=$(echo "trace-e1-l2-$$")
R=$(curl -s -m 8 "$CP/internal/audit?traceId=$TRACE_E1" -H "X-Internal-Token: $TOK")
echo "$R" | grep -q 'update_record' \
  && ok "E3 审计按 traceId 检索到调用留痕（成功路径）" \
  || bad "E3 未检索到留痕: $R"
TRACE_E2="trace-e2-l2-$$"
R=$(curl -s -m 8 "$CP/internal/audit?traceId=$TRACE_E2" -H "X-Internal-Token: $TOK")
echo "$R" | grep -q 'AUTHZ_L2_DENIED' \
  && ok "E3b 拒绝事件同样留痕（含拒绝原因）" \
  || bad "E3b 拒绝留痕缺失: $R"

# ── E4 审计链 verify（分片链式哈希校验通过）──
R=$(curl -s -m 8 "$CP/internal/audit/verify?shardId=gw-0-11" -H "X-Internal-Token: $TOK")
echo "$R" | grep -q '"valid":true' \
  && ok "E4 审计链式校验通过（无篡改）" \
  || bad "E4 链校验未通过: $R"

# ── E5 零明文：审计检索结果不含凭证明文 ──
R=$(curl -s -m 8 "$CP/internal/audit?traceId=$TRACE_E1" -H "X-Internal-Token: $TOK")
echo "$R" | grep -q 'sk-live-e2e-ctrl-888' \
  && bad "E5 审计泄露凭证明文！" \
  || ok "E5 审计记录零凭证明文"

# ── E6 内网 token 隔离：无 token 调 /internal → 401 ──
R=$(cp_call /internal/credential/get '{"credId":"cred-e2e-1001"}' "")
CODE=$(echo "$R" | tail -1)
[ "$CODE" = "401" ] \
  && ok "E6 无内部 token 访问 /internal 被拒 401" \
  || bad "E6 期望 401, 实际 $CODE"

# ── E7 凭证吊销后不再注入 ──
R=$(cp_call /internal/credential/revoke '{"credId":"cred-e2e-1001"}')
CODE=$(echo "$R" | tail -1)
[ "$CODE" = "200" ] || bad "E7 准备：吊销失败 $CODE"
R=$(call_ctrl "$CLAIMS_OK" update_record trace-e7-rev-$$)
CODE=$(echo "$R" | tail -1); BODY=$(echo "$R" | head -1)
if [ "$CODE" = "200" ] && ! echo "$BODY" | grep -q 'sk-live-e2e-ctrl-888'; then
    ok "E7 吊销后 credential/get 拒绝 → 网关零注入"
else
    bad "E7 吊销后仍注入或调用异常: $CODE $BODY"
fi

echo
echo "==== e2e 11.4 结果: $PASS passed, $FAIL failed ===="
[ "$FAIL" = "0" ]
