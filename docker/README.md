# DubheHub 全栈容器编排（docker/）

一套 `docker compose` 拉起 DubheHub 生态全栈：**DubheHub（agent-gateway +
llm-proxy）× HolaRAG × mcp-servers × veritas × user-center × YiBot** + 全部
中间件，端口遵循《万能医疗.md》附录 13.1。

```
浏览器 ──6080──▶ apisix ──┬─ /mcp/*        ─▶ mcp-servers(6400)  [nacos 发现]
                          ├─ /agent/v1/*   ─▶ agent-gateway(6090) [nacos 发现]
                          ├─ /llm/v1/*     ─▶ llm-proxy(6091)
                          ├─ /rag/api/*    ─▶ holarag(6300)
                          ├─ /portal,/admin─▶ yibot(6500)
                          └─ /oauth,/well-known ─▶ user-center(6200) [nacos 发现]

agent-gateway ─▶ 外部mysql(flyway) / redis / etcd ─▶ apisix(策略下发) / nacos
llm-proxy     ─▶ redis(共享态) / etcd(策略watch) / agent-gateway(凭证+用量)
veritas(6210) ─▶ es / qdrant / rocketmq / apisix(9091 指标抓取)
holarag       ─▶ 外部mysql / es(ik分词) / qdrant / rocketmq-proxy / minio / nacos
yibot         ─▶ 外部mysql(alembic) / redis / user-center(JWKS) / agent-gateway(MCP)
bootstrap     ─▶ agent-gateway(工具/凭证/令牌注册) + apisix(路由注册) 一次性

（外部mysql = 宿主/远端 MySQL 8.x 实例，不在容器栈内；
  地址 .env MYSQL_EXT_HOST，默认 host.docker.internal 即宿主实例）
```

## 目录结构

```
docker/
├── docker-compose.yml        # 全栈编排（infra + jobs + apps）
├── .env.example              # 环境变量模板（含 4 个 fail-fast 必填密钥）
├── README.md
├── build/                    # 所有 Dockerfile（主 context；业务仓经
│   │                         #   additional_contexts 以别名 app 注入，不侵入业务仓）
│   ├── Dockerfile.agent-gateway / llm-proxy / user-center / veritas
│   ├── Dockerfile.mcp-servers / holarag / yibot / elasticsearch
│   ├── yibot-requirements.txt # YiBot 依赖固化（仓内无 lockfile 的替代）
│   ├── yibot-entrypoint.sh    # agent-token 注入 + alembic + uvicorn
│   └── app.dockerignore       # 作用于命名上下文 app（排除 .venv 等）
├── apisix/config.yaml        # 由 deploy/apisix/config.yaml 派生（见下）
├── rocketmq/
│   ├── broker.conf           # brokerIP1=rocketmq-broker（容器网络关键）
│   └── init-topics.sh        # topics-init job：预建 4 topic（禁自动建题）
└── scripts/
    ├── bootstrap.sh          # 一次性引导（复用 deploy/ 三注册脚本）
    └── init-external-mysql.sh # 宿主执行：在外部 MySQL 建库建号（幂等）
```

## 快速开始

前置：Docker ≥ 24（compose v2，BuildKit）、8 GB+ 空闲内存、**宿主（或远端）
MySQL 8.x 实例**（本栈不内置 MySQL，4 应用外连，地址见 .env `MYSQL_EXT_HOST`）；
四个业务仓的工作副本位于 ../（HolaRAG、YiBot）与 ../../../JAVA/work/
（user-center、veritas、mcp-servers），即默认目录布局。

```bash
cd docker
cp .env.example .env

# 编辑 .env —— 4 个必填密钥（缺失则 up 直接 fail-fast）：
#   AGENT_GW_JWT_SECRET        网关根密钥 K（agent-token 签发/验签）
#   AGENT_GW_INTERNAL_TOKEN    控制面 /internal/* 内部令牌
#   MCP_GATEWAY_TOKEN          MCP 工具层 + HolaRAG 引擎鉴权（同值托管）
#   FEEDBACK_HASH_SALT         user-center 反馈哈希盐
# 可选：DASHSCOPE_API_KEY / ZHIPU_API_KEY（LLM + embedding 主备通道）

# MySQL 外置：先在宿主实例建库建号（幂等可重跑；root 密码取 .env）
sh scripts/init-external-mysql.sh

docker compose --profile apps up -d --build   # 全栈（首次 5~15 分钟）
docker compose logs -f bootstrap   # 观察一次性注册（1~3 分钟，含编译后启动）
```

首次 `up` 会按依赖链阻塞至 bootstrap 完成后整栈就绪（约 3~6 分钟，取决于
镜像缓存）。验证：

```bash
curl -i http://localhost:6080/                 # 网关入口（apisix 404 即通）
curl -i http://localhost:6500/healthz          # YiBot
docker compose --profile apps ps               # 全部 healthy / completed
```

## 混合开发模式（本地 IDE 跑应用）

compose **默认只起中间件 + APISIX + 一次性 init（12 个服务）**；8 个应用与
bootstrap 挂在 `apps` profile 下，加 `--profile apps` 才起全栈。开发期把
正在改的应用留在 IDE 本地跑、其余交给容器：

```bash
docker compose up -d            # 只起中间件 + APISIX（MySQL 已外置）

# 本地 IDE 启动要开发的应用（地址对齐见下表）；
# 应用起齐后，手动补 bootstrap 等价的注册（deploy/ 脚本均已环境化）：
PHASE=all ADMIN_URL=http://localhost:6082/apisix/admin \
  sh ../deploy/register_prod_routes.sh        # R27~R31 路由（APISIX admin 默认 key）
CP_URL=http://127.0.0.1:6090 \
  INTERNAL_TOKEN=$AGENT_GW_INTERNAL_TOKEN MCP_GATEWAY_TOKEN=$MCP_GATEWAY_TOKEN \
  YIBOT_HOST=host.docker.internal YIBOT_PORT=6500 \
  sh ../deploy/register_yibot_resources.sh    # 工具/凭证/token（回显 agent-token）
```

| 事项 | 处置 |
|------|------|
| 中间件地址 | 本地应用一律 `localhost:<port>`（6379/9200/6333/8848/12379/9876/9000/6080，见端口表） |
| MySQL | 本地应用用各仓默认 `127.0.0.1:3306`（同一外部实例；账号先跑 `scripts/init-external-mysql.sh`） |
| RocketMQ 直连 | .env 设 `BROKER_IP=host.docker.internal` 后 `docker compose up -d rocketmq-broker`（重启 broker 生效；本地应用走 gRPC 连 `localhost:8876` 则无需） |
| 路由 upstream 指本地应用 | `register_prod_routes.sh` 传 `YIBOT_HOST/...=host.docker.internal`（APISIX 在容器里，127.0.0.1 会指容器自身） |
| Nacos 服务发现回连 | 容器内 APISIX 经 Nacos 发现本地应用回连宿主 IP；失败时本地应用配 `spring.cloud.nacos.discovery.ip=host.docker.internal` |
| 密钥对齐 | 本地应用与 .env 同值：`AGENT_GW_JWT_SECRET / AGENT_GW_INTERNAL_TOKEN / MCP_GATEWAY_TOKEN` |
| 切回全栈 | `docker compose --profile apps up -d --build`；两种模式可共存（容器应用与本地应用经 Nacos 互相发现） |

## 端口清单（宿主侧）

| 端口 | 服务 | 说明 |
|------|------|------|
| 3306 | mysql（外部） | 外部实例 4 业务库（dubhe_hub/user/hola_rag/yibot）；栈不占宿主 3306 |
| 6379 | redis | 共享态（限流/熔断/session/checkpointer） |
| 8848/9848/9849 | nacos | 控制台 / OpenAPI / gRPC |
| 12379 | etcd | v3 API（apisix 配置源 + 策略下发） |
| 9200 | elasticsearch | 8.13.4 + infinilabs IK 分词 |
| 6333 | qdrant | REST（6334 gRPC 未映射） |
| 9876 / 10911* / 8876 | rocketmq | namesrv / broker* / proxy(gRPC 8081→8876) |
| 9000/9001 | minio | S3 / Console |
| 11434 | ollama | 备用 embedding（--profile ollama） |
| **6080** | **apisix** | **统一入口：/agent/v1/* /oauth/* /llm/v1/* /mcp/* /rag/api/* /portal/* /admin/*** |
| 6082 | apisix admin | Admin API + Dashboard（开发/e2e 用） |
| 6090 | agent-gateway | 控制面（内网直连，非 172.16/12 白名单即拒） |
| 6091 | llm-proxy | LLM 数据面（OpenAI 兼容 + 任务路由） |
| 6200 | user-center | AS / OIDC / 管理面 |
| 6210 | veritas | 观测与治理（指标/事件/自检） |
| 6300 | holarag | RAG 引擎管理面（/rag/api/*） |
| 6400 | mcp-servers | MCP 工具层（网关身份过滤） |
| 6500 | yibot | 多 Agent 编排（SSE 对话） |

\* broker 10911 已映射宿主（混合开发模式本地直连用；全栈模式下宿主侧空转无害）。

## 关键设计

1. **构建不侵入业务仓**：所有 Dockerfile 集中在 docker/build/，业务仓以
   `additional_contexts: app:<repo>` 命名上下文注入（DubheHub `..`、
   HolaRAG `../../HolaRAG`、YiBot `../../YiBot`、Java 仓
   `../../../JAVA/work/*`）。业务仓内零新增文件。
2. **固定子网 172.28.0.0/16**：落在 agent-gateway 控制面 allow-ips
   172.16.0.0/12 内 → apisix / llm-proxy / bootstrap 内网直连免改代码。
3. **APISIX 配置派生**：`docker/apisix/config.yaml` 由
   `deploy/apisix/config.yaml` 派生，仅 2 处差异（nacos 地址 → `nacos:8848`；
   prometheus export ip → `0.0.0.0` 供 veritas 抓取）。源文件更新后重跑：
   ```bash
   sed -e 's|http://host\.docker\.internal:8848|http://nacos:8848|' \
       -e 's|      ip: 127\.0\.0\.1|      ip: 0.0.0.0|' \
       deploy/apisix/config.yaml > docker/apisix/config.yaml
   ```
   （头部注释块需手工保留；挂载不带 :ro——APISIX 会回写 instance_id。）
4. **bootstrap 单一真源**：复用 `deploy/` 三个注册脚本（只读挂载），凭证
   API key 之外均由容器名/环境注入；agent-token 经共享卷注入 YiBot，
   **无需手工回填 .env**。脚本已环境化：`ADMIN_URL/ADMIN_KEY/YIBOT_HOST/
   YIBOT_PORT/AGENT_TOKEN_TTL_MINUTES`。
5. **RocketMQ 主题预建**：broker `autoCreateTopicEnable=false`，
   rocketmq-topics-init job 预建 4 topic（hola_rag_doc_change、
   hola_rag_chunk_index、veritas-metric-delta、veritas-metric-dlt）；
   brokerIP1 必须为容器名（默认注册宿主不可达 IP）。
6. **etcd 双版本**：镜像含 v2/v3（`ETCDCTL_API=3`；APISIX etcd3 模式），
   开 autocompaction 防历史膨胀。
7. **MySQL 外置**：栈内不跑 MySQL——agent-gateway / user-center / holarag /
   yibot 连外部实例（.env `MYSQL_EXT_HOST/PORT`，默认 `host.docker.internal`
   即宿主实例；Linux 由 compose 注入 host-gateway 解析）。
   `scripts/init-external-mysql.sh` 以 root 幂等建 4 库 + 4 最小权限账号
   （密码单一真源 .env）；业务表仍由各应用自建（Flyway / alembic / 自管）。
   收益：`down -v` 不清业务数据、复用既有实例；代价：先跑初始化脚本、
   实例须 MySQL 8.x + utf8mb4。
8. **Java 镜像统一模式**：maven builder（-pl 模块化构建）→ layertools 分层
   → eclipse-temurin-17-jre + 非 root(uid 10001)；mcp-servers 仓 pom 无
   spring-boot-maven-plugin → 构建期显式 `repackage` 补 fat-jar。
9. **YiBot 依赖固化**：仓内无 lockfile，`build/yibot-requirements.txt` 由
   `.venv pip freeze` 摘取直接依赖固化（升级须同步此文件）。

## 常用操作

```bash
# 观察引导（一次性注册：凭证/工具/模型/路由/令牌）
docker compose logs -f bootstrap

# agent-token 过期（默认 24h）后换新：
docker compose --profile apps run --rm bootstrap

# L2 在线裁决链路自检（MCP 工具经网关全链路）：
docker compose exec yibot python - <<'PY'
import os, httpx
r = httpx.post("http://apisix:6180/mcp/", headers={"Authorization":
    "Bearer " + os.environ["DUBHEHUB_AGENT_TOKEN"]}, timeout=30,
    json={"jsonrpc":"2.0","id":1,"method":"tools/list"})
print(r.status_code, r.text[:200])
PY

# 备用 embedding（离线向量链路）：
docker compose --profile ollama up -d ollama
# .env: OLLAMA_EMBEDDING_ENABLED=true 后 docker compose --profile apps up -d holarag

# 全量重置（容器数据卷 + 注册状态全部重来；外部 MySQL 数据不动，
# 业务表结构恢复由各应用 Flyway/alembic 幂等迁移承担）：
docker compose down -v && docker compose --profile apps up -d --build

# 停止（保留数据）：docker compose stop
```

## 排障

| 症状 | 处置 |
|------|------|
| up 报 `... 请在 docker/.env 设置强随机值` | 4 个必填密钥未填全 |
| bootstrap 卡 `控制面不可达` | `docker compose logs agent-gateway`（多为 Flyway/etcd 未就绪，重启 job 重试） |
| yibot 日志 `DUBHEHUB_AGENT_TOKEN 为空` | bootstrap 未完成或共享卷丢失 → `docker compose run --rm bootstrap` |
| mcp 调用 401 | MCP_GATEWAY_TOKEN 与 vault 托管值不一致 → 重跑 bootstrap（重置凭证） |
| RocketMQ 生产 `topic not exist` | `docker compose run --rm rocketmq-topics-init`（检查 4 topic 清单） |
| ES/ik 启动 OOM | .env 调 `ES_JAVA_OPTS=-Xms1g -Xmx1g`（默认 512m/1g 段） |
| 6080/6082 等端口冲突 | 宿主侧改映射（左值），容器间互访不受影响 |
| 应用反复重启、日志连不上 MySQL | 宿主实例未启动 / 账号与 .env 不符 → 先 `sh scripts/init-external-mysql.sh`；JDBC 报 Public Key Retrieval → 实例启用 TLS 或账号改 mysql_native_password |

## 生产硬化（演示栈 → 生产）

- [ ] 全部密钥改强随机；Redis/MinIO 密码化（Redis 需同步各应用
      REDIS_PASSWORD 与 command --requirepass）；外部 MySQL 收归 DBA
      （TLS + 应用账号强密码 + 最小权限复核）
- [ ] Nacos 开鉴权（NACOS_AUTH_ENABLE=true + 各仓 username/password）
- [ ] apisix admin 6082 收敛（删除宿主映射 + allow_admin 白名单）
- [ ] rocketmq broker 改 SYNC_MASTER/SYNC_FLUSH；主题按 SLA 分队列
- [ ] 日志接收集（veritas 侧统一）；卷备份策略（es/qdrant/minio）+
      外部 MySQL 备份（实例侧自管）
- [ ] 各 Java 服务 JAVA_OPTS 按 capacity 调优；镜像 tag 化发布
- [ ] 外部流量 TLS（apisix ssl 或 LB 层）；DASHSCOPE/ZHIPU 配额与账单告警
