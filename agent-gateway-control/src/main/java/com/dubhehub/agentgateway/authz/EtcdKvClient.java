package com.dubhehub.agentgateway.authz;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * etcd KV 访问抽象（unify-gateway G1）：
 * 将「版本防旧覆新 + watch」核心语义与 jetcd 客户端解耦——
 * 单元测试以内存桩验证语义（EtcdConfigStoreTest），
 * 生产由 JetcdKvClient（txn mod_revision CAS）承载，真实 etcd 行为在 e2e 验证。
 */
public interface EtcdKvClient {

    /** 读取键的当前信封（不存在返回 empty）。 */
    Optional<ConfigEnvelope> get(String key);

    /**
     * 仅当信封版本严格大于现存版本才写入（CAS 语义）。
     *
     * @return 是否接受写入
     */
    boolean putIfNewer(String key, ConfigEnvelope envelope);

    /** 订阅键变更（对应 etcd watch）；同一 key 的监听语义由实现方定义。 */
    void watch(String key, Consumer<ConfigEnvelope> listener);
}
