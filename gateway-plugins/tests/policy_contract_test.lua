-- gateway-policy 契约测试（消费侧）：断言 Lua 策略消费实现与
-- contracts/policy.json 声明的跨语言契约一致。
--
-- 背景：策略下发（Java GatewayConfigSyncService）与策略消费（Lua policy_cache）
-- 分处两个语言栈，无编译期约束。契约破裂时 policy_cache.put_if_newer 会因
-- version 非 number 而**整份静默丢弃**，限流/熔断/Scope 判定全部退化为默认
-- 值——不报错，最难发现。本测试把该风险转为可回归的失败。
--
-- 契约事实源：contracts/policy.json
-- 下发侧对断言：dubhe-agent-gateway/.../authz/PolicyContractTest.java
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local json = require("src.json")
local policy_cache = require("src.policy_cache")

local CONTRACT_PATH = "../contracts/policy.json"

local function read_contract()
    local fh = assert(io.open(CONTRACT_PATH, "r"),
        "契约文件必须存在: " .. CONTRACT_PATH)
    local content = fh:read("*a")
    fh:close()
    return json.decode(content)
end

local function required_fields(node)
    local out = {}
    if node and node.required then
        for i = 1, #node.required do
            out[#out + 1] = node.required[i]
        end
    end
    return out
end

local cases = {}

cases["contract 文件可解析且声明预期结构"] = function()
    local c = read_contract()
    assert(c.contract == "gateway-policy", "contract 字段不符")
    assert(c.version >= 1, "version 必须 >= 1")
    assert(c.transport.key_prefix == "/apisix/agent_gateway/policy/",
        "etcd 键前缀不符")
    assert(c.transport.value_format == "json", "值格式必须是 json")
end

cases["契约声明 version 为 number——消费侧据此防旧覆新"] = function()
    local c = read_contract()
    local version_type = c.root.fields.version.type
    assert(version_type == "number",
        "契约必须声明 version 为 number（消费侧对非 number 整份丢弃）")
end

cases["策略 version 非 number 时整份被拒（契约要求的静默失效防线）"] = function()
    local cache = policy_cache.new({ ttl = 300 })
    -- version 为字符串：必须被拒（否则 Lua 侧读到 nil 字段导致策略全失效）
    local applied = cache:put_if_newer("k", {
        version = "not-a-number",
        tools = { read_record = { level = "L1", required_scopes = { "ehr:read" } } },
    })
    assert(not applied, "version 非 number 的策略必须被拒绝")
    assert(cache:get("k", nil) == nil, "被拒的策略不得进入缓存")
end

cases["策略缺 version 时整份被拒"] = function()
    local cache = policy_cache.new({ ttl = 300 })
    local applied = cache:put_if_newer("k", {
        tools = { read_record = { level = "L1", required_scopes = {} } },
    })
    assert(not applied, "缺 version 的策略必须被拒绝")
end

cases["合法策略被接受且可读回"] = function()
    local cache = policy_cache.new({ ttl = 300 })
    local applied = cache:put_if_newer("k", {
        version = 100,
        timeouts = {},
        tools = {
            read_record = { level = "L1", required_scopes = { "ehr:read" } },
            write_record = { level = "L2", required_scopes = { "ehr:write" },
                owner_param = "patient_id" },
        },
    })
    assert(applied, "合法策略必须被接受")
    local got = cache:get("k", nil)
    assert(got, "策略必须可读回")
    assert(got.version == 100, "version 必须原样保留")
    assert(got.tools.write_record.owner_param == "patient_id",
        "owner_param 必须保留")
end

cases["契约声明的工具元数据必需字段齐备"] = function()
    local c = read_contract()
    local schema = c.root.fields.tools.value_schema
    local req = required_fields(schema)
    assert(#req >= 2, "契约应至少声明 level 与 required_scopes")
    local has_level, has_scopes = false, false
    for _, f in ipairs(req) do
        if f == "level" then has_level = true end
        if f == "required_scopes" then has_scopes = true end
    end
    assert(has_level and has_scopes, "契约必须声明 level 与 required_scopes")
end

cases["契约声明 level 枚举为 L1/L2"] = function()
    local c = read_contract()
    local enum = c.root.fields.tools.value_schema.fields.level.enum
    assert(#enum == 2, "level 枚举应有两项")
    assert(enum[1] == "L1" and enum[2] == "L2",
        "level 枚举必须是 L1/L2（语义不可变）")
end

cases["契约声明 owner_param 为可选——消费方须容忍缺失"] = function()
    local c = read_contract()
    local op = c.root.fields.tools.value_schema.fields.owner_param
    assert(op.optional == true, "owner_param 必须声明为可选")
    local cache = policy_cache.new({ ttl = 300 })
    local applied = cache:put_if_newer("k", {
        version = 1,
        tools = { read_record = { level = "L1", required_scopes = { "ehr:read" } } },
    })
    assert(applied, "缺 owner_param 的策略必须被接受（Lua 侧判 nil）")
    local got = cache:get("k", nil)
    assert(got.tools.read_record.owner_param == nil,
        "缺失的 owner_param 读出须为 nil")
end

cases["防旧覆新：版本不新则不覆盖（契约 consumer_rules）"] = function()
    local cache = policy_cache.new({ ttl = 300 })
    assert(cache:put_if_newer("k", { version = 10, tools = {} }), "首次应接受")
    assert(not cache:put_if_newer("k", { version = 9, tools = {} }),
        "更旧的版本必须被拒绝")
    assert(not cache:put_if_newer("k", { version = 10, tools = {} }),
        "相同版本必须被拒绝")
    assert(cache:put_if_newer("k", { version = 11, tools = {} }), "更新版本应接受")
    assert(cache:get("k", nil).version == 11, "应保留最新版本")
end

cases["消费方容忍未知字段（向前兼容）"] = function()
    local cache = policy_cache.new({ ttl = 300 })
    local applied = cache:put_if_newer("k", {
        version = 1,
        tools = {},
        future_top_level = "x",
    })
    assert(applied, "含未知字段的策略必须被接受")
end

return cases
