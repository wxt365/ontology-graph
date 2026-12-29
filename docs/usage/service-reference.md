# 服务接入与监控

先按[快速开始](../../README.md#快速开始)设置 Doris 连接并启动服务。REST、Bolt 和工作台使用同一份映射。查询语法及图对象的返回格式见 [Cypher 查询与结果](query-reference.md)。

## HTTP REST 服务

服务基于 Spring Boot 3.5.10 和 Spring MVC，使用 JSON 请求与响应。设置 `GRAPH_JDBC_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`。JDBC 地址需包含 Doris 默认库名。每个顶点和边均须独立指定完整来源，见[启用多库、只读授权和接口变更](doris-multi-database.md)。可配置 `GRAPH_HTTP_PORT`（默认 `8080`）及 `GRAPH_STATE_DIR`（默认 `.ontograph/schemas`）。

### 连接池与并发

连接数、Bolt工作线程、共享查询额度、等待队列与连接池的区别、配置项、环境变量及调整关系，统一见[并发配置说明](resource-budgets.md#连接线程与查询并发)。

REST 和 Bolt 访问 Doris 共用 HikariCP 业务池。连接池参数位于 `src/main/resources/application.yml`，使用 `spring.datasource.hikari.*` 配置。可用环境变量调整 `GRAPH_DORIS_POOL_MAX_SIZE`（默认 8）、`GRAPH_DORIS_POOL_MIN_IDLE`（默认 1）和 `GRAPH_DORIS_POOL_CONNECTION_TIMEOUT_MS`（默认 3000 毫秒）。健康检查另有独立的最多1个连接，WCC 后台分析默认另有至多 1 个连接，默认每实例常规池连接总上限为10，完整预算见[资源说明](resource-budgets.md#doris连接池)。借用连接超时与查询执行超时分别计算。Connector/J 另配置 `GRAPH_DORIS_CONNECT_TIMEOUT_MS`（默认 3000）及 `GRAPH_DORIS_SOCKET_TIMEOUT_MS`（默认 60000），用于实际网络连接/读取期限，URL 中的同名配置也需一致核对。`graph.max-concurrent-queries` / `GRAPH_MAX_CONCURRENT_QUERIES` 控制两种协议共用的并发查询执行额度（默认 8）。额度用完时，默认最多 8 个请求各等待 50 毫秒。没有等待位置或等待超时才拒绝准入，REST 返回 `503 QUERY_BUSY`，Bolt 返回 `Neo.TransientError.General.DatabaseUnavailable`。Bolt 工作线程耗尽会单独报错，见[常见问题排查](#常见问题排查)。

### Doris 集群入口

集群部署可在同一 JDBC 地址中列出多个 FE 的 MySQL 协议入口，保留业务库名及原有期限配置：

```sh
export GRAPH_JDBC_URL='jdbc:mysql://fe-1:9030,fe-2:9030,fe-3:9030/graph_demo'
```

此地址使用 Connector/J 的故障转移连接，按入口顺序建立连接，由 Hikari 管理借还；并不承诺请求均匀分配到每个 FE。断链时受影响的请求可能返回 Doris 通信错误，后续独立请求可经备用入口恢复。组件不自动重放已失败的查询，也不保证多条 SQL 遍历查询跨 FE 获得统一快照。

驱动使用 Spring Boot 3.5.10 管理的 Connector/J 9.5.0。旧8.0.33在断链后的查询计时器清理中可能抛出空指针，或使后续 PreparedStatement 请求持续使用已关闭连接，直接反例及升级验证见[DRV-001](../project/known-issues.md#drv-001多fe断链时旧jdbc驱动抛空指针已关闭)。集群验收以整体可查询、错误语义、后续恢复和资源回收为准；连接代理断链的通过范围与主动 FE/BE 进程故障演练分别记录。

### 发布映射和执行查询

```sh
# 仅首次创建时执行，已有映射时跳过这一步。
curl -X PUT 'http://127.0.0.1:8080/graphs/modern/schema?expectedVersion=0' \
  -H 'Content-Type: application/json' --data-binary @examples/modern/schema.json

curl http://127.0.0.1:8080/graphs/modern/schema

curl -X POST http://127.0.0.1:8080/graphs/modern/query \
  -H 'Content-Type: application/json' \
  --data '{"cypher":"MATCH (:person {name:$name})-[:knows]->(p:person) RETURN p.name AS friend ORDER BY p.name","parameters":{"name":"marko"}}'
```

通过 `mvn package` 一次构建前后端，运行 `java -jar target/doris-graph-0.1.0-SNAPSHOT.jar` 后访问 `/workbench/`。打包环境还需 Node 20.19+ 或 Node 22.12+，Maven 自动执行前端依赖安装、测试和构建。仅需后端时使用 `mvn package -DskipWorkbench`，无需 Node。

显式指定物理表 `internal.db_b.entity` 时，在每个顶点或边上分别填写 `"catalog":"internal","database":"db_b","table":"entity"`。单库也必须写全三个字段。首次创建传 `expectedVersion=0`，更新传当前版本。看[完整请求体](../../examples/multi-database/schema.json)及[填表规则](doris-multi-database.md#映射时怎样填写完整表名)。REST 和 Bolt 均按图名查询。

`PUT` 先校验 JSON 结构、必填字段、标识符和标签引用，再校验 Doris 表、视图、列和边端点类型，发布成功后返回 `version` 与 `schema`。每次成功发布将版本加一，结构、元数据或版本校验失败不改变当前版本。映射及历史默认保存在本地目录，多实例部署可使用[共享元数据库](shared-metadata.md)。支持条件发布、历史分页与重新校验后的回滚，见[版本管理合同](schema-versions.md)。提交后遇到 IO 错误或响应丢失时，应重读当前版本确认结果。默认单进程部署，监听 `127.0.0.1`。点键和边键的非空与唯一性由源数据保证。

### 认证与数据质量

HTTP 认证使用 Spring Security 的无会话 Basic：同时设置 `GRAPH_HTTP_USER`、`GRAPH_HTTP_PASSWORD` 后，映射、查询及质量检查均需携带凭据，例如 `curl --user "$GRAPH_HTTP_USER" ...` 并按提示输入密码。两项留空仅允许回环监听。非回环匿名监听、账号配置不完整或公开运维监听会启动失败。HTTP、Bolt、Doris 账号分开配置，不自动复用。独立回环运维端口保留匿名健康/Prometheus。请求、长度、TLS 及权限边界见[认证合同](http-authentication.md)。

源数据可显式检查：`POST /graphs/modern/quality/check`，JSON `{}` 按默认预算检查全部适用规则，也可选择 vertices、edges、checks 及 timeoutMs/maxExamples/maxChecks。支持空 ID、重复 ID、双端悬空和身份子标签子集。不修改数据或映射。只有 complete=true 且 valid=true 才表示所选范围全部通过。预算或 SQL 失败会保留未完成状态，完整计数与样例截断分别表示。请求、报告及扫描预算见[数据质量合同](data-quality.md)。

### 参数、结果与错误

需要请求体的接口使用 JSON 格式，默认上限为 1 MiB。可通过 `graph.http.request.max-body-bytes`（环境变量 `GRAPH_HTTP_MAX_BODY_BYTES`）调整并重启生效。图、工作台、看板、探索及集群业务转发共用该预算。格式错误、未知字段、重复字段及字段类型错误返回 `400 INVALID_JSON`。Schema 的缺失字段和引用错误返回 `400 INVALID_SCHEMA`，消息包含字段路径。

- **普通查询**。Cypher 文本不能为空，最多 65,536 个字符。`MATCH` 的命名参数可绑定数值或字符串，`IN` 还可使用一维数值或字符串列表。参数名须为合法标识符，值不能为 `null`。非法语句、写入操作、缺失参数或未定义的标签、属性、变量返回 `400 INVALID_QUERY`。
- **在线图分析**。固定过程接收一个命名对象。例如 `CALL algo.jaccard($options)` 的 `parameters` 中只放 `options`，其内容须符合该过程的字段要求。见[五个完整请求示例](graph-analysis-quickstart.md)。
- **后台分析**。WCC 使用[独立的作业接口](asynchronous-wcc.md#创建与观察作业)，先接收作业，再查询进度和结果。

`POST /graphs/{graph}/query` 成功时返回 `version`、`columns`、`rows` 和 `truncated`。日期用 YYYY-MM-DD 表示，Doris DATETIME 按 UTC 毫秒返回。错误响应包含 `code` 和 `message`。

| 限制 | 默认行为 |
| --- | --- |
| 普通查询返回行数 | 最多 100,000 行，超出时保留前 N 行并设置 `truncated=true`。显式较小的 `LIMIT` 仍然生效 |
| 结果字节数 | 单行 512 KiB、累计 8 MiB。超过任一预算，整条查询失败，REST 返回 `422 RESULT_LIMIT` |
| 执行时间与遍历工作量 | 普通 SQL 默认 30 秒。遍历和图分析还有各自的工作量与时间限制，要求完整结果的过程超限时失败 |

行数上限不限制源表扫描量。执行器通过 Connector/J 逐行读取结果，按标量 JSON 估算保留的结果负载，单个超大字段仍可能造成更高的 JDBC 内存峰值。参数和范围见[查询与传输预算](resource-budgets.md#查询与传输预算)。

## Neo4j 驱动接入

正式服务使用 `org.neo4j:neo4j-bolt:2026.10.0` 的网络层、状态机及编码器，通过自有 SPI 调用 Doris 查询执行器，不启动 Neo4j 数据库。运行依赖的 Netty 固定为 `4.2.19.Final`，构建与运行均使用 Java 21。[接入与验证记录](../../experiments/neo4j-bolt/README.md)保留实现入口及剩余验收范围。

服务使用 **Bolt 5.0 自动提交**，默认监听 `127.0.0.1:7687`。图查询只读。[WCC 管理过程](asynchronous-wcc.md#bolt管理过程)可以提交和取消后台作业，作业状态写入独立目录，不修改 Doris 业务表。Bolt 4.4 握手明确拒绝。先通过上面的 HTTP 接口发布映射，再通过驱动的 `database` 选择图名称，两种协议共用同一份映射及 Doris 查询执行器。

```python
from neo4j import GraphDatabase

# 本机默认配置未设置 Bolt 认证。启用认证时使用 auth=(username, password)。
with GraphDatabase.driver("bolt://127.0.0.1:7687", auth=None) as driver:
    driver.verify_connectivity()
    with driver.session(database="modern", fetch_size=100) as session:
        result = session.run(
            "MATCH (:person {name:$name})-[:knows]->(p:person) "
            "RETURN p.name AS friend ORDER BY p.name",
            name="marko",
        )
        print([record["friend"] for record in result])
```

Java 使用官方 `neo4j-java-driver` 的 `GraphDatabase.driver("bolt://127.0.0.1:7687", AuthTokens.none())`、`SessionConfig.forDatabase("modern")` 和 `session.run(query, parameters)`。

Bolt 在 `RUN` 成功前取完有界结果并转换为驱动值，再分批发送，已消费记录及时释放。`fetch_size` 控制每次拉取的记录数，不能绕过服务端结果预算。Bolt 消息字节上限只限制请求。

### Bolt 配置

以下为Bolt协议配置；连接/线程与共享业务执行额度的配合关系及配置范围见[并发配置说明](resource-budgets.md#连接线程与查询并发)。

配置位于 `graph.bolt`。可设置 `GRAPH_BOLT_ENABLED`、`GRAPH_BOLT_ADDRESS`、`GRAPH_BOLT_PORT`、`GRAPH_BOLT_DEFAULT_GRAPH`（默认 `default`）、`GRAPH_BOLT_USER`、`GRAPH_BOLT_PASSWORD`。Bolt 登录账号独立于 Doris 数据源账号，当前为单服务账号。用户名和密码须同时设置，或同时留空。留空时只允许回环监听。未指定驱动 database 时使用默认图。

| 环境变量 | 默认值 | 含义 |
|---|---|---|
| `GRAPH_BOLT_MAX_CONNECTIONS` | 32 | 同时驻留的连接上限 |
| `GRAPH_BOLT_WORKER_THREADS` | 8 | 官方工作线程上限，不额外排队 |
| `GRAPH_BOLT_MAX_BUFFERED_RESULTS` | 8 | 正在执行或尚未消费完的结果数量上限 |
| `GRAPH_BOLT_IDLE_TIMEOUT_MS` | 300000 | 连接读写空闲期限，毫秒 |
| `GRAPH_BOLT_AUTH_TIMEOUT_MS` | 10000 | 从连接初始化到认证完成的总期限，毫秒 |
| `GRAPH_BOLT_MESSAGE_TIMEOUT_MS` | 10000 | 未完成分块消息的总期限，毫秒 |
| `GRAPH_BOLT_WRITE_TIMEOUT_MS` | 30000 | 官方输出缓冲持续阻塞的期限，毫秒，最低 30000 |
| `GRAPH_BOLT_SHUTDOWN_TIMEOUT_MS` | 15000 | 连接、工作池及网络关闭阶段各自的等待期限，毫秒 |
| `GRAPH_BOLT_MAX_MESSAGE_BYTES` | 1048576 | 认证后单条请求消息的字节上限，最大 1 MiB |

未认证消息上限为8 KiB，结构深度4、单个容器最多64项；认证后的结构解析限制为深度32、单个容器最多8192项。认证状态按实际登录完成情况处理，迟到的握手回调不会重新安装认证前限制；业务参数自身的更小预算仍独立生效。结果数量额度与每查询负载预算不等于 JVM 总内存上限。运行中的 RESET、断连和服务关闭会沿官方事务终止接口取消当前 JDBC 查询。正常网络下已验证查询终止及连接归池。测试代理的断连、丢包和取消失败回收见[专项验收](../testing/fault-injection-acceptance.md)，FE 进程真实退出/重启及主从切换仍待验证。

当前支持握手、基本认证、参数化 RUN、分批 PULL、DISCARD、RESET 和只读结果。查询使用当前 Cypher 子集，日期时间按 HTTP 相同的字符串形式返回。Bolt 没有 DECIMAL 类型，Doris DECIMAL 和超出 64 位整数范围的 LARGEINT 用精确字符串返回。其他整数与浮点数保留对应 Bolt 数值类型。普通查询超过配置的返回行数上限时，驱动结果摘要附带截断通知。显式事务及驱动托管事务（如 `execute_read`）、事务超时参数、非空书签、身份模拟（impersonation）、`neo4j://` 路由和 Bolt TLS 尚未开放，相应协议请求会被明确拒绝。

## 健康检查与运行监控

使用 Spring Boot Actuator 和 Micrometer，默认独立监听 `127.0.0.1:8081`，通过 `GRAPH_MANAGEMENT_PORT` 调整端口。业务 HTTP 端口默认不提供 Actuator 路由，运维端口提供 `health`、`prometheus`、`graphqueries` 等端点，不开放环境配置或堆转储。

```sh
curl http://127.0.0.1:8081/actuator/health/liveness
curl http://127.0.0.1:8081/actuator/health/readiness
curl http://127.0.0.1:8081/actuator/prometheus
curl http://127.0.0.1:8081/actuator/graphqueries
```

存活探针仅检查 Spring 进程存活状态。就绪探针汇总 Spring 就绪状态、Doris 连通性及当前会话选库、Bolt 连接器、元数据、集群准入和分析作业健康状态。Doris 检查使用独立的 Hikari 健康检查池（最多 1 个连接），只执行 `SELECT @@version_comment, DATABASE()`，语句期限 5 秒，借连接及网络期限仍由数据源配置控制。不检查业务表数据。探针失败返回 HTTP 503，依赖恢复后可重新返回 200。业务池满额不会直接占用探针连接，健康池借用超时或 Doris 无响应仍会影响就绪。仅使用 REST 时可关闭 Bolt。响应只包含总体状态，不返回异常或连接信息。Bolt 探针反映连接器生命周期状态，不代表完成一次驱动端到端查询。

| Prometheus 指标 | 含义 |
|---|---|
| `ontograph_query_duration_seconds_count/sum/max` | 共用执行服务的查询次数与耗时，标签 `outcome` 为有限枚举 |
| `ontograph_query_inflight` | 已进入执行服务且尚未结束的查询数，包含编译及借连接阶段 |
| `ontograph_query_rows_total` | 执行服务成功返回的行数 |
| `ontograph_query_truncated_total` | 达到结果行数上限而截断的次数 |
| `ontograph_query_execution_duration_seconds_*`、`ontograph_query_stage_*` | 执行模式、直方图及编译、准入和借连接、执行、组装、归还阶段 |
| `ontograph_weighted_duration_seconds_*` | 加权路径投影加载、校验、搜索、回溯的分段耗时，详见[执行摘要](query-execution-summary.md#加权路径模式) |
| `ontograph_query_work_total`、`ontograph_query_frontier_peak_*` | 实际遍历工作量及请求内前沿峰值 |
| `ontograph_doris_*` | JDBC 尝试/执行/原始行数、取消次数、活动状态与耗时 |
| `ontograph_bolt_*` | 连接准入、未认证连接、结果额度与缓冲记录占用 |
| `hikaricp_*`、`jvm_*`、`http_server_requests_*` | 连接池、JVM 和 HTTP 请求的框架指标 |

`outcome` 包含 `success`、`invalid`、`busy`、`cancelled`、`timeout`、`result_limit`、`traversal_limit`、`doris_error`、`error`。REST 与 Bolt 在同一个 `GraphService` 边界统计一次，耗时包含编译、借连接、Doris 执行及结果组装，不包含 Bolt 值转换、驱动拉取或网络发送。进入该服务之前的请求解码/认证/映射读取失败不计入此查询指标。HTTP 状态另由框架指标记录。返回行数也不等于客户端实际消费行数。指标不使用图名、原始查询或参数作为标签。

详细阶段、工作量、取消与 Bolt 资源合同以及活跃摘要见[执行观测说明](execution-observation.md)。`graphqueries` 只在独立回环运维端口提供，最多跟踪 128 个摘要，不含语句、参数、图名或结果值。

`GRAPH_SLOW_QUERY_THRESHOLD_MS` 默认为 1000，设为 0 关闭慢查询日志，负值启动失败。达到期限的成功或失败查询记录稳定的内部请求标识、映射版本、原始语句的 SHA-256 指纹、分阶段耗时、SQL/遍历计数、状态、行数及截断标记，不记录 Cypher 原文、绑定参数或返回值。相同原文指纹相同，字面量或空白变化也会改变指纹。它不是模板归一化或 SQL 执行计划标识。

当前未部署 Prometheus 服务、仪表盘或告警规则。Bolt 连接及结果缓冲指标已接通，尚无精确的网络缓冲字节或写阻塞专用指标。运维端口默认无认证且只监听回环，远程采集应通过明确的网络和认证部署方案接入。业务接口认证见[认证合同](http-authentication.md)。

## 常见问题排查

先记录请求的图名、映射版本、时间、错误码和执行标识。查询或提交结果未知时，先按[原执行标识](http-executions.md)或作业编号核对状态。

| 现象 | 先检查什么 |
| --- | --- |
| `/workbench/` 返回 404 | 访问业务端口（默认 8080），确认运行的是 `mvn package` 生成的完整包。8081 默认用于运维，7687 用于 Bolt |
| HTTP 401 或 Bolt 登录失败 | 分别核对 `GRAPH_HTTP_USER` 和 `GRAPH_BOLT_USER` 及对应密码。`GRAPH_USER` 用于 Doris 连接 |
| `404 GRAPH_NOT_FOUND` | 核对 URL 中的图名或驱动的 `database`。仅保存草稿时，先[确认发布](publication-review.md) |
| `409 VERSION_CONFLICT` | 重新读取当前映射版本或草稿修订，比较差异。不要直接去掉 `expectedVersion` 或覆盖新修订 |
| `413 BODY_TOO_LARGE` | 检查实际请求字节数及 `GRAPH_HTTP_MAX_BODY_BYTES`。保存文档时另查[持久文档上限](resource-budgets.md#持久文档与迁移边界) |
| `422 RESULT_LIMIT` / `TRAVERSAL_LIMIT` | 先看[执行摘要](query-execution-summary.md)。结果太大时减少返回属性和行数，遍历过大时缩小起点、关系范围或跳数 |
| `503 QUERY_BUSY` | 查看[查询准入](query-admission.md)和连接池。`acquire` 同时包含准入等待和借连接耗时，连接池无人等待也可能已用完查询额度 |
| Bolt `NoThreadsAvailable` | 核对工作线程及并发的 RUN、PULL。仅增大最大连接数不会增加线程数。拒绝可能发生在拉取阶段，不要自动重放 |
| `502 DORIS_ERROR` / `504 QUERY_TIMEOUT` | 检查 Doris 连通性、库表权限和执行耗时，区分连接、网络读取、SQL 和遍历期限。多 FE 故障转移不重放失败查询 |
| 就绪探针返回 503 | 核对依赖服务、元数据读取门槛、集群状态和分析目录。该响应与业务请求的 `QUERY_BUSY` 分开判断 |
| 找不到 WCC 作业或结果 | 按原图、账号、归属节点和 UUID 查状态。检查节点的持久卷和[保留期限](asynchronous-wcc.md#导出与保留)，`INTERRUPTED` 不会自动续跑 |

## 内置多源过程

REST 查询和 Bolt 自动提交 RUN 均支持 `CALL algo.reachability($options)`，返回身份、最近距离和稳定来源。参数和预算见[多起点影响范围](multi-source-reachability.md)。其他过程见[加权路径](weighted-shortest-path.md)、[共同邻居和判环](local-graph-analysis.md)及[异步 WCC](asynchronous-wcc.md)。
