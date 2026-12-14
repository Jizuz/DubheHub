package com.dubhehub.llmproxy.redis;

import com.dubhehub.llmproxy.circuit.CircuitBreaker;
import com.dubhehub.llmproxy.circuit.CircuitStateStore;
import com.dubhehub.llmproxy.circuit.InMemoryCircuitStateStore;
import com.dubhehub.llmproxy.circuit.RedisCircuitStateStore;
import com.dubhehub.llmproxy.failover.FailureKind;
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
 * Redis 熔断共享态与内存实现的<b>等价性校验</b>（真实 Redis）。
 *
 * <p>重点验证「多副本一致视图」这一生产前提：两个独立的 Redis 共享态实例
 * （模拟两个 proxy 副本）必须看到同一熔断状态——这正是进程内实现做不到的，
 * 也是 §12/§14 坚持用 Redis 共享态的原因。
 */
class RedisCircuitStateStoreEquivalenceTest {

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
        return "test:" + UUID.randomUUID();
    }

    @Test
    void startsClosed() {
        CircuitStateStore store = new RedisCircuitStateStore(template);
        assertEquals(CircuitStateStore.State.CLOSED,
                store.currentState(uniqueKey(), 300).block());
    }

    @Test
    void opensAfterThresholdAndBlocksCall() {
        String key = uniqueKey();
        CircuitBreaker breaker = new CircuitBreaker(new RedisCircuitStateStore(template));
        for (int i = 0; i < 3; i++) {
            breaker.recordFailure(key, FailureKind.SWITCHABLE, true, 3, 300).block();
        }
        assertFalse(breaker.allowCall(key, 3, 300).block(),
                "达到阈值应打开熔断并快速失败");
    }

    @Test
    void twoInstancesShareSameState() {
        String key = uniqueKey();
        // 两个独立实例 = 模拟两个 proxy 副本
        CircuitStateStore replicaA = new RedisCircuitStateStore(template);
        CircuitStateStore replicaB = new RedisCircuitStateStore(template);

        CircuitBreaker breakerA = new CircuitBreaker(replicaA);
        for (int i = 0; i < 3; i++) {
            breakerA.recordFailure(key, FailureKind.SWITCHABLE, true, 3, 300).block();
        }

        // 副本 B 必须看到副本 A 打开的熔断——进程内实现做不到这一点
        CircuitBreaker breakerB = new CircuitBreaker(replicaB);
        assertFalse(breakerB.allowCall(key, 3, 300).block(),
                "多副本必须共享同一熔断状态（Redis 共享态的核心价值）");
        assertEquals(CircuitStateStore.State.OPEN,
                replicaB.currentState(key, 300).block());
    }

    @Test
    void successResetsFailureCount() {
        String key = uniqueKey();
        CircuitBreaker breaker = new CircuitBreaker(new RedisCircuitStateStore(template));
        breaker.recordFailure(key, FailureKind.SWITCHABLE, true, 3, 300).block();
        breaker.recordFailure(key, FailureKind.SWITCHABLE, true, 3, 300).block();
        breaker.recordSuccess(key).block();
        breaker.recordFailure(key, FailureKind.SWITCHABLE, true, 3, 300).block();
        assertTrue(breaker.allowCall(key, 3, 300).block(), "成功应重置连续失败计数");
    }

    @Test
    void probeLockIsSingleFlightAcrossInstances() {
        String key = uniqueKey();
        CircuitStateStore replicaA = new RedisCircuitStateStore(template);
        CircuitStateStore replicaB = new RedisCircuitStateStore(template);
        assertTrue(replicaA.tryAcquireProbeLock(key, 30).block(), "副本 A 应抢到探测锁");
        assertFalse(replicaB.tryAcquireProbeLock(key, 30).block(),
                "同一时刻只允许一个实例探测（跨副本单飞）");
    }

    @Test
    void halfOpenAfterCooldown() {
        String key = uniqueKey();
        // 可注入时钟的 Redis 实现，便于模拟冷却期满
        long now = System.currentTimeMillis() / 1000;
        RedisCircuitStateStore store = new RedisCircuitStateStore(template, () -> now);
        CircuitBreaker breaker = new CircuitBreaker(store);
        for (int i = 0; i < 3; i++) {
            breaker.recordFailure(key, FailureKind.SWITCHABLE, true, 3, 300).block();
        }
        assertFalse(breaker.allowCall(key, 3, 300).block(), "熔断应打开");

        // 时钟前进到冷却期满之后
        long later = now + 301;
        RedisCircuitStateStore laterStore = new RedisCircuitStateStore(template, () -> later);
        assertEquals(CircuitStateStore.State.HALF_OPEN,
                laterStore.currentState(key, 300).block());
        assertTrue(new CircuitBreaker(laterStore).allowCall(key, 3, 300).block(),
                "冷却期满应转半开并放行探测");
    }

    @Test
    void redisAndMemoryAgreeOnFailureCounting() {
        String redisKey = uniqueKey();
        String memKey = uniqueKey();
        CircuitBreaker redisBreaker =
                new CircuitBreaker(new RedisCircuitStateStore(template));
        CircuitBreaker memBreaker = new CircuitBreaker(new InMemoryCircuitStateStore());

        for (int i = 0; i < 5; i++) {
            redisBreaker.recordFailure(redisKey, FailureKind.SWITCHABLE, true, 3, 300).block();
            memBreaker.recordFailure(memKey, FailureKind.SWITCHABLE, true, 3, 300).block();
            assertEquals(memBreaker.allowCall(memKey, 3, 300).block(),
                    redisBreaker.allowCall(redisKey, 3, 300).block(),
                    "第 " + (i + 1) + " 次失败后判定不一致（Redis vs 内存）");
        }
    }
}
