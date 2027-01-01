# 搜推广系统并行开发计划

[48 项总计划](PLAN.md) · [七阶段详细实施](SEVEN_STAGES.md) · [专项验证清单](batch-2/LAB.md#cases) · [验收与回退](VERIFICATION.md)

**本轮六项都做。建议先开四个开发窗口。** 分别交付广告重试修复、行为日志补漏、批量幂等受理和专项运行器预检。前两条可以直接复现数据错误，第三条先保护旧协议，第四条为后面的跨服务测试准备环境。有六个窗口就同时开始排序取证和搜索评测准备。只有四个窗口时，空出位置就接后两项。**并行的是开发与隔离验证，七个阶段仍按原顺序验收。**

2027-01-01 · 代码与串行计划基线 `be0a3c77`。这是 [七阶段细则](SEVEN_STAGES.md) 的并行执行方式。下列任务号用于派工，原 01～48 编号、W0～W6 验收顺序及 [Q1～Q8](DECISIONS.md) 保持有效。本文没有启动业务开发或创建下列业务分支。

[快速开工](#start) · [复制给各窗口](#dispatch) · [依赖与派工](#tasks) · [文件归属](#files) · [接口交接](#contracts) · [74 场景分工](#cases) · [环境隔离](#resources) · [集成与回退](#merge) · [交接格式](#handoff)

<a id="start"></a>
## 1　第一轮直接这样分

|窗口|首个任务|第一份能独立验收的结果|完成后去哪|
|---|---|---|---|
|① 投放与账务|`ad1`|一次广告请求丢首个响应，旧版能复现两次执行，修复后不再自动重发|继续 `ad2`，再做 17、18、23、45|
|② 离线与特征|`sync1`|两个事务倒序提交后，下个完整核对轮补齐低 ID。正常序列空洞不会阻塞|继续 `sync2`。四窗口时再承接 `rank1` 和 `sync3`|
|③ 行为与实时|`event1`|相同事件号安全重放，两个不同号的真实评分都保留，旧批次协议仍兼容|继续 `event2`。四窗口时再承接 `search1` 和 `event3`|
|④ 验证平台|`lab1`|锁定测试分母，识别错库、跨批证据和中断资源，组件通过不改变专项状态|承担集成职责，按依赖处理 `edge`、`lab2` 和整体验收|
|⑤ 排序与实验|`rank1`|固定候选和两种执行结果，证明分配到 ONNX 的请求实际可能走规则|接手窗口②的全部 rank 任务与 04、12、20|
|⑥ 搜索与算法|`search1`|固定词族隔离和评估反例，保护独立留出集，能检出校准退化|接手窗口③的全部 search 任务与 38～41|

**集成是一项职责。** 四窗口时由④在自己的开发任务之间切换到独立集成工作树。它负责合并确定的提交、公共文件和串行环境调度。人手足够时单设集成窗口，④继续负责运行器。任何时刻只安排一处写公共文件和推进 `main`。

|可用窗口|实际安排|
|---|---|
|2 个|① ad → event → search，② sync → lab → rank，②兼集成。先并行 `ad1` 与 `sync1`，完成一项就取对应线下一项，保证 `event1` 和 `lab1` 在公共接入前就绪|
|3 个|① ad + lab，② sync + rank，③ event + search。①兼集成，先跑三项 P0，随后补 `lab1`|
|4 个，推荐|按首表前四行。各窗口一次处理一个任务，轮到依赖未就绪的任务时拿本窗口内另一个可做任务|
|5～6 个|依次独立出 rank、search。可提前建立模型和评测基线，不提前启封正式留出或切换模型|
|更多|增加独立集成和只读复核。确需拆分驱动时按[单文件归属](#cases)交接，不能两人同时改同一脚本|

### 一次性确定共同起点

协调人先从仓库的原目录运行下列只读检查与正常抓取，向各窗口提供同一组 `RUN` 和 `BASE`。`RUN` 是这批开发的短标识，专项运行器仍为每次尝试生成独立 UUID。`BASE` 取**已含本文的最新远程主线完整提交**。四个窗口不能各自临时取一个不同的最新版本。

```sh
set -eu
git status --short --branch
git worktree list
git fetch origin main
BASE=$(git rev-parse --verify 'origin/main^{commit}')
RUN=$(date -u +%Y%m%d-%H%M%S)
git cat-file -e "$BASE:docs/plans/recsys-upgrade/PARALLEL.md" &&
  printf 'RUN=%s BASE=%s\n' "$RUN" "$BASE"
```

同一批首轮用这一个 `BASE`。后续任务取已包含全部直接前置、已通过相应检查的集成提交，由协调人发布完整 SHA。若并行期间主线发生变化，协调人在集成树核对后发布下一个基线，工作窗口不擅自更换进行中的输入。

<a id="dispatch"></a>
## 2　可以直接复制给开发窗口的指令

### 方式 A　复制这一条给总控，自动分派六项

```text
你是 recsys 首轮开发的总负责人。现在开始实施本轮六项任务 ad1、sync1、event1、lab1、rank1、search1，全部都要交付。先读 AGENTS.md、docs/plans/recsys-upgrade/PARALLEL.md 和同目录 SEVEN_STAGES.md，按第 2 节六条任务指令执行，遵守第 4～8 节的文件归属、依赖、隔离、验收与回退规则。

先检查原目录未提交改动、现有工作树和远程主线，保护其他工作。按第 1 节只取一次 RUN 和 BASE。ROOT 取已提供的测试包绝对路径，用 python3 -B test-data/parallel-labs/pack.py "$ROOT" 复核同一份合成输入，原件只读。若本机缺少测试包，由你按 test-data/parallel-labs/README.md 在隔离环境生成一份。按第 7 节为六项任务建立不同分支与工作树，任务名、路径、BASE、数据位置随派工一起下发。优先并行派出独立 subagent 分别做 ad1、sync1、event1、lab1，同时有余力就做 rank1、search1。若总共只有四个执行位，由你兼做 lab1，另外三个分别承担 ad1、sync1、event1。有空位就接 rank1、search1，不省略任何一项。不要让多个执行者共用一个可写工作区、Maven 缓存、数据库、消息主题或端口。

每项先复现或固定基线，再实现和独立验证。先跑第 7 节现有用例，再补新反例。各子任务只能提交并推送自己的分支，按第 9 节交接。缺条件时明确记录阻塞，继续其他任务。只由你在独立 integrate 工作树按第 8 节复核提交、处理共享文件、交叉回归和按项目授权集成，确认远端、CI 与清理状态。不要改日常栈和生产环境，不要替换真实模型，不自动进入第二轮。最后给出六项结果、未验证范围、可启动的下一批任务及其前置。
```

### 方式 B　自己开六个窗口，各复制一条

[ad1](#ad1) · [sync1](#sync1) · [event1](#event1) · [lab1](#lab1) · [rank1](#rank1) · [search1](#search1)

两种方式任选一种，避免重复派工。手工开窗时，先由协调人执行[一次性准备](#start)，给每条指令附相同的 `RUN=… BASE=… ROOT=…`，`ROOT` 指向已验证的只读数据包目录。工作树按[第 7 节](#worktree)创建。每个窗口完成后按[交接格式](#handoff)返回结果。已有用例先复用，拟议接口以现状复核为准。

<a id="ad1"></a>
**窗口①　ad1　旧广告查询只执行一次**

```text
请先读 AGENTS.md、docs/plans/recsys-upgrade/PARALLEL.md 和同目录 SEVEN_STAGES.md 第一阶段，只实施 ad1。用 $ROOT/business 中的广告目录做隔离输入，记录修复前后的服务端执行次数、投放记录和账务差额。按给定 RUN、BASE 和并行计划第 7 节在独立工作树开发。先用真实回环 gRPC 复现服务端提交后首个响应丢失，再修复旧查询自动重试，验证原请求最多执行一次，同时覆盖提交前失败和自然结果回退。保持其他 RPC 与受控计费不变。仅提交和推送本任务分支，不合并 main，不改共享配置和进度文件。交付提交号、复现与修复证据及 ad2 需要的契约。按并行计划第 7 节跑定向回归，按第 9 节交接。
```

<a id="sync1"></a>
**窗口②　sync1　补齐低 ID 晚提交的行为**

```text
请先读 AGENTS.md、docs/plans/recsys-upgrade/PARALLEL.md 和同目录 SEVEN_STAGES.md 第二阶段，只实施 sync1。从 $ROOT/business/user_behavior.csv 取源样本，另测低位事务回滚形成合法空洞、同 ID 异内容和租约接管。按给定 RUN、BASE 和并行计划第 7 节在独立工作树开发。复现低 ID 晚提交漏数，完成同库和跨库的分轮补扫、分页、检查点与并发恢复。复用广告日志同步思路，不改行为写入协议、不改广告任务。仅提交和推送本任务分支，不合并 main，不改共享配置和进度文件。交付提交号、源目标差集、崩溃重跑结果和 sync2 所需的检查点约定。按并行计划第 7 节跑定向回归，按第 9 节交接。
```

<a id="event1"></a>
**窗口③　event1　相同事件安全重放**

```text
请先读 AGENTS.md、docs/plans/recsys-upgrade/PARALLEL.md 和同目录 SEVEN_STAGES.md 2.4、2.5，只实施 event1。用 $ROOT/labs/events/batch-2.json 在第二条失败后重投，复核旧版 [1,1,2]。新路径还要测同号异内容拒绝、断响应和事务回滚。按给定 RUN、BASE 和并行计划第 7 节在独立工作树开发。保留 C15B 旧批次逐条提交语义，新增受控事件号的持久幂等受理，验证源行、受理记录和可靠发件义务在同一短事务内。先做服务和数据库测试，不开放新版路由。仅提交和推送本任务分支，不合并 main，不改共享配置和进度文件。提供提交号、同号重放和不同号重复评分结果及接口样例。按并行计划第 7 节跑定向回归，按第 9 节交接。
```

<a id="lab1"></a>
**窗口④　lab1　隔离运行器与专项证据**

```text
请先读 AGENTS.md、docs/plans/recsys-upgrade/PARALLEL.md 与同目录 batch-2/LAB.md，只实施 lab1。先用 $ROOT/labs/operations/reject 验证恢复与监控拒绝路径，另造运行器的跨批摘要、过期报告、错库和异常退出反例。测试资源不足时保留未验状态。按给定 RUN、BASE 和并行计划第 7 节在独立工作树开发。补齐批次、资源身份、跨工作树互斥和中断后核验，保留原组件模式。先用合成反例验证 08、14 组件与 74 个专项状态分离。不要接管日常 Docker 栈，不改领域驱动和业务代码。仅提交和推送本任务分支，不合并 main，不改进度文件。交付提交号、预检结果和专项驱动输入输出约定。按并行计划第 7 节跑定向回归，按第 9 节交接。
```

<a id="rank1"></a>
**窗口⑤　rank1　查明实际排序执行路径**

```text
请先读 AGENTS.md、docs/plans/recsys-upgrade/PARALLEL.md 与同目录 SEVEN_STAGES.md 第三阶段，只实施 rank1。用 $ROOT/labs/experiment 复算请求、回执与回退。实验样本只用来核统计，真实推理另取隔离证据。按给定 RUN、BASE 和并行计划第 7 节在独立工作树核实 requested、served、reason、artifact 和进程计数重置，补隔离测试和只读预检。固定候选验证规则、实际 ONNX、缺包回退和缓存，缺模型明确阻塞相关断言。不得切模型、改共享 Compose 或实验版本。仅提交和推送任务分支，不合并 main，不改进度文件。交付提交号与所需特征清单。按并行计划第 7 节跑定向回归，按第 9 节交接。
```

<a id="search1"></a>
**窗口⑥　search1　固定检索和多目标评测**

```text
请先读 AGENTS.md、docs/plans/recsys-upgrade/PARALLEL.md 与同目录 SEVEN_STAGES.md 第六阶段，只实施 search1。用 $ROOT/labs/search 的 451 条已公开合成查询和 $ROOT/labs/objectives 的 2400 条排序样本。验证多义词、空结果、同族泄漏和缺失标签，保留正式盲评隔离。按给定 RUN、BASE 和并行计划第 7 节在独立工作树补词族去重、评测隔离、多目标校准退化和标签泄漏反例。只用已公开回归及合成输入，不启封独立终测、不改前端或正式策略。仅提交和推送任务分支，不合并 main，不改进度文件。交付提交号、回归基线、失败样例和后续独立评测的输入约定。按并行计划第 7 节跑定向回归，按第 9 节交接。
```

<a id="tasks"></a>
## 3　按依赖拿任务，按阶段收结果

**29 个节点，包括 22 项工作和 7 次阶段验收。** “必须全部完成”列出直接前置。“完成后检查”列出可能解锁的任务，取下一项前要逐个核对该项的全部前置。例如 `event1` 完成即可分派 `event2` 和 `edge`。`event2` 完成后可直接做 `event3`，`sync3` 还需等 `sync2`，`s2` 还需等 `s1、sync2、edge`。

**读表规则**　`—` 表示可从共同基线立即开始。前置满足指交付物已验证，代码已在该任务的基线内。前置针对开工，后续实测还要满足各行注明的场景、授权与资源要求。一个任务含几个修改时，按表内顺序分成可独立复验的提交。批次内可先合到集成分支供下游消费，无需每人争抢主线。`s1` 至 `s7` 是验收记录，不要求新建对应开发分支。`cases` 按第 6 节分配为 `cases-ad、cases-sync、cases-event、cases-rank、cases-search、cases-lab` 六个工作分支，lab 收齐结果后统一提交验收。

### 第一批　同时处理三个数据风险，提前准备测试

|任务|必须全部完成|完成后检查|对应细则|只做这些事|退出条件与交付|
|---|---|---|---|---|---|
|`ad1`|—|ad2|1.1、1.2|真实回环下先提交再丢响应。检查代理、重试层、错误降级和自然结果。只移除有副作用旧搜索的自动重试，保留熔断与手工回查能力|同一客户端调用的投放执行次数从 2 降至最多 1。返回未知不能报计费成功，其他 RPC 回归通过|
|`sync1`|—|sync2|2.1、2.2|两个数据库连接制造逆序提交，参照广告日志作业做独立行为检查点、分页、租约与下一轮低位核对|源 `[1,2]` 和目标逐键相等。重启、同 ID 异内容、合法序列空洞、旧写者恢复有明确结果|
|`event1`|—|event2、edge|2.4 的受理层|先固定旧版 `[1,1,2]` 部分提交风险，新增受控事件号及摘要，受理、源行、可靠发件同事务。先在服务层验证|同号同义只一次，同号异义拒绝，不同号同一评分保留两次。新写失败不遗留半条，原 C15B 测试保持通过|
|`lab1`|—|lab2|5.1、5.3 的 W0|核历史提交的场景目录、资源归属、离线复核、异常中止，验证多工作树锁的实际边界。保留旧组件入口|错库、错进程、过期 XML、跳过、跨批摘要和资源未回收都无法通过。提交驱动接口和最小假输入示例|
|`rank1`|—|rank2|3.1、3.4 的基线|固定普通、解释、规则、ONNX、缺模型、空召回和缓存命中。用现有 `RankRouter.Decision` 验明实际路径，检查同窗计数和进程重启|选择、实际执行和交付数分开。输入不足标未核实，不能靠增加实验桶曝光数证明模型运行|
|`search1`|—|search2、search3|6.1、6.2、6.3 的评测准备|沿用 79 条公开回归和种子 327，补词族去重、跨分区泄漏与校准退化检测。只准备盲评格式，不看独立测试结果|能拒绝训练与留出的同族泄漏、同批少一组策略、无效标签和退化制品。锁定评价脚本与指标定义|

### 第二批　分支独立推进，到交接点再汇合

|任务|必须全部完成|完成后检查|对应细则|实施与退出条件|
|---|---|---|---|---|
|`ad2`|ad1|ad3|1.1、1.3|拆纯候选和最终位确认。频控、同物品去重、裁剪、无位置、撤权后均不得留下有效曝光或消费。受控 FEED 仅支持已有单槽，搜索另验|
|`ad3`|ad2|s1|1.4、1.5|旧转化建立同资格唯一受理，事件失败不扣费。核两种宿主、CPM/CPC/CPA、原号回查、跨日及补发。复用现有投放接口，若必须改 proto，先取得公共契约提交|
|`sync2`|sync1|s2、sync3|2.3、2.5 的重建|`--full` 改为预检、暂存、独立复核和原子发布。拒绝错库与意外空源，注入中断和锁超时。旧目标可读、摘要不变，重建与独立全量一致|
|`event2`|event1|s2、sync3、event3|2.4、2.5 的协议|实现默认关闭的新版批量适配和逐条回执，旧版不破坏。测空值、1/1000/1001 条、断响应、同批重复、越权和停机恢复。交付预期请求与响应样例|
|`edge`|event1|s2|2.4 的入口与错误码|集成负责人先复核现有路由是否已匹配。只补确实缺失的鉴权、限额、路由和统一错误目录。用 event1 契约样例验证，保持关闭。若无需改动交付无需变更的证据|
|`lab2`|lab1|cases、ops1|5.1、5.3、5.4|按冻结清单派发固定驱动，先打通 14。后续驱动按文件交付给此任务的负责人逐个注册。模拟失败、阻塞、仅测量和恢复。未知代码不得回退为组件成功|
|`s1`|ad3|s2|1.5|两种宿主对账和失败重试逐项复验。未展示收费、重复消费、不明金额差均为零。至此只确认已验证的隔离范围|
|`s2`|s1、sync2、event2、edge|s3|2.5|从受控批量提交走到 `user_behavior`，再同步到 `behavior_log`。逆序提交、部分失败、丢确认和重建失败分别验证。移交一致的行为快照与删除水位|

### 第三批　固定模型、反馈和实验依赖

|任务|必须全部完成|完成后检查|对应细则|实施与退出条件|
|---|---|---|---|---|
|`sync3`|sync2、event2|rank2|3.2、7.1 的数据部分|用隔离样本预演数据截止、特征代、热门榜、修订、删除、向量及召回版本复核。正式用于 s3 的输入须与 s2 封存结果一致，变动则重建|
|`event3`|event2|rank3|4.1、4.2、4.3|原 25 的 v2 基线和新建议分开。先做低分覆盖、乱序和全看完反例，再做独立 Flink 整窗替换、双实例反馈代及迟写。旧窗不得覆盖新窗|
|`rank2`|rank1、sync3|s3、rank3|3.2～3.5|挂载只读组合，逐实例核参考分、缺员、错范围、旧依赖和回滚。实际网关核对普通请求。依赖样本变化时重新跑全组|
|`s3`|s2、rank2|s4、ops1|3.5|同一已核验快照、两台独立实例各 10 个正常请求均实际 ONNX。另计故障回退组。缺获准制品时隔离和目标结论分开|
|`rank3`|rank2、event3|s4|4.4、4.5|隔离解释与覆盖，调试业务写入增量零。核已签发、可见和实际采用，四次可见、一次有效点击重算为 0.25。与事件方复验缓存和反馈时序|
|`s4`|s3、rank3|cases、search2、search3、ad4|4.6|逐事件真值、跨实例反馈、空窗清理和诊断差异齐备。若语义变动，先重建 sync3 输入并复验 rank2、s3，再接受本阶段|

### 第四批　专项复验、算法与发布准备

|任务|必须全部完成|完成后检查|对应细则|实施与退出条件|
|---|---|---|---|---|
|`cases`|lab2、s4|s5|5.2、5.3|按[下方分工](#cases)执行 W1～W6。各脚本可在 lab1 接口确定后先用合成输入开发。独占实测须等编号前置就绪，依赖故障只暂停对应场景|
|`s5`|cases|s6|5.4|21 项、74 个唯一组合逐项登记。驱动是否可运行、实际结论、目标达标状态分开。漏项、缺反例或只放固定成功结果不得通过驱动验收|
|`search2`|search1、s4|s6|6.2、6.4|先做词典、输入法和图文生命周期验证。38～41 对应场景有有效基准后再做五臂检索对照、正常预算及图文评测。没有图片授权只做本地样板|
|`search3`|search1、s4|s6|6.3|独立变更 `ObjectiveSamplesJob`、训练器和五头模型校验，分四个时间窗，先固定选择再开留出。会话增益另测，要求 12、35 的有效证据|
|`ad4`|s4|s6|6.5|在隔离账务上验证 DFM 与增量估计。10、11、12、18、23 前置分别通过后才使用对应结论。控制和未知组不投放不扣费，试算对真实预算零增量|
|`s6`|s5、search2、search3、ad4|ops2|6.6|每条线分别写可复核对照、资源成本、保护指标及候选去留。重跑受影响专项。某候选退化可以保留稳定基线，不能用缺失评测证明通过|
|`ops1`|lab2、s3|ops2|7.1、7.3|准备负载清单、同窗观测、依赖故障、权限变更及告警处置。先做不占用整机的校验与小流量隔离反例，确定主备兼容条件|
|`ops2`|s6、ops1|s7|7.2、7.4|对选定版本独占运行双实例容量、过载、两种宿主联合恢复和反向切换。按业务、来源、模式记录指标和未决项，禁止两组同时注入故障|
|`s7`|ops2|结束|7.5|复核 CI、兼容客户端、版本成员、告警处置、备份、资金守恒与授权。给出限定范围的发布建议。未批 SLO、RTO、RPO 时只报测量值|

**一个交错执行的例子**　如果 `sync1` 先完成，②可以立刻做 `sync2`。①仍在复现丢响应时，③先交 `event1`，④据此处理 `edge`。若投放测试受阻，②可用隔离输入预演 `sync3`，⑤可继续核 `rank1`。正式 s2 验收等 s1 完成，后续只替换缺口输入并重跑受影响断言。已可独立证明的回归无需空等。

**测试数据并行交付。** 本批已提供 15 表共 61,722 行、451 条检索查询、2,054 份流式投递和离线专项输入。`data` 单独负责生成及校验[隔离业务样本](../../../test-data/parallel/README.md)，与首批六个任务无代码依赖。分支可先用各自最小夹具。跨服务联调前统一接收一次通过校验的同批样本，不共享可写数据库。训练、效果和恢复另用[专项样本](../../../test-data/parallel-labs/README.md)。样本和判定程序都属于测试输入，不能冒充已运行的 74 个场景。

拿到数据包后，协调人用 `python3 -B test-data/parallel-labs/pack.py "$ROOT"` 核对同批文件并共享只读路径。`ad1` 取 `business/ad*.csv`，`sync1` 取 `business/user_behavior.csv`，`event1` 取 `business/requests.json` 和 `labs/events/batch-2.json`，`lab1` 取 `labs/operations/reject/`，`rank1` 取 `labs/experiment/`，`search1` 取 `labs/search/queries.jsonl`。断响应、倒序提交等故障由各自隔离测试制造。

<a id="files"></a>
## 4　哪些文件能改，哪些必须交接

目录名只用于定位。下表的**文件组和业务职责**决定修改权。例如 `recsys-offline` 内有同步、实验、广告样本和多目标任务，不能把整个模块都交给一个窗口。测试、Mapper XML 和迁移跟随对应业务所有者，同一文件只由一处修改。

|负责人|允许独立修改的主要文件|跨线时的分界|
|---|---|---|
|ad|[GrpcAdServingGateway](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/ad/GrpcAdServingGateway.java)、`InProcessAdServingGateway`、`SearchAdsOrchestrator`、`FeedOrchestrator`、[AdPipeline](../../../recsys-ad/src/main/java/com/recsys/ad/AdPipeline.java)、投放端 `trade/`、账务 Mapper、归因、预算及广告主目录|广告管理和计费由投放方解释。不得改自然推荐的 `RecommendOrchestrator`、客户端价格或其他 RPC 重试。修改 `ad_serving.proto` 前由集成方协调兼容提交|
|sync|[SyncBehaviorLogJob](../../../recsys-offline/src/main/java/com/recsys/offline/SyncBehaviorLogJob.java)、`BehaviorLogMapper`、`BehaviorCopySourceMapper`、独立同步迁移、`DatasetFeaturesJob`、`FeatureRevisions`、`DatasetPipeline` 及 `ReleaseQuality`|只读原 `user_behavior`。不改行为表定义、广告同步、报表归因或五目标训练器。阶段三提供特征版本，不能直接切引擎|
|event|[BehaviorService](../../../recsys-behavior/src/main/java/com/recsys/behavior/BehaviorService.java)、`BehaviorController`、`BehaviorEventRepository`、行为端 Mapper 与迁移、[RecallInputMapper.xml](../../../recsys-recall/src/main/resources/mapper/recall/primary/RecallInputMapper.xml)、可靠窗口、Seen 及反馈缓存|受控事件号用独立 DTO，不直接改旧 `BehaviorEvent`。负责兴趣种子与投影，整页组装改动交给 rank。会话投影由 event 写，得分消费交给 search|
|rank|[RankRouter](../../../recsys-rank/src/main/java/com/recsys/rank/RankRouter.java)、`RankAdmission`、`RecommendOrchestrator`、`DiagnosticBoundary`、`ExposureLogger`、`FrozenFeedback`、`VerifiedExperimentJob`、[排序预检](../../../scripts/check_rank_readiness.py)|消费固定版本，不能原地覆盖 sync 的特征。`MultiObjectivePolicy`、`ObjectiveModel` 属于 search。诊断需要投放纯函数时由 ad 发布接口|
|search|`SearchExecution`、`SearchFusion`、`SearchPipeline`、`PersonalSearchService`、`SessionInterestScorer`、`ObjectiveSamplesJob`、`ObjectiveModel`、[train_objectives.py](../../../recsys-offline/train/train_objectives.py)、`batch2_search.py` 及其测试|不改共享兴趣 SQL、正式实验定义或已封存词族。search2 与 search3 只有分开文件和独立评测资源时才能再拆|
|lab|[batch2.py](../../../scripts/batch2.py)、[batch2_resources.py](../../../scripts/batch2_resources.py)、`batch2_suites.json`、资源和证据测试、观测与恢复编排|收集其他领域的驱动声明，统一注册。只复核业务事实，不能为让报告变绿自行改判定或替业务方修数据|
|data|`test-data/parallel/` 的业务种子、限定范围验证和清理。`test-data/parallel-labs/` 的离线专项输入由集成方补充|按导出清单分发只读原件，故障用例在各自副本变异。目录、业务种子和算法夹具不得仅凭同名 ID 合并|

**由集成负责人串行处理的文件**

1. 协议和入口包括 `contracts/`、共享 DTO、`recsys-proto/src/main/proto/`、错误码生成文件、网关三套路由及限额配置。领域方给出兼容样例和建议差异。集成方核对重名、旧客户端和关闭状态，再分配一次独占编辑权。可复用现有接口时跳过公共修改。
2. 基础配置包括根及各模块 POM、`application*.yml`、`docker/`、`scripts/dev-local.sh`、`.github/workflows/`、前端路由与锁文件。共享迁移按实际库和迁移目录检查最新编号，分配新号。已执行的 SQL 不改写。新增表和列写注释，Java 手写业务 SQL 放 Mapper XML。
3. 进度仅由协调人按既有项目位置更新，任务分支不同时写 `CODEX_PROGRESS.md`、`PLAN.md` 或本文件。基线检查时原目录有本地启动、Compose、权限说明和进度修改，不能当成本批输入。其他工作树的内容、分支、未跟踪输出原样保留。
4. 本轮先用[现有页面和组件树](SEVEN_STAGES.md#common)验收。`/feed`、`/search-ads` 由 ad 提供断言，`/recommend`、`/experiment` 和报表由 rank 提供，`/me/feed`、`/me/search` 由 event 和 search 分别提供。lab 复核加载、无数据、撤权、超时、未知回执和恢复。若要做中大型前端功能，另按 [AGENTS.md](../../../AGENTS.md) 完成前端规划、独立评审和批准后再修改界面。

<a id="contracts"></a>
## 5　上游交什么，下游何时可以换成真实结果

|提供方 → 使用方|最小交付|可提前做的验证|交接拒绝条件|
|---|---|---|---|
|ad → rank、lab|操作号、最终位置、资格号、计费类型、原预算日、精确金额、结算状态、回查结果。`PUT/GET /api/delivery/v1/operations/{id}` 与回执仍按 [18 号契约](INTEGRATION.md#pilot-wire)|固定候选和可见时间测去重、隐藏、999/1000 毫秒、频控和跨日|用竞得代替展示，未知重复签发，混用旧模拟预算和受控资金|
|event → edge、sync|原单条及批量样例，新受控接口提案 `POST /api/behavior/v2/batch` 的 `clientEventId`、动作、原业务字段与逐条状态，源行 ID 和发件事件号分开|先复演 `ACCEPTED、DUPLICATE、CONFLICT、REJECTED、UNKNOWN`。旧版继续保留部分提交|同号不同意图成功、主体不匹配、服务端时间参与重试摘要、发件和源行不同事务|
|sync → rank、search|来源指纹、快照截止、修订和删除水位、反馈口径、`datasetId`、固定特征代、字段顺序、向量空间、清单摘要及有效期|先用冻结夹具验证读取、拒绝错代及参考分|同批同号异内容、缺片、数据集不符、来源不明、五维与八维误用|
|event → rank、search|反馈版本、事件原号、窗口结束时刻、消费下一位点、Seen 代、兴趣与屏蔽真值表|先用迟到、反序、重复、空窗和时间边界测试计算|重投延长有效期，旧窗盖新窗，硬屏蔽通过补位重新出现|
|rank → lab、算法方|请求号、分配、实际服务、回退原因、制品、启动号、成员有效区间和曝光来源|独立验证 `requested=onnx` 但 `served=rule`、无推理的缓存命中和缺证样本|只给桶名或累计数、缺失败请求、把调试流量计入真实分母|
|lab → 全部驱动|固定 `item、case、runId、scope、revision`、输入摘要、资源上限、步骤事件、断言、失败点、恢复证据及退出码，按 [LAB](batch-2/LAB.md#bootstrap) 解析|先用合成事件验状态机、非法输入和离线复算|跳过冒充通过、后写覆盖前一次失败、错范围和跨批拼装|

**契约变更顺序**　先交一组成功、一组冲突和一组未知结果样例。接收方先能识别新字段和未知值，消费端随后升级，生产方最后打开受控写入。旧版本无法安全解释时保持关闭。变更交接内容要列出失效的下游结果和复验编号，不能复用旧结果来证明新版本。

<a id="cases"></a>
## 6　74 个专项按文件分工

场景名与断言见[逐项接入表](SEVEN_STAGES.md#stage-5)，完整契约见 [LAB](batch-2/LAB.md#cases)。编号总数与场景数分别统计。由下列负责人唯一维护 `scripts/` 下的对应驱动与测试。未存在的文件按原方案新增，注册统一交给 lab。

|负责人|原编号|场景数|驱动文件|需要协作的部分|
|---|---|---:|---|---|
|ad|17、18、23、45|15|`batch2_catalog.py`、`batch2_trade.py`、`batch2_uplift.py`、`batch2_finance.py`|sync 提供 10/11，rank 提供 12，lab 组织 13|
|sync|10、11|7|`batch2_cvr.py`|同一个脚本只由 sync 写，ad 做广告评分宿主与竞价入参验证|
|event|07、15、22、35|15|`batch2_feedback.py`、`batch2_personal.py`、`batch2_windows.py`|15 和 35 共用 personal 驱动，search 提供会话分数参考|
|rank|04、12、20|11|`batch2_recall.py`、`batch2_experiment.py`、`batch2_versions.py`|20 先给只读基线，再核发布、成员交集与回滚|
|search|38、39、40、41|11|`batch2_search.py`、`batch2_images.py`|38～40 共享一个检索脚本，提前给 08 提供词典和搜索输入|
|lab|08、13、14、19|15|`check_isolated_feed_load.py`、`batch2_identity.py`、`batch2_observation.py`、`batch2_recovery.py`、`batch2_snapshot.py`|只负责实链和证据。13 需各域核对权威数据，45 完成后再跑 13 的受影响场景|
|合计|21 项|74|逐项以 `(item,case)` 唯一|同一组件可以跑一次，但不能把一份结果冒充多个场景通过|

### 可并行写驱动，实测按 W0～W6 排队

|批次|可分头准备|必须等待的结果|
|---|---|---|
|W0|lab 完成预检和最小运行。六条线各给一份正常及失败输入|把组件 PASS 与专项 NOT_RUN 分开，资源身份和中断清理能核实|
|W1|lab 做 14 双组织，rank 做 04 四路，sync 冻结输入|先有 02、09、06、25、05。14 的隔离身份是 16、27 的前置。04 通过后与 01、03 一起复核 33|
|W2|rank 先做好 20 的只读初始化。event 串行推进 15、07 和 22，ad 做 17，lab 做 19，search 做 38，sync 做 10，rank 补 20 余项|15 依赖 14、16、30 与 20 只读基线，07 的跨进程结果在 15 后核。10 依赖 33，22 依赖 16。冻结 26、28 的共同证据|
|W3|sync 做 11，ad 做 18 后做 44，event 做 35，search 做 39，lab 做 08 和 19 的故障部分|11 等 10。18 等 17、29、30，先装 42/45 最小依赖。35 等 22、34。39 等 38、34。08 等 29、31，混合组另等 38 搜索预检|
|W4|rank 复核 12，search 做 40 后做 41，ad 先准备 23|12 等 11、15、20、26、28。40 等 08、38、03、34。23 等 11、12、18|
|W5|各领域冻结快照与独立预期值|08、12、17、18、19、22 → 13 基本恢复 → 联合 18、44 验 45 → 带 23、35、41、45 增量状态复跑 13。两个宿主分开顺序演练|
|W6|领域负责人复算，lab 汇总|74 个组合按唯一键逐项核对。`PASS、FAIL、BLOCKED、NOT_RUN、MEASURED` 分开统计，保留失败与重试关系|

<a id="resources"></a>
## 7　同一台机器上的并行边界

|资源|可以同时做什么|必须分开的部分|
|---|---|---|
|Maven、训练|不同树有独立 `target`、模型目录和日志。按任务配置 `-Dmaven.repo.local="$CACHE"`，首次可用独立本机缓存副本|[根 POM](../../../pom.xml#L284) 在 initialize 安装 SDK。写同一 Maven 仓库时串行执行。批次脚本自建子进程、使用离线 Maven，先核实际缓存和依赖|
|PostgreSQL、Redis、Kafka、Flink|各线优先用隔离 Testcontainers、随机端口和独立数据副本。输入目录只读|禁止共用可写的表、Redis 前缀、消费组、主题、Flink 检查点或删除水位。两个工作树使用同一 Docker daemon 并不隔离资源|
|Compose 与开发栈|只读检查当前镜像和服务归属|[Compose](../../../docker/docker-compose.yml) 有固定项目名、容器名和端口。单改 `-p` 不能消除冲突。不要复制原 `.env`、重启日常栈、接管 `dev_infra` 或按名字批量清理|
|浏览器与身份|不同项目配置、端口、浏览器身份和输出目录均确认隔离后并行|默认 4173、Feed 4185、点击转化 4186、决策 4187 等为固定端口。同配置串行，冲突就换时段，不杀占用进程。OIDC 回调、组织和受众必须配套|
|专项运行器|纯 Python 用例和独立事件解析可并行|[当前锁](../../../scripts/batch2.py#L328) 取 `--absolute-git-dir`，不同工作树会得到不同路径。补齐协调前由 lab 单点调度整栈执行，不能把锁当跨树保护|
|整机测量|另一台真正独立的机器可做不相关工作|容量、共享后台竞争、故障注入、联合恢复和反向切换各占一个独立时段。暂停本机其他构建和训练，实验规定的后台负载只由该轮驱动启动|

**冲突处理**　先记录资源归属、运行号和证据。固定端口、锁、资源额度或模型不可用时，先补纯单测、回放与接口契约。必测场景保留未验状态。输入有换版时，从最早受影响的检查点重跑。

<a id="worktree"></a>
### 每个任务启动前准备工作树

从原仓库内执行。`RUN`、`BASE` 用协调人给的值，`TASK` 取任务号，例如 `ad1`。下例只用于首次创建任务工作树。若已存在工作树或同名远程分支，停止创建并查归属、提交和未交付内容。接续本人同一任务时直接使用已核对的树。

```sh
set -eu
: "${RUN:?缺少本批 RUN}" "${BASE:?缺少共同提交 BASE}" "${TASK:?缺少任务号 TASK}"
case "$TASK" in
  ad[1-4]|sync[1-3]|event[1-3]|rank[1-3]|search[1-3]|lab[12]|edge|ops[12]|cases-ad|cases-sync|cases-event|cases-rank|cases-search|cases-lab|integrate) ;;
  *) echo "未登记任务号"; exit 1 ;;
esac
printf '%s\n' "$RUN" | grep -Eq '^[0-9]{8}-[0-9]{6}$'
printf '%s\n' "$BASE" | grep -Eq '^[0-9a-f]{40}$'
BRANCH="work/recsys-$RUN/$TASK"
TREE="$HOME/.local/share/git-worktrees/recsys/$RUN-$TASK"
git fetch origin
git cat-file -e "$BASE^{commit}"
git cat-file -e "$BASE:docs/plans/recsys-upgrade/PARALLEL.md"
if ! git merge-base --is-ancestor "$BASE" origin/main; then
  git merge-base --is-ancestor "$BASE" "refs/remotes/origin/work/recsys-$RUN/integrate"
fi
git worktree list
test ! -e "$TREE"
if git show-ref --verify --quiet "refs/remotes/origin/$BRANCH"; then
  echo "已有同名远程分支，先核对归属"
  exit 1
fi
git worktree add --no-track -b "$BRANCH" "$TREE" "$BASE"
cd "$TREE"
test "$(git rev-parse HEAD)" = "$BASE"
git status --short --branch
```

各工作树先分别核对本机 JDK、Maven、Docker、Node、Python 和模型输入。仓库忽略数据集、虚拟环境与部分模型，新树默认不含这些文件。不要把正在写入的原始模型目录当作固定输入。准备好依赖再构建，未授权样本不复制。

### 首轮最短回归

下表是现有入口。新缺陷测试与新断言必须随实现加入，现有套件通过不能替代新反例。Java 通用命令用 `mvn -B -pl "$MODULES" -am test -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=$TESTS"`，配隔离缓存后执行。逐类核对本轮 Surefire XML 和跳过数。

|任务|模块或命令|现有用例|
|---|---|---|
|ad1|`recsys-rec-engine,recsys-ad-serving`|`GrpcAdServingGatewayFallbackTest,AdServingGrpcErrorContractTest,PilotTradeLoopbackPostgresTest`。另加旧接口真实代理丢应答测试|
|sync1|`recsys-offline`|`SyncBehaviorLogPostgresTest,SyncAdEventLogPostgresTest`。另测两个独立实例和低位补扫|
|event1|`recsys-behavior`|`BehaviorServicePostgresTest,BehaviorEventsPostgresTest,BehaviorEventsKafkaTest`。另测非 CLICK 逐条幂等和事务边界|
|lab1|`python3 -B scripts/test_batch2.py`、`python3 -B scripts/test_batch2_resources.py`|按 [5.3](SEVEN_STAGES.md#stage-5) 先跑 08/14 的组件计划和预检。资源就绪后才实跑|
|rank1|`recsys-rank`|`RankEvidenceTest` 以及 `python3 -B scripts/test_rank_readiness.py`。真实模型与网关另跑隔离探针|
|search1|`python3 -B scripts/test_batch2_search.py`|复用 [五目标样本](../../../scripts/check_local_objectives.py)，语料去重和校准反例另验|

<a id="merge"></a>
## 8　谁合并，什么时候合并

1. **工作窗口交付。** 在自己的工作树检查状态、变更及暂存差异。只提交本任务，用 `git push -u origin "$BRANCH"` 推送工作分支，记录完整提交号与实际测试。任务结束后不在原目录切分支，不自行推进主线，不改别人的提交。已知结果不明的推送先查远程引用。
2. **协调人收取。** 首轮从共同基线建立 `integrate` 工作树。取每份已交付的完整 SHA，检查它与约定基线之间的文件、提交和前置。临时追加的改动重新审核。前置缺失、混入其他任务或改了未交接的共享文件时，退回该提交。其他独立提交照常验证。
3. **按依赖小批合入。** 同一时刻只合一个确定的提交或完整任务分支，保留提交与回退边界。第一轮建议先核 `ad1 → sync1 → event1 → lab1`，`rank1、search1` 独立插入。这个次序仅用于减少冲突，互无依赖的提交谁先完成谁先集成。每次合入后检查差异、触及路径和定向回归，推送已验的 `work/recsys-$RUN/integrate` 分支，发布该完整 SHA 供后续工作树消费。禁止把整个未验分支交给下游。
4. **处理重叠。** 同名迁移先核数据库是否执行过，已执行编号不重用。协议冲突由原负责方给出兼容版本。报表与统计冲突先比较输入和计数，不能直接选一边覆盖。集成树出现无法确认的冲突时保留现场，在无未保存工作的前提下中止当前合并，原任务分支另补提交。禁止强推或改写共享历史。
5. **主线交付。** 复核最新 `origin/main`。若主线前进，在集成树合入新基线，重跑受影响验证。只把已满足对应验收范围、可独立发布或保持关闭的变更推进主线。部分就绪时从最新目标另取已验提交集合，不能夹带未验代码。检查项目必检、CI、兼容性和部署触发。主线更新仅由协调人进行，推送后再次核远端包含全部目标提交。
6. **CI 与清理。** 当前 [CI](../../../.github/workflows/ci.yml) 对同一分支新推送会取消上一轮，[控制台 CI](../../../.github/workflows/console-ci.yml) 另有路径条件。按可验证批次推送，记录最新同一提交结果，取消和跳过不算通过。只有已合入、确认无未提交及需保留文件、无其他人占用的本任务新树才用 `git worktree remove` 清理。既有工作树和不明资源保留。

### 哪些结果需要重跑

|变化或阻塞|继续并行做|暂停和复验|
|---|---|---|
|广告接口、报价或资格变化|行为同步、窗口、自然搜索独立开发|重跑 ad1～ad3，18、23、44、45 和 13 受影响的账务恢复。原号未知先查，禁重扣|
|行为契约或同步来源变化|模型缺件、纯函数、运行器故障检查|重验 event1、event2、sync1、sync2 和 s2。输入变动后重建 sync3，复验 07、15、22 与受影响的统计、训练|
|反馈语义、向量或特征代更新|调试零写、纯授权和账务重放|旧指标不混用。重新固定输入，再验 rank2、rank3、04、20、35、40 和模型保护条件|
|身份提供方缺少可信会话或组织授权|数据库回归、脚本拒绝路径、无会话对照|相应 14、15、35 实链标受阻。不得伪造身份令牌或用浏览器替身补齐实测|
|没有独占机器、正式恢复目标或独立盲评|小样本回归、准备只读材料和拒绝用例|08、13 的容量与恢复分开记录，缺目标可仅测量。盲评和收入提升结论保留待验|
|任一越权、重复消费、丢失已确认行为、重复写者或版本混用|只继续不依赖问题数据的线|停止受影响路径的新写与流量。保留查回、续办和发件义务，回滚到已验组合。禁止用清空数据或重置消费者来消除差异|

<a id="handoff"></a>
## 9　窗口结束时直接贴回这份摘要

每次只交本任务的一段，放在会话交接或既有评审记录中。协调人保留一次共同基线和各任务实际提交即可。无需创建六份进度文件。

```text
任务号、分支、工作树
起点 BASE、直接前置与最终提交 SHA
改了哪些文件，哪些公共改动需要协调人处理
修复前如何复现，修复后对应输入和实际结果
执行的命令、通过数、失败数、跳过数及未覆盖范围
样本版本、证据路径、资源归属和回收状态
可并入的范围、下游现在能启动的任务
仍阻塞的事项、需要失效重跑的编号及回退方式
```

**收齐首轮结果后给集成窗口的指令**

```text
读取 docs/plans/recsys-upgrade/PARALLEL.md。你只负责本批集成。核实以下任务分支的基线、完整提交与归属，在独立 integrate 工作树按直接依赖合并已验证的提交。处理公共文件、执行交叉回归、提供下一批固定 BASE。未验改动不要进入 main。沿用已有 Git 授权和部署边界，保留其他工作树与未决义务。最后列明本轮可继续的任务号、阻塞和实际验证范围。
```

[回到首轮分工](#start) · [按阶段查看全部技术要求](SEVEN_STAGES.md)
