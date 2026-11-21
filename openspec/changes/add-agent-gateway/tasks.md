# 任务清单：add-agent-gateway

- **变更**：add-agent-gateway ｜ **状态**：开发中（自组 0 起）
- **上游**：proposal.md → specs/agent-gateway/*（26 需求 / 52 场景）→ design.md
- **TDD 纪律（强制）**：每个任务单元先写失败测试（红）→ 确认失败原因正确 → 写最小实现（绿）→ 勾选。场景 ID 对应 specs 中 `Scenario`，集成测试命名为 `spec-<capability>-S<n>`。

## 0. 工程骨架与基础设施

- [x] 0.1 初始化 `agent-gateway-control`（Java 17 / Spring Boot 3.x / Gradle，包结构按 design §1）
- [x] 0.2 初始化 `gateway-plugins`（Lua 插件目录 + busted 测试框架 + CI 脚本）
- [x] 0.3 测试（红）：Flyway 迁移测试——8 张表存在、`t_credential` 含 `secret_cipher/encrypted_data_key/kms_key_id/key_version`、`t_audit_log` 含 `hash_sign/prev_hash/shard_id`（本机 MySQL dubhe_hub 库，独立迁移历史表 + 白名单 DROP 护栏）
- [x] 0.4 实现（绿）：DDL 迁移脚本（仅向前兼容）

## 1. 控制面 · registry（集市注册）

- [x] 1.1 测试（红）：scope 模板校验——`["ehr:read"]` 缺段拒绝、owner_param 不在入参 schema 拒绝（registry-S1/S2 注册校验）
- [x] 1.2 实现（绿）：元数据校验器 + 工具注册接口
- [x] 1.3 测试（红）：能力列表仅返回 RBAC 授权工具（registry-S3）
- [x] 1.4 实现（绿）：`GET /internal/capability/list`

## 2. 控制面 · vault（信封加密凭证托管）

- [x] 2.1 测试（红）：LocalDevKms 信封加解密往返（GenerateDataKey/Encrypt/Decrypt 一致性）
- [x] 2.2 实现（绿）：`KmsClient` 接口 + `LocalDevKms`（AES-GCM）
- [x] 2.3 测试（红）：凭证注册入库全密文——按明文值检索库为零命中（credential-vault-S1）
- [x] 2.4 实现（绿）：凭证写入（信封加密，credId 幂等）
- [x] 2.5 测试（红）：credential/get 返回正确明文且 KMS 调用计数零新增（credential-vault-S2）
- [x] 2.6 实现（绿）：data key 内存持有 + `POST /internal/credential/get`
- [x] 2.7 测试（红）：调用后日志/缓存按明文值检索零命中（credential-vault-S3）
- [x] 2.8 实现（绿）：明文即焚（用后置 null、日志过滤器兜底）
- [x] 2.9 测试（红）：KMS 中断 5 分钟存量 credential/get 正常、TTL 重取时明确报错（credential-vault-S4）
- [x] 2.10 实现（绿）：data key TTL 重取与故障语义
- [x] 2.11 测试（红）：轮换 v1→v2 全程无失败、新凭证 v2、存量重加密后一致（credential-vault-S5）
- [x] 2.12 实现（绿）：双版本轮换 + 后台重加密任务（CAS 幂等）
- [x] 2.13 测试（红）：吊销后 get 拒绝 + 审计告警事件（credential-vault-S6）
- [x] 2.14 实现（绿）：凭证吊销

## 3. 控制面 · authz + push（权限中心与配置下发）

- [x] 3.1 测试（红）：`/internal/authz/check` 请求/响应契约、拒绝分支（authz-S4/S5 裁决侧）
- [x] 3.2 实现（绿）：L2 在线裁决接口（decision_id 关联）
- [x] 3.3 测试（红）：策略 CRUD + 变更后生成新版本事件
- [x] 3.4 实现（绿）：策略管理（RBAC + scope 策略）
- [x] 3.5 测试（红）：etcd 推送 version 防旧覆新、网关 watch 收到（registry-S3 前置）
- [x] 3.6 实现（绿）：配置序列化 → etcd 推送模块

## 4. 控制面 · audit（审计）

- [x] 4.1 测试（红）：链式哈希写入后校验通过、篡改任一条校验失败（audit-S3）
- [x] 4.2 实现（绿）：分片单写者审计队列 + 哈希链
- [x] 4.3 测试（红）：审计记录字段完整（traceId/subject/tool/结果）且零敏感明文（audit-S1/S5）
- [x] 4.4 实现（绿）：审计事件模型 + 写入接口（供数据面埋点调用）
- [x] 4.5 测试（红）：无删除/修改通道（audit-S4）
- [x] 4.6 实现（绿）：审计查询接口（只读）+ 权限收敛

## 5. 控制面 · flow 与内网隔离

- [x] 5.1 测试（红）：限流/熔断/重试/灰度规则 CRUD 与下发（traffic-S5 配置侧）
- [x] 5.2 实现（绿）：flow 策略管理
- [x] 5.3 测试（红）：外网来源访问 `/internal/*` 被拒（credential-vault-S8）
- [x] 5.4 实现（绿）：IP 白名单 + 内部 token 双校验过滤器

## 6. 数据面 · 接入类插件（jwt-scope-auth / payload-validate / prompt-guard）

- [x] 6.1 测试（红）：JWT 验签、过期拒绝 401、OBO 模式取用户 Token scopes（sse-S2 / authz-S6 委托语义）
- [x] 6.2 实现（绿）：`jwt-scope-auth.lua`（JWKS 验签）
- [x] 6.3 测试（红）：非法 JSON-RPC 报文拒绝（mcp-S2）
- [x] 6.4 实现（绿）：`payload-validate.lua`
- [x] 6.5 测试（红）：注入载荷拦截、正常样本零误杀、MCP params 检测（prompt-guard-S1/S2/S3）
- [x] 6.6 实现（绿）：`prompt-guard.lua`（规则热加载）

## 7. 数据面 · scope-authz（L1/L2 判定）

- [x] 7.1 测试（红）：期望 scope 构造（owner_param 替换）+ 三段匹配 + 声明式通配（authz-S1）
- [x] 7.2 实现（绿）：scope 构造与匹配核心（纯函数）
- [x] 7.3 测试（红）：伪造资源 ID 不命中拒绝 403、未授权工具默认拒绝（authz-S2/S3）
- [x] 7.4 实现（绿）：`scope-authz.lua` L1 本地判定
- [x] 7.5 测试（红）：L2 调用 `/internal/authz/check`、裁决超时/异常 = 拒绝（authz-S4/S5）
- [x] 7.6 实现（绿）：L2 在线裁决分支（fail-safe）
- [x] 7.7 测试（红）：策略变更 etcd 失效推送后秒级生效（authz-S6）
- [x] 7.8 实现（绿）：mlcache + etcd watch 失效

## 8. 数据面 · gov-ratelimit（限流/熔断/重试）

- [x] 8.1 测试（红）：多维令牌桶限流、突发容量、429 标准化错误（traffic-S1）
- [x] 8.2 实现（绿）：限流（Redis lua 脚本）
- [x] 8.3 测试（红）：错误率熔断打开→冷却半开→探测恢复（traffic-S2）
- [x] 8.4 实现（绿）：熔断三态
- [x] 8.5 测试（红）：L1 查询退避重试成功、L2 写零重发、参数热更新（traffic-S3/S4/S5）
- [x] 8.6 实现（绿）：重试管控（白名单）

## 9. 数据面 · credential-inject + mask-json

- [x] 9.1 测试（红）：凭证注入 Header/meta 转发、调用后内存释放、日志零明文（mcp-S1/S3）
- [x] 9.2 实现（绿）：`credential-inject.lua`（即焚语义）
- [x] 9.3 测试（红）：JSON 兜底脱敏命中 sensitive_fields、白名单角色明文（masking-S1/S3）
- [x] 9.4 实现（绿）：`mask-json.lua`（JSONPath 子集）
- [x] 9.5 测试（红）：SSE 流逐字节不改写 + 异步检测命中写审计告警（masking-S2）
- [x] 9.6 实现（绿）：异步检测旁路（滑动窗口）

## 10. 数据面 · sse-governance + obs-trace

- [x] 10.1 测试（红）：心跳注释帧下发、idle 判死不误杀慢首 token、总超时（sse-S5/S6）
- [x] 10.2 实现（绿）：心跳与多级超时
- [x] 10.3 测试（红）：TCP 断连感知触发上游取消、cancel API 幂等、标准化终止事件（sse-S3/S4）
- [x] 10.4 实现（绿）：双通道取消（共享 cancel_upstream）
- [x] 10.5 测试（红）：并发上限拒绝、chunk 脏分片过滤、灰度按新连接生效（sse-S7/S8/S9）
- [x] 10.6 实现（绿）：连接保护 + 分片校验 + 灰度路由钩子
- [x] 10.7 测试（红）：traceId 贯穿与指标/审计埋点上报（audit-S1 数据面侧）
- [x] 10.8 实现（绿）：`obs-trace.lua`

## 11. 端到端集成（Testcontainers + APISIX 实例）

- [x] 11.1 集成：`spec-mcp-proxy-S1/S4/S6`——MCP 端到端全链路、独立超时、拒绝分支标准化（deploy/e2e_11_1.sh 真实 APISIX 容器 6/6：S1 凭证注入回显/S2 400/S3 401/S4 403/S6a 504 超时 1s/S6b 熔断 503）
- [x] 11.2 集成：`spec-sse-chat-proxy-S1~S9`——SSE 建流/鉴权/取消/超时/保护全场景（deploy/e2e_11_2.sh 5/5：S1 建流 chunk 透传/S2 401/S4 取消幂等+终止事件/S6 idle 2.07s 断连/S7 并发 429；S3 断连取消/S5 心跳/S8 分片过滤/S9 灰度由单测覆盖）
- [x] 11.3 集成：`spec-authz-S7` + `spec-registry-S4`——控制面宕机缓存兜底与失效拦截、etcd 故障本地缓存继续转发（policy_cache 新增 get_failsafe：TTL 内旧值兜底/过期 fail-safe nil，适配层过期拦截 503 POLICY_UNAVAILABLE；壳 policy/credentials 接 core.etcd 动态下发（/apisix/agent_gateway/{policy,credentials}/{mcp_id}，putIfNewer 版本单调）；deploy/e2e_11_3.sh 5/5：N1 etcd 下发生效（策略+凭证）/N2 变更热生效 403/N3 etcd 停机缓存窗口内放行/N4 过期 503 拦截/N5 恢复追平；单测 92/92）
- [x] 11.4 集成：`spec-audit-S1~S5` + `spec-credential-vault-S1~S8`——审计留痕/篡改检测/零明文检索、凭证全生命周期（控制面新增 POST /internal/audit/ingest + /internal/credential/register|revoke（TDD：AuditIngestControllerTest/CredentialAdminControllerTest）；壳接真实控制面：L2 裁决 POST authz/check（subject={id,scopes} 契约对齐）、credential/get 热路径注入、log 阶段 ngx.timer.at 异步审计上报（log_by_lua 禁 cosocket）；deploy/e2e_11_4.sh 9/9：L2 真实裁决通过+拒绝/credential-get 明文注入回显/审计按 traceId 检索成功+拒绝留痕/链式 verify/审计零明文/无 token 401/吊销后零注入；vault S1/S4/S5/S2 内存解密等由 Java 单测覆盖；全量回归：Lua 92/92 + Java 全绿 + e2e 11.1 6/6、11.2 5/5、11.3 5/5）
- [x] 11.4 补丁（TDD 红→绿）：`policy_cache.get_failsafe` 同版本回源误判为失败——TTL 过期后 loader 成功返回同版本策略（路由内嵌 mock version 恒 1）时返回 nil → 策略面误报 503 POLICY_UNAVAILABLE；修复为"回源成功且版本合法即有效（版本不新仅刷新时间窗，防每请求打 etcd）"，新增回归单测 `reload same version beyond ttl stays available`（Lua 93/93；e2e_11_4 曾 9/9 因 60s 内跑完未触发，容器重建后间隔超 TTL 暴露）。同轮部署对齐 YiBot 风格：`deploy/apisix/`（原 apisix_conf）、container_name agent-gw-*、restart: unless-stopped、etcd_data 持久卷（重启路由不丢）、CP_URL 参数化（register_routes.sh）、SSE nginx 调优（proxy_buffering off/300s）；本地 Docker 仅保留一套 APISIX（移除 apisix-docker/example 全家桶），并补可选 agent-gw-dashboard（宿主 :19000，admin/admin；3.0.1 三坑：配置须挂 conf/conf.yaml（挂根目录会回退默认 etcd）、etcd 字段为 endpoints（host:port 格式）、免鉴权 login 仅豁免 /apisix/admin/user/login 前缀）。回归：e2e 11.1 6/6、11.2 5/5、11.3 5/5、11.4 9/9 + TTL 过期路径专项 200 验证。Dashboard 更正：独立 dashboard 3.0.1 经官方 NOTICE 确认仅配套 APISIX 3.0（更高版本未测试），新版 Dashboard 自 APISIX 3.13 起随 APISIX 一体发布、内置于官方镜像（/usr/local/apisix/ui），与 Admin API 同端口同鉴权——已移除 3.0.1 独立容器与 dashboard_conf，改用内置 UI `http://127.0.0.1:19180/ui/`（登录填 admin_key），UI 探活 200 + 同源 Admin API 11 条路由可见
- [x] 构建迁移 Gradle → Maven（按用户要求）：控制面改用 `spring-boot-starter-parent 3.3.4` 等价 pom（依赖/starter 一一对应，aliyun 仓库保留），新增 Maven Wrapper 3.3.4（distributionUrl 走 aliyun 镜像，wrapper 只认 `*-bin.zip`）；删除 build.gradle/settings.gradle/gradlew/gradle/；.gitignore 补 target/；运行态控制面由 bootRun 换 `./mvnw spring-boot:run -Dspring-boot.run.arguments=--server.port=18081`（8081 仍被 rmqbroker 占用，端口覆盖方式变了）。回归：./mvnw test 65/65、e2e 11.1 6/6、11.2 5/5、11.3 5/5（连跑时序脏环境重跑后过，与迁移无关）、11.4 9/9

## 12. 部署与验收

- [ ] 12.1 `deploy/`：APISIX×4、control×2、etcd×3 K8s 清单 + 网络策略（/internal 仅内网）
- [ ] 12.2 性能：SSE 2000 并发长连接、MCP 1500 QPS、credential/get P99 达标（proposal §4 基线）
- [ ] 12.3 安全：越权矩阵（伪造资源 ID / OBO 边界）、Token 篡改/重放、日志与审计零明文全文检索
- [ ] 12.4 红线自查：方案 §13 六条 + design §7 CR 阻断清单逐条核对，出具自查记录

> 完成定义：对应测试已编写并运行、从失败转为通过（红-绿）、无跳过/注释测试、本清单逐项勾选。

