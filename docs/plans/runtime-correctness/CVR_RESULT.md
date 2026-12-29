# S22、S23 样本、训练与评分验收

本次仅在独占的 PostgreSQL 容器、临时目录和进程内 HTTP 测试中验证。未访问目标分片、真实特征或线上流量，未启动采集、放量或替换现有模型。合成制品即使提供正确摘要也不能使在线服务就绪。

## 来源与分片

分别在目标 ds_0 和 ds_1 的受控只读连接执行 `psql -X -f scripts/check-cvr-shard.sql`，对照实际库名和 schema。两个建表脚本约定 ad、ad_creative 的 review_status 均为可空 text、默认 approved、无附加审核约束。任一侧不同即停，由分片负责人确认兼容迁移。不要在已有库重放初始化脚本。隔离测试实际执行 02_ad_schema.sql 和 04b_ds1_bootstrap.sql，在两个库检查通过，再移除一个审核列确认脚本非零退出。

原命令无 cvr 参数时保留历史诊断输出。新训练器拒绝该 CSV。正式路径要求显式选择来源，以下参数透传给离线作业。

```sh
--job=gen-ad-cvr-samples --ad-event-table=ad_event_log \
  --cvr-snapshot="$SNAPSHOT" --cvr-snapshot-sha256="$PIN" \
  --cvr-output="$NEW_SAMPLE_DIRECTORY" --cvr-batch=1000
--job=data-quality --cvr-directory="$NEW_SAMPLE_DIRECTORY"
```

[可执行快照示例](../../../recsys-offline/src/test/java/com/recsys/offline/FrozenAdCvrPostgresTest.java)使用 schemaVersion 1。清单与行级数据必须来自同一冻结窗口。单次最多 64 MiB、10 万条事件，单页 1 至 5000 行。在独立受限目录内发布 samples.csv、manifest.json 和 lineage.jsonl，关联记录包含点击 ID、转化 ID 或空字符串、特征版本及分区。按批准期限统一清理整个版本，禁止提交样本、关联记录或制品。

| 字段 | 含义 |
| --- | --- |
| mode、approvalRef | SYNTHETIC 只作隔离验证。APPROVED 必须绑定独立审批，作业受控环境预置 RECSYS_CVR_APPROVED_SNAPSHOT_SHA256 和 RECSYS_CVR_SOURCE_ID。 |
| window | source 仅允许 ad_event 或 ad_event_log，sourceId 与 snapshotId 唯一标识来源和快照。zone 是固定偏移，例如 +08:00。start、split、cutoff、watermark 为 UTC 时刻，horizonSeconds 为正整数，gaps 必须为空。完整水位由源负责人按 C18 证明。 |
| featureOrder | 与 FeatureAssembler.FEATURE_ORDER 完全一致。 |
| events | 窗口内全部 CLICK 和 CONVERSION，各行提供 id、kind、requestId、userId、adId、at、visibleAt。只读可重复读事务以原始无时区列和固定偏移逐行核对，库内无日期事件或增删改均阻断。 |
| events[].feature | 点击决策时的不可变版本，包含 version、effectiveAt、availableAt、itemId、category、dense。版本须同时覆盖映射、类目及全部特征。缺版本、未来修订或无法证明点击时可用则隔离，不从当前 Redis 回填。 |

按用户、请求与广告归组，事件按时间及 ID 升序处理。每次转化归最近先行点击，同刻由 ID 裁决，只保留最早已可见的合法转化。窗口左闭右开，跨分区共享标签的组整体隔离。只保留标签窗口终点不晚于分区终点和完整水位的点击。未转化以 -1 标识，DFM 按完整观察时长 H 计算未观测转化的删失似然。未成熟样本仅计数。业务方需先批准归因、H、同刻裁决、特征采集字段、访问和保留策略，入口不会自行创建历史证据。

## 候选制品

```sh
python recsys-offline/train/train_dfm.py --samples-dir "$NEW_SAMPLE_DIRECTORY" \
  --output "$NEW_BUNDLE" --code-revision "$(git rev-parse HEAD)" \
  --min-per-class "$MIN" --max-valid-nll "$MAX_NLL" --epochs "$EPOCHS"
mvn -B -pl recsys-ad -am test -Dtest=DfmCvrServiceTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Ddfm.test.bundle="$NEW_BUNDLE"
```

使用 requirements-deepfm.txt 所列依赖和绝对目录。训练只从 train 拟合类别词表，未知类别映射 0。每个分区正负样本均须至少 MIN 条，总量至少 2 × MIN。最优验证 NLL 不得高于批准值。正式训练要求受控环境中的 RECSYS_CVR_APPROVED_TRAINING_SHA256 对应训练 policy 的 SHA-256。审批方从冻结样本 manifest.json 原始摘要、实际提交和训练脚本原始摘要、批准阈值构造下列对象，用 Python 的 `json.dumps(policy, sort_keys=True, ensure_ascii=False, allow_nan=False).encode("utf-8")` 序列化。禁止在训练进程自行签发审批。

```python
policy = dict(samplesManifestSha256=sample_manifest_digest, codeRevision=commit,
              codeSha256=trainer_digest, minPerClass=int(minimum), maxValidNll=float(maximum),
              epochs=int(epochs), seed=42)
```

相同时间窗口、样本摘要、训练策略、依赖、指标和最佳轮次记录在候选包中。ONNX 输入为 float32 dense[N,5]、int64 sparse[N,3]，输出为 float32 pcvr[N,1]。Python 和 Java 预定绝对容差 1e-5。Java 使用 userId 42、itemId 1、未知类目、默认稠密向量和批量 1、3 核对。必须传入 dfm.test.bundle 且确认用例未跳过。候选目录不得原地覆盖，审批后按整个目录挂载只读版本。

## 评分与回滚

1. 在获准的隔离候选上确认 AD_SERVING_MODE。grpc 对应 recsys-ad-serving，in-process 对应 recsys-rec-engine。核对实际评分进程的 AD_CVR_DFM_ENABLED、AD_UPLIFT_COLLECTION_ENABLED、AD_UPLIFT_SCORING_ENABLED。默认均关闭，验证评分无需打开采集。
2. 若获批启用 DFM，在实际评分进程配置 recsys.ad.cvr 下的 manifest-path、manifest-sha256、model-path、schema-path、vocab-path，依次指向已批准的 manifest.json、其独立固定摘要、model_dfm_cvr.onnx、dfm_cvr_schema.json、dfm_cvr_category_vocab.json。启动时按同一份内存字节校验。只更新配置不会热加载新模型。
3. 隔离评分对照前后分别保存同一进程的 /actuator/prometheus 文本。仅在无真实预算和写入副作用的隔离环境调用 /api/search-ads。候选数量取进入评分的广告数，不能用获胜条数代替。下例为关闭态核对。

```sh
python3 scripts/check_cvr_rollout.py before.prom after.prom --mode in-process \
  --bundle none --collection false --uplift false --candidates 2
```

4. 启用态用获批清单摘要替换 none，并附加 `--manifest "$NEW_BUNDLE/manifest.json"`。只认可 search 范围内实际采用 DFM 的逐候选增量。服务模式不符、缺件、混版、空候选、计数重置、任一回退或 uplift 状态异常均不通过。关闭态通过不能证明模型可用。该脚本是发布前检查，不会切换流量。
5. 候选失败时保留原进程和上一版完整目录。在线异常退到原排名头或默认先验。需要回滚时将全部路径与摘要一起还原并在隔离进程重验，禁止仅覆盖单个文件或仅调整日志级别。

## 隔离复验

```sh
mvn -B -pl recsys-offline -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=AdCvrSamplesPostgresTest,FrozenAdCvrPostgresTest,SyncAdEventLogPostgresTest#lowIdCommittedAfterHighIdIsRecovered*' \
  -Dcvr.test.samples="$NEW_SAMPLE_DIRECTORY"
(cd recsys-offline/train && python -B -m unittest test_train_dfm)
(cd scripts && python3 -B -m unittest test_cvr_rollout)
mvn -B -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=SearchAdsCvrTest,SandboxCandidatePipelineTest,UpliftServiceTest#scoringSwitchKeepsBaselinePathUntouched'
```

隔离数据的两侧各含正负类。仅为检查文件、数值和跨运行时契约，使用每类至少 1 行、验证 NLL 上限 10、训练 2 轮。此门槛不用于业务效果验收。原表和读仓的样本文件摘要均为 `5c7e999109f4b69180a454b9d14df4dd3e10d7d79c4074494a00953db876c4fb`。训练集 1 正 2 负，验证集 1 正 1 负，分别隔离 1 条未成熟点击。固定探针概率约 0.480722。HTTP 对照采用隔离候选和模拟模型分数，验证关闭、未就绪、逐项回退下进入真实 AdPipeline 及竞价的分数。线上 gRPC、真实分片、审批和效果验证仍待授权环境。
