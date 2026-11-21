package com.dubhehub.agentgateway.vault;

/** KMS GenerateDataKey 返回材料：明文 data key 仅内存持有，密文材料落 t_credential。 */
public record DataKeyMaterial(
        byte[] plaintextDataKey,
        byte[] encryptedDataKey,
        String kmsKeyId,
        int keyVersion) {
}
