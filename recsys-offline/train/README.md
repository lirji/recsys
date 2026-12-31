# 离线 CTR 训练(LightGBM / DeepFM → ONNX)

把行为日志训练成排序模型,导出 ONNX 给在线加载。**离线训练与在线打分共用同一套特征**(Java `FeatureAssembler` ↔ 本目录 `samples.csv` 表头 ↔ `feature_order.json`,三处顺序必须一致)。

两条训练路,共用同一份 `samples.csv`,在线由 `recsys.rank.strategy` 选择(失败都回退规则排序):

| strategy | 脚本 | 模型 | 输入 |
|---|---|---|---|
| `onnx` | `train_lgbm.py` | `model.onnx`(LightGBM) | 单输入 `dense[N,5]` |
| `deepfm` | `train_deepfm.py` | `model_deepfm.onnx` + `rank_schema.json` + `category_vocab.json`(PyTorch DeepFM) | 双输入 `dense[N,5]` + `sparse[N,3]` |

## 反馈样本 v2

冻结 MovieLens 训练集可使用[时间点样本构建与导出](../../docs/plans/recsys-upgrade/QUALITY.md#sample-build)。`dataset-build` 的第 5 版计划先在运行库提交成功清单，再以 `--action=EXPORT` 合并 CSV。单目标使用导出结果中的 `single` 目录和对应清单摘要，多目标使用 `multi` 及其摘要。两者均为 `training_v1.published_rating` 评分代理，只能用于相应代理目标。使用下方环境变量将训练入口绑定到实际目录和清单。


旧命令默认沿用原文件与归因。新任务先固定输入表快照、物品目录和数据集摘要，使用独立的绝对路径。父目录须已存在，输出目录须未创建。评分来源采用 0.5 到 5 分，静态文件须先导入具有稳定事件号的表。目录只使用截点前可用的物品，训练期间保持只读。

给原 Java 作业追加以下参数，变量由执行计划提供。时间均为 UTC 毫秒，训练取切分点前的事件，验证取切分点到截点前的事件。

```sh
--sample-contract=v2 --feedback-policy=v2 --scope="$SCOPE" \
--dataset-id="$DATASET_SHA256" --sample-dir="$NEW_DIR" \
--split-at-ms="$SPLIT_MS" --cutoff-ms="$CUTOFF_MS" --seed=42
```

|作业|文件|目标|
|---|---|---|
|gen-samples|samples.csv|RATING_PROXY，4 至 5 分为正，未交互抽样为负|
|gen-samples-mt|samples_mt.csv|INTERACTION_PROXY，label_click 表示评分交互，label_like 表示高分|
|gen-samples-impr|visible.csv|VISIBLE_CLICK，另传冻结文件 --observations 和 --observations-sha256，只含可见点击、五维特征和分区|

评分代理不可作可见 CTR。评分统计只含合法评分，兴趣序列可包含点击、点赞和高分，播放仅排除负采样。可见归因跨越切分点的样本剔除。清单中正负数按首列统计。完成标记为 samples.manifest.json，重跑须另选新目录。

训练时从独立计划取得清单摘要，避免使用待检目录自报值。以下示例对应双目标输出，训练和验证分区都需要有样本。

```sh
export RECSYS_SAMPLE_DIR="$NEW_DIR"
export RECSYS_SAMPLE_MANIFEST_SHA256="$APPROVED_MANIFEST_SHA256"
python train_din.py
```

八维样本在支持的模型上配套使用 --extended-features。TIGER 还须提供 RECSYS_SEMANTIC_ID_SHA256。训练成功后在模型目录另写 *.feedback.json。既有稀疏模型不接收 visible.csv。回退须同时恢复旧输入、策略、窗口状态和模型版本，并清除本次训练环境变量。

在本目录运行 `python -m unittest test_feedback_contract`，安装 pandas 后可覆盖所有训练入口的读取步骤。运行 Maven 测试时设置 `RECSYS_CONTRACT_PYTHON` 为 Python 解释器绝对路径，可联验 Java 生成的三类文件。

## 全流程

```bash
# 0) 前置:infra 起着、行为已导入(Track E)
docker compose -f docker/docker-compose.yml up -d          # postgres + redis
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export PATH="/Users/liruijun/personal/devUtils/apache-maven-3.9.12/bin:$PATH"
mvn -pl recsys-offline spring-boot:run -Dspring-boot.run.arguments=--job=import-behavior   # 若未导

# 1) 物化离线特征到 Redis feat:*(在线/离线特征同源;仅 gen-samples --leaky 与在线排序需要)
mvn -pl recsys-offline spring-boot:run -Dspring-boot.run.arguments=--job=build-features

# 2) 构造训练样本 → recsys-offline/train/samples.csv
#    默认 as-of(point-in-time)特征,无数据穿越,不依赖 Redis feat:*
mvn -pl recsys-offline spring-boot:run -Dspring-boot.run.arguments=--job=gen-samples
#    对照:--leaky 用全量 feat:*(有穿越),供对比"修穿越前后"的离线 AUC
#    mvn -pl recsys-offline spring-boot:run -Dspring-boot.run.arguments="--job=gen-samples --leaky"

# 3) 训练 + 导出 ONNX → recsys-rank/src/main/resources/model/model.onnx
cd recsys-offline/train
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
python train_lgbm.py

# 4) 在线启用 ONNX 排序
cd ../..
RANK_STRATEGY=onnx mvn -pl recsys-rec-engine spring-boot:run   # 需先 mvn install 让 rank 带上 model.onnx
```

## DeepFM 深度排序

```bash
cd recsys-offline/train
pip install -r requirements-deepfm.txt        # torch + onnxscript(CPU)
python train_deepfm.py                         # 读同一份 samples.csv,导出三件套到 recsys-rank 资源目录
cd ../.. && mvn -pl recsys-rank clean install  # ⚠️ clean:避免 target/classes 残留旧资源进 jar
RANK_STRATEGY=deepfm mvn -pl recsys-rec-engine spring-boot:run
```

DeepFM = 一阶线性 + FM 二阶交叉(稀疏 embedding)+ DNN。稀疏字段 user_id/item_id/category 走 embedding:

- **跨语言编码契约**:`user_bucket=userId%5000`、`item_bucket=itemId%20000`、`cat_idx=vocab[category]`(0=OOV)。取模天然一致;桶大小与类目 vocab 由 `train_deepfm.py` 写进 `rank_schema.json`/`category_vocab.json`,在线 `SparseFeatureEncoder` 读同一份 —— 改 `USER_BUCKETS`/`ITEM_BUCKETS`/embedding 维度须同步两端并重训。
- **切分差异**:DeepFM 用**随机** train/valid 切分(id-embedding 模型要求每个 id 在 train 出现过,否则 valid 冷 id 是随机噪声),故其 AUC 与 LightGBM 的时间切分 AUC **不可直接比**——要比排序质量请用 `eval` 作业(同一 ground truth)。
- **单文件导出**:torch 新导出器默认外置权重(`.onnx.data`),但 Java 从 classpath 以 byte[] 加载无法解析外置文件,故脚本强制合并为单一自包含 `.onnx`。
- 重训后必须 `mvn -pl recsys-rank clean install` 重新打包模型进 jar。

## 双塔召回(Two-Tower / DSSM,学"行为相似")

```bash
cd recsys-offline/train
/opt/homebrew/bin/python3.11 -m venv .venv && .venv/bin/pip install -r requirements-twotower.txt
.venv/bin/python train_two_tower.py            # 产出 item_tower.csv + user_tower.onnx(到 recsys-recall 资源目录)
cd ../.. && mvn -pl recsys-offline spring-boot:run -Dspring-boot.run.arguments=--job=import-tower  # 灌 item 向量
mvn -pl recsys-recall clean install            # ⚠️ clean:把 user_tower.onnx 打进 recall jar(不是 rank!)
mvn -pl recsys-rec-engine spring-boot:run      # plus 桶的 recall 变体已含 TWO_TOWER
```

纯 ID 两塔检索:user 塔(userId 桶 embedding)、item 塔(itemId + category embedding),in-batch sampled-softmax 对比学习。

- **离线 item 向量 + 在线 user 塔**:item 塔向量全量烘焙进 `item_tower_embedding`(`import-tower` 灌);user 塔导出 ONNX,在线 `TwoTowerRecaller` 实时把 userId 算成 query 向量再做 pgvector ANN。
- **一致性契约**:`user_bucket = floorMod(userId, user_buckets)`,与训练取模逐位一致;`user_buckets` 由 `tower_schema.json` 提供。item 向量已入库,故在线**不需要** item/category vocab。
- 只用 `samples.csv` 的 label/user_id/item_id/category 四列,**不吃稠密特征**,故 as-of / leaky 样本都能训。
- ONNX 导出同 DeepFM 两坑:IR9 + 单文件自包含。重训后必须 `mvn -pl recsys-recall clean install`。
- **质量**:`eval --recall-only` 里 TWO_TOWER 单路在 Prec/NDCG/HitRate/Coverage 全面领先 VECTOR/I2I/SWING(⚠️ 同 CF/向量路,item 向量用全量含测试期数据训,绝对值偏乐观)。

## R9 多兴趣 + 图召回（MIND / LightGCN）

两路共用 `samples_mt.csv` 的历史正反馈，但学习目标与服务方式不同：MIND 在线按用户序列实时生成多个兴趣，LightGCN 离线烘焙 user/item 图向量。

```bash
cd recsys-offline/train
.venv/bin/pip install -r requirements-r9.txt

# 必须使用相同版本，三个向量 CSV 才能原子发布
.venv/bin/python train_mind.py --epochs=5 --model-version=r9-20260901
.venv/bin/python train_lightgcn.py --epochs=15 --model-version=r9-20260901

cd ../..
mvn -pl recsys-offline spring-boot:run \
  -Dspring-boot.run.arguments="--job=import-r9-embeddings"
mvn -pl recsys-recall clean install
```

- MIND 产物：`mind_user.onnx`、`mind_schema.json`、`mind_item_vocab.csv`、`mind_item_embedding.csv`。在线输入 `[N,50]`，输出 `[N,4,64]`，每兴趣查一次 ANN 后按 item 取最大相似度。
- LightGCN 产物：`lightgcn_schema.json`、`graph_user_embedding.csv`、`graph_item_embedding.csv`。在线从 `graph_user_embedding` 取当前版本用户向量，查询同版本 item。
- `import-r9-embeddings` 会先全文件校验 64 维、有限值、近似 L2、重复 ID 和共同版本，再在单事务里只替换该版本；旧版本保留可回滚。
- ONNX/CSV 训练产物走 gitignore；纯净检出没有模型或向量时两个通道都返回空，不影响其他召回路。

## A7 Uplift / 增量竞价（TARNet + IPW）

```bash
# 1) 先应用 19_ad_uplift.sql，再只开随机采样，暂不开增量打分
AD_UPLIFT_COLLECTION_ENABLED=true AD_UPLIFT_SCORING_ENABLED=false \
  mvn -pl recsys-rec-engine spring-boot:run

# 2) outcome horizon 成熟后生成因果样本（默认 objective=purchase）
mvn -pl recsys-offline spring-boot:run \
  -Dspring-boot.run.arguments="--job=gen-ad-uplift-samples --as-of=2026-09-01T00:00:00Z"

# 本地 QA 可先造已知异质效应数据
mvn -pl recsys-offline spring-boot:run \
  -Dspring-boot.run.arguments="--job=sim-ad-uplift-data --users=6000 --run-id=a7-qa"

# 3) 训练双头潜在结果模型并导出自包含 ONNX
cd recsys-offline/train
.venv/bin/python train_uplift.py --epochs=40 --model-version=a7-20260901
cd ../.. && mvn -pl recsys-ad clean install

# 4) 验 AUUC/Qini、分桶平衡和业务护栏后再灰度打分
AD_UPLIFT_COLLECTION_ENABLED=true AD_UPLIFT_SCORING_ENABLED=true \
  mvn -pl recsys-rec-engine spring-boot:run
```

因果红线：样本必须来自随机 treatment/control 且 propensity 有 overlap；两臂都要有正 outcome；control 的 outcome 通过独立 `/api/ad/outcome` 回传而非曝光 request 归因。训练脚本不满足任一条件会拒绝产模。CPC/CPM 永远不走增量公式，模型缺失或单候选无估计时保留既有 pCVR 竞价。

## 特征(`FeatureAssembler.FEATURE_ORDER`)

| 顺序 | 名称 | 含义 |
|---|---|---|
| 0 | item_pop_norm | 物品热度(评分数 log 归一) |
| 1 | item_avg_rating | 物品平均分 /5 |
| 2 | user_act_norm | 用户活跃度 log 归一 |
| 3 | user_avg_rating | 用户平均打分 /5(打分偏置) |
| 4 | user_cat_affinity | 用户对该物品类目的历史均分 /5(交叉特征) |

改特征要**同步**三处:`FeatureAssembler`(Java)、`BuildFeaturesJob` 写入、本脚本/`feature_order.json`,然后重训。

## 已知简化

- **负样本**:MovieLens 无曝光日志,用「按热度采样的未评分物品」近似曝光未点击。
- **数据穿越**:`gen-samples` 默认 **as-of**(point-in-time)特征,无穿越;`--leaky` 才用全量历史(对照)。详见 `GenSamplesJob` / `AsOfFeatureBuilder`。
- 模型加载失败时在线自动回退规则排序(`RankRouter`),不影响可用性。
