-- policy-cache 插件核心（tasks 7.8）：
-- 策略本地缓存 + 主动失效（etcd watch 对接）+ 版本防旧覆新（putIfNewer）+ TTL。
-- 注入 clock 便于单测；invalidate 对接 etcd watch 失效推送。

local M = {}

function M.new(conf)
    conf = conf or {}
    local self = setmetatable({}, { __index = M })
    self.ttl = conf.ttl or 300
    self.clock = conf.clock or os.time
    self.entries = {} -- key -> { value, version, loaded_at }
    return self
end

--- 版本比较写入：仅当新策略 version 更高才覆盖（防旧覆新）。
--- @return boolean applied
function M:put_if_newer(key, policy)
    if type(policy) ~= "table" or type(policy.version) ~= "number" then
        return false
    end
    local cur = self.entries[key]
    if cur and cur.version >= policy.version then
        return false
    end
    self.entries[key] = {
        value = policy,
        version = policy.version,
        loaded_at = self.clock(),
    }
    return true
end

--- 读取：TTL 内直接返回；过期则调 loader 回源（并按版本规则写入）。
--- etcd watch 失效推送时先 invalidate(key)，后续 get 触发拉新。
function M:get(key, loader)
    local cur = self.entries[key]
    if cur and (self.clock() - cur.loaded_at) < self.ttl then
        return cur.value
    end
    if loader then
        local ok, fresh = pcall(loader)
        if ok and self:put_if_newer(key, fresh) then
            return self.entries[key].value
        end
    end
    return cur and cur.value or nil
end

--- fail-safe 读取（authz-S7）：TTL 内旧值兜底（可用性）；
--- 过期且回源失败返回 nil（安全性：过期策略不得继续判权）。
--- 回源成功但版本不新（如路由内嵌 mock/静态策略 version 恒定）
--- 视为有效：返回现值并刷新时间窗，避免每请求回源打 etcd。
function M:get_failsafe(key, loader)
    local cur = self.entries[key]
    if cur and (self.clock() - cur.loaded_at) < self.ttl then
        return cur.value
    end
    if loader then
        local ok, fresh = pcall(loader)
        if ok and type(fresh) == "table"
            and type(fresh.version) == "number" then
            if not self:put_if_newer(key, fresh) then
                -- 版本不新：现值有效，仅刷新加载时间
                self.entries[key].loaded_at = self.clock()
            end
            return self.entries[key].value
        end
    end
    return nil -- 过期 + 回源失败/非法：拒绝（fail-safe）
end

--- 主动失效（etcd watch 收到删除/推送事件时调用；nil = 全量失效）。
function M:invalidate(key)
    if key == nil then
        self.entries = {}
    else
        self.entries[key] = nil
    end
end

return M
