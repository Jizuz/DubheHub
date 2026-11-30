# 技术方案：Agent 级 scope 授权与签发校验（add-agent-scope-grant）

## 上下文

- 关联提案、规格：`proposal.md`、`specs/agent-gateway/scope-grant/spec.md`；
- 存量：`t_authz_policy`（工具级 RBAC + scope pattern）、`t_agent_token_audit`（签发审计）已在库；
- 约束：控制面为 Spring Boot + MyBatis + MySQL（Flyway，历史表 `agent_gw_flyway_history`），
  `/internal/*` 受 `InternalAccessFilter`（IP 白名单 + 内部令牌）隔离；
- 背景：HolaRAG 知识库管理面已上线，其写操作要求 `kb:{业务域}:write` scope。

## 目标 & 非目标

✅ 技术目标

- 签发路径补上**授权判定**：复用既有 `ScopeMatcher`（pattern 侧：domain/action 精确，
  resource_id 允许 `*`），不引入第二套 scope 语法；
- 默认 fail-safe：Agent 无任何授权行 → 拒绝签发；
- 判定为**单表读**（按 agent_id 取活跃授权 pattern），签发热路径无额外 RPC；
- 授权变更即时生效（无缓存、无失效窗口）——签发是低频操作，没有必要引入缓存一致性；
- 全链路留痕：签发成功与拒绝都写 `t_agent_token_audit`。

❌ 本次不做的技术改造

- 不动数据面 Lua 插件；不动 `/internal/authz/check` 的 L2 判定；
- 不引入 etcd 配置下发（授权是低频管理数据，走库即可）；
- 不做用户中心侧的 scope 授予。

## 方案选型与对比

- 方案A：复用 `t_authz_policy`（按 `mcp_id` + `tool_name` 维度）承载 token 级授权
  - 优点：不新增表；
  - 缺点：粒度错位——策略是「工具级 RBAC」，token 级授权没有 mcp/tool 维度，
    硬塞会让 `mcp_id` / `tool_name` 变成必填的伪字段，且与 L2 判定语义混淆（两个用途一张表）。
- 方案B：新增 `t_agent_scope_grant`（agent_id + scope_pattern 维度）
  - 优点：粒度与用途一致（一个 Agent 能获得哪些 scope）；可独立演进；
    与 `t_authz_policy` 的语义边界清晰（一个管「授予什么令牌」，一个管「能调什么工具」）。
  - 缺点：多一张表（可接受）。
- 方案C：签发时调用 L2 裁决接口（`/internal/authz/check`）
  - 优点：复用现成判定链路；
  - 缺点：L2 是**工具级**裁决，语义不匹配；且签发路径多一次内网 RPC，把「低频管理操作」
    变成依赖在线服务的链路，控制面不可用时连令牌都签不出来。

**最终选型：方案B**（新增表 + 复用 `ScopeMatcher`）。

## 架构设计

```mermaid
flowchart LR
    OP[运维 / 控制面调用方] -->|POST /internal/agent/scopes| C[AgentScopeGrantController]
    C --> S[AgentScopeGrantService]
    S --> M[(t_agent_scope_grant)]
    A[内部服务] -->|POST /internal/agent/token| T[AgentTokenController]
    T --> G[AgentScopeGrantService.isGranted]
    G --> M
    T --> I[AgentTokenIssuer]
    T --> AU[(t_agent_token_audit)]
```

判定链路：签发请求 → 逐条 scope 校验 → 全通过才签发。

## 存储设计

### MySQL表变更

**新增表 `t_agent_scope_grant`**（迁移 `V3__agent_scope_grant.sql`）：

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT AUTO_INCREMENT | 主键 |
| agent_id | VARCHAR(64) NOT NULL | 被授权 Agent |
| scope_pattern | VARCHAR(128) NOT NULL | 授权模式 `{domain}:{resource_id}:{action}`，resource_id 段可为 `*` |
| remark | VARCHAR(255) NULL | 授权说明（谁、为什么授予） |
| status | TINYINT NOT NULL DEFAULT 1 | 1 生效 / 0 撤销（软删，保留痕迹） |
| creator | VARCHAR(64) NULL | 登记人 |
| create_time / update_time | DATETIME | 默认当前时间 |

- 唯一键 `uk_agent_scope (agent_id, scope_pattern)`：重复登记幂等（`ON DUPLICATE KEY UPDATE` 复位 status）；
- 索引 `idx_agent_status (agent_id, status)`：签发热路径的唯一查询走这个索引。

**修改表 `t_agent_token_audit`**：新增
- `status VARCHAR(16) NOT NULL DEFAULT 'ISSUED'`（`ISSUED` / `REJECTED`）；
- `reject_reason VARCHAR(255) NULL`（拒绝原因，含未命中的 scope）。

### Redis缓存设计

不使用。授权是低频管理数据、签发是低频操作，单表主键索引查询足够；引入缓存会带来
「撤销后仍有窗口期可签发」的语义问题，与本变更的治理目标相悖。

### ES/其他存储

无。

## 接口契约

**新增（内网管理接口）**

| 方法 | 路径 | 入参 | 出参 |
|---|---|---|---|
| POST | `/internal/agent/scopes` | `{agentId, scopePattern, remark?}` | `{ok, id}`；模式非法 → 400 `INVALID_SCOPE_PATTERN` |
| DELETE | `/internal/agent/scopes/{id}` | — | `{ok}`；幂等（重复撤销仍 ok） |
| GET | `/internal/agent/scopes?agentId=` | — | `{items:[{id, agentId, scopePattern, remark, status}]}` |

**修改**

| 方法 | 路径 | 变更 |
|---|---|---|
| POST | `/internal/agent/token` | 签发前校验 scopes；未命中授权 → 400 `SCOPE_NOT_GRANTED`（错误体含未命中的 scope）；拒绝写审计 |

**兼容策略**：签发请求体与成功响应结构不变（`{ok, token, expiresAt}`）；失败响应沿用
既有 `{ok:false, error}` 结构，仅错误文案更具体。

## 异步流程设计

无 MQ。签发与授权都是同步管理操作。

## 分布式事务 & 一致性策略

- 单库单事务：授权登记/撤销为单表写；签发审计为单表写；
- 签发流程跨「校验 → 签发 → 审计」三步，但**不需要事务**：审计写失败只记日志，
  不回滚已签发的令牌（令牌一旦签发即可用，撤回无意义）；审计写失败会被监控发现。

## 限流、熔断、降级（Sentinel）

- 本接口在内网隔离后暴露，签发端点沿用现状（无独立限流）；
- 授权校验失败时**降级方向是拒绝**（fail-safe），不降级为放行；
- 灰度开关 `agent-gateway.token.scope-allowlist-enabled=false` 时跳过校验（仅灰度期）。

## 数据迁移 & 灰度策略

1. **迁移**：V3 只新增表与新增列，不改既有数据，无需回填；
2. **登记授权**：上线前由运维用 SQL 或新接口登记各 Agent 的授权行（示例：
   `INSERT INTO t_agent_scope_grant (agent_id, scope_pattern, remark) VALUES
   ('agent-yibot', 'rights:*:read', 'Yi's 只读权益'), ('agent-chatte', 'kb:*:write', 'chatte 知识库管理后台')`）；
3. **开启校验**：开关默认 true；若必须先观察，可临时置 false——**登记完成后必须置回 true**；
4. **放量观察**：签发拒绝次数应随登记完成而回落；持续偏高说明授权登记不全或 pattern 写错。

## 风险点、降级、回滚方案

| 风险 | 影响等级 | 降级方案 | 回滚方式 |
| ---- | -------- | -------- | -------- |
| 未登记授权的 Agent 签发全部失败 | 高（影响调用方取令牌） | 开关置 false 临时回退 | 开关置 false（无需回滚表结构） |
| 授权 pattern 写错（resource_id 段部分通配） | 中 | 签发 400，报错含未命中 scope，便于定位 | 修正授权行 |
| 授权撤销后仍有已签发令牌在用 | 中 | 令牌本身带 TTL（上限 24h），自然失效 | 等待 TTL 或缩短签发 TTL |
| 审计写入失败 | 低 | 只记日志；监控「审计缺失数」告警 | 修库连接 |
| `t_agent_scope_grant` 被误清空 | 高 | 备份 + 只读管理接口；误清空后签发即拒（方向安全） | 从备份恢复 |

## 监控、日志、告警

- 日志关键字：`agent-token issued` / `agent-token rejected`（含 agentId、未命中 scope）；
- Metrics：签发成功数、签发拒绝数（按 agent 分组）、授权登记数；
- 告警：签发拒绝数 5 分钟内 > 20 → 告警（可能是登记不全或有人在试探越权）。

## 测试方案

- 单元测试覆盖：授权登记幂等 / 撤销幂等 / 模式校验 / 通配命中 / domain 与 action 不匹配 / fail-safe；
- 集成测试场景（`@SpringBootTest` + MockMvc + 真实 MySQL）：
  授权后签发成功、越权签发 400 且审计留痕、撤销后再签发被拒、无授权 Agent 被拒；
- 既有 `AgentTokenControllerTest` 需要同步：默认收紧后，测试必须先登记授权行；
- 无压测需求（管理面低频）。

## CR评审检查清单（blocker / 建议项，直接用于PR评审）

🔴 阻断项（不满足不能合并）

- 授权判定是否默认 fail-safe（无授权 → 拒绝），而非回退为放行；
- 拒绝路径是否留痕，且留痕含未命中的 scope；
- scope 匹配是否复用既有 `ScopeMatcher`（不引入第二套语法）；
- 迁移脚本是否只增不改（不改既有表结构语义）；
- 开关默认值是否为 true（fail-safe），且文档写明生产必须保持开启。

🟡 优化建议项（不阻塞合并，登记issue后续迭代）

- 授权变更的批量导入（从现有配置同步）；
- 授权登记的审批流 / 工单化；
- 签发拒绝的聚合计数看板。

## 上线步骤

1. 执行 V3 迁移（Flyway 自动，发布即生效）；
2. 登记各 Agent 的授权行（SQL 或管理接口）；
3. 观察签发拒绝数与既有 Agent 取令牌是否正常；
4. 确认开关为 true，保持开启；
5. 观察窗口 24h：签发拒绝数回落、无「审计缺失数」告警。

## 方案备注

- 与 HolaRAG 的契约：`kb` 域 resource_id 段 = 业务域；`read` = 检索，`write` = 知识库管理面写操作；
- HolaRAG 引擎侧按同一套语法判定（含 claim 段 `*` 通配），两侧语义一致；
- 本变更不改数据面、不改 L1/L2 判定路径。
