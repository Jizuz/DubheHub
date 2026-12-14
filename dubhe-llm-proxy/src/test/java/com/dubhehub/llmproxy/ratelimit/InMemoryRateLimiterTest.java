package com.dubhehub.llmproxy.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 令牌桶限流测试（语义与 Redis 服务端脚本一致）。
 */
class InMemoryRateLimiterTest {

    private InMemoryRateLimiter limiter;

    @BeforeEach
    void setUp() {
        limiter = new InMemoryRateLimiter();
    }

    @Test
    void allowsUpToBurst() {
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("k", 1, 5, 1, 100).block().allowed(),
                    "突发容量内应放行（第 " + (i + 1) + " 次）");
        }
        RateLimiter.Decision decision = limiter.tryAcquire("k", 1, 5, 1, 100).block();
        assertFalse(decision.allowed(), "超出突发容量应拒绝");
        assertTrue(decision.retryAfterSeconds() >= 1, "拒绝时须给出重试等待");
    }

    @Test
    void refillsOverTime() {
        limiter.tryAcquire("k", 1, 2, 1, 100).block();
        limiter.tryAcquire("k", 1, 2, 1, 100).block();
        assertFalse(limiter.tryAcquire("k", 1, 2, 1, 100).block().allowed());

        // rate=1/秒 → 3 秒后应补充 3 个令牌（上限 burst=2）
        assertTrue(limiter.tryAcquire("k", 1, 2, 1, 103).block().allowed(),
                "时间流逝应补充令牌");
        assertTrue(limiter.tryAcquire("k", 1, 2, 1, 103).block().allowed());
        assertFalse(limiter.tryAcquire("k", 1, 2, 1, 103).block().allowed(),
                "补充后仍受 burst 上限约束");
    }

    @Test
    void tpmConsumesMultipleTokens() {
        // TPM 场景：一次请求估算 1000 token
        assertTrue(limiter.tryAcquire("tpm", 100, 2000, 1000, 100).block().allowed());
        assertTrue(limiter.tryAcquire("tpm", 100, 2000, 1000, 100).block().allowed());
        assertFalse(limiter.tryAcquire("tpm", 100, 2000, 1000, 100).block().allowed(),
                "TPM 按估算 token 扣减，不是按请求数");
    }

    @Test
    void differentKeysAreIndependent() {
        assertTrue(limiter.tryAcquire("a", 1, 1, 1, 100).block().allowed());
        assertFalse(limiter.tryAcquire("a", 1, 1, 1, 100).block().allowed());
        assertTrue(limiter.tryAcquire("b", 1, 1, 1, 100).block().allowed(),
                "不同模型/主体的限流桶互不影响");
    }

    @Test
    void zeroRateMeansNoLimit() {
        assertTrue(limiter.tryAcquire("k", 0, 0, 1, 100).block().allowed());
    }
}
