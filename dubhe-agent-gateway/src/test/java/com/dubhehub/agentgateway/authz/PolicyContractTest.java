package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import com.dubhehub.agentgateway.registry.mapper.ToolMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * gateway-policy 契约测试（下发侧）：断言 {@link GatewayConfigSyncService}
 * 实际下发的策略 JSON 符合 {@code contracts/policy.json} 声明的契约。
 *
 * <p>背景：策略下发（Java）与策略消费（Lua policy_cache）分处两个语言栈，
 * 无编译期约束。契约破裂时 Lua 侧 {@code policy_cache.put_if_newer} 会因
 * {@code version} 非 number 而**整份静默丢弃**，限流/熔断/Scope 判定全部
 * 退化为默认值——不报错，最难发现。本测试把该风险转为可回归的失败。
 *
 * <p>契约事实源：{@code contracts/policy.json}。
 * 消费侧对断言见 {@code gateway-plugins/tests/policy_contract_test.lua}。
 */
class PolicyContractTest {

    private static final Path CONTRACT_PATH =
            Paths.get("..", "contracts", "policy.json");

    private static JsonNode contract;

    /**
     * 独占 mcpId：避免与其他用例共享同一配置键。
     * {@code InMemoryConfigStore} 是 Spring 单例，跨用例共享同一实例；
     * 若本测试与其他推送用例共用 mcpId，并发推送会交错版本号，
     * 放大既有的 ConfigPushTest 并行竞态（README「测试基线」已记载）。
     */
    private static final String MCP_ID = "mcp-contract-only";

    private final ObjectMapper mapper = new ObjectMapper();

    private ToolMapper toolMapper;
    private InMemoryConfigStore configStore;
    private GatewayConfigSyncService service;

    @BeforeAll
    static void loadContract() throws Exception {
        assertTrue(Files.exists(CONTRACT_PATH),
                "契约文件必须存在: " + CONTRACT_PATH.toAbsolutePath());
        contract = new ObjectMapper().readTree(Files.readString(CONTRACT_PATH));
    }

    @BeforeEach
    void setUp() {
        toolMapper = Mockito.mock(ToolMapper.class);
        configStore = new InMemoryConfigStore();
        service = new GatewayConfigSyncService(toolMapper, configStore);
    }

    private static McpToolEntity tool(String name, String scopes, String ownerParam,
                                      Integer riskLevel) {
        McpToolEntity e = new McpToolEntity();
        e.setMcpId(MCP_ID);
        e.setToolName(name);
        e.setRequiredScopes(scopes);
        e.setOwnerParam(ownerParam);
        e.setRiskLevel(riskLevel);
        e.setStatus(1);
        return e;
    }

    /** 下发并读回实际 payload。 */
    private JsonNode pushAndRead(List<McpToolEntity> tools) {
        when(toolMapper.findAllActive()).thenReturn(tools);
        service.syncAll();
        String key = contract.path("transport").path("key_prefix").asText() + MCP_ID;
        ConfigEnvelope envelope = configStore.get(key)
                .orElseThrow(() -> new IllegalStateException(
                        "未找到下发的策略键: " + key));
        try {
            return mapper.readTree(envelope.payload());
        } catch (Exception e) {
            throw new IllegalStateException("下发的策略不是合法 JSON", e);
        }
    }

    @Test
    void contractDeclaresExpectedShape() {
        assertEquals("gateway-policy", contract.path("contract").asText());
        assertEquals("/apisix/agent_gateway/policy/",
                contract.path("transport").path("key_prefix").asText());
        JsonNode rootFields = contract.path("root").path("fields");
        assertTrue(rootFields.has("version"));
        assertTrue(rootFields.has("tools"));
    }

    @Test
    void pushedKeyMatchesContractPrefix() {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("read_record", "ehr:read", null, 1)));
        service.syncAll();
        String prefix = contract.path("transport").path("key_prefix").asText();
        assertTrue(configStore.get(prefix + MCP_ID).isPresent(),
                "etcd 键前缀必须与契约一致，否则数据面读不到策略");
    }

    @Test
    void pushedPolicyHasOnlyContractDeclaredRootFields() {
        JsonNode policy = pushAndRead(List.of(
                tool("read_record", "ehr:read", null, 1),
                tool("write_record", "ehr:write", "patient_id", 2)));

        List<String> declared = new ArrayList<>();
        contract.path("root").path("fields").fieldNames()
                .forEachRemaining(declared::add);

        policy.fieldNames().forEachRemaining(name ->
                assertTrue(declared.contains(name),
                        "下发的策略含契约未声明的 root 字段 '" + name + "'"));
    }

    @Test
    void versionIsNumberAndMonotonic() {
        when(toolMapper.findAllActive()).thenReturn(List.of(
                tool("read_record", "ehr:read", null, 1)));
        service.syncAll();
        String key = contract.path("transport").path("key_prefix").asText() + MCP_ID;
        long first = configStore.get(key).orElseThrow().version();
        service.syncAll();
        long second = configStore.get(key).orElseThrow().version();
        assertTrue(second > first, "版本必须单调递增（Lua 侧据此防旧覆新）");

        JsonNode policy = pushAndRead(List.of(
                tool("read_record", "ehr:read", null, 1)));
        assertTrue(policy.path("version").isNumber(),
                "version 必须是 number——Lua 侧非 number 会静默丢弃整份策略");
    }

    @Test
    void toolMetaMatchesContractSchema() {
        JsonNode policy = pushAndRead(List.of(
                tool("read_record", "ehr:read", null, 1),
                tool("write_record", "ehr:write", "patient_id", 2)));

        JsonNode tools = policy.path("tools");
        JsonNode expected = contract.path("root").path("fields")
                .path("tools").path("value_schema");

        expected.path("required").forEach(field ->
                assertTrue(tools.path("read_record").has(field.asText()),
                        "工具元数据缺契约要求的字段: " + field.asText()));
        assertTrue(tools.path("write_record").has("owner_param"),
                "有 owner_param 的工具必须下发该键");
        assertFalse(tools.path("read_record").has("owner_param"),
                "无 owner_param 的工具必须省略该键（Lua 侧判 nil）");

        assertTrue(tools.path("read_record").path("required_scopes").isArray(),
                "required_scopes 必须是数组");

        JsonNode levelEnum = expected.path("fields").path("level").path("enum");
        for (String toolName : List.of("read_record", "write_record")) {
            String level = tools.path(toolName).path("level").asText();
            boolean inEnum = false;
            for (JsonNode allowed : levelEnum) {
                if (allowed.asText().equals(level)) {
                    inEnum = true;
                    break;
                }
            }
            assertTrue(inEnum,
                    "level='" + level + "' 不在契约枚举内: " + levelEnum);
        }
    }

    @Test
    void riskLevelMappingMatchesContract() {
        // 契约：riskLevel == 2 → L2（在线裁决），其余 → L1（本地判定）
        JsonNode policy = pushAndRead(List.of(
                tool("l1_tool", "ehr:read", null, 1),
                tool("l2_tool", "ehr:write", "patient_id", 2),
                tool("null_level", "ehr:read", null, null)));

        assertEquals("L1", policy.path("tools").path("l1_tool").path("level").asText());
        assertEquals("L2", policy.path("tools").path("l2_tool").path("level").asText());
        assertEquals("L1", policy.path("tools").path("null_level").path("level").asText(),
                "riskLevel 为空时必须回落 L1（契约：其余 → L1）");
    }
}
