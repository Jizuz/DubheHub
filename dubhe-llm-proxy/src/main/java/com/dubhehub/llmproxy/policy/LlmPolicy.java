package com.dubhehub.llmproxy.policy;

import java.util.List;
import java.util.Map;

/**
 * llm 策略模型（契约<b>消费方</b>）。
 *
 * <p>结构严格对应 {@code contracts/llm-policy.json} 的 root.fields——
 * 契约事实源是该文件，<b>本类不得自行增删字段名</b>；契约消费侧断言见
 * {@code LlmPolicyContractTest}（加载同一份契约文件校验）。
 *
 * <p>用 Map 承载可选段（pricing / cache），以便「契约新增字段」时
 * 消费方容忍未知字段而不报错（契约 consumer_rules 明确要求向前兼容）。
 */
public record LlmPolicy(
        long version,
        String modelCode,
        List<Candidate> candidates,
        Retry retry,
        RateLimit rateLimit,
        CircuitBreaker circuitBreaker,
        Map<String, Object> pricing,
        Map<String, Object> cache) {

    /**
     * 候选（契约 root.fields.candidates.items）：
     * 必需 provider / upstream_model / base_url / credential_id / timeout_ms；
     * 可选 capabilities / fallback_allowed。
     */
    public record Candidate(
            int seq,
            String provider,
            String upstreamModel,
            String baseUrl,
            String credentialId,
            long timeoutMs,
            int weight,
            List<String> capabilities,
            Boolean fallbackAllowed) {

        /** 是否具备指定能力位（能力位缺失时视为不具备——宁可拒绝切换）。 */
        public boolean supports(String capability) {
            return capabilities != null && capabilities.contains(capability);
        }

        /** 是否允许被切换到（缺省允许，与注册表 fallback_allowed 缺省 1 一致）。 */
        public boolean isFallbackAllowed() {
            return fallbackAllowed == null || fallbackAllowed;
        }
    }

    /** 重试与超时预算（契约 root.fields.retry）。 */
    public record Retry(long maxAttempts, long totalBudgetMs, long backoffBaseMs) {}

    /** 模型维度限流（契约 root.fields.ratelimit）。 */
    public record RateLimit(Limit rpm, Limit tpm) {

        /**
         * 限流档（契约 root.fields.ratelimit.rpm / tpm）：
         * rate / burst / key_prefix。
         */
        public record Limit(double rate, int burst, String keyPrefix) {}
    }

    /** 熔断三态参数（契约 root.fields.circuit_breaker）。 */
    public record CircuitBreaker(
            int failThreshold,
            long cooldownSeconds,
            int stateTtlMultiplier,
            long probeIntervalSeconds) {}
}
