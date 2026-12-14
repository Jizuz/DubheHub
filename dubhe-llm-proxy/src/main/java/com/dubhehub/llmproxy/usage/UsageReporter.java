package com.dubhehub.llmproxy.usage;

import com.dubhehub.llmproxy.proxy.UpstreamResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 用量上报：把 token 与成本元数据上报到统一控制面（dubhe-agent-gateway）的 llm 用量账本。
 *
 * <p><b>只上报元数据</b>（方案 D12）：model_code / provider / token 数 /
 * 耗时 / 状态 / 尝试次数 / 错误分类——<b>不含 prompt 与响应正文</b>
 * （那些含 PHI，必须留在业务侧）。
 *
 * <p><b>上报失败不阻断主流程</b>：模型调用已成功，不能因为计量上报失败
 * 而让用户拿到错误（与既有「计量失败不影响主流程」语义一致）。
 *
 * <p><b>内部令牌同源约定</b>：部署时 {@code llm-proxy.usage.internal-token}
 * 与 {@code llm-proxy.control-plane.internal-token} 须同源配置为统一控制面的
 * {@code internal.access.token}——合并后两者指向同一进程的同一校验；
 * 保持两个独立配置位，因凭证取用与用量上报的超时预算不同。
 */
@Component
public class UsageReporter {

    private static final Logger log = LoggerFactory.getLogger(UsageReporter.class);

    private final WebClient webClient;
    private final String internalToken;
    private final Duration timeout;

    public UsageReporter(
            WebClient.Builder builder,
            @Value("${llm-proxy.usage.base-url:http://127.0.0.1:18081}") String baseUrl,
            @Value("${llm-proxy.usage.internal-token:}") String internalToken,
            @Value("${llm-proxy.usage.timeout-seconds:3}") long timeoutSeconds) {
        this.webClient = builder.baseUrl(baseUrl).build();
        this.internalToken = internalToken;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    /**
     * 上报一条用量（fire-and-forget；失败仅记日志）。
     */
    public void report(String modelCode, String provider, String upstreamModel,
                       UpstreamResponse.TokenUsage usage, long latencyMs, int status,
                       int attempts, String requestId, String uid, String errorKind) {
        UsagePayload payload = new UsagePayload(
                requestId, uid, modelCode, provider, upstreamModel,
                usage == null ? 0 : usage.promptTokens(),
                usage == null ? 0 : usage.completionTokens(),
                usage == null ? 0 : usage.cachedTokens(),
                0, (int) latencyMs, status, attempts, null, 0, errorKind);
        webClient.post()
                .uri("/internal/llm/usage/report")
                .header("X-Internal-Token", internalToken)
                .bodyValue(payload)
                .retrieve()
                .toBodilessEntity()
                .timeout(timeout)
                .doOnError(err -> log.warn("usage report failed: requestId={}, err={}",
                        requestId, err.getMessage()))
                // onErrorComplete：失败已由 doOnError 记录，此处显式消费错误，
                // 避免 Reactor 报 onErrorDropped（生产环境持续日志噪音）
                .onErrorComplete()
                .subscribe();
    }

    /** 上报载荷（与统一控制面 llm 域的 LlmUsageController 契约一致）。 */
    public record UsagePayload(
            String requestId,
            String uid,
            String modelCode,
            String provider,
            String upstreamModel,
            long promptTokens,
            long completionTokens,
            long cachedTokens,
            double costAmount,
            int latencyMs,
            int httpStatus,
            int attemptCount,
            String fallbackFrom,
            int cacheHit,
            String errorKind) {}
}
