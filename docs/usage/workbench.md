# 图工作台使用指南

按[快速开始](../../README.md#快速开始)启动服务，在浏览器打开 [图工作台](http://127.0.0.1:8080/workbench/)。如果页面要求登录，使用 HTTP 服务账号。

## 第一次使用

**已发布 Modern 示例的用户**可以直接查询。在左侧选 `modern`，进入 **Cypher 查询**，执行下面的语句，切到 **实例图**。应看到 4 个点和 3 条边。选中 `josh` 可以查看属性、展开邻居，再跟着[五个图分析示例](graph-analysis-quickstart.md)练习。

```cypher
MATCH p=(:person {name:'marko'})-[:knows]->(friend:person)-[:created]->(s:software)
RETURN p
```

**接入自己的表时**，在左侧“新图标识”中输入名称，点击加号。标识以小写字母开头，只能包含小写字母、数字和连字符，最长 64 个字符。按下面的顺序操作。

1. 在 **模型与映射** 中[从表添加顶点和边](source-mapping-builder.md)。先选点表和身份键，再选边表，将两端的列分别关联到对应的顶点键。
2. 保存草稿，新图会出现在列表中。运行[草稿校验与预览](draft-review.md)，核对样例，再检查重复身份和悬空边。保存草稿不会更新已发布的映射。
3. 生成[发布差异与影响报告](publication-review.md)，确认后发布。进入 **Cypher 查询** 执行 `MATCH (n) RETURN n LIMIT 20`，检查点的标签、身份和属性。

| 想做的事 | 页面和操作 |
| --- | --- |
| 调整映射或恢复旧版本 | **模型与映射** → 查看[历史差异](model-comparison.md)，按[发布恢复流程](model-publications.md)操作 |
| 查关系、比较邻居或按成本选路 | **Cypher 查询** → 返回点或路径 → **实例图**，选中节点后展开分析工具 |
| 反复查看同一组指标 | **数据看板** → **编辑看板**，添加独立查询或[固定查询修订](dashboards.md)，保存后手动刷新 |
| 按标签范围找出所有连通组 | **图分析作业** → **新建分析作业**，提交后保留节点名和作业编号，稍后分页读取结果 |

## 图选择菜单

用方向键、Home、End 或名称前缀定位图，按 Enter 选择，按 Escape 关闭。列表未显示目标图时可点“加载更多图”。切换前若提示有未保存的编辑，取消切换即可保留编辑。

## 草稿、映射与看板

模型主区优先显示元素、关系画布和映射，检查与预览、版本历史、冲突与副本从顶部工具进入。查询主区依次为编辑器、紧凑执行状态和结果；查询库、保存与最近执行按需打开抽屉，执行标识与摘要在“[执行详情](query-execution-summary.md)”。看板默认查看数据，选择“编辑看板”才出现配置入口，单卡参数和辅助操作在“参数与更多”。抽屉关闭保留编辑状态；未保存配置、失败、未知、旧结果及口径变化仍提供直接提示，不自动执行或重试。

首次建图可从首页填写图标识开始，再使用“从表添加顶点”“从表添加边”按实际 Doris 表列建立映射。来源选择、身份/属性与端点配置、确认添加分三步；只改本地草稿，随后沿用原检查、差异确认与发布机制。关闭向导保留选择并纳入切图保护，显式放弃或添加后才清空。目录范围、上限、失败重试及自动属性选择规则见[从表建图合同](source-mapping-builder.md)。

默认单机 FILE 模式下，草稿和默认看板分别保存于 `graph.state-dir` 下的 `.workbench/drafts/{graph}.json`、`.workbench/dashboards/{graph}.json`。两个文档独立 revision，使用 JVM 锁、OS 文件锁、临时文件、原子替换与目录同步；损坏文档读取失败，不默默当作空草稿覆盖。多实例部署使用[共享元数据库](shared-metadata.md)。WCC 作业另用[节点独占目录](asynchronous-wcc.md#状态取消与重启)，备份元数据时须单独保留作业目录。

草稿包含 `baseVersion`、`schema`、`editor`。物理表列与端点允许未填完，技术名称须是合法标识符；最多 256 个点标签、256 个边标签，每个映射最多 128 个属性、键最多 8 个分量。editor 保存显示名、说明、颜色、坐标、属性期望类型、基数说明，不转换源数据或约束实际数据。属性期望类型在草稿校验及工作台发布时检查兼容性，冲突阻止发布；枚举成员与基数尚不执行校验。表单提供复合键、端点与 identityLabels 配置；完整 JSON 可编辑其他字段。未绑定端点的关系不伪造画布连线。

编辑历史保留 50 级撤销/重做。已有 Schema 且无草稿时生成基础编辑模型。保存不发布；工作台发布改为“保存草稿 → 冻结不可变模型及发布标识 → 按标识提交 → 读取原提交与模型 → CAS 同步草稿基准”。重试不改用最新草稿，响应丢失后可按原标识找回原版本；页面重开可读取发布记录，恢复历史模型的说明与布局后重新条件发布。外部版本变化会在重开/重读时提示。具体接口、提交证据、错误恢复和持久化文件见[模型修订与发布恢复合同](model-publications.md)。

每图可保存多个独立看板，每板最多 24 张卡片。旧单看板对应 default，使用原文件和 revision。卡片保存标题、图、独立 Cypher 或固定查询标识/修订、参数 JSON 文本、text/table/graph 类型、span（6/12）、height（160～800，4 的倍数）。按需手动刷新、客户端并发 2；单卡错误独立，失败时保留上次成功数据并标注旧数据。默认概览由实际映射生成总点/总边、最多 6 个标签计数和限量关系样例，保存配置不运行查询。

草稿检查不要求先发布：完整诊断返回每元素问题，局部样例只要求所选点/边及其依赖可执行，质量规则和预算沿用已有诊断。结果绑定冻结修订，编辑后标记为对照；每修订、每种报告只保留最近保存的一份，质量报告含问题 ID 样例。接口、类型矩阵、预算及持久化边界见[草稿检查合同](draft-review.md)。草稿版本冲突时先做[三方对照](draft-reconciliation.md)，再决定合并或另存副本。

## 查询与结果

查询页 调用真实 `POST /graphs/{graph}/query`，提供参数编辑、当前图页面内最多 30 项会话执行历史（切图重置）、表格/实例图/执行映射/原始 JSON。图切换时保留该图会话内的查询文本和参数，退出后清除。执行映射按结果 version 读取历史版本，不用最新映射代替。

Cypher 输入使用带行号的 CodeMirror 编辑器，支持只读语法、点/边标签、变量属性及参数名补全；候选读取已发布版本并显示中文说明，插入技术名，支持 Ctrl+Space 和 Ctrl/⌘+Enter。读取失败保留编辑，切图隔离迟到响应；补全不替代服务端校验。范围、快捷键、预算和验证入口见[编辑器合同](cypher-editor.md)。

[多起点影响范围](multi-source-reachability.md#从工作台执行)可从实例图进入：选择多个画布节点，设置方向、关系类型及跳数，再查看最少跳数和稳定来源；支持停止、每页100行查看、单点属性加载及完整结果导出。参数绑定原画布映射版本，版本变化时要求重新查询；不生成虚构影响边。成功结果可载入查询库，生成专用REACHABILITY_OPTIONS声明、保存修订并转为固定查询卡片；也支持独立CALL卡片。普通查询的原参数合同继续生效。

查询库已接入稳定查询标识、名称/说明、参数定义/默认值、不可变修订、历史读取及恢复保存，执行前重新检查实际引用的映射和原生列类型。口径变化要求核对后试跑，引用失效拒绝执行。参数精度、存储、分页、错误恢复及浏览器入口见[查询资产合同](query-assets.md)。查询资产和会话历史独立；卡片已支持固定查询修订、候选对照与试跑、显式采用、单卡映射口径确认；独立卡片继续兼容。接口、存储与参数优先级见[多看板和绑定卡片合同](dashboards.md)。

参数、结果和 CAS 版本均经 lossless-json 无损解析/序列化，LARGEINT、DECIMAL 不经过 JavaScript Number 舍入。只有有界布局数字转换为 Number。文本卡片要求单行单列标量。

实例图按 elementId 合并节点及边，保留真实 source/target、平行边、自环。只返回边时，未返回的端点标记为“未返回属性”，不生成虚构属性。点击元素查看身份和属性，路径顺序仍保留在完整结果中。画布最多 400 点、800 边，超限单独提示，与服务端 truncated 分开。已发布图结果可按[节点身份定位合同](element-lookup.md)从节点或占位端点独立加载当前属性；原结果和导出保持原观察。[邻居分页和批次画布](neighbor-exploration.md)已接入，属性加载、邻居页和续页带独立来源与观察时间；[两点最短路径](path-exploration.md)已接入，支持画布选点、标签/方向/关系/跳数条件及独立路径批次。将路径目标切换为[最低总成本](weighted-shortest-path.md#从实例图发起查询)后，选择一种关系和成本属性，按精确成本选路并可保存为查询资产。

查询页、保存查询、卡片及候选试跑已接入[执行标识与取消状态](http-executions.md)：先预留UUID再执行，停止请求不等于取消确认；状态不可读时保留未知和原标识，不能自动重跑。整板停止会停止后续提交，分别请求在途卡片停止。配置、状态保留、实例变化与关闭失败的边界见对应合同。

工作台首次发布现须生成并显式确认完整差异/资产影响报告；删除、身份和受影响资产需核对。报告后资产、映射版本或候选源列类型变化会拒绝提交，已提交同标识恢复保持原语义，见[发布确认合同](publication-review.md)。

成功结果提供[当前结果JSON导出](result-export.md)，携带实际执行的图、语句、参数、查询修订、映射版本、观察时间及截断；保留旧结果时导出来源也保留原值，不重新查询。

## 局部关系分析

实例图下的“共同邻居 / Jaccard · 依赖判环”按需展开，从已加载节点选择比较端点或诱导顶点，再显式选择关系类型。分析读取Doris中完整有界集合，不仅分析画布可见边；结果独立展示，支持停止、冻结来源导出、交给编辑器生成专用资产定义并保存。空并集、证据属性及源端多次观察的边界见[3C使用说明](local-graph-analysis.md)。

## 异步分析作业

“图分析作业”提供WCC投影表单、归属节点、UUID接收/恢复、状态与进度、完整结果分页、JSONL导出和终态删除。提交后切页不取消作业；重新打开可按原标识读取，结果未知时不自动重放。与在线查询及画布局部分析分别显示，详情见[异步WCC合同](asynchronous-wcc.md)。

## 构建与访问

在仓库根目录执行 `mvn package`。需要 Java 21、Maven 和 Node.js 20.19+（20 系列）或 22.12+。Maven 在 `prepare-package` 阶段执行 `npm ci`、`npm test` 和 `npm run build`，由 Vite 直接写入 `target/classes/static/workbench`。构建只清空工作台输出子目录，最终 JAR 包含前端资源。

只需要后端时执行 `mvn package -DskipWorkbench`，该包排除工作台静态文件。切换构建方式无需清理整个 `target`。`mvn compile`、`mvn test` 和 `spring-boot:run` 不触发前端打包。

HTTP 账号使用 `GRAPH_HTTP_USER`、`GRAPH_HTTP_PASSWORD`，与 Doris/Bolt 账号分开。页面凭据仅留在内存中，通过显式 Authorization 请求业务接口，不写入 localStorage、sessionStorage 或 Cookie。刷新页面需重新输入账号；未配置账号时沿用仅允许回环监听的服务规则。

只精确放行 GET 静态入口、assets 和 `/workbench/api/bootstrap`，后者仅返回 `requiresAuthentication`。所有图列表、草稿、看板及目录 API 均沿用现有 HTTP 认证。原运维端口不变。

开发时在 `frontend/` 执行 `npm ci`、`npm run dev`，Vite 将图查询和工作台 API 转发到本机 8080；正式包使用同域 Spring Boot 托管。

## 接口

| 方法与路径 | 语义 |
|---|---|
| GET `/workbench/api/graphs?after={graph}&limit=20` | 合并已发布图、草稿和看板；返回 items、nextAfter，limit 为 1～100，游标排他 |
| GET `/workbench/api/graphs/{graph}/draft` | 返回 revision 与 content；不存在返回 404 DRAFT_NOT_FOUND |
| PUT `/workbench/api/graphs/{graph}/draft` | `{expectedRevision,content}`，首次为 0，返回新文档 |
| POST `/workbench/api/graphs/{graph}/draft/validate` | `{draftRevision}`，冻结并检查结构、物理映射和属性期望类型，保存报告 |
| POST `/workbench/api/graphs/{graph}/draft/preview` | `{draftRevision,target,label,limit?}`，未发布点/边及端点样例，最多 100 行 |
| POST `/workbench/api/graphs/{graph}/draft/quality` | `{draftRevision,options?}`，指定范围质量检查并保存报告 |
| GET `/workbench/api/graphs/{graph}/draft/review?draftRevision=N` | 回读当前指定修订的检查报告，不重跑检查 |
| GET `/workbench/api/graphs/{graph}/models/{modelRevision}/review` | 回读历史模型绑定的检查报告 |
| GET `/workbench/api/graphs/{graph}/dashboard` | 返回 revision 与 content；不存在返回 404 DASHBOARD_NOT_FOUND |
| PUT `/workbench/api/graphs/{graph}/dashboard` | `{expectedRevision,content}`，首次为 0，返回新文档 |
| GET `/workbench/api/graphs/{graph}/versions/comparison?fromVersion=N&toVersion=M` | 只读比较已提交历史映射与模型，见[历史对照合同](model-comparison.md) |
| GET `/workbench/api/catalog/tables?search=&limit=20` | 当前 Doris 数据库的表/视图，search 为字面前缀，limit 为 1～100 |
| GET `/workbench/api/catalog/tables/{table}/columns` | 按物理顺序返回 name/type/nullable/key/description，最多 1024 列，表不存在返回空数组 |

保存接口接受严格 JSON，未知字段、重复字段、尾随内容和非法类型拒绝，请求体默认上限 1 MiB，可用 `GRAPH_HTTP_MAX_BODY_BYTES` 调整。调大请求体不会同步调大[文档存储上限](resource-budgets.md#持久文档与迁移边界)。非法文档返回 400，revision 冲突返回 409 VERSION_CONFLICT，写锁忙返回 503 SCHEMA_BUSY，超大请求返回 413。目录读取使用 Hikari 和 GraphService 公共执行额度，SQL 超时为 5 秒，不执行建表、视图创建或数据修改。目录搜索值和表名均通过 JDBC 值参数绑定。

FILE 模式的图列表使用有界文件名候选分页，只读取当前页文档；每个文件 revision 是读取时的观察值，不提供跨文件事务快照。

前端同步算法参考本地 Ontology-Playground，保留 MIT 许可证于 `frontend/public/` 并随静态包携带。复用范围是图元素同步及有界历史模式，未接入其 Fabric/RDF/自然语言模拟查询。

相关资料见[工作台设计](../architecture/graph-workbench-design.md)、[首版验收矩阵](../testing/mvp-acceptance.md)、[工作台专项检查](../testing/checks.md#工作台专项检查)和[当前交付范围](../project/project-status.md)。
