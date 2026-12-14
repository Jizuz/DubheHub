# DubheHub — Agent 统一网关中台

> 收口**全部业务流量**的 AI 中台：MCP 工具调用（JWT + Scope 行级权限 + 凭证即焚）、
> SSE 流式对话（心跳/双通道取消）、业务路由鉴权（身份头注入）与流量治理
> （多维限流/熔断/重试），配控制面（集市/权限/凭证托管/审计/计量）；
> merge 后控制面并承接**大模型网关**（模型治理域 + OpenAI 兼容代理数据面
> dubhe-llm-proxy，策略下发/凭证托管/用量账本复用同一控制面）。
>
> **已接入业务**：YiBot（多 Agent 医疗问诊，Python/LangGraph）· mcp-servers（MCP 工具服务器，Java/SpringAI）·
> Chatte :5173（问诊前端）· Station :5174（用户中心门户）· user-center :18090（身份域）· HolaRAG :8080（知识库引擎）

| 维度 | 数据 |
|---|---|
| 架构 | APISIX 数据面（Lua 插件链）+ SpringBoot 控制面（etcd 配置下发） |
| 流量模式 | `mcp` / `sse` / `sse_cancel` / `auth` 四模式单插件 |
| 测试基线 | 数据面 **149/149**（Lua 纯逻辑核心，本地可直接跑）· 控制面 dubhe-agent-gateway **147/147**（JUnit5，含并入的 LLM 治理域用例；`-Ddubhehub.etcd.enabled=false` 内存实现可全量本地跑——`MigrationSchemaTest` 需本机 MySQL；etcd 集成路径需 `deploy/docker-compose.yml` 起 etcd——`ConfigPushTest` 曾因 etcd 键跨 Spring context 残留与 watch 异步握手竞速在全量下偶发失败，**2026-12-13 已修复**（`@BeforeEach` 键隔离 + 探测事件确认就绪 + 存储终态断言，连续两轮全量 147/147 全绿））· 数据面 dubhe-llm-proxy **69/69**（纯逻辑 53 + Redis/etcd 集成 16；集成测试需 `LLM_PROXY_TEST_REDIS_PASSWORD` 与本机 etcd，缺失时**跳过而非假通过**） |
| 生产路由 | `register_prod_routes.sh` 路由组（R20-R30，含用户中心 R27-R30），零 mock |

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

控制面 dubhe-agent-gateway :18081（统一控制面：agent + llm 产品域，包路径分界；内网：IP 白名单 + X-Internal-Token）
 ├ 工具集市注册 → GatewayConfigSync → etcd(/apisix/agent_gateway/policy/{mcpId})
 ├ agent-token 签发（HS256/K）· 凭证信封托管（KMS data key 即焚解密）
 ├ L2 高危写在线裁决（fail-safe）· 审计哈希链 · Token 计量接收
 ├ LLM 治理域（模型注册表+候选链：治理维度=业务语义别名 model_code · 价目（版本化）·
 │   用量账本（成本归因，request_id 幂等）· llm 策略下发 → etcd(/dubhehub/llm_gateway/policy/{modelCode})；
 │   凭证不自行解密（数据面实时取明文）· 管理动作审计进程内汇入同一哈希链）
 └ MySQL(Flyway，V4 起含 LLM 表) · etcd · Redis（限流共享计数）

数据面 dubhe-llm-proxy :18090（模型调用；OpenAI 兼容代理，东西向）
 ├ POST /v1/chat/completions —— 请求体原样透传，响应原样返回
 ├ 路由(model_code→候选链) · 故障兜底(分类/重试/切换) · 熔断三态
 ├ 模型维度限流(RPM/TPM) · 凭证实时取用(不缓存) · token 计量上报
 └ 策略来源：etcd watch(契约 contracts/llm-policy.json)
```

**控制面承接大模型网关**（merge-dubhe-llm-into-agent-gateway 后的组件关系——上图讲流量路径细节，此图讲组件归属与配置下发/内部调用链）：

```mermaid
flowchart LR
    subgraph Traffic["流量侧"]
        FE["Chatte :5173 / Station :5174"]
        YB["YiBot :8000（LangGraph 多 Agent）"]
        APISIX["APISIX :19080（唯一流量入口 · agent-gateway 插件链）"]
        BE["mcp-servers :8090 / user-center 等业务后端"]
        FE --> APISIX
        YB -->|"agent-token + OBO 用户委托"| APISIX
        APISIX --> BE
    end

    subgraph CP["控制面 dubhe-agent-gateway :18081（统一控制面 · merge 后承接大模型网关）"]
        direction TB
        AGENT["agent 域：registry / authz / vault / flow / metering"]
        LLM["llm 治理域：模型注册表 · 候选链 · 价目 · 用量账本 · 策略下发"]
        AUD["AuditService 审计哈希链"]
        LLM -->|"进程内直调 shard=llm-admin"| AUD
    end

    PROXY["数据面 dubhe-llm-proxy :18090（OpenAI 兼容代理 · 东西向）"]
    YB -->|"/v1/chat/completions"| PROXY

    ETCD[("etcd")]
    MYSQL[("MySQL · Flyway V1-V4（V4 起含 LLM 表）")]
    REDIS[("Redis · 限流共享计数")]

    AGENT -->|"agent 策略 CAS 发布 /apisix/agent_gateway/policy"| ETCD
    LLM -->|"llm 策略 CAS 发布 /dubhehub/llm_gateway/policy"| ETCD
    APISIX -.->|"watch agent 策略热加载"| ETCD
    PROXY -.->|"watch llm 策略（契约 llm-policy.json）"| ETCD
    PROXY -->|"/internal/credential/get · /internal/llm/usage/report"| CP
    CP --> MYSQL
    PROXY -.-> REDIS
```

**核心设计**：控制面/数据面分离——管控变更只写 etcd 热加载（流量零重启）；
数据面到控制面的同步调用（L2 裁决/凭证解密）仅在必要路径且有 fail-safe 兜底。

## 2. 关键设计思路

| # | 决策 | 为什么 | 取舍 / 影响 |
| --- | --- | --- | --- |
| 1 | **控制面 / 数据面分离** | 管控变更只写 etcd 热加载（流量零重启）；数据面→控制面的同步调用（L2 裁决 / 凭证解密）仅在必要路径 | etcd 不可用时数据面降级只读（fail-safe），但 L2 裁决面不可达时高危写拒绝放行 |
| 2 | **单插件四模式**（`mcp` / `sse` / `sse_cancel` / `auth`） | 一套插件按路由模式分发，避免每类流量各写一套插件导致治理口径分裂 | 插件内部分支多，纯逻辑核心靠 Lua 单测兜底（零外部依赖可测） |
| 3 | **身份头注入防伪造** | 上游可能自带 `X-User-*` 头；网关**先剥后注**，身份只来自已验签的令牌 | 上游若依赖自带身份头会失效——这是刻意的收敛 |
| 4 | **凭证即焚**（KMS 信封） | 共享凭证不落库、不落日志、调用瞬间解密、不缓存 | 解密路径依赖 KMS 可用性；日志与审计只留指纹 |
| 5 | **OBO 行级权限**（期望 scope 由网关从注册元数据构造） | 调用方声明的期望 scope 不可信——被注入操纵的 Agent 伪造资源 ID 会被挡住 | 期望 scope 须在工具注册时声明清楚，否则判定过严 |
| 6 | **agent-token 的 scopes 先登记后签发** | 「给某 Agent 知识库写权限」是一次**可登记、可撤销、可审计**的动作，而非请求体里随手写的字符串 | 新增能力须先在控制面登记授权 |
| 7 | **用户令牌自验签**（RS256 + JWKS 公钥，网关只持公钥） | 身份权威收敛到 user-center（唯一 OP/AS）；网关无状态验签不查黑名单 | **吊销即时性由复核层承担**（YiBot 复核 jti 黑名单 + DB 禁用），网关不保证 |
| 8 | **adapter 缓存按配置指纹失效** | 改路由配置（切验签方式 / 换 JWKS 地址 / 换共享密钥）后若仍沿用旧 adapter，会表现为「配置已改、行为没变」 | 指纹变化即重建 adapter（重启网关容器即可清缓存） |
| 9 | **限流计数下沉 Redis** | 多实例共享计数；fail-open 避免 Redis 抖动放大成业务不可用 | Redis 故障时限流退化为不拦 |
| 10 | **CORS 收敛到网关** | 前端只认网关一个地址（不直连后端）；预检由 `cors` 插件直接应答 | 网关须放行全部前端来源（Chatte :5173 / Station :5174） |
| 11 | **OpenAI 兼容零改写透传**（llm-proxy `/v1/chat/completions`） | 调用方（LangChain 等）只改 base_url 即接入；治理（模型路由/兜底/限流/计量）全收口在代理侧 | 请求体仅注入 Authorization、响应原样返回——代理不解析语义，做不了内容级改写（敏感检测走旁路告警） |
| 12 | **model_code 业务语义别名 + 候选链** | 业务按语义（如 ehr-consult）调用而非绑死物理模型；故障时分类 → 重试 → 候选切换 → 熔断兜底 | 模型映射成为治理面资产（价目版本化、成本归因 request_id 幂等），换供应商不动业务代码 |
| 13 | **模型凭证只在控制面，代理零缓存** | 明文只在调用瞬间经 `/internal/credential/get` 取用（信封解密收敛控制面单点） | 每次调用多一跳内网取凭证；换来代理侧零明文残留 + 审计解密点唯一 |

---

## 3. 四类流量模式（单插件 agent-gateway.lua）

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

## 4. 统一身份契约（一份令牌全链路）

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

### 4.1 scope 词表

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

## 5. 数据面：插件链全景（Lua 5.4，零外部依赖，纯逻辑可测）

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

**数据面有两个**：上表为 APISIX 数据面（Lua 插件链，南北向业务流量）；
**dubhe-llm-proxy :18090**（Java/WebFlux）是并列的模型调用数据面（东西向，
不经 APISIX 插件链）——治理能力对齐但实现独立：策略 etcd watch（契约
`contracts/llm-policy.json`）· 模型维度限流（RPM/TPM，Redis）· 熔断三态 ·
凭证实时取用（零缓存）· token 用量上报；见 §2 决策 11-13 与 §8 启动第 3 步。

## 6. 控制面：五大域 + unify-gateway 增量 + llm 治理域（SpringBoot 3 / MyBatis / Flyway）

| 域 | 能力 |
|---|---|
| registry | MCP 集市：工具注册（scope 模板语法 + owner_param 存在性校验）· 能力集市 `GET /internal/capability/list?agentId=`（仅 RBAC 授权工具） |
| authz | L2 在线裁决 `/internal/authz/check`（fail-safe）· 策略版本管理 · **etcd 配置下发** |
| vault | 凭证信封加密（KMS data key 内存持有，`credential/get` 调用瞬间解密、不缓存不落日志）· 双版本轮换/吊销 |
| audit | 哈希链防篡改（AuditHasher/ChainVerifier）· 独立存储 · 零敏感明文入库 |
| flow | 限流/熔断/重试/灰度规则管理 + 推送 |
| **unify-gateway 增量** | `EtcdConfigStore`（jetcd txn mod_revision 防旧覆新 + watch + 故障只读降级）· `GatewayConfigSyncService`（t_mcp_tool 聚合 → `/apisix/agent_gateway/policy/{mcpId}`，工具注册事件触发）· `AgentTokenController`（HS256/K 签发 + 审计留痕）· `MeteringController`（Token 用量幂等累加接收）· `t_mcp_tool.risk_level` 工具级风险列（1=L1 / 2=L2） |
| **llm 治理域**（merge 并入，`com.dubhehub.agentgateway.llm.*`，包路径分界域内自治） | 模型注册表 `t_llm_model`（业务别名 model_code）+ 候选链 `t_llm_candidate` · 价目版本化 `t_llm_price` · 用量账本 `t_llm_usage`（request_id 幂等 + 成本归因）· 策略经 `LlmPolicyStore`（`LlmPolicyPublisher` 生产实现）CAS 发布 etcd `/dubhehub/llm_gateway/policy/{modelCode}` · 管理动作审计**进程内直调**汇入同一哈希链（shard=llm-admin）· 内部端点 `/internal/llm/*`（凭证取用 + 用量上报，`InternalAccessFilter` 管控） |

## 7. 生产缺口补齐记录（G1-G6 全部交付）

| # | 缺口 | 交付物 |
|---|---|---|
| G1 | ConfigStore 仅内存 | `EtcdConfigStore`（@Primary 条件装配 `dubhehub.etcd.enabled`） |
| G2 | 策略推送键与网关读取不对齐 | `GatewayConfigSyncService` 推新键（网关 policy_loader 直读路径） |
| G3 | 无 agent-token 签发 | `AgentTokenController`（手写 HS256，格式与数据面验签逐字段对齐） |
| G4 | 上游服务名特殊连字符 | mcp-servers 服务名规范化 + APISIX discovery 对齐 |
| G5 | 限流 worker 内存态 | Redis 后端（原子脚本 + 语义等价断言 + fail-open） |
| G6 | SSE 并发 agent 粒度 | 用户维度优先（OBO 下按真实用户计数） |

## 8. 启动流程

```bash
# 1) 数据面（etcd + APISIX，配置含 nacos discovery）
cd deploy && docker compose up -d

# 2) 控制面（MySQL dubhe_hub + Flyway 自动迁移；密钥经环境变量注入）
AGENT_GW_JWT_SECRET=<K> AGENT_GW_INTERNAL_TOKEN=<强随机> \
AGENT_GW_ETCD_ENABLED=true AGENT_GW_ETCD_ENDPOINTS=http://127.0.0.1:12379 \
../mvnw spring-boot:run -pl dubhe-agent-gateway

# 3) 模型调用数据面 dubhe-llm-proxy（WebFlux；策略 watch / 凭证取用 / 用量上报均指向统一控制面 18081）
#    后端选择：llm-proxy.store.backend=redis（生产：Redis 共享态 + etcd 策略）
#              | memory（开发/测试：内存实现，不依赖任何外部服务）
#    两个 token 部署同源 = 控制面 internal token（AGENT_GATEWAY_INTERNAL_TOKEN 同值；
#    漏注入时用量上报被控制面 401 静默拒绝——上报不阻断主流程，但用量账本会丢数据）
LLM_PROXY_STORE_BACKEND=redis \
LLM_PROXY_CONTROL_PLANE=http://127.0.0.1:18081 \
LLM_PROXY_CONTROL_PLANE_INTERNAL_TOKEN=$AGENT_GATEWAY_INTERNAL_TOKEN \
LLM_PROXY_USAGE_BASE=http://127.0.0.1:18081 \
LLM_PROXY_USAGE_INTERNAL_TOKEN=$AGENT_GATEWAY_INTERNAL_TOKEN \
../mvnw spring-boot:run -pl dubhe-llm-proxy

# 4) 一次性注册（6 工具元数据 + 凭证托管 + agent-token 签发，见 YiBot 仓库
#    openspec/changes/unify-gateway/tasks.md §8 注册动作）

# 5) 生产路由（五组，零 mock；密钥 K 与控制面同源）
CP_URL=http://host.docker.internal:18081 INTERNAL_TOKEN=... JWT_SECRET=... \
REDIS_HOST=host.docker.internal sh register_prod_routes.sh
```

### 8.1 前置依赖

| 组件 | 地址 | 必需 | 说明 |
| --- | --- | --- | --- |
| Docker / Compose | — | ✅ | 数据面 APISIX(:19080) + etcd(:12379) + 控制面依赖的 MySQL/Redis |
| Nacos | `127.0.0.1:8848` | 用 discovery 时 | 服务发现（`dubhe-user-center` / `mcp-tool-server`） |
| MySQL | 控制面 `dubhe_hub` 库 | 控制面必需 | Flyway 自动迁移 |
| Redis | `:6379` | 数据面必需 | 限流共享计数（fail-open） |

### 8.2 全系统启动顺序（自底向上）

```
1. MySQL :13306（开发库）+ Redis :6379
2. DubheHub 数据面 :19080（docker compose）+ 控制面 :18081   ← 本系统
3. 模型调用数据面 dubhe-llm-proxy :18090（策略 watch / 凭证取用 / 用量上报
   均指向控制面 :18081——须在控制面启动后拉起，见 §8 启动第 3 步）
4. user-center :18090（AS / JWKS 提供方；网关的 jwks_url 指向它）
5. YiBot :8000 · HolaRAG :8080 · mcp-servers :8090
6. Chatte :5173 · Station :5174
```

> 顺序不可颠倒：网关的 JWKS 依赖 user-center；业务路由依赖 user-center 的令牌签发；
> llm-proxy 的策略/凭证/上报端点依赖控制面（启动前调用会被拒绝或降级）。
> 注：3 与 4 标注端口相同（18090）——user-center 为外部系统、端口以其部署侧
> 实际为准（README 为历史沿用描述）；同机部署时需错开。

### 8.3 验证

```bash
curl -s http://127.0.0.1:19080/.well-known/openid-configuration | head -c 120  # 数据面可达
curl -s http://127.0.0.1:19180/apisix/admin/routes -H 'X-API-KEY: <key>' | head -c 200  # 路由已注册
```

**测试**：`cd gateway-plugins && lua tests/run.lua`（149/149）· 仓库根 `./mvnw -pl :dubhe-agent-gateway test`（147/147，含并入的 LLM 治理域用例；`-Ddubhehub.etcd.enabled=false` 内存实现可全量本地跑——`MigrationSchemaTest` 需本机 MySQL；etcd 路径需 `deploy/docker-compose.yml` 起 etcd——`ConfigPushTest` 竞速问题 **2026-12-13 已修复**（见测试基线表注））· 仓库根 `./mvnw -pl :dubhe-llm-proxy test`（69/69；纯逻辑部分无外部依赖，Redis/etcd 集成部分需 `LLM_PROXY_TEST_REDIS_PASSWORD=...` 与本机 etcd）。

**跨应用契约**：`contracts/` 存放跨进程/跨语言的数据契约（agent-token / gateway-policy / llm-policy），两侧各有断言测试——把契约从「靠 review 保证」升级为「靠测试保证」。详见 `contracts/README.md`。
时钟/RNG/HTTP/Redis 客户端一律注入，不依赖真实时间与网络。

## 9. 标准化错误码

| HTTP | code | 场景 |
|---|---|---|
| 401 | `JWT_MISSING / JWT_EXPIRED / JWT_BAD_SIGNATURE` | Token 缺失/过期/签名非法 |
| 400 | `MCP_PAYLOAD_INVALID` | JSON-RPC 2.0 报文畸形 |
| 403 | `PROMPT_GUARD_BLOCKED / TOOL_NOT_AUTHORIZED / AUTHZ_SCOPE_MISS / SCOPE_BUILD_FAILED / AUTHZ_L2_DENIED / AUTHZ_UNAVAILABLE` | 风控拦截 / RBAC 默认拒绝 / scope 不命中 / 构造失败 / L2 拒绝 / 裁决面不可达 fail-safe |
| 429 | `RATE_LIMITED / CONN_LIMIT` | 限流（含 retry_after）/ SSE 并发超限 |
| 503 | `CIRCUIT_OPEN` | 熔断打开快速失败 |

**llm-proxy 侧**（模型调用数据面；OpenAI 风格错误体 `{"error":{"message","type"}}`）：

| HTTP | type | 场景 |
|---|---|---|
| 400 | `invalid_request_error` | 缺 model（model_code）字段 |
| 429 | `rate_limit_error` | 模型维度 RPM/TPM 限流（响应带 `Retry-After` 头） |
| 502 | `upstream_error` | 上游调用失败兜底 |
| 503 | `upstream_unavailable` | 候选链耗尽（分类/重试/切换/熔断后仍失败） |

## 10. 接入指引（怎么把服务/前端接进网关）

### 10.1 三类接入方

| 接入类型 | 典型 | 认证方式 | 接入动作 |
| --- | --- | --- | --- |
| **A 前端** | Chatte :5173 / Station :5174 | 用户 access（RS256，user-center 签发） | 前端只改 `VITE_API_BASE_URL` 指向网关；OIDC 端点由网关直通（`/oauth` `/portal`），无需注册 |
| **B 后端服务** | YiBot :8000 / mcp-servers :8090 | agent-token（HS256，密钥 K）+ OBO 传递用户 access | ① 工具注册（scope 模板 + owner_param）② 授权 scopes ③ 取 agent-token ④ 带 `X-On-Behalf-Of` 调 MCP 路由 |
| **C 新增路由** | 新的业务面 / 引擎面 | 按模式选 `auth` / `sse` / `mcp` | 在 `deploy/register_prod_routes.sh` 加一段并注册路由（`PHASE=add` 先加、`switch` 后切） |
| **D 大模型调用方** | YiBot :8000（LangChain 客户端） | 东西向直调 llm-proxy :18090（OpenAI 兼容，不经 APISIX；计量归属靠 `X-Internal-Token` 校验 `X-User-Id`，无网关令牌体系） | ① 控制面登记模型（model_code + 候选链 + 价目）与 llm 策略 ② 业务侧把 OpenAI `base_url` 指向 :18090、`model` 字段用 model_code——**零代码改造**接入 |

### 10.2 路由与模式对照

| 路由 | 模式 | 上游 | 鉴权 | 治理 |
| --- | --- | --- | --- | --- |
| `/oauth/*` `/.well-known/*` `/portal/*` | 直通（限流） | user-center | 端点自带 | IP 限流（60/分） |
| `/admin/*` | `auth` | user-center | RS256 验签 → 身份头注入 | 限流 + scope 校验 |
| `/user/*` `/chat/*` `/rag/api/*` | `auth` | YiBot / HolaRAG | 同上 | 限流 + scope 校验 |
| `/agent/v1/chat/completions` | `sse` | YiBot | HS256 + 密钥 K | 心跳 / 双通道取消 / 并发保护 |
| `/agent/v1/mcp/*` | `mcp` | mcp-servers（discovery） | agent-token + scope L1/L2 | 凭证即焚 + 熔断 + 限流 |

### 10.3 调用示例

```bash
# A 前端：授权码换令牌（公共客户端：只带 client_id + PKCE）
curl -X POST http://127.0.0.1:19080/oauth/token \
  -H 'Content-Type: application/x-www-form-urlencoded' \
  --data-urlencode 'grant_type=authorization_code' --data-urlencode 'code=CODE' \
  --data-urlencode 'code_verifier=VERIFIER' \
  --data-urlencode 'redirect_uri=http://localhost:5173/callback' \
  --data-urlencode 'client_id=chatte'

# B 后端：MCP 工具调用（agent-token + OBO 用户令牌）
curl -X POST http://127.0.0.1:19080/agent/v1/mcp/yibot-tools \
  -H "Authorization: Bearer $AGENT_TOKEN" \
  -H "X-On-Behalf-Of: $USER_ACCESS_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"search_knowledge_base","arguments":{"query":"感冒"}}}'
```

### 10.4 接入自检清单

- [ ] 工具已在控制面注册（scope 模板 + owner_param 存在性校验通过）
- [ ] 该 agent 的 scopes 已显式授权（否则签发端点拒绝出 token）
- [ ] 路由已在 `register_prod_routes.sh` 注册并生效（`GET /apisix/admin/routes` 可见）
- [ ] CORS 白名单包含本前端来源（`CORS_ALLOW_ORIGINS`）
- [ ] 令牌算法与路由匹配：用户路由走 RS256/JWKS，服务路由走 HS256 + 密钥 K

---

## 11. 路线图

| 阶段 | 内容 | 状态 |
|---|---|---|
| 组 6-10 | 插件链九大能力域 | ✅ TDD 全绿 |
| 组 11 | 真实 APISIX e2e + **unify-gateway 生产接入**（三仓库落地，YiBot 263 / mcp-servers 41 全绿） | ✅ 代码交付 |
| W8 联调 | e2e_unified 21 场景 + 发布切换（tag pre-gateway-unify → Chatte 切网关 → 删除收尾） | ⏳ 待执行 |
| P2 | Token 配额看板 / 网关侧配额拦截 | 规划 |
| P3 | 流量镜像 / 故障注入 | 规划 |

## 剩余待完成项与未来规划

> 更新于 2026-12-13（merge-dubhe-llm-into-agent-gateway 实施完成并归档后）。上面「交付进度」表中的 W8/P2/P3 为阶段级事项，本节收录**工程级**剩余项与规划，避免散落在变更目录里。

### 近期待完成（merge 变收尾的生产上线动作）

- [ ] 统一控制面部署：新 jar 含 V4 幂等迁移（`llm_flyway_history` 已建过表的环境自动空跑、数据零丢失）
- [x] 停 :18082 旧 dubhe-llm 进程，确认无流量后回收端口（2026-12-13 实测：无监听/无连接/无 JVM 进程，端口本已空闲）
- [x] dubhe-llm-proxy 配置刷新：`usage.base-url` → :18081，token 与控制面 `internal.access.token` 同源（2026-12-13 验证：默认值 18081 ✓、UsageReporter 上报带 X-Internal-Token ✓、启动模板补 LLM_PROXY_*_INTERNAL_TOKEN 注入行；本机无运行实例，下次启动生效）
- [x] 孤儿表处置：`llm_flyway_history` 归档/重命名（历史迁移记录留存，便于审计追溯）——本机库实测无此表（V4 由统一控制面 Flyway 直建，`agent_gw_flyway_history` 4 条记录全绿，无独立应用残留）；处置方式定为 `RENAME TABLE llm_flyway_history TO archive_llm_flyway_history`，`MigrationSchemaTest` 白名单已同步登记归档名，曾跑过独立应用的环境处置后测试仍可清库重建
- [ ] openspec 归档补齐：add-agent-gateway / add-agent-scope-grant / add-business-route-shared-credential 三变更归档，能力规格提升至主 specs（当前主 specs 仅 llm-control-plane 一个能力）

### 未来规划（候选变更，按优先级）

| 优先级 | 方向 | 说明 |
| --- | --- | --- |
| P2 | **LLM 用户额度治理域** | 现状：配额计量入账已在 llm-proxy（Redis 键 `quota:llm:{uid}:{yyyymmdd}`），但上限值散落业务方本地配置（YiBot `LLM_DAILY_TOKEN_QUOTA=50000`）、超额判定（42901）留在业务侧——其他业务方接入需各自重写拦截。收口方案：控制面新增 `t_llm_quota_rule`（per-user/per-tier 每日 token 或金额上限）→ 随治理面下发 → **llm-proxy 入口统一拦截** → 业务侧删除本地 check 与硬编码；同时是「交付进度」表 P2 配额看板/网关侧拦截的数据基础 |
| P3 | etcd CAS 双实现合并 | `EtcdConfigStore`（agent 域）与 `LlmPolicyStore`（llm 域）两套 etcd CAS/watch 结构相近，合并为通用组件可降维护成本；注意两域键空间与 envelope 结构差异（见 merge 变更 design 方案 C 的边界说明） |
| P3 | 配置前缀统一 | `dubhe-llm-proxy` 配置仍用历史前缀 `llm-proxy.*`，统一为 `dubhe-llm-proxy.*` 属破坏性变更——需一次性切换并给出兼容期迁移说明 |

## 相关文档

- 设计方案全文：[`Agent网关方案.md`](./Agent网关方案.md)（数据库模型/容量规划/监控告警）
- 三方对接方案：YiBot 仓库 [`网关对接改造.md`](../YiBot/网关对接改造.md)（含代码级事实索引）
- 变更管理：[`openspec/changes/`](./openspec/changes/)
