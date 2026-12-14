-- 9.3（红）mask-json：JSON 兜底脱敏命中 sensitive_fields（masking-S1）、
-- 角色白名单保留明文并审计（masking-S3）、嵌套递归与多字段。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local mask = require("src.mask_json")

local cases = {}

local POLICY = {
    sensitive_fields = { "idCard", "phone" },
    mask_format = "fixed", -- 统一掩码：保留前 3 后 2 之类由 format 定
}

local RESPONSE = {
    jsonrpc = "2.0", id = 1,
    result = {
        recordId = "R001234",
        patient = { name = "张三", idCard = "11010119900307123X",
            phone = "13800001111" },
        items = {
            { idCard = "33010219950101234X", note = "a" },
        },
    },
}

cases["spec-masking-S1 sensitive fields masked in place"] =
function()
    local out, audit = mask.mask(RESPONSE, POLICY, {})
    assert(out.result.patient.idCard ~= "11010119900307123X",
        "命中 idCard 必须掩码")
    assert(out.result.patient.phone ~= "13800001111", "命中 phone 必须掩码")
    assert(out.result.items[1].idCard ~= "33010219950101234X",
        "数组内嵌套字段同样掩码")
    assert(out.result.recordId == "R001234", "非敏感字段不受影响")
    assert(out.result.patient.name == "张三", "非敏感字段不受影响")
    assert(#audit.masked_fields == 3,
        "3 处脱敏动作计入审计: " .. #audit.masked_fields)
    local has_idcard_path = false
    for _, m in ipairs(audit.masked_fields) do
        if m.path:find("idCard", 1, true) then
            has_idcard_path = true
            break
        end
    end
    assert(has_idcard_path, "审计含字段路径")
end

cases["spec-masking-S1 mask does not leak plaintext prefix"] =
function()
    local out = mask.mask(RESPONSE, POLICY, {})
    local v = out.result.patient.idCard
    assert(not v:find("19900307", 1, true),
        "掩码值不得残留出生日期片段")
    assert(#v >= 4, "掩码值保留最低可读长度")
end

cases["spec-masking-S3 allowlisted role sees plaintext"] =
function()
    local out, audit = mask.mask(RESPONSE, POLICY,
        { roles = { "auditor" }, allow_roles = { "auditor" } })
    assert(out.result.patient.idCard == "11010119900307123X",
        "白名单角色应见明文")
    assert(audit.allowlist_hit == true, "白名单命中计入审计")
end

cases["spec-masking-S3 non-allowlisted role still masked"] =
function()
    local out = mask.mask(RESPONSE, POLICY,
        { roles = { "agent" }, allow_roles = { "auditor" } })
    assert(out.result.patient.idCard ~= "11010119900307123X",
        "非白名单角色照常脱敏")
end

cases["spec-masking mask value format consistent"] = function()
    local out = mask.mask(RESPONSE, POLICY, {})
    assert(out.result.patient.idCard == out.result.items[1].idCard,
        "同一策略下掩码格式一致（不可反推不同源值）")
end

return cases
