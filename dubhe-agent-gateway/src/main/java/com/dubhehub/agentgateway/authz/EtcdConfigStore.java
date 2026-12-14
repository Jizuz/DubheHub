package com.dubhehub.agentgateway.authz;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * etcd 配置下发存储（unify-gateway G1，生产实现）：
 * 委托 {@link EtcdKvClient}（jetcd 生产 / 内存桩测试）承载 CAS 与 watch，
 * 本层补齐「etcd 故障降级」语义：
 * - get 异常 → 返回最近已知配置（只读降级，不抛出、不丢缓存）；
 * - put 异常 → 返回 false（写入失败，配置不回退）；
 * - watch 事件 → 更新最近已知缓存并转发本地监听器（按 key 聚合，仅向 kv 注册一次）。
 *
 * 当 dubhehub.etcd.enabled=true 时以 @Primary 覆盖 InMemoryConfigStore（开发/测试默认）。
 */
@Component
@Primary
@ConditionalOnProperty(name = "dubhehub.etcd.enabled", havingValue = "true")
public class EtcdConfigStore implements ConfigStore {

    private static final Logger log = LoggerFactory.getLogger(EtcdConfigStore.class);

    private final EtcdKvClient kvClient;
    /** 最近已知配置（降级数据源 + watch 缓存） */
    private final Map<String, ConfigEnvelope> lastKnown = new ConcurrentHashMap<>();
    /** 本地监听器聚合（多订阅者按 key 共享一个 kv watch 注册） */
    private final Map<String, List<Consumer<ConfigEnvelope>>> listeners = new ConcurrentHashMap<>();
    private final Set<String> registeredWatches = ConcurrentHashMap.newKeySet();

    public EtcdConfigStore(EtcdKvClient kvClient) {
        this.kvClient = kvClient;
    }

    @Override
    public boolean putIfNewer(String key, String payload, long version) {
        try {
            boolean accepted = kvClient.putIfNewer(key, new ConfigEnvelope(version, payload));
            if (accepted) {
                lastKnown.put(key, new ConfigEnvelope(version, payload));
            }
            return accepted;
        } catch (RuntimeException e) {
            log.warn("etcd put degraded (key={}, version={}): {}", key, version, e.getMessage());
            return false;
        }
    }

    @Override
    public Optional<ConfigEnvelope> get(String key) {
        try {
            Optional<ConfigEnvelope> current = kvClient.get(key);
            current.ifPresent(envelope -> lastKnown.put(key, envelope));
            return current;
        } catch (RuntimeException e) {
            log.warn("etcd get degraded to last-known (key={}): {}", key, e.getMessage());
            return Optional.ofNullable(lastKnown.get(key));
        }
    }

    @Override
    public void watch(String key, Consumer<ConfigEnvelope> listener) {
        listeners.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(listener);
        // 同一 key 仅向 kv 注册一次，事件统一走本地聚合分发
        if (registeredWatches.add(key)) {
            kvClient.watch(key, envelope -> {
                lastKnown.put(key, envelope);
                List<Consumer<ConfigEnvelope>> keyListeners = listeners.get(key);
                if (keyListeners != null) {
                    for (Consumer<ConfigEnvelope> l : keyListeners) {
                        try {
                            l.accept(envelope);
                        } catch (RuntimeException ex) {
                            log.warn("config watch listener failed: key={}", key, ex);
                        }
                    }
                }
            });
        }
    }
}
