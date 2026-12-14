package com.dubhehub.llmproxy.policy;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.WatchEvent;
import io.etcd.jetcd.watch.WatchResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;

/**
 * 策略变更监听（etcd watch → 主动失效本地缓存）。
 *
 * <p><b>为什么需要主动失效</b>：本地缓存有 TTL，但 TTL 内的策略可能已过期
 * （模型别名被改、候选链调整、限流参数变更）。watch 让变更<b>立即</b>生效——
 * 与既有 Lua {@code policy_cache} 的「etcd watch 失效推送」语义一致。
 *
 * <p>watch 前缀：{@code /dubhehub/llm_gateway/policy/}（契约声明的键前缀），
 * 前缀 watch 可一次覆盖所有 model_code 的策略键。
 */
public class LlmPolicyWatcher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LlmPolicyWatcher.class);

    private final Watch watchClient;
    private final String keyPrefix;
    private final LlmPolicyCache cache;
    private final Watch.Watcher watcher;
    /** watch 是否已在服务端建立（收到 create 通知）。未建立前的变更可能被漏掉。 */
    private volatile boolean ready = false;

    public LlmPolicyWatcher(Watch watchClient, String keyPrefix, LlmPolicyCache cache) {
        this(watchClient, keyPrefix, cache, null);
    }

    /**
     * @param startRevision 起始 revision（可空）。<b>非空时从该 revision 之后开始监听</b>——
     *                      用于消除「watch 注册与首次写入之间的竞态」：
     *                      默认从当前 revision 监听会漏掉注册生效前的变更。
     */
    public LlmPolicyWatcher(Watch watchClient, String keyPrefix, LlmPolicyCache cache,
                            Long startRevision) {
        this.watchClient = watchClient;
        this.keyPrefix = keyPrefix;
        this.cache = cache;
        // createNotify：服务端在 watch 建立时回一条通知——
        // 据此判定「watch 已生效」，避免建立前的变更被静默漏掉。
        WatchOption.Builder builder = WatchOption.newBuilder()
                .isPrefix(true)
                .withCreateNotify(true);
        if (startRevision != null) {
            builder.withRevision(startRevision);
        }
        this.watcher = watchClient.watch(bytes(keyPrefix), builder.build(), this::onEvent);
        log.info("llm policy watch registered: prefix={}, startRevision={}",
                keyPrefix, startRevision);
    }

    /** watch 是否已在服务端建立（create 通知已到达）。 */
    public boolean isReady() {
        return ready;
    }

    private void onEvent(WatchResponse response) {
        if (response.isCreatedNotify()) {
            ready = true;
            log.info("llm policy watch established: prefix={}", keyPrefix);
            return;
        }
        for (WatchEvent event : response.getEvents()) {
            String key = event.getKeyValue() != null
                    ? event.getKeyValue().getKey().toString(StandardCharsets.UTF_8)
                    : "";
            // 主动失效：下次读取回源拉新策略
            cache.invalidate(key);
            log.info("llm policy invalidated by watch: key={}", key);
        }
    }

    @Override
    public void close() {
        try {
            watcher.close();
        } catch (Exception e) {
            log.warn("llm policy watcher close failed: {}", e.getMessage());
        }
    }

    private static ByteSequence bytes(String s) {
        return ByteSequence.from(s, StandardCharsets.UTF_8);
    }
}
