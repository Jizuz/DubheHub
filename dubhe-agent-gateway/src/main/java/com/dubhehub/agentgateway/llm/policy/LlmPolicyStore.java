package com.dubhehub.agentgateway.llm.policy;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * llm 策略 etcd 存储（CAS 防旧覆新）。
 *
 * <p>与 authz 域 {@code EtcdConfigStore} 的语义一致，但刻意保持域内独立实现：
 * 这是域边界纪律（合并 ≠ 耦合，llm 域不 import 其它域的内部类），
 * 与 EtcdConfigStore 的统一留待后续变更。代价是少量重复，换来的是域边界干净。
 *
 * <p>CAS 语义（与 gateway-policy 一致）：
 * 读当前 mod_revision → 比对版本 → etcd txn（mod_revision 乐观锁）写入；
 * key 不存在时仅当 create_revision==0 才写。
 */
@Component
@ConditionalOnProperty(name = "dubhehub.etcd.enabled", havingValue = "true")
public class LlmPolicyStore implements AutoCloseable, LlmPolicyPublisher {

    private static final Logger log = LoggerFactory.getLogger(LlmPolicyStore.class);

    private final Client client;

    public LlmPolicyStore(
            @Value("${dubhehub.etcd.endpoints:http://127.0.0.1:12379}") String endpoints) {
        this.client = Client.builder().endpoints(endpoints.split(",")).build();
        log.info("LlmPolicyStore init: endpoints={}", endpoints);
    }

    /**
     * 仅当新版本严格大于现存版本才写入（CAS）。
     *
     * @return 是否接受写入
     */
    @Override
    public boolean publish(String key, String payload, long version) {
        try {
            var resp = client.getKVClient().get(bytes(key)).join();
            if (resp.getCount() > 0) {
                KeyValue kv = resp.getKvs().get(0);
                long currentVersion = readVersion(kv.getValue().getBytes());
                if (version <= currentVersion) {
                    return false;
                }
                return client.getKVClient().txn()
                        .If(new Cmp(bytes(key), Cmp.Op.EQUAL,
                                CmpTarget.modRevision(kv.getModRevision())))
                        .Then(Op.put(bytes(key), bytes(envelope(payload, version)),
                                PutOption.DEFAULT))
                        .Else()
                        .commit().join().isSucceeded();
            }
            return client.getKVClient().txn()
                    .If(new Cmp(bytes(key), Cmp.Op.EQUAL, CmpTarget.createRevision(0)))
                    .Then(Op.put(bytes(key), bytes(envelope(payload, version)),
                            PutOption.DEFAULT))
                    .Else()
                    .commit().join().isSucceeded();
        } catch (RuntimeException e) {
            log.warn("etcd put degraded (key={}, version={}): {}", key, version,
                    e.getMessage());
            return false;
        }
    }

    private static long readVersion(byte[] value) {
        try {
            String s = new String(value, StandardCharsets.UTF_8);
            int idx = s.indexOf("\"version\":");
            if (idx < 0) {
                return Long.MIN_VALUE;
            }
            int start = idx + "\"version\":".length();
            int end = start;
            while (end < s.length() && Character.isDigit(s.charAt(end))) {
                end++;
            }
            return Long.parseLong(s.substring(start, end));
        } catch (Exception e) {
            return Long.MIN_VALUE;
        }
    }

    /** 与 gateway-policy 同样的信封结构：{"version":N,"payload":"..."}。 */
    private static String envelope(String payload, long version) {
        String escaped = payload.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"version\":" + version + ",\"payload\":\"" + escaped + "\"}";
    }

    private static ByteSequence bytes(String s) {
        return ByteSequence.from(s, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        client.close();
    }
}
