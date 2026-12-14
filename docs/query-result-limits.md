# 查询结果与SQL执行预算

普通HTTP/Bolt查询默认最多返回100,000行，通过以下配置调整，重启后生效：

```yaml
graph:
    query:
        max-result-rows: 100000
        max-row-bytes: 512KB
        max-result-bytes: 8MB
        timeout-seconds: 30
        max-list-values: 1000
        max-final-parameters: 32768
        max-final-cells: 131072
```

行数环境变量为`GRAPH_QUERY_MAX_RESULT_ROWS`；也可使用启动参数`--graph.query.max-result-rows=200000`。配置必须是1～2147483646的整数，零、负数、非整数和超出范围的值会导致启动失败。上界只为“多取一行”的整数计算保留位置，不表示该数值已经过容量验证。

单个IN列表默认最多1,000个值，可通过`graph.query.max-list-values`或环境变量`GRAPH_QUERY_MAX_LIST_VALUES`调整，重启生效。配置范围为1～4,096的整数，非法配置启动失败；这是本组件的预算，不是Doris或所有关系数据库的统一限制。参数列表、内联列表、HTTP/Bolt查询、查询资产及发布影响分析共用同一配置；展开后的总绑定值仍独立限制为4,096，同一参数重复引用会重复计数。

查询资产和看板的持久文档只使用4,096个总值的结构预算，不把运行配置写进文档格式。降低配置后历史记录仍可读取；保存查询资产、分析或执行超限列表时按当前配置拒绝。看板保存仅作结构检查，卡片执行仍受当前查询配置约束。命令行及未传预算的编译重载保留1,000的默认值。

字节预算支持字节数或Spring DataSize单位（例如`512KB`、`8MB`，KB=1024字节），环境变量为`GRAPH_QUERY_MAX_ROW_BYTES`及`GRAPH_QUERY_MAX_RESULT_BYTES`。必须满足`0 < max-row-bytes <= max-result-bytes < Long.MAX_VALUE`；非法单位、溢出或不合法的大小关系会使启动失败。`graph.query`下未知字段也会拒绝，避免拼写错误静默使用默认值。

普通SQL的JDBC执行期限为`timeout-seconds`，环境变量`GRAPH_QUERY_TIMEOUT_SECONDS`，默认30秒，必须为正整数秒。期限不包含编译、借连接、结果归一化或响应传输；JDBC自身超时仍按原协议返回。Frontier/BFS保留各自的总期限，每批SQL取剩余期限和本配置中较小者。

Connector/J默认socket读取期限已调整为60秒（`GRAPH_DORIS_SOCKET_TIMEOUT_MS`），为默认30秒SQL期限留出余量。调大SQL期限时须同步核对socket期限及JDBC URL同名参数；浏览器普通请求默认等待75秒，传输超时只表示客户端停止等待。健康/目录/发布等元数据操作继续使用原独立期限。

未指定Cypher LIMIT时使用配置上限，指定较小LIMIT时仍以该LIMIT为准；LIMIT 0允许返回空结果。服务最多额外读取一行判断是否超过上限，最终只返回前N行，超出时HTTP响应为`truncated=true`，Bolt结果摘要附带截断通知。不会自动生成下一页或重放查询。

上限约束最终结果行数，不限制Doris表规模和扫描量；例如COUNT可统计大量数据但只返回一行。返回行数上限与以下限制独立生效：

- 单行结果估算默认最多512 KiB，累计默认最多8 MiB，使用上述字节配置；超限整条失败，不返回部分成功结果。错误信息包含限制值和当时估算值（字节），执行摘要保留`ROW_BYTES`/`RESULT_BYTES`及`maximum`、`observed`，不包含业务值。估算值可以是首次越限的前缀，不是扫描完所有数据后的精确总量。
- 普通SQL使用上述可配置期限；Frontier命中路径/状态数量、遍历总期限及最短路径访问数量保持原独立规则。
- 工作台样例预览、邻居分页等专用接口继续使用各自的数量规则。

因此，配置100,000不表示所有查询都能返回满100,000行。调整应结合返回列宽、并发量、堆内存及客户端消费能力评估；本次数值是部署默认值，不是生产容量结论。

SQL原始行、图值组装、最终规范化和Frontier/BFS中间状态/回填分别计数，显式传递同一份不可变配置；各阶段并非共享一个可变计数器，因此不是单查询或JDBC驱动峰值内存的上限。质量/发布检查报告等独立元数据报告仍使用各自原预算，不随查询配置放大。

`Compiler.MAX_ROWS`放在类开头，作为默认值及非Spring简化编译/命令行入口的回退值。HTTP/Bolt从`QueryResultLimits`读取实例配置，不修改全局静态变量；查询资产及发布影响分析沿用同一配置编译，防止分析与实际执行使用不同上限。命令行工具不读取Spring配置文件，使用默认值。

Frontier最终回填SQL预算由`max-final-parameters`及`max-final-cells`控制，默认32,768个绑定值及131,072个候选/列表单元格，环境变量为`GRAPH_QUERY_MAX_FINAL_PARAMETERS`、`GRAPH_QUERY_MAX_FINAL_CELLS`。绑定值包含原查询和量词参数；单元格包括NULL和SQL字面量。两者独立校验，非法零值、负值、非整数或溢出值启动失败；上界分别为2147483646和9223372036854775806，只保留计数空间，不是容量验证结论。HTTP/Bolt执行时显式传入同一不可变预算，不修改静态默认值。更多传输、诊断及元数据边界见[资源预算说明](resource-budgets.md)。
