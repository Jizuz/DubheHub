package com.dubhehub.agentgateway.vault;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 2.3（红）：凭证注册入库全密文（credential-vault-S1）。
 * 落库记录必须含四类密钥材料字段；对整库按明文凭证值检索必须零命中；
 * 同 credId 重复注册幂等（uk_cred_id）。
 */
@SpringBootTest
class CredentialVaultServiceTest {

    private static final String CRED_ID = "cred-test-1001";
    private static final String MCP_ID = "mcp-ehr-cred-test";
    private static final String SECRET = "sk-live-abcdef123456";

    @Autowired
    private CredentialVaultService service;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_credential WHERE cred_id = ?", CRED_ID);
    }

    @Test
    void registerPersistsEnvelopeMaterialColumns() {
        service.registerCredential(CRED_ID, MCP_ID, SECRET);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT secret_cipher, encrypted_data_key, kms_key_id, key_version "
                        + "FROM t_credential WHERE cred_id = ?", CRED_ID);
        assertTrue(row.get("secret_cipher").toString().length() > 0,
                "secret_cipher 必须非空");
        assertTrue(row.get("encrypted_data_key").toString().length() > 0,
                "encrypted_data_key 必须非空");
        assertNotNull(row.get("kms_key_id"), "kms_key_id 必须非空");
        assertTrue(row.get("key_version").toString().length() > 0,
                "key_version 必须非空");
        assertFalse(row.get("secret_cipher").toString().contains(SECRET),
                "密文列不得包含明文凭证");
    }

    @Test
    void wholeDatabaseScanFindsZeroPlaintextHit() {
        service.registerCredential(CRED_ID, MCP_ID, SECRET);

        assertEquals(0, scanDatabaseFor(SECRET),
                "整库按凭证明文检索必须零命中（credential-vault-S1）");
    }

    @Test
    void registerIsIdempotentByCredId() {
        service.registerCredential(CRED_ID, MCP_ID, SECRET);
        service.registerCredential(CRED_ID, MCP_ID, SECRET + "-rotated");

        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_credential WHERE cred_id = ?",
                Integer.class, CRED_ID);
        assertEquals(1, cnt, "同 credId 重复注册必须保持单行");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT secret_cipher FROM t_credential WHERE cred_id = ?", CRED_ID);
        assertFalse(row.get("secret_cipher").toString().contains(SECRET + "-rotated"),
                "更新后的密文同样不得包含明文");
    }

    /** 整库扫描：遍历当前库所有文本列，按 needle 模糊检索，返回命中行数。 */
    private int scanDatabaseFor(String needle) {
        String dbName = jdbc.queryForObject("SELECT DATABASE()", String.class);
        List<Map<String, Object>> columns = jdbc.queryForList(
                "SELECT TABLE_NAME AS tbl, COLUMN_NAME AS col "
                        + "FROM information_schema.columns "
                        + "WHERE table_schema = ? "
                        + "AND data_type IN ('char','varchar','text',"
                        + "'mediumtext','longtext','blob')", dbName);
        int hits = 0;
        for (Map<String, Object> column : columns) {
            String table = requireIdentifier(column.get("tbl"));
            String col = requireIdentifier(column.get("col"));
            Integer cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM `" + table + "` WHERE `" + col
                            + "` LIKE ?",
                    Integer.class, "%" + needle + "%");
            hits += cnt == null ? 0 : cnt;
        }
        return hits;
    }

    private String requireIdentifier(Object value) {
        String s = String.valueOf(value);
        if (!s.matches("[A-Za-z0-9_]+")) {
            throw new IllegalStateException("非法标识符: " + s);
        }
        return s;
    }
}
