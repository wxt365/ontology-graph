# 运行配置与元数据边界

本文集中说明连接、线程、查询并发、传输及持久文档的资源边界。部署配置及环境变量见[application.yml](../../src/main/resources/application.yml)；配置允许的范围不代表已经验证的容量，也不限制Doris源表规模。

## 连接线程与查询并发

以下配置作用于单个服务实例，修改后重启生效；多实例之间不共用这些额度。表中的范围来自当前配置校验，并非推荐部署规模。

| 项目 | 配置项 | 环境变量 | 默认值 | 范围 |
| --- | --- | --- | ---: | --- |
| Bolt最大连接数 | `graph.bolt.max-connections` | `GRAPH_BOLT_MAX_CONNECTIONS` | 32 | 1～1024 |
| Bolt工作线程数 | `graph.bolt.worker-threads` | `GRAPH_BOLT_WORKER_THREADS` | 8 | 1～256 |
| 查询执行额度 | `graph.max-concurrent-queries` | `GRAPH_MAX_CONCURRENT_QUERIES` | 8 | 1～1024 |
| 查询等待位置 | `graph.query-admission.max-queued` | `GRAPH_QUERY_MAX_QUEUED` | 8 | 0～1024 |
| 查询准入等待期限 | `graph.query-admission.wait-timeout-ms` | `GRAPH_QUERY_QUEUE_WAIT_MS` | 50毫秒 | 0～1000毫秒 |
| Bolt结果额度 | `graph.bolt.max-buffered-results` | `GRAPH_BOLT_MAX_BUFFERED_RESULTS` | 8 | 1～1024 |

**Bolt最大连接数**限制同时驻留的TCP连接，包括空闲和未认证连接。一个连接不持续独占一个工作线程；驱动也可能维护多条连接，因此连接数不等于用户数或驱动对象数。

**Bolt工作线程数**限制处理Bolt任务的工作线程，包括握手、RUN、PULL等，仅作用于Bolt。当前采用同步执行：Bolt查询在编译、借连接和执行期间占用工作线程；REST使用HTTP请求线程。官方Bolt工作池不设置等待队列，线程无法分配时返回`Neo.TransientError.Request.NoThreadsAvailable`并关闭对应连接。

**查询执行额度**是跨协议共享的并发许可，不创建额外线程池。REST、Bolt及共用执行资源的发布、校验、目录和质量检查等操作使用同一额度。普通查询从编译、借Doris连接、执行、结果归一化直到归还连接，持续占用一个额度；变长路径内多条SQL共用这次额度。Bolt查询通常同时占用一个工作线程和一个查询额度；查询结束后，客户端继续拉取结果不再占查询执行额度。

**查询等待位置**用于执行额度满时排队等候，不增加执行容量。默认最多8个请求各等待50毫秒，有额度释放即可继续；等待位置已满或期限到达则返回繁忙，组件不自动重试。等待期间不解析Cypher或借Doris连接，但仍占用请求线程等资源。排队数或等待期限任一为0即关闭等待。此队列位于业务准入阶段，不能替Bolt工作线程池排队；Bolt请求可能在取得业务额度前就被协议层拒绝。

**Bolt结果额度**限制已取得结果位置的RUN，包括正在执行、编码以及等待客户端消费的结果。查询已结束而结果尚未消费完时，仍占结果额度；它与查询执行额度、每查询行数/字节预算分别生效。未认证握手不占结果额度。完整协议限制见[Bolt配置](service-reference.md#bolt-配置)。

### Doris连接池

REST和Bolt访问Doris共用HikariCP。以下参数同样修改后重启生效；此处的数据源池与[共享元数据库连接池](shared-metadata.md)分别配置。

| 项目 | 配置项 | 环境变量 | 默认值 |
| --- | --- | --- | ---: |
| 业务池最大JDBC连接数 | `spring.datasource.hikari.maximum-pool-size` | `GRAPH_DORIS_POOL_MAX_SIZE` | 8 |
| 最小空闲连接数 | `spring.datasource.hikari.minimum-idle` | `GRAPH_DORIS_POOL_MIN_IDLE` | 1 |
| 等待借连接的期限 | `spring.datasource.hikari.connection-timeout` | `GRAPH_DORIS_POOL_CONNECTION_TIMEOUT_MS` | 3000毫秒 |

健康检查使用独立的`ontograph-doris-health`池，固定最多1个连接，仅供启动、集群心跳及运维健康探针使用。它复用业务池的端点、账号、驱动属性、网络与借用超时，身份校验SQL仍为5秒；业务查询不能使用此池。3D另有独立的分析作业池，默认最多1个连接；当前每实例常规池合计最多8个业务＋1个健康＋1个作业，共10个连接，另须计算驱动取消等临时连接及元数据库连接。`GRAPH_DORIS_POOL_MAX_SIZE`不包含健康和作业连接。各池分别提供带pool标签的Hikari指标，关闭实例时分别释放。

连接池限制实际数据库连接，查询执行额度还覆盖编译及结果整理，因此二者职责不同。查询额度大于连接池时，部分已准入请求可能等待JDBC连接。50毫秒准入等待、3000毫秒借连接等待、SQL执行期限及JDBC网络期限分别计算，不能相互替代；SQL及结果预算见[查询结果与SQL执行预算](query-result-limits.md)，网络期限见[服务接入](service-reference.md#连接池与并发)。

### 默认组合与调整

默认使用32个Bolt连接、8个Bolt工作线程、8个共享查询额度、8个等待位置及8个Doris业务连接，另有1个健康连接和默认至多1个独立后台分析连接。这是当前控制资源占用的初始组合，不是由公式推导的最优值，也不是已经验证的最大容量。等待位置设为8，是为8个执行额度提供一倍的短时缓冲；50毫秒用于短时间交接额度，无法吸收长期过载。

例如已有5个REST查询和3个Bolt查询占用全部8个执行额度，新查询只能在有界等待后取得额度，或收到繁忙拒绝。即使Bolt工作线程尚有空闲，也不能绕过共享额度。执行8个、等待8个只描述业务准入状态，不能理解为系统最多只能建立16条连接。

调整前先确认瓶颈：连接已满需结合驱动池与空闲连接检查；协议工作线程繁忙需检查Bolt任务占用；查询额度繁忙需比较执行耗时、成功吞吐及Doris负载。短时突发可评估适当增加等待位置，持续过载时加长队列主要增加等待，不能直接提高吞吐。增加线程、执行额度、结果额度或JDBC连接数时，应同时核对CPU、结果内存、Doris承载能力及尾延迟；单独增大连接数不会自动增加执行能力，也不要求这些参数始终相等。

以下为当前默认组合的配置示例，可在外部Spring配置文件中覆盖；使用环境变量时按上表设置，无须修改JAR内文件：

```yaml
graph:
    max-concurrent-queries: 8
    query-admission:
        max-queued: 8
        wait-timeout-ms: 50
    bolt:
        max-connections: 32
        worker-threads: 8
        max-buffered-results: 8
spring:
    datasource:
        hikari:
            maximum-pool-size: 8
            minimum-idle: 1
            connection-timeout: 3000
```

准入顺序、错误语义及指标解释见[查询准入与执行作用域](query-admission.md)。测试客户端数是施加的负载，不是连接配置上限；当前已验证范围以[项目状态](../project/project-status.md)为准。

## 多起点影响范围预算

`CALL algo.reachability($options)`复用共享执行额度、Doris连接及查询结果字节预算，另有独立`graph.reachability`配置：

| 配置项 | 环境变量 | 默认值 | 范围 |
| --- | --- | ---: | --- |
| `max-sources` | `GRAPH_REACHABILITY_MAX_SOURCES` | 128 | 1～1000，且受公共列表上限约束 |
| `max-visited` | `GRAPH_REACHABILITY_MAX_VISITED` | 100000 | 1～1000000 |
| `max-neighbors` | `GRAPH_REACHABILITY_MAX_NEIGHBORS` | 100000 | 1～1000000，每层跨全部类型/方向/批次累计 |
| `batch-size` | `GRAPH_REACHABILITY_BATCH_SIZE` | 512 | 1～512 |
| `timeout-ms` | `GRAPH_REACHABILITY_TIMEOUT_MS` | 5000毫秒 | 100～60000毫秒 |

这些配置修改后重启生效，不修改两点最短路径的预算。起点数在去重前检查；最大跳数为请求范围。完整结果超过公共行数上限或任一算法/字节预算时整条失败，不以截断成功响应替代完整范围。期限从取得共享额度后开始，解析、元数据、起点、分层SQL、排序及输出共用，不为每层重置。计数和错误说明见[使用合同](multi-source-reachability.md)。

## 查询与传输预算

| 项目 | 默认值 | 调整入口 | 生效方式 |
|---|---|---|---|
| Frontier最终SQL总绑定值 | 32768 | `graph.query.max-final-parameters` / `GRAPH_QUERY_MAX_FINAL_PARAMETERS` | 服务重启 |
| Frontier候选及列表单元格 | 131072 | `graph.query.max-final-cells` / `GRAPH_QUERY_MAX_FINAL_CELLS` | 服务重启 |
| HTTP业务JSON请求体 | 1 MiB | `graph.http.request.max-body-bytes` / `GRAPH_HTTP_MAX_BODY_BYTES` | 服务重启 |
| 单次查询保留的层明细 | 128 | `graph.diagnostics.max-detail-layers` / `GRAPH_DIAGNOSTICS_MAX_DETAIL_LAYERS` | 服务重启 |
| 单次查询保留的SQL明细 | 128 | `graph.diagnostics.max-detail-statements` / `GRAPH_DIAGNOSTICS_MAX_DETAIL_STATEMENTS` | 服务重启 |
| 摘要SQL源端关联注释 | false | `graph.diagnostics.sql-correlation-enabled` / `GRAPH_DIAGNOSTICS_SQL_CORRELATION_ENABLED` | 服务重启 |
| 浏览器普通请求等待 | 75000毫秒 | `VITE_REQUEST_TIMEOUT_MS` | 重新打包前端 |
| 浏览器控制请求等待 | 10000毫秒 | `VITE_CONTROL_TIMEOUT_MS` | 重新打包前端 |

```yaml
graph:
    query:
        max-final-parameters: 32768
        max-final-cells: 131072
    http:
        request:
            max-body-bytes: 1MB
    diagnostics:
        max-detail-layers: 128
        max-detail-statements: 128
        sql-correlation-enabled: false
```

绑定值与单元格分别使用正整数，保留溢出探测空间。候选键、量词列表及原查询/量词参数共用绑定值预算，不能分别取得额外额度。单元格限制的是生成SQL的投影展开规模，包含NULL、字面量列和空关系的类型占位分支；空候选/空列表仍按该分支的投影列数计数，共享列表来源只登记一次。空聚合仍提交Doris以保留COUNT=0/null语义。计数使用long累计并在加法前检查剩余额度。查询结果字节数、路径数量和遍历总期限仍分别生效。

HTTP大小支持Spring DataSize的B/KB/MB等单位，范围1～2147483646字节，额外读取一字节检测超限；KB/MB均按1024进位。图、工作台、看板及探索接口使用同一读取器，集群业务转发使用相同配置。拒绝时返回413 BODY_TOO_LARGE，消息包含实际配置上限。执行预留等控制报文保留独立的4096字节合同；Bolt、代理响应和服务器其他协议限制不随本配置改变。

层明细配置接受0～2147483647；0不保留逐层记录，仍执行遍历、累计工作量、记录失败层序号和omittedLayers。此项与运维列表最多跟踪128个活跃查询是两个独立预算。调大层明细数量应结合账本容量及并发估算保留成本。

前端配置示例位于`frontend/.env.example`。可复制为本地Vite环境文件，或在`mvn package`/前端构建时导出对应环境变量。两个期限均接受1～3600000的整数毫秒；开发启动和构建阶段校验，非法值直接失败。浏览器等待超时不会自动取消、重试或重放服务端查询。调大服务端执行期限时还需核对JDBC socket和集群代理期限。

## 持久文档与迁移边界

持久文档及迁移边界集中在`org.ontograph.metadata.storage.MetadataSizeLimits`：

| 边界 | 数值 |
|---|---:|
| 映射文档 | 4 MiB |
| 工作台草稿/看板 | 1 MiB |
| 查询修订/模型修订 | 2 MiB |
| 工作台检查/发布报告、共享库单文档及批量正文 | 8 MiB |
| 发布影响清单聚合 | 16 MiB |
| 迁移文档数量 | 10000 |
| 迁移累计正文 | 256 MiB |
| 迁移清单 | 4 MiB |
| 迁移遍历条目（含目录及辅助文件） | 30000 |

以上限制按序列化后的UTF-8字节计量。编解码器的直接调用也会在JSON解析前检查大小；工作台分域存储、FILE文档端口、共享库、分页批次和迁移工具统一引用相应边界。错误包含字节预算及已观测字节数，读取探测值可能只是首次越限的前缀。迁移清单编码后、发布迁移包之前会再次检查大小。

这些持久化边界本轮未开放为部署配置。只扩大写入端会让分页批次超过共享库8 MiB预算，并可能使旧实例和离线工具无法读取；只降低读取端会把已有历史误判为超限。扩大此类边界需要同步升级读写端、批次规模、共享库与迁移工具，并重新核验部署兼容性。本文不声称持久文档已经支持动态调整。

## 加权最短路径

`graph.weighted-shortest-path` 与普通查询共用执行许可及业务连接。数量限制、公共字节预算与总期限同时生效，详见[加权路径](weighted-shortest-path.md)。

| 配置后缀 | 环境变量 | 默认值 | 范围 |
| --- | --- | ---: | --- |
| max-vertices | GRAPH_WEIGHTED_MAX_VERTICES | 100000 | 1～1000000 |
| max-edges | GRAPH_WEIGHTED_MAX_EDGES | 200000 | 1～2000000 |
| max-queue-entries | GRAPH_WEIGHTED_MAX_QUEUE_ENTRIES | 200000 | 1～2000000 |
| max-cost-digits | GRAPH_WEIGHTED_MAX_COST_DIGITS | 128 | 1～512 |
| timeout-ms | GRAPH_WEIGHTED_TIMEOUT_MS | 10000 | 1～120000 |

## 局部图分析

`graph.local-analysis`集中配置3C两个过程的节点对、输入端点、邻居、诱导边和总期限。默认分别为128对、512端点、10000邻居、20000边和10000毫秒；输入数量在去重前检查，超限整条失败。Jaccard每对计两个端点，重复也计入输入额度；邻居数按同一端点的全部身份域累计。详细环境变量、范围及一致性边界见[3C使用说明](local-graph-analysis.md#资源与一致性)。这些额度与公共查询字节、SQL超时和绑定值预算同时生效，不增设连接池或执行线程池。

## 异步WCC作业

3D的`graph.analysis`独立配置后台线程、队列、Doris池、作业数量、顶点/边、工作集/单行/结果/磁盘、期限、保留及分页。默认1运行/4排队、10万顶点/20万边、工作集256MiB/结果64MiB/磁盘1GiB、总期限300秒、终态保留24小时。作业不占用在线查询许可，状态/取消不等待该许可；CPU和Doris源端竞争仍需目标负载验证。节点磁盘预算必须大于 `(workers + 1) × 4 MiB`。运行和启动恢复均限制 211,072 个目录条目，删除凭据和临时文件也计入。完整参数、允许范围及磁盘终态保留余量见[异步WCC](asynchronous-wcc.md#独立资源配置)。
