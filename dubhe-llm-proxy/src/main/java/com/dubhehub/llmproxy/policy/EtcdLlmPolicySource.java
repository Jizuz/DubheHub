package com.dubhehub.llmproxy.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.kv.GetResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * etcd 策略来源（生产实现）。
 *
 * <p>读策略：{@code GET /dubhehub/llm_gateway/policy/{modelCode}}。
 * jetcd 是异步 API，用 {@link Mono#fromFuture} 直接桥接到响应式链，
 * 不引入额外线程池。
 *
 * <p><b>信封剥壳</b>：生产端（控制面 LlmPolicyStore#envelope）写入的是与
 * gateway-policy 同构的信封结构 {@code {"version":N,"payload":"<策略本体>"}}——
 * 本类负责剥出 payload 本体再交给 {@link LlmPolicyParser}（传输层职责，
 * parser 只认策略本体）。非信封形态（如直存本体的测试数据）原样透传。
 *
 * <p>etcd 不可达时返回空 Mono——由上层 {@link LlmPolicyResolver} 决定
 * 「沿用最后已知策略」还是「无策略可用」。
 */
public class EtcdLlmPolicySource implements LlmPolicySource {

    private static final Logger log = LoggerFactory.getLogger(EtcdLlmPolicySource.class);

    /** 只读 JSON 树解析（线程安全），用于剥信封。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KV kvClient;
    /** 单次读取超时（秒）。 */
    private final long timeoutSeconds;
    /** 最大尝试次数（含首次）。 */
    private final int maxAttempts;
    /** 重试时的快速超时（毫秒）——重试必须快，否则拖垮热路径。 */
    private final long retryTimeoutMillis;

    public EtcdLlmPolicySource(KV kvClient) {
        this(kvClient, 2, 2, 500);
    }

    /**
     * @param timeoutSeconds      首次读取超时（秒）
     * @param maxAttempts         最大尝试次数（含首次）；读取幂等，故允许重试
     * @param retryTimeoutMillis  重试时的快速超时（毫秒）
     */
    public EtcdLlmPolicySource(KV kvClient, long timeoutSeconds, int maxAttempts,
                                long retryTimeoutMillis) {
        this.kvClient = kvClient;
        this.timeoutSeconds = timeoutSeconds;
        this.maxAttempts = maxAttempts;
        this.retryTimeoutMillis = retryTimeoutMillis;
    }

    @Override
    public Mono<String> fetch(String key) {
        // 读取是幂等的 → 允许一次快速重试：
        // 实测本机 etcd 偶发「读取超时 / gRPC 端流中断」，单次失败不应直接
        // 让模型调用拿不到策略（降级到缓存虽可，但代价是策略新鲜度下降）。
        return attempt(key, 0)
                .onErrorResume(err -> {
                    log.warn("etcd policy fetch failed: key={}, err={}",
                            key, err.getMessage());
                    return Mono.empty();
                });
    }

    /**
     * 单次读取尝试。
     *
     * @param attempt 当前尝试序号（用于决定是否重试）
     */
    private Mono<String> attempt(String key, int attempt) {
        // 首次用正常超时；重试用快速超时——重试的意义是「抢回一次瞬断」，
        // 不是再等一个完整超时（否则热路径最坏耗时会翻倍）。
        long timeoutMillis = attempt == 0
                ? timeoutSeconds * 1000L
                : retryTimeoutMillis;
        // jetcd 的 get 是异步 API；用 timeout 兜住异常
        java.util.concurrent.CompletableFuture<GetResponse> future =
                kvClient.get(bytes(key))
                        .orTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                        .exceptionally(err -> {
                            log.warn("etcd policy get failed: key={}, attempt={}, err={}",
                                    key, attempt, err.getMessage());
                            return null;
                        });
        return Mono.fromFuture(future)
                .map(GetResponse::getKvs)
                .filter(kvs -> kvs != null && !kvs.isEmpty())
                .map(kvs -> kvs.get(0).getValue().toString(StandardCharsets.UTF_8))
                .map(EtcdLlmPolicySource::unwrapEnvelope)
                .switchIfEmpty(Mono.defer(() ->
                        attempt < maxAttempts
                                ? attempt(key, attempt + 1)
                                : Mono.empty()));
    }

    /**
     * 剥信封：控制面写入 {@code {"version":N,"payload":"<策略本体>"}}，
     * 取 payload 字符串。非信封形态（无 payload 字段或非 JSON）原样透传——
     * 合法性判定（整份丢弃防线）仍由 {@link LlmPolicyParser} 负责。
     */
    private static String unwrapEnvelope(String raw) {
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node != null && node.isObject() && node.path("payload").isTextual()) {
                return node.path("payload").asText();
            }
        } catch (Exception e) {
            // 非 JSON：原样透传，交给 parser 做整份丢弃判定
        }
        return raw;
    }

    private static ByteSequence bytes(String s) {
        return ByteSequence.from(s, StandardCharsets.UTF_8);
    }
}
