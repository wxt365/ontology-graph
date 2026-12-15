# FILE实例的运行准入

2026-12-14。[FILE持久读取门槛](file-reader-floor.md)原先只约束文件访问及metadata健康检查，本地WorkAdmission仍可能READY，未访问文件的目录等接口也可能继续接单。本批把FILE接入[非集群周期准入](standalone-reader-admission.md)，使新业务、Bolt新RUN和运行能力接口的本地状态共用同一结果。

## 启动与周期检查

正式Spring装配的FILE实例初始为STARTING。主上下文就绪时，从配置的`graph.state-dir`确认读取要求，成功后才READY。没有标记的旧目录仍兼容，但也定期检查，不能在启动后新增不支持要求时继续永久接单。检查不创建目录、改写要求、解冻或扫描业务文档，也不引入元数据库。

每个非集群实例使用原有一个守护线程和固定延迟检查，不为FILE增加第二套调度器。FILE检查本地门槛，PostgreSQL/MySQL继续走原连接池和readerFloor；集群仍只使用原心跳。预算沿用原配置：

| 配置 | 默认值 | 约束 |
|---|---:|---|
| `graph.metadata.reader-admission.interval-ms` / `GRAPH_METADATA_READER_ADMISSION_INTERVAL_MS` | 1000 | 100至10000毫秒 |
| `graph.metadata.reader-admission.lease-ms` / `GRAPH_METADATA_READER_ADMISSION_LEASE_MS` | 15000 | 至少为间隔的3倍，且不超过120000毫秒 |

出现不支持、损坏、缺失要求的标记或读取失败后，关闭新准入并保持UNAVAILABLE；普通不可用状态可在成功复查后恢复，DRAINING和STOPPING不能被覆盖。同一轮检查不重叠；关闭不等待存储I/O，迟到结果不能恢复准入。持续失败只在首次失败时记录固定警告，复查成功后重新允许记录下一次失败，不输出路径或要求正文。

租约从检查开始前计时，单调时钟或墙钟任一到期即拒绝新工作。文件系统阻塞、调度停顿或迟到成功不能额外获得一份完整租约。检测存在间隔和调度窗口，已确认的缺失标记同样只是一次观测；本程序不会手工删除或修复标记。

## HTTP、Bolt与状态

FILE复用认证授权之后的StandaloneReaderFilter。`/graphs/`及`/workbench/api/`新业务请求返回503 `METADATA_READER_NOT_READY`，包括未经过执行账本的目录、模型发布等接口。错误消息不再只称“元数据库”，同时适用于FILE和共享库。匿名请求仍先返回401，静态页面、GET认证引导和认证后的运行能力接口继续可用。

`/runtime/capabilities`仍只读取本地状态，不为请求重新访问文件；检测失败或租约过期后报告UNAVAILABLE。readiness组继续由metadata检查和准入健康项反映不可用，liveness保持独立。`/cluster/ready`仍仅适用于集群，不能作为FILE实例的就绪入口。

既有HTTP状态、摘要、取消、同主体/图/标识的预留重读，以及完全绑定已确认只读路径的执行，保留[原控制合同](standalone-reader-admission.md)。不能凭客户端执行头绕过发布/写接口的新准入限制。能穿过准入层不代表业务一定成功，原文件读取仍可能按`STORE_UNAVAILABLE`失败。

Bolt在新RUN进入时使用同一WorkAdmission，失败返回`Neo.TransientError.General.DatabaseUnavailable`；已接受查询的PULL仍可消费已有结果。恢复后由调用方显式发起新RUN，不自动重放此前失败语句。冻结与读取要求是两个独立合同：复查成功不会解冻或撤销原写入限制。

## 验证与边界

```sh
mvn -o -Dtest=FileReaderAdmissionTest,StandaloneReaderLifecycleTest,StandaloneReaderSecurityTest,WorkAdmissionTest,ClusterLifecycleTest,HttpExecutionsTest,RuntimeCapabilitiesTest,FileReaderFloorTest,HttpSecurityTest,FileReaderBoltAdmissionTest test
# 共享库回归仅指向独立可丢弃元数据库：
mvn -o -Dtest=StandaloneReaderDatabaseTest test
```

本批只约束运行新代码的合作实例，不是跨节点原子屏障，不撤销在途查询和已读正文，也不能隔离未接入检查的旧进程。未增加自动清理、要求降级或用户状态维护；没有重新启用持续负载、FE或跨主机演练。协议和局部功能验证不等于真实Doris业务、完整部署升级或生产稳定性验收。
