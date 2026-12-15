# 非集群实例的读取准入检查

2026-12-14。未启用集群的实例定期重新核对读取要求：PostgreSQL/MySQL使用[共享库门槛](metadata-reader-floor.md)，FILE使用[文件门槛](file-reader-floor.md)，其[运行准入](file-reader-admission.md)已接入同一路径。启动验证完成后仍以STARTING拒绝新工作，在主上下文就绪时复查成功才开放准入。集群继续使用[原心跳检查](cluster-reader-admission.md)，不重复启动检查线程。

## 状态和期限

每个适用实例使用一个守护调度线程，固定延迟且检查不重叠，共享库复用原元数据库连接池及SQL/网络期限，FILE有界读取配置目录中的门槛文件。每轮只读版本和必要的能力要求，不扫描业务正文、不访问Doris，也不自动修改要求或重试业务查询。

发现未知版本、未知能力、要求缺失或存储读取失败时，立即将本地新准入置为UNAVAILABLE。后续成功复查可恢复普通UNAVAILABLE实例，但不能撤销DRAINING或STOPPING。关闭不等待检查I/O，迟到结果不能恢复准入；已排空实例没有因此新增自动RESUME入口。

租约从检查发起前开始，慢响应不能额外延长证据有效期。准入同时检查单调时钟和墙钟，任一到期都停止接收新工作；因此调度停顿或借连接阻塞期间也不能无限维持READY。此租约仅控制本地准入，不写成员表，不表示集群登记。

| 配置 | 环境变量 | 默认值与约束 |
|---|---|---|
| `graph.metadata.reader-admission.interval-ms` | `GRAPH_METADATA_READER_ADMISSION_INTERVAL_MS` | 1000；100至10000毫秒 |
| `graph.metadata.reader-admission.lease-ms` | `GRAPH_METADATA_READER_ADMISSION_LEASE_MS` | 15000；至少为间隔的3倍，且不超过120000毫秒 |

这两个配置独立于`graph.cluster`，配置值非法时拒绝装配。检测延迟受上一轮耗时、间隔、连接/SQL期限及调度影响；不承诺门槛变更后立即全局生效。

## HTTP与Bolt

HTTP过滤器在Spring Security认证授权之后运行，并禁用Servlet容器的重复注册。未认证业务请求仍返回401；新业务被拒绝时返回固定503代码`METADATA_READER_NOT_READY`，不返回能力正文、连接详情或凭据。`/graphs/`和`/workbench/api/`业务接口均受控，包含不经过执行账本的发布、草稿和目录请求。

静态页面、GET认证引导`/workbench/api/bootstrap`、认证后的`/runtime/capabilities`及独立运维接口保留。原readiness组中的准入健康项继续反映WorkAdmission是否接受新工作；`/cluster/ready`仍仅用于启用集群的部署，不能用它判断非集群实例就绪。

故障时已接受工作的合同如下：

| 请求 | 处理 |
|---|---|
| 新预留、无预留的查询、普通业务读写 | 拒绝；恢复准入后由调用方显式重试 |
| 已有预留的PUT重读 | 仅放行本地主体/图/ID已存在的预留；原控制器继续核对正文路径，不能创建新预留 |
| 执行状态、摘要、取消 | 放行到原控制器，继续核对认证主体、实例、标识及保留期；未知执行保持原404 |
| 已确认预留的POST执行 | 只有同主体、同图、单个合法ID头及完全相同的本地只读路径才可放行；实例头与一次执行规则继续由原执行入口校验 |
| 伪造ID、重复ID头、其他主体/图/路径、未确认预留 | 不能凭客户端头绕过新准入，发布等写接口没有此例外 |

Bolt复用现有WorkAdmission的新RUN检查。既有事务结果消费和HTTP在途执行不因门槛故障被主动取消，取消通道仍可使用。这不证明后续业务一定成功：原执行仍可能因数据库要求、连接故障或原预算失败。

## 验证与边界

```sh
mvn -o -Dtest=StandaloneReaderLifecycleTest,StandaloneReaderSecurityTest,WorkAdmissionTest,HttpSecurityTest,ClusterLifecycleTest,RuntimeCapabilityRoutingTest,HttpExecutionsTest test
# 只使用显式配置的独立可丢弃元数据库：
mvn -o -Dtest=StandaloneReaderDatabaseTest,ClusterReaderFloorDatabaseTest,MetadataReaderFloorDatabaseTest test
```

这项能力只约束运行本次代码的合作实例，不是跨节点或跨资源原子屏障。检查后门槛仍可能变化，已接受请求仍可继续；未接入检查的旧程序和工具仍须由部署方停止。本批没有新增DDL、要求降级、自动清理或强制隔离旧进程；FILE除[逐操作读取门槛](file-reader-floor.md)外，已在[后续批次](file-reader-admission.md)接入同一周期线程；不重复创建FILE专用线程。完整HTTP/Bolt/Doris部署、任意版本混跑及生产稳定性验收不在本轮证明范围；持续负载、FE及跨主机演练继续暂停。
