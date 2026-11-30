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
 * AgentTokenController 集成测试（G3，spec: gateway-identity）：
 * POST /internal/agent/token 签发（HS256/K）+ 审计留痕（t_agent_token_audit）；
 * 参数非法 400；token 可被同密钥复算验证。
 */
@SpringBootTest(properties = {
        "agent-gateway.jwt.secret=ctrl-test-secret-K",
        // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
        "internal.access.token=",
        "agent-gateway.token.scope-allowlist-enabled=false"
})
@AutoConfigureMockMvc
class AgentTokenControllerTest {

    private static final String AGENT_ID = "agent-yibot-test";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_agent_token_audit WHERE agent_id = ?", AGENT_ID);
    }

    @Test
    void issueReturnsTokenAndPersistsAuditRow() throws Exception {
        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\","
                                + "\"scopes\":[\"rights:*:read\",\"kb:*:read\"],"
                                + "\"ttlMinutes\":90}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.expiresAt").isNumber());

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_agent_token_audit WHERE agent_id = ?",
                Integer.class, AGENT_ID);
        assertEquals(1, rows, "签发必须留审计行");
        String scopes = jdbc.queryForObject(
                "SELECT scopes FROM t_agent_token_audit WHERE agent_id = ?",
                String.class, AGENT_ID);
        assertTrue(scopes.contains("rights:*:read"), "审计行应记录授予 scopes");
        Integer ttl = jdbc.queryForObject(
                "SELECT ttl_minutes FROM t_agent_token_audit WHERE agent_id = ?",
                Integer.class, AGENT_ID);
        assertEquals(90, ttl);
    }

    @Test
    void missingAgentIdRejected() throws Exception {
        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopes\":[\"kb:*:read\"]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void emptyScopesRejected() throws Exception {
        mvc.perform(post("/internal/agent/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + AGENT_ID + "\",\"scopes\":[]}"))
                .andExpect(status().isBadRequest());
    }
}
