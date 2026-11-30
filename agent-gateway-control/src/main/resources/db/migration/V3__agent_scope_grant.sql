-- =====================================================================
-- V3 agent-token 签发侧 scope 授权
--
-- 为什么需要：
--   签发端点 POST /internal/agent/token 此前只校验 scopes 非空，
--   实际是「要什么给什么」——内部服务只要能访问该端点，就能签出
--   kb:*:write 这类高权限令牌。数据面有 L1/L2 两道 scope 判定，
--   签发路径一道都没有。
--   落 HolaRAG 知识库管理面（删除是删数据的高危操作）之后，
--   「谁能删知识库」取决于调用方随手写在请求体里的一个字符串，
--   不可接受。因此把授权补到签发侧：
--   授予某个 Agent 某类 scope，成为一次可登记、可撤销、可审计的显式动作。
--
-- 表设计：
--   t_agent_scope_grant —— agent → scope 模式授权；
--   与 t_authz_policy 的边界：后者是「工具级 RBAC + 数据 scope pattern」
--   （谁��能调哪个工具、能碰哪些资源），前者是「令牌级授予」
--   （能拿到哪些 scope 的令牌）。两者粒度不同，不合并。
--
-- 存量兼容：
--   t_agent_token_audit 只增列，既有行 status 默认 ISSUED，
--   不需要回填、不改既有行语义。
-- =====================================================================

CREATE TABLE IF NOT EXISTS t_agent_scope_grant (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    agent_id      VARCHAR(64)  NOT NULL COMMENT '被授权 Agent 标识',
    scope_pattern VARCHAR(128) NOT NULL COMMENT '授权模式 {domain}:{resource_id}:{action}，resource_id 段可为 *',
    remark        VARCHAR(255) NULL COMMENT '授权说明（谁、为什么授予）',
    status        TINYINT      NOT NULL DEFAULT 1 COMMENT '1 生效，0 撤销（软删，保留痕迹）',
    creator       VARCHAR(64)  NULL COMMENT '登记人',
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '登记时间',
    update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP
                             ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_scope (agent_id, scope_pattern),
    KEY idx_agent_status (agent_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Agent 级 scope 授权（agent-token 签发白名单）';

ALTER TABLE t_agent_token_audit
    ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'ISSUED'
        COMMENT 'ISSUED 已签发 / REJECTED 被拒' AFTER scopes,
    ADD COLUMN reject_reason VARCHAR(255) NULL
        COMMENT '拒绝原因（含未命中的 scope）' AFTER status;
