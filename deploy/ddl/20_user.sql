-- =============================================================================
-- 20_user.sql —— user-center 身份域（库：user）
-- =============================================================================
-- 真源：
--   user-center/src/main/resources/db/migration/
--     V1__init_user_schema.sql  身份五表 + OIDC 客户端注册 + 管理操作审计
--     V2__client_secret_column.sql  + sys_client.client_secret
--     V3__oauth2_authorization.sql  + oauth2_authorization（Spring Authorization Server 官方 schema）
--     V4__audit_high_risk.sql       + sys_audit_log.high_risk + idx_audit_high_risk
--
-- 说明：
--   1. 本文件是 V1~V4 全部执行后的终态，所有 ALTER 已合并进建表语句；
--   2. 全部 CREATE TABLE IF NOT EXISTS —— 可重复执行；
--   3. 表未显式指定字符集 → 继承库默认（utf8mb4 / utf8mb4_unicode_ci，
--      由 00_bootstrap_databases.sql 建库时固定）；
--   4. 迁移由 Flyway 管理（历史表 flyway_schema_history）。
--      正常路径：应用启动时 Flyway 自动建表 → 无需执行本文件；
--      离线路径：本文件手工灌表后，必须执行 90_flyway_history_alignment.sql。
--   5. 种子数据（admin 账号 / 角色 / scope / 客户端）见 50_seed_user_center_optional.sql
--      （正常路径由 SeedService 在应用启动时幂等写入）。
-- =============================================================================

USE `user`;

-- ---- 1. 用户账本（V1）------------------------------------------------------
CREATE TABLE IF NOT EXISTS sys_user (
  id              BIGINT PRIMARY KEY AUTO_INCREMENT,
  mobile          VARCHAR(20)  NOT NULL COMMENT '登录账号（手机号或预置账号admin）',
  name            VARCHAR(200) NOT NULL DEFAULT '' COMMENT '用户姓名',
  hash_pwd        VARCHAR(200) NOT NULL COMMENT 'bcrypt 哈希（cost 12）',
  disabled        TINYINT      NOT NULL DEFAULT 0,
  must_change_pwd TINYINT      NOT NULL DEFAULT 0 COMMENT '首登/重置后强制改密',
  gmt_create      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  gmt_update      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_delete       TINYINT      NOT NULL DEFAULT 0,
  version         INT          NOT NULL DEFAULT 0,
  UNIQUE KEY uk_mobile (mobile)
) COMMENT '用户账本';

-- ---- 2. 角色（V1）---------------------------------------------------------
CREATE TABLE IF NOT EXISTS sys_role (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  code        VARCHAR(64)  NOT NULL,
  name        VARCHAR(128) NOT NULL,
  description VARCHAR(256) NOT NULL DEFAULT '',
  builtin     TINYINT      NOT NULL DEFAULT 0 COMMENT '内置角色（user/admin）不可删',
  UNIQUE KEY uk_code (code)
) COMMENT '角色';

-- ---- 3. scope 字典（V1）---------------------------------------------------
CREATE TABLE IF NOT EXISTS sys_scope (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  template    VARCHAR(128) NOT NULL COMMENT 'scope 模板，如 rights:{uid}:read',
  description VARCHAR(256) NOT NULL DEFAULT '',
  high_risk   TINYINT      NOT NULL DEFAULT 0,
  enabled     TINYINT      NOT NULL DEFAULT 1,
  gmt_create  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  gmt_update  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_template (template)
) COMMENT 'scope 字典（Station 可配置）';

-- ---- 4. 角色-scope 绑定（V1）----------------------------------------------
CREATE TABLE IF NOT EXISTS sys_role_scope (
  role_id  BIGINT NOT NULL,
  scope_id BIGINT NOT NULL,
  PRIMARY KEY (role_id, scope_id)
) COMMENT '角色-scope 绑定';

-- ---- 5. 用户-角色绑定（V1）------------------------------------------------
CREATE TABLE IF NOT EXISTS sys_user_role (
  user_id    BIGINT NOT NULL,
  role_id    BIGINT NOT NULL,
  gmt_expire DATETIME NULL COMMENT '过期时间（NULL=永久），临时授权',
  gmt_create DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (user_id, role_id)
) COMMENT '用户-角色绑定（签发时过滤过期）';

-- ---- 6. OIDC 客户端注册（V1 + V2 的 client_secret）------------------------
-- client_secret：空串 = 公共客户端（SPA，强制 PKCE）；非空 = 机密客户端
-- （机密客户端若关闭 PKCE 必须有密钥，否则任何人可冒充）
CREATE TABLE IF NOT EXISTS sys_client (
  id                    BIGINT PRIMARY KEY AUTO_INCREMENT,
  client_id             VARCHAR(64)   NOT NULL COMMENT 'OIDC 客户端标识（chatte/station/...）',
  client_name           VARCHAR(128)  NOT NULL,
  redirect_uris         VARCHAR(1024) NOT NULL COMMENT '精确白名单，JSON 数组',
  post_logout_uris      VARCHAR(1024) NOT NULL DEFAULT '[]',
  require_pkce          TINYINT       NOT NULL DEFAULT 1 COMMENT 'SPA 强制 PKCE',
  access_token_ttl_min  INT           NOT NULL DEFAULT 30,
  refresh_token_ttl_days INT           NOT NULL DEFAULT 7,
  enabled               TINYINT       NOT NULL DEFAULT 1,
  gmt_create            DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  client_secret         VARCHAR(200)  NOT NULL DEFAULT '' COMMENT '机密客户端密钥；空=公共客户端',
  UNIQUE KEY uk_client_id (client_id)
) COMMENT 'OIDC 客户端注册（Station 可配置）';

-- ---- 7. 管理操作审计（V1 + V4 的 high_risk）--------------------------------
CREATE TABLE IF NOT EXISTS sys_audit_log (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  admin_uid   BIGINT      NOT NULL,
  action      VARCHAR(64) NOT NULL COMMENT 'user.disable / role.scope.update / client.create ...',
  target_type VARCHAR(32) NOT NULL,
  target_id   VARCHAR(64) NOT NULL,
  detail      JSON        NULL COMMENT 'before/after 摘要',
  trace_id    VARCHAR(64) NOT NULL DEFAULT '',
  gmt_create  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  high_risk   TINYINT     NOT NULL DEFAULT 0 COMMENT '高危变更标记（scope 字典 / 客户端回调地址等）',
  KEY idx_admin_time (admin_uid, gmt_create),
  KEY idx_audit_high_risk (high_risk, gmt_create)
) COMMENT '管理操作审计';

-- ---- 8. OAuth2 授权持久化（V3，Spring Authorization Server 官方 schema）----
-- 多实例一致性前提：授权码在实例 A 签发、令牌在实例 B 兑换 —— 授权记录必须
-- 落在共享存储（MySQL），否则负载均衡到另一实例兑换必然失败。
CREATE TABLE IF NOT EXISTS oauth2_authorization (
    id varchar(100) NOT NULL,
    registered_client_id varchar(100) NOT NULL,
    principal_name varchar(200) NOT NULL,
    authorization_grant_type varchar(100) NOT NULL,
    authorized_scopes varchar(1000) DEFAULT NULL,
    attributes blob DEFAULT NULL,
    state varchar(500) DEFAULT NULL,
    authorization_code_value blob DEFAULT NULL,
    authorization_code_issued_at timestamp DEFAULT NULL,
    authorization_code_expires_at timestamp DEFAULT NULL,
    authorization_code_metadata blob DEFAULT NULL,
    access_token_value blob DEFAULT NULL,
    access_token_issued_at timestamp DEFAULT NULL,
    access_token_expires_at timestamp DEFAULT NULL,
    access_token_metadata blob DEFAULT NULL,
    access_token_type varchar(100) DEFAULT NULL,
    access_token_scopes varchar(1000) DEFAULT NULL,
    oidc_id_token_value blob DEFAULT NULL,
    oidc_id_token_issued_at timestamp DEFAULT NULL,
    oidc_id_token_expires_at timestamp DEFAULT NULL,
    oidc_id_token_metadata blob DEFAULT NULL,
    refresh_token_value blob DEFAULT NULL,
    refresh_token_issued_at timestamp DEFAULT NULL,
    refresh_token_expires_at timestamp DEFAULT NULL,
    refresh_token_metadata blob DEFAULT NULL,
    user_code_value blob DEFAULT NULL,
    user_code_issued_at timestamp DEFAULT NULL,
    user_code_expires_at timestamp DEFAULT NULL,
    user_code_metadata blob DEFAULT NULL,
    device_code_value blob DEFAULT NULL,
    device_code_issued_at timestamp DEFAULT NULL,
    device_code_expires_at timestamp DEFAULT NULL,
    device_code_metadata blob DEFAULT NULL,
    PRIMARY KEY (id)
);
