# 图算法对标与候选范围

2026-12-14 功能设计评审。当前组件以 Doris 只读查询为主，已定义有界路径匹配和按跳数求一条最短路径。阶段 2 验收查询实例的多节点路由与故障恢复。下表按用户能取得的结果对标，新增项作为后续评审候选。[当前最短路径合同](../usage/shortest-path.md) · [有界路径匹配](../usage/variable-path.md) · [高可用范围](phase-2-ha.md)

## 与 PuppyGraph 的能力对照

| 算法与 PuppyGraph 执行位置 | 用户得到什么 | 本项目覆盖与差距 |
|---|---|---|
| BFS，单 Leader | 指定终点时返回一条最少跳数路径，省略终点时可返回从起点到每个可达点的最短路径 | 已覆盖双端点、一条最短路径，并支持从工作台选点。单源到所有可达点仍需专门定义结果与预算。 |
| Connected Component Finding，分布式 | 从一个或多个起点出发，给每个可达点返回距最近起点的最少跳数 | 有界匹配可以回答部分可达性问题。多起点去重、逐点最小距离及结果完整性值得单列为候选。 |
| Dijkstra、Bellman-Ford、Delta-Stepping、Johnson、Yen’s K-Shortest Paths，单 Leader | 加权最短路径、全点对路径或 K 条候选路径，取决于过程 | 当前边属性可用于过滤。按总成本选路、全点对及 K 条路径均需要新增合同。 |
| Cycle Detection，单 Leader | 判断子图是否有有向环，或枚举简单环 | 当前可用有界模式匹配特定长度的闭合路径。全子图判环、简单环约束及重复环的计数口径另行设计。 |
| Weakly Connected Components，分布式 | 忽略方向，为每个点返回所属连通分量 | 一个分量可以包含多个起点均未访问的点和孤立点。当前逐次点选与路径查询没有全图分量输出合同。 |
| PageRank、标签传播，分布式；Leiden、Louvain 随图规模切换执行方式 | 返回节点排名或社区归属 | 属于全图分析候选。需要定义输入图、迭代预算、收敛条件及结果规模，再选择执行设施。 |
| 中介中心性、接近中心性、节点相似度、Gremlin LocalPageRankProgram，单 Leader | 按指定算法返回节点评分或相似度 | 当前的统计聚合和看板可以展示查询结果。这些算法本身尚无对应的计算合同。 |

执行位置依据 [PuppyGraph 算法总览](https://docs.puppygraph.com/graph-algorithms/)。可达性、连通分量及路径输出分别见 [Connected Component Finding](https://docs.puppygraph.com/graph-algorithms/connected-component-finding/)、[WCC](https://docs.puppygraph.com/graph-algorithms/weakly-connected-components/)、[BFS](https://docs.puppygraph.com/graph-algorithms/breadth-first-search/) 和 [Dijkstra](https://docs.puppygraph.com/graph-algorithms/dijkstra/)。

## 建议先评估的两个场景

1. **多起点影响范围。** 输入一组起点、关系类型、方向和最大跳数，返回每个可达点及其距最近起点的跳数。建议首版把起点自身计为零跳，按稳定顶点身份去重。可用现有 Doris 邻接读取做多源 BFS，沿用关系方向、身份子标签和取消合同。验收用两家供应商都能到达同一仓库的静态图，两条路径分别长 2 跳和 3 跳，期望仓库仅出现一行、距离为 2。再检查平行边、自环、零跳及超预算失败。先对照小图上的独立逐源 BFS，再比较批量遍历与逐起点查询的数据库往返次数。
2. **双端点非负权最短路径。** 输入起终点、关系范围和成本属性，返回一条路径、各边身份及总成本。建议独立于现有按跳数最短的接口，先限定为权重已验证非空、非负的输入范围，并定义验证成本、数值精度和无效权重错误。验收用 A→C 成本 10、A→B 成本 2、B→C 成本 3 的图：最少跳数返回直达边，最低成本返回经 B 的路径及总成本 5。再测零权边、负权、缺失权重、等价路径和不可达端点。

## 执行和缓存边界

PuppyGraph 的单 Leader 算法按所选标签和关系类型加载子图，每个 Leader 可缓存这份输入。起点、终点或跳数可以缩小计算结果，却不会据此缩小加载范围。其文档分别定义了缓存占用和并发加载预算，算法运行时的工作内存还需另外估算。[官方子图内存与缓存说明](https://docs.puppygraph.com/graph-algorithms/#memory-and-caching-for-single-leader-node-algorithms)

本项目优先评估按需从 Doris 分层读取的方案。若重复算法调用确有加载瓶颈，再比较预加载子图：以同一静态输入核对结果，记录首次加载与复用耗时、Doris 读取量、并发峰值内存及源数据变更可见时间。测试分别计入输入子图、算法工作集和输出；超出工作预算返回失败，不能把中途停搜解释为不可达。阶段 2 继续按关闭共享缓存验收。[查询加速与缓存设计](query-acceleration.md)
