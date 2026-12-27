-- =============================================================================
-- 10_dubhe_hub.sql —— DubheHub 控制面 + LLM 治理域（库：dubhe_hub）
-- =============================================================================
-- 真源：
--   dubhe-agent-gateway/src/main/resources/db/migration/
--     V1__init.sql                   9 张表（Agent/MCP/凭证/密钥/授权/配额/审计/流控）
--     V2__unify_gateway_support.sql  + t_agent_token_audit + t_metering_report
--                                   + t_mcp_tool.risk_level
--     V3__agent_scope_grant.sql      + t_agent_scope_grant
--                                   + t_agent_token_audit.status / .reject_reason
--     V4__llm_init.sql               + t_llm_model / t_llm_candidate / t_llm_price
--                                   + t_llm_usage（自 dubhe-llm 迁入）
--
-- 说明：
--   1. 本文件是「V1~V4 全部执行后的终态」，所有 ALTER 已合并进建表语句；
--   2. 全部 CREATE TABLE IF NOT EXISTS —— 可重复执行；
--   3. 迁移由 Flyway 管理（历史表 agent_gw_flyway_history）。
--      正常路径：应用启动时 Flyway 自动建表 → 无需执行本文件；
--      离线路径：本文件手工灌表后，必须执行 90_flyway_history_alignment.sql。
-- =============================================================================

USE `dubhe_hub`;

-- ---- 1. Agent 主体表（V1）-------------------------------------------------
CREATE TABLE IF NOT EXISTS t_agent_info (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    agent_id    VARCHAR(64)  NOT NULL COMMENT '唯一 agentId',
    agent_name  VARCHAR(128) NOT NULL COMMENT 'Agent 名称',
    tenant_id   VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户',
    status      TINYINT      NOT NULL DEFAULT 1 COMMENT '0 禁用，1 启用',
    tags        VARCHAR(255) NULL COMMENT '标签、版本标签',
    creator     VARCHAR(64)  NULL COMMENT '创建人',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP
                             ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_id (agent_id),
    KEY idx_tenant (tenant_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'Agent 主体表';

-- ---- 2. MCP 服务注册表（V1）-----------------------------------------------
CREATE TABLE IF NOT EXISTS t_mcp_server (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    mcp_id      VARCHAR(64)  NOT NULL COMMENT '唯一 MCP 服务 ID',
    endpoint    VARCHAR(255) NOT NULL COMMENT 'MCP 地址',
    transport   VARCHAR(32)  NOT NULL DEFAULT 'http' COMMENT 'http / sse',
    auth_type   VARCHAR(32)  NOT NULL DEFAULT 'none' COMMENT 'none / bearer / mtls',
    risk_level  TINYINT      NOT NULL DEFAULT 1 COMMENT '1 普通查询，2 高危写操作',
    status      TINYINT      NOT NULL DEFAULT 1 COMMENT '0 禁用，1 启用',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP
                             ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_mcp_id (mcp_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'MCP 服务注册表';

-- ---- 3. MCP 工具表（V1 + V2 的 risk_level）---------------------------------
-- risk_level 为「工具级」风险等级（V2 追加，追加在末尾）：
--   1 = 普通查询（L1 本地判定）；2 = 高危写（L2 在线裁决）
CREATE TABLE IF NOT EXISTS t_mcp_tool (
    id                     BIGINT       NOT NULL AUTO_INCREMENT,
    mcp_id                 VARCHAR(64)  NOT NULL COMMENT '关联 MCP 服务',
    tool_name              VARCHAR(128) NOT NULL COMMENT '工具方法名',
    input_schema           TEXT         NULL COMMENT 'JSON 入参 schema',
    output_schema          TEXT         NULL COMMENT 'JSON 出参 schema',
    read_write_tag         TINYINT      NOT NULL DEFAULT 1 COMMENT '1 读，2 写',
    required_scopes        VARCHAR(512) NULL
                           COMMENT '期望 scope 模板，如 ehr:{owner}:read，多个逗号分隔',
    owner_param            VARCHAR(128) NULL
                           COMMENT '归属参数名，从请求 params 取值填充 scope 占位符',
    desensitize_strategy_id BIGINT      NULL COMMENT '脱敏策略 ID',
    sensitive_fields       VARCHAR(512) NULL
                           COMMENT '敏感字段声明（JSON 路径 + 掩码规则）',
    status                 TINYINT      NOT NULL DEFAULT 1,
    create_time            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    risk_level             TINYINT      NOT NULL DEFAULT 1
                           COMMENT '风险等级：1=普通查询(L1 本地判定)，2=高危写(L2 在线裁决)',
    PRIMARY KEY (id),
    UNIQUE KEY uk_mcp_tool (mcp_id, tool_name),
    KEY idx_mcp_id (mcp_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'MCP 工具表';

-- ---- 4. 凭证表（V1，信封加密，禁止明文）-----------------------------------
CREATE TABLE IF NOT EXISTS t_credential (
    id                 BIGINT      NOT NULL AUTO_INCREMENT,
    cred_id            VARCHAR(64) NOT NULL COMMENT '凭证唯一 ID',
    mcp_id             VARCHAR(64) NOT NULL COMMENT '关联 MCP',
    secret_cipher      TEXT        NOT NULL COMMENT '凭证密文（data key 加密）',
    encrypted_data_key TEXT        NOT NULL COMMENT 'KMS 加密的数据密钥（信封）',
    kms_key_id         VARCHAR(64) NOT NULL COMMENT 'KMS CMK 标识',
    key_version        VARCHAR(64) NOT NULL COMMENT '数据密钥版本，双版本轮换并存',
    expire_time        DATETIME    NULL COMMENT '过期时间',
    status             TINYINT     NOT NULL DEFAULT 1 COMMENT '0 吊销，1 正常',
    create_time        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_cred_id (cred_id),
    KEY idx_mcp (mcp_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'MCP 凭证表（信封加密）';

-- ---- 5. 数据密钥表（V1，双版本轮换 active/legacy 并存）--------------------
CREATE TABLE IF NOT EXISTS t_data_key (
    id                 BIGINT      NOT NULL AUTO_INCREMENT,
    key_version        VARCHAR(64) NOT NULL COMMENT '密钥版本号',
    encrypted_data_key TEXT        NOT NULL COMMENT 'KMS 加密的 data key 密文',
    kms_key_id         VARCHAR(64) NOT NULL COMMENT 'KMS CMK 标识',
    status             TINYINT     NOT NULL DEFAULT 1 COMMENT '1 active，2 legacy',
    create_time        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_key_version (key_version)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '数据密钥版本表（轮换）';

-- ---- 6. 权限策略表（V1）---------------------------------------------------
CREATE TABLE IF NOT EXISTS t_authz_policy (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    subject_type  VARCHAR(32)  NOT NULL COMMENT 'agent / user',
    subject_id    VARCHAR(64)  NOT NULL COMMENT '主体 ID',
    mcp_id        VARCHAR(64)  NOT NULL,
    tool_name     VARCHAR(128) NOT NULL,
    scope_pattern VARCHAR(255) NOT NULL
                  COMMENT 'scope 匹配模式，如 ehr:*:read；* 代表该 domain 全部资源',
    start_time    DATETIME     NULL COMMENT '生效开始',
    end_time      DATETIME     NULL COMMENT '生效结束',
    status        TINYINT      NOT NULL DEFAULT 1,
    PRIMARY KEY (id),
    KEY idx_subject (subject_type, subject_id, mcp_id, tool_name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '权限策略表';

-- ---- 7. 配额规则表（V1）---------------------------------------------------
CREATE TABLE IF NOT EXISTS t_quota_rule (
    id             BIGINT      NOT NULL AUTO_INCREMENT,
    subject_type   VARCHAR(32) NOT NULL COMMENT 'tenant / user / agent',
    subject_id     VARCHAR(64) NOT NULL,
    quota_type     VARCHAR(32) NOT NULL
                   COMMENT 'session、mcp_call、input_token、output_token',
    quota_limit    BIGINT      NOT NULL COMMENT '上限',
    warn_threshold BIGINT      NULL COMMENT '告警阈值',
    period         VARCHAR(32) NOT NULL DEFAULT 'day' COMMENT 'day / hour',
    status         TINYINT     NOT NULL DEFAULT 1,
    PRIMARY KEY (id),
    KEY idx_subject (subject_type, subject_id, quota_type, period)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '配额规则表';

-- ---- 8. 审计日志表（V1，链式哈希防篡改）-----------------------------------
CREATE TABLE IF NOT EXISTS t_audit_log (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    trace_id     VARCHAR(128) NOT NULL COMMENT '全链路 traceId',
    subject_type VARCHAR(32)  NULL COMMENT '主体类型',
    subject_id   VARCHAR(64)  NULL COMMENT '主体 ID',
    agent_id     VARCHAR(64)  NULL,
    mcp_id       VARCHAR(64)  NULL,
    tool_name    VARCHAR(128) NULL,
    resource_id  VARCHAR(64)  NULL COMMENT 'scope 中 resource_id 原值',
    operate_type VARCHAR(32)  NOT NULL COMMENT 'chat / mcp_call',
    result       TINYINT      NOT NULL COMMENT '0 失败，1 成功',
    error_msg    VARCHAR(512) NULL,
    operate_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    hash_sign    VARCHAR(128) NOT NULL COMMENT '防篡改哈希签名',
    prev_hash    VARCHAR(128) NOT NULL COMMENT '前一条哈希（链式）',
    shard_id     VARCHAR(64)  NOT NULL COMMENT '分片 ID（片内单写入者）',
    seq          BIGINT       NOT NULL COMMENT '片内单调序号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_shard_seq (shard_id, seq),
    KEY idx_trace (trace_id),
    KEY idx_time (operate_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '审计日志（防篡改链）';

-- ---- 9. 流量策略表（V1，限流/熔断/重试/降级/灰度）-------------------------
CREATE TABLE IF NOT EXISTS t_flow_rule (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    rule_key     VARCHAR(128) NOT NULL COMMENT '策略唯一键，如 rl:{tenant}、cb:{mcpId}',
    rule_type    VARCHAR(32)  NOT NULL
                 COMMENT 'ratelimit / circuitbreaker / retry / degrade / gray',
    subject_type VARCHAR(32)  NULL COMMENT '适用主体类型，NULL 表示全局',
    subject_id   VARCHAR(64)  NULL,
    rule_value   TEXT         NOT NULL COMMENT '规则体 JSON（阈值、窗口等）',
    status       TINYINT      NOT NULL DEFAULT 1,
    create_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP
                              ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_rule_key (rule_key),
    KEY idx_rule (rule_type, subject_type, subject_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '流量策略表';

-- ---- 10. agent-token 签发审计（V2 + V3 增列）------------------------------
-- 列序：status / reject_reason 由 V3 用 AFTER 插在 scopes 之后
CREATE TABLE IF NOT EXISTS t_agent_token_audit (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    agent_id      VARCHAR(64)  NOT NULL COMMENT '签发目标 Agent 标识',
    scopes        VARCHAR(1024) NOT NULL COMMENT '授予的 scopes（逗号分隔）',
    status        VARCHAR(16)  NOT NULL DEFAULT 'ISSUED'
                  COMMENT 'ISSUED 已签发 / REJECTED 被拒',
    reject_reason VARCHAR(255) NULL
                  COMMENT '拒绝原因（含未命中的 scope）',
    ttl_minutes   INT          NOT NULL COMMENT '有效期（分钟）',
    issued_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '签发时间',
    trace_id      VARCHAR(64)  DEFAULT NULL COMMENT '请求追踪标识',
    PRIMARY KEY (id),
    KEY idx_agent_time (agent_id, issued_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='agent-token 签发审计';

-- ---- 11. Token 用量上报（V2）-----------------------------------------------
CREATE TABLE IF NOT EXISTS t_metering_report (
    id           BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    uid          VARCHAR(64) NOT NULL COMMENT '用户标识',
    report_date  DATE        NOT NULL COMMENT '上报归属自然日',
    tokens       BIGINT      NOT NULL DEFAULT 0 COMMENT '累计 token 用量',
    source       VARCHAR(32) NOT NULL DEFAULT 'yibot' COMMENT '上报来源',
    created_at   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次上报时间',
    updated_at   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP
                            ON UPDATE CURRENT_TIMESTAMP COMMENT '最后上报时间',
    UNIQUE KEY uk_uid_date_source (uid, report_date, source),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Token 用量上报（同日同源幂等累加）';

-- ---- 12. Agent 级 scope 授权（V3）-----------------------------------------
-- 与 t_authz_policy 边界：后者「工具级 RBAC + 数据 scope pattern」，
-- 前者「令牌级授予」——粒度不同，不合并。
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
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'Agent 级 scope 授权（agent-token 签发白名单）';

-- ---- 13. LLM 模型注册表（V4）-----------------------------------------------
-- 治理维度是 model_code（业务语义别名）而非厂商模型名：
-- 厂商模型下线只改别名映射，业务零发版。
CREATE TABLE IF NOT EXISTS t_llm_model (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    model_code        VARCHAR(64)  NOT NULL COMMENT '业务语义别名，如 med-compose',
    provider          VARCHAR(32)  NOT NULL COMMENT '厂商标识 dashscope / zhipu / ...',
    upstream_model    VARCHAR(128) NOT NULL COMMENT '厂商侧模型标识',
    base_url          VARCHAR(255) NOT NULL COMMENT '厂商 base_url',
    credential_id     VARCHAR(64)  NOT NULL COMMENT '→ t_credential.cred_id（proxy 每次调用实时取明文，不缓存）',
    capabilities      JSON         NOT NULL COMMENT '能力位 function_calling/json_schema/streaming/vision',
    context_window    INT          NULL COMMENT '上下文窗口',
    fallback_allowed  TINYINT      NOT NULL DEFAULT 1 COMMENT '是否允许静默降级候选',
    min_quality_tier  VARCHAR(32)  NULL COMMENT '最低质量档位，低于则不切换',
    status            TINYINT      NOT NULL DEFAULT 1,
    create_time       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_code (model_code),
    KEY idx_provider (provider, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='LLM 模型注册表';

-- ---- 14. LLM 候选链（V4）---------------------------------------------------
CREATE TABLE IF NOT EXISTS t_llm_candidate (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    model_code        VARCHAR(64)  NOT NULL COMMENT '→ t_llm_model.model_code',
    seq               INT          NOT NULL COMMENT '切换顺序，小的优先',
    provider          VARCHAR(32)  NOT NULL,
    upstream_model    VARCHAR(128) NOT NULL,
    base_url          VARCHAR(255) NOT NULL,
    credential_id     VARCHAR(64)  NOT NULL,
    timeout_ms        INT          NOT NULL DEFAULT 30000 COMMENT '单候选超时（毫秒）',
    weight            INT          NOT NULL DEFAULT 100 COMMENT '同层权重预留',
    status            TINYINT      NOT NULL DEFAULT 1,
    create_time       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_seq (model_code, seq),
    KEY idx_model_status (model_code, status, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='LLM 候选链';

-- ---- 15. LLM 价目（V4，版本化：厂商调价不改历史账）-------------------------
CREATE TABLE IF NOT EXISTS t_llm_price (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    model_code        VARCHAR(64)  NOT NULL,
    provider          VARCHAR(32)  NOT NULL,
    input_price       DECIMAL(12,6) NOT NULL COMMENT '每千 token 价格',
    output_price      DECIMAL(12,6) NOT NULL,
    currency          VARCHAR(8)   NOT NULL DEFAULT 'CNY',
    effective_from    DATETIME     NOT NULL,
    effective_to      DATETIME     NULL COMMENT 'NULL = 当前有效',
    PRIMARY KEY (id),
    KEY idx_model_eff (model_code, effective_from)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='LLM 价目';

-- ---- 16. LLM 用量账本（V4，幂等键 request_id）------------------------------
CREATE TABLE IF NOT EXISTS t_llm_usage (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    request_id        VARCHAR(128) NOT NULL COMMENT 'X-Request-Id，幂等键',
    uid               VARCHAR(64)  NOT NULL COMMENT '计量主体（OBO 解析）',
    model_code        VARCHAR(64)  NOT NULL COMMENT '请求的别名',
    provider          VARCHAR(32)  NOT NULL COMMENT '实际命中的厂商',
    upstream_model    VARCHAR(128) NOT NULL,
    prompt_tokens     BIGINT       NOT NULL DEFAULT 0,
    completion_tokens BIGINT       NOT NULL DEFAULT 0,
    cached_tokens     BIGINT       NOT NULL DEFAULT 0,
    cost_amount       DECIMAL(14,6) NOT NULL DEFAULT 0,
    latency_ms        INT          NOT NULL DEFAULT 0,
    http_status       INT          NOT NULL,
    attempt_count     INT          NOT NULL DEFAULT 1 COMMENT '含重试与切换的尝试次数',
    fallback_from     VARCHAR(64)  NULL COMMENT '切换来源 model_code',
    cache_hit         TINYINT      NOT NULL DEFAULT 0,
    error_kind        VARCHAR(32)  NULL COMMENT 'retryable/switchable/fatal_biz',
    create_time       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_request (request_id),
    KEY idx_uid_time (uid, create_time),
    KEY idx_model_time (model_code, create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='LLM 用量账本';
