# 开发任务清单：add-llm-task-model-routing

- **变更**：add-llm-task-model-routing ｜ **状态**：已完成（待评审归档）
- **上游**：proposal.md → specs/agent-gateway/llm-model-routing/spec.md → design.md
- **TDD 纪律（强制）**：先写失败测试（红）→ 确认失败原因正确 → 写最小实现（绿）→ 勾选。

## 0. 契约：第三例外（model 改写）

- [x] 0.1 测试（红）：两侧 `LlmPolicyContractTest`（agent-gateway 生产侧 +
      llm-proxy 消费侧，加载同一份 `contracts/llm-policy.json`）断言
      consumer_rules 含「转发时把顶层 model 改写为当前候选 upstream_model；
      同值不触碰请求体字节」——先改断言，确认跑红
- [x] 0.2 实现（绿）：契约文件 `version` 1→2 + consumer_rules 增补第三例外，
      两侧测试转绿

## 1. 数据面：model 字段改写

- [x] 1.1 测试（红）：扩展 `LlmProxyServiceFailoverTest` 的
      `RecordingUpstreamClient` 记录转发 body——别名（model ≠ upstream_model）
      请求到达候选 1 上游时，body 的 `model` == 候选 1.upstream_model
- [x] 1.2 测试（红）：SWITCHABLE（404）切换候选后，候选 2 上游收到的
      body `model` == 候选 2.upstream_model（跨厂商各家收各家名）
- [x] 1.3 测试（红）：同值短路——model == 候选.upstream_model 时，
      转发 body 与请求体**字节相同**（存量调用零影响）
- [x] 1.4 测试（红）：语义等价——改写后的 body 解析比较，除顶层 model
      外与原请求 deep-equal（tools / messages / response_format 原样）
- [x] 1.5 实现（绿）：新增 `ModelRewriter`（Jackson readTree → 仅 set 顶层
      model → 序列化；同值短路返回原 body；解析失败 ERROR 日志 + 原样返回），
      在 `LlmProxyService.forward` 接入（每次尝试按当前候选执行）
- [x] 1.6 javadoc：`UpstreamClient` / `LlmProxyService` / `LlmChatController`
      的「请求体原样透传」描述补充第三例外（仅 model 字段，同值零接触）

## 2. 种子策略与文档

- [x] 2.1 种子注册：`deploy/` 新增脚本（或 README curl 示例）注册两个任务
      语义别名——`intent-lite`（小模型档，flash 级候选链，跨厂商 fallback）
      与 `med-reasoning`（大模型档，max 级候选链，`fallback_allowed=false`
      防静默降级）；价目随候选登记
- [x] 2.2 文档：README 模型路由说明补「任务语义别名」约定（轻决策 →
      小模型档别名；深度推理 → 大模型档别名；换档位 = 控制面改候选链），
      附 YiBot 接入指引（调用点只换 model 别名）

## 3. 回归

- [x] 3.1 `./mvnw -pl dubhe-llm-proxy test` 全绿（62 + 新增）
- [x] 3.2 `./mvnw -pl dubhe-agent-gateway test` 全绿（151 + 契约新断言）
- [x] 3.3 OpenSpec 校验（变更工件齐全：proposal / specs / design / tasks）

## 任务备注

- YiBot 侧换别名在另一仓库执行，不在本清单勾选范围；
- 种子 SKU（qwen3.8-flash / glm-4-flash / qwen3.8-max）为示例，
  注册时可按运营决策替换；
- `stream_options.include_usage` 契约例外为既有规则，本次不实现不取消。
