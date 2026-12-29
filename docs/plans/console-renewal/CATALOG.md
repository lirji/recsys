# I5 广告目录联调

本次新增三条 GET，保留原 14 条业务写与两条原号查询。写入矩阵及故障语义见[详细设计](BACKEND_DESIGN.md#i5-广告目录)。开关默认关闭，代码部署本身不会修改分片、注册 writer 或启用准入。

## 依赖和切换步骤

1. 每个部署只服务一个组织，使用独立的权限数据与数据源。设置 `RECSYS_INTEGRATION_SCOPE`（1–48 位字母、数字、下划线或连字符），`RECSYS_SECURITY_ENABLED=true`、非默认 `RECSYS_INTERNAL_SECRET`、`RECSYS_AUTHZ_MODE=enforce`、`AUTHZ_SERVER_URL` 和 `AUTHZ_CLIENT_TOKEN`。网关和广告服务使用一致的内部密钥。用户需有 ADVERTISER 或 ADMIN 角色，内部令牌场景为 edge。按实际用户验证 view、edit、manage、平台 administrate 和 review，旧查询也必须执行归属判权。
2. 分页可单独开启。接通现有 PostgreSQL 双分片和 Redis 后设置 `AD_CATALOG_PAGES=true`。核实权限服务能完整返回授权集合。现有 SDK 的 lookupResources 一次反序列化整个列表，应用收到后拒绝超过 5000 项、非法 ID 和空响应。上线前需在权限服务及其调用链验证响应大小、条数、超时限制，并排除静默截断。SDK 没有分批游标，无法做到这些约束时保持关闭。
3. 可靠写沿用现有可靠目录迁移、初始化和写实例登记流程。核对 `ADVERTISER_SHARDING_RESOURCE=sharding-catalog-reliable.yaml`、`AD_CATALOG_SOURCE_ID`、`AD_CATALOG_WRITER_NAME`、唯一 `CATALOG_WRITER_ID`、`AD_CATALOG_PUBLISH=false`、`AD_CATALOG_RELIABLE=true`。两库 control 均须 ACTIVE，初始化、schema、拓扑、来源、writer、Kafka 集群与主题身份通过校验。按环境单独安排 worker、relay 和恢复实例。
4. 切换前封写，网关及全部可达广告实例同步设置 `AD_CATALOG_STRICT_HEADERS=true`，维持 `AD_CATALOG_ADMISSION=false`。摘除旧节点并封闭直连旁路，逐实例检查能力、权限和两条查询。确认所有实例一致后再开放服务端及网关 `AD_CATALOG_ADMISSION=true`。能力接口只反映本实例，不能证明整个集群切换完成。前端按需分别启用 catalog-pages、catalog-commands，最后启用 catalog-writes。
5. 停写时先关闭网关准入及 catalog-writes，再关广告服务准入。保留严格头校验、可靠路由、回查、恢复和投影处理，使用原命令号查明未决结果。网关停准入时阻断写请求。服务端已接收的同主体同意图重放仅可读取已有终态，未决命令由恢复实例推进。不要通过清空命令头重试。分页可独立撤回，无需删除 Redis 键。

## 验证要点

以下路径均以 `/api/advertiser` 开头。

|请求|核验|
|---|---|
|GET `/catalog-capabilities`|检查 reliable、admission、strictHeaders 三个布尔值。仅有开户权限也可读。无法核验返回 503。每笔写入重新检查。|
|GET `/search?limit=10`|先查授权集合，再按分片过滤并按数值 ID 升序归并。q 匹配完整规范 ID 或名称中的普通子串，status 支持 active、paused。|
|GET `/{advertiserId}/ad/search?limit=10`|先查 owner 的 view，q 匹配 ID 或标题。另支持 review 为 approved、pending_review、rejected 或 unknown，后者包含空值和未知值。只组装本页竞价词、创意、向量标记。|
|POST 开户及其余 13 条写|开户仅传 X-Catalog-Command-Id，其余另传 X-Catalog-Advertiser-Id。检查响应头、删除回执中的 Text 标识、重复命令业务效果及跨主体冲突。非严格环境拒绝任何带命令头的写，仅无头请求保留原兼容行为。|
|GET `/catalog-commands/{commandId}` 和 `/{advertiserId}/catalog-commands/{commandId}`|开户限原主体并校验 administrate，其他命令按当前 view 返回脱敏摘要。停准入后仍可查。|

分页返回 items 和 nextCursor。翻页保持原筛选并传 cursor。Redis 只存筛选摘要、主行 ID 和版本摘要、随机游标，每主体最多 3 份，每份 5000 个成员，过期时间 5 分钟，重读不续期。各库在查询时分别读取，跨库无统一时点。预算、竞价词、创意及向量标记按页读取。授权集合、筛选、当前页主行改变或快照被逐出时返回 409，重新从首屏查询。超过快照槽位返回 429。依赖故障时禁止回落到全量接口。按真实主体数、查询频率及 JSON 大小配置 Redis 容量和隔离策略。

## 本地专项验证

需要 JDK 21、Maven 和可运行 Testcontainers 的 Docker。以下命令在仓库根目录执行。

```sh
mvn -B -pl recsys-advertiser -am test \
  '-Dtest=AdvertiserRepositoryPostgresTest,AdvertiserAuthzTest,AdvertiserBudgetViewTest,CatalogHttpPolicyTest,CatalogApplicationTest#realProductHttpAuthenticationQueryOriginalResponseAndSqlLogRedaction+defaultOffBootWithActualOldProfileAndNoNewMigrationPreservesLegacyRootWrites' \
  -Dsurefire.failIfNoSpecifiedTests=false
python3 scripts/check_persistence_boundaries.py
python3 scripts/check_public_errors.py
```

分页测试连接独占分片与 Redis，使用受控授权集合。独立 JVM HTTP 测试使用真实产品装配、签名内部令牌和回环权限服务替身。真实权限平台、网关全链路、跨节点切流、消息消费与投影、并发容量仍须在目标环境验证。可用 CatalogRealAuthzAcceptance 进一步执行独立权限服务和 SpiceDB 场景。
