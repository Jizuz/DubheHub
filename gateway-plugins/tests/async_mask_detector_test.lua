-- 9.5（红）SSE 透传不改写 + 异步敏感检测旁路（masking-S2）：
-- 流内容逐字节一致；滑动窗口拼接检测命中写审计告警、不阻断。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local detector = require("src.async_mask_detector")

local cases = {}

local function new_det(on_hit)
    return detector.new({
        -- 身份证样例：6 位地区码 + 11 位数字 + 末位校验（Lua pattern 无 {n}，显式展开）
        patterns = { "110101%d%d%d%d%d%d%d%d%d%d%d[%dXx]" },
        window = 64,
        on_hit = on_hit,
    })
end

cases["spec-masking-S2 pass-through bytes unchanged"] = function()
    local d = new_det(function()
        error("透传不得触发改写路径")
    end)
    local chunks = { "data: {\"delta\":\"您好，",
        "证件号 11010119900307123X 请记录",
        "}\n\n", ": keepalive\n\n" }
    for i, c in ipairs(chunks) do
        local out = d:pass_through("trace-1", c)
        assert(out == chunks[i], "第 " .. i .. " 片必须逐字节一致")
    end
end

cases["spec-masking-S2 async hit writes audit without blocking"] =
function()
    local hits = {}
    local d = new_det(function(trace_id, info)
        hits[#hits + 1] = { trace_id = trace_id, info = info }
    end)
    d:pass_through("trace-2", "data: 证件号 11010119900307123X 已泄露\n")
    assert(#hits == 1, "命中应触发一次审计回调: " .. #hits)
    assert(hits[1].trace_id == "trace-2", "告警关联 traceId")
    assert(hits[1].info.text:find("11010119900307123X", 1, true),
        "告警含命中片段")
    -- 不阻断：后续 chunk 继续透传
    local out = d:pass_through("trace-2", "data: 继续\n")
    assert(out == "data: 继续\n", "检测命中后流不得被阻断")
end

cases["spec-masking-S2 cross-chunk match via sliding window"] =
function()
    local hits = {}
    local d = new_det(function(trace_id)
        hits[#hits + 1] = trace_id
    end)
    -- 敏感串被切在两个 chunk，单窗口无法整串看到
    d:pass_through("trace-3", "data: 证号 11010119")
    d:pass_through("trace-3", "900307123X 请注意\n")
    assert(#hits == 1, "跨分片拼接后应命中一次: " .. #hits)
end

cases["spec-masking-S2 no false hit on clean stream"] = function()
    local hits = {}
    local d = new_det(function()
        hits[#hits + 1] = true
    end)
    for _ = 1, 10 do
        d:pass_through("trace-4", "data: 普通内容 12345678abc\n\n")
    end
    assert(#hits == 0, "干净流不得误报: " .. #hits)
end

cases["spec-masking-S2 same text not re-reported each chunk"] =
function()
    local hits = {}
    local d = new_det(function()
        hits[#hits + 1] = true
    end)
    d:pass_through("trace-5", "data: 11010119900307123X\n")
    d:pass_through("trace-5", "data: 其他内容\n")
    d:pass_through("trace-5", "data: 11010119900307123X\n")
    -- 同一 trace 内重复命中样本做去重聚合（告警风暴防护）
    assert(#hits <= 2, "重复命中应去重聚合: " .. #hits)
end

return cases
