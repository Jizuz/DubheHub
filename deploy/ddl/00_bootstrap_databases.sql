-- =============================================================================
-- 00_bootstrap_databases.sql —— 万能医疗生态：新机器 MySQL 初始化（root 执行）
-- =============================================================================
-- 覆盖范围：DubheHub / YiBot / mcp-servers / user-center / HolaRAG / veritas
--
-- 库与账号对应关系（与 DubheHub/docker/scripts/init-external-mysql.sh 一致）：
--   dubhe_hub    ← dubhe_hub        （DubheHub agent-gateway + llm-proxy 控制面）
--   user         ← dubhe_user_center（user-center 身份域）
--   hola_rag     ← hola             （HolaRAG 知识库权威源）
--   yibot        ← yibot            （YiBot 会话 / 反馈 / 证据）
--   chatte       ← 迁移专用（可选，仅在需要从旧剥离方库迁存量用户时建）
--
-- 最小权限原则：应用账号只对自己那一个库有权限，跨库只读走迁移专用账号。
-- 幂等：可重复执行（CREATE DATABASE/USER IF NOT EXISTS + ALTER USER 重置口令）。
--
-- 用法：
--   mysql -h <host> -P <port> -u root -p < 00_bootstrap_databases.sql
--   （口令建议用 MYSQL_PWD 环境变量传入，避免出现在命令行 / ps 输出里）
-- =============================================================================

-- ---- 1. 库（字符集统一 utf8mb4 / utf8mb4_unicode_ci）------------------------
CREATE DATABASE IF NOT EXISTS `dubhe_hub`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS `user`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS `hola_rag`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS `yibot`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

-- ---- 2. 应用账号 ----------------------------------------------------------
-- 口令默认值与 docker/.env 一致；上线前务必改密（ALTER USER 幂等重置）。
CREATE USER IF NOT EXISTS 'dubhe_hub'@'%' IDENTIFIED BY 'dubhe';
CREATE USER IF NOT EXISTS 'dubhe_user_center'@'%' IDENTIFIED BY 'test-pwd';
CREATE USER IF NOT EXISTS 'hola'@'%' IDENTIFIED BY 'hola';
CREATE USER IF NOT EXISTS 'yibot'@'%' IDENTIFIED BY 'yibot';

-- 迁移专用账号：仅在需要从 chatte 库迁存量用户时创建（用完即吊销）
-- CREATE USER IF NOT EXISTS 'uc_migrator'@'%' IDENTIFIED BY '<一次性口令>';
-- GRANT SELECT ON `chatte`.* TO 'uc_migrator'@'%';

GRANT ALL PRIVILEGES ON `dubhe_hub`.* TO 'dubhe_hub'@'%';
GRANT ALL PRIVILEGES ON `user`.*       TO 'dubhe_user_center'@'%';
GRANT ALL PRIVILEGES ON `hola_rag`.*   TO 'hola'@'%';
GRANT ALL PRIVILEGES ON `yibot`.*      TO 'yibot'@'%';

-- ---- 3. 口令对齐（幂等重置，与上一步 CREATE USER 保持一致）---------------
ALTER USER 'dubhe_hub'@'%' IDENTIFIED BY 'dubhe';
ALTER USER 'dubhe_user_center'@'%' IDENTIFIED BY 'test-pwd';
ALTER USER 'hola'@'%' IDENTIFIED BY 'hola';
ALTER USER 'yibot'@'%' IDENTIFIED BY 'yibot';

FLUSH PRIVILEGES;

-- =============================================================================
-- 之后执行（按需）：
--   10_dubhe_hub.sql   20_user.sql   30_hola_rag.sql   40_yibot.sql
--   90_flyway_history_alignment.sql   ← 仅当绕过应用自建表、手工灌 DDL 时才需要
--   99_verify.sql                    ← 校验
-- =============================================================================
