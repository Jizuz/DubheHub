-- unify-gateway（红）auth 模式：业务路由鉴权透传——
-- JWT 鉴权 → 用户维度限流 → 剥离并注入身份头（外部伪造被覆盖）→ 透传（无报文/scope/凭证语义）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local AG = require("src.apisix_agent_gateway")

-- mock apisix.core（对齐 apisix_adapter_test 约定）
local function make_core(req_headers)
    local recorded = {
        req_headers = req_headers or {},
        exits = {}, set_headers = {}, audit_events = {}, rl_keys = {},
    }
    local core = {}
    core.request = {
        headers = function() return recorded.req_headers end,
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

local function build_token(claims)
    local jwt_auth = require("src.jwt_scope_auth")
    return jwt_auth.sign_for_test(claims, "auth-mode-secret")
end

local function make_adapter(recorded, ratelimit_result, credentials)
    local jwt = require("src.jwt_scope_auth")
    local obs = require("src.obs_trace")
    local conf = {
        jwt = jwt.new({ secret = "auth-mode-secret" }),
        credentials_loader = function()
            return credentials or {}
        end,
        ratelimit = {
            allow = function(_, key)
                recorded.rl_keys[#recorded.rl_keys + 1] = key
                if ratelimit_result then
                    return false, {
                        status = 429, code = "RATE_LIMITED",
                        code_space = "GATEWAY", message = "限流",
                        retry_after = 1,
                    }
                end
                return true
            end,
        },
        obs = obs.new({}),
    }
    recorded.obs_conf = conf.obs
    return AG.new(conf, recorded.core)
end

local cases = {}

local function user_token(sub)
    return build_token({
        sub = sub, exp = 1999999999, scopes = { "rights:" .. sub .. ":read", "kb:*:read" },
    })
end

cases["auth pass injects gateway identity headers"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-001"),
        ["X-User-Id"] = "evil-forged", -- 外部伪造值
    })
    local adapter = make_adapter(recorded, false)
    local ctx = { trace_id = "t-auth-1" }
    adapter:access_auth(ctx)

    assert(recorded.req_headers["X-User-Id"] == "u-001",
        "网关值应覆盖外部伪造: " .. tostring(recorded.req_headers["X-User-Id"]))
    assert(recorded.req_headers["X-User-Scopes"] == "rights:u-001:read,kb:*:read",
        "scopes 应以逗号拼接注入: "
        .. tostring(recorded.req_headers["X-User-Scopes"]))
    assert(ctx.forwarded, "auth 模式标记透传")
end

cases["auth mode injects shared credential to upstream"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-cred"),
    })
    local adapter = make_adapter(recorded, false, {
        { channel = "header", name = "X-MCP-Token", value = "shared-secret" },
    })
    local ctx = { trace_id = "t-auth-cred" }
    adapter:access_auth(ctx)

    assert(recorded.req_headers["X-MCP-Token"] == "shared-secret",
        "业务路由应注入共享凭证: " .. tostring(recorded.req_headers["X-MCP-Token"]))
    assert(ctx.forwarded, "注入成功后应透传")
end

cases["auth mode without credential config injects nothing"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-nocred"),
    })
    local adapter = make_adapter(recorded, false, nil)
    local ctx = { trace_id = "t-auth-nocred" }
    adapter:access_auth(ctx)

    assert(recorded.req_headers["X-MCP-Token"] == nil,
        "未配置凭证的路由不应注入凭证头")
    assert(ctx.forwarded, "未配置凭证时行为不变（仍透传）")
end

cases["auth mode denies when credential inject fails"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-credfail"),
    })
    local adapter = make_adapter(recorded, false, {
        { channel = "unknown-channel", name = "X-MCP-Token", value = "x" },
    })
    local ok = pcall(function()
        adapter:access_auth({ trace_id = "t-auth-cred-fail" })
    end)
    assert(not ok, "注入失败应中断请求")
    assert(#recorded.exits == 1 and recorded.exits[1].status == 502,
        "注入失败应 502: " .. tostring(recorded.exits[1] and recorded.exits[1].status))
    assert(recorded.exits[1].body.code == "CRED_INJECT_FAILED",
        "错误码 CRED_INJECT_FAILED: " .. tostring(recorded.exits[1].body.code))
end

cases["auth mode burns injected credential after request"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-burn"),
    })
    local adapter = make_adapter(recorded, false, {
        { channel = "header", name = "X-MCP-Token", value = "shared-secret" },
    })
    local ctx = { trace_id = "t-auth-burn" }
    adapter:access_auth(ctx)
    adapter:log(ctx)

    assert(ctx._req_view == nil or next(ctx._req_view.headers) == nil,
        "请求结束后应清除注入的凭证头")
    assert(ctx._secrets == nil, "请求结束后应清除凭证明文引用")
end

cases["auth reject missing token 401"] = function()
    local recorded = make_core({})
    local adapter = make_adapter(recorded, false)
    local ok, err = pcall(function()
        adapter:access_auth({ trace_id = "t-auth-2" })
    end)
    assert(not ok, "应 exit 中断")
    assert(#recorded.exits == 1 and recorded.exits[1].status == 401,
        "缺 token 应 401")
    assert(recorded.exits[1].body.code == "JWT_MISSING",
        "错误码 JWT_MISSING: " .. tostring(recorded.exits[1].body.code))
end

cases["auth rate limit uses user dimension"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-042"),
    })
    local adapter = make_adapter(recorded, false)
    adapter:access_auth({ trace_id = "t-auth-3" })
    assert(#recorded.rl_keys == 1 and recorded.rl_keys[1] == "user:u-042",
        "限流键应为 user:{sub}: " .. tostring(recorded.rl_keys[1]))
end

cases["auth rate limit exceeded 429"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-003"),
    })
    local adapter = make_adapter(recorded, true) -- ratelimit 恒拒
    local ok = pcall(function()
        adapter:access_auth({ trace_id = "t-auth-4" })
    end)
    assert(not ok, "应 exit 中断")
    assert(recorded.exits[1].status == 429
        and recorded.exits[1].body.code == "RATE_LIMITED",
        "超限应 429 RATE_LIMITED")
    -- 429 时不得注入身份头（请求被拒绝）
    assert(#recorded.set_headers == 0, "拒绝分支不应注入身份头")
end

cases["auth accepts agent token with service identity"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. build_token({
            sub = "agent-script-1", exp = 1999999999,
            scopes = { "kb:*:read" },
        }),
    })
    local adapter = make_adapter(recorded, false)
    adapter:access_auth({ trace_id = "t-auth-5" })
    assert(recorded.req_headers["X-User-Id"] == "agent-script-1",
        "服务身份同样可过 auth 路由（无用户上下文场景）")
    assert(recorded.rl_keys[1] == "user:agent-script-1")
end

cases["auth pass writes audit event"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-009"),
    })
    local adapter = make_adapter(recorded, false)
    adapter:access_auth({ trace_id = "t-auth-6" })
    local events = recorded.obs_conf.events or {}
    local found = false
    for _, ev in ipairs(events) do
        if ev.action == "auth_pass" and ev.subject == "u-009" then
            found = true
        end
    end
    assert(found, "auth_pass 审计事件应留痕")
end

-- unify-gateway（G6）：SSE 并发保护主键改用户维度优先
cases["sse conn governance keys user dimension first"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. user_token("u-777"),
    })
    local jwt = require("src.jwt_scope_auth")
    local obs = require("src.obs_trace")
    local acquire_keys = {}
    local conf = {
        jwt = jwt.new({ secret = "auth-mode-secret" }),
        ratelimit = { allow = function() return true end },
        obs = obs.new({}),
        sse_conn_gov = {
            acquire = function(_, key)
                acquire_keys[#acquire_keys + 1] = key
                return { ok = true }
            end,
        },
        sse = { new_stream = function(_, _key)
            return { request_id = "req-sse-1" } end },
        sse_cancel_reg = { register = function() end },
    }
    local adapter = AG.new(conf, recorded.core)
    adapter:access_sse({ trace_id = "t-sse-user" })
    assert(#acquire_keys == 1 and acquire_keys[1] == "u-777",
        "用户 token 建流并发键应为用户维度: " .. tostring(acquire_keys[1]))
end

cases["sse conn governance obo prefers user over agent"] = function()
    -- OBO（agent-token + 委托用户）：并发键应取 user_id（用户维度治理）
    local recorded = make_core({
        Authorization = "Bearer " .. build_token({
            sub = "agent-yibot", exp = 1999999999, scopes = { "kb:*:read" },
        }),
        ["X-On-Behalf-Of"] = user_token("u-888"),
    })
    local jwt = require("src.jwt_scope_auth")
    local obs = require("src.obs_trace")
    local acquire_keys = {}
    local conf = {
        jwt = jwt.new({ secret = "auth-mode-secret" }),
        ratelimit = { allow = function() return true end },
        obs = obs.new({}),
        sse_conn_gov = {
            acquire = function(_, key)
                acquire_keys[#acquire_keys + 1] = key
                return { ok = true }
            end,
        },
        sse = { new_stream = function(_, _key)
            return { request_id = "req-sse-3" } end },
        sse_cancel_reg = { register = function() end },
    }
    local adapter = AG.new(conf, recorded.core)
    adapter:access_sse({ trace_id = "t-sse-obo" })
    assert(acquire_keys[1] == "u-888",
        "OBO 场景并发键应为用户维度 user_id: " .. tostring(acquire_keys[1]))
end

cases["sse conn governance falls back to agent dimension"] = function()
    local recorded = make_core({
        Authorization = "Bearer " .. build_token({
            sub = "agent-bot-1", exp = 1999999999, scopes = { "kb:*:read" },
        }),
    })
    local jwt = require("src.jwt_scope_auth")
    local obs = require("src.obs_trace")
    local acquire_keys = {}
    local conf = {
        jwt = jwt.new({ secret = "auth-mode-secret" }),
        ratelimit = { allow = function() return true end },
        obs = obs.new({}),
        sse_conn_gov = {
            acquire = function(_, key)
                acquire_keys[#acquire_keys + 1] = key
                return { ok = true }
            end,
        },
        sse = { new_stream = function(_, _key)
            return { request_id = "req-sse-2" } end },
        sse_cancel_reg = { register = function() end },
    }
    local adapter = AG.new(conf, recorded.core)
    adapter:access_sse({ trace_id = "t-sse-agent" })
    assert(acquire_keys[1] == "agent-bot-1",
        "无用户上下文退化为服务身份维度: " .. tostring(acquire_keys[1]))
end

return cases
