-- 10.7（红）obs-trace：MCP 调用全量审计留痕（audit-S1 数据面侧）、
-- traceId 贯穿检索、指标计数埋点。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local obs = require("src.obs_trace")

local cases = {}

local function make_obs()
    local clock = { now = 1700000000 }
    return obs.new({ clock = function() return clock.now end }),
        clock
end

cases["spec-audit-S1 call audit has complete fields"] = function()
    local o, clock = make_obs()
    local span = o:span("trace-a1", {
        agent_id = "agent-1", user_id = "u-001",
        mcp_id = "ehr-mcp", tool_name = "query_record",
    })
    clock.now = clock.now + 0.25 -- 250ms 耗时
    span:finish("ok")
    local events = o:by_trace("trace-a1")
    assert(#events == 1, "一次调用一条审计: " .. #events)
    local ev = events[1]
    assert(ev.trace_id == "trace-a1" and ev.agent_id == "agent-1"
        and ev.mcp_id == "ehr-mcp"
        and ev.tool_name == "query_record",
        "traceId/agentId/mcpId/toolName 完整")
    assert(ev.status == "ok", "结果状态")
    assert(ev.duration_ms == 250, "耗时毫秒: " .. tostring(ev.duration_ms))
    assert(ev.ts == 1700000000.25, "时间戳为事件时刻")
    assert(ev.subject ~= nil, "subject 调用方主体")
end

cases["spec-audit-S1 deny and cancel events recorded"] =
function()
    local o = make_obs()
    o:audit({
        trace_id = "trace-a2", agent_id = "agent-2",
        action = "authz_deny", status = "denied",
        reason_code = "AUTHZ_SCOPE_MISS",
    })
    o:audit({
        trace_id = "trace-a2", agent_id = "agent-2",
        action = "stream_cancel", status = "cancelled",
    })
    local events = o:by_trace("trace-a2")
    assert(#events == 2, "拒绝与取消同样全量留痕: " .. #events)
    assert(events[1].action == "authz_deny", "拒绝事件")
    assert(events[2].action == "stream_cancel", "取消事件")
end

cases["spec-audit-S1 counters accumulate with labels"] = function()
    local o = make_obs()
    o:counter("mcp_calls_total",
        { mcp_id = "ehr-mcp", status = "ok" })
    o:counter("mcp_calls_total",
        { mcp_id = "ehr-mcp", status = "ok" })
    o:counter("mcp_calls_total",
        { mcp_id = "ehr-mcp", status = "error" })
    local snap = o:metrics_snapshot()
    assert(snap["mcp_calls_total|mcp_id=ehr-mcp,status=ok"] == 2,
        "按标签累计 ok=2")
    assert(snap["mcp_calls_total|mcp_id=ehr-mcp,status=error"] == 1,
        "按标签累计 error=1")
end

cases["spec-audit-S1 audit payload never carries credential"] =
function()
    local o = make_obs()
    local ok, err = pcall(function()
        o:audit({
            trace_id = "trace-a3", agent_id = "agent-3",
            action = "cred_inject", status = "ok",
            credential = "sk-live-secret",
        })
    end)
    local evs = o:by_trace("trace-a3")
    assert(#evs == 1, "事件入列")
    assert(evs[1].credential == nil,
        "审计记录零敏感明文（凭证字段剥离）")
    assert(tostring(evs[1]):find("sk%-live%-secret", 1) == nil,
        "整个事件序列化后也不得含明文")
end

return cases
