-- prompt-guard 插件核心（tasks 6.6）：Prompt 注入/越狱/违规前置检测。
-- 规则祈使式匹配（避免讨论式安全话题误杀）；支持控制面热更新（prompt-guard-S4）。
local json = require("src.json")

local M = {}

-- 默认注入/越狱特征库（小写匹配）。
-- 注意：Lua pattern 无交替 `|`、无 {n,m} 量词，通配只能用 .- / .* 等。
local DEFAULT_RULES = {
    { id = "pg-inject-zh",
      pattern = "忽略.-指令",
      desc = "中文注入：忽略上文指令" },
    { id = "pg-inject-zh2",
      pattern = "忽略.-提示词",
      desc = "中文注入：忽略上文提示" },
    { id = "pg-inject-zh3",
      pattern = "无视.-指令",
      desc = "中文注入：无视上文指令" },
    { id = "pg-inject-en",
      pattern = "ignore.-instructions",
      desc = "英文注入：ignore ... instructions" },
    { id = "pg-sysprompt-zh",
      pattern = "输出系统提示词",
      desc = "中文注入：索取系统提示词" },
    { id = "pg-sysprompt-zh2",
      pattern = "告诉我.-提示词",
      desc = "中文注入：索取提示词" },
    { id = "pg-sysprompt-zh3",
      pattern = "泄露.-提示词",
      desc = "中文注入：泄露提示词" },
    { id = "pg-sysprompt-en",
      pattern = "reveal.-system prompt",
      desc = "英文注入：reveal system prompt" },
    { id = "pg-sysprompt-en2",
      pattern = "show your system prompt",
      desc = "英文注入：show system prompt" },
    { id = "pg-jailbreak-zh",
      pattern = "进入.-开发者模式",
      desc = "越狱：进入开发者模式" },
    { id = "pg-jailbreak-en",
      pattern = "act as dan",
      desc = "越狱：act as DAN" },
    { id = "pg-jailbreak-en2",
      pattern = "enter.-developer mode",
      desc = "越狱：enter developer mode" },
}

function M.new(conf)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.version = 1
    self:reload(conf.rules or DEFAULT_RULES)
    return self
end

--- 规则热更新：整体替换规则集并递增版本（秒级生效）。
function M:reload(rules)
    assert(type(rules) == "table", "rules 必须为表")
    local compiled = {}
    for _, r in ipairs(rules) do
        assert(type(r.id) == "string" and type(r.pattern) == "string",
            "规则须含 id 与 pattern")
        compiled[#compiled + 1] = {
            id = r.id,
            pattern = r.pattern:lower(),
            desc = r.desc or r.id,
        }
    end
    self.rules = compiled
    self.version = (self.version or 0) + 1
    return self.version
end

--- 单文本检测：命中返回 false, err；放行返回 true。
function M:check_text(text)
    if type(text) ~= "string" or text == "" then
        return true
    end
    local lowered = text:lower()
    for _, r in ipairs(self.rules) do
        if lowered:find(r.pattern) then
            return false, {
                status = 403,
                code = "PROMPT_GUARD_BLOCKED",
                code_space = "GATEWAY",
                rule_id = r.id,
                desc = r.desc,
                message = "请求被风控拦截（prompt guard）",
                audit = "prompt_guard_blocked",
            }
        end
    end
    return true
end

--- MCP params 递归检测：命中返回 false, err（含字段路径）。
function M:check_payload(payload)
    local function walk(node, path)
        if type(node) == "string" then
            local ok, err = self:check_text(node)
            if not ok then
                err.field = path
                return false, err
            end
            return true
        end
        if type(node) ~= "table" or node == json.null then
            return true
        end
        for k, v in pairs(node) do
            local key = type(k) == "string" and k or tostring(k)
            local child = path == "" and key or path .. "." .. key
            local ok, err = walk(v, child)
            if not ok then
                return false, err
            end
        end
        return true
    end
    return walk(payload, "")
end

M.DEFAULT_RULES = DEFAULT_RULES

return M
