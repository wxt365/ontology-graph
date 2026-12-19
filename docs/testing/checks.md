# 统一检查入口

Java 21、Node 22.12+、Python 3.11+为执行环境。LDBC工具使用扩展ISO日期解析，不能用macOS系统Python 3.9替代；检查入口和工具测试应使用同一Python解释器。先在frontend运行`npm ci --no-audit --no-fund`。所有Maven检查必须串行，运行中的验收服务使用独立只读jar，不运行target中会被构建覆盖的文件。

```sh
python3 tools/check.py
python3 tools/check.py --groups format,frontend,unit,package,browser-mock --report target/check-local.json
python3 tools/check.py --groups postgresql,mysql --metadata-containers --report target/check-metadata.json
python3 tools/check.py --groups doris --report target/check-doris.json
python3 tools/check.py --groups browser --report target/check-browser.json
```

默认包含格式、前端和后端普通检查。`frontend`运行全部Node纯逻辑用例和全量TS/checkJs类型检查及构建。`format`验证源码LF换行，并固定前端Prettier 3.10.2作为可选排版入口（`cd frontend && npm run format:write`）；并检查末尾换行、尾空格、未解决合并标记和git diff，并核对固定编译合同SHA；保留现有Java/TS紧凑排版，不执行机械全库重排。`unit`按JUnit环境条件逐方法选择普通用例，包含混合类中无需Doris的官方Bolt协议用例，并运行tools的纯逻辑/临时回环测试。`package`clean构建含前端的最终jar，验证静态入口和测试内容不进入产物；默认启用的workbench Maven profile在prepare-package阶段自动安装前端依赖、运行npm test及构建；无需额外指定-Pworkbench。compile/test不执行前端步骤，仅需后端包时显式使用`mvn package -DskipWorkbench`。

保留验收数据时不要使用带 clean 的 package 组。增量验证先运行 `mvn package`，再执行 `mvn package -DskipWorkbench`，确认 JAR 不含 `BOOT-INF/classes/static/workbench/` 下的文件。最后再次执行 `mvn package`，核对 JAR 中的工作台资源与同配置下独立前端构建的文件集和内容相同。Maven 直接构建到专用的工作台输出目录，Vite 只清空该子目录。

Doris组必须提供`DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`，使用明确有权限创建/删除随机测试库的测试账号；只连接现有Doris，不启动或重启Doris。PG/MySQL可显式用`--metadata-containers`启动独立可丢弃容器，固定本地镜像`postgres:16.15`和`mysql:8.0.34`，安装仓库DDL并在finally清理。也可提供`GRAPH_TEST_METADATA_DISPOSABLE=true`及`GRAPH_TEST_METADATA_URL/USER/PASSWORD`，URL必须对应数据库类型且库名为`graph_meta_test_`开头。不能指向业务元数据库；迁移合同需要独占可丢弃库。

Doris全组中的连接故障代理夹具要求单个FE根连接，例如`jdbc:mysql://fe-1:9030/`；这是测试夹具入口限制，不是服务连接能力限制。集群多入口恢复使用`mvn -Dtest=DorisJdbcFailoverTest test`定向执行，可配置`jdbc:mysql://fe-1:9030,fe-2:9030,fe-3:9030/`，同时覆盖Statement/PreparedStatement。该用例仅断开本地代理，保留5秒语句期限并核对后续独立请求及连接回收，不操作Doris进程。容量与持续负载也可配置三入口连接串，详见[集群接入](../usage/service-reference.md#doris-集群入口)。

所有组输出JSON报告。缺少环境、零测试、JUnit失败/错误或意外跳过均失败，不会把未配置的数据库组标记为通过。JUnit注解决定分组，容量、FE、LDBC外部数据和跨节点专项不混入普通回归。`browser-mock`只启动临时静态页面服务，运行execution-recovery、workflow-sessions与read-boundaries三份拦截全部业务API的确定性异常时序；不需要Doris。Playwright已固定为frontend开发依赖，首次运行可执行`npx playwright install chromium`。CI定义见`.github/workflows/check.yml`：普通检查（含异常时序浏览器）与PG/MySQL分别执行，报告始终上传。真实Doris和浏览器按部署环境显式运行，不能因CI普通组通过宣称已通过。

浏览器组必须先构建package，另外提供`JAVA_HOME`以及上述Doris参数，Doris URL必须为`jdbc:mysql://host:port/`根连接。需要Playwright及Chromium；可通过`WORKBENCH_PLAYWRIGHT_MODULE`、`WORKBENCH_CHROMIUM_PATH`指定已安装路径，MySQL驱动可用`WORKBENCH_JDBC_DRIVER_JAR`指定（默认从被测可执行jar中提取，确保与服务驱动一致）。脚本复制最终jar到临时只读文件，随机HTTP/运维端口、随机独立Doris库、FILE状态与随机HTTP账号，安装modern/探索/MVP样例，在finally停止进程并删除本次随机库和状态。全部e2e脚本逐个执行；`--browser-cases execution-recovery,workflow-sessions`可选择确定性异常时序。执行恢复、会话队列及图选择菜单的脚本拦截业务API，因此分别记录为浏览器替身证据，其他实际业务脚本连接隔离服务和Doris。日志位于`target/check-browser-service.log`。

容量和持续负载使用[独立性能入口](performance-acceptance.md)串行执行，本检查入口不执行这些专项。FE重启/切换和跨主机演练须具备相应环境与授权。报告中的productionAcceptance仅说明报告范围，不代表独立专项的判定。

阶段二剩余四项使用[高可用验收矩阵](phase-2-ha-acceptance.md)，逐项记录跨主机故障、N−1容量、入口/元数据库主备和具体版本升级回退。没有独立主机时可先运行文档中的隔离Docker模拟，但不得把同宿主容器证据记为跨物理主机验收。新增工具自检为`python3 -m unittest discover -s tools -p 'test_phase2_*.py'`，包含统计/回环HTTP及Docker资源隔离替身，不启动真实故障或持续负载。

多起点工作台验收可选择以下三组，执行前按上述要求准备现有Doris、浏览器及已打包服务：

```sh
python3 tools/check.py --groups browser --browser-cases reachability,paths,cypher-editor --report target/check-reachability-browser.json
```

`reachability`使用真实Doris验证画布选择、双起点范围、最近来源并列选择、零跳、冻结参数导出、映射版本冲突及固定CALL补全；同时回归原路径探索和编辑器。分页用例转发真实成功请求后替换为201行，只验证每页100行渲染；迟到响应隔离与预留后停止使用受控请求时序，不作为大图算法正确性、在途Doris SQL取消或容量证据。单独运行`frontend`下的`npm run test:reachability`须自行准备独立服务、Modern夹具及`WORKBENCH_E2E_URL/USER/PASSWORD`；脚本会创建测试图，不能在业务服务运行。

算法资产/看板复用使用`--browser-cases reachability-assets,reachability,query-assets,dashboards`，或在相同独立服务中运行`npm run test:reachability-assets`。新增脚本以真实Doris验证实际执行参数转资产、专用参数生成、固定修订执行、看板保存/刷新与页面重开，以及版本变化后暂停并保留旧结果；不使用算法响应替身来证明该链路。

后端`ReachabilityAssetsTest`、`ReachabilityAssetInspectionTest`覆盖专用结构、默认值/整体覆盖、精确版本与不可变快照、拓扑依赖、借连接前拒绝、存储重开、快照读取能力及多能力CLI确认。`FileReaderFloorTest`验证追加能力不丢失原要求；`MetadataMigrationCapabilitiesTest`覆盖多能力确认的空项、重复和未知值。真实`ReachabilityAssetsDorisTest`使用随机库检查资产与卡片执行、参数/版本拒绝、显式口径确认、同版本源列类型漂移及服务重开，不执行FE/BE操作。

需要保留target中的数据集或历史验收证据时，不运行包含clean的package组；先用`mvn -DskipTests package`构建，再按需选择其他检查组。持续负载运行期间不重新构建被测产物。

检查组同时记录 `seconds`（原单调时钟耗时）、`wallSeconds`（墙钟耗时）及 `clockGapSeconds`（后者减前者）；失败组也保留这些字段。主机休眠或校时可能使两类耗时不同，差值不能单独区分休眠、校时或调度原因，也不改变检查成功/失败规则。旧报告没有的新字段不补造。

macOS本地验收可使用 `caffeinate -i python3 tools/check.py ...`，仅在该命令运行期间防止空闲休眠，不调整系统电源设置，不保证阻止手动休眠或合盖睡眠。主机休眠可能触发Hikari调度间隔警告，排查时应同时采集服务、GC和系统休眠证据。

新增`FrontierFinalBudgetDorisTest`随Doris组执行，核对空关系的精确单元格预算与真实空聚合。


## 图聚合分析模板

多源与聚合的规模、短窗和资源边界另见[阶段3A容量验收](phase-3a-capacity.md)。新增工具单测为`python3 -m unittest discover -s tools -p 'test_phase3_capacity.py'`；真实容量须显式提供可丢弃测试环境，不由普通检查自动运行。

模板及示例DDL位于`examples/graph-analytics/`，静态预期为[graph-analytics-cases.json](graph-analytics-cases.json)。以下检查不新增或操作Doris进程：

```sh
python3 -m unittest tools/test_graph_analytics.py
mvn -Dtest=GraphAnalyticsTemplatesTest test
# 配置DORIS_TEST_URL、GRAPH_USER、GRAPH_PASSWORD，账号需有随机测试库创建/删除权限：
mvn -Dtest=GraphAnalyticsDorisTest test
```

`GraphAnalyticsTemplatesTest`核对六份实际模板都能编译为单条Doris SQL、返回列和空参数声明一致。Python合同覆盖独立身份集合参考与静态预期、补零、版本冲突、截断、缺少结果、重复/未知身份、冲突计数及客户端数量上限；随普通组的tools测试执行。

`GraphAnalyticsDorisTest`仅在随机库装入DDL，启动临时认证HTTP服务，执行真实报告脚本并按静态预期逐字段核对；六份模板另验证查询资产保存和固定修订执行。随后仅清空该随机库的示例表，验证无边图和空图；finally关闭服务并删除本次测试库。生成的报告保留在`target/graph-analytics-reports/`。源端扫描量、LDBC容量、复合键新增专项及一小时稳定性不在该用例的证据范围。

## 发布与取消的偶发超时现场

复验VAL-001～005时，可在Maven测试参数中增加`-Dontograph.test.diagnostics=true`。当前基础GraphServerTest遍历、草稿审查和异构遍历夹具的HTTP调用会在等待5秒时采集一次连接池、活跃元数据阶段及包含虚拟线程的jcmd线程栈；HTTP 5xx或I/O失败时也尝试采集。结果输出到临时目录`ontograph-http-diagnostic-*`，测试日志保留目录和本次诊断标识，不记录请求正文、认证头或源端SQL。未设置该开关时沿用原调用。

采集不重发请求、不改变原15秒HTTP期限，jcmd最多等待2秒且同一JVM最多一个采集进程。失败后同步采集可能增加测试收尾时间，不能将其当作业务接口耗时；诊断异常不替换原请求结果或错误。Hikari数值有缓存周期，单次活动连接非零不直接认定为泄漏。关闭取消的3秒确认断言和原有失败时账本/线程栈记录继续保留。

重复验证应预先确定轮数、串行执行并保存每轮XML，不把失败轮次覆盖成最后一次成功。macOS可在接通电源时用命令作用域的`caffeinate -is`请求防休眠，不修改持久电源设置；遇到墙钟/单调时钟差异仍需核对电源日志。复验通过不等于历史根因已修复；按“当前未复现”结项时，须记录关闭依据和重新打开条件，原失败报告保持不变。

## 随机测试库的清理与异常保留

`GraphServerTest.withDatabase`与官方Bolt真实Doris用例使用测试专用的`DorisTestDatabase`所有权作用域。它只为本次生成的随机库执行CREATE/DROP，创建、业务/监控、清理连接分别管理；原业务连接失效后，清理仍使用独立连接。作用域放在最外层try-with-resources，保证先关闭业务资源再删除库。

原用例失败时保持原异常为主异常，后续清理失败保留为suppressed，不以“Statement已关闭”覆盖原始证据；原用例成功而DROP失败时仍判定验收失败。清理不自动重试，也不扫描或删除其他历史测试库。CREATE未确认成功时不把库当作已取得所有权；CREATE已成功而创建连接关闭失败时，仍尝试一次独立清理，并保留两类异常。

[DorisTestDatabaseTest](../../src/test/java/org/ontograph/DorisTestDatabaseTest.java)以受控连接验证失效业务连接、原始断言/SQL异常、清理失败、CREATE失败及创建后关闭失败。它验证测试夹具的可靠性，不作为Doris通信或查询超时根因已修复的证据。

慢HTTP现场另包含现有脱敏活跃查询快照：执行阶段、语句指纹、SQL尝试/调用/JDBC读取计数、前沿及累计工作量，不含SQL正文和参数。以Maven显式`-Dontograph.test.diagnostics=true`启用，并核对测试JVM实际收到该属性；仅在MAVEN_OPTS中设置不能证明fork测试JVM已启用。

## 工作台专项检查

[工作台使用指南](../usage/workbench.md)介绍操作流程。基础回归按以下命令执行。

```sh
mvn -Dtest=WorkbenchStoreTest,WorkbenchCatalogTest,WorkbenchDorisTest,HttpAuthenticationDorisTest,MappingStoreTest test
cd frontend
npm test
npm run build
```

任务流程交互验收为 `npm run test:workspace-flow`，使用下述独立服务和认证环境变量。验证画布与结果位置、工具按需打开、关闭保留未保存编辑、看板查看/编辑、窄窗口抽屉及 Escape 关闭；不在业务服务运行会创建测试图的脚本。

浏览器验收脚本已保存为 `frontend/e2e/workbench.mjs`。先准备装入 `examples/modern/doris.sql` 的独立测试库和启用 HTTP 认证的独立服务，再配置 `WORKBENCH_E2E_URL`（不含末尾斜杠）、`WORKBENCH_E2E_USER`、`WORKBENCH_E2E_PASSWORD`，于 frontend 执行 `npm run test:e2e`。测试会创建唯一图名并保存映射、草稿及看板，测试服务和本地状态由调用方清理。Playwright 可从当前环境导入，或用 `WORKBENCH_PLAYWRIGHT_MODULE` 指定已有模块路径；浏览器可通过 `WORKBENCH_CHROMIUM_PATH` 指定。运行验收不需要在应用运行依赖中安装浏览器。

Doris 集成用例需要 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`，只在随机测试库执行并清理。这些用例不覆盖生产故障演练和持续负载。历史问题的关闭依据见[已知问题](../project/known-issues.md)。

草稿检查浏览器验收为 `npm run test:draft-review`，发布恢复回归为 `npm run test:publications`，使用上述相同的独立测试服务与环境。草稿检查后端回归命令见[草稿检查合同](../usage/draft-review.md)。

查询资产浏览器验收为 `npm run test:query-assets`，覆盖参数默认值/覆盖、历史恢复及新修订、并发保存冲突、口径确认和页面重开；后端定向命令及边界见[查询资产合同](../usage/query-assets.md)。

多看板浏览器验收为 `npm run test:dashboards`，验证固定修订、新修订提示、卡片打开、候选试跑/采用、独立看板和单卡口径确认，后端命令见[多看板合同](../usage/dashboards.md)。

结果导出验收为 `npm run test:result-export`，发布影响确认为 `npm run test:publication-review`，并按新确认流程回归 `npm run test:publications`；均使用独立服务和随机测试库。

取消浏览器验收为 `npm run test:http-cancel`；需要在随机测试库准备 `CREATE VIEW cancel_slow AS SELECT number AS id,SLEEP(15) AS delayed FROM numbers("number"="1")`，不能直接指向业务环境，流程及后端命令见[取消合同](../usage/http-executions.md)。

节点定位浏览器验收为 `npm run test:element-lookup`，覆盖端点占位加载、原结果不变和旧版本拒绝；复合原生键和子标签后端验证见[定位合同](../usage/element-lookup.md)。

邻居分页浏览器验收为 `npm run test:neighbors`；独立modern样例库需追加 `examples/workbench-exploration/doris.sql`，其夹具不改变原modern统计。批次合并、原生键续页、取消及限额验证见[探索合同](../usage/neighbor-exploration.md)。

两点路径浏览器验收为 `npm run test:paths`，使用相同独立样例库。后端身份端点、预算/取消、路径顺序及读取边界见[路径合同](../usage/path-exploration.md)。

节点身份定位、成员检查、邻居分页、两点路径及画布批次来源已接入，见[定位](../usage/element-lookup.md)、[邻居](../usage/neighbor-exploration.md)和[路径合同](../usage/path-exploration.md)。原查询可按[导出合同](../usage/result-export.md)下载。

逻辑模型验收为 `npm run test:logical-model`，使用相同独立modern库；服务端版本/投影/旧摘要兼容规则和后端命令见[逻辑模型合同](../usage/logical-model.md)。

Query UI已接入[单次查询执行摘要](../usage/query-execution-summary.md)，可按原执行标识读取策略理由、分阶段耗时、SQL/JDBC量、逐层工作和预算失败；浏览器命令为 `npm run test:query-summary`。

模型草稿已接入[三方差异合并与另存副本](../usage/draft-reconciliation.md)，浏览器验收命令为 `npm run test:draft-reconciliation`。候选仅应用到本地，保存仍检查对照revision；副本以expectedRevision=0创建目标草稿，响应丢失后只读核对。

历史页面已接入[双版本模型与映射对照](../usage/model-comparison.md)，命令为 `npm run test:model-comparison`。默认概览按唯一顶点身份统计，标签分项可重叠；`npm run test:mvp-scenarios` 另验证共享身份统计、刷新期间版本变化以及真实含税/不含税金额改绑。独立测试库需追加 `examples/workbench-mvp/doris.sql`，不向业务数据库加载夹具。

从表建图使用 `npm run test:source-builder`。浏览器验收入口为 `npm run test:graph-picker`，需要已存在modern、staff图的独立服务，支持认证环境变量。该脚本不保存草稿或修改Doris数据，长列表响应只在该测试浏览器中模拟。

图分析脚本及额外夹具见[阶段三算法验收](phase-3-analysis.md)。
