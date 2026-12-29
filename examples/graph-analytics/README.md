# 图聚合分析示例

示例映射使用 `internal.graph_demo`。如建表时使用其他库名，发布前请修改所有顶点和边的 `database`。

六份Cypher模板和只读报告脚本使用已有查询接口，口径、零度补齐及限制见[使用说明](../../docs/usage/graph-analytics.md)。

文件：

- `doris.sql`：6个顶点、6条不同映射边；额外包含重复物理行及2条悬空边。
- `schema.json`：person/artifact顶点及knows/uses边映射。
- `queries.json`：完整顶点清单、出/入/无向聚合、两种关系分布。
- `report.py`：按完整身份补零及核对完整性，只读、不重试。
- [静态预期](../../docs/testing/graph-analytics-cases.json)：逐节点7项计数及关系分布。

只在明确可丢弃的测试库装入`doris.sql`，再使独立测试服务连接该库。该文件包含固定表名，不直接在业务库运行，不新建或重启Doris进程。

图首次发布可使用已有HTTP认证，`GRAPH_URL`为该独立服务地址：

```sh
curl --fail --user "$GRAPH_HTTP_USER" --request PUT \
  "$GRAPH_URL/graphs/analytics/schema?expectedVersion=0" \
  --header 'Content-Type: application/json' \
  --data-binary @examples/graph-analytics/schema.json
```

curl仅传用户名时交互输入HTTP密码；报告脚本从`GRAPH_HTTP_USER`及`GRAPH_HTTP_PASSWORD`读取凭据，勿把真实密码写入示例或提交记录。

```sh
python3 examples/graph-analytics/report.py --url "$GRAPH_URL" --graph analytics \
  > target/analytics-report.json
```

静态输入预期：`vertexCount=6`、`edgeCount=6`、`selfLoops=1`。person:A的出度4、入度2、总度6、无向关联边5、不同无向邻居3；person:D和artifact:Z保持零度。person:B与artifact:B的业务ID相同，报告中仍是两个节点。

按其他数据模型调整时，显式替换模板中的关系名，并同步报告中对应的关系分布键；完整清单与分组模板保留无LIMIT/SKIP形式。模板可保存为参数定义为空对象的查询资产，既有看板只执行单份查询，不自动执行Python补零脚本。

自动验收使用随机Doris测试库及临时HTTP服务，见[检查指南](../../docs/testing/checks.md#图聚合分析模板)。不需要为示例启动另一套Doris。
