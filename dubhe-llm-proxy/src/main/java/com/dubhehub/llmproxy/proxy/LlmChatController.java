package com.dubhehub.llmproxy.proxy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.policy.LlmPolicyResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * OpenAI 兼容端点：{@code POST /v1/chat/completions}。
 *
 * <p><b>协议透明</b>：请求体原样转发（仅注入 Authorization；model 声明业务
 * 语义别名时，由数据面改写为当前候选 upstream_model——契约 v2 第三例外），
 * 响应原样返回——调用方（YiBot 的 LangChain 客户端）无需任何改动，只把
 * base_url 指到这里、model 字段填任务语义别名（如 intent-lite）即可获得
 * 任务级模型路由。
 *
 * <p><b>身份</b>：计量主体取自 {@code X-On-Behalf-Of} 携带的用户令牌
 * （由调用方从用户中心取得）；本服务不自行解析令牌内容，仅作透传与计量归属——
 * 真正的验签在网关侧完成（方案 D6）。
 */
@RestController
@RequestMapping("/v1")
public class LlmChatController {

    private static final Logger log = LoggerFactory.getLogger(LlmChatController.class);

    private final LlmPolicyResolver policyResolver;
    private final LlmProxyService proxyService;
    /** 内部服务令牌（与控制面 internal token 同源）；用于校验身份头的可信度。 */
    private final String internalTokenSetting;

    public LlmChatController(
            LlmPolicyResolver policyResolver,
            LlmProxyService proxyService,
            @org.springframework.beans.factory.annotation.Value(
                    "${llm-proxy.control-plane.internal-token:}") String internalToken) {
        this.policyResolver = policyResolver;
        this.proxyService = proxyService;
        this.internalTokenSetting = internalToken;
    }

    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<String>> chatCompletions(
            @RequestBody(required = false) String body,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId,
            @RequestHeader(value = "X-Internal-Token", required = false) String internalToken,
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        String modelCode = extractModel(body);
        String rid = requestId == null || requestId.isBlank()
                ? java.util.UUID.randomUUID().toString() : requestId;
        // 计量主体 = 网关注入的 X-User-Id（APISIX 验签用户令牌后注入，先剥后注）。
        // 无内部令牌时不信任调用方自报的身份头（否则 uid 可伪造 → 配额可绕过）。
        String subject = resolveSubject(internalToken, userId);

        if (modelCode == null || modelCode.isBlank()) {
            return Mono.just(ResponseEntity.badRequest().body(
                    "{\"error\":{\"message\":\"model 必填\",\"type\":\"invalid_request_error\"}}"));
        }

        return policyResolver.resolve(modelCode)
                .flatMap(policy -> proxyService.invoke(policy, body, rid, subject,
                                body != null && body.contains("\"tools\"")))
                .map(outcome -> ResponseEntity.status(outcome.status())
                        .header("Content-Type", "application/json")
                        .body(outcome.body()))
                .onErrorResume(LlmProxyService.RateLimitExceededException.class, ex -> {
                    log.warn("rate limited: modelCode={}, retryAfter={}",
                            modelCode, ex.getRetryAfterSeconds());
                    return Mono.just(ResponseEntity.status(429)
                            .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                            .body("{\"error\":{\"message\":\"模型调用超出限流\","
                                    + "\"type\":\"rate_limit_error\"}}"));
                })
                .onErrorResume(LlmProxyService.ProxyExhaustedException.class, ex -> {
                    log.error("candidate chain exhausted: modelCode={}, attempts={}",
                            modelCode, ex.getAttempts());
                    return Mono.just(ResponseEntity.status(503)
                            .body("{\"error\":{\"message\":\"模型候选链耗尽\","
                                    + "\"type\":\"upstream_unavailable\"}}"));
                })
                .onErrorResume(err -> {
                    log.error("llm proxy error: modelCode={}, err={}",
                            modelCode, err.getMessage());
                    return Mono.just(ResponseEntity.status(502)
                            .body("{\"error\":{\"message\":\"上游调用失败\","
                                    + "\"type\":\"upstream_error\"}}"));
                });
    }

    /**
     * 解析计量主体（uid）。
     *
     * <p>只有携带正确内部令牌的请求才信任 {@code X-User-Id}——该头由 DubheHub 的
     * APISIX 在验签用户令牌后注入（先剥后注），业务侧无法伪造。
     * 无令牌或不匹配时，主体记为 {@code untrusted}，其用量仍会被计量，
     * 但不会计入任何用户的配额。
     */
    private String resolveSubject(String internalToken, String userId) {
        String expected = internalTokenSetting;
        if (expected != null && !expected.isBlank()
                && expected.equals(internalToken)
                && userId != null && !userId.isBlank()) {
            return userId;
        }
        return "untrusted";
    }

    /** 从请求体中取 model 字段（仅用于选策略，不改写请求体）。 */
    private String extractModel(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
            return root.path("model").asText(null);
        } catch (Exception e) {
            return null;
        }
    }
}
