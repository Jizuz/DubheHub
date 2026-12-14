package com.dubhehub.agentgateway.vault;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 凭证注册/吊销管理端点（tasks 11.4，credential-vault-S1/S6）：
 * 供 e2e 与管理面录入凭证（信封加密在 Service 层落地）；
 * 内网隔离由 InternalAccessFilter 统一保障（/internal/*）。
 */
@RestController
@RequestMapping("/internal/credential")
public class CredentialAdminController {

    private final CredentialVaultService vaultService;

    public CredentialAdminController(CredentialVaultService vaultService) {
        this.vaultService = vaultService;
    }

    public record RegisterRequest(String credId, String mcpId, String secret) {
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(
            @RequestBody RegisterRequest body) {
        try {
            vaultService.registerCredential(
                    body.credId(), body.mcpId(), body.secret());
            return ResponseEntity.ok(Map.of("ok", true,
                    "credId", body.credId()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", String.valueOf(e.getMessage())));
        }
    }

    @PostMapping("/revoke")
    public ResponseEntity<Map<String, Object>> revoke(
            @RequestBody Map<String, String> body) {
        try {
            vaultService.revokeCredential(body.get("credId"));
            return ResponseEntity.ok(Map.of("ok", true,
                    "credId", body.get("credId")));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", String.valueOf(e.getMessage())));
        }
    }
}
