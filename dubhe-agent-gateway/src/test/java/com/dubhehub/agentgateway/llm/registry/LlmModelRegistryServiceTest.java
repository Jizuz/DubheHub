package com.dubhehub.agentgateway.llm.registry;

import com.dubhehub.agentgateway.llm.policy.LlmPolicySyncService;
import com.dubhehub.agentgateway.llm.registry.entity.LlmCandidateEntity;
import com.dubhehub.agentgateway.llm.registry.entity.LlmModelEntity;
import com.dubhehub.agentgateway.llm.registry.mapper.LlmCandidateMapper;
import com.dubhehub.agentgateway.llm.registry.mapper.LlmModelMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * 模型注册表校验规则测试。
 *
 * <p>校验是安全边界：能力位写错会让数据面把带 tools 的请求路由到不支持
 * function_calling 的模型（静默产出不可解析结果）；降级许可写错会让临床
 * 结论类输出被静默降级到低档位模型。
 */
class LlmModelRegistryServiceTest {

    private LlmModelMapper modelMapper;
    private LlmCandidateMapper candidateMapper;
    private LlmModelRegistryService service;

    @BeforeEach
    void setUp() {
        modelMapper = Mockito.mock(LlmModelMapper.class);
        candidateMapper = Mockito.mock(LlmCandidateMapper.class);
        LlmPolicySyncService sync = Mockito.mock(LlmPolicySyncService.class);
        service = new LlmModelRegistryService(modelMapper, candidateMapper,
                sync, new ObjectMapper());
    }

    private static LlmModelEntity model() {
        LlmModelEntity m = new LlmModelEntity();
        m.setModelCode("med-compose");
        m.setProvider("dashscope");
        m.setUpstreamModel("qwen3.8-flash");
        m.setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        m.setCredentialId("cred-dashscope");
        m.setCapabilities("[\"function_calling\",\"streaming\"]");
        return m;
    }

    @Test
    void registerAcceptsValidModel() {
        when(modelMapper.selectByCode("med-compose")).thenReturn(null);
        LlmModelEntity saved = service.register(model());
        assertEquals("med-compose", saved.getModelCode());
        Mockito.verify(modelMapper).insert(ArgumentMatchers.any());
    }

    @Test
    void registerRejectsDuplicateModelCode() {
        when(modelMapper.selectByCode("med-compose")).thenReturn(model());
        assertThrows(IllegalArgumentException.class, () -> service.register(model()));
    }

    @Test
    void registerRejectsBlankRequiredFields() {
        LlmModelEntity m = model();
        m.setCredentialId("  ");
        assertThrows(IllegalArgumentException.class, () -> service.register(m));

        LlmModelEntity m2 = model();
        m2.setProvider(null);
        assertThrows(IllegalArgumentException.class, () -> service.register(m2));
    }

    @Test
    void registerRejectsUnknownCapability() {
        LlmModelEntity m = model();
        m.setCapabilities("[\"telepathy\"]");
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class, () -> service.register(m));
        assertTrue(ex.getMessage().contains("telepathy"),
                "错误信息须点名未知能力位: " + ex.getMessage());
    }

    @Test
    void registerAcceptsKnownCapabilities() {
        when(modelMapper.selectByCode("med-compose")).thenReturn(null);
        LlmModelEntity m = model();
        m.setCapabilities("[\"function_calling\",\"json_schema\",\"streaming\",\"vision\"]");
        assertEquals(m.getModelCode(), service.register(m).getModelCode());
    }

    @Test
    void registerRejectsNonArrayCapabilities() {
        LlmModelEntity m = model();
        m.setCapabilities("{\"function_calling\":true}");
        assertThrows(IllegalArgumentException.class, () -> service.register(m));
    }

    @Test
    void addCandidateRejectsUnregisteredModel() {
        when(modelMapper.selectByCode("med-compose")).thenReturn(null);
        LlmCandidateEntity c = new LlmCandidateEntity();
        c.setModelCode("med-compose");
        c.setProvider("dashscope");
        c.setUpstreamModel("qwen3.8-flash");
        c.setBaseUrl("https://x.invalid/v1");
        c.setCredentialId("cred-x");
        assertThrows(IllegalArgumentException.class, () -> service.addCandidate(c));
    }

    @Test
    void addCandidateRejectsNonPositiveTimeout() {
        when(modelMapper.selectByCode("med-compose")).thenReturn(model());
        LlmCandidateEntity c = new LlmCandidateEntity();
        c.setModelCode("med-compose");
        c.setProvider("zhipu");
        c.setUpstreamModel("glm-4-flash");
        c.setBaseUrl("https://x.invalid/v1");
        c.setCredentialId("cred-x");
        c.setTimeoutMs(0);
        assertThrows(IllegalArgumentException.class, () -> service.addCandidate(c));
    }

    @Test
    void listCandidatesReturnsActiveChain() {
        when(candidateMapper.listActive("med-compose"))
                .thenReturn(List.of(new LlmCandidateEntity()));
        assertEquals(1, service.listCandidates("med-compose").size());
    }
}
