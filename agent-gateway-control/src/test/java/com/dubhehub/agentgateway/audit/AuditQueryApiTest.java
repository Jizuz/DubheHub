package com.dubhehub.agentgateway.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 4.5（红）：无删除/修改通道（audit-S4）+ 只读检索与链校验告警接口。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
                "internal.access.token="
        })
class AuditQueryApiTest {

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private AuditService auditService;

    @Autowired
    private JdbcTemplate jdbc;

    private String shard;

    @AfterEach
    void cleanup() {
        if (shard != null) {
            jdbc.update("DELETE FROM t_audit_log WHERE shard_id = ?", shard);
        }
    }

    private void seedChain() {
        shard = "test-api-" + UUID.randomUUID();
        auditService.append(shard, new AuditEvent(
                "trace-q1", "agent", "agent-q-01", "agent-q-01",
                "mcp-ehr-q", "query_record", "R001234", "mcp_call", 1, null));
        auditService.append(shard, new AuditEvent(
                "trace-q2", "agent", "agent-q-01", "agent-q-01",
                "mcp-ehr-q", "query_record", "R001234", "mcp_call", 1, null));
    }

    @Test
    void queryByTraceIdReturnsRecordsReadOnly() {
        seedChain();

        ResponseEntity<List> resp = rest.getForEntity(
                "/internal/audit?traceId=trace-q1", List.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode(), "按 traceId 检索必须可用");
        assertEquals(1, resp.getBody().size(), "命中该 traceId 的全部链路事件");
        Map<?, ?> row = (Map<?, ?>) resp.getBody().get(0);
        assertEquals("mcp-ehr-q", row.get("mcpId"));
        assertEquals("query_record", row.get("toolName"));
    }

    @Test
    void verifyEndpointReportsTamper() {
        seedChain();
        jdbc.update("UPDATE t_audit_log SET tool_name = 'HACKED' "
                + "WHERE shard_id = ? AND seq = 1", shard);

        ResponseEntity<Map> resp = rest.getForEntity(
                "/internal/audit/verify?shardId=" + shard, Map.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals(Boolean.FALSE, resp.getBody().get("valid"),
                "篡改后校验接口必须返回 valid=false");
        assertEquals(1, ((Number) resp.getBody().get("brokenAtSeq")).intValue(),
                "断裂点定位到被篡改记录");
    }

    @Test
    void noDeleteOrUpdateChannelExists() throws Exception {
        seedChain();
        long id = jdbc.queryForObject(
                "SELECT id FROM t_audit_log WHERE shard_id = ? AND seq = 1",
                Long.class, shard);

        for (HttpMethod method : List.of(HttpMethod.DELETE, HttpMethod.PUT,
                HttpMethod.POST)) {
            ResponseEntity<String> resp = rest.exchange(
                    "/internal/audit/" + id, method, null, String.class);
            assertTrue(resp.getStatusCode() == HttpStatus.NOT_FOUND
                            || resp.getStatusCode()
                            == HttpStatus.METHOD_NOT_ALLOWED,
                    "审计必须无删除/修改通道: " + method + " -> "
                            + resp.getStatusCode());
        }
        // JDK 客户端不支持 PATCH，用原始 Socket 直发报文验证
        java.net.URI uri = java.net.URI.create(
                rest.getRootUri() + "/internal/audit/" + id);
        try (java.net.Socket socket = new java.net.Socket(
                uri.getHost(), uri.getPort())) {
            String raw = "PATCH " + uri.getPath() + " HTTP/1.1\r\n"
                    + "Host: " + uri.getHost() + "\r\n"
                    + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(raw.getBytes());
            socket.getOutputStream().flush();
            String statusLine = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream()))
                    .readLine();
            assertTrue(statusLine != null
                            && (statusLine.contains(" 404 ")
                                || statusLine.contains(" 405 ")),
                    "PATCH 亦不得提供修改通道: " + statusLine);
        }

        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_log WHERE shard_id = ?", Integer.class,
                shard);
        assertEquals(2, count, "任何通道尝试后记录必须保持完整");
        assertFalse(rest.getForEntity("/internal/audit", String.class)
                        .getStatusCode().is5xxServerError(),
                "只读接口不受影响");
    }
}
