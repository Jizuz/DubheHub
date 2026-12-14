-- 8.1（红）gov-ratelimit 限流：多维令牌桶、突发容量、429 标准化错误（traffic-S1）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local ratelimit = require("src.gov_ratelimit")

local cases = {}

local function make_limiter(clock)
    return ratelimit.new({ rate = 10, burst = 20,
        clock = function() return clock.now end })
end

cases["spec-traffic-S1 burst within capacity passes then 429"] =
function()
    local clock = { now = 0 }
    local rl = make_limiter(clock)
    local passed, denied = 0, 0
    for _ = 1, 100 do
        local allowed, err = rl:allow("user:u-001")
        if allowed then
            passed = passed + 1
        else
            denied = denied + 1
            assert(err.status == 429 and err.code == "RATE_LIMITED",
                "429/RATE_LIMITED，got " .. tostring(err.code))
        end
    end
    assert(passed == 20, "突发容量 20 内应全部放行: " .. passed)
    assert(denied == 80, "超限 80 应 429: " .. denied)
end

cases["spec-traffic-S1 tokens refill with time by rate"] = function()
    local clock = { now = 0 }
    local rl = make_limiter(clock)
    for _ = 1, 20 do
        assert(rl:allow("user:u-001"), "耗尽突发容量")
    end
    assert(not rl:allow("user:u-001"), "桶空后应拒绝")
    clock.now = 1.0 -- 1s 后按 rate=10 恢复 10 个令牌
    local refilled = 0
    for _ = 1, 15 do
        if rl:allow("user:u-001") then
            refilled = refilled + 1
        end
    end
    assert(refilled == 10, "1s 应恢复 rate=10 个令牌: " .. refilled)
end

cases["spec-traffic-S1 dimensions are isolated"] = function()
    local clock = { now = 0 }
    local rl = make_limiter(clock)
    for _ = 1, 20 do
        assert(rl:allow("user:u-001"))
    end
    assert(not rl:allow("user:u-001"), "u-001 已超限")
    assert(rl:allow("user:u-002"), "u-002 不受 u-001 限流影响")
    assert(rl:allow("agent:agent-1"), "agent 维度独立计数")
end

cases["spec-traffic-S1 denied counter exposed for metrics"] = function()
    local clock = { now = 0 }
    local rl = make_limiter(clock)
    for _ = 1, 25 do
        rl:allow("mcp:mcp-record")
    end
    local stats = rl:stats("mcp:mcp-record")
    assert(stats.allowed == 20, "allowed=20: " .. stats.allowed)
    assert(stats.denied == 5, "denied 计数上报: " .. stats.denied)
end

return cases
