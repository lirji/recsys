# 计费迁移准备、联合恢复、资金一致性

[总计划与依赖](README.md) · [隔离与停止](LAB.md) · [现有投放服务边界](../INTEGRATION.md#pilot-wire) · [正式资金约束](../../../design/enterprise-reliability/SANDBOX_BUDGET_RUNBOOK.md)

**按 18 → 13 → 45 → 13 增量复验执行。** 整批使用合成账户、ISOLATED 流量、CNY、整数微元、Asia/Shanghai 预算日和 `IsolatedChannel`。只有演练渠道，禁止真实支付、外发、改存量账本和让新旧计费同时接同一资格。S25 原预算义务、试点投放资格和财务日记账分别对账，各自有原号与终态。

<a id="item-18"></a>
## 18　最终广告位、原日预算与迁移影子核算

**起点与改动。** [单槽试点](../INTEGRATION.md#controlled-ad-delivery) 已有受控报价和回环 RPC。新增 `scripts/batch2_trade.py`、`recsys-ad-serving` 的 `PilotProcessIT.java`、`recsys-ad` 的 `MigrationParityTest.java`。复用 `AdPipeline.pilotCandidates`、`PilotDeliveryController`、`PilotDeliveryService`、`CampaignProjection`、`PilotSettlement`、`ConversionAttributionService`、`PilotWorker` 和 [原 RPC](../../../../recsys-proto/src/main/proto/ad_pilot.proto)。用只读快照离线计算期初映射与差异，不新增正式迁账作业。

### 装配与资格

1. 按 [17](INTEGRATION.md#item-17) 建双片目录、投影和有效租约。专用 adDb 依次应用 `db/finance/V001__journal.sql`、`db/ad-pilot/V001__campaign.sql`、`db/ad-trial/V001__assignment.sql`、`db/ad-pilot/V002__qualification.sql`、`db/ad-pilot/V003__conversion.sql`。按 [42、44、45](../BUSINESS.md#isolated-finance) 建零期初账户、复核合成入金、启用计划和组、绑定已审核广告和来源版本。配置单主体、单版位、模式、频控、最低价、校准表和额度，试验另开 trials。
2. `owner`　所有者端显式开 `recsys.ad.pilot` 下 enabled、finance、campaigns、delivery、conversions、worker，绑定 catalog-source。发件另开 relay 和独占 bootstrap-servers，主题 `pilot-ad-v1-` 加 scope 的 SHA-256。网关与引擎开 personal 及 pilot.edge。按 `SandboxOwnerCondition` 核实实际装配，不仅看配置值。
   - `grpc`　只有 ad-serving 运行投放写者和续办器，启 rpc。引擎使用 RemotePilotConfiguration，管理端由 advertiser 的 pilot.admin 经授权 RPC 调用。广告主管理和合作方实链在这一组验。两种调用方分别核内部身份，超时上限按原 4 秒及更短上游时限执行。
   - `in-process`　只有引擎内投放写者。投影生产者若需单独 ad-serving，关闭该进程投放、计费和续办写权限，仅允许投影。现有管理客户端需要 gRPC，不能由此推定本地所有者提供该服务。用测试作用域的所有者 API 初始化及接收独立合成结果，单列本地业务验证，不另起有写权的远端所有者。无法提供独立投影或本地回路时阻断对应场景。
3. `final-slot`　先取 [15](INTEGRATION.md#item-15) 本人原 FEED 操作号，`PUT /api/delivery/v1/operations/{uuid}` 仅传 placement、scene=FEED、size 2～50、contextRef（该自然操作号）。核验当前授权、内容及有效期。实际匹配、校准、精确报价、频控、去重与混排，准备不超过 30 秒，最多一个广告位置。无资格、校准中途失效、GD/DCO、优化出价或限额不足回自然，不能提前记消费。试验分配发生于预占前。
4. `settle`　按原操作锁及账户锁核对目录版本、三层限额，原子登记资格、冻结与事件。PREPARED 未决先 GET，ORGANIC 无广告冻结，HELD 才有待办。资格期限取原上下文与五分钟上限较早者。`PUT /api/delivery/v1/receipts/{uuid}` 传 qualificationRef、kind、position。VISIBLE 另传 ratioBps、continuousMs、hidden。比例≥5000、连续≥1000 ms、非隐藏且服务端经过时间满足。CLICK、RELEASE 不带可见字段。按同路径 GET 查结果，成交或释放仅一种终态。此链独立于自然回执，API 验证不证明真实用户看见。

### 业务矩阵与迁移差异

|场景|操作和失败点|独立核算|
|---|---|---|
|CPM|4999/5000、999/1000、隐藏、错位置、过期，合格后重放|仅首次合格可见收费，精确报价按合同 HALF_UP 到六位，绝不从展示浮点值推回|
|CPC|点击先到、可见后 6 个并发点击、跨用户、停收与显式释放|先有合格可见才可结算。同资格最多 1 笔，第二次无额外资金变化|
|CPA|原明细先回传后可见、同单异号、撤销先到、迟到与错证书|按 [44 规则](../BUSINESS.md#isolated-conversion) 受理与关联分步，未可见等待，价格按原资格，超窗仅分析，退货进入复核|
|预算与事件|两笔抢最后 9 元，分别令账户/计划/组成为唯一瓶颈。预占后断响应，发件落库失败、Kafka 确认后本地未记|恰一笔成功或明确无资格。拒绝无部分占用。原号恢复不二次拍卖，事务失败整笔撤销，重投原 eventId 同字节，下游一次效果|
|跨日|23:59:30 签发，零点后有效期内结算或过期释放。期间父计划暂停|三层额度按原预算日结清，财务凭证按实际入账日记。不得重复扣当日可用额|
|停发|先关 issuing，另测关 receiving、撤权及查询失联|禁新增。停收不放行新可见和点击，仍允许合规释放、原号查询、到期和补发|

每模式每类至少 1 个完整正例、1 个未使用释放、1 个未知后查明和上述适用反例。真实竞价组必须记录校准、候选数、精确报价和最终槽，不能在无广告时判结算通过。

`migration`　影子迁移取只读旧账复制件，逐户逐日列 `旧账户、币种、原资格、计价族、原日、已扣、冻结、待收、未决命令、目标归属、差异原因`。把可唯一归属、重复、无归属、未知结果、未支持类型分开。只做离线映射，不能把旧资格送新入口或把非零期初硬塞进零期初试点。错误映射必须阻断模拟切换。

**验收与回退。** 输出 `qualification-diff.json`、`opening-diff.csv`、`outbox-inbox.json`。最终槽之外新增费用 0，重复收费 0，旧 Redis 计费及旧账增量 0，三层记录与逐笔凭证按原号一致。未知保持冻结并停准入，补发、回查与对账继续。回归 `recsys-ad,recsys-ad-serving,recsys-rec-engine,recsys-advertiser / PilotDeliveryPostgresTest,CampaignBudgetPostgresTest,ConversionInboxPostgresTest,BillingEventsKafkaTest,PilotTradeLoopbackPostgresTest,PilotDeliveryControllerTest,PartnerMutualTlsTest`。真实期初、迁账和收费待 Q6。

<a id="item-13"></a>
## 13　S25 联合切换与可恢复点

**现有能力。** [29 套 214 项的记录](../INTEGRATION.md#restore-policy) 是独占组件恢复。[矩阵](../../../../scripts/test-recovery-matrix.sh) 验证 Surefire 结果，[校验器](../../../../scripts/recovery_evidence.py) 只读快照，[合成样例](../../../../scripts/test_recovery_evidence.py) 仅用于验证结构。新增 `scripts/batch2_recovery.py` 实际编排切换、`scripts/batch2_snapshot.py` 读取受控导出并建立核对清单、`scripts/test_batch2_snapshot.py` 做缺源和篡改测试。沿用 [V23/V24](../../runtime-correctness/S24_S25_RESULT.md) 的契约，不以手填 faults 或复制一份 run 代替执行。

### 两种宿主各做一轮完整切换

一个联合批次内建立两套互不共享写权限的站点对，分别使用 in-process、grpc。为每套生成独立 run、账户和分区身份。逻辑上用同一故障起点和协调者计时，各自保存时间线。旧、新服务和客户端必须有不同的不可变制品引用，且旧端能读取本轮状态、处理 CAPTURED 与新事件。旧端不兼容时禁止回切，记录阻断。旧是可兼容的已验证版本，不能用未知历史二进制。先用历史客户端做只读探针，再用两版各自完成一笔允许的沙箱命令。

1. `inventory`　列出全部来源、分区、组、表、不可变镜像与客户端、配置和密钥版本引用、迁移、授权/撤权和删除水位、PG 备份点、Flink 完整检查点。按资金手册装原 ad-billing V001～V018 所需依赖。每模式、每 CPM/CPC/CPA 至少一笔已捕获未发、一笔有效冻结待处理和一笔将过期资格。再建立行为已提交未投递、目录半批次、未确认消费、影子报告和撤权后不可再读对象。试点 ad-pilot 的新状态另表核对。保留业务真值与备份后操作的独立有序记录。
2. `fence`　登记旧写有效，封入口，停止签发和新命令，等在途事务结束或先按原号标未决。核对连接、主库权限、writer 租约和实际写探针。旧节点继续尝试时不得提交。空窗允许读与登记待办，禁止新旧双方继续写同一权威。在途回收器按来源指定唯一执行者，需写入时只在相应写者生效期间推进。每次换主都复查旧写者确已退出，禁止只看负载均衡摘除。
3. `restore`　故障前持久导出每库一致快照，记录每源独立截点和备份后增量，跨库不能假定同时提交。用 pg_dump 自定义格式和 pg_restore 到新建空目标，校验扩展、序列、约束、表版本、角色和备份摘要。导入备份后独立保存的撤权、停收、屏蔽及删除高水位，先拒绝读取再复删。按原 ID 回放缺口，核对完整后恢复只读。检查点包含全部状态文件。Kafka 身份相同且保留区间足够才按原下一位点起。新集群、缺历史或重建主题不套用旧位点，另起重建验收。
4. `resume`　核准隔离新写者独占，按权威事实 → 可靠发送 → Inbox → 目录/Seen/窗口投影顺序恢复。只对未完成义务续办。双客户端同窗读取，执行原号回查与重复提交，上海零点两侧各有实际事件。新写测试用单独核对组，冻结账户只推进原有资格，避免新增资格污染期初等式。验完再停新写，把新增已提交记录无损同步至兼容回切目标，核对版本、撤权、删除和逐源差异，才恢复旧版本单写。禁止直接挂旧卷。
5. `recheck`　按模式复测 15、17、18、19、20、22 的最短完整路径。加入 23 分组、35 关闭、41 删除、45 渠道不同步后重做相关故障与全域核对。未决原号、差异、租约冲突、漏源或删除复活立即封写。保留授权查询与诊断，无法证明完整时不重开。

### 故障注入与独立观察

每种宿主都要在本批实际完成下列断点。分别记录触发条件、注入回执、可观测失败、解除动作、恢复证据和持续时间。先逐项校准，再在同一次切换中按业务阶段触发。组合测试失败保留首错，不能拿其他轮补成本轮成功。

|faults 值|注入时机|独立核查及恢复|
|---|---|---|
|before_send|事务提交后暂停 relay|事实和待发同在，重启后原号原文送达|
|after_ack|broker 确认后、本地标成功前退出|确认第一条已在分区，租约接管重发，字节相同，账本效果一次|
|before_offset|投影完成、提交位点前退出|确认投影已写而 next 未推进，再读后不重复|
|shard_pause|目录跨片的第二步断片|父状态不假完成，恢复片后按子步骤核对|
|redis_loss|仅本批实例丢输出或整份投影|先切安全读，重建集合与代，旧窗和旧墓碑不覆盖|
|flink_restart|成功检查点后中止作业|同身份恢复，逐窗摘要相符。另测缺文件必须阻断|
|stale_lease|旧执行者恢复并尝试提交|旧 fence 更新 0 行，只有新持有者成功|
|lost_response|提交后阻断返回|收到超时，查回原结果，业务增量一次|
|old_client|新旧客户端并读与原号回放|兼容解析、历史不重签，非法旧写拒绝|
|midnight|上海日界附近已签发待结|新日结算归原预算日，未使用的只释放原日|
|rollback|新写后再停再回切|新提交不丢，旧授权不复活，两次空窗确实不能写|

### 快照与目标

- `runs` 恰有 in-process、grpc，各自含 `writers=[["old"],[],["new"],[],["old"]]` 的实测序列、faults、accounts、obligations、ledger、outboxPublished、inbox、projection。S25 账号按账户/币种/原预算日，资格 before 为 HELD、WAITING 或 CAPTURED，after 为 RELEASED 或 CAPTURED。每笔已扣对应唯一回执与权威事件，释放无扣，终态 held=0，charged 等于逐笔归并且不超限。物理重复另列，三个逻辑事件集合精确一致，归并前先验证每份字节。
- 根 `refs` 和 `restoredRefs` 逐项对应 oldImage、newImage、oldClient、newClient、eventVersion、configVersion、keyVersion、backup、flinkCheckpoint、migration、revocation、deletion。对多实例项保存有序明细清单的独立摘要，不能把期望原样填到实测。`offsets/resumed` 按 cluster、topic、group、partition 唯一关联，分区用字符串。包含空分区。校验 earliest ≤ next=start ≤ end，appliedNext=end。截取 end 前先封住新增，保留消费者应用记录。
- 根 `sources` 严格五域。billing 核账与原资格，natural 核交付、回执、行为及撤权，catalog 核版本、跨片任务、墓碑，seen 核集合与代，features 核检查点、窗口和 TTL。额外域留扩展明细，不给旧校验器加键。独立参考从原事实与授权变更算出，实际从恢复库和投影读取。按域、模式、稳定业务键排序，金额用整数，时间用 UTC 毫秒，固定字段及 null 语义，紧凑 UTF-8 JSON 后取 SHA-256。拒绝重复键、空库存冒充成功和跨模式漏项。
- 根 `faultMs` 取协调者故障开始，readyMs 为两模式均业务可用，checkedMs 为必要对账全完成，drainedMs 另记积压排空。RTO=checkedMs−faultMs。逐源保存故障前最后提交时间及行数、**回放前**最后连续可恢复时刻及行数，RPO 同时报时间差与条数差。最终摘要是**回放后**同一截点的差异。不得用最终相等反推未丢失。每域保留两模式各自的 RPO 和缺行。根每域使用可核实的统一有序源账求连续前缀，不能各取一侧时间拼一条。没有可对齐的共同截点时阻断联合结论，保留分项。任一模式超目标必须单独标失败，不被汇总掩盖。
- `isolated=true`、`externalSending=false`、`realCharging=false`。最终文件上限 16 MiB。无 Q5 不写 approvedTargets。有 Q5 要求外部核实 approvalRef、rtoMs 与每域 rpoMs、lostRows。用缺分区、错币种、跳位点、删一项来源、重复扣、过期撤权与旧租约造失败副本。审查者还需校验来源与快照之间的真实关联，离线校验器无法代做。

```bash
bash scripts/test-recovery-matrix.sh
python3 scripts/recovery_evidence.py --measure-only "$ISOLATED_RECOVERY_JSON"
```

**验收与回退。** 第二条只用于无核准目标，退出 3 且 withinTargets=null。已有目标改用 `python3 scripts/recovery_evidence.py "$ISOLATED_RECOVERY_JSON"`，0 达标、1 超标、2 无效。两种路径都必须 switchAuthorized=false。留 `timeline.jsonl`、`recovery.json`、`source-diffs.json`、`revocation-checks.json`。分项通过、测量成功、目标达标与生产切换始终分别记录。

<a id="item-45"></a>
## 45　复核、退款、差异与联合资金恢复

**起点与改动。** [原隔离账本](../BUSINESS.md#isolated-finance) 覆盖旧账本加较新渠道。复用 [PilotFinance](../../../../recsys-ad-common/src/main/java/com/recsys/common/ad/pilot/PilotFinance.java)、`FinanceController`、`FinanceCommandService`、`FinanceLedger`、`FinanceMapper.xml`、`IsolatedChannel`、`PilotWorker`。扩展 `FinanceCommandPostgresTest`，新增 `scripts/batch2_finance.py` 逐笔独立重算，配合 [45 浏览器链](BROWSER.md#management) 和 13 的恢复副本。先完成最小 13 与 44 的原号核对，才合并财务结论。

### 命令、并发与失败恢复

1. `approve`　两广告主，分别配只读、经办和独立复核。创建、下发、投放三个开关单独验证。按 scope+advertiserId+commandId 和完整意图幂等。经办以本次账户版本发 TOP_UP、REFUND 或 REVERSE，冻结金额、原凭证、条件摘要和发起人，原申请进入 REVIEW。复核用新命令引用原号、相同金额与条件及当前版本。拒绝自审、错原凭证、换额、跨主与版本漂移。不匹配先重读，审批时账户版本必须仍为原申请 expectedVersion+1。旧申请可拒绝后另提，不能替换原文。
2. `dispatch`　审批命令 APPLIED 只表示复核动作落地。充值退款获准后原申请 QUEUED，推进先记 UNKNOWN，事务外同号查渠道，确认后 POSTED，明确失败 DECLINED，拒审 REJECTED。丢响应保持保留额，停发后允许回查已成功结果。REVERSE 只允许原 CHARGE 一次全额冲正，在当前期反向入账，不改原日。验证提交前退出、渠道成功丢确认、写凭证时失败、7 个恢复者同时处理、两个退款争同一剩余额度。
3. `daily`　按最早未结上海自然日逐户轮转。布置 51 户使处理跨过一页，首户缺渠道行，末户可正常结账。模拟明确失败、缺行、金额不符、无归属与重复结果。缺行仅由 `exportLine` 从独立渠道原交易补交。OPEN 不能跳日，CLOSED 重跑保持原摘要。禁止删除差异或直接写入 CLOSED。
4. `asymmetric`　保留既有 12 元和 3 元双备份反例。先备份已复核账本，再让渠道完成首笔且丢确认。恢复旧账本与新渠道，关闭创建、下发。只补首笔，第二笔保持在途，按原用例检查未决与阻断。次日恢复下发按原号完成，首日结余 12、次日 15。反向再测较新账本与缺失渠道证明，无法证明的结果封存，不从凭证杜撰回单。与 18 跨日冻结、44 先回传、23 控制组并行造数后重跑 13。

### 独立真值

按单账户、单币种核对 `available=posted−held−refunding≥0`，incoming 不可用。每个版本检查前值加事件增减等于后值，逐笔借贷相等，同一原始收费至多一份冲正。日终 `closing=opening+inflow−outflow`，按 LIABILITY 贷方计流入、借方计流出，净流量与余额变动差 0，unmatched=0，所有已结日期连续。三层投放限额与财务余额分别计算，不能把三层预占相加当三笔钱。

|独立小样本，单位元|posted|held|refunding|可用|凭证要求|
|---|---:|---:|---:|---:|---|
|从零复核并确认充值 100|100|0|0|100|1 笔 TOP_UP|
|预占 9|100|9|0|91|冻结无收费|
|按原资格收费 9|91|0|0|91|1 笔 CHARGE|
|申请退原充值 20|91|0|20|71|尚未退款|
|渠道确认退款|71|0|0|71|1 笔 REFUND|
|复核全额冲正原收费|80|0|0|80|1 笔 REVERSE，原凭证保留|

**验收与回退。** 输出 `journal-diff.json`、`channel-diff.json`、`statements.csv` 与未决清单。正常组逐笔差额、重复扣、超退、越权及未决均为 0。故障组应准确阻断并列出原号，修复组全部对平。先关闭新投放与申请，必要时关下发。保留查回、拒绝、补记已成功结果、释放和对账。不可把 UNKNOWN 直接改成失败。回归 `recsys-ad,recsys-ad-serving,recsys-advertiser / FinanceCommandPostgresTest,PilotWorkerTest,CampaignBudgetPostgresTest,PilotTradeLoopbackPostgresTest,PilotAdminBoundaryTest`。不涉及真实支付通道、税费或资金授权。
