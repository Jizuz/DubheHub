# MCP 工具调用代理 业务规格

- **变更**：add-agent-gateway ｜ **能力路径**：agent-gateway/mcp-proxy
- **状态**：待评审 ｜ **类型**：ADDED（新能力）
- **上游**：proposal §2.1；《Agent网关方案》V1.1 §7.2 / §9.1 / §8.2.3

## ADDED Requirements

### Requirement: MCP 调用接入与报文校验

系统 SHALL 在 `/agent/v1/mcp` 接收 MCP JSON-RPC 2.0 报文，调用方须携带 Agent 内部 Token（服务模式），或 Agent Token + `X-On-Behalf-Of` 用户 Token（委托模式）；网关 SHALL 校验 Token 与报文格式（jsonrpc/method/id/params 结构），非法报文返回标准化错误并审计。

#### Scenario: 合法 MCP 调用端到端
- **GIVEN** Agent 已注册、目标工具已授权且 scope 判定通过、凭证有效
- **WHEN** Agent `POST /agent/v1/mcp` 携带合法 JSON-RPC 报文（method=query_record, params.recordId=R001234）
- **THEN** 网关将凭证注入 Header/meta 转发至目标 MCP Server，结果回包给 Agent，调用指标与审计日志落盘，明文凭证随后从内存释放

#### Scenario: 非法 JSON-RPC 报文被拒绝
- **GIVEN** 任意已鉴权 Agent
- **WHEN** 提交缺少 `jsonrpc` 或 `id` 字段、或 `params` 结构非法的报文
- **THEN** 网关返回标准化错误（指明报文校验失败），不转发上游，写审计

#### Scenario: 缺少 Agent Token 被拒绝
- **GIVEN** 未携带任何 Token 的请求
- **WHEN** 请求 `/agent/v1/mcp`
- **THEN** 网关返回 401 标准化错误，不进入权限判定，写审计

### Requirement: 凭证注入与内存即焚

系统 SHALL 在权限通过后向控制面 `POST /internal/credential/get` 获取明文凭证（内存信封解密），注入请求后转发 MCP Server；调用结束（成功或失败）后明文凭证 SHALL 立即从网关内存释放，SHALL NOT 缓存、SHALL NOT 出现在任何日志与指标中。

#### Scenario: 凭证用后即焚
- **GIVEN** 一次成功的 MCP 调用已完成
- **WHEN** 检查网关进程内存快照与本次调用的全部日志（访问日志、错误日志、调试日志）
- **THEN** 内存中无该明文凭证残留引用，全部日志中无明文字样（按凭证值全文检索为零命中）

### Requirement: MCP 独立超时

系统 SHALL 为每个 MCP 工具单独配置调用超时，超时后快速失败并计入熔断统计维度。

#### Scenario: 工具级超时生效
- **GIVEN** 工具 query_record 配置独立超时 3s，上游实际需 10s
- **WHEN** 网关转发该调用
- **THEN** 网关在 3s 时返回标准化超时错误，该次超时计入该 MCP 服务的熔断统计，上游连接被清理

### Requirement: 拒绝分支标准化

鉴权失败、风控拦截、scope 校验不通过、配额耗尽等拒绝分支 SHALL 返回统一的标准化错误结构（含错误码与 traceId），并全部写入审计日志。

#### Scenario: 拒绝分支返回标准化错误并留痕
- **GIVEN** Agent 发起的调用因 scope 不命中被权限插件拒绝
- **WHEN** 网关处理该拒绝
- **THEN** Agent 收到统一错误结构（错误码 + traceId，无堆栈泄露），审计日志记录拒绝原因、调用方、目标工具与 traceId
