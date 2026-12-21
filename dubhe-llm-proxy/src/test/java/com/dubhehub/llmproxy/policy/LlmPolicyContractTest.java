package com.dubhehub.llmproxy.policy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.policy.LlmPolicyParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * llm-policy 契约测试（消费侧）：断言 llm-proxy 的策略解析与
 * {@code contracts/llm-policy.json} 声明的契约一致。
 *
 * <p>背景：策略下发（dubhe-llm，Java）与策略消费（llm-proxy，Java）
 * 分处不同进程，无编译期约束。契约破裂不会编译失败、不会启动失败，
 * 只会在运行时表现为「路由/容灾/限流策略静默失效」——
 * 与既有 gateway-policy 的失效模式同构。
 *
 * <p>契约事实源：{@code contracts/llm-policy.json}。
 * 生产侧对断言见 dubhe-llm 的 {@code LlmPolicyContractTest}。
 */
class LlmPolicyContractTest {

    private static final Path CONTRACT_PATH =
            Paths.get("..", "contracts", "llm-policy.json");

    private static JsonNode contract;

    private final ObjectMapper mapper = new ObjectMapper();

    private LlmPolicyParser parser;

    @BeforeAll
    static void loadContract() throws Exception {
        assertTrue(Files.exists(CONTRACT_PATH),
                "契约文件必须存在: " + CONTRACT_PATH.toAbsolutePath());
        contract = new ObjectMapper().readTree(Files.readString(CONTRACT_PATH));
    }

    @BeforeEach
    void setUp() {
        parser = new LlmPolicyParser(mapper);
    }

    /** 生产侧同构的策略 JSON（字段名与契约一致）。 */
    private static String samplePolicy() {
        return "{"
                + "\"version\": 1797000000000,"
                + "\"model_code\": \"med-compose\","
                + "\"candidates\": ["
                + "  {\"seq\": 1, \"provider\": \"dashscope\","
                + "   \"upstream_model\": \"qwen3.8-flash\","
                + "   \"base_url\": \"https://dashscope.aliyuncs.com/compatible-mode/v1\","
                + "   \"credential_id\": \"cred-dashscope\", \"timeout_ms\": 30000,"
                + "   \"weight\": 100,"
                + "   \"capabilities\": [\"function_calling\", \"streaming\"],"
                + "   \"fallback_allowed\": true},"
                + "  {\"seq\": 2, \"provider\": \"zhipu\","
                + "   \"upstream_model\": \"glm-4-flash\","
                + "   \"base_url\": \"https://open.bigmodel.cn/api/paas/v4/\","
                + "   \"credential_id\": \"cred-zhipu\", \"timeout_ms\": 30000,"
                + "   \"weight\": 100}"
                + "],"
                + "\"retry\": {\"max_attempts\": 3, \"total_budget_ms\": 45000,"
                + "           \"backoff_base_ms\": 200},"
                + "\"ratelimit\": {"
                + "  \"rpm\": {\"rate\": 60, \"burst\": 100, \"key_prefix\": \"rl:llm:med-compose\"},"
                + "  \"tpm\": {\"rate\": 60000, \"burst\": 120000, \"key_prefix\": \"rl:llm:tpm:med-compose\"}"
                + "},"
                + "\"circuit_breaker\": {\"fail_threshold\": 3, \"cooldown_seconds\": 300,"
                + "                       \"state_ttl_multiplier\": 2,"
                + "                       \"probe_interval_seconds\": 30}"
                + "}";
    }

    @Test
    void contractDeclaresExpectedShape() {
        assertEquals("llm-policy", contract.path("contract").asText());
        assertTrue(contract.path("version").asInt() >= 1);
        assertEquals("/dubhehub/llm_gateway/policy/",
                contract.path("transport").path("key_prefix").asText());
    }

    @Test
    void samplePolicyParsesIntoContractShape() {
        LlmPolicyParser.ParseResult result = parser.parse(samplePolicy());
        assertTrue(result.isValid(), "合法策略必须解析成功: " + result.error());
        LlmPolicy policy = result.policy();

        assertEquals(1797000000000L, policy.version());
        assertEquals("med-compose", policy.modelCode());
        assertEquals(2, policy.candidates().size());

        LlmPolicy.Candidate primary = policy.candidates().get(0);
        assertEquals("dashscope", primary.provider());
        assertEquals("qwen3.8-flash", primary.upstreamModel());
        assertEquals("cred-dashscope", primary.credentialId());
        assertEquals(30000L, primary.timeoutMs());
        assertTrue(primary.supports("function_calling"),
                "能力位须被解析（数据面据此约束 function_calling 路由）");
        assertFalse(primary.supports("vision"), "未声明的能力位不得为真");
        assertTrue(primary.isFallbackAllowed(), "fallback_allowed 须被解析");
    }

    @Test
    void candidateWithoutCapabilitiesIsNotCapable() {
        LlmPolicyParser.ParseResult result = parser.parse(samplePolicy());
        LlmPolicy.Candidate backup = result.policy().candidates().get(1);
        assertFalse(backup.supports("function_calling"),
                "能力位缺失时视为不具备——宁可拒绝切换，也不可静默路由到不兼容模型");
    }

    @Test
    void versionMustBeNumberOtherwiseWholePolicyDiscarded() {
        String bad = samplePolicy().replace(
                "\"version\": 1797000000000", "\"version\": \"1797000000000\"");
        LlmPolicyParser.ParseResult result = parser.parse(bad);
        assertFalse(result.isValid(),
                "version 非 number 必须整份丢弃（契约 consumer_rules 硬要求）");
        assertNotNull(result.error());
        assertTrue(result.error().contains("version"),
                "错误原因须点名 version: " + result.error());
    }

    @Test
    void missingVersionDiscardsWholePolicy() {
        String bad = samplePolicy().replace(
                "\"version\": 1797000000000,", "");
        LlmPolicyParser.ParseResult result = parser.parse(bad);
        assertFalse(result.isValid(), "缺 version 必须整份丢弃");
    }

    @Test
    void emptyCandidatesDiscardsPolicy() {
        String bad = samplePolicy().replace(
                "\"candidates\": [{\"seq\": 1", "\"candidates\": [{\"x\": 1");
        int start = bad.indexOf("\"candidates\"");
        int end = bad.indexOf("\"retry\"");
        bad = bad.substring(0, start) + "\"candidates\": [], " + bad.substring(end);
        LlmPolicyParser.ParseResult result = parser.parse(bad);
        assertFalse(result.isValid(), "空候选链必须视为无效");
    }

    @Test
    void ratelimitAndBreakerMatchContract() {
        LlmPolicy policy = parser.parse(samplePolicy()).policy();
        assertNotNull(policy.rateLimit());
        assertNotNull(policy.rateLimit().rpm());
        assertEquals("rl:llm:med-compose", policy.rateLimit().rpm().keyPrefix());
        assertEquals(60.0, policy.rateLimit().rpm().rate());
        assertNotNull(policy.rateLimit().tpm());
        assertEquals("rl:llm:tpm:med-compose", policy.rateLimit().tpm().keyPrefix());

        assertNotNull(policy.circuitBreaker());
        assertEquals(3, policy.circuitBreaker().failThreshold());
        assertEquals(300L, policy.circuitBreaker().cooldownSeconds());
    }

    @Test
    void retryBudgetParsed() {
        LlmPolicy policy = parser.parse(samplePolicy()).policy();
        assertEquals(3L, policy.retry().maxAttempts());
        assertEquals(45000L, policy.retry().totalBudgetMs());
    }

    @Test
    void optionalSectionsToleratedWhenAbsent() {
        LlmPolicy policy = parser.parse(samplePolicy()).policy();
        assertNull(policy.pricing(), "未下发 pricing 时为 null（可选段）");
        assertNull(policy.cache(), "未下发 cache 时为 null（缓存默认关闭）");
    }

    @Test
    void unknownFieldsToleratedForForwardCompatibility() {
        String withExtra = samplePolicy().replace(
                "\"model_code\": \"med-compose\",",
                "\"model_code\": \"med-compose\", \"future_field\": \"x\",");
        LlmPolicyParser.ParseResult result = parser.parse(withExtra);
        assertTrue(result.isValid(),
                "含未知字段的策略必须被接受（契约 consumer_rules 要求向前兼容）");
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
