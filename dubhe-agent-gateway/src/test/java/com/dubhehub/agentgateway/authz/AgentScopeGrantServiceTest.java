package com.dubhehub.agentgateway.authz;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent 级 scope 授权服务测试（add-agent-scope-grant 任务 2）：
 * 登记幂等、撤销幂等、模式校验、以及授权判定的四类分支。
 */
@SpringBootTest
class AgentScopeGrantServiceTest {

    private static final String AGENT_ID = "agent-scope-svc-test";

    @Autowired
    private AgentScopeGrantService service;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_agent_scope_grant WHERE agent_id = ?", AGENT_ID);
    }

    @Test
    void grantIsIdempotent() {
        long first = service.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");
        long second = service.grant(AGENT_ID, "kb:*:write", "重复登记", "tester");

        assertEquals(first, second, "同一 agent + 同一模式重复登记应命中同一行");
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_agent_scope_grant WHERE agent_id = ?",
                Integer.class, AGENT_ID);
        assertEquals(1, rows, "重复登记不得产生重复行");
    }

    @Test
    void revokedGrantIsRestorableByReGrant() {
        long id = service.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");
        service.revoke(id);

        assertFalse(service.isGranted(AGENT_ID, "kb:hr:write"), "撤销后不得再命中");
        service.grant(AGENT_ID, "kb:*:write", "重新授权", "tester");
        assertTrue(service.isGranted(AGENT_ID, "kb:hr:write"), "重新登记后应恢复命中");
    }

    @Test
    void revokeIsIdempotent() {
        long id = service.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");

        assertTrue(service.revoke(id));
        assertFalse(service.revoke(id), "重复撤销应幂等（不报错）");
    }

    @Test
    void invalidPatternIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> service.grant(AGENT_ID, "kb-write", "两段", "tester"));
        assertThrows(IllegalArgumentException.class,
                () -> service.grant(AGENT_ID, "kb:hr:write:extra", "四段", "tester"));
    }

    @Test
    void wildcardGrantCoversSpecificResource() {
        service.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");

        assertTrue(service.isGranted(AGENT_ID, "kb:hr:write"), "通配授权应覆盖具体业务域");
        assertFalse(service.isGranted(AGENT_ID, "kb:hr:read"), "action 不同不得命中");
        assertFalse(service.isGranted(AGENT_ID, "ehr:hr:write"), "domain 不同不得命中");
    }

    @Test
    void narrowGrantDoesNotCoverWildcardRequest() {
        service.grant(AGENT_ID, "kb:hr:write", "只授权 hr", "tester");

        assertTrue(service.isGranted(AGENT_ID, "kb:hr:write"));
        assertFalse(service.isGranted(AGENT_ID, "kb:*:write"),
                "窄授权不得授权通配 scope（否则等于放大权限）");
        assertFalse(service.isGranted(AGENT_ID, "kb:finance:write"));
    }

    @Test
    void agentWithoutGrantHasNothing() {
        assertFalse(service.isGranted(AGENT_ID, "kb:hr:write"));
        assertEquals(List.of("kb:hr:write"),
                service.findUngranted(AGENT_ID, List.of("kb:hr:write")),
                "无任何授权时申请的 scope 全部算未授权（fail-safe 方向）");
    }

    @Test
    void findUngrantedReportsOnlyMissedScopes() {
        service.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");

        List<String> missed = service.findUngranted(AGENT_ID,
                List.of("kb:hr:write", "kb:hr:read"));

        assertEquals(List.of("kb:hr:read"), missed);
    }
}
