package com.dubhehub.agentgateway.registry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 1.3（红）：GET /internal/capability/list?agentId=
 * 仅返回 RBAC 授权工具（registry-S3）：
 * agent-inquiry-01 被授予 query_record、未授予 update_record →
 * 列表含 query_record（含权限元数据），不含 update_record。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
                "internal.access.token="
        })
class CapabilityListIntegrationTest {

    private static final String AGENT = "agent-inquiry-01";
    private static final String MCP = "mcp-ehr-cap";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM t_authz_policy WHERE subject_id = ?", AGENT);
        jdbc.update("DELETE FROM t_mcp_tool WHERE mcp_id = ?", MCP);
        jdbc.update("DELETE FROM t_agent_info WHERE agent_id = ?", AGENT);

        jdbc.update("INSERT INTO t_agent_info (agent_id, agent_name, tenant_id, status) "
                + "VALUES (?, ?, 'tenant-a', 1)", AGENT, "问诊 Agent");
        jdbc.update("INSERT INTO t_mcp_tool (mcp_id, tool_name, input_schema, "
                + "read_write_tag, required_scopes, owner_param, status) "
                + "VALUES (?, 'query_record', ?, 1, 'ehr:{owner}:read', 'recordId', 1)",
                MCP,
                "{\"type\":\"object\",\"properties\":{\"recordId\":{\"type\":\"string\"}}}");
        jdbc.update("INSERT INTO t_mcp_tool (mcp_id, tool_name, input_schema, "
                + "read_write_tag, required_scopes, owner_param, status) "
                + "VALUES (?, 'update_record', ?, 2, 'ehr:{owner}:write', 'recordId', 1)",
                MCP,
                "{\"type\":\"object\",\"properties\":{\"recordId\":{\"type\":\"string\"}}}");
        // 仅授予 query_record
        jdbc.update("INSERT INTO t_authz_policy (subject_type, subject_id, mcp_id, "
                + "tool_name, scope_pattern, status) "
                + "VALUES ('agent', ?, ?, 'query_record', 'ehr:*:read', 1)",
                AGENT, MCP);
    }

    @Test
    void capabilityListContainsOnlyAuthorizedTools() {
        ResponseEntity<String> resp = rest.getForEntity(
                "/internal/capability/list?agentId=" + AGENT, String.class);

        assertEquals(HttpStatus.OK, resp.getStatusCode(),
                "能力列表接口应可用: " + resp.getStatusCode());
        String body = resp.getBody();
        assertTrue(body.contains("query_record"),
                "已授权工具必须在列表中: " + body);
        assertTrue(body.contains("ehr:{owner}:read"),
                "权限元数据 required_scopes 必须随工具返回: " + body);
        assertTrue(body.contains("recordId"),
                "权限元数据 owner_param 必须随工具返回: " + body);
        assertFalse(body.contains("update_record"),
                "未授权工具不得出现在能力列表: " + body);
    }
}
