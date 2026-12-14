-- 7.1（红）scope-authz 核心：期望 scope 构造（owner_param 替换）、
-- 三段匹配、声明式通配（authz-S1）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local sa = require("src.scope_authz")

local cases = {}

cases["spec-authz-S1 build expected scope with owner_param"] =
function()
    local ok, expected = sa.build_expected_scopes(
        { required_scopes = { "ehr:{owner}:read" },
          owner_param = "recordId" },
        { recordId = "R001234" })
    assert(ok, "构造必须成功")
    assert(expected[1] == "ehr:R001234:read",
        "{owner} 应替换为 params.recordId，got "
        .. tostring(expected[1]))
end

cases["spec-authz-S1 missing owner param fails closed"] = function()
    local ok, err = sa.build_expected_scopes(
        { required_scopes = { "ehr:{owner}:read" },
          owner_param = "recordId" },
        { other = "x" })
    assert(not ok, "owner_param 缺失必须构造失败（fail-safe）")
    assert(err.code == "SCOPE_BUILD_FAILED", "错误码 SCOPE_BUILD_FAILED")
end

cases["spec-authz-S1 exact three-segment match"] = function()
    assert(sa.scope_matches("ehr:R001234:read", "ehr:R001234:read"),
        "三段精确相等必须命中")
    assert(not sa.scope_matches("ehr:R009999:read", "ehr:R001234:read"),
        "资源 ID 不同不得命中")
    assert(not sa.scope_matches("ehr:R001234:write", "ehr:R001234:read"),
        "action 不同不得命中")
    assert(not sa.scope_matches("crm:R001234:read", "ehr:R001234:read"),
        "domain 不同不得命中")
end

cases["spec-authz-S1 wildcard claim matches"] = function()
    assert(sa.scope_matches("ehr:*:read", "ehr:R001234:read"),
        "resource 段 * 通配")
    assert(sa.scope_matches("ehr:*:*", "ehr:R001234:write"),
        "resource/action 双 * 通配")
    assert(not sa.scope_matches("ehr:*:read", "crm:R001234:read"),
        "* 不得跨 domain 生效")
end

cases["spec-authz-S1 evaluate requires all expected scopes"] = function()
    local ok, missing = sa.evaluate(
        { claims = { "ehr:R001234:read" } },
        { expected = { "ehr:R001234:read" } })
    assert(ok, "全部命中应放行")
    local ok2, missing2 = sa.evaluate(
        { claims = { "ehr:R001234:read" } },
        { expected = { "ehr:R001234:read", "ehr:R001234:write" } })
    assert(not ok2, "任一期望未命中即拒绝")
    assert(missing2[1] == "ehr:R001234:write", "应返回缺失 scope")
end

return cases
