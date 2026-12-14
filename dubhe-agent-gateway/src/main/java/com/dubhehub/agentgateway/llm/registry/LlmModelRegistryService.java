package com.dubhehub.agentgateway.llm.registry;

import com.dubhehub.agentgateway.llm.policy.LlmPolicySyncService;
import com.dubhehub.agentgateway.llm.registry.entity.LlmCandidateEntity;
import com.dubhehub.agentgateway.llm.registry.entity.LlmModelEntity;
import com.dubhehub.agentgateway.llm.registry.mapper.LlmCandidateMapper;
import com.dubhehub.agentgateway.llm.registry.mapper.LlmModelMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 模型注册表与候选链管理。
 *
 * <p>治理维度是<b>业务语义别名 model_code</b>：厂商模型下线/改名只改别名映射，
 * 业务侧零改动零发版（对应方案 D3）。
 */
@Service
public class LlmModelRegistryService {

    private static final Logger log = LoggerFactory.getLogger(LlmModelRegistryService.class);

    /** 已知能力位（契约 llm-policy.json candidates[].capabilities）。 */
    public static final Set<String> KNOWN_CAPABILITIES = Set.of(
            "function_calling", "json_schema", "streaming", "vision");

    private final LlmModelMapper modelMapper;
    private final LlmCandidateMapper candidateMapper;
    private final LlmPolicySyncService syncService;
    private final ObjectMapper mapper;

    public LlmModelRegistryService(LlmModelMapper modelMapper,
                                   LlmCandidateMapper candidateMapper,
                                   LlmPolicySyncService syncService,
                                   ObjectMapper mapper) {
        this.modelMapper = modelMapper;
        this.candidateMapper = candidateMapper;
        this.syncService = syncService;
        this.mapper = mapper;
    }

    public LlmModelEntity register(LlmModelEntity model) {
        validateModel(model);
        if (modelMapper.selectByCode(model.getModelCode()) != null) {
            throw new IllegalArgumentException(
                    "model_code 已存在: " + model.getModelCode());
        }
        modelMapper.insert(model);
        log.info("llm model registered: modelCode={}, provider={}",
                model.getModelCode(), model.getProvider());
        syncService.sync(model.getModelCode());
        return model;
    }

    public LlmModelEntity update(long id, LlmModelEntity patch) {
        LlmModelEntity current = modelMapper.selectByCode(
                patch.getModelCode() == null ? null : patch.getModelCode());
        if (current == null) {
            throw new IllegalArgumentException("模型不存在: " + id);
        }
        if (patch.getProvider() != null) { current.setProvider(patch.getProvider()); }
        if (patch.getUpstreamModel() != null) { current.setUpstreamModel(patch.getUpstreamModel()); }
        if (patch.getBaseUrl() != null) { current.setBaseUrl(patch.getBaseUrl()); }
        if (patch.getCredentialId() != null) { current.setCredentialId(patch.getCredentialId()); }
        if (patch.getCapabilities() != null) { current.setCapabilities(patch.getCapabilities()); }
        if (patch.getContextWindow() != null) { current.setContextWindow(patch.getContextWindow()); }
        if (patch.getFallbackAllowed() != null) { current.setFallbackAllowed(patch.getFallbackAllowed()); }
        if (patch.getMinQualityTier() != null) { current.setMinQualityTier(patch.getMinQualityTier()); }
        validateModel(current);
        modelMapper.updateById(current);
        syncService.sync(current.getModelCode());
        return current;
    }

    public void delete(long id) {
        LlmModelEntity model = findById(id);
        modelMapper.softDeleteById(id);
        candidateMapper.softDeleteByModelCode(model.getModelCode());
        log.info("llm model deleted: modelCode={}", model.getModelCode());
    }

    public LlmModelEntity findById(long id) {
        for (LlmModelEntity m : modelMapper.listActive()) {
            if (m.getId() != null && m.getId() == id) {
                return m;
            }
        }
        throw new IllegalArgumentException("模型不存在: " + id);
    }

    public List<LlmModelEntity> listModels() {
        return modelMapper.listActive();
    }

    public LlmCandidateEntity addCandidate(LlmCandidateEntity candidate) {
        validateCandidate(candidate);
        if (modelMapper.selectByCode(candidate.getModelCode()) == null) {
            throw new IllegalArgumentException(
                    "model_code 未注册: " + candidate.getModelCode());
        }
        candidateMapper.insert(candidate);
        syncService.sync(candidate.getModelCode());
        return candidate;
    }

    public List<LlmCandidateEntity> listCandidates(String modelCode) {
        return candidateMapper.listActive(modelCode);
    }

    /** 校验模型注册：必填项 + 能力位合法性 + 降级许可语义。 */
    private void validateModel(LlmModelEntity model) {
        require(model.getModelCode(), "model_code 必填");
        require(model.getProvider(), "provider 必填");
        require(model.getUpstreamModel(), "upstream_model 必填");
        require(model.getBaseUrl(), "base_url 必填");
        require(model.getCredentialId(), "credential_id 必填");
        if (model.getCapabilities() != null && !model.getCapabilities().isBlank()) {
            List<String> caps = parseCapabilities(model.getCapabilities());
            for (String cap : caps) {
                if (!KNOWN_CAPABILITIES.contains(cap)) {
                    throw new IllegalArgumentException(
                            "未知能力位 '" + cap + "'，合法值: " + KNOWN_CAPABILITIES);
                }
            }
            // 规范化：去重 + 保持声明序
            model.setCapabilities(writeCapabilities(caps));
        }
    }

    /** 校验候选：必填项 + 超时合法性。 */
    private void validateCandidate(LlmCandidateEntity candidate) {
        require(candidate.getModelCode(), "model_code 必填");
        require(candidate.getProvider(), "provider 必填");
        require(candidate.getUpstreamModel(), "upstream_model 必填");
        require(candidate.getBaseUrl(), "base_url 必填");
        require(candidate.getCredentialId(), "credential_id 必填");
        if (candidate.getTimeoutMs() != null && candidate.getTimeoutMs() <= 0) {
            throw new IllegalArgumentException("timeout_ms 必须为正");
        }
    }

    private void require(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
    }

    private List<String> parseCapabilities(String raw) {
        try {
            var node = mapper.readTree(raw);
            if (!node.isArray()) {
                throw new IllegalArgumentException("capabilities 必须是 JSON 数组");
            }
            List<String> out = new ArrayList<>();
            node.forEach(item -> out.add(item.asText()));
            return out;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("capabilities 解析失败: " + raw);
        }
    }

    private String writeCapabilities(List<String> caps) {
        try {
            return mapper.writeValueAsString(caps);
        } catch (Exception e) {
            throw new IllegalArgumentException("capabilities 序列化失败");
        }
    }
}
