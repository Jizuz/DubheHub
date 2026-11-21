# 变更提案：add-agent-gateway（Agent 网关）

- **状态**：待评审
- **来源文档**：《Agent网关方案》V1.1（`Agent网关方案.md`，修订：通用 Scope 权限模型、信封加密凭证托管、SSE 直连拓扑与取消协议、分层脱敏）
- **Schema**：cust-schema（proposal → specs → design → tasks，串行评审）

## 1. 动因（Why）

多 Agent 平台现状痛点（方案 §1）：

1. 多 Agent（对话 Agent、知识助手等）各自实现鉴权、限流、日志、Token 计量，重复开发、标准不统一；
2. MCP 工具调用散落在各 Agent 内部，权限、凭证、审计无法统一管控，存在业务数据泄露风险；
3. SSE 流式长连接缺少统一治理，客户端断连后 LLM 推理继续运行，浪费 Token，易出现僵尸连接、连接雪崩；
4. 缺少统一配额管控，租户、用户、会话没有 Token 上限，成本不可控；
5. 审计日志分散，不满足合规溯源要求，缺少独立、防篡改审计链路；
6. 流量灰度、镜像、熔断降级能力每个 Agent 重复实现，治理规则无法集中管理。

**结论**：引入独立 Agent 网关（APISIX 数据面 + agent-gateway-control 控制面），将**流量治理、安全、权限、审计、配额、凭证托管**下沉网关层，业务 Agent 聚焦 LLM 编排与业务逻辑。网关权限模型采用通用 Scope 声明式模型，不耦合任何行业业务字段。

## 2. 范围（What）

### 2.1 数据面：APISIX 插件链（方案 §5 / §6.1 / §8）

- 插件链顺序：TLS/IP 黑白名单 → JWT 鉴权（Token scopes claims）→ Prompt 风控注入检测 → 报文校验 → 限流熔断 → Scope 权限判定（L1 读本地判定 / L2 写在线裁决）→ 路由转发 → 结构化脱敏兜底 → 指标与审计埋点；
- 两类流量：`POST /agent/v1/chat/completions`（SSE 对话，客户端直连网关，会话管理面不在数据通路）与 `POST /agent/v1/mcp`（MCP JSON-RPC 2.0）；
- SSE 连接治理：心跳、空闲超时、LLM 推理 idle 超时（按 chunk 间隔计时）、客户端断连感知、**双通道取消**（TCP 断连被动 + `POST /agent/v1/chat/cancel` 主动，`X-Request-Id` 定位，Agent 侧取消幂等）；
- 流量治理：限流、熔断、超时、重试策略（L1 查询允许指数退避、L2 高危写禁止自动重试）、灰度路由。

### 2.2 控制面：agent-gateway-control（SpringBoot，方案 §6.2）

- Agent 主体管理；MCP 集市管理（MCP 服务、工具 Schema、风险等级、`required_scopes`/`owner_param`/`sensitive_fields` 权限与脱敏元数据声明）；
- 凭证托管（**信封加密**）：KMS 生成数据密钥，凭证密文 + `encrypted_data_key` + `kms_key_id` + `key_version` 入库；双版本平滑轮换与后台重加密；data key 仅控制面进程内存持有（TTL 重取）；`credential/get` 调用瞬间解密，不缓存、不落日志，热路径零 KMS 交互；
- 权限中心：RBAC 工具授权（功能权限）+ Scope 策略管理（数据权限）；策略下发网关本地缓存 + 变更主动失效；`/internal/authz/check` L2 高危写在线裁决；
- 配额与 Token 计量、审计日志管理（哈希防篡改）、配置推送（序列化写入 etcd，APISIX 热加载）。

### 2.3 核心机制

- **通用 Scope 权限模型**：`{domain}:{resource_id}:{action}`；信任根 = 已签名用户 Token scopes（On-Behalf-Of 委托模式）或 Agent 服务 scopes；网关按工具注册元数据构造期望 scope 与调用方 claims 匹配，被注入的 Agent 伪造资源 ID 无法通过匹配；
- **分层脱敏**：数据源侧（MCP Server）出库即脱敏为主力 → 网关结构化 JSON 字段级兜底 + SSE 流异步检测（不改写流内容）→ 生成侧（Agent）输出护栏；三层共用工具注册的脱敏策略声明；
- **审计**：独立存储、全量、防篡改哈希链，与访问日志分开；
- 数据库模型 8 张表（t_agent / t_mcp_server / t_mcp_tool / t_credential / t_authz_policy / t_quota_rule / t_audit_log / t_flow_rule，方案 §10 字段级定义）。

### 2.4 分期（方案 §14）

- **本变更覆盖**：P0（上线必备：TLS、鉴权、SSE 连接治理、超时熔断、全链路 Trace、基础监控）+ P1（合规增强：Prompt 风控、分层脱敏、双层权限、独立审计日志）；
- **范围外（后续独立变更）**：P2 成本管控（Token 计量、配额、用量看板、告警）、P3 运维增强（流量镜像、故障注入、紧急开关、灰度标签）；
- 【评审假设】P2/P3 拆分为后续变更以控制本变更交付规模；如需并入本变更，请在评审时指出。

## 3. 目标边界（In / Out）

### In Scope

- §2.1–2.3 所列数据面插件、控制面模块、核心机制及其联调；
- 部署形态：APISIX K8s 多副本 + etcd 3 节点、控制面独立 Deployment（方案 §11.1）；
- 按方案 §16 完成功能、性能、安全三类验收测试。

### Out of Scope（方案 §3.2）

- LLM 推理、Agent 业务编排、业务会话上下文存储（session-service 会话管理面职责，仅依赖其签发的含 Scope claims 的会话 Token，不在本变更内开发）；
- MCP Server 业务逻辑与数据源侧脱敏的实现（以元数据契约约束接入方，源端脱敏属接入方义务）；
- 自由文本内容改写（网关不改写 SSE 流内容）；
- A2A Agent 协作协议、Agent 互相调用（本阶段明确不引入）；
- 业务数据原文的持久化（网关仅临时缓存权限策略、MCP 元数据）；
- KMS 基础设施建设本身（使用现有/云厂商 KMS 服务）；
- 首期医疗问诊中台的具体接入改造（参考场景，接入方工作）。

## 4. 高层验收标准

- 方案 §16.1–16.3 全部用例通过：SSE 流式对话与双通道取消、MCP scope 越权拒绝（伪造资源 ID）、脱敏效果（数据源侧 + 网关兜底）、Prompt 注入拦截、限流熔断、Token 篡改/重放、日志审计检查；
- 方案 §13 安全红线六条全部满足（凭证明文零打印/零缓存、高危写禁重试、内网接口不外露、双重权限校验、审计防篡改）；
- 容量基线（方案 §11.2）：峰值并发 SSE 会话 2000、MCP QPS 1500，APISIX 4 副本、控制面 2 副本。

## 5. 风险与依赖

- **外部依赖**：KMS 服务、etcd 集群、MySQL（独立 schema）、Redis（配额计数/限流）、OTel 采集链路、session-service 签发的会话 Token 契约；
- **关键风险与预案**（方案 §15）：控制面不可用→网关本地策略缓存兜底、缓存失效拦截 MCP；etcd 故障→本地缓存继续转发；MCP 雪崩→熔断快速失败；KMS 短暂故障→不影响存量调用（data key 在内存）；
- **主要技术风险**：APISIX 自研 Lua 插件的 SSE 断连感知与取消转发正确性；scope 构造规则与工具元数据声明质量；信封加密密钥轮换的数据一致性。
