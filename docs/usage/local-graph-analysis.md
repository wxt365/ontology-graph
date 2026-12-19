# 有界共同邻居、Jaccard与依赖判环

阶段3C提供两个固定只读过程，REST和Neo4j Bolt驱动使用相同的Cypher及参数。输入来自已发布映射，工作台草稿不会生效；`elementId`必须使用本图查询返回的规范身份，不能用名称或源表ID代替。

## 共同邻居与Jaccard

```cypher
CALL algo.jaccard($options)
```

以`modern`图的首版Modern映射为例，比较marko和josh的软件出邻居：

```json
{
  "options": {
    "mappingVersion": 1,
    "pairs": [{
      "left": {"elementId": "bW9kZXJu/v:person:djE"},
      "right": {"elementId": "bW9kZXJu/v:person:djQ"}
    }],
    "relationshipTypes": ["created"],
    "direction": "OUT"
  }
}
```

结果每个输入节点对一行，保持输入顺序，重复对也不省略：

| 列 | 含义 |
| --- | --- |
| leftElementId / rightElementId | 规范比较端点身份 |
| leftNeighbors / rightNeighbors | 按完整主身份去重的邻居数 |
| commonNeighbors | 交集大小，精确整数 |
| unionNeighbors | 并集大小，精确整数 |
| jaccard | 交集数 / 并集数，0～1的数值；空并集为null |
| inputConsistency | 固定为MATERIALIZED_OBSERVATION |

方向`OUT`表示出邻居，`IN`表示入邻居，`BOTH`合并两个方向。平行边及重复物理行不增加邻居数；自环计入自身。不同标签的同源ID属于不同身份域；主/子标签共享身份时只计算一次。端点可额外指定`label`约束子标签成员，节点不存在或不满足该标签时整条失败。存在但没有所选关系的节点返回零邻居，不能把缺失节点解释为零度节点。

调用方必须列出候选节点对及非空关系类型，不进行全库节点对发现，也不返回共同邻居的业务属性。各邻居身份域在Doris执行原生键过滤、集合去重、交集连接和计数，Java合并各域的计数；复合键及LARGEINT不通过浮点、拼接字符串或公共字符串类型连接。该示例的共同数为1、并集数为2，Jaccard为0.5。空并集的null不是0，也不表示强相似。

## 有向诱导子图判环与拓扑排序

```cypher
CALL algo.cycleDetection($options)
```

```json
{
  "options": {
    "mappingVersion": 1,
    "vertices": [
      {"elementId": "bW9kZXJu/v:person:djE"},
      {"elementId": "bW9kZXJu/v:person:djI"},
      {"elementId": "bW9kZXJu/v:person:djQ"}
    ],
    "relationshipTypes": ["knows"]
  }
}
```

检查所选顶点及所选关系类型构成的**有向诱导子图**：只读取两端都在输入集合、且满足关系端点映射与主身份成员的边；保留孤立点、自环及不同身份的平行边。相同边身份的完全重复行去重，冲突端点使整条失败。输入顶点重复时先按原数量检查预算，再合并身份。

结果固定一行：

| 列 | 含义 |
| --- | --- |
| hasCycle | 是否有有向环 |
| cycle | 有环时的一条闭合GraphValue.Path证据；无环为null |
| topologicalOrder | 无环时覆盖全部输入身份的稳定拓扑序；有环为null |
| inputDigest | 请求内投影的`v1:`摘要，包含版本、映射、关系、顶点和真实边方向 |
| inputConsistency | 固定为MATERIALIZED_OBSERVATION |

证据路径包含规范点/边身份与标签，保留真实边方向，业务属性为空。REST返回图值JSON，Bolt驱动返回原生Path；拓扑序为elementId字符串列表。有环时不返回部分拓扑序，也不枚举全部环；无环结论基于完整有界投影，不使用“若干跳内未发现环”替代。

## 资源与一致性

配置前缀为`graph.local-analysis`，修改后重启生效。默认值面向交互式局部分析，不代表Doris源表的规模限制或已经验证的生产容量。

| 配置项 | 环境变量 | 默认值 | 允许范围 |
| --- | --- | ---: | --- |
| max-pairs | GRAPH_LOCAL_ANALYSIS_MAX_PAIRS | 128 | 1～512 |
| max-vertices | GRAPH_LOCAL_ANALYSIS_MAX_VERTICES | 512 | 1～1024 |
| max-neighbors | GRAPH_LOCAL_ANALYSIS_MAX_NEIGHBORS | 10000 | 1～1000000 |
| max-edges | GRAPH_LOCAL_ANALYSIS_MAX_EDGES | 20000 | 1～1000000 |
| timeout-ms | GRAPH_LOCAL_ANALYSIS_TIMEOUT_MS | 10000 | 100～120000毫秒 |

节点对和端点数量在去重前限制；Jaccard的每对左右端点分别计入max-vertices，判环按输入vertices数量计。max-neighbors限制每个比较端点在所有关系与身份域中的不同邻居总数；max-edges限制诱导投影边数。每次SQL使用额度加一探测，溢出返回422，不返回截断成功。取消和总期限覆盖元数据、SQL、排序、拓扑/DFS、摘要及结果检查；SQL还受公共执行超时约束。

身份输入、工作集和完整结果受`graph.query.max-row-bytes`、`max-result-bytes`保护，各SQL绑定受`max-final-parameters`保护，返回行数受`max-result-rows`保护。字节额度是保守估算，分别检查输入、SQL缓冲、工作集及最终输出，不是JVM堆的精确总占用。超时不自动重试。执行摘要的seeds表示已校验的不同端点，Jaccard的candidates表示尝试的节点对、neighbors表示各对左右两侧累计邻居观察量；判环的neighbors表示尝试纳入的诱导边。它们不是Doris扫描行数。资源和协议错误沿用[查询执行合同](query-admission.md)，失败不返回部分分析结果。

多条Doris SQL不共享源端时点快照。判环冻结本次实际读取到的有界投影后计算摘要与结论；相似度是各域只读集合计数的合并观察。源数据变化时，不同请求、节点对或SQL可观察到不同状态。`mappingVersion`只固定映射，`inputDigest`只标识这次判环投影，二者均不证明源端事务快照或长期不变。精确正确性验收应冻结业务输入。

## 工作台、资产与升级

在查询实例图下展开“共同邻居 / Jaccard · 依赖判环”。选择画布已加载的比较端点或诱导顶点，并显式选择关系。画布只提供身份候选，邻居和诱导边由服务端从Doris读取，不局限于画布已显示的边。默认不展开表单，不额外读取目录；结果独立展示，可导出当前成功结果或交给查询编辑器保存。

Jaccard资产参数类型为`JACCARD_OPTIONS`，判环为`CYCLE_OPTIONS`。必须是对应独立固定过程的唯一同名必填参数，并提供完整defaultJson；覆盖时替换整个options，不合并局部对象。保存和执行检查映射版本、身份/端点依赖及原生列类型；固定看板卡片沿用查询修订与口径确认规则。更换映射时须显式更新options.mappingVersion，并按检查结果确认依赖变化。

读取能力为`local-graph-analysis-assets-v1`。快照从算法资产或独立/固定卡片正文推导该要求，导入须显式确认；FILE及共享库门槛支持保留旧要求并追加该能力，普通启动不会自动提高持久门槛。升级前逐实例检查[运行能力](runtime-capabilities.md)，再按[读取门槛](metadata-reader-floor.md)、[FILE门槛](file-reader-floor.md)和[快照导入](snapshot-import-admission.md)流程操作。旧版本不应读取新参数格式。

实现及验收方法见[3C设计](../architecture/local-graph-analysis.md)与[专项验收](../testing/local-graph-analysis.md)。这两项交互式能力不包含全图WCC、PageRank、社区发现或异步图算法作业。
