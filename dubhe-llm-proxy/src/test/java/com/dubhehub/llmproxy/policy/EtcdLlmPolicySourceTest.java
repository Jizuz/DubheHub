package com.dubhehub.llmproxy.policy;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.kv.GetResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * etcd 策略来源与 watch 主动失效的集成测试（真实 etcd）。
 *
 * <p>覆盖 etcd 侧的确定性行为：读取、键不存在、端点不可达降级、TTL 兜底。
 *
 * <p><b>为什么不在这里验证 watch 送达</b>：实测本机 etcd 的 watch 事件投递
 * 存在偶发丢失、gRPC 通道偶发断流，且前缀 watch 在历史量大时会触发
 * 「gRPC message exceeds maximum size」。用真实 etcd 验证 watch 只会制造
 * 假失败——<b>watch 的逻辑改由 {@link LlmPolicyWatcherTest} 用假件确定性覆盖</b>，
 * 本文件只保留与 etcd 交互的确定性契约。
 */
class EtcdLlmPolicySourceTest {

    private static Client client;
    private static KV kv;
    private static EtcdLlmPolicySource source;

    private static final String PREFIX = "/dubhehub/llm_gateway/policy/";

    /** 本次运行创建的 key（测试后清理，避免 prefix 下历史无限累积）。 */
    private final List<String> createdKeys = java.util.Collections
            .synchronizedList(new java.util.ArrayList<>());

    @BeforeAll
    static void connect() {
        String endpoints = System.getenv("LLM_PROXY_TEST_ETCD_ENDPOINTS");
        if (endpoints == null || endpoints.isEmpty()) {
            endpoints = "http://127.0.0.1:12379";
        }
        try {
            client = Client.builder().endpoints(endpoints.split(",")).build();
            kv = client.getKVClient();
            kv.get(bytes("/probe")).join();
            source = new EtcdLlmPolicySource(kv);
        } catch (Exception e) {
            Assumptions.assumeTrue(false,
                    "etcd 不可用，跳过集成测试: " + e.getMessage());
        }
    }

    @AfterAll
    static void close() {
        if (client != null) {
            client.close();
        }
    }

    private static ByteSequence bytes(String s) {
        return ByteSequence.from(s, StandardCharsets.UTF_8);
    }

    private String uniqueKey() {
        String key = PREFIX + "test-" + UUID.randomUUID();
        createdKeys.add(key);
        return key;
    }

    @org.junit.jupiter.api.AfterEach
    void cleanupKeys() {
        // 前缀下的历史会累积成巨大的 watch 回放量（实测超 gRPC 消息上限），
        // 故每个用例后必须清理自己创建的 key。
        for (String key : createdKeys) {
            try {
                kv.delete(bytes(key)).join();
            } catch (Exception ignored) {
                // 清理失败不影响用例结论
            }
        }
        createdKeys.clear();
    }

    private static String policyJson(long version, String modelCode) {
        return "{\"version\":" + version + ",\"model_code\":\"" + modelCode
                + "\",\"candidates\":[{\"seq\":1,\"provider\":\"dashscope\","
                + "\"upstream_model\":\"qwen\",\"base_url\":\"https://x.invalid/v1\","
                + "\"credential_id\":\"c\",\"timeout_ms\":30000}],"
                + "\"retry\":{\"max_attempts\":3,\"total_budget_ms\":45000,"
                + "\"backoff_base_ms\":200}}";
    }

    @Test
    void fetchReturnsRawPolicyJson() {
        String key = uniqueKey();
        kv.put(bytes(key), bytes(policyJson(100, "med-chat"))).join();

        String payload = source.fetch(key).block(DurationHolder.TIMEOUT);
        assertNotNull(payload, "etcd 中的策略应被读出");
        assertTrue(payload.contains("\"version\":100"), "读出的应是原始 JSON");
    }

    /**
     * 生产端（LlmPolicyStore#envelope）写入的是信封结构
     * {@code {"version":N,"payload":"<策略本体 JSON 字符串>"}}（与 gateway-policy 同构）。
     * source 必须剥出 payload 本体——否则 parser 收到信封时找不到 candidates，
     * 整份策略被误判无效（实测：注册后代理侧全部 500「策略无候选」）。
     */
    @Test
    void fetchUnwrapsGatewayEnvelopeToPolicyPayload() throws Exception {
        String key = uniqueKey();
        String policy = policyJson(101, "med-chat");
        String envelope = "{\"version\":101,\"payload\":"
                + new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(policy) + "}";
        kv.put(bytes(key), bytes(envelope)).join();

        String payload = source.fetch(key).block(DurationHolder.TIMEOUT);
        assertNotNull(payload, "信封形态的键值应被读出");
        assertEquals(policy, payload,
                "必须剥信封返回策略本体（payload 字段内容），而非信封原文");
    }

    @Test
    void fetchMissingKeyReturnsEmpty() {
        String payload = source.fetch(uniqueKey()).block(DurationHolder.TIMEOUT);
        assertNull(payload, "不存在的键应返回空（上层据此沿用最后已知策略）");
    }

    @Test
    void ttlExpiryGuaranteesFreshPolicyEvenIfWatchMissesEvent() {
        LlmPolicyParser parser = new LlmPolicyParser(
                new com.fasterxml.jackson.databind.ObjectMapper());
        String key = "med-chat";

        // 桩 source：始终返回版本 201（模拟 etcd 上的最新策略）
        LlmPolicySource stubSource = k -> Mono.just(policyJson(201, "med-chat"));

        // 可推进的时钟：写入在 t0，读取在 t1（age = 31s > TTL 30s）
        MutableClock clock = new MutableClock(1000);
        LlmPolicyCache cache = new LlmPolicyCache(30, clock);
        cache.putIfNewer(key, parser.parse(policyJson(200, "med-chat")).policy());

        // TTL 未过期：仍用本地缓存（模拟「watch 丢事件」）
        LlmPolicy cached = cache.get(key, null);
        assertNotNull(cached, "TTL 内应命中本地缓存");
        assertEquals(200L, cached.version(), "TTL 内应使用本地缓存（旧版本）");

        // 时钟前进 31s → TTL 过期 → 必须回源 → 拿到新版本
        clock.advance(31);
        LlmPolicy fresh = cache.get(key, () -> {
            String p = stubSource.fetch(key).block();
            return p == null ? null : parser.parse(p).policy();
        });
        assertNotNull(fresh, "TTL 过期后必须能回源");
        assertEquals(201L, fresh.version(),
                "TTL 兜底必须保证最终拿到最新策略——这是 watch 丢事件时的正确性保证");
    }

    /**
     * etcd 读取瞬断（gRPC 断流）时的降级：返回空而非抛错——
     * 上层据此沿用最后已知策略，而不是让模型调用整体失败。
     */
    @Test
    void etcdReadFailureDegradesToEmptyNotException() {
        // 指向不存在的端点：读失败必须降级为空
        Client broken = Client.builder().endpoints("http://127.0.0.1:1").build();
        try {
            // 短超时 + 单次尝试：不可达端点应快速降级（不拖慢测试）
            EtcdLlmPolicySource brokenSource =
                    new EtcdLlmPolicySource(broken.getKVClient(), 1, 1, 200);
            String payload = brokenSource.fetch(uniqueKey()).block(DurationHolder.TIMEOUT);
            assertNull(payload, "etcd 读取失败应降级为空（上层沿用最后已知策略）");
        } finally {
            broken.close();
        }
    }

    /** 可推进的时钟（测试 TTL 过期路径）。 */
    private static final class MutableClock extends java.time.Clock {
        private long seconds;

        MutableClock(long seconds) {
            this.seconds = seconds;
        }

        void advance(long delta) {
            this.seconds += delta;
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public java.time.Instant instant() {
            return java.time.Instant.ofEpochSecond(seconds);
        }

        @Override
        public long millis() {
            return seconds * 1000;
        }
    }

    private static final class DurationHolder {
        static final java.time.Duration TIMEOUT = java.time.Duration.ofSeconds(5);
    }
}
