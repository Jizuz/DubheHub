package com.dubhehub.agentgateway.authz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.PutResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.watch.WatchEvent;
import io.etcd.jetcd.watch.WatchResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * jetcd 生产适配（unify-gateway G1）：
 * - 存储结构：{"version":N,"payload":"..."}（JSON 信封）；
 * - putIfNewer：读当前 → 应用版本比对 → etcd txn（mod_revision 乐观锁）CAS 写入；
 * - watch：PUT 事件解析转发；
 * - 全异步 API 以 join() 收口（etcd 异常以 RuntimeException 形式抛给上层降级）。
 *
 * 由 e2e（unify-gateway 任务 20/21 联调）验证真实 etcd 行为。
 */
@Component
@ConditionalOnProperty(name = "dubhehub.etcd.enabled", havingValue = "true")
public class JetcdKvClient implements EtcdKvClient, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JetcdKvClient.class);

    private final Client client;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public JetcdKvClient(@Value("${dubhehub.etcd.endpoints:http://127.0.0.1:2379}") String endpoints) {
        this.client = Client.builder().endpoints(endpoints.split(",")).build();
        log.info("JetcdKvClient init: endpoints={}", endpoints);
    }

    @Override
    public Optional<ConfigEnvelope> get(String key) {
        GetResponse resp = client.getKVClient().get(bytes(key)).join();
        if (resp.getCount() == 0) {
            return Optional.empty();
        }
        return Optional.of(parse(resp.getKvs().get(0).getValue()));
    }

    @Override
    public boolean putIfNewer(String key, ConfigEnvelope envelope) {
        GetResponse resp = client.getKVClient().get(bytes(key)).join();
        if (resp.getCount() > 0) {
            KeyValue kv = resp.getKvs().get(0);
            ConfigEnvelope current = parse(kv.getValue());
            if (envelope.version() <= current.version()) {
                return false; // 旧版本不覆盖（应用层语义前置拦截）
            }
            // CAS：mod_revision 乐观锁，防止读-写窗口内被并发更新
            return client.getKVClient().txn()
                    .If(new Cmp(bytes(key), Cmp.Op.EQUAL, CmpTarget.modRevision(kv.getModRevision())))
                    .Then(Op.put(bytes(key), bytes(serialize(envelope)), PutOption.DEFAULT))
                    .Else()
                    .commit().join().isSucceeded();
        }
        // key 不存在：仅当仍不存在（create_revision==0）时写入
        return client.getKVClient().txn()
                .If(new Cmp(bytes(key), Cmp.Op.EQUAL, CmpTarget.createRevision(0)))
                .Then(Op.put(bytes(key), bytes(serialize(envelope)), PutOption.DEFAULT))
                .Else()
                .commit().join().isSucceeded();
    }

    @Override
    public void watch(String key, Consumer<ConfigEnvelope> listener) {
        Watch.Watcher watcher = client.getWatchClient().watch(bytes(key),
                new Watch.Listener() {
                    @Override
                    public void onNext(WatchResponse watchResponse) {
                        for (WatchEvent event : watchResponse.getEvents()) {
                            if (event.getEventType() == WatchEvent.EventType.PUT) {
                                listener.accept(
                                        parse(event.getKeyValue().getValue()));
                            }
                        }
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        // 不吞错：stream 异常必须可见（否则事件静默丢失，
                        // 网关侧表现为「配置再也收不到更新」却无任何日志）
                        log.warn("JetcdKvClient watch stream error: key={}",
                                key, throwable);
                    }

                    @Override
                    public void onCompleted() {
                        log.info("JetcdKvClient watch completed: key={}", key);
                    }
                });
        log.info("JetcdKvClient watch registered: {}", key);
    }

    private ConfigEnvelope parse(ByteSequence value) {
        try {
            ObjectNode node = (ObjectNode) objectMapper.readTree(value.getBytes());
            return new ConfigEnvelope(node.path("version").asLong(),
                    node.path("payload").asText());
        } catch (Exception e) {
            throw new IllegalStateException("etcd 信封解析失败", e);
        }
    }

    private String serialize(ConfigEnvelope envelope) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("version", envelope.version());
            node.put("payload", envelope.payload());
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException("etcd 信封序列化失败", e);
        }
    }

    private static ByteSequence bytes(String s) {
        return ByteSequence.from(s, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        client.close();
    }
}
