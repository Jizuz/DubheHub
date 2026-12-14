package com.dubhehub.agentgateway.vault;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * tasks 2.1（红）：LocalDevKms 信封加解密往返。
 * design §4.3：KmsClient 抽象（GenerateDataKey/DecryptDataKey）+ AES-GCM 信封；
 * 调用计数用于 credential-vault-S2 的零 KMS 断言。
 */
class LocalDevKmsTest {

    private static final String CMK_ID = "local-cmk-dev-1";
    private static final byte[] CMK_SEED = "dubhe-hub-local-dev-cmk-seed".getBytes(
            StandardCharsets.UTF_8);

    private final LocalDevKms kms = new LocalDevKms(CMK_ID, CMK_SEED);

    @Test
    void generateDataKeyReturnsRecoverablePair() {
        DataKeyMaterial material = kms.generateDataKey();

        assertNotNull(material.plaintextDataKey(), "明文 data key 必须返回（内存持有）");
        assertEquals(32, material.plaintextDataKey().length, "AES-256 data key 应为 32 字节");
        assertNotNull(material.encryptedDataKey(), "CMK 加密后的 data key 必须返回（落库材料）");
        assertEquals(CMK_ID, material.kmsKeyId());
        assertEquals(1, material.keyVersion(), "首个 data key 版本应为 1");

        byte[] recovered = kms.decryptDataKey(material.encryptedDataKey());
        assertArrayEquals(material.plaintextDataKey(), recovered,
                "encrypted_data_key 经 KMS 解密必须还原出明文 data key");
    }

    @Test
    void envelopeSealOpenRoundTrip() {
        byte[] dataKey = kms.generateDataKey().plaintextDataKey();
        byte[] secret = "sk-live-abcdef-123456".getBytes(StandardCharsets.UTF_8);

        byte[] sealed = AesGcm.seal(secret, dataKey);
        String sealedText = new String(sealed, StandardCharsets.ISO_8859_1);
        assertFalse(sealedContains(sealedText, "sk-live-abcdef-123456"),
                "密文中不得包含明文凭证");
        byte[] opened = AesGcm.open(sealed, dataKey);
        assertArrayEquals(secret, opened, "信封解密必须还原明文");
    }

    private boolean sealedContains(String haystack, String needle) {
        return haystack.contains(needle);
    }

    @Test
    void sealIsNonDeterministicButAlwaysOpenable() {
        byte[] dataKey = kms.generateDataKey().plaintextDataKey();
        byte[] secret = "same-secret".getBytes(StandardCharsets.UTF_8);

        byte[] first = AesGcm.seal(secret, dataKey);
        byte[] second = AesGcm.seal(secret, dataKey);
        assertNotEquals(java.util.Arrays.hashCode(first), java.util.Arrays.hashCode(second),
                "随机 IV 下两次密封结果必须不同");
        assertArrayEquals(secret, AesGcm.open(first, dataKey));
        assertArrayEquals(secret, AesGcm.open(second, dataKey));
    }

    @Test
    void openWithWrongKeyFailsClosed() {
        byte[] rightKey = kms.generateDataKey().plaintextDataKey();
        byte[] wrongKey = kms.generateDataKey().plaintextDataKey();
        byte[] sealed = AesGcm.seal("top-secret".getBytes(StandardCharsets.UTF_8), rightKey);

        org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> AesGcm.open(sealed, wrongKey),
                "错误 data key 解密必须失败（GCM 认证）");
        assertFalse(java.util.Arrays.equals(rightKey, wrongKey),
                "两次生成的 data key 必须不同（测试前提自检）");
    }

    @Test
    void callCountTracksKmsOperations() {
        assertEquals(0, kms.getCallCount());
        DataKeyMaterial material = kms.generateDataKey();
        assertEquals(1, kms.getCallCount());
        kms.decryptDataKey(material.encryptedDataKey());
        assertEquals(2, kms.getCallCount());
    }
}
