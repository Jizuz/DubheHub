-- 7.3（红）scope-authz L1 本地判定：伪造资源 ID 拒绝 403（authz-S2）、
-- 未授权工具默认拒绝（authz-S3）、命中放行零 RPC（authz-S1）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local sa = require("src.scope_authz")

local POLICY = {
    tools = {
        query_record = {
            level = "L1",
            owner_param = "recordId",
            required_scopes = { "ehr:{owner}:read" },
        },
        update_record = {
            level = "L2",
            owner_param = "recordId",
            required_scopes = { "ehr:{owner}:write" },
        },
    },
}

local cases = {}

cases["spec-authz-S2 forged resource id rejected 403"] = function()
    local ok, err = sa.authorize_l1({
        identity = { agent_id = "agent-1",
            scopes = { "ehr:R001234:read" } },
        policy = POLICY,
        tool = "query_record",
        params = { recordId = "R009999" },
    })
    assert(not ok, "伪造资源 ID 必须拒绝")
    assert(err.status == 403, "必须 403")
    assert(err.code == "AUTHZ_SCOPE_MISS", "错误码 AUTHZ_SCOPE_MISS")
    assert(err.expected and err.expected[1] == "ehr:R009999:read",
        "审计须记录期望 scope（不匹配详情）")
end

cases["spec-authz-S3 unauthorized tool default deny"] = function()
    -- policy.tools 即 RBAC 授权工具集：未收录工具验证默认拒绝
    local ok, err = sa.authorize_l1({
        identity = { agent_id = "agent-1", scopes = { "ehr:*:*" } },
        policy = POLICY,
        tool = "delete_all_records",
        params = {},
    })
    assert(not ok, "未授权工具必须默认拒绝")
    assert(err.status == 403 and err.code == "TOOL_NOT_AUTHORIZED",
        "403/TOOL_NOT_AUTHORIZED，got " .. tostring(err.code))
end

cases["spec-authz-S1 l1 hit passes with zero rpc"] = function()
    local ok, res = sa.authorize_l1({
        identity = { agent_id = "agent-1",
            scopes = { "ehr:R001234:read" } },
        policy = POLICY,
        tool = "query_record",
        params = { recordId = "R001234" },
    })
    assert(ok, "scope 命中应本地放行")
    assert(res.level == "L1", "应标记 L1")
    assert(res.rpc_calls == 0, "L1 全程零内网 RPC")
end

cases["spec-authz L2 tool not decided locally"] = function()
    local ok, res = sa.authorize_l1({
        identity = { agent_id = "agent-1",
            scopes = { "ehr:R001234:write" } },
        policy = POLICY,
        tool = "update_record",
        params = { recordId = "R001234" },
    })
    assert(not ok, "L2 不得本地放行")
    assert(res.needs_l2, "应标记需 L2 在线裁决")
end

return cases
