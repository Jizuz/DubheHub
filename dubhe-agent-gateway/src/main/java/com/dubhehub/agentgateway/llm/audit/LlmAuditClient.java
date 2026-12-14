package com.dubhehub.agentgateway.llm.audit;

import com.dubhehub.agentgateway.audit.AuditEvent;
import com.dubhehub.agentgateway.audit.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 审计汇链（进程内直调）：把 LLM 管理动作转为 {@code llm-admin} 分片的
 * 审计事件，落入与 agent 域同一条哈希链（{@link AuditService}）。
 *
 * <p>刻意不另起审计体系：另建哈希链会产生第二条不可篡改链，运维与合规
 * 查询都要面对两条链；且分片单写者语义在同一条链上才成立。LLM 域使用
 * 独立分片 {@code llm-admin}，避免与其它写入方争抢同一 {@code (shard_id, seq)}。
 *
 * <p>审计失败不阻断主流程（与既有「计量失败不影响主流程」同取向）。
 */
@Component
public class LlmAuditClient {

    private static final Logger log = LoggerFactory.getLogger(LlmAuditClient.class);

    /** 审计分片：单进程内无换分片需求，由原配置项固化为常量。 */
    private static final String SHARD_ID = "llm-admin";

    private final AuditService auditService;

    public LlmAuditClient(AuditService auditService) {
        this.auditService = auditService;
    }

    /**
     * 上报一条审计事件（失败仅记日志，不抛）。
     *
     * @param operateType 操作类型（如 llm_model_register / llm_candidate_add）
     * @param subjectId   主体标识（如 model_code）
     * @param result      0 失败 / 1 成功
     * @param errorMsg    失败原因（成功时为 null）
     */
    public void append(String operateType, String subjectId, int result,
                       String errorMsg) {
        AuditEvent event = new AuditEvent(
                "",
                "llm_model",
                subjectId == null ? "" : subjectId,
                "",
                "",
                "",
                "",
                operateType,
                result,
                errorMsg == null ? "" : errorMsg);
        try {
            auditService.append(SHARD_ID, event);
        } catch (Exception e) {
            log.error("llm audit append failed: operateType={}, subjectId={}, err={}",
                    operateType, subjectId, e.getMessage());
        }
    }
}
