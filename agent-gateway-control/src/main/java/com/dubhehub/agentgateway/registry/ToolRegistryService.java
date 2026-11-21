package com.dubhehub.agentgateway.registry;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import com.dubhehub.agentgateway.registry.mapper.ToolMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * 工具注册服务：先校验（registry-S1/S2）后入库，校验失败零写入；
 * 注册成功后发布 ToolRegistryChangedEvent（unify-gateway G2：触发网关策略同步）。
 */
@Service
public class ToolRegistryService {

    private final ToolMetadataValidator validator;
    private final ToolMapper toolMapper;
    private final ApplicationEventPublisher eventPublisher;

    public ToolRegistryService(ToolMetadataValidator validator, ToolMapper toolMapper,
                               ApplicationEventPublisher eventPublisher) {
        this.validator = validator;
        this.toolMapper = toolMapper;
        this.eventPublisher = eventPublisher;
    }

    /** 注册（幂等）：非法元数据抛 IllegalArgumentException，不产生任何写入。 */
    public McpToolEntity registerTool(McpToolEntity entity) {
        if (entity == null || entity.getMcpId() == null || entity.getToolName() == null) {
            throw new IllegalArgumentException("mcpId 与 toolName 必填");
        }
        validator.validateRequiredScopes(entity.getRequiredScopes());
        validator.validateOwnerParam(entity.getOwnerParam(), entity.getInputSchema());
        // 风险等级默认 L1（普通查询）；高危写须显式声明 riskLevel=2
        if (entity.getRiskLevel() == null) {
            entity.setRiskLevel(1);
        }
        toolMapper.upsert(entity);
        eventPublisher.publishEvent(new ToolRegistryChangedEvent(entity.getMcpId()));
        return entity;
    }
}
