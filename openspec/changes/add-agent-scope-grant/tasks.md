# 任务清单：add-agent-scope-grant

- **变更**：add-agent-scope-grant ｜ **状态**：已完成
- **上游**：proposal.md → specs/agent-gateway/scope-grant/spec.md → design.md
- **TDD 纪律（强制）**：每个任务单元先写失败测试（红）→ 确认失败原因正确 → 写最小实现（绿）→ 勾选。

> 完成定义：对应测试已编写并运行、从失败转为通过（红-绿）、无跳过/注释测试、本清单逐项勾选。

## 1. 存储与迁移

- [x] 1.1 迁移脚本 `V3__agent_scope_grant.sql`：`t_agent_scope_grant`（agent + scope_pattern 授权，唯一键保证登记幂等）+ `t_agent_token_audit` 增 `status` / `reject_reason`（既有行默认 ISSUED，不回填）
- [x] 1.2 `MigrationSchemaTest` 的 DROP 白名单补 `t_agent_scope_grant`——漏掉它会导致 DROP 后 schema 非空而迁移被拒，整库表不再重建（验证：迁移测试 4/4 通过，库中 V1-V3 记录齐全）

## 2. 授权仓储与服务

- [x] 2.1 测试（红）：`AgentScopeGrantServiceTest`——登记幂等、撤销幂等、模式非法拒绝、通配命中、窄授权不放行通配、无授权即无权限、`findUngranted` 只报未命中项
- [x] 2.2 实现（绿）：`AgentScopeGrantMapper` + `AgentScopeGrantService`——复用既有 `ScopeMatcher`（domain/action 精确，resource_id 允许整体 `*`）；判定为单表读（按 agent_id 取活跃 pattern），签发热路径无额外 RPC

## 3. 签发侧接入

- [x] 3.1 测试（红）：`AgentTokenScopeGrantTest`——授权后放行、越权拒绝（400 + `SCOPE_NOT_GRANTED`）、拒绝留痕、无授权 fail-safe、撤销后失效、成功留痕状态 ISSUED
- [x] 3.2 实现（绿）：`AgentTokenController` 签发前逐条校验，任一 scope 未命中即拒绝；`AgentTokenAuditMapper.insertRejected` 记录拒绝原因
- [x] 3.3 灰度开关 `agent-gateway.token.scope-allowlist-enabled`（默认 true = fail-safe），`application.yml` 写明「生产必须为 true，登记完成后保持开启」（验证：开关关闭时既有签发用例照常通过）

## 4. 授权管理接口

- [x] 4.1 实现：`AgentScopeGrantController`——`POST /internal/agent/scopes`（登记）、`DELETE /internal/agent/scopes/{id}`（撤销，幂等）、`GET /internal/agent/scopes?agentId=`（查询）；受 `/internal/*` 内网隔离约束

## 5. 文档

- [x] 5.1 `README.md`：§3 补 agent-token scope 须先授权的说明 + 新增 §3.1「scope 词表」（含 `kb:{业务域}:read|write` 与 HolaRAG 的对应关系）
- [x] 5.2 `Agent网关方案.md`：§8.3 安全设计补签发授权、§10.5.1 补 `t_agent_scope_grant` 表、§8.3 补接入方自定义 domain 词表

## 6. 回归

- [x] 6.1 既有 `/internal/*` 测试补 `internal.access.token=`（空值 = 开发模式不校验内部令牌）：改动前这些用例因 `application.yml` 已配置内部令牌而全被拦成 401，是**先于本次变更存在**的红；按 `InternalAccessFilterTest` 的既有约定对齐（验证：8 个测试类修正）
- [x] 6.2 全量回归：`mvn test -Ddubhehub.etcd.enabled=false` → **112/112 全绿**（本机未部署 etcd，关闭后走内存配置存储；生产走 etcd，不受影响）

## 上线清单

- [x] 数据库脚本评审（V3：只增表与增列）
- [x] 配置变更提交（开关默认 true）
- [x] 回滚方案（开关置 false 即回旧行为，无需回滚表结构）
- [x] 各 Agent 授权行登记（**开关开启的前置条件**）
  - 已登记（`dubhe_hub.t_agent_scope_grant`，2026-12-01）：
    `agent-chatte` / `kb:*:write` / id=11 / creator=admin
    —— Chatte 知识库管理后台：管理面写操作（编辑/软删/恢复/重建索引）。
    scope 通配只放宽功能授权，数据可见范围仍由 HolaRAG 侧 acl_user_group 绑定决定
    （未绑定则恒不可见）。
  - 登记后端到端复验：`POST /internal/agent/token`
    - `agent-chatte` + `kb:*:write` → 200，签出令牌
    - `agent-chatte` + `rights:*:write` / `kb:hr:read` → 400 `SCOPE_NOT_GRANTED`
    - 未登记 agent + `kb:*:write` → 400（fail-safe）
    - 审计表：ISSUED / REJECTED 均留痕，拒绝原因含未命中的 scope
- [x] 测试回归完成
