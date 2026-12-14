package com.dubhehub.agentgateway.vault;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 凭证读取接口（credential-vault）：内网网关调用，返回明文供一次性注入。
 * 外网隔离（IP 白名单 + 内部 token）由组 5 过滤器统一落地。
 */
@RestController
@RequestMapping("/internal/credential")
public class CredentialController {

    private final CredentialVaultService vaultService;

    public CredentialController(CredentialVaultService vaultService) {
        this.vaultService = vaultService;
    }

    @PostMapping("/get")
    public ResponseEntity<Map<String, Object>> get(
            @RequestBody Map<String, String> body) {
        String credId = body.get("credId");
        try {
            String secret = vaultService.getCredential(credId);
            // 明文即焚：响应对象构造完成后立即置空本地引用；String 不可变性由
            // Service 层 byte[] 清零 + 无缓存 + 日志擦洗兜底共同覆盖
            ResponseEntity<Map<String, Object>> response = ResponseEntity.ok(Map.of(
                    "ok", true,
                    "credId", credId == null ? "" : credId,
                    "secret", secret));
            secret = null;
            return response;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false,
                    "error", e.getMessage()));
        }
    }
}
