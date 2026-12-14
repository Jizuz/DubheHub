package com.dubhehub.llmproxy.ratelimit;

import reactor.core.publisher.Mono;

/**
 * 模型维度限流（令牌桶）。
 *
 * <p>与 DubheHub 既有 {@code gov_ratelimit_redis.lua} 语义对齐：
 * 桶状态以 hash 存储 {@code {t=tokens, l=last_refill}}，服务端原子完成
 * refill + take（单 key 一次 RTT，多副本共享计数）。
 *
 * <p><b>失败语义 fail-open</b>：Redis 不可达时放行并告警——限流是<b>保护性</b>
 * 能力，不是正确性依赖；因 Redis 抖动而阻断全部模型调用是本末倒置。
 *
 * <p><b>为什么是响应式接口</b>：llm-proxy 跑在 WebFlux 上，阻塞调用
 * （{@code .block()}）在事件循环线程上会抛异常（端到端联调实测），
 * 故 Redis 实现必须使用响应式 API。
 */
public interface RateLimiter {

    /**
     * 尝试获取一个令牌。
     *
     * @param key        限流键（契约中的 key_prefix + 主体）
     * @param rate       每秒补充速率
     * @param burst      桶容量
     * @param tokens     本次需要的令牌数（1 = 一次请求；TPM 场景为估算 token 数）
     * @param nowSeconds 当前时间（秒）
     * @return 判定结果
     */
    Mono<Decision> tryAcquire(String key, double rate, int burst, double tokens,
                              double nowSeconds);

    /** 判定结果。 */
    record Decision(boolean allowed, int retryAfterSeconds, boolean degraded) {

        /** 静态工厂改名 permitted：不可与 record 访问器 allowed() 同名。 */
        public static Decision permitted() {
            return new Decision(true, 0, false);
        }

        public static Decision denied(int retryAfterSeconds) {
            return new Decision(false, retryAfterSeconds, false);
        }

        /** 依赖不可用（Redis 不可达）——fail-open 放行。 */
        public static Decision fallbackOpen() {
            return new Decision(true, 0, true);
        }
    }
}
