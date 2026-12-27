-- =============================================================================
-- 50_seed_user_center_optional.sql —— user-center 种子数据（可选，离线装配用）
-- =============================================================================
-- ⚠ 正常路径**不需要**执行本文件：user-center 的 SeedService 在应用启动时
--   幂等装配（存在则更新、不存在则插入），内容与本文件逐条一致。
--   仅在「DB 先就位、应用暂不启动」或需要离线预置账号时使用。
--
-- 种子内容（对齐 SeedService）：
--   scope 字典 12 条（admin:* 前缀 = 高危变更，high_risk=1）
--   角色       3 条：user（内置）/ kb_admin / admin（内置）
--   角色-scope 绑定 17 条：user 5 + kb_admin 6 + admin 6
--   客户端     2 条：chatte（5173→6173 端口，见下）/ station（6174）
--   预置管理员 admin：bcrypt('admin')，cost 12，首登强制改密
-- =============================================================================

USE `user`;

-- ---- 1. scope 字典（12 条）-------------------------------------------------
-- 高危判定：template 以 'admin:' 开头 → high_risk=1
INSERT INTO sys_scope (template, description, high_risk, enabled) VALUES
  ('weather:*:read',     'scope 模板：weather:*:read',     0, 1),
  ('rights:{uid}:read',  'scope 模板：rights:{uid}:read',  0, 1),
  ('rights:{uid}:write', 'scope 模板：rights:{uid}:write', 0, 1),
  ('store:*:read',       'scope 模板：store:*:read',       0, 1),
  ('kb:*:read',          'scope 模板：kb:*:read',          0, 1),
  ('kb:*:write',         'scope 模板：kb:*:write',         0, 1),
  ('admin:user:read',    'scope 模板：admin:user:read',    1, 1),
  ('admin:user:write',   'scope 模板：admin:user:write',   1, 1),
  ('admin:role:write',   'scope 模板：admin:role:write',   1, 1),
  ('admin:scope:write',  'scope 模板：admin:scope:write',  1, 1),
  ('admin:client:write', 'scope 模板：admin:client:write', 1, 1),
  ('admin:audit:read',   'scope 模板：admin:audit:read',   1, 1)
ON DUPLICATE KEY UPDATE
  description = VALUES(description), high_risk = VALUES(high_risk), enabled = VALUES(enabled);

-- ---- 2. 角色（3 条）--------------------------------------------------------
INSERT INTO sys_role (code, name, description, builtin) VALUES
  ('user',     '普通用户',       '问诊用户的默认角色',                     1),
  ('kb_admin', '知识库管理员',   '可管理知识库内容',                       0),
  ('admin',    '平台管理员',     '用户 / 角色 / scope / 客户端 / 审计管理',  1)
ON DUPLICATE KEY UPDATE
  name = VALUES(name), description = VALUES(description), builtin = VALUES(builtin);

-- ---- 3. 角色-scope 绑定（17 条，先清后建，保证与基线一致）------------------
-- user     → 5 条
DELETE FROM sys_role_scope WHERE role_id = (SELECT id FROM sys_role WHERE code = 'user');
INSERT INTO sys_role_scope (role_id, scope_id)
SELECT (SELECT id FROM sys_role WHERE code = 'user'), id FROM sys_scope
WHERE template IN ('weather:*:read','rights:{uid}:read','rights:{uid}:write','store:*:read','kb:*:read');

-- kb_admin → user 全集 + kb:*:write
DELETE FROM sys_role_scope WHERE role_id = (SELECT id FROM sys_role WHERE code = 'kb_admin');
INSERT INTO sys_role_scope (role_id, scope_id)
SELECT (SELECT id FROM sys_role WHERE code = 'kb_admin'), id FROM sys_scope
WHERE template IN ('weather:*:read','rights:{uid}:read','rights:{uid}:write','store:*:read','kb:*:read','kb:*:write');

-- admin    → 6 条
DELETE FROM sys_role_scope WHERE role_id = (SELECT id FROM sys_role WHERE code = 'admin');
INSERT INTO sys_role_scope (role_id, scope_id)
SELECT (SELECT id FROM sys_role WHERE code = 'admin'), id FROM sys_scope
WHERE template IN ('admin:user:read','admin:user:write','admin:role:write',
                   'admin:scope:write','admin:client:write','admin:audit:read');

-- ---- 4. OIDC 客户端（2 条，公共客户端：client_secret 空串 + 强制 PKCE）-------
-- 回调白名单与前端 dev 端口对齐：Chatte vite 6173 / Station vite 6174
INSERT INTO sys_client (client_id, client_name, redirect_uris, post_logout_uris,
                        client_secret, require_pkce, access_token_ttl_min,
                        refresh_token_ttl_days, enabled) VALUES
  ('chatte',  'Chatte 用户端',      '["http://localhost:6173/callback"]', '[]', '', 1, 30, 7, 1),
  ('station', 'Station 用户中心门户', '["http://localhost:6174/callback"]', '[]', '', 1, 30, 7, 1)
ON DUPLICATE KEY UPDATE
  client_name = VALUES(client_name), redirect_uris = VALUES(redirect_uris),
  post_logout_uris = VALUES(post_logout_uris), client_secret = VALUES(client_secret),
  require_pkce = VALUES(require_pkce), access_token_ttl_min = VALUES(access_token_ttl_min),
  refresh_token_ttl_days = VALUES(refresh_token_ttl_days), enabled = VALUES(enabled);

-- ---- 5. 预置管理员（首登强制改密）------------------------------------------
-- 口令明文：admin（bcrypt cost 12，$2b$ 前缀，Java BCryptPasswordEncoder 兼容）
INSERT INTO sys_user (mobile, name, hash_pwd, disabled, must_change_pwd) VALUES
  ('admin', '平台管理员',
   '$2b$12$DrHWPuNkIXByy3WylnqIs.lwqvMXXOP1iQjpxUFk1iKOsbcDqLTdy', 0, 1)
ON DUPLICATE KEY UPDATE
  name = VALUES(name), hash_pwd = VALUES(hash_pwd);

INSERT INTO sys_user_role (user_id, role_id)
SELECT u.id, r.id FROM sys_user u, sys_role r
WHERE u.mobile = 'admin' AND r.code = 'admin'
  AND NOT EXISTS (
    SELECT 1 FROM sys_user_role ur
    WHERE ur.user_id = u.id AND ur.role_id = r.id);
