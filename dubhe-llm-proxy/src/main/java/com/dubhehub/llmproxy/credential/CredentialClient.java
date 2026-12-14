package com.dubhehub.llmproxy.credential;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 凭证客户端：每次模型调用**实时**向 dubhe-agent-gateway 取 provider 凭证明文。
 *
 * <p><b>D5 铁律：proxy 不缓存任何明文密钥。</b>取到即用、用后即弃——
 * 不落字段、不进日志、不进审计。控制面不可用时<b>直接失败</b>，不做任何
 * 「沿用旧密钥」的兜底（那正是铁律要排除的行为）。
 *
 * <p>这个取舍是明确的：
 * <ul>
 *   <li><b>放弃</b>：控制面抖动会直接导致模型调用失败；</li>
 *   <li><b>换来</b>：吊销与轮换<b>即时生效</b>——缓存会让已吊销的 Key
 *       在 TTL 内继续可用，那正是 vault 铁律要防的事。</li>
 * </ul>
 * 代价可控：凭证热路径零 KMS 调用（data key 常驻控制面内存），
 * 每次调用仅一次内网往返。
 */
@Component
public class CredentialClient {

    private static final Logger log = LoggerFactory.getLogger(CredentialClient.class);

    private final WebClient webClient;
    private final String internalToken;
    private final Duration timeout;

    public CredentialClient(
            WebClient.Builder builder,
            @Value("${llm-proxy.control-plane.base-url:http://127.0.0.1:18081}") String baseUrl,
            @Value("${llm-proxy.control-plane.internal-token:}") String internalToken,
            @Value("${llm-proxy.control-plane.credential-timeout-seconds:3}") long timeoutSeconds) {
        this.webClient = builder.baseUrl(baseUrl).build();
        this.internalToken = internalToken;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    /**
     * 取凭证明文（一次性）。
     *
     * @param credentialId 凭证 ID（来自策略候选）
     * @return 明文；取不到时返回空 Mono（错误信息在信号中）
     */
    public Mono<String> getSecret(String credentialId) {
        if (credentialId == null || credentialId.isBlank()) {
            return Mono.error(new IllegalArgumentException("credentialId 必填"));
        }
        return webClient.post()
                .uri("/internal/credential/get")
                .header("X-Internal-Token", internalToken)
                .bodyValue(new CredentialRequest(credentialId))
                .retrieve()
                .bodyToMono(CredentialResponse.class)
                .timeout(timeout)
                .flatMap(resp -> {
                    if (resp == null || !Boolean.TRUE.equals(resp.ok())
                            || resp.secret() == null || resp.secret().isBlank()) {
                        // 凭证不可用/已吊销：明确失败，不降级
                        return Mono.error(new CredentialUnavailableException(
                                "凭证不可用: " + credentialId));
                    }
                    return Mono.just(resp.secret());
                })
                .doOnError(err -> log.warn("credential get failed: credId={}, err={}",
                        credentialId, err.getMessage()));
    }

    /** 请求体（与 dubhe-agent-gateway 的 CredentialController 契约一致）。 */
    public record CredentialRequest(String credId) {}

    /** 响应体（与 dubhe-agent-gateway 的 CredentialController 契约一致）。 */
    public record CredentialResponse(Boolean ok, String credId, String secret) {}

    /** 凭证不可用（已吊销/禁用/控制面不可达）——触发上层快速失败。 */
    public static class CredentialUnavailableException extends RuntimeException {
        public CredentialUnavailableException(String message) {
            super(message);
        }
    }
}
