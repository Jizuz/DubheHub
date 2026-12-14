package com.dubhehub.agentgateway.authz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * agent-token 契约测试（签发侧）：断言 {@link AgentTokenIssuer} 的实际输出
 * 符合 {@code contracts/agent-token.json} 声明的跨语言契约。
 *
 * <p>背景：签发（Java）与验签（Lua）分处两个语言栈，无编译期约束。
 * 契约破裂不会编译失败、不会启动失败，只会在运行时表现为
 * 「agent-token 全线验签失败 → 所有 MCP 调用 401」。本测试把契约
 * 从「靠 review 保证」升级为「靠测试保证」。
 *
 * <p>契约事实源：{@code contracts/agent-token.json}（跨应用契约目录）。
 * 消费侧对断言见 {@code gateway-plugins/tests/agent_token_contract_test.lua}。
 */
class AgentTokenContractTest {

    private static final Path CONTRACT_PATH =
            Paths.get("..", "contracts", "agent-token.json");

    private static JsonNode contract;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AgentTokenIssuer issuer = new AgentTokenIssuer("contract-test-secret-K");

    @BeforeAll
    static void loadContract() throws Exception {
        assertTrue(Files.exists(CONTRACT_PATH),
                "契约文件必须存在: " + CONTRACT_PATH.toAbsolutePath());
        contract = new ObjectMapper().readTree(Files.readString(CONTRACT_PATH));
    }

    @Test
    void contractDeclaresExpectedShape() {
        assertEquals("agent-token", contract.path("contract").asText());
        assertTrue(contract.path("version").asInt() >= 1);
        assertEquals("HS256",
                contract.path("algorithm").path("sign").asText());
        assertEquals("url", contract.path("encoding").path("base64").asText());
        assertFalse(contract.path("encoding").path("padding").asBoolean(true),
                "契约要求 base64url 无填充");
        assertEquals(3, contract.path("encoding").path("jwt_segments").asInt());
    }

    @Test
    void issuedHeaderMatchesContract() throws Exception {
        AgentTokenIssuer.IssuedToken issued =
                issuer.issue("agent-contract", List.of("kb:*:read"), 30, 1_700_000_000L);
        String[] parts = issued.token().split("\\.");
        assertEquals(contract.path("encoding").path("jwt_segments").asInt(), parts.length);

        JsonNode header = mapper.readTree(
                new String(Base64.getUrlDecoder().decode(parts[0])));
        JsonNode expectedHeader = contract.path("header").path("fields");
        contract.path("header").path("required").forEach(field ->
                assertTrue(header.has(field.asText()),
                        "header 缺契约要求的字段: " + field.asText()));
        assertEquals(expectedHeader.path("alg").path("const").asText(),
                header.path("alg").asText(), "alg 与契约不符");
        assertEquals(expectedHeader.path("typ").path("const").asText(),
                header.path("typ").asText(), "typ 与契约不符");
    }

    @Test
    void issuedPayloadMatchesContract() throws Exception {
        List<String> scopes = List.of("rights:*:read", "kb:*:read");
        AgentTokenIssuer.IssuedToken issued =
                issuer.issue("agent-contract", scopes, 60, 1_700_000_000L);
        String[] parts = issued.token().split("\\.");
        JsonNode payload = mapper.readTree(
                new String(Base64.getUrlDecoder().decode(parts[1])));

        JsonNode expectedFields = contract.path("payload").path("fields");
        contract.path("payload").path("required").forEach(field ->
                assertTrue(payload.has(field.asText()),
                        "payload 缺契约要求的字段: " + field.asText()));
        assertEquals("agent-contract", payload.path("sub").asText());

        // scopes 的类型是契约的关键分歧点：必须是 JSON 数组（Lua 侧按数组消费）
        String scopesType = expectedFields.path("scopes").path("type").asText();
        assertEquals("array", scopesType, "契约声明 scopes 为数组");
        assertTrue(payload.path("scopes").isArray(),
                "payload.scopes 必须是 JSON 数组（契约要求 type=" + scopesType + "）");
        assertEquals(scopes.size(), payload.path("scopes").size());
        for (int i = 0; i < scopes.size(); i++) {
            assertEquals(scopes.get(i), payload.path("scopes").get(i).asText());
        }

        assertEquals(1_700_000_000L, payload.path("iat").asLong());
        assertEquals(1_700_000_000L + 60 * 60L, payload.path("exp").asLong());
    }

    @Test
    void issuedTokenHasNoUnknownPayloadFields() throws Exception {
        AgentTokenIssuer.IssuedToken issued =
                issuer.issue("agent-contract", List.of("kb:*:read"), 30, 1_700_000_000L);
        String[] parts = issued.token().split("\\.");
        JsonNode payload = mapper.readTree(
                new String(Base64.getUrlDecoder().decode(parts[1])));

        List<String> declared = new ArrayList<>();
        contract.path("payload").path("fields").fieldNames()
                .forEachRemaining(declared::add);

        payload.fieldNames().forEachRemaining(name ->
                assertTrue(declared.contains(name),
                        "payload 含契约未声明的字段 '" + name
                                + "'：两侧字段集必须完全一致，否则消费方无法确定语义"));
    }

    @Test
    void scopeSegmentsMatchContractPattern() {
        int segments = contract.path("scope_pattern").path("segments").asInt();
        for (String scope : List.of("kb:*:read", "rights:hr:write", "ehr:patient:read")) {
            assertEquals(segments, scope.split(":").length,
                    "scope 必须符合契约声明的段数: " + scope);
        }
    }
}
