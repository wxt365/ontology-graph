# 不可变模型修订与发布恢复

更新日期：2026-12-11。本文描述已实现的工作台发布合同。原始 `PUT /graphs/{graph}/schema`、历史和回滚 API 继续保持既有请求与响应；工作台改用以下带发布标识的流程，不将普通条件发布误称为幂等发布。

## 首次提交与恢复

1. 保存草稿，取得独立 `revision`。
2. 客户端生成小写 UUID `publicationId`，以该标识和 `draftRevision` 准备发布。服务端在工作台写锁内检查草稿 revision，冻结完整 `schema + editor + baseVersion`，保存不可变修订及发布意向。
3. 以同一发布标识和返回的 `modelRevision` 提交。服务端读取该修订，不改用最新草稿；先生成并确认完整差异/资产影响报告，再以修订的基准版本校验当前映射，核验资产快照并执行当前 Doris 元数据校验。
4. 新映射与 `publicationId`、`modelRevision`、`expectedVersion` 写入同一个当前映射提交记录。历史保留相同关联。
5. 页面读取提交证据和对应模型后显示完整成功，再以原草稿 revision 尝试同步草稿基准。草稿已被其他页面修改时返回冲突，不覆盖较新草稿。

草稿未修改时工作台发布沿用已保存 revision，不为发布强制再保存一次；因此可关联[草稿检查报告](draft-review.md)的同一模型修订。首次提交仍重新检查当前 Doris 元数据及 editor 中声明的属性期望类型，不使用旧报告代替校验；不会自动执行质量扫描。

发布标识按图隔离。同一标识重复准备同一个草稿 revision 返回原意向，不能换用最新草稿；同一标识更换修订、基准或映射内容返回 409。提交成功后，即使当前版本已经前进，以原标识重试仍返回原提交版本。已经成功的重试在借用 Doris 连接或申请执行额度之前返回；首次提交沿用 Hikari 和公共执行额度。

响应丢失后，先查询原标识，或由用户明确按原标识重试。没有后台自动重试。页面重开可分页读取发布记录；记录按 UUID 字典序排列，不代表提交时间顺序。

## REST 接口

全部位于 `/workbench/api/graphs/{graph}`，沿用业务 HTTP 认证。

| 方法与相对路径 | 请求与结果 |
|---|---|
| POST `/publications/{id}/prepare` | `{draftRevision: 正整数}`；返回 publicationId、modelRevision、draftRevision、expectedVersion |
| POST `/publications/{id}` | `{modelRevision,reviewDigest,acknowledgeImpact}`；首次提交需可提交的完整报告和必要风险确认，已提交重试可仅带modelRevision；返回 publicationId、modelRevision、expectedVersion、status、version |
| GET `/publications/{id}` | 读取原意向与提交状态，不访问 Doris |
| GET `/publications?after={id}&limit=20` | 返回 items 和 nextAfter，limit 为 1～100，游标排他 |
| GET `/models/{modelRevision}` | 返回 id、draftRevision、content，读取时校验内容摘要 |
| GET `/versions/{version}/model` | 返回 version、来源 modelRevision、可用于编辑的 content；content.baseVersion 为所选映射版本 |
| GET `/versions/comparison?fromVersion=N&toVersion=M` | 只读比较两个已提交版本的映射与模型；详见[历史对照合同](model-comparison.md) |

准备与提交接受严格 JSON，沿用 1 MiB 请求上限；revision、版本号不接受字符串或小数。无效字段返回 400，绑定或版本冲突返回 409，写锁忙返回 503。不存在的发布记录/模型返回 404。记录损坏、提交关联不一致或历史模型缺失返回 500 IO_ERROR，不能用最新草稿代替历史模型。原 Doris 502/504 错误合同不变。

状态含义：

| status | version | 含义 |
|---|---|---|
| PREPARED | null | 已冻结模型并保留意向，但没有确认成功提交；不代表后台仍执行，也不代表后续一定可以发布 |
| COMMITTED | 原提交版本 | 原标识已由提交点和对应历史确认，不能据此推断它仍是当前映射 |

如果未提交请求的基准版本已经被其他发布占用，查询仍是 PREPARED，重试返回版本冲突。用户需对照当前映射处理后创建新的模型修订和发布标识，不改写原意向。

准备成功但模型暂不可读时，首次提交不能继续；已经提交后模型变为不可读时，同标识重试仍返回原提交证据，模型接口单独返回存储错误。页面显示“映射已发布，模型记录待恢复”，修复原记录后可重新确认。这里的恢复入口负责重读与按原标识重试，不会自动重建丢失或被篡改的模型文件。

## 存储与唯一提交点

所有路径相对于 `graph.state-dir`。

| 文件 | 职责 |
|---|---|
| `.workbench/models/{graph}/{hash}.json` | 不可变模型修订，含源草稿 revision 和完整模型；最大读取 2 MiB |
| `.workbench/publications/{graph}/{uuid}.json` | 首次提交前持久化的发布意向；最大读取 16 KiB |
| `.publications/{graph}/{uuid}.json` | 引擎预写索引，包含候选映射与发布关联；沿用 4 MiB 映射上限 |
| `{graph}.json` | 唯一提交点，原子替换；新版本及发布关联随一次替换生效 |
| `.history/{graph}/{version}.json` | 已提交历史及可能的未提交未来文件，公开规则沿用映射历史合同 |

模型 ID 是对固定格式序列化后的“草稿 revision + 完整内容”计算的 SHA-256。对象键顺序规范化，复合键数组顺序保留；显示名称、说明、颜色和坐标也参与修订身份。读取核验摘要，后续草稿修改不改变旧模型。不可变记录的编码独立于 HTTP ObjectMapper 的可选包含/排序规则。

```mermaid
flowchart LR
    draft[已保存草稿 revision] --> model[冻结模型与发布意向]
    model --> index[预写发布索引]
    index --> validate[Doris 元数据校验]
    validate --> archive[预写候选历史]
    archive --> current[原子替换当前映射及发布关联]
    index --> verify[读取恢复证据]
    current --> verify
```

预写索引或未来历史本身都不是提交证据。读索引后必须确认：当前提交点已达到候选版本，且该版本的实际历史含相同发布标识和完整映射/关联。若未来版本被其他合法请求替换，原索引仍是未提交。历史缺失或同标识内容不一致作为存储错误报告，不能猜测成功。

写入使用已有文件锁和原子文件替换，新增目录同步到磁盘；这保证现有本地文件系统协议，不代表已经完成断电、NFS、跨主机副本或存储设备故障验收。当前不自动清理模型、意向、索引及历史；备份与恢复需要保留它们的完整关联。

[保留只读评估](metadata-retention.md)已接入离线维护工具，继续保护发布恢复关联；不为publicationId引入到期或重用规则。

旧的、没有发布关联的映射文件可直接读取。新字段仅进入内部持久化映射文件，普通 Schema API 响应不变。写入新关联后，不支持未经兼容检查直接换回不认识该字段的旧二进制；本轮未验证混合版本滚动升级。

## 工作台交互

- 发布过程中保留标识；未知结果不会自动另发新标识。用户可以查询原结果、按原标识重试，或明确结束本次页面恢复，服务器记录继续保留。
- 完整成功要求提交记录及对应模型都可读。草稿同步失败单独报告，不将它说成映射发布失败。
- 恢复重试使用原冻结模型。当前草稿或本地编辑已变化时保留它们，只确认原提交；不以旧修订静默覆盖。
- 历史页面可查看模型及布局，恢复到编辑器时读取当前映射作为新基准。恢复不立即保存或切换版本，仍需用户保存并条件发布，成功产生递增新版本。
- 只有 Schema 的旧/API 发布版本显示基础编辑模型，明确没有历史显示说明。部分节点没有坐标时只为它们分配默认位置，保留已有坐标；布局操作将所有节点坐标一次写入编辑草稿。
- 页面重开或重读草稿时对比当前版本，提示外部发布造成的变化，不自动推进草稿基准。

发布前完整差异/查询资产及看板卡片影响分析已接入，首次提交须确认[完整报告](publication-review.md)，已提交幂等恢复不重做分析。[草稿三方对照/合并](draft-reconciliation.md)与[历史模型差异](model-comparison.md)已接入；历史记录自动保留治理仍待实施。

## 定向验证

```sh
mvn -Dtest=MappingPublicationsTest,MappingVersionsTest,MappingStoreTest,WorkbenchModelsTest,WorkbenchStoreTest,WorkbenchCatalogTest,PublicationServiceTest test
mvn -Dtest=WorkbenchPublicationsDorisTest,WorkbenchDorisTest,MappingVersionsDorisTest test
```

后一个命令需要 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`，只使用随机测试库并清理。浏览器验收执行 `frontend` 下的 `npm run test:publications`，环境与[工作台验收](workbench.md)一致；脚本主动截断准备/提交成功响应，验证页面重开、原标识重试、历史模型恢复、暂不可读模型、较新草稿保护和外部版本变化。

已覆盖提交前中断、提交后响应失败、孤立索引/未来版本、同标识冲突、并发重试、重启回读、损坏文件和无 Doris 连接时的已提交重试。不修改 SQL/HTTP 期限，不自动重试失败测试；既有 VAL-001/VAL-002、持续负载及 FE 演练保持原状态。

独立逻辑模型及稳定UUID已加入完整草稿和不可变修订，历史恢复保留原logical。旧格式摘要兼容由字面JSON验证，新模型的schema/editor必须与logical投影一致，见[逻辑模型合同](logical-model.md)。
