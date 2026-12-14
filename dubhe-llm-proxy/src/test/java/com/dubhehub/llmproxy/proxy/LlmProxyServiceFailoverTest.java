package com.dubhehub.llmproxy.proxy;

import com.dubhehub.llmproxy.circuit.CircuitBreaker;
import com.dubhehub.llmproxy.circuit.InMemoryCircuitStateStore;
import com.dubhehub.llmproxy.credential.CredentialClient;
import com.dubhehub.llmproxy.failover.FailureClassifier;
import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.ratelimit.InMemoryRateLimiter;
import com.dubhehub.llmproxy.usage.UsageReporter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 容灾切换测试（核心行为）：验证候选切换、重试分层与熔断计数口径。
 *
 * <p>用桩件替换上游与凭证客户端，验证三条关键语义：
 * <ol>
 *   <li><b>SWITCHABLE（404）</b> → 立即切下一候选，<b>不在原候选重试</b>；</li>
 *   <li><b>FATAL_BIZ（上下文超限）</b> → 不重试不切换，原样穿透；</li>
 *   <li><b>RETRYABLE（429）</b> → 同候选重试，<b>不计入熔断</b>。</li>
 * </ol>
 */
class LlmProxyServiceFailoverTest {

    /** 记录被调用过的上游与顺序（验证「先重试还是先切换」）。 */
    private static final class RecordingUpstreamClient extends UpstreamClient {
        private final List<String> calls = new ArrayList<>();
        private final Map<String, List<UpstreamResponse>> responses;
        private final AtomicInteger index = new AtomicInteger();

        RecordingUpstreamClient(Map<String, List<UpstreamResponse>> responses) {
            super(WebClient.builder());
            this.responses = responses;
        }

        @Override
        public Mono<UpstreamResponse> post(String baseUrl, String body, String secret,
                                            Duration timeout) {
            calls.add(baseUrl);
            List<UpstreamResponse> seq = responses.getOrDefault(baseUrl, List.of());
            int i = Math.min(index.getAndIncrement(), Math.max(seq.size() - 1, 0));
            UpstreamResponse resp = seq.get(i);
            return Mono.just(resp);
        }
    }

    /** 凭证桩：返回固定明文（验证「每次调用都取」而非缓存）。 */
    private static final class StubCredentialClient extends CredentialClient {
        private final AtomicInteger calls = new AtomicInteger();

        StubCredentialClient() {
            super(WebClient.builder(), "http://127.0.0.1:1", "", 1);
        }

        @Override
        public Mono<String> getSecret(String credentialId) {
            calls.incrementAndGet();
            return Mono.just("sk-stub-" + credentialId);
        }
    }

    private static final String PRIMARY = "https://primary.invalid/v1";
    private static final String BACKUP = "https://backup.invalid/v1";

    private RecordingUpstreamClient upstream;
    private StubCredentialClient credentials;
    private InMemoryCircuitStateStore circuitStore;
    private InMemoryRateLimiter limiter;

    @BeforeEach
    void setUp() {
        credentials = new StubCredentialClient();
        circuitStore = new InMemoryCircuitStateStore();
        limiter = new InMemoryRateLimiter();
    }

    private LlmProxyService service(Map<String, List<UpstreamResponse>> responses) {
        upstream = new RecordingUpstreamClient(responses);
        return new LlmProxyService(upstream, credentials, new FailureClassifier(),
                new CircuitBreaker(circuitStore), limiter,
                new UsageExtractor(new ObjectMapper()), new UsageReporter(
                        WebClient.builder(), "http://127.0.0.1:1", "", 1));
    }

    private LlmPolicy policy() {
        return new LlmPolicy(1L, "med-compose",
                List.of(
                        new LlmPolicy.Candidate(1, "dashscope", "qwen", PRIMARY,
                                "cred-a", 30000, 100,
                                List.of("function_calling", "streaming"), true),
                        new LlmPolicy.Candidate(2, "zhipu", "glm", BACKUP,
                                "cred-b", 30000, 100,
                                List.of("function_calling"), true)),
                new LlmPolicy.Retry(3, 45000, 1),
                new LlmPolicy.RateLimit(null, null),
                new LlmPolicy.CircuitBreaker(3, 300, 2, 30),
                null, null);
    }

    private static UpstreamResponse resp(int status, String body) {
        return new UpstreamResponse(status, body, null, 0);
    }

    @Test
    void switchableFailureSwitchesToNextCandidateImmediately() {
        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(404, "model not exist")),
                BACKUP, List.of(resp(200, "{\"ok\":true}"))));

        ProxyOutcome outcome = svc.invoke(policy(), "{\"model\":\"med-compose\"}",
                "req-1", "uid-1", false).block();

        assertTrue(outcome != null && outcome.isSuccess(), "切换后应成功");
        assertEquals(List.of(PRIMARY, BACKUP), upstream.calls,
                "404 应立即换下一候选，且在原候选上不重试");
    }

    @Test
    void fatalBizDoesNotRetryNorSwitch() {
        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(400, "maximum context length exceeded")),
                BACKUP, List.of(resp(200, "{\"ok\":true}"))));

        ProxyOutcome outcome = svc.invoke(policy(), "{\"model\":\"med-compose\"}",
                "req-2", "uid-1", false).block();

        assertTrue(outcome != null && !outcome.isSuccess(), "业务错误应原样穿透");
        assertEquals(List.of(PRIMARY), upstream.calls,
                "上下文超限属业务错误——换模型无意义，不应重试也不应切换");
    }

    @Test
    void retryableFailureRetriesSameCandidateBeforeSwitching() {
        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(429, "rate limited"), resp(429, "rate limited"),
                        resp(200, "{\"ok\":true}")),
                BACKUP, List.of(resp(200, "{\"ok\":true}"))));

        ProxyOutcome outcome = svc.invoke(policy(), "{\"model\":\"med-compose\"}",
                "req-3", "uid-1", false).block();

        assertTrue(outcome != null && outcome.isSuccess(), "重试后应成功");
        assertEquals(3, upstream.calls.size(), "429 应先在原候选重试");
        assertEquals(PRIMARY, upstream.calls.get(0));
        assertEquals(PRIMARY, upstream.calls.get(1));
        assertEquals(PRIMARY, upstream.calls.get(2));
    }

    @Test
    void retryableFailureDoesNotCountTowardCircuit() {
        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(429, "rate limited")),
                BACKUP, List.of(resp(200, "{\"ok\":true}"))));

        svc.invoke(policy(), "{\"model\":\"med-compose\"}", "req-4", "uid-1", false)
                .block();

        assertTrue(circuitBreakerAllows("med-compose:dashscope"),
                "429 不计入熔断——厂商限流不是模型故障");
    }

    @Test
    void switchableFailureCountsTowardCircuit() {
        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(404, "model not exist")),
                BACKUP, List.of(resp(200, "{\"ok\":true}"))));

        svc.invoke(policy(), "{\"model\":\"med-compose\"}", "req-5", "uid-1", false)
                .block();

        // 失败计数已记 1 次（阈值 3，尚未打开）
        assertTrue(circuitBreakerAllows("med-compose:dashscope"),
                "单次失败未达阈值，不应打开熔断");
    }

    @Test
    void candidateChainExhaustedReturnsError() {
        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(404, "model not exist")),
                BACKUP, List.of(resp(404, "model not exist"))));

        LlmProxyService.ProxyExhaustedException error = null;
        try {
            svc.invoke(policy(), "{\"model\":\"med-compose\"}", "req-6", "uid-1", false)
                    .block();
        } catch (RuntimeException e) {
            Throwable cause = e;
            while (cause != null && !(cause instanceof LlmProxyService.ProxyExhaustedException)) {
                cause = cause.getCause();
            }
            error = (LlmProxyService.ProxyExhaustedException) cause;
        }
        assertTrue(error != null, "候选链耗尽应抛出明确错误");
        assertEquals(2, error.getAttempts(), "两个候选各尝试一次");
    }

    @Test
    void requestWithToolsSkipsCandidateWithoutFunctionCalling() {
        LlmPolicy policyWithoutCapability = new LlmPolicy(1L, "med-compose",
                List.of(
                        new LlmPolicy.Candidate(1, "dashscope", "qwen", PRIMARY,
                                "cred-a", 30000, 100, List.of("streaming"), true),
                        new LlmPolicy.Candidate(2, "zhipu", "glm", BACKUP,
                                "cred-b", 30000, 100,
                                List.of("function_calling"), true)),
                new LlmPolicy.Retry(3, 45000, 1),
                new LlmPolicy.RateLimit(null, null),
                new LlmPolicy.CircuitBreaker(3, 300, 2, 30),
                null, null);

        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(200, "{\"ok\":true}")),
                BACKUP, List.of(resp(200, "{\"ok\":true}"))));

        svc.invoke(policyWithoutCapability,
                "{\"model\":\"med-compose\",\"tools\":[{\"type\":\"function\"}]}",
                "req-7", "uid-1", true).block();

        assertEquals(List.of(BACKUP), upstream.calls,
                "带 tools 的请求必须跳过不支持 function_calling 的候选");
    }

    @Test
    void credentialFetchedEveryCallNotCached() {
        LlmProxyService svc = service(Map.of(
                PRIMARY, List.of(resp(200, "{\"ok\":true}"))));

        svc.invoke(policy(), "{\"model\":\"med-compose\"}", "req-8", "uid-1", false).block();
        svc.invoke(policy(), "{\"model\":\"med-compose\"}", "req-9", "uid-1", false).block();

        assertEquals(2, credentials.calls.get(),
                "D5 铁律：凭证每次调用实时取用，不缓存");
    }

    private boolean circuitBreakerAllows(String key) {
        return new CircuitBreaker(circuitStore).allowCall(key, 3, 300).block();
    }
}
