package com.dubhehub.agentgateway.llm.policy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 内存策略发布（开发/测试；dubhehub.etcd.enabled=false 时生效）。 */
@Component
@ConditionalOnProperty(name = "dubhehub.etcd.enabled",
        havingValue = "false", matchIfMissing = true)
public class InMemoryLlmPolicyPublisher implements LlmPolicyPublisher {

    /** key → (version, payload)。 */
    private final Map<String, long[]> versions = new ConcurrentHashMap<>();
    private final Map<String, String> payloads = new ConcurrentHashMap<>();

    @Override
    public boolean publish(String key, String payload, long version) {
        long[] current = versions.get(key);
        if (current != null && version <= current[0]) {
            return false;
        }
        versions.put(key, new long[]{version});
        payloads.put(key, payload);
        return true;
    }

    /** 测试读取：已发布的 payload。 */
    public String payload(String key) {
        return payloads.get(key);
    }

    /** 测试读取：已发布的版本。 */
    public long version(String key) {
        long[] v = versions.get(key);
        return v == null ? Long.MIN_VALUE : v[0];
    }
}
