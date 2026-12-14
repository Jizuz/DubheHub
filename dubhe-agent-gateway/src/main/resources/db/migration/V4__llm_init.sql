-- V4：LLM 治理域初始表（模型注册 / 候选链 / 价目 / 用量账本）——自独立应用 dubhe-llm 的 V1 原样迁入
-- 对应《LLM 网关设计方案》§4 数据模型；表前缀 t_llm_ 与控制面既有表并存同库。
-- 全部 CREATE TABLE IF NOT EXISTS：已运行过 dubhe-llm 的库重放零破坏（V4 幂等接管）。

-- 1. 模型注册表：业务语义别名 → 厂商实现
--    治理维度是 model_code（非厂商模型名）：厂商模型下线只改别名映射，业务零发版。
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

-- 2. 候选链：同一 model_code 的有序候选（容灾切换顺序）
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

-- 3. 价目（版本化：厂商调价不改历史账）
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

-- 4. 用量账本（成本归因；明细级）
--    幂等键 request_id：数据面代理每次调用上报一条，重传不重复计费。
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
