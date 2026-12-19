# 文档导航与维护

文档按用途分类，便于阅读和选择提交范围。架构与功能规划描述设计及后续方向；使用说明描述当前可用能力；测试文档给出可复用的验证方法。实际实现范围以[功能与发布边界](project/project-status.md)为准，候选方案不代表已实现能力。

## 目录与提交范围

| 目录 | 内容 | 是否提交 |
| --- | --- | --- |
| [architecture/](architecture/) | 总体架构、功能规划、技术设计、代码职责和候选优化方案 | 是，按本次改动选择 |
| [usage/](usage/) | 部署配置、接口与查询参考、工作台操作、数据管理及维护恢复 | 是，按本次改动选择 |
| [testing/](testing/) | 统一检查、功能验收、故障注入、LDBC、容量与持续负载 | 是，按本次改动选择 |
| [project/](project/) | 当前交付范围、已知问题、关闭依据和验收限制 | 是，按本次改动选择 |
| [images/](images/) | 正式文档引用的图片 | 是，随引用文档提交 |
| `local/` | 开发过程记录、代码审查、实验观察和本机验证报告 | 否，整体由Git忽略 |

功能规划统一放入`architecture/`。面向使用者的部署、操作、接口与维护说明统一放入`usage/`，不再按查询、建模、工作台、元数据划分一级目录。

逐轮排障和带日期的过程记录放入`local/`；数据集、原始日志、运行产物和容量采样仍放在仓库根目录的`target/`。这两类本地目录不进入源码提交，正式文档也不要链接到其中。历史过程文件按原始内容保留，其内部旧路径反映记录时的目录布局。

测试预期数据[ldbc-snb-v1-expected.json](testing/ldbc-snb-v1-expected.json)是可复用测试夹具，随验收方案提交，与本地生成的结果报告分别管理。

提交时明确选择受影响的目录，并核对暂存清单。例如：

```sh
git add -- docs/architecture/ docs/usage/ docs/testing/
git diff --cached --name-status
```

移动或新增文档时同步维护本索引、README及相对链接；读取文档或夹具的测试、工具也要更新路径。移动文档不改变原有验收结论。

## 常用入口

| 任务 | 文档 |
| --- | --- |
| 了解架构和功能规划 | [总体设计](architecture/ontology_graph_bridge.md)、[研发规划](architecture/implementation-plan.md) |
| 部署并接入服务 | [服务接入与监控](usage/service-reference.md)、[认证](usage/http-authentication.md) |
| 查找连接、线程、查询并发和等待配置 | [并发与资源配置](usage/resource-budgets.md#连接线程与查询并发)、[查询准入](usage/query-admission.md) |
| 建立映射并使用工作台 | [从表建立映射](usage/source-mapping-builder.md)、[工作台说明](usage/workbench.md) |
| 编写和执行查询 | [Cypher参考](usage/query-reference.md)、[执行摘要](usage/query-execution-summary.md) |
| 维护和恢复数据 | [元数据迁移](usage/metadata-migration.md)、[历史保留](usage/metadata-retention.md) |
| 运行回归和性能验收 | [检查指南](testing/checks.md)、[性能验收](testing/performance-acceptance.md) |
| 判断当前交付边界 | [项目状态](project/project-status.md)、[已知问题](project/known-issues.md) |

## 架构与功能规划

- [后端包结构与职责](architecture/backend-packages.md)
- [编译器职责与行为合同](architecture/compiler-structure.md)
- [Doris扫描原生投影去重](architecture/doris-scan-projections.md)
- [前端会话与工作流](architecture/frontend-workflows.md)
- [阶段三：图算法与关系分析](architecture/graph-algorithm-scope.md)
- [图服务门面与领域协作者](architecture/graph-service-structure.md)
- [图工作台设计](architecture/graph-workbench-design.md)
- [功能完成情况与研发顺序](architecture/implementation-plan.md)
- [元数据存储职责](architecture/metadata-storage-structure.md)
- [多起点影响范围详细设计](architecture/multi-source-reachability.md)
- [阶段3C有界相似度与依赖判环设计](architecture/local-graph-analysis.md)
- [阶段3B非负权最短路径详细设计与实现合同](architecture/weighted-shortest-path.md)
- [Ontology-Graph-Bridge（本体图查询与推理服务）架构与落地设计方案](architecture/ontology_graph_bridge.md)
- [阶段 2 跨主机高可用开发设计](architecture/phase-2-ha.md)
- [Doris 图查询执行策略与加速设计](architecture/query-acceleration.md)
- [工作台业务服务职责](architecture/workbench-services.md)

## 使用说明

- [集群运行中的读取门槛检查](usage/cluster-reader-admission.md)
- [多实例入口、执行归属与排空](usage/cluster-routing.md)
- [复合身份键与发布校验](usage/composite-keys.md)
- [Cypher 代码编辑器](usage/cypher-editor.md)
- [多看板、卡片固定查询修订与口径确认](usage/dashboards.md)
- [显式数据质量检查](usage/data-quality.md)
- [冻结元数据库的查询历史到期维护](usage/database-query-expiration.md)
- [草稿并发对照、合并候选与另存副本](usage/draft-reconciliation.md)
- [草稿校验、样例预览与数据质量](usage/draft-review.md)
- [度数、邻居数与关系分布](usage/graph-analytics.md)
- [实例节点身份定位与属性加载](usage/element-lookup.md)
- [执行观测与活跃查询诊断](usage/execution-observation.md)
- [到期维护的只读恢复检查](usage/expiration-recovery-review.md)
- [FILE冻结状态的查询历史到期与恢复](usage/file-query-expiration.md)
- [FILE实例的运行准入](usage/file-reader-admission.md)
- [FILE状态的持久读取门槛](usage/file-reader-floor.md)
- [HTTP认证与开销](usage/http-authentication.md)
- [HTTP执行标识、停止请求与取消确认](usage/http-executions.md)
- [列表量词与路径长度：当前实现合同](usage/list-predicates.md)
- [独立逻辑模型、稳定标识与未完成草稿](usage/logical-model.md)
- [元数据冻结、迁移与回退](usage/metadata-migration.md)
- [元数据列表与历史分页](usage/metadata-pagination.md)
- [共享元数据库的持久读取门槛](usage/metadata-reader-floor.md)
- [元数据历史保留治理](usage/metadata-retention.md)
- [历史模型与映射对照](usage/model-comparison.md)
- [不可变模型修订与发布恢复](usage/model-publications.md)
- [多模式与共享变量：当前实现合同](usage/multi-pattern.md)
- [邻居分页与画布批次](usage/neighbor-exploration.md)
- [从画布查询两点最短路径](usage/path-exploration.md)
- [多起点影响范围](usage/multi-source-reachability.md)
- [发布差异与资产影响确认](usage/publication-review.md)
- [查询准入与执行作用域](usage/query-admission.md)
- [查询资产、参数与不可变修订](usage/query-assets.md)
- [单次查询执行摘要](usage/query-execution-summary.md)
- [查询修订到期读取合同](usage/query-history-expiration.md)
- [查询历史离线到期维护](usage/query-history-maintenance.md)
- [Cypher 查询与结果](usage/query-reference.md)
- [查询结果与SQL执行预算](usage/query-result-limits.md)
- [运行配置与元数据边界](usage/resource-budgets.md)
- [当前结果导出](usage/result-export.md)
- [运行实例读取能力与升级预检](usage/runtime-capabilities.md)
- [映射历史、条件发布与回滚](usage/schema-versions.md)
- [服务接入与监控](usage/service-reference.md)
- [PostgreSQL / MySQL 共享元数据](usage/shared-metadata.md)
- [最短路径与距离：当前实现合同](usage/shortest-path.md)
- [有界共同邻居、Jaccard与依赖判环（阶段3C）](usage/local-graph-analysis.md)
- [非负权最短路径（阶段3B）](usage/weighted-shortest-path.md)
- [到期快照的导入准入与恢复](usage/snapshot-import-admission.md)
- [从 Doris 表建立图映射](usage/source-mapping-builder.md)
- [非集群实例的读取准入检查](usage/standalone-reader-admission.md)
- [有界变长与混合路径：当前实现合同](usage/variable-path.md)
- [工作台实现合同](usage/workbench.md)

## 测试与验收

- [统一检查入口](testing/checks.md)
- [慢客户端与 Doris 连接故障验收](testing/fault-injection-acceptance.md)
- [LDBC SNB Interactive v1 只读验收方案](testing/ldbc-snb-v1-acceptance.md)
- [多起点影响范围静态夹具](testing/multi-source-reachability-cases.json)
- [图聚合分析静态计数夹具](testing/graph-analytics-cases.json)
- [阶段 1 MVP 功能验收矩阵](testing/mvp-acceptance.md)
- [阶段二高可用验收矩阵](testing/phase-2-ha-acceptance.md)
- [阶段3C局部分析功能验收](testing/local-graph-analysis.md)
- [阶段3A容量与资源边界验收](testing/phase-3a-capacity.md)
- [单机性能验收](testing/performance-acceptance.md)
- [持续并发与连接复用验收](testing/sustained-load-acceptance.md)

## 项目状态

- [已知问题与验收限制](project/known-issues.md)
- [功能范围与发布边界](project/project-status.md)
