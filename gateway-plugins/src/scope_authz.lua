-- scope-authz 核心纯函数（tasks 7.2）：
-- 期望 scope 构造（owner_param 替换）、三段匹配、声明式通配（authz-S1）。
-- 语法：{domain}:{resource_id}:{action}；claim 段 "*" 为通配。
local M = {}

local function split_scope(s)
    local segs = {}
    for seg in s:gmatch("[^:]+") do
        segs[#segs + 1] = seg
    end
    if #segs ~= 3 then
        return nil
    end
    return segs
end

--- claim scope 是否授权 expected scope（三段，claim 段可为 *）。
function M.scope_matches(claim, expected)
    local c, e = split_scope(claim), split_scope(expected)
    if not c or not e then
        return false
    end
    for i = 1, 3 do
        if c[i] ~= "*" and c[i] ~= e[i] then
            return false
        end
    end
    return true
end

--- 由工具元数据与请求参数构造期望 scope 集（owner_param 替换 {owner}）。
function M.build_expected_scopes(tool_meta, params)
    params = params or {}
    if type(tool_meta) ~= "table"
            or type(tool_meta.required_scopes) ~= "table" then
        return false, {
            code = "SCOPE_BUILD_FAILED",
            message = "工具元数据缺少 required_scopes",
        }
    end
    local out = {}
    for _, template in ipairs(tool_meta.required_scopes) do
        local built = template
        if tool_meta.owner_param then
            local owner = params[tool_meta.owner_param]
            if owner == nil or owner == "" then
                return false, {
                    code = "SCOPE_BUILD_FAILED",
                    message = "owner_param 取值为空: "
                            .. tool_meta.owner_param,
                }
            end
            built = template:gsub("{owner}", tostring(owner))
        end
        if built:find("{owner}") then
            return false, {
                code = "SCOPE_BUILD_FAILED",
                message = "scope 模板存在未替换占位: " .. template,
            }
        end
        out[#out + 1] = built
    end
    return true, out
end

--- 判定 claims 是否覆盖全部 expected scope。
--- @return boolean allowed
--- @return table|nil missing（未覆盖的期望 scope 列表）
function M.evaluate(identity, ctx)
    local claims = identity and identity.claims or {}
    local expected = ctx.expected or {}
    local missing = {}
    for _, want in ipairs(expected) do
        local hit = false
        for _, have in ipairs(claims) do
            if M.scope_matches(have, want) then
                hit = true
                break
            end
        end
        if not hit then
            missing[#missing + 1] = want
        end
    end
    if #missing > 0 then
        return false, missing
    end
    return true, nil
end

--- L1 本地判定（tasks 7.4）：RBAC 工具授权 → 期望 scope 构造 → claims 匹配。
--- L2 工具本地 scope 命中后不放行，返回 needs_l2 交由在线裁决。
--- @return boolean ok
--- @return table result|error
function M.authorize_l1(ctx)
    local policy = ctx.policy or {}
    local meta = (policy.tools or {})[ctx.tool]
    if not meta then
        return false, {
            status = 403,
            code = "TOOL_NOT_AUTHORIZED",
            code_space = "GATEWAY",
            message = "工具未授权（RBAC 默认拒绝）: " .. tostring(ctx.tool),
            audit = "authz_denied:tool",
        }
    end
    local build_ok, built = M.build_expected_scopes(meta, ctx.params)
    if not build_ok then
        return false, {
            status = 403,
            code = built.code,
            code_space = "GATEWAY",
            message = built.message,
            audit = "authz_denied:scope_build",
        }
    end
    local allowed, missing = M.evaluate(
        { claims = ctx.identity and ctx.identity.scopes or {} },
        { expected = built })
    if not allowed then
        return false, {
            status = 403,
            code = "AUTHZ_SCOPE_MISS",
            code_space = "GATEWAY",
            message = "scope 不命中（数据权限拒绝）",
            expected = built,
            missing = missing,
            audit = "authz_denied:scope",
        }
    end
    if meta.level == "L2" then
        return false, {
            needs_l2 = true,
            level = "L2",
            expected = built,
        }
    end
    return true, {
        level = "L1",
        expected = built,
        rpc_calls = 0,
    }
end

--- L2 在线裁决（tasks 7.6）：调用 /internal/authz/check，任何异常 fail-safe 拒绝。
--- @param ctx table 判定上下文（identity/mcp_id/tool_name/expected/trace_id）
--- @param http_client fun(url:string, body:table):boolean, table|nil
---        返回 ok, resp（resp.pass 为裁决结果）；异常/超时由调用侧抛错或 ok=false
--- @return boolean ok
--- @return table result|error
function M.authorize_l2(ctx, http_client)
    local body = {
        agentId = ctx.identity and ctx.identity.agent_id,
        -- subject 为 {id, scopes}（与控制面 AuthzCheckRequest.Subject 对齐）
        subject = {
            id = ctx.identity and (ctx.identity.user_id
                or ctx.identity.agent_id),
            scopes = (ctx.identity and ctx.identity.scopes) or {},
        },
        mcpId = ctx.mcp_id,
        toolName = ctx.tool_name,
        expectedScopes = ctx.expected or {},
        traceId = ctx.trace_id,
    }
    local ok_call, resp = false, nil
    local call_ok, call_err = pcall(function()
        ok_call, resp = http_client("/internal/authz/check", body)
    end)
    local function deny(code, message, extra)
        local e = {
            status = 403,
            code = code,
            code_space = "GATEWAY",
            message = message,
            audit = "authz_l2:" .. code,
        }
        for k, v in pairs(extra or {}) do
            e[k] = v
        end
        return false, e
    end
    if not call_ok or not ok_call or type(resp) ~= "table"
            or type(resp.pass) ~= "boolean" then
        -- 超时/网络异常/响应畸形：一律 fail-safe 拒绝
        return deny("AUTHZ_UNAVAILABLE",
            "L2 裁决不可用（fail-safe 拒绝）",
            { reason = tostring(call_err or resp) })
    end
    if not resp.pass then
        return deny("AUTHZ_L2_DENIED", "L2 在线裁决拒绝",
            { decision_id = resp.decision_id,
                reason = resp.reason })
    end
    return true, {
        level = "L2",
        decision_id = resp.decision_id,
    }
end

return M
