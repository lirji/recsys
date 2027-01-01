# 并行开发用的专项测试数据

[并行计划与分工](../../docs/plans/recsys-upgrade/PARALLEL.md) · [业务种子和临时数据库](../parallel/README.md) · [专项验收口径](../../docs/plans/recsys-upgrade/batch-2/LAB.md)

同一份只读数据可供不同工作树读取。每个窗口另取副本做故障注入。业务表固定在 `business/`，专项输入固定在 `labs/`。业务与专项通过清单摘要关联。搜索、批量上报和窗口场景引用了业务目录。CVR、实验、五目标和恢复各自有独立编号和时钟，不能把这些文件直接拼表或当作线上实验数据。

## 已有数据包时

在对应提交的项目根目录运行。将 `ROOT` 指向解压后能看到 `business` 和 `labs` 的目录。以下复核仅需 Python 3.9+ 标准库，既不启动服务，也不写入数据库。

```sh
python3 -B test-data/parallel-labs/pack.py "$ROOT"
```

核对业务清单与全部文件、点击血缘、实验反算、排序样本切分、逐条流式输入、检索标注、恢复和观测的正常与拒绝路径。`labs/manifest.json` 记录逐文件摘要。只读复核还能发现混入其他批次的已登记输入。请将新测试产生的结果放到数据包之外。

## 从零生成同一批数据

需要 JDK 21、Maven、本机 Docker、Testcontainers 所需 PostgreSQL 镜像和 Python 3.9+。使用独立工作树、独立可用的 Maven 缓存或单独的构建时段。先生成业务 CSV，再用项目自己的三组 Java 测试和实际离线作业生成专项文件。不会将数据发到共享 Kafka、Redis、业务数据库或真实广告账户。

```sh
mkdir -p .dev/test-data
ROOT=$(mktemp -d "$PWD/.dev/test-data/parallel.XXXXXXXX")
python3 -B test-data/parallel/run.py --output "$ROOT/business"
bash test-data/parallel-labs/build.sh "$ROOT"
python3 -B test-data/parallel-labs/pack.py "$ROOT"
printf 'DATA_ROOT=%s\n' "$ROOT"
```

生成器拒绝覆盖已有 `labs/`。构建中断后保留该目录用于诊断，用新目录重试。业务数据的实际建库、幂等重放、冲突回滚和 Mapper 查询按[业务说明](../parallel/README.md)单独运行。`--inspect` 只用于查看临时库，退出后容器会回收。

## 按任务取数据

|任务|取哪些文件|可以直接复核的预期|
|---|---|---|
|ad1～ad3、sync1、sync2|`business/` 下的 15 张表、`requests.json`、`manifest.json`|61,722 行。1,024 名用户、1,024 部作品、36,222 条行为、768 个广告、7,920 条广告事件。每个窗口在自己的库制造事务乱序、丢应答或结算冲突|
|event1、event2|`labs/events/batch-*.json`|现有 `POST /api/behavior/batch` 的 0、1、2、1000、1001 条和中间空元素。上限 1000。两条的样本可在第二条注入失败后原样重试，核对旧版部分提交。空元素单独测响应和已落库前缀。尚无新版事件号|
|event3、22|`labs/events/stream.jsonl` 和 `windows.json`|两个分区各 1,027 份投递。2,000 个唯一点击、54 次原字节重放、100 人、20 个已知物品、1 个未知物品。整窗热度总和 2,000，类目计数总和 1,980，退出窗清空|
|rank1～rank3、12|`labs/experiment/` 的设计、两阶段观测、冻结输入和隔离报告|A/A 与 A/B 各 400 名分配用户。原始差分别为 0 和 0.25。每阶段含请求、回执、动作各 1 次重投，A/B 有一次请求 ONNX 实际回退。报告保留 `ISOLATED_ONLY / WITHHELD`|
|ad4、10、11|`labs/cvr/samples.csv`、`lineage.jsonl`、`manifest.json`|15,000 个输入事件形成 12,000 次点击。训练 8,000 条含 2,000 次转化，验证 4,000 条含 1,000 次转化。含验证集独有类别和未转化延时哨兵|
|search1、search2、38～40|`labs/search/queries.csv` 便于阅读，`queries.jsonl` 可直接送入 [batch2_search.py](../../scripts/batch2_search.py)|451 条查询，逐条标注 1,024 部作品。411 条有匹配，40 条应为空。正例取完整目标集合。可检查跨词族泄漏、缩写歧义和空召回误命中|
|search3、rank2|`labs/objectives/observations.json`、`targets.json`、`samples.json`|600 人，2,400 条，训练、校准和测试为 1,200／600／600。点击、播放、观看比例、完播和收藏的非空标签分别为 2,400、1,147、668、668、1,102。缺失与负例分开。此批只有三段，后续独立四窗终测另取新数据|
|lab1、lab2、ops1、ops2、13、19|`labs/operations/`|见下方预期。双宿主、五域恢复输入和 15 分钟的双实例流量，含 12 个应被现有校验器拒绝的文件|

### 检索和时间窗口径

- 搜索按 `synthetic_parallel_v1 / g1` 构造。简体、繁体、全拼、首字母、同音歧义、英文、年份、长尾各 40 条。另含 90 个歧义缩写和 1 个同名别名。空结果分为 20 条错年、8 条错字、3 条旧代或越界或删除、9 条未收录。共享任何有效别名的一组作品合为一个 `familyId`。使用目录已知真值，相关取 3，其他取 0。合成公开回归不能替代独立盲评。
- 如 `chenxilaixin` 应同时命中 `73000001` 和 `73000513`。`别馆` 应同时命中 `73000004` 和 `73000005`。`外部词` 与 `退役词` 不应命中。评分器自检只在内存使用理想答案。五种实际策略的响应文件由调用方实测。`items` 传字符串 ID，附同一 `snapshot`。
- 事件使用 `LegacyBehaviorAcceptedV1`。`stream.jsonl` 每行封装 `partition、offset、key、payload`，参与解码的是 `key` 与 `payload` 原字符串。分区与位点是测试输入，不能当成实际 Kafka 消费证据。按 UTC 2026-12-31 12:00 结束，左闭右开 600 秒窗，步长 20 秒。固定历史时间用于事件时间回放。实钟测试必须重新准备同源时钟和推进水位的消息，另验迟到、心跳与绝对过期。
- `windows.json` 中 `73009999` 只验证目录未命中。它不会作为一条业务表外键插入。评分批次与窗口使用不同场景，互不充当实验曝光。

### 恢复和观测的预期

- `operations/recovery.json` 复用项目的 [expanded](../../scripts/test_batch2_recovery.py) 夹具。进程内、gRPC 各有 CPM、CPC、CPA 已扣、待扣和释放，共 18 笔义务。每个来源在连续恢复水位后有 2 行缺口。未批准目标，`withinTargets` 为空，`switchAuthorized` 为假。
- `active.json` 和 `idle.json` 各有 2 × 61 个累计样本。活动窗 6,000 请求，错误率 1%，P95 为 55 毫秒，P99 为 91 毫秒。空窗的错误率、分位数为空。没有流量和缺少采样分别处理。
- `reject/` 下 8 类恢复故障包括重复扣款记录、双写者、物理副本变化、流水断号、续读位置不符、历史丢失、撤权状态过期、恢复状态摘要不符。4 类观测故障包括缺样、平均两个 P99、计数回退和版本混用。逐文件应拒绝，批量校验器把正确拒绝计为测试成功。

```sh
python3 -B scripts/batch2_experiment.py "$ROOT/labs/experiment"
python3 -B scripts/batch2_observation.py "$ROOT/labs/operations/active.json"
python3 -B scripts/batch2_recovery.py "$ROOT/labs/operations/recovery.json"
```

本批不含真实账号、授权令牌、真实收费、受限电影素材或生产备份。故障场景与输入完整性已分开。模型能力、浏览器登录、双实例实测、故障恢复和 74 个场景的执行结论必须按各自协议取得。
