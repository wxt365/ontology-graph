# ontology-graph

只支持 Apache Doris 的只读属性图查询原型。点、边和属性可以映射不同业务场景，SQL 编译、物理执行和性能验收均针对 Doris。JDBC 通过 Doris FE 的 MySQL 协议端口连接，当前实测版本为 Doris 4.1.5。

当前仍未完成正式发布所需的全部能力，实际完成范围、已知限制及后续顺序见[功能范围与发布边界](docs/project-status.md)。原始设计文档中的规划不能视为已实现功能。

本地与CI统一使用[分组检查入口](docs/checks.md)，普通回归不代替生产发布验收。

阶段 1 MVP 的查询服务、图工作台与单次执行摘要已完成功能收口，17 个工作台场景及验证入口见[MVP 验收矩阵](docs/mvp-acceptance.md)。[后续研发](docs/implementation-plan.md)中的跨主机高可用仍待实施。持续负载及 FE 切换测试暂缓，不将功能完成视为生产稳定性验收完成。

基础工作台已接入模型映射编辑、[草稿校验/样例/质量报告](docs/draft-review.md)、Query UI、[保存查询及参数修订](docs/query-assets.md)和[多看板/固定查询卡片](docs/dashboards.md)，通过 `mvn clean package` 构建后访问 `/workbench/`。元数据已有[冻结快照保留评估](docs/metadata-retention.md)、[离线到期计划/新包构建](docs/query-history-maintenance.md)、[到期快照确认导入](docs/snapshot-import-admission.md)、[共享库冻结到期应用](docs/database-query-expiration.md)和[FILE冻结到期恢复](docs/file-query-expiration.md)，可用[只读恢复检查](docs/expiration-recovery-review.md)核对维护结果，运行状态的自动清理仍待实现。部署、接口及边界见[工作台实现合同](docs/workbench.md)；[完整设计](docs/graph-workbench-design.md)中的元数据历史保留与跨主机治理等仍待实现；[草稿三方对照/合并与另存副本](docs/draft-reconciliation.md)已接入；[独立逻辑模型与未完成草稿](docs/logical-model.md)已接入；[两点最短路径交互](docs/path-exploration.md)已接入；[邻居分页/批次画布](docs/neighbor-exploration.md)已接入；[节点身份定位/属性加载](docs/element-lookup.md)已接入；[执行标识与取消确认](docs/http-executions.md)和[单次查询执行摘要](docs/query-execution-summary.md)已接入；[结果导出](docs/result-export.md)与[发布差异/资产影响确认](docs/publication-review.md)已接入；不可变模型修订、幂等发布和历史模型恢复见[发布恢复合同](docs/model-publications.md)。

后端按职责分包，根包仅保留启动入口；目录与跨包合同见[后端包结构](docs/backend-packages.md)。运行实例读取能力及升级前检查见[能力预检](docs/runtime-capabilities.md)；共享库可显式启用[持久读取门槛](docs/metadata-reader-floor.md)，新版集群已有[周期门槛自查](docs/cluster-reader-admission.md)，非集群共享库已接入[周期读取准入](docs/standalone-reader-admission.md)；FILE的[文件门槛](docs/file-reader-floor.md)和[周期运行准入](docs/file-reader-admission.md)也已接入；未接入检查的旧程序仍须由部署方停止。

图服务门面和领域协作者见[职责说明](docs/graph-service-structure.md)。

项目使用 Java 21 和 Maven。构建与运行均需 JDK 21。JSON 映射指定点、边的源表或视图、ID 列、边端点和属性列。每种标签内的 ID 应唯一且非空。基本示例采用字符串单列键；也支持 1～8 分量的 `idColumns/srcColumns/dstColumns`，各端点与对应点键逐位置类型一致。配置、身份编码和示例见[复合键合同](docs/composite-keys.md)。

## 运行查询

在已有 Doris 的空样例库执行 [建表与数据脚本](examples/modern/doris.sql)。设置环境变量 `GRAPH_JDBC_URL`（包含该库名）、`GRAPH_USER` 和 `GRAPH_PASSWORD`，然后运行：

```sh
mvn compile exec:java -Dexec.args='examples/modern/schema.json "MATCH (n:person) RETURN n.name ORDER BY n.name"'
```

例如，在示例数据中查询 marko 认识的人，同时限制目标年龄和边权重：

```cypher
MATCH (:person {name:'marko'})-[r:knows]->(p:person)
WHERE p.age >= 30 AND r.weight > 0.5
RETURN p.name, r.weight
```

`WHERE` 支持点或边属性的 `=`、`<>`、`<`、`<=`、`>`、`>=` 比较，`IN`、`IS NULL`、`IS NOT NULL`，以及 `AND`、`OR`、`NOT` 和括号。默认优先级为 `NOT > AND > OR`，保留 Doris 的 SQL 三值逻辑，空属性不会被当成 false 或空字符串。值按参数绑定，`IN []` 为恒假。

当前支持出向、入向和无向的固定路径、有界变长及混合路径、多模式/连续 MATCH 与共享变量、点属性等值匹配、点边属性投影、`COUNT(*)`、点/边/属性计数及去重计数、`SUM/AVG/MIN/MAX`、`RETURN DISTINCT`、排序和 `SKIP/LIMIT`。所有模式固定段总数不超过三跳时使用单条 SQL，含变长或更深组合按[Frontier 合同](docs/variable-path.md)执行。排序支持属性或返回别名、`ASC`、`DESC` 和 `toInteger`；使用 DISTINCT 时仅允许按已返回的标量属性或别名排序。普通查询默认最多返回 100,000 行，可通过 `graph.query.max-result-rows`（环境变量 `GRAPH_QUERY_MAX_RESULT_ROWS`）调整，重启生效。配置范围和保护规则见[结果行数上限](docs/query-result-limits.md)。映射与示例见 [schema.json](examples/modern/schema.json)。

```cypher
MATCH (n:person)
WHERE n.name IN $names OR (n.age IS NOT NULL AND NOT n.age < $minimumAge)
RETURN DISTINCT n.name AS name
ORDER BY name SKIP 1 LIMIT 20
```

`names` 可绑定一维数值/字符串列表，`minimumAge` 绑定标量。单个 IN 列表默认最多 1000 项，可通过 `graph.query.max-list-values`（环境变量 `GRAPH_QUERY_MAX_LIST_VALUES`，范围 1～4096）调整并重启生效；不能包含 null、布尔值、嵌套列表或映射；普通属性比较只接受标量。输入谓词（含全部量词）最多绑定 4096 个值，语法最多 8192 个单元、32 层结构嵌套；Frontier 内部 ID 参数另受遍历预算约束。`SKIP` 必须为非负 64 位整数，与实际 LIMIT 之和也不能溢出；未指定排序的分页不承诺稳定顺序。上述过滤、聚合、去重、排序及分页均下推 Doris。AVG/MIN/MAX 在没有非空输入时返回 null，SUM 保留空输入返回 0 的合同。

## Neo4j 驱动接入

正式服务使用 `org.neo4j:neo4j-bolt:2026.10.0` 的网络层、状态机及编码器，通过自有 SPI 调用 Doris 查询执行器，不启动 Neo4j 数据库。运行依赖的 Netty 固定为 `4.2.19.Final`，构建与运行均使用 Java 21。[接入与验证记录](experiments/neo4j-bolt/README.md)保留实现入口及剩余验收范围。

服务只开放 **Bolt 5.0 自动提交只读查询**，默认监听 `127.0.0.1:7687`。Bolt 4.4 握手明确拒绝。先通过下面的 HTTP 接口发布映射，再通过驱动的 `database` 选择图名称，两种协议共用同一份映射及 Doris 查询执行器。

```python
from neo4j import GraphDatabase

# 本机默认配置未设置 Bolt 认证；启用认证时使用 auth=(username, password)。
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

配置位于 `graph.bolt`。可设置 `GRAPH_BOLT_ENABLED`、`GRAPH_BOLT_ADDRESS`、`GRAPH_BOLT_PORT`、`GRAPH_BOLT_DEFAULT_GRAPH`（默认 `default`）、`GRAPH_BOLT_USER`、`GRAPH_BOLT_PASSWORD`。Bolt 登录账号独立于 Doris 数据源账号，当前为单服务账号。用户名和密码须同时设置，或同时留空；留空时只允许回环监听。未指定驱动 database 时使用默认图。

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

未认证消息上限为 8 KiB，认证后的结构解析限制为深度 32、结构元素 8192。结果数量额度与每查询负载预算不等于 JVM 总内存上限。运行中的 RESET、断连和服务关闭会沿官方事务终止接口取消当前 JDBC 查询；正常网络下已验证查询终止及连接归池。测试代理的断连、丢包和取消失败回收见[专项验收](docs/fault-injection-acceptance.md)，FE 进程真实退出/重启及主从切换仍待验证。

当前支持握手、基本认证、参数化 RUN、分批 PULL、DISCARD、RESET 和只读结果。查询使用当前 Cypher 子集，日期时间按 HTTP 相同的字符串形式返回。Bolt 没有 DECIMAL 类型，Doris DECIMAL 和超出 64 位整数范围的 LARGEINT 用精确字符串返回；其他整数与浮点数保留对应 Bolt 数值类型。超过配置的返回行数上限时，驱动结果摘要附带截断通知。显式事务及驱动托管事务（如 `execute_read`）、事务超时参数、非空书签、身份模拟（impersonation）、`neo4j://` 路由和 Bolt TLS 尚未开放，相应协议请求会被明确拒绝。

## 顶点、边和固定路径返回

```cypher
MATCH p=(a:person {name:'marko'})-[r:knows]->(b:person)
RETURN a, r, b, p, b.age AS age
ORDER BY b.name
```

`RETURN a`、`RETURN r` 返回完整映射属性，`MATCH p=... RETURN p` 返回固定路径，也支持单节点零跳路径。所有模式固定关系段合计不超过三跳时，在同一条 Doris SQL 中取回所有字段，由 Java 组装结果；更深的固定链和固定/变长混合链使用[Frontier 执行器](docs/variable-path.md)，按标签批量回填最终路径属性。返回元素、路径可与属性、聚合一起使用；不能直接对图对象排序，应指定属性。

HTTP 的 `rows` 单元格包含带 `type` 的对象：顶点为 `{"type":"vertex","elementId":"...","id":"v1","labels":["person"],"properties":{...}}`；边为 `{"type":"edge","elementId":"...","id":"e7","label":"knows","source":"...","target":"...","properties":{...}}`；路径为 `{"type":"path","vertices":[...],"edges":[...]}`。路径中的顶点和边按遍历顺序排列，边端点始终保留源数据的真实方向。空属性从图对象中省略，单独投影空属性仍返回 null。

Neo4j Java 驱动可用 `record.get("a").asNode()`、`record.get("r").asRelationship()`、`record.get("p").asPath()` 读取。使用 `elementId()` 作为身份；旧的整数 `id()` 只在当前 RUN 的结果内分配，不具有跨查询稳定性。稳定字符串身份由图名称、点/边种类、身份标签和源 ID 无损编码构成，源 ID 相同时不同图和不同标签仍可区分。源键和身份映射不变时，重启后身份不变。显式查询身份子标签时返回子标签和主标签，未主动补查其他标签或主标签额外属性。

支持逗号多模式、连续 MATCH 及共享点/边/关系列表变量，各模式可独立返回路径。共享点按身份标签和原生 ID 连接；同一 MATCH 的模式间边不复用，不同 MATCH 可以复用。WHERE 也支持属性间比较。全局聚合/分页、预算及映射投影边界见[多模式合同](docs/multi-pattern.md)。

WHERE 支持 ALL/ANY/NONE/SINGLE，对变长关系列表、`nodes(p)`、`relationships(p)` 求值，并支持 `length(p)` 条件。规则在完整候选上由 Doris 判断，保留空列表与 null 的三值语义。包含量词的查询统一使用有界 Frontier；支持范围、局部变量、输入与成员预算见[列表规则合同](docs/list-predicates.md)。

无标签图对象投影按标签分列保留各自 ID 和属性的 JDBC 类型，最多生成 2048 个扁平投影列。独立跨标签属性投影、过滤和排序仍依赖 Doris 的 UNION 公共类型规则，尚未实现完整 Cypher 异构类型语义。最短路径已支持路径对象、点/边列表、距离和端点属性，支持范围见[最短路径合同](docs/shortest-path.md)。

编码依据 [Bolt 图结构规范](https://neo4j.com/docs/bolt/current/bolt/structure-semantics/)中的 5.0 Node、Relationship 和 Path 定义；当前仍仅开放自动提交查询。

## HTTP REST 服务

服务基于 Spring Boot 3.5.10 和 Spring MVC，使用 JSON 请求与响应。设置 `GRAPH_JDBC_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`。JDBC 地址需包含 Doris 库名，服务使用可读取该库表和视图的账号。可配置 `GRAPH_HTTP_PORT`（默认 `8080`）及 `GRAPH_STATE_DIR`（默认 `.ontograph/schemas`）。

REST 和 Bolt 访问 Doris 共用 HikariCP。连接池参数位于 `src/main/resources/application.yml`，使用 `spring.datasource.hikari.*` 配置。可用环境变量调整 `GRAPH_DORIS_POOL_MAX_SIZE`（默认 8）、`GRAPH_DORIS_POOL_MIN_IDLE`（默认 1）和 `GRAPH_DORIS_POOL_CONNECTION_TIMEOUT_MS`（默认 3000 毫秒）。借用连接超时与查询执行超时分别计算。Connector/J 另配置 `GRAPH_DORIS_CONNECT_TIMEOUT_MS`（默认 3000）及 `GRAPH_DORIS_SOCKET_TIMEOUT_MS`（默认 60000），用于实际网络连接/读取期限，URL 中的同名配置也需一致核对。`graph.max-concurrent-queries` / `GRAPH_MAX_CONCURRENT_QUERIES` 控制两种协议共用的并发查询执行额度（默认 8），满额时 REST 返回 `503 QUERY_BUSY`，Bolt 返回临时不可用错误。

```sh
mvn spring-boot:run

curl -X PUT http://127.0.0.1:8080/graphs/modern/schema \
  -H 'Content-Type: application/json' --data-binary @examples/modern/schema.json

curl http://127.0.0.1:8080/graphs/modern/schema

curl -X POST http://127.0.0.1:8080/graphs/modern/query \
  -H 'Content-Type: application/json' \
  --data '{"cypher":"MATCH (:person {name:$name})-[:knows]->(p:person) RETURN p.name AS friend ORDER BY p.name","parameters":{"name":"marko"}}'
```

通过 `mvn clean package` 一次构建前后端，运行 `java -jar target/doris-graph-0.1.0-SNAPSHOT.jar` 后访问 `/workbench/`。打包环境还需 Node 20.19+ 或 Node 22.12+，Maven 自动执行前端依赖安装、测试和构建。仅需后端时使用 `mvn clean package -DskipWorkbench`，无需 Node。

`PUT` 先校验 JSON 结构、必填字段、标识符和标签引用，再校验 Doris 表、视图、列和边端点类型，发布成功后返回 `version` 与 `schema`。每次成功发布将版本加一，结构、元数据或版本校验失败不改变当前版本。映射及历史保存在本地目录，供服务重启后读取；支持条件发布、历史分页与重新校验后的回滚，见[版本管理合同](docs/schema-versions.md)。提交后遇到 IO 错误或响应丢失时，应重读当前版本确认结果。默认单进程部署，监听 `127.0.0.1`。点键和边键的非空与唯一性由源数据保证。

HTTP 认证使用 Spring Security 的无会话 Basic：同时设置 `GRAPH_HTTP_USER`、`GRAPH_HTTP_PASSWORD` 后，映射、查询及质量检查均需携带凭据，例如 `curl --user "$GRAPH_HTTP_USER:$GRAPH_HTTP_PASSWORD" ...`。两项留空仅允许回环监听；非回环匿名监听、账号配置不完整或公开运维监听会启动失败。HTTP、Bolt、Doris 账号分开配置，不自动复用。独立回环运维端口保留匿名健康/Prometheus；请求、长度、TLS 及权限边界见[认证合同](docs/http-authentication.md)。

源数据可显式检查：`POST /graphs/modern/quality/check`，JSON `{}` 按默认预算检查全部适用规则，也可选择 vertices、edges、checks 及 timeoutMs/maxExamples/maxChecks。支持空 ID、重复 ID、双端悬空和身份子标签子集；不修改数据或映射。只有 complete=true 且 valid=true 才表示所选范围全部通过；预算或 SQL 失败会保留未完成状态，完整计数与样例截断分别表示。请求、报告及扫描预算见[数据质量合同](docs/data-quality.md)。

接口要求JSON请求体，默认上限1 MiB，可通过`graph.http.request.max-body-bytes`（环境变量`GRAPH_HTTP_MAX_BODY_BYTES`）调整并重启生效；图、工作台、看板、探索及集群业务转发共用该预算。格式错误、未知字段、重复字段及字段类型错误返回 `400 INVALID_JSON`；Schema 的缺失字段和引用错误返回 `400 INVALID_SCHEMA`，消息包含字段路径。查询文本不能为空，最多 65536 个字符；命名参数使用合法标识符作键，值限数值、字符串或仅用于 IN 的一维数值/字符串列表，禁止 null。非法 Cypher、写入语句、缺失参数和未定义的标签、属性、变量返回 `400 INVALID_QUERY`。结构及编译校验在借用 Doris 连接前完成。

查询支持用 `$name` 绑定数值或字符串，用 `AS` 指定返回列名。返回 `version`、`columns`、`rows` 和 `truncated`。超过配置的返回行数上限时保留前 N 行并设置 `truncated=true`，默认 N=100,000；显式较小的 `LIMIT` 仍然生效。默认单行 512 KiB、累计 8 MiB 的结果字节预算可通过 `graph.query.max-row-bytes` / `max-result-bytes` 调整，普通 SQL 执行期限由 `graph.query.timeout-seconds` 控制（默认 30 秒）；遍历预算独立生效，行数上限不是源表扫描量限制，也不表示一次查询一定能返回满 N 行。日期用 YYYY-MM-DD 返回，Doris DATETIME 按 UTC 毫秒返回。错误响应包含 `code` 和 `message`，无效请求为 400，图尚未发布为 404，Doris 查询超时为 504。

执行器使用 Connector/J 逐行读取结果。按标量 JSON 表示估算结果负载，单行默认上限 512 KiB、单批查询累积默认上限 8 MiB，可通过查询预算配置调整；最短路径已访问顶点另受累计负载限制。超限时 REST 返回 `422 RESULT_LIMIT`，Bolt 返回查询失败，整条查询不返回成功结果。这些上限约束组件中保留的结果负载，不能保证 JDBC 驱动读取单个超大字段时的峰值内存。Bolt 请求字节上限不适用于响应；所有结果在 RUN 成功前转换为官方值类型，后续由官方编码器发送，已消费记录及时释放。当前仍先取完有界结果再分批发送，不是 Doris 到客户端的完整流式背压。

## 健康检查与运行监控

使用 Spring Boot Actuator 和 Micrometer，默认独立监听 `127.0.0.1:8081`，通过 `GRAPH_MANAGEMENT_PORT` 调整端口。业务 HTTP 端口默认不提供 Actuator 路由，运维端口开放 `health`、`prometheus` 与 `graphqueries`，不开放环境配置或堆转储。

```sh
curl http://127.0.0.1:8081/actuator/health/liveness
curl http://127.0.0.1:8081/actuator/health/readiness
curl http://127.0.0.1:8081/actuator/prometheus
curl http://127.0.0.1:8081/actuator/graphqueries
```

存活探针仅检查 Spring 进程存活状态。就绪探针同时检查 Spring 就绪状态、Doris 连通性/身份及当前会话已选库、已启用的 Bolt 连接器是否完成启动。Doris 检查复用 Hikari 池，只执行 `SELECT @@version_comment, DATABASE()`，语句期限 5 秒，借连接及网络期限仍由数据源配置控制；不检查业务表数据。探针失败返回 HTTP 503，依赖恢复后可重新返回 200。连接池满额会影响就绪，不影响存活；仅使用 REST 时可关闭 Bolt。响应只包含总体状态，不返回异常或连接信息。Bolt 探针反映连接器生命周期状态，不代表完成一次驱动端到端查询。

| Prometheus 指标 | 含义 |
|---|---|
| `ontograph_query_duration_seconds_count/sum/max` | 共用执行服务的查询次数与耗时，标签 `outcome` 为有限枚举 |
| `ontograph_query_inflight` | 已进入执行服务且尚未结束的查询数，包含编译及借连接阶段 |
| `ontograph_query_rows_total` | 执行服务成功返回的行数 |
| `ontograph_query_truncated_total` | 达到结果行数上限而截断的次数 |
| `ontograph_query_execution_duration_seconds_*`、`ontograph_query_stage_*` | SQL/Frontier/BFS 的执行方式、直方图及编译/借连接/执行/组装/归还阶段 |
| `ontograph_query_work_total`、`ontograph_query_frontier_peak_*` | 实际遍历工作量及请求内前沿峰值 |
| `ontograph_doris_*` | JDBC 尝试/执行/原始行数、取消次数、活动状态与耗时 |
| `ontograph_bolt_*` | 连接准入、未认证连接、结果额度与缓冲记录占用 |
| `hikaricp_*`、`jvm_*`、`http_server_requests_*` | 连接池、JVM 和 HTTP 请求的框架指标 |

`outcome` 包含 `success`、`invalid`、`busy`、`cancelled`、`timeout`、`result_limit`、`traversal_limit`、`doris_error`、`error`。REST 与 Bolt 在同一个 `GraphService` 边界统计一次，耗时包含编译、借连接、Doris 执行及结果组装，不包含 Bolt 值转换、驱动拉取或网络发送。进入该服务之前的请求解码/认证/映射读取失败不计入此查询指标；HTTP 状态另由框架指标记录。返回行数也不等于客户端实际消费行数。指标不使用图名、原始查询或参数作为标签。

详细阶段、工作量、取消与 Bolt 资源合同以及活跃摘要见[执行观测说明](docs/execution-observation.md)。`graphqueries` 只在独立回环运维端口提供，最多跟踪 128 个摘要，不含语句、参数、图名或结果值。

`GRAPH_SLOW_QUERY_THRESHOLD_MS` 默认为 1000，设为 0 关闭慢查询日志，负值启动失败。达到期限的成功或失败查询记录稳定的内部请求标识、映射版本、原始语句的 SHA-256 指纹、分阶段耗时、SQL/遍历计数、状态、行数及截断标记，不记录 Cypher 原文、绑定参数或返回值。相同原文指纹相同，字面量或空白变化也会改变指纹；它不是模板归一化或 SQL 执行计划标识。

当前未部署 Prometheus 服务、仪表盘或告警规则。Bolt 连接及结果缓冲指标已接通，尚无精确的网络缓冲字节或写阻塞专用指标。运维端口默认无认证且只监听回环，远程采集应通过明确的网络和认证部署方案接入；业务接口认证见[认证合同](docs/http-authentication.md)。

## 最短路径与距离

一般有界路径匹配使用 `MATCH p=(a:person)-[r:knows*1..5]->(b:person) RETURN p,r,length(p)`，也支持继续连接固定段 `-[e:created]->(c:software)` 或其他变长段；点标签和关系类型均可省略，例如 `MATCH p=(a)-[r*0..3]-(b) RETURN p,r`。无标签点按身份主标签枚举，关系类型省略时选择全部映射边，仍受类型数与全局种子预算约束。Frontier 保留各段变量和整条路径的用边历史，语义和边界见[功能合同](docs/variable-path.md)。以下 shortestPath 返回一条按跳数最短的路径，可投影距离和图对象，与所有路径枚举分开执行。

变长段支持关系类型选择和异构中间顶点，例如 `MATCH p=(a:person)-[r:knows|created*1..4]-(b:software) RETURN p,r`。终点标签只约束该段候选终点，每一跳仍须遵循所选关系映射的身份标签及方向；不会按源 ID 单独合并不同顶点类型。固定段同样支持 `:R|S` 类型选择。

两个端点可使用不同顶点标签，每个端点可用一个或多个映射属性的等值条件唯一定位。关系支持 `:R|S` 类型选择或省略类型（最多 32 种）、内联等值属性过滤、无向/出向/入向和 `*..N` 最大跳数（非负整数）。可组合返回 p、length(p)、nodes(p)、relationships(p)、端点对象和属性；当前不支持最小跳数、按权重最短路或最短路径上的 WHERE。

```cypher
MATCH (a:person {name:$fromName}), (b:person {name:$toName}),
      p = shortestPath((a)-[:knows*..5]->(b))
RETURN p, length(p) AS distance, nodes(p) AS vertices, relationships(p) AS edges
```

普通 `RETURN p` 或 `RETURN length(p)` 在给定方向和跳数范围内不可达时返回空行集。继续兼容 LDBC IC13 的不可达值表达式：

```cypher
MATCH (a:Person {id:$fromId}), (b:Person {id:$toId}),
      p = shortestPath((a)-[:KNOWS*]-(b))
RETURN CASE p IS NULL WHEN true THEN -1 ELSE length(p) END AS distance
```

上述 CASE 形式在两个已存在的端点无法连通时返回 `-1`。同一身份顶点沿用本组件零跳约定：距离为 0、路径一个点、边列表为空；端点不存在时返回空集，端点条件匹配多行返回 400。BFS 按标签、关系及方向分批查询 Doris，用 MIN_BY 选取真实前驱边，按需回填选中路径的属性。同长路径任选一条，不枚举全部最短路径。

预算位于 `graph.shortest`：默认执行 5 秒、访问顶点 100000、单层邻接 100000、批次 512，可通过 `GRAPH_SHORTEST_TIMEOUT_MS`、`GRAPH_SHORTEST_MAX_VISITED`、`GRAPH_SHORTEST_MAX_NEIGHBORS`、`GRAPH_SHORTEST_BATCH_SIZE` 调整。超时返回 504，数量超限返回 422，不返回残缺路径。未提供跨 SQL 快照；功能矩阵、回填变化检测、配置范围及验证见[最短路径合同](docs/shortest-path.md)。

## 复现验收

持续混合并发、连接轮换和资源回收按[持续负载验收方案](docs/sustained-load-acceptance.md)执行，需显式启用，不并入普通单测时长。现有单 FE 不支持的重启/主从切换验收已按要求暂停，见[已知问题](docs/known-issues.md)。

慢客户端、Doris 连接中断/丢包与恢复按[故障注入验收方案](docs/fault-injection-acceptance.md)执行。其中代理测试不影响共享 FE/BE，也不代表已验证 FE 进程重启或主从切换。网络不可用时，本地资源释放与服务器查询终止须分别判定。

`mvn test` 执行编译器单测。设置 `DORIS_TEST_URL` 为已有 Doris 的 JDBC 地址，并设置上述用户名和密码后，同一命令也执行真实数据库验收。测试会创建随机命名的样例库，验证点数、边数、一跳、两跳和平行边聚合，随后删除该库。验收账号需要具备相应的建库、建表、写入、查询和删除权限。

开发完成后的 LDBC 只读验收按[验收方案](docs/ldbc-snb-v1-acceptance.md)执行，七组小样本输入和完整预期结果见[结果对照文件](docs/ldbc-snb-v1-expected.json)。
