package com.dubhehub.llmproxy.proxy;

import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.failover.FailureKind;

/**
 * 转发结果。
 *
 * @param body     响应体（原样返回调用方）
 * @param status   HTTP 状态码
 * @param usage    token 用量
 * @param candidate 实际命中的候选
 * @param attempts 尝试次数（含重试与切换）
 * @param failureKind 失败分类（成功时为 null）
 */
public record ProxyOutcome(
        String body,
        int status,
        UpstreamResponse.TokenUsage usage,
        LlmPolicy.Candidate candidate,
        int attempts,
        FailureKind failureKind) {

    public static ProxyOutcome success(String body, int status,
                                       UpstreamResponse.TokenUsage usage,
                                       LlmPolicy.Candidate candidate, int attempts) {
        return new ProxyOutcome(body, status, usage, candidate, attempts, null);
    }

    public static ProxyOutcome upstreamError(int status, String body,
                                             FailureKind kind, int attempts) {
        return new ProxyOutcome(body, status, UpstreamResponse.TokenUsage.EMPTY, null,
                attempts, kind);
    }

    public boolean isSuccess() {
        return failureKind == null && status >= 200 && status < 300;
    }
}
