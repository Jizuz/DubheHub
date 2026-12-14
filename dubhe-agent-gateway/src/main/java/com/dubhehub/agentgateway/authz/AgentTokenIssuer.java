package com.dubhehub.agentgateway.authz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;

/**
 * agent-token 签发器（unify-gateway G3，spec: gateway-identity）。
 *
 * 手写 HS256（零第三方 JWT 依赖），格式与数据面 jwt_scope_auth.lua 验签严格对齐：
 * header {alg:HS256, typ:JWT} + payload {sub, scopes, iat, exp} + HMAC-SHA256，
 * 三段 base64url 无填充。claims 仅含网关消费字段（sub/exp/scopes）。
 */
@Component
public class AgentTokenIssuer {

    private final byte[] secretBytes;
    private final ObjectMapper mapper = new ObjectMapper();

    public AgentTokenIssuer(@Value("${agent-gateway.jwt.secret:}") String secret) {
        // 空密钥不在构造期抛出（防 Spring 上下文启动失败影响其他端点），
        // issue() 调用时 fail-fast（未配置签发能力即拒绝签发）。
        this.secretBytes = (secret == null || secret.isBlank())
                ? null : secret.getBytes(StandardCharsets.UTF_8);
    }

    /** 签发结果：token 三段串 + 过期时刻（epoch 秒）。 */
    public record IssuedToken(String token, long expiresAtEpochSeconds) {}

    public IssuedToken issue(String agentId, List<String> scopes, int ttlMinutes,
                             long nowEpochSeconds) {
        if (secretBytes == null) {
            throw new IllegalStateException(
                    "agent-gateway.jwt.secret 未配置：agent-token 签发必须提供网关根密钥 K");
        }
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId 必填");
        }
        if (scopes == null || scopes.isEmpty()) {
            throw new IllegalArgumentException("scopes 至少一项");
        }
        if (ttlMinutes <= 0) {
            throw new IllegalArgumentException("ttlMinutes 必须为正");
        }
        try {
            ObjectNode header = mapper.createObjectNode();
            header.put("alg", "HS256");
            header.put("typ", "JWT");
            ObjectNode payload = mapper.createObjectNode();
            payload.put("sub", agentId);
            ArrayNode scopeArray = payload.putArray("scopes");
            scopes.forEach(scopeArray::add);
            payload.put("iat", nowEpochSeconds);
            payload.put("exp", nowEpochSeconds + ttlMinutes * 60L);

            String headerB = b64url(mapper.writeValueAsBytes(header));
            String payloadB = b64url(mapper.writeValueAsBytes(payload));
            String signingInput = headerB + "." + payloadB;
            String sigB = b64url(hmac(signingInput.getBytes(StandardCharsets.UTF_8)));
            return new IssuedToken(signingInput + "." + sigB,
                    nowEpochSeconds + ttlMinutes * 60L);
        } catch (Exception e) {
            throw new IllegalStateException("agent-token 签发失败", e);
        }
    }

    private byte[] hmac(byte[] input) throws NoSuchAlgorithmException, InvalidKeyException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
        return mac.doFinal(input);
    }

    private static String b64url(byte[] raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }
}
