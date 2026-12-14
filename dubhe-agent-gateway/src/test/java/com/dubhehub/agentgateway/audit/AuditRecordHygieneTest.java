package com.dubhehub.agentgateway.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 4.3（红）：审计记录字段完整（traceId/subject/tool/结果，audit-S1）
 * 且零敏感明文（audit-S5 内容安全）。
 */
@SpringBootTest
class AuditRecordHygieneTest {

    private static final String ID_NUMBER = "411324199001011234";
    private static final String CREDENTIAL = "sk-live-abcdef1234567890";

    @Autowired
    private AuditService auditService;

    @Autowired
    private JdbcTemplate jdbc;

    private final List<String> shards = new java.util.ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String shard : shards) {
            jdbc.update("DELETE FROM t_audit_log WHERE shard_id = ?", shard);
        }
    }

    private String newShard() {
        String shard = "test-hygiene-" + UUID.randomUUID();
        shards.add(shard);
        return shard;
    }

    @Test
    void successAndDenialAreBothAuditedWithCompleteFields() {
        String shard = newShard();
        auditService.append(shard, new AuditEvent(
                "trace-h1", "agent", "agent-h-01", "agent-h-01",
                "mcp-ehr-h", "query_record", "R001234", "mcp_call", 1, null));
        auditService.append(shard, new AuditEvent(
                "trace-h2", "agent", "agent-h-01", "agent-h-01",
                "mcp-ehr-h", "update_record", "R009999", "mcp_call", 0,
                "SCOPE_MISMATCH: ehr:R009999:write"));

        for (String traceId : List.of("trace-h1", "trace-h2")) {
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT * FROM t_audit_log WHERE trace_id = ?", traceId);
            assertNotNull(row.get("subject_id"), "subject 必须留痕");
            assertNotNull(row.get("agent_id"), "agentId 必须留痕");
            assertNotNull(row.get("mcp_id"), "mcpId 必须留痕");
            assertNotNull(row.get("tool_name"), "toolName 必须留痕");
            assertNotNull(row.get("operate_time"), "操作时间必须留痕");
        }
        int ok = jdbc.queryForObject(
                "SELECT result FROM t_audit_log WHERE trace_id = 'trace-h1'",
                Integer.class);
        int denied = jdbc.queryForObject(
                "SELECT result FROM t_audit_log WHERE trace_id = 'trace-h2'",
                Integer.class);
        assertEquals(1, ok, "成功调用留痕 result=1");
        assertEquals(0, denied, "拒绝事件同样留痕 result=0（无只记成功的缺口）");
    }

    @Test
    void storedRecordsContainZeroSensitivePlaintext() {
        String shard = newShard();
        // 调用方把敏感串带进了 errorMsg / resourceId（模拟异常埋点）
        auditService.append(shard, new AuditEvent(
                "trace-h3", "agent", "agent-h-01", "agent-h-01",
                "mcp-ehr-h", "query_record", "R001234", "mcp_call", 0,
                "auth failed for credential " + CREDENTIAL
                        + " owner id-number " + ID_NUMBER));

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM t_audit_log WHERE shard_id = ?", shard);
        assertEquals(1, rows.size(), "擦洗保留事件本身，不得丢弃");
        StringBuilder allText = new StringBuilder();
        for (Map<String, Object> row : rows) {
            row.forEach((k, v) -> allText.append(v).append('\n'));
        }
        String stored = allText.toString();
        assertFalse(stored.contains(ID_NUMBER),
                "审计存储不得含身份证明文（audit-S5）");
        assertFalse(stored.contains(CREDENTIAL),
                "审计存储不得含凭证明文（audit-S5）");
        assertTrue(stored.contains("[REDACTED]"),
                "敏感值应以占位符替换而非直接截断字段");
    }
}
