package com.dubhehub.llmproxy.circuit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import reactor.core.publisher.Mono;

/**
 * 内存熔断态（测试与单机开发用；生产用 Redis 实现）。
 *
 * <p>语义与 Redis 实现逐点一致——两份独立实现互为等价性校验，
 * 与既有 Lua 限流器「memory / redis 双后端」的策略同构。
 */
public class InMemoryCircuitStateStore implements CircuitStateStore {

    private final Map<String, Long> openedAt = new ConcurrentHashMap<>();
    private final Map<String, Long> failures = new ConcurrentHashMap<>();
    private final Map<String, Long> probeLocks = new ConcurrentHashMap<>();
    private final AtomicLong clock = new AtomicLong(System.currentTimeMillis() / 1000);

    /** 测试注入时间源，避免依赖真实时钟。 */
    public void setNow(long epochSeconds) {
        clock.set(epochSeconds);
    }

    private long now() {
        return clock.get();
    }

    @Override
    public Mono<State> currentState(String key, long cooldownSecs) {
        Long opened = openedAt.get(key);
        if (opened == null) {
            return Mono.just(State.CLOSED);
        }
        if (now() - opened >= cooldownSecs) {
            return Mono.just(State.HALF_OPEN);
        }
        return Mono.just(State.OPEN);
    }

    @Override
    public Mono<Long> recordFailure(String key, long failTtlSecs) {
        return Mono.fromSupplier(() -> failures.compute(key, (k, v) -> (v == null ? 1 : v + 1)));
    }

    @Override
    public Mono<Void> recordSuccess(String key) {
        return Mono.fromRunnable(() -> {
            failures.remove(key);
            openedAt.remove(key);
        });
    }

    @Override
    public Mono<Long> failureCount(String key) {
        Long v = failures.get(key);
        return Mono.just(v == null ? 0L : v);
    }

    @Override
    public Mono<Boolean> tryAcquireProbeLock(String key, long lockTtlSecs) {
        return Mono.fromSupplier(() -> {
            Long expiry = probeLocks.get(key);
            long now = now();
            if (expiry != null && expiry > now) {
                return false;
            }
            probeLocks.put(key, now + lockTtlSecs);
            return true;
        });
    }

    @Override
    public Mono<Void> trip(String key) {
        return Mono.fromRunnable(() -> openedAt.put(key, now()));
    }
}
