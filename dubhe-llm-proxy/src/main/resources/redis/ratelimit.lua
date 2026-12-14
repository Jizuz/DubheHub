-- llm-proxy 模型维度限流的服务端脚本（原子 refill + take）。
--
-- 与 gateway-plugins/src/gov_ratelimit_redis.lua 的脚本**同源**：
-- need=1（即 RPM 场景）时两者行为完全一致，差异仅在于本脚本多支持
-- 「一次取用 N 个令牌」（TPM 场景按估算 token 扣减）。
--
-- 桶状态：hash {t=tokens, l=last_refill}
-- KEYS[1] 限流键（如 rl:llm:med-compose）
-- ARGV[1] rate    每秒补充速率
-- ARGV[2] burst   桶容量
-- ARGV[3] now     当前时间（秒）
-- ARGV[4] need    本次取用令牌数（缺省 1）
-- 返回 {allowed(1/0), retry_after}
local key = KEYS[1]
local rate, burst, now = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local need = tonumber(ARGV[4])
if not need or need < 1 then need = 1 end
local tokens = tonumber(redis.call('HGET', key, 't'))
local last = tonumber(redis.call('HGET', key, 'l'))
if not tokens or not last then
    tokens = burst
    last = now
end
local elapsed = now - last
if elapsed > 0 then
    tokens = math.min(burst, tokens + elapsed * rate)
    last = now
end
local allowed = tokens >= need
local retry_after = 0
if allowed then
    tokens = tokens - need
else
    retry_after = math.max(1, math.ceil((need - tokens) / rate))
end
redis.call('HSET', key, 't', tokens, 'l', last)
redis.call('EXPIRE', key, math.ceil(2 * burst / rate) + 1)
return { allowed and 1 or 0, retry_after }
