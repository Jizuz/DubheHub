package com.dubhehub.agentgateway.authz;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EtcdConfigStore 单元测试（G1 生产缺口补齐，spec: gateway-mcp-tools 策略下发链路）：
 * 以桩 EtcdKvClient 验证核心语义——版本防旧覆新、get/watch 委托、
 * etcd 故障时降级为最近已知配置只读（不抛出、不丢缓存）。
 * jetcd 真实 CAS 由 e2e（unify-gateway 任务 20）验证。
 */
class EtcdConfigStoreTest {

    /** 内存桩：模拟 etcd CAS 语义（成功写入后触发 watch 通知） */
    static class FakeKvClient implements EtcdKvClient {
        final java.util.Map<String, ConfigEnvelope> store = new java.util.HashMap<>();
        final java.util.Map<String, Consumer<ConfigEnvelope>> watchers = new java.util.HashMap<>();
        boolean failGet;
        boolean failPut;

        @Override
        public Optional<ConfigEnvelope> get(String key) {
            if (failGet) {
                throw new RuntimeException("etcd unavailable");
            }
            return Optional.ofNullable(store.get(key));
        }

        @Override
        public boolean putIfNewer(String key, ConfigEnvelope envelope) {
            if (failPut) {
                throw new RuntimeException("etcd unavailable");
            }
            ConfigEnvelope current = store.get(key);
            if (current != null && envelope.version() <= current.version()) {
                return false;
            }
            store.put(key, envelope);
            Consumer<ConfigEnvelope> watcher = watchers.get(key);
            if (watcher != null) {
                watcher.accept(envelope);
            }
            return true;
        }

        @Override
        public void watch(String key, Consumer<ConfigEnvelope> listener) {
            watchers.put(key, listener);
        }
    }

    private static final String KEY = "/agent_gateway/policy/mcp-yibot-tools";

    private FakeKvClient kv;
    private EtcdConfigStore store;

    @BeforeEach
    void setUp() {
        kv = new FakeKvClient();
        store = new EtcdConfigStore(kv);
    }

    @Test
    void putIfNewer_newKey_accepted() {
        assertTrue(store.putIfNewer(KEY, "{\"v\":1}", 1L));
        assertTrue(store.get(KEY).isPresent());
        assertEquals(1L, store.get(KEY).get().version());
    }

    @Test
    void putIfNewer_newerVersion_overwrites() {
        assertTrue(store.putIfNewer(KEY, "v1", 1L));
        assertTrue(store.putIfNewer(KEY, "v2", 2L));
        assertEquals("v2", store.get(KEY).get().payload());
    }

    @Test
    void putIfNewer_olderVersion_rejected_noOverwrite() {
        assertTrue(store.putIfNewer(KEY, "v2", 2L));
        assertFalse(store.putIfNewer(KEY, "v1-stale", 1L), "旧版本不得覆盖新配置");
        assertFalse(store.putIfNewer(KEY, "v2-same", 2L), "相同版本不得覆盖");
        assertEquals("v2", store.get(KEY).get().payload());
    }

    @Test
    void watch_changeForwarded() {
        AtomicReference<ConfigEnvelope> received = new AtomicReference<>();
        store.watch(KEY, received::set);
        store.putIfNewer(KEY, "payload-v3", 3L);
        assertEquals(3L, received.get().version());
        assertEquals("payload-v3", received.get().payload());
    }

    @Test
    void get_etcdFailure_degradesToLastKnownValue() {
        store.putIfNewer(KEY, "last-known", 5L);
        kv.failGet = true;
        Optional<ConfigEnvelope> degraded = store.get(KEY);
        assertTrue(degraded.isPresent(), "etcd 故障时应返回最近已知配置（只读降级）");
        assertEquals("last-known", degraded.get().payload());
    }

    @Test
    void get_etcdFailureWithoutHistory_returnsEmptyNotThrow() {
        kv.failGet = true;
        assertTrue(store.get(KEY).isEmpty(), "从未成功读取时应返回 empty 而非抛出");
    }

    @Test
    void putIfNewer_etcdFailure_returnsFalseNotThrow() {
        store.putIfNewer(KEY, "v1", 1L);
        kv.failPut = true;
        assertFalse(store.putIfNewer(KEY, "v2", 2L), "etcd 故障写入失败返回 false");
        kv.failPut = false;
        assertTrue(store.putIfNewer(KEY, "v2-retry", 2L), "恢复后可继续写入");
    }

    @Test
    void degradedGet_recoversAfterEtcdRestored() {
        store.putIfNewer(KEY, "v1", 1L);
        kv.failGet = true;
        store.get(KEY);
        kv.failGet = false;
        store.putIfNewer(KEY, "v2", 2L);
        assertEquals("v2", store.get(KEY).get().payload(), "etcd 恢复后读到最新值");
    }

    @Test
    void watch_registrationDelegatedBeforeAnyWrite() {
        AtomicReference<ConfigEnvelope> received = new AtomicReference<>();
        store.watch(KEY, received::set);
        assertNull(received.get(), "注册时不应立即触发");
        store.putIfNewer(KEY, "p", 1L);
        assertEquals("p", received.get().payload());
    }
}
