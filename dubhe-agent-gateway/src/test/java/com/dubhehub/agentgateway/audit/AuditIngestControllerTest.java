package com.dubhehub.agentgateway.audit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * tasks 11.4（红）：数据面审计上报通道（audit-S1/S5/S4）。
 * 网关在 log 阶段批量 POST 审计事件 → 分片链式落库；
 * 可按 traceId 检索全链路；敏感明文落库前被擦洗；无删除端点。
 */
@SpringBootTest(properties = {
        // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
        "internal.access.token="
})
@AutoConfigureMockMvc
class AuditIngestControllerTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper om;

    @Test
    void ingestPersistsEventsQueryableByTraceId() throws Exception {
        String traceId = "trace-ingest-" + System.nanoTime();
        String body = om.writeValueAsString(java.util.Map.of(
                "shardId", "gw-e2e-1",
                "events", java.util.List.of(
                        java.util.Map.of(
                                "trace_id", traceId,
                                "subject_type", "agent",
                                "subject_id", "agent-e2e",
                                "agent_id", "agent-e2e",
                                "mcp_id", "mcp-ehr-e2e",
                                "tool_name", "query_record",
                                "operate_type", "mcp_call",
                                "result", 1),
                        java.util.Map.of(
                                "trace_id", traceId,
                                "subject_type", "agent",
                                "subject_id", "agent-e2e",
                                "agent_id", "agent-e2e",
                                "mcp_id", "mcp-ehr-e2e",
                                "tool_name", "update_record",
                                "operate_type", "mcp_call",
                                "result", 0,
                                "error_msg", "AUTHZ_SCOPE_MISS"))));
        mvc.perform(post("/internal/audit/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        MvcResult res = mvc.perform(get("/internal/audit")
                        .param("traceId", traceId))
                .andExpect(status().isOk())
                .andReturn();
        String json = res.getResponse().getContentAsString();
        assertTrue(json.contains("query_record"), "成功调用留痕");
        assertTrue(json.contains("update_record"), "拒绝调用同样留痕");
        assertTrue(json.contains("AUTHZ_SCOPE_MISS"), "拒绝原因可见");
    }

    @Test
    void ingestScrubsCredentialPlaintext() throws Exception {
        String traceId = "trace-scrub-" + System.nanoTime();
        String body = om.writeValueAsString(java.util.Map.of(
                "shardId", "gw-e2e-2",
                "events", java.util.List.of(java.util.Map.of(
                        "trace_id", traceId,
                        "subject_type", "agent",
                        "subject_id", "agent-e2e",
                        "agent_id", "agent-e2e",
                        "mcp_id", "mcp-ehr-e2e",
                        "tool_name", "query_record",
                        "operate_type", "mcp_call",
                        "result", 1,
                        "error_msg", "injected sk-live-plaintext-999"))));
        mvc.perform(post("/internal/audit/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        Integer hits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_log WHERE error_msg LIKE '%sk-live-%'",
                Integer.class);
        assertTrue(hits == null || hits == 0, "审计零明文（audit-S5）");
        MvcResult res = mvc.perform(get("/internal/audit")
                        .param("traceId", traceId))
                .andExpect(status().isOk())
                .andReturn();
        assertFalse(res.getResponse().getContentAsString()
                        .contains("sk-live-plaintext-999"),
                "检索结果不得含凭证明文");
    }

    @Test
    void auditProvidesNoDeleteEndpoint() throws Exception {
        // audit-S4：审计不可删除——/internal/audit 仅有 GET/POST ingest
        mvc.perform(delete("/internal/audit"))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(delete("/internal/audit/ingest"))
                .andExpect(status().isMethodNotAllowed());
    }
}
