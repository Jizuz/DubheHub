-- 9.1（红）credential-inject：凭证注入 Header/meta 转发（mcp-S1）、
-- 调用后内存即焚与日志零明文（mcp-S3）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local ci = require("src.credential_inject")

local cases = {}

local function make_creds()
    -- 模拟每次调用从 vault 现取的新凭证（即焚后不复用同一份）
    return {
        { channel = "header", name = "X-MCP-Token",
            value = "mcp-tok-9f3a" },
        { channel = "meta", name = "apiKey", value = "sk-live-Zz9" },
    }
end

local function make_request()
    return {
        headers = { ["Content-Type"] = "application/json" },
        body = {
            jsonrpc = "2.0", id = 1, method = "query_record",
            params = { recordId = "R001234" },
        },
    }
end

cases["spec-mcp-S1 credentials injected into header and meta"] =
function()
    local req = make_request()
    local ok = ci.inject(req, make_creds())
    assert(ok, "注入应成功")
    assert(req.headers["X-MCP-Token"] == "mcp-tok-9f3a",
        "Header 通道注入")
    assert(req.body.params._meta.apiKey == "sk-live-Zz9",
        "JSON-RPC params._meta 通道注入")
    assert(req.body.params.recordId == "R001234",
        "原有业务参数不受影响")
end

cases["spec-mcp-S1 unknown channel fails closed"] = function()
    local req = make_request()
    local ok, err = ci.inject(req,
        { { channel = "cookie", name = "x", value = "v" } })
    assert(not ok, "未知注入通道必须拒绝（fail-safe）")
    assert(err and err.code, "返回标准化错误")
end

cases["spec-mcp-S3 burn after call: no plaintext residue"] =
function()
    local req = make_request()
    local saw_token = false
    local result = ci.with_credentials(req, make_creds(), function(r)
        saw_token = r.headers["X-MCP-Token"] == "mcp-tok-9f3a"
        return { ok = true }
    end)
    assert(result.ok, "转发回调结果透传")
    assert(saw_token, "转发期间凭证可见（否则无意义）")
    assert(req.headers["X-MCP-Token"] == nil,
        "调用后 Header 明文必须释放")
    assert(req.body.params._meta == nil,
        "调用后 meta 明文必须释放")
    assert(ci.residual_secrets() == 0,
        "模块内部不得残留明文凭证引用")
end

cases["spec-mcp-S3 logs contain zero plaintext"] = function()
    local masked = ci.mask_for_log(
        "forward to upstream with X-MCP-Token=mcp-tok-9f3a ok",
        { "mcp-tok-9f3a", "sk-live-Zz9" })
    assert(not masked:find("mcp-tok-9f3a", 1, true),
        "日志不得含 Header 凭证明文")
    assert(not masked:find("sk-live-Zz9", 1, true),
        "日志不得含 meta 凭证明文")
    assert(masked:find("***", 1, true), "掩码占位存在")
end

return cases
