# Cypher 查询与结果

先按[快速开始](../../README.md#快速开始)加载 Modern 示例。工作台、REST 与 Bolt 共用查询语法。下文的命令均在仓库根目录执行。

## 表与属性图的映射

JSON 映射指定点、边的源表或视图、ID 列、边端点和属性列。每种标签内的 ID 应唯一且非空。基本示例采用字符串单列键。也支持 1～8 分量的 `idColumns/srcColumns/dstColumns`，各端点与对应点键逐位置类型一致。配置、身份编码和示例见[复合键合同](composite-keys.md)。

## 命令行查询

如果只需要验证映射和查询，可以跳过服务启动，直接指定映射文件。配置与服务相同的 Doris 环境变量后执行下列命令。

```sh
mvn compile exec:java -Dexec.args='examples/modern/schema.json "MATCH (n:person) RETURN n.name ORDER BY n.name"'
```

## 过滤、聚合与分页

下面的查询用年龄和关系权重筛选 marko 认识的人。

```cypher
MATCH (:person {name:'marko'})-[r:knows]->(p:person)
WHERE p.age >= 30 AND r.weight > 0.5
RETURN p.name, r.weight
```

`WHERE` 支持点或边属性的 `=`、`<>`、`<`、`<=`、`>`、`>=` 比较，`IN`、`IS NULL`、`IS NOT NULL`，以及 `AND`、`OR`、`NOT` 和括号。默认优先级为 `NOT > AND > OR`，保留 Doris 的 SQL 三值逻辑，空属性不会被当成 false 或空字符串。值按参数绑定，`IN []` 为恒假。

当前支持出向、入向和无向的固定路径、有界变长及混合路径、多模式/连续 MATCH 与共享变量、点属性等值匹配、点边属性投影、`COUNT(*)`、点/边/属性计数及去重计数、`SUM/AVG/MIN/MAX`、`RETURN DISTINCT`、排序和 `SKIP/LIMIT`。不含列表量词的固定路径合计不超过三跳时使用单条 SQL，身份键锚定的4～8跳单固定链也可使用单条SQL，条件见下文；其余含变长或更深组合按[Frontier 合同](variable-path.md)执行。排序支持属性或返回别名、`ASC`、`DESC` 和 `toInteger`。使用 DISTINCT 时仅允许按已返回的标量属性或别名排序。普通查询默认最多返回 100,000 行，可通过 `graph.query.max-result-rows`（环境变量 `GRAPH_QUERY_MAX_RESULT_ROWS`）调整，重启生效。配置范围和保护规则见[结果行数上限](query-result-limits.md)。映射与示例见 [schema.json](../../examples/modern/schema.json)。

```cypher
MATCH (n:person)
WHERE n.name IN $names OR (n.age IS NOT NULL AND NOT n.age < $minimumAge)
RETURN DISTINCT n.name AS name
ORDER BY name SKIP 1 LIMIT 20
```

`names` 可绑定一维数值/字符串列表，`minimumAge` 绑定标量。单个 IN 列表默认最多 1000 项，可通过 `graph.query.max-list-values`（环境变量 `GRAPH_QUERY_MAX_LIST_VALUES`，范围 1～4096）调整并重启生效。不能包含 null、布尔值、嵌套列表或映射。普通属性比较只接受标量。输入谓词（含全部量词）最多绑定 4096 个值，语法最多 8192 个单元、32 层结构嵌套。Frontier 内部 ID 参数另受遍历预算约束。`SKIP` 必须为非负 64 位整数，与实际 LIMIT 之和也不能溢出。未指定排序的分页不承诺稳定顺序。上述过滤、聚合、去重、排序及分页均下推 Doris。AVG/MIN/MAX 在没有非空输入时返回 null，SUM 保留空输入返回 0 的合同。

## 顶点、边和路径的返回格式

```cypher
MATCH p=(a:person {name:'marko'})-[r:knows]->(b:person)
RETURN a, r, b, p, b.age AS age
ORDER BY b.name
```

`RETURN a`、`RETURN r` 返回完整映射属性，`MATCH p=... RETURN p` 返回固定路径，也支持单节点零跳路径。对不含列表量词的普通固定路径，所有模式关系段合计不超过三跳时，在同一条 Doris SQL 中取回所有字段，由 Java 组装结果。身份键锚定的4～8跳单固定链同样可由一条SQL取回；其余更深固定链和固定/变长混合链使用[Frontier 执行器](variable-path.md)，按标签批量回填最终路径属性。返回元素、路径可与属性、聚合一起使用。不能直接对图对象排序，应指定属性。

HTTP 的 `rows` 单元格包含带 `type` 的对象：顶点为 `{"type":"vertex","elementId":"...","id":"v1","labels":["person"],"properties":{...}}`。边为 `{"type":"edge","elementId":"...","id":"e7","label":"knows","source":"...","target":"...","properties":{...}}`。路径为 `{"type":"path","vertices":[...],"edges":[...]}`。路径中的顶点和边按遍历顺序排列，边端点始终保留源数据的真实方向。空属性从图对象中省略，单独投影空属性仍返回 null。

Neo4j Java 驱动可用 `record.get("a").asNode()`、`record.get("r").asRelationship()`、`record.get("p").asPath()` 读取。使用 `elementId()` 作为身份。旧的整数 `id()` 只在当前 RUN 的结果内分配，不具有跨查询稳定性。稳定字符串身份由图名称、点/边种类、身份标签和源 ID 无损编码构成，源 ID 相同时不同图和不同标签仍可区分。源键和身份映射不变时，重启后身份不变。显式查询身份子标签时返回子标签和主标签，未主动补查其他标签或主标签额外属性。

## 多模式与列表量词

支持逗号多模式、连续 MATCH 及共享点/边/关系列表变量，各模式可独立返回路径。共享点按身份标签和原生 ID 连接。同一 MATCH 的模式间边不复用，不同 MATCH 可以复用。WHERE 也支持属性间比较。全局聚合/分页、预算及映射投影边界见[多模式合同](multi-pattern.md)。

WHERE 支持 ALL/ANY/NONE/SINGLE，对变长关系列表、`nodes(p)`、`relationships(p)` 求值，并支持 `length(p)` 条件。规则在完整候选上由 Doris 判断，保留空列表与 null 的三值语义。包含量词的查询统一使用有界 Frontier。支持范围、局部变量、输入与成员预算见[列表规则合同](list-predicates.md)。

无标签图对象投影按标签分列保留各自 ID 和属性的 JDBC 类型，最多生成 2048 个扁平投影列。独立跨标签属性投影、过滤和排序仍依赖 Doris 的 UNION 公共类型规则，尚未实现完整 Cypher 异构类型语义。最短路径已支持路径对象、点/边列表、距离和端点属性，支持范围见[最短路径合同](shortest-path.md)。

编码依据 [Bolt 图结构规范](https://neo4j.com/docs/bolt/current/bolt/structure-semantics/)中的 5.0 Node、Relationship 和 Path 定义。当前仍仅开放自动提交查询。

## 最短路径与距离

一般有界路径匹配使用 `MATCH p=(a:person)-[r:knows*1..5]->(b:person) RETURN p,r,length(p)`，也支持继续连接固定段 `-[e:created]->(c:software)` 或其他变长段。点标签和关系类型均可省略，例如 `MATCH p=(a)-[r*0..3]-(b) RETURN p,r`。无标签点按身份主标签枚举，关系类型省略时选择全部映射边，仍受类型数与全局种子预算约束。Frontier 保留各段变量和整条路径的用边历史，语义和边界见[功能合同](variable-path.md)。以下 shortestPath 返回一条按跳数最短的路径，可投影距离和图对象，与所有路径枚举分开执行。

变长段支持关系类型选择和异构中间顶点，例如 `MATCH p=(a:person)-[r:knows|created*1..4]-(b:software) RETURN p,r`。终点标签只约束该段候选终点，每一跳仍须遵循所选关系映射的身份标签及方向。不会按源 ID 单独合并不同顶点类型。固定段同样支持 `:R|S` 类型选择。

两个端点可使用不同顶点标签，每个端点可用一个或多个映射属性的等值条件唯一定位。关系支持 `:R|S` 类型选择或省略类型（最多 32 种）、内联等值属性过滤、无向/出向/入向和 `*..N` 最大跳数（非负整数）。可组合返回 p、length(p)、nodes(p)、relationships(p)、端点对象和属性。当前不支持最小跳数、按权重最短路或最短路径上的 WHERE。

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

上述 CASE 形式在两个已存在的端点无法连通时返回 `-1`。同一身份顶点沿用本组件零跳约定：距离为 0、路径一个点、边列表为空。端点不存在时返回空集，端点条件匹配多行返回 400。BFS 按标签、关系及方向分批查询 Doris，用 MIN_BY 选取真实前驱边，按需回填选中路径的属性。同长路径任选一条，不枚举全部最短路径。

预算位于 `graph.shortest`：默认执行 5 秒、访问顶点 100000、单层邻接 100000、批次 512，可通过 `GRAPH_SHORTEST_TIMEOUT_MS`、`GRAPH_SHORTEST_MAX_VISITED`、`GRAPH_SHORTEST_MAX_NEIGHBORS`、`GRAPH_SHORTEST_BATCH_SIZE` 调整。超时返回 504，数量超限返回 422，不返回残缺路径。未提供跨 SQL 快照。功能矩阵、回填变化检测、配置范围及验证见[最短路径合同](shortest-path.md)。

## 身份键锚定的深固定链

单个固定模式的4～8跳链，在首端或尾端内联等值条件覆盖该顶点全部原生身份键列、全部顶点标签明确、各段为单一明确关系类型且不含列表量词时，由Doris一次完成连接。普通非身份属性条件（如name）不视为唯一锚点。超过遍历最大跳数或超过8跳时仍走Frontier，不自动放宽上限。

该策略的诊断为`mode=sql`、`reason=ANCHORED_FIXED_SQL`。沿用`graph.traversal.timeout-ms`总执行期限及普通SQL期限中的较小值，并执行结果行数和字节预算；没有Java逐层状态，Frontier的种子、状态和邻接数量预算不适用于这条SQL。Doris内部中间连接规模也不等于JDBC返回行数，需结合源端资源治理。图值、方向、平行边和路径用边不重复等语义沿用普通固定路径SQL。

## 多起点影响范围过程

`CALL algo.reachability($options)`使用独立的options对象，返回可达身份、最近跳数及一个稳定来源。受限语法、映射版本、输入/结果合同、预算和REST/Bolt示例见[多起点影响范围](multi-source-reachability.md)。普通MATCH的标量/列表参数合同不变；过程不支持组合RETURN、YIELD或LIMIT。

## 非负权最短路径过程

`CALL algo.weightedShortestPath($options)` 在一种关系上返回总成本最低的一条路径。必须指定映射版本、端点、方向和成本属性。权重只接受非负整数或支持的 DECIMAL，用十进制字符串返回精确总成本。输入约束、不可达结果及查询资产见[非负权最短路径](weighted-shortest-path.md)。

## 局部关系分析过程

`CALL algo.jaccard($options)`返回指定节点对的共同邻居、并集及Jaccard；`CALL algo.cycleDetection($options)`在显式顶点的有向诱导子图上返回一条闭合证据或完整拓扑序。两者均要求非空关系集合及映射版本，不组合MATCH、RETURN、YIELD或LIMIT；REST/Bolt、专用资产参数、预算及工作台入口见[3C使用合同](local-graph-analysis.md)。

## 异步弱连通分量作业

Bolt 客户端用 `CALL algo.wccSubmit($options)` 提交作业，经 `wccStatus`、`wccResults`、`wccCancel` 查询状态、分页读取或取消。Bolt 连接需指向作业所属实例。REST 使用工作台的独立分析接口。参数、作业归属与恢复规则见[异步 WCC](asynchronous-wcc.md)。
