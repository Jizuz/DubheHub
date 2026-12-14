package com.dubhehub.agentgateway.llm.registry.entity;

/** t_llm_model 模型注册实体（业务语义别名 → 厂商实现）。 */
public class LlmModelEntity {

    private Long id;
    private String modelCode;
    private String provider;
    private String upstreamModel;
    private String baseUrl;
    private String credentialId;
    /** 能力位 JSON 数组字符串：["function_calling","streaming"]。 */
    private String capabilities;
    private Integer contextWindow;
    private Integer fallbackAllowed;
    private String minQualityTier;
    private Integer status;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getModelCode() { return modelCode; }
    public void setModelCode(String modelCode) { this.modelCode = modelCode; }
    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getUpstreamModel() { return upstreamModel; }
    public void setUpstreamModel(String upstreamModel) { this.upstreamModel = upstreamModel; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getCredentialId() { return credentialId; }
    public void setCredentialId(String credentialId) { this.credentialId = credentialId; }
    public String getCapabilities() { return capabilities; }
    public void setCapabilities(String capabilities) { this.capabilities = capabilities; }
    public Integer getContextWindow() { return contextWindow; }
    public void setContextWindow(Integer contextWindow) { this.contextWindow = contextWindow; }
    public Integer getFallbackAllowed() { return fallbackAllowed; }
    public void setFallbackAllowed(Integer fallbackAllowed) { this.fallbackAllowed = fallbackAllowed; }
    public String getMinQualityTier() { return minQualityTier; }
    public void setMinQualityTier(String minQualityTier) { this.minQualityTier = minQualityTier; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }
}
