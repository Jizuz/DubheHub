package com.dubhehub.agentgateway.vault;

import com.dubhehub.agentgateway.vault.entity.CredentialEntity;
import com.dubhehub.agentgateway.vault.mapper.CredentialMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 凭证信封加密托管（design §4.3）：
 * 写入 = GenerateDataKey → AES-GCM 加密凭证 → upsert（credId 幂等）；
 * data key 明文仅存进程内存（ConcurrentHashMap&lt;version, byte[]&gt;，TTL 重取在轮换组完善）。
 */
@Service
public class CredentialVaultService {

    private static final Logger log = LoggerFactory.getLogger(CredentialVaultService.class);

    private final KmsClient kms;
    private final CredentialMapper credentialMapper;
    private final com.dubhehub.agentgateway.vault.mapper.RevocationAuditMapper
            auditMapper;

    /** key_version → 明文 data key（仅内存，禁止落盘/日志/序列化）。 */
    private final Map<String, byte[]> dataKeyMemory = new ConcurrentHashMap<>();

    /** 当前 data key 材料（轮换切换；lazy 首生成，同版本复用减少 KMS 调用）。 */
    private volatile DataKeyMaterial current;

    /** 内存解密次数（测试钩子：证明明文无缓存，每次现解）。 */
    private final AtomicLong memoryDecryptCount = new AtomicLong();

    public CredentialVaultService(
            KmsClient kms, CredentialMapper credentialMapper,
            com.dubhehub.agentgateway.vault.mapper.RevocationAuditMapper auditMapper) {
        this.kms = kms;
        this.credentialMapper = credentialMapper;
        this.auditMapper = auditMapper;
    }

    private DataKeyMaterial currentMaterial() {
        DataKeyMaterial material = current;
        if (material == null) {
            synchronized (this) {
                if (current == null) {
                    current = kms.generateDataKey();
                }
                material = current;
            }
        }
        dataKeyMemory.put(String.valueOf(material.keyVersion()),
                material.plaintextDataKey());
        return material;
    }

    /**
     * 轮换 data key（credential-vault-S5）：生成新版本并切换 current。
     * 旧版本 key 仍留在内存供存量读取；后台重加密任务随后迁移存量。
     */
    public String rotateDataKey() {
        DataKeyMaterial fresh = kms.generateDataKey();
        dataKeyMemory.put(String.valueOf(fresh.keyVersion()),
                fresh.plaintextDataKey());
        current = fresh;
        log.info("data key rotated: newKeyVersion={}", fresh.keyVersion());
        return String.valueOf(fresh.keyVersion());
    }

    /**
     * 存量重加密（credential-vault-S5）：旧版本凭证解密后用 current 重加密，
     * CAS（WHERE key_version=旧值）保证并发/重跑幂等。返回迁移条数。
     */
    public int reencryptAllCredentials() {
        DataKeyMaterial target = currentMaterial();
        String targetVersion = String.valueOf(target.keyVersion());
        int migrated = 0;
        for (CredentialEntity entity : credentialMapper.listAll()) {
            if (targetVersion.equals(entity.getKeyVersion())) {
                continue;
            }
            byte[] oldKey = kms.decryptDataKey(Base64.getDecoder().decode(
                    entity.getEncryptedDataKey()));
            byte[] plaintext = AesGcm.open(Base64.getDecoder().decode(
                    entity.getSecretCipher()), oldKey);
            String newCipher = Base64.getEncoder().encodeToString(
                    AesGcm.seal(plaintext, target.plaintextDataKey()));
            migrated += credentialMapper.casMigrate(
                    entity.getCredId(), newCipher,
                    Base64.getEncoder().encodeToString(target.encryptedDataKey()),
                    target.kmsKeyId(), targetVersion, entity.getKeyVersion());
            java.util.Arrays.fill(plaintext, (byte) 0);
            java.util.Arrays.fill(oldKey, (byte) 0);
        }
        if (migrated > 0) {
            log.info("credentials re-encrypted: migrated={}, targetVersion={}",
                    migrated, targetVersion);
        }
        return migrated;
    }

    /** 注册凭证（幂等）：明文经信封加密后落库，任何路径不落明文日志。 */
    public CredentialEntity registerCredential(String credId, String mcpId,
                                               String secretPlaintext) {
        if (credId == null || credId.isBlank() || mcpId == null
                || secretPlaintext == null || secretPlaintext.isEmpty()) {
            throw new IllegalArgumentException("credId/mcpId/secretPlaintext 必填");
        }
        DataKeyMaterial material = currentMaterial();

        CredentialEntity entity = new CredentialEntity();
        entity.setCredId(credId);
        entity.setMcpId(mcpId);
        entity.setSecretCipher(Base64.getEncoder().encodeToString(
                AesGcm.seal(secretPlaintext.getBytes(StandardCharsets.UTF_8),
                        material.plaintextDataKey())));
        entity.setEncryptedDataKey(Base64.getEncoder().encodeToString(
                material.encryptedDataKey()));
        entity.setKmsKeyId(material.kmsKeyId());
        entity.setKeyVersion(String.valueOf(material.keyVersion()));
        credentialMapper.upsert(entity);
        log.info("credential registered: credId={}, mcpId={}, keyVersion={}",
                credId, mcpId, entity.getKeyVersion());
        return entity;
    }

    /** 内存中按版本取 data key（测试与热路径共用；未命中走 KMS 重取）。 */
    byte[] dataKeyInMemory(String keyVersion) {
        return dataKeyMemory.get(keyVersion);
    }

    /**
     * 逐出全部内存 data key（TTL 到期驱逐入口）。
     * 之后的读取将走 KMS 重取路径——KMS 故障时明确报错（credential-vault-S4）。
     */
    public void evictDataKeyMemory() {
        dataKeyMemory.clear();
    }

    /**
     * 读取凭证明文（credential-vault-S2）：
     * 内存 data key 现解热路径零 KMS；内存缺失（TTL 过期/进程重启）走 KMS 重取。
     * 返回值由调用方用后置 null，明文禁止 toString/日志/缓存。
     */
    public String getCredential(String credId) {
        if (credId == null || credId.isBlank()) {
            throw new IllegalArgumentException("credId 必填");
        }
        CredentialEntity entity = credentialMapper.findByCredId(credId);
        if (entity == null) {
            throw new IllegalArgumentException("凭证不存在: " + credId);
        }
        if (entity.getStatus() == null || entity.getStatus() != 1) {
            throw new IllegalStateException("凭证不可用（已吊销或禁用）: " + credId);
        }
        byte[] dataKey = dataKeyMemory.get(entity.getKeyVersion());
        if (dataKey == null) {
            dataKey = kms.decryptDataKey(Base64.getDecoder().decode(
                    entity.getEncryptedDataKey()));
            dataKeyMemory.put(entity.getKeyVersion(), dataKey);
        }
        byte[] plaintext = AesGcm.open(
                Base64.getDecoder().decode(entity.getSecretCipher()), dataKey);
        memoryDecryptCount.incrementAndGet();
        String secret = new String(plaintext, StandardCharsets.UTF_8);
        java.util.Arrays.fill(plaintext, (byte) 0);
        return secret;
    }

    /**
     * 吊销凭证（credential-vault-S6）：CAS 置 status=0，仅首次生效；
     * 生效时落一条审计告警事件（result=0，链式最简签名，组 4 完整化）。
     */
    public void revokeCredential(String credId) {
        if (credId == null || credId.isBlank()) {
            throw new IllegalArgumentException("credId 必填");
        }
        int updated = credentialMapper.revokeByCredId(credId, 0);
        if (updated == 0) {
            log.info("credential revoke idempotent-skip: credId={}", credId);
            return;
        }
        emitRevocationAlert(credId);
        log.info("credential revoked: credId={}", credId);
    }

    private static final String ALERT_SHARD = "vault-revoke";
    private static final String GENESIS_HASH = "GENESIS";

    private void emitRevocationAlert(String credId) {
        Map<String, Object> last = auditMapper.lastOfShard(ALERT_SHARD);
        String prevHash = GENESIS_HASH;
        long seq = 1;
        if (last != null && last.get("seq") != null) {
            prevHash = String.valueOf(last.get("hashSign"));
            seq = ((Number) last.get("seq")).longValue() + 1;
        }
        String errorMsg = "CREDENTIAL_REVOKED: " + credId;
        String hashSign = sha256Hex(prevHash + "|" + seq + "|" + credId + "|"
                + errorMsg);
        auditMapper.insertAlert("local-vault", "vault-admin", null, credId,
                errorMsg, hashSign, prevHash, ALERT_SHARD, seq);
    }

    private static String sha256Hex(String input) {
        try {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 测试钩子：内存解密总次数（断言明文无缓存）。 */
    public long getMemoryDecryptCount() {
        return memoryDecryptCount.get();
    }
}
