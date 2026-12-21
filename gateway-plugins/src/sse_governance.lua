-- sse-governance 插件核心（tasks 10.2/10.4/10.6）：
-- 心跳保活 + 多级超时（sse-S5/S6）、双通道取消（sse-S3/S4）、
-- 连接保护 + chunk 分片校验 + 灰度按新连接（sse-S7/S8/S9）。
local M = {}

M.HEARTBEAT_FRAME = ": keepalive\n\n"

--- 治理器：心跳/超时状态机（注入 clock 便于测试）。
function M.new(conf)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.heartbeat_interval = conf.heartbeat_interval or 15
    self.idle_timeout = conf.idle_timeout or 30
    self.total_timeout = conf.total_timeout or 300
    self.clock = conf.clock or os.time
    self.heartbeat_frame = M.HEARTBEAT_FRAME
    return self
end

--- 新建流的治理状态（连接建立时创建，灰度版本在此时绑定）。
function M.new_stream(self, request_id)
    local now = self.clock()
    return {
        request_id = request_id,
        established_at = now,
        last_chunk_at = now,
        last_heartbeat_at = now,
        terminated = nil,
        version = nil, -- 灰度路由绑定（新连接生效）
    }
end

--- 业务 chunk 到达：刷新 idle 计时。
function M.on_chunk(self, stream)
    stream.last_chunk_at = self.clock()
end

--- 心跳/超时决策（事件驱动 tick）。
--- @return string|nil "heartbeat"|"close_idle"|"close_total"|nil
function M.tick(self, stream)
    local now = self.clock()
    if (now - stream.established_at) >= self.total_timeout then
        return "close_total"
    end
    local since_chunk = now - stream.last_chunk_at
    if since_chunk >= self.idle_timeout then
        return "close_idle"
    end
    if (now - stream.last_heartbeat_at) >= self.heartbeat_interval then
        stream.last_heartbeat_at = now
        return "heartbeat"
    end
    return nil
end

--- 双通道取消注册表（tasks 10.4，sse-S3/S4）：
--- TCP 断连感知与 cancel API 共享同一取消通道，天然幂等（只转发上游一次）；
--- 终止事件标准化（type/request_id/reason）。
function M.new_cancel_registry()
    local reg = { handles = {} }

    function reg:register(request_id, cancel_upstream)
        self.handles[request_id] = {
            cancel_upstream = cancel_upstream,
            cancelled = false,
        }
    end

    local function do_cancel(self, request_id, reason)
        local h = self.handles[request_id]
        if h == nil or h.cancelled then
            return {
                ok = true,
                already = true,
                terminate_event = nil, -- 已终止/不存在：无流可收尾
            }
        end
        h.cancelled = true
        local ok_call, _ = pcall(h.cancel_upstream)
        return {
            ok = true,
            already = false,
            forwarded = ok_call,
            terminate_event = {
                type = "stream.terminated",
                request_id = request_id,
                reason = reason,
            },
        }
    end

    --- cancel API（sse-S4）：幂等，第二次返回 already=true。
    function reg:cancel(request_id)
        return do_cancel(self, request_id, "client_cancelled")
    end

    --- TCP 断连感知（sse-S3）：等价取消，reason 不同。
    function reg:notify_downstream_closed(request_id)
        return do_cancel(self, request_id, "client_disconnected")
    end

    --- 流自然结束：释放句柄（内存回收）。
    function reg:release(request_id)
        self.handles[request_id] = nil
    end

    function reg:size()
        local n = 0
        for _ in pairs(self.handles) do
            n = n + 1
        end
        return n
    end

    return reg
end

--- 并发连接保护（tasks 10.6，sse-S7）：按用户维度并发上限。
function M.new_conn_governor(conf)
    conf = conf or {}
    local gov = { per_user = conf.per_user or 10, active = {} }

    function gov:acquire(user_id)
        local n = self.active[user_id] or 0
        if n >= self.per_user then
            return {
                ok = false,
                err = {
                    status = 429,
                    code = "CONN_LIMIT",
                    code_space = "GATEWAY",
                    message = "并发 SSE 会话数超过上限",
                    audit = "sse_conn_limit",
                },
            }
        end
        self.active[user_id] = n + 1
        return { ok = true }
    end

    function gov:release(user_id)
        local n = self.active[user_id] or 1
        if n <= 1 then
            self.active[user_id] = nil
        else
            self.active[user_id] = n - 1
        end
    end

    return gov
end

--- chunk 分片校验（tasks 10.6，sse-S8）：
--- 合法 SSE 行 = data:/event:/id:/retry:/:(注释) 前缀或空行；
--- 含非法控制字符或裸文本的分片过滤不下发。
function M.filter_chunk(stream, chunk)
    local text = tostring(chunk)
    local legal = true
    for line in text:gmatch("([^\n]*)\n?") do
        if line ~= "" then
            local head = line:sub(1, 1)
            if head == ":" or line:match("^data:")
                or line:match("^event:")
                or line:match("^id:") or line:match("^retry:") then
                -- 合法行；再查控制字符。SSE 允许的例外仅 \t（字段值空白）
                -- 与行尾 \r（CRLF 分隔符按 \n 分行后的残部）——
                -- 不得因行内出现 \t 就豁免其他控制字符。
                local body = line
                if body:sub(-1) == "\r" then
                    body = body:sub(1, -2)
                end
                if body:gsub("\t", ""):find("[%c]") then
                    legal = false
                    break
                end
            else
                legal = false
                break
            end
        end
    end
    if not legal then
        return false -- 脏分片：过滤（不下发、不 emit）
    end
    if stream and stream.emit then
        stream:emit(text)
    end
    return true
end

--- 灰度路由（tasks 10.6，sse-S9）：按权重切流，仅在连接建立时 bind；
--- reload 更新规则只影响新连接，存量连接不迁移。
function M.new_canary(conf)
    conf = conf or {}
    local canary = { weights = conf.weights or {},
        rng = conf.rng or math.random }

    function canary:reload(weights)
        self.weights = weights or self.weights
    end

    --- 计算总权重，rng 落点落入的桶即路由版本。
    function canary:bind(stream)
        local total = 0
        local order = {}
        for k, w in pairs(self.weights) do
            total = total + w
            order[#order + 1] = { k, w }
        end
        table.sort(order, function(a, b) return a[1] < b[1] end)
        local point = self.rng() * total
        local acc = 0
        for _, kv in ipairs(order) do
            acc = acc + kv[2]
            if point < acc then
                stream.version = kv[1]
                return kv[1]
            end
        end
        stream.version = order[#order] and order[#order][1]
        return stream.version
    end

    return canary
end

return M
