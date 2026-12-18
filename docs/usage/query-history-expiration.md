# 查询修订到期读取合同

2026-12-13。本批接通到期凭据的读取、分页、HTTP错误、执行账本、发布影响清单、迁移及保留评估。[离线计划与新包构建](query-history-maintenance.md)、[共享库冻结应用](database-query-expiration.md)和[FILE冻结恢复](file-query-expiration.md)已接入；没有在线到期接口或自动任务，现有数据不会自动产生到期凭据。

## 三种读取结果

| 情况 | 行为 |
|---|---|
| 查询头不存在，或请求修订大于当前提交修订 | 保留原不存在合同；查询GET返回404 QUERY_ASSET_NOT_FOUND，执行仍沿用原VERSION_NOT_FOUND |
| 当前修订之前的历史槽位包含有效到期凭据 | 410 QUERY_REVISION_EXPIRED；检查和执行同样返回到期，不读取最新正文代替 |
| 应当存在的历史槽位缺失、身份/修订错误、JSON或摘要损坏 | 存储错误，HTTP 500 IO_ERROR；不会推断为到期或跳过 |

最新修订仍从当前查询头读取。到期凭据不能替代当前头；迁移也拒绝等于/大于当前修订或没有当前头的凭据。普通未来查询历史仍按原规则保留为不可见候选。

已预留执行标识的请求遇到到期，账本终态为FAILED，errorCode为QUERY_REVISION_EXPIRED；同一执行标识不能重跑。固定卡片若引用已到期修订，同样报到期，不能自动采用新修订。后续维护写入必须保护所有固定卡片引用，本批没有授权将这些修订到期。

## 到期凭据

仍位于 `.workbench/query-history/{graph}/{id}/{revision}.json`，一份小记录占据原修订槽位，保留连续性证据。完整修订的原 `{checksum,value}` 字节和摘要格式不变；凭据使用 `{checksum,expired}`，两种正文互斥，不能夹带完整查询。

| expired字段 | 合同 |
|---|---|
| format | 固定为1，未知版本拒绝 |
| id、revision | 原查询的小写UUID和正整数修订，必须与所属路径一致 |
| originalChecksum | 原完整QueryAssets.Revision的规范SHA-256摘要，64位小写十六进制 |
| expiredAt | 不超过64字符的有效Instant时间文本 |
| retentionId | 本次维护的小写UUID，用于关联后续维护记录 |

外层checksum为expired对象的规范SHA-256摘要。规范化沿用工作台属性/Map键排序规则，凭据最多16 KiB，严格拒绝错误类型、未知字段、重复键和尾随JSON。只保存身份、来源摘要和维护信息，不保存名称、SQL、参数或原绑定，也不继续固定原映射版本。

凭据通过校验即表示修订已到期，expiredAt只记录维护事件，读取不使用本机时钟重新判断。摘要用于发现损坏，不是授权签名；凭据生成和原摘要核对已由离线计划/构建流程承担，共享库可在受控冻结窗口事务应用同一计划，FILE可通过新包切换或在冻结状态下按持久标记前向恢复。

## 有界分页与发布影响分析

查询历史仍按修订倒序、beforeRevision排他分页。limit现在明确为最多检查的历史槽位数；到期槽位也计入额度，但不返回查询摘要。每批仍最多四份正文，当前修订复用已确认的查询头，不公开未来候选。

整页到期时可以返回 `items=[]` 且 `nextBefore` 非null，调用方须以游标判断是否结束。现有查询库按游标显示“更多修订”，不需要修改响应结构。直接读取被跳过的修订仍返回410。

发布影响清单按同一游标继续扫描，只分析完整、未到期的修订。每个批次和槽位都检查原报告期限，全部到期也不能绕过期限；普通缺失、坏凭据或坏摘要仍阻断清单，不返回不完整分析。

## 迁移、保留与兼容

迁移校验仍要求每个已提交历史槽位有完整修订或有效到期凭据。固定卡片引用到期修订会阻止导出/导入；未知、损坏、当前/未来及无当前头的到期凭据同样拒绝。FILE往返按原字节搬运，当前头和未到期固定修订保持可读。

[保留评估](metadata-retention.md)把凭据列为QUERY_EXPIRATION，使用EXPIRATION_EVIDENCE原因保留；不会把它当作孤立未来历史，也不会从已经移除的查询正文虚构映射引用。评估仍只产生待审查候选，不执行删除。

凭据仍占文档数，本批没有合并或回收凭据，迁移包的10000文档上限不变。旧应用/工具不认识新凭据，会因未知字段或缺少value拒绝读取；没有承诺新旧应用混跑。到期正文转换本身不提升存储版本；共享库可另行显式启用[持久读取门槛](metadata-reader-floor.md)。离线构建只在独立新包写入凭据，源包和运行状态不变。[导入准入](snapshot-import-admission.md)已要求确认快照摘要和读取能力，并保留冻结/事务及结果核对。当前版本的[集群实例](cluster-reader-admission.md)及[非集群共享库实例](standalone-reader-admission.md)已有周期性门槛检查；该检查不能远程隔离未遵守协议的旧程序，仍须先停止不兼容应用及工具，再写入新凭据。

## 验证入口与边界

```sh
mvn -o -Dtest=QueryHistoryExpirationTest,QueryExpirationApiTest,WorkbenchPagingTest,QueryAssetsTest,MetadataMigrationTest,MetadataRetentionTest,HttpExecutionsTest,PublicationReviewTest,PublicationImpactAnalyzerTest,DashboardBindingsTest,WorkbenchCompositionTest test
```

QueryHistoryExpirationTest验证严格凭据、当前头拒绝、到期/普通缺失分离、检查/执行提前失败、保留旧固定修订、FILE迁移往返、非法固定引用及未来凭据拒绝，以及到期后不再固定原映射。WorkbenchPagingContract补充整页到期、游标继续、槽位预算、发布期限及凭据丢失拒绝，FILE与元数据库测试类复用该合同。QueryExpirationApiTest使用MockMvc核对查询、检查、执行和卡片的HTTP错误，HttpExecutionsTest核对账本错误及禁止重放。

这些验证不执行用户数据到期，也不替代在线清理、实际元数据库联合流程、浏览器或生产稳定性验收。
