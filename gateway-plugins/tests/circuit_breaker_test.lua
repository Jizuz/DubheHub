-- 8.3（红）gov-ratelimit 熔断三态：错误率打开→快速失败降级文案→
-- 冷却半开→探测成功恢复（traffic-S2）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local breaker = require("src.circuit_breaker")

local cases = {}

local CONF = {
    error_threshold = 0.5,
    min_samples = 10,
    window = 60,
    cooling = 30,
    fallback_message = "服务暂不可用，请稍后重试",
}

cases["spec-traffic-S2 breaker opens on high error rate"] = function()
    local clock = { now = 0 }
    local cb = breaker.new(CONF, function() return clock.now end)
    -- 窗口内 20 次调用 12 次失败（60% > 50%）
    for i = 1, 20 do
        cb:allow("mcp-record")
        cb:on_result("mcp-record", i % 5 == 4 or i % 5 == 0)
        -- 每 5 个 2 成功 3 失败 → 12 失败 / 8 成功 = 60%
    end
    local ok, err = cb:allow("mcp-record")
    assert(not ok, "错误率 60% 超阈值后必须熔断打开")
    assert(err.status == 503 and err.code == "CIRCUIT_OPEN",
        "503/CIRCUIT_OPEN")
    assert(err.message == CONF.fallback_message,
        "返回可配置降级文案，不暴露内部细节")
    assert(err.state == "open", "状态应为 open")
end

cases["spec-traffic-S2 half-open probe after cooling"] = function()
    local clock = { now = 0 }
    local cb = breaker.new(CONF, function() return clock.now end)
    for i = 1, 20 do
        cb:allow("mcp-record")
        cb:on_result("mcp-record", false)
    end
    assert(cb:state("mcp-record") == "open", "先打开")
    clock.now = 31 -- 冷却 30s 后
    local probed = 0
    for _ = 1, 5 do
        if cb:allow("mcp-record") then
            probed = probed + 1
        end
    end
    assert(probed >= 1, "冷却期后应放行探测请求")
    assert(probed <= 2, "半开仅放行少量探测，got " .. probed)
    assert(cb:state("mcp-record") == "half_open", "应为半开状态")
end

cases["spec-traffic-S2 probe success closes breaker"] = function()
    local clock = { now = 0 }
    local cb = breaker.new(CONF, function() return clock.now end)
    for _ = 1, 20 do
        cb:allow("mcp-record")
        cb:on_result("mcp-record", false)
    end
    clock.now = 31
    assert(cb:allow("mcp-record"), "放行一次探测")
    cb:on_result("mcp-record", true) -- 探测成功
    assert(cb:state("mcp-record") == "closed", "探测成功应恢复关闭")
    assert(cb:allow("mcp-record"), "恢复后正常转发")
end

cases["spec-traffic-S2 probe failure reopens breaker"] = function()
    local clock = { now = 0 }
    local cb = breaker.new(CONF, function() return clock.now end)
    for _ = 1, 20 do
        cb:allow("mcp-record")
        cb:on_result("mcp-record", false)
    end
    clock.now = 31
    assert(cb:allow("mcp-record"), "放行一次探测")
    cb:on_result("mcp-record", false) -- 探测失败
    assert(cb:state("mcp-record") == "open", "探测失败应回到 open")
    assert(not cb:allow("mcp-record"), "继续快速失败")
end

cases["spec-traffic-S2 below threshold stays closed"] = function()
    local clock = { now = 0 }
    local cb = breaker.new(CONF, function() return clock.now end)
    -- 每 5 个 1 次失败（整体 20%）：任何 >=min_samples 的前缀
    -- 错误率都远低于 50% 阈值
    for i = 1, 20 do
        cb:allow("mcp-record")
        cb:on_result("mcp-record", i % 5 ~= 1)
    end
    assert(cb:state("mcp-record") == "closed", "40% 错误率不应熔断")
    assert(cb:allow("mcp-record"), "继续放行")
end

cases["spec-traffic-S2 half-open probe slot recovered after probe loss"] =
function()
    local clock = { now = 0 }
    local cb = breaker.new(CONF, function() return clock.now end)
    for _ = 1, 20 do
        cb:allow("mcp-record")
        cb:on_result("mcp-record", false)
    end
    clock.now = 31
    assert(cb:allow("mcp-record"), "冷却后放行一次探测")
    assert(not cb:allow("mcp-record"), "探测在飞时拒绝并发探测")
    -- 探测请求丢失（连接断开/超时未上报 on_result）：
    -- 超过一个 cooling 期后必须回收探测资格，否则永久卡死半开
    clock.now = 31 + 31
    local ok = cb:allow("mcp-record")
    assert(ok, "探测丢失超过 cooling 后须回收资格继续探测，不得永久卡死半开")
    cb:on_result("mcp-record", true)
    assert(cb:state("mcp-record") == "closed", "新探测成功后恢复")
end

return cases
