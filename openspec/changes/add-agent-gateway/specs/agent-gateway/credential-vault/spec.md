# 信封加密凭证托管 业务规格

- **变更**：add-agent-gateway ｜ **能力路径**：agent-gateway/credential-vault
- **状态**：待评审 ｜ **类型**：ADDED（新能力）
- **上游**：proposal §2.2；《Agent网关方案》V1.1 §6.2.3 / §6.3.2 / §8.3 / §10.4 / §9.2.2 / §13

## ADDED Requirements

### Requirement: 凭证信封加密存储

凭证 SHALL 以信封加密（Envelope Encryption）落库：KMS 生成数据密钥（data key），凭证以 data key 加密为 `secret_cipher`，data key 以 KMS CMK 加密为 `encrypted_data_key`，连同 `kms_key_id`、`key_version` 存入 t_credential；数据库中 SHALL NOT 存在任何凭证明文。

#### Scenario: 凭证注册入库全密文
- **GIVEN** 管理员通过控制面录入某 MCP Server 的访问凭证（明文已知）
- **WHEN** 凭证保存完成
- **THEN** t_credential 对应记录含 secret_cipher（密文）、encrypted_data_key、kms_key_id、key_version 四类密钥材料字段；对整库按明文凭证值检索为零命中

### Requirement: data key 内存持有与热路径零 KMS

data key SHALL 仅在控制面进程内存中持有（TTL 到期重取）；`POST /internal/credential/get` SHALL 以内存 data key 解密返回明文，凭证读取热路径 SHALL 零 KMS 交互；明文 SHALL NOT 缓存、SHALL NOT 落任何日志。

#### Scenario: credential/get 内存解密且零 KMS 调用
- **GIVEN** 控制面启动后 data key 已加载进内存（KMS 调用计数为 N）
- **WHEN** 网关调用 `POST /internal/credential/get`（credId=cred-1001）100 次
- **THEN** 100 次均返回正确明文，期间 KMS 调用计数保持 N（零新增），P99 耗时在内存解密量级

#### Scenario: 凭证明文不缓存不落日志
- **WHEN** 任意次数 credential/get 调用后检查控制面日志、APISIX 日志与两侧进程缓存
- **THEN** 按明文凭证值全文检索，日志与缓存均为零命中

#### Scenario: KMS 短暂故障不影响存量调用
- **GIVEN** data key 已在控制面内存且未过 TTL
- **WHEN** KMS 服务中断 5 分钟，期间网关持续调用 credential/get
- **THEN** 全部调用正常返回；仅在 data key TTL 重取或新凭证写入时才感知 KMS 故障（明确报错、不静默降级）

### Requirement: 双版本轮换与后台重加密

密钥轮换 SHALL 支持双版本平滑过渡：新版本生效后新写入凭证用新版本加密；存量旧版本凭证 SHALL 由后台任务重加密至新版本；重加密期间旧版本凭证 SHALL 可正常读取；轮换全程 SHALL 无需停机。

#### Scenario: 密钥轮换平滑过渡
- **GIVEN** 当前 key_version=v1，库中存在 100 条 v1 凭证
- **WHEN** 管理员发起轮换至 v2
- **THEN** 新注册凭证以 v2 加密落库；存量 v1 凭证在被后台重加密前仍可正常 credential/get；后台重加密完成后全部记录 key_version=v2 且明文可解密一致；全程无停机、无调用失败

### Requirement: 凭证吊销

已吊销凭证的 credential/get 请求 SHALL 被拒绝，并触发审计与告警。

#### Scenario: 吊销后读取被拒
- **GIVEN** 凭证 cred-1001 已被管理员吊销
- **WHEN** 网关调用 credential/get（credId=cred-1001）
- **THEN** 控制面返回标准化拒绝错误，写审计记录并发出凭证读取异常告警

### Requirement: 控制面内网隔离

`/internal/*` 接口 SHALL 仅限内网访问（IP 白名单 + 内部 token），SHALL NOT 暴露外网。

#### Scenario: 外网访问内网接口被拒绝
- **WHEN** 来自外网地址的请求访问 `/internal/credential/get` 或 `/internal/authz/check`
- **THEN** 请求在网络层/应用层被拒绝，返回标准化错误，写审计
