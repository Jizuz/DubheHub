package com.dubhehub.llmproxy.proxy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.circuit.CircuitBreaker;
import com.dubhehub.llmproxy.policy.LlmPolicyResolver;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型调用状态查询端点：{@code GET /internal/status}。
 *
 * <p>供运维与业务侧（YiBot 的 {@code /user/llm-status}）查看候选链健康度、
 * 熔断状态与限流配置。**响应不含任何密钥**——只暴露 provider / 模型标识与状态。
 */
@RestController
@RequestMapping("/internal")
public class LlmStatusController {

    private final LlmPolicyResolver policyResolver;
    private final CircuitBreaker circuitBreaker;

    public LlmStatusController(LlmPolicyResolver policyResolver,
                               CircuitBreaker circuitBreaker) {
        this.policyResolver = policyResolver;
        this.circuitBreaker = circuitBreaker;
    }

    /**
     * @param modelCode 模型别名（缺省返回全部已缓存的别名概览）
     */
    @GetMapping("/status")
    public Mono<Map<String, Object>> status(
            @RequestParam(value = "modelCode", required = false) String modelCode) {
        if (modelCode == null || modelCode.isBlank()) {
            return Mono.just(Map.of(
                    "available", true,
                    "message", "需指定 modelCode 参数"));
        }
        return policyResolver.resolve(modelCode).map(policy -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            out.put("model_code", policy.modelCode());
            out.put("policy_version", policy.version());
            out.put("candidates", candidates(policy));
            out.put("ratelimit", ratelimit(policy));
            out.put("circuit_breaker", breaker(policy));
            return out;
        }).defaultIfEmpty(Map.of(
                "available", false,
                "error", "未找到该模型的策略: " + modelCode));
    }

    /** 候选链与各自的熔断状态。 */
    private List<Map<String, Object>> candidates(LlmPolicy policy) {
        List<Map<String, Object>> list = new ArrayList<>();
        int threshold = policy.circuitBreaker().failThreshold();
        long cooldown = policy.circuitBreaker().cooldownSeconds();
        for (LlmPolicy.Candidate c : policy.candidates()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", c.seq());
            m.put("provider", c.provider());
            m.put("upstream_model", c.upstreamModel());
            m.put("timeout_ms", c.timeoutMs());
            m.put("capabilities", c.capabilities());
            m.put("fallback_allowed", c.isFallbackAllowed());
            // 熔断状态（键维度与运行时一致：model_code:provider）
            String key = policy.modelCode() + ":" + c.provider();
            m.put("circuit_state",
                    circuitBreaker.state(key, cooldown).block().name().toLowerCase());
            m.put("callable",
                    circuitBreaker.allowCall(key, threshold, cooldown).block());
            list.add(m);
        }
        return list;
    }

    /** 限流配置（不含密钥）。 */
    private Map<String, Object> ratelimit(LlmPolicy policy) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (policy.rateLimit() == null) {
            return m;
        }
        if (policy.rateLimit().rpm() != null) {
            m.put("rpm", Map.of(
                    "rate", policy.rateLimit().rpm().rate(),
                    "burst", policy.rateLimit().rpm().burst(),
                    "key_prefix", policy.rateLimit().rpm().keyPrefix()));
        }
        if (policy.rateLimit().tpm() != null) {
            m.put("tpm", Map.of(
                    "rate", policy.rateLimit().tpm().rate(),
                    "burst", policy.rateLimit().tpm().burst(),
                    "key_prefix", policy.rateLimit().tpm().keyPrefix()));
        }
        return m;
    }

    /** 熔断参数。 */
    private Map<String, Object> breaker(LlmPolicy policy) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fail_threshold", policy.circuitBreaker().failThreshold());
        m.put("cooldown_seconds", policy.circuitBreaker().cooldownSeconds());
        m.put("probe_interval_seconds",
                policy.circuitBreaker().probeIntervalSeconds());
        return m;
    }
}
