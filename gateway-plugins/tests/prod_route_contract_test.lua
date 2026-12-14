-- 11.3（红）生产路由契约：身份域切换后的路由面。
--
-- 断言（对 deploy/register_prod_routes.sh 的配置契约）：
-- - /oauth/* /.well-known/* /portal/* → 直通限流 → user-center；
-- - /admin/* → RS256/JWKS 验签 → user-center；
-- - /user/login、/user/token/refresh 路由已下线；
-- - /user/* （含 /user/quota）上游不变 → YiBot；
-- - 用户路由改用 jwt-auth（RS256 + JWKS），服务/Agent 路由仍用 jwt_secret（HS256 + 密钥 K）。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local SCRIPT = "../deploy/register_prod_routes.sh"

local function read_script()
    local fh = assert(io.open(SCRIPT, "r"))
    local content = fh:read("*a")
    fh:close()
    return content
end

--- 去掉注释行（配置契约只看可执行内容）。
local function strip_comments(content)
    local out = {}
    for line in content:gmatch("[^\n]*") do
        local trimmed = line:match("^%s*(.-)%s*$")
        if not trimmed:match("^#") then
            out[#out + 1] = line
        end
    end
    return table.concat(out, "\n")
end

--- 取某个路由段（从标记行到下一个 "echo \"== " 标记行之前）。
local function section(content, marker)
    local start = content:find(marker, 1, true)
    assert(start, "未找到路由段: " .. marker)
    local rest = content:sub(start + #marker)
    local next_mark = rest:find('\necho "== ', 1, true)
    if next_mark then
        return content:sub(start, start + #marker + next_mark - 1)
    end
    return content:sub(start)
end

local cases = {}
local script = read_script()
local body = strip_comments(script)

cases["协议端点直通到 user-center（/oauth/* /.well-known/* /portal/*）"] = function()
    local sec = section(body, "R27/R28/R29 用户中心协议端点直通")
    assert(sec:find("/oauth/*", 1, true), "须注册 /oauth/* 直通路由")
    assert(sec:find("/.well-known/*", 1, true), "须注册 /.well-known/* 直通路由")
    assert(sec:find("/portal/*", 1, true), "须注册 /portal/* 直通路由")
    assert(sec:find("USER_CENTER_UPSTREAM", 1, true), "上游须为 user-center")
    assert(sec:find("DIRECT_LIMIT", 1, true), "直通路由须有限流")
    assert(not sec:find("YIBOT_UPSTREAM", 1, true), "不得再指向 YiBot")
end

cases["CORS 白名单放行 Station 门户来源（5174）并保留 Chatte（5173）"] = function()
    local pos = script:find("CORS_ALLOW_ORIGINS=", 1, true)
    assert(pos, "须声明 CORS_ALLOW_ORIGINS")
    local line = script:sub(pos):match("^([^\n]*)")
    local d1 = line:find(":-", 1, true)
    assert(d1, "CORS_ALLOW_ORIGINS 须支持环境变量覆盖并带默认值")
    local d2 = line:find("}", d1, true)
    assert(d2, "CORS_ALLOW_ORIGINS 默认值须以 } 收尾")
    local def = line:sub(d1 + 2, d2 - 1)
    assert(def:find("http://localhost:5173", 1, true),
        "须保留 Chatte 前端来源 http://localhost:5173")
    assert(def:find("http://127.0.0.1:5173", 1, true),
        "须保留 Chatte 前端来源 http://127.0.0.1:5173")
    assert(def:find("http://localhost:5174", 1, true),
        "须放行 Station 门户来源 http://localhost:5174")
    assert(def:find("http://127.0.0.1:5174", 1, true),
        "须放行 Station 门户来源 http://127.0.0.1:5174")
end

cases["旧登录路由已下线（/user/login、/user/token/refresh）"] = function()
    assert(not body:find('"/user/login"', 1, true), "/user/login 路由须下线")
    assert(not body:find('"/user/token/refresh"', 1, true),
        "/user/token/refresh 路由须下线")
end

cases["管理面路由到 user-center（RS256/JWKS 验签）"] = function()
    local sec = section(body, "R30 管理面")
    assert(sec:find("/admin/*", 1, true), "须注册 /admin/* 路由")
    assert(sec:find("USER_CENTER_UPSTREAM", 1, true), "上游须为 user-center")
    assert(sec:find("jwt_identity_from", 1, true), "须声明身份来源")
    assert(sec:find('"rs256"', 1, true), "管理面须走 RS256 自验签")
    assert(sec:find("jwks_url", 1, true), "须声明 JWKS 公钥来源")
end

cases["用户路由改用 jwt-auth（RS256 + JWKS），不再用共享密钥验签"] = function()
    local sec = section(body, "R25 业务 auth 透传：/user/* /chat/*")
    assert(sec:find("jwt_identity_from", 1, true), "须声明身份来源")
    assert(sec:find('"rs256"', 1, true), "用户路由须走 RS256 自验签")
    assert(sec:find("jwks_url", 1, true), "须声明 JWKS 公钥来源")
    assert(sec:find("USER_CENTER_JWKS_URL", 1, true), "JWKS 地址须来自环境变量")
    assert(not sec:find("jwt_secret", 1, true),
        "用户路由不得再用 jwt_secret 验签（两套算法不混用）")
    assert(sec:find("YIBOT_UPSTREAM", 1, true), "/user/*（含 /user/quota）上游不变")
end

cases["服务/Agent 路由仍以 HS256 + 密钥 K 校验"] = function()
    for _, marker in ipairs({ "R20 MCP 工具通道", "R21 SSE 对话", "R22 SSE 取消" }) do
        local sec = section(body, marker)
        assert(sec:find("jwt_secret", 1, true),
            marker .. " 仍须用 jwt_secret（HS256 + 密钥 K）")
    end
end

cases["user-center 上游走 Nacos discovery（多实例分流与摘除）"] = function()
    assert(script:find("service_name\"%s*:%s*\"dubhe%-user%-center\""),
        "user-center 上游须按服务名做 Nacos discovery")
    assert(script:find("discovery_type\"%s*:%s*\"nacos\""),
        "须为 nacos discovery 类型")
end

return cases
