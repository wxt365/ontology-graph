# 查询历史离线到期维护

2026-12-13。已实现“保存计划 → 按确认摘要重算并生成新包 → 按原计划核对已有结果”的离线流程。只把新快照中符合条件的旧查询正文转换为[到期凭据](query-history-expiration.md)，这条离线流程不改源包与运行状态，没有在线到期接口、定时任务或物理删除。共享库另提供[冻结状态的事务应用](database-query-expiration.md)；FILE可选新包切换或[冻结状态的前向恢复](file-query-expiration.md)。

## 使用步骤

按[迁移合同](metadata-migration.md)冻结并导出完整元数据包。以下SOURCE指向导出包，PLAN与TARGET使用包外独立路径，输出父目录须已存在。RETENTION_ID为本次新生成的小写UUID，EXPIRED_AT为一次性确定的Instant时间文本；相同操作重试保留原参数。

```sh
python3 tools/metadata_migration.py --jar "$JAR" \
  query-expiration-plan "$SOURCE" "$PLAN" 20 "$RETENTION_ID" "$EXPIRED_AT"
```

20是每个查询保留的最近修订号窗口示例，包含当前修订，取值1～10000，不是生产默认值。计划返回digest与specification，纯JSON也保存到PLAN。核对替换清单、当前修订、跨图固定引用保护数量、原始与替换摘要、字节数、维护标识和时间后，使用该digest构建：

```sh
python3 tools/metadata_migration.py --jar "$JAR" \
  query-expiration-build "$SOURCE" "$PLAN" "$TARGET" "$PLAN_DIGEST"
python3 tools/metadata_migration.py --jar "$JAR" inspect "$TARGET"
```

命令不启动HTTP/Bolt，不读取Doris或元数据库凭据，也不连接它们。PLAN最多8 MiB；源与结果继续受迁移器10000文档、256 MiB及单文档预算约束。

## 选择与重核

候选必须是已有查询头之前的完整历史修订，且位于最近修订号窗口之外。当前头、当前同号归档、最近修订、未来历史、无当前头的历史及已有到期凭据全部保留。所有默认/命名看板都参与扫描，固定引用按目标图、查询UUID、修订号隔离，不把同UUID的不同图混为一项。

跨图固定修订优先于数量窗口；protectedByCards是因此保留的窗口外完整历史文档数，不是卡片数。未到期的固定修订仍保留原字节。已有凭据不改维护标识或时间，也不能通过扩大窗口恢复正文。源包已经使用过的retentionId不能作为新操作标识；恢复旧操作使用旧源包和旧计划。

每份替换记录包含key、graph、queryId、revision、headRevision、sourceSha256、originalChecksum、replacementSha256、beforeBytes及afterBytes。计划摘要覆盖整个specification，包括源文档集合摘要、窗口和维护参数；没有查询正文、名称或参数值。

构建重新核对清单、业务摘要与全部关联，再根据同一批源字节重算完整计划。只修改经确认的历史槽位，其余文档逐字节保留；结果再次执行完整迁移校验。确认摘要错误、计划被改写、源文档集合变化、查询头前进或新快照中增加固定引用，均拒绝构建，不发布部分结果。

该重核针对提供的SOURCE，不会观察运行状态中尚未重新导出的变化。准备用于正式切换时，源端须按迁移合同持续冻结；源端继续写入后应重新冻结/导出/审查，不能用旧归档覆盖新状态。[共享库冻结应用](database-query-expiration.md)还会在事务内比较完整目标状态，仅接受原源状态或完整计划结果。

## 输出和恢复

计划通过同目录临时文件、文件同步及不替换已有目标的硬链接发布。重复生成相同参数且内容完全相同的计划可读回；已有计划内容不同就停止，不覆盖。输出父目录使用原维护互斥，竞争返回STORE_BUSY。源包内部、源包祖先及符号链接输出拒绝。

源及转换后记录先通过校验，新包再在私有临时目录写完并同步后原子发布。普通异常清理本次临时输出。进程被强制结束时可能留下私有临时目录，源包仍不受影响；本批不自动删除无法归属的历史临时目录。

结果响应丢失后，用原SOURCE、PLAN、TARGET及digest重试。已有目标须通过完整校验且所有业务文档字节与预期完全一致，才返回reused=true并补做父目录同步；不同或损坏目标停止，不修补或覆盖。reused只证明现有内容等价，不推断由哪次进程创建。

构建没有到期候选时也可生成内容等价的新包。文档数量不减少，凭据仍占槽位；beforeBytes/afterBytes只是候选正文大小，不是磁盘实际回收量。源包保留全部原文，源与新包同时存放也可能增加总磁盘占用。

## 读取能力与部署边界

新导出的含凭据包使用manifest format=2、requiredCapabilities=[query-history-expiration-v1]。格式2导入核对声明与正文，未知、缺失或不匹配的能力拒绝；旧格式1工具不能读取新格式2产物。普通无凭据包仍输出格式1，省略能力字段；当前工具继续读取之前的格式1包，包括上一批生成的凭据包。

迁移包正文版本仍为2。共享库可显式启用[持久读取门槛](metadata-reader-floor.md)并提升存储版本为3；能力声明约束离线包的读取工具，不证明所有运行节点已升级；当前版本的[集群实例](cluster-reader-admission.md)及[非集群共享库实例](standalone-reader-admission.md)已有周期性读取门槛检查；它不自动盘点全部在线程序，也不能强制隔离旧程序，不据此承诺任意新旧应用混跑。[导入准入](snapshot-import-admission.md)现要求审查并确认当前快照摘要及读取能力，普通导入命令拒绝含凭据包。使用新包前，仍需停止不认识凭据的旧应用，按冻结迁移流程在新FILE目录或暂存元数据库验收，再由部署流程切换。工具不自动导入、解冻、替换运行包或切换入口。

## 验证

QueryExpirationBuildTest覆盖跨图/多看板固定保护、同UUID不同图、数量窗口、原状态/源包不变、计划与结果回读、确认摘要错误、重新算摘要的伪造计划、新增固定引用使计划失效、不同目标拒绝、旧解析器合同与能力声明、路径别名/符号链接、已有凭据及标识重用、未来/孤立历史、输出锁竞争及无候选结果。

```sh
mvn -o -Dtest=QueryExpirationBuildTest,QueryHistoryExpirationTest,QueryExpirationApiTest,WorkbenchPagingTest,QueryAssetsTest,MetadataMigrationTest,MetadataRetentionTest,HttpExecutionsTest,PublicationReviewTest,PublicationImpactAnalyzerTest,DashboardBindingsTest,WorkbenchCompositionTest test
```

本批不在用户验收状态执行到期，不替代真实PG/MySQL联合迁移、在线节点切换、持续负载或存储设备断电验收。
