-- unify-gateway（G5 红）：gov_ratelimit Redis 后端——
-- 与 memory 后端语义等价（突发/按速率恢复/维度隔离/retry_after）、
-- Redis 故障 fail-open 放行（限流为保护性能力，不阻断主链路）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local redis_backend = require("src.gov_ratelimit_redis")
local memory_backend = require("src.gov_ratelimit")

-- 内存桩：模拟服务端 lua 脚本的 refill+take 语义（与 memory 实现相互独立的两份代码路径）
local function fake_redis()
    local self = { data = {}, fail = false, evals = 0 }
    self.eval = function(_, _script, keys, argv)
        self.evals = self.evals + 1
        if self.fail then
            error("redis unavailable")
        end
        local key = keys[1]
        local rate, burst, now =
            tonumber(argv[1]), tonumber(argv[2]), tonumber(argv[3])
        local bucket = self.data[key] or { tokens = burst, last = now }
        local elapsed = now - bucket.last
        if elapsed > 0 then
            bucket.tokens = math.min(burst, bucket.tokens + elapsed * rate)
            bucket.last = now
        end
        local allowed = bucket.tokens >= 1
        local retry_after = 0
        if allowed then
            bucket.tokens = bucket.tokens - 1
        else
            retry_after = math.max(1, math.ceil((1 - bucket.tokens) / rate))
        end
        self.data[key] = bucket
        return { allowed and 1 or 0, retry_after }
    end
    return self
end

local function make_limiter(clock, redis)
    return redis_backend.new({
        rate = 10, burst = 20,
        key_prefix = "rl:test",
        redis = redis,
        clock = function() return clock.now end,
    })
end

local cases = {}

cases["redis backend burst within capacity then 429"] = function()
    local clock = { now = 0 }
    local rl = make_limiter(clock, fake_redis())
    local passed, denied = 0, 0
    for _ = 1, 100 do
        local allowed, err = rl:allow("user:u-001")
        if allowed then
            passed = passed + 1
        else
            denied = denied + 1
            assert(err.status == 429 and err.code == "RATE_LIMITED")
        end
    end
    assert(passed == 20, "突发容量 20 内应全部放行: " .. passed)
    assert(denied == 80, "超限 80 应 429: " .. denied)
end

cases["redis backend tokens refill with time by rate"] = function()
    local clock = { now = 0 }
    local rl = make_limiter(clock, fake_redis())
    for _ = 1, 20 do
        assert(rl:allow("user:u-001"), "耗尽突发容量")
    end
    assert(not rl:allow("user:u-001"), "桶空后应拒绝")
    clock.now = 1.0
    local refilled = 0
    for _ = 1, 15 do
        if rl:allow("user:u-001") then
            refilled = refilled + 1
        end
    end
    assert(refilled == 10, "1s 应恢复 rate=10 个令牌: " .. refilled)
end

cases["redis backend dimensions isolated"] = function()
    local clock = { now = 0 }
    local rl = make_limiter(clock, fake_redis())
    for _ = 1, 20 do
        assert(rl:allow("agent:a-001"), "耗尽 a-001")
    end
    assert(not rl:allow("agent:a-001"), "a-001 桶空拒绝")
    assert(rl:allow("agent:a-002"), "维度计数隔离，a-002 不受影响")
end

cases["redis backend denies carry retry_after"] = function()
    local clock = { now = 0 }
    local rl = make_limiter(clock, fake_redis())
    for _ = 1, 20 do
        rl:allow("u")
    end
    local allowed, err = rl:allow("u")
    assert(not allowed)
    assert(type(err.retry_after) == "number" and err.retry_after >= 1,
        "拒绝响应须含 retry_after")
end

cases["redis failure fail-open then recover"] = function()
    local clock = { now = 0 }
    local redis = fake_redis()
    local rl = make_limiter(clock, redis)
    for _ = 1, 20 do
        assert(rl:allow("u"), "正常耗尽")
    end
    redis.fail = true
    assert(rl:allow("u"), "Redis 故障应 fail-open 放行（保护性能力不阻断）")
    assert(rl:allow("u"), "故障期间持续放行")
    redis.fail = false
    assert(not rl:allow("u"), "恢复后恢复限流判定（桶状态未因 fail-open 消耗）")
end

cases["malformed redis response fail-open"] = function()
    local redis = fake_redis()
    redis.eval = function() return nil end
    local rl = make_limiter({ now = 0 }, redis)
    assert(rl:allow("u"), "畸形响应 fail-open 放行")
end

cases["redis backend semantics equivalent to memory backend"] = function()
    -- 同一场景序列下，两个独立实现的行为逐点一致
    local clock_now = 0
    local mem = memory_backend.new({
        rate = 5, burst = 8, clock = function() return clock_now end })
    local red = redis_backend.new({
        rate = 5, burst = 8, key_prefix = "rl:eq",
        redis = fake_redis(), clock = function() return clock_now end })
    local mismatches = 0
    for step = 1, 40 do
        clock_now = step * 0.3 -- 时间推进 + 消耗交替
        local m_ok = mem:allow("user:eq-1")
        local r_ok = red:allow("user:eq-1")
        if m_ok ~= r_ok then
            mismatches = mismatches + 1
        end
    end
    assert(mismatches == 0, "memory 与 redis 后端行为应逐点一致，差异: " .. mismatches)
end

return cases
