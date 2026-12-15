# FILE冻结状态的查询历史到期与恢复

2026-12-13。新增`file-query-expiration-apply`，在已冻结FILE状态中应用已审查计划。复用离线构建的源包、引用保护和结果校验；每份正文单独原子替换，通过持久恢复标记完成中断后的前向恢复。它不提供多文件事务回滚，也不自动解冻、清理历史或切换程序。

## 维护流程

可先用[运行实例能力预检](runtime-capabilities.md)核对计划结果包与当前实例；报告不代替停止旧工具、冻结状态及原计划确认。

停止不兼容应用及旧维护工具，确认将接流的程序支持`query-history-expiration-v1`。读取能力参数仍是部署方声明，没有自动检测在线节点版本。部署方可另行显式启用[FILE持久读取门槛](file-reader-floor.md)，它不代替停止未接入检查的旧程序。需要完全停止旧正文使用时先排空查询；冻结只阻止元数据写入，不撤销已加载正文、在途执行或已有结果。

使用固定Java 21部署包，保留原始状态备份，并将源包、计划保存到状态目录之外：

```sh
python3 tools/metadata_migration.py --jar "$JAR" file-freeze "$STATE" "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" file-export "$STATE" "$SOURCE" "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" \
  query-expiration-plan "$SOURCE" "$PLAN" 50 "$RETENTION_ID" "$EXPIRED_AT"
```

审查窗口、跨图固定引用和每份替换，确认**计划摘要**后应用：

```sh
python3 tools/metadata_migration.py --jar "$JAR" \
  file-query-expiration-apply "$STATE" "$SOURCE" "$PLAN" "$TOKEN" \
  "$PLAN_DIGEST" query-history-expiration-v1
```

结果包含`planDigest`、结果`snapshot`及`reused`，同[共享库维护](database-query-expiration.md)一致。`PLAN_DIGEST`不是[导入确认](snapshot-import-admission.md)的快照摘要。源包、计划和读取能力先完整核验，再取得状态维护锁并核对同TOKEN冻结。根目录不能为符号链接，状态与源包不得重叠，计划不得放在状态内。

没有未完成标记时，状态必须逐文档等于完整源状态或完整计划结果。新查询头、后加固定引用、其他文档变化或无标记的部分结果均拒绝。没有候选的计划与源相同，按已满足结果返回`reused=true`。

## 持久标记与前向恢复

可先运行[只读恢复检查](expiration-recovery-review.md)核对当前状态、原计划和标记。即使报告为COMPLETED，标记仍在时也须使用原apply补齐目录同步和清理，检查本身不会完成维护。

首次替换之前，先以原子写入保存状态根目录下的`.query-expiration-pending`并同步目录。标记只包含格式号、TOKEN、计划摘要及完整源/结果摘要，不包含查询正文。之后只对获准历史槽位写入确定的结果字节，原查询摘要保留在凭据中；当前头、固定卡片、映射、发布记录和旧凭据不变。

应用或恢复期间一直持有原维护锁，其他维护请求按既有合同报告繁忙。发生异常或进程退出时，已完成替换不会自动回滚。标记存在时：

- `file-thaw`和普通元数据写入拒绝，保持写入隔离；标记损坏或变为符号链接也不能解冻。
- 普通迁移导出和已有目标导入拒绝，不把部分状态当成可切换的完整快照。
- 原只读路径可读取单个已提交文件，可能同时观察到已到期和未完成到期的候选；没有跨文件快照承诺。

保持冻结，使用**原STATE、原SOURCE、原PLAN、原TOKEN、原PLAN_DIGEST及能力声明**重复命令。恢复入口先严格核对标记，再检查完整文档集合：每份正文只能等于原值或本计划的核准结果，非候选文档仍须原字节一致。发现额外、缺失、损坏、其他计划结果或非候选变化，停止且不继续替换。

仅在上述检查全部通过后，跳过已完成正文并写入剩余候选。全部完成后重读完整结果，补做所有变化文件父目录的同步，再删除标记并同步根目录。若全部替换已完成但标记尚在，重复命令清理标记并返回`reused=true`；若只完成一部分，则恢复完成后返回`reused=false`。返回值不表示文件系统曾提供整体事务。

即使上次已删除标记但最终目录同步失败，完整结果仍可按原计划回读，并补做同步。成功后状态继续冻结；核对导出摘要、固定修订及兼容程序，再由部署方决定解冻。不得为了跳过错误手工删除恢复标记或冻结文件，也不得编辑计划后沿用旧确认摘要。

## 兼容与故障边界

只支持本程序合作使用的维护锁和标记。旧工具可能不认识新标记，必须停用；对目录的手工修改、其他不遵守锁的程序以及外部客户端持有的旧正文，不提供强制撤销。没有自动恢复任务，没有把部分状态打包为新权威状态的命令，也没有就地恢复已移除正文的反向操作。

原源包保留全部正文，可另行制定恢复切换方案。候选转换不减少文档数量，未清理的临时文件和备份仍可能保存旧数据，不承诺物理空间回收或安全擦除。元数据格式、包版本和数据库DDL不变。

## 验证入口

```sh
mvn -o -Dtest=FileExpirationTest,DatabaseExpirationTest,SnapshotImportAdmissionTest,QueryExpirationBuildTest,QueryHistoryExpirationTest,QueryExpirationApiTest,WorkbenchPagingTest,QueryAssetsTest,MetadataMigrationTest,MetadataRetentionTest,HttpExecutionsTest,PublicationReviewTest,PublicationImpactAnalyzerTest,DashboardBindingsTest,WorkbenchCompositionTest test
```

FileExpirationTest使用独立临时目录，覆盖与离线结果等价、完整结果重读、冻结和确认门槛、头/跨图引用变化、路径与符号链接、无标记部分状态、损坏/不匹配标记、其他文档损坏及维护互斥。独立JVM在标记写入后、第一份正文持久化后和全部候选持久化后退出，核对原计划恢复、解冻/写入/迁移拒绝及源包保留。中断钩子只在测试工作进程，正式程序无该入口。

这些是进程退出及持久边界恢复验证，不代替设备断电、磁盘损坏、真实HTTP/Bolt/Doris或生产容量验收。用户验收状态不执行到期操作，既有ENV/VAL与暂停事项保留。

首轮92项中的7项中断用例因默认Mockito不支持静态拦截而失败，改为仅在独立测试进程启用agent和显式inline替身后通过，未改变产品期限或断言。代码复核另补齐目录形态恢复标记的迁移拒绝，92项重新通过。部署包验证首次在类来源断言处停止，经查证为macOS的`/var`与`/private/var`同目录别名，改为核对文件系统实体身份后完整通过；原失败证据保留。本批未重跑PG/MySQL、构建前端或更新用户验收服务，也未改动Doris。
