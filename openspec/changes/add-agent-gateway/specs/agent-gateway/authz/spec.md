# 通用 Scope 权限模型 业务规格

- **变更**：add-agent-gateway ｜ **能力路径**：agent-gateway/authz
- **状态**：待评审 ｜ **类型**：ADDED（新能力）
- **上游**：proposal §2.3；《Agent网关方案》V1.1 §6.1.6 / §6.2.4 / §8.3.1 / §8.3.5 / §9.2.1

## ADDED Requirements

### Requirement: 通用 Scope 声明式权限模型

系统 SHALL 采用声明式 Scope 权限语法 `{domain}:{resource_id}:{action}`：功能权限 = RBAC 工具授权（Agent-工具），数据权限 = 资源归属 scope 匹配；信任根 SHALL 为已签名 Token 的 scopes claims（用户会话 Token 或 Agent 服务 Token），网关 SHALL NOT 解释任何业务字段语义。数据权限的期望 scope SHALL 由工具注册元数据（`required_scopes` 模板 + `owner_param` 指向的请求参数取值）构造。

#### Scenario: scope 命中 L1 本地放行
- **GIVEN** 工具 query_record 声明 `required_scopes=["ehr:{owner}:read"]`、`owner_param="recordId"`，调用方 Token claims 含 `ehr:R001234:read`，该工具为 L1 读操作
- **WHEN** Agent 提交 params.recordId=R001234 的调用
- **THEN** 网关本地构造期望 scope `ehr:R001234:read` 并匹配通过、放行，全程零内网 RPC（authz/check 调用计数为 0）

#### Scenario: 被注入的 Agent 伪造资源 ID 被拒绝
- **GIVEN** 调用方 Token claims 仅含 `ehr:R001234:read`
- **WHEN** Agent（被注入操纵）提交 params.recordId=R009999 的调用
- **THEN** 期望 scope `ehr:R009999:read` 与 claims 不命中，网关返回 403 标准化错误并写审计（记录不匹配详情）

#### Scenario: 未授权工具默认拒绝
- **GIVEN** Agent 未被授予工具 update_record 的功能权限（RBAC 不通过）
- **WHEN** Agent 调用 update_record
- **THEN** 默认拒绝，返回 403 标准化错误并写审计，不进入数据权限判定

### Requirement: L1/L2 分流判定

系统 SHALL 将读操作（L1）权限判定下沉网关本地（策略缓存 + Token claims + 请求参数纯计算）；L2 高危写操作 SHALL 调用控制面 `POST /internal/authz/check` 在线裁决（报文含 agentId/mcpId/toolName/subject/expectedScopes/traceId），裁决通过方可转发。

#### Scenario: L2 高危写在线裁决通过
- **GIVEN** 工具 update_record 为 L2 高危写，控制面裁决服务正常
- **WHEN** scope 均匹配的 Agent 提交写调用
- **THEN** 网关调用 `/internal/authz/check`，收到 `{"pass":true,...}` 后转发上游；裁决请求与结果均写审计

#### Scenario: L2 在线裁决拒绝
- **GIVEN** 控制面对该次 L2 裁决返回 `pass=false`
- **WHEN** 网关收到裁决结果
- **THEN** 拒绝转发，返回 403 标准化错误并写审计

### Requirement: On-Behalf-Of 委托模式

系统 SHALL 支持委托模式：Agent Token + `X-On-Behalf-Of` 用户 Token 调用时，数据权限 SHALL 以用户 Token 的 scope 为准；Agent 自身服务 scopes SHALL NOT 扩大用户的数据权限边界。

#### Scenario: 委托模式下以用户 scope 为准
- **GIVEN** Agent 服务 scopes 含 `ehr:*:read`，被委托用户 Token 仅含 `ehr:R001234:read`
- **WHEN** Agent 以 On-Behalf-Of 模式提交 params.recordId=R009999 的读调用
- **THEN** 按用户 scope 判定期望 `ehr:R009999:read` 不命中，拒绝并写审计

### Requirement: 策略缓存与主动失效

权限策略 SHALL 下发网关本地缓存（TTL 可配置）；策略变更时控制面 SHALL 主动触发缓存失效推送；失效窗口期 SHALL 有界（秒级）。

#### Scenario: 策略变更主动失效生效
- **GIVEN** 网关本地缓存策略 P1（授权工具集 S）
- **WHEN** 管理员在控制面将 P1 变更为 S'（移除某工具）并推送失效
- **THEN** 网关在失效窗口期内更新本地缓存，之后的调用按 S' 判定（被移除工具的调用被拒绝）

### Requirement: 控制面不可用降级

控制面不可用时：缓存有效期内的 L1 读流量 SHALL 继续本地判定；缓存失效后 MCP 调用 SHALL 被拦截（fail-safe，保障安全）；SSE 对话流量不受影响。

#### Scenario: 控制面宕机时缓存兜底与失效拦截
- **GIVEN** 控制面服务宕机，网关本地策略缓存仍在有效期内
- **WHEN** L1 读调用到达
- **THEN** 本地判定继续放行；当缓存过期后同类调用到达
- **THEN** 调用被拦截并返回标准化错误（提示策略暂不可用），写审计
