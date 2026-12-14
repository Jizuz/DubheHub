package com.dubhehub.agentgateway.llm.usage.entity;

/** t_llm_usage 用量账本实体（成本归因明细；request_id 幂等键）。 */
public class LlmUsageEntity {

    private Long id;
    private String requestId;
    private String uid;
    private String modelCode;
    private String provider;
    private String upstreamModel;
    private Long promptTokens;
    private Long completionTokens;
    private Long cachedTokens;
    private java.math.BigDecimal costAmount;
    private Integer latencyMs;
    private Integer httpStatus;
    private Integer attemptCount;
    private String fallbackFrom;
    private Integer cacheHit;
    private String errorKind;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public String getUid() { return uid; }
    public void setUid(String uid) { this.uid = uid; }
    public String getModelCode() { return modelCode; }
    public void setModelCode(String modelCode) { this.modelCode = modelCode; }
    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getUpstreamModel() { return upstreamModel; }
    public void setUpstreamModel(String upstreamModel) { this.upstreamModel = upstreamModel; }
    public Long getPromptTokens() { return promptTokens; }
    public void setPromptTokens(Long promptTokens) { this.promptTokens = promptTokens; }
    public Long getCompletionTokens() { return completionTokens; }
    public void setCompletionTokens(Long completionTokens) { this.completionTokens = completionTokens; }
    public Long getCachedTokens() { return cachedTokens; }
    public void setCachedTokens(Long cachedTokens) { this.cachedTokens = cachedTokens; }
    public java.math.BigDecimal getCostAmount() { return costAmount; }
    public void setCostAmount(java.math.BigDecimal costAmount) { this.costAmount = costAmount; }
    public Integer getLatencyMs() { return latencyMs; }
    public void setLatencyMs(Integer latencyMs) { this.latencyMs = latencyMs; }
    public Integer getHttpStatus() { return httpStatus; }
    public void setHttpStatus(Integer httpStatus) { this.httpStatus = httpStatus; }
    public Integer getAttemptCount() { return attemptCount; }
    public void setAttemptCount(Integer attemptCount) { this.attemptCount = attemptCount; }
    public String getFallbackFrom() { return fallbackFrom; }
    public void setFallbackFrom(String fallbackFrom) { this.fallbackFrom = fallbackFrom; }
    public Integer getCacheHit() { return cacheHit; }
    public void setCacheHit(Integer cacheHit) { this.cacheHit = cacheHit; }
    public String getErrorKind() { return errorKind; }
    public void setErrorKind(String errorKind) { this.errorKind = errorKind; }
}
