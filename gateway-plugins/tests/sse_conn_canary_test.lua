-- 10.5（红）sse-governance 连接保护与分片校验：
-- 并发上限拒绝（sse-S7）、脏分片过滤（sse-S8）、灰度按新连接生效（sse-S9）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local sg = require("src.sse_governance")

local cases = {}

cases["spec-sse-S7 concurrent limit rejects new connection"] =
function()
    local gov = sg.new_conn_governor({ per_user = 2 })
    assert(gov:acquire("u-001").ok, "第 1 条连接放行")
    assert(gov:acquire("u-001").ok, "第 2 条连接放行")
    local r3 = gov:acquire("u-001")
    assert(not r3.ok, "第 3 条必须拒绝")
    assert(r3.err.status == 429 and r3.err.code == "CONN_LIMIT",
        "标准化错误 429/CONN_LIMIT")
    assert(gov:acquire("u-002").ok, "用户间配额隔离")
    gov:release("u-001")
    assert(gov:acquire("u-001").ok, "释放后可再接入")
end

cases["spec-sse-S8 dirty chunk filtered not forwarded"] = function()
    local ok_chunks, dropped = {}, 0
    local stream = {
        emit = function(_, c) ok_chunks[#ok_chunks + 1] = c end,
    }
    local inputs = {
        "data: {\"delta\":\"a\"}\n\n",      -- 合法
        "\x00\x01garbage\x02",              -- 非法控制字符分片
        "event: message\ndata: b\n\n",      -- 合法
        "not a sse line at all",            -- 非法裸文本
        ": comment\n\n",                    -- 合法注释
    }
    for _, c in ipairs(inputs) do
        if not sg.filter_chunk(stream, c) then
            dropped = dropped + 1
        end
    end
    assert(#ok_chunks == 3, "合法分片顺序透传: " .. #ok_chunks)
    assert(ok_chunks[1] == inputs[1] and ok_chunks[2] == inputs[3]
        and ok_chunks[3] == inputs[5], "内容与顺序不受影响")
    assert(dropped == 2, "2 条脏分片被过滤: " .. dropped)
end

cases["spec-sse-S8 tab does not exempt other control characters"] =
function()
    local emitted = {}
    local stream = { emit = function(_, c) emitted[#emitted + 1] = c end }
    -- 行内含 \t 同时含 \x01：不得因 \t 出现而豁免其他控制字符
    local ok = sg.filter_chunk(stream, "data: a\tb\x01\n\n")
    assert(not ok, "含 \\t 的行不得豁免其他控制字符（\\x01 须拒绝整片）")
    assert(#emitted == 0, "脏分片不得下发")
end

cases["spec-sse-S8 tab in field value and trailing CR are legal"] =
function()
    local emitted = {}
    local stream = { emit = function(_, c) emitted[#emitted + 1] = c end }
    -- SSE 规范：字段值允许 \t；CRLF 分隔符按 \n 分行后行尾 \r 合法
    local ok = sg.filter_chunk(stream, "data: hello\tworld\r\n\n")
    assert(ok, "字段值 \\t 与行尾 CR 均为合法 SSE 内容")
    assert(#emitted == 1 and emitted[1] == "data: hello\tworld\r\n\n",
        "合法分片须原样透传")
end


cases["spec-sse-S9 canary binds version at connect time"] =
function()
    local seq = { 0.05, 0.95 } -- v1 桶 [0,90)、v2 桶 [90,100)
    local i = 0
    local canary = sg.new_canary({
        weights = { v1 = 90, v2 = 10 },
        rng = function()
            i = i + 1
            return seq[i]
        end,
    })
    local gov = sg.new({ clock = function() return 0 end })
    local s1 = gov:new_stream("r1")
    assert(canary:bind(s1) == "v1", "rng=0.05 落入 v1 的 90% 桶")
    -- 灰度规则更新（v2 提到 50%），存量连接不迁移
    canary:reload({ v1 = 50, v2 = 50 })
    assert(s1.version == "v1", "存量连接继续在 v1 直至自然结束")
    local s2 = gov:new_stream("r2")
    assert(canary:bind(s2) == "v2", "rng=0.95 按新规则落 v2 桶")
end

cases["spec-sse-S9 canary distribution approximates weights"] =
function()
    local rng_state = { seed = 12345 }
    local canary = sg.new_canary({
        weights = { v1 = 80, v2 = 20 },
        rng = function()
            -- 线性同余伪随机（测试用）
            rng_state.seed = (rng_state.seed * 1103515245 + 12345)
                % 2147483648
            return rng_state.seed / 2147483648
        end,
    })
    local gov = sg.new({ clock = function() return 0 end })
    local v2 = 0
    local n = 2000
    for k = 1, n do
        local s = gov:new_stream("r" .. k)
        if canary:bind(s) == "v2" then
            v2 = v2 + 1
        end
    end
    local ratio = v2 / n
    assert(ratio > 0.15 and ratio < 0.25,
        "20% 灰度比例误差在容差内: " .. ratio)
end

return cases
