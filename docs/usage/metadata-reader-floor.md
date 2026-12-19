# 共享元数据库的持久读取门槛

2026-12-14。新增可选V004表及显式启用命令，将共享库最低读取能力保存到库中。启用时在同一事务写入要求并将存储版本从2提升为3；当前程序启动和原metadata健康检查会验证该要求。FILE状态不使用此门槛。

本合同说明门槛启用及启动/健康校验；新版集群另已接入[运行中门槛检查](cluster-reader-admission.md)，覆盖首次登记、心跳和RESUME；非集群共享库另有[周期读取准入](standalone-reader-admission.md)。启用前必须停止不兼容程序、旧维护工具并核对全部入口；不能在仍接流的旧进程背后提升版本后就认定它已被隔离。FILE另使用[独立文件门槛](file-reader-floor.md)，不与数据库存储版本混用。

## 部署与启用

先使用当前支持版本2的程序冻结并导出备份，记录原TOKEN和元数据库端点。停止旧程序，按[运行能力预检](runtime-capabilities.md)核对计划启用的快照及指定直连实例，再由部署账号安装所选数据库脚本：

- PostgreSQL：[V004__reader_floor.sql](../../src/main/resources/metadata/postgresql/V004__reader_floor.sql)。
- MySQL：[V004__reader_floor.sql](../../src/main/resources/metadata/mysql/V004__reader_floor.sql)。

V004仅创建`og_metadata_reader_floor`，**不改变版本、不预置能力、不解冻**。版本2程序不需要该表，原V001/V003部署继续兼容；应用不自动执行DDL。MySQL建表隐式提交，安装中断需核对表是否完整，不能把DDL与后续启用视为同一事务。

使用固定Java 21新部署包，在已由本次TOKEN冻结的共享库显式启用：

```sh
python3 tools/metadata_migration.py --jar "$JAR" db-reader-floor-status
python3 tools/metadata_migration.py --jar "$JAR" \
  db-reader-floor-enable "$TOKEN" query-history-expiration-v1
```

数据库连接及凭据仍来自原元数据环境变量。从[读取能力对照表](runtime-capabilities.md#读取能力对照)选择需要的能力。`db-reader-floor-enable` 每次添加一项，保留已有要求。例如要追加加权路径资产的读取要求，在同一冻结窗口把命令最后一个参数替换为 `weighted-path-assets-v1` 再执行一次。未知能力和非法TOKEN在写入前拒绝。未冻结、不同TOKEN、缺少V004表或未知预置要求均拒绝，不能覆盖已有未知能力记录。

命令先独占原维护闸门，再锁定版本行。能力插入和版本2→3在同一事务中提交，不修改映射、模型、查询或看板文档。首次返回`{"floor":{"metadataVersion":3,"requiredCapabilities":["query-history-expiration-v1"]},"reused":false}`；同TOKEN重复核对返回reused=true，仍须处于冻结状态。普通状态命令只读返回metadataVersion和requiredCapabilities。

启用后不自动导入/到期、不解冻、不替换程序或切流。按[确认导入](snapshot-import-admission.md)或[冻结到期应用](database-query-expiration.md)执行后续操作，原摘要、能力确认、引用重核及恢复合同保留。

## 启动和健康检查

| 存储状态 | 当前程序行为 |
|---|---|
| 版本2 | 保留原兼容路径，不访问可选门槛表 |
| 版本3且要求非空、全部为本程序已识别能力 | 继续核对原维护闸门和业务表结构，通过后允许启动 |
| 版本3但表缺失、要求为空或包含未知能力 | 拒绝启动，已运行当前程序的metadata健康检查报告DOWN |
| 未知存储版本 | 拒绝启动，不按版本2回退 |

健康检查复用同一verify路径，失败详情不公开能力正文、SQL或凭据。只有“代码支持全部持久要求”才能通过；报告门槛能力不等于已扫描全部业务文档、Doris健康或集群接流状态。

修改前的旧程序只接受存储版本2，因此会拒绝重新连接版本3库。此约束不代表撤销它已经借出的连接、已加载模型或执行中的查询；旧程序若未调用验证路径，仍可能继续读写。应先停止旧程序，并按部署方案控制数据库账号和入口，不能只依赖健康探针隔离流量。

## 提交结果未知与恢复

提交不自动重试。连接失联可能发生在服务端提交之后，保持冻结，用新包运行db-reader-floor-status，再使用原TOKEN和原能力重复enable核对：

- 仍为版本2：在表完整且要求可识别时，可重新显式启用。
- 已为版本3且要求匹配：原命令返回已完成，不重复创建要求。
- 版本3但要求缺失/未知：当前包拒绝连接，停止后续写入，由部署方恢复完整结构或使用支持该要求的程序；不得删除要求来让旧包通过。

没有禁用或降级命令。启用后不能为了回退旧应用手工把版本标记改回2；若需要退回旧程序，应制定完整备份/状态回退及应用兼容方案，保留启用后产生的新数据。

## 数据包与运行实例的边界

存储版本3描述该共享库的部署读取要求；迁移包的`manifest.metadataVersion`仍为2，包格式1/2与正文摘要不变。门槛不是业务文档，不随导出包复制，也不会自动启用到另一个库或FILE目录。跨库迁移时须在目标单独部署并启用门槛，原快照确认与能力声明不能省略。

版本2下即使已导入新格式文档，也不会自动提升版本；启用是显式部署决定，不通过读取或普通导入隐式改表。没有自动任务、降级、删除或全版本混跑承诺；FILE门槛见[独立合同](file-reader-floor.md)。新版集群及非集群共享库已有周期性门槛自查；未接入检查的旧程序仍须由部署方停止，既有容量、FE、跨主机及ENV/VAL事项保留。

## 验证入口

```sh
mvn -o -Dtest=MetadataReaderFloorTest,MetadataStorageTest,MetadataMigrationTest,MetadataRetentionTest,QueryExpirationBuildTest,DatabaseExpirationTest,SnapshotImportAdmissionTest,ExpirationRecoveryTest test
# 仅独立可丢弃元数据库：
mvn -o -Dtest=MetadataReaderFloorDatabaseTest,MetadataMigrationDatabaseTest test
```

普通组核对版本2兼容、版本3完整要求、未知结构/能力拒绝、非法请求在连接前拒绝以及健康DOWN脱敏。独立数据库组验证V004准备阶段、原子启用、同标识并发、错误冻结、事务回滚、提交响应丢失、新连接池读取、未知要求阻断启动及原到期/迁移合同。Doris元数据使用替身，不执行用户数据操作。

两种临时数据库容器、状态、提取类、新旧只读jar副本均已清理，源状态备份、包及计划不变。未执行完整HTTP/Bolt服务启动、运行中旧进程隔离、真实Doris业务或用户环境升级，也未修改用户状态或现有验收进程。此对照只证明这两个实际部署包在元数据库初始化路径上的行为，不等于任意应用版本混跑或生产发布验收；既有ENV/VAL和暂停事项保留。
