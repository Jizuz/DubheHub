package com.dubhehub.llmproxy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Spring 上下文启动测试（装配兜底）。
 *
 * <p><b>为什么必须有它</b>：本次改造中出现过「所有单元测试全绿、但应用启动失败」
 * ——多个构造器的 Bean 未标注 {@code @Autowired}，Spring 无法选择注入路径，
 * 报 {@code No default constructor found}。<b>单元测试无法覆盖这类缺陷</b>
 * （它们不经过 Spring 容器），只有上下文启动才能暴露。
 *
 * <p>后端用 memory（不依赖 etcd/Redis），保证任何环境都能跑。
 */
@SpringBootTest(properties = {
        "llm-proxy.store.backend=memory",
        "llm-proxy.policy-ttl-seconds=30",
})
class LlmProxyApplicationContextTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void contextLoads() {
        assertNotNull(context, "Spring 上下文必须能启动");
    }

    @Test
    void keyBeansArePresent() {
        assertNotNull(context.getBean(
                com.dubhehub.llmproxy.policy.LlmPolicyResolver.class));
        assertNotNull(context.getBean(
                com.dubhehub.llmproxy.policy.LlmPolicyCache.class));
        assertNotNull(context.getBean(
                com.dubhehub.llmproxy.proxy.LlmChatController.class));
        assertNotNull(context.getBean(
                com.dubhehub.llmproxy.proxy.LlmStatusController.class));
        assertNotNull(context.getBean(
                com.dubhehub.llmproxy.credential.CredentialClient.class));
        assertNotNull(context.getBean(
                com.dubhehub.llmproxy.circuit.CircuitBreaker.class));
    }
}
