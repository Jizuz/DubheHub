-- 8.5（红）gov-ratelimit 重试强管控：L1 幂等查询指数退避重试（traffic-S3）、
-- L2 高危写零重发（traffic-S4）、参数控制面热更新（traffic-S5）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local retry = require("src.retry_governor")

local cases = {}

local QUERY_TOOL = { name = "search_records", retriable = true,
    max_retries = 2, backoff_base_ms = 100 }
local WRITE_TOOL = { name = "update_record", retriable = false }

cases["spec-traffic-S3 idempotent query retries with backoff"] =
function()
    local calls, sleeps = 0, {}
    local gov = retry.new({})
    local ok, res, trace = gov:execute(QUERY_TOOL, function()
        calls = calls + 1
        if calls < 3 then
            return false, { kind = "timeout" }
        end
        return true, { result = "ok" }
    end, function(ms)
        sleeps[#sleeps + 1] = ms
    end)
    assert(ok, "第三次成功后应返回成功")
    assert(calls == 3, "1 次 + 2 次重试 = 3 次转发: " .. calls)
    assert(res.result == "ok", "透传上游结果")
    assert(#sleeps == 2 and sleeps[1] == 100 and sleeps[2] == 200,
        "指数退避 100/200ms: " .. table.concat(sleeps, ","))
    assert(trace.retried == 2, "重试轨迹计入审计: " .. tostring(trace.retried))
end

cases["spec-traffic-S3 max retries exhausted fails"] = function()
    local calls = 0
    local gov = retry.new({})
    local ok = gov:execute(QUERY_TOOL, function()
        calls = calls + 1
        return false, { kind = "timeout" }
    end, function() end)
    assert(not ok, "全部重试耗尽应失败")
    assert(calls == 3, "初始 1 次 + max_retries=2 次重试: " .. calls)
end

cases["spec-traffic-S4 high-risk write never retried"] = function()
    local calls = 0
    local gov = retry.new({})
    local ok, res, trace = gov:execute(WRITE_TOOL, function()
        calls = calls + 1
        return false, { kind = "upstream_error", status = 500 }
    end, function()
        error("高危写不得进入退避等待")
    end)
    assert(not ok, "上游 500 应失败")
    assert(calls == 1, "上游收到的请求数必须为 1: " .. calls)
    assert(trace.retried == 0, "零重试")
    assert(trace.no_retry_reason == "non_retriable",
        "审计标记未重试原因")
end

cases["spec-traffic-S5 retry params hot reload"] = function()
    local calls = 0
    local gov = retry.new({})
    gov:reload({ tools = { search_records = { retriable = true,
        max_retries = 3, backoff_base_ms = 50 } } })
    local ok = gov:execute({ name = "search_records" }, function()
        calls = calls + 1
        return calls >= 4, nil
    end, function() end)
    assert(ok, "第 4 次调用成功（1+3 重试）")
    assert(calls == 4, "热更新后按 max_retries=3 重试: " .. calls)
end

cases["spec-traffic-S5 unknown tool defaults to no retry"] = function()
    local calls = 0
    local gov = retry.new({})
    local ok = gov:execute({ name = "unknown_tool" }, function()
        calls = calls + 1
        return false, { kind = "timeout" }
    end, function() end)
    assert(not ok and calls == 1, "未知工具默认不重试（fail-safe）")
end

return cases
