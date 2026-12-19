# 工作台实现合同

更新日期：2026-12-16。本文描述阶段 1 单节点工作台；按[首版设计](../architecture/graph-workbench-design.md)核对的 17 个场景及证据见[MVP 验收矩阵](../testing/mvp-acceptance.md)。后续治理与阶段 2 单独列于本文末尾。

## 构建与访问

需要 Java 21、Node 20.19+ 或 Node 22.12+，仓库使用锁文件安装前端依赖。

```sh
mvn clean package
```

默认在Maven的`prepare-package`阶段依次执行`npm ci`、`npm test`、`npm run build`，再将`frontend/dist`复制到JAR内的`static/workbench`，无需先单独构建前端。任一步骤失败都会中止打包。原`-Pworkbench`命令仍兼容。

按现有服务配置启动 `target/doris-graph-0.1.0-SNAPSHOT.jar`，访问 `http://127.0.0.1:8080/workbench/`。前端与 REST 同域，静态文件已包含在 jar 中。只构建后端时使用`mvn clean package -DskipWorkbench`（不同时指定`-Pworkbench`）；切换构建方式必须使用 `clean`，避免目标目录残留旧静态文件。`mvn compile`、`mvn test`和`spring-boot:run`不触发打包阶段的前端步骤，前端开发仍可使用下文Vite方式。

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

保存接口接受严格 JSON，未知字段、重复字段、尾随内容和非法类型拒绝，请求体上限 1 MiB。非法文档返回 400，revision 冲突返回 409 VERSION_CONFLICT，写锁忙返回 503 SCHEMA_BUSY，超大请求返回 413。目录读取使用 Hikari 和 GraphService 公共执行额度，SQL 超时为 5 秒，不执行建表、视图创建或数据修改。目录搜索值和表名均通过 JDBC 值参数绑定。

图列表使用有界文件名候选分页，只读取当前页文档；每个文件 revision 是读取时的观察值，不提供跨文件事务快照。

## 草稿、映射与看板

界面按模型、查询和看板的任务流程组织。模型主区优先显示元素、关系画布和映射，检查与预览、版本历史、冲突与副本从顶部工具进入。查询主区依次为编辑器、紧凑执行状态和结果；查询库、保存与最近执行按需打开抽屉，执行标识与摘要在“执行详情”。看板默认查看数据，选择“编辑看板”才出现配置入口，单卡参数和辅助操作在“参数与更多”。抽屉关闭保留编辑状态；未保存配置、失败、未知、旧结果及口径变化仍提供直接提示，不自动执行或重试。

首次建图可从首页填写图标识开始，再使用“从表添加顶点”“从表添加边”按实际 Doris 表列建立映射。来源选择、身份/属性与端点配置、确认添加分三步；只改本地草稿，随后沿用原检查、差异确认与发布机制。关闭向导保留选择并纳入切图保护，显式放弃或添加后才清空。目录范围、上限、失败重试及自动属性选择规则见[从表建图合同](source-mapping-builder.md)，浏览器验收为 `npm run test:source-builder`。

文件保存于 `graph.state-dir` 下的 `.workbench/drafts/{graph}.json`、`.workbench/dashboards/{graph}.json`。两个文档独立 revision，使用 JVM 锁、OS 文件锁、临时文件、原子替换与目录同步；损坏文档读取失败，不默默当作空草稿覆盖。本地共享目录文件锁不等于跨主机元数据协调。

草稿包含 `baseVersion`、`schema`、`editor`。物理表列与端点允许未填完，技术名称须是合法标识符；最多 256 个点标签、256 个边标签，每个映射最多 128 个属性、键最多 8 个分量。editor 保存显示名、说明、颜色、坐标、属性期望类型、基数说明，不转换源数据或约束实际数据。属性期望类型在草稿校验及工作台发布时检查兼容性，冲突阻止发布；枚举成员与基数尚不执行校验。表单提供复合键、端点与 identityLabels 配置；完整 JSON 可编辑其他字段。未绑定端点的关系不伪造画布连线。

编辑历史保留 50 级撤销/重做。已有 Schema 且无草稿时生成基础编辑模型。保存不发布；工作台发布改为“保存草稿 → 冻结不可变模型及发布标识 → 按标识提交 → 读取原提交与模型 → CAS 同步草稿基准”。重试不改用最新草稿，响应丢失后可按原标识找回原版本；页面重开可读取发布记录，恢复历史模型的说明与布局后重新条件发布。外部版本变化会在重开/重读时提示。具体接口、提交证据、错误恢复和持久化文件见[模型修订与发布恢复合同](model-publications.md)。

每图可保存多个独立看板，每板最多 24 张卡片。旧单看板对应 default，使用原文件和 revision。卡片保存标题、图、独立 Cypher 或固定查询标识/修订、参数 JSON 文本、text/table/graph 类型、span（6/12）、height（160～800，4 的倍数）。按需手动刷新、客户端并发 2；单卡错误独立，失败时保留上次成功数据并标注旧数据。默认概览由实际映射生成总点/总边、最多 6 个标签计数和限量关系样例，保存配置不运行查询。

草稿检查不要求先发布：完整诊断返回每元素问题，局部样例只要求所选点/边及其依赖可执行，质量规则和预算沿用已有诊断。结果绑定冻结修订，编辑后标记为对照；每修订、每种报告只保留最近保存的一份，质量报告含问题 ID 样例。接口、类型矩阵、预算及持久化边界见[草稿检查合同](draft-review.md)。

## 查询与结果

Query UI 调用真实 `POST /graphs/{graph}/query`，提供参数编辑、当前图页面内最多 30 项会话执行历史（切图重置）、表格/实例图/执行映射/原始 JSON。图切换时保留该图会话内的查询文本和参数，退出后清除。执行映射按结果 version 读取历史版本，不用最新映射代替。

Cypher 输入使用带行号的 CodeMirror 编辑器，支持只读语法、点/边标签、变量属性及参数名补全；候选读取已发布版本并显示中文说明，插入技术名，支持 Ctrl+Space 和 Ctrl/⌘+Enter。读取失败保留编辑，切图隔离迟到响应；补全不替代服务端校验。范围、快捷键、预算和验证入口见[编辑器合同](cypher-editor.md)。

[多起点影响范围](multi-source-reachability.md#从工作台执行)可从实例图进入：选择多个画布节点，设置方向、关系类型及跳数，再查看最少跳数和稳定来源；支持停止、每页100行查看、单点属性加载及完整结果导出。参数绑定原画布映射版本，版本变化时要求重新查询；不生成虚构影响边。成功结果可载入查询库，生成专用REACHABILITY_OPTIONS声明、保存修订并转为固定查询卡片；也支持独立CALL卡片。普通查询的原参数合同继续生效。

查询库已接入稳定查询标识、名称/说明、参数定义/默认值、不可变修订、历史读取及恢复保存，执行前重新检查实际引用的映射和原生列类型。口径变化要求核对后试跑，引用失效拒绝执行。参数精度、存储、分页、错误恢复及浏览器入口见[查询资产合同](query-assets.md)。查询资产和会话历史独立；卡片已支持固定查询修订、候选对照与试跑、显式采用、单卡映射口径确认；独立卡片继续兼容。接口、存储与参数优先级见[多看板和绑定卡片合同](dashboards.md)。

参数、结果和 CAS 版本均经 lossless-json 无损解析/序列化，LARGEINT、DECIMAL 不经过 JavaScript Number 舍入。只有有界布局数字转换为 Number。文本卡片要求单行单列标量。

实例图按 elementId 合并节点及边，保留真实 source/target、平行边、自环。只返回边时，未返回的端点标记为“未返回属性”，不生成虚构属性。点击元素查看身份和属性，路径顺序仍保留在完整结果中。画布最多 400 点、800 边，超限单独提示，与服务端 truncated 分开。已发布图结果可按[节点身份定位合同](element-lookup.md)从节点或占位端点独立加载当前属性；原结果和导出保持原观察。[邻居分页和批次画布](neighbor-exploration.md)已接入，属性加载、邻居页和续页带独立来源与观察时间；[两点最短路径](path-exploration.md)已接入，支持画布选点、标签/方向/关系/跳数条件及独立路径批次。

Query UI、保存查询、卡片及候选试跑已接入[执行标识与取消状态](http-executions.md)：先预留UUID再执行，停止请求不等于取消确认；状态不可读时保留未知和原标识，不能自动重跑。整板停止会停止后续提交，分别请求在途卡片停止。配置、状态保留、实例变化与关闭失败的边界见对应合同。

工作台首次发布现须生成并显式确认完整差异/资产影响报告；删除、身份和受影响资产需核对。报告后资产、映射版本或候选源列类型变化会拒绝提交，已提交同标识恢复保持原语义，见[发布确认合同](publication-review.md)。

成功结果提供[当前结果JSON导出](result-export.md)，携带实际执行的图、语句、参数、查询修订、映射版本、观察时间及截断；保留旧结果时导出来源也保留原值，不重新查询。

## 验证与剩余工作

验证命令：

```sh
mvn -Dtest=WorkbenchStoreTest,WorkbenchCatalogTest,WorkbenchDorisTest,HttpAuthenticationDorisTest,MappingStoreTest test
cd frontend
npm test
npm run build
```

任务流程交互验收为 `npm run test:workspace-flow`，使用下述独立服务和认证环境变量。验证画布与结果位置、工具按需打开、关闭保留未保存编辑、看板查看/编辑、窄窗口抽屉及 Escape 关闭；不在业务服务运行会创建测试图的脚本。

浏览器验收脚本已保存为 `frontend/e2e/workbench.mjs`。先准备装入 `examples/modern/doris.sql` 的独立测试库和启用 HTTP 认证的独立服务，再配置 `WORKBENCH_E2E_URL`（不含末尾斜杠）、`WORKBENCH_E2E_USER`、`WORKBENCH_E2E_PASSWORD`，于 frontend 执行 `npm run test:e2e`。测试会创建唯一图名并保存映射、草稿及看板，测试服务和本地状态由调用方清理。Playwright 可从当前环境导入，或用 `WORKBENCH_PLAYWRIGHT_MODULE` 指定已有模块路径；浏览器可通过 `WORKBENCH_CHROMIUM_PATH` 指定。运行验收不需要在应用运行依赖中安装浏览器。

Doris 集成用例需要 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`，只在随机测试库执行并清理。生产故障演练和持续负载继续暂停；已有 VAL-001/VAL-002 不因本轮定向测试通过而关闭。

新增草稿检查浏览器验收为 `npm run test:draft-review`，发布恢复回归为 `npm run test:publications`，使用上述相同的独立测试服务与环境。草稿检查后端回归命令见[草稿检查合同](draft-review.md)。

查询资产浏览器验收为 `npm run test:query-assets`，覆盖参数默认值/覆盖、历史恢复及新修订、并发保存冲突、口径确认和页面重开；后端定向命令及边界见[查询资产合同](query-assets.md)。

多看板浏览器验收为 `npm run test:dashboards`，验证固定修订、新修订提示、卡片打开、候选试跑/采用、独立看板和单卡口径确认，后端命令见[多看板合同](dashboards.md)。

结果导出验收为 `npm run test:result-export`，发布影响确认为 `npm run test:publication-review`，并按新确认流程回归 `npm run test:publications`；均使用独立服务和随机测试库。

取消浏览器验收为 `npm run test:http-cancel`；需要在随机测试库准备 `CREATE VIEW cancel_slow AS SELECT number AS id,SLEEP(15) AS delayed FROM numbers("number"="1")`，不能直接指向业务环境，流程及后端命令见[取消合同](http-executions.md)。

节点定位浏览器验收为 `npm run test:element-lookup`，覆盖端点占位加载、原结果不变和旧版本拒绝；复合原生键和子标签后端验证见[定位合同](element-lookup.md)。

邻居分页浏览器验收为 `npm run test:neighbors`；独立modern样例库需追加 `examples/workbench-exploration/doris.sql`，其夹具不改变原modern统计。批次合并、原生键续页、取消及限额验证见[探索合同](neighbor-exploration.md)。

两点路径浏览器验收为 `npm run test:paths`，使用相同独立样例库。后端身份端点、预算/取消、路径顺序及读取边界见[路径合同](path-exploration.md)。

节点身份定位、成员检查、邻居分页、两点路径及画布批次来源已接入，见[定位](element-lookup.md)、[邻居](neighbor-exploration.md)和[路径合同](path-exploration.md)。原查询可按[导出合同](result-export.md)下载。

逻辑模型验收为 `npm run test:logical-model`，使用相同独立modern库；服务端版本/投影/旧摘要兼容规则和后端命令见[逻辑模型合同](logical-model.md)。

Query UI已接入[单次查询执行摘要](query-execution-summary.md)，可按原执行标识读取策略理由、分阶段耗时、SQL/JDBC量、逐层工作和预算失败；浏览器命令为 `npm run test:query-summary`。

模型草稿已接入[三方差异合并与另存副本](draft-reconciliation.md)，浏览器验收命令为 `npm run test:draft-reconciliation`。候选仅应用到本地，保存仍检查对照revision；副本以expectedRevision=0创建目标草稿，响应丢失后只读核对。

历史页面已接入[双版本模型与映射对照](model-comparison.md)，命令为 `npm run test:model-comparison`。默认概览按唯一顶点身份统计，标签分项可重叠；`npm run test:mvp-scenarios` 另验证共享身份统计、刷新期间版本变化以及真实含税/不含税金额改绑。独立测试库需追加 `examples/workbench-mvp/doris.sql`，不向业务数据库加载夹具。

以下后续治理及阶段 2 工作仍未完成，阶段 1 功能完成不表示组件已达到生产发布标准：

- 元数据历史保留和跨主机协调治理（发布差异/资产影响确认已接入，见[合同](publication-review.md)）。
- 看板等其他配置的冲突处理细化，以及更完整的异常恢复交互。

前端同步算法参考本地 Ontology-Playground，保留 MIT 许可证于 `frontend/public/` 并随静态包携带。复用范围是图元素同步及有界历史模式，未接入其 Fabric/RDF/自然语言模拟查询。


## 图选择菜单

2026-12-11 修复验收页面中的图选择菜单错位。截图中原生select的系统菜单显示在页面右侧；页面DOM中的控件坐标正常，祖先元素没有transform或zoom。无法据此确定具体浏览器内部原因。当前图选择改为页面内combobox/listbox，菜单按控件位置展开，剩余空间不足时向上显示，长列表在菜单内滚动。支持鼠标、方向键、Home/End、名称前缀、Enter选择、Escape/Tab及点击外部关闭；切图仍使用原未保存编辑确认，取消时保留当前图及编辑。

浏览器验收入口为 `npm run test:graph-picker`，需要已存在modern、staff图的独立服务，支持认证环境变量。该脚本不保存草稿或修改Doris数据，长列表响应只在该测试浏览器中模拟。当前本机验收服务上已验证菜单与触发器同左边界/同宽、键盘和鼠标选择、取消切图、窄窗口和长列表滚动；实际内嵌浏览器中也已检查菜单对齐并成功加载modern模型。前端28项测试、完整workbench构建通过，验收程序已重启使用新包，原数据与状态保留。其他使用原生select的表单控件不在本次图选择修复范围。

## 局部关系分析

实例图下的“共同邻居 / Jaccard · 依赖判环”按需展开，从已加载节点选择比较端点或诱导顶点，再显式选择关系类型。分析读取Doris中完整有界集合，不仅分析画布可见边；结果独立展示，支持停止、冻结来源导出、交给编辑器生成专用资产定义并保存。空并集、证据属性及源端多次观察的边界见[3C使用说明](local-graph-analysis.md)。
