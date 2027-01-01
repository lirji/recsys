# 并行开发用的业务样本

从项目根目录执行以下命令。只需 Python 3.9+ 标准库，已在 macOS 验证。约 9.3 MiB 的完整文件写入 Git 忽略的目录。批次名为 `synthetic_parallel_v1`，不需要业务账号，不连接现有数据库、Redis、Kafka 或 HTTP 服务。

```bash
python3 -B test-data/parallel/run.py --output .dev/test-data/parallel-v1
```

成功时显示 `FIXTURES 61722 rows, 15 tables`。每张表一个 UTF-8 CSV，首行为列名，未加引号的空字段为 SQL NULL。另有 1,024 行 `search_families.csv` 和 [9 个请求案例](requests.json)，均不计入数据库行数。[清单](manifest.json) 固定每表行数、分布和 17 个输入文件的 SHA-256。重复运行逐字节核对，遇到修改、缺失、多余文件或符号链接即停止。每个开发者可使用独立的 `--output` 目录。

## 在隔离库复验

```bash
python3 -B -m unittest discover -s test-data/parallel -v
python3 -B test-data/parallel/run.py --verify --output .dev/test-data/parallel-v1
```

第一条运行 6 个离线测试。第二条需要本机 Unix socket 的 Docker context、本地镜像 `pgvector/pgvector:0.8.6-pg16-trixie` 和约 512 MiB 可用临时内存。脚本使用 `--pull=never`，缺镜像时先按本机约定拉取。每次启动独占 PostgreSQL 16，关闭外网，不映射宿主端口，使用一次性口令和内存数据目录。脚本不接受外部连接地址，若设置了 `DOCKER_HOST` 会拒绝执行。

1. 依次执行仓库的 [推荐表](../../recsys-offline/sql/01_schema.sql)、[广告表](../../recsys-offline/sql/02_ad_schema.sql) 和 [别名表](../../recsys-content/src/main/resources/db/search/V001__aliases.sql) 迁移。三者仅在临时实例合库，用于单库读取验证。
2. 通过 `COPY` 导入新生成的确定性样本，先写临时表，正式表为空时单事务插入并推进序列。对同一数据库原样再跑一次，按完整行及重复数比对 15 张表，不更新旧行。随后在事务内改动同一编号的标题，要求第三次导入失败并确认回滚。
3. [数据库检查](checks.sql) 验证跨表关系、点击曝光归因、重复点击精确命中唯一索引、反馈和广告事件顺序、转化事实、词典作用域及四桶统计。通过显示 `DATA_VERIFY`。数据库只读取当前进程重新生成并与冻结清单核对的文件，不信任外部目录中的 SQL 或 CSV。
4. 需要交互检查时用 `--inspect` 替代 `--verify`。数据验证后会进入同一临时库的 `psql`，可执行下文查询，输入 `\q` 后退出并自动清理。

### 用项目原有 Mapper 读一次

本机另需 JDK 21、Maven、已缓存的 `eclipse-temurin:21-jre` 和 Docker 可访问的系统临时目录。使用刚构建的 JAR，避免复用旧 XML。`--mappers` 已包含 `--verify`。

```bash
mvn -B -pl recsys-offline,recsys-content,recsys-ad,recsys-recall -am package -DskipTests
python3 -B test-data/parallel/run.py --mappers
```

[Java 探针](MapperProbe.java) 以只读事务连接同一容器网络内的回环地址，使用项目会话工厂与原 XML 校验 `ItemCatalogMapper`、`RecallInputMapper`、`AbReportMapper`、`AdCatalogMapper`。成功输出 `MAPPER_VERIFY`。探针不启动线上服务，未覆盖鉴权、真实分片、Redis 归因、模型推理、页面或支付。隔离网络下 MyBatis-Plus 可能提示使用固定机器编号，探针不写业务主键。

## 按场景找数据

对应[七阶段计划](../../docs/plans/recsys-upgrade/SEVEN_STAGES.md)的反馈、实验、目录、搜索和广告测试。所有时间按 UTC 无时区字段存储，固定参照时刻为 `2026-12-31 12:00:00`。变动的数据库当前时间会改变实时窗口结果，回放请显式传入下述时间范围。样本没有登录身份、真实向量语义、正式实验分配或资金凭证。

### 用户、物品和反馈

用户编号等于 72,000,000 加下表序号，物品编号等于 73,000,000 加物品序号。两者各 1,024 个。16 个电影类目按序轮换，物品 1～1,000 的热度按倒数递减，末 24 个热度为零且缺失向量，末两条标签分别为空数组和 NULL。另有 783 个用户向量与 768 个广告向量，均为 768 维合成坐标。

| 用户序号 | 用途 | 应观察到的差异 |
| --- | --- | --- |
| 1～64 / 65～128 | 两种冷启动 | 前者无兴趣，后者各两个类目，两组均无自然行为 |
| 129～928 | 四组历史实验 | 每人 4 次前置曝光和 20 次观察窗曝光，稳定留在一桶 |
| 929～960 | 只曝光 | `parallel-search` 每人 10 次曝光，零点击 |
| 961～992 / 993～1016 | 重度与沉默 | 每人 256 次播放或点赞，或仅一条 365 天前的评分 |
| 1017 | 计划 4.1 的旧逻辑对照 | 按物品编号取前两条为 999、900，先筛兴趣按时间取为 10、20。20 先赞后一星，按最后动作再判正例将只留 10 |
| 1018 / 1019 | 评分边界 | 同刻 0.5、3、3.5、4、4.5、5 分，另有同物品同刻先五星后一星，可用 `id` 打破平局 |
| 1020 / 1021 | 时间边界 | 距参照时刻 7 天及向内 1 毫秒，另有 UTC+8 午夜前、中、后各 1 条 |
| 1022 | 同物品两次曝光 | `px-repeat-1` 未点，`px-repeat-2` 已点。重复第二条应触发幂等 |
| 1023 / 1024 | 候选耗尽或稀少 | 已为所有物品打低分，或只赞过末尾无向量物品 |

自然行为 36,222 行，含 19,522 次曝光、3,337 次点击、3,661 次点赞、5,444 次播放、4,258 次评分。保留 3 条无曝光编号的兼容点击。`requests.json` 只提供 `POST /api/behavior` 的请求体与预期，使用独立初始状态逐例验证。对跨人、跨物品请求，应检查服务端没有串用曝光编号，不能仅凭 HTTP 状态判断。非法主键、空动作与过长编号应由请求校验拒绝。脚本不会发送这些请求。

### 四桶观察窗

```sql
SELECT bucket, count(DISTINCT user_id) AS users,
       count(*) FILTER (WHERE action='IMPRESSION') AS impressions,
       count(*) FILTER (WHERE action='CLICK') AS clicks
FROM user_behavior
WHERE scene='parallel-feed' AND ts>='2026-12-25' AND ts<'2027-01-01'
GROUP BY bucket ORDER BY clicks;
```

同用 `rerank:mmr`，按 `base/v1`、`base/onnx`、`plus/v1`、`plus/onnx` 顺序，每桶 200 人、4,000 次曝光，点击数依次为 400、600、800、1,000。这些是人为指定的历史分布，没有可见回执，不能解释为真实可见点击率、算法收益或显著性结论。

### 标题、别名与同音词

目录物品保留英文名和年份。`search_families.csv` 的列为 `item_id,english,simplified,traditional,pinyin,initials,year`。`search_alias` 共 5,205 行，查询时使用 `scope='synthetic_parallel_v1'`、`generation='g1'` 和 `NOT deleted`。同物品不同写法应按词族去重，40 组同音歧义的两侧也应一起分组。

| 输入 | 预期物品序号 |
| --- | --- |
| `Dawn Letter` 全文查询 | 1 排首位 |
| `晨曦来信`、`晨曦來信` | 1 |
| `晨熙来信` | 513 |
| `chenxilaixin` | 1 和 513。前 40 行分别与序号加 512 的物品同音，另一个别名用“晨熙”或“夜木” |
| `别馆` | 4 和 5 |
| `旧站`、`外部词`、`退役词` | 空。分别属于旧代、其他范围和删除词 |

### 广告及转化

广告主为 74,000,001～74,000,064，每位 12 个广告，广告编号从 75,000,001 起。48 个正常、8 个暂停、8 个超预算。广告覆盖 CPC、CPM、CPA、OCPC、OCPM，含 2,304 个竞价词、3,072 个创意、1,024 个人群关系和 64 份有效、暂停或已结束的合约。目录查询过滤暂停广告主、暂停广告、待审和驳回后可见 504 个广告。超预算状态由其他环节判断。广告 75,000,001 的四个创意只有编号 10 处于启用且审核通过状态。

5,760 次曝光中含 1,440 次有效点击和 240 次无效点击。有效点击后有 480 次转化，按 `attributed:{request_id}:{ad_id}` 对应 480 条购买事实。报价与事件只用于读取历史记录，未建立结算资格、账本、实际扣费、渠道回传或预算变更。落地页统一使用保留域名 `example.invalid`。

## 清理

正常退出会按本次完整容器 ID 和随机标签停止独占数据库，临时目录、内存数据和 `--rm` 容器随之释放。中途强制终止进程时，可用 `docker inspect --format '{{.Name}} {{index .Config.Labels "recsys.parallel"}}' <本次输出的完整ID>` 核对 `SANDBOX` 中的名称与 `recsys.parallel` 标签，确认相符后以 `docker stop <该完整ID>` 关闭这一实例。避免按前缀批量清理。导出文件会保留，先对同一路径重跑生成命令确认内容未变，再按需移除这个独立输出目录。目录中如有其他任务文件请保留现场。
