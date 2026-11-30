package com.dubhehub.agentgateway.authz;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 3.3（红）：策略 CRUD + 变更后生成新版本事件（供 push 模块推送失效）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
                "internal.access.token="
        })
@Import(PolicyAdminApiTest.ChangeCapture.class)
class PolicyAdminApiTest {

    private static final String AGENT = "agent-policy-01";
    private static final String MCP = "mcp-ehr-policy";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ChangeCapture capture;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM t_authz_policy WHERE subject_id = ?", AGENT);
        capture.events.clear();
    }

    private long currentVersion() {
        ResponseEntity<Map> resp = rest.getForEntity(
                "/internal/authz/policy/version", Map.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        return ((Number) resp.getBody().get("version")).longValue();
    }

    private Map<String, Object> policyBody() {
        return Map.of(
                "subjectType", "agent",
                "subjectId", AGENT,
                "mcpId", MCP,
                "toolName", "query_record",
                "scopePattern", "ehr:*:read");
    }

    @Test
    void createPolicyBumpsVersionAndEmitsEvent() {
        long before = currentVersion();

        ResponseEntity<Map> resp = rest.postForEntity(
                "/internal/authz/policy", policyBody(), Map.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode(), "创建策略返回 200");
        Long id = ((Number) resp.getBody().get("id")).longValue();
        assertTrue(id > 0, "必须返回策略 id");

        long after = currentVersion();
        assertTrue(after > before, "策略变更必须递增配置版本: before=" + before + " after=" + after);
        assertFalse(capture.events.isEmpty(), "策略变更必须发布版本事件（供推送失效）");
    }

    @Test
    void updateAndRevokeAlsoBumpVersion() {
        ResponseEntity<Map> created = rest.postForEntity(
                "/internal/authz/policy", policyBody(), Map.class);
        long id = ((Number) created.getBody().get("id")).longValue();
        long v1 = currentVersion();

        Map<String, Object> updated = policyBody();
        updated = new java.util.HashMap<>(updated);
        updated.put("scopePattern", "ehr:R001234:read");
        rest.put("/internal/authz/policy/" + id, updated);
        long v2 = currentVersion();
        assertTrue(v2 > v1, "更新必须递增版本");

        rest.delete("/internal/authz/policy/" + id);
        long v3 = currentVersion();
        assertTrue(v3 > v2, "吊销必须递增版本");

        Integer status = jdbc.queryForObject(
                "SELECT status FROM t_authz_policy WHERE id = ?",
                Integer.class, id);
        assertEquals(0, status, "删除为软删（status=0），保留审计线索");
    }

    /** 捕获策略变更版本事件（3.5 push 模块将监听同一事件）。 */
    @Component
    static class ChangeCapture {
        final List<PolicyChangedEvent> events = new CopyOnWriteArrayList<>();

        @EventListener
        public void on(PolicyChangedEvent event) {
            events.add(event);
        }
    }
}
