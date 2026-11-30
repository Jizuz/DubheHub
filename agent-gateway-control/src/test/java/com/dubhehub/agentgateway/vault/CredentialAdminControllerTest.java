package com.dubhehub.agentgateway.vault;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * tasks 11.4（红）：凭证注册/吊销管理端点（credential-vault-S1/S6）。
 * 注册入库全密文（四类密钥材料字段、整库零明文命中）；
 * 吊销后 credential/get 被拒。
 */
@SpringBootTest(properties = {
        // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
        "internal.access.token="
})
@AutoConfigureMockMvc
class CredentialAdminControllerTest {

    private static final String CRED_ID = "cred-e2e-9001";
    private static final String MCP_ID = "mcp-ehr-e2e";
    private static final String SECRET = "sk-live-e2e-secret-777";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
    }

    @Test
    void registerViaHttpPersistsEnvelopeMaterialOnly() throws Exception {
        mvc.perform(post("/internal/credential/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credId\":\"" + CRED_ID
                                + "\",\"mcpId\":\"" + MCP_ID
                                + "\",\"secret\":\"" + SECRET + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT secret_cipher, encrypted_data_key, kms_key_id, "
                        + "key_version FROM t_credential WHERE cred_id = ?",
                CRED_ID);
        assertFalse(row.get("secret_cipher").toString().isEmpty(),
                "secret_cipher 非空");
        assertFalse(row.get("encrypted_data_key").toString().isEmpty(),
                "encrypted_data_key 非空");
        assertTrue(row.get("kms_key_id") != null, "kms_key_id 非空");
        assertFalse(row.get("secret_cipher").toString().contains(SECRET),
                "密文列不得含明文");

        Integer hits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_credential WHERE secret_cipher LIKE ?",
                Integer.class, "%" + SECRET + "%");
        assertTrue(hits == null || hits == 0, "整库按明文检索零命中");
    }

    @Test
    void revokeThenGetIsRejected() throws Exception {
        mvc.perform(post("/internal/credential/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credId\":\"" + CRED_ID
                                + "\",\"mcpId\":\"" + MCP_ID
                                + "\",\"secret\":\"" + SECRET + "\"}"))
                .andExpect(status().isOk());

        mvc.perform(post("/internal/credential/get")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credId\":\"" + CRED_ID + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mvc.perform(post("/internal/credential/revoke")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credId\":\"" + CRED_ID + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mvc.perform(post("/internal/credential/get")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credId\":\"" + CRED_ID + "\"}"))
                .andExpect(status().isBadRequest());
    }
}
