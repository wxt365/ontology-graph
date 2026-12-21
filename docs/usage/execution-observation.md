# 执行观测与活跃查询诊断

更新日期：2026-12-15。适用于 REST/Bolt 共用的 Cypher 执行服务及下述 Doris 元数据资源作用域，指标经现有 Prometheus 端点输出。指标标签仅使用有限枚举，不使用图名、用户、语句、请求编号或参数。

## 查询阶段与执行方式

保留原有 `ontograph_query_duration_seconds_*`、`ontograph_query_inflight`、`ontograph_query_rows_total`、`ontograph_query_truncated_total` 合同。执行方式有 `sql`、`frontier`、`shortest`、`reachability`、`similarity`、`cycle`。尚未确定执行方式的请求归入 `unknown`。按跳数和按权重的最短路径共用 `shortest`，在[单次摘要](query-execution-summary.md#加权路径模式)中按 reason 区分。

| 阶段 | 含义 |
|---|---|
| compile | Cypher 编译与执行方式选择 |
| acquire | 启用有界等待时统计编译前的共享额度准入，另统计编译后借用 Doris 连接。一次成功查询可记录两次 |
| execute | 单 SQL、Frontier 或同步图算法，包含 SQL 读取、图元素回填、内部组装及取消等待 |
| normalize | 最终服务结果的图身份隔离、日期规范化及负载检查 |
| release | 关闭或归还 JDBC 连接 |

阶段进入次数、耗时和当前活动量单独计数。阶段正常完成才记录 success，异常退出记录 error；查询总 outcome 仍区分 invalid、busy、cancelled、timeout 等原有状态。服务总耗时包含上述阶段及阶段间开销，阶段总和不等于网络端到端耗时。普通查询、发布/回滚和质量检查共享执行额度，但本批查询观测只包含 Cypher，不将管理或质量操作混入查询量。

2026-12-12起普通查询在compile前取得共享额度；额度已满且无法排队或等待超时时记录mode=unknown、outcome=busy，不启动compile阶段、不借连接或发送SQL。空/超长文本及预先取消也先于编译拒绝。运行作用域已从GraphService提取为包内DorisQueryExecution，指标名称和阶段合同保持不变，见[查询准入](query-admission.md)。

| Prometheus 指标 | 标签及含义 |
|---|---|
| `ontograph_query_execution_duration_seconds_count/sum/max/bucket` | mode、outcome；按方式划分的服务总耗时，直方图支持跨实例分位数 |
| `ontograph_query_stage_duration_seconds_count/sum/max` | stage、outcome；各阶段次数与耗时，outcome 仅 success/error |
| `ontograph_query_stage_active` | stage；该阶段当前活动请求数 |
| `ontograph_query_work_total` | kind；已发生的 seeds/states/layers/neighbors/candidates 工作量，失败请求也保留部分工作量 |
| `ontograph_query_frontier_peak_count/sum/max` | mode；每个请求最大前沿宽度，SQL 和 unknown 通常为 0 |

执行方式直方图的预期范围为 1 毫秒到 60 秒，超出范围仍进入总数及 `+Inf` 桶；这不是新增查询时限。分位数需由 Prometheus 对实际采集窗口计算，低请求量或空窗口不能据此给出稳定 P99 承诺。

例如查询成功请求的 P95，按 mode 区分：

```promql
histogram_quantile(0.95,
  sum by (le, mode) (
    rate(ontograph_query_execution_duration_seconds_bucket{outcome="success"}[5m])
  )
)
```

Frontier 的 seeds 是实际读取的起点数，states 是生成的路径状态数，layers 是各段累计扩展层次，neighbors 是交给当前层处理的邻接记录数（包含请求内重用），candidates 是交给最终 Doris 过滤前的完整组合候选数。BFS 的 seeds 为搜索起点，states 为接受的已访问顶点，candidates 为找到的最短路径（0 或 1）。它们不能互换为业务顶点数或完整路径数。Frontier 前沿按路径状态计数，BFS 按顶点计数；SQL 邻接批次返回的平行边或分组记录沿用各执行器语义。

## 发布与质量检查的 Doris 资源观测

`DorisMetadataExecution` 单独记录下列操作，不增加 Cypher 查询量，也不进入 `/actuator/graphqueries`。仍使用共用并发额度和原 Doris 连接池。

| operation | 覆盖范围 |
|---|---|
| publish、publish_model、rollback | 进入 Doris 作用域后的映射发布、完整模型发布、回滚回调及连接关闭 |
| prepare_publication | 工作台正式提交前的 Doris 预校验；返回的 commit 回调在此作用域外执行 |
| draft_inspect、draft_quality、quality_check | 草稿物理映射诊断、草稿质量检查、已发布映射质量检查 |
| catalog_tables、catalog_columns、publication_review | 表列目录、发布影响分析中的模型及资产元数据检查 |

| Prometheus 指标 | 标签及含义 |
|---|---|
| `ontograph_metadata_active` | operation；尚未退出资源作用域的调用数 |
| `ontograph_metadata_duration_seconds_count/sum/max` | operation、outcome；资源作用域的次数和耗时，包括准入拒绝及异常退出 |
| `ontograph_metadata_stage_active` | operation、stage；当前等待执行额度、借连接、执行回调或归还连接的调用数 |
| `ontograph_metadata_stage_duration_seconds_count/sum/max` | operation、stage、outcome；各阶段次数与耗时，阶段 outcome 仅 success/error |

阶段为 admission（认领共享执行额度，含有界排队）、acquire（借连接）、execute（执行原回调）、release（关闭/归还连接）。额度不足记总 outcome=busy，admission为error，不进入 acquire，也不归还未取得的额度；借连接失败不制造 execute/release 记录。执行成功但关闭失败不计总 success。执行与关闭同时失败时保留原异常及关闭抑制异常，两个阶段均记录 error。总 outcome 沿用查询的有限分类，但两组计数独立。

success 仅说明资源作用域正常返回。质量检查返回 `complete=false` 或 `valid=false`，以及草稿诊断返回校验问题，仍可能正常返回；业务结论必须读取原报告。结构预检、版本前置检查、幂等回读及无需访问 Doris 的空检查，不进入这些指标；prepare_publication 成功不能作为发布提交成功的证据。查询资产单独校验仍走原有“编译后借连接”的取消作用域，本批未纳入。

异常退出输出固定操作类型、outcome、首个失败阶段、直接 SQLException 的五位字母数字 SQLState 和整数错误码；异常原文、堆栈、SQL、表名、图名和参数不输出。关闭同时失败另标 `releaseFailed=true`。每条慢/失败日志还带独立`operationId`及本次`stageMs`，区分额度等待、连接池、回调和归还的耗时；标识只进日志，不作为Prometheus标签。`wallElapsedMs`为该作用域墙钟差值，`clockGapMs`为墙钟与单调时钟耗时差；差值本身不能证明是休眠、校时或GC，需关联现场。阶段未进入时不会伪造该阶段记录。busy、invalid、cancelled 默认不打印失败警告，关闭失败仍打印。慢操作复用 `graph.slow-query-threshold-ms`，0 关闭慢日志，错误日志保留。阶段 gauge 可在调用尚未结束时采集，例如：

```promql
sum by (operation, stage) (ontograph_metadata_stage_active)
```

这些是按操作聚合的弱一致观测，没有单请求标识、逐表/逐语句阶段或已完成操作历史，也不覆盖工作台文件读写、正式提交和认证等待。execute 内可能包含本地校验与持久化，不能把该阶段全部耗时归因于 Doris。指标不能替代在途线程栈或 Doris 查询核验，不据此关闭 VAL-002/VAL-003。

## JDBC 与取消

普通查询与图探索发生直接SQL异常时，额外记录`requestId`、`outcome`、`sqlState`、`vendorCode`和异常类型，可与慢查询及活跃摘要关联；快速502也会记录。SQLState只接受五位字母数字，空值和非标准值记为unknown。预期取消不打印该失败警告，0慢日志阈值不关闭错误分类日志。不输出SQL、参数、连接地址、异常消息、异常栈或抑制异常内容，原异常和资源释放语义保持不变。日志只能用于分类和关联，不能单独证明Doris已经停止原查询。


| Prometheus 指标 | 含义 |
|---|---|
| `ontograph_doris_jdbc_duration_seconds_count/sum/max` | `stage=borrow` 记录在线查询成功获取连接的耗时，成功语句按 `first`（开始执行至首次 next 返回，含空结果）与 `drain`（此后到读完，含行组装及预算检查）分段。均为已有计时的子阶段，不重复相加 |
| `ontograph_doris_statement_duration_seconds_count/sum/max` | outcome=success/error；一个 JDBC 计划尝试，包含 prepare、绑定、执行、读取、取消等待和语句关闭 |
| `ontograph_doris_statements_active` | 当前仍在上述生命周期内的语句尝试 |
| `ontograph_doris_executions_total` | 实际调用 executeQuery 的次数；prepare/绑定失败不增加该计数，但不能据调用次数证明 Doris 已接收语句 |
| `ontograph_doris_rows_total` | JDBC 已读取的物理行数，包含内部种子、邻接、候选及属性回填。失败时也保留已读取部分 |
| `ontograph_doris_cancellations_requested_total` | 请求在观测有效期内首次收到取消信号；重复 RESET/关闭信号不重复计数 |
| `ontograph_doris_cancellations_attempts_total` | 实际调用 Statement.cancel 的次数，可能因注册/执行竞争窗口多于取消请求数 |
| `ontograph_doris_cancellations_active` | 已调度且尚未完成的取消任务数 |
| `ontograph_doris_cancellation_duration_seconds_count/sum/max` | outcome=success/error；取消任务的调度、调用及等待语句退出耗时 |

使用批量传输时，单个 JDBC 物理行可包含最多 256 对有符号整数邻接键，或最多 16 行顶点清单及计数。相同查询的首次执行和后续执行可能读取不同数量的物理行。核对完整性请使用实际返回行数、截断标志和预期结果，不能用 JDBC 行数推算逻辑结果数或 Doris 扫描量。

取消耗时和 SQL 耗时可以重叠，不能简单相加。取消任务没有抛异常不等于 Doris 已停止所有执行；服务器查询是否消失仍需独立核验。取消线程启动失败时也完成等待信号、保留取消失败原因，避免资源关闭永久等待未启动任务。归还连接前继续等待实际取消任务结束，防止迟到取消误伤后续借用。

## 活跃查询摘要

```sh
curl http://127.0.0.1:8081/actuator/graphqueries
```

该只读 Actuator 端点仅由独立回环运维上下文放行；端口、禁用规则及 Basic 边界沿用[HTTP 认证合同](http-authentication.md)。业务端口不提供该端点，端点路径别名也不能豁免对应业务路由的认证。它不支持终止查询、读取原始 SQL 或修改查询预算。

响应包含 total、tracked、truncated 和 queries。每项摘要包含 requestId、schemaVersion、SHA-256 指纹、mode、当前 stage、服务及当前阶段耗时、cancelled、jdbcActive、sqlAttempts、sqlExecutions、sqlRows、frontierPeak、work 和已完成阶段的 stageMs。stage 为 service 时表示当前位于测量阶段之间。当前阶段尚未结束的耗时由 stageElapsedMs 表示，不提前加入已完成阶段的 stageMs。

最多跟踪 128 个活跃摘要；超出的请求仍记录所有聚合指标，truncated=true 表示不能把摘要列表当作完整请求集合。读取为弱一致快照，total、各项阶段和计数可能在并发完成时轻微不同步。完成或失败后从该运维列表移除，不保留历史语句。携带HTTP执行标识的请求另按账本期限保留[单次执行摘要](query-execution-summary.md)，通过认证业务接口读取，不将原文/参数/结果加入运维列表。

同一内部 requestId 在摘要和该请求的慢查询日志中保持一致。慢日志额外记录 mode、SQL 尝试/调用/读取行数、前沿峰值、工作量及 stageMs，继续只输出语句指纹。当前未将 requestId 加入 REST 响应或 Bolt summary，也未接入分布式 tracing；它不是跨代理/HTTP 接入层的完整链路追踪。

查询摘要不包含 Cypher、SQL、参数、图名、Doris 地址、账号、结果值或线程栈。认证、请求体读取、映射读取之前的等待不在 GraphService 查询观测范围内；HTTP 等待超时且摘要为空不能自动归因于 Doris。此前偶发超时 [VAL-001](../project/known-issues.md#val-001组合路径偶发http客户端超时) 仍待定位，新增摘要只是后续取证入口。

## Bolt 资源生命周期

| Prometheus 指标 | 含义 |
|---|---|
| `ontograph_bolt_connections_active` | 已取得连接额度且尚未关闭的连接，包含未认证连接 |
| `ontograph_bolt_connections_unauthenticated` | 上述连接中尚未完成认证的数量 |
| `ontograph_bolt_connections_admitted_total` / `rejected_total` | 取得连接额度的累计数量 / 因连接额度已满而拒绝的数量 |
| `ontograph_bolt_results_reserved` | 已取得结果额度的 RUN，包含执行、编码和等待拉取 |
| `ontograph_bolt_results_buffered` | 已完成编码且尚未关闭的结果对象数，空结果也可能短暂占用对象 |
| `ontograph_bolt_rows_buffered` | 尚未交给订阅回调的记录数，不代表客户端尚未收到的网络字节 |
| `ontograph_bolt_results_rejected_total` | 因结果额度满而拒绝的 RUN 数量 |

结果编码失败、PULL 消费、DISCARD、RESET、断连和停机均沿用原有关闭与额度释放合同。资源租约使重复关闭不重复释放或产生负数；连接监听器注册失败也归还已获取额度。并发读取的多个 gauge 不是同一原子快照。

服务执行结束后，Bolt 仍可能持有待拉取结果，因此 query_inflight=0 而 results_buffered>0 是正常状态。连接数、结果数和行数不等于 JVM 堆内存或 Netty 缓冲区实际字节数；官方网络节流及写入期限仍独立生效。

## 验证与边界

`DorisMetadataExecutionTest` 使用可控时钟和 JDBC 替身验证各阶段、原异常/抑制异常、借连接超时、关闭失败、取消及额度回收；`MetadataMetricsTest` 验证慢日志阈值、脱敏、重复关闭及真实 Prometheus 注册表导出。这里只验证资源作用域和指标合同，不代表真实 Doris 故障或生产稳定性验收。

`ExecutionObservationTest` 以可控时钟区分借连接、执行和关闭耗时，覆盖 prepare 与 close 失败、原异常/抑制异常保留、取消失败与重复信号、取消调度失败不挂起、摘要容量及上下文并发复用拒绝。`QueryMetricsTest` 检查稳定内部请求编号、慢日志阶段耗时、指纹及有限标签。

`BoltMetricsTest` 检查认证/关闭幂等、部分消费和丢弃，以及消费与关闭竞争；真实驱动用例检查编码失败、结果额度拒绝、DISCARD 与停机后的计数归零。

`ExecutionObservationDorisTest` 验证实际扫描执行中的阶段摘要、Doris 进程列表与取消后的消失、连接重用、三种执行方式及遍历工作量、直方图采集、待消费 Bolt 结果与服务执行的区别。认证用例验证独立端口及别名边界。该集成用例不能代替持续负载、FE重启或故障切换；持续负载的实际产物与判定另见[验收方案](../testing/sustained-load-acceptance.md)。未部署Prometheus/Grafana服务或告警系统。


查询摘要的`sqlExecutions`只计组件调用`executeQuery`，不包含驱动自动发送的协议控制SQL。Connector/J流式结果默认可能每次设置并恢复`net_write_timeout`；Doris连接默认将`netTimeoutForStreamingResults`设为0，避免这些额外往返并沿用Doris会话自身的写超时。可通过`GRAPH_DORIS_STREAMING_NET_TIMEOUT_SECONDS`显式设置驱动临时覆盖的正秒数。JDBC查询期限、取消和socket读取期限继续独立生效；这不等同于关闭Doris网络写超时。
