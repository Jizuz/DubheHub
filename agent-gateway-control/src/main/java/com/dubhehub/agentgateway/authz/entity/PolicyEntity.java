package com.dubhehub.agentgateway.authz.entity;

import java.time.LocalDateTime;

/** t_authz_policy 策略实体（RBAC 工具授权 + scope 数据权限模式）。 */
public class PolicyEntity {

    private Long id;
    private String subjectType;
    private String subjectId;
    private String mcpId;
    private String toolName;
    private String scopePattern;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private Integer status;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getSubjectType() {
        return subjectType;
    }

    public void setSubjectType(String subjectType) {
        this.subjectType = subjectType;
    }

    public String getSubjectId() {
        return subjectId;
    }

    public void setSubjectId(String subjectId) {
        this.subjectId = subjectId;
    }

    public String getMcpId() {
        return mcpId;
    }

    public void setMcpId(String mcpId) {
        this.mcpId = mcpId;
    }

    public String getToolName() {
        return toolName;
    }

    public void setToolName(String toolName) {
        this.toolName = toolName;
    }

    public String getScopePattern() {
        return scopePattern;
    }

    public void setScopePattern(String scopePattern) {
        this.scopePattern = scopePattern;
    }

    public LocalDateTime getStartTime() {
        return startTime;
    }

    public void setStartTime(LocalDateTime startTime) {
        this.startTime = startTime;
    }

    public LocalDateTime getEndTime() {
        return endTime;
    }

    public void setEndTime(LocalDateTime endTime) {
        this.endTime = endTime;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }
}
