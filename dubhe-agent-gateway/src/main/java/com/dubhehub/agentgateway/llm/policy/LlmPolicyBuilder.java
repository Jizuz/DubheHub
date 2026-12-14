package com.dubhehub.agentgateway.llm.policy;

import com.dubhehub.agentgateway.llm.registry.entity.LlmCandidateEntity;
import com.dubhehub.agentgateway.llm.registry.entity.LlmModelEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * llm 策略构建（契约<b>生产方</b>）：按 {@code contracts/llm-policy.json}
 * 声明的字段结构，构造下发给数据面代理的策略 JSON。
 *
 * <p><b>契约纪律</b>：本类的字段名必须与契约文件逐字一致。
 * 契约事实源是 {@code contracts/llm-policy.json}，两侧测试各自加载该文件断言——
 * 生产方见 {@code LlmPolicyContractTest}，消费方见 llm-proxy 落地时补充的
 * {@code llm_policy_contract_test}。**两侧都不得硬编码字段名**。
 *
 * <p>结构（见契约 root.fields）：
 * <pre>
 * {
 *   "version": 1797...,          // number，消费侧据此防旧覆新
 *   "model_code": "med-compose",
 *   "candidates": [ {provider, upstream_model, base_url, credential_id,
 *                     timeout_ms, capabilities?, fallback_allowed?} ],
 *   "retry": {max_attempts, total_budget_ms, backoff_base_ms},
 *   "ratelimit": {rpm?: {rate, burst, key_prefix}, tpm?: {...}},
 *   "circuit_breaker": {fail_threshold, cooldown_seconds,
 *                       state_ttl_multiplier, probe_interval_seconds},
 *   "pricing"?: {input_price_per_1k, output_price_per_1k, currency},
 *   "cache"?: {enabled, ttl_seconds, scope_by_uid, max_temperature,
 *              require_no_tools}
 * }
 * </pre>
 */
@Component
public class LlmPolicyBuilder {

    /** 契约声明的 etcd 键前缀（与 contracts/llm-policy.json 的 transport.key_prefix 一致）。 */
    public static final String POLICY_KEY_PREFIX = "/dubhehub/llm_gateway/policy/";

    private final ObjectMapper mapper;

    public LlmPolicyBuilder(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public String policyKey(String modelCode) {
        return POLICY_KEY_PREFIX + modelCode;
    }

    /**
     * 构建策略 JSON。
     *
     * @param model       模型注册（主候选，用于取 model_code 与能力）
     * @param candidates  有序候选链（seq 升序）
     * @param version     策略版本（单调递增；消费侧据此防旧覆新）
     */
    public String build(LlmModelEntity model, List<LlmCandidateEntity> candidates,
                        long version) {
        ObjectNode policy = mapper.createObjectNode();
        policy.put("version", version);
        policy.put("model_code", model.getModelCode());

        // candidates：契约声明的必需字段 + 两个可选字段
        ArrayNode candidateArray = policy.putArray("candidates");
        for (LlmCandidateEntity c : candidates) {
            ObjectNode node = candidateArray.addObject();
            node.put("seq", c.getSeq() == null ? 0 : c.getSeq());
            node.put("provider", c.getProvider());
            node.put("upstream_model", c.getUpstreamModel());
            node.put("base_url", c.getBaseUrl());
            node.put("credential_id", c.getCredentialId());
            node.put("timeout_ms", c.getTimeoutMs() == null ? 30000 : c.getTimeoutMs());
            node.put("weight", c.getWeight() == null ? 100 : c.getWeight());
            // 可选：能力位与降级许可（仅主模型携带，来自注册表）
            if (model != null && c.getProvider() != null
                    && c.getProvider().equals(model.getProvider())
                    && c.getUpstreamModel() != null
                    && c.getUpstreamModel().equals(model.getUpstreamModel())) {
                ArrayNode caps = node.putArray("capabilities");
                for (String cap : parseCapabilities(model.getCapabilities())) {
                    caps.add(cap);
                }
                node.put("fallback_allowed",
                        model.getFallbackAllowed() == null || model.getFallbackAllowed() == 1);
            }
        }

        // retry：重试与超时预算（契约 root.fields.retry）
        ObjectNode retry = policy.putObject("retry");
        retry.put("max_attempts", 3);
        retry.put("total_budget_ms", 45000);
        retry.put("backoff_base_ms", 200);

        // ratelimit：模型维度 RPM/TPM（键前缀按 model_code 派生）
        ObjectNode rateLimit = policy.putObject("ratelimit");
        ObjectNode rpm = rateLimit.putObject("rpm");
        rpm.put("rate", 60);
        rpm.put("burst", 100);
        rpm.put("key_prefix", "rl:llm:" + model.getModelCode());
        ObjectNode tpm = rateLimit.putObject("tpm");
        tpm.put("rate", 60000);
        tpm.put("burst", 120000);
        tpm.put("key_prefix", "rl:llm:tpm:" + model.getModelCode());

        // circuit_breaker：三态参数
        ObjectNode breaker = policy.putObject("circuit_breaker");
        breaker.put("fail_threshold", 3);
        breaker.put("cooldown_seconds", 300);
        breaker.put("state_ttl_multiplier", 2);
        breaker.put("probe_interval_seconds", 30);

        try {
            return mapper.writeValueAsString(policy);
        } catch (Exception e) {
            throw new IllegalStateException("llm 策略序列化失败", e);
        }
    }

    /** 解析能力位 JSON 数组字符串；非法格式按「无能力位」处理（不阻断下发）。 */
    private List<String> parseCapabilities(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = mapper.readTree(raw);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            node.forEach(item -> out.add(item.asText()));
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }
}
