-- jwt-scope-auth 插件核心（tasks 6.2）：
-- JWT HS256 验签 + 过期拒绝（sse-S2）+ OBO 委托模式取用户 Token scopes（authz-S6）。
-- 与 APISIX 解耦：headers 入参为普通 table，verify 结果为纯数据。
local sha256 = require("src.sha256")
local json = require("src.json")

local M = {}

local function err(status, code, message)
    return { status = status, code = code, message = message,
        audit = "authz_denied:jwt", code_space = "GATEWAY" }
end

local function b64url_decode(s)
    s = s:gsub("-", "+"):gsub("_", "/")
    local pad = (4 - #s % 4) % 4
    s = s .. string.rep("=", pad)
    local b64 =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    local lookup = {}
    for i = 1, #b64 do
        lookup[b64:sub(i, i)] = i - 1
    end
    local out = {}
    for i = 1, #s, 4 do
        local vals = {}
        for j = 0, 3 do
            vals[j + 1] = lookup[s:sub(i + j, i + j)] or 0
        end
        local n = vals[1] * 262144 + vals[2] * 4096 + vals[3] * 64
                + vals[4]
        out[#out + 1] = string.char(math.floor(n / 65536) % 256,
                math.floor(n / 256) % 256, n % 256)
    end
    local raw = table.concat(out)
    -- 1 个 '=' → 产出多 1 字节；2 个 '=' → 产出多 2 字节
    if pad == 1 then
        raw = raw:sub(1, #raw - 1)
    elseif pad == 2 then
        raw = raw:sub(1, #raw - 2)
    end
    return raw
end

local function verify_hs256(token, secret)
    local header_b, body_b, sig_b = token:match("^([%w%-_]+)%.([%w%-_]+)%.([%w%-_]+)$")
    if not header_b then
        return nil, "malformed"
    end
    local sig = b64url_decode(sig_b)
    local expect = sha256.hmac_sha256(secret,
            header_b .. "." .. body_b)
    if sig ~= expect then
        return nil, "signature"
    end
    local ok_hdr, header = pcall(json.decode, b64url_decode(header_b))
    if not ok_hdr or type(header) ~= "table"
            or header.alg ~= "HS256" then
        return nil, "header"
    end
    local ok_body, body = pcall(json.decode, b64url_decode(body_b))
    if not ok_body or type(body) ~= "table" then
        return nil, "payload"
    end
    return body
end

local function b64url_encode(raw)
    local b64 =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    local out = {}
    for i = 1, #raw, 3 do
        local b1, b2, b3 = raw:byte(i), raw:byte(i + 1), raw:byte(i + 2)
        local has2 = raw:byte(i + 1) ~= nil
        local has3 = raw:byte(i + 2) ~= nil
        b2 = b2 or 0
        b3 = b3 or 0
        local c1 = math.floor(b1 / 4) + 1
        local c2 = (b1 % 4) * 16 + math.floor(b2 / 16) + 1
        local c3 = (b2 % 16) * 4 + math.floor(b3 / 64) + 1
        local c4 = (b3 % 64) + 1
        local chunk = b64:sub(c1, c1) .. b64:sub(c2, c2)
        if has2 then
            chunk = chunk .. b64:sub(c3, c3)
        else
            chunk = chunk .. "="
        end
        if has3 then
            chunk = chunk .. b64:sub(c4, c4)
        else
            chunk = chunk .. "="
        end
        out[#out + 1] = chunk
    end
    return (table.concat(out):gsub("+", "-"):gsub("/", "_")
        :gsub("=+$", ""))
end

--- 测试/联调辅助：签发可被本模块验签的 HS256 Token。
function M.sign_for_test(claims, secret)
    local header_b = b64url_encode(json.encode(
        { alg = "HS256", typ = "JWT" }))
    local body_b = b64url_encode(json.encode(claims))
    local sig = sha256.hmac_sha256(secret, header_b .. "." .. body_b)
    return header_b .. "." .. body_b .. "." .. b64url_encode(sig)
end

function M.new(conf)
    assert(conf and conf.secret, "conf.secret 必填")
    local self = setmetatable({}, { __index = M })
    self.secret = conf.secret
    self.leeway = conf.leeway or 0
    self.now = conf.now or os.time
    return self
end

-- 解析并验签单个 Token；失败返回统一 401 错误。
function M:verify_token(token, kind)
    if not token or token == "" then
        return nil, err(401, "JWT_MISSING", kind .. " token 缺失")
    end
    local claims, why = verify_hs256(token, self.secret)
    if not claims then
        return nil, err(401, "JWT_BAD_SIGNATURE",
                kind .. " token 验签失败: " .. why)
    end
    local exp = tonumber(claims.exp)
    if exp == nil or exp + self.leeway < self.now() then
        return nil, err(401, "JWT_EXPIRED", kind .. " token 已过期")
    end
    return claims
end

function M:authenticate(headers)
    local authz = headers["Authorization"] or headers["authorization"]
    local agent_token = authz and authz:match("^Bearer%s+(%S+)$")
    local agent, aerr = self:verify_token(agent_token, "agent")
    if not agent then
        return false, aerr
    end
    local identity = {
        agent_id = agent.sub,
        agent_scopes = agent.scopes or {},
        scopes = agent.scopes or {},
        mode = "service",
    }
    local obo = headers["X-On-Behalf-Of"] or headers["x-on-behalf-of"]
    if obo and obo ~= "" then
        local user, uerr = self:verify_token(obo, "user")
        if not user then
            return false, uerr
        end
        -- 委托模式：数据权限以用户 Token scopes 为准（不被 Agent 扩大）
        identity.mode = "obo"
        identity.user_id = user.sub
        identity.scopes = user.scopes or {}
    end
    return true, identity
end

return M
