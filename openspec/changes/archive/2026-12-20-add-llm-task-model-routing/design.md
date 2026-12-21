# 技术方案：任务分级模型路由

## 上下文

关联提案、spec：`proposal.md`、`specs/agent-gateway/llm-model-routing/spec.md`。
现状代码路径：`LlmChatController.extractModel`（取 body.model 作 modelCode）
→ `LlmPolicyResolver.resolve`（etcd watch + 缓存）→ `LlmProxyService.forward`
（body 原样透传）→ `UpstreamClient.post`（仅注入 Authorization）。
候选的 `upstream_model` 目前只用于用量上报与注册表同步，**从未参与请求体**。

## 目标 & 非目标

✅ 技术目标

- 只改写请求体顶层 `model` 一个字段，且同值短路（存量零影响）；
- 每次转发尝试按「当前候选」改写（跨厂商切换正确）；
- 契约 consumer_rules 增补第三例外，两侧断言测试同步；
- 改写组件故障降级为现状行为（原样转发 + 告警），不拒绝业务调用。

❌ 本次不做的技术改造

- 不做代理侧任务路由表 / 内容启发式分类（见选型对比）；
- 不改响应体、不做请求体缓存、不做 stream_options 补充；
- 不动控制面 Java 代码与数据库 schema。

## 方案选型与对比

- **方案A（选定）：任务语义 model_code 别名 + 转发时改写 upstream_model**
  - 优点：复用既有治理抓手（model_code 即治理维度：候选链 / 限流 /
    熔断 / 价目 / 计量全按别名隔离）；控制面零代码改动（注册 API 已有）；
    计量天然按任务维度归因；换档位 / 换供应商 = 改该别名候选链，业务零
    改动；与文档 §9.5「治理抓手是模型别名」完全一致；
  - 缺点：调用方需按调用点声明别名——但 §9.5 本就设计 YiBot「只换
    base_url 与 model 别名、with_structured_output / bind_tools 零改动」，
    不声明别名则退化为现状（直写厂商名，同值短路零影响）。
- **方案B：代理侧任务路由表（`X-Task-Type` 头 → task→model_code 新契约）**
  - 否决：task→model_code→candidates 两层间接，与 model_code 概念重复；
    调用方仍需发任务信号（成本等价于直接声明别名）；多一份 etcd 契约
    要维护 watch / 缓存 / 版本兼容。
- **方案C：内容启发式自动分类（按 tools / 上下文长度等特征选模型）**
  - 否决：医疗场景「推理被误判为轻决策 → 路由 flash 档」不可审计、
    不可回溯；分类判据无法验收；本质是把路由决策交给不可解释的启发式。
- 最终选型：**方案A**。

## 架构设计

```
POST /v1/chat/completions   body.model = "intent-lite"（任务别名）
  → LlmChatController.extractModel                 （既有）
  → LlmPolicyResolver.resolve("intent-lite")       （既有：watch + 缓存）
  → LlmProxyService.invoke
      attempt → 能力位过滤 → 熔断 → 限流 → 凭证实时取用   （既有）
      forward(candidate):
        ① ModelRewriter.rewrite(body, candidate.upstreamModel())   ← 新增
           - body 顶层 model == upstreamModel → 返回原 body（同值短路）
           - 否则 Jackson readTree → 只 set 顶层 model → 序列化
           - 解析失败 → ERROR 日志 + 返回原 body（降级）
        ② UpstreamClient.post(candidate.baseUrl, rewrittenBody, secret, timeout)
      失败分类 → 同候选重试（改写结果同值可复用）/
                 切换候选（下一候选重新改写）                  （既有）
  → 响应原样返回；计量 model_code=别名 + upstream_model=真实   （既有）
```

改写点放在 `forward()`（每次尝试执行）而非 `invoke()` 入口：候选切换后
必须按新候选的 upstream_model 重新改写——这是跨厂商容灾正确性的关键。

## 存储设计

### MySQL 表变更

无。任务别名 / 候选 / 价目走既有 `t_llm_model` / `t_llm_candidate` /
`t_llm_price`（注册 API 既有）。

### Redis 缓存设计

无（策略缓存既有；改写结果为请求内存态，不缓存）。

## 接口契约

- `contracts/llm-policy.json`：`version` 1→2；`consumer_rules` 增补：
  「转发时必须把请求体顶层 `model` 字段改写为当前候选的 `upstream_model`；
  二者同值时不得触碰请求体字节」；
- 两侧 `LlmPolicyContractTest`（agent-gateway 生产侧 + llm-proxy 消费侧，
  加载同一份契约文件）断言同步。

## 异步流程设计

无。

## 分布式事务 & 一致性策略

无跨系统事务。改写只发生在转发路径内存中，不落库、不落日志、不落审计。

## 限流、熔断、降级（Sentinel）

- 每任务别名独立 rpm / tpm / 熔断参数（策略按 model_code 下发，天然隔离）；
- 改写组件解析失败 → 降级原样转发 + ERROR 日志（治理改写不阻断业务调用）；
- 小模型档别名可配更高 rpm（轻决策并发量大、单价低），注册时运营决策。

## 数据迁移 & 灰度策略

1. 契约 v2 + 两侧断言测试先行合入（纯断言，无运行时行为变化）；
2. 数据面改写上线：同值短路保证存量调用字节级零影响；
3. 控制面注册种子别名（先 `intent-lite` 验证，后 `med-reasoning`，
   各配跨厂商候选链）；
4. YiBot（另一仓库）逐调用点把 model 换为对应别名。

## 风险点、降级、回滚方案

| 风险 | 影响等级 | 降级方案 | 回滚方式 |
| ---- | -------- | -------- | -------- |
| JSON 再序列化语义等价性（数字精度 / 键序） | 中 | Jackson JsonNode 保 token 精度、ObjectNode 保插入序；测试断言 deep-equal | 回滚 `forward` 中 `ModelRewriter` 调用点（单点） |
| 大 body 解析性能（>1MB） | 低 | 百 KB 毫秒级，计入候选 timeout 预算；P95 监控 | 同值短路路径不受影响 |
| 调用方依赖响应 model 回显等于请求别名 | 低 | LangChain 客户端不校验响应 model；契约不改响应 | — |
| 改写破坏结构化输出（tools / response_format） | 高 | 只动 model 字段 + deep-equal 断言 + 既有 62 项代理测试全绿门槛 | 单点回滚调用点 |

## 监控、日志、告警

- `model_rewrite_degraded`（解析失败降级计数）：> 0 即告警；
- 任务维度用量 / 成本：账本既有 model_code 维度直接下钻（如
  intent-lite 的月成本、rpm 峰值），无需新埋点。

## 测试方案（TDD，先红后绿）

- 红（`LlmProxyServiceFailoverTest`，扩展 `RecordingUpstreamClient`
  记录转发 body）：
  1. 别名请求到达候选 1 上游时 `model` == 候选 1.upstream_model；
  2. SWITCHABLE 切换后，候选 2 上游收到 `model` == 候选 2.upstream_model；
  3. 同值短路：model == upstream_model 时转发 body 与请求体字节相同；
  4. 语义等价：改写后 body 解析比较，除 model 外 deep-equal。
- 红（契约）：两侧 `LlmPolicyContractTest` 断言 consumer_rules 含
  model 改写规则 → 更新契约 v2 转绿。
- 回归门槛：`dubhe-llm-proxy` 全绿、`dubhe-agent-gateway` 全绿。

## CR 评审检查清单（blocker / 建议项）

🔴 阻断项

- 是否只改写顶层 model 字段（deep-equal 断言在测试中体现）；
- 同值是否短路（字节不变，存量零影响）；
- 每次尝试是否按当前候选改写（切换语义）；
- 响应是否零改写；
- 解析失败是否降级 + 告警（不拒绝调用）；
- 契约两侧断言是否同步。

🟡 优化建议项

- per-request 解析缓存（P95 超标再做）；
- 别名粒度细分（槽位填充 / 摘要独立别名）。

## 上线步骤

1. 契约 v2 + 两侧测试合入；
2. 数据面发布（同值短路 = 存量零影响）；
3. 注册种子别名（先 lite 档验证闭环，再 reasoning 档）；
4. YiBot 逐调用点换别名（另一仓库排期）。

## 方案备注

- `upstream_model` 为契约必填字段，解析层已校验，不设兜底；
- 种子示例 SKU（`qwen3.8-flash` / `glm-4-flash` / `qwen3.8-max`）沿用
  既有测试样例，注册时可按运营决策替换——规格固定机制，不固定 SKU。
