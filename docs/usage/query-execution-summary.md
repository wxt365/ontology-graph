# 单次查询执行摘要

更新日期：2026-12-19。实现[查询加速设计](../architecture/query-acceleration.md)中的单次执行摘要。SQL、Frontier和BFS的选择规则不变，没有启用跨请求缓存。

## 接口与归属

先按[执行标识合同](http-executions.md)预留并执行，再读取：

```http
GET /workbench/api/graphs/{graph}/executions/{id}/summary
X-Ontograph-Execution-Instance: {原预留返回的instanceId}
Authorization: Basic ...
```

返回`{execution,query}`。execution为同一次账本状态，query为摘要；读取不重新编译、不借Doris连接，也不重跑查询。图、UUID、认证主体及实例边界与执行账本一致，跨图或主体返回404，实例头不匹配返回409。没有增加多账号或多租户。

摘要与原记录共用容量和保留期：默认最多1024条记录、终态保留120秒。正在运行的记录不因TTL被驱逐，过期、实例退出或重启后不可恢复。404只表示不能确认原摘要，不表示没有执行或已取消。

尚未认领的预留、执行前取消及预留过期没有query摘要。认领后、进入查询服务前失败，返回mode=unknown、reason=NOT_SELECTED及已采集的前置工作量，schemaVersion=0表示此阶段未采集到实际执行版本。编译失败保留实际映射版本，模式仍未选定。请求解码/认证等发生在认领之前的拒绝不造出查询执行记录。

## 字段与口径

| 字段 | 含义 |
|---|---|
| schemaVersion | 查询服务实际采用的映射版本；0为尚未采集 |
| mode / reason | sql/frontier/shortest/reachability/similarity/cycle/unknown及实际计划选择理由，`shortest` 按跳数查询显示为 BFS，`reason=WEIGHTED_DIJKSTRA` 时显示为 Dijkstra |
| outcome | 查询执行服务的成功、失败等状态，与HTTP结果送达和取消账本分别解释 |
| stage / stageMs | 当前阶段及各阶段累计毫秒；活跃阶段包含截至读取时的已耗时间 |
| elapsedMs | 受控执行累计时间，包含认领后的前置工作及查询服务时间，不含认证、请求解码和响应网络传输 |
| backfillMs | 实际属性回填SQL与读取的累计时间，是execute的子项，不再加到总时间；未记录到回填时为null |
| sqlAttempts | 实际JDBC计划尝试数，包含prepare/绑定失败的尝试 |
| sqlExecutions | 实际调用executeQuery的次数，不证明Doris已接收或成功完成 |
| jdbcRows | 已读取的 JDBC 物理行数，包括前置元数据、种子、邻接、候选和回填。失败也保留已读取部分。[批量传输](execution-observation.md#jdbc-与取消)时一行可包含多条逻辑记录 |
| work | 既有种子/状态/层次/完整候选等工作量，另含实际邻接JDBC记录与SQL调用累计量 |
| layers / omittedLayers | 按执行顺序保留前N层明细，默认128，可通过graph.diagnostics.max-detail-layers调整；超过时明确省略数量，累计工作量仍保留 |
| failure | 安全错误类别、失败阶段、失败层序号，以及由本地预算检查直接提供的结构化限制 |
| returnedRows / resultTruncated | 仅查询服务成功生成结果时提供；不证明HTTP结果送达，取消确认继续看execution.state |
| dorisScannedRows / profiledStatements / profileStatus | 本版扫描量为null、已关联Profile语句数为0、状态NOT_COLLECTED，不用JDBC行数填成扫描量 |
| requestId | 查询服务生成的诊断UUID，用于关联源端审计；不是HTTP预留UUID、Doris QueryId或认证凭据；服务尚未开始时为null |
| statements / omittedStatements | 已结束的逐条JDBC尝试及超出保留上限的数量；普通未开启摘要的查询不保留此明细 |

执行方式理由区分：固定关系段合计不超过3段、身份键锚定的4～8跳单链、变长段、深固定模式、列表量词、按跳数或权重求最短路径、多起点影响范围、相似度、判环，以及身份探索的直接读取/BFS。来自实际编译计划，不从Cypher字符串猜测。列表量词可以使固定模式使用Frontier，不能一概描述为固定短链SQL。

前置检查preparation记录执行认领之后、查询服务开始之前的工作，可能包括映射或查询资产依赖检查。compile为编译，acquire包含启用等待时的查询准入及借连接，execute为实际执行及内部处理，normalize为结果归一化，release为关闭/归还连接。阶段间开销、毫秒取整和活跃弱一致读取会使分项之和与总耗时略有不同。回填只计实际发出的属性回填SQL及读取，不包含源端Profile中的某个算子耗时。

## 逐层工作量与预算失败

层序号sequence从1开始，关系段segment从0开始，段内depth从1开始。普通Frontier的inputVertices先按身份域和完整原生键去重，保留不同路径状态用于后续匹配；邻接返回量标为EDGE_RECORDS，包含平行边。BFS按已访问顶点去重，读取的是既有分组邻接SQL的BFS_GROUPED_RECORDS，两者不能混作相同业务边计数。

每层记录实际邻接SQL调用批次、已读取记录及正常结束状态。BFS找到目标时标记targetFound，说明该层提前结束，不表示扫描完所有起点/类型/方向。语句读取中失败时，已读取部分仍计入该层；不是仅在整批成功后增加计数。

work.neighbors表示已交给执行器处理的完整邻接记录数，普通Frontier包含请求内缓存重用；work.adjacency_jdbc_rows及work.adjacency_sql_calls补充实际读取/调用的累计值，包含未完成批次及明细被省略的层。work.states对普通遍历是路径状态，对BFS是接受的访问顶点，不是同一业务计数。

失败保留截至退出时的工作量。结构化限制来自本地遍历、结果字节/深度或期限检查，不解析或复制异常文本。未明确采集的触发值使用null。Doris/JDBC自身返回的超时不推测为命中了某个本地配置值，也不复制源端错误原文、SQL或参数。层明细已经超出配置上限时，失败层序号和实际邻接累计值仍保留。

结果字节限制的`maximum`取自本次实例配置，`observed`为检查发生时的估算值，单位为字节；响应错误信息同样包含这两个数值。普通SQL的JDBC执行期限可配置，驱动自身超时仍不猜测结构化触发值。配置及范围见[查询执行预算](query-result-limits.md)。

## 逐条SQL与源端关联

`statements`按尝试序号提供`sequence`、所属层`layer`（种子/层外为null）、`elapsedMs`、`jdbcRows`、传给JDBC的`timeoutSeconds`、是否注入源端关联注释的`sourceCorrelated`、是否已调用executeQuery的`executed`、`success`及脱敏`failureCode`。耗时覆盖prepare、绑定、执行、读取和资源关闭，是execute阶段的子项，不与总耗时重复累加；`jdbcRows`不等于源端扫描行数。仅已结束的尝试进入明细，活跃语句仍通过已有活跃摘要观察。未由通用SQL执行入口采集期限时为0，未采集错误分类时为null；不把它解释成关闭超时或无错误。

明细默认最多128条，由`graph.diagnostics.max-detail-statements`（`GRAPH_DIAGNOSTICS_MAX_DETAIL_STATEMENTS`）配置，0仅关闭逐条保留，不改变累计数、业务预算或SQL关联注释。终态摘要冻结，后续读取不再访问Doris。前置元数据在进入查询服务前只有累计数，不能据`statements`假定覆盖全部前置SQL；省略数单独报告。

源端关联开关`graph.diagnostics.sql-correlation-enabled`（`GRAPH_DIAGNOSTICS_SQL_CORRELATION_ENABLED`）默认false，包含工作台执行摘要的常规SQL也保持原样。仅在显式开启该配置并已启用执行摘要时，通用SQL入口发出的语句带`/*ontograph:{requestId}:{sequence}*/`注释，不含图、表列、参数或业务值；未开启摘要的SQL保持原样。注释只用于从既有Doris审计定位实际QueryId，不额外发送`last_query_id()`或Profile请求，不自动增加重试。摘要本身不包含SQL或Doris异常正文，也不声称已采集Profile。源端审计缺失或注释未被保留时关联状态仍未知，不能用相近时间或SQL次数猜测。注释可能影响源端缓存键，诊断请求不与普通容量样本混合。

## 页面与读取一致性

Query UI可从本次执行状态打开摘要，成功、失败和取消后的执行都可回读原UUID。保存查询、看板、邻居及路径沿用同一执行状态组件，也可显式读取。收起和重读只作用于摘要，不发起新的业务查询。

摘要显示读取时间及读取时的账本状态。状态随后变化时提示重读；404/网络失败保留旧摘要并明确标为对照，不将未采集项填0，也不改变取消状态。启动新执行或切换图时清除旧摘要，原摘要的迟到响应不能绑定到新结果。运行中是弱一致观察；终态已冻结，重复读取不继续累计时间或工作量。

状态与执行器结果有时间边界：执行器可能已经成功生成结果，但取消在账本转为终态前到达，此时摘要可保留执行器成功的工作量，HTTP流程按原取消状态处理。界面不能据摘要outcome=success将CANCELLED或CANCEL_UNCONFIRMED改成结果已送达。

## 资源与验证

摘要不保存语句、参数、表列名、元素身份、业务值或数据库异常原文。每条记录默认最多128条层明细，`graph.diagnostics.max-detail-layers`（环境变量`GRAPH_DIAGNOSTICS_MAX_DETAIL_LAYERS`）可调整，0表示不保留逐层记录，仍累计工作量并报告omittedLayers；修改后重启生效。配置更高账本容量时需同时估算诊断内存；明细数量上限不是Doris工作量上限。不带执行标识的REST与Bolt仍记录原聚合指标，不保留本接口的历史摘要。指标标签继续使用有限枚举，没有图名、用户、执行ID或参数标签。

```sh
mvn -Dtest=QuerySummaryTest,QuerySummaryDorisTest,ExecutionObservationTest,QueryMetricsTest,HttpExecutionsTest,HttpExecutionsDorisTest,QueryTest,QueryCancellationTest,VariablePathTest,ShortestPathTest test
cd frontend
npm test
npm run test:query-summary
npm run test:http-cancel
npm run test:e2e
```

真实Doris用例沿用随机库与既有服务环境，验证固定两跳计数、变长路径、一条最短路径、层预算失败、回填、身份隔离、重复只读及取消生命周期。浏览器验证执行理由/逐层口径、失败摘要、过期保留、原状态不改写及迟到响应隔离。持续负载、FE演练、Profile关联、可选缓存收益和跨主机协调需按各自方案另行验证。

多起点影响范围的摘要模式为`reachability`，固定理由为`MULTI_SOURCE_REACHABILITY`。种子数是去重并完成校验后的身份数，候选数是各层合并后的新身份数；单层邻接记录累计跨全部关系、方向与批次，不能解读为Doris扫描行数。查询超限后不返回成功前缀，失败摘要仍保留已经观察到的工作。

`reachability`各层沿用`BFS_GROUPED_RECORDS`标记，但记录口径为每次SQL去重后的不同源/目标键对，不使用两点最短路径的按目标选单前驱聚合；页面显示“不同源/目标键对”。一层只有完整读完全部关系、方向和批次后才标记完成，不标记提前找到终点。

同标签整数键的双向合并读取中，一条物理键对可以贡献两个方向，邻接工作量与 JDBC 行数可能不同。深层单向查询若使用[请求内预取](../architecture/multi-source-reachability.md#doris读取策略)，投影计入总 SQL 和 JDBC 行数，后续层可在内存中展开。

## 加权路径模式

[非负权最短路径](weighted-shortest-path.md)使用 `shortest` 模式和 `WEIGHTED_DIJKSTRA` 理由。查看 Prometheus 的 `ontograph_weighted_duration_seconds_*` 时按 `stage` 区分加载 `load`、校验及摘要 `validate`、搜索 `search` 和回溯 `recover`。搜索时间已扣除回溯。这些计时属于执行阶段，不再加到查询总耗时。指标按实例累计，不提供单次请求的分段明细。

## 局部分析模式

共同邻居/Jaccard使用`similarity`模式和`BOUNDED_JACCARD`固定理由；诱导子图判环使用`cycle`模式和`INDUCED_DEPENDENCY_CYCLE`理由。seeds是已校验的不同端点，Jaccard的candidates是尝试的节点对、neighbors是各对左右侧的累计邻居观察量；判环的neighbors是尝试纳入的诱导边。没有Frontier层明细，JDBC行数主要是身份或聚合结果，不代表Doris扫描量。数量、字节或期限超限时整条失败，摘要保留具体限制。详见[局部分析预算](local-graph-analysis.md#资源与一致性)。
