package com.dubhehub.agentgateway.audit;

/**
 * 审计事件（audit-S1 字段完整）：数据面埋点调用本模型落 t_audit_log；
 * 只含元数据与结果状态，禁止携带凭证明文与用户隐私明文（audit 内容安全）。
 */
public record AuditEvent(
        String traceId,
        String subjectType,
        String subjectId,
        String agentId,
        String mcpId,
        String toolName,
        String resourceId,
        String operateType,
        int result,
        String errorMsg) {
}
