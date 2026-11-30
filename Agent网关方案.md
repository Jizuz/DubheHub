# Agent网关设计方案（详细版）
文档名称：Agent网关设计方案
文档版本：V1.1（修订：通用 Scope 权限模型、信封加密凭证托管、SSE 直连拓扑与取消协议、分层脱敏）
适用业务：通用 AI 中台 Agent 网关，面向LLM对话、MCP工具调用；首期接入医疗问诊中台作为参考场景
架构选型：APISIX（数据面网关） + agent-gateway-control（独立控制面 SpringBoot）
定位：统一收口用户对话流量、Agent接入、MCP工具调用；承载流量治理、安全、权限、审计、配额计量能力；权限模型采用通用 Scope 声明式模型，不耦合任何行业业务字段；Agent运行时支持 SpringAI(Java)、Python LangGraph 多语言混合接入
编写目的：用于方案评审、开发落地、运维验收、合规自查

## 目录
1. 业务背景与问题
2. 术语与缩写
3. 设计目标与非目标
4. 设计取舍（Trade-off）
5. 整体架构
6. 组件详细职责
7. 核心流程与时序
8. 核心能力详细设计
9. 接口规范与报文样例
10. 数据库模型（字段级）
11. 部署架构、容量规划与资源估算
12. 监控告警、可观测体系
13. 安全体系、合规与等保要求
14. 落地排期、里程碑
15. 风险、降级预案与故障演练
16. 测试方案、验收用例
    附录A：MCP工具风险分级表
    附录B：分层脱敏策略表
    附录C：Pandoc导出Word命令

---

## 1 业务背景与问题
当前多 Agent 平台（首期接入医疗问诊中台，作为参考场景）存在如下痛点：
1. 多Agent（问诊Agent、随访Agent、知识助手等）各自实现鉴权、限流、日志、Token计量，重复开发，标准不统一；
2. MCP工具调用（数据查询、知识库检索、业务校验等）散落在各个Agent内部，权限、凭证、审计无法统一管控，存在业务数据泄露风险；
3. SSE流式对话长连接缺少统一治理，客户端断连后LLM推理继续跑，浪费Token成本，容易出现僵尸连接、连接雪崩；
4. 缺少统一配额管控，不同租户、用户账号、会话没有Token上限，成本不可控；
5. 审计日志分散，无法满足合规溯源要求，缺少独立、防篡改审计链路；
6. 流量灰度、镜像、熔断降级能力每个Agent重复实现，治理规则无法集中管理。

因此引入独立Agent网关，把**流量治理、安全、权限、审计、配额、凭证托管**下沉到网关层，业务Agent只聚焦LLM编排、状态机、业务逻辑。

> 约束说明：本阶段不引入A2A Agent协作协议，仅解决 Agent ↔ MCP 工具调用 + 用户 ↔ Agent 对话流量。

## 2 术语与缩写
| 术语 | 说明 |
| ---- | ---- |
| Agent网关 | 整体系统，分为APISIX数据面 + agent-gateway-control控制面 |
| 数据面 | APISIX集群，负责流量转发、插件校验、实时治理，低延迟 |
| 控制面 | agent-gateway-control，配置管理、权限、凭证、配额、审计、配置推送 |
| MCP | Model Context Protocol，JSON-RPC 2.0协议，Agent调用外部工具 |
| SSE | Server-Sent Events，流式对话输出，兼容OpenAI chat completions接口 |
| OTel | OpenTelemetry，全链路追踪、指标采集 |
| KMS | 密钥管理服务，保管CMK根密钥，仅用于数据密钥生成/解密（信封加密，不在凭证热路径） |
| Scope权限模型 | 声明式权限：{domain}:{resource_id}:{action}；功能权限=工具授权（RBAC），数据权限=资源归属scope校验，网关不解释业务字段语义 |
| 信封加密 | Envelope Encryption：KMS数据密钥加密凭证密文入库，控制面内存解密，凭证热路径零KMS交互，明文仅调用瞬间解出 |
| On-Behalf-Of | 用户委托模式：Agent携带用户Token调用MCP，数据权限以用户scope为准；另一为服务模式（Agent自带服务scopes） |
| 僵尸连接 | 客户端已经断开，但上游Agent/LLM还在持续推理的SSE连接 |

## 3 设计目标与非目标
### 3.1 目标
1. 统一接入入口：业务前端会话、各业务Agent统一接入网关，标准化SSE对话、MCP JSON-RPC调用；
2. 统一流量治理：限流、熔断、超时、SSE长连接治理、灰度路由、流量镜像；
3. 统一安全管控：身份鉴权、Prompt风控、注入检测、敏感数据脱敏、密钥托管、最小权限；
4. 统一审计溯源：全链路追踪、独立不可篡改审计日志，满足医疗合规留存；
5. 统一配额与成本管控：会话并发、MCP调用次数、输入输出Token计量、限额告警；
6. 中台复用：一套MCP工具集市、权限策略，多个Agent共享，业务Agent只负责LLM编排、状态机；
7. 多语言兼容：Java SpringAI、Python LangGraph Agent无差别接入。

### 3.2 非目标（边界）
✅ 网关负责：流量转发、协议透传、治理规则、安全校验、元数据管理、策略下发、审计埋点、配额统计
❌ 网关不负责：LLM推理、Agent业务编排、业务会话上下文存储（会话管理面服务）、MCP业务逻辑、自由文本内容改写
❌ 暂不实现：标准A2A Agent协作、Agent之间互相调用
❌ 网关不持久化业务数据原文（对话原文、业务单据等）；仅临时缓存权限策略、MCP元数据

## 4 设计取舍（Trade-off）
| 方案选择 | 理由 | 劣势 |
| ---- | ---- | ---- |
| 使用APISIX做数据面，自研控制面 | APISIX成熟稳定、插件化、支持etcd热更新、SSE友好、性能高；不用从零开发网关 | 部分插件需要自研Lua/WASM插件 |
| 控制面独立部署，不嵌入APISIX | 权限、配额、凭证管理属于管控面，和流量面解耦；管控变更不影响流量转发 | 多一层内网RPC调用，增加RTT；引入缓存兜底策略抵消影响 |
| 凭证托管采用信封加密（Envelope Encryption） | KMS数据密钥加密凭证、控制面内存解密，凭证热路径零KMS交互；明文仅调用瞬间解出、不缓存、不落日志 | 需要密钥双版本轮换与后台重加密任务 |
| 权限判定下沉网关本地 + 高危写操作在线裁决 | 读操作scope校验是纯计算（策略缓存+Token claims+请求参数），本地判定消除热路径RPC；L2高危写操作保留在线裁决换取强审计关联与即时撤生效 | 策略变更依赖主动失效推送，存在短暂窗口不一致 |
| 通用Scope权限模型（{domain}:{resource_id}:{action}声明式校验） | 网关不解释业务字段语义，各行业接入方自行声明工具权限元数据（required_scopes/owner_param），网关代码零业务耦合；数据权限信任根在用户Token签名上，被注入的Agent伪造资源ID无法通过scope匹配 | scope规则设计质量依赖接入方声明规范 |
| SSE直连网关，会话管理面不在数据通路 | 长连接每经过一层代理都稀释断连信号（连接复用、缓冲、假死）；直连使断连感知=TCP关闭，取消推理可靠生效 | 前端直连需会话Token体系支撑；如必须保留代理需遵守透明代理契约 |
| 分层脱敏：数据源侧为主、网关结构化兜底、生成侧护栏 | SSE流式内容改写存在chunk边界与敏感数据边界不对齐问题，网关改写破坏流语义；数据出库即脱敏从源头消除泄露面 | 自由文本泄露防护依赖生成侧约束与异步检测，非实时阻断 |
| 区分查询类MCP允许重试、写MCP禁止重试 | 防止写入类操作重复执行，业务写操作不可重放风险 | 部分偶发查询失败无法自动恢复 |
| 审计日志独立存储，不和访问日志混存 | 满足合规、可审计、防篡改 | 存储成本更高，需要单独备份策略 |

## 5 整体架构
```
客户端 / 业务前端
↓
会话管理面（session-service：创建会话、签发含 Scope claims 的会话 Token、对话上下文索引；不在 SSE 数据通路，仅参与会话建立）
↓
【APISIX 数据面网关集群】
├─ 插件链顺序：TLS/IP 黑白名单 → JWT 鉴权（Token scopes claims）→ Prompt 风控注入检测 → 报文校验 → 限流熔断 → Scope 权限判定（读本地判定 / 写在线裁决）→ 路由转发 → 结构化脱敏兜底 → 指标 & 审计埋点
├─ 两类流量：
│   ├─ /agent/v1/chat/completions 对话 SSE 流量（客户端直连，携带会话 Token 与 X-Request-Id）→ 业务 Agent 集群（SpringAI / Python LangGraph）
│   └─ /agent/v1/mcp MCP 工具调用流量 → MCP Server 集群（数据查询、知识库检索、业务校验等）
↓ 内网 HTTP 查询（L2 高危在线权限裁决、凭证信封解密）
【agent-gateway-control 控制面（SpringBoot）】
├─ Agent 主体管理
├─ MCP 集市管理（MCP 服务、工具 Schema、风险等级、权限/脱敏元数据声明）
├─ 凭证托管（信封加密：KMS 数据密钥、密文存储、双版本轮换、控制面内存解密）
├─ 权限中心（RBAC + Scope 策略管理、策略下发网关本地缓存、高危写操作在线裁决）
├─ 流量策略：限流、熔断、重试、降级、灰度
├─ 配额、Token 计量、用量看板、告警
├─ 审计日志管理
└─ 配置推送模块：序列化配置写入 etcd，APISIX 热加载
↓
etcd（APISIX 动态配置中心）
```


## 6 组件详细职责
### 6.1 APISIX 数据面（流量网关）
无状态集群，所有能力以插件形式实现，热加载，无需重启网关。
插件执行顺序：
1. 接入层：TLS终止、IP黑白名单、请求大小限制
2. 鉴权插件：JWT校验；区分用户Token（含 scopes claims）、Agent内部Token（服务模式 / On-Behalf-Of 委托模式）
3. Prompt安全插件：Prompt注入、越狱提示、违规内容检测，拦截并审计
4. 报文校验插件：OpenAI chat参数校验、MCP JSON-RPC 2.0格式校验
5. 限流熔断插件：多维度限流、错误率熔断、半开状态、快速失败
6. 权限判定插件：按工具注册元数据（required_scopes / owner_param）从请求参数构造期望scope，与调用方claims匹配；L1读操作本地判定，L2高危写操作在线裁决
7. 路由插件：负载均衡、健康检查、灰度标签路由、流量镜像
8. SSE连接治理插件：心跳、空闲超时、LLM推理idle超时（按chunk间隔计时）、客户端断连感知、双通道取消（TCP断连被动 + cancel API主动）
9. 响应脱敏插件：仅对JSON完整报文做字段级脱敏兜底、标准化错误包装；SSE流不改写内容，异步敏感信息检测（命中写审计+告警）
10. 可观测埋点插件：OTel trace注入、指标上报、访问日志落盘

> 缓存规则：权限策略、MCP元数据本地缓存，TTL可配置；策略变更时控制面主动触发失效；**凭证明文禁止缓存**（信封加密下明文仅在调用瞬间解出）

### 6.2 agent-gateway-control 控制面（内网服务）
不承接外网SSE流量，只对内提供管理接口、APISIX查询接口。
模块清单：
1. Agent主体管理：agentId、租户、状态、标签、版本
2. MCP集市管理：MCP服务注册、工具schema、入参出参、风险等级、读写标记、权限元数据（required_scopes/owner_param）、脱敏策略声明（sensitive_fields）
3. 凭证托管模块（信封加密）：KMS生成数据密钥（data key），密钥版本落库；凭证密文入库；双版本平滑轮换与后台重加密；凭证吊销；data key仅控制面进程内存持有（TTL重取），明文凭证仅在credential/get调用瞬间解出，不缓存、不落日志
4. 权限中心：RBAC（功能权限：Agent-工具授权）+ Scope数据权限（{domain}:{resource_id}:{action}声明式校验），默认拒绝；权限策略统一下发网关本地缓存；L2高危写操作在线裁决
5. 流量策略模块：限流、熔断、重试、降级、灰度、镜像配置管理
6. 配额&计量模块：并发会话、MCP调用次数、Token输入输出统计、告警阈值、白名单冻结
7. 审计模块：独立审计日志写入，防篡改、全量留存，不可删除
8. 配置推送模块：变更后序列化APISIX插件配置写入etcd，网关自动热更新
9. 能力集市接口：Agent启动时拉取自身可用工具列表

### 6.3 配套依赖服务
1. etcd：APISIX动态配置中心，集群部署
2. KMS：密钥管理服务，保管CMK根密钥；仅在数据密钥生成/轮换/恢复时调用，不在凭证热路径
3. OpenTelemetry Collector：链路采集、指标聚合
4. Prometheus + Grafana：监控指标、大盘
5. 日志存储：普通访问日志（可采样）、独立审计日志（全量、防篡改）
6. MySQL：控制面业务元数据（Agent、MCP、权限、配额、审计索引）
7. Redis：配额计数器、限流计数器、权限本地缓存辅助

## 7 核心流程与时序
### 7.1 SSE对话流程时序
1. 客户端 → 会话管理面：创建会话，获取会话Token（JWT，含scope claims）
2. 客户端 → APISIX `/agent/v1/chat/completions`，携带会话Token与X-Request-Id（SSE直连，会话管理面不在数据通路）
3. APISIX插件链：鉴权（scopes校验）→ Prompt风控 → 限流校验
4. 路由转发至目标业务Agent；网关注册request_id → upstream映射
5. Agent调用LLM，流式SSE返回chunk
6. APISIX持续透传，埋点指标；监听客户端断开事件；监测chunk间隔（idle超时）
7. 客户端断开（TCP关闭被动感知）或调用 `/agent/v1/chat/cancel`（主动取消）：网关向上游Agent发送取消请求，Agent终止LLM推理，节约Token
8. 会话结束，上报token消耗至控制面计量模块

### 7.2 MCP工具调用完整时序（重点）
1. Agent发起MCP JSON-RPC请求，访问 APISIX `/agent/v1/mcp`，携带Agent内部Token（服务模式），或Agent Token + 用户Token（On-Behalf-Of委托模式）
2. APISIX校验Agent Token、报文合法性、Prompt风控
3. APISIX权限判定插件：按工具注册元数据从请求参数构造期望scope（如 `ehr:{owner_param取值}:read`），与调用方claims匹配；L1读操作本地判定，L2高危写操作调用控制面 `/internal/authz/check` 在线裁决
4. 权限通过后，APISIX调用 `/internal/credential/get`，传入credId；控制面用内存data key信封解密返回明文凭证（仅内存临时持有，热路径零KMS交互）
5. APISIX将凭证注入Header / MCP meta，转发到目标MCP Server
6. MCP Server执行业务，返回结果（数据源侧已按脱敏策略完成字段级脱敏）
7. APISIX对JSON完整报文做字段级脱敏兜底；SSE流式结果不改写，仅异步检测
8. 回包给Agent；同时上报调用指标、MCP调用次数、审计日志
9. 明文凭证从网关内存释放，不落地、不缓存

> 拒绝分支：鉴权失败、风控拦截、scope校验不通过、配额耗尽，直接返回标准化错误，写入审计日志

## 8 核心能力详细设计
### 8.1 SSE长连接专项治理（生产最优解：链路最短化 + 取消协议标准化）
1. 拓扑约定：客户端SSE直连网关（LB/WAF除外），会话管理面不在数据通路；如必须保留代理层，代理需遵守透明代理契约：一客户端连接对应一上游连接、禁用连接复用、透传断连与心跳、转发cancel请求
2. 心跳保活：网关定时下发SSE心跳注释帧（: keepalive），防止中间设备掐断空闲连接
3. 空闲超时：配置空闲超时时间，超时自动关闭连接，释放资源
4. 断连感知与双通道取消：通道一，TCP关闭被动感知（直连拓扑下即真实客户端断开）；通道二，显式cancel API（前端"停止生成"或代理层转发）；两通道均触发网关向上游Agent发送取消请求，Agent终止LLM推理（Agent侧取消幂等，重复cancel返回成功）
5. 多级超时：
    - 对话总超时：单次会话最大时长（绝对上限）
    - LLM推理超时：按idle计（相邻chunk间隔超过阈值判死），不按总时长计，避免误杀长回答与慢首token模型
    - MCP调用独立超时：每个工具单独配置超时
6. 连接数保护：按用户、agentId、租户维度限制最大并发SSE会话，防止雪崩
7. 分片校验：对SSE chunk做格式校验，过滤脏报文，保证前端渲染稳定

### 8.2 流量治理：限流、熔断、降级、重试
#### 8.2.1 限流维度
租户、用户账号、agentId、MCP服务、工具名称；区分对话流量、MCP调用流量
限流算法：令牌桶，支持突发流量

#### 8.2.2 熔断三态（关闭、打开、半开）
统计维度：MCP服务错误率、超时率；达到阈值熔断进入打开状态；冷却后进入半开，放行少量探测请求；探测成功恢复。
熔断后返回固定降级提示文案（可配置）。

#### 8.2.3 重试策略（强管控）
- 白名单重试：仅幂等查询MCP（数据查询、知识库检索等）允许自动重试
- 黑名单禁止重试：业务写入、提交、修改类高危MCP，禁止自动重试
- 重试参数：最大重试次数、指数退避、重试间隔，控制面统一配置下发网关

#### 8.2.4 灰度路由 & 流量镜像
- 灰度标签：agent版本标签、租户标签、用户标签，按比例切流新版本Agent/MCP；SSE长连接灰度按新连接生效，存量连接不迁移，由对话总超时自然收敛
- 流量镜像：复制一份影子流量到新版本，不返回给业务，用于回归验证、压测对比；镜像流量不计配额，避免双倍Token成本失真

### 8.3 安全设计（等保与数据安全重点）
1. 身份体系
    - 用户侧JWT：用户身份 + scope claims（{domain}:{resource_id}:{action}），网关校验签名、过期时间；支持令牌吊销；scope由业务系统在会话建立/授权时签发，网关只验签与匹配，不解释业务语义
    - Agent内部Token：内网发放，定期轮换，仅Agent访问网关使用；支持服务模式（自带服务scopes）与On-Behalf-Of委托模式（携带用户Token，数据权限以用户scope为准）
    - **agent-token 签发的 scope 须先授权**（V1.1 补齐，OpenSpec 变更 `add-agent-scope-grant`）：签发端点只授予该 agent 已被显式登记的 scope（`t_agent_scope_grant`），未登记即拒绝签发（fail-safe），签发与拒绝都留痕。理由：签发是「把什么权限发出去」的关口，此前只校验 scopes 非空（要什么给什么），内部服务可签出 `kb:*:write` 这类高权限令牌——授权必须是一次显式、可撤销、可审计的动作，而非请求体里的一个字符串
    - 控制面接口：内网IP白名单 + 内部token，禁止外网暴露
2. Prompt安全：前置检测注入、越狱、违规内容，拦截并审计
3. 分层数据脱敏：数据源侧（MCP Server按集市下发的字段级策略出库即脱敏，主力层）→ 网关侧（JSON完整报文字段级脱敏兜底；SSE流不改写、异步敏感信息检测+审计告警）→ 生成侧（业务Agent输出护栏：system prompt约束+输出过滤）；三层共用同一份策略声明，避免规则漂移；可配置角色白名单查看明文
4. 传输加密：外网强制HTTPS；高危MCP调用支持mTLS双向认证
5. 最小权限：默认拒绝；MCP调用必须同时满足功能权限（工具授权）+ 数据权限（资源归属scope校验，期望scope由工具声明的required_scopes模板与请求参数构造）；被注入操纵的Agent伪造资源ID时scope不命中即拒绝；高危工具单独审批白名单
6. 接入方自定义 domain（业务语义由接入方解释，网关零耦合）：已知词表 `rights:{归属人}:read|write`（用户数据权益）、`kb:{业务域}:read`（检索可见域内知识）、`kb:{业务域}:write`（知识库管理面写操作：编辑/软删/恢复/重建索引）；`resource_id` 段支持整体 `*`（如 `kb:*:write`）。`kb` 域与 HolaRAG 知识库引擎对应：网关只注入 scope，数据可见范围由引擎从身份头推导（scope 只收窄不扩大）

### 8.4 配额、计量与成本管控
1. 配额维度：租户、用户账号、agentId
2. 配额项：并发会话上限、每日对话次数、MCP调用次数、输入Token上限、输出Token上限
3. 计量上报：Agent或网关上报输入、输出token；控制面聚合统计、用量大盘
4. 配额耗尽：SSE返回标准化error事件，前端友好提示，避免500
5. 豁免白名单：测试账号、内部运维账号豁免配额；支持账号临时冻结

### 8.5 运维与故障能力
1. 配置热更新：权限、限流、脱敏、路由规则变更，etcd热加载，网关无需重启
2. 紧急开关：后台一键禁用某个MCP服务、某个Agent入口，快速止血
3. 故障注入：压测演练模拟MCP超时、报错、丢包，验证降级逻辑
4. 大报文管控：请求体上限，防止超大Prompt打满内存
5. 版本标签管理：MCP、Agent多版本，路由绑定标签

## 9 接口规范与报文样例
### 9.1 对外业务接口（APISIX暴露）
1. 对话接口（兼容OpenAI SSE）
   `POST /agent/v1/chat/completions`
   Header：Authorization: Bearer {token}、X-Request-Id: {request_id}
   Body：标准chat completions参数，支持stream=true流式返回

2. 取消接口（双通道取消的主动通道）
   `POST /agent/v1/chat/cancel`
   Header：Authorization: Bearer {token}
   Body：
```json
{ "request_id": "req-88101" }
```
   语义：终止该request_id对应的推理；网关向上游Agent转发取消（同一协议），Agent终止LLM调用；接口幂等，重复取消返回成功；被取消的流以标准化终止事件收尾

3. MCP调用接口
   `POST /agent/v1/mcp`
   Header：Authorization: Bearer {agent-token}（On-Behalf-Of委托模式追加 X-On-Behalf-Of: {user-token}）
   Body：MCP JSON-RPC 2.0报文样例（scope构造示例：工具声明 required_scopes=["ehr:{owner}:read"]、owner_param="recordId" → 期望scope ehr:R001234:read）
```json
{
  "jsonrpc": "2.0",
  "id": 10001,
  "method": "query_record",
  "params": {
    "recordId": "R001234",
    "timeRange": "2026-01-01~2026-11-17"
  }
}
```

### 9.2 控制面内网接口（仅内网）

1. 高危操作在线权限裁决（L2写操作与复杂策略专用；L1读操作由网关本地scope判定，不经过此接口）
   `POST /internal/authz/check`

```
{
  "agentId": "agent-inquiry-01",
  "mcpId": "mcp-record",
  "toolName": "update_record",
  "subject": { "type": "user", "id": "u-001", "via": "agent-inquiry-01" },
  "expectedScopes": ["ehr:R001234:write"],
  "traceId": "xxx"
}
```

返回：

```
{
  "pass": true,
  "credId": "cred-1001"
}
```

2. 获取凭证明文（信封解密：控制面以内存data key解密，热路径零KMS交互；仅 MCP 调用时调用）
   `POST /internal/credential/get`

```
{"credId":"cred-1001"}
```

3. 能力集市查询（Agent 拉取可用工具）`GET /internal/capability/list?agentId=agent-inquiry-01`
4. 配置推送（后台管理）`POST /internal/config/push`

## 10 数据库模型（字段级）

>
> 所有密钥字段存储密文 + encrypted_data_key + kms_key_id + key_version（信封加密），禁止明文入库

### 10.1 t_agent_info Agent 主体表

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| agent_id | varchar(64) | 唯一 agentId |
| agent_name | varchar(128) | Agent 名称 |
| tenant_id | varchar(64) | 租户 |
| status | tinyint | 0 禁用，1 启用 |
| tags | varchar(255) | 标签、版本标签 |
| creator | varchar(64) | 创建人 |
| create_time | datetime | 创建时间 |
| update_time | datetime | 更新时间 |

### 10.2 t_mcp_server MCP 服务注册表

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| mcp_id | varchar(64) | 唯一 MCP 服务 ID |
| endpoint | varchar(255) | MCP 地址 |
| transport | varchar(32) | http / sse |
| auth_type | varchar(32) | none / bearer / mtls |
| risk_level | tinyint | 1 普通查询，2 高危写操作 |
| status | tinyint | 0 禁用，1 启用 |
| create_time | datetime | 创建时间 |
| update_time | datetime | 更新时间 |

### 10.3 t_mcp_tool MCP 工具表

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| mcp_id | varchar(64) | 关联 MCP 服务 |
| tool_name | varchar(128) | 工具方法名 |
| input_schema | text | JSON 入参 schema |
| output_schema | text | JSON 出参 schema |
| read_write_tag | tinyint | 1 读，2 写 |
| required_scopes | varchar(512) | 期望 scope 模板，如 ehr:{owner}:read，多个逗号分隔 |
| owner_param | varchar(128) | 归属参数名，从请求 params 取值填充 scope 占位符 |
| desensitize_strategy_id | bigint | 脱敏策略 ID（数据源侧与网关兜底共用） |
| sensitive_fields | varchar(512) | 敏感字段声明（JSON 路径 + 掩码规则） |
| status | tinyint | 状态 |
| create_time | datetime | 创建时间 |

### 10.4 t_credential 凭证表

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| cred_id | varchar(64) | 凭证唯一 ID |
| mcp_id | varchar(64) | 关联 MCP |
| secret_cipher | text | 凭证密文（data key 加密） |
| encrypted_data_key | text | KMS 加密的数据密钥（信封） |
| kms_key_id | varchar(64) | KMS CMK 标识 |
| key_version | varchar(64) | 数据密钥版本，双版本轮换并存 |
| expire_time | datetime | 过期时间 |
| status | tinyint | 0 吊销，1 正常 |
| create_time | datetime | 创建时间 |

### 10.5 t_authz_policy 权限策略表

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| subject_type | varchar(32) | agent / user |
| subject_id | varchar(64) | 主体 ID |
| mcp_id | varchar(64) | MCP |
| tool_name | varchar(128) | 工具名 |
| scope_pattern | varchar(255) | scope 匹配模式，如 ehr:*:read；* 代表该 domain 全部资源 |
| start_time | datetime | 生效开始 |
| end_time | datetime | 生效结束 |
| status | tinyint | 状态 |

### 10.5.1 t_agent_scope_grant Agent 级 scope 授权表（V1.1）

用途：agent-token 签发的 scope 白名单。与 `t_authz_policy` 的边界——后者是**工具级**
RBAC + 数据 scope pattern（谁能调哪个工具、能碰哪些资源），本表是**令牌级**授予
（能拿到哪些 scope 的令牌）。粒度不同，不合并。

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| agent_id | varchar(64) | 被授权 Agent |
| scope_pattern | varchar(128) | 授权模式 `{domain}:{resource_id}:{action}`，resource_id 段可为 `*` |
| remark | varchar(255) | 授权说明（谁、为什么授予） |
| status | tinyint | 1 生效 / 0 撤销（软删，保留痕迹） |
| creator | varchar(64) | 登记人 |
| create_time / update_time | datetime | 默认当前时间 |

唯一键 `uk_agent_scope (agent_id, scope_pattern)`：重复登记幂等；索引
`idx_agent_status (agent_id, status)`：签发热路径的唯一查询。

### 10.6 t_quota_rule 配额规则表

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| subject_type | varchar(32) | tenant / user / agent |
| subject_id | varchar(64) | 主体 ID |
| quota_type | varchar(32) | session、mcp_call、input_token、output_token |
| quota_limit | bigint | 上限 |
| warn_threshold | bigint | 告警阈值 |
| period | varchar(32) | day / hour |
| status | tinyint | 状态 |

### 10.7 t_audit_log 审计日志表（防篡改）

表格

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint | 主键 |
| trace_id | varchar(128) | 全链路 traceId |
| subject_type | varchar(32) | 主体类型 |
| subject_id | varchar(64) | 主体 ID |
| agent_id | varchar(64) | AgentID |
| mcp_id | varchar(64) | MCPID |
| tool_name | varchar(128) | 工具名 |
| resource_id | varchar(64) | 资源 ID（scope 中 resource_id 原值） |
| operate_type | varchar(32) | chat / mcp_call |
| result | tinyint | 0 失败，1 成功 |
| error_msg | varchar(512) | 错误信息 |
| operate_time | datetime | 操作时间 |
| hash_sign | varchar(128) | 防篡改哈希签名 |

### 10.8 t_flow_rule 流量策略表

限流、熔断、重试、降级、灰度规则配置。

## 11 部署架构、容量规划与资源估算

### 11.1 部署拓扑

- APISIX：K8s 独立 Namespace，多副本无状态，etcd 集群 3 节点
- agent-gateway-control：独立 Deployment，多副本，独立 MySQL schema；网络策略限制访问源
- 存储隔离：审计日志独立存储，和业务日志分开
- 资源隔离：控制面和 Agent、MCP 服务资源 QoS 隔离，避免雪崩

### 11.2 容量估算（参考基线）

基线：峰值并发 SSE 会话 2000，MCP QPS 1500

- APISIX：单副本支撑 3000 QPS，部署 4 副本，预留冗余
- agent-gateway-control：热路径仅 credential/get（内存信封解密）、L2 高危在线裁决、配额计量上报（读权限判定已下沉网关本地），2 副本足够
- etcd：3 节点集群，SSD 盘，保证配置变更低延迟
- Redis：配额计数器、限流，主从集群

## 12 监控告警、可观测体系

### 12.1 链路埋点

traceId 贯穿：客户端 → APISIX → Agent → LLM → MCP Server（会话管理面仅参与会话建立，不在数据通路）
核心指标：

- SSE 连接建立数、在线连接数、异常断开率
- MCP QPS、成功率、P95/P99 耗时
- LLM 流式耗时、Token 消耗速率
- 限流、熔断、权限拒绝、风控拦截次数
- 配额临近上限告警
- 高危工具调用告警、凭证读取异常告警、数据密钥（data key）获取异常告警

### 12.2 日志分类

1. 访问日志：流量、耗时、状态码，可采样，用于故障排查
2. 审计日志：全量、不可篡改，合规溯源，强制留存周期满足监管要求

## 13 安全红线（必须遵守）

1. 网关、控制面任何日志不打印 MCP 凭证明文、用户明文隐私；凭证采用信封加密，明文仅在控制面内存解密瞬间与网关调用瞬间存在
2. 业务数据原文（对话原文、业务单据等），网关层不做业务缓存
3. 高危 MCP 写操作禁止自动重试
4. 控制面内网接口禁止外网暴露
5. 所有 MCP 调用必须双重校验：功能权限（工具授权）+ 数据权限（资源归属 Scope 校验）
6. 审计日志禁止删除，支持哈希防篡改校验

## 14 落地排期、里程碑

P0（上线必备）：TLS、鉴权、SSE 连接治理、超时熔断、全链路 Trace、基础监控
P1（合规增强）：Prompt 风控、分层脱敏、双层权限（功能 + Scope 数据权限）、独立审计日志
P2（成本管控）：Token 计量、配额、用量看板、告警
P3（运维增强）：流量镜像、故障注入、紧急开关、灰度标签

## 15 风险、降级预案与故障演练

1. 控制面服务不可用：APISIX 本地缓存权限策略，缓存有效期内读流量可继续本地判定；缓存失效后 MCP 调用拦截，保障安全；信封加密下 data key 在控制面内存，KMS 短暂故障不影响存量调用
2. etcd 故障：网关使用本地缓存兜底，停止接收新配置变更，存量流量转发不受影响
3. MCP 服务雪崩：熔断机制快速失败，返回降级文案，不拖垮对话主链路
4. Token 超预算：配额拦截，优雅提示，防止成本失控
5. 演练计划：定期故障注入演练，模拟 MCP 超时、控制面宕机、etcd 故障

## 16 测试方案、验收用例

### 16.1 功能测试

- SSE 流式对话、断连取消推理（TCP 断连被动 + cancel API 主动双通道）
- MCP 读 / 写工具调用权限控制（scope 校验：伪造资源 ID 越权拒绝）、脱敏效果（数据源侧 + 网关兜底）
- Prompt 注入、违规内容拦截
- 配额耗尽拦截、限流熔断效果
- 灰度路由、流量镜像验证

### 16.2 性能压测

- JMeter 压测 SSE 长连接并发
- MCP 高 QPS 压测，验证熔断、限流
- 控制面高并发权限查询压测

### 16.3 安全测试

- 越权访问测试（Agent 被注入后伪造资源 ID，scope 不命中应拒绝；跨用户资源访问）
- Token 篡改、重放测试
- 凭证泄露检查、日志审计检查

## 附录 A：MCP 工具风险分级表

表格

| 等级 | 说明 | 权限判定 | 重试策略 | 审计要求 |
| --- | --- | --- | --- | --- |
| L1 普通查询 | 数据查询、知识库检索等只读工具 | 网关本地 scope 判定 | 允许指数退避重试 | 基础审计 |
| L2 高危写入 | 业务写入、提交、修改类工具 | 在线裁决 /internal/authz/check | 禁止自动重试 | 重点审计、告警 |

## 附录 B：分层脱敏策略表

| 层 | 职责 | 策略来源 | 说明 |
| --- | --- | --- | --- |
| 数据源侧（MCP Server） | 数据出库即字段级脱敏（主力层） | 工具注册声明的 sensitive_fields / 脱敏策略 | 敏感数据不离开数据层，转发链路无泄露面 |
| 网关侧（APISIX） | JSON 完整报文字段级脱敏兜底；SSE 流不改写、异步敏感信息检测 + 审计告警 | 与数据源侧共用同一份策略声明，避免规则漂移 | 可选"高置信泄露截断流"极端开关 |
| 生成侧（业务 Agent） | LLM 输出护栏：system prompt 约束 + 输出过滤 | 业务侧自管 | 自由文本泄露防护主力 |

通用 PII 字段示例：身份证号、手机号、家庭住址、银行卡号等；可配置角色白名单查看明文。

## 附录 C：Pandoc 导出 Word 命令
```
# md转docx
pandoc "Agent网关方案.md" -o "Agent网关设计方案.docx" --toc --toc-depth=3
# md转pdf（需要安装latex）
pandoc "Agent网关方案.md" -o "Agent网关设计方案.pdf" --toc --toc-depth=3
```