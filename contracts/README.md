# 跨应用契约（Cross-Application Contracts）

本目录存放**跨进程、跨语言**的数据契约。这些契约的两端由不同代码实现，
彼此之间**没有编译期约束**——只能靠约定与测试保证一致。

## 为什么需要本目录

DubheHub 内存在三处「同一份数据、由两个语言栈各自实现」的隐性契约：

| 契约 | 生产方 → 消费方 | 两端语言 | 失效后果 |
| ---- | ---------------- | -------- | -------- |
| `agent-token.json` | `AgentTokenIssuer`（Java）→ `jwt_scope_auth.lua`（Lua） | Java / Lua | agent-token 全线验签失败 → 所有 MCP 调用 401 |
| `policy.json` | `GatewayConfigSyncService`（Java）→ `policy_cache.lua`（Lua） | Java / Lua | 策略**静默失效** → 限流/熔断/Scope 全部退化为默认值（不报错，最难发现） |
| `llm-policy.json` | 统一控制面 `llm` 域（Java）→ `dubhe-llm-proxy`（Java） | Java / Java | 模型路由/容灾/限流策略失效 |

契约一旦破裂，**不会编译失败、不会启动失败**，只会在运行时静默降级。
因此本目录的作用是：**把契约从「靠 review 保证」升级为「靠测试保证」**。

## 约定

1. **契约文件是唯一事实源**。生产方与消费方的代码都不得自行硬编码契约中的
   字段名、算法名与结构——两侧测试都必须加载本目录的文件来断言。
2. **契约变更必须同仓同 PR**。修改任一契约文件时，必须同时更新受影响侧的
   消费代码与测试，并在 PR 描述中点名受影响的应用。
3. **新增字段向后兼容**。消费方实现必须容忍未知字段（Lua 侧 `policy_cache`
   已如此）；删除或改名字段属于破坏性变更，需同步升级两端。

## 各契约的断言方

| 契约 | 断言测试 |
| ---- | -------- |
| `agent-token.json` | `dubhe-agent-gateway/src/test/.../authz/AgentTokenContractTest.java`（签发侧）<br>`gateway-plugins/tests/agent_token_contract_test.lua`（验签侧） |
| `policy.json` | `dubhe-agent-gateway/src/test/.../authz/PolicyContractTest.java`（下发侧）<br>`gateway-plugins/tests/policy_contract_test.lua`（消费侧） |
| `llm-policy.json` | `dubhe-agent-gateway` `llm/policy/LlmPolicyContractTest`（下发侧）<br>`dubhe-llm-proxy` `policy/LlmPolicyContractTest`（消费侧） |

## 与未来拆仓的关系

本目录是**为拆仓预置的关键资产**：拆仓后，两个仓各自持有一份本目录的副本
（通过 git submodule 或制品库分发），两侧测试**仍然能独立校验契约**——
即「拆的是目录，不是契约」。

详见 `LLM网关设计方案.md` §15。
