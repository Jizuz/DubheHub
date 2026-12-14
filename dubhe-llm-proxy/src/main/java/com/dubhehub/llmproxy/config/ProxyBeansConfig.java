package com.dubhehub.llmproxy.config;

import com.dubhehub.llmproxy.circuit.CircuitStateStore;
import com.dubhehub.llmproxy.circuit.InMemoryCircuitStateStore;
import com.dubhehub.llmproxy.circuit.RedisCircuitStateStore;
import com.dubhehub.llmproxy.policy.EtcdLlmPolicySource;
import com.dubhehub.llmproxy.policy.LlmPolicyCache;
import com.dubhehub.llmproxy.policy.LlmPolicySource;
import com.dubhehub.llmproxy.policy.LlmPolicyWatcher;
import com.dubhehub.llmproxy.ratelimit.InMemoryRateLimiter;
import com.dubhehub.llmproxy.ratelimit.RateLimiter;
import com.dubhehub.llmproxy.ratelimit.RedisRateLimiter;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.Watch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 数据面 Bean 装配。
 *
 * <p><b>两套后端，按配置切换</b>（与既有 Lua 限流器「memory / redis 双后端」同构）：
 * <ul>
 *   <li>{@code llm-proxy.store.backend=redis} —— 生产：Redis 共享态（多副本一致）+
 *       etcd 策略来源；</li>
 *   <li>{@code llm-proxy.store.backend=memory}（默认）—— 开发/测试：内存实现，不依赖
 *       任何外部服务。</li>
 * </ul>
 *
 * <p>熔断必须用 Redis 而非进程内状态：llm-proxy 多副本部署，进程内熔断会导致
 * 「部分副本仍打故障模型」，切换时机无法全局对齐（方案 D9）。
 */
@Configuration
public class ProxyBeansConfig {

    private static final Logger log = LoggerFactory.getLogger(ProxyBeansConfig.class);

    /**
     * WebClient：上游转发与控制面调用共用。
     * 不设全局超时——超时由每个候选的 timeout_ms 单独控制（方案 D10）。
     */
    @Bean
    public WebClient.Builder webClientBuilder() {
        return WebClient.builder();
    }

    // ---------- Redis 后端（生产） ----------

    @Bean
    @ConditionalOnProperty(name = "llm-proxy.store.backend", havingValue = "redis")
    public CircuitStateStore redisCircuitStateStore(
            ReactiveRedisOperations<String, String> redis) {
        log.info("llm-proxy: using Redis circuit state store (shared, multi-replica)");
        return new RedisCircuitStateStore(redis);
    }

    @Bean
    @ConditionalOnProperty(name = "llm-proxy.store.backend", havingValue = "redis")
    public RateLimiter redisRateLimiter(
            ReactiveRedisOperations<String, String> redis) {
        log.info("llm-proxy: using Redis rate limiter (atomic server-side script)");
        return new RedisRateLimiter(redis);
    }

    @Bean
    @ConditionalOnProperty(name = "llm-proxy.store.backend", havingValue = "redis")
    public LlmPolicySource etcdLlmPolicySource(
            @Value("${dubhehub.etcd.endpoints:http://127.0.0.1:2379}") String endpoints) {
        Client client = Client.builder().endpoints(endpoints.split(",")).build();
        log.info("llm-proxy: using etcd policy source: endpoints={}", endpoints);
        return new EtcdLlmPolicySource(client.getKVClient());
    }

    /**
     * 策略 watch（etcd 变更 → 主动失效本地缓存）。
     *
     * <p>仅在 Redis 后端（即生产形态）注册——内存后端无 etcd，无策略可 watch。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "llm-proxy.store.backend", havingValue = "redis")
    public LlmPolicyWatcher llmPolicyWatcher(
            @Value("${dubhehub.etcd.endpoints:http://127.0.0.1:2379}") String endpoints,
            @Value("${llm-proxy.policy-key-prefix:/dubhehub/llm_gateway/policy/}")
            String keyPrefix,
            LlmPolicyCache cache) {
        Client client = Client.builder().endpoints(endpoints.split(",")).build();
        // 从「当前 revision」开始监听：
        // jetcd 的前缀 watch 若不指定 revision，会从 revision 0 回放该前缀下的
        // 全部历史事件——历史量大时直接超出 gRPC 单消息上限
        // （实测 24MB → RESOURCE_EXHAUSTED: gRPC message exceeds maximum size）。
        // 建立前的变更由 TTL 兜底保证最终一致（watch 只是快速路径）。
        long revision = currentRevision(client, keyPrefix);
        log.info("llm-proxy: policy watch from revision={}", revision);
        return new LlmPolicyWatcher(client.getWatchClient(), keyPrefix, cache, revision);
    }

    /** 取当前 etcd revision（watch 起点；失败时返回 0 = 从头监听）。 */
    private long currentRevision(Client client, String keyPrefix) {
        try {
            return client.getKVClient()
                    .get(io.etcd.jetcd.ByteSequence.from(
                            keyPrefix, java.nio.charset.StandardCharsets.UTF_8))
                    .join()
                    .getHeader()
                    .getRevision();
        } catch (Exception e) {
            log.warn("llm-proxy: etcd revision probe failed, watch from 0: {}",
                    e.getMessage());
            return 0;
        }
    }

    // ---------- 内存后端（开发/测试） ----------

    @Bean
    @ConditionalOnProperty(name = "llm-proxy.store.backend", havingValue = "memory",
            matchIfMissing = true)
    public CircuitStateStore inMemoryCircuitStateStore() {
        return new InMemoryCircuitStateStore();
    }

    @Bean
    @ConditionalOnProperty(name = "llm-proxy.store.backend", havingValue = "memory",
            matchIfMissing = true)
    public RateLimiter inMemoryRateLimiter() {
        return new InMemoryRateLimiter();
    }

    @Bean
    @ConditionalOnProperty(name = "llm-proxy.store.backend", havingValue = "memory",
            matchIfMissing = true)
    public LlmPolicySource inMemoryPolicySource() {
        return key -> reactor.core.publisher.Mono.empty();
    }
}
