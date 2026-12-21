package com.dubhehub.agentgateway.llm.policy;

import com.dubhehub.agentgateway.llm.registry.entity.LlmCandidateEntity;
import com.dubhehub.agentgateway.llm.registry.entity.LlmModelEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * llm-policy 契约测试（生产/下发侧）：断言 {@link LlmPolicyBuilder} 实际构建的
 * 策略 JSON 符合 {@code contracts/llm-policy.json} 声明的跨语言契约。
 *
 * <p>背景：策略下发（统一控制面 dubhe-agent-gateway，Java）与策略消费（dubhe-llm-proxy，Java）
 * 分处不同进程、不同语言栈，<b>无编译期约束</b>。契约破裂不会编译失败、
 * 不会启动失败，只会在运行时表现为「路由/容灾/限流策略静默失效」——
 * 与既有 gateway-policy 的失效模式同构（Lua 侧 version 非 number 会整份丢弃）。
 *
 * <p>契约事实源：{@code contracts/llm-policy.json}。
 * 消费侧对断言由 llm-proxy 落地时补充（proxy 侧必须加载同一份契约文件断言，
 * 不得硬编码字段名）。
 */
class LlmPolicyContractTest {

    private static final Path CONTRACT_PATH =
            Paths.get("..", "contracts", "llm-policy.json");

    private static JsonNode contract;

    private final ObjectMapper mapper = new ObjectMapper();

    private LlmPolicyBuilder builder;

    @BeforeAll
    static void loadContract() throws Exception {
        assertTrue(Files.exists(CONTRACT_PATH),
                "契约文件必须存在: " + CONTRACT_PATH.toAbsolutePath());
        contract = new ObjectMapper().readTree(Files.readString(CONTRACT_PATH));
    }

    @BeforeEach
    void setUp() {
        builder = new LlmPolicyBuilder(mapper);
    }

    private static LlmModelEntity model() {
        LlmModelEntity m = new LlmModelEntity();
        m.setModelCode("med-compose");
        m.setProvider("dashscope");
        m.setUpstreamModel("qwen3.8-flash");
        m.setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        m.setCredentialId("cred-dashscope");
        m.setCapabilities("[\"function_calling\",\"streaming\"]");
        m.setFallbackAllowed(1);
        return m;
    }

    private static LlmCandidateEntity candidate(String provider, String upstream,
                                                String credentialId, int seq) {
        LlmCandidateEntity c = new LlmCandidateEntity();
        c.setModelCode("med-compose");
        c.setSeq(seq);
        c.setProvider(provider);
        c.setUpstreamModel(upstream);
        c.setBaseUrl("https://example.invalid/v1");
        c.setCredentialId(credentialId);
        c.setTimeoutMs(30000);
        c.setWeight(100);
        return c;
    }

    private JsonNode build() throws Exception {
        String payload = builder.build(model(),
                List.of(candidate("dashscope", "qwen3.8-flash", "cred-dashscope", 1),
                        candidate("zhipu", "glm-4-flash", "cred-zhipu", 2)),
                1797000000000L);
        return mapper.readTree(payload);
    }

    private static List<String> required(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null) {
            return out;
        }
        JsonNode required = node.get("required");
        if (required != null && required.isArray()) {
            for (JsonNode field : required) {
                out.add(field.asText());
            }
        }
        return out;
    }

    @Test
    void contractDeclaresExpectedShape() {
        assertEquals("llm-policy", contract.path("contract").asText());
        assertTrue(contract.path("version").asInt() >= 1);
        assertEquals("/dubhehub/llm_gateway/policy/",
                contract.path("transport").path("key_prefix").asText());
        assertEquals("json", contract.path("transport").path("value_format").asText());
    }

    @Test
    void policyKeyMatchesContractPrefix() {
        assertEquals(contract.path("transport").path("key_prefix").asText() + "med-compose",
                builder.policyKey("med-compose"),
                "etcd 键前缀必须与契约一致，否则数据面读不到策略");
    }

    @Test
    void builtPolicyHasOnlyContractDeclaredRootFields() throws Exception {
        JsonNode policy = build();
        List<String> declared = new ArrayList<>();
        contract.path("root").path("fields").fieldNames()
                .forEachRemaining(declared::add);

        policy.fieldNames().forEachRemaining(name ->
                assertTrue(declared.contains(name),
                        "下发的策略含契约未声明的 root 字段 '" + name + "'"));
    }

    @Test
    void versionIsNumberAndRequiredByContract() throws Exception {
        JsonNode policy = build();
        assertTrue(policy.path("version").isNumber(),
                "version 必须是 number——消费侧对非 number 会整份丢弃（静默失效）");
        assertTrue(required(contract.path("root")).contains("version"),
                "契约必须把 version 声明为必需");
    }

    @Test
    void modelCodeMatchesContract() throws Exception {
        JsonNode policy = build();
        assertEquals("med-compose", policy.path("model_code").asText());
        assertTrue(contract.path("root").path("fields").has("model_code"),
                "契约必须声明 model_code");
    }

    @Test
    void candidatesCarryAllContractRequiredFields() throws Exception {
        JsonNode policy = build();
        JsonNode expected = contract.path("root").path("fields")
                .path("candidates").path("items");

        JsonNode candidates = policy.path("candidates");
        assertTrue(candidates.isArray(), "candidates 必须是数组");
        assertEquals(2, candidates.size(), "候选链长度须与注册一致");

        for (JsonNode candidate : candidates) {
            for (String field : required(expected)) {
                assertTrue(candidate.has(field),
                        "候选缺契约要求的字段: " + field);
            }
        }
    }

    @Test
    void candidateOrderFollowsSeq() throws Exception {
        JsonNode candidates = build().path("candidates");
        int prev = Integer.MIN_VALUE;
        for (JsonNode candidate : candidates) {
            int seq = candidate.path("seq").asInt();
            assertTrue(seq > prev, "候选须按 seq 升序（切换顺序）");
            prev = seq;
        }
    }

    @Test
    void capabilitiesAndFallbackFlagsOnlyOnPrimaryCandidate() throws Exception {
        JsonNode candidates = build().path("candidates");
        JsonNode primary = candidates.get(0);
        JsonNode backup = candidates.get(1);

        assertTrue(primary.has("capabilities"),
                "主候选须带能力位（数据面据此约束 function_calling 路由）");
        assertTrue(primary.path("capabilities").isArray(), "capabilities 必须是数组");
        assertEquals(2, primary.path("capabilities").size());
        assertTrue(primary.path("fallback_allowed").isBoolean(),
                "fallback_allowed 必须是布尔");
        assertTrue(primary.path("fallback_allowed").asBoolean(),
                "注册为允许降级时须下发 true");

        assertFalse(backup.has("capabilities"),
                "非主候选不携带能力位（本实现仅主模型声明）");
    }

    @Test
    void retryAndRatelimitAndBreakerPresent() throws Exception {
        JsonNode policy = build();
        JsonNode fields = contract.path("root").path("fields");

        for (String section : List.of("retry", "ratelimit", "circuit_breaker")) {
            assertTrue(fields.has(section), "契约必须声明 " + section);
            assertTrue(policy.has(section), "下发的策略缺少段: " + section);
        }

        JsonNode retry = policy.path("retry");
        assertTrue(retry.path("max_attempts").isNumber());
        assertTrue(retry.path("total_budget_ms").isNumber());

        JsonNode rateLimit = policy.path("ratelimit");
        assertTrue(rateLimit.path("rpm").path("key_prefix").asText()
                .contains("med-compose"), "限流键前缀须含 model_code");
        assertTrue(rateLimit.path("tpm").path("key_prefix").asText()
                .contains("med-compose"), "限流键前缀须含 model_code");

        JsonNode breaker = policy.path("circuit_breaker");
        assertTrue(breaker.path("fail_threshold").isNumber());
        assertTrue(breaker.path("cooldown_seconds").isNumber());
    }

    @Test
    void optionalSectionsAbsentWhenNotConfigured() throws Exception {
        // pricing / cache 为可选段：本实现不默认下发（缓存默认关闭——D11）
        JsonNode policy = build();
        assertFalse(policy.has("cache"),
                "缓存段默认不下发（精确匹配缓存默认关闭，医疗语义缓存不做）");
    }

    @Test
    void consumerRulesDeclareModelRewriteException() {
        boolean declared = false;
        for (JsonNode rule : contract.path("consumer_rules")) {
            if (rule.asText().contains("upstream_model")) {
                declared = true;
                break;
            }
        }
        assertTrue(declared,
                "契约 v2 第三例外：转发时须把请求体顶层 model 改写为"
                        + "当前候选 upstream_model（别名治理闭环）");
    }

    @Test
    void contractVersionIsTwo() {
        assertEquals(2, contract.path("version").asInt(),
                "model 改写例外入契约，契约版本必须为 2");
    }
}
