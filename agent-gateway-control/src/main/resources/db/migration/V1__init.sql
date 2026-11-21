-- =====================================================================
-- add-agent-gateway V1 初始 schema
-- 依据：Agent网关方案.md §10（字段级） + design.md §2.1/§3.2/§3.3 增补
--   - t_credential 全部密钥字段密文存储（信封加密），禁止明文列
--   - t_audit_log 链式哈希：hash_sign + prev_hash + shard_id + seq
--   - t_data_key 支撑双版本密钥轮换（active/legacy 并存）
-- =====================================================================

-- 1. Agent 主体表
CREATE TABLE t_agent_info (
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

-- 2. MCP 服务注册表
CREATE TABLE t_mcp_server (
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

-- 3. MCP 工具表
CREATE TABLE t_mcp_tool (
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
    PRIMARY KEY (id),
    UNIQUE KEY uk_mcp_tool (mcp_id, tool_name),
    KEY idx_mcp_id (mcp_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'MCP 工具表';

-- 4. 凭证表（信封加密，禁止明文）
CREATE TABLE t_credential (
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

-- 5. 数据密钥表（双版本轮换：active/legacy 并存，design §3.2）
CREATE TABLE t_data_key (
    id                 BIGINT      NOT NULL AUTO_INCREMENT,
    key_version        VARCHAR(64) NOT NULL COMMENT '密钥版本号',
    encrypted_data_key TEXT        NOT NULL COMMENT 'KMS 加密的 data key 密文',
    kms_key_id         VARCHAR(64) NOT NULL COMMENT 'KMS CMK 标识',
    status             TINYINT     NOT NULL DEFAULT 1 COMMENT '1 active，2 legacy',
    create_time        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_key_version (key_version)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '数据密钥版本表（轮换）';

-- 6. 权限策略表
CREATE TABLE t_authz_policy (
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

-- 7. 配额规则表（本变更仅建表与基础 CRUD，计量聚合属 P2）
CREATE TABLE t_quota_rule (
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

-- 8. 审计日志表（链式哈希防篡改，独立表空间/备份策略）
CREATE TABLE t_audit_log (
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

-- 9. 流量策略表（限流/熔断/重试/降级/灰度，规则体 JSON）
CREATE TABLE t_flow_rule (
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
