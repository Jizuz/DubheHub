package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.authz.mapper.AuthzPolicyMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * L2 在线裁决（authz-S4/S5 裁决侧）：
 * RBAC（授权策略行存在）先行，再逐条校验 expectedScopes 命中策略 pattern；
 * 拒绝以 pass=false 表达并带 reason；通过返回 decisionId 供审计关联。
 */
@Service
public class AuthzCheckService {

    private static final Logger log =
            LoggerFactory.getLogger(AuthzCheckService.class);

    private final AuthzPolicyMapper policyMapper;

    public AuthzCheckService(AuthzPolicyMapper policyMapper) {
        this.policyMapper = policyMapper;
    }

    public AuthzCheckResponse check(AuthzCheckRequest request) {
        List<Map<String, Object>> policies = policyMapper.findActivePatterns(
                request.agentId(), request.mcpId(), request.toolName());
        if (policies.isEmpty()) {
            log.info("authz denied RBAC: agentId={}, toolName={}",
                    request.agentId(), request.toolName());
            return deny(request, "RBAC_DENIED: tool not granted");
        }
        List<String> patterns = policies.stream()
                .map(p -> String.valueOf(p.get("scope_pattern")))
                .toList();
        for (String expected : request.expectedScopes()) {
            if (!ScopeMatcher.anyMatch(patterns, expected)) {
                log.info("authz denied scope: expectedScope={}, patterns={}",
                        expected, patterns);
                return deny(request, "SCOPE_MISMATCH: " + expected);
            }
        }
        String decisionId = UUID.randomUUID().toString();
        log.info("authz passed: decisionId={}, agentId={}, toolName={}, traceId={}",
                decisionId, request.agentId(), request.toolName(),
                request.traceId());
        return new AuthzCheckResponse(true, decisionId, null, request.traceId());
    }

    private AuthzCheckResponse deny(AuthzCheckRequest request, String reason) {
        return new AuthzCheckResponse(false, null, reason, request.traceId());
    }
}
