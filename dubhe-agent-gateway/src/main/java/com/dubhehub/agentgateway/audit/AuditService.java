package com.dubhehub.agentgateway.audit;

import com.dubhehub.agentgateway.mapper.AuditLogMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 分片单写者审计队列（tasks 4.2）：
 * 片内串行追加（seq 单调 + 链式 prevHash），跨片并行；
 * 唯一写路径为 append，不提供任何更新/删除（audit-S4）。
 *
 * 设计约束（部署前提）：
 * 分片锁为 JVM 进程内对象，单副本部署下方成立；多副本横向扩容时
 * 两个副本会并发对同一分片分配相同 seq（DB 唯一键 uk_shard_seq 会拒绝
 * 其中之一，但 seq 会出现空洞）。多副本部署必须先升级为 DB 级锁
 * （SELECT ... FOR UPDATE / 唯一键冲突重试）或每副本独立分片前缀。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    /** 每分片一把锁：保证片内 seq/hash 链的单写者语义。 */
    private final ConcurrentHashMap<String, Object> shardLocks =
            new ConcurrentHashMap<>();

    private final AuditLogMapper auditMapper;

    public AuditService(AuditLogMapper auditMapper) {
        this.auditMapper = auditMapper;
    }

    public void append(String shardId, AuditEvent event) {
        AuditEvent safe = scrub(event);
        Object lock = shardLocks.computeIfAbsent(shardId, k -> new Object());
        synchronized (lock) {
            Map<String, Object> last = auditMapper.lastOfShard(shardId);
            long seq = 1;
            String prevHash = AuditHasher.GENESIS;
            if (last != null) {
                seq = ((Number) last.get("seq")).longValue() + 1;
                prevHash = String.valueOf(last.get("hashSign"));
            }
            String hashSign = AuditHasher.hash(prevHash, seq, safe);
            auditMapper.append(safe.traceId(), safe.subjectType(),
                    safe.subjectId(), safe.agentId(), safe.mcpId(),
                    safe.toolName(), safe.resourceId(), safe.operateType(),
                    safe.result(), safe.errorMsg(), hashSign, prevHash,
                    shardId, seq);
            log.debug("audit appended: shard={}, seq={}", shardId, seq);
        }
    }

    /** 内容安全兜底：全部文本字段落库前擦洗敏感明文（audit-S5）。 */
    private AuditEvent scrub(AuditEvent event) {
        return new AuditEvent(
                AuditScrubber.scrub(event.traceId()),
                AuditScrubber.scrub(event.subjectType()),
                AuditScrubber.scrub(event.subjectId()),
                AuditScrubber.scrub(event.agentId()),
                AuditScrubber.scrub(event.mcpId()),
                AuditScrubber.scrub(event.toolName()),
                AuditScrubber.scrub(event.resourceId()),
                AuditScrubber.scrub(event.operateType()),
                event.result(),
                AuditScrubber.scrub(event.errorMsg()));
    }

    /** 只读检索（audit-S1 全链路关联）。 */
    public List<Map<String, Object>> byTraceId(String traceId) {
        return auditMapper.listByTraceId(traceId);
    }
}
