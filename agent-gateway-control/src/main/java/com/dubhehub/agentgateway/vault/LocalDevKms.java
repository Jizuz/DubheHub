package com.dubhehub.agentgateway.vault;

import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地开发 KMS（design §4.3）：AES-GCM 软实现，CMK 由种子派生，零外部依赖。
 * 仅用于开发与测试；生产替换为云 KMS 适配器。
 */
public class LocalDevKms implements KmsClient {

    private final String cmkId;
    private final byte[] cmk;
    private final SecureRandom random = new SecureRandom();
    private final AtomicLong callCount = new AtomicLong();

    /** 测试开关：true 时模拟 KMS 服务中断，操作明确失败（不静默降级）。 */
    private volatile boolean failing;

    public LocalDevKms(String cmkId, byte[] cmkSeed) {
        this.cmkId = cmkId;
        this.cmk = AesGcm.deriveKey(cmkSeed);
    }

    public void setFailing(boolean failing) {
        this.failing = failing;
    }

    private final java.util.concurrent.atomic.AtomicInteger versionGen =
            new java.util.concurrent.atomic.AtomicInteger(1);

    @Override
    public DataKeyMaterial generateDataKey() {
        requireHealthy("GenerateDataKey");
        callCount.incrementAndGet();
        byte[] plaintextDataKey = new byte[32];
        random.nextBytes(plaintextDataKey);
        byte[] encryptedDataKey = AesGcm.seal(plaintextDataKey, cmk);
        return new DataKeyMaterial(plaintextDataKey, encryptedDataKey, cmkId,
                versionGen.getAndIncrement());
    }

    @Override
    public byte[] decryptDataKey(byte[] encryptedDataKey) {
        requireHealthy("DecryptDataKey");
        callCount.incrementAndGet();
        return AesGcm.open(encryptedDataKey, cmk);
    }

    private void requireHealthy(String operation) {
        if (failing) {
            throw new IllegalStateException(
                    "KMS 暂不可用，" + operation + " 失败（明确报错，不静默降级）");
        }
    }

    @Override
    public long getCallCount() {
        return callCount.get();
    }
}
