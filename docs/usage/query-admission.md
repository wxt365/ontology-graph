# 查询准入与执行作用域

REST/Bolt及元数据操作共用Doris执行额度。连接数、工作线程、执行额度、等待位置及Doris连接池的参数速查、默认值依据和完整配置示例见[并发配置说明](resource-budgets.md#连接线程与查询并发)。

## 准入顺序

`graph.max-concurrent-queries`（环境变量`GRAPH_MAX_CONCURRENT_QUERIES`，默认8）为同一服务实例的共享额度。普通REST、Bolt、查询资产执行和草稿预览最终使用同一查询入口；编译、借连接、Doris执行、结果归一化及连接关闭期间持续占用一次额度。

1. 核对取消信号及Cypher非空、最长65536字符等廉价文本条件。
2. 尝试取得额度；满额时默认允许最多8个请求各等待50毫秒。取得额度前不解析语法树、不创建计划，也不借Doris连接。等待队列满或期限到达抛出`Query.Busy`，不自动重试。
3. 在额度内编译，保留原词法单元、嵌套、参数、绑定值、候选及遍历预算；编译后再次核对取消。
4. 在原阶段观测下借连接、执行和归一化，退出连接作用域后归还额度。编译失败、取消、连接失败和运行异常均经finally归还，不增加重试。

发布、回滚、源端目录、工作台检查、查询资产分析与质量检查继续共用该额度。查询资产的`Compiler.analyze`也在额度内，编译与元数据检查只认领一次；发布影响分析原本已在额度内，不重复认领。图映射和本地文档读取不因此变成业务查询。

如果没有等待位置或等待超时，非空且长度合法的语句会先收到繁忙错误。若在等待期内取得额度，服务继续编译并报告相应的语法、参数或语义错误。空文本、超长文本与预先取消仍在认领前拒绝。HTTP/Bolt既有忙碌错误映射保持不变。

Bolt还受独立的协议工作线程上限约束，默认8个工作线程，调度队列为零容量交接。官方执行器无法分配线程时返回`Neo.TransientError.Request.NoThreadsAvailable`并关闭对应连接；这与查询额度拒绝使用的`Neo.TransientError.General.DatabaseUnavailable`分别记录。拒绝可能发生在RUN或PULL调度时，不能据此推断整条查询从未访问Doris，也不能当作已经取得完整结果。调用方应有界退避，组件与验收工具不自动重放当前语句。容量测试须分别统计协议线程繁忙和查询额度繁忙，并验证后续请求及资源回收。未认证连接拒绝时须将强制关闭交给官方调度器，避免本地提前关闭与官方状态机竞争；相应修复和直接回归见[VAL-007](../project/known-issues.md#val-007未认证bolt连接在线程拒绝后未回收)。已通过修复后的SF1一小时及连接/结果归零检查；其他断连场景仍以独立验收为准。

## 执行职责

`GraphService`保留映射、历史、发布、工作台校验及探索请求准备。包内`DorisQueryExecution`负责查询和探索的运行作用域：共享额度与Doris连接、取消上下文、阶段指标、结果负载检查、图身份隔离及日期规范化。它由同一GraphService构造，使用原DataSource和同一个公平Semaphore；准入等待由共享QueryAdmission封装，不增加数据库连接池。

公开的`GraphService.PublishedSchema`和`GraphService.Result`保持原类型，HTTP/Bolt调用方继续访问GraphService。查询参数、Doris SQL及绑定顺序、单SQL/Frontier/BFS选择、游标实例身份、图对象精度及持久化格式保持原合同。

`ObservedConnection`随作用域一起迁移，连接关闭单独记录release阶段；执行与关闭同时失败时仍保留主异常及被抑制的关闭异常。取消在编译期间到达时，不强行终止解析器线程；待有界编译返回后检查取消，阻止继续借连接。数据库执行期限没有延长。准入等待前后检查取消，中断恢复线程中断标志；已取消请求即使刚取得额度也先归还，不进入编译和连接池。等待期间最多在配置的等待期限后检查取消。

## 观测与验证

普通查询满额拒绝发生在compile阶段开始前，mode为unknown、outcome为busy，不增加compile成功次数、SQL调用数或连接借用。启用等待时，普通查询的准入耗时计入acquire阶段，与借连接耗时累计；服务总耗时包含该等待；`ontograph_query_inflight`也包含等待准入的请求，不能把该指标直接当成正在Doris执行的连接数。输入在廉价检查处失败同样不进入compile阶段。已有服务总耗时、阶段时长、活跃量、取消及摘要合同继续保留；查询资产校验未在本批新建独立阶段指标。

`QueryAdmissionTest`在真实编译器参数检查处控制时序，不替换编译器，不访问真实数据库。覆盖编译占用时其他查询/资产/质量操作被拒绝、资产编译占用同一额度、编译期间取消、非法文本、预先取消、编译失败及Error后额度和观测清理。满额拒绝的请求不能进入另一个参数检查或连接池。本测试证明容量边界，不提供QPS或延迟承诺。

```sh
JAVA_HOME=/path/to/jdk21 mvn -o \
  -Dtest=QueryAdmissionTest,GraphServiceValidationTest,ExecutionObservationTest,QueryMetricsTest test
```

真实Doris验证沿用现有`DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`及随机库创建/清理夹具，定向复验REST/Bolt、固定图值、Frontier、最短路径、探索、查询资产和取消；不得将跳过的数据库测试计为通过。单机持续负载按[性能验收](../testing/performance-acceptance.md)执行；主动FE故障演练需单独具备环境与授权。

## 有界等待配置

| 配置 | 环境变量 | 默认值 | 范围 |
| --- | --- | --- | --- |
| `graph.query-admission.max-queued` | `GRAPH_QUERY_MAX_QUEUED` | 8 | 0～1024 |
| `graph.query-admission.wait-timeout-ms` | `GRAPH_QUERY_QUEUE_WAIT_MS` | 50 | 0～1000毫秒 |

任一值为0即关闭等待。默认8个等待位置用于吸收一倍执行额度的短时超额请求；50毫秒只用于短时间交接执行位置，不是SQL执行期限或新的Doris容量。它是初始配置，需结合吞吐、尾延迟和繁忙率调优，重启生效。执行额度及Hikari最大连接默认仍各为8。业务端在收到繁忙后应有界退避，不能持续无间隔重发。

`QueryAdmissionWaitTest`覆盖等待上限、期限、取消、中断和容量归还；即时拒绝的原有合同由关闭等待的夹具继续验证。性能比较需要充分预热、交替8/16客户端，并同时记录成功吞吐和繁忙数，不能只看总请求速率。
