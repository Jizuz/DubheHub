package com.dubhehub.llmproxy.redis;

import com.dubhehub.llmproxy.ratelimit.InMemoryRateLimiter;
import com.dubhehub.llmproxy.ratelimit.RateLimiter;
import com.dubhehub.llmproxy.ratelimit.RedisRateLimiter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redis 限流器与内存限流器的<b>等价性校验</b>（真实 Redis）。
 *
 * <p>沿用本仓库既有的「双后端互校」做法（见 {@code gateway-plugins/tests/
 * gov_ratelimit_redis_test.lua}）：两份独立实现（Redis 服务端脚本 / 内存算法）
 * 对同一输入序列必须给出相同判定——否则「生产用 Redis、测试用内存」会掩盖
 * 真实行为差异。
 *
 * <p><b>Redis 不可用时跳过</b>（assumeTrue），不静默通过。
 * 凭据经环境变量 {@code LLM_PROXY_TEST_REDIS_PASSWORD} 注入，不写入仓库。
 */
class RedisRateLimiterEquivalenceTest {

    private static LettuceConnectionFactory factory;
    private static ReactiveStringRedisTemplate template;

    @BeforeAll
    static void connect() {
        String host = env("LLM_PROXY_TEST_REDIS_HOST", "127.0.0.1");
        String port = env("LLM_PROXY_TEST_REDIS_PORT", "6379");
        String password = env("LLM_PROXY_TEST_REDIS_PASSWORD", "");
        try {
            RedisStandaloneConfiguration standalone =
                    new RedisStandaloneConfiguration(host, Integer.parseInt(port));
            if (!password.isEmpty()) {
                standalone.setPassword(password);
            }
            factory = new LettuceConnectionFactory(standalone);
            factory.afterPropertiesSet();
            template = new ReactiveStringRedisTemplate(factory);
            // 连通性探测（失败则跳过整个测试类）
            String pong = template.getConnectionFactory().getReactiveConnection()
                    .ping().block(Duration.ofSeconds(2));
            if (!"PONG".equalsIgnoreCase(pong)) {
                Assumptions.assumeTrue(false, "Redis ping 异常: " + pong);
            }
        } catch (Exception e) {
            Assumptions.assumeTrue(false,
                    "Redis 不可用，跳过等价性测试: " + e.getMessage());
        }
    }

    @AfterAll
    static void close() {
        if (factory != null) {
            factory.destroy();
        }
    }

    private static String env(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isEmpty()) ? def : v;
    }

    private String uniqueKey() {
        return "rl:test:" + UUID.randomUUID();
    }

    @Test
    void redisAndMemoryAgreeOnBurstThenDeny() {
        String key = uniqueKey();
        RateLimiter redisLimiter = new RedisRateLimiter(template);
        RateLimiter memoryLimiter = new InMemoryRateLimiter();

        for (int i = 0; i < 10; i++) {
            boolean r = redisLimiter.tryAcquire(key, 10, 5, 1, 100).block().allowed();
            boolean m = memoryLimiter.tryAcquire(key, 10, 5, 1, 100).block().allowed();
            assertEquals(m, r, "第 " + (i + 1) + " 次判定不一致（Redis vs 内存）");
        }
        // 突发容量 5 → 前 5 次放行，其后拒绝
        assertFalse(redisLimiter.tryAcquire(key, 10, 5, 1, 100).block().allowed(),
                "超出突发容量应拒绝");
    }

    @Test
    void redisAndMemoryAgreeOnRefillOverTime() {
        String key = uniqueKey();
        RateLimiter redisLimiter = new RedisRateLimiter(template);
        RateLimiter memoryLimiter = new InMemoryRateLimiter();

        // 耗尽桶（burst=2）
        redisLimiter.tryAcquire(key, 1, 2, 1, 100).block();
        redisLimiter.tryAcquire(key, 1, 2, 1, 100).block();
        assertFalse(redisLimiter.tryAcquire(key, 1, 2, 1, 100).block().allowed());

        // 3 秒后（rate=1/秒）应补充：Redis 与内存判定必须一致
        for (int t = 103; t <= 106; t++) {
            boolean r = redisLimiter.tryAcquire(key, 1, 2, 1, t).block().allowed();
            boolean m = memoryLimiter.tryAcquire(key, 1, 2, 1, t).block().allowed();
            assertEquals(m, r, "t=" + t + " 判定不一致（Redis vs 内存）");
        }
    }

    @Test
    void redisAndMemoryAgreeOnTpmMultiTokenTake() {
        String key = uniqueKey();
        RateLimiter redisLimiter = new RedisRateLimiter(template);
        RateLimiter memoryLimiter = new InMemoryRateLimiter();

        for (int i = 0; i < 4; i++) {
            boolean r = redisLimiter.tryAcquire(key, 100, 2000, 1000, 100).block().allowed();
            boolean m = memoryLimiter.tryAcquire(key, 100, 2000, 1000, 100).block().allowed();
            assertEquals(m, r, "TPM 多令牌判定不一致（第 " + (i + 1) + " 次）");
        }
        // burst=2000 → 2 次 1000 令牌后应拒绝
        assertFalse(redisLimiter.tryAcquire(key, 100, 2000, 1000, 100).block().allowed(),
                "TPM 超预算应拒绝");
    }

    @Test
    void retryAfterSecondsAgree() {
        String key = uniqueKey();
        RateLimiter redisLimiter = new RedisRateLimiter(template);
        RateLimiter memoryLimiter = new InMemoryRateLimiter();

        redisLimiter.tryAcquire(key, 1, 1, 1, 100).block();
        memoryLimiter.tryAcquire(key, 1, 1, 1, 100).block();

        int r = redisLimiter.tryAcquire(key, 1, 1, 1, 100).block().retryAfterSeconds();
        int m = memoryLimiter.tryAcquire(key, 1, 1, 1, 100).block().retryAfterSeconds();
        assertEquals(m, r, "retry_after 不一致（Redis vs 内存）");
        assertTrue(r >= 1, "拒绝时须给出重试等待");
    }

    @Test
    void differentKeysAreIndependentInRedis() {
        String keyA = uniqueKey();
        String keyB = uniqueKey();
        RateLimiter redisLimiter = new RedisRateLimiter(template);

        assertTrue(redisLimiter.tryAcquire(keyA, 1, 1, 1, 100).block().allowed());
        assertFalse(redisLimiter.tryAcquire(keyA, 1, 1, 1, 100).block().allowed());
        assertTrue(redisLimiter.tryAcquire(keyB, 1, 1, 1, 100).block().allowed(),
                "不同限流桶互不影响");
    }
}
