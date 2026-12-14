-- 10.1（红）sse-governance 心跳与多级超时：
-- 心跳注释帧下发（sse-S5）、idle 判死不误杀慢首 token（sse-S6）、总超时。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local sg = require("src.sse_governance")

local cases = {}

local function make_gov(clock)
    return sg.new({
        heartbeat_interval = 15,
        idle_timeout = 30,
        total_timeout = 300,
        clock = function() return clock.now end,
    })
end

cases["spec-sse-S5 heartbeat frame when idle waiting"] = function()
    local clock = { now = 100 }
    local gov = make_gov(clock)
    local stream = gov:new_stream("req-hb")
    clock.now = 115 -- 到达心跳周期、无业务 chunk
    local action = gov:tick(stream)
    assert(action == "heartbeat",
        "空闲到达心跳周期应下发 : keepalive，got " .. tostring(action))
    assert(gov.heartbeat_frame == ": keepalive\n\n",
        "心跳为注释帧格式，不干扰业务事件解析")
end

cases["spec-sse-S5 no heartbeat right after business chunk"] =
function()
    local clock = { now = 100 }
    local gov = make_gov(clock)
    local stream = gov:new_stream("req-hb2")
    clock.now = 110
    gov:on_chunk(stream) -- 业务 chunk 到达
    clock.now = 114 -- 距上次 chunk 4s < 心跳周期
    local action = gov:tick(stream)
    assert(action == nil, "有近期业务 chunk 时不应发心跳")
end

cases["spec-sse-S6 slow first token not killed"] = function()
    local clock = { now = 0 }
    local gov = make_gov(clock)
    local stream = gov:new_stream("req-slow")
    -- 首 token 需 20s（< idle 30s）
    clock.now = 20
    gov:on_chunk(stream)
    assert(gov:tick(stream) ~= "close_idle", "20s 首 chunk 不应判死")
    -- 之后 chunk 间隔均 < 30s，全程存活
    for _, t in ipairs({ 35, 50, 64, 80 }) do
        clock.now = t
        gov:on_chunk(stream)
        assert(gov:tick(stream) ~= "close_idle",
            "间隔 <30s 的 chunk 间不得判死")
    end
    -- 某间隔超过 30s → idle 判死
    clock.now = 120
    local action = gov:tick(stream)
    assert(action == "close_idle", "间隔 40s 应按 idle 超时终止")
end

cases["spec-sse-S6 idle countdown from last chunk not connect"] =
function()
    local clock = { now = 0 }
    local gov = make_gov(clock)
    local stream = gov:new_stream("req-idle")
    clock.now = 10
    gov:on_chunk(stream)
    clock.now = 35 -- 距连接建立 35s，但距最后 chunk 仅 25s
    assert(gov:tick(stream) ~= "close_idle",
        "idle 计时应以最后 chunk 为基准，不误杀")
    clock.now = 41 -- 距最后 chunk 31s > 30s
    assert(gov:tick(stream) == "close_idle", "距最后 chunk 超 30s 判死")
end

cases["spec-sse-S6 total timeout enforced regardless of activity"] =
function()
    local clock = { now = 0 }
    local gov = make_gov(clock)
    local stream = gov:new_stream("req-total")
    for t = 10, 290, 10 do
        clock.now = t
        gov:on_chunk(stream) -- 全程活跃
        local a = gov:tick(stream)
        assert(a ~= "close_total" and a ~= "close_idle",
            "活跃期内不终止，got " .. tostring(a))
    end
    clock.now = 301 -- 超过总超时 300s
    assert(gov:tick(stream) == "close_total",
        "总超时兜底必须生效（防无限计费流）")
end

return cases
