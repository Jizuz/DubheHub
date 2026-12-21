package com.dubhehub.llmproxy.proxy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.circuit.CircuitBreaker;
import com.dubhehub.llmproxy.credential.CredentialClient;
import com.dubhehub.llmproxy.failover.FailureClassifier;
import com.dubhehub.llmproxy.failover.FailureKind;
import com.dubhehub.llmproxy.ratelimit.RateLimiter;
import com.dubhehub.llmproxy.usage.UsageReporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * 模型调用转发服务：路由 → 熔断判定 → 限流 → 凭证取用 → 转发 → 失败分类 →
 * 重试/切换 → 计量上报。
 *
 * <p><b>三条硬约束</b>（方案 D2/D5/D12）：
 * <ol>
 *   <li>请求体除注入 Authorization、把顶层 model 改写为当前候选
 *   upstream_model（同值时字节零接触——契约 v2 第三例外）外<b>原样透传</b>；</li>
 *   <li>凭证<b>不缓存</b>，每次调用实时取用；</li>
 *   <li>计量只上报<b>元数据</b>（model/provider/token/耗时），不携带 prompt 与响应正文。</li>
 * </ol>
 *
 * <p><b>候选切换规则</b>（方案 D10）：
 * <ul>
 *   <li>SWITCHABLE（404/401/403）→ <b>立即换下一候选</b>，不在原候选重试；</li>
 *   <li>RETRYABLE（429/5xx/超时）→ 同候选退避重试，预算耗尽再换候选；</li>
 *   <li>FATAL_BIZ（上下文超限/内容安全）→ 不重试不切换，原样穿透；</li>
 *   <li>总尝试次数与总耗时预算均受策略约束（max_attempts / total_budget_ms）。</li>
 * </ul>
 *
 * <p><b>全链路响应式</b>：熔断/限流的 Redis 后端<b>不可阻塞</b>——WebFlux 的事件
 * 循环线程上调用 {@code .block()} 会直接抛异常（端到端联调实测：熔断状态读全部
 * 失败，模型调用被误判为「候选链耗尽」）。故本服务的治理调用全部走响应式 API。
 */
@Service
public class LlmProxyService {

    private static final Logger log = LoggerFactory.getLogger(LlmProxyService.class);

    private final UpstreamClient upstreamClient;
    private final ModelRewriter modelRewriter;
    private final CredentialClient credentialClient;
    private final FailureClassifier classifier;
    private final CircuitBreaker circuitBreaker;
    private final RateLimiter rateLimiter;
    private final UsageExtractor usageExtractor;
    private final UsageReporter usageReporter;

    public LlmProxyService(UpstreamClient upstreamClient,
                            ModelRewriter modelRewriter,
                            CredentialClient credentialClient,
                            FailureClassifier classifier,
                            CircuitBreaker circuitBreaker,
                            RateLimiter rateLimiter,
                            UsageExtractor usageExtractor,
                            UsageReporter usageReporter) {
        this.upstreamClient = upstreamClient;
        this.modelRewriter = modelRewriter;
        this.credentialClient = credentialClient;
        this.classifier = classifier;
        this.circuitBreaker = circuitBreaker;
        this.rateLimiter = rateLimiter;
        this.usageExtractor = usageExtractor;
        this.usageReporter = usageReporter;
    }

    /**
     * 执行一次模型调用。
     *
     * @param policy       已解析策略
     * @param body         请求体（原样透传；转发前按当前候选把顶层 model
     *                     改写为 upstream_model，见 {@link ModelRewriter}）
     * @param requestId    请求标识（trace 与计量幂等键）
     * @param uid          计量主体（网关验签后注入的身份）
     * @param requestTools 请求是否携带 tools（决定能力位约束）
     */
    public Mono<ProxyOutcome> invoke(LlmPolicy policy, String body, String requestId,
                                      String uid, boolean requestTools) {
        List<LlmPolicy.Candidate> candidates = policy.candidates();
        long deadline = System.currentTimeMillis() + policy.retry().totalBudgetMs();
        return attempt(policy, candidates, 0, body, requestId, uid, requestTools,
                deadline, 0, null);
    }

    /** 尝试某个候选（含熔断/限流/凭证取用的前置判定）。 */
    private Mono<ProxyOutcome> attempt(LlmPolicy policy,
                                        List<LlmPolicy.Candidate> candidates,
                                        int candidateIndex,
                                        String body, String requestId, String uid,
                                        boolean requestTools, long deadline,
                                        int attemptsSoFar, String lastError) {
        if (candidateIndex >= candidates.size()) {
            return Mono.error(new ProxyExhaustedException(
                    "候选链已耗尽: " + lastError, attemptsSoFar));
        }
        LlmPolicy.Candidate candidate = candidates.get(candidateIndex);

        // 能力位约束：带 tools 的请求只允许路由到支持 function_calling 的候选
        if (requestTools && !candidate.supports("function_calling")) {
            log.info("skip candidate without function_calling: provider={}, seq={}",
                    candidate.provider(), candidate.seq());
            return attempt(policy, candidates, candidateIndex + 1, body, requestId, uid,
                    requestTools, deadline, attemptsSoFar,
                    "候选 " + candidate.provider() + " 不支持 function_calling");
        }

        String circuitKey = circuitKey(policy, candidate);
        int failThreshold = policy.circuitBreaker().failThreshold();
        long cooldownSecs = policy.circuitBreaker().cooldownSeconds();

        return circuitBreaker.allowCall(circuitKey, failThreshold, cooldownSecs)
                .defaultIfEmpty(Boolean.TRUE)
                .flatMap(callable -> {
                    if (!callable) {
                        log.warn("circuit open, skip candidate: key={}", circuitKey);
                        return attempt(policy, candidates, candidateIndex + 1, body,
                                requestId, uid, requestTools, deadline, attemptsSoFar,
                                "候选熔断中: " + circuitKey);
                    }
                    return proceed(policy, candidates, candidateIndex, candidate,
                            body, requestId, uid, requestTools, deadline, attemptsSoFar);
                });
    }

    /** 熔断放行后：限流 → 取凭证 → 转发（统一返回 Mono<ProxyOutcome>）。 */
    private Mono<ProxyOutcome> proceed(LlmPolicy policy,
                                         List<LlmPolicy.Candidate> candidates,
                                         int candidateIndex,
                                         LlmPolicy.Candidate candidate,
                                         String body, String requestId, String uid,
                                         boolean requestTools, long deadline,
                                         int attemptsSoFar) {
        return rateLimit(policy)
                .flatMap(allowed -> {
                    if (!allowed) {
                        return Mono.error(new RateLimitExceededException(
                                "模型限流: " + policy.rateLimit().rpm().keyPrefix(), 1));
                    }
                    // 凭证实时取用（D5：不缓存）
                    return credentialClient.getSecret(candidate.credentialId())
                            .flatMap(secret -> forward(policy, candidates,
                                    candidateIndex, candidate, body, requestId, uid,
                                    deadline, attemptsSoFar, secret));
                });
    }

    /** 模型维度限流（无配置则放行）。 */
    private Mono<Boolean> rateLimit(LlmPolicy policy) {
        if (policy.rateLimit() == null || policy.rateLimit().rpm() == null) {
            return Mono.just(true);
        }
        var rpm = policy.rateLimit().rpm();
        return rateLimiter.tryAcquire(
                        rpm.keyPrefix(), rpm.rate(), rpm.burst(), 1,
                        System.currentTimeMillis() / 1000.0)
                .map(RateLimiter.Decision::allowed)
                .defaultIfEmpty(true);
    }

    /** 转发到上游并处理响应。 */
    private Mono<ProxyOutcome> forward(LlmPolicy policy,
                                         List<LlmPolicy.Candidate> candidates,
                                         int candidateIndex,
                                         LlmPolicy.Candidate candidate,
                                         String body, String requestId, String uid,
                                         long deadline, int attemptsSoFar, String secret) {
        Duration timeout = Duration.ofMillis(candidate.timeoutMs());
        long start = System.currentTimeMillis();

        // 契约 v2 第三例外：转发前把顶层 model 改写为当前候选 upstream_model。
        // 每次尝试按当前候选执行（切换后各家收各家名）；同值时字节零接触。
        String upstreamBody = modelRewriter.rewrite(body, candidate.upstreamModel());

        return upstreamClient.post(candidate.baseUrl(), upstreamBody, secret, timeout)
                .flatMap(resp -> {
                    int attempts = attemptsSoFar + 1;
                    UpstreamResponse.TokenUsage usage = usageExtractor.extract(resp.body());
                    long latency = System.currentTimeMillis() - start;

                    if (resp.status() >= 200 && resp.status() < 300) {
                        reportUsage(policy, candidate, resp, usage, latency, requestId,
                                uid, attempts, null);
                        return circuitBreaker
                                .recordSuccess(circuitKey(policy, candidate))
                                .thenReturn(ProxyOutcome.success(resp.body(),
                                        resp.status(), usage, candidate, attempts));
                    }

                    FailureKind kind = classifier.classify(resp.status(), resp.body(), null);
                    boolean counts = classifier.countsTowardCircuit(kind);

                    // 熔断计数（响应式）：记录后再决定重试/切换
                    return circuitBreaker.recordFailure(
                                    circuitKey(policy, candidate), kind, counts,
                                    failThreshold(policy), cooldown(policy))
                            .then(handleFailure(policy, candidates, candidateIndex,
                                    candidate, body, requestId, uid, deadline,
                                    attemptsSoFar, secret, resp, usage, latency,
                                    kind));
                })
                .onErrorResume(err -> {
                    // 业务终态（候选链耗尽等）原样上抛——不得误判为传输错误
                    if (err instanceof ProxyExhaustedException) {
                        return Mono.error(err);
                    }
                    // 传输层异常（连接失败/超时）→ 视为 RETRYABLE
                    long latency = System.currentTimeMillis() - start;
                    int attempts = attemptsSoFar + 1;
                    if (attempts < policy.retry().maxAttempts()
                            && System.currentTimeMillis() < deadline) {
                        long backoff = policy.retry().backoffBaseMs() * attempts;
                        log.warn("transport error, retrying: provider={}, err={}",
                                candidate.provider(), err.getMessage());
                        return Mono.delay(Duration.ofMillis(backoff))
                                .then(forward(policy, candidates, candidateIndex, candidate,
                                        body, requestId, uid, deadline, attempts, secret));
                    }
                    return attempt(policy, candidates, candidateIndex + 1, body, requestId,
                            uid, requestToolsOf(body), deadline, attempts,
                            "传输错误: " + err.getMessage());
                });
    }

    /** 上游返回失败后的处置（重试 / 切换 / 穿透）。 */
    private Mono<ProxyOutcome> handleFailure(
            LlmPolicy policy, List<LlmPolicy.Candidate> candidates, int candidateIndex,
            LlmPolicy.Candidate candidate, String body, String requestId, String uid,
            long deadline, int attemptsSoFar, String secret, UpstreamResponse resp,
            UpstreamResponse.TokenUsage usage, long latency, FailureKind kind) {
        int attempts = attemptsSoFar + 1;

        if (kind == FailureKind.FATAL_BIZ) {
            // 业务错误：不重试不切换，原样穿透
            reportUsage(policy, candidate, resp, usage, latency, requestId, uid,
                    attempts, kind.name());
            return Mono.just(ProxyOutcome.upstreamError(resp.status(), resp.body(),
                    kind, attempts));
        }

        if (kind == FailureKind.SWITCHABLE) {
            // 确定性失败：立即换下一候选
            log.warn("switchable failure, switching candidate: provider={}, status={}",
                    candidate.provider(), resp.status());
            reportUsage(policy, candidate, resp, usage, latency, requestId, uid,
                    attempts, kind.name());
            return attempt(policy, candidates, candidateIndex + 1, body, requestId,
                    uid, requestToolsOf(body), deadline, attempts,
                    "HTTP " + resp.status());
        }

        // RETRYABLE：同候选退避重试（预算内），否则换候选
        if (attempts < policy.retry().maxAttempts()
                && System.currentTimeMillis() < deadline) {
            long backoff = policy.retry().backoffBaseMs() * attempts;
            log.info("retryable failure, retrying: provider={}, status={}, backoffMs={}",
                    candidate.provider(), resp.status(), backoff);
            return Mono.delay(Duration.ofMillis(backoff))
                    .then(forward(policy, candidates, candidateIndex, candidate,
                            body, requestId, uid, deadline, attempts, secret));
        }
        reportUsage(policy, candidate, resp, usage, latency, requestId, uid,
                attempts, kind.name());
        return attempt(policy, candidates, candidateIndex + 1, body, requestId,
                uid, requestToolsOf(body), deadline, attempts,
                "HTTP " + resp.status());
    }

    private int failThreshold(LlmPolicy policy) {
        return policy.circuitBreaker().failThreshold();
    }

    private long cooldown(LlmPolicy policy) {
        return policy.circuitBreaker().cooldownSeconds();
    }

    private String circuitKey(LlmPolicy policy, LlmPolicy.Candidate candidate) {
        return policy.modelCode() + ":" + candidate.provider();
    }

    /** 请求是否携带 tools（决定能力位约束）。 */
    private boolean requestToolsOf(String body) {
        return body != null && body.contains("\"tools\"");
    }

    private void reportUsage(LlmPolicy policy, LlmPolicy.Candidate candidate,
                              UpstreamResponse resp, UpstreamResponse.TokenUsage usage,
                              long latency, String requestId, String uid, int attempts,
                              String errorKind) {
        usageReporter.report(policy.modelCode(), candidate.provider(),
                candidate.upstreamModel(), usage, latency, resp.status(), attempts,
                requestId, uid, errorKind);
    }

    /** 限流超限。 */
    public static class RateLimitExceededException extends RuntimeException {
        private final int retryAfterSeconds;

        public RateLimitExceededException(String message, int retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public int getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    /** 候选链耗尽。 */
    public static class ProxyExhaustedException extends RuntimeException {
        private final int attempts;

        public ProxyExhaustedException(String message, int attempts) {
            super(message);
            this.attempts = attempts;
        }

        public int getAttempts() {
            return attempts;
        }
    }
}
