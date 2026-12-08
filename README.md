# DubheHub — Agent 统一网关中台

> 收口**全部业务流量**的 AI 中台：MCP 工具调用（JWT + Scope 行级权限 + 凭证即焚）、
> SSE 流式对话（心跳/双通道取消）、业务路由鉴权（身份头注入）与流量治理
> （多维限流/熔断/重试），配控制面（集市/权限/凭证托管/审计/计量）。
>
> **已接入业务**：YiBot（多 Agent 医疗问诊，Python/LangGraph）· mcp-servers（MCP 工具服务器，Java/SpringAI）· Chatte（前端）

| 维度 | 数据 |
|---|---|
| 架构 | APISIX 数据面（Lua 插件链）+ SpringBoot 控制面（etcd 配置下发） |
| 流量模式 | `mcp` / `sse` / `sse_cancel` / `auth` 四模式单插件 |
| 测试基线 | 数据面 **131/131**（Lua 纯逻辑核心，本地可直接跑）· 控制面 **112/112**（JUnit5，**需 etcd 环境**——`deploy/docker-compose.yml` 起 etcd 后方可跑；`ConfigPushTest` 与并行用例共享同一 etcd 配置键，**全量并行**下偶发版本号竞态，单跑全绿） |
| 生产路由 | `register_prod_routes.sh` 五组路由（R20-R25），零 mock |

---

## 1. 整体架构（四端拓扑）

```
Chatte 前端 :5173
 │ Bearer {用户access(RS256·JWKS, sub+scopes)}        ┌────────────────────────┐
 ├──────────────────────────────────────────────────▶│  DubheHub APISIX :19080 │
 │ ②SSE 对话    ③业务接口(/user /chat /rag)          │  （唯一流量入口）        │
 │                                                  └─────┬──────────────┬───┘
YiBot 后端 :8000（LangGraph 多 Agent）                      │              │
 │ Bearer {agent-token} + X-On-Behalf-Of {用户access}       │ ①mcp         │
 ├─────────────────────────────────────────────────────────┘              │
 │（①MCP 工具调用：agent-token 服务身份 + OBO 用户委托）                    ▼
 │                                                  ┌────────────────────┐
 │ 网关鉴权透传（X-User-Id 注入）◀──②③路由转发──────│ agent-gateway 插件链 │
 ▼                                                  └────────────────────┘
mcp-servers :8090 /gateway/mcp（X-MCP-Token 即焚注入）
 ▲
 └── Nacos 服务注册 ──▶ 网关 Nacos discovery（多实例分流/健康检查/故障摘除）

控制面 agent-gateway-control :18081（内网：IP 白名单 + X-Internal-Token）
 ├ 工具集市注册 → GatewayConfigSync → etcd(/apisix/agent_gateway/policy/{mcpId})
 ├ agent-token 签发（HS256/K）· 凭证信封托管（KMS data key 即焚解密）
 ├ L2 高危写在线裁决（fail-safe）· 审计哈希链 · Token 计量接收
 └ MySQL(Flyway) · etcd · Redis（限流共享计数）
```

**核心设计**：控制面/数据面分离——管控变更只写 etcd 热加载（流量零重启）；
数据面到控制面的同步调用（L2 裁决/凭证解密）仅在必要路径且有 fail-safe 兜底。

## 2. 四类流量模式（单插件 agent-gateway.lua）

| 模式 | 路由（生产） | 插件链行为 | 上游 |
|---|---|---|---|
| **mcp** | `/agent/v1/mcp/yibot-tools*` | JWT 验签 → JSON-RPC 校验 → 限流（Redis）→ 熔断 → **Scope 权限 L1 本地/L2 在线** → 凭证信封解密注入（即焚）→ Nacos discovery 转发 → 响应兜底脱敏 → 审计 | mcp-servers |
| **sse** | `/agent/v1/chat/completions` | 验签 → 用户维度并发上限 → 建流（心跳 `: keepalive` / idle 按最后 chunk 计 / 总超时）→ chunk **零改写透传** → 脏分片过滤 | YiBot OpenAI 端点 |
| **sse_cancel** | `/agent/v1/chat/cancel` | 幂等取消：TCP 断连感知 + cancel API 共享取消通道，上游仅收到一次有效取消，`stream.terminated` 标准化收尾 | YiBot cancel |
| **auth** | `/user/* /chat/*` | **jwt-auth 验签（RS256 + JWKS，用户中心签发）** → 取已验签载荷的 sub/exp/scopes → Redis 用户维度限流 → **剥离外部伪造 X-User-Id → 注入网关身份头**（X-User-Id / X-User-Scopes）→ **注入共享凭证**（配置了 `cred_id` 的路由）→ 透传 | YiBot 业务路由 |
| **auth** | `/admin/*` | 同上（RS256/JWKS 验签）+ admin scope 判定在用户中心侧（方法级 @PreAuthorize） | **user-center（管理面）** |
| **auth** | `/rag/api/*` | 同上（auth 模式）+ 共享凭证（`cred-rag-engine-001`） | **HolaRAG（RAG 引擎）** |

直通路由（`/oauth/*`、`/.well-known/*`、`/portal/*`）：免鉴权 + IP 限流 → **user-center**
（身份域已迁出：原 `/user/login`、`/user/token/refresh` 路由下线）。

> **两套算法不混用**：用户令牌 = RS256（公钥来自用户中心 JWKS，网关只持公钥）；
> agent-token = HS256 + 密钥 K（服务身份，不并入用户签发权威）。

**R26（`/rag/api/*` → RAG 引擎）为什么直达而不经 YiBot 中转**：

- 少一跳 = 少一处身份头丢失的地方（网关注入的 `X-User-Id` / `X-User-Scopes` 必须原样到达引擎）；
- 引擎侧鉴权是 fail-safe 的共享凭证校验（`X-MCP-Token` + `X-User-Id`），
  **共享凭证是「直连引擎的人无法伪造身份头」的那一环**——业务路由不注入它，
  防伪造链就缺一环，而知识库管理面能删数据；
- 原 R25 的 `/rag/*` 指向 YiBot，而 YiBot 没有 `/rag` 代理路由（打到即 404）。

**部署前置**：金库中需登记 RAG 引擎的共享凭证（`cred_id=cred-rag-engine-001`，
`channel=header`、`name=X-MCP-Token`），网关凭 `cred_id` 从金库热路径取明文、注入后即焚。

**R26 的两处写法（实测踩坑，勿改回）**：

| 项 | 写法 | 反例与后果 |
|---|---|---|
| 路由匹配 | `"uri": "/rag/api/*"`（通配） | APISIX 的 `uri` 是**前缀匹配**：写成正则字面量 `"/rag/api/(.*)"` 永远匹配不上（404 Route Not Found） |
| 路径改写 | `"proxy-rewrite": {"regex_uri": ["^/rag/api/(.*)$", "/api/$1"]}` | 通配匹配**不填 `$1`**：`"uri": "/api/$1"` 会把路径吃成 `/api/` |

配套：R25 的 `"/rag/*"` 必须移除——YiBot 没有 `/rag` 处理器，
且它与 R26 争抢同一路径时先注册者胜出（请求永远到不了引擎，实测 502）。

> **插件改完要重启网关容器**：插件文件与 `src/*.lua` 是宿主机挂载，
> 但 Lua 模块在 worker 启动时加载——改文件不重启，跑的还是旧代码。
> 本次实测：重启前网关注入身份头但**不注入共享凭证**（引擎 401），
> 重启后 `/rag/api/*` 全链路 200/202/403 符合预期。

## 3. 统一身份契约（一份令牌全链路）

**用户令牌与 agent-token 分属两个签发权威**（不合并、不混用算法）：

| 令牌 | 签发方 | 算法 / 密钥 | claims | 用途 |
|---|---|---|---|---|
| 用户 access | **user-center**（`/oauth/token`） | **RS256 / JWKS 公钥**（网关只持公钥） | `sub` + `scopes` + uid/mobile/role/type/jti/exp（30min） | 前端 → 网关全部路由；refresh 经用户中心续期（不经网关） |
| agent-token | 控制面 `/internal/agent/token` | HS256 / 密钥 K（三处同源：网关 `jwt_secret` / 控制面 `AGENT_GW_JWT_SECRET`） | `sub=agentId` + `scopes` + exp | YiBot 后端 → 网关 MCP 路由（服务身份） |

> **agent-token 的 scopes 须先授权**：签发端点**只授予该 agent 已被显式登记的 scope**，
> 未登记即拒绝签发（fail-safe）——「授予某个 Agent 知识库写权限」因此是一次
> 可登记、可撤销、可审计的动作，而不是调用方在请求体里随手写下的字符串。
> 登记方式：`POST /internal/agent/scopes`（内网），详见 OpenSpec 变更 `add-agent-scope-grant`。

**OBO 行级数据权限**：网关将用户 access 原样透传 YiBot → YiBot 调 MCP 时放入 `X-On-Behalf-Of` → 网关同密钥验签，数据权限以用户 scopes 为准：
```
用户 A（scopes 含 rights:A:read）经 OBO 调 get_right_list(userId=A) → 200
                                                      (userId=B) → 403 AUTHZ_SCOPE_MISS
```
被注入操纵的 Agent 伪造资源 ID 无法通过——期望 scope 由网关从注册元数据构造，不由调用方声明。

**吊销即时性分工**：网关无状态验签不查黑名单（设计如此）→ YiBot 复核层（jti 黑名单 + DB 禁用）在采纳网关身份头时仍执行，登出/封号即时生效。

### 3.1 scope 词表

scope 语法统一为 `{domain}:{resource_id}:{action}`；`resource_id` 段支持整体 `*` 通配。
domain 段是**接入方自己的业务域**，网关不解释其业务语义，只做声明式匹配：

| scope | 语义 | 登记/授予方 |
|---|---|---|
| `rights:{归属人}:read` / `:write` | 某个用户（资源归属人）的数据权益 | 用户中心签发用户 access 时授予 |
| `kb:{业务域}:read` | 检索**可见业务域内**的知识 | 授权映射（组 → 业务域）决定可见范围，scope 只收窄 |
| `kb:{业务域}:write` | 知识库**管理面**写操作：编辑 / 软删 / 恢复 / 重建索引 | 同上，且额外要求显式授予 write |
| `kb:*:read` / `kb:*:write` | 覆盖全部业务域 | 授予方显式登记（管理面建议按域分别授予） |

**与 HolaRAG 的对应关系**：`kb` 域的 `resource_id` 段 = 知识库业务域（`biz_domain`）；
网关只负责把 scope 注入 `X-User-Scopes`，**数据权限判定在引擎侧**——
引擎按「网关注入的 scope ∩ 服务端从身份头推导的可见范围」共同判定，
scope 只收窄、绝不扩大（见 HolaRAG README §2.10 / §7.1.1）。

> `kb:*:write` 这类通配 scope 在**签发侧**必须被显式登记：授权模式
> `kb:*:write` 可覆盖申请 `kb:hr:write`，但反向不成立——
> 授权 `kb:hr:write` 不足以签出带 `kb:*:write` 的令牌（那等于把权限放大）。

## 4. 数据面：插件链全景（Lua 5.4，零外部依赖，纯逻辑可测）

| 模块 | 职责 |
|---|---|
| `jwt_scope_auth.lua` | 令牌复核：HS256 验签（agent-token，服务身份）+ **已验签载荷取身份**（用户令牌）+ scopes 提取 + OBO 委托 |
| `rsa_verify.lua` | 用户令牌 RS256 验签：JWKS 公钥（用户中心）+ JWK→PEM(DER 自实现) + kid 轮换未命中即拒 + 算法白名单只认 RS256 |
| `prompt_guard.lua` | Prompt 注入/越狱/违规拦截（规则热更新） |
| `payload_validate.lua` | OpenAI chat 参数 / JSON-RPC 2.0 结构校验 |
| `gov_ratelimit.lua` | 多维令牌桶（**memory 后端**，测试/单机） |
| `gov_ratelimit_redis.lua` | **Redis 后端**：服务端 lua 脚本原子 refill+take（单 key 一次 RTT，多 worker 共享）；故障 fail-open 放行并告警；与 memory 后端语义逐点等价（测试断言） |
| `circuit_breaker.lua` | 三态熔断（open/half_open/closed，mcp_id 维度错误率） |
| `retry_governor.lua` | 重试白名单（仅 retriable 幂等读；高危写零重试）+ 指数退避 |
| `scope_authz.lua` | Scope 构造（owner_param 顶层替换）+ 三段通配匹配 + L1 本地/L2 转在线（fail-safe 拒绝） |
| `policy_cache.lua` | 策略缓存（版本防旧覆新 + TTL + etcd watch 失效） |
| `credential_inject.lua` | 凭证双通道注入（Header / params._meta）+ **调用完成即焚**（内存零残留、日志脱敏） |
| `mask_json.lua` / `async_mask_detector.lua` | JSON 字段级兜底脱敏 / SSE 流旁路敏感检测（零改写，命中告警不阻断） |
| `sse_governance.lua` | 心跳/idle/总超时/双通道取消/并发保护/脏分片过滤/灰度按新连接 |
| `obs_trace.lua` | traceId 贯穿 + span/counter/audit 埋点（log 阶段批量上报控制面） |
| `apisix_agent_gateway.lua` | 编排核心：四模式分发 + 审计 + 凭证即焚 + **auth 模式身份头注入（防伪造）** + SSE 用户维度并发 |

## 5. 控制面：五大域 + unify-gateway 增量（SpringBoot 3 / MyBatis / Flyway）

| 域 | 能力 |
|---|---|
| registry | MCP 集市：工具注册（scope 模板语法 + owner_param 存在性校验）· 能力集市 `GET /internal/capability/list?agentId=`（仅 RBAC 授权工具） |
| authz | L2 在线裁决 `/internal/authz/check`（fail-safe）· 策略版本管理 · **etcd 配置下发** |
| vault | 凭证信封加密（KMS data key 内存持有，`credential/get` 调用瞬间解密、不缓存不落日志）· 双版本轮换/吊销 |
| audit | 哈希链防篡改（AuditHasher/ChainVerifier）· 独立存储 · 零敏感明文入库 |
| flow | 限流/熔断/重试/灰度规则管理 + 推送 |
| **unify-gateway 增量** | `EtcdConfigStore`（jetcd txn mod_revision 防旧覆新 + watch + 故障只读降级）· `GatewayConfigSyncService`（t_mcp_tool 聚合 → `/apisix/agent_gateway/policy/{mcpId}`，工具注册事件触发）· `AgentTokenController`（HS256/K 签发 + 审计留痕）· `MeteringController`（Token 用量幂等累加接收）· `t_mcp_tool.risk_level` 工具级风险列（1=L1 / 2=L2） |

## 6. 生产缺口补齐记录（G1-G6 全部交付）

| # | 缺口 | 交付物 |
|---|---|---|
| G1 | ConfigStore 仅内存 | `EtcdConfigStore`（@Primary 条件装配 `dubhehub.etcd.enabled`） |
| G2 | 策略推送键与网关读取不对齐 | `GatewayConfigSyncService` 推新键（网关 policy_loader 直读路径） |
| G3 | 无 agent-token 签发 | `AgentTokenController`（手写 HS256，格式与数据面验签逐字段对齐） |
| G4 | 上游服务名特殊连字符 | mcp-servers 服务名规范化 + APISIX discovery 对齐 |
| G5 | 限流 worker 内存态 | Redis 后端（原子脚本 + 语义等价断言 + fail-open） |
| G6 | SSE 并发 agent 粒度 | 用户维度优先（OBO 下按真实用户计数） |

## 7. 快速开始

```bash
# 1) 数据面（etcd + APISIX，配置含 nacos discovery）
cd deploy && docker compose up -d

# 2) 控制面（MySQL dubhe_hub + Flyway 自动迁移；密钥经环境变量注入）
AGENT_GW_JWT_SECRET=<K> AGENT_GW_INTERNAL_TOKEN=<强随机> \
AGENT_GW_ETCD_ENABLED=true AGENT_GW_ETCD_ENDPOINTS=http://127.0.0.1:2379 \
../mvnw spring-boot:run -pl agent-gateway-control

# 3) 一次性注册（6 工具元数据 + 凭证托管 + agent-token 签发，见 YiBot 仓库
#    openspec/changes/unify-gateway/tasks.md §8 注册动作）

# 4) 生产路由（五组，零 mock；密钥 K 与控制面同源）
CP_URL=http://host.docker.internal:18081 INTERNAL_TOKEN=... JWT_SECRET=... \
REDIS_HOST=host.docker.internal sh register_prod_routes.sh
```

**测试**：`cd gateway-plugins && lua tests/run.lua`（131/131）· `agent-gateway-control/./mvnw test`（112/112，**需 etcd**）。
时钟/RNG/HTTP/Redis 客户端一律注入，不依赖真实时间与网络。

## 8. 标准化错误码

| HTTP | code | 场景 |
|---|---|---|
| 401 | `JWT_MISSING / JWT_EXPIRED / JWT_BAD_SIGNATURE` | Token 缺失/过期/签名非法 |
| 400 | `MCP_PAYLOAD_INVALID` | JSON-RPC 2.0 报文畸形 |
| 403 | `PROMPT_GUARD_BLOCKED / TOOL_NOT_AUTHORIZED / AUTHZ_SCOPE_MISS / SCOPE_BUILD_FAILED / AUTHZ_L2_DENIED / AUTHZ_UNAVAILABLE` | 风控拦截 / RBAC 默认拒绝 / scope 不命中 / 构造失败 / L2 拒绝 / 裁决面不可达 fail-safe |
| 429 | `RATE_LIMITED / CONN_LIMIT` | 限流（含 retry_after）/ SSE 并发超限 |
| 503 | `CIRCUIT_OPEN` | 熔断打开快速失败 |

## 9. 路线图

| 阶段 | 内容 | 状态 |
|---|---|---|
| 组 6-10 | 插件链九大能力域 | ✅ TDD 全绿 |
| 组 11 | 真实 APISIX e2e + **unify-gateway 生产接入**（三仓库落地，YiBot 263 / mcp-servers 41 全绿） | ✅ 代码交付 |
| W8 联调 | e2e_unified 21 场景 + 发布切换（tag pre-gateway-unify → Chatte 切网关 → 删除收尾） | ⏳ 待执行 |
| P2 | Token 配额看板 / 网关侧配额拦截 | 规划 |
| P3 | 流量镜像 / 故障注入 | 规划 |

## 相关文档

- 设计方案全文：[`Agent网关方案.md`](./Agent网关方案.md)（数据库模型/容量规划/监控告警）
- 三方对接方案：YiBot 仓库 [`网关对接改造.md`](../YiBot/网关对接改造.md)（含代码级事实索引）
- 变更管理：[`openspec/changes/`](./openspec/changes/)
