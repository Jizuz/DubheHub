package com.dubhehub.agentgateway.authz;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * agent-token 签发的 scope 授权校验测试（add-agent-scope-grant 任务 3）：
 * 授权后放行、越权被拒且留痕、撤销后失效、无授权 fail-safe。
 */
@SpringBootTest(properties = {
        "agent-gateway.jwt.secret=ctrl-test-secret-K",
        // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
        "internal.access.token=",
        "agent-gateway.token.scope-allowlist-enabled=true"
})
@AutoConfigureMockMvc
class AgentTokenScopeGrantTest {

    private static final String AGENT_ID = "agent-scope-token-test";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AgentScopeGrantService grantService;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_agent_token_audit WHERE agent_id = ?", AGENT_ID);
        jdbc.update("DELETE FROM t_agent_scope_grant WHERE agent_id = ?", AGENT_ID);
    }

    @Test
    void grantedScopeIsIssued() throws Exception {
        grantService.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");

        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\","
                                + "\"scopes\":[\"kb:hr:write\"],\"ttlMinutes\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty());
    }

    @Test
    void ungrantedScopeIsRejected() throws Exception {
        grantService.grant(AGENT_ID, "kb:*:read", "知识库只读", "tester");

        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\","
                                + "\"scopes\":[\"kb:hr:write\"],\"ttlMinutes\":30}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error").value(
                        org.hamcrest.Matchers.containsString("SCOPE_NOT_GRANTED")));
    }

    @Test
    void rejectionIsAudited() throws Exception {
        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\","
                                + "\"scopes\":[\"kb:hr:write\"],\"ttlMinutes\":30}"))
                .andExpect(status().isBadRequest());

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_agent_token_audit WHERE agent_id = ? AND status = 'REJECTED'",
                Integer.class, AGENT_ID);
        assertEquals(1, rows, "被拒签发必须留审计行");
        String reason = jdbc.queryForObject(
                "SELECT reject_reason FROM t_agent_token_audit WHERE agent_id = ?",
                String.class, AGENT_ID);
        assertTrue(reason.contains("kb:hr:write"), "拒绝原因应含未命中的 scope");
    }

    @Test
    void agentWithoutAnyGrantIsRejected() throws Exception {
        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\","
                                + "\"scopes\":[\"rights:*:read\"],\"ttlMinutes\":30}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void revokedGrantStopsIssuance() throws Exception {
        long id = grantService.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");
        grantService.revoke(id);

        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\","
                                + "\"scopes\":[\"kb:hr:write\"],\"ttlMinutes\":30}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void issuedTokenAuditKeepsIssuedStatus() throws Exception {
        grantService.grant(AGENT_ID, "kb:*:write", "知识库写", "tester");

        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\","
                                + "\"scopes\":[\"kb:hr:write\"],\"ttlMinutes\":30}"))
                .andExpect(status().isOk());

        String auditStatus = jdbc.queryForObject(
                "SELECT status FROM t_agent_token_audit WHERE agent_id = ?",
                String.class, AGENT_ID);
        assertEquals("ISSUED", auditStatus);
    }
}
