package com.dubhehub.llmproxy.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Redis 令牌桶限流器（生产实现；多副本共享计数）。
 *
 * <p>服务端 Lua 脚本原子完成 refill + take（单 key 一次 RTT），
 * 语义与既有 {@code gateway-plugins/src/gov_ratelimit_redis.lua} 同源，
 * 另支持「一次取用 N 个令牌」（TPM 场景按估算 token 扣减）。
 *
 * <p><b>fail-open</b>：Redis 不可达时放行并告警——限流是<b>保护性</b>能力，
 * 不是正确性依赖；因 Redis 抖动阻断全部模型调用是本末倒置。
 *
 * <p><b>全响应式</b>：WebFlux 栈上不可用阻塞调用（{@code .block()}），
 * 否则在事件循环线程抛异常（端到端联调实测）。
 */
public class RedisRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);

    /** 服务端脚本（资源文件，与 Lua 版同源）。 */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SCRIPT = RedisScript.of(
            new ClassPathResource("redis/ratelimit.lua"), List.class);

    private final ReactiveRedisOperations<String, String> redis;

    public RedisRateLimiter(ReactiveRedisOperations<String, String> redis) {
        this.redis = redis;
    }

    @Override
    public Mono<Decision> tryAcquire(String key, double rate, int burst, double tokens,
                                     double nowSeconds) {
        if (rate <= 0 || burst <= 0) {
            return Mono.just(Decision.permitted());
        }
        List<Object> args = List.of(
                String.valueOf(rate), String.valueOf(burst),
                String.valueOf(nowSeconds), String.valueOf(tokens));
        return redis.execute(SCRIPT, List.of(key), args)
                .next()
                .map(result -> {
                    if (result == null || result.size() < 2) {
                        log.warn("redis ratelimit malformed result, fail-open: key={}", key);
                        return Decision.fallbackOpen();
                    }
                    Object allowedRaw = result.get(0);
                    Object retryRaw = result.get(1);
                    boolean allowed = allowedRaw != null
                            && String.valueOf(allowedRaw).trim().equals("1");
                    int retryAfter = retryRaw == null ? 0
                            : (int) Double.parseDouble(String.valueOf(retryRaw));
                    return allowed ? Decision.permitted() : Decision.denied(retryAfter);
                })
                .defaultIfEmpty(Decision.fallbackOpen())
                .onErrorResume(err -> {
                    // Redis 不可达 → fail-open 放行并告警
                    log.warn("redis ratelimit degraded, fail-open: key={}, err={}",
                            key, err.getMessage());
                    return Mono.just(Decision.fallbackOpen());
                });
    }
}
