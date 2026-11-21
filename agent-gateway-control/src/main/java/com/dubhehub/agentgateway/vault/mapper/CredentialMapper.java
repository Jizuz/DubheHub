package com.dubhehub.agentgateway.vault.mapper;

import com.dubhehub.agentgateway.vault.entity.CredentialEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** t_credential 数据访问（全部预编译参数化）。 */
@Mapper
public interface CredentialMapper {

    /** credId 幂等：uk_cred_id 冲突时整体更换信封材料（含轮换后的新 data key）。 */
    @Insert("INSERT INTO t_credential (cred_id, mcp_id, secret_cipher, "
            + "encrypted_data_key, kms_key_id, key_version, status) "
            + "VALUES (#{credId}, #{mcpId}, #{secretCipher}, #{encryptedDataKey}, "
            + "#{kmsKeyId}, #{keyVersion}, 1) "
            + "ON DUPLICATE KEY UPDATE mcp_id = VALUES(mcp_id), "
            + "secret_cipher = VALUES(secret_cipher), "
            + "encrypted_data_key = VALUES(encrypted_data_key), "
            + "kms_key_id = VALUES(kms_key_id), "
            + "key_version = VALUES(key_version), status = 1")
    int upsert(CredentialEntity entity);

    @Select("SELECT id, cred_id, mcp_id, secret_cipher, encrypted_data_key, "
            + "kms_key_id, key_version, status FROM t_credential "
            + "WHERE cred_id = #{credId}")
    CredentialEntity findByCredId(@Param("credId") String credId);

    @Select("SELECT COUNT(*) FROM t_credential WHERE cred_id = #{credId}")
    int countByCredId(@Param("credId") String credId);

    /** 全量读取（后台重加密任务扫描存量）。 */
    @Select("SELECT id, cred_id, mcp_id, secret_cipher, encrypted_data_key, "
            + "kms_key_id, key_version, status FROM t_credential")
    java.util.List<CredentialEntity> listAll();

    /** CAS 重加密迁移：仅当版本仍是旧版本时更新（并发/重跑幂等）。 */
    @Update("UPDATE t_credential SET secret_cipher = #{secretCipher}, "
            + "encrypted_data_key = #{encryptedDataKey}, "
            + "kms_key_id = #{kmsKeyId}, key_version = #{keyVersion} "
            + "WHERE cred_id = #{credId} AND key_version = #{expectedOldVersion}")
    int casMigrate(@Param("credId") String credId,
                   @Param("secretCipher") String secretCipher,
                   @Param("encryptedDataKey") String encryptedDataKey,
                   @Param("kmsKeyId") String kmsKeyId,
                   @Param("keyVersion") String keyVersion,
                   @Param("expectedOldVersion") String expectedOldVersion);

    /** 吊销/恢复（credential-vault-S6）：仅活跃状态可吊销，幂等。 */
    @Update("UPDATE t_credential SET status = #{status} "
            + "WHERE cred_id = #{credId} AND status = 1")
    int revokeByCredId(@Param("credId") String credId,
                       @Param("status") int status);
}
