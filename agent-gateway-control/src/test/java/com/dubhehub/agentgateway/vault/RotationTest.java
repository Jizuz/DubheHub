package com.dubhehub.agentgateway.vault;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 2.11（红）：data key 轮换 v1→v2（credential-vault-S5）。
 * 轮换全程无失败；新凭证用新版本；存量重加密为 v2 后明文不变。
 */
@SpringBootTest
class RotationTest {

    private static final String CRED_A = "cred-test-4001";
    private static final String CRED_B = "cred-test-4002";
    private static final String SECRET_A = "sk-live-rotate-aaaa1111";
    private static final String SECRET_B = "sk-live-rotate-bbbb2222";

    @Autowired
    private CredentialVaultService service;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM t_credential WHERE cred_id IN (?, ?)", CRED_A, CRED_B);
    }

    @AfterEach
    void cleanup() {
        seed();
    }

    private String keyVersion(String credId) {
        return jdbc.queryForObject(
                "SELECT key_version FROM t_credential WHERE cred_id = ?",
                String.class, credId);
    }

    @Test
    void rotationKeepsOldReadableAndNewCredentialUsesNewVersion() {
        service.registerCredential(CRED_A, "mcp-ehr-rot", SECRET_A);
        String v1 = keyVersion(CRED_A);

        // 轮换：全程不抛异常（无失败窗口）
        String v2 = service.rotateDataKey();

        assertNotEquals(v1, v2, "轮换后必须产生新版本号");
        service.registerCredential(CRED_B, "mcp-ehr-rot", SECRET_B);
        assertEquals(v2, keyVersion(CRED_B), "新凭证必须用新版本加密");
        assertEquals(SECRET_A, service.getCredential(CRED_A),
                "轮换后存量 v1 凭证仍可读（无失败）");
        assertEquals(SECRET_B, service.getCredential(CRED_B));
    }

    @Test
    void reencryptMigratesOldCredentialToNewVersionWithSamePlaintext() {
        service.registerCredential(CRED_A, "mcp-ehr-rot", SECRET_A);
        String v1 = keyVersion(CRED_A);
        String cipherBefore = jdbc.queryForObject(
                "SELECT secret_cipher FROM t_credential WHERE cred_id = ?",
                String.class, CRED_A);
        String v2 = service.rotateDataKey();

        int migrated = service.reencryptAllCredentials();

        assertTrue(migrated >= 1, "至少应迁移本条存量凭证");
        assertEquals(v2, keyVersion(CRED_A), "重加密后存量应为新版本");
        String cipherAfter = jdbc.queryForObject(
                "SELECT secret_cipher FROM t_credential WHERE cred_id = ?",
                String.class, CRED_A);
        assertNotEquals(cipherBefore, cipherAfter, "密文必须变化");
        assertEquals(SECRET_A, service.getCredential(CRED_A),
                "重加密后明文必须一致");
        // 逐出内存（含 v1 遗留）后仍可读 → 证明确实以 v2 解密
        service.evictDataKeyMemory();
        assertEquals(SECRET_A, service.getCredential(CRED_A),
                "以 v2 data key 重取解密必须成功");
        assertTrue(!v1.equals(keyVersion(CRED_A)));
    }
}
