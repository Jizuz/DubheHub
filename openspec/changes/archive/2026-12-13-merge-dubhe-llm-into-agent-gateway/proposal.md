# 提案：LLM 治理域并入统一控制面（merge-dubhe-llm-into-agent-gateway）

## 背景动因

1. **战略定位升级**：DubheHub 要成为综合 AI agent 网关——agent 治理与 LLM 治理
   都是控制面的产品域。决策：`dubhe-agent-gateway` 作为 agent + llm 的**统一控制面**，
   在**同一个应用内通过包路径区分产品域**（`com.dubhehub.agentgateway.{...}` 各域并列）。
2. **进程边界的收益已不抵成本**：dubhe-llm 与 dubhe-agent-gateway 同库
   （`dubhe_hub`）不同表、同技术栈（Spring MVC + MyBatis + Flyway + etcd），
   审计早已 HTTP 汇入同一条哈希链，凭证取用铁律（D5）也早已跨进程协作。
   「双部署、双端口、双迁移历史表、审计走回环 HTTP」的持续成本，在
   「独立产品化抽取」不再近期优先的前提下，成为纯粹的维护负担。
3. **契约本来就是按统一控制面设计的**：`contracts/llm-policy.json` 的
   `producer` 声明为 `dubhe-agent-gateway:com.dubhehub.agentgateway.llm`——
   早期设计里 LLM 域就住在 agent-gateway，dubhe-llm 独立成应用是后来的实现漂移。
   本变更把实现**拉回契约的原始设计**，消除「契约说 A、实现是 B」的文档性错位。
4. **安全收敛**：dubhe-llm 的 `/internal/llm/*` 端点**没有进程内隔离组件**
   （代码注释自述「部署时由前置网关/网络策略保证」）。并入后自动获得
   `InternalAccessFilter` 的 IP 白名单 + `X-Internal-Token` 双校验——
   隔离从「部署约定」升级为「代码保证」。
5. **审计链路简化**：dubhe-llm 管理动作的审计从「HTTP 回环调
   `POST /internal/audit/ingest`（需配 base-url/internal-token/超时）」
   变为进程内直调 `AuditService`——去掉一次网络往返与三份配置，
   分片单写者语义（shard `llm-admin`）不变。

## 当前现状

- **dubhe-agent-gateway**（:8010 开发 / :18081 部署约定）：包
  `com.dubhehub.agentgateway.{audit,authz,flow,isolation,mapper,metering,registry,vault}`；
  Flyway 历史表 `agent_gw_flyway_history`（V1-V3）；`InternalAccessFilter` 保护
  `/internal/*`；`AuditService.append(shardId, AuditEvent)` 为审计唯一落链入口。
- **dubhe-llm**（:18082）：包 `com.dubhehub.llm.{audit,policy,registry,usage}`；
  Flyway 历史表 `llm_flyway_history`（V1__llm_init.sql，全部
  `CREATE TABLE IF NOT EXISTS`，幂等）；无隔离组件；审计经
  `LlmAuditClient`（RestClient）汇入 agent-gateway。
- **dubhe-llm-proxy**（:18090，数据面）：`control-plane.base-url` 已指向 18081（凭证取用）；
  `usage.base-url` 指向 18082（用量上报），上报时已携带 `X-Internal-Token` 头。
- **MapperScan**：`com.dubhehub.agentgateway.**.mapper` 通配符天然覆盖
  合并后的 `com.dubhehub.agentgateway.llm.*.mapper`——无需改动应用装配。
- **测试形态**：dubhe-llm 的 3 个测试类（21 用例）均为纯单元测试（无 Spring
  上下文、无 etcd/MySQL 依赖），可直接随包迁移；契约测试的
  `../contracts` 相对路径在合并后依然成立。

## 目标与非目标

✅ 本次目标（可验证、本次必须落地）

- LLM 治理域（模型注册/候选链/用量账本/策略下发）运行在 dubhe-agent-gateway
  进程内，包路径 `com.dubhehub.agentgateway.llm.*`，**对外 API 路径零变化**
  （`/internal/llm/*`、etcd 键、策略 JSON 契约报文均不变）。
- LLM 管理动作审计改为**进程内直调** `AuditService`，分片 `llm-admin`、
  失败不阻断的语义保持。
- LLM 表迁移并入 agent-gateway 的 Flyway 序列（V4），历史表统一为
  `agent_gw_flyway_history`；既有已部署环境的 `t_llm_*` 数据零丢失。
- `/internal/llm/*` 获得 `InternalAccessFilter` 的双校验保护。
- dubhe-llm 应用与 18082 端口下线；根 POM 移除该模块；dubhe-llm-proxy 的
  `usage.base-url` 默认值改指 18081。
- 契约 `contracts/llm-policy.json` 的 `producer` 字段**无需修改**——
  合并后与实现首次完全一致。

❌ 非目标（明确本次不做）

- 不动 dubhe-llm-proxy（数据面）的任何代理逻辑、策略消费逻辑与 etcd 键结构。
- 不合并 `LlmPolicyStore` 与 `EtcdConfigStore`（两套 etcd CAS 写入的统一
  是语义级重构，域内自治先保持；见 design 的选型说明）。
- 不改 `t_llm_*` 表结构与列定义（迁移脚本原样搬入为 V4）。
- 不新增 LLM 域业务能力（价目管理、审批流等留给后续变更）。
- 不处理 deploy/ 下脚本与 docker-compose 的 LLM 相关编排细节
  （dubhe-llm 从未有独立编排，仅 dubhe-llm-proxy 配置默认值需对齐）。

## 能力清单

### 新增能力

- `agent-gateway/llm-control-plane`：统一控制面内的 LLM 治理域
  （模型注册表与候选链、用量账本、llm 策略下发、管理动作审计汇链）。

### 修改已有能力

- 无正式规格受影响（`agent-gateway/authz` 等域的行为零变化）；
  README 架构描述与 DubheLlmApplication 删除属于事实性文档同步。

## 纳入范围 / 排除范围

### 纳入范围

- `dubhe-agent-gateway`：新增 `com.dubhehub.agentgateway.llm.{registry,policy,usage}`
  三个子包（约 15 个类）+ `V4__llm_init.sql` + 3 个测试类迁移；
  `LlmAuditClient` 重写为进程内直调；
  `MigrationSchemaTest` DROP 白名单与断言补 LLM 表；
  `AgentGatewayControlApplication` 注释同步。
- `dubhe-llm-proxy`：`usage.base-url` 默认值 18082 → 18081（yml + `UsageReporter`
  `@Value` 默认值 + 注释），`usage.internal-token` 语义说明对齐
  `internal.access.token`。
- 根 `pom.xml`：移除 dubhe-llm 模块声明与聚合注释；删除 `dubhe-llm/` 目录。
- `README.md`：架构拓扑与端口描述更新（统一控制面 + 包路径分域）。

### 排除范围

- dubhe-llm-proxy 代理/策略/凭证逻辑；gateway-plugins（Lua）；数据面任何行为；
- `LlmPolicyStore`/`EtcdConfigStore` 合并重构；
- openspec 既有变更（add-agent-gateway 等）的规格归档调整。

## 依赖项

- MySQL `dubhe_hub` 库 + Flyway（历史表 `agent_gw_flyway_history`）；
- etcd（生产 `dubhehub.etcd.enabled=true`；测试内存实现）；
- dubhe-llm-proxy 侧部署时须把 `llm-proxy.usage.internal-token` 与
  `llm-proxy.control-plane.internal-token` 同源配置为 agent-gateway 的
  `internal.access.token`（合并后两者指向同一进程的同一校验）。

## 待确认问题

- 已运行过 dubhe-llm 的环境如何处置 `llm_flyway_history` 表：V4 幂等建表
  （`CREATE TABLE IF NOT EXISTS`）保证数据不丢，孤儿历史表可手动清理
  （design 给出 SQL），是否随本变更出运维脚本由部署节奏决定——默认仅文档说明。

## 初步风险预判

- **已部署环境的迁移重放**：V4 在已有 `t_llm_*` 表的库上执行
  `CREATE TABLE IF NOT EXISTS` 全部空跑，零破坏；`agent_gw_flyway_history`
  首次记录 V4 即完成接管。
- **用量上报被隔离拦截**：合并后 `/internal/llm/usage/report` 受
  `InternalAccessFilter` 管控；dubhe-llm-proxy 上报本就携带 `X-Internal-Token`，
  只需部署时保证 token 同源——若不同源，表现为上报 401 且**不阻断主流程**
  （fire-and-forget 语义），发现成本低、影响面窄。
- **审计时序**：进程内直调后 LLM 管理审计与 agent-gateway 自身审计共享
  线程与数据库连接池，`llm-admin` 分片的哈希链语义不变（分片单写者）；
  仅链上时延可能从「秒级 HTTP」变为「毫秒级」——方向是变好。
- **测试**：LLM 域测试均为纯单元测试，不受 etcd 配置影响；全量回归命令
  沿用 `-Ddubhehub.etcd.enabled=false`。

## 验收信号

- `dubhe-agent-gateway` 进程同时提供 `/internal/llm/*` 与既有 `/internal/*`
  各域端点；`dubhe-llm` 模块从聚合构建中消失（`mvn -pl` 不再可选中）。
- Flyway 迁移后 `agent_gw_flyway_history` 含 V1-V4 记录，`t_llm_model` 等
  4 张表存在；库中 LLM 数据与合并前一致（已部署环境）。
- LLM 管理动作（模型注册等）在 `t_audit_log` 的 `llm-admin` 分片留痕，
  无 HTTP 审计调用（无 `dubhe-llm.audit.*` 配置项残留）。
- `contracts/llm-policy.json` 断言测试（agent-gateway 侧 + dubhe-llm-proxy 侧）
  全绿——producer 声明与实际实现首次一致。
- dubhe-llm-proxy 测试全绿；`usage.base-url` 默认值指向 18081。
