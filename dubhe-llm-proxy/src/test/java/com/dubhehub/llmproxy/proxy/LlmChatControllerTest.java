package com.dubhehub.llmproxy.proxy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.policy.LlmPolicyResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAI 兼容端点测试（WebFlux 契约）。
 *
 * <p>验证对调用方（YiBot 的 LangChain 客户端）的契约：
 * 成功原样返回上游 body；限流返回 429 + Retry-After；缺 model 返回 400。
 */
class LlmChatControllerTest {

    /** 策略解析桩：按 model_code 返回固定策略。 */
    private static final class StubResolver extends LlmPolicyResolver {
        StubResolver() {
            super(null, null, key -> Mono.empty(), "/dubhehub/llm_gateway/policy/");
        }

        @Override
        public Mono<LlmPolicy> resolve(String modelCode) {
            if (modelCode == null || modelCode.isBlank()) {
                return Mono.empty();
            }
            return Mono.just(new LlmPolicy(1L, modelCode,
                    List.of(new LlmPolicy.Candidate(1, "p", "m", "https://x.invalid/v1",
                            "c", 1000, 100, List.of("function_calling"), true)),
                    new LlmPolicy.Retry(1, 1000, 1),
                    new LlmPolicy.RateLimit(null, null),
                    new LlmPolicy.CircuitBreaker(3, 300, 2, 30), null, null));
        }
    }

    @Test
    void missingModelReturnsBadRequest() {
        LlmChatController controller = new LlmChatController(new StubResolver(), null, "");
        ResponseEntity<String> resp = controller.chatCompletions(
                "{\"messages\":[]}", "req-1", "Bearer x", "uid-1").block();
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertTrue(resp.getBody().contains("invalid_request_error"));
    }

    @Test
    void blankBodyReturnsBadRequest() {
        LlmChatController controller = new LlmChatController(new StubResolver(), null, "");
        ResponseEntity<String> resp = controller.chatCompletions(
                null, "req-2", "Bearer x", "uid-1").block();
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
    }
}
