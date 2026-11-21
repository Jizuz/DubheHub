-- 最小 JSON 编解码器（零依赖，Lua 5.4）。
-- decode：null → json.null 哨兵；encode：table=object/array 自动识别。
local json = {}

json.null = setmetatable({}, {
    __tostring = function() return "json.null" end,
})

local function skip_ws(s, i)
    while i <= #s and s:sub(i, i):match("[%s]") do
        i = i + 1
    end
    return i
end

local function decode_value(s, i)
    i = skip_ws(s, i)
    local c = s:sub(i, i)
    if c == "{" then
        local obj = {}
        i = skip_ws(s, i + 1)
        if s:sub(i, i) == "}" then
            return obj, i + 1
        end
        while true do
            i = skip_ws(s, i)
            local key, j = decode_value(s, i)
            assert(type(key) == "string", "object key 必须为字符串")
            i = skip_ws(s, j)
            assert(s:sub(i, i) == ":", "期望 ':'")
            local val
            val, i = decode_value(s, i + 1)
            obj[key] = val
            i = skip_ws(s, i)
            local sep = s:sub(i, i)
            assert(sep == "," or sep == "}",
                "期望 ',' 或 '}' 于位置 " .. i)
            i = i + 1
            if sep == "}" then
                return obj, i
            end
        end
    elseif c == "[" then
        local arr = {}
        i = skip_ws(s, i + 1)
        if s:sub(i, i) == "]" then
            return arr, i + 1
        end
        while true do
            local val
            val, i = decode_value(s, i)
            arr[#arr + 1] = val
            i = skip_ws(s, i)
            local sep = s:sub(i, i)
            assert(sep == "," or sep == "]",
                "期望 ',' 或 ']' 于位置 " .. i)
            i = i + 1
            if sep == "]" then
                return arr, i
            end
        end
    elseif c == '"' then
        local out = {}
        i = i + 1
        while true do
            local ch = s:sub(i, i)
            assert(ch ~= "", "字符串未闭合")
            if ch == "\\" then
                local esc = s:sub(i + 1, i + 1)
                local map = { n = "\n", t = "\t", r = "\r",
                    b = "\b", f = "\f", ['"'] = '"', ["\\"] = "\\",
                    ["/"] = "/" }
                if esc == "u" then
                    local code = tonumber(s:sub(i + 2, i + 5), 16)
                    assert(code, "非法 \\u 转义")
                    out[#out + 1] = utf8.char(code)
                    i = i + 6
                else
                    out[#out + 1] = map[esc] or esc
                    i = i + 2
                end
            elseif ch == '"' then
                return table.concat(out), i + 1
            else
                out[#out + 1] = ch
                i = i + 1
            end
        end
    elseif s:sub(i, i + 3) == "true" then
        return true, i + 4
    elseif s:sub(i, i + 4) == "false" then
        return false, i + 5
    elseif s:sub(i, i + 3) == "null" then
        return json.null, i + 4
    else
        local num = s:match("^%-?%d+%.?%d*[eE]?[+-]?%d*", i)
        assert(num, "非法 JSON 于位置 " .. i)
        return tonumber(num), i + #num
    end
end

function json.decode(s)
    assert(type(s) == "string", "decode 入参必须为字符串")
    local val, i = decode_value(s, 1)
    assert(skip_ws(s, i) > #s, "JSON 尾部有残余字符")
    return val
end

local function is_array(t)
    local n = 0
    for _ in pairs(t) do
        n = n + 1
    end
    return n == #t and n > 0 or (n == 0 and #t == 0 and false)
end

function json.encode(v)
    local t = type(v)
    if v == json.null or v == nil then
        return "null"
    elseif t == "boolean" then
        return tostring(v)
    elseif t == "number" then
        return string.format("%.14g", v)
    elseif t == "string" then
        return '"' .. v:gsub('[%c"\\]', function(c)
            local map = { ['"'] = '\\"', ["\\"] = "\\\\", ["\n"] = "\\n",
                ["\t"] = "\\t", ["\r"] = "\\r" }
            return map[c] or string.format("\\u%04x", c:byte())
        end) .. '"'
    elseif t == "table" then
        if is_array(v) then
            local out = {}
            for i = 1, #v do
                out[i] = json.encode(v[i])
            end
            return "[" .. table.concat(out, ",") .. "]"
        end
        local out = {}
        for k, val in pairs(v) do
            out[#out + 1] = json.encode(tostring(k)) .. ":"
                    .. json.encode(val)
        end
        return "{" .. table.concat(out, ",") .. "}"
    end
    error("无法编码类型: " .. t)
end

return json
