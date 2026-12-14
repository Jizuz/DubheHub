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
 * tasks 2.9（红）：KMS 短暂故障不影响存量调用（credential-vault-S4）。
 * data key 在内存且未过 TTL → KMS 中断期间 credential/get 全部正常、零 KMS 调用；
 * 内存缺失（TTL 过期）且 KMS 故障 → 明确报错，绝不静默降级返回错误数据。
 */
@SpringBootTest
class KmsOutageTest {

    private static final String CRED_ID = "cred-test-3003";
    private static final String SECRET = "sk-live-outage-3a3b3c";

    @Autowired
    private CredentialVaultService service;

    @Autowired
    private KmsClient kms;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
        service.registerCredential(CRED_ID, "mcp-ehr-outage", SECRET);
    }

    @AfterEach
    void healKms() {
        ((LocalDevKms) kms).setFailing(false);
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
    }

    @Test
    void existingCredentialStillReadableDuringKmsOutage() {
        long countBefore = kms.getCallCount();
        ((LocalDevKms) kms).setFailing(true);

        for (int i = 0; i < 20; i++) {
            assertEquals(SECRET, service.getCredential(CRED_ID),
                    "KMS 中断期间内存 data key 必须持续可用（第 " + i + " 次）");
        }
        assertEquals(countBefore, kms.getCallCount(),
                "存量读取不得触达故障中的 KMS");
    }

    @Test
    void missingDataKeyWithKmsOutageFailsLoudly() {
        // 模拟 TTL 过期：data key 从内存逐出
        service.evictDataKeyMemory();
        ((LocalDevKms) kms).setFailing(true);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.getCredential(CRED_ID),
                "TTL 重取遇 KMS 故障必须明确报错");
        assertEquals(true, ex.getMessage() != null && !ex.getMessage().isBlank(),
                "报错必须携带明确信息");
    }
}
