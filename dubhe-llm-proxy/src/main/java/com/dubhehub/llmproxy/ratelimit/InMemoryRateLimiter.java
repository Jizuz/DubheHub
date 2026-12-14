package com.dubhehub.llmproxy.ratelimit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import reactor.core.publisher.Mono;

/**
 * 内存令牌桶（测试与单机开发用；生产用 Redis 实现）。
 *
 * <p>语义与 Redis 实现的服务端脚本一致：桶状态 {@code {t=tokens, l=last_refill}}，
 * refill 按 elapsed × rate 补充、上限 burst，take 后扣减。
 */
public class InMemoryRateLimiter implements RateLimiter {

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    private static final class Bucket {
        double tokens;
        double lastRefill;
    }

    @Override
    public Mono<Decision> tryAcquire(String key, double rate, int burst, double tokens,
                                     double nowSeconds) {
        if (rate <= 0 || burst <= 0) {
            return Mono.just(Decision.permitted());
        }
        return Mono.fromSupplier(() -> {
                    Bucket bucket = buckets.computeIfAbsent(key, k -> {
                        Bucket b = new Bucket();
                        b.tokens = burst;
                        b.lastRefill = nowSeconds;
                        return b;
                    });
                    synchronized (bucket) {
                        double elapsed = nowSeconds - bucket.lastRefill;
                        if (elapsed > 0) {
                            bucket.tokens = Math.min(burst, bucket.tokens + elapsed * rate);
                            bucket.lastRefill = nowSeconds;
                        }
                        if (bucket.tokens >= tokens) {
                            bucket.tokens -= tokens;
                            return Decision.permitted();
                        }
                        int retryAfter = (int) Math.max(1,
                                Math.ceil((tokens - bucket.tokens) / rate));
                        return Decision.denied(retryAfter);
                    }
                })
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    /** 桶当前余量（测试观测）。 */
    public double remaining(String key) {
        Bucket b = buckets.get(key);
        return b == null ? 0 : b.tokens;
    }
}
