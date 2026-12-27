# 万能医疗生态 · 库与表全量清单 · 新机器可执行 DDL

> 覆盖应用：**DubheHub、YiBot、mcp-servers、user-center、HolaRAG、veritas**
> 交付物：本目录 9 个 SQL 文件 + `apply.sh`，全部**幂等可重复执行**

---

## 一、结论速览

| 结论 | 内容 |
|---|---|
| 关系库种类 | **只有 MySQL 8.0**，无 PostgreSQL / MongoDB / SQLite 等其它关系库 |
| 业务库数量 | **4 个**（`dubhe_hub` / `user` / `hola_rag` / `yibot`）+ 1 个**可选遗留库**（`chatte`） |
| 无库应用 | **mcp-servers**、**veritas** —— pom.xml 中无任何 JDBC/ORM/JPA/MyBatis/Flyway 依赖；两者只用 Redis / ES / Nacos / RocketMQ，**不持有任何业务表** |
| 表总数 | 16 + 8 + 15 + 8 = **47 张业务表**（另 4 张版本管理历史表） |
| 结构管理方式 | DubheHub / user-center / HolaRAG = **Flyway**；YiBot = **alembic**；LangGraph 检查点表 = **应用从未创建（见 §6.1）** |

---

## 二、库与账号对照

| 库 | 归属应用 | 应用账号 | 结构管理 | 表数 | 备注 |
|---|---|---|---|---|---|
| `dubhe_hub` | DubheHub `agent-gateway` + `llm-proxy` | `dubhe_hub` | Flyway（历史表 `agent_gw_flyway_history`） | 16 + 1 | 控制面 + LLM 治理域同库 |
| `user` | user-center | `dubhe_user_center` | Flyway（历史表 `flyway_schema_history`） | 8 + 1 | 身份域唯一权威源 |
| `hola_rag` | HolaRAG `rag-web` | `hola` | Flyway（历史表 `flyway_schema_history`） | 15 + 1 | 文档正文权威源 |
| `yibot` | YiBot | `yibot` | alembic（历史表 `alembic_version`） | 8 + 1 | 含 LangGraph 检查点 4 表 |
| `chatte`（可选） | 剥离方遗留 | `uc_migrator`（只读） | 无（迁移完即吊销） | 1 | 仅存量用户迁移需要 |

账号口令默认值与 `DubheHub/docker/.env` 一致；**上线前必须改密**。

---

## 三、表清单

### 3.1 `dubhe_hub`（16 张 + 1 历史表）

| 表 | 用途 | 来源 |
|---|---|---|
| `t_agent_info` | Agent 主体（agentId / 租户 / 状态） | V1 |
| `t_mcp_server` | MCP 服务注册表（endpoint / transport / 风险等级） | V1 |
| `t_mcp_tool` | MCP 工具表（入参出参 schema / scope 模板 / **工具级 risk_level**） | V1 + V2 |
| `t_credential` | 凭证表（**信封加密，禁止明文**：secret_cipher + encrypted_data_key） | V1 |
| `t_data_key` | 数据密钥版本表（active/legacy 双版本轮换） | V1 |
| `t_authz_policy` | 工具级 RBAC + 数据 scope pattern | V1 |
| `t_quota_rule` | 配额规则（session / mcp_call / token） | V1 |
| `t_audit_log` | 审计日志（**链式哈希** hash_sign + prev_hash + shard_id + seq） | V1 |
| `t_flow_rule` | 流量策略（限流 / 熔断 / 重试 / 降级 / 灰度，规则体 JSON） | V1 |
| `t_agent_token_audit` | agent-token 签发审计（**含 status / reject_reason**） | V2 + V3 |
| `t_metering_report` | Token 用量上报（同日同源幂等累加） | V2 |
| `t_agent_scope_grant` | Agent 级 scope 授权（签发侧白名单） | V3 |
| `t_llm_model` | LLM 模型注册（model_code 语义别名 → 厂商实现） | V4 |
| `t_llm_candidate` | LLM 候选链（同 model_code 的有序容灾候选） | V4 |
| `t_llm_price` | LLM 价目（版本化，effective_from/to） | V4 |
| `t_llm_usage` | LLM 用量账本（**幂等键 request_id**，成本归因） | V4 |

### 3.2 `user`（8 张 + 1 历史表）

| 表 | 用途 | 来源 |
|---|---|---|
| `sys_user` | 用户账本（bcrypt cost 12 / 首登强制改密 / 软删） | V1 |
| `sys_role` | 角色（user / kb_admin / admin） | V1 |
| `sys_scope` | scope 字典（模板 + 高危标记） | V1 |
| `sys_role_scope` | 角色-scope 绑定 | V1 |
| `sys_user_role` | 用户-角色绑定（支持过期 = 临时授权） | V1 |
| `sys_client` | OIDC 客户端注册（**含 client_secret**：空=公共客户端） | V1 + V2 |
| `sys_audit_log` | 管理操作审计（**含 high_risk** 高危变更标记） | V1 + V4 |
| `oauth2_authorization` | OAuth2 授权持久化（Spring Authorization Server 官方 schema） | V3 |

### 3.3 `hola_rag`（15 张 + 1 历史表）

| 表 | 用途 | 来源 |
|---|---|---|
| `doc_info` | 文档主表（版本号 / prev_version_id / **title**） | V1 + V7 |
| `doc_chunk` | 分片表（内容寻址 chunk_id；**FULLTEXT 已由 V5 删除**） | V1 + V5 |
| `acl_group` | 授权组（**含 biz_domain / permission_tag**，承载 AND 语义） | V2 + V6 |
| `acl_user_group` | 用户 → 授权组映射 | V2 |
| `audit_query_log` | 检索审计（两路候选数 / 过滤明细 / **vector_source**） | V2 + V9 |
| `audit_admin_log` | 知识库管理写操作审计（谁/何时/对哪篇/做了什么/结果） | V8 |
| `tx_log` | RocketMQ 事务消息**本地事务日志**（回查依据） | V3 |
| `mq_idempotent` | MQ 消费幂等记录 | V3 |
| `index_version` | 索引版本绑定（换 Embedding 模型防新旧向量混检） | V3 |
| `reconcile_report` | MySQL↔Qdrant 对账差异报告（超阈值必须告警） | V4 |
| `rebuild_task` | 全量重建进度（可暂停/续跑） | V4 |
| `ingest_task` | 解析/切分/向量化任务状态机与重试 | V4 |
| `dlq_review` | 死信队列人工查看与重投记录 | V4 |
| `chunk_vector_state` | (分片, 通道) 级向量写入状态（备用索引缺口表） | V9 |
| `shedlock` | 定时任务互斥锁（多实例同刻只允许一个执行） | V10 |

### 3.4 `yibot`（8 张 + 1 历史表）

| 表 | 用途 | 来源 |
|---|---|---|
| `session` | 会话主表 | alembic 0001 |
| `session_message` | 会话消息（原文） | alembic 0001 |
| `feedback` | 用户反馈（会话级用 message_id=0 占位） | alembic 0002 |
| `session_evidence` | 会话轮次**元数据**证据（不含原文，供 veritas 离线评测） | alembic 0002 |
| `checkpoints` | LangGraph 检查点主表 | langgraph 迁移终态 |
| `checkpoint_blobs` | 检查点大对象 | langgraph 迁移终态 |
| `checkpoint_writes` | 检查点待处理写入 | langgraph 迁移终态 |
| `checkpoint_migrations` | 检查点迁移水位（**须预置 v=0..21**） | langgraph 迁移终态 |

---

## 四、文件说明

| 文件 | 作用 | 必须执行？ |
|---|---|---|
| `00_bootstrap_databases.sql` | 建 4 库 + 4 应用账号 + 最小权限授权 | **必须**（需高权限） |
| `10_dubhe_hub.sql` | `dubhe_hub` 全量结构（16 表） | 离线模式才需 |
| `20_user.sql` | `user` 全量结构（8 表） | 离线模式才需 |
| `30_hola_rag.sql` | `hola_rag` 全量结构（15 表） | 离线模式才需 |
| `40_yibot.sql` | `yibot` 全量结构（8 表 + alembic 水位） | **必须**（见 §6.1） |
| `50_seed_user_center_optional.sql` | user-center 种子（12 scope / 3 角色 / 17 绑定 / 2 客户端 / admin 账号） | 可选 |
| `55_chatte_legacy_optional.sql` | 剥离方遗留库 `chatte.user` | 可选（存量迁移才需） |
| `90_flyway_history_alignment.sql` | Flyway 历史表对齐（离线灌表后必跑） | 离线模式**必须** |
| `99_verify.sql` | 结构校验（只读） | 建议 |
| `98_verify_deep.sql` | 行级校验（历史水位 / 种子条数；要求表已建好） | 可选 |
| `apply.sh` | 一键执行（`MODE=auto` / `MODE=full`） | — |

---

## 五、执行方式

### 方式 A：应用自建表（**推荐**，结构版本化可回溯）

```sh
MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_USER=root MYSQL_PASSWORD='***' \
  sh apply.sh              # 默认 MODE=auto：只建库建号
```
然后启动各应用即可自动建表：
* DubheHub / user-center / HolaRAG → Flyway 启动时执行 V1~Vn
* YiBot → entrypoint 里 `alembic upgrade head`
* **但 40_yibot.sql 仍需单独执行**（LangGraph 检查点表应用不会自建，见 §6.1）

### 方式 B：离线手工灌表（应用起不来 / 离线预置时）

```sh
MYSQL_HOST=... MYSQL_USER=root MYSQL_PASSWORD='***' MODE=full sh apply.sh
```
依次执行 `00_` → `10_` → `20_` → `30_` → `40_` → `90_` → `99_verify`。

---

## 六、注意事项（踩坑点）

### 6.1 YiBot 的 LangGraph 检查点表**应用不会自建** ⚠
`YiBot/data/mysql/conn.py` 的 `create_checkpointer()` 只 `AIOMySQLSaver(pool)`，**从未调用 `checkpointer.setup()`**；
而 langgraph 官方文档明确要求 *"setup() MUST be called directly by the user"*。
→ 4 张 `checkpoint_*` 表必须由 `40_yibot.sql` 建。
→ 且 `checkpoint_migrations` 必须预置 `v=0..21`（22 条迁移的完整水位），
   否则将来有人补调 `setup()` 会重跑 `CREATE INDEX` 而报错。

### 6.2 HolaRAG 的 Flyway **不做 baseline**
`rag-web/application.yml` 显式 `baseline-on-migrate: false` —— 空库正常执行全部迁移，
非空库若无历史记录会**直接失败**（刻意让问题暴露而非掩盖）。
→ 走离线灌表路线时，`90_flyway_history_alignment.sql` 是**必跑项**。

### 6.3 DubheHub 的 Flyway 历史表**改了名**
`agent-gateway/application.yml`：`spring.flyway.table: agent_gw_flyway_history`
→ 对齐脚本里用的是这个表名，不是 `flyway_schema_history`。

### 6.4 `user` 库的遗留源
`user-center` 的 `UserMigrationService` 会跨库读 **`chatte.user`**（旧剥离方库）。
全新机器无存量数据 → 不必建 `chatte` 库；迁移账号也不必创建（迁移完即吊销）。
存量迁移时：建 `chatte` 库 + `uc_migrator` 只读账号，并在 `user-center.migration.*` 配置里指定。

### 6.5 字符集与排序规则
* 建库统一 `utf8mb4 / utf8mb4_unicode_ci`（与 `init-external-mysql.sh` 一致）；
* `user` / `dubhe_hub` / `yibot` 的表**不显式写排序规则** → 继承库默认（与迁移脚本行为一致）；
* `hola_rag` 中 V1~V4、V6 起的表显式 `COLLATE utf8mb4_0900_ai_ci`，
  V8/V9/V10 新增的表只写 `CHARSET=utf8mb4` —— 与迁移脚本**逐条一致**，未做统一化。

### 6.6 YiBot 业务表的时间列**没有服务端默认值**
`create_time` / `update_time` 的默认值在 ORM 侧（Python `default=datetime.now`），
建表语句里**没有** `DEFAULT CURRENT_TIMESTAMP`（与 alembic 实际产物一致）。
应用走 ORM 不受影响；**手工 INSERT 时必须显式给时间值**。

---

## 七、非关系型存储（新机器同样需要，附录用）

| 组件 | 用途 | 关键命名 |
|---|---|---|
| Redis 7.2 | 缓存 / 配额键 / 健康状态 | 配额键形如 `quota:llm:{uid}:{date}` |
| Nacos 2.5.1 | 配置 + 服务注册 | namespace `public`，group `DUBHE_GROUP` |
| etcd 3.5 | APISIX / agent-gateway 策略热加载 | 需 `ETCD_ENABLE_V2=true` |
| Elasticsearch | ① HolaRAG 关键词召回索引 ② veritas 指标存储 | ① index `hola_rag_chunk`（IK 分词）② 模板 `mon-metric-template`、日滚动索引 `mon-metric-{yyyy.MM.dd}`（UTC）、ILM `mon-metric-ilm`、事件模板 `mon-{apiName}-template` |
| Qdrant | 向量库 | collection `hola_rag_chunk` |
| RocketMQ 5.x | 增量同步 | `hola_rag_doc_change`（**必须是 TRANSACTION 类型**）、`hola_rag_chunk_index`（NORMAL） |
| MinIO | 原始文件 | bucket `hola-rag` |

---

## 八、验证记录（本机 MySQL 8.0.31 实跑）

| 验证项 | 结果 |
|---|---|
| `10_dubhe_hub.sql` 实跑 | ✅ 16 表 + 历史表 = 17 表 |
| `30_hola_rag.sql` 实跑 | ✅ 15 表 + 历史表 = 16 表 |
| `40_yibot.sql` 实跑 | ✅ 8 表 + `alembic_version`；`checkpoint_migrations` = 22 行 / max v = 21 |
| `20_user.sql` 实跑 | ✅ 8 表；与线上 `user` 库 **逐列比对一致**（`sys_client` / `sys_audit_log`） |
| `50_seed_*.sql` 实跑 | ✅ scope 12 / 角色 3 / 角色-scope 17 / 客户端 2 / admin 1（与线上一致） |
| `90_*.sql` 实跑 | ✅ user 4 行、dubhe_hub 4 行、hola_rag 10 行（max version 10） |
| **幂等性** | ✅ 全部脚本二次执行无报错，表数不变 |
| Flyway checksum 正确性 | ✅ 用 Flyway-core 10.10.0 的 `ChecksumCalculator` 算法复刻，与线上 `user` 库历史表 4 条记录**逐条比对一致**后，才用于 dubhe_hub / hola_rag |
| 反向校验 | ✅ `doc_chunk` 的 FULLTEXT 索引数 = 0（V5 已删）；CHECK 约束 13 个；外键 2 个 |
| 环境还原 | ✅ 验证用临时库已全部删除，本机 MySQL 恢复原状（仅 `user` 库 9 表） |
