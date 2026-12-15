# 功能范围与发布边界

当前组件是面向Apache Doris的只读属性图查询引擎，Java包统一使用`org.ontograph`。设计文档中的规划、可选方案和生产验收要求必须与已实现能力区分。

## 当前支持

- **映射与模型**：Vertex、Edge、Property映射到Doris表或视图，支持1～8分量身份键、逐分量类型与端点校验、稳定逻辑UUID、未完成草稿、条件发布、历史版本与回滚。详见[逻辑模型](../usage/logical-model.md)、[复合键](../usage/composite-keys.md)和[映射版本](../usage/schema-versions.md)。
- **查询**：短固定模式及身份键锚定的4～8跳单固定链下推为Doris SQL；其余深固定模式和有界变长路径采用逐层Frontier；按跳数求一条最短路径使用BFS，无向纯距离的大前沿可切换为双向搜索。支持范围见[查询策略](../usage/query-reference.md)、[多模式](../usage/multi-pattern.md)、[变长路径](../usage/variable-path.md)、[最短路径](../usage/shortest-path.md)和[列表量词](../usage/list-predicates.md)。
- **协议与治理**：Spring Boot REST、官方Neo4j Bolt 5.0自动提交只读查询、独立认证、Doris连接池、公共并发额度、可配置查询预算、取消、执行账本、健康与阶段指标、单次执行摘要。详见[查询准入](../usage/query-admission.md)、[执行标识](../usage/http-executions.md)和[资源预算](../usage/resource-budgets.md)。
- **工作台**：模型与映射、校验/预览/质量报告、Cypher编辑与补全、查询资产与参数修订、结果图与导出、节点/邻居/路径探索、多看板及卡片口径确认。详见[实现合同](../usage/workbench.md)和[MVP验收矩阵](../testing/mvp-acceptance.md)。
- **元数据**：单机FILE模式；PostgreSQL/MySQL共享事务；多实例请求归属与排空；冻结快照迁移、读取能力预检和门槛、离线历史到期计划及受控恢复。详见[共享元数据](../usage/shared-metadata.md)、[路由](../usage/cluster-routing.md)和[迁移](../usage/metadata-migration.md)。

单机FILE模式不需要额外关系库。共享元数据库仅存储组件元数据，图业务数据仍来自Doris；组件不支持其他MPP数据库作为图查询后端。

## 未承诺的能力

当前不提供全量Cypher、显式/跨语句事务、写入图数据、本体Action、多租户、任意图推理或通用图算法库。OPTIONAL MATCH、WITH、子查询、UNION、allShortestPaths和加权最短路等以各功能合同为准。

跨请求邻居缓存仍是[候选加速设计](../architecture/query-acceleration.md)，不以缓存掩盖源数据更新。Doris Profile仅在专项诊断中采集，常规查询不默认提供完整源端扫描量；不能用JDBC读取行数冒充扫描量。运行中自动历史清理、具体新旧版本混跑/回退和跨主机生产治理仍需完善与验收。

## 验证边界

源码包含普通单元/协议测试、真实Doris随机库集成测试、独立元数据库测试及工作台浏览器脚本。构建、环境变量和分组入口统一见[检查文档](../testing/checks.md)，LDBC数据与适配范围见[LDBC验收方案](../testing/ldbc-snb-v1-acceptance.md)。未配置环境、跳过或暂停的专项不能计为通过。

功能回归通过不等于生产稳定性验收完成。含无向SQL优化及Connector/J 9.5.0的产物已通过独立3FE/3BE集群的客户端三入口恢复、SF1五类/28组正确性、1/8/16/16/8客户端容量，以及3600秒/16客户端REST/Bolt混合负载。原查询预算不变，停止后连接及查询资源归零；一小时负载使用Modern小图，不等于一小时SF1大图负载。验证边界、驱动修复和历史问题的关闭依据见[已知问题](known-issues.md)，可复现入口见[性能验收](../testing/performance-acceptance.md)。生产SLO、大图长稳、冷缓存、更长时长、主动节点/跨主机故障和具体兼容版本对仍待单独验收，后续方向见[研发范围](../architecture/implementation-plan.md)。

开发批次记录、原始日志、生成报告及本机环境信息不作为源码交付文档；验收应根据提交中的测试与脚本重新执行并保存对应环境的报告。
