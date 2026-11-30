package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.authz.mapper.AgentTokenAuditMapper;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * agent-token 签发端点（unify-gateway G3，spec: gateway-identity）：
 * POST /internal/agent/token {agentId, scopes[], ttlMinutes}
 * → HS256(根密钥 K) 签发 + t_agent_token_audit 留痕。
 * 内网隔离由 InternalAccessFilter（IP 白名单 + 内部令牌）统一保障。
 */
@RestController
@RequestMapping("/internal/agent")
public class AgentTokenController {

    private static final Logger log = LoggerFactory.getLogger(AgentTokenController.class);

    /** 默认有效期 60 分钟（调用方可覆盖，上限 24h） */
    private static final int DEFAULT_TTL_MINUTES = 60;
    private static final int MAX_TTL_MINUTES = 24 * 60;

    private final AgentTokenIssuer issuer;
    private final AgentTokenAuditMapper auditMapper;
    private final AgentScopeGrantService scopeGrantService;

    /**
     * scope 白名单开关。
     *
     * <p><b>默认开启（fail-safe）</b>：Agent 未被显式授权的 scope 一律拒绝签发。
     * 置 false 仅供灰度期临时回退到旧行为，<b>生产必须保持 true</b>。
     */
    @Value("${agent-gateway.token.scope-allowlist-enabled:true}")
    private boolean scopeAllowlistEnabled;

    public AgentTokenController(AgentTokenIssuer issuer,
                                AgentTokenAuditMapper auditMapper,
                                AgentScopeGrantService scopeGrantService) {
        this.issuer = issuer;
        this.auditMapper = auditMapper;
        this.scopeGrantService = scopeGrantService;
    }

    public record TokenRequest(String agentId, List<String> scopes, Integer ttlMinutes) {}

    @PostMapping("/token")
    public org.springframework.http.ResponseEntity<Map<String, Object>> issue(
            @RequestBody TokenRequest body) {
        try {
            validate(body);
            // 授权校验：申请 scope 必须落在该 agent 的显式授权内，否则拒绝签发
            if (scopeAllowlistEnabled) {
                List<String> ungranted =
                        scopeGrantService.findUngranted(body.agentId(), body.scopes());
                if (!ungranted.isEmpty()) {
                    String reason = "SCOPE_NOT_GRANTED: " + String.join(",", ungranted);
                    auditMapper.insertRejected(body.agentId(),
                            String.join(",", body.scopes()), resolveTtl(body), null, reason);
                    log.warn("agent-token rejected: agentId={}, ungrantedScopes={}",
                            body.agentId(), ungranted);
                    return org.springframework.http.ResponseEntity.badRequest()
                            .body(Map.of("ok", false, "error", reason));
                }
            }
            AgentTokenIssuer.IssuedToken issued = issuer.issue(
                    body.agentId(), body.scopes(), resolveTtl(body),
                    Instant.now().getEpochSecond());
            auditMapper.insert(body.agentId(), String.join(",", body.scopes()),
                    resolveTtl(body), null);
            log.info("agent-token issued: agentId={}, scopes={}, ttlMinutes={}",
                    body.agentId(), body.scopes().size(), resolveTtl(body));
            return org.springframework.http.ResponseEntity.ok(Map.of(
                    "ok", true, "token", issued.token(),
                    "expiresAt", issued.expiresAtEpochSeconds()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return org.springframework.http.ResponseEntity.badRequest()
                    .body(Map.of("ok", false, "error", String.valueOf(e.getMessage())));
        }
    }

    private void validate(TokenRequest body) {
        if (body == null || body.agentId() == null || body.agentId().isBlank()) {
            throw new IllegalArgumentException("agentId 必填");
        }
        if (body.scopes() == null || body.scopes().isEmpty()) {
            throw new IllegalArgumentException("scopes 至少一项");
        }
        int ttl = resolveTtl(body);
        if (ttl <= 0 || ttl > MAX_TTL_MINUTES) {
            throw new IllegalArgumentException("ttlMinutes 须在 (0, 1440]");
        }
    }

    private int resolveTtl(TokenRequest body) {
        return body.ttlMinutes() == null ? DEFAULT_TTL_MINUTES : body.ttlMinutes();
    }
}
