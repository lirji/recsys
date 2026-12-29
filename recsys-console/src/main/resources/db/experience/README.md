# 体验政策的本机安装与验收

[原始迁移](V001__experience.sql) 只提供政策和分钟桶。审批号应指向独立的用途、范围、构建、限额、保留及撤销记录。空政策库不能采集，不要把示例当作审批。开关顺序见[后端接入记录](../../../../../../docs/plans/console-renewal/BACKEND_RESULT.md)。

在仓库根目录操作。先用可信清单比对本机 Compose 项目、容器、数据库名、卷、系统标识和迁移摘要。将已核实的卷名和系统标识分别导出为 RECSYS_EXPECTED_PG_VOLUME 和 RECSYS_EXPECTED_PG_SYSTEM_ID。仅在首次安装时执行第一条，后续可单独执行第二条。

```sh
bash scripts/install-local-experience.sh
docker exec -i dev-infra-recsys-postgres-1 psql -X -U recsys -d recsys < scripts/check-local-experience.sql
```

安装脚本只支持本地 Unix socket 和 dev-infra 的 recsys 主库。同名对象或角色冲突整体回滚。两个角色均为 NOLOGIN，脚本不改变业务账号、连接串或已有授权。

- recsys_experience_approval 可查、插入和修改政策，撤回用 REVOKED。
- recsys_experience_runtime 可查政策，只有 lock_epoch 列可更新以支持行锁。分钟桶有查询、新增、清理和更新计数及过期上界的权限。
- 本地演示连接 recsys 是超级用户，不能用它证明权限隔离。真实接收前需为控制台配置独立的非所有者、非超级用户连接，按需继承运行角色并复核有效权限。审批账号须独立，不能交给应用。

第二条在一个事务内切换角色，插入不会对外可见的合成政策，检查越权拒绝、行锁、到期和撤销后删除，最后回滚。它不启动采集。控制器的分桶、时间窗和并发行为由 ExperiencePostgresTest 在独占库验证。

如需停用，先暂停政策再关准入及发送，保留政策、分钟桶与清理流程，按批准期限复删。禁止以删除表、卷或撤销清理权限代替停收。
