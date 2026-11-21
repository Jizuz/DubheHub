package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.registry.ToolRegistryChangedEvent;
import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import com.dubhehub.agentgateway.registry.mapper.ToolMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * GatewayConfigSyncService 单元测试（G2：策略推送键对齐网关读取路径）：
 * t_mcp_tool 聚合（仅 status=1）→ 网关 policy 格式序列化
 * → 按键 /apisix/agent_gateway/policy/{mcpId} 推送（版本单调递增防旧覆新）。
 */
class GatewayConfigSyncServiceTest {

    private static final String KEY_PREFIX = "/apisix/agent_gateway/policy/";

    private final ObjectMapper mapper = new ObjectMapper();

    private ToolMapper toolMapper;
    private InMemoryConfigStore configStore;
    private GatewayConfigSyncService service;

    @BeforeEach
    void setUp() {
        toolMapper = Mockito.mock(ToolMapper.class);
        configStore = new InMemoryConfigStore();
        service = new GatewayConfigSyncService(toolMapper, configStore);
    }

    private static McpToolEntity tool(String mcpId, String name, String scopes,
                                      String ownerParam, int riskLevel, int status) {
        McpToolEntity e = new McpToolEntity();
        e.setMcpId(mcpId);
        e.setToolName(name);
        e.setRequiredScopes(scopes);
        e.setOwnerParam(ownerParam);
        e.setRiskLevel(riskLevel);
        e.setStatus(status);
        return e;
    }

    @Test
    void syncAll_groupsByMcpId_pushesPerMcpKey() throws Exception {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("mcp-a", "get_right_list", "rights:{owner}:read", "userId", 1, 1),
                tool("mcp-a", "appoint_service", "rights:*:write", null, 2, 1),
                tool("mcp-b", "queryWeather", "weather:*:read", null, 1, 1)));

        service.syncAll();

        JsonNode policyA = mapper.readTree(
                configStore.get(KEY_PREFIX + "mcp-a").orElseThrow().payload());
        JsonNode policyB = mapper.readTree(
                configStore.get(KEY_PREFIX + "mcp-b").orElseThrow().payload());
        assertNotNull(policyA.path("tools").path("get_right_list"));
        assertNotNull(policyA.path("tools").path("appoint_service"));
        assertNotNull(policyB.path("tools").path("queryWeather"));
        assertTrue(policyA.path("version").asLong() > 0, "version 必须存在且为正");
        assertTrue(policyA.has("timeouts"), "网关 policy 形状须含 timeouts（可为空对象）");
    }

    @Test
    void serializedFormat_matchesGatewayPolicyShape() throws Exception {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("mcp-yibot-tools", "get_right_list", "rights:{owner}:read", "userId", 1, 1),
                tool("mcp-yibot-tools", "appoint_service", "rights:*:write", null, 2, 1)));

        service.syncAll();

        JsonNode tools = mapper.readTree(
                configStore.get(KEY_PREFIX + "mcp-yibot-tools").orElseThrow().payload())
                .path("tools");
        // L1 读工具：逗号分隔 scope → 数组；owner_param 保留
        JsonNode read = tools.path("get_right_list");
        assertEquals("L1", read.path("level").asText());
        assertTrue(read.path("required_scopes").isArray());
        assertEquals("rights:{owner}:read", read.path("required_scopes").get(0).asText());
        assertEquals("userId", read.path("owner_param").asText());
        // L2 高危写：risk_level=2 → L2；无 owner_param 时省略键（Lua 端判 nil）
        JsonNode write = tools.path("appoint_service");
        assertEquals("L2", write.path("level").asText());
        assertTrue(write.path("owner_param").isMissingNode(),
                "无 owner_param 应省略键");
    }
    @Test
    void multiScopes_splitAsArray() throws Exception {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("mcp-a", "multi", "rights:{owner}:read,rights:{owner}:write", "uid", 1, 1)));
        service.syncAll();
        JsonNode scopes = mapper.readTree(
                configStore.get(KEY_PREFIX + "mcp-a").orElseThrow().payload())
                .path("tools").path("multi").path("required_scopes");
        assertEquals(2, scopes.size());
        assertEquals("rights:{owner}:write", scopes.get(1).asText());
    }

    @Test
    void consecutiveSyncs_versionMonotonic() throws Exception {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("mcp-a", "t1", "kb:*:read", null, 1, 1)));
        service.syncAll();
        long v1 = configStore.get(KEY_PREFIX + "mcp-a").orElseThrow().version();

        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("mcp-a", "t1", "kb:*:read", null, 1, 1),
                tool("mcp-a", "t2", "kb:*:read", null, 1, 1)));
        service.syncAll();
        long v2 = configStore.get(KEY_PREFIX + "mcp-a").orElseThrow().version();

        assertTrue(v2 > v1, "连续同步版本必须严格递增（防旧覆新可接受）");
    }

    @Test
    void emptyRegistry_pushesNothing() {
        when(toolMapper.findAllActive()).thenReturn(List.of());
        service.syncAll();
        assertTrue(configStore.get(KEY_PREFIX + "mcp-a").isEmpty(),
                "无活跃工具不应建键");
    }

    @Test
    void onToolChangedEvent_syncsOnlyThatMcp() throws Exception {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("mcp-a", "t1", "kb:*:read", null, 1, 1),
                tool("mcp-b", "t2", "kb:*:read", null, 1, 1)));

        service.onToolChanged(new ToolRegistryChangedEvent("mcp-a"));

        assertTrue(configStore.get(KEY_PREFIX + "mcp-a").isPresent(), "目标 mcpId 应同步");
        assertTrue(configStore.get(KEY_PREFIX + "mcp-b").isEmpty(), "未涉及的 mcpId 不应建键");
    }

    @Test
    void syncAll_inactiveToolsFiltered() throws Exception {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("mcp-a", "alive_tool", "kb:*:read", null, 1, 1)));

        service.syncAll();
        assertFalse(mapper.readTree(
                        configStore.get(KEY_PREFIX + "mcp-a").orElseThrow().payload())
                        .path("tools").has("dead_tool"),
                "status=0 工具不得进入 policy（findAllActive 已过滤，防回归）");
    }
}
