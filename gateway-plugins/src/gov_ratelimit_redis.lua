-- gov-ratelimit Redis 后端（unify-gateway G5，traffic-S1 生产化）：
-- 服务端 lua 脚本原子完成 refill+take（单 key 一次 RTT），多 worker/多节点共享计数；
-- 与内存后端（src/gov_ratelimit.lua）语义等价（tests/gov_ratelimit_redis_test.lua 逐点断言）；
-- Redis 故障/畸形响应 fail-open 放行并告警（限流为保护性能力，不阻断主链路）。
--
-- redis 依赖注入：生产为 resty.redis 客户端（须提供 eval(script, keys, argv)），
-- 测试为内存桩（模拟服务端脚本语义，两份独立实现互为等价性校验）。
local M = {}

-- 服务端脚本：桶状态以 hash 存储 {t=tokens, l=last_refill}
-- 返回 {allowed(1/0), retry_after}
local SCRIPT = [[
local key = KEYS[1]
local rate, burst, now = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local tokens = tonumber(redis.call('HGET', key, 't'))
local last = tonumber(redis.call('HGET', key, 'l'))
if not tokens or not last then
    tokens = burst
    last = now
end
local elapsed = now - last
if elapsed > 0 then
    tokens = math.min(burst, tokens + elapsed * rate)
    last = now
end
local allowed = tokens >= 1
local retry_after = 0
if allowed then
    tokens = tokens - 1
else
    retry_after = math.max(1, math.ceil((1 - tokens) / rate))
end
redis.call('HSET', key, 't', tokens, 'l', last)
redis.call('EXPIRE', key, math.ceil(2 * burst / rate) + 1)
return { allowed and 1 or 0, retry_after }
]]

--- 构造 Redis 后端限流器。
--- @param conf table { rate, burst, key_prefix, redis, clock, log }
---         redis: 须提供 eval(script, keys, argv)（resty.redis 或测试桩）
---         log:   可选告警函数（默认 print）
function M.new(conf)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.rate = conf.rate or 10
    self.burst = conf.burst or self.rate
    self.key_prefix = conf.key_prefix or "rl"
    self.redis = conf.redis
    self.clock = conf.clock or os.time
    self.log = conf.log or function(msg) print("[ratelimit-redis] " .. msg) end
    assert(self.redis, "redis client 必须注入（eval(script, keys, argv)）")
    return self
end

--- 取一个令牌；Redis 故障 fail-open 放行（告警）；不足返回 false 与 429 标准化错误。
function M:allow(key)
    local now = self.clock()
    local ok, res = pcall(self.redis.eval, self.redis, SCRIPT,
        { self.key_prefix .. ":" .. key },
        { self.rate, self.burst, now })
    if not ok or type(res) ~= "table" or res[1] == nil then
        self:log_warn(key, not ok and tostring(res) or "malformed response")
        return true -- fail-open：限流是保护性能力，故障不阻断主链路
    end
    if tonumber(res[1]) == 1 then
        return true
    end
    return false, {
        status = 429,
        code = "RATE_LIMITED",
        code_space = "GATEWAY",
        message = "请求超过限流阈值",
        retry_after = tonumber(res[2]) or 1,
        audit = "ratelimit_denied",
    }
end

function M:log_warn(key, why)
    local ok = pcall(self.log,
        "redis limiter degraded (fail-open): key=" .. tostring(key)
        .. " why=" .. tostring(why))
    if not ok then end -- 告警失败静默（不得反向阻断限流判定）
end

return M
