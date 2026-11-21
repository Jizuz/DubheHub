# SSE 对话代理与连接治理 业务规格

- **变更**：add-agent-gateway ｜ **能力路径**：agent-gateway/sse-chat-proxy
- **状态**：待评审 ｜ **类型**：ADDED（新能力）
- **上游**：proposal §2.1；《Agent网关方案》V1.1 §5 / §7.1 / §8.1 / §9.1

## ADDED Requirements

### Requirement: SSE 对话接入与鉴权

系统 SHALL 在 `/agent/v1/chat/completions` 提供 OpenAI 兼容的流式对话入口：客户端携带会话管理面签发的 JWT（含 scope claims）与 `X-Request-Id` 直连网关建立 SSE 连接；会话管理面 SHALL NOT 出现在 SSE 数据通路。网关 SHALL 校验 JWT 签名与过期时间，鉴权失败返回标准化错误并写审计。

#### Scenario: 有效会话 Token 建立流式对话
- **GIVEN** 客户端持有有效会话 Token（scope claims 完整）且目标 Agent 在线
- **WHEN** 客户端 `POST /agent/v1/chat/completions`（stream=true，携带 X-Request-Id）
- **THEN** 网关返回 200 与 `text/event-stream`，上游 Agent 的 chunk 被持续透传给客户端，traceId 贯穿客户端→网关→Agent

#### Scenario: 无效或过期 Token 被拒绝
- **GIVEN** 客户端持有的会话 Token 已过期
- **WHEN** 客户端请求 `/agent/v1/chat/completions`
- **THEN** 网关返回 401 标准化错误（不暴露内部细节），拒绝建立连接，并写入审计日志

### Requirement: 心跳保活与多级超时

系统 SHALL 对 SSE 连接实施：定时下发心跳注释帧（`: keepalive`）；可配置空闲超时自动关连接；对话总超时（单次会话绝对上限）；LLM 推理超时按 idle 计（相邻 chunk 间隔超阈值判死），SHALL NOT 按总时长计算以免误杀长回答与慢首 token 模型。

#### Scenario: 心跳保活下发
- **GIVEN** 一条已建立且处于等待上游输出的 SSE 连接
- **WHEN** 到达心跳周期且无业务 chunk 需要下发
- **THEN** 网关向客户端下发 `: keepalive` 注释帧，连接不被中间设备掐断

#### Scenario: LLM idle 超时判死且不误杀慢首 token
- **GIVEN** LLM idle 超时阈值配置为 30s，某模型首 token 需 20s
- **WHEN** 首个 chunk 在 20s 后到达，随后 chunk 间隔均小于 30s
- **THEN** 连接全程不被超时终止；当某相邻 chunk 间隔超过 30s 时，网关按 idle 超时终止该流并以标准化终止事件收尾

### Requirement: 双通道取消协议

系统 SHALL 支持两个取消通道且行为一致：通道一，客户端 TCP 断连被动感知（直连拓扑下即真实客户端断开）；通道二，显式 `POST /agent/v1/chat/cancel`（Body 携带 `request_id`）。任一通道触发时网关 SHALL 向上游 Agent 转发取消请求、终止 LLM 推理以节约 Token；cancel 接口 SHALL 幂等（重复取消返回成功）；被取消的流 SHALL 以标准化终止事件收尾。

#### Scenario: TCP 断连触发上游取消
- **GIVEN** 一条正在流式输出的活跃连接（request_id=req-001）
- **WHEN** 客户端关闭 TCP 连接
- **THEN** 网关感知断开并向目标 Agent 发送取消请求，Agent 终止 LLM 推理，该请求不再产生新的 Token 消耗，事件计入审计

#### Scenario: cancel API 主动取消且幂等
- **GIVEN** request_id=req-88101 的流正在推理中
- **WHEN** 客户端连续两次调用 `POST /agent/v1/chat/cancel`（Body: `{"request_id":"req-88101"}`）
- **THEN** 两次调用均返回成功，上游只收到一次有效取消并终止推理，对应 SSE 流以标准化终止事件收尾

### Requirement: 连接数保护

系统 SHALL 按用户、agentId、租户三个维度限制最大并发 SSE 会话数，超限时拒绝新连接并返回标准化错误，防止连接雪崩。

#### Scenario: 并发连接数超限拒绝
- **GIVEN** 用户 u-001 的并发 SSE 会话上限为 2，且已建立 2 条活跃连接
- **WHEN** u-001 发起第 3 条连接请求
- **THEN** 网关拒绝并返回标准化错误（非 500），提示并发上限，事件计入指标与审计

### Requirement: chunk 分片校验

系统 SHALL 对透传的 SSE chunk 做格式校验，过滤不符合规范的分片，保证前端渲染稳定。

#### Scenario: 脏分片被过滤
- **GIVEN** 上游 Agent 输出中混入格式非法的分片
- **WHEN** 网关透传流内容
- **THEN** 非法分片被过滤不下发给客户端，合法分片顺序与内容不受影响

### Requirement: SSE 灰度按新连接生效

系统 SHALL 支持按版本标签对 SSE 新建连接做灰度切流；存量长连接 SHALL NOT 被强制迁移，由对话总超时自然收敛。

#### Scenario: 灰度切流不迁移存量连接
- **GIVEN** Agent v1 存量连接 100 条，灰度规则设定 v2 占新连接 10%
- **WHEN** 新客户端建立连接
- **THEN** 约 10% 新连接路由到 v2，存量 100 条 v1 连接继续在 v1 上直至自然结束
