-- =============================================================================
-- 90_flyway_history_alignment.sql —— Flyway 历史表对齐（仅「离线手工灌 DDL」时需要）
-- =============================================================================
-- 为什么需要：
--   DubheHub / user-center / HolaRAG 的表结构由 **Flyway** 版本化管理。
--   若你用 10_/20_/30_*.sql 手工把表建好，而没有跑历史表对齐，
--   应用启动时 Flyway 会报：
--       "Found non-empty schema(s) but no schema history table!
--        Use baseline() or set baselineOnMigrate to true to initialize the schema history table."
--   ——HolaRAG 更是显式设置 baseline-on-migrate: false（刻意不让 Flyway 静默 baseline），
--     所以**必须**用本文件把「V1~Vn 已执行」如实登记进历史表。
--
-- 何时**不需要**本文件（推荐路径）：
--   只建库建号（00_bootstrap_databases.sql），然后让应用启动时自建表：
--     DubheHub   Flyway（历史表 agent_gw_flyway_history）
--     user-center Flyway（历史表 flyway_schema_history）
--     HolaRAG    Flyway（历史表 flyway_schema_history，baseline-on-migrate=false）
--     YiBot      alembic（历史表 alembic_version，见 40_yibot.sql）
--   → 此时表由应用自己建，本文件**不要**执行（否则会出现"已应用但未记录"的错位）。
--
-- checksum 来源与校验：
--   Flyway 10.x 的 checksum = 逐行 CRC32（行分隔符不参与、首行去 BOM），
--   已用本机 Flyway-core 10.10.0 的 ChecksumCalculator 实现复刻，
--   并与线上 user 库 flyway_schema_history 的 4 条记录**逐条比对一致**后才用于其余两库。
-- =============================================================================

-- =============================================================================
-- 1. user 库（user-center，V1~V4）
-- =============================================================================
USE `user`;

CREATE TABLE IF NOT EXISTS flyway_schema_history (
  `installed_rank` int NOT NULL,
  `version` varchar(50) DEFAULT NULL,
  `description` varchar(200) NOT NULL,
  `type` varchar(20) NOT NULL,
  `script` varchar(1000) NOT NULL,
  `checksum` int DEFAULT NULL,
  `installed_by` varchar(100) NOT NULL,
  `installed_on` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `execution_time` int NOT NULL,
  `success` tinyint(1) NOT NULL,
  PRIMARY KEY (`installed_rank`),
  KEY `flyway_schema_history_s_idx` (`success`)
) ENGINE=InnoDB;

INSERT INTO flyway_schema_history
  (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
VALUES
  (1, '1', 'init user schema',        'SQL', 'V1__init_user_schema.sql',       2147275580,  CURRENT_USER(), 0, 1),
  (2, '2', 'client secret column',    'SQL', 'V2__client_secret_column.sql',   1047906751,  CURRENT_USER(), 0, 1),
  (3, '3', 'oauth2 authorization',    'SQL', 'V3__oauth2_authorization.sql',   -524333457,  CURRENT_USER(), 0, 1),
  (4, '4', 'audit high risk',         'SQL', 'V4__audit_high_risk.sql',        -451223629,  CURRENT_USER(), 0, 1)
ON DUPLICATE KEY UPDATE
  version = VALUES(version), description = VALUES(description), type = VALUES(type),
  script = VALUES(script), checksum = VALUES(checksum), success = VALUES(success);

-- =============================================================================
-- 2. dubhe_hub 库（DubheHub agent-gateway，历史表名被显式改过：agent_gw_flyway_history）
-- =============================================================================
USE `dubhe_hub`;

CREATE TABLE IF NOT EXISTS agent_gw_flyway_history (
  `installed_rank` int NOT NULL,
  `version` varchar(50) DEFAULT NULL,
  `description` varchar(200) NOT NULL,
  `type` varchar(20) NOT NULL,
  `script` varchar(1000) NOT NULL,
  `checksum` int DEFAULT NULL,
  `installed_by` varchar(100) NOT NULL,
  `installed_on` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `execution_time` int NOT NULL,
  `success` tinyint(1) NOT NULL,
  PRIMARY KEY (`installed_rank`),
  KEY `flyway_schema_history_s_idx` (`success`)
) ENGINE=InnoDB;

INSERT INTO agent_gw_flyway_history
  (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
VALUES
  (1, '1', 'init',                 'SQL', 'V1__init.sql',                 889878010,  CURRENT_USER(), 0, 1),
  (2, '2', 'unify gateway support','SQL', 'V2__unify_gateway_support.sql',559705099, CURRENT_USER(), 0, 1),
  (3, '3', 'agent scope grant',    'SQL', 'V3__agent_scope_grant.sql',    845056592,  CURRENT_USER(), 0, 1),
  (4, '4', 'llm init',             'SQL', 'V4__llm_init.sql',            -1959132926, CURRENT_USER(), 0, 1)
ON DUPLICATE KEY UPDATE
  version = VALUES(version), description = VALUES(description), type = VALUES(type),
  script = VALUES(script), checksum = VALUES(checksum), success = VALUES(success);

-- =============================================================================
-- 3. hola_rag 库（HolaRAG rag-web，V1~V10）
-- =============================================================================
USE `hola_rag`;

CREATE TABLE IF NOT EXISTS flyway_schema_history (
  `installed_rank` int NOT NULL,
  `version` varchar(50) DEFAULT NULL,
  `description` varchar(200) NOT NULL,
  `type` varchar(20) NOT NULL,
  `script` varchar(1000) NOT NULL,
  `checksum` int DEFAULT NULL,
  `installed_by` varchar(100) NOT NULL,
  `installed_on` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `execution_time` int NOT NULL,
  `success` tinyint(1) NOT NULL,
  PRIMARY KEY (`installed_rank`),
  KEY `flyway_schema_history_s_idx` (`success`)
) ENGINE=InnoDB;

INSERT INTO flyway_schema_history
  (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
VALUES
  ( 1, '1',  'core schema',             'SQL', 'V1__core_schema.sql',             -1962657276, CURRENT_USER(), 0, 1),
  ( 2, '2',  'auth audit',              'SQL', 'V2__auth_audit.sql',              1774890442,  CURRENT_USER(), 0, 1),
  ( 3, '3',  'tx message',              'SQL', 'V3__tx_message.sql',              89834588,   CURRENT_USER(), 0, 1),
  ( 4, '4',  'ops governance',          'SQL', 'V4__ops_governance.sql',         -1091347829, CURRENT_USER(), 0, 1),
  ( 5, '5',  'drop mysql fts',          'SQL', 'V5__drop_mysql_fts.sql',         -1526062022, CURRENT_USER(), 0, 1),
  ( 6, '6',  'acl group scope columns', 'SQL', 'V6__acl_group_scope_columns.sql', 538751358,  CURRENT_USER(), 0, 1),
  ( 7, '7',  'document title',          'SQL', 'V7__document_title.sql',          1781340038,  CURRENT_USER(), 0, 1),
  ( 8, '8',  'admin operation audit',   'SQL', 'V8__admin_operation_audit.sql',   66502255,   CURRENT_USER(), 0, 1),
  ( 9, '9',  'embedding failover',      'SQL', 'V9__embedding_failover.sql',      874871693,  CURRENT_USER(), 0, 1),
  (10, '10', 'task lock table',         'SQL', 'V10__task_lock_table.sql',       -1872115013, CURRENT_USER(), 0, 1)
ON DUPLICATE KEY UPDATE
  version = VALUES(version), description = VALUES(description), type = VALUES(type),
  script = VALUES(script), checksum = VALUES(checksum), success = VALUES(success);
