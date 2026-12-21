# 后端包结构与职责

2026-12-12。依据[设计文档第八节](ontology_graph_bridge.md#八-建议的项目目录结构java--spring-boot-示例)整理当前后端。根包 `org.ontograph` 仅保留 Spring Boot 启动类 `GraphServer`，所有子包继续由同一入口扫描。

| 包 | 职责与主要类 |
|---|---|
| `api`、`api.vo` | REST 路由、请求校验、响应与错误映射；不在 Controller 中生成业务 SQL |
| `api.execution` | `HttpExecutions`，HTTP 执行标识、状态保留、取消与摘要回读 |
| `security` | HTTP 认证、静态资源放行及独立运维边界 |
| `bolt` | 官方 Neo4j Bolt 协议模块与 Doris 查询服务之间的适配 |
| `metadata` | `Schema`、`MappingStore`、`SchemaPublication`、`MetadataFailure`、`DorisCatalog`；映射、历史、提交与源端目录 |
| `metadata.storage` | 元数据库独立连接池、图事务/文档、成员/执行归属、文件写入闸门、持久冻结、迁移包和离线维护命令 |
| `cluster` | 启动代次、租约准入、认证后单跳定向、分通道代理额度、排空与截止关闭 |
| `analysis` | `AnalysisJobs`、`AnalysisStore`、`AnalysisRun`、`WccLoader`、`WccSql`、`WccEngine`及独立预算/连接池；后台作业、持久页和完整有界投影WCC，区别于在线Frontier与局部分析 |
| `model` | `GraphValue`、`GraphKey`；图元素快照与原生复合身份，不依赖 JDBC 查询执行 |
| `parser` | `Cypher.g4` 生成类与 `CypherSyntax`；语法、参数名提取及文本/词法单元/嵌套护栏 |
| `planner` | `Compiler`协调入口、绑定及策略；包内`ProjectionPlanner`编译投影/聚合/排序/分页、`FrontierPlanner`构建分段/种子、`QueryPredicates`编译谓词并计量参数、`MatchPattern`保存模式位置；`DorisQuerySql`装配最终SQL、`ShortestPathPlanner`构建BFS、`ListPredicatePlanner`构建量词、`QueryParameters`解析值、`QueryBindings`管理绑定/依赖、`DorisScanSql`生成扫描/联接表达式 |
| `executor` | `QueryCancellation`；查询级取消、语句注册、资源关闭和观测上下文传递 |
| `executor.sql` | `Query`、`KeySql`、`TraversalSql`、`GraphElements`、`ResultShape`、`LocalGraphSql`；JDBC 执行、Doris 键/邻接 SQL、结果装配与属性回填 |
| `executor.analysis` | `LocalAnalysisLimits`、`AnalysisScope`、`DependencyAnalysis`；局部分析预算、共同总期限及冻结投影的非递归判环/稳定拓扑 |
| `executor.frontier` | `VariablePath` 协调逐层遍历，`PathCandidateSql` 生成最终候选 SQL 并检查绑定值和单元格预算，`PathBackfill` 回填路径。各步骤共享一次请求的取消信号与期限。`ShortestPath` 负责按跳数 BFS |
| `service` | `GraphService`管理映射与工作台校验；包内`DorisQueryExecution`承担查询/探索运行作用域，共用原连接池与额度 |
| `quality` | `DataQuality`；显式数据质量计划、检查与完整性报告 |
| `exploration` | `ElementLookup`、`NeighborExpansion`、`PathExploration`；画布身份、邻居游标及两点路径 |
| `workbench` | `WorkbenchService`公开门面；包内`QueryAssetService`、`DashboardService`、`ModelPublicationService`、`DraftReviewService`分别管理查询资产、看板、发布历史及草稿检查；WorkbenchStore保留存储合同 |
| `observability` | 查询指标、阶段观察、单次摘要、运维端点及 Doris 健康检查 |

工作台检查和探索通过 `GraphService` 使用公共并发额度与Doris连接池。查询编译、取消、阶段观测、连接释放及结果归一化由查询作用域协调，详见[查询准入](../usage/query-admission.md)及[图服务结构](graph-service-structure.md)。

工作台的查询资产、看板、发布和草稿检查共用存储协调器，职责见[工作台服务](workbench-services.md)。编译状态属于单次编译，字段登记、语义绑定及执行策略见[编译器职责](compiler-structure.md)；FILE/JDBC端口及编解码见[元数据存储职责](metadata-storage-structure.md)。

## 跨包调用与执行合同

工作台的登录初始化与目录路由位于 `WorkbenchController`。查询资产、草稿、默认看板和发布分别由 `QueryAssetController`、`DraftController`、`DefaultDashboardController`、`PublicationController` 处理。`WorkbenchRequests` 统一检查写请求大小、JSON 和字段，分页入口共用同一套 limit 校验。

REST 和 Bolt 查询入口将调用主体、语句、参数和取消上下文交给 `GraphService`。服务根据前四个词法单元识别 WCC 管理过程，完整语法由选中的入口校验。在线查询取得执行额度后构造语法树。WCC 管理过程使用独立作业资源，在线额度耗尽时仍可查状态和取消。

模块间使用明确导入及必要的公开类型、构造器和方法。存储内部字段、锁、JDBC 状态和遍历请求状态保持封装；原来同包才能调用的存储写入替身、取消调度替身及账本测试时钟构造器继续保持包级访问。跨包测试通过 `src/test` 中的夹具复用这些能力，夹具不进入运行包。

`Compiler.Execution` 保留密封根，直接子类为单 SQL 的 `Plan` 与遍历契约 `TraversalExecution`。Java 未命名模块的密封类型不能直接许可其他包的实现，因此 Frontier/BFS 实现通过 `non-sealed TraversalExecution` 跨包接入，并由执行契约调用 `execute`。SQL 与遍历仍使用原 JDBC、取消和预算逻辑。

配置属性前缀、Spring Bean 名称、HTTP/Bolt 协议、请求/响应字段、映射与工作台持久化格式沿用原合同。类的 Java 限定名发生变化，直接引用旧 Java 类的源码需更新导入；当前项目没有承诺旧 Java 二进制 API 兼容。命令行默认类已在 Maven 更新为 `org.ontograph.executor.sql.Query`，`org.ontograph.GraphServer` 启动入口保持原名。

ANTLR 源文件位于 `src/main/antlr4/org/ontograph/parser/Cypher.g4`，生成到 `org.ontograph.parser`；切换包结构后需使用 `clean` 清除旧生成类和旧 class。测试按主要被测类所在包组织，端到端跨协议测试保留在根测试包；Surefire 原来以简单类名执行的命令仍可使用。

早期建议中的 `reasoning`、`cache` 尚无对应功能，不建立空包或占位实现；当前也不加入本体和多租户代码。
