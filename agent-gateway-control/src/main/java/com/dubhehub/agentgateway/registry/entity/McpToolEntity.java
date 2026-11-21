package com.dubhehub.agentgateway.registry.entity;

/** t_mcp_tool 工具元数据（方案 §10.3）。 */
public class McpToolEntity {

    private Long id;
    private String mcpId;
    private String toolName;
    private String inputSchema;
    private String outputSchema;
    private Integer readWriteTag;
    private String requiredScopes;
    private String ownerParam;
    private Long desensitizeStrategyId;
    private String sensitiveFields;
    private Integer status;
    /** 风险等级（V1 既有列）：1=普通查询（L1 本地判定），2=高危写（L2 在线裁决） */
    private Integer riskLevel;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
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

    public String getInputSchema() {
        return inputSchema;
    }

    public void setInputSchema(String inputSchema) {
        this.inputSchema = inputSchema;
    }

    public String getOutputSchema() {
        return outputSchema;
    }

    public void setOutputSchema(String outputSchema) {
        this.outputSchema = outputSchema;
    }

    public Integer getReadWriteTag() {
        return readWriteTag;
    }

    public void setReadWriteTag(Integer readWriteTag) {
        this.readWriteTag = readWriteTag;
    }

    public String getRequiredScopes() {
        return requiredScopes;
    }

    public void setRequiredScopes(String requiredScopes) {
        this.requiredScopes = requiredScopes;
    }

    public String getOwnerParam() {
        return ownerParam;
    }

    public void setOwnerParam(String ownerParam) {
        this.ownerParam = ownerParam;
    }

    public Long getDesensitizeStrategyId() {
        return desensitizeStrategyId;
    }

    public void setDesensitizeStrategyId(Long desensitizeStrategyId) {
        this.desensitizeStrategyId = desensitizeStrategyId;
    }

    public String getSensitiveFields() {
        return sensitiveFields;
    }

    public void setSensitiveFields(String sensitiveFields) {
        this.sensitiveFields = sensitiveFields;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public Integer getRiskLevel() {
        return riskLevel;
    }

    public void setRiskLevel(Integer riskLevel) {
        this.riskLevel = riskLevel;
    }
}
