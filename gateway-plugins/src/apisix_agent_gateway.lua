-- APISIX 插件适配层（组 11.1 前置）：
-- 将数据面纯逻辑核心编排为单插件多阶段处理（access / log）。
-- core 经构造注入：真实部署传 apisix.core，测试传 mock。
-- 阶段职责：
--   access = JWT 鉴权 → 报文校验 → 限流 → 熔断 → 策略 → L1/L2 权限 → 凭证注入
--   log    = 调用审计留痕 + 凭证即焚（调用结束=上游响应完成）
local payload_validate = require("src.payload_validate")
local json = require("src.json")
local rsa_verify = require("src.rsa_verify")
local scope_authz = require("src.scope_authz")
local credential_inject = require("src.credential_inject")

local _M = {
    plugin_name = "agent-gateway",
    version = 0.1,
    priority = 500,
}
_M.__index = _M

local DEFAULT_CIRCUIT_ERR = {
    status = 503, code = "CIRCUIT_OPEN", code_space = "GATEWAY",
    message = "上游熔断中", audit = "circuit_open_fallback",
}

function _M.new(conf, core_api)
    local self = setmetatable({}, _M)
    self.conf = conf
    self.core = core_api or require("apisix.core")
    return self
end

--- 统一拒绝：标准化错误体（code + code_space + message + traceId）+ 审计。
--- 响应体不含堆栈/内部细节（mcp-proxy 拒绝分支标准化）。
function _M:_deny(ctx, e)
    e = e or {}
    self.conf.obs:audit({
        action = "gateway_deny",
        trace_id = ctx.trace_id,
        subject = ctx.identity and ctx.identity.agent_id,
        tool_name = ctx.tool,
        status = "denied",
        code = e.code or "GATEWAY_DENIED",
        reason = e.audit,
    })
    self.core.response.exit(e.status or 500, {
        code = e.code or "GATEWAY_DENIED",
        code_space = e.code_space or "GATEWAY",
        message = e.message,
        trace_id = ctx.trace_id,
    })
end

function _M:access(ctx)
    local c = self.conf
    local core_api = self.core
    -- 1) JWT 鉴权（服务模式 / OBO 委托模式）
    local ok_id, identity = c.jwt:authenticate(
        core_api.request.headers())
    if not ok_id then
        return self:_deny(ctx, identity)
    end
    ctx.identity = identity
    -- 2) MCP JSON-RPC 2.0 报文校验（非法不转发上游）
    local ok_pl, msg = payload_validate.validate_raw(
        core_api.request.get_body())
    if not ok_pl then
        return self:_deny(ctx, msg)
    end
    ctx.tool = msg.method
    ctx.params = msg.params or {}
    -- 3) 多维限流（agent 维度）
    local ok_rl, rlerr = c.ratelimit:allow(identity.agent_id)
    if not ok_rl then
        return self:_deny(ctx, rlerr)
    end
    -- 4) 熔断（mcp 服务维度）
    local ok_cb, cberr = c.circuit:allow(ctx.mcp_id or "default")
    if not ok_cb then
        return self:_deny(ctx, cberr or DEFAULT_CIRCUIT_ERR)
    end
    -- 5) 策略获取（缓存 + loader；过期且回源失败 fail-safe 拒绝 authz-S7）
    local policy = c.policy_cache:get_failsafe(
        "agent:" .. tostring(identity.agent_id), c.policy_loader)
    if not policy then
        return self:_deny(ctx, {
            status = 503, code = "POLICY_UNAVAILABLE",
            code_space = "GATEWAY",
            message = "策略不可用（fail-safe 拒绝）",
            audit = "policy_unavailable",
        })
    end
    -- 6) L1 本地裁决；L2 工具转在线裁决（fail-safe）
    local ok_l1, l1 = scope_authz.authorize_l1({
        policy = policy, tool = ctx.tool,
        params = ctx.params, identity = identity,
    })
    if ok_l1 then
        ctx.authz = l1
    elseif type(l1) == "table" and l1.needs_l2 then
        local ok_l2, l2 = scope_authz.authorize_l2({
            identity = identity, mcp_id = ctx.mcp_id,
            tool_name = ctx.tool, expected = l1.expected,
            trace_id = ctx.trace_id,
        }, c.l2_http_client)
        if not ok_l2 then
            return self:_deny(ctx, l2)
        end
        ctx.authz = l2
    else
        return self:_deny(ctx, l1)
    end
    -- 7) 凭证注入：明文仅存在于本次请求副本，log 阶段即焚。
    --    loader 可能返回持久配置表（etcd 路由配置），必须先拷贝，
    --    否则即焚会清掉配置源的 value，后续请求注入为空。
    local creds_src = c.credentials_loader(policy, ctx) or {}
    local creds = {}
    for i, cr in ipairs(creds_src) do
        creds[i] = {
            channel = cr.channel,
            name = cr.name,
            value = cr.value,
        }
    end
    local req_view = { headers = {} }
    local ok_inj = credential_inject.inject(req_view, creds)
    if not ok_inj then
        return self:_deny(ctx, {
            status = 502, code = "CRED_INJECT_FAILED",
            code_space = "GATEWAY",
            message = "凭证注入失败",
            audit = "credential_inject_failed",
        })
    end
    for name, value in pairs(req_view.headers) do
        core_api.request.set_header(ctx, name, value)
    end
    ctx._secrets = {}
    for _, cr in ipairs(creds) do
        ctx._secrets[#ctx._secrets + 1] = cr.value
        cr.value = nil
    end
    ctx._req_view = req_view
    ctx.forwarded = true
    -- 8) 工具级超时下发代理层（mcp-proxy 独立超时；真实 APISIX
    --    部署时映射为 upstream connect/send/read 三元组）
    local timeout = (policy.timeouts or {})[ctx.tool]
        or c.default_timeout
    if timeout then
        ctx.upstream_timeout = timeout
    end
end

--- log 阶段：成功调用审计 + 结果反馈熔断统计 + 明文凭证即焚。
function _M:log(ctx)
    local c = self.conf
    -- 上游结果：5xx 视为失败，反馈熔断统计（含超时快速失败场景）
    local ok_up = not (ctx.var and ctx.var.status
        and ctx.var.status >= 500)
    if ctx.forwarded then
        c.obs:audit({
            action = "mcp_call",
            trace_id = ctx.trace_id,
            subject = ctx.identity and ctx.identity.agent_id,
            tool_name = ctx.tool,
            status = ok_up and "ok" or "upstream_error",
            level = ctx.authz and ctx.authz.level,
        })
        if ctx.mcp_id then
            c.circuit:on_result(ctx.mcp_id, ok_up)
        end
    end
    if ctx._req_view and ctx._req_view.headers then
        for k in pairs(ctx._req_view.headers) do
            ctx._req_view.headers[k] = nil
        end
    end
    if ctx._secrets then
        for i in ipairs(ctx._secrets) do
            ctx._secrets[i] = nil
        end
        ctx._secrets = nil
    end
end

--- 注入共享凭证（业务路由）。
--- 与 MCP 路径同一套机制：凭证明文只存在于本次请求内存，请求结束即焚。
--- 返回 false 表示注入失败（凭证面不做可用性兜底 → fail-safe 拒绝转发）。
local function inject_shared_credential(ctx, c, core_api)
    if not c.credentials_loader then
        return true -- 未接入凭证面：行为不变
    end
    local ok_load, creds_src = pcall(c.credentials_loader, nil, ctx)
    if not ok_load then
        return false
    end
    if creds_src == nil then
        return false -- 配了凭证但取不到（控制面/金库不可用）→ 拒绝
    end
    if #creds_src == 0 then
        return true -- 未配置凭证：不注入
    end
    local creds = {}
    for i, cr in ipairs(creds_src) do
        creds[i] = { channel = cr.channel, name = cr.name, value = cr.value }
    end
    local req_view = { headers = {} }
    local ok_inj = credential_inject.inject(req_view, creds)
    if not ok_inj then
        return false
    end
    for name, value in pairs(req_view.headers) do
        core_api.request.set_header(ctx, name, value)
    end
    ctx._req_view = req_view
    ctx._secrets = {}
    for _, cr in ipairs(creds) do
        ctx._secrets[#ctx._secrets + 1] = cr.value
    end
    return true
end

--- auth 模式（unify-gateway）：业务路由鉴权透传——
--- JWT 鉴权 → 用户维度限流 → 剥离外部身份头并注入网关值（防伪造）
--- → 注入共享凭证（下游据此确认「请求来自网关」）→ 透传上游。
--- 不做报文校验/scope 判定（非 MCP 语义）；OBO 头若出现则按既有鉴权语义验签。
function _M:access_auth(ctx)
    local c = self.conf
    local core_api = self.core
    -- 1) JWT 鉴权（用户 token 或服务 token）
    -- 用户路由：RS256 由 APISIX 内置 jwt-auth 验签（JWKS / 静态公钥），
    -- 本层只消费已验签载荷（jwt_payload）；服务/Agent 路由：维持 HS256 + 密钥 K。
    local ok_id, identity
    if c.jwt_identity_from == "rs256" then
        -- 用户令牌：网关**自验签**（RS256 + JWKS 公钥，用户中心签发）
        -- 公钥只在 init/定时器里拉取（请求线程只读缓存，不做阻塞 I/O）。
        local headers = core_api.request.headers()
        local authz = headers["Authorization"] or headers["authorization"]
        local token = authz and authz:match("^Bearer%s+(%S+)$")
        local payload, verr
        if not token then
            verr = "user token 缺失"
        else
            local header = rsa_verify.header_of(token)
            if not header then
                verr = "令牌头非法"
            else
                local pem, perr = rsa_verify.pem_for_kid(c.jwks_url, header.kid)
                if not pem then
                    verr = perr
                else
                    payload, verr = rsa_verify.verify_rs256(token, pem)
                end
            end
        end
        if not payload then
            -- kid 未命中（新 kid 上线 / 轮换期）：异步刷新 JWKS，本次请求拒绝
            if ngx and ngx.timer and ngx.timer.at then
                ngx.timer.at(0, function()
                    rsa_verify.refresh(c.jwks_url)
                end)
            end
            return self:_deny(ctx, {
                status = 401, code = "JWT_INVALID",
                code_space = "GATEWAY", message = tostring(verr or "令牌校验失败"),
            })
        end
        ok_id, identity = c.jwt:identity_from_payload(payload, "user")
    elseif c.jwt_identity_from == "jwt_payload" then
        -- APISIX 内置 jwt-auth 的 store_in_ctx=true 把已验签载荷放在 ctx.jwt_auth_payload
        -- （ctx 字段，非 ctx.var）——APISIX 核心未提供 request.var，故无其它回退。
        local payload = ctx.jwt_auth_payload
        if type(payload) == "string" then
            local ok_json, decoded = pcall(json.decode, payload)
            payload = (ok_json and decoded) or nil
        end
        ok_id, identity = c.jwt:identity_from_payload(payload, "user")
    else
        ok_id, identity = c.jwt:authenticate(
            core_api.request.headers())
    end
    if not ok_id then
        return self:_deny(ctx, identity)
    end
    ctx.identity = identity
    -- 2) 用户维度限流（无用户上下文时退化为服务身份维度）
    local subject = identity.user_id or identity.agent_id
    local ok_rl, rlerr = c.ratelimit:allow("user:" .. tostring(subject))
    if not ok_rl then
        return self:_deny(ctx, rlerr)
    end
    -- 3) 身份头：网关值覆盖外部传入（同名头 set 即覆盖 → 伪造失效）
    core_api.request.set_header(ctx, "X-User-Id", tostring(subject))
    local scopes = identity.scopes or {}
    core_api.request.set_header(ctx, "X-User-Scopes",
        table.concat(scopes, ","))
    -- 4) 共享凭证：下游（RAG 引擎等）据此确认请求来自网关，
    --    并拒绝未经网关伪造的身份头——这是业务路由的防伪造一环。
    if not inject_shared_credential(ctx, c, core_api) then
        return self:_deny(ctx, {
            status = 502, code = "CRED_INJECT_FAILED",
            code_space = "GATEWAY", message = "共享凭证注入失败",
            audit = "credential_inject_failed",
        })
    end
    -- 5) 透传（无 scope/报文处理）
    ctx.forwarded = true
    c.obs:audit({
        action = "auth_pass",
        trace_id = ctx.trace_id,
        subject = subject,
        status = "ok",
    })
end

--- SSE 建流编排（11.2）：JWT 鉴权 → 并发上限 → 治理流绑定 + 取消句柄注册。
function _M:access_sse(ctx)
    local c = self.conf
    local ok_id, identity = c.jwt:authenticate(
        self.core.request.headers())
    if not ok_id then
        return self:_deny(ctx, identity)
    end
    ctx.identity = identity
    -- 并发保护（sse-S7，unify-gateway G6）：用户维度优先（OBO 委托下按真实用户计数），
    -- 无用户上下文退化为服务身份维度
    local conn_subject = identity.user_id or identity.agent_id
    local acq = c.sse_conn_gov:acquire(conn_subject)
    if not acq.ok then
        return self:_deny(ctx, acq.err)
    end
    -- 治理流状态（新连接绑定；心跳/超时状态机数据源）。
    -- 流主键：客户端透传 X-Stream-Id（cancel API 可寻址），缺省 traceId。
    ctx.sse_stream_key = ctx.sse_client_stream_id or ctx.trace_id
    ctx.sse_stream = c.sse:new_stream(ctx.sse_stream_key)
    ctx.sse_user = identity.agent_id
    c.sse_cancel_reg:register(ctx.sse_stream_key,
        c.sse_cancel_upstream or function() end)
    c.obs:audit({
        action = "sse_connect",
        trace_id = ctx.trace_id,
        subject = identity.agent_id,
        status = "ok",
    })
end

--- SSE log 阶段：断连等价取消（sse-S3）+ 句柄释放 + 并发归还 + 审计。
--- 重复调用幂等（cancel 只转发上游一次）。
function _M:log_sse(ctx)
    local c = self.conf
    if not ctx.sse_stream then
        return
    end
    local rid = ctx.sse_stream.request_id
    c.sse_cancel_reg:notify_downstream_closed(rid)
    c.sse_cancel_reg:release(rid)
    if ctx.sse_user then
        c.sse_conn_gov:release(ctx.sse_user)
    end
    c.obs:audit({
        action = "sse_terminated",
        trace_id = ctx.trace_id,
        subject = ctx.sse_user,
        status = "terminated",
        reason = "client_disconnected",
    })
    ctx.sse_stream = nil
end

--- SSE cancel API（sse-S4）：幂等取消 + 标准化终止事件响应。
function _M:cancel_sse(ctx, request_id)
    local c = self.conf
    local r = c.sse_cancel_reg:cancel(request_id)
    c.obs:audit({
        action = "sse_cancel_api",
        trace_id = ctx.trace_id,
        subject = request_id,
        status = r.already and "already" or "cancelled",
    })
    self.core.response.exit(200, {
        ok = r.ok,
        already = r.already,
        forwarded = r.forwarded,
        terminate_event = r.terminate_event,
    })
end

return _M
