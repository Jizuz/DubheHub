-- =============================================================================
-- 30_hola_rag.sql —— HolaRAG 知识库权威源（库：hola_rag）
-- =============================================================================
-- 真源：
--   rag-web/src/main/resources/db/migration/
--     V1__core_schema.sql            doc_info / doc_chunk（含 ngram FULLTEXT 索引）
--     V2__auth_audit.sql             acl_group / acl_user_group / audit_query_log
--     V3__tx_message.sql             tx_log / mq_idempotent / index_version
--     V4__ops_governance.sql         reconcile_report / rebuild_task / ingest_task / dlq_review
--     V5__drop_mysql_fts.sql         DROP FULLTEXT ft_chunk_text（关键词召回改走 ES BM25）
--     V6__acl_group_scope_columns.sql acl_group + biz_domain / permission_tag / CHECK
--     V7__document_title.sql         doc_info + title
--     V8__admin_operation_audit.sql  audit_admin_log
--     V9__embedding_failover.sql     chunk_vector_state + audit_query_log.vector_source
--     V10__task_lock_table.sql       shedlock
--
-- 说明：
--   1. 本文件是 V1~V10 全部执行后的终态，所有 ALTER 已合并进建表语句
--      —— 故 doc_chunk 上**没有** ft_chunk_text 全文索引（V5 已删除），
--         这是与迁移链一致的正确终态；
--   2. 全部 CREATE TABLE IF NOT EXISTS —— 可重复执行；
--   3. 字符集：V1~V4、V6 起的表显式 COLLATE utf8mb4_0900_ai_ci；
--      V8 / V9 / V10 新增的表只写 CHARSET=utf8mb4（排序规则继承库默认）—— 与迁移一致；
--   4. 迁移由 Flyway 管理（历史表 flyway_schema_history）。
--      正常路径：应用启动时 Flyway 自动建表 → 无需执行本文件；
--      离线路径：本文件手工灌表后，必须执行 90_flyway_history_alignment.sql。
-- =============================================================================

USE `hola_rag`;

-- ---- 1. 文档主表（V1 + V7 的 title）----------------------------------------
-- MySQL 为权威数据源；正文不存 ES，ES 只是可重建的派生索引。
CREATE TABLE IF NOT EXISTS doc_info (
    doc_id           CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '文档 ID',
    tenant_id        VARCHAR(64)  NOT NULL COMMENT '租户 ID，所有查询强制携带该维度',
    object_key       VARCHAR(512) NOT NULL COMMENT 'MinIO 原始文件 object key',
    doc_type         VARCHAR(32)  NOT NULL COMMENT '文档类型，决定 Chunker 路由策略',
    title            VARCHAR(255) NOT NULL DEFAULT '' COMMENT '文档标题（文件名去扩展名），管理面展示与标题检索用',
    biz_domain       VARCHAR(64)  NOT NULL COMMENT '业务域标签',
    owner_dept       VARCHAR(64)  DEFAULT NULL COMMENT '归属部门',
    permission_tag   JSON         NOT NULL COMMENT '权限标签数组，语义：任一命中即可见(OR)',
    acl_group        JSON         NOT NULL COMMENT '授权组数组，语义：组间 OR、组内 AND',
    status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING'
                     COMMENT 'PENDING/PARSING/ACTIVE/DELETED/PARSE_FAILED',
    status_reason    VARCHAR(255) DEFAULT NULL COMMENT '状态原因，如 PARSE_FAILED_OCR',
    content_hash     CHAR(64)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '文档指纹 SHA-256',
    version          BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '单调递增版本号，每次内容变更 +1',
    doc_version_no   INT UNSIGNED NOT NULL DEFAULT 1 COMMENT '生效版本号(展示用)',
    prev_version_id  CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '上一版本 doc_id，用于回滚',
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (doc_id),
    KEY idx_doc_info_tenant (tenant_id, status),
    KEY idx_doc_info_status_updated (status, updated_at),
    KEY idx_doc_info_content_hash (tenant_id, content_hash),
    CONSTRAINT ck_doc_info_status CHECK (status IN
        ('PENDING', 'PARSING', 'ACTIVE', 'DELETED', 'PARSE_FAILED')),
    CONSTRAINT ck_doc_info_json CHECK (JSON_TYPE(permission_tag) = 'ARRAY'
                                    AND JSON_TYPE(acl_group) = 'ARRAY')
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '文档主表（MySQL 为权威数据源）';

-- ---- 2. 分片表（V1，V5 已删除 ngram FULLTEXT 索引）--------------------------
-- chunk_id = UUIDv5(doc_id + content_hash + occurrence_no) → 内容寻址幂等
CREATE TABLE IF NOT EXISTS doc_chunk (
    chunk_id         CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL
                     COMMENT 'UUIDv5(doc_id + content_hash + occurrence_no) 派生，内容寻址幂等',
    doc_id           CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联文档 ID',
    chunk_text       MEDIUMTEXT   NOT NULL COMMENT '分片完整文本',
    doc_type         VARCHAR(32)  NOT NULL COMMENT '文档类型',
    heading_path     VARCHAR(1024) DEFAULT NULL COMMENT '章节路径',
    chunk_strategy   VARCHAR(64)  NOT NULL COMMENT '分块策略名称',
    tenant_id        VARCHAR(64)  NOT NULL COMMENT '租户 ID',
    biz_domain       VARCHAR(64)  NOT NULL COMMENT '业务域',
    permission_tag   JSON         NOT NULL COMMENT '权限标签数组，OR 语义',
    acl_group        JSON         NOT NULL COMMENT '授权组数组',
    content_hash     CHAR(64)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '分片指纹 SHA-256',
    occurrence_no    SMALLINT UNSIGNED NOT NULL DEFAULT 0
                     COMMENT '同 doc 内相同 content_hash 的出现序号，区分重复分片',
    vector_indexed   TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否已写入向量库',
    status           VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/DELETED（历史版本分片失效）',
    version          BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '分片所属文档版本号',
    doc_version_no   INT UNSIGNED NOT NULL DEFAULT 1 COMMENT '所属生效版本号',
    index_version    VARCHAR(64)  DEFAULT NULL COMMENT '向量所属索引版本，防止换模型后新旧向量混检',
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (chunk_id),
    UNIQUE KEY uk_chunk_doc_content_occ (doc_id, content_hash, occurrence_no),
    KEY idx_doc_status (doc_id, status),
    KEY idx_vector_indexed (vector_indexed),
    KEY idx_content_hash (content_hash),
    KEY idx_tenant_domain (tenant_id, biz_domain),
    CONSTRAINT fk_chunk_doc FOREIGN KEY (doc_id) REFERENCES doc_info (doc_id)
        ON DELETE CASCADE ON UPDATE CASCADE,
    CONSTRAINT ck_chunk_status CHECK (status IN ('ACTIVE', 'DELETED')),
    CONSTRAINT ck_chunk_json CHECK (JSON_TYPE(permission_tag) = 'ARRAY'
                                 AND JSON_TYPE(acl_group) = 'ARRAY')
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = 'Chunk 分片表（V1.2 起关键词召回走 ES BM25，MySQL FULLTEXT 已下线）';

-- ---- 3. 授权组定义（V2 + V6 的业务域/权限标签）-----------------------------
-- 权限模型：permission_tag —— OR；acl_group —— 组间 OR、组内 AND。
CREATE TABLE IF NOT EXISTS acl_group (
    group_id         VARCHAR(64)  NOT NULL COMMENT '授权组 ID',
    group_name       VARCHAR(128) NOT NULL COMMENT '组名称',
    tenant_id        VARCHAR(64)  NOT NULL COMMENT '所属租户',
    biz_domain       VARCHAR(64)  DEFAULT NULL COMMENT '组归属业务域，与 doc_chunk.biz_domain 词表一致',
    permission_tag   JSON         DEFAULT NULL COMMENT '组内权限标签数组（组内 AND、组间 OR）',
    description      VARCHAR(512) DEFAULT NULL COMMENT '组语义说明，注明组内 AND 约束',
    enabled          TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否启用',
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (group_id),
    KEY idx_acl_group_tenant (tenant_id, enabled),
    CONSTRAINT ck_acl_group_json CHECK (
        permission_tag IS NULL OR JSON_TYPE(permission_tag) = 'ARRAY')
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '授权组定义，承载 AND 语义的强约束';

-- ---- 4. 用户 → 授权组映射（V2）---------------------------------------------
CREATE TABLE IF NOT EXISTS acl_user_group (
    id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    user_id          VARCHAR(128) NOT NULL COMMENT '用户/服务账号 ID',
    group_id         VARCHAR(64)  NOT NULL COMMENT '授权组 ID',
    tenant_id        VARCHAR(64)  NOT NULL COMMENT '所属租户',
    enabled          TINYINT(1)   NOT NULL DEFAULT 1,
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),

    PRIMARY KEY (id),
    UNIQUE KEY uk_acl_user_group (user_id, group_id),
    KEY idx_acl_user_group_user (user_id, enabled),
    KEY idx_acl_user_group_group (group_id),
    CONSTRAINT fk_acl_user_group_group FOREIGN KEY (group_id) REFERENCES acl_group (group_id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '用户 → 授权组映射';

-- ---- 5. 检索审计日志（V2 + V9 的 vector_source）-----------------------------
CREATE TABLE IF NOT EXISTS audit_query_log (
    id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    trace_id         VARCHAR(64)  NOT NULL COMMENT '全链路 trace_id',
    app_id           VARCHAR(64)  NOT NULL COMMENT '调用方应用 ID',
    user_id          VARCHAR(128) DEFAULT NULL COMMENT '用户 ID',
    tenant_id        VARCHAR(64)  NOT NULL COMMENT '租户 ID',
    query_text       TEXT         DEFAULT NULL COMMENT '原始 query，按合规要求脱敏',
    query_hash       CHAR(64)     CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT 'query 哈希',
    vector_candidates  INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '向量通路候选数',
    keyword_candidates INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '关键词通路候选数',
    after_filter_count  INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '回表校验后存活数',
    filtered_chunk_ids  JSON         DEFAULT NULL COMMENT '被过滤掉的 chunk_id 及原因',
    returned_chunk_ids  JSON         DEFAULT NULL COMMENT '最终返回的 chunk_id 列表',
    returned_count      INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '返回条数',
    degraded            TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否发生降级',
    mode                VARCHAR(32)  DEFAULT NULL COMMENT '检索模式：both/keyword_only/no_vector/no_keyword/none',
    vector_source       VARCHAR(64)  DEFAULT NULL COMMENT '实际生效的向量通道标识，向量通路未生效时为空',
    latency_ms          INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '总耗时',
    created_at          TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '保留 ≥ 180 天',

    PRIMARY KEY (id),
    KEY idx_audit_trace (trace_id),
    KEY idx_audit_user_time (user_id, created_at),
    KEY idx_audit_app_time (app_id, created_at),
    KEY idx_audit_created (created_at),
    CONSTRAINT ck_audit_json CHECK (filtered_chunk_ids IS NULL OR JSON_TYPE(filtered_chunk_ids) = 'ARRAY')
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '检索审计日志（可按 user_id 还原一次完整检索）';

-- ---- 6. 知识库管理写操作审计（V8）------------------------------------------
CREATE TABLE IF NOT EXISTS audit_admin_log (
    id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    trace_id    VARCHAR(64)  NOT NULL COMMENT '全链路 trace_id',
    user_id     VARCHAR(128) NOT NULL COMMENT '操作者（网关注入的最终用户）',
    tenant_id   VARCHAR(64)  NOT NULL COMMENT '租户',
    biz_domain  VARCHAR(64)  DEFAULT NULL COMMENT '业务域（被拒时可能为空）',
    doc_id      CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '目标文档',
    operation   VARCHAR(32)  NOT NULL COMMENT 'EDIT / DELETE / RESTORE / REINDEX',
    outcome     VARCHAR(16)  NOT NULL COMMENT 'OK / DENIED / FAILED',
    detail      JSON         DEFAULT NULL COMMENT '补充信息（拒绝原因、版本等）',
    created_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '发生时间',

    PRIMARY KEY (id),
    KEY idx_admin_user_time (user_id, created_at),
    KEY idx_admin_doc_time (doc_id, created_at),
    KEY idx_admin_operation_time (operation, created_at),
    CONSTRAINT ck_admin_outcome CHECK (outcome IN ('OK', 'DENIED', 'FAILED'))
) ENGINE = InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT = '知识库管理写操作审计（谁/何时/对哪个文档/做了什么/结果）';

-- ---- 7. RocketMQ 事务消息本地事务日志（V3）----------------------------------
-- tx_log 是**事务状态表**（记录本地事务结论），不是待投递队列。
-- Broker 回查据此返回 COMMIT_MESSAGE；查不到则返回 UNKNOWN 继续回查。
CREATE TABLE IF NOT EXISTS tx_log (
    tx_id           VARCHAR(128) NOT NULL COMMENT '事务 ID，同时写入消息 keys，供 Broker 回查时定位',
    aggregate_type  VARCHAR(32)  NOT NULL DEFAULT 'DOC' COMMENT '聚合类型',
    aggregate_id    CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '聚合根 ID（doc_id）',
    tenant_id       VARCHAR(64)  NOT NULL COMMENT '租户 ID',
    version         BIGINT UNSIGNED NOT NULL COMMENT '本次事务对应的文档版本号，消费者据此 last-write-wins',
    operation       VARCHAR(16)  NOT NULL COMMENT 'UPSERT / DELETE',
    status          VARCHAR(16)  NOT NULL COMMENT 'COMMITTED / ROLLBACK，本地事务结论',
    payload         JSON         DEFAULT NULL COMMENT '事件载荷，供补偿扫描重投时复用',
    created_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (tx_id),
    UNIQUE KEY uk_tx_log_agg (aggregate_id, version, operation),
    KEY idx_tx_log_status (status),
    KEY idx_tx_log_created (created_at),
    CONSTRAINT ck_tx_log_operation CHECK (operation IN ('UPSERT', 'DELETE')),
    CONSTRAINT ck_tx_log_status CHECK (status IN ('COMMITTED', 'ROLLBACK'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = 'RocketMQ 事务消息本地事务日志（回查依据）';

-- ---- 8. MQ 消费幂等记录（V3）------------------------------------------------
CREATE TABLE IF NOT EXISTS mq_idempotent (
    msg_id           VARCHAR(128) NOT NULL COMMENT '消息唯一 ID，消费幂等键',
    consumer_group   VARCHAR(64)  NOT NULL DEFAULT 'rag-ingest' COMMENT '消费组',
    topic            VARCHAR(128) DEFAULT NULL,
    consumed_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),

    PRIMARY KEY (msg_id, consumer_group),
    KEY idx_mq_idempotent_time (consumed_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = 'MQ 消费幂等记录';

-- ---- 9. 索引版本绑定（V3）--------------------------------------------------
-- 防止换 Embedding 模型后新旧向量混检
CREATE TABLE IF NOT EXISTS index_version (
    index_version    VARCHAR(64)  NOT NULL COMMENT '索引版本标识',
    embedding_model  VARCHAR(128) NOT NULL COMMENT 'Embedding 模型标识',
    dimension        INT UNSIGNED NOT NULL COMMENT '向量维度',
    collection_name  VARCHAR(128) NOT NULL COMMENT 'Qdrant collection 名',
    status           VARCHAR(16)  NOT NULL DEFAULT 'BUILDING' COMMENT 'BUILDING/ACTIVE/SWITCHING/RETIRED',
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    activated_at     TIMESTAMP(3) DEFAULT NULL,

    PRIMARY KEY (index_version),
    KEY idx_index_version_status (status),
    CONSTRAINT ck_index_version_status CHECK (status IN ('BUILDING', 'ACTIVE', 'SWITCHING', 'RETIRED'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '索引版本绑定，防止换 Embedding 模型后新旧向量混检';

-- ---- 10. 对账差异报告（V4）-------------------------------------------------
-- 超阈值必须告警，不允许只静默修复
CREATE TABLE IF NOT EXISTS reconcile_report (
    id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    missing_count    INT UNSIGNED NOT NULL DEFAULT 0 COMMENT 'MySQL 有 ACTIVE 且已索引，Qdrant 缺失',
    extra_count      INT UNSIGNED NOT NULL DEFAULT 0 COMMENT 'Qdrant 多余（MySQL 无 ACTIVE 记录）',
    inconsistent_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '状态不一致（vector_indexed 与实际不符）',
    repaired_count   INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已自动修复数',
    threshold_exceeded TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否超过阈值（>0.1% 或绝对数 >100）需告警',
    detail           JSON         DEFAULT NULL COMMENT '差异明细（可回滚的修复动作记录）',
    started_at       TIMESTAMP(3) NOT NULL,
    finished_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),

    PRIMARY KEY (id),
    KEY idx_reconcile_finished (finished_at),
    KEY idx_reconcile_threshold (threshold_exceeded, finished_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '对账差异报告，超阈值必须告警，不允许只静默修复';

-- ---- 11. 全量重建进度（V4）-------------------------------------------------
CREATE TABLE IF NOT EXISTS rebuild_task (
    task_id          CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    index_version    VARCHAR(64)  NOT NULL COMMENT '目标索引版本',
    status           VARCHAR(16)  NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/PAUSED/DONE/FAILED',
    progress_cursor  VARCHAR(512) DEFAULT NULL COMMENT '进度游标，支持暂停/续跑',
    total_count      BIGINT UNSIGNED NOT NULL DEFAULT 0,
    processed_count  BIGINT UNSIGNED NOT NULL DEFAULT 0,
    rate_limit       INT UNSIGNED NOT NULL DEFAULT 500 COMMENT '令牌桶限速，chunk/s',
    last_error       VARCHAR(1024) DEFAULT NULL,
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (task_id),
    KEY idx_rebuild_status (status),
    KEY idx_rebuild_index_version (index_version),
    CONSTRAINT ck_rebuild_status CHECK (status IN ('RUNNING', 'PAUSED', 'DONE', 'FAILED'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '全量重建进度（可暂停/续跑）';

-- ---- 12. 解析/切分/向量化任务状态机（V4）------------------------------------
CREATE TABLE IF NOT EXISTS ingest_task (
    task_id          CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    doc_id           CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version          BIGINT UNSIGNED NOT NULL,
    task_type        VARCHAR(16)  NOT NULL COMMENT 'PARSE/CHUNK/EMBED',
    status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/SUCCESS/FAILED',
    retry_count      INT UNSIGNED NOT NULL DEFAULT 0,
    last_error       TEXT         DEFAULT NULL COMMENT '原始异常，供管理端查看',
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),

    PRIMARY KEY (task_id),
    UNIQUE KEY uk_ingest_task_doc_version_type (doc_id, version, task_type),
    KEY idx_ingest_task_status (status, created_at),
    KEY idx_ingest_task_doc (doc_id),
    CONSTRAINT ck_ingest_task_status CHECK (status IN ('PENDING', 'RUNNING', 'SUCCESS', 'FAILED'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '解析/切分/向量化任务状态机与重试';

-- ---- 13. 死信队列人工查看与重投（V4）----------------------------------------
CREATE TABLE IF NOT EXISTS dlq_review (
    id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    msg_id           VARCHAR(128) NOT NULL,
    topic            VARCHAR(128) DEFAULT NULL,
    payload          JSON         DEFAULT NULL,
    error_message    TEXT         DEFAULT NULL,
    status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/REPROCESSED/DISCARDED',
    reviewed_by      VARCHAR(128) DEFAULT NULL,
    reviewed_at      TIMESTAMP(3) DEFAULT NULL,
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),

    PRIMARY KEY (id),
    KEY idx_dlq_status (status, created_at),
    CONSTRAINT ck_dlq_status CHECK (status IN ('PENDING', 'REPROCESSED', 'DISCARDED'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '死信队列人工查看与重投记录';

-- ---- 14. 通道级向量写入状态（V9）--------------------------------------------
-- (分片, 通道) 粒度：既是回填任务的缺口表，也是备用索引覆盖率的数据来源
CREATE TABLE IF NOT EXISTS chunk_vector_state (
    chunk_id   CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '分片 ID',
    channel_id VARCHAR(64)  NOT NULL COMMENT '向量通道标识（一模型一 collection）',
    indexed_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '写入时间',

    PRIMARY KEY (chunk_id, channel_id),
    KEY idx_vector_state_channel (channel_id)
) ENGINE = InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT = '通道级向量写入状态：备用索引的缺口表与覆盖率来源';

-- ---- 15. 定时任务互斥锁（V10，shedlock）-------------------------------------
-- 与 JdbcTaskLock 的 SQL 严格对应：name（锁名）/ locked_until（过期可接管）/ locked_at
CREATE TABLE IF NOT EXISTS shedlock (
    name         VARCHAR(64)  NOT NULL COMMENT '任务名（锁粒度）',
    locked_until TIMESTAMP(3) NOT NULL COMMENT '锁过期时间，超过即失效可被接管',
    locked_at    TIMESTAMP(3) NOT NULL COMMENT '本次持有时刻',

    PRIMARY KEY (name)
) ENGINE = InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT = '定时任务互斥锁（多实例部署时同一时刻只允许一个实例执行）';
