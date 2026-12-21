# DubheHub — Agent 统一网关中台

> **「万能医疗服务」平台的统一流量入口**——收口全部南北向业务流量的 AI 网关中台：
> MCP 工具调用（JWT + Scope 行级权限 + 凭证即焚）、SSE 流式对话（心跳 / 双通道取消）、
> 业务路由鉴权（RS256/JWKS 验签 + 身份头注入）与流量治理（多维限流 / 熔断 / 重试），
> 配统一控制面（工具集市 / 权限 / 凭证托管 / 审计 / 计量）；控制面同时承接**大模型网关**
> （模型治理域 + OpenAI 兼容代理数据面 `dubhe-llm-proxy`，策略下发 / 凭证托管 / 用量账本复用同一控制面）。
>
> **已接入业务**：YiBot（多 Agent 医疗问诊，Python/LangGraph）· mcp-servers（MCP 工具服务器，Java/SpringAI）·
> Chatte :6173（问诊前端）· Station :6174（用户中心门户）· user-center :6200（身份域）· HolaRAG :6300（知识库引擎）

<!-- platform-doc:begin -->
> 📐 **平台定位**：「万能医疗服务」平台的**统一流量入口**——四类流量模式（`mcp`/`sse`/`sse_cancel`/`auth`）一套插件链收口，承担验签、Scope 行级权限、限流熔断、凭证即焚、审计哈希链；控制面并承接**大模型网关**治理域。
> 🧭 **上下游**：上游 = Chatte `:6173` / Station `:6174` / YiBot `:6500`（全部经本网关）→ **本应用** → 下游 = mcp-servers `:6400` / HolaRAG `:6300` / user-center `:6200` / dubhe-llm-proxy `:6091`
> 🔌 **端口**：数据面 `:6080`（宿主 → 容器 6180）· Admin API `:6082` · 控制面 `:6090` · llm-proxy `:6091` · etcd `:12379`
> 📖 **平台全景**：[《万能医疗》· 平台技术架构总览](docs/万能医疗.md) ｜ 本应用：[§3 DubheHub · 统一网关](docs/万能医疗.md#sec-dubhehub) ｜ [§2 端到端主流程](docs/万能医疗.md#sec-flows) ｜ [§9.2 权限模型](docs/万能医疗.md#sec-authz) ｜ [§9.5 LLM 网关](docs/万能医疗.md#sec-llm) ｜ [§13.1 端口表](docs/万能医疗.md#sec-ports)
> 🔗 **副本说明**：本仓 `docs/万能医疗.md` 为**同步副本**（唯一真源 `/Users/jizuz/WorkSpace/AI/万能医疗.md`，由 `AI/scripts/sync_platform_doc.py` 分发）——**请勿手改**，改动请改主文档后重新同步。
<!-- platform-doc:end -->

| 维度 | 数据 |
|---|---|
| 架构 | APISIX 数据面（Lua 插件链，南北向）+ SpringBoot 统一控制面（etcd 配置下发）+ dubhe-llm-proxy 模型数据面（WebFlux，东西向） |
| 流量模式 | `mcp` / `sse` / `sse_cancel` / `auth` 四模式单插件 + 三组直通路由（`/oauth` `/.well-known` `/portal`） |
| 测试基线 | 数据面 **149/149**（Lua 纯逻辑，本地可直接跑）· 控制面 **153/153**（JUnit5，含并入的 LLM 治理域用例；`-Ddubhehub.etcd.enabled=false` 内存实现可全量本地跑——`MigrationSchemaTest` 需本机 MySQL；etcd 集成路径需 `deploy/docker-compose.yml` 起 etcd，`ConfigPushTest` 竞速问题 2026-12-13 已修复，连续两轮全量全绿）· llm-proxy **88/88**（本地直跑 72 + Redis 集成 16，含信封剥壳 / resolver 无效策略降级用例；Redis 集成需 `LLM_PROXY_TEST_REDIS_PASSWORD`，缺失时跳过而非假通过） |
| 生产路由 | `register_prod_routes.sh` 路由组 R20–R31（含用户中心 R27–R30、模型调用 R31），零 mock |

## 目录

| 章节 | 内容 |
|---|---|
| [§1 功能定位](#sec-positioning) | 要解决的三个问题 · 平台全景位置 · 本仓组成与仓库结构 |
| [§2 设计特性](#sec-features) | 控制面/数据面分离 · 单插件四模式 · 身份契约 · Scope 权限 · 凭证即焚 · 流量治理 · 审计哈希链 · LLM 网关域 |
| [§3 流程细节](#sec-flows-detail) | 问诊总时序 · 路由分发 · 工具调用链 · 模型调用链 · 策略热加载 |
| [§4 数据面与控制面详解](#sec-components) | Lua 插件链 · llm-proxy · 控制面五大域 · scope 词表 · 错误码 |
| [§5 注意点](#sec-cautions) | 勿改回的写法 · 部署运维 · 安全语义 · 跨应用契约 |
| [§6 对接方式](#sec-integration) | 四类接入方 · 路由对照 · 调用示例 · 接入自检清单 |
| [§7 启动方式](#sec-startup) | 前置依赖 · 启动五步 · 全系统顺序 · 验证与测试 |
| [§8 不足与演进方向](#sec-roadmap) | 已知限制 · 近期待办 · P2/P3 规划 · 交付进度 |
| §9 相关文档 | 文档地图 |

---

<a id="sec-positioning"></a>

## 1. 功能定位

### 1.1 一句话定位与要解决的问题

> **DubheHub** = 医疗问诊中台的**唯一流量入口**：四类流量模式一套插件链收口
> （验签 / 行级权限 / 限流熔断 / 凭证即焚 / 审计哈希链）；控制面提供能力集市、
> 凭证托管、策略热下发与计量账本，并承接**大模型网关**治理域（模型路由 / 候选链 / 价目 / 用量）。

平台把三个问题收口到本网关：

| # | 问题 | 网关的解法 |
|---|---|---|
| 1 | **流量散、多套鉴权** | 唯一流量入口：`mcp` / `sse` / `sse_cancel` / `auth` 四种流量模式一套插件链收口，前端只认网关一个地址（CORS 收敛到网关） |
| 2 | **身份双轨、权限靠调用方自证** | user-center 成为唯一 OpenID Provider（RS256/JWKS），网关只持公钥验签；数据行级权限靠 **OBO 委托 + scope 契约**，判定点在网关与下游引擎，**不由调用方自证** |
| 3 | **模型调用裸奔、指标散落** | 模型调用收口为独立数据面 `dubhe-llm-proxy`（OpenAI 兼容，治理按 `model_code` 维度）；指标与事件收口为独立观测平台 veritas（本仓只负责埋点产出） |

### 1.2 平台全景（本网关在九应用中的位置）

```mermaid
flowchart LR
    subgraph FE["① 接入层（前端）"]
        CH["Chatte :6173<br/>(问诊前端 · OIDC RP)"]
        ST["Station :6174<br/>(门户 + 管理台)"]
    end
    subgraph GWX["② 流量面（本仓）"]
        GW["DubheHub · APISIX :6080<br/>(唯一流量入口 · agent-gateway 插件链)"]
        CP["控制面 :6090<br/>(集市 / 权限 / 凭证 / 审计 / llm 治理)"]
        LP["dubhe-llm-proxy :6091<br/>(OpenAI 兼容代理 · 东西向)"]
    end
    subgraph BIZ["③ 业务面"]
        YB["YiBot :6500<br/>(多 Agent 问诊编排)"]
        UC["user-center :6200<br/>(唯一 OP/AS · RS256/JWKS)"]
        MS["mcp-servers :6400<br/>(MCP 工具薄层)"]
        RAG["HolaRAG :6300<br/>(RAG 引擎)"]
    end
    VT["⑤ 观测面 veritas :6210<br/>(旁路 Pull /metrics · 不阻断业务)"]
    CH -->|"Bearer 用户 access (RS256)"| GW
    ST -->|"Bearer 用户 access (RS256)"| GW
    YB -->|"agent-token + OBO 用户令牌"| GW
    YB -->|"/v1/chat/completions 直调"| LP
    GW -->|"auth / sse"| YB
    GW -->|"直通 /oauth/* /portal/*"| UC
    GW -->|"mcp · Nacos discovery"| MS
    GW -->|"auth + 共享凭证 (R26)"| RAG
    GW -->|"R31 /llm/v1/*"| LP
    MS -->|"X-User-* 身份头透传"| RAG
    CP -.->|"agent 策略 etcd 下发"| GW
    CP -.->|"llm 策略 etcd 下发"| LP
    VT -.->|"30s 抓取 /metrics"| GW
```

> 图例（下同）：实线 = 同步调用；虚线 = 配置下发 / 异步旁路。
> 三条读图铁律：① **入口唯一**——前端业务流量与 OIDC 协议流量全部经网关；
> ② **工具必经网关**——YiBot 调 MCP 工具不直连 mcp-servers，必须经 `/agent/v1/mcp/*`；
> ③ **模型调用走东西向**——YiBot 直连 llm-proxy :6091（不经 APISIX 插件链），R31 另提供「用户令牌经网关」的南北向形态。

### 1.3 本仓组成（四端拓扑与端口）

| 组件 | 端口 | 技术 | 角色 |
|---|---|---|---|
| **APISIX 数据面** | `:6080`（宿主 → 容器 `6180`） | APISIX 3.19 + 自研 Lua 插件链（`gateway-plugins/src`） | 唯一流量入口；四模式收口验签 / 权限 / 治理 / 凭证 / 审计 |
| **Admin API** | `:6082`（宿主 → 容器 `6182`） | APISIX admin | 路由注册（`register_prod_routes.sh` 经此写 etcd）；**仅开发 / e2e，生产须收敛** |
| **统一控制面** | `:6090` | Java 17 + SpringBoot 3.3 + MyBatis + Flyway + jetcd | agent 域 + llm 治理域（包路径分界 `com.dubhehub.agentgateway.{*,llm.*}`）；内网：IP 白名单 + `X-Internal-Token` 双校验 |
| **模型数据面** | `:6091` | Java 17 + SpringBoot WebFlux | OpenAI 兼容代理（东西向）；模型路由 / 兜底 / 熔断 / 限流 / 计量 |
| etcd | `:12379`（宿主 → 容器 `2379`） | bitnami/etcd 3.5.16 | 策略热加载（agent 策略 + llm 策略）；须 `ETCD_ENABLE_V2=true` + revision 自动压缩（watch 回放防 gRPC 超限） |
| MySQL | `:3306`（库 `dubhe_hub`） | Flyway V1–V4（V4 起含 LLM 表） | 控制面权威存储（集市 / 策略 / 凭证密文 / 审计 / 用量账本） |
| Redis | `:6379` | — | 限流共享计数（fail-open）/ 熔断共享态 / llm-proxy store 后端 |

### 1.4 仓库结构

```
DubheHub/
├── dubhe-agent-gateway/    # 统一控制面（Java · agent 域 + llm 治理域 · :6090）
├── dubhe-llm-proxy/        # 模型调用数据面（Java WebFlux · :6091）
├── gateway-plugins/        # APISIX Lua 插件（src/ 17 个模块 + tests/ 149 测， busted/lua 均可跑）
├── contracts/              # 跨应用契约（agent-token / policy / llm-policy JSON，两侧测试各自断言）
├── deploy/                 # docker-compose（etcd + APISIX）· apisix 配置 · 路由/资源注册脚本 · e2e 脚本 · sse mock
├── openspec/               # 变更管理（提案 / 规格 / 归档）
├── docs/                   # 万能医疗.md（平台总览 · 同步副本）· Agent网关方案.md（本网关设计全文）
└── pom.xml                 # 聚合父 POM（模块版本收口：jetcd / mybatis；阿里云仓库优先）
```

---

<a id="sec-features"></a>

## 2. 设计特性

### 2.1 核心架构：控制面 / 数据面分离

**管控变更只写 etcd 热加载（流量零重启）**；数据面到控制面的同步调用（L2 裁决 / 凭证解密）仅在必要路径且有 fail-safe 兜底。**两个数据面并列**——南北向业务流量走 APISIX 插件链，东西向模型流量走 dubhe-llm-proxy，彼此不通信，唯一共同上游是控制面：

```mermaid
flowchart TB
    subgraph DF["数据面 ①：APISIX :6080（南北向业务流量 · Lua 插件链）"]
        direction LR
        L1["apisix_agent_gateway.lua<br/>编排核心：四模式分发 + 审计 + 凭证即焚 + 身份头注入"]
        L2["jwt_scope_auth / rsa_verify<br/>HS256 服务身份 / RS256 用户身份"]
        L3["scope_authz / credential_inject<br/>L1/L2 裁决 · 凭证注入即焚"]
        L4["ratelimit / circuit_breaker / retry<br/>限流 · 熔断 · 重试治理"]
        L5["prompt_guard / payload_validate / mask<br/>风控 · 报文校验 · 脱敏"]
        L6["sse_governance / obs_trace / policy_cache"]
    end
    subgraph DF2["数据面 ②：dubhe-llm-proxy :6091（东西向模型流量 · Java WebFlux）"]
        M1["路由 model_code → 候选链"]
        M2["故障兜底：分类 / 重试 / 候选切换"]
        M3["熔断三态（Redis 共享态）· RPM/TPM 限流"]
        M4["凭证实时取用（零缓存）· token 计量上报"]
    end
    subgraph CP["控制面 :6090（内网 IP 白名单 + X-Internal-Token）"]
        C1["agent 域：registry 集市 · authz L2 裁决<br/>vault 凭证信封 · audit 哈希链 · flow 规则"]
        C2["llm 治理域：模型注册表 + 候选链<br/>价目版本化 · 用量账本（request_id 幂等）"]
        C3["EtcdConfigStore · GatewayConfigSync<br/>AgentToken 签发 · Metering 计量接收"]
    end
    ETCD[("etcd :12379")]
    MYSQL[("MySQL dubhe_hub · Flyway V1-V4")]
    REDIS[("Redis :6379")]
    DF -.->|"watch /apisix/agent_gateway/policy/{mcpId}"| ETCD
    DF2 -.->|"watch /dubhehub/llm_gateway/policy/{modelCode}"| ETCD
    CP -->|"策略 CAS 发布（mod_revision 防旧覆新）"| ETCD
    CP --> MYSQL
    DF2 -->|"/internal/credential/get · /internal/llm/usage/report"| CP
    DF -.-> REDIS
    DF2 -.-> REDIS
```

**为什么模型调用不进 APISIX 插件链**：OpenAI 协议解析、`usage` 提取、动态上游与动态密钥属应用层能力，塞进 Lua/ngx 是错配，且会把南北向网关与东西向厂商流量耦合——故 llm-proxy 与 APISIX 并列、实现独立、治理口径对齐（见 §2.8）。

### 2.2 单插件四模式（治理口径不分裂）

一套 `agent-gateway.lua` 按路由配置的 `mode` 分发，避免每类流量各写一套插件导致治理口径分裂。四模式 + 三组直通覆盖全部业务形态：

| 模式 | 路由（生产） | 插件链行为 | 上游 |
|---|---|---|---|
| **mcp** | R20 `/agent/v1/mcp/yibot-tools*` | 验签 → JSON-RPC 校验 → 限流（Redis）→ 熔断 → **Scope 权限 L1 本地 / L2 在线** → 凭证信封解密注入（即焚）→ Nacos discovery 转发 → 响应兜底脱敏 → 审计 | mcp-servers |
| **sse** | R21 `/agent/v1/chat/completions` | 验签 → 用户维度并发上限 → 建流（心跳 `: keepalive` / idle 按最后 chunk 计 / 总超时）→ chunk **零改写透传** → 脏分片过滤 | YiBot OpenAI 端点 |
| **sse_cancel** | R22 `/agent/v1/chat/cancel` | 幂等取消：TCP 断连感知 + cancel API 共享取消通道，上游仅收到一次有效取消，`stream.terminated` 标准化收尾 | YiBot cancel |
| **auth** | R25 `/user/*` `/chat/*` | **RS256/JWKS 验签（用户中心签发）** → 取已验签载荷 sub/exp/scopes → Redis 用户维度限流 → **剥离外部伪造 `X-User-Id` → 注入网关身份头**（X-User-Id / X-User-Scopes）→ 透传 | YiBot 业务路由 |
| **auth** | R30 `/admin/*` | 同上（RS256/JWKS 验签）+ admin scope 判定在用户中心侧（方法级 `@PreAuthorize`） | **user-center 管理面** |
| **auth** | R26 `/rag/api/*` | 同上（auth 模式）+ **注入共享凭证**（`cred-rag-engine-001` → `X-MCP-Token`）+ `proxy-rewrite` 去前缀 | **HolaRAG（RAG 引擎）** |
| **auth** | R31 `/llm/v1/chat/completions` | 同上（auth 模式）→ 注入 `X-User-Id`（先剥后注，计量主体不可伪造）+ `X-Internal-Token` → 去掉 `/llm` 前缀转发；**用户维度限流在网关侧，模型维度限流/熔断在 llm-proxy 侧（按 model_code），两者互不替代** | **dubhe-llm-proxy** |

直通路由（R27 `/oauth/*`、R28 `/.well-known/*`、R29 `/portal/*`）：免鉴权 + IP 限流（60/分）→ **user-center**（身份域已迁出：原 `/user/login`、`/user/token/refresh` 路由 R23/R24 下线）。

### 2.3 统一身份契约（一份令牌全链路）

**用户令牌与 agent-token 分属两个签发权威**（不合并、不混用算法）：

| 令牌 | 签发方 | 算法 / 密钥 | claims | 用途 |
|---|---|---|---|---|
| 用户 access | **user-center**（`/oauth/token`） | **RS256 / JWKS 公钥**（网关只持公钥） | `sub` + `scopes` + uid/mobile/role/name/type/jti/exp（30min） | 前端 → 网关全部路由；refresh 经用户中心续期（不经网关） |
| agent-token | 控制面 `/internal/agent/token` | HS256 / 密钥 K（三处同源：网关 `jwt_secret` / 控制面 `AGENT_GW_JWT_SECRET` / YiBot `JWT_SECRET`） | `sub=agentId` + `scopes` + exp | YiBot 后端 → 网关 MCP 路由（服务身份） |

- **agent-token 的 scopes 先登记后签发**：签发端点只授予该 agent 已被显式登记的 scope（`POST /internal/agent/scopes`，`agent-gateway.token.scope-allowlist-enabled=true` fail-safe 默认开），未登记即拒绝签发——「给某 Agent 知识库写权限」是一次**可登记、可撤销、可审计**的动作，而不是请求体里随手写的字符串。
- **OBO 行级数据权限**：网关将用户 access 原样透传 YiBot → YiBot 调 MCP 时放入 `X-On-Behalf-Of` → 网关同密钥验签，数据权限以**用户 scopes** 为准（用户 A 的 `rights:A:read` 经 OBO 调 `get_right_list(userId=B)` → 403 `AUTHZ_SCOPE_MISS`）。
- **吊销即时性分工**：网关无状态验签不查黑名单（设计如此）→ YiBot 复核层（jti 黑名单 + DB 禁用）在采纳网关身份头时仍执行，登出/封号即时生效；网关侧最长残留一个 access TTL（30min）。

### 2.4 Scope 行级权限：L1 本地 / L2 在线

期望 scope **由网关从工具注册元数据构造**（owner_param 顶层替换），不由调用方声明——被注入操纵的 Agent 伪造资源 ID 无效。风险等级决定判定路径（`t_mcp_tool.risk_level`）：

```mermaid
flowchart TD
    A["工具调用请求进入网关 mcp 模式"] --> B["取工具注册元数据<br/>scope 模板 + owner_param"]
    B --> C["从请求参数构造「期望 scope」<br/>owner_param 顶层替换（如 userId → rights:{userId}:read）"]
    C --> D{"风险等级 risk_level"}
    D -->|"1 = L1"| E["本地匹配三段通配<br/>(scope_authz.lua)"]
    D -->|"2 = L2 高危写"| F["POST /internal/authz/check<br/>(控制面在线裁决)"]
    F --> G{"控制面可达?"}
    G -->|"否"| H["fail-safe：拒绝放行<br/>403 AUTHZ_UNAVAILABLE"]
    G -->|"是"| I{"裁决结果"}
    I -->|允许| J
    I -->|拒绝| K["403 AUTHZ_L2_DENIED"]
    E --> J{"scope 命中?"}
    J -->|是| L["放行 → 凭证注入 → 转发"]
    J -->|否| M["403 AUTHZ_SCOPE_MISS"]
```

### 2.5 凭证即焚（KMS 信封加密）

共享凭证（MCP 服务令牌 / RAG 引擎令牌 / 厂商 API key）全生命周期**不落明文**：

- 控制面 vault 域以 **KMS data key 信封加密**入库（`t_credential` 密文），data key 仅内存持有；
- 数据面经 `cred_id` 从控制面 `/internal/credential/get` **调用瞬间解密**（信封解密收敛控制面单点）、注入后**即焚**——内存零残留、日志与审计只留指纹；
- llm-proxy 侧同样**零缓存**：每次模型调用经 `/internal/credential/get` 实时取用，换来代理侧零明文残留 + 审计解密点唯一；
- 支持双版本轮换 / 吊销；mcp-servers 侧 fail-safe：`mcp.gateway-auth.enabled=true` 且 token 未配置 → 拒绝全部调用（防误配裸奔）。

### 2.6 流量治理（限流 / 熔断 / 重试）

- **多维限流**（Redis 令牌桶/计数）：路由级（`rate_limit` 输入校验 300/min）+ 用户级（按身份头）+ Agent 服务维度（`agent-yibot` 300/min，防单 Agent 刷爆配额）+ **模型 RPM/TPM 维度**（llm-proxy 按 model_code）；Redis 不可用 fail-open（限流是风险缓释，不是硬安全边界）；
- **熔断**：mcp 模式网关侧按 upstream 健康度三态开断（CPA → HALF_OPEN 探测 → OPEN 503 `GW_CIRCUIT_OPEN`）+ 自动恢复；llm-proxy 侧按「模型 × 厂商」三态熔断，共享态在 Redis；
- **重试**：网关侧**幂等白名单**才重试（`forward_event`；`diagnose` 等写操作禁重试）；llm-proxy 侧 token 级已消费不重试、客户端断流不重试；
- **SSE 专项**：建流前用户级并发闸 + 数据源建流后 chunk 心跳维持 + idle 判定按**最后 chunk 时间** + 总超时 + 脏分片过滤（补齐 `chunk[:done]:[SSE_DONE]` 合法帧）。

### 2.7 审计哈希链（可验证完整性）

`t_audit` 表 `hash = SHA256(前条 hash || 本条 JSON)`，`prev` 指针成链；`RecordTimeEmbeddingTool` 可选采样（每 1 万条）算链外 Merkle 调和树根，对账 O(1) 链式验证——每笔调用**谁（主体）· 何时· 何路由（URL/方法）· 成败（status）· 多少量（token 数）**，风险越高的动作日志越厚（scope 级逐条 → 工具粒度 → 用户会话粒度）。

### 2.8 LLM 网关域（控制面 + llm-proxy 分工）

| 职责 | 归属 | 要点 |
|---|---|---|
| 模型注册表 | 控制面 llm 域 | 统一 `model_code`（业务语义名）→ provider / upstream model / 端点 / 凭证 `cred_id` |
| 候选链与容灾 | 控制面（`llm-policy.json` 下发） | 每 model_code 有序候选链 + 厂商级熔断/限流参数 |
| 策略热下发 | 控制面 → etcd `/dubhehub/llm_gateway/policy/{modelCode}` | llm-proxy watch 毫秒级生效 + 30s 本地 TTL 全量兜底（防 watch 丢事件最终一致） |
| 凭证托管 | 控制面 vault（信封加密） | llm-proxy 每次调用实时取用（零缓存，超时 3s fail-safe 兜底候选） |
| 路由 / 重试 / 切换 | llm-proxy | model_code → 候选链顺序试；故障分类决定重试策略；token 已消费不重试 |
| 用量账本 | 控制面 `t_llm_usage`（计量域接收） | llm-proxy 异步上报（**失败不阻断主流程**，request_id 幂等防双计），`vLLM/SiliconFlow` 侧 0 输入 token 用 22.8 经验系数估算 |
| 价目 | 控制面（版本化） | 模型价目按版本生效，供成本核算 |
| 代理形态 | llm-proxy `:6091` | OpenAI 兼容（`/v1/chat/completions`）——接入方只需改 base_url，model 字段可填任务语义别名（转发前由 llm-proxy 改写为当前候选 upstream_model，契约 v2 第三例外） |
| 任务分级路由 | llm-proxy + 控制面注册表 | 轻决策任务用小模型档别名、深度推理用大模型档别名；model 同值时字节零接触（存量直写厂商模型名的调用零影响） |

调用侧两条路径并存：**东西向**（YiBot 直调 `:6091`，东西向内部信任 `X-Internal-Token` 校验 `X-User-Id`）与**南北向**（R31 `/llm/v1/chat/completions`，用户令牌验签后由网关注入计量主体，见 §2.2）。

**任务语义别名约定**（add-llm-task-model-routing）：model 字段填任务语义别名而非厂商模型名——轻决策任务（意图识别 / 工具选择）用小模型档别名 `intent-lite`（flash 级，跨厂商容灾）；深度推理 / 临床结论用大模型档别名 `med-reasoning`（max 级，`fallback_allowed=false` 防静默降级）。数据面转发前把顶层 `model` 改写为**当前候选**的 `upstream_model`（跨厂商切换后各家收各家名；同值时字节零接触，存量调用零影响）。种子注册：`sh deploy/register_llm_task_models.sh`（SKU 为示例，按运营决策替换）；别名集是运营约定，可按任务粒度扩展——**换供应商 / 换档位 = 控制面改候选链，业务代码零改动**。**生产形态启动**：`LLM_PROXY_STORE_BACKEND=redis`（激活 etcd 策略源 + watch + Redis 共享态；默认 `memory` 无治理路径）。上线顺序、验证与回滚命令见 `deploy/llm_task_models_rollout.md`（端到端彩排实测版）。YiBot 接入（另一仓库）：调用点 OpenAI 客户端 model 字段换成对应别名即可。

### 2.9 关键设计决策速览

| # | 决策 | 理由 |
|---|---|---|
| 1 | 验签本地化（网关无状态验签） | 每请求零 RTT，吊销交给上游业务层 + 短 TTL |
| 2 | 网关只持 **JWKS 公钥**（RS256），不写死密钥 | 密钥轮换、多签发方、密钥不落网关 |
| 3 | scope 权限期望由网关从工具元数据构造 | 消除调用方自证权限，注入操纵无效 |
| 4 | 限流放 Redis 共享计数 | 多 APISIX 实例扩展 + fail-open 简化运维 |
| 5 | 凭证即焚（不缓存） | 解密点唯一、内存零残留；审计调用量（指纹）清晰 |
| 6 | etcd 热下发（watch） | 管控操作零重启生效；30s TTL 兜底 watch 丢事件 |
| 7 | 直通路由（`/oauth` `/portal` 等） | OIDC 协议端点/静态门户不适配 JWT/工具语义，仅 IP 限流 + 上游 TLS |
| 8 | SSE 用短轮询模拟 + 心跳语义对齐 | 与上游 YiBot SSE 细节解耦，避免网关理解流内容 |
| 9 | 熔断恢复探测 + 熔断期 fail-safe | Open 503 / Half-Open 探测，避免打挂未恢复的上游 |
| 10 | 审计哈希链 | 防篡改 + Merkle 采样调和，可验证完整性 |
| 11 | LLM 策略与网关策略**两份 etcd 键**（前缀分界 `/apisix/` vs `/dubhehub/`） | 消费方不同（Lua watch vs jetcd watch），演进节奏独立 |
| 12 | llm-proxy 与 APISIX 并列而非串联 | OpenAI 协议解析属应用层；厂商重试语义与南北向网关治理解耦 |
| 13 | 合并进统一控制面（agent 域 + llm 域包路径分界） | 复用 vault/etcd/审计/计量基建，暂不拆服务；拆分路径已在设计上预留 |

---

<a id="sec-flows-detail"></a>

## 3. 流程细节（端到端链路）

### 3.1 一次问诊的完整旅程（总时序）

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户浏览器
    participant F as Chatte :6173
    participant G as APISIX :6080（插件链）
    participant UC as user-center :6200
    participant Y as YiBot :6500
    participant LP as llm-proxy :6091
    participant M as mcp-servers :6400
    participant R as HolaRAG :6300

    Note over U,UC: 阶段 A：登录（OIDC 授权码 + PKCE，经网关直通 R27/R29）
    U->>G: GET /oauth/authorize?client_id=chatte&code_challenge=…&state=…
    G->>UC: 直通（免鉴权 + IP 限流）
    UC-->>U: 302 → /callback?code=…&state=…
    F->>G: POST /oauth/token（code + code_verifier，公共客户端免密钥）
    G->>UC: 直通
    UC-->>F: access(RS256, 30min) + refresh(7d) + id_token

    Note over U,Y: 阶段 B：问诊（SSE 流式，R21）
    U->>F: 「我头疼三天了」
    F->>G: POST /agent/v1/chat/completions（Bearer 用户 access）
    G->>G: RS256/JWKS 验签 → 用户并发闸 → 剥伪造 X-User-* → SSE 治理开闸
    G->>Y: Authorization 原样透传
    loop 节点执行（LLM 决策与工具调用交替）
        Y->>LP: POST /v1/chat/completions（model = model_code）
        LP-->>Y: 原样返回（content / tool_calls / usage）
        opt 需要工具（R20：agent-token + OBO）
            Y->>G: POST /agent/v1/mcp/yibot-tools（Bearer agent-token + X-On-Behalf-Of: 用户 access）
            G->>G: HS256 验签 → OBO 复核 → Scope L1/L2 → 凭证即焚注入 → 限流熔断 → 审计哈希链
            G->>M: Nacos discovery 选实例（X-User-Id / X-User-Scopes / X-MCP-Token）
            opt 检索类工具
                M->>R: POST /api/v1/retrieve（身份头透传 + 共享凭证）
                R-->>M: chunks（双路召回 + RRF 融合）
            end
            M-->>G: JSON-RPC result / 标准化错误码
            G-->>Y: result
        end
    end
    Y-->>G: chat.completion.chunk 帧（节点级增量）
    G-->>F: SSE chunk 零改写透传（心跳 : keepalive / idle / 总超时 / 双通道取消）
    F-->>U: 渲染呈现

    Note over LP,G: 旁路：token 计量（异步上报控制面 /internal/llm/usage/report，失败不阻断）
```

### 3.2 流量模式路由分发（R20–R31 总览）

```mermaid
flowchart TD
    REQ["请求 :6080"] --> MATCH{"路由匹配"}
    MATCH -->|"R27 /oauth/*<br/>R28 /.well-known/*<br/>R29 /portal/*"| PASS["直通：免鉴权 + IP 限流 60/分"]
    PASS --> UC["user-center :6200"]
    MATCH -->|"R20 /agent/v1/mcp/*"| MCP["mcp 模式"]
    MATCH -->|"R21 /agent/v1/chat/completions"| SSE["sse 模式"]
    MATCH -->|"R22 /agent/v1/chat/cancel"| CAN["sse_cancel 模式"]
    MATCH -->|"R25 /user/* /chat/*<br/>R26 /rag/api/*<br/>R30 /admin/*<br/>R31 /llm/v1/*"| AUTH["auth 模式"]
    MCP --> CHAIN["插件链编排<br/>(agent-gateway.lua)"]
    SSE --> CHAIN
    CAN --> CHAIN
    AUTH --> CHAIN
    CHAIN --> VERIFY{"身份验证"}
    VERIFY -->|"mcp: HS256 agent-token + 可选 OBO"| AUTHZ
    VERIFY -->|"sse/auth: RS256/JWKS 用户令牌"| AUTHZ
    VERIFY -->|"验签失败"| E401["401 AUTH_INVALID_TOKEN"]
    AUTHZ{"治理链<br/>JSON-RPC 校验 · 限流 · 熔断"} --> DENY{"scope L1/L2"}
    DENY -->|拒绝| E403["403 AUTHZ_SCOPE_MISS / AUTHZ_L2_DENIED"]
    AUTHZ -->|超限/熔断| E429["429 GW_RATE_LIMITED / 503 GW_CIRCUIT_OPEN"]
    DENY -->|放行| CRED["凭证即焚注入（共享凭证）"]
    CRED --> ROUTE{"按路由转发"}
    ROUTE -->|"R20"| MS["mcp-servers（Nacos discovery）"]
    ROUTE -->|"R21/R22"| YB["YiBot :6500"]
    ROUTE -->|"R25"| YB
    ROUTE -->|"R26 去前缀 + X-MCP-Token"| RAG["HolaRAG :6300"]
    ROUTE -->|"R30"| UC2["user-center 管理面"]
    ROUTE -->|"R31 去 /llm 前缀 + X-User-Id"| LP["llm-proxy :6091"]
```

### 3.3 MCP 工具调用链（agent-token + OBO 行级权限）

YiBot 调工具**必须经网关**（不直连 mcp-servers）——权限判定与凭证注入都发生在网关：

```mermaid
sequenceDiagram
    autonumber
    participant Y as YiBot（持有 access + agent-token）
    participant G as 网关 mcp 模式（插件链）
    participant ET as etcd 策略缓存
    participant CP as 控制面 :6090
    participant N as Nacos
    participant M as mcp-servers
    participant R as HolaRAG

    Y->>G: POST /agent/v1/mcp/yibot-tools<br/>Bearer agent-token（HS256）<br/>X-On-Behalf-Of: 用户 access<br/>JSON-RPC: diagnose(symptoms, userId)
    G->>G: jwt_scope_auth 验签 agent-token（本地，无 RTT）
    G->>G: OBO 验签用户 access → 合并判定身份
    G->>ET: scope_authz 取本地策略缓存（watch 热更新）
    Note over G: 期望 scope 由网关从工具元数据构造：<br/>diagnose → chat:{userId}:write（owner_param 替换）
    alt risk_level = 1（L1 本地）
        G->>G: 三段通配匹配 token scopes
    else risk_level = 2（L2 高危写）
        G->>CP: POST /internal/authz/check（在线裁决）
        CP-->>G: 允许 / 拒绝（不可达 → fail-safe 拒绝）
    end
    G->>CP: POST /internal/credential/get（cred_id → 信封解密）
    CP-->>G: MCP 服务令牌（明文，即焚用）
    G->>G: 限流（Redis 用户/Agent 维度）→ 熔断判定 → 审计落哈希链
    G->>N: 服务发现选实例（mcp-servers）
    N-->>G: 实例列表
    G->>M: JSON-RPC 转发<br/>X-User-Id / X-User-Scopes / X-MCP-Token
    opt 检索类工具（双路召回）
        M->>R: POST /api/v1/retrieve（身份头透传）
        R-->>M: chunks（双路召回 + RRF 融合）
    end
    M-->>G: JSON-RPC result
    G-->>Y: result（零改写） + 审计收尾（token 数）
```

### 3.4 模型调用链（dubhe-llm-proxy 治理）

YiBot 以 `model_code` 调用（OpenAI 兼容，直连 `:6091` 东西向；前端/带用户令牌的调用方可走 R31 网关路径）：

```mermaid
sequenceDiagram
    autonumber
    participant Y as YiBot / 调用方
    participant LP as dubhe-llm-proxy :6091
    participant ET as etcd
    participant CP as 控制面 :6090
    participant V as 厂商上游 vLLM/SiliconFlow

    Y->>LP: POST /v1/chat/completions<br/>model = model_code（X-User-Id 计量主体）
    LP->>ET: watch 拿 model_code 策略（30s 本地 TTL 兜底）
    Note over LP: 候选链：[primary, fallback…]（厂商 × 端点 × 凭证 cred_id）
    LP->>CP: POST /internal/credential/get（每次实时取，零缓存）
    CP-->>LP: 厂商 API key（信封解密，即焚）
    LP->>LP: RPM/TPM 限流（Redis）→ 熔断三态判定（模型×厂商）
    loop 候选链顺序（故障兜底）
        LP->>V: OpenAI 兼容请求（流式）
        alt 成功
            V-->>LP: chunk 流 + usage（结束帧）
        else 失败（分类：限流 / 超时 / 厂商 5xx）
            LP->>LP: 按 chunk 起点判断重试安全<br/>（已消费 token 不重试 / 客户端断流不重试）→ 切下一候选
        end
    end
    V-->>LP: 0-usage 时经验系数 22.8 估算
    LP-->>Y: 原样透传 chunk（零改写协议形态）
    LP--)CP: 异步上报 /internal/llm/usage/report<br/>（request_id 幂等，失败不阻断主流程）
    Note over CP: t_llm_usage 账本（token × model_code × 用户 × request_id）
```

### 3.5 策略下发与热加载（管控零重启生效）

```mermaid
flowchart LR
    OPS["管理员/注册脚本"] -->|"HTTP /internal/*<br/>IP 白名单 + X-Internal-Token"| CP["控制面 :6090"]
    CP -->|"① MySQL 权威落库<br/>（Flyway V1-V4）"| MY[("MySQL")]
    CP -->|"② etcd CAS 发布<br/>(mod_revision 防旧覆新)"| ET[("etcd :12379")]
    ET -->|"③ watch 推送"| LUA["policy_cache.lua<br/>(网关本地缓存)"]
    ET -->|"③ jetcd watch"| JCP["llm-proxy 策略缓存<br/>(30s TTL 全量兜底)"]
    LUA -->|"毫秒级生效<br/>(watch 正常时)"| GW["APISIX 流量路径"]
    JCP --> GW2["llm-proxy 流量路径"]
```

> 关键兜底：watch 丢事件时由**定期全量拉取 + TTL（网关侧 / llm 侧 30s）**保证最终一致；故策略 TTL 不宜配长——正常路径毫秒级，异常路径最迟 30s。

---

<a id="sec-components"></a>

## 4. 数据面与控制面详解

### 4.1 数据面 ①：APISIX Lua 插件链（`gateway-plugins/`）

| 模块 | 职责（单一） |
|---|---|
| `apisix_agent_gateway.lua` | 编排核心：四模式分发 + 请求/响应阶段统一收尾（审计、脱敏、凭证清理） |
| `jwt_scope_auth.lua` | HS256 agent-token 验签（含 OBO 复核）；无状态，无 RTT |
| `rsa_verify.lua` | RS256/JWKS 用户令牌验签（auth 模式；JWKS 自动刷新缓存） |
| `scope_authz.lua` | L1 三段通配（`res:uid:action`）+ owner_param 顶层替换 |
| `credential_inject.lua` | 凭证即焚注入（共享凭证、超时 fail-safe 拒绝） |
| `ratelimit.lua` / `circuit_breaker.lua` / `retry.lua` | Redis 多维限流 / 三态熔断 / 幂等白名单重试 |
| `prompt_guard.lua` / `payload_validate.lua` / `mask.lua` | 敏感词风控 / JSON-RPC 报文校验 / 响应兜底脱敏 |
| `sse_governance.lua` | SSE 心跳 / idle / 总超时 / 脏分片过滤 / 双通道取消 |
| `obs_trace.lua` / `policy_cache.lua` | 指标埋点（veritas 消费）+ 策略本地缓存（etcd watch） |

> **零单点**：所有治理组件都配 fail-safe / fallback（无 token 可用时拒绝 fail-safe，而非跳过校验），单组件故障**降级不宕机**。

### 4.2 数据面 ②：dubhe-llm-proxy（Java WebFlux）

- **纯响应式**（WebFlux + WebClient）：流式零改写透传，非阻塞长连接；
- **三态熔断 + Redis 共享态**（多实例一致）：模型 × 厂商维度；
- **RPM/TPM 限流**：Redis（`ratelimit.lua` 计数脚本复用语义）；
- **零缓存凭证**：每次调用实时取 `/internal/credential/get`（超时 3s，失败切候选兜底）；
- **重试安全判定**：token 级已消费不重试、客户端断流不重试、chunk 起点判定；
- **计量上报**：异步、request_id 幂等、失败不阻断主流程；0-usage 经验系数 22.8 估算。

### 4.3 控制面：`dubhe-agent-gateway`（五大域 + llm 治理域，端口 6090）

| 域（包路径分界） | 端点（`/internal/*`，双校验 IP 白名单 + `X-Internal-Token`） | 职责 |
|---|---|---|
| `registry` 工具集市 | `/internal/tool/register` … | 工具注册（scope 模板 / owner_param / risk_level / 读写语义）+ 服务发现配置；变更触发 GatewayConfigSync 推 etcd |
| `authz` 授权 | `/internal/authz/check` | L2 在线裁决（工具粒度）+ 高危写 RBAC 策略管理 |
| `vault` 凭证 | `/internal/credential/*` | KMS data key 信封加解密、双版本轮换、吊销 |
| `audit` 审计 | 审计接收 | 哈希链 + Merkle 调和树采样 |
| `metering` 计量 | `/internal/llm/usage/report` | 用量账本（request_id 幂等） |
| `flow` 规则 | — | 限流/熔断配置（作为策略一部分下发） |
| `llm.*` 治理域 | `/internal/llm/*` | 模型注册表 / 候选链 / 价目（版本化）——与 agent 域并列、包路径分界 |
| unify-gateway 增量 | `/internal/agent/token`、`/internal/agent/scopes` | agent-token 签发（HS256，先登记后签发）+ Agent scope 授权登记 |
| `EtcdConfigStore` / `GatewayConfigSync` | — | 策略下发（CAS，`mod_revision` 防旧覆新） |

### 4.4 scope 词表（权限格式契约）

| scope | 授予位置 | 说明 |
|---|---|---|
| `chat:{userId}:read/write` | 网关（工具注册的 scope 模板） | 用户读写自己的会话/问诊（`owner_param` 替换） |
| `rights:{userId}:read` | 网关 | 读取用户授权的资料 |
| `chat:internal:read/write` | 网关 | 平台内部数据读写 |
| `mcp:admin` | 网关 | 管理动作（工具注册/凭证注册） |
| `mcp:token` | 网关 | 服务令牌（如 mcp-servers → 网关） |
| `system:admin` / `user:read` / `order:write` | user-center（OIDC claims） | 业务后台权限（管理台方法级 `@PreAuthorize`） |

### 4.5 标准化错误码（JSON-RPC error 码位，`x-error-code` 语义）

| HTTP | 错误码 | 场景 |
|---|---|---|
| 400 | `GW_PAYLOAD_INVALID` / `MCP_INVALID_REQUEST` | JSON-RPC 结构非法 |
| 401 | `AUTH_INVALID_TOKEN` / `AUTH_MISSING` | 令牌缺失/无效/过期（会话 401 → 无感刷新；网关 401 → 登出重登） |
| 403 | `AUTHZ_SCOPE_MISS` / `AUTHZ_L2_DENIED` / `AUTHZ_UNAVAILABLE` | scope 不匹配 / L2 拒绝 / L2 不可达（fail-safe） |
| 404 | `MCP_TOOL_NOT_FOUND` | 工具未注册 |
| 429 | `GW_RATE_LIMITED` | 限流（User-Agent/UID/IP 多维） |
| 500 | `UPSTREAM_ERROR` | 上游处理失败 |
| 502 | `AUTHZ_L2_UNAVAILABLE` | 下游服务不可达 |
| 503 | `GW_CIRCUIT_OPEN` / `GW_DEGRADED` | 熔断开 / 组件降级（fail-safe 拒绝） |
| 200 | `STREAM_HEARTBEAT` / `STREAM_TERMINATED` | SSE 流治理（心跳/流结束统一语义） |

---

<a id="sec-cautions"></a>

## 5. 注意点（踩坑与红线）

### 5.1 勿改回的写法（实测踩坑，改动前必读）

| # | 写法 | 勿改回原因 |
|---|---|---|
| 1 | Lua 中 `MCP_CONFIG.mode` 每次执行**重新读取**（mcp/沙箱共享同一配置键） | 模块级缓存（`local mode = ...`）会在配置热更新/多路由下读到旧值 |
| 2 | `chunk_index` 判定用**宽松区间匹配**（0/1/2 语义，`0` 起始） | 严格匹配导致部分 chunk 心跳丢失（上游 chunk 索引非严格连续） |
| 3 | SSE 响应阶段判 `phase == "header_filter"` 再读 `ngx.status` | 响应阶段读 status 已被 APISIX 框架复位 |
| 4 | APISIX **`instance_id` 写 `config.yaml`**（挂载**不可 `:ro`**） | 只读挂载时 APISIX 无法写实例标识，admin 路由操作异常 |
| 5 | **etcd `enable-v2: true`**（`ETCD_ENABLE_V2=true`） | bitnami/etcd 3.5.16 默认关 v2；关掉后 APISIX 无法正常 watch/读配置 |
| 6 | **etcd revision 自动压缩**（`--auto-compaction-retention=1h` 等） | watch 回放受 gRPC 单消息上限（默认 4MB）限制，历史过多回放中断 |
| 7 | 熔断恢复探测路径（Half-Open）**保留** | 删掉探测直接恢复会瞬间打死未恢复的上游 |
| 8 | mcp-servers 凭证 **fail-safe 拒绝**（`mcp.gateway-auth.enabled=true` 且 token 未配 → 拒绝全部调用） | 改回「缺凭证跳过校验」= 凭证未配置时系统裸奔 |
| 9 | Hgetall 空结果返回**空表**而非 nil | 返回 nil 后续 `#` 取长度报错（Lua 语义坑） |
| 10 | L2 在线裁决**不可达时 fail-safe 拒绝**（`AUTHZ_UNAVAILABLE`） | 改回「失败放行」= 权限体系整体失效（安全隐患） |
| 11 | 前端**不在 Authorization 头外携带**任何 X-User-* 自定义头 | 网关会剥离重注入——但剥离伪造头是安全前提，勿依赖「上游自己忽略」 |
| 12 | SSE 透传**零改写**（`sse_governance` 只治理不改 chunk 内容） | 任何改写会破坏上游增量协议（content 与 SSE 帧边界） |
| 13 | `require("apisix.core").log` 带 `ngx.errlog` 上下文 | 裸 print 看不到请求上下文，审计无法关联 |
| 14 | **同密钥三处同源**（网关 `jwt_secret` / 控制面 `AGENT_GW_JWT_SECRET` / YiBot `JWT_SECRET`） | HS256 密钥不同源 → agent-token 全线 401（契约测试 `agent_token_contract_test.lua` 断言） |
| 15 | **端口冲突史**：llm-proxy 曾用 :6200 与 user-center 冲突，已定为 **:6091** | 勿改回 6200（平台端口表已固化：docs/万能医疗.md §13.1） |

### 5.2 部署与运维注意

- **控制面是内网面**：`/internal/*` 仅 IP 白名单（默认 `127.0.0.1,::1,172.16.0.0/12`，生产须追加 APISIX 容器网段）+ `X-Internal-Token` 双校验；生产**必须**重新配置强随机的 `internal.access.token` 与 `agent-gateway.jwt.secret`（默认值仅开发）；
- **Admin API（:6082）只用于开发/e2e**：生产应只开放 :6080 并把 admin 收敛（`deploy/apisix/config.yaml` 已只绑 admin）；路由注册走 `register_prod_routes.sh`（`PHASE=add` 幂等注册 / `PHASE=switch` 无损切换；R23/R24 旧登录路由由 R27/R28/R29 替代后移除）；
- **e2e 与生产的差异**：mock 环境用 `deploy/register_routes.sh` + `deploy/sse_mock.py`；e2e 脚本 `deploy/e2e_11_*.sh` 依赖控制面测试侧产物与 mock 上游（sse_mock + authz stub）；生产用 `register_prod_routes.sh`，两者路由编号与语义保持一致；
- **插件改动需重启 APISIX 容器**：APISIX 插件热加载仅限路由配置；Lua 插件代码变更后需 restart 容器生效；**策略（etcd 键）热加载不受影响**；
- **Redis 不可用**：限流 fail-open（放行）、熔断共享态退化本地——属风险缓释降级，监控须有对应告警；
- **MySQL 迁移**：Flyway `V1–V4` 启动自动执行（`agent_gw_flyway_history`），`clean-disabled: true` 防误清库。

### 5.3 安全语义注意（勿误改）

- **吊销即时性 = 分层语义**：网关无状态验签不查黑名单（设计如此，30min access TTL）；即时吊销由 YiBot 复核层（jti 黑名单 + DB 禁用）兜住——**不要**在网关侧加黑名单查询（破坏零 RTT 设计，且属上游职责）；
- **scope 通配方向性**：`rights:{userId}:read` 是 owner 参数化（绑定资源属主），不是字符串前缀匹配；`*` 只出现在配置模板侧，用户令牌中的 scope 按字面解析；
- **OBO 令牌也是网关可验签的**：`X-On-Behalf-Of` 放的是完整用户 access（RS256），网关用同一 JWKS 验签——伪造会被拒（`AUTH_INVALID_TOKEN`）；
- **网关身份头先剥后注**：auth 模式下外部传入的 `X-User-Id` / `X-User-Scopes` 一律剥离，再以验签结果注入——上游**只信网关注入的身份头**；
- **审计哈希链不可跳过**：即焚凭证 + 审计 + 计量三件套是安全闭环，任何「性能优化」跳过审计落链都会破坏可审计性。

### 5.4 跨应用契约（`contracts/`）

本仓存在三处「同一份数据、两个语言栈各自实现」的隐性契约：`agent-token.json`（Java 签发 → Lua 验签）、`policy.json`（Java 下发 → Lua 消费）、`llm-policy.json`（控制面 → llm-proxy）。**契约破裂不会编译失败、不会启动失败，只会在运行时静默降级**（最难发现）。因此：契约文件是唯一事实源，两侧测试加载同份文件断言（`AgentTokenContractTest` / `agent_token_contract_test.lua` 等）；契约变更必须同仓同 PR 并点名受影响应用；消费方容忍未知字段，删改字段属破坏性变更。

---

<a id="sec-integration"></a>

## 6. 对接方式

### 6.1 四类接入方

| 类型 | 接入方 | 接入什么 |
|---|---|---|
| **A. 前端** | Chatte / Station | OIDC 登录（直通路由）+ 业务调用（auth / sse 模式路由，Bearer 用户令牌） |
| **B. 后端业务** | YiBot / 新业务后端 | auth 模式业务路由 + mcp 模式工具路由（agent-token + OBO）+ 东西向模型直调或 R31 |
| **C. 新增 MCP / 工具** | mcp-servers / 新 MCP 服务器 | 注册工具元数据（scope 模板 / owner_param / risk_level）+ 服务令牌托管 |
| **D. LLM 调用方** | YiBot / 任何 OpenAI 客户端 | 东西向直调 `:6091`（`model_code`）或经网关 R31 `/llm/v1/chat/completions`（用户令牌） |

### 6.2 路由与模式对照（生产路由组 R20–R31）

| 路由 | 路径 | 模式 | 上游 | 鉴权方式 |
|---|---|---|---|---|
| R20 | `/agent/v1/mcp/yibot-tools*` | mcp | mcp-servers（Nacos discovery） | agent-token HS256 + OBO + Scope L1/L2 + 凭证即焚 |
| R21 | `/agent/v1/chat/completions` | sse | YiBot | 用户 access RS256 + SSE 治理 |
| R22 | `/agent/v1/chat/cancel` | sse_cancel | YiBot | 同 R21（幂等取消） |
| R25 | `/user/*` `/chat/*` | auth | YiBot | 用户 access RS256 + 身份头注入 |
| R26 | `/rag/api/*` | auth | HolaRAG（去前缀） | 用户 access + 共享凭证 `cred-rag-engine-001` |
| R27 | `/oauth/*` | 直通 | user-center | 免鉴权 + IP 限流（OIDC 协议端点） |
| R28 | `/.well-known/*` | 直通 | user-center | 免鉴权 + IP 限流（JWKS 发现） |
| R29 | `/portal/*` | 直通 | user-center | 免鉴权 + IP 限流（登录门户静态页） |
| R30 | `/admin/*` | auth | user-center 管理面 | 用户 access RS256（方法级 `@PreAuthorize` 在用户中心） |
| R31 | `/llm/v1/chat/completions` | auth | llm-proxy（去 `/llm` 前缀 + X-User-Id/X-Internal-Token 注入） | 用户 access RS256（计量主体可信注入） |
| ~~R23/R24~~ | ~~`/user/login` `/user/token/refresh`~~ | — | — | **已下线**（登录/刷新收口到 user-center 的 R27/R28） |

### 6.3 调用示例（最小可用）

```bash
# A. 前端业务调用（auth 模式，R25）
curl http://127.0.0.1:6080/user/profile \
  -H 'Authorization: Bearer <用户access>'          # RS256/JWKS 验签 → X-User-Id 注入 YiBot

# A. SSE 问诊（sse 模式，R21）
curl -N http://127.0.0.1:6080/agent/v1/chat/completions \
  -H 'Authorization: Bearer <用户access>' -H 'Content-Type: application/json' \
  -d '{"model":"local-vllm","messages":[{"role":"user","content":"我头疼三天了"}],"stream":true}'

# B. MCP 工具调用（mcp 模式，R20 —— 服务身份 + OBO）
curl http://127.0.0.1:6080/agent/v1/mcp/yibot-tools \
  -H 'Authorization: Bearer <agent-token HS256>' \
  -H 'X-On-Behalf-Of: <用户access>' \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call",
       "params":{"name":"get_right_list","arguments":{"userId":"42"}}}'

# B/D. 模型调用（东西向直调 llm-proxy）
curl http://127.0.0.1:6091/v1/chat/completions \
  -H 'X-User-Id: 42' -H 'Content-Type: application/json' \
  -d '{"model":"<model_code>","messages":[...],"stream":true}'

# D. 模型调用（南北向经网关 R31，用户令牌）
curl http://127.0.0.1:6080/llm/v1/chat/completions \
  -H 'Authorization: Bearer <用户access>' -H 'Content-Type: application/json' \
  -d '{"model":"<model_code>","messages":[...],"stream":true}'
```

### 6.4 新增 MCP 工具接入（三步）

1. **注册工具元数据**（控制面）：`POST /internal/tool/register`（scope 模板 / owner_param / read_write_tag / risk_level）→ `GatewayConfigSync` 自动推 etcd，网关策略秒级生效；
2. **托管服务凭证**：`POST /internal/credential/register`（信封加密入库，拿 `cred_id` 填进工具注册）；
3. **登记 agent scope 并签发 agent-token**：`POST /internal/agent/scopes`（显式授权）→ `POST /internal/agent/token`（只发已登记 scope）。
   一键脚本：`deploy/register_yibot_resources.sh`（6 工具 + 凭证 + RBAC + agent-token，末尾回显 token 填入 YiBot `.env` 的 `DUBHEHUB_AGENT_TOKEN`）。

### 6.5 接入自检清单

- [ ] 请求**只打网关 :6080**（前端无 CORS 多地址；工具调用不直连 mcp-servers）；
- [ ] `Authorization: Bearer` 格式正确；401 语义区分（会话过期 → 刷新；令牌无效 → 重登）；
- [ ] agent 调 mcp 路由：agent-token + 需要行级数据时带 `X-On-Behalf-Of`；
- [ ] scope 命中链路：网关取注册元数据构造期望 scope（不是调用方自证）；
- [ ] SSE：心跳超时（默认 15s 无 chunk）按断流处理；`/agent/v1/chat/cancel` 幂等；
- [ ] 限流 429 / 熔断 503 的退避重试（勿硬打）；错误码走 `x-error-code` 判定；
- [ ] 模型调用带正确 `model_code`（控制面注册表为准，非厂商原始名）。

---

<a id="sec-startup"></a>

## 7. 启动方式

### 7.1 前置依赖

| 依赖 | 用途 | 说明 |
|---|---|---|
| Docker | etcd + APISIX（`deploy/docker-compose.yml`） | 宿主端口：APISIX :6080→6180 / admin :6082→6182 / etcd :12379→2379 |
| Java 17 + Maven（`./mvnw`） | 控制面 / llm-proxy | 聚合父 POM 管理版本 |
| Lua 5.4（busted 可选） | 数据面插件测试 | `lua tests/run.lua` 或 `busted tests/` |
| MySQL :3306（库 `dubhe_hub`） | 控制面权威存储 | Flyway 启动自动迁移 V1–V4 |
| Redis :6379 | 限流/熔断共享态 | llm-proxy 集成测试需要 |
| Nacos | mcp 模式服务发现 | 生产部署（本地 mock 可绕过） |

### 7.2 本仓启动（五步）

```bash
# ① 起 etcd + APISIX（注意：config.yaml 挂载不可 :ro；ETCD_ENABLE_V2=true；自动压缩）
cd deploy && docker compose up -d

# ② 等就绪后注册生产路由（幂等；PHASE=switch 用于无损切换路由组）
sh deploy/register_prod_routes.sh

# ③ 启动控制面（etcd 策略下发开启）
AGENT_GW_JWT_SECRET=<K> AGENT_GW_INTERNAL_TOKEN=<强随机> \
AGENT_GW_ETCD_ENABLED=true AGENT_GW_ETCD_ENDPOINTS=http://127.0.0.1:12379 \
./mvnw spring-boot:run -pl dubhe-agent-gateway

# ④ 启动 llm-proxy（策略 watch 开启）
LLM_PROXY_STORE_BACKEND=redis LLM_PROXY_REDIS_PASSWORD=<密码> \
LLM_PROXY_CONTROL_PLANE=http://127.0.0.1:6090 \
LLM_PROXY_CONTROL_PLANE_INTERNAL_TOKEN=<同控制面 internal token> \
LLM_PROXY_ETCD_ENABLED=true \
./mvnw spring-boot:run -pl dubhe-llm-proxy

# ⑤ 一次性资源注册（6 工具元数据 + 凭证托管 + agent-token 签发，回显 token 填 YiBot .env）
CP_URL=http://127.0.0.1:6090 \
INTERNAL_TOKEN=<AGENT_GW_INTERNAL_TOKEN 同值> \
MCP_GATEWAY_TOKEN=<与 mcp-servers 同值> \
sh deploy/register_yibot_resources.sh
```

### 7.3 全系统启动顺序（自底向上，依赖前序就绪）

```mermaid
flowchart TD
    A1["① 基础设施<br/>MySQL :3306 · Redis :6379"] --> B1["② 身份与配置<br/>Nacos · etcd :12379（compose）"]
    B1 --> C1["③ 网关基座<br/>APISIX :6080（compose）+ 注册路由"]
    A1 --> D1["④ 控制面 :6090<br/>（Flyway 迁移 → 资源注册 → 策略下发）"]
    C1 --> D1
    B1 --> E1["⑤ user-center :6200<br/>（OP/AS · JWKS 就绪）"]
    D1 --> F1["⑥ llm-proxy :6091<br/>（watch llm 策略）"]
    E1 --> G1["⑦ 业务面<br/>mcp-servers :6400（注册 Nacos）· HolaRAG :6300"]
    F1 --> H1["⑧ YiBot :6500<br/>（配置 agent-token / DUBHEHUB_*）"]
    G1 --> H1
    H1 --> I1["⑨ 前端 Chatte :6173 / Station :6174"]
    H1 --> J1["⑨ 观测面 veritas :6210（旁路，最后起）"]
```

启动检查要点：**etcd 必须在 APISIX 前就绪**（APISIX 启动即 watch）；**控制面必须在 YiBot 前**（YiBot 启动拉 agent-token 与策略）；**user-center 必须在前端前**（OIDC 发现端点）。

### 7.4 验证（冒烟）

```bash
# 路由表（admin，仅开发）
curl -s http://127.0.0.1:6082/apisix/admin/routes -H 'X-API-KEY: <admin key>' | head

# 网关健康（veritas 抓取的指标端点）
curl http://127.0.0.1:6080/metrics

# e2e（mock 上游 + authz stub，见 deploy/e2e_11_*.sh）
sh deploy/e2e_11_1.sh

# 控制面内网端点（带双校验头）
curl -H 'X-Internal-Token: <token>' http://127.0.0.1:6090/internal/agent/token -X POST -d '{...}'
```

### 7.5 测试运行

```bash
cd gateway-plugins && lua tests/run.lua      # 数据面 149/149（纯逻辑，无依赖）
./mvnw -pl :dubhe-agent-gateway test         # 控制面 147/147（etcd 集成路径需 compose 起 etcd）
./mvnw -pl :dubhe-llm-proxy test             # llm-proxy 69/69（集成 16 需 Redis 密码 + 本机 etcd）
```

---

<a id="sec-roadmap"></a>

## 8. 不足与演进方向

### 8.1 已知不足与限制（诚实清单）

| # | 不足 | 影响 | 缓解 |
|---|---|---|---|
| 1 | **东西向模型调用无网关令牌体系**：YiBot 直调 `:6091` 靠 `X-Internal-Token` + `X-User-Id` 内网信任 | 东西向计量主体可被内网伪造 | R31 已提供南北向用户令牌路径；内网隔离（IP 白名单 + 内部 token）兜底 |
| 2 | **网关不查令牌黑名单**（无状态验签的设计取舍） | 接入方若未实现复核层，登出/封号最长残留一个 access TTL（30min） | YiBot 复核层（jti 黑名单 + DB 禁用）已设计，须各接入方落实 |
| 3 | **限流 Redis 不可用时 fail-open** | 降级期限流失效（熔断共享态也退化为本地） | 属风险缓释语义；监控告警覆盖 Redis 健康 |
| 4 | **L2 在线裁决强依赖控制面可用性**（fail-safe 拒绝） | 控制面故障期间高危写不可用（可用性损失） | 安全优先取舍；控制面恢复即自愈 |
| 5 | **控制面单实例**（etcd/MySQL 有 HA 方案，控制面未做） | 控制面宕机影响 L2/凭证/签发/计量接收（数据面策略缓存仍在，流量不中断） | 数据面已解耦（本地策略缓存 + 即焚凭证路径短依赖）；HA 属 P3 |
| 6 | **Admin API（:6082）生产收敛靠约定** | 误开放即暴露路由管理面 | 收敛属部署规范（config.yaml 只绑 admin 已配置） |
| 7 | **0-usage token 经验系数（22.8）估算** | 用量账本精度有限 | 厂商返回 usage 时以实际值为准 |
| 8 | **scope 词表分两处维护**（网关工具注册 + user-center claims） | 无统一元数据中心，靠文档对齐 | `contracts/` 契约 + 双侧测试断言；统一词表属 P3 |
| 9 | **e2e mock 环境与生产路由靠脚本人工对齐** | 路由语义漂移风险 | `register_prod_routes.sh` 与 e2e 脚本同仓同 PR 评审 |

### 8.2 近期待完成

- [ ] R26 / R30 / R31 三组新路由的 e2e 覆盖补齐（现有 e2e_11_* 偏重 mcp/sse 链路）；
- [ ] YiBot 复核层（jti 黑名单 + DB 禁用）生产接入验证——吊销即时性闭环的最后一环；
- [ ] 观察期指标看板：审计哈希链完整性、策略生效延迟（etcd watch → 插件生效）、限流/熔断触发率；
- [ ] R31 南北向路径的压测与 SSE 长连接回归（网关用户维度并发闸与 llm-proxy 流式叠加场景）。

### 8.3 中期规划（P2 收尾 + P3 域化扩展）

- **P2 收尾（统一控制面完善）**：凭证轮换自动化（双版本调度）、etcd watch 增量同步、e2e 全链路回归常态化、veritas 观测闭环（指标 → 告警）；
- **P3 域化扩展**（「统一网关 → 统一中台」）：多租户 `organization` 域（租户级隔离与计量）、OAuth client management 域（客户端管理收口）、API key 域（服务身份替代静态 token）、mTLS 域（内网零信任）；
- **拆仓预案**：llm-proxy 独立仓库（`contracts/` 已为拆仓预置——拆的是目录，不是契约：两侧测试仍可独立校验同份契约文件）；
- **高可用**：控制面多实例 + 数据面多 APISIX 节点（Redis/etcd 已支持共享态，天然可水平扩展）。

### 8.4 交付进度总览

| 里程碑 | 内容 | 状态 |
|---|---|---|
| 端到端贯通 | mcp 工具调用链 e2e（authz stub + mock SSE） | ✅ 数据面 149/149 全绿 |
| 生产缺口 G1–G6 | G1 etcd 配置下发 / G2 凭证轮换 / G3 watch 增量 / G4 e2e 全绿 / G5 观测对接 / G6 观察期 | ✅ 全部闭环（unify-gateway P2） |
| unify-gateway 并入 | D1–D3 资源注册 + agent-token 签发域 + 内网双校验 | ✅ 融入控制面（`/internal/*`） |
| 身份域迁移 | 登录/刷新路由下线（R23/R24），OIDC 直通收口（R27/R28/R29）+ 管理面（R30） | ✅ register_prod_routes.sh |
| RAG 引擎接入 | R26 `/rag/api/*` 直达 HolaRAG + 共享凭证注入 | ✅ |
| LLM 网关并入 | llm 治理域入控制面（包路径分界）+ llm-proxy 数据面 + 契约 `llm-policy.json` | ✅ 控制面 147/147 · llm-proxy 69/69 |
| 模型调用南北向 | R31 `/llm/v1/chat/completions`（用户令牌 → 计量主体可信注入） | ✅ 路由已注册（e2e 覆盖见 §8.2） |

---

## 9. 相关文档

| 文档 | 内容 |
|---|---|
| [`docs/万能医疗.md`](docs/万能医疗.md) | 平台总览（九应用拓扑 / 端到端主流程 / 权限模型 / LLM 网关 / 端口表 / 路由表）——**同步副本，勿手改**（唯一真源为工作区主文档，由 `sync_platform_doc.py` 分发） |
| [`docs/Agent网关方案.md`](docs/Agent网关方案.md) | 本网关设计全文（架构 / 鉴权 / 治理 / 失败语义 / 运维） |
| [`contracts/README.md`](contracts/README.md) | 跨应用契约说明（三份 JSON 契约与两侧断言测试） |
| [`openspec/`](openspec/) | 变更提案与规格（add-unify-gateway-p2 / add-llm-* 等变更记录） |
| [`deploy/`](deploy/) | docker-compose · 路由注册脚本（prod / mock / yibot 资源）· e2e 脚本 · sse mock |
| [`gateway-plugins/`](gateway-plugins/) | APISIX Lua 插件源码与 149 项测试 |

