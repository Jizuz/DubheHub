package com.dubhehub.agentgateway.authz;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * ConfigStore 内存实现（本地开发/测试）：
 * 语义对齐 etcd txn（version 比对防旧覆新）与 watch（推送即通知）。
 * 生产部署时以 etcd 实现替换（@Primary 覆盖此 Bean）。
 */
@Component
public class InMemoryConfigStore implements ConfigStore {

    private static final Logger log =
            LoggerFactory.getLogger(InMemoryConfigStore.class);

    private final Map<String, ConfigEnvelope> store = new ConcurrentHashMap<>();
    private final Map<String, List<Consumer<ConfigEnvelope>>> watchers =
            new ConcurrentHashMap<>();

    @Override
    public boolean putIfNewer(String key, String payload, long version) {
        boolean[] accepted = {false};
        store.compute(key, (k, current) -> {
            if (current == null || version > current.version()) {
                accepted[0] = true;
                return new ConfigEnvelope(version, payload);
            }
            return current;
        });
        if (accepted[0]) {
            notifyWatchers(key, store.get(key));
        }
        return accepted[0];
    }

    @Override
    public Optional<ConfigEnvelope> get(String key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public void watch(String key, Consumer<ConfigEnvelope> listener) {
        watchers.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>())
                .add(listener);
    }

    private void notifyWatchers(String key, ConfigEnvelope envelope) {
        List<Consumer<ConfigEnvelope>> listeners = watchers.get(key);
        if (listeners != null) {
            for (Consumer<ConfigEnvelope> listener : listeners) {
                try {
                    listener.accept(envelope);
                } catch (RuntimeException ex) {
                    // 单个订阅者异常不得阻断推送链路，但必须留痕
                    log.warn("config watch listener failed: key={}", key, ex);
                }
            }
        }
    }
}

