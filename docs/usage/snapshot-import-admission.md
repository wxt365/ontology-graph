# 快照导入确认与恢复

先执行 `import-review`。如果快照包含三段来源、查询到期凭据，或包含影响范围、局部分析、加权路径的专用资产或卡片，导入前必须显式确认**当前快照摘要**和目标读取能力。无新增读取要求的历史包沿用原导入命令。

可先按[运行实例升级预检](runtime-capabilities.md)核对目标快照与指定直连实例的读取能力。该报告只是时间点证据，导入仍要求原摘要及部署方能力确认。

## 审查与确认命令

```sh
python3 tools/metadata_migration.py --jar "$JAR" import-review "$BUNDLE"
```

结果包含snapshot、requiredCapabilities和confirmationRequired。snapshot.digest绑定包中所有业务文档的键、所属图、字节数与摘要；requiredCapabilities根据实际正文推导，即使旧格式1包没有声明能力字段，也会识别到期凭据。

部署方核对目标将使用支持这些能力的程序后，使用本次snapshot.digest显式导入。它不是到期计划的plan.digest。

```sh
python3 tools/metadata_migration.py --jar "$JAR" \
  file-import-confirmed "$BUNDLE" "$NEW_STATE" "$TOKEN" \
  "$SNAPSHOT_DIGEST" query-history-expiration-v1

python3 tools/metadata_migration.py --jar "$JAR" \
  db-import-confirmed "$BUNDLE" "$TOKEN" \
  "$SNAPSHOT_DIGEST" query-history-expiration-v1
```

数据库凭据仍由环境变量注入。上例假设只有到期凭据。实际使用时，将 `requiredCapabilities` 中的所有名称用英文逗号连接，作为**最后一个参数**传入。按[读取能力对照表](runtime-capabilities.md#读取能力对照)核对目标程序。

| 审查结果 | 最后一个参数 |
| --- | --- |
| 仅加权路径资产 | `weighted-path-assets-v1` |
| 到期凭据和影响范围资产 | `query-history-expiration-v1,reachability-assets-v1` |
| 局部分析和加权路径资产 | `local-graph-analysis-assets-v1,weighted-path-assets-v1` |

FILE 和共享库到期维护的 `apply` 也使用逗号分隔的能力集合。持久门槛的 `enable` 命令每次只添加一个能力。

空项、重复、未知能力、缺少要求或摘要不同都拒绝。源码API对应MetadataSnapshots.ImportApproval及带approval的导入重载，原重载对需要新读取能力的包同样拒绝，不能绕过CLI确认。

import-review不连接元数据库或Doris。导入API在调用目标数据库操作前核验确认；数据库CLI还会先建立元数据库池并只读验证结构，确认失败不会写入目标业务文档。文件确认失败不会创建目标状态目录。

## 冻结与目标边界

- FILE只允许新建包外独立目录，或对同TOKEN冻结、全部业务文档逐字节相同的已有目录恢复。拒绝源包自身、源包内/祖先目录及符号链接目标，父路径先解析实际位置。
- 文件输出父目录使用维护互斥。已有目标检查和新目录发布在同一互斥内，避免并发发布覆盖；重复核对成功补做父目录同步，不把“已存在”直接当作导入完成。
- 共享库仍必须事先由同TOKEN冻结。确认能力不允许绕过冻结闸门或图锁；完整导入在原事务中执行，目标出现额外/不同内容即回滚，不覆盖新修订。
- 两种后端导入后继续冻结，不自动解冻、启动应用、切换连接或切换入口。

## 结果未知与恢复

导入响应丢失后，保留原BUNDLE、snapshot.digest、能力声明和TOKEN，重复原confirmed命令核对。FILE要求完整内容相同；共享库继续采用原同键同字节导入合同，并在提交后回读整包摘要。不能通过去掉确认、换TOKEN或忽略内容冲突重试。

包发生变化后须重新import-review并确认新摘要。源端若已恢复写入，仍按[冻结迁移合同](metadata-migration.md)重新导出最新状态，不能把旧归档直接覆盖到已有新修订的目标。此处没有跨资源分布式事务，提交失联仍须保持冻结并读回核对。

快照中只要含有三段来源，就需要确认 `qualified-source-v1`。共享元数据库须已启用相应读取要求。新 FILE 目标将在导入时设置该门槛。

无新增读取要求的包使用原file-import/db-import；格式1但正文含新格式的包同样需要confirmed导入。要求从当前资产、历史修订和默认/命名看板正文推导，不能用空声明绕过。格式2的声明与正文必须先通过包校验，不能用能力确认放行未知字段、坏摘要、悬空固定引用或不兼容结构。

## 部署能力仍需人工保证

confirmedCapabilities是本次调用的部署声明，不是授权签名或在线节点能力证明。共享库默认仍为版本2；可选[持久读取门槛](metadata-reader-floor.md)在冻结窗口显式提升为3，保护启动与健康检查，尚未实现运行中集群的新旧版本隔离。使用到期数据前必须停止不认识凭据的旧应用，验证各入口使用兼容程序及正确状态，再按既有部署流程切换与解冻。

本批不在用户状态执行导入或切换，不承诺任意应用版本混跑、FE切换或长期容量。新增确认只解决普通导入能够无确认安装到期数据的问题。

## 验证入口

```sh
mvn -o -Dtest=SnapshotImportAdmissionTest,QueryExpirationBuildTest,QueryHistoryExpirationTest,QueryExpirationApiTest,WorkbenchPagingTest,QueryAssetsTest,MetadataMigrationTest,MetadataRetentionTest,HttpExecutionsTest,PublicationReviewTest,PublicationImpactAnalyzerTest,DashboardBindingsTest,WorkbenchCompositionTest test
# 仅配置GRAPH_TEST_METADATA_*指向独立可丢弃库时执行：
mvn -o -Dtest=MetadataMigrationDatabaseTest test
```

SnapshotImportAdmissionTest覆盖审查、无确认拒绝、错误摘要/能力及数据库未被调用、旧格式能力推导、同标识幂等恢复、错误TOKEN/未冻结、快照变化、源路径/符号链接拒绝和普通包兼容。MetadataMigrationDatabaseTest新增共享库冻结、跨连接池回读、正反向迁移、确认后仍拒绝旧包覆盖新修订的合同。

真实数据库验证使用独立合法映射及Doris元数据替身，没有执行Doris业务查询，也没有启动HTTP/Bolt或替换用户验收服务。尚未验证在线节点切换、新旧应用混跑、断电恢复或持续容量；既有ENV/VAL及暂停事项保留。
