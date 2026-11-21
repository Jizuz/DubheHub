-- unify-gateway（G1/G3 配套存储）：etcd 策略下发链路的签发审计与计量上报落地
-- 对应 design.md §存储设计：控制面 MySQL 表变更

CREATE TABLE IF NOT EXISTS t_agent_token_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    agent_id VARCHAR(64) NOT NULL COMMENT '签发目标 Agent 标识',
    scopes VARCHAR(1024) NOT NULL COMMENT '授予的 scopes（逗号分隔）',
    ttl_minutes INT NOT NULL COMMENT '有效期（分钟）',
    issued_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '签发时间',
    trace_id VARCHAR(64) DEFAULT NULL COMMENT '请求追踪标识',
    KEY idx_agent_time (agent_id, issued_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='agent-token 签发审计';

CREATE TABLE IF NOT EXISTS t_metering_report (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    uid VARCHAR(64) NOT NULL COMMENT '用户标识',
    report_date DATE NOT NULL COMMENT '上报归属自然日',
    tokens BIGINT NOT NULL DEFAULT 0 COMMENT '累计 token 用量',
    source VARCHAR(32) NOT NULL DEFAULT 'yibot' COMMENT '上报来源',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次上报时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后上报时间',
    UNIQUE KEY uk_uid_date_source (uid, report_date, source)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Token 用量上报（同日同源幂等累加）';

-- 工具级风险等级（G2：L2 在线裁决判定依据；V1 的 risk_level 在 t_mcp_server 为服务级，此处为工具级）
ALTER TABLE t_mcp_tool
    ADD COLUMN risk_level TINYINT NOT NULL DEFAULT 1
    COMMENT '风险等级：1=普通查询(L1 本地判定)，2=高危写(L2 在线裁决)';
