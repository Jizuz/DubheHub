# 开发任务清单：add-business-route-shared-credential

- **变更**：add-business-route-shared-credential ｜ **状态**：开发中
- **上游**：proposal.md → specs/agent-gateway/shared-credential/spec.md → design.md
- **TDD 纪律（强制）**：先写失败测试（红）→ 确认失败原因正确 → 写最小实现（绿）→ 勾选。

## 0. 插件：auth 模式注入共享凭证

- [x] 0.1 测试（红）：auth 模式用例——业务请求到达上游时携带共享凭证头；外部伪造的身份头被网关值覆盖；未配置凭证的路由不注入任何凭证头（busted，\`gateway-plugins/tests/apisix_auth_mode_test.lua\`）
- [x] 0.2 实现（绿）：\`access_auth\` 阶段复用 \`credentials_loader\` + \`credential_inject\` 注入；未配置 \`cred_id\` 时不注入（行为不变）
- [x] 0.3 测试（红）：注入失败（loader 返回非法凭证 / inject 失败）→ 拒绝转发（502），上游未被调用
- [x] 0.4 实现（绿）：注入失败 fail-safe 拒绝（错误码 \`CRED_INJECT_FAILED\`），不转发上游
- [x] 0.5 测试（红）：请求结束后插件内不再持有凭证明文（\`ctx._req_view.headers\` 与 \`ctx._secrets\` 已清）
- [x] 0.6 实现（绿）：复用既有 \`log\` 阶段即焚路径，确认 auth 模式注入的凭证同样被清除

## 1. 路由：指向 RAG 引擎

- [x] 1.1 \`deploy/register_prod_routes.sh\` 新增 R26：\`/rag/api/*\` → \`RAG_ENGINE_UPSTREAM\`，mode=auth，配 \`cred_id\`（先留空可灰度）
- [x] 1.2 \`deploy/register_routes.sh\`（开发态）同步新增对应路由
- [x] 1.3 文档：README 路由表补 R26；补「金库登记 RAG 引擎共享凭证」的部署前置说明

## 2. 回归

- [x] 2.1 插件测试全绿（busted）；既有 MCP 路径用例不回退
- [x] 2.2 控制面测试全绿（本变更不触碰控制面）
- [x] 2.3 OpenSpec 校验通过

## 任务备注

- 头名沿用 \`X-MCP-Token\`（RAG 引擎侧已按此实现）；
- 金库登记 RAG 引擎凭证是**部署前置**，不在代码变更内。
