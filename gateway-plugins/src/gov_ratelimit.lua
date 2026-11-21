-- gov-ratelimit 插件核心（tasks 8.2）：
-- 多维令牌桶限流（traffic-S1）。单测用内存实现（注入 clock）；
-- 生产部署时将同一算法翻译为 Redis lua 脚本（原子 refill+take）。
local M = {}

function M.new(conf)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.rate = conf.rate or 10
    self.burst = conf.burst or self.rate
    self.clock = conf.clock or os.clock
    self.buckets = {} -- key -> { tokens, last_refill }
    self.counters = {} -- key -> { allowed, denied }
    return self
end

function M:_bucket(key)
    local b = self.buckets[key]
    local now = self.clock()
    if not b then
        b = { tokens = self.burst, last_refill = now }
        self.buckets[key] = b
    else
        local elapsed = now - b.last_refill
        if elapsed > 0 then
            b.tokens = math.min(self.burst,
                b.tokens + elapsed * self.rate)
            b.last_refill = now
        end
    end
    return b
end

--- 取一个令牌；不足返回 false 与 429 标准化错误。
function M:allow(key)
    local b = self:_bucket(key)
    local c = self.counters[key]
    if not c then
        c = { allowed = 0, denied = 0 }
        self.counters[key] = c
    end
    if b.tokens >= 1 then
        b.tokens = b.tokens - 1
        c.allowed = c.allowed + 1
        return true
    end
    c.denied = c.denied + 1
    return false, {
        status = 429,
        code = "RATE_LIMITED",
        code_space = "GATEWAY",
        message = "请求超过限流阈值",
        retry_after = math.max(1,
            math.ceil((1 - b.tokens) / self.rate)),
        audit = "ratelimit_denied",
    }
end

--- 限流计数（供指标上报）。
function M:stats(key)
    local c = self.counters[key]
    if not c then
        return { allowed = 0, denied = 0 }
    end
    return { allowed = c.allowed, denied = c.denied }
end

return M
