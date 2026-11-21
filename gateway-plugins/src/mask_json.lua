-- mask-json 插件核心（tasks 9.4）：网关侧 JSON 兜底脱敏（masking-S1/S3）。
-- 递归命中 sensitive_fields 字段替换为统一掩码（格式一致、不泄露长度/片段）；
-- 角色白名单命中保留明文并审计。返回新表，不改写上游报文。
local M = {}

local function is_sensitive(policy, key)
    for _, f in ipairs(policy.sensitive_fields or {}) do
        if f == key then
            return true
        end
    end
    return false
end

local function allowlisted(policy, ctx)
    local allow = (ctx and ctx.allow_roles)
        or policy.allow_roles or {}
    local roles = (ctx and ctx.roles) or {}
    for _, r in ipairs(roles) do
        for _, a in ipairs(allow) do
            if r == a then
                return true
            end
        end
    end
    return false
end

local function mask_value(policy)
    -- 统一固定掩码：同策略同值，防长度/差异反推
    return policy.mask_placeholder or "***MASK***"
end

--- @return table out 脱敏后的新报文
--- @return table audit { masked_fields = { {path} }, allowlist_hit }
function M.mask(body, policy, ctx)
    local audit = { masked_fields = {}, allowlist_hit = false }
    if allowlisted(policy, ctx) then
        audit.allowlist_hit = true
        return body, audit -- 白名单：原样返回（引用不拷贝，无脱敏动作）
    end
    local function walk(node, path)
        if type(node) ~= "table" then
            return node
        end
        local out = {}
        for k, v in pairs(node) do
            local p = path .. "." .. tostring(k)
            if type(v) == "string" and is_sensitive(policy, k) then
                out[k] = mask_value(policy)
                audit.masked_fields[#audit.masked_fields + 1] =
                    { path = p }
            elseif type(v) == "table" then
                out[k] = walk(v, p)
            else
                out[k] = v
            end
        end
        return out
    end
    return walk(body, "$"), audit
end

return M
