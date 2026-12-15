# 统一检查入口

Java 21、Node 22.12+、Python 3为执行环境。先在frontend运行`npm ci --no-audit --no-fund`。所有Maven检查必须串行，运行中的验收服务使用独立只读jar，不运行target中会被构建覆盖的文件。

```sh
python3 tools/check.py
python3 tools/check.py --groups format,frontend,unit,package,browser-mock --report target/check-local.json
python3 tools/check.py --groups postgresql,mysql --metadata-containers --report target/check-metadata.json
python3 tools/check.py --groups doris --report target/check-doris.json
python3 tools/check.py --groups browser --report target/check-browser.json
```

默认包含格式、前端和后端普通检查。`frontend`运行全部Node纯逻辑用例和全量TS/checkJs类型检查及构建。`format`验证源码LF换行，并固定前端Prettier 3.10.2作为可选排版入口（`cd frontend && npm run format:write`）；并检查末尾换行、尾空格、未解决合并标记和git diff，并核对固定编译合同SHA；保留现有Java/TS紧凑排版，不执行机械全库重排。`unit`按JUnit环境条件逐方法选择普通用例，包含混合类中无需Doris的官方Bolt协议用例，并运行tools的纯逻辑/临时回环测试。`package`clean构建含前端的最终jar，验证静态入口和测试内容不进入产物；默认启用的workbench Maven profile在prepare-package阶段自动安装前端依赖、运行npm test及构建；无需额外指定-Pworkbench。compile/test不执行前端步骤，仅需后端包时显式使用`mvn clean package -DskipWorkbench`。

Doris组必须提供`DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`，使用明确有权限创建/删除随机测试库的测试账号；只连接现有Doris，不启动或重启Doris。PG/MySQL可显式用`--metadata-containers`启动独立可丢弃容器，固定本地镜像`postgres:16.15`和`mysql:8.0.34`，安装仓库DDL并在finally清理。也可提供`GRAPH_TEST_METADATA_DISPOSABLE=true`及`GRAPH_TEST_METADATA_URL/USER/PASSWORD`，URL必须对应数据库类型且库名为`graph_meta_test_`开头。不能指向业务元数据库；迁移合同需要独占可丢弃库。

Doris全组中的连接故障代理夹具要求单个FE根连接，例如`jdbc:mysql://fe-1:9030/`；这是测试夹具入口限制，不是服务连接能力限制。集群多入口恢复使用`mvn -Dtest=DorisJdbcFailoverTest test`定向执行，可配置`jdbc:mysql://fe-1:9030,fe-2:9030,fe-3:9030/`，同时覆盖Statement/PreparedStatement。该用例仅断开本地代理，保留5秒语句期限并核对后续独立请求及连接回收，不操作Doris进程。容量与持续负载也可配置三入口连接串，详见[集群接入](../usage/service-reference.md#doris-集群入口)。

所有组输出JSON报告。缺少环境、零测试、JUnit失败/错误或意外跳过均失败，不会把未配置的数据库组标记为通过。JUnit注解决定分组，容量、FE、LDBC外部数据和跨节点专项不混入普通回归。`browser-mock`只启动临时静态页面服务，运行execution-recovery、workflow-sessions与read-boundaries三份拦截全部业务API的确定性异常时序；不需要Doris。Playwright已固定为frontend开发依赖，首次运行可执行`npx playwright install chromium`。CI定义见`.github/workflows/check.yml`：普通检查（含异常时序浏览器）与PG/MySQL分别执行，报告始终上传。真实Doris和浏览器按部署环境显式运行，不能因CI普通组通过宣称已通过。

浏览器组必须先构建package，另外提供`JAVA_HOME`以及上述Doris参数，Doris URL必须为`jdbc:mysql://host:port/`根连接。需要Playwright及Chromium；可通过`WORKBENCH_PLAYWRIGHT_MODULE`、`WORKBENCH_CHROMIUM_PATH`指定已安装路径，MySQL驱动可用`WORKBENCH_JDBC_DRIVER_JAR`指定（默认从被测可执行jar中提取，确保与服务驱动一致）。脚本复制最终jar到临时只读文件，随机HTTP/运维端口、随机独立Doris库、FILE状态与随机HTTP账号，安装modern/探索/MVP样例，在finally停止进程并删除本次随机库和状态。全部e2e脚本逐个执行；`--browser-cases execution-recovery,workflow-sessions`可选择确定性异常时序。执行恢复、会话队列及图选择菜单的脚本拦截业务API，因此分别记录为浏览器替身证据，其他实际业务脚本连接隔离服务和Doris。日志位于`target/check-browser-service.log`。

容量和持续负载使用[独立性能入口](performance-acceptance.md)串行执行，本检查入口不执行这些专项。FE重启/切换和跨主机演练须具备相应环境与授权。报告中的productionAcceptance仅说明报告范围，不代表独立专项的判定。

需要保留target中的数据集或历史验收证据时，不运行包含clean的package组；先用`mvn -DskipTests package`构建，再按需选择其他检查组。持续负载运行期间不重新构建被测产物。

检查组同时记录 `seconds`（原单调时钟耗时）、`wallSeconds`（墙钟耗时）及 `clockGapSeconds`（后者减前者）；失败组也保留这些字段。主机休眠或校时可能使两类耗时不同，差值不能单独区分休眠、校时或调度原因，也不改变检查成功/失败规则。旧报告没有的新字段不补造。

macOS本地验收可使用 `caffeinate -i python3 tools/check.py ...`，仅在该命令运行期间防止空闲休眠，不调整系统电源设置，不保证阻止手动休眠或合盖睡眠。主机休眠可能触发Hikari调度间隔警告，排查时应同时采集服务、GC和系统休眠证据。

新增`FrontierFinalBudgetDorisTest`随Doris组执行，核对空关系的精确单元格预算与真实空聚合。


## 发布与取消的偶发超时现场

复验VAL-001～005时，可在Maven测试参数中增加`-Dontograph.test.diagnostics=true`。当前基础GraphServerTest遍历、草稿审查和异构遍历夹具的HTTP调用会在等待5秒时采集一次连接池、活跃元数据阶段及包含虚拟线程的jcmd线程栈；HTTP 5xx或I/O失败时也尝试采集。结果输出到临时目录`ontograph-http-diagnostic-*`，测试日志保留目录和本次诊断标识，不记录请求正文、认证头或源端SQL。未设置该开关时沿用原调用。

采集不重发请求、不改变原15秒HTTP期限，jcmd最多等待2秒且同一JVM最多一个采集进程。失败后同步采集可能增加测试收尾时间，不能将其当作业务接口耗时；诊断异常不替换原请求结果或错误。Hikari数值有缓存周期，单次活动连接非零不直接认定为泄漏。关闭取消的3秒确认断言和原有失败时账本/线程栈记录继续保留。

重复验证应预先确定轮数、串行执行并保存每轮XML，不把失败轮次覆盖成最后一次成功。macOS可在接通电源时用命令作用域的`caffeinate -is`请求防休眠，不修改持久电源设置；遇到墙钟/单调时钟差异仍需核对电源日志。复验通过不等于历史根因已修复；按“当前未复现”结项时，须记录关闭依据和重新打开条件，原失败报告保持不变。
