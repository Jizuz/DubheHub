package com.dubhehub.llmproxy.proxy;

import com.dubhehub.llmproxy.circuit.CircuitBreaker;
import com.dubhehub.llmproxy.circuit.InMemoryCircuitStateStore;
import com.dubhehub.llmproxy.policy.LlmPolicy;
import com.dubhehub.llmproxy.policy.LlmPolicyResolver;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.NonBlocking;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 状态查询端点测试：全链路响应式（无 block）。
 *
 * <p>背景（端到端联调实测的缺陷模式）：本服务跑在 WebFlux 上，
 * {@code GET /internal/status} 由 Reactor 事件循环线程处理——
 * 处理链中任何 {@code .block()} 都会抛
 * {@code block()/blockFirst()/blockLast() are blocking, which is not supported}，
 * 端点直接 500（YiBot 的 {@code /user/llm-status} 随之不可用）。
 *
 * <p>复现方式：用实现 {@link NonBlocking} 标记接口的线程订阅——
 * 与 reactor-netty 事件循环线程同语义（Reactor 的 block 检查即
 * {@code Thread instanceof NonBlocking}），无需起真实服务器即可确定性复现。
 */
class LlmStatusControllerTest {

    /** 与 reactor-netty 事件循环同语义的线程（Reactor 据此拒绝 block）。 */
    private static final class NonBlockingThread extends Thread implements NonBlocking {
        NonBlockingThread(Runnable task) {
            super(task);
        }
    }

    /** 策略解析桩：同步发射（复现「缓存命中」路径——同步链上最易触发 block 检查）。 */
    private static final class StubResolver extends LlmPolicyResolver {
        StubResolver(LlmPolicy policy) {
            super(null, null, key -> Mono.empty(), "/dubhehub/llm_gateway/policy/");
            this.policy = policy;
        }

        private final LlmPolicy policy;

        @Override
        public Mono<LlmPolicy> resolve(String modelCode) {
            // 未知模型返回 empty（与生产语义一致），驱动 defaultIfEmpty 的
            // available=false 路径；已知模型同步发射（复现缓存命中路径）。
            return "med-compose".equals(modelCode) ? Mono.just(policy) : Mono.empty();
        }
    }

    private LlmPolicy policy;

    @BeforeEach
    void setUp() {
        policy = new LlmPolicy(1L, "med-compose",
                List.of(new LlmPolicy.Candidate(1, "dashscope", "qwen",
                        "https://primary.invalid/v1", "cred-a", 30000, 100,
                        List.of("function_calling"), true)),
                new LlmPolicy.Retry(3, 45000, 1),
                new LlmPolicy.RateLimit(null, null),
                new LlmPolicy.CircuitBreaker(3, 300, 2, 30),
                null, null);
    }

    /** 在非阻塞线程上订阅并等待完成；返回首个错误或最终值。 */
    private static <T> Result<T> subscribeOnNonBlockingThread(Mono<T> mono)
            throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<T> value = new AtomicReference<>();
        Thread t = new NonBlockingThread(() -> mono.subscribe(
                v -> value.set(v),
                err -> {
                    error.set(err);
                    done.countDown(); // 错误路径同样释放 latch，否则表现为“超时”掩盖真实错误
                },
                done::countDown));
        t.start();
        assertTrue(done.await(5, TimeUnit.SECONDS), "订阅须在合理时间内完成");
        t.join(1000);
        return new Result<>(value.get(), error.get());
    }

    private record Result<T>(T value, Throwable error) {}

    @Test
    void statusMustNotBlockOnNonBlockingThread() throws Exception {
        LlmStatusController controller = new LlmStatusController(
                new StubResolver(policy), new CircuitBreaker(new InMemoryCircuitStateStore()));

        Result<Map<String, Object>> result =
                subscribeOnNonBlockingThread(controller.status("med-compose"));

        assertNull(result.error(),
                "事件循环线程上不得触发 block 异常: " + result.error());
        assertEquals(Boolean.TRUE, result.value().get("available"));
    }

    @Test
    void statusIncludesReactiveCircuitStatePerCandidate() throws Exception {
        LlmStatusController controller = new LlmStatusController(
                new StubResolver(policy), new CircuitBreaker(new InMemoryCircuitStateStore()));

        Result<Map<String, Object>> result =
                subscribeOnNonBlockingThread(controller.status("med-compose"));

        assertNull(result.error(), "不应有错误: " + result.error());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates =
                (List<Map<String, Object>>) result.value().get("candidates");
        assertEquals(1, candidates.size(), "候选列表须完整");
        assertEquals("closed", candidates.get(0).get("circuit_state"),
                "熔断状态须异步读取并小写化");
        assertEquals(Boolean.TRUE, candidates.get(0).get("callable"));
        assertEquals("dashscope", candidates.get(0).get("provider"));
    }

    @Test
    void unknownModelReportsUnavailable() throws Exception {
        LlmStatusController controller = new LlmStatusController(
                new StubResolver(policy), new CircuitBreaker(new InMemoryCircuitStateStore()));

        Result<Map<String, Object>> result =
                subscribeOnNonBlockingThread(controller.status("no-such-model"));

        assertNull(result.error(), "未知模型不应报错: " + result.error());
        assertEquals(Boolean.FALSE, result.value().get("available"));
    }
}
