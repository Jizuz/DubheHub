-- obs-trace 插件核心（tasks 10.8）：数据面观测埋点。
-- 审计全量留痕（traceId/subject/mcpId/toolName/status/耗时/时间戳，
-- audit-S1）、按 traceId 检索关联全链路事件、指标计数、凭证零明文。
local M = {}

local SENSITIVE_KEYS = {
    credential = true, token = true, secret = true,
    api_key = true, password = true, access_token = true,
}

local function sanitize(event)
    for k, v in pairs(event) do
        if SENSITIVE_KEYS[string.lower(k)] then
            event[k] = nil
        elseif type(v) == "string" and v:find("sk%-live%-", 1) then
            event[k] = "***"
        end
    end
    return event
end

function M.new(conf)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.clock = conf.clock or os.time
    self.events = {}
    self.counters = {}
    return self
end

--- 写审计事件：剥离敏感字段、补时间戳、按 trace_id 关联。
function M:audit(event)
    local ev = sanitize(event)
    ev.ts = self.clock()
    self.events[#self.events + 1] = ev
    return ev
end

--- 调用 span：finish 时生成完整审计记录。
function M:span(trace_id, attrs)
    attrs = attrs or {}
    local governor = self
    local started_at = self.clock()
    local span = {}
    function span:finish(status)
        return governor:audit({
            trace_id = trace_id,
            agent_id = attrs.agent_id,
            user_id = attrs.user_id,
            subject = attrs.user_id or attrs.agent_id,
            mcp_id = attrs.mcp_id,
            tool_name = attrs.tool_name,
            action = "mcp_call",
            status = status,
            duration_ms = math.floor((governor.clock() - started_at)
                * 1000),
        })
    end
    return span
end

--- 按 traceId 检索全链路事件（审计独立于可采样访问日志）。
function M:by_trace(trace_id)
    local out = {}
    for _, ev in ipairs(self.events) do
        if ev.trace_id == trace_id then
            out[#out + 1] = ev
        end
    end
    return out
end

--- 指标计数（label key 排序保证稳定序列化）。
function M:counter(name, labels)
    local keys = {}
    for k in pairs(labels or {}) do
        keys[#keys + 1] = tostring(k)
    end
    table.sort(keys)
    local kv = {}
    for _, k in ipairs(keys) do
        kv[#kv + 1] = k .. "=" .. tostring(labels[k])
    end
    local key = name .. "|" .. table.concat(kv, ",")
    self.counters[key] = (self.counters[key] or 0) + 1
end

function M:metrics_snapshot()
    local snap = {}
    for k, v in pairs(self.counters) do
        snap[k] = v
    end
    return snap
end

return M
