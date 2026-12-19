# 功能完成情况与研发顺序


更新日期：2026-12-19。对照[原始设计](ontology_graph_bridge.md)及当前源码整理。**阶段1 MVP首版已交付，阶段2研发与本轮指定的本机Docker模拟验收完成**。最终固定包的节点/入口/元数据库故障、版本混跑升级回退及SF1单实例/三实例/N−1短窗全部通过，见[交付结论](../project/project-status.md#阶段二本轮交付结论)。物理跨主机、生产SLO及未测组合仍需目标部署验收；首版工作台证据见[MVP验收矩阵](../testing/mvp-acceptance.md)。

## 有效范围与优先级

[阶段三](graph-algorithm-scope.md)四批首版功能已实现。[整体复核](../project/project-status.md#阶段三整体复核)记录各批交付和验收边界。3A 在本机 2、8 客户端窗口通过，16 客户端繁忙率仍超过 10%，见[容量方案](../testing/phase-3a-capacity.md)和 [PERF-006](../project/known-issues.md#perf-006阶段3a的16客户端繁忙比例超过保护线)。

3B [非负权最短路径](../usage/weighted-shortest-path.md)已接通选点、查询资产和看板卡片。[VAL-016](../project/known-issues.md#val-016加权路径查询资产的公共依赖分析未接通) 已通过真实 Doris 回归。3C [局部关系分析](local-graph-analysis.md)覆盖 Jaccard 和判环。3D [异步 WCC](asynchronous-wcc.md)提供有界完整投影、持久作业与结果管理。[算法验收](../testing/phase-3-analysis.md)覆盖加权路径、在线分析与后台计算叠加、SF1 人员关系子集及本机卷恢复。分布式执行和作业自动接管不在当前范围。SCC、PageRank 和社区算法仍是[后续候选](graph-algorithm-scope.md#评估结论)。

多起点影响范围已按[详细设计](multi-source-reachability.md)接入共享执行作用域、受限CALL、两协议参数/错误与独立预算，工作台多选、参数表单、固定过程补全及结果导出已接通；固定三列、完整结果和稳定来源见[使用说明](../usage/multi-source-reachability.md)。[静态夹具](../testing/multi-source-reachability-cases.json)由独立逐源BFS核对；算法资产/看板复用已按专用参数、过程依赖和版本确认合同接入；本机静态合成图的容量范围与未通过项见[3A验收结论](../project/project-status.md#3a-原预算复验)。

阶段 2 的开发顺序为跨节点元数据读写、实例路由与排空、迁移与容量验收。元数据库优先适配 PostgreSQL 和 MySQL，部署时择一使用，后续按相同存储合同扩展国产数据库。适配边界与验收要求见[跨主机高可用开发设计](phase-2-ha.md#元数据库适配与验收)。

阶段 1 交付单节点查询服务与图工作台首版，包括模型设计与 Doris 映射、Query UI 和 Dashboard。以[工作台首版验收场景](graph-workbench-design.md#完整功能验收场景)核对发布、查询、保存与刷新，以及失败后的恢复行为。

阶段 2 的跨主机高可用验收采用关闭跨节点共享缓存的部署。验收覆盖映射发布与回滚后的版本一致性、有状态请求路由、滚动升级和单节点故障切换。Redis、Hazelcast 选型暂缓，进程内邻居页缓存作为独立性能试验。[阶段 2 高可用验收场景](query-acceleration.md#阶段-2-高可用验收)

查询加速的首版设计包括执行策略和单次查询诊断；现有策略不变，[单次执行摘要](../usage/query-execution-summary.md)已接入。交互式一跳邻居页缓存列为可选试验，启用依据见[查询加速设计与验收](query-acceleration.md)。

按已明确的项目方向，仅开发 Doris 上的 Vertex、Edge、Property 只读引擎，Java 包使用 `org.ontograph`，HTTP REST 与 Neo4j 驱动共享查询执行。不将早期文档中的本体 Action、租户模型或其他 MPP 数据库兼容纳入当前交付。缓存是待测量后决定的优化，不为补齐架构图而先增加一套缓存。

核心功能随提交进行编译、语义和真实Doris定向验证。历史驱动升级产物已完成独立集群三入口恢复、SF1五类容量及16客户端一小时混合协议验证；当前未复现的历史项按相应状态关闭，再现时按原编号重开，详见[已知问题](../project/known-issues.md)。生产SLO、更大数据长稳、冷缓存及主动故障仍须另行验收，方法见[性能验收](../testing/performance-acceptance.md)。

模型设计与 Doris 映射、Query UI、Dashboard 的扩展方案已记录在[图工作台设计](graph-workbench-design.md)。方案包含 Ontology Playground 的复用和适配，并已补充模型语义、关系来源、草稿与发布生命周期、交互探索、查询资产及看板联动的首版功能规则，继续作为完整验收依据；阶段 1 映射编辑、Query UI 和看板已接通，实际范围及后续治理见[工作台实现合同](../usage/workbench.md)。

## 已实现与明确缺口

| 领域 | 已实现 | 尚未完成 | 顺序 |
|---|---|---|---|
| 映射与接口 | 表/视图映射、点边属性、1～8 分量键、身份键类型/端点逐分量发布校验、本地版本持久化、REST/Bolt、显式质量检查 REST | 映射变更治理与迁移支持 | P1 |
| 固定路径 | 出向/入向/无向、多模式/连续 MATCH 与共享变量；短固定组合 SQL、深链 Frontier；点/边/路径返回；按 MATCH 作用域限制边复用 | OPTIONAL MATCH、WITH、子查询、UNION 不属于当前支持矩阵 | P0 模式组合已接通 |
| 条件表达式 | 属性与值/属性间比较、路径长度、ALL/ANY/NONE/SINGLE、AND/OR/NOT、括号、IN、空值条件；绑定值下推 | 更广的 Cypher 表达式和函数，按明确支持矩阵扩展 | 本轮已补齐列出的基础条件 |
| 投影、聚合、分页 | 属性/图元素、COUNT/COUNT DISTINCT/COUNT(*)、SUM/AVG/MIN/MAX、RETURN DISTINCT、ORDER BY、SKIP/LIMIT | 复杂表达式与完整异构 Cypher 类型系统 | 本轮已补齐基础聚合与分页 |
| 最短路径与距离 | 按类型 BFS、异类/身份子标签端点、多关系选择、边等值过滤、路径/点边列表/端点属性、length 与 IC13 CASE、可配置公共搜索预算；3B固定过程支持非负权最短路 | allShortestPaths、最小跳数和任意 WHERE 不属于当前支持矩阵；负权和多关系成本换算不在本批范围 | P1 路径对象、加权查询、选点、资产和卡片已接通 |
| 多起点影响范围 | 固定algo.reachability过程、REST/Bolt、批量身份校验、多源分层BFS、最短距离/稳定来源、完整结果及独立预算；工作台多选/表单/补全、结果表与导出；专用资产参数、依赖/版本检查和看板复用 | 16客户端繁忙超线（PERF-006）；更大图与目标部署容量另验 | 批次3A功能及本机短窗测量完成，容量未收口 |
| 图聚合分析模板 | 六份入/出度、不同邻居及关系分布查询；Doris单SQL下推、完整身份补零报告、查询资产复用；详见[使用说明](../usage/graph-analytics.md) | 本机高出度图16客户端繁忙超线（PERF-006）；更大图容量另验；OPTIONAL MATCH与type(r)不在本批支持范围 | 批次3A模板及本机短窗测量完成，容量未收口 |
| 异步WCC作业 | 完整有界顶点/有效诱导边投影、孤立点、独立线程/连接池、UUID幂等、持久状态与结果、取消/重启中断/到期/删除、分页导出、REST/Bolt及工作台；详见[使用合同](../usage/asynchronous-wcc.md) | SF1 人员关系子集、4万点作业、在线叠加和本机卷恢复已验证，物理跨主机和生产 SLO 另验；不提供分布式WCC、自动接管或SCC/PageRank/社区算法 | 批次3D功能及本机正确性验收完成 |
| 通用变长路径 | 固定/变长多段、段内异构标签切换、关系类型选择、无标签模式、多模式与共享变量；零跳、路径/列表/length、列表量词、全局聚合/去重/分页及预算取消 | 嵌套量词、列表推导式、REDUCE 与更广表达式未开放 | P0 有界遍历、模式组合及基础列表规则已接通 |
| 数据质量 | 发布时结构/表列/类型检查；显式检查重复/空 ID、双端悬空、身份子集；范围/期限/样例/检查项预算及不完整报告 | 暂无扫描行数/字节硬限额、时序检查历史和大数据扫描验收（草稿已保存每修订最近一份报告） | P1 基础检查已接通 |
| 服务治理 | 只读限制、独立 HTTP/Bolt 账号、无会话 REST Basic、匿名回环及独立运维边界、资源额度、超时取消、健康/分方式与阶段指标、遍历/JDBC/取消/Bolt 占用指标、活跃查询摘要、按执行标识回读的单次诊断/逐层工作量/预算失败定位、发布/质量等Doris资源作用域的操作/阶段指标及脱敏失败码 | 认证限速、发布完整生命周期/逐语句观测及跨协议链路关联等后续治理 | P1 基础观测与诊断已接通 |
| 工作台 | 基础模型映射编辑、草稿/看板 CAS、不可变模型/幂等发布与恢复、模型历史、草稿校验/样例/质量报告、查询资产/参数定义/修订及执行前依赖检查、Doris 目录、真实 Query UI、实例图、默认概览、多看板及卡片固定查询修订/口径确认/候选升级、来源冻结结果导出、发布差异及资产影响确认、服务端执行标识及取消状态回读、顶点身份定位、属性批次、邻居分页及有界批次画布/来源追溯、身份端点最短路径交互、稳定UUID逻辑模型/未完成草稿/候选业务键/枚举及继承说明/完整属性表单、草稿三方差异合并/另存副本、历史双版本模型与映射对照、共享身份默认概览、[冻结快照保留评估](../usage/metadata-retention.md)、[查询到期读取合同](../usage/query-history-expiration.md)、[离线到期计划与构建](../usage/query-history-maintenance.md)、[共享库冻结到期应用](../usage/database-query-expiration.md)、[FILE冻结到期恢复](../usage/file-query-expiration.md)、[到期维护只读恢复检查](../usage/expiration-recovery-review.md) | 历史自动保留/旧程序强制隔离及更完整的配置冲突/异常恢复治理；首版合同外扩展见[实现合同](../usage/workbench.md) | 阶段 1 功能收口 |
| 元数据与多副本 | PostgreSQL/MySQL共享事务、跨图协调；N节点可信入口、执行/游标归属、独立控制通道、Bolt排空、同地址代次隔离；持久写入冻结、摘要迁移包、原子幂等导入、[到期快照摘要与读取能力确认](../usage/snapshot-import-admission.md)、[运行实例读取能力预检](../usage/runtime-capabilities.md)、[共享库持久读取门槛](../usage/metadata-reader-floor.md)的启动/健康校验、[集群运行中门槛检查](../usage/cluster-reader-admission.md)、[非集群共享库读取准入](../usage/standalone-reader-admission.md)、[FILE持久读取门槛](../usage/file-reader-floor.md)及[运行准入](../usage/file-reader-admission.md)、反向迁移和结构版本拒绝；有界容量采样工具；见[存储](../usage/shared-metadata.md)、[路由](../usage/cluster-routing.md)、[迁移](../usage/metadata-migration.md) | 本轮Docker模拟已覆盖节点故障、固定O/N混跑升级/回退、SF1三拓扑短窗及入口/PostgreSQL同步主备重建回切；物理跨主机、生产SLO、未测数据库/版本组合及运行中自动历史清理仍属后续治理 | P2研发与本轮模拟验收完成，生产边界单列 |

上述优先级是研发顺序，不表示未完成项已经承诺支持。Neo4j 驱动接入也不代表支持全量 Neo4j/Cypher、显式事务或跨语句快照。

## 已接入的核心功能：有界变长路径

已接通单段及多段组合的有界路径匹配，以逐段、逐层的批量 Doris 邻接查询执行，未将邻接扩展按深度改写成越来越大的 JOIN。已落实以下基础合同，范围及配置见[功能文档](../usage/variable-path.md)：

1. 返回实际匹配路径与返回去重终点的区别，计数不能用全局已访问顶点数替代。
2. 同一匹配路径中边不复用，允许回到已出现顶点；覆盖环、自环、平行边与方向。
3. 起点/终点与边属性条件如何下推，哪些条件只能在路径命中时判断，不能错误地剪掉中间节点。
4. Frontier、路径状态、返回量、累计负载及统一超时预算，超限/截断合同清晰，不能把不完整聚合当作全局正确结果。
5. REST 与 Bolt 的稳定元素身份、路径顺序、原始边方向及取消回收沿用现有合同。

固定/变长混合路径、多个变长段、段内异构标签切换、关系类型选择及无标签 Frontier、多模式连接及共享变量已接通；基础列表量词及路径长度条件也已接通。数据质量、管理接口及元数据按表推进。持续负载工具已接入并实际运行，LDBC SF0.1/SF1 的只读子集工具已接入并实际运行，SF1 的28组分层只读正确性已通过，原IC13邻接超限用例由自适应双向距离策略在原预算内完成，具体范围见[LDBC 验收](../testing/ldbc-snb-v1-acceptance.md)。更长时间压测、生产故障矩阵及完整 LDBC 调度、更新和参考实现验证仍待完成。
