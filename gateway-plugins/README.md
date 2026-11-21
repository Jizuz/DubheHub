# gateway-plugins（APISIX 数据面自研 Lua 插件）

按 `openspec/changes/add-agent-gateway/design.md` §1 的插件清单实施：
jwt-scope-auth / prompt-guard / payload-validate / gov-ratelimit /
scope-authz / credential-inject / sse-governance / mask-json / obs-trace。

## 目录

- `src/`：插件源码（纯 Lua 模块，业务逻辑与 APISIX API 解耦，便于单测）
- `tests/`：测试（busted 优先；无 busted 时用 `tests/run.lua` 极简运行器）

## 运行测试

```sh
# 优先 busted
busted tests/

# 无 busted 环境的兜底（lua 5.4 内置）
lua tests/run.lua
```
