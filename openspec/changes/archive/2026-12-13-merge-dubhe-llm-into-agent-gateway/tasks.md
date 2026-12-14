# 任务清单：merge-dubhe-llm-into-agent-gateway

- **变更**：merge-dubhe-llm-into-agent-gateway ｜ **状态**：进行中
- **上游**：proposal.md → specs/agent-gateway/llm-control-plane/spec.md → design.md
- **TDD 纪律（强制）**：每个任务单元先写失败测试（红）→ 确认失败原因正确 → 写最小实现（绿）→ 勾选。

> 完成定义：对应测试已编写并运行、从失败转为通过（红-绿）、无跳过/注释测试、本清单逐项勾选。

> 搬迁类重构的红-绿语义：先在新包路径落下测试（红 = 编译期类不存在 / 断言目标缺失），
> 确认失败原因正确后再迁实现（绿）。行为级红-绿用于 `LlmAuditClient` 进程内直调。

## 1. 测试先行（红）

- [x] 1.1 迁 `LlmSchemaContractTest` 至 `dubhe-agent-gateway` 测试目录
  （包 `com.dubhehub.agentgateway.llm.db`）：MIGRATION 路径改
  `V4__llm_init.sql`、MAPPER_DIR 改 `com/dubhehub/agentgateway/llm`——
  运行确认红（迁移脚本 / mapper 目录不存在）
- [x] 1.2 迁 `LlmModelRegistryServiceTest`（包 `...llm.registry`）与
  `LlmPolicyContractTest`（包 `...llm.policy`，注释同步「生产侧 = 统一控制面」）——
  确认红（新包路径下被测类不存在，编译失败即正确红因）
- [x] 1.3 新增 `LlmAuditClientTest`（行为红）：mock `AuditService`，断言
  `append("llm_model_register", "med-compose", 1, null)` 触发
  `AuditService.append("llm-admin", AuditEvent{operate_type=llm_model_register,...})`；
  以及「audit 抛异常不影响调用方」——确认红（LlmAuditClient 尚无进程内实现）

## 2. 域代码迁移（绿）

- [x] 2.1 `V4__llm_init.sql` 原样落位（内容 = 原 `V1__llm_init.sql`，仅文件名与
  头注释变化）→ 1.1 转绿
- [x] 2.2 迁 `llm.registry` 域（entity ×2 / mapper ×2 / Service / Controller，
  全量 `package`/`import` 改 `com.dubhehub.agentgateway.llm.registry`）；
  Controller 注释同步（内网隔离由 `InternalAccessFilter` 代码保证）
- [x] 2.3 迁 `llm.policy` 域（Publisher 接口 / InMemory / Builder / Store /
  StoreImpl / SyncService，包名同上；`LlmPolicyStore` 注释更新：
  「保持域内独立实现」的理由从『独立产品抽取』改为『域边界纪律，
  与 EtcdConfigStore 的统一留待后续变更』）→ 1.2 转绿
- [x] 2.4 迁 `llm.usage` 域（entity / mapper / Service / Controller）
- [x] 2.5 重写 `LlmAuditClient` 为进程内直调：注入 `AuditService`，
  `shardId` 固化常量 `llm-admin`，catch-记日志不抛；删除
  RestClient 依赖 → 1.3 转绿

## 3. 存量对齐

- [x] 3.1 `MigrationSchemaTest`：`OWNED_TABLES` 补 `t_llm_model` /
  `t_llm_candidate` / `t_llm_price` / `t_llm_usage` / `llm_flyway_history`；
  新增断言「V4 迁移后 4 张 LLM 表存在」（本机 MySQL 运行验证）
- [x] 3.2 `AgentGatewayControlApplication` 类注释补 llm 治理域职责；
  application.yml 无需新增配置（etcd 复用既有 `dubhehub.etcd.*`）——
  以「无 diff」为验收

## 4. 下线 dubhe-llm

- [x] 4.1 根 `pom.xml`：`<modules>` 移除 dubhe-llm；聚合范围注释同步
  （控制面单应用 + 数据面 dubhe-llm-proxy）
- [x] 4.2 删除 `dubhe-llm/` 整目录（git rm，保历史）
- [x] 4.3 `dubhe-llm-proxy`：`application.yml` `usage.base-url` 默认值
  18082 → 18081 + 注释更新；`UsageReporter` `@Value` 默认值同步 + 类注释
  （token 同源 `internal.access.token` 的部署说明）

## 5. 文档

- [x] 5.1 `README.md`：架构拓扑更新为「统一控制面（agent + llm 产品域，
  包路径分域）」；移除 :18082 独立应用描述；补 dubhe-llm-proxy usage 上报
  地址与 token 同源说明
- [x] 5.2 `contracts/llm-policy.json`：核对 producer 字段（预期零修改——
  合并后与实现首次一致）；`contracts/README.md` 若有 dubhe-llm 字样则同步

## 6. 回归

- [x] 6.1 `dubhe-agent-gateway`：`mvn test -Ddubhehub.etcd.enabled=false`
  全绿（原 112 用例 + LLM 域 21 用例 + 新增 LlmAuditClientTest 用例）
- [x] 6.2 `dubhe-llm-proxy`：`mvn test` 全绿（契约断言含 producer 一致性）
- [x] 6.3 整体构建：根目录 `mvn -q -DskipTests package` 通过（两模块产物）

## 上线清单

- [ ] 统一控制面部署（V4 幂等迁移，无需停库；真库冒烟：`t_llm_*` 数据完好）
- [x] 停 dubhe-llm（:18082 下线）（实测端口空闲，无需停）
- [x] dubhe-llm-proxy 配置刷新（usage.base-url → 18081；usage.internal-token 与
  internal.access.token 同源）
- [x] 孤儿表处置（可选）：`DROP TABLE IF EXISTS llm_flyway_history;`（实际按 README 上线清单升级为留存审计：`RENAME` 归档；本机库实测无此表——V4 由统一控制面直建，无独立应用残留；测试白名单已登记归档名 `archive_llm_flyway_history`）
- [x] 测试回归完成
