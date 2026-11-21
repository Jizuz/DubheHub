package com.dubhehub.agentgateway.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 4.1（红）：链式哈希写入后校验通过、篡改任一条校验失败（audit-S3）。
 */
@SpringBootTest
class AuditHashChainTest {

    @Autowired
    private AuditService auditService;

    @Autowired
    private AuditChainVerifier verifier;

    @Autowired
    private JdbcTemplate jdbc;

    private final List<String> shards = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String shard : shards) {
            jdbc.update("DELETE FROM t_audit_log WHERE shard_id = ?", shard);
        }
    }

    private String newShard() {
        String shard = "test-audit-" + UUID.randomUUID();
        shards.add(shard);
        return shard;
    }

    private AuditEvent event(String traceId, int result) {
        return new AuditEvent(traceId, "agent", "agent-audit-01",
                "agent-audit-01", "mcp-ehr-audit", "query_record",
                "R001234", "mcp_call", result, result == 1 ? null : "SCOPE_MISMATCH");
    }

    @Test
    void chainVerifiesAfterSequentialAppends() {
        String shard = newShard();
        auditService.append(shard, event("trace-a1", 1));
        auditService.append(shard, event("trace-a2", 0));
        auditService.append(shard, event("trace-a3", 1));

        AuditChainVerifier.ChainResult result = verifier.verify(shard);
        assertTrue(result.valid(), "顺序写入的合法链必须校验通过");
        assertEquals(3, result.count(), "链上应有 3 条记录");
    }

    @Test
    void tamperingAnyRecordBreaksChain() {
        String shard = newShard();
        auditService.append(shard, event("trace-b1", 1));
        auditService.append(shard, event("trace-b2", 1));
        auditService.append(shard, event("trace-b3", 1));

        // 直接改库模拟存储层篡改（绕过服务）
        jdbc.update("UPDATE t_audit_log SET error_msg = 'TAMPERED' "
                + "WHERE shard_id = ? AND seq = 2", shard);

        AuditChainVerifier.ChainResult result = verifier.verify(shard);
        assertFalse(result.valid(), "篡改任一条记录后链式校验必须失败");
        assertEquals(2, result.brokenAtSeq(),
                "校验必须在被篡改记录处断裂（A2/A3 断链，audit-S3）");
    }

    @Test
    void concurrentAppendsKeepChainSingleWriterConsistent() throws Exception {
        String shard = newShard();
        int threads = 8;
        int perThread = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int idx = t;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    auditService.append(shard,
                            event("trace-c" + idx + "-" + i, 1));
                }
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        AuditChainVerifier.ChainResult result = verifier.verify(shard);
        assertTrue(result.valid(), "片内单写者串行化下并发追加链必须一致");
        assertEquals(threads * perThread, result.count(),
                "全部追加必须成功且无 seq 冲突");
    }
}
