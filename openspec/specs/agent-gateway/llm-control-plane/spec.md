# 规格：统一控制面内的 LLM 治理域

## 能力概述

LLM 治理（模型注册表与候选链、用量账本、llm 策略下发、管理动作审计汇链）
作为 **dubhe-agent-gateway 统一控制面的产品域之一**运行：与 agent 治理
同进程、同数据库连接、同一条审计哈希链、同一套 `/internal/*` 内网隔离；
产品域边界由包路径（`com.dubhehub.agentgateway.llm.*`）承载，
对数据面（dubhe-llm-proxy）的**对外契约零变化**。

## 业务前置条件

- 统一控制面已部署并可访问 `dubhe_hub` 库（Flyway 含 V4 LLM 表迁移）；
- dubhe-llm-proxy 的用量上报地址与内部令牌已对齐统一控制面
  （`llm-proxy.usage.base-url` 指向控制面端口，token 与
  `internal.access.token` 同源）。

## 输入定义

沿用 dubhe-llm 既有输入，无变化：

| 名称 | 类型 | 是否必填 | 说明 |
| ---- | ---- | -------- | ---- |
| model_code | 字符串 | 是 | 业务语义别名（治理维度） |
| provider / upstream_model / base_url / credential_id | 字符串 | 是 | 厂商实现细节 |
| capabilities | JSON 数组字符串 | 否 | 已知能力位集合内 |
| candidate（seq / timeout_ms / quality_tier 等） | 结构 | 是 | 候选链节点 |
| usage（request_id / uid / model_code / tokens…） | 结构 | 是 | 用量上报载荷（仅元数据，不含 prompt/正文） |

## 输出定义

| 名称 | 类型 | 说明 |
| ---- | ---- | ---- |
| 模型/候选管理结果 | 实体 + ok/error 报文 | 与既有报文结构一致 |
| llm 策略 JSON | 契约报文 | etcd 键 `/dubhehub/llm_gateway/policy/{model_code}`，契约 `contracts/llm-policy.json` |
| 用量记录 | 账本行 | request_id 幂等 |
| 审计行 | 哈希链节点 | 落在 `t_audit_log` 的 `llm-admin` 分片 |

## 主流程（正向链路）

1. 管理员经 `/internal/llm/models` 注册模型（统一控制面进程内处理，
   `InternalAccessFilter` 先行校验 IP 白名单与内部令牌）；
2. 注册/变更动作进程内直调 `AuditService`，以 `llm-admin` 分片追加
   审计行（进入与 agent 域同一条哈希链）；
3. 变更触发策略重建与发布（etcd CAS 或内存实现，随 `dubhehub.etcd.enabled`）；
4. dubhe-llm-proxy 从 etcd watch 策略、按策略路由调用；
5. dubhe-llm-proxy 把用量元数据上报 `/internal/llm/usage/report`（带
   `X-Internal-Token`），控制面按 request_id 幂等落账。

## 分支场景

- 同一 model_code 重复注册 → 400「已存在」+ 审计留痕（result=0）；
- 未知能力位 / 非法 timeout → 400，不落库；
- 厂商模型下线/改名 → 只改别名映射与候选链，业务侧零改动；
- etcd 关闭（开发/测试） → 策略发布走内存实现，行为等价；
- 数据面重传同一 request_id 用量 → 幂等命中（created=false），不重复计费。

## 异常场景 & 业务错误码

| 场景 | 错误表现 | 业务表现 |
| ---- | -------- | -------- |
| 非白名单 IP / 缺内部令牌访问 `/internal/llm/*` | 403 / 401（`InternalAccessFilter`） | 与 agent 域端点同一拒绝语义 |
| 审计写入失败 | 仅记日志 | 管理动作主流程不被阻断（既有语义） |
| 策略发布 CAS 失败（旧版本） | 返回不接受 | 以库中最新状态为准重建，不发布旧覆新 |
| 用量上报缺 request_id / uid / model_code | 400 | 数据面 fire-and-forget，不影响模型调用 |

## 数据约束

- `t_llm_model` / `t_llm_candidate` / `t_llm_price` / `t_llm_usage` 结构与
  dubhe-llm 既有定义完全一致（V4 = 原 V1 原样搬入，`CREATE TABLE IF NOT EXISTS`）；
- 迁移历史统一记录于 `agent_gw_flyway_history`；已由 `llm_flyway_history`
  建过表的环境，V4 幂等空跑、数据零丢失；
- 用量幂等键 `uk_request` 语义不变；审计行遵循 audit-S4（不可删除、链式哈希）。

## 权限与数据隔离

- `/internal/llm/*` 与 `/internal/audit/*`、`/internal/agent/*` 等同受
  `InternalAccessFilter` 约束（**由既有「部署约定」升级为代码保证**）；
- LLM 管理审计独立分片 `llm-admin`，不与其它写入方争抢 `(shard_id, seq)`；
- LLM 域**不接触凭证明文**：`credential_id` 仅是引用，取用仍由数据面
  经 `/internal/credential/get` 实时完成（D5 铁律不放宽）；
- vault/KMS 依赖不进入 llm 包。

## 并发与重试规则

- 模型注册、候选登记、用量上报均幂等或可安全重试（语义不变）；
- 策略发布为版本 CAS（新版本严格大于现存版本才接受），防旧覆新；
- 审计追加为分片单写者串行（`llm-admin` 分片内 seq 单调），合并后写者
  仍是同一段代码（单进程内直调），无并发新增面。

## 业务容量约束

- 沿用 dubhe-llm 既有约束（listRecent 上限 200 条等），无新增约束；
- 统一控制面整体容量评估：LLM 管理面为低频操作（注册/候选变更），
  用量上报为异步 fire-and-forget——两者对控制面热路径（凭证取用、
  签发）的资源挤占可忽略；上线后观察连接池水位即可。
