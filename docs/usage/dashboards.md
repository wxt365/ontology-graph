# 多看板、卡片固定查询修订与口径确认

更新日期：2026-12-16。每个看板属于一张图，独立保存 revision 与布局。新卡片可固定引用[查询资产](query-assets.md)的已提交修订；查询保存新修订不会自动升级已有卡片。现有独立 Cypher 卡片继续可读、可执行，不自动转换成查询资产。

默认概览的总点数为 `MATCH (n) RETURN count(DISTINCT n)`，标签分项也使用唯一成员计数；共享身份的标签分项可能重叠，页面显示口径并可打开原查询。`examples/workbench-mvp` 的 Person/Employee 夹具及含税/不含税金额夹具提供[首版场景验收](../testing/mvp-acceptance.md)，浏览器入口为 `npm run test:mvp-scenarios`。

## 看板身份与存储

旧 `/workbench/api/graphs/{graph}/dashboard` 始终对应 `default`，读写原 `.workbench/dashboards/{graph}.json`，不迁移、复制或重置 revision。新看板使用客户端生成的小写 UUID，保存于 `graph.state-dir` 下 `.workbench/boards/{graph}/{uuid}.json`。每个看板最多 24 张卡片，单文件最多 1 MiB，继续使用工作台 JVM/OS 写锁、原子替换、目录同步及条件写入；损坏文件不当作空看板覆盖。

看板列表提供默认入口，即使 default 尚未保存也返回 revision=0；其他看板只列出已保存文件，按标识字典序排他分页，不代表创建时间顺序。图列表能发现仅有命名看板的图；其中 dashboardRevision 字段仍表示默认看板修订，不是所有看板的总修订。未保存配置切换看板前确认放弃，刷新期间禁止切换。新建时保留同一 UUID，响应丢失后可按该标识回读，不能用客户端“当前 revision 加一”推测提交；保存没有请求幂等承诺。

看板没有不可变配置历史、删除、自动清理或跨主机协调，备份需保留默认/命名看板、查询资产完整当前与历史。旧二进制不认识新增绑定卡片字段，写入绑定卡片后不承诺向旧程序直接降级兼容。

## 卡片合同

独立卡片继续保存 cypher；绑定卡片必须使用如下形式，不能同时携带独立正文：

```json
{
  "id":"card-a", "title":"人员年龄", "graph":"modern",
  "cypher":null,
  "queryId":"00000000-0000-4000-8000-000000000001", "queryRevision":2,
  "parameters":"{}", "view":"table", "span":6, "height":320
}
```

queryRevision 必须为正整数、引用同图实际已提交历史，不能只保存 queryId 后在刷新时解析最新版本。保存校验已有参数类型与规模，允许缺少必填运行值；执行时要求本次输入、保存值或查询默认值能提供所有实际需要的参数。参数 JSON 原文、修订与数值继续无损传递。

`confirmedVersion` 和 `confirmedBinding` 是服务器按单卡生成的确认记录。通用看板 PUT 仅允许保留该卡片、同一查询引用原有的确认；不能新建、复制别的卡片确认、替换摘要或在换查询修订时沿用旧确认。新绑定不携带确认，口径变化后使用确认接口。解除绑定或换查询必须清除确认。已有查询新修订仍可保留原卡片，作者通过候选对照、试跑和显式采用控制切换。

Query UI 执行保存修订后“添加到看板”生成绑定卡片，包含实际生效的参数；普通临时查询仍生成独立卡片。卡片在 Query UI 打开时带入固定修订及参数，查询库读取该历史正文和当前最新修订信息。作者可以另存查询或更新原资产；返回看板不会自动采用新修订。

[多起点影响范围](multi-source-reachability.md#保存与看板复用)支持专用options对象，适用于固定修订和独立CALL卡片；对象只能符合固定过程结构，不接受任意JSON。参数覆盖以整个options为单位，映射版本变化后须显式编辑并保存参数，再按单卡确认口径；不会自动更新历史默认值。结果为身份/距离表，选择table展示，不生成影响连线。此类卡片新增`reachability-assets-v1`读取要求，升级与迁移边界见[查询资产](query-assets.md#影响范围专用参数)。

## REST 接口

以下路径相对于 `/workbench/api/graphs/{graph}/dashboards`。全部沿用业务 HTTP 认证、严格 JSON、1 MiB 请求体限制。

| 方法与路径 | 行为 |
|---|---|
| GET `?after={id}&limit=20` | 看板摘要 items/nextAfter，limit 为 1～100，default 或小写 UUID 游标排他 |
| GET `/{id}` | 返回 `{revision,content}`，不存在返回 404 DASHBOARD_NOT_FOUND |
| PUT `/{id}` | `{expectedRevision,content}`，新建为 0，独立 CAS 保存；default 与旧单看板 API 同文件 |
| POST `/{id}/cards/{card}/inspect` | `{parameters?:"{}",expectedRevision?:N}`，检查已保存绑定、映射和最新查询修订；不执行数据查询 |
| POST `/{id}/cards/{card}/execute` | `{expectedRevision:N,parameters?:"{}"}`，必须指定看板修订，执行固定查询修订 |
| POST `/{id}/cards/{card}/confirm` | `{expectedRevision,mappingVersion,bindingDigest,parameters?}`，显式单卡口径确认并保存新看板 revision，不执行数据查询 |
| POST `/{id}/cards/{card}/upgrade/preview` | `{expectedRevision,revision,parameters?}`，对照当前与候选定义、检查候选参数/映射，不修改卡片 |
| POST `/{id}/cards/{card}/upgrade/trial` | 上述字段加 mappingVersion，可带 bindingDigest；仅试跑候选，返回普通 Result |
| POST `/{id}/cards/{card}/upgrade` | 必须同时带 mappingVersion/bindingDigest；显式采用候选修订、参数及本卡片口径确认，CAS 保存新看板 revision |

卡片执行/确认/升级接口针对已保存的绑定卡片；独立卡片继续使用既有图查询接口。页面在看板有未保存配置时禁止绑定卡片刷新、确认或升级，避免把服务器旧配置当作当前编辑运行。通用保存与候选采用都不自动刷新数据。

inspect 返回 boardRevision、cardId、queryId、queryRevision、latestRevision、query（查询资产映射检查）、confirmed 和 executable。执行前再次核对看板 expectedRevision，防止其他页面先升级卡片后，服务端按新修订执行而前端误标旧修订。在读取到符合前提的看板后发生其他保存时，本次执行仍使用已读取的卡片快照；结果展示实际映射 version 与本次固定查询修订。

文档/参数不合法返回 400 INVALID_WORKBENCH_DOCUMENT，类型/重复键/未知字段等 JSON 错误返回 INVALID_JSON；查询或看板修订前提变化返回 409 VERSION_CONFLICT；未确认口径或需要修复时执行返回 409 QUERY_ASSET_REVIEW_REQUIRED。不存在的执行目标沿用 VERSION_NOT_FOUND，锁忙、Doris 超时及结果预算沿用原合同。单次失败不自动重试；确认/采用结果未知时按原看板 ID 回读，而不是盲目重复提交。

## 参数优先级与口径

卡片执行参数按以下顺序合并：本次请求覆盖卡片保存值，仍缺少的值采用所绑定查询修订的默认值。缺少必填值或输入不符合定义时报错，不静默使用默认值替换显式 null/非法值。本次输入不写入看板；页面重新载入看板后清除。确认操作可用本次参数完成编译/映射检查，但不持久化本次参数，确认摘要绑定的是引用映射，不是某一组业务值。

每次刷新检查当前实际 Doris 元数据和固定查询修订：

- READY 可执行，未引用的映射变化不阻塞。
- REVIEW_REQUIRED 且没有本卡片对当前映射版本、当前摘要的确认时，暂停刷新。
- NEEDS_REPAIR 不允许用确认摘要强制执行，需修复查询或显式采用重新验证的修订。

确认只对当前看板中的该卡片、该查询修订和指定映射版本有效。新版本即使仍指向相同的新来源，只要固定资产相对于当前绑定仍是 REVIEW_REQUIRED，旧版本确认就不能替代本版本确认；恢复原资产绑定而状态为 READY 时无需多余确认。服务端不依赖前端按钮隐藏来保证这一约束。

刷新失败、等待确认或需要修复时保留上次成功结果及其完成时间、映射版本、查询修订；新旧结果不混合为一次快照。采用新修订后旧结果标记为上次数据，需手动刷新取得新结果。整板最多并发 2 张卡片，分别报告成功、失败、待确认、待修复数量；不同实际映射版本仍提示版本不一致。继续沿用引擎跨 SQL、跨卡片无事务快照的边界。

## 候选修订的试跑与采用

候选可以是查询历史中的任意已提交修订，包括恢复较旧修订；名称“升级”不意味着只能选择最大修订。页面显示当前与候选的完整定义、检查状态，并允许独立试跑。试跑结果属于候选面板，不替换原卡片数据或原绑定。

升级请求的 parameters 是候选的完整参数替换，不是与旧卡片合并：省略/null 沿用原保存文本，显式提供时使用所提供对象，从而允许删除候选已经不接受的旧参数。检查或试跑失败保留原卡片。采用时再检查映射版本、摘要和看板 revision；任何前提变化均拒绝，不默默使用最新候选或覆盖其他页面配置。成功后仅该卡片更换查询修订、参数及确认，其他卡片保持原引用。

## 验证入口

```sh
mvn -Dtest=DashboardBindingsTest,DashboardBindingsDorisTest,WorkbenchStoreTest,WorkbenchDorisTest,QueryAssetsTest,QueryAssetsDorisTest test
cd frontend
npm test
npm run test:dashboards
npm run test:query-assets
npm run test:e2e
```

Doris 和浏览器环境沿用[工作台验收](workbench.md)，仅用独立服务与随机测试库。覆盖默认接口兼容、多看板隔离/分页/重启、固定查询历史、参数优先级、卡片确认隔离、普通保存防伪造、候选试跑不采用、显式条件升级及过期请求拒绝。不恢复持续负载或 FE 重启/切换，VAL-001/VAL-002 保持待定位。

结果导出与发布差异/资产影响分析已接入，分别见[导出合同](result-export.md)和[发布确认](publication-review.md)。[执行标识及取消确认](http-executions.md)已接入；交互邻居/路径/画布批次与跨主机元数据协调等仍按研发清单继续推进，不能据本批完成宣布组件生产验收完成。
