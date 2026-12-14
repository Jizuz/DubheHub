-- 7.7（红）策略缓存与主动失效：etcd 推送失效后秒级生效（authz-S6）、
-- 版本防旧覆新（与控制面 putIfNewer 对应）、TTL 内本地兜底。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local cache_mod = require("src.policy_cache")
local sa = require("src.scope_authz")

local cases = {}

local POLICY_V1 = {
    version = 3,
    tools = { query_record = { level = "L1",
        owner_param = "recordId",
        required_scopes = { "ehr:{owner}:read" } } },
}

local POLICY_V2 = {
    version = 4,
    tools = {}, -- 变更后移除 query_record
}

cases["spec-authz-S6 invalidation applies new policy immediately"] =
function()
    local clock = { now = 1000 }
    local cache = cache_mod.new({ ttl = 300, clock = function()
        return clock.now
    end })
    cache:put_if_newer("policy", POLICY_V1)
    local ctx = {
        identity = { agent_id = "agent-1",
            scopes = { "ehr:R001234:read" } },
        policy = cache:get("policy"),
        tool = "query_record",
        params = { recordId = "R001234" },
    }
    assert(sa.authorize_l1(ctx), "旧策略下工具应放行")
    -- etcd 失效推送 → 网关拉取新策略（version 更高才能覆盖）
    cache:invalidate("policy")
    cache:put_if_newer("policy", POLICY_V2)
    local ctx2 = {
        identity = { agent_id = "agent-1",
            scopes = { "ehr:R001234:read" } },
        policy = cache:get("policy"),
        tool = "query_record",
        params = { recordId = "R001234" },
    }
    local ok, err = sa.authorize_l1(ctx2)
    assert(not ok, "失效+更新后被移除工具的调用必须被拒")
    assert(err.code == "TOOL_NOT_AUTHORIZED", "按新策略判定")
end

cases["spec-authz put_if_newer rejects stale version"] = function()
    local cache = cache_mod.new({ ttl = 300,
        clock = function() return 1000 end })
    cache:put_if_newer("policy", POLICY_V2) -- version 4
    local applied = cache:put_if_newer("policy", POLICY_V1) -- version 3
    assert(not applied, "旧版本策略不得覆盖新版本")
    assert(cache:get("policy").version == 4, "缓存应保持 version 4")
    assert(cache:put_if_newer("policy",
        { version = 5, tools = {} }), "更新版本可覆盖")
end

cases["spec-authz cache hit avoids loader within ttl"] = function()
    local loads = 0
    local clock = { now = 1000 }
    local cache = cache_mod.new({ ttl = 300, clock = function()
        return clock.now
    end })
    cache:put_if_newer("policy", POLICY_V1)
    cache:get("policy", function()
        loads = loads + 1
        return POLICY_V1
    end)
    clock.now = 1100
    cache:get("policy", function()
        loads = loads + 1
        return POLICY_V1
    end)
    assert(loads == 0, "TTL 内命中不得触发 loader: " .. loads)
    clock.now = 2000
    cache:get("policy", function()
        loads = loads + 1
        return POLICY_V1
    end)
    assert(loads == 1, "TTL 过期后应触发一次 loader")
end

cases["spec-authz-S7 stale beyond ttl with dead loader is nil"] =
function()
    -- 控制面宕机 + 缓存过期 → 必须拦截（fail-safe）：
    -- 过期数据不再可用，get 返回 nil 触发网关 503。
    local clock = { now = 1000 }
    local cache = cache_mod.new({ ttl = 30, clock = function()
        return clock.now
    end })
    cache:put_if_newer("policy", POLICY_V1)
    local fresh = cache:get_failsafe("policy", function()
        error("control-plane down")
    end)
    assert(fresh ~= nil, "TTL 内旧缓存兜底放行")
    clock.now = 1000 + 31 -- 缓存过期
    local stale = cache:get_failsafe("policy", function()
        error("control-plane down")
    end)
    assert(stale == nil,
        "过期后回源失败必须返回 nil（fail-safe 拦截）")
end

cases["spec-authz-S7 fresh window serves stale on loader failure"] =
function()
    -- 对照场景：TTL 内 loader 失败仍返回缓存值（可用性优先）。
    local clock = { now = 1000 }
    local cache = cache_mod.new({ ttl = 30, clock = function()
        return clock.now
    end })
    cache:put_if_newer("policy", POLICY_V1)
    clock.now = 1000 + 29 -- 仍在 TTL 窗口内
    local v = cache:get("policy", function()
        error("etcd down")
    end)
    assert(v == POLICY_V1, "TTL 窗口内旧值兜底")
end

cases["spec-authz-S7 reload same version beyond ttl stays available"] =
function()
    -- e2e_11_4 E7 回归：TTL 过期后回源成功但版本相同（路由内嵌
    -- mock/静态策略 version 恒定）——回源成功即有效，不得按"回源
    -- 失败"返回 nil，否则策略面误报 503 POLICY_UNAVAILABLE。
    local loads = 0
    local clock = { now = 1000 }
    local cache = cache_mod.new({ ttl = 30, clock = function()
        return clock.now
    end })
    cache:put_if_newer("policy", POLICY_V1)
    clock.now = 1000 + 31 -- 过期
    local v = cache:get_failsafe("policy", function()
        loads = loads + 1
        return POLICY_V1 -- 同版本回源
    end)
    assert(v ~= nil,
        "同版本回源成功必须返回有效策略（非 fail-safe nil）")
    -- 时间窗随之刷新：紧邻的读取不得再次回源（避免每请求打 etcd）
    local v2 = cache:get_failsafe("policy", function()
        loads = loads + 1
        return POLICY_V1
    end)
    assert(v2 ~= nil, "刷新窗口后应直接命中")
    assert(loads == 1,
        "同版本回源成功应刷新时间窗，触发 loader 次数: " .. loads)
end

return cases
