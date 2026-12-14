package com.dubhehub.agentgateway.llm.policy;

/**
 * llm 策略发布抽象：把构建好的策略按版本 CAS 发布到 etcd。
 * 生产实现 {@link LlmPolicyStore}（dubhehub.etcd.enabled=true），
 * 开发/测试为内存实现（不依赖 etcd）。
 */
public interface LlmPolicyPublisher {

    /**
     * 仅当新版本严格大于现存版本才发布（防旧覆新）。
     *
     * @return 是否接受发布
     */
    boolean publish(String key, String payload, long version);
}
