# 规格：任务分级模型路由

- **变更**：add-llm-task-model-routing ｜ **能力路径**：agent-gateway/llm-model-routing
- **状态**：待评审 ｜ **类型**：ADDED（新能力）
- **上游**：proposal §背景动因

## 能力概述

按「任务语义模型别名」（model_code）分级路由模型调用：轻决策任务
（意图识别 / 工具选择）声明小模型档别名，深度推理声明大模型档别名；
代理在转发时把请求体**顶层 `model` 字段**改写为**当前候选**的
`upstream_model`，使业务语义别名端到端成立（含跨厂商候选切换）——
换供应商、换档位只改控制面候选链，业务代码零改动。

## 业务前置条件

- 任务语义别名已在控制面注册（模型 + 候选链 + 价目），策略已发布至
  etcd（`/dubhehub/llm_gateway/policy/{modelCode}`）；
- 调用方（YiBot 等）按调用点声明对应别名（另一仓库的接入约定）。

## 输入定义

| 名称 | 类型 | 是否必填 | 说明 |
| ---- | ---- | -------- | ---- |
| model（请求体顶层字段） | 字符串 | 是 | 任务语义别名（model_code），如 `intent-lite` / `med-reasoning` |
| 策略候选链 | 契约报文 | 是 | 每候选含 `upstream_model`（契约必填字段） |
| 请求体其余字段 | JSON | 按调用方 | tools / messages / response_format 等照常 |

## 输出定义

| 名称 | 类型 | 说明 |
| ---- | ---- | ---- |
| 上游请求体 | JSON | 顶层 `model` = 当前候选 `upstream_model`；其余字段语义不变 |
| 响应体 | JSON | 原样返回（含上游回显的 model 字段），零改写 |
| 用量记录 | 账本行 | `model_code`=别名 + `upstream_model`=真实模型，双维度落账 |

## 主流程（正向链路）

1. 调用方 `POST /v1/chat/completions`，body.model = 任务别名；
2. 别名解析策略（既有：etcd watch + 本地缓存，无策略不路由）；
3. 候选链按序选定候选（既有：熔断 / 限流 / 能力位过滤 / 凭证实时取用）；
4. 转发前改写：body.model ≠ 候选.upstream_model 时，仅改写顶层
   `model` 字段后转发；**同值时原字节转发**；
5. 上游响应原样返回；用量按「别名 + 真实模型」落账（request_id 幂等）。

## 分支场景

- 候选切换 / 同候选重试：**每次尝试**按「当前候选」的 upstream_model
  改写——跨厂商切换后第二家收到自己家的模型名；
- 存量调用直写厂商模型名（别名 = upstream_model）：同值短路，请求体
  字节不变，行为与现状完全一致；
- 带 tools 的请求：function_calling 能力位过滤照旧（既有行为）。

## 异常场景 & 业务错误码

| 场景 | 错误表现 | 业务表现 |
| ---- | -------- | -------- |
| body 缺 model / 非法 JSON | 400（既有） | 拦截在改写之前，行为不变 |
| 改写时 JSON 解析失败（不应发生） | ERROR 日志 + 降级原样转发 | 不因治理改写组件故障拒绝模型调用；降级计数告警 |

## 数据约束

- 只允许改写请求体**顶层 `model` 字段**；tools / messages /
  response_format / stream_options 等一律不动；
- 改写后的请求体必须与原请求体**语义等价**（JSON deep-equal，除 model 外）；
- 响应体零改写；改写结果不落任何存储 / 日志 / 审计。

## 权限与数据隔离

- 无新增（复用既有 X-Internal-Token 信任链与 X-User-Id 计量主体归属）。

## 并发与重试规则

- 每次转发尝试独立改写（改写结果不跨候选缓存复用）；
- 响应字节一旦下发（流式首 chunk 之后）禁止重试与切换（既有
  consumer_rule 照旧）。

## 业务容量约束

- 每次尝试一次 JSON 解析 + 序列化（百 KB body 毫秒级），计入候选
  timeout 预算；超 1MB 的 body 观察 P95 后再决定是否加解析缓存。

## 验收用例（测试要点）

✅ 正向用例

- 别名请求到达上游时 `model` == 候选 1 的 upstream_model；
- SWITCHABLE 切换后，第二上游收到的 `model` == 候选 2 的 upstream_model。

🔄 边界用例

- model 与 upstream_model 同值 → 转发 body 与请求体**字节相同**；
- 改写后 body 解析比较：除 model 外与原请求 deep-equal；
- 带 tools 请求的能力位过滤行为不回退。

❌ 异常用例

- 改写解析失败 → 降级原样转发 + ERROR 日志（上游行为等同现状）。

## 兼容与灰度规则

- 存量（model = 真实厂商模型名）调用行为**零变化**（同值短路）；
- 新任务别名 = 新增 etcd 策略键，逐别名灰度；
- 契约 consumer_rules 增补第三例外，契约版本 1→2，生产 / 消费两侧
  断言测试同步更新。

## 业务埋点与告警指标

- 改写降级计数（model_rewrite_degraded）——出现即告警（说明有非法
  请求体穿透到转发层）；
- 任务维度用量 / 成本：账本既有 model_code 维度直接下钻，无需新指标。

## 规格备注

- 别名集是**运营约定**，可按任务粒度扩展（如再拆槽位填充、摘要别名）；
  本规格固定的是「别名 → 候选链 → upstream_model 改写」的机制；
- 大模型档临床结论类候选 `fallback_allowed=false` 防静默降级
  （沿用契约既有约定，`med-compose` 同规则）；
- `stream_options.include_usage` 补充例外为契约既有规则，本次不实现
  也不取消（单独跟踪）。
