-- =============================================================================
-- 40_yibot.sql —— YiBot 会话/反馈/证据 + LangGraph 检查点（库：yibot）
-- =============================================================================
-- 真源：
--   1. alembic/versions/
--        0001_baseline_session.py       session / session_message
--        0002_add_feedback_and_evidence.py  feedback / session_evidence
--      （下方 DDL 由 `alembic upgrade --sql` 离线生成，与应用实际建表逐字一致）
--   2. langgraph-checkpoint-mysql 的 MIGRATIONS（22 条）终态
--      —— 由 langgraph/checkpoint/mysql/base.py 的 MIGRATIONS 列表实跑导出
--
-- ⚠ 关键事实（易踩坑，务必留意）：
--   YiBot 的 create_checkpointer() **从未调用 checkpointer.setup()**，
--   而 langgraph 的 setup() 文档明确要求「MUST be called directly by the user」。
--   → 4 张 checkpointer 表**不会由应用自动创建**，必须由本 DDL 建；
--   → 且 checkpoint_migrations 必须预置 v=0..21（22 条迁移的完整水位），
--     否则将来一旦有人补调 setup()，会重跑 CREATE INDEX 等语句而报错。
--
-- 说明：
--   1. 业务表 create_time / update_time 的默认值在 ORM 侧（Python default=datetime.now），
--      **不是** server_default → 建表语句里没有 DEFAULT CURRENT_TIMESTAMP，
--      手工 INSERT 时必须显式给出这两个时间值（应用走 ORM 不受影响）。
--   2. 全部 CREATE TABLE IF NOT EXISTS —— 可重复执行。
-- =============================================================================

USE `yibot`;

-- ---- 1. 会话主表（alembic 0001）--------------------------------------------
CREATE TABLE IF NOT EXISTS session (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    create_time DATETIME NOT NULL,
    last_active_time DATETIME NOT NULL,
    close_time DATETIME,
    PRIMARY KEY (id),
    CONSTRAINT uq_session_session_id UNIQUE (session_id)
) CHARSET=utf8mb4;

-- ---- 2. 会话消息（alembic 0001）--------------------------------------------
CREATE TABLE IF NOT EXISTS session_message (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id VARCHAR(64) NOT NULL,
    type INTEGER,
    content TEXT,
    create_time DATETIME NOT NULL,
    PRIMARY KEY (id)
) CHARSET=utf8mb4;

-- ---- 3. 用户反馈（alembic 0002）--------------------------------------------
-- 会话级反馈用 message_id=0 占位（MySQL 唯一索引视 NULL 互异）
CREATE TABLE IF NOT EXISTS feedback (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    target VARCHAR(16) NOT NULL,
    message_id BIGINT NOT NULL DEFAULT '0',
    rating VARCHAR(8),
    score INTEGER,
    tags VARCHAR(255),
    reason VARCHAR(500),
    agent VARCHAR(32),
    intent_kind VARCHAR(16),
    trace_id VARCHAR(64),
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_feedback_target UNIQUE (session_id, target, message_id),
    KEY idx_feedback_user_time (user_id, create_time),
    KEY idx_feedback_session (session_id)
) CHARSET=utf8mb4 COMMENT='用户反馈（业务数据归属 chatte 库）' ENGINE=InnoDB;

-- ---- 4. 会话轮次元数据证据（alembic 0002）-----------------------------------
-- 只存元数据（生效 Agent / 队首意图 / 工具名 / 引用数 / 检索命中 / 链路 / 耗时），
-- **不含任何原文**——供 veritas 离线评测器复现「当时走了哪条路」。
CREATE TABLE IF NOT EXISTS session_evidence (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id VARCHAR(64) NOT NULL,
    turn_index INTEGER NOT NULL,
    agent VARCHAR(32) NOT NULL,
    intent_kind VARCHAR(16),
    tool_names VARCHAR(255),
    source_count INTEGER NOT NULL DEFAULT '0',
    kb_no_hit BOOL NOT NULL DEFAULT false,
    trace_id VARCHAR(64),
    duration_ms INTEGER,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_evidence_turn UNIQUE (session_id, turn_index),
    KEY idx_evidence_session (session_id),
    KEY idx_evidence_create (create_time)
) CHARSET=utf8mb4 COMMENT='会话轮次元数据证据（不含原文）' ENGINE=InnoDB;

-- ---- 5. alembic 版本表（alembic 自身维护）-----------------------------------
-- 水位 = 0002_add_feedback_and_evidence（= 当前 head）
-- 有了它，后续 `alembic upgrade head` 才是幂等空操作；否则会重复建表报错。
CREATE TABLE IF NOT EXISTS alembic_version (
    version_num VARCHAR(32) NOT NULL,
    CONSTRAINT alembic_version_pkc PRIMARY KEY (version_num)
) CHARSET=utf8mb4;

INSERT INTO alembic_version (version_num)
SELECT '0002_add_feedback_and_evidence'
WHERE NOT EXISTS (SELECT 1 FROM alembic_version WHERE version_num = '0002_add_feedback_and_evidence');

-- =============================================================================
-- 6~9. LangGraph 检查点表（langgraph-checkpoint-mysql 22 条迁移的终态）
--   checkpoint_ns_hash 是**普通列**（非 STORED 生成列），由应用 UPSERT 时写入
--   UNHEX(MD5(checkpoint_ns))；主键因此不含 checkpoint_ns 原值（避开主键长度上限）。
-- =============================================================================

-- ---- 6. 检查点主表 ---------------------------------------------------------
CREATE TABLE IF NOT EXISTS checkpoints (
    thread_id VARCHAR(150) NOT NULL,
    checkpoint_ns VARCHAR(2000) NOT NULL DEFAULT '',
    checkpoint_id VARCHAR(150) NOT NULL,
    parent_checkpoint_id VARCHAR(150),
    type VARCHAR(150),
    checkpoint JSON NOT NULL,
    metadata JSON NOT NULL DEFAULT ('{}'),
    checkpoint_ns_hash BINARY(16) NOT NULL,
    PRIMARY KEY (thread_id, checkpoint_ns_hash, checkpoint_id),
    KEY checkpoints_thread_id_idx (thread_id),
    KEY checkpoints_checkpoint_id_idx (checkpoint_id)
) CHARSET=utf8mb4;

-- ---- 7. 检查点大对象（分片正文）---------------------------------------------
CREATE TABLE IF NOT EXISTS checkpoint_blobs (
    thread_id VARCHAR(150) NOT NULL,
    checkpoint_ns VARCHAR(2000) NOT NULL DEFAULT '',
    channel VARCHAR(150) NOT NULL,
    version VARCHAR(150) NOT NULL,
    type VARCHAR(150) NOT NULL,
    `blob` LONGBLOB,
    checkpoint_ns_hash BINARY(16) NOT NULL,
    PRIMARY KEY (thread_id, checkpoint_ns_hash, channel, version),
    KEY checkpoint_blobs_thread_id_idx (thread_id)
) CHARSET=utf8mb4;

-- ---- 8. 检查点写入（待处理消息）---------------------------------------------
CREATE TABLE IF NOT EXISTS checkpoint_writes (
    thread_id VARCHAR(150) NOT NULL,
    checkpoint_ns VARCHAR(2000) NOT NULL DEFAULT '',
    checkpoint_id VARCHAR(150) NOT NULL,
    task_id VARCHAR(150) NOT NULL,
    idx INTEGER NOT NULL,
    channel VARCHAR(150) NOT NULL,
    type VARCHAR(150),
    `blob` LONGBLOB NOT NULL,
    checkpoint_ns_hash BINARY(16) NOT NULL,
    task_path VARCHAR(2000) NOT NULL DEFAULT '',
    PRIMARY KEY (thread_id, checkpoint_ns_hash, checkpoint_id, task_id, idx),
    KEY checkpoint_writes_thread_id_idx (thread_id)
) CHARSET=utf8mb4;

-- ---- 9. 检查点迁移水位表 ----------------------------------------------------
CREATE TABLE IF NOT EXISTS checkpoint_migrations (
    v INTEGER PRIMARY KEY
) CHARSET=utf8mb4;

-- 预置 22 条迁移的完整水位（v = 0..21），使将来的 setup() 成为空操作。
INSERT INTO checkpoint_migrations (v) VALUES
 (0),(1),(2),(3),(4),(5),(6),(7),(8),(9),(10),(11),(12),(13),(14),(15),(16),(17),(18),(19),(20),(21)
ON DUPLICATE KEY UPDATE v = VALUES(v);
