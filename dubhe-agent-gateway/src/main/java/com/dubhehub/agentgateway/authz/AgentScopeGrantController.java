package com.dubhehub.agentgateway.authz;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 级 scope 授权管理接口（内网；受 InternalAccessFilter 的 IP 白名单 + 内部令牌约束）。
 *
 * <p>登记 / 撤销都是幂等的：重复登记命中同一行，重复撤销不报错。
 */
@RestController
@RequestMapping("/internal/agent/scopes")
public class AgentScopeGrantController {

    private final AgentScopeGrantService service;

    public AgentScopeGrantController(AgentScopeGrantService service) {
        this.service = service;
    }

    /** 登记请求。 */
    public record GrantRequest(String agentId, String scopePattern, String remark, String creator) {
    }

    /**
     * 登记授权。
     */
    @PostMapping
    public Map<String, Object> grant(@RequestBody GrantRequest request) {
        long id = service.grant(request.agentId(), request.scopePattern(),
                request.remark(), request.creator());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("id", id);
        body.put("agentId", request.agentId());
        body.put("scopePattern", request.scopePattern());
        return body;
    }

    /**
     * 撤销授权（幂等）。
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> revoke(@PathVariable("id") long id) {
        boolean revoked = service.revoke(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("id", id);
        body.put("revoked", revoked);
        return body;
    }

    /**
     * 查询某 agent 的授权行。
     */
    @GetMapping
    public Map<String, Object> list(@RequestParam(value = "agentId", required = false) String agentId) {
        List<Map<String, Object>> items = service.list(agentId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("items", items);
        return body;
    }
}
