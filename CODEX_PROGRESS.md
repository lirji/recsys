# 独立任务 · 2027-01-02 控制台 E 阶段

基线 `4fc9a658`，分支 `feat/console-e`。后端 `78eaba85`、页面与回执 `487080bc`、隔离回放 `94506c65`、时效 `7834bb2c`。前端、定向后端、独占授权和隔离故障回放通过。完整核验范围与 F 待验项见 [E 验收记录](docs/plans/recsys-upgrade/CONSOLE_E.md)。未开启目标环境能力，未进入 F。

---

# 独立任务 · 2027-01-01 控制台 C 阶段

从 B 的 3351195a 独立分支 feat/console-c 继续。后端 6e84db45，前端 9d66f358，隔离联调 b470c3f2，宿主隔离 ccef664d。当前处于分支验证，不具备合入或部署结论。范围、开关、验证限制、D 公共文件与 E/F 联调见 [CONSOLE_C.md](docs/plans/recsys-upgrade/CONSOLE_C.md)。本机证据在 ~/Downloads/recsys-C-3351。未进入其他阶段。

---

# 独立任务 · 2027-01-01 控制台 D 阶段

B 基线 `3351195a`，分支 `feat/console-d`。审核与隔离日账 `fa50eda5`，控制台与试点联调 `ccc103ee`，模拟防混库 `d17b32f4`，独占登录验证 `8c059dbf`。全量 verify 因未改动的 RealtimeProjectionRedisTest.java:72 失败停在召回模块，独立复现，保留任务分支待集成，验证与回退见 [CONSOLE_D.md](docs/plans/recsys-upgrade/CONSOLE_D.md)。Q6 未签收，正式收入保持不可用。仅隔离验收，未部署。

---

# 独立任务 · 2027-01-01 控制台 B 阶段

基线 `e29fa7f6`，分支 `feat/console-b`。后端 `f5a2377f`、控制台 `9e76871d`、隔离联调 `707c2d52`、预览隔离与网关测试 `6a195bd2`。本地分段验证通过，条件跳过与复验、默认关闭的功能、演示种子和回退见 [CONSOLE_B.md](docs/plans/recsys-upgrade/CONSOLE_B.md)。C、D 从含此记录的远程 main 同一提交起步。未启动后续阶段。用户追加要求为交付后更新本机 Docker 9095 栈并另起独立 B 演示，保留原栈配置和共享数据。

---

# 独立任务 · 2027-01-01 控制台 A 阶段

基线 `8c07dcc2`，分支 `feat/console-phase-a`，实现与测试至 `03aa1791`。A1–A5 本地隔离验收通过，权限矩阵、恢复规则、分段验证、跳过项与回退见 [CONSOLE_A.md](docs/plans/recsys-upgrade/CONSOLE_A.md)。B 未启动。目标部署未改动。下方历史任务保持原状。

---

# 当前任务：ER-S16B 广告主状态与跨owner批次（本地DONE / PASS）

唯一实施状态：`docs/design/enterprise-reliability/IMPLEMENTATION_SLICES.md`。请求7fe6f115；任务分支`feat/er-s16b-catalog-fanout`，基线A实现6fe79594和设计5c0f2901保留。恢复入口`.dev/codex-flow-reliability/round-7fe6f115/{checkpoint.json,delivery.json,handoff.json,TEST_RESULT.json}`；先核对实际Git、精确CI和运行任务，不重复未知副作用。

B最终同一次目录门禁141项/17类零失败错误跳过，15:10；另真实SDK/SpiceDB/HTTP status manage PASS，源码403项指纹一致。A/B必要验收闭合，父S16 DONE；B实际提交、正常ff/push及新CI终态以delivery/handoff记录为准。前置A精确CI38983151163已9/9成功。B交付后返回父；S17～21仍待后续回合，S22～25暂停。

11保护、37旧迁移fixture、59旧SQL、A已发布V001、正式C16、用户改动及以下历史保持。B追加V002，交付后同样不可改写。无部署/共享启用/清理/worktree/stash/reset/clean/强推/递归编排。

---

# 已完成独立任务：2026-10-16 本机 Docker 最新代码部署（DONE / PASS）

权威状态与恢复入口：`.dev/deployments/latest-1f77eb4d0378/PROGRESS.md`，结果见同目录`deployment-result.json`。已部署`1f77eb4d037844199c922cd2bf92ea230fc0a56f`到本机recsys全部9应用；8服务健康、21项smoke、实际JAR摘要及浏览器验证通过。CI最终全绿；原数据、功能开关和用户改动保留。回退镜像清单同目录，无本任务运行进程。本任务不续做下方企业可靠性开发，原任务交接保持。

---

# Codex Progress

当前任务：2026-10-16 用户明确恢复企业可靠性 S13B/C、S14～S21，持续实现、验证和 Git 交付。权威状态：`docs/design/enterprise-reliability/IMPLEMENTATION_SLICES.md`；设计与恢复入口：同目录 `C13_DESIGN.md`、`PLAN.md`。S22～S25 不在本轮范围；仅 Sandbox，不部署生产、不启用共享 CPC/CPA。

原目录`/Users/liruijun/personal/LLM/recsys`，当前分支`feat/sandbox-reconciliation-report`，基线/main/origin-main=a3bfb3bb。S13B=600989e7、C1=1482947c、C2=a3bfb3bb均正常提交/ff合并/push；A/B/C本地完整PASS，见ER-S13_RESULT和各分片验收。C2协议/真实TCP/PG/CLI16项、相关回归32项、恢复专项8项、TS类型/格式通过，hygiene有限制无阻断。S13B CI38851321776部分成功后被新提交取消，不是整轮全绿；最新a3bfb3bb的console-ci 38853983179和CI 38853983215均已completed/success，后者7门禁全部成功。S14运行任务见下。

当前S14五维规划及独立复审PASS，实现/测试尚未Git交付。真实HTTP+TCP+PG原11项PASS，新增默认false/坏响应2项待跑；前端类型检查及8项API/组件测试PASS，首轮刷新按钮可访问名受装饰icon影响已修复。grpc环境浏览器enabled/default-off两项PASS，真实三族账户消费0.600006、资金与投影状态分开、查询/刷新/权限拒绝恢复/390宽无溢出、所有资金表逐行不变。截图已实际查看；补充横滚提示后需用最终版再拍。两种engine环境均使用advertiser→owner TCP只读路径，不能冒充不同engine调用链测试。真实SpiceDB验收运行session62975，日志/tmp/recsys-s14-real-authz.log；脚本使用既有隔离763ca23e jar，不改外部仓库。首次宿主表名错写qualification已改为实际settlement；前端lint的故意精度丢失字面量已改为Number(原string)，待复验。下步真实授权结论→in-process环境浏览器→HTTP13项/前端全回归/构建/hygiene→S14提交合并push→S15～21。保护指纹/tmp/recsys-er-resume-protected.json；七项用户文件及console/test-results不stage不清理。采用frontend-implementation、runtime-and-deploy及相关视觉/状态规范，原AntD主题；本轮不部署不启用共享CPC/CPA。

上一任务 ADV-UI-02 DONE/PASS，完整记录 `docs/design/sandbox-click-conversion-ui/RESULT.md`；仅 console 发布源码 `19f58e8c`，两项新开关 false。发布证据与回退文件 `.dev/deployments/adv-ui-02-19f58e8cb133/` 保留。

已采用 `~/.codex/architecture-standards.md` 的业务建模、配置治理、持久化事务、分布式契约、并发安全验证、发布治理章节。后续按涉及范围补读。以下另一项任务的暂停交接原文保持。

# 以下为 2026-10-15 的历史暂停交接（当前授权与状态以上方及实施清单为准）

# Codex Progress

> 当前状态：用户主动暂停，先处理其他事项。交接更新于 2026-10-15T16:49:03+08:00。收到明确恢复指令前，不继续S13B或后续开发。

## 任务目标

连续完成docs/design/enterprise-reliability/PLAN.md原企业可靠性DAG S01～S25，逐片实现、验证并按用户持续授权正常提交/合并/push origin/main。原总体计划与五类前端规划已批准，不重开全部规划、不完成一片就停；仅sandbox，不启用生产收费或生产部署。

## 已完成

- S13A已完成并正常提交、ff合并、push到origin/main：`e7838776a0b09904a0d4702589639534901d27ee`（feat(ad): 增加三类资金的一致账户日对账快照）。11项真实PG专项、完整资金链路366项/68类均0失败/错误/跳过。详见`docs/design/enterprise-reliability/ER-S13A_RESULT.md`。

- S01～S10已交付，细节见各ER-Sxx_RESULT；S10=b0b19432。
- S11完整CPC闭环：A365595e2、Bb2c2911a、C1e599b3e5、C2f914f571；旧浏览器fixture名称修复6904889c，继承CI38699749896全部SUCCESS，原失败已关闭。
- S12完整CPA闭环已DONE/PASS：A2f5c3dab、B2d107e28、C1f23ca416；三批CI分别38699749896、38701260200、38702085570全部五门禁SUCCESS。
- S12C2已交付b8cf737b，CI38705469195五门禁全部SUCCESS：严格广告主edit/fullyConsistent、独立engine/advertiser caller、稳定双模式交付、转化回调与原结果查询，原业务事件自身费用不混同资格费用。详见ER-S12C2_RESULT/ER-S12_RESULT。
- C2最终验证：355钱链路/67类0失败/错误/跳过；全仓其余328项/81类0失败/错误、4个既有按需fixture跳过；最终CPA专项45项0失败/错误/跳过；显式广告4+自然5+混排5真实浏览器全部PASS。最后三套脚本实际执行了默认跳过的三个浏览器宿主。

## 已修改文件

- 当前原目录唯一worktree：`/Users/liruijun/personal/LLM/recsys`；当前分支`feat/sandbox-billing-reconciliation`。HEAD、main、origin/main均为`e7838776a0b09904a0d4702589639534901d27ee`。S13A实现基线b8cf737b；不要重复提交或重复合并S13A。
- S13A共6源文件，清单`/tmp/recsys-s13a-source-paths.json`：BillingReconciliation、ReconciliationRepository/Service/Configuration、V016、ReconciliationPostgresTest。
- 最终源指纹`9f3d8e1753aa89dd580a5860c416432e14c7c5a38d1251c40dea40321059a2bb`，验证后未改源码。
- 同步C13_DESIGN、CONTRACTS、BACKEND_ARCHITECTURE、TECH_SELECTION、IMPLEMENTATION_SLICES、SANDBOX_BUDGET_RUNBOOK、ER-S13A_RESULT、S12C2实际交付证据及本文件。

## 未完成

- S13A本地DONE/PASS及Git交付已完成；远程CI尚未结束。Run `38708139517`，对应源码e7838776；交接时security-scan=SUCCESS，build、money-chain-gate、natural-exposure-gate、sandbox-exposure-browser-gate均IN_PROGRESS，不能记为CI全绿。链接：https://github.com/lirji/recsys/actions/runs/38708139517
- 父S13仍IN_PROGRESS；S13B/S13C均TODO。暂停前仅探索B方案，未修改B代码、未正式冻结C13B/C13C契约；B持久化任务、C受控续办/RPC/offline均须完成。
- 原S14～S25继续；S15必须同时包含自然Outbox与旧BehaviorService可靠事件，未跟踪C15A草案不替代原范围。

## 当前问题

- 无当前实现阻塞。S13A真实PG 11项和完整资金链路366项/68类全部0失败/错误/跳过；日志`/tmp/recsys-s13a-postgres-final.log`、`/tmp/recsys-s13a-money.log`。
- Hygiene COMPLETE_WITH_LIMITATIONS，无阻塞；统一formatter及独立Java静态分析未配置，审查细节见ER-S13A_RESULT。
- 7项用户文件指纹`/tmp/recsys-s11b-protected.json`全部不变。保留docker/docker-compose.yml、docs/08-本地运行.md、docs/09-权限接入auth-platform.md、docs/skills/19-工程化-容器编排与可观测.md、scripts/dev-local.sh、PROGRESS.md、C15A_DESIGN.md；不stage。
- console/test-results和忽略env/数据/模型/venv/构建产物保留，无清理授权，无额外worktree。

## 下一步建议

1. 用户明确恢复后，先读本文件、IMPLEMENTATION_SLICES、C13_DESIGN和原PLAN，核对当前分支/工作树。执行`gh run view 38708139517 --json headSha,status,conclusion,jobs,url`，记录S13A实际CI结论；有失败先看日志处理，不重做已交付S13A。
2. 原目录复用任务分支；先将下方B/C探索方案转为正式C13_DESIGN、CONTRACTS、TECH_SELECTION、IMPLEMENTATION_SLICES中的单片范围，再按backend-implementation实施S13B；独立验证、进度、Git交付之后继续C13C。临时笔记不是正式契约，关键内容已保存在本交接中，不依赖/tmp留存。
3. 继续原S14～S25，不因尚未定的生产参数停止独立sandbox工作。

## 重要上下文

- 已批准：SANDBOX、共享硬预算、CNY六位HALF_UP、Asia/Shanghai原预占预算日；跨日不改日；预算不得低于held+charged。图文50%连续1秒、hidden重置；自然natural-text-v1=5000/1000/300000。
- Q-03 CPC和Q-04 CPA已批准统一签发起5分钟、资格最多一次收费、先点击/转化持久化等可见、窗口外/释放后非计费。Q-04本轮用户回答“按照你的建议来”，已落PLAN/CONTRACTS，不再询问。
- CPA资格purpose=conversion-qualification，quoteId=qualificationId；业务键(SANDBOX,advertiserId,eventId UUID)，occurredAt UTC至微秒。actor来自当前授权，原actor只审计不参与内容幂等摘要。
- ad资金事务保持quote→命令唯一键→原预算日账户，持齐锁后读DB时间，双条件与ledger/Outbox/结果一起提交。额外事件DUPLICATE_QUALIFICATION自身false/null；原WAITING可随资格捕获显示自身实收但原status不变。
- 新能力默认关闭；停新增资格用conversion-preparation-admission-enabled，停新条件用conversion-receipt-admission-enabled，保留owner查询/到期与事件排空。三族relay/projection独立开关。
- CPA RPC展示组只接受独立engine，业务组只接受独立advertiser；HTTP每次强制edit/fullyConsistent，disabled/shadow/ADMIN不能绕过，依赖失败503、deny403、匿名401。内部caller沿现有受控凭据，不宣称共享凭据泄露后的强隔离。
- C2真实HTTP采用MockMvc+真实Controller/Authz/Client，TCP与PG真实；权限SDK/候选/实验替身不证明真实SpiceDB或JWT签发。测试只能使用独占PG/Kafka，不改共享dev_infra。
- S13拟沿ad owner聚合三类账户日权威/投影；offline通过契约驱动。快照必须一致、零元仍对账笔数、缺依赖不转0；任务检查点/fence/重放审计，不能改账本或跨服务写库。细节先正式冻结，不直接把临时笔记当代码规格。

## S13B/C恢复笔记（探索方案，尚未正式冻结）

- S13B建议：单广告主、显式起止原预算日，最多31天作为技术批次界限，非业务保留期；每advance只处理一天，复用A的只读RR快照。每日报告按(taskId,budgetDate)保存且不可变；各日observedAt不同，不宣称整个任务是同一快照。冻结日期范围，不能按MAX(UUID/自增ID)假设提交顺序。
- 考虑追加V017任务与day_result表：READY/RUNNING/COMPLETED/FAILED/CANCELLED；30秒租约、fence/version、nextDate/completedDays、attempts/availableAt/errorType。每广告主最多一个active任务，其他广告主可独立前进。每日期最多20次尝试，崩溃也计次、重启不清零；成功后推进下一日并归零，失败有上限退避和jitter，耗尽FAILED保留部分结果。COMPLETED仅表示核查完成，不表示账平。
- 提交冻结taskId/范围/原因，actor来自可信边界并保留原审计，不进入内容幂等；跨广告主拒绝。claim短事务→A独立只读快照→有效lease/fence条件下结果与检查点原子提交。测试提交前回滚、提交后丢响应恢复、过期旧执行器不能回写。取消不删已保存结果，需先明确取消命令幂等、原因审计及终态不可取消规则。B只内部创建/查询/推进/取消，不先加自动全账户调度器。
- S13C仍是原F12必需：受控原事件续发与指定账户日到期义务续办、可信RPC、`recsys-offline/.../BillingReconciliationJob.java`，真实PG/Kafka恢复后重新对账追平。
- Outbox既有replay仅DEAD。PUBLISHED但缺fact的续发必须保持原eventId/payload/ledger，冻结并审计稳定commandId/actor/reason；READY/SENDING不能抢活跃租约，坏fact/资金差额只标需人工，不能改删历史或重新收费。需正式决定最小等待窗口以免正常消费延迟造成重发风暴，重复命令返回原结果。批次不超过100，禁止自动无界修复。
- 到期held恢复必须限定广告主/原预算日；现有全局expireOne不能直接用作单账户恢复。沿quote→账户锁序、DB时间，不能释放未到期或已捕获。跨步骤失败恢复须查询真实状态，不虚报“本命令改变了N笔”的因果；稳定目标+检查点避免重复或遗漏。
- offline只通过owner契约，不直接写adDb。若新增proto/grpc依赖边，先TECH_SELECTION登记并复用项目现有BOM/版本，hygiene显式批准；独立可信offline caller。S14再接运营API/UI。新表注释完整、SQL集中仓储、默认关闭、保留期未知则不自动删记录。
- 现有可复用：ReconciliationService/Repository/Configuration、BillingOutboxRepository三族固定枚举、ConversionEventsFixture及ReconciliationPostgresTest。V016已交付，不修改旧迁移；现有表事实不可改删。内部BudgetAccount为精确BigDecimal，后续RPC必须金额字符串，不能直接序列化内部领域对象。

## 验证日志

- S13A：`/tmp/recsys-s13a-postgres-final.log`（11通过）、`/tmp/recsys-s13a-money.log`（366通过）、`/tmp/recsys-er-s13a-hygiene.json`。首轮专项仅预期Spring异常子类与当前PG驱动实际映射不符，已改为精确DataAccessResourceFailureException且额外断言PSQLException SQLSTATE=57014，最终两次验证均通过，未放宽断言。
- S13A源清单`/tmp/recsys-s13a-source-paths.json`、交付清单`/tmp/recsys-s13a-delivery-paths.json`；持久证据以已提交ER-S13A_RESULT及Git diff为准，临时日志丢失不等于可伪造测试结果。

`/tmp/recsys-s12c2-{money,nonmoney,targeted,browser-ad,browser-natural,browser-feed}.log`、`/tmp/recsys-er-s12c2-hygiene.json`。首次窄测试还有persistence/online-final/authz日志。最终专项在hygiene修正后执行，最终源指纹见上。

## 本次暂停的工作树说明

- 用户要求先写交接，本轮只更新本文件，不继续实现、测试、提交或触发新CI；本文件作为未提交交接保留，下次交付可纳入显式路径。本次暂停不是因缺业务授权或失败门禁。
- S13A所有实现及验收文件已在e7838776交付；没有未提交的S13B源码。ER-S13A_RESULT中的交付前措辞尚未追加实际SHA，恢复后补同步即可，以本文件和Git事实为准。
- 暂停前的本地资金回归已经结束且BUILD SUCCESS；没有本轮启动的本地构建待等待。远程CI仍按GitHub Actions自行运行，未取消，也不在暂停期间持续监控。
- 保留五项已有tracked修改、两项用户未跟踪文档以及console/test-results；不stash、不clean、不强制覆盖。其他事项若改动仓库，恢复时重新区分归属，不把其他任务改动带入S13。

## 恢复 Prompt

请读取`CODEX_PROGRESS.md`，恢复企业可靠性原计划。先核对e7838776的CI Run 38708139517与当前Git事实，S13A已正常提交/合并/push，不要重复交付；从尚未冻结契约的S13B继续，完成B/C后推进S14～S25。CPA五分钟/每资格一次收费/先转化等待/迟到非计费已批准，不再询问。保留用户文件及其他任务新增改动，复用合适的既有任务分支，不重开全部规划，不要求反复继续，不启用真实收费或生产部署。

## 用户文件保护指纹（SHA-256）

以下为暂停时确认未变的原用户文件；若其他任务随后有意修改，以新的实际归属为准，不能用旧指纹强制还原。

- `docker/docker-compose.yml`：`800063e913c5fe67adf6c9c24b909e96752d9274918da437abed6175d818fae1`
- `docs/08-本地运行.md`：`0f2f36eb5bdb3899cd612b269da5e616f254d3ed72ddfda8da91e5a5b996a997`
- `docs/09-权限接入auth-platform.md`：`25453e7383c2b16daabd4332eaf6bf1c7502e5058242525b18d0c06a78b89f3b`
- `docs/skills/19-工程化-容器编排与可观测.md`：`ccce0eced1452a255e078d89e0c65fa18214e750b5c07cd8e2ee65cabb25d43f`
- `scripts/dev-local.sh`：`353ce585f75e44e49b18b52dcde4cf616b0fa06d1b102b76a73e71060d9d7133`
- `PROGRESS.md`：`c773919843507060f06e27dd5e27ae18415b45f4f1c1d36f9e32a33a197a3ee7`
- `docs/design/enterprise-reliability/C15A_DESIGN.md`：`9a09d948ae60bd1f7bd2178bccb5fdcef4eb4338c51135f42d7a303a97ca98c1`

---

## 推荐系统升级并行开发 20270101-022606

协调分支 `work/recsys-20270101-022606/integrate`。从 `b75904de09defd9b672c8936ef503e61c37ec755` 启动。任务级复核、命令与证据位于本机 `~/.cache/recsys/20270101-022606/` 下的 delivery.md、handoff.md 和各任务目录。保留原工作树改动。所有验证限定隔离资源，未部署或启用正式流量。

|已验集成提交|变更及复核|
|---|---|
|684a4393|首轮 ad1、sync1、event1、lab1、rank1、search1 已推 main。旧广告查询丢确认单次执行，低位迟交追平，受理、源行和发件同事务。组件 36 项与专项 74 项分开。ONNX 和搜索仅作隔离基线。|
|c31f1097|lab2 运行器 44 项通过，两次签发方准备均回收。14 仍缺登录权限矩阵，撤权依赖未满足，另 72 项未执行。|
|98c4f33f|sync2 复验 48 项，36,222 行两路径逐键无差异。保留旧读本和已提交水位。|
|5725750c|ad2 集成复验 41 项，旧 GET 只读报价。资格、释放和重放交 ad3。|
|bb9830e0|event2 复验 18 项，批量受理默认关闭。实测响应丢失重启后重投两条，源行、受理与发件各两条。|

下一步按 PARALLEL.md 的直接依赖核验 ad3、edge、sync3 和 event3。s1、s2 需同版实链和逐笔证据。禁止将预演快照、运行器通过或隔离登录服务启动计作阶段验收。

### 20270101-022606 后续集成与隔离验收

- 2b904972 接入 edge，52b8dead 封存 sync3 双来源输入。4e3b544b 对本批内已确认的完全相同事件复用回执，未确认时仍逐号查询。270f457b 已推 main，包含 ad3 和反馈写入禁止缓存的修正。
- s1 在 270f457b 验过 92 项，两种宿主各三类结算逐笔无差异。历史缺证明的 5,760 组继续隔离。s2 同版 113 项，网关原号重试与独立库复制通过，合成 36,222 行对照一致。批量受理默认关闭，并发超时仍需保留原号。合成源不含真实修订与删除授权。
- cf21d583 集成 event3，实时新状态使用独立组、检查点和命名空间。be195021 集成 rank2，成员心跳最多 15 秒。s3 同版隔离预演两成员各 10 次采用 ONNX，含独立对照和回退的 102 条交付均逐位核对。日常入口两次 not_ready，未满足目标成员与授权条件。不得切换日常指针。
- 接续 rank3 与 ops1，rank3 若改正式调用计数须复验 s3。s4 未签收前不启动专项和算法开发。详见本机本批交接目录的 handoff.md、integrate/stages/s3/candidate/assignment.csv。只在隔离环境验收，禁止用本批数据证明真实收益、容量达标或发布许可。

### 20270101-022606 后续专项接续

- s3、s4 在 c9f61eec 的隔离复核通过，共享回归 159/159。双 JVM 实际执行与交付链已重验。实验对照 A/A 两组均 100/400，A/B 的实验组 150/400，仅合成校验，未晋级。ops1 的 15 分钟窗口有 51/120 次语义超时，保留实测结论。主线 8c07dcc2 已推，CI 53093892164 待核。
- W1 前置回归 106/106。独立封存 14 两场、04 三场通过。20/bootstrap 原失败 55cdcfff 的规则分数断言遗漏默认类目亲和度。a7451bcd 重试 09805e4a 双成员通过，原失败仍可复算。开放 15。67133741 登记 07、08、10、11、13、15、17、19、22、35 驱动，实测结果另计。
- 继续专项、search2、search3 与 ad4，按直接依赖复核。S5 至 S7 未验收。保持原有开关和日常指针，禁止部署。各场景完整 UUID、提交、失败和未测项见本机同批 handoff.md 及 integrate/runs/index。

### 20270101-022606 第四批实测交接（957183df）

- 原主线 8c07dcc2 CI 53093892164 首轮 11/11。集成线已登记 21 项 74 场。按最近封存的开发批次汇总，56 PASS、8 MEASURED、6 BLOCKED、4 NOT_RUN。不同提交分批取证，未签同版 S5。不得将仅测量视为达标或推广依据。
- 04、10、11、12、14、15、17、18、19、20、22、23、38、39、40、41 全部场景已在隔离环境跑过。07 延迟和 08 五个容量场景仅测量，35 两场服务测量，可信 sid 缺失阻塞设备场景。13 缺新旧镜像、客户端及密钥版本实证，五场阻塞。45 四场须等 13，禁止跳级。S5、S6、ops2、S7 尚未验收，不部署。
- 08 曾出现并行 599/600，后两次 600/600，保留抖动风险。多目标 v2 因完播留出退化被拒。广告增量仅限合成试算。真实开关、计费、生产指针不变。
- 后续主线 e29fa7f6 比 8c07dcc2 增加 16 笔，需复核权限、契约和预演输入的变化。详见本机同批 handoff.md、integrate/scenarios.md、runs/index 及各子目录。原项目目录保留。

### 20270101-022606 接入 e29fa7f6 后更新（以前述结果为历史记录）

- 1e194aa6 已推后接入主线 16 个提交。d70904cf 解决 InternalSecurityConfig 唯一冲突，保留主线访问限制。安全测试 11/11，20 四场通过。15 首轮 241daf99 前两场通过，后两场登录失败。c490176c 增加限定错误诊断，af8bd223 复测首次偏好读取 HTTP 503，未确认根因，后三场按依赖阻塞。不能沿用旧版本的四场通过。先复核登录、用户服务和引擎间权限与超时，再验 12、18 相关依赖。
- 按各场最后一次封存复核 74 场，52 PASS、8 MEASURED、9 BLOCKED、4 NOT_RUN、1 FAIL。175 项脚本和 11 项容量校验通过。任务与提交明细见本机同批 task-files.md、handoff.md、integrate/scenarios.md。当前仅推集成分支，禁止晋级，未部署。下次先核主线和额度，按用户要求保留至少 20%。
