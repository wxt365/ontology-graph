# 冻结元数据库的查询历史到期维护

2026-12-13。PostgreSQL/MySQL模式新增`db-query-expiration-apply`，将已审查的离线到期计划原子应用到**同一份已冻结源状态**。FILE模式可采用构建新包和[确认导入](snapshot-import-admission.md)，或[冻结状态前向恢复](file-query-expiration.md)；后者不提供多文件事务。没有定时清理任务。

## 使用流程

维护前可按[运行实例能力预检](runtime-capabilities.md)检查准备启用的快照及指定节点；预检不持有冻结锁，也不代替停止旧程序或本命令的计划确认。

先停止不认识到期凭据的旧应用，确认所有待接流程序支持`query-history-expiration-v1`。当前能力参数是部署方声明，程序没有自动探测在线节点版本；冻结只阻止元数据写入，不停止旧应用读取。因此必须安排受控维护窗口，不能在旧应用仍接流时启用凭据。

固定本次运行的Java 21部署包，按[冻结迁移合同](metadata-migration.md)冻结、导出，保存完整源包作为恢复材料：

```sh
python3 tools/metadata_migration.py --jar "$JAR" db-freeze "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" db-export "$SOURCE" "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" \
  query-expiration-plan "$SOURCE" "$PLAN" 50 "$RETENTION_ID" "$EXPIRED_AT"
```

审查窗口、跨图固定卡片保护、每份替换与原摘要。确认`plan.digest`后执行：

```sh
python3 tools/metadata_migration.py --jar "$JAR" \
  db-query-expiration-apply "$SOURCE" "$PLAN" "$TOKEN" \
  "$PLAN_DIGEST" query-history-expiration-v1
```

这里绑定的是**计划摘要**，区别于快照导入的`snapshot.digest`。计划摘要覆盖完整源快照摘要和全部转换参数；应用时从同一批源字节重新计算计划与结果，复用[离线构建](query-history-maintenance.md)的校验和转换逻辑。缺少能力、未知能力、错误摘要、损坏计划或源包先于目标业务写入拒绝；数据库CLI仍会先创建连接池并只读核对表结构。

成功返回`planDigest`、结果`snapshot`和`reused`。命令不解冻、不替换运行包、不切换入口。按原部署流程核对兼容程序和所有入口，重新导出检查结果摘要及固定修订后，再决定恢复接流和写入。

## 事务与冲突边界

应用先在事务中独占维护闸门，核对同一TOKEN仍处于冻结状态，再读取完整目标文档和摘要。冻结/解冻、正常写事务及其他导入不能在校验与提交之间穿插。普通只读请求不持此闸门，可继续读取已提交内容。

到期约束后续历史读取，不撤销已经加载的查询正文、已编译查询或已保存结果，也不取消在途执行。若维护要求完全停止旧正文的使用，须先排空查询入口；元数据写入冻结本身不承担查询排空。

目标只有两种允许状态：

- 全部文档与原源包逐字节相同：只更新计划获准的历史正文及存储摘要，在同一事务内回读完整结果后提交。
- 全部文档与计划结果逐字节相同：作为已完成结果返回`reused=true`，不重复更新。

新增查询修订、后加的跨图固定引用、任何额外/缺失/不同文档以及部分转换结果均拒绝，不能只检查候选历史或忽略未变化文档。操作不插入/删除文档，不改当前头、固定卡片、映射、发布记录、旧凭据及它们的摘要；获准正文中的原查询摘要保留在新凭据内。没有候选的计划与源状态相同，按已满足结果返回。

中途异常回滚本事务的全部替换；提交不自动重试。提交后另开读取核对完整结果摘要。源码API为`MetadataSnapshots.expireDatabase`，禁止嵌入已有元数据事务，避免调用方绕过独立维护边界。

## 结果未知与恢复

可先按[只读恢复检查](expiration-recovery-review.md)区分完整源状态、完整结果及冲突，命令不重放应用；共享库的部分结果不会被判为可恢复进度。

响应丢失、提交失联或提交后回读失败时，保持冻结，使用**原SOURCE、原PLAN、原PLAN_DIGEST、原TOKEN和能力声明**重复命令。完整结果才按已完成回读；完整源状态才允许重新应用。部分结果或其他变化停止，由运维核对原因，不自动补写或覆盖。

维护期间不能由其他操作者解冻。事务提交后锁已释放，若外部解冻抢先完成，提交后的冻结回读会拒绝，接口不会报告已确认成功；这不代表事务未提交。须重新冻结、核对新写入，再按原计划判断能否回读完整结果，不能忽略错误继续切流。

源端已恢复写入时，旧计划不能覆盖新增状态，需重新冻结、导出、审查和生成新计划。原SOURCE仍保留全部正文；普通导入不会覆盖已转换的共享库。需要恢复正文时须另定恢复切换方案，不能将旧源包强行覆盖原库。此功能不代替备份和灾难恢复。

本到期命令不自动变更DDL或版本；共享库可另行启用[持久读取门槛](metadata-reader-floor.md)，从基础版本2提升为3并校验启动与健康。维护命令不自动盘点全部在线程序或隔离旧工具。当前版本的[集群运行中检查](cluster-reader-admission.md)及[非集群共享库检查](standalone-reader-admission.md)会周期核对持久读取要求；未遵守检查协议的旧程序仍须由部署方停止。不承诺任意应用版本混跑、物理空间回收、长期容量、跨主机故障或断电恢复。

## 验证入口

普通组覆盖离线计划/构建/导入及错误参数在数据库调用前拒绝：

```sh
mvn -o -Dtest=DatabaseExpirationTest,SnapshotImportAdmissionTest,QueryExpirationBuildTest,QueryHistoryExpirationTest,QueryExpirationApiTest,WorkbenchPagingTest,QueryAssetsTest,MetadataMigrationTest,MetadataRetentionTest,HttpExecutionsTest,PublicationReviewTest,PublicationImpactAnalyzerTest,DashboardBindingsTest,WorkbenchCompositionTest test
```

独立可丢弃库组使用`GRAPH_TEST_METADATA_*`配置，不能指向用户业务元数据库：

```sh
mvn -o -Dtest=DatabaseExpirationDatabaseTest,MetadataMigrationDatabaseTest test
```

数据库组验证完整结果与离线构建等价、同计划并发、幂等恢复、新连接池回读、冻结/标识门槛、新查询头/跨图引用冲突、部分状态拒绝、真实SQL中途异常回滚、提交响应丢失及未提交数据不可见/解冻等待。源Doris元数据使用替身，不是Doris业务查询或HTTP/Bolt切换验收。

首轮测试编译补齐辅助方法的受检异常声明；首轮PostgreSQL组出现1项错误，源于解冻与提交后回读竞争时测试错误地预期成功。已固定该时序，明确验证回读拒绝、完整结果保留及重新冻结后的原计划恢复，产品逻辑、期限和自动重试策略均未放宽。原失败记录保留在验证记录中。没有运行真实HTTP/Bolt/Doris、替换用户验收服务，或执行长期负载、FE及跨主机演练；既有ENV/VAL仍保留。
