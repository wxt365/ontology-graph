# 同一 Doris 实例的多库与跨 Catalog 图映射设计

依据本体平台多库接入需求 V0.1。内部多库与首批 MySQL JDBC Catalog 已实现，默认关闭。参阅[启用和升级步骤](../usage/doris-multi-database.md)及[验收记录与未验证项](../testing/doris-multi-database.md)。

## 1. 业务目标与取舍

一个 OntoGraph 服务连接一个 Doris 实例。应用可以显式查询 A 库，新应用可以单独使用库 B，也可以在一张图中用库 C 的关系连接 A、B 两个库的实体。即使 A、B 的表名、列名和 ID 完全相同，返回的数据也须来自各自发布时指定的位置。

**把物理位置放在每个顶点和边的映射上。** 仅在服务或图上选库无法表达第三个库的边。复用现有 Doris 业务连接池及独立健康检查池，不按库建池。固定路径继续由 Doris 联接，深路径和分析沿用各自执行策略。建图不复制数据，不要求建立转接视图。

| 范围 | 交付边界 |
| --- | --- |
| P0，当前集成必需 | 仅 `internal`。多图分库、单图跨库、同名表隔离、表及视图、目录发现、撤权、条件发布、版本恢复、HTTP/Bolt、工作台和已有执行路径。单库同样要求完整位置 |
| P1，按连接器交付 | 同一 Doris 已挂载的外部 Catalog，可与内部表联合建图。逐连接器、版本、操作验收，P0 遇到外部来源明确拒绝 |
| 不在范围 | 多个独立 Doris 实例联合执行、接收 JDBC 凭据、直接连接上游、代建库表或 Catalog、代授权、多租户及平台业务权限管理 |

依据 [Doris 4.x 数据组织与多 Catalog 查询](https://doris.apache.org/docs/4.x/features-architecture/product-concepts/)，同一实例可用三段名称访问来源。Doris 提供的能力与 OntoGraph 已验收的执行范围分别判断。

### 改造前的限制与风险

| 改造前实现 | 直接影响 | 设计落点 |
| --- | --- | --- |
| [DorisCatalog](../../src/main/java/org/ontograph/metadata/DorisCatalog.java) 和 [DorisSchemaValidator](../../src/main/java/org/ontograph/metadata/DorisSchemaValidator.java) 按 `DATABASE()` 过滤，校验时以裸表名索引列 | 已知位置也不能发布，跨库同名表可能在一次请求内误用另一张表的列 | 目录、列校验、原生类型读取共用完整位置 |
| [Schema.Mapping](../../src/main/java/org/ontograph/metadata/Schema.java) 只有 table，单段校验拒绝点号 | 拼接 `db.table` 无法通过，也不能安全地区分各段 | 保留单段标识符规则，增加两个独立字段 |
| [DorisScanSql](../../src/main/java/org/ontograph/planner/DorisScanSql.java)、遍历、质量和分析分散生成 SQL | 仅改主查询会让其他路径丢失库名 | 统一解析、表引用渲染及执行前检查 |
| [逻辑模型](../../src/main/java/org/ontograph/workbench/LogicalModel.java)、[发布差异](../../src/main/java/org/ontograph/workbench/PublicationReview.java)和资产依赖重建映射时按表名处理 | 编辑再发布可能丢位置，同名换库可能被当成无变化 | 全流程保留位置，换库触发影响确认 |
| [运行预检](../../src/main/java/org/ontograph/metadata/storage/RuntimeCapabilityReview.java)严格比较 v1 响应字段集合，旧版严格解码映射 | 直接加响应字段会破坏旧预检，新文档可能令旧节点无法读取 | 能力接口协商版本，先升级读者再开放写入 |

## 2. 映射与位置解析

沿用 `PUT /graphs/{graph}/schema?expectedVersion=0`。下面是可用于联调的完整请求体。三个来源都位于同一 Doris，默认库为 `db_a`。

```json
{
  "vertices": {
    "Origin": {
      "catalog": "internal", "database": "db_a", "table": "entity",
      "id": "id", "properties": {"name": "name"}
    },
    "Target": {
      "catalog": "internal", "database": "db_b", "table": "entity",
      "id": "id", "properties": {"name": "name"}
    }
  },
  "edges": {
    "LINKS": {
      "catalog": "internal", "database": "db_c", "table": "links",
      "id": "edge_id", "from": "Origin", "to": "Target",
      "src": "origin_id", "dst": "target_id", "properties": {}
    }
  },
  "identityLabels": {}
}
```

### 外部文档与执行对象

1. **每个映射都写全三段。** 单库、多库和外部来源遵循同一规则。旧图只写 `table` 时拒绝读取，不能从连接默认库、其他标签或查询请求推断位置。
2. **逐段校验。** 禁止缺项、显式 null、空白、点号、反引号、SQL 表达式、连接串、重复字段及未知字段。P0 三段分别按 `[A-Za-z_][A-Za-z_0-9]*` 验证，保留原大小写，不做模糊匹配。该范围外的物理名称不承诺支持，目录需说明不可映射原因。未完成的逻辑草稿可以尚未选表，不能以半个位置生成可执行映射。
3. **解析一次。** 对每次发布、检查或执行建立不可变上下文，包含图名、映射版本或冻结修订、策略版本和各元素的 `SourceRef(catalog, database, table)`。使用结构化三元组作为物理表键。别名、标签、身份域和列名各自独立。
4. **隔离访问范围。** 单库只允许 `internal` 下启动探测到的 JDBC 所选库。多库必须显式配置允许范围。任何来源缺失、失权或不支持均禁止回退。快照按映射正文保留来源。
5. **身份保持图语义。** 物理位置区分表和依赖，点的身份仍按图、身份标签及有序键确定。不同标签的同值 ID 不自动合并。跨库共享身份仅按显式 `identityLabels` 处理，沿用键类型和子集检查。一个标签映射一个来源，同标签跨库分片合并另行设计。

## 3. 谁能用哪些库

部署方设置专用只读账号。服务的有效范围为支持的 Catalog、部署允许范围与当前 Doris 身份实际权限的交集。HTTP 和 Bolt 仍是服务身份，不能替代本体平台的用户、对象、字段或应用权限。多库开放后，能直接发布任意图的服务调用方可以组合获准范围内的数据，平台服务凭据不能交给终端用户。

以下示例只列访问范围。`multi-database-enabled` 默认关闭。开启前按第 7 节核对读取门槛并设置允许范围。

```yaml
graph:
  source:
    multi-database-enabled: true
    allowed:
      - catalog: internal
        databases: [db_a, db_b, db_c]
        database-prefixes: [biz_]
```

- 精确名和字面前缀取并集，拒绝空前缀、通配符和系统库。前缀表示部署方预先同意未来同名前缀库接入，建议配合专用账号逐库授权。限制指向直接映射的表或视图，视图底层对象和行列策略由数据管理侧审核。
- **新库生效**。允许范围内新增库获权后，下一次刷新重新查 Doris，无需重启或在 OntoGraph 登记。平台已知位置可跳过目录直接发布，仍做同样的校验。改变部署允许范围本身走配置变更和受控重启，收窄前先在 Doris 撤权并检查各 FE 生效情况，防止滚动期间旧节点继续授权。
- **撤权生效**。每次访问重新检查部署策略。目录通过当前身份重新读取可见对象，禁止把元数据可见等同于可读。对候选表使用经目标版本验证的只读权限探测，如对所需列做零行投影，实际查询始终由 Doris 再鉴权。列级权限不完整时仅允许已证明可读的投影，无法可靠判断时隐藏或拒绝。探测须覆盖视图、复用连接及多 FE，若零行探测绕过鉴权则禁用该方案。
- **控制开销**。目录先限范围和分页，按候选分批核权，达到请求预算而未完成时返回明确错误。多库模式读取图时对图内所有已绑定的列进行零行投影核权，防止查询优化消除扫描或历史结果省去实际读取。执行 SQL 时 Doris 仍按当前身份鉴权。禁止在请求间复用成功授权或业务结果。无关 B 库失权不阻塞仅使用 A 的图。
- **保护已存内容**。完整映射、草稿、样例、检查报告、历史详情、作业结果和导出在返回前按原来源复核。失权时隐藏目录项、拒绝详情，不删除历史。WCC 以冻结输入核权，提交、出队、交付及每页读取复查。无法还原来源的旧结果不对外分发。取消和清理允许按现有归属执行，避免失权后作业无法停止。已交付到客户端的数据无法追回。
- **时序边界**。撤权以 Doris 实际生效后的下一次请求为验收点，记录各 FE 和旧连接的传播窗口。多批执行在下一条语句失败时终止并丢弃未交付结果。若目标版本存在旧连接持续放行，须验证连接淘汰或统一授权屏障后才能宣称通过。不能承诺已经在途的单条 SQL 瞬时中断。

## 4. 目录接口与工作台

以下 GET 路径以 `/workbench/api/catalog` 为前缀，复用业务认证、现有准入与超时。目录不缓存授权结果。

| 路径 | 合同 |
| --- | --- |
| `/catalogs` | 新增。只列已支持且当前可用的 Catalog，P0 最多为 internal |
| `/databases?catalog=internal` | 新增。指定 Catalog，返回有可访问来源的获准数据库 |
| `/tables?catalog=internal&database=db_b` | 扩展。原表和视图数组保持不变，支持 search、limit、cursor。下一页经响应头 `X-Ontograph-Next-Cursor` 返回 |
| `/tables/entity/columns?catalog=internal&database=db_b` | 扩展。保留列数组、原生类型（含长度或精度）、可空性、键标记和说明，按列序返回。超过既有 1024 列限制明确报错 |

新增列表返回 `{"items":[{"name":"db_b"}],"nextCursor":null}`。列表按字面前缀 search、默认 20、最多 100、稳定名称顺序分页。读取额外一项判定是否有下一页。游标绑定目录层级、上级位置、前缀、身份及策略版本，续页重新核权。目录变化期间不保证快照，刷新从首项开始。表和列接口必须同时携带两个位置参数，缺项、空值、重复参数均拒绝。

元数据按 [Doris 表目录](https://doris.apache.org/docs/4.x/admin-manual/system-tables/information_schema/tables/) 的 `TABLE_CATALOG`、`TABLE_SCHEMA` 和 `TABLE_NAME` 匹配，过滤值使用 JDBC 绑定变量。库目录核对 `schemata` 的 Catalog。避免只按库名搜索所有 Catalog。数据库和表名由服务端授权后再作为 SQL 标识符渲染。

工作台沿用“从表添加顶点/边”。仅有一个可用 Catalog 时自动选中，只有默认库时保持原操作步数。多库时先选库，再选表、身份键和属性。边可独立选第三库，两端提示各自完整来源。切换上级立即清空下级选择、字段绑定和预览，取消旧请求并用请求代次丢弃迟到响应。无法访问的已保存位置显示不可用，禁止自动改为首个可用库。

同步调整前端响应校验、来源向导、逻辑模型双向转换、JSON 编辑、草稿合并、撤销、版本对照和发布确认。位置三段作为一个整体合并，禁止拼出双方均未选过的库表组合。只换库也触发来源变更，查询资产和看板按现有规则要求重新核对。已选表却缺少完整位置的草稿一律拒绝。

## 5. 发布、回读与平台绑定

平台负责数据源归属、资产、本体及映射版本 M。服务端按已登记的 Doris 执行实例核实来源，不能只比较主机名、库名或连接代号。平台传物理名称和结构，禁止提交连接信息、业务行或用户授权清单。M、OntoGraph 图名、图的发布版本是不同标识。

| 顺序 | 本体平台 | OntoGraph |
| --- | --- | --- |
| 1. 预检 | 核对同一执行实例及第 7 节能力，据资产生成显式位置 | 目录为可选辅助，发布不依赖浏览历史 |
| 2. 发布 | 为 M 使用独立图名 `m-<小写映射版本UUID>`，首次 `expectedVersion=0` | 校验结构和版本前提，解析位置、核权、校验 Doris 元数据，提交时再次比较版本 |
| 3. 回读 | 读取 `GET /graphs/{graph}/schema`，对照版本和完整 Schema 后记录绑定 | PUT 和 GET 均返回 `{version,schema}`，保留原位置表达 |
| 4. 查询 | 按应用绑定的图执行并核对返回版本，拒绝未确认的版本或截断结果 | 固定本次读取的已发布版本，整个请求内保持不变 |
| 5. 升级业务 | M2 使用独立新图，应用显式切换绑定，保留 M1 | 无需更改 M1 的图或连接设置 |

**校验深度。** 同一完整位置在本次校验中只读取一次列元数据。检查表或视图、身份及属性列、复合键分量顺序、边方向、源和目标映射、共享身份与原生类型。保留原生类型文本，另按经验证的规则比较类型。整数显示宽度与存储类型分开处理，`tinyint(1)` 先用限定位置的 DESC 核实 BOOLEAN。不能抹去整数位宽、字符串长度或 DECIMAL 精度与小数位。错误给出如 `edges.LINKS.dst`、`srcColumns[1]`、实际和期望类型。唯一性、空键和悬空边继续由显式质量检查负责。

**并发与恢复。** 沿用[条件发布与回滚](../usage/schema-versions.md)。所有 REST 发布要求携带 `expectedVersion`。回滚时仍要求历史映射包含完整位置。校验、授权或版本失败均不产生新版本。工作台沿用[冻结与影响确认](../usage/publication-review.md)，位置、来源类型或策略前提改变需重做检查。共享存储在持锁前校验 Doris，持锁后复核提交前提，不把 Doris 与元数据存储当作分布式事务。

回执丢失先按原图名回读。首次创建仅在版本为 1 且完整结构相符时补登记，比较对象键忽略顺序、数组保序、保留缺省与显式之别。确认不存在才用原图名和原版本前提重试。409 只允许核对或人工处理，不覆盖已有图。历史按 `GET /schema/versions/{version}` 读取，`POST /schema/rollback` 重新校验目标位置并产生新版本，不更改原历史。平台管理图禁止工作台自行覆盖，建议通过部署入口限制管理写权限。这里的图名约定本身不提供权限隔离。

未识别新能力时停止同步。同步失败保留已提交的 M、原绑定及独立 SQL 能力，权限拒绝和冲突不得自动转 SQL。历史 M 由数据开发人员选择补同步。

## 6. 查询与错误合同

沿用 `POST /graphs/{graph}/query` 的 cypher 和 parameters。拒绝物理路由覆盖，不允许通过请求、Cypher 参数或 Bolt 会话改变来源。Bolt 的 database 仍为图名。HTTP 返回实际 `version, columns, rows, truncated`，保留[执行追踪与取消](../usage/http-executions.md)。Bolt 保留驱动记录和截断通知，不能假设驱动返回 HTTP 包装对象。需强核对版本的集成先用 HTTP，版本不一致不交付业务结果。

### 统一执行规则

所有入口经过同一位置解析器和权限检查。物理表引用由统一函数逐段校验、逐段引用，列使用局部别名。禁止在共享连接执行 `USE`、`SWITCH`、`setCatalog` 或 `setSchema` 来路由。CTE 名、别名和列继续按单段处理。下面是三库示例的等价 SQL，实际编译可包含投影和过滤。

```sql
SELECT a.name AS originName, b.name AS targetName
FROM `internal`.`db_c`.`links` e
JOIN `internal`.`db_a`.`entity` a ON e.origin_id = a.id
JOIN `internal`.`db_b`.`entity` b ON e.target_id = b.id
```

| 链路 | 开发时必须覆盖 |
| --- | --- |
| 发布、草稿和资产 | `DorisSchemaValidator`、`DraftInspection`、`GraphPublicationService`、`QueryBindingInspectionService`、`QueryBindings`、`ReachabilityAssets`。复制或裁剪映射保留位置，类型索引按 SourceRef |
| 固定查询 | `DorisScanSql` 的所有 UNION 分支、共享身份子查询、`DorisQuerySql` 的临时表避名及列表量词。自连接统一分配别名 |
| 变长和最短路径 | `TraversalSql` 每层扩展、`PathCandidateSql` 最终回查、最短路径起点、权重校验及投影，所有阶段使用同一冻结上下文 |
| 工作台与诊断 | 样例、`DataQuality`、元素回查、邻居分页、路径探索、历史资产试跑和看板。切换来源后作废旧游标和确认 |
| 图分析 | 多源可达、共同邻居、Jaccard、判环和 WCC。映射摘要、输入投影和原生类型含完整位置，不能用当前图替代历史作业输入 |

启用前逐条登记执行路径。任何未接入路径在编译或作业受理前返回不支持，禁止生成裸表 SQL。保留原连接、执行额度、超时、取消及结果上限。多条 SQL 无统一数据快照。P0 只做请求内元数据复用，后续若引入跨请求缓存，键至少含实例、图、版本、完整位置集合、身份和授权策略版本，命中后仍需核权。

### 失败语义

| 情况 | HTTP 处理建议 |
| --- | --- |
| 非法映射、已确认有权但来源不存在、缺列或类型不匹配 | 400 `INVALID_SCHEMA`，附字段路径。回滚合同沿用 `INVALID_SCHEMA_ROLLBACK` |
| 不支持的 Catalog、连接器或执行路径 | 400 `UNSUPPORTED_SOURCE_SCOPE`。不得忽略参数继续执行 |
| 多库读取门槛未就绪，或已存映射缺少来源位置 | 分别返回 409 `MAPPING_FORMAT_NOT_READY`、`INCOMPLETE_SOURCE_LOCATION`。检查门槛或补齐来源后重新发布 |
| 未认证、部署范围外、Doris 拒绝 | 401 或 403 `SOURCE_ACCESS_DENIED`（403 新增）。无法区分无权与不存在时对外统一拒绝，不能借错误枚举库表 |
| 未发布、并发冲突 | 404 `GRAPH_NOT_FOUND`、409 `VERSION_CONFLICT`，与物理来源缺失分开 |
| 已发布来源失效或 Doris 异常、超时 | 502 `DORIS_ERROR`、504 `QUERY_TIMEOUT`。明确拒绝权限优先映射 403，无法取得核权证据时不返回数据 |
| 合法空集、截断 | 200，分别检查 rows 和 truncated。失败不能伪装成空集，截断不能标为完整 |

Bolt 按权限、参数、暂时故障等映射驱动错误，禁止返回裸 JDBC 异常。日志记录请求标识、图版本、阶段、耗时与脱敏原因，不记录凭据、完整 SQL 或未授权来源。目录、授权探测与查询分别计时，避免把核权开销计为图遍历开销。

## 7. 能力协商、升级和回退

**对原提案的调整。** 现有预检要求 v1 字段集合完全相等。保留无参数 `GET /runtime/capabilities` 原格式，新增 `GET /runtime/capabilities?format=2`，在原字段外返回下列能力。旧节点可能忽略新参数并返回 200，调用方必须检查 format 和数组内容。两种响应均不访问 Doris，不披露允许库清单。

| 字段 | 约定 |
| --- | --- |
| `mappingCapabilities` | P0 声明 `qualifiedTable` 和 `crossDatabase`。前者允许显式指定单库，后者支持一图多库。P1 验收后增加 `crossCatalog`，具体连接器仍受能力矩阵和策略限制 |
| `readerCapabilities` | v1 和 v2 的现有读取能力数组均增加 `qualified-source-v1`，仅表示能识别并保留新映射文档。快照的 requiredCapabilities 由内容推导。不能用读取能力代替查询或授权检查 |

能力描述只说明实现。关闭多库开关仅限制可访问的范围，单库目录和映射同样使用完整位置。切换 JDBC 所选库不会让旧映射指向新库。

1. **升级前**用原版本冻结并备份 FILE 或共享元数据、WCC 作业和配置。缺少位置的映射需核对来源后在新状态目录或空元数据库重新发布，不直接改写旧文档。
2. **切换**先更新所有读者、维护工具和工作台。逐节点确认能力、Doris 实例与策略一致，禁止新旧格式混跑。
3. **启用**按[FILE 门槛](../usage/file-reader-floor.md)或[共享库门槛](../usage/metadata-reader-floor.md)设置 `qualified-source-v1`，验证不兼容读者被拒绝。多库首次写入前检查门槛，覆盖草稿、发布意向、映射、历史、资产、导入和后台作业。快照检查扫描所有文档，包含仅在历史或未发布草稿出现的位置。WCC 独立目录另做版本检查。
4. **回退**尚未提高门槛且未写新格式时可回旧包。提高门槛后优先回兼容新格式的版本。必须回到旧包时，冻结、保留当前完整备份，恢复启用前相匹配的元数据、作业和部署配置，核对期间新增版本与应用绑定的处置，再开流量。禁止删除位置字段、手工降低门槛或仅还原当前图。业务图回滚不能消除历史中的新格式。

## 8. 交付顺序与评审事项

| 顺序 | 交付内容 | 放行条件 |
| --- | --- | --- |
| P0.1 | 三段位置、拒绝不完整位置、策略与目录、能力协商、迁移预检 | 只读身份的目录与实际可读性一致，混跑不写新格式 |
| P0.2 | 发布校验、条件回读、SQL 全路径、HTTP/Bolt、失权保护 | 通过同名表并发、撤权、失败隔离和执行路径矩阵 |
| P0.3 | 工作台、历史与资产、升级回退演练、平台 M 联调 | [OG01～OG07](../testing/doris-multi-database.md) 通过，列出版本、未验证项及部署限制 |
| P1 | 按实际接入优先级选择已挂载连接器 | 逐种完成 OG08，未通过的组合仍拒绝 |

### P1 如何接入外部 Catalog

仍由 Doris 负责连接外部数据源。OntoGraph 通过 Doris 获取 Catalog 身份与类型，按部署指定的 Catalog、已验收的连接器版本和操作求交集。P0 的 `SourceRef` 与 SQL 渲染保持不变，目录发现、列类型归一、权限探测及刷新行为按连接器分别验证。禁止用内部库的目录或类型规则猜测外部表。

| 验收维度 | 开放条件 |
| --- | --- |
| 来源识别 | 记录 Doris、连接器及源版本，分清同名库表的 Catalog，验证大小写、分页和视图边界 |
| 结构与权限 | 明确元数据缓存和刷新方式。类型、精度、撤权生效点或身份透传无法确认时拒绝该来源 |
| 执行 | 单独验证内部与外部 JOIN、不同外部 Catalog 组合、路径、分析、下推、超时与一致性。多来源查询须整个组合已通过，不能从单表可读推断 |
| 对外声明 | 可用 Catalog 通过目录发现，发布和计划阶段再次检查具体组合。文档按连接器列出支持、拒绝和未验证项 |

首批支持部署方确认的 MySQL JDBC Catalog。服务端校验已配置的 Catalog ID 和 JDBC 类型，同一图只允许一个外部 Catalog。外部目录通过 SHOW 读取，列类型使用 DESC，避免要求业务账号读取外部 information_schema。

平台集成采用显式 v2 能力协商。多 FE 部署仍需在实际集群验证各 FE 的传播时间和旧连接行为。
