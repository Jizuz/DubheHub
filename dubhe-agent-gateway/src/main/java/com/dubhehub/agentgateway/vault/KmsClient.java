package com.dubhehub.agentgateway.vault;

/**
 * KMS 抽象（design §4.3）：GenerateDataKey / DecryptDataKey。
 * 生产注入云 KMS 适配器；开发/测试用 LocalDevKms（AES-GCM 软实现，零外部依赖）。
 * getCallCount 供 credential-vault-S2 零 KMS 断言使用。
 */
public interface KmsClient {

    /** 生成数据密钥：明文 data key + CMK 加密后的 data key + 版本。 */
    DataKeyMaterial generateDataKey();

    /** 以 CMK 解密 data key（仅 TTL 重取与新凭证写入触达）。 */
    byte[] decryptDataKey(byte[] encryptedDataKey);

    /** KMS 调用计数（测试与自监控用）。 */
    long getCallCount();
}
