# 任务语义模型别名的生产上线 Runbook（intent-lite / med-reasoning）

> 配套变更：`openspec/changes/archive/2026-12-20-add-llm-task-model-routing/`
> 本文所有命令均已在本地端到端彩排实测通过（2026-12-20）。

## 0. 前置依赖

| 依赖 | 要求 | 彩排实测 |
|---|---|---|
| MySQL | 控制面 `spring.datasource`（Flyway 自动迁移，表 `agent_gw_flyway_history`） | 本机 8.0.31 |
| etcd | `dubhehub.etcd.endpoints`（compose 起的宿主端口 **12379**） | bitnami/etcd:3.5.16 |
| Redis | `spring.data.redis`（llm-proxy 共享态限流/熔断） | 本机 6379 |
| 内部 token | 生产必配强随机：控制面 `AGENT_GW_INTERNAL_TOKEN`；llm-proxy `LLM_PROXY_CONTROL_PLANE_INTERNAL_TOKEN` + `LLM_PROXY_USAGE_INTERNAL_TOKEN`（同源） | 彩排走 dev 空 token |
| KMS 种子 | 控制面 `agent-gateway.kms.local-cmk-seed`（env `AGENT_GATEWAY_KMS_LOCAL_CMK_SEED`）：**不配置则进程内随机 CMK，重启后既有 vault 凭证不可解密**（credential/get 400 → llm-proxy 502 upstream_error）。生产必配强随机种子，或重启后重新注册凭据 | 彩排两次实测均未配，重启后重注册凭据恢复 |

## 1. 上线顺序

```sh
# ① 控制面（6090）——Flyway 自动迁移 + etcd 连接
./mvnw -pl dubhe-agent-gateway spring-boot:run

# ② llm-proxy（6091）——关键：LLM_PROXY_STORE_BACKEND=redis 激活生产形态
#    （etcd 策略源 + watch + Redis 共享态；默认 memory = 无治理路径）
LLM_PROXY_STORE_BACKEND=redis ./mvnw -pl dubhe-llm-proxy spring-boot:run
```

> **坑①（已修文档）**：生产形态开关是 `llm-proxy.store.backend`，
> 而非 `dubhehub.etcd.enabled`（proxy 侧该键无消费方，曾误导接入）。

> **坑②（二次彩排实测）**：Redis 设有密码时 llm-proxy 必须带
> `SPRING_DATA_REDIS_PASSWORD`，否则熔断/限流共享态全程降级
> （日志刷 `redis read degraded: Unable to connect to Redis`，
> fail-safe 兜底运行但治理失效，且 gRPC keepalive 风暴会加速进程退出）。
> llm-proxy 进程无故消失时优先查此项。

## 2. 凭证托管（先于种子注册）

`cred-dashscope` / `cred-zhipu` 须先经 vault 托管（`mcpId` 必填；LLM 凭证取用只按 `credId`）：

```sh
curl -s -X POST http://127.0.0.1:6090/internal/credential/register \
  -H 'Content-Type: application/json' -H 'X-Internal-Token: <token>' \
  -d '{"credId":"cred-dashscope","mcpId":"llm:dashscope","secret":"<真实 API Key>"}'
curl -s -X POST http://127.0.0.1:6090/internal/credential/register \
  -H 'Content-Type: application/json' -H 'X-Internal-Token: <token>' \
  -d '{"credId":"cred-zhipu","mcpId":"llm:zhipu","secret":"<真实 API Key>"}'
```

## 3. 种子注册（注册即自动发布策略到 etcd）

```sh
CP_URL=http://127.0.0.1:6090 INTERNAL_TOKEN=<token> \
  sh deploy/register_llm_task_models.sh
```

> SKU（qwen3.8-flash / glm-4-flash / qwen3.8-max）为示例，按运营决策替换脚本内变量。
> 价目缺口：注册 API 无价目字段、builder 不下发 pricing（契约可选段）——
> 用量账本按 model_code + upstream_model 双维度可后置核算，价目下发建议单独开变更。

## 4. 验证（三层）

```sh
# ① etcd 键已发布（注册即同步，信封结构 {"version":N,"payload":"..."，代理侧剥壳）
docker exec agent-gw-etcd etcdctl get /dubhehub/llm_gateway/policy/intent-lite
docker exec agent-gw-etcd etcdctl get /dubhehub/llm_gateway/policy/med-reasoning

# ② 代理侧策略已加载（available=true + candidates 完整；watch 从当前 revision 起，存量键由回源/TTL 兜底）
curl -s 'http://127.0.0.1:6091/internal/status?modelCode=intent-lite'
curl -s 'http://127.0.0.1:6091/internal/status?modelCode=med-reasoning'

# ③ 转发冒烟（model 填别名；代理改写为候选 upstream_model 后发上游）
curl -s -X POST http://127.0.0.1:6091/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"intent-lite","messages":[{"role":"user","content":"ping"}],"max_tokens":4}'
```

冒烟预期：正常拿到上游响应；凭证无效时返回受控错误
`{"error":{"message":"模型候选链耗尽","type":"upstream_unavailable"}}`（**绝不能是 500 崩溃**——
500 说明策略解析链路异常，参见坑②）。

## 5. 回滚

- 停用别名：控制面把对应 model 置 `status=0`（或删候选）→ 重新发布策略 →
  代理 30s TTL / watch 内失效；
- 调用方兜底：YiBot 侧回退填厂商模型名（别名与直写并存，直写路径不受影响）。

## 6. 生产事故坑（彩排抓到，均已修复 + 回归用例）

| 坑 | 现象 | 修复 |
|---|---|---|
| ① 形态开关误导 | 设 `DUBHEHUB_ETCD_ENABLED=true` 不生效（无消费方），代理仍是 memory 形态、无策略 | `application.yml` 删除死键并显式化 `llm-proxy.store.backend`（注释指明生产值 redis） |
| ② 信封未剥壳 | 注册后代理全部 500「策略无候选」：控制面写信封 `{"version":N,"payload":"…"}`，代理 source 直传信封给 parser | `EtcdLlmPolicySource` 剥信封（`fetchUnwrapsGatewayEnvelopeToPolicyPayload`）；无效策略 resolver 由 map-null 改 `Mono.empty()`（NPE 500 → 受控 4xx/5xx，`LlmPolicyResolverTest`） |
