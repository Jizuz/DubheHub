-- =============================================================================
-- 99_verify.sql —— 新机器建库后的结构校验（只读，information_schema 口径）
-- =============================================================================
-- 本文件**只查 information_schema**，因此在建库后、应用启动前也能安全执行
-- （不会因目标表尚不存在而报错）。行级校验（历史水位 / 种子条数）见
-- 98_verify_deep.sql —— 那个文件要求表已建好。
--
-- 用法：mysql -h <host> -P <port> -u root -p < 99_verify.sql
-- =============================================================================

-- ---- 1. 库清单（期望 4 个业务库，chatte 仅存量迁移时才有）--------------------
SELECT schema_name, default_character_set_name, default_collation_name
FROM information_schema.schemata
WHERE schema_name IN ('dubhe_hub','user','hola_rag','yibot','chatte')
ORDER BY schema_name;

-- ---- 2. 各库表清单与表数 ---------------------------------------------------
-- 期望：dubhe_hub 17（16 业务 + agent_gw_flyway_history）
--       user       9 （8 业务 + flyway_schema_history）
--       hola_rag  16 （15 业务 + flyway_schema_history）
--       yibot      9 （8 业务 + alembic_version）
-- 注：MODE=auto（应用尚未启动）时表数会少，属正常。
SELECT table_schema,
       COUNT(*)                                     AS table_count,
       GROUP_CONCAT(table_name ORDER BY table_name) AS tables_list
FROM information_schema.tables
WHERE table_schema IN ('dubhe_hub','user','hola_rag','yibot')
  AND table_type = 'BASE TABLE'
GROUP BY table_schema
ORDER BY table_schema;

-- ---- 3. 关键列抽查（全部应为 1；任一为 0 说明该 ALTER 未合入）--------------
SELECT 'dubhe.t_mcp_tool.risk_level'            AS chk, COUNT(*) AS ok FROM information_schema.columns
 WHERE table_schema='dubhe_hub' AND table_name='t_mcp_tool' AND column_name='risk_level'
UNION ALL SELECT 'dubhe.t_agent_token_audit.status', COUNT(*) FROM information_schema.columns
 WHERE table_schema='dubhe_hub' AND table_name='t_agent_token_audit' AND column_name='status'
UNION ALL SELECT 'dubhe.t_agent_token_audit.reject_reason', COUNT(*) FROM information_schema.columns
 WHERE table_schema='dubhe_hub' AND table_name='t_agent_token_audit' AND column_name='reject_reason'
UNION ALL SELECT 'uc.sys_client.client_secret', COUNT(*) FROM information_schema.columns
 WHERE table_schema='user' AND table_name='sys_client' AND column_name='client_secret'
UNION ALL SELECT 'uc.sys_audit_log.high_risk', COUNT(*) FROM information_schema.columns
 WHERE table_schema='user' AND table_name='sys_audit_log' AND column_name='high_risk'
UNION ALL SELECT 'rag.doc_info.title', COUNT(*) FROM information_schema.columns
 WHERE table_schema='hola_rag' AND table_name='doc_info' AND column_name='title'
UNION ALL SELECT 'rag.acl_group.biz_domain', COUNT(*) FROM information_schema.columns
 WHERE table_schema='hola_rag' AND table_name='acl_group' AND column_name='biz_domain'
UNION ALL SELECT 'rag.acl_group.permission_tag', COUNT(*) FROM information_schema.columns
 WHERE table_schema='hola_rag' AND table_name='acl_group' AND column_name='permission_tag'
UNION ALL SELECT 'rag.audit_query_log.vector_source', COUNT(*) FROM information_schema.columns
 WHERE table_schema='hola_rag' AND table_name='audit_query_log' AND column_name='vector_source'
UNION ALL SELECT 'yibot.checkpoints.checkpoint_ns_hash', COUNT(*) FROM information_schema.columns
 WHERE table_schema='yibot' AND table_name='checkpoints' AND column_name='checkpoint_ns_hash'
UNION ALL SELECT 'yibot.alembic_version.version_num', COUNT(*) FROM information_schema.columns
 WHERE table_schema='yibot' AND table_name='alembic_version' AND column_name='version_num';

-- ---- 4. 反向校验：doc_chunk 不应再有 FULLTEXT 索引（V5 已删，期望 0）---------
SELECT COUNT(*) AS should_be_zero
FROM information_schema.statistics
WHERE table_schema='hola_rag' AND table_name='doc_chunk' AND index_type='FULLTEXT';

-- ---- 5. 约束抽查：HolaRAG 的 CHECK 约束（期望 13）----------------------------
SELECT COUNT(*) AS check_constraints
FROM information_schema.table_constraints
WHERE table_schema='hola_rag' AND constraint_type='CHECK';

-- ---- 6. 外键抽查：doc_chunk→doc_info、acl_user_group→acl_group（期望 2）------
SELECT COUNT(*) AS fk_count
FROM information_schema.referential_constraints
WHERE constraint_schema='hola_rag';

-- ---- 7. 外键指向关系明细（期望两行）-----------------------------------------
SELECT constraint_name, table_name, referenced_table_name
FROM information_schema.referential_constraints
WHERE constraint_schema='hola_rag';

-- ---- 8. 关键唯一索引抽查（期望全部为 1）-------------------------------------
SELECT 'dubhe.uk_agent_id' AS uk, COUNT(DISTINCT index_name) AS ok FROM information_schema.statistics
 WHERE table_schema='dubhe_hub' AND table_name='t_agent_info' AND index_name='uk_agent_id'
UNION ALL SELECT 'uc.uk_mobile', COUNT(DISTINCT index_name) FROM information_schema.statistics
 WHERE table_schema='user' AND table_name='sys_user' AND index_name='uk_mobile'
UNION ALL SELECT 'rag.uk_chunk_doc_content_occ', COUNT(DISTINCT index_name) FROM information_schema.statistics
 WHERE table_schema='hola_rag' AND table_name='doc_chunk' AND index_name='uk_chunk_doc_content_occ'
UNION ALL SELECT 'yibot.uk_feedback_target', COUNT(DISTINCT index_name) FROM information_schema.statistics
 WHERE table_schema='yibot' AND table_name='feedback' AND index_name='uk_feedback_target';
