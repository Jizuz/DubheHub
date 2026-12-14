package com.dubhehub.llmproxy.proxy;

/**
 * 上游响应（用于失败判定与计量，不含流式细节）。
 *
 * @param status         HTTP 状态码
 * @param body           响应体（非流式时为完整 JSON；流式时为空）
 * @param usageTokens    解析出的 token 用量（prompt / completion）
 * @param latencyMs      耗时（毫秒）
 */
public record UpstreamResponse(
        int status,
        String body,
        TokenUsage usageTokens,
        long latencyMs) {

    /**
     * token 用量。
     *
     * @param promptTokens     输入 token
     * @param completionTokens 输出 token
     * @param cachedTokens     缓存命中 token（部分厂商返回）
     */
    public record TokenUsage(long promptTokens, long completionTokens, long cachedTokens) {

        public static final TokenUsage EMPTY = new TokenUsage(0, 0, 0);

        public long total() {
            return promptTokens + completionTokens;
        }
    }
}
