# 提案：任务分级模型路由——model_code 别名端到端闭环（add-llm-task-model-routing）

## 背景动因

需求：**不同任务使用不同推理模型**——意图识别、工具调用选择等轻决策任务用
小模型（快、省、可并发），复杂推理用大模型。

现状有两个缺口，使这个天然诉求落不了地：

1. **model_code 别名端到端闭环断裂**：治理抓手 model_code（业务语义别名）
   目前只在「取策略」一层生效——`LlmProxyService.forward()` 把请求体
   **原样透传**（仅注入 Authorization），上游收到的是调用方写的字符串，
   而非候选的 `upstream_model`。后果：
   - 调用方一旦用语义别名（如 `intent-lite`），厂商侧收到不存在的模型名
     → 404。别名治理形同虚设，业务被迫继续裸写厂商模型名——「换供应商
     不动业务代码」退化回收口前的状态；
   - 候选链跨厂商切换（dashscope → zhipu）后，第二家收到的仍是请求体里
     原样的 model 字符串 → **容灾链路同样 404**，候选切换对跨厂商场景无效。
2. **任务分级约定未固化**：平台没有把「任务类型 → 模型档位」固化为别名
   约定与种子策略；意图/工具调用点与推理点各自用什么模型完全靠业务自觉，
   无法集中治理（限流 / 价目 / 熔断 / 成本归因都缺任务维度抓手）。

## 当前现状

- `LlmChatController`：取 body.model → `LlmPolicyResolver.resolve(modelCode)`
  （etcd `/dubhehub/llm_gateway/policy/{modelCode}`，watch + 本地缓存）→
  `LlmProxyService.invoke`；
- `UpstreamClient.post`：body 原样透传 + Authorization 注入（方案 D2）；
  契约 `consumer_rules` 现允许两个例外：注入 Authorization、补
  `stream_options.include_usage`；
- 控制面 llm 域已具备：模型注册（`/internal/llm/models`）、候选链、价目、
  策略 etcd 发布（version 防旧覆新）、用量账本（request_id 幂等，含
  model_code 与 upstream_model 双维度）；
- 能力位过滤已存在：带 tools 的请求只路由到 capabilities 含
  function_calling 的候选。

## 目标与非目标

✅ 本次目标（可验证、本次必须落地）

1. 转发时把请求体**顶层 `model` 字段**改写为**当前候选**的 `upstream_model`
   （D2 的受控最小例外；二者同值时字节零接触）；
2. 契约 `consumer_rules` 增补第三例外，两侧契约断言测试同步（契约 v1→v2）；
3. 固化**任务语义别名**约定，控制面注册种子策略：小模型档（意图识别 /
   工具选择等轻决策）与大模型档（深度推理，临床结论类候选
   `fallback_allowed=false` 防静默降级）；
4. 计量按 model_code（= 任务别名）维度归因——账本既有字段直接下钻，
   不加新字段。

❌ 非目标（明确本次不做）

- 不做代理侧任务路由表（`X-Task-Type` 头 + task→model_code 映射契约）
  ——与 model_code 治理抓手概念重复，调用方仍需发信号；
- 不做内容启发式自动分类——医疗场景「推理被误判为轻决策 → 路由到
  flash 档」不可审计、不可回溯；
- 不改响应体（含上游回显的 model 字段，原样返回）；
- 不改 APISIX 插件链、不动 MCP 路径、不动控制面 Java 行为、不动数据库 schema；
- YiBot 侧按调用点换 model 别名属**另一仓库**（§9.5 已设计为零结构改动），
  不在本变更范围。

## 能力清单

### 新增能力

- `agent-gateway/llm-model-routing`: 任务分级模型路由（model_code 别名解析
  + upstream_model 转发改写 + 任务档位治理约定）。

### 修改已有能力

- 无（`agent-gateway/llm-control-plane` 的注册/发布/账本行为零变化；
  契约 consumer_rules 增补由本变更 spec 覆盖）。

## 纳入范围 / 排除范围

### 纳入范围

- `dubhe-llm-proxy` 数据面：`ModelRewriter`（model 字段改写）及其在
  `LlmProxyService.forward` 的调用点（每次尝试按当前候选）；
- `contracts/llm-policy.json`：consumer_rules 第三例外 + 版本号 1→2；
- 两侧契约断言测试（agent-gateway 生产侧 + llm-proxy 消费侧）；
- 种子策略脚本 / 文档：任务语义别名注册示例（lite / reasoning 两档）；
- README 模型路由说明补充任务别名约定与接入指引。

### 排除范围

- YiBot 仓库（调用点换别名）；
- gateway-plugins（模型调用不经 APISIX 插件链）；
- 控制面 Java 代码、Flyway 迁移、etcd 键结构。

## 验收演示

- curl 以别名 `intent-lite` 调 `/v1/chat/completions`：桩件证明候选 1
  上游收到 `model: "qwen3.8-flash"`；候选 1 返回 404 切换后，候选 2
  上游收到 `model: "glm-4-flash"`（各家收各家名）；
- 存量「直写厂商模型名」的调用：转发 body 与请求体**字节相同**
  （同值短路，零影响）；
- 用量账本：`model_code=intent-lite`、`upstream_model=qwen3.8-flash`
  双维度落账，任务维度成本可直接下钻。
