package com.dubhehub.llmproxy.policy;

import com.dubhehub.llmproxy.fake.FakeWatch;
import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LlmPolicyWatcher 单元测试（确定性；用 {@link FakeWatch} 驱动事件）。
 *
 * <p><b>为什么不用真实 etcd</b>：实测真实 etcd 的 watch 事件投递存在偶发丢失、
 * gRPC 通道偶发断流——用真实 etcd 验证 watcher 逻辑，会把环境抖动误判为代码缺陷。
 * 这里用假件精确控制事件时机，逻辑验证是确定性的；真实 etcd 的连通性与降级
 * 由 {@link EtcdLlmPolicySourceTest} 覆盖。
 */
class LlmPolicyWatcherTest {

    private static final String PREFIX = "/dubhehub/llm_gateway/policy/";
    private static final String KEY = PREFIX + "med-compose";

    private FakeWatch fakeWatch;
    private LlmPolicyCache cache;

    @BeforeEach
    void setUp() {
        fakeWatch = new FakeWatch();
        cache = new LlmPolicyCache(30);
    }

    private LlmPolicy policy(long version) {
        return new LlmPolicy(version, "med-compose",
                List.of(new LlmPolicy.Candidate(1, "p", "m", "https://x.invalid/v1",
                        "c", 1000, 100, List.of("function_calling"), true)),
                new LlmPolicy.Retry(3, 45000, 200),
                new LlmPolicy.RateLimit(null, null),
                new LlmPolicy.CircuitBreaker(3, 300, 2, 30), null, null);
    }

    @Test
    void notReadyBeforeCreateNotification() {
        try (LlmPolicyWatcher watcher =
                     new LlmPolicyWatcher(fakeWatch, PREFIX, cache)) {
            assertFalse(watcher.isReady(),
                    "未收到 create 通知前不得认为 watch 已生效");
        }
    }

    @Test
    void watchOptionsUsePrefixAndCreateNotify() {
        try (LlmPolicyWatcher watcher =
                     new LlmPolicyWatcher(fakeWatch, PREFIX, cache)) {
            assertTrue(fakeWatch.option().isPrefix(), "必须按前缀监听");
            assertTrue(fakeWatch.option().isCreatedNotify(),
                    "必须请求 create 通知——据此判定 watch 已建立");
            assertEquals(PREFIX, fakeWatch.prefix().toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void putEventInvalidatesCachedPolicy() {
        cache.putIfNewer(KEY, policy(200));
        assertEquals(200L, cache.get(KEY, null).version());

        try (LlmPolicyWatcher watcher =
                     new LlmPolicyWatcher(fakeWatch, PREFIX, cache)) {
            fakeWatch.emit(putResponse(KEY));
            assertNull(cache.get(KEY, null),
                    "PUT 事件必须失效本地缓存（否则改了策略不生效且不报错）");
        }
    }

    @Test
    void deleteEventAlsoInvalidates() {
        cache.putIfNewer(KEY, policy(200));
        try (LlmPolicyWatcher watcher =
                     new LlmPolicyWatcher(fakeWatch, PREFIX, cache)) {
            fakeWatch.emit(deleteResponse(KEY));
            assertNull(cache.get(KEY, null), "DELETE 事件同样应失效缓存");
        }
    }

    @Test
    void eventForOtherKeyDoesNotInvalidate() {
        cache.putIfNewer(KEY, policy(200));
        try (LlmPolicyWatcher watcher =
                     new LlmPolicyWatcher(fakeWatch, PREFIX, cache)) {
            fakeWatch.emit(putResponse(PREFIX + "other-model"));
            assertEquals(200L, cache.get(KEY, null).version(),
                    "其他 model_code 的变更不应失效本条缓存");
        }
    }

    // ---------- WatchResponse 构造 ----------

    private io.etcd.jetcd.watch.WatchResponse putResponse(String key) {
        return response(key, io.etcd.jetcd.api.Event.EventType.PUT);
    }

    private io.etcd.jetcd.watch.WatchResponse deleteResponse(String key) {
        return response(key, io.etcd.jetcd.api.Event.EventType.DELETE);
    }

    private io.etcd.jetcd.watch.WatchResponse response(
            String key, io.etcd.jetcd.api.Event.EventType type) {
        io.etcd.jetcd.api.WatchResponse.Builder builder =
                io.etcd.jetcd.api.WatchResponse.newBuilder()
                        .setCreated(false)
                        .setCanceled(false)
                        .setCompactRevision(0);
        builder.addEvents(io.etcd.jetcd.api.Event.newBuilder()
                .setType(type)
                .setKv(io.etcd.jetcd.api.KeyValue.newBuilder()
                        .setKey(com.google.protobuf.ByteString.copyFrom(
                                key.getBytes(StandardCharsets.UTF_8)))
                        .setValue(com.google.protobuf.ByteString.copyFrom(
                                "v".getBytes(StandardCharsets.UTF_8)))
                        .build())
                .build());
        return new io.etcd.jetcd.watch.WatchResponse(builder.build());
    }
}
