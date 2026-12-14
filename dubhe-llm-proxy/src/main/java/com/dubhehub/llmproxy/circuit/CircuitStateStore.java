package com.dubhehub.llmproxy.circuit;

import reactor.core.publisher.Mono;

/**
 * 熔断共享态存储（Redis 语义抽象）。
 *
 * <p>沿用 YiBot {@code ProviderRegistry} 的三键共享态设计：
 * <ul>
 *   <li>{@code state} —— closed / open / half_open，带 TTL 自愈（防孤儿永久熔断）；</li>
 *   <li>{@code fail}  —— 连续失败计数（成功即删除重置）；</li>
 *   <li>{@code probe} —— 半开探测单飞锁（跨实例只允许一个实例探测）。</li>
 * </ul>
 *
 * <p>之所以要 Redis 共享态：llm-proxy 是<b>多副本</b>部署——若熔断状态是
 * 进程内的，每个副本各自熔断、各自切换，故障期间会出现「部分副本仍打故障模型」
 * 的不一致状态，且切换时机无法全局对齐。
 *
 * <p><b>为什么是响应式接口</b>：llm-proxy 运行在 WebFlux（响应式）栈上，
 * 阻塞调用（{@code .block()}）在 Reactor 事件循环线程上会直接抛
 * {@code block()/blockFirst()/blockLast() are blocking, which is not supported}。
 * 本接口早期版本是同步的，Redis 实现内部 {@code .block()}——端到端联调时
 * 暴露该缺陷（熔断/限流的 Redis 读全部失败，模型调用被误判为「候选链耗尽」）。
 * 故改为响应式，实现直接用响应式 Redis API 调用，不跨线程阻塞。
 */
public interface CircuitStateStore {

    /** 熔断状态。 */
    enum State {
        CLOSED, OPEN, HALF_OPEN
    }

    /**
     * 读当前状态（已过冷却期则视为 half_open）。
     *
     * @param key          熔断键（provider 或 model_code:provider）
     * @param cooldownSecs 冷却秒数
     */
    Mono<State> currentState(String key, long cooldownSecs);

    /**
     * 记录一次可切换故障（连续计数；成功重置由调用方另行处理）。
     *
     * @return 连续失败次数
     */
    Mono<Long> recordFailure(String key, long failTtlSecs);

    /**
     * 打开熔断（记录打开时刻，冷却期满后据此转 half_open）。
     *
     * <p>这是<b>独立的状态迁移</b>，不能只靠失败计数隐含——
     * 少了它，熔断永远不会真正打开（allowCall 恒为 true，形同虚设）。
     */
    Mono<Void> trip(String key);

    /** 记录一次成功（重置连续失败计数并关闭熔断）。 */
    Mono<Void> recordSuccess(String key);

    /**
     * 读连续失败计数（只读快照，供状态端点展示）。
     *
     * @return 连续失败次数；无记录时为 0
     */
    Mono<Long> failureCount(String key);

    /**
     * 抢占半开探测锁（跨实例单飞）。
     *
     * @return true = 抢到（本次由本实例探测）
     */
    Mono<Boolean> tryAcquireProbeLock(String key, long lockTtlSecs);
}
