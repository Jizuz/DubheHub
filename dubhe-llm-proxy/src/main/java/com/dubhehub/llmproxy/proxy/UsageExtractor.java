package com.dubhehub.llmproxy.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/**
 * 从上游响应中提取 token 用量。
 *
 * <p>OpenAI 兼容响应体形如：
 * <pre>{"usage": {"prompt_tokens": 12, "completion_tokens": 34, "total_tokens": 46}}</pre>
 * 部分厂商额外返回 {@code prompt_tokens_details.cached_tokens}。
 *
 * <p>提取失败不阻断主流程——拿不到 usage 只是无法精确计费，
 * 不能因此让一次成功的模型调用变成失败。
 */
@Component
public class UsageExtractor {

    private final ObjectMapper mapper;

    public UsageExtractor(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 提取 token 用量。
     *
     * @param body 响应体（可空）
     * @return 用量；无 usage 字段时返回 {@link UpstreamResponse.TokenUsage#EMPTY}
     */
    public UpstreamResponse.TokenUsage extract(String body) {
        if (body == null || body.isBlank()) {
            return UpstreamResponse.TokenUsage.EMPTY;
        }
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode usage = root.path("usage");
            if (!usage.isObject()) {
                return UpstreamResponse.TokenUsage.EMPTY;
            }
            long prompt = usage.path("prompt_tokens").asLong(0);
            long completion = usage.path("completion_tokens").asLong(0);
            long cached = usage.path("prompt_tokens_details")
                    .path("cached_tokens").asLong(0);
            return new UpstreamResponse.TokenUsage(prompt, completion, cached);
        } catch (Exception e) {
            // 提取失败不影响主流程
            return UpstreamResponse.TokenUsage.EMPTY;
        }
    }
}
