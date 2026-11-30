package com.dubhehub.agentgateway.authz;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 3.1（红）：POST /internal/authz/check 契约与裁决分支
 * （authz-S4 在线裁决通过 / authz-S5 在线裁决拒绝）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
                "internal.access.token="
        })
class AuthzCheckApiTest {

    private static final String AGENT = "agent-l2-01";
    private static final String MCP = "mcp-ehr-l2";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM t_authz_policy WHERE subject_id = ?", AGENT);
    }

    private Map<String, Object> postCheck(Map<String, Object> body) {
        ResponseEntity<Map> resp = rest.postForEntity(
                "/internal/authz/check", body, Map.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode(),
                "裁决接口必须返回 200（拒绝以 pass=false 表达）");
        return resp.getBody();
    }

    private Map<String, Object> checkBody(String toolName,
                                          List<String> subjectScopes,
                                          List<String> expectedScopes) {
        return Map.of(
                "agentId", AGENT,
                "mcpId", MCP,
                "toolName", toolName,
                "subject", Map.of("id", AGENT, "scopes", subjectScopes),
                "expectedScopes", expectedScopes,
                "traceId", "trace-l2-test");
    }

    @Test
    void l2PassesWhenRbacAndScopesMatch() {
        jdbc.update("INSERT INTO t_authz_policy (subject_type, subject_id, "
                + "mcp_id, tool_name, scope_pattern, status) "
                + "VALUES ('agent', ?, ?, 'update_record', 'ehr:*:write', 1)",
                AGENT, MCP);

        Map<String, Object> body = postCheck(checkBody(
                "update_record",
                List.of("ehr:R001234:read", "ehr:R001234:write"),
                List.of("ehr:R001234:write")));

        assertEquals(Boolean.TRUE, body.get("pass"), "RBAC+scope 均命中必须 pass");
        assertEquals("trace-l2-test", body.get("traceId"), "traceId 必须回显");
        String decisionId = String.valueOf(body.get("decisionId"));
        assertFalse(decisionId == null || decisionId.isBlank() || "null".equals(decisionId),
                "必须返回 decisionId 供裁决-执行-审计关联（design §3.5）");
    }

    @Test
    void l2RejectsForgedResourceId() {
        // 策略仅授权 ehr:R001234:read（无通配）——伪造 R009999 必须拒绝
        jdbc.update("INSERT INTO t_authz_policy (subject_type, subject_id, "
                + "mcp_id, tool_name, scope_pattern, status) "
                + "VALUES ('agent', ?, ?, 'update_record', 'ehr:R001234:read', 1)",
                AGENT, MCP);

        Map<String, Object> body = postCheck(checkBody(
                "update_record",
                List.of("ehr:R001234:read"),
                List.of("ehr:R009999:read")));

        assertEquals(Boolean.FALSE, body.get("pass"),
                "期望 scope 与策略不匹配必须拒绝（authz-S5）");
        String reason = String.valueOf(body.get("reason"));
        assertTrue(reason != null && !reason.isBlank(), "拒绝必须带 reason");
    }

    @Test
    void l2RejectsWhenToolNotGranted() {
        // 未授予该工具（RBAC 不通过）——即使 scope 匹配也拒绝
        Map<String, Object> body = postCheck(checkBody(
                "update_record",
                List.of("ehr:R001234:read"),
                List.of("ehr:R001234:read")));

        assertEquals(Boolean.FALSE, body.get("pass"),
                "未授权工具默认拒绝（RBAC 先行，不进入数据权限判定）");
        assertTrue(String.valueOf(body.get("reason")).contains("RBAC"),
                "拒绝 reason 应标识 RBAC 未授权");
    }

    @Test
    void missingRequiredFieldFailsFast() {
        ResponseEntity<Map> resp = rest.postForEntity(
                "/internal/authz/check",
                Map.of("agentId", AGENT), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(),
                "缺必填字段必须 400 快速失败");
    }
}
