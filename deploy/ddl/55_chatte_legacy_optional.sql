-- =============================================================================
-- 55_chatte_legacy_optional.sql —— 剥离方遗留库 chatte（可选）
-- =============================================================================
-- 什么时候需要：
--   仅当你要把**旧 Chatte 剥离方库**里的存量用户迁到 user 库时，
--   user-center 的 UserMigrationService 会跨库读 `chatte.user`，
--   此时才需要在同一 MySQL 实例上建 `chatte` 库 + `chatte.user` 表。
--
--   全新机器上**没有存量数据** → 不需要本文件，
--   迁移账号也不必创建（迁移完成后即吊销，见 design D12）。
--
-- 迁移映射（UserMigrationService）：
--   chatte.user.id           → user.sys_user.id   （保 id 平移：存量 session
--                                                       检查点 user-{uid}-{sid}
--                                                       与 Redis 配额键
--                                                       quota:llm:{uid}:{date} 不失效）
--   chatte.user.kb_admin=1  → 绑定角色 kb_admin，否则绑定角色 user
--   历史列 name/full_name/password/id_type/id_number/email **不迁移**
--   （password 明文列是 CR 红线）
-- =============================================================================

CREATE DATABASE IF NOT EXISTS `chatte`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

USE `chatte`;

-- 旧 Chatte 的用户表（迁移源）。仅历史结构，无业务数据。
CREATE TABLE IF NOT EXISTS `user` (
  id        BIGINT       NOT NULL COMMENT '主键（平移进 sys_user.id）',
  mobile    VARCHAR(20)  NOT NULL COMMENT '登录账号（手机号）',
  name      VARCHAR(200) NOT NULL DEFAULT '' COMMENT '用户姓名',
  hash_pwd  VARCHAR(200) NOT NULL DEFAULT '' COMMENT 'bcrypt 哈希',
  disabled  INT          NOT NULL DEFAULT 0 COMMENT '0 正常，1 禁用',
  kb_admin  INT          NOT NULL DEFAULT 0 COMMENT '1 = 知识库管理员',
  is_delete INT          NOT NULL DEFAULT 0 COMMENT '软删标记',
  PRIMARY KEY (id),
  UNIQUE KEY uk_mobile (mobile)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='旧 Chatte 用户表（剥离方遗留，迁移源）';

-- 迁移账号（跨库只读；用完即吊销）：
-- CREATE USER IF NOT EXISTS 'uc_migrator'@'%' IDENTIFIED BY '<一次性口令>';
-- GRANT SELECT ON `chatte`.* TO 'uc_migrator'@'%';
-- 对应 user-center 配置项：user-center.migration.url / .user / .password
