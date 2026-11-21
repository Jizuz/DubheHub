package com.dubhehub.agentgateway.flow;

import com.dubhehub.agentgateway.flow.entity.FlowRuleEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 流量策略管理 API（tasks 5.2；变更即递增版本并推送 flow-rules 配置）。 */
@RestController
@RequestMapping("/internal/flow/rules")
public class FlowRuleAdminController {

    private final FlowRuleAdminService service;

    public FlowRuleAdminController(FlowRuleAdminService service) {
        this.service = service;
    }

    @GetMapping
    public List<FlowRuleEntity> list() {
        return service.listActive();
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @RequestBody FlowRuleEntity entity) {
        try {
            long version = service.createRule(entity);
            return ResponseEntity.ok(Map.of(
                    "id", entity.getId(), "version", version));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", ex.getMessage()));
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(
            @PathVariable long id, @RequestBody FlowRuleEntity patch) {
        try {
            long version = service.updateRule(id, patch);
            return ResponseEntity.ok(Map.of("id", id, "version", version));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", ex.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable long id) {
        try {
            long version = service.deleteRule(id);
            return ResponseEntity.ok(Map.of("id", id, "version", version));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", ex.getMessage()));
        }
    }
}
