# 分层脱敏 业务规格

- **变更**：add-agent-gateway ｜ **能力路径**：agent-gateway/masking
- **状态**：待评审 ｜ **类型**：ADDED（新能力）
- **上游**：proposal §2.3；《Agent网关方案》V1.1 §6.1.9 / §8.3.3 / 附录 B / §16.1

## ADDED Requirements

### Requirement: 三层脱敏架构与统一策略声明

脱敏 SHALL 分三层实施：数据源侧（MCP Server 按集市下发的字段级策略出库即脱敏，主力层）→ 网关侧（JSON 完整报文字段级脱敏兜底；SSE 流不改写、异步敏感信息检测）→ 生成侧（业务 Agent 输出护栏）。三层 SHALL 共用工具注册的同一份脱敏策略声明（`sensitive_fields`），避免规则漂移；策略 SHALL 支持角色白名单查看明文。

#### Scenario: 网关 JSON 兜底脱敏
- **GIVEN** 工具 query_record 声明 `sensitive_fields=["idCard"]`，上游 MCP Server 未执行源端脱敏、返回了明文身份证号
- **WHEN** 网关回包给 Agent
- **THEN** Agent 收到的 JSON 中 idCard 字段为掩码值（按策略格式），其他字段不受影响，脱敏动作计入审计

#### Scenario: SSE 流不改写、异步检测告警
- **GIVEN** 一条流式回复中包含敏感信息片段
- **WHEN** 网关向客户端透传该流
- **THEN** 客户端收到的流内容与上游输出逐字节一致（未被改写）；网关异步检测命中后写审计并发告警，不阻断当次流

#### Scenario: 角色白名单可见明文
- **GIVEN** 脱敏策略配置角色 `auditor` 在白名单内
- **WHEN** 该角色的调用方发起同一 MCP 查询
- **THEN** 响应中 idCard 字段保留明文，白名单命中计入审计

#### Scenario: 数据源侧与网关侧策略一致
- **GIVEN** 管理员在 MCP 集市为工具声明 sensitive_fields=[idCard, phone]
- **WHEN** 控制面下发策略
- **THEN** 数据源侧脱敏配置与网关兜底配置来源于同一份声明（配置一致性校验通过），任一侧单独修改不被允许（无独立配置通道）
