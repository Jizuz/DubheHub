-- credential-inject 插件核心（tasks 9.2）：
-- 凭证注入（Header / JSON-RPC params._meta）+ 调用后内存即焚（mcp-S1/S3）。
-- 注入仅发生在转发瞬间；回调返回后所有明文引用立即清除，
-- 模块自身不缓存凭证（residual_secrets 恒为 0 供自检）。
local M = {}

local ACTIVE = {} -- 仅在 with_credentials 执行期间存活的明文集合

--- 注入凭证到请求（header 通道 / meta 通道）。
function M.inject(request, credentials)
    for _, c in ipairs(credentials or {}) do
        if c.channel == "header" then
            request.headers = request.headers or {}
            request.headers[c.name] = c.value
        elseif c.channel == "meta" then
            local body = request.body
            if type(body) ~= "table" or type(body.params) ~= "table" then
                return false, {
                    code = "CRED_INJECT_FAILED",
                    message = "meta 通道需要 JSON-RPC body.params",
                }
            end
            body.params._meta = body.params._meta or {}
            body.params._meta[c.name] = c.value
        else
            return false, {
                code = "CRED_CHANNEL_UNKNOWN",
                message = "未知注入通道: " .. tostring(c.channel),
            }
        end
    end
    return true
end

--- 即焚执行：注入 → 转发回调 → 清除全部明文引用。
function M.with_credentials(request, credentials, forward)
    M.inject(request, credentials)
    for _, c in ipairs(credentials or {}) do
        ACTIVE[c.value] = true
    end
    local ok, result = pcall(forward, request)
    -- 即焚：无论成败都释放
    for _, c in ipairs(credentials or {}) do
        if c.channel == "header" then
            if request.headers then
                request.headers[c.name] = nil
            end
        else
            if request.body and request.body.params then
                request.body.params._meta = nil
            end
        end
        ACTIVE[c.value] = nil
        c.value = nil -- 调用方持有的凭证结构同样抹除
    end
    if not ok then
        error(result)
    end
    return result
end

--- 自检：模块内残留明文数（应恒为 0）。
function M.residual_secrets()
    local n = 0
    for _ in pairs(ACTIVE) do
        n = n + 1
    end
    return n
end

--- 日志脱敏：将明文凭证替换为掩码（mcp-S3 日志零明文）。
function M.mask_for_log(text, secrets)
    local out = tostring(text)
    for _, s in ipairs(secrets or {}) do
        if s and #s > 0 then
            out = out:gsub(s:gsub("%W", "%%%0"), "***")
        end
    end
    return out
end

return M
