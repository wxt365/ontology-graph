# 查询资产、参数与不可变修订

更新日期：2026-12-16。Query UI 的“保存查询”与会话执行历史独立。查询资产保存稳定 UUID、所属图、名称、说明、Cypher、参数定义、递增修订、保存时间和验证时的映射依赖，不保存业务结果。[卡片绑定查询修订、多看板与显式升级](dashboards.md)已接入，当前已有独立查询卡片继续兼容。

## 保存与读取

以下路径相对于 `/workbench/api/graphs/{graph}`，全部使用既有 HTTP 认证、严格 JSON、默认 1 MiB 的[请求体上限](resource-budgets.md#查询与传输预算)。保存需要已发布的图，验证编译及实际 Doris 元数据，不执行业务查询；普通临时 Cypher 查询不受查询资产合同影响。

| 方法与路径 | 含义 |
|---|---|
| GET `/queries?after={uuid}&limit=20` | UUID 字典序排他分页，limit 1～100，只返回 id/revision/savedAt/name/mappingVersion 摘要 |
| PUT `/queries/{uuid}` | `{expectedRevision,mappingVersion,content}`；新建 expectedRevision=0，更新要求最新查询修订，成功生成新修订 |
| GET `/queries/{uuid}` | 最新已提交完整修订 |
| GET `/queries/{uuid}?revision=N` | 指定已提交历史修订，不能用最新正文替换缺失历史 |
| GET `/queries/{uuid}/history?beforeRevision=N&limit=20` | 按修订倒序分页摘要，beforeRevision 排他，默认从最新开始；到期槽位消耗扫描额度但不返回摘要，是否结束以nextBefore判断 |
| POST `/queries/{uuid}/inspect` | `{revision,mappingVersion,parameters?:"{}"}`，检查参数、重新编译及读取依赖元数据 |
| POST `/queries/{uuid}/execute` | 同 inspect，可加 acceptedBinding；重新检查后执行指定修订，返回既有 Result 及实际映射 version |

保存示例：

```json
{
  "expectedRevision": 0,
  "mappingVersion": 1,
  "content": {
    "name": "指定人员",
    "description": "按姓名读取人员",
    "cypher": "MATCH (n:person) WHERE n.name IN $names RETURN n.name",
    "parameters": {
      "names": {"type":"STRING_LIST","required":true,"defaultJson":"[\"marko\",\"josh\"]"}
    }
  }
}
```

名称最多 128 字符，说明最多 4000，语句最多 65536；参数定义最多 128 项，名称为不带 `$` 的合法参数名，最多 128 字符。参数声明必须与 ANTLR 解析出的实际参数引用完全一致；字符串字面量内的 `$` 不是参数。保存使用各类型的规划占位值或声明默认值编译，不用客户端上次运行结果证明查询有效。

mappingVersion 必须是服务读取到的当前发布版本，过时返回 409 VERSION_CONFLICT。查询与映射分别保存，不提供跨文件事务；验证期间其他客户端可能发布新映射，已保存记录仍明确标注其实际验证版本，后续执行重新检查。expectedRevision 冲突不覆盖较新查询；源历史载入后，可显式用读取到的最新修订作为 CAS 前提保存新修订，或另存新 UUID。

保存失败或响应丢失后先读取相同 UUID 的最新修订，核对内容及 revision；没有自动重试、按名称去重或发布式幂等提交保证。页面在发请求前保留本次 UUID，保存结果未知时暂停再次保存，允许按原标识回读或明确结束本次恢复；不会静默再生成新 UUID 重复创建。恢复标识仅在本次页面内存中，重开可从查询列表找回。页面区分已保存但列表/历史回读失败与保存结果未知，保留本地内容。保存和载入期间锁定查询输入，避免覆盖在途的新编辑。退出或切图前提示未保存查询编辑；同图切页保留编辑。

已接入[查询修订到期读取合同](query-history-expiration.md)：有效凭据返回410 QUERY_REVISION_EXPIRED，普通缺失/损坏仍返回IO_ERROR，不用最新修订替代。[离线到期构建](query-history-maintenance.md)可生成独立新包；尚无运行状态的到期写入或自动清理入口，当前存储中的完整历史继续保留。

## 同名表换库时如何处理

启用[多库映射](doris-multi-database.md)后，查询修订保存所引用的完整来源。例如 Target 从 `internal.db_a.entity` 改到 `internal.db_b.entity`，即使表名、字段和类型都相同，检查仍会提示 `REVIEW_REQUIRED`。先确认新数据口径，再按当前映射确认或另存修订。绑定卡片也要重新检查。若旧修订引用的来源已失权，读取旧修订详情、检查或执行会拒绝，不会使用新库权限显示旧来源。

## 参数合同与精度

| type | 接受的 JSON 值 |
|---|---|
| STRING | 字符串 |
| INTEGER | 数值且数学上为整数，保留大整数精度，不限制为 Java long |
| DECIMAL | JSON 数值，以 BigDecimal/BigInteger 精确解析 |
| STRING_LIST | 一维字符串列表，运行上限默认 1000 项，可配置 |
| NUMBER_LIST | 一维数值列表，运行上限默认 1000 项，可配置 |
| WEIGHTED_PATH_OPTIONS | 仅用于独立 algo.weightedShortestPath 过程的唯一必填参数，须提供完整 defaultJson，见[加权路径](weighted-shortest-path.md) |
| JACCARD_OPTIONS / CYCLE_OPTIONS | 仅用于同类3C固定过程的唯一必填options对象，须提供完整defaultJson；见[相似度与判环](local-graph-analysis.md) |
| REACHABILITY_OPTIONS | 仅用于独立algo.reachability过程的固定options对象，必须设置required=true及完整defaultJson |

required 必须显式为 JSON 布尔值；类型使用枚举名称，不接受序号。`defaultJson` 是单个 JSON 值的原文字符串，省略/null 表示未设置默认值；原文 `"null"` 不作为合法参数值。比如字符串默认值是 `"\"marko\""`，精确数值默认值是 `"1234567890123456.7890"`。不隐式把数字字符串转换为数值，普通参数不接受 null、布尔值、对象、嵌套列表或非有限数。专用过程对象只按下述固定结构开放。

本次显式输入优先，其次默认值，缺少必填参数返回 400。未声明参数拒绝，解析拒绝重复键和尾随 JSON。运行 `parameters` 也是 JSON 对象原文字符串，不经过通用 Object 的浮点解析；省略使用 `{}`。总参数值最多 4096，单个 JSON 原文最多 65536 字符，沿用编译器重复绑定及 IN 列表预算。列表仅用于当前引擎支持的 IN 位置。

单个IN列表通过`graph.query.max-list-values`配置，环境变量为`GRAPH_QUERY_MAX_LIST_VALUES`，默认1000、范围1～4096，重启生效。保存查询资产、分析及执行使用同一配置，调大后总绑定值预算仍为4096。资产和看板文档读写仅检查类型及4096个总值的结构预算，降低运行配置不会让历史文档被误判为损坏；超限资产可读取，分析或执行时按当前配置拒绝。看板保存只做结构校验。配置说明见[查询预算](query-result-limits.md)。

当前引擎不支持 null 参数或可选谓词。非必填参数没有默认值且未提供时仍可能被编译器拒绝；required=false 不代表自动删除引用该参数的谓词。建议为可省略的参数提供可执行默认值。日期时间沿用现有字符串参数合同，没有新增日期运算或完整 Cypher 类型系统。

前端继续使用 lossless-json 编辑、发送及显示，修订与映射版本不经 Number 舍入。查询库载入资产时用默认值初始化运行参数；保存修订保留本次输入，不用默认值覆盖。保存修订执行时展示合并后的实际生效参数，转为卡片时保留这些值；保存修订执行会建立固定查询修订绑定，普通临时查询生成独立卡片。运行参数值及结果不另行持久化；主动设置的默认值属于资产正文，会保存在磁盘和历史中。

### 加权路径专用参数

`CALL algo.weightedShortestPath($options)` 使用 `WEIGHTED_PATH_OPTIONS`。显式输入替换整个默认对象，包含映射版本、两端身份、关系类型、方向和权重属性。保存和检查会校验映射依赖与实际成本列类型。映射改绑后先更新参数版本并复核成本口径，再保存新修订和更新固定卡片。确认摘要无法绕过版本或类型不匹配。

含这类资产或卡片的快照需要 `weighted-path-assets-v1` 读取能力。升级前先检查[读取门槛](metadata-reader-floor.md)，恢复时按[快照导入](snapshot-import-admission.md)显式确认。

### 影响范围专用参数

固定`CALL algo.reachability($options)`只允许一个`REACHABILITY_OPTIONS`参数。其结构和整数规则与[过程请求](multi-source-reachability.md#请求与结果)相同；声明必须required=true并提供完整defaultJson，保存时才能分析实际起点身份标签和关系范围。不提供任意OBJECT/MAP类型，不放宽普通MATCH参数。

显式输入按整个options替换默认值，不递归合并；精确版本号及起点身份保持无损。存储按最多1000起点的结构上限读取，运行时再使用实例max-sources、公共列表及字节预算；降低运行配置不会把原文档误判为损坏。单个参数JSON仍受65536字符上限约束，过程的固定结构也限制嵌套与容器规模。

依赖记录起点主/子标签、所选关系及其两端、共享身份主标签和完整原生键；不记录算法未读取的属性。关系列表为空时依赖当前全部关系集合，后来增加关系也会触发兼容检查。保存和inspect读取列元数据，不执行业务遍历或判断起点存在；这些数据检查在执行时完成。

options.mappingVersion必须匹配本次操作的映射版本。过时的运行参数在inspect中显示NEEDS_REPAIR，执行被拒绝；需显式更新参数后重新检查依赖，不能只携带确认摘要绕过版本或类型变化。历史默认值、固定修订和卡片参数不自动更新。

写入专用资产或对象卡片后需要`reachability-assets-v1`读取能力。全部应用和维护工具升级后再启用功能；可选[FILE门槛](file-reader-floor.md)或[共享库门槛](metadata-reader-floor.md)须在冻结窗口显式添加该能力。快照导入按正文推导要求，若同时包含到期凭据，确认参数使用`query-history-expiration-v1,reachability-assets-v1`。门槛不随快照自动复制，不承诺旧程序混跑或向旧格式直接降级。

## 映射检查与口径确认

编译分析直接收集实际点/边绑定、字段和 ANTLR 参数 token。依赖记录点边来源、完整身份键顺序、端点、共享身份父标签、引用属性列及原生类型。返回完整点/边/路径时包含其全部实际属性；只返回标量时记录实际引用属性。边端点和身份主标签作为依赖加入。异构分支没有某属性时记录缺失状态，不能在该属性后来出现时忽略口径变化。无标签查询按编译时的实际标签范围记录。

检查结果：

| status | 行为 |
|---|---|
| READY | 当前绑定和原生类型兼容，允许执行；映射版本可能已前进 |
| REVIEW_REQUIRED | 所引用物理表、列、端点或身份绑定变化，但类型签名相同；展示 previous/current，默认不执行 |
| NEEDS_REPAIR | 当前无法编译、映射列不可用、原生类型签名或标签范围变化；不接受确认摘要强行执行，需修复或重新验证保存修订 |

仅改变未引用的标签/属性或工作台说明布局，不触发本查询口径确认。标签集合或类型签名变化采取保守拒绝，当前没有自动判定类型拓宽兼容性。即使映射 version 未变，也读取实际 Doris 元数据检查源列类型漂移；不持久化“永远已验证”状态。

inspect 返回 bindingDigest，绑定当前版本和依赖元数据。对 REVIEW_REQUIRED，用户核对后可在本次 execute 发送该摘要试跑；服务再次检查，摘要变化即拒绝。这不修改查询资产、不创建新修订，也不确认任何其他卡片。下一次检查仍展示原修订与当前绑定的差异；要采用新口径，显式保存新查询修订。

执行在已核验的 PublishedSchema 快照上运行；在途映射发布不会替换该请求的版本，结果仍标注其实际 version。不提供 Doris DDL/数据与元数据检查之间的事务快照；通过不保证数据未变化，也不保证无数据质量问题。

查询资产元数据检查与正常 REST/Bolt 共享 Hikari、公共执行额度，累计元数据期限 5 秒；最终数据查询另沿用现有查询预算和观测。借连接、网络及取消还有各自期限，不将 5 秒宣传为严格 HTTP 返回时限。诊断 SQL 不计为一次业务 Cypher 查询。

参数/文档无效返回 400 INVALID_WORKBENCH_DOCUMENT，非法 JSON 返回 INVALID_JSON；查询修订读取不存在返回 404 QUERY_ASSET_NOT_FOUND，运行时不存在沿用 VERSION_NOT_FOUND；修订或映射前提冲突返回 409 VERSION_CONFLICT；口径未确认或需要修复时 execute 返回 409 QUERY_ASSET_REVIEW_REQUIRED。Doris、执行额度和存储错误沿用原有合同，不把网络失败当成需要修改查询。

## 本地持久化

相对于 `graph.state-dir`：

```text
.workbench/queries/{graph}/{uuid}.json
.workbench/query-history/{graph}/{uuid}/{revision}.json
```

当前文件是唯一提交点，先原子写候选历史，再原子替换当前文件；JVM/OS 写锁沿用工作台协议，并同步新目录。读取历史只公开不大于当前已提交 revision 的修订；孤立未来文件不表示提交，失败重试可替换同号候选。单记录最多 2 MiB，读取校验 SHA-256 内容摘要和 id/revision，损坏不静默回退或覆盖。摘要用于发现损坏，不是防篡改签名。

FILE保留原本地存储语义；[共享元数据库](shared-metadata.md)已接入。当前不提供操作者审计、删除和历史自动清理；备份需完整保留当前、历史及已有到期凭据。查询摘要列表按 UUID 排序，不代表保存时间顺序。该存储是管理元数据，不缓存 Doris 业务查询结果。

## 验证入口

```sh
mvn -Dtest=QueryAssetsTest,QueryAssetsDorisTest,WorkbenchDorisTest,DraftReviewDorisTest,MappingStoreTest,WorkbenchStoreTest,WorkbenchModelsTest,CompilerTest,CompilerLanguageTest,VariablePathTest,ShortestPathTest test
cd frontend
npm test
npm run test:query-assets
npm run test:e2e
```

Doris 和浏览器环境沿用[工作台测试](workbench.md)，仅在随机测试库及独立测试服务执行并清理。参数精度、引用依赖、CAS/历史/摘要、实际口径变化及同版本源视图类型漂移分别由单元与真实集成覆盖。持续负载、FE 重启/切换和已知 VAL-001/VAL-002 状态保持不变。[结果导出](result-export.md)及[完整发布影响分析](publication-review.md)已接入；[执行标识与取消确认](http-executions.md)已接入，交互探索仍待实现。
