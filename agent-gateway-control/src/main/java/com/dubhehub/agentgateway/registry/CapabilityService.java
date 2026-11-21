package com.dubhehub.agentgateway.registry;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import com.dubhehub.agentgateway.registry.mapper.CapabilityMapper;
import org.springframework.stereotype.Service;

import java.util.List;

/** 能力集市查询服务：仅返回该 Agent 被授权（RBAC 通过）的可用工具。 */
@Service
public class CapabilityService {

    private final CapabilityMapper capabilityMapper;

    public CapabilityService(CapabilityMapper capabilityMapper) {
        this.capabilityMapper = capabilityMapper;
    }

    public List<McpToolEntity> listAuthorizedTools(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId 必填");
        }
        return capabilityMapper.listAuthorizedTools(agentId);
    }
}
