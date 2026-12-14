package com.dubhehub.llmproxy.circuit;

import com.dubhehub.llmproxy.failover.FailureKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 熔断器测试（三态迁移 + 计数口径）。
 */
class CircuitBreakerTest {

    private static final String KEY = "med-compose:dashscope";
    private static final int THRESHOLD = 3;
    private static final long COOLDOWN = 300;

    private InMemoryCircuitStateStore store;
    private CircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        store = new InMemoryCircuitStateStore();
        breaker = new CircuitBreaker(store);
    }

    @Test
    void startsClosed() {
        assertEquals(CircuitStateStore.State.CLOSED, breaker.state(KEY, COOLDOWN).block());
        assertTrue(breaker.allowCall(KEY, THRESHOLD, COOLDOWN).block());
    }

    @Test
    void opensAfterThresholdSwitchableFailures() {
        // 前 THRESHOLD-1 次不打开
        for (int i = 0; i < THRESHOLD - 1; i++) {
            boolean opened = breaker.recordFailure(KEY, FailureKind.SWITCHABLE, true,
                    THRESHOLD, COOLDOWN).block();
            assertFalse(opened, "未达阈值不应打开（第 " + (i + 1) + " 次）");
        }
        // 第 THRESHOLD 次达到阈值 → 打开
        boolean opened = breaker.recordFailure(KEY, FailureKind.SWITCHABLE, true,
                THRESHOLD, COOLDOWN).block();
        assertTrue(opened, "达到阈值应打开熔断");
        assertFalse(breaker.allowCall(KEY, THRESHOLD, COOLDOWN).block(),
                "熔断打开后应快速失败，不再打该候选");
    }

    @Test
    void retryableFailureDoesNotOpenCircuit() {
        for (int i = 0; i < THRESHOLD * 3; i++) {
            breaker.recordFailure(KEY, FailureKind.RETRYABLE, false, THRESHOLD, COOLDOWN).block();
        }
        assertTrue(breaker.allowCall(KEY, THRESHOLD, COOLDOWN).block(),
                "可重试故障不计入熔断——瞬时抖动不该熔断健康模型");
    }

    @Test
    void fatalBizDoesNotOpenCircuit() {
        for (int i = 0; i < THRESHOLD * 3; i++) {
            breaker.recordFailure(KEY, FailureKind.FATAL_BIZ, false, THRESHOLD, COOLDOWN).block();
        }
        assertTrue(breaker.allowCall(KEY, THRESHOLD, COOLDOWN).block(),
                "业务错误不计入熔断");
    }

    @Test
    void successResetsFailureCount() {
        breaker.recordFailure(KEY, FailureKind.SWITCHABLE, true, THRESHOLD, COOLDOWN).block();
        breaker.recordFailure(KEY, FailureKind.SWITCHABLE, true, THRESHOLD, COOLDOWN).block();
        breaker.recordSuccess(KEY).block();
        breaker.recordFailure(KEY, FailureKind.SWITCHABLE, true, THRESHOLD, COOLDOWN).block();
        assertTrue(breaker.allowCall(KEY, THRESHOLD, COOLDOWN).block(),
                "成功应重置连续失败计数");
    }

    @Test
    void halfOpenAfterCooldown() {
        for (int i = 0; i < THRESHOLD; i++) {
            breaker.recordFailure(KEY, FailureKind.SWITCHABLE, true, THRESHOLD, COOLDOWN).block();
        }
        assertFalse(breaker.allowCall(KEY, THRESHOLD, COOLDOWN).block());

        store.setNow(System.currentTimeMillis() / 1000 + COOLDOWN + 1);
        assertEquals(CircuitStateStore.State.HALF_OPEN, breaker.state(KEY, COOLDOWN).block());
        assertTrue(breaker.allowCall(KEY, THRESHOLD, COOLDOWN).block(),
                "冷却期满应转半开并放行探测");
    }

    @Test
    void probeLockIsSingleFlight() {
        assertTrue(breaker.tryAcquireProbe(KEY, 30).block(), "首次应抢到探测锁");
        assertFalse(breaker.tryAcquireProbe(KEY, 30).block(), "同一时刻只允许一个实例探测");
    }
}
