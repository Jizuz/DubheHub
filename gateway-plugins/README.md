# gateway-plugins（APISIX 数据面自研 Lua 插件）

按 `openspec/changes/add-agent-gateway/design.md` §1 的插件清单实施：
jwt-scope-auth / prompt-guard / payload-validate / gov-ratelimit /
scope-authz / credential-inject / sse-governance / mask-json / obs-trace。

## 目录

- `src/`：插件源码（纯 Lua 模块，业务逻辑与 APISIX API 解耦，便于单测）
- `tests/`：测试（busted 优先；无 busted 时用 `tests/run.lua` 极简运行器）

## 运行测试

**必须从 `gateway-plugins/` 目录运行**（测试以模块根为路径基准）：

```sh
cd gateway-plugins

# 优先 busted
busted tests/

# 无 busted 环境的兜底（lua 5.4 内置）
lua tests/run.lua
```

### 路径基准约定

- 插件源码以**模块根**为基准：`package.path = package.path .. ";./src/?.lua"`。
  早期版本同时写死了 `../src/?.lua`（兼容从 `tests/` 目录运行），双基准会在
  拆仓时变成「改 24 处」——现统一为单基准，拆仓只需改一处。
- 跨应用契约以**仓根**为基准：`../contracts/*.json`（模块根的上一级）。
  拆仓后各仓根持有一份 `contracts/` 副本时，该相对路径**保持不变**。
- `tests/prod_route_contract_test.lua` 读取 `../deploy/register_prod_routes.sh`
  断言路由契约；拆仓时该断言需随 deploy 脚本一并迁移或改为指向独立仓副本。
