# 非负权最短路径

阶段3B提供固定过程`CALL algo.weightedShortestPath($options)`，只使用Apache Doris作为图数据源。它在请求内完整读取所选关系的端点、边身份和权重，先校验全部有效边，再使用Dijkstra计算一条总成本最低的路径。

```cypher
CALL algo.weightedShortestPath($options)
```

参数示例：

```json
{"mappingVersion":1,"source":{"elementId":"<图内顶点elementId>"},"target":{"elementId":"<图内顶点elementId>"},"relationshipType":"depends_on","direction":"OUT","weightProperty":"cost"}
```

`source`和`target`可带映射子标签`label`。`direction`支持`OUT`、`IN`和`BOTH`；IN/BOTH遍历时，返回边仍保留源表的真实方向。权重只允许整数和精度不超过38、scale不超过18的DECIMAL，必须非负；空值、文本、浮点和负数都会使整条请求失败。即使负权边与起点不连通，也会在搜索前被发现。

返回列固定为`path`、`totalCost`、`found`、`inputDigest`、`inputConsistency`。可达时返回实际路径、精确十进制成本字符串、`found=true`；不可达时返回一行空路径/空成本和`found=false`。起点与终点相同返回零成本单顶点路径。平行边按边身份分别参与计算，等成本时按规范顺序稳定保留前驱。

`inputConsistency`固定为`MATERIALIZED_OBSERVATION`，表示结果基于本次请求完整物化的输入图。它不代表Doris多表在同一时点快照，也不提供跨请求缓存或重启恢复。`inputDigest`覆盖映射版本、关系/方向/权重属性、规范顶点身份、边身份、真实端点和精确权重。

服务使用共享查询额度和一条Doris业务连接，输入、权重校验、Dijkstra、路径回溯和结果组装共用一个总期限。默认预算如下：

| 配置 | 默认值 | 作用 |
| --- | ---: | --- |
| `graph.weighted-shortest-path.max-vertices` | 100000 | 请求内顶点投影上限 |
| `graph.weighted-shortest-path.max-edges` | 200000 | 请求内有效边投影上限 |
| `graph.weighted-shortest-path.max-queue-entries` | 200000 | Dijkstra队列上限 |
| `graph.weighted-shortest-path.max-cost-digits` | 128 | 累计成本有效数字保护 |
| `graph.weighted-shortest-path.timeout-ms` | 10000 | 3B总执行期限 |

超出预算、取消、超时、端点缺失、源数据冲突或权重非法都会整条失败，不返回部分路径。当前不支持负权、全部最短路径、K条路径、全点对路径或跨关系成本换算。

查询资产使用独立的`WEIGHTED_PATH_OPTIONS`参数类型，读取能力为`weighted-path-assets-v1`，不复用`REACHABILITY_OPTIONS`。REST和Bolt共用同一过程、列序、执行额度和取消上下文。

功能验收覆盖直达高成本与多跳低成本、平行边、不可达、精确DECIMAL成本及不连通负权边。真实Doris测试类为`WeightedShortestPathDorisTest`。
