# 草稿校验、样例预览与数据质量

更新日期：2026-12-10。检查对象是已保存并冻结的完整模型修订，无需先发布映射。工作台的“草稿校验、样例与数据质量”面板提供入口；本地编辑有变化时先保存新草稿，否则沿用当前 revision。检查和预览不会生成发布意向，也不切换查询使用的映射。

## 接口与修订

全部接口位于 `/workbench/api/graphs/{graph}`，沿用业务 HTTP 认证、严格 JSON 和 1 MiB 请求上限。

| 方法与相对路径 | 请求与行为 |
|---|---|
| POST `/draft/validate` | `{draftRevision: 正整数}`，检查完整草稿的结构、Doris 映射及声明的属性期望类型 |
| POST `/draft/preview` | `{draftRevision,target:"VERTEX"或"EDGE",label,limit:20}`，读取所选元素的样例；limit 为 1～100 |
| POST `/draft/quality` | `{draftRevision,options:{...}}`，按标签、规则和预算执行质量检查；options 省略/null 使用默认值 |
| GET `/draft/review?draftRevision=N` | 读取当前指定草稿修订的已保存报告；无冻结模型或报告时对应字段为 null，不执行检查 |
| GET `/models/{modelRevision}/review` | 读取历史冻结模型关联的报告；模型不存在返回 404 MODEL_REVISION_NOT_FOUND |

POST 操作在工作台锁内核对 revision，再冻结 `schema + editor + baseVersion`。同一草稿 revision 的模型身份和[发布恢复流程](model-publications.md)一致；其他页面已保存新 revision 时返回 409 VERSION_CONFLICT，不悄悄检查最新草稿。检查开始后仍可出现其他客户端修改，返回结果始终指向原冻结修订。

响应包含 `draftRevision`、`modelRevision`、`baseVersion`，预览不返回伪造的发布 version。历史报告不是当前数据结论；页面编辑或修订变化后明确标记“仅供对照”。未修改草稿直接发布时复用同一修订；发布成功后同步草稿基准会产生新 revision，旧报告仍可通过历史模型读取。

非法请求返回 400 INVALID_WORKBENCH_DOCUMENT；结构诊断或类型不兼容本身返回 HTTP 200、report.valid=false。预览不合法映射则拒绝执行；错误 JSON 使用原 INVALID_JSON 合同。执行繁忙返回 503 QUERY_BUSY，存储锁忙返回 503 SCHEMA_BUSY；Doris、结果额度及文件损坏沿用已有错误合同。报告保存失败则请求失败，不能假称结果已持久化。

## 校验范围和类型

完整校验逐个点/边报告结构状态、物理映射状态、属性期望及实际类型、问题路径。每个元素的结构或物理映射错误返回首个诊断；映射通过后检查该元素的全部属性。同请求内共享物理表元数据，避免重复读取。所有元素都无法执行时仅返回本地结构诊断，不借用 Doris 连接。

属性期望不转换源数据，也不改变 Schema 属性投影。兼容矩阵如下：

| 期望 | 接受的 Doris 类型 |
|---|---|
| unknown/未声明 | 不检查期望类型，仍检查映射列存在 |
| string、enum | CHAR、VARCHAR、STRING、TEXT |
| integer | TINYINT、SMALLINT、INT、INTEGER、BIGINT、LARGEINT |
| decimal | DECIMAL、DECIMALV2、DECIMALV3 |
| double | FLOAT、DOUBLE |
| boolean | 原生 BOOLEAN、BOOL |
| date | DATE、DATEV2 |
| datetime | DATETIME、DATETIMEV2（含精度声明） |

工作台发布在持锁元数据校验时重新检查期望类型，冲突阻止首次提交。普通 Schema API 没有 editor，不产生属性期望约束。已提交的幂等重试仍先返回原提交证据，不因源表后来改变而重新判定提交是否发生。

Doris 的 MySQL 兼容 `information_schema` 可能将 BOOLEAN 表达为 `tinyint(1)`；遇到这一表示时读取该表原生 `DESC` 确认。普通 TINYINT(1) 也可被归一为整数，不能仅凭位宽猜测布尔类型；无法确认时报数据库错误。原生 BOOLEAN 也不能因此误入整数身份键白名单。目录浏览仍展示兼容协议原始列类型，检查报告展示已确认的原生类型。

enum 当前仅检查字符串存储类型，**不检查枚举成员**；基数和继承说明也不作为数据规则执行。

## 样例与执行预算

VERTEX 返回顶点对象，EDGE 返回包含真实边方向及端点的单跳路径。只检查所选点/边、边端点和共享身份依赖；无关的未完成映射不阻塞局部预览。内部生成固定有界 Cypher，接口不接受任意 SQL/Cypher。结果包含 columns、rows、truncated 和所选元素 mapping，端点映射可从对应冻结模型读取。

默认最多 20 行，多读取一行判断截断；用户上限为 100。预览经过正常编译、结果预算、Hikari、公共执行额度和查询观测；不持久化业务结果，不提供稳定顺序或后续页。前端实例图还应用自身画布数量上限，独立于服务端截断。实例身份使用图名及冻结模型修订隔离，同一修订相同元素身份稳定，与已发布图身份分离。

完整校验的元数据阶段共用累计 5 秒期限。预览的元数据阶段累计 5 秒，查询另沿用配置期限；不是整个 HTTP 请求只有 5 秒。借连接、JDBC 网络读取和取消还有各自超时，以上期限均不代表严格 HTTP 返回时限。

## 草稿质量与保存

options、规则、问题计数单位、样例精度及不完整报告语义沿用[质量检查合同](data-quality.md)。只选择检查对象及其端点/身份依赖，未选择的未完成映射不阻塞操作；依赖仍可能关联读取。范围/规则规划及元数据读取计入质量累计预算，与 REST/Bolt 查询共用执行额度和 Hikari。

显式 vertices/edges 均为空或没有适用检查项时不借连接，返回 plannedChecks=0；页面显示“未执行数据检查”，不能当成已扫描数据。没有扫描行数或字节硬限额，maxExamples 只限制问题样例。多条 SQL 不提供跨语句快照。

相对于 `graph.state-dir` 保存：

```text
.workbench/models/{graph}/{modelRevision}.json
.workbench/reviews/{graph}/{modelRevision}/validation.json
.workbench/reviews/{graph}/{modelRevision}/quality.json
```

模型最大 2 MiB，单报告文件最大 8 MiB；还受执行层行/累计结果预算约束。使用现有锁、原子替换和目录同步，读取校验模型摘要及报告绑定的 SHA-256 checksum。checksum 用于发现内容损坏或关联不一致，不是签名或操作者审计。

每个模型、每种报告仅保留**最近保存的一份**；不同质量范围重复执行会覆盖该模型上一份质量报告，不是按时间追加的检查历史。报告保留检查时间、实际选项、计数和**问题 ID 样例**，备份与访问控制应覆盖这些文件。预览行结果不写入上述目录。并发请求按保存先后决定最后保留的报告，不保证开始或完成时间顺序。GET 回读不生成新模型或检查结论。目前没有报告自动清理或跨主机协调。

发布仍重新校验元数据及期望类型，不自动重跑质量扫描。已保存的通过报告既不是发布授权，也不是数据库快照或后续查询正确性保证。

## 定向验证

```sh
mvn -Dtest=DraftInspectionTest,DraftReportsTest,DorisNativeTypeTest,DraftReviewDorisTest,MappingStoreTest,MappingPublicationsTest,WorkbenchModelsTest,DataQualityTest,QueryMetricsTest test
cd frontend
npm test
npm run test:draft-review
npm run test:publications
npm run test:e2e
```

Java 集成测试使用现有 Doris 的随机库并清理，环境变量见[工作台验证](workbench.md)。浏览器脚本同样需要独立测试库及启用 HTTP 认证的独立测试服务，不能直接指向业务环境。脚本覆盖未发布校验与点/边预览、报告回读、范围检查、类型冲突拒绝发布及同修订发布关联；发布恢复与原工作台脚本用于验证相邻流程。持续负载、FE 重启/切换保持暂停，既有 VAL-001/VAL-002 不因本批通过而关闭。
