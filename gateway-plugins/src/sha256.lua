-- 纯 Lua SHA-256 / HMAC-SHA256（零依赖；Lua 5.4 与 LuaJIT/APISIX 双兼容）。
-- 注意：Lua 语法为全文件静态解析，任何运行时分支都救不了 5.3+ 位运算符
-- 语法；故位运算一律采用纯算术实现（语义 = 无符号 32 位）。
local sha256 = {}

local POW2 = {}
for i = 0, 32 do
    POW2[i] = 2 ^ i
end

local function band(x, y)
    local r, p = 0, 1
    for _ = 1, 32 do
        if x % 2 == 1 and y % 2 == 1 then
            r = r + p
        end
        x = (x - x % 2) / 2
        y = (y - y % 2) / 2
        p = p * 2
    end
    return r
end

local function bxor(x, y)
    local r, p = 0, 1
    for _ = 1, 32 do
        local a, b = x % 2, y % 2
        if a ~= b then
            r = r + p
        end
        x = (x - a) / 2
        y = (y - b) / 2
        p = p * 2
    end
    return r
end

local function bnot(x)
    -- x ∈ [0, 2^32) 时按位非等价于全 1 减 x
    return 0xffffffff - x
end

local function ror(x, n)
    local low = x % POW2[n]
    return math.floor(x / POW2[n]) + low * POW2[32 - n]
end

local function rshift(x, n)
    return math.floor(x / POW2[n])
end

local function pack_be(v, nbytes)
    local bytes = {}
    for i = nbytes, 1, -1 do
        bytes[i] = string.char(v % 256)
        v = math.floor(v / 256)
    end
    return table.concat(bytes)
end

local function unpack_be4(s, off)
    local b1, b2, b3, b4 = s:byte(off, off + 3)
    return b1 * 0x1000000 + b2 * 0x10000 + b3 * 0x100 + b4
end

local hex = {}
for i = 0, 255 do
    hex[i] = string.format("%02x", i)
end

function sha256.tohex(bytes)
    local out = {}
    for i = 1, #bytes do
        out[i] = hex[string.byte(bytes, i)]
    end
    return table.concat(out)
end

local K = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b,
    0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01,
    0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7,
    0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc,
    0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152,
    0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
    0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
    0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819,
    0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08,
    0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f,
    0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
    0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
}

local function rrotate(x, n)
    return ror(x, n)
end

function sha256.digest(msg)
    local h = { 0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19 }
    local len = #msg
    msg = msg .. "\128" .. string.rep("\0",
            (55 - len) % 64) ..
            pack_be(len * 8, 8)
    for off = 1, #msg, 64 do
        local w = {}
        for i = 0, 15 do
            w[i + 1] = unpack_be4(msg, off + i * 4)
        end
        for i = 17, 64 do
            local s0 = bxor(bxor(rrotate(w[i - 15], 7),
                    rrotate(w[i - 15], 18)),
                    rshift(w[i - 15], 3))
            local s1 = bxor(bxor(rrotate(w[i - 2], 17),
                    rrotate(w[i - 2], 19)),
                    rshift(w[i - 2], 10))
            w[i] = band(w[i - 16] + s0 + w[i - 7] + s1, 0xffffffff)
        end
        local a, b, c, d, e, f, g, hh =
        h[1], h[2], h[3], h[4], h[5], h[6], h[7], h[8]
        for i = 1, 64 do
            local s1 = bxor(bxor(rrotate(e, 6), rrotate(e, 11)),
                    rrotate(e, 25))
            local ch = bxor(band(e, f), band(bnot(e), g))
            local t1 = band(hh + s1 + ch + K[i] + w[i], 0xffffffff)
            local s0 = bxor(bxor(rrotate(a, 2), rrotate(a, 13)),
                    rrotate(a, 22))
            local maj = bxor(bxor(band(a, b), band(a, c)), band(b, c))
            local t2 = band(s0 + maj, 0xffffffff)
            hh, g, f, e, d, c, b, a = g, f, e,
                    band(d + t1, 0xffffffff),
                    c, b, a, band(t1 + t2, 0xffffffff)
        end
        h[1] = band(h[1] + a, 0xffffffff)
        h[2] = band(h[2] + b, 0xffffffff)
        h[3] = band(h[3] + c, 0xffffffff)
        h[4] = band(h[4] + d, 0xffffffff)
        h[5] = band(h[5] + e, 0xffffffff)
        h[6] = band(h[6] + f, 0xffffffff)
        h[7] = band(h[7] + g, 0xffffffff)
        h[8] = band(h[8] + hh, 0xffffffff)
    end
    local out = {}
    for i = 1, 8 do
        out[i] = pack_be(h[i], 4)
    end
    return table.concat(out)
end

function sha256.hmac_sha256(key, msg)
    if #key > 64 then
        key = sha256.digest(key)
    end
    key = key .. string.rep("\0", 64 - #key)
    local ipad = key:gsub(".", function(c)
        return string.char(bxor(c:byte(), 0x36))
    end)
    local opad = key:gsub(".", function(c)
        return string.char(bxor(c:byte(), 0x5c))
    end)
    return sha256.digest(opad .. sha256.digest(ipad .. msg))
end

return sha256
