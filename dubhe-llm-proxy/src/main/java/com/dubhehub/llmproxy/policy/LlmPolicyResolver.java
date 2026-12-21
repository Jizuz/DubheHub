package com.dubhehub.llmproxy.policy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.policy.LlmPolicyParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * 策略解析服务：按 model_code 取得策略。
 *
 * <p>取不到策略时返回空 Mono（调用方返回 400/503），<b>不做任何兜底猜测</b>——
 * 没有策略就没有路由、没有限流、没有熔断参数，此时放行等于放弃全部治理。
 */
@Service
public class LlmPolicyResolver {

    private static final Logger log = LoggerFactory.getLogger(LlmPolicyResolver.class);

    private final LlmPolicyCache cache;
    private final LlmPolicyParser parser;
    private final LlmPolicySource source;
    private final String keyPrefix;
    /** watch 状态（可空：内存后端无 watcher）。未就绪时不能信任本地缓存。 */
    private final LlmPolicyWatcher watcher;

    /** 无 watcher 的构造器（测试 / 无 watch 场景）。 */
    public LlmPolicyResolver(LlmPolicyCache cache, LlmPolicyParser parser,
                              LlmPolicySource source, String keyPrefix) {
        this(cache, parser, source, keyPrefix, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LlmPolicyResolver(LlmPolicyCache cache, LlmPolicyParser parser,
                              LlmPolicySource source,
                              @Value("${llm-proxy.policy-key-prefix:/dubhehub/llm_gateway/policy/}")
                              String keyPrefix,
                              ObjectProvider<LlmPolicyWatcher> watcherProvider) {
        this.cache = cache;
        this.parser = parser;
        this.source = source;
        this.keyPrefix = keyPrefix;
        this.watcher = watcherProvider == null ? null : watcherProvider.getIfAvailable();
    }

    /** 取策略（缓存优先，回源兜底）。 */
    public Mono<LlmPolicy> resolve(String modelCode) {
        if (modelCode == null || modelCode.isBlank()) {
            return Mono.empty();
        }
        return Mono.defer(() -> {
            // watch 未就绪 → 本地缓存可能已陈旧（建立前的变更会被漏掉），
            // 此时一律回源，宁多一次 etcd 读，也不给用户陈旧的限流/路由参数。
            boolean watchReady = watcher == null || watcher.isReady();
            LlmPolicy cached = watchReady ? cache.get(policyKey(modelCode), null) : null;
            if (cached != null) {
                return Mono.just(cached);
            }
            return source.fetch(policyKey(modelCode))
                    .flatMap(payload -> {
                        LlmPolicyParser.ParseResult result = parser.parse(payload);
                        if (!result.isValid()) {
                            log.error("llm policy invalid, discarded: modelCode={}, reason={}",
                                    modelCode, result.error());
                            // 无效策略降级为空 Mono（调用方走「未找到策略」的受控
                            // 4xx/5xx 分支）——绝不能向 map 返回 null：Reactor 的
                            // map 禁止 null，会直接抛 NPE 打穿成 500（生产事故回归）。
                            return Mono.<LlmPolicy>empty();
                        }
                        cache.putIfNewer(policyKey(modelCode), result.policy());
                        return Mono.just(result.policy());
                    });
        });
    }

    public String policyKey(String modelCode) {
        return keyPrefix + modelCode;
    }
}
