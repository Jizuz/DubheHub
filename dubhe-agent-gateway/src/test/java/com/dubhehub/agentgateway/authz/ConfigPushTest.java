package com.dubhehub.agentgateway.authz;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 3.5（红）：etcd 推送 version 防旧覆新、网关 watch 收到
 * （registry-S3 前置；本地以 ConfigStore 内存实现承载，生产替换 etcd）。
 */
@SpringBootTest
class ConfigPushTest {

    @Autowired
    private PolicyAdminService adminService;

    @Autowired
    private ConfigStore configStore;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_authz_policy WHERE subject_id LIKE 'agent-push-%'");
    }

    private com.dubhehub.agentgateway.authz.entity.PolicyEntity newPolicy() {
        com.dubhehub.agentgateway.authz.entity.PolicyEntity entity =
                new com.dubhehub.agentgateway.authz.entity.PolicyEntity();
        entity.setSubjectId("agent-push-" + UUID.randomUUID());
        entity.setMcpId("mcp-ehr-push");
        entity.setToolName("query_record");
        entity.setScopePattern("ehr:*:read");
        return entity;
    }

    @Test
    void policyChangePushesFullConfigWithNewVersion() {
        long version = adminService.createPolicy(newPolicy());

        Optional<ConfigEnvelope> envelope =
                configStore.get(ConfigPushService.CONFIG_KEY);
        assertTrue(envelope.isPresent(), "策略变更后必须推送全量配置");
        assertEquals(version, envelope.get().version(),
                "推送的配置必须携带递增后的版本");
        assertTrue(envelope.get().payload().contains("ehr:*:read"),
                "全量配置必须包含策略内容（网关据此本地裁决）");
    }

    @Test
    void staleVersionNeverOverwritesNewer() {
        // 独立 key：避免与其它用例推向 CONFIG_KEY 的策略版本互扰
        String key = "agent-gateway/test-stale";
        configStore.putIfNewer(key, "{\"version\":5}", 5L);

        boolean accepted = configStore.putIfNewer(key, "{\"version\":3}", 3L);

        assertFalse(accepted, "低版本写入必须被拒（防旧覆新）");
        assertEquals(5L, configStore.get(key)
                .orElseThrow().version(), "配置仍为高版本");
    }

    @Test
    void watcherReceivesPushedConfig() {
        List<ConfigEnvelope> received = new CopyOnWriteArrayList<>();
        configStore.watch(ConfigPushService.CONFIG_KEY, received::add);

        adminService.createPolicy(newPolicy());

        Awaitility.await().atMost(Duration.ofSeconds(3))
                .until(() -> !received.isEmpty());
        assertTrue(received.get(received.size() - 1).payload()
                        .contains("ehr:*:read"),
                "watch 订阅方（网关）必须收到最新推送");
    }
}
