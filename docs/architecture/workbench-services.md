# 工作台业务服务职责

更新日期：2026-12-12。本批落实审查R08的工作台编排拆分，公开接口和存储合同保持原定义。

## 服务边界

`WorkbenchService`继续作为Spring注入和Controller调用的唯一工作台入口，保留全部公开方法与嵌套响应记录。它创建一个WorkbenchStore和一个查询资产ObjectMapper，再将同一实例交给包内业务服务；包内服务不单独注册Spring Bean，不创建数据库连接池。

| 包内服务 | 负责内容 | 关键约束 |
|---|---|---|
| `QueryAssetService` | 保存、历史读取、依赖检查及执行固定查询修订 | Doris校验后提交前重核映射；执行使用刚刚检查的映射快照；精确参数与取消上下文原样传递 |
| `DashboardService` | 默认/多看板、绑定卡片、口径确认、候选试跑和采用修订 | 默认看板别名保留；固定查询修订不随最新修订自动升级；确认和采用继续使用原CAS及锁集合 |
| `ModelPublicationService` | 准备不可变模型、发布影响报告、提交恢复、版本模型及比较 | 只根据原意向及提交记录确认；提交重试不重复访问Doris；比较额度仍为每个工作台实例一份 |
| `DraftReviewService` | 草稿校验、预览、质量检查及报告回读 | 报告绑定冻结模型；新草稿不能借用旧报告；报告读取不触发发布或重新执行 |

## 存储分域

`WorkbenchStore`仍是业务服务使用的兼容门面，内部已将查询资产和历史修订委托给`WorkbenchQueryStore`，将默认/多看板及分页委托给`WorkbenchBoardStore`，将草稿、冻结模型和发布意向委托给`WorkbenchRevisionStore`，将报告和发布影响清单委托给`WorkbenchReviewStore`。迁移路径与跨文档引用由`WorkbenchMigrationValidator`校验。各存储组件独立维护自己的文档合同；跨图事务和整体协调仍由门面控制。该分域不改变文件路径、元数据库表、摘要算法、锁范围和事务边界。

图列表和草稿基础读写保留在门面中。四个业务服务与WorkbenchStore均保持包级访问，不将事务、锁、摘要或存储文件细节暴露给Controller。公开方法的异常和返回类型没有变化，现有HTTP调用方无需调整。

## 持久化与事务

FILE模式继续使用原状态目录、文件原子写入及进程/文件锁；共享模式继续使用已配置的PG/MySQL元数据库。存储对象、JSON编解码、摘要算法、表结构和迁移版本不变，不需要数据迁移。

查询资产保存仍在Doris验证之后进入短元数据事务并重核映射指针。卡片确认和修订采用仍先在锁外访问Doris，再在原锁范围内检查映射及不可变查询修订。共享发布仍先准备Doris校验，再由原reviewed事务核对影响清单并提交；FILE发布继续保留原文件提交点。职责提取没有把这些阶段包进新的长事务。

保存草稿、冻结模型、报告、发布意向、查询修订及看板使用同一权威存储。冻结模型不会随当前草稿编辑变化，查询资产最新修订也不会改变已经绑定的旧修订；提交记录、模型完整性与前端响应送达仍分别核验。

## 复验入口

`WorkbenchCompositionContract`经公开门面验证五条跨职责链路，不替换包内业务服务：

- 草稿检查、冻结准备、报告和后续新草稿在另一实例可读取，旧报告不归属新修订。
- 看板保持固定查询修订，64位参数无损传入同一GraphService，取消上下文跨服务传递。
- Doris校验后映射前进时，保存查询在提交前被拒绝，未生成半份资产。
- 已提交发布通过原意向和提交记录回读，不再执行发布或Doris影响检查。
- 使用真实GraphService、原存储协调和可控Doris JDBC元数据替身完成首次发布，另一实例读取版本模型，随后源端不可用时仍可按原标识恢复提交。

FILE使用`WorkbenchCompositionTest`；真实共享元数据库使用`WorkbenchCompositionDatabaseTest`，分别在PostgreSQL和MySQL运行。共享模式使用两个独立MetadataStorage连接池与两个不同状态路径，额外断言本地不生成状态副本，并检查源端操作没有被包入元数据库事务。该合同的源端使用替身，不能混称PG/MySQL与真实Doris的联合验收；真实Doris/REST回归单独执行。

```sh
JAVA_HOME=/path/to/jdk21 mvn -o \
  -Dtest=WorkbenchCompositionTest,DashboardBindingsTest,QueryAssetsTest,PublicationReviewTest,DraftReportsTest test

# 仅可丢弃且名称以graph_meta_test_开头的独立数据库；需预先安装V001～V003。
GRAPH_TEST_METADATA_DISPOSABLE=true \
GRAPH_TEST_METADATA_URL=jdbc:postgresql://127.0.0.1:5432/graph_meta_test_example \
GRAPH_TEST_METADATA_USER=ontograph GRAPH_TEST_METADATA_PASSWORD='测试密码' \
JAVA_HOME=/path/to/jdk21 mvn -o \
  -Dtest=WorkbenchCompositionDatabaseTest,SharedMetadataStoreTest test
```

MySQL使用对应jdbc:mysql地址及独立测试账号。数据库测试明确依赖上述环境；没有环境时的跳过不能记为通过。真实Doris/REST及最终包浏览器流程另使用随机样例库与临时FILE状态，不能指向用户原验收状态目录。

R08尚有WorkbenchStore文档编解码/校验、GraphService中的映射检查和Compiler内部职责等后续工作。工作台职责提取批次未包含R05；后续资产/历史分页、图列表批量汇总及影响清单文档复用已单独实施，范围见[元数据分页](../usage/metadata-pagination.md)。这些验证不代表生产容量或跨主机稳定性通过。
