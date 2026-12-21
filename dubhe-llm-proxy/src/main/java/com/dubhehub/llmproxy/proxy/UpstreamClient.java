package com.dubhehub.llmproxy.proxy;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 上游调用客户端。
 *
 * <p><b>协议透明</b>：请求体原样透传，仅注入 {@code Authorization}（顶层 model
 * 改写为候选 upstream_model 由调用方在转发前经 {@link ModelRewriter} 完成——
 * 契约 v2 第三例外）；响应体原样返回（含 tool_calls / usage / finish_reason）——
 * 任何「顺手做的优化」都会击穿调用方的结构化输出（方案 D2）。
 */
@Component
public class UpstreamClient {

    private final WebClient webClient;

    public UpstreamClient(WebClient.Builder builder) {
        this.webClient = builder.build();
    }

    /**
     * 转发到上游。
     *
     * @param baseUrl  上游 base_url（候选自带）
     * @param body     请求体（原样透传）
     * @param secret   provider 密钥（注入 Authorization）
     * @param timeout  单候选超时
     */
    public Mono<UpstreamResponse> post(String baseUrl, String body, String secret,
                                        Duration timeout) {
        long start = System.currentTimeMillis();
        return webClient.post()
                .uri(baseUrl.endsWith("/") ? baseUrl + "chat/completions"
                        : baseUrl + "/chat/completions")
                .header("Authorization", "Bearer " + secret)
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .exchangeToMono(response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(respBody -> new UpstreamResponse(
                                response.statusCode().value(),
                                respBody,
                                null,
                                System.currentTimeMillis() - start)))
                .timeout(timeout);
    }
}
