package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.authz.entity.PolicyEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 策略管理 API（内网管理侧；变更即递增版本并触发失效事件）。 */
@RestController
@RequestMapping("/internal/authz/policy")
public class PolicyAdminController {

    private final PolicyAdminService service;

    public PolicyAdminController(PolicyAdminService service) {
        this.service = service;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody PolicyEntity entity) {
        long version = service.createPolicy(entity);
        return Map.of("id", entity.getId(), "version", version);
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable long id,
                                      @RequestBody PolicyEntity entity) {
        entity.setId(id);
        long version = service.updatePolicy(entity);
        return Map.of("id", id, "version", version);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> revoke(@PathVariable long id) {
        long version = service.revokePolicy(id);
        return Map.of("id", id, "version", version);
    }

    @GetMapping("/version")
    public Map<String, Object> version() {
        return Map.of("version", service.currentVersion());
    }
}
