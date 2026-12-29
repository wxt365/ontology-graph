# 元数据冻结、迁移与回退

2026-12-12。维护工具只处理映射和工作台文档，不搬运Doris业务数据，也不复制游标签名密钥、执行结果、成员租约或取消上下文。使用Java 21及完整部署jar，命令不启动HTTP/Bolt，不连接Doris。

## 格式和升级边界

新共享库按顺序部署所选`src/main/resources/metadata/{postgresql,mysql}`目录的V001、V002、V003。非集群共享库可省略V002。V003引入持久写入闸门并把`og_metadata_version`升级为2。当前程序接受基础版本2及带已识别要求的版本3；可选[持久读取门槛](metadata-reader-floor.md)须单独部署V004并显式启用。旧版本1及未知版本不兼容，不静默回退。

V003前先停止不认识该闸门的旧应用并备份元数据库。PostgreSQL脚本在事务中部署；MySQL DDL隐式提交，部分失败须由部署方核对已建表和版本后修复，不能盲目重跑整份脚本。此次不是V001应用与V003应用的无停机混跑承诺。后续兼容滚动升级仍需为每个具体版本对验证读写、保留未知字段及回退；目前只实测同一部署包的代次更换。

迁移前按[映射来源升级说明](doris-multi-database.md#2-升级与启用)核对每个顶点和边的位置。含完整来源的快照必须确认 `qualified-source-v1`，共享库导入前先部署 V004 并启用该读取要求。仅含表名的图不能直接迁移。

对符合要求的文档，文件迁移保留原JSON字节、ID、版本、模型摘要、查询修订和当前指针。未来孤立历史候选仍保留为候选，不提升为已提交。模型、发布意向与索引、报告、查询历史、跨图固定卡片继续用原存储读取规则校验；未知字段、坏摘要、缺引用和目标冲突均停止，不能靠重新保存来丢弃内容。

查询历史现在可包含[有效到期凭据](query-history-expiration.md)，按原字节迁移；普通缺失仍报错，固定卡片引用到期修订会停止迁移。已有[离线计划与新包构建](query-history-maintenance.md)入口，源包保持不变。含凭据的新产物使用格式2及显式读取能力，旧工具不能导入；仍未承诺旧应用读取或混跑，运行状态启用凭据前须完成部署版本准入。

## 冻结与导出

以下`$TOKEN`须为本次维护生成的小写UUID，`$JAR`指向固定的独立运行包。先执行`python3 tools/metadata_migration.py --help`；Java不在PATH时用`--java /path/to/java`。

```sh
python3 tools/metadata_migration.py --jar "$JAR" file-freeze /state/schemas "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" file-status /state/schemas
python3 tools/metadata_migration.py --jar "$JAR" file-export /state/schemas /backup/export-001 "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" inspect /backup/export-001
```

冻结持久化到状态目录，不随进程退出消失。文件写入与维护共用跨进程锁，锁被占用时返回繁忙，等待之前的写操作完成后使用同一TOKEN重试冻结。数据库冻结等待已准入写事务结束，再切换全局闸门；后续各图事务在取图锁前核验闸门，因此不能绕过冻结。冻结成功后普通读取及只读查询仍可运行，元数据写入返回503 `STORE_FROZEN`。冻结、导入或解冻响应丢失时先读取原维护状态，不能猜测提交结果。

**尚未支持冻结的旧FILE应用必须先停止。** 旧程序不会识别新冻结标记。完整状态目录另做原始备份，包括锁和未提交候选；迁移包只包含已识别的业务JSON和清单，不能代替源目录的原始备份。

迁移包为`manifest.json`与`data/`，包含逐文档图名、字节数和SHA-256，以及按键排序的整包摘要。导出目标必须不存在，不覆盖备份；临时包完成校验后原子发布。拒绝符号链接与特殊文件。当前工具上限10000份文档、256 MiB、每份8 MiB、1024张目标图；超限停止，需专项迁移。迁移过程可能使用本地临时空间，备份和临时目录使用仅所属用户可进入的权限。

无到期凭据的包继续使用manifest格式1。含凭据的新导出/构建包使用格式2并声明requiredCapabilities=[query-history-expiration-v1]，格式2的声明必须与正文匹配；不认识格式2的旧工具拒绝读取。当前工具仍能读取先前格式1包，包括早期凭据夹具。包内metadataVersion仍为2，区别于可选提升为3的共享库存储版本。能力声明不是在线节点升级证明，不能据此承诺旧应用混跑。输出父目录的维护互斥也覆盖新包发布，不覆盖已有不同产物。

## 文件切换到共享库

导出包还可运行[历史保留只读评估](metadata-retention.md)：`retention-plan /backup/export-001 20 50`。它核对相同清单与业务引用，报告保护原因和待审查候选，不精简迁移包、不删除记录，也不解冻源端；正式迁移仍搬运完整快照。

含到期凭据的包必须先按[导入准入](snapshot-import-admission.md)运行import-review，再使用db-import-confirmed；普通db-import会拒绝，即使正文来自格式1旧包。能力确认不证明运行节点已经升级。

保持源文件冻结，向新暂存元数据库部署DDL，按[共享库配置](shared-metadata.md)设置`GRAPH_METADATA_MODE/JDBC_URL/USER/PASSWORD`。凭据由环境注入，不出现在命令参数或迁移清单中。

```sh
python3 tools/metadata_migration.py --jar "$JAR" db-freeze "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" db-import /backup/export-001 "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" db-export /backup/db-readback-001 "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" inspect /backup/db-readback-001
```

导入在同一事务中比较目标并写入全部文档。空库或同键同字节的未完成目标可导入；目标多出文档或内容不同就停止，不合并两份权威状态。重复导入同一快照幂等。提交结果不确定时保持冻结，通过原快照重跑及读回摘要核实。

逐图核对清单、摘要和当前指针，再启动指向暂存库的各节点，从每个节点读回模型历史、已提交/未提交发布记录及固定查询修订卡片。确认Doris指向正确业务库，使用原阶段1样例执行真实查询。入口切至共享库节点后才开放共享库写入：

```sh
python3 tools/metadata_migration.py --jar "$JAR" db-status
python3 tools/metadata_migration.py --jar "$JAR" db-thaw "$TOKEN"
```

旧文件源继续冻结并从入口摘除，避免两边同时写。首次共享库写入之前切换失败，可以撤回入口并显式`file-thaw /state/schemas "$TOKEN"`；产生新写入后不得直接启用旧备份。

## 反向迁移

先冻结共享库并保持冻结，等待先前写事务结束后导出最新全部文档。恢复到**新的文件目录**，不能对当前运行目录逐文件覆盖：

```sh
python3 tools/metadata_migration.py --jar "$JAR" db-freeze "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" db-export /backup/reverse-001 "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" file-import /backup/reverse-001 /state/restored-001 "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" file-export /state/restored-001 /backup/reverse-readback-001 "$TOKEN"
```

文件目标自动保持冻结。含到期凭据时使用file-import-confirmed，绑定import-review的快照摘要和读取能力。已存在目标只允许同TOKEN冻结且全部字节一致的幂等重跑，且目标必须在源包之外并拒绝符号链接。核对并以`GRAPH_METADATA_MODE=FILE`、`GRAPH_CLUSTER_ENABLED=false`启动单节点，切换入口后再`file-thaw /state/restored-001 "$TOKEN"`。共享源保留冻结；FILE不提供集群多写能力。回退到相同共享库的兼容应用通常优于反向迁移。

## 冻结库原地维护

已有源包和已审查到期计划时，可按[共享库冻结到期应用](database-query-expiration.md)在同一元数据库中事务替换获准历史。它核对完整源状态与结果，不是放宽普通导入的冲突覆盖规则，也不自动解冻或探测在线节点版本。FILE可使用新目录切换，或按[FILE冻结恢复](file-query-expiration.md)逐文件应用；未完成标记存在时不能解冻或普通导出。

## 验证

`MetadataMigrationTest`覆盖文件往返、原ID/指针/未来候选、固定历史引用、冻结写入、错TOKEN、丢失索引、未知字段、篡改、符号链接与目标冲突。`MetadataMigrationDatabaseTest`需显式可丢弃元数据库，独占测试库并清理其中业务文档，不能在运行中的集群库执行。覆盖双连接池冻结屏障、错误TOKEN、原子幂等导入、共享库新增修订后的反向迁移、旧备份覆盖拒绝及不兼容结构拒绝。

```sh
mvn -Dtest=MetadataMigrationTest test
# 按shared-metadata.md设置GRAPH_TEST_METADATA_*，仅使用独立可丢弃库。
mvn -Dtest=MetadataMigrationDatabaseTest test
```

元数据库、文件系统和入口无法形成一个分布式提交。工具提供冻结和一致的读回证据，部署负责人仍须按上述顺序切换，防止旧入口或旧进程继续写入。目标环境的跨主机、备份恢复耗时与容量验收另行记录。

本轮文件迁移5项通过；两种真实元数据库各运行迁移/共享事务/执行归属组合21项，无失败、错误或跳过。完整部署包另外在PostgreSQL双节点及随机Doris库完成HTTP冻结、写入503与查询继续、导出/导入FILE独立服务、原publicationId及固定旧查询卡片回读并真实返回4人、FILE导回共享库摘要一致、解冻后保存revision 3、旧快照覆盖拒绝及最新反向目录回读。FILE与共享库源均保持冻结直至演练核对完成；临时实例、反向目录和随机Doris库随后清理。MySQL的业务记录往返由独立连接池集成测试验证，未把该层测试冒充MySQL部署包的同一套HTTP切换演练。

迁移文档数量、单份/总字节及清单/目录条目上限已集中到`MetadataSizeLimits`，与共享库快照及元数据读写预算统一引用。默认值和包格式不变；写出清单前也检查其字节上限，避免生成自身无法读取的包。当前未将这些边界开放为实例配置，原因及后续扩容约束见[资源预算说明](resource-budgets.md)。
