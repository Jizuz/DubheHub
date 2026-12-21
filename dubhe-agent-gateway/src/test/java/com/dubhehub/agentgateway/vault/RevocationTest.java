package com.dubhehub.agentgateway.vault;

import com.dubhehub.agentgateway.audit.AuditChainVerifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 凭证吊销（credential-vault-S6）：
 * 吊销后 credential/get 必须拒绝；吊销审计必须落库，且哈希链格式与
 * audit 包完全一致（AuditChainVerifier 可校验）；并发吊销不得因
 * (shard_id, seq) 唯一键冲突而失败（分片锁保护）。
 */
@SpringBootTest
class RevocationTest {

    private static final String CRED_ID = "cred-test-5001";
    private static final String SECRET = "sk-live-revoke-5555ddd";
    private static final String ALERT_SHARD = "vault-revoke";

    @Autowired
    private CredentialVaultService service;

    @Autowired
    private AuditChainVerifier chainVerifier;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
        jdbc.update("DELETE FROM t_audit_log WHERE resource_id = ?", CRED_ID);
        // 清空吊销分片：保证链校验从创世开始（DB 可能残留旧格式记录）
        jdbc.update("DELETE FROM t_audit_log WHERE shard_id = ?", ALERT_SHARD);
        service.registerCredential(CRED_ID, "mcp-ehr-revoke", SECRET);
    }

    @AfterEach
    void cleanup() {
        // 纯清理：吊销测试不得在库里残留激活状态的凭证
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
        jdbc.update("DELETE FROM t_credential WHERE cred_id LIKE ?",
                CRED_ID + "-conc-%");
        jdbc.update("DELETE FROM t_audit_log WHERE resource_id = ?", CRED_ID);
        jdbc.update("DELETE FROM t_audit_log WHERE shard_id = ?", ALERT_SHARD);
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

    @Test
    void revocationAuditChainIsVerifiable() {
        service.revokeCredential(CRED_ID);

        AuditChainVerifier.ChainResult result =
                chainVerifier.verify(ALERT_SHARD);
        assertTrue(result.valid(),
                "vault-revoke 分片必须与 AuditService 同链式格式，"
                        + "可被 AuditChainVerifier 校验（否则该分片"
                        + "防篡改能力失效），brokenAtSeq="
                        + result.brokenAtSeq());
    }

    @Test
    void concurrentRevocationsAllSucceedAndChainStaysVerifiable()
            throws Exception {
        int n = 8;
        for (int i = 0; i < n; i++) {
            String credId = concurrentCredId(i);
            jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", credId);
            service.registerCredential(credId, "mcp-ehr-revoke", SECRET);
        }
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                String credId = concurrentCredId(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    service.revokeCredential(credId);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                // 任一吊销失败（唯一键冲突 500）即测试失败
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_audit_log WHERE shard_id = ?",
                Integer.class, ALERT_SHARD);
        assertEquals(n, count.intValue(), "并发吊销每条必须各落一条审计");
        AuditChainVerifier.ChainResult result =
                chainVerifier.verify(ALERT_SHARD);
        assertTrue(result.valid(), "并发追加后链必须仍可校验");
    }

    private static String concurrentCredId(int i) {
        return CRED_ID + "-conc-" + i;
    }
}

