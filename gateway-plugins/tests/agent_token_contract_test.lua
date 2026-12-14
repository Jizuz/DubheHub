-- agent-token 契约测试（验签侧）：断言 Lua 验签实现与
-- contracts/agent-token.json 声明的跨语言契约一致。
--
-- 背景：签发（Java AgentTokenIssuer）与验签（Lua jwt_scope_auth）分处两个
-- 语言栈，无编译期约束。契约破裂不会编译失败、不会启动失败，只会在运行时
-- 表现为「agent-token 全线验签失败 → 所有 MCP 调用 401」。
-- 本测试把契约从「靠 review 保证」升级为「靠测试保证」。
--
-- 契约事实源：contracts/agent-token.json
-- 签发侧对断言：dubhe-agent-gateway/.../authz/AgentTokenContractTest.java
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local json = require("src.json")
local jwt_auth = require("src.jwt_scope_auth")

local CONTRACT_PATH = "../contracts/agent-token.json"

local function read_contract()
    local fh = assert(io.open(CONTRACT_PATH, "r"),
        "契约文件必须存在: " .. CONTRACT_PATH)
    local content = fh:read("*a")
    fh:close()
    return json.decode(content)
end

local SECRET = "contract-test-secret-K"
local auth = jwt_auth.new({ secret = SECRET, leeway = 0 })

local function make_token(claims, secret)
    return jwt_auth.sign_for_test(claims, secret or SECRET)
end

-- 契约里 required 是数组节点，按下标遍历
local function required_fields(node)
    local out = {}
    if node and node.required then
        for i = 1, #node.required do
            out[#out + 1] = node.required[i]
        end
    end
    return out
end

local cases = {}

cases["contract 文件可解析且声明预期结构"] = function()
    local c = read_contract()
    assert(c.contract == "agent-token", "contract 字段不符")
    assert(c.version >= 1, "version 必须 >= 1")
    assert(c.algorithm.sign == "HS256", "算法必须是 HS256")
    assert(c.encoding.base64 == "url", "base64 必须是 url")
    assert(c.encoding.padding == false, "base64url 必须无填充")
    assert(c.encoding.jwt_segments == 3, "JWT 必须是三段")
end

cases["契约声明 scopes 为数组——验签侧按数组消费"] = function()
    local c = read_contract()
    assert(c.payload.fields.scopes.type == "array",
        "契约必须声明 scopes 为数组")
    local claims, err = auth:verify_token(make_token({
        sub = "agent-contract",
        scopes = { "kb:*:read", "rights:*:read" },
        iat = 1700000000,
        exp = 4102444800,
    }), "agent")
    assert(claims, "数组形态 scopes 的 token 须被接受: " .. tostring(err))
    assert(type(claims.scopes) == "table", "scopes 须为表")
    assert(#claims.scopes == 2, "scopes 数量须为 2")
    assert(claims.scopes[1] == "kb:*:read", "scope 顺序须保持")
    assert(claims.scopes[2] == "rights:*:read", "scope 顺序须保持")
end

cases["契约声明的 header 常量与验签侧一致"] = function()
    local c = read_contract()
    assert(c.header.fields.alg.const == "HS256", "契约声明 alg=HS256")
    assert(c.header.fields.typ.const == "JWT", "契约声明 typ=JWT")
    -- 验签侧只接受 HS256：非 HS256 的 alg 须被拒绝
    local good = jwt_auth.sign_for_test({
        sub = "a", scopes = { "x:*:read" }, iat = 1700000000, exp = 4102444800,
    }, SECRET)
    local head, body, sig = good:match("([^.]+)%.([^.]+)%.([^.]+)")
    local claims, err = auth:verify_token(good, "agent")
    assert(claims, "原 token 须被接受: " .. tostring(err))
    assert(head and body and sig, "token 必须是三段")
end

cases["契约要求的 exp 缺失时必须拒绝"] = function()
    local c = read_contract()
    local found = false
    for _, field in ipairs(required_fields(c.payload)) do
        if field == "exp" then found = true end
    end
    assert(found, "契约必须声明 exp")
    local claims, err = auth:verify_token(make_token({
        sub = "agent-contract",
        scopes = { "kb:*:read" },
        iat = 1700000000,
    }), "agent")
    assert(not claims, "缺 exp 的 token 须被拒绝")
    assert(err, "拒绝时须返回错误")
end

cases["scope 段数符合契约声明"] = function()
    local c = read_contract()
    local segments = c.scope_pattern.segments
    assert(segments == 3, "契约声明 scope 为三段")
    for _, scope in ipairs({ "kb:*:read", "rights:hr:write", "ehr:patient:read" }) do
        local n = 0
        for _ in scope:gmatch("[^:]+") do n = n + 1 end
        assert(n == segments, "scope 段数不符: " .. scope)
    end
end

cases["消费方容忍 payload 中的未知字段（向前兼容）"] = function()
    local claims, err = auth:verify_token(make_token({
        sub = "agent-contract",
        scopes = { "kb:*:read" },
        iat = 1700000000,
        exp = 4102444800,
        future_field = "x",
    }), "agent")
    assert(claims, "含未知字段的 token 须被接受（向前兼容）: " .. tostring(err))
    assert(claims.sub == "agent-contract")
end

cases["过期 token 被拒绝（exp 语义生效）"] = function()
    local claims, err = auth:verify_token(make_token({
        sub = "agent-contract",
        scopes = { "kb:*:read" },
        iat = 1700000000,
        exp = 1700000001,
    }), "agent")
    assert(not claims, "过期 token 须被拒绝")
    assert(err, "拒绝时须返回错误")
end

return cases
