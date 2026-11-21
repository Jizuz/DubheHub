# 集市注册与配置推送 业务规格

- **变更**：add-agent-gateway ｜ **能力路径**：agent-gateway/registry
- **状态**：待评审 ｜ **类型**：ADDED（新能力）
- **上游**：proposal §2.2；《Agent网关方案》V1.1 §6.2.1 / §6.2.2 / §6.2.8 / §6.2.9 / §8.5.1 / §9.2.3 / §9.2.4

## ADDED Requirements

### Requirement: Agent 主体与 MCP 集市注册

控制面 SHALL 提供 Agent 主体管理（agentId、租户、状态、标签、版本）与 MCP 集市管理（MCP 服务注册、工具 schema、入参出参、风险等级、读写标记、`required_scopes`/`owner_param` 权限元数据、`sensitive_fields` 脱敏声明）；注册时 SHALL 校验元数据合法性（scope 模板符合 `{domain}:{resource_id}:{action}` 语法、owner_param 指向的参数存在于工具入参 schema）。

#### Scenario: 非法 scope 模板注册被拒绝
- **GIVEN** 管理员注册工具，提交 required_scopes=["ehr:read"]（缺 resource_id 段）
- **WHEN** 控制面校验注册请求
- **THEN** 注册被拒绝并返回明确校验错误，该工具不可用（不进入能力集市）

#### Scenario: owner_param 与 schema 不一致被拒绝
- **GIVEN** 工具入参 schema 仅含 recordId、timeRange
- **WHEN** 注册时声明 owner_param="patientNo"（schema 中不存在）
- **THEN** 注册被拒绝并返回校验错误

### Requirement: 能力集市查询

`GET /internal/capability/list?agentId=` SHALL 仅返回该 Agent 被授权（RBAC 通过）的可用工具列表，含调用所需的权限元数据声明。

#### Scenario: 能力列表只含授权工具
- **GIVEN** agent-inquiry-01 被授予 query_record，未被授予 update_record
- **WHEN** 拉取其能力列表
- **THEN** 列表含 query_record（含 required_scopes/owner_param/sensitive_fields 元数据），不含 update_record

### Requirement: 配置推送与热加载

控制面变更（权限、限流、脱敏、路由规则）后 SHALL 序列化插件配置写入 etcd，APISIX 自动热加载，全程 SHALL 无需重启网关；etcd 故障时网关 SHALL 使用本地缓存兜底继续转发存量流量，仅停止接收新配置变更。

#### Scenario: 配置变更热生效
- **GIVEN** 网关集群正常运行
- **WHEN** 管理员修改限流阈值并执行配置推送
- **THEN** 全部网关节点在秒级窗口内加载新阈值并按新值执行，期间无重启、无存量连接中断

#### Scenario: etcd 故障本地缓存兜底
- **GIVEN** etcd 集群全部节点故障
- **WHEN** 流量持续到达网关
- **THEN** 网关以本地缓存的配置继续正常转发存量流量，配置变更暂停生效，etcd 恢复后自动追平变更（网关日志可见配置降级与恢复事件）
