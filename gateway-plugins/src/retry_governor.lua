-- retry-governor 插件核心（tasks 8.6）：重试白名单强管控。
-- 仅 retriable=true（幂等查询类）允许自动重试；高危写零重发（traffic-S3/4/5）。
-- 参数由控制面统一下发，reload() 热更新（traffic-S5）。
local M = {}

function M.new(conf)
    local self = setmetatable({}, { __index = M })
    self.conf = conf or {}
    return self
end

--- 控制面推送新重试参数（无需重启）。
function M:reload(conf)
    self.conf = conf or {}
end

--- 解析工具重试配置：内嵌参数优先，其次控制面下发，默认不重试。
function M:_resolve(tool)
    if tool.retriable ~= nil or tool.max_retries ~= nil then
        return {
            retriable = tool.retriable == true,
            max_retries = tool.max_retries or 0,
            backoff_base_ms = tool.backoff_base_ms or 100,
        }
    end
    local from_cp = (self.conf.tools or {})[tool.name]
    if from_cp then
        return {
            retriable = from_cp.retriable == true,
            max_retries = from_cp.max_retries or 0,
            backoff_base_ms = from_cp.backoff_base_ms or 100,
        }
    end
    return { retriable = false, max_retries = 0,
        backoff_base_ms = 100 }
end

--- 执行带强管控重试的转发。
--- @param tool table 工具元数据（name/retriable/max_retries/backoff_base_ms）
--- @param upstream fun():boolean, any 转发函数，返回 ok, resp|err
--- @param sleep_fn fun(ms:number) 退避等待（注入便于测试与熔断联动）
--- @return boolean ok
--- @return any res|err
--- @return table trace 重试轨迹（审计）
function M:execute(tool, upstream, sleep_fn)
    local cfg = self:_resolve(tool or {})
    local trace = { retried = 0, no_retry_reason = nil }
    local attempt = 0
    while true do
        local ok, res = upstream()
        if ok then
            return true, res, trace
        end
        if not cfg.retriable then
            trace.no_retry_reason = "non_retriable"
            return false, res, trace
        end
        if attempt >= cfg.max_retries then
            trace.no_retry_reason = "exhausted"
            return false, res, trace
        end
        sleep_fn(cfg.backoff_base_ms * (2 ^ attempt))
        attempt = attempt + 1
        trace.retried = attempt
    end
end

return M
