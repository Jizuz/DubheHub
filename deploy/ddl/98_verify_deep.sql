-- =============================================================================
-- 98_verify_deep.sql —— 行级校验（要求表已建好：应用启动后 或 离线灌表后）
-- =============================================================================
-- 用法：mysql -h <host> -P <port> -u root -p < 98_verify_deep.sql
-- =============================================================================

-- ---- 1. Flyway 历史水位（期望：user 4 / dubhe_hub 4 / hola_rag 10）------------
SELECT 'user' AS db_name, COUNT(*) AS applied_rows, MAX(CAST(version AS UNSIGNED)) AS max_version
FROM user.flyway_schema_history
UNION ALL
SELECT 'dubhe_hub', COUNT(*), MAX(CAST(version AS UNSIGNED)) FROM dubhe_hub.agent_gw_flyway_history
UNION ALL
SELECT 'hola_rag',  COUNT(*), MAX(CAST(version AS UNSIGNED)) FROM hola_rag.flyway_schema_history;

-- ---- 2. alembic 水位（期望：0002_add_feedback_and_evidence）-----------------
SELECT version_num FROM yibot.alembic_version;

-- ---- 3. LangGraph 检查点迁移水位（期望：22 行 / max v = 21）------------------
SELECT COUNT(*) AS rows_cnt, MAX(v) AS max_v FROM yibot.checkpoint_migrations;

-- ---- 4. user-center 种子条数（期望：scope 12 / 角色 3 / 绑定 17 / 客户端 2）--
SELECT 'sys_scope' AS item, COUNT(*) AS cnt FROM user.sys_scope
UNION ALL SELECT 'sys_role',        COUNT(*) FROM user.sys_role
UNION ALL SELECT 'sys_role_scope',  COUNT(*) FROM user.sys_role_scope
UNION ALL SELECT 'sys_client',      COUNT(*) FROM user.sys_client
UNION ALL SELECT 'sys_user(admin)', COUNT(*) FROM user.sys_user WHERE mobile='admin';

-- ---- 5. admin 账号首登强制改密标记（期望 1）----------------------------------
SELECT id, mobile, name, must_change_pwd, disabled FROM user.sys_user WHERE mobile='admin';
