# 从画布查询两点最短路径

更新日期：2026-12-11。已接入图结果的身份端点选取、最短路径查询和独立画布批次。算法、同长任选、零跳及读取一致性沿用[最短路径执行合同](shortest-path.md)，画布上限与批次来源沿用[邻居探索合同](neighbor-exploration.md)。

画布选择“最低总成本”时使用[加权路径过程](weighted-shortest-path.md#从实例图发起查询)。以下接口只处理按跳数选路。

## 接口

`POST /workbench/api/graphs/{graph}/exploration/path`，沿用现有工作台HTTP认证、严格JSON、最多1 MiB请求体：

```json
{
  "mappingVersion":1,
  "start":{"elementId":"起点完整身份","label":"可选主/子标签"},
  "finish":{"elementId":"终点完整身份","label":"可选主/子标签"},
  "direction":"OUT",
  "relationshipTypes":["R","S"],
  "maxHops":5
}
```

mappingVersion为正整数；start、finish及各自elementId必填。端点身份规范、键范围和图隔离沿用[节点定位](element-lookup.md)，无需公开身份列为业务属性，也不接受用户SQL或伪造属性谓词。可选label必须属于该身份主标签；子标签端点同时验证主标签存在及成员资格。

direction必须为OUT、IN或BOTH，拒绝数字枚举；maxHops必填，范围0～2147483647。relationshipTypes省略或空数组表示全部映射边，最多32种；未知/重复类型拒绝，全部映射边超过32时要求缩小筛选。没有关系时仍可查询同身份端点的零跳，不凭筛选能否扩展推断端点不存在。

成功返回现有Result形状，columns=["path","hops"]，rows最多一行，truncated=false。path.vertices按本次遍历顺序，path.edges保持真实source/target；hops为边数。寻找一条**按跳数最短**的路径，不按权重属性最小化，不枚举全部最短路径。同长路径可任选一条，不保证跨运行选择稳定。两端同身份返回零跳、一个起点投影顶点和空边列表；不同标签但共享身份也适用，零跳点属性采用所选起点标签。

已存在端点在方向/关系/最大跳数内不可达时返回200空行，不是错误，也不产生空路径对象。端点消失或不是所选子标签成员返回404 ELEMENT_NOT_FOUND；端点源身份重复返回502 DORIS_ERROR，不任选一条。版本前提不满足返回409 VERSION_CONFLICT；非法身份/条件400 INVALID_EXPLORATION_REQUEST，JSON字段/类型400 INVALID_JSON，超大正文413，访问/邻接超预算422 TRAVERSAL_LIMIT，结果负载超预算422 RESULT_LIMIT，执行超时504。不能将预算中止当作不可达。

## 执行、取消和资源

服务读取当前映射并核对版本，再将端点elementId解码为完整原生键。依据当前Doris元数据校验各分量并参数绑定；起终点种子SQL最多返回两行，使用原生逐分量比较，不把复合身份拼成字符串列比较。子标签种子关联身份主标签，任一来源重复都拒绝继续。无需修改图映射或发布虚构属性。

直接复用现有ShortestPath BFS和选中路径回填：分身份域批量取邻接、只保留一条前驱、验证路径边真实端点及按完整身份加载属性。相关SQL仍下推Doris；Java执行BFS状态管理、回溯和结果组装。没有第二套浏览器路径算法或通用多数据库执行层。

端点元数据、种子、BFS及回填在一个公共执行额度和一个Hikari连接内，取消上下文贯穿全过程。graph.shortest的maxVisited、maxNeighbors、batchSize、timeoutMs均生效；外层期限从元数据阶段开始，原生元数据另受最多5秒阶段预算，不能因进入BFS重新获得整段总期限。连接池和网络等待仍有独立约束，执行期限不是所有故障下HTTP响应的硬保证。归一化后再次检查总期限；资源关闭使用现有观测与取消失败记录。

可按本接口精确path预留[HTTP执行标识](http-executions.md)。同标识最多执行一次，停止请求不等于确认；状态丢失或实例变化保留未知，不自动重查。元数据、BFS、回填及资源归还沿用原SQL/Frontier预算和HTTP取消合同，指标mode=shortest，fingerprint只标识操作，不保存端点身份原文。

执行期间映射再次前进时，已取得的请求仍返回所用版本，不改成最新版本。没有跨SQL或跨请求数据快照；回填校验会发现部分并发删改，但不能保证搜索后新插入更短路时的全局最新最短性。版本一致也不代表源数据静止。

## 页面与批次

Query UI、图卡片和候选试跑的探索画布均可点击节点或占位端点，设为路径起点/终点；也可在路径面板选择已有画布节点。面板允许指定两端标签、方向、关系类型与最大跳数，实际请求冻结这些值。端点只保留服务端身份，不用显示名称或属性猜测同一节点。

路径成功后作为“两点最短路径”独立批次追加，保留版本、实际条件、完整返回行及观察时间；详情可查看顶点/边的原始顺序。画布按身份去重，不用绘制后的节点顺序重建路径。重复路径复用元素并增加来源，不覆盖原查询表格、原始JSON或导出。不可达只显示范围内不可达，不追加批次。原结果和其他批次不会因路径失败被清空。

停止、结果未知和状态回读复用HTTP执行控制。清空/恢复原查询或移除批次会取消旧路径面板并丢弃其迟到追加；版本变化拒绝旧画布继续探索，不静默换版本执行。新增批次超过画布或字节上限时拒绝整批并显示错误，原画布保留。页面操作不写Doris数据或发布映射。

## 验证入口

```sh
mvn -Dtest=PathExplorationTest,PathExplorationDorisTest,ShortestPathTest,NeighborExpansionTest,NeighborExpansionDorisTest,ElementLookupTest,ElementLookupDorisTest,HttpExecutionsTest,HttpExecutionsDorisTest,QueryTest test
cd frontend
npm test
npm run build
npm run test:paths
npm run test:neighbors
```

浏览器使用独立modern样例库并追加[探索夹具](../../examples/workbench-exploration/doris.sql)，配置同[工作台验收](workbench.md)。验证画布选点、最大跳数内不可达、异类两跳、入向边真实方向、零跳、平行边任选一条、独立批次/原结果保留、版本变化和在途响应后的清空保护。后端另验证隐藏字符串/LARGEINT复合身份、子标签、缺失与重复端点、预算失败后的资源归还，以及实际Doris慢邻接扫描取消和查询消失。

这些是小规模语义与资源验证；持续负载和FE演练保持暂停，VAL-001至VAL-004继续记录。工作台建模及元数据治理等设计剩余项仍按[研发清单](../architecture/implementation-plan.md)继续推进。
