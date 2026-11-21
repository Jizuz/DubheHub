# 技术方案：add-agent-gateway（Agent 网关）

- **变更**：add-agent-gateway ｜ **状态**：待评审
- **上游**：proposal.md、specs/agent-gateway/*（9 个能力规格）、《Agent网关方案》V1.1
- **范围**：P0 + P1（P2 配额看板 / P3 运维增强不在本变更）

## 1. 总体架构与工程结构

```
DubheHub/（绿地仓库，新增以下工程）
├── gateway-plugins/            # APISIX 自研 Lua 插件（数据面）
│   └── src/
│       ├── jwt-scope-auth.lua      # JWT 鉴权（scopes claims、Agent Token / OBO）
│       ├── prompt-guard.lua        # Prompt 风控检测
│       ├── payload-validate.lua    # OpenAI / JSON-RPC 报文校验
│       ├── gov-ratelimit.lua       # 多维限流 + 熔断三态 + 重试管控
│       ├── scope-authz.lua         # L1 本地 scope 判定 / L2 在线裁决
│       ├── credential-inject.lua   # credential/get + 注入 + 内存即焚
│       ├── sse-governance.lua      # 心跳/多级超时/断连感知/双通道取消/chunk 校验
│       ├── mask-json.lua           # JSON 结构化脱敏兜底 + SSE 异步检测
│       └── obs-trace.lua           # OTel trace + 指标 + 审计埋点上报
├── agent-gateway-control/      # 控制面（Java 17 + Spring Boot 3.x）
│   └── src/main/java/.../
│       ├── registry/      # Agent 主体 / MCP 集市（元数据校验、能力列表）
│       ├── vault/         # 信封加密（KMS 适配、data key 内存持有、轮换、重加密、吊销）
│       ├── authz/         # 策略管理、缓存下发、/internal/authz/check
│       ├── audit/         # 审计写入（链式哈希）、查询
│       ├── flow/          # 流量策略配置（限流/熔断/重试/灰度）
│       └── push/          # 配置序列化 → etcd 推送
└── deploy/                # K8s 部署（APISIX Deployment×4、control Deployment×2、etcd×3）
```

- **选型**：APISIX 3.x（etcd watch 热加载、Lua 插件）；控制面 Java 17 / Spring Boot 3.x / MyBatis（预编译参数化）；MySQL 8.0、Redis 7。
- **KMS 抽象**：`KmsClient` 接口（GenerateDataKey / DecryptDataKey / CMK 轮换通知），云厂商适配器 + 测试用 `LocalDevKms`（AES-GCM 软实现）。生产注入云 KMS，测试零外部依赖。

## 2. 存储设计

### 2.1 MySQL（控制面独立 schema `agent_gateway`，8 张表，方案 §10 字段级定义）

- `t_agent`、`t_mcp_server`、`t_mcp_tool`（含 `required_scopes`(JSON)/`owner_param`/`sensitive_fields`(JSON)/`risk_level`/`rw_flag`）、`t_authz_policy`、`t_flow_rule`、`t_quota_rule`（本变更仅建表与基础 CRUD，计量聚合属 P2）；
- `t_credential`：`secret_cipher` / `encrypted_data_key` / `kms_key_id` / `key_version` / 状态；**禁止明文列**；
- `t_audit_log`：含 `hash_sign`、`prev_hash`（链式）、`shard_id`；独立表空间 + 独立备份策略，与访问日志（落 ELK，可采样）物理分离。

### 2.2 Redis（仅计数类，无敏感数据）

`rl:{dim}:{key}`（令牌桶）、`cb:{mcpId}:state`（熔断状态）。**凭据、Token 明文、审计内容不进 Redis**。

### 2.3 etcd（APISIX 配置通道）

`/apisix/plugins-config/agent-gw/{policies|tools|flow|mask}`，带单调递增 `version`；控制面写、网关 watch。网关本地磁盘缓存最近一份（etcd 故障兜底）。

## 3. 事务与一致性设计

1. **凭证写入**：`KmsClient.generateDataKey()` → AES-GCM 加密凭证 → 单条 INSERT（credId 幂等唯一键）。KMS 失败即整体失败，无半写状态。
2. **密钥轮换（双版本）**：INSERT 新 `t_data_key`(v2, active) 与 UPDATE 旧版本 status=legacy 在同一本地事务；后台重加密任务按批读 v1 → 内存解密 → v2 加密 → `UPDATE ... WHERE cred_id=? AND key_version=v1`（CAS 防并发覆盖），失败重跑幂等；v1 保留可读直到全部迁移完成。
3. **审计链哈希**：`hash_sign = H(prev_hash ‖ canonical(payload))`；按 `shard_id` 分片，片内由单写入者（每分片一个队列 worker）串行追加保证链序；跨片并行。写入失败重试不影响链完整性（唯一键 `shard_id + seq` 幂等）。
4. **配置推送**：DB 事务提交 → 序列化 JSON → etcd `txn`（比对 version 防旧覆新）→ 网关 watch 生效；推送失败保留 DB 版本，重试补偿。
5. **L2 裁决与转发**：裁决通过后带 `decision_id` 转发并在审计中关联，保证"裁决-执行-审计"三点一线可追溯。

## 4. 关键技术点

### 4.1 SSE 治理与双通道取消（sse-governance.lua）

- 断连感知：监听 downstream 连接关闭事件（`ngx.on_abort` + cosocket 状态检测），直连拓扑下即真实客户端断开；
- `request_id → upstream` 映射存 worker 级 mlcache，cancel API 与断连事件同构处理：共享 `cancel_upstream(request_id)`（向上游 Agent 发取消 + 标记终态），天然幂等；
- idle 超时：`ngx.timer.at` 按 chunk 到达时间滑动重置，超阈值判死；对话总超时为绝对上限；
- 心跳：等待期定时下发 `: keepalive\n\n` 注释帧；
- 若部署存在代理层，按方案 §8.1 透明代理契约约束（1:1 连接、透传断连、转发 cancel）。

### 4.2 Scope 判定（scope-authz.lua）

- 期望 scope 构造 = `required_scopes` 模板字符串替换 `owner_param` 取值（纯字符串计算，无业务语义）；
- 匹配：claims scope 与期望 scope 三段精确匹配（`{domain}:{resource_id}:{action}`，仅 `resource_id` 段支持声明式 `*` 通配，通配必须来自注册元数据而非代码硬编码）；
- L1：本地策略缓存 + claims 判定，零 RPC；L2（`risk_level=L2` 或策略声明）：`POST /internal/authz/check`，超时/异常 = 拒绝（fail-safe）；
- 策略缓存：mlcache + etcd watch 失效推送，TTL 兜底（双保险）。

### 4.3 信封加密（vault 模块）

- data key 生命周期：进程内 `ConcurrentHashMap<version, DataKey>` + TTL 定时重取（`KmsClient.decryptDataKey`）；仅重取与新凭证写入触达 KMS；
- `credential/get`：内存 data key AES-GCM 解密 → 内网 HTTPS 返回 → 明文对象用后置 null，禁止 toString/日志；
- 吊销：状态位 + 读取拒绝 + 告警事件。

### 4.4 脱敏兜底（mask-json.lua）

- JSON 完整报文：按 `sensitive_fields` 路径（JSONPath 子集）定位字段值做掩码（保留首尾 N 位可配）；
- SSE 流：透传不改写；旁路 `ngx.timer` 异步分片检测（滑动窗口重组文本，命中写审计 + 告警），检测器与数据源侧共用集市下发的同一份策略 JSON。

### 4.5 鉴权与 Token 契约

- 用户会话 Token（session-service 签发）：JWT，claims 含 `scopes: string[]`、`sub`、`exp`；网关只验签（JWKS）+ 匹配，不解释语义；
- Agent Token：内部签发（控制面管理），定期轮换；OBO 模式取 `X-On-Behalf-Of` 用户 Token scopes 为准。

## 5. 灰度方案

1. **环境灰度**：预发（全插件 + Mock MCP）→ 生产金丝雀（1 台 APISIX 打标签承接 5% 租户流量）→ 观察 P99/错误率/断连取消成功率 → 全量；
2. **配置灰度**：限流/熔断阈值先宽后紧；脱敏白名单初始为空（全脱敏）；
3. **发布灰度**：控制面 2 副本滚动（先 1 后 1，健康检查 + etcd 推送连续性验证）；APISIX 4 副本逐台；
4. **数据库**：仅向前兼容 DDL（新增表/可空列），新旧版本共存期不删除/不改名列。

## 6. 回滚方案

| 故障域 | 回滚动作 | 约束 |
| --- | --- | --- |
| 数据面插件缺陷 | etcd 配置回退至上一 version（禁用问题插件）；APISIX 摘除金丝雀标签 | 秒级，无数据影响 |
| 控制面缺陷 | Deployment 回滚上一镜像；旧 schema 向前兼容可继续运行 | 轮换进行中则先停重加密任务再回滚 |
| 密钥轮换异常 | `t_data_key` 标记回退 v1 active；重加密任务幂等可重跑 | 已 v2 加密记录仍可解（双版本保留策略） |
| 审计写入失败 | 降级为本地落盘 + 补偿回放队列 | 不丢弃（有界队列满则熔断 MCP 调用 fail-safe） |
| 整体（首版上线） | 绿地首版无"上一网关版本"；预案 = LB 摘除全部网关节点停止服务（fail-closed，不留无防护直连路径），修复后重发 | 与业务方约定 RTO 窗口 |

## 7. CR 阻断清单（Code Review 必须阻断，违反即拒合并）

1. 任何日志/异常/调试输出包含凭证明文或用户明文隐私（含 Lua `ngx.log` 与 Java log）；
2. 凭证明文进入任何缓存（Lua mlcache / Redis / Java 字段长期持有）；
3. L2 高危写路径存在自动重试，或重试白名单未按工具粒度配置；
4. 审计暴露删除/修改接口，或审计写入可被业务失败跳过；
5. SQL 字符串拼接（必须 MyBatis `#{}` / PreparedStatement 参数化）；
6. 裸 `catch(Exception)` 吞错不上报（Java 禁裸捕获；Lua error 必须处理并埋点）；
7. `/internal/*` 接口缺少内网白名单 + 内部 token 双校验；
8. scope 匹配存在代码硬编码业务字段（如具体 domain 名）或隐式通配放行；
9. SSE 响应内容被改写（违反不改写红线；异步检测除外）；
10. 密钥材料（data key / CMK）落盘、落日志或进入序列化对象。

## 8. 测试策略（对齐 specs 52 场景，TDD 红绿循环）

- **单元（先写失败测试）**：scope 构造/匹配（含伪造 ID、OBO）、信封加解密（LocalDevKms 零 KMS 断言）、脱敏路径匹配、哈希链、重试分级、限流令牌桶；
- **集成**：Testcontainers（MySQL/Redis/etcd）+ APISIX 本地实例：9 个 spec 的场景逐条映射为集成测试（`spec-<capability>-S<n>` 命名）；
- **契约**：session-service JWT、KMS 接口、MCP Server 凭证注入格式；
- **性能**：SSE 2000 并发长连接、MCP 1500 QPS、credential/get P99（内存解密量级）；
- **安全**：越权矩阵（伪造资源 ID / OBO 边界 / Token 篡改重放）、日志全文检索零明文、审计篡改注入。

## 9. 未决事项（不阻断，登记 issue 跟踪）

- 审计哈希链跨 AZ 容灾形态（分片单写者的跨中心方案）；
- Agent Token 发放/轮换的存储与流程细化；
- `LocalDevKms` 与云 KMS 性能差异对轮换批参数的影响（上线前压测校准）。

