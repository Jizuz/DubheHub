package com.dubhehub.llmproxy.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 策略解析服务的降级行为（生产事故回归）。
 *
 * <p>实测事故：控制面把策略发布到 etcd 后，代理侧 {@code /internal/status} 与转发
 * 全部 500——根因是 resolve 链上的 {@code .map(...)} 在「策略无效」分支返回 null
 * （Reactor map 禁止 null，直接抛 NPE），{@code defaultIfEmpty} 根本兜不住。
 *
 * <p>正确语义：策略源里存在键但解析无效时，resolve 必须返回<b>空 Mono</b>——
 * 调用方据此走「未找到策略」的 4xx/5xx 受控分支，绝不能变成未处理异常。
 */
class LlmPolicyResolverTest {

    private static final String KEY_PREFIX = "/dubhehub/llm_gateway/policy/";

    private static LlmPolicyResolver resolverWithSource(LlmPolicySource source) {
        return new LlmPolicyResolver(
                new LlmPolicyCache(30, Clock.systemUTC()),
                new LlmPolicyParser(new ObjectMapper()),
                source, KEY_PREFIX);
    }

    /**
     * 策略源里有键、但内容解析后无效（如缺 candidates）——
     * resolve 必须降级为空，不能抛 NPE 打穿成 500。
     */
    @Test
    void resolveInvalidPolicyReturnsEmptyInsteadOfThrowing() {
        String bad = "{\"version\":1,\"model_code\":\"med-chat\"}";
        LlmPolicyResolver resolver = resolverWithSource(k -> Mono.just(bad));

        LlmPolicy resolved = resolver.resolve("med-chat")
                .block(Duration.ofSeconds(2));
        assertNull(resolved,
                "无效策略必须降级为空（调用方走受控错误分支），绝不能 NPE 500");
    }

    /** 策略源返回非 JSON 垃圾内容时同样必须降级为空（不抛异常）。 */
    @Test
    void resolveGarbagePolicyReturnsEmptyInsteadOfThrowing() {
        LlmPolicyResolver resolver = resolverWithSource(k -> Mono.just("not-json"));
        LlmPolicy resolved = resolver.resolve("med-chat")
                .block(Duration.ofSeconds(2));
        assertNull(resolved, "垃圾内容必须降级为空，不抛异常");
    }

    /** 合法策略路径不回归：正常解析并返回。 */
    @Test
    void resolveValidPolicyReturnsPolicy() {
        String policy = "{\"version\":7,\"model_code\":\"med-chat\",\"candidates\":["
                + "{\"seq\":1,\"provider\":\"dashscope\",\"upstream_model\":\"qwen\","
                + "\"base_url\":\"https://x.invalid/v1\",\"credential_id\":\"c\","
                + "\"timeout_ms\":30000}],"
                + "\"retry\":{\"max_attempts\":3,\"total_budget_ms\":45000,"
                + "\"backoff_base_ms\":200}}";
        LlmPolicyResolver resolver = resolverWithSource(k -> Mono.just(policy));

        LlmPolicy resolved = resolver.resolve("med-chat")
                .block(Duration.ofSeconds(2));
        assertEquals(7L, resolved.version(), "合法策略应正常解析返回");
        assertEquals(1, resolved.candidates().size(), "候选应完整解析");
    }
}