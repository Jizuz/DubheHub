-- 7.5（红）scope-authz L2 在线裁决：调用 /internal/authz/check 报文契约
-- （authz-S4）、裁决拒绝（S5 变体）、超时/异常 fail-safe 拒绝。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local sa = require("src.scope_authz")
local json = require("src.json")

local cases = {}

local CTX_BASE = {
    identity = { agent_id = "agent-1", scopes = { "ehr:R001234:write" } },
    mcp_id = "ehr-mcp",
    tool_name = "update_record",
    expected = { "ehr:R001234:write" },
    trace_id = "trace-l2-001",
}

cases["spec-authz-S4 l2 pass forwards with contract body"] = function()
    local captured
    local ok, res = sa.authorize_l2(CTX_BASE, function(url, body)
        captured = { url = url, body = body }
        return true, { pass = true, decision_id = "d-1" }
    end)
    assert(ok, "裁决通过必须放行")
    assert(res.decision_id == "d-1", "应回传 decision_id 关联审计")
    assert(captured.url == "/internal/authz/check", "必须调用 authz/check")
    assert(captured.body.agentId == "agent-1"
        and captured.body.toolName == "update_record"
        and captured.body.mcpId == "ehr-mcp"
        and captured.body.traceId == "trace-l2-001",
        "报文须含 agentId/mcpId/toolName/traceId")
    assert(captured.body.expectedScopes[1] == "ehr:R001234:write",
        "报文须含 expectedScopes")
    assert(captured.body.subject, "报文须含 subject")
    assert(type(captured.body.subject) == "table"
        and captured.body.subject.id == "agent-1"
        and captured.body.subject.scopes[1] == "ehr:R001234:write",
        "subject 须为 {id, scopes} 结构（与控制面 Subject 对齐，11.4）")
end

cases["spec-authz-S5 l2 deny returns 403"] = function()
    local ok, err = sa.authorize_l2(CTX_BASE, function()
        return true, { pass = false, decision_id = "d-2",
            reason = "scope_miss" }
    end)
    assert(not ok, "裁决 pass=false 必须拒绝")
    assert(err.status == 403 and err.code == "AUTHZ_L2_DENIED",
        "403/AUTHZ_L2_DENIED")
    assert(err.decision_id == "d-2", "审计须关联 decision_id")
end

cases["spec-authz-S5 l2 timeout or error fails closed"] = function()
    local ok, err = sa.authorize_l2(CTX_BASE, function()
        return false, "timeout"
    end)
    assert(not ok, "裁决超时/异常必须 fail-safe 拒绝")
    assert(err.status == 403 and err.code == "AUTHZ_UNAVAILABLE",
        "403/AUTHZ_UNAVAILABLE，got " .. tostring(err.code))

    local ok2, err2 = sa.authorize_l2(CTX_BASE, function()
        error("connection refused")
    end)
    assert(not ok2 and err2.code == "AUTHZ_UNAVAILABLE",
        "http 异常同样 fail-safe")
end

cases["spec-authz-S5 malformed l2 response fails closed"] = function()
    local ok, err = sa.authorize_l2(CTX_BASE, function()
        return true, { unexpected = true }
    end)
    assert(not ok and err.code == "AUTHZ_UNAVAILABLE",
        "响应缺 pass 字段按不可用处理（fail-safe）")
end

return cases
