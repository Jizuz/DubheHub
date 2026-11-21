package com.dubhehub.agentgateway.audit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 数据面审计上报通道（tasks 11.4，audit-S1）：网关在 log 阶段批量上报
 * 审计事件，按 shardId 分片落库（链式 hash 由 AuditService 保证）。
 * 刻意不提供更新/删除端点（audit-S4 审计不可删除）。
 */
@RestController
@RequestMapping("/internal/audit")
public class AuditIngestController {

    private final AuditService auditService;

    public AuditIngestController(AuditService auditService) {
        this.auditService = auditService;
    }

    /** 上报报文：事件字段与 AuditEvent 一一对应（下划线命名）。 */
    public record IngestEvent(
            String trace_id,
            String subject_type,
            String subject_id,
            String agent_id,
            String mcp_id,
            String tool_name,
            String resource_id,
            String operate_type,
            int result,
            String error_msg) {
    }

    public record IngestRequest(String shardId, List<IngestEvent> events) {
    }

    @PostMapping("/ingest")
    public Map<String, Object> ingest(@RequestBody IngestRequest request) {
        if (request == null || request.shardId() == null
                || request.shardId().isBlank()) {
            throw new IllegalArgumentException("shardId required");
        }
        List<IngestEvent> events = request.events() == null
                ? List.of() : request.events();
        for (IngestEvent ev : events) {
            auditService.append(request.shardId(), new AuditEvent(
                    ev.trace_id(), ev.subject_type(), ev.subject_id(),
                    ev.agent_id(), ev.mcp_id(), ev.tool_name(),
                    ev.resource_id(), ev.operate_type(), ev.result(),
                    ev.error_msg()));
        }
        return Map.of("ok", true, "accepted", events.size());
    }
}
