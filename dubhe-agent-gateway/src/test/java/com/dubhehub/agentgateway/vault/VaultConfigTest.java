package com.dubhehub.agentgateway.vault;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * VaultConfig 装配安全（硬编码默认密钥修复）：
 * 未显式配置 CMK 种子时，LocalDevKms 的 CMK 必须不可预测
 * （进程内随机生成）——否则任何持有源码的人都能派生同一 CMK
 * 解密全部凭证，信封加密形同虚设。
 */
class VaultConfigTest {

    @Test
    void unsetCmkSeedYieldsUnpredictableCmk() {
        VaultConfig config = new VaultConfig();
        KmsClient owner = config.kmsClient("local-cmk", "");
        KmsClient other = config.kmsClient("local-cmk", "");
        DataKeyMaterial material = owner.generateDataKey();

        byte[] openedByOwner =
                owner.decryptDataKey(material.encryptedDataKey());
        assertArrayEquals(material.plaintextDataKey(), openedByOwner,
                "签发方自身必须能解密 data key");

        assertThrows(RuntimeException.class,
                () -> other.decryptDataKey(material.encryptedDataKey()),
                "未配置种子的两个实例 CMK 必须不同（不可预测），"
                        + "不得共享源码中可派生的固定 CMK");
    }

    @Test
    void configuredCmkSeedStaysConsistentAcrossInstances() {
        VaultConfig config = new VaultConfig();
        KmsClient owner = config.kmsClient("local-cmk", "explicit-seed-1");
        KmsClient peer = config.kmsClient("local-cmk", "explicit-seed-1");
        DataKeyMaterial material = owner.generateDataKey();

        byte[] openedByPeer =
                peer.decryptDataKey(material.encryptedDataKey());
        assertArrayEquals(material.plaintextDataKey(), openedByPeer,
                "显式配置同一种子的实例必须共享 CMK"
                        + "（开发/测试的持久化语义）");
    }
}
