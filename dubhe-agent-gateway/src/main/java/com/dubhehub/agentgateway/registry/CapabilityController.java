package com.dubhehub.agentgateway.registry;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 能力集市查询（specs agent-gateway/registry）：
 * GET /internal/capability/list?agentId= 仅返回 RBAC 授权工具及权限元数据。
 */
@RestController
@RequestMapping("/internal/capability")
public class CapabilityController {

    private final CapabilityService capabilityService;

    public CapabilityController(CapabilityService capabilityService) {
        this.capabilityService = capabilityService;
    }

    @GetMapping("/list")
    public ResponseEntity<Map<String, Object>> list(@RequestParam String agentId) {
        List<McpToolEntity> tools = capabilityService.listAuthorizedTools(agentId);
        List<Map<String, Object>> items = tools.stream()
                .map(t -> Map.<String, Object>of(
                        "mcpId", t.getMcpId(),
                        "toolName", t.getToolName(),
                        "inputSchema", t.getInputSchema(),
                        "requiredScopes", t.getRequiredScopes() == null
                                ? List.of() : List.of(t.getRequiredScopes().split(",")),
                        "ownerParam", t.getOwnerParam() == null ? "" : t.getOwnerParam(),
                        "sensitiveFields", t.getSensitiveFields() == null
                                ? List.of() : List.of(t.getSensitiveFields().split(",")),
                        "readWriteTag", t.getReadWriteTag() == null ? 0 : t.getReadWriteTag()))
                .toList();
        return ResponseEntity.ok(Map.of(
                "agentId", agentId,
                "tools", items));
    }
}
