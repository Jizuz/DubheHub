package com.dubhehub.llmproxy.circuit;

import com.dubhehub.llmproxy.failover.FailureKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/**
 * 模型级熔断器（三态）。
 *
 * <p>语义与 DubheHub 既有 {@code circuit_breaker.lua} 及 YiBot
 * {@code ProviderRegistry} 对齐：
 * <ul>
 *   <li>closed —— 正常放行；连续<b>可切换</b>故障达阈值 → open；</li>
 *   <li>open —— 快速失败，不再打该候选；</li>
 *   <li>half_open —— 冷却期满后放行少量探测；探测成功 → closed，失败 → 维持 open。</li>
 * </ul>
 *
 * <p><b>只有可切换故障计入</b>：429（厂商限流）与业务错误不计入——
 * 否则一次上游网络抖动就会把健康模型熔断掉。
 */
@Component
public class CircuitBreaker {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreaker.class);

    private final CircuitStateStore store;

    public CircuitBreaker(CircuitStateStore store) {
        this.store = store;
    }

    /**
     * 该候选当前是否允许调用。
     *
     * @param key          熔断键（provider 或 model_code:provider）
     * @param failThreshold 连续失败阈值
     * @param cooldownSecs 冷却秒数
     */
    public Mono<Boolean> allowCall(String key, int failThreshold, long cooldownSecs) {
        return store.currentState(key, cooldownSecs)
                .map(state -> state != CircuitStateStore.State.OPEN)
                .defaultIfEmpty(true);
    }

    /**
     * 记录一次失败。
     *
     * @param countsTowardCircuit 该失败是否应计入熔断（仅 SWITCHABLE 为 true）
     * @return 熔断是否由此打开
     */
    public Mono<Boolean> recordFailure(String key, FailureKind kind,
                                      boolean countsTowardCircuit,
                                      int failThreshold, long cooldownSecs) {
        if (!countsTowardCircuit) {
            log.debug("circuit failure not counted: key={}, kind={}", key, kind);
            return Mono.just(false);
        }
        return store.recordFailure(key, failTtlSeconds(cooldownSecs))
                .flatMap(failures -> {
                    if (failures >= failThreshold) {
                        // 状态迁移：真正打开熔断（否则状态永远停留在 closed，形同虚设）
                        return store.trip(key)
                                .then(Mono.just(true))
                                .doOnSuccess(opened -> log.warn(
                                        "llm circuit open: key={}, failures={}, threshold={}",
                                        key, failures, failThreshold));
                    }
                    return Mono.just(false);
                })
                .defaultIfEmpty(false);
    }

    /** 记录一次成功（重置连续失败计数）。 */
    public Mono<Void> recordSuccess(String key) {
        return store.recordSuccess(key);
    }

    /**
     * 尝试获取半开探测资格（跨实例单飞）。
     *
     * @return true = 本实例负责探测
     */
    public Mono<Boolean> tryAcquireProbe(String key, long probeIntervalSecs) {
        return store.tryAcquireProbeLock(key, probeIntervalSecs);
    }

    /** 熔断状态（观测端点用）。 */
    public Mono<CircuitStateStore.State> state(String key, long cooldownSecs) {
        return store.currentState(key, cooldownSecs);
    }

    /** 失败计数键 TTL = 冷却 ×2（与 DubheHub 既有实现一致，防孤儿计数）。 */
    private long failTtlSeconds(long cooldownSecs) {
        return Math.max(cooldownSecs * 2, 1);
    }
}
