# FILE状态的持久读取门槛

2026-12-14。FILE部署可显式保存读取能力要求，启动后的元数据访问、维护迁移和健康检查重新核对该要求。标记缺失时兼容原文件格式；未知、损坏或不可读的要求不降级为空集合。共享库另用[数据库持久门槛](metadata-reader-floor.md)，两者独立。

## 启用与回读

停止不兼容程序及旧维护工具，备份状态，再使用固定Java 21部署包和同一维护TOKEN：

```sh
python3 tools/metadata_migration.py --jar "$JAR" file-freeze "$STATE" "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" file-reader-floor-status "$STATE"
python3 tools/metadata_migration.py --jar "$JAR" \
  file-reader-floor-enable "$STATE" "$TOKEN" query-history-expiration-v1
python3 tools/metadata_migration.py --jar "$JAR" file-reader-floor-status "$STATE"
```

启用必须在已存在的真实状态目录中进行，持有原维护互斥并确认同TOKEN冻结；根符号链接、错误TOKEN、未知能力、其他维护所有者及未完成到期恢复标记均拒绝。未知或损坏的已有门槛不能被enable覆盖。

从[读取能力对照表](runtime-capabilities.md#读取能力对照)选择需要的能力。`file-reader-floor-enable` 每次添加一项。例如还需要加权路径资产时，在同一冻结窗口将示例最后一个参数替换为 `weighted-path-assets-v1` 再执行一次。用 `file-reader-floor-status` 核对完整列表，已有要求会保留并按名称排序。

门槛写入根目录的`.metadata-reader-floor`，内容为`format=1`和非空、无重复的`requiredCapabilities`列表。文件先同步，再同目录原子替换并同步目录；它不修改业务文档、版本、查询正文或冻结TOKEN。重复同要求返回`reused=true`，不重写标记并补做目录同步。响应未知时用原参数重新核对，不据失败推断尚未落盘。

CLI输出仍为`METADATA_MIGRATION {JSON}`。status返回`enabled`、`format`和`requiredCapabilities`；enable返回`floor`及`reused`，不输出状态路径、TOKEN或业务正文。没有禁用、降级或删除入口，不自动解冻或修改程序包。

## 访问与健康

FILE文档后端在构造及实际读取、写入、列表、目录访问前重新核对门槛，不缓存“曾经检查成功”的结果。映射/工作台构造因此可拒绝不兼容状态；已构造实例也不能凭旧校验读取新增的不支持要求。文件写许可和解冻同样校验；维护状态仍可独立回读，冻结操作仍可用于隔离写入。

标记最多8 KiB，能力列表最多128项；格式号、字段、JSON类型、重复字段、尾随内容和能力内容均严格校验。目录、普通/悬空符号链接和非普通文件均拒绝；大小检查后仍有界读取，打开标记时不跟随符号链接。

业务访问返回固定`STORE_UNAVAILABLE`，不将路径、未知能力正文或底层文件错误传给HTTP/Bolt调用方。`metadata`健康项使用配置的`graph.state-dir`检查FILE门槛，失败时DOWN且没有错误详情。健康检查不创建状态目录或改写要求；独立liveness不受此检查影响。

本合同原先只控制FILE元数据访问；[后续运行准入](file-reader-admission.md)已把FILE接入非集群周期检查和双时钟租约，对新HTTP业务及Bolt RUN统一控制。FILE仍不需要元数据库。已经加载的正文、在途查询和已有结果不被撤销，原取消和结果消费合同继续有效。

## 迁移与到期维护

导出和已有目标导入先校验本地门槛。有效标记不纳入业务文档集合、快照摘要或迁移清单；它属于部署策略，导出包不会把它带到另一个状态目录。新目标是否启用门槛由部署方显式决定；对已有冻结目标进行幂等导入时保留其原门槛字节。共享库与FILE互迁也不自动复制门槛策略。

[查询到期计划及FILE恢复](file-query-expiration.md)继续按原文档摘要和固定引用判断，门槛不会改变计划摘要或成为业务候选。启用要求不能越过未完成恢复标记，恢复仍使用原计划，不通过修改门槛清理恢复证据。

## 验证与边界

```sh
mvn -o -Dtest=FileReaderFloorTest,FileReaderFloorCompatibilityTest,MetadataReaderFloorTest,MetadataMigrationTest,QueryHistoryExpirationTest,MetadataStorageTest,StandaloneReaderLifecycleTest test
```

标记只约束认识并执行检查的程序，不能让旧程序自动理解新格式，也不能阻止不遵守锁的手工删除、替换或旁路写入。启用前仍须停止旧进程及旧工具，核对全部入口。每次检查都是时间点观测，不提供门槛读取与后续文件操作之间的跨资源原子屏障；目录枚举、已读正文和在途工作可能继续使用此前取得的内容。

本轮不证明设备断电持久性、任意版本混跑、旧程序强制隔离或生产稳定性验收。自动历史清理仍未实现，持续负载、FE、跨主机演练及既有ENV/VAL事项保留。
