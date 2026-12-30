# docker/ — recsys 应用编排入口

本目录负责 recsys 应用镜像和应用 Compose。PostgreSQL、Redis、Kafka、Nacos、SpiceDB 与观测组件已迁移到相邻的 `../dev-infra`，由 `scripts/dev-local.sh` 统一联动。

```
docker/
  docker-compose.yml         # 应用入口。profiles:apps / console；legacy-* 仅用于基础设施回滚
  docker-compose.local.yml   # 本机观测栈覆盖(端口/抓取目标),gitignore
  Dockerfile                 # 参数化多模块镜像(build-arg MODULE/PORT),8 个 Spring Boot app 共用
  monitoring/                # prometheus / grafana / tempo / alertmanager 配置
  README.md
```

> postgres 的建库脚本(含分库 ds_1 引导 `04b_ds1_bootstrap.sql`)不在此目录,而在 `recsys-offline/sql/`
> —— 它整目录挂进 `/docker-entrypoint-initdb.d`。Docker Desktop(virtiofs)不支持把单个文件嵌套挂进已挂载的
> 目录,故 initdb 脚本必须与 schema 同处一个可整目录挂载的地方(`recsys-offline/sql/`)。

## 相对路径约定(重要)

Compose 里的相对路径按**本文件所在目录(`docker/`)** 解析,不是按你运行命令的 CWD:

- 构建上下文 `context: ..` = 仓库根(Dockerfile 需要全部 `pom.xml` + 源码);`dockerfile: docker/Dockerfile`。
- postgres 初始化:`../recsys-offline/sql`(整目录挂进 initdb;含 schema + 分库引导 `04b_ds1_bootstrap.sql`)。
- 观测配置:`./monitoring/...`。
- 前端:`context: ../console`。

`.dockerignore` 仍留在**仓库根**(它必须位于构建上下文根,否则 `.venv`/`target` 等会被打进构建上下文,拖慢构建)。

## 怎么起

一键(推荐,含本机端口冲突处理 + 健康检查):

```bash
scripts/dev-local.sh up          # 基础设施 + 8 app + 前端,全部容器化
```

推荐通过脚本启动，它会先启动 `dev-infra` 的 recsys 专用兼容栈：

```bash
scripts/dev-local.sh infra       # dev-infra:pgvector/redis/kafka/nacos
scripts/dev-local.sh up          # infra + 8 个 Java 服务 + 前端
scripts/dev-local.sh obs         # dev-infra:观测栈
scripts/dev-local.sh authz       # dev-infra:SpiceDB
scripts/dev-local.sh infra-stop  # 只停 recsys 基础设施，保留数据卷
```

## 端口覆盖

所有**对宿主暴露**的端口都可用环境变量覆盖(容器内部端口固定,不受影响):

| 变量 | 默认 | 作用 |
|---|---|---|
| `GATEWAY_PORT` | 8080 | 统一入口(前端 /api 反代到此) |
| `RECSYS_UI_PORT` | 见 `auth-platform/deploy/platform-ports.env` | 前端 nginx 与 Vite 共用的统一门户入口 |
| `PG_PORT` / `REDIS_PORT` | 55432 / 56379 | dev-infra recsys 专用 pg/redis 宿主端口 |
| `NACOS_PORT` / `NACOS_GRPC_PORT` | 58848 / 59848 | dev-infra recsys 专用 Nacos |
| `PROMETHEUS_PORT` / `GRAFANA_PORT` / `ALERTMANAGER_PORT` | 59090 / 53001 / 59093 | dev-infra recsys 观测栈 |
| `PG_DB` / `PG_DS1_DB` / `PG_USER` / `PG_PASSWORD` | recsys / recsys_ds1 / recsys / recsys | 数据库 |
| `RECSYS_SECURITY_ENABLED` | false(dev) | 本地免登录;生产置 true 并注入密钥 |

`scripts/dev-local.sh` 会从 `scripts/dev-local.env`(gitignore)读取业务/基础设施覆盖，再加载同级 `auth-platform/deploy/platform-ports.env`，因此 UI 端口不能被本地 env 覆盖。直接手动跑 Compose 时应使用 auth-platform 的 `deploy/platform-compose.sh recsys ...`。

## 与 k8s 的关系

`deploy/k8s/` 是生产部署模板(kustomize),复用同一个 `docker/Dockerfile` 构建的镜像。CI 见 `.github/workflows/release.yml`(打 tag 时用 `docker/Dockerfile` 为每个 app 构镜像推 GHCR)。

## 接入已发布的学习型召回

已有目录和行为仍从主库读取。只为推荐引擎加载双塔、MIND、TIGER 与配套图索引时，使用 [compose.recall-bundle.yml](compose.recall-bundle.yml)。该覆盖文件独立于内容向量提供方。需要同时启用 BGE 时参照 [向量和召回发布流程](../docs/plans/recsys-upgrade/SERVING.md#published-indexes)。

1. 确认当前物品编号与模型所属目录一致。按上述发布流程在同一 PostgreSQL 实例的独立库执行 V001 到 V003，使用独立导入账号执行 dataset-import 和 dataset-recall。核对已发布的范围、数据集、清单摘要及各路条数。原有内容向量仍由派生库读取，切换前按 [派生库迁移脚本](../recsys-offline/sql/15_derived_db.sql) 准备 item_embedding 和 user_embedding 并核对原有数据。
2. 为在线读取单设账号，只授予目标库连接、相应 schema 使用权和两张内容向量表、training_v1.recall_release 及五张 recall 索引表的 SELECT。密码使用独立的单行文件，确保容器内 UID 1001 可读。模型目录只放 manifest.json、三份 ONNX、四份 schema 和 mind_item_vocab.csv，禁止挂载训练原始数据。
3. 在本机 scripts/dev-local.env 中配置 RECSYS_COMPOSE_OVERRIDE 指向本目录 compose.recall-bundle.yml 的绝对路径。设置 DERIVED_PG_DB、DERIVED_PG_USER、DERIVED_PG_PASSWORD_FILE、RECALL_BUNDLE_DIR、RECALL_BUNDLE_SHA256。两个文件系统路径均使用绝对路径，摘要须固定到已核对的发布记录。密码文件置于仓库外。切换前保留原配置和镜像。
4. 先执行 `bash scripts/dev-local.sh check preflight`。确认镜像包含独立只读账号支持后，用 `bash scripts/dev-local.sh up --no-build --no-deps rec-engine` 切换，执行 `bash scripts/dev-local.sh check live`。检查引擎日志中三路模型加载成功，再对有正反馈历史的请求核对各通道实际返回。回退时恢复上一组配置、目录和镜像，重建推荐引擎并复验，保留原库与新库。
