package com.dubhehub.agentgateway.vault;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * tasks 2.13（红）：凭证吊销（credential-vault-S6）。
 * 吊销后 credential/get 必须拒绝；且必须落一条审计告警事件。
 */
@SpringBootTest
class RevocationTest {

    private static final String CRED_ID = "cred-test-5001";
    private static final String SECRET = "sk-live-revoke-5555ddd";

    @Autowired
    private CredentialVaultService service;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
        jdbc.update("DELETE FROM t_audit_log WHERE resource_id = ?", CRED_ID);
        service.registerCredential(CRED_ID, "mcp-ehr-revoke", SECRET);
    }

    @AfterEach
    void cleanup() {
        seed();
    }

    @Test
    void revokedCredentialGetIsRejected() {
        service.revokeCredential(CRED_ID);

        Integer status = jdbc.queryForObject(
                "SELECT status FROM t_credential WHERE cred_id = ?",
                Integer.class, CRED_ID);
        assertEquals(0, status, "吊销后 DB status 必须为 0");
        assertThrows(IllegalStateException.class,
                () -> service.getCredential(CRED_ID),
                "吊销后的凭证 get 必须被拒绝");
    }

    @Test
    void revocationEmitsAuditAlertEvent() {
        service.revokeCredential(CRED_ID);

        Integer alerts = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_log "
                        + "WHERE resource_id = ? AND result = 0 "
                        + "AND error_msg LIKE 'CREDENTIAL_REVOKED%'",
                Integer.class, CRED_ID);
        assertEquals(1, alerts.intValue(),
                "吊销必须落一条审计告警事件（credential-vault-S6）");
    }
}
