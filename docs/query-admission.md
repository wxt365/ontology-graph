# 查询准入与执行作用域

更新日期：2026-12-12。本批对应审查R04及R08的执行作用域部分，继续仅面向Doris。

## 准入顺序

`graph.max-concurrent-queries`（环境变量`GRAPH_MAX_CONCURRENT_QUERIES`，默认8）为同一服务实例的共享额度。普通REST、Bolt、查询资产执行和草稿预览最终使用同一查询入口；编译、借连接、Doris执行、结果归一化及连接关闭期间持续占用一次额度。

1. 核对取消信号及Cypher非空、最长65536字符等廉价文本条件。
2. 尝试取得额度，满额立即抛出`Query.Busy`，不等待、不排队、不解析语法树或创建计划，也不借Doris连接。
3. 在额度内编译，保留原词法单元、嵌套、参数、绑定值、候选及遍历预算；编译后再次核对取消。
4. 在原阶段观测下借连接、执行和归一化，退出连接作用域后归还额度。编译失败、取消、连接失败和运行异常均经finally归还，不增加重试。

发布、回滚、源端目录、工作台检查、查询资产分析与质量检查继续共用该额度。查询资产的`Compiler.analyze`也在额度内，编译与元数据检查只认领一次；发布影响分析原本已在额度内，不重复认领。图映射和本地文档读取不因此变成业务查询。

满额时，非空且长度合法的语句即使含语法、参数或语义问题，也先得到忙碌拒绝；容量恢复后才返回相应编译错误。空文本、超长文本与预先取消仍在认领前拒绝。HTTP/Bolt既有忙碌错误映射保持不变。

## 执行职责

`GraphService`保留映射、历史、发布、工作台校验及探索请求准备。包内`DorisQueryExecution`负责查询和探索的运行作用域：共享额度与Doris连接、取消上下文、阶段指标、结果负载检查、图身份隔离及日期规范化。它由同一GraphService构造，使用原DataSource和同一个Semaphore，不增加Spring Bean、数据库连接池或另一套容量配置。

公开的`GraphService.PublishedSchema`和`GraphService.Result`保持原类型，HTTP/Bolt调用方继续访问GraphService。查询参数、Doris SQL及绑定顺序、单SQL/Frontier/BFS选择、游标实例身份、图对象精度及持久化格式保持原合同。

`ObservedConnection`随作用域一起迁移，连接关闭单独记录release阶段；执行与关闭同时失败时仍保留主异常及被抑制的关闭异常。取消在编译期间到达时，不强行终止解析器线程；待有界编译返回后检查取消，阻止继续借连接。数据库执行期限及取消等待策略没有延长。

## 观测与验证

普通查询满额拒绝发生在compile阶段开始前，mode为unknown、outcome为busy，不增加compile成功次数、SQL调用数或连接借用。输入在廉价检查处失败同样不进入compile阶段。已有服务总耗时、阶段时长、活跃量、取消及摘要合同继续保留；查询资产校验未在本批新建独立阶段指标。

`QueryAdmissionTest`在真实编译器参数检查处控制时序，不替换编译器，不访问真实数据库。覆盖编译占用时其他查询/资产/质量操作被拒绝、资产编译占用同一额度、编译期间取消、非法文本、预先取消、编译失败及Error后额度和观测清理。满额拒绝的请求不能进入另一个参数检查或连接池。本测试证明容量边界，不提供QPS或延迟承诺。

```sh
JAVA_HOME=/path/to/jdk21 mvn -o \
  -Dtest=QueryAdmissionTest,GraphServiceValidationTest,ExecutionObservationTest,QueryMetricsTest test
```

真实Doris验证沿用现有`DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`及随机库创建/清理夹具，定向复验REST/Bolt、固定图值、Frontier、最短路径、探索、查询资产和取消；不得将跳过的数据库测试计为通过。持续负载及FE故障演练继续保持暂停。

R08在本批只完成执行作用域提取；工作台服务、映射校验及Compiler内部职责仍待后续分批处理。
