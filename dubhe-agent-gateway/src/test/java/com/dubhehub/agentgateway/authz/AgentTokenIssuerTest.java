package com.dubhehub.agentgateway.authz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AgentTokenIssuer 单元测试（G3）：HS256 手写签发，
 * 格式与数据面 jwt_scope_auth.lua 验签严格对齐
 * （header {alg:HS256,typ:JWT} + payload + HMAC-SHA256，base64url 无填充）。
 */
class AgentTokenIssuerTest {

    private static final String SECRET = "unit-test-secret-K";

    private final AgentTokenIssuer issuer = new AgentTokenIssuer(SECRET);
    private final ObjectMapper mapper = new ObjectMapper();

    private static String b64urlDecodeToString(String s) {
        return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8);
    }

    @Test
    void issue_returnsThreeSegments() {
        AgentTokenIssuer.IssuedToken issued =
                issuer.issue("agent-yibot", List.of("kb:*:read"), 30, 1_700_000_000L);
        assertEquals(3, issued.token().split("\\.").length);
        assertTrue(issued.expiresAtEpochSeconds() > 1_700_000_000L);
    }

    @Test
    void claimsRoundTrip_subScopesIatExp() throws Exception {
        AgentTokenIssuer.IssuedToken issued = issuer.issue(
                "agent-yibot", List.of("rights:*:read", "kb:*:read"), 60, 1_700_000_000L);
        String[] parts = issued.token().split("\\.");
        JsonNode payload = mapper.readTree(b64urlDecodeToString(parts[1]));
        assertEquals("agent-yibot", payload.path("sub").asText());
        assertTrue(payload.path("scopes").isArray());
        assertEquals(2, payload.path("scopes").size());
        assertEquals("kb:*:read", payload.path("scopes").get(1).asText());
        assertEquals(1_700_000_000L, payload.path("iat").asLong());
        assertEquals(1_700_000_000L + 60 * 60L, payload.path("exp").asLong());
    }

    @Test
    void headerIsStandardHs256() throws Exception {
        AgentTokenIssuer.IssuedToken issued =
                issuer.issue("a", List.of("x:*:read"), 1, 0L);
        JsonNode header = mapper.readTree(
                b64urlDecodeToString(issued.token().split("\\.")[0]));
        assertEquals("HS256", header.path("alg").asText());
        assertEquals("JWT", header.path("typ").asText());
    }

    @Test
    void signatureVerifiableWithSameSecret() throws Exception {
        AgentTokenIssuer.IssuedToken issued =
                issuer.issue("a", List.of("x:*:read"), 1, 0L);
        String[] parts = issued.token().split("\\.");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] expect = mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        byte[] actual = Base64.getUrlDecoder().decode(parts[2]);
        assertArrayEquals(expect, actual, "签名须可被同密钥 HMAC-SHA256 复算验证");
    }

    @Test
    void blankSecret_issueFailsFastButConstructs() {
        // 空密钥：构造不抛（防上下文崩溃），issue 时 fail-fast
        AgentTokenIssuer unconfigured = new AgentTokenIssuer("");
        assertThrows(IllegalStateException.class,
                () -> unconfigured.issue("a", List.of("x:*:read"), 1, 0L));
        AgentTokenIssuer nullSecret = new AgentTokenIssuer(null);
        assertThrows(IllegalStateException.class,
                () -> nullSecret.issue("a", List.of("x:*:read"), 1, 0L));
    }

    @Test
    void invalidTtl_rejected() {
        assertThrows(IllegalArgumentException.class,
                () -> issuer.issue("a", List.of("x:*:read"), 0, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> issuer.issue("a", List.of("x:*:read"), -5, 0L));
    }
}
