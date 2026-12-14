package com.dubhehub.llmproxy.policy;

import reactor.core.publisher.Mono;

/**
 * 策略来源抽象（etcd / 内存）。
 *
 * <p>抽象出来是为了让「取策略」这一步可测：路由与容灾的核心逻辑
 * 不应依赖真实 etcd。
 */
public interface LlmPolicySource {

    /**
     * 取策略原始 JSON。
     *
     * @param key etcd 键
     * @return 原始 JSON；不存在时为空 Mono
     */
    Mono<String> fetch(String key);
}
