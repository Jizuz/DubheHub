package com.dubhehub.llmproxy.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * llm 策略解析（契约消费方）：把 etcd 拿到的 JSON 解析为 {@link LlmPolicy}。
 *
 * <p><b>关键语义（与 Lua policy_cache 对齐）</b>：{@code version} 必须是 number，
 * 否则<b>整份策略视为无效并丢弃</b>——不降级接受、不部分解析。
 * 这是契约里最重要的防线：version 类型一旦被生产方改坏，消费方若「尽力解析」
 * 会得到一份半残的策略（缺限流、缺熔断），且<b>不会报错</b>，故障静默。
 */
@Component
public class LlmPolicyParser {

    private final ObjectMapper mapper;

    public LlmPolicyParser(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 解析策略 JSON。
     *
     * @return 解析结果；非法时返回 {@link ParseResult#invalid()}（含原因）
     */
    public ParseResult parse(String payload) {
        if (payload == null || payload.isBlank()) {
            return ParseResult.invalid("策略为空");
        }
        JsonNode root;
        try {
            root = mapper.readTree(payload);
        } catch (Exception e) {
            return ParseResult.invalid("策略 JSON 解析失败: " + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            return ParseResult.invalid("策略根节点不是对象");
        }
        // version 必须存在且为 number——否则整份丢弃（不降级接受）
        JsonNode versionNode = root.get("version");
        if (versionNode == null || !versionNode.isNumber()) {
            return ParseResult.invalid(
                    "策略 version 缺失或非 number（契约要求 number）");
        }
        long version = versionNode.asLong();

        List<LlmPolicy.Candidate> candidates = new ArrayList<>();
        JsonNode candidateArray = root.get("candidates");
        if (candidateArray != null && candidateArray.isArray()) {
            for (JsonNode c : candidateArray) {
                candidates.add(new LlmPolicy.Candidate(
                        c.path("seq").asInt(0),
                        c.path("provider").asText(""),
                        c.path("upstream_model").asText(""),
                        c.path("base_url").asText(""),
                        c.path("credential_id").asText(""),
                        c.path("timeout_ms").asLong(30000L),
                        c.path("weight").asInt(100),
                        readStringArray(c.get("capabilities")),
                        c.has("fallback_allowed")
                                ? c.get("fallback_allowed").asBoolean() : null));
            }
        }
        if (candidates.isEmpty()) {
            return ParseResult.invalid("策略无候选（candidates 为空）");
        }

        JsonNode retryNode = root.get("retry");
        LlmPolicy.Retry retry = new LlmPolicy.Retry(
                retryNode == null ? 3 : retryNode.path("max_attempts").asLong(3),
                retryNode == null ? 45000 : retryNode.path("total_budget_ms").asLong(45000),
                retryNode == null ? 200 : retryNode.path("backoff_base_ms").asLong(200));

        JsonNode rlNode = root.get("ratelimit");
        LlmPolicy.RateLimit rateLimit = new LlmPolicy.RateLimit(
                readLimit(rlNode == null ? null : rlNode.get("rpm")),
                readLimit(rlNode == null ? null : rlNode.get("tpm")));

        JsonNode cbNode = root.get("circuit_breaker");
        LlmPolicy.CircuitBreaker breaker = new LlmPolicy.CircuitBreaker(
                cbNode == null ? 3 : cbNode.path("fail_threshold").asInt(3),
                cbNode == null ? 300 : cbNode.path("cooldown_seconds").asLong(300),
                cbNode == null ? 2 : cbNode.path("state_ttl_multiplier").asInt(2),
                cbNode == null ? 30 : cbNode.path("probe_interval_seconds").asLong(30));

        return ParseResult.valid(new LlmPolicy(version,
                root.path("model_code").asText(""),
                Collections.unmodifiableList(candidates),
                retry, rateLimit, breaker,
                readObject(root.get("pricing")),
                readObject(root.get("cache"))));
    }

    private static LlmPolicy.RateLimit.Limit readLimit(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return new LlmPolicy.RateLimit.Limit(
                node.path("rate").asDouble(0),
                node.path("burst").asInt(0),
                node.path("key_prefix").asText(""));
    }

    private static List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        node.forEach(item -> out.add(item.asText()));
        return out;
    }

    /** 可选段原样保留（未知字段透传，容忍契约新增字段）。 */
    private static Map<String, Object> readObject(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, Object> map = new HashMap<>();
        node.fields().forEachRemaining(e -> map.put(e.getKey(),
                e.getValue().isNumber() ? (Object) e.getValue().asDouble()
                        : e.getValue().isBoolean() ? (Object) e.getValue().asBoolean()
                        : e.getValue().asText()));
        return map;
    }

    /** 解析结果：要么合法策略，要么非法原因（便于观测与告警）。 */
    public record ParseResult(LlmPolicy policy, String error) {

        public static ParseResult valid(LlmPolicy policy) {
            return new ParseResult(policy, null);
        }

        public static ParseResult invalid(String reason) {
            return new ParseResult(null, reason);
        }

        public boolean isValid() {
            return policy != null;
        }
    }
}
