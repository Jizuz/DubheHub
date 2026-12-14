-- 6.3（红）payload-validate：非法 JSON-RPC 报文拒绝（mcp-S2）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local validator = require("src.payload_validate")
local json = require("src.json")

local cases = {}

cases["spec-mcp-S2 valid jsonrpc message passes"] = function()
    local ok, v = validator.validate(json.decode([[
        {"jsonrpc":"2.0","id":7,"method":"tools/call",
         "params":{"name":"query_record","arguments":{"recordId":"R001234"}}}
    ]]))
    assert(ok, "合法 JSON-RPC 必须通过: " .. tostring(v and v.message))
    assert(v.method == "tools/call", "应提取 method")
end

cases["spec-mcp-S2 missing jsonrpc or id rejected"] = function()
    local ok, err = validator.validate(json.decode(
            [[{"id":1,"method":"tools/call"}]]))
    assert(not ok, "缺 jsonrpc 必须拒绝")
    assert(err.status == 400 and err.code == "MCP_PAYLOAD_INVALID",
        "统一 400/MCP_PAYLOAD_INVALID")

    ok, err = validator.validate(json.decode(
            [[{"jsonrpc":"2.0","method":"tools/call"}]]))
    assert(not ok, "缺 id 必须拒绝")
    assert(err.status == 400, "缺 id 400")

    ok, err = validator.validate(json.decode(
            [[{"jsonrpc":"1.0","id":1,"method":"tools/call"}]]))
    assert(not ok, "jsonrpc 版本非 2.0 必须拒绝")
end

cases["spec-mcp-S2 malformed method or params rejected"] = function()
    local ok, err = validator.validate(json.decode(
            [[{"jsonrpc":"2.0","id":1,"method":42}]]))
    assert(not ok and err.code == "MCP_PAYLOAD_INVALID",
        "method 非字符串必须拒绝")

    ok, err = validator.validate(json.decode(
            [[{"jsonrpc":"2.0","id":1,"method":"tools/call","params":"x"}]]))
    assert(not ok and err.code == "MCP_PAYLOAD_INVALID",
        "params 非对象/数组必须拒绝")

    ok = validator.validate(json.decode(
            [[{"jsonrpc":"2.0","id":1,"method":"tools/call",
               "params":{"name":"query_record"}}]]))
    assert(ok, "params 为对象必须通过")
end

cases["spec-mcp-S2 malformed raw body rejected"] = function()
    local ok, err = validator.validate_raw("{not json")
    assert(not ok and err.status == 400,
        "非 JSON 原文必须 400")
    local ok2, err2 = validator.validate_raw(nil)
    assert(not ok2 and err2.status == 400, "空 body 必须 400")
end

return cases
