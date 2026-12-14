package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.authz.entity.PolicyEntity;
import com.dubhehub.agentgateway.authz.mapper.AuthzPolicyMapper;
import org.springframework.stereotype.Service;

/**
 * 策略管理（tasks 3.4）：RBAC + scope 策略 CRUD；
 * 任何变更（创建/更新/吊销）都递增配置版本并发布 PolicyChangedEvent。
 */
@Service
public class PolicyAdminService {

    private final AuthzPolicyMapper policyMapper;
    private final PolicyVersionService versionService;

    public PolicyAdminService(AuthzPolicyMapper policyMapper,
                              PolicyVersionService versionService) {
        this.policyMapper = policyMapper;
        this.versionService = versionService;
    }

    public long createPolicy(PolicyEntity entity) {
        validate(entity);
        policyMapper.insert(entity);
        return versionService.bumpAndPublish(entity.getSubjectId());
    }

    public long updatePolicy(PolicyEntity entity) {
        if (entity.getId() == null) {
            throw new IllegalArgumentException("id 必填");
        }
        validate(entity);
        int updated = policyMapper.updateById(entity);
        if (updated == 0) {
            throw new IllegalArgumentException("策略不存在: " + entity.getId());
        }
        return versionService.bumpAndPublish(entity.getSubjectId());
    }

    public long revokePolicy(long id) {
        int updated = policyMapper.softDeleteById(id);
        if (updated == 0) {
            throw new IllegalArgumentException("策略不存在或已吊销: " + id);
        }
        return versionService.bumpAndPublish(null);
    }

    public long currentVersion() {
        return versionService.currentVersion();
    }

    /** scope_pattern 合法性：三段 {domain}:{resource}:{action}，仅 resource 段允许 *。 */
    private void validate(PolicyEntity entity) {
        if (entity.getSubjectId() == null || entity.getSubjectId().isBlank()
                || entity.getMcpId() == null || entity.getMcpId().isBlank()
                || entity.getToolName() == null || entity.getToolName().isBlank()
                || entity.getScopePattern() == null
                || entity.getScopePattern().isBlank()) {
            throw new IllegalArgumentException(
                    "subjectId/mcpId/toolName/scopePattern 必填");
        }
        String[] parts = entity.getScopePattern().split(":", -1);
        if (parts.length != 3 || parts[0].isBlank() || parts[2].isBlank()
                || "*".equals(parts[0]) || "*".equals(parts[2])) {
            throw new IllegalArgumentException(
                    "scope_pattern 必须为 {domain}:{resource}:{action} 三段，"
                    + "仅 resource 段允许 *: " + entity.getScopePattern());
        }
        if (entity.getSubjectType() == null || entity.getSubjectType().isBlank()) {
            entity.setSubjectType("agent");
        }
    }
}
