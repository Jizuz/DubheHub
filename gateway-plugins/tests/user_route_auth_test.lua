-- 11.1（红）用户路由验签切换 RS256（JWKS / 静态公钥）：
-- 用户令牌由用户中心以 RS256 签发——验签交给 APISIX 内置 jwt-auth（不重复实现密码学），
-- 本插件只消费**已验签载荷**（ctx var jwt_payload）并取 sub / exp / scopes；
-- 服务/Agent 路由维持 HS256 + 密钥 K（两个签发权威不合并、两套算法不混用）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local AG = require("src.apisix_agent_gateway")

-- mock apisix.core（对齐 apisix_auth_mode_test 约定，额外提供 var(ctx, name)）
local function make_core(req_headers, vars)
    local recorded = {
        req_headers = req_headers or {},
        vars = vars or {},
        exits = {}, set_headers = {}, audit_events = {}, rl_keys = {},
    }
    local core = {}
    core.request = {
        headers = function() return recorded.req_headers end,
        var = function(_, name) return recorded.vars[name] end,
        set_header = function(_, name, value)
            recorded.set_headers[#recorded.set_headers + 1] = { name, value }
            recorded.req_headers[name] = value
        end,
    }
    core.response = {
        exit = function(status, body)
            recorded.exits[#recorded.exits + 1] = { status = status, body = body }
            error("__APISIX_EXIT__", 0)
        end,
    }
    core.log = {
        warn = function() end, error = function() end, info = function() end,
    }
    recorded.core = core
    return recorded
end

local function make_adapter(recorded, identity_from)
    local jwt = require("src.jwt_scope_auth")
    local obs = require("src.obs_trace")
    local conf = {
        jwt = jwt.new({ secret = "agent-secret-k" }),
        jwt_identity_from = identity_from or "secret",
        credentials_loader = function() return {} end,
        ratelimit = {
            allow = function(_, key)
                recorded.rl_keys[#recorded.rl_keys + 1] = key
                return true
            end,
        },
        obs = obs.new({}),
    }
    return AG.new(conf, recorded.core)
end

-- 用户中心签发的令牌载荷（已由 jwt-auth 以 RS256/JWKS 验签）
local function user_payload(sub, exp, scopes)
    return {
        sub = sub, exp = exp or 1999999999,
        scopes = scopes or { "rights:" .. sub .. ":read", "kb:*:read" },
        type = "access",
    }
end

local cases = {}

cases["jwt_payload 身份来源：无需 secret（网关只持公钥）"] = function()
    local jwt = require("src.jwt_scope_auth")
    -- 用户路由不配共享密钥：RS256 由 jwt-auth 验签，本层不持密钥
    local ok = pcall(function()
        return jwt.new({ identity_from = "jwt_payload" })
    end)
    assert(ok, "jwt_payload 模式不应要求 secret")

    -- 反之：secret 模式缺密钥必须失败（服务/Agent 路由不得无密钥放行）
    local failed = pcall(function()
        return jwt.new({ identity_from = "secret" })
    end)
    assert(not failed, "secret 模式缺 secret 必须报错")
end

cases["用户路由从已验签载荷取 sub/scopes 并注入身份头"] = function()
    local recorded = make_core({}, {})
    local adapter = make_adapter(recorded, "jwt_payload")
    -- jwt-auth 的 store_in_ctx=true：已验签载荷落在 ctx.jwt_auth_payload
    local ctx = { trace_id = "t-rs256-1",
        jwt_auth_payload = user_payload("u-rs256-001") }
    adapter:access_auth(ctx)

    assert(recorded.req_headers["X-User-Id"] == "u-rs256-001",
        "身份头应取自已验签载荷的 sub: " .. tostring(recorded.req_headers["X-User-Id"]))
    assert(recorded.req_headers["X-User-Scopes"] == "rights:u-rs256-001:read,kb:*:read",
        "scopes 应取自已验签载荷: " .. tostring(recorded.req_headers["X-User-Scopes"]))
    assert(ctx.forwarded, "auth 模式标记透传")
end

cases["用户路由载荷过期：拒绝"] = function()
    local recorded = make_core({}, {})
    local adapter = make_adapter(recorded, "jwt_payload")
    local ctx = { trace_id = "t-rs256-exp",
        jwt_auth_payload = user_payload("u-exp", 1000) }
    local ok = pcall(function() adapter:access_auth(ctx) end)

    assert(not ok, "过期载荷须被拒")
    assert(#recorded.exits == 1, "应有一次拒绝退出")
    assert(recorded.exits[1].status == 401, "过期须回 401")
end

cases["用户路由载荷缺 sub：拒绝"] = function()
    local recorded = make_core({}, {})
    local adapter = make_adapter(recorded, "jwt_payload")
    local ctx = { trace_id = "t-rs256-nosub",
        jwt_auth_payload = { exp = 1999999999, scopes = {} } }
    local ok = pcall(function() adapter:access_auth(ctx) end)

    assert(not ok, "缺 sub 的载荷须被拒")
    assert(#recorded.exits == 1 and recorded.exits[1].status == 401,
        "应回 401")
end

cases["用户路由无载荷：拒绝（jwt-auth 未放行时不得放行）"] = function()
    local recorded = make_core({}, {})
    local adapter = make_adapter(recorded, "jwt_payload")
    local ctx = { trace_id = "t-rs256-nopayload" }
    local ok = pcall(function() adapter:access_auth(ctx) end)

    assert(not ok, "无载荷须被拒")
    assert(#recorded.exits == 1 and recorded.exits[1].status == 401, "应回 401")
end

cases["服务/Agent 路由仍以 HS256 + 密钥 K 校验（两套算法不混用）"] = function()
    local jwt = require("src.jwt_scope_auth")
    local token = jwt.sign_for_test({
        sub = "agent-001", exp = 1999999999, scopes = { "mcp:x:read" },
    }, "agent-secret-k")
    local recorded = make_core({ Authorization = "Bearer " .. token })
    local adapter = make_adapter(recorded, "secret")
    local ctx = { trace_id = "t-hs256-agent" }
    adapter:access_auth(ctx)

    assert(recorded.req_headers["X-User-Id"] == "agent-001",
        "服务身份应照旧来自 HS256 验签: " .. tostring(recorded.req_headers["X-User-Id"]))
    assert(ctx.forwarded, "auth 模式标记透传")
end

cases["服务/Agent 路由用错密钥：拒绝（HS256 路径不被削弱）"] = function()
    local jwt = require("src.jwt_scope_auth")
    local token = jwt.sign_for_test({
        sub = "agent-bad", exp = 1999999999, scopes = {},
    }, "wrong-secret")
    local recorded = make_core({ Authorization = "Bearer " .. token })
    local adapter = make_adapter(recorded, "secret")
    local ctx = { trace_id = "t-hs256-bad" }
    local ok = pcall(function() adapter:access_auth(ctx) end)

    assert(not ok, "错密钥的令牌须被拒")
    assert(#recorded.exits == 1 and recorded.exits[1].status == 401, "应回 401")
end

return cases
