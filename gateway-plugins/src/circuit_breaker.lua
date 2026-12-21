-- gov-ratelimit 熔断器（tasks 8.4）：按 MCP 服务维度三态保护（traffic-S2）。
-- closed（滑动窗口错误率监控）→ open（快速失败+降级文案）
-- → half_open（冷却后限量探测）→ closed（探测成功）/ open（探测失败）。
local M = {}

function M.new(conf, clock)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.error_threshold = conf.error_threshold or 0.5
    self.min_samples = conf.min_samples or 10
    self.window = conf.window or 60
    self.cooling = conf.cooling or 30
    self.probe_limit = conf.probe_limit or 1
    self.fallback_message = conf.fallback_message
        or "服务暂不可用，请稍后重试"
    self.clock = clock or os.time
    self.services = {} -- key -> state
    return self
end

function M:_svc(key)
    local s = self.services[key]
    if not s then
        s = {
            state = "closed",
            results = {}, -- { {t, ok} } 滑动窗口
            opened_at = nil,
            probes_in_flight = 0,
            probe_started_at = nil, -- 最近一次放行探测的时刻（丢失回收用）
        }
        self.services[key] = s
    end
    return s
end

function M:state(key)
    local s = self:_svc(key)
    if s.state == "open"
        and (self.clock() - s.opened_at) >= self.cooling then
        s.state = "half_open"
        s.probes_in_flight = 0
        s.probe_started_at = nil
    end
    if s.state == "half_open" and s.probes_in_flight > 0 then
        -- 探测丢失回收：放行的探测若未上报结果（连接断开/超时丢失），
        -- 不得超过一个 cooling 期占住唯一探测名额——否则永久卡死半开。
        local started = s.probe_started_at or s.opened_at
        if (self.clock() - started) >= self.cooling then
            s.probes_in_flight = 0
            s.probe_started_at = nil
        end
    end
    return s.state
end

--- 熔断打开时快速失败；半开放行少量探测。
function M:allow(key)
    local st = self:state(key)
    local s = self:_svc(key)
    if st == "open" then
        return false, {
            status = 503,
            code = "CIRCUIT_OPEN",
            code_space = "GATEWAY",
            message = self.fallback_message,
            state = "open",
            audit = "circuit_open_fallback",
        }
    end
    if st == "half_open" then
        if s.probes_in_flight >= self.probe_limit then
            return false, {
                status = 503,
                code = "CIRCUIT_OPEN",
                code_space = "GATEWAY",
                message = self.fallback_message,
                state = "half_open",
                audit = "circuit_half_open_wait",
            }
        end
        s.probes_in_flight = s.probes_in_flight + 1
        s.probe_started_at = self.clock()
        return true
    end
    return true
end

--- 上报一次调用结果（ok=true 成功）。
function M:on_result(key, ok)
    local st = self:state(key)
    local s = self:_svc(key)
    local now = self.clock()
    if st == "half_open" then
        s.probes_in_flight = math.max(0, s.probes_in_flight - 1)
        if ok then
            s.state = "closed"
            s.results = {}
        else
            s.state = "open"
            s.opened_at = now
        end
        return
    end
    if st == "open" then
        return -- 未被放行的迟到结果不参与统计
    end
    s.results[#s.results + 1] = { now, ok and 1 or 0 }
    -- 滑动窗口剔除过期样本
    local kept = {}
    for _, r in ipairs(s.results) do
        if (now - r[1]) <= self.window then
            kept[#kept + 1] = r
        end
    end
    s.results = kept
    if #kept >= self.min_samples then
        local fails = 0
        for _, r in ipairs(kept) do
            if r[2] == 0 then
                fails = fails + 1
            end
        end
        if fails / #kept >= self.error_threshold then
            s.state = "open"
            s.opened_at = now
        end
    end
end

return M
