# 提案：Agent 级 scope 授权与签发校验（add-agent-scope-grant）

## 背景动因

1. **HolaRAG 知识库管理面已实现**，其写操作（编辑 / 软删 / 恢复 / 重建索引）要求调用方持有
   `kb:{业务域}:write` scope，由引擎侧按可见范围与该 scope 共同判定。
2. **签发端点目前「要什么给什么」**：`POST /internal/agent/token` 只校验 scopes 非空，
   不校验调用方是否有权获得这些 scope。内部服务只要能访问该端点，就能签出
   `kb:*:write` 这类高权限令牌。
3. **「授予知识库写权限」因此不是一次显式授权动作**，而是一次随口的请求；
   `t_agent_token_audit` 能事后看到签发记录，但拦不住越权签发。
4. **管理面把这个洞变成常态路径**：删除是删数据的高危操作，让「谁能删知识库」取决于
   调用方随手写在请求体里的一个字符串，是不可接受的。
5. **现在落地的理由**：HolaRAG 侧已就绪（OpenSpec 变更 `add-document-admin-api`），
   引擎按网关既有的 scope 语法判定（`{domain}:{resource_id}:{action}`，claim 段 `*` 通配），
   两侧需要一次对齐；签发侧的授权补齐是其中**唯一在本网关仓库内**的缺口。

## 当前现状

- **签发路径**：`AgentTokenController.issue` → `AgentTokenIssuer.issue`：仅校验 agentId 非空、
  scopes 非空、ttl 落在 (0, 1440]；scopes **原样**写入 JWT 的 `scopes` claim。
- **数据面透传**：`apisix_agent_gateway.lua` 的 `access_auth` 把 `identity.scopes` 逗号拼接后
  注入 `X-User-Scopes`（同名外部头被覆盖，伪造无效）；OBO 委托模式下取**用户 Token** 的
  scopes（Agent 自身 scope 不扩大用户的数据权限边界）。
- **scope 语法**：`{domain}:{resource_id}:{action}`；claim 段 `*` 为通配
  （`scope_authz.scope_matches`）；策略侧仅 resource_id 段允许 `*`（`ScopeMatcher.matches`）。
- **判定分层**：MCP 调用路径有 L1（工具 `required_scopes`）+ L2
  （`/internal/authz/check` → `t_authz_policy`）两道判定；**签发路径两道都没有**。
- **现有 scope 词表**：`rights:{owner}:read|write`、`kb:*:read`（出现在插件与控制面测试样例中）。
- **存储现状**：`t_authz_policy`（工具级 RBAC + scope pattern，时间窗 + 状态）、
  `t_agent_token_audit`（签发审计：**无状态列、无拒绝记录**）。

## 目标与非目标

✅ 本次目标（可验证、本次必须落地）

- agent-token 签发**只授予该 agent 已被显式授权的 scope**；未授权即拒绝签发（fail-safe）。
- scope 授权可登记 / 撤销 / 查询（内网管理接口），授权动作本身可审计。
- 签发与拒绝**都留痕**（审计表增状态与拒绝原因）。
- scope 词表补齐知识库域（`kb:{业务域}:read|write`），写清语义与 HolaRAG 的对应关系。

❌ 非目标（明确本次不做，控制范围蔓延，后续迭代）

- 不改数据面 scope 判定逻辑（L1 / L2 一行不动）。
- 不做用户中心侧的用户 scope 授予（OBO 用户 Token 的 scopes 由用户中心签发，不在本仓库）。
- 不做 HolaRAG 引擎侧实现（引擎侧在 HolaRAG 仓库，本变更只对齐契约与词表）。
- 不做 scope 授权的审批流 / 工单化（先落表 + 内网接口，登记动作由运维执行）。
- 不做 token 吊销、短有效期、密钥轮换等既有能力增强。

## 能力清单

### 新增能力

- `agent-gateway/scope-grant`：Agent 级 scope 授权的登记与撤销，以及 agent-token 签发时的授权校验。

### 修改已有能力

- 无。`agent-gateway/authz` 仍随 `add-agent-gateway` 变更在途（78/82 任务，未归档），
  本变更以**新能力**承载，待其归档后再判断是否需要合并两份规格。

## 纳入范围 / 排除范围

### 纳入范围

- `t_agent_scope_grant` 表（V3 迁移）+ `t_agent_token_audit` 增状态与拒绝原因列；
- `AgentScopeGrantMapper` / `AgentScopeGrantService` / `AgentScopeGrantController`（内网管理接口）；
- `AgentTokenController` 签发前校验（拒绝 → 400 + 审计留痕）；
- 灰度开关 `agent-gateway.token.scope-allowlist-enabled`（默认 true，生产必须为 true）；
- 文档：知识库 scope 词表、与 HolaRAG 的对应关系、上线与回滚步骤；
- 测试：签发校验的正向 / 反向 / 通配 / fail-safe / 留痕场景。

### 排除范围

- 数据面插件（Lua）改动；
- 用户中心 scope 授予；
- HolaRAG 引擎侧实现；
- 授权审批流与工单化。

## 依赖项

- HolaRAG 引擎侧按 `{domain}:{resource_id}:{action}` 解析 scope，`kb` 域的 resource_id 段 = 业务域（`biz_domain`）；
- chatte 知识库管理后台的调用方需持有 `kb:{业务域}:write`；
- MySQL `dubhe_hub` 库 + Flyway（历史表 `agent_gw_flyway_history`）。

## 待确认问题

- 现有各 Agent 的授权行由谁登记：本变更提供接口与 SQL 示例，**登记动作先由运维执行**，
  登记完成后再开启灰度开关——顺序不可颠倒。

## 初步风险预判

- **默认收紧会让未登记授权的现有 Agent 签发失败**：属预期行为（fail-safe），
  通过「先登记授权、再开启开关」的上线顺序化解；灰度期可临时把开关置 false。
- **scope pattern 写错会被拒**：resource_id 段只支持整体 `*`，不支持部分通配，
  误写表现为签发 400（拒绝）而非越权，方向安全。

## 验收信号

- 未授权 scope 的签发请求返回 400，且审计表留下拒绝记录与原因；
- 授权登记后，同一 scope 的签发成功，令牌 `scopes` claim 与请求一致；
- `kb:*:write` 命中 `kb:hr:write`（通配语义与数据面既有实现一致）；
- 未登记任何授权的 agent 签发一律被拒（fail-safe）。
