-- async-mask-detector 插件核心（tasks 9.6）：SSE 流异步敏感信息检测旁路
-- （masking-S2）。pass_through 绝不改写流内容（逐字节透传）；
-- 检测在滑动窗口旁路进行：跨 chunk 拼接匹配，命中写审计告警、不阻断；
-- 同一 trace 的重复命中样本去重聚合（告警风暴防护）。
local M = {}

function M.new(conf)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.patterns = conf.patterns or {}
    self.window = conf.window or 64
    self.on_hit = conf.on_hit or function() end
    self.buffers = {}    -- trace_id -> 尾部窗口文本
    self.reported = {}   -- trace_id -> { [matched_text]=true }
    return self
end

--- 透传入口：原样返回 chunk，旁路执行异步检测。
function M:pass_through(trace_id, chunk)
    local text = tostring(chunk)
    local buf = (self.buffers[trace_id] or "") .. text
    local seen = self.reported[trace_id]
    if not seen then
        seen = {}
        self.reported[trace_id] = seen
    end
    for _, pat in ipairs(self.patterns) do
        for matched in buf:gmatch(pat) do
            if not seen[matched] then
                seen[matched] = true
                -- pcall 隔离：审计回调异常不得影响流转发
                pcall(self.on_hit, trace_id,
                    { text = matched, pattern = pat })
            end
        end
    end
    -- 滑动窗口：仅保留尾部 window 字节供跨 chunk 匹配
    if #buf > self.window then
        buf = buf:sub(#buf - self.window + 1)
    end
    self.buffers[trace_id] = buf
    return chunk
end

--- 流结束时释放窗口与去重表（内存回收）。
function M:close(trace_id)
    self.buffers[trace_id] = nil
    self.reported[trace_id] = nil
end

return M
