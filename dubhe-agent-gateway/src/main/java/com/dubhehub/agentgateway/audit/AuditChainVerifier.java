package com.dubhehub.agentgateway.audit;

import com.dubhehub.agentgateway.mapper.AuditLogMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 链式校验（audit-S3）：按 seq 重算每条 hash 并验证 prevHash 链接；
 * 任何字段被篡改 → 重算值与存量 hash_sign 不一致 → 校验失败并告警。
 */
@Service
public class AuditChainVerifier {

    private static final Logger log =
            LoggerFactory.getLogger(AuditChainVerifier.class);

    private final AuditLogMapper auditMapper;

    public AuditChainVerifier(AuditLogMapper auditMapper) {
        this.auditMapper = auditMapper;
    }

    public ChainResult verify(String shardId) {
        List<Map<String, Object>> records = auditMapper.listByShard(shardId);
        String prevHash = AuditHasher.GENESIS;
        for (Map<String, Object> record : records) {
            long seq = ((Number) record.get("seq")).longValue();
            String storedPrev = str(record.get("prev_hash"));
            String storedHash = str(record.get("hash_sign"));
            if (!prevHash.equals(storedPrev)) {
                return broken(shardId, records.size(), seq,
                        "prev_hash mismatch");
            }
            AuditEvent event = new AuditEvent(
                    str(record.get("trace_id")), str(record.get("subject_type")),
                    str(record.get("subject_id")), str(record.get("agent_id")),
                    str(record.get("mcp_id")), str(record.get("tool_name")),
                    str(record.get("resource_id")),
                    str(record.get("operate_type")),
                    ((Number) record.get("result")).intValue(),
                    str(record.get("error_msg")));
            String recomputed = AuditHasher.hash(prevHash, seq, event);
            if (!recomputed.equals(storedHash)) {
                return broken(shardId, records.size(), seq,
                        "hash_sign mismatch");
            }
            prevHash = storedHash;
        }
        return new ChainResult(true, records.size(), null);
    }

    private ChainResult broken(String shardId, int count, long seq,
                               String cause) {
        log.warn("AUDIT TAMPER DETECTED: shard={}, brokenAtSeq={}, cause={}",
                shardId, seq, cause);
        return new ChainResult(false, count, seq);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 校验结果：valid / 链长 / 首个断裂 seq。 */
    public record ChainResult(boolean valid, int count, Long brokenAtSeq) {
    }
}
