package com.dubhehub.agentgateway.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 审计链式哈希：sha256(prevHash|seq|业务字段…)，
 * 任何字段篡改都会导致重算 hash 与存量 hash_sign 不一致。
 */
final class AuditHasher {

    static final String GENESIS = "0".repeat(64);

    private AuditHasher() {
    }

    static String hash(String prevHash, long seq, AuditEvent event) {
        String canonical = String.join("|",
                nv(prevHash), String.valueOf(seq), nv(event.traceId()),
                nv(event.subjectType()), nv(event.subjectId()),
                nv(event.agentId()), nv(event.mcpId()), nv(event.toolName()),
                nv(event.resourceId()), nv(event.operateType()),
                String.valueOf(event.result()), nv(event.errorMsg()));
        return sha256Hex(canonical);
    }

    private static String nv(String value) {
        return value == null ? "" : value;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(
                    input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
