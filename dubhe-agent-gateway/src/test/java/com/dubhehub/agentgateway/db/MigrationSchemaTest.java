package com.dubhehub.agentgateway.db;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 0.3（红）：Flyway 迁移后，8 张核心表存在；
 * t_credential 含信封加密四字段；t_audit_log 含哈希链三字段。
 * 对应 specs：credential-vault-S1（禁止明文列）、audit-S3（链式哈希）的存储前提。
 *
 * <p>运行于本机 MySQL 的 dubhe_hub 库（用户指定开发库，当前为空库），
 * 凭据经环境变量 AGENT_GW_TEST_DB_URL / USER / PASSWORD 注入。
 * 安全约束：禁用 Flyway clean（防全库误删）；仅按白名单 DROP 本变更
 * 所属表与独立迁移历史表 agent_gw_flyway_history 后重新 migrate。</p>
 */
class MigrationSchemaTest {

    private static final String HISTORY_TABLE = "agent_gw_flyway_history";

    /** 本变更专属表白名单：DROP 仅允许命中这些名字（unify-gateway V2 表已登记）。 */
    private static final Set<String> OWNED_TABLES = Set.of(
            "t_agent_info", "t_mcp_server", "t_mcp_tool", "t_credential",
            "t_authz_policy", "t_quota_rule", "t_audit_log", "t_flow_rule",
            "t_data_key", "t_agent_token_audit", "t_metering_report",
            // V3：agent-token 签发的 scope 白名单。
            // 必须进白名单——漏掉它会导致 DROP 后 schema 非空而迁移被拒，
            // 整库表不再重建，后续所有依赖库的用例都会报「表不存在」
            "t_agent_scope_grant",
            // V4（merge-dubhe-llm）：LLM 治理域 4 表 + 原 dubhe-llm 的孤儿迁移
            // 历史表 llm_flyway_history（同 V3 教训：漏登记 → DROP 后 schema
            // 非空 → 迁移被拒 → 整库表不再重建）。
            // 上线处置项（孤儿表归档）：曾跑过 dubhe-llm 独立应用的环境按
            // 「留存审计」重命名为 archive_llm_flyway_history——两代名字
            // 都登记，确保处置过的环境跑本测试时 DROP 重建仍能清空 schema
            "t_llm_model", "t_llm_candidate", "t_llm_price", "t_llm_usage",
            "llm_flyway_history", "archive_llm_flyway_history", HISTORY_TABLE);

    private static final String URL = prop("agentGw.db.url", "AGENT_GW_TEST_DB_URL",
            "jdbc:mysql://127.0.0.1:3306/dubhe_hub"
                    + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
    private static final String USER = prop("agentGw.db.user", "AGENT_GW_TEST_DB_USER",
            "dubhe_hub");
    private static final String PASS = prop("agentGw.db.password", "AGENT_GW_TEST_DB_PASSWORD",
            "dubhe");

    private static Connection conn;

    private static String prop(String sysKey, String envKey, String def) {
        String v = System.getProperty(sysKey);
        if (v == null || v.isEmpty()) {
            v = System.getenv(envKey);
        }
        return (v == null || v.isEmpty()) ? def : v;
    }

    @BeforeAll
    static void guardCleanOwnTablesAndMigrate() throws Exception {
        assertTrue(URL.contains("/dubhe_hub"),
                "安全护栏：本测试仅允许连接 dubhe_hub，当前: " + URL);
        conn = DriverManager.getConnection(URL, USER, PASS);
        try (Statement st = conn.createStatement()) {
            for (String table : OWNED_TABLES) {
                st.executeUpdate("DROP TABLE IF EXISTS `" + table + "`");
            }
        }
        Flyway.configure()
                .dataSource(URL, USER, PASS)
                .locations("classpath:db/migration")
                .table(HISTORY_TABLE)
                .cleanDisabled(true)
                .load()
                .migrate();
    }

    @AfterAll
    static void stop() throws Exception {
        if (conn != null) {
            conn.close();
        }
    }

    private static Set<String> tableNames() throws Exception {
        Set<String> names = new HashSet<>();
        try (ResultSet rs = conn.getMetaData()
                .getTables(null, "dubhe_hub", "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                names.add(rs.getString("TABLE_NAME").toLowerCase());
            }
        }
        return names;
    }

    private static Set<String> columnNames(String table) throws Exception {
        Set<String> names = new HashSet<>();
        try (ResultSet rs = conn.getMetaData()
                .getColumns(null, "dubhe_hub", table, "%")) {
            while (rs.next()) {
                names.add(rs.getString("COLUMN_NAME").toLowerCase());
            }
        }
        return names;
    }

    @Test
    void eightCoreTablesExistAfterMigration() throws Exception {
        Set<String> tables = tableNames();
        assertTrue(tables.contains("t_agent_info"),
                "缺少 t_agent_info，现有表: " + tables);
        assertTrue(tables.contains("t_mcp_server"),
                "缺少 t_mcp_server，现有表: " + tables);
        assertTrue(tables.contains("t_mcp_tool"),
                "缺少 t_mcp_tool，现有表: " + tables);
        assertTrue(tables.contains("t_credential"),
                "缺少 t_credential，现有表: " + tables);
        assertTrue(tables.contains("t_authz_policy"),
                "缺少 t_authz_policy，现有表: " + tables);
        assertTrue(tables.contains("t_quota_rule"),
                "缺少 t_quota_rule，现有表: " + tables);
        assertTrue(tables.contains("t_audit_log"),
                "缺少 t_audit_log，现有表: " + tables);
        assertTrue(tables.contains("t_flow_rule"),
                "缺少 t_flow_rule，现有表: " + tables);
    }

    @Test
    void v2UnifyGatewayTablesExistAfterMigration() throws Exception {
        // unify-gateway V2：签发审计 + 计量上报（同日同源幂等累加唯一键）+ 工具级风险等级列
        Set<String> tables = tableNames();
        assertTrue(tables.contains("t_agent_token_audit"), "缺少 t_agent_token_audit，现有表: " + tables);
        assertTrue(tables.contains("t_metering_report"), "缺少 t_metering_report，现有表: " + tables);
        assertTrue(columnNames("t_mcp_tool").contains("risk_level"),
                "t_mcp_tool 缺少工具级 risk_level（L2 判定依据）");
    }

    @Test
    void v4LlmDomainTablesExistAfterMigration() throws Exception {
        // merge-dubhe-llm V4：LLM 治理域并入统一控制面（幂等建表，原样自
        // dubhe-llm V1 迁入；已运行过 dubhe-llm 的库重放零破坏）
        Set<String> tables = tableNames();
        assertTrue(tables.contains("t_llm_model"), "缺少 t_llm_model，现有表: " + tables);
        assertTrue(tables.contains("t_llm_candidate"), "缺少 t_llm_candidate，现有表: " + tables);
        assertTrue(tables.contains("t_llm_price"), "缺少 t_llm_price，现有表: " + tables);
        assertTrue(tables.contains("t_llm_usage"), "缺少 t_llm_usage，现有表: " + tables);
    }

    @Test
    void credentialEnvelopeColumnsExist() throws Exception {
        Set<String> cols = columnNames("t_credential");
        assertTrue(cols.contains("secret_cipher"), "t_credential 缺少 secret_cipher");
        assertTrue(cols.contains("encrypted_data_key"), "t_credential 缺少 encrypted_data_key");
        assertTrue(cols.contains("kms_key_id"), "t_credential 缺少 kms_key_id");
        assertTrue(cols.contains("key_version"), "t_credential 缺少 key_version");
        // 安全红线：禁止任何明文凭证列（secret/plain 命名）
        for (String col : cols) {
            assertFalse(col.contains("plain"),
                    "t_credential 不允许明文列，发现: " + col);
        }
    }

    @Test
    void auditHashChainColumnsExist() throws Exception {
        Set<String> cols = columnNames("t_audit_log");
        assertTrue(cols.contains("hash_sign"), "t_audit_log 缺少 hash_sign");
        assertTrue(cols.contains("prev_hash"), "t_audit_log 缺少 prev_hash（链式）");
        assertTrue(cols.contains("shard_id"), "t_audit_log 缺少 shard_id（分片）");
    }
}
