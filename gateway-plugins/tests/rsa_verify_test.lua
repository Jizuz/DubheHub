-- RS256 验签模块的纯逻辑测试（task 11.1/11.2：网关以 JWKS 公钥校验 RS256 用户令牌）。
--
-- 覆盖：base64url 编解码、JWK→PEM（DER 编码）、JWT 切分、kid 命中。
-- 签名验签本身依赖 OpenResty 的 resty.openssl（仅 APISIX 环境具备），
-- 由端到端验收脚本（deploy/e2e_gateway_usercenter.sh）覆盖。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local rsa = require("src.rsa_verify")

local cases = {}

cases["base64url 编解码可逆"] = function()
    local raw = "\x00\x01\x02hello-world\xff"
    local enc = rsa.b64url_encode(raw)
    assert(not enc:find("+"), "base64url 不得含 +")
    assert(not enc:find("/"), "base64url 不得含 /")
    assert(not enc:find("="), "base64url 不得含 padding")
    assert(rsa.b64url_decode(enc) == raw, "编解码须可逆")
end

cases["base64url 非法编码长度与非法字符被拒"] = function()
    -- %4==1 的长度在 base64 中不存在合法编码（1 字符 + 3 padding 非有效组），
    -- 静默按 0 解码会产生垃圾字节并可能掩盖攻击者构造
    assert(rsa.b64url_decode("A") == nil, "长度 %4==1 须拒绝")
    assert(rsa.b64url_decode("abcde") == nil, "长度 %4==1 须拒绝")
    -- 非法字符不得静默按 0 解码
    assert(rsa.b64url_decode("a!cd") == nil, "非法字符须拒绝")
    assert(rsa.b64url_decode("ab\0d") == nil, "NUL 字节须拒绝")
    -- base64url 的 - 与 _ 合法
    assert(rsa.b64url_decode("ab-d") ~= nil, "base64url '-' 须按 + 解码")
    assert(rsa.b64url_decode("ab_d") ~= nil, "base64url '_' 须按 / 解码")
    -- 合法长度与尾部 padding 回归
    assert(rsa.b64url_decode("AA") == "\0", "%4==2 合法（1 字节）")
    assert(rsa.b64url_decode("AAA") == "\0\0", "%4==3 合法（2 字节）")
    assert(rsa.b64url_decode("AA==") == "\0", "尾部 padding 须正确裁剪（1 字节）")
    assert(rsa.b64url_decode("AAA=") == "\0\0", "尾部 padding 须正确裁剪（2 字节）")
end

cases["JWK(RSA) → PEM：SubjectPublicKeyInfo 结构正确"] = function()
    -- 1024 位测试密钥（n/e 为 base64url）
    local jwk = {
        kty = "RSA",
        n = "sXchDaQebHnPiGvyDOAT4saGEUetSyo9MKLOoWFsueri23bOdgWp4Dy1WlUzewbgBHod5pcM9H95GQRV3JDXboIRROSBigeC5yjU1hGzHHyXss8UDprecbAYxknTcQkhslANGRUZmdTOQ5qTRsLAt6BTYuyvVRdhS8exSZEy_c4gs_7svlJJQ4H9_NxsiIoLwAEk7-Q3UXERGYw_75IDrGA84-lA_-Ct4eTlXHBIY2EaV7t7LjJaynVJCpkv4LKjTTAumiGUIuQhrNhZLuF_RJLqHpM2kgWFLU7-VTdL1VbC2tejvcI2BlMkEpk1BzBZI0KQB0GaDWFLN-aEAw3vRw",
        e = "AQAB",
    }
    local pem = rsa.jwk_to_pem(jwk)
    assert(pem, "JWK 须能转 PEM: " .. tostring(rsa.jwk_to_pem(jwk)))
    assert(pem:find("^%-%-%-%-%-BEGIN PUBLIC KEY%-%-%-%-%-"), "PEM 头须为 PUBLIC KEY")
    assert(pem:find("%-%-%-%-%-END PUBLIC KEY%-%-%-%-%-\n?$"), "PEM 尾须为 PUBLIC KEY")
    -- DER 内容须含 rsaEncryption OID（06 09 2a 86 48 86 f7 0d 01 01 01）
    local body = pem:match("%-%-%-%-%-BEGIN PUBLIC KEY%-%-%-%-%-(.+)%-%-%-%-%-END") or ""
    local der = rsa.b64url_decode((body:gsub("%s", ""):gsub("-", "+"):gsub("_", "/")))
    assert(der, "PEM 体须可 base64 解码")
    assert(der:sub(1, 1) == "\x30", "SPKI 须以 SEQUENCE 开头")
    assert(der:find("\x06\x09\x2a\x86\x48\x86\xf7\x0d\x01\x01\x01", 1, true),
        "SPKI 须含 rsaEncryption OID")
end

cases["非法 JWK 被拒"] = function()
    assert(not rsa.jwk_to_pem({ kty = "EC", n = "x", e = "y" }), "非 RSA 须拒")
    assert(not rsa.jwk_to_pem({ kty = "RSA" }), "缺字段须拒")
end

cases["JWT 切分与头解析"] = function()
    local h = rsa.b64url_encode('{"alg":"RS256","kid":"kid-1"}')
    local p = rsa.b64url_encode('{"sub":"42"}')
    local token = h .. "." .. p .. ".sig"
    local a, b, c = rsa.split(token)
    assert(a == h and b == p and c == "sig", "须切成三段")
    assert(rsa.split("not-a-jwt") == nil, "非法令牌须返回 nil")

    local header = rsa.header_of(token)
    assert(header and header.alg == "RS256", "头须可解析")
    assert(header.kid == "kid-1", "kid 须可解析")
end

cases["JWKS 按 kid 取公钥；未命中返回 nil"] = function()
    local document = {
        keys = {
            { kty = "RSA", kid = "kid-1", n = "AQAB", e = "AQAB" },
        },
    }
    rsa.reset_cache()
    -- 缓存未预热时按 URL 隔离
    local pem, err = rsa.pem_for_kid("http://uc/.well-known/jwks.json", "kid-1")
    assert(not pem, "未预热时不得返回公钥: " .. tostring(err))

    -- 直接用文档取 PEM（命中 kid）
    local p2 = rsa.pem_of(document, "kid-1")
    assert(p2, "命中 kid 须取到 PEM")
    assert(not rsa.pem_of(document, "kid-unknown"), "未命中 kid 须返回 nil")
end

return cases
