package com.dubhehub.llmproxy.failover;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 故障分类器测试（移植 YiBot {@code core/llm_errors.py} 的三条红线）。
 *
 * <p>这三条红线是整套容灾语义的地基：
 * <ol>
 *   <li>429 恒 RETRYABLE，且不计入熔断；</li>
 *   <li>未知异常恒 RETRYABLE（保守，不误切换）；</li>
 *   <li>仅 404/401/403 计 SWITCHABLE。</li>
 * </ol>
 */
class FailureClassifierTest {

    private final FailureClassifier classifier = new FailureClassifier();

    @Test
    void modelNotFoundIsSwitchable() {
        assertEquals(FailureKind.SWITCHABLE,
                classifier.classify(404, "model not exist", null));
    }

    @Test
    void unauthorizedIsSwitchable() {
        assertEquals(FailureKind.SWITCHABLE,
                classifier.classify(401, "invalid api key", null));
    }

    @Test
    void forbiddenIsSwitchable() {
        assertEquals(FailureKind.SWITCHABLE,
                classifier.classify(403, "insufficient balance", null));
    }

    @Test
    void rateLimitIsAlwaysRetryableAndNotCounted() {
        FailureKind kind = classifier.classify(429, "too many requests", null);
        assertEquals(FailureKind.RETRYABLE, kind, "429 恒为可重试");
        assertFalse(classifier.countsTowardCircuit(kind),
                "429 不计入熔断——厂商限流不是模型故障，计入会误伤健康模型");
    }

    @Test
    void serverErrorIsRetryable() {
        assertEquals(FailureKind.RETRYABLE,
                classifier.classify(500, "internal error", null));
        assertEquals(FailureKind.RETRYABLE,
                classifier.classify(502, "bad gateway", null));
        assertEquals(FailureKind.RETRYABLE,
                classifier.classify(503, "service unavailable", null));
    }

    @Test
    void transportFailureIsRetryable() {
        assertEquals(FailureKind.RETRYABLE,
                classifier.classify(0, null, "connection refused"));
        assertEquals(FailureKind.RETRYABLE,
                classifier.classify(0, null, "timeout"));
    }

    @Test
    void contextOverflowIsFatalBiz() {
        assertEquals(FailureKind.FATAL_BIZ,
                classifier.classify(400, "maximum context length exceeded", null));
        assertEquals(FailureKind.FATAL_BIZ,
                classifier.classify(400, "context_length_exceeded", null));
    }

    @Test
    void contentSafetyIsFatalBiz() {
        assertEquals(FailureKind.FATAL_BIZ,
                classifier.classify(400, "content safety violation", null));
        assertEquals(FailureKind.FATAL_BIZ,
                classifier.classify(400, "content filter triggered", null));
    }

    @Test
    void otherBadRequestIsFatalBiz() {
        // 已过业务特征判定 → 其余 400 视为请求构造问题
        assertEquals(FailureKind.FATAL_BIZ,
                classifier.classify(400, "invalid parameter", null));
    }

    @Test
    void unknownStatusIsConservativelyRetryable() {
        assertEquals(FailureKind.RETRYABLE,
                classifier.classify(418, "teapot", null),
                "未知异常恒 RETRYABLE——宁可多重试一次，绝不误切换");
    }

    @Test
    void onlySwitchableCountsTowardCircuit() {
        assertTrue(classifier.countsTowardCircuit(FailureKind.SWITCHABLE));
        assertFalse(classifier.countsTowardCircuit(FailureKind.RETRYABLE));
        assertFalse(classifier.countsTowardCircuit(FailureKind.FATAL_BIZ),
                "业务错误不计入熔断——否则一次内容超限会把健康模型熔断掉");
    }
}
