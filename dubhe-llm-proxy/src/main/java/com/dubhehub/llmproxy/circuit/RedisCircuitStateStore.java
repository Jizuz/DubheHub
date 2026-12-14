package com.dubhehub.llmproxy.circuit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Redis 熔断共享态（生产实现；三键，与 YiBot {@code ProviderRegistry} 同构）。
 *
 * <ul>
 *   <li>{@code llm:fo:state:{key}} —— 熔断状态（closed/open/half_open），带 TTL 自愈；</li>
 *   <li>{@code llm:fo:fail:{key}}  —— 连续失败计数（成功即删，重置）；</li>
 *   <li>{@code llm:fo:probe:{key}} —— 半开探测单飞锁（SET NX EX）。</li>
 * </ul>
 *
 * <p><b>为什么必须是 Redis</b>：llm-proxy 多副本部署——进程内熔断会导致
 * 「部分副本仍打故障模型」，切换时机无法全局对齐（方案 D9）。
 *
 * <p><b>为什么全响应式</b>：llm-proxy 跑在 WebFlux 上，阻塞调用（{@code .block()}）
 * 在 Reactor 事件循环线程上会直接抛异常——端到端联调时该缺陷导致熔断状态读
 * 全部失败、模型调用被误判为「候选链耗尽」。此处全部使用响应式 API，不跨线程阻塞。
 */
public class RedisCircuitStateStore implements CircuitStateStore {

    private static final Logger log = LoggerFactory.getLogger(RedisCircuitStateStore.class);

    private static final String STATE_PREFIX = "llm:fo:state:";
    private static final String FAIL_PREFIX = "llm:fo:fail:";
    private static final String PROBE_PREFIX = "llm:fo:probe:";

    /** 状态键 TTL 的保守上限（实际冷却由策略给出；TTL 过短会导致熔断提前失效）。 */
    private static final long STATE_TTL_FALLBACK_SECONDS = 600;

    private final ReactiveRedisOperations<String, String> redis;
    private final Supplier<Long> clock;

    public RedisCircuitStateStore(ReactiveRedisOperations<String, String> redis) {
        this(redis, () -> Instant.now().getEpochSecond());
    }

    public RedisCircuitStateStore(ReactiveRedisOperations<String, String> redis,
                                  Supplier<Long> clock) {
        this.redis = redis;
        this.clock = clock;
    }

    private static String stateKey(String key) {
        return STATE_PREFIX + key;
    }

    private static String failKey(String key) {
        return FAIL_PREFIX + key;
    }

    private static String probeKey(String key) {
        return PROBE_PREFIX + key;
    }

    @Override
    public Mono<State> currentState(String key, long cooldownSecs) {
        return read(stateKey(key)).map(raw -> {
            int idx = raw.indexOf(':');
            if (idx < 0) {
                return State.CLOSED;
            }
            String state = raw.substring(0, idx);
            long openedAt;
            try {
                openedAt = Long.parseLong(raw.substring(idx + 1));
            } catch (NumberFormatException e) {
                return State.CLOSED;
            }
            if ("open".equals(state)) {
                return (clock.get() - openedAt >= cooldownSecs)
                        ? State.HALF_OPEN : State.OPEN;
            }
            return State.CLOSED;
        }).defaultIfEmpty(State.CLOSED);
    }

    @Override
    public Mono<Long> recordFailure(String key, long failTtlSecs) {
        String k = failKey(key);
        return redis.opsForValue().increment(k)
                .flatMap(count -> {
                    if (count != null && count == 1L) {
                        return redis.expire(k, Duration.ofSeconds(Math.max(failTtlSecs, 1)))
                                .thenReturn(count);
                    }
                    return Mono.just(count);
                })
                .defaultIfEmpty(0L)
                .onErrorResume(err -> {
                    log.warn("redis recordFailure degraded: key={}, err={}", key, err.getMessage());
                    return Mono.just(0L);
                });
    }

    @Override
    public Mono<Void> recordSuccess(String key) {
        return redis.delete(failKey(key))
                .then(redis.delete(stateKey(key)))
                .then()
                .onErrorResume(err -> {
                    log.warn("redis recordSuccess degraded: key={}, err={}", key, err.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Void> trip(String key) {
        long openedAt = clock.get();
        return redis.opsForValue().set(stateKey(key), "open:" + openedAt)
                .then(redis.expire(stateKey(key),
                        Duration.ofSeconds(STATE_TTL_FALLBACK_SECONDS)))
                .then()
                .onErrorResume(err -> {
                    log.warn("redis trip degraded: key={}, err={}", key, err.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Long> failureCount(String key) {
        return read(failKey(key))
                .map(v -> {
                    try {
                        return Long.parseLong(v);
                    } catch (NumberFormatException e) {
                        return 0L;
                    }
                })
                .defaultIfEmpty(0L);
    }

    @Override
    public Mono<Boolean> tryAcquireProbeLock(String key, long lockTtlSecs) {
        return redis.opsForValue()
                .setIfAbsent(probeKey(key), "1",
                        Duration.ofSeconds(Math.max(lockTtlSecs, 1)))
                .map(Boolean.TRUE::equals)
                .defaultIfEmpty(false)
                .onErrorResume(err -> {
                    log.warn("redis probe lock degraded: key={}, err={}", key, err.getMessage());
                    return Mono.just(false);
                });
    }

    /** 读字符串（失败降级为空，不抛）。 */
    private Mono<String> read(String key) {
        return redis.opsForValue().get(key)
                .onErrorResume(err -> {
                    log.warn("redis read degraded: key={}, err={}", key, err.getMessage());
                    return Mono.empty();
                });
    }
}
