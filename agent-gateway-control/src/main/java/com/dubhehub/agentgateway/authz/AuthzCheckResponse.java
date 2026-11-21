package com.dubhehub.agentgateway.authz;

/** L2 裁决响应：pass=false 表达拒绝（HTTP 恒 200）；decisionId 供审计关联。 */
public record AuthzCheckResponse(
        boolean pass,
        String decisionId,
        String reason,
        String traceId) {
}
