-- APISIX 插件壳（组 11 集成）：
-- 模块级接口供 APISIX 插件管理器加载；核心编排复用
-- src/apisix_agent_gateway.lua（数据面纯逻辑，本地 Lua 测试已覆盖）。
local core = require("apisix.core")
local AG = require("src.apisix_agent_gateway")
local rsa_verify = require("src.rsa_verify")

local schema = {
    type = "object",
    properties = {
        jwt_secret = { type = "string", minLength = 1 },
        -- 身份来源：secret（HS256 + 密钥 K，服务/Agent 路由）| jwt_payload
        -- （用户路由：RS256 由 APISIX 内置 jwt-auth 以 JWKS / 静态公钥验签，
        --   本插件只消费已验签载荷——不重复实现密码学，两套算法不混用）
        jwt_identity_from = { type = "string",
            enum = { "secret", "jwt_payload", "rs256" }, default = "secret" },
        -- 用户令牌验签公钥来源（JWKS 地址）——jwt_identity_from=rs256 时必填
        jwks_url = { type = "string" },
        mcp_id = { type = "string" },
        default_timeout = { type = "integer", minimum = 1 },
        -- 集成阶段内嵌策略（11.3 换 etcd 动态下发）
        mock_policy = { type = "object" },
        mock_credentials = {
            type = "array",
            items = { type = "object" },
        },
        rate = { type = "integer", minimum = 1 },
        burst = { type = "integer", minimum = 1 },
        -- unify-gateway（G5）：限流后端切换（redis = 多 worker/节点共享计数）
        backend = { type = "string", enum = { "memory", "redis" },
            default = "memory" },
        redis_host = { type = "string" },
        redis_port = { type = "integer", minimum = 1 },
        redis_password = { type = "string" },
        redis_prefix = { type = "string" },
        -- 11.3 etcd 动态下发：policy/credentials 从 etcd 拉取
        -- （/apisix/agent_gateway/{policy,credentials}/{mcp_id}）；
        -- 关闭时回退路由内嵌 mock（集成阶段桩）。
        policy_from_etcd = { type = "boolean" },
        credentials_from_etcd = { type = "boolean" },
        policy_ttl = { type = "integer", minimum = 1 },
        -- 11.4 真实控制面联调：L2 在线裁决 / credential/get 热路径 /
        -- 审计批量上报（log 阶段）。未配置时维持集成桩。
        control_plane_url = { type = "string" },
        internal_token = { type = "string" },
        cred_id = { type = "string" },
        -- 工作模式：mcp（默认 MCP 代理）/ auth（业务路由鉴权透传，unify-gateway）
        -- / sse（建流治理）/ sse_cancel（取消 API）
        mode = {
            type = "string",
            enum = { "mcp", "auth", "sse", "sse_cancel" },
            default = "mcp",
        },
        sse_per_user = { type = "integer", minimum = 1 },
        sse_heartbeat_interval = { type = "integer", minimum = 1 },
        sse_idle_timeout = { type = "integer", minimum = 1 },
        sse_total_timeout = { type = "integer", minimum = 1 },
    },
    -- jwt_secret 仅在 secret 身份来源下必填（rs256 模式由本插件以 JWKS 公钥验签）
    anyOf = {
        { required = { "jwt_secret" } },
        { required = { "jwt_identity_from" },
          properties = { jwt_identity_from = { enum = { "jwt_payload", "rs256" } } } },
    },
}

local _M = {
    version = 0.1,
    -- APISIX 的 priority 是「大者先执行」：本插件须**晚于**内置 jwt-auth(2510)
    -- 运行，才能读到 jwt-auth 验签后的载荷（ctx.jwt_auth_payload）。
    -- 故 priority 取小于 2510 的值（500）。
    priority = 500,
    name = "agent-gateway",
    schema = schema,
}

function _M.check_schema(conf)
    return core.schema.check(schema, conf)
end

-- worker 级缓存：核心编排器持有内存态（限流桶/熔断统计/审计缓冲）。
-- 按路由维度缓存：不同路由（不同 MCP）各持一份策略与熔断状态。
-- 生产部署时这些状态经 etcd/Redis 共享或下沉控制面。
local adapters = {}

-- worker 级 SSE 单例：取消注册表与并发计数跨路由/跨请求共享。
-- （单 worker 部署下即全局；多 worker 时下沉共享存储）
local WORKER_SSE
local function worker_sse()
    if not WORKER_SSE then
        local sg = require("src.sse_governance")
        WORKER_SSE = {
            reg = sg.new_cancel_registry(),
            conn_gov = sg.new_conn_governor({ per_user = 1 }),
        }
    end
    return WORKER_SSE
end

--- 控制面 HTTP POST（11.4）：APISIX 3.x 无 core.http，直接用
--- 内置 lua-resty-http；返回 res（含 status/body）或 nil, err。
local function cp_post(url, token, body_json, timeout)
    local http_lib = require("resty.http")
    local hc = http_lib.new()
    return hc:request_uri(url, {
        method = "POST",
        headers = {
            ["Content-Type"] = "application/json",
            ["X-Internal-Token"] = token or "",
        },
        body = body_json,
        timeout = timeout or 3000,
        keepalive_timeout = 60,
    })
end

--- 限流 Redis 客户端适配（G5）：resty.redis → 模块契约 eval(script, keys[], argv[])。
--- 连接失败返回 nil（调用方回退 memory 后端并告警）。
local unpack_fn = unpack or table.unpack
local function build_redis_client(conf)
    local redis_lib = require("resty.redis")
    local red = redis_lib:new()
    red:set_timeout(2000)
    local ok, err = red:connect(conf.redis_host or "127.0.0.1",
        conf.redis_port or 6379)
    if not ok then
        core.log.error("ratelimit redis connect failed: ", err)
        return nil
    end
    local pass = conf.redis_password
    if pass and pass ~= "" then
        local ok_auth = red:auth(pass)
        if not ok_auth then
            core.log.error("ratelimit redis auth failed")
            return nil
        end
    end
    return {
        eval = function(_, script, keys, argv)
            local args = { script, #keys }
            for i = 1, #keys do args[#args + 1] = keys[i] end
            for i = 1, #argv do args[#args + 1] = argv[i] end
            local res, eval_err = red:eval(unpack_fn(args))
            if not res then
                return nil, eval_err
            end
            return res
        end,
    }
end

local function build_conf(conf)
    local jwt = require("src.jwt_scope_auth")
    local gov = require("src.gov_ratelimit")
    local cb = require("src.circuit_breaker")
    local cache = require("src.policy_cache")
    local obs = require("src.obs_trace")
    local function build_ratelimit()
        if conf.backend == "redis" then
            local redis_rl = require("src.gov_ratelimit_redis")
            local client = build_redis_client(conf)
            if client then
                return redis_rl.new({
                    rate = conf.rate or 100,
                    burst = conf.burst or 100,
                    key_prefix = conf.redis_prefix
                        or ("rl:" .. (conf.mcp_id or conf.mode or "gw")),
                    redis = client,
                })
            end
            core.log.error("redis backend unavailable, fallback memory")
        end
        return gov.new({
            rate = conf.rate or 100,
            burst = conf.burst or 100,
        })
    end
    return {
        jwt = jwt.new({
            secret = conf.jwt_secret,
            identity_from = conf.jwt_identity_from or "secret",
            leeway = conf.jwt_leeway or 0,
        }),
        jwt_identity_from = conf.jwt_identity_from or "secret",
        jwks_url = conf.jwks_url,
        ratelimit = build_ratelimit(),
        circuit = cb.new({
            error_threshold = 0.5,
            min_samples = 5,
            cooling = 10,
        }),
        policy_cache = cache.new({ ttl = conf.policy_ttl or 60 }),
        policy_loader = function()
            if conf.policy_from_etcd then
                -- etcd 动态下发（11.3）：键不在/etcd 故障时 error，
                -- 缓存过期后 fail-safe 拦截（authz-S7）。
                -- core.etcd.get 成功结构：res.body.node.value（v3 适配后）
                local ok, res = pcall(core.etcd.get,
                    "/agent_gateway/policy/"
                        .. (conf.mcp_id or "default"))
                if ok and res and res.status == 200
                    and res.body and res.body.node
                    and res.body.node.value then
                    return res.body.node.value
                end
                local why = (not ok and tostring(res))
                    or (res and res.status or "nil")
                core.log.warn("policy etcd load failed: ", why)
                error("etcd policy unavailable: "
                    .. tostring(conf.mcp_id))
            end
            return conf.mock_policy
        end,
        obs = obs.new({}),
        l2_http_client = function(path, body)
            if not conf.control_plane_url then
                -- 集成桩：L2 在线裁决恒通过
                return true, { pass = true }
            end
            -- 11.4：真实控制面 POST /internal/authz/check
            local ok, res = pcall(cp_post,
                conf.control_plane_url .. path,
                conf.internal_token, core.json.encode(body))
            if ok and res and res.status == 200 then
                return true, core.json.decode(res.body)
            end
            return false, tostring(res)
        end,
        credentials_loader = function()
            if conf.control_plane_url and conf.cred_id then
                -- 11.4：credential/get 热路径（内存解密、明文即焚）
                local ok, res = pcall(cp_post,
                    conf.control_plane_url
                        .. "/internal/credential/get",
                    conf.internal_token,
                    '{"credId":"' .. conf.cred_id .. '"}')
                if ok and res and res.status == 200 then
                    local data = core.json.decode(res.body)
                    if data and data.secret then
                        return { { channel = "header",
                            name = "X-MCP-Token",
                            value = data.secret } }
                    end
                end
                -- 取不到 → nil（与「未配置凭证」的空列表区分开）：
                -- 业务路由据此拒绝转发，MCP 路径则按既有语义不注入
                return nil
            end
            if conf.credentials_from_etcd then
                local ok, res = pcall(core.etcd.get,
                    "/agent_gateway/credentials/"
                        .. (conf.mcp_id or "default"))
                if ok and res and res.status == 200
                    and res.body and res.body.node
                    and res.body.node.value then
                    return res.body.node.value
                end
                return {} -- 故障时不注入（凭证面不做可用性兜底）
            end
            return conf.mock_credentials or {}
        end,
        default_timeout = conf.default_timeout,
    }
end

--- 路由配置的指纹——配置变了必须重建 adapter。
---
--- 背景：adapter 按 route_id 缓存，若只按 route_id 命中，改了路由配置
--- （切验签方式 / 换 JWKS 地址 / 换共享密钥）仍会用**旧配置**，
--- 直到 worker 重启才生效——配置变更「看起来没生效」且静默沿用旧凭据。
local function conf_fingerprint(conf)
    return table.concat({
        tostring(conf.mode),
        tostring(conf.jwt_secret),
        tostring(conf.jwt_identity_from),
        tostring(conf.jwks_url),
        tostring(conf.mcp_id),
        tostring(conf.cred_id),
        tostring(conf.backend),
        tostring(conf.redis_host),
        tostring(conf.redis_port),
        tostring(conf.rate),
        tostring(conf.burst),
        tostring(conf.policy_from_etcd),
        tostring(conf.credentials_from_etcd),
    }, "|")
end

local function get_adapter(conf, ctx)
    local key = tostring(ctx and ctx.route_id or "default")
    local fingerprint = conf_fingerprint(conf)
    local cached = adapters[key]
    local a = cached and cached.adapter
    if a and cached.fingerprint ~= fingerprint then
        -- 配置已变：丢弃旧 adapter（否则静默沿用旧凭据）
        a = nil
    end
    if not a then
        a = AG.new(build_conf(conf))
        if conf.mode == "sse" or conf.mode == "sse_cancel" then
            -- SSE 状态（取消注册表/并发计数/治理器）必须 worker 级
            -- 跨路由共享：cancel API 路由要寻址 SSE 建流路由的句柄。
            local sg = require("src.sse_governance")
            a.conf.sse = sg.new({
                heartbeat_interval =
                    conf.sse_heartbeat_interval or 15,
                idle_timeout = conf.sse_idle_timeout or 30,
                total_timeout = conf.sse_total_timeout or 300,
            })
            a.conf.sse_conn_gov = worker_sse().conn_gov
            a.conf.sse_cancel_reg = worker_sse().reg
            a.conf.sse_cancel_upstream = function()
                -- 集成桩：真实上游断开由 proxy 层连接复用器实现
                local wsse = worker_sse()
                wsse.cancelled_upstreams =
                    (wsse.cancelled_upstreams or 0) + 1
            end
        end
        adapters[key] = { adapter = a, fingerprint = fingerprint }
    end
    return a
end

--- rewrite 阶段：预热用户令牌验签公钥（JWKS）。
---
--- rs256 身份来源下，验签需要用户中心的 JWKS 公钥。拉取是阻塞操作，
--- 故放在 rewrite 阶段（APISIX 的 openid-connect 同样在 rewrite 里做发现拉取）；
--- access 阶段的验签只读缓存，不做网络 I/O。
function _M.rewrite(conf, ctx)
    if (conf.jwt_identity_from or "secret") ~= "rs256" then
        return
    end
    if not conf.jwks_url then
        core.log.error("jwt_identity_from=rs256 须配置 jwks_url")
        return
    end
    local state = rsa_verify.cache_state()
    if state.url ~= conf.jwks_url or rsa_verify.cache_expired() then
        local ok, err = rsa_verify.warm(conf.jwks_url)
        if not ok then
            core.log.error("JWKS 预热失败: ", tostring(err))
        end
    end
end

function _M.access(conf, ctx)
    local adapter = get_adapter(conf, ctx)
    -- traceId 贯穿：优先透传客户端 X-Request-Id
    ctx.trace_id = core.request.header(ctx, "x-request-id")
        or ngx.var.request_id
    ctx.mcp_id = conf.mcp_id or "default"
    core.response.set_header("X-Trace-Id", ctx.trace_id)
    local mode = conf.mode or "mcp"
    if mode == "auth" then
        -- unify-gateway：业务路由鉴权透传（YiBot /user/* /chat/* /rag/*）
        adapter:access_auth(ctx)
        return
    end
    if mode == "sse" then
        -- 客户端透传流 ID（cancel API 可寻址），缺省 traceId
        ctx.sse_client_stream_id =
            core.request.header(ctx, "x-stream-id") or ctx.trace_id
        adapter:access_sse(ctx)
        return
    end
    if mode == "sse_cancel" then
        -- 取消目标流 ID 从 URI 尾段捕获：DELETE /agent/v1/sse/cancel/{id}
        local target = ngx.var.uri:match("sse/cancel/(.+)")
        adapter:cancel_sse(ctx, target)
        return
    end
    adapter:access(ctx)
end

--- 审计批量上报（11.4，audit-S1 数据面→控制面通道）：
--- log 阶段把 obs 内存事件映射为 ingest 报文（snake_case），
--- 上报成功后即焚本地队列（防重复）；失败仅告警不阻塞日志阶段。
local function report_audit(conf, adapter, ctx)
    if not conf.control_plane_url then
        return
    end
    local obs = adapter and adapter.conf and adapter.conf.obs
    if not obs or not obs.events or #obs.events == 0 then
        return
    end
    local events = {}
    for _, ev in ipairs(obs.events) do
        events[#events + 1] = {
            trace_id = ev.trace_id or ctx.trace_id,
            subject_type = "agent",
            subject_id = ev.subject
                or (ctx.identity and ctx.identity.agent_id),
            agent_id = ev.subject
                or (ctx.identity and ctx.identity.agent_id),
            mcp_id = ev.mcp_id or conf.mcp_id,
            tool_name = ev.tool_name,
            operate_type = ev.action or "mcp_call",
            result = (ev.status == "ok" or ev.status == "passed")
                and 1 or 0,
            error_msg = ev.code
                and (tostring(ev.code) .. ": "
                    .. tostring(ev.reason or ""))
                or tostring(ev.reason or ""),
        }
    end
    local payload = core.json.encode({
        shardId = "gw-" .. tostring(ngx.worker.id() or 0)
            .. "-" .. tostring(ctx and ctx.route_id or "r"),
        events = events,
    })
    -- log_by_lua 禁止 cosocket：置 0 延迟定时器异步上报
    -- （timer 上下文可用 cosocket；失败仅告警，不阻塞日志阶段）
    local ok_t, err_t = ngx.timer.at(0, function()
        local ok, err = pcall(cp_post,
            conf.control_plane_url .. "/internal/audit/ingest",
            conf.internal_token, payload)
        if not ok then
            core.log.warn("audit ingest failed: ", tostring(err))
        end
    end)
    if not ok_t then
        core.log.warn("audit timer failed: ", tostring(err_t))
    end
    obs.events = {} -- 即焚：已上报事件不再重复发送
end

function _M.log(conf, ctx)
    local adapter = adapters[tostring(ctx and ctx.route_id or "default")]
    if adapter then
        if ctx.sse_stream then
            adapter:log_sse(ctx)
            report_audit(conf, adapter, ctx)
            return
        end
        adapter:log(ctx)
        report_audit(conf, adapter, ctx)
    end
end

return _M
