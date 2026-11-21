-- payload-validate 插件核心（tasks 6.4）：MCP JSON-RPC 2.0 报文校验（mcp-S2）。
-- 校验 jsonrpc/method/id/params 结构，非法报文 400 标准化错误（不转发上游）。
local json = require("src.json")

local M = {}

local function err(detail)
    return false, {
        status = 400,
        code = "MCP_PAYLOAD_INVALID",
        code_space = "GATEWAY",
        message = "MCP payload validation failed: " .. detail,
        audit = "mcp_payload_rejected",
    }
end

--- 校验已解码的 JSON-RPC 报文。
--- @return boolean ok
--- @return table message|error 通过时返回规范化 message，否则统一错误。
function M.validate(body)
    if type(body) ~= "table" then
        return err("body 必须为 JSON 对象")
    end
    if body.jsonrpc == json.null or body.jsonrpc == nil then
        return err("缺少 jsonrpc 字段")
    end
    if body.jsonrpc ~= "2.0" then
        return err("jsonrpc 必须为 \"2.0\"")
    end
    if body.id == nil or body.id == json.null then
        return err("缺少 id 字段")
    end
    if type(body.method) ~= "string" or #body.method == 0 then
        return err("method 必须为非空字符串")
    end
    local params = body.params
    if params ~= nil and params ~= json.null then
        if type(params) ~= "table" then
            return err("params 必须为对象或数组")
        end
    end
    return true, {
        method = body.method,
        id = body.id,
        params = params,
        raw = body,
    }
end

--- 校验原始请求体字符串（含 JSON 解码）。
function M.validate_raw(raw)
    if type(raw) ~= "string" or raw == "" then
        return err("请求体为空或非字符串")
    end
    local ok, body = pcall(json.decode, raw)
    if not ok then
        return err("JSON 解析失败")
    end
    return M.validate(body)
end

return M
