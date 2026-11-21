package com.dubhehub.agentgateway.vault;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * tasks 2.5（红）：credential/get 内存解密且零 KMS 调用（credential-vault-S2）。
 * 注册后 KMS 计数为 N；100 次 get 全部返回正确明文；KMS 计数保持 N；
 * 且每次调用均现解密（内存解密计数=调用次数），证明明文无缓存。
 */
@SpringBootTest
class CredentialGetServiceTest {

    private static final String CRED_ID = "cred-test-2002";
    private static final String MCP_ID = "mcp-ehr-cred-get";
    private static final String SECRET = "sk-live-9f8e7d6c5b4a";

    @Autowired
    private CredentialVaultService service;

    @Autowired
    private KmsClient kms;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
        service.registerCredential(CRED_ID, MCP_ID, SECRET);
    }

    @Test
    void hundredGetsReturnCorrectPlaintextWithZeroKmsCalls() {
        long countBefore = kms.getCallCount();

        for (int i = 0; i < 100; i++) {
            assertEquals(SECRET, service.getCredential(CRED_ID),
                    "第 " + i + " 次取回明文必须一致");
        }

        assertEquals(countBefore, kms.getCallCount(),
                "data key 已在内存时热路径必须零 KMS 调用（credential-vault-S2）");
    }

    @Test
    void plaintextIsNeverCachedInMemory() {
        long base = service.getMemoryDecryptCount();
        for (int i = 0; i < 10; i++) {
            service.getCredential(CRED_ID);
        }
        assertEquals(base + 10, service.getMemoryDecryptCount(),
                "每次 get 必须现解密，明文不得缓存（解密计数增量应等于调用次数）");
    }

    @Test
    void unknownCredentialIdFailsFast() {
        assertThrows(IllegalArgumentException.class,
                () -> service.getCredential("cred-not-exist"));
    }
}
