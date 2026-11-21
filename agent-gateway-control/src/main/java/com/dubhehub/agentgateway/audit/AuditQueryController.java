package com.dubhehub.agentgateway.audit;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 审计只读接口（tasks 4.6）：仅 GET——检索 + 链校验告警；
 * 刻意不提供任何删除/修改端点（audit-S4 审计不可删除）。
 */
@RestController
@RequestMapping("/internal/audit")
public class AuditQueryController {

    private final AuditService auditService;
    private final AuditChainVerifier verifier;

    public AuditQueryController(AuditService auditService,
                                AuditChainVerifier verifier) {
        this.auditService = auditService;
        this.verifier = verifier;
    }

    @GetMapping
    public List<Map<String, Object>> byTraceId(
            @RequestParam String traceId) {
        return auditService.byTraceId(traceId);
    }

    @GetMapping("/verify")
    public AuditChainVerifier.ChainResult verify(@RequestParam String shardId) {
        return verifier.verify(shardId);
    }
}
