# OntoGraph

**用 Cypher 直接查询 Apache Doris 中的关系数据。**

OntoGraph 是专为 Apache Doris 设计的只读属性图引擎。把现有表或视图映射为点、边和属性，就能在浏览器中探索关系，也可以通过 REST 或 Neo4j 驱动查询。业务数据留在 Doris，无需同步到另一套图数据库。

[快速开始](#快速开始) · [图工作台](#图工作台) · [Cypher 参考](docs/usage/query-reference.md) · [REST 与 Bolt](docs/usage/service-reference.md) · [图分析入门](docs/usage/graph-analysis-quickstart.md) · [参与开发](#参与开发)

## 从一个问题开始

**Marko 认识的人创建了哪些软件？** 在 [Modern 示例](examples/modern/schema.json)中，`knows` 连接两个人，`created` 连接人员和软件。沿这两条边就能找到答案。

```cypher
MATCH (:person {name:'marko'})-[:knows]->(friend:person)-[:created]->(s:software)
RETURN friend.name AS creator, s.name AS software
ORDER BY software
```

| creator | software |
| --- | --- |
| josh | lop |
| josh | ripple |

这条查询会编译成一条 Doris SQL。表名、连接键和属性列只需在映射中定义一次。比如 `friend.name` 对应 `people.full_name`，而 `s.name` 对应 `software.title`。

## 快速开始

准备一个可访问的 Apache Doris 实例、MySQL 命令行客户端、JDK 21、Maven 和 Node.js 22.12+。示例在 Doris 4.1.5 上验证过。单机默认把映射和工作台元数据存到本地文件，无需额外的元数据库。

### 1. 加载示例数据

```sh
git clone https://github.com/wxt365/ontology-graph.git
cd ontology-graph
```

将 `127.0.0.1:9030` 换成 Doris FE 的 MySQL 协议地址，将 `demo_loader` 换成有建库、建表和写入权限的账号。以下命令会创建独立示例库并执行[建表和数据脚本](examples/modern/doris.sql)。如果另选库名，请同步更新 JDBC 地址和示例映射中每个 `database`。

```sh
mysql -h 127.0.0.1 -P 9030 -u demo_loader -p -e 'CREATE DATABASE graph_demo'
mysql -h 127.0.0.1 -P 9030 -u demo_loader -p graph_demo < examples/modern/doris.sql
```

### 2. 启动服务

Maven 会将工作台一起打进 JAR。将 `demo_reader` 换成可以读取示例表及其列信息的 Doris 账号，连接地址和库名与上一步保持一致。

```bash
mvn package
export GRAPH_JDBC_URL='jdbc:mysql://127.0.0.1:9030/graph_demo'
export GRAPH_USER='demo_reader'
printf '请输入 Doris 密码 '
read -rs GRAPH_PASSWORD
printf '\n'
export GRAPH_PASSWORD
java -jar target/doris-graph-0.1.0-SNAPSHOT.jar
```

默认仅监听本机。只需要 API 时，用 `mvn package -DskipWorkbench` 构建，无需 Node.js。

### 3. 发布图映射

在仓库根目录另开一个终端。先确认就绪检查返回 `{"status":"UP"}`，再将四张表映射到名为 `modern` 的图。每个顶点和边都要分别指定 `catalog`、`database`、`table`，单库也一样。见[三段表名填写规则](docs/usage/doris-multi-database.md#映射时怎样填写完整表名)。

```sh
curl -sS http://127.0.0.1:8081/actuator/health/readiness

curl -sS -X PUT 'http://127.0.0.1:8080/graphs/modern/schema?expectedVersion=0' \
  -H 'Content-Type: application/json' \
  --data-binary @examples/modern/schema.json
```

首次发布成功后，响应中的 `version` 为 `1`，`schema` 包含已发布的映射。`expectedVersion=0` 可防止覆盖已有映射。若收到 HTTP 409，请先[查看当前版本](docs/usage/schema-versions.md)。

### 4. 运行查询

打开[图工作台](http://127.0.0.1:8080/workbench/)，选择 `modern` → **Cypher 查询**，粘贴[开头的查询](#从一个问题开始)并执行。也可以用 REST 绑定参数 `$name`。

```sh
curl -sS http://127.0.0.1:8080/graphs/modern/query \
  -H 'Content-Type: application/json' \
  --data '{
    "cypher": "MATCH (:person {name:$name})-[:knows]->(friend:person)-[:created]->(s:software) RETURN friend.name AS creator, s.name AS software ORDER BY software",
    "parameters": {"name": "marko"}
  }'
```

```json
{
  "version": 1,
  "columns": ["creator", "software"],
  "rows": [["josh", "lop"], ["josh", "ripple"]],
  "truncated": false
}
```

使用 Neo4j 驱动时，连接 `bolt://127.0.0.1:7687`，指定 `database="modern"`，通过 `session.run()` 执行查询。当前支持 Bolt 5.0 自动提交只读查询。详见 [Python 和 Java 接入示例](docs/usage/service-reference.md#neo4j-驱动接入)。

## 图工作台

想看清两行结果之间的联系，可以让查询返回完整路径，再切换到**实例图**。

```cypher
MATCH p=(:person {name:'marko'})-[:knows]->(friend:person)-[:created]->(s:software)
RETURN p
```

两条路径共用 `marko → josh` 这条边，画布上会看到 **4 个点、3 条边**。选中节点可以查看属性、展开邻居或查找两点间的最短路径。

继续使用这 6 个点，按[图分析入门](docs/usage/graph-analysis-quickstart.md)查两跳影响范围、比较共同邻居、检查环路、计算弱连通分量，再用独立的成本视图查加权最短路径。

[团队协作示例](examples/collaboration/README.md)在此基础上加入团队、项目、版本和问题。下图展示了如何把人员表的 `full_name` 列映射为 `person.name`，并用中文标注业务关系。

![OntoGraph 图工作台中的团队协作模型，右侧显示人员表的身份键和属性映射](docs/images/workbench-model.png)

## 查询如何执行

| 查询模式 | 执行方式 |
| --- | --- |
| 固定路径，合计不超过 3 跳；或符合[身份键锚定条件](docs/usage/query-reference.md#身份键锚定的深固定链)的 4～8 跳单链 | 编译成一条 Doris SQL，由 Doris 执行连接、过滤、聚合和排序 |
| [有界变长路径、深层路径](docs/usage/variable-path.md)或[列表量词](docs/usage/list-predicates.md) | 引擎逐层维护待扩展的点和路径，分批向 Doris 查询下一跳 |
| [多起点影响范围](docs/usage/multi-source-reachability.md) | 多源BFS返回范围、最近距离及稳定来源；工作台支持多选起点、结果导出、保存查询及看板复用 |
| [非负权最短路径](docs/usage/weighted-shortest-path.md) | 校验所选关系的全部有效权重，用 Dijkstra 找到一条总成本最低的路径 |
| [共同邻居/Jaccard、依赖判环](docs/usage/local-graph-analysis.md) | 显式节点对或有界诱导子图；集合计数下推Doris，完整投影上判环并返回证据或拓扑序 |
| [异步 WCC](docs/usage/asynchronous-wcc.md) | 完整有界投影上计算弱连通分量，支持后台作业、状态持久化、分页结果及导出 |
| [按跳数求最短路径](docs/usage/shortest-path.md) | 用广度优先搜索返回一条跳数最少的路径 |

当前支持 [Cypher 子集](docs/usage/query-reference.md)，不支持图数据写入或显式事务。多次 SQL 查询之间没有统一快照。

阶段二研发与本轮指定的本机Docker模拟验收已完成，覆盖节点故障恢复、入口切换、PostgreSQL同步主备重建回切及固定新旧版本升级/回退。最终产物通过SF1五类只读查询的单实例、三实例与N−1三个60秒窗口，非预期错误为0；本轮未运行一小时测试。物理跨主机和生产SLO仍须按目标部署验收，完整结果与历史长稳范围见[功能范围](docs/project/project-status.md#阶段二本轮交付结论)和[已知问题](docs/project/known-issues.md)。

## 文档

[完整文档索引与目录说明](docs/README.md)

- **架构与规划** · [总体设计](docs/architecture/ontology_graph_bridge.md) · [阶段三图算法规划](docs/architecture/graph-algorithm-scope.md) · [多起点影响范围设计](docs/architecture/multi-source-reachability.md)
- **同一 Doris 实例多库建图** · [启用和示例](docs/usage/doris-multi-database.md) · [跨 Catalog 设计](docs/architecture/doris-multi-database.md) · [验收及限制](docs/testing/doris-multi-database.md)
- **阶段二验收** · [跨主机、N−1容量、主备切换与版本升级回退](docs/testing/phase-2-ha-acceptance.md)
- **阶段三推进** · [3A容量验收](docs/testing/phase-3a-capacity.md) · [3B非负权最短路径](docs/usage/weighted-shortest-path.md) · [3C相似度与判环](docs/usage/local-graph-analysis.md) · [3D异步WCC](docs/usage/asynchronous-wcc.md) · [算法验收](docs/testing/phase-3-analysis.md)
- **接入自己的数据** · [从表创建映射](docs/usage/source-mapping-builder.md) · [复合键](docs/usage/composite-keys.md) · [数据质量检查](docs/usage/data-quality.md) · [版本与回滚](docs/usage/schema-versions.md)
- **探索与分享** · [工作台指南](docs/usage/workbench.md) · [保存查询](docs/usage/query-assets.md) · [结果导出](docs/usage/result-export.md) · [数据看板](docs/usage/dashboards.md)
- **图分析模板** · [入度、出度、不同邻居及关系分布](docs/usage/graph-analytics.md) · [可运行示例](examples/graph-analytics/README.md)
- **排障与升级** · [常见问题](docs/usage/service-reference.md#常见问题排查) · [运行实例预检](docs/usage/runtime-capabilities.md) · [快照导入与恢复](docs/usage/snapshot-import-admission.md)
- **部署与运维** · [配置文件](src/main/resources/application.yml) · [并发与连接池配置](docs/usage/resource-budgets.md#连接线程与查询并发) · [认证](docs/usage/http-authentication.md) · [资源限制](docs/usage/resource-budgets.md) · [监控](docs/usage/execution-observation.md) · [共享元数据](docs/usage/shared-metadata.md)

## 参与开发

欢迎在 [Issues](https://github.com/wxt365/ontology-graph/issues) 报告问题，也欢迎提交 Pull Request。报告查询问题时，请附上 Doris 版本、脱敏后的最小映射、Cypher、预期结果和实际结果。

[后端](docs/architecture/backend-packages.md)使用 Java 21 和 Spring Boot，[工作台](frontend/)使用 React 和 TypeScript。安装 Python 3.11 或以上版本后，可在仓库根目录运行不依赖 Doris 的基础检查。

```sh
(cd frontend && npm ci --no-audit --no-fund)
python3 tools/check.py --groups format,frontend,unit
```

真实 Doris 集成测试、浏览器测试和元数据库测试见[测试指南](docs/testing/checks.md)，规模与并发测试见[性能验收](docs/testing/performance-acceptance.md)。

## 许可证

本项目采用 [Apache License 2.0](LICENSE)。工作台保留 [CodeMirror](frontend/public/CodeMirror-MIT.txt) 和 [Ontology Playground](frontend/public/Ontology-Playground-MIT.txt) 的许可声明。
