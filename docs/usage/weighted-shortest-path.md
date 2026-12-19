# 非负权最短路径

第一次使用可跟着 [Modern 成本示例](graph-analysis-quickstart.md#怎样按成本选路)创建 DECIMAL 成本视图，发布映射并核对路径结果。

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

## 从实例图发起查询

1. 执行返回顶点的查询，打开实例图，在“两点最短路径”中将路径目标切换为“最低总成本”。
2. 从画布选择起点和终点，设置方向、加权关系和成本属性。列表来自画布绑定的映射版本，实际列类型由服务端校验。Modern 样例的 weight 为 DOUBLE，使用前需将精确成本列映射为整数或 DECIMAL。
3. 查询结果显示精确总成本和跳数，可达时将路径追加到画布。展开详情可核对实际边、参数和输入摘要。不可达不会追加空批次。
4. 选择“交给查询编辑器保存”，从当前参数生成算法定义，再保存为查询。旧映射下的参数不能静默沿用于新版本。核对成本口径，更新 mappingVersion 后保存新修订，固定卡片也须显式换到该修订。

模型发布、资产检查和直接执行使用同一套端点与成本列规则。源端成本列变为浮点等不支持的类型时，即使映射版本不变也拒绝执行。原有保存问题的关闭依据见[VAL-016](../project/known-issues.md#val-016加权路径查询资产的公共依赖分析未接通)。

## 诊断与验收

执行摘要的原因码为 `WEIGHTED_DIJKSTRA`。指标 `ontograph.weighted.duration` 按 stage 区分加载（含元数据与顶点检查）、边权校验及摘要、邻接构建与搜索、路径回溯。四段只在完整搜索结束时成组记录，不可达时回溯记零。它们属于 execute 阶段，不能再与执行总时长相加。

投影、邻接索引、累计入队负载、最终结果分别应用公共单行和累计字节预算。实际允许的输入规模也受属性宽度影响。输入摘要使用长度前缀编码，升级前后的摘要不可直接比较。详见[阶段三算法验收](../testing/phase-3-analysis.md)。
