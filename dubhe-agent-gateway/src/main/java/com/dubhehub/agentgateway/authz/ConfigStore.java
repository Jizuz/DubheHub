package com.dubhehub.agentgateway.authz;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * 配置下发存储抽象（design §3.6）：
 * 生产环境为 etcd（txn compare version 防旧覆新 + watch）；
 * 本地开发/测试以内存实现承载，语义与 etcd 对齐。
 */
public interface ConfigStore {

    /** 仅当 version 严格大于现存版本才写入（防旧覆新）；返回是否接受。 */
    boolean putIfNewer(String key, String payload, long version);

    Optional<ConfigEnvelope> get(String key);

    /** 订阅变更（对应 etcd watch）；仅在本实例内生效。 */
    void watch(String key, Consumer<ConfigEnvelope> listener);
}
