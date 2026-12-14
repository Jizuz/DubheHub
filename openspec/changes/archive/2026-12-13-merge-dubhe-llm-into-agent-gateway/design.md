# 技术方案：LLM 治理域并入统一控制面（merge-dubhe-llm-into-agent-gateway）

## 上下文

- 关联提案、规格：`proposal.md`、`specs/agent-gateway/llm-control-plane/spec.md`；
- 存量：dubhe-llm 全部代码（`com.dubhehub.llm.*`，4 子包 15 类）+ V1 LLM
  迁移 + 3 个测试类；dubhe-agent-gateway 既有 V1-V3 迁移与 8 个产品域；
- 约束：统一控制面为 Spring Boot 3 MVC + MyBatis + MySQL（Flyway，
  历史表 `agent_gw_flyway_history`）+ jetcd；`/internal/*` 受
  `InternalAccessFilter` 隔离；数据面 dubhe-llm-proxy 对 `/internal/llm/*`
  与 etcd 键的既有契约**不可破坏**。

## 目标 & 非目标

✅ 技术目标

- **纯搬迁 + 局部重构**：包路径迁移（`com.dubhehub.llm` →
  `com.dubhehub.agentgateway.llm`），对外 API 路径、etcd 键、报文结构、
  表结构零变化；
- 审计从 HTTP 回环改**进程内直调**，删除 3 份 `dubhe-llm.audit.*` 配置；
- Flyway V4 幂等并入，已部署环境零数据损失；
- 迁移后测试全绿（含迁移测试与双侧契约测试）。

❌ 本次不做

- 不统一 `LlmPolicyStore` 与 `EtcdConfigStore`（见选型）；
- 不改 dubhe-llm-proxy 代理逻辑；
- 不引入新的 LLM 业务能力。

## 方案选型与对比

- 方案A：维持双应用现状（仅修契约 producer 描述）
  - 优点：零改动；
  - 缺点：与战略决策（统一控制面）背离；隔离靠部署约定、审计回环 HTTP、
    双迁移历史等维护成本持续存在。
- 方案B：**包路径级合并**（LLM 域作为 agent-gateway 的 `llm` 子包，域内
  代码自洽，审计改进程内直调）
  - 优点：契约回到原始设计；`@MapperScan("...**.mapper")` 通配符天然覆盖；
    对外零破坏；改动面清晰可审；
  - 缺点：进程内 bean 命名空间共享（无冲突，前缀 `Llm*`/域包隔离）。
- 方案C：深度融合（LLM 域复用 `EtcdConfigStore`、审计改事件总线、
  拆 `llm` 为独立 Maven module 引用共享包）
  - 优点：最大化复用；
  - 缺点：`EtcdConfigStore` 与 `LlmPolicyStore` 的键空间、watch 语义、
    envelope 结构并不相同，强行统一是语义级重构；独立 module 又回到
    「物理拆分」老路。收益不确定、风险高。

**最终选型：方案B**。域边界用包路径表达（用户决策），域内自治
（含独立的策略存储实现），跨域仅审计一处进程内依赖——依赖方向
`llm → audit` 单向，无环。

## 架构设计

```mermaid
flowchart LR
    subgraph CP["dubhe-agent-gateway（统一控制面）"]
        direction TB
        AGW[agent 域: registry/authz/vault/flow/metering]
        LLM[llm 域: com.dubhehub.agentgateway.llm.*]
        AUD[AuditService 哈希链]
        LLM -->|进程内直调 shard=llm-admin| AUD
    end
    PROXY["dubhe-llm-proxy（数据面）"] -->|/internal/credential/get| CP
    PROXY -->|/internal/llm/usage/report| CP
    PROXY -.watch.-> ETCD[(etcd)]
    LLM -->|策略 CAS 发布| ETCD
```

关键变化：dubhe-llm 进程消失；审计调用从 HTTP（跨进程回环）变进程内
直调；`/internal/llm/*` 进入 `InternalAccessFilter` 管控范围。

## 存储设计

### MySQL 表变更

**新增迁移 `V4__llm_init.sql`**（内容 = 原 dubhe-llm
`V1__llm_init.sql` 原样搬入，含 `t_llm_model` / `t_llm_candidate` /
`t_llm_price` / `t_llm_usage`，全部 `CREATE TABLE IF NOT EXISTS`）：

- 幂等性保证：已运行过 dubhe-llm 的库（表已存在、数据在）上执行 V4
  全部空跑——**数据零丢失**；`agent_gw_flyway_history` 记录 V4 后接管；
- 全新库：V4 正常建表；
- 孤儿 `llm_flyway_history`：留着无害（只读历史痕迹），可手动清理
  （`DROP TABLE IF EXISTS llm_flyway_history;`——出清理建议文档，
  不自动执行）。

**既有表**：零列变更。

### 迁移测试对齐（MigrationSchemaTest）

- `OWNED_TABLES` 白名单追加 `t_llm_model` / `t_llm_candidate` /
  `t_llm_price` / `t_llm_usage`——同 V3 教训：漏登记会导致 DROP 后
  schema 非空而迁移被拒、整库表不再重建；
- `llm_flyway_history` 同步入白名单（残留历史表也属本变更处置范围）；
- 新增断言：迁移后 4 张 LLM 表存在。

### Redis / etcd

- etcd：**配置零新增**——`LlmPolicyStore` 与 `EtcdConfigStore` 共用
  `dubhehub.etcd.{enabled,endpoints}` 既有配置；`dubhehub.etcd.enabled=false`
  时 LLM 策略发布走 `InMemoryLlmPolicyPublisher`（与 agent 域
  `InMemoryConfigStore` 同模式）；
- Redis：不涉及。

## 包迁移映射

| 原路径（dubhe-llm） | 新路径（dubhe-agent-gateway） | 说明 |
|---|---|---|
| `com.dubhehub.llm.registry` | `com.dubhehub.agentgateway.llm.registry` | Service/Controller/entity/mapper |
| `com.dubhehub.llm.policy` | `com.dubhehub.agentgateway.llm.policy` | Builder/Publisher 接口/InMemory 实现/Store/StoreImpl/SyncService |
| `com.dubhehub.llm.usage` | `com.dubhehub.agentgateway.llm.usage` | Service/Controller/entity/mapper |
| `com.dubhehub.llm.audit.LlmAuditClient` | `com.dubhehub.agentgateway.llm.audit.LlmAuditClient` | **实现重写**为进程内直调（见下） |
| `com.dubhehub.llm.DubheLlmApplication` | （删除） | `AgentGatewayControlApplication` 统一承载 |
| `resources/db/migration/V1__llm_init.sql` | `resources/db/migration/V4__llm_init.sql` | 原样搬入 |
| `resources/application.yml` | （合并/删除） | 有用项仅为 etcd 配置（agent-gateway 已有，且默认值以 agent-gateway 生产优先 true 为准）；`dubhe-llm.audit.*` 三项下线 |

装配检查：

- `@MapperScan("com.dubhehub.agentgateway.**.mapper")`：天然命中
  `llm.registry.mapper` / `llm.usage.mapper`——**无需改动**；
- 组件扫描：`@SpringBootApplication` 根包不变，`llm` 子包自动纳入；
- Bean 冲突检查：类名均带 `Llm` 前缀且无跨域同名——零冲突。

## LlmAuditClient 进程内直调

保留类名与对外方法签名（`append(operateType, subjectId, result, errorMsg)`），
实现替换：

- 依赖 `AuditService`（构造注入），事件字段拼装逻辑原样迁移
  （`subject_type=llm_model` 等十项与哈希链字段一一对应）；
- 分片 `llm-admin` 从「配置项」变为**常量**（单进程内无换分片的需求，
  配置面收窄是纯收益）；
- 失败不阻断语义保持：catch 后仅记日志（原 HTTP 失败同样只记日志）；
- 删除 `dubhe-llm.audit.{base-url,internal-token,shard-id}` 三项配置与
  RestClient 依赖。

调用方（`LlmModelAdminController` 等）零改动（构造注入的仍是同签名组件）。

## 接口契约

| 契约 | 处理 |
|---|---|
| `/internal/llm/models`、`/internal/llm/candidates`、`/internal/llm/usage/*` | 路径与报文零变化；新增 `InternalAccessFilter` 前置校验（dubhe-llm-proxy 上报已带 `X-Internal-Token`，部署对齐即可） |
| etcd `/dubhehub/llm_gateway/policy/{model_code}` | 键与发布语义零变化 |
| `contracts/llm-policy.json` | **producer 字段无需修改**：`dubhe-agent-gateway:com.dubhehub.agentgateway.llm` 与合并后实现首次一致；双侧契约测试（agent-gateway `LlmPolicyContractTest` + dubhe-llm-proxy `LlmPolicyContractTest`）全绿即验证 |
| `POST /internal/audit/ingest` | 保留（数据面网关上报仍走 HTTP）；仅 LLM 管理审计改进程内 |

## dubhe-llm-proxy 侧变更

- `application.yml`：`llm-proxy.usage.base-url` 默认值
  `http://127.0.0.1:18082` → `http://127.0.0.1:18081`；注释从
  「上报目标：dubhe-llm 的用量账本」改为「上报目标：统一控制面的
  llm 用量账本」；
- `UsageReporter`：`@Value("${llm-proxy.usage.base-url:http://127.0.0.1:18081}")`
  默认值同步；类注释更新；
- `llm-proxy.usage.internal-token` 语义说明：与 `internal.access.token`
  同源（部署文档对齐，代码不合并两个配置键——凭证取用与用量上报的
  超时预算不同，保持独立配置位）。

## 灰度与回滚

- **发布顺序**：部署统一控制面（V4 幂等迁移，无需停库）→ 停 dubhe-llm
  （:18082 下线）→ dubhe-llm-proxy 配置刷新（usage.base-url 指向 18081 + token
  对齐）。窗口内用量上报若仍指向 18082 会失败，但 fire-and-forget 不阻断
  模型调用，且可补报（运维侧权衡；新环境无此窗口）；
- **回滚**：回退部署为旧双应用形态即可——表结构未变、etcd 键未变、
  契约未变，`agent_gw_flyway_history` 里的 V4 记录对旧 dubhe-llm 无影响
  （它读自己的 `llm_flyway_history`）。无数据回滚，仅部署形态回退。

## CR 阻断清单

- 对外 API 路径 / 报文 / etcd 键 / 表列有任何 diff → 阻断（纯搬迁红线）；
- `V4__llm_init.sql` 与原 `V1__llm_init.sql` 内容非逐字节一致（除注释外）→ 阻断；
- `MigrationSchemaTest` 白名单未补 4 张 LLM 表 → 阻断（会炸整库迁移测试）；
- LLM 域出现对 `vault` / `authz` 等其它域的**新增** import（audit 除外）→
  阻断（域边界纪律：合并≠耦合）；
- 根 POM 仍列 dubhe-llm 模块或目录残留 → 阻断。

## 风险与缓解

| 风险 | 缓解 |
|---|---|
| 用量上报被 Filter 拦（token 未对齐） | 401 + 日志可观测；fire-and-forget 不阻断业务；部署 checklist 写明同源 |
| 已部署库迁移重放 | `CREATE TABLE IF NOT EXISTS` 幂等；迁移测试 + 真库冒烟验证 |
| 测试环境无 etcd | LLM 测试本就是纯单元测试；全量回归带 `-Ddubhehub.etcd.enabled=false` |
| 契约漂移 | 双侧 `LlmPolicyContractTest` 持续断言同一份 `contracts/llm-policy.json` |
