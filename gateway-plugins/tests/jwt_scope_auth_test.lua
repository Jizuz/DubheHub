-- 6.1（红）jwt-scope-auth：JWT 验签、过期 401（sse-S2）、
-- OBO 模式取用户 Token scopes（authz-S6 委托语义）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local sha = require("src.sha256")
local jwt_auth = require("src.jwt_scope_auth")

local SECRET = "test-gateway-secret"
-- 极简 base64url 编码（3 字节→4 字符，无 padding）
local function encode_b64url(raw)
    local b64 =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    local chars = {}
    for i = 1, #raw, 3 do
        local a, b, c = raw:byte(i), raw:byte(i + 1), raw:byte(i + 2)
        local rem = #raw - i
        local n = a * 65536 + (rem >= 1 and b or 0) * 256
                + (rem >= 2 and c or 0)
        chars[#chars + 1] = b64:sub(math.floor(n / 262144) % 64 + 1,
                math.floor(n / 262144) % 64 + 1)
        chars[#chars + 1] = b64:sub(math.floor(n / 4096) % 64 + 1,
                math.floor(n / 4096) % 64 + 1)
        if rem >= 1 then
            chars[#chars + 1] = b64:sub(math.floor(n / 64) % 64 + 1,
                    math.floor(n / 64) % 64 + 1)
        end
        if rem >= 2 then
            chars[#chars + 1] = b64:sub(n % 64 + 1, n % 64 + 1)
        end
    end
    return table.concat(chars)
end

local function make_token(claims, secret)
    secret = secret or SECRET
    local json = require("src.json")
    local header = encode_b64url(json.encode({ alg = "HS256",
            typ = "JWT" }))
    local body = encode_b64url(json.encode(claims))
    local sig = encode_b64url(sha.hmac_sha256(secret,
            header .. "." .. body))
    return header .. "." .. body .. "." .. sig
end

local auth = jwt_auth.new({ secret = SECRET, leeway = 0 })

local cases = {}

cases["spec-sse-S2 valid token authenticates with scopes"] = function()
    local tok = make_token({ sub = "agent-1", typ = "agent",
        scopes = { "ehr:R001234:read" }, exp = os.time() + 600 })
    local ok, ident = auth:authenticate({ Authorization = "Bearer " .. tok })
    assert(ok, "合法 Token 必须通过")
    assert(ident.agent_id == "agent-1", "sub 应映射 agent_id")
    assert(ident.mode == "service", "无 OBO 头为服务模式")
    assert(ident.scopes[1] == "ehr:R001234:read", "scopes 必须提取")
end

cases["spec-sse-S2 expired token rejected with 401"] = function()
    local tok = make_token({ sub = "agent-1", typ = "agent",
        scopes = {}, exp = os.time() - 10 })
    local ok, err = auth:authenticate({ Authorization = "Bearer " .. tok })
    assert(not ok, "过期 Token 必须拒绝")
    assert(err.status == 401, "必须 401，got " .. tostring(err.status))
    assert(err.code == "JWT_EXPIRED", "错误码 JWT_EXPIRED")
end

cases["spec-sse-S2 bad signature rejected with 401"] = function()
    local tok = make_token({ sub = "agent-1", typ = "agent",
        scopes = {}, exp = os.time() + 600 }, "wrong-secret")
    local ok, err = auth:authenticate({ Authorization = "Bearer " .. tok })
    assert(not ok and err.status == 401, "签名不符必须 401")
    assert(err.code == "JWT_BAD_SIGNATURE", "错误码 JWT_BAD_SIGNATURE")
end

cases["spec-sse-S2 missing token rejected with 401"] = function()
    local ok, err = auth:authenticate({})
    assert(not ok and err.status == 401, "缺 Token 必须 401")
end

cases["spec-authz-S6 obo uses user token scopes not agent"] = function()
    local agent_tok = make_token({ sub = "agent-1", typ = "agent",
        scopes = { "ehr:*:read" }, exp = os.time() + 600 })
    local user_tok = make_token({ sub = "user-9", typ = "user",
        scopes = { "ehr:R001234:read" }, exp = os.time() + 600 })
    local ok, ident = auth:authenticate({
        Authorization = "Bearer " .. agent_tok,
        ["X-On-Behalf-Of"] = user_tok })
    assert(ok, "OBO 双 Token 合法必须通过")
    assert(ident.mode == "obo", "应识别为委托模式")
    assert(ident.agent_scopes[1] == "ehr:*:read", "agent scopes 保留")
    assert(#ident.scopes == 1 and ident.scopes[1] == "ehr:R001234:read",
        "数据权限 scopes 必须以用户 Token 为准，不得被 *:read 扩大")
end

cases["spec-authz-S6 obo with invalid user token rejected"] = function()
    local agent_tok = make_token({ sub = "agent-1", typ = "agent",
        scopes = {}, exp = os.time() + 600 })
    local bad_user = make_token({ sub = "user-9", typ = "user",
        scopes = {}, exp = os.time() - 5 })
    local ok, err = auth:authenticate({
        Authorization = "Bearer " .. agent_tok,
        ["X-On-Behalf-Of"] = bad_user })
    assert(not ok and err.status == 401,
        "OBO 用户 Token 非法必须 401（信任根校验不豁免）")
end

return cases
