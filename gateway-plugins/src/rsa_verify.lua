-- RS256 验签（用户令牌，decouple-user-center）。
--
-- 职责边界：
-- - **验签方只持公钥**——公钥来自用户中心的 JWKS 端点（/​.well-known/jwks.json）；
-- - 签名算法白名单**只认 RS256**（HS256 等一律拒绝，防算法混淆）；
-- - 载荷（payload）交给调用方消费（sub / exp / scopes），本模块不解释业务语义。
--
-- 实现说明：
-- - JWK（RSA 的 n/e）→ PEM（SubjectPublicKeyInfo）由本模块自行做 DER 编码——
--   这样不依赖任何第三方 JWK 库，行为完全可控；
-- - 验签用 OpenResty 自带的 resty.openssl（APISIX 镜像内置）；
--   本模块在**无 OpenResty 的环境**下仍可加载（openssl 为惰性依赖），
--   纯函数部分（base64url / DER / PEM / 令牌切分）可在本地单测覆盖。

-- 用仓库自带的纯 Lua JSON 实现（无 OpenResty 环境亦可加载，便于本地单测）
local json = require("src.json")

local M = {}

-- JWKS 缓存（每 worker 一份）：kid → PEM
local cache = {
    pems = {},
    fetched_at = 0,
    url = nil,
}

-- 公钥缓存有效期（秒）——过期后在请求线程里异步刷新
local CACHE_TTL = 300

-- ---------------- base64url ----------------

local B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

-- 字符 → 值（模块级构建一次）
local LOOKUP = {}
for i = 1, #B64 do
    LOOKUP[B64:sub(i, i)] = i - 1
end

--- base64url 解码 → 原始字节串
-- 拒绝两类非法输入（不静默按 0 解码产生垃圾字节）：
-- 1. 剥离尾部 padding 后长度 %4==1：base64 中不存在合法编码；
-- 2. 含码表外字符（"=" 仅允许作为尾部 padding）。
-- @param s base64url 字符串
-- @return 原始字节串（失败返回 nil）
function M.b64url_decode(s)
    if type(s) ~= "string" then return nil end
    s = s:gsub("-", "+"):gsub("_", "/")
    local padding = 0
    s = s:gsub("=+$", function(m) padding = #m return "" end)
    if padding > 2 then return nil end
    local rem = #s % 4
    if rem == 1 then return nil end
    for i = 1, #s do
        if not LOOKUP[s:sub(i, i)] then return nil end
    end
    local pad = (4 - rem) % 4
    if pad > 0 then
        s = s .. string.rep("A", pad) -- 以 A(=0) 填充，统一数值路径
    end
    local out = {}
    for i = 1, #s, 4 do
        local v1 = LOOKUP[s:sub(i, i)]
        local v2 = LOOKUP[s:sub(i + 1, i + 1)]
        local v3 = LOOKUP[s:sub(i + 2, i + 2)]
        local v4 = LOOKUP[s:sub(i + 3, i + 3)]
        local n = v1 * 262144 + v2 * 4096 + v3 * 64 + v4
        out[#out + 1] = string.char(math.floor(n / 65536) % 256,
                math.floor(n / 256) % 256, n % 256)
    end
    local raw = table.concat(out)
    if pad == 1 then
        raw = raw:sub(1, #raw - 1)
    elseif pad == 2 then
        raw = raw:sub(1, #raw - 2)
    end
    return raw
end

--- base64url 编码（无 padding）
-- @param raw 原始字节串
-- @return base64url 字符串
function M.b64url_encode(raw)
    local out = {}
    for i = 1, #raw, 3 do
        local b1, b2, b3 = raw:byte(i), raw:byte(i + 1), raw:byte(i + 2)
        local has2 = raw:byte(i + 1) ~= nil
        local has3 = raw:byte(i + 2) ~= nil
        b2 = b2 or 0
        b3 = b3 or 0
        local c1 = math.floor(b1 / 4) + 1
        local c2 = (b1 % 4) * 16 + math.floor(b2 / 16) + 1
        local c3 = (b2 % 16) * 4 + math.floor(b3 / 64) + 1
        local c4 = (b3 % 64) + 1
        local chunk = B64:sub(c1, c1) .. B64:sub(c2, c2)
        if has2 then
            chunk = chunk .. B64:sub(c3, c3)
        else
            chunk = chunk .. "="
        end
        if has3 then
            chunk = chunk .. B64:sub(c4, c4)
        else
            chunk = chunk .. "="
        end
        out[#out + 1] = chunk
    end
    return (table.concat(out):gsub("+", "-"):gsub("/", "_"):gsub("=+$", ""))
end

-- ---------------- DER / PEM ----------------

--- DER 长度前缀
local function der_length(n)
    if n < 0x80 then
        return string.char(n)
    end
    local bytes = {}
    local v = n
    while v > 0 do
        bytes[#bytes + 1] = string.char(v % 256)
        v = math.floor(v / 256)
    end
    local out = {}
    for i = #bytes, 1, -1 do
        out[#out + 1] = bytes[i]
    end
    return string.char(0x80 + #out) .. table.concat(out)
end

--- DER INTEGER（去掉前导 0，必要时补 0x00 保证正数）
local function der_integer(bytes)
    local i = 1
    while i < #bytes and bytes:byte(i) == 0 do
        i = i + 1
    end
    local body = bytes:sub(i)
    if body == "" then
        body = "\x00"
    end
    if body:byte(1) >= 0x80 then
        body = "\x00" .. body
    end
    return "\x02" .. der_length(#body) .. body
end

--- DER SEQUENCE
local function der_sequence(content)
    return "\x30" .. der_length(#content) .. content
end

-- rsaEncryption 的 AlgorithmIdentifier（OID 1.2.840.113549.1.1.1 + NULL）
local ALGID = "\x30\x0d\x06\x09\x2a\x86\x48\x86\xf7\x0d\x01\x01\x01\x05\x00"

--- JWK（RSA）→ PEM（SubjectPublicKeyInfo）
-- @param jwk JWK 表（kty/n/e）
-- @return PEM 字符串；失败返回 nil + 原因
function M.jwk_to_pem(jwk)
    if type(jwk) ~= "table" or jwk.kty ~= "RSA" or not jwk.n or not jwk.e then
        return nil, "非 RSA JWK"
    end
    local n = M.b64url_decode(jwk.n)
    local e = M.b64url_decode(jwk.e)
    if not n or not e then
        return nil, "JWK 字段解码失败"
    end
    local pkcs1 = der_sequence(der_integer(n) .. der_integer(e))
    local bitstring = "\x03" .. der_length(#pkcs1 + 1) .. "\x00" .. pkcs1
    local spki = der_sequence(ALGID .. bitstring)
    local b64 = M.b64url_encode(spki):gsub("-", "+"):gsub("_", "/")
    return "-----BEGIN PUBLIC KEY-----\n" .. b64 .. "\n-----END PUBLIC KEY-----\n"
end

-- ---------------- 令牌切分 ----------------

--- 切分 JWT（header.payload.signature）
-- @param token 令牌串
-- @return header_b64, payload_b64, signature_b64
function M.split(token)
    if type(token) ~= "string" then return nil end
    return token:match("^([%w%-_]+)%.([%w%-_]+)%.([%w%-_]+)$")
end

--- 读令牌头（不解签名，仅用于取 kid / alg）
-- @param token 令牌串
-- @return header 表；失败返回 nil
function M.header_of(token)
    local h = M.split(token)
    if not h then return nil end
    local decoded = json.decode(M.b64url_decode(h))
    if type(decoded) ~= "table" then return nil end
    return decoded
end

-- ---------------- JWKS 缓存 ----------------

--- 从 JWKS 文档取某 kid 的 PEM
-- @param document JWKS 文档
-- @param kid kid
-- @return PEM；未命中返回 nil
function M.pem_of(document, kid)
    if type(document) ~= "table" or type(document.keys) ~= "table" then
        return nil
    end
    for _, jwk in ipairs(document.keys) do
        if jwk.kid == kid and jwk.kty == "RSA" then
            return M.jwk_to_pem(jwk)
        end
    end
    return nil
end

--- 拉取 JWKS（阻塞——只能在 init / 定时器里调用）
-- @param url JWKS 地址
-- @return JWKS 文档；失败返回 nil + 原因
function M.fetch_jwks(url)
    local http = require("resty.http")
    local httpc = http.new()
    httpc:set_timeout(3000)
    local res, err = httpc:request_uri(url, { method = "GET" })
    if not res then
        return nil, "JWKS 拉取失败: " .. tostring(err)
    end
    if res.status ~= 200 then
        return nil, "JWKS HTTP " .. res.status
    end
    local doc = json.decode(res.body)
    if type(doc) ~= "table" then
        return nil, "JWKS 解析失败"
    end
    return doc
end

--- 刷新 JWKS 缓存（**阻塞**——只能在 init / 定时器里调用）
-- @param url JWKS 地址
-- @return 成功 true；失败 false + 原因
function M.refresh(url)
    if not url then
        return false, "缺少 JWKS 地址"
    end
    local document, err = M.fetch_jwks(url)
    if not document then
        return false, err
    end
    cache.url = url
    cache.fetched_at = os.time()
    cache.pems = {}
    for _, jwk in ipairs(document.keys or {}) do
        local p = M.jwk_to_pem(jwk)
        if p and jwk.kid then
            cache.pems[jwk.kid] = p
        end
    end
    return true
end

--- 预热缓存（init 阶段调用——阻塞只发生在此处）
-- @param url JWKS 地址
-- @return 成功 true；失败 false + 原因
function M.warm(url)
    return M.refresh(url)
end

--- 取某 kid 的公钥 PEM（**只读缓存**，请求线程内不发起网络请求）
-- @param url JWKS 地址
-- @param kid kid
-- @return PEM；未命中返回 nil + 原因
function M.pem_for_kid(url, kid)
    if not url or not kid then
        return nil, "缺少 JWKS 地址或 kid"
    end
    if cache.url ~= url then
        return nil, "JWKS 尚未预热"
    end
    local pem = cache.pems[kid]
    if not pem then
        return nil, "kid 未在 JWKS 中"
    end
    return pem
end

--- 缓存是否已过期（供请求线程判定是否需要异步刷新）
-- @return 过期 true
function M.cache_expired()
    if cache.fetched_at == 0 then
        return true
    end
    return (os.time() - cache.fetched_at) > CACHE_TTL
end

--- 缓存状态（测试 / 运维观测用）
-- @return {pems=数量, fetched_at=时刻, url=地址}
function M.cache_state()
    local count = 0
    for _ in pairs(cache.pems) do count = count + 1 end
    return { pems = count, fetched_at = cache.fetched_at, url = cache.url }
end

--- 清空缓存（测试用）
function M.reset_cache()
    cache.pems = {}
    cache.fetched_at = 0
    cache.url = nil
end

-- ---------------- 验签 ----------------

--- RS256 验签
-- @param token 令牌串
-- @param pem 公钥 PEM
-- @return 载荷表；失败返回 nil + 原因
function M.verify_rs256(token, pem)
    local h, p, s = M.split(token)
    if not h then
        return nil, "令牌格式非法"
    end
    local header = json.decode(M.b64url_decode(h))
    if type(header) ~= "table" then
        return nil, "令牌头非法"
    end
    if header.alg ~= "RS256" then
        return nil, "算法不受支持: " .. tostring(header.alg)
    end
    local ok_openssl, openssl_pkey = pcall(require, "resty.openssl.pkey")
    if not ok_openssl then
        return nil, "验签依赖不可用（resty.openssl）"
    end
    local pkey, key_err = openssl_pkey.new(pem)
    if not pkey then
        return nil, "公钥不可用: " .. tostring(key_err)
    end
    local signature = M.b64url_decode(s)
    if not signature then
        return nil, "签名解码失败"
    end
    local verified = pkey:verify(signature, h .. "." .. p, "sha256")
    if not verified then
        return nil, "签名校验失败"
    end
    local payload = json.decode(M.b64url_decode(p))
    if type(payload) ~= "table" then
        return nil, "载荷非法"
    end
    return payload
end

return M
