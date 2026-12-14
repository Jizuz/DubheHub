-- 11.1（红）APISIX 插件适配层：
-- 把数据面纯逻辑核心编排为单插件多阶段（access/log），
-- mock apisix.core 验证端到端行为（mcp-proxy S1/S2/S3/S4 场景）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

-- ── mock apisix.core（先注入再 require 适配层）──
local function make_core(req_headers, req_body)
    local recorded = {
        req_headers = req_headers or {},
        req_body = req_body,
        exits = {}, logs = {}, forwarded = nil,
    }
    local core = {}
    core.request = {
        headers = function() return recorded.req_headers end,
        get_body = function() return recorded.req_body end,
        -- 与真实 APISIX 签名一致：set_header(ctx, name, value)
        set_header = function(_, name, value)
            recorded.req_headers[name] = value
        end,
    }
    core.response = {
        exit = function(status, body)
            recorded.exits[#recorded.exits + 1] =
                { status = status, body = body }
            -- 模拟 APISIX 真实语义：exit 中断后续处理（level 0 不加位置前缀）
            error("__APISIX_EXIT__", 0)
        end,
    }
    core.log = {
        warn = function(...) recorded.logs[#recorded.logs + 1] = ... end,
        error = function(...) recorded.logs[#recorded.logs + 1] = ... end,
        info = function(...) recorded.logs[#recorded.logs + 1] = ... end,
    }
    core.upstream = {
        set_forwarded = function(_, req)
            recorded.forwarded = req
        end,
    }
    return core, recorded
end

local function build_jwt(claims, secret)
    local jwt_auth = require("src.jwt_scope_auth")
    -- 测试辅助：借被测模块的签名实现构造可验签 Token
    return jwt_auth.sign_for_test(claims, secret)
end

local cases = {}

-- 标准场景策略：query_record=L1 读；update_record=L2 高危写
local POLICY = {
    version = 3,
    timeouts = { query_record = 3, update_record = 5 },
    tools = {
        query_record = {
            level = "L1",
            required_scopes = { "ehr:{owner}:read" },
            owner_param = "recordId",
            sensitive_fields = { "idCard", "phone" },
        },
        update_record = {
            level = "L2",
            required_scopes = { "ehr:{owner}:write" },
            owner_param = "recordId",
        },
    },
}

local function make_conf(core)
    local jwt = require("src.jwt_scope_auth")
    local gov = require("src.gov_ratelimit")
    local cb = require("src.circuit_breaker")
    local cache = require("src.policy_cache")
    local obs = require("src.obs_trace")
    local AG = require("src.apisix_agent_gateway")
    -- 注意：local 作用域从声明语句之后开始，闭包内引用 conf
    -- 必须在 conf 声明完成后再挂载（否则捕获到 nil 全局）。
    local conf = {
        jwt = jwt.new({ secret = "test-secret",
            now = function() return 1700000000 end }),
        ratelimit = gov.new({ rate = 100, burst = 100 }),
        circuit = cb.new({ threshold = 0.5, min_samples = 5,
            cooldown = 10 }, function() return 0 end),
        policy_cache = cache.new({ ttl = 60 }),
        policy_loader = function() return POLICY end,
        obs = obs.new({ clock = function() return 1700000000 end }),
        credentials_loader = function()
            return { { channel = "header", name = "X-MCP-Token",
                value = "mcp-tok-9f3a" } }
        end,
    }
    conf.l2_http_client = function(url, body)
        conf.l2_calls = conf.l2_calls or {}
        conf.l2_calls[#conf.l2_calls + 1] =
            { url = url, body = body }
        return true, { pass = true }
    end
    local adapter = AG.new(conf, core)
    return adapter, conf
end

local function run_access(adapter, ctx)
    local ok, err = pcall(function()
        adapter:access(ctx or { trace_id = "trace-e2e-1" })
    end)
    if err ~= nil and err ~= "__APISIX_EXIT__" then
        error(err) -- 非 exit 的真实错误
    end
    return ok
end

cases["spec-mcp-proxy-S1 happy path forwards with credentials"] =
function()
    local token = build_jwt({
        sub = "agent-1", exp = 1700003600,
        scopes = { "ehr:*:read" },
    }, "test-secret")
    local core, rec = make_core(
        { Authorization = "Bearer " .. token },
        '{"jsonrpc":"2.0","id":1,"method":"query_record",'
            .. '"params":{"recordId":"R001234"}}')
    local adapter = make_conf(core)
    local ctx = { trace_id = "trace-e2e-1" }
    run_access(adapter, ctx)
    assert(#rec.exits == 0, "合法调用不得 exit，got " .. #rec.exits)
    assert(rec.req_headers["X-MCP-Token"] == "mcp-tok-9f3a",
        "凭证必须注入上游 Header")
    -- log 阶段：审计留痕 + 即焚
    adapter:log(ctx)
    local evs = adapter.conf.obs:by_trace("trace-e2e-1")
    assert(#evs >= 1, "调用审计落盘")
    assert(evs[1].tool_name == "query_record"
        and evs[1].status == "ok", "审计字段完整")
    local residual =
        require("src.credential_inject").residual_secrets()
    assert(residual == 0, "即焚后内存零残留: " .. residual)
end

cases["spec-mcp-proxy-S3 missing token rejected 401 standardized"] =
function()
    local core, rec = make_core(
        {}, '{"jsonrpc":"2.0","id":1,"method":"query_record",'
            .. '"params":{"recordId":"R001234"}}')
    local adapter = make_conf(core)
    run_access(adapter, { trace_id = "trace-e2e-2" })
    assert(#rec.exits == 1, "拒绝分支必须 exit 一次")
    local e = rec.exits[1]
    assert(e.status == 401 and e.body.code == "JWT_MISSING",
        "401/JWT_MISSING, got " .. e.status .. "/"
        .. tostring(e.body and e.body.code))
    assert(e.body.trace_id == "trace-e2e-2",
        "标准化错误必须携带 traceId")
    assert(e.body.stack == nil, "无堆栈泄露")
    adapter:log({ trace_id = "trace-e2e-2" })
    local evs = adapter.conf.obs:by_trace("trace-e2e-2")
    assert(#evs == 1 and evs[1].action == "gateway_deny",
        "拒绝动作写审计")
end

cases["spec-mcp-proxy-S2 malformed rpc payload rejected 400"] =
function()
    local token = build_jwt(
        { sub = "agent-1", exp = 1700003600,
            scopes = { "ehr:*:read" } },
        "test-secret")
    local core, rec = make_core(
        { Authorization = "Bearer " .. token },
        '{"method":"query_record"}') -- 缺 jsonrpc/id
    local adapter = make_conf(core)
    run_access(adapter, { trace_id = "trace-e2e-3" })
    local e = rec.exits[1]
    assert(e.status == 400 and e.body.code == "MCP_PAYLOAD_INVALID",
        "400/MCP_PAYLOAD_INVALID, got " .. e.status)
    assert(rec.forwarded == nil, "非法报文不得转发上游")
end

cases["spec-mcp-proxy-S4 scope miss denied standardized"] =
function()
    local token = build_jwt(
        { sub = "agent-1", exp = 1700003600,
            scopes = { "billing:*:read" } },
        "test-secret") -- 无 ehr scope
    local core, rec = make_core(
        { Authorization = "Bearer " .. token },
        '{"jsonrpc":"2.0","id":1,"method":"query_record",'
            .. '"params":{"recordId":"R001234"}}')
    local adapter = make_conf(core)
    run_access(adapter, { trace_id = "trace-e2e-4" })
    local e = rec.exits[1]
    assert(e.status == 403 and e.body.code == "AUTHZ_SCOPE_MISS",
        "403/AUTHZ_SCOPE_MISS, got " .. e.status)
    assert(e.body.trace_id == "trace-e2e-4", "拒绝含 traceId")
end

cases["spec-mcp-proxy L2 tool goes through online check"] =
function()
    local token = build_jwt(
        { sub = "agent-1", exp = 1700003600,
            scopes = { "ehr:*:write" } },
        "test-secret")
    local core, rec = make_core(
        { Authorization = "Bearer " .. token },
        '{"jsonrpc":"2.0","id":1,"method":"update_record",'
            .. '"params":{"recordId":"R001234"}}')
    local adapter, conf = make_conf(core)
    run_access(adapter, { trace_id = "trace-e2e-5" })
    assert(#rec.exits == 0, "L2 pass 后放行")
    assert(conf.l2_calls and #conf.l2_calls == 1,
        "必须恰好一次在线裁决")
    assert(conf.l2_calls[1].url == "/internal/authz/check",
        "裁决地址正确")
    assert(conf.l2_calls[1].body.toolName == "update_record",
        "裁决报文含 toolName")
end

cases["spec-mcp-proxy-S6 per-tool timeout applied on forward"] =
function()
    local token = build_jwt(
        { sub = "agent-1", exp = 1700003600,
            scopes = { "ehr:*:read" } },
        "test-secret")
    local core, rec = make_core(
        { Authorization = "Bearer " .. token },
        '{"jsonrpc":"2.0","id":1,"method":"query_record",'
            .. '"params":{"recordId":"R001234"}}')
    local adapter = make_conf(core)
    local ctx = { trace_id = "trace-e2e-6", mcp_id = "mcp-ehr" }
    run_access(adapter, ctx)
    -- 工具级超时 3s 下发到代理层（上游需 10s 也会在 3s 快速失败）
    assert(ctx.upstream_timeout == 3,
        "必须按工具配置下发上游超时, got "
        .. tostring(ctx.upstream_timeout))
end

cases["spec-mcp-proxy-S6 failures feed circuit stats then open"] =
function()
    local token = build_jwt(
        { sub = "agent-1", exp = 1700003600,
            scopes = { "ehr:*:read" } },
        "test-secret")
    local AG = require("src.apisix_agent_gateway")
    -- 共享同一 conf（同一熔断器/限流器），每轮换 core mock
    local bootstrap_core = make_core({}, "{}")
    local _, shared_conf = make_conf(bootstrap_core)
    -- 5 次调用上游 500：log 阶段 on_result(false) 计入熔断统计
    for i = 1, 5 do
        local core = make_core(
            { Authorization = "Bearer " .. token },
            '{"jsonrpc":"2.0","id":1,"method":"query_record",'
                .. '"params":{"recordId":"R00' .. i .. '"}}')
        local adapter = AG.new(shared_conf, core)
        local ctx = { trace_id = "trace-cb-" .. i,
            mcp_id = "mcp-cb", var = { status = 500 } }
        run_access(adapter, ctx)
        assert(ctx.forwarded, "前 5 次应放行 #" .. i)
        adapter:log(ctx)
        local evs = shared_conf.obs:by_trace("trace-cb-" .. i)
        assert(evs[#evs].status == "upstream_error",
            "上游 500 审计记为 upstream_error")
    end
    -- 第 6 次：熔断统计失败率 100% ≥ 阈值 → open 快速失败
    local core2, rec2 = make_core(
        { Authorization = "Bearer " .. token },
        '{"jsonrpc":"2.0","id":1,"method":"query_record",'
            .. '"params":{"recordId":"R006"}}')
    local adapter2 = AG.new(shared_conf, core2)
    run_access(adapter2,
        { trace_id = "trace-cb-6", mcp_id = "mcp-cb" })
    local e = rec2.exits[1]
    assert(e.status == 503 and e.body.code == "CIRCUIT_OPEN",
        "open 后快速失败 503/CIRCUIT_OPEN, got " .. e.status)
end

cases["spec credentials burn must not mutate persistent config source"] =
function()
    local token = build_jwt(
        { sub = "agent-1", exp = 1700003600,
            scopes = { "ehr:*:read" } }, "test-secret")
    local AG = require("src.apisix_agent_gateway")
    -- 模拟真实路由配置：loader 每次返回同一持久表（etcd 配置对象）
    local persistent_creds = {
        { channel = "header", name = "X-MCP-Token",
            value = "mcp-tok-persist" },
    }
    local bootstrap = make_core({}, "{}")
    local _, shared_conf = make_conf(bootstrap)
    shared_conf.credentials_loader = function()
        return persistent_creds
    end
    for i = 1, 2 do
        local core = make_core(
            { Authorization = "Bearer " .. token },
            '{"jsonrpc":"2.0","id":1,"method":"query_record",'
                .. '"params":{"recordId":"R001234"}}')
        local adapter = AG.new(shared_conf, core)
        local ctx = { trace_id = "trace-cred-" .. i,
            mcp_id = "mcp-cred", var = { status = 200 } }
        run_access(adapter, ctx)
        assert(ctx.forwarded, "放行 #" .. i)
        adapter:log(ctx) -- 第一次请求的即焚
        assert(core.request.headers()["X-MCP-Token"]
            == "mcp-tok-persist",
            "第 " .. i .. " 次请求凭证注入成功（即焚不得伤及配置源）")
    end
    assert(persistent_creds[1].value == "mcp-tok-persist",
        "配置源 value 字段必须保持原值")
end

-- ── SSE 编排（11.2）：access_sse / log_sse / cancel_sse ──
local function make_sse_conf(core)
    local sg = require("src.sse_governance")
    local adapter, conf = make_conf(core)
    conf.sse = sg.new({
        heartbeat_interval = 15, idle_timeout = 30, total_timeout = 300,
        clock = function() return 1700000000 end,
    })
    conf.sse_conn_gov = sg.new_conn_governor({ per_user = 1 })
    conf.sse_cancel_reg = sg.new_cancel_registry()
    return adapter, conf
end

local function run_sse_access(adapter, ctx)
    local ok, err = pcall(function()
        adapter:access_sse(ctx)
    end)
    if err ~= nil and err ~= "__APISIX_EXIT__" then
        error(err)
    end
    return ok
end

cases["spec-sse-chat-proxy-S1 connect passes auth and registers handle"] =
function()
    local token = build_jwt({
        sub = "agent-sse", exp = 1700003600,
        scopes = { "ehr:*:read" },
    }, "test-secret")
    local core, rec = make_core(
        { Authorization = "Bearer " .. token }, "")
    local adapter, conf = make_sse_conf(core)
    local ctx = { trace_id = "trace-sse-1", mcp_id = "mcp-chat" }
    run_sse_access(adapter, ctx)
    assert(#rec.exits == 0, "合法 SSE 建流放行")
    assert(ctx.sse_stream and ctx.sse_stream.request_id
        == "trace-sse-1", "治理流状态绑定 traceId")
    assert(conf.sse_cancel_reg:size() == 1, "取消句柄注册")
    assert(ctx.sse_user == "agent-sse", "并发计数归属 agent")
    -- log 阶段：断连感知 + 句柄释放 + 并发归还
    adapter:log_sse(ctx)
    assert(conf.sse_cancel_reg:size() == 0, "log 后句柄释放")
    local acq2 = conf.sse_conn_gov:acquire("agent-sse")
    assert(acq2.ok, "并发名额已归还")
    conf.sse_conn_gov:release("agent-sse")
end

cases["spec-sse-chat-proxy-S2 connect without token rejected 401"] =
function()
    local core, rec = make_core({}, "")
    local adapter = make_sse_conf(core)
    run_sse_access(adapter, { trace_id = "trace-sse-2" })
    local e = rec.exits[1]
    assert(e.status == 401 and e.body.code == "JWT_MISSING",
        "401/JWT_MISSING, got " .. e.status)
end

cases["spec-sse-chat-proxy-S7 second concurrent connect rejected 429"] =
function()
    local token = build_jwt({
        sub = "agent-sse", exp = 1700003600,
        scopes = { "ehr:*:read" },
    }, "test-secret")
    local core = make_core(
        { Authorization = "Bearer " .. token }, "")
    local adapter = make_sse_conf(core)
    run_sse_access(adapter,
        { trace_id = "trace-sse-7a", mcp_id = "mcp-chat" })
    local core2, rec2 = make_core(
        { Authorization = "Bearer " .. token }, "")
    local adapter2 = make_sse_conf(core2)
    -- 同一 worker 状态：并发计数/注册表跨请求共享
    adapter2.conf.sse_conn_gov = adapter.conf.sse_conn_gov
    adapter2.conf.sse_cancel_reg = adapter.conf.sse_cancel_reg
    run_sse_access(adapter2,
        { trace_id = "trace-sse-7b", mcp_id = "mcp-chat" })
    local e = rec2.exits[1]
    assert(e.status == 429 and e.body.code == "CONN_LIMIT",
        "429/CONN_LIMIT, got " .. e.status)
end

cases["spec-sse-chat-proxy-S3 downstream close cancels upstream once"] =
function()
    local token = build_jwt({
        sub = "agent-sse", exp = 1700003600,
        scopes = { "ehr:*:read" },
    }, "test-secret")
    local core = make_core(
        { Authorization = "Bearer " .. token }, "")
    local adapter, conf = make_sse_conf(core)
    local cancelled = 0
    conf.sse_cancel_upstream = function() cancelled = cancelled + 1 end
    local ctx = { trace_id = "trace-sse-3", mcp_id = "mcp-chat" }
    run_sse_access(adapter, ctx)
    adapter:log_sse(ctx)  -- 客户端断开：等价取消
    adapter:log_sse(ctx)  -- 重复 log（幂等）
    assert(cancelled == 1, "上游取消恰好转发一次, got " .. cancelled)
    local evs = conf.obs:by_trace("trace-sse-3")
    assert(#evs >= 1 and evs[#evs].action == "sse_terminated",
        "SSE 终止审计留痕")
end

cases["spec-sse-chat-proxy-S4 cancel api idempotent standardized"] =
function()
    local token = build_jwt({
        sub = "agent-sse", exp = 1700003600,
        scopes = { "ehr:*:read" },
    }, "test-secret")
    local core = make_core(
        { Authorization = "Bearer " .. token }, "")
    local adapter, conf = make_sse_conf(core)
    local cancelled = 0
    conf.sse_cancel_upstream = function() cancelled = cancelled + 1 end
    local ctx = { trace_id = "trace-sse-4", mcp_id = "mcp-chat" }
    run_sse_access(adapter, ctx)
    local core2, rec2 = make_core({}, "")
    local adapter2, _ = make_sse_conf(core2)
    -- 共享注册表：cancel 走另一个 adapter 实例（同 worker 状态）
    adapter2.conf = adapter.conf
    pcall(function()
        adapter2:cancel_sse({ trace_id = "api-1" }, "trace-sse-4")
    end)
    local e1 = rec2.exits[1]
    assert(e1.status == 200 and e1.body.already == false,
        "首次取消 200/already=false")
    assert(e1.body.terminate_event.reason == "client_cancelled",
        "终止事件标准化 reason")
    local core3, rec3 = make_core({}, "")
    local adapter3, _ = make_sse_conf(core3)
    adapter3.conf = adapter.conf
    pcall(function()
        adapter3:cancel_sse({ trace_id = "api-2" }, "trace-sse-4")
    end)
    local e2 = rec3.exits[1]
    assert(e2.status == 200 and e2.body.already == true,
        "重复取消幂等 already=true")
    assert(cancelled == 1, "上游取消只转发一次")
end

cases["spec-authz-S7 stale policy denies 503 POLICY_UNAVAILABLE"] =
function()
    -- 控制面宕机 + 策略缓存过期：调用被拦截（标准化错误 + 审计）
    local token = build_jwt({
        sub = "agent-1", exp = 1700003600,
        scopes = { "ehr:*:read" },
    }, "test-secret")
    local core, rec = make_core(
        { Authorization = "Bearer " .. token },
        '{"jsonrpc":"2.0","id":1,"method":"query_record",'
            .. '"params":{"recordId":"R001234"}}')
    local adapter, conf = make_conf(core)
    -- 受控缓存：预置策略后时钟推进越过 TTL，loader 模拟宕机
    local cache_mod = require("src.policy_cache")
    local clock = { now = 1700000000 }
    local cache = cache_mod.new({ ttl = 30,
        clock = function() return clock.now end })
    cache:put_if_newer("agent:agent-1", POLICY)
    conf.policy_cache = cache
    conf.policy_loader = function()
        error("control-plane down")
    end
    clock.now = 1700000000 + 31 -- 缓存过期
    run_access(adapter, { trace_id = "trace-s7" })
    local e = rec.exits[1]
    assert(e.status == 503 and e.body.code == "POLICY_UNAVAILABLE",
        "503/POLICY_UNAVAILABLE, got " .. tostring(e and e.status))
    assert(e.body.trace_id == "trace-s7", "拒绝含 traceId")
end

return cases
