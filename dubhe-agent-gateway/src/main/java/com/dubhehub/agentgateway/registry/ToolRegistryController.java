package com.dubhehub.agentgateway.registry;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 工具注册接口（仅内网，外网隔离过滤器于组 5 落地）。 */
@RestController
@RequestMapping("/internal/tool")
public class ToolRegistryController {

    private final ToolRegistryService registryService;

    public ToolRegistryController(ToolRegistryService registryService) {
        this.registryService = registryService;
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(
            @RequestBody McpToolEntity entity) {
        try {
            McpToolEntity saved = registryService.registerTool(entity);
            return ResponseEntity.ok(Map.of(
                    "ok", true,
                    "toolId", saved.getId() == null ? -1 : saved.getId(),
                    "mcpId", saved.getMcpId(),
                    "toolName", saved.getToolName()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false,
                    "error", e.getMessage()));
        }
    }
}
