package com.dubhehub.llmproxy.policy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * llm 策略本地缓存（版本防旧覆新 + TTL + 故障只读降级）。
 *
 * <p>与既有 Lua {@code policy_cache} 语义对齐：
 * <ul>
 *   <li>仅当新 version <b>严格大于</b>本地版本才覆盖（防旧覆新）；</li>
 *   <li>TTL 内直接返回；过期回源，回源失败时沿用最后已知策略
 *       （可用性优先——控制面/etcd 抖动不应让模型调用全挂）；</li>
 *   <li>回源成功但版本不新，视为有效并刷新时间窗。</li>
 * </ul>
 *
 * <p><b>失效优先于降级</b>：与 authz 的 fail-safe 判权不同，这里是性能/可用性
 * 路径——用旧一份完整的路由策略继续服务，远好过没有策略可用。
 *
 * <p><b>为什么 TTL 不能太长</b>：etcd watch 的事件投递存在<b>偶发丢失</b>
 * （实测：watch 已收到 create 通知，但随后的变更事件有时送不到）。
 * 因此策略新鲜度由 <b>TTL 兜底</b>保证，watch 只负责「快速生效」：
 * <ul>
 *   <li>正常：watch 送达 → 毫秒级生效；</li>
 *   <li>watch 丢事件：最坏一个 TTL 后回源 → 最终一致。</li>
 * </ul>
 * TTL 过长（如 5 分钟）会把「watch 偶发丢失」放大成「策略长时间陈旧」，
 * 故默认取 30s——非线上量级下多这点 etcd 读完全可接受。
 */
@Component
public class LlmPolicyCache {

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Duration ttl;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public LlmPolicyCache(
            @Value("${llm-proxy.policy-ttl-seconds:30}") int ttlSeconds) {
        this(ttlSeconds, Clock.systemUTC());
    }

    /** 可注入时钟（测试 TTL 过期路径）。 */
    public LlmPolicyCache(int ttlSeconds, Clock clock) {
        this.ttl = Duration.ofSeconds(ttlSeconds);
        this.clock = clock;
    }

    /** 仅当新版本严格更大才写入；返回是否接受。 */
    public boolean putIfNewer(String key, LlmPolicy policy) {
        if (policy == null) {
            return false;
        }
        Entry current = entries.get(key);
        if (current != null && current.policy.version() >= policy.version()) {
            return false;
        }
        entries.put(key, new Entry(policy, Instant.now(clock)));
        return true;
    }

    /**
     * 取策略：TTL 内直接返回；过期回源（loader 可空）。
     *
     * @return 策略；无可用策略时返回 null
     */
    public LlmPolicy get(String key, java.util.function.Supplier<LlmPolicy> loader) {
        Entry current = entries.get(key);
        if (current != null && age(current).compareTo(ttl) < 0) {
            return current.policy;
        }
        if (loader != null) {
            LlmPolicy fresh = loader.get();
            if (fresh != null) {
                if (!putIfNewer(key, fresh)) {
                    // 版本不新：现值有效，仅刷新时间窗
                    Entry existing = entries.get(key);
                    if (existing != null) {
                        entries.put(key, new Entry(existing.policy, Instant.now(clock)));
                    }
                }
                Entry now = entries.get(key);
                return now == null ? fresh : now.policy;
            }
        }
        // 回源失败：沿用最后已知策略（只读降级）
        return current == null ? null : current.policy;
    }

    /** 主动失效（etcd watch 收到变更时调用）。 */
    public void invalidate(String key) {
        if (key == null) {
            entries.clear();
        } else {
            entries.remove(key);
        }
    }

    public int size() {
        return entries.size();
    }

    private Duration age(Entry entry) {
        return Duration.between(entry.loadedAt, Instant.now(clock));
    }

    private record Entry(LlmPolicy policy, Instant loadedAt) {}
}
