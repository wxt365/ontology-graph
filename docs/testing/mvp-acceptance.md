# 阶段 1 MVP 功能验收矩阵

2026-12-11。**阶段 1 MVP 功能已完成。** 范围依据为[阶段 1](../architecture/ontology_graph_bridge.md#phase-1单节点查询服务与图工作台首版)、[工作台首版规则](../architecture/graph-workbench-design.md#首版功能范围)及[单次执行摘要](../usage/query-execution-summary.md)。本表核对单节点功能及失败恢复，不代替生产容量、持续稳定性或跨主机验收。

## 查询服务

| 要求 | 实现与合同 | 验证入口 |
|---|---|---|
| Doris 点、边、属性映射及 JSON 校验 | Schema、MappingStore、GraphService；[映射](../usage/query-reference.md#表与属性图的映射)、[复合键](../usage/composite-keys.md) | MappingStoreTest、GraphServiceValidationTest、CompositeKeyTest、CompositeKeyDorisTest |
| 基础 Cypher、1～3 跳参数化 SQL、只读查询 | Cypher.g4、Compiler、Query；[查询语法](../usage/query-reference.md) | CompilerTest、CompilerLanguageTest、MultiPatternCompilerTest、GraphServerTest |
| 深跳、变长、按跳数最短路径 | 有界 Frontier/BFS，关系扫描/过滤下推 Doris；[变长](../usage/variable-path.md)、[最短路径](../usage/shortest-path.md) | VariablePathTest、ShortestPathTest、GraphServerTest、PathExplorationDorisTest |
| HTTP REST 及 Neo4j 驱动 | Spring MVC、公共 GraphService、官方 Bolt 模块 | HttpAuthenticationDorisTest、GraphServerTest、BoltProtocolBoundaryTest |
| 连接池、基础认证、超时与结果护栏 | Hikari、独立业务账号、共享执行额度、取消与预算；[执行取消](../usage/http-executions.md) | QueryTest、QueryCancellationTest、HttpExecutionsTest、HttpExecutionsDorisTest |
| 单节点持久化、条件发布、历史与回滚 | 当前映射原子切换、已提交历史、模型修订；[版本](../usage/schema-versions.md) | MappingVersionsTest、MappingVersionsDorisTest、WorkbenchPublicationsDorisTest |
| 独立运行及工作台同包部署 | Java 21、Spring Boot、workbench 构建 profile | 完整 jar 构建、静态资源/认证/就绪/运维与 SIGTERM 检查 |
| 单次执行诊断 | 原执行标识回读，不重跑；[摘要](../usage/query-execution-summary.md) | QuerySummaryTest、QuerySummaryDorisTest、`test:query-summary` |

额外支持的表达式、聚合、路径与共享身份按各合同开放；不以 MVP 完成表示全量 Neo4j/Cypher 兼容。

## 工作台的 17 个验收场景

与[设计表](../architecture/graph-workbench-design.md#完整功能验收场景)逐项对应。下表的 Java 类位于 `src/test/java/org/ontograph/`，浏览器命令在 `frontend` 中执行。

| 序号与场景 | 实现依据与可重复验证 |
|---|---|
| 1. 已有 Schema 开始编辑 | DesignerPage 从已发布映射生成基础模型；WorkbenchDorisTest、LogicalModelDorisTest；`test:logical-model`；没有历史说明时不伪造说明 |
| 2. 未映射元素草稿可保存、发布定位问题 | [逻辑模型](../usage/logical-model.md)、[草稿检查](../usage/draft-review.md)；LogicalModelTest、LogicalModelDorisTest、DraftReviewDorisTest；`test:logical-model`、`test:draft-review` |
| 3. 订单外键映射客户关系 | [orders.json](../../examples/workbench-mvp/orders.json)；MvpScenariosDorisTest 断言唯一有效关系为订单 2 → 客户 42；草稿预览方向由 DraftReviewDorisTest 覆盖 |
| 4. 三笔订单的可选外键 | [独立夹具](../../examples/workbench-mvp/doris.sql)；MvpScenariosDorisTest 断言三个顶点、匿名订单无边、恰一条悬空目标；不从顶点源中过滤匿名订单 |
| 5. 关联表平行边 | GraphServerTest、NeighborExpansionDorisTest、PathExplorationDorisTest；稳定边键保留同端点多条记录 |
| 6. 类型、键顺序、身份子集诊断 | CompositeKeyTest、CompositeKeyDorisTest、DataQualityDorisTest、DraftReviewDorisTest；`test:draft-review`、`test:logical-model` |
| 7. 两页面编辑与发布冲突 | [草稿对照](../usage/draft-reconciliation.md)、[条件发布](../usage/schema-versions.md)；WorkbenchStoreTest、MappingVersionsDorisTest；`test:e2e`、`test:draft-reconciliation` 保留本地编辑 |
| 8. 相同 Schema、不同说明，响应丢失后找回原发布 | WorkbenchPublicationsDorisTest、WorkbenchModelsTest；`test:publications` 实际丢弃成功响应后按原标识恢复；用 v1/v2 验证与设计 v11/v12 相同的版本前进规则 |
| 9. 技术名/属性变更或回滚影响资产 | [发布影响](../usage/publication-review.md)；PublicationReviewTest、PublicationReviewDorisTest；`test:publication-review`、`test:publications`；历史双版本对照见[合同](../usage/model-comparison.md)及 `test:model-comparison` |
| 10. 仅边、重复路径位置、平行边与自环 | GraphValueTest、GraphServerTest、VariablePathTest；`test:element-lookup`、`test:neighbors`、`test:paths`，端点占位与原结果分开保存 |
| 11. 隐藏复合键与三条同向平行边 | NeighborExpansionDorisTest 返回两页 2+1 边、一个邻居、末页无游标；PathExplorationDorisTest 按完整 elementId 得到 1 跳；`test:neighbors`、`test:paths` |
| 12. 取消及映射变化 | HttpExecutionsDorisTest、PathExplorationDorisTest；`test:http-cancel`、`test:paths`、`test:neighbors`；状态未知不当作已取消，旧版本探索拒绝继续合并 |
| 13. 查询转卡片并重新打开 | QueryAssetsDorisTest、DashboardBindingsDorisTest；`test:query-assets`、`test:dashboards` 验证图、固定修订、参数和页面重开 |
| 14. 查询新修订，旧卡片显式更新 | QueryAssetsTest、DashboardBindingsDorisTest；`test:dashboards` 验证候选试跑不改绑定，明确采用后才保存 |
| 15. 含税销售额改绑为同类型不含税列 | [sales.json](../../examples/workbench-mvp/sales.json)；MvpScenariosDorisTest、`test:mvp-scenarios`：旧值 360 暂停刷新，明确试跑 300 不改卡片，校正标题并单卡确认后刷新为 300 |
| 16. 100 Person、20 Employee 共享身份统计 | [people.json](../../examples/workbench-mvp/people.json)；MvpScenariosDorisTest、`test:mvp-scenarios`：总点 100、分项 100/20、边 0；总数与分项均使用 `count(DISTINCT n)`，页面提示分项可重叠，卡片打开同口径查询 |
| 17. 部分卡片失败、刷新期间切换映射 | `test:e2e` 验证独立成功/失败；`test:dashboards` 验证失败保留旧值与时间；`test:mvp-scenarios` 控制在途响应并实际发布新版本，验证单卡真实版本及整板版本不一致提示 |

这些入口覆盖首版合同，不引入本体、租户、其他业务数据库、RDF 或任意图算法。

## 运行方式与阶段边界

Maven 的真实 Doris 测试需要 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`，仅在随机库建表并清理。浏览器独立服务需装入 `examples/modern/doris.sql`、`examples/workbench-exploration/doris.sql` 和 `examples/workbench-mvp/doris.sql`；其余环境见[工作台合同](../usage/workbench.md)。执行 `npm run test:model-comparison`、`npm run test:mvp-scenarios` 可复验本批补齐的页面。

[阶段 2 高可用](../architecture/phase-2-ha.md)的共享元数据、路由、排空及冻结迁移已有实现；跨主机部署、滚动升级及故障切换仍需单独验收，不计入阶段1的功能证明。缓存、Profile 和历史自动保留也不作为首版完成的替代指标。

[ENV-001、DEV-001、VAL-001 至 VAL-004](../project/known-issues.md)保持原状态：不重启或新增 Doris，不重开持续负载及 FE 演练，不把成功复验当作未知故障根因已解决。MVP 功能验收完成与生产稳定性验收分别判断。
